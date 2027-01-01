package com.pigpress.core;

import android.content.Context;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;

/** 全局崩溃记录器：把未捕获异常堆栈写到应用外部可读目录，供用户回传排查 */
public final class CrashHandler implements Thread.UncaughtExceptionHandler {

    private final Context app;
    private final Thread.UncaughtExceptionHandler prev;

    private CrashHandler(Context app, Thread.UncaughtExceptionHandler prev) {
        this.app = app;
        this.prev = prev;
    }

    public static void install(Context context) {
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        if (prev instanceof CrashHandler) return; // 已装过
        Thread.setDefaultUncaughtExceptionHandler(new CrashHandler(context.getApplicationContext(), prev));
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        try {
            StringWriter sw = new StringWriter();
            e.printStackTrace(new PrintWriter(sw));
            // v1.43.0：进程还活着，先冲刷日志 + 写死亡标记
            LogSession.write("💀 CRASH thread=" + t.getName() + ": " + e);
            LogSession.flushSync();
            File dir = new File(android.os.Environment.getExternalStorageDirectory(), "PigPress-logs");
            if (!dir.exists()) dir.mkdirs(); // 已有 MANAGE_EXTERNAL_STORAGE，可直接写 /sdcard
            File out = new File(dir, "crash-latest.txt");
            PrintWriter pw = new PrintWriter(out);
            pw.println("PigPress " + BuildConfig.VERSION_NAME + " (build " + BuildConfig.VERSION_CODE + ")");
            pw.println("thread: " + t.getName());
            pw.println(sw.toString());
            // v1.43.0：日志尾巴快照 —— 临终前最后 60 条现场
            pw.println();
            pw.println("──── 日志尾巴（最后 60 条）────");
            pw.println(LogSession.tail(60));
            pw.close();
        } catch (Throwable ignore) { }
        if (prev != null) prev.uncaughtException(t, e);
    }
}
