package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.media.NativeLib;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * ZPAQ 格式处理器 — 上下文混合模型压缩
 * <p>
 * ZPAQ 是 Matt Mahoney 开发的顶级压缩算法，
 * 基于上下文混合 + 算术编码 + 神经网络预测器
 * <p>
 * 级别映射:
 *   0 = 存储 (method "0")
 *   1-5 = ZPAQ method "1" 到 "5"
 *   6-9 = method "5" (最高，但极慢)
 * <p>
 * native 实现: libpigpress_zpaq.so
 */
public class ZpaqHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.ZPAQ; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists() || inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "ZPAQ 只能压缩单个文件");
            return;
        }

        if (!NativeLib.isZpaqLoaded()) {
            callback.onComplete(outputPath, false, "ZPAQ native 库未加载");
            return;
        }

        long totalSize = inputFile.length();
        int level = config.getLevel();

        // 映射到 ZPAQ method (0-5)
        int zpaqLevel = Math.min(level, 5);
        String methodDesc = zpaqLevel == 0 ? "存储(0)"
            : zpaqLevel == 1 ? "快速(1)"
            : zpaqLevel == 2 ? "较好(2)"
            : zpaqLevel == 3 ? "更好(3)"
            : zpaqLevel == 4 ? "很好(4)"
            : "最高(5)";

        long t0 = System.currentTimeMillis();

        callback.onLog("ZPAQ 引擎: 上下文混合模型 (libzpaq 7.12)");
        callback.onLog("  级别 " + level + " → method " + zpaqLevel + " (" + methodDesc + ")"
            + (level > 5 ? " — ZPAQ 上限即 method 5" : ""));
        callback.onLog("  输入: " + inputPath + " (" + fmtSize(totalSize) + ")");
        callback.onLog("  输出: " + outputPath);
        if (zpaqLevel >= 3) {
            callback.onLog("  ⚠ method " + zpaqLevel + " 速度极慢 (NOJIT 解释器模式)，大文件请耐心等待");
        }

        int ret = NativeLib.zpaqCompress(inputPath, outputPath, level, callback);

        if (ret == 0) {
            File outFile = new File(outputPath);
            long outSize = outFile.length();
            double ratio = totalSize > 0 ? (double) outSize / totalSize : 0;
            double sec = Math.max(0.001, (System.currentTimeMillis() - t0) / 1000.0);
            double speed = totalSize / 1048576.0 / sec;
            callback.onLog("ZPAQ 压缩完成");
            callback.onLog(String.format("  %s → %s (压到 %.1f%%) | 耗时 %.1fs | 平均 %.2f MB/s",
                fmtSize(totalSize), fmtSize(outSize), ratio * 100, sec, speed));
            callback.onComplete(outputPath, true, null);
        } else if (ret == -100) {
            callback.onComplete(outputPath, false, "已取消");
        } else {
            callback.onComplete(outputPath, false, "ZPAQ 压缩失败: " + ret);
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        if (!NativeLib.isZpaqLoaded()) {
            callback.onComplete(outputPath, false, "ZPAQ native 库未加载");
            return;
        }

        String originalName = inputPath.replaceAll("(?i)\\.zpaq$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }

        long inSize = new File(inputPath).length();
        long t0 = System.currentTimeMillis();

        callback.onLog("ZPAQ 解压开始");
        callback.onLog("  输入: " + inputPath + " (" + fmtSize(inSize) + ")");
        callback.onLog("  输出: " + outFile.getAbsolutePath());

        int ret = NativeLib.zpaqDecompress(inputPath, outFile.getAbsolutePath(), callback);

        if (ret == 0) {
            long outSize = outFile.length();
            double sec = Math.max(0.001, (System.currentTimeMillis() - t0) / 1000.0);
            double speed = outSize / 1048576.0 / sec;
            callback.onLog("ZPAQ 解压完成");
            callback.onLog(String.format("  输出 %s | 耗时 %.1fs | 平均 %.2f MB/s",
                fmtSize(outSize), sec, speed));
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } else if (ret == -100) {
            callback.onComplete(outFile.getAbsolutePath(), false, "已取消");
        } else {
            callback.onComplete(outFile.getAbsolutePath(), false, "ZPAQ 解压失败: " + ret);
        }
    }

    /** 人类可读的大小 */
    private static String fmtSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.2f MB", bytes / 1048576.0);
        return String.format("%.2f GB", bytes / 1073741824.0);
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        String name = new File(archivePath.replaceAll("(?i)\\.zpaq$", "")).getName();
        list.add(new ArchiveEntry(name, -1, -1, false, 0));
        return list;
    }
}
