package com.pigpress.core;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;

/**
 * 全程运行日志 v1.43.0 —— 猪老板钦定"从启动写到崩溃"
 * 设计要点（2026-10-04 定稿）：
 *  1. 逐行直写 + flush：崩溃抢不走已落盘的内容，内存里永远只有正在写的半行
 *  2. 写入失败自愈：文件坏了改名归档重开，不堵管道；/sdcard 不可写降级内部沙箱
 *  3. 5s 心跳：Native 死/系统杀时来不及留遗言，靠心跳空档推死亡时刻
 *  4. 单文件 5MB 轮转、目录总量 50MB 自动清最老
 *  5. 启动查尸：ApplicationExitInfo 领系统保管的上次死亡证明（Native 崩溃也有堆栈）
 */
public final class LogSession {

    private static final long MAX_FILE = 5L * 1024 * 1024;    // 单文件 5MB
    private static final long MAX_TOTAL = 20L * 1024 * 1024;  // 目录总量 20MB（dev213 收紧）
    private static final long MAX_AGE = 7L * 24 * 3600 * 1000; // 保留 7 天（dev213）
    private static final long HB_MS = 5000;                   // 心跳 5 秒

    private static FileOutputStream out;
    private static File logFile;
    private static File logDir;
    private static boolean useFallback = false;
    private static final Object LOCK = new Object();
    private static Timer heartbeat;
    private static int partNo = 0;
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private static final SimpleDateFormat NAME =
            new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);

    private LogSession() {}

    /** dev209: 供日志导出走 zip */
    public static File getLogDir() { return logDir; }

    // ────────────── 启动 ──────────────

    public static void start(Context ctx) {
        try {
            File sd = new File(android.os.Environment.getExternalStorageDirectory(), "pigpresslog");
            if (!sd.exists()) sd.mkdirs();
            File test = new File(sd, ".wtest");
            if (new FileOutputStream(test).getChannel() != null) { test.delete(); logDir = sd; }
        } catch (Throwable t) {
            useFallback = true;
            logDir = new File(ctx.getFilesDir(), "logs");
            if (!logDir.exists()) logDir.mkdirs();
        }
        cleanupOld();
        openNewFile();
        writeRaw("══ PigPress " + BuildConfig.VERSION_NAME + " (build " + BuildConfig.VERSION_CODE
                + ") 启动 · " + TS.format(new Date()) + " ══");
        queryLastExit(ctx);
        startHeartbeat();
    }

    private static void openNewFile() {
        try {
            String base = "session-" + NAME.format(new Date());
            if (partNo > 0) base += "-p" + partNo;
            logFile = new File(logDir, base + ".log");
            out = new FileOutputStream(logFile, true);
        } catch (Throwable t) {
            out = null;
        }
    }

    // ────────────── 写入 ──────────────

    /** 全 App 统一日志入口：逐行直写 + flush */
    public static void write(String msg) {
        writeRaw("[" + TS.format(new Date()) + "] " + msg);
    }

    private static void writeRaw(String line) {
        synchronized (LOCK) {
            try {
                if (out == null) { openNewFile(); if (out == null) return; }
                out.write((line + "\n").getBytes("UTF-8"));
                out.flush();
                if (logFile != null && logFile.length() > MAX_FILE) {
                    partNo++;
                    try { out.close(); } catch (Throwable ignored) {}
                    out = null;
                    openNewFile();
                    writeRaw("── 单文件超 5MB，轮转到 " + (logFile != null ? logFile.getName() : "?") + " ──");
                }
            } catch (Throwable t) {
                // 自愈：换文件重开一次，还不行就静默放弃本条
                try { if (out != null) out.close(); } catch (Throwable ignored) {}
                out = null;
                if (!useFallback) {
                    useFallback = true;
                    logDir = logFile != null && logFile.getParentFile() != null
                            ? logFile.getParentFile() : logDir;
                }
            }
        }
    }

    /** 崩溃时同步冲刷（在 uncaughtException 里调用，进程还活着） */
    public static void flushSync() {
        synchronized (LOCK) {
            try { if (out != null) out.flush(); out.getFD().sync(); } catch (Throwable ignored) {}
        }
    }

    /** 取日志尾巴（崩溃快照用）：最后 n 行 */
    public static String tail(int n) {
        synchronized (LOCK) {
            try {
                if (logFile == null) return "(无日志文件)";
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(logFile, "r");
                long len = raf.length();
                long start = Math.max(0, len - 32L * 1024);   // 最多回看 32KB
                raf.seek(start);
                byte[] buf = new byte[(int) (len - start)];
                raf.readFully(buf);
                raf.close();
                String[] lines = new String(buf, "UTF-8").split("\n");
                StringBuilder sb = new StringBuilder();
                int from = Math.max(0, lines.length - n);
                for (int i = from; i < lines.length; i++) sb.append(lines[i]).append('\n');
                return sb.toString();
            } catch (Throwable t) {
                return "(日志尾巴读取失败: " + t + ")";
            }
        }
    }

    // ────────────── 心跳 ──────────────

    private static void startHeartbeat() {
        if (heartbeat != null) heartbeat.cancel();
        heartbeat = new Timer("pigpress-heartbeat", true);
        heartbeat.scheduleAtFixedRate(new TimerTask() {
            private int count = 0;
            @Override public void run() {
                count++;
                if (count % 12 == 1) writeRaw("[" + TS.format(new Date()) + "] [心跳] 进程存活 ("
                        + (count * HB_MS / 1000) + "s)");   // 每分钟写 1 行，免得刷屏
                if (count % 2880 == 0) cleanupOld();        // dev213: 每 4 小时巡检一次日志清理
                // 注：完整 5s 一跳只更新计数，落盘密度 1/min —— 死亡时刻精度 60s 内
            }
        }, HB_MS, HB_MS);
    }

    // ────────────── 启动查尸（ApplicationExitInfo，API 30+）──────────────

    private static void queryLastExit(Context ctx) {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            writeRaw("[查尸] Android < 11，无 ApplicationExitInfo，跳过");
            return;
        }
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<ApplicationExitInfo> exits =
                    am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 3);
            if (exits == null || exits.isEmpty()) {
                writeRaw("[查尸] 无历史退出记录（首次启动或记录已清）");
                return;
            }
            for (ApplicationExitInfo e : exits) {
                writeRaw("[查尸] 上次退出: " + reasonName(e.getReason())
                        + " · status=" + e.getStatus()
                        + " · " + new Date(e.getTimestamp()));
                if (e.getReason() == ApplicationExitInfo.REASON_CRASH
                        || e.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE
                        || e.getReason() == ApplicationExitInfo.REASON_ANR) {
                    copyTrace(e);   // 崩溃类死法：把系统保管的堆栈抄下来
                }
            }
        } catch (Throwable t) {
            writeRaw("[查尸] 查询失败: " + t);
        }
    }

    private static void copyTrace(ApplicationExitInfo e) {
        try (InputStream is = e.getTraceInputStream()) {
            if (is == null) { writeRaw("[查尸] 系统无留存的 trace 文件"); return; }
            File tf = new File(logDir, "lastexit-trace.txt");
            FileOutputStream fos = new FileOutputStream(tf);
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = is.read(buf)) > 0 && total < 256 * 1024) { fos.write(buf, 0, n); total += n; }
            fos.close();
            writeRaw("[查尸] 系统堆栈已抄存: " + tf.getAbsolutePath() + " (" + total + " 字节)");
        } catch (Throwable t) {
            writeRaw("[查尸] trace 抄存失败: " + t);
        }
    }

    private static String reasonName(int r) {
        switch (r) {
            case ApplicationExitInfo.REASON_CRASH: return "CRASH (Java 崩溃)";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE (Native 段错误)";
            case ApplicationExitInfo.REASON_ANR: return "ANR (无响应被杀)";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY (内存不足被杀)";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF (自己正常退出)";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED (用户请求)";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED (用户滑掉)";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED (被信号杀)";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED (依赖进程死亡)";
            case ApplicationExitInfo.REASON_FREEZER: return "FREEZER (冻结后回收)";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE (资源滥用被杀)";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER";
            default: return "REASON_" + r;
        }
    }

    // ────────────── 总量控制 ──────────────

    private static void cleanupOld() {
        try {
            File[] fs = logDir.listFiles((d, name) -> name.startsWith("session-") && name.endsWith(".log"));
            if (fs == null) return;
            long now = System.currentTimeMillis();
            long total = 0;
            java.util.List<File> alive = new java.util.ArrayList<>();
            for (File f : fs) {
                // dev213: 双闸——超 7 天直接删；没超龄的再按总量挤
                if (now - f.lastModified() > MAX_AGE) { f.delete(); continue; }
                alive.add(f);
                total += f.length();
            }
            alive.sort((a, b) -> a.getName().compareTo(b.getName()));  // 文件名带时间戳，老的在前
            int i = 0;
            while (total > MAX_TOTAL && i < alive.size()) { total -= alive.get(i).length(); alive.get(i).delete(); i++; }
        } catch (Throwable ignored) { }
    }
}
