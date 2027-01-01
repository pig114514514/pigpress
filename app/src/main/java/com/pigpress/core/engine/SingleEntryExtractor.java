package com.pigpress.core.engine;

import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.format.ZipHandler;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * v1.37.7 单条目解压 — 压缩包浏览里点文件直接取出，不用解整个包。
 *
 * 双引擎策略：
 * <ol>
 *   <li>ZIP → java.util.zip.ZipFile 随机访问直读（大包也秒取），编码联动
 *       ZipHandler.pickCharset（UTF-8/GBK 自动检测 + 强制档）</li>
 *   <li>其余格式 → 7zz "e 包 -so 条目名" 写 stdout，重定向到目标文件；
 *       进度报 stderr 百分比之外不细究，完成后按实际大小回报</li>
 * </ol>
 * stdout 型（.gz/.xz/.br 等单流格式）浏览器本来就不列条目，天然到不了这里。
 */
public final class SingleEntryExtractor {

    private SingleEntryExtractor() {}

    public static void extract(String archivePath, CompressFormat format,
                               String entryName, long expectedSize,
                               File outFile, ProgressCallback callback) {
        try {
            if (format == CompressFormat.ZIP) {
                extractZip(archivePath, entryName, expectedSize, outFile, callback);
            } else {
                extract7zz(archivePath, entryName, outFile, callback);
            }
        } catch (Throwable t) {
            callback.onComplete(outFile.getAbsolutePath(), false,
                    "单条目解压异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** ZIP 直读：随机访问，不扫前面的数据 */
    private static void extractZip(String archivePath, String entryName, long expectedSize,
                                   File outFile, ProgressCallback callback) throws Exception {
        java.nio.charset.Charset cs = ZipHandler.pickCharset(archivePath);
        try (ZipFile zf = new ZipFile(new File(archivePath), cs)) {
            ZipEntry ze = zf.getEntry(entryName);
            if (ze == null) {
                // "./" 前缀等命名差异兜底：遍历比对规范化名
                Enumeration<? extends ZipEntry> it = zf.entries();
                String want = normalize(entryName);
                while (it.hasMoreElements()) {
                    ZipEntry cand = it.nextElement();
                    if (normalize(cand.getName()).equals(want)) { ze = cand; break; }
                }
            }
            if (ze == null) {
                callback.onComplete(outFile.getAbsolutePath(), false, "包内未找到该条目: " + entryName);
                return;
            }
            try (InputStream in = zf.getInputStream(ze); OutputStream out = new FileOutputStream(outFile)) {
                copy(in, out, ze.getSize() > 0 ? ze.getSize() : expectedSize, callback, "zip");
            }
            callback.onLog("✅ 单条目解压(zip直读): " + ze.getName() + " → " + outFile.getName());
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        }
    }

    /** 其余格式走 7zz e -so（stdout 流重定向到目标文件） */
    private static void extract7zz(String archivePath, String entryName,
                                   File outFile, ProgressCallback callback) throws Exception {
        String tool = SevenZzRunner.tool();
        if (tool == null || !SevenZzRunner.available()) {
            callback.onComplete(outFile.getAbsolutePath(), false, "7zz 引擎不可用，可解压全部后取用该条目");
            return;
        }
        callback.onProgress(0, 1, "7zz 单条目解压中…");
        ProcessBuilder pb = new ProcessBuilder(tool, "e", archivePath, "-so", entryName);
        pb.redirectOutput(outFile);
        pb.redirectErrorStream(false);
        Process p = pb.start();
        // stderr 收尾 600 字符做错误定位；7zz 加密会向 stderr/终端要密码，EOF 后自动报错退出，不会挂死
        StringBuilder tail = new StringBuilder();
        new Thread(() -> {
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getErrorStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (tail.length() > 0) tail.append('\n');
                    tail.append(line);
                    if (tail.length() > 600) tail.delete(0, tail.length() - 600);
                }
            } catch (Throwable ignored) {}
        }).start();
        int code = p.waitFor();
        if (callback.isCancelled()) {
            p.destroyForcibly();
            outFile.delete();
            callback.onComplete(outFile.getAbsolutePath(), false, "已取消");
            return;
        }
        if (code != 0 && code != 1) {   // 1 = 警告，按 SevenZzRunner 惯例视为成功
            outFile.delete();
            String err = tail.toString();
            if (err.toLowerCase().contains("wrong password") || code == 2)
                err = "🔒 密码错误或加密数据损坏";
            callback.onComplete(outFile.getAbsolutePath(), false,
                    "7zz 单条目解压失败 (退出码 " + code + ")：" + firstErrLine(err));
            return;
        }
        if (outFile.length() == 0 && !tail.toString().isEmpty()) {
            outFile.delete();
            callback.onComplete(outFile.getAbsolutePath(), false,
                    "7zz 未产出数据：" + firstErrLine(tail.toString()));
            return;
        }
        callback.onProgress(1, 1, "完成");
        callback.onLog("✅ 单条目解压(7zz): " + entryName + " → " + outFile.getName()
                + " (" + outFile.length() + " 字节)");
        callback.onComplete(outFile.getAbsolutePath(), true, null);
    }

    private static void copy(InputStream in, OutputStream out, long total,
                             ProgressCallback callback, String tag) throws Exception {
        byte[] buf = new byte[65536];
        long done = 0;
        int len;
        while ((len = in.read(buf)) > 0) {
            if (callback.isCancelled()) throw new CompressCancelledException();
            out.write(buf, 0, len);
            done += len;
            if (total > 0) callback.onProgress(done, total, tag + " " + (done * 100 / total) + "%");
        }
    }

    /** 去掉 "./" 前缀和首部 "/"，用于条目名匹配 */
    private static String normalize(String name) {
        String n = name;
        while (n.startsWith("./")) n = n.substring(2);
        while (n.startsWith("/")) n = n.substring(1);
        return n;
    }

    private static String firstErrLine(String s) {
        if (s == null || s.isEmpty()) return "无输出";
        String[] lines = s.split("\n");
        for (String l : lines) {
            String u = l.toUpperCase();
            if (u.contains("ERROR") || u.contains("CANNOT") || u.contains("WRONG")) return l;
        }
        return lines[lines.length - 1];
    }
}
