package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.engine.NativeTools;

import io.github.flanglet.kanzi.app.BlockCompressor;
import io.github.flanglet.kanzi.app.BlockDecompressor;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Kanzi — 纯 Java 压缩器 (.knz)
 * 锁版本: 2026-09-12 并入源码（vendor 包），不同版本编解码器互不兼容
 * 级别 0-9；jobs=2（保守，手机 8 核可跑）
 */
public class KanziHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.KANZI; }

    @Override
    public boolean canCompress() { return true; }

    private static int level(CompressConfig config) {
        return Math.max(0, Math.min(9, config.getLevel()));
    }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onLog("Kanzi 引擎就绪 (纯Java) | 级别=" + level(config) + " | jobs=2");
        try {
            Map<String, Object> ctx = new HashMap<>();
            ctx.put("inputName", inputPath);
            ctx.put("outputName", outputPath);
            ctx.put("level", level(config));
            ctx.put("jobs", 2);
            ctx.put("overwrite", true);
            ctx.put("checksum", true);
            ctx.put("verbosity", 0);
            int r = new BlockCompressor(ctx).call();
            if (r < 0) {
                callback.onComplete(outputPath, false, "Kanzi 返回 " + r);
                return;
            }
            callback.onComplete(outputPath, true, null);
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        // outputPath 可能是目录 → 落盘文件名 = 去扩展名
        String originalName = inputPath.replaceAll("(?i)\\.knz$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }
        try {
            Map<String, Object> ctx = new HashMap<>();
            ctx.put("inputName", inputPath);
            ctx.put("outputName", outFile.getAbsolutePath());
            ctx.put("jobs", 2);
            ctx.put("overwrite", true);
            ctx.put("checksum", true);
            ctx.put("verbosity", 0);
            int r = new BlockDecompressor(ctx).call();
            if (r < 0) {
                callback.onComplete(outFile.getAbsolutePath(), false, "Kanzi 返回 " + r);
                return;
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        String name = archivePath.replaceAll("(?i)\\.knz$", "");
        list.add(new ArchiveEntry(new File(name).getName(), -1, -1, false, 0));
        return list;
    }
}
