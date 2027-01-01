package com.pigpress.core.format;

import android.content.Context;

import com.pigpress.core.algo.PigAlgorithm;
import com.pigpress.core.algo.PigpackManager;
import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.media.NativeLib;

import java.io.File;
import java.util.Collections;
import java.util.List;

/**
 * 外部算法包 (.pigpack) 统一调度器。
 * <p>
 * 路由：CompressFormat.EXTERNAL_PACK → 本 handler。
 * 调用方先 activate(packId) 激活目标包（executor 单线程串行，状态安全），
 * 再走 CompressEngine.compress/extract。
 * <ul>
 * <li>java 型: DexClassLoader → PigAlgorithm 接口调用
 * <li>native 型: NativeLib.algoLoad(dlopen+dlsym 槽位缓存) → C ABI 调用
 * <li>cli 型: 暂不支持运行（OPPO exec 限制），安装时已提示
 * </ul>
 */
public class ExternalAlgoHandler implements IFormatHandler {

    /** 当前激活的外部包（compress/extract 前 set） */
    private static PigpackManager.PackInfo activePack;

    private final Context context;
    /** native 槽位缓存: packId → slot */
    private static final java.util.HashMap<String, Integer> nativeSlots = new java.util.HashMap<>();

    public ExternalAlgoHandler() {
        this.context = PigpackManager.context();
    }

    public static void activate(PigpackManager.PackInfo pack) {
        activePack = pack;
    }

    /** 当前激活包的输出扩展名（EXTERNAL_PACK 场景下替代 getExtension()） */
    public static String activeExtension() {
        return sniffExt(activePack);
    }

    /** 当前激活包显示名（日志/对话框用） */
    public static String activeName() {
        return activePack != null ? activePack.name : "外部算法包";
    }

    /** v1.47.4: 二进制懒加载兜底——jniLibs 没有时从 assets/blobs 现场解压（未启用算法=xz 储存） */
    private static File ensureBin(File payload) {
        if (payload != null && payload.isFile()) return payload;
        try {
            return com.pigpress.core.engine.BlobManager.ensure(payload.getName());
        } catch (Throwable t) {
            return payload;
        }
    }

    private static String sniffExt(PigpackManager.PackInfo pack) {
        return pack == null || pack.extension == null || pack.extension.isEmpty() ? ".bin" : pack.extension;
    }

    @Override
    public CompressFormat getFormat() {
        return CompressFormat.EXTERNAL_PACK;
    }

    @Override
    public void compress(String inputPath, String outputPath,
                         CompressConfig config, ProgressCallback callback) {
        PigpackManager.PackInfo pack = requirePack();
        if (pack == null) { callback.onComplete(outputPath, false, "未选择外部算法包"); return; }

        // 外部算法只收单文件 → 目录先打 TAR（内建能力复用）
        File input = new File(inputPath);
        File realInput = input;
        File tempTar = null;
        try {
            if (input.isDirectory()) {
                callback.onLog("  目录 → 先打 TAR（外部算法只收单文件流）");
                tempTar = File.createTempFile("pigpack_", ".tar", context.getCacheDir());
                TarHandler th = (TarHandler) com.pigpress.core.engine.CompressEngine
                        .getHandler(CompressFormat.TAR);
                CompressConfig tarCfg = new CompressConfig.Builder()
                        .format(CompressFormat.TAR).level(0).build();
                th.compress(inputPath, tempTar.getAbsolutePath(), tarCfg, callback);
                realInput = tempTar;
            }

            File out = new File(outputPath);
            int ret;
            if ("cli".equals(pack.type)) {
                // v1.45.0: cli 型执行通路 —— 仅内置包（payload 在 nativeLibraryDir，全机型可执行）
                if (!pack.builtin) {
                    callback.onComplete(outputPath, false,
                            "cli 型外装包受系统限制不可运行；本包已有内置版（随 APK 分发），请使用内置版");
                    return;
                }
                int lv = Math.max(1, Math.min(9, config.getLevel()));
                java.util.List<String> cmd = new java.util.ArrayList<>();
                cmd.add(ensureBin(pack.payload).getAbsolutePath());
                if (pack.argsCompress != null && !pack.argsCompress.isEmpty()) {
                    // v1.46.1: 参数模板（cjxl 等）—— {in}{out}{q}{e}{level}
                    for (String a : pack.argsCompress.split("\\s+")) cmd.add(expandArg(a, realInput.getAbsolutePath(), out.getAbsolutePath(), lv, config));
                } else {
                    cmd.add("-" + lv);
                    cmd.add(realInput.getAbsolutePath());
                    cmd.add(out.getAbsolutePath());
                }
                ret = runCli(cmd, pack, callback);
                // v1.47.27: .jpg 无损转码失败（reconstruction data 超限）→ 降级重试：去掉 JPEG 重建数据，像素仍无损
                if (ret != 0 && "cjxl".equals(pack.id)) {
                    String inLn = realInput.getName().toLowerCase();
                    boolean hasFlag = cmd.contains("--allow_jpeg_reconstruction=0");
                    if (!hasFlag && (inLn.endsWith(".jpg") || inLn.endsWith(".jpeg"))) {
                        callback.onLog("  重试: JPEG 重建数据超限，改用 --allow_jpeg_reconstruction=0（像素无损，仅不保留原始 JPG 字节级封装）");
                        java.util.List<String> cmd2 = new java.util.ArrayList<>(cmd);
                        cmd2.add("--allow_jpeg_reconstruction=0");
                        ret = runCli(cmd2, pack, callback);
                    }
                }
            } else if ("java".equals(pack.type)) {
                PigAlgorithm algo = PigpackManager.loadJava(pack.dir, pack.payload);
                if (algo == null) { callback.onComplete(outputPath, false, "算法加载失败（dex/接口不匹配）"); return; }
                callback.onLog("  引擎: " + algo.algorithmName() + " (Java)");
                algo.setProgressListener((cur, total, msg) ->
                        callback.onProgress(cur, total, msg != null ? msg : pack.name));
                ret = runJava(algo, realInput.getAbsolutePath(), out.getAbsolutePath(), config.getLevel());
            } else if ("native".equals(pack.type)) {
                int slot = nativeSlot(pack);
                if (slot < 0) {
                    callback.onComplete(outputPath, false,
                            "native 库加载失败（错误码 " + slot + "，详见日志）");
                    return;
                }
                callback.onLog("  引擎: " + pack.name + " " +
                        (NativeLib.algoVersion(slot) != null ? NativeLib.algoVersion(slot) : "") + " (C ABI)");
                callback.onProgress(0, -1, pack.name); // 外部 native 无进度协议
                ret = NativeLib.algoCompress(slot, realInput.getAbsolutePath(), out.getAbsolutePath(),
                        Math.max(1, Math.min(14, config.getLevel())));
            } else {
                callback.onComplete(outputPath, false, "cli 型外部包在此设备上不可运行（系统限制可执行文件）");
                return;
            }

            if (ret == 0 && out.exists() && out.length() > 0) {
                callback.onComplete(outputPath, true, "完成");
            } else {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                callback.onComplete(outputPath, false, ret == -99 ?
                        "外部算法 native 崩溃（已恢复，未带崩 App）" : "算法返回错误码 " + ret);
            }
        } catch (Throwable t) {
            callback.onComplete(outputPath, false, "外部算法异常: " + t.getMessage());
        } finally {
            if (tempTar != null) //noinspection ResultOfMethodCallIgnored
                tempTar.delete();
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        PigpackManager.PackInfo pack = requirePack();
        if (pack == null) { callback.onComplete(outputPath, false, "未选择外部算法包"); return; }

        try {
            // 解压到 <目录>/<去扩展名> 文件，若内层是 TAR 再展开
            File in = new File(inputPath);
            String base = in.getName().replaceFirst("[.][^.]+$", "");
            File outFile = new File(outputPath, base + ".bin");
            int ret;
            if ("cli".equals(pack.type)) {
                // v1.45.0: cli 型解压通路（仅内置包）
                if (!pack.builtin) {
                    callback.onComplete(outputPath, false, "cli 型外装包受系统限制不可运行，请使用内置版");
                    return;
                }
                java.util.List<String> cmd = new java.util.ArrayList<>();
                // v1.46.1: entryExtract（如 djxl）与参数模板支持
                File exe = ensureBin(pack.payload);
                if (pack.entryExtract != null && !pack.entryExtract.isEmpty())
                    exe = ensureBin(new File(pack.dir, pack.entryExtract));
                cmd.add(exe.getAbsolutePath());
                if (pack.argsExtract != null && !pack.argsExtract.isEmpty()) {
                    for (String a : pack.argsExtract.split("\\s+")) cmd.add(expandArg(a, inputPath, outFile.getAbsolutePath(), 0, null));
                } else {
                    cmd.add("-d");
                    cmd.add(inputPath);
                    cmd.add(outFile.getAbsolutePath());
                }
                ret = runCli(cmd, pack, callback);
            } else if ("java".equals(pack.type)) {
                PigAlgorithm algo = PigpackManager.loadJava(pack.dir, pack.payload);
                if (algo == null) { callback.onComplete(outputPath, false, "算法加载失败"); return; }
                callback.onLog("  引擎: " + algo.algorithmName() + " (Java)");
                algo.setProgressListener((cur, total, msg) ->
                        callback.onProgress(cur, total, msg != null ? msg : pack.name));
                ret = runJavaExtract(algo, inputPath, outFile.getAbsolutePath());
            } else if ("native".equals(pack.type)) {
                int slot = nativeSlot(pack);
                if (slot < 0) { callback.onComplete(outputPath, false, "native 库加载失败（" + slot + "）"); return; }
                callback.onProgress(0, -1, pack.name);
                ret = NativeLib.algoDecompress(slot, inputPath, outFile.getAbsolutePath());
            } else {
                callback.onComplete(outputPath, false, "cli 型外部包在此设备上不可运行");
                return;
            }
            if (ret != 0) { //noinspection ResultOfMethodCallIgnored
                outFile.delete();
                callback.onComplete(outputPath, false, ret == -99 ? "native 崩溃（已恢复）" : "算法错误码 " + ret);
                return;
            }

            // 内层是 TAR？→ 顺势展开成目录
            com.pigpress.core.format.FormatSniffer.Result sniff =
                    com.pigpress.core.format.FormatSniffer.sniffFile(outFile);
            if (".tar".equals(sniff.handlerExt)) {
                callback.onLog("  内层 TAR → 展开到目录");
                TarHandler th = (TarHandler) com.pigpress.core.engine.CompressEngine
                        .getHandler(CompressFormat.TAR);
                File tarDir = new File(outputPath, base);
                th.extract(outFile.getAbsolutePath(), tarDir.getAbsolutePath(), callback);
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
                return;
            }
            // 非 TAR：改名为原文件名（保留在 outDir）
            File finalFile = new File(outputPath, base + sniffExt(pack));
            //noinspection ResultOfMethodCallIgnored
            outFile.renameTo(finalFile);
            callback.onComplete(outputPath, true, "完成: " + finalFile.getName());
        } catch (Throwable t) {
            callback.onComplete(outputPath, false, "外部算法异常: " + t.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        return Collections.emptyList(); // 外部算法无归档结构协议
    }

    // ===== 内部 =====

    /**
     * v1.45.0: cli 型执行 —— ProcessBuilder 跑内置二进制（nativeLibraryDir，全机型可执行）。
     * 进度：CLI 无协议，走不定档；stderr/stdout 喂日志（paq8px 的 % 输出按 \b 切行去噪）。
     * 取消：destroy() 强杀进程，半成品由调用方清理。
     */
    /** v1.46.1: 参数模板展开 {in}{out}{q}{e}{level}。q/e 取自 config 的 AVIF 质量档（图片类插件复用），缺省 90/7 */
    private static String expandArg(String a, String in, String out, int level, CompressConfig cfg) {
        int q = cfg != null ? Math.max(1, Math.min(100, cfg.getAvifQuality())) : 90;
        int e = cfg != null ? Math.max(1, Math.min(9, cfg.getAvifSpeed() + 1)) : 7;
        // v1.47.27: 子串替换（原精确匹配只认独立 token，"-{level}" 这类拼接会被原样透传成字面量）
        return a.replace("{in}", in).replace("{out}", out)
                .replace("{q}", String.valueOf(q)).replace("{e}", String.valueOf(e))
                .replace("{level}", String.valueOf(level));
    }

    private int runCli(java.util.List<String> cmd, PigpackManager.PackInfo pack, ProgressCallback callback) {
        Process p = null;
        int ret;
        try {
            callback.onLog("  引擎: " + pack.name + " (CLI: " + new File(cmd.get(0)).getName() + " "
                    + cmd.get(1) + ")");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process fp = p;
            final ProgressCallback cb = callback;
            Thread t = new Thread(() -> {
                try (java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(fp.getInputStream()))) {
                    String line;
                    StringBuilder sb = new StringBuilder();
                    int ch;
                    while ((ch = r.read()) != -1) {
                        char c = (char) ch;
                        if (c == '\b') { // paq8px 进度用 \b 刷同一行
                            String s = sb.toString().trim();
                            sb.setLength(0);
                            if (!s.isEmpty() && s.contains("%")) {
                                try {
                                    double pct = Double.parseDouble(
                                            s.replaceAll(".*?([0-9.]+)%.*", "$1"));
                                    cb.onProgress((long) pct, 100, pack.name);
                                } catch (NumberFormatException ignored) { }
                            }
                        } else if (c == '\n') {
                            String s = sb.toString().trim();
                            sb.setLength(0);
                            if (!s.isEmpty()) cb.onLog("  | " + s);
                        } else sb.append(c);
                    }
                } catch (Throwable ignored) { }
            });
            t.setDaemon(true);
            t.start();
            // 轮询等待 + 取消响应（避免阻塞时无法取消）
            while (true) {
                try {
                    ret = p.exitValue();
                    break;
                } catch (IllegalThreadStateException still) {
                    if (callback.isCancelled()) {
                        p.destroy();
                        try { p.waitFor(); } catch (InterruptedException ignored) { }
                        return -99; // 与 native 崩溃共用"已恢复"语义，输出由调用方清理
                    }
                    Thread.sleep(200);
                }
            }
            try { t.join(1000); } catch (InterruptedException ignored) { }
            return ret;
        } catch (Throwable e) {
            if (p != null) p.destroy();
            callback.onLog("  ❌ CLI 执行异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return -98;
        }
    }

    private PigpackManager.PackInfo requirePack() {        return activePack;
    }

    private synchronized int nativeSlot(PigpackManager.PackInfo pack) {
        Integer slot = nativeSlots.get(pack.id);
        if (slot != null) return slot;
        int s = NativeLib.algoLoad(ensureBin(pack.payload).getAbsolutePath());
        if (s >= 0) nativeSlots.put(pack.id, s);
        return s;
    }

    /** 接口调用包一层：把回调的取消查询透传给算法实现 */
    private int runJava(PigAlgorithm algo, String in, String out, int level) {
        return algo.compress(in, out, level);
    }

    private int runJavaExtract(PigAlgorithm algo, String in, String out) {
        return algo.extract(in, out);
    }
}
