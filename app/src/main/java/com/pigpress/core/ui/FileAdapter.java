package com.pigpress.core.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.CheckBox;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.pigpress.core.R;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 文件列表适配器 — 支持三种视图模式 + 多选模式
 */
public class FileAdapter extends RecyclerView.Adapter<FileAdapter.FileViewHolder> {

    private final Context context;
    private ViewMode viewMode;
    private final List<FileItem> items = new ArrayList<>();
    private boolean selectionMode = false;

    public interface OnItemClickListener { void onItemClick(FileItem item); }
    public interface OnItemLongClickListener { boolean onItemLongClick(FileItem item); }

    private OnItemClickListener clickListener;
    private OnItemLongClickListener longClickListener;
    private String lastFingerprint = "";

    // ===== v1.47.41: 缩略图（MT同款）=====
    private static final android.util.LruCache<String, android.graphics.Bitmap> thumbCache =
            new android.util.LruCache<String, android.graphics.Bitmap>(24 * 1024 * 1024) {
                @Override protected int sizeOf(String k, android.graphics.Bitmap v) {
                    return v.getByteCount();
                }
            };
    private static final java.util.concurrent.ExecutorService thumbPool =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "thumb"); t.setPriority(Thread.MIN_PRIORITY); return t;
            });

    private static boolean isThumbnailable(String ext) {
        if (ext == null) return false;
        switch (ext.toLowerCase()) {
            case "jpg": case "jpeg": case "png": case "webp": case "bmp": case "gif":
            case "heic": case "heif": case "avif":      // Android 12+ 平台解码
            case "jxl":                                  // v1.47.43: 自家 JxlHandler 解内嵌原图
            case "mp4": case "mkv": case "webm": case "mov": case "3gp": case "m4v": case "ts":
                return true;
            default:
                return false;
        }
    }

    /** 缩略图解码：图片=采样解码，jxl=自家引擎解出内嵌原图，视频=抽帧。约 128px，失败返回 null 保持图标 */
    private android.graphics.Bitmap decodeThumb(String path, String ext) {
        try {
            String e = ext.toLowerCase();
            if ("jxl".equals(e)) {
                // 解到 cache 再按 png 解码（缩略图一次就缓存，开销可接受）
                java.io.File dec = new java.io.File(context.getCacheDir(),
                        "jxl_thumb_" + Integer.toHexString(path.hashCode()) + ".png");
                if (!dec.exists() || dec.length() == 0) {
                    new com.pigpress.core.format.JxlHandler().extract(path, dec.getAbsolutePath(),
                            new com.pigpress.core.engine.ProgressCallback() {
                                @Override public boolean isCancelled() { return false; }
                                @Override public void onProgress(long c, long t, String m) { }
                                @Override public void onLog(String msg) { }
                                @Override public void onComplete(String p, boolean ok, String err) { }
                            });
                }
                if (!dec.exists() || dec.length() == 0) return null;
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(dec.getAbsolutePath(), o);
                int sample = 1;
                while (o.outWidth / (sample * 2) >= 128 && o.outHeight / (sample * 2) >= 128) sample *= 2;
                android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
                o2.inSampleSize = sample;
                android.graphics.Bitmap src = android.graphics.BitmapFactory.decodeFile(dec.getAbsolutePath(), o2);
                dec.delete();
                if (src == null) return null;
                return android.media.ThumbnailUtils.extractThumbnail(src, 128, 128);
            }
            if ("mp4".equals(e) || "mkv".equals(e) || "webm".equals(e) || "mov".equals(e)
                    || "3gp".equals(e) || "m4v".equals(e) || "ts".equals(e)) {
                android.graphics.Bitmap src = android.media.ThumbnailUtils.createVideoThumbnail(
                        path, android.provider.MediaStore.Video.Thumbnails.MINI_KIND);
                if (src == null) return null;
                return android.media.ThumbnailUtils.extractThumbnail(src, 128, 128);
            }
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(path, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (o.outWidth / (sample * 2) >= 128 && o.outHeight / (sample * 2) >= 128) sample *= 2;
            android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
            o2.inSampleSize = sample;
            android.graphics.Bitmap src = android.graphics.BitmapFactory.decodeFile(path, o2);
            if (src == null) return null;
            return android.media.ThumbnailUtils.extractThumbnail(src, 128, 128);
        } catch (Throwable t) {
            return null;
        }
    }

    public FileAdapter(Context context, ViewMode viewMode) {
        this.context = context;
        this.viewMode = viewMode;
    }

    public void setViewMode(ViewMode mode) {
        this.viewMode = mode;
        notifyDataSetChanged();
    }

    public void setOnItemClickListener(OnItemClickListener listener) { this.clickListener = listener; }
    public void setOnItemLongClickListener(OnItemLongClickListener listener) { this.longClickListener = listener; }

    public void setItems(List<FileItem> newItems) {
        items.clear();
        items.addAll(newItems);
        notifyIfChanged();
    }

    public void loadDirectory(File dir) {
        items.clear();
        File[] files = dir.listFiles();
        if (files != null) {
            List<File> fileList = new ArrayList<>(Arrays.asList(files));
            Collections.sort(fileList, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            for (File f : fileList) {
                if (!f.isHidden()) items.add(new FileItem(f));
            }
        }
        // 内容没变就不刷新：避免 inotify 抖动打断正在进行的长按手势
        notifyIfChanged();
    }

    /** 目录内容与上次一致时跳过 notifyDataSetChanged（防止刷新风暴吞掉长按/点击） */
    private void notifyIfChanged() {
        String fp = fingerprint();
        if (fp.equals(lastFingerprint)) return;
        lastFingerprint = fp;
        notifyDataSetChanged();
    }

    private String fingerprint() {
        StringBuilder sb = new StringBuilder(items.size() * 24);
        for (FileItem it : items) {
            sb.append(it.getName()).append(it.isDirectory() ? '/' : ':').append(';');
        }
        return sb.toString();
    }

    // ===== 多选模式 =====
    public void enterSelectionMode() {
        selectionMode = true;
        notifyDataSetChanged();
    }

    public void exitSelectionMode() {
        selectionMode = false;
        for (FileItem item : items) item.setSelected(false);
        notifyDataSetChanged();
    }

    public boolean isInSelectionMode() { return selectionMode; }

    /** v1.47.32: 跳转选中用（只读视图） */
    public List<FileItem> getItems() { return new ArrayList<>(items); }

    public List<FileItem> getSelectedItems() {
        List<FileItem> selected = new ArrayList<>();
        for (FileItem item : items) {
            if (item.isSelected()) selected.add(item);
        }
        return selected;
    }

    public int getSelectedCount() {
        int count = 0;
        for (FileItem item : items) if (item.isSelected()) count++;
        return count;
    }

    public void toggleSelection(FileItem item) {
        item.setSelected(!item.isSelected());
        int pos = items.indexOf(item);
        if (pos >= 0) notifyItemChanged(pos);
    }

    public FileItem getItem(int position) {
        return (position >= 0 && position < items.size()) ? items.get(position) : null;
    }

    public void clearSelections() {
        for (FileItem item : items) item.setSelected(false);
        notifyDataSetChanged();
    }

    public void setSelectionMode(boolean mode) {
        this.selectionMode = mode;
        if (!mode) clearSelections();
        notifyDataSetChanged();
    }

    @Override
    public int getItemViewType(int position) {
        switch (viewMode) {
            case GRID: return R.layout.item_grid;
            case LIST:
            case MT_MANAGER:
            default: return R.layout.item_list;
        }
    }

    @NonNull
    @Override
    public FileViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(context).inflate(viewType, parent, false);
        return new FileViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull FileViewHolder holder, int position) {
        FileItem item = items.get(position);
        holder.tvName.setText(item.getName());

        int iconRes = item.isDirectory()
                ? R.drawable.ic_folder
                // dev279: 字母分卷（x.tar.partaa）——后缀段查不到表，按全名判，防"有按钮无图标"漂移
                : (com.pigpress.core.format.FormatRegistry.isAlphaSplit(item.getName())
                    ? R.drawable.ic_archive : getIconForExtension(item.getExtension()));

        // v1.47.47: MT 同款类型徽标（PDF/DOC/XLS… 彩色方块+后缀字），带缓存的位图
        android.graphics.Bitmap badge = item.isDirectory()
                ? null : FileTypeIcons.badge(context, item.getExtension());

        // v1.47.41: 图片/视频缩略图（MT同款）——LruCache + 后台解码，未命中先显示图标
        boolean showThumb = false;

        // dev265: Android/data、Android/obb 包名目录显示 App 图标（MT 同款，B 站用户反馈）——
        // 命中 PackageManager 即贴图；非包名目录回退原图标
        if (item.isDirectory()) {
            String abs = item.getFile().getAbsolutePath();
            if (abs.contains("/Android/data/") || abs.contains("/Android/obb/")) {
                android.graphics.Bitmap ai = FileTypeIcons.appIcon(context, item.getName());
                if (ai != null) {
                    holder.ivIcon.setImageBitmap(ai);
                    holder.ivIcon.setTag(null);
                    showThumb = true; // 复用缩略图通道：后续分支不再覆盖图标
                }
            }
        }

        // dev289: APK 文件直接显示内嵌 App 图标（TA 13 日钦定"apk 图标改成软件图标"，MT 同款）——
        // 解析失败或 apks/xapk/aab → 退 v1.47.47 绿底 APK 徽标
        boolean isApkFile = false;
        if (!item.isDirectory()) {
            String ext = item.getExtension();
            if (ext != null && (ext.equalsIgnoreCase("apk") || ext.equalsIgnoreCase("apks")
                    || ext.equalsIgnoreCase("xapk") || ext.equalsIgnoreCase("aab"))) {
                isApkFile = true;
                android.graphics.Bitmap ai = FileTypeIcons.apkFileIcon(context,
                        item.getFile().getAbsolutePath(), item.getSize());
                if (ai != null) {
                    holder.ivIcon.setImageBitmap(ai);
                    holder.ivIcon.setTag(null);
                    showThumb = true;
                }
            }
        }

        if (!item.isDirectory() && !showThumb && isThumbnailable(item.getExtension())) {
            final String key = item.getName() + "@" + item.getSize();
            final String path = item.getFile().getAbsolutePath();
            final ImageView iv = holder.ivIcon;
            final String tagBefore = key;
            android.graphics.Bitmap cached = thumbCache.get(key);
            if (cached != null && !cached.isRecycled()) {
                iv.setImageBitmap(cached);
                showThumb = true;
            } else {
                iv.setImageResource(iconRes);
                iv.setTag(key);
                thumbPool.execute(() -> {
                    android.graphics.Bitmap bmp = decodeThumb(path, item.getExtension());
                    if (bmp == null) return;
                    thumbCache.put(key, bmp);
                    iv.post(() -> { if (tagBefore.equals(iv.getTag())) iv.setImageBitmap(bmp); });
                });
            }
        }
        if (!showThumb) {
            if (badge != null) holder.ivIcon.setImageBitmap(badge);   // dev289: 徽标通道正式接通
            else holder.ivIcon.setImageResource(iconRes);
        }

        if (viewMode == ViewMode.GRID) {
            holder.tvSize.setText(item.getSizeString());
            if (!showThumb) {
                if (badge != null) holder.ivIcon.setImageBitmap(badge);
                else holder.ivIcon.setImageResource(iconRes);
            }
            holder.tvDate.setVisibility(View.GONE);
        } else {
            // 对齐 MT 节奏：目录不显示 <DIR>（图标已表达），元信息恒一行
            holder.tvSize.setText(item.isDirectory() ? "" : item.getSizeString());
            holder.tvDate.setText(item.getShortDateString());
            if (!showThumb) {
                if (badge != null) holder.ivIcon.setImageBitmap(badge);
                else holder.ivIcon.setImageResource(iconRes);
            }
            holder.tvDate.setVisibility(View.VISIBLE);
        }

        // checkbox 纯显示：点击穿透到整行，避免 checkbox 吞掉点击只翻视觉不改数据
        holder.checkBox.setClickable(false);
        holder.checkBox.setFocusable(false);
        holder.checkBox.setLongClickable(false);

        // 多选模式下显示 checkbox
        if (selectionMode) {
            holder.checkBox.setVisibility(View.VISIBLE);
            holder.checkBox.setChecked(item.isSelected());
        } else {
            holder.checkBox.setVisibility(View.GONE);
        }

        // 选中高亮
        holder.itemView.setBackgroundColor(item.isSelected() ?
            holder.itemView.getContext().getColor(R.color.selection_highlight) : 0x00000000);

        holder.itemView.setOnClickListener(v -> {
            if (clickListener != null) clickListener.onItemClick(item);
        });
        holder.itemView.setOnLongClickListener(v -> {
            if (longClickListener != null) return longClickListener.onItemLongClick(item);
            return false;
        });
    }

    /** v1.47.29→dev224: 压缩包图标白名单已收编进 FormatRegistry（单一真源，防再漂移） */

    private int getIconForExtension(String ext) {
        if (ext == null) return R.drawable.ic_file;
        String e = ext.toLowerCase();
        if (com.pigpress.core.format.FormatRegistry.isArchiveExt(e)) return R.drawable.ic_archive;
        switch (e) {
            case "opus": case "mp3": case "wav": case "flac": case "aac":
                return R.drawable.ic_audio;
            case "mp4": case "mkv": case "avi": case "mov": case "webm":
                return R.drawable.ic_video;
            case "avif": case "jxl": case "jpg": case "jpeg": case "png": case "webp": case "gif":
                return R.drawable.ic_image;
            case "txt": case "md": case "log":
                return R.drawable.ic_text;
            default:
                return R.drawable.ic_file;
        }
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class FileViewHolder extends RecyclerView.ViewHolder {
        ImageView ivIcon;
        TextView tvName;
        TextView tvSize;
        TextView tvDate;
        CheckBox checkBox;

        FileViewHolder(View itemView) {
            super(itemView);
            ivIcon = itemView.findViewById(R.id.ivIcon);
            tvName = itemView.findViewById(R.id.tvName);
            tvSize = itemView.findViewById(R.id.tvSize);
            tvDate = itemView.findViewById(R.id.tvDate);
            checkBox = itemView.findViewById(R.id.cbSelect);
        }
    }
}
