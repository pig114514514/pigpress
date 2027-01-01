package com.pigpress.core.config;

/**
 * 用户可配置的压缩参数
 * 所有字段都有合理的默认值，用户可逐项覆盖
 */
public class CompressConfig {

    // ===== 归档参数 =====
    private CompressFormat format = CompressFormat.ZIP;
    private int level = 5;                  // 压缩级别 0-9（0=仅存储）
    private int dictionarySize = 1 << 24;   // 字典大小，默认 16MB
    private boolean solidArchive = false;    // 固实压缩（7z 用）
    private int threadCount = Runtime.getRuntime().availableProcessors();
    private int zBitsOverride = 0;          // Z(Unix) 码宽覆盖：0=跟随级别，9/12/14/16=设置强制
    private boolean wvHybrid = false;       // WavPack 混合模式（⚠ 有损）
    private int wvBitrate = 96;             // WavPack 混合码率 kbps (32-320)
    private String lrzipBackend = "";       // v1.47.19: LRZIP 后端（""=默认 LZMA；LZO/GZIP/BZIP2/ZPAQ/NONE）
    private int lrzipWindowMb = 0;          // dev246: LRZIP rzip 窗口 MB（0=自动；64=安全档；256=猛档。手机跑不开大窗口，TA 实证）

    // ===== 系统资源 =====
    private int cpuCoreMask = 0xFF;         // CPU 核心位掩码（bit0=核心0, bit1=核心1...）默认全选
    private long memoryLimitMB = 512;       // 内存上限

    // ===== 加密（ZIP/7z，经内置 7zz 引擎）=====
    private String password = null;         // null/空 = 不加密；ZIP→AES-256，7z→AES-256+头加密

    // ===== 媒体参数 =====
    // Opus
    private int opusBitrate = 64000;         // Opus 码率 bps
    private int opusSampleRate = 48000;      // 采样率
    private int opusChannels = 2;            // 声道数

    // AV1
    private int av1Crf = 32;                 // AV1 质量 (0-63, 越大压缩率越高)
    private int av1Speed = 6;                // 编码速度 (0-10, 越快质量越低)
    private String av1Preset = "medium";     // 预设

    // 分卷大小（字节，0 = 不分卷）。压缩完成后按此大小切分为 .001/.002... 卷
    private long volumeSize = 0;

    // AVIF
    private int avifQuality = 60;            // AVIF 质量 (0-100)
    private int avifSpeed = 6;               // 编码速度 (0-10)

    // ===== Builder 模式 =====
    public static class Builder {
        private CompressConfig c = new CompressConfig();

        public Builder format(CompressFormat f) { c.format = f; return this; }
        public Builder level(int l) { c.level = l; return this; }
        public Builder dictionarySize(int bytes) { c.dictionarySize = bytes; return this; }
        public Builder solidArchive(boolean s) { c.solidArchive = s; return this; }
        public Builder threadCount(int t) { c.threadCount = t; return this; }
        public Builder cpuCoreMask(int mask) { c.cpuCoreMask = mask; return this; }
        public Builder memoryLimitMB(long mb) { c.memoryLimitMB = mb; return this; }
        public Builder opusBitrate(int b) { c.opusBitrate = b; return this; }
        public Builder av1Crf(int v) { c.av1Crf = v; return this; }
        public Builder av1Speed(int v) { c.av1Speed = v; return this; }
        public Builder avifQuality(int v) { c.avifQuality = v; return this; }
        public Builder avifSpeed(int v) { c.avifSpeed = v; return this; }
        public Builder opusSampleRate(int v) { c.opusSampleRate = v; return this; }
        public Builder opusChannels(int v) { c.opusChannels = v; return this; }
        public Builder volumeSize(long bytes) { c.volumeSize = bytes; return this; }
        public Builder zBits(int v) { c.zBitsOverride = v; return this; }
        public Builder wvHybrid(boolean v) { c.wvHybrid = v; return this; }
        public Builder wvBitrate(int v) { c.wvBitrate = v; return this; }
        public Builder lrzipBackend(String v) { c.lrzipBackend = v == null ? "" : v; return this; }
        public Builder lrzipWindowMb(int v) { c.lrzipWindowMb = v; return this; }
        public Builder password(String v) { c.password = v; return this; }

        public CompressConfig build() { return c; }
    }

    // ===== Getters =====
    public CompressFormat getFormat() { return format; }
    public int getLevel() { return level; }
    public int getDictionarySize() { return dictionarySize; }
    public boolean isSolidArchive() { return solidArchive; }
    public int getThreadCount() { return threadCount; }
    public int getZBits() { return zBitsOverride; }
    public boolean getWvHybrid() { return wvHybrid; }
    public int getWvBitrate() { return wvBitrate; }
    public String getLrzipBackend() { return lrzipBackend; }
    public int getLrzipWindowMb() { return lrzipWindowMb; }
    public int getCpuCoreMask() { return cpuCoreMask; }
    public long getMemoryLimitMB() { return memoryLimitMB; }
    public int getOpusBitrate() { return opusBitrate; }
    public int getOpusSampleRate() { return opusSampleRate; }
    public int getOpusChannels() { return opusChannels; }
    public int getAv1Crf() { return av1Crf; }
    public int getAv1Speed() { return av1Speed; }
    public String getAv1Preset() { return av1Preset; }
    public long getVolumeSize() { return volumeSize; }
    public String getPassword() { return password == null ? "" : password; }
    public int getAvifQuality() { return avifQuality; }
    public int getAvifSpeed() { return avifSpeed; }

    /** v1.47.31: 浅拷贝并换核心掩码（批量并行分核用；其余参数原样保留） */
    public CompressConfig withCoreMask(int newMask) {
        CompressConfig c = new CompressConfig();
        c.format = this.format; c.level = this.level; c.dictionarySize = this.dictionarySize;
        c.solidArchive = this.solidArchive; c.threadCount = this.threadCount;
        c.zBitsOverride = this.zBitsOverride; c.wvHybrid = this.wvHybrid;
        c.wvBitrate = this.wvBitrate; c.lrzipBackend = this.lrzipBackend; c.lrzipWindowMb = this.lrzipWindowMb;
        c.cpuCoreMask = newMask; c.memoryLimitMB = this.memoryLimitMB;
        c.password = this.password;
        c.opusBitrate = this.opusBitrate; c.opusSampleRate = this.opusSampleRate;
        c.opusChannels = this.opusChannels;
        c.av1Crf = this.av1Crf; c.av1Speed = this.av1Speed; c.av1Preset = this.av1Preset;
        c.volumeSize = this.volumeSize;
        c.avifQuality = this.avifQuality; c.avifSpeed = this.avifSpeed;
        return c;
    }
}
