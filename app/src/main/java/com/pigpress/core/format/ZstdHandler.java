package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * ZSTD 格式处理器 — 使用 zstd-jni (自带 arm64 .so)
 */
public class ZstdHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.ZSTD; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists() || inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "ZSTD 只能压缩单个文件");
            return;
        }

        long totalSize = inputFile.length();
        try (FileInputStream fis = new FileInputStream(inputFile);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath);
             BufferedOutputStream bos = new BufferedOutputStream(fos);
             ZstdOutputStream zos = new ZstdOutputStream(bos, config.getLevel())) {

            callback.onLog("ZSTD 引擎就绪 | 级别=" + config.getLevel() + " | 线程=" + config.getThreadCount());

            byte[] buffer = new byte[65536];
            int len;
            long processed = 0;
            while ((len = fis.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                zos.write(buffer, 0, len);
                processed += len;
                callback.onProgress(processed, totalSize, "ZSTD 压缩中");
            }
            zos.close();
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String originalName = inputPath.replaceAll("(?i)\\.zst$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             ZstdInputStream zis = new ZstdInputStream(bis);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {
            byte[] buffer = new byte[65536];
            int len;
            while ((len = zis.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                fos.write(buffer, 0, len);
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (Exception e) {
            callback.onComplete(outFile.getAbsolutePath(), false, e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        list.add(new ArchiveEntry(new File(archivePath.replaceAll("(?i)\\.zst$", "")).getName(), -1, -1, false, 0));
        return list;
    }
}
