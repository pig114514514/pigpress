package com.pigpress.core;

import android.app.Application;

/**
 * 进程起点 v1.43.0 —— 比 MainActivity 更早：
 * 进程一拉起就开始写全程日志、装崩溃钩子（猪老板钦定"从启动写到崩溃"）
 */
public class PigApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        LogSession.start(this);      // 先开日志（崩溃时才有得 flush）
        CrashHandler.install(this);  // 再装崩溃钩子
        LogSession.write("[启动] PigApp.onCreate 完成，全程日志已就位");
    }
}
