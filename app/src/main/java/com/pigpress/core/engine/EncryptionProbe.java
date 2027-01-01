package com.pigpress.core.engine;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * 加密包探测器（v1.33.0）— 纯 Java 字节级解析，UI 线程调用也只花毫秒级。
 * <p>
 * 用途：解压入口先问"这包加密了吗"，加密 → 弹密码框 → 走 7zz 引擎。
 * <p>
 * ZIP：解析 End of Central Directory → 第一条 Central Directory 头的通用标志位 bit0
 *      （PKWARE 规范：bit0=加密，AES/ZipCrypto 皆置位，读列表无需密码所以探测必可行）。
 * 7z ：32 字节签名头 → NextHeader（kEncodedHeader=0x17 → 头加密，必加密包）；
 *      NextHeader 明文时扫描 7zAES 方法 ID {06 F1 07 01}（内容加密探测）。
 *      误报无害：密码给 7zz 但包未加密时 7zz 直接忽略。
 */
public final class EncryptionProbe {

    private EncryptionProbe() {}

    /** 探测归档是否加密。任何解析异常一律返回 false（宁可漏报走常规路径，不误弹框）。 */
    public static boolean isEncrypted(File f, boolean isZip) {
        try {
            return isZip ? isZipEncrypted(f) : is7zEncrypted(f);
        } catch (Throwable t) {
            return false;
        }
    }

    // ================= ZIP =================

    private static boolean isZipEncrypted(File f) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len < 22) return false;
            // EOCD 在文件尾部 ≤64KB+22 内：倒着找签名 50 4B 05 06
            int window = (int) Math.min(len, 65536 + 22);
            byte[] tail = new byte[window];
            raf.seek(len - window);
            raf.readFully(tail);
            int eocd = -1;
            for (int i = tail.length - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4B && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) return false;
            int entryCount = u16(tail, eocd + 10);          // EOCD+10: 该磁盘条目总数
            long cdOff = u32(tail, eocd + 16);              // EOCD+16: CD 起始偏移
            if (entryCount <= 0 || cdOff >= len) return false;
            // 读第一条 CD 头（46 字节起手）：PK0102 签名 + 通用标志在偏移 8
            byte[] cdh = new byte[46];
            raf.seek(cdOff);
            raf.readFully(cdh);
            if (cdh[0] != 0x50 || cdh[1] != 0x4B || cdh[2] != 0x01 || cdh[3] != 0x02) return false;
            return (u16(cdh, 8) & 0x0001) != 0;             // 通用标志 bit0 = 加密
        }
    }

    // ================= 7z =================

    /** 7zAES (7-Zip AES 加密器) 方法 ID，头内 kMethod 属性出现即内容加密 */
    private static final byte[] ID_7Z_AES = {0x06, (byte) 0xF1, 0x07, 0x01};

    private static boolean is7zEncrypted(File f) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len < 32 + 5) return false;
            byte[] sig = new byte[6];
            raf.readFully(sig);
            if (sig[0] != 0x37 || sig[1] != 0x7A || sig[2] != (byte) 0xBC
                    || sig[3] != (byte) 0xAF || sig[4] != 0x27 || sig[5] != 0x1C) {
                return false;                                // 不是 7z
            }
            raf.seek(12);                                    // 跳过版本(2)+头CRC(4)
            long nhOff = u64(raf);
            long nhSize = u64(raf);
            long nhStart = 32 + nhOff;
            if (nhStart < 32 || nhStart >= len || nhSize <= 0 || nhStart + nhSize > len) {
                return false;                                // 头参数不合理 → 交给常规路径报错
            }
            int sz = (int) Math.min(nhSize, 1 << 20);        // 头极大时也只扫 1MB
            byte[] head = new byte[sz];
            raf.seek(nhStart);
            raf.readFully(head);
            if ((head[0] & 0xFF) == 0x17) return true;       // kEncodedHeader → 头加密（-mhe=on）
            if ((head[0] & 0xFF) == 0x01) {                  // kHeader → 明文头，扫 AES 方法 ID
                outer:
                for (int i = 1; i + ID_7Z_AES.length <= head.length; i++) {
                    for (int j = 0; j < ID_7Z_AES.length; j++) {
                        if (head[i + j] != ID_7Z_AES[j]) continue outer;
                    }
                    return true;
                }
            }
            return false;
        }
    }

    // ================= 工具 =================

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static long u64(RandomAccessFile raf) throws IOException {
        byte[] b = new byte[8];
        raf.readFully(b);
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (b[i] & 0xFFL);
        return v;
    }
}
