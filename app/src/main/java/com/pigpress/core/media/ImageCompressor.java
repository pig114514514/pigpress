package com.pigpress.core.media;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.engine.ProgressCallback;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * AVIF 图片压缩 — 使用 native libavif (通过 JNI)
 * 输入: JPG/PNG → 输出: .avif
 */
public class ImageCompressor {

    public static void compressAvif(String inputPath, String outputPath,
                                     CompressConfig config, ProgressCallback callback) {
        if (!NativeLib.isLoaded()) {
            callback.onComplete(outputPath, false,
                "Native 库未加载: " + NativeLib.getLoadError()
                + "\n────加载诊断────\n" + NativeLib.getLoadDiag());
            return;
        }
        try {
            // 解码原图
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bitmap = BitmapFactory.decodeFile(inputPath, opts);

            if (bitmap == null) {
                callback.onComplete(outputPath, false, "无法解码图片: " + inputPath);
                return;
            }

            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            callback.onLog("▶ AVIF 编码 (native libavif)");
            callback.onLog("  尺寸: " + width + "x" + height);
            callback.onLog("  质量: " + config.getAvifQuality() + " 速度: " + config.getAvifSpeed());

            // Bitmap → RGBA byte[]
            ByteBuffer buffer = ByteBuffer.allocate(width * height * 4);
            bitmap.copyPixelsToBuffer(buffer);
            byte[] rgba = buffer.array();

            // 调用 native AVIF 编码
            int result = NativeLib.avifEncode(rgba, width, height,
                config.getAvifQuality(), config.getAvifSpeed(), outputPath);

            bitmap.recycle();

            if (result == 0) {
                long outSize = new File(outputPath).length();
                long inSize = new File(inputPath).length();
                callback.onLog(String.format("✅ AVIF 编码完成: %,d → %,d bytes (%.1f%%)",
                    inSize, outSize, inSize > 0 ? 100.0 * outSize / inSize : 0));
                callback.onComplete(outputPath, true, null);
            } else {
                String err = switch (result) {
                    case -1 -> "无法创建 avifImage";
                    case -2 -> "RGB→YUV 转换失败";
                    case -3 -> "无法创建编码器";
                    case -4 -> "AVIF 编码失败";
                    case -5 -> "无法打开输出文件";
                    case -6 -> "写入文件失败";
                    default -> "未知错误: " + result;
                };
                callback.onComplete(outputPath, false, err);
            }
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, "AVIF 编码异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
}
