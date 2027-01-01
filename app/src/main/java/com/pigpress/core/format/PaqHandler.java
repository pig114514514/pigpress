package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.engine.NativeTools;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PAQ8 — paq8px v217 极限压缩（v1.47.37 转正为一等公民引擎）
 * 原 pigpack 内置包退役：CLI 直调 nativeLibraryDir/libpigpress_paq8.so，
 * 与 gz 等原生引擎同待遇（原生格式路由 / 面板参数 / 内存护栏）。
 * 注意：paq8px 自写归档文件（不走 stdout），显式 -o 风格传参；进度用 \b 刷行（参照 SevenZzRunner）。
 */
public class PaqHandler implements IFormatHandler {

    private static final Pattern PCT = Pattern.compile("(\\d+)%");

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.PAQ8;
    }

    /** paq8px 级别 0-12，护栏收 1-9（TA 钦定保守） */
    private static int level(CompressConfig config) {
        return Math.max(1, Math.min(9, config.getLevel()));
    }

    @Override
    public void compress(String inputPath, String outputPath,
                         CompressConfig config, ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (in.isDirectory()) { callback.onComplete(outputPath, false, "PAQ8 不支持目录，请先用 TAR 打包"); return; }
        if (!NativeTools.available("paq8")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("paq8")); return;
        }

        int lv = level(config);
        callback.onLog("PAQ8 引擎就绪 (paq8px v217) | 级别=-" + lv
            + " | 警告: 极慢+大内存，级别越高越狠");

        List<String> cmd = Arrays.asList(NativeTools.tool("paq8"),
            "-" + lv, inputPath, outputPath);

        List<String> r = run(cmd, in.length(), callback, "压缩中");
        int code = Integer.parseInt(r.get(0));
        if (code == 0 && new File(outputPath).exists()) {
            callback.onComplete(outputPath, true, null);
        } else {
            new File(outputPath).delete();
            // v1.47.48: 失败时把引擎输出末尾打出来（134 之类死码不再当哑谜）
            StringBuilder tail = new StringBuilder();
            for (int i = Math.max(1, r.size() - 3); i < r.size(); i++) {
                String ln = r.get(i).trim();
                if (ln.length() > 0) tail.append(ln).append(" | ");
            }
            callback.onLog("❌ 引擎末尾输出: " + tail);
            callback.onComplete(outputPath, false, code == -1 ? "已取消"
                : "paq8 失败 (退出码 " + code + (tail.length() > 0 ? " " + tail : "") + ")");
        }
    }

    @Override
    public void extract(String inputPath, String outputPath,
                           ProgressCallback callback) {
        File in = new File(inputPath);
        if (!in.exists()) { callback.onComplete(outputPath, false, "输入文件不存在"); return; }
        if (!NativeTools.available("paq8")) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool("paq8")); return;
        }

        // 输出推导：剥 .paq8 后缀；目标是目录则放归档同名裸文件进去
        String base = inputPath;
        if (base.toLowerCase().endsWith(".paq8")) base = base.substring(0, base.length() - 5);
        File out = new File(outputPath);
        if (out.isDirectory()) out = new File(outputPath, new File(base).getName());

        callback.onLog("PAQ8 解压就绪 (paq8px v217)");
        List<String> cmd = Arrays.asList(NativeTools.tool("paq8"),
            "-d", inputPath, out.getAbsolutePath());

        List<String> r = run(cmd, in.length() * 3, callback, "解压中");
        int code = Integer.parseInt(r.get(0));
        if (code == 0 && out.exists()) {
            callback.onComplete(out.getAbsolutePath(), true, null);
        } else {
            callback.onComplete(out.getAbsolutePath(), false, code == -1 ? "已取消"
                : "paq8 解压失败 (退出码 " + code + (r.size() > 1 ? " " + r.get(1) : "") + ")");
        }
    }

    /** 按字符读（\n\r\b 全分隔），抓百分数报进度——paq8px 进度用 \b 刷行 */
    private static List<String> run(List<String> cmd, long hintSize,
                                    ProgressCallback callback, String phase) {
        Process p = null;
        StringBuilder err = new StringBuilder();
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            java.io.Reader ir = new InputStreamReader(p.getInputStream());
            StringBuilder token = new StringBuilder();
            int ch, lastPct = -1;
            while ((ch = ir.read()) != -1) {
                if (ch == '\n' || ch == '\r' || ch == '\b') {
                    if (token.length() > 0) {
                        String line = token.toString();
                        token.setLength(0);
                        if (ch == '\n' && err.length() < 2000) {
                            if (err.length() > 0) err.append('\n');
                            err.append(line);
                        }
                        Matcher m = PCT.matcher(line);
                        int pct = -1;
                        while (m.find()) {
                            try { pct = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
                        }
                        if (pct >= 0 && pct <= 100 && hintSize > 0 && pct != lastPct) {
                            lastPct = pct;
                            callback.onProgress(hintSize * pct / 100, hintSize, phase + " " + pct + "%");
                        }
                    }
                } else {
                    token.append((char) ch);
                }
                if (callback.isCancelled()) {
                    p.destroyForcibly();
                    p.waitFor();
                    return Arrays.asList("-1", "已取消");
                }
            }
            int code = p.waitFor();
            return Arrays.asList(String.valueOf(code));
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return Arrays.asList("-2", e.getMessage() == null ? "进程异常" : e.getMessage());
        }
    }

    @Override
    public java.util.List<com.pigpress.core.engine.ArchiveEntry> listEntries(String archivePath) {
        // paq8 是整流压缩，无条目概念 — 返回单条目（还原原文件名，同 lrz 惯例）
        java.util.List<com.pigpress.core.engine.ArchiveEntry> entries = new ArrayList<>();
        File f = new File(archivePath);
        String name = f.getName().toLowerCase().endsWith(".paq8")
            ? f.getName().substring(0, f.getName().length() - 5) : f.getName() + ".out";
        entries.add(new com.pigpress.core.engine.ArchiveEntry(name, f.length() * 3, f.length(), false, 0));
        return entries;
    }
}
