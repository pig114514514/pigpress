package com.pigpress.core.viewer;

import android.app.Activity;
import android.content.res.Configuration;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.MediaController;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;

/**
 * v1.39.0 内置视频播放器内核（MediaPlayer + SurfaceView + 系统控制条，零依赖）
 * - 进度记忆：同文件退出再进从上次位置继续
 * - 播放完自动 seek 到开头暂停
 */
public class VideoPlayerActivity extends Activity implements
        MediaPlayer.OnPreparedListener, MediaPlayer.OnCompletionListener,
        MediaPlayer.OnErrorListener, MediaController.MediaPlayerControl {

    private MediaPlayer mp;
    private MediaController mc;
    private SurfaceView sv;
    private File file;
    private boolean prepared = false;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        file = new File(getIntent().getStringExtra("path"));

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        sv = new SurfaceView(this);
        root.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        mc = new MediaController(this);
        mc.setAnchorView(root);

        mp = new MediaPlayer();
        try { mp.setDataSource(file.getAbsolutePath()); }
        catch (IOException e) {
            Toast.makeText(this, "打不开: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish(); return;
        }
        mp.setOnPreparedListener(this);
        mp.setOnCompletionListener(this);
        mp.setOnErrorListener(this);

        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                mp.setDisplay(h);
                mp.prepareAsync();
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
                // onPrepared 时 root 可能还没量完尺寸，这里补一次等比适配
                if (mp != null && prepared && mp.getVideoWidth() > 0 && w > 0) {
                    int vw = mp.getVideoWidth(), vh = mp.getVideoHeight();
                    FrameLayout root = (FrameLayout) sv.getParent();
                    float s = Math.min(root.getWidth() / (float) vw, root.getHeight() / (float) vh);
                    sv.setLayoutParams(new FrameLayout.LayoutParams(
                            (int)(vw * s), (int)(vh * s), android.view.Gravity.CENTER));
                }
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) {}
        });
    }

    @Override public void onPrepared(MediaPlayer m) {
        prepared = true;
        // v1.39.0 等比适配（SurfaceView 默认拉伸会变形）+ 常亮
        int vw = m.getVideoWidth(), vh = m.getVideoHeight();
        FrameLayout root = (FrameLayout) sv.getParent();
        if (vw > 0 && vh > 0 && root.getWidth() > 0 && root.getHeight() > 0) {
            float s = Math.min(root.getWidth() / (float) vw, root.getHeight() / (float) vh);
            sv.setLayoutParams(new FrameLayout.LayoutParams(
                    (int)(vw * s), (int)(vh * s), android.view.Gravity.CENTER));
        }
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 进度记忆（内存级，不落盘）
        if (savedPos > 0 && savedPos < m.getDuration()) m.seekTo(savedPos);
        m.start();
        mc.setMediaPlayer(this);
        mc.setEnabled(true);
        mc.show(0);
    }
    @Override public void onCompletion(MediaPlayer m) { m.seekTo(0); m.pause(); }
    @Override public boolean onError(MediaPlayer m, int what, int extra) {
        Toast.makeText(this, "播放错误: " + what + "（编码可能不支持）", Toast.LENGTH_LONG).show();
        return true;
    }

    private static int savedPos = 0;
    private static String savedPath = null;

    @Override protected void onPause() {
        if (prepared && file != null && file.getAbsolutePath().equals(String.valueOf(savedPath))) savedPos = mp.getCurrentPosition();
        savedPath = file != null ? file.getAbsolutePath() : null;
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (mp != null) { try { mp.release(); } catch (Throwable ignored) {} mp = null; }
        super.onDestroy();
    }

    @Override public void onBackPressed() { super.onBackPressed(); }

    // ===== MediaController.MediaPlayerControl =====
    public void start() { if (mp != null) mp.start(); }
    public void pause() { if (mp != null) mp.pause(); }
    public int getDuration() { return prepared ? mp.getDuration() : 0; }
    public int getCurrentPosition() { return prepared ? mp.getCurrentPosition() : 0; }
    public void seekTo(int i) { if (prepared) mp.seekTo(i); }
    public boolean isPlaying() { return prepared && mp.isPlaying(); }
    public int getBufferPercentage() { return 100; }
    public boolean canPause() { return true; }
    public boolean canSeekBackward() { return true; }
    public boolean canSeekForward() { return true; }
    public int getAudioSessionId() { return mp != null ? mp.getAudioSessionId() : 0; }

    @Override public boolean onTouchEvent(android.view.MotionEvent ev) {
        mc.show(3000);
        return super.onTouchEvent(ev);
    }
}
