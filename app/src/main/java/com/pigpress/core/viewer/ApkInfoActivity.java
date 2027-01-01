package com.pigpress.core.viewer;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * dev292d: APK 信息预览页（MT 对照——点 APK 先看详情再决定装不装）。
 * 展示：图标/应用名/版本、包名、安装包大小、签名状态(V1/V2/V3)、加固检测、
 * 目标/最低系统、已安装版本对比、数据目录、APK 路径、首次安装/最后更新、UID。
 * 底部：安装（系统安装器）+ 浏览（压缩包预览）。
 */
public class ApkInfoActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String path = getIntent().getStringExtra("path");
        if (path == null) { finish(); return; }
        File apk = new File(path);

        PackageManager pm = getPackageManager();
        PackageInfo pi = pm.getPackageArchiveInfo(path,
                PackageManager.GET_ACTIVITIES | PackageManager.GET_SIGNATURES);
        if (pi == null) {
            Toast.makeText(this, "无法解析该 APK（可能损坏）", Toast.LENGTH_LONG).show();
            finish(); return;
        }
        pi.applicationInfo.sourceDir = path;
        pi.applicationInfo.publicSourceDir = path;

        float dm = getResources().getDisplayMetrics().density;
        int pad = (int) (dm * 16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(0xFFF7F7F7);

        // ===== 头部：图标 + 应用名 + 版本 =====
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setLayoutParams(new LinearLayout.LayoutParams((int) (dm * 56), (int) (dm * 56)));
        try {
            Drawable d = pi.applicationInfo.loadIcon(pm);
            iv.setImageDrawable(d);
        } catch (Throwable t) {
            iv.setImageResource(android.R.drawable.sym_def_app_icon);
        }
        LinearLayout ht = new LinearLayout(this);
        ht.setOrientation(LinearLayout.VERTICAL);
        ht.setPadding((int) (dm * 14), 0, 0, 0);
        TextView tvName = new TextView(this);
        tvName.setTextSize(19);
        tvName.setTextColor(0xFF111111);
        String appName;
        try { appName = String.valueOf(pi.applicationInfo.loadLabel(pm)); }
        catch (Throwable t) { appName = new File(path).getName(); }
        tvName.setText(appName);
        TextView tvVer = new TextView(this);
        tvVer.setTextSize(13);
        tvVer.setTextColor(0xFF888888);
        tvVer.setText(pi.versionName + " (" + pi.versionCode + ")");
        ht.addView(tvName); ht.addView(tvVer);
        head.addView(iv); head.addView(ht);
        root.addView(head);

        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, (int) (dm * 10), 0, 0);
        root.addView(rows);

        // ===== 信息行 =====
        String pkg = pi.packageName;
        String installed = null;
        String dataDir1 = null, dataDir2 = null, apkPathInstalled = null;
        long firstInstall = 0, lastUpdate = 0;
        int uid = 0;
        try {
            PackageInfo ins = pm.getPackageInfo(pkg, 0);
            installed = ins.versionName + " (" + ins.versionCode + ")";
            dataDir1 = ins.applicationInfo.dataDir;
            apkPathInstalled = ins.applicationInfo.sourceDir;
            firstInstall = ins.firstInstallTime;
            lastUpdate = ins.lastUpdateTime;
            uid = ins.applicationInfo.uid;
        } catch (Throwable ignored) {}
        dataDir2 = "/storage/emulated/0/Android/data/" + pkg;
        String sdkMin, sdkTarget;
        try {
            sdkMin = "Android " + sdkName(pi.applicationInfo.minSdkVersion) + " (API " + pi.applicationInfo.minSdkVersion + ")";
            sdkTarget = "Android " + sdkName(pi.applicationInfo.targetSdkVersion) + " (API " + pi.applicationInfo.targetSdkVersion + ")";
        } catch (Throwable t) { sdkMin = sdkTarget = "?"; }

        addRow(rows, "包名", pkg, dm);
        addRow(rows, "安装包大小", humanSize(apk.length()), dm);
        addRow(rows, "签名状态", signingStatus(apk), dm);
        addRow(rows, "加固状态", hardened(apk) ? "检测到加固特征" : "未检测到加固", dm);
        addRow(rows, "目标系统", sdkTarget, dm);
        addRow(rows, "最低系统", sdkMin, dm);
        if (installed != null) {
            addRow(rows, "已安装", installed, dm);
            addRow(rows, "数据目录 1", dataDir1, dm);
            addRow(rows, "数据目录 2", dataDir2, dm);
            addRow(rows, "APK 路径", apkPathInstalled, dm);
            addRow(rows, "首次安装", fmtTime(firstInstall), dm);
            addRow(rows, "最后更新", fmtTime(lastUpdate), dm);
            addRow(rows, "UID", String.valueOf(uid), dm);
        } else {
            addRow(rows, "已安装", "未安装", dm);
        }

        ScrollView sv = new ScrollView(this);
        sv.addView(rows);
        root.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ===== 底部按钮 =====
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.END);
        Button btnBrowse = mkBtn("浏览", dm);
        btnBrowse.setOnClickListener(v -> {
            // dev292d: 路由回主界面压缩包预览（MT 的"查看"）
            try {
                Intent main = new Intent(this, com.pigpress.core.MainActivity.class);
                main.putExtra("peek_apk", path);
                main.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(main);
                finish();
            } catch (Throwable t) {
                Toast.makeText(this, "浏览失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        Button btnInstall = mkBtn("安装", dm);
        btnInstall.setOnClickListener(v -> {
            try {
                Uri uri = androidx.core.content.FileProvider.getUriForFile(this,
                        getPackageName() + ".fileprovider", apk);
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setDataAndType(uri, "application/vnd.android.package-archive");
                it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(it);
            } catch (Throwable t) {
                Toast.makeText(this, "安装失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        bar.addView(btnBrowse); bar.addView(btnInstall);
        root.addView(bar);
        setContentView(root);
    }

    private Button mkBtn(String label, float dm) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextColor(0xFF0A7AFF);
        b.setBackgroundColor(0);
        b.setPadding((int) (dm * 16), (int) (dm * 8), (int) (dm * 16), (int) (dm * 8));
        return b;
    }

    private void addRow(LinearLayout rows, String k, String v, float dm) {
        LinearLayout r = new LinearLayout(this);
        r.setPadding(0, (int) (dm * 8), 0, (int) (dm * 8));
        TextView tk = new TextView(this);
        tk.setText(k);
        tk.setTextSize(15);
        tk.setTextColor(0xFF111111);
        tk.setWidth((int) (dm * 110));
        TextView tv = new TextView(this);
        tv.setText(v == null || v.isEmpty() ? "—" : v);
        tv.setTextSize(14);
        tv.setTextColor(0xFF666666);
        tv.setMaxLines(2);
        r.addView(tk); r.addView(tv);
        rows.addView(r);
    }

    /** 签名状态：搜 APK Signing Block magic 判 V2/V3，META-INF *.RSA 判 V1 */
    private String signingStatus(File apk) {
        try (RandomAccessFile raf = new RandomAccessFile(apk, "r")) {
            long len = raf.length();
            // EOCD → 中央目录起点（简化：搜 EOCD 尾 22~65557 字节窗口）
            int win = (int) Math.min(len, 65557L);
            raf.seek(len - win);
            byte[] tail = new byte[win];
            raf.readFully(tail);
            // EOCD 签名 0x06054b50
            int eocd = -1;
            for (int i = tail.length - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i+1] == 0x4B && tail[i+2] == 0x05 && tail[i+3] == 0x06) { eocd = i; break; }
            }
            if (eocd < 0) return "?";
            int cdSize = (tail[eocd+16] & 0xFF) | (tail[eocd+17]&0xFF)<<8 | (tail[eocd+18]&0xFF)<<16 | (tail[eocd+19]&0xFF)<<24;
            int cdOff = (tail[eocd+20] & 0xFF) | (tail[eocd+21]&0xFF)<<8 | (tail[eocd+22]&0xFF)<<16 | (tail[eocd+23]&0xFF)<<24;
            long cdStart = len - win + cdOff;
            // Signing Block 在 CD 前（size 未知，扫 CD 前 1MB 窗口找 magic "APK Sig Block 42"）
            long from = Math.max(0, cdStart - 1048576);
            int w2 = (int) (cdStart - from);
            byte[] blk = new byte[w2];
            raf.seek(from);
            raf.readFully(blk);
            int magicIdx = indexOf(blk, "APK Sig Block 42".getBytes("UTF-8"));
            boolean v2 = false, v3 = false;
            if (magicIdx >= 0) {
                v2 = containsId(blk, 0x7109871a);   // v2 signature scheme block id
                v3 = containsId(blk, 0xf05ad262);   // v3 (proof of rotation)
                if (!v3) v3 = containsId(blk, 0x1b93ad61); // v3.1
            }
            boolean v1 = false;
            if (!v2 && !v3) {
                // META-INF/*.RSA|.DSA|.EC（JAR 签名）
                try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(apk)) {
                    java.util.Enumeration<?> e = zf.entries();
                    while (e.hasMoreElements()) {
                        String n = ((java.util.zip.ZipEntry) e.nextElement()).getName().toUpperCase();
                        if (n.startsWith("META-INF/") && (n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC"))) { v1 = true; break; }
                    }
                } catch (Throwable ignored) {}
            }
            StringBuilder sb = new StringBuilder();
            if (v1) sb.append("V1 ");
            if (v2) sb.append("V2 ");
            if (v3) sb.append("V3 ");
            return sb.length() == 0 ? "未签名" : sb.toString().trim();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 加固检测：lib/ 下已知加固 so 特征名 */
    private boolean hardened(File apk) {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(apk)) {
            java.util.Enumeration<?> e = zf.entries();
            String[] sigs = {"libjiagu", "libDexHelper", "libshell", "libexec", "libexecmain",
                    "libSecShell", "libtup", "libnesec", "libmobisec", "libprotectClass",
                    "libprotect", "libtprt", "liblegu", "libBugly", "libkwssgmain", "libkdp"};
            while (e.hasMoreElements()) {
                String n = ((java.util.zip.ZipEntry) e.nextElement()).getName();
                if (!n.startsWith("lib/")) continue;
                String low = n.toLowerCase();
                for (String s : sigs) if (low.contains(s.toLowerCase())) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i+j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** block id 在 Signing Block 里是 little-endian 4 字节长 + id 自身 4 字节，宽松搜索即可 */
    private static boolean containsId(byte[] blk, long id) {
        byte[] nb = {(byte) id, (byte) (id >> 8), (byte) (id >> 16), (byte) (id >> 24)};
        return indexOf(blk, nb) >= 0;
    }

    private static String sdkName(int api) {
        if (api >= 35) return "15"; if (api >= 34) return "14"; if (api >= 33) return "13";
        if (api >= 32) return "12L"; if (api >= 31) return "12"; if (api >= 30) return "11";
        if (api >= 29) return "10"; if (api >= 28) return "9"; if (api >= 27) return "8.1";
        if (api >= 26) return "8.0"; if (api >= 25) return "7.1"; if (api >= 24) return "7.0";
        if (api >= 23) return "6.0"; return String.valueOf(api);
    }

    private static String humanSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1048576) return String.format("%.2fK", b / 1024.0);
        if (b < 1073741824) return String.format("%.2fM", b / 1048576.0);
        return String.format("%.2fG", b / 1073741824.0);
    }

    private static String fmtTime(long ms) {
        if (ms <= 0) return "—";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                .format(new java.util.Date(ms));
    }
}
