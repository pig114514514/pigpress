package com.pigpress.core.apk;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK 只读解析器（dev261 阶段一：通用编辑器的查看层）
 *
 * 法律定性：APK 编辑工具天生中性（apktool/jadx 公开十几年；软保条例 17 条明确
 * 学习研究豁免）——与 DRM 规避完全两个世界。本类只做只读解析，不修改不重签。
 *
 * 纯 Java 无第三方依赖：
 *  - AXML（二进制 AndroidManifest.xml）→ 明文 XML（自研解析，格式公开稳定）
 *  - Dex 类列表（header+string_ids+type_ids，MUTF-8）
 *  - zip 元数据（图标探测/文件清单/大小）——java.util.zip 标准库
 *
 * 局限（阶段一交底）：不做 arsc 资源反查（@ref 属性显示为引用值），
 * 不解析 v2 签名块（阶段二），不支持 split APK。
 */
public class ApkInfoParser {

    public static class ApkInfo {
        public String packageName = "", versionName = "", label = "";
        public long versionCode = -1;
        public int minSdk = -1, targetSdk = -1;
        public boolean debuggable = false;
        public String iconPath = null;          // 最大分辨率 icon 在 zip 里的路径
        public long iconSize = 0;
        public final List<String> permissions = new ArrayList<>();
        public final List<String> activities = new ArrayList<>();
        public final List<String> services = new ArrayList<>();
        public final List<String> receivers = new ArrayList<>();
        public final List<String> providers = new ArrayList<>();
        public final List<String> dexFiles = new ArrayList<>();
        public final List<String> classes = new ArrayList<>();   // 全 dex 类名
        public String manifestXml = "";
        public int entryCount = 0;
        public long apkSize = 0;
    }

    public static ApkInfo parse(File apk) throws Exception {
        ApkInfo info = new ApkInfo();
        info.apkSize = apk.length();

        byte[] manifest = null;
        List<byte[]> dexes = new ArrayList<>();
        List<String> iconCandidates = new ArrayList<>();

        try (ZipFile zf = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                info.entryCount++;
                String n = e.getName();
                if (n.equals("AndroidManifest.xml")) {
                    manifest = readAll(zf.getInputStream(e));
                } else if (n.startsWith("classes") && n.endsWith(".dex")) {
                    info.dexFiles.add(n);
                    dexes.add(readAll(zf.getInputStream(e)));
                } else if ((n.startsWith("res/") || n.startsWith("mipmap")) && n.contains("ic_launcher")
                        && (n.endsWith(".png") || n.endsWith(".webp") || n.endsWith(".jpg"))) {
                    iconCandidates.add(n);
                }
            }
            // 图标：优先不带 _fg/_bg 的完整 icon（adaptive 前景层不是用户看到的图标），同口径内挑最大
            long best = -1;
            for (String c : iconCandidates) {
                String lc = c.toLowerCase();
                boolean fullIcon = !lc.contains("_fg") && !lc.contains("_bg") && !lc.contains("_round");
                if (!fullIcon) continue;
                ZipEntry e = zf.getEntry(c);
                if (e.getSize() > best) { best = e.getSize(); info.iconPath = c; info.iconSize = best; }
            }
        }

        if (manifest == null) throw new IllegalArgumentException("不是有效 APK（无 AndroidManifest.xml）");
        info.manifestXml = AxmlParser.toXml(manifest, info);
        for (byte[] d : dexes) info.classes.addAll(DexParser.listClasses(d));
        java.util.Collections.sort(info.classes);
        return info;
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int r;
        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
        return bo.toByteArray();
    }

    // ===================== AXML 解析 =====================

    /** 二进制 XML → 明文。同时把 manifest 元数据回填进 info */
    static class AxmlParser {
        static final int RES_STRING_POOL = 0x0001;
        static final int RES_XML_START_EL = 0x0102;
        static final int RES_XML_END_EL = 0x0103;
        static final int RES_XML_CDATA = 0x0104;

        static String[] pool;
        static int sp;      // 缩进深度

        static String toXml(byte[] d, ApkInfo info) throws Exception {
            StringBuilder sb = new StringBuilder();
            sp = 0;
            int off = 8; // 文件头(type2+headerSize2+size4)
            while (off + 8 <= d.length) {
                int type = le16(d, off) & 0xFFFF;
                int csize = le32(d, off + 4);
                if (csize <= 0) break;
                switch (type) {
                    case RES_STRING_POOL: pool = parseStringPool(d, off); break;
                    case RES_XML_START_EL: {
                        // 头: type2 hs2 size4 line4 comment4=16, ns4 name4 → name@off+20
                        int nameIdx = le32(d, off + 20);
                        String tag = s(pool, nameIdx);
                        int attrCount = le16(d, off + 28) & 0xFFFF;
                        int attrStart = le16(d, off + 24) & 0xFFFF;
                        int attrSize = le16(d, off + 26) & 0xFFFF;
                        if (attrSize < 20) attrSize = 20;
                        StringBuilder attrs = new StringBuilder();
                        String nameVal = null;
                        // attributeStart 相对 attrExt 结构头（off+16），不是相对 chunk 头——aapt 布局实测校准
                        int base = off + 16 + attrStart;
                        for (int i = 0; i < attrCount; i++) {
                            int a = base + i * attrSize;
                            int aName = le32(d, a + 4);
                            int rawVal = le32(d, a + 8);
                            int dataType = d[a + 15] & 0xFF;
                            int data = le32(d, a + 16);
                            String name = s(pool, aName);
                            String val = attrValue(rawVal, dataType, data);
                            attrs.append(" android:").append(name).append("=\"").append(esc(val)).append("\"");
                            if (name.equals("name")) nameVal = val;
                            if (tag.equals("manifest")) applyManifestAttr(info, name, dataType, rawVal, data);
                            if (tag.equals("uses-sdk")) applySdk(info, name, data);
                            if (tag.equals("application")) {
                                if (name.equals("debuggable")) info.debuggable = data != 0;
                                else if (name.equals("label") && !val.startsWith("@ref/")) info.label = val;
                            }
                        }
                        // 组件收集（Manifest 里 activity/service/receiver/provider/uses-permission 全走 android:name）
                        if (nameVal != null) {
                            switch (tag) {
                                case "uses-permission": info.permissions.add(nameVal); break;
                                case "activity": case "activity-alias":
                                    info.activities.add(qualify(info.packageName, nameVal)); break;
                                case "service": info.services.add(qualify(info.packageName, nameVal)); break;
                                case "receiver": info.receivers.add(qualify(info.packageName, nameVal)); break;
                                case "provider": info.providers.add(qualify(info.packageName, nameVal)); break;
                                default: break;
                            }
                        }
                        // aapt2 实际总是写 START+END 对；无子元素时合并成单行 <tag ... />
                        int mySize = le32(d, off + 4);
                        int nx = off + mySize;
                        boolean selfClosed = nx + 8 <= d.length && (le16(d, nx) & 0xFFFF) == RES_XML_END_EL
                                && le32(d, off + 20) == le32(d, nx + 20);
                        if (selfClosed) {
                            sb.append(ind()).append('<').append(tag).append(attrs).append(" />\n");
                            off = nx;  // 主循环还会 +csize，正好跳过 END chunk
                        } else {
                            sb.append(ind()).append('<').append(tag).append(attrs).append(">\n");
                            sp++;
                        }
                        break;
                    }
                    case RES_XML_END_EL: {
                        int nameIdx = le32(d, off + 20);
                        String tag = s(pool, nameIdx);
                        sp--; if (sp < 0) sp = 0;
                        sb.append(ind()).append("</").append(tag).append(">\n");
                        break;
                    }
                    case RES_XML_CDATA: {
                        int dataIdx = le32(d, off + 16);
                        String t = safe(pool, dataIdx);
                        if (t != null && !t.trim().isEmpty()) sb.append(ind()).append(esc(t.trim())).append('\n');
                        break;
                    }
                    default: break;
                }
                off += csize;
            }
            pool = null;
            return sb.toString().trim();
        }

        // 预扫配对：同名 START/END 之间有无子元素（START_EL/CDATA）决定自闭合
        /** 自闭合判定：从本元素后扫，跳过 NS/CDATA，第一个遇到的 START_EL（有子元素/嵌套）或异名 END_EL → 非自闭合；同名 END_EL → 自闭合 */
        private static boolean isSelfClosed(byte[] d, int startOff) {
            String tag = s(pool, le32(d, startOff + 20));
            if (tag == null) return true;
            int off = startOff + le32(d, startOff + 4);
            while (off + 8 <= d.length) {
                int type = le16(d, off) & 0xFFFF;
                int csize = le32(d, off + 4);
                if (csize <= 0) break;
                if (type == RES_XML_START_EL) {
                    return false;
                } else if (type == RES_XML_END_EL) {
                    int n = le32(d, off + 20);
                    return tag.equals(s(pool, n));
                }
                off += csize;
            }
            return true;
        }

        private static void applyManifestAttr(ApkInfo info, String name, int dataType, int rawVal, int data) {
            if (name.equals("package")) info.packageName = s(pool, rawVal);
            else if (name.equals("versionName")) info.versionName = s(pool, rawVal);
            else if (name.equals("versionCode")) info.versionCode = data & 0xFFFFFFFFL;
        }
        private static void applySdk(ApkInfo info, String name, int data) {
            if (name.equals("minSdkVersion")) info.minSdk = data;
            else if (name.equals("targetSdkVersion")) info.targetSdk = data;
        }

        /** Manifest 相对组件名（.MainActivity）补全包前缀 */
        static String qualify(String pkg, String name) {
            if (name.startsWith(".")) return pkg + name;
            return name;
        }

        static String attrValue(int rawVal, int dataType, int data) {
            if (rawVal != 0xFFFFFFFF) return s(pool, rawVal);
            switch (dataType) {
                case 0x03: return s(pool, data);
                case 0x10: return String.valueOf(data);
                case 0x11: return "0x" + Integer.toHexString(data);
                case 0x12: return data != 0 ? "true" : "false";
                case 0x01: return "@ref/0x" + Integer.toHexString(data);
                default: return String.valueOf(data);
            }
        }

        static String[] parseStringPool(byte[] d, int off) {
            int count = le32(d, off + 8);
            int flags = le32(d, off + 16);
            int stringsStart = le32(d, off + 20);
            boolean utf8 = (flags & 0x100) != 0;
            String[] out = new String[count];
            for (int i = 0; i < count; i++) {
                int strOff = off + stringsStart + le32(d, off + 28 + i * 4);
                try {
                    if (utf8) {
                        int p = strOff;
                        int[] dec = new int[1];
                        u8len(d, p, dec); p += dec[0];          // 字符数（跳过）
                        int byteLen = u8len(d, p, dec); p += dec[0];
                        if (byteLen < 0 || p + byteLen > d.length) byteLen = Math.min(byteLen, d.length - p);
                        out[i] = new String(d, p, Math.max(0, byteLen), "UTF-8");
                    } else {
                        int p = strOff;
                        int[] dec = new int[1];
                        int charLen = u16len(d, p, dec); p += dec[0];
                        if (charLen < 0 || p + charLen * 2 > d.length) { out[i] = ""; continue; }
                        StringBuilder sb2 = new StringBuilder(charLen);
                        for (int c = 0; c < charLen; c++) sb2.append((char) le16(d, p + c * 2));
                        out[i] = sb2.toString();
                    }
                } catch (Throwable t) { out[i] = ""; }
            }
            return out;
        }
        // UTF-8 pool 长度 varint：≥0x80 时 ((b0&0x7f)<<8)|b1；dec[0]=消耗字节数
        static int u8len(byte[] d, int p, int[] dec) {
            int b0 = d[p] & 0xFF;
            if (b0 >= 0x80) { dec[0] = 2; return ((b0 & 0x7F) << 8) | (d[p + 1] & 0xFF); }
            dec[0] = 1; return b0;
        }
        static int u16len(byte[] d, int p, int[] dec) {
            int b0 = le16(d, p) & 0xFFFF;
            if (b0 >= 0x8000) { dec[0] = 4; return ((b0 & 0x7FFF) << 16) | le16(d, p + 2); }
            dec[0] = 2; return b0;
        }

        static String safe(String[] p, int i) { return (p != null && i >= 0 && i < p.length) ? p[i] : null; }
        static String s(String[] p, int i) { String r = safe(p, i); return r == null ? "" : r; }
        static String ind() { StringBuilder b = new StringBuilder(); for (int i = 0; i < sp; i++) b.append("  "); return b.toString(); }
        static String esc(String t) { return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }
    }

    // ===================== Dex 类列表 =====================

    static class DexParser {
        static List<String> listClasses(byte[] d) throws Exception {
            List<String> out = new ArrayList<>();
            if (d.length < 0x70 || !(d[0] == 'd' && d[1] == 'e' && d[2] == 'x' && d[3] == '\n')) return out;
            int strCount = le32(d, 0x38), strOff = le32(d, 0x3C);
            int typeCount = le32(d, 0x40), typeOff = le32(d, 0x44);
            String[] strs = new String[strCount];
            for (int i = 0; i < strCount; i++) {
                int so = le32(d, strOff + i * 4);
                try {
                    int p = so;
                    int len = 0, shift = 0, b;
                    do { b = d[p++] & 0xFF; len |= (b & 0x7F) << shift; shift += 7; } while ((b & 0x80) != 0 && p < d.length);
                    if (len < 0 || p + len > d.length) continue;
                    strs[i] = new String(d, p, len, "UTF-8");
                } catch (Throwable t) { strs[i] = ""; }
            }
            for (int i = 0; i < typeCount; i++) {
                int di = le32(d, typeOff + i * 4);
                if (di >= 0 && di < strs.length) {
                    String desc = strs[di];
                    if (desc != null && desc.startsWith("L") && desc.endsWith(";")) {
                        out.add(desc.substring(1, desc.length() - 1).replace('/', '.'));
                    }
                }
            }
            return out;
        }
    }

    static int le16(byte[] d, int p) { return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8); }
    static int le32(byte[] d, int p) {
        return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8) | ((d[p + 2] & 0xFF) << 16) | ((d[p + 3] & 0xFF) << 24);
    }

    // ===================== 云机自测入口 =====================

    public static void main(String[] args) throws Exception {
        ApkInfo info = parse(new File(args[0]));
        System.out.println("package=" + info.packageName);
        System.out.println("versionName=" + info.versionName + "  versionCode=" + info.versionCode);
        System.out.println("minSdk=" + info.minSdk + "  targetSdk=" + info.targetSdk
                + "  debuggable=" + info.debuggable);
        System.out.println("icon=" + info.iconPath + " (" + info.iconSize + "B)");
        System.out.println("dex=" + info.dexFiles + "  classes=" + info.classes.size() + "  entries=" + info.entryCount);
        System.out.println("permissions(" + info.permissions.size() + "): " + info.permissions);
        System.out.println("---- Manifest 前 30 行 ----");
        String[] lines = info.manifestXml.split("\n");
        for (int i = 0; i < Math.min(30, lines.length); i++) System.out.println(lines[i]);
    }
}
