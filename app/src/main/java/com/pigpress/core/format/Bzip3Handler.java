package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.NativeTools;

import java.util.Arrays;
import java.util.List;

/**
 * BZIP3 — bzip2 精神续作：BWT + ANS 熵编码，竞赛级压缩率 + 理智内存
 * 原生可执行文件（bzip3 1.x，ARM64）打包于 jniLibs
 */
public class Bzip3Handler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.BZIP3;
    }

    @Override
    protected String toolName() {
        return "bzip3";
    }

    @Override
    protected String extension() {
        return ".bz3";
    }

    /** 级别 → 块大小(MiB)：1-3→1，4-6→4，7-9→8（内存 ≈ 块×6×线程，很温和） */
    private static int blockMiB(int level) {
        return level <= 3 ? 1 : level <= 6 ? 4 : 8;
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        int level = Math.max(1, Math.min(9, config.getLevel()));
        int jobs = Math.max(1, Math.min(4, config.getThreadCount()));
        return Arrays.asList(
                NativeTools.tool("bzip3"), "-e", "-c",
                "-b", String.valueOf(blockMiB(level)),
                "-j", String.valueOf(jobs),
                inputPath);
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        return Arrays.asList(NativeTools.tool("bzip3"), "-d", "-c", inputPath);
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        int level = Math.max(1, Math.min(9, config.getLevel()));
        int jobs = Math.max(1, Math.min(4, config.getThreadCount()));
        return "BZIP3 引擎就绪 | 块=" + blockMiB(level) + "MiB | 线程=" + jobs;
    }

    @Override
    protected double outputRatioHint() {
        return 0.35;
    }
}
