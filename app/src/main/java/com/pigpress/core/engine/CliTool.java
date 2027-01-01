package com.pigpress.core.engine;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.List;

/**
 * CLI 工具执行器 — 运行打包在 APK 里的原生压缩器（bzip3/lzip/zopfli/libdeflate…）
 * <p>
 * 约定：工具用 -c 把结果写到 stdout，由本类接管并落盘 ——
 * 天然获得字节数统计（进度）、取消（杀进程）、半成品清理三个能力。
 * stderr 由后台线程排水，防止管道写满导致子进程卡死。
 */
public final class CliTool {

    public static class CliResult {
        public final int exitCode;
        public final String stderr;
        /** 实际从 stdout 落盘的字节数 —— 0 = 引擎零输出（rc=0 也可能是坏流，见 v1.34.2 snzip 教训） */
        public final long writtenBytes;

        CliResult(int exitCode, String stderr, long writtenBytes) {
            this.exitCode = exitCode;
            this.stderr = stderr;
            this.writtenBytes = writtenBytes;
        }

        public boolean ok() { return exitCode == 0; }
    }

    private CliTool() {}

    /**
     * 带 stdin 喂料的运行 — 进程从 inputFile 读输入、结果写 stdout（如 pcompress -d -）。
     * 其余行为与 run() 完全一致：进度/取消/半成品清理。
     */
    public static CliResult run(List<String> cmd, File inputFile, File outputFile,
                                ProgressCallback callback, String msg, long totalSize)
            throws IOException, CompressCancelledException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectInput(inputFile);
        return runInternal(pb, cmd, outputFile, callback, msg, totalSize);
    }

    /**
     * @param cmd                 完整命令（cmd[0] 为可执行文件路径）
     * @param outputFile          stdout 的落盘目标
     * @param callback            进度回调（isCancelled 触发终止）
     * @param progressMessage     进度文案
     * @param estimatedOutputSize 输出大小粗略估计（进度百分比分母，<=0 时按 1 处理）
     */
    public static CliResult run(List<String> cmd, File outputFile, ProgressCallback callback,
                                String progressMessage, long estimatedOutputSize)
            throws IOException, CompressCancelledException {
        return runInternal(new ProcessBuilder(cmd), cmd, outputFile, callback,
                progressMessage, estimatedOutputSize);
    }

    private static CliResult runInternal(ProcessBuilder pb, List<String> cmd, File outputFile,
                                         ProgressCallback callback, String progressMessage,
                                         long estimatedOutputSize)
            throws IOException, CompressCancelledException {
        // lzip 等依赖 libc++_shared.so（jniLibs 安装时解压到 nativeLibraryDir）——
        // 动态链接器不会自动搜索可执行文件所在目录，必须显式指定
        String libDir = NativeTools.nativeLibDir();
        if (libDir != null) pb.environment().put("LD_LIBRARY_PATH", libDir);

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IOException("无法启动 " + new File(cmd.get(0)).getName() + ": " + e.getMessage());
        }

        // stderr 排水线程（保留尾部 4KB — pcompress 等工具的错误在日志末尾，只留头部会截掉真报错）
        StringBuilder err = new StringBuilder();
        Thread errDrainer = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream()))) {
                char[] buf = new char[2048];
                int n;
                while ((n = reader.read(buf)) > 0) {
                    err.append(buf, 0, n);
                    if (err.length() > 4096) {
                        err.delete(0, err.length() - 4096); // 滑窗：只留最新 4KB
                    }
                }
            } catch (IOException ignored) {
            }
        }, "pigpress-cli-stderr");
        errDrainer.setDaemon(true);
        errDrainer.start();

        long total = Math.max(1, estimatedOutputSize);
        long progressStep = Math.max(65536, total / 100);
        long reportedAt = 0;
        boolean cancelled = false;
        final long[] written = {0};

        try (InputStream stdout = process.getInputStream();
             FileOutputStream fos = new FileOutputStream(outputFile)) {
            byte[] buf = new byte[65536];
            int len;
            while ((len = stdout.read(buf)) > 0) {
                if (callback.isCancelled()) {
                    cancelled = true;
                    break;
                }
                fos.write(buf, 0, len);
                written[0] += len;
                if (written[0] - reportedAt >= progressStep) {
                    reportedAt = written[0];
                    // 上限压在 99% 以内，收尾交给 onComplete
                    long shown = Math.min(written[0], total - 1);
                    callback.onProgress(shown, total, progressMessage);
                }
            }
        } finally {
            if (cancelled) process.destroyForcibly();
        }

        if (cancelled) {
            deleteQuietly(outputFile);
            throw new CompressCancelledException();
        }

        try {
            process.waitFor();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            deleteQuietly(outputFile);
            Thread.currentThread().interrupt();
            throw new CompressCancelledException();
        }

        if (process.exitValue() != 0) {
            deleteQuietly(outputFile);
            return new CliResult(process.exitValue(), err.toString().trim(), written[0]);
        }
        return new CliResult(0, err.toString().trim(), written[0]);
    }

    /**
     * 取字符串末尾（错误提示用，避免刷屏）
     */
    public static String tail(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= 300 ? s : "…" + s.substring(s.length() - 300);
    }

    private static void deleteQuietly(File f) {
        try {
            if (f != null && f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }
}
