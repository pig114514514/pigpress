package com.pigpress.core.engine;

import android.graphics.Bitmap;
import android.graphics.Color;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;

/**
 * dev246: .Coltext 图片内核 —— 图片↔纯文本互转（朋友 Coloredtext App 的格式对齐实现）
 * 格式契约（以 Coloredtext 665 行实现为准）：
 *   第 1 行: "W H"（宽 高，空格分隔）
 *   第 2..N 行: 每行一个像素 "R G B"（0-255 十进制，行主序）
 * 解析失败/头非法/像素不足 → 抛异常给调用方 Toast，不静默黑图
 *
 * 内存护栏: W*H 超 maxPx 时按整数倍抽样降采样预览（不吃 48MB 大位图）；
 * 预览产物写缓存 PNG 交给 ImageViewerActivity，原文件不动
 */
public class ColtextDecoder {

    /** 单文件预览像素上限（16MP，约 64MB ARGB 位图，现代机堆内安全） */
    public static final int MAX_PREVIEW_PIXELS = 16_000_000;

    public static final String EXT = ".coltext";

    public static boolean isColtext(String name) {
        return name != null && name.toLowerCase().endsWith(EXT);
    }

    /** 解码为位图；过大时整数倍抽样（步长 = ceil(sqrt(超限比))）。每行一个像素 "R G B"，行主序 */
    public static Bitmap decode(File f, int maxPixels) throws Exception {
        BufferedReader br = new BufferedReader(new FileReader(f), 1 << 16);
        try {
            String head = br.readLine();
            if (head == null) throw new Exception("空文件");
            String[] hw = head.trim().split("\\s+");
            if (hw.length < 2) throw new Exception("头两行不是 '宽 高': " + head);
            int w, h;
            try { w = Integer.parseInt(hw[0]); h = Integer.parseInt(hw[1]); }
            catch (NumberFormatException nfe) { throw new Exception("宽高非法: " + head); }
            if (w <= 0 || h <= 0 || (long) w * h > 400_000_000L) throw new Exception("尺寸非法: " + w + "x" + h);

            int step = 1;
            while ((long) ((w + step - 1) / step) * ((h + step - 1) / step) > maxPixels) step++;
            int outW = (w + step - 1) / step, outH = (h + step - 1) / step;
            Bitmap bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);

            String line;
            long idx = 0;          // 行主序像素计数器
            while ((line = br.readLine()) != null && idx < (long) w * h) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                String[] v = t.split("\\s+");
                if (v.length < 3) throw new Exception("像素行分量不足(<3): " + t);
                int col = (int) (idx % w), row = (int) (idx / w);
                if (col % step == 0 && row % step == 0) {
                    int r = cl(v[0]), g = cl(v[1]), b = cl(v[2]);
                    bmp.setPixel(col / step, row / step, Color.rgb(r, g, b));
                }
                idx++;
            }
            if (idx == 0) throw new Exception("没有像素数据");
            if (idx < (long) w * h) throw new Exception("像素行数不足: 有 " + idx + " 应 " + (long) w * h);
            return bmp;
        } finally {
            try { br.close(); } catch (Exception ignored) {}
        }
    }

    /** 分量钳制 0-255（超界截断，非数字归 0） */
    private static int cl(String s) {
        try { int x = Integer.parseInt(s.trim()); return x < 0 ? 0 : Math.min(255, x); }
        catch (Exception e) { return 0; }
    }

    /** 位图写缓存 PNG（预览链路: .coltext → PNG → ImageViewerActivity） */
    public static File toPngCache(Bitmap bmp, File cacheDir) throws Exception {
        File out = new File(cacheDir, "coltext_preview_" + System.currentTimeMillis() + ".png");
        OutputStream os = new FileOutputStream(out);
        try { bmp.compress(Bitmap.CompressFormat.PNG, 100, os); }
        finally { try { os.close(); } catch (Exception ignored) {} }
        return out;
    }

    /** 图片 → .coltext（对齐 Coloredtext bitmapToColtext；供编辑器/转换入口复用） */
    public static void encode(Bitmap bmp, OutputStream os) throws Exception {
        BufferedWriter w = new BufferedWriter(new OutputStreamWriter(os));
        try {
            w.write(bmp.getWidth() + " " + bmp.getHeight());
            w.newLine();
            for (int y = 0; y < bmp.getHeight(); y++) {
                for (int x = 0; x < bmp.getWidth(); x++) {
                    int p = bmp.getPixel(x, y);
                    w.write(Color.red(p) + " " + Color.green(p) + " " + Color.blue(p));
                    w.newLine();
                }
            }
            w.flush();
        } finally {
            try { w.close(); } catch (Exception ignored) {}
        }
    }
}
