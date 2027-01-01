package com.pigpress.core.engine;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.format.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 压缩引擎 — 统一入口
 * <p>
 * 根据用户选择的格式，找到对应的 IFormatHandler 来执行压缩/解压
 * 这是整个 App 的核心调度器
 */
public class CompressEngine {

    private static final String TAG = "CompressEngine";

    // 格式 → 处理器 映射表
    private static final Map<CompressFormat, IFormatHandler> handlers = new HashMap<>();

    static {
        // 注册所有格式处理器
        register(new ZipHandler());
        register(new GzipHandler());
        register(new TarHandler());
        register(new Bzip2Handler());
        register(new XzHandler());
        register(new ZstdHandler());
        register(new Lz4Handler());
        register(new ZpaqHandler());
        register(new CmixHandler());
        register(new com.pigpress.core.format.LpaqHandler());
        register(new LzmaHandler());
        register(new Bzip3Handler());
        register(new com.pigpress.core.format.BscHandler());
        register(new com.pigpress.core.format.LrzHandler());
        register(new com.pigpress.core.format.LzopHandler());
        register(new com.pigpress.core.format.SnappyHandler());
        register(new LzipHandler());
        register(new com.pigpress.core.format.PaqHandler());   // v1.47.37: paq8 转正
        register(new LzfseHandler());
        register(new BrotliHandler());
        register(new ZopfliHandler());
        register(new PcompressHandler());
        register(new ZHandler());
        register(new CpioHandler());
        register(new ArHandler());
        register(new ArjHandler());
        register(new RpmHandler());
        register(new CabHandler());
        register(new com.pigpress.core.format.ArcHandler(CompressFormat.ISO9660, "ISO 镜像"));
        register(new com.pigpress.core.format.ArcHandler(CompressFormat.LHA, "LHA/LZH"));
        register(new com.pigpress.core.format.ArcHandler(CompressFormat.XAR, "XAR"));
        register(new com.pigpress.core.format.WimHandler());
        register(new com.pigpress.core.format.Woff2Handler());
        for (CompressFormat f : new CompressFormat[]{
                CompressFormat.NTFS, CompressFormat.FAT, CompressFormat.EXT,
                CompressFormat.SQUASHFS, CompressFormat.CRAMFS, CompressFormat.HFS,
                CompressFormat.APFS, CompressFormat.DMG, CompressFormat.VHD,
                CompressFormat.VHDX, CompressFormat.VDI, CompressFormat.VMDK,
                CompressFormat.QCOW, CompressFormat.UDF, CompressFormat.SPARSE,
                CompressFormat.AVB, CompressFormat.MBR, CompressFormat.GPT,
                CompressFormat.APM, CompressFormat.LVM, CompressFormat.UEFI})
            register(new com.pigpress.core.format.Generic7zHandler(f));
        register(new com.pigpress.core.format.ErofsHandler());
        register(new com.pigpress.core.format.Generic7zHandler(CompressFormat.CHM));
        register(new SevenZHandler());
        register(new RarHandler());
        register(new com.pigpress.core.format.ExternalAlgoHandler());
        register(new com.pigpress.core.format.KanziHandler());
        register(new com.pigpress.core.format.FlacHandler());
        register(new com.pigpress.core.format.WavpackHandler());
        register(new com.pigpress.core.format.JxlHandler());
        register(new com.pigpress.core.format.PigchatHandler());   // v1.47.32: PigChat 聊天包互通
        register(new com.pigpress.core.format.PigchatCHandler());  // v1.47.32: PigChat 未压缩包
        register(new com.pigpress.core.format.GitBundleHandler()); // dev228: git bundle 读写（纯 Java，无 git 依赖）
    }

    private static void register(IFormatHandler handler) {
        handlers.put(handler.getFormat(), handler);
    }

    /**
     * 获取指定格式的处理器
     */
    public static IFormatHandler getHandler(CompressFormat format) {
        return handlers.get(format);
    }

    /**
     * 执行压缩
     *
     * @param inputPath  输入文件/目录
     * @param outputPath 输出路径
     * @param config     压缩配置（格式、级别、字典大小等）
     * @param callback   进度回调
     */
    public static void compress(String inputPath, String outputPath,
                                 CompressConfig config, ProgressCallback callback) {
        CompressFormat format = config.getFormat();
        IFormatHandler handler = handlers.get(format);

        if (handler == null) {
            callback.onComplete(outputPath, false, "不支持的格式: " + format.getDisplayName());
            return;
        }

        if (!handler.canCompress()) {
            callback.onComplete(outputPath, false, format.getDisplayName() + " 不支持压缩（仅解压）");
            return;
        }

        callback.onLog("▶ 开始 " + format.getDisplayName() + " 压缩");
        callback.onLog("  输入: " + inputPath);
        callback.onLog("  输出: " + outputPath);
        callback.onLog("  级别: " + config.getLevel());
        callback.onLog("  线程: " + config.getThreadCount());

        handler.compress(inputPath, outputPath, config, callback);
    }

    /**
     * 执行解压
     */
    public static void extract(String inputPath, String outputPath,
                                CompressConfig config, ProgressCallback callback) {
        // 装填解压期设置（文件名编码 / 同名文件策略）
        try { com.pigpress.core.engine.ExtractOptions.load(com.pigpress.core.algo.PigpackManager.context()); }
        catch (Throwable ignored) { }

        CompressFormat format = config.getFormat();
        IFormatHandler handler = handlers.get(format);

        if (handler == null) {
            callback.onComplete(outputPath, false, "不支持的格式: " + format.getDisplayName());
            return;
        }

        callback.onLog("▶ 开始 " + format.getDisplayName() + " 解压");
        handler.extract(inputPath, outputPath, callback);
    }

    /**
     * 列出压缩包内容
     */
    public static java.util.List<ArchiveEntry> listEntries(String archivePath, CompressFormat format) {
        IFormatHandler handler = handlers.get(format);
        if (handler == null) return java.util.Collections.emptyList();
        return handler.listEntries(archivePath);
    }
}
