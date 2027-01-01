package com.pigpress.core.bench;

import android.app.ActivityManager;
import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 压缩基准测试（设置页入口，v1.37.0 全家桶）
 *
 * 设计要点（2026-10-02）：
 * - 样本存 assets/bench/*.xz（428KB），首次运行解压到 App 私有目录
 * - 引擎参数抄自各正式 Handler（同一条压缩路径，数字才作数）
 * - 内存护栏：可用内存不足的引擎直接跳过并写明原因（1GB 字典关机教训，永不重演）
 * - 每个引擎独立进程 + 超时 + stderr 排水；随机样本做完整性参照
 * - 结果可导出 CSV（App 私有目录，用户经分享取走）
 * - 诚实声明：手机会降频，数值仅供同机横向对比，非实验室级
 */
public final class BenchManager {

    public static final class Result {
        public final String algo;
        public final int level;
        public final String sample;
        public long sizeIn, sizeOut;
        public double seconds;
        public boolean ok;
        public String note = "";

        Result(String algo, int level, String sample) {
            this.algo = algo; this.level = level; this.sample = sample;
        }

        public double mbps() {
            return seconds > 0 ? sizeIn / 1048576.0 / seconds : 0;
        }
    }

    public interface ProgressCb { void onMsg(String msg); }

    /** 单引擎定义：参数抄自对应正式 Handler */
    private static final class Engine {
        final String name;      // 工具名（NativeTools.tool 查找用）
        final String algo;      // 显示名
        final int level;
        final boolean toStdout; // true: -c 到 stdout → out.bin；false: args 里带 {out}
        final String[] args;    // {in} {out} 占位符
        final String[] samples; // 允许跑的样本
        final long minAvailMb;  // 低于该可用内存则跳过
        final int timeoutSec;

        Engine(String name, String algo, int level, boolean toStdout,
               String[] args, String[] samples, long minAvailMb, int timeoutSec) {
            this.name = name; this.algo = algo; this.level = level;
            this.toStdout = toStdout; this.args = args; this.samples = samples;
            this.minAvailMb = minAvailMb; this.timeoutSec = timeoutSec;
        }
    }

    private static final String[] ALL = {"text.txt", "log.txt", "bin.so", "rand.bin"};
    private static final String[] TEXT_ONLY = {"text.txt"};

    private static final Engine[] ENGINES = {
            new Engine("xz", "xz", 6, true,
                    new String[]{"-T0", "-6", "-c", "{in}"}, ALL, 150, 180),
            new Engine("libdeflate", "gzip", 12, true,
                    new String[]{"-12", "-c", "-k", "{in}"}, ALL, 60, 120),
            new Engine("brotli", "brotli", 9, true,
                    new String[]{"-q", "9", "-c", "{in}"}, ALL, 80, 180),
            new Engine("lzip", "lzip", 6, true,
                    new String[]{"-6", "-c", "{in}"}, ALL, 80, 180),
            new Engine("lzop", "lzop", 9, true,
                    new String[]{"-9", "-c", "{in}"}, ALL, 60, 120),
            new Engine("bzip3", "bzip3", 5, true,
                    new String[]{"-e", "-c", "{in}"}, ALL, 80, 180),
            new Engine("snzip", "snappy", 1, true,
                    new String[]{"-t", "framing2", "-k", "-c", "{in}"}, ALL, 60, 60),
            new Engine("ncompress", "compress", 1, true,
                    new String[]{"-c", "{in}"}, ALL, 40, 60),
            new Engine("pcompress", "pcompress", 7, true,
                    new String[]{"-c", "lzmaMt", "-l", "7", "{in}", "-"}, TEXT_ONLY, 200, 300),
            new Engine("zopfli", "zopfli", 15, true,
                    new String[]{"--gzip", "--i15", "-c", "{in}"}, TEXT_ONLY, 60, 300),
            new Engine("lpaq1", "lpaq1", 5, false,
                    new String[]{"5", "{in}", "{out}"}, TEXT_ONLY, 300, 300),
            new Engine("bsc", "bsc", 5, false,
                    new String[]{"e", "{in}", "{out}", "-b32m0e1"}, TEXT_ONLY, 300, 300),
            new Engine("lrzip", "lrzip", 7, false,
                    new String[]{"-L7", "-f", "-q", "-o", "{out}", "{in}"}, TEXT_ONLY, 250, 300),
    };

    private static final AtomicBoolean CANCELLED = new AtomicBoolean(false);

    public static void cancel() { CANCELLED.set(true); }

    /** 跑全套。返回 null=正常结束（结果追加进 results），否则返回错误说明 */
    public static String runAll(Context ctx, ProgressCb cb, List<Result> results) {
        CANCELLED.set(false);
        File dir;
        try {
            dir = prepareSamples(ctx, cb);
        } catch (Exception e) {
            return "样本准备失败: " + e.getMessage();
        }
        long availMb = availMemMb(ctx);
        cb.onMsg("可用内存 " + availMb + " MB，开始跑 " + ENGINES.length + " 个引擎…");

        for (Engine e : ENGINES) {
            if (CANCELLED.get()) break;
            if (!com.pigpress.core.engine.NativeTools.available(e.name)) {
                results.add(skip(e, ALL[0], "引擎缺失: " + e.name));
                continue;
            }
            if (availMb < e.minAvailMb) {
                for (String s : e.samples)
                    results.add(skip(e, s, "内存不足（需约 " + e.minAvailMb + " MB，现 "
                            + availMb + " MB），已护栏跳过"));
                continue;
            }
            for (String sample : e.samples) {
                if (CANCELLED.get()) break;
                File in = new File(dir, sample);
                Result r = new Result(e.algo, e.level, sample);
                r.sizeIn = in.length();
                cb.onMsg(e.algo + " -" + e.level + "  ←  " + sample
                        + "（" + (r.sizeIn / 1024) + " KB）");
                runOne(ctx, e, in, dir, r);
                results.add(r);
            }
        }
        return CANCELLED.get() ? "已取消" : null;
    }

    private static Result skip(Engine e, String sample, String why) {
        Result r = new Result(e.algo, e.level, sample);
        r.note = why;
        return r;
    }

    private static String tail(String s, int max) {
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() <= max ? s : "…" + s.substring(s.length() - max);
    }

    private static void runOne(Context ctx, Engine e, File in, File dir, Result r) {
        File out = new File(dir, "out_" + e.name + "_" + in.getName() + ".bin");
        out.delete();
        List<String> cmd = new ArrayList<>();
        cmd.add(com.pigpress.core.engine.NativeTools.tool(e.name));
        for (String a : e.args) {
            cmd.add(a.replace("{in}", in.getAbsolutePath())
                     .replace("{out}", out.getAbsolutePath()));
        }

        Process p = null;
        try {
            long t0 = System.nanoTime();
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            // 与 CliTool 同款：liblzo2 等依赖库靠 LD_LIBRARY_PATH 从 nativeLibDir 解析
            String libDir = com.pigpress.core.engine.NativeTools.nativeLibDir();
            if (libDir != null) pb.environment().put("LD_LIBRARY_PATH", libDir);
            if (e.toStdout) pb.redirectOutput(out); // stdout → out 文件
            else pb.redirectOutput(new File(dir, "devnull_" + e.name)); // file→file 引擎丢弃 stdout
            p = pb.start();
            final Process proc = p;
            // stderr 排水 + 留尾（失败原因诊断用）
            final StringBuilder errSb = new StringBuilder();
            Thread drain = new Thread(() -> {
                try (InputStream is = proc.getErrorStream()) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = is.read(b)) > 0) {
                        if (errSb.length() < 2048) errSb.append(new String(b, 0, n));
                    }
                } catch (Throwable ignored) { }
            });
            drain.setDaemon(true);
            drain.start();

            long deadline = System.currentTimeMillis() + e.timeoutSec * 1000L;
            while (true) {
                try {
                    p.exitValue();
                    break;
                } catch (IllegalThreadStateException still) {
                    if (System.currentTimeMillis() > deadline) {
                        p.destroyForcibly();
                        r.note = "超时（>" + e.timeoutSec + "s）";
                        return;
                    }
                    if (CANCELLED.get()) {
                        p.destroyForcibly();
                        r.note = "已取消";
                        return;
                    }
                    Thread.sleep(100);
                }
            }
            r.seconds = (System.nanoTime() - t0) / 1e9;
            r.sizeOut = out.exists() ? out.length() : 0;
            int rc = p.exitValue();
            if (rc != 0 || r.sizeOut == 0) {
                r.note = "rc=" + rc
                        + (r.sizeOut == 0 ? " 且零输出" : "")
                        + (errSb.length() > 0 ? " | " + tail(errSb.toString(), 160) : "");
            } else {
                r.ok = true;
            }
        } catch (Throwable t) {
            r.note = t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
            out.delete();
            new File(dir, "devnull_" + e.name).delete();
        }
    }

    /** 解压样本到私有目录（assets 里是 .xz，用 PigPress 自己的 xz 引擎解） */
    private static File prepareSamples(Context ctx, ProgressCb cb) throws Exception {
        File dir = new File(ctx.getExternalFilesDir(null), "bench_samples");
        dir.mkdirs();
        String xz = com.pigpress.core.engine.NativeTools.tool("xz");
        if (xz == null || !new File(xz).canExecute())
            throw new IllegalStateException("xz 引擎不可用");
        for (String s : ALL) {
            File target = new File(dir, s);
            if (target.exists() && target.length() > 0) continue; // 已解压
            cb.onMsg("解压样本 " + s + "…");
            File raw = new File(dir, s + ".xz");
            copyAsset(ctx, "bench/" + s + ".xz", raw);
            Process p = new ProcessBuilder(xz, "-d", "-c", raw.getAbsolutePath()).start();
            try (InputStream is = p.getInputStream();
                 OutputStream os = new FileOutputStream(target)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            p.waitFor();
            raw.delete();
            if (p.exitValue() != 0 || target.length() == 0)
                throw new IllegalStateException("样本解压失败: " + s);
        }
        return dir;
    }

    private static void copyAsset(Context ctx, String assetPath, File dst) throws Exception {
        try (InputStream is = ctx.getAssets().open(assetPath);
             OutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    private static long availMemMb(Context ctx) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.availMem / 1048576;
    }

    /** 生成 CSV 并写到私有目录，返回文件路径（供分享） */
    public static File exportCsv(Context ctx, List<Result> rs) throws Exception {
        File csv = new File(ctx.getExternalFilesDir(null), "bench_result_"
                + System.currentTimeMillis() + ".csv");
        try (FileOutputStream fos = new FileOutputStream(csv)) {
            fos.write(("algo,level,file,size_in,size_out,seconds,MBps,ok,note\n").getBytes());
            for (Result r : rs) {
                fos.write((r.algo + "," + r.level + "," + r.sample + "," + r.sizeIn + ","
                        + r.sizeOut + "," + String.format("%.3f", r.seconds) + ","
                        + String.format("%.2f", r.mbps()) + "," + r.ok + ",\""
                        + r.note.replace("\"", "'") + "\"\n").getBytes());
            }
        }
        return csv;
    }
}
