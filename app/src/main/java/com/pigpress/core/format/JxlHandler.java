package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.CliTool;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * JPEG XL (.jxl) — cjxl/djxl CLI (ARM64, jniLibs)
 * 压缩: cjxl in - -q Q -e E (stdout)；解压: djxl in - (PPM stdout) 或 djxl in out.png
 * djxl 的 PNG 只能落文件 — 解压直接 ProcessBuilder 写目标文件，带取消轮询
 */
public class JxlHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.JXL; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        int q = Math.max(1, Math.min(100, config.getAvifQuality()));
        int effort = Math.max(1, Math.min(9, config.getAvifSpeed() + 1));
        callback.onLog("JPEG XL 引擎就绪 (cjxl CLI) | 质量=" + q + " | effort=" + effort);
        try {
            CliTool.CliResult r = CliTool.run(Arrays.asList(
                            NativeTools.tool("cjxl"), inputPath, "-", "-q", String.valueOf(q), "-e", String.valueOf(effort)),
                    new File(outputPath), callback, "JPEG XL 编码中", new File(inputPath).length() / 2);
            if (!r.ok() && r.stderr.contains("reconstruction")) {
                // JPEG 尾部数据过多时 bitstream 重建失败 — 像素无损重试，仅不保留原始 JPG 字节级封装
                callback.onLog("  重试: JPEG 重建数据超限，改用 --allow_jpeg_reconstruction=0（像素无损）");
                new File(outputPath).delete();
                r = CliTool.run(Arrays.asList(
                                NativeTools.tool("cjxl"), inputPath, "-", "-q", String.valueOf(q), "-e", String.valueOf(effort),
                                "--allow_jpeg_reconstruction=0"),
                        new File(outputPath), callback, "JPEG XL 编码中(重试)", new File(inputPath).length() / 2);
            }
            if (!r.ok()) {
                callback.onComplete(outputPath, false, "退出码 " + r.exitCode
                        + (r.stderr.isEmpty() ? "" : "\n" + CliTool.tail(r.stderr)));
                return;
            }
            callback.onComplete(outputPath, true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outputPath, false, "已取消");
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String base = inputPath.replaceAll("(?i)\\.jxl$", "");
        String outName = new File(base).getName() + ".png";
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) outFile = new File(outFile, outName);
        try {
            ProcessBuilder pb = new ProcessBuilder(NativeTools.tool("djxl"), inputPath, outFile.getAbsolutePath());
            Process p = pb.start();
            while (p.isAlive()) {
                if (callback.isCancelled()) {
                    p.destroyForcibly();
                    outFile.delete();
                    callback.onComplete(outFile.getAbsolutePath(), false, "已取消");
                    return;
                }
                Thread.sleep(300);
            }
            int code = p.exitValue();
            if (code != 0) {
                outFile.delete();
                callback.onComplete(outFile.getAbsolutePath(), false, "djxl 退出码 " + code);
                return;
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (Throwable e) {
            outFile.delete();
            callback.onComplete(outFile.getAbsolutePath(), false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        String name = archivePath.replaceAll("(?i)\\.jxl$", "") + ".png";
        list.add(new ArchiveEntry(new File(name).getName(), -1, -1, false, 0));
        return list;
    }
}
