package com.pigpress.core.media;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.view.Surface;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.engine.ProgressCallback;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * 视频压缩 — 使用 Android MediaCodec 硬件编码 (Surface 模式)
 * 解码器 → Surface → 编码器，避免 YUV 格式不匹配导致的 native 崩溃
 * 编码器优先级: AV1 (Android 12+) → H.265/HEVC → H.264
 * 自动 fallback: 如果某编码器 Surface 模式输出 0 帧，自动换下一个
 */
public class VideoCompressor {

    // 编码器候选列表
    private static final String[][] ENCODER_CANDIDATES = {
        {MediaFormat.MIMETYPE_VIDEO_AV1, "AV1"},
        {MediaFormat.MIMETYPE_VIDEO_HEVC, "H.265"},
        {MediaFormat.MIMETYPE_VIDEO_AVC,  "H.264"},
    };

    public static void compressAv1(String inputPath, String outputPath,
                                     CompressConfig config, ProgressCallback callback) {

        // 硬保险：输出与源文件同路径时 MediaMuxer 会先把源文件截断 — 拒绝执行
        if (new File(inputPath).getAbsolutePath().equals(new File(outputPath).getAbsolutePath())) {
            callback.onComplete(outputPath, false,
                "输出路径与源文件相同，已拒绝执行（防止覆盖源文件）");
            return;
        }

        // 先检查输入文件基本信息
        MediaExtractor probeExtractor = new MediaExtractor();
        int videoTrack = -1;
        MediaFormat inputFormat = null;
        int width = 0, height = 0, frameRate = 30;
        long duration = 0;
        String inputMime = null;
        int rotation = 0;
        ByteBuffer csd0 = null, csd1 = null, csd2 = null;

        try {
            probeExtractor.setDataSource(inputPath);
            for (int i = 0; i < probeExtractor.getTrackCount(); i++) {
                MediaFormat fmt = probeExtractor.getTrackFormat(i);
                String m = fmt.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) {
                    videoTrack = i;
                    inputFormat = fmt;
                    break;
                }
            }
            if (videoTrack == -1) {
                probeExtractor.release();
                callback.onComplete(outputPath, false, "文件中没有视频轨道");
                return;
            }
            inputMime = inputFormat.getString(MediaFormat.KEY_MIME);
            width = inputFormat.getInteger(MediaFormat.KEY_WIDTH);
            height = inputFormat.getInteger(MediaFormat.KEY_HEIGHT);
            if (inputFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                try { frameRate = inputFormat.getInteger(MediaFormat.KEY_FRAME_RATE); } catch (Exception ignored) {}
                if (frameRate <= 0) frameRate = 30;
            }
            if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                try { duration = inputFormat.getLong(MediaFormat.KEY_DURATION); } catch (Exception ignored) {}
            }
            if (inputFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                try { rotation = inputFormat.getInteger(MediaFormat.KEY_ROTATION); } catch (Exception ignored) {}
            }
            callback.onLog(String.format("  输入: %s %dx%d", inputMime, width, height));
            if (rotation != 0) {
                callback.onLog("  视频旋转: " + rotation + "° (输出保持原始方向)");
            }
            // 提取 CSD 数据（在 release extractor 之前）
            // "csd-0"/"csd-1" 是 SPS/PPS 等编码器初始化数据，解码器必须要有
            if (inputFormat.containsKey("csd-0")) {
                csd0 = inputFormat.getByteBuffer("csd-0");
            }
            if (inputFormat.containsKey("csd-1")) {
                csd1 = inputFormat.getByteBuffer("csd-1");
            }
            if (inputFormat.containsKey("csd-2")) {
                csd2 = inputFormat.getByteBuffer("csd-2");
            }
        } catch (Throwable e) {
            try { probeExtractor.release(); } catch (Throwable ignored) {}
            callback.onComplete(outputPath, false, "读取视频信息失败: " + e.getMessage());
            return;
        }
        try { probeExtractor.release(); } catch (Throwable ignored) {}

        // 码率估算
        double crfFactor = Math.max(0.02, 0.15 - (config.getAv1Crf() / 60.0) * 0.13);
        int bitrate = (int) (width * height * frameRate * crfFactor);

        // 逐个尝试编码器，哪个能正常出帧就用哪个
        for (String[] candidate : ENCODER_CANDIDATES) {
            String encoderMime = candidate[0];
            String encoderName = candidate[1];

            // AV1 只在 Android 12+ 才有
            if (encoderMime.equals(MediaFormat.MIMETYPE_VIDEO_AV1) &&
                android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
                continue;
            }
            if (!isEncoderAvailable(encoderMime)) {
                continue;
            }

            boolean useGL = encoderMime.equals(MediaFormat.MIMETYPE_VIDEO_AV1);
            callback.onLog("▶ 尝试 " + encoderName + " 视频编码" +
                (useGL ? " (GL 中间层模式)" : " (Surface 直连模式)"));
            callback.onLog(String.format("  尺寸: %dx%d | 帧率: %d | CRF: %d",
                width, height, frameRate, config.getAv1Crf()));
            callback.onLog(String.format("  目标码率: %,d bps", bitrate));

            int result = tryCompressWithEncoder(inputPath, outputPath, config, callback,
                inputMime, width, height, frameRate, duration, rotation,
                encoderMime, encoderName, bitrate, csd0, csd1, csd2, useGL);

            if (result == 1) {
                // 成功
                return;
            } else if (result == 0) {
                // 该编码器输出 0 帧 — Surface 模式不兼容，换下一个
                callback.onLog("⚠ " + encoderName + " Surface 模式不兼容 (0 帧), 切换编码器重试...");
                continue;
            } else {
                // result == -1: 硬错误（编码器创建失败等），也换下一个
                callback.onLog("⚠ " + encoderName + " 编码器不可用, 尝试下一个...");
                continue;
            }
        }

        // 所有编码器都失败了
        callback.onComplete(outputPath, false,
            "所有编码器都失败了 (AV1/HEVC/H.264 均不兼容此视频的 Surface 模式)");
    }

    /**
     * 用指定编码器尝试压缩
     * @return 1=成功, 0=0帧(需fallback), -1=硬错误
     */
    private static int tryCompressWithEncoder(
            String inputPath, String outputPath, CompressConfig config,
            ProgressCallback callback,
            String inputMime, int width, int height, int frameRate,
            long duration, int rotation,
            String encoderMime, String encoderName, int bitrate,
            ByteBuffer csd0, ByteBuffer csd1, ByteBuffer csd2, boolean useGLBridge) {

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        Surface inputSurface = null;
        GLSurfaceBridge glBridge = null;
        Surface decoderOutputSurface = null;

        try {
            extractor.setDataSource(inputPath);
            int videoTrack = -1;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String m = fmt.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) {
                    videoTrack = i;
                    break;
                }
            }
            if (videoTrack == -1) return -1;
            extractor.selectTrack(videoTrack);

            // 创建编码格式
            MediaFormat outputFormat = MediaFormat.createVideoFormat(encoderMime, width, height);
            outputFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            outputFormat.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            outputFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            // 让编码器更宽容
            if (encoderMime.equals(MediaFormat.MIMETYPE_VIDEO_AV1)) {
                outputFormat.setInteger("level", 0);
                outputFormat.setInteger("tier", 0);
            }

            // 创建编码器并获取 input Surface
            try {
                encoder = MediaCodec.createEncoderByType(encoderMime);
                encoder.configure(outputFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                inputSurface = encoder.createInputSurface();
                encoder.start();
            } catch (Throwable e) {
                callback.onLog("  " + encoderName + " 编码器创建失败: " + e.getMessage());
                return -1;
            }

            // AV1 使用 GL 中间层: 解码器 → SurfaceTexture → GL → 编码器
            // 其他编码器直接 Surface 连接 (已被验证可用)
            if (useGLBridge) {
                try {
                    glBridge = new GLSurfaceBridge(inputSurface, width, height);
                    decoderOutputSurface = glBridge.getDecoderSurface();
                    callback.onLog("  GL 中间层就绪 (EGL + SurfaceTexture)");
                } catch (Throwable e) {
                    callback.onLog("  GL 中间层初始化失败: " + e.getMessage());
                    return -1;
                }
            } else {
                decoderOutputSurface = inputSurface;
            }

            // 创建解码器 — 输出到 decoderOutputSurface (GL bridge 或直接 encoder surface)
            // 去掉 KEY_ROTATION 等容器元数据，它们可能干扰某些设备的硬件解码器
            MediaFormat decoderFormat = MediaFormat.createVideoFormat(inputMime, width, height);
            if (csd0 != null) {
                decoderFormat.setByteBuffer("csd-0", csd0);
            }
            if (csd1 != null) {
                decoderFormat.setByteBuffer("csd-1", csd1);
            }
            if (csd2 != null) {
                decoderFormat.setByteBuffer("csd-2", csd2);
            }
            try {
                decoder = MediaCodec.createDecoderByType(inputMime);
                decoder.configure(decoderFormat, decoderOutputSurface, null, 0);
                decoder.start();
                callback.onLog("  解码器就绪: " + inputMime);
            } catch (Throwable e) {
                callback.onLog("  解码器创建失败: " + e.getMessage());
                return -1;
            }

            muxer = new MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            MediaCodec.BufferInfo decoderInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encoderInfo = new MediaCodec.BufferInfo();
            long processedFrames = 0;
            boolean sawInputEOS = false;
            boolean sawDecoderOutputEOS = false;
            boolean sawEncoderOutputEOS = false;
            boolean muxerStarted = false;
            int videoTrackIndex = -1;
            int idleCount = 0;
            int decoderFrameCount = 0;
            int encoderOutputCount = 0;
            boolean signaledEncoderEOS = false;
            int inputFrameCount = 0;

            while (!sawEncoderOutputEOS) {
                if (++idleCount > 50000) {
                    callback.onLog("⚠ 超时退出 (decoder=" + decoderFrameCount +
                        "帧, encoder=" + encoderOutputCount + "帧输出)");
                    break;
                }

                // 用户取消 — 中止视频压缩
                if (callback.isCancelled()) {
                    callback.onLog("⏹ 视频压缩已取消 (" + decoderFrameCount + " 帧)");
                    break;
                }

                // 1. 喂数据给解码器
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
                                callback.onLog("  输入结束: 共喂 " + inputFrameCount + " 帧");
                            } else {
                                long pts = extractor.getSampleTime();
                                decoder.queueInputBuffer(inputIndex, 0, sampleSize, pts, 0);
                                extractor.advance();
                                inputFrameCount++;
                            }
                        }
                        idleCount = 0;
                    }
                }

                // 2. 从解码器读输出
                int decoderIndex = decoder.dequeueOutputBuffer(decoderInfo, 10000);
                if (decoderIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat decFmt = decoder.getOutputFormat();
                    callback.onLog("  解码器输出格式: " + decFmt);
                    idleCount = 0;
                } else if (decoderIndex >= 0) {
                    boolean isDecoderEOS =
                        (decoderInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;

                    if (!isDecoderEOS) {
                        decoder.releaseOutputBuffer(decoderIndex, true);
                        decoderFrameCount++;
                        // GL 中间层: 从 SurfaceTexture 拉取帧, 渲染到编码器 Surface
                        if (glBridge != null) {
                            if (!glBridge.awaitAndRender(decoderInfo.presentationTimeUs)) {
                                callback.onLog("  ⚠ GL 渲染超时 (pts=" +
                                    decoderInfo.presentationTimeUs + "μs)");
                            }
                        }
                        if (decoderFrameCount % 500 == 0) {
                            callback.onLog("  已解码 " + decoderFrameCount + " 帧...");
                        }
                    } else {
                        decoder.releaseOutputBuffer(decoderIndex, false);
                        sawDecoderOutputEOS = true;
                        if (!signaledEncoderEOS) {
                            encoder.signalEndOfInputStream();
                            signaledEncoderEOS = true;
                            callback.onLog("  解码完成: " + decoderFrameCount +
                                " 帧, 通知编码器 flush");
                        }
                    }
                    idleCount = 0;

                    if (duration > 0 && !isDecoderEOS) {
                        double progress = (double) decoderInfo.presentationTimeUs / duration * 80;
                        callback.onProgress((long)progress, 100,
                            String.format("解码中 %.0f%%", Math.min(progress, 80)));
                    }
                }

                // 3. 从编码器读输出
                int encoderIndex = encoder.dequeueOutputBuffer(encoderInfo, 10000);
                if (encoderIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        MediaFormat encoderOutputFormat = encoder.getOutputFormat();
                        videoTrackIndex = muxer.addTrack(encoderOutputFormat);
                        muxer.start();
                        muxerStarted = true;
                        callback.onLog("  muxer 启动: " + encoderOutputFormat);
                    }
                    idleCount = 0;
                } else if (encoderIndex >= 0) {
                    idleCount = 0;
                    encoderOutputCount++;
                    ByteBuffer encodedBuffer = encoder.getOutputBuffer(encoderIndex);
                    boolean isCodecConfig =
                        (encoderInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean isEOS =
                        (encoderInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;

                    if (isCodecConfig) {
                        if (!muxerStarted) {
                            MediaFormat encoderOutputFormat = encoder.getOutputFormat();
                            videoTrackIndex = muxer.addTrack(encoderOutputFormat);
                            muxer.start();
                            muxerStarted = true;
                            callback.onLog("  muxer 启动 (codec config): " + encoderOutputFormat);
                        }
                    } else if (encodedBuffer != null && encoderInfo.size > 0 && muxerStarted) {
                        encodedBuffer.position(encoderInfo.offset);
                        encodedBuffer.limit(encoderInfo.offset + encoderInfo.size);
                        try {
                            muxer.writeSampleData(videoTrackIndex, encodedBuffer, encoderInfo);
                            processedFrames++;
                        } catch (Throwable e) {
                            callback.onLog("  ⚠ muxer 写入失败: " + e.getMessage());
                        }
                    }

                    if (duration > 0 && !isCodecConfig) {
                        double progress = 80.0 + (double) encoderInfo.presentationTimeUs / duration * 20;
                        callback.onProgress((long)progress, 100,
                            String.format("%s 编码中 %.0f%%", encoderName, Math.min(progress, 100)));
                    }

                    if (isEOS) {
                        sawEncoderOutputEOS = true;
                    }
                    encoder.releaseOutputBuffer(encoderIndex, false);
                }
            }

            callback.onLog(String.format("  统计: 解码 %d 帧, 编码输出 %d 帧, 写入 muxer %d 帧",
                decoderFrameCount, encoderOutputCount, processedFrames));

            // 清理 (GL bridge 先释放, 再释放 encoder/decoder/surfaces)
            if (glBridge != null) { try { glBridge.release(); } catch (Throwable ignored) {} glBridge = null; }
            if (muxerStarted) {
                try { muxer.stop(); } catch (Throwable ignored) {}
            }
            muxer.release(); muxer = null;
            try { encoder.stop(); } catch (Throwable ignored) {}
            encoder.release(); encoder = null;
            try { decoder.stop(); } catch (Throwable ignored) {}
            decoder.release(); decoder = null;
            if (inputSurface != null) { inputSurface.release(); inputSurface = null; }

            // 用户取消 — 删除半成品, 不再 fallback
            if (callback.isCancelled()) {
                new File(outputPath).delete();
                callback.onComplete(outputPath, false, "已取消");
                return 1;
            }

            // 关键判断：解码 0 帧 = Surface 模式不兼容，需要 fallback
            if (decoderFrameCount == 0) {
                callback.onLog("⚠ 解码器输出 0 帧 — " + encoderName + " Surface 不兼容");
                return 0; // 返回 0 表示需要 fallback
            }

            // 编码 0 帧也是失败
            if (processedFrames == 0) {
                callback.onLog("⚠ 编码器写入 0 帧到 muxer");
                return 0;
            }

            callback.onLog("✅ " + encoderName + " 编码完成: " + processedFrames + " 帧");
            callback.onComplete(outputPath, true, null);
            return 1;

        } catch (Throwable e) {
            callback.onLog("❌ " + encoderName + " 失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            // 清理资源
            if (glBridge != null) { try { glBridge.release(); } catch (Throwable ignored) {} }
            if (inputSurface != null) { try { inputSurface.release(); } catch (Throwable ignored) {} }
            if (muxer != null) { try { muxer.release(); } catch (Throwable ignored) {} }
            if (encoder != null) { try { encoder.release(); } catch (Throwable ignored) {} }
            if (decoder != null) { try { decoder.release(); } catch (Throwable ignored) {}
                try { extractor.release(); } catch (Throwable ignored) {} }
            return -1;
        }
    }

    /**
     * 检查设备是否支持某种编码器
     */
    private static boolean isEncoderAvailable(String mimeType) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) {
                    for (String type : info.getSupportedTypes()) {
                        if (type.equalsIgnoreCase(mimeType)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable e) {
            return false;
        }
        return false;
    }
}
