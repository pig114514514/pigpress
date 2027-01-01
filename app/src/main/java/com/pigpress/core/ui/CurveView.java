package com.pigpress.core.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import com.pigpress.core.model.CompressHistory;

import java.util.List;

/**
 * 压缩率曲线图 — 纵轴压缩率%（越低越好），横轴时间序。
 * 自绘 View，无第三方依赖，跟随深浅色（颜色由调用方传入）。
 */
public class CurveView extends View {

    private List<CompressHistory.Entry> data;
    private final Paint lineP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int accent = Color.rgb(30, 136, 229);
    private int textColor = Color.GRAY;

    public CurveView(Context ctx) {
        super(ctx);
        lineP.setStyle(Paint.Style.STROKE);
        lineP.setStrokeWidth(4f);
        dotP.setStyle(Paint.Style.FILL);
        textP.setTextSize(26f);
        gridP.setStyle(Paint.Style.STROKE);
        gridP.setStrokeWidth(1f);
        fillP.setStyle(Paint.Style.FILL);
    }

    public void setData(List<CompressHistory.Entry> d) {
        data = d;
        invalidate();
    }

    public void setColors(int accentColor, int txt) {
        accent = accentColor;
        textColor = txt;
        gridP.setColor(txt);
        gridP.setAlpha(40);
        fillP.setColor(accent);
        fillP.setAlpha(30);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth(), h = getHeight();
        float padL = 84f, padR = 24f, padT = 40f, padB = 56f;
        float gw = w - padL - padR, gh = h - padT - padB;

        if (data == null || data.size() < 2) {
            textP.setColor(textColor);
            textP.setTextAlign(Paint.Align.CENTER);
            c.drawText("至少完成两次压缩才有曲线", w / 2f, h / 2f, textP);
            textP.setTextAlign(Paint.Align.LEFT);
            return;
        }

        // y 范围：min~max 压缩率，留 10% 余量，最低不小于 0
        float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
        for (CompressHistory.Entry e : data) {
            float r = e.ratio();
            if (r < min) min = r;
            if (r > max) max = r;
        }
        float span = Math.max(max - min, 1f);
        min = Math.max(0f, min - span * 0.1f);
        max = max + span * 0.1f;

        // 网格：25/50/75%
        textP.setTextAlign(Paint.Align.RIGHT);
        for (int pct = 25; pct <= 75; pct += 25) {
            float y = padT + gh * (1 - pct / 100f);
            float v = min + (max - min) * (1 - pct / 100f);
            c.drawLine(padL, y, w - padR, y, gridP);
            c.drawText(String.format(java.util.Locale.US, "%.0f%%", v), padL - 10f, y + 9f, textP);
        }

        // 折线 + 填充
        Path p = new Path();
        Path fill = new Path();
        float[] xs = new float[data.size()];
        float[] ys = new float[data.size()];
        for (int i = 0; i < data.size(); i++) {
            float x = padL + gw * (data.size() == 1 ? 0.5f : i / (float)(data.size() - 1));
            float r = data.get(i).ratio();
            float y = padT + gh * (1 - (r - min) / (max - min));
            xs[i] = x; ys[i] = y;
            if (i == 0) { p.moveTo(x, y); fill.moveTo(x, y); }
            else p.lineTo(x, y);
        }
        fill.lineTo(xs[xs.length - 1], padT + gh);
        fill.lineTo(xs[0], padT + gh);
        fill.close();
        c.drawPath(fill, fillP);
        lineP.setColor(accent);
        c.drawPath(p, lineP);
        dotP.setColor(accent);
        for (int i = 0; i < xs.length; i++) c.drawCircle(xs[i], ys[i], 6f, dotP);

        // 最新值标注
        CompressHistory.Entry last = data.get(data.size() - 1);
        textP.setTextAlign(Paint.Align.LEFT);
        textP.setColor(accent);
        c.drawText(String.format(java.util.Locale.US, "最新 %.1f%%", last.ratio()),
                padL + 8f, padT + 4f, textP);

        // 横轴首尾时间
        textP.setColor(textColor);
        java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA);
        c.drawText(df.format(new java.util.Date(data.get(0).timeMs)), padL, h - 16f, textP);
        textP.setTextAlign(Paint.Align.RIGHT);
        c.drawText(df.format(new java.util.Date(last.timeMs)), w - padR, h - 16f, textP);
        textP.setTextAlign(Paint.Align.LEFT);
    }
}
