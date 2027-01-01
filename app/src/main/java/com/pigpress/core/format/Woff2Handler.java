package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.CliTool;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * WOFF2 字体处理器 — Google woff2 1.0.2 + Brotli 1.1.0 静态链接 CLI
 * c: TTF/OTF → WOFF2；d: WOFF2 → TTF
 * 单文件转换格式，不支持目录与列表
 */
public class Woff2Handler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.WOFF2; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入文件不存在");
            return;
        }
        if (inputFile.isDirectory()) {
            callback.onComplete(outputPath, false, "WOFF2 不支持目录，仅支持单个 TTF/OTF 字体文件");
            return;
        }
        List<String> cmd = Arrays.asList(NativeTools.tool("woff2"), "c", inputPath);
        callback.onLog("WOFF2 压缩中 (Brotli 后端) | 级别参数不适用");
        CliTool.CliResult r;
        try {
            r = CliTool.run(cmd, new File(outputPath), callback, "WOFF2 压缩中", inputFile.length());
        } catch (java.io.IOException e) {
            callback.onComplete(outputPath, false, "WOFF2 压缩失败 | " + e.getMessage());
            return;
        }
        if (r.ok()) {
            callback.onComplete(outputPath, true, null);
        } else {
            callback.onComplete(outputPath, false, "WOFF2 压缩失败 | " + CliTool.tail(r.stderr));
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        File outDir = new File(outputPath);
        File outFile;
        if (outDir.isDirectory()) {
            String base = new File(inputPath).getName().replaceAll("(?i)\\.woff2$", "");
            outFile = new File(outDir, base + ".ttf");
        } else {
            outFile = new File(outputPath.replaceAll("(?i)\\.woff2$", "") + ".ttf");
        }
        List<String> cmd = Arrays.asList(NativeTools.tool("woff2"), "d", inputPath);
        callback.onLog("WOFF2 解压中 → " + outFile.getName());
        CliTool.CliResult r;
        try {
            r = CliTool.run(cmd, outFile, callback, "WOFF2 解压中", new File(inputPath).length());
        } catch (java.io.IOException e) {
            callback.onComplete(outFile.getAbsolutePath(), false, "WOFF2 解压失败 | " + e.getMessage());
            return;
        }
        if (r.ok()) {
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } else {
            callback.onComplete(outFile.getAbsolutePath(), false, "WOFF2 解压失败 | " + CliTool.tail(r.stderr));
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        return Collections.emptyList();
    }
}
