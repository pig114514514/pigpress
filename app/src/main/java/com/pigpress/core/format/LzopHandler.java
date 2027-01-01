package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.NativeTools;

import java.util.Arrays;
import java.util.List;

/**
 * LZOP — LZO 系实时压缩器，速度极快压缩率一般（比 LZ4 低速档更平衡）
 * 原生可执行文件（lzop，ARM64）打包于 jniLibs，依赖 liblzo2.so
 * lzop 支持 -c stdout 管道，走标准 SingleFileCliHandler
 */
public class LzopHandler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.LZOP;
    }

    @Override
    protected String toolName() {
        return "lzop";
    }

    @Override
    protected String extension() {
        return ".lzo";
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        int level = Math.max(1, Math.min(9, config.getLevel()));
        return Arrays.asList(NativeTools.tool("lzop"), "-" + level, "-c", inputPath);
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        return Arrays.asList(NativeTools.tool("lzop"), "-d", "-c", inputPath);
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        return "LZOP 引擎就绪 | 级别 " + Math.max(1, Math.min(9, config.getLevel())) + " (LZO 实时档)";
    }

    @Override
    protected double outputRatioHint() {
        return 0.55;
    }
}
