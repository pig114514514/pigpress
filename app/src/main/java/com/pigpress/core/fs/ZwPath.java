package com.pigpress.core.fs;

import java.io.File;

/**
 * dev283: 零宽路径混淆层 —— Android/data 受限树的 MT 同款通道（12-12 实测定案）。
 *
 * 原理（dev278+dev282 双探针实证，ColorOS 15 / PJH110）：
 *  - FUSE 对 /Android/data 的拦截正则匹配"纯路径"——路径段插零宽字符（U+200B 等）后
 *    正则不命中 → 不再 EACCES；
 *  - FUSE 大小写折叠（casefold）会剥掉零宽字符命中真目录 → open/read/write/stat 全通
 *    （dev282 锚点实验：三变体读 3/3、stat 3/3、写 3/3）；
 *  - 唯一剩下的闸是 readdir 枚举层（零宽路径列目录仍为空）→ 枚举由上层包名合成列表
 *    （MainActivity dev269）负责，不依赖 readdir。
 *
 * 使用约束：
 *  - 只混淆 /Android/data/<pkg>/... 深度（含 pkg 层）；/Android/data 根自身不混淆
 *    （它的枚举走包名合成，不需要直达）；
 *  - 显示路径一律 strip() 剥零宽，防止隐形字符进剪贴板坑人；
 *  - File API 在零宽路径上行为与普通路径一致（实测），压缩引擎（7zz 子进程）收到的
 *    UTF-8 参数同样被 FUSE casefold —— 理论通，待真机解压实测确认。
 */
public final class ZwPath {

    private ZwPath() {}

    /** 默认变体 U+200B（dev282 实测三变体全通，任选其一） */
    public static final char ZW = '\u200B';

    /** 判定路径是否已带零宽（任一变体） */
    public static boolean hasZw(String p) {
        return p != null && (p.indexOf('\u200B') >= 0 || p.indexOf('\u200D') >= 0 || p.indexOf('\u200C') >= 0);
    }

    /** 剥全部零宽字符 —— 显示/复制/拼接真路径用 */
    public static String strip(String p) {
        if (p == null) return null;
        return p.replace("\u200B", "").replace("\u200D", "").replace("\u200C", "");
    }

    /**
     * /storage/emulated/0/Android/data/<pkg>[...] 树内的路径 → 零宽混淆版 File。
     * Android/data 根自身、树外路径原样返回；已带零宽的原样返回。
     */
    public static File zw(File f) {
        String p = f.getAbsolutePath();
        if (hasZw(p)) return f;
        int i = p.indexOf("/Android/data/");
        if (i < 0) return f;
        String deeper = p.substring(i + 14);   // "data/" 之后的 <pkg>[...]
        if (deeper.isEmpty()) return f;        // 根不混淆
        String zwP = p.substring(0, i) + "/Android" + ZW + p.substring(i + 8);
        return new File(zwP);
    }

    /** 当前目录是否在 Android/data 受限树内（含根） */
    public static boolean inAndroidData(File f) {
        return f != null && f.getAbsolutePath().contains("/Android/data/");
    }
}
