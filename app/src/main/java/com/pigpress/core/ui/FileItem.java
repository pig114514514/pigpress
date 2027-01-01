package com.pigpress.core.ui;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Locale;

/**
 * 文件项 — 用于列表/网格显示
 */
public class FileItem {
    private final File file;
    private final String name;
    private final boolean isDirectory;
    private final long size;
    private final long modified;
    private boolean isSelected;
    /** dev263: SAF 条目标记（Android/data 受限区）——非 null 时点击/长按走 SAF 通道 */
    public String safDocId;

    public FileItem(File file) {
        this.file = file;
        this.name = file.getName();
        this.isDirectory = file.isDirectory();
        this.size = file.length();
        this.modified = file.lastModified();
        this.isSelected = false;
    }

    /** dev263: SAF 条目——受限路径 stat 不可靠（isDirectory/length 返回假值），显式传元数据 */
    public FileItem(File file, String safDocId, boolean isDirectory, long size, long modified) {
        this.file = file;
        this.name = file.getName();
        this.isDirectory = isDirectory;
        this.size = size;
        this.modified = modified;
        this.safDocId = safDocId;
        this.isSelected = false;
    }

    /** v1.47.40: 虚拟条目构造——压缩包内嵌浏览用（file 为占位，不落盘） */
    public FileItem(String name, boolean isDirectory, long size, long modified) {
        this.file = new File(name);
        this.name = name;
        this.isDirectory = isDirectory;
        this.size = size;
        this.modified = modified;
        this.isSelected = false;
    }

    public File getFile() { return file; }
    public String getName() { return name.isEmpty() ? file.getAbsolutePath() : name; }
    public boolean isDirectory() { return isDirectory; }
    public long getSize() { return size; }
    public long getModified() { return modified; }
    public boolean isSelected() { return isSelected; }
    public void setSelected(boolean selected) { isSelected = selected; }

    public String getSizeString() {
        if (isDirectory) return "<DIR>";
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format(Locale.CHINA, "%.1f KB", size / 1024.0);
        if (size < 1024 * 1024 * 1024) return String.format(Locale.CHINA, "%.1f MB", size / (1024.0 * 1024));
        return String.format(Locale.CHINA, "%.2f GB", size / (1024.0 * 1024 * 1024));
    }

    public String getDateString() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(modified);
    }

    /** 列表用短日期：yy-MM-dd HH:mm（对齐 MT 管理器的紧凑节奏，防止元信息行换行） */
    public String getShortDateString() {
        return new SimpleDateFormat("yy-MM-dd HH:mm", Locale.CHINA).format(modified);
    }

    public String getExtension() {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(dot + 1).toLowerCase() : "";
    }
}
