package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.compressors.lzma.LZMACompressorInputStream;
import org.apache.commons.compress.compressors.lzma.LZMACompressorOutputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * LZMA 格式处理器 (.lzma)
 * 原始 LZMA 流，不同于 .xz（XZ 有容器头）
 */
public class LzmaHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.LZMA; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists() || inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "LZMA 只能压缩单个文件");
            return;
        }
        long totalSize = inputFile.length();
        try (FileInputStream fis = new FileInputStream(inputPath);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath);
             BufferedOutputStream bos = new BufferedOutputStream(fos);
             LZMACompressorOutputStream los = new LZMACompressorOutputStream(bos)) {

            callback.onLog("LZMA 引擎就绪 | 级别=" + config.getLevel());
            byte[] buffer = new byte[65536];
            int len;
            long processed = 0;
            while ((len = fis.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                los.write(buffer, 0, len);
                processed += len;
                callback.onProgress(processed, totalSize, "LZMA 压缩中");
            }
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String originalName = inputPath.replaceAll("(?i)\\.lzma$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             LZMACompressorInputStream lis = new LZMACompressorInputStream(bis);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {

            byte[] buffer = new byte[65536];
            int len;
            while ((len = lis.read(buffer)) > 0) {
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
        list.add(new ArchiveEntry(new File(archivePath.replaceAll("(?i)\\.lzma$", "")).getName(), -1, -1, false, 0));
        return list;
    }
}
