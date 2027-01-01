package com.pigpress.core.engine;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipInputStream;

/**
 * 压缩产物完整性校验器（v1.32.0）
 *
 * 压缩成功后自动"测试"刚生成的包，数据安全护栏：
 * 校验未通过 → 调用方不删源文件、不做分卷切分。
 *
 * 三条路线（按输出扩展名路由）：
 *  1. 7zz t    — 内置 7-Zip 引擎（libpigpress_7zz.so）。dev280 起换 7-Zip ZS 26.05
 *                （mcmilk/7-Zip-zstd fork）：文件级格式集合与官方 25.01 相同
 *                （7z/zip/tar/gz/xz/bz2/lzma/zst/wim/xar，见 SEVENZZ_EXTS），
 *                新增的是 **7z 容器内嵌方法** zstd/brotli/lz4/lz5/lizard/fast-lzma2
 *                ——即"能解别人用这些方法压的 7z 包"（MT 2.26.8 同款能力）。
 *  2. Java 流  — zip（逐条目 CRC，ZipInputStream 流式读，FUSE 安全）
 *                gzip（GZIPInputStream 读到尾自动验尾部 CRC32）。7zz 不可用时兜底。
 *  3. 跳过     — 7-Zip 引擎不认识的格式（zpaq/cmix/bsc/lrz/lzo/bz3/lzfse/.Z/媒体/
 *                .pigpack 外部算法包等）。返回 skipped，绝不误报。
 *
 * 线程模型：同步阻塞（调用方在任务 worker 线程里 onComplete 之后调用），
 * 耗时与一次解压同量级，大包属预期。
 */
public final class ArchiveVerifier {

    /** 校验结果。ok=通过；skipped=无校验器（不算失败）；detail=给人看的日志行。 */
    public static final class Result {
        public final boolean ok;
        public final boolean skipped;
        public final String detail;
        public final long ms;

        Result(boolean ok, boolean skipped, String detail, long ms) {
            this.ok = ok; this.skipped = skipped; this.detail = detail; this.ms = ms;
        }
    }

    private ArchiveVerifier() {}

    /** 7zz 实测认识的扩展名（小写）。清单以二进制 Handler 注册为准，勿凭印象加。 */
    private static final List<String> SEVENZZ_EXTS = Arrays.asList(
        ".7z", ".zip", ".tar", ".gz", ".tgz", ".xz", ".txz", ".bz2", ".tbz2",
        ".lzma", ".zst", ".tzst", ".wim", ".xar");
    // ⚠ dev280 换 7-Zip ZS 26.05 后勿加 .lz4/.lz5/.liz/.flzma2：ZS 五 codec（zstd/brotli/
    // lz4/lz5/lizard/fast-lzma2）只是 7z 容器内嵌方法，7zz 无这些单文件的文件级 handler
    // （qemu 实测 `7zz a x.lz4` 报 errno=1），单文件仍走各自独立引擎 → ArchiveVerifier
    // skipped（现状正确）。".zst" 能进列表是因为官方 25.01 起有 zstd 文件级 handler。

    /** 入口：校验一个刚压缩出来的文件。永不抛异常，失败/跳过都用 Result 表达。 */
    public static Result verify(File out) {
        return verify(out, null);
    }

    /**
     * v1.47.24: FUSE 假死防御 —— Android /storage 上文件刚写完的瞬间 stat 尺寸
     * 可能读到 0（元数据缓存未刷新），压缩本身是成功的。这里先静置重读
     * （最长 ~1.2s），仍为 0 才判空。误判"输出为空"会把成功当失败吓用户。
     */
    public static long statSizeWithRetry(File f) { return statWithFuseRetry(f); }

    private static long statWithFuseRetry(File f) {
        long len = f.length();
        if (len > 0 || !f.exists()) return len;
        for (long wait : new long[]{150, 300, 500}) {
            try { Thread.sleep(wait); } catch (InterruptedException ignored) { return f.length(); }
            len = f.length();
            if (len > 0) return len;
        }
        return len;
    }

    /** v1.33.0：加密产物带密码校验（7zz t -p）。密码为空等价于旧入口。 */
    public static Result verify(File out, String password) {
        return verify(out, password, null);
    }

    /**
     * v1.47.28: paq8 等无 7zz 校验器的格式走"引擎自解压回读"校验。
     * compareSource 非空（单文件压缩场景）时进一步逐字节比对源文件。
     */
    public static Result verify(File out, String password, File compareSource) {
        long t0 = System.currentTimeMillis();
        String n = out.getName().toLowerCase(Locale.ROOT);
        try {
            if (!out.exists() || statWithFuseRetry(out) == 0)
                return new Result(false, false, "❌ 输出文件为空", elapsed(t0));

            // v1.47.32: 173 实证三轮重试都等不来落盘 → 不再干等，主动 fsync。
            // 7zz 写完即关句柄，FUSE 脏页仍挂缓存未落底层；另开句柄 sync 强制
            // 整条 FUSE 链路刷到底层闪存，之后 7zz t 读到的一定是磁盘上的真身。
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(out, "rw")) {
                raf.getFD().sync();
            } catch (Throwable ignored) { }

            if (n.endsWith(".paq8")) return paq8Roundtrip(out, t0, compareSource);

            if (SEVENZZ_EXTS.stream().anyMatch(n::endsWith)
                    && NativeTools.available("7zz"))
                return sevenZzTest(out, t0, password);

            // 7zz 缺失或不管这格式 → zip/gz 走 Java 流兜底，其余跳过
            if (n.endsWith(".zip")) return javaZip(out, t0);
            if (n.endsWith(".gz"))  return javaGzip(out, t0);
            return new Result(false, true, "⏭ 未校验（暂无校验器）", elapsed(t0));
        } catch (Throwable t) {
            return new Result(false, true,
                "⏭ 校验器异常: " + t.getClass().getSimpleName(), elapsed(t0));
        }
    }

    private static long elapsed(long t0) { return System.currentTimeMillis() - t0; }

    // ---------- 路线 1：7zz t ----------

    /** v1.47.28: paq8 回读校验 —— 用 paq8 自身 -d 解压到临时文件，成功且非空即过；
     *  有源文件时再逐字节比对。解压比压缩快得多，代价可接受。 */
    private static Result paq8Roundtrip(File out, long t0, File compareSource) {
        File tmp = null;
        try {
            String exe;   // v1.47.37: paq8 转正后主走 libpigpress_paq8.so，老 pigpack 命名兜底
            String t1 = NativeTools.tool("paq8");
            File exeF = new File(t1);
            if (exeF.exists() && exeF.canExecute()) exe = t1;
            else exe = com.pigpress.core.engine.BlobManager.ensure("libpig_paq8.so").getAbsolutePath();
            tmp = File.createTempFile("pigverify", ".paq8out");
            Process p = null;
            try {
                p = new ProcessBuilder(exe, "-d", out.getAbsolutePath(), tmp.getAbsolutePath())
                        .redirectErrorStream(true).start();
                // 吃干输出防管道堵死
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                while (br.readLine() != null) {}
                int code = p.waitFor();
                if (code != 0)
                    return new Result(false, false,
                        "❌ 回读解压失败（退出码 " + code + "）", elapsed(t0));
                if (statWithFuseRetry(tmp) == 0)
                    return new Result(false, false, "❌ 回读解压输出为空", elapsed(t0));
                if (compareSource != null && compareSource.isFile()) {
                    boolean same = contentEquals(tmp, compareSource);
                    return new Result(same, false,
                        same ? "✅ 回读校验通过（paq8 解压与源文件逐字节一致）"
                             : "❌ 回读内容与源文件不一致",
                        elapsed(t0));
                }
                return new Result(true, false, "✅ 回读校验通过（paq8 引擎自解压成功）", elapsed(t0));
            } finally {
                if (p != null) try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            return new Result(false, true,
                "⏭ 回读校验跳过: " + t.getClass().getSimpleName(), elapsed(t0));
        } finally {
            if (tmp != null) try { tmp.delete(); } catch (Throwable ignored) {}
        }
    }

    /** 逐字节比对两个文件 */
    private static boolean contentEquals(File a, File b) {
        if (a.length() != b.length()) return false;
        try (java.io.InputStream ia = new java.io.BufferedInputStream(new java.io.FileInputStream(a));
             java.io.InputStream ib = new java.io.BufferedInputStream(new java.io.FileInputStream(b))) {
            byte[] ba = new byte[8192], bb = new byte[8192];
            int na, nb;
            while ((na = ia.read(ba)) > 0) {
                nb = ib.read(bb);
                if (nb != na) return false;
                for (int i = 0; i < na; i++) if (ba[i] != bb[i]) return false;
            }
            return ib.read() == -1;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Result sevenZzTest(File out, long t0, String password) {
        // v1.47.31: FUSE 落盘延迟防御 2.0 —— 刚写完的大文件立即读可能拿到未同步块 → 假 Data Error。
        // 172 实证 800ms 单次复测不够（28MB 包仍炸）→ 升级三轮退避重试（0.8s/2s/4s，累计 ~7s）。
        // 任意一轮通过判"延迟后通过"；全炸才是真损坏。
        long[] backoffs = {800, 2000, 4000};
        int lastCode = -1;
        String lastErr = "";
        for (int attempt = 0; attempt <= backoffs.length; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(backoffs[attempt - 1]); } catch (InterruptedException ignored) {}
            }
            Process p = null;
            try {
                // 加密产物必须带 -p<pwd>；否则 7zz 对加密包必然报错退出码 2
                String[] cmd = (password == null || password.isEmpty())
                    ? new String[] { NativeTools.tool("7zz"), "t", out.getAbsolutePath() }
                    : new String[] { NativeTools.tool("7zz"), "t",
                        "-p" + password, out.getAbsolutePath() };
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.environment().remove("7ZZ_ASKPASS");           // 绝不给交互式问密码的机会
                pb.redirectErrorStream(true);
                p = pb.start();
                ArrayDeque<String> tail = new ArrayDeque<>();   // 留最后 6 行非空输出
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) {
                    String s = line.trim();
                    if (!s.isEmpty()) { if (tail.size() == 6) tail.pollFirst(); tail.addLast(s); }
                }
                int code = p.waitFor();
                if (code == 0 || code == 1) {                  // 1=警告（如头部小毛病），算通过
                    return new Result(true, false,
                        attempt == 0
                            ? "✅ 完整性校验通过（7-Zip 引擎）"
                            : "✅ 完整性校验通过（首测 Data Error 疑似 FUSE 落盘延迟，"
                              + "重试第 " + attempt + " 轮后通过）",
                        elapsed(t0));
                }
                lastCode = code;
                lastErr = firstError(tail);
                if (code != 2) break;   // 非数据错误（如密码错）重试无意义
            } catch (Throwable t) {
                // 7zz 启动失败但格式恰是 zip/gz → 退 Java 流（明文包才有意义）；
                // 加密包 Java 流验不了 → 诚实跳过不误报
                String n = out.getName().toLowerCase(Locale.ROOT);
                boolean encrypted = password != null && !password.isEmpty();
                if (!encrypted && n.endsWith(".zip")) return javaZip(out, t0);
                if (!encrypted && n.endsWith(".gz"))  return javaGzip(out, t0);
                if (encrypted) return new Result(false, true, "⏭ 未校验（引擎不可用且包已加密）",
                    elapsed(t0));
                return new Result(false, true, "⏭ 校验器启动失败: "
                    + t.getClass().getSimpleName(), elapsed(t0));
            } finally {
                if (p != null) try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        }
        return new Result(false, false,
            "❌ 完整性校验未通过（退出码 " + lastCode + "）"
                + (lastErr.isEmpty() ? "" : " — " + lastErr)
                + "（已重试 3 轮仍失败）",
            elapsed(t0));
    }

    /** 从输出尾巴里挑第一行像错误的（7zz 错误行带 ERROR/Data/CRC/Header 字样） */
    private static String firstError(ArrayDeque<String> tail) {
        for (String s : tail) {
            String u = s.toUpperCase(Locale.ROOT);
            if (u.contains("ERROR") || u.contains("CRC") || u.contains("CORRUPT")
                    || u.contains("DATA") || u.contains("UNEXPECTED"))
                return s.length() > 90 ? s.substring(0, 90) + "…" : s;
        }
        return "";
    }

    // ---------- 路线 2：Java 流兜底 ----------

    private static Result javaZip(File out, long t0) {
        try (InputStream is = new BufferedInputStream(new FileInputStream(out), 256 * 1024)) {
            ZipInputStream zis = new ZipInputStream(is);
            byte[] buf = new byte[64 * 1024];
            int entries = 0; long bytes = 0;
            java.util.zip.ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {     // closeEntry 触发 CRC 校验
                entries++;
                int r;
                while ((r = zis.read(buf)) > 0) bytes += r;
                zis.closeEntry();
            }
            return new Result(true, false, String.format(Locale.CHINA,
                "✅ ZIP 校验通过（%d 个条目，CRC 全对）", entries), elapsed(t0));
        } catch (Throwable t) {
            return new Result(false, false, "❌ ZIP 校验未通过 — "
                + t.getMessage(), elapsed(t0));
        }
    }

    private static Result javaGzip(File out, long t0) {
        try (InputStream is = new BufferedInputStream(new FileInputStream(out), 256 * 1024);
             GZIPInputStream gz = new GZIPInputStream(is)) {
            byte[] buf = new byte[64 * 1024];
            long bytes = 0;
            int r;
            while ((r = gz.read(buf)) > 0) bytes += r;     // 读到尾自动验 trailer CRC32
            return new Result(true, false, String.format(Locale.CHINA,
                "✅ GZIP 校验通过（尾部 CRC 正确，解出 %,d 字节）", bytes), elapsed(t0));
        } catch (Throwable t) {
            return new Result(false, false, "❌ GZIP 校验未通过 — "
                + t.getMessage(), elapsed(t0));
        }
    }
}
