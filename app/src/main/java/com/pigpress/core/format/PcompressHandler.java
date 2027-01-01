package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.CliTool;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.File;
import java.util.Arrays;
import java.util.List;

/**
 * PCompress — Moinak Ghosh 的分块并行压缩器（v3.1.0，PigPress ARM64 移植版）。
 * <p>
 * 算法采用 lzmaMt（分块并行 LZMA）：文件切成多块、每块独立 LZMA 压缩、多核同时开工——
 * 多核手机上吞吐远超传统单线程 xz。.pz 格式自带校验头，单文件模式（非归档）。
 * <p>
 * 命令行约定：
 * 压缩  pcompress -c lzmaMt -l N <input> -     （stdout 输出，CliTool 接管落盘）
 * 解压  pcompress -d -                          （stdin 喂入 .pz，stdout 还原数据）
 */
public class PcompressHandler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.PCOMPRESS;
    }

    @Override
    protected String toolName() {
        return "pcompress";
    }

    @Override
    protected String extension() {
        return ".pz";
    }

    /** app 级别 1-14 直通 pcompress（1-9 常规，10-14 重档：27bit 字典+fb128，内存换压缩率） */
    private static int level(CompressConfig config) {
        return Math.max(1, Math.min(14, config.getLevel()));
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        // 线程数不传：pcompress 自动取全部在线核（吞吐型负载，大小核都能吃满）
        return Arrays.asList(
                NativeTools.tool("pcompress"),
                "-c", "lzmaMt",
                "-l", String.valueOf(level(config)),
                inputPath, "-");
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        // stdin 喂入 + stdout 还原（extract() 里配合 CliTool.run 的 stdin 重载）
        return Arrays.asList(NativeTools.tool("pcompress"), "-d", "-");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入文件不存在");
            return;
        }
        if (!NativeTools.available(toolName())) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool(toolName()));
            return;
        }

        String originalName = inputPath;
        String ext = extension().toLowerCase();
        if (originalName.toLowerCase().endsWith(ext)) {
            originalName = originalName.substring(0, originalName.length() - ext.length());
        }
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outputPath, new File(originalName).getName());
        }

        long inSize = inputFile.length();
        callback.onLog(getFormat().getDisplayName() + " 引擎就绪 (CLI·并行)");

        try {
            CliTool.CliResult r = CliTool.run(extractCommand(inputPath), inputFile, outFile,
                    callback, getFormat().getDisplayName() + " 解压中", (long) (inSize * decompressRatioHint()));
            if (!r.ok()) {
                callback.onComplete(outFile.getAbsolutePath(), false, "退出码 " + r.exitCode
                        + (r.stderr.isEmpty() ? "" : "\n" + CliTool.tail(r.stderr)));
                return;
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outFile.getAbsolutePath(), false, "已取消");
        } catch (Exception e) {
            callback.onComplete(outFile.getAbsolutePath(), false, e.getMessage());
        }
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        return "PCompress lzmaMt 引擎就绪 | 级别=" + level(config)
                + " | 分块并行 LZMA，多核吞吐 · .pz 格式";
    }

    @Override
    protected double outputRatioHint() {
        return 0.35;
    }
}
