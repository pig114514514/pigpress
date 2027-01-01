package com.pigpress.core.engine;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;

import java.io.File;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/**
 * 归档转格式（PeaZip Convert 对标）— v1.41.0
 * 管线：输入归档 → 已有只读引擎解包到缓存临时区 → 已有压缩管线重压 → 输出新归档
 * 非破坏：输出新文件，原文件不动；临时区即用即清，失败也清
 *
 * C1：单文件转换 + 空间预检 + 失败回滚
 * C2：批量输入 + 分立/合并两种输出模式（合并=多散备份整合为一个归档）
 * C3：加密归档先要密码再进压缩阶段（解压阶段带密码，错密码直接中止清理）
 */
public final class ConvertManager {

    private ConvertManager() {}

    /** 完成回调（在任务线程上回调） */
    public interface Result { void onDone(boolean ok, String msg); }

    /**
     * @param inputs    待转换归档列表（已由 UI 层用 detectFormat 验证过可识别）
     * @param dstFmt    目标格式（必须可压缩）
     * @param level     目标压缩级别 0-9
     * @param password  解压密码（来源包加密时用；null/空 = 无密码）
     * @param merge     true=合并模式（所有输入解包后合成一个归档）；false=分立模式
     * @param outDir    输出目录（非临时区）
     * @param cacheDir  app 缓存目录（临时区根，用完即清）
     * @param cancelled 取消探测（每阶段之间轮询）
     * @param log       日志消费方
     */
    public static void convert(List<File> inputs, CompressFormat dstFmt, int level,
                               String password, boolean merge, File outDir, File cacheDir,
                               BooleanSupplier cancelled, Consumer<String> log, Result result) {
        File workRoot = new File(cacheDir, "convert_" + System.currentTimeMillis());
        StringBuilder okNames = new StringBuilder();
        try {
            if (inputs == null || inputs.isEmpty()) { result.onDone(false, "没有输入文件"); return; }
            if (!outDir.exists() && !outDir.mkdirs()) { result.onDone(false, "输出目录创建失败"); return; }

            // ── 空间预检：峰值 ≈ 解包后数据 + 新归档 ──
            long uncompressed = 0;
            boolean sizeKnown = true;
            for (File f : inputs) {
                CompressFormat src = com.pigpress.core.MainActivity.detectFormat(f.getName());
                List<ArchiveEntry> es = (src != null)
                        ? CompressEngine.listEntries(f.getAbsolutePath(), src) : null;
                if (es == null || es.isEmpty()) { sizeKnown = false; break; }
                for (ArchiveEntry e : es) if (!e.isDirectory()) uncompressed += Math.max(0, e.getSize());
            }
            long inTotal = 0;
            for (File f : inputs) inTotal += f.length();
            if (sizeKnown) {
                long need = (long) ((uncompressed + inTotal) * 1.15);
                long free = outDir.getUsableSpace();
                log.accept("📐 空间预检: 解包后约 " + human(uncompressed) + "，需峰值约 " + human(need)
                        + "，可用 " + human(free));
                if (free < need) {
                    result.onDone(false, "空间不足：需约 " + human(need) + "，可用仅 " + human(free));
                    return;
                }
            } else {
                log.accept("⚠ 无法预估解包体积（列表读取失败），跳过空间预检");
            }

            workRoot.mkdirs();
            File extractRoot = merge
                    ? new File(workRoot, "merge_src")
                    : workRoot;
            if (merge) extractRoot.mkdirs();

            // dev281: 清理上次崩溃留下的 .converting 半成品（转格式串行队列，此目录无并发进行中的转换；
            // 只删文件名含 .converting 的普通文件，防误删）
            File[] stale = outDir.listFiles();
            if (stale != null) for (File s : stale) {
                if (s.isFile() && s.getName().contains(".converting")) cleanup(s);
            }

            int n = inputs.size();
            for (int i = 0; i < n; i++) {
                if (cancelled.getAsBoolean()) throw new Exception("已取消");
                File in = inputs.get(i);
                log.accept("━━━━━━━━━━━━━━━━━━━━");
                log.accept("🔄 [" + (i + 1) + "/" + n + "] " + in.getName() + " → " + dstFmt.getDisplayName()
                        + (merge ? "（并入合并包）" : ""));

                // ── 阶段1：解包 ──
                CompressFormat src = com.pigpress.core.MainActivity.detectFormat(in.getName());
                if (src == null) throw new Exception("无法识别来源格式: " + in.getName());
                File stage = merge
                        ? new File(extractRoot, safeName(in.getName()) + "_" + i)
                        : new File(workRoot, "split_" + i);
                stage.mkdirs();
                CompressConfig ec = new CompressConfig.Builder().format(src).build();
                if (password != null && !password.isEmpty())
                    com.pigpress.core.engine.ExtractOptions.password = password;   // C3：解压阶段带密码
                final File fStage = stage;
                ProgressCallback ecb = wrap(log, cancelled, () -> cleanup(fStage));
                CompressEngine.extract(in.getAbsolutePath(), stage.getAbsolutePath(), ec, ecb);
                com.pigpress.core.engine.ExtractOptions.password = null;           // 用完即清，防串包
                // CompressEngine.extract 失败不抛异常，靠回调；这里用哨兵文件不优雅——
                // 改为检查：解压后 stage 里必须有内容
                if (!hasContent(stage)) throw new Exception("解包失败（" + in.getName()
                        + "）：文件可能损坏" + (password != null && !password.isEmpty() ? "或密码错误" : ""));

                // ── 阶段2：分立模式逐个重压 ──
                if (!merge) {
                    String base = stripExt(in.getName());
                    // dev281: 原子写——先压到 .converting 临时名，完成后再改名。
                    // 12-12 实锤：进程被杀（如别的功能崩了连带）时 7zz 子进程半途而亡，
                    // 留下"有大小无目录"的损坏假包（浏览 0 条目）。临时名让半成品可识别、可自清。
                    File tmp = uniqueOut(new File(outDir, base + ".converting" + dstFmt.getExtension()));
                    File finalName = new File(outDir, tmp.getName()
                            .replace(".converting", ""));   // 去掉临时标记后的最终名
                    File out = uniqueOut(finalName);
                    CompressConfig cc = new CompressConfig.Builder().format(dstFmt).level(level).build();
                    // tempDir+"/." 信号 = 按目录内容打包（避免壳目录）
                    ProgressCallback ccb = wrap(log, cancelled, () -> cleanup(tmp));
                    CompressEngine.compress(stage.getAbsolutePath() + "/.",
                            tmp.getAbsolutePath(), cc, ccb);
                    if (!tmp.exists() || tmp.length() == 0)
                        throw new Exception("重压失败（" + in.getName() + "）");
                    if (!tmp.renameTo(out))
                        throw new Exception("输出改名失败（" + out.getName() + "）");
                    cleanup(stage);
                    okNames.append(out.getName()).append("  ");
                }
            }

            // ── 阶段2b：合并模式统一打包 ──
            if (merge) {
                if (cancelled.getAsBoolean()) throw new Exception("已取消");
                String base = "合并_" + dstFmt.getDisplayName().replaceAll("\\s*\\(.*\\)", "")
                        + "_" + System.currentTimeMillis();
                // dev281: 原子写（同分立模式）
                File tmp = uniqueOut(new File(outDir, base + ".converting" + dstFmt.getExtension()));
                File out = uniqueOut(new File(outDir, tmp.getName().replace(".converting", "")));
                CompressConfig cc = new CompressConfig.Builder().format(dstFmt).level(level).build();
                ProgressCallback ccb = wrap(log, cancelled, () -> cleanup(tmp));
                CompressEngine.compress(extractRoot.getAbsolutePath() + "/.",
                        tmp.getAbsolutePath(), cc, ccb);
                if (!tmp.exists() || tmp.length() == 0) throw new Exception("合并打包失败");
                if (!tmp.renameTo(out)) throw new Exception("输出改名失败（" + out.getName() + "）");
                okNames.append(out.getName()).append("  ");
            }

            result.onDone(true, "转换完成: " + okNames.toString().trim());
        } catch (Throwable t) {
            result.onDone(false, t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        } finally {
            cleanup(workRoot);
        }
    }

    // ── 工具 ──

    private static ProgressCallback wrap(Consumer<String> log, BooleanSupplier cancelled, Runnable onFail) {
        return new ProgressCallback() {
            @Override public void onProgress(long c, long t, String m) { }
            @Override public void onLog(String msg) { log.accept(msg); }
            @Override public void onComplete(String path, boolean success, String error) {
                if (!success) log.accept("⚠ 子阶段报错: " + (error == null ? "未知" : error));
            }
            @Override public boolean isCancelled() { return cancelled.getAsBoolean(); }
        };
    }

    private static boolean hasContent(File dir) {
        File[] fs = dir.listFiles();
        return fs != null && fs.length > 0;
    }

    private static File uniqueOut(File f) {
        if (!f.exists()) return f;
        String name = f.getName(), ext = "", base = name;
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        for (int i = 2; i < 10000; i++) {
            File alt = new File(f.getParentFile(), base + " (" + i + ")" + ext);
            if (!alt.exists()) return alt;
        }
        return f;
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String safeName(String s) {
        return s.replaceAll("[^\\w\\u4e00-\\u9fa5.()（）-]", "_");
    }

    private static String human(long b) {
        if (b >= 1L << 30) return String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0);
        if (b >= 1L << 20) return String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0);
        if (b >= 1L << 10) return String.format(java.util.Locale.US, "%.1f KB", b / 1024.0);
        return b + " B";
    }

    static void cleanup(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] fs = f.listFiles();
                if (fs != null) for (File c : fs) cleanup(c);
            }
            f.delete();
        } catch (Throwable ignored) {}
    }
}
