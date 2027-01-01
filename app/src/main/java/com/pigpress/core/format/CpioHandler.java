package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry;
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * CPIO 格式处理器 (.cpio)
 * Unix 归档格式，常用于 Linux 内核包和 initramfs
 * 只支持解压
 */
public class CpioHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.CPIO; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, "CPIO 暂不支持压缩，请用 TAR");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             CpioArchiveInputStream cis = new CpioArchiveInputStream(bis)) {

            callback.onLog("CPIO 解压开始");
            CpioArchiveEntry entry;
            while ((entry = cis.getNextCPIOEntry()) != null) {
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
                        while ((len = cis.read(buffer)) > 0) {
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
        try (CpioArchiveInputStream cis = new CpioArchiveInputStream(
                new BufferedInputStream(new FileInputStream(archivePath)))) {
            CpioArchiveEntry entry;
            while ((entry = cis.getNextCPIOEntry()) != null) {
                entries.add(new ArchiveEntry(entry.getName(), entry.getSize(), entry.getSize(),
                        entry.isDirectory(), 0));
            }
        } catch (Exception ignored) {}
        return entries;
    }
}
