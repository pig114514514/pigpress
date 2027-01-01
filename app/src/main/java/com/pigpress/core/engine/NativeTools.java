package com.pigpress.core.engine;

import android.content.Context;

import java.io.File;

/**
 * 原生 CLI 工具定位器
 * <p>
 * CLI 压缩器（bzip3/lzip/zopfli/libdeflate）以 libpigpress_*.so 名义打包在 jniLibs，
 * 安装时由系统解压到 nativeLibraryDir —— 该目录天生允许 exec（apk_data_file），
 * 且安装时落盘不依赖运行时写入，对只读 lib 目录的 ROM（部分 OPPO/ColorOS）免疫。
 * 这是 ZArchiver / MT管理器 内置命令行工具的同款做法。
 * <p>
 * JNI 算法库走 BlobManager（assets/blobs xz 按需解压），见 NativeLib.load()。
 */
public final class NativeTools {

    private static volatile String sNativeLibDir;

    private NativeTools() {}

    /**
     * 在 Application/Activity 启动时注入 nativeLibraryDir（只需一次）
     * 同时启动 BlobManager 预热（后台解压 JNI 算法库）
     */
    public static void init(Context ctx) {
        if (ctx == null) return;
        if (sNativeLibDir == null) {
            try {
                String dir = ctx.getApplicationInfo().nativeLibraryDir;
                if (dir != null && !dir.isEmpty()) sNativeLibDir = dir;
            } catch (Throwable ignored) {
            }
        }
        BlobManager.init(ctx);
    }

    public static String nativeLibDir() {
        return sNativeLibDir;
    }

    /**
     * 工具可执行文件绝对路径，如 tool("bzip3") → …/lib/arm64/libpigpress_bzip3.so
     * v1.47.4: 懒加载池工具不在 jniLibs 时走 BlobManager 现场解压（未启用算法=xz 储存）。
     */
    public static String tool(String name) {
        String dir = sNativeLibDir == null ? "" : sNativeLibDir;
        // v1.46.1: cjxl/djxl 迁入 pigpack 体系（libpig_<id>.so）；其余工具仍走 libpigpress_*
        if ("cjxl".equals(name) || "djxl".equals(name))
            return ensureBlob(dir, "libpig_" + name + ".so");
        return ensureBlob(dir, "libpigpress_" + name + ".so");
    }

    /** v1.47.4: jniLibs 有就用；没有且 assets/blobs 有则现场解压（懒加载池） */
    private static String ensureBlob(String dir, String soName) {
        File f = new File(dir, soName);
        if (f.exists() && f.canExecute()) return f.getAbsolutePath();
        try {
            return BlobManager.ensure(soName).getAbsolutePath();
        } catch (Throwable t) {
            return f.getAbsolutePath(); // 老行为兜底（调用方自行处理文件不存在）
        }
    }

    /**
     * 工具是否已就绪且可执行
     */
    public static boolean available(String name) {
        try {
            File f = new File(tool(name));
            return f.exists() && f.canExecute();
        } catch (Throwable t) {
            return false;
        }
    }
}
