package com.pigpress.core.algo;

/**
 * 外部算法包（.pigpack）的 Java 实现约定。
 * <p>
 * jar 型算法包：包内 jar 必须是 <b>dex jar</b>（含 classes.dex；桌面 javac 产物需先 d8 转换），
 * 且入口类实现本接口。PigPress 用 DexClassLoader 加载后按接口调用。
 * <p>
 * 接口版本：1（PigpackManager.INTERFACE_VERSION，不匹配拒绝加载）
 */
public interface PigAlgorithm {

    /** 算法显示名，如 "LZFSE" */
    String algorithmName();

    /**
     * 压缩：inputPath 单文件 → outputPath 输出文件。
     * @return 0=成功，负数=错误码
     */
    int compress(String inputPath, String outputPath, int level);

    /** 解压：inputPath → outputPath（单文件还原） */
    int extract(String inputPath, String outputPath);

    /** 进度回调（0-100，-1=不确定）；可为 null */
    default void setProgressListener(ProgressListener listener) {}

    /** 取消标志查询；返回 true 时应尽快中止并返回非 0 */
    default boolean isCancelled() { return false; }

    interface ProgressListener {
        void onProgress(long current, long total, String message);
    }
}
