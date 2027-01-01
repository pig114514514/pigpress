package com.pigpress.core;

import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;

/**
 * 新手教学（首启引导）v1.46.0 — 用户钦定"第一次打开自动开教学"
 * 一页式：标题 + 4 张核心手势卡 + "开始使用"/"看完整指南"。
 * 标记 SP "onboarding_done"；设置页"重看新手教学"会清标记再进。
 */
public class OnboardingActivity extends AppCompatActivity {

    static final String SP_KEY = "onboarding_done";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SettingsActivity.applyTheme(this);
        // 从设置"重看"进来时清标记，正常首启流程则落标记（看完这页就算完成）
        boolean replay = getIntent().getBooleanExtra("replay", false);
        if (!replay) markDone();
        else markDone(); // 重看也算看过，回来不弹

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(resolveAttr(android.R.attr.colorBackground));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(32), pad, dp(24));
        scroll.addView(root);

        TextView logo = new TextView(this);
        logo.setText("🐷");
        logo.setTextSize(44);
        logo.setGravity(Gravity.CENTER);
        root.addView(logo);

        TextView title = new TextView(this);
        title.setText("第一次用 PigPress？");
        title.setTextSize(22);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(resolveAttr(android.R.attr.textColorPrimary));
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(8), 0, dp(2));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("记住下面几下，就上手了");
        sub.setTextSize(14);
        sub.setTextColor(resolveAttr(android.R.attr.textColorSecondary));
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, dp(14));
        root.addView(sub);

        card(root, "1️⃣  换视图", "顶栏 ⋮ 或工具条切换：列表长按多选 / 宫格手指滑选 / MT 双面板 + 矩形框选");
        card(root, "2️⃣  长按 = 菜单", "长按任意文件弹操作菜单：压缩、解压、转格式、校验和……多选后底部批量");
        card(root, "3️⃣  点压缩包 = 进去", "直接浏览压缩包内容，可只勾选部分文件解压");
        card(root, "4️⃣  想深入了解？", "设置里有完整使用指南：格式怎么挑、各算法档位内存、实测数据全都有");

        LinearLayout btnBox = new LinearLayout(this);
        btnBox.setOrientation(LinearLayout.HORIZONTAL);
        btnBox.setGravity(Gravity.CENTER);
        btnBox.setPadding(0, dp(18), 0, dp(8));
        root.addView(btnBox);

        TextView btnStart = pillButton("开始使用", true);
        btnStart.setOnClickListener(v -> finish());
        btnBox.addView(btnStart);

        TextView btnGuide = pillButton("看完整指南", false);
        btnGuide.setOnClickListener(v -> {
            startActivity(new android.content.Intent(this, GuideActivity.class));
            finish();
        });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-2, -2);
        glp.leftMargin = dp(12);
        btnGuide.setLayoutParams(glp);
        btnBox.addView(btnGuide);

        setContentView(scroll);
    }

    static void markDone(android.content.Context c) {
        c.getSharedPreferences(SettingsActivity.PREFS, 0).edit().putBoolean(SP_KEY, true).apply();
    }

    private void markDone() { markDone(this); }

    private View card(LinearLayout root, String head, String body) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(dp(14)));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        card.setLayoutParams(lp);

        TextView h = new TextView(this);
        h.setText(head);
        h.setTextSize(16);
        h.setTypeface(null, android.graphics.Typeface.BOLD);
        h.setTextColor(resolveAttr(android.R.attr.textColorPrimary));
        TextView b = new TextView(this);
        b.setText(body);
        b.setTextSize(14);
        b.setTextColor(resolveAttr(android.R.attr.textColorSecondary));
        b.setPadding(0, dp(4), 0, 0);
        card.addView(h); card.addView(b);
        root.addView(card);
        return card;
    }

    private TextView pillButton(String text, boolean primary) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(dp(24), dp(12), dp(24), dp(12));
        if (primary) {
            tv.setTextColor(0xFFFFFFFF);
            android.graphics.drawable.GradientDrawable gd =
                    new android.graphics.drawable.GradientDrawable();
            gd.setCornerRadius(dp(24));
            gd.setColor(0xFFE94560);   // accent_red
            tv.setBackground(gd);
        } else {
            tv.setTextColor(0xFFE94560);
            android.graphics.drawable.GradientDrawable gd =
                    new android.graphics.drawable.GradientDrawable();
            gd.setCornerRadius(dp(24));
            gd.setColor(0x1FE94560);
            tv.setBackground(gd);
        }
        return tv;
    }

    private android.graphics.drawable.GradientDrawable roundBg(int r) {
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setCornerRadius(r);
        gd.setColor(0x1F888888);
        return gd;
    }

    private int resolveAttr(int attr) {
        android.util.TypedValue tv = new android.util.TypedValue();
        getTheme().resolveAttribute(attr, tv, true);
        if (tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT
                && tv.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT) return tv.data;
        try {
            android.content.res.ColorStateList csl =
                    getResources().getColorStateList(tv.resourceId, getTheme());
            if (csl != null) return csl.getDefaultColor();
        } catch (Exception ignored) { }
        return 0xFF888888;
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
}
