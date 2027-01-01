package com.pigpress.core.format;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream;
import org.apache.commons.compress.compressors.lzma.LZMACompressorInputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;
import org.tukaani.xz.XZInputStream;

/**
 * 文件格式嗅探器 — 读魔数识别真实格式，用于处理"忘了解压格式"的文件（如 .pigpress）。
 * <p>
 * 三层探测：
 * 1. 头部魔数表（压缩/归档/媒体杂项）
 * 2. 特定格深挖（.pz 算法名+版本+加密位；ZIP 尾部 EOCD 条目数+APK 识别；TAR 首条目名）
 * 3. 压缩流解一层递归（gzip/xz/bz2/zst/lz4/lzma → 看内层是 TAR 还是别的）
 */
public final class FormatSniffer {

    private FormatSniffer() {}

    /** 嗅探结果 */
    public static class Result {
        /** 主结论，如 "XZ 压缩数据" */
        public String title;
        /** 魔数命中=确定；自洽校验/弱特征=可能 */
        public boolean certain;
        /** 细节行（版本/加密/内层/条目名等），已拼好可直接展示 */
        public final List<String> details = new ArrayList<>();
        /** App 可解压时对应的扩展名（喂给 detectFormat 路由），null=不可解压 */
        public String handlerExt;

        Result(String title, boolean certain) {
            this.title = title;
            this.certain = certain;
        }

        public String buildMessage() {
            StringBuilder sb = new StringBuilder();
            sb.append(title).append(certain ? "" : "（弱特征，请自行核对）").append('\n');
            for (String d : details) sb.append(d).append('\n');
            return sb.toString().trim();
        }
    }

    /** pcompress .pz 文件头的前 8 字节是算法名（ALGO_SZ=8），合法集合 */
    private static final List<String> PZ_ALGOS = Arrays.asList(
            "zlib", "lzmaMt", "lzma", "lz4", "bzip2", "ppmd",
            "adapt", "adapt2", "libbsc", "lzfx", "none");

    /** 读取的头部长度：覆盖 TAR magic@257 + 512B 头 */
    private static final int HDR_LEN = 2688; // 覆盖 TAR magic@257 + 5 个 512B 块（跳过 PaxHeader 找真实首条目）

    // ██████████████████████████████████████████████████
    // 入口
    // ██████████████████████████████████████████████████

    public static Result sniff(File f) {
        Result r = new Result("未知格式", false);
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            byte[] hdr = new byte[HDR_LEN];
            int n = raf.read(hdr);
            if (n <= 0) {
                r.title = "空文件";
                r.certain = true;
                return r;
            }
            r.details.add("大小: " + human(raf.length()));
            r.details.add("头部: " + hex(hdr, Math.min(n, 16)));

            Result hit = detect(hdr, n, raf.length(), raf);
            if (hit != null) return hit;

            // 文本兜底（在魔数全未命中后）
            if (looksLikeText(hdr, n)) {
                r.title = "纯文本（ASCII/UTF-8）";
                r.certain = true;
                r.details.add("提示: 文本文件无需解压");
                return r;
            }

            // cmix 弱特征：头 5 字节大端长度 + 头部开销 与文件大小自洽
            if (n >= 5 && tryCmix(hdr, raf.length())) {
                r.title = "cmix 压缩数据";
                r.certain = false;
                r.handlerExt = ".cmix";
                r.details.add("特征: 长度字段自洽（cmix 无字符串魔数）");
                return r;
            }
        } catch (IOException ignored) {
        }
        r.title = "未知格式";
        r.details.add("建议: 用 16 进制查看器核对头部字节");
        return r;
    }

    // ██████████████████████████████████████████████████
    // 核心：魔数分派
    // ██████████████████████████████████████████████████

    private static boolean wimTag(byte[] h, int off) {
        // ImageTag: "MSWIM\0\0\0" 或 "WLPWM\0\0\0"（8 字节）
        return (h[off] == 'M' && h[off + 1] == 'S' && h[off + 2] == 'W' && h[off + 3] == 'I' && h[off + 4] == 'M'
                && h[off + 5] == 0 && h[off + 6] == 0 && h[off + 7] == 0)
            || (h[off] == 'W' && h[off + 1] == 'L' && h[off + 2] == 'P' && h[off + 3] == 'W' && h[off + 4] == 'M'
                && h[off + 5] == 0 && h[off + 6] == 0 && h[off + 7] == 0);
    }

    /** 磁盘/文件系统镜像识别（7zz 引擎族）。顺序敏感：先查前部魔数，再查文件尾。 */
    private static Result detectImage(byte[] h, int n, long fileLen, RandomAccessFile raf) {
        // --- 文件头魔数 ---
        // 安卓稀疏镜像: 3A FF 26 ED
        if (n >= 4 && be32(h, 0) == 0xED26FF3AL) {
            return imgResult("安卓稀疏镜像 (Android sparse)", ".sparse", "0x3AFF26ED");
        }
        // 安卓 AVB: "AVB0"
        if (n >= 4 && h[0] == 'A' && h[1] == 'V' && h[2] == 'B' && h[3] == '0') {
            return imgResult("安卓 AVB 已签名分区", ".avb", "AVB0");
        }
        // GPT: "EFI PART" @512
        if (n >= 520 && h[512] == 'E' && h[513] == 'F' && h[514] == 'I' && h[515] == ' '
                && h[516] == 'P' && h[517] == 'A' && h[518] == 'R' && h[519] == 'T') {
            return imgResult("GPT 分区表镜像", ".gpt", "EFI PART@512");
        }
        // LVM: "LABELONE"
        if (n >= 8 && h[0] == 'L' && h[1] == 'A' && h[2] == 'B' && h[3] == 'E'
                && h[4] == 'L' && h[5] == 'O' && h[6] == 'N' && h[7] == 'E') {
            return imgResult("LVM2 逻辑卷镜像", ".lvm", "LABELONE");
        }
        // UEFI 固件卷: "_FVH" @40
        if (n >= 44 && h[40] == '_' && h[41] == 'F' && h[42] == 'V' && h[43] == 'H') {
            return imgResult("UEFI 固件卷", ".uefi", "_FVH@40");
        }
        // APM: 驱动描述符 "PM" @0
        if (n >= 2 && h[0] == 'P' && h[1] == 'M' && fileLen > 512) {
            return imgResult("Apple 分区表镜像 (APM)", ".apm", "PM@0");
        }
        // SquashFS: "hsqs"(LE) / "sqsh"(BE)
        if (n >= 4 && ((h[0] == 'h' && h[1] == 's' && h[2] == 'q' && h[3] == 's')
                || (h[0] == 'q' && h[1] == 's' && h[2] == 'h' && h[3] == 's'))) {
            return imgResult("SquashFS 只读文件系统", ".sfs", "hsqs/sqsh");
        }
        // CramFS: 0x28cd3d45 (LE)
        if (n >= 4 && be32(h, 0) == 0x453DCD28L) {
            return imgResult("CramFS 只读文件系统", ".cramfs", "0x28cd3d45");
        }
        // VHDX: "vhdxfile"
        if (n >= 8 && h[0] == 'v' && h[1] == 'h' && h[2] == 'd' && h[3] == 'x'
                && h[4] == 'f' && h[5] == 'i' && h[6] == 'l' && h[7] == 'e') {
            return imgResult("VHDX 虚拟磁盘 (Hyper-V)", ".vhdx", "vhdxfile");
        }
        // VDI: "<<< Oracle VirtualBox Disk Image >>>" @0
        if (n >= 32 && h[0] == '<' && h[1] == '<' && h[2] == '<' && h[3] == ' ' && h[5] == 'O'
                && h[6] == 'r' && h[7] == 'a' && h[8] == 'c' && h[9] == 'l' && h[10] == 'e') {
            return imgResult("VirtualBox VDI 磁盘", ".vdi", "<<< Oracle…");
        }
        // VMDK: "KDMV"
        if (n >= 4 && h[0] == 'K' && h[1] == 'D' && h[2] == 'M' && h[3] == 'V') {
            return imgResult("VMware VMDK 磁盘", ".vmdk", "KDMV");
        }
        // QCOW2: "QFI\xfb"
        if (n >= 4 && h[0] == 'Q' && h[1] == 'F' && h[2] == 'I' && h[3] == (byte) 0xFB) {
            return imgResult("QEMU QCOW2 磁盘", ".qcow2", "QFI\\xFB");
        }
        // NTFS: 偏移 3 "NTFS    "
        if (n >= 11 && h[3] == 'N' && h[4] == 'T' && h[5] == 'F' && h[6] == 'S' && h[7] == ' ') {
            return imgResult("NTFS 分区镜像", ".ntfs", "NTFS BPB");
        }
        // FAT: 0x36/0x52 处 FAT12/16/32 字符串
        if (n >= 512) {
            boolean fat = false;
            for (int off : new int[]{0x36, 0x52}) {
                if (h[off] == 'F' && h[off + 1] == 'A' && h[off + 2] == 'T') { fat = true; break; }
            }
            if (fat && h[510] == (byte) 0x55 && h[511] == (byte) 0xAA) {
                return imgResult("FAT12/16/32 分区镜像", ".fat", "FAT BPB");
            }
        }
        // EXT2/3/4: 0xEF53 @1080
        if (n >= 1082) {
            try {
                raf.seek(1080);
                int m = raf.read() | (raf.read() << 8);
                if (m == 0xEF53) return imgResult("EXT2/3/4 分区镜像", ".ext", "0xEF53@0x438");
                raf.seek(0);
            } catch (IOException ignored) {}
        }
        // HFS+ / HFSX: 偏移 1024 "H+"/"HX"
        if (n >= 1026 && ((h[1024] == 'H' && h[1025] == '+') || (h[1024] == 'H' && h[1025] == 'X'))) {
            return imgResult("HFS+ 文件系统镜像 (macOS)", ".hfs", "H+/HX@1024");
        }
        // APFS: "NXSB" 容器超级块 @0
        if (n >= 4 && h[0] == 'N' && h[1] == 'X' && h[2] == 'S' && h[3] == 'B') {
            return imgResult("APFS 容器镜像 (macOS)", ".apfs", "NXSB");
        }
        // MBR: 55AA @510 兜底（FAT/具体文件系统都不认时才轮到它）
        if (n >= 512 && h[510] == (byte) 0x55 && h[511] == (byte) 0xAA && h[0] != (byte) 0xEB) {
            return imgResult("MBR 分区表镜像", ".mbr", "0x55AA@510");
        }
        // UDF: 卷识别序列 "BEA01"/"NSR02"/"NSR03" @32768
        if (fileLen > 32776) {
            try {
                byte[] vrs = new byte[5];
                raf.seek(32768);
                raf.readFully(vrs);
                String tag = new String(vrs, 0, 5, java.nio.charset.StandardCharsets.US_ASCII);
                raf.seek(0);
                if (tag.equals("BEA01") || tag.equals("NSR02") || tag.equals("NSR03")) {
                    return imgResult("UDF 光盘镜像", ".udf", tag + "@32768");
                }
            } catch (IOException ignored) {}
        }
        // --- 文件尾魔数 ---
        if (fileLen >= 512) {
            try {
                byte[] tail = new byte[512];
                raf.seek(fileLen - 512);
                raf.readFully(tail);
                // DMG: "koly" 尾块
                if (tail[0] == 'k' && tail[1] == 'o' && tail[2] == 'l' && tail[3] == 'y') {
                    return imgResult("Apple DMG 磁盘镜像", ".dmg", "koly@EOF-512");
                }
                // VHD: "conectix" 尾块
                if (tail[0] == 'c' && tail[1] == 'o' && tail[2] == 'n' && tail[3] == 'e'
                        && tail[4] == 'c' && tail[5] == 't' && tail[6] == 'i' && tail[7] == 'x') {
                    return imgResult("VHD 虚拟磁盘", ".vhd", "conectix@EOF-512");
                }
                raf.seek(0);
            } catch (IOException ignored) {}
        }
        return null;
    }

    private static Result imgResult(String title, String ext, String sig) {
        Result r = new Result(title, true);
        r.handlerExt = ext;
        r.details.add("特征: " + sig);
        return r;
    }

    private static Result detect(byte[] h, int n, long fileLen, RandomAccessFile raf) throws IOException {
        // ---- ZIP 家族（3 种局部头 + EOCD 直读） ----
        if (n >= 4 && be32(h, 0) == 0x504B0304L || (n >= 4 && be32(h, 0) == 0x504B0708L)) {
            return zipDeep(h, n, raf, false);
        }
        if (n >= 4 && be32(h, 0) == 0x504B0506L) {
            return new Result("ZIP 归档（空归档）", true);
        }
        // ---- 7z ----
        if (n >= 8 && h[0] == 0x37 && h[1] == 0x7A && h[2] == (byte) 0xBC && h[3] == (byte) 0xAF
                && h[4] == 0x27 && h[5] == 0x1C) {
            Result r = new Result("7-Zip 归档", true);
            r.handlerExt = ".7z";
            r.details.add(String.format(Locale.US, "容器版本: %d.%d", h[6], h[7]));
            return r;
        }
        // ---- LPAQ1（头: pQ \x01 级别 原始大小4B） ----
        if (n >= 3 && h[0] == 'p' && h[1] == 'Q' && h[2] == 0x01) {
            Result r = new Result("LPAQ1 压缩数据（PAQ 血统）", true);
            r.handlerExt = ".lpaq";
            r.details.add("级别: " + (h[3] - '0'));
            return r;
        }
        // ---- WOFF2 字体（magic "wOF2"） ----
        if (n >= 4 && h[0] == 'w' && h[1] == 'O' && h[2] == 'F' && h[3] == '2') {
            Result r = new Result("WOFF2 字体（Web 开放字体 2.0）", true);
            r.handlerExt = ".woff2";
            r.details.add("特征: wOF2");
            return r;
        }
        // ---- WIM（Windows 镜像，ImageTag 在偏移 0 或 8：MSWIM/WLPWM\0\0\0） ----
        if (n >= 16 && (wimTag(h, 0) || wimTag(h, 8))) {
            Result r = new Result("WIM 镜像（Windows 映像格式）", true);
            r.handlerExt = ".wim";
            r.details.add("特征: MSWIM/WLPWM ImageTag");
            return r;
        }
        // ---- 磁盘/文件系统镜像家族（7zz 引擎） ----
        Result img = detectImage(h, n, fileLen, raf);
        if (img != null) return img;
        // ---- RAR ----
        if (n >= 8 && be32(h, 0) == 0x52617221L && h[4] == 0x1A && h[5] == 0x07 && h[6] == 0x00) {
            Result r = new Result("RAR4 归档", true);
            r.handlerExt = ".rar";
            return r;
        }
        if (n >= 8 && be32(h, 0) == 0x52617221L && h[4] == 0x1A && h[5] == 0x07 && h[6] == 0x01) {
            Result r = new Result("RAR5 归档", true);
            r.handlerExt = ".rar";
            return r;
        }
        // ---- SILK（微信语音） dev260：合法格式转换（silk 是私有编码非 DRM） ----
        if (n >= 9 && h[0] == '#' && h[1] == '!' && h[2] == 'S' && h[3] == 'I' && h[4] == 'L' && h[5] == 'K') {
            Result r = new Result("SILK 语音（微信语音编码）", true);
            r.handlerExt = ".silk";
            r.details.add("内含 SILK v3 编码语音流，可转 WAV");
            return r;
        }
        if (n >= 10 && h[0] == 0x02 && h[1] == '#' && h[2] == '!' && h[3] == 'S' && h[4] == 'I' && h[5] == 'L' && h[6] == 'K') {
            Result r = new Result("SILK 语音（微信语音编码，带微信头）", true);
            r.handlerExt = ".silk";
            r.details.add("内含 SILK v3 编码语音流，可转 WAV");
            return r;
        }
        // ---- NCM（网易云加密音频） dev259：识别不解密（合规边界） ----
        if (n >= 4 && h[0] == 'C' && h[1] == 'T' && h[2] == 'E' && h[3] == 'N') {
            Result r = new Result("NCM 加密音频（网易云音乐）", true);
            r.handlerExt = ".ncm";
            r.details.add("内含 AES 加密的音频流与元数据");
            r.details.add("PigPress 仅提供格式识别，不提供解密");
            return r;
        }
        // ---- GZIP ----
        if (n >= 3 && h[0] == 0x1F && h[1] == (byte) 0x8B && h[2] == 0x08) {
            Result r = new Result("GZIP 压缩数据", true);
            r.handlerExt = ".gz";
            if (n >= 10) {
                long mtime = be32(h, 4);
                if (mtime != 0) r.details.add("原始时间戳: " + new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.US).format(new java.util.Date(mtime * 1000L)));
                r.details.add("压缩引擎: deflate，级别 " + ((h[8] & 0xFF) >> 6 == 2 ? "最高(9)" :
                        (h[8] & 0xFF) >> 6 == 4 ? "最快(1)" : "未知"));
            }
            recurse(r, "GZIP");
            return r;
        }
        // ---- BZIP2 ----
        if (n >= 4 && h[0] == 0x42 && h[1] == 0x5A && h[2] == 0x68 && (h[3] >= '1' && h[3] <= '9')) {
            Result r = new Result("BZIP2 压缩数据", true);
            r.handlerExt = ".bz2";
            r.details.add("块大小: " + (h[3] - '0') + " × 100KB");
            recurse(r, "BZIP2");
            return r;
        }
        // ---- XZ ----
        if (n >= 6 && h[0] == (byte) 0xFD && h[1] == 0x37 && h[2] == 0x7A && h[3] == 0x58
                && h[4] == 0x5A && h[5] == 0x00) {
            Result r = new Result("XZ 压缩数据", true);
            r.handlerExt = ".xz";
            recurse(r, "XZ");
            return r;
        }
        // ---- ZSTD ----
        if (n >= 4 && be32(h, 0) == 0x28B52FFDL) {
            Result r = new Result("ZSTD 压缩数据", true);
            r.handlerExt = ".zst";
            recurse(r, "ZSTD");
            return r;
        }
        // ---- Snappy framing（流标识: FF 06 00 00 "sNaPpY"，官方 framing_format.txt） ----
        if (n >= 10 && (h[0] & 0xFF) == 0xFF && h[1] == 0x06 && h[2] == 0x00 && h[3] == 0x00
                && h[4] == 's' && h[5] == 'N' && h[6] == 'a' && h[7] == 'P' && h[8] == 'p' && h[9] == 'Y') {
            Result r = new Result("Snappy 压缩数据（framing 格式）", true);
            r.handlerExt = ".sz";
            r.details.add("引擎: Google Snappy，chunk 带 CRC32C 校验");
            recurse(r, "SNAPPY");
            return r;
        }
        // ---- LZ4 ----
        if (n >= 4 && be32(h, 0) == 0x04224D18L) {
            Result r = new Result("LZ4 压缩数据（帧格式）", true);
            r.handlerExt = ".lz4";
            recurse(r, "LZ4");
            return r;
        }
        if (n >= 4 && be32(h, 0) == 0x02214C18L) {
            Result r = new Result("LZ4 压缩数据（legacy）", true);
            r.handlerExt = ".lz4";
            return r;
        }
        // ---- BZIP3 ----
        if (n >= 5 && h[0] == 'B' && h[1] == 'Z' && h[2] == '3' && h[3] == 'v') {
            Result r = new Result("BZIP3 压缩数据", true);
            r.handlerExt = ".bz3";
            r.details.add("版本: " + (char) h[4]);
            return r;
        }
        // ---- ZPAQ ----
        if (n >= 5 && h[0] == 'z' && h[1] == 'P' && h[2] == 'Q') {
            Result r = new Result("ZPAQ 归档", true);
            r.handlerExt = ".zpaq";
            r.details.add("流级别: " + h[3]);
            return r;
        }
        // ---- LZIP ----
        if (n >= 6 && h[0] == 'L' && h[1] == 'Z' && h[2] == 'I' && h[3] == 'P') {
            Result r = new Result("LZIP 压缩数据", true);
            r.handlerExt = ".lz";
            r.details.add("容器版本: " + h[4]);
            return r;
        }
        // ---- .Z (LZW) ----
        if (n >= 3 && h[0] == 0x1F && h[1] == (byte) 0x9D) {
            Result r = new Result("Unix compress (LZW) 数据", true);
            r.handlerExt = ".Z";
            r.details.add("块模式标志: " + ((h[2] & 0x80) != 0 ? "最大" : "标准"));
            return r;
        }
        // ---- pcompress .pz：头 8 字节是算法名 ----
        if (n >= 24) {
            String algoName = asAscii(h, 0, 8).trim();
            if (PZ_ALGOS.contains(algoName)) return pzDeep(h, algoName);
        }
        // ---- TAR ----
        if (n >= 262 && h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r') {
            boolean gnu = h[263] == ' ' && h[262] == 0x00;
            Result r = new Result("TAR 归档 (" + (gnu ? "GNU/old" : "POSIX ustar") + ")", true);
            r.handlerExt = ".tar";
            tarFirstEntry(r, h);
            return r;
        }
        if (n >= 512 && tarChecksumOk(h)) { // 旧式 V7 tar 无 magic，靠校验和
            Result r = new Result("TAR 归档（旧式）", true);
            r.handlerExt = ".tar";
            tarFirstEntry(r, h);
            return r;
        }
        // ---- AR / DEB ----
        if (n >= 8 && h[0] == '!' && h[1] == '<' && h[2] == 'a' && h[3] == 'r' && h[4] == 'c'
                && h[5] == 'h' && h[6] == '>' && h[7] == 0x0A) {
            Result r = new Result("AR 归档" + (n > 68 && new String(h, 8, 60, StandardCharsets.US_ASCII).contains("debian") ? "（DEB 包）" : ""), true);
            r.handlerExt = ".ar";
            if (n > 16 + 16) r.details.add("首成员: " + new String(h, 8, 16, StandardCharsets.US_ASCII).trim());
            return r;
        }
        // ---- CPIO ----
        if (n >= 6) {
            String s = new String(h, 0, 6, StandardCharsets.US_ASCII);
            if (s.equals("070701") || s.equals("070707") || s.equals("070702")) {
                Result r = new Result("CPIO 归档（" + (s.equals("070707") ? "old ASCII" : "newc/ASCII") + "）", true);
                r.handlerExt = ".cpio";
                return r;
            }
        }
        if (n >= 2 && h[0] == (byte) 0xC7 && h[1] == 0x71) {
            Result r = new Result("CPIO 归档（二进制）", true);
            r.handlerExt = ".cpio";
            return r;
        }
        // ---- ARJ ----
        if (n >= 2 && h[0] == 0x60 && h[1] == (byte) 0xEA) {
            Result r = new Result("ARJ 归档", true);
            r.handlerExt = ".arj";
            return r;
        }
        // ---- LHA/LZH（头偏移 2 起方法字节 "-lh?-" / "-lzs-"）----
        if (n >= 7 && h[2] == '-' && h[3] == 'l' && h[4] == 'h' && h[6] == '-') {
            Result r = new Result("LHA 归档", true);
            r.handlerExt = ".lzh";
            r.details.add("压缩方法: -lh" + (char) (h[5] & 0xFF) + "-");
            return r;
        }
        if (n >= 7 && h[2] == '-' && h[3] == 'l' && h[4] == 'z' && h[6] == '-') {
            Result r = new Result("LHA 归档（-lz" + (char) (h[5] & 0xFF) + "-）", true);
            r.handlerExt = ".lzh";
            return r;
        }
        // ---- RPM ----
        if (n >= 4 && be32(h, 0) == 0xEDABEEDBL) {
            Result r = new Result("RPM 包", true);
            r.handlerExt = ".rpm";
            return r;
        }
        // ---- CAB ----
        if (n >= 4 && h[0] == 'M' && h[1] == 'S' && h[2] == 'C' && h[3] == 'F') {
            Result r = new Result("CAB 归档（微软）", true);
            r.handlerExt = ".cab";
            return r;
        }
        // ---- LZMA alone（弱特征：1 字节属性 + 4 字节字典 + 8 字节大小）----
        if (n >= 13 && h[0] == 0x5D && h[1] == 0x00 && h[2] == 0x00 && h[3] == 0x00
                && (be64(h, 5) == 0xFFFFFFFFFFFFFFFFL || be64(h, 5) == 0 || validLzmaSize(be64(h, 5)))) {
            Result r = new Result("LZMA 独立流（.lzma）", false);
            r.handlerExt = ".lzma";
            r.details.add("字典: " + human(be32(h, 1)));
            r.details.add("特征: 属性字节 0x5D + 未压缩大小字段，需核对");
            recurse(r, "LZMA");
            return r;
        }
        return miscDetect(h, n);
    }

    // ██████████████████████████████████████████████████
    // 深挖：.pz / ZIP / TAR
    // ██████████████████████████████████████████████████

    /** .pz 头: [0..8)算法名 [8]version u16BE [10]flags u16BE [12]chunksize i64BE [20]level i32BE */
    private static Result pzDeep(byte[] h, String algo) {
        Result r = new Result("PCompress 并行压缩数据", true);
        r.handlerExt = ".pz";
        r.details.add("算法: " + algo);
        int version = u16be(h, 8);
        int flags = u16be(h, 10);
        long chunksize = be64(h, 12) & 0x7FFFFFFFFFFFFFFFL;
        int level = (int) be32(h, 20);
        r.details.add(String.format(Locale.US, "容器版本: %d（App 支持到 10）", version));
        r.details.add("级别: " + level + " | 块大小: " + human(chunksize));
        List<String> fl = new ArrayList<>();
        if ((flags & 0x30) != 0) fl.add("已加密");
        if ((flags & 2048) != 0) fl.add("归档模式（多文件）");
        if ((flags & 4096) != 0) fl.add("元数据流");
        if ((flags & 1) != 0) fl.add("内容去重");
        if ((flags & 2) != 0) fl.add("固定块去重");
        if ((flags & 4) != 0) fl.add("单块");
        r.details.add("标志: " + (fl.isEmpty() ? "无" : String.join(", ", fl)));
        return r;
    }

    /** ZIP: 尾部 EOCD → 条目数；中央目录首条目名；APK 识别 */
    private static Result zipDeep(byte[] h, int n, RandomAccessFile raf, boolean skipEocd) throws IOException {
        Result r = new Result("ZIP 归档", true);
        r.handlerExt = ".zip";
        // 加密标志：首个 Local File Header 的 general purpose bit0（PK0304 后偏移 6）
        if (n >= 10 && be32(h, 0) == 0x504B0304L && (u16le(h, 6) & 1) != 0) {
            r.details.add("⚠️ 已加密（ZipCrypto/AES）");
        }
        try {
            long len = raf.length();
            int scan = (int) Math.min(65557, len);
            byte[] tail = new byte[scan];
            raf.seek(len - scan);
            raf.readFully(tail);
            int eocd = -1;
            for (int i = tail.length - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4B && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) { eocd = i; break; }
            }
            if (eocd >= 0) {
                int entries = u16le(tail, eocd + 10);
                long cdOff = u32le(tail, eocd + 16) & 0xFFFFFFFFL;
                r.details.add("条目数: " + (entries == 0xFFFF ? "65535+（zip64）" : String.valueOf(entries)));
                if (entries > 0 && cdOff > 0 && cdOff + 46 < len) {
                    byte[] cdh = new byte[46];
                    raf.seek(cdOff);
                    raf.readFully(cdh);
                    if (cdh[0] == 0x50 && cdh[1] == 0x4B && cdh[2] == 0x01 && cdh[3] == 0x02) {
                        int nameLen = u16le(cdh, 28);
                        if (nameLen > 0 && nameLen <= 512) {
                            byte[] nb = new byte[nameLen];
                            raf.readFully(nb);
                            String firstName = new String(nb, StandardCharsets.UTF_8);
                            r.details.add("首条目: " + firstName);
                            if ("AndroidManifest.xml".equals(firstName)) {
                                r.title = "ZIP 归档（Android APK/JAR）";
                            } else if (firstName.endsWith(".jar") || firstName.endsWith(".apk")) {
                                r.title = "ZIP 归档";
                            }
                        }
                    }
                }
            } else {
                r.details.add("条目数: 未找到 EOCD（可能 zip64）");
            }
        } catch (IOException ignored) {
        }
        return r;
    }

    /** TAR 首条目名（头 100 字节） */
    private static void tarFirstEntry(Result r, byte[] h) {
        String name = tarFirstEntryName(h, h.length);
        if (name != null) {
            r.details.add("首条目: " + name);
            int off = nameBlockOffset(h, h.length);
            if (off >= 0) {
                long size = parseOctal(h, off + 124, 12);
                if (size >= 0) r.details.add("首条目大小: " + human(size));
            }
        }
    }

    /** 逐块扫描（0/512/1024/...）：跳过 PaxHeader 块和 pax 记录数据块，返回第一个合法条目名 */
    private static String tarFirstEntryName(byte[] h, int n) {
        int off = nameBlockOffset(h, n);
        return off >= 0 ? new String(h, off, 100, StandardCharsets.UTF_8).trim().replaceAll("\0.*", "") : null;
    }

    private static int nameBlockOffset(byte[] h, int n) {
        for (int off = 0; off + 512 <= n && off + 512 <= h.length; off += 512) {
            String name = new String(h, off, 100, StandardCharsets.UTF_8).trim().replaceAll("\0.*", "");
            if (name.isEmpty()) continue;
            if (name.startsWith("././@PaxHeader")) continue;
            if (name.indexOf('=') >= 0 || name.matches("\\d+ .*")) continue; // pax 记录数据（"28 mtime=..."）
            // 合法性：+100 处的 mode 字段应是八进制数字
            if (parseOctal(h, off + 100, 8) < 0) continue;
            return off;
        }
        return -1;
    }

    private static boolean tarChecksumOk(byte[] h) {
        long stored = parseOctal(h, 148, 8);
        if (stored < 0) return false;
        long sum = 0;
        for (int i = 0; i < 148; i++) sum += (h[i] & 0xFF);
        for (int i = 148; i < 156; i++) sum += 0x20;
        for (int i = 156; i < 512; i++) sum += (h[i] & 0xFF);
        return sum == stored;
    }

    // ██████████████████████████████████████████████████
    // 递归：解一层压缩流看内层
    // ██████████████████████████████████████████████████

    private static void recurse(Result r, String outerKind) {
        // 本方法由调用方持有 File 路径不便传递，这里通过 ThreadLocal 太丑；
        // 实际入口 sniffFile(File) 已保存路径 → 改为静态字段单线程使用
        if (currentFile == null) return;
        try (InputStream raw = new BufferedInputStream(new FileInputStream(currentFile), 65536)) {
            InputStream in = wrapDecompressor(raw, outerKind);
            if (in == null) return;
            byte[] inner = new byte[HDR_LEN];
            int n = readSome(in, inner);
            if (n <= 0) return;
            Result innerHit = detectInner(inner, n);
            if (innerHit == null) {
                if (looksLikeText(inner, n)) r.details.add("内层: 纯文本");
                return;
            }
            r.handlerExt = mergeExt(r.handlerExt, innerHit.handlerExt);
            StringBuilder sb = new StringBuilder("内层: ").append(innerHit.title);
            if (".tar".equals(innerHit.handlerExt)) {
                String name = tarFirstEntryName(inner, n);
                if (name != null) sb.append("（首条目: ").append(name).append("）");
            }
            r.details.add(sb.toString());
        } catch (Throwable ignored) {
            // 解流失败不影响外层结论（可能是损坏/加密/引擎不支持）
        }
    }

    /** 嗅探过程中当前处理的文件（单线程顺序使用，避免传参穿透） */
    private static File currentFile;

    public static Result sniffFile(File f) {
        currentFile = f;
        try {
            return sniff(f);
        } finally {
            currentFile = null;
        }
    }

    private static InputStream wrapDecompressor(InputStream raw, String kind) throws IOException {
        switch (kind) {
            case "GZIP": return new java.util.zip.GZIPInputStream(raw, 65536);
            case "XZ": return new XZInputStream(raw);
            case "BZIP2": return new BZip2CompressorInputStream(raw);
            case "ZSTD": return new ZstdCompressorInputStream(raw);
            case "LZ4": return new FramedLZ4CompressorInputStream(raw);
            case "SNAPPY": return new org.apache.commons.compress.compressors.snappy.FramedSnappyCompressorInputStream(raw);
            case "LZMA": return new LZMACompressorInputStream(raw);
            default: return null;
        }
    }

    /** 内层检测：只做头部魔数（无 RandomAccessFile 可用） */
    private static Result detectInner(byte[] h, int n) throws IOException {
        // 内层命中 TAR / ZIP / 其他归档时报告；压缩嵌套压缩不再递归
        if (n >= 262 && h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r') {
            Result r = new Result("TAR 归档", true);
            r.handlerExt = ".tar";
            return r;
        }
        if (n >= 512 && tarChecksumOk(h)) {
            Result r = new Result("TAR 归档（旧式）", true);
            r.handlerExt = ".tar";
            return r;
        }
        if (n >= 4 && be32(h, 0) == 0x504B0304L) {
            Result r = new Result("ZIP 归档", true);
            r.handlerExt = ".zip";
            return r;
        }
        return miscDetect(h, n);
    }

    /** 复合扩展名合成：外 .gz + 内 .tar → .tar.gz */
    private static String mergeExt(String outer, String inner) {
        if (inner == null) return outer;
        if (".tar".equals(inner)) {
            if (".gz".equals(outer)) return ".tar.gz";
            if (".bz2".equals(outer)) return ".tar.bz2";
            if (".xz".equals(outer)) return ".tar.xz";
            if (".zst".equals(outer)) return ".tar.zst";
            if (".lz4".equals(outer)) return ".tar.lz4";
            if (".sz".equals(outer)) return ".tar.sz";
            if (".lzma".equals(outer)) return ".tar.lzma";
            return ".tar";
        }
        return inner;
    }

    // ██████████████████████████████████████████████████
    // 杂项（媒体/文档/二进制）——帮用户排除"这不是压缩包"
    // ██████████████████████████████████████████████████

    private static Result miscDetect(byte[] h, int n) {
        if (n < 4) return null;
        if (be32(h, 0) == 0x89504E47L) return misc("PNG 图片", ".png");
        if (h[0] == (byte) 0xFF && h[1] == (byte) 0xD8 && h[2] == (byte) 0xFF) return misc("JPEG 图片", ".jpg");
        if (n >= 6 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8') return misc("GIF 图片", ".gif");
        if (n >= 4 && h[0] == 'B' && h[1] == 'M') return misc("BMP 位图", ".bmp");
        if (n >= 12 && be32(h, 0) == 0x52494646L && be32(h, 8) == 0x57454250L) return misc("WebP 图片", ".webp");
        if (n >= 12 && be32(h, 0) == 0x52494646L) return misc("RIFF 容器（WAV/AVI）", ".wav");
        if (n >= 12 && be32(h, 4) == 0x66747970L) return misc("MP4 视频（ftyp）", ".mp4");
        if (n >= 4 && be32(h, 0) == 0x1A45DFA3L) return misc("Matroska/WebM 视频", ".mkv");
        if (n >= 4 && h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C') return misc("FLAC 无损音频", ".flac");
        if (n >= 4 && h[0] == 'x' && h[1] == 'a' && h[2] == 'r' && h[3] == '!') return misc("XAR 归档（macOS 安装包）", ".xar");
        if (n >= 4 && h[0] == 'I' && h[1] == 'T' && h[2] == 'S' && h[3] == 'F') return misc("CHM 编译帮助（微软）", ".chm");
        if (n >= 4 && h[0] == 'w' && h[1] == 'v' && h[2] == 'p' && h[3] == 'k') return misc("WavPack 无损音频", ".wv");
        // EROFS 超级块魔数 0xE0F5E1E2 在偏移 1024
        if (n >= 1028 && h[1024] == (byte) 0xE0 && h[1025] == (byte) 0xF5
                && h[1026] == (byte) 0xE1 && h[1027] == (byte) 0xE2)
            return misc("EROFS 镜像（安卓系统分区）", ".erofs");
        if (n >= 4 && h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S') return misc("OGG 容器（音频/Opus）", ".ogg");
        if (n >= 4 && h[0] == 'I' && h[1] == 'D' && h[2] == '3') return misc("MP3 音频（ID3）", ".mp3");
        if (n >= 4 && h[0] == (byte) 0xFF && (h[1] & 0xE0) == 0xE0) return misc("MP3 音频（帧头）", ".mp3");
        if (n >= 5 && h[0] == '%' && h[1] == 'P' && h[2] == 'D' && h[3] == 'F') return misc("PDF 文档", ".pdf");
        if (n >= 4 && h[0] == 0x7F && h[1] == 'E' && h[2] == 'L' && h[3] == 'F') return misc("ELF 可执行/共享库", null);
        if (n >= 5 && h[0] == 'd' && h[1] == 'e' && h[2] == 'x' && h[3] == 0x0A) return misc("Android DEX 字节码", null);
        if (n >= 16 && new String(h, 0, 15, StandardCharsets.US_ASCII).equals("SQLite format 3")) return misc("SQLite 数据库", ".db");
        if (n >= 4 && h[0] == 'R' && h[1] == 'A' && h[2] == 'R' && h[3] == 0x21) return misc("老式 RAR (1.5-4.x 预告)", ".rar");
        return null;
    }

    private static Result misc(String name, String ext) {
        Result r = new Result(name, true);
        r.details.add("这不是压缩包，无需解压");
        return r;
    }

    // ██████████████████████████████████████████████████
    // 工具
    // ██████████████████████████████████████████████████

    private static boolean tryCmix(byte[] h, long fileLen) {
        // cmix 头 5 字节: [0]=长度>>32 低 7 位(高 bit=字典标志) [1..4]=长度低 32 位
        long len = (be64(h, 0) >>> 24) & 0x7FFFFFFFFFL;
        if (len <= 0 || len > fileLen) return false;
        long overhead = (len >= 10000) ? 37 : 5; // 大文件额外带 32B 词表位图
        long dataLen = fileLen - overhead;
        // 压缩数据不应比原文长太多（不可压数据也只允许 ~2% 膨胀）
        return dataLen >= 0 && dataLen <= len + Math.max(64, len / 50);
    }

    private static boolean looksLikeText(byte[] h, int n) {
        if (n < 8) return false;
        if (n >= 3 && h[0] == (byte) 0xEF && h[1] == (byte) 0xBB && h[2] == (byte) 0xBF) return true; // UTF-8 BOM
        if (n >= 2 && h[0] == (byte) 0xFF && h[1] == (byte) 0xFE) return true; // UTF-16LE BOM
        if (n >= 2 && h[0] == (byte) 0xFE && h[1] == (byte) 0xFF) return true; // UTF-16BE BOM
        int check = Math.min(n, 256), bad = 0;
        for (int i = 0; i < check; i++) {
            int b = h[i] & 0xFF;
            boolean printable = (b >= 0x20 && b <= 0x7E) || b == '\t' || b == '\n' || b == '\r' || b >= 0x80;
            if (!printable) bad++;
        }
        return bad * 20 < check; // <5% 不可打印
    }

    private static boolean validLzmaSize(long v) {
        return v > 0 && v < (1L << 48);
    }

    private static int readSome(InputStream in, byte[] buf) throws IOException {
        int total = 0, len;
        while (total < buf.length && (len = in.read(buf, total, buf.length - total)) > 0) total += len;
        return total;
    }

    private static String asAscii(byte[] h, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < off + len && i < h.length; i++) {
            char c = (char) (h[i] & 0xFF);
            if (c < 0x20 || c > 0x7E) break;
            sb.append(c);
        }
        return sb.toString();
    }

    private static String hex(byte[] h, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%02X", h[i]));
        }
        return sb.toString();
    }

    private static String human(long v) {
        if (v < 1024) return v + " B";
        double d = v;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        while (d >= 1024 && i < 3) { d /= 1024; i++; }
        return String.format(Locale.US, "%.1f %s", d, u[Math.max(i, 0)]);
    }

    private static long parseOctal(byte[] h, int off, int len) {
        try {
            String s = new String(h, off, len, StandardCharsets.US_ASCII).trim().replaceAll("\0", "");
            if (s.isEmpty()) return 0;
            return Long.parseLong(s, 8);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int u16be(byte[] h, int o) { return ((h[o] & 0xFF) << 8) | (h[o + 1] & 0xFF); }
    private static int u16le(byte[] h, int o) { return (h[o] & 0xFF) | ((h[o + 1] & 0xFF) << 8); }
    private static int u32le(byte[] h, int o) {
        return (h[o] & 0xFF) | ((h[o + 1] & 0xFF) << 8) | ((h[o + 2] & 0xFF) << 16) | ((h[o + 3] & 0xFF) << 24);
    }
    private static long be32(byte[] h, int o) {
        return ((long) (h[o] & 0xFF) << 24) | ((h[o + 1] & 0xFF) << 16) | ((h[o + 2] & 0xFF) << 8) | (h[o + 3] & 0xFF);
    }
    private static long be64(byte[] h, int o) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (h[o + i] & 0xFF);
        return v;
    }
}
