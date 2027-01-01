package com.pigpress.core.engine;

import java.io.File;

/**
 * 解压期选项桥 — MainActivity/引擎从 "settings" prefs 装填，各 Handler 消费。
 * nameEncoding: 0=自动(UTF-8) 1=强制UTF-8 2=强制GBK
 * overwriteMode: 0=每次询问(退化为重命名) 1=直接覆盖 2=自动重命名 3=跳过
 */
public final class ExtractOptions {
    public static volatile int nameEncoding = 0;
    public static volatile int overwriteMode = 0;

    /** 解压密码（v1.33.0）：UI 层探测到加密包后弹框取得，Handler 消费。任务结束置回 null。
     *  注意 load() 不碰它 —— load 在 worker 里跑，会把 UI 层刚设的密码冲掉。 */
    public static volatile String password = null;

    private ExtractOptions() {}

    /** commons-compress 用的编码名 */
    public static String encodingName() {
        return nameEncoding == 2 ? "GBK" : "UTF-8";
    }

    /**
     * 按同名文件策略解析输出目标。
     * @return 目标文件；返回 null 表示跳过该条目
     */
    public static File resolveOutput(File candidate) {
        if (!candidate.exists() || overwriteMode == 1) return candidate;
        if (overwriteMode == 3) return null;
        // 0(询问→安全重命名) / 2(自动重命名)
        String name = candidate.getName();
        String base; String ext;
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        else { base = name; ext = ""; }
        File dir = candidate.getParentFile();
        for (int i = 1; i < 10000; i++) {
            File f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return null;
    }

    /** 从全局 prefs 装填（CompressEngine.extract 入口调用一次） */
    public static void load(android.content.Context ctx) {
        try {
            android.content.SharedPreferences sp =
                    ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
            nameEncoding = sp.getInt("name_encoding", 0);
            overwriteMode = sp.getInt("overwrite_mode", 0);
        } catch (Throwable ignored) { }
    }

    /** 是否需要暂存目录跑 CLI 解压（覆盖模式=直接解，其余模式先暂存再按策略合并） */
    public static boolean needStaging() {
        return overwriteMode != 1;
    }

    /** CLI 暂存目录 — 任何异常返回 null（调用方回退直解） */
    public static File stageDir() {
        try {
            android.content.Context ctx = com.pigpress.core.algo.PigpackManager.context();
            File d = new File(ctx.getCacheDir(), "cli_extract_" + System.nanoTime());
            if (d.mkdirs() || d.isDirectory()) return d;
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 把暂存目录按同名文件策略合并进目标目录（递归），完成后删除暂存目录。
     * CLI 引擎（unrar/arc/fsck）自身无法按策略写文件，先解到暂存区再走这里。
     */
    public static void mergeStaged(File staged, File target, ProgressCallback callback) {
        // v1.36.3 修复: dir 参数必须传 staged（遍历暂存区），此前误传 target（空输出目录）
        // → listFiles 空 → 静默零复制 → 删暂存 → 假成功（真机 2026-10-01 加密包空文件夹元凶）
        mergeTree(staged, staged, target, callback);
        deleteTree(staged);
    }

    private static void mergeTree(File stagedRoot, File dir, File target, ProgressCallback callback) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            String rel = stagedRoot.toPath().relativize(f.toPath()).toString()
                    .replace(File.separatorChar, '/');
            File dest = new File(target, rel);
            if (f.isDirectory()) {
                dest.mkdirs();
                mergeTree(stagedRoot, f, target, callback);
            } else {
                File t = resolveOutput(dest);
                if (t == null) {
                    callback.onLog("⏭ 跳过(同名): " + rel);
                    continue;
                }
                t.getParentFile().mkdirs();
                try (java.io.InputStream in = new java.io.FileInputStream(f);
                     java.io.OutputStream out = new java.io.FileOutputStream(t)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } catch (Throwable e) {
                    callback.onLog("⚠ 合并失败: " + rel + " (" + e.getMessage() + ")");
                    continue;
                }
                if (!t.equals(dest)) callback.onLog("✏ 重命名: " + rel + " → " + t.getName());
            }
        }
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteTree(x);
        f.delete();
    }
}
