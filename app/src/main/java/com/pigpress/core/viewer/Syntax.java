package com.pigpress.core.viewer;

import android.graphics.Color;
import android.text.Editable;
import android.text.Spannable;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v1.47.54 语法着色引擎 (dev216/217)——轻量正则方案（MT 的语法高亮是词法分析器，咱先用够用版）：
 * - 按扩展名挑关键词集（java/kt/js/ts/py/c/cpp/sh/sql/json/xml/html/md）
 * - dev217: txt/log 专用着色——错误行标红（error/fail/exception/异常/失败/fatal）、时间戳标蓝
 * - 着色：关键词橙 / 字符串绿 / 注释灰 / 数字蓝
 * - 后台线程算区间，UI 线程套 span；300KB 上限（超出自动关，流畅模式兜底）
 */
public final class Syntax {

    // —— 着色方案（跟主流编辑器配色习惯走）——
    static final int C_KEYWORD = 0xFFCC7832;
    static final int C_STRING  = 0xFF6A8759;
    static final int C_COMMENT = 0xFF808080;
    static final int C_NUMBER  = 0xFF6897BB;
    private static final int C_ERROR = 0xFFE06C75;   // dev217: 日志错误行
    private static final int C_TIME  = 0xFF6897BB;   // 时间戳蓝

    /** 高亮上限：超出不再着色（2MB 上限的编辑器里，>300KB 着色会卡） */
    public static final int MAX_HIGHLIGHT = 300 * 1024;

    private static final String JAVA_KW =
        "abstract assert boolean break byte case catch char class const continue default do double else enum extends final finally float for goto if implements import instanceof int interface long native new package private protected public return short static strictfp super switch synchronized this throw throws transient try void volatile while var val true false null";
    private static final String JS_KW =
        "async await break case catch class const continue debugger default delete do else export extends finally for function if import in instanceof let new of return static super switch this throw try typeof var void while with yield true false null undefined";
    private static final String PY_KW =
        "and as assert async await break class continue def del elif else except False finally for from global if import in is lambda None nonlocal not or pass raise return True try while with yield self";
    private static final String SHELL_KW =
        "if then else elif fi for while do done case esac function in select until time return exit local export readonly declare set unset shift source alias echo cd ls rm mv cp mkdir chmod chown grep sed awk cat sudo apt";
    private static final String SQL_KW =
        "select from where insert into update delete set values create table drop alter index view join left right inner outer on group by order having limit offset distinct as and or not null primary key foreign references default unique check";

    private static final Map<String, String[]> LANGS = new HashMap<>();
    static {
        LANGS.put("java", JAVA_KW.split(" "));
        LANGS.put("kt", (JAVA_KW + " fun object override data sealed companion when is val lateinit init").split(" "));
        LANGS.put("js", JS_KW.split(" "));
        LANGS.put("ts", (JS_KW + " interface namespace declare readonly enum any string number boolean").split(" "));
        LANGS.put("py", PY_KW.split(" "));
        LANGS.put("c", (JAVA_KW + " struct union typedef sizeof include define ifdef endif pragma").split(" "));
        LANGS.put("cpp", (JAVA_KW + " struct union typedef sizeof include template namespace using public private protected virtual override").split(" "));
        LANGS.put("h", (JAVA_KW + " struct typedef include define ifdef endif").split(" "));
        LANGS.put("sh", SHELL_KW.split(" "));
        LANGS.put("sql", SQL_KW.split(" "));
        LANGS.put("xml", new String[0]);
        LANGS.put("html", new String[0]);
        LANGS.put("md", new String[0]);
        LANGS.put("json", new String[0]);
        LANGS.put("log", new String[0]);
    }

    /** 扩展名→语言；不支持返回 null（不着色） */
    public static String detect(String fileName) {
        if (fileName == null) return null;
        String n = fileName.toLowerCase();
        int dot = n.lastIndexOf('.');
        if (dot < 0) return null;
        String ext = n.substring(dot + 1);
        if (ext.equals("yml")) return "xml";
        if (ext.equals("htm")) return "html";
        if (ext.equals("hpp") || ext.equals("cc")) return "cpp";
        if (ext.equals("bash") || ext.equals("zsh")) return "sh";
        if (ext.equals("txt") || ext.equals("log")) return "log";   // dev217: 纯文本/日志专用着色
        return LANGS.containsKey(ext) ? ext : null;
    }

    public static boolean supported(String fileName) { return detect(fileName) != null; }

    /** 着色区间结果 */
    public static class Span { int start, end, color; Span(int s, int e, int c) { start = s; end = e; color = c; } }

    /** 主入口：算着色区间 */
    public static List<Span> analyze(String text, String lang) {
        List<Span> out = new ArrayList<>();
        if (text == null || lang == null || text.length() > MAX_HIGHLIGHT) return out;
        if (lang.equals("log")) return analyzeLog(text);
        // 注释优先（灰），字符串次之（绿），关键词（橙），数字（蓝）
        if (lang.equals("py") || lang.equals("sh")) {
            addMatches(out, text, Pattern.compile("#[^\\n]*"), C_COMMENT);
        } else if (!lang.equals("xml") && !lang.equals("html") && !lang.equals("md") && !lang.equals("json")) {
            addMatches(out, text, Pattern.compile("/\\*[\\s\\S]*?\\*/|//[^\\n]*"), C_COMMENT);
        }
        addMatches(out, text, Pattern.compile("\"(\\\\.|[^\"\\\\\\n])*\"|'(\\\\.|[^'\\\\\\n])*'"), C_STRING);
        if (lang.equals("xml") || lang.equals("html")) {
            addMatches(out, text, Pattern.compile("<!--[\\s\\S]*?-->|</?[a-zA-Z][a-zA-Z0-9-]*"), C_KEYWORD);
        } else if (lang.equals("md")) {
            addMatches(out, text, Pattern.compile("^#{1,6} [^\\n]*|\\*\\*[^*\\n]+\\*\\*|`[^`\\n]+`", Pattern.MULTILINE), C_KEYWORD);
        } else if (lang.equals("json")) {
            addMatches(out, text, Pattern.compile("\"(\\\\.|[^\"\\\\])*\"(?=\\s*:)"), C_KEYWORD); // key 橙
        } else {
            String[] kws = LANGS.get(lang);
            if (kws != null && kws.length > 0) {
                StringBuilder re = new StringBuilder("\\b(?:");
                for (int i = 0; i < kws.length; i++) {
                    if (i > 0) re.append('|');
                    re.append(kws[i]);
                }
                re.append(")\\b");
                addMatches(out, text, Pattern.compile(re.toString()), C_KEYWORD);
            }
        }
        addMatches(out, text, Pattern.compile("\\b\\d+(?:\\.\\d+)?[fFlLdD]?\\b"), C_NUMBER);
        return out;
    }

    /** dev217: log/txt 专用——错误行标红、时间戳标蓝 */
    private static List<Span> analyzeLog(String text) {
        List<Span> out = new ArrayList<>();
        int lineStart = 0;
        while (lineStart <= text.length()) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = text.length();
            String line = text.substring(lineStart, lineEnd).toLowerCase();
            if (line.contains("error") || line.contains("fail") || line.contains("exception")
                || line.contains("异常") || line.contains("失败") || line.contains("fatal")
                || line.contains("crash") || line.contains("崩溃")) {
                out.add(new Span(lineStart, lineEnd, C_ERROR));
            } else {
                Matcher tm = Pattern.compile("[0-9]{1,4}[-/][0-9]{1,2}[-/][0-9]{1,4}[ T][0-9]{1,2}:[0-9]{2}:[0-9]{2}(?:[.][0-9]{1,3})?|[0-9]{1,2}:[0-9]{2}:[0-9]{2}(?:[.][0-9]{1,3})?")
                        .matcher(text);
                tm.region(lineStart, lineEnd);
                while (tm.find()) out.add(new Span(tm.start(), tm.end(), C_TIME));
            }
            if (lineEnd >= text.length()) break;
            lineStart = lineEnd + 1;
        }
        return out;
    }

    private static void addMatches(List<Span> out, String text, Pattern p, int color) {
        Matcher m = p.matcher(text);
        while (m.find()) {
            if (m.end() > m.start()) out.add(new Span(m.start(), m.end(), color));
        }
    }

    /** 收集文档词表（代码补全用） */
    public static Set<String> wordSet(String text) {
        Set<String> words = new HashSet<>();
        if (text == null) return words;
        Matcher m = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{2,}").matcher(text);
        while (m.find()) words.add(m.group());
        return words;
    }

    // ---- span 套用/清理 ----
    static void apply(Spannable e, List<Span> spans) {
        clear(e);
        for (Span s : spans) {
            if (s.start < 0 || s.end > e.length() || s.start >= s.end) continue;
            e.setSpan(new ForegroundColorSpan(s.color), s.start, s.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    static void clear(Spannable e) {
        ForegroundColorSpan[] old = e.getSpans(0, e.length(), ForegroundColorSpan.class);
        for (ForegroundColorSpan s : old) {
            int c = s.getForegroundColor();
            if (c == C_KEYWORD || c == C_STRING || c == C_COMMENT || c == C_NUMBER
                || c == C_ERROR || c == C_TIME) e.removeSpan(s);
        }
    }
}
