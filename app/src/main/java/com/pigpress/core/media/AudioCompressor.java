package com.pigpress.core.media;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.engine.ProgressCallback;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Opus 音频压缩 — 支持所有音频格式输入
 * 输入: MP3/AAC/FLAC/M4A/WAV/OGG → PCM → Opus
 * 使用 MediaExtractor + MediaCodec 解码到 PCM，再用 libopus 编码
 */
public class AudioCompressor {

    public static void compressOpus(String inputPath, String outputPath,
                                     CompressConfig config, ProgressCallback callback) {
        // 检查 native 库是否加载
        if (!NativeLib.isLoaded()) {
            callback.onComplete(outputPath, false,
                "Native 库未加载: " + NativeLib.getLoadError());
            return;
        }
        try {
            callback.onLog("▶ Opus 编码 (native libopus)");
            callback.onLog("  输入: " + new File(inputPath).getName());

            // 第一步: 用 MediaExtractor + MediaCodec 解码到 PCM
            int[] audioInfo = new int[2]; // [sampleRate, channels]
            String pcmPath = decodeToPcm(inputPath, config, callback, audioInfo);
            if (pcmPath == null) {
                callback.onComplete(outputPath, false,
                    callback.isCancelled() ? "已取消" : "无法解码音频文件");
                return;
            }

            int actualSampleRate = audioInfo[0];
            int actualChannels = audioInfo[1];

            // Opus 只支持 8000/12000/16000/24000/48000 Hz
            // 如果实际采样率不在这个列表里，用最接近的
            int[] opusRates = {8000, 12000, 16000, 24000, 48000};
            int targetRate = actualSampleRate;
            boolean needResample = false;
            boolean isOpusRate = false;
            for (int r : opusRates) {
                if (r == actualSampleRate) { isOpusRate = true; break; }
            }
            if (!isOpusRate) {
                // 找最接近的 Opus 采样率
                int bestDist = Integer.MAX_VALUE;
                for (int r : opusRates) {
                    int d = Math.abs(r - actualSampleRate);
                    if (d < bestDist) { bestDist = d; targetRate = r; }
                }
                needResample = true;
                callback.onLog("  ⚠ 采样率 " + actualSampleRate + " → " + targetRate + " Hz (Opus 限制, 需重采样)");
            }

            // Opus 只支持 1 或 2 声道
            int pcmChannels = actualChannels; // PCM 文件里的实际声道数
            if (actualChannels > 2) {
                callback.onLog("  ⚠ 声道数 " + actualChannels + " → 2 (Opus 限制, 降混)");
                actualChannels = 2;
            }

            // 如果需要重采样或降混，在编码前完成
            if (needResample || pcmChannels != actualChannels) {
                String resampledPath = resamplePcm(pcmPath, actualSampleRate, targetRate,
                                                    pcmChannels, actualChannels, callback);
                if (resampledPath == null) {
                    new File(pcmPath).delete();
                    callback.onComplete(outputPath, false, "重采样/降混失败");
                    return;
                }
                new File(pcmPath).delete(); // 删掉原始 PCM
                pcmPath = resampledPath;
                actualSampleRate = targetRate; // 更新实际采样率
            }

            // 第二步: 调用 native libopus 编码
            callback.onLog("  开始 Opus 编码: " + targetRate + " Hz, " + actualChannels + " ch");
            int result = NativeLib.opusEncode(pcmPath, outputPath,
                targetRate, actualChannels,
                config.getOpusBitrate(), NativeLib.OPUS_APPLICATION_AUDIO);

            // 清理临时文件
            new File(pcmPath).delete();

            if (result == 0) {
                long outSize = new File(outputPath).length();
                long inSize = new File(inputPath).length();
                callback.onLog(String.format("✅ Opus 编码完成: %,d → %,d bytes (%.1f%%)",
                    inSize, outSize, inSize > 0 ? 100.0 * outSize / inSize : 0));
                callback.onComplete(outputPath, true, null);
            } else if (result == -100 || callback.isCancelled()) {
                new File(outputPath).delete();  // 删除半成品
                callback.onComplete(outputPath, false, "已取消");
            } else {
                String err = switch (result) {
                    case -1 -> "无法打开输入 PCM 文件";
                    case -2 -> "无法读取 PCM 数据";
                    case -3 -> "Opus 编码器创建失败";
                    case -4 -> "无法打开输出文件";
                    default -> "未知错误: " + result;
                };
                callback.onComplete(outputPath, false, err);
            }
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, "Opus 编码异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 用 MediaExtractor + MediaCodec 解码任何音频格式到 PCM
     * 返回 PCM 文件路径，audioInfo[0]=sampleRate, audioInfo[1]=channels
     */
    public static String decodeToPcm(String inputPath, CompressConfig config,
                                       ProgressCallback callback, int[] audioInfo) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        FileOutputStream fos = null;
        File pcmFile = null;
        try {
            extractor.setDataSource(inputPath);

            // 找到音频轨道
            int audioTrack = -1;
            MediaFormat format = null;

            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    format = f;
                    break;
                }
            }

            if (audioTrack == -1) {
                callback.onLog("❌ 文件中没有音频轨道");
                return null;
            }

            extractor.selectTrack(audioTrack);
            String mime = format.getString(MediaFormat.KEY_MIME);

            int sampleRate = 48000;
            int channels = 2;
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            }
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            }

            audioInfo[0] = sampleRate;
            audioInfo[1] = channels;

            callback.onLog(String.format("  格式: %s | 采样率: %d Hz | 声道: %d",
                mime, sampleRate, channels));

            // 如果是 WAV/PCM，直接提取
            if ("audio/raw".equals(mime) || inputPath.toLowerCase().endsWith(".wav")) {
                return decodeWavWithMediaCodec(extractor, format, sampleRate, channels, callback, audioInfo);
            }

            // 其他格式: 用 MediaCodec 解码到 PCM
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(format, null, null, 0);
            decoder.start();

            File tempFile = File.createTempFile("pigpress_pcm_", ".pcm");
            pcmFile = tempFile;
            fos = new FileOutputStream(pcmFile);

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            long totalDuration = 0;
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                totalDuration = format.getLong(MediaFormat.KEY_DURATION);
            }

            boolean sawInputEOS = false;
            boolean sawOutputEOS = false;
            int idleCount = 0;

            while (!sawOutputEOS) {
                if (++idleCount > 50000) {
                    callback.onLog("⚠ 音频解码超时退出");
                    break;
                }

                // 用户取消 — 中止解码
                if (callback.isCancelled()) {
                    callback.onLog("⏹ 音频解码已取消");
                    if (pcmFile != null) pcmFile.delete();
                    return null;
                }

                // 喂数据给解码器
                if (!sawInputEOS) {
                    int inputIndex = decoder.dequeueInputBuffer(10000);
                    if (inputIndex >= 0) {
                        ByteBuffer inputBuffer = decoder.getInputBuffer(inputIndex);
                        if (inputBuffer != null) {
                            inputBuffer.clear();
                            int sampleSize = extractor.readSampleData(inputBuffer, 0);
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                sawInputEOS = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                decoder.queueInputBuffer(inputIndex, 0, sampleSize, pts, 0);
                                extractor.advance();
                            }
                        }
                        idleCount = 0;
                    }
                }

                // 读解码后的 PCM
                int outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 10000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // 解码器输出格式可能和输入不同 — 更新实际采样率/声道
                    MediaFormat outFmt = decoder.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        audioInfo[0] = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        audioInfo[1] = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    idleCount = 0;
                } else if (outputIndex >= 0) {
                    idleCount = 0;
                    ByteBuffer outputBuffer = decoder.getOutputBuffer(outputIndex);
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        outputBuffer.position(bufferInfo.offset);
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size);
                        byte[] data = new byte[bufferInfo.size];
                        outputBuffer.get(data);
                        fos.write(data);
                    }

                    if (totalDuration > 0) {
                        double progress = (double) bufferInfo.presentationTimeUs / totalDuration * 100;
                        callback.onProgress((long)progress, 100,
                            String.format("解码中 %.0f%%", Math.min(progress, 100)));
                    }

                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEOS = true;
                    }
                    decoder.releaseOutputBuffer(outputIndex, false);
                }
            }

            fos.close();
            fos = null;
            decoder.stop();
            decoder.release();
            decoder = null;

            callback.onLog("  解码完成: " + pcmFile.length() + " bytes PCM");
            return pcmFile.getAbsolutePath();

        } catch (Throwable e) {
            callback.onLog("❌ 解码失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (pcmFile != null) pcmFile.delete();
            return null;
        } finally {
            if (fos != null) { try { fos.close(); } catch (Exception ignored) {} }
            if (decoder != null) {
                try { decoder.release(); } catch (Exception ignored) {}
            }
            try { extractor.release(); } catch (Exception ignored) {}
        }
    }

    /**
     * 用 MediaCodec 解码 WAV — 比手动跳44字节更可靠
     * 接受 audioInfo 数组用于更新实际采样率/声道
     */
    private static String decodeWavWithMediaCodec(MediaExtractor extractor,
            MediaFormat format, int sampleRate, int channels,
            ProgressCallback callback, int[] audioInfo) {
        MediaCodec decoder = null;
        FileOutputStream fos = null;
        File pcmFile = null;
        try {
            String mime = format.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(format, null, null, 0);
            decoder.start();

            pcmFile = File.createTempFile("pigpress_pcm_", ".pcm");
            fos = new FileOutputStream(pcmFile);

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            boolean sawInputEOS = false;
            boolean sawOutputEOS = false;
            int idleCount = 0;

            while (!sawOutputEOS) {
                if (++idleCount > 50000) {
                    callback.onLog("⚠ WAV 解码超时退出");
                    break;
                }

                if (!sawInputEOS) {
                    int inputIndex = decoder.dequeueInputBuffer(10000);
                    if (inputIndex >= 0) {
                        ByteBuffer inputBuffer = decoder.getInputBuffer(inputIndex);
                        if (inputBuffer != null) {
                            inputBuffer.clear();
                            int sampleSize = extractor.readSampleData(inputBuffer, 0);
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                sawInputEOS = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                decoder.queueInputBuffer(inputIndex, 0, sampleSize, pts, 0);
                                extractor.advance();
                            }
                        }
                        idleCount = 0;
                    }
                }

                int outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 10000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // WAV 解码器也可能输出不同格式 — 更新实际采样率/声道
                    MediaFormat outFmt = decoder.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        audioInfo[0] = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        audioInfo[1] = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    idleCount = 0;
                } else if (outputIndex >= 0) {
                    idleCount = 0;
                    ByteBuffer outputBuffer = decoder.getOutputBuffer(outputIndex);
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        outputBuffer.position(bufferInfo.offset);
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size);
                        byte[] data = new byte[bufferInfo.size];
                        outputBuffer.get(data);
                        fos.write(data);
                    }
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEOS = true;
                    }
                    decoder.releaseOutputBuffer(outputIndex, false);
                }
            }

            fos.close();
            fos = null;
            decoder.stop();
            decoder.release();
            decoder = null;

            callback.onLog("  WAV→PCM: " + pcmFile.length() + " bytes");
            return pcmFile.getAbsolutePath();
        } catch (Throwable e) {
            callback.onLog("❌ WAV 解码失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (pcmFile != null) pcmFile.delete();
            return null;
        } finally {
            if (fos != null) { try { fos.close(); } catch (Exception ignored) {} }
            if (decoder != null) {
                try { decoder.release(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 线性插值重采样 + 降混 PCM (16-bit signed, little-endian, interleaved)
     * dev231: 改为流式——边读边写不进内存（旧版全量读 byte[]，256MB 封顶，
     * 192kHz FLAC 解码出 448MB PCM 直接被"文件过大跳过重采样"劝退）
     * 同时处理采样率转换和声道数转换
     */
    private static String resamplePcm(String pcmPath, int fromRate, int toRate,
                                       int fromChannels, int toChannels,
                                       ProgressCallback callback) {
        File outFile = null;
        try {
            File inFile = new File(pcmPath);
            int inFrameSize = fromChannels * 2;
            int outFrameSize = toChannels * 2;
            long fileLen = inFile.length();
            long inFrames = fileLen / inFrameSize;
            long outFrames = (fromRate == toRate) ? inFrames :
                (long) ((double) inFrames * toRate / fromRate);
            double step = (double) fromRate / toRate;

            outFile = File.createTempFile("pigpress_rs_", ".pcm");
            long writtenFrames = 0;

            try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(inFile), 1 << 16);
                 BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(outFile), 1 << 16)) {

                byte[] cur = new byte[inFrameSize];
                byte[] next = new byte[inFrameSize];
                long pos = -1;          // cur 目前持有的输入帧号
                boolean hasNext = false; // next 是否持有 pos+1 帧

                for (long outIdx = 0; outIdx < outFrames; outIdx++) {
                    // 用户取消 — 中止并删半成品
                    if (callback.isCancelled()) {
                        callback.onLog("⏹ 重采样已取消");
                        outFile.delete();
                        return null;
                    }

                    long inIdx = (fromRate == toRate) ? outIdx : (long) ((double) outIdx * step);
                    if (inIdx > inFrames - 1) inIdx = inFrames - 1;

                    // 推进流，使 cur = 帧 inIdx（中间帧直接丢弃）
                    while (pos < inIdx) {
                        if (hasNext) {
                            byte[] t = cur; cur = next; next = t;
                            hasNext = false; pos++;
                        } else {
                            if (!readFrame(bis, cur, inFrameSize)) { pos = inFrames; break; }
                            pos++;
                        }
                    }
                    if (pos != inIdx) break;  // 流提前结束

                    // 保证 next = 帧 inIdx+1（用于插值）
                    long inIdx2 = inIdx + 1;
                    boolean haveNext2 = false;
                    if (inIdx2 < inFrames) {
                        if (!hasNext) {
                            hasNext = readFrame(bis, next, inFrameSize);
                        }
                        haveNext2 = hasNext;  // next 恒为 pos+1 = inIdx+1
                    }
                    double frac = (fromRate == toRate) ? 0 : (outIdx * step) - inIdx;

                    for (int ch = 0; ch < toChannels; ch++) {
                        // 降混: 如果 fromChannels > toChannels, 把多声道平均到 toChannels
                        // 简单策略: stereo→stereo 直接拷贝, 6ch→2ch 取 L/R
                        short s1, s2;

                        if (fromChannels == toChannels) {
                            s1 = readShort(cur, ch * 2);
                            s2 = haveNext2 ? readShort(next, ch * 2) : s1;
                        } else if (fromChannels >= 2 && toChannels == 2) {
                            // 取前两个声道 (L, R)
                            s1 = ch == 0 ? readShort(cur, 0) : readShort(cur, 2);
                            s2 = haveNext2 ? (ch == 0 ? readShort(next, 0) : readShort(next, 2)) : s1;
                        } else {
                            // 单声道→立体声 或 其他情况: 取第一声道
                            s1 = readShort(cur, 0);
                            s2 = haveNext2 ? readShort(next, 0) : s1;
                        }

                        short out = (short) (s1 + (s2 - s1) * frac);
                        bos.write(out & 0xFF);
                        bos.write((out >> 8) & 0xFF);
                    }
                    writtenFrames++;

                    // 进度报告 (每 10%)
                    if (outFrames > 100 && outIdx % (outFrames / 10) == 0) {
                        int pct = (int) (outIdx * 100 / outFrames);
                        callback.onProgress(outIdx, outFrames, "重采样 " + pct + "%");
                    }
                }
            }

            if (writtenFrames == 0) {
                callback.onLog("  ⚠ 重采样产出 0 帧（PCM 空或流异常）");
                outFile.delete();
                return null;
            }

            callback.onLog("  重采样完成: " + fromRate + "→" + toRate + " Hz, " +
                fromChannels + "→" + toChannels + " ch, " +
                inFrames + "→" + writtenFrames + " 帧 (流式)");
            return outFile.getAbsolutePath();

        } catch (Throwable e) {
            callback.onLog("  ⚠ 重采样失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (outFile != null) outFile.delete();
            return null;
        }
    }

    /** 读满一个 PCM 帧，EOF 返回 false */
    private static boolean readFrame(InputStream is, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int r = is.read(buf, off, len - off);
            if (r < 0) return off > 0 ? false : false;  // 半帧也视为 EOF
            off += r;
        }
        return true;
    }

    private static short readShort(byte[] buf, int pos) {
        if (pos + 1 >= buf.length) return 0;
        return (short) ((buf[pos] & 0xFF) | (buf[pos + 1] << 8));
    }
}
