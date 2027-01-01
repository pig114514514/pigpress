package com.pigpress.core.format;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 格式注册表 —— 压缩格式识别的单一真源。
 *
 * 血案背景（dev211）：isArchiveFile（按钮路由）与 FileAdapter.ARCHIVE_EXTS（图标）
 * 两处各维护一份白名单，对账时 10 个后缀漂移（有图标无按钮，paq8 解压缺失案）；
 * FileAdapter 分卷 .rNN 也不认（漂移二号）。本类收编全部静态后缀知识，
 * 原则：加格式只改这里，识别/图标/未来任何消费方一律从这张表取。
 *
 * 运行时动态后缀（PigpackManager 算法包）不在此表，仍由调用方叠加。
 */
public final class FormatRegistry {

    private FormatRegistry() {}

    /** 图片载体格式：单图容器永不算压缩包（jxl/avif 看图优先，见 v1.47.41） */
    private static final Set<String> IMAGE_PAYLOAD = set("jxl", "avif");

    /** 单层格式：.zip/.7z/... 直接命中（含 ZIP 变体识别车 apk/jar/ipa 等） */
    public static final Set<String> SIMPLE = set(
            // 常规
            "zip", "7z", "tar", "gz", "bz2", "bz3", "xz", "lz4", "zst", "lzma", "z",
            "bundle", // dev228: git bundle（读写，纯 Java GitBundleHandler）
            "rar", "rev", "cab", "arj", "cpio", "ar", "deb", "rpm", "iso", "lzh", "lha",
            // CLI 引擎族
            "sz", "lzo", "lrz", "bsc", "lz", "lzfse", "br", "knz", "pz", "lpaq",
            "zpaq", "paq8", "cmix",
            // ZIP 变体识别车（工单A）：本质全是 ZIP
            "apk", "jar", "ear", "war", "xpi", "u3p", "ipa",
            // 镜像/其他
            "chm", "swm", "wim", "vhdx", "erofs", "squashfs", "cramfs", "dmg"
    );

    /** TAR 复合后缀（.tar.gz 与 .tgz 等价对） */
    public static final Set<String> TAR_COMPOUND = set(
            "tar.gz", "tgz",
            "tar.bz2", "tbz2", "tbz",
            "tar.xz", "txz",
            "tar.zst", "tzst",
            "tar.lz4",
            "tar.lzma", "tlz",
            "tar.sz", "tar.br", "tar.lz"
    );

    /** 分卷卷号（rar 老式 .r00-.r99 / zip 老式 .z00-.z99 / WinRAR .partN.rar） */
    private static final Pattern RAR_VOL = Pattern.compile(".*\\.r\\d{2}$");
    private static final Pattern ZIP_VOL = Pattern.compile(".*\\.z\\d{2}$");
    private static final Pattern PART_RAR = Pattern.compile(".*\\.part\\d+\\.rar$");

    /** SIMPLE + TAR_COMPOUND 全集（给图标类等按后缀段匹配的消费方） */
    public static final Set<String> ALL_EXTS;
    static {
        Set<String> all = new HashSet<>(SIMPLE.size() + TAR_COMPOUND.size());
        all.addAll(SIMPLE);
        all.addAll(TAR_COMPOUND);
        ALL_EXTS = Collections.unmodifiableSet(all);
    }

    /** 判断文件名是否压缩包（静态部分；动态算法包后缀由调用方叠加） */
    public static boolean isArchive(String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.toLowerCase();
        String one = oneSeg(lower);   // 单段后缀（最后一段）
        if (one == null) return false;
        if (IMAGE_PAYLOAD.contains(one)) return false; // 图片载体优先看图
        if (SIMPLE.contains(one)) return true;         // x.zip.tar 以 .tar 结尾也算（对齐旧 endsWith 链）
        // dev279: 单段等价对（.tgz/.txz/.tbz2/.tbz/.tzst/.tlz）——dev224 收编时漏判的真回归：
        // 它们写在 TAR_COMPOUND 里，但单段文件名永远算不出"两段"，旧 endsWith 链本来就认
        if (TAR_COMPOUND.contains(one)) return true;
        // dev279: 通用分卷首卷 x.zip.001 / x.7z.001 — 基名递归判定；.002+ 不算（列表里只给首卷按钮）
        if (one.equals("001")) {
            int last = lower.lastIndexOf('.');
            if (last > 0 && isArchive(lower.substring(0, last))) return true;
        }
        String two = twoSeg(lower);   // 两段复合（tar.gz / part1.rar）
        if (two != null && TAR_COMPOUND.contains(two)) return true;
        if (RAR_VOL.matcher(lower).matches() || ZIP_VOL.matcher(lower).matches()
                || PART_RAR.matcher(lower).matches()) return true;
        if (isAlphaSplit(lower)) return true;   // dev279: split 字母序号分卷
        return false;
    }

    /**
     * dev279: 字母序号分卷（split 命令产物，MT 2.26.11 同款"直接打开 .tar.partaa"）——
     * 形态：x.tar.partaa / x.tar.aa / x.tar.gz.aa / x.7z.ab（前缀任意，序号 aa→zz，-a 3 时 aaa）。
     * 判定三件套：
     *  1. 末段后缀 = 全小写字母（2~10 位）；
     *  2. 该后缀**不是**已知单层后缀——这是关键：x.tar.gz / x.tar.br 的 "gz"/"br" 也是
     *     "归档 + 两字母"形态，纯正则必误判为分卷（重构白名单铁律再现）；
     *  3. 去掉末段后的基名本身是压缩包（递归 isArchive，深度有限）。
     * 只做静态判定；卷集合的枚举在调用方（需目录访问）。
     */
    public static boolean isAlphaSplit(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase();
        String one = oneSeg(lower);
        if (one == null || one.length() < 2 || one.length() > 10) return false;
        for (int i = 0; i < one.length(); i++) {
            char c = one.charAt(i);
            if (c < 'a' || c > 'z') return false;
        }
        if (SIMPLE.contains(one) || IMAGE_PAYLOAD.contains(one)) return false;
        int last = lower.lastIndexOf('.');
        if (last <= 0) return false;
        String base = lower.substring(0, last);
        if (isAlphaSplit(base)) return false;   // 分卷的分卷不算（x.tar.aa.aa）
        return isArchive(base);
    }

    /** 字母分卷的基名（x.tar.partaa → x.tar）；非字母分卷返回 null */
    public static String alphaSplitBase(String name) {
        if (!isAlphaSplit(name)) return null;
        int last = name.lastIndexOf('.');
        return name.substring(0, last);
    }

    /**
     * 字母分卷卷号序列（base26：aa, ab, … az, ba … zz），digits=序号位数。
     * split 的 -a 2（默认）/ -a 3 两种；-a 1 为 xa~zz 单字母。生成第 n 个序号。
     */
    public static String alphaSeq(int n, int digits) {
        char[] seq = new char[digits];
        java.util.Arrays.fill(seq, 'a');
        for (int i = 0; i < n; i++) {
            int p = digits - 1;
            while (p >= 0) { if (seq[p] < 'z') { seq[p]++; break; } seq[p] = 'a'; p--; }
            if (p < 0) return null;   // 超出 zz 上限
        }
        return new String(seq);
    }

    /** 图标类消费方：后缀段是否归压缩包（含 "tar." 多段前缀——调用方可能传整段后缀） */
    public static boolean isArchiveExt(String ext) {
        if (ext == null || ext.isEmpty()) return false;
        String e = ext.toLowerCase();
        if (e.startsWith("tar.")) return true;
        return ALL_EXTS.contains(e);
    }

    /** 单段后缀（最后一段；无点或点在末尾返回 null） */
    private static String oneSeg(String lower) {
        int last = lower.lastIndexOf('.');
        if (last < 0 || last == lower.length() - 1) return null;
        return lower.substring(last + 1);
    }

    /** 两段复合后缀（tar.gz / part1.rar；不存在返回 null） */
    private static String twoSeg(String lower) {
        int last = lower.lastIndexOf('.');
        if (last <= 0) return null;
        int prev = lower.lastIndexOf('.', last - 1);
        if (prev < 0) return null;
        return lower.substring(prev + 1);
    }

    private static Set<String> set(String... items) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(items)));
    }
}
