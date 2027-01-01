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
 * 7zz 全量版通用只读处理器 — 7-Zip 25.01 全量引擎（libpigpress_7zz.so）
 * 覆盖：NTFS / FAT / EXT / SquashFS / CramFS / HFS+ / APFS /
 *       DMG / VHD / VHDX / VDI / VMDK / QCOW
 * 仅解压（这些镜像的写入不是压缩场景），列表/解压由 7zz 自动识别格式
 */
public class Generic7zHandler implements IFormatHandler {

    private final CompressFormat fmt;

    public Generic7zHandler(CompressFormat fmt) {
        this.fmt = fmt;
    }

    private static String sevenzz() {
        return com.pigpress.core.engine.NativeTools.tool("7zz");
    }

    @Override
    public CompressFormat getFormat() { return fmt; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, fmt.getDisplayName() + " 仅支持解压");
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
            callback.onComplete(outputPath, false, fmt.getDisplayName() + " 解压失败 (退出码 " + code + ")：镜像可能损坏或文件系统变体不受支持");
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
            List<String> cmd = Arrays.asList(
                sevenzz(), "l", "-slt", "-ba", archivePath);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line, path = null, size = "0", attrs = null;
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
