package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * AR / DEB 格式处理器
 * <p>
 * AR 是 Unix 的基础归档格式，.deb Debian 包本质是 AR 包含：
 *   debian-binary, control.tar.gz, data.tar.gz
 * <p>
 * 只支持解压
 */
public class ArHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.AR; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, "AR/DEB 暂不支持压缩");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             ArArchiveInputStream ais = new ArArchiveInputStream(bis)) {

            callback.onLog("AR/DEB 解压开始");
            ArArchiveEntry entry;
            while ((entry = ais.getNextArEntry()) != null) {
                String entryName = entry.getName();
                File outFile = new File(outputPath, entryName);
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
                            if (callback.isCancelled()) throw new CompressCancelledException();
                            fos.write(buffer, 0, len);
                        }
                    }
                    callback.onLog("已解压: " + entryName);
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
        try (ArArchiveInputStream ais = new ArArchiveInputStream(
                new BufferedInputStream(new FileInputStream(archivePath)))) {
            ArArchiveEntry entry;
            while ((entry = ais.getNextArEntry()) != null) {
                entries.add(new ArchiveEntry(entry.getName(), entry.getSize(), entry.getSize(),
                        entry.isDirectory(), 0));
            }
        } catch (Exception ignored) {}
        return entries;
    }
}
