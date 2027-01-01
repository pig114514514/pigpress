package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.util.Arrays;
import java.util.List;

/**
 * Zopfli — Google 存档级 DEFLATE 编码器：输出【标准 gzip 流】（兼容性零损失），
 * 比 gzip -9 再小 3~8%，代价是慢约两个数量级 —— 压一次、读无数次的存档场景专用。
 * Zopfli 只是编码器：解压走标准 GZIP 通道（GzipHandler）。
 */
public class ZopfliHandler extends SingleFileCliHandler {

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.ZOPFLI;
    }

    @Override
    protected String toolName() {
        return "zopfli";
    }

    @Override
    protected String extension() {
        return ".gz";
    }

    /** 级别 → 迭代次数：15~100（zopfli 默认 15，100 已是甜点区上限） */
    private static int iterations(int level) {
        return Math.min(100, Math.max(15, level * 11));
    }

    @Override
    protected List<String> compressCommand(String inputPath, CompressConfig config) {
        int level = Math.max(1, Math.min(9, config.getLevel()));
        return Arrays.asList(
                NativeTools.tool("zopfli"), "--gzip", "--i" + iterations(level), "-c", inputPath);
    }

    @Override
    protected List<String> extractCommand(String inputPath) {
        // Zopfli 是纯编码器，本方法不会被调用（extract 已重写为 GzipHandler 委托）
        throw new UnsupportedOperationException("Zopfli 仅为编码器");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        // .gz 解压统一走标准通道
        new GzipHandler().extract(inputPath, outputPath, callback);
    }

    @Override
    protected String engineInfo(CompressConfig config) {
        int level = Math.max(1, Math.min(9, config.getLevel()));
        return "Zopfli 引擎就绪 | 迭代=" + iterations(level)
                + " | 输出为标准 GZIP 流（慢工出细活，输出仍可被任何 gzip 工具打开）";
    }

    @Override
    protected double outputRatioHint() {
        return 0.32;
    }
}
