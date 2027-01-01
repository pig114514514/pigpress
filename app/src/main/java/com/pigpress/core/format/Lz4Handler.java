package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import net.jpountz.lz4.LZ4FrameInputStream;
import net.jpountz.lz4.LZ4FrameOutputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * LZ4 格式处理器 — 使用 lz4-java (自带 arm64 .so)
 * 极速压缩，压缩率低但速度快
 */
public class Lz4Handler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.LZ4; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists() || inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "LZ4 只能压缩单个文件");
            return;
        }

        long totalSize = inputFile.length();
        try (FileInputStream fis = new FileInputStream(inputFile);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath);
             BufferedOutputStream bos = new BufferedOutputStream(fos)) {

            // 使用 Frame 格式（带校验信息）
            LZ4FrameOutputStream out = new LZ4FrameOutputStream(bos);

            callback.onLog("LZ4 引擎就绪 | 级别=" + config.getLevel());

            byte[] buffer = new byte[65536];
            int len;
            long processed = 0;
            while ((len = fis.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                out.write(buffer, 0, len);
                processed += len;
                callback.onProgress(processed, totalSize, "LZ4 压缩中");
            }
            out.close();
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String originalName = inputPath.replaceAll("(?i)\\.lz4$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {

            LZ4FrameInputStream in = new LZ4FrameInputStream(bis);
            byte[] buffer = new byte[65536];
            int len;
            while ((len = in.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                fos.write(buffer, 0, len);
            }
            in.close();
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (Exception e) {
            callback.onComplete(outFile.getAbsolutePath(), false, e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        list.add(new ArchiveEntry(new File(archivePath.replaceAll("(?i)\\.lz4$", "")).getName(), -1, -1, false, 0));
        return list;
    }
}
