package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.archivers.arj.ArjArchiveEntry;
import org.apache.commons.compress.archivers.arj.ArjArchiveInputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * ARJ 格式处理器 (.arj)
 * ARJ 是老式 DOS 时代的压缩格式，仍在某些场景使用
 * 只支持解压
 */
public class ArjHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.ARJ; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, "ARJ 不支持压缩，请用 ZIP 或 7z");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             ArjArchiveInputStream ais = new ArjArchiveInputStream(bis)) {

            callback.onLog("ARJ 解压开始");
            ArjArchiveEntry entry;
            while ((entry = ais.getNextEntry()) != null) {
                File outFile = new File(outputPath, entry.getName());
                String canonicalDest = outFile.getCanonicalPath();
                String canonicalBase = new File(outputPath).getCanonicalPath();
                if (!canonicalDest.startsWith(canonicalBase)) continue;

                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    outFile.getParentFile().mkdirs();
                    try (FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {
                        byte[] buffer = new byte[65536];
                        int len;
                        while ((len = ais.read(buffer)) > 0) {
                            if (callback.isCancelled()) throw new CompressCancelledException();
                            fos.write(buffer, 0, len);
                        }
                    }
                    callback.onLog("已解压: " + entry.getName());
                }
            }
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> entries = new ArrayList<>();
        try (ArjArchiveInputStream ais = new ArjArchiveInputStream(
                new BufferedInputStream(new FileInputStream(archivePath)))) {
            ArjArchiveEntry entry;
            while ((entry = ais.getNextEntry()) != null) {
                entries.add(new ArchiveEntry(entry.getName(), entry.getSize(), entry.getSize(),
                        entry.isDirectory(), 0));
            }
        } catch (Exception ignored) {}
        return entries;
    }
}
