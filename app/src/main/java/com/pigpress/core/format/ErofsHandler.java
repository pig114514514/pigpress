package com.pigpress.core.format;

import com.pigpress.core.algo.PigpackManager;
import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * EROFS 只读镜像 (.erofs) — fsck.erofs CLI (ARM64, jniLibs)
 * 安卓系统镜像格式（LZ4 压缩），仅解压
 * 列目录 = 解到临时目录再走树（fsck 无列表模式，浏览会有一次完整解包开销）
 */
public class ErofsHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.EROFS; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, "EROFS 不支持压缩（请用 ZIP 或 7z）");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        File outDir = new File(outputPath);
        if (!outDir.isDirectory() && !outDir.mkdirs()) {
            callback.onComplete(outputPath, false, "无法创建输出目录: " + outputPath);
            return;
        }
        // 同名文件策略：非覆盖模式先解到暂存区再按策略合并
        boolean stage = com.pigpress.core.engine.ExtractOptions.needStaging();
        File workDir = stage ? com.pigpress.core.engine.ExtractOptions.stageDir() : null;
        if (stage && workDir == null) { stage = false; workDir = outDir; } // 暂存不可用→直解
        try {
            List<String> cmd = Arrays.asList(
                    NativeTools.tool("fsckerofs"),
                    "--extract=" + workDir.getAbsolutePath(), "-y",
                    inputPath);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder err = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            long files = 0;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Extracted") || line.contains("Extract")) files++;
                if (line.startsWith("ERR") || line.contains("error") || line.contains("failed"))
                    err.append(line).append('\n');
                if (callback.isCancelled()) {
                    p.destroyForcibly();
                    callback.onComplete(outputPath, false, "已取消");
                    return;
                }
            }
            int code = p.waitFor();
            if (code != 0) {
                callback.onComplete(outputPath, false, "EROFS 解包失败 (退出码 " + code + ")："
                        + (err.length() > 0 ? err.toString().trim() : "镜像可能损坏"));
                return;
            }
            callback.onLog("EROFS 解包完成" + (files > 0 ? "，输出 " + files + " 项" : ""));
            if (stage) com.pigpress.core.engine.ExtractOptions.mergeStaged(workDir, outDir, callback);
            callback.onComplete(outputPath, true, null);
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        // fsck.erofs 无列表模式 — 解到临时目录走树（镜像大时会慢，先解再看）
        List<ArchiveEntry> entries = new ArrayList<>();
        File tmpBase = null;
        try {
            File cache = PigpackManager.context().getCacheDir();
            tmpBase = new File(cache, "erofs_list_" + System.currentTimeMillis());
            if (!tmpBase.mkdirs()) return entries;

            List<String> cmd = Arrays.asList(
                    NativeTools.tool("fsckerofs"),
                    "--extract=" + tmpBase.getAbsolutePath(), "-y", archivePath);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getInputStream().read();
            p.waitFor();

            walk(tmpBase, tmpBase, entries);
        } catch (Throwable ignored) {
        } finally {
            deleteTree(tmpBase);
        }
        return entries;
    }

    private static void walk(File base, File dir, List<ArchiveEntry> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            String rel = base.toPath().relativize(f.toPath()).toString().replace(File.separatorChar, '/');
            out.add(new ArchiveEntry(rel, f.isDirectory() ? -1 : f.length(), -1, f.isDirectory(), 0));
            if (f.isDirectory() && out.size() < 20000) walk(base, f, out);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteTree(x);
        f.delete();
    }
}
