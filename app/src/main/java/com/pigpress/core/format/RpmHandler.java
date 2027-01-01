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
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * RPM 格式处理器 (.rpm)
 * <p>
 * RPM 包结构: RPM header (lead + header tags) + CPIO payload (通常 gzip/xz 压缩)
 * 这里实现简化版: 扫描找到 CPIO magic number, 然后用 CPIO 解压
 * <p>
 * 只支持解压
 */
public class RpmHandler implements IFormatHandler {

    // CPIO magic numbers
    private static final byte[] CPIO_NEW = {0x30, 0x37, 0x30, 0x37, 0x30, 0x31}; // "070701"
    private static final byte[] CPIO_NEWC = {0x30, 0x37, 0x30, 0x37, 0x30, 0x32}; // "070702"
    private static final byte[] CPIO_CRC = {0x30, 0x37, 0x30, 0x37, 0x30, 0x33}; // "070703"
    private static final byte[] CPIO_BIN = {(byte) 0xC7, 0x71}; // binary CPIO

    @Override
    public CompressFormat getFormat() { return CompressFormat.RPM; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, "RPM 不支持压缩");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        try (RandomAccessFile raf = new RandomAccessFile(inputPath, "r")) {
            callback.onLog("RPM 解压开始 — 搜索 CPIO payload");

            // 扫描文件找 CPIO magic
            long cpioOffset = findCpioPayload(raf);
            if (cpioOffset < 0) {
                callback.onComplete(outputPath, false, "未找到 RPM 内的 CPIO payload");
                return;
            }

            callback.onLog("找到 CPIO payload @ offset " + cpioOffset);

            // 用 channel 方式定位到 CPIO payload
            try (FileInputStream fis = new FileInputStream(inputPath);
                 FileChannel channel = fis.getChannel()) {
                channel.position(cpioOffset);
                InputStream bis = new BufferedInputStream(Channels.newInputStream(channel));

                // 尝试判断是否是压缩的 CPIO
                bis.mark(1024);
                byte[] peek = new byte[2];
                bis.read(peek);
                bis.reset();

                InputStream payloadStream;
                // gzip magic: 0x1f 0x8b
                if ((peek[0] & 0xFF) == 0x1f && (peek[1] & 0xFF) == 0x8b) {
                    payloadStream = new java.util.zip.GZIPInputStream(bis);
                    callback.onLog("RPM payload: GZIP+CPIO");
                }
                // xz magic: 0xFD 0x37 0x7a 0x58 0x5a 0x00
                else if ((peek[0] & 0xFF) == 0xFD && (peek[1] & 0xFF) == 0x37) {
                    payloadStream = new org.tukaani.xz.XZInputStream(bis);
                    callback.onLog("RPM payload: XZ+CPIO");
                }
                // zstd magic: 0x28 0xB5 0x2F 0xFD
                else if ((peek[0] & 0xFF) == 0x28 && (peek[1] & 0xFF) == 0xB5) {
                    payloadStream = new com.github.luben.zstd.ZstdInputStream(bis);
                    callback.onLog("RPM payload: ZSTD+CPIO");
                }
                // 原始 CPIO
                else {
                    payloadStream = bis;
                    callback.onLog("RPM payload: raw CPIO");
                }

                CpioArchiveInputStream cis = new CpioArchiveInputStream(payloadStream);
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
                cis.close();
            }
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    /** 在 RPM 文件中搜索 CPIO payload 的偏移量 */
    private long findCpioPayload(RandomAccessFile raf) throws IOException {
        long fileLen = raf.length();
        byte[] window = new byte[4096];
        long pos = 0;

        // RPM lead is 96 bytes, header starts after
        // 通常 payload 在 8KB~几MB 处，扫描从 offset 64 开始
        raf.seek(64);

        while (pos < fileLen - 6) {
            int read = raf.read(window);
            if (read < 6) break;

            for (int i = 0; i < read - 6; i++) {
                // 检查各种 CPIO magic
                if (matchesCpioMagic(window, i)) {
                    return 64 + pos + i;
                }
                if (window[i] == (byte) 0xC7 && i + 1 < read && window[i + 1] == 0x71) {
                    return 64 + pos + i;
                }
            }
            // 回退 5 字节防止 magic 跨窗口
            pos += read - 5;
            raf.seek(64 + pos);
        }
        return -1;
    }

    private boolean matchesCpioMagic(byte[] buf, int off) {
        if (off + 6 > buf.length) return false;
        // "070701" or "070702" or "070703"
        return buf[off] == 0x30 && buf[off + 1] == 0x37 &&
               buf[off + 2] == 0x30 && buf[off + 3] == 0x37 &&
               buf[off + 4] == 0x30 &&
               (buf[off + 5] >= 0x31 && buf[off + 5] <= 0x33);
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        // RPM 的 listEntries 比较复杂，返回空列表（用户解压后自然看到内容）
        return new ArrayList<>();
    }
}
