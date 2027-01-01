package com.pigpress.core.engine;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import org.tukaani.xz.XZInputStream;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 算法库 Blob 管理器 — 模块化架构核心
 * <p>
 * 所有原生算法库（JNI .so + CLI 可执行文件）以 xz 压缩流存于 assets/blobs/，
 * 首次使用或后台预热时解压到 nativeLibraryDir（Android 10+ 唯一可 exec 的 App 目录）。
 * <p>
 * 版本戳机制：每个解出的文件配一个 .stamp 侧车文件记录 versionCode，
 * APK 升级后（系统会重建 nativeLibraryDir）自动全量重解，平时秒级命中缓存。
 */
public final class BlobManager {

    private static final String TAG = "BlobManager";
    private static final String BLOB_DIR = "blobs";
    private static final String STAMP_SUFFIX = ".stamp";
    private static final String TMP_SUFFIX = ".tmp";

    // v1.47.4: 懒加载池 — 预热跳过，首次使用时 ensure() 现场解压（"未启用算法=xz 储存"）
    // v1.47.21: 懒加载池收缩为纯 dlopen 型——CLI 执行类全部回填 jniLibs。
    // 物理原因：data 兜底目录禁止 exec（Android 10+），nativeLibraryDir 又只在
    // 安装时可写；CLI 工具必须经 jniLibs 由系统解压到可 exec 目录。
    // blobs 现存 9 件 = AV1/AVIF 媒体套件 + jni/cmix/zpaq（System.load 加载，无 exec 需求）。
    private static final String[] LAZY_BLOBS = {};

    /** 该 blob 是否属懒加载池（预热跳过，按需解压） */
    public static boolean isLazy(String name) {
        for (String s : LAZY_BLOBS) if (s.equals(name)) return true;
        return false;
    }

    /** assets/blobs 里是否存在该 blob（不看解压产物） */
    public static boolean hasBlob(String name) {
        Context ctx = sAppCtx;
        if (ctx == null) return false;
        try {
            for (String f : ctx.getAssets().list(BLOB_DIR)) {
                if (f.equals(name) || f.equals(name + ".xz")) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 目标路径（不触发解压，只算位置；供列表展示/外装包覆盖判断用） */
    public static File peek(String name) {
        Context ctx = sAppCtx;
        if (ctx == null) throw new IllegalStateException("BlobManager 未初始化");
        return new File(targetDir(ctx), name);
    }

    private static volatile Context sAppCtx;
    private static volatile long sVersionCode = -1;
    /** nativeLibraryDir 不可写（个别 ROM）时的兜底目录：dlopen 可用，exec 不可用 */
    private static volatile File sOverrideDir;
    private static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();

    private BlobManager() {}

    /**
     * 启动时注入 ApplicationContext，并开后台线程预热：
     * 解压全部 blob → 加载 JNI 库（依赖全部就位后再链）。
     */
    public static void init(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        final Context c = (app != null) ? app : ctx;
        synchronized (BlobManager.class) {
            if (sAppCtx != null) return;
            sAppCtx = c;
            // 每次冷启动重置降级状态：ROM 的 nativeLibraryDir 只读限制可能是暂时的
            // （曾因一次偶发失败永久卡在 data 兜底目录，导致 linker namespace 找不到依赖）
            sOverrideDir = null;
        }
        Thread t = new Thread(() -> {
            ensureAll();
            try {
                com.pigpress.core.media.NativeLib.load();
            } catch (Throwable e) {
                Log.w(TAG, "JNI 库加载失败: " + e);
            }
        }, "pigpress-blob-warmup");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 确保指定算法库已解压就位，返回绝对路径。
     * 线程安全：per-name 锁 + 双重检查。
     */
    public static File ensure(String name) {
        Context ctx = sAppCtx;
        if (ctx == null) throw new IllegalStateException("BlobManager 未初始化");
        long vc = versionCode(ctx);
        File dir = targetDir(ctx);
        File target = new File(dir, name);
        if (isValid(target, vc)) return target;

        Object lock = LOCKS.computeIfAbsent(name, k -> new Object());
        synchronized (lock) {
            if (isValid(target, vc)) return target;
            try {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File tmp = new File(dir, name + TMP_SUFFIX);
                extractAsset(ctx, name, tmp);
                if (target.exists()) target.delete();
                if (!tmp.renameTo(target)) throw new IOException("rename 失败: " + target);
                target.setReadable(true, false);
                target.setExecutable(true, false);
                writeStamp(dir, name, vc);
                Log.i(TAG, "已解压 " + name + " (" + (target.length() / 1024) + " KB)");
                return target;
            } catch (Throwable e) {
                if (sOverrideDir == null) {
                    // nativeLibraryDir 不可写 → 切 data 兜底目录重试一次（同线程重入锁安全）
                    Log.w(TAG, "nativeLibraryDir 不可写，切换 data 目录: " + e);
                    sOverrideDir = ctx.getDir("nativelib", Context.MODE_PRIVATE);
                    return ensure(name);
                }
                throw new IllegalStateException("算法库 " + name + " 解压失败: " + e, e);
            }
        }
    }

    /** 解压全部 blob（预热/JNI 加载前用），单文件失败不影响其余。
     *  v1.47.4: 懒加载池跳过（首次使用时现场解压，未启用算法保持 xz 储存态） */
    public static void ensureAll() {
        for (String n : blobNames()) {
            if (isLazy(n)) continue;
            try {
                ensure(n);
            } catch (Throwable e) {
                Log.w(TAG, "解压失败 " + n + ": " + e);
            }
        }
    }

    /** 是否就绪（不存在则现场解压） */
    public static boolean available(String name) {
        try {
            ensure(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 当前算法库所在目录（CliTool 的 LD_LIBRARY_PATH 用） */
    public static String libDir() {
        Context ctx = sAppCtx;
        if (ctx == null) return null;
        return targetDir(ctx).getAbsolutePath();
    }

    // ===== 内部 =====

    private static File targetDir(Context ctx) {
        if (sOverrideDir != null) return sOverrideDir;
        String dir = ctx.getApplicationInfo().nativeLibraryDir;
        return new File(dir != null ? dir : ".");
    }

    private static long versionCode(Context ctx) {
        if (sVersionCode >= 0) return sVersionCode;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            sVersionCode = (Build.VERSION.SDK_INT >= 28) ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Throwable t) {
            sVersionCode = 0;
        }
        return sVersionCode;
    }

    /**
     * 文件存在且版本戳匹配当前安装。
     * v1.47.14: 戳里追加产物长度指纹 —— 修"同 versionCode 换 blob 内容不重解"：
     * dev 包恒为 versionCode 151，按需池重编后 libavif 等换了符号集，旧产物滞留
     * data 兜底目录导致 dlopen 报 cannot locate symbol。内容变了必须重解。
     */
    private static boolean isValid(File target, long vc) {
        if (!target.isFile() || target.length() == 0) return false;
        File stamp = new File(target.getParentFile(), target.getName() + STAMP_SUFFIX);
        try {
            byte[] b = new byte[64];
            int n;
            try (FileInputStream fis = new FileInputStream(stamp)) {
                n = fis.read(b);
            }
            if (n <= 0) return false;
            String s = new String(b, 0, n).trim();
            int i = s.indexOf('|');
            if (i < 0) {
                // 旧格式纯 versionCode：判无效强制重解一次（老 stamp 无法证明内容没换过）
                return false;
            }
            return Long.parseLong(s.substring(0, i)) == vc
                && s.substring(i + 1).equals(String.valueOf(target.length()));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void writeStamp(File dir, String name, long vc) {
        // 指纹用解压后产物长度（此刻 target 已 rename 到位）；xz 内容变 → 产物长度几乎必变
        File target = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(new File(dir, name + STAMP_SUFFIX))) {
            fos.write((vc + "|" + target.length()).getBytes());
        } catch (Throwable ignored) {
        }
    }

    /** assets/blobs/xxx.xz → 解压落盘（tukaani XZ 自带 CRC 校验，损坏会抛异常） */
    private static void extractAsset(Context ctx, String name, File out) throws IOException {
        try (InputStream in = ctx.getAssets().open(BLOB_DIR + "/" + name + ".xz");
             XZInputStream xz = new XZInputStream(in);
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = xz.read(buf)) > 0) fos.write(buf, 0, n);
            fos.getFD().sync();
        }
    }

    /** assets/blobs/ 下的算法库清单 */
    public static List<String> blobNames() {
        List<String> names = new ArrayList<>();
        Context ctx = sAppCtx;
        if (ctx == null) return names;
        try {
            String[] files = ctx.getAssets().list(BLOB_DIR);
            if (files != null) {
                for (String f : files) {
                    if (f.endsWith(".xz")) names.add(f.substring(0, f.length() - 3));
                }
            }
        } catch (Throwable ignored) {
        }
        return names;
    }
}
