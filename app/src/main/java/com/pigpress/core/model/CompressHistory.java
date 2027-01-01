package com.pigpress.core.model;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 压缩历史 — 每次成功压缩追加一条记录，供曲线图展示压缩率走势。
 * 存储：files/compress_history.jsonl，最多保留 200 条。
 */
public final class CompressHistory {

    public static final class Entry {
        public long timeMs;
        public String label;   // 如 "7Z" 或 "批量×12"
        public long origBytes;
        public long compBytes;
        public long durationMs;

        public float ratio() {  // 压缩率 %，越低压得越狠
            return origBytes > 0 ? 100f * compBytes / origBytes : 0f;
        }
    }

    private static final int MAX_ENTRIES = 200;

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "compress_history.jsonl");
    }

    /** 追加一条记录（worker 线程调用安全） */
    public static void add(Context ctx, String label, long origBytes, long compBytes, long durationMs) {
        if (origBytes <= 0 || compBytes <= 0) return;
        try {
            JSONObject o = new JSONObject();
            o.put("t", System.currentTimeMillis());
            o.put("l", label);
            o.put("o", origBytes);
            o.put("c", compBytes);
            o.put("d", durationMs);
            Files.write(file(ctx).toPath(),
                    (o.toString() + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            trim(ctx);
        } catch (Throwable ignored) {}
    }

    /** 读取全部记录（按时间正序），超长时截掉最旧的 */
    public static synchronized List<Entry> load(Context ctx) {
        List<Entry> out = new ArrayList<>();
        try {
            File f = file(ctx);
            if (!f.exists()) return out;
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isEmpty()) continue;
                try {
                    JSONObject o = new JSONObject(line);
                    Entry e = new Entry();
                    e.timeMs = o.optLong("t");
                    e.label = o.optString("l", "?");
                    e.origBytes = o.optLong("o");
                    e.compBytes = o.optLong("c");
                    e.durationMs = o.optLong("d");
                    if (e.origBytes > 0 && e.compBytes > 0) out.add(e);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        // 截掉最旧的
        if (out.size() > MAX_ENTRIES) {
            out = new ArrayList<>(out.subList(out.size() - MAX_ENTRIES, out.size()));
        }
        return out;
    }

    public static void clear(Context ctx) {
        try { file(ctx).delete(); } catch (Throwable ignored) {}
    }

    private static void trim(Context ctx) {
        try {
            List<Entry> all = load(ctx);
            if (all.size() <= MAX_ENTRIES) return;
            List<Entry> keep = all.subList(all.size() - MAX_ENTRIES, all.size());
            StringBuilder sb = new StringBuilder();
            for (Entry e : keep) {
                JSONObject o = new JSONObject();
                o.put("t", e.timeMs);
                o.put("l", e.label);
                o.put("o", e.origBytes);
                o.put("c", e.compBytes);
                o.put("d", e.durationMs);
                sb.append(o).append('\n');
            }
            Files.write(file(ctx).toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }
}
