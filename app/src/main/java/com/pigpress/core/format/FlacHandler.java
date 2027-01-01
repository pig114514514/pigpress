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
 * FLAC 无损音频 (.flac) — flac CLI (ARM64, jniLibs)
 * WAV 输入直接编码；其他音频先 MediaCodec 解码到 PCM 再喂给 flac raw 模式
 * 级别 0-8 (映射 config.level 1-9)
 */
public class FlacHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.FLAC; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        int lv = Math.max(1, Math.min(9, config.getLevel())) - 1; // 0-8
        callback.onLog("FLAC 引擎就绪 (flac CLI) | 级别=" + lv);
        File outFile = new File(outputPath);
        try {
            CliTool.CliResult r;
            File pcmFile = null;
            if (inputPath.toLowerCase().endsWith(".wav")) {
                r = CliTool.run(Arrays.asList(
                        NativeTools.tool("flac"), "-" + lv, "-c", "-f", "-s", inputPath),
                        outFile, callback, "FLAC 编码中", new File(inputPath).length() / 2);
            } else {
                // 非 WAV: MediaCodec 解码到 PCM → flac raw 模式
                int[] info = new int[2]; // [sampleRate, channels]
                String pcmPath = AudioCompressor.decodeToPcm(inputPath, config, callback, info);
                if (pcmPath == null) {
                    callback.onComplete(outputPath, false,
                            callback.isCancelled() ? "已取消" : "无法解码音频文件");
                    return;
                }
                pcmFile = new File(pcmPath);
                r = CliTool.run(Arrays.asList(
                                NativeTools.tool("flac"), "-" + lv, "-s", "-f",
                                "--force-raw-format", "--endian=little", "--sign=signed", "--bps=16",
                                "--channels=" + info[1], "--sample-rate=" + info[0], "-c", "-"),
                        pcmFile, outFile, callback, "FLAC 编码中", pcmFile.length() / 2);
                pcmFile.delete();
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
        String originalName = inputPath.replaceAll("(?i)\\.flac$", "") + ".wav";
        File outFile = new File(outputPath);
        if (outFile.isDirectory()) outFile = new File(outFile, new File(originalName).getName());
        try {
            CliTool.CliResult r = CliTool.run(Arrays.asList(
                            NativeTools.tool("flac"), "-d", "-c", "-s", inputPath),
                    outFile, callback, "FLAC 解码中", new File(inputPath).length() * 4);
            if (!r.ok()) {
                callback.onComplete(outFile.getAbsolutePath(), false, "退出码 " + r.exitCode
                        + (r.stderr.isEmpty() ? "" : "\n" + CliTool.tail(r.stderr)));
                return;
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outFile.getAbsolutePath(), false, "已取消");
        } catch (Throwable e) {
            callback.onComplete(outFile.getAbsolutePath(), false, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        String name = archivePath.replaceAll("(?i)\\.flac$", "") + ".wav";
        list.add(new ArchiveEntry(new File(name).getName(), -1, -1, false, 0));
        return list;
    }
}
