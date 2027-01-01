package com.pigpress.core.engine;

import java.io.IOException;

/**
 * 用户主动取消压缩/解压任务时抛出
 * Handler 在 I/O 主循环中检测 ProgressCallback.isCancelled() 后抛出，
 * 由各 Handler 现有的 catch(Exception) 统一转为 onComplete(false, "已取消")
 */
public class CompressCancelledException extends IOException {
    public CompressCancelledException() {
        super("已取消");
    }
}
