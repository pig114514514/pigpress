package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.ProgressCallback;
import org.apache.commons.compress.compressors.z.ZCompressorInputStream;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Z 格式处理器 (.Z)
 * Unix compress (LZW 算法)，老式 Unix 系统上的压缩格式
 * 只支持解压
 */
public class ZHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.Z; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        // v1.14.0: 级别滑条 1-9 映射 LZW 最大码宽 -b（9~16 bit，b16=默认最优档）
        // 码宽越大字典越大压缩越好；b16 走 libarchive zc（历史路径），b9~b15 走 ncompress 引擎
        // v1.16.1: 设置里的"Z (Unix) 码宽"可强制覆盖（z_bits）
        int level = Math.max(1, config.getLevel());
        int bits = config.getZBits() > 0
                ? Math.max(9, Math.min(16, config.getZBits()))
                : Math.min(16, 8 + level);
        String engine;
        java.util.List<String> cmd;
        if (bits >= 16) {
            engine = "libarchive LZW b16";
            cmd = java.util.Arrays.asList(com.pigpress.core.engine.NativeTools.tool("zc"), "c", inputPath);
        } else {
            engine = "ncompress LZW b" + bits;
            cmd = java.util.Arrays.asList(com.pigpress.core.engine.NativeTools.tool("ncompress"),
                    "-c", "-f", "-b" + bits, inputPath);
        }
        callback.onLog(".Z 引擎就绪 (" + engine + ")");
        try {
            long inSize = new File(inputPath).length();
            com.pigpress.core.engine.CliTool.CliResult r = com.pigpress.core.engine.CliTool.run(
                    cmd, new File(outputPath), callback, ".Z 压缩中", inSize / 2);
            if (!r.ok()) {
                callback.onComplete(outputPath, false, "退出码 " + r.exitCode
                        + (r.stderr.isEmpty() ? "" : "\n" + com.pigpress.core.engine.CliTool.tail(r.stderr)));
                return;
            }
            callback.onComplete(outputPath, true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outputPath, false, "已取消");
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        String originalName = inputPath.replaceAll("(?i)\\.(Z|z)$", "");
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outFile, new File(originalName).getName());
        }
        try (FileInputStream fis = new FileInputStream(inputPath);
             BufferedInputStream bis = new BufferedInputStream(fis);
             ZCompressorInputStream zis = new ZCompressorInputStream(bis);
             FileOutputStream fos = new com.pigpress.core.engine.SafeFileOutputStream(outFile)) {

            callback.onLog("Z (Unix compress) 解压开始");
            byte[] buffer = new byte[65536];
            int len;
            while ((len = zis.read(buffer)) > 0) {
                if (callback.isCancelled()) throw new CompressCancelledException();
                fos.write(buffer, 0, len);
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (Exception e) {
            callback.onComplete(outFile.getAbsolutePath(), false, e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        String name = archivePath.replaceAll("(?i)\\.(Z|z)$", "");
        list.add(new ArchiveEntry(new File(name).getName(), -1, -1, false, 0));
        return list;
    }
}
