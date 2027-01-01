package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * BZIP2 格式处理器 — 单文件压缩
 */
public class Bzip2Handler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.BZIP2; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists() || inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "BZIP2 只能压缩单个文件");
            return;
        }

        long totalSize = inputFile.length();
        try (FileInputStream fis = new FileInputStream(inputFile);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath);
             BufferedOutputStream bos = new BufferedOutputStream(fos);
             BZip2CompressorOutputStream bzos = new BZip2CompressorOutputStream(bos, config.getLevel())) {

            callback.onLog("BZIP2 引擎就绪 | 级别=" + config.getLevel());
            byte[] buffer = new byte[65536];
            int len;
            long processed = 0;
            while ((len = fis.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                bzos.write(buffer, 0, len);
                processed += len;
                callback.onProgress(processed, totalSize, "BZIP2 压缩中");
            }
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String originalName = inputPath.replaceAll("(?i)\\.bz2$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             BZip2CompressorInputStream bzis = new BZip2CompressorInputStream(bis);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {
            byte[] buffer = new byte[65536];
            int len;
            while ((len = bzis.read(buffer)) > 0) {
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
        list.add(new ArchiveEntry(new File(archivePath.replaceAll("(?i)\\.bz2$", "")).getName(), -1, -1, false, 0));
        return list;
    }
}
