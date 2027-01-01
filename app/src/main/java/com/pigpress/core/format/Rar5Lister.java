package com.pigpress.core.format;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * v1.47.43: RAR5 目录纯 Java 解析器（进程内，免 CLI 起进程——对齐 MT 速度）
 *
 * 只读头部不碰数据区，所以坏包/截断包也能列出已有条目。
 * 结构: 签名8B + [CRC32(4) | HeaderSize(vint) | Type(vint) | Flags(vint)
 *       | ExtraAreaSize(vint)? | DataSize(vint)? | 头体... | 头外数据区...]
 * 头体大小 = HeaderSize - 已读字段。下一块 = 本块起点 + 4 + HeaderSize + DataSize。
 *
 * 实测口径: 与 unrar 5.x 头布局对齐（含 extra 区时间戳解析）。
 */
public final class Rar5Lister {

    private static final byte[] SIG = {'R','a','r','!','\u001a',7,1,0};

    /** 条目 */
    public static final class Entry {
        public final String name;
        public final long size;
        public final boolean dir;
        public final long mtime;
        Entry(String n, long s, boolean d, long m) { name=n; size=s; dir=d; mtime=m; }
    }

    /** 是否 RAR5 签名 */
    public static boolean isRar5(String path) {
        try (InputStream in = new FileInputStream(path)) {
            byte[] b = new byte[8];
            return in.read(b) == 8 && java.util.Arrays.equals(b, SIG);
        } catch (Exception e) { return false; }
    }

    /**
     * 列出全部条目。解析中断（坏块/加密头）时返回已读到的部分——
     * 调用方以 isEmpty() 决定是否回落 CLI。
     * dev292h: 重写为 seek 逐块版——v1.47.43 原版把整个文件全量读进内存，
     * 156MB 包十几秒起步（CloudMusic.rar 实锤超时）；MT 同款思路是只读头。
     * 每块：seek 窗口解析 CRC+HeaderSize，再 seek 读 headerSize 全头体，data 区 seek 跳过。
     */
    public static List<Entry> list(String path) {
        List<Entry> out = new ArrayList<>();
        StringBuilder dbg = new StringBuilder("[Rar5] ");
        long t0 = java.lang.System.nanoTime() / 1000000L;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(path, "r")) {
            long len = raf.length();
            byte[] sig = new byte[8];
            raf.readFully(sig);
            if (!java.util.Arrays.equals(sig, SIG)) { log(dbg.append("非RAR5")); return out; }

            long pos = 8;
            int guard = 0;
            while (pos + 7 <= len && guard++ < 1000000) {
                int blockStartOff = (int) pos;
                try {
                    raf.seek(pos);
                    byte[] win = new byte[16];
                    int got = raf.read(win);
                    if (got < 8) { log(dbg.append("头窗口短 pos=").append(pos)); break; }
                    long hdrSize = vint(win, 4, got);
                    int hdrDigits = digits(win, 4, got);
                    if (hdrSize <= 0 || 4L + hdrDigits + hdrSize > len - pos || hdrSize > 1048576) {
                        log(dbg.append("hdrSize异常 ").append(hdrSize).append(" pos=").append(pos));
                        break;
                    }
                    byte[] head = new byte[(int) hdrSize];
                    raf.seek(pos + 4 + hdrDigits);
                    raf.readFully(head);
                    int bodyEnd = head.length;
                    int p = 0;
                    int type = (int) vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                    int flags = (int) vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                    long extraSize = 0, dataSize = 0;
                    if ((flags & 0x0001) != 0) { extraSize = vint(head, p, bodyEnd); p += digits(head, p, bodyEnd); }
                    if ((flags & 0x0002) != 0) { dataSize = vint(head, p, bodyEnd); p += digits(head, p, bodyEnd); }

                    if (type == 5) { log(dbg.append("END n=").append(out.size())); break; }   // EndOfArchive
                    if (type == 4) { log(dbg.append("加密头 n=").append(out.size())); break; } // 加密头：后面全是密文
                    if (type == 2) {                          // 文件头
                        int fileFlags = (int) vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                        long unpacked = vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                        long attrs = vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                        long mtime = 0;
                        if ((fileFlags & 0x0002) != 0) { mtime = le32(head, p) * 1000L; p += 4; }
                        if ((fileFlags & 0x0004) != 0) p += 4; // data crc
                        @SuppressWarnings("unused")
                        long compInfo = vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                        @SuppressWarnings("unused")
                        long hostOs = vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                        long nameLen = vint(head, p, bodyEnd); p += digits(head, p, bodyEnd);
                        if (nameLen <= 0 || p + nameLen > bodyEnd) {
                            log(dbg.append("name越界 nameLen=").append(nameLen).append(" p=").append(p).append(" bodyEnd=").append(bodyEnd));
                            break;
                        }
                        String name = new String(head, p, (int) nameLen,
                                java.nio.charset.StandardCharsets.UTF_8).replace('\\', '/');
                        if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
                        if (extraSize > 0 && (long) extraSize <= bodyEnd - p + 4096L) {
                            int exStart = bodyEnd - (int) extraSize;
                            if (exStart > 0) {
                                long t = parseExtraTime(head, exStart, bodyEnd);
                                if (t > 0) mtime = t;
                            }
                        }
                        out.add(new Entry(name,
                                (fileFlags & 0x0001) != 0 ? 0 : unpacked,
                                (fileFlags & 0x0001) != 0, mtime));
                    }
                    // 下一块：头 = 4(CRC)+hdrDigits+hdrSize，头外 data 区跳过
                    long next = pos + 4L + hdrDigits + hdrSize + ((flags & 0x0002) != 0 ? dataSize : 0);
                    if (next <= pos) { log(dbg.append("死循环防护")); break; }
                    pos = next;
                } catch (Throwable t) {
                    log(dbg.append("异常 ").append(t.getClass().getSimpleName()).append(" pos=").append(pos).append(" ").append(t.getMessage()));
                    break; // 坏块：交出已解析部分
                }
            }
        } catch (Throwable t) {
            log(dbg.append("外层异常 ").append(t.getClass().getSimpleName()).append(": ").append(t.getMessage()));
        }
        try { com.pigpress.core.LogSession.write(dbg.append(" list=").append(java.lang.System.nanoTime() / 1000000L - t0)
                .append("ms entries=").append(out.size()).toString()); } catch (Throwable ignored) {}
        return out;
    }

    /** dev292h: 诊断埋点——只写不抛 */
    private static void log(StringBuilder msg) {
        try { com.pigpress.core.LogSession.write(msg.toString()); }
        catch (Throwable ignored) {}
    }

    /** extra 区找时间记录（type=2 HTime）：unix 4B / windows FILETIME 8B */
    private static long parseExtraTime(byte[] d, int s, int e) {
        int p = s;
        while (p + 2 <= e) {
            long recSize = vint(d, p, e); p += digits(d, p, e);
            if (recSize <= 0 || p + recSize > e) break;
            int recEnd = p + (int) recSize;
            int type = (int) vint(d, p, recEnd); p += digits(d, p, recEnd);
            if (type == 2 && p < recEnd) {
                int tflags = (int) vint(d, p, recEnd); p += digits(d, p, recEnd);
                int ttype = (tflags >> 10) & 0x3;      // 0=mtime 1=ctime... 只取 mtime
                if (ttype == 0 && tflags == 0 && p + 4 <= recEnd) {  // unix 32bit
                    return le32(d, p) * 1000L;
                } else if (p + 8 <= recEnd) {                        // windows FILETIME
                    long ft = le64(d, p);
                    return ft / 10000L - 11644473600000L;            // 1601→1970
                }
            }
            p = recEnd;
        }
        return 0;
    }

    /** LEB128 vint，限制最多 maxDigits 字节；越界抛异常由外层兜 */
    private static long vint(byte[] d, int off, int end) {
        long v = 0; int shift = 0;
        for (int i = off; i < end && i < off + 10; i++) {
            v |= (long)(d[i] & 0x7F) << shift;
            if ((d[i] & 0x80) == 0) return v;
            shift += 7;
        }
        throw new IllegalArgumentException("vint overflow");
    }

    /** vint 从 off 起占几个字节（用于推进指针） */
    private static int digits(byte[] d, int off, int end) {
        for (int i = off; i < end && i < off + 10; i++)
            if ((d[i] & 0x80) == 0) return i - off + 1;
        throw new IllegalArgumentException("vint no end");
    }

    private static long le32(byte[] d, int off) {
        return (d[off] & 0xFFL) | (d[off+1] & 0xFFL) << 8 | (d[off+2] & 0xFFL) << 16 | (d[off+3] & 0xFFL) << 24;
    }
    private static long le64(byte[] d, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (d[off+i] & 0xFFL);
        return v;
    }
}
