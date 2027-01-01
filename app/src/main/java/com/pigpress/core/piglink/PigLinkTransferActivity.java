package com.pigpress.core.piglink;

import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * PigLink · 发送页（面对面传输）
 *
 * 入参 EXTRA_PATH：待发文件绝对路径。
 * 流程：选已配对设备 → 连接 → PigLinkSession.send（进度条 + 日志区）。
 * 断点自动续传：对端 READY 位图对账，只发缺块。
 */
public class PigLinkTransferActivity extends Activity {

    public static final String EXTRA_PATH = "path";

    private TextView tvTitle, tvStatus;
    private ProgressBar bar;
    private TextView tvPercent, tvLog;
    private LinearLayout deviceBox;
    private ScrollView logScroll;

    private File sendFile;
    private volatile boolean busy = false;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String path = getIntent().getStringExtra(EXTRA_PATH);
        sendFile = path == null ? null : new File(path);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 16);
        int pad8 = (int) (getResources().getDisplayMetrics().density * 8);
        root.setPadding(pad, pad, pad, pad);

        tvTitle = new TextView(this);
        tvTitle.setTextSize(18);
        tvTitle.setPadding(0, 0, 0, pad8);
        String name = sendFile == null ? "(无文件)" : sendFile.getName();
        tvTitle.setText("面对面传输\n" + name);
        root.addView(tvTitle);

        tvStatus = new TextView(this);
        tvStatus.setTextSize(14);
        tvStatus.setPadding(0, 0, 0, pad8);
        tvStatus.setText(sendFile == null ? "未指定文件" : "选择对方设备：");
        root.addView(tvStatus);

        // dev226: 设备列表套 ScrollView（dev225 直塞根布局导致划不动 + 顶飞进度区）
        ScrollView deviceScroll = new ScrollView(this);
        deviceBox = new LinearLayout(this);
        deviceBox.setOrientation(LinearLayout.VERTICAL);
        deviceScroll.addView(deviceBox);
        root.addView(deviceScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        // dev233: Wi-Fi 局域网/热点通道入口（自动发现对端，免配对）
        Button btnWifi = new Button(this);
        btnWifi.setText("🌐 Wi-Fi 热点/局域网发送（更快）");
        btnWifi.setOnClickListener(v -> wifiDiscover());
        root.addView(btnWifi, new LinearLayout.LayoutParams(-1, -2));

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        tvPercent = new TextView(this);
        tvPercent.setTextSize(13);
        tvPercent.setPadding(0, pad8, 0, 0);
        tvPercent.setText("0%");
        root.addView(tvPercent);

        logScroll = new ScrollView(this);
        tvLog = new TextView(this);
        tvLog.setTextSize(12);
        logScroll.addView(tvLog);
        root.addView(logScroll, new LinearLayout.LayoutParams(-1, -2));

        Button btnReceive = new Button(this);
        btnReceive.setText("切到仅接收（我不发）");
        btnReceive.setOnClickListener(v -> {
            finish();
            PigLinkHistoryActivity.startReceive(this);
        });
        root.addView(btnReceive, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);

        if (!BtLink.hasBtPermission(this)) {
            requestPermissions(BtLink.neededPermissions(), 1);
            return;
        }
        fillDevices();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == 1 && BtLink.hasBtPermission(this)) fillDevices();
        else Toast.makeText(this, "蓝牙权限被拒，面对面传输不可用", Toast.LENGTH_LONG).show();
    }

    private int pad8;
    private void fillDevices() {
        if (pad8 == 0) pad8 = (int) (getResources().getDisplayMetrics().density * 8);
        deviceBox.removeAllViews();
        List<BluetoothDevice> ds = BtLink.pairedDevices(this);
        // dev226: 滤掉耳机/音箱等音频设备——面对面传输只对手机/电脑有意义
        java.util.List<BluetoothDevice> phones = new java.util.ArrayList<>();
        for (BluetoothDevice d : ds) {
            android.bluetooth.BluetoothClass c = d.getBluetoothClass();
            if (c == null || c.getMajorDeviceClass() != android.bluetooth.BluetoothClass.Device.Major.AUDIO_VIDEO) {
                phones.add(d);
            }
        }
        if (phones.isEmpty()) {
            TextView t = new TextView(this);
            t.setText(ds.isEmpty()
                    ? "没有已配对的蓝牙设备。\n请先在系统设置里与对方手机配对。"
                    : "配对列表里只有耳机/音箱等音频设备，没有可传输的手机。\n请先与对方手机配对。");
            deviceBox.addView(t);
            return;
        }
        android.util.TypedValue tv = new android.util.TypedValue();
        boolean got = getTheme().resolveAttribute(android.R.attr.colorBackgroundFloating, tv, true)
                || getTheme().resolveAttribute(android.R.attr.windowBackground, tv, true);
        int cardColor = got ? tv.data : 0xFFEEEEEE;
        for (BluetoothDevice d : phones) {
            TextView row = new TextView(this);
            row.setTextSize(16);
            int rowPad = (int) (getResources().getDisplayMetrics().density * 14);
            row.setPadding(rowPad, rowPad, rowPad, rowPad);
            row.setText("📱  " + BtLink.deviceName(this, d));
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(cardColor);
            bg.setCornerRadius(getResources().getDisplayMetrics().density * 10);
            row.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(0, 0, 0, pad8);
            row.setLayoutParams(lp);
            row.setOnClickListener(v -> startSend(d));
            deviceBox.addView(row);
        }
    }

    // ===== dev233: Wi-Fi 局域网/热点通道 =====

    private void wifiDiscover() {
        if (busy || sendFile == null || !sendFile.isFile()) return;
        deviceBox.removeAllViews();
        TextView scanning = new TextView(this);
        scanning.setText("正在扫描 Wi-Fi 局域网/热点…（对方需点\"等待接收\"）");
        deviceBox.addView(scanning);
        Thread t = new Thread(() -> {
            boolean lan = WifiLink.hasLan();
            List<String> found = lan ? WifiLink.discover(this) : new java.util.ArrayList<>();
            runOnUiThread(() -> {
                deviceBox.removeAllViews();
                if (!lan) {
                    TextView tip = new TextView(this);
                    tip.setText("本机没有 Wi-Fi 局域网 IP。\n请先连 Wi-Fi，或由对方手机开热点、你来连热点。");
                    deviceBox.addView(tip);
                    return;
                }
                if (found.isEmpty()) {
                    TextView tip = new TextView(this);
                    tip.setText("没扫到对端。检查：对方手机要连同一个 Wi-Fi（或一方开热点另一方连），\n并且对方在 PigLink 里点了\"等待接收\"。");
                    deviceBox.addView(tip);
                } else {
                    for (String entry : found) {
                        TextView row = new TextView(this);
                        row.setTextSize(16);
                        int rowPad = (int) (getResources().getDisplayMetrics().density * 14);
                        row.setPadding(rowPad, rowPad, rowPad, rowPad);
                        row.setText("📶  " + entry);
                        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                        bg.setColor(0x14000000);
                        bg.setCornerRadius(getResources().getDisplayMetrics().density * 10);
                        row.setBackground(bg);
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                        lp.setMargins(0, 0, 0, pad8);
                        row.setLayoutParams(lp);
                        row.setOnClickListener(v -> {
                            String ip = entry.substring(entry.lastIndexOf('(') + 1, entry.length() - 1);
                            wifiSend(ip, entry);
                        });
                        deviceBox.addView(row);
                    }
                }
                // 手输 IP 兜底（自动发现失败时用）
                Button manual = new Button(this);
                manual.setText("手输对方 IP 直连");
                manual.setOnClickListener(v -> {
                    final EditText et = new EditText(this);
                    et.setSingleLine(true);
                    et.setHint("例如 192.168.43.1");
                    new android.app.AlertDialog.Builder(this)
                            .setTitle("对方 Wi-Fi IP")
                            .setView(et)
                            .setPositiveButton("发送", (dlg, w) -> {
                                String ip = et.getText().toString().trim();
                                if (!ip.isEmpty()) wifiSend(ip, ip);
                            })
                            .setNegativeButton("取消", null)
                            .show();
                });
                deviceBox.addView(manual);
            });
        }, "piglink-wifi-discover");
        t.start();
    }

    private void wifiSend(String ip, String peer) {
        if (busy || sendFile == null || !sendFile.isFile()) return;
        busy = true;
        log("Wi-Fi 连接 " + peer + " …");
        Thread t = new Thread(() -> {
            try (java.net.Socket sock = WifiLink.connect(ip)) {
                log("已连接，对账续传中…");
                TransferProfile p = TransferProfile.plan(sendFile);
                runOnUiThread(() -> tvStatus.setText("Wi-Fi 正在发送 → " + peer));
                PigLinkSession.send(sock.getInputStream(), sock.getOutputStream(), p, sendFile, peer,
                        new PigLinkSession.Listener() {
                            public void onProgress(int done, int total, String pn) {
                                runOnUiThread(() -> {
                                    int pct = total == 0 ? 1000 : done * 1000 / total;
                                    bar.setProgress(pct);
                                    tvPercent.setText((pct / 10) + "%  (" + done + "/" + total + " 块)");
                                });
                            }
                            public void onDone(boolean ok, String message, File f) {
                                runOnUiThread(() -> {
                                    tvStatus.setText(ok ? "发送完成 ✓ 对端校验通过" : "对端校验失败");
                                    log(message);
                                    busy = false;
                                });
                            }
                        });
            } catch (Exception e) {
                log("失败: " + e.getMessage() + "\n断点已保存在对方记录里，重连后再发即续传。");
                runOnUiThread(() -> { tvStatus.setText("传输中断"); busy = false; });
            }
        }, "piglink-wifi-send");
        t.start();
    }

    private void startSend(BluetoothDevice d) {
        if (busy || sendFile == null || !sendFile.isFile()) return;
        busy = true;
        String peer = BtLink.deviceName(this, d);
        log("连接 " + peer + " …");
        Thread t = new Thread(() -> {
            try (BluetoothSocket sock = BtLink.connect(this, d)) {
                sock.connect();
                log("已连接，对账续传中…");
                TransferProfile p = TransferProfile.plan(sendFile);
                runOnUiThread(() -> tvStatus.setText("正在发送 → " + peer));
                PigLinkSession.send(sock.getInputStream(), sock.getOutputStream(), p, sendFile, peer,
                        new PigLinkSession.Listener() {
                            public void onProgress(int done, int total, String pn) {
                                runOnUiThread(() -> {
                                    int pct = total == 0 ? 1000 : done * 1000 / total;
                                    bar.setProgress(pct);
                                    tvPercent.setText((pct / 10) + "%  (" + done + "/" + total + " 块)");
                                });
                            }
                            public void onDone(boolean ok, String message, File f) {
                                runOnUiThread(() -> {
                                    tvStatus.setText(ok ? "发送完成 ✓ 对端校验通过" : "对端校验失败");
                                    log(message);
                                    busy = false;
                                });
                            }
                        });
            } catch (Exception e) {
                log("失败: " + e.getMessage() + "\n断点已保存在对方记录里，重连后再发即续传。");
                runOnUiThread(() -> { tvStatus.setText("传输中断"); busy = false; });
            }
        }, "piglink-send");
        t.start();
    }

    private void log(String s) {
        runOnUiThread(() -> {
            tvLog.append(s + "\n");
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }
}
