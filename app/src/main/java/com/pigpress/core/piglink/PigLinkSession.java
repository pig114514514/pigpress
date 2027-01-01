package com.pigpress.core.piglink;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.BitSet;

/**
 * PigLink · 会话协议层（传输层无关：蓝牙 RFCOMM / 桌面管道皆可跑）
 *
 * 线协议（DataOutputStream，大端）：
 *   发→收 HELLO: magic "PL1" role=0, profileId(UTF), name(UTF), size(long), chunks(int), md5(UTF)
 *   收→发 READY: role=1, have位图(⌈chunks/8⌉ B), peerName(UTF)
 *   发→收 CHUNK: idx(int), payload(n B；尾块可短)
 *   发→收 FIN:   "FN"
 *   收→发 DONE:  ok(byte), md5(UTF)
 *   收→发 PROG:  侧带不做——进度由接收方 UI 自行统计，发送方由已发块数统计
 *
 * 断点续传：READY 位图对账 → 只发缺块。16K 块位图才 2KB，秒级。
 */
public final class PigLinkSession {

    static final boolean DBG = Boolean.getBoolean("piglink.debug");
    static void dbg(String m) { if (DBG) System.err.println("[PigLink] " + m); }

    public interface Listener {
        void onProgress(int doneCount, int totalChunks, String peerName);
        void onDone(boolean ok, String message, File outFile);
    }

    // ===== 发送方 =====
    public static void send(InputStream in, OutputStream out, TransferProfile p, File file,
                            String myName, Listener l) throws IOException {
        DataOutputStream dos = new DataOutputStream(out);
        DataInputStream dis = new DataInputStream(in);

        dos.write(new byte[]{'P', 'L', '1'});
        dos.writeByte(0);
        dos.writeUTF(p.profileId);
        dos.writeUTF(p.fileName);
        dos.writeLong(p.fileSize);
        dos.writeInt(p.totalChunks);
        dos.writeUTF(p.md5);
        dos.flush();
        dbg("send: HELLO 已发，等 READY");

        if (dis.readByte() != 1) throw new IOException("对端不是接收端");
        byte[] haveB = new byte[(p.totalChunks + 7) / 8];
        dis.readFully(haveB);
        String peerName = dis.readUTF();
        BitSet have = BitSet.valueOf(haveB);
        int already = have.cardinality();
        if (l != null) l.onProgress(already, p.totalChunks, peerName);

        dbg("send: READY 到手，开始喷块");
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] buf = new byte[p.blockSize];
            int sent = 0;
            for (int idx = 0; idx < p.totalChunks; idx++) {
                if (have.get(idx)) continue;
                long off = (long) idx * p.blockSize;
                int n = (int) Math.min(p.blockSize, p.fileSize - off);
                raf.seek(off);
                raf.readFully(buf, 0, n);
                dos.writeInt(idx);
                dos.write(buf, 0, n);
                sent++;
                if (l != null && sent % 32 == 0)
                    l.onProgress(already + sent, p.totalChunks, peerName);
            }
        }
        dbg("send: FIN 已发，等 DONE");
        dos.writeByte('F'); dos.writeByte('N');
        dos.flush();

        boolean ok = dis.readByte() == 1;
        String md5 = dis.readUTF();
        if (l != null) l.onDone(ok, ok ? "对端校验通过" : "对端校验失败", null);
        if (!ok) throw new IOException("对端 MD5 校验失败: " + md5);
    }

    // ===== 接收方 =====
    public static void receive(InputStream in, OutputStream out, File rootDir,
                               String peerName, Listener l) throws IOException {
        DataOutputStream dos = new DataOutputStream(out);
        DataInputStream dis = new DataInputStream(in);

        byte[] magic = new byte[3];
        dis.readFully(magic);
        if (magic[0] != 'P' || magic[1] != 'L' || magic[2] != '1') throw new IOException("协议魔数不对");
        if (dis.readByte() != 0) throw new IOException("对端不是发送端");

        TransferProfile adv = new TransferProfile();
        adv.profileId = dis.readUTF();
        adv.fileName = dis.readUTF();
        adv.fileSize = dis.readLong();
        adv.totalChunks = dis.readInt();
        adv.md5 = dis.readUTF();
        adv.blockSize = LtCoder.MIN_BLOCK;
        dbg("recv: HELLO 到手 id=" + adv.profileId + " chunks=" + adv.totalChunks);

        File dir = new File(rootDir, adv.profileId);
        TransferProfile p = findProfile(rootDir, adv.profileId);
        if (p != null && (p.totalChunks != adv.totalChunks || p.fileSize != adv.fileSize
                || p.blockSize != adv.blockSize)) {
            DropStore.wipe(dir); // 档案参数漂移：作废重收（续错档防线）
            p = null;
        }
        boolean isNew = p == null;
        p = p != null ? p : adv;
        p.state = TransferProfile.STATE_RECEIVING;
        p.peerName = peerName;
        p.lastActive = System.currentTimeMillis();
        if (isNew) p.created = p.lastActive;

        DropStore store = new DropStore(dir, p.blockSize, p.totalChunks);
        try {
            saveMeta(dir, p);

            dos.writeByte(1);
            byte[] bm = store.haveSet().toByteArray();
            byte[] bmFixed = new byte[(p.totalChunks + 7) / 8]; // BitSet 全空时 toByteArray 为 0 长，必须补齐定长
            System.arraycopy(bm, 0, bmFixed, 0, Math.min(bm.length, bmFixed.length));
            dos.write(bmFixed);
            dos.writeUTF(peerName); // 语义：回传自己的名字给对端显示
            dos.flush();
            dbg("recv: READY 已发，开始收块");

            byte[] buf = new byte[p.blockSize];
            int start = store.count();
            if (l != null) l.onProgress(start, p.totalChunks, peerName);
            int got = 0;

            readLoop:
            while (true) {
                int b = dis.read();
                if (b == 'F') {
                    dis.readByte(); // 'N'
                    break readLoop;
                }
                if (b < 0) throw new EOFException("对端断开");
                int idx = ((b << 24) | (dis.read() & 0xFF) << 16 | (dis.read() & 0xFF) << 8
                        | (dis.read() & 0xFF));
                long off = (long) idx * p.blockSize;
                int n = (int) Math.min(p.blockSize, p.fileSize - off);
                dis.readFully(buf, 0, n);
                if (!store.has(idx)) {
                    store.put(idx, buf);
                    got++;
                }
                if (got % 32 == 0 && got > 0) {
                    store.flush();
                    if (l != null) l.onProgress(store.count(), p.totalChunks, peerName);
                }
            }

            dbg("recv: 收到 FIN，已有 " + store.count() + "/" + p.totalChunks);
            // 收齐判定 + 拼装 + MD5 终验
            if (store.count() >= p.totalChunks) {
                File outFile = new File(dir.getParentFile(), p.profileId + ".out");
                assemble(store, p, outFile);
                String md5 = TransferProfile.md5Of(outFile);
                boolean ok = md5.equalsIgnoreCase(p.md5);
                dos.writeByte(ok ? 1 : 0);
                dos.writeUTF(md5);
                dos.flush();
                if (ok) {
                    File finalF = new File(rootDir, sanitize(p.fileName));
                    if (finalF.exists()) {
                        String base = finalF.getName().replaceAll("\\.[^.]*$", "");
                        String ext = finalF.getName().contains(".")
                                ? finalF.getName().substring(finalF.getName().lastIndexOf('.') + 1) : "";
                        File alt;
                        int i = 1;
                        do {
                            alt = new File(rootDir, base + "-" + (i++) + (ext.isEmpty() ? "" : "." + ext));
                        } while (alt.exists());
                        finalF = alt;
                    }
                    outFile.renameTo(finalF);
                    DropStore.wipe(dir);
                    p.state = TransferProfile.STATE_DONE;
                    p.lastActive = System.currentTimeMillis();
                    saveMeta(dir, p); // 留档（仅 meta，数据已清）
                    if (l != null) l.onDone(true, finalF.getName(), finalF);
                } else {
                    p.lastActive = System.currentTimeMillis();
                    saveMeta(dir, p);
                    if (l != null) l.onDone(false, "MD5 不符（疑似传输损坏），已保留水滴可重试", null);
                }
            } else {
                store.flush();
                p.lastActive = System.currentTimeMillis();
                saveMeta(dir, p);
                dos.writeByte(0);
                dos.writeUTF("incomplete");
                dos.flush();
                if (l != null) l.onDone(false,
                        "对端提前结束：已收 " + store.count() + "/" + p.totalChunks + "，下次接着续", null);
            }
        } catch (EOFException e) {
            store.flush();
            p.lastActive = System.currentTimeMillis();
            saveMeta(dir, p);
            if (l != null) l.onDone(false,
                    "连接中断：已收 " + store.count() + "/" + p.totalChunks + "，下次见面接着续", null);
        } finally {
            store.close();
        }
    }

    /** pack 位图数据 → 完整文件 */
    public static void assemble(DropStore store, TransferProfile p, File out) throws IOException {
        try (FileOutputStream fo = new FileOutputStream(out)) {
            byte[] buf = new byte[p.blockSize];
            for (int i = 0; i < p.totalChunks; i++) {
                store.get(i, buf);
                int n = (int) Math.min(p.blockSize, p.fileSize - (long) i * p.blockSize);
                fo.write(buf, 0, n);
            }
        }
    }

    private static String sanitize(String name) {
        String s = name.replaceAll("[/\\\\\u0000]", "_");
        if (s.startsWith(".")) s = "_" + s;
        return s.isEmpty() ? "file" : s;
    }

    private static TransferProfile findProfile(File root, String id) {
        for (TransferProfile q : TransferProfile.listAll(root)) if (id.equals(q.profileId)) return q;
        return null;
    }

    private static void saveMeta(File dir, TransferProfile p) throws IOException {
        dir.mkdirs(); // wipe 后留档场景：目录要重建
        try (FileOutputStream out = new FileOutputStream(new File(dir, "meta.json"))) {
            out.write(p.toJson().toString().getBytes("UTF-8"));
        }
    }
}
