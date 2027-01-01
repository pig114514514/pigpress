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
 * WIM 镜像处理器 — 7-Zip 25.01 全量版 7zz CLI（libpigpress_7zz.so）
 * 支持：压缩（-twim，XPRESS）+ 解压 + 列表
 * WIM 是 Windows 系统镜像格式，LZMS/XPRESS/LZX 解码全在 7zz 内
 */
public class WimHandler implements IFormatHandler {

    private static String sevenzz() {
        return com.pigpress.core.engine.NativeTools.tool("7zz");
    }

    @Override
    public CompressFormat getFormat() { return CompressFormat.WIM; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File input = new File(inputPath);
        if (!input.exists()) {
            callback.onComplete(outputPath, false, "输入路径不存在");
            return;
        }
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(sevenzz());
            cmd.add("a");
            cmd.add("-y");
            cmd.add("-twim");
            int level = Math.max(0, Math.min(9, config.getLevel()));
            cmd.add("-mx" + level);
            cmd.add(outputPath);
            String entryName = input.getName();
            if (input.isDirectory()) {
                // 目录 → 进入父目录打包 "./名字"，避免 WIM 里多套一层绝对路径
                cmd.add("./" + entryName);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(input.getParentFile());
                run(pb, callback, outputPath, null);
            } else {
                cmd.add(input.getAbsolutePath());
                run(new ProcessBuilder(cmd), callback, outputPath, null);
            }
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        new File(outputPath).mkdirs();
        boolean stage = com.pigpress.core.engine.ExtractOptions.needStaging();
        File workDir = stage ? com.pigpress.core.engine.ExtractOptions.stageDir() : null;
        if (stage && workDir == null) { stage = false; workDir = new File(outputPath); }
        try {
            List<String> cmd = Arrays.asList(
                sevenzz(), "x", "-y", "-o" + workDir.getAbsolutePath(), inputPath);
            run(new ProcessBuilder(cmd), callback, outputPath, stage ? workDir : null);
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 跑 7zz 子进程：0=成功 1=警告（视为成功） 其余失败 */
    private void run(ProcessBuilder pb, ProgressCallback callback, String outputPath, File stageDir) throws Exception {
        pb.redirectErrorStream(true);
        Process p = pb.start();
        BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
        String line;
        while ((line = br.readLine()) != null) {
            if (callback.isCancelled()) { p.destroyForcibly(); callback.onComplete(outputPath, false, "已取消"); return; }
        }
        int code = p.waitFor();
        if (code != 0 && code != 1) {
            callback.onComplete(outputPath, false, "WIM 操作失败 (退出码 " + code + ")：文件可能损坏或格式变体不受支持");
            return;
        }
        if (stageDir != null)
            com.pigpress.core.engine.ExtractOptions.mergeStaged(stageDir, new File(outputPath), callback);
        callback.onComplete(outputPath, true, null);
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> entries = new ArrayList<>();
        try {
            // -slt 机器可读：Path/Size/Attributes/Folder
            List<String> cmd = Arrays.asList(
                sevenzz(), "l", "-slt", "-ba", archivePath);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line, path = null, size = "0", attrs = null;
            List<String[]> block = new ArrayList<>();
            List<String> paths = new ArrayList<>(), sizes = new ArrayList<>(), attrss = new ArrayList<>();
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) {
                    if (path != null) {
                        paths.add(path); sizes.add(size); attrss.add(attrs == null ? "" : attrs);
                        path = null; size = "0"; attrs = null;
                    }
                    continue;
                }
                int eq = line.indexOf(" = ");
                if (eq <= 0) continue;
                String k = line.substring(0, eq), v = line.substring(eq + 3);
                if (k.equals("Path")) path = v;
                else if (k.equals("Size")) size = v.trim();
                else if (k.equals("Attributes")) attrs = v;
            }
            if (path != null) { paths.add(path); sizes.add(size); attrss.add(attrs == null ? "" : attrs); }
            p.waitFor();
            for (int i = 0; i < paths.size(); i++) {
                boolean isDir = attrss.get(i).contains("D");
                long sz;
                try { sz = Long.parseLong(sizes.get(i)); } catch (Exception e) { sz = -1; }
                entries.add(new ArchiveEntry(paths.get(i), sz, -1, isDir, 0));
            }
        } catch (Throwable ignored) {}
        return entries;
    }
}
