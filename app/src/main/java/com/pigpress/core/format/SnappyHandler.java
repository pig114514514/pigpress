package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.NativeTools;

import java.util.Arrays;
import java.util.List;

/**
 * Snappy — Google 实时压缩（.sz，framing 规范格式）
 * 原生可执行文件（snzip，ARM64，静态链 libsnappy）打包于 jniLibs
 * 走标准 SingleFileCliHandler；-t framing2 = 官方 framing_format.txt 规范
 * （10 字节流标识 ff 06 00 00 "sNaPpY"，chunk 带 CRC32C 校验）
 * Snappy 设计目标是解压速度，压缩率弱于 gzip — 但速度碾压
 */
public class SnappyHandler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.SNAPPY;
    }

    @Override
    protected String toolName() {
        return "snzip";
    }

    @Override
    protected String extension() {
        return ".sz";
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        return Arrays.asList(NativeTools.tool("snzip"), "-t", "framing2", "-k", "-c", inputPath);
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        return Arrays.asList(NativeTools.tool("snzip"), "-t", "framing2", "-d", "-c", inputPath);
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        return "Snappy 引擎就绪 | Google 实时压缩，无级别参数，解压极快";
    }

    @Override
    protected double outputRatioHint() {
        return 0.55;
    }
}
