package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.media.NativeLib;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * cmix 格式处理器 — 上下文混合 + LSTM 神经网络
 * <p>
 * cmix 是目前公开压缩率最高的算法之一 (by Byron Knoll)
 * 混合了 PAQ8, PPMd, match, indirect, LSTM 等十几个模型
 * <p>
 * 特点: 极高压缩率，但速度极慢 (KB/s 级)
 * <p>
 * native 实现: libpigpress_cmix.so (825KB)
 */
public class CmixHandler implements IFormatHandler {

    private static final String TAG = "CmixHandler";

    @Override
    public CompressFormat getFormat() { return CompressFormat.CMIX; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入文件不存在");
            return;
        }
        if (inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "cmix 只能压缩单个文件，请先用 TAR 打包");
            return;
        }

        if (!NativeLib.isCmixLoaded()) {
            callback.onComplete(outputPath, false, "cmix native 库未加载");
            return;
        }

        // v1.45.2: 米线级护栏 —— 依据 2026-08-13 移动端实测报告（design/ 同名文档）：
        // 24GB 设备上 59KB 样本在 86% 进度被 LMK 击杀，8KB 闭环成功。
        // cmix 压缩内存 ≈ 输入的 500 倍以上，超 48KB 在手机上基本跑不完。
        final long CMIX_MAX = 48 * 1024;
        if (inputFile.length() > CMIX_MAX) {
            callback.onComplete(outputPath, false,
                    "cmix 是米线级选手：实测超过 48KB 就会在手机上被系统杀掉（内存 ≈ 文件×500）。\n"
                    + "当前文件 " + (inputFile.length() / 1024) + "KB。\n"
                    + "请改用 PAQ8（准极限，能吃 MB 级）或 ZPAQ。");
            return;
        }

        // 获取字典文件路径 (从 assets 复制到内部存储)
        String dictPath = ensureDictionary(callback);

        callback.onLog("cmix 压缩开始");
        callback.onLog("  输入: " + inputPath);
        callback.onLog("  输出: " + outputPath);
        callback.onLog("  字典: " + (dictPath != null ? dictPath : "无"));
        callback.onLog("  ⚠ cmix 速度极慢 (KB/s 级)，请耐心等待");

        int ret = NativeLib.cmixCompress(inputPath, outputPath, dictPath, true, callback);

        if (ret == 0) {
            long origSize = inputFile.length();
            long compSize = new File(outputPath).length();
            double ratio = origSize > 0 ? (100.0 * compSize / origSize) : 0;
            callback.onLog(String.format("cmix 压缩完成: %,d → %,d (%.1f%%)", origSize, compSize, ratio));
            callback.onComplete(outputPath, true, null);
        } else {
            callback.onComplete(outputPath, false, "cmix 压缩失败: " + ret);
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        if (!NativeLib.isCmixLoaded()) {
            callback.onComplete(outputPath, false, "cmix native 库未加载");
            return;
        }

        File archiveFile = new File(inputPath);
        File outDir = new File(outputPath);
        if (outDir.isDirectory()) {
            outDir = new File(outDir, archiveFile.getName().replaceAll("(?i)\\.cmix$", ""));
        }

        String dictPath = ensureDictionary(callback);

        callback.onLog("cmix 解压开始");
        callback.onLog("  输入: " + inputPath);
        callback.onLog("  输出: " + outDir.getAbsolutePath());
        callback.onLog("  ⚠ cmix 解压速度极慢，请耐心等待");

        int ret = NativeLib.cmixDecompress(inputPath, outDir.getAbsolutePath(), dictPath, callback);

        if (ret == 0) {
            callback.onLog("cmix 解压完成");
            callback.onComplete(outDir.getAbsolutePath(), true, null);
        } else {
            callback.onComplete(outDir.getAbsolutePath(), false, "cmix 解压失败: " + ret);
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        list.add(new ArchiveEntry(new File(archivePath.replaceAll("(?i)\\.cmix$", "")).getName(), -1, -1, false, 0));
        return list;
    }

    /**
     * 从 assets 复制 cmix 字典到内部存储
     * 字典文件用于文本预处理，提升文本压缩率
     */
    private static String ensureDictionary(ProgressCallback callback) {
        try {
            android.content.Context ctx = (android.content.Context)
                Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null);

            File dictFile = new File(ctx.getFilesDir(), "cmix_english.dic");
            if (dictFile.exists() && dictFile.length() > 100000) {
                return dictFile.getAbsolutePath();
            }

            // 从 assets 复制
            InputStream is = ctx.getAssets().open("cmix/english.dic");
            FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(dictFile);
            byte[] buf = new byte[65536];
            int len;
            while ((len = is.read(buf)) > 0) {
                fos.write(buf, 0, len);
            }
            fos.close();
            is.close();
            return dictFile.getAbsolutePath();
        } catch (Exception e) {
            if (callback != null) callback.onLog("字典加载失败 (不影响压缩，但会降低文本压缩率): " + e.getMessage());
            return null;
        }
    }
}
