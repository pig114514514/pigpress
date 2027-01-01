package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.NativeTools;

import java.util.Arrays;
import java.util.List;

/**
 * LZFSE — Apple 系压缩（.lzfse），LZVN 内核，解码极快
 * 纯 C CLI（ARM64）打包于 jniLibs，无级别参数
 */
public class LzfseHandler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.LZFSE;
    }

    @Override
    protected String toolName() {
        return "lzfse";
    }

    @Override
    protected String extension() {
        return ".lzfse";
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        return Arrays.asList(NativeTools.tool("lzfse"), "-c", inputPath);
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        return Arrays.asList(NativeTools.tool("lzfse"), "-d", inputPath);
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        return "LZFSE 引擎就绪 | Apple LZVN，无级别参数";
    }

    @Override
    protected double outputRatioHint() {
        return 0.40;
    }
}
