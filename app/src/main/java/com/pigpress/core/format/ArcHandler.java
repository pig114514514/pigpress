package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * libarchive arc CLI 通用只读处理器
 * 覆盖 arc CLI 已编入的 reader：ISO9660 / LHA 等
 * 只支持解压
 */
public class ArcHandler implements IFormatHandler {

    private final CompressFormat fmt;
    private final String label;

    public ArcHandler(CompressFormat fmt, String label) {
        this.fmt = fmt;
        this.label = label;
    }

    @Override
    public CompressFormat getFormat() { return fmt; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, label + " 暂不支持压缩（只读解包）");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        new File(outputPath).mkdirs();
        // 同名文件策略：非覆盖模式先解到暂存区再按策略合并
        boolean stage = com.pigpress.core.engine.ExtractOptions.needStaging();
        File workDir = stage ? com.pigpress.core.engine.ExtractOptions.stageDir() : null;
        if (stage && workDir == null) { stage = false; workDir = new File(outputPath); } // 暂存不可用→直解
        try {
            List<String> cmd = Arrays.asList(
                com.pigpress.core.engine.NativeTools.tool("arc"), "x", inputPath, workDir.getAbsolutePath());
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder err = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("已解压") || line.startsWith("ERR")) err.append(line).append('\n');
                if (callback.isCancelled()) { p.destroyForcibly(); callback.onComplete(outputPath, false, "已取消"); return; }
            }
            int code = p.waitFor();
            if (code != 0) {
                callback.onComplete(outputPath, false, label + " 解压失败 (退出码 " + code + ")："
                    + (err.length() > 0 ? err.toString().trim() : "文件可能损坏"));
                return;
            }
            if (stage) com.pigpress.core.engine.ExtractOptions.mergeStaged(workDir, new File(outputPath), callback);
            callback.onComplete(outputPath, true, null);
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> entries = new ArrayList<>();
        try {
            List<String> cmd = Arrays.asList(
                com.pigpress.core.engine.NativeTools.tool("arc"), "l", archivePath);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                try {
                    long size = Long.parseLong(line.substring(0, tab).trim());
                    String name = line.substring(tab + 1);
                    boolean isDir = name.endsWith("/") || name.endsWith("\\");
                    if (isDir) name = name.substring(0, name.length() - 1);
                    entries.add(new ArchiveEntry(name, size, -1, isDir, 0));
                } catch (NumberFormatException ignored) {}
            }
            p.waitFor();
        } catch (Throwable ignored) {}
        return entries;
    }
}
