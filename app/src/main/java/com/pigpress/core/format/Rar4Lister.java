package com.pigpress.core.format;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * v1.47.55 RAR4 头解析器 (dev223)——替代 junrar 做列表：
 * MT 秒开的秘密是 seek 跳头不解流；junrar 对某些包顺序扫描/死循环（CloudMusic.rar 实锤）。
 * 这里照 RAR4 技术文档直接解析：Marker(7) + MainHead(0x73) + FileHead(0x74)*N + EndHead(0x7B)，
 * 每个块按 HEAD_SIZE(+PACK_SIZE) seek 跳块，绝不读数据区。
 * 加密头/解析失败返回空列表，调用方回落 arc CLI。
 */
public final class Rar4Lister {

    public static class Entry {
        public String name; public long size; public boolean dir; public long mtime;
        Entry(String n, long s, boolean d, long m) { name = n; size = s; dir = d; mtime = m; }
    }

    public static List<Entry> list(String path) {
        List<Entry> out = new ArrayList<>();
        StringBuilder dbg = new StringBuilder("[Rar4Lister] ");
        File f = new File(path);
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            byte[] marker = new byte[7];
            if (raf.read(marker) != 7) { log(dbg.append("短marker")); return out; }
            if (marker[0] != 'R' || marker[1] != 'a' || marker[2] != 'r'
                || marker[3] != '!' || marker[4] != 0x1A || marker[5] != 0x07
                || (marker[6] & 0xFF) != 0x00) { log(dbg.append("非RAR4 m6=").append(marker[6] & 0xFF)); return out; }
            long pos = 7;
            long len = f.length();
            int guard = 0;
            while (pos + 7 <= len && guard++ < 100000) {
                raf.seek(pos);
                byte[] h = new byte[7];
                if (raf.read(h) != 7) { log(dbg.append("eof pos=").append(pos)); break; }
                int type = h[2] & 0xFF;
                int flags = (h[3] & 0xFF) | (h[4] & 0xFF) << 8;
                int headSize = (h[5] & 0xFF) | (h[6] & 0xFF) << 8;
                if (headSize < 7) { log(dbg.append("小头 size=").append(headSize).append(" pos=").append(pos).append(" type=").append(String.format("%02X", type))); break; }
                if (type == 0x7B) { log(dbg.append("ENDARC n=").append(out.size())); break; }   // ENDARC
                boolean longBlock = (flags & 0x8000) != 0;
                long packSize = 0;
                byte[] body = new byte[headSize - 7];
                if (raf.read(body) != body.length) { log(dbg.append("body短 type=").append(String.format("%02X", type)).append(" pos=").append(pos)); break; }
                if (type == 0x74) {                               // FILE_HEAD
                    if (body.length < 25) { log(dbg.append("file头短 pos=").append(pos)); break; }
                    long packSize4 = u32(body, 0);
                    long unpSize = u32(body, 4);
                    long ftime = u32(body, 9);
                    int attr = (int) u32(body, 17);
                    int hi = 21;
                    if ((flags & 0x0100) != 0) hi += 8;           // HIGH sizes
                    if (hi + 2 > body.length) { log(dbg.append("hi越界 hi=").append(hi).append(" bodyLen=").append(body.length).append(" flags=").append(String.format("%04X", flags))); break; }
                    int nameLen = (body[hi] & 0xFF) | (body[hi + 1] & 0xFF) << 8;
                    int nameOff = hi + 2;
                    if ((flags & 0x0400) != 0) nameOff += 8;      // SALT
                    if (nameOff + nameLen > body.length) { log(dbg.append("name越界 nameOff=").append(nameOff).append(" nameLen=").append(nameLen).append(" bodyLen=").append(body.length).append(" flags=").append(String.format("%04X", flags)).append(" pack=").append(packSize4)); break; }
                    String name = new String(body, nameOff, nameLen,
                            (attr & 0x0400) != 0 || true ? "UTF-8" : "UTF-8"); // MT 对 UTF-8 名优先; GBK 名用户可在解压后改
                    boolean dir = (attr & 0xE0) == 0xE0 || name.endsWith("\\") || name.endsWith("/");
                    if (name.endsWith("\\") || name.endsWith("/"))
                        name = name.substring(0, name.length() - 1);
                    out.add(new Entry(name, unpSize, dir, dosTime(ftime)));
                    if (longBlock) packSize = packSize4;
                } else if (type != 0x73 && type != 0x7A && type != 0x78 && type != 0x79) {
                    // 未知块类型，防死循环保底退出
                    log(dbg.append("未知块 type=").append(String.format("%02X", type)).append(" pos=").append(pos).append(" flags=").append(String.format("%04X", flags)).append(" n=").append(out.size()));
                    break;
                }
                pos += headSize + (longBlock ? packSize : 0);
                if ((flags & 0x0001) != 0 && type == 0x74) { /* 续卷数据不在本文件，按本文件尾部处理 */ }
            }
        } catch (Throwable t) {
            log(dbg.append("异常 ").append(t.getClass().getSimpleName()).append(": ").append(t.getMessage()));
            return out; // 已解析的部分也返回（调用方判空回落）
        }
        if (out.isEmpty()) log(dbg.append("最终空"));
        return out;
    }

    /** dev292d: 诊断埋点——只写不抛，破 CloudMusic.rar 类疑难包用 */
    private static void log(StringBuilder msg) {
        try { com.pigpress.core.LogSession.write(msg.toString()); } catch (Throwable ignored) {}
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | (b[off+1] & 0xFFL) << 8 | (b[off+2] & 0xFFL) << 16 | (b[off+3] & 0xFFL) << 24;
    }

    /** RAR 的 DOS 时间 → epoch ms */
    private static long dosTime(long dt) {
        int sec = (int) ((dt & 0x1F) * 2);
        int min = (int) ((dt >> 5) & 0x3F);
        int hr  = (int) ((dt >> 11) & 0x1F);
        int day = (int) ((dt >> 16) & 0x1F);
        int mon = (int) ((dt >> 21) & 0x0F);
        int yr  = (int) (((dt >> 25) & 0x7F) + 1980);
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.clear();
        if (yr < 1980 || mon < 1 || mon > 12 || day < 1 || day > 31) return 0;
        c.set(yr, mon - 1, day, hr, min, sec);
        return c.getTimeInMillis();
    }
}
