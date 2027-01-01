package com.pigpress.core.piglink;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;

/**
 * PigLink · 传输档案 + 记录管理（单一真源）
 *
 * 目录 files/piglink/<profileId>/：
 *   meta.json   档案头
 *   have.bin    块位图（哪些块已落盘）
 *   pack-NNN    块数据（64 块/包，定长偏移）
 *   out.dat     解出文件（收齐后从 pack 拼装；发送方场景无此文件）
 *
 * 保留策略（猪老板钦定 2026-10-31）：
 *   默认保留 30 天；总占用上限 500MB；超限先清"已完成"，进行中的不动。
 */
public final class TransferProfile {

    public static final int STATE_RECEIVING = 0; // 接收中
    public static final int STATE_SENDING   = 1; // 发出（记录用）
    public static final int STATE_DONE      = 2; // 已收到（校验通过）

    public static final long RETAIN_DAYS_DEFAULT = 30;
    public static final long CAP_BYTES_DEFAULT   = 500L << 20;

    public String profileId;   // 32 hex = md5(size|name|lastMod) 截断
    public String fileName;
    public long fileSize;
    public int blockSize;      // 定 64KB
    public int totalChunks;
    public String md5;         // 发送方算好随 HELLO 送达；接收方终验
    public int state;
    public long created, lastActive;
    public String peerName;    // 蓝牙对端名（配对设备）

    public static TransferProfile plan(File f) throws IOException {
        TransferProfile p = new TransferProfile();
        p.fileName = f.getName();
        p.fileSize = f.length();
        p.blockSize = LtCoder.MIN_BLOCK;
        p.totalChunks = (int) Math.max(1, (p.fileSize + p.blockSize - 1) / p.blockSize);
        p.md5 = md5Of(f);
        p.profileId = stableId(p.md5 + ":" + p.fileSize);
        return p;
    }

    public static String stableId(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public static String md5Of(File f) throws IOException {
        MessageDigest md;
        try { md = MessageDigest.getInstance("MD5"); } catch (Exception e) { throw new RuntimeException(e); }
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ===== JSON 持久化（org.json 与 CompressHistory 同款风格） =====
    public org.json.JSONObject toJson() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("id", profileId); o.put("name", fileName); o.put("size", fileSize);
            o.put("bs", blockSize); o.put("chunks", totalChunks);
            o.put("md5", md5 == null ? "" : md5);
            o.put("state", state);
            o.put("created", created); o.put("lastActive", lastActive);
            o.put("peer", peerName == null ? "" : peerName);
        } catch (Exception ignored) {}
        return o;
    }

    public static TransferProfile fromJson(org.json.JSONObject o) {
        TransferProfile p = new TransferProfile();
        p.profileId = o.optString("id");
        p.fileName = o.optString("name");
        p.fileSize = o.optLong("size");
        p.blockSize = o.optInt("bs", LtCoder.MIN_BLOCK);
        p.totalChunks = o.optInt("chunks", 1);
        p.md5 = o.optString("md5", "");
        p.state = o.optInt("state", STATE_RECEIVING);
        p.created = o.optLong("created");
        p.lastActive = o.optLong("lastActive");
        p.peerName = o.optString("peer", "");
        return p;
    }

    // ===== 记录管理（扫描 + 保留策略） =====
    public static java.util.List<TransferProfile> listAll(File root) {
        java.util.List<TransferProfile> out = new java.util.ArrayList<>();
        File[] ds = root.listFiles();
        if (ds == null) return out;
        for (File d : ds) {
            File meta = new File(d, "meta.json");
            if (!meta.isFile()) continue;
            try {
                byte[] all = readAll(meta);
                TransferProfile p = TransferProfile.fromJson(new org.json.JSONObject(new String(all, "UTF-8")));
                out.add(p);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static byte[] readAll(File f) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        }
        return bos.toByteArray();
    }

    /** 保留策略执行：返回本次清理释放的字节数。调用时机：新建传输前 + App 启动。 */
    public static long enforceRetention(File root, long retainDays, long capBytes) {
        long freed = 0;
        long now = System.currentTimeMillis();
        java.util.List<TransferProfile> all = listAll(root);
        // 1) 过期清（只清已完成）
        for (TransferProfile p : all) {
            if (p.state == STATE_DONE && p.lastActive > 0
                    && now - p.lastActive > retainDays * 86400000L) {
                freed += dirSize(new File(root, p.profileId));
                DropStore.wipe(new File(root, p.profileId));
            }
        }
        // 2) 总量超限：从最旧的已完成开始清
        all = listAll(root);
        long total = 0;
        for (TransferProfile p : all) total += dirSize(new File(root, p.profileId));
        if (total > capBytes) {
            java.util.Collections.sort(all, (a, b) -> Long.compare(a.lastActive, b.lastActive));
            for (TransferProfile p : all) {
                if (total <= capBytes) break;
                if (p.state == STATE_DONE) {
                    long sz = dirSize(new File(root, p.profileId));
                    DropStore.wipe(new File(root, p.profileId));
                    total -= sz; freed += sz;
                }
            }
        }
        return freed;
    }

    public static long dirSize(File d) {
        long s = 0;
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) s += f.length();
        return s;
    }

    // ===== UI 展示辅助 =====

    public String stateText(File root) {
        switch (state) {
            case STATE_DONE: return "已收到";
            case STATE_SENDING: return "已发出";
            default: return "接收中 " + progressPermill(root) / 10 + "%";
        }
    }

    public int progressPermill(File root) {
        int have = countHave(root, this);
        return totalChunks == 0 ? 1000 : Math.min(1000, have * 1000 / totalChunks);
    }

    public String lastActiveText() {
        if (lastActive <= 0) return "—";
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm");
        return f.format(new java.util.Date(lastActive));
    }

    /** have.bin 已置位数（root 可空，若 profileId 能定位） */
    public static int countHave(File root, TransferProfile p) {
        File hv = new File(new File(root, p.profileId), "have.bin");
        if (!hv.isFile()) return 0;
        try (FileInputStream in = new FileInputStream(hv)) {
            java.util.BitSet bs = java.util.BitSet.valueOf(readAll(hv));
            return bs.cardinality();
        } catch (Exception e) { return 0; }
    }

    /** 删除整条记录（数据 + 档案头） */
    public static void delete(File root, TransferProfile p) {
        DropStore.wipe(new File(root, p.profileId));
    }
}
