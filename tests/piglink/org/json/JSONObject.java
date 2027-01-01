package org.json;

/** 桌面单测桩：仅覆盖 TransferProfile 用到的 API */
public class JSONObject {
    private final java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
    public JSONObject() {}
    public JSONObject(String s) {
        s = s.trim();
        if (!s.startsWith("{")) throw new IllegalArgumentException("bad json");
        s = s.substring(1, s.length() - 1);
        for (String part : splitTop(s)) {
            int c = part.indexOf(':');
            if (c < 0) continue;
            String k = unq(part.substring(0, c).trim());
            String v = part.substring(c + 1).trim();
            if (v.startsWith("\"")) m.put(k, unq(v));
            else if (v.equals("true")) m.put(k, Boolean.TRUE);
            else if (v.equals("false")) m.put(k, Boolean.FALSE);
            else m.put(k, new java.math.BigDecimal(v));
        }
    }
    private static java.util.List<String> splitTop(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        boolean inStr = false; int depth = 0; StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"' && (i == 0 || s.charAt(i - 1) != '\\')) inStr = !inStr;
            if (!inStr && ch == '{') depth++;
            if (!inStr && ch == '}') depth--;
            if (!inStr && ch == ',' && depth == 0) { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(ch);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }
    private static String unq(String s) {
        s = s.trim();
        if (s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1);
        return s.replace("\\\"", "\"").replace("\\\\", "\\");
    }
    public JSONObject put(String k, Object v) { m.put(k, v); return this; }
    public String optString(String k) { return optString(k, ""); }
    public String optString(String k, String d) { Object v = m.get(k); return v == null ? d : v.toString(); }
    public long optLong(String k) { return optLong(k, 0); }
    public long optLong(String k, long d) { Object v = m.get(k); return v instanceof Number ? ((Number) v).longValue() : d; }
    public int optInt(String k) { return optInt(k, 0); }
    public int optInt(String k, int d) { Object v = m.get(k); return v instanceof Number ? ((Number) v).intValue() : d; }
    public String toString() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (java.util.Map.Entry<String, Object> e : m.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":");
            Object v = e.getValue();
            if (v instanceof String) sb.append('"').append(v.toString().replace("\"", "\\\"")).append('"');
            else sb.append(v);
        }
        return sb.append('}').toString();
    }
}
