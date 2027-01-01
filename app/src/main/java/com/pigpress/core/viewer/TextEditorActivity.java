package com.pigpress.core.viewer;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.style.LineBackgroundSpan;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * v1.47.53 编辑器翻新 (dev212)——对齐 MT 编辑器：
 * - 顶栏：撤销/重做/保存/溢出菜单（字号±/自动换行/GBK 保存/重新加载）
 * - 状态条：文件名* · 行:列 · 字数 · 编码
 * - 行号栏（同步滚动+当前行高亮）+ 底部符号快捷条
 * - 查找/替换面板（上下一个/替换/全部）
 * - 自研撤销栈（快照上限 200），返回拦截保留
 */
public class TextEditorActivity extends Activity {

    public static final long MAX_EDIT_SIZE = 2L * 1024 * 1024;

    private File file;
    private EditText editor;
    private TextView tvState;
    private LineGutter gutter;
    private LinearLayout findPanel;
    private String findText = "";

    private Charset readCharset = StandardCharsets.UTF_8;
    private Charset saveCharset = StandardCharsets.UTF_8;   // dev215: 保存编码可指定
    // dev216: 语法高亮/补全/流畅模式
    private String lang;                 // 当前语言（null=不着色）
    private boolean highlightOn = true;
    private boolean completeOn = true;
    private boolean perfMode = false;    // 流畅模式=关高亮+关行号+关补全
    private final android.os.Handler ui = new android.os.Handler();
    private final java.util.Set<String> words = new java.util.HashSet<>();
    private android.widget.PopupWindow suggest;
    private int hlGen = 0;
    private boolean dirty = false;
    private float fontSize = 15f;
    private boolean wrap = true;

    // ── 撤销/重做栈（快照式）──
    private final Deque<String> undo = new ArrayDeque<>();
    private final Deque<String> redo = new ArrayDeque<>();
    private boolean muteUndo = false;
    private static final int MAX_HISTORY = 200;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        file = new File(getIntent().getStringExtra("path"));
        float d = getResources().getDisplayMetrics().density;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // ── 顶栏 ──
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding((int)(4*d), (int)(4*d), (int)(4*d), (int)(4*d));
        root.addView(top);

        // ── 状态条 ──
        tvState = new TextView(this);
        tvState.setTextSize(12);
        tvState.setSingleLine(true);
        tvState.setPadding((int)(10*d), (int)(4*d), (int)(10*d), (int)(4*d));
        tvState.setTextColor(isNight() ? 0xFFB9C4DE : 0xFF3A4A6B);
        android.graphics.drawable.GradientDrawable stBg = new android.graphics.drawable.GradientDrawable();
        stBg.setColor(isNight() ? 0xFF232A3D : 0xFFE7EDFB);
        stBg.setCornerRadius(10 * d);
        // 左右留 6dp 让圆角胶囊不贴边
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.setMargins((int)(6*d), (int)(2*d), (int)(6*d), (int)(2*d));
        tvState.setBackground(stBg);
        root.addView(tvState, stLp);

        // ── 编辑区（行号 + 编辑框）──
        LinearLayout editRow = new LinearLayout(this);
        editRow.setOrientation(LinearLayout.HORIZONTAL);
        gutter = new LineGutter(this);
        editRow.addView(gutter, new LinearLayout.LayoutParams((int)(40*d),
                ViewGroup.LayoutParams.MATCH_PARENT));

        editor = new ZebraEditText(this);
        editor.setGravity(Gravity.TOP);
        editor.setBackground(null);
        editor.setTextSize(fontSize);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setHorizontallyScrolling(!wrap);
        editor.setPadding((int)(8*d), (int)(4*d), (int)(8*d), (int)(8*d));
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int e) {}
            @Override public void onTextChanged(CharSequence s, int a, int bq, int af) {}
            @Override public void afterTextChanged(Editable s) {
                if (muteUndo) return;
                undo.push(s.toString());
                if (undo.size() > MAX_HISTORY) undo.removeLast();
                redo.clear();
                dirty = true;
                updateState();
                scheduleHighlight();
                scheduleComplete();
            }
        });
        editor.setOnClickListener(v -> updateState());
        editRow.addView(editor, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        root.addView(editRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        editor.getViewTreeObserver().addOnScrollChangedListener(
                () -> gutter.syncScroll(editor.getScrollY()));

        // ── 查找/替换面板（默认隐藏）──
        findPanel = buildFindPanel(d);
        findPanel.setVisibility(View.GONE);
        root.addView(findPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ── 符号快捷条 ──
        root.addView(buildSymbolBar(d), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        top.addView(mkBtn("↶", v -> doUndo(), d));
        top.addView(mkBtn("↷", v -> doRedo(), d));
        top.addView(mkBtn("🔍", v -> {
            findPanel.setVisibility(findPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        }, d));
        // dev264: 保存钮醒目化——圆角胶囊底色（设计稿要求"保存图标更醒目"）
        TextView saveBtn = mkBtn("💾", v -> save(false), d);
        android.graphics.drawable.GradientDrawable saveBg = new android.graphics.drawable.GradientDrawable();
        saveBg.setColor(isNight() ? 0xFF2A3450 : 0xFFD9E3FA);
        saveBg.setCornerRadius(12 * d);
        saveBtn.setBackground(saveBg);
        saveBtn.setPadding((int)(10*d), (int)(3*d), (int)(10*d), (int)(3*d));
        top.addView(saveBtn);
        TextView more = mkBtn("⋮", v -> showMenu(v), d);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = (int)(4 * d);
        top.addView(more, mlp);
        TextView title = new TextView(this);
        title.setText(file.getName() + (dirty ? " *" : ""));
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.START);
        title.setTextSize(14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        lang = Syntax.detect(file.getName());
        load();
        if (lang != null) hlRun.run();
        // 行列指示 300ms 轮询（无光标监听 API，这是最稳的土办法）
        editor.postDelayed(new Runnable() {
            @Override public void run() {
                updateState();
                editor.postDelayed(this, 300);
            }
        }, 300);
    }

    // ────────────── 顶栏构件 ──────────────

    private TextView mkBtn(String label, View.OnClickListener l, float d) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(20);
        b.setGravity(Gravity.CENTER);
        b.setPadding((int)(10*d), (int)(4*d), (int)(10*d), (int)(4*d));
        b.setOnClickListener(l);
        return b;
    }

    private void showMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        Menu m = pm.getMenu();
        m.add("转到指定行");
        m.add("另存为…");
        m.add("指定编码重新加载…");
        m.add("指定保存的编码…");
        m.add("换行符");
        m.add("统计");
        m.add(lang != null ? (highlightOn ? "语法高亮: 开" : "语法高亮: 关") : "语法高亮: 不支持此类型");
        m.add(completeOn ? "代码补全: 开" : "代码补全: 关");
        m.add(perfMode ? "流畅模式: 开" : "流畅模式: 关");
        m.add("字号 +");
        m.add("字号 −");
        m.add(wrap ? "切横向滚动" : "切自动换行");
        pm.setOnMenuItemClickListener(it -> {
            String t = it.getTitle().toString();
            switch (t) {
                case "字号 +": fontSize = Math.min(30f, fontSize + 1f); editor.setTextSize(fontSize); return true;
                case "字号 −": fontSize = Math.max(9f, fontSize - 1f); editor.setTextSize(fontSize); return true;
                case "切横向滚动": case "切自动换行": toggleWrap(); return true;
                case "转到指定行": gotoLineDialog(); return true;
                case "另存为…": saveAsDialog(); return true;
                case "指定编码重新加载…": pickCharset(true); return true;
                case "指定保存的编码…": pickCharset(false); return true;
                case "换行符": lineEndingInfo(); return true;
                case "统计": statsDialog(); return true;
                case "语法高亮: 开": case "语法高亮: 关":
                    highlightOn = !highlightOn; perfMode = !highlightOn ? true : perfMode;
                    if (!highlightOn) Syntax.clear(editor.getText()); else scheduleHighlight();
                    applyPerfMode(); return true;
                case "代码补全: 开": case "代码补全: 关":
                    completeOn = !completeOn;
                    if (!completeOn && suggest != null) suggest.dismiss();
                    Toast.makeText(this, completeOn ? "代码补全: 开" : "代码补全: 关", Toast.LENGTH_SHORT).show(); return true;
                case "流畅模式: 开": case "流畅模式: 关":
                    perfMode = !perfMode;
                    applyPerfMode(); return true;
            }
            return false;
        });
        pm.show();
    }

    /** dev215: MT 同款——转到指定行 */
    private void gotoLineDialog() {
        final android.widget.EditText in = new android.widget.EditText(this);
        in.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        new android.app.AlertDialog.Builder(this)
            .setTitle("转到指定行 (1-" + Math.max(1, countLines(editor.getText().toString())) + ")")
            .setView(in)
            .setPositiveButton("转到", (dl, w) -> {
                try {
                    int ln = Math.max(1, Integer.parseInt(in.getText().toString().trim()));
                    android.text.Layout lay = editor.getLayout();
                    if (lay != null && ln <= lay.getLineCount()) {
                        int off = lay.getLineStart(ln - 1);
                        editor.setSelection(off);
                        int y = lay.getLineTop(ln - 1);
                        editor.scrollTo(0, Math.max(0, y - editor.getHeight() / 3));
                        updateState();
                    } else Toast.makeText(this, "超出范围", Toast.LENGTH_SHORT).show();
                } catch (Exception e) { Toast.makeText(this, "无效行号", Toast.LENGTH_SHORT).show(); }
            })
            .setNegativeButton("取消", null).show();
    }

    /** dev215: MT 同款——另存为（同目录新文件名） */
    private void saveAsDialog() {
        final android.widget.EditText in = new android.widget.EditText(this);
        in.setText(file.getName());
        new android.app.AlertDialog.Builder(this)
            .setTitle("另存为（同目录）")
            .setView(in)
            .setPositiveButton("保存", (dl, w) -> {
                String n = in.getText().toString().trim();
                if (n.isEmpty()) return;
                File target = new File(file.getParentFile(), n);
                try {
                    try (FileOutputStream fo = new FileOutputStream(target)) {
                        fo.write(editor.getText().toString().getBytes(saveCharset));
                    }
                    file = target;
                    dirty = false;
                    undo.clear();
                    setTitle(file.getName());
                    updateState();
                    Toast.makeText(this, "已另存为 " + saveCharset.name(), Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(this, "另存失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton("取消", null).show();
    }

    private static final String[] CHARSETS = {
        "UTF-8", "GBK", "UTF-16LE", "UTF-16BE", "Big5", "Shift_JIS",
        "windows-1251", "windows-1252", "KOI8-R", "ISO-8859-1"
    };

    /** dev215: MT 同款——指定编码重新加载 / 指定保存的编码 */
    private void pickCharset(final boolean forLoad) {
        new android.app.AlertDialog.Builder(this)
            .setTitle(forLoad ? "指定编码重新加载" : "指定保存的编码")
            .setItems(CHARSETS, (dl, w) -> {
                Charset cs;
                try { cs = Charset.forName(CHARSETS[w]); }
                catch (Exception e) { Toast.makeText(this, "不支持的编码", Toast.LENGTH_SHORT).show(); return; }
                if (forLoad) {
                    if (dirty) undo.clear();
                    loadWith(cs);
                } else {
                    saveCharset = cs;
                    Toast.makeText(this, "将以 " + cs.name() + " 保存（下次保存生效）", Toast.LENGTH_SHORT).show();
                    updateState();
                }
            }).show();
    }

    /** dev215: 换行符检测与提示（MT 有换行符项；MVP 只读展示+一键转 LF） */
    private void lineEndingInfo() {
        String txt = editor.getText().toString();
        boolean hasCrlf = txt.contains("\r\n");
        new android.app.AlertDialog.Builder(this)
            .setTitle("换行符")
            .setMessage(hasCrlf ? "当前文件含 CRLF (\\r\\n) 换行符\n\n[转换为 LF] 把全部换行统一为 Unix 风格 \\n"
                                : "当前文件使用 LF (\\n) 换行符（Unix 风格）")
            .setPositiveButton(hasCrlf ? "转换为 LF" : "知道了", (dl, w) -> {
                if (hasCrlf) {
                    editor.setText(txt.replace("\r\n", "\n"));
                    dirty = true;
                    updateState();
                    Toast.makeText(this, "已转换为 LF", Toast.LENGTH_SHORT).show();
                }
            }).show();
    }

    /** dev215: MT 同款——统计 */
    private void statsDialog() {
        String txt = editor.getText().toString();
        int lines = countLines(txt);
        int nonspace = 0;
        for (int i = 0; i < txt.length(); i++) if (!Character.isWhitespace(txt.charAt(i))) nonspace++;
        int bytes;
        try { bytes = txt.getBytes(saveCharset).length; } catch (Exception e) { bytes = txt.getBytes().length; }
        new android.app.AlertDialog.Builder(this)
            .setTitle("统计")
            .setMessage("字符数: " + txt.length()
                + "\n非空白字符: " + nonspace
                + "\n行数: " + lines
                + "\n字节数(" + saveCharset.name() + "): " + bytes)
            .setPositiveButton("关闭", null).show();
    }

    /** dev216: 流畅模式 = 关高亮 + 藏行号 + 关补全（大文件不卡的核心） */
    private void applyPerfMode() {
        gutter.setVisibility(perfMode ? View.GONE : View.VISIBLE);
        if (perfMode) {
            highlightOn = false;
            completeOn = false;
            Syntax.clear(editor.getText());
            if (suggest != null) suggest.dismiss();
        }
        Toast.makeText(this, perfMode ? "流畅模式: 关闭高亮/行号/补全" : "流畅模式: 关（恢复特效）", Toast.LENGTH_SHORT).show();
    }

    private void scheduleHighlight() {
        if (!highlightOn || lang == null) return;
        final int g = ++hlGen;
        ui.removeCallbacks(hlRun);
        ui.postDelayed(hlRun, 350);
    }
    private final Runnable hlRun = new Runnable() { @Override public void run() {
        if (!highlightOn || lang == null) return;
        final String snap = editor.getText().toString();
        final int g = hlGen;
        new Thread(() -> {
            final java.util.List<Syntax.Span> spans = Syntax.analyze(snap, lang);
            ui.post(() -> {
                if (g == hlGen && highlightOn) Syntax.apply(editor.getText(), spans);
                words.clear();
                words.addAll(Syntax.wordSet(snap));
            });
        }).start();
    }};

    // ────────────── 代码补全（w: 文档词表前缀匹配）──────────────
    private String currentWordPrefix() {
        int p = editor.getSelectionStart();
        if (p < 0) return null;
        String t = editor.getText().toString();
        int s0 = p;
        while (s0 > 0 && Character.isJavaIdentifierPart(t.charAt(s0 - 1))) s0--;
        if (p - s0 < 2) return null;
        return t.substring(s0, p);
    }

    private void scheduleComplete() {
        if (!completeOn || lang == null) return;
        String prefix = currentWordPrefix();
        if (prefix == null) { if (suggest != null) suggest.dismiss(); return; }
        java.util.List<String> hits = new java.util.ArrayList<>();
        for (String w : words) {
            if (w.startsWith(prefix) && !w.equals(prefix)) { hits.add(w); if (hits.size() >= 8) break; }
        }
        if (hits.isEmpty()) { if (suggest != null) suggest.dismiss(); return; }
        android.text.Layout lay = editor.getLayout();
        if (lay == null) return;
        int off = editor.getSelectionStart();
        int line = lay.getLineForOffset(off);
        float x = lay.getPrimaryHorizontal(off);
        int y = lay.getLineTop(line) - editor.getScrollY();
        showSuggest(hits, prefix, (int) x, y);
    }

    private void showSuggest(final java.util.List<String> hits, final String prefix, int x, int y) {
        if (suggest != null) suggest.dismiss();
        float d = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setBackgroundColor(0xF0252525);
        box.setPadding((int)(4*d), 0, (int)(4*d), 0);
        for (final String w : hits) {
            android.widget.TextView tv = new android.widget.TextView(this);
            tv.setText(w);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(13);
            tv.setPadding((int)(8*d), (int)(6*d), (int)(8*d), (int)(6*d));
            tv.setOnClickListener(v -> {
                editor.getText().insert(editor.getSelectionStart(), w.substring(prefix.length()));
                if (suggest != null) suggest.dismiss();
            });
            box.addView(tv);
        }
        suggest = new android.widget.PopupWindow(box, (int)(180*d), android.view.ViewGroup.LayoutParams.WRAP_CONTENT, false);
        int[] loc = new int[2];
        editor.getLocationOnScreen(loc);
        int px = loc[0] + x;
        int py = loc[1] + y + editor.getLineHeight();
        android.view.WindowManager wm = (android.view.WindowManager) getSystemService(android.content.Context.WINDOW_SERVICE);
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        wm.getDefaultDisplay().getMetrics(dm);
        if (py > dm.heightPixels - 300) py -= (int)(280*d);
        try { suggest.showAtLocation(editor, Gravity.NO_GRAVITY, Math.min(px, dm.widthPixels - (int)(190*d)), py); }
        catch (Throwable ignored) {}
    }

    private static int countLines(String s) {
        if (s.isEmpty()) return 1;
        int n = 1;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
        return n;
    }

    private void toggleWrap() {
        wrap = !wrap;
        editor.setHorizontallyScrolling(!wrap);
        Toast.makeText(this, wrap ? "自动换行" : "横向滚动（不换行）", Toast.LENGTH_SHORT).show();
    }

    // ────────────── 撤销/重做 ──────────────

    private void doUndo() {
        if (undo.isEmpty()) return;
        if (undo.size() >= 2) { redo.push(undo.pop()); }
        muteUndo = true;
        editor.setText(undo.peek());
        editor.setSelection(editor.getText().length());
        muteUndo = false;
        dirty = true;
        updateState();
    }

    private void doRedo() {
        if (redo.isEmpty()) return;
        String t = redo.pop();
        undo.push(t);
        muteUndo = true;
        editor.setText(t);
        editor.setSelection(t.length());
        muteUndo = false;
        dirty = true;
        updateState();
    }

    // ────────────── 查找/替换 ──────────────

    private LinearLayout buildFindPanel(float d) {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackgroundColor(0xFFEEEEEE);
        p.setPadding((int)(6*d), (int)(4*d), (int)(6*d), (int)(4*d));

        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        EditText etFind = new EditText(this);
        etFind.setHint("查找");
        etFind.setTextSize(13);
        etFind.setSingleLine(true);
        r1.addView(etFind, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView next = mkBtn("↓", v -> {
            findText = etFind.getText().toString();
            findNext(true);
        }, d);
        TextView prev = mkBtn("↑", v -> {
            findText = etFind.getText().toString();
            findNext(false);
        }, d);
        TextView x = mkBtn("✕", v -> findPanel.setVisibility(View.GONE), d);
        r1.addView(next); r1.addView(prev); r1.addView(x);
        p.addView(r1);

        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        EditText etRep = new EditText(this);
        etRep.setHint("替换为");
        etRep.setTextSize(13);
        etRep.setSingleLine(true);
        r2.addView(etRep, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView rep = mkBtn("替换", v -> replaceOne(etFind.getText().toString(),
                etRep.getText().toString()), d);
        TextView repAll = mkBtn("全部", v -> replaceAll(etFind.getText().toString(),
                etRep.getText().toString()), d);
        r2.addView(rep); r2.addView(repAll);
        p.addView(r2);
        return p;
    }

    private void findNext(boolean down) {
        if (findText.isEmpty()) return;
        String all = editor.getText().toString();
        int pos = editor.getSelectionEnd();
        int idx;
        if (down) {
            int from = Math.min(pos, all.length());
            idx = all.indexOf(findText, from);
            if (idx < 0) idx = all.indexOf(findText); // 环绕
        } else {
            int from = Math.max(0, pos - 1);
            idx = all.lastIndexOf(findText, from);
            if (idx < 0) idx = all.lastIndexOf(findText);
        }
        if (idx < 0) { Toast.makeText(this, "没找到: " + findText, Toast.LENGTH_SHORT).show(); return; }
        editor.requestFocus();
        editor.setSelection(idx, idx + findText.length());
    }

    private void replaceOne(String find, String rep) {
        if (find.isEmpty() || editor.getSelectionStart() == editor.getSelectionEnd()) { findNext(true); return; }
        int s = editor.getSelectionStart(), e = editor.getSelectionEnd();
        if (editor.getText().toString().substring(s, e).equals(find)) {
            editor.getText().replace(Math.min(s, e), Math.max(s, e), rep);
        }
        findNext(true);
    }

    private void replaceAll(String find, String rep) {
        if (find.isEmpty()) return;
        String all = editor.getText().toString();
        String nw = all.replace(find, rep);
        if (!nw.equals(all)) {
            editor.setText(nw);
            Toast.makeText(this, "已替换 " + (all.length() - nw.length()) / Math.max(1, find.length()) + " 处", Toast.LENGTH_SHORT).show();
        } else Toast.makeText(this, "没找到: " + find, Toast.LENGTH_SHORT).show();
    }

    // ────────────── 符号快捷条 ──────────────

    private HorizontalScrollView buildSymbolBar(float d) {
        HorizontalScrollView hv = new HorizontalScrollView(this);
        hv.setHorizontalScrollBarEnabled(false);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        String[] syms = {"→", "/", "+", "-", "*", "=", "<", ">", ":", ";", "|", "#", "(", ")", "[", "]", "{", "}", "\"", "'"};
        for (String s : syms) {
            TextView b = new TextView(this);
            b.setText(s);
            b.setTextSize(17);
            b.setTypeface(Typeface.MONOSPACE);
            b.setGravity(Gravity.CENTER);
            b.setPadding((int)(10*d), (int)(2*d), (int)(10*d), (int)(2*d));
            // dev264: 符号键圆角底色（设计稿"圆角按键"方向，但保持轻量不造全键盘）
            android.graphics.drawable.GradientDrawable chip = new android.graphics.drawable.GradientDrawable();
            chip.setColor(isNight() ? 0x1AFFFFFF : 0x0F334B77);
            chip.setCornerRadius(8 * d);
            b.setBackground(chip);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bp.setMargins((int)(3*d), 0, (int)(3*d), 0);
            b.setOnClickListener(v -> insertSym(s));
            bar.addView(b, bp);
        }
        hv.addView(bar);
        return hv;
    }

    private void insertSym(String s) {
        int p = editor.getSelectionStart();
        editor.getText().insert(Math.max(0, p), s);
    }

    // ────────────── 读盘/存盘 ──────────────

    private void load() { loadWith(null); }

    /** dev215: 指定编码重载（cs=null 时自动检测） */
    private void loadWith(Charset forced) {
        try {
            long len = file.length();
            if (len > MAX_EDIT_SIZE) {
                editor.setText("(文件超过 2MB，只读预览不可编辑)");
                editor.setEnabled(false);
                dirty = false;
                updateState();
                return;
            }
            byte[] raw = new byte[(int) len];
            try (FileInputStream fi = new FileInputStream(file)) { fi.read(raw); }
            String txt;
            if (forced != null) {
                readCharset = forced;
                txt = new String(raw, forced);
            } else {
                txt = new String(raw, StandardCharsets.UTF_8);
                int bad = 0;
                for (int i = 0; i < txt.length() && bad < 3; i++) if (txt.charAt(i) == '\uFFFD') bad++;
                readCharset = bad >= 3 ? Charset.forName("GBK") : StandardCharsets.UTF_8;
                if (readCharset != StandardCharsets.UTF_8) txt = new String(raw, readCharset);
            }
            saveCharset = readCharset;
            undo.clear(); redo.clear();
            muteUndo = true;
            editor.setText(txt);
            muteUndo = false;
            dirty = false;
            updateState();
        } catch (Exception e) {
            editor.setText("(读不出来: " + e.getMessage() + ")");
        }
    }

    private void save(boolean gbk) {
        if (file.length() > MAX_EDIT_SIZE) { Toast.makeText(this, "只读文件不能保存", Toast.LENGTH_SHORT).show(); return; }
        if (gbk) saveCharset = Charset.forName("GBK");   // dev215: 兼容旧 GBK 快捷保存
        try {
            try (FileOutputStream fo = new FileOutputStream(file)) {
                fo.write(editor.getText().toString().getBytes(saveCharset));
            }
            dirty = false;
            undo.clear(); redo.clear();
            readCharset = saveCharset;
            updateState();
            Toast.makeText(this, "已保存 (" + saveCharset.name() + ")", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "保存失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ────────────── 状态条 ──────────────

    /** dev264: 夜色判定（斑马纹/信息条配色分浅深两套） */
    private boolean isNight() {
        return (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    /** dev264: 给当前文本挂斑马纹 span（幂等，编辑后 spannable 自动保留，undo/替换后补挂） */
    private void ensureZebra() {
        Editable s = editor.getText();
        if (s == null) return;
        LineBackgroundSpan[] ex = s.getSpans(0, s.length(), LineBackgroundSpan.class);
        for (LineBackgroundSpan sp : ex) if (sp instanceof ZebraSpan) return;
        s.setSpan(new ZebraSpan(), 0, s.length(), Editable.SPAN_INCLUSIVE_INCLUSIVE);
    }

    /** 斑马纹 span：等宽字体按行高交替上色，折行长段段内不交替（代码短行场景足够） */
    private class ZebraSpan implements LineBackgroundSpan {
        final int stripe = isNight() ? 0x14FFFFFF : 0x0A5566AA;
        @Override public void drawBackground(android.graphics.Canvas c, android.graphics.Paint p,
                int left, int right, int top, int bottom, int baseline,
                CharSequence text, int start, int end, int lineNum) {
            float lh = editor.getLineHeight();
            if (lh <= 0) return;
            int idx = Math.round((top - editor.getExtendedPaddingTop()) / lh);
            if ((idx & 1) == 1) {
                p.setColor(stripe);
                c.drawRect(left, top, right, bottom, p);
            }
        }
    }

    /** 斑马纹编辑框：文本变化后自动补挂 span（remove→set 全量替换时丢 span） */
    private class ZebraEditText extends EditText {
        ZebraEditText(android.content.Context ctx) { super(ctx); }
        @Override protected void onTextChanged(CharSequence t, int a, int b, int c2) {
            super.onTextChanged(t, a, b, c2);
            post(() -> ensureZebra());
        }
    }

    private void updateState() {
        String txt = editor.getText().toString();
        int off = editor.getSelectionStart();
        int line = 1, col = 1;
        if (off >= 0 && off <= txt.length()) {
            line = 1 + countBefore(txt, off, '\n');
            int lastNl = txt.lastIndexOf('\n', Math.max(0, off - 1));
            col = off - lastNl;
        }
        int lines = countBefore(txt, txt.length(), '\n') + (txt.isEmpty() ? 1 : 0)
                + (txt.endsWith("\n") ? 0 : (txt.isEmpty() ? 0 : 1));
        tvState.setText((dirty ? "*" : "") + file.getName()
                + " · " + line + ":" + col
                + " · " + txt.length() + " 字" + (lines > 1 ? " " + lines + " 行" : "")
                + " · " + saveCharset.name()
                + (file.length() > MAX_EDIT_SIZE ? " · 只读(超2MB)" : ""));
        gutter.lineCount = Math.max(1, txt.split("\n", -1).length);
        gutter.lineHeightPx = editor.getLineHeight();
        gutter.curLine = line;
        gutter.syncScroll(editor.getScrollY());
    }

    private static int countBefore(String s, int end, char c) {
        int n = 0;
        for (int i = 0; i < end && i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
    }

    @Override public void onBackPressed() {
        if (suggest != null && suggest.isShowing()) { suggest.dismiss(); return; }
        if (dirty) {
            new android.app.AlertDialog.Builder(this)
                .setTitle("未保存")
                .setMessage("有修改未保存，仍要退出？")
                .setPositiveButton("退出", (dw, w) -> finish())
                .setNegativeButton("留下", null).show();
        } else super.onBackPressed();
    }

    // ────────────── 行号栏 ──────────────

    private static class LineGutter extends View {
        final Paint digitPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint curPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        int lineCount = 1;
        int curLine = 1;
        int scrollY = 0;
        float lineHeightPx = 0f;

        LineGutter(android.content.Context ctx) {
            super(ctx);
            float d = ctx.getResources().getDisplayMetrics().density;
            digitPaint.setColor(0xFF999999);
            digitPaint.setTextSize(11 * d);
            digitPaint.setTypeface(Typeface.MONOSPACE);
            digitPaint.setTextAlign(Paint.Align.RIGHT);
            curPaint.setColor(0xFFE91E63);
            curPaint.setTextSize(11 * d);
            curPaint.setTypeface(Typeface.MONOSPACE);
            curPaint.setTextAlign(Paint.Align.RIGHT);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float d = getResources().getDisplayMetrics().density;
            float x = getWidth() - 6 * d;
            int pad = (int)(6 * d);
            if (lineHeightPx <= 0) return;
            int first = scrollY / (int) lineHeightPx;
            int visible = getHeight() / (int) lineHeightPx + 2;
            for (int ln = first + 1; ln <= Math.min(lineCount, first + visible); ln++) {
                float baseline = pad + ln * lineHeightPx - scrollY
                        - (lineHeightPx - digitPaint.getTextSize()) / 2f;
                if (baseline < -lineHeightPx || baseline > getHeight() + lineHeightPx) continue;
                canvas.drawText(String.valueOf(ln), x, baseline, ln == curLine ? curPaint : digitPaint);
            }
        }

        void syncScroll(int y) {
            scrollY = y;
            invalidate();
        }
    }
}
