package com.pigpress.core.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.LruCache;

/**
 * v1.47.47: MT 同款文件类型徽标 — 彩色圆角方块 + 白色后缀字（PDF/DOC/XLS…）。
 * 运行时生成 Bitmap + LruCache，零新增 drawable。命中不了徽标的类型走原 vector 图标。
 */
public final class FileTypeIcons {
    private FileTypeIcons() {}

    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(64) {
        @Override protected int sizeOf(String k, Bitmap v) { return v.getByteCount(); }
    };

    /** 分类色（取自 Material 500 系，暗色主题下也够亮） */
    private static int colorFor(String e) {
        switch (e) {
            case "pdf": return 0xFFE53935;
            case "doc": case "docx": case "odt": case "rtf": case "wps": return 0xFF1E88E5;
            case "xls": case "xlsx": case "ods": case "csv": return 0xFF43A047;
            case "ppt": case "pptx": case "odp": return 0xFFFB8C00;
            case "apk": case "apks": case "xapk": case "aab": return 0xFF2E7D32;
            case "exe": case "msi": case "dll": return 0xFF5E35B1;
            case "7z": case "zip": case "rar": case "tar": case "gz": case "bz2": case "xz":
            case "lz4": case "zst": case "zstd": case "lz": case "lzma": case "br":
            case "cab": case "iso": case "wim": case "dmg": case "epub":
                return 0xFFF4511E; // 压缩/镜像系 = 深橙
            case "java": case "kt": case "py": case "c": case "cpp": case "h": case "hpp":
            case "js": case "ts": case "html": case "css": case "xml": case "json":
            case "sh": case "sql": case "php": case "go": case "rs": case "yaml": case "yml":
            case "toml": case "ini": case "smali": return 0xFF00897B; // 代码系 = 青
            case "torrent": return 0xFF6D4C41;
            case "psd": case "ai": case "sketch": return 0xFF3949AB;
            case "db": case "sqlite": case "db3": return 0xFF6A1B9A;
            case "mobi": case "azw3": return 0xFF00ACC1;
            case "bin": case "dat": case "so": case "dex": case "jar": return 0xFF546E7A;
            default: return 0xFF607D8B;
        }
    }

    /** 返回徽标 Bitmap；null = 没专属徽标（调用方回退原图标）。 */
    public static Bitmap badge(Context ctx, String ext) {
        if (ext == null || ext.isEmpty()) return null;
        String e = ext.toLowerCase();
        if (e.startsWith("tar.")) e = "tar";
        if (e.length() > 5) e = e.substring(0, 5);
        String label = e.toUpperCase();
        Bitmap hit = CACHE.get(label);
        if (hit != null) return hit;

        float d = ctx.getResources().getDisplayMetrics().density;
        int size = Math.round(44 * d);
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        float r = size * 0.22f;
        p.setColor(colorFor(e));
        cv.drawRoundRect(new RectF(0, 0, size, size), r, r, p);
        // 底部渐深一条，模拟 MT 徽标的立体感
        p.setColor(Color.argb(40, 0, 0, 0));
        cv.drawRoundRect(new RectF(0, size * 0.62f, size, size), 0, 0, p);

        p.setColor(Color.WHITE);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        float ts = label.length() <= 3 ? size * 0.30f : size * 0.22f;
        p.setTextSize(ts);
        float tw = p.measureText(label);
        Paint.FontMetrics fm = p.getFontMetrics();
        float ty = size / 2f - (fm.ascent + fm.descent) / 2f;
        cv.drawText(label, (size - tw) / 2f, ty, p);

        CACHE.put(label, bmp);
        return bmp;
    }

    private static final LruCache<String, Bitmap> APP_CACHE = new LruCache<String, Bitmap>(48) {
        @Override protected int sizeOf(String k, Bitmap v) { return v.getByteCount(); }
    };

    /** dev265: Android/data 包名目录显示 App 图标（MT 同款，B 站用户反馈）。
     * 返回 null = 该名字不是已装包名（调用方回退原图标）。PackageManager 查询走独立缓存。 */
    public static Bitmap appIcon(Context ctx, String pkg) {
        if (pkg == null || !pkg.contains(".")) return null;
        if (pkg.length() < 3 || pkg.length() > 120) return null;
        Bitmap hit = APP_CACHE.get(pkg);
        if (hit != null) return hit;
        try {
            android.graphics.drawable.Drawable d = ctx.getPackageManager().getApplicationIcon(pkg);
            if (d == null) return null;
            int s = 128;
            Bitmap bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(bmp);
            d.setBounds(0, 0, s, s);
            d.draw(cv);
            APP_CACHE.put(pkg, bmp);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    private static final LruCache<String, Bitmap> APK_CACHE = new LruCache<String, Bitmap>(32) {
        @Override protected int sizeOf(String k, Bitmap v) { return v.getByteCount(); }
    };

    /**
     * dev289: APK 文件直接显示内嵌 App 图标（MT 同款，13 日报"apk 图标改成软件图标"）——
     * getPackageArchiveInfo 本地解析 zip 头拿包名 → loadIcon（sourceDir 必须指回文件路径）。
     * 失败返回 null，调用方退 APK 绿底徽标。缓存 key=path@size（防同名不同版本）。
     */
    public static Bitmap apkFileIcon(Context ctx, String path, long size) {
        if (path == null) return null;
        String key = path + "@" + size;
        Bitmap hit = APK_CACHE.get(key);
        if (hit != null) return hit;
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            android.content.pm.PackageInfo pi = pm.getPackageArchiveInfo(path, 0);
            if (pi == null || pi.applicationInfo == null) return null;
            pi.applicationInfo.sourceDir = path;
            pi.applicationInfo.publicSourceDir = path;
            android.graphics.drawable.Drawable d = pi.applicationInfo.loadIcon(pm);
            if (d == null) return null;
            int s = 128;
            Bitmap bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(bmp);
            d.setBounds(0, 0, s, s);
            d.draw(cv);
            APK_CACHE.put(key, bmp);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }
}
