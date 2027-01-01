package com.pigpress.core.media;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ProgressCallback;

/**
 * 媒体压缩器 — Opus / AV1 / AVIF
 * 使用 Android 内置 MediaCodec API，不需要外部库
 */
public class MediaCompressor {

    /**
     * 执行媒体压缩
     */
    public static void compress(String inputPath, String outputPath,
                                 CompressConfig config, ProgressCallback callback) {
        CompressFormat format = config.getFormat();

        switch (format) {
            case OPUS:
                AudioCompressor.compressOpus(inputPath, outputPath, config, callback);
                break;
            case AV1:
                VideoCompressor.compressAv1(inputPath, outputPath, config, callback);
                break;
            case AVIF:
                ImageCompressor.compressAvif(inputPath, outputPath, config, callback);
                break;
            default:
                callback.onComplete(outputPath, false, "不支持的媒体格式: " + format.getDisplayName());
        }
    }

    public static String getFfmpegVersion() {
        return "Android MediaCodec (内置)";
    }
}
