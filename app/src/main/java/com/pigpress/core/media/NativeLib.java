package com.pigpress.core.media;
import android.util.Log;

import com.pigpress.core.engine.BlobManager;

/**
 * Native 库接口 — 调用 .so 中的 C 函数
 * 对应 pigpress_jni.c 中的 JNI 函数
 * <p>
 * 模块化架构：.so 不再打进 APK 的 lib/，而是以 xz blob 存于 assets/blobs/，
 * 由 BlobManager 解压到 nativeLibraryDir 后 System.load(绝对路径) 加载。
 * System.load 与 loadLibrary 走同一个 classloader namespace，
 * libpigpress_jni.so 的 DT_NEEDED 依赖（aom/opus/avif…）可正常从同目录解析。
 */
public class NativeLib {

    private static boolean loaded = false;
    private static boolean zpaqLoaded = false;
    private static boolean cmixLoaded = false;
    private static String loadError = "";
    private static boolean loadAttempted = false;

    /**
     * 加载全部 JNI 库（幂等）。
     * 常规路径：BlobManager 预热线程解压完所有 blob 后调用；
     * 兜底路径：用户抢先使用压缩功能时由 isXxxLoaded() 同步触发。
     */
    /** v1.47.16: 加载诊断 — 每步结果留痕，UI 报错时整块吐出 */
    private static final StringBuilder loadDiag = new StringBuilder();
    public static String getLoadDiag() { return loadDiag.toString(); }

    public static synchronized void load() {
        if (loadAttempted) return;
        loadAttempted = true;
        loadDiag.setLength(0);
        try { loadDiag.append("🧬 运行版本: ").append(com.pigpress.core.BuildConfig.VERSION_NAME).append('\n'); }
        catch (Throwable ignored) { loadDiag.append("🧬 BuildConfig 不可用\n"); }

        BlobManager.ensureAll();

        // v1.47.15: 显式按依赖序预加载媒体链（RTLD_GLOBAL）。
        // 根因：新版 jni.so 的 DT_NEEDED 只剩 libopus，avif/aom 系符号指望全局命名空间，
        // 而从没人 System.load 过 libavif —— dlopen(jni) 报 cannot locate symbol avifImageCreate。
        // 兜底目录（nativeLibraryDir 只读 ROM）下依赖不再隐式可寻，必须自己按序加载：
        // opus → aom → dav1d → SvtAv1Enc → rav1e → avif → jni
        // 单个媒体依赖失败不拦 jni（它可能不需要），最终以 jni 的加载结果为准。
        for (String dep : new String[]{
                "libopus.so", "libaom.so", "libdav1d.so",
                "libSvtAv1Enc.so", "librav1e.so", "libavif.so"}) {
            try {
                String p2 = BlobManager.ensure(dep).getAbsolutePath();
                System.load(p2);
                loadDiag.append("✅ ").append(dep).append(" @ ").append(p2).append('\n');
            } catch (Throwable e) {
                loadDiag.append("❌ ").append(dep).append(" ← ")
                    .append(e.getClass().getSimpleName()).append(": ").append(e.getMessage()).append('\n');
                Log.w("NativeLib", "媒体依赖预加载失败(不致命): " + dep + ": " + e.getMessage());
            }
        }

        try {
            String jp = BlobManager.ensure("libpigpress_jni.so").getAbsolutePath();
            loadDiag.append("▶ 加载 ").append(jp).append('\n');
            System.load(jp);
            loaded = true;
            loadDiag.append("✅ jni 加载成功\n");
        } catch (Throwable e) {
            loadError = e.getMessage();
            loadDiag.append("❌ jni ← ").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage()).append('\n');
        }
        // 加载 ZPAQ 库 (独立 .so)
        try {
            System.load(BlobManager.ensure("libpigpress_zpaq.so").getAbsolutePath());
            zpaqLoaded = true;
            loadDiag.append("✅ zpaq\n");
        } catch (Throwable e) {
            loadDiag.append("⚠ zpaq ← ").append(e.getMessage()).append('\n');
        }
        // 加载 cmix 库 (独立 .so)
        try {
            System.load(BlobManager.ensure("libpigpress_cmix.so").getAbsolutePath());
            cmixLoaded = true;
        } catch (Throwable ignored) {
        }
    }

    private static void lazyLoad() {
        if (!loadAttempted) load();
    }

    /** 库是否加载成功 */
    public static boolean isLoaded() { lazyLoad(); return loaded; }
    public static boolean isZpaqLoaded() { lazyLoad(); return zpaqLoaded; }
    public static boolean isCmixLoaded() { lazyLoad(); return cmixLoaded; }

    /**
     * 请求取消所有 native 任务 (opus 编码 / ZPAQ)
     * 设置各 .so 的取消标志，编码循环检测到后尽快中止
     * cmix 不支持中途取消 (纯阻塞计算，无检查点)
     */
    public static void cancelAll() {
        try { pigpressCancel(); } catch (Throwable ignored) {}
        try { zpaqCancel(); } catch (Throwable ignored) {}
    }

    /** 设置 pigpress_jni 取消标志 (opus 等) */
    private static native void pigpressCancel();

    /** 设置 ZPAQ 取消标志 */
    private static native void zpaqCancel();

    /** 获取加载失败原因 */
    public static String getLoadError() { return loadError; }

    /**
     * Opus 编码
     * @param inputPath  输入 PCM 文件路径 (16-bit signed LE)
     * @param outputPath 输出 .opus 文件路径
     * @param sampleRate 采样率 (48000, 24000, ...)
     * @param channels   声道数 (1=mono, 2=stereo)
     * @param bitrate    码率 (bps, 如 64000)
     * @param application 应用类型 (OPUS_APPLICATION_AUDIO=2049, VOIP=2048, LOWDELAY=2051)
     * @return 0=成功, 负数=错误
     */
    public static native int opusEncode(String inputPath, String outputPath,
                                         int sampleRate, int channels,
                                         int bitrate, int application);

    /**
     * AVIF 编码
     * @param rgbaData  RGBA 像素数据 (byte[])
     * @param width     图像宽度
     * @param height    图像高度
     * @param quality   质量 1-100
     * @param speed     编码速度 0-10 (0=最高质量, 10=最快)
     * @param outputPath 输出 .avif 文件路径
     * @return 0=成功, 负数=错误
     */
    public static native int avifEncode(byte[] rgbaData, int width, int height,
                                         int quality, int speed, String outputPath);

    /**
     * v1.47.43: AVIF 软解（libavif+dav1d）— 系统 BitmapFactory 解不开的 AVIF 兜底。
     * 输入图像文件内容，输出 [w, h, ARGB...]；失败 null。须先 load()。
     */
    public static native int[] avifDecode(byte[] data);

    /** 系统/软解二段式：先平台 BitmapFactory，失败走 avifDecode。null=真解不了 */
    public static android.graphics.Bitmap avifBitmap(byte[] data) {
        if (data == null || data.length == 0) return null;
        android.graphics.Bitmap bmp =
                android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length);
        if (bmp != null) return bmp;
        load();
        if (!loaded) return null;
        try {
            int[] r = avifDecode(data);
            if (r == null || r.length < 2) return null;
            int w = r[0], h = r[1];
            if (w <= 0 || h <= 0 || r.length < 2 + w * h) return null;
            int[] px = new int[w * h];
            System.arraycopy(r, 2, px, 0, w * h);
            return android.graphics.Bitmap.createBitmap(px, w, h,
                    android.graphics.Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 获取 native 库版本信息
     */
    public static native String getVersions();

    // ===== 外部算法包 (.pigpack) native 载荷桥 =====
    /** dlopen+dlsym 四符号校验；返回槽位 id（>=0）或错误码（<0: -10 满载 -11 dlopen 失败 -12 符号缺失） */
    public static native int algoLoad(String soPath);
    public static native String algoName(int slot);
    public static native String algoVersion(int slot);
    /** 压缩单文件；-99 = native 崩溃已恢复 */
    public static native int algoCompress(int slot, String inputPath, String outputPath, int level);
    public static native int algoDecompress(int slot, String inputPath, String outputPath);
    public static native int algoUnload(int slot);

    // ===== CPU 核心控制 =====

    public static native int getCpuCoreCount();
    public static native boolean setCpuAffinity(int coreMask);
    public static native int getCurrentCpu();

    // Opus 常量
    public static final int OPUS_APPLICATION_VOIP = 2048;
    public static final int OPUS_APPLICATION_AUDIO = 2049;
    public static final int OPUS_APPLICATION_LOWDELAY = 2051;

    // ===== ZPAQ =====

    /**
     * ZPAQ 压缩
     * @param inputPath  输入文件路径
     * @param outputPath 输出 .zpaq 文件路径
     * @param level      压缩级别 0-9 (0=存储, 1-5=ZPAQ级别, 6-9=最高5)
     * @param callback   ProgressCallback (可为 null)
     * @return 0=成功, 负数=错误
     */
    public static native int zpaqCompress(String inputPath, String outputPath,
                                          int level, Object callback);

    /**
     * ZPAQ 解压
     * @param inputPath  输入 .zpaq 文件路径
     * @param outputPath 输出文件路径
     * @param callback   ProgressCallback (可为 null)
     * @return 0=成功, 负数=错误
     */
    public static native int zpaqDecompress(String inputPath, String outputPath,
                                            Object callback);

    /** ZPAQ 库版本 */
    public static native String zpaqVersion();

    // ===== CMIX =====

    /**
     * cmix 压缩 (context mixing + LSTM)
     * @param inputPath     输入文件路径
     * @param outputPath    输出 .cmix 文件路径
     * @param dictionaryPath 字典文件路径 (可为 null = 不用字典)
     * @param usePreprocess  是否启用预处理
     * @param callback      ProgressCallback (可为 null)
     * @return 0=成功, 负数=错误
     */
    public static native int cmixCompress(String inputPath, String outputPath,
                                          String dictionaryPath, boolean usePreprocess,
                                          Object callback);

    /**
     * cmix 解压
     * @param inputPath     输入 .cmix 文件路径
     * @param outputPath    输出文件路径
     * @param dictionaryPath 字典文件路径 (可为 null)
     * @param callback      ProgressCallback (可为 null)
     * @return 0=成功, 负数=错误
     */
    public static native int cmixDecompress(String inputPath, String outputPath,
                                           String dictionaryPath,
                                           Object callback);

    /** cmix 库版本 */
    public static native String cmixVersion();
}
