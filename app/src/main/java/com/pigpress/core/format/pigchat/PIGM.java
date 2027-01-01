package com.pigpress.core.format.pigchat;

import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * PIGM（.pigm）v2 —— 压缩归档：与 PIGC 相同结构，去掉词典（内容原样 UTF-8），
 * 消息数用 int（v1 用 short 会 32767 溢出）。联系人带各自称呼。
 * 布局：magic ver:int msgCount:int reserved:int contacts:{shortLen+bytes}* 
 *       每段游程段首 (varint senderIdx, varint runLen)；每条: varint delta, varint type,
 *       varint contentLen+bytes, varint mediaLen+bytes(可 0)
 */
public final class PIGM {
    public static final int MAGIC = 0x5049474D;

    private PIGM() {}

    public static void write(OutputStream os, ChatData data) throws IOException {
        DataOutputStream out = new DataOutputStream(os);
        List<Msg> ms = data.messages;

        out.writeInt(MAGIC);
        out.writeInt(5);   // v5：消息流后跟媒体池（路径→字节，与 PIGC v5 对齐）
        out.writeInt(ms.size());
        out.writeInt(0);
        writeShortStr(out, data.myName);
        writeShortStr(out, data.otherName);
        writeLenBytes(out, data.myAvatar);
        writeLenBytes(out, data.otherAvatar);
        writeVarStr(out, data.myPat == null ? "" : data.myPat);       // v4
        writeVarStr(out, data.otherPat == null ? "" : data.otherPat); // v4

        // v5：媒体池（与 PIGC 对齐）
        java.util.LinkedHashMap<String, byte[]> pool = data.mediaPool == null
                ? new java.util.LinkedHashMap<>() : data.mediaPool;
        VarInt.write(out, pool.size());
        for (java.util.Map.Entry<String, byte[]> e : pool.entrySet()) {
            writeVarStr(out, e.getKey());
            writeLenBytes(out, e.getValue());
        }

        long lastTime = 0;
        for (int i = 0; i < ms.size(); i++) {
            Msg m = ms.get(i);
            boolean runStart = i == 0 || ms.get(i - 1).fromMe != m.fromMe;
            if (runStart) {
                int runLen = 1;
                for (int j = i + 1; j < ms.size() && ms.get(j).fromMe == m.fromMe; j++) runLen++;
                VarInt.write(out, m.fromMe ? 0 : 1);
                VarInt.write(out, runLen);
            }
            VarInt.write(out, m.timestamp - lastTime);
            lastTime = m.timestamp;
            VarInt.write(out, m.type);
            writeVarStr(out, m.content == null ? "" : m.content);
            writeVarStr(out, "");   // mediaFile 预留（v2 暂存空）
        }
        out.flush();
    }

    public static ChatData read(InputStream is) throws IOException {
        DataInputStream in = new DataInputStream(is);
        if (in.readInt() != MAGIC) throw new IOException("不是 PIGM 文件");
        int ver = in.readInt();
        int msgCount = in.readInt();
        in.readInt();

        ChatData data = new ChatData();
        data.myName = readShortStr(in);
        data.otherName = readShortStr(in);
        if (ver >= 3) {
            data.myAvatar = readLenBytes(in);
            data.otherAvatar = readLenBytes(in);
        }
        if (ver >= 4) {
            data.myPat = readVarStr(in);
            data.otherPat = readVarStr(in);
        }
        // v5 媒体池：与 write 顺序对齐——池在消息流之前（原版 read 写在消息后，写读错位，真机疑难根因）
        if (ver >= 5) {
            int poolSize = (int) VarInt.read(in);
            for (int i = 0; i < poolSize; i++) {
                String path = readVarStr(in);
                byte[] b = readLenBytes(in);
                if (b != null) data.mediaPool.put(path, b);
            }
        }

        int senderRun = 0;
        boolean fromMe = false;
        long lastTime = 0;
        for (int i = 0; i < msgCount; i++) {
            if (senderRun == 0) {
                int senderIdx = (int) VarInt.read(in);
                senderRun = (int) VarInt.read(in);
                fromMe = senderIdx == 0;
            }
            senderRun--;
            Msg m = new Msg();
            m.fromMe = fromMe;
            m.timestamp = lastTime + VarInt.read(in);
            lastTime = m.timestamp;
            m.type = (int) VarInt.read(in);
            m.content = readVarStr(in);
            readVarStr(in); // mediaFile
            data.messages.add(m);
        }

        // （v1.47.32 修复：媒体池读取已移至消息流之前，与 write 顺序对齐——原版错位是真机"拍一拍内容丢失/消息错乱"根因）
        return data;
    }

    private static void writeLenBytes(DataOutputStream out, byte[] b) throws IOException {
        VarInt.write(out, b == null ? 0 : b.length);
        if (b != null && b.length > 0) out.write(b);
    }
    private static byte[] readLenBytes(DataInputStream in) throws IOException {
        int len = (int) VarInt.read(in);
        if (len == 0) return null;
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }
    private static void writeShortStr(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes("UTF-8");
        out.writeShort(b.length);
        out.write(b);
    }
    private static String readShortStr(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, "UTF-8");
    }
    private static void writeVarStr(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes("UTF-8");
        VarInt.write(out, b.length);
        out.write(b);
    }
    private static String readVarStr(DataInputStream in) throws IOException {
        int len = (int) VarInt.read(in);
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, "UTF-8");
    }
}
