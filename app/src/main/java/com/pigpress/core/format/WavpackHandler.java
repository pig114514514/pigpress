package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.CliTool;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.media.AudioCompressor;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * WavPack 无损音频 (.wv) — wavpack/wvunpack CLI (ARM64, jniLibs)
 * WAV/DFF/DSF 输入直接编码；AIFF 也走原生支持
 * 级别映射 config.level 1-9 → -f / 默认 / -h / -hh
 * 注：纯无损模式（混合模式 -b 为有损，本 Handler 不提供）
 */
public class WavpackHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.WAVPACK; }

    private static String modeFlag(int level) {
        switch (Math.max(1, Math.min(9, level))) {
            case 1: case 2: case 3: return "-f";
            case 7: case 8: return "-h";
            case 9: return "-hh";
            default: return "";   // 4-6 默认模式
        }
    }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        String mode = modeFlag(config.getLevel());
        boolean hybrid = config.getWvHybrid();
        int kbps = Math.max(32, Math.min(320, config.getWvBitrate()));
        callback.onLog("WavPack 引擎就绪 | 模式=" + (mode.isEmpty() ? "标准" : mode)
                + (hybrid ? " | ⚠ 混合(有损) " + kbps + "kbps — 恢复需同目录 .wvc 校正文件" : " | 无损"));
        File outFile = new File(outputPath);
        try {
            ArrayList<String> cmd = new ArrayList<>(Arrays.asList(NativeTools.tool("wavpack")));
            if (!mode.isEmpty()) cmd.add(mode);
            if (hybrid) cmd.add("-b" + kbps); // 混合模式：有损，.wv 旁会生成 .wvc 损失校正文件
            cmd.add("-q"); // 安静模式，进度由 CliTool 按字节估算
            cmd.add("-y"); // 覆盖已存在输出时不再交互确认（防挂起）
            cmd.add(inputPath);

            // wavpack 输出 = 输入名改后缀；用 -o 指定目标路径
            cmd.add("-o");
            cmd.add(outputPath);

            CliTool.CliResult r = CliTool.run(cmd, outFile, callback,
                    "WavPack 编码中", new File(inputPath).length() / 2);
            if (!r.ok()) {
                callback.onComplete(outputPath, false, "退出码 " + r.exitCode
                        + (r.stderr.isEmpty() ? "" : "\n" + CliTool.tail(r.stderr)));
                return;
            }
            // v1.39.3 .wvc 落点修复：wavpack -o 指定输出时，修正包可能按源文件目录落盘
            if (hybrid) {
                File out = new File(outputPath);
                String base = out.getName().replaceAll("(?i)\\.wv$", "");
                File wvcOut = new File(out.getParentFile(), base + ".wvc");
                File src = new File(inputPath);
                File wvcBySrc = new File(src.getParentFile(),
                        src.getName().replaceAll("(?i)\\.[^.]+$", "") + ".wvc");
                File wvcByOut = new File(src.getParentFile(), base + ".wvc");
                File found = null;
                if (wvcOut.exists()) found = wvcOut;        // 正常：就在 .wv 旁
                else if (wvcByOut.exists()) found = wvcByOut;
                else if (wvcBySrc.exists()) found = wvcBySrc;
                if (found != null && !found.equals(wvcOut)) {
                    // 搬到 .wv 旁边（还原时 wvunpack 只认同目录同名配对）
                    java.io.FileInputStream fis = new java.io.FileInputStream(found);
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(wvcOut);
                    byte[] buf = new byte[65536]; int len;
                    while ((len = fis.read(buf)) > 0) fos.write(buf, 0, len);
                    fis.close(); fos.close();
                    found.delete();
                    callback.onLog("✓ 修正包已归位 → " + wvcOut.getName());
                } else if (wvcOut.exists()) {
                    callback.onLog("✓ 修正包 " + wvcOut.getName() + " 与 .wv 同目录（还原无损就靠它俩配对）");
                } else {
                    callback.onLog("⚠ 未发现 .wvc 修正包（混合模式异常，仅生成有损 .wv）");
                }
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
        String originalName = inputPath.replaceAll("(?i)\\.wv$", "") + ".wav";
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) outFile = new File(outFile, new File(originalName).getName());
        try {
            // v1.39.2 .wvc 校正文件提示：同目录同名配对才还原无损（wvunpack 自动合并）
            File src = new File(inputPath);
            File wvc = new File(src.getParentFile(),
                    src.getName().replaceAll("(?i)\\.wv$", "") + ".wvc");
            if (wvc.exists()) {
                callback.onLog("✓ 发现校正文件 " + wvc.getName() + "，将还原完整无损");
            } else {
                callback.onLog("ℹ 未发现 .wvc 校正文件"
                        + "（混合模式的包解出的是有损底座；标准无损包无此文件，属正常）");
            }
            CliTool.CliResult r = CliTool.run(Arrays.asList(
                            NativeTools.tool("wvunpack"), "-q", "-y",
                            inputPath, "-o", outFile.getAbsolutePath()),
                    outFile, callback, "WavPack 解码中", new File(inputPath).length() * 4);
            if (!r.ok()) {
                callback.onComplete(outFile.getAbsolutePath(), false, "退出码 " + r.exitCode
                        + (r.stderr.isEmpty() ? "" : "\n" + CliTool.tail(r.stderr)));
                return;
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outFile.getAbsolutePath(), false, "已取消");
        } catch (Throwable e) {
            callback.onComplete(outFile.getAbsolutePath(), false,
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> entries = new ArrayList<>();
        long size = new File(archivePath).length();
        String name = new File(archivePath).getName().replaceAll("(?i)\\.wv$", "") + ".wav";
        entries.add(new ArchiveEntry(name, size, -1, false, 0));
        return entries;
    }
}
