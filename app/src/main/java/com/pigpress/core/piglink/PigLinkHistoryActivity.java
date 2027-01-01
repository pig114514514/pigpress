package com.pigpress.core.piglink;

import android.app.Activity;
import android.bluetooth.BluetoothSocket;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * PigLink · 传输记录管理页（历史 + 等待接收）
 *
 * - 列出全部传输档案（进行中%/已完成/已发出），30 天保留 + 500MB 上限自动清理
 * - "等待接收"：常驻监听，对端来传即自动落盘；再次见面传同一文件自动续
 * - 记录长按可删（TA 钦定手动入口保底）
 */
public class PigLinkHistoryActivity extends Activity {

    private LinearLayout listBox;
    private TextView tvListenState;
    private BtLink.AcceptThread acceptThread;
    private Thread wifiBeacon;
    private WifiLink.WifiAccept wifiAccept;
    private File piglinkRoot;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        piglinkRoot = new File(getExternalFilesDir(null), "piglink");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 16);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setTextSize(18);
        title.setText("面对面传输");
        root.addView(title);

        tvListenState = new TextView(this);
        tvListenState.setTextSize(12);
        tvListenState.setPadding(0, (int) (pad * 0.5), 0, 0);
        root.addView(tvListenState);

        Button btnListen = new Button(this);
        btnListen.setText("等待接收（对端来传）");
        btnListen.setOnClickListener(v -> startListen());
        root.addView(btnListen);

        Button btnStop = new Button(this);
        btnStop.setText("停止等待");
        btnStop.setOnClickListener(v -> stopListen());
        root.addView(btnStop);

        TextView subTitle = new TextView(this);
        subTitle.setTextSize(14);
        subTitle.setPadding(0, pad, 0, 0);
        subTitle.setText("传输记录（见面重连自动续传）");
        root.addView(subTitle);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox);

        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        TransferProfile.enforceRetention(piglinkRoot,
                TransferProfile.RETAIN_DAYS_DEFAULT, TransferProfile.CAP_BYTES_DEFAULT);
        refreshList();
    }

    @Override protected void onDestroy() {
        stopListen();
        super.onDestroy();
    }

    private void refreshList() {
        listBox.removeAllViews();
        List<TransferProfile> all = TransferProfile.listAll(piglinkRoot);
        if (all.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("还没有记录。\n发送入口：长按文件 → 面对面传输。");
            listBox.addView(t);
            return;
        }
        int pad = (int) (getResources().getDisplayMetrics().density * 12);
        for (TransferProfile p : all) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(pad, pad, pad, pad);
            card.setBackgroundColor(0x14000000);

            TextView name = new TextView(this);
            name.setText(p.fileName);
            name.setTextSize(14);
            card.addView(name);

            TextView meta = new TextView(this);
            meta.setTextSize(12);
            meta.setText(p.stateText(piglinkRoot) + " · " + human(p.fileSize) + " · 上次 " + p.lastActiveText());
            card.addView(meta);

            if (p.state == TransferProfile.STATE_RECEIVING) {
                ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(1000);
                bar.setProgress(p.progressPermill(piglinkRoot));
                card.addView(bar, new LinearLayout.LayoutParams(-1, -2));
            }

            card.setOnLongClickListener(v -> {
                new android.app.AlertDialog.Builder(this)
                        .setTitle(p.fileName)
                        .setItems(new String[]{"删除记录（含已收数据）"}, (d, w) -> {
                            TransferProfile.delete(piglinkRoot, p);
                            refreshList();
                        })
                        .setNegativeButton("取消", null)
                        .show();
                return true;
            });

            listBox.addView(card);
        }
    }

    // ===== 接收 =====

    private void startListen() {
        if (!BtLink.hasBtPermission(this)) {
            requestPermissions(BtLink.neededPermissions(), 2);
            return;
        }
        if (acceptThread != null) return;
        acceptThread = BtLink.accept(this, new BtLink.SocketHandler() {
            @Override public void onSocket(BluetoothSocket socket) throws IOException {
                String peer = "?";
                try { peer = socket.getRemoteDevice().getName(); } catch (Exception ignored) {}
                handleIncoming(socket, peer);
            }
            @Override public void onError(String message) {
                runOnUiThread(() -> tvListenState.setText("监听异常: " + message));
            }
        });
        acceptThread.start();
        // dev233: Wi-Fi 局域网/热点通道并行监听（UDP 信标 + TCP 52666）
        if (wifiBeacon == null) {
            wifiBeacon = WifiLink.startBeacon(android.os.Build.MODEL);
            wifiAccept = WifiLink.accept(socket -> handleIncomingWifi(socket));
            String ip = WifiLink.localIp();
            runOnUiThread(() -> tvListenState.setText(ip == null
                    ? "蓝牙监听中…（Wi-Fi 未连网，仅蓝牙可用）\n对方选你就能传/续"
                    : "蓝牙+Wi-Fi 双通道监听中…\nWi-Fi 本机 IP: " + ip + "（连同一 Wi-Fi/热点即可被自动发现）"));
        } else {
            tvListenState.setText("监听中… 对方选你就能传/续");
        }
        Toast.makeText(this, "开始等待接收", Toast.LENGTH_SHORT).show();
    }

    private void stopListen() {
        if (acceptThread != null) { acceptThread.shutdown(); acceptThread = null; }
        if (wifiBeacon != null) { wifiBeacon.interrupt(); wifiBeacon = null; }
        if (wifiAccept != null) { wifiAccept.shutdown(); wifiAccept = null; }
        if (tvListenState != null) tvListenState.setText("未在监听");
    }

    private void handleIncomingWifi(java.net.Socket socket) {
        String peer = "?";
        try { peer = socket.getInetAddress().getHostAddress(); } catch (Exception ignored) {}
        final String peerIp = peer;
        runOnUiThread(() -> tvListenState.setText("Wi-Fi 正在接收 ← " + peerIp));
        try {
            PigLinkSession.receive(socket.getInputStream(), socket.getOutputStream(),
                    piglinkRoot, android.os.Build.MODEL, new PigLinkSession.Listener() {
                        public void onProgress(int done, int total, String pn) {
                            runOnUiThread(() -> tvListenState.setText(
                                    "Wi-Fi 接收中 ← " + pn + "  " + (total == 0 ? 100 : done * 100 / total) + "%"));
                        }
                        public void onDone(boolean ok, String message, File f) {
                            runOnUiThread(() -> {
                                tvListenState.setText(ok ? "接收完成 ✓ " + message : "校验失败: " + message);
                                refreshList();
                            });
                        }
                    });
        } catch (Exception e) {
            runOnUiThread(() -> tvListenState.setText("接收失败: " + e.getMessage()
                    + "（已收部分已保档，下次自动续）"));
        }
    }

    private void handleIncoming(BluetoothSocket socket, String peer) {
        runOnUiThread(() -> tvListenState.setText("正在接收 ← " + peer));
        try {
            PigLinkSession.receive(socket.getInputStream(), socket.getOutputStream(),
                    piglinkRoot, android.os.Build.MODEL, new PigLinkSession.Listener() {
                        public void onProgress(int done, int total, String pn) {
                            runOnUiThread(() -> tvListenState.setText(
                                    "接收中 ← " + pn + "  " + (total == 0 ? 100 : done * 100 / total) + "%"));
                        }
                        public void onDone(boolean ok, String message, File f) {
                            runOnUiThread(() -> {
                                tvListenState.setText(ok ? "接收完成 ✓ " + message : "校验失败: " + message);
                                refreshList();
                            });
                        }
                    });
        } catch (Exception e) {
            runOnUiThread(() -> tvListenState.setText("接收失败: " + e.getMessage()
                    + "（已收部分已保档，下次自动续）"));
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == 2) {
            if (BtLink.hasBtPermission(this)) startListen();
            else Toast.makeText(this, "蓝牙权限被拒", Toast.LENGTH_LONG).show();
        }
    }

    private static String human(long n) {
        if (n >= (1 << 30)) return String.format("%.1f GB", n / 1073741824.0);
        if (n >= (1 << 20)) return String.format("%.1f MB", n / 1048576.0);
        if (n >= (1 << 10)) return String.format("%.1f KB", n / 1024.0);
        return n + " B";
    }

    public static void startReceive(android.content.Context ctx) {
        ctx.startActivity(new android.content.Intent(ctx, PigLinkHistoryActivity.class));
    }
}
