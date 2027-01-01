package com.pigpress.core.algo;

import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * .pigpack 外部算法包管理器。
 * <p>
 * 包结构（ZIP 容器）：
 * <pre>
 *   manifest.json              必填，元数据
 *   payload/lib/arm64-v8a/x.so native 型载荷
 *   payload/classes.jar        java 型载荷（必须含 classes.dex）
 *   payload/bin/arm64-v8a/x    cli 型载荷（实验性）
 *   README.md                  可选
 * </pre>
 * <p>
 * 兼容性校验链（任何一关不过即拒装）：
 * manifest 完整性 → packFormat/接口版本 → id 合法性 → 类型载荷存在 →
 * native: ELF 是 arm64 ET_DYN；java: jar 含 classes.dex → 安装后实测加载。
 */
public final class PigpackManager {

    /** 接口版本：PigAlgorithm SPI + manifest packFormat 协商 */
    public static final int INTERFACE_VERSION = 1;
    private static final int PACK_FORMAT = 1;
    private static final String ABI = detectAbi();

    /** ABI 探测：Android 上取 SUPPORTED_ABIS[0]；裸 JVM（测试环境）兜底 arm64-v8a */
    private static String detectAbi() {
        try {
            return Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a";
        } catch (Throwable t) {
            return "arm64-v8a";
        }
    }

    // native 约定符号（dlsym 逐个检查，缺一拒装）
    public static final String[] NATIVE_SYMBOLS = {
            "pigpress_algo_name", "pigpress_algo_version",
            "pigpress_algo_compress", "pigpress_algo_decompress"
    };

    private PigpackManager() {}

    /** App 上下文（MainActivity.onCreate 里 init；算法目录/加载器要用） */
    private static Context appContext;
    public static void init(Context ctx) { appContext = ctx.getApplicationContext(); }
    public static Context context() {
        if (appContext == null) throw new IllegalStateException("PigpackManager 未初始化");
        return appContext;
    }

    /** 已安装包信息（扫描 algo/ 目录下每个含 manifest.json 的子目录） */
    public static final class PackInfo {
        public String id, name, version, type, extension, description, author;
        public int interfaceVersion;
        public File dir;        // 安装目录
        public File payload;    // 载荷文件绝对路径
        public boolean builtin; // v1.45.0: APK 内置包（payload 在 nativeLibraryDir，不可卸载）
        // v1.46.1: 参数模板（可选，cli 型）。{in}{out}{q}{e}{level} 占位
        public String argsCompress, argsExtract, entryExtract;
        public boolean uiHidden; // v1.46.1: 由专属格式 handler 承担 UI 的包（cjxl），不在压缩列表重复出现
        @Override public String toString() { return name + " v" + version + " [" + type + "]"; }
    }

    /**
     * v1.45.0 内置 pigpack：随 APK 分发，全机型可执行。
     * 机制：二进制改名 libpig_<id>.so 放 jniLibs/arm64-v8a → 系统解包到 nativeLibraryDir（唯一保证可执行的用户目录）；
     * manifest 放 assets/pigpack_builtin/<id>.json。只读不写，绕开 ColorOS 私有目录禁 exec 的限制。
     */
    private static List<PackInfo> listBuiltin(Context ctx) {
        List<PackInfo> list = new ArrayList<>();
        try {
            String[] names = ctx.getAssets().list("pigpack_builtin");
            if (names == null) return list;
            String libDir = ctx.getApplicationInfo() != null ? ctx.getApplicationInfo().nativeLibraryDir : null;
            if (libDir == null) return list;
            for (String n : names) {
                if (!n.endsWith(".json")) continue;
                try {
                    JSONObject j = new JSONObject(new String(
                            readAll(ctx.getAssets().open("pigpack_builtin/" + n)), StandardCharsets.UTF_8));
                    PackInfo p = new PackInfo();
                    p.id = j.optString("id"); p.name = j.optString("name");
                    p.version = j.optString("version"); p.type = j.optString("type");
                    p.extension = j.optString("extension"); p.description = j.optString("description");
                    p.author = j.optString("author"); p.interfaceVersion = j.optInt("interfaceVersion");
                    p.builtin = true;
                    p.dir = new File(libDir);
                    p.argsCompress = j.optString("argsCompress", null);
                    p.argsExtract = j.optString("argsExtract", null);
                    p.entryExtract = j.optString("entryExtract", null);
                    p.uiHidden = j.optBoolean("uiHidden", false);
                    String entry = j.optString("entry", "");
                    switch (p.type) {
                        case "cli": case "native":
                            // v1.47.4: 二进制可 blob 化（懒加载池）——jniLibs 没有就看 assets/blobs
                            String soName = "libpig_" + p.id.toLowerCase() + ".so";
                            File bin = new File(libDir, soName);
                            if (!bin.isFile() && com.pigpress.core.engine.BlobManager.hasBlob(soName))
                                bin = com.pigpress.core.engine.BlobManager.peek(soName); // 未解压态也算在册
                            p.payload = bin;
                            break;
                        default:
                            continue; // 内置只支持 cli/native（java 型走外装路径）
                    }
                    if (p.payload != null && (p.payload.isFile()
                            || com.pigpress.core.engine.BlobManager.hasBlob(p.payload.getName()))
                            && p.interfaceVersion == INTERFACE_VERSION) list.add(p);
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
        return list;
    }

    /** 校验+安装结果 */
    public static final class InstallResult {
        public boolean ok;
        public String error;
        public final List<String> checks = new ArrayList<>(); // 校验日志（UI 逐行展示）
        public PackInfo info;
        void check(boolean pass, String label) {
            checks.add((pass ? "✅ " : "❌ ") + label);
        }
    }

    /** 解析+校验一个 .pigpack 文件（不安装）。
     *  全程 ZipInputStream 流式读（不用 ZipFile——它基于 mmap，
     *  FUSE 存储 /storage/emulated/0 上 close/munmap 会抛 "close failed: EIO"） */
    public static InstallResult validate(File pack) {
        InstallResult r = new InstallResult();
        r.ok = false;
        try {
            if (!pack.isFile() || pack.length() == 0) { r.error = "文件不存在或为空"; return r; }
            r.check(true, "文件可读 (" + pack.length() / 1024 + " KB)");

            byte[] manifest = null;
            byte[] payloadHead = null;  // 载荷前 20B（ELF 校验用）
            byte[] javaJar = null;      // java 型 classes.jar 全量（查 dex 用）

            // 单趟流式扫描收集
            try (ZipInputStream zin = new ZipInputStream(
                    new BufferedInputStream(new FileInputStream(pack), 1 << 16))) {
                byte[] buf = new byte[1 << 16];
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    String n = e.getName();
                    if (e.isDirectory()) continue;
                    if (n.equals("manifest.json")) {
                        manifest = readAll(zin);
                    } else if (n.startsWith("payload/lib/" + ABI + "/")
                            || n.startsWith("payload/bin/" + ABI + "/")) {
                        payloadHead = new byte[20];
                        readFully(zin, payloadHead);
                    } else if (n.equals("payload/classes.jar")
                            || n.startsWith("payload/") && n.endsWith(".jar")) {
                        javaJar = readAll(zin);
                    }
                    // 排干当前 entry（getNextEntry 前必须读完，否则流错位）
                    while (zin.read(buf) > 0) { /* drain */ }
                }
            }

            if (manifest == null) { r.check(false, "缺 manifest.json"); r.error = "包结构错误"; return r; }
            r.check(true, "manifest.json 存在");

            JSONObject j = new JSONObject(new String(manifest, StandardCharsets.UTF_8));
            r.info = new PackInfo();
            r.info.id = j.optString("id", "");
            r.info.name = j.optString("name", "");
            r.info.version = j.optString("version", "");
            r.info.type = j.optString("type", "");
            r.info.extension = j.optString("extension", "");
            r.info.description = j.optString("description", "");
            r.info.author = j.optString("author", "");
            r.info.interfaceVersion = j.optInt("interfaceVersion", 0);
            String entry = j.optString("entry", "");

            int packFormat = j.optInt("packFormat", 0);
            r.check(packFormat == PACK_FORMAT, "包格式 v" + packFormat + "（App 支持 v" + PACK_FORMAT + "）");
            if (packFormat != PACK_FORMAT) { r.error = "包格式版本不兼容"; return r; }
            r.check(r.info.interfaceVersion == INTERFACE_VERSION,
                    "接口版本 v" + r.info.interfaceVersion + "（App 实现 v" + INTERFACE_VERSION + "）");
            if (r.info.interfaceVersion != INTERFACE_VERSION) { r.error = "接口版本不兼容，需更新 App 或包"; return r; }

            if (!r.info.id.matches("[a-z0-9_-]{2,24}") || r.info.id.startsWith("_") || r.info.id.startsWith("-")) {
                r.check(false, "算法 id 非法: '" + r.info.id + "'（限小写字母/数字/下划线）");
                r.error = "manifest 字段非法"; return r;
            }
            if (r.info.name.isEmpty() || r.info.version.isEmpty()) {
                r.check(false, "name/version 字段缺失"); r.error = "manifest 字段缺失"; return r;
            }
            if (!r.info.extension.matches("\\.[a-z0-9]{1,8}")) {
                r.check(false, "extension 非法: '" + r.info.extension + "'（形如 .xxx）");
                r.error = "manifest 字段非法"; return r;
            }
            r.check(true, "id=" + r.info.id + " " + r.info.name + " v" + r.info.version);

            // 载荷校验（按类型分派，用收集到的数据）
            String payloadName;
            switch (r.info.type) {
                case "native": {
                    payloadName = "payload/lib/" + ABI + "/" + entry;
                    if (payloadHead == null) { r.check(false, "缺载荷 " + payloadName); r.error = "载荷缺失"; return r; }
                    byte[] elfHead = payloadHead;
                    boolean magic = elfHead[0] == 0x7F && elfHead[1] == 'E' && elfHead[2] == 'L' && elfHead[3] == 'F';
                    boolean is64 = magic && (elfHead[4] & 0xFF) == 2;
                    boolean isArm64 = magic && (elfHead[18] & 0xFF) == 0xB7 && (elfHead[19] & 0xFF) == 0x00; // EM_AARCH64=183
                    boolean isDyn = magic && (elfHead[16] & 0xFF) == 0x03 && (elfHead[17] & 0xFF) == 0x00;    // ET_DYN=3
                    r.check(isArm64 && is64 && isDyn,
                            "ELF 校验: " + (magic ? (isArm64 ? ABI : "非 arm64!") : "非 ELF 文件") + " " + (isDyn ? "动态库" : "类型异常"));
                    if (!(isArm64 && is64 && isDyn)) { r.error = "ABI 不兼容（仅支持 " + ABI + "）"; return r; }
                    break;
                }
                case "java": {
                    payloadName = "payload/" + (entry.isEmpty() ? "classes.jar" : entry);
                    if (javaJar == null) { r.check(false, "缺载荷 " + payloadName); r.error = "载荷缺失"; return r; }
                    // jar 内必须含 classes.dex（Android 只能加载 DEX，普通 class jar 不行）
                    boolean hasDex = zipContainsEntry(new java.io.ByteArrayInputStream(javaJar), "classes.dex");
                    r.check(hasDex, "jar 含 classes.dex（Android 不支持纯 class jar）");
                    if (!hasDex) { r.error = "java 载荷必须为 dex jar（用 d8 转换）"; return r; }
                    break;
                }
                case "cli": {
                    payloadName = "payload/bin/" + ABI + "/" + entry;
                    if (payloadHead == null) { r.check(false, "缺载荷 " + payloadName); r.error = "载荷缺失"; return r; }
                    r.check(true, "⚠️ cli 型：受 ROM 限制（app 私有目录可能禁 exec），实验性支持");
                    break;
                }
                default:
                    r.check(false, "未知类型: '" + r.info.type + "'（native/java/cli）");
                    r.error = "manifest type 非法"; return r;
            }
            r.info.payload = new File(payloadName); // 相对路径，安装后替换为绝对路径
            r.ok = true;
            return r;
        } catch (Exception e) {
            r.ok = false; // 兜底：任何异常都不得让 ok=true 的包带病通过（曾出现"安装成功+错误"的精分日志）
            r.error = "解析失败: " + e.getMessage();
            r.check(false, r.error);
            return r;
        }
    }

    /** 安装（校验通过后）：解压载荷到 files/algo/<id>/，并做实测加载 */
    public static InstallResult install(Context ctx, File pack) {
        InstallResult r = validate(pack);
        if (!r.ok) return r;
        File dir = new File(ctx.getFilesDir(), "algo/" + r.info.id);
        try {
            deleteRecursive(dir);
            if (!dir.mkdirs()) throw new IOException("无法创建 " + dir);

            try (ZipInputStream zin = new ZipInputStream(new BufferedInputStream(new FileInputStream(pack), 1 << 16))) {
                ZipEntry e;
                byte[] buf = new byte[1 << 16];
                while ((e = zin.getNextEntry()) != null) {
                    String n = e.getName();
                    if (e.isDirectory() || n.contains("..")) continue;
                    File out = new File(dir, n);
                    if (!out.getParentFile().exists() && !out.getParentFile().mkdirs()) throw new IOException("无法创建目录");
                    try (OutputStream os = new FileOutputStream(out)) {
                        int c;
                        while ((c = zin.read(buf)) > 0) os.write(buf, 0, c);
                    }
                    if (n.startsWith("payload/bin/")) { // cli 型载荷需要可执行位
                        //noinspection ResultOfMethodCallIgnored
                        out.setExecutable(true, false);
                    }
                }
            }
            // 载荷绝对路径 + 权限
            r.info.payload = new File(dir, r.info.payload.getPath());
            r.info.dir = dir;
            //noinspection ResultOfMethodCallIgnored
            r.info.payload.setReadable(true, false);

            r.check(true, "已安装到 " + dir.getAbsolutePath());

            // 实测加载（最后一关）
            if ("java".equals(r.info.type)) {
                PigAlgorithm algo = loadJava(dir, r.info.payload);
                r.check(algo != null, "DexClassLoader 实测加载" + (algo != null ? ": " + algo.algorithmName() : "失败"));
                if (algo == null) { r.ok = false; r.error = "入口类未实现 PigAlgorithm 接口（类名约定 com.pigpress.algo.<id>.MainAlgorithm）"; deleteRecursive(dir); return r; }
            } else if ("native".equals(r.info.type)) {
                // 安装时实测 dlopen+dlsym：四符号不全的库当场拒绝（NativeLib 未加载则标记待验证）
                try {
                    if (com.pigpress.core.media.NativeLib.isLoaded()) {
                        int slot = com.pigpress.core.media.NativeLib.algoLoad(r.info.payload.getAbsolutePath());
                        String nm = slot >= 0 ? com.pigpress.core.media.NativeLib.algoName(slot) : null;
                        r.check(slot >= 0, "dlopen+dlsym 实测" + (slot >= 0 ? ": " + nm : " 失败（符号缺失或依赖不全）"));
                        if (slot < 0) {
                            r.ok = false;
                            r.error = "native 载荷未导出 pigpress_algo_* 四符号（dlopen 错误码 " + slot + "）";
                            deleteRecursive(dir);
                            return r;
                        }
                    } else {
                        String lerr = com.pigpress.core.media.NativeLib.getLoadError();
                        r.check(true, "NativeLib 未就绪"
                                + (lerr != null && !lerr.isEmpty() ? ": " + lerr : "（预热中）")
                                + "，首次使用时做 dlopen 校验");
                    }
                } catch (Throwable t) {
                    r.check(false, "native 实测异常: " + t.getMessage());
                }
            }
            return r;
        } catch (Exception e) {
            deleteRecursive(dir);
            r.ok = false;
            r.error = "安装失败: " + e.getMessage();
            r.check(false, r.error);
            return r;
        }
    }

    /** 扫描已安装包 */
    public static List<PackInfo> listInstalled(Context ctx) {
        List<PackInfo> list = new ArrayList<>();
        File root = new File(ctx.getFilesDir(), "algo");
        File[] dirs = root.listFiles();
        // v1.47.3 fix: 目录不存在只说明没装过外装包，内置包仍须上榜
        // （原 if (dirs == null) return list 会把内置 paq8/cjxl/lziprecover 全吞掉）
        if (dirs != null) {
        for (File d : dirs) {
            if (!d.isDirectory()) continue;
            File mf = new File(d, "manifest.json");
            if (!mf.isFile()) continue;
            try {
                JSONObject j = new JSONObject(new String(readAll(new FileInputStream(mf)), StandardCharsets.UTF_8));
                PackInfo p = new PackInfo();
                p.id = j.optString("id"); p.name = j.optString("name");
                p.version = j.optString("version"); p.type = j.optString("type");
                p.extension = j.optString("extension"); p.description = j.optString("description");
                p.author = j.optString("author"); p.interfaceVersion = j.optInt("interfaceVersion");
                p.dir = d;
                String entry = j.optString("entry", "");
                switch (p.type) {
                    case "native": p.payload = new File(d, "payload/lib/" + ABI + "/" + entry); break;
                    case "java":   p.payload = new File(d, "payload/" + (entry.isEmpty() ? "classes.jar" : entry)); break;
                    case "cli":    p.payload = new File(d, "payload/bin/" + ABI + "/" + entry); break;
                }
                if (p.payload != null && p.payload.isFile() && p.interfaceVersion == INTERFACE_VERSION) list.add(p);
            } catch (Exception ignored) {
                // 坏包直接跳过（不拖垮列表）
            }
        }
        } // v1.47.3 fix: dirs != null 收口
        // v1.45.0: 追加 APK 内置包（同 id 时外装包优先，可覆盖升级）
        try {
            List<PackInfo> builtin = listBuiltin(ctx);
            for (PackInfo b : builtin) {
                boolean dup = false;
                for (PackInfo e : list) {
                    if (e.id.equals(b.id)) {
                        dup = true;
                        // v1.46.2: 双轨通道——外装 cli 包同 id 覆盖【元数据】（版本/参数模板/文案），
                        // 但二进制仍执行内置的（nativeLibraryDir 是唯一保证可执行的位置）
                        if ("cli".equals(e.type)) {
                            e.payload = b.payload; e.dir = b.dir; e.builtin = true;
                        }
                        break;
                    }
                }
                if (!dup) list.add(b);
            }
        } catch (Exception ignored) { }
        return list;
    }

    public static void uninstall(PackInfo p) {
        if (p.builtin) return; // 内置包不可卸载（随 APK 走）
        deleteRecursive(p.dir);
    }

    /** java 型运行时加载：DexClassLoader → 入口类 → PigAlgorithm 实例 */
    public static PigAlgorithm loadJava(File packDir, File dexJar) {
        try {
            File optDir = new File(packDir, "odex");
            //noinspection ResultOfMethodCallIgnored
            optDir.mkdirs();
            ClassLoader cl = new dalvik.system.DexClassLoader(
                    dexJar.getAbsolutePath(), optDir.getAbsolutePath(), null, PigpackManager.class.getClassLoader());
            // 入口类名约定：com.pigpress.algo.<id>.MainAlgorithm
            String id = packDir.getName();
            String[] candidates = {
                    "com.pigpress.algo." + id + ".MainAlgorithm",
                    "com.pigpress.algo.MainAlgorithm"
            };
            for (String cn : candidates) {
                try {
                    Class<?> c = cl.loadClass(cn);
                    if (PigAlgorithm.class.isAssignableFrom(c)) {
                        return (PigAlgorithm) c.getDeclaredConstructor().newInstance();
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ===== 内部 =====

    private static boolean zipContainsEntry(InputStream jarStream, String name) throws IOException {
        try (ZipInputStream zin = new ZipInputStream(jarStream)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.getName().equals(name)) return true;
            }
        }
        return false;
    }

    /** 循环读满 len 字节（ZipInputStream 单次 read 可能少于请求量） */
    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) break; // entry 意外结束
            off += n;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    public static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursive(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
