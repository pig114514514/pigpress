package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;
import com.github.junrar.Archive;
import com.github.junrar.rarfile.FileHeader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * RAR 格式处理器 — 仅解压 (使用 junrar)
 * RAR 是专有格式，没有开源的压缩实现
 */
public class RarHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.RAR; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, "RAR 是专有格式，不支持压缩（请用 ZIP 或 7z）");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        // RAR5 签名检测: Rar!\x1A\x07\x01\x00（RAR4 是 \x00 结尾）。junrar 仅支持 RAR4
        try (InputStream probe = new java.io.FileInputStream(inputPath)) {
            byte[] sig = new byte[8];
            int n = probe.read(sig);
            if (n >= 8 && sig[0]=='R' && sig[1]=='a' && sig[2]=='r' && sig[3]=='!'
                    && sig[4]==0x1A && sig[5]==0x07 && (sig[6] & 0xFF)==0x01) {
                extractRar5(inputPath, outputPath, callback);
                return;
            }
        } catch (Exception ignored) {}

        try (Archive archive = new Archive(new File(inputPath))) {
            FileHeader fh;
            while ((fh = archive.nextFileHeader()) != null) {
                File outFile = new File(outputPath, fh.getFileNameString().replace('\\', '/'));

                // 防止路径穿越
                String canonicalDest = outFile.getCanonicalPath();
                String canonicalBase = new File(outputPath).getCanonicalPath();
                if (!canonicalDest.startsWith(canonicalBase)) continue;

                if (fh.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    outFile.getParentFile().mkdirs();
                    try (FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {
                        archive.extractFile(fh, fos);
                    }
                    callback.onLog("已解压: " + fh.getFileNameString());
                }
            }
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            // junrar 中途失败（CRC/损坏/异常）— 用 unrar -kb 做残骸抢救兜底
            String msg = e.getMessage();
            callback.onLog("junrar 失败: " + e.getClass().getSimpleName()
                + (msg != null ? ": " + msg : "") + "，切换 unrar 引擎抢救");
            extractUnrar(inputPath, outputPath, callback, true);
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        // RAR5 → arc CLI；RAR4 → junrar
        try (InputStream probe = new java.io.FileInputStream(archivePath)) {
            byte[] sig = new byte[8];
            int n = probe.read(sig);
            if (n >= 8 && sig[0]=='R' && sig[1]=='a' && sig[2]=='r' && sig[3]=='!'
                    && sig[4]==0x1A && sig[5]==0x07 && (sig[6] & 0xFF)==0x01) {
                // v1.47.43: RAR5 优先进程内解析（免起 CLI 进程，速度对齐 MT）；
                // 解析为空（加密头/非常规结构）再回落 arc CLI
                List<ArchiveEntry> inProc = new ArrayList<>();
                for (Rar5Lister.Entry e : Rar5Lister.list(archivePath))
                    inProc.add(new ArchiveEntry(e.name, e.size, -1, e.dir, e.mtime));
                if (!inProc.isEmpty()) return inProc;
                return listEntriesRar5(archivePath);
            }
        } catch (Exception ignored) {}
        // dev223: RAR4 弃 junrar 做列表（死循环实锤 CloudMusic.rar）→ 自研 seek 头解析
        // dev292g: 回落链砍 arc CLI（12-20 日志实锤：对非规范 RAR4 磨满 15s 强杀，吃光超时预算）
        //   → 直落 7zz 官方内核（秒级）；junrar 兜底已退役
        List<ArchiveEntry> rar4 = new ArrayList<>();
        try {
            long t0 = android.os.SystemClock.elapsedRealtime();
            for (Rar4Lister.Entry e : Rar4Lister.list(archivePath))
                rar4.add(new ArchiveEntry(e.name, e.size, -1, e.dir, e.mtime));
            try { com.pigpress.core.LogSession.write("[Rar4] " + new File(archivePath).getName()
                    + " list=" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms entries=" + rar4.size()); } catch (Throwable ignored2) {}
        } catch (Throwable ignored2) {}
        if (!rar4.isEmpty()) return rar4;
        return listEntriesJunrar(archivePath);   // 已是 7zz 实现（dev292e 改名保留）
    }

    // ===== RAR5 via unrar 原生引擎（残骸抢救 + .rev 重建） =====

    // v1.47.1: 分卷正则抽公共常量（多处复用，防"复制正则必漏改"复发）
    private static final java.util.regex.Pattern P_PART_VOL =
        java.util.regex.Pattern.compile("^(.*)\\.part(\\d+)\\.rar$", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static java.util.regex.Pattern partVolPattern(String base) {
        return java.util.regex.Pattern.compile("^" + java.util.regex.Pattern.quote(base)
            + "\\.part(\\d+)\\.rar$", java.util.regex.Pattern.CASE_INSENSITIVE);
    }
    private static java.util.regex.Pattern partRevPattern(String base) {
        return java.util.regex.Pattern.compile("^" + java.util.regex.Pattern.quote(base)
            + "\\.part(\\d+)\\.rev$", java.util.regex.Pattern.CASE_INSENSITIVE);
    }

    /**
     * unrar 引擎解压（支持 RAR4/RAR5、分卷、.rev 恢复卷）。
     * -kb = keep broken：坏块跳过继续解，能捞多少捞多少。
     * 退出码: 0=成功 1=有警告 3=CRC 错误（配合 -kb 已尽力恢复） 其余=失败
     */
    private void extractUnrar(String inputPath, String outputPath, ProgressCallback callback, boolean salvage) {
        new File(outputPath).mkdirs();
        logVolumeInfo(inputPath, callback);
        reconstructMissingVolumes(inputPath, callback);
        // 同名文件策略：非覆盖模式先解到暂存区再按策略合并
        boolean stage = com.pigpress.core.engine.ExtractOptions.needStaging();
        File workDir = stage ? com.pigpress.core.engine.ExtractOptions.stageDir() : null;
        if (stage && workDir == null) { stage = false; workDir = new File(outputPath); } // 暂存不可用→直解
        workDir.mkdirs();
        try {
            List<String> cmd = new ArrayList<>(java.util.Arrays.asList(
                com.pigpress.core.engine.NativeTools.tool("unrar"), "x",
                "-y", "-o+", "-kb", inputPath, workDir.getAbsolutePath() + "/"));
            if (callback.isCancelled()) { callback.onComplete(outputPath, false, "已取消"); return; }
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder err = new StringBuilder();
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("已解压") || line.startsWith("ERR")) err.append(line).append('\n');
                if (callback.isCancelled()) { p.destroyForcibly(); callback.onComplete(outputPath, false, "已取消"); return; }
            }
            int code = p.waitFor();
            boolean salvaged = code == 1 || code == 3;
            if (code == 0 || salvaged) {
                if (stage) com.pigpress.core.engine.ExtractOptions.mergeStaged(workDir, new File(outputPath), callback);
                if (salvaged) {
                    // 有损坏但 -kb 已写出能恢复的部分 — 算抢救成功
                    callback.onLog("⚠ 检测到损坏数据，已启用残骸抢救（能恢复的部分已写出）");
                }
                callback.onComplete(outputPath, true, null);
            } else if (salvage) {
                // 兜底失败（如加密包），不再重试
                callback.onComplete(outputPath, false, "unrar 解压失败 (退出码 " + code + ")"
                    + (code == 11 ? "：密码错误或已加密" : code == 13 ? "：压缩包格式无效/严重损坏" : ""));
            } else {
                callback.onComplete(outputPath, false, "RAR 解压失败 (退出码 " + code + ")"
                    + (code == 11 ? "：密码错误或已加密" : "：文件可能损坏或加密"));
            }
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private void extractRar5(String inputPath, String outputPath, ProgressCallback callback) {
        // RAR5 全权交给 unrar 引擎（libarchive arc 遇坏块会整体中断，unrar -kb 可抢救）
        extractUnrar(inputPath, outputPath, callback, false);
    }

    /**
     * 分卷信息探测 — 纯文件名规则（xxx.partNN.rar / xxx.rNN / .rev）。
     * 在解压前把分卷全貌打进日志，让用户知道"解的是一套什么"。
     */
    private void logVolumeInfo(String inputPath, ProgressCallback callback) {
        try {
            File f = new File(inputPath);
            String name = f.getName();
            File dir = f.getParentFile();
            if (dir == null || !dir.canRead()) return;

            // 新式命名: xxx.partNN.rar
            java.util.regex.Matcher m = P_PART_VOL.matcher(name);
            if (m.matches()) {
                String base = m.group(1);
                File[] siblings = dir.listFiles();
                if (siblings == null) return;
                List<Integer> parts = new ArrayList<>();
                List<Integer> revs = new ArrayList<>();
                java.util.regex.Pattern pVol = partVolPattern(base);
                java.util.regex.Pattern pRev = partRevPattern(base);
                for (File s : siblings) {
                    java.util.regex.Matcher mv = pVol.matcher(s.getName());
                    if (mv.matches()) parts.add(Integer.parseInt(mv.group(1)));
                    java.util.regex.Matcher mr = pRev.matcher(s.getName());
                    if (mr.matches()) revs.add(Integer.parseInt(mr.group(1)));
                }
                if (parts.isEmpty()) return;
                java.util.Collections.sort(parts);
                int cur = Integer.parseInt(m.group(2));
                // 推断完整序列 1..max，找出缺失卷
                int max = parts.get(parts.size() - 1);
                StringBuilder missing = new StringBuilder();
                int missingCount = 0;
                for (int i = 1; i <= max; i++) {
                    if (!parts.contains(i)) {
                        if (missingCount > 0) missing.append(", ");
                        missing.append(base).append(".part").append(i).append(".rar");
                        missingCount++;
                    }
                }
                StringBuilder revStr = new StringBuilder();
                for (int i = 0; i < revs.size(); i++) {
                    if (i > 0) revStr.append(", ");
                    revStr.append("part").append(revs.get(i)).append(".rev");
                }
                callback.onLog("📚 分卷归档: 共 " + (parts.size() + missingCount) + " 卷，在盘 " + parts.size()
                    + " 卷（当前解 part" + cur + "）");
                if (missingCount > 0) {
                    callback.onLog("❌ 缺失 " + missingCount + " 卷: " + missing);
                    callback.onLog(revs.size() > 0
                        ? "🛠 发现恢复卷 " + revs.size() + " 个（" + revStr + "）— 尝试自动重建缺失卷"
                        : "⚠ 无恢复卷 (.rev) — 缺失卷中的文件将无法解出（其余文件正常抢救）");
                } else {
                    if (revs.size() > 0) callback.onLog("🛠 附带恢复卷 " + revs.size() + " 个（" + revStr + "）— 本轮无需动用");
                    callback.onLog("✅ 分卷齐全");
                }
                return;
            }

            // 旧式命名: xxx.rar + xxx.r00/r01...（只报数量）
            String lower = name.toLowerCase();
            boolean isMainOld = lower.endsWith(".rar");
            if (isMainOld && dir.isDirectory()) {
                String stem = name.substring(0, name.length() - 4);
                File[] siblings = dir.listFiles();
                if (siblings == null) return;
                int oldParts = 0, revs = 0;
                for (File s : siblings) {
                    String sl = s.getName().toLowerCase();
                    if (sl.startsWith(stem.toLowerCase() + ".r") && sl.endsWith(".rev")) revs++;
                    else if (sl.startsWith(stem.toLowerCase() + ".r")
                             && sl.length() == stem.length() + 4
                             && sl.matches(".*\\.r\\d{2}")) oldParts++;
                }
                if (oldParts > 0 || revs > 0) {
                    callback.onLog("📚 分卷归档: 主卷 + " + oldParts + " 个后续卷 (.r00 式)，恢复卷 " + revs + " 个");
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * v1.47.1: .rev 恢复卷重建研判 — unrar 解压路径内建自动重建
     * （缺卷打不开时自动 RecVolumesRestore 补卷再续解，vendor 源码 volume.cpp:98 实证），
     * 无需也不可手动调 rc（unrar 命令表只有 P/X/E/T，rc 是 RAR 全家桶专属）。
     * 这里只做前置研判：冗余够→预告自动重建；冗余不足→提前告知别抱幻想。
     */
    private void reconstructMissingVolumes(String inputPath, ProgressCallback callback) {
        try {
            File f = new File(inputPath);
            java.util.regex.Matcher m = P_PART_VOL.matcher(f.getName());
            if (!m.matches()) return;
            String base = m.group(1);
            File dir = f.getParentFile();
            if (dir == null || !dir.canRead()) return;

            File[] siblings = dir.listFiles();
            if (siblings == null) return;
            List<Integer> parts = new ArrayList<>();
            int revCount = 0;
            java.util.regex.Pattern pVol = partVolPattern(base);
            java.util.regex.Pattern pRev = partRevPattern(base);
            for (File s : siblings) {
                java.util.regex.Matcher mv = pVol.matcher(s.getName());
                if (mv.matches()) { parts.add(Integer.parseInt(mv.group(1))); continue; }
                if (pRev.matcher(s.getName()).matches()) revCount++;
            }
            if (parts.isEmpty() || revCount == 0) return;
            java.util.Collections.sort(parts);
            int max = parts.get(parts.size() - 1);
            int missing = 0;
            for (int i = 1; i <= max; i++) if (!parts.contains(i)) missing++;
            if (missing == 0) return;
            if (revCount >= missing) {
                callback.onLog("🛠 恢复卷冗余充足（" + revCount + " ≥ " + missing + "）— 解压中自动重建缺失卷");
            } else {
                callback.onLog("⚠ 缺失 " + missing + " 卷但仅 " + revCount + " 个恢复卷 — 冗余不足，重建不可行");
            }
        } catch (Throwable ignored) {}
    }

    private List<ArchiveEntry> listEntriesRar5(String archivePath) {
        List<ArchiveEntry> entries = new ArrayList<>();
        Process p = null;
        try {
            List<String> cmd = java.util.Arrays.asList(
                com.pigpress.core.engine.NativeTools.tool("arc"), "l", archivePath);
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            // v1.47.42: 防 CLI 等 stdin 挂死——关输入、15s 定时强杀（高考报名日实测：卡死整个执行器）
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            final Process pp = p;
            java.util.concurrent.ScheduledFuture<?> kill =
                    LIST_KILLER.schedule(pp::destroyForcibly, 15, java.util.concurrent.TimeUnit.SECONDS);
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                try {
                    long size = Long.parseLong(line.substring(0, tab).trim());
                    String name = line.substring(tab + 1);
                    boolean isDir = name.endsWith("/") || name.endsWith("\\");
                    if (isDir) name = name.substring(0, name.length() - 1);
                    entries.add(new ArchiveEntry(name, size, -1, isDir, 0));
                } catch (NumberFormatException ignored) {}
            }
            if (!p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return entries; // 已读到的行也算部分成果
            }
            kill.cancel(false);
        } catch (Throwable ignored) {
        } finally {
            if (p != null) p.destroy();
        }
        return entries;
    }

    /** v1.47.42: 列表进程的定时强杀器（防 CLI 等 stdin/交互挂死堵住整个后台执行器） */
    private static final java.util.concurrent.ScheduledExecutorService LIST_KILLER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "rar-list-killer"); t.setDaemon(true); return t;
            });

    /** dev292d: 列表兜底退役 junrar（CloudMusic.rar 死循环钉子户）→ 7zz l -slt -ba（官方 RAR 内核，损坏/加密头最健壮） */
    private List<ArchiveEntry> listEntriesJunrar(String archivePath) {
        List<ArchiveEntry> entries = new ArrayList<>();
        String tool = com.pigpress.core.engine.SevenZzRunner.tool();
        if (tool == null || !com.pigpress.core.engine.SevenZzRunner.available()) return entries;
        Process p = null;
        try {
            List<String> cmd = java.util.Arrays.asList(tool, "l", "-slt", "-ba", archivePath);
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            final Process pp = p;
            java.util.concurrent.ScheduledFuture<?> kill =
                    LIST_KILLER.schedule(pp::destroyForcibly, 15, java.util.concurrent.TimeUnit.SECONDS);
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String line;
            String curPath = null; long curSize = 0; boolean curDir = false;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("Path = ")) {
                    curPath = line.substring(7);
                } else if (line.startsWith("Size = ")) {
                    try { curSize = Long.parseLong(line.substring(7).trim()); } catch (NumberFormatException ig) {}
                } else if (line.startsWith("Folder = ") && line.endsWith("+")) {
                    curDir = true;
                } else if (line.startsWith("Attributes = ") && line.contains("D")) {
                    curDir = true;   // 部分版本无 Folder 字段，Attributes 含 D 即目录
                } else if (line.isEmpty()) {
                    // 一个条目结束（-slt 每条目后空行）
                    if (curPath != null) {
                        boolean isDir = curDir || curPath.endsWith("/") || curPath.endsWith("\\");
                        String n = isDir ? curPath.substring(0, curPath.length() - 1) : curPath;
                        n = n.replace('\\', '/');
                        if (!n.isEmpty()) entries.add(new ArchiveEntry(n, isDir ? 0 : curSize, -1, isDir, 0));
                    }
                    curPath = null; curSize = 0; curDir = false;
                }
            }
            if (curPath != null) {   // 流结束没等到尾空行，残条目也收
                boolean isDir = curDir || curPath.endsWith("/") || curPath.endsWith("\\");
                String n = curPath.replace('\\', '/');
                if (!n.isEmpty()) entries.add(new ArchiveEntry(n, isDir ? 0 : curSize, -1, isDir, 0));
            }
            p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS);
            kill.cancel(false);
        } catch (Throwable ignored) {
        } finally {
            if (p != null) p.destroy();
        }
        return entries;
    }
}
