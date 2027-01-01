package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;

import java.io.*;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.*;

/**
 * ZIP 格式处理器 — 纯 Java 实现 (java.util.zip)
 * Android 内置支持，不需要任何额外依赖
 */
public class ZipHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.ZIP;
    }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入路径不存在: " + inputPath);
            return;
        }

        // v1.33.0 加密压缩 — 路由 7zz（AES-256，WinZip AES 规格）。Java ZipOutputStream 无加密能力
        String pwd = config.getPassword();
        if (pwd != null && !pwd.isEmpty()) {
            callback.onLog("ZIP 加密压缩（AES-256）· 7zz 引擎");
            com.pigpress.core.engine.SevenZzRunner.archive(inputPath, outputPath,
                java.util.Arrays.asList("-tzip", "-mem=AES256",
                    "-mx" + Math.max(0, Math.min(9, config.getLevel())), "-p" + pwd),
                callback, "ZIP 加密压缩");
            return;
        }

        long totalSize = calculateTotalSize(inputFile);
        long[] processed = {0};
        int level = config.getLevel();

        try (FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath);
             BufferedOutputStream bos = new BufferedOutputStream(fos);
             ZipOutputStream zos = new ZipOutputStream(bos)) {

            zos.setLevel(level);
            zos.setMethod(ZipOutputStream.DEFLATED);

            callback.onLog("ZIP 引擎就绪 | 级别=" + level);
            // v1.37.8 输入带 "/." 尾 = 按目录内容打包（多文件中转目录），条目名不带壳目录名
            boolean contentRoot = inputPath.endsWith("/.");
            addToZip(inputFile, contentRoot ? "" : inputFile.getName(), zos, callback, processed, totalSize);

            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    private void addToZip(File file, String entryName, ZipOutputStream zos,
                         ProgressCallback callback, long[] processed, long totalSize) throws IOException {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    String cn = entryName.isEmpty() ? child.getName()
                            : entryName + "/" + child.getName();
                    addToZip(child, cn, zos, callback, processed, totalSize);
                }
            }
            // 空目录也加进去（根级 "" 不加，避免出现 "/" 条目）
            if (!entryName.isEmpty()
                    && (file.listFiles() == null || file.listFiles().length == 0)) {
                ZipEntry dirEntry = new ZipEntry(entryName + "/");
                zos.putNextEntry(dirEntry);
                zos.closeEntry();
            }
        } else {
            ZipEntry entry = new ZipEntry(entryName);
            entry.setSize(file.length());
            entry.setTime(file.lastModified());
            zos.putNextEntry(entry);

            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buffer = new byte[65536];
                int len;
                while ((len = fis.read(buffer)) > 0) {
                    if (callback.isCancelled()) throw new CompressCancelledException();
                    zos.write(buffer, 0, len);
                    processed[0] += len;
                    callback.onProgress(processed[0], totalSize, "ZIP: " + entryName);
                }
            }
            zos.closeEntry();
            callback.onLog("已打包: " + entryName);
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        // v1.33.0 加密包 — 有密码走 7zz（java.util.zip 读不了 AES/ZipCrypto 加密条目）
        String pwd = com.pigpress.core.engine.ExtractOptions.password;
        if (pwd != null && !pwd.isEmpty()) {
            callback.onLog("ZIP 加密解压 · 7zz 引擎");
            com.pigpress.core.engine.SevenZzRunner.extract(inputPath, outputPath, pwd,
                callback, "ZIP 加密解压");
            return;
        }
        // 文件名编码：0=自动检测（UTF-8 优先，见 U+FFFD 替换符则切 GBK）1=强制UTF-8 2=强制GBK
        java.nio.charset.Charset nameEnc = pickCharset(inputPath);
        try (ZipFile zipFile = new ZipFile(new File(inputPath), nameEnc)) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                File outFile = new File(outputPath, entry.getName());

                // 防止路径穿越（Zip Slip 漏洞）
                String canonicalDest = outFile.getCanonicalPath();
                String canonicalBase = new File(outputPath).getCanonicalPath();
                if (!canonicalDest.startsWith(canonicalBase)) {
                    callback.onLog("⚠ 跳过可疑路径: " + entry.getName());
                    continue;
                }

                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    File target = com.pigpress.core.engine.ExtractOptions.resolveOutput(outFile);
                    if (target == null) { callback.onLog("⏭ 跳过(同名): " + entry.getName()); continue; }
                    target.getParentFile().mkdirs();
                    try (InputStream is = zipFile.getInputStream(entry);
                         FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(target)) {
                        byte[] buffer = new byte[65536];
                        int len;
                        while ((len = is.read(buffer)) > 0) {
                            if (callback.isCancelled()) throw new CompressCancelledException();
                            fos.write(buffer, 0, len);
                        }
                    }
                    if (!target.equals(outFile)) callback.onLog("✏ 重命名: " + entry.getName() + " → " + target.getName());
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
        // v1.37.5 列表预览接线编码（此前只有解压认设置，列表里老 zip 中文是乱码）
        try (ZipFile zipFile = new ZipFile(archivePath, pickCharset(archivePath))) {
            Enumeration<? extends ZipEntry> e = zipFile.entries();
            while (e.hasMoreElements()) {
                ZipEntry ze = e.nextElement();
                entries.add(new ArchiveEntry(
                    ze.getName(),
                    ze.getSize(),
                    ze.getCompressedSize(),
                    ze.isDirectory(),
                    ze.getTime()
                ));
            }
        } catch (IOException ignored) {}
        return entries;
    }

    /**
     * v1.37.5 zip 文件名编码选择。
     * 设置 1/2 = 强制 UTF-8/GBK；0 = 自动：先按 UTF-8 扫条目名，
     * 出现 U+FFFD 替换符（GBK 字节按 UTF-8 解必炸的标志）则切 GBK 重扫。
     * v1.37.7 单条目解压也要用（GBK 联动），开放为 public
     */
    public static java.nio.charset.Charset pickCharset(String path) {
        int mode = com.pigpress.core.engine.ExtractOptions.nameEncoding;
        if (mode == 2) return java.nio.charset.Charset.forName("GBK");
        if (mode == 1) return java.nio.charset.StandardCharsets.UTF_8;
        try (ZipFile zf = new ZipFile(new File(path), java.nio.charset.StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> it = zf.entries();
            int checked = 0;
            while (it.hasMoreElements() && checked < 32) {
                String n = it.nextElement().getName();
                checked++;
                if (n.indexOf('\uFFFD') >= 0) return java.nio.charset.Charset.forName("GBK");
            }
        } catch (Throwable ignored) {
            // 桌面 JDK 对非法 UTF-8 条目名直接抛异常（而非替换符）——同样是 GBK 信号；
            // Android 上罕见损坏包误判为 GBK 无害（强制 UTF-8 档仍可手动覆盖）
            return java.nio.charset.Charset.forName("GBK");
        }
        return java.nio.charset.StandardCharsets.UTF_8;
    }

    private long calculateTotalSize(File file) {
        if (file.isFile()) return file.length();
        long total = 0;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                total += calculateTotalSize(child);
            }
        }
        return total;
    }
}
