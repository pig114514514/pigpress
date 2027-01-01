package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.CliTool;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * GZIP 格式处理器 — 双引擎自动切换
 * <p>
 * 压缩：libdeflate 原生引擎优先（级别 1-12，10-12 为极限档，全程比 Java 快数倍）；
 * 原生引擎不可用/运行失败时自动降级 java.util.zip（级别 clamp 到 9）。
 * 两者的输出都是标准 gzip 流，用户无感。
 * 解压：GZIPInputStream 标准通道。
 */
public class GzipHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.GZIP;
    }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入文件不存在");
            return;
        }
        if (inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "GZIP 不支持目录，请先用 TAR 打包");
            return;
        }

        final int level = Math.max(1, Math.min(12, config.getLevel()));

        // ---- 首选引擎：libdeflate（原生，级别 1-12 直传） ----
        if (NativeTools.available("libdeflate")) {
            try {
                List<String> cmd = Arrays.asList(NativeTools.tool("libdeflate"),
                        "-" + level, "-c", "-k", inputPath);
                callback.onLog("GZIP 引擎就绪 (libdeflate) | 级别=" + level);
                CliTool.CliResult r = CliTool.run(cmd, new File(outputPath), callback, "GZIP 压缩中", inputFile.length());
                if (r.ok()) {
                    callback.onComplete(outputPath, true, null);
                    return;
                }
                callback.onLog("libdeflate 退出码 " + r.exitCode + "，降级 Java 引擎 | "
                        + CliTool.tail(r.stderr));
            } catch (CompressCancelledException e) {
                callback.onComplete(outputPath, false, "已取消");
                return;
            } catch (Throwable t) {
                callback.onLog("libdeflate 不可用，降级 Java 引擎 | " + t.getMessage());
            }
        }

        // ---- 兜底引擎：java.util.zip（最高级别 9） ----
        final int javaLevel = Math.min(9, level);
        long totalSize = inputFile.length();
        try (FileInputStream fis = new FileInputStream(inputPath);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath);
             BufferedOutputStream bos = new BufferedOutputStream(fos);
             GZIPOutputStream gos = new GZIPOutputStream(bos) {
                 {
                     def.setLevel(javaLevel); // 注入级别 — GZIPOutputStream 默认级别不跟随设置
                 }
             }) {

            callback.onLog("GZIP 引擎就绪 (Java) | 级别=" + javaLevel);

            byte[] buffer = new byte[65536];
            int len;
            long processed = 0;
            while ((len = fis.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                gos.write(buffer, 0, len);
                processed += len;
                callback.onProgress(processed, totalSize, "GZIP 压缩中");
            }
            gos.finish();
        } catch (CompressCancelledException e) {
            callback.onComplete(outputPath, false, "已取消");
            return;
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
            return;
        }
        // 关键：onComplete 必须在流关闭之后 —— BufferedOutputStream 未刷盘时
        // 统计文件大小会得到 0（v1.8.8 的"压缩后: 0"bug 根因）
        callback.onComplete(outputPath, true, null);
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String originalName = inputPath;
        if (originalName.toLowerCase().endsWith(".gz")) {
            originalName = originalName.substring(0, originalName.length() - 3);
        }
        if (originalName.toLowerCase().endsWith(".tgz")) {
            originalName = originalName.substring(0, originalName.length() - 4) + ".tar";
        }

        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }

        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             GZIPInputStream gzis = new GZIPInputStream(bis);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {

            byte[] buffer = new byte[65536];
            int len;
            while ((len = gzis.read(buffer)) > 0) {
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
        String name = archivePath;
        if (name.toLowerCase().endsWith(".gz")) {
            name = name.substring(0, name.length() - 3);
        }
        list.add(new ArchiveEntry(new File(name).getName(), -1, -1, false, 0));
        return list;
    }
}
