package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * 7z 格式处理器 — 使用 Apache Commons Compress
 * 支持 LZMA, LZMA2, BZIP2 等多种内部算法
 */
public class SevenZHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.SEVEN_Z; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        // v1.37.8 输入带 "/." 尾 = 按目录内容打包（多文件中转目录），条目名不带壳目录名
        if (inputPath.endsWith("/.")) {
            try { inputPath = new File(inputPath).getCanonicalPath(); }
            catch (java.io.IOException ignored) { }
        }
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入路径不存在");
            return;
        }

        // v1.33.0 加密压缩 — 路由 7zz（AES-256 + 头加密 -mhe=on，连文件名都看不见）
        // Commons SevenZOutputFile 无加密能力
        String pwd = config.getPassword();
        // v1.47.33: 统一走 7zz 引擎（原普通压缩走 Commons Compress 是单线程 LZMA，8 核只跑 1 核）。
        // 线程数取 CPU 掩码位计数；-ms 固实沿用原配置语义。
        int mmt = Math.max(1, Integer.bitCount(config.getCpuCoreMask()));
        if (com.pigpress.core.engine.SevenZzRunner.available()) {
            java.util.List<String> args = new ArrayList<>(java.util.Arrays.asList(
                "-t7z", "-mx" + Math.max(0, Math.min(9, config.getLevel())),
                "-mmt" + mmt));
            // dev291: 字典接线（此前 7zz 从未传 -md，永远吃级别默认值；APK 仓库模式靠 256MB 大字典跨包去重）
            long dictBytes = Math.max(1L << 20, config.getDictionarySize());
            args.add("-md" + dictBytes + "b");
            if (config.isSolidArchive()) args.add("-ms=on"); else args.add("-ms=off");
            if (pwd != null && !pwd.isEmpty()) {
                args.add("-mhe=on");
                args.add("-p" + pwd);
                callback.onLog("7z 引擎就绪 (7zz) | 级别=" + config.getLevel() + " | 字典=" + (dictBytes >> 20) + "MB | 线程=" + mmt + " | 固实=" + config.isSolidArchive() + " | AES-256 + 头加密");
            } else {
                callback.onLog("7z 引擎就绪 (7zz) | 级别=" + config.getLevel() + " | 字典=" + (dictBytes >> 20) + "MB | 线程=" + mmt + " | 固实=" + config.isSolidArchive());
            }
            com.pigpress.core.engine.SevenZzRunner.archive(inputPath, outputPath, args, callback, "7z 压缩");
            return;
        }
        if (pwd != null && !pwd.isEmpty()) {
            callback.onComplete(outputPath, false, "加密压缩需要 7zz 引擎（不可用）");
            return;
        }

        try (SevenZOutputFile sevenZOutput = new SevenZOutputFile(new File(outputPath))) {

            // 根据压缩级别选择方法
            if (config.getLevel() == 0) {
                sevenZOutput.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY);
            } else if (config.getLevel() <= 3) {
                sevenZOutput.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2);
            } else {
                sevenZOutput.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA);
            }

            callback.onLog("7z 引擎就绪 | 级别=" + config.getLevel() + " | 固实=" + config.isSolidArchive());

            // 递归添加文件
            List<File> allFiles = new ArrayList<>();
            collectFiles(inputFile, allFiles);

            long totalSize = allFiles.stream().mapToLong(File::length).sum();
            long[] processed = {0};

            for (File file : allFiles) {
                String entryName = getRelativePath(inputFile, file);
                SevenZArchiveEntry entry = sevenZOutput.createArchiveEntry(file, entryName);
                sevenZOutput.putArchiveEntry(entry);

                if (file.isFile()) {
                    try (FileInputStream fis = new FileInputStream(file)) {
                        byte[] buffer = new byte[65536];
                        int len;
                        while ((len = fis.read(buffer)) > 0) {
                            if (callback.isCancelled()) throw new CompressCancelledException();
                            sevenZOutput.write(buffer, 0, len);
                            processed[0] += len;
                            callback.onProgress(processed[0], totalSize, "7z: " + entryName);
                        }
                    }
                }
                sevenZOutput.closeArchiveEntry();
                callback.onLog("已打包: " + entryName);
            }

            callback.onComplete(outputPath, true, null);
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        // v1.33.0 加密包 — 有密码走 7zz（-mhe=on 的头加密连 Commons 打开都过不去；
        // 内容加密 Commons 虽支持 setPassword，但统一走 7zz 少一条分叉）
        String pwd = com.pigpress.core.engine.ExtractOptions.password;
        if (pwd != null && !pwd.isEmpty()) {
            callback.onLog("7z 加密解压 · 7zz 引擎");
            com.pigpress.core.engine.SevenZzRunner.extract(inputPath, outputPath, pwd,
                callback, "7z 加密解压");
            return;
        }
        try (SevenZFile sevenZFile = SevenZFile.builder().setFile(new File(inputPath)).get()) {
            SevenZArchiveEntry entry;
            while ((entry = sevenZFile.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    new File(outputPath, entry.getName()).mkdirs();
                    continue;
                }
                File outFile = new File(outputPath, entry.getName());
                outFile.getParentFile().mkdirs();

                // 防止路径穿越
                String canonicalDest = outFile.getCanonicalPath();
                String canonicalBase = new File(outputPath).getCanonicalPath();
                if (!canonicalDest.startsWith(canonicalBase)) continue;

                File target = com.pigpress.core.engine.ExtractOptions.resolveOutput(outFile);
                if (target == null) { callback.onLog("⏭ 跳过(同名): " + entry.getName()); continue; }

                try (FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(target)) {
                    byte[] buffer = new byte[65536];
                    int len;
                    InputStream entryStream = sevenZFile.getInputStream(entry);
                    while ((len = entryStream.read(buffer)) > 0) {
                        if (callback.isCancelled()) throw new CompressCancelledException();
                        fos.write(buffer, 0, len);
                    }
                }
                callback.onLog("已解压: " + entry.getName());
            }
            callback.onComplete(outputPath, true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outputPath, false, "已取消");
        } catch (Exception commonsErr) {
            // 加密包但没给密码 → 明确提示而不是兜底（libarchive 也解不了密）
            String msg = String.valueOf(commonsErr.getMessage());
            if (msg.contains("assword") || msg.contains("ncrypt")) {
                callback.onComplete(outputPath, false,
                    "🔒 此 7z 已加密 — 请重新解压并输入密码");
                return;
            }
            // Commons Compress 不支持的内部算法（如 PPMd）→ libarchive 兜底抢救
            callback.onLog("Commons 引擎读不动 (" + commonsErr.getMessage() + ")，换 libarchive 兜底…");
            new ArcHandler(CompressFormat.SEVEN_Z, "7z").extract(inputPath, outputPath, callback);
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        try {
            List<ArchiveEntry> entries = new ArrayList<>();
            try (SevenZFile sevenZFile = SevenZFile.builder().setFile(new File(archivePath)).get()) {
                SevenZArchiveEntry entry;
                while ((entry = sevenZFile.getNextEntry()) != null) {
                    entries.add(new ArchiveEntry(entry.getName(), entry.getSize(), 0,
                            entry.isDirectory(), 0));
                }
            }
            return entries;
        } catch (Exception e) {
            // PPMd 等不支持的算法 → libarchive 兜底列目录
            return new ArcHandler(CompressFormat.SEVEN_Z, "7z").listEntries(archivePath);
        }
    }

    private void collectFiles(File file, List<File> list) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File c : children) collectFiles(c, list);
        } else {
            list.add(file);
        }
    }

    private String getRelativePath(File base, File file) {
        return base.isDirectory()
                ? base.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
                : base.getName();
    }
}
