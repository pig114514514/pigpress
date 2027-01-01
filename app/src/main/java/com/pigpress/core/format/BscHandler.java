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
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * BSC — 块排序压缩（BWT），Ilya Grebnov 作品，Apache 2.0
 * BWT + LZP 预处理 + QLFC 熵编码，压缩率对标 PPMd/ZPAQ 梯队
 * 原生可执行文件（libbsc 3.3.12，ARM64）打包于 jniLibs
 *
 * bsc CLI 只吃真实文件路径（不支持 stdin/stdout 管道），
 * 故走 临时文件 + 重命名 流程，进度从其 stdout 的 (NN%) 解析。
 *
 * 级别映射（BWT 内存 ≈ 块×5~6，手机端保守）：
 *   1-2 → -b16 + SortTransform(m5) + 快速熵编码(e0)  低内存快速档
 *   3-6 → -b32 + BWT(m0) + 标准熵编码(e1)            均衡档
 *   7-9 → -b64 + BWT(m0) + 最优熵编码(e2)            极限档
 */
public class BscHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.BSC;
    }

    private static String levelArgs(int level) {
        if (level <= 2) return "-b16m5e0";
        if (level <= 6) return "-b32m0e1";
        return "-b64m0e2";
    }

    private static String engineInfo(CompressConfig config) {
        int level = Math.max(1, Math.min(9, config.getLevel()));
        String mode = level <= 2 ? "ST+QLFC快速" : level <= 6 ? "BWT+QLFC标准" : "BWT+QLFC最优";
        return "BSC 引擎就绪 | " + levelArgs(level) + " (" + mode + ")";
    }

    @Override
    public void compress(String inputPath, String outputPath,
                         CompressConfig config, ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (in.isDirectory()) { callback.onComplete(outputPath, false, "BSC 不支持目录，请先用 TAR 打包"); return; }
        if (!NativeTools.available("bsc")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("bsc")); return;
        }

        int level = Math.max(1, Math.min(9, config.getLevel()));
        String tmpOut = outputPath + ".bsctmp";
        callback.onLog(engineInfo(config));

        List<String> cmd = new ArrayList<>();
        cmd.add(NativeTools.tool("bsc"));
        cmd.add("e");
        cmd.add(inputPath);
        cmd.add(tmpOut);
        cmd.add(levelArgs(level));

        // 进度分母: 输入大小（bsc 的百分比是对输入而言，直接透传）
        int code = runWithProgress(cmd, in.length(), callback, "压缩中");
        File tmp = new File(tmpOut);
        if (code == 0 && tmp.exists()) {
            try {
                Files.move(Paths.get(tmpOut), Paths.get(outputPath), StandardCopyOption.REPLACE_EXISTING);
                callback.onComplete(outputPath, true, null);
            } catch (Exception e) {
                callback.onComplete(outputPath, false, "落盘失败: " + e.getMessage());
            }
        } else {
            tmp.delete();
            callback.onComplete(outputPath, false, describeExit(code));
        }
    }

    @Override
    public void extract(String inputPath, String outputPath,
                        ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (!NativeTools.available("bsc")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("bsc")); return;
        }

        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            String base = in.getName().toLowerCase().endsWith(".bsc")
                ? in.getName().substring(0, in.getName().length() - 4) : in.getName();
            outFile = new File(outputPath, base);
        }
        String tmpOut = outFile.getAbsolutePath() + ".bsctmp";
        new File(tmpOut).delete();

        List<String> cmd = new ArrayList<>();
        cmd.add(NativeTools.tool("bsc"));
        cmd.add("d");
        cmd.add(inputPath);
        cmd.add(tmpOut);

        callback.onLog("BSC 引擎就绪 (解压)");
        int code = runWithProgress(cmd, in.length() * 4, callback, "解压中");
        File tmp = new File(tmpOut);
        if (code == 0 && tmp.exists()) {
            try {
                Files.move(Paths.get(tmpOut), Paths.get(outFile.getAbsolutePath()), StandardCopyOption.REPLACE_EXISTING);
                callback.onComplete(outFile.getAbsolutePath(), true, null);
            } catch (Exception e) {
                callback.onComplete(outFile.getAbsolutePath(), false, "落盘失败: " + e.getMessage());
            }
        } else {
            tmp.delete();
            callback.onComplete(outFile.getAbsolutePath(), false, describeExit(code));
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        // bsc 是整流压缩，无条目概念 — 返回单条目（还原原文件名）
        List<ArchiveEntry> entries = new ArrayList<>();
        File f = new File(archivePath);
        String name = f.getName().toLowerCase().endsWith(".bsc")
            ? f.getName().substring(0, f.getName().length() - 4) : f.getName() + ".out";
        entries.add(new ArchiveEntry(name, f.length() * 4, f.length(), false, 0));
        return entries;
    }

    /** 跑 bsc 进程，解析 stdout 的 "NN%" 进度，支持取消 */
    private int runWithProgress(List<String> cmd, long hintSize,
                                ProgressCallback callback, String phase) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            int lastPct = -1;
            while ((line = br.readLine()) != null) {
                // bsc 输出形如: Compressing file(45%)
                int i = line.lastIndexOf('(');
                if (i >= 0 && line.endsWith("%)")) {
                    try {
                        int pct = Integer.parseInt(line.substring(i + 1, line.length() - 2));
                        if (pct != lastPct && hintSize > 0) {
                            lastPct = pct;
                            callback.onProgress(hintSize * pct / 100, hintSize, phase + " " + pct + "%");
                        }
                    } catch (NumberFormatException ignored) {}
                }
                if (callback.isCancelled()) {
                    p.destroyForcibly();
                    p.waitFor();
                    return -1;
                }
            }
            return p.waitFor();
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return -2;
        }
    }

    private static String describeExit(int code) {
        if (code == -1) return "已取消";
        return "bsc 失败 (退出码 " + code + ")";
    }
}
