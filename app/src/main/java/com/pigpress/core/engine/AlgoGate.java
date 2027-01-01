package com.pigpress.core.engine;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * v1.47.4: 压缩算法启用闸门 — 单一真源
 * <p>
 * TA 的产品决策：pigpack 是给用户自由创造的空间；自家内置算法走「按需储存」——
 * 未启用的算法二进制保持 xz 储存态（assets/blobs，不占安装后空间），
 * 启用后首次使用现场解压（BlobManager.ensure）。
 * <p>
 * 语义边界（防杠原则）：
 * - 开关只管「压缩列表」：禁用的算法在矩阵里灰字可见，点击提示去设置开
 * - 「解压」不受开关影响：文件来了照样解（用到才解压 = 自动临时启用）
 * - 不在 GATED 名单里的格式（zip/tar 系/镜像系等）不受管
 * <p>
 * 设置键："algo_on_" + CompressFormat.name()，存于 "settings"。
 */
public final class AlgoGate {

    /** {CompressFormat.name, 显示名, 默认开?（"true"/"false"）} */
    public static final String[][] GATED = {
        {"SEVEN_Z",   "7z（7-Zip 引擎）", "true"},
        {"GZIP",      "GZIP / gz 极限压缩", "true"},
        {"BZIP3",     "BZIP3", "true"},
        {"BROTLI",    "Brotli", "true"},
        {"FLAC",      "FLAC 无损音频", "true"},
        {"WAVPACK",   "WavPack 无损音频", "true"},
        {"WOFF2",     "WOFF2 字体", "true"},
        {"LRZIP",     "LRZIP", "true"},
        {"LZOP",      "LZOP", "true"},
        {"SNAPPY",    "Snappy", "true"},
        {"LZIP",      "LZIP（含 .lz 损坏修复）", "true"},
        {"LZFSE",     "LZFSE", "true"},
        {"PCOMPRESS", "PCompress·并行", "true"},
        {"Z",         "Z (Unix)", "true"},
        {"ZOPFLI",    "Zopfli·极限压缩", "false"},
        {"BSC",       "BSC·BWT 大块头", "false"},
        {"LPAQ1",     "LPAQ1·实验", "false"},
        {"PAQ8",      "PAQ8·paq8px 极限", "true"},
        {"ZPAQ",      "ZPAQ·归档级", "false"},
        {"CMIX",      "cmix·实验之王", "false"},
    };

    private AlgoGate() {}

    public static boolean isGated(String fmtName) {
        for (String[] g : GATED) if (g[0].equals(fmtName)) return true;
        return false;
    }

    /** 该压缩格式当前是否启用（不在名单 = 恒启用） */
    public static boolean on(Context ctx, String fmtName) {
        if (!isGated(fmtName)) return true;
        for (String[] g : GATED) {
            if (g[0].equals(fmtName)) {
                SharedPreferences sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
                return sp.getBoolean("algo_on_" + g[0], Boolean.parseBoolean(g[2]));
            }
        }
        return true;
    }
}
