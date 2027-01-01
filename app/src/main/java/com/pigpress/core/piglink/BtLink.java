package com.pigpress.core.piglink;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;

import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * PigLink · 蓝牙 RFCOMM 传输层
 *
 * - 自定义 UUID，只跟装了 PigPress/PigChat/PigClip 的设备配对通信
 * - Android 12+ 需 BLUETOOTH_CONNECT 运行时授权；旧机型走静态权限
 * - 会话建立后把 socket 交给 PigLinkSession（协议层与传输层解耦）
 */
public final class BtLink {

    public static final UUID PIGLINK_UUID = UUID.fromString("7d3f9920-b08e-11f0-a1c2-535f4c6f6967");
    public static final String SERVICE_NAME = "PigLink";

    public interface SocketHandler {
        void onSocket(BluetoothSocket socket) throws IOException;
        void onError(String message);
    }

    private BtLink() {}

    // ===== 权限 =====

    public static boolean hasBtPermission(Context ctx) {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            return ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true; // 旧机型清单静态权限即可
    }

    public static String[] neededPermissions() {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_CONNECT,
                                Manifest.permission.BLUETOOTH_SCAN};
        }
        return new String[]{Manifest.permission.BLUETOOTH,
                            Manifest.permission.BLUETOOTH_ADMIN,
                            Manifest.permission.ACCESS_FINE_LOCATION};
    }

    public static BluetoothAdapter adapter() {
        return BluetoothAdapter.getDefaultAdapter();
    }

    // ===== 设备发现 =====

    /** 已配对设备（MVP 范围：不做 discovery 扫描，未配对的引导去系统设置配对） */
    public static List<BluetoothDevice> pairedDevices(Context ctx) {
        List<BluetoothDevice> out = new ArrayList<>();
        BluetoothAdapter ad = adapter();
        if (ad == null || !hasBtPermission(ctx)) return out;
        try {
            out.addAll(ad.getBondedDevices());
        } catch (SecurityException ignored) {}
        return out;
    }

    public static String deviceName(Context ctx, BluetoothDevice d) {
        try {
            String n = d.getName();
            if (n != null) return n;
        } catch (SecurityException ignored) {}
        return d.getAddress();
    }

    // ===== 连接 =====

    public static BluetoothSocket connect(Context ctx, BluetoothDevice d) throws IOException {
        try {
            return d.createRfcommSocketToServiceRecord(PIGLINK_UUID);
        } catch (SecurityException e) {
            throw new IOException("蓝牙权限未授予", e);
        }
    }

    // ===== 监听（接收方常驻）=====

    public static AcceptThread accept(Context ctx, SocketHandler h) {
        return new AcceptThread(h);
    }

    public static final class AcceptThread extends Thread {
        private final SocketHandler h;
        private volatile BluetoothServerSocket server;

        AcceptThread(SocketHandler h) {
            this.h = h;
            try {
                BluetoothAdapter ad = adapter();
                server = ad.listenUsingRfcommWithServiceRecord(SERVICE_NAME, PIGLINK_UUID);
            } catch (Exception e) {
                server = null;
                h.onError("监听失败: " + e.getMessage());
            }
        }

        @Override public void run() {
            while (server != null) {
                try {
                    BluetoothSocket s = server.accept();
                    h.onSocket(s); // 单连接语义：处理完一轮后继续等（MVP 串行）
                } catch (IOException e) {
                    if (server != null) h.onError("连接中断: " + e.getMessage());
                    break;
                }
            }
        }

        public void shutdown() {
            try { if (server != null) server.close(); } catch (IOException ignored) {}
            server = null;
        }
    }
}
