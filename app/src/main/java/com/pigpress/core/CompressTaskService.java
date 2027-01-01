package com.pigpress.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.pigpress.core.model.TaskQueue;

/**
 * 后台压缩服务 — 前台通知 + 实时进度（v2）
 *
 * 之前是死代码：只显示静态文案，且从未被启动。
 * 现在监听 TaskQueue：任务运行时显示 "标题 · xx% · 阶段"，队列清空自动 stopSelf。
 */
public class CompressTaskService extends Service {

    private static final String CHANNEL_ID = "pigpress_compress";
    private static final int NOTIF_ID = 1;

    private static boolean running = false;
    private long lastNotifMs = 0;

    private final TaskQueue.Listener listener = this::onQueueChanged;

    /** 有活跃任务时启动服务（幂等） */
    public static void ensure(Context ctx) {
        if (running) return;
        running = true;
        Intent i = new Intent(ctx, CompressTaskService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("待命", -1, ""));
        TaskQueue.get().addListener(listener);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        onQueueChanged();
        return START_NOT_STICKY;
    }

    private void onQueueChanged() {
        TaskQueue t = TaskQueue.get();
        TaskQueue.Task cur = t.runningTask();
        if (cur == null && t.activeCount() == 0) {
            // 队列空了 → 退出
            TaskQueue.get().removeListener(listener);
            stopSelf();
            return;
        }
        // 节流：最多每秒刷一次通知
        long now = System.currentTimeMillis();
        if (now - lastNotifMs < 1000) return;
        lastNotifMs = now;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            String title = cur != null ? cur.title : "排队等待";
            int pct = cur != null ? cur.percent : -1;
            String phase = cur != null ? cur.phase : "";
            nm.notify(NOTIF_ID, buildNotification(title, pct, phase));
        }
    }

    private Notification buildNotification(String title, int percent, String phase) {
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("PigPress — " + title)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW);
        String text = phase == null ? "" : phase;
        if (text.length() > 80) text = text.substring(0, 80);
        b.setContentText(text);
        if (percent >= 0) {
            b.setProgress(100, percent, false);
        } else {
            b.setProgress(0, 0, true); // 不定进度
        }
        return b.build();
    }

    @Override
    public void onDestroy() {
        TaskQueue.get().removeListener(listener);
        running = false;
        stopForeground(true);
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "压缩任务", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("压缩任务进度通知");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }
}
