package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * LPAQ1 — PAQ 线性血统单文件压缩器（Matt Mahoney, 2007, GPL）
 * cmix 的直系祖先之一，上下文混合+算术编码
 * 内存 = 3 + 3*2^N MB（N=0..9），N9 要 1.5GB → 按可用内存自动降档
 * CLI: lpaq1 N input output / lpaq1 d input output（直接文件参数）
 * 输出头: "pQ" + 版本 + 级别 + 原始大小
 */
public class LpaqHandler implements IFormatHandler {

    private static List<String> run(List<String> cmd,
                                    ProgressCallback callback, String phase) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            // lpaq1 不吐进度（一次性输出统计），只能等结束
            p.getInputStream().read();
            if (callback.isCancelled()) {
                p.destroyForcibly();
                p.waitFor();
                return Arrays.asList("-1", "已取消");
            }
            int code = p.waitFor();
            return Arrays.asList(String.valueOf(code));
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return Arrays.asList("-2", e.getMessage() == null ? "进程异常" : e.getMessage());
        }
    }

    /** 按可用内存选档：mem(N)=3+3*2^N MB，预算=可用堆的 40%，上限 9 */
    private int pickLevel(CompressConfig config) {
        int want = Math.max(1, Math.min(9, config.getLevel()));
        long availMB = Runtime.getRuntime().maxMemory() / 1024 / 1024;
        long budgetMB = availMB * 40 / 100;
        int n = want;
        while (n > 1 && 3L + (3L << n) > budgetMB) n--;
        return n;
    }

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.LPAQ1;
    }

    @Override
    public void compress(String inputPath, String outputPath,
                         CompressConfig config, ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (in.isDirectory()) { callback.onComplete(outputPath, false, "LPAQ1 不支持目录，请先用 TAR 打包"); return; }
        if (!NativeTools.available("lpaq1")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("lpaq1")); return;
        }

        int want = Math.max(1, Math.min(9, config.getLevel()));
        int level = pickLevel(config);
        if (level < want) {
            callback.onLog("⚠ 级别 " + want + " 需 " + (3 + (3 << want)) +
                "MB 内存，超出预算，自动降到 " + level + " (需 " + (3 + (3 << level)) + "MB)");
        }
        callback.onLog("LPAQ1 引擎就绪 | 级别 " + level
            + " (内存 " + (3 + (3 << level)) + "MB，PAQ 血统·cmix 祖先，慢但狠)");

        List<String> cmd = new ArrayList<>();
        cmd.add(NativeTools.tool("lpaq1"));
        cmd.add(String.valueOf(level));
        cmd.add(inputPath);
        cmd.add(outputPath);

        List<String> r = run(cmd, callback, "压缩中");
        int code = Integer.parseInt(r.get(0));
        File out = new File(outputPath);
        if (code == 0 && out.exists() && out.length() > 0) {
            callback.onComplete(outputPath, true, null);
        } else {
            out.delete();
            callback.onComplete(outputPath, false, code == -1 ? "已取消"
                : "lpaq1 失败 (退出码 " + code + (r.size() > 1 ? " " + r.get(1) : "") + ")");
        }
    }

    @Override
    public void extract(String inputPath, String outputPath,
                        ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (!NativeTools.available("lpaq1")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("lpaq1")); return;
        }

        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            String base = in.getName().toLowerCase().endsWith(".lpaq")
                ? in.getName().substring(0, in.getName().length() - 5) : in.getName() + ".out";
            outFile = new File(outputPath, base);
        }
        outFile.delete();

        // lpaq1 解压按文件头记忆级别，参数 d 不传级别
        List<String> cmd = new ArrayList<>();
        cmd.add(NativeTools.tool("lpaq1"));
        cmd.add("d");
        cmd.add(inputPath);
        cmd.add(outFile.getAbsolutePath());

        callback.onLog("LPAQ1 引擎就绪 (解压，按文件头自动选档)");
        List<String> r = run(cmd, callback, "解压中");
        int code = Integer.parseInt(r.get(0));
        if (code == 0 && outFile.exists() && outFile.length() > 0) {
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } else {
            outFile.delete();
            callback.onComplete(outFile.getAbsolutePath(), false, code == -1 ? "已取消"
                : "lpaq1 失败 (退出码 " + code + (r.size() > 1 ? " " + r.get(1) : "") + ")");
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> entries = new ArrayList<>();
        File f = new File(archivePath);
        String name = f.getName().toLowerCase().endsWith(".lpaq")
            ? f.getName().substring(0, f.getName().length() - 5) : f.getName() + ".out";
        entries.add(new ArchiveEntry(name, f.length() * 6, f.length(), false, 0));
        return entries;
    }
}
