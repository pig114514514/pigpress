package com.pigpress.core.format.pigchat;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** 标准 LEB128 varint（protobuf 同款）。v2 重写：旧实现的续位判断有瑕疵（仍可解码，仅冗余）。 */
public final class VarInt {
    private VarInt() {}

    public static void write(DataOutputStream out, long value) throws IOException {
        while ((value & ~0x7FL) != 0) {
            out.writeByte((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.writeByte((int) value);
    }

    public static long read(DataInputStream in) throws IOException {
        long result = 0;
        int shift = 0;
        while (true) {
            int b = in.readUnsignedByte();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
            if (shift > 63) throw new IOException("varint 过长（数据损坏）");
        }
    }
}
