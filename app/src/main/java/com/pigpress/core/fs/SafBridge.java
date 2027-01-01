package com.pigpress.core.fs;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import com.pigpress.core.ui.FileItem;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * SAF 桥（dev263）：Android/data 受限区的授权访问通道
 *
 * 背景：Android 11+ FUSE 拦截第三方 App 对 Android/data 的目录枚举（listFiles 空）
 * ——MANAGE_EXTERNAL_STORAGE 也拿不到枚举权。现役文件管理器通用解法 = SAF 授权树
 * （ACTION_OPEN_DOCUMENT_TREE）。ColorOS 的 DocumentsUI 历来对 Android/data 授权较宽松，
 * 能否选成功以真机实测为准。
 *
 * 合规：SAF 是系统公开 API，访问的是用户主动授权的目录——与"绕过限制"不同，
 * 这是 Google 设计的正规访问通道（用户知情+显式授权）。
 *
 * docId 规则（externalstorage provider）：primary:Android/data/xxx/yyy
 * 从 tree URI（授权根=primary:Android/data）+ 相对路径直接构建 docId，
 * 免逐级 query（一个相对路径一次 buildDocumentUriUsingTree 即可读写）。
 */
public class SafBridge {
    public static final String PREF = "saf_bridge";
    public static final String KEY_TREE = "android_data_tree";
    public static final String KEY_PKG_PREFIX = "pkg_tree_";   // dev286: 按包授权表前缀

    /** 主存储 Android/data 根（授权目标） */
    public static File androidDataRoot() {
        return new File(android.os.Environment.getExternalStorageDirectory(), "Android/data");
    }

    /** 路径是否处于受管的 Android/data 子树 */
    public static boolean inManagedTree(File dir) {
        String p;
        try { p = dir.getCanonicalPath(); } catch (Throwable t) { p = dir.getAbsolutePath(); }
        return p.startsWith(androidDataRoot().getAbsolutePath());
    }

    /** dev269: 是否就是 Android/data 根本身（包名合成列表只在这层做） */
    public static boolean isAndroidDataRoot(File dir) {
        String p;
        try { p = dir.getCanonicalPath(); } catch (Throwable t) { p = dir.getAbsolutePath(); }
        return p.equals(androidDataRoot().getAbsolutePath());
    }

    /** dev276: 是否 Android/data 下的一级包目录（Android/data/<pkg>）——子目录层合成用 */
    public static boolean isAndroidDataPkgDir(File dir) {
        try {
            File parent = dir.getCanonicalFile().getParentFile();
            return parent != null && isAndroidDataRoot(parent);
        } catch (Throwable t) { return false; }
    }

    public static Uri getTreeUri(Context ctx) {
        String s = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_TREE, null);
        if (s == null) return null;
        try { return Uri.parse(s); } catch (Throwable t) { return null; }
    }

    // ===== dev286: 按包授权表（MT 2.26.12 同款姿势）=====
    // 真机实证（12-12 TA）：ColorOS 15 DocumentsUI 保护名单只卡 Android/、data 层，
    // com 以下全放行 → INITIAL_URI 直指 Android/data/<pkg>，用户"使用此文件夹"
    // 授权单包树 → flags 195 的 PREFIX grant 使树内前缀 docId 全放行。

    /** 提取路径对应的 Android/data/<pkg> 的包名；非包层级返回 null */
    public static String pkgOf(File dir) {
        String p;
        try { p = dir.getCanonicalPath(); } catch (Throwable t) { p = dir.getAbsolutePath(); }
        String root = androidDataRoot().getAbsolutePath();
        if (!p.startsWith(root)) return null;
        String rel = p.length() > root.length() ? p.substring(root.length() + 1) : "";
        if (rel.isEmpty()) return null;                       // data 根本身
        return rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel;
    }

    /** 保存按包授权树（key=pkg_tree_<pkg>） */
    public static void saveTreeUriForPackage(Context ctx, String pkg, Uri tree) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_PKG_PREFIX + pkg, tree.toString()).apply();
    }

    /** 查按包授权树；无则返回 null（调用方退全局树） */
    public static Uri getTreeUriForPackage(Context ctx, String pkg) {
        if (pkg == null) return null;
        String s = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY_PKG_PREFIX + pkg, null);
        if (s == null) return null;
        try { return Uri.parse(s); } catch (Throwable t) { return null; }
    }

    /** dev286: 树选择器——按包树优先，无按包授权退全局树（dev266 根/data 授权） */
    public static Uri resolveTreeUri(Context ctx, File dir) {
        Uri t = getTreeUriForPackage(ctx, pkgOf(dir));
        return t != null ? t : getTreeUri(ctx);
    }

    /**
     * dev266: 已授权树能否覆盖 Android/data——
     * 专属授权（primary:Android/data）或全盘授权（primary:）都算；
     * tree 权限是子树语义，根授权下拼 primary:Android/data/... docId 照常访问
     * （ColorOS DocumentsUI 藏 data 目录时的兜底路线，MT 同款原理）
     */
    public static boolean isDataCapableTree(Uri tree) {
        if (tree == null) return false;
        String s = tree.toString();
        return s.contains("primary%3AAndroid%2Fdata") || s.contains("primary:Android/data")
                || s.equals("content://com.android.externalstorage.documents/tree/primary%3A")
                || s.endsWith("/tree/primary%3A");
    }

    public static void saveTreeUri(Context ctx, Uri tree) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_TREE, tree.toString()).apply();
    }

    /** 相对 Android/data 的子路径（含自身）→ docId。例：/storage/emulated/0/Android/data/com.a → primary:Android/data/com.a */
    public static String docIdFor(File dir) {
        String root = androidDataRoot().getAbsolutePath();
        String p;
        try { p = dir.getCanonicalPath(); } catch (Throwable t) { p = dir.getAbsolutePath(); }
        String rel = p.equals(root) ? "" : p.substring(root.length() + 1);
        return rel.isEmpty() ? "primary:Android/data" : "primary:Android/data/" + rel;
    }

    /** 列目录：返回带 safDocId 的 FileItem（虚拟 file=真实受限路径，元数据显式传） */
    public static List<FileItem> listChildren(Context ctx, File dir) {
        Uri tree = resolveTreeUri(ctx, dir);   // dev286: 按包树优先
        List<FileItem> out = new ArrayList<>();
        if (tree == null) return out;
        try {
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docIdFor(dir));
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docIdFor(dir));
            String[] proj = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED};
            try (Cursor c = ctx.getContentResolver().query(childrenUri, proj, null, null, null)) {
                if (c == null) return out;
                while (c.moveToNext()) {
                    String docId = c.getString(0);
                    String name = c.getString(1);
                    String mime = c.getString(2);
                    long size = c.isNull(3) ? 0 : c.getLong(3);
                    long mod = c.isNull(4) ? 0 : c.getLong(4);
                    boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                    if (name == null) continue;
                    File vf = new File(dir, name);
                    out.add(new FileItem(vf, docId, isDir, isDir ? 0 : size, mod));
                }
            }
            // docUri getType 只校验授权有效性（失效抛异常走 catch 清空）
            ctx.getContentResolver().getType(docUri);
        } catch (Throwable t) {
            out.clear();
        }
        return out;
    }

    /** 读 SAF 文件流（调用方自行关闭）；docId 所属包有按包树则用按包树 */
    public static InputStream openStream(Context ctx, String docId) throws Throwable {
        Uri tree = treeForDocId(ctx, docId);
        if (tree == null) throw new IllegalStateException("SAF 未授权");
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        return ctx.getContentResolver().openInputStream(docUri);
    }

    /** dev265: 删除 SAF 文档（移动=复制+删源；失败抛给调用方兜底，数据安全优先） */
    public static boolean deleteDocument(Context ctx, String docId) throws Throwable {
        Uri tree = treeForDocId(ctx, docId);
        if (tree == null) throw new IllegalStateException("SAF 未授权");
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        return DocumentsContract.deleteDocument(ctx.getContentResolver(), docUri);
    }

    /** dev286: docId → 树选择（docId=primary:Android/data/<pkg>/... 时按包树优先） */
    private static Uri treeForDocId(Context ctx, String docId) {
        if (docId != null && docId.startsWith("primary:Android/data/")) {
            String rel = docId.substring("primary:Android/data/".length());
            String pkg = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel;
            Uri t = getTreeUriForPackage(ctx, pkg);
            if (t != null) return t;
        }
        return getTreeUri(ctx);
    }
}
