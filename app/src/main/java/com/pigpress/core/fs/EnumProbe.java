package com.pigpress.core.fs;

/**
 * dev277: 三层枚举探针——定位 ColorOS 对 Android/data 的拦截层。
 * 层1=Java File.listFiles（调用方自测）; 层2=native libc opendir; 层3=直接 syscall 内联汇编。
 * MT 能进我们不能进——此探针判定拦截点在哪一层，决定后续打法。
 */
public class EnumProbe {
    static {
        try { System.loadLibrary("pig_probe"); } catch (Throwable ignored) {}
    }

    /** 返回层2+层3 的枚举结果文本（层1由 Java 调用方拼接） */
    public static native String nativeProbe(String path);

    public static boolean loaded() {
        try {
            nativeProbe("/proc/self");
            return true;
        } catch (Throwable t) { return false; }
    }
}
