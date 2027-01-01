package com.pigpress.core;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import com.pigpress.core.monitor.CpuMonitorService;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.widget.SwitchCompat;

/**
 * 设置页 — MT风格列表：分区小标题 + 行（图标位 / 主标题 / 当前值 / 箭头或开关）
 * 存储用 SharedPreferences（"settings"）。
 */
public class SettingsActivity extends AppCompatActivity {
    private final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();

    public static final String PREFS = "settings";
    // 主题: 0 跟随系统 / 1 浅色 / 2 深色
    public static final String KEY_THEME = "theme_mode";

    private SharedPreferences sp;
    private LayoutInflater inf;
    private final java.util.HashMap<String, TextView> subs = new java.util.HashMap<>();
    private boolean failed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            applyTheme();
            sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            inf = LayoutInflater.from(this);
            setContentView(R.layout.activity_settings);
            // v1.46.2: 顶栏 ← 从未接线（猪老板实测点不动），补上
            findViewById(R.id.btn_back).setOnClickListener(v -> finish());
            rebuild();
        } catch (Throwable t) {
            failed = true;
            // 崩溃现场直接画在屏幕上，截图即可排查
            android.widget.TextView tv = new android.widget.TextView(this);
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            tv.setText("设置页崩溃现场：\n\n" + sw);
            tv.setTextSize(11f);
            tv.setPadding(24, 24, 24, 24);
            setContentView(tv);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 单选改完回来刷新"当前值"
        if (sp != null && !failed) rebuild();
    }

    private void rebuild() {
        LinearLayout root = findViewById(R.id.settings_root);
        if (root == null) throw new IllegalStateException("settings_root 不在布局里");
        root.removeAllViews();

        TextView tvVer = findViewById(R.id.settings_version);
        if (tvVer == null) throw new IllegalStateException("settings_version 不在布局里");
        tvVer.setText("v" + BuildConfig.VERSION_NAME);

        // ===== 使用指南 =====
        LinearLayout secGuide = section(root, "使用指南");
        rowArrow(secGuide, "南", "PigPress 使用指南",
                "三档压缩选法 · 格式怎么挑 · 基准数据",
                v -> startActivity(new android.content.Intent(this, GuideActivity.class)));
        rowArrow(secGuide, "教", "重看新手教学", "首次打开时的那页引导", v -> {
            sp.edit().putBoolean(OnboardingActivity.SP_KEY, false).apply();
            startActivity(new android.content.Intent(this, OnboardingActivity.class)
                    .putExtra("replay", true));
        });
        rowArrow(secGuide, "新", "更新日志", "v" + BuildConfig.VERSION_NAME, v -> showChangelog());

        // ===== 通用 =====
        LinearLayout secCommon = section(root, "通用");
        String[] themes = {"跟随系统", "浅色", "深色"};
        rowArrow(secCommon, "主", "主题", themes[sp.getInt(KEY_THEME, 0)], v ->
                pick("主题", themes, sp.getInt(KEY_THEME, 0), (which, label) -> {
                    sp.edit().putInt(KEY_THEME, which).apply();
                    AppCompatDelegate.setDefaultNightMode(nightMode(which));
                }));
        String[] sorts = {"名称升序", "名称降序", "大小降序", "时间降序"};
        rowArrow(secCommon, "排", "排序方式", "目录优先 · " + sorts[sp.getInt("sort_mode", 0)], v ->
                pick("排序方式", sorts, sp.getInt("sort_mode", 0), (which, label) -> {
                    sp.edit().putInt("sort_mode", which).apply();
                    setSub("排序方式", "目录优先 · " + label);
                }));
        rowSwitch(secCommon, "√", "显示隐藏文件", null, "show_hidden", false, null);
        rowArrow(secCommon, "清", "清空缓存", "正在统计…", v -> confirmClearCache());

        // ===== 压缩 =====
        LinearLayout secComp = section(root, "压缩");
        String[] levels = {"1（最快）", "3", "5", "7", "9（最高）"};
        rowArrow(secComp, "级", "默认压缩级别",
                levels[sp.getInt("default_level", 4)], v ->
                pick("默认压缩级别", levels, sp.getInt("default_level", 4), (which, label) -> {
                    sp.edit().putInt("default_level", which).apply();
                    setSub("默认压缩级别", label);
                }));
        String[] threads = {"全部核心", "8 线程", "4 线程", "2 线程"};
        rowArrow(secComp, "核", "压缩线程数",
                threads[sp.getInt("threads", 0)], v ->
                pick("压缩线程数", threads, sp.getInt("threads", 0), (which, label) -> {
                    sp.edit().putInt("threads", which).apply();
                    setSub("压缩线程数", label);
                }));
        rowSwitch(secComp, "!", "内存护栏",
                "高级别 / 大字典前弹内存预估确认", "mem_guard", true, null);
        // v1.47.35: 批量并行路数——默认"自动扫描"（按核数/内存/文件数/格式重量自动定），手动档保留覆盖
        String[] lanes = {"自动扫描（推荐）", "关闭（串行）", "2 路", "3 路", "4 路", "5 路", "6 路"};
        String[] laneVals = {"auto", "1", "2", "3", "4", "5", "6"};
        int laneIdxTmp = 0;
        try { String lv = sp.getString("batch_lanes", "auto");
              if (!"auto".equals(lv)) { int n = Integer.parseInt(lv);
                  for (int i = 1; i < laneVals.length; i++) if (laneVals[i].equals(String.valueOf(n))) laneIdxTmp = i; }
        } catch (Throwable ignored) {}
        final int laneIdx = laneIdxTmp;
        rowArrow(secComp, "⚡", "批量并行路数",
                lanes[laneIdx], v -> pick("批量并行路数（自动扫描=按内存/核数/格式自动定；手动档 6路+高级别=内存×6，量力）", lanes, laneIdx, (which, label) -> {
                    sp.edit().putString("batch_lanes", laneVals[which]).apply();
                    setSub("批量并行路数", label);
                }));
        rowArrow(secComp, ".Z", "Z (Unix) 码宽",
                sp.getString("z_bits", "跟随级别"), v -> {
            String[] bits = {"跟随级别", "b9", "b12", "b14", "b16"};
            String cur = sp.getString("z_bits", "跟随级别");
            int idx = 0; for (int i = 0; i < bits.length; i++) if (bits[i].equals(cur)) idx = i;
            pick("Z (Unix) 码宽", bits, idx, (which, label) -> {
                    sp.edit().putString("z_bits", label).apply();
                    setSub("Z (Unix) 码宽", label);
            });
        });
        rowArrow(secComp, ".L", "LRZIP 后端",
                sp.getString("lrzip_backend", "LZMA（默认）"), v -> {
            String[] backends = {"LZMA（默认）", "LZO（最快）", "GZIP", "BZIP2", "ZPAQ（怪物档）", "无压缩（仅去重）"};
            String cur = sp.getString("lrzip_backend", "LZMA（默认）");
            int idx = 0; for (int i = 0; i < backends.length; i++) if (backends[i].equals(cur)) idx = i;
            pick("LRZIP 后端", backends, idx, (which, label) -> {
                    sp.edit().putString("lrzip_backend", label).apply();
                    setSub("LRZIP 后端", label);
            });
        });
        rowSwitch(secComp, "定", "压缩后删除源文件",
                "默认关闭，打包时可勾选", "del_src_default", false, null);
        rowSwitch(secComp, "验", "压缩后完整性校验",
                "7-Zip 引擎自动测试新包 · 未通过则保留源文件", "verify_after_compress", true, null);

        // ===== v1.47.4: 压缩算法启用（自家算法按需储存，未启用保持 xz 态；解压不受影响）=====
        LinearLayout secAlgo = section(root, "压缩算法启用");
        TextView algoTip = new TextView(this);
        algoTip.setText("未启用的算法二进制保持 xz 储存态，不占安装空间；解压不受开关影响（文件来了照样解）。");
        algoTip.setTextSize(12);
        algoTip.setTextColor(getColor(R.color.text_tertiary));
        int _d = (int) (getResources().getDisplayMetrics().density);
        algoTip.setPadding(4 * _d, 0, 4 * _d, 6 * _d);
        secAlgo.addView(algoTip);
        for (String[] g : com.pigpress.core.engine.AlgoGate.GATED) {
            rowSwitch(secAlgo, "⚙", g[1],
                    "关 = 压缩列表隐藏 · 二进制休眠", "algo_on_" + g[0],
                    Boolean.parseBoolean(g[2]), null);
        }

        // ===== 算法显示（v1.45.1：pigpack 可隐藏，给格式列表瘦身）=====
        // 只控制"压缩列表是否显示"；解压路由不受影响——.paq8 等文件来了照样能开
        java.util.List<com.pigpress.core.algo.PigpackManager.PackInfo> packs =
                com.pigpress.core.algo.PigpackManager.listInstalled(this);
        if (!packs.isEmpty()) {
            LinearLayout secPack = section(root, "算法显示 (插件)");
            for (com.pigpress.core.algo.PigpackManager.PackInfo p : packs) {
                String key = "pack_show_" + p.id;
                rowSwitch(secPack, "📦", p.name,
                        (p.builtin ? "内置 · " : "") + "关 = 从压缩列表隐藏（解压不受影响）",
                        key, true, null);
            }
        }

        // ===== 解压 =====
        LinearLayout secExt = section(root, "解压");
        String defDir = sp.getString("default_extract_dir", "");
        rowArrow(secExt, "目", "默认解压目录",
                defDir.isEmpty() ? "包旁新建同名目录（默认）" : defDir, v -> {
            final android.widget.EditText et = new android.widget.EditText(this);
            et.setSingleLine(true);
            et.setHint("/sdcard/Music 之类，留空恢复默认");
            et.setText(defDir);
            new AlertDialog.Builder(this)
                .setTitle("默认解压目录")
                .setMessage("设置后所有解压输出固定到这里（每个包在其下建同名子目录）。\n留空 = 默认行为，在压缩包旁边。")
                .setView(et)
                .setPositiveButton("保存", (d, w) -> {
                    String p = et.getText().toString().trim();
                    if (!p.isEmpty() && !new java.io.File(p).isDirectory()) {
                        new java.io.File(p).mkdirs();
                    }
                    sp.edit().putString("default_extract_dir", p).apply();
                    rebuild();
                })
                .setNegativeButton("取消", null)
                .show();
        });
        String[] encs = {"自动检测（UTF-8 / GBK）", "强制 UTF-8", "强制 GBK"};
        rowArrow(secExt, "编", "文件名编码",
                encs[sp.getInt("name_encoding", 0)], v ->
                pick("文件名编码", encs, sp.getInt("name_encoding", 0), (which, label) -> {
                    sp.edit().putInt("name_encoding", which).apply();
                    setSub("文件名编码", label);
                }));
        String[] cover = {"每次询问", "直接覆盖", "自动重命名", "跳过"};
        rowArrow(secExt, "覆", "同名文件",
                cover[sp.getInt("overwrite_mode", 0)], v ->
                pick("同名文件", cover, sp.getInt("overwrite_mode", 0), (which, label) -> {
                    sp.edit().putInt("overwrite_mode", which).apply();
                    setSub("同名文件", label);
                }));

        // ===== 基准测试（v1.37.0 全家桶）=====
        // ===== v1.47.46: CPU 悬浮监测 =====
        LinearLayout secMon = section(root, "实时监测");
        rowArrow(secMon, "监", "CPU 悬浮监测",
                CpuMonitorService.running ? "运行中（点此关闭）" : "悬浮窗显示 CPU/温度/频率",
                v -> toggleCpuMonitor());
        // dev241: 监控选项（CPUfloat 同款——更新间隔 + 监控核数）
        rowArrow(secMon, "选", "CPU 监控选项", "更新间隔 / 核数", v -> showCpuMonitorOptions());

        LinearLayout secBench = section(root, "基准测试");
        rowArrow(secBench, "测", "压缩基准测试",
                "13 引擎 × 4 样本 · 结果可导出 CSV", v -> runBench());

        // ===== 日志与关于 =====
        LinearLayout secAbout = section(root, "日志与关于");
        rowArrow(secAbout, "志", "导出运行日志", "一键打包到 Download，可直接分享", v -> exportLogs());
        rowArrow(secAbout, "谢", "开源致谢",
                "本 App 的 27 个引擎来自这些开源项目", v -> showAcknowledgments());
        // v1.38.0 打赏入口从顶栏挪进设置
        rowArrow(secAbout, "赏", "打赏支持",
                "微信扫码 · 请猪老板喝杯咖啡", v -> showDonateDialog());
        rowArrow(secAbout, "备", "备份设置", "导出全部设置为 JSON", v -> exportSettings());
        rowArrow(secAbout, "恢", "恢复设置", "从备份文件导入", v -> importSettings());
        rowArrow(secAbout, "i", "关于 PigPress",
                "已装算法 27 个 · 更新检查", v -> new AlertDialog.Builder(this)
                .setTitle("关于")
                .setMessage("PigPress " + BuildConfig.VERSION_NAME
                        + " (build " + BuildConfig.VERSION_CODE + ")\n"
                        + "硬核压缩 · 目标是干掉 ZArchiver Pro 🐷")
                .setPositiveButton("关闭", null).show());
    }

    /** 备份/恢复设置 — JSON 全量导出到 App 外部目录，重装后可直接恢复 */
    private java.io.File settingsFile() {
        java.io.File dir = getExternalFilesDir(null);
        return new java.io.File(dir, "pigpress_settings.json");
    }

    private void exportSettings() {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("_app", "PigPress");
            o.put("_version", BuildConfig.VERSION_NAME);
            java.util.Map<String, ?> all = sp.getAll();
            for (java.util.Map.Entry<String, ?> e : all.entrySet()) {
                Object v = e.getValue();
                if (v instanceof Integer) o.put(e.getKey(), (Integer) v);
                else if (v instanceof Boolean) o.put(e.getKey(), (Boolean) v);
                else if (v instanceof String) o.put(e.getKey(), (String) v);
                else if (v instanceof Float) o.put(e.getKey(), (Float) v);
                else if (v instanceof Long) o.put(e.getKey(), (Long) v);
            }
            java.io.File f = settingsFile();
            java.io.FileWriter w = new java.io.FileWriter(f);
            w.write(o.toString(2));
            w.close();
            new AlertDialog.Builder(this)
                .setTitle("备份完成")
                .setMessage("已导出 " + all.size() + " 项设置到:\n" + f.getAbsolutePath()
                    + "\n\n重装 App 后用任意文件管理器把文件放回原位，再点\"恢复设置\"即可。")
                .setPositiveButton("知道了", null).show();
        } catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("备份失败").setMessage(e.toString())
                .setPositiveButton("关闭", null).show();
        }
    }

    private void importSettings() {
        java.io.File f = settingsFile();
        if (!f.exists()) {
            new AlertDialog.Builder(this)
                .setTitle("未找到备份")
                .setMessage("位置:\n" + f.getAbsolutePath())
                .setPositiveButton("关闭", null).show();
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("恢复设置")
            .setMessage("将覆盖当前全部设置，继续？")
            .setPositiveButton("恢复", (d, w) -> doImport(f))
            .setNegativeButton("取消", null).show();
    }

    private void doImport(java.io.File f) {
        try {
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
            org.json.JSONObject o = new org.json.JSONObject(s);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.startsWith("_")) continue;
                Object v = o.get(k);
                if (v instanceof Integer) sp.edit().putInt(k, (Integer) v).apply();
                else if (v instanceof Boolean) sp.edit().putBoolean(k, (Boolean) v).apply();
                else if (v instanceof String) sp.edit().putString(k, (String) v).apply();
                else if (v instanceof Long) sp.edit().putLong(k, (Long) v).apply();
                else if (v instanceof Double) sp.edit().putFloat(k, (float) (double) (Double) v).apply();
            }
            rebuild();
            applyTheme();
            new AlertDialog.Builder(this).setTitle("恢复完成")
                .setMessage("设置已从备份恢复")
                .setPositiveButton("知道了", null).show();
        } catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("恢复失败").setMessage(e.toString())
                .setPositiveButton("关闭", null).show();
        }
    }

    /** 开源致谢 — 所有引擎的来源与许可要点（2026-09-25 逐项核实） */
    private void showAcknowledgments() {
        String text = "PigPress 站在巨人的肩膀上。\n"
            + "以下所有源码均可从官方仓库获取。\n\n"
            + "━━ 宽松许可（商用无负担）━━\n\n"
            + "Apache-2.0\n"
            + " · Apache Commons Compress 1.27.1（zip/7z 引擎）\n"
            + " · kanzi（Java 源码内置）\n"
            + " · bsc（Apache-2.0）、zopfli、libavif、libjxl\n\n"
            + "BSD / MIT\n"
            + " · zstd / zstd-jni（BSD-3）\n"
            + " · brotli（MIT）· libdeflate（MIT）\n"
            + " · lz4（BSD-2）· bzip2 · LZFSE（BSD-3）\n"
            + " · WavPack 5.9.0（BSD-3, David Bryant）\n"
            + " · libarchive（BSD）— arc/zc 工具、7z 兜底\n"
            + " · FLAC、Opus（BSD-3, Xiph.Org）\n"
            + " · dav1d（BSD-2）· rav1e（BSD-2）\n"
            + " · libaom、SVT-AV1（BSD + AV1 专利池授权）\n"
            + " · LLVM libc++（Apache-2.0 w/ LLVM 例外）\n"
            + " · 7-Zip 25.01（BSD-3, Igor Pavlov）— 7zz：WIM 进出\n"
            + " · woff2 1.0.2（Google, MIT）— WOFF2 字体转换\n\n"
            + "公有领域\n"
            + " · xz for Java（org.tukaani.xz）\n"
            + " · ncompress（Unlicense）· zpaq / libzpaq\n"
            + " · lpaq1（GPL, Matt Mahoney）— PAQ 血统·cmix 祖先\n\n"
            + "━━ LGPL-2.1+（独立 .so 动态链接，合规）━━\n"
            + " · bzip3 — github.com/kspalaiologos/bzip3\n\n"
            + "━━ GPL（按条款公开源码，链接在此）━━\n"
            + " · cmix（GPL）— byronknoll.com/cmix\n"
            + " · lzip（GPL-3+）— nongnu.org/lzip\n"
            + " · lrzip（GPL-2.0）— github.com/ckolivas/lrzip\n"
            + " · lzop / LZO（GPL-2+ 附特殊例外）\n"
            + "     oberhumer.com/opensource/lzo\n"
            + " · erofs-utils 1.9.4（GPL-2.0+, EROFS 解包）\n"
            + "     github.com/erofs/erofs-utils\n\n"
            + "━━ 特殊条款 ━━\n"
            + " · unrar（unRAR 专用许可）：仅可用于解压\n"
            + "   RAR，禁止重建 RAR 压缩算法 ——\n"
            + "   所以 PigPress 不提供 RAR 压缩\n"
            + " · libaom / SVT-AV1 附带 AOMedia 专利授权\n\n"
            + "各项目完整许可文本见其源码仓库。\n"
            + "感谢所有作者的无私贡献 🐷";

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12.5f);
        tv.setLineSpacing(0, 1.15f);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        sv.addView(tv);

        new AlertDialog.Builder(this)
            .setTitle("开源致谢")
            .setView(sv)
            .setPositiveButton("关闭", null)
            .show();
    }

    private void applyTheme() {
        if (sp == null) sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        AppCompatDelegate.setDefaultNightMode(nightMode(sp.getInt(KEY_THEME, 0)));
    }

    static void applyTheme(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        AppCompatDelegate.setDefaultNightMode(nightMode(sp.getInt(KEY_THEME, 0)));
    }

    private static int nightMode(int which) {
        switch (which) {
            case 1: return AppCompatDelegate.MODE_NIGHT_NO;
            case 2: return AppCompatDelegate.MODE_NIGHT_YES;
            default: return AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        }
    }

    // ---------- 构件辅助 ----------

    /** dev241: CPU 监控选项弹窗（CPUfloat 同款）——更新间隔 250~5000ms 滑条 + 核数 1~N 滑条，实时生效 */
    private void showCpuMonitorOptions() {
        android.content.SharedPreferences sp = getSharedPreferences("cpumon", MODE_PRIVATE);
        int curIv = sp.getInt("interval_ms", 1000);
        int ncpu = Math.max(1, Runtime.getRuntime().availableProcessors());
        int curN = sp.getInt("cores", ncpu);   // 默认全核（与服务端 0=全部 对齐显示）

        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * d);
        box.setPadding(pad, Math.round(8 * d), pad, 0);

        android.widget.TextView lblIv = new android.widget.TextView(this);
        lblIv.setTextSize(14);
        lblIv.setText(String.format("更新间隔   %d ms", curIv));
        android.widget.SeekBar skIv = new android.widget.SeekBar(this);
        skIv.setMax(19);   // 250..5000 步进 250 → 20 档
        skIv.setProgress(Math.round((curIv - 250) / 250f));
        skIv.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int p, boolean u) {
                lblIv.setText(String.format("更新间隔   %d ms", 250 + p * 250));
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) { }
        });

        android.widget.TextView lblN = new android.widget.TextView(this);
        lblN.setTextSize(14);
        lblN.setText(String.format("CPU 监控   %d", curN));
        android.widget.SeekBar skN = new android.widget.SeekBar(this);
        skN.setMax(ncpu - 1);
        skN.setProgress(curN - 1);
        skN.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int p, boolean u) {
                lblN.setText(String.format("CPU 监控   %d", p + 1));
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) { }
        });

        box.addView(lblIv); box.addView(skIv);
        box.addView(lblN);  box.addView(skN);

        new AlertDialog.Builder(this)
                .setTitle("监控选项")
                .setView(box)
                .setPositiveButton("保存", (dg, w) -> {
                    int iv = 250 + skIv.getProgress() * 250;
                    int n = skN.getProgress() + 1;
                    sp.edit().putInt("interval_ms", iv).putInt("cores", n).apply();
                    // 运行中 → 踢一脚服务实时生效
                    if (CpuMonitorService.running)
                        startForegroundService(new Intent(this, CpuMonitorService.class));
                    Toast.makeText(this, "已保存：间隔 " + iv + "ms / " + n + " 核", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null).show();
    }

    /** v1.47.46: CPU 悬浮监测开关（首次要悬浮窗权限） */
    private void toggleCpuMonitor() {
        if (CpuMonitorService.running) {
            stopService(new Intent(this, CpuMonitorService.class));
            Toast.makeText(this, "已关闭 CPU 悬浮监测", Toast.LENGTH_SHORT).show();
            recreate();
            return;
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("需要悬浮窗权限")
                    .setMessage("悬浮监测窗需要「显示在其他应用上层」权限，去设置里给 PigPress 打开即可")
                    .setPositiveButton("去授权", (d, w) -> {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:" + getPackageName())));
                        } catch (Throwable e) {
                            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                        }
                    })
                    .setNegativeButton("取消", null).show();
            return;
        }
        startForegroundService(new Intent(this, CpuMonitorService.class));
        Toast.makeText(this, "CPU 悬浮监测已开启：点窗展开明细，长按关闭", Toast.LENGTH_LONG).show();
        recreate();
    }

    /** dev209: 一键导出日志——打 zip 到 Download/PigPress-logs/，弹分享面板直接发微信 */
    private void exportLogs() {
        try {
            java.io.File dir = com.pigpress.core.LogSession.getLogDir();
            java.io.File outDir = new java.io.File(android.os.Environment.getExternalStorageDirectory(), "Download/PigPress-logs");
            if (!outDir.exists()) outDir.mkdirs();
            String name = "pigpress-log-" + new java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US)
                    .format(new java.util.Date()) + ".zip";
            java.io.File zip = new java.io.File(outDir, name);
            java.util.zip.ZipOutputStream zo = new java.util.zip.ZipOutputStream(
                    new java.io.FileOutputStream(zip));
            byte[] buf = new byte[8192];
            if (dir != null && dir.isDirectory()) {
                java.io.File[] fs = dir.listFiles();
                if (fs != null) for (java.io.File f : fs) {
                    if (!f.isFile() || f.length() == 0) continue;
                    zo.putNextEntry(new java.util.zip.ZipEntry(f.getName()));
                    try (java.io.FileInputStream fi = new java.io.FileInputStream(f)) {
                        int n; while ((n = fi.read(buf)) > 0) zo.write(buf, 0, n);
                    }
                    zo.closeEntry();
                }
            }
            zo.close();
            if (zip.length() == 0) {
                Toast.makeText(this, "日志是空的（没抓到内容）", Toast.LENGTH_SHORT).show();
                return;
            }
            new AlertDialog.Builder(this)
                .setTitle("日志已导出")
                .setMessage(zip.getAbsolutePath() + "\n\n可以直接分享给飞猪排查问题")
                .setPositiveButton("分享", (d, w) -> {
                    try {
                        android.net.Uri uri;
                        if (android.os.Build.VERSION.SDK_INT >= 24) {
                            uri = androidx.core.content.FileProvider.getUriForFile(this,
                                    getPackageName() + ".fileprovider", zip);
                        } else {
                            uri = android.net.Uri.fromFile(zip);
                        }
                        android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
                        it.setType("application/zip");
                        it.putExtra(android.content.Intent.EXTRA_STREAM, uri);
                        it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(android.content.Intent.createChooser(it, "分享日志"));
                    } catch (Throwable t) {
                        Toast.makeText(this, "分享失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null).show();
        } catch (Throwable t) {
            Toast.makeText(this, "导出失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout section(LinearLayout root, String title) {
        TextView tv = (TextView) inf.inflate(R.layout.item_settings_section, root, false);
        tv.setText(title);
        root.addView(tv);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setBackgroundResource(R.drawable.bg_settings_group);
        root.addView(list);
        return list;
    }

    /** 带"当前值"副标题 + 箭头的行 */
    /** dev292n: 清空应用缓存（cacheDir + externalCacheDir，含 SILK 播放缓存） */
    private void confirmClearCache() {
        executor.execute(() -> {
            long total = 0;
            java.io.File[] dirs = {getCacheDir(), getExternalCacheDir()};
            for (java.io.File d : dirs) {
                if (d == null || !d.exists()) continue;
                java.io.File[] fs = d.listFiles();
                if (fs != null) for (java.io.File f : fs) total += f.length();
            }
            final String size = total >= 1048576
                    ? String.format("%.1f MB", total / 1048576f)
                    : String.format("%.0f KB", Math.max(0, total) / 1024f);
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("清空缓存")
                    .setMessage("当前缓存：" + size
                            + "\n\n缓存是临时数据（如微信语音直接播放的解码临时件），清掉不影响任何文件与设置。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空", (dg, w) -> executor.execute(() -> {
                        long freed = 0;
                        for (java.io.File d : dirs) {
                            if (d == null || !d.exists()) continue;
                            java.io.File[] fs = d.listFiles();
                            if (fs != null) for (java.io.File f : fs) { freed += f.length(); f.delete(); }
                        }
                        final String freedStr = freed >= 1048576
                                ? String.format("%.1f MB", freed / 1048576f)
                                : String.format("%.0f KB", freed / 1024f);
                        runOnUiThread(() -> Toast.makeText(this, "已释放 " + freedStr, Toast.LENGTH_SHORT).show());
                    })).show());
        });
    }

    private void rowArrow(LinearLayout group, String icon, String title,
                          String sub, View.OnClickListener onClick) {
        View v = inf.inflate(R.layout.item_settings_row, group, false);
        bindRow(v, icon, title, sub);
        v.findViewById(R.id.row_switch).setVisibility(View.GONE);
        v.setOnClickListener(onClick);
        group.addView(v);
    }

    /** 带开关的行；sub 可为 null 用固定说明 */
    private void rowSwitch(LinearLayout group, String icon, String title,
                           String sub, String key, boolean def, Runnable extra) {
        View v = inf.inflate(R.layout.item_settings_row, group, false);
        bindRow(v, icon, title, sub);
        SwitchCompat sw = v.findViewById(R.id.row_switch);
        v.findViewById(R.id.row_arrow).setVisibility(View.GONE);
        sw.setChecked(sp.getBoolean(key, def));
        sw.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean(key, checked).apply();
            if (extra != null) extra.run();
        });
        group.addView(v);
    }

    private void bindRow(View v, String icon, String title, String sub) {
        ((TextView) v.findViewById(R.id.row_icon)).setText(icon);
        ((TextView) v.findViewById(R.id.row_title)).setText(title);
        TextView tvSub = v.findViewById(R.id.row_sub);
        if (sub == null) { tvSub.setVisibility(View.GONE); }
        else { tvSub.setText(sub); tvSub.setTag(sub); subs.put(title, tvSub); }
    }

    /** 改完单选立即刷新"当前值" */
    private void setSub(String title, String text) {
        TextView tv = subs.get(title);
        if (tv != null) { tv.setText(text); tv.setVisibility(View.VISIBLE); }
    }

    /** 单选弹窗：选完回调 (索引, 文案)，调用方负责写存储并刷新副标题 */
    private void pick(String title, String[] options, int current,
                      IntObjConsumer sel) {
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(options, current, (d, which) -> {
                d.dismiss();
                sel.accept(which, options[which]);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** v1.38.0 打赏对话框（从主界面顶栏挪入设置页）— 显示微信收款码 */
    private void showDonateDialog() {
        android.widget.ImageView qrView = new android.widget.ImageView(this);
        qrView.setImageResource(R.drawable.ic_donate_qr);
        qrView.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        qrView.setAdjustViewBounds(true);
        int qrSize = (int)(getResources().getDisplayMetrics().widthPixels * 0.85);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setGravity(android.view.Gravity.CENTER);
        box.setPadding(20, 20, 20, 20);
        box.addView(qrView, new android.widget.LinearLayout.LayoutParams(qrSize, qrSize));
        new AlertDialog.Builder(this)
            .setTitle("打赏支持")
            .setView(box)
            .setMessage("微信扫码打赏\n你的支持是我持续更新的动力 💪")
            .setPositiveButton("关闭", null)
            .show();
    }

    private void showChangelog() {
        new AlertDialog.Builder(this)
            .setTitle("更新日志")
            .setMessage("v1.0.0  🎉 公开发布版：正式签名 · 版本归一\n"
                + "　      压缩算法按需储存（体积 -23%）· 测试/正式两包共存\n"
                + "v1.46.6  .lz 损坏弹窗一键修复（lziprecover 1.26）· JPEG XL 升级 v0.11.1\n"
                + "v1.46.0  首启新手教学（设置里可重看）· 指南图鉴大修\n"
                + "v1.45.0  PAQ8 极限压缩内置（paq8px v217）· cmix 护栏 · 算法显示开关\n"
                + "v1.44.0  安全删除（NIST Clear）· 分卷补票 · 文件工具箱（切分/合并/去重）\n"
                + "\n"
                + "—— 更早的时代 ——\n"
                + "v1.27–1.43  分屏底座 · 任务队列 · MT 式浏览/顶栏 · 镜像全家桶（WIM/ISO 等 13 种）· Opus/Ogg 修复线 · 16KB 对齐 · 基准测试\n"
                + "v1.13–1.26  算法军备竞赛：BSC/LRZIP/LZOP/WavPack/WOFF2/XZ 多线程/LPAQ1 等 20+ 格式入库 · 批量解压 · 设置页与指南奠基\n"
                + "v1.12–  格式嗅探器 · 算法中心 · 分卷压缩 · 长按菜单 · 实时刷新")
            .setPositiveButton("关闭", null).show();
    }

    /** (int, String) 消费者 */
    interface IntObjConsumer { void accept(int i, String s); }

    // ===== 压缩基准测试（v1.37.0）=====

    private android.app.ProgressDialog benchDialog; // 仅本功能使用的进度框

    private void runBench() {
        final java.util.List<com.pigpress.core.bench.BenchManager.Result> results =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        benchDialog = new android.app.ProgressDialog(this);
        benchDialog.setTitle("🧪 压缩基准测试");
        benchDialog.setMessage("准备中…");
        benchDialog.setProgressStyle(android.app.ProgressDialog.STYLE_SPINNER);
        benchDialog.setCancelable(true);
        benchDialog.setOnCancelListener(d ->
                com.pigpress.core.bench.BenchManager.cancel());
        benchDialog.show();

        new Thread(() -> {
            String err = com.pigpress.core.bench.BenchManager.runAll(this,
                    (msg) -> runOnUiThread(() -> {
                        if (benchDialog != null && benchDialog.isShowing())
                            benchDialog.setMessage(msg);
                    }),
                    results);
            runOnUiThread(() -> {
                if (benchDialog != null) { benchDialog.dismiss(); benchDialog = null; }
                if (err != null && results.isEmpty()) {
                    new AlertDialog.Builder(this).setTitle("基准测试失败")
                            .setMessage(err).setPositiveButton("好的", null).show();
                    return;
                }
                showBenchResults(results);
            });
        }, "bench").start();
    }

    private void showBenchResults(java.util.List<com.pigpress.core.bench.BenchManager.Result> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("⚠ 数值仅供同机横向对比（手机会降频），非实验室级\n\n");
        String cur = "";
        for (com.pigpress.core.bench.BenchManager.Result r : results) {
            if (!r.sample.equals(cur)) { cur = r.sample; sb.append("—— ").append(cur).append(" ——\n"); }
            if (r.ok) {
                sb.append(String.format("%s -%d   %,.0f→%,.0f B   %.2fs   %.2f MB/s%n",
                        r.algo, r.level, (double) r.sizeIn, (double) r.sizeOut,
                        r.seconds, r.mbps()));
            } else {
                sb.append(String.format("%s -%d   跳过/失败: %s%n", r.algo, r.level, r.note));
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("🧪 基准结果（" + results.size() + " 项）")
                .setMessage(sb.toString())
                .setPositiveButton("导出 CSV", (d, w) -> {
                    try {
                        java.io.File csv = com.pigpress.core.bench.BenchManager
                                .exportCsv(this, results);
                        android.net.Uri uri = androidx.core.content.FileProvider
                                .getUriForFile(this, getPackageName() + ".fileprovider", csv);
                        android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
                        it.setType("text/csv");
                        it.putExtra(android.content.Intent.EXTRA_STREAM, uri);
                        it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(android.content.Intent.createChooser(it, "分享基准 CSV"));
                    } catch (Throwable t) {
                        android.widget.Toast.makeText(this, "导出失败: " + t.getMessage(),
                                android.widget.Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("关闭", null).show();
    }
}
