package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * LRZIP — Long Range ZIP（Con Kolivas），GPL-2.0
 * rzip 超远距离去重（GB 级窗口）+ LZMA 二段压缩，大文件/高冗余场景压缩率狠
 * 原生可执行文件（ARM64，骇爪供包）打包于 jniLibs
 * 依赖: liblz4.so / liblzo2.so / libbz2.so.1.0 / libz.so.1（均在 jniLibs）
 *
 * lrzip CLI 只吃真实文件路径 → 直接 -o 指定输出，失败即删残留
 */
public class LrzHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.LRZIP;
    }

    private static List<String> run(List<String> cmd, long hintSize,
                                    ProgressCallback callback, String phase) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            int lastPct = -1;
            while ((line = br.readLine()) != null) {
                // lrzip 进度形如: Total: 45%
                int i = line.lastIndexOf(':');
                if (i >= 0 && line.trim().endsWith("%")) {
                    String pctStr = line.substring(i + 1).replace('%', ' ').trim();
                    try {
                        int pct = Integer.parseInt(pctStr);
                        if (pct != lastPct && pct >= 0 && pct <= 100 && hintSize > 0) {
                            lastPct = pct;
                            callback.onProgress(hintSize * pct / 100, hintSize, phase + " " + pct + "%");
                        }
                    } catch (NumberFormatException ignored) {}
                }
                if (callback.isCancelled()) {
                    p.destroyForcibly();
                    p.waitFor();
                    return Arrays.asList("-1", "已取消");
                }
            }
            int code = p.waitFor();
            return Arrays.asList(String.valueOf(code));
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return Arrays.asList("-2", e.getMessage() == null ? "进程异常" : e.getMessage());
        }
    }

    @Override
    public void compress(String inputPath, String outputPath,
                         CompressConfig config, ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (in.isDirectory()) { callback.onComplete(outputPath, false, "LRZIP 不支持目录，请先用 TAR 打包"); return; }
        if (!NativeTools.available("lrzip")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("lrzip")); return;
        }

        int level = Math.max(1, Math.min(9, config.getLevel()));
        // v1.47.19: 后端选择 —— 默认 LZMA（均衡）；LZO 最快；ZPAQ 怪物档极慢但压缩率恐怖
        String backend = config.getLrzipBackend() == null ? "" : config.getLrzipBackend();
        String beFlag = "", beName = "LZMA（默认）";
        if (backend.contains("LZO"))        { beFlag = "-l"; beName = "LZO（最快）"; }
        else if (backend.contains("GZIP"))  { beFlag = "-g"; beName = "GZIP"; }
        else if (backend.contains("BZIP2")) { beFlag = "-b"; beName = "BZIP2"; }
        else if (backend.contains("ZPAQ"))  { beFlag = "-z"; beName = "ZPAQ（怪物档，极慢）"; }
        else if (backend.contains("无压缩")) { beFlag = "-n"; beName = "无压缩（仅 rzip 去重）"; }
        // dev246: rzip 窗口钳制（TA 实证：lrzip 默认窗口=文件大小级，只看总 RAM 不看
        // Android cgroup/LMK 限额，手机上必死）——两档可选 + 按 MemAvailable 自动降级
        int wantWin = config.getLrzipWindowMb();   // 0=自动
        long availMb = memAvailableMb();
        int win = wantWin;
        if (win <= 0) win = availMb > 4096 ? 256 : 64;               // 自动档：>4GB 可用给猛档，否则安全档
        long needMb = win * 4L;                                       // rzip 实际驻留 ≈ 窗口 ×4（哈希表+缓冲）
        if (availMb > 0 && needMb > availMb * 3 / 4) {                // 可用内存吃紧 → 自动降级
            int down = (int) Math.max(32, availMb / 4);
            callback.onLog("⚠ 内存告急（可用 " + availMb + "MB），窗口 " + win + "MB → 自动降级 " + down + "MB");
            win = down;
        }
        callback.onLog("LRZIP 引擎就绪 | 级别 -L" + level + " · 后端 " + beName
            + " · 窗口 " + win + "MB（预估驻留 ~" + (win * 4) + "MB，可用 " + availMb + "MB）");

        List<String> cmd = new ArrayList<>();
        cmd.add(NativeTools.tool("lrzip"));
        cmd.add("-L" + level);
        if (!beFlag.isEmpty()) cmd.add(beFlag);
        cmd.add("-w" + win);
        cmd.add("-f");            // 强制覆盖
        cmd.add("-q");            // 静默统计输出
        cmd.add("-o");
        cmd.add(outputPath);
        cmd.add(inputPath);

        List<String> r = run(cmd, in.length(), callback, "压缩中");
        int code = Integer.parseInt(r.get(0));
        if (code == 0 && new File(outputPath).exists()) {
            callback.onComplete(outputPath, true, null);
        } else {
            new File(outputPath).delete(); // 残留清理
            callback.onComplete(outputPath, false, code == -1 ? "已取消"
                : "lrzip 失败 (退出码 " + code + (r.size() > 1 ? " " + r.get(1) : "") + ")");
        }
    }

    @Override
    public void extract(String inputPath, String outputPath,
                        ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (!NativeTools.available("lrzip")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("lrzip")); return;
        }

        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            String base = in.getName().toLowerCase().endsWith(".lrz")
                ? in.getName().substring(0, in.getName().length() - 4) : in.getName();
            outFile = new File(outputPath, base);
        }
        outFile.delete(); // lrzip -f 也可以，双保险

        List<String> cmd = new ArrayList<>();
        cmd.add(NativeTools.tool("lrzip"));
        cmd.add("-d");
        cmd.add("-f");
        cmd.add("-q");
        cmd.add("-o");
        cmd.add(outFile.getAbsolutePath());
        cmd.add(inputPath);

        callback.onLog("LRZIP 引擎就绪 (解压)");
        List<String> r = run(cmd, outFile.length() > 0 ? outFile.length() : in.length() * 3,
            callback, "解压中");
        int code = Integer.parseInt(r.get(0));
        if (code == 0 && outFile.exists()) {
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } else {
            outFile.delete();
            callback.onComplete(outFile.getAbsolutePath(), false, code == -1 ? "已取消"
                : "lrzip 失败 (退出码 " + code + (r.size() > 1 ? " " + r.get(1) : "") + ")");
        }
    }

    /** dev246: /proc/meminfo MemAvailable（KB→MB）；读不到返回 0=未知 */
    private static long memAvailableMb() {
        try {
            for (String line : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/proc/meminfo"))) {
                if (line.startsWith("MemAvailable:")) {
                    String kb = line.trim().split("\\s+")[1];
                    return Long.parseLong(kb) / 1024;
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        // lrz 是整流压缩，无条目概念 — 返回单条目（还原原文件名）
        List<ArchiveEntry> entries = new ArrayList<>();
        File f = new File(archivePath);
        String name = f.getName().toLowerCase().endsWith(".lrz")
            ? f.getName().substring(0, f.getName().length() - 4) : f.getName() + ".out";
        entries.add(new ArchiveEntry(name, f.length() * 3, f.length(), false, 0));
        return entries;
    }
}
