package com.pigpress.core.monitor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * v1.47.46: CPU 实时悬浮监测（dev204）。
 * 数据零权限：/proc/stat 差分算占用 + /sys cpufreq 当前频 + 电池温度（粘性广播）。
 * 小窗可拖动；点按展开/收起八核明细；长按关闭。单例开关用静态 running 标记。
 */
public class CpuMonitorService extends Service {
    private static final String CH = "cpu_monitor";
    public static boolean running = false;

    private WindowManager wm;
    private TextView chip;      // 收起态：总占用+温度+频率
    private TextView detail;    // 展开态：八核条形
    private View root;
    private WindowManager.LayoutParams lp;
    private volatile boolean hiddenBySystem = false;   // dev234: 悬浮窗被 ColorOS 藏 → 降级通知栏
    private volatile boolean windowAdded = false;      // dev236: 复活判定用
    private int reviveTries = 0;                       // dev236: 复活限频（10 次/任务）
    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean expanded = false;
    private long[] lastStat;    // [idle,total] × (聚合+每核)
    private long[][] prevCore;
    private int ncpu;

    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); h.postDelayed(this, intervalMs); }
    };
    // dev241: 监控选项——更新间隔 / 监控核数（SettingsActivity 弹窗写这里）
    int intervalMs = 1000;
    int coresLimit = 0;   // 0=全部

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = getSystemService(WindowManager.class);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "CPU监测",
                NotificationManager.IMPORTANCE_MIN));
        Notification n = new androidx.core.app.NotificationCompat.Builder(this, CH)
                .setContentTitle("CPU 悬浮监测").setContentText("点窗收起/展开，长按关闭")
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setOngoing(true).build();
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(11, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(11, n);
        }
        ncpu = Runtime.getRuntime().availableProcessors();
        // dev241: 读监控选项（更设置弹窗实时生效——onStartCommand 重读）
        applyPrefs();
        buildUi();
        h.post(tick);
        running = true;
    }

    @Override public int onStartCommand(Intent i, int f, int id) {
        applyPrefs();
        return START_STICKY;
    }

    private void applyPrefs() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("cpumon", MODE_PRIVATE);
            intervalMs = Math.max(250, Math.min(5000, sp.getInt("interval_ms", 1000)));
            coresLimit = Math.max(0, Math.min(ncpu, sp.getInt("cores", 0)));
        } catch (Throwable ignored) {}
    }

    private void buildUi() {
        float d = getResources().getDisplayMetrics().density;
        chip = new TextView(this);
        chip.setTextColor(Color.WHITE);
        chip.setBackgroundColor(0xCC1E1E1E);
        chip.setTextSize(12);
        chip.setPadding(Math.round(8 * d), Math.round(4 * d), Math.round(8 * d), Math.round(4 * d));
        chip.setText("CPU …");

        detail = new TextView(this);
        detail.setTextColor(Color.WHITE);
        detail.setBackgroundColor(0xCC1E1E1E);
        detail.setTextSize(11);
        detail.setPadding(Math.round(8 * d), Math.round(6 * d), Math.round(8 * d), Math.round(6 * d));
        detail.setVisibility(View.GONE);

        // dev237: root=固定容器装收起+展开两个子项，展开只切可见性，永不重挂窗口
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.addView(chip);
        box.addView(detail);
        root = box;
        detail.setMinWidth(Math.round(210 * d));
        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        // dev236: (24,200) 怼在标题栏上跟没有一样 → 先挂上去, 布局完成后自动挪到右上角
        lp.x = 24; lp.y = 200;

        // dev208 抄作业: 参考 com.waterdaaan.cpufloat 用 TYPE_SYSTEM_ALERT(2003) 而非 2038——
        // ColorOS 对 2038 放行策略不一致（canDrawOverlays 说谎），老类型 2003 反而稳。
        // dev210: 2003 实测被 Oplus 拒, 2038 addView OK 但窗口不可见 → 加 FLAG_LAYOUT_IN_SCREEN
        // (参考 App 有此位) + 挂布局探针, 1 秒后汇报窗口真实状态(isShown/宽高)。
        int[] types = {2003, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, 2002};
        for (int t : types) {
            lp.type = t;
            try {
                wm.addView(root, lp);
                android.util.Log.i("CpuMonitor", "addView OK type=" + t);
                try { com.pigpress.core.LogSession.write("CpuMonitor addView OK type=" + t); } catch (Throwable ignored2) {}
                break;
            } catch (Throwable t2) {
                android.util.Log.e("CpuMonitor", "addView fail type=" + t, t2);
                try { com.pigpress.core.LogSession.write("CpuMonitor addView fail type=" + t + ": " + t2); } catch (Throwable ignored2) {}
                if (t == types[types.length - 1]) {
                    String msg = "悬浮窗添加失败: " + t2.getClass().getSimpleName()
                            + (t2.getMessage() != null ? " " + t2.getMessage() : "");
                    android.widget.Toast.makeText(this, "⚠ " + msg, android.widget.Toast.LENGTH_LONG).show();
                    stopSelf();
                }
            }
        }
        windowAdded = root.isAttachedToWindow();
        // dev236: 布局完成后把窗口挪到右上角（避开标题栏/返回键），只挪一次
        h.postDelayed(() -> {
            try {
                if (root.getWidth() > 0) {
                    lp.x = getResources().getDisplayMetrics().widthPixels - root.getWidth() - 16;
                    lp.y = Math.round(72 * getResources().getDisplayMetrics().density);
                    wm.updateViewLayout(root, lp);
                }
            } catch (Throwable ignored) {}
        }, 300);
        // dev210 布局探针: addView OK ≠ 窗口真的显示, 让系统自己交底
        h.postDelayed(() -> {
            String st = "CpuMonitor 窗口状态: shown=" + root.isShown()
                    + " w=" + root.getWidth() + " h=" + root.getHeight()
                    + " vis=" + root.getVisibility() + " attached=" + root.isAttachedToWindow();
            android.util.Log.i("CpuMonitor", st);
            try { com.pigpress.core.LogSession.write(st); } catch (Throwable ignored2) {}
            // dev234 判决: 窗口被系统藏了(ColorOS 速冻/悬浮管控) → 降级到通知栏实时显示, 监测不白开
            if (!root.isShown() || root.getWidth() == 0) {
                h.postDelayed(() -> {
                    // 1.5s 再验一次, 窗口可能只是首帧慢
                    if (!root.isShown() || root.getWidth() == 0) {
                        hiddenBySystem = true;
                        String verdict = "悬浮窗被系统隐藏(shown=" + root.isShown()
                                + " w=" + root.getWidth() + ")";
                        try { com.pigpress.core.LogSession.write("CpuMonitor 判决: " + verdict
                                + " canDrawOverlays=" + android.provider.Settings.canDrawOverlays(this)); } catch (Throwable ignored2) {}
                        android.widget.Toast.makeText(this,
                                "⚠ " + verdict + "，已降级为通知栏实时显示。\n若要悬浮窗: 系统设置→应用→PigPress→悬浮窗=允许，且最近任务里上锁防速冻",
                                android.widget.Toast.LENGTH_LONG).show();
                        getSystemService(NotificationManager.class)
                                .notify(12, fallbackNotification("CPU 监测(通知栏模式)"));
                    }
                }, 1500);
            }
        }, 1000);

        final float[] down = new float[2];
        final int[] start = new int[2];
        final boolean[] moved = {false};
        root.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = ev.getRawX(); down[1] = ev.getRawY();
                    start[0] = lp.x; start[1] = lp.y; moved[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - down[0], dy = ev.getRawY() - down[1];
                    if (Math.abs(dx) > 6 || Math.abs(dy) > 6) moved[0] = true;
                    if (moved[0]) {
                        lp.x = start[0] + Math.round(dx); lp.y = start[1] + Math.round(dy);
                        // dev237: 拖动实时跟手（CPUfloat 同款）——不 updateViewLayout 窗口纹丝不动
                        try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!moved[0]) toggleExpand();
                    return true;
                default: return false;
            }
        });
        root.setOnLongClickListener(v -> { stopSelf(); return true; });
    }

    private void toggleExpand() {
        // dev237: 永不 removeView+addView——ColorOS 对二次挂窗直接藏窗（实锤"点一下就没了"）
        // 窗口只挂一次，展开/收起纯切可见性
        expanded = !expanded;
        chip.setVisibility(expanded ? View.GONE : View.VISIBLE);
        detail.setVisibility(expanded ? View.VISIBLE : View.GONE);
        refresh();
    }

    private void refresh() {
        // dev236: 窗口凭空消失（ColorOS 速冻藏窗）→ 自动 removeView+addView 复活
    // dev237: 复活本身也是"二次挂窗"（ColorOS 会藏）→ 最多救 3 次，救不活转通知栏
    if (windowAdded && !hiddenBySystem && !root.isShown() && reviveTries < 3) {
            reviveTries++;
            try {
                wm.removeView(root);
            } catch (Throwable ignored) {}
            try {
                wm.addView(root, lp);
                windowAdded = true;
                try { com.pigpress.core.LogSession.write("CpuMonitor 复活 try=" + reviveTries); } catch (Throwable ignored) {}
            } catch (Throwable e) {
                hiddenBySystem = true;
                try { com.pigpress.core.LogSession.write("CpuMonitor 复活失败: " + e); } catch (Throwable ignored) {}
            }
        }
        int usage = totalUsage();
        int temp = batteryTempC();
        String freq = maxFreq();
        // dev238: CPUfloat 同款全家桶——电池电流 / 网速↑↓ / 时钟 / CPU 温度
        String b_mA = batteryCurrentmA();
        String[] nd = netSpeed();          // [上行KB/s, 下行KB/s]
        String net = "↓" + nd[1] + " ↑" + nd[0];
        String upK = nd[0], downK = nd[1];
        String clock = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                .format(new java.util.Date());
        String cpuT = cpuTempC();   // 空串=读不到
        String tShow = cpuT.isEmpty() ? temp + "°" : cpuT.replace("°C", "°");
        // dev234: 悬浮窗被藏 → 通知栏当仪表盘(IMPORTANCE_MIN 不响铃不弹横幅)
        if (hiddenBySystem && usage >= 0) {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                nm.notify(12, fallbackNotification(String.format(
                        "CPU %d%% %s %s 🌡%s %s", Math.max(usage, 0), freq, net, tShow, clock)));
            } catch (Throwable ignored) {}
        }
        if (expanded) {
            // dev239: CPUfloat 同款竖条——逐核频率 + 键值对（名称 数值 右对齐, monospace）
            StringBuilder sb = new StringBuilder();
            int[] freqs = perCoreFreqMHz();
            int nShow = coresLimit > 0 ? coresLimit : (freqs != null ? freqs.length : 0);
            if (freqs != null) {
                for (int c = 0; c < Math.min(nShow, freqs.length); c++)
                    sb.append(String.format("CPU频率%d %7d%n", c, Math.max(freqs[c], 0)));
            }
            if (!cpuT.isEmpty()) sb.append(String.format("CPU温度 %8s%n", cpuT));
            sb.append(String.format("唤醒 %11s%n", awakeSleep()[0]));
            sb.append(String.format("睡眠 %11s%n", awakeSleep()[1]));
            sb.append(String.format("当前电流 %7s%n", b_mA));
            sb.append(String.format("电池温度 %7d%n", temp));
            sb.append(String.format("上传速度 %7s%n", upK));
            sb.append(String.format("下载速度 %7s%n", downK));
            detail.setText(sb.toString());
            chip.setText(String.format("CPU %d%% %s", Math.max(usage, 0),
                    cpuT.isEmpty() ? temp + "°" : cpuT));
        } else {
            if (usage >= 0) chip.setText(String.format("CPU %d%% %s %s",
                    Math.max(usage, 0), freq, net));
        }
    }

    /** dev239: 每核当前频率 MHz（scaling_cur_freq；读不到的核记 -1） */
    private int[] perCoreFreqMHz() {
        try {
            int n = Runtime.getRuntime().availableProcessors();
            int[] out = new int[n];
            for (int c = 0; c < n; c++) {
                try (BufferedReader r = new BufferedReader(new FileReader(
                        "/sys/devices/system/cpu/cpu" + c + "/cpufreq/scaling_cur_freq"))) {
                    out[c] = Integer.parseInt(r.readLine().trim()) / 1000;
                } catch (Throwable t) { out[c] = -1; }
            }
            return out;
        } catch (Throwable t) { return null; }
    }

    /** dev240: 唤醒/睡眠——对齐 CPUfloat 口径：监测开启后累计（醒=在场秒数, 睡=深睡累计秒） */
    private long sessStart = 0, prevElapsed = 0, prevUptime = 0, sleepAccMs = 0;
    private String[] awakeSleep() {
        long now = android.os.SystemClock.elapsedRealtime();
        long up = android.os.SystemClock.uptimeMillis();
        if (sessStart == 0) {
            sessStart = now; prevElapsed = now; prevUptime = up;
        } else {
            long dEl = now - prevElapsed, dUp = up - prevUptime;
            long deep = dEl - dUp;              // 这 1 秒里深睡掉的时间
            if (deep > 0) sleepAccMs += deep;
            prevElapsed = now; prevUptime = up;
        }
        return new String[]{fmtMS(now - sessStart), fmtMS(sleepAccMs)};
    }
    private static String fmtMS(long ms) {
        long totalSec = ms / 1000;
        long m = totalSec / 60;
        long s = totalSec % 60;
        return String.format("%d:%02d", m, s);
    }

    /** dev238: 电池电流 mA——dev239 换源: sysfs current_now 优先(BatteryManager 在 ColorOS 回 0) */
    private String batteryCurrentmA() {
        String[] paths = {
                "/sys/class/power_supply/battery/current_now",
                "/sys/class/power_supply/bms/current_now"};
        for (String p : paths) {
            try (BufferedReader r = new BufferedReader(new FileReader(p))) {
                int ua = Integer.parseInt(r.readLine().trim());
                if (ua != 0) return String.format("%.0f", Math.abs(ua) / 1000.0);
            } catch (Throwable ignored) {}
        }
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);
            int ua = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            if (ua != Integer.MIN_VALUE && ua != 0) return String.format("%.0f", Math.abs(ua) / 1000.0);
        } catch (Throwable ignored) {}
        return "0";
    }

    /** dev238: 全网卡速 ↑↓（/proc/net/dev 差分，1s 刷新）→ dev239 返回 [上行KB/s, 下行KB/s] */
    private long prevRx = -1, prevTx = -1, prevT = 0;
    private String[] netSpeed() {
        long rx = 0, tx = 0;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/net/dev"))) {
            String line;
            while ((line = r.readLine()) != null) {
                int c = line.indexOf(':');
                if (c < 0) continue;
                String ifc = line.substring(0, c).trim();
                if (ifc.equals("lo")) continue;
                String[] t = line.substring(c + 1).trim().split("\\s+");
                if (t.length < 9) continue;
                rx += Long.parseLong(t[0]); tx += Long.parseLong(t[8]);
            }
        } catch (Throwable t) { return new String[]{"0", "0"}; }
        long now = android.os.SystemClock.elapsedRealtime();
        if (prevRx >= 0 && now > prevT) {
            double sec = (now - prevT) / 1000.0;
            long dR = Math.max(0, rx - prevRx), dT = Math.max(0, tx - prevTx);
            prevRx = rx; prevTx = tx; prevT = now;
            return new String[]{fmtKB(dR / sec), fmtKB(dT / sec)};
        }
        prevRx = rx; prevTx = tx; prevT = now;
        return new String[]{"0", "0"};
    }
    private static String fmtKB(double bps) {
        if (bps >= 1048576) return String.format("%.1fM", bps / 1048576);
        return String.format("%.0f", bps / 1024.0);
    }

    /** dev243: CPU 温度——宽容解析（毫度/度/小数自适应）+ DENIED 标记进日志，SELinux 封的也留痕 */
    private String cpuTempC() {
        java.io.File[] zs = new java.io.File("/sys/class/thermal").listFiles();
        if (zs == null) zs = new java.io.File("/sys/devices/virtual/thermal").listFiles();
        if (zs == null) { noteZones("DIR-DENIED"); return ""; }
        StringBuilder dump = new StringBuilder();
        String best = null;
        java.util.regex.Pattern num = java.util.regex.Pattern.compile("\\d+(\\.\\d+)?");
        for (java.io.File z : zs) {
            if (!z.getName().startsWith("thermal_zone")) continue;
            String type = "?"; String tv = "DENIED"; int v = -1;
            try {
                type = new String(java.nio.file.Files.readAllBytes(
                        new java.io.File(z, "type").toPath())).trim();
                tv = new String(java.nio.file.Files.readAllBytes(
                        new java.io.File(z, "temp").toPath())).trim();
                java.util.regex.Matcher m = num.matcher(tv);
                if (m.find()) v = (int) Double.parseDouble(m.group());
            } catch (Throwable t) { tv = "DENIED"; }
            if (dump.length() < 340) dump.append(z.getName().replace("thermal_zone", "z"))
                    .append(":").append(type).append("=").append(tv).append(" ");
            if (v > 0) {
                double c = v >= 1000 ? v / 1000.0 : v;   // 毫度→度；小值视为已度
                String lt = type.toLowerCase();
                boolean cpuish = lt.contains("cpu") || lt.contains("soc") || lt.contains("apc")
                        || lt.contains("mtk") || lt.contains("tsens") || lt.contains("cpuv");
                if (cpuish && c > 15 && c < 100) {
                    String s = String.format("%.0f", c);
                    if (best == null || c > Double.parseDouble(best) - 0.5) best = s;
                }
            }
        }
        noteZones(dump.toString());
        return best != null ? best : "";
    }
    private String lastZoneDump = "";
    private void noteZones(String d) {
        if (d.isEmpty() || d.equals(lastZoneDump)) return;
        lastZoneDump = d;
        try { com.pigpress.core.LogSession.write("CpuMonitor zones: " + d); } catch (Throwable ignored) {}
    }

    /** dev234: 降级用通知（复用前台通知样式, 只换文字） */
    private Notification fallbackNotification(String text) {
        Notification n = new androidx.core.app.NotificationCompat.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("PigPress CPU 监测")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build();
        return n;
    }

    /** /proc/stat 差分：总占用百分比（首帧 -1） */
    private int totalUsage() {
        long[] cur = readStat();
        if (cur == null) return -1;
        if (lastStat != null && lastStat.length == cur.length) {
            long dt = 0, di = 0;
            for (int i = 0; i < cur.length; i++) {
                dt += cur[i] - lastStat[i];
                if (i % 2 == 0) di += cur[i] - lastStat[i];
            }
            lastStat = cur;
            if (dt > 0) return (int) ((dt - di) * 100 / dt);
        }
        lastStat = cur;
        return -1;
    }

    /** stat: cpu 聚合行 + 每核行 → [idle,total] × N */
    private long[] readStat() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/stat"))) {
            java.util.ArrayList<Long> out = new java.util.ArrayList<>();
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("cpu")) break;
                String[] t = line.trim().split("\\s+");
                if (t.length < 5) continue;
                long idle = Long.parseLong(t[4]);
                long total = idle;
                for (int i = 1; i < 5; i++) total += Long.parseLong(t[i]);
                out.add(idle); out.add(total);
            }
            long[] a = new long[out.size()];
            for (int i = 0; i < a.length; i++) a[i] = out.get(i);
            return a;
        } catch (Throwable t) { return null; }
    }

    private int[] perCoreUsage() {
        int n = ncpu;
        int[] res = new int[n];
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/stat"))) {
            String line;
            int c = -1;
            while ((line = r.readLine()) != null && c < n) {
                if (!line.startsWith("cpu")) break;
                c++;
                if (c == 0) continue; // 跳过聚合
                String[] t = line.trim().split("\\s+");
                if (t.length < 5 || c - 1 >= n) continue;
                long idle = Long.parseLong(t[4]);
                long total = idle;
                for (int i = 1; i < 5; i++) total += Long.parseLong(t[i]);
                int idx = c - 1;
                if (prevCore != null && prevCore[idx] != null) {
                    long dt = total - prevCore[idx][1], di = idle - prevCore[idx][0];
                    res[idx] = dt > 0 ? (int) ((dt - di) * 100 / dt) : 0;
                } else res[idx] = -1;
            }
        } catch (Throwable ignored) {}
        prevCore = snapshotCores();
        return res;
    }

    private long[][] snapshotCores() {
        long[][] snap = new long[ncpu][];
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/stat"))) {
            String line;
            int c = -1;
            while ((line = r.readLine()) != null && c < ncpu) {
                if (!line.startsWith("cpu")) break;
                c++;
                if (c == 0) continue;
                String[] t = line.trim().split("\\s+");
                if (t.length < 5 || c - 1 >= ncpu) continue;
                long idle = Long.parseLong(t[4]);
                long total = idle;
                for (int i = 1; i < 5; i++) total += Long.parseLong(t[i]);
                snap[c - 1] = new long[]{idle, total};
            }
        } catch (Throwable ignored) {}
        return snap;
    }

    private String maxFreq() {
        long best = 0;
        for (int c = 0; c < ncpu; c++) {
            try (BufferedReader r = new BufferedReader(new FileReader(
                    "/sys/devices/system/cpu/cpu" + c + "/cpufreq/scaling_cur_freq"))) {
                long f = Long.parseLong(r.readLine().trim());
                if (f > best) best = f;
            } catch (Throwable ignored) {}
        }
        return best > 0 ? String.format("%.1fGHz", best / 1000000.0) : "";
    }

    private int batteryTempC() {
        try {
            android.content.Intent it = registerReceiver(null,
                    new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (it != null) return it.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10;
        } catch (Throwable ignored) {}
        return 0;
    }

    @Override
    public void onDestroy() {
        h.removeCallbacks(tick);
        running = false;
        if (root != null) try { wm.removeView(root); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
