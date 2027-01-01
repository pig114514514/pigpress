package com.pigpress.core.piglink;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * PigLink · Wi-Fi 局域网/热点通道（dev233）
 *
 * 与 BtLink 平级的传输介质层：接收端开 UDP 信标 + TCP 服务端口，
 * 发送端 UDP 广播自动发现对端（免输 IP），连上后复用同一套 PigLinkSession 续传协议。
 * 适用：两机连同一 Wi-Fi，或一台开热点另一台连热点。
 */
public final class WifiLink {

    public static final int PORT_TCP = 52666;   // 文件传输
    public static final int PORT_UDP = 52665;   // 发现信标
    private static final String PROBE = "PIGLINK_DISC";
    private static final String REPLY = "PIGLINK_OK:";

    private WifiLink() {}

    // ===== 发现 =====

    /** 广播探测，收集 2.5 秒内的应答。返回 "设备名(IP)" 列表（去重） */
    public static List<String> discover(Context ctx) {
        WifiManager.MulticastLock lock = multicastLock(ctx);
        List<String> found = new ArrayList<>();
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setBroadcast(true);
            sock.setSoTimeout(400);
            byte[] probe = PROBE.getBytes();
            long deadline = System.currentTimeMillis() + 2500;
            boolean sent = false;
            while (System.currentTimeMillis() < deadline) {
                if (!sent) {
                    for (InetAddress bc : broadcastAddresses()) {
                        try {
                            sock.send(new DatagramPacket(probe, probe.length, bc, PORT_UDP));
                        } catch (Exception ignored) {}
                    }
                    sent = true;
                }
                byte[] buf = new byte[128];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(pkt);
                    String msg = new String(buf, 0, pkt.getLength()).trim();
                    if (msg.startsWith(REPLY)) {
                        String entry = msg.substring(REPLY.length()) + " (" + pkt.getAddress().getHostAddress() + ")";
                        if (!found.contains(entry)) found.add(entry);
                    }
                } catch (SocketTimeoutException ignored) {}
            }
        } catch (Exception ignored) {
        } finally {
            if (lock != null) lock.release();
        }
        return found;
    }

    /** 一次性探测指定 IP（手输兜底） */
    public static boolean ping(String ip) {
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setSoTimeout(1500);
            byte[] probe = PROBE.getBytes();
            sock.send(new DatagramPacket(probe, probe.length, InetAddress.getByName(ip), PORT_UDP));
            byte[] buf = new byte[128];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            sock.receive(pkt);
            return new String(buf, 0, pkt.getLength()).startsWith(REPLY);
        } catch (Exception e) {
            return false;
        }
    }

    /** TCP 直连（手输 IP 兜底路径） */
    public static Socket connect(String ip) throws Exception {
        Socket s = new Socket();
        s.connect(new java.net.InetSocketAddress(ip, PORT_TCP), 8000);
        return s;
    }

    // ===== 接收端 =====

    public interface SocketHandler {
        void onSocket(Socket socket) throws Exception;
    }

    /** 信标应答线程（收到探测回 MODEL 名） */
    public static Thread startBeacon(String deviceName) {
        Thread t = new Thread(() -> {
            try (DatagramSocket sock = new DatagramSocket(PORT_UDP)) {
                sock.setSoTimeout(500);
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        byte[] buf = new byte[128];
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        sock.receive(pkt);
                        if (PROBE.equals(new String(buf, 0, pkt.getLength()).trim())) {
                            byte[] rep = (REPLY + deviceName).getBytes();
                            sock.send(new DatagramPacket(rep, rep.length,
                                    pkt.getAddress(), pkt.getPort()));
                        }
                    } catch (SocketTimeoutException ignored) {}
                }
            } catch (Exception ignored) {}
        }, "piglink-wifi-beacon");
        t.start();
        return t;
    }

    /** TCP 接收服务（单连接串行，同蓝牙语义） */
    public static WifiAccept accept(SocketHandler h) {
        WifiAccept a = new WifiAccept(h);
        a.start();
        return a;
    }

    public static final class WifiAccept extends Thread {
        private final SocketHandler h;
        private volatile ServerSocket server;

        WifiAccept(SocketHandler h) { this.h = h; }

        @Override public void run() {
            try (ServerSocket ss = new ServerSocket(PORT_TCP)) {
                server = ss;
                while (!Thread.currentThread().isInterrupted()) {
                    Socket s = ss.accept();
                    h.onSocket(s); // 单连接语义：处理完一轮后继续等
                }
            } catch (Exception ignored) {}
        }

        public void shutdown() {
            interrupt();
            try { if (server != null && !server.isClosed()) server.close(); } catch (Exception ignored) {}
        }
    }

    // ===== 工具 =====

    /** 本机 Wi-Fi IPv4（展示给用户做手输兜底） */
    public static String localIp() {
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface ni : ifs) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                if (name.contains("rmnet") || name.contains("ccmni")) continue; // 跳蜂窝
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a.isSiteLocalAddress() && a.getHostAddress().indexOf(':') < 0) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** 无 Wi-Fi（没连任何局域网）时提示用 */
    public static boolean hasLan() { return localIp() != null; }

    private static List<InetAddress> broadcastAddresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress bc = ia.getBroadcast();
                    if (bc != null) out.add(bc);
                }
            }
        } catch (Exception ignored) {}
        try {
            out.add(InetAddress.getByName("255.255.255.255")); // 兜底全网广播
        } catch (Exception ignored) {}
        return out;
    }

    private static WifiManager.MulticastLock multicastLock(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiManager.MulticastLock lock = wm.createMulticastLock("piglink");
            lock.setReferenceCounted(false);
            lock.acquire();
            return lock;
        } catch (Exception e) {
            return null;
        }
    }
}
