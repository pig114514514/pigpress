package com.pigpress.core.engine;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 7zz 命令运行器（v1.33.0 加密功能配套）— ZipHandler / SevenZHandler 共用。
 * <p>
 * 与 WimHandler 内置 run 同源，增加三件事：
 * <ol>
 *   <li>stdout 百分比解析 → onProgress(N, 100, "…")（7zz 行内 " 12% 34% 文件名"，取最后一个数）</li>
 *   <li>退出码 2 + Wrong/encrypted 文案 → 明确的密码错误提示</li>
 *   <li>extract 走暂存目录合并（复用 ExtractOptions.mergeStaged，同名策略一致）</li>
 * </ol>
 * 约定：调用方拼好命令（含 -p 等参数），本类只管跑、报进度、报结果。
 */
public final class SevenZzRunner {

    private static final Pattern PCT = Pattern.compile("(\\d+)%");

    private SevenZzRunner() {}

    public static String tool() {
        return NativeTools.tool("7zz");
    }

    public static boolean available() {
        return NativeTools.available("7zz");
    }

    /**
     * 跑归档命令（a/x/t 均可）。
     *
     * @param cmd         完整命令（首位是 7zz 路径）
     * @param workDir     子进程工作目录（null=当前目录）
     * @param outputPath  onComplete 回报的产物路径
     * @param stageDir    非空 → 解压暂存目录，成功后按同名策略合并进 outputPath
     * @param callback    进度回调
     * @param what        失败提示前缀（如 "ZIP 加密压缩"）
     */
    public static void run(List<String> cmd, File workDir, String outputPath,
                            File stageDir, ProgressCallback callback, String what) {
        Process p = null;
        StringBuilder tail = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (workDir != null) pb.directory(workDir);
            pb.redirectErrorStream(true);
            p = pb.start();
            // v1.47.35: 7zz 进度用 \b 退格符在同一行刷（非 tty 输出无 \n），readLine 只认 \n
            // → 进度憋到最后才出。改按字符读，\n / \r / \b 都当分隔符；\b 段只是进度刷新，
            // 不进错误尾巴（会撑爆 600 字符缓存把真错误顶掉）。
            java.io.Reader ir = new InputStreamReader(p.getInputStream());
            StringBuilder token = new StringBuilder();
            int ch;
            while ((ch = ir.read()) != -1) {
                if (callback.isCancelled()) {
                    p.destroyForcibly();
                    if (stageDir != null) com.pigpress.core.engine.ExtractOptions.deleteTree(stageDir);
                    callback.onComplete(outputPath, false, "已取消");
                    return;
                }
                if (ch == '\n' || ch == '\r' || ch == '\b') {
                    if (token.length() > 0) {
                        String line = token.toString();
                        token.setLength(0);
                        boolean isRealLine = (ch == '\n');
                        if (isRealLine) {
                            if (tail.length() > 0) tail.append('\n');
                            tail.append(line);
                            if (tail.length() > 600) tail.delete(0, tail.length() - 600);
                        }
                        int pct = -1;
                        Matcher m = PCT.matcher(line);
                        while (m.find()) {
                            try { pct = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
                        }
                        if (pct >= 0 && pct <= 100) callback.onProgress(pct, 100, "7zz " + pct + "%");
                    }
                } else {
                    token.append((char) ch);
                }
            }
            if (token.length() > 0) {   // 收尾残段
                if (tail.length() > 0) tail.append('\n');
                tail.append(token);
                if (tail.length() > 600) tail.delete(0, tail.length() - 600);
            }
            int code = p.waitFor();
            if (code == 2 || tail.toString().toLowerCase().contains("wrong password")) {
                if (stageDir != null) com.pigpress.core.engine.ExtractOptions.deleteTree(stageDir);
                callback.onComplete(outputPath, false, "🔒 密码错误或加密数据损坏（" + what
                        + "）：" + firstErrLine(tail.toString()));
                return;
            }
            if (code != 0 && code != 1) {   // 1 = 警告，按惯例视为成功
                if (stageDir != null) com.pigpress.core.engine.ExtractOptions.deleteTree(stageDir);
                callback.onComplete(outputPath, false, what + "失败 (退出码 " + code + ")："
                        + firstErrLine(tail.toString()));
                return;
            }
            if (stageDir != null) {
                int before = countFiles(new File(outputPath));
                int staged = countFiles(stageDir);
                com.pigpress.core.engine.ExtractOptions.mergeStaged(stageDir, new File(outputPath), callback);
                int after = countFiles(new File(outputPath));
                callback.onLog("📦 暂存合并: 暂存区 " + staged + " 个文件 → 输出目录 " + before + " → " + after + " 个");
            }
            callback.onComplete(outputPath, true, null);
        } catch (Throwable e) {
            if (p != null) p.destroyForcibly();
            if (stageDir != null) com.pigpress.core.engine.ExtractOptions.deleteTree(stageDir);
            callback.onComplete(outputPath, false, what + "异常: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** v1.36.2 诊断: 递归统计文件数 */
    private static int countFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        File[] c = dir.listFiles();
        if (c == null) return 0;
        int n = 0;
        for (File f : c) {
            if (f.isDirectory()) n += countFiles(f); else n++;
        }
        return n;
    }

    /** 从输出尾部挑第一行像错误的（7-Zip 错误行带 ERROR/Data/CRC/Header/Wrong 字样） */
    private static String firstErrLine(String s) {
        if (s == null || s.isEmpty()) return "无输出";
        String[] lines = s.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            String low = l.toLowerCase();
            if (low.contains("error") || low.contains("wrong") || low.contains("crc")
                    || low.contains("header") || low.contains("unsupported")) return l;
        }
        return lines[lines.length - 1].trim().isEmpty() ? "无输出" : lines[lines.length - 1].trim();
    }

    /** 便捷：a 命令打包（目录→父目录+./名字 保持顶级条目名，单文件→绝对路径） */
    public static void archive(String inputPath, String outputPath, List<String> extraArgs,
                               ProgressCallback callback, String what) {
        File input = new File(inputPath);
        if (!input.exists()) {
            callback.onComplete(outputPath, false, "输入路径不存在");
            return;
        }
        if (!available()) {
            callback.onComplete(outputPath, false, what + "需要内置 7-Zip 引擎（7zz）");
            return;
        }
        // P0 审计修复 1.0：7zz a 会向已有 zip 追加，必须清场——但旧包是用户数据，
        // 改为压前改名暂存、成功后丢弃、失败还原，压缩失败不再丢旧包
        File oldFile = new File(outputPath);
        File stashed = null;
        if (oldFile.exists()) {
            stashed = new File(outputPath + ".pigold");
            if (stashed.exists()) stashed.delete();
            if (!oldFile.renameTo(stashed)) stashed = null; // 改名失败则退回旧逻辑（追加）
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(tool());
        cmd.add("a");
        cmd.add("-y");
        cmd.addAll(extraArgs);
        cmd.add(outputPath);
        File workDir = null;
        boolean contentRoot = inputPath.endsWith("/.");  // v1.37.8 按目录内容打包（多文件中转）
        if (input.isDirectory()) {
            if (contentRoot) {
                workDir = new File(inputPath).getAbsoluteFile().getParentFile();
                cmd.add(".");
            } else {
                cmd.add("./" + input.getName());
                workDir = input.getParentFile();
            }
        } else {
            cmd.add(input.getAbsolutePath());
        }
        final File stashFinal = stashed;
        run(cmd, workDir, outputPath, null, new ProgressCallback() {
            @Override public void onProgress(long current, long total, String message) {
                callback.onProgress(current, total, message);
            }
            @Override public void onComplete(String path, boolean ok, String msg) {
                if (ok) {
                    if (stashFinal != null && stashFinal.exists()) stashFinal.delete(); // 新包成功，旧包退役
                } else if (stashFinal != null && stashFinal.exists()) {
                    // 压缩失败：还原旧包（若半成品占位则先移走）
                    File half = new File(path);
                    if (half.exists()) half.delete();
                    stashFinal.renameTo(new File(path));
                }
                callback.onComplete(path, ok, msg);
            }
        }, what);
    }

    /** 便捷：x 命令解压（带 -p 密码；同名策略走暂存合并） */
    public static void extract(String inputPath, String outputPath, String password,
                               ProgressCallback callback, String what) {
        if (!available()) {
            callback.onComplete(outputPath, false, what + "需要内置 7-Zip 引擎（7zz）");
            return;
        }
        // v1.35.2 防御: 输出目录创建失败（如路径被同名文件占用）必须报错，不能让 7zz 无处落盘还报成功
        File outD = new File(outputPath);
        if (!outD.isDirectory() && !outD.mkdirs()) {
            callback.onComplete(outputPath, false, what + "失败：输出目录创建失败（路径被同名文件占用？）: " + outputPath);
            return;
        }
        boolean stage = com.pigpress.core.engine.ExtractOptions.needStaging();
        File workDir = stage ? com.pigpress.core.engine.ExtractOptions.stageDir() : null;
        if (stage && workDir == null) { stage = false; }
        List<String> cmd = new ArrayList<>();
        cmd.add(tool());
        cmd.add("x");
        cmd.add("-y");
        if (password != null && !password.isEmpty()) cmd.add("-p" + password);
        cmd.add("-o" + (stage ? workDir.getAbsolutePath() : outputPath));
        cmd.add(inputPath);
        // v1.36.2 诊断: 加密解压全链路追踪（真机"文件夹空"追凶）
        callback.onLog("⚙ stage=" + stage + " cmd=" + String.join(" ", cmd));
        run(cmd, null, outputPath, stage ? workDir : null, callback, what);
    }
}
