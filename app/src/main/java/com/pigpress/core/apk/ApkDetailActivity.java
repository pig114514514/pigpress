package com.pigpress.core.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ArrayAdapter;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK 详情页（dev261 阶段一：只读查看器）
 *
 * 法律定性：APK 编辑工具天生中性（软保条例 17 条学习研究豁免；apktool/jadx
 * 公开十几年；MT 管理器同形态在酷安公开售卖多年）。本页只读，不修改不重签。
 *
 * 布局（程序化构建，MT 式信息卡）：
 *   图标 + 应用名/包名/版本
 *   规格行（minSdk/targetSdk/debug/dex/类数/大小）
 *   [📜 Manifest] [🧬 类列表] 双按钮
 *   权限列表 + 组件统计
 */
public class ApkDetailActivity extends Activity {

    public static final String EXTRA_PATH = "path";

    private ApkInfoParser.ApkInfo info;
    private File apkFile;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        apkFile = new File(getIntent().getStringExtra(EXTRA_PATH));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF1E1E1E);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);
        setContentView(scroll);

        TextView loading = tv("⏳ 解析中 " + apkFile.getName() + " …", 15, 0xFFCCCCCC);
        root.addView(loading);

        new Thread(() -> {
            try {
                ApkInfoParser.ApkInfo i = ApkInfoParser.parse(apkFile);
                byte[] icon = readIcon(i.iconPath);
                ui.post(() -> { info = i; root.removeAllViews(); buildUi(root, i, icon); });
            } catch (Throwable t) {
                ui.post(() -> {
                    Toast.makeText(this, "解析失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                    finish();
                });
            }
        }, "apk-parse").start();
    }

    private void buildUi(LinearLayout root, ApkInfoParser.ApkInfo i, byte[] icon) {
        float dp = getResources().getDisplayMetrics().density;

        // ---- 头部：图标 + 名称区 ----
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        LinearLayout.LayoutParams ivp = new LinearLayout.LayoutParams((int) (72 * dp), (int) (72 * dp));
        ivp.rightMargin = (int) (14 * dp);
        iv.setLayoutParams(ivp);
        if (icon != null) iv.setImageBitmap(BitmapFactory.decodeByteArray(icon, 0, icon.length));
        else iv.setImageResource(android.R.drawable.sym_def_app_icon);
        head.addView(iv);
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        String label = (i.label != null && !i.label.isEmpty()) ? i.label : i.packageName;
        names.addView(tv(label, 20, 0xFFFFFFFF));
        names.addView(tv(i.packageName, 13, 0xFF9E9E9E));
        names.addView(tv("v" + i.versionName + "  (" + i.versionCode + ")", 14, 0xFF7EB8FF));
        head.addView(names);
        root.addView(head);

        root.addView(space(dp));

        // ---- 规格行 ----
        StringBuilder spec = new StringBuilder();
        spec.append("minSdk ").append(i.minSdk).append("   targetSdk ").append(i.targetSdk)
                .append("   ").append(i.debuggable ? "debuggable" : "release").append('\n');
        spec.append("Dex ×").append(i.dexFiles.size()).append("   类 ").append(i.classes.size())
                .append("   条目 ").append(i.entryCount).append('\n');
        spec.append("大小 ").append(humanSize(apkFile.length()));
        root.addView(tv(spec.toString(), 14, 0xFFCCCCCC, (int) (10 * dp)));

        root.addView(space(dp));

        // ---- 按钮行 ----
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.addView(btn("📜 Manifest", () -> showManifest(i)));
        btns.addView(btn("🧬 类列表", () -> showClasses(i)));
        root.addView(btns);

        root.addView(space(dp));

        // ---- 组件统计 ----
        root.addView(tv("组件", 15, 0xFF7EB8FF));
        root.addView(tv("Activity ×" + i.activities.size() + "   Service ×" + i.services.size()
                        + "   Receiver ×" + i.receivers.size() + "   Provider ×" + i.providers.size(),
                14, 0xFFCCCCCC, (int) (6 * dp)));

        // ---- 权限 ----
        root.addView(space(dp));
        root.addView(tv("权限 (" + i.permissions.size() + ")", 15, 0xFF7EB8FF));
        if (i.permissions.isEmpty()) {
            root.addView(tv("（未申请任何权限）", 13, 0xFF888888, (int) (6 * dp)));
        } else {
            StringBuilder ps = new StringBuilder();
            for (String p : i.permissions) ps.append("• ").append(p.replace("android.permission.", "")).append('\n');
            root.addView(tv(ps.toString().trim(), 13, 0xFFCCCCCC, (int) (6 * dp)));
        }
    }

    // ===================== Manifest 明文弹层 =====================

    private void showManifest(ApkInfoParser.ApkInfo i) {
        ScrollView sv = new ScrollView(this);
        TextView tvx = tv(i.manifestXml, 11, 0xFFDDDDDD, (int) (10 * getResources().getDisplayMetrics().density));
        tvx.setTypeface(android.graphics.Typeface.MONOSPACE);
        tvx.setTextIsSelectable(true);
        sv.addView(tvx);
        new AlertDialog.Builder(this)
                .setTitle("AndroidManifest.xml（AXML 明文）")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ===================== 类列表弹层（带过滤） =====================

    private void showClasses(ApkInfoParser.ApkInfo i) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        float dp = getResources().getDisplayMetrics().density;
        EditText filter = new EditText(this);
        filter.setHint("过滤类名（包名/类名片段）");
        filter.setTextSize(13);
        filter.setSingleLine();
        box.addView(filter, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                (int) (44 * dp)));

        List<String> all = new ArrayList<>(i.classes);
        List<String> shown = new ArrayList<>(all);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, shown);
        ListView lv = new ListView(this);
        lv.setAdapter(ad);
        box.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                (int) (420 * dp)));

        final AlertDialog[] dlg = new AlertDialog[1];
        filter.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                shown.clear();
                String q = s.toString().toLowerCase().trim();
                if (q.isEmpty()) shown.addAll(all);
                else for (String c : all) if (c.toLowerCase().contains(q)) shown.add(c);
                ad.notifyDataSetChanged();
                if (dlg[0] != null) dlg[0].setTitle("类列表 (" + shown.size() + "/" + all.size() + ")");
            }
        });

        dlg[0] = new AlertDialog.Builder(this)
                .setTitle("类列表 (" + all.size() + ")")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ===================== 杂项 =====================

    private byte[] readIcon(String path) {
        if (path == null) return null;
        try (ZipFile zf = new ZipFile(apkFile)) {
            ZipEntry e = zf.getEntry(path);
            if (e == null) return null;
            try (InputStream in = zf.getInputStream(e); ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
                byte[] b = new byte[8192]; int r;
                while ((r = in.read(b)) > 0) bo.write(b, 0, r);
                return bo.toByteArray();
            }
        } catch (Throwable t) { return null; }
    }

    private TextView tv(String s, float sizeSp, int color) { return tv(s, sizeSp, color, 0); }
    private TextView tv(String s, float sizeSp, int color, int padPx) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sizeSp); t.setTextColor(color);
        t.setPadding(padPx, padPx / 2, padPx, padPx / 2);
        return t;
    }
    private android.widget.Button btn(String s, Runnable r) {
        android.widget.Button b = new android.widget.Button(this);
        b.setText(s); b.setTextSize(14);
        b.setOnClickListener(v -> r.run());
        return b;
    }
    private android.view.View space(float dp) {
        android.view.View v = new android.view.View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, (int) (14 * dp)));
        return v;
    }
    private static String humanSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1048576) return String.format("%.1f KB", n / 1024.0);
        if (n < 1073741824) return String.format("%.1f MB", n / 1048576.0);
        return String.format("%.2f GB", n / 1073741824.0);
    }
}
