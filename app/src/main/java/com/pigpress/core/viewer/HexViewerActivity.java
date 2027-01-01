package com.pigpress.core.viewer;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.RandomAccessFile;

/**
 * dev292: 轻量十六进制查看器（MT 打开方式补课——差距清单"文本编辑器强度"第一步）。
 * <p>
 * 策略：RandomAccessFile 按需读页（每页 4KB=16 列×256 行），底部输入跳转偏移。
 * 不做编辑（只读），大文件友好——100GB 也就是翻页，不全量载入。
 */
public class HexViewerActivity extends Activity {

    private static final int ROWS_PER_PAGE = 256;   // 每页 256 行 × 16 字节 = 4096 字节
    private RandomAccessFile raf;
    private long fileLen;
    private String path;
    private TextView tvHex;
    private EditText etJump;
    private long curOffset;
    private TextView tvInfo;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        path = getIntent().getStringExtra("path");
        if (path == null) { finish(); return; }

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 8);
        root.setPadding(pad, pad, pad, pad);

        tvInfo = new TextView(this);
        tvInfo.setTextSize(12);
        root.addView(tvInfo);

        tvHex = new TextView(this);
        tvHex.setTypeface(Typeface.MONOSPACE);
        tvHex.setTextSize(11);
        tvHex.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(tvHex);
        android.widget.LinearLayout.LayoutParams lp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(sv, lp);

        android.widget.LinearLayout bar = new android.widget.LinearLayout(this);
        bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        android.widget.Button btnPrev = new android.widget.Button(this);
        btnPrev.setAllCaps(false); btnPrev.setText("◀ 上一页");
        android.widget.Button btnNext = new android.widget.Button(this);
        btnNext.setAllCaps(false); btnNext.setText("下一页 ▶");
        etJump = new EditText(this);
        etJump.setHint("跳转偏移 (hex, 如 1A00)");
        etJump.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        etJump.setTextSize(12);
        bar.addView(btnPrev); bar.addView(etJump); bar.addView(btnNext);
        root.addView(bar);
        setContentView(root);

        btnPrev.setOnClickListener(v -> show(curOffset - (long) ROWS_PER_PAGE * 16));
        btnNext.setOnClickListener(v -> show(curOffset + (long) ROWS_PER_PAGE * 16));
        btnNext.setOnClickListener(v -> show(curOffset + (long) ROWS_PER_PAGE * 16));
        etJump.addTextChangedListener(new TextWatcher() {
            public void afterTextChanged(Editable s) {
                try {
                    long off = Long.parseLong(s.toString().trim(), 16);
                    show(off);
                } catch (NumberFormatException ignored) {
                } catch (Throwable ig) {}
            }
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            public void onTextChanged(CharSequence c, int a, int b, int d) {}
        });

        try {
            raf = new RandomAccessFile(path, "r");
            fileLen = raf.length();
        } catch (Throwable e) {
            Toast.makeText(this, "打不开: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish(); return;
        }
        show(0);
    }

    private void show(long offset) {
        if (raf == null) return;
        try {
            if (offset < 0) offset = 0;
            if (offset >= fileLen && fileLen > 0) offset = Math.max(0, fileLen - 16);
            curOffset = offset;
            int want = ROWS_PER_PAGE * 16;
            raf.seek(offset);
            byte[] buf = new byte[want];
            int got = raf.read(buf);
            if (got <= 0) { tvHex.setText("(空)"); return; }

            StringBuilder sb = new StringBuilder(got * 6);
            for (int row = 0; row * 16 < got; row++) {
                sb.append(String.format("%08X  ", offset + row * 16));
                StringBuilder ascii = new StringBuilder(16);
                for (int c = 0; c < 16; c++) {
                    int i = row * 16 + c;
                    if (i < got) {
                        int b = buf[i] & 0xFF;
                        sb.append(String.format("%02X ", b));
                        ascii.append(b >= 0x20 && b < 0x7F ? (char) b : '.');
                    } else {
                        sb.append("   ");
                        ascii.append(' ');
                    }
                    if (c == 7) sb.append(' ');
                }
                sb.append(' ').append(ascii).append('\n');
            }
            tvHex.setText(sb);
            long total = fileLen;
            tvInfo.setText(path.substring(path.lastIndexOf('/') + 1)
                    + "  |  " + total + " B  |  页起 0x" + Long.toHexString(offset).toUpperCase()
                    + String.format("  (%.1f%%)", total == 0 ? 0 : (offset * 100.0 / total)));
        } catch (Throwable e) {
            Toast.makeText(this, "读取失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        try { if (raf != null) raf.close(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
