package com.pigpress.core;

import android.os.Bundle;
import android.text.Html;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内置指南阅读页 v1.42.0 — 三级导航（猪老板钦定模板）
 * 首页 3 张大类卡 → 章节按钮（数字序号）→ 内容页
 * 特例：第二章"格式图鉴"多一层分组页 → 点格式开【独立详情页】只看一个格式。
 * 数据源 assets/guide.md："# "=章，"## "=节（目录按钮），"### "=图鉴单格式。
 */
public class GuideActivity extends AppCompatActivity {

    // ── 导航状态 ──
    private static final int MODE_HOME = 0, MODE_CHAPTER = 1, MODE_FMT_GROUP = 2, MODE_PAGE = 3;
    private int mode = MODE_HOME;
    private int chapter = -1;
    private String pageTitle = "";   // 顶栏标题
    private String fmtAnchor = "";   // 当前单格式锚点

    // ── 数据 ──
    private static final String[] CHAPTER_SUB = {
            "", "一些软件使用层面可能遭遇的问题", "压缩格式介绍以及选择", "一大堆不知道应该怎么分类的指南内容"};
    private List<String> chapterMd = new ArrayList<>();      // [0]=首页导语, [1..3]=章
    private List<List<String[]>> chapterSections = new ArrayList<>(); // 每章 {标题, 正文}
    private Map<String, String> fmtPages = new LinkedHashMap<>();     // 图鉴: 锚点标题→单格式正文
    private List<String[]> fmtGroups = new ArrayList<>();             // {分组名, 按钮1·按钮2…文本}

    private LinearLayout tocBox;
    private TextView body;
    private ScrollView scroll;
    private TextView topTitle;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SettingsActivity.applyTheme(this);
        setContentView(R.layout.activity_guide);
        tocBox = findViewById(R.id.guide_toc_box);
        body = findViewById(R.id.guide_body);
        scroll = findViewById(R.id.guide_scroll);
        topTitle = findViewById(R.id.guide_topbar_title);
        parse(readAsset("guide.md"));
        findViewById(R.id.btn_guide_back).setOnClickListener(v -> onBack());
        showHome();
    }

    private void onBack() {
        switch (mode) {
            case MODE_CHAPTER: case MODE_FMT_GROUP: showHome(); break;
            case MODE_PAGE:
                if (fmtAnchor.isEmpty()) showChapter(chapter);   // 章节小节页 → 回章节
                else showFmtGroup();                             // 单格式页 → 回图鉴分组
                break;
            default: finish();
        }
    }

    // ────────────────────────── 数据解析 ──────────────────────────

    private void parse(String md) {
        // 按 "# " 切章（首个是首页导语）
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : md.split("\n", -1)) {
            if (line.startsWith("# ") && cur.length() > 0) { parts.add(cur.toString()); cur = new StringBuilder(); }
            cur.append(line).append('\n');
        }
        parts.add(cur.toString());
        for (int i = 0; i < Math.min(4, parts.size()); i++) chapterMd.add(parts.get(i));

        // 每章按 "## " 切节
        for (int c = 0; c < chapterMd.size(); c++) {
            List<String[]> secs = new ArrayList<>();
            String[] lines = chapterMd.get(c).split("\n", -1);
            StringBuilder secBody = new StringBuilder();
            String secTitle = null;
            for (String line : lines) {
                if (line.startsWith("## ")) {
                    if (secTitle != null) secs.add(new String[]{secTitle, secBody.toString()});
                    secTitle = line.substring(3).trim();
                    secBody = new StringBuilder();
                } else if (secTitle != null) secBody.append(line).append('\n');
            }
            if (secTitle != null) secs.add(new String[]{secTitle, secBody.toString()});
            chapterSections.add(secs);
        }

        // 图鉴（第二章第 1 节）：### 切单格式页 + 分组行提按钮
        if (chapterSections.size() > 2 && chapterSections.get(2).size() > 0) {
            String gazetteer = chapterSections.get(2).get(0)[1];
            for (String line : gazetteer.split("\n", -1)) {
                String t = line.trim();
                if (t.startsWith("📦") || t.startsWith("🌊") || t.startsWith("🎵")
                        || t.startsWith("🖼") || t.startsWith("💿")) {
                    fmtGroups.add(new String[]{t, ""});
                    // 组标题行内也可能直接带链接（音频/字体/镜像就是这种写法）
                    StringBuilder inl = new StringBuilder();
                    Matcher gm = GZ_LINK.matcher(t);
                    while (gm.find()) {
                        if (inl.length() > 0) inl.append(" · ");
                        inl.append("[").append(gm.group(1)).append("](#").append(gm.group(2)).append(")");
                    }
                    fmtGroups.get(fmtGroups.size() - 1)[1] = inl.toString();
                }
                else if (!fmtGroups.isEmpty() && t.startsWith("[")) fmtGroups.get(fmtGroups.size() - 1)[1] = t;
            }
            String[] fmtBlocks = gazetteer.split("\n### ", -1);
            for (int i = 1; i < fmtBlocks.length; i++) {
                int nl = fmtBlocks[i].indexOf('\n');
                String head = fmtBlocks[i].substring(0, nl).trim();
                String content = fmtBlocks[i].substring(nl + 1);
                fmtPages.put(head, content);
            }
        }
    }

    // ────────────────────────── 页面 ──────────────────────────

    private void showHome() {
        mode = MODE_HOME; chapter = -1; fmtAnchor = "";
        topTitle.setText("PigPress 使用指南");
        tocBox.removeAllViews();
        body.setVisibility(View.GONE);
        TextView intro = card("> " + chapterMd.get(0).replaceFirst("(?s)^# PigPress 使用指南\\s*", "").trim(), 13);
        intro.setPadding(dp(6), dp(6), dp(6), dp(10));
        tocBox.addView(intro);
        for (int i = 1; i < chapterMd.size() && i <= 3; i++) {
            final int idx = i;
            String title = chapterMd.get(i).split("\n", 2)[0].replaceFirst("^# ", "").trim();
            View card = bigCard(title, CHAPTER_SUB[i]);
            card.setOnClickListener(v -> showChapter(idx));
            tocBox.addView(card);
        }
        scroll.smoothScrollTo(0, 0);
    }

    private void showChapter(int c) {
        mode = MODE_CHAPTER; chapter = c; fmtAnchor = "";
        String title = chapterMd.get(c).split("\n", 2)[0].replaceFirst("^# ", "").trim();
        topTitle.setText(title);
        tocBox.removeAllViews();
        body.setVisibility(View.GONE);
        List<String[]> secs = chapterSections.get(c);
        for (int i = 0; i < secs.size(); i++) {
            final int si = i;
            String name = secs.get(i)[0];
            View btn = rowButton(numberLabel(name), name);
            btn.setOnClickListener(v -> {
                if (c == 2 && si == 0) showFmtGroup();     // 图鉴 → 分组页
                else showSection(c, si);
            });
            tocBox.addView(btn);
        }
        scroll.smoothScrollTo(0, 0);
    }

    private void showSection(int c, int si) {
        String[] sec = chapterSections.get(c).get(si);
        mode = MODE_PAGE; chapter = c; fmtAnchor = "";
        pageTitle = sec[0];
        topTitle.setText(pageTitle);
        tocBox.removeAllViews();
        body.setVisibility(View.VISIBLE);
        setPage(sec[1], null);
    }

    private void showFmtGroup() {
        mode = MODE_FMT_GROUP; fmtAnchor = "";
        topTitle.setText("格式图鉴 · 选一个看");
        tocBox.removeAllViews();
        body.setVisibility(View.GONE);
        for (final String[] g : fmtGroups) {
            if (g[1].isEmpty()) continue;
            TextView groupTitle = new TextView(this);
            // v1.45.10: 标题只留分组名——行内链接归下面按钮，别显示两遍
            String titleTxt = g[0].replaceAll("\\[([^\\]]+)\\]\\(#[^)]*\\)", "")
                                  .replaceAll("[·\\s]+$", "").trim();
            groupTitle.setText(Html.fromHtml(render("> " + titleTxt), Html.FROM_HTML_MODE_LEGACY));
            groupTitle.setTextSize(15);
            groupTitle.setTextColor(resolveColor(android.R.attr.textColorPrimary));
            groupTitle.setPadding(dp(6), dp(14), dp(6), dp(4));
            tocBox.addView(groupTitle);
            Matcher m = GZ_LINK.matcher(g[1]);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(dp(2), 0, dp(2), dp(2));
            int col = 0;
            LinearLayout col1 = new LinearLayout(this); col1.setOrientation(LinearLayout.VERTICAL); col1.setLayoutParams(rowWeight());
            LinearLayout col2 = new LinearLayout(this); col2.setOrientation(LinearLayout.VERTICAL); col2.setLayoutParams(rowWeight());
            row.addView(col1); row.addView(col2);
            while (m.find()) {
                final String label = m.group(1);
                final String anchor = m.group(2);
                View b = rowButton(label, null);
                b.setOnClickListener(v -> showFmtPage(anchor));
                (col++ % 2 == 0 ? col1 : col2).addView(b);
            }
            tocBox.addView(row);
        }
        scroll.smoothScrollTo(0, 0);
    }

    private LinearLayout.LayoutParams rowWeight() {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }

    private void showFmtPage(String anchor) {
        // 精确命中 → 单格式页（大小写不敏感，防"paq8"vs"PAQ8"错配）；未命中 → 走通用锚点定位
        String hit = null;
        for (String k : fmtPages.keySet())
            if (anchor.equalsIgnoreCase(k) || k.equalsIgnoreCase(anchor)) { hit = k; break; }
        if (hit != null) {
            mode = MODE_PAGE; fmtAnchor = hit;
            topTitle.setText(hit);
            tocBox.removeAllViews();
            body.setVisibility(View.VISIBLE);
            setPage(fmtPages.get(hit), null);
            scroll.smoothScrollTo(0, 0);
        } else {
            jumpAnchor(anchor);
        }
    }

    /** 渲染正文 + 锚点链接（页内 [x](#y) 点击改走导航） */
    private void setPage(String mdSrc, Runnable after) {
        CharSequence cs = Html.fromHtml(render(mdSrc), Html.FROM_HTML_MODE_LEGACY, guideImageGetter(), null);
        body.setText(cs);
        wireAnchorJumps();
        if (after != null) body.postDelayed(after, 300);
    }

    // ────────────────────────── 视图小件 ──────────────────────────

    /** 指南配图：从 assets 读，按屏宽缩放 */
    private Html.ImageGetter guideImageGetter() {
        return src -> {
            java.io.InputStream is = null;
            try {
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                is = getAssets().open(src);
                android.graphics.BitmapFactory.decodeStream(is, null, o);
                is.close();
                int targetW = getResources().getDisplayMetrics().widthPixels - dp(24);
                int sample = 1;
                while (o.outWidth / (sample * 2) >= targetW) sample *= 2;
                android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
                o2.inSampleSize = sample;
                is = getAssets().open(src);
                android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeStream(is, null, o2);
                if (bm == null) return null;
                if (bm.getWidth() > targetW) {
                    float sc = targetW / (float) bm.getWidth();
                    bm = android.graphics.Bitmap.createScaledBitmap(bm, targetW,
                            Math.round(bm.getHeight() * sc), true);
                }
                android.graphics.drawable.BitmapDrawable d =
                        new android.graphics.drawable.BitmapDrawable(getResources(), bm);
                d.setBounds(0, 0, bm.getWidth(), bm.getHeight());
                return d;
            } catch (Throwable t) {
                return null;
            } finally {
                try { if (is != null) is.close(); } catch (Throwable ignored) { }
            }
        };
    }


    /** 章节按钮标签：去掉"1. "式序号后由 rowButton 统一加圆号 chip */
    private String numberLabel(String secTitle) {
        return secTitle;
    }

    private View bigCard(String title, String subtitle) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawableCompat.bg(card, this, dp(16));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        card.setLayoutParams(lp);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(18);
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        tvTitle.setTextColor(resolveColor(android.R.attr.textColorPrimary));
        TextView tvSub = new TextView(this);
        tvSub.setText(subtitle);
        tvSub.setTextSize(13);
        tvSub.setTextColor(resolveColor(android.R.attr.textColorSecondary));
        card.addView(tvTitle);
        card.addView(tvSub);
        return card;
    }

    /** 目录按钮：左侧序号圆片 + 标题 */
    private View rowButton(String text, String rawTitle) {
        TextView tv = new TextView(this);
        String label = text;
        java.util.regex.Matcher nm = Pattern.compile("^(\\d+)\\.\\s*(.+)$").matcher(text);
        if (nm.find()) label = nm.group(1) + "  ·  " + nm.group(2);
        tv.setText(label);
        tv.setTextSize(15);
        tv.setTextColor(resolveColor(android.R.attr.textColorPrimary));
        GradientDrawableCompat.bg(tv, this, dp(12));
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView card(String text, float sizeSp) {
        TextView tv = new TextView(this);
        tv.setText(Html.fromHtml(render(text), Html.FROM_HTML_MODE_LEGACY));
        tv.setTextSize(sizeSp);
        tv.setTextColor(resolveColor(android.R.attr.textColorSecondary));
        GradientDrawableCompat.bg(tv, this, dp(12));
        return tv;
    }

    private int resolveColor(int attr) {
        android.util.TypedValue tv = new android.util.TypedValue();
        getTheme().resolveAttribute(attr, tv, true);
        // textColorPrimary 等解析出来是 ColorStateList 引用，不能直接当颜色用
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

    /** 小工具：圆角背景（独立静态类避免引入 res 文件） */
    private static final class GradientDrawableCompat {
        static void bg(View v, AppCompatActivity a, int radiusPx) {
            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
            gd.setCornerRadius(radiusPx);
            gd.setColor(0x1F888888);   // 半透明灰，深浅色主题都可读
            v.setBackground(gd);
        }
    }

    // ────────────────────────── 锚点跳转（沿用 v1.35 机制） ──────────────────────────

    private void wireAnchorJumps() {
        android.text.SpannableString sp = new android.text.SpannableString(body.getText());
        boolean hasAnchor = false;
        for (android.text.style.URLSpan u : sp.getSpans(0, sp.length(), android.text.style.URLSpan.class)) {
            String url = u.getURL();
            if (url == null) continue;
            if (url.startsWith("pigvideo://")) {
                // ▶ 演示视频：assets → 缓存 → 内置播放器
                hasAnchor = true;
                final String asset = url.substring("pigvideo://".length());
                final int st = sp.getSpanStart(u), en = sp.getSpanEnd(u);
                int fl = sp.getSpanFlags(u);
                sp.removeSpan(u);
                sp.setSpan(new android.text.style.ClickableSpan() {
                    @Override public void onClick(View widget) { playGuideVideo(asset); }
                    @Override public void updateDrawState(android.text.TextPaint ds) {
                        ds.setColor(resolveColor(android.R.attr.textColorHighlight)); ds.setUnderlineText(true); }
                }, st, en, fl);
                continue;
            }
            if (!url.startsWith("piganchor://")) continue;
            hasAnchor = true;
            final String title = url.substring("piganchor://".length());
            final int start = sp.getSpanStart(u), end = sp.getSpanEnd(u);
            int flags = sp.getSpanFlags(u);
            sp.removeSpan(u);
            sp.setSpan(new android.text.style.ClickableSpan() {
                @Override public void onClick(View widget) { jumpAnchor(title); }
                @Override public void updateDrawState(android.text.TextPaint ds) {
                    ds.setColor(0xFF0A84FF);
                    ds.setUnderlineText(false);
                }
            }, start, end, flags);
        }
        if (hasAnchor) {
            body.setText(sp);
            body.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        }
    }

    /** assets 视频复制到缓存后调内置播放器（assets 无法直接给 File 播放） */
    private void playGuideVideo(String assetPath) {
        Toast.makeText(this, "加载演示视频...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                String name = assetPath.substring(assetPath.lastIndexOf('/') + 1);
                java.io.File dst = new java.io.File(getCacheDir(), name);
                java.io.InputStream is = getAssets().open(assetPath);
                java.io.OutputStream os = new java.io.FileOutputStream(dst);
                byte[] buf = new byte[64 << 10];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                os.close(); is.close();
                runOnUiThread(() -> startActivity(new android.content.Intent(this,
                        com.pigpress.core.viewer.VideoPlayerActivity.class)
                        .putExtra("path", dst.getAbsolutePath())));
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(this, "视频加载失败: " + t, Toast.LENGTH_SHORT).show());
            }
        }, "guide-video").start();
    }

    /** 跨章锚点：先查图鉴单格式页，再全章搜；找到就导航过去
     *  v1.45.8: 图鉴大节（老页面）不再作为落点——用户钦定删除，格式一律走单格式页 */
    private void jumpAnchor(String title) {
        for (String k : fmtPages.keySet())
            if (title.equalsIgnoreCase(k) || k.equalsIgnoreCase(title)) { showFmtPage(k); return; }
        for (int c = 1; c < chapterSections.size(); c++) {
            for (int si = 0; si < chapterSections.get(c).size(); si++) {
                if (c == 2 && si == 0) continue;   // 老图鉴大节：禁落
                if (chapterSections.get(c).get(si)[1].contains(title) || chapterSections.get(c).get(si)[0].contains(title)) {
                    showSection(c, si);
                    final String t = title;
                    body.postDelayed(() -> scrollToTitle(t), 300);
                    return;
                }
            }
        }
    }

    private void scrollToTitle(String title) {
        String text = body.getText().toString();
        int idx = text.indexOf(title);
        if (idx < 0 || body.getLayout() == null) return;
        android.text.Layout layout = body.getLayout();
        int line = layout.getLineForOffset(idx);
        int y = layout.getLineTop(line);
        scroll.smoothScrollTo(0, Math.max(0, y - 24));
    }

    private String readAsset(String name) {
        try (InputStream is = getAssets().open(name);
             BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "指南文件加载失败：" + e.getMessage();
        }
    }

    // ────────────────────────── Markdown 渲染（沿用 v1.35） ──────────────────────────

    /** 极简 Markdown → HTML。逐行处理，跨行语法不支持。 */
    static String render(String md) {
        StringBuilder out = new StringBuilder();
        boolean inList = false;
        for (String raw : md.split("\n", -1)) {
            String line = raw.trim();
            boolean isLi = line.startsWith("- ");
            if (inList && !isLi) { out.append("</ul>"); inList = false; }
            if (isLi) {
                if (!inList) { out.append("<ul>"); inList = true; }
                out.append("<li>").append(inline(line.substring(2))).append("</li>");
                continue;
            }
            if (line.startsWith("### ")) out.append("<h3>").append(inline(line.substring(4))).append("</h3>");
            else { Matcher im = IMAGE.matcher(line);   // 同一个 Matcher：先 matches 再 group，别开两个
                if (im.matches()) out.append("<img src=\"").append(im.group(1)).append("\"/><br/>");
                else if (line.startsWith("## ")) out.append("<h2>").append(inline(line.substring(3))).append("</h2>");
                else if (line.startsWith("# ")) out.append("<h1>").append(inline(line.substring(2))).append("</h1>");
                else if (line.startsWith("> ")) out.append("<blockquote>").append(inline(line.substring(2))).append("</blockquote>");
                else if (line.equals("---") || line.equals("***")) out.append("<hr/>");
                else if (line.isEmpty()) out.append("<br/>");
                else out.append("<p>").append(inline(line)).append("</p>"); }
        }
        if (inList) out.append("</ul>");
        return out.toString();
    }

    /** 行内：**粗体**、`代码`、[目录链接](#锚点) */
    private static final java.util.regex.Pattern IMAGE =
            java.util.regex.Pattern.compile("^!\\[[^\\]]*\\]\\(([^)]+)\\)$");
    private static final java.util.regex.Pattern GZ_LINK =
            java.util.regex.Pattern.compile("\\[([^\\]]+)\\]\\(#([^)]+)\\)");
    static String inline(String s) {
        StringBuilder sb = new StringBuilder();
        // 视频链接 [text](pigvideo://assets路径) —— 半角括号
        Pattern vp = Pattern.compile("\\[([^\\]]+)\\]\\((pigvideo://[^)]+)\\)");
        Matcher vm = vp.matcher(s);
        StringBuilder vids = new StringBuilder();
        while (vm.find()) {
            vm.appendReplacement(vids, "<a href=\"" + Matcher.quoteReplacement(vm.group(2))
                    + "\">" + Matcher.quoteReplacement(vm.group(1)) + "</a>");
        }
        vm.appendTail(vids);
        s = vids.toString();
        Pattern lp = Pattern.compile("\\[([^\\]]+)\\]\\(#([^)]+)\\)");
        Matcher lm = lp.matcher(s);
        StringBuilder linked = new StringBuilder();
        while (lm.find()) {
            lm.appendReplacement(linked, "<a href=\"piganchor://" + Matcher.quoteReplacement(lm.group(2))
                    + "\">" + Matcher.quoteReplacement(lm.group(1)) + "</a>");
        }
        lm.appendTail(linked);
        s = linked.toString();

        Pattern p = Pattern.compile("(\\*\\*(.+?)\\*\\*|`(.+?)`)");
        Matcher m = p.matcher(s);
        while (m.find()) {
            if (m.group(2) != null)
                m.appendReplacement(sb, "<b>" + Matcher.quoteReplacement(m.group(2)) + "</b>");
            else
                m.appendReplacement(sb, "<tt>" + Matcher.quoteReplacement(m.group(3)) + "</tt>");
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
