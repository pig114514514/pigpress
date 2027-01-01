package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.format.pigchat.ChatData;
import com.pigpress.core.format.pigchat.Msg;
import com.pigpress.core.format.pigchat.PIGC;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * PigChat 未压缩包 (.pigc) 处理器 — v1.47.32
 * 与 PigChat 2.x 格式层互通（同一套 PIGC v5 编解码，纯 Java）。
 *
 * 解包布局：
 *   pigchat_meta.json   联系人/拍一拍/消息列表（type/timestamp/content + media 指向 media/）
 *   avatar_me.png / avatar_other.png   头像（如有）
 *   media/xxxx          媒体池（图片/语音/视频原样字节）
 *
 * 压缩：输入目录含 pigchat_meta.json 即按上述布局回装 .pigc。
 */
public class PigchatCHandler implements IFormatHandler {

    private static final String META = "pigchat_meta.json";

    @Override
    public CompressFormat getFormat() { return CompressFormat.PIGC; }

    // ===== 解包 =====
    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        try {
            ChatData data;
            try (FileInputStream fin = new FileInputStream(inputPath)) {
                data = PIGC.read(fin);
            }
            File outDir = new File(outputPath);
            outDir.mkdirs();

            // 头像
            if (data.myAvatar != null) writeFile(new File(outDir, "avatar_me.png"), data.myAvatar);
            if (data.otherAvatar != null) writeFile(new File(outDir, "avatar_other.png"), data.otherAvatar);
            // 媒体池
            File mediaDir = new File(outDir, "media");
            mediaDir.mkdirs();
            List<String[]> mediaList = new ArrayList<>(); // [path, exportedName]
            int idx = 0;
            for (Map.Entry<String, byte[]> e : data.mediaPool.entrySet()) {
                String name = safeName(e.getKey(), idx++);
                writeFile(new File(mediaDir, name), e.getValue());
                mediaList.add(new String[]{e.getKey(), "media/" + name});
            }
            // meta.json
            JSONObject meta = new JSONObject();
            meta.put("format", "pigchat-pigm-unpacked");
            meta.put("myName", data.myName);
            meta.put("otherName", data.otherName);
            meta.put("myPat", data.myPat);
            meta.put("otherPat", data.otherPat);
            JSONArray msgs = new JSONArray();
            int poolIdx = 0;
            for (int i = 0; i < data.messages.size(); i++) {
                Msg m = data.messages.get(i);
                JSONObject o = new JSONObject();
                o.put("fromMe", m.fromMe);
                o.put("type", m.type);
                o.put("timestamp", m.timestamp);
                o.put("content", m.content == null ? "" : m.content);
                // content 存的是 mediaPool key 的消息 → 指向导出文件
                String exported = lookupExported(mediaList, m.content);
                if (exported != null) o.put("mediaFile", exported);
                msgs.put(o);
            }
            meta.put("messages", msgs);
            writeFile(new File(outDir, META),
                    meta.toString(2).getBytes(StandardCharsets.UTF_8));
            callback.onComplete(outputPath, true, null);
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, "PIGC 解包失败: " + e.getMessage());
        }
    }

    // ===== 打包 =====
    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        try {
            File dir = new File(inputPath);
            File metaFile = new File(dir, META);
            if (!metaFile.isFile())
                throw new IOException("目录里没有 " + META + "（不是 PigChat 解包目录）");
            JSONObject meta;
            try {
                meta = new JSONObject(new String(readFile(metaFile), StandardCharsets.UTF_8));
            } catch (Throwable e) {
                throw new IOException(META + " 不是合法 JSON: " + e.getMessage());
            }
            // v1.47.33: 结构校验——挡住"随便一个目录 + 一个同名 json"混进来的情况
            JSONArray msgs0 = meta.optJSONArray("messages");
            if (msgs0 == null)
                throw new IOException(META + " 缺少 messages 数组（不是 PigChat 解包目录结构）");
            for (int i = 0; i < msgs0.length(); i++) {
                if (!(msgs0.opt(i) instanceof JSONObject))
                    throw new IOException("messages[" + i + "] 不是对象——" + META + " 结构损坏或被改动");
            }
            if (!dir.isDirectory())
                throw new IOException("输入不是目录");
            File mediaDir0 = new File(dir, "media");
            if (mediaDir0.exists() && !mediaDir0.isDirectory())
                throw new IOException("media 不是目录——目录结构不符合 PigChat 解包布局");
            // mediaFile 引用完整性：每条消息声明的 media/xxx 必须真实存在
            java.util.HashSet<String> have = new java.util.HashSet<>();
            File[] filesV = mediaDir0.listFiles();
            if (filesV != null) for (File f : filesV) have.add("media/" + f.getName());
            for (int i = 0; i < msgs0.length(); i++) {
                String mf = msgs0.getJSONObject(i).optString("mediaFile", "");
                if (!mf.isEmpty() && !have.contains(mf))
                    throw new IOException("消息 " + (i + 1) + " 引用的 " + mf + " 在 media/ 里不存在（目录不完整）");
            }

            ChatData data = new ChatData();
            data.myName = meta.optString("myName", "我");
            data.otherName = meta.optString("otherName", "对方");
            data.myPat = meta.optString("myPat", "");
            data.otherPat = meta.optString("otherPat", "");
            File avMe = new File(dir, "avatar_me.png");
            if (avMe.isFile()) data.myAvatar = readFile(avMe);
            File avOther = new File(dir, "avatar_other.png");
            if (avOther.isFile()) data.otherAvatar = readFile(avOther);

            // 重建媒体池：导出名 → 原始 key
            Map<String, byte[]> pool = data.mediaPool;
            // meta 消息里 mediaFile=media/xxx；key 需要还原。原 key 保存在导出时映射，
            // 解包目录里没有原始 key 信息 → 直接用导出名作为新 key（PigChat 读侧 mediaFile 匹配 pool key）。
            File mediaDir = new File(dir, "media");
            File[] files = mediaDir.listFiles();
            if (files != null) {
                java.util.Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
                for (File f : files) pool.put("media/" + f.getName(), readFile(f));
            }

            JSONArray msgs = meta.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject o = msgs.getJSONObject(i);
                    Msg m = new Msg();
                    m.fromMe = o.optBoolean("fromMe", false);
                    m.type = o.optInt("type", 0);
                    m.timestamp = o.optLong("timestamp", 0L);
                    String content = o.optString("content", "");
                    String mediaFile = o.optString("mediaFile", "");
                    if (!mediaFile.isEmpty() && pool.containsKey(mediaFile)) {
                        // 内容即媒体 key（图片/语音/视频消息的内容语义由 PigChat 定义）
                        content = mediaFile;
                    }
                    m.content = content;
                    data.messages.add(m);
                }
            }

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            PIGC.write(bos, data);
            writeFile(new File(outputPath), bos.toByteArray());
            callback.onComplete(outputPath, true, null);
        } catch (Throwable e) {
            callback.onComplete(outputPath, false, "PIGC 打包失败: " + e.getMessage());
        }
    }

    // ===== 列表 =====
    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> out = new ArrayList<>();
        try {
            ChatData data;
            try (FileInputStream fin = new FileInputStream(archivePath)) {
                data = PIGC.read(fin);
            }
            long totalMedia = 0;
            for (byte[] b : data.mediaPool.values()) totalMedia += b == null ? 0 : b.length;
            out.add(new ArchiveEntry("聊天信息", data.messages.size(), 0, true, System.currentTimeMillis()));
            out.add(new ArchiveEntry(data.otherName + " ↔ " + data.myName
                    + "（" + data.messages.size() + " 条消息，媒体 "
                    + data.mediaPool.size() + " 件 / " + (totalMedia / 1024) + "KB）",
                    0, 0, true, System.currentTimeMillis()));
        } catch (Throwable ignored) {}
        return out;
    }

    // ===== 工具 =====
    private static String lookupExported(List<String[]> mediaList, String content) {
        if (content == null) return null;
        for (String[] e : mediaList) if (e[0].equals(content)) return e[1];
        return null;
    }

    private static String safeName(String key, int idx) {
        String base = key.substring(key.lastIndexOf('/') + 1);
        base = base.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (base.isEmpty() || base.equals("_")) base = "media_" + idx;
        return base;
    }

    private static void writeFile(File f, byte[] b) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        fos.write(b);
        fos.close();
    }

    private static byte[] readFile(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        FileInputStream fin = new FileInputStream(f);
        byte[] buf = new byte[16384];
        int n;
        while ((n = fin.read(buf)) > 0) bos.write(buf, 0, n);
        fin.close();
        return bos.toByteArray();
    }
}
