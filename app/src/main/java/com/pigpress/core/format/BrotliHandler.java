package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.NativeTools;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Brotli — Google 通用压缩（.br），文本甜点位
 * 原生 CLI（ARM64）打包于 jniLibs，级别 0-11（10-11 为极限档）
 * 输出标准 .br 流，任何解压器兼容
 */
public class BrotliHandler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.BROTLI;
    }

    @Override
    protected String toolName() {
        return "brotli";
    }

    @Override
    protected String extension() {
        return ".br";
    }

    private static int level(CompressConfig config) {
        return Math.max(0, Math.min(11, config.getLevel()));
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        List<String> cmd = new ArrayList<>();
        cmd.add(NativeTools.tool("brotli"));
        cmd.add("-q"); cmd.add(String.valueOf(level(config)));
        cmd.add("-c"); cmd.add(inputPath);
        return cmd;
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        return Arrays.asList(NativeTools.tool("brotli"), "-d", "-c", inputPath);
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        int lv = level(config);
        String desc = lv <= 4 ? "快速" : lv <= 9 ? "标准" : "极限";
        return "Brotli 引擎就绪 | 级别=" + lv + " (" + desc + ")";
    }

    @Override
    protected double outputRatioHint() {
        return 0.30;
    }
}
