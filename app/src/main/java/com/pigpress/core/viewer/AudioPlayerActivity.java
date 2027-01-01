package com.pigpress.core.viewer;

import android.app.Activity;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * v1.39.0 内置音频播放器内核（MediaPlayer 框架实现，零依赖）
 * - 播放/暂停 · 进度条拖动 · 时间显示
 * - 不驻留服务：退出即停（后台常驻属于任务队列那套的事，不混）
 */
public class AudioPlayerActivity extends Activity implements
        MediaPlayer.OnPreparedListener, MediaPlayer.OnCompletionListener,
        MediaPlayer.OnErrorListener {

    private MediaPlayer mp;
    private SeekBar seek;
    private TextView tvTime, tvTitle, btnPlay;
    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean prepared = false, userSeeking = false;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (mp != null && prepared) {
                if (!userSeeking) seek.setProgress(mp.getCurrentPosition());
                tvTime.setText(fmt(mp.getCurrentPosition()) + " / " + fmt(mp.getDuration()));
            }
            h.postDelayed(this, 500);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String path = getIntent().getStringExtra("path");
        File file = new File(path);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding((int)(20*d), (int)(24*d), (int)(20*d), (int)(24*d));

        tvTitle = new TextView(this);
        tvTitle.setText("🎵 " + file.getName());
        tvTitle.setTextSize(15);
        box.addView(tvTitle);

        LinearLayout ctrl = new LinearLayout(this);
        ctrl.setOrientation(LinearLayout.HORIZONTAL);
        ctrl.setGravity(Gravity.CENTER);

        TextView btnPrev30 = btn("⏪30s", v -> { if (prepared) mp.seekTo(Math.max(0, mp.getCurrentPosition() - 30000)); });
        btnPlay = btn("▶", v -> toggle());
        TextView btnNext30 = btn("30s⏩", v -> { if (prepared) mp.seekTo(Math.min(mp.getDuration(), mp.getCurrentPosition() + 30000)); });
        ctrl.addView(btnPrev30); ctrl.addView(btnPlay); ctrl.addView(btnNext30);
        box.addView(ctrl);

        tvTime = new TextView(this);
        tvTime.setText("0:00 / 0:00");
        tvTime.setTextSize(12);
        box.addView(tvTime);

        seek = new SeekBar(this);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {}
            public void onStartTrackingTouch(SeekBar s) { userSeeking = true; }
            public void onStopTrackingTouch(SeekBar s) {
                userSeeking = false;
                if (prepared) mp.seekTo(s.getProgress());
            }
        });
        box.addView(seek, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(box);
        getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);

        try {
            mp = new MediaPlayer();
            if (path.toLowerCase().endsWith(".wv")) {
                // v1.39.1 WavPack：MediaPlayer 不认 .wv → wvunpack 现场解码成 WAV 缓存再播
                tvTitle.setText("🎵 " + file.getName() + " · 无损解码中…");
                new Thread(() -> {
                    File wav = new File(getCacheDir(), file.getName().replaceAll("(?i)\\.wv$", "") + ".wav");
                    // v1.39.2 校正文件配对提示
                    File wvc = new File(file.getParentFile(),
                            file.getName().replaceAll("(?i)\\.wv$", "") + ".wvc");
                    final String tag = wvc.exists() ? " · WavPack 无损(含校正)" : " · WavPack";
                    try {
                        Process p = new ProcessBuilder(
                                com.pigpress.core.engine.NativeTools.tool("wvunpack"),
                                "-q", "-y", path, "-o", wav.getAbsolutePath())
                                .redirectErrorStream(true).start();
                        int rc = p.waitFor();
                        runOnUiThread(() -> {
                            if (rc == 0 && wav.length() > 0) {
                                tvTitle.setText("🎵 " + file.getName() + tag);
                                startPlayback(wav.getAbsolutePath());
                            } else {
                                Toast.makeText(this, "WavPack 解码失败 (rc=" + rc + ")", Toast.LENGTH_LONG).show();
                                finish();
                            }
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> {
                            Toast.makeText(this, "解码异常: " + e.getMessage(), Toast.LENGTH_LONG).show();
                            finish();
                        });
                    }
                }, "wv-decode").start();
            } else {
                startPlayback(path);
            }
        } catch (Exception e) {
            Toast.makeText(this, "初始化失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
        }
        h.post(tick);
    }

    /** 装载数据源并异步准备 */
    private void startPlayback(String dataSource) {
        try {
            mp.setDataSource(dataSource);
            mp.setOnPreparedListener(this);
            mp.setOnCompletionListener(this);
            mp.setOnErrorListener(this);
            mp.prepareAsync();
        } catch (IOException e) {
            runOnUiThread(() -> {
                Toast.makeText(this, "打不开: " + e.getMessage(), Toast.LENGTH_LONG).show();
                finish();
            });
        }
    }

    private TextView btn(String text, android.view.View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(20);
        t.setGravity(Gravity.CENTER);
        t.setPadding(40, 20, 40, 20);
        t.setOnClickListener(l);
        return t;
    }

    private void toggle() {
        if (!prepared) return;
        if (mp.isPlaying()) { mp.pause(); btnPlay.setText("▶"); }
        else { mp.start(); btnPlay.setText("⏸"); }
    }

    private static String fmt(int ms) {
        return String.format(Locale.US, "%d:%02d", ms / 60000, (ms / 1000) % 60);
    }

    @Override public void onPrepared(MediaPlayer m) {
        prepared = true;
        seek.setMax(mp.getDuration());
        mp.start();
    }
    @Override public void onCompletion(MediaPlayer m) { mp.seekTo(0); mp.pause(); }
    @Override public boolean onError(MediaPlayer m, int what, int extra) {
        Toast.makeText(this, "播放错误: " + what, Toast.LENGTH_LONG).show();
        return true;
    }

    @Override protected void onDestroy() {
        h.removeCallbacks(tick);
        if (mp != null) { try { mp.release(); } catch (Throwable ignored) {} mp = null; }
        super.onDestroy();
    }
}
