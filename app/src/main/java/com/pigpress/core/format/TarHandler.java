package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.lzma.LZMACompressorInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * TAR 格式处理器 — 使用 Apache Commons Compress
 * <p>
 * 支持复合压缩 TAR:
 *   .tar.gz / .tgz   → GZIP + TAR
 *   .tar.bz2 / .tbz2 → BZIP2 + TAR
 *   .tar.xz / .txz   → XZ + TAR
 *   .tar.zst / .tzst → ZSTD + TAR
 *   .tar.lz4        → LZ4 + TAR
 *   .tar.lzma       → LZMA + TAR
 *   .tar            → 纯 TAR
 */
public class TarHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.TAR; }

    /** 检测文件的外层压缩方式，返回对应的解压 InputStream */
    private InputStream wrapDecompressStream(InputStream bis, String fileName) throws IOException {
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            return new GzipCompressorInputStream(bis);
        }
        if (lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz")) {
            return new BZip2CompressorInputStream(bis);
        }
        if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) {
            return new XZCompressorInputStream(bis);
        }
        if (lower.endsWith(".tar.zst") || lower.endsWith(".tzst")) {
            return new ZstdCompressorInputStream(bis);
        }
        if (lower.endsWith(".tar.lz4")) {
            return new FramedLZ4CompressorInputStream(bis);
        }
        if (lower.endsWith(".tar.lzma") || lower.endsWith(".tlz")) {
            return new LZMACompressorInputStream(bis);
        }
        // 纯 .tar
        return bis;
    }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入路径不存在");
            return;
        }
        long totalSize = calculateSize(inputFile);
        long[] processed = {0};

        try (FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath);
             BufferedOutputStream bos = new BufferedOutputStream(fos);
             TarArchiveOutputStream tos = new TarArchiveOutputStream(bos)) {

            // 允许长文件名
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_STAR);

            callback.onLog("TAR 引擎就绪");

            // v1.37.8 输入带 "/." 尾 = 按目录内容打包（多文件中转目录），条目名不带壳目录名
            boolean contentRoot = inputPath.endsWith("/.");
            addToTar(inputFile, contentRoot ? "" : inputFile.getName(), tos, callback, processed, totalSize);

            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    private void addToTar(File file, String entryName, TarArchiveOutputStream tos,
                         ProgressCallback callback, long[] processed, long totalSize) throws IOException {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    String cn = entryName.isEmpty() ? child.getName()
                            : entryName + "/" + child.getName();
                    addToTar(child, cn, tos, callback, processed, totalSize);
                }
            }
        } else {
            TarArchiveEntry entry = new TarArchiveEntry(file, entryName);
            tos.putArchiveEntry(entry);
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buffer = new byte[65536];
                int len;
                while ((len = fis.read(buffer)) > 0) {
                    if (callback.isCancelled()) throw new CompressCancelledException();
                    tos.write(buffer, 0, len);
                    processed[0] += len;
                    callback.onProgress(processed[0], totalSize, "TAR: " + entryName);
                }
            }
            tos.closeArchiveEntry();
            callback.onLog("已打包: " + entryName);
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis)) {

            // 自动检测外层压缩
            InputStream decompressed = wrapDecompressStream(bis, inputPath);
            TarArchiveInputStream tis = new TarArchiveInputStream(decompressed,
                    com.pigpress.core.engine.ExtractOptions.encodingName());

            String label = getCompressLabel(inputPath);
            callback.onLog("TAR" + (label.isEmpty() ? "" : "+" + label) + " 解压就绪");

            TarArchiveEntry entry;
            while ((entry = tis.getNextTarEntry()) != null) {
                File outFile = new File(outputPath, entry.getName());
                // 防止路径穿越
                String canonicalDest = outFile.getCanonicalPath();
                String canonicalBase = new File(outputPath).getCanonicalPath();
                if (!canonicalDest.startsWith(canonicalBase)) continue;

                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    File target = com.pigpress.core.engine.ExtractOptions.resolveOutput(outFile);
                    if (target == null) { callback.onLog("⏭ 跳过(同名): " + entry.getName()); continue; }
                    target.getParentFile().mkdirs();
                    try (FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(target)) {
                        byte[] buffer = new byte[65536];
                        int len;
                        while ((len = tis.read(buffer)) > 0) {
                            if (callback.isCancelled()) throw new CompressCancelledException();
                            fos.write(buffer, 0, len);
                        }
                    }
                    if (!target.equals(outFile)) callback.onLog("✏ 重命名: " + entry.getName() + " → " + target.getName());
                    else callback.onLog("已解压: " + entry.getName());
                }
            }
            tis.close();
            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    /** dev219: 流式列出——边解边出条目（复合包 tgz/txz 的"预览"速度救星） */
    public interface Batch { void accept(List<ArchiveEntry> b); }
    public void listEntriesStreaming(String archivePath, Batch out) {
        List<ArchiveEntry> buf = new ArrayList<>();
        try (FileInputStream fis = new FileInputStream(archivePath);
             BufferedInputStream bis = new BufferedInputStream(fis)) {
            InputStream decompressed = wrapDecompressStream(bis, archivePath);
            TarArchiveInputStream tis = new TarArchiveInputStream(decompressed);
            TarArchiveEntry entry;
            while ((entry = tis.getNextTarEntry()) != null) {
                buf.add(new ArchiveEntry(entry.getName(), entry.getSize(), entry.getSize(),
                        entry.isDirectory(), entry.getLastModifiedDate().getTime()));
                if (buf.size() >= 100) { out.accept(new ArrayList<>(buf)); buf.clear(); }
            }
            if (!buf.isEmpty()) out.accept(buf);
        } catch (Exception ignored) {}
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        // dev292c: 纯 tar 走 seek 头解析（跳过数据区，724MB tar 从全读秒级→毫秒级，对齐 MT）；
        // 非纯 tar（gz/zst/bz2 等压缩壳）保持解压流全量
        List<ArchiveEntry> seek = listEntriesSeek(archivePath);
        if (seek != null) return seek;
        List<ArchiveEntry> entries = new ArrayList<>();
        try (FileInputStream fis = new FileInputStream(archivePath);
             BufferedInputStream bis = new BufferedInputStream(fis)) {

            InputStream decompressed = wrapDecompressStream(bis, archivePath);
            TarArchiveInputStream tis = new TarArchiveInputStream(decompressed);

            TarArchiveEntry entry;
            while ((entry = tis.getNextTarEntry()) != null) {
                entries.add(new ArchiveEntry(entry.getName(), entry.getSize(), entry.getSize(),
                        entry.isDirectory(), entry.getLastModifiedDate().getTime()));
            }
            tis.close();
        } catch (Exception ignored) {}
        return entries;
    }

    /** 获取压缩方式标签（用于日志显示） */
    private String getCompressLabel(String fileName) {
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) return "GZIP";
        if (lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz")) return "BZIP2";
        if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) return "XZ";
        if (lower.endsWith(".tar.zst") || lower.endsWith(".tzst")) return "ZSTD";
        if (lower.endsWith(".tar.lz4")) return "LZ4";
        if (lower.endsWith(".tar.lzma") || lower.endsWith(".tlz")) return "LZMA";

        return "RAW";
    }

    /**
     * dev292c: 纯 tar seek 头解析（MT 秒开同款）——按 512B 头逐个读，数据区 seek 跳过，
     * O(条目数) 而非 O(文件大小)。魔数校验 @257 "ustar"，非纯 tar（压缩壳）返回 null 走解压流。
     * 处理 GNU 'L' 长名条目；解析异常返回 null 回落（绝不返回半截误导）。
     */
    private List<ArchiveEntry> listEntriesSeek(String path) {
        File f = new File(path);
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            if (raf.length() < 512) return null;
            raf.seek(257);
            byte[] magic = new byte[5];
            raf.readFully(magic);
            if (!"ustar".equals(new String(magic, java.nio.charset.StandardCharsets.US_ASCII)))
                return null;   // 压缩壳或 v7 无魔数，回落解压流

            List<ArchiveEntry> out = new ArrayList<>();
            String pendingLongName = null;
            long pos = 0;
            long len = raf.length();
            int guard = 0;
            while (pos + 512 <= len && guard++ < 2000000) {
                raf.seek(pos);
                byte[] h = new byte[512];
                if (raf.read(h) != 512) break;
                // 全零块 = tar 结束标志
                boolean zero = true;
                for (byte b : h) if (b != 0) { zero = false; break; }
                if (zero) break;
                String name = parseOctalStr(h, 0, 100);
                char type = (char) (h[156] & 0xFF);
                long size = parseOctal(h, 124, 12);
                if (size < 0) return null;   // 头损坏，回落
                long dataPos = pos + 512;
                long step = (size + 511) / 512 * 512;
                if (type == 'L') {           // GNU 长名：内容即下一个条目的名字
                    byte[] nb = new byte[(int) Math.min(size, 65536)];
                    raf.seek(dataPos);
                    int got = raf.read(nb);
                    pendingLongName = got > 0 ? new String(nb, 0, got, java.nio.charset.StandardCharsets.UTF_8).trim().replace("\0", "") : null;
                } else if (type == '0' || type == '5' || type == '7' || type == 0) {
                    if (pendingLongName != null) name = pendingLongName;
                    pendingLongName = null;
                    if (name != null && !name.isEmpty()) {
                        boolean dir = type == '5' || name.endsWith("/");
                        String clean = dir && name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
                        long mtime = parseOctal(h, 136, 12);
                        out.add(new ArchiveEntry(clean, dir ? 0 : size, dir ? 0 : size, dir,
                                mtime > 0 ? mtime * 1000L : 0));
                    }
                }
                pos = dataPos + step;
            }
            return out.isEmpty() ? null : out;
        } catch (Throwable t) {
            return null;   // 任何异常回落解压流
        }
    }

    private static long parseOctal(byte[] b, int off, int len) {
        long v = 0; boolean any = false;
        for (int i = off; i < off + len; i++) {
            byte c = b[i];
            if (c == 0 || c == ' ') { if (any) break; else continue; }
            if (c < '0' || c > '7') return -1;
            any = true;
            v = v * 8 + (c - '0');
        }
        return any ? v : -1;
    }

    private static String parseOctalStr(byte[] b, int off, int len) {
        int end = off + len;
        for (int i = off; i < end; i++) if (b[i] == 0) { end = i; break; }
        return new String(b, off, end - off, java.nio.charset.StandardCharsets.UTF_8).trim();
    }

    private long calculateSize(File file) {
        if (file.isFile()) return file.length();
        long total = 0;
        File[] children = file.listFiles();
        if (children != null) for (File c : children) total += calculateSize(c);
        return total;
    }
}
