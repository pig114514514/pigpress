package com.pigpress.core.viewer;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.Toast;

import java.io.File;

/**
 * v1.39.0 内置图片查看器内核
 * - 按屏幕尺寸采样解码防 OOM（largeHeap 已开，兜底 4096）
 * - 双指缩放 + 拖动 + 双击复位
 * - 长按 → 分享
 */
public class ImageViewerActivity extends Activity {

    private ImageView iv;
    private Matrix matrix = new Matrix();
    private Matrix saved = new Matrix();
    private ScaleGestureDetector sgd;
    private int mode = 0; // 0 无 1 拖 2 缩放
    private float lastX, lastY;
    private Bitmap bmp;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String path = getIntent().getStringExtra("path");
        File file = new File(path);

        // v1.47.41: JXL 图片——平台不认，用自家 JxlHandler 解出内嵌原图再看
        if (path.toLowerCase().endsWith(".jxl")) {
            try {
                File dec = new File(getCacheDir(), "jxl_view_" + file.getName() + ".png");
                com.pigpress.core.format.JxlHandler h = new com.pigpress.core.format.JxlHandler();
                h.extract(path, dec.getAbsolutePath(), new com.pigpress.core.engine.ProgressCallback() {
                    @Override public boolean isCancelled() { return false; }
                    @Override public void onProgress(long c, long t, String m) { }
                    @Override public void onLog(String msg) { }
                    @Override public void onComplete(String p, boolean ok, String err) { }
                });
                if (dec.exists() && dec.length() > 0) { path = dec.getAbsolutePath(); dec.deleteOnExit(); }
            } catch (Throwable ignored) { }
        }

        iv = new ImageView(this);
        iv.setBackgroundColor(0xFF000000);
        iv.setScaleType(ImageView.ScaleType.MATRIX);
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.addView(iv, new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        addOcrButton(root);  // dev255: 右下角"文A"——离线 OCR
        setContentView(root);

        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, o);
        int sample = 1;
        int maxSide = Math.max(o.outWidth, o.outHeight);
        int limit = Math.max(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        while (maxSide / (sample * 2) >= limit) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        bmp = BitmapFactory.decodeFile(path, o2);
        // v1.47.43: 平台解不开（AVIF 冷门 profile/10bit 等）→ 自家软解兜底
        if (bmp == null && path.toLowerCase().endsWith(".avif")) {
            try {
                byte[] data = new byte[(int) file.length()];
                java.io.DataInputStream dis = new java.io.DataInputStream(
                        new java.io.FileInputStream(file));
                dis.readFully(data); dis.close();
                bmp = com.pigpress.core.media.NativeLib.avifBitmap(data);
            } catch (Throwable ignored) { }
        }
        if (bmp == null) {
            Toast.makeText(this, "无法解码此图片", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        iv.setImageBitmap(bmp);
        fitToScreen();

        sgd = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                matrix.postScale(d.getScaleFactor(), d.getScaleFactor(),
                        d.getFocusX(), d.getFocusY());
                clamp();
                iv.setImageMatrix(matrix);
                return true;
            }
        });

        iv.setOnTouchListener((v, ev) -> {
            sgd.onTouchEvent(ev);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mode = 1; lastX = ev.getX(); lastY = ev.getY(); saved.set(matrix); break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    mode = 2; break;
                case MotionEvent.ACTION_MOVE:
                    if (mode == 2) break; // 缩放在 sgd 里处理
                    matrix.set(saved);
                    matrix.postTranslate(ev.getX() - lastX, ev.getY() - lastY);
                    iv.setImageMatrix(matrix);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mode = 0; break;
            }
            return true;
        });
        iv.setOnLongClickListener(v -> { share(); return true; });
    }

    private void fitToScreen() {
        if (bmp == null) return;
        float vw = iv.getWidth() > 0 ? iv.getWidth() : getResources().getDisplayMetrics().widthPixels;
        float vh = iv.getHeight() > 0 ? iv.getHeight() : getResources().getDisplayMetrics().heightPixels;
        float s = Math.min(vw / bmp.getWidth(), vh / bmp.getHeight());
        matrix.reset();
        matrix.postScale(s, s);
        matrix.postTranslate((vw - bmp.getWidth() * s) / 2, (vh - bmp.getHeight() * s) / 2);
        iv.setImageMatrix(matrix);
    }

    /** 缩放别飘太远：0.1x ~ 10x 相对初始适配 */
    private void clamp() {
        float[] v = new float[9];
        matrix.getValues(v);
        float s = v[Matrix.MSCALE_X];
        float vw = iv.getWidth(), vh = iv.getHeight();
        float fit = Math.min(vw / bmp.getWidth(), vh / bmp.getHeight());
        if (s < fit * 0.1f || s > fit * 10f) matrix.set(saved);
    }

    private void share() {
        try {
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
            it.setType("image/*");
            it.putExtra(android.content.Intent.EXTRA_STREAM,
                    androidx.core.content.FileProvider.getUriForFile(this,
                            getPackageName() + ".fileprovider", new File(getIntent().getStringExtra("path"))));
            it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(android.content.Intent.createChooser(it, "分享图片"));
        } catch (Exception e) {
            Toast.makeText(this, "分享失败（缺 FileProvider 配置）", Toast.LENGTH_SHORT).show();
        }
    }

    // ===== dev255: 离线 OCR（Tesseract + chi_sim fast，右下角"文A"钮触发） =====

    private void addOcrButton(android.view.ViewGroup root) {
        android.widget.Button btn = new android.widget.Button(this);
        btn.setText("文A");
        btn.setTextSize(14);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        int m = (int) (20 * getResources().getDisplayMetrics().density);
        lp.setMargins(0, 0, m, m);
        btn.setLayoutParams(lp);
        btn.setAlpha(0.55f);
        btn.setOnClickListener(v -> runOcr());
        root.addView(btn);
    }

    /** 首次使用把内置语言包解压到 filesDir/tessdata（Tesseract 要求的目录结构）；带完整性校验防截断 */
    private boolean ensureTessData() {
        try {
            File dir = new File(getFilesDir(), "tessdata");
            File tgt = new File(dir, "chi_sim.traineddata");
            final long EXPECTED = 12000000L;  // dev257: best 精度包 ~12.5MB（旧 fast 包 2.4MB 不达标→自动重拷升级）
            if (!tgt.isFile() || tgt.length() < EXPECTED) {  // 截断/残包 = 原子重拷
                dir.mkdirs();
                File tmp = new File(dir, "chi_sim.tmp");
                try (java.io.InputStream in = getAssets().open("tessdata/chi_sim.traineddata");
                     java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                if (tmp.length() < EXPECTED) { tmp.delete(); return false; }
                if (tgt.isFile()) tgt.delete();
                tmp.renameTo(tgt);
            }
            return true;
        } catch (Throwable t) { return false; }
    }

    private void runOcr() {
        String path = getIntent().getStringExtra("path");
        if (path == null || bmp == null) return;
        Toast.makeText(this, "识别中（中文，几秒到几十秒）…", Toast.LENGTH_SHORT).show();
        final File img = new File(path);
        new Thread(() -> {
            try {
                if (!ensureTessData()) {
                    runOnUiThread(() -> Toast.makeText(this, "语言包解压失败", Toast.LENGTH_SHORT).show());
                    return;
                }
                // 显示用的 bmp 是屏幕采样——OCR 重解码，最长边限 2048 平衡精度与速度
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(img.getAbsolutePath(), o);
                int sample = 1;
                while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 1024) sample *= 2;
                android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
                o2.inSampleSize = sample;
                Bitmap src = android.graphics.BitmapFactory.decodeFile(img.getAbsolutePath(), o2);
                if (src == null) { runOnUiThread(() -> Toast.makeText(this, "图片解码失败", Toast.LENGTH_SHORT).show()); return; }

                com.googlecode.tesseract.android.TessBaseAPI tess = new com.googlecode.tesseract.android.TessBaseAPI();
                // dev256: Tesseract4Android(tesseract 4.1) 原生 LSTM——tessdata_fast 直接兼容
                tess.init(getFilesDir().getAbsolutePath(), "chi_sim");
                tess.setImage(src);
                final String text = tess.getUTF8Text();
                tess.recycle();  // 4.x API：释放句柄
                src.recycle();
                runOnUiThread(() -> showOcrResult(text));
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(this, "OCR失败: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "pigpress-ocr").start();
    }

    private void showOcrResult(String text) {
        // dev281: OCR 异步回调防崩——识别跑几秒，期间页面可能已关（用户退出去转格式/看别的），
        // 此时弹 Dialog 会 BadTokenException 崩掉整个 App（12-12 实锤：转格式撞上 OCR 残留回调）。
        // 页面已死 → 结果写日志面板，不弹窗。
        if (isFinishing() || isDestroyed()) {
            try { com.pigpress.core.LogSession.write("📝 OCR 完成，但页面已关闭——结果入日志（"
                    + (text == null ? 0 : text.length()) + " 字）\n" + (text == null ? "" : text)); } catch (Throwable ignored) {}
            return;
        }
        boolean empty = text == null || text.trim().isEmpty();
        android.widget.EditText et = new android.widget.EditText(this);
        et.setText(empty ? "（没认出文字——拍照越清晰、文字越大，识别越好）" : text);
        et.setTextSize(13);
        et.setMinLines(6);
        et.setMaxLines(14);
        et.setBackgroundResource(android.R.color.transparent);
        if (!empty) et.setSelection(text.length());
        android.widget.ScrollView sc = new android.widget.ScrollView(this);
        sc.addView(et);
        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
                .setTitle("📝 识别结果")
                .setView(sc)
                .setPositiveButton("完成", null)
                .create();
        if (!empty) d.setButton(android.app.AlertDialog.BUTTON_NEUTRAL, "复制", (dlg, w) -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ocr", text));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        });
        d.show();
    }

    @Override protected void onDestroy() {
        if (bmp != null) { bmp.recycle(); bmp = null; }
        super.onDestroy();
    }
}
