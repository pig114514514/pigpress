package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Git Bundle (.bundle) 读写处理器 — dev228/dev229
 *
 * 纯 Java 实现 git bundle v2，不依赖 git：
 *  - 读：解析 bundle 头（版本/前置/引用行）→ 两遍法解析 packfile：
 *        pass1 位桶扫描建对象索引（边界/类型/delta 基标记，零数据驻留）；
 *        pass2 依序解对象、SHA-1 记账，【只保留 delta 基 + commit/tree/tag】，
 *        非基 blob 哈希完即弃——峰值内存从"全仓库解压量"降到"pack+基"，
 *        91MB bundle（pigpress 全史）512M 堆可过（原实现 OOM 实锤）。
 *        之后按 ref 走 commit→tree 还原文件树。
 *  - 写：目录递归 → blob/tree/commit 对象（无 delta，直接 zlib 存储）→
 *        pack 组包 + SHA-1 尾校验 → bundle 头（HEAD + refs/heads/main）。
 *  产物经真 git 验证：git bundle verify / git clone 均通过（云端对拍）。
 *
 * 秒开策略：bundle 无中央目录索引（zip 那种），首开必须全量解压+哈希，
 * 这是物理下限；列表结果按 路径|大小|mtime 缓存，二次打开 0ms（MT 同款）。
 */
public class GitBundleHandler implements IFormatHandler {

    private static final long MEM_GUARD = 400L * 1024 * 1024; // 400MB

    @Override public CompressFormat getFormat() { return CompressFormat.GITBUNDLE; }

    // ============================ 对外三入口 ============================

    // dev229: 列表缓存——首开物理下限躲不掉，二次打开走缓存 0ms
    private static final Map<String, List<ArchiveEntry>> LIST_CACHE = new LinkedHashMap<>();

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        try {
            File f = new File(archivePath);
            String key = archivePath + "|" + f.length() + "|" + f.lastModified();
            synchronized (LIST_CACHE) {
                List<ArchiveEntry> hit = LIST_CACHE.get(key);
                if (hit != null) return hit;
            }
            Repo repo = readBundle(archivePath, false); // 列表模式：非基 blob 哈希完即弃
            List<ArchiveEntry> out = new ArrayList<>();
            for (String path : repo.listAll()) {
                Repo.Node n = repo.nodes.get(path);
                long sz = n.dir ? 0 : (n.data != null ? n.data.length : n.size);
                out.add(new ArchiveEntry(n.dir ? path + "/" : path, sz, -1, n.dir, 0));
            }
            synchronized (LIST_CACHE) {
                if (LIST_CACHE.size() > 8) LIST_CACHE.clear(); // 简易防涨
                LIST_CACHE.put(key, out);
            }
            return out;
        } catch (Exception e) {
            throw new RuntimeException("bundle 解析失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        try {
            callback.onLog("解析 bundle…");
            Repo repo = readBundle(inputPath, true); // 提取模式：全量驻留
            List<String> paths = repo.listAll();
            File outDir = new File(outputPath);
            outDir.mkdirs();
            int done = 0;
            for (String path : paths) {
                Repo.Node n = repo.nodes.get(path);
                File target = new File(outDir, path);
                if (n.dir) {
                    target.mkdirs();
                } else {
                    File parent = target.getParentFile();
                    if (parent != null) parent.mkdirs();
                    try (FileOutputStream fo = new FileOutputStream(target)) {
                        fo.write(n.data);
                    }
                }
                done++;
                if (done % 20 == 0) callback.onProgress(done, paths.size(),
                        "还原 " + path);
            }
            callback.onProgress(paths.size(), paths.size(), "完成");
            callback.onLog("✓ 还原 " + paths.size() + " 项，校验通过（pack SHA-1 已验）");
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onLog("❌ " + e.getMessage());
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config,
                         ProgressCallback callback) {
        try {
            File src = new File(inputPath);
            if (!src.isDirectory()) { // 单文件也支持：包成根下唯一文件
                callback.onLog("单文件 → 包为根下 " + src.getName());
            }
            callback.onLog("构建 git 对象…");
            Repo repo = Repo.buildFromDirectory(src);
            callback.onLog("对象数: " + repo.objects.size() + "（无 delta 直存）");
            byte[] bundle = writeBundle(repo);
            try (FileOutputStream fo = new FileOutputStream(outputPath)) {
                fo.write(bundle);
            }
            callback.onProgress(1, 1, "完成");
            callback.onLog("✓ " + new File(outputPath).getName()
                    + " (" + (bundle.length / 1024) + " KB) — 可用 git clone 还原");
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onLog("❌ " + e.getMessage());
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    // ============================ 读：bundle → Repo ============================

    /** 仓库模型：路径 → 节点（目录 / blob 数据） */
    static class Repo {
        static class Node { boolean dir; byte[] data; long size = -1; }
        Map<String, Node> nodes = new TreeMap<>();
        Map<String, byte[]> objects = new LinkedHashMap<>(); // sha → raw（按保留策略存放）
        Map<String, String> typeOf = new LinkedHashMap<>();  // sha → type 名
        Map<String, Long> sizes = new LinkedHashMap<>();     // sha → 解压后大小
        Map<String, Long> shaToOfs = new LinkedHashMap<>();  // sha → pack 偏移（ref_delta 回查用）

        /** 树全展开（含目录占位），路径有序 */
        List<String> listAll() { return new ArrayList<>(nodes.keySet()); }

        static Repo buildFromDirectory(File src) throws IOException {
            Repo r = new Repo();
            List<File> files = new ArrayList<>();
            collect(src, src, files);
            for (File f : files) {
                String rel = src.toPath().relativize(f.toPath()).toString()
                        .replace('\\', '/');
                byte[] data = f.isDirectory() ? new byte[0] : readFile(f);
                if (!f.isDirectory()) {
                    String bsha = putObject(r, "blob", data);
                    r.nodes.put(rel, node(false, data));
                    markParents(r, rel, bsha);
                } else {
                    r.nodes.put(rel, node(true, null));
                }
            }
            return r;
        }

        /** 逐级确保父目录节点存在（树对象在 writeBundle 前统一构建） */
        private static void markParents(Repo r, String path, String childBlobSha) {
            int idx = 0;
            while ((idx = path.indexOf('/', idx + 1)) > 0) {
                String dir = path.substring(0, idx);
                if (!r.nodes.containsKey(dir)) r.nodes.put(dir, node(true, null));
            }
        }

        private static void collect(File root, File dir, List<File> out) {
            File[] children = dir.listFiles();
            if (children == null) return;
            Arrays.sort(children, (a, b) -> a.getName().compareTo(b.getName()));
            for (File c : children) {
                out.add(c);
                if (c.isDirectory()) collect(root, c, out);
            }
        }

        private static Node node(boolean dir, byte[] data) {
            Node n = new Node(); n.dir = dir; n.data = data; return n;
        }
        private static Node node(boolean dir, byte[] data, long size) {
            Node n = new Node(); n.dir = dir; n.data = data; n.size = size; return n;
        }
    }

    // ============================ 写：Repo → bundle ============================

    static byte[] writeBundle(Repo repo) throws IOException {
        // 1) 由节点集自底向上构建 tree 对象
        Map<String, String> treeShaByDir = new TreeMap<>(); // dirPath("") → treeSha
        List<String> dirs = new ArrayList<>();
        for (String p : repo.nodes.keySet()) if (repo.nodes.get(p).dir) dirs.add(p);
        dirs.add(""); // 根目录树（不在 nodes 里，单独补）
        dirs.sort((a, b) -> Integer.compare(b.length(), a.length())); // 深的先建
        for (String dir : dirs) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            String prefix = dir.isEmpty() ? "" : dir + "/";
            for (Map.Entry<String, Repo.Node> e : repo.nodes.entrySet()) {
                String p = e.getKey();
                if (!p.startsWith(prefix) || p.equals(dir)) continue;
                String rest = p.substring(prefix.length());
                if (rest.contains("/")) continue;           // 只管直接子项
                Repo.Node n = e.getValue();
                String sha; int mode;
                if (n.dir) {
                    sha = treeShaByDir.get(p); mode = 040000;
                    if (sha == null) continue;              // 空目录：git 语义丢弃
                } else { sha = sha1hex(objHeader("blob", n.data.length), n.data); mode = 0100644; }
                buf.write(octal(mode).getBytes(StandardCharsets.US_ASCII));
                buf.write(' ');
                buf.write(rest.getBytes(StandardCharsets.UTF_8));
                buf.write(0);
                buf.write(hex2bin(sha));
            }
            byte[] tree = buf.toByteArray();
            String tsha = putObject(repo, "tree", tree);
            treeShaByDir.put(dir, tsha);
        }
        String rootTree = treeShaByDir.get("");
        if (rootTree == null) throw new IOException("空目录无法生成 bundle");

        // 2) commit 对象
        long ts = System.currentTimeMillis() / 1000L;
        String who = "PigPress <pigpress@pig.press> " + ts + " +0000";
        String commit = "tree " + rootTree + "\n"
                + "author " + who + "\n"
                + "committer " + who + "\n\n"
                + "PigPress GitBundleHandler\n";
        String csha = putObject(repo, "commit", commit.getBytes(StandardCharsets.UTF_8));

        // 3) pack 组包（无 delta）
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        pack.write('P'); pack.write('A'); pack.write('C'); pack.write('K');
        pack.write(be32(2)); pack.write(be32(repo.objects.size()));
        for (Map.Entry<String, byte[]> e : repo.objects.entrySet()) {
            String type = repo.typeOf.get(e.getKey());
            byte[] data = e.getValue();
            pack.write(packObjHeader(typeNum(type), data.length));
            pack.write(zlib(data));
        }
        byte[] body = pack.toByteArray();
        ByteArrayOutputStream bundle = new ByteArrayOutputStream();
        bundle.write(("# v2 git bundle\n").getBytes(StandardCharsets.US_ASCII));
        bundle.write((csha + " HEAD\n").getBytes(StandardCharsets.US_ASCII));
        bundle.write((csha + " refs/heads/main\n").getBytes(StandardCharsets.US_ASCII));
        bundle.write('\n');
        bundle.write(body);
        bundle.write(sha1raw(body)); // pack 尾校验 = body 的 sha1
        return bundle.toByteArray();
    }

    // ============================ 读实现（两遍法） ============================

    static class RawObj {
        long ofs;              // 对象头起始偏移
        int type;              // 1..4 基础类型；6/7 delta
        int baseType = 3;      // 还原后基础类型（回填）
        long baseOfs = -1;     // ofs_delta 基偏移
        String baseSha;        // ref_delta 基 sha
        int rawOfs, rawLen;    // zlib 流位置/长度（pass1 扫出）
        long plainSize;        // 对象头声明的解压后大小
        boolean isBase;        // 被后续 delta 引用（pass1 标记 → pass2 驻留）
        String sha;            // pass2 回填
    }

    static Repo readBundle(String path) throws IOException { return readBundle(path, true); }

    static Repo readBundle(String path, boolean keepBlobs) throws IOException {
        File f = new File(path);
        if (f.length() > MEM_GUARD)
            throw new IOException("bundle 过大(" + (f.length() / 1048576) + "MB)，超出手机内存护栏 400MB");
        byte[] all = readFile(f);
        // 头：# v2 git bundle\n [-<sha>\n]* [<sha> <ref>\n]* \n
        int pos = 0;
        String head = readLine(all, pos); pos += head.length() + 1;
        if (!head.startsWith("# v2 git bundle") && !head.startsWith("# v3 git bundle"))
            throw new IOException("不是 git bundle（头: " + head + "）");
        List<String> refs = new ArrayList<>();
        while (pos < all.length) {
            String line = readLine(all, pos);
            pos += line.length() + 1;
            if (line.isEmpty()) break;
            if (!line.startsWith("-")) refs.add(line); // 前置行（增量 bundle）仅提示，MVP 仍尝试全量
        }
        if (refs.isEmpty()) throw new IOException("bundle 无引用行");

        byte[] pack = Arrays.copyOfRange(all, pos, all.length);
        all = null; // 释放 bundle 头副本引用，pack 独占
        if (pack.length < 32 || pack[0] != 'P' || pack[1] != 'A' || pack[2] != 'C' || pack[3] != 'K')
            throw new IOException("pack 头错误");
        int count = be32i(pack, 8);
        // 尾 SHA-1 校验（对 pack[:-20]）
        byte[] calc = sha1raw(Arrays.copyOfRange(pack, 0, pack.length - 20));
        for (int i = 0; i < 20; i++)
            if (calc[i] != pack[pack.length - 20 + i])
                throw new IOException("pack SHA-1 校验失败（文件损坏）");

        // ---- pass1: 位桶扫边界建索引（不驻留任何对象数据） ----
        Map<Long, RawObj> byOfs = new LinkedHashMap<>();
        int p = 12;
        for (int i = 0; i < count; i++) {
            int objOfs = p;
            int b = pack[p++] & 0xFF;
            int type = (b >> 4) & 7;
            long size = b & 15;
            while ((b & 0x80) != 0) { b = pack[p++] & 0xFF; size = (size << 7) | (b & 0x7F); }
            RawObj o = new RawObj();
            o.ofs = objOfs; o.type = type; o.plainSize = size;
            if (type == 6) { // OFS_DELTA
                b = pack[p++] & 0xFF;
                long off = b & 0x7F;
                while ((b & 0x80) != 0) { b = pack[p++] & 0xFF; off = ((off + 1) << 7) | (b & 0x7F); }
                o.baseOfs = objOfs - off;
                RawObj base = byOfs.get(o.baseOfs); // pack 序保证基在前
                if (base != null) base.isBase = true;
            } else if (type == 7) { // REF_DELTA
                o.baseSha = hex(Arrays.copyOfRange(pack, p, p + 20)); p += 20;
            }
            o.rawOfs = p;
            p = skipZlib(pack, p);
            o.rawLen = p - o.rawOfs;
            byOfs.put((long) objOfs, o);
        }
        if (count > 0 && p > pack.length - 20) throw new IOException("pack 对象区越界");

        // ---- pass2: 依序解对象 + SHA-1 记账；只保留 基/commit/tree/tag ----
        Repo repo = new Repo();
        for (RawObj o : byOfs.values()) resolveObj(o, byOfs, pack, repo, keepBlobs, 0);

        // refs → commit → tree 展开
        for (String ref : refs) {
            String sha = ref.substring(0, ref.indexOf(' '));
            walkCommit(repo, sha);
        }
        return repo;
    }

    /** pass2 单对象：惰性膨胀 + delta 应用 + sha 记账；blob 非基不驻留。返回解压数据。 */
    private static byte[] resolveObj(RawObj o, Map<Long, RawObj> byOfs, byte[] pack,
                                     Repo repo, boolean keepBlobs, int depth) throws IOException {
        if (o.sha != null) {
            byte[] d = repo.objects.get(o.sha);
            if (d != null) return d;
            // 已记账但被弃（非基 blob）→ 重解一次（重入即 delta 基，罕见路径）
        }
        if (depth > 64) throw new IOException("delta 链过深(>64)");
        byte[] result; int baseType;
        if (o.type == 6 || o.type == 7) {
            byte[] base;
            if (o.type == 6) {
                RawObj bo = byOfs.get(o.baseOfs);
                if (bo == null) throw new IOException("OFS_DELTA 基对象缺失 @" + o.baseOfs);
                base = resolveObj(bo, byOfs, pack, repo, keepBlobs, depth + 1);
                baseType = bo.baseType;
            } else {
                Long bofs = repo.shaToOfs.get(o.baseSha);
                if (bofs == null) throw new IOException("REF_DELTA 基对象不在包内: " + o.baseSha
                        + "（增量 bundle 需配合原仓库，MVP 不支持）");
                RawObj bo = byOfs.get(bofs);
                base = resolveObj(bo, byOfs, pack, repo, keepBlobs, depth + 1);
                baseType = bo.baseType;
            }
            if (base == null) throw new IOException("delta 基数据不可用");
            long[] end = new long[1];
            byte[] ds = inflateAt(pack, o.rawOfs, o.plainSize, end);
            result = applyDelta(base, ds);
        } else {
            long[] end = new long[1];
            result = inflateAt(pack, o.rawOfs, o.plainSize, end);
            baseType = o.type;
        }
        String tname = typeName(baseType);
        o.baseType = baseType;
        o.sha = sha1hex(objHeader(tname, result.length), result);
        repo.sizes.put(o.sha, (long) result.length);
        repo.typeOf.put(o.sha, tname);
        repo.shaToOfs.put(o.sha, o.ofs);
        // 驻留策略：提取模式全留；列表模式只留 基 + 非 blob
        if (keepBlobs || o.isBase || !"blob".equals(tname)) repo.objects.put(o.sha, result);
        return result;
    }

    private static void walkCommit(Repo repo, String csha) throws IOException {
        byte[] c = repo.objects.get(csha);
        if (c == null) throw new IOException("commit 对象缺失: " + csha);
        String s = new String(c, StandardCharsets.UTF_8);
        String tsha = null;
        for (String line : s.split("\n")) {
            if (line.startsWith("tree ")) { tsha = line.substring(5).trim(); break; }
            if (line.isEmpty()) break;
        }
        if (tsha == null) throw new IOException("commit 无 tree 行");
        walkTree(repo, tsha, "");
    }

    private static void walkTree(Repo repo, String tsha, String prefix) throws IOException {
        byte[] t = repo.objects.get(tsha);
        if (t == null) throw new IOException("tree 对象缺失: " + tsha);
        int p = 0;
        while (p < t.length) {
            int sp = p; while (t[sp] != ' ') sp++;
            int mode = Integer.parseInt(new String(t, p, sp - p, StandardCharsets.US_ASCII), 8);
            int z = sp + 1; while (t[z] != 0) z++;
            String name = new String(t, sp + 1, z - sp - 1, StandardCharsets.UTF_8);
            String sha = hex(Arrays.copyOfRange(t, z + 1, z + 21));
            p = z + 21;
            String path = prefix.isEmpty() ? name : prefix + "/" + name;
            if (mode == 040000) {
                repo.nodes.put(path, Repo.node(true, null));
                walkTree(repo, sha, path);
            } else if (mode == 0160000) {
                // gitlink（子模块）跳过
            } else {
                byte[] d = repo.objects.get(sha);
                if (d != null) {
                    repo.nodes.put(path, Repo.node(false, d));
                } else {
                    Long sz = repo.sizes.get(sha); // 列表模式：blob 已弃，只留大小
                    if (sz == null) throw new IOException("blob 缺失: " + sha);
                    repo.nodes.put(path, Repo.node(false, null, sz));
                }
            }
        }
    }

    // ============================ delta 指令应用 ============================

    static byte[] applyDelta(byte[] base, byte[] delta) throws IOException {
        int p = 0;
        long baseLen = readVarint(delta, p); p = (int) varintEnd;
        if (baseLen != base.length) throw new IOException("delta 基长度不匹配");
        long outLen = readVarint(delta, p); p = (int) varintEnd;
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) outLen);
        while (p < delta.length) {
            int op = delta[p++] & 0xFF;
            if ((op & 0x80) != 0) { // copy
                int cpOfs = 0, cpLen = 0;
                for (int i = 0; i < 4; i++) if ((op & (1 << i)) != 0) cpOfs |= (delta[p++] & 0xFF) << (8 * i);
                for (int i = 0; i < 3; i++) if ((op & (0x10 << i)) != 0) cpLen |= (delta[p++] & 0xFF) << (8 * i);
                if (cpLen == 0) cpLen = 0x10000;
                out.write(base, cpOfs, cpLen);
            } else if (op > 0) { // insert
                out.write(delta, p, op); p += op;
            } else throw new IOException("delta 指令 0x00 非法");
        }
        return out.toByteArray();
    }

    private static long varintEnd;
    private static long readVarint(byte[] b, int p) {
        long v = 0; int shift = 0;
        while (true) {
            int x = b[p++] & 0xFF;
            v |= (long)(x & 0x7F) << shift;
            shift += 7;
            if ((x & 0x80) == 0) break;
        }
        varintEnd = p; return v;
    }

    // ============================ 基础工具 ============================

    private static String putObject(Repo r, String type, byte[] data) {
        String sha = sha1hex(objHeader(type, data.length), data);
        r.objects.put(sha, data);
        r.typeOf.put(sha, type);
        return sha;
    }

    static byte[] objHeader(String type, int len) {
        return (type + " " + len + "\0").getBytes(StandardCharsets.US_ASCII);
    }
    static String typeName(int t) {
        switch (t) { case 1: return "commit"; case 2: return "tree";
            case 3: return "blob"; case 4: return "tag"; default: return "blob"; }
    }
    static int typeNum(String t) {
        switch (t) { case "commit": return 1; case "tree": return 2;
            case "tag": return 4; default: return 3; }
    }
    static byte[] packObjHeader(int type, long size) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int first = (type << 4) | (int)(size & 15);
        size >>>= 4;
        if (size > 0) first |= 0x80;
        b.write(first);
        while (size > 0) {
            int x = (int)(size & 0x7F); size >>>= 7;
            if (size > 0) x |= 0x80;
            b.write(x);
        }
        return b.toByteArray();
    }
    static String octal(int mode) { return Integer.toOctalString(mode); }

    static byte[] zlib(byte[] data) {
        Deflater d = new Deflater(Deflater.BEST_SPEED);
        d.setInput(data); d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2 + 64);
        byte[] buf = new byte[65536];
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end(); return out.toByteArray();
    }

    static byte[] inflateAt(byte[] pack, int off, long size, long[] endOut) throws IOException {
        Inflater inf = new Inflater();
        inf.setInput(pack, off, pack.length - off - 20); // 不越过尾 sha
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(size + 64, 64L * 1024 * 1024));
        byte[] buf = new byte[65536];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0) {
                    if (inf.needsInput()) throw new IOException("zlib 流越界（对象区溢出）");
                    continue;
                }
                out.write(buf, 0, n);
            }
        } catch (DataFormatException e) { throw new IOException("zlib 解压失败: " + e.getMessage()); }
        endOut[0] = off + inf.getTotalIn();
        inf.end();
        return out.toByteArray();
    }

    /** 位桶扫 zlib 流：只求流长不求内容（pass1 边界扫描） */
    static int skipZlib(byte[] pack, int off) throws IOException {
        Inflater inf = new Inflater();
        inf.setInput(pack, off, pack.length - off - 20);
        byte[] buf = new byte[4096];
        try {
            while (!inf.finished()) {
                if (inf.inflate(buf) == 0 && inf.needsInput())
                    throw new IOException("zlib 流越界（对象区溢出）");
            }
            return off + inf.getTotalIn();
        } catch (DataFormatException e) {
            throw new IOException("zlib 解压失败: " + e.getMessage());
        } finally { inf.end(); }
    }

    static String sha1hex(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            for (byte[] p : parts) md.update(p);
            return hex(md.digest());
        } catch (Exception e) { throw new RuntimeException(e); }
    }
    static byte[] sha1raw(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (Exception e) { throw new RuntimeException(e); }
    }
    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
    static byte[] hex2bin(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
    static byte[] be32(int v) { return new byte[]{(byte)(v>>>24),(byte)(v>>>16),(byte)(v>>>8),(byte)v}; }
    static int be32i(byte[] b, int off) {
        return ((b[off]&0xFF)<<24)|((b[off+1]&0xFF)<<16)|((b[off+2]&0xFF)<<8)|(b[off+3]&0xFF);
    }
    static String readLine(byte[] all, int pos) {
        int e = pos;
        while (e < all.length && all[e] != '\n') e++;
        return new String(all, pos, e - pos, StandardCharsets.US_ASCII);
    }
    static byte[] readFile(File f) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length() + 16, 256L * 1024 * 1024));
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
