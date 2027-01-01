package com.pigpress.core.config;

/**
 * 压缩格式枚举 — 支持的所有格式
 * 分三大类：ARCHIVE（打包）、AUDIO、VIDEO、IMAGE
 */
public enum CompressFormat {

    // ===== 归档格式 =====
    ZIP("ZIP", ".zip", FormatType.ARCHIVE),
    SEVEN_Z("7z", ".7z", FormatType.ARCHIVE),
    TAR("TAR", ".tar", FormatType.ARCHIVE),
    GZIP("GZIP", ".gz", FormatType.ARCHIVE),
    ZOPFLI("Zopfli·极限", ".gz", FormatType.ARCHIVE),
    PCOMPRESS("PCompress·并行", ".pz", FormatType.ARCHIVE),
    BZIP2("BZIP2", ".bz2", FormatType.ARCHIVE),
    BZIP3("BZIP3", ".bz3", FormatType.ARCHIVE),
    XZ("XZ/LZMA", ".xz", FormatType.ARCHIVE),
    LZ4("LZ4", ".lz4", FormatType.ARCHIVE),
    ZSTD("ZSTD", ".zst", FormatType.ARCHIVE),
    ZPAQ("ZPAQ", ".zpaq", FormatType.ARCHIVE),
    CMIX("cmix", ".cmix", FormatType.ARCHIVE),
    LPAQ1("LPAQ1", ".lpaq", FormatType.ARCHIVE),
    PAQ8("PAQ8", ".paq8", FormatType.ARCHIVE),   // v1.47.37: pigpack 转正一等公民
    LZMA("LZMA", ".lzma", FormatType.ARCHIVE),
    LZIP("LZIP", ".lz", FormatType.ARCHIVE),
    LZFSE("LZFSE", ".lzfse", FormatType.ARCHIVE),
    BROTLI("Brotli", ".br", FormatType.ARCHIVE),
    KANZI("Kanzi", ".knz", FormatType.ARCHIVE),
    Z("Z (Unix)", ".Z", FormatType.ARCHIVE),
    BSC("BSC·BWT", ".bsc", FormatType.ARCHIVE),
    LRZIP("LRZIP", ".lrz", FormatType.ARCHIVE),
    LZOP("LZOP", ".lzo", FormatType.ARCHIVE),
    SNAPPY("Snappy", ".sz", FormatType.ARCHIVE),
    CPIO("CPIO", ".cpio", FormatType.ARCHIVE_READONLY),
    AR("AR/DEB", ".ar", FormatType.ARCHIVE_READONLY),
    ARJ("ARJ", ".arj", FormatType.ARCHIVE_READONLY),
    RPM("RPM", ".rpm", FormatType.ARCHIVE_READONLY),
    RAR("RAR (仅解压)", ".rar", FormatType.ARCHIVE_READONLY),
    CAB("CAB (仅解压)", ".cab", FormatType.ARCHIVE_READONLY),
    ISO9660("ISO 镜像 (仅解压)", ".iso", FormatType.ARCHIVE_READONLY),
    LHA("LHA/LZH (仅解压)", ".lzh", FormatType.ARCHIVE_READONLY),
    XAR("XAR (仅解压)", ".xar", FormatType.ARCHIVE_READONLY),
    WIM("WIM 镜像", ".wim", FormatType.ARCHIVE),
    PIGM("PigChat 聊天包", ".pigm", FormatType.ARCHIVE),   // v1.47.32: PigChat 格式互通（读+写）
    PIGC("PigChat 未压缩包", ".pigc", FormatType.ARCHIVE), // v1.47.32: 与 PIGM 同源，未压缩版（读+写）
    GITBUNDLE("Git Bundle", ".bundle", FormatType.ARCHIVE), // dev228: git bundle 读写（纯 Java，无 git 依赖）
    WOFF2("WOFF2 字体", ".woff2", FormatType.ARCHIVE),
    // ===== 7zz 全量版只读镜像（7-Zip 25.01 引擎） =====
    NTFS("NTFS 分区 (仅解压)", ".ntfs", FormatType.ARCHIVE_READONLY),
    FAT("FAT12/16/32 (仅解压)", ".fat", FormatType.ARCHIVE_READONLY),
    EXT("EXT2/3/4 (仅解压)", ".ext", FormatType.ARCHIVE_READONLY),
    SQUASHFS("SquashFS (仅解压)", ".sfs", FormatType.ARCHIVE_READONLY),
    CRAMFS("CramFS (仅解压)", ".cramfs", FormatType.ARCHIVE_READONLY),
    HFS("HFS+ (仅解压)", ".hfs", FormatType.ARCHIVE_READONLY),
    APFS("APFS (仅解压)", ".apfs", FormatType.ARCHIVE_READONLY),
    DMG("DMG 镜像 (仅解压)", ".dmg", FormatType.ARCHIVE_READONLY),
    VHD("VHD 磁盘 (仅解压)", ".vhd", FormatType.ARCHIVE_READONLY),
    VHDX("VHDX 磁盘 (仅解压)", ".vhdx", FormatType.ARCHIVE_READONLY),
    VDI("VirtualBox VDI (仅解压)", ".vdi", FormatType.ARCHIVE_READONLY),
    VMDK("VMware VMDK (仅解压)", ".vmdk", FormatType.ARCHIVE_READONLY),
    QCOW("QEMU QCOW2 (仅解压)", ".qcow2", FormatType.ARCHIVE_READONLY),
    UDF("UDF 光盘镜像 (仅解压)", ".udf", FormatType.ARCHIVE_READONLY),
    SPARSE("安卓稀疏镜像 (仅解压)", ".sparse", FormatType.ARCHIVE_READONLY),
    AVB("安卓 AVB 分区 (仅解压)", ".avb", FormatType.ARCHIVE_READONLY),
    MBR("MBR 分区表 (仅解压)", ".mbr", FormatType.ARCHIVE_READONLY),
    GPT("GPT 分区表 (仅解压)", ".gpt", FormatType.ARCHIVE_READONLY),
    APM("Apple 分区表 (仅解压)", ".apm", FormatType.ARCHIVE_READONLY),
    LVM("LVM 逻辑卷 (仅解压)", ".lvm", FormatType.ARCHIVE_READONLY),
    UEFI("UEFI 固件卷 (仅解压)", ".uefi", FormatType.ARCHIVE_READONLY),
    EROFS("EROFS 镜像 (仅解压)", ".erofs", FormatType.ARCHIVE_READONLY),
    CHM("CHM 编译帮助 (仅解压)", ".chm", FormatType.ARCHIVE_READONLY),

    // ===== 音频 =====
    OPUS("Opus 音频", ".opus", FormatType.AUDIO),
    FLAC("FLAC 无损音频", ".flac", FormatType.AUDIO),
    WAVPACK("WavPack 无损音频", ".wv", FormatType.AUDIO),

    // ===== 视频 =====
    AV1("AV1 视频", ".mp4", FormatType.VIDEO),

    // ===== 图片 =====
    AVIF("AVIF 图片", ".avif", FormatType.IMAGE),
    JXL("JPEG XL 图片", ".jxl", FormatType.IMAGE),

    // ===== 外部算法包（.pigpack 动态注册） =====
    EXTERNAL_PACK("外部算法包", ".pigpack", FormatType.ARCHIVE);

    public enum FormatType {
        ARCHIVE,           // 可读可写
        ARCHIVE_READONLY,  // 仅解压
        AUDIO,
        VIDEO,
        IMAGE
    }

    private final String displayName;
    private final String extension;
    private final FormatType type;

    CompressFormat(String displayName, String extension, FormatType type) {
        this.displayName = displayName;
        this.extension = extension;
        this.type = type;
    }

    public String getDisplayName() { return displayName; }
    public String getExtension() { return extension; }
    public FormatType getType() { return type; }
    public boolean canCompress() { return type != FormatType.ARCHIVE_READONLY; }

    /**
     * 该格式是否需要 NDK native 库
     */
    public boolean requiresNative() {
        switch (this) {
            case ZIP:
            case GZIP:
                return false; // java.util.zip 原生支持
            case SEVEN_Z:
            case TAR:
            case BZIP2:
            case XZ:
            case LZ4:
            case ZSTD:
            case ZPAQ:
            case CMIX:
            case LZMA:
            case CPIO:
            case AR:
            case ARJ:
                return true; // 需要第三方库（部分 native）
            case Z:
            case RPM:
            case RAR:
            case CAB:
                return true; // native 解码
            case OPUS:
            case AV1:
            case AVIF:
                return true; // 必须 native
            default:
                return true;
        }
    }
}
