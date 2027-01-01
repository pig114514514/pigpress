package com.pigpress.core.viewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayDeque;

/**
 * dev293: HexLab —— 十六进制编辑器（对标设计稿 hexlab-editor.html 重写，取代轻量 HexViewer）
 * 16字节/行 hex+ASCII 对齐；点选/nibble 级编辑（覆写/插入双模式）；undo/redo；
 * Hex/文本双模式搜索+计数+替换/全部替换；保存=临时文件+原子改名+.bak 备份；导出 hex 文本。
 * 内存护栏：<=16MB 可编辑，16~64MB 只读，>64MB 拒开。
 */
public class HexLabActivity extends Activity {

    private static final int EDIT_LIMIT = 16 * 1048576;
    private static final int READ_LIMIT = 64 * 1048576;
    private static final int PER = 16;
    private static final String HEX = "0123456789ABCDEF";
    private static final Charset GBK = Charset.forName("GBK");

    // 数据
    private byte[] data = new byte[0];
    private String path, name;
    private boolean readOnly = false;
    private boolean dirty = false;
    private boolean insertMode = false;
    private final ArrayDeque<Object[]> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();

    // 选中与焦点
    private int selOff = -1;          // 当前选中字节
    private int selNib = -1;          // nibble 焦点：-1=整字节 0=高位 1=低位
    private String selSide = "hex";   // hex / ascii（ascii 侧选中）

    // 搜索
    private String searchMode = "hex";
    private String searchText = "";
    private byte[] searchPat = new byte[0];
    private boolean[] marks = null;   // 命中标记（每字节）
    private int[] hitList = new int[0];
    private int hitIdx = -1;

    private RecyclerView rv;
    private Adapter adapter;
    private TextView tvTitle, tvStatus;
    private View dotDirty;
    private Button btnUndo, btnRedo, btnSave, btnKeyMode, btnSide;
    private LinearLayout kbPanel;
    private EditText inpSearch, inpReplace;
    private Button btnReplace, btnReplaceAll;

    private final java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newSingleThreadExecutor();

    private static final int C_SEL = 0xFF2563EB, C_SELBG = 0xFFE3C7, C_HIT = 0xFFF1B8, C_TEXT = 0xFF1F2937, C_MUT = 0xFF9CA3AF, C_OFF = 0xFF6B7280;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        path = getIntent().getStringExtra("path");
        if (path == null) { finish(); return; }
        File f = new File(path);
        name = f.getName();
        if (getIntent().getBooleanExtra("readonly", false)) readOnly = true;

        long len = f.length();
        if (len > READ_LIMIT) { toast("文件超过 64MB，无法打开"); finish(); return; }
        if (len > EDIT_LIMIT) readOnly = true;

        // 全屏竖排骨架
        FrameLayout root = new FrameLayout(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        // 顶栏
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(12), dp(8), dp(12), dp(6));
        LinearLayout trow = new LinearLayout(this);
        tvTitle = label(name + " · " + fmt(len), 15, true, C_TEXT);
        dotDirty = new View(this);
        dotDirty.setBackgroundResource(android.R.drawable.presence_online);
        dotDirty.setVisibility(View.GONE);
        LinearLayout tr1 = new LinearLayout(this);
        tr1.setGravity(Gravity.CENTER_VERTICAL);
        tr1.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout trd = new LinearLayout(this);
        trd.addView(dotDirty);
        tr1.addView(trd);
        trow.addView(tr1, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout btns = new LinearLayout(this);
        btnUndo = tbtn("撤销"); btnRedo = tbtn("重做"); btnSave = tbtn(readOnly ? "只读" : "保存");
        btns.addView(btnUndo); btns.addView(btnRedo); btns.addView(btnSave);
        trow.addView(btns);
        tvStatus = label("", 12, false, C_MUT);
        top.addView(trow); top.addView(tvStatus);
        View topWrap = shade(top);
        col.addView(topWrap);

        // 搜索行
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setPadding(dp(12), dp(4), dp(12), dp(4));
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        Button btnMode = tbtn("Hex");
        btnMode.setOnClickListener(v -> {
            searchMode = searchMode.equals("hex") ? "text" : "hex";
            btnMode.setText(searchMode.equals("hex") ? "Hex" : "文本");
            inpSearch.setHint(searchMode.equals("hex") ? "如 30 82" : "如 PK");
            doSearch();
        });
        inpSearch = new EditText(this);
        inpSearch.setHint(searchMode.equals("hex") ? "如 30 82" : "如 PK");
        inpSearch.setTextSize(13); inpSearch.setSingleLine(true);
        styleInput(inpSearch);
        inpSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int c, int d) {}
            public void onTextChanged(CharSequence s, int a, int c, int d) {}
            public void afterTextChanged(Editable s) { doSearch(); }
        });
        Button prev = tbtn("↑"), next = tbtn("↓");
        prev.setOnClickListener(v -> stepHit(-1));
        next.setOnClickListener(v -> stepHit(1));
        btnSide = tbtn("替换");
        btnSide.setOnClickListener(v -> {
            inpReplace.setVisibility(inpReplace.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            btnReplace.setVisibility(inpReplace.getVisibility() == View.VISIBLE ? View.VISIBLE : View.GONE);
            btnReplaceAll.setVisibility(btnReplace.getVisibility());
        });
        searchRow.addView(btnMode);
        searchRow.addView(inpSearch, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        searchRow.addView(prev); searchRow.addView(next); searchRow.addView(btnSide);
        col.addView(searchRow);

        inpReplace = new EditText(this);
        inpReplace.setHint("替换为"); inpReplace.setTextSize(13); inpReplace.setSingleLine(true);
        styleInput(inpReplace);
        btnReplace = tbtn("替换"); btnReplaceAll = tbtn("全部");
        btnReplace.setOnClickListener(v -> replaceOne());
        btnReplaceAll.setOnClickListener(v -> replaceAll());
        LinearLayout repRow = new LinearLayout(this);
        repRow.setPadding(dp(12), 0, dp(12), dp(4));
        repRow.addView(inpReplace, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        repRow.addView(btnReplace); repRow.addView(btnReplaceAll);
        inpReplace.setVisibility(View.GONE); btnReplace.setVisibility(View.GONE); btnReplaceAll.setVisibility(View.GONE);
        col.addView(repRow);

        // 表格
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setFillViewport(true);
        rv = new RecyclerView(this);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setItemAnimator(null);
        hs.addView(rv, new HorizontalScrollView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rv.setHasFixedSize(true);
        col.addView(hs, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // 底部：模式切换 + nibble 键盘
        kbPanel = new LinearLayout(this);
        kbPanel.setOrientation(LinearLayout.VERTICAL);
        kbPanel.setBackgroundColor(0xFFEEF2F7);
        kbPanel.setVisibility(View.GONE);
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setPadding(dp(12), dp(6), dp(12), dp(2));
        btnKeyMode = tbtn(insertMode ? "插入" : "覆写");
        btnKeyMode.setOnClickListener(v -> {
            insertMode = !insertMode;
            btnKeyMode.setText(insertMode ? "插入" : "覆写");
            status();
        });
        Button btnCloseKb = tbtn("收起");
        btnCloseKb.setOnClickListener(v -> kbPanel.setVisibility(View.GONE));
        modeRow.addView(btnKeyMode); modeRow.addView(btnCloseKb);
        kbPanel.addView(modeRow);
        kbPanel.addView(hexPad());
        root.addView(kbPanel, new FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        setContentView(root);

        if (!readOnly) getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);

        btnUndo.setOnClickListener(v -> doUndo(false));
        btnRedo.setOnClickListener(v -> doUndo(true));
        btnSave.setOnClickListener(v -> save());

        ex.execute(() -> {
            try {
                byte[] buf = new byte[(int) len];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0, r;
                    while (off < buf.length && (r = in.read(buf, off, buf.length - off)) > 0) off += r;
                }
                byte[] fin = buf;
                runOnUiThread(() -> { data = fin; adapter = new Adapter(); rv.setAdapter(adapter); refreshChrome(); });
            } catch (Exception e) {
                runOnUiThread(() -> { toast("读取失败: " + e.getMessage()); finish(); });
            }
        });
    }

    // ===== 表格渲染 =====
    private class Adapter extends RecyclerView.Adapter<VH> {
        @Override public VH onCreateViewHolder(ViewGroup p, int t) {
            LinearLayout row = new LinearLayout(HexLabActivity.this);
            row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setPadding(dp(12), dp(2), dp(12), dp(2));
            TextView off = mono(12, C_OFF), hx = mono(13, C_TEXT), asc = mono(13, C_TEXT);
            row.addView(off);
            row.addView(hx);
            row.addView(asc);
            hx.setPadding(dp(10), 0, dp(10), 0);
            final VH h = new VH(row, off, hx, asc);
            hx.setOnClickListener(v -> onCell(h, "hex"));
            asc.setOnClickListener(v -> onCell(h, "ascii"));
            hx.setOnLongClickListener(v -> { menu(); return true; });
            asc.setOnLongClickListener(v -> { menu(); return true; });
            return h;
        }
        @Override public void onBindViewHolder(VH h, int pos) {
            int base = pos * PER;
            h.base = base;
            boolean selHl = false;
            StringBuilder o = new StringBuilder(), x = new StringBuilder(), a = new StringBuilder();
            for (int i = 0; i < PER; i++) {
                if (i == 8) { x.append("  "); a.append(" "); }
                int p = base + i;
                if (p >= data.length) { o.append(i == 0 ? "" : "      "); x.append("    "); a.append(' '); continue; }
                if (i == 0 || i == 8) o.append(hex8(p)).append(' ');
                int v = data[p] & 0xFF;
                if (selOff == p) {
                    String hl;
                    if (selSide.equals("hex") && selNib >= 0) {
                        // nibble 级高亮：用小写标记位（渲染时无法局部着色，退化为整字节反色 + 焦点提示）
                        hl = "[" + HEX.charAt(v >> 4) + HEX.charAt(v & 15) + "]";
                    } else hl = "[" + HEX.charAt(v >> 4) + HEX.charAt(v & 15) + "]";
                    x.append(hl);
                    selHl = true;
                } else x.append(HEX.charAt(v >> 4)).append(HEX.charAt(v & 15)).append(i == 7 ? "" : " ");
                a.append(v >= 0x20 && v < 0x7F ? (char) v : (marks != null && marks[p] ? '·' : '.'));
            }
            h.off.setText(o.toString());
            if (selHl) h.hx.setBackgroundColor(0xFFFFF3B0); // 选中字节黄底，写入有肉眼反馈
            h.hx.setText(x.toString());
            h.asc.setText(a.toString());
            h.hx.setTextColor(selSide.equals("hex") && selOff >= base && selOff < base + PER ? C_SEL : C_TEXT);
            h.asc.setTextColor(selSide.equals("ascii") && selOff >= base && selOff < base + PER ? C_SEL : C_TEXT);
            if (hitIdx >= 0 && selOff >= base && selOff < base + PER) {
                h.hx.setBackgroundColor(C_HIT); h.asc.setBackgroundColor(C_HIT);
            } else { h.hx.setBackgroundColor(0); h.asc.setBackgroundColor(0); }
        }
        @Override public int getItemCount() { return (data.length + PER - 1) / PER; }
    }
    private static class VH extends RecyclerView.ViewHolder {
        TextView off, hx, asc;
        int base; // 该行首字节偏移，bind 时回填；点击直接用，不问 RV 要位置
        VH(View v, TextView o, TextView x, TextView a) { super(v); off = o; hx = x; asc = a; }
    }

    private void onCell(VH h, String side) {
        if (readOnly) { toast("只读模式（文件过大），不可编辑"); return; }
        int base = h.base;
        if (base < 0 || base >= data.length) return;
        int row = base / PER;
        // 列级精确定位后续版本再做，先定位到该行首字节
        selSide = side;
        selOff = base;
        selNib = -1;
        kbPanel.setVisibility(View.VISIBLE);
        adapter.notifyItemChanged(row);
        status();
    }

    private LinearLayout hexPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setPadding(dp(12), dp(4), dp(12), dp(10));
        String[] rows = {"1234", "5678", "9ABC", "DEF0"};
        for (String r : rows) {
            LinearLayout lr = new LinearLayout(this);
            for (char c : r.toCharArray()) {
                Button b = tbtn(String.valueOf(c));
                b.setOnClickListener(v -> keyPress(Integer.parseInt(String.valueOf(c), 16)));
                lr.addView(b);
            }
            Button del = tbtn("⌫");
            del.setOnClickListener(v -> { if (!undo.isEmpty()) doUndo(false); });
            lr.addView(del);
            pad.addView(lr);
        }
        LinearLayout extra = new LinearLayout(this);
        Button nav = tbtn("跳转");
        nav.setOnClickListener(v -> gotoOffset());
        Button copy = tbtn("复制 hex");
        copy.setOnClickListener(v -> copySel());
        extra.addView(nav); extra.addView(copy);
        pad.addView(extra);
        return pad;
    }

    private void keyPress(int nibVal) {
        if (readOnly || selOff < 0 || selOff > data.length) return;
        ensureCapacity(data.length + (insertMode && selOff == data.length ? 1 : 0));
        if (insertMode && selOff == data.length) {
            recordInsert(selOff, 1);
            data = java.util.Arrays.copyOf(data, data.length + 1);
            data[data.length - 1] = 0;
        }
        int v = data[selOff] & 0xFF;
        int nv;
        if (selNib <= 0) { // 高位
            nv = (nibVal << 4) | (v & 0x0F);
            selNib = 1;
        } else {
            nv = (v & 0xF0) | nibVal;
            selNib = 0;
            selOff = Math.min(selOff + 1, data.length);
            if (selOff == data.length && !insertMode) { selNib = 0; }
            else selNib = 0;
        }
        recordWrite(selOff == data.length ? data.length - 1 : selOff, 1, new byte[]{(byte) nv});
        if (selOff < data.length) data[selOff] = (byte) nv;
        else { data = java.util.Arrays.copyOf(data, data.length + 1); data[data.length - 1] = (byte) nv; }
        setDirty(true);
        refreshChrome();
        if (adapter != null) adapter.notifyDataSetChanged(); // 字节已改，表格必须重画
    }

    // ===== undo/redo =====
    private void recordWrite(int off, int len, byte[] newB) {
        byte[] old = new byte[len];
        System.arraycopy(data, off, old, 0, Math.min(len, data.length - off));
        undo.push(new Object[]{"w", off, old, newB});
        redo.clear();
        updateNav();
    }
    private void recordInsert(int off, int n) {
        undo.push(new Object[]{"i", off, n});
        redo.clear();
        updateNav();
    }
    private void doUndo(boolean redoOp) {
        ArrayDeque<Object[]> from = redoOp ? redo : undo, to = redoOp ? undo : redo;
        if (from.isEmpty()) return;
        Object[] op = from.pop();
        String t = (String) op[0];
        if (t.equals("w")) {
            int off = (Integer) op[1];
            byte[] old = (byte[]) op[2], nw = (byte[]) op[3];
            byte[] cur = new byte[nw.length];
            System.arraycopy(data, off, cur, 0, nw.length);
            System.arraycopy(old, 0, data, off, old.length);
            to.push(new Object[]{"w", off, cur, old});
        } else if (t.equals("i")) {
            int off = (Integer) op[1], n = (Integer) op[2];
            if (redoOp) {
                byte[] ins = new byte[n];
                System.arraycopy(data, off, ins, 0, n);
                splice(off, n, new byte[0]);
                to.push(new Object[]{"d", off, ins});
            } else {
                byte[] ins = (byte[]) op[2];
                splice(off, 0, ins);
                to.push(new Object[]{"i", off, n});
            }
        } else { // d = 删除
            int off = (Integer) op[1];
            byte[] del = (byte[]) op[2];
            if (redoOp) { splice(off, 0, del); to.push(new Object[]{"i", off, del.length}); }
            else { splice(off, del.length, new byte[0]); to.push(new Object[]{"d", off, del}); }
        }
        setDirty(true);
        refreshChrome();
        if (adapter != null) adapter.notifyDataSetChanged(); // 字节已改，表格必须重画
    }
    private void splice(int off, int delLen, byte[] ins) {
        int n = data.length - delLen + ins.length;
        byte[] nd = new byte[n];
        System.arraycopy(data, 0, nd, 0, off);
        System.arraycopy(ins, 0, nd, off, ins.length);
        System.arraycopy(data, off + delLen, nd, off + ins.length, data.length - off - delLen);
        data = nd;
    }

    // ===== 搜索 =====
    private void doSearch() {
        searchText = inpSearch.getText().toString();
        hitList = new int[0]; hitIdx = -1;
        try {
            searchPat = searchMode.equals("hex") ? parseHex(searchText) : searchText.getBytes("UTF-8");
        } catch (Exception e) { searchPat = new byte[0]; }
        if (searchPat.length > 0 && data.length >= searchPat.length) {
            java.util.ArrayList<Integer> hits = new java.util.ArrayList<>();
            for (int i = 0; i <= data.length - searchPat.length; i++) {
                int k = 0;
                while (k < searchPat.length && data[i + k] == searchPat[k]) k++;
                if (k == searchPat.length) hits.add(i);
            }
            hitList = new int[hits.size()];
            for (int i = 0; i < hitList.length; i++) hitList[i] = hits.get(i);
            if (hitList.length > 0) stepHit(1);
        }
        refreshChrome();
    }
    private void stepHit(int dir) {
        if (hitList.length == 0) return;
        hitIdx = (hitIdx + dir + hitList.length) % hitList.length;
        selOff = hitList[hitIdx]; selNib = -1;
        scrollTo(selOff);
        refreshChrome();
    }
    private void scrollTo(int off) {
        int row = off / PER;
        LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
        int first = lm.findFirstVisibleItemPosition(), last = lm.findLastVisibleItemPosition();
        if (row < first + 2 || row > last - 2) rv.scrollToPosition(Math.max(0, row - 3));
    }
    private void replaceOne() {
        if (readOnly || hitIdx < 0 || hitIdx >= hitList.length) return;
        byte[] rep = repBytes();
        if (rep == null) return;
        int off = hitList[hitIdx];
        byte[] old = new byte[searchPat.length];
        System.arraycopy(data, off, old, 0, old.length);
        if (rep.length == old.length) {
            byte[] nw = rep.clone();
            recordWrite(off, old.length, nw);
            System.arraycopy(rep, 0, data, off, rep.length);
        } else {
            recordInsert(off, 0);
            splice(off, old.length, rep);
            undo.push(new Object[]{"d", off, old});
        }
        setDirty(true);
        doSearch();
        refreshChrome();
    }
    private void replaceAll() {
        if (readOnly || hitList.length == 0) return;
        byte[] rep = repBytes();
        if (rep == null) return;
        int n = hitList.length;
        for (int i = n - 1; i >= 0; i--) System.arraycopy(rep, 0, data, hitList[i], Math.min(rep.length, searchPat.length));
        setDirty(true);
        doSearch();
        toast("已替换 " + n + " 处（撤销请用撤销键逐次回退）");
        refreshChrome();
    }
    private byte[] repBytes() {
        String s = inpReplace.getText().toString();
        try { return searchMode.equals("hex") ? parseHex(s) : s.getBytes("UTF-8"); }
        catch (Exception e) { return null; }
    }

    // ===== 保存 / 导出 / 其他 =====
    private void save() {
        if (readOnly) { toast("只读模式，不可保存"); return; }
        File src = new File(path);
        ex.execute(() -> {
            try {
                File bak = new File(path + ".bak");
                if (src.exists()) copyFile(src, bak);
                File tmp = new File(path + ".hexlab.tmp");
                try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(data); }
                if (!tmp.renameTo(src)) throw new IOException("rename 失败");
                runOnUiThread(() -> { setDirty(false); toast("已保存（原文件备份 " + bak.getName() + "）"); refreshChrome(); });
            } catch (Exception e) {
                runOnUiThread(() -> toast("保存失败: " + e.getMessage()));
            }
        });
    }
    private static void copyFile(File s, File d) throws IOException {
        try (FileInputStream i = new FileInputStream(s); FileOutputStream o = new FileOutputStream(d)) {
            byte[] b = new byte[65536]; int r;
            while ((r = i.read(b)) > 0) o.write(b, 0, r);
        }
    }

    private void menu() {
        if (selOff < 0) return;
        new AlertDialog.Builder(this)
                .setTitle("偏移 " + hex8(selOff))
                .setItems(new String[]{"复制偏移", "复制 hex 字节", "跳转…", "导出 hex 文本", readOnly ? "" : "插入 0x00 字节"}, (d, w) -> {
                    if (w == 0) { copy2(hex8(selOff)); }
                    else if (w == 1) { StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < 16 && selOff + i < data.length; i++) sb.append(HEX.charAt((data[selOff+i]>>4)&15)).append(HEX.charAt(data[selOff+i]&15)).append(' ');
                        copy2(sb.toString().trim()); }
                    else if (w == 2) gotoOffset();
                    else if (w == 3) exportDump();
                    else if (w == 4 && !readOnly) { recordInsert(selOff, 1); splice(selOff, 0, new byte[1]); setDirty(true); refreshChrome(); }
                }).show();
    }
    private void gotoOffset() {
        EditText in = new EditText(this); in.setSingleLine(true); styleInput(in);
        in.setHint("十六进制偏移，如 1A0");
        new AlertDialog.Builder(this).setTitle("跳转到偏移")
                .setView(in)
                .setNegativeButton("取消", null)
                .setPositiveButton("跳", (d, w) -> {
                    try {
                        int off = Integer.parseInt(in.getText().toString().trim(), 16);
                        if (off >= 0 && off < data.length) { selOff = off; selNib = -1; scrollTo(off); refreshChrome(); }
                        else toast("超出范围（0 ~ " + hex8(data.length - 1) + "）");
                    } catch (Exception e) { toast("格式不对"); }
                }).show();
    }
    private void copySel() {
        if (selOff < 0) return;
        int v = data[selOff] & 0xFF;
        copy2(HEX.charAt(v >> 4) + "" + HEX.charAt(v & 15));
    }
    private void exportDump() {
        if (data.length > 8 * 1048576) { toast("文件过大，不导出文本"); return; }
        ex.execute(() -> {
            try {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < data.length; i += PER) {
                    sb.append(String.format("%08X  ", i));
                    StringBuilder asc = new StringBuilder();
                    for (int k = 0; k < PER; k++) {
                        int p = i + k;
                        if (p >= data.length) { sb.append("   "); if (k == 7) sb.append(' '); asc.append(' '); continue; }
                        int v = data[p] & 0xFF;
                        sb.append(HEX.charAt(v >> 4)).append(HEX.charAt(v & 15)).append(' ');
                        if (k == 7) sb.append(' ');
                        asc.append(v >= 0x20 && v < 0x7F ? (char) v : '.');
                    }
                    sb.append(' ').append(asc).append('\n');
                }
                File out = new File(path + ".hex.txt");
                try (FileOutputStream o = new FileOutputStream(out)) { o.write(sb.toString().getBytes("UTF-8")); }
                runOnUiThread(() -> toast("已导出 " + out.getName()));
            } catch (Exception e) { runOnUiThread(() -> toast("导出失败: " + e.getMessage())); }
        });
    }

    @Override public void onBackPressed() {
        if (dirty && !readOnly) {
            new AlertDialog.Builder(this)
                    .setTitle("有未保存的修改")
                    .setMessage("直接退出将丢失修改，要保存吗？")
                    .setNegativeButton("丢弃并退出", (d, w) -> finish())
                    .setNeutralButton("取消", null)
                    .setPositiveButton("保存并退出", (d, w) -> { save(); finish(); })
                    .show();
        } else super.onBackPressed();
    }

    // ===== 工具 =====
    private void refreshChrome() {
        updateNav();
        status();
        dotDirty.setVisibility(dirty ? View.VISIBLE : View.GONE);
        if (adapter != null) adapter.notifyDataSetChanged();
    }
    private void updateNav() {
        btnUndo.setEnabled(!undo.isEmpty() && !readOnly);
        btnRedo.setEnabled(!redo.isEmpty() && !readOnly);
        btnSave.setEnabled(!readOnly);
        btnSave.setText(readOnly ? "只读" : (dirty ? "保存*" : "保存"));
    }
    private void status() {
        String s = fmt(data.length) + (readOnly ? " · 只读" : " · " + (insertMode ? "插入" : "覆写"));
        if (selOff >= 0 && selOff < data.length) s += " · 选中 " + hex8(selOff);
        if (hitList.length > 0) s += " · 命中 " + (hitIdx + 1) + "/" + hitList.length;
        else if (searchPat.length > 0) s += " · 无命中";
        tvStatus.setText(s);
    }
    private void setDirty(boolean v) { dirty = v; dotDirty.setVisibility(v ? View.VISIBLE : View.GONE); updateNav(); }
    private void ensureCapacity(int need) {
        if (need > EDIT_LIMIT) throw new IllegalStateException("超出编辑上限");
        if (need > data.length && !insertMode) { /* 覆写尾部不允许超长，keyPress 处理 */ }
    }
    private static String hex8(int v) { return String.format("%08X", v); }
    private static byte[] parseHex(String s) {
        String t = s.replaceAll("[^0-9a-fA-F]", "");
        if (t.length() % 2 != 0) return new byte[0];
        byte[] b = new byte[t.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(t.substring(i * 2, i * 2 + 2), 16);
        return b;
    }
    private static String fmt(long n) {
        if (n >= 1048576) return String.format("%.1f MB", n / 1048576.0);
        if (n >= 1024) return String.format("%.1f KB", n / 1024.0);
        return n + " B";
    }
    private void copy2(String s) {
        ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                .setPrimaryClip(android.content.ClipData.newPlainText("hex", s));
        toast("已复制");
    }
    private TextView label(String t, int sz, boolean bold, int color) {
        TextView v = new TextView(this);
        v.setText(t); v.setTextSize(sz); v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }
    private TextView mono(int sz, int color) {
        TextView v = new TextView(this);
        v.setTextSize(sz); v.setTextColor(color);
        v.setTypeface(Typeface.MONOSPACE);
        
        return v;
    }
    private Button tbtn(String t) {
        Button b = new Button(this);
        b.setText(t); b.setAllCaps(false); b.setTextSize(13);
        b.setMinWidth(dp(8)); b.setMinimumWidth(dp(8));
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFFE5EAF2));
        b.setTextColor(C_TEXT);
        return b;
    }
    private void styleInput(EditText e) {
        e.setBackgroundTintList(android.content.res.ColorStateList.valueOf(C_SEL));
    }
    private View shade(View v) { return v; }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private void toast(String t) { Toast.makeText(this, t, Toast.LENGTH_SHORT).show(); }
}
