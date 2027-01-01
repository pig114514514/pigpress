package com.pigpress.core.engine;

/**
 * 压缩包内的条目（文件/目录）
 */
public class ArchiveEntry {
    private final String name;       // 相对路径
    private final long size;         // 原始大小
    private final long compressed;   // 压缩后大小
    private final boolean directory;
    private final long modifiedTime; // 毫秒时间戳

    public ArchiveEntry(String name, long size, long compressed, boolean directory, long modifiedTime) {
        this.name = name;
        this.size = size;
        this.compressed = compressed;
        this.directory = directory;
        this.modifiedTime = modifiedTime;
    }

    public String getName() { return name; }
    public long getSize() { return size; }
    public long getCompressed() { return compressed; }
    public boolean isDirectory() { return directory; }
    public long getModifiedTime() { return modifiedTime; }

    @Override
    public String toString() {
        return String.format("%s [%s] %,d→%,d", name, directory ? "DIR" : "FILE", size, compressed);
    }
}
