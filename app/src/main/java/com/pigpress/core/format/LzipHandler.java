package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.NativeTools;

import java.util.Arrays;
import java.util.List;

/**
 * LZIP — LZMA 的干净容器格式（.lz），tar 生态友好，压缩率 ≈ xz
 * 原生可执行文件（lzip 1.24，ARM64）打包于 jniLibs，依赖 libc++_shared.so（已有）
 */
public class LzipHandler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.LZIP;
    }

    @Override
    protected String toolName() {
        return "lzip";
    }

    @Override
    protected String extension() {
        return ".lz";
    }

    /** lzip 级别 1-9 对应字典 1~64MiB，压缩内存 ≈ 字典×9（native 内存，非 Java 堆） */
    private static int level(CompressConfig config) {
        return Math.max(1, Math.min(9, config.getLevel()));
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        return Arrays.asList(NativeTools.tool("lzip"), "-" + level(config), "-c", inputPath);
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        return Arrays.asList(NativeTools.tool("lzip"), "-d", "-c", inputPath);
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        int lv = level(config);
        int dictMiB = lv <= 6 ? lv : (1 << (lv - 3)); // -7→16, -8→32, -9→64
        return "LZIP 引擎就绪 | 级别=-" + lv + " | 估算内存≈" + (dictMiB * 9) + "MB (native)";
    }

    @Override
    protected double outputRatioHint() {
        return 0.32;
    }
}
