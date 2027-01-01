package com.pigpress.core.engine;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;

/**
 * 压缩格式策略接口 — 每种格式实现此接口
 * <p>
 * 统一的 compress / extract 入口，
 * 引擎层根据 CompressConfig.format 查找对应的 IFormatHandler 实例
 */
public interface IFormatHandler {

    /**
     * 该处理器对应的格式
     */
    CompressFormat getFormat();

    /**
     * 压缩
     *
     * @param inputPath  输入文件或目录
     * @param outputPath 输出文件路径
     * @param config     压缩配置
     * @param callback   进度回调
     */
    void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback);

    /**
     * 解压
     *
     * @param inputPath  压缩包路径
     * @param outputPath 解压目标目录
     * @param callback   进度回调
     */
    void extract(String inputPath, String outputPath, ProgressCallback callback);

    /**
     * 列出压缩包内容（不解压）
     *
     * @param archivePath 压缩包路径
     * @return 内容列表
     */
    java.util.List<ArchiveEntry> listEntries(String archivePath);

    /**
     * 是否支持压缩（某些格式只读）
     */
    default boolean canCompress() {
        return getFormat().canCompress();
    }
}
