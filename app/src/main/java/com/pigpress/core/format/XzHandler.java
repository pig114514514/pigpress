package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZInputStream;
import org.tukaani.xz.XZOutputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * XZ / LZMA 格式处理器 — 纯 Java 实现 (org.tukaani:xz)
 */
public class XzHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.XZ; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists() || inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "XZ 只能压缩单个文件");
            return;
        }

        long totalSize = inputFile.length();

        // v1.17.0 双引擎：大文件走 CLI xz（liblzma 原生多线程 -T），小文件继续 Java 引擎
        // 阈值 4MB：小文件 Java 免进程开销；大文件多线程收益显著
        if (totalSize >= 4L * 1024 * 1024 && NativeTools.available("xz")) {
            compressCli(inputPath, outputPath, config, callback, totalSize);
            return;
        }
        compressJava(inputPath, outputPath, config, callback, totalSize);
    }

    /** CLI xz（liblzma 原生多线程）— 大文件路径 */
    private void compressCli(String inputPath, String outputPath, CompressConfig config,
                             ProgressCallback callback, long totalSize) {
        int level = Math.max(0, Math.min(9, config.getLevel()));
        int cpuCount = Runtime.getRuntime().availableProcessors();
        // v1.47.31: 线程数跟随核心掩码（批量并行分核时每路只用自己的核）；护栏仍 min(...,4)
        int threads = Math.min(Math.max(1, Integer.bitCount(config.getCpuCoreMask())), Math.min(cpuCount, 4));
        callback.onLog("XZ 引擎就绪 (CLI 多线程) | 级别=" + level + " | 线程=" + threads
                + " | 文件=" + (totalSize / 1024 / 1024) + "MB");
        try {
            // 诊断探针：二进制起不起得来，输出进日志
            try {
                Process pp = new ProcessBuilder(NativeTools.tool("xz"), "--version")
                        .redirectErrorStream(true).start();
                String line = new java.io.BufferedReader(
                        new java.io.InputStreamReader(pp.getInputStream())).readLine();
                int prc = pp.waitFor();
                callback.onLog("探针: rc=" + prc + (line == null ? "" : " | " + line));
            } catch (Throwable te) {
                callback.onLog("探针异常: " + te.getClass().getSimpleName() + ": " + te.getMessage());
            }

            java.util.List<String> cmdBase = new java.util.ArrayList<>(java.util.Arrays.asList(
                    NativeTools.tool("xz"), "-" + level, "-T" + threads, "-c", inputPath));
            com.pigpress.core.engine.CliTool.CliResult r = com.pigpress.core.engine.CliTool.run(
                    cmdBase, new File(outputPath), callback, "XZ 多线程压缩中", totalSize / 2);
            if (!r.ok()) {
                // 线程支持缺失等异常 → 退回单线程 CLI 再试一次
                callback.onLog("⚠ -T 调用失败 (rc=" + r.exitCode
                        + (r.stderr.isEmpty() ? "" : " | " + com.pigpress.core.engine.CliTool.tail(r.stderr))
                        + ")，回退单线程 CLI…");
                r = com.pigpress.core.engine.CliTool.run(
                        java.util.Arrays.asList(NativeTools.tool("xz"), "-" + level, "-c", inputPath),
                        new File(outputPath), callback, "XZ 压缩中", totalSize / 2);
                if (!r.ok()) {
                    callback.onLog("⚠ 单线程 CLI 也失败 (rc=" + r.exitCode
                            + (r.stderr.isEmpty() ? "" : " | " + com.pigpress.core.engine.CliTool.tail(r.stderr))
                            + ")，终极回退 Java 引擎（单线程）…");
                    compressJava(inputPath, outputPath, config, callback, totalSize);
                    return;
                }
            }
            callback.onComplete(outputPath, true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outputPath, false, "已取消");
        } catch (Throwable e) {
            // CLI 链路整体不可用（如 seccomp 击杀）→ 终极回退 Java 引擎
            callback.onLog("⚠ CLI 链路异常: " + e.getClass().getSimpleName() + "，终极回退 Java 引擎…");
            try {
                compressJava(inputPath, outputPath, config, callback, totalSize);
            } catch (Throwable e2) {
                callback.onComplete(outputPath, false, "XZ 双引擎皆败: " + e2.getMessage());
            }
        }
    }

    /** Java 引擎（org.tukaani.xz，单线程）— 小文件路径，保留内存预算降级逻辑 */
    private void compressJava(String inputPath, String outputPath, CompressConfig config,
                              ProgressCallback callback, long totalSize) {
        File inputFile = new File(inputPath);

        // 内存预算与降级重试: tukaani XZ Java 编码器实际内存 ≈ 10.5×字典 (BT4 匹配器)
        // 用官方 getEncoderMemoryUsage() 精确判断，超预算自动降字典，OOM 再降重试
        long maxMem = Runtime.getRuntime().maxMemory();
        long usedMem = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long availMem = maxMem - usedMem;
        // 编码器内存预算 = 可用内存的 75% (实测: 大数组分配后仍有 I/O 缓冲余量,
        // 真爆了也有 OOM 降级兜底; 0.75 能让 512MB 堆的机器尝试 32MB 字典,
        // 1GB 堆的机器直接跑满 -9 的 64MB 字典)
        long budget = (long) (availMem * 0.75);

        int requestedDict = config.getDictionarySize();
        int dictSize = requestedDict;
        Throwable lastError = null;

        for (int attempt = 0; attempt < 4; attempt++) {
            FileOutputStream fos = null;
            BufferedOutputStream bos = null;
            try (FileInputStream fis = new FileInputStream(inputFile)) {

                // 设置压缩参数
                LZMA2Options options = new LZMA2Options();
                options.setPreset(config.getLevel());
                // 从用户请求的字典开始，用官方内存公式逐步减半直到进预算
                options.setDictSize(dictSize);
                int safetyLoops = 0;
                while (dictSize > 4096 && (long) options.getEncoderMemoryUsage() * 1024L > budget) {
                    dictSize /= 2;
                    options.setDictSize(dictSize);
                    safetyLoops++;
                }

                int encMemMB = (int) (options.getEncoderMemoryUsage() / 1024);
                callback.onLog("XZ 引擎就绪 | 级别=" + config.getLevel() +
                    " | 字典=" + (dictSize / 1024) + "KB (" + (dictSize / 1024 / 1024) + "MB)" +
                    " | 编码器需=" + encMemMB + "MB" +
                    " | 堆上限=" + (maxMem / 1024 / 1024) + "MB" +
                    " | 可用=" + (availMem / 1024 / 1024) + "MB" +
                    " | 预算=" + (budget / 1024 / 1024) + "MB");
                if (dictSize < requestedDict) {
                    callback.onLog("⚠ 字典已从 " + (requestedDict / 1024 / 1024) +
                        "MB 自动降到 " + (dictSize / 1024 / 1024) +
                        "MB (编码器实际需 " + encMemMB + "MB ≈ 10.5×字典)");
                }

                bos = new BufferedOutputStream(fos = new com.pigpress.core.engine.SafeFileOutputStream(outputPath));
                XZOutputStream xzos = new XZOutputStream(bos, options);

                byte[] buffer = new byte[65536];
                int len;
                long processed = 0;
                while ((len = fis.read(buffer)) > 0) {
                    if (callback.isCancelled()) throw new CompressCancelledException();
                    xzos.write(buffer, 0, len);
                    processed += len;
                    callback.onProgress(processed, totalSize, "XZ 压缩中");
                }
                // finish() 把全部数据刷进 bos；之后 close 的任何 EIO 都不丢数据
                xzos.finish();
                xzos.close();
                try { bos.close(); bos = null; } catch (Throwable ce) {
                    callback.onLog("⚠ close 报 " + ce.getMessage() + "（FUSE 抽风，校验落盘文件…）");
                }
                try { fos.close(); fos = null; } catch (Throwable ce) { /* 同上 */ }

                // 落盘校验：文件存在且非空即成功
                File out = new File(outputPath);
                if (out.exists() && out.length() > 0) {
                    callback.onComplete(outputPath, true, null);
                    return;
                }
                callback.onComplete(outputPath, false, "输出文件校验失败（0 字节）");
                return;
            } catch (Throwable e) {
                lastError = e;
                // 非 OOM 错误，或字典已到 4MB 底线 → 不重试
                if (!(e instanceof OutOfMemoryError) || dictSize <= 4096) {
                    callback.onComplete(outputPath, false, e.getMessage());
                    return;
                }
                // OOM → 字典减半重试
                dictSize = Math.max(dictSize / 2, 4096);
                // 立刻回收内存再重试
                System.gc();
                callback.onLog("⚠ 内存不足 (OOM)，字典降到 " +
                    (dictSize / 1024 / 1024) + "MB 重试…");
                // 刷新可用内存估算
                usedMem = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
                availMem = maxMem - usedMem;
                budget = (long) (availMem * 0.75);
            }
        }
        callback.onComplete(outputPath, false,
            lastError != null ? lastError.getMessage() : "XZ 压缩失败 (内存不足)");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String originalName = inputPath.replaceAll("(?i)\\.xz$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             XZInputStream xzis = new XZInputStream(bis);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {
            byte[] buffer = new byte[65536];
            int len;
            while ((len = xzis.read(buffer)) > 0) {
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
        list.add(new ArchiveEntry(new File(archivePath.replaceAll("(?i)\\.xz$", "")).getName(), -1, -1, false, 0));
        return list;
    }
}
