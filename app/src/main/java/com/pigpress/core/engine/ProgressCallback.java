package com.pigpress.core.engine;

/**
 * 进度回调接口
 */
public interface ProgressCallback {
    /**
     * 进度更新
     * @param current 已处理字节数（或文件数）
     * @param total   总字节数（或文件数），-1 表示未知
     * @param message 人类可读的进度描述
     */
    void onProgress(long current, long total, String message);

    /**
     * 日志消息
     */
    default void onLog(String msg) {}

    /**
     * 压缩/解压完成
     */
    void onComplete(String outputPath, boolean success, String error);

    /**
     * 用户是否请求取消当前任务
     * Handler 应在 I/O 主循环中轮询此标志，及时中止并删除半成品输出
     */
    default boolean isCancelled() { return false; }
}
