package com.pigpress.core.format.pigchat;

import java.io.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PIGC（.pigchat）v2 —— 词典压缩 + 发送者游程 + 时间戳差分。
 * 布局：magic(PIGC) ver:short contacts:{varintLen+bytes}* msgCount:int reserved:int
 *       词典:{varintCount, each varintLen+bytes}
 *       消息（升序）：每段游程段首 (varint senderIdx, varint runLen)；
 *       每条: varint type, varint timeDelta, type==0 ? varint wordIdx : varintLen+bytes
 * 与 v1.1 修复版字节兼容；v1.0 的坏文件（读写错位产物）不兼容——本来就是坏数据。
 */
public final class PIGC {
    public static final int MAGIC = 0x50494743;

    private PIGC() {}

    public static void write(OutputStream os, ChatData data) throws IOException {
        DataOutputStream out = new DataOutputStream(os);
        List<Msg> ms = data.messages;

        // 词典：全部文本消息内容
        Map<String, Integer> dict = new LinkedHashMap<>();
        for (Msg m : ms) if (m.type == Msg.TYPE_TEXT) dict.putIfAbsent(m.content, 0);
        String[] words = dict.keySet().toArray(new String[0]);
        for (int i = 0; i < words.length; i++) dict.put(words[i], i);

        out.writeInt(MAGIC);
        out.writeShort(5);   // v5：消息流后跟媒体池（路径→字节，varintLen+bytes，可 0 条）；v4 头像后两条拍一拍后缀
        out.writeShort(2);   // 联系人固定：我 / 对方
        out.writeInt(ms.size());
        out.writeInt(0);

        writeLenStr(out, data.myName);
        writeLenStr(out, data.otherName);
        writeLenBytes(out, data.myAvatar);
        writeLenBytes(out, data.otherAvatar);
        writeLenStr(out, data.myPat == null ? "" : data.myPat);       // v4
        writeLenStr(out, data.otherPat == null ? "" : data.otherPat); // v4

        VarInt.write(out, words.length);   // v3.1: 原为 writeInt 与读侧 VarInt.read 不对齐（v2 起的暗病，写出的 PIGC 一读就炸）
        for (String w : words) writeLenStr(out, w);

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
            VarInt.write(out, m.type);
            VarInt.write(out, m.timestamp - lastTime);
            lastTime = m.timestamp;
            if (m.type == Msg.TYPE_TEXT) {
                VarInt.write(out, dict.get(m.content));
            } else {
                writeLenStr(out, m.content == null ? "" : m.content);
            }
        }

        // v5：媒体池——收集所有媒体消息的去重路径，字节随文件走
        java.util.LinkedHashMap<String, byte[]> pool = data.mediaPool == null
                ? new java.util.LinkedHashMap<>() : data.mediaPool;
        VarInt.write(out, pool.size());
        for (Map.Entry<String, byte[]> e : pool.entrySet()) {
            writeLenStr(out, e.getKey());
            writeLenBytes(out, e.getValue());
        }
        out.flush();
    }

    public static ChatData read(InputStream is) throws IOException {
        DataInputStream in = new DataInputStream(is);
        if (in.readInt() != MAGIC) throw new IOException("不是 PIGC 文件");
        int ver = in.readShort();
        int contactCount = in.readUnsignedShort();
        int msgCount = in.readInt();
        in.readInt(); // reserved

        List<String> contacts = new ArrayList<>();
        for (int i = 0; i < contactCount; i++) contacts.add(readLenStr(in));

        ChatData data = new ChatData();
        if (contacts.size() > 0) data.myName = contacts.get(0);
        if (contacts.size() > 1) data.otherName = contacts.get(1);
        if (ver >= 3) {
            data.myAvatar = readLenBytes(in);
            data.otherAvatar = readLenBytes(in);
        }
        if (ver >= 4) {
            data.myPat = readLenStr(in);
            data.otherPat = readLenStr(in);
        }

        int dictSize = (int) VarInt.read(in);
        String[] dict = new String[dictSize];
        for (int i = 0; i < dictSize; i++) dict[i] = readLenStr(in);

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
            m.type = (int) VarInt.read(in);
            m.timestamp = lastTime + VarInt.read(in);
            lastTime = m.timestamp;
            if (m.type == Msg.TYPE_TEXT) {
                int idx = (int) VarInt.read(in);
                if (idx < 0 || idx >= dictSize) throw new IOException("词典索引越界（文件损坏或为 v1.0 坏数据）");
                m.content = dict[idx];
            } else {
                m.content = readLenStr(in);
            }
            data.messages.add(m);
        }

        if (ver >= 5) {   // 媒体池
            int poolSize = (int) VarInt.read(in);
            for (int i = 0; i < poolSize; i++) {
                String path = readLenStr(in);
                byte[] b = readLenBytes(in);
                if (b != null) data.mediaPool.put(path, b);
            }
        }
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
    private static void writeLenStr(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes("UTF-8");
        VarInt.write(out, b.length);
        out.write(b);
    }
    private static String readLenStr(DataInputStream in) throws IOException {
        int len = (int) VarInt.read(in);
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, "UTF-8");
    }
}
