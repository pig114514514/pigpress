package com.pigpress.core;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.widget.ListView;
import android.os.Bundle;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.CompressEngine;
import com.pigpress.core.engine.ConvertManager;
import com.pigpress.core.engine.SingleEntryExtractor;
import com.pigpress.core.engine.ProgressCallback;
import com.pigpress.core.format.FormatSniffer;
import com.pigpress.core.media.MediaCompressor;
import com.pigpress.core.media.NativeLib;
import com.pigpress.core.ui.FileAdapter;
import com.pigpress.core.ui.FileItem;
import com.pigpress.core.ui.ViewMode;

import java.io.File;
import java.util.ArrayDeque;
import java.util.Deque;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * PigPress 主界面 — 全屏文件管理器
 * 长按文件弹出操作菜单（压缩/解压/复制/移动/删除/重命名/属性）
 */
public class MainActivity extends AppCompatActivity {

    // ===== 单面板 =====
    private RecyclerView recyclerView;
    FileAdapter fileAdapter;
    private long lastLongPressHandled = 0;
    private File currentDir;
    ViewMode viewMode = ViewMode.LIST;

    // ===== 双面板 (MT管理器) =====
    private View dualPaneView;
    private RecyclerView recyclerLeft, recyclerRight;
    FileAdapter adapterLeft, adapterRight;
    private File dirLeft, dirRight;
    int activePanel = 0;
    private TextView tvPathLeft, tvPathRight;
    private android.widget.LinearLayout leftPanel, rightPanel;
    private Button btnSwap;

    // ===== UI =====
    private TextView tvCurrentPath, tvLog;
    private ScrollView scrollViewLog;
    private TextView errorBanner;            // v1.47.20: 错误浮横幅——日志在抽屉里，错误必须自己跳出来
    private final android.os.Handler errorBannerHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Button btnUp, btnHome, btnTopMore;
    private androidx.drawerlayout.widget.DrawerLayout drawerLayout;
    private View singlePaneView;
    private TextView tvEmpty;

    // 多选操作栏
    private View selectionBar;
    private Button btnCompress, btnExtract, btnDelete, btnMore, btnCancelSel, btnTransfer;

    private boolean inSelectionMode = false;

    // ===== 目录实时刷新（外部文件管理器改动后自动同步） =====
    /** 选择模式进行中不刷列表（会清掉用户的多选），挂起等退出选择后再刷 */
    private boolean pendingRefresh = false;
    /** 事件去抖：FileObserver 一次操作连发多个事件，300ms 合并成一次刷新 */
    private final Handler watchHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingRefreshRun;
    private FileObserver obsLeft, obsRight;

    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "pigpress-worker");
        t.setDaemon(true);
        return t;
    });   // dev222: 单线程改 4 线程池——vid4 实锤一个 junrar 挂死堵死全部后续任务
    private final StringBuilder logBuilder = new StringBuilder();

    // ===== 任务取消 =====
    private volatile boolean taskCancelled = false;
    private Button btnStopTask;

    private final ActivityResultLauncher<Intent> allFilesLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (hasStoragePermission()) {
                appendLog("✅ 已获得存储权限");
                loadStorageRoot();
            } else {
                appendLog("⚠ 未授权，只能浏览 App 目录");
                loadAppDir();
            }
        });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashHandler.install(this); // 崩溃堆栈写到 files/logs/crash-latest.txt
        SettingsActivity.applyTheme(this); // 应用设置里的主题偏好
        com.pigpress.core.engine.NativeTools.init(this);
        com.pigpress.core.algo.PigpackManager.init(this);
        setContentView(R.layout.activity_main);

        initViews();
        setupListeners();
        checkPermissionAndLoad();
        handleJumpIntent(getIntent()); // v1.47.32: PigChat 跳转压缩入口
        // dev292d: APK 信息页"浏览"回跳——直接进压缩包预览
        String peekApk = getIntent().getStringExtra("peek_apk");
        if (peekApk != null) {
            File pf = new File(peekApk);
            if (pf.exists()) browseArchive(new com.pigpress.core.ui.FileItem(pf));
        }

        // v1.46.0 首启自动开教学（看过就不再弹）
        if (!getSharedPreferences(SettingsActivity.PREFS, 0)
                .getBoolean(OnboardingActivity.SP_KEY, false)) {
            startActivity(new android.content.Intent(this, OnboardingActivity.class));
        }
    }

    private void initViews() {
        tvCurrentPath = findViewById(R.id.tvPath);
        tvLog = findViewById(R.id.tvLog);
        scrollViewLog = findViewById(R.id.scrollViewLog);
        btnUp = findViewById(R.id.btnUp);
        btnHome = findViewById(R.id.btnHome);
        btnTopMore = findViewById(R.id.btnTopMore);
        // dev271: 顶栏搜索按钮（原入口长按FAB被吐槽找不到）
        findViewById(R.id.btnSearch).setOnClickListener(v -> showSearchDialog());
        drawerLayout = findViewById(R.id.drawerLayout);
        buildErrorBanner();
        tvEmpty = findViewById(R.id.tvEmpty);

        // 日志区按钮
        Button btnClearLog = findViewById(R.id.btnClearLog);
        Button btnExportLog = findViewById(R.id.btnExportLog);
        btnClearLog.setOnClickListener(v -> {
            logBuilder.setLength(0);
            tvLog.setText("");
        });
        btnExportLog.setOnClickListener(v -> exportLog());
        findViewById(R.id.btnCopyLog).setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("log", logBuilder.toString()));
                Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
            }
        });

        // 停止任务按钮 — 默认隐藏，任务运行时出现
        btnStopTask = findViewById(R.id.btnStopTask);
        btnStopTask.setOnClickListener(v -> {
            if (!taskCancelled) {
                taskCancelled = true;
                appendLog("⏹ 收到取消请求，正在停止当前任务…");
                try { com.pigpress.core.media.NativeLib.cancelAll(); } catch (Throwable ignored) {}
            }
        });

        // 任务队列取消联动（顶栏入口已挪进 ⋮ 菜单）
        com.pigpress.core.model.TaskQueue.get().onCancelRunning = () -> {
            taskCancelled = true;
            appendLog("⏹ 队列面板: 取消运行中任务…");
            try { com.pigpress.core.media.NativeLib.cancelAll(); } catch (Throwable ignored) {}
        };

        // 多选操作栏
        selectionBar = findViewById(R.id.selectionBar);
        btnCompress = findViewById(R.id.btnCompress);
        btnExtract = findViewById(R.id.btnExtract);
        btnDelete = findViewById(R.id.btnDelete);
        btnMore = findViewById(R.id.btnMore);
        btnCancelSel = findViewById(R.id.btnCancelSel);
        btnTransfer = findViewById(R.id.btnTransfer);

        // 单面板 RecyclerView
        recyclerView = findViewById(R.id.recyclerView);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        fileAdapter = new FileAdapter(this, ViewMode.LIST);
        recyclerView.setAdapter(fileAdapter);
        attachLongPressFallback(recyclerView, fileAdapter);

        // 双面板
        dualPaneView = findViewById(R.id.dualPaneInclude);
        recyclerLeft = dualPaneView.findViewById(R.id.recyclerLeft);
        recyclerLeft.setLayoutManager(new LinearLayoutManager(this));
        adapterLeft = new FileAdapter(this, ViewMode.LIST);
        recyclerLeft.setAdapter(adapterLeft);
        attachLongPressFallback(recyclerLeft, adapterLeft);

        recyclerRight = dualPaneView.findViewById(R.id.recyclerRight);
        recyclerRight.setLayoutManager(new LinearLayoutManager(this));
        adapterRight = new FileAdapter(this, ViewMode.LIST);
        recyclerRight.setAdapter(adapterRight);
        attachLongPressFallback(recyclerRight, adapterRight);

        // 真分屏底座：面板路径栏 + 互换
        leftPanel = findViewById(R.id.leftPanel);
        rightPanel = findViewById(R.id.rightPanel);
        tvPathLeft = findViewById(R.id.tvPathLeft);
        tvPathRight = findViewById(R.id.tvPathRight);
        tvPathLeft.setOnClickListener(v -> { activePanel = 0; updatePanelChrome(); updatePathBar(); showPathJumpDialog(); });
        tvPathRight.setOnClickListener(v -> { activePanel = 1; updatePanelChrome(); updatePathBar(); showPathJumpDialog(); });
        btnSwap = findViewById(R.id.btnSwap);
        btnSwap.setOnClickListener(v -> swapDualPanes());

        tvCurrentPath.setOnClickListener(v -> showPathJumpDialog());
    }

    // ===== dev248: 新建四件套（文件夹/文件/数据库/动态库） =====

    /** FAB "+" → 四项创建菜单，落在当前活动面板目录 */
    private void showCreateMenu() {
        File dir = activeTargetDir();
        if (dir == null || !dir.canWrite()) {
            Toast.makeText(this, "当前目录不可写", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = {"📁 文件夹", "📄 文件（任意后缀）", "🗄 SQLite 数据库 (.db)", "⚙ 动态库占位 (.dll)"};
        new AlertDialog.Builder(this)
                .setTitle("新建 — " + dir.getName())
                .setItems(items, (d, which) -> {
                    String tpl, hint;
                    switch (which) {
                        case 0: tpl = "新文件夹"; hint = "文件夹名"; break;
                        case 1: tpl = "新建文件.txt"; hint = "文件名（含后缀）"; break;
                        case 2: tpl = "新建数据库.db"; hint = "数据库名（自动补 .db）"; break;
                        default: tpl = "新建库.dll"; hint = "库名（自动补 .dll）"; break;
                    }
                    showCreateNameDialog(which, hint, tpl);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showCreateNameDialog(int type, String hint, String tpl) {
        android.widget.EditText et = new android.widget.EditText(this);
        et.setText(tpl);
        et.setSelection(tpl.lastIndexOf('.') > 0 ? tpl.lastIndexOf('.') : tpl.length());
        et.setHint(hint);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(p, p / 2, p, 0);
        box.addView(et);
        new AlertDialog.Builder(this)
                .setTitle(hint)
                .setView(box)
                .setPositiveButton("创建", (d, w) -> createEntry(type, et.getText().toString().trim()))
                .setNegativeButton("取消", null)
                .show();
    }

    // ===== dev254: 文件搜索（长按 FAB → 当前目录树递归，名字模糊匹配） =====
    // dev272: MT 同款搜索对话框——匹配模式(包含/通配符/正则)+历史+子目录开关+高级搜索(大小/时间/内容/大小写)

    private static final String[] SEARCH_MODES = {"包含文本（模糊）", "通配符（* 和 ?）", "正则表达式"};
    private static final String[] SIZE_FILTERS = {"任意大小", "小于 1MB", "1MB ~ 100MB", "大于 100MB"};
    private static final String[] TIME_FILTERS = {"任意时间", "今天", "本周", "本月", "本年"};

    private void showSearchDialog() {
        File dir = activeTargetDir();
        if (dir == null) { Toast.makeText(this, "目录未就绪", Toast.LENGTH_SHORT).show(); return; }
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(p, p / 2, p, 0);

        // 匹配模式下拉
        final android.widget.Spinner spMode = new android.widget.Spinner(this);
        android.widget.ArrayAdapter<String> modeAd = new android.widget.ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item, SEARCH_MODES);
        spMode.setAdapter(modeAd);
        box.addView(spMode);

        // 输入框
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setHint("关键词");
        box.addView(et);

        // 历史记录行（时钟按钮 + 最近词）
        android.widget.LinearLayout histRow = new android.widget.LinearLayout(this);
        histRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        android.widget.Button btnHist = new android.widget.Button(this);
        btnHist.setText("🕘 历史");
        btnHist.setTextSize(12);
        btnHist.setOnClickListener(v -> showSearchHistory(et));
        histRow.addView(btnHist);
        box.addView(histRow);

        // 搜索子目录
        final android.widget.CheckBox cbSub = new android.widget.CheckBox(this);
        cbSub.setText("搜索子目录");
        cbSub.setChecked(true);
        box.addView(cbSub);

        // 高级搜索开关
        final android.widget.CheckBox cbAdv = new android.widget.CheckBox(this);
        cbAdv.setText("高级搜索");
        box.addView(cbAdv);

        // —— 高级区（默认隐藏）——
        final android.widget.LinearLayout advBox = new android.widget.LinearLayout(this);
        advBox.setOrientation(android.widget.LinearLayout.VERTICAL);
        advBox.setVisibility(View.GONE);

        final android.widget.Spinner spSize = new android.widget.Spinner(this);
        spSize.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, SIZE_FILTERS));
        advBox.addView(spSize);

        final android.widget.Spinner spTime = new android.widget.Spinner(this);
        spTime.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, TIME_FILTERS));
        android.view.ViewGroup.LayoutParams lpT = spTime.getLayoutParams();
        advBox.addView(spTime);

        final android.widget.EditText etContent = new android.widget.EditText(this);
        etContent.setHint("文件中包含内容（留空=不搜内容）");
        etContent.setTextSize(14);
        advBox.addView(etContent);

        final android.widget.CheckBox cbCase = new android.widget.CheckBox(this);
        cbCase.setText("区分大小写");
        advBox.addView(cbCase);
        box.addView(advBox);

        cbAdv.setOnCheckedChangeListener((b, ck) -> advBox.setVisibility(ck ? View.VISIBLE : View.GONE));

        new AlertDialog.Builder(this)
                .setTitle("🔍 搜索 — " + dir.getName())
                .setView(box)
                .setPositiveButton("搜", (d, w) -> {
                    String kw = et.getText().toString().trim();
                    if (!kw.isEmpty()) {
                        saveSearchHistory(kw);
                        showSearchResults(kw, dir, spMode.getSelectedItemPosition(), cbSub.isChecked(),
                                spSize.getSelectedItemPosition(), spTime.getSelectedItemPosition(),
                                etContent.getText().toString().trim(), cbCase.isChecked());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** dev272: 搜索历史（SharedPreferences 最近 10 条） */
    private static final String SEARCH_HIST_PREF = "search_hist";

    private void saveSearchHistory(String kw) {
        try {
            android.content.SharedPreferences sp = getSharedPreferences(SEARCH_HIST_PREF, MODE_PRIVATE);
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
            set.add(kw);
            set.addAll(sp.getStringSet("h", new java.util.LinkedHashSet<>()));
            java.util.Iterator<String> it = set.iterator();
            while (set.size() > 10 && it.hasNext()) { it.next(); it.remove(); }
            sp.edit().putStringSet("h", set).apply();
        } catch (Throwable ignored) {}
    }

    private void showSearchHistory(android.widget.EditText et) {
        java.util.Set<String> set = getSharedPreferences(SEARCH_HIST_PREF, MODE_PRIVATE)
                .getStringSet("h", new java.util.LinkedHashSet<>());
        if (set.isEmpty()) { Toast.makeText(this, "暂无搜索历史", Toast.LENGTH_SHORT).show(); return; }
        String[] arr = set.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("🕘 最近搜索")
                .setItems(arr, (d, which) -> {
                    et.setText(arr[which]);
                    et.setSelection(arr[which].length());
                })
                .setNegativeButton("清空历史", (d, w) ->
                        getSharedPreferences(SEARCH_HIST_PREF, MODE_PRIVATE).edit().clear().apply())
                .show();
    }

    /** dev272: 文件内容搜索——流式扫（UTF-8 容错解码），上限 10MB，二进制也能搜 bytes */
    private boolean fileContains(File f, String needle, boolean caseSensitive) {
        if (f.length() > 10L * 1024 * 1024) return false;
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            java.io.ByteArrayOutputStream carry = new java.io.ByteArrayOutputStream();
            byte[] nb = needle.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int n;
            while ((n = in.read(buf)) > 0) {
                carry.write(buf, 0, n);
                byte[] data = carry.toByteArray();
                // 简单字节搜索（大小写敏感直接 indexOf；不敏感转小写再搜——按 ASCII 快速路径）
                if (indexOfBytes(data, nb, caseSensitive) >= 0) return true;
                // 保留尾部 overlap（needle 长度-1）防跨块漏匹配
                int keep = Math.min(data.length, nb.length - 1);
                carry.reset();
                if (keep > 0) carry.write(data, data.length - keep, keep);
            }
            return false;
        } catch (Throwable t) { return false; }
    }

    private static int indexOfBytes(byte[] hay, byte[] needle, boolean caseSensitive) {
        if (needle.length == 0 || hay.length < needle.length) return -1;
        if (caseSensitive) return indexOf(hay, needle);
        byte[] lh = toLowerAscii(hay);
        byte[] ln = toLowerAscii(needle);
        return indexOf(lh, ln);
    }

    /** dev274: 应用名匹配——包名 → App Label（微信→com.tencent.mm），label 任一命中 */
    private boolean appLabelMatches(String pkg, java.util.function.Predicate<String> matcher) {
        String label = appLabelFor(pkg);
        return label != null && matcher.test(label);
    }

    private String appLabelFor(String pkg) {
        try {
            android.content.pm.ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            CharSequence cs = getPackageManager().getApplicationLabel(ai);
            return cs == null ? null : cs.toString();
        } catch (Throwable t) { return null; }
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static byte[] toLowerAscii(byte[] b) {
        byte[] r = new byte[b.length];
        for (int i = 0; i < b.length; i++) {
            byte c = b[i];
            r[i] = (byte) ((c >= 'A' && c <= 'Z') ? c + 32 : c);
        }
        return r;
    }

    /** dev272: MT 同款搜索——模式(mode 0包含/1通配/2正则)+子目录开关+大小/时间/内容/大小写过滤 */
    private void showSearchResults(String kw, File root, int mode, boolean recursive, int sizeIdx, int timeIdx,
                                  String contentKw, boolean caseSensitive) {
        final int MAX = 300, MAX_DEPTH = 15;
        java.util.List<File> hits = java.util.Collections.synchronizedList(new ArrayList<>());
        final boolean[] done = {false};
        // 匹配器预编译
        final java.util.function.Predicate<String> nameMatcher;
        if (mode == 2) {
            java.util.regex.Pattern p;
            try {
                p = java.util.regex.Pattern.compile(kw, caseSensitive ? 0 : java.util.regex.Pattern.CASE_INSENSITIVE);
            } catch (Throwable t) {
                Toast.makeText(this, "正则语法错误: " + t.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            nameMatcher = s -> p.matcher(s).find();
        } else if (mode == 1) {
            // 通配符 * ? → 正则（其余字符 quote）
            StringBuilder sb = new StringBuilder();
            for (char c : kw.toCharArray()) {
                if (c == '*') sb.append(".*");
                else if (c == '?') sb.append('.');
                else sb.append(java.util.regex.Pattern.quote(String.valueOf(c)));
            }
            final java.util.regex.Pattern p = java.util.regex.Pattern.compile(sb.toString(),
                    caseSensitive ? 0 : java.util.regex.Pattern.CASE_INSENSITIVE);
            nameMatcher = s -> p.matcher(s).matches();
        } else {
            nameMatcher = caseSensitive ? s -> s.contains(kw) : s -> s.toLowerCase().contains(kw.toLowerCase());
        }
        // 大小/时间过滤边界
        final long sizeMin, sizeMax;
        if (sizeIdx == 1) { sizeMin = 0; sizeMax = 1024 * 1024L; }
        else if (sizeIdx == 2) { sizeMin = 1024 * 1024L; sizeMax = 100L * 1024 * 1024; }
        else if (sizeIdx == 3) { sizeMin = 100L * 1024 * 1024; sizeMax = Long.MAX_VALUE; }
        else { sizeMin = 0; sizeMax = Long.MAX_VALUE; }
        final long timeAfter;
        java.util.Calendar cal = java.util.Calendar.getInstance();
        if (timeIdx == 1) { cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0);
            cal.set(java.util.Calendar.SECOND, 0); timeAfter = cal.getTimeInMillis(); }
        else if (timeIdx == 2) { cal.add(java.util.Calendar.DAY_OF_YEAR, -7); timeAfter = cal.getTimeInMillis(); }
        else if (timeIdx == 3) { cal.add(java.util.Calendar.MONTH, -1); timeAfter = cal.getTimeInMillis(); }
        else if (timeIdx == 4) { cal.add(java.util.Calendar.YEAR, -1); timeAfter = cal.getTimeInMillis(); }
        else timeAfter = 0;
        final String lk = caseSensitive ? contentKw : contentKw.toLowerCase();
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("🔍 \"" + kw + "\" — 扫描中…")
                .setPositiveButton("关闭", null)
                .create();
        android.widget.ScrollView sc = new android.widget.ScrollView(this);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int p = (int) (12 * getResources().getDisplayMetrics().density);
        box.setPadding(p, p, p, p);
        sc.addView(box);
        dlg.setView(sc);
        dlg.show();
        final AlertDialog dlgRef = dlg;
        new Thread(() -> {
            Deque<File> stack = new ArrayDeque<>();
            stack.push(root);
            int depth0 = root.getAbsolutePath().split("/").length;
            while (!stack.isEmpty() && hits.size() < MAX) {
                File cur = stack.pop();
                int depth = cur.getAbsolutePath().split("/").length - depth0;
                if (depth > MAX_DEPTH) continue;
                File[] kids = cur.listFiles();
                // dev270: Android/data 根枚举被 FUSE 拦 → 包名合成子目录（dev269 同款路线接进搜索）
                // dev274: 合成目录支持应用名搜索——包名或 App Label（微信→com.tencent.mm）任一命中
                if ((kids == null || kids.length == 0)
                        && com.pigpress.core.fs.SafBridge.isAndroidDataRoot(cur) && canListApps()) {
                    List<File> synth = listAndroidDataDirs(cur);
                    if (!synth.isEmpty()) {
                        for (File k : synth) {
                            if (nameMatcher.test(k.getName()) || appLabelMatches(k.getName(), nameMatcher)) {
                                hits.add(k);
                            }
                            if (recursive) stack.push(k);
                        }
                        continue; // 合成层处理完毕，跳过普通 kids 循环
                    }
                }
                if (kids == null) continue;
                for (File k : kids) {
                    // dev272: 大小/时间过滤（目录豁免大小过滤）
                    if (k.isFile()) {
                        long len = k.length();
                        if (len < sizeMin || len > sizeMax) continue;
                        if (timeAfter > 0 && k.lastModified() < timeAfter) continue;
                    }
                    if (nameMatcher.test(k.getName())) {
                        // 内容搜索（仅文本、上限 10MB；二进制文件也能搜 bytes）
                        if (!contentKw.isEmpty()) {
                            if (k.isFile() && !fileContains(k, lk, caseSensitive)) continue;
                        }
                        hits.add(k);
                    }
                    // dev272: 搜索子目录开关
                    if (k.isDirectory() && recursive) stack.push(k);
                }
            }
            done[0] = true;
            runOnUiThread(() -> {
                dlgRef.setTitle("🔍 \"" + kw + "\" — " + hits.size() + " 项" + (hits.size() >= MAX ? "（截断）" : ""));
                if (hits.isEmpty()) {
                    android.widget.TextView tv = new android.widget.TextView(this);
                    tv.setText("没有匹配项");
                    box.addView(tv);
                    return;
                }
                for (File f : hits) {
                    String rel;
                    try {
                        rel = f.getParentFile().getCanonicalPath().substring(root.getCanonicalPath().length());
                    } catch (Throwable t) { rel = "?"; }
                    // dev274: Android/data 直接子目录附注应用名（com.tencent.mm（微信））
                    String shownName = f.getName();
                    try {
                        if (com.pigpress.core.fs.SafBridge.isAndroidDataRoot(f.getParentFile())) {
                            String lb = appLabelFor(f.getName());
                            if (lb != null && !lb.equals(f.getName())) shownName = f.getName() + "（" + lb + "）";
                        }
                    } catch (Throwable ignored) {}
                    String line = (f.isDirectory() ? "📁 " : "📄 ") + shownName + "\n　　" + (rel.isEmpty() ? "本目录" : "." + rel);
                    android.widget.TextView tv = new android.widget.TextView(this);
                    tv.setText(line);
                    tv.setTextSize(14);
                    tv.setPadding(0, p / 2, 0, p / 2);
                    tv.setOnClickListener(v -> {
                        dlgRef.dismiss();
                        // dev273: MT/ES 同款"定位到文件"——目录结果直接进；文件结果跳父目录+滚动+高亮闪烁
                        if (f.isDirectory()) {
                            loadDirectory(f);
                        } else {
                            pendingScrollTarget = f.getName();
                            loadDirectory(f.getParentFile());
                        }
                    });
                    box.addView(tv);
                }
            });
        }, "search-scan").start();
    }

    private void createEntry(int type, String name) {
        final File dir = activeTargetDir();
        if (dir == null) { Toast.makeText(this, "目录未就绪", Toast.LENGTH_SHORT).show(); return; }
        if (name.isEmpty()) { Toast.makeText(this, "名字不能为空", Toast.LENGTH_SHORT).show(); return; }
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            Toast.makeText(this, "名字不能含路径符号", Toast.LENGTH_SHORT).show(); return;
        }
        try {
            File f;
            if (type == 2) { // SQLite 数据库——统一 .db 后缀
                if (!name.toLowerCase().endsWith(".db")) name += ".db";
                f = new File(dir, name);
                if (f.exists()) { Toast.makeText(this, "已存在同名文件", Toast.LENGTH_SHORT).show(); return; }
                android.database.sqlite.SQLiteDatabase db =
                        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null);
                db.close(); // 合法空库：带 SQLite 文件头 + sqlite_master，点击即进 DB 编辑器
            } else if (type == 3) { // 动态库占位——统一 .dll 后缀（Windows 库文件，创建即空占位）
                if (!name.toLowerCase().endsWith(".dll")) name += ".dll";
                f = new File(dir, name);
                if (f.exists()) { Toast.makeText(this, "已存在同名文件", Toast.LENGTH_SHORT).show(); return; }
                f.createNewFile();
            } else {
                f = new File(dir, name);
                if (f.exists()) { Toast.makeText(this, "已存在同名文件", Toast.LENGTH_SHORT).show(); return; }
                if (type == 0) f.mkdirs(); else f.createNewFile();
            }
            Toast.makeText(this, "已创建 " + name, Toast.LENGTH_SHORT).show();
            // 刷新目标面板（FileObserver 通常也会刷，这里主动刷一次保险）
            if (viewMode == ViewMode.MT_MANAGER) {
                if (dir == dirLeft) loadDualPaneLeft(); else loadDualPaneRight();
            } else {
                loadDirectory(dir);
            }
        } catch (Throwable t) {
            new AlertDialog.Builder(this).setTitle("创建失败").setMessage(t.toString())
                    .setPositiveButton("知道了", null).show();
        }
    }

    private void setupListeners() {
        btnUp.setOnClickListener(v -> goUp());
        findViewById(R.id.btnDrawer).setOnClickListener(v ->
                drawerLayout.openDrawer(androidx.core.view.GravityCompat.START));
        btnHome.setOnClickListener(v -> openSettings());
        btnTopMore.setOnClickListener(v -> showTopMoreMenu());

        // dev248: 新建四件套（文件夹/文件/数据库/动态库）——MT 式右下角 FAB
        android.view.View fab = findViewById(R.id.fabNew);
        fab.setOnClickListener(v -> showCreateMenu());
        fab.setOnLongClickListener(v -> { showSearchDialog(); return true; });  // dev254: 长按 FAB = 搜索

        // 多选操作栏按钮
        btnCompress.setOnClickListener(v -> {
            if (getActiveAdapter().getSelectedItems().isEmpty()) {
                Toast.makeText(this, "请先选择文件", Toast.LENGTH_SHORT).show();
                return;
            }
            showCompressDialog();
        });

        btnExtract.setOnClickListener(v -> {
            List<FileItem> selected = getActiveAdapter().getSelectedItems();
            if (selected.isEmpty()) {
                Toast.makeText(this, "请先选择压缩包", Toast.LENGTH_SHORT).show();
                return;
            }
            // v1.47.40: 包内勾选 = 选择性解压条目
            if (inArchive()) {
                List<ArchiveEntry> picked = new ArrayList<>();
                for (FileItem it : selected) {
                    String full = archPathMap.get(it.getName());
                    if (full == null || full.endsWith("/")) continue;
                    for (ArchiveEntry e : archEntries)
                        if (e.getName().equals(full) && !e.isDirectory()) picked.add(e);
                }
                if (picked.isEmpty()) { Toast.makeText(this, "没有可解压的条目", Toast.LENGTH_SHORT).show(); return; }
                File pkgF = archPkg; CompressFormat ff = archFmt;
                exitArchive();
                extractSelectedEntries(pkgF, ff, picked);
                return;
            }
            // v1.36.2: 单包也走 MT 式对话框（此前 direct 直通导致对话框永不出现）
            if (selected.size() == 1) {
                extractArchive(selected.get(0));
                return;
            }
            // 批量解压：所有选中的压缩包逐个入队（队列面板可见进度）
            int queued = 0;
            for (FileItem item : selected) {
                if (isArchiveFile(item.getName())) {
                    extractArchiveDirect(item, null, null, false);
                    queued++;
                }
            }
            if (queued == 0) Toast.makeText(this, "选中的文件不是压缩包", Toast.LENGTH_SHORT).show();
            else if (queued > 1) Toast.makeText(this, "已入队 " + queued + " 个解压任务 ▤", Toast.LENGTH_SHORT).show();
        });

        btnDelete.setOnClickListener(v -> {
            List<FileItem> selected = getActiveAdapter().getSelectedItems();
            if (selected.isEmpty()) {
                Toast.makeText(this, "请先选择文件", Toast.LENGTH_SHORT).show();
                return;
            }
            confirmDelete(selected);
        });

        btnMore.setOnClickListener(v -> showMoreActions());

        btnCancelSel.setOnClickListener(v -> exitSelectionMode());

        btnTransfer.setOnClickListener(v -> {
            List<FileItem> selected = getActiveAdapter().getSelectedItems();
            if (selected.isEmpty()) {
                Toast.makeText(this, "请先选择文件", Toast.LENGTH_SHORT).show();
                return;
            }
            FileAdapter srcAdapter = getActiveAdapter();
            File destDir = (srcAdapter == adapterLeft) ? dirRight : dirLeft;
            if (destDir == null || !destDir.canWrite()) {
                Toast.makeText(this, "目标目录不可写", Toast.LENGTH_SHORT).show();
                return;
            }
            appendLog("↔ 拷贝 " + selected.size() + " 个文件到 " + destDir.getName());
            executor.execute(() -> {
                int ok = 0, fail = 0;
                for (FileItem item : selected) {
                    try {
                        copyFile(item.getFile(), new File(destDir, item.getName()));
                        ok++;
                    } catch (IOException e) {
                        appendLog("  ❌ " + item.getName() + ": " + e.getMessage());
                        fail++;
                    }
                }
                appendLog("  ✅ 拷贝完成: 成功 " + ok + " 失败 " + fail);
                runOnUiThread(() -> {
                    loadDualPaneLeft();
                    loadDualPaneRight();
                });
            });
        });
    }

    // ██████████████████████████████████████████████████
    // ===== 多选交互 =====
    // ██████████████████████████████████████████████████

    private FileAdapter getActiveAdapter() {
        if (viewMode == ViewMode.MT_MANAGER) {
            return activePanel == 0 ? adapterLeft : adapterRight;
        }
        return fileAdapter;
    }

    /** dev248: 新建四件套的目标目录——单面板=currentDir，双面板=活动面板的目录 */
    private File activeTargetDir() {
        if (viewMode == ViewMode.MT_MANAGER)
            return activePanel == 0 ? dirLeft : dirRight;
        return currentDir;
    }

    /** v1.38.5 范围选择锚点：每个 adapter 记录上次点选的项（MT 同款快速多选） */
    private final java.util.Map<FileAdapter, FileItem> selAnchor = new java.util.HashMap<>();
    /** v1.39.6 MT 长按进入多选后的延续拖选手势登记（长按条目起区间选） */
    private final java.util.Map<FileAdapter, FileItem> strokePending = new java.util.HashMap<>();

    /** 任意面板处于多选模式？（MT 视图下面板各自独立） */
    private boolean anySelMode() {
        if (viewMode == ViewMode.MT_MANAGER)
            return adapterLeft.isInSelectionMode() || adapterRight.isInSelectionMode();
        return fileAdapter.isInSelectionMode();
    }

    private void enterSelectionMode(FileItem item, FileAdapter adapter) {
        adapter.enterSelectionMode();
        inSelectionMode = true;
        adapter.toggleSelection(item);
        selAnchor.put(adapter, item);
        strokePending.put(adapter, item);  // v1.39.6 MT：长按不松可拖动区间选
        updateSelectionBar();
    }

    private void exitSelectionMode() {
        inSelectionMode = false;
        selAnchor.clear();
        strokePending.clear();
        fileAdapter.setSelectionMode(false);
        adapterLeft.setSelectionMode(false);
        adapterRight.setSelectionMode(false);
        fileAdapter.clearSelections();
        adapterLeft.clearSelections();
        adapterRight.clearSelections();
        selectionBar.setVisibility(View.GONE);
        btnTransfer.setVisibility(View.GONE);
        // 外部改动被选择模式挂起时，退出选择立即补一次刷新
        if (pendingRefresh) {
            pendingRefresh = false;
            refreshVisibleDirs();
        }
    }

    // ██████████████████████████████████████████████████
    // ===== 目录实时刷新（外部改动同步） =====
    // ██████████████████████████████████████████████████

    /** 刷新当前可见的所有目录列表 */
    private void refreshVisibleDirs() {
        if (inSelectionMode) { pendingRefresh = true; return; }
        if (inArchive()) { renderArchive(); return; } // v1.47.42: 包内浏览时外部事件只重渲染包，不许冲掉

        if (viewMode == ViewMode.MT_MANAGER) {
            loadDualPaneLeft();
            loadDualPaneRight();
        } else if (currentDir != null) {
            loadDirectory(currentDir);
        }
    }

    /** FileObserver 事件 → 300ms 去抖 → 刷新可见目录 */
    private void scheduleDirRefresh() {
        if (pendingRefreshRun != null) watchHandler.removeCallbacks(pendingRefreshRun);
        pendingRefreshRun = () -> {
            pendingRefreshRun = null;
            refreshVisibleDirs();
        };
        watchHandler.postDelayed(pendingRefreshRun, 300);
    }

    /** 按当前视图模式挂 inotify 监听（目录切换/模式切换/onResume 时调用） */
    private void reattachWatchers() {
        stopWatchers();
        int mask = FileObserver.CREATE | FileObserver.DELETE
                | FileObserver.MOVED_FROM | FileObserver.MOVED_TO
                | FileObserver.CLOSE_WRITE | FileObserver.DELETE_SELF | FileObserver.MOVE_SELF;
        if (viewMode == ViewMode.MT_MANAGER) {
            if (dirLeft != null && dirLeft.isDirectory()) {
                obsLeft = new FileObserver(dirLeft.getAbsolutePath(), mask) {
                    @Override public void onEvent(int event, String path) { scheduleDirRefresh(); }
                };
                obsLeft.startWatching();
            }
            if (dirRight != null && dirRight.isDirectory()) {
                obsRight = new FileObserver(dirRight.getAbsolutePath(), mask) {
                    @Override public void onEvent(int event, String path) { scheduleDirRefresh(); }
                };
                obsRight.startWatching();
            }
        } else if (currentDir != null && currentDir.isDirectory()) {
            obsLeft = new FileObserver(currentDir.getAbsolutePath(), mask) {
                @Override public void onEvent(int event, String path) { scheduleDirRefresh(); }
            };
            obsLeft.startWatching();
        }
    }

    private void stopWatchers() {
        if (obsLeft != null) { obsLeft.stopWatching(); obsLeft = null; }
        if (obsRight != null) { obsRight.stopWatching(); obsRight = null; }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从其他 App（文件管理器）切回来：立即同步 + 重挂监听
        refreshVisibleDirs();
        reattachWatchers();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopWatchers();
        if (pendingRefreshRun != null) { watchHandler.removeCallbacks(pendingRefreshRun); pendingRefreshRun = null; }
    }

    private void updateSelectionBar() {
        FileAdapter active = getActiveAdapter();
        List<FileItem> selected = active.getSelectedItems();

        // v1.38.5 MT 双面板独立多选：本面板清空但对面还有选择时，继续显示对面的
        FileAdapter other = null;
        if (viewMode == ViewMode.MT_MANAGER)
            other = (active == adapterLeft) ? adapterRight : adapterLeft;
        boolean otherHas = other != null && other.isInSelectionMode()
                && !other.getSelectedItems().isEmpty();

        if (selected.isEmpty() && !otherHas) {
            if (anySelMode()) exitSelectionMode();
            return;
        }

        boolean showOther = selected.isEmpty() && otherHas;
        if (showOther) selected = other.getSelectedItems();

        StringBuilder sb = new StringBuilder();
        // MT 双面板：合并显示左右计数
        if (viewMode == ViewMode.MT_MANAGER) {
            sb.append("左").append(adapterLeft.getSelectedCount())
              .append(" · 右").append(adapterRight.getSelectedCount()).append(": ");
        } else {
            sb.append("已选 ").append(selected.size()).append(" 个: ");
        }
        for (int i = 0; i < Math.min(3, selected.size()); i++) {
            if (i > 0) sb.append(", ");
            sb.append(selected.get(i).getName());
        }
        if (selected.size() > 3) sb.append(" ...");
        ((TextView) selectionBar.findViewById(R.id.tvSelected)).setText(sb.toString());

        boolean hasArchive = inArchive(); // v1.47.40: 包内勾选的条目一律可解压
        if (!hasArchive) {
            for (FileItem item : selected) {
                if (isArchiveFile(item.getName())) { hasArchive = true; break; }
            }
        }
        btnExtract.setVisibility(hasArchive ? View.VISIBLE : View.GONE);

        selectionBar.setVisibility(View.VISIBLE);

        if (viewMode == ViewMode.MT_MANAGER) {
            btnTransfer.setVisibility(View.VISIBLE);
        } else {
            btnTransfer.setVisibility(View.GONE);
        }
    }

    /** dev263: SAF 文件 → 拷到缓存临时文件 → 按普通 FileItem 递归走全部分发（文本/图片/视频/压缩包内核全复用） */
    private void copySafAndOpen(FileItem item) {
        File tmp = new File(getCacheDir(), "saf_" + item.getName());
        final android.app.ProgressDialog wd = waitDialog("读取受保护文件…");
        executor.execute(() -> {
            try (java.io.InputStream in = com.pigpress.core.fs.SafBridge.openStream(this, item.safDocId);
                 java.io.OutputStream os = new java.io.FileOutputStream(tmp)) {
                byte[] buf = new byte[262144]; int r;
                while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                runOnUiThread(() -> {
                    wd.dismiss();
                    try {
                        onFileClick(new FileItem(tmp), fileAdapter);
                    } catch (Throwable t) {
                        Toast.makeText(this, "打开失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable t) {
                runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this,
                        "SAF 读取失败: " + t.getMessage(), Toast.LENGTH_LONG).show(); });
            }
        });
    }

    /** dev263: SAF 长按菜单——受保护条目操作入口；dev265 文件加"移动到对侧"（复制+删源，B 站用户反馈移动要更简单） */
    private void showSafItemMenu(FileItem item, FileAdapter adapter) {
        boolean mt = viewMode == ViewMode.MT_MANAGER;
        File target;
        if (mt) target = (adapter == adapterLeft) ? dirRight : dirLeft;
        else target = currentDir;
        String targetName = target != null ? target.getName() : "?";
        if (item.isDirectory()) {
            new AlertDialog.Builder(this)
                    .setTitle(item.getName())
                    .setMessage("受保护目录（Android/data）——阶段一支持浏览，请进入目录操作")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("复制到对侧", (d, w) -> copySafToFile(item, target))
                    .show();
        } else {
            new AlertDialog.Builder(this)
                    .setTitle(item.getName())
                    .setMessage("受保护文件（SAF 授权通道）\n大小: " + humanSize(item.getSize())
                            + "\n\n目标面板: " + targetName)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("复制到对侧", (d, w) -> copySafToFile(item, target))
                    .setNeutralButton("移动到对侧", (d, w) -> moveSafToFile(item, target))
                    .show();
        }
    }

    /** dev265: SAF 移动 = 复制到对侧 + 删源。删源失败只报"移动失败"，已复制的目标保留（数据安全优先） */
    private void moveSafToFile(FileItem item, File targetDir) {
        if (targetDir == null) { Toast.makeText(this, "对侧面板为空", Toast.LENGTH_SHORT).show(); return; }
        if (item.safDocId == null) { Toast.makeText(this, "非 SAF 条目", Toast.LENGTH_SHORT).show(); return; }
        File out = new File(targetDir, item.getName());
        final android.app.ProgressDialog wd = waitDialog("移动 " + item.getName() + " → " + targetDir.getName());
        executor.execute(() -> {
            String err = null; long total = 0;
            try (java.io.InputStream in = com.pigpress.core.fs.SafBridge.openStream(this, item.safDocId);
                 java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                byte[] buf = new byte[262144]; int r;
                while ((r = in.read(buf)) > 0) { os.write(buf, 0, r); total += r; }
            } catch (Throwable t) { err = t.getMessage(); }
            boolean delOk = false;
            if (err == null) {
                try { delOk = com.pigpress.core.fs.SafBridge.deleteDocument(this, item.safDocId); }
                catch (Throwable t) { err = t.getMessage(); }
                if (!delOk && err == null) err = "源文件删除被拒";
            }
            final String errF = err; final long totalF = total;
            runOnUiThread(() -> {
                wd.dismiss();
                if (errF == null) {
                    Toast.makeText(this, "已移动: " + item.getName() + " (" + humanSize(totalF) + ")", Toast.LENGTH_LONG).show();
                    refreshVisibleDirs();
                } else {
                    Toast.makeText(this, "移动失败（已复制的目标已保留，源文件未删）: " + errF, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private void copySafToFile(FileItem item, File targetDir) {
        if (targetDir == null) { Toast.makeText(this, "对侧面板为空", Toast.LENGTH_SHORT).show(); return; }
        File out = new File(targetDir, item.getName());
        final android.app.ProgressDialog wd = waitDialog("复制 " + item.getName() + " → " + targetDir.getName());
        executor.execute(() -> {
            try (java.io.InputStream in = com.pigpress.core.fs.SafBridge.openStream(this, item.safDocId);
                 java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                byte[] buf = new byte[262144]; int r; long total = 0;
                while ((r = in.read(buf)) > 0) { os.write(buf, 0, r); total += r; }
                final long copied = total;
                runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this,
                        "已复制: " + item.getName() + " (" + humanSize(copied) + ")", Toast.LENGTH_LONG).show(); });
            } catch (Throwable t) {
                runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this,
                        "复制失败: " + t.getMessage(), Toast.LENGTH_LONG).show(); });
            }
        });
    }

    private void onFileClick(FileItem item, FileAdapter adapter) {
        // v1.47.40: 包内浏览——点击=进目录/条目详情
        if (inArchive() && adapter == fileAdapter) {
            String full = archPathMap.get(item.getName());
            if (full == null) return;
            if ("..".equals(full)) { upArchive(); return; }
            if (full.endsWith("/")) { archPrefix = full; renderArchive(); return; }
            for (ArchiveEntry e : archEntries) {
                if (e.getName().equals(full) && !e.isDirectory()) {
                    // dev218: 嵌套压缩包 → 预览进内层（提取到缓存，返回时弹栈清理）
                    String lo = full.toLowerCase();
                    int d0 = lo.lastIndexOf('.');
                    String ext = d0 >= 0 ? lo.substring(d0 + 1) : "";
                    if (NESTED_EXTS.contains(ext)) { previewNested(e); return; }
                    // dev234: 包内条目内容预览——图片/文本直接开内核查看（任何容器格式含 WIM/ISO 均通用）
                    if (PREVIEW_IMG_EXTS.contains(ext) || TEXT_EXTS.contains(ext)) { previewEntryContent(e); return; }
                    String msg = "路径: " + e.getName()
                            + "\n原始: " + humanSize(e.getSize())
                            + "\n压缩后: " + humanSize(e.getCompressed());
                    new AlertDialog.Builder(this)
                        .setTitle("📄 " + item.getName())
                        .setMessage(msg)
                        .setPositiveButton("解压此文件", (dd, w) ->
                                extractSingleEntry(archPkg, archFmt, e))
                        .setNeutralButton("解压全部", (dd, w) -> {
                            File pkgF = archPkg; CompressFormat ff = archFmt;
                            exitArchive();
                            showExtractDialog(new FileItem(pkgF), ff);
                        })
                        .setNegativeButton("关闭", null).show();
                    return;
                }
            }
            return;
        }
        if (anySelMode()) {
            // v1.38.5 MT 双面板：点另一面板时该面板也进入选择模式（保留本面板选择）
            if (!adapter.isInSelectionMode()) {
                adapter.enterSelectionMode();
                inSelectionMode = true;
            }
            adapter.toggleSelection(item);
            selAnchor.put(adapter, item);  // MT 快速多选锚点
            updateSelectionBar();
        } else {
            // dev263: SAF 条目（Android/data 受限区）——目录导航 / 文件拷缓存后复用全部分发逻辑
            if (item.safDocId != null) {
                if (item.isDirectory()) {
                    if (viewMode == ViewMode.MT_MANAGER && adapter == adapterLeft) {
                        dirLeft = item.getFile(); loadDualPaneLeft(); updatePathBar();
                    } else if (viewMode == ViewMode.MT_MANAGER && adapter == adapterRight) {
                        dirRight = item.getFile(); loadDualPaneRight(); updatePathBar();
                    } else {
                        loadDirectory(item.getFile());
                    }
                } else {
                    copySafAndOpen(item);
                }
                return;
            }
            if (item.isDirectory()) {
                if (viewMode == ViewMode.MT_MANAGER && adapter == adapterLeft) {
                    dirLeft = item.getFile();
                    loadDualPaneLeft();
                    updatePathBar();
                } else if (viewMode == ViewMode.MT_MANAGER && adapter == adapterRight) {
                    dirRight = item.getFile();
                    loadDualPaneRight();
                    updatePathBar();
                } else {
                    loadDirectory(item.getFile());
                }
            } else if (item.getName().toLowerCase().endsWith(".pigpack")) {
                // 算法包导入向导
                confirmInstallPack(item.getFile());
            } else if (item.getName().toLowerCase().endsWith(".pigpress")) {
                // 核心场景: 点击 .pigpress 文件自动识别真实格式
                showSniffResult(item);
            } else if (isImagePayload(item.getName())) {
                // v1.47.41: 图片载体格式(jxl/avif)优先走图片查看器——
                // 即便内部是容器(cjxl 包内嵌 png)，也不该按压缩包开（高考报名照实锤）
                openByKernel(item);
            } else if (isEncryptedAudio(item.getFile())) {
                // dev259: 加密音频识别（合规边界：仅识别展示，不解密）
                showEncAudioInfo(item);
            } else if (isSilkVoice(item.getFile())) {
                // dev260: 微信语音（SILK）合法格式转换——silk 是私有编码非 DRM，转自己的语音=格式转换
                showSilkConvertDialog(item);
            } else if (isM3u8(item.getFile())) {
                // dev263: 本地 m3u8（HLS 索引）播放——纯本地分段拼接，不碰网络嗅探/AES 解密（合规边界）
                showM3u8Dialog(item);
            } else if (isArchiveFile(item.getName())) {
                // v1.37.6 MT 式：点击压缩包直接浏览内部列表
                browseArchive(item);
            } else if (sniffedArchive(item.getFile())) {
                // dev257: 改名文件魔数兜底——微信偷改后缀（.txt 载 tar.gz）实锤；
                // 后缀不可信时魔数说了算，sniffer 明确报出压缩格式就按压缩包浏览
                browseArchive(item);
            } else {
                // v1.39.0 内置四内核：文本/图片/音频/视频按扩展名分流
                openByKernel(item);
            }
        }
    }

    /** v1.39.0 内置内核分流：返回 true = 已接手 */
    /** dev252: .bak 恢复备份——用备份覆盖原库（顺带清 WAL/journal 伴生尸体），备份本体保留 */
    private void showRestoreDialog(File bak) {
        String base = bak.getName().substring(0, bak.getName().length() - 4); // 去掉 .bak
        new AlertDialog.Builder(this)
                .setTitle("🗄 数据库备份")
                .setMessage(bak.getName() + " 是编辑前的自动备份。\n\n「恢复」= 用备份覆盖 " + base + "（现在的版本会被覆盖）。\n备份本体保留，可反复恢复。\n\n若编辑器正开着这个库，先关掉再恢复。")
                .setPositiveButton("恢复", (d, w) -> {
                    try {
                        File db = new File(bak.getParentFile(), base);
                        try (java.io.FileInputStream in = new java.io.FileInputStream(bak);
                             java.io.FileOutputStream out = new java.io.FileOutputStream(db)) {
                            byte[] buf = new byte[65536]; int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        }
                        // 伴生尸体清干净，防止旧 WAL 污染恢复后的库
                        for (String sfx : new String[]{"-wal", "-shm", "-journal"}) {
                            File side = new File(bak.getParentFile(), base + sfx);
                            if (side.isFile() && side.length() == 0) side.delete();
                        }
                        Toast.makeText(this, "已恢复 → " + base, Toast.LENGTH_LONG).show();
                    } catch (Throwable e) {
                        Toast.makeText(this, "恢复失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private boolean openByKernel(FileItem item) {
        File f = item.getFile();
        String n = item.getName().toLowerCase();
        if (com.pigpress.core.engine.ColtextDecoder.isColtext(n)) {
            // dev246: .coltext → 图片内核（朋友 Coloredtext 格式：头两行 W H + 逐像素 R G B）
            // 后台解码防大文件卡 UI；超 16MP 自动降采样；产物缓存 PNG 交给图片查看器，原文件不动
            final File src = f;
            final String dispName = item.getName();
            Toast.makeText(this, "Coltext 解码中…", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    android.graphics.Bitmap bmp = com.pigpress.core.engine.ColtextDecoder
                            .decode(src, com.pigpress.core.engine.ColtextDecoder.MAX_PREVIEW_PIXELS);
                    final File png = com.pigpress.core.engine.ColtextDecoder.toPngCache(bmp, getCacheDir());
                    runOnUiThread(() -> startActivity(new Intent(this, com.pigpress.core.viewer.ImageViewerActivity.class)
                            .putExtra("path", png.getAbsolutePath())));
                } catch (Throwable t) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "Coltext 解码失败: " + t.getMessage(), Toast.LENGTH_LONG).show());
                }
            }, "coltext-decode").start();
            return true;
        }
        // dev252: 数据库备份恢复回路——.bak 按魔数验 SQLite 身份，点开即弹恢复
        if (n.endsWith(".bak")) {
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                byte[] h = new byte[16]; raf.readFully(h);
                boolean isDb = "SQLite format 3".equals(new String(h, 0, 15, java.nio.charset.StandardCharsets.US_ASCII));
                if (isDb) { showRestoreDialog(f); return true; }
            } catch (Throwable ig) {}
            // 非 SQLite 的 .bak 落到后面的通用逻辑
        }
        // dev247: SQLite 数据库编辑器（B+C 双发之 C）——后缀+魔数双保险，魔数由 FormatSniffer 已识别
        if (n.endsWith(".db") || n.endsWith(".sqlite") || n.endsWith(".sqlite3") || n.endsWith(".db3")) {
            startActivity(new Intent(this, com.pigpress.core.viewer.DbViewerActivity.class)
                    .putExtra("path", f.getAbsolutePath()));
            return true;
        }
        if (n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".log") || n.endsWith(".json")
                || n.endsWith(".xml") || n.endsWith(".java") || n.endsWith(".c") || n.endsWith(".h")
                || n.endsWith(".cpp") || n.endsWith(".py") || n.endsWith(".sh") || n.endsWith(".conf")
                || n.endsWith(".ini") || n.endsWith(".yaml") || n.endsWith(".yml") || n.endsWith(".js")
                || n.endsWith(".gradle") || n.endsWith(".properties") || n.endsWith(".csv")
                || n.endsWith(".kt") || n.endsWith(".bat") || n.endsWith(".html")) {
            startActivity(new Intent(this, com.pigpress.core.viewer.TextEditorActivity.class)
                    .putExtra("path", f.getAbsolutePath()));
            return true;
        }
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp")
                || n.endsWith(".bmp") || n.endsWith(".gif") || n.endsWith(".heic") || n.endsWith(".heif")
                // v1.47.41: jxl/avif 归位图片内核（此前被 cjxl 包路由劫成压缩包）
                || n.endsWith(".jxl") || n.endsWith(".avif")) {
            startActivity(new Intent(this, com.pigpress.core.viewer.ImageViewerActivity.class)
                    .putExtra("path", f.getAbsolutePath()));
            return true;
        }
        if (n.endsWith(".mp3") || n.endsWith(".wav") || n.endsWith(".flac") || n.endsWith(".ogg")
                || n.endsWith(".oga") || n.endsWith(".opus") || n.endsWith(".m4a") || n.endsWith(".aac")
                || n.endsWith(".wma") || n.endsWith(".mid") || n.endsWith(".wv")) {
            startActivity(new Intent(this, com.pigpress.core.viewer.AudioPlayerActivity.class)
                    .putExtra("path", f.getAbsolutePath()));
            return true;
        }
        if (n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm") || n.endsWith(".3gp")
                || n.endsWith(".ts") || n.endsWith(".m4v") || n.endsWith(".mov")) {
            startActivity(new Intent(this, com.pigpress.core.viewer.VideoPlayerActivity.class)
                    .putExtra("path", f.getAbsolutePath()));
            return true;
        }
        // dev292d: APK → 信息预览页（MT 对照：包名/签名/加固/已装对比 + 安装/浏览）
        if (n.endsWith(".apk")) {
            startActivity(new Intent(this, com.pigpress.core.viewer.ApkInfoActivity.class)
                    .putExtra("path", f.getAbsolutePath()));
            return true;
        }
        // 内核没接的格式 → dev292: MT 式内置打开方式优先，其他应用兜底
        showBuiltInOpenDialog(item, f, n);
        return true;
    }

    /** dev292: 未知/未接格式先弹内置打开方式（MT 式网格）；"其他应用…"才走系统选择器 */
    private void showBuiltInOpenDialog(FileItem item, File f, String nLow) {
        String[][] opts = {
            {"📝", "编辑文本"},
            {"📦", "浏览压缩包"},
            {"🖼", "查看图片"},
            {"🎵", "播放音频"},
            {"🎬", "播放视频"},
            {"🗃", "数据库"},
            {"🔢", "十六进制"},
        };
        final androidx.appcompat.app.AlertDialog[] dlgH = {null};
        Runnable[] acts = {
            () -> startActivity(new Intent(this, com.pigpress.core.viewer.TextEditorActivity.class)
                    .putExtra("path", f.getAbsolutePath())),
            () -> browseArchive(item),
            () -> startActivity(new Intent(this, com.pigpress.core.viewer.ImageViewerActivity.class)
                    .putExtra("path", f.getAbsolutePath())),
            () -> startActivity(new Intent(this, com.pigpress.core.viewer.AudioPlayerActivity.class)
                    .putExtra("path", f.getAbsolutePath())),
            () -> startActivity(new Intent(this, com.pigpress.core.viewer.VideoPlayerActivity.class)
                    .putExtra("path", f.getAbsolutePath())),
            () -> startActivity(new Intent(this, com.pigpress.core.viewer.DbViewerActivity.class)
                    .putExtra("path", f.getAbsolutePath())),
            () -> startActivity(new Intent(this, com.pigpress.core.viewer.HexLabActivity.class)
                    .putExtra("path", f.getAbsolutePath())),
        };

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        android.widget.GridLayout grid = new android.widget.GridLayout(this);
        grid.setColumnCount(4);
        int pad = (int) (getResources().getDisplayMetrics().density * 10);
        for (int i = 0; i < opts.length; i++) {
            final int idx = i;
            android.widget.LinearLayout cell = new android.widget.LinearLayout(this);
            cell.setOrientation(android.widget.LinearLayout.VERTICAL);
            cell.setGravity(android.view.Gravity.CENTER);
            cell.setPadding(pad, pad, pad, pad);
            android.widget.TextView ic = new android.widget.TextView(this);
            ic.setText(opts[i][0]);
            ic.setTextSize(26);
            ic.setGravity(android.view.Gravity.CENTER);
            android.widget.TextView tx = new android.widget.TextView(this);
            tx.setText(opts[i][1]);
            tx.setTextSize(11);
            tx.setGravity(android.view.Gravity.CENTER);
            cell.addView(ic); cell.addView(tx);
            cell.setOnClickListener(v -> { if (dlgH[0] != null) dlgH[0].dismiss(); acts[idx].run(); });
            android.widget.GridLayout.LayoutParams lp = new android.widget.GridLayout.LayoutParams();
            lp.width = (int) (getResources().getDisplayMetrics().density * 82);
            cell.setLayoutParams(lp);
            grid.addView(cell);
        }
        sv.addView(grid);

        androidx.appcompat.app.AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("打开方式…")
                .setView(sv)
                .setNegativeButton("取消", null)
                .setPositiveButton("其他应用…", (d, w) -> {
                    try {
                        android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this,
                                getPackageName() + ".fileprovider", f);
                        Intent it = new Intent(Intent.ACTION_VIEW);
                        it.setDataAndType(uri, getMimeType(nLow));
                        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(it, "其他应用打开"));
                    } catch (Exception e) {
                        Toast.makeText(this, "没有能打开 ." + nLow.substring(nLow.lastIndexOf('.') + 1) + " 的应用", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
        dlgH[0] = dlg;
    }

    private static String getMimeType(String name) {
        String ext = name.substring(name.lastIndexOf('.') + 1);
        switch (ext) {
            case "pdf": return "application/pdf";
            case "apk": return "application/vnd.android.package-archive";
            case "zip": case "7z": case "rar": case "tar": case "gz": case "xz": case "bz2": return "application/octet-stream";
            case "doc": case "docx": return "application/msword";
            default: return "*/*";
        }
    }

    // ===== 压缩包浏览（v1.37.6）=====

    private void browseArchive(FileItem item) {
        // v1.47.40: MT双面板保持对话框浏览；单面板进入内嵌浏览（主面板直接进包）
        if (viewMode == ViewMode.MT_MANAGER) { browseArchiveDialog(item); return; }
        File f = item.getFile();
        android.app.ProgressDialog wd = waitDialog("读取压缩包 " + f.getName() + " …");
        executor.execute(() -> {
            try {
            long t0 = android.os.SystemClock.elapsedRealtime();
            FormatSniffer.Result r = FormatSniffer.sniffFile(f);
            long t1 = android.os.SystemClock.elapsedRealtime();
            CompressFormat fmt = r.handlerExt != null ? detectFormat(r.handlerExt)
                    : detectFormat(f.getName());
            List<ArchiveEntry> entries;
            if (fmt != null) {
                // dev222: 列表读取 20s 超时——junrar 对某些包会死循环（vid4 CloudMusic.rar 实锤挂死）
                java.util.concurrent.FutureTask<List<ArchiveEntry>> ft = new java.util.concurrent.FutureTask<>(
                        () -> CompressEngine.listEntries(f.getAbsolutePath(), fmt));
                new Thread(ft, "rar-list-guard").start();
                try {
                    // dev275: 按格式分级超时——RAR(junrar死循环风险)保持20s; GITBUNDLE 是慢不是死(95MB源码bundle纯Java解析几十秒)放宽到120s
                    long tmo = (fmt == CompressFormat.GITBUNDLE) ? 120 : 20;
                    entries = ft.get(tmo, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    ft.cancel(true);
                    try { com.pigpress.core.LogSession.write("[浏览] 超时: " + f.getName() + " (20s, fmt=" + fmt + ")"); } catch (Throwable ignored3) {}
                    final CompressFormat ff2 = fmt; final File ff3 = f;
                    runOnUiThread(() -> {
                        wd.dismiss();
                        new AlertDialog.Builder(this)
                            .setTitle("读取超时")
                            .setMessage(ff3.getName() + " 列表读取超过 20 秒（包可能损坏或结构特殊）。\n可长按直接解压试试。")
                            .setPositiveButton("好的", null).show();
                    });
                    return;
                }
            } else entries = java.util.Collections.emptyList();
            long t2 = android.os.SystemClock.elapsedRealtime();
            // dev222: 浏览计时仪表盘——慢包复现直接看日志定位卡在嗅探还是列表
            try { com.pigpress.core.LogSession.write("[浏览] " + f.getName()
                    + " sniff=" + (t1 - t0) + "ms list=" + (t2 - t1) + "ms fmt=" + fmt
                    + " entries=" + entries.size() + " size=" + f.length()); } catch (Throwable ignored2) {}
            // dev221: 大小探针挪出关键路径——单条目 -1 桩先渲染（大小显示"—"），后台补真实大小
            final List<ArchiveEntry> finalEntries = entries;
            runOnUiThread(() -> {
                wd.dismiss();
                if (fmt == null || finalEntries.isEmpty()) {
                    new AlertDialog.Builder(this)
                        .setTitle("无法浏览")
                        .setMessage("该格式暂不支持列表浏览（或包已损坏）。\n可长按尝试直接解压。")
                        .setPositiveButton("好的", null).show();
                    return;
                }
                if (fmt == CompressFormat.TAR) {
                    // dev219: 复合包流式预览——边解边出，不等全量
                    wd.dismiss();
                    final List<ArchiveEntry> live = java.util.Collections.synchronizedList(new ArrayList<>());
                    enterArchive(f, fmt, live);
                    final com.pigpress.core.format.TarHandler th = new com.pigpress.core.format.TarHandler();
                    executor.execute(() -> th.listEntriesStreaming(f.getAbsolutePath(), batch -> {
                        synchronized (live) { live.addAll(batch); }
                        runOnUiThread(this::renderArchive);
                    }));
                } else {
                    enterArchive(f, fmt, finalEntries);
                    if (finalEntries.size() == 1 && finalEntries.get(0).getSize() < 0) {
                        final File ff = f;
                        executor.execute(() -> {
                            final long real = probeStreamSize(ff);
                            if (real >= 0) runOnUiThread(() -> {
                                List<ArchiveEntry> cur = archEntries;
                                if (cur != null && cur.size() == 1 && cur.get(0).getSize() < 0) {
                                    ArchiveEntry old = cur.get(0);
                                    cur.set(0, new ArchiveEntry(old.getName(), real, old.getCompressed(), false, old.getModifiedTime()));
                                    renderArchive();
                                }
                            });
                        });
                    }
                }
            });
            } catch (Throwable e) {
                wd.dismiss();
                runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("无法浏览")
                    .setMessage("读取压缩包失败: " + e.getClass().getSimpleName()
                            + ": " + e.getMessage() + "\n可长按直接解压。")
                    .setPositiveButton("好的", null).show());
            }
        });
    }

    /** v1.47.40: MT双面板用的对话框版浏览（原 showArchiveBrowser 改名保留） */
    private void browseArchiveDialog(FileItem item) {
        File f = item.getFile();
        android.app.ProgressDialog wd = waitDialog("读取压缩包 " + f.getName() + " …");
        executor.execute(() -> {
            long t0 = android.os.SystemClock.elapsedRealtime();
            FormatSniffer.Result r = FormatSniffer.sniffFile(f);
            long t1 = android.os.SystemClock.elapsedRealtime();
            CompressFormat fmt = r.handlerExt != null ? detectFormat(r.handlerExt)
                    : detectFormat(f.getName());
            List<ArchiveEntry> entries;
            if (fmt != null) {
                // dev292c: TAR 系（.tar/.tar.gz/.tar.zst/.tzst 等）走流式增量——
                // 浏览框先弹出，条目边解边出（对齐 MT 秒开体感；纯 tar 由 seek 秒列兜底）。
                // 此前这里全量等 listEntries：724MB tar 全读 / tar.zst 全解压 = 转圈几十秒。
                if (fmt == CompressFormat.TAR) {
                    wd.dismiss();
                    List<ArchiveEntry> live = java.util.Collections.synchronizedList(new ArrayList<>());
                    showArchiveBrowser(f, fmt, live);
                    executor.execute(() -> new com.pigpress.core.format.TarHandler()
                            .listEntriesStreaming(f.getAbsolutePath(), batch -> {
                                synchronized (live) { live.addAll(batch); }
                                runOnUiThread(() -> { Runnable rl = archDlgReload; if (rl != null) rl.run(); });
                            }));
                    return;
                }
                // dev222: 列表读取 20s 超时——junrar 对某些包会死循环（vid4 CloudMusic.rar 实锤挂死）
                java.util.concurrent.FutureTask<List<ArchiveEntry>> ft = new java.util.concurrent.FutureTask<>(
                        () -> CompressEngine.listEntries(f.getAbsolutePath(), fmt));
                new Thread(ft, "rar-list-guard").start();
                try {
                    // dev275: 按格式分级超时——RAR(junrar死循环风险)保持20s; GITBUNDLE 是慢不是死(95MB源码bundle纯Java解析几十秒)放宽到120s
                    long tmo = (fmt == CompressFormat.GITBUNDLE) ? 120 : 20;
                    entries = ft.get(tmo, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    ft.cancel(true);
                    wd.dismiss();
                    try { com.pigpress.core.LogSession.write("[浏览] 超时: " + f.getName() + " (20s, fmt=" + fmt + ")"); } catch (Throwable ignored3) {}
                    final File ff3 = f;
                    runOnUiThread(() -> {
                        new AlertDialog.Builder(this)
                            .setTitle("读取超时")
                            .setMessage(ff3.getName() + " 列表读取超过 20 秒（包可能损坏或结构特殊）。\n可长按直接解压试试。")
                            .setPositiveButton("好的", null).show();
                    });
                    return;
                } catch (Exception ee) {
                    wd.dismiss();
                    try { com.pigpress.core.LogSession.write("[浏览] 异常: " + f.getName() + " " + ee); } catch (Throwable ignored3) {}
                    final File ff4 = f;
                    runOnUiThread(() -> new AlertDialog.Builder(this)
                            .setTitle("无法浏览")
                            .setMessage("读取压缩包失败: " + ee.getClass().getSimpleName())
                            .setPositiveButton("好的", null).show());
                    return;
                }
            } else entries = java.util.Collections.emptyList();
            long t2 = android.os.SystemClock.elapsedRealtime();
            // dev222: 浏览计时仪表盘——慢包复现直接看日志定位卡在嗅探还是列表
            try { com.pigpress.core.LogSession.write("[浏览] " + f.getName()
                    + " sniff=" + (t1 - t0) + "ms list=" + (t2 - t1) + "ms fmt=" + fmt
                    + " entries=" + entries.size() + " size=" + f.length()); } catch (Throwable ignored2) {}
            final List<ArchiveEntry> finalEntries = entries;
            runOnUiThread(() -> {
                wd.dismiss();
                if (fmt == null || finalEntries.isEmpty()) {
                    Toast.makeText(this, "该格式暂不支持列表浏览", Toast.LENGTH_SHORT).show();
                    return;
                }
                showArchiveBrowser(f, fmt, finalEntries);
            });
        });
    }

    // ===== v1.47.40: 压缩包内嵌浏览（MT式——主面板直接进包） =====

    private File archPkg = null;             // 非 null = 正在包内浏览
    private Runnable archDlgReload = null;   // dev292c: 对话框浏览列表重渲染钩子（TAR 流式增量用，dismiss 即清）
    private CompressFormat archFmt = null;
    private List<ArchiveEntry> archEntries = null;
    private String archPrefix = "";          // 当前包内前缀（"" = 包根）
    private File archReturnDir = null;       // 退出包后回到的目录
    private final java.util.Map<String, String> archPathMap = new java.util.HashMap<>(); // 显示名→完整条目名
    // dev218: 嵌套包预览——外层包状态栈 + 内层包临时文件
    private final java.util.ArrayDeque<Object[]> archStack = new java.util.ArrayDeque<>();
    private final java.util.List<File> nestedTemps = new ArrayList<>();
    private static final java.util.Set<String> NESTED_EXTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "zip", "jar", "apk", "7z", "tar"));

    /** dev234: 包内条目内容预览支持的图片后缀 */
    private static final java.util.Set<String> PREVIEW_IMG_EXTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "jxl", "avif", "heic", "coltext"));

    /** dev234: 包内条目内容预览支持的文本后缀（图片走 isImagePayload） */
    private static final java.util.Set<String> TEXT_EXTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "txt", "md", "log", "json", "xml", "java", "c", "h", "cpp", "py", "sh",
            "conf", "ini", "yaml", "yml", "js", "gradle", "properties", "csv", "kt", "bat", "html"));

    /** dev234: 包内条目内容预览——单条目提取到缓存 → 开内核查看器（图片/文本） */
    private void previewEntryContent(ArchiveEntry e) {
        try {
            File cache = new File(getCacheDir(), "entry_preview");
            if (!cache.exists()) cache.mkdirs();
            String nm = new File(e.getName()).getName();
            final File outFile = new File(cache, System.currentTimeMillis() + "_" + nm);
            CompressFormat fmt = archFmt;
            File pkg = archPkg;
            Toast.makeText(this, "预览: " + nm, Toast.LENGTH_SHORT).show();
            executor.execute(() -> {
                try {
                    com.pigpress.core.engine.SingleEntryExtractor.extract(
                            pkg.getAbsolutePath(), fmt, e.getName(), e.getSize(), outFile,
                            new com.pigpress.core.engine.ProgressCallback() {
                                @Override public void onComplete(String p, boolean ok, String err) {
                                    if (!ok) {
                                        runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                                "预览失败: " + err, Toast.LENGTH_LONG).show());
                                        outFile.delete();
                                    } else {
                                        runOnUiThread(() -> openByKernel(new com.pigpress.core.ui.FileItem(outFile)));
                                    }
                                }
                                @Override public void onProgress(long c, long t, String m) { }
                                @Override public void onLog(String m) { appendLog(m); }
                            });
                } catch (Throwable t) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "预览异常: " + t.getClass().getSimpleName(), Toast.LENGTH_SHORT).show());
                }
            });
        } catch (Throwable t) {
            Toast.makeText(this, "预览异常: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean inArchive() { return archPkg != null; }

    // ===== v1.47.45: 温度护栏 =====
    private boolean thermalAnnounced = false;

    /** 电池温度（℃，整数）；读不到返回 0=不拦 */
    private int thermalTempC() {
        try {
            android.content.Intent it = registerReceiver(null,
                    new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (it != null) {
                int t = it.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0);
                return t / 10;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private boolean thermalHot() {
        int t = thermalTempC();
        return t > 0 && t >= 46;
    }

    private void enterArchive(File pkg, CompressFormat fmt, List<ArchiveEntry> all) {
        archPkg = pkg; archFmt = fmt; archEntries = all;
        archPrefix = "";
        archReturnDir = currentDir;
        if (inSelectionMode) exitSelectionMode();
        renderArchive();
    }

    /** dev218: 嵌套包预览——把内层包条目提取到缓存，再进入其虚拟浏览；返回键弹栈回外层 */
    private void previewNested(ArchiveEntry e) {
        Toast.makeText(this, "提取内层包 " + new File(e.getName()).getName() + " …", Toast.LENGTH_SHORT).show();
        final File pkg = archPkg; final CompressFormat ff = archFmt;
        executor.execute(() -> {
            try {
                File tmpDir = new File(getCacheDir(), "nested");
                if (!tmpDir.exists()) tmpDir.mkdirs();
                File outFile = new File(tmpDir, "n" + System.currentTimeMillis() + "_" + new File(e.getName()).getName());
                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                final boolean[] ok = {false};
                SingleEntryExtractor.extract(pkg.getAbsolutePath(), ff, e.getName(), e.getSize(), outFile,
                        new ProgressCallback() {
                            @Override public void onProgress(long done, long total, String msg) {}
                            @Override public void onLog(String msg) {}
                            @Override public boolean isCancelled() { return false; }
                            @Override public void onComplete(String path, boolean o, String err) { ok[0] = o; latch.countDown(); }
                        });
                latch.await(60, java.util.concurrent.TimeUnit.SECONDS);
                if (!ok[0] || !outFile.exists()) { runOnUiThread(() -> Toast.makeText(this, "内层包提取失败", Toast.LENGTH_SHORT).show()); return; }
                FormatSniffer.Result r = FormatSniffer.sniffFile(outFile);
                CompressFormat nf = r.handlerExt != null ? detectFormat(r.handlerExt) : detectFormat(outFile.getName());
                List<ArchiveEntry> ne = nf != null ? CompressEngine.listEntries(outFile.getAbsolutePath(), nf) : null;
                if (nf == null || ne == null || ne.isEmpty()) {
                    runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("无法预览")
                        .setMessage("内层 " + outFile.getName() + " 暂不支持列表浏览。\n可先解压此条目再打开。")
                        .setPositiveButton("好的", null).show());
                    return;
                }
                final List<ArchiveEntry> neF = ne;
                runOnUiThread(() -> {
                    archStack.push(new Object[]{archPkg, archFmt, archEntries, archPrefix, outFile});
                    archPkg = outFile; archFmt = nf; archEntries = neF; archPrefix = "";
                    renderArchive();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(this, "预览失败: " + t.getClass().getSimpleName(), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void exitArchive() {
        // dev234: 清内容预览缓存（避免累积占盘）
        try { deleteRecursive(new File(getCacheDir(), "entry_preview")); } catch (Throwable ignored) {}
        // dev218: 有嵌套栈先弹栈（回到外层包），顺手清内层临时文件
        if (!archStack.isEmpty()) {
            Object[] st = archStack.pop();
            archPkg = (File) st[0]; archFmt = (CompressFormat) st[1];
            archEntries = (List<ArchiveEntry>) st[2]; archPrefix = (String) st[3];
            File tmp = (File) st[4];
            if (tmp != null) nestedTemps.add(tmp);
            renderArchive();
            return;
        }
        for (File t : nestedTemps) if (t != null && t.exists()) t.delete();
        nestedTemps.clear();
        File back = archReturnDir != null ? archReturnDir
                : (archPkg != null ? archPkg.getParentFile() : null);
        archPkg = null; archFmt = null; archEntries = null; archPrefix = "";
        archPathMap.clear();
        if (back != null) loadDirectory(back);
        else updatePathBar();
    }

    /** 包内渲染——行样式与主文件列表同源（FileAdapter + 虚拟 FileItem） */
    private void renderArchive() {
        if (inSelectionMode) exitSelectionMode();
        archPathMap.clear();
        List<FileItem> items = new ArrayList<>();
        if (!archPrefix.isEmpty()) {
            items.add(new FileItem("..", true, 0, 0));
            archPathMap.put("..", "..");
        }
        List<ArchiveEntry> files = new ArrayList<>();
        java.util.TreeSet<String> dirs = new java.util.TreeSet<>();
        for (ArchiveEntry e : archEntries) {
            String n = e.getName();
            if (!n.startsWith(archPrefix)) continue;
            String rest = n.substring(archPrefix.length());
            if (rest.isEmpty()) continue;
            int slash = rest.indexOf('/');
            if (slash >= 0) dirs.add(rest.substring(0, slash + 1));
            else files.add(e);
        }
        files.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (String dd : dirs) {
            String display = dd.endsWith("/") ? dd.substring(0, dd.length() - 1) : dd;
            items.add(new FileItem(display, true, 0, dirMtime(archPrefix + dd)));
            archPathMap.put(display, archPrefix + dd);
        }
        for (ArchiveEntry e : files) {
            String display = new File(e.getName()).getName();
            items.add(new FileItem(display, false, e.getSize(), e.getModifiedTime()));
            archPathMap.put(display, e.getName());
        }
        fileAdapter.setItems(items);
        tvEmpty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        updatePathBar();
    }

    /** 目录条目的 mtime = 其下任一条目的最小 mtime（近似，仅显示用） */
    private long dirMtime(String dirPrefix) {
        long best = 0;
        for (ArchiveEntry e : archEntries) {
            if (e.getName().startsWith(dirPrefix) && e.getModifiedTime() > 0) {
                if (best == 0 || e.getModifiedTime() < best) best = e.getModifiedTime();
            }
        }
        return best;
    }

    /** 包内上移一级；包根再上 = 退出包回到原目录 */
    private void upArchive() {
        if (archPrefix.isEmpty()) { exitArchive(); return; }
        String p = archPrefix.substring(0, archPrefix.length() - 1);
        int cut = p.lastIndexOf('/');
        archPrefix = cut >= 0 ? p.substring(0, cut + 1) : "";
        renderArchive();
    }

    /** 条目列表 + 虚拟文件夹导航（数据是全量扁平条目，按前缀切层显示） */
    private void showArchiveBrowser(File pkg, CompressFormat fmt, List<ArchiveEntry> all) {
        final String[] prefix = {""};
        // v1.47.8c: 长按多选 → 选择性解压（猪老板钦定补完）
        final java.util.Set<String> sel = new java.util.HashSet<>();
        final String MARK = "\u0000extractSelected";
        final String MARK_DEL = "\u0000deleteSelected"; // v1.47.18: 勾选删除（7z/zip 原生支持）
        String pkgL = pkg.getName().toLowerCase();
        final boolean deletable = pkgL.endsWith(".7z") || pkgL.endsWith(".zip") || pkgL.endsWith(".jar");
        final float dm = getResources().getDisplayMetrics().density;
        final ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setSelector(android.R.color.transparent);
        final androidx.appcompat.app.AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("📦 " + pkg.getName())
                .setView(lv)
                .setPositiveButton("解压全部", (dd, w) ->
                        showExtractDialog(new FileItem(pkg), fmt))
                .setNeutralButton("关闭", null)
                .create();

        /** 行模型：与主界面 item_list 同款（图标+名称+大小/日期+勾选框） */
        class Row {
            ArchiveEntry e;        // null=返回上级; name=MARK* 为动作行
            String label;          // 显示名
            boolean up, act;
            Row(ArchiveEntry e, String label, boolean up, boolean act) {
                this.e = e; this.label = label; this.up = up; this.act = act;
            }
        }

        final android.widget.BaseAdapter[] adp = new android.widget.BaseAdapter[1];
        final List<Row>[] rowsRef = new List[1];

        Runnable[] reload = new Runnable[1];
        reload[0] = () -> {
            List<Row> rows = new ArrayList<>();
            if (!prefix[0].isEmpty()) rows.add(new Row(null, "..", true, false));
            if (!sel.isEmpty()) rows.add(new Row(new ArchiveEntry(MARK, 0, 0, false, 0),
                    "⬇ 解压所选 (" + sel.size() + ")", false, true));
            if (deletable && !sel.isEmpty()) rows.add(new Row(new ArchiveEntry(MARK_DEL, 0, 0, false, 0),
                    "✂ 删除所选 (" + sel.size() + ") ⚠", false, true));

            List<ArchiveEntry> files = new ArrayList<>();
            java.util.TreeSet<String> dirs = new java.util.TreeSet<>();
            for (ArchiveEntry e : all) {
                String n = e.getName();
                if (!n.startsWith(prefix[0])) continue;
                String rest = n.substring(prefix[0].length());
                int slash = rest.indexOf('/');
                if (slash >= 0) dirs.add(rest.substring(0, slash + 1));
                else files.add(e);
            }
            files.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (String dd : dirs)
                rows.add(new Row(new ArchiveEntry(prefix[0] + dd, 0, 0, true, 0), dd, false, false));
            for (ArchiveEntry e : files) rows.add(new Row(e,
                    new File(e.getName()).getName(), false, false));

            rowsRef[0] = rows;
            dlg.setTitle("📦 " + pkg.getName() + (prefix[0].isEmpty() ? ""
                    : " — /" + prefix[0]) + (sel.isEmpty() ? "" : " · 已选 " + sel.size()));

            adp[0] = new android.widget.BaseAdapter() {
                @Override public int getCount() { return rows.size(); }
                @Override public Object getItem(int pos) { return rows.get(pos); }
                @Override public long getItemId(int pos) { return pos; }
                @Override public View getView(int pos, View conv, android.view.ViewGroup parent) {
                    Row r = rows.get(pos);
                    View v = conv != null ? conv : getLayoutInflater()
                            .inflate(R.layout.item_list, parent, false);
                    android.widget.ImageView iv = v.findViewById(R.id.ivIcon);
                    TextView tvName = v.findViewById(R.id.tvName);
                    TextView tvSize = v.findViewById(R.id.tvSize);
                    TextView tvDate = v.findViewById(R.id.tvDate);
                    android.widget.CheckBox cb = v.findViewById(R.id.cbSelect);
                    boolean checked = r.e != null && !r.up && !r.act && sel.contains(r.e.getName());
                    tvName.setText(r.label);
                    tvName.setTextColor(getColor(r.act ? R.color.gold
                            : (r.up ? R.color.text_secondary : R.color.text_primary)));
                    if (r.up) {
                        iv.setImageResource(R.drawable.ic_folder);
                        tvSize.setText(""); tvDate.setText("");
                    } else if (r.act) {
                        iv.setImageResource(R.drawable.ic_archive);
                        tvSize.setText(""); tvDate.setText("");
                    } else if (r.e.isDirectory()) {
                        iv.setImageResource(R.drawable.ic_folder);
                        tvSize.setText(""); tvDate.setText("");
                    } else {
                        iv.setImageResource(iconForEntry(r.e.getName()));
                        tvSize.setText(humanSize(r.e.getSize()));
                        // MT 节奏：元信息一行——有mtime显示日期，否则显示压缩率
                        if (r.e.getModifiedTime() > 0) {
                            tvDate.setText("  " + new java.text.SimpleDateFormat(
                                    "yy-MM-dd HH:mm", java.util.Locale.CHINA)
                                    .format(r.e.getModifiedTime()));
                        } else if (r.e.getCompressed() > 0 && r.e.getSize() > 0) {
                            tvDate.setText("  → " + (r.e.getCompressed() * 100 / r.e.getSize()) + "%");
                        } else {
                            tvDate.setText("");
                        }
                    }
                    if (sel.isEmpty()) { cb.setVisibility(View.GONE); }
                    else {
                        cb.setVisibility(View.VISIBLE);
                        cb.setChecked(checked);
                        cb.setClickable(false); cb.setFocusable(false);
                    }
                    v.setBackgroundColor(checked
                            ? getColor(R.color.selection_highlight) : 0x00000000);
                    int pad = (int) (2 * dm);
                    v.setPadding(v.getPaddingLeft(), pad, v.getPaddingRight(), pad);
                    return v;
                }
            };
            lv.setAdapter(adp[0]);
        };

        lv.setOnItemClickListener((parent, v, pos, id) -> {
            // v1.37.8 护栏：刷新重建期间点击可能打到旧表（crash-latest 实锤），越界直接吞
            if (rowsRef[0] == null || pos < 0 || pos >= rowsRef[0].size()) return;
            Row r = rowsRef[0].get(pos);
            if (r.up) {
                String p = prefix[0];
                p = p.substring(0, p.length() - 1); // 去尾 '/'
                int cut = p.lastIndexOf('/');
                prefix[0] = cut >= 0 ? p.substring(0, cut + 1) : "";
                reload[0].run();
            } else if (r.act && MARK.equals(r.e.getName())) {
                List<ArchiveEntry> picked = new ArrayList<>();
                for (ArchiveEntry a : all) if (sel.contains(a.getName())) picked.add(a);
                dlg.dismiss();
                extractSelectedEntries(pkg, fmt, picked);
            } else if (r.act && MARK_DEL.equals(r.e.getName())) {
                List<String> names = new ArrayList<>();
                for (ArchiveEntry a : all) if (sel.contains(a.getName())) names.add(a.getName());
                if (names.isEmpty()) { reload[0].run(); return; }
                new AlertDialog.Builder(this)
                    .setTitle("✂ 删除 " + names.size() + " 个条目")
                    .setMessage("从 " + pkg.getName() + " 内永久删除（不可恢复）。\n大包会整包重写，请耐心等进度。")
                    .setPositiveButton("删除", (dd2, w2) -> {
                        dlg.dismiss();
                        List<String> cmd = new ArrayList<>(java.util.Arrays.asList(
                            com.pigpress.core.engine.NativeTools.tool("7zz"), "d", "-y",
                            pkg.getAbsolutePath()));
                        cmd.addAll(names);
                        runToolBg(cmd.toArray(new String[0]), pkg.getParentFile(),
                            "删条目 " + names.size() + " 项 @ " + pkg.getName(), true);
                    })
                    .setNegativeButton("取消", null).show();
            } else if (r.e.isDirectory()) {
                prefix[0] = r.e.getName(); // 已带尾 '/'
                reload[0].run();
            } else {
                // v1.37.7 单条目解压：详情 + 直接取出（v1.37.8 整段防崩）
                try {
                ArchiveEntry e = r.e;
                String msg = "路径: " + e.getName()
                        + "\n原始: " + humanSize(e.getSize())
                        + "\n压缩后: " + humanSize(e.getCompressed());
                new AlertDialog.Builder(this)
                    .setTitle("📄 " + new File(e.getName()).getName())
                    .setMessage(msg)
                    .setPositiveButton("解压此文件", (dd2, w2) ->
                            extractSingleEntry(pkg, fmt, e))
                    .setNeutralButton("解压全部", (dd2, w2) -> {
                        dlg.dismiss();
                        showExtractDialog(new FileItem(pkg), fmt);
                    })
                    .setNegativeButton("关闭", null).show();
                } catch (Throwable ex) {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    ex.printStackTrace(new java.io.PrintWriter(sw));
                    appendLog("❌ 浏览条目点击异常: " + sw);
                    Toast.makeText(this, "❌ " + ex.getClass().getSimpleName()
                            + ": " + ex.getMessage() + "\n详见侧边栏日志", Toast.LENGTH_LONG).show();
                }
            }
        });
        // v1.47.8c: 长按勾选/取消勾选（仅文件条目）
        lv.setOnItemLongClickListener((parent, v, pos, id) -> {
            if (rowsRef[0] == null || pos < 0 || pos >= rowsRef[0].size()) return false;
            Row r = rowsRef[0].get(pos);
            if (r.up || r.act || r.e == null || r.e.isDirectory()) return false;
            if (sel.contains(r.e.getName())) sel.remove(r.e.getName());
            else sel.add(r.e.getName());
            reload[0].run();
            return true;
        });
        reload[0].run();
        // dev292c: 暴露重渲染钩子给 TAR 流式增量（listEntriesStreaming 批次到达后刷列表）
        archDlgReload = () -> reload[0].run();
        dlg.setOnDismissListener(d -> archDlgReload = null);
        dlg.show();
    }

    /** v1.47.40: 压缩包条目图标——对齐主界面 FileAdapter 的分类映射 */
    private int iconForEntry(String name) {
        String n = name.toLowerCase();
        int dot = n.lastIndexOf('.');
        String ext = dot > 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "zip": case "7z": case "tar": case "gz": case "bz2": case "xz":
            case "rar": case "zst": case "lz4": case "jar": case "apk": case "ipa":
                return R.drawable.ic_archive;
            case "opus": case "mp3": case "wav": case "flac": case "aac": case "ogg": case "m4a":
                return R.drawable.ic_audio;
            case "mp4": case "mkv": case "avi": case "mov": case "webm": case "ts":
                return R.drawable.ic_video;
            case "jpg": case "jpeg": case "png": case "webp": case "gif": case "avif": case "jxl": case "bmp":
                return R.drawable.ic_image;
            case "txt": case "md": case "log": case "json": case "xml": case "html": case "srt": case "ass":
                return R.drawable.ic_text;
            default:
                return R.drawable.ic_file;
        }
    }

    /** v1.47.8c: 选择性解压——所选条目后台串行取出（每项重名自动 (1)(2)） */
    private void extractSelectedEntries(File pkg, CompressFormat fmt, List<ArchiveEntry> list) {
        File destDir = dirRight != null ? dirRight : dirLeft;
        if (destDir == null) { Toast.makeText(this, "无目标目录", Toast.LENGTH_SHORT).show(); return; }
        Toast.makeText(this, "选择性解压: " + list.size() + " 项 → 当前目录", Toast.LENGTH_SHORT).show();
        onTaskStarted();
        executor.execute(() -> {
            int okN = 0, failN = 0;
            for (ArchiveEntry e : list) {
                File out = uniqueExtractTarget(destDir, e.getName());
                final boolean[] ok = {false};
                final String[] err = {null};
                try {
                    SingleEntryExtractor.extract(
                            pkg.getAbsolutePath(), fmt, e.getName(), e.getSize(), out,
                            new ProgressCallback() {
                                @Override public void onProgress(long done, long total, String msg) {}
                                @Override public void onLog(String msg) { appendLog(msg); }
                                @Override public boolean isCancelled() { return false; }
                                @Override public void onComplete(String path, boolean okk, String errr) {
                                    ok[0] = okk; err[0] = errr;
                                }
                            });
                } catch (Throwable ex) {
                    err[0] = ex.getClass().getSimpleName() + ": " + ex.getMessage();
                    appendLog("❌ 选择性解压异常(" + e.getName() + "): " + err[0]);
                }
                if (ok[0]) okN++; else failN++;
            }
            onTaskFinished();
            final int o = okN, fl = failN;
            runOnUiThread(() -> {
                refreshCurrentDir();
                Toast.makeText(MainActivity.this,
                        fl == 0 ? "✅ 选择性解压完成: " + o + " 项"
                                : "⚠ 选择性解压: 成功 " + o + " / 失败 " + fl + "（详见日志）",
                        Toast.LENGTH_LONG).show();
            });
        });
    }

    /** v1.47.8c: 目标重名自动加 (1)(2)——从 extractSingleEntry 抽出共用 */
    private static File uniqueExtractTarget(File destDir, String entryName) {
        String base = new File(entryName).getName();
        File out = new File(destDir, base);
        int i = 1;
        while (out.exists()) out = new File(destDir,
                base.replaceAll("(\\.[^.]*)$", "") + " (" + i++ + ")"
                        + (base.contains(".") ? base.substring(base.lastIndexOf('.')) : ""));
        return out;
    }

    /** v1.37.7 单条目解压：取到当前目录（重名自动加 (1)(2)），后台执行 + Toast 回报 */
    /** dev219: 读包/单条目解压进度 UI */
    private android.app.ProgressDialog prog;

    private android.app.ProgressDialog waitDialog(String title) {
        android.app.ProgressDialog pd = new android.app.ProgressDialog(this);
        pd.setMessage(title);
        pd.setIndeterminate(true);
        pd.setCancelable(false);
        pd.show();
        return pd;
    }

    /**
     * dev279: 压缩/解压后刷新系统媒体库（MT 2.26.6 同款，骇爪 12-05 对照单补票）——
     * 新产物立刻进相册/文件 App；已删除的源路径扫一遍，媒体库据此移除陈旧条目。
     * scanFile 对不存在的路径 = 通知扫描器"这个没了"，是官方移除姿势。
     */
    private void scanMedia(java.util.Collection<String> paths) {
        if (paths == null || paths.isEmpty()) return;
        try {
            android.media.MediaScannerConnection.scanFile(
                    getApplicationContext(), paths.toArray(new String[0]), null, null);
        } catch (Throwable ignored) { }
    }

    /** 收集文件/目录树下所有文件的绝对路径（上限 cap，防巨目录拖垮扫描器） */
    private static void collectPaths(File f, java.util.List<String> out, int cap) {
        if (out.size() >= cap || f == null) return;
        if (f.isDirectory()) {
            File[] c = f.listFiles();
            if (c != null) for (File x : c) collectPaths(x, out, cap);
        } else {
            out.add(f.getAbsolutePath());
        }
    }

    /** dev279: 剥掉归档后缀直到不再是压缩包（x.tar.gz → x；x.7z → x）——字母分卷输出目录名用 */
    private static String stripArchiveExtName(String n) {
        String s = n;
        for (int guard = 0; guard < 6; guard++) {
            int last = s.lastIndexOf('.');
            if (last <= 0) return s;
            if (!com.pigpress.core.format.FormatRegistry.isArchive(s)) return s;
            String cand = s.substring(0, last);
            if (!com.pigpress.core.format.FormatRegistry.isArchive(cand)) return cand;
            s = cand;
        }
        return s;
    }

    private void extractSingleEntry(File pkg, CompressFormat fmt, ArchiveEntry e) {
        try {
        File destDir = dirRight != null ? dirRight : dirLeft;
        if (destDir == null) { Toast.makeText(this, "无目标目录", Toast.LENGTH_SHORT).show(); return; }
        final File outFile = uniqueExtractTarget(destDir, e.getName());
        String base = outFile.getName();
        Toast.makeText(this, "解压: " + base + " → 当前目录", Toast.LENGTH_SHORT).show();
        runOnUiThread(() -> {
            prog = new android.app.ProgressDialog(this);
            prog.setTitle("解压 " + base);
            prog.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
            prog.setMax(10000);
            prog.setCancelable(false);
            prog.show();
        });
        executor.execute(() -> {
            try {
                SingleEntryExtractor.extract(
                        pkg.getAbsolutePath(), fmt, e.getName(), e.getSize(), outFile,
                        new ProgressCallback() {
                            @Override public void onProgress(long done, long total, String msg) {
                                if (total > 0 && prog != null) {
                                    int pct = (int) Math.min(10000, done * 10000 / total);
                                    runOnUiThread(() -> { if (prog != null) prog.setProgress(pct); });
                                }
                            }
                            @Override public void onLog(String msg) { appendLog(msg); }
                            @Override public boolean isCancelled() { return false; }
                            @Override public void onComplete(String path, boolean ok, String err) {
                                runOnUiThread(() -> {
                                    if (prog != null) { prog.dismiss(); prog = null; }
                                    if (ok) {
                                        Toast.makeText(MainActivity.this,
                                                "✅ 已解压: " + outFile.getName(), Toast.LENGTH_LONG).show();
                                        refreshCurrentDir();
                                    } else {
                                        Toast.makeText(MainActivity.this,
                                                "❌ " + err, Toast.LENGTH_LONG).show();
                                    }
                                });
                            }
                        });
            } catch (Throwable ex) {
                // v1.37.8 防崩：异常落日志而不是杀进程
                java.io.StringWriter sw = new java.io.StringWriter();
                ex.printStackTrace(new java.io.PrintWriter(sw));
                appendLog("❌ 单条目解压异常: " + sw);
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "❌ 解压异常: " + ex, Toast.LENGTH_LONG).show());
            }
        });
        } catch (Throwable ex) {
            java.io.StringWriter sw = new java.io.StringWriter();
            ex.printStackTrace(new java.io.PrintWriter(sw));
            appendLog("❌ 单条目解压(主线程)异常: " + sw);
            Toast.makeText(this, "❌ " + ex.getClass().getSimpleName() + ": " + ex.getMessage()
                    + "\n详见侧边栏日志", Toast.LENGTH_LONG).show();
        }
    }

    /** 长按去重：item 级和 RecyclerView 旁路都会触发，800ms 内只处理一次 */
    private boolean handleLongPressOnce(FileItem item, FileAdapter adapter) {
        // dev263: SAF 受保护条目——独立菜单（不进 File 系多选，避免对虚拟路径做删除/重命名）
        if (item.safDocId != null) {
            showSafItemMenu(item, adapter);
            return true;
        }
        // v1.47.40: 包内长按 = 勾选条目（配合底栏解压按钮）
        if (inArchive() && adapter == fileAdapter) {
            if ("..".equals(item.getName()) || item.isDirectory()) return true;
            if (!anySelMode()) { adapter.enterSelectionMode(); inSelectionMode = true; }
            adapter.toggleSelection(item);
            updateSelectionBar();
            return true;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastLongPressHandled < 800) return true;
        lastLongPressHandled = now;
        appendLog("👆 长按触发: " + item.getName());
        return onFileLongClick(item, adapter);
    }

    /**
     * 长按旁路：RecyclerView 级手势探测。
     * notifyDataSetChanged 只会取消 item 子视图的手势，不影响 RecyclerView 自身事件流——
     * item 级长按被任何刷新/回收打断时，这条路径仍能触发。
     */
    private void attachLongPressFallback(RecyclerView rv, FileAdapter adapter) {
        GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public void onLongPress(MotionEvent e) {
                View child = rv.findChildViewUnder(e.getX(), e.getY());
                if (child == null) return;
                int pos = rv.getChildAdapterPosition(child);
                if (pos == RecyclerView.NO_POSITION) return;
                FileItem item = adapter.getItem(pos);
                if (item == null) return;
                if (viewMode == ViewMode.MT_MANAGER) {
                    activePanel = (adapter == adapterLeft) ? 0 : 1;
                    updatePathBar();
                }
                handleLongPressOnce(item, adapter);
            }
        });
        rv.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override public boolean onInterceptTouchEvent(RecyclerView r, MotionEvent ev) {
                gd.onTouchEvent(ev);
                return false;
            }
        });
        attachSwipeSelect(rv, adapter);
    }

    /**
     * v1.39.8 滑选手势最终版。两个致命坑的修复（录屏帧分析实锤）：
     * ① 手势接管后（onInterceptTouchEvent 返回 true），后续事件走 onTouchEvent——
     *    旧版只在 intercept 里处理选择 → 接管即断流，"选两个就断"
     * ② 宫格在"长按已进多选"状态下按住拖动，旧版直接无视（只处理未进多选分支）
     * 现统一 handle(ev)：intercept 与 onTouchEvent 双入口共用。规则：
     * 列表=不接管；宫格=按住≥180ms再拖=划过切换选中（回划取消），快甩=滚动；
     * MT=仅长按进入多选后的延续拖动=区间选。
     */
    private void attachSwipeSelect(RecyclerView rv, FileAdapter adapter) {
        final float[] downY = {0};
        final long[] downT = {0};
        final float[] curY = {0};
        final int[] startPos = {RecyclerView.NO_POSITION};
        final int[] lastPos = {RecyclerView.NO_POSITION};
        final int[] mode = {0};            // 0 未判定 1 SELECT 2 SCROLL
        final Runnable[] scroller = new Runnable[1];

        rv.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override public boolean onInterceptTouchEvent(RecyclerView r, MotionEvent ev) {
                return handle(ev);
            }
            @Override public void onTouchEvent(RecyclerView r, MotionEvent ev) {
                handle(ev);   // 接管后的事件继续处理——旧版断流的元凶
            }

            /** @return true = 本事件已被滑选手势消费 */
            private boolean handle(MotionEvent ev) {
                boolean grid = viewMode == ViewMode.GRID;
                boolean mt = viewMode == ViewMode.MT_MANAGER;
                if (!grid && !mt) { mode[0] = 0; stopAuto(); return false; }
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY[0] = ev.getY();
                        curY[0] = downY[0];
                        downT[0] = ev.getEventTime();
                        mode[0] = 0;
                        View c0 = rv.findChildViewUnder(ev.getX(), ev.getY());
                        startPos[0] = c0 != null ? rv.getChildAdapterPosition(c0) : RecyclerView.NO_POSITION;
                        lastPos[0] = RecyclerView.NO_POSITION;
                        return false;
                    case MotionEvent.ACTION_MOVE: {
                        if (mode[0] == 2) return false;
                        curY[0] = ev.getY();
                        if (mode[0] == 0) {
                            float dy = Math.abs(ev.getY() - downY[0]);
                            if (dy < 14) return false;
                            // 按住一小会再划（用户实证的 ColorOS 门槛）
                            boolean held = ev.getEventTime() - downT[0] >= 180;
                            if (!held || dy / Math.max(1, ev.getEventTime() - downT[0]) > 3f) {
                                mode[0] = 2; return false;   // 快动=滚动
                            }
                            if (mt) {
                                if (!adapter.isInSelectionMode()) return false;
                                // MT：仅长按进入多选后的延续手势才拖选
                                FileItem anchor = strokePending.remove(adapter);
                                if (anchor == null) return false;
                                int p = -1;
                                for (int i = 0; i < adapter.getItemCount(); i++)
                                    if (adapter.getItem(i) == anchor) { p = i; break; }
                                lastPos[0] = p >= 0 ? p : startPos[0];
                                mode[0] = 1;
                                startBBox();
                                return true;
                            }
                            // 宫格：无论是否已在多选（长按进的也算），按住拖=继续滑选
                            mode[0] = 1;
                            if (!adapter.isInSelectionMode() && startPos[0] != RecyclerView.NO_POSITION) {
                                FileItem it0 = adapter.getItem(startPos[0]);
                                if (it0 != null) enterSelectionMode(it0, adapter);
                                else { mode[0] = 2; return false; }
                            }
                            lastPos[0] = startPos[0];
                            startBBox();
                            return true;
                        }
                        // SELECT 态：矩形橡皮筋选区（宫格=行×列矩形；列表/MT=1列退化为区间）
                        View child = rv.findChildViewUnder(ev.getX(), ev.getY());
                        int pos = child != null ? rv.getChildAdapterPosition(child) : RecyclerView.NO_POSITION;
                        if (pos != RecyclerView.NO_POSITION && pos != lastPos[0]) {
                            applyBBox(pos);
                            lastPos[0] = pos;
                        }
                        maybeAutoScroll();
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        mode[0] = 0;
                        stopAuto();
                        return false;
                }
                return false;
            }

            // ===== v1.39.9 矩形橡皮筋选区 =====
            private int span = 1;                       // 宫格列数（列表=1）
            private int startRow, startCol;             // 笔画起点
            private int prevMinRow, prevMaxRow, prevMinCol, prevMaxCol;
            private boolean strokeMode = true;          // 笔画施加的选中态
            private boolean bboxStarted = false;
            private final java.util.HashMap<Integer, Boolean> origState = new java.util.HashMap<>();

            private void startBBox() {
                if (rv.getLayoutManager() instanceof androidx.recyclerview.widget.GridLayoutManager)
                    span = ((androidx.recyclerview.widget.GridLayoutManager) rv.getLayoutManager()).getSpanCount();
                if (span < 1) span = 1;
                startRow = startPos[0] / span;
                startCol = startPos[0] % span;
                prevMinRow = prevMaxRow = startRow;
                prevMinCol = prevMaxCol = startCol;
                origState.clear();
                FileItem it0 = adapter.getItem(startPos[0]);
                strokeMode = it0 != null && it0.isSelected();  // 起点现状即笔画施加态
                bboxStarted = true;
            }

            /** 选中起点到 pos 围成的矩形（宫格）；1 列时退化为线性区间（列表/MT） */
            private void applyBBox(int pos) {
                if (!bboxStarted) return;
                int row = pos / span, col = pos % span;
                int minR = Math.min(startRow, row), maxR = Math.max(startRow, row);
                int minC = Math.min(startCol, col), maxC = Math.max(startCol, col);
                boolean changed = false;
                int count = adapter.getItemCount();
                for (int r = Math.min(prevMinRow, minR); r <= Math.max(prevMaxRow, maxR); r++) {
                    for (int c = Math.min(prevMinCol, minC); c <= Math.max(prevMaxCol, maxC); c++) {
                        int idx = r * span + c;
                        if (idx < 0 || idx >= count) continue;
                        boolean inNew = r >= minR && r <= maxR && c >= minC && c <= maxC;
                        boolean inPrev = r >= prevMinRow && r <= prevMaxRow && c >= prevMinCol && c <= prevMaxCol;
                        if (inNew == inPrev) continue;  // 状态没变的格子跳过
                        FileItem it = adapter.getItem(idx);
                        if (it == null) continue;
                        if (inNew) {
                            origState.put(idx, it.isSelected());
                            if (!it.isSelected() == strokeMode) { it.setSelected(strokeMode); changed = true; }
                        } else {
                            // 缩框：恢复原状（回划取消）
                            Boolean orig = origState.get(idx);
                            if (orig != null && it.isSelected() != orig) { it.setSelected(orig); changed = true; }
                            origState.remove(idx);
                        }
                    }
                }
                prevMinRow = minR; prevMaxRow = maxR; prevMinCol = minC; prevMaxCol = maxC;
                if (changed) { adapter.notifyDataSetChanged(); updateSelectionBar(); }
            }

            private void toggleAt(int pos) {
                FileItem it = adapter.getItem(pos);
                if (it == null) return;
                it.setSelected(!it.isSelected());
                adapter.notifyItemChanged(pos);
                updateSelectionBar();
            }

            private int posUnder(float x, float y) {
                View child = rv.findChildViewUnder(x, y);
                return child != null ? rv.getChildAdapterPosition(child) : RecyclerView.NO_POSITION;
            }

            private void maybeAutoScroll() {
                int h = rv.getHeight();
                if (curY[0] >= 100 && curY[0] <= h - 100) { stopAuto(); return; }
                if (scroller[0] != null) return;
                scroller[0] = new Runnable() {
                    @Override public void run() {
                        if (mode[0] != 1) { scroller[0] = null; return; }
                        int h2 = rv.getHeight();
                        int dir = curY[0] < 100 ? -1 : (curY[0] > h2 - 100 ? 1 : 0);
                        if (dir == 0) { scroller[0] = null; return; }
                        rv.scrollBy(0, dir * 14);
                        int pos = posUnder(0, curY[0]);
                        if (pos != RecyclerView.NO_POSITION && pos != lastPos[0]) {
                            applyBBox(pos);
                            lastPos[0] = pos;
                        }
                        rv.postDelayed(this, 16);
                    }
                };
                rv.postDelayed(scroller[0], 16);
            }

            private void stopAuto() {
                if (scroller[0] != null) { rv.removeCallbacks(scroller[0]); scroller[0] = null; }
            }
        });
    }

    private boolean onFileLongClick(FileItem item, FileAdapter adapter) {
        if (anySelMode()) {
            if (!adapter.isInSelectionMode()) {
                adapter.enterSelectionMode();
                inSelectionMode = true;
            }
            if (item.isSelected()) {
                showMultiSelectMenu(adapter);
                return true;
            }
            // v1.38.5 MT 同款快速多选：长按未选项 = 从锚点到当前项范围全选
            FileItem anchor = selAnchor.get(adapter);
            if (anchor != null && anchor != item) {
                int a = -1, b = -1;
                for (int i = 0; i < adapter.getItemCount(); i++) {
                    FileItem it = adapter.getItem(i);
                    if (it == anchor) a = i;
                    if (it == item) b = i;
                }
                if (a >= 0 && b >= 0) {
                    for (int i = Math.min(a, b); i <= Math.max(a, b); i++) {
                        FileItem it = adapter.getItem(i);
                        if (it != null) it.setSelected(true);
                    }
                    adapter.notifyDataSetChanged();
                    selAnchor.put(adapter, item);
                    updateSelectionBar();
                    return true;
                }
            }
            adapter.toggleSelection(item);
            selAnchor.put(adapter, item);
            updateSelectionBar();
            return true;
        } else {
            if (viewMode == ViewMode.MT_MANAGER) {
                activePanel = (adapter == adapterLeft) ? 0 : 1;
                updatePathBar();
            }
            enterSelectionMode(item, adapter);
            return true;
        }
    }

    private void showMultiSelectMenu(FileAdapter adapter) {
        List<FileItem> selected = adapter.getSelectedItems();
        if (selected.isEmpty()) return;

        List<String> actions = new ArrayList<>();
        List<Runnable> handlers = new ArrayList<>();

        actions.add("压缩 (" + selected.size() + " 个文件)");
        handlers.add(() -> showCompressDialog());

        boolean hasArchive = false;
        for (FileItem item : selected) {
            if (isArchiveFile(item.getName())) { hasArchive = true; break; }
        }
        if (hasArchive) {
            actions.add("解压选中的压缩包");
            handlers.add(() -> {
                for (FileItem item : selected) {
                    if (isArchiveFile(item.getName())) {
                        extractArchive(item);
                        return;
                    }
                }
            });
            actions.add("转格式 🔄");
            handlers.add(() -> { showConvertDialog(selected); });
        }

        if (viewMode == ViewMode.MT_MANAGER) {
            actions.add("拷到对面面板");
            handlers.add(() -> copyToOtherPanel(null, adapter));
        }

        actions.add("复制");
        handlers.add(() -> { copyFilesToClipboard(selected); exitSelectionMode(); });

        actions.add("移动");
        handlers.add(() -> { moveFilesToClipboard(selected); exitSelectionMode(); });

        // 单选文件夹且有剪贴板内容 → 提供粘贴
        if (selected.size() == 1 && selected.get(0).isDirectory() && hasClipboard()) {
            final File pasteDir = selected.get(0).getFile();
            actions.add("粘贴到此处 (" + clipFiles.size() + " 项" + (clipMove ? "，移动" : "") + ")");
            handlers.add(() -> { pasteToDirectory(pasteDir); exitSelectionMode(); });
        }

        // v1.47.8: 单选文件夹 → 增量备份（7zz u 同款：一个 .7z 就是一个备份集）
        if (selected.size() == 1 && selected.get(0).isDirectory()) {
            actions.add("增量备份 📦");
            handlers.add(() -> { exitSelectionMode(); showIncrementalBackup(selected.get(0).getFile()); });
            // v1.47.9: WIM 打包（wimlib capture）· PAR2 恢复卷
            actions.add("WIM 打包 📀");
            handlers.add(() -> { exitSelectionMode(); showWimCapture(selected.get(0).getFile()); });
            actions.add("PAR2 恢复卷 🛡");
            handlers.add(() -> { exitSelectionMode(); showPar2Create(selected.get(0).getFile()); });
            // v1.47.12: 分卷压缩（7z 原生卷，ZArchiver 同款）
            actions.add("分卷压缩 📚");
            handlers.add(() -> { exitSelectionMode(); showVolumeCompress(selected.get(0).getFile()); });
        }

        actions.add("删除 (" + selected.size() + " 个)");
        handlers.add(() -> confirmDelete(selected));

        // v1.44.0 安全删除 — NIST Clear 口径，单次覆写，诚实文案
        actions.add("🔒 安全删除 (" + selected.size() + " 个)");
        handlers.add(() -> confirmSecureDelete(selected));

        if (!selected.get(0).isDirectory()) {
            actions.add("检测格式");
            handlers.add(() -> showSniffResult(selected.get(0)));
            // v1.47.9: PAR2 —— .par2 给校验/修复；其他单文件给创建恢复卷
            String ln0 = selected.get(0).getName().toLowerCase();
            if (ln0.endsWith(".par2")) {
                actions.add("PAR2 校验 🛡");
                handlers.add(() -> { exitSelectionMode(); runToolBg(new String[]{
                    com.pigpress.core.engine.NativeTools.tool("par2"), "v", "-y",
                    selected.get(0).getFile().getAbsolutePath()}, selected.get(0).getFile().getParentFile(), "PAR2 校验"); });
                actions.add("PAR2 修复 🩹");
                handlers.add(() -> { exitSelectionMode(); runToolBg(new String[]{
                    com.pigpress.core.engine.NativeTools.tool("par2"), "r", "-y",
                    selected.get(0).getFile().getAbsolutePath()}, selected.get(0).getFile().getParentFile(), "PAR2 修复"); });
            } else {
                actions.add("PAR2 恢复卷 🛡");
                handlers.add(() -> { exitSelectionMode(); showPar2Create(selected.get(0).getFile()); });
            }
            // v1.47.9: .wim → wimlib apply 解包
            if (ln0.endsWith(".wim")) {
                actions.add("WIM 解包 📀");
                handlers.add(() -> { exitSelectionMode(); showWimApply(selected.get(0).getFile()); });
            }
        }

        actions.add("算法中心 📦");
        handlers.add(() -> showAlgoCenter());

        actions.add("属性");
        handlers.add(() -> showProperties(selected.get(0)));

        if (selected.size() == 1 && !selected.get(0).isDirectory()) {
            actions.add("校验和 🔑");
            handlers.add(() -> showChecksum(selected.get(0)));
            String ln = selected.get(0).getName().toLowerCase();
            // dev279: 压缩包测试（MT 2.26.8 同款）——双面板两处单选菜单同步（dev211 双入口漂移教训）
            if (isArchiveFile(selected.get(0).getName())) {
                actions.add("测试压缩包 🧪");
                handlers.add(() -> showTestArchive(selected.get(0)));
            }
            if (ln.endsWith(".apk")) {
                // 工单A：apk 点击改为浏览内容后，安装入口移到菜单
                actions.add("安装 APK 📱");
                handlers.add(() -> installApk(selected.get(0).getFile()));
                // dev261: APK 只读详情（APK 编辑器阶段一）
                actions.add("APK 信息 🧬");
                handlers.add(() -> {
                    exitSelectionMode();
                    android.content.Intent ai = new android.content.Intent(this, com.pigpress.core.apk.ApkDetailActivity.class);
                    ai.putExtra(com.pigpress.core.apk.ApkDetailActivity.EXTRA_PATH,
                            selected.get(0).getFile().getAbsolutePath());
                    startActivity(ai);
                });
            }
            // v1.44.0 文件工具箱
            actions.add("工具箱 🧰（切分/合并/去重）");
            handlers.add(() -> showToolbox(selected));
            // dev225: PigLink 面对面传输（蓝牙·断点续传）
            if (selected.size() == 1 && !selected.get(0).isDirectory()) {
                actions.add("面对面传输 📶");
                handlers.add(() -> {
                    exitSelectionMode();
                    android.content.Intent pl = new android.content.Intent(this, com.pigpress.core.piglink.PigLinkTransferActivity.class);
                    pl.putExtra(com.pigpress.core.piglink.PigLinkTransferActivity.EXTRA_PATH,
                            selected.get(0).getFile().getAbsolutePath());
                    startActivity(pl);
                });
            }
            if (ln.endsWith(".apk") || ln.endsWith(".jar") || ln.endsWith(".zip")
                    || ln.endsWith(".7z") || ln.endsWith(".rar") || ln.endsWith(".tar")) {
                actions.add("转格式 🔄");
                handlers.add(() -> { exitSelectionMode(); showConvertDialog(selected); });
            }
            if (ln.endsWith(".opus") || ln.endsWith(".ogg") || ln.endsWith(".oga")) {
                actions.add("修复 Ogg 🩹");
                handlers.add(() -> showOggRepair(selected.get(0)));
            }
            if (ln.endsWith(".lz")) {
                // v1.46.5: lziprecover 单字节修复（内置 pigpack）
                actions.add("修复 .lz 🩹");
                handlers.add(() -> showLzRepair(selected.get(0)));
            }
            // v1.47.11: 压缩包内删除条目（7z/zip 支持，rar/tar 不行）
            if ((ln.endsWith(".zip") || ln.endsWith(".7z") || ln.endsWith(".jar")) && !ln.endsWith(".apk")) {
                actions.add("压缩包内删除条目 ✂");
                handlers.add(() -> { exitSelectionMode(); showArchiveEntryDelete(selected.get(0).getFile()); });
            }
            // v1.47.12: 包内重命名条目（7z rn）
            if ((ln.endsWith(".zip") || ln.endsWith(".7z") || ln.endsWith(".jar")) && !ln.endsWith(".apk")) {
                actions.add("包内重命名 📝");
                handlers.add(() -> { exitSelectionMode(); showArchiveEntryRename(selected.get(0).getFile()); });
            }
            // v1.47.11: 备份集真还原 — 解包 + 按快照清掉源里已删除的文件
            if (ln.endsWith(".7z") && piglistOf(selected.get(0).getFile()).isFile()) {
                actions.add("还原备份集 📤");
                handlers.add(() -> { exitSelectionMode(); showRestoreBackup(selected.get(0).getFile()); });
            }
        }

        String[] arr = actions.toArray(new String[0]);
        new AlertDialog.Builder(this)
            .setTitle("操作 - " + selected.size() + " 个文件")
            .setItems(arr, (d, which) -> {
                if (which >= 0 && which < handlers.size()) {
                    handlers.get(which).run();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void showMoreActions() {
        List<FileItem> selected = getActiveAdapter().getSelectedItems();
        List<String> actions = new ArrayList<>();
        List<Runnable> handlers = new ArrayList<>();

        actions.add("复制");
        handlers.add(() -> { copyFilesToClipboard(selected); exitSelectionMode(); });

        actions.add("移动");
        handlers.add(() -> { moveFilesToClipboard(selected); exitSelectionMode(); });

        // 单选文件夹且有剪贴板内容 → 提供粘贴
        if (selected.size() == 1 && selected.get(0).isDirectory() && hasClipboard()) {
            final File pasteDir = selected.get(0).getFile();
            actions.add("粘贴到此处 (" + clipFiles.size() + " 项" + (clipMove ? "，移动" : "") + ")");
            handlers.add(() -> { pasteToDirectory(pasteDir); exitSelectionMode(); });
        }

        actions.add("重命名");
        handlers.add(() -> renameFile(selected.get(0), getActiveAdapter()));

        // v1.44.0 安全删除 + 文件工具箱
        actions.add("🔒 安全删除 (" + selected.size() + " 个)");
        handlers.add(() -> confirmSecureDelete(selected));
        if (selected.size() == 1 && !selected.get(0).isDirectory()) {
            actions.add("工具箱 🧰（切分/合并/去重）");
            handlers.add(() -> showToolbox(selected));
        }

        // dev226: PigLink 面对面传输——showMoreActions 路径补齐（dev225 只焊了长按直弹路径）
        if (selected.size() == 1 && !selected.get(0).isDirectory()) {
            actions.add("面对面传输 📶");
            handlers.add(() -> {
                exitSelectionMode();
                android.content.Intent pl = new android.content.Intent(this, com.pigpress.core.piglink.PigLinkTransferActivity.class);
                pl.putExtra(com.pigpress.core.piglink.PigLinkTransferActivity.EXTRA_PATH,
                        selected.get(0).getFile().getAbsolutePath());
                startActivity(pl);
            });
        }

        if (!selected.get(0).isDirectory()) {
            actions.add("检测格式");
            handlers.add(() -> showSniffResult(selected.get(0)));
        }

        actions.add("算法中心 📦");
        handlers.add(() -> showAlgoCenter());

        actions.add("属性");
        handlers.add(() -> showProperties(selected.get(0)));

        if (selected.size() == 1 && !selected.get(0).isDirectory()) {
            actions.add("校验和 🔑");
            handlers.add(() -> showChecksum(selected.get(0)));
            String ln = selected.get(0).getName().toLowerCase();
            // dev279: 压缩包测试（MT 2.26.8 同款）——双面板两处单选菜单同步（dev211 双入口漂移教训）
            if (isArchiveFile(selected.get(0).getName())) {
                actions.add("测试压缩包 🧪");
                handlers.add(() -> showTestArchive(selected.get(0)));
            }
            if (ln.endsWith(".apk")) {
                // 工单A：apk 点击改为浏览内容后，安装入口移到菜单
                actions.add("安装 APK 📱");
                handlers.add(() -> installApk(selected.get(0).getFile()));
                // dev261: APK 只读详情（第二处单选菜单，dev211 白名单漂移案的双入口教训）
                actions.add("APK 信息 🧬");
                handlers.add(() -> {
                    exitSelectionMode();
                    android.content.Intent ai = new android.content.Intent(this, com.pigpress.core.apk.ApkDetailActivity.class);
                    ai.putExtra(com.pigpress.core.apk.ApkDetailActivity.EXTRA_PATH,
                            selected.get(0).getFile().getAbsolutePath());
                    startActivity(ai);
                });
            }
            if (ln.endsWith(".apk") || ln.endsWith(".jar") || ln.endsWith(".zip")
                    || ln.endsWith(".7z") || ln.endsWith(".rar") || ln.endsWith(".tar")) {
                actions.add("转格式 🔄");
                handlers.add(() -> { exitSelectionMode(); showConvertDialog(selected); });
            }
            if (ln.endsWith(".opus") || ln.endsWith(".ogg") || ln.endsWith(".oga")) {
                actions.add("修复 Ogg 🩹");
                handlers.add(() -> showOggRepair(selected.get(0)));
            }
            if (ln.endsWith(".lz")) {
                // v1.46.5: lziprecover 单字节修复（内置 pigpack）
                actions.add("修复 .lz 🩹");
                handlers.add(() -> showLzRepair(selected.get(0)));
            }
            // v1.47.11: 压缩包内删除条目（7z/zip 支持，rar/tar 不行）
            if ((ln.endsWith(".zip") || ln.endsWith(".7z") || ln.endsWith(".jar")) && !ln.endsWith(".apk")) {
                actions.add("压缩包内删除条目 ✂");
                handlers.add(() -> { exitSelectionMode(); showArchiveEntryDelete(selected.get(0).getFile()); });
            }
            // v1.47.12: 包内重命名条目（7z rn）
            if ((ln.endsWith(".zip") || ln.endsWith(".7z") || ln.endsWith(".jar")) && !ln.endsWith(".apk")) {
                actions.add("包内重命名 📝");
                handlers.add(() -> { exitSelectionMode(); showArchiveEntryRename(selected.get(0).getFile()); });
            }
            // v1.47.11: 备份集真还原 — 解包 + 按快照清掉源里已删除的文件
            if (ln.endsWith(".7z") && piglistOf(selected.get(0).getFile()).isFile()) {
                actions.add("还原备份集 📤");
                handlers.add(() -> { exitSelectionMode(); showRestoreBackup(selected.get(0).getFile()); });
            }
            // v1.47.26: .wim 解包（补齐——之前只有长按菜单有，选择模式更多菜单漏了）
            if (ln.endsWith(".wim")) {
                actions.add("WIM 解包 📀");
                handlers.add(() -> { exitSelectionMode(); showWimApply(selected.get(0).getFile()); });
            }
            // v1.47.26: PAR2 修复补齐（同上）
            if (ln.endsWith(".par2")) {
                actions.add("PAR2 修复 🩹");
                handlers.add(() -> { exitSelectionMode(); runToolBg(new String[]{
                    com.pigpress.core.engine.NativeTools.tool("par2"), "r", "-y",
                    selected.get(0).getFile().getAbsolutePath()}, selected.get(0).getFile().getParentFile(), "PAR2 修复"); });
            }
        }

        String[] arr = actions.toArray(new String[0]);
        new AlertDialog.Builder(this)
            .setTitle("更多操作")
            .setItems(arr, (d, which) -> {
                if (which >= 0 && which < handlers.size()) {
                    handlers.get(which).run();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    // ===== 格式嗅探 =====

    /** 后台嗅探 + 弹结果对话框（带一键解压入口） */
    private void showSniffResult(FileItem item) {
        File f = item.getFile();
        if (f.length() == 0) {
            Toast.makeText(this, "空文件", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "正在识别…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            FormatSniffer.Result r = FormatSniffer.sniffFile(f);
            runOnUiThread(() -> {
                StringBuilder sb = new StringBuilder();
                sb.append("文件: ").append(f.getName()).append('\n');
                sb.append("大小: ").append(humanSize(f.length())).append('\n');
                sb.append('\n');
                sb.append(r.certain ? "✅ " : "❓ ").append(r.title).append('\n');
                if (!r.details.isEmpty()) {
                    sb.append('\n');
                    for (String d : r.details) sb.append(d).append('\n');
                }
                String msg = sb.toString();

                AlertDialog.Builder b = new AlertDialog.Builder(this)
                    .setTitle("格式检测")
                    .setMessage(msg)
                    .setNeutralButton("复制结果", (d, w) -> {
                        android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("format", msg));
                            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("关闭", null);

                // 嗅探出 App 支持的格式 → 一键解压
                if (r.handlerExt != null) {
                    CompressFormat fmt = detectFormat(r.handlerExt);
                    if (fmt != null) {
                        b.setPositiveButton("用 " + fmt.getDisplayName() + " 解压",
                            (d, w) -> extractArchive(item, fmt));
                    }
                }
                b.show();
            });
        });
    }

    // ===== 算法包导入/算法中心 =====

    /** 点击 .pigpack：校验报告 → 确认安装 */
    private void confirmInstallPack(File packFile) {
        Toast.makeText(this, "校验算法包…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            com.pigpress.core.algo.PigpackManager.InstallResult r =
                    com.pigpress.core.algo.PigpackManager.install(this, packFile);
            runOnUiThread(() -> {
                StringBuilder sb = new StringBuilder();
                sb.append("📦 ").append(packFile.getName()).append("\n\n");
                sb.append("算法: ").append(r.info.name).append(" v").append(r.info.version).append('\n');
                sb.append("类型: ").append(r.info.type).append("（").append(r.info.extension).append("）").append('\n');
                if (r.info.description != null && !r.info.description.isEmpty()) {
                    sb.append("说明: ").append(r.info.description).append('\n');
                }
                sb.append('\n');
                for (String line : r.checks) sb.append(line).append('\n');
                if (r.error != null) sb.append("\n❌ ").append(r.error);

                new AlertDialog.Builder(this)
                    .setTitle(r.ok ? "安装成功" : "校验未通过")
                    .setMessage(sb.toString())
                    .setPositiveButton(r.ok ? "完成" : "知道了", (d, w) -> {
                        if (r.ok) { /* 列表会由 FileObserver 自动刷新 */ }
                    })
                    .setNegativeButton(r.ok ? "立即卸载" : "关闭", (d, w) -> {
                        if (r.ok) {
                            com.pigpress.core.algo.PigpackManager.uninstall(r.info);
                            appendLog("🗑 已卸载算法包: " + r.info.name);
                        }
                    })
                    .show();
            });
        });
    }

    /** 算法中心：已安装外部算法列表（长按菜单进入） */
    private void showAlgoCenter() {
        List<com.pigpress.core.algo.PigpackManager.PackInfo> packs =
                com.pigpress.core.algo.PigpackManager.listInstalled(this);
        StringBuilder sb = new StringBuilder();
        if (packs.isEmpty()) {
            sb.append("尚未安装外部算法包。\n\n");
            sb.append("导入方法：\n");
            sb.append("点击任意 .pigpack 文件即可校验并安装。\n\n");
            sb.append("包结构（ZIP）：\n");
            sb.append("· manifest.json — 元数据\n");
            sb.append("· payload/lib/arm64-v8a/x.so — native 型\n");
            sb.append("   （导出 pigpress_algo_name/version/\n     compress/decompress 四个 C 函数）\n");
            sb.append("· payload/classes.jar — java 型\n");
            sb.append("   （dex jar，入口类 com.pigpress.algo.<id>.MainAlgorithm\n     实现 PigAlgorithm 接口）\n");
        } else {
            sb.append("已安装 ").append(packs.size()).append(" 个算法包：\n\n");
            for (com.pigpress.core.algo.PigpackManager.PackInfo p : packs) {
                sb.append("📦 ").append(p.name).append(" v").append(p.version)
                        .append("  [").append(p.type).append("] ")
                        .append(p.extension).append('\n');
                sb.append("    id: ").append(p.id).append('\n');
                if (p.description != null && !p.description.isEmpty()) {
                    sb.append("    ").append(p.description).append('\n');
                }
                sb.append('\n');
            }
            sb.append("压缩时会出现在格式列表末尾（带 📦 标记）。\n点击下方条目可卸载。");
        }
        // 逐包卸载按钮
        String[] names = new String[packs.size()];
        for (int i = 0; i < packs.size(); i++) names[i] = "卸载 " + packs.get(i).name + " (" + packs.get(i).version + ")";
        new AlertDialog.Builder(this)
            .setTitle("算法中心 📦")
            .setMessage(sb.toString())
            .setItems(names, (d, which) -> {
                if (which >= 0 && which < packs.size()) {
                    com.pigpress.core.algo.PigpackManager.PackInfo p = packs.get(which);
                    new AlertDialog.Builder(this)
                        .setTitle("卸载确认")
                        .setMessage("卸载 " + p.name + " v" + p.version + " ？")
                        .setPositiveButton("卸载", (dd, ww) -> {
                            com.pigpress.core.algo.PigpackManager.uninstall(p);
                            appendLog("🗑 已卸载算法包: " + p.name);
                            Toast.makeText(this, "已卸载", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("取消", null)
                        .show();
                }
            })
            .setNegativeButton("关闭", null)
            .show();
    }

    // ===== 转格式（v1.41.0 ConvertMode，PeaZip Convert 对标）=====

    private void showConvertDialog(java.util.List<FileItem> items) {
        final java.util.List<File> archives = new ArrayList<>();
        for (FileItem it : items) {
            if (it.isDirectory()) continue;
            if (isArchiveFile(it.getName())) archives.add(it.getFile());
        }
        if (archives.isEmpty()) {
            Toast.makeText(this, "选区里没有可识别的压缩包", Toast.LENGTH_SHORT).show();
            return;
        }
        // 目标格式 = 全部可写归档型（排除外部算法包——包装器格式转进去没意义）
        final java.util.List<CompressFormat> targets = new ArrayList<>();
        for (CompressFormat f : CompressFormat.values())
            if (f.getType() == CompressFormat.FormatType.ARCHIVE && f != CompressFormat.EXTERNAL_PACK)
                targets.add(f);
        String[] names = new String[targets.size()];
        for (int i = 0; i < targets.size(); i++) names[i] = targets.get(i).getDisplayName();

        new AlertDialog.Builder(this)
            .setTitle("转格式 → ？（" + archives.size() + " 个包）")
            .setItems(names, (d, w) -> askConvertOutput(archives, targets.get(w)))
            .setNegativeButton("取消", null)
            .show();
    }

    private void askConvertOutput(final java.util.List<File> archives, final CompressFormat dst) {
        if (archives.size() < 2) { maybeConvertPwd(archives, dst, false); return; }
        new AlertDialog.Builder(this)
            .setTitle("输出模式（" + archives.size() + " 个包 → " + dst.getDisplayName() + "）")
            .setItems(new String[]{"分立：每个包各自转一份", "合并：整合为一个 " + dst.getDisplayName() + " 归档"},
                (d, w) -> maybeConvertPwd(archives, dst, w == 1))
            .setNegativeButton("取消", null)
            .show();
    }

    private void maybeConvertPwd(final java.util.List<File> archives, final CompressFormat dst, final boolean merge) {
        boolean needPwd = false;
        try {
            for (File f : archives) {
                CompressFormat src = detectFormat(f.getName());
                if (src == CompressFormat.ZIP || src == CompressFormat.SEVEN_Z) {
                    if (com.pigpress.core.engine.EncryptionProbe.isEncrypted(f, src == CompressFormat.ZIP)) { needPwd = true; break; }
                }
            }
        } catch (Throwable ignored) { }
        if (!needPwd) { startConvert(archives, dst, merge, null); return; }
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(this)
            .setTitle("包里有加密内容\n输入解压密码（解包阶段用）")
            .setView(et)
            .setPositiveButton("开始转换", (d, w) -> startConvert(archives, dst, merge, et.getText().toString()))
            .setNegativeButton("取消", null)
            .show();
    }

    private void startConvert(final java.util.List<File> archives, final CompressFormat dst,
                              final boolean merge, final String password) {
        final File outDir = archives.get(0).getParentFile();
        final java.util.List<File> ins = new ArrayList<>(archives);
        appendLog("━━━━━━━━━━━━━━━━━━");
        appendLog("🔄 转格式: " + ins.size() + " 个包 → " + dst.getDisplayName() + (merge ? "（合并）" : "（分立）"));
        com.pigpress.core.model.TaskQueue.get().submit(
            "转格式 → " + dst.getDisplayName(),
            (merge ? "合并 " + ins.size() + " 项" : ins.get(0).getName()),
            task -> {
                onTaskStarted();
                ConvertManager.convert(ins, dst, 5, password, merge, outDir, getCacheDir(),
                    () -> task.cancelRequested,
                    msg -> appendLog(msg),
                    (ok, msg) -> runOnUiThread(() -> {
                        appendLog(ok ? "✅ " + msg : "❌ " + msg);
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                        if (ok) refreshCurrentDir();
                    }));
            });
        exitSelectionMode();
    }

    /**
     * dev279: 压缩包测试（MT 2.26.8 同款，骇爪 12-05 对照单补票）——
     * 底层 ArchiveVerifier 早已存在（v1.32 压缩后自动校验），这里只补用户手动入口：
     * 加密包先问密码（7zz t 对加密包不带密码必退出码 2）；结果弹窗 + 日志面板双写。
     * 大包耗时与一次解压同量级，进度框可切后台，完成后仍弹结果。
     */
    private void showTestArchive(final FileItem item) {
        final File f = item.getFile();
        final String ln = f.getName().toLowerCase(Locale.ROOT);
        boolean probeZip = ln.endsWith(".zip") || ln.endsWith(".apk") || ln.endsWith(".jar");
        boolean encrypted = false;
        try {
            if (probeZip) encrypted = com.pigpress.core.engine.EncryptionProbe.isEncrypted(f, true);
            else if (ln.endsWith(".7z")) encrypted = com.pigpress.core.engine.EncryptionProbe.isEncrypted(f, false);
        } catch (Throwable ignored) { }
        if (encrypted) {
            final android.widget.EditText et = new android.widget.EditText(this);
            et.setHint("包已加密，输入密码才能完整测试");
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
            new AlertDialog.Builder(this)
                .setTitle("🧪 测试压缩包\n" + f.getName())
                .setView(et)
                .setPositiveButton("开始测试", (d, w) -> runTestArchive(f, et.getText().toString()))
                .setNeutralButton("不输密码试测", (d, w) -> runTestArchive(f, null))
                .setNegativeButton("取消", null)
                .show();
            return;
        }
        runTestArchive(f, null);
    }

    private void runTestArchive(final File f, final String password) {
        appendLog("🧪 测试压缩包: " + f.getName() + (password != null ? "（带密码）" : ""));
        final android.app.ProgressDialog[] holder = new android.app.ProgressDialog[1];
        holder[0] = waitDialog("🧪 测试中: " + f.getName() + "\n（耗时与一次解压相当，可切后台）");
        holder[0].setCancelable(true);
        holder[0].setButton(android.content.DialogInterface.BUTTON_NEUTRAL, "后台运行", (d, w) -> d.dismiss());
        final long t0 = System.currentTimeMillis();
        executor.execute(() -> {
            final com.pigpress.core.engine.ArchiveVerifier.Result vr =
                    com.pigpress.core.engine.ArchiveVerifier.verify(f, password, null);
            final long wall = System.currentTimeMillis() - t0;
            runOnUiThread(() -> {
                try { if (holder[0] != null && holder[0].isShowing()) holder[0].dismiss(); } catch (Throwable ignored) { }
                String line = (vr.ok ? "✅ " : vr.skipped ? "⏭ " : "❌ ") + f.getName()
                        + " — " + vr.detail + " · " + fmtDuration(vr.ms);
                appendLog("🧪 " + line);
                try { com.pigpress.core.LogSession.write("[测试] " + line); } catch (Throwable ignored) { }
                String body = vr.detail
                        + "\n\n文件: " + f.getName()
                        + "\n大小: " + humanSize(f.length())
                        + "\n耗时: " + fmtDuration(vr.ms) + (wall > vr.ms + 2000 ? "（含等待 " + fmtDuration(wall - vr.ms) + "）" : "");
                new AlertDialog.Builder(this)
                    .setTitle(vr.ok ? "✅ 测试通过" : vr.skipped ? "⏭ 无法测试" : "❌ 测试未通过")
                    .setMessage(body)
                    .setPositiveButton("复制结果", (d, w) -> {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("test", line));
                        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("关闭", null)
                    .show();
            });
        });
    }

    /** 校验和：CRC32 / MD5 / SHA-1 / SHA-256（单文件，长按菜单） */
    private void showChecksum(FileItem item) {
        File f = item.getFile();
        appendLog("🔑 计算校验和: " + f.getName());
        executor.execute(() -> {
            try {
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                java.security.MessageDigest md5 = java.security.MessageDigest.getInstance("MD5");
                java.security.MessageDigest sha1 = java.security.MessageDigest.getInstance("SHA-1");
                java.security.MessageDigest sha256 = java.security.MessageDigest.getInstance("SHA-256");
                java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(f));
                byte[] buf = new byte[1 << 16];
                int n, total = 0;
                while ((n = in.read(buf)) > 0) {
                    crc.update(buf, 0, n);
                    md5.update(buf, 0, n);
                    sha1.update(buf, 0, n);
                    sha256.update(buf, 0, n);
                    total += n;
                }
                in.close();
                final long fTotal = total;
                String hex = "0123456789abcdef";
                StringBuilder sb2 = new StringBuilder();
                sb2.append("CRC-32   : ").append(String.format(Locale.US, "%08X", crc.getValue())).append('\n');
                sb2.append("MD5      : ").append(hex2str(md5.digest(), hex)).append('\n');
                sb2.append("SHA-1    : ").append(hex2str(sha1.digest(), hex)).append('\n');
                sb2.append("SHA-256  : ").append(hex2str(sha256.digest(), hex));
                String result = sb2.toString();
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("🔑 " + f.getName() + " (" + humanSize(fTotal) + ")")
                        .setMessage(result)
                        .setPositiveButton("复制", (d, w) -> {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("hash", result));
                            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("关闭", null)
                        .show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "校验失败: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private static String hex2str(byte[] b, String hex) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(hex.charAt((x >> 4) & 0xF)).append(hex.charAt(x & 0xF));
        return sb.toString();
    }

    /** 修复 Ogg/Opus 封装：缺 OpusTags / CRC 错 / granule 错 / 截断，通用修复（不限来源） */
    private void showOggRepair(FileItem item) {
        File src = item.getFile();
        File dst = new File(src.getParentFile(), src.getName() + ".fixed" +
                (src.getName().toLowerCase().endsWith(".opus") ? ".opus" : ".ogg"));
        appendLog("🩹 Ogg 修复: " + src.getName());
        Toast.makeText(this, "修复中…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            com.pigpress.core.media.OggRepair.Report r =
                    com.pigpress.core.media.OggRepair.repair(
                            src.getAbsolutePath(), dst.getAbsolutePath());
            String msg = r.summary() + "\n\n输出: " + dst.getName();
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("🩹 " + src.getName())
                    .setMessage(msg)
                    .setPositiveButton("好的", null)
                    .show());
            if (r.error == null) {
                appendLog("🩹 修复完成: " + r.pagesIn + "→" + r.pagesOut + " 页, "
                        + r.packets + " 包, ≈" + (r.durationMs / 1000) + "s");
            } else {
                appendLog("🩹 修复失败: " + r.error);
            }
        });
    }

    /**
     * v1.47.8: 增量备份（7zz u 同款）— 一个 .7z 就是一个备份集：
     * 不存在=全量 (a)；已存在=增量更新 (u，对比存档内容只追加变化文件)。
     * 恢复端零改动（普通 .7z）。局限：mtime 被批量改过会误判"全变了"（诚实口径：增量更新≠快照备份）。
     */
    private void showIncrementalBackup(File dir) {
        String defName = dir.getName() + "_backup.7z";
        File parent = dir.getParentFile();
        float dens = getResources().getDisplayMetrics().density;

        android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setText(defName);

        // 另一窗口目标（双面板可用时）
        boolean dual = dualPaneView != null && dualPaneView.getVisibility() == View.VISIBLE;
        final File otherPane = dual ? (activePanel == 0 ? dirRight : dirLeft) : null;
        android.widget.RadioButton rbCur = new android.widget.RadioButton(this);
        rbCur.setText("备份到当前目录");
        rbCur.setChecked(true);
        android.widget.RadioButton rbOther = new android.widget.RadioButton(this);
        rbOther.setText("备份到另一窗口路径" + (dual && otherPane != null
            ? "（" + otherPane.getName() + "）" : "（单面板模式不可用）"));
        rbOther.setEnabled(dual && otherPane != null);
        android.widget.RadioGroup rg = new android.widget.RadioGroup(this);
        rg.addView(rbCur);
        rg.addView(rbOther);

        android.widget.TextView tip = new android.widget.TextView(this);
        File probe = new File(parent, defName);
        tip.setText(probe.isFile()
            ? "检测到已有备份集 → 本次为【增量更新】"
            : "未发现同名备份集 → 本次为【全量备份】");
        tip.setTextSize(12);
        tip.setTextColor(getColor(R.color.text_accent));
        et.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                File p = new File(parent, s.toString().trim());
                tip.setText(p.isFile()
                    ? "检测到已有备份集 → 本次为【增量更新】"
                    : "未发现同名备份集 → 本次为【全量备份】");
            }
            public void afterTextChanged(android.text.Editable s) {}
        });
        tip.setPadding((int)(4 * dens), 0, (int)(4 * dens), (int)(8 * dens));

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(18 * dens);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(new android.widget.TextView(this) {{ setText("备份集文件名（.7z）："); }});
        box.addView(et);
        box.addView(tip);
        box.addView(rg);

        android.widget.CheckBox cbStrict = new android.widget.CheckBox(this);
        cbStrict.setText("严格快照比对（防 mtime 误判，推荐）");
        cbStrict.setChecked(true);
        cbStrict.setTextSize(13);
        box.addView(cbStrict);

        new AlertDialog.Builder(this)
            .setTitle("增量备份 — " + dir.getName())
            .setView(box)
            .setPositiveButton("开始", (d, w) -> {
                File targetParent = rbOther.isChecked() && otherPane != null ? otherPane : parent;
                String name = et.getText().toString().trim();
                if (name.isEmpty()) { Toast.makeText(this, "文件名为空", Toast.LENGTH_SHORT).show(); return; }
                if (!name.toLowerCase().endsWith(".7z")) name += ".7z";
                File target = new File(targetParent, name);
                // 防套娃：目标备份集不能位于被备份目录内部
                if (target.getAbsolutePath().startsWith(dir.getAbsolutePath() + File.separator)) {
                    Toast.makeText(this, "备份集不能放在被备份的文件夹里", Toast.LENGTH_LONG).show();
                    return;
                }
                runIncrementalBackup(dir, target, cbStrict.isChecked());
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** v1.47.12: 包内重命名 — 7zz rn（改名或挪路径，目录改名整体搬） */
    private void showArchiveEntryRename(File arc) {
        float dens = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(18 * dens);
        box.setPadding(pad, pad / 2, pad, 0);
        android.widget.EditText etOld = new android.widget.EditText(this);
        etOld.setSingleLine(true); etOld.setHint("包内原路径（如 docs/old.txt）");
        android.widget.EditText etNew = new android.widget.EditText(this);
        etNew.setSingleLine(true); etNew.setHint("新路径（如 docs/renamed.txt）");
        box.addView(new android.widget.TextView(this) {{
            setText("支持 7Z / ZIP（RAR/TAR 不支持）；目录改名会整体搬运");
        }});
        box.addView(etOld); box.addView(etNew);
        new AlertDialog.Builder(this)
            .setTitle("包内重命名 — " + arc.getName())
            .setView(box)
            .setPositiveButton("重命名", (d, w) -> {
                String o = etOld.getText().toString().trim().replace("\\", "/");
                String n = etNew.getText().toString().trim().replace("\\", "/");
                if (o.isEmpty() || n.isEmpty() || o.equals(n)) { Toast.makeText(this, "路径没填对", Toast.LENGTH_SHORT).show(); return; }
                runToolBg(new String[]{
                    com.pigpress.core.engine.NativeTools.tool("7zz"), "rn", "-y",
                    arc.getAbsolutePath(), o, n},
                    arc.getParentFile(), "包内改名 " + arc.getName(), true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** v1.47.12: 分卷压缩 — 7z 原生 -v 卷组（.7z.001/.002，解压端整套装齐即可解） */
    private void showVolumeCompress(File src) {
        float dens = getResources().getDisplayMetrics().density;
        android.widget.RadioGroup rg = new android.widget.RadioGroup(this);
        String[] opts = {"10 MB", "50 MB", "100 MB（推荐）", "500 MB", "1 GB"};
        long[] vals = {10, 50, 100, 500, 1024};
        final long[] picked = {100};
        for (int i = 0; i < opts.length; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(this);
            rb.setText(opts[i]);
            final long v = vals[i];
            rb.setOnClickListener(x -> picked[0] = v);
            rg.addView(rb);
            if (v == 100) rb.setChecked(true);
        }
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(18 * dens);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(new android.widget.TextView(this) {{
            setText("生成 " + src.getName() + ".7z.001 起的分卷组\n整套装齐（同目录）即可解压");
        }});
        box.addView(rg);
        new AlertDialog.Builder(this)
            .setTitle("分卷压缩 — " + src.getName())
            .setView(box)
            .setPositiveButton("开始", (d, w) -> {
                File out = new File(src.getParentFile(), src.getName() + ".7z");
                if (out.exists()) { Toast.makeText(this, "已存在 " + out.getName(), Toast.LENGTH_LONG).show(); return; }
                runToolBg(new String[]{
                    com.pigpress.core.engine.NativeTools.tool("7zz"), "a", "-t7z", "-mx=5",
                    "-v" + picked[0] + "m", "-y", out.getAbsolutePath(), src.getAbsolutePath()},
                    src.getParentFile(), "分卷压缩 " + src.getName(), true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** v1.47.11: 压缩包内删除条目 — 7zz d（支持 7z/zip；原地重写，会留临时文件） */
    private void showArchiveEntryDelete(File arc) {
        android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setHint("包内路径，多个用逗号分隔（如 docs/old.txt,a.txt）");
        float dens = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(18 * dens);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(new android.widget.TextView(this) {{ setText("支持 7Z / ZIP（RAR/TAR 格式不支持删除）"); }});
        box.addView(et);
        new AlertDialog.Builder(this)
            .setTitle("删除条目 — " + arc.getName())
            .setView(box)
            .setPositiveButton("删除", (d, w) -> {
                String in = et.getText().toString().replace("\\", "/");
                StringBuilder names = new StringBuilder();
                for (String t : in.split("[,，]")) {
                    String p2 = t.trim();
                    while (p2.startsWith("/")) p2 = p2.substring(1);
                    if (!p2.isEmpty()) {
                        if (names.length() > 0) names.append(' ');
                        names.append(p2);
                    }
                }
                if (names.length() == 0) { Toast.makeText(this, "没填条目", Toast.LENGTH_SHORT).show(); return; }
                java.util.List<String> cmd = new ArrayList<>(java.util.Arrays.asList(
                    com.pigpress.core.engine.NativeTools.tool("7zz"), "d", "-y", arc.getAbsolutePath()));
                for (String t : names.toString().split(" ")) cmd.add(t);
                String[] arr = cmd.toArray(new String[0]);
                Toast.makeText(this, "删除任务已开始，详见日志", Toast.LENGTH_SHORT).show();
                runToolBg(arr, arc.getParentFile(), "删条目 " + arc.getName(), true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** v1.47.11: 备份集真还原 — 解包到 <名>_restored/，再按快照清掉源里已删除的文件 */
    private void showRestoreBackup(File arc) {
        File base = new File(arc.getParentFile(), arc.getName().replaceAll("(?i)\\.7z$", "") + "_restored");
        if (base.exists()) {
            new AlertDialog.Builder(this)
                .setTitle("还原备份集")
                .setMessage("还原目录已存在：\n" + base.getName() + "\n\n继续会合并进该目录")
                .setPositiveButton("继续", (d, w) -> doRestoreBackup(arc, base))
                .setNegativeButton("取消", null).show();
        } else {
            doRestoreBackup(arc, base);
        }
    }

    private void doRestoreBackup(File arc, File base) {
        com.pigpress.core.CompressTaskService.ensure(this);
        com.pigpress.core.model.TaskQueue.get().submit("还原备份 " + arc.getName(), base.getName(), task -> {
            base.mkdirs();
            String[] xcmd = { com.pigpress.core.engine.NativeTools.tool("7zz"), "x", "-y",
                "-o" + base.getAbsolutePath(), arc.getAbsolutePath() };
            StringBuilder tail = new StringBuilder();
            int exit = -1;
            try {
                Process p = new ProcessBuilder(xcmd).redirectErrorStream(true).start();
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                String l; int pct = -1;
                while ((l = br.readLine()) != null) {
                    java.util.regex.Matcher m = PCT_PATTERN.matcher(l.trim());
                    if (m.find()) pct = (int) Double.parseDouble(m.group(1));
                }
                exit = p.waitFor();
                if (pct >= 0) task.percent = pct;
            } catch (Throwable e) { tail.append(e.getMessage()); }
            boolean ok = exit == 0;
            int pruned = 0;
            if (ok) {
                // 按 .piglist 清除"备份后从源目录删除"的文件
                java.util.Set<String> keep = new java.util.HashSet<>();
                try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                        new java.io.FileInputStream(piglistOf(arc)), java.nio.charset.StandardCharsets.UTF_8))) {
                    String l;
                    while ((l = br.readLine()) != null) {
                        int i = l.lastIndexOf('|');
                        if (i > 0) keep.add(l.substring(0, i));
                    }
                } catch (Throwable ignored) {}
                java.util.Deque<File> stack = new java.util.ArrayDeque<>(); stack.push(base);
                while (!stack.isEmpty()) {
                    File f = stack.pop();
                    File[] kids = f.listFiles(); if (kids == null) continue;
                    for (File k : kids) {
                        if (k.isDirectory()) { stack.push(k); continue; }
                        String rel = base.toPath().relativize(k.toPath()).toString().replace(File.separatorChar, '/');
                        if (!keep.contains(rel)) { if (k.delete()) pruned++; }
                    }
                }
                appendLog("📤 还原完成 → " + base.getAbsolutePath() + "（清理源已删文件 " + pruned + " 个）");
            } else {
                appendLog("❌ 还原失败 (退出码 " + exit + ")\n" + tail);
                task.fail();
            }
            runOnUiThread(this::refreshCurrentDir);
        });
    }

    /** v1.47.10: 快照文件路径 — <备份集>.piglist（相对路径|size|mtime） */
    private static File piglistOf(File target) { return new File(target.getAbsolutePath() + ".piglist"); }

    /** 遍历目录写快照清单（相对路径|size|mtime） */
    private static void writePiglist(File dir, File out) throws Exception {
        java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.OutputStreamWriter(
            new java.io.FileOutputStream(out), java.nio.charset.StandardCharsets.UTF_8));
        try {
            java.util.Deque<File> stack = new java.util.ArrayDeque<>();
            java.util.Deque<String> rels = new java.util.ArrayDeque<>();
            stack.push(dir); rels.push("");
            while (!stack.isEmpty()) {
                File f = stack.pop(); String rel = rels.pop();
                File[] kids = f.listFiles();
                if (kids == null) continue;
                for (File k : kids) {
                    String r = rel.isEmpty() ? k.getName() : rel + "/" + k.getName();
                    if (k.isDirectory()) { stack.push(k); rels.push(r); }
                    else pw.println(r + "|" + k.length() + "|" + k.lastModified());
                }
            }
        } finally { pw.close(); }
    }

    /** v1.47.10: 严格模式 — 按快照比对，把真正变化的文件写成 7z 清单（相对路径，cwd=被备份目录）。返回变化数，-1=无快照 */
    private static int buildChangedList(File dir, File piglist, File outFile) throws Exception {
        java.util.Map<String, String> snap = new java.util.HashMap<>();
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(piglist), java.nio.charset.StandardCharsets.UTF_8))) {
            String l;
            while ((l = br.readLine()) != null) {
                int i = l.lastIndexOf('|');
                if (i <= 0) continue;
                snap.put(l.substring(0, i), l.substring(i + 1));
            }
        }
        java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.OutputStreamWriter(
            new java.io.FileOutputStream(outFile), java.nio.charset.StandardCharsets.UTF_8));
        int changed = 0;
        try {
            java.util.Deque<File> stack = new java.util.ArrayDeque<>();
            java.util.Deque<String> rels = new java.util.ArrayDeque<>();
            stack.push(dir); rels.push("");
            while (!stack.isEmpty()) {
                File f = stack.pop(); String rel = rels.pop();
                File[] kids = f.listFiles();
                if (kids == null) continue;
                for (File k : kids) {
                    String r = rel.isEmpty() ? k.getName() : rel + "/" + k.getName();
                    if (k.isDirectory()) { stack.push(k); rels.push(r); continue; }
                    String now = k.length() + "|" + k.lastModified();
                    String old = snap.get(r);
                    if (old == null || !old.equals(now)) { pw.println(r); changed++; }
                }
            }
        } finally { pw.close(); }
        return changed;
    }

    private void runIncrementalBackup(File dir, File target) { runIncrementalBackup(dir, target, false); }

    private void runIncrementalBackup(File dir, File target, boolean strict) {
        appendLog("📦 增量备份: " + dir.getName() + " → " + target.getName()
            + (target.isFile() ? "（增量更新 u）" : "（全量 a）"));
        Toast.makeText(this, "备份任务已开始，详见日志", Toast.LENGTH_SHORT).show();
        onTaskStarted();
        new Thread(() -> {
            int exit = -1;
            File changedList = null;
            try {
                boolean incremental = target.isFile();
                List<String> cmd = new ArrayList<>(java.util.Arrays.asList(
                    com.pigpress.core.engine.NativeTools.tool("7zz"), incremental ? "u" : "a", "-y",
                    target.getAbsolutePath()));
                if (incremental && strict) {
                    // v1.47.10: 严格快照比对 — 只喂真正变化的文件，mtime 被批量改动也不会误判全量重压
                    File piglist = piglistOf(target);
                    if (piglist.isFile()) {
                        changedList = new File(getCacheDir(), "pig_changed_" + System.currentTimeMillis() + ".txt");
                        int n = buildChangedList(dir, piglist, changedList);
                        if (n == 0) {
                            appendLog("📦 严格比对：无任何变化，备份集已是最新 ✅");
                            writePiglist(dir, piglist); // 刷新（其实没变）
                            onTaskFinished();
                            runOnUiThread(this::refreshCurrentDir);
                            return;
                        }
                        appendLog("📦 严格比对：检出 " + n + " 个变化文件（快照模式，忽略 mtime 抖动）");
                        cmd.add("@" + changedList.getAbsolutePath());
                    } else {
                        appendLog("📦 严格比对：暂无快照 → 本次全量，完成后开始记账");
                    }
                }
                if (cmd.size() == 4) cmd.add(dir.getAbsolutePath() + File.separator + "*");
                ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
                pb.directory(changedList != null ? dir : dir.getParentFile());
                Process p = pb.start();
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) {
                    String t = line.trim();
                    if (t.isEmpty()) continue;
                    // 只把关键行打进日志（文件清单太吵）
                    if (t.startsWith("Add") || t.startsWith("Update") || t.startsWith("Skip")
                        || t.startsWith("New") || t.startsWith("Read") || t.startsWith("Writing")
                        || t.contains("%") || t.startsWith("Everything is Ok") || t.startsWith("ERROR")
                        || t.startsWith("Cannot")) {
                        appendLog("  [7z] " + t);
                    }
                    if (Thread.currentThread().isInterrupted()) { p.destroyForcibly(); return; }
                }
                exit = p.waitFor();
            } catch (Throwable e) {
                appendLog("❌ 备份异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            final int code = exit;
            boolean ok = code == 0 && target.isFile();
            if (ok) {
                // v1.47.10: 备份成功后记快照账（严格/普通模式都记，下次严格比对有据可依）
                try { writePiglist(dir, piglistOf(target)); } catch (Throwable te) {
                    appendLog("⚠ 快照写入失败: " + te.getMessage());
                }
                // 备份完走现成的自动完整性校验
                com.pigpress.core.engine.ArchiveVerifier.Result vr =
                    com.pigpress.core.engine.ArchiveVerifier.verify(target);
                appendLog((vr.ok ? "✅ 备份完成 + 完整性校验通过" : "⚠ 备份完成但校验未过: " + vr.detail)
                    + " → " + target.getAbsolutePath());
            } else {
                appendLog("❌ 备份失败 (退出码 " + code + ")");
            }
            if (changedList != null) changedList.delete();
            onTaskFinished();
            runOnUiThread(this::refreshCurrentDir);
        }, "pig-incbak").start();
    }

    /** v1.47.9: WIM 解包 — wimlib apply（.wim → 目标文件夹） */
    private void showWimApply(File wim) {
        String defDir = wim.getName().replaceAll("(?i)\\.wim$", "") + "_extracted";
        android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setText(defDir);
        new AlertDialog.Builder(this)
            .setTitle("📀 WIM 解包 — " + wim.getName())
            .setMessage("wimlib apply：完整解出镜像内容到当前目录下的文件夹。")
            .setView(et)
            .setPositiveButton("解包", (d, w) -> {
                String name = et.getText().toString().trim();
                if (name.isEmpty()) { Toast.makeText(this, "文件夹名为空", Toast.LENGTH_SHORT).show(); return; }
                File out = new File(wim.getParentFile(), name);
                runToolBg(new String[]{
                    com.pigpress.core.engine.NativeTools.tool("wim"), "apply",
                    wim.getAbsolutePath(), out.getAbsolutePath()},
                    wim.getParentFile(), "WIM 解包", true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /**
     * v1.47.9: PAR2 恢复卷创建 — 冗余百分比可调（默认 10%）。
     * par2 c -rN -n1 <base>.par2 <target>（目录加 -R 递归）。
     */
    private void showPar2Create(File target) {
        // v1.47.13: 按骇爪情报单 20261007-11 落地——预设档位替代手填百分比，
        // 大文件用 -s 定块（别加大 -b），-t 线程数保守给核数一半（大小核混合别吃满）
        float dens = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(18 * dens);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(new android.widget.TextView(this) {{
            setText("生成 .par2 恢复卷组（同目录），文件日后损坏可用它修复。按内容选档：");
        }});
        android.widget.RadioGroup rg = new android.widget.RadioGroup(this);
        String[] opts = {
            "📄 文档 — 5% 冗余",
            "🖼 照片 — 10% 冗余（推荐）",
            "🎬 视频/大文件 — 冗余固定 1GB",
            "✏ 自定义冗余 %"
        };
        final int[] mode = {1};
        final android.widget.EditText etCustom = new android.widget.EditText(this);
        etCustom.setSingleLine(true);
        etCustom.setHint("1-90，默认 10");
        etCustom.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etCustom.setVisibility(android.view.View.GONE);
        for (int i = 0; i < opts.length; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(this);
            rb.setText(opts[i]);
            final int idx = i;
            rb.setOnClickListener(x -> { mode[0] = idx; etCustom.setVisibility(idx == 3 ? android.view.View.VISIBLE : android.view.View.GONE); });
            rg.addView(rb);
            if (i == 1) rb.setChecked(true);
        }
        box.addView(rg); box.addView(etCustom);
        new AlertDialog.Builder(this)
            .setTitle("🛡 PAR2 恢复卷 — " + target.getName())
            .setView(box)
            .setPositiveButton("创建", (d, w) -> {
                int r = 10;
                boolean bySize = false;
                if (mode[0] == 0) r = 5;
                else if (mode[0] == 1) r = 10;
                else if (mode[0] == 2) bySize = true;
                else {
                    try { r = Integer.parseInt(etCustom.getText().toString().trim()); } catch (Exception e) { r = 10; }
                    if (r < 1) r = 1; if (r > 90) r = 90;
                }
                File base = new File(target.getParentFile(), target.getName() + ".par2");
                List<String> cmd = new ArrayList<>(java.util.Arrays.asList(
                    com.pigpress.core.engine.NativeTools.tool("par2"), "c", "-n1",
                    "-y", base.getAbsolutePath()));
                if (bySize) cmd.add(2, "-r1g");
                else cmd.add(2, "-r" + r);
                // 调参（情报单①）：大文件用 -s 262144 定块（1GB≈4096 块）；小文件集保持默认 -b 2000
                long total;
                if (target.isDirectory()) {
                    total = 0;
                    java.util.Deque<File> st = new java.util.ArrayDeque<>(); st.push(target);
                    while (!st.isEmpty()) { File f = st.pop(); File[] ks = f.listFiles(); if (ks == null) continue;
                        for (File k : ks) { if (k.isDirectory()) st.push(k); else total += k.length(); } }
                } else total = target.length();
                if (total > 256L * 1024 * 1024) cmd.add("-s262144");
                // -t 线程：保守 = 可用核数一半（大小核混合机满核反而拖慢 RS）
                int cores = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
                cmd.add("-t" + cores);
                if (target.isDirectory()) cmd.add("-R");
                cmd.add(target.getAbsolutePath());
                runToolBg(cmd.toArray(new String[0]), target.getParentFile(),
                    "PAR2 创建 (" + (bySize ? "r1g" : "r" + r) + ")", true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** v1.47.9: WIM 打包 — wimlib capture（目录 → .wim） */
    private void showWimCapture(File dir) {
        String defName = dir.getName() + ".wim";
        android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setText(defName);
        new AlertDialog.Builder(this)
            .setTitle("📀 WIM 打包 — " + dir.getName())
            .setMessage("用 wimlib capture 生成 .wim 镜像（同目录）。\n比 7z 强在：单实例存储（相同文件只存一份）、可挂载。")
            .setView(et)
            .setPositiveButton("开始", (d, w) -> {
                String name = et.getText().toString().trim();
                if (name.isEmpty()) { Toast.makeText(this, "文件名为空", Toast.LENGTH_SHORT).show(); return; }
                if (!name.toLowerCase().endsWith(".wim")) name += ".wim";
                File out = new File(dir.getParentFile(), name);
                if (out.getAbsolutePath().startsWith(dir.getAbsolutePath() + File.separator)) {
                    Toast.makeText(this, "WIM 不能放在被打包的文件夹里", Toast.LENGTH_LONG).show();
                    return;
                }
                runToolBg(new String[]{
                    com.pigpress.core.engine.NativeTools.tool("wim"), "capture",
                    dir.getAbsolutePath(), out.getAbsolutePath(), dir.getName()},
                    dir.getParentFile(), "WIM 打包", true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** v1.47.9: 通用后台 CLI 工具执行器 — 输出尾部进日志，结束 Toast */
    private void runToolBg(String[] cmd, File workDir, String tag) {
        runToolBg(cmd, workDir, tag, false);
    }

    private void runToolBg(String[] cmd, File workDir, String tag, boolean refreshOnDone) {
        // v1.47.10: 进任务队列，通知栏可见，进度实时解析（par2/7zz 的 % 行）
        com.pigpress.core.CompressTaskService.ensure(this);
        String detail = cmd.length > 0 ? new java.io.File(cmd[cmd.length - 1]).getName() : "";
        com.pigpress.core.model.TaskQueue.get().submit(tag, detail, task -> {
            int exit = -1;
            StringBuilder tail = new StringBuilder();
            java.util.Deque<String> dq = new java.util.ArrayDeque<>();
            int lastLoggedPct = -15;
            try {
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                java.io.InputStream in = p.getInputStream();
                StringBuilder line = new StringBuilder();
                int c;
                while ((c = in.read()) != -1) { // 逐字符读：par2 用 \r 刷进度，readLine 看不见
                    if (c == '\n' || c == '\r') {
                        String t = line.toString().trim();
                        line.setLength(0);
                        if (t.isEmpty()) continue;
                        dq.addLast(t);
                        if (dq.size() > 14) dq.pollFirst();
                        java.util.regex.Matcher m = PCT_PATTERN.matcher(t);
                        if (m.find()) {
                            int pct = Math.max(0, Math.min(100, (int) Double.parseDouble(m.group(1))));
                            task.percent = pct;
                            task.phase = t.length() > 90 ? t.substring(0, 90) : t;
                            if (pct - lastLoggedPct >= 15) { // 日志只留里程碑，别刷屏
                                lastLoggedPct = pct;
                                appendLog("🛠 " + tag + " " + pct + "%");
                            }
                        }
                    } else {
                        line.append((char) c);
                    }
                }
                exit = p.waitFor();
                for (String t : dq) tail.append(t).append('\n');
            } catch (Throwable e) {
                tail.append(e.getClass().getSimpleName()).append(": ").append(e.getMessage());
            }
            final int code = exit;
            final String out = tail.toString();
            final boolean ok = code == 0;
            appendLog("🛠 " + tag + (ok ? " 完成 ✅" : " 失败 ❌ (退出码 " + code + ")") + "\n" + out);
            if (!ok) task.fail();
            if (refreshOnDone) runOnUiThread(this::refreshCurrentDir);
        });
    }
    private static final java.util.regex.Pattern PCT_PATTERN =
        java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)%");

    /**
     * v1.47.7: 解压失败统一工具盘 — 失败即弹，按格式给上下文选项：
     * .lz → lziprecover 修复；音视频封装 → 通用修复器；一律附"重试解压"；
     * RAR 分卷附 .rev 冗余线索（重建本身在解压日志里已自动跑过）。
     */
    private void showDamageDialog(File f, String err) {
        String ln = f.getName().toLowerCase();
        List<String> opts = new ArrayList<>();
        List<Runnable> hs = new ArrayList<>();

        if (ln.endsWith(".lz")) {
            opts.add("修复 .lz 🩹（输出 _fixed.lz）");
            hs.add(() -> showLzRepair(new com.pigpress.core.ui.FileItem(f)));
        }
        if (ln.endsWith(".opus") || ln.endsWith(".ogg") || ln.endsWith(".oga")) {
            opts.add("修复 Ogg/Opus 🩹");
            hs.add(() -> showOggRepair(new com.pigpress.core.ui.FileItem(f)));
        }

        StringBuilder hint = new StringBuilder();
        if (ln.endsWith(".rar")) {
            File dir = f.getParentFile();
            if (dir != null && dir.isDirectory()) {
                File[] sib = dir.listFiles();
                if (sib != null) {
                    int revs = 0;
                    for (File s : sib) if (s.getName().toLowerCase().endsWith(".rev")) revs++;
                    if (revs > 0) hint.append("\n\n同目录有 ").append(revs)
                        .append(" 个 .rev 恢复卷——缺失分卷已在解压时自动重建（见日志）；")
                        .append("仍失败请核对分卷是否齐全。");
                }
            }
        } else if (ln.matches(".*\\.\\d{3}$") || ln.toLowerCase().endsWith(".zip")) {
            hint.append("\n\n分卷类压缩包需要整套装齐（同目录所有卷），缺卷会失败。");
        }

        opts.add("重试解压 🔁");
        hs.add(() -> {
            com.pigpress.core.ui.FileItem it = new com.pigpress.core.ui.FileItem(f);
            extractArchiveDirect(it, null, null, false);
        });

        new AlertDialog.Builder(this)
            .setTitle("🩹 解压遇到问题")
            .setMessage(err + hint)
            .setItems(opts.toArray(new String[0]), (d, which) -> {
                if (which >= 0 && which < hs.size()) hs.get(which).run();
            })
            .setNegativeButton("知道了", null)
            .show();
    }

    private void showLzRepair(FileItem item) {
        File src = item.getFile();
        File dst = new File(src.getParentFile(), src.getName().replaceAll("(?i)\\.lz$", "") + ".fixed.lz");
        appendLog("🩹 LZ 修复: " + src.getName());
        Toast.makeText(this, "修复中…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            File bin = new File(getApplicationInfo().nativeLibraryDir, "libpig_lziprecover.so");
            String msg;
            boolean ok = false;
            try {
                ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(),
                        "-B", "-v", "-f", "-o", dst.getAbsolutePath(), src.getAbsolutePath());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                StringBuilder out = new StringBuilder();
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) { out.append(line).append('\n'); if (out.length() > 4000) break; }
                int code = p.waitFor();
                ok = code == 0 && dst.isFile() && dst.length() > 0;
                msg = ok ? ("修复成功，输出: " + dst.getName()) :
                        ("修复失败 (退出码 " + code + ")\n" + out.toString().trim());
            } catch (Throwable t) {
                msg = "修复异常: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            final boolean fok = ok; final String fmsg = msg;
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("🩹 " + src.getName())
                    .setMessage(fmsg)
                    .setPositiveButton("好的", null)
                    .show());
            appendLog("🩹 LZ 修复" + (fok ? "完成: " + dst.getName() : "失败: " + fmsg));
        });
    }

    /**
     * v1.47.8: 流式压缩单条目真实大小探测。
     * gzip → 文件尾 4 字节 ISIZE（零成本精确值）；
     * 其余 → 7zz l -slt 解析 "Size ="（7z 引擎认识 xz/gz/bz2/zst/lzma/z 等）；
     * 都不行返回 -1（UI 显示"—"）。
     */
    private static long probeStreamSize(File f) {
        try {
            String ln = f.getName().toLowerCase();
            // dev221: xz 流尾秒读——footer 的 Index 记录里存着未压缩大小，免解流
            if (ln.endsWith(".xz") && f.length() >= 24) {
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                    byte[] tail = new byte[12];
                    raf.seek(f.length() - 12); raf.readFully(tail);
                    long backward = (tail[4] & 0xFFL) | (tail[5] & 0xFFL) << 8
                        | (tail[6] & 0xFFL) << 16 | (tail[7] & 0xFFL) << 24;
                    long indexSize = (backward + 1) * 4;
                    long indexStart = f.length() - 12 - indexSize;
                    if (indexStart >= 0 && indexSize >= 16) {
                        byte[] idx = new byte[(int) Math.min(indexSize, 1024)];
                        raf.seek(indexStart); raf.readFully(idx);
                        if ((idx[0] & 0xFF) == 0x00) {          // Index 指示符
                            long uSize = (long)(idx[8] & 0xFF) << 24 | (idx[9] & 0xFF) << 16
                                | (idx[10] & 0xFF) << 8 | (idx[11] & 0xFF);
                            if (uSize > 0) return uSize;         // 单块记录=秒出
                        }
                    }
                }
            }
            // dev221: zstd 帧头秒读——FCS 字段直接给未压缩大小
            if (ln.endsWith(".zst") && f.length() >= 18) {
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                    byte[] hd = new byte[18];
                    raf.readFully(hd);
                    if ((hd[0]&0xFF)==0x28 && (hd[1]&0xFF)==0xB5 && (hd[2]&0xFF)==0x2F && (hd[3]&0xFF)==0xFD) {
                        int fhd = hd[4] & 0xFF;
                        boolean single = (fhd >> 5 & 1) == 1;
                        int code = fhd >> 6 & 3;
                        int fcsLen = code == 0 ? (single ? 1 : 0) : (code == 1 ? 2 : (code == 2 ? 4 : 8));
                        if (fcsLen > 0 && 5 + fcsLen <= hd.length) {
                            long v = 0;
                            for (int i = 0; i < fcsLen; i++) v |= (long)(hd[5+i] & 0xFF) << (8*i);
                            if (v > 0) return v;
                        }
                    }
                }
            }
            if ((ln.endsWith(".gz") || ln.endsWith(".tgz")) && f.length() >= 4) {
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                    raf.seek(f.length() - 4);
                    long isize = (raf.read() & 0xFFL) | (raf.read() & 0xFFL) << 8
                        | (raf.read() & 0xFFL) << 16 | (raf.read() & 0xFFL) << 24;
                    if (isize >= 0) return isize; // 无符号 32 位
                }
            }
            if (com.pigpress.core.engine.NativeTools.available("7zz")) {
                List<String> cmd = java.util.Arrays.asList(
                    com.pigpress.core.engine.NativeTools.tool("7zz"), "l", "-slt", f.getAbsolutePath());
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("Size =")) {
                        p.waitFor();
                        return Long.parseLong(line.substring(6).trim());
                    }
                }
                p.waitFor();
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static String humanSize(long n) {
        if (n < 0) return "—"; // v1.47.8: 流式格式大小未知显示"—"，不再见鬼的"-1 B"
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", n / 1048576.0);
        return String.format(Locale.US, "%.2f GB", n / 1073741824.0);
    }

    private void confirmDelete(List<FileItem> items) {
        new AlertDialog.Builder(this)
            .setTitle("确认删除")
            .setMessage("确定要删除 " + items.size() + " 个文件/文件夹吗？此操作不可撤销。")
            .setPositiveButton("删除", (d, w) -> {
                executor.execute(() -> {
                    for (FileItem item : items) {
                        deleteRecursive(item.getFile());
                        appendLog("删除: " + item.getName());
                    }
                    appendLog("删除完成");
                    runOnUiThread(() -> {
                        exitSelectionMode();
                        refreshCurrentDir();
                    });
                });
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void enterDirectory(FileItem item, FileAdapter adapter) {
        if (viewMode == ViewMode.MT_MANAGER) {
            if (adapter == adapterLeft) {
                dirLeft = item.getFile();
                loadDualPaneLeft();
            } else {
                dirRight = item.getFile();
                loadDualPaneRight();
            }
        } else {
            loadDirectory(item.getFile());
        }
    }

    /** v1.47.41: 图片载体格式——点击优先看图，不进压缩包路由 */
    private boolean isImagePayload(String name) {
        String l = name.toLowerCase();
        return l.endsWith(".jxl") || l.endsWith(".avif");
    }

    /** dev257: 改名文件魔数兜底——后缀不可信时 sniffer 说了算；true = 魔数明确是压缩格式 */
    private boolean sniffedArchive(File f) {
        try {
            FormatSniffer.Result r = FormatSniffer.sniffFile(f);
            String ext = r.handlerExt;
            return ext != null && detectFormat(ext) != null;
        } catch (Throwable t) { return false; }
    }

    // ===== dev259: 加密音频识别（合规边界：仅识别展示，不解密） =====

    private static final String[] ENC_AUDIO_EXT = {
            ".ncm",
            ".qmc0", ".qmc1", ".qmc2", ".qmc3", ".qmcogg", ".qmcflac",
            ".mflac", ".mflac0", ".mflac1",
            ".kgm", ".kgma", ".kma", ".vpr", ".mgg", ".mgg0", ".mgg1", ".mggl", ".mg3d",
            ".kwm", ".bkcmp3", ".bkcflac", ".tkm"
    };

    private boolean isEncryptedAudio(File f) {
        String n = f.getName().toLowerCase();
        for (String e : ENC_AUDIO_EXT) if (n.endsWith(e)) return true;
        // 改名兜底：NCM 魔数 CTEN（微信偷改后缀场景，后缀不可信）
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            byte[] h = new byte[4];
            if (raf.read(h) == 4) return h[0] == 'C' && h[1] == 'T' && h[2] == 'E' && h[3] == 'N';
        } catch (Throwable ignored) {}
        return false;
    }

    private String encAudioPlatform(File f) {
        String n = f.getName().toLowerCase();
        if (n.endsWith(".ncm")) return "网易云音乐";
        if (n.endsWith(".kgm") || n.endsWith(".kgma") || n.endsWith(".kma") || n.endsWith(".vpr")
                || n.endsWith(".mgg") || n.endsWith(".mgg0") || n.endsWith(".mgg1") || n.endsWith(".mggl")
                || n.endsWith(".mg3d")) return "酷狗音乐";
        if (n.endsWith(".kwm") || n.endsWith(".bkcmp3") || n.endsWith(".bkcflac")) return "酷我音乐";
        if (n.endsWith(".qmc0") || n.endsWith(".qmc1") || n.endsWith(".qmc2") || n.endsWith(".qmc3")
                || n.endsWith(".qmcogg") || n.endsWith(".qmcflac")
                || n.endsWith(".mflac") || n.endsWith(".mflac0") || n.endsWith(".mflac1")) return "QQ音乐";
        if (n.endsWith(".tkm")) return "音乐平台（腾讯系）";
        // 无后缀特征 → NCM 魔数兜底认出的改名文件
        return "网易云音乐（按魔数识别，后缀被改）";
    }

    private void showEncAudioInfo(FileItem item) {
        File f = item.getFile();
        String plat = encAudioPlatform(f);
        new AlertDialog.Builder(this)
                .setTitle("🔐 加密音频 — " + plat)
                .setMessage(f.getName()
                        + "\n\n这是 " + plat + " 的 DRM 加密音频。音乐 App 会员到期后，这类文件无法直接播放。"
                        + "\n\nPigPress 出于合规考虑仅提供格式识别，不提供解密功能。"
                        + "\n格式转换请使用专门的解锁工具。")
                .setPositiveButton("知道了", null)
                .show();
    }

    // ===== dev260: 微信语音（SILK）转 WAV —— 合法格式转换（SILK 是 Skype 开源编码器，非 DRM） =====

    /** 判定 SILK 语音：魔数 #!SILK_V3（标准）或 \x02#!SILK_V3（微信版），后缀不可信（微信存成 .amr 假后缀） */
    private boolean isSilkVoice(File f) {
        String n = f.getName().toLowerCase();
        // 快路径：常见真 silk 后缀直接认；.amr 假后缀和未知后缀走魔数
        boolean needMagic = n.endsWith(".silk") || n.endsWith(".slk") || n.endsWith(".amr")
                || !(n.endsWith(".wav") || n.endsWith(".mp3") || n.endsWith(".flac") || n.endsWith(".ogg")
                || n.endsWith(".m4a") || n.endsWith(".aac") || n.endsWith(".opus"));
        if (!needMagic) return false;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            byte[] h = new byte[10];
            int got = raf.read(h);
            if (got < 9) return false;
            int off = (h[0] == 0x02) ? 1 : 0;
            if (got < off + 9) return false;
            return h[off] == '#' && h[off + 1] == '!' && h[off + 2] == 'S' && h[off + 3] == 'I'
                    && h[off + 4] == 'L' && h[off + 5] == 'K' && h[off + 6] == '_'
                    && h[off + 7] == 'V' && h[off + 8] == '3';
        } catch (Throwable t) { return false; }
    }

    private void showSilkConvertDialog(FileItem item) {
        File f = item.getFile();
        String outName = f.getName();
        for (String suf : new String[]{".silk", ".slk", ".amr"}) {
            if (outName.toLowerCase().endsWith(suf)) { outName = outName.substring(0, outName.length() - suf.length()); break; }
        }
        final String base = outName + "_decoded.wav";
        new AlertDialog.Builder(this)
                .setTitle("🎙 微信语音（SILK）")
                .setMessage(f.getName()
                        + "\n\n这是微信语音消息文件（SILK v3 编码，微信存成假 .amr 后缀，只有微信自己能放）。"
                        + "\n\n「直接播放」= 解码进缓存立即出声，不落盘到文件目录。"
                        + "\n「转换」= 解码为标准 WAV（24kHz 单声道），生成在同级目录，任何播放器都能放。"
                        + "\n\n（SILK 是开源编码格式，转换自己的语音属于合法格式转换）")
                .setNeutralButton("▶ 直接播放", (d, w) -> playSilkDirect(f))
                .setNegativeButton("取消", null)
                .setPositiveButton("转换", (d, w) -> convertSilkToWav(f, base))
                .show();
    }

    /** dev292n: SILK 点开直接播放——后台解码到 cache wav 后交给内置播放器，不污染文件目录 */
    private void playSilkDirect(File src) {
        final android.app.ProgressDialog wd = waitDialog("解码 SILK …");
        executor.execute(() -> {
            File wav = null; File tmpCopy = null;
            try {
                // 微信版 \x02 前缀防御（同 convertSilkToWav 逻辑）
                File workSrc = src;
                try (java.io.FileInputStream fis = new java.io.FileInputStream(src)) {
                    byte[] h10 = new byte[10];
                    int hg = fis.read(h10);
                    if (hg == 10 && h10[0] == 0x02 && h10[1] == '#' && h10[2] == '!' && h10[3] == 'S') {
                        tmpCopy = new File(getCacheDir(), "silk_strip_" + System.currentTimeMillis() + ".silk");
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmpCopy)) {
                            fos.write(h10, 1, 9);
                            byte[] buf = new byte[65536]; int r;
                            while ((r = fis.read(buf)) > 0) fos.write(buf, 0, r);
                        }
                        workSrc = tmpCopy;
                    }
                }
                String cli = new File(getApplicationInfo().nativeLibraryDir, "libpig_silk.so").getAbsolutePath();
                File pcm = new File(getCacheDir(), "silk_" + System.currentTimeMillis() + ".pcm");
                Process p = new ProcessBuilder(cli, workSrc.getAbsolutePath(), pcm.getAbsolutePath(),
                        "-Fs_API", "24000", "-quiet").redirectErrorStream(true).start();
                StringBuilder msg = new StringBuilder();
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()))) { String l; while ((l = br.readLine()) != null) msg.append(l).append('\n'); }
                int code = p.waitFor();
                try { com.pigpress.core.LogSession.write("[SILK] play exit=" + code + " pcmLen=" + (pcm.isFile() ? pcm.length() : -1)
                        + " out=" + (msg.length() > 200 ? msg.substring(0, 200) : msg)); } catch (Throwable ignored) {}
                if (code != 0 || !pcm.isFile() || pcm.length() == 0) {
                    pcm.delete();
                    throw new IllegalStateException("exit " + code + (msg.length() > 0 ? " " + msg.toString().trim() : ""));
                }
                long pcmLen = pcm.length();
                java.io.ByteArrayOutputStream h = new java.io.ByteArrayOutputStream(44);
                h.write('R'); h.write('I'); h.write('F'); h.write('F');
                writeLeInt(h, 36 + (int) pcmLen);
                h.write('W'); h.write('A'); h.write('V'); h.write('E');
                h.write('f'); h.write('m'); h.write('t'); h.write(' ');
                writeLeInt(h, 16);
                writeLeShort(h, 1); writeLeShort(h, 1);
                writeLeInt(h, 24000); writeLeInt(h, 48000);
                writeLeShort(h, 2); writeLeShort(h, 16);
                h.write('d'); h.write('a'); h.write('t'); h.write('a');
                writeLeInt(h, (int) pcmLen);
                wav = new File(getCacheDir(), "silk_play_" + System.currentTimeMillis() + ".wav");
                try (java.io.OutputStream os = new java.io.FileOutputStream(wav)) {
                    os.write(h.toByteArray());
                    try (java.io.FileInputStream in = new java.io.FileInputStream(pcm)) {
                        byte[] buf = new byte[65536]; int r;
                        while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                    }
                }
                pcm.delete();
                final File out = wav;
                runOnUiThread(() -> {
                    wd.dismiss();
                    try {
                        startActivity(new android.content.Intent(this, com.pigpress.core.viewer.AudioPlayerActivity.class)
                                .putExtra("path", out.getAbsolutePath()));
                    } catch (Throwable t) {
                        Toast.makeText(this, "播放器启动失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Throwable t) {
                if (wav != null) wav.delete();
                runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this,
                        "直接播放失败: " + t.getMessage() + "\n可试试「转换」导出", Toast.LENGTH_LONG).show(); });
            } finally {
                if (tmpCopy != null && tmpCopy.exists()) tmpCopy.delete();
            }
        });
    }

    private void convertSilkToWav(File src, String outName) {
        File out = new File(src.getParentFile(), outName);
        final android.app.ProgressDialog wd = waitDialog("解码 SILK → " + outName + " …");
        executor.execute(() -> {
            File workSrc = src; File tmpCopy = null;
            try {
                // dev292i: 微信版 SILK 带一个 \x02 前缀字节（#!SILK_V3 之前），标准解码器读头直接 SIGABRT(exit 134)——先剥前缀
                // dev292j: 全链诊断埋点——文件头 hex/剥离动作/exit code/解码器输出 全写 LogSession
                StringBuilder slog = new StringBuilder("[SILK] ").append(src.getName()).append(" size=").append(src.length());
                String headHex = "";
                boolean stripped = false;
                try (java.io.FileInputStream fis = new java.io.FileInputStream(src)) {
                    byte[] h10 = new byte[10];
                    int hg = fis.read(h10);
                    for (int i = 0; i < hg; i++) headHex += String.format("%02X ", h10[i]);
                    if (hg == 10 && h10[0] == 0x02 && h10[1] == '#' && h10[2] == '!' && h10[3] == 'S') {
                        tmpCopy = new File(getCacheDir(), "silk_strip_" + System.currentTimeMillis() + ".silk");
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmpCopy)) {
                            byte[] buf = new byte[65536]; int r;
                            fos.write(h10, 1, 9);   // 跳过首字节
                            while ((r = fis.read(buf)) > 0) fos.write(buf, 0, r);
                        }
                        workSrc = tmpCopy;
                        stripped = true;
                    }
                }
                slog.append(" head=[").append(headHex.trim()).append("] stripped=").append(stripped);
                try { com.pigpress.core.LogSession.write(slog.toString()); } catch (Throwable ignored) {}
                // CLI 解码器藏在 jniLibs（伪装成 libpig_silk.so），nativeLibraryDir 天然可执行
                String cli = new File(getApplicationInfo().nativeLibraryDir, "libpig_silk.so").getAbsolutePath();
                File pcm = new File(getCacheDir(), "silk_" + System.currentTimeMillis() + ".pcm");
                Process p = new ProcessBuilder(cli, workSrc.getAbsolutePath(), pcm.getAbsolutePath(),
                        "-Fs_API", "24000", "-quiet")
                        .redirectErrorStream(true).start();
                String msg = "";
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()))) { String l; while ((l = br.readLine()) != null) msg += l + "\n"; }
                int code = p.waitFor();
                try { com.pigpress.core.LogSession.write("[SILK] exit=" + code + " pcmLen=" + (pcm.isFile() ? pcm.length() : -1)
                        + " out=" + (msg.length() > 200 ? msg.substring(0, 200) : msg)); } catch (Throwable ignored) {}
                if (code != 0 || !pcm.isFile() || pcm.length() == 0) {
                    if (tmpCopy != null) tmpCopy.delete();
                    pcm.delete();
                    final String m = msg;
                    runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this,
                            "解码失败 (exit " + code + ")\n" + (m.length() > 300 ? m.substring(0, 300) : m), Toast.LENGTH_LONG).show(); });
                    return;
                }
                // PCM 16bit 单声道 → 包 WAV 头（WAV 头是 little-endian，手写 LE）
                long pcmLen = pcm.length();
                long dataLen = pcmLen;
                java.io.ByteArrayOutputStream h = new java.io.ByteArrayOutputStream(44);
                h.write('R'); h.write('I'); h.write('F'); h.write('F');
                writeLeInt(h, 36 + (int) dataLen);
                h.write('W'); h.write('A'); h.write('V'); h.write('E');
                h.write('f'); h.write('m'); h.write('t'); h.write(' ');
                writeLeInt(h, 16);
                writeLeShort(h, 1);       // PCM
                writeLeShort(h, 1);       // 单声道
                writeLeInt(h, 24000);     // 采样率
                writeLeInt(h, 48000);     // 字节率 = 24000 × 2
                writeLeShort(h, 2);       // 块对齐
                writeLeShort(h, 16);      // 位深
                h.write('d'); h.write('a'); h.write('t'); h.write('a');
                writeLeInt(h, (int) dataLen);
                try (java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                    os.write(h.toByteArray());
                    try (java.io.FileInputStream in = new java.io.FileInputStream(pcm)) {
                        byte[] buf = new byte[65536]; int r;
                        while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                    }
                }
                pcm.delete();
                if (tmpCopy != null) tmpCopy.delete();
                final String logTail = msg.length() > 0 ? msg.trim() : "";
                runOnUiThread(() -> {
                    wd.dismiss();
                    Toast.makeText(this, "转换完成: " + outName
                            + " (" + humanSize(out.length()) + ")" + (logTail.length() > 0 ? "\n" + logTail : ""), Toast.LENGTH_LONG).show();
                    loadDirectory(currentDir);
                });
            } catch (Throwable t) {
                runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this, "转换失败: " + t.getMessage(), Toast.LENGTH_LONG).show(); });
            } finally {
                if (tmpCopy != null && tmpCopy.exists()) tmpCopy.delete();
            }
        });
    }

    // ===== dev263: 本地 m3u8（HLS）播放 —— 合规边界：纯本地分段拼接 =====
    // 播本地 m3u8 = 苹果公开标准的格式处理（绿）。不做：网络嗅探（灰）、AES-128 KEY 解密（=ncm 同款红线）

    private boolean isM3u8(File f) {
        String n = f.getName().toLowerCase();
        if (n.endsWith(".m3u8") || n.endsWith(".m3u")) return true;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            byte[] h = new byte[7];
            int got = raf.read(h);
            if (got < 7) return false;
            return h[0] == '#' && h[1] == 'E' && h[2] == 'X' && h[3] == 'T' && h[4] == 'M' && h[5] == '3' && h[6] == 'U';
        } catch (Throwable t) { return false; }
    }

    private void showM3u8Dialog(FileItem item) {
        File f = item.getFile();
        // 先解析索引：分段数/总时长/加密检测
        List<String> segs = new ArrayList<>();
        double duration = 0;
        boolean encrypted = false;
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("#EXTINF:")) {
                    try { duration += Double.parseDouble(line.substring(8).split(",")[0]); } catch (Throwable ig) {}
                } else if (line.startsWith("#EXT-X-KEY")) {
                    if (!line.contains("METHOD=NONE")) encrypted = true;
                } else if (!line.isEmpty() && !line.startsWith("#")) {
                    segs.add(line);
                }
            }
        } catch (Throwable t) {
            Toast.makeText(this, "索引读取失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        if (segs.isEmpty()) {
            Toast.makeText(this, "索引里没有分段（可能是纯网络流索引，PigPress 只支持本地播放）", Toast.LENGTH_LONG).show();
            return;
        }
        String msg = "HLS 流媒体索引（苹果公开标准格式）"
                + "\n\n分段: " + segs.size() + " 个"
                + "\n时长: 约 " + (int) (duration / 60) + " 分 " + (int) (duration % 60) + " 秒";
        if (encrypted) {
            msg += "\n\n⛔ 检测到 AES-128 加密分段——解密=规避技术措施（同 ncm 红线），PigPress 不支持。";
            new AlertDialog.Builder(this).setTitle("🎬 m3u8").setMessage(msg)
                    .setPositiveButton("知道了", null).show();
            return;
        }
        msg += "\n\n「播放」= 按索引顺序拼接本地分段为临时流并打开视频播放器。";
        new AlertDialog.Builder(this).setTitle("🎬 m3u8").setMessage(msg)
                .setNegativeButton("取消", null)
                .setPositiveButton("播放", (d, w) -> mergeAndPlayM3u8(f, segs))
                .show();
    }

    private void mergeAndPlayM3u8(File idx, List<String> segs) {
        final android.app.ProgressDialog wd = waitDialog("拼接 " + segs.size() + " 个分段…");
        executor.execute(() -> {
            try {
                File out = new File(getCacheDir(), "m3u8_" + System.currentTimeMillis() + ".ts");
                long bytes = 0;
                try (java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                    byte[] buf = new byte[262144];
                    for (int i = 0; i < segs.size(); i++) {
                        String seg = segs.get(i);
                        // 只接受本地相对分段——出现 http(s) 或 file:// 直接判为网络流拒绝（不做嗅探下载）
                        if (seg.startsWith("http:") || seg.startsWith("https:") || seg.startsWith("file:")) {
                            runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this,
                                    "分段是网络地址（" + seg.substring(0, Math.min(30, seg.length())) + "…）——PigPress 只支持纯本地播放", Toast.LENGTH_LONG).show(); });
                            out.delete();
                            return;
                        }
                        // URL 编码段名（%20 等）还原 + 去查询参数
                        String name = seg.contains("?") ? seg.substring(0, seg.indexOf('?')) : seg;
                        try { name = java.net.URLDecoder.decode(name, "UTF-8"); } catch (Throwable ig) {}
                        File segF = new File(idx.getParentFile(), name);
                        if (!segF.isFile()) {
                            final String missing = name;
                            runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this,
                                    "缺分段: " + missing + "\n（分段必须和索引同目录）", Toast.LENGTH_LONG).show(); });
                            out.delete();
                            return;
                        }
                        try (java.io.FileInputStream in = new java.io.FileInputStream(segF)) {
                            int r;
                            while ((r = in.read(buf)) > 0) { os.write(buf, 0, r); bytes += r; }
                        }
                        final int done = i + 1;
                        if (done % 20 == 0 || done == segs.size()) {
                            runOnUiThread(() -> wd.setMessage("拼接 " + done + " / " + segs.size()));
                        }
                    }
                }
                if (bytes == 0) { out.delete(); throw new IllegalStateException("拼接产物为空"); }
                final long merged = bytes;
                runOnUiThread(() -> {
                    wd.dismiss();
                    Toast.makeText(this, "已合成 (" + humanSize(merged) + ")，播放中…", Toast.LENGTH_SHORT).show();
                    try {
                        android.content.Intent v = new android.content.Intent(this, com.pigpress.core.viewer.VideoPlayerActivity.class);
                        v.putExtra("path", out.getAbsolutePath());
                        startActivity(v);
                    } catch (Throwable t) {
                        Toast.makeText(this, "播放器启动失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable t) {
                runOnUiThread(() -> { wd.dismiss(); Toast.makeText(this, "拼接失败: " + t.getMessage(), Toast.LENGTH_LONG).show(); });
            }
        });
    }

    private static void writeLeInt(java.io.ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF); out.write((v >> 8) & 0xFF); out.write((v >> 16) & 0xFF); out.write((v >> 24) & 0xFF);
    }
    private static void writeLeShort(java.io.ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF); out.write((v >> 8) & 0xFF);
    }

    private boolean isArchiveFile(String name) {
        String lower = name.toLowerCase();
        // v1.47.41: 图片载体格式永不算压缩包——jxl/avif 是单图容器，按压缩包开会挡住看图（短路，连算法包都不查）
        if (lower.endsWith(".jxl") || lower.endsWith(".avif")) return false;
        // 静态全集走格式注册表单一真源（dev211 白名单漂移案收编；加格式只改 FormatRegistry）
        if (com.pigpress.core.format.FormatRegistry.isArchive(name)) return true;
        // 外部算法包扩展名（运行时动态）
        try {
            for (com.pigpress.core.algo.PigpackManager.PackInfo p :
                    com.pigpress.core.algo.PigpackManager.listInstalled(
                            com.pigpress.core.algo.PigpackManager.context())) {
                if (("cli".equals(p.type) ? p.builtin : true) && p.extension != null && lower.endsWith(p.extension)) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    boolean isAudioFile(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".flac")
            || lower.endsWith(".aac") || lower.endsWith(".m4a") || lower.endsWith(".ogg")
            || lower.endsWith(".wma") || lower.endsWith(".amr") || lower.endsWith(".aiff")
            || lower.endsWith(".aif") || lower.endsWith(".dsf") || lower.endsWith(".dff")
            || lower.endsWith(".opus") || lower.endsWith(".ac3") || lower.endsWith(".mka")
            || lower.endsWith(".wv");
    }

    /** 真·无损源 — FLAC/WavPack 选项只对这些开放（有损源转无损壳只会变大） */
    boolean isLosslessAudio(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".wav") || lower.endsWith(".aiff") || lower.endsWith(".aif")
            || lower.endsWith(".dsf") || lower.endsWith(".dff");
    }

    boolean isVideoFile(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".avi")
            || lower.endsWith(".mov") || lower.endsWith(".webm") || lower.endsWith(".flv")
            || lower.endsWith(".wmv") || lower.endsWith(".m4v") || lower.endsWith(".3gp")
            || lower.endsWith(".ts") || lower.endsWith(".mpg") || lower.endsWith(".mpeg")
            || lower.endsWith(".vob") || lower.endsWith(".mts");
    }

    boolean isImageFile(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
            || lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".gif")
            || lower.endsWith(".tiff") || lower.endsWith(".tif") || lower.endsWith(".heic")
            || lower.endsWith(".heif");
    }

    /** 流式单文件格式 — 不支持目录/多文件打包 */
    private static boolean isSingleFileArchive(CompressFormat fmt) {
        switch (fmt) {
            case GZIP: case ZOPFLI: case BZIP2: case BZIP3: case XZ:
            case LZ4: case ZSTD: case ZPAQ: case CMIX: case LZMA: case PAQ8:
            case LZIP: case PCOMPRESS: case LZFSE: case BROTLI: case Z: case KANZI:
            case BSC: case LRZIP: case LZOP: case SNAPPY:
                return true;
            default:
                return false;
        }
    }

    /** 时长格式化: <60s 显示秒，否则 分:秒 */
    private static String fmtDuration(long ms) {
        if (ms < 0) return "";
        long totalSec = ms / 1000;
        if (totalSec < 60) return String.format(Locale.CHINA, "⏱ %.1f 秒", ms / 1000.0);
        return String.format(Locale.CHINA, "⏱ %d分%02d秒", totalSec / 60, totalSec % 60);
    }

    // ===== 解压 =====
    private void extractArchive(FileItem item) {
        showExtractDialog(item, null);
    }

    /** v1.36.0 MT 式解压对话框 —— 去向四选（当前目录/同名文件夹/对面窗口）+ 解压后删除源文件 */
    private void showExtractDialog(FileItem item, CompressFormat forceFmt) {
        File pkg = item.getFile();
        // v1.36.1 自诊断: 真机"对话框不弹"追凶（若此行不出现=入口未路由；异常则打进日志）
        appendLog("🔔 MT 解压对话框已触发: " + pkg.getName());
        try {
        String baseName = pkg.getName().replaceFirst("[.][^.]+$", "");
        File parent = pkg.getParentFile();
        String defExtract = settingsPrefs().getString("default_extract_dir", "");
        final File folderParent = defExtract.isEmpty() ? parent : new File(defExtract);
        float dens = getResources().getDisplayMetrics().density;

        // v1.47.3: 对齐 MT 管理器信息架构 — 单选（当前目录/文件夹+实时路径预览）+ 复选（另一窗口/删源）
        android.widget.RadioButton rbCur = new android.widget.RadioButton(this);
        rbCur.setText("解压到当前目录");
        rbCur.setChecked(true);
        android.widget.RadioButton rbFolder = new android.widget.RadioButton(this);
        rbFolder.setText("解压到文件夹...");
        android.widget.RadioGroup rg = new android.widget.RadioGroup(this);
        rg.addView(rbCur);
        rg.addView(rbFolder);

        android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setText(baseName);
        et.setSelection(0, et.getText().length());
        et.setVisibility(View.GONE); // 选"文件夹"才展开

        android.widget.TextView preview = new android.widget.TextView(this);
        preview.setTextSize(12);
        preview.setTextColor(getColor(R.color.text_accent));
        preview.setVisibility(View.GONE);
        Runnable updatePreview = () -> {
            String name = et.getText().toString().trim();
            preview.setText("→ " + new File(folderParent, name.isEmpty() ? baseName : name).getAbsolutePath()
                + " / " + pkg.getName());
        };
        et.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) { updatePreview.run(); }
            public void afterTextChanged(android.text.Editable s) {}
        });

        // 另一窗口：复选框形态（MT 同款）；单面板时置灰说明原因
        boolean dual = dualPaneView != null && dualPaneView.getVisibility() == View.VISIBLE;
        final File otherPane = dual ? (activePanel == 0 ? dirRight : dirLeft) : null;
        android.widget.CheckBox cbOther = new android.widget.CheckBox(this);
        cbOther.setTextSize(14);
        if (dual && otherPane != null) {
            cbOther.setText("解压到另一窗口路径（" + otherPane.getName() + "）");
        } else {
            cbOther.setText("解压到另一窗口路径（单面板模式不可用）");
            cbOther.setEnabled(false);
        }

        android.widget.CheckBox cbDel = new android.widget.CheckBox(this);
        cbDel.setText("解压后删除源文件");
        cbDel.setTextSize(14);

        rg.setOnCheckedChangeListener((g, id) -> {
            boolean folder = id == rbFolder.getId();
            et.setVisibility(folder ? View.VISIBLE : View.GONE);
            preview.setVisibility(folder ? View.VISIBLE : View.GONE);
            if (folder) { updatePreview.run(); et.requestFocus(); }
        });

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (18 * dens);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(rg);
        box.addView(et);
        box.addView(preview);
        box.addView(cbOther);
        box.addView(cbDel);

        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("解压")
            .setMessage(pkg.getName())
            .setView(box)
            .setPositiveButton("确定", (d, w) -> {
                // 去向优先级：另一窗口 > 单选（MT 同款语义）
                if (cbOther.isChecked() && otherPane != null) {
                    extractArchiveDirect(item, forceFmt, otherPane, cbDel.isChecked());
                    return;
                }
                if (rbCur.isChecked()) {
                    extractArchiveDirect(item, forceFmt, parent, cbDel.isChecked());
                    return;
                }
                String name = et.getText().toString().trim();
                if (name.isEmpty()) { Toast.makeText(this, "文件夹名为空", Toast.LENGTH_SHORT).show(); return; }
                extractArchiveDirect(item, forceFmt, new File(folderParent, name), cbDel.isChecked());
            })
            .setNegativeButton("取消", null)
            .create();
        dlg.show();
        appendLog("🔔 对话框已 show()");
        } catch (Throwable e) {
            appendLog("❌ 对话框异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 把压缩产物切分为 7-Zip 式分卷: xxx.zip → xxx.zip.001 / .002 / ...
     * 切分成功后删除原文件。每个卷恰好 volSize 字节（末卷除外）。
     */
    private void splitToVolumes(File src, long volSize) {
        long len = src.length();
        String name = src.getName();
        if (len <= volSize) {
            appendLog("📚 分卷: 产物小于单卷容量，跳过切分");
            return;
        }
        try {
            java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(src));
            byte[] buf = new byte[1 << 20];
            int idx = 1;
            boolean eof = false;
            while (!eof) {
                File vol = new File(src.getParentFile(),
                    name + String.format(Locale.US, ".%03d", idx));
                java.io.OutputStream out = new java.io.BufferedOutputStream(new java.io.FileOutputStream(vol));
                long left = volSize;
                try {
                    while (left > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) { eof = true; break; }
                        out.write(buf, 0, n);
                        left -= n;
                    }
                } finally { out.close(); }
                if (left == volSize) { vol.delete(); break; } // EOF 且本卷无数据 → 删除空卷
                appendLog(String.format(Locale.US, "  📦 %s.%03d — %,d 字节", name, idx, volSize - left));
                idx++;
            }
            in.close();
            long count = idx - 1;
            src.delete();
            appendLog("📚 分卷完成: " + name + " → " + count + " 卷 (每卷 " +
                (volSize >= (1 << 20) ? (volSize >> 20) + " MB" : (volSize >> 10) + " KB") + ")");
        } catch (Exception e) {
            appendLog("❌ 分卷失败: " + e.getMessage() + "（保留原始整包）");
        }
    }

    /** forceFmt 非空时跳过扩展名路由（格式嗅探后强制用识别出的引擎解压） */
    /** 嗅探详情入口 —— 同样走 MT 式对话框 */
    private void extractArchive(FileItem item, CompressFormat forceFmt) {
        showExtractDialog(item, forceFmt);
    }

    /**
     * v1.44.0: RAR 分卷入口约定 — 官方规范必须从首卷解压。
     * partN.rar (N>1) / .rNN (NN>00) 自动跳到首卷；缺首卷 / .rev 恢复卷直接报错拒绝。
     * @return 实际应解压的文件；null = 已报错，终止
     */
    private File resolveRarFirstVolume(File f) {
        String nm = f.getName();
        File dir = f.getParentFile();
        java.util.regex.Matcher pm = java.util.regex.Pattern
            .compile("^(.*)\\.part(\\d+)\\.rar$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(nm);
        if (pm.matches()) {
            int n = Integer.parseInt(pm.group(2));
            if (n <= 1) return f;
            File first = new File(dir, pm.group(1) + ".part1.rar");
            if (first.exists()) {
                appendLog("📚 RAR 分卷入口: part" + n + " → part1（官方规范：必须从首卷解压）");
                return first;
            }
            String msg = "缺少首卷: " + pm.group(1) + ".part1.rar\n\nRAR 分卷必须从 part1 开始解压，无法从中间卷进入。";
            appendLog("❌ " + msg.replace('\n', ' '));
            new AlertDialog.Builder(this).setTitle("无法解压 — 缺少首卷")
                .setMessage(msg).setPositiveButton("知道了", null).show();
            return null;
        }
        if (nm.toLowerCase().endsWith(".rev")) {
            // .rev 恢复卷（Reed-Solomon 冗余）：从文件名剥掉 .rev 前缀无法可靠还原基名，统一提示
            String stem = nm.substring(0, nm.length() - 4);
            Toast.makeText(this, "这是恢复卷(.rev)，无需单独解压 — 请解压 " + stem + " 的首卷",
                Toast.LENGTH_LONG).show();
            appendLog("ℹ .rev 是恢复卷（Reed-Solomon 冗余数据），分卷齐全时用不上；恢复缺失卷功能在路线图 L2");
            return null;
        }
        java.util.regex.Matcher om = java.util.regex.Pattern
            .compile("^(.*)\\.r(\\d{2})$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(nm);
        if (om.matches()) {
            // dev293h: .r00 也是后续卷（WinRAR 3.x 旧式 x.rar+x.r00 序列），MT 2.26.13 同款修复——统一跳首卷
            File first = new File(dir, om.group(1) + ".rar");
            if (first.exists()) {
                appendLog("📚 RAR 分卷入口: ." + om.group(2) + " → 首卷 .rar（官方规范）");
                return first;
            }
            if (!"00".equals(om.group(2))) {
                String msg = "缺少首卷: " + om.group(1) + ".rar\n\nRAR 分卷必须从首卷开始解压。";
                appendLog("❌ " + msg.replace('\n', ' '));
                new AlertDialog.Builder(this).setTitle("无法解压 — 缺少首卷")
                    .setMessage(msg).setPositiveButton("知道了", null).show();
                return null;
            }
        }
        return f;
    }

    // ===== v1.44.0 安全删除（NIST SP 800-88 Clear 口径） =====

    /**
     * 单次随机覆写 + fsync + 删除。诚实定位：降低被普通恢复工具找回的概率，
     * 不承诺对抗专业取证（FAST'11 实证多轮覆写对 NAND 无增益）。
     * 日志脱敏约定：本功能不记录被删文件名。
     */
    private void confirmSecureDelete(List<FileItem> items) {
        int files = 0;
        long bytes = 0;
        for (FileItem it : items) {
            if (!it.isDirectory()) { files++; bytes += it.getFile().length(); }
        }
        new AlertDialog.Builder(this)
            .setTitle("确认安全删除")
            .setMessage("将随机数据覆写一遍后删除 " + items.size() + " 项（共 " + files + " 个文件，"
                + humanSize(bytes) + "）。\n\n"
                + "✓ 显著降低被普通恢复工具找回的概率（NIST Clear 口径）\n"
                + "✗ 不保证对抗专业取证实验室\n"
                + "ℹ 已开启设备加密时，密钥保护本就是主要防线\n\n"
                + "此操作不可撤销。大文件覆写耗时约等于写满一遍（1GB ≈ 20 秒）。")
            .setNegativeButton("取消", null)
            .setPositiveButton("安全删除", (d, w) -> runSecureDelete(items))
            .show();
    }

    private void runSecureDelete(List<FileItem> items) {
        final List<File> targets = new ArrayList<>();
        for (FileItem it : items) targets.add(it.getFile());
        final long totalBytes = targets.stream().mapToLong(File::length).sum();
        com.pigpress.core.model.TaskQueue.get().submit("🔒 安全删除 " + targets.size() + " 项",
            "共 " + humanSize(totalBytes) + "（进度不显示文件名）", task -> {
            onTaskStarted();
            long start = System.currentTimeMillis();
            appendLog("🔒 安全删除开始: " + targets.size() + " 项, 共 " + humanSize(totalBytes) + "（按日志脱敏约定不记录文件名）");
            try {
                int n = com.pigpress.core.engine.SecureDelete.deleteAll(targets,
                    (idx, total, done, bytesTotal) -> {
                        if (taskCancelled) return false;
                        if (idx > 1 && idx % 10 == 1)
                            appendLog("  🔒 覆写中… 第 " + idx + "/" + total + " 个文件 ("
                                + humanSize(done) + "/" + humanSize(bytesTotal) + ")");
                        return true;
                    });
                long secs = (System.currentTimeMillis() - start) / 1000;
                appendLog("🔒 安全删除完成: " + n + " 个文件已覆写并删除，耗时 " + secs + " 秒");
            } catch (java.io.InterruptedIOException cancel) {
                appendLog("⏹ 安全删除已取消（已覆写部分保持覆写状态，文件名残留部分不再处理）");
            } catch (Exception e) {
                appendLog("❌ 安全删除失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            runOnUiThread(() -> {
                refreshCurrentDir();
                Toast.makeText(this, "安全删除完成", Toast.LENGTH_SHORT).show();
            });
        });
    }

    // ===== v1.44.0 文件工具箱（切分 / 合并 / 去重） =====

    private void showToolbox(List<FileItem> selected) {
        FileItem item = selected.get(0);
        String nm = item.getName().toLowerCase();
        List<String> opts = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        if (nm.matches(".*\\.\\d{3}") || nm.matches(".*\\.z\\d{2}")) {
            opts.add("🔗 合并此分卷 → 还原原始文件");
            acts.add(() -> toolboxJoin(item.getFile()));
        } else {
            opts.add("✂ 切分此文件 → .001 分卷（7-Zip 式命名）");
            acts.add(() -> toolboxSplitPick(item.getFile()));
        }
        opts.add("♻ 当前目录去重（含子目录，按内容 MD5）");
        acts.add(() -> toolboxDedup(currentDir));
        new AlertDialog.Builder(this)
            .setTitle("工具箱 🧰 — " + item.getName())
            .setItems(opts.toArray(new String[0]), (d, w) -> { if (w >= 0) acts.get(w).run(); })
            .setNegativeButton("取消", null).show();
    }

    private void toolboxSplitPick(File f) {
        final String[] sizes = {"1 MB", "10 MB", "50 MB", "100 MB", "500 MB", "1 GB"};
        final long[] bytes = {1L << 20, 10L << 20, 50L << 20, 100L << 20, 500L << 20, 1L << 30};
        new AlertDialog.Builder(this)
            .setTitle("切分 " + f.getName() + "\n(" + humanSize(f.length()) + ")")
            .setItems(sizes, (d, w) -> {
                long vol = bytes[w];
                int cnt = (int) ((f.length() + vol - 1) / vol);
                new AlertDialog.Builder(this)
                    .setTitle("确认切分")
                    .setMessage(f.getName() + " → " + cnt + " 卷 × " + sizes[w]
                        + "\n切分完成后删除原文件（与压缩产物分卷行为一致）。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("切分", (d2, w2) -> {
                        com.pigpress.core.model.TaskQueue.get().submit("✂ 切分 " + f.getName(),
                            sizes[w] + " × " + cnt + " 卷", task -> {
                            onTaskStarted();
                            appendLog("✂ 工具箱切分: " + f.getName() + " → " + cnt + " 卷 × " + sizes[w]);
                            splitToVolumes(f, vol);
                            runOnUiThread(() -> { refreshCurrentDir(); Toast.makeText(this, "切分完成", Toast.LENGTH_SHORT).show(); });
                        });
                    }).show();
            }).show();
    }

    /** 合并 .001 / .z01 分卷 → 还原原始文件（不删除分卷；不自动解压，纯拼回） */
    private void toolboxJoin(File part1) {
        String nm = part1.getName();
        File dir = part1.getParentFile();
        boolean zstyle = nm.toLowerCase().matches(".*\\.z\\d{2}");
        String base = zstyle
            ? nm.replaceAll("(?i)\\.z\\d{2}$", "") + ".zip"     // .z01 系列末段是 .zip
            : nm.replaceAll("\\.\\d{3}$", "");
        List<File> vols = new ArrayList<>();
        if (zstyle) {
            for (int i = 1; i <= 99; i++) {
                File v = new File(dir, nm.replaceAll("(?i)\\.z\\d{2}$", "")
                    + String.format(Locale.US, ".z%02d", i));
                if (v.exists()) vols.add(v); else break;
            }
            File tail = new File(dir, base);
            if (!tail.exists()) { Toast.makeText(this, "缺少末段 " + base, Toast.LENGTH_LONG).show(); return; }
            vols.add(tail);
            base = nm.replaceAll("(?i)\\.z\\d{2}$", "");  // 还原为无扩展名原始名
        } else {
            String stem = nm.replaceAll("\\.\\d{3}$", "");
            for (int i = 1; ; i++) {
                File v = new File(dir, stem + String.format(Locale.US, ".%03d", i));
                if (v.exists()) vols.add(v); else break;
            }
        }
        if (vols.size() < 2) { Toast.makeText(this, "只有一个分卷，无需合并", Toast.LENGTH_SHORT).show(); return; }
        long total = 0;
        for (File v : vols) total += v.length();
        final long fTotal = total;
        final List<File> fvols = vols;
        final String outName = base;
        final File out = new File(dir, outName);
        com.pigpress.core.model.TaskQueue.get().submit("🔗 合并 " + nm + " 等",
            "→ " + outName + " (" + humanSize(fTotal) + ")", task -> {
            onTaskStarted();
            appendLog("🔗 工具箱合并: " + fvols.size() + " 卷 → " + outName + "（共 " + humanSize(fTotal) + "）");
            try {
                java.io.OutputStream mo = new java.io.BufferedOutputStream(new java.io.FileOutputStream(out));
                byte[] buf = new byte[1 << 20];
                for (File v : fvols) {
                    if (taskCancelled) { mo.close(); out.delete(); throw new java.io.IOException("已取消"); }
                    java.io.InputStream vi = new java.io.BufferedInputStream(new java.io.FileInputStream(v));
                    int n2;
                    while ((n2 = vi.read(buf)) > 0) mo.write(buf, 0, n2);
                    vi.close();
                }
                mo.close();
                appendLog("🔗 合并完成: " + outName);
                runOnUiThread(() -> { refreshCurrentDir(); Toast.makeText(this, "合并完成", Toast.LENGTH_SHORT).show(); });
            } catch (Exception e) {
                out.delete();
                appendLog("❌ 合并失败: " + e.getMessage());
            }
        });
    }

    /** 当前目录递归去重 — 按内容 MD5 分组，每组保留排序最前的一个 */
    private void toolboxDedup(File dir) {
        if (dir == null || !dir.isDirectory()) { Toast.makeText(this, "目录无效", Toast.LENGTH_SHORT).show(); return; }
        Toast.makeText(this, "正在扫描重复文件…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            List<File> all = new ArrayList<>();
            walkFiles(dir, all);
            // 先按大小分组（秒筛），再对同大小做 MD5
            java.util.Map<Long, List<File>> bySize = new java.util.HashMap<>();
            for (File f : all) bySize.computeIfAbsent(f.length(), k -> new ArrayList<>()).add(f);
            java.util.Map<String, List<File>> groups = new java.util.TreeMap<>();
            int hashed = 0;
            for (List<File> bucket : bySize.values()) {
                if (bucket.size() < 2 || bucket.get(0).length() == 0) continue;
                for (File f : bucket) {
                    String md5 = md5OfFile(f);
                    hashed++;
                    if (md5 != null) groups.computeIfAbsent(md5, k -> new ArrayList<>()).add(f);
                }
            }
            final List<List<File>> dupGroups = new ArrayList<>();
            long waste = 0;
            for (List<File> g : groups.values()) {
                if (g.size() < 2) continue;
                g.sort(java.util.Comparator.comparing(File::getAbsolutePath));
                dupGroups.add(g);
                waste += g.get(0).length() * (g.size() - 1);
            }
            final long fWaste = waste;
            final int fHashed = hashed;
            runOnUiThread(() -> {
                if (dupGroups.isEmpty()) {
                    new AlertDialog.Builder(this).setTitle("去重结果")
                        .setMessage("扫描 " + all.size() + " 个文件（比对 " + fHashed + " 个同大小候选），未发现内容重复。")
                        .setPositiveButton("好的", null).show();
                    return;
                }
                StringBuilder sb = new StringBuilder();
                sb.append("扫描 ").append(all.size()).append(" 个文件，发现 ")
                  .append(dupGroups.size()).append(" 组内容完全相同：\n\n");
                int shown = 0;
                for (List<File> g : dupGroups) {
                    if (shown++ >= 8) { sb.append("… 等 ").append(dupGroups.size()).append(" 组\n"); break; }
                    sb.append("×").append(g.size()).append("  ").append(g.get(0).getName())
                      .append(" (").append(humanSize(g.get(0).length())).append(")\n");
                }
                sb.append("\n可释放: ").append(humanSize(fWaste)).append("\n每组保留 1 个，其余删除。");
                new AlertDialog.Builder(this)
                    .setTitle("去重 — " + dupGroups.size() + " 组重复")
                    .setMessage(sb.toString())
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除副本", (d, w) -> {
                        List<File> doomed = new ArrayList<>();
                        for (List<File> g : dupGroups) for (int i = 1; i < g.size(); i++) doomed.add(g.get(i));
                        final List<File> fd = doomed;
                        com.pigpress.core.model.TaskQueue.get().submit("♻ 去重删除 " + fd.size() + " 个副本",
                            "可释放 " + humanSize(fWaste), task -> {
                            onTaskStarted();
                            int ok = 0;
                            for (File f : fd) { if (f.delete()) ok++; }
                            appendLog("♻ 去重完成: 删除 " + ok + "/" + fd.size() + " 个副本，释放 " + humanSize(fWaste));
                            runOnUiThread(() -> { refreshCurrentDir(); Toast.makeText(this, "去重完成", Toast.LENGTH_SHORT).show(); });
                        });
                    }).show();
            });
        });
    }

    private void walkFiles(File dir, List<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) walkFiles(k, out);
            else out.add(k);
        }
    }

    private String md5OfFile(File f) {
        try (java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(f))) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { return null; }
    }
    private void extractArchiveDirect(FileItem item, CompressFormat forceFmt, File overrideOutDir, boolean deleteSource) {
        // v1.44.0: RAR 分卷入口约定（官方规范：必须从首卷 part1/.rar 解压，从中间卷打开要报错）
        File archiveFile = resolveRarFirstVolume(item.getFile());
        if (archiveFile == null) return;
        String nm = archiveFile.getName();

        // 分卷 .001 探测 — 解 part1（任意卷亦可），按序合并到缓存后解压
        java.util.regex.Matcher splitM =
            java.util.regex.Pattern.compile("^(.*)\\.(\\d{3})$").matcher(nm);
        final List<File> splitVols = new ArrayList<>();
        String splitBase = null;
        String splitKind = null;   // dev279: 卷集形态描述（日志用）
        if (splitM.matches()) {
            splitBase = splitM.group(1);
            splitKind = ".001…";
            File dir = archiveFile.getParentFile();
            int i = 1;
            while (true) {
                File v = new File(dir, splitBase + String.format(Locale.US, ".%03d", i));
                if (v.exists()) { splitVols.add(v); i++; } else break;
            }
            if (splitVols.isEmpty()) splitBase = null;
        }

        // v1.44.0: WinZip 分卷 .z01..zNN + 末段 .zip — 纯拼接还原（骇爪情报①：无逐卷头开销）
        // 开源圈常见坑：只拿到 .z01 没拿到末段 .zip — 缺末段必须报"缺最后一段"而不是"文件损坏"
        final CompressFormat[] forcedFmt = {null};
        java.util.regex.Matcher zM =
            java.util.regex.Pattern.compile("^(.*)\\.z(\\d{2})$", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(nm);
        if (zM.matches()) {
            String zb = zM.group(1);
            File zdir = archiveFile.getParentFile();
            for (int i = 1; i <= 99; i++) {
                File v = new File(zdir, zb + String.format(Locale.US, ".z%02d", i));
                if (v.exists()) { splitVols.add(v); } else break;
            }
            File ztail = new File(zdir, zb + ".zip");
            if (!ztail.exists()) {
                String msg = "缺少分卷最后一段: " + zb + ".zip\n\n"
                    + ".z01 分卷系列必须以同名的 .zip 结尾（最后一段）。\n"
                    + "常见原因：下载/传输时只拿到了 .z01 开头的卷，末段 .zip 没有一起传。";
                appendLog("❌ " + msg.replace('\n', ' '));
                new AlertDialog.Builder(this)
                    .setTitle("无法解压 — 分卷不完整")
                    .setMessage(msg)
                    .setPositiveButton("知道了", null).show();
                return;
            }
            splitVols.add(ztail);
            splitBase = zb + ".zip";   // 缓存文件名 + 输出目录名 + 加密探测取末段
            forcedFmt[0] = CompressFormat.ZIP;
            splitKind = ".z01…+.zip";
            appendLog("📚 WinZip 分卷: " + zb + ".z01 ~ ." + String.format(Locale.US, "z%02d", splitVols.size() - 1)
                + " + " + zb + ".zip（共 " + splitVols.size() + " 段，拼接还原）");
        }

        // dev279: 字母序号分卷 x.tar.partaa / x.tar.aa / x.tar.gz.aa（MT 2.26.11 同款"直接打开"）
        // split 是纯字节切割 → 与 .001 同路：按序拼接到缓存再解压。
        // 序号位数优先 2（split 默认 -a 2）→ 3 → 1；前缀 = 后缀去掉序号（partaa → "part"）。
        // 必须枚举出含当前文件的完整卷集才算命中，防把零散同名文件误当分卷。
        String alphaOutName = null;   // 字母分卷的输出目录名（剥掉归档后缀的基名）
        if (splitBase == null && com.pigpress.core.format.FormatRegistry.isAlphaSplit(nm)) {
            int last = nm.lastIndexOf('.');
            String aSuffix = nm.substring(last + 1).toLowerCase(Locale.ROOT);
            String aBase = nm.substring(0, last);
            File aDir = archiveFile.getParentFile();
            for (int digits : new int[]{2, 3, 1}) {
                if (aSuffix.length() < digits) continue;
                String prefix = aSuffix.substring(0, aSuffix.length() - digits);
                List<File> got = new ArrayList<>();
                for (int i = 0; ; i++) {
                    String seq = com.pigpress.core.format.FormatRegistry.alphaSeq(i, digits);
                    if (seq == null) break;
                    File v = new File(aDir, aBase + "." + prefix + seq);
                    if (!v.exists()) break;
                    got.add(v);
                }
                if (!got.isEmpty() && got.contains(archiveFile)) {
                    splitVols.addAll(got);
                    splitBase = aBase;   // 带归档后缀：detectFormat / 合并缓存名要用
                    alphaOutName = stripArchiveExtName(aBase);   // 输出目录用剥干净的基名
                    splitKind = "." + prefix + "aa…";
                    appendLog("📚 字母分卷: " + aBase + "." + prefix + "aa ~ ." + prefix
                        + aSuffix.substring(aSuffix.length() - digits)
                        + "（共 " + got.size() + " 卷，拼接还原）");
                    break;
                }
            }
        }

        final boolean isSplit = splitBase != null;
        final String fSplitBase = splitBase;
        final String fSplitKind = splitKind;
        final File[] mergedHolder = {null};

        File realFile = isSplit ? splitVols.get(0) : archiveFile;
        // 输出目录名：分卷取卷基名(xxx.zip.001→xxx)，普通包取包名去扩展 — splitBase 非分卷时为 null，直接用会 NPE
        // 字母分卷的基名自带归档后缀(x.tar.gz.aa→x.tar.gz)→用剥干净的基名(x)，否则目录叫 "x.tar"
        String outDirName = alphaOutName != null ? alphaOutName
                : (isSplit ? splitBase : nm).replaceFirst("[.][^.]+$", "");
        // 设置了默认解压目录 → 输出固定到该目录下（仍按包名建子目录，避免多包互相覆盖）
        String defExtract = settingsPrefs().getString("default_extract_dir", "");
        File outDirParent;
        File outDirTmp;
        if (overrideOutDir != null) {
            // v1.36.0 MT 式对话框指定了输出目录（当前目录/同名文件夹/对面窗口）
            outDirParent = overrideOutDir.getParentFile() != null ? overrideOutDir.getParentFile() : overrideOutDir;
            outDirTmp = overrideOutDir;
        } else {
            outDirParent = defExtract.isEmpty() ? realFile.getParentFile() : new File(defExtract);
            outDirTmp = new File(outDirParent, outDirName);
        }
        // v1.47.32: PigChat 闭环——"PigChat压缩/" 里的包解压产物直接平铺回 "Download/PigChat/"，
        // PigChat 主页立即可见（否则藏同名子目录里 PigChat 看不到）
        if (overrideOutDir == null && defExtract.isEmpty()) {
            File dlPigC = new File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS), "PigChat压缩");
            if (dlPigC.equals(realFile.getParentFile())) {
                File dlPig = new File(android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS), "PigChat");
                if (!dlPig.exists()) dlPig.mkdirs();
                outDirParent = dlPig;
                outDirTmp = dlPig;
            }
        }
        // v1.35.2: 输出目录名与已有"文件"同名时自动换名 —— 如解包 xxx.txt.7z 时旁边已有 xxx.txt，
        // 目录创建会静默失败导致 7zz 无处落盘却报成功（真机验收 2026-10-01 抓获）
        if (outDirTmp.exists() && !outDirTmp.isDirectory()) {
            for (int i = 1; i < 10000; i++) {
                File alt = new File(outDirParent, outDirName + " (" + i + ")");
                if (!alt.exists()) { outDirTmp = alt; appendLog("⚠ 输出目录名与同名文件冲突，改用: " + alt.getName()); break; }
            }
        }
        final File outDir = outDirTmp;
        // 记录解压前目录是否已存在 — 取消时只清理本次新建的目录，避免误删旧内容
        final boolean outDirExisted = outDir.exists();

        CompressFormat fmt = forceFmt != null ? forceFmt
            : (forcedFmt[0] != null ? forcedFmt[0]
            : detectFormat(isSplit ? splitBase : archiveFile.getName()));
        if (fmt == null) {
            Toast.makeText(this, "无法识别格式", Toast.LENGTH_SHORT).show();
            return;
        }

        appendLog("━━━━━━━━━━━━━━━━━━");
        // v1.33.0 加密包探测（仅 ZIP/7z；纯 Java 字节级，毫秒级开销）
        // 分卷包：ZIP 的 EOCD 在最后一卷、7z 签名头在 .001 — 各探各的
        boolean needPwd = false;
        if (fmt == CompressFormat.ZIP || fmt == CompressFormat.SEVEN_Z) {
            File pf = isSplit
                ? (fmt == CompressFormat.ZIP ? splitVols.get(splitVols.size() - 1) : realFile)
                : archiveFile;
            needPwd = com.pigpress.core.engine.EncryptionProbe.isEncrypted(pf, fmt == CompressFormat.ZIP);
        }
        final boolean askPwd = needPwd;

        Runnable proceed = () -> {
        appendLog("▶ 解压: " + (isSplit ? fSplitBase + " (" + fSplitKind + ")" : archiveFile.getName()));
        if (isSplit) {
            appendLog("📚 分卷归档: " + fSplitBase + " 共 " + splitVols.size() + " 卷（" + fSplitKind + "，拼接还原）");
            long total = 0;
            for (File v : splitVols) total += v.length();
            appendLog("  📦 合并后: " + fmt.getDisplayName() + "，总大小 " + String.format(Locale.US, "%,d", total) + " 字节");
        }
        appendLog("▶ 格式: " + fmt.getDisplayName());
        appendLog("▶ 输出: " + outDir.getAbsolutePath());

        CompressConfig config = new CompressConfig.Builder().format(fmt).build();

        final long extractStart = System.currentTimeMillis();
        com.pigpress.core.model.TaskQueue.get().submit("解压 " + archiveFile.getName(),
            "→ " + outDir.getAbsolutePath(), task -> {
            onTaskStarted();
            File effFile = archiveFile;
            try {
                if (isSplit) {
                    // 按序合并到缓存 — 解压针对合并产物进行，结束后删除
                    File merged = new File(getCacheDir(), "split_merge_" + fSplitBase);
                    mergedHolder[0] = merged;
                    appendLog("  📚 正在合并分卷到缓存...");
                    java.io.OutputStream mo = new java.io.BufferedOutputStream(new java.io.FileOutputStream(merged));
                    byte[] buf = new byte[1 << 20];
                    for (File v : splitVols) {
                        if (taskCancelled) { mo.close(); throw new java.io.IOException("已取消"); }
                        java.io.InputStream vi = new java.io.BufferedInputStream(new java.io.FileInputStream(v));
                        int n;
                        while ((n = vi.read(buf)) > 0) mo.write(buf, 0, n);
                        vi.close();
                    }
                    mo.close();
                    appendLog("  📚 合并完成，开始解压");
                    effFile = merged;
                }
                final File fEff = effFile;
                CompressEngine.extract(fEff.getAbsolutePath(), outDir.getAbsolutePath(), config,
                new ProgressCallback() {
                    private long lastProgressTime = 0;
                    private int lastPct = -1;
                    @Override
                    public boolean isCancelled() { return taskCancelled; }
                    @Override
                    public void onProgress(long current, long total, String message) {
                        if (total > 0) {
                            int pct = (int)(current * 100 / total);
                            task.percent = pct;
                            task.phase = message == null ? "" : message;
                            // 只在整数十变化或 ≥3 秒间隔时记录，避免日志爆炸
                            long now = System.currentTimeMillis();
                            if (pct != lastPct && (pct % 10 == 0 || now - lastProgressTime > 3000)) {
                                appendLog("  " + pct + "% — " + message);
                                lastPct = pct;
                                lastProgressTime = now;
                            }
                        }
                    }
                    @Override
                    public void onLog(String msg) { appendLog(msg); }
                    @Override
                    public void onComplete(String outputPath, boolean success, String error) {
                        com.pigpress.core.engine.ExtractOptions.password = null;   // 用完即清，防串到下一个包
                        if (success) {
                            appendLog("✅ 解压完成 " + fmtDuration(System.currentTimeMillis() - extractStart)
                                + "\n→ 输出: " + outputPath);
                            // v1.36.0: 解压后删除源文件（MT 式勾选）—— 分卷则全卷删除
                            if (deleteSource) {
                                boolean delOk = archiveFile.delete();
                                if (isSplit) {
                                    File v0 = splitVols.get(0);
                                    if (!v0.equals(archiveFile)) delOk &= v0.delete();
                                    for (int vi = 1; vi < splitVols.size(); vi++) delOk &= splitVols.get(vi).delete();
                                    appendLog(delOk ? "🗑 已删除源分卷 " + splitVols.size() + " 个"
                                                    : "⚠ 部分源分卷删除失败");
                                } else {
                                    appendLog(delOk ? "🗑 已删除源文件: " + archiveFile.getName()
                                                    : "⚠ 源文件删除失败: " + archiveFile.getName());
                                }
                            }
                            // dev279: 解压后刷新媒体库（图片/视频/音频立刻进相册，上限 3000）；
                            // 删源时顺带扫掉被删包的陈旧条目
                            if (outputPath != null) {
                                java.util.List<String> exPaths = new ArrayList<>();
                                collectPaths(new File(outputPath), exPaths, 3000);
                                if (deleteSource && archiveFile != null) {
                                    exPaths.add(archiveFile.getAbsolutePath());
                                    if (isSplit && splitVols != null)
                                        for (File v : splitVols) exPaths.add(v.getAbsolutePath());
                                }
                                scanMedia(exPaths);
                            }
                        }
                        else if (taskCancelled) {
                            appendLog("⏹ 解压已取消");
                            // 只删除本次解压新建的目录，已存在的目录保留（防误删旧文件）
                            if (!outDirExisted) cleanupCancelledOutput(outDir.getAbsolutePath());
                        }
                        else {
                            appendLog("❌ 解压失败: " + error + " " + fmtDuration(System.currentTimeMillis() - extractStart));
                            // v1.47.7: 损坏统一入口 — 失败即弹上下文工具盘（.lz 修复/重试/线索提示）
                            if (archiveFile != null && error != null) {
                                final String err = error;
                                runOnUiThread(() -> showDamageDialog(archiveFile, err));
                            }
                        }
                        if (mergedHolder[0] != null && mergedHolder[0].exists()) {
                            mergedHolder[0].delete(); // 清理合并缓存
                        }
                        onTaskFinished();
                        runOnUiThread(() -> refreshCurrentDir());
                    }
                });
            } catch (Exception e) {
                appendLog("❌ 分卷合并失败: " + e.getMessage());
                com.pigpress.core.engine.ExtractOptions.password = null;
                if (mergedHolder[0] != null && mergedHolder[0].exists()) mergedHolder[0].delete();
                onTaskFinished();
            }
        });
        };  // proceed 结束

        if (askPwd) {
            promptExtractPassword(archiveFile.getName(), proceed);
        } else {
            com.pigpress.core.engine.ExtractOptions.password = null;   // 防上一个任务的密码串到本包
            proceed.run();
        }
    }
    private void copyToOtherPanel(FileItem item, FileAdapter srcAdapter) {
        File destDir = (srcAdapter == adapterLeft) ? dirRight : dirLeft;
        if (destDir == null || !destDir.canWrite()) {
            Toast.makeText(this, "目标目录不可写", Toast.LENGTH_SHORT).show();
            return;
        }

        appendLog("↔ 拷贝: " + item.getName());
        executor.execute(() -> {
            try {
                copyFile(item.getFile(), new File(destDir, item.getName()));
                appendLog("  ✅ 已拷贝到 " + destDir.getName());
                runOnUiThread(() -> {
                    loadDualPaneLeft();
                    loadDualPaneRight();
                });
            } catch (IOException e) {
                appendLog("  ❌ " + e.getMessage());
            }
        });
    }

    // ===== 复制/移动到剪贴板 =====
    private List<File> clipFiles = null;
    private boolean clipMove = false;

    private void copyFilesToClipboard(List<FileItem> items) {
        clipFiles = new ArrayList<>();
        for (FileItem it : items) clipFiles.add(it.getFile());
        clipMove = false;
        Toast.makeText(this, "已复制 " + items.size() + " 项，长按目标文件夹粘贴", Toast.LENGTH_SHORT).show();
    }

    private void moveFilesToClipboard(List<FileItem> items) {
        clipFiles = new ArrayList<>();
        for (FileItem it : items) clipFiles.add(it.getFile());
        clipMove = true;
        Toast.makeText(this, "已剪切 " + items.size() + " 项，长按目标文件夹粘贴", Toast.LENGTH_SHORT).show();
    }

    /** 剪贴板是否有内容（供文件夹菜单显示"粘贴"用） */
    private boolean hasClipboard() { return clipFiles != null && !clipFiles.isEmpty(); }

    /** 目标目录是否在某个待移动源目录内部（防移进自身） */
    private boolean isInsideSource(File dir) {
        if (!clipMove || clipFiles == null) return false;
        try {
            String dpath = dir.getCanonicalPath();
            for (File src : clipFiles) {
                if (src.isDirectory() && dpath.startsWith(src.getCanonicalPath() + File.separator)) return true;
            }
        } catch (IOException ignored) {}
        return false;
    }

    private void pasteToDirectory(File dir) {
        if (!hasClipboard()) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isInsideSource(dir)) {
            Toast.makeText(this, "❌ 不能移动到其自身子目录内", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<File> sources = new ArrayList<>(clipFiles);
        final boolean move = clipMove;
        executor.execute(() -> {
            int ok = 0, fail = 0;
            StringBuilder errs = new StringBuilder();
            for (File src : sources) {
                File dest = new File(dir, src.getName());
                if (dest.exists() && dest.getAbsolutePath().equals(src.getAbsolutePath())) continue; // 原地跳过
                try {
                    if (move && src.renameTo(dest)) {
                        // 同分区直接 rename，毫秒级
                    } else {
                        copyFile(src, dest);
                        if (move) deleteRecursive(src);
                    }
                    ok++;
                } catch (IOException e) {
                    fail++;
                    if (errs.length() < 200) errs.append(e.getMessage()).append("; ");
                }
            }
            final String msg = (move ? "✂️ 移动" : "📋 复制") + "完成: 成功 " + ok + (fail > 0 ? " / 失败 " + fail + " (" + errs + ")" : "");
            clipFiles = null;
            appendLog(msg);
            runOnUiThread(() -> { refreshCurrentDir(); Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); });
        });
    }

    // ===== 重命名 =====
    private void renameFile(FileItem item, FileAdapter adapter) {
        EditText et = new EditText(this);
        String oldName = item.getName();
        et.setText(oldName);
        // 默认选中主名（不含后缀）——MT 同款：直接打字就替换主名，后缀保留
        int dot = oldName.lastIndexOf('.');
        if (!item.isDirectory() && dot > 0) et.setSelection(0, dot);
        else et.setSelection(oldName.length());

        // dev289: APK 智能推荐名——base.apk 之类自动读出"应用名_版本.apk"，点一下填入（MT 同款）
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(et);
        String low = oldName.toLowerCase();
        TextView suggest = new TextView(this);
        suggest.setVisibility(View.GONE);
        suggest.setTextSize(14);
        suggest.setTextColor(0xFF1E88E5);
        suggest.setPadding(dp(2), dp(10), dp(2), dp(2));
        box.addView(suggest);
        if (low.endsWith(".apk")) {
            suggest.setText("🔍 识别应用中…");
            suggest.setVisibility(View.VISIBLE);
            final File apk = item.getFile();
            executor.execute(() -> {
                String rec = null;
                try {
                    android.content.pm.PackageInfo pi = getPackageManager()
                            .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                    if (pi != null) {
                        String label = String.valueOf(pi.applicationInfo != null
                                ? getPackageManager().getApplicationLabel(pi.applicationInfo) : "?");
                        label = label.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
                        String ver = pi.versionName == null ? "" : "_" + pi.versionName;
                        rec = label + ver + ".apk";
                    }
                } catch (Throwable ignored) {}
                final String rec2 = rec;
                runOnUiThread(() -> {
                    if (rec2 == null) { suggest.setVisibility(View.GONE); return; }
                    suggest.setText("💡 " + rec2);
                    suggest.setOnClickListener(v -> {
                        et.setText(rec2);
                        int d2 = rec2.lastIndexOf('.');
                        if (d2 > 0) et.setSelection(0, d2);
                    });
                });
            });
        }

        new AlertDialog.Builder(this)
            .setTitle("重命名")
            .setView(box)
            .setPositiveButton("确定", (d, w) -> {
                String newName = et.getText().toString().trim();
                if (newName.isEmpty() || newName.equals(item.getName())) return;
                File newFile = new File(item.getFile().getParentFile(), newName);
                if (item.getFile().renameTo(newFile)) {
                    appendLog("✏️ 重命名: " + item.getName() + " → " + newName);
                    refreshCurrentDir();
                } else {
                    Toast.makeText(this, "重命名失败", Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    // ===== 删除 =====
    private void deleteFileConfirm(FileItem item, FileAdapter adapter) {
        new AlertDialog.Builder(this)
            .setTitle("确认删除")
            .setMessage("确定删除 \"" + item.getName() + "\" ？\n此操作不可撤销。")
            .setPositiveButton("删除", (d, w) -> {
                executor.execute(() -> {
                    boolean ok = deleteRecursive(item.getFile());
                    runOnUiThread(() -> {
                        appendLog(ok ? "🗑 已删除: " + item.getName() : "❌ 删除失败");
                        refreshCurrentDir();
                    });
                });
            })
            .setNegativeButton("取消", null)
            .show();
    }

    // ===== 属性 =====
    private void showProperties(FileItem item) {
        File f = item.getFile();
        StringBuilder sb = new StringBuilder();
        sb.append("名称: ").append(item.getName()).append("\n");
        sb.append("路径: ").append(f.getAbsolutePath()).append("\n");
        sb.append("类型: ").append(item.isDirectory() ? "文件夹" : "文件").append("\n");
        sb.append("大小: ").append(item.getSizeString()).append("\n");
        sb.append("修改: ").append(item.getDateString()).append("\n");
        sb.append("可读: ").append(f.canRead() ? "是" : "否").append("\n");
        sb.append("可写: ").append(f.canWrite() ? "是" : "否").append("\n");
        sb.append("可执行: ").append(f.canExecute() ? "是" : "否").append("\n");

        if (item.isDirectory()) {
            File[] children = f.listFiles();
            int dirs = 0, files = 0;
            if (children != null) {
                for (File c : children) {
                    if (c.isDirectory()) dirs++;
                    else files++;
                }
            }
            sb.append("子目录: ").append(dirs).append("\n");
            sb.append("子文件: ").append(files);
        }

        new AlertDialog.Builder(this)
            .setTitle("属性")
            .setMessage(sb.toString())
            .setPositiveButton("确定", null)
            .show();
    }

    // ██████████████████████████████████████████████████
    // ===== 视图模式切换 =====
    // ██████████████████████████████████████████████████

    private void cycleViewMode() {
        switch (viewMode) {
            case LIST: viewMode = ViewMode.GRID; break;
            case GRID: viewMode = ViewMode.MT_MANAGER; break;
            case MT_MANAGER: viewMode = ViewMode.LIST; break;
        }
        applyViewMode();
    }

    private void applyViewMode() {
        String label;
        switch (viewMode) {
            case LIST:
                label = "📋";
                recyclerView.setVisibility(View.VISIBLE);
                dualPaneView.setVisibility(View.GONE);
                fileAdapter.setViewMode(ViewMode.LIST);
                recyclerView.setLayoutManager(new LinearLayoutManager(this));
                fileAdapter.notifyDataSetChanged();
                if (dirLeft != null) loadDirectory(dirLeft);
                break;
            case GRID:
                label = "🔲";
                recyclerView.setVisibility(View.VISIBLE);
                dualPaneView.setVisibility(View.GONE);
                fileAdapter.setViewMode(ViewMode.GRID);
                recyclerView.setLayoutManager(new GridLayoutManager(this, 4));
                fileAdapter.notifyDataSetChanged();
                break;
            case MT_MANAGER:
                label = " ↔";
                recyclerView.setVisibility(View.GONE);
                dualPaneView.setVisibility(View.VISIBLE);
                initDualPane();
                break;
            default:
                label = "📋";
        }
        updatePathBar();
    }

    // ██████████████████████████████████████████████████
    // ===== 双面板 =====
    // ██████████████████████████████████████████████████

    private void initDualPane() {
        File root = getStorageRoot();
        if (dirLeft == null) dirLeft = root;
        if (dirRight == null) dirRight = root;

        // 触摸任意位置即激活该侧（顶栏路径跟随）
        recyclerLeft.setOnTouchListener((v, e) -> {
            if (activePanel != 0) { activePanel = 0; updatePathBar(); }
            return false;
        });
        recyclerRight.setOnTouchListener((v, e) -> {
            if (activePanel != 1) { activePanel = 1; updatePathBar(); }
            return false;
        });

        // 左面板
        adapterLeft.setOnItemClickListener(item -> {
            activePanel = 0;
            updatePathBar();
            onFileClick(item, adapterLeft);
        });
        adapterLeft.setOnItemLongClickListener(item -> {
            activePanel = 0;
            updatePathBar();
            return handleLongPressOnce(item, adapterLeft);
        });

        // 右面板
        adapterRight.setOnItemClickListener(item -> {
            activePanel = 1;
            updatePathBar();
            onFileClick(item, adapterRight);
        });
        adapterRight.setOnItemLongClickListener(item -> {
            activePanel = 1;
            updatePathBar();
            return handleLongPressOnce(item, adapterRight);
        });

        loadDualPaneLeft();
        loadDualPaneRight();
    }

    private void loadDualPaneLeft() {
        if (dirLeft == null) return;
        adapterLeft.setItems(safOverlay(dirLeft, sortFiles(listVisible(dirLeft))));
        reattachWatchers();
        updatePanelChrome();
    }

    private void loadDualPaneRight() {
        if (dirRight == null) return;
        adapterRight.setItems(safOverlay(dirRight, sortFiles(listVisible(dirRight))));
        updatePanelChrome();
    }

    /** 真分屏底座：每面板独立路径栏 + 激活面板高亮 */
    private void updatePanelChrome() {
        if (tvPathLeft == null) return;
        tvPathLeft.setText(dirLeft != null ? dirLeft.getAbsolutePath() : "/");
        tvPathRight.setText(dirRight != null ? dirRight.getAbsolutePath() : "/");
        boolean leftActive = activePanel == 0;
        tvPathLeft.setTextColor(getColor(leftActive ? R.color.text_accent : R.color.text_tertiary));
        tvPathRight.setTextColor(getColor(!leftActive ? R.color.text_accent : R.color.text_tertiary));
        leftPanel.setBackgroundColor(getColor(leftActive ? R.color.bg_secondary : R.color.bg_main));
        rightPanel.setBackgroundColor(getColor(!leftActive ? R.color.bg_secondary : R.color.bg_main));
    }

    /** v1.38.5 MT 同款"同步"：把另一栏跳到当前活动栏所在目录（原为互换，意义不大） */
    private void swapDualPanes() {
        File src = activePanel == 0 ? dirLeft : dirRight;
        if (src == null) { Toast.makeText(this, "无活动面板目录", Toast.LENGTH_SHORT).show(); return; }
        if (activePanel == 0) { dirRight = src; loadDualPaneRight(); }
        else { dirLeft = src; loadDualPaneLeft(); }
        Toast.makeText(this, "已同步另一栏 → " + src.getName(), Toast.LENGTH_SHORT).show();
        updatePathBar();
        appendLog("⇄ 面板同步: 另一栏 → " + src.getAbsolutePath());
    }

    /**
     * 目录列举 — FUSE 管道目录修复：
     * /、/storage、/storage/emulated 在部分 ROM / 虚拟机上 listFiles() 返回空，
     * 分层兜底：1) 特判合成条目（无 root 设备也能用）2) root shell 列举（有 root 时全知全能）
     */
    private static final java.util.HashMap<String, Long> suThrottle = new java.util.HashMap<>();

    /** dev263: SAF 覆盖层——Android/data 受限区：File.listFiles 空但 SAF 已授权时，用 SAF 列表替换 */
    private List<FileItem> safOverlay(File dir, List<FileItem> items) {
        if (!com.pigpress.core.fs.SafBridge.inManagedTree(dir)) return items;
        // 普通 File 枚举实际可用 → 原样
        if (!items.isEmpty()) return items;
        // dev283: 零宽直达真枚举——12-12 定案（dev282 锚点 3/3 读写全通）：FUSE 只拦
        // 纯路径检查与 readdir，零宽混淆路径的 open/stat 全放行。包根与子树深处都试。
        if (com.pigpress.core.fs.ZwPath.inAndroidData(dir)) {
            File zwDir = com.pigpress.core.fs.ZwPath.zw(dir);
            File[] zwKids = zwDir.listFiles();
            if (zwKids != null && zwKids.length > 0) {
                List<FileItem> zwItems = new ArrayList<>();
                for (File k : zwKids) zwItems.add(new FileItem(k, null, k.isDirectory(), k.length(), k.lastModified()));
                try { com.pigpress.core.LogSession.write("🔓 零宽通道启用: " + zwKids.length + " 项 @ " + dir.getAbsolutePath()); } catch (Throwable ignored) {}
                return zwItems;
            }
        }
        // dev269: MT 同款真路线——FUSE 拦的是"枚举 Android/data"，已装包名拼路径逐个探测往往放行。
        // 拿 QUERY_ALL_PACKAGES 包名列表 → new File(data, pkg).exists() 命中的合成目录条目（App 图标天然齐活）
        if (com.pigpress.core.fs.SafBridge.isAndroidDataRoot(dir) && canListApps()) {
            List<FileItem> synth = listAndroidDataByPackages(dir);
            if (!synth.isEmpty()) return synth;
        }
        // dev276: 子目录层也被拦（PJH110 实锤）→ 包目录下标准子目录合成（files/cache/code_cache/noindex + app_*）
        if (com.pigpress.core.fs.SafBridge.isAndroidDataPkgDir(dir)) {
            List<FileItem> synth = listPkgStdSubdirs(dir);
            if (!synth.isEmpty()) return synth;
        }
        // dev268: 引导「读取应用列表」（包名是合成列表的原料，没它免谈）
        if (!canListApps()) {
            if (safAuthAskedFor == null || !safAuthAskedFor.equals(dir.getAbsolutePath())) {
                safAuthAskedFor = dir.getAbsolutePath();
                showQueryAllPackagesGuide(dir);
            }
            return items;
        }
        List<FileItem> saf = com.pigpress.core.fs.SafBridge.listChildren(this, dir);
        // dev266: 未授权，或已授权树不覆盖 data（如误授权了子目录）→ 都引导
        if (saf.isEmpty() && !com.pigpress.core.fs.SafBridge.isDataCapableTree(com.pigpress.core.fs.SafBridge.getTreeUri(this))) {
            // 未授权 → 引导一次（空目录也会走这条，文案已说明）
            if (safAuthAskedFor == null || !safAuthAskedFor.equals(dir.getAbsolutePath())) {
                safAuthAskedFor = dir.getAbsolutePath();
                showSafAuthDialog(dir);
            }
        }
        // dev277→dev287: 三层枚举探针结果静默写 LogSession（不再自动弹窗——
        // 12-13 录屏实锤系统包场景"探针窗+授权窗"连环轰炸体验稀碎，TA"（悲）"。
        // 探针结论已定案（dev278/282），日常浏览不再打扰；要看结果去日志面板。
        if (saf.isEmpty() && com.pigpress.core.fs.SafBridge.inManagedTree(dir)
                && (probeLoggedFor == null || !probeLoggedFor.equals(dir.getAbsolutePath()))) {
            probeLoggedFor = dir.getAbsolutePath();
            executor.execute(() -> {
                try {
                    com.pigpress.core.LogSession.write("🔎 dev287 枚举全空 @" + dir.getAbsolutePath()
                            + "\n" + buildEnumProbeReport(dir));
                } catch (Throwable ignored) {}
            });
        }
        return saf;
    }

    private String probeLoggedFor;

    /** dev287 枚举全空静默报告——Java 层 + native 三层结果拼简化版，写 LogSession 不弹窗 */
    private String buildEnumProbeReport(File dir) {
        StringBuilder sb = new StringBuilder();
        String base;
        try { base = dir.getCanonicalPath(); } catch (Throwable t) { base = dir.getAbsolutePath(); }
        sb.append("Java listFiles: ");
        try {
            File[] k = new File(base).listFiles();
            sb.append(k == null ? "null(拦)" : k.length + " 项");
        } catch (Throwable t) { sb.append("异常 ").append(t.getClass().getSimpleName()); }
        sb.append('\n').append("native(opendir+syscall): ");
        try { sb.append(com.pigpress.core.fs.EnumProbe.nativeProbe(base)); }
        catch (Throwable t) { sb.append("native 不可用"); }
        return sb.toString();
    }

    /** dev278: 六路径变体 × 三层枚举全矩阵探针——骇爪情报验真: 零宽字符绕 FUSE 正则 */
    private void showEnumProbeDialog(File dir) {
        String base;
        try { base = dir.getCanonicalPath(); } catch (Throwable t) { base = dir.getAbsolutePath(); }
        // 智能取基准: 如果在 Android/data/<pkg> 深处,回退到该包根; 否则用当前目录
        String pkgRoot = base;
        int idx = base.indexOf("/Android/data/");
        if (idx > 0) {
            int slash = base.indexOf('/', idx + 14);
            pkgRoot = slash > 0 ? base.substring(0, slash) : base;
        }
        final String fRoot = pkgRoot;
        // 前缀: /storage/emulated/0 或 /storage/emulated/0/Android/data 这层
        String storageRoot = pkgRoot;
        int adi = pkgRoot.indexOf("/Android/data/");
        if (adi > 0) storageRoot = pkgRoot.substring(0, adi);  // /storage/emulated/0
        final String fStor = storageRoot;
        final String pkg = pkgRoot.substring(pkgRoot.lastIndexOf('/') + 1);

        // ===== 六路径变体 =====
        String[] names = {"正常路径", "零宽A U+200B", "零宽B U+200D", "零宽C U+200C", "pass_through", "data_media"};
        String[] paths = {
                pkgRoot,
                fStor + "/Android/\u200Bdata/" + pkg,      // 零宽空格
                fStor + "/Android/\u200Ddata/" + pkg,      // 零宽连字符
                fStor + "/Android/data\u200C/" + pkg,      // 零宽不连字符
                "/mnt/pass_through/0/emulated/0/Android/data/" + pkg,
                "/data/media/0/Android/data/" + pkg
        };

        StringBuilder sb = new StringBuilder();
        sb.append("目标包: ").append(pkg).append("\n\n");
        for (int i = 0; i < paths.length; i++) {
            sb.append("【").append(names[i]).append("】\n");
            // 层1: Java File.listFiles
            String l1;
            try {
                File[] js = new File(paths[i]).listFiles();
                l1 = js == null ? "Java: null(拦)" : (js.length == 0 ? "Java: 空数组" : "Java: " + js.length + "项");
            } catch (Throwable t) { l1 = "Java: 异常 " + t.getMessage(); }
            sb.append("  ").append(l1).append("\n");
            // 层2+3: native
            String l23;
            try { l23 = com.pigpress.core.fs.EnumProbe.nativeProbe(paths[i]); }
            catch (Throwable t) { l23 = "native异常: " + t; }
            sb.append("  ").append(l23).append("\n\n");
        }
        sb.append("判读: 任一零宽变体成功=漏洞在,照抄MT方案(路径混淆层自动加零宽); 全EACCES=已封堵(只剩Shizuku/root路)");
        final String report = sb.toString();

        new AlertDialog.Builder(this)
                .setTitle("🔬 六路探针 — dev278/282")
                .setMessage(report)
                .setPositiveButton("好的", null)
                .setNeutralButton("复制", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(CLIPBOARD_SERVICE);
                    cm.setText(report);
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("🔬 零宽直达", (d, w) -> showZeroWidthDirectProbe())
                .show();
        // LogSession 双写（官方调试通道）
        try { com.pigpress.core.LogSession.write("🔬 六路探针 dev278\n" + report); } catch (Throwable ignored) {}
    }

    /**
     * dev282: 零宽直达探针——六路探针 12-12 回传定案"零宽 opendir 通但 readdir 空"，
     * 枚举层是第二道闸。MT 路线不靠 readdir：包名合成列表 + 零宽直达已知子路径。
     * 本探针用自家包当锚点定案直达读写是否活：
     *   ①普通路径往自家 Android/data/files 写锚点文件（自家包自家目录，必有权）
     *   ②零宽三变体 open 读锚点 → 读到内容 = 直达读取通 = MT 同款通道在 ColorOS 15 活着
     *   ③零宽 stat 自家 files 子目录
     *   ④零宽写探针文件 → 完整读写通
     * 判读矩阵：读+stat+写全通 = 通道定案（枚举空不挡直达）；stat 通读不通 = 元数据层通；
     *          全不通 = FUSE 对读也拦，零宽路死（只剩 shell/root/OPPO provider）。
     */
    private void showZeroWidthDirectProbe() {
        executor.execute(() -> {
            StringBuilder r = new StringBuilder();
            String selfPkg = getPackageName();
            String storage = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
            String plainBase = storage + "/Android/data/" + selfPkg;
            r.append("锚点包: ").append(selfPkg).append("（自家包自家目录）\n\n");

            // ① 普通路径写锚点
            String anchorContent = "anchor_" + System.currentTimeMillis();
            File anchor = new File(plainBase, "files/probe_anchor.txt");
            boolean anchorOk = false;
            try {
                anchor.getParentFile().mkdirs();
                java.io.FileWriter fw = new java.io.FileWriter(anchor);
                fw.write(anchorContent); fw.close();
                anchorOk = anchor.exists() && anchor.length() > 0;
            } catch (Throwable t) { r.append("锚点写入异常: ").append(t).append("\n"); }
            r.append("【① 普通路径写锚点】").append(anchorOk ? "✓ 成功" : "✗ 失败——自家包都被拦,实验中止")
             .append("\n  ").append(anchor.getAbsolutePath()).append("\n\n");
            try { com.pigpress.core.LogSession.write("🔬 零宽直达 dev282\n" + r); } catch (Throwable ignored) {}
            if (!anchorOk) {
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("🔬 零宽直达 — dev282")
                        .setMessage(r.toString())
                        .setPositiveButton("好的", null).show());
                return;
            }

            // ②③④ 零宽三变体读/stat/写
            String[] zwName = {"零宽A U+200B", "零宽B U+200D", "零宽C U+200C"};
            String[] zwChar = {"\u200B", "\u200D", "\u200C"};
            int readOk = 0, statOk = 0, writeOk = 0;
            for (int v = 0; v < 3; v++) {
                String zwBase = storage + "/Android" + zwChar[v] + "/data/" + selfPkg;
                // ② 读
                String got = null;
                try (java.io.FileInputStream fis = new java.io.FileInputStream(
                        new File(zwBase, "files/probe_anchor.txt"))) {
                    byte[] buf = new byte[64];
                    int n = fis.read(buf);
                    got = n > 0 ? new String(buf, 0, n) : "";
                } catch (Throwable t) { got = "异常:" + t.getClass().getSimpleName(); }
                boolean rOk = got != null && got.startsWith("anchor_");
                if (rOk) readOk++;
                r.append("【② ").append(zwName[v]).append(" 读锚点】")
                 .append(rOk ? "✓ 读到内容！" : "✗ " + got).append("\n");
                // ③ stat 子目录
                boolean sOk;
                try { sOk = new File(zwBase, "files").isDirectory(); }
                catch (Throwable t) { sOk = false; }
                if (sOk) statOk++;
                r.append("【③ ").append(zwName[v]).append(" stat files】")
                 .append(sOk ? "✓ 通" : "✗ 不通").append("\n");
                // ④ 写
                boolean wOk = false;
                try {
                    File wf = new File(zwBase, "files/probe_write_" + v + ".txt");
                    java.io.FileWriter fw = new java.io.FileWriter(wf);
                    fw.write("zw" + v); fw.close();
                    wOk = wf.exists();
                } catch (Throwable t) { wOk = false; }
                if (wOk) writeOk++;
                r.append("【④ ").append(zwName[v]).append(" 写探针】")
                 .append(wOk ? "✓ 通" : "✗ 不通").append("\n\n");
            }

            // 判读
            r.append("═══ 判读 ═══\n");
            if (readOk > 0 && writeOk > 0) {
                r.append("✅ 零宽直达读取+写入全通（").append(readOk).append("/3 读, ").append(writeOk).append("/3 写）\n")
                 .append("→ 通道定案：readdir 空只是枚举层闸，直达访问在 ColorOS 15 完全可用！\n")
                 .append("→ 落地方案 = dev269 包名合成列表 + 路径零宽混淆层（MT 同款），下一步焊进文件浏览。");
            } else if (statOk > 0) {
                r.append("⚠ 半通：stat 通（").append(statOk).append("/3）但读/写不通——FUSE 放行元数据拦数据。\n")
                 .append("→ 零宽路只能探存在性，内容访问还得 shell/OPPO provider 路。");
            } else {
                r.append("❌ 全不通：opendir 通是假象（FUSE 返回空句柄），读/stat/写全拦。\n")
                 .append("→ 零宽路死。剩 shell（内嵌 adb）/OPPO 文件管理授权两路。");
            }

            // 清锚点
            try { anchor.delete(); } catch (Throwable ignored) {}

            final String report = r.toString();
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("🔬 零宽直达 — dev282")
                    .setMessage(report)
                    .setPositiveButton("好的", null)
                    .setNeutralButton("复制", (d, w) -> {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                getSystemService(CLIPBOARD_SERVICE);
                        cm.setText(report);
                        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                    })
                    .show());
            try { com.pigpress.core.LogSession.write("🔬 零宽直达 dev282\n" + report); } catch (Throwable ignored) {}
        });
    }

    /**
     * dev269: 包名合成 Android/data 列表——MT 真路线复刻：
     * getInstalledPackages 拿包名 → File(base,pkg) exists() 探测 → 命中的做成目录条目。
     * exists() 若全 miss（FUSE 连已知路径都拦）→ 返回空，自动落回 SAF/引导路线。
     * dev270: 抽出 listAndroidDataDirs（返回 File）供搜索遍历器共用。
     */
    private List<FileItem> listAndroidDataByPackages(File base) {
        List<FileItem> out = new ArrayList<>();
        for (File sub : listAndroidDataDirs(base)) {
            out.add(new FileItem(sub, null, true, 0, sub.lastModified()));
        }
        return out;
    }

    /** dev276: 包目录下标准子目录合成——files/cache/code_cache/noindex + app_webview 等系统/常见目录
     *  局限：应用自建的非标准名目录合成不到（FUSE 拦枚举无法穷举），标准目录覆盖用户数据主战场 */
    private static final String[] PKG_STD_SUBDIRS = {
            "files", "cache", "code_cache", "noindex",
            "app_webview", "app_textures", "app_bugreport", "app_libs", "app_flutter", "app_dex"
    };

    private List<FileItem> listPkgStdSubdirs(File pkgDir) {
        List<FileItem> out = new ArrayList<>();
        for (String name : PKG_STD_SUBDIRS) {
            File sub = new File(pkgDir, name);
            // dev287: 无条件合成——12-13 录屏实锤系统包（ims/uwb）子目录连 exists() 都被
            // FUSE 探测层拦（返回 false），exists 前置导致合成 0 项→弹窗轰炸→"空目录"。
            // 包名层已知真实存在（dev269 命中），标准子目录无条件列出，点进去零宽读真内容。
            try {
                if (sub.isDirectory()) {
                    out.add(new FileItem(sub, null, true, 0, sub.lastModified()));
                } else {
                    out.add(new FileItem(sub, null, true, 0, 0));
                }
            } catch (Throwable ignored) {
                out.add(new FileItem(sub, null, true, 0, 0));
            }
        }
        return out;
    }

    /** dev270: 包名合成 Android/data 子目录（File 版）——浏览层与搜索遍历器共用 */
    private List<File> listAndroidDataDirs(File base) {
        List<File> out = new ArrayList<>();
        try {
            List<android.content.pm.PackageInfo> pkgs = getPackageManager().getInstalledPackages(0);
            for (android.content.pm.PackageInfo pi : pkgs) {
                File sub = new File(base, pi.packageName);
                if (sub.exists()) out.add(sub);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** dev268: 能否看见全部应用——getInstalledPackages 只返回自己 = 被限（ColorOS 应用列表开关关） */
    private boolean canListApps() {
        try {
            return getPackageManager().getInstalledPackages(0).size() > 1;
        } catch (Throwable t) { return false; }
    }

    /** dev268: ColorOS「读取应用列表」引导——破案实测：MT 靠这个权限进的 Android/data，SAF 反而堵死 */
    private void showQueryAllPackagesGuide(File dir) {
        new AlertDialog.Builder(this)
                .setTitle("🔑 ColorOS 用户：开关在这里")
                .setMessage("破案了：ColorOS 把 Android/data 的访问和应用列表权限挂钩——"
                        + "开了它，PigPress 就能像 MT 一样直接进 Android/data。\n\n"
                        + "操作：系统设置 → 应用管理 → PigPress → 权限 → 「读取应用列表」→ 允许\n"
                        + "（本机 MT 管理器实测已开此项）\n\n"
                        + "打开后回到 PigPress 重新进 Android/data 即可，无需重启。")
                .setNegativeButton("暂不", null)
                .setPositiveButton("去设置", (d, w) -> {
                    try {
                        // ColorOS 的应用详情页
                        android.content.Intent i = new android.content.Intent(
                                "com.android.settings.action.APP_SETTINGS_LEVEL");
                        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        try {
                            i.putExtra(":settings:show_args", "app_perms_summary");
                            i.putExtra("app_package", getPackageName());
                            startActivity(i);
                        } catch (Throwable inner) {
                            // 通用兜底：本应用详情页
                            android.content.Intent fb = new android.content.Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.fromParts("package", getPackageName(), null));
                            fb.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(fb);
                        }
                    } catch (Throwable t) {
                        Toast.makeText(this, "打开设置失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .show();
    }

    private String safAuthAskedFor;

    private void showSafAuthDialog(File dir) {
        new AlertDialog.Builder(this)
                .setTitle("🔒 Android/data 受系统保护")
                .setMessage("Android 11+ 禁止普通 App 枚举 Android/data（所有文件权限也拿不到），"
                        + "显示为空是系统行为不是 PigPress 的问题。\n\n"
                        + "「去授权」会打开系统授权页并自动定位到该应用目录（MT 管理器同款姿势），"
                        + "进去后直接点底部「使用此文件夹」即可——只授权这一个应用，安全可控。\n"
                        + "若系统页提示无法选择该文件夹，按返回退到「内部存储/手机存储」根目录，"
                        + "点「使用此文件夹」拿全盘授权，PigPress 会自己接通。\n\n"
                        + "以系统页实际放行为准。")
                .setNegativeButton("暂不", null)
                .setPositiveButton("去授权", (d, w) -> {
                    try {
                        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
                        // dev286: INITIAL_URI 按 dir 深度直指——12-12 真机实证 ColorOS 15 保护名单
                        // 只卡 Android/、data 两层（com 以下全放行），"按包授权"（MT 2.26.12 同款）：
                        // dir 在包内 → 直指该包；data 根 → 指 data 层（多半降落不准，但保底）
                        String pkg = com.pigpress.core.fs.SafBridge.pkgOf(dir);
                        String initDocId = pkg != null ? "primary:Android/data/" + pkg : "primary:Android/data";
                        i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                                android.provider.DocumentsContract.buildDocumentUri(
                                        "com.android.externalstorage.documents", initDocId));
                        // dev285: flags 195 = READ|WRITE|PERSISTABLE|PREFIX（MT 2.26.12 静态分析实证值，
                        // PREFIX grant 允许树内子路径免再授权；PERSISTABLE 允许重启后保留）
                        i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                | android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                | android.content.Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                        if (reusePersistedGrant(dir)) return; // dev293h: 存量授权命中则免授权页
                        startActivityForResult(i, 9527);
                    } catch (Throwable t) {
                        Toast.makeText(this, "授权页打开失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton("🔬 探针", (d, w) -> showOppoAuthProbe())
                .show();
    }

    /**
     * dev280: OPPO 文件管理授权通道探针（骇爪第十五轮回执·钩子①定案工具）——
     * MT 2.26.12 的 ColorOS 17 修法 = ACTION_OPEN_DOCUMENT_TREE + setPackage 点名品牌文件管理
     * 弹授权框（MT 安装包静态分析实证）。本探针四步定案第四通道（OPPO DocumentsProvider SAF）：
     *   ① 谁响应 OPEN_DOCUMENT_TREE（queryIntentActivities，不带点名）
     *   ② 品牌文件管理包存在性（coloros/oneplus/oplus/opponet/一加 文档 + google/android documentsui）
     *   ③ 文件管理的 DocumentsProvider authority（GET_PROVIDERS，验 XDA 帖 DFM_PROVIDER 线索）
     *   ④ 真授权测试按钮：按品牌点名发 intent（requestCode 9527 复用现有 SAF 回调链——
     *      授权成功自动 takePersistableUriPermission + SafBridge 接通 + probeSafDataChannel）
     * ColorOS 15/16 是否放行 = 回传日志定案（决定第四通道覆盖面）。
     */
    private void showOppoAuthProbe() {
        StringBuilder sb = new StringBuilder();
        sb.append("ROM: ").append(android.os.Build.MANUFACTURER).append(" ").append(android.os.Build.MODEL)
          .append(" / Android ").append(android.os.Build.VERSION.RELEASE).append("\n\n");

        // ① 谁响应"选目录"
        sb.append("【① 响应 OPEN_DOCUMENT_TREE 的应用】\n");
        try {
            java.util.List<android.content.pm.ResolveInfo> acts = getPackageManager()
                    .queryIntentActivities(new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE), 0);
            if (acts.isEmpty()) sb.append("  （无）\n");
            for (android.content.pm.ResolveInfo ri : acts) {
                sb.append("  • ").append(ri.activityInfo != null && ri.activityInfo.packageName != null
                        ? ri.activityInfo.packageName : "?").append('\n');
            }
        } catch (Throwable t) { sb.append("  查询异常: ").append(t.getClass().getSimpleName()).append('\n'); }

        // ② 品牌文件管理 / 系统选择器包存在性
        sb.append("\n【② 关键包存在性】\n");
        String[] pkgs = {"com.coloros.filemanager", "com.oneplus.filemanager", "com.oplus.filemanager",
                "com.oppo.filemanager", "com.google.android.documentsui", "com.android.documentsui",
                "com.android.externalstorage.documents"};
        java.util.List<String> present = new ArrayList<>();
        for (String p : pkgs) {
            boolean ok;
            try { getPackageManager().getPackageInfo(p, 0); ok = true; }
            catch (Throwable t) { ok = false; }
            sb.append("  ").append(ok ? "✓" : "✗").append(' ').append(p).append('\n');
            if (ok) present.add(p);
        }

        // ③ 文件管理系 provider authority（DFM_PROVIDER 线索验证）
        sb.append("\n【③ 品牌文件管理的 DocumentsProvider】\n");
        boolean anyProv = false;
        for (String p : present) {
            if (!p.contains("filemanager") && !p.contains("documentsui")) continue;
            try {
                android.content.pm.PackageInfo pi = getPackageManager()
                        .getPackageInfo(p, android.content.pm.PackageManager.GET_PROVIDERS);
                if (pi.providers != null) {
                    for (android.content.pm.ProviderInfo pr : pi.providers) {
                        if (pr.authority == null) continue;
                        anyProv = true;
                        sb.append("  ").append(p).append("\n    authority: ").append(pr.authority)
                          .append("  export=").append(pr.exported).append('\n');
                    }
                }
            } catch (Throwable ignored) { }
        }
        if (!anyProv) sb.append("  （未查到可见 provider——可能被 getProviderInfo 权限挡，或不含文件型 provider）\n");

        sb.append("\n判读: ②出现品牌文件管理 + ④弹的是它且能选到 Android/data = 第四通道成立。\n")
          .append("ColorOS 15 上若 ④ 也能选到 data，第四通道覆盖 15+（不止 17）。");

        final String report = sb.toString();
        final String fTarget = present.contains("com.coloros.filemanager") ? "com.coloros.filemanager"
                : present.contains("com.oneplus.filemanager") ? "com.oneplus.filemanager"
                : present.contains("com.oplus.filemanager") ? "com.oplus.filemanager" : null;

        new AlertDialog.Builder(this)
                .setTitle("🔬 OPPO 授权探针 — dev280")
                .setMessage(report)
                .setPositiveButton("好的", null)
                .setNeutralButton("复制", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(CLIPBOARD_SERVICE);
                    cm.setText(report);
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(fTarget != null ? "④ 点名授权测试" : "④ 点名授权测试（未找到文件管理）", (d, w) -> {
                    try {
                        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
                        // MT 同款 flags: 195 = READ|WRITE|PERSISTABLE|PREFIX(子目录树语义)
                        i.setFlags(195);
                        if (fTarget != null) i.setPackage(fTarget);
                        i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                                android.provider.DocumentsContract.buildDocumentUri(
                                        "com.android.externalstorage.documents", "primary:Android/data"));
                        if (reusePersistedGrant(null)) return; // dev293h: 存量授权命中则免授权页（点名测试指 Android/data 根）
                        startActivityForResult(i, 9527);   // 复用现有回调链: 保存+接通+自动探测
                        try { com.pigpress.core.LogSession.write("🔬 dev280 OPPO 授权测试发起, setPackage=" + fTarget); } catch (Throwable ignored) {}
                    } catch (Throwable t) {
                        Toast.makeText(this, "点名失败: " + t.getMessage() + "（该应用可能不接 OPEN_DOCUMENT_TREE）", Toast.LENGTH_LONG).show();
                        try { com.pigpress.core.LogSession.write("🔬 dev280 OPPO 授权测试失败: " + t); } catch (Throwable ignored) {}
                    }
                })
                .show();
        try { com.pigpress.core.LogSession.write("🔬 OPPO 授权探针 dev280\n" + report); } catch (Throwable ignored) {}
    }

    private File[] listVisible(File dir) {
        String p;
        try { p = dir.getCanonicalPath(); } catch (Throwable t) { p = dir.getAbsolutePath(); }
        if (p.equals("/")) {
            // 根目录：部分 ROM 上 listFiles 返回空 — 探测标准根目录（对齐 MT 无 root 表现）
            String[] known = {"acct", "apex", "bin", "bugreports", "cache", "config", "d",
                "data", "debug_ramdisk", "dev", "etc", "linkerconfig", "metadata",
                "mnt", "odm", "odm_dlkm", "oem", "postinstall", "proc", "product",
                "sdcard", "second_stage_res", "storage", "system", "system_ext", "vendor"};
            java.util.List<File> roots = new java.util.ArrayList<>();
            for (String k : known) {
                File f = new File("/", k);
                if (f.exists()) roots.add(f);
            }
            if (!roots.isEmpty()) return roots.toArray(new File[0]);
        } else if (p.equals("/storage/emulated")) {
            // 多用户：0=机主, 999=工作资料, 10=副用户 — 探测存在的
            java.util.List<File> users = new java.util.ArrayList<>();
            for (String u : new String[]{"0", "10", "11", "999"}) {
                File f = new File("/storage/emulated", u);
                if (f.exists()) users.add(f);
            }
            if (!users.isEmpty()) return users.toArray(new File[0]);
        } else if (p.equals("/storage")) {
            java.util.LinkedHashSet<File> out = new java.util.LinkedHashSet<>();
            try {
                android.os.storage.StorageManager sm =
                    (android.os.storage.StorageManager) getSystemService(STORAGE_SERVICE);
                for (android.os.storage.StorageVolume v : sm.getStorageVolumes()) {
                    File d = (android.os.Build.VERSION.SDK_INT >= 30) ? v.getDirectory() : null;
                    if (d != null && d.exists()) out.add(d);
                }
            } catch (Throwable ignored) { }
            File emu0 = new File("/storage/emulated/0"); // 内置存储永远兜底
            if (emu0.exists()) out.add(emu0);
            if (!out.isEmpty()) return out.toArray(new File[0]);
        }
        File[] files = dir.listFiles();
        if (files != null && files.length > 0) return files;

        // listFiles 空 + 目录真实存在 → root shell 兜底（光速VM 等 root 环境，对齐 MT）
        if (dir.isDirectory()) {
            Long last = suThrottle.get(p);
            long now = System.currentTimeMillis();
            if (last == null || now - last > 5000) { // 5 秒节流，防 inotify 刷新反复弹 su
                suThrottle.put(p, now);
                java.util.List<File> viaSu = listViaRootShell(dir);
                if (viaSu != null && !viaSu.isEmpty()) return viaSu.toArray(new File[0]);
            }
        }
        return files != null ? files : new File[0];
    }

    /** su -c ls 列举目录 — 有 root 时连 / 都能列，无 root 静默失败 */
    private java.util.List<File> listViaRootShell(File dir) {
        String[] candidates = {"su", "/system/xbin/su", "/system/bin/su"};
        String path = dir.getAbsolutePath().replace("'", "'\\''");
        for (String su : candidates) {
            Process proc = null;
            try {
                proc = new ProcessBuilder(su, "-c", "ls -1A '" + path + "'")
                    .redirectErrorStream(true).start();
                java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream()));
                java.util.List<File> out = new java.util.ArrayList<>();
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty() && !line.contains("not found") && !line.contains("denied"))
                        out.add(new File(dir, line));
                }
                boolean exited = proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
                if (exited && proc.exitValue() == 0 && !out.isEmpty()) return out;
            } catch (Throwable ignored) {
                // su 不存在 / 被拒绝 / 超时 — 换下一个候选
            } finally {
                if (proc != null) proc.destroy();
            }
        }
        return null;
    }

    /** 点击顶栏路径：手动编辑并跳转（所有视图可用） */
    private void showPathJumpDialog() {
        File cur = (viewMode == ViewMode.MT_MANAGER)
            ? (activePanel == 0 ? dirLeft : dirRight) : currentDir;
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(cur != null ? cur.getAbsolutePath() : "/");
        input.setSelection(input.getText().length());

        // 书签列表（JSON 数组存在 prefs）
        List<String> bookmarks = new ArrayList<>();
        try {
            org.json.JSONArray arr = new org.json.JSONArray(
                    settingsPrefs().getString("bookmarks", "[]"));
            for (int i = 0; i < arr.length(); i++) bookmarks.add(arr.getString(i));
        } catch (Exception ignored) {}

        List<String> items = new ArrayList<>();
        List<Runnable> handlers = new ArrayList<>();
        for (String b : bookmarks) {
            items.add("★ " + b);
            handlers.add(() -> {
                File f = new File(b);
                if (!f.isDirectory()) { Toast.makeText(this, "目录不存在: " + b, Toast.LENGTH_SHORT).show(); return; }
                if (viewMode == ViewMode.MT_MANAGER) {
                    if (activePanel == 0) { dirLeft = f; loadDualPaneLeft(); }
                    else { dirRight = f; loadDualPaneRight(); }
                    updatePathBar();
                } else loadDirectory(f);
            });
        }
        if (cur != null && !bookmarks.contains(cur.getAbsolutePath())) {
            items.add("＋ 收藏当前目录");
            handlers.add(() -> {
                try {
                    org.json.JSONArray arr = new org.json.JSONArray(
                            settingsPrefs().getString("bookmarks", "[]"));
                    arr.put(cur.getAbsolutePath());
                    settingsPrefs().edit().putString("bookmarks", arr.toString()).apply();
                    Toast.makeText(this, "已收藏: " + cur.getAbsolutePath(), Toast.LENGTH_SHORT).show();
                } catch (Exception ignored) {}
            });
        }
        if (!bookmarks.isEmpty()) {
            items.add("🗑 管理书签");
            handlers.add(() -> {
                boolean[] checked = new boolean[bookmarks.size()];
                new AlertDialog.Builder(this)
                    .setTitle("移除书签（勾选后确定）")
                    .setMultiChoiceItems(bookmarks.toArray(new String[0]), checked, (d, w, c) -> checked[w] = c)
                    .setPositiveButton("移除", (d, w) -> {
                        org.json.JSONArray arr = new org.json.JSONArray();
                        for (int i = 0; i < bookmarks.size(); i++)
                            if (!checked[i]) arr.put(bookmarks.get(i));
                        settingsPrefs().edit().putString("bookmarks", arr.toString()).apply();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            });
        }

        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle("跳转到路径")
            .setView(input)
            .setPositiveButton("跳转", (d, w) -> {
                String p = input.getText().toString().trim();
                if (p.isEmpty()) return;
                File f = new File(p);
                if (!f.exists()) {
                    Toast.makeText(this, "路径不存在: " + p, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!f.isDirectory()) f = f.getParentFile(); // 指到文件则跳其所在目录
                if (viewMode == ViewMode.MT_MANAGER) {
                    if (activePanel == 0) { dirLeft = f; loadDualPaneLeft(); }
                    else { dirRight = f; loadDualPaneRight(); }
                    updatePathBar();
                } else {
                    loadDirectory(f);
                }
            })
            .setNegativeButton("取消", null);
        if (!items.isEmpty()) {
            b.setNeutralButton(items.size() + " 个书签 ▾", (d, w) -> new AlertDialog.Builder(this)
                .setTitle("书签")
                .setItems(items.toArray(new String[0]), (dd, which) -> handlers.get(which).run())
                .setNegativeButton("关闭", null)
                .show());
        }
        b.show();
    }

    private void updatePathBar() {
        if (viewMode == ViewMode.MT_MANAGER) {
            File active = activePanel == 0 ? dirLeft : dirRight;
            tvCurrentPath.setText(active != null ? active.getAbsolutePath() : "/");
            btnSwap.setVisibility(View.VISIBLE);
            updatePanelChrome();
        } else if (inArchive()) {
            // v1.47.40: 包内——标题栏显示 包名/子路径（MT同款）
            tvCurrentPath.setText(archPkg.getName() + "/"
                    + (archPrefix.isEmpty() ? "" : archPrefix));
            if (btnSwap != null) btnSwap.setVisibility(View.GONE);
        } else {
            // dev283: 路径栏剥零宽——零宽混淆只服务 FUSE 穿透，显示给用户的必须干净
            String shown = currentDir != null ? currentDir.getAbsolutePath() : "/";
            tvCurrentPath.setText(com.pigpress.core.fs.ZwPath.strip(shown));
            if (btnSwap != null) btnSwap.setVisibility(View.GONE);
        }
    }

    // ██████████████████████████████████████████████████
    // ===== 单面板文件浏览 =====
    // ██████████████████████████████████████████████████

    /** dev273: 搜索定位目标（loadDirectory 后滚动+闪烁） */
    private String pendingScrollTarget;

    /** dev273: 列表项高亮闪烁（搜索定位用）——背景色闪 3 下 */
    private void flashItem(int pos) {
        try {
            androidx.recyclerview.widget.RecyclerView.ViewHolder vh =
                    recyclerView.findViewHolderForAdapterPosition(pos);
            if (vh == null) return;
            final android.view.View v = vh.itemView;
            final int orig = 0;
            final int hl = android.graphics.Color.argb(140, 255, 193, 7); // 琥珀高亮
            v.setBackgroundColor(hl);
            v.postDelayed(() -> { v.setBackgroundColor(orig);
                v.postDelayed(() -> { v.setBackgroundColor(hl);
                    v.postDelayed(() -> v.setBackgroundColor(orig), 250); }, 250); }, 250);
        } catch (Throwable ignored) {}
    }

    private void loadDirectory(File dir) {
        if (inSelectionMode) exitSelectionMode();
        // dev283: 零宽根还原——零宽 parent 链走到 Android/data 层时剥回普通路径
        // （根枚举走包名合成，零宽根上 SAF/包名合成判定都会失灵）
        if (dir != null && com.pigpress.core.fs.ZwPath.hasZw(dir.getAbsolutePath())) {
            String stripped = com.pigpress.core.fs.ZwPath.strip(dir.getAbsolutePath());
            if (stripped.endsWith("/Android/data")) dir = new File(stripped);
        }
        if (inArchive()) { archPkg = null; archEntries = null; archPrefix = ""; archPathMap.clear(); }
        currentDir = dir;
        List<FileItem> items = safOverlay(dir, sortFiles(listVisible(dir)));
        fileAdapter.setItems(items);
        updatePathBar();
        // dev273: 搜索定位——滚动到目标文件并高亮闪烁
        if (pendingScrollTarget != null) {
            final String target = pendingScrollTarget;
            pendingScrollTarget = null;
            for (int i = 0; i < items.size(); i++) {
                if (target.equals(items.get(i).getName())) {
                    final int pos = i;
                    recyclerView.scrollToPosition(pos);
                    recyclerView.postDelayed(() -> flashItem(pos), 350);
                    break;
                }
            }
        }

        tvEmpty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);

        // 单击 = 进入文件夹 / 多选模式切换选中
        fileAdapter.setOnItemClickListener(item -> {
            onFileClick(item, fileAdapter);
        });

        // 长按 = 进入多选模式
        fileAdapter.setOnItemLongClickListener(item -> handleLongPressOnce(item, fileAdapter));

        // 目录变了 → 重挂 inotify 监听
        reattachWatchers();
    }

    private void goUp() {
        if (inSelectionMode) { exitSelectionMode(); return; }
        // v1.47.40: 包内浏览——↑ 逐级上移，包根再上退出包
        if (inArchive() && viewMode != ViewMode.MT_MANAGER) { upArchive(); return; }
        if (viewMode == ViewMode.MT_MANAGER) {
            File cur = activePanel == 0 ? dirLeft : dirRight;
            if (cur != null && cur.getParentFile() != null) {
                File up = cur.getParentFile();
                // dev283: 零宽根还原（同 loadDirectory）
                if (com.pigpress.core.fs.ZwPath.hasZw(up.getAbsolutePath())
                        && com.pigpress.core.fs.ZwPath.strip(up.getAbsolutePath()).endsWith("/Android/data"))
                    up = new File(com.pigpress.core.fs.ZwPath.strip(up.getAbsolutePath()));
                if (activePanel == 0) { dirLeft = up; loadDualPaneLeft(); }
                else { dirRight = up; loadDualPaneRight(); }
                updatePathBar();
            }
            return;
        }
        if (currentDir != null && currentDir.getParentFile() != null) {
            loadDirectory(currentDir.getParentFile());
        }
    }

    /** dev263: SAF 授权回调——持久化 Android/data tree URI 并刷新 */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 9527) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try {
                    android.net.Uri tree = data.getData();
                    int takeFlags = data.getFlags() & (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    try { takeFlags |= android.content.Intent.FLAG_GRANT_PREFIX_URI_PERMISSION; } catch (Throwable ignored) {}
                    getContentResolver().takePersistableUriPermission(tree, takeFlags);
                    // dev286: 按包授权分流——tree docId 含 Android/data/<pkg> 且非 data 根 → 存按包表
                    // （12-12 实证：Android/、data 层被保护名单卡死授权，只有包级及以下可授权）
                    String treeDoc = tree.toString();
                    String pkgAuth = null;
                    if (treeDoc.contains("Android%2Fdata%2F") || treeDoc.contains("Android/data/")) {
                        String seg = treeDoc.contains("Android%2Fdata%2F")
                                ? treeDoc.substring(treeDoc.indexOf("Android%2Fdata%2F") + "Android%2Fdata%2F".length())
                                : treeDoc.substring(treeDoc.indexOf("Android/data/") + "Android/data/".length());
                        seg = java.net.URLDecoder.decode(seg, "UTF-8");
                        if (!seg.isEmpty()) pkgAuth = seg.contains("/") ? seg.substring(0, seg.indexOf('/')) : seg;
                    }
                    if (pkgAuth != null) {
                        com.pigpress.core.fs.SafBridge.saveTreeUriForPackage(this, pkgAuth, tree);
                        Toast.makeText(this, "已授权包: " + pkgAuth + " ✓ 正在接通…", Toast.LENGTH_LONG).show();
                        try { com.pigpress.core.LogSession.write("🔓 dev286 按包授权: " + pkgAuth + " tree=" + tree); } catch (Throwable ignored) {}
                    } else {
                        com.pigpress.core.fs.SafBridge.saveTreeUri(this, tree);
                    }
                    // dev266: 根授权路线（ColorOS 封 Android/data 时用户授权内部存储根）——
                    // tree 权限是子树语义，根授权下拼 primary:Android/data/... docId 照常访问
                    boolean coversData = pkgAuth != null || com.pigpress.core.fs.SafBridge.isDataCapableTree(tree);
                    if (pkgAuth == null) {
                        Toast.makeText(this, coversData ? "授权成功 ✓ 正在探测 Android/data 通道…"
                                        : ("已授权: " + tree + "（不含存储根，Android/data 可能不通）"),
                                Toast.LENGTH_LONG).show();
                    }
                    // dev267: 授权后自动探测 provider 对 Android/data 的真实反应（诊断探针，截图回传定位堵点）
                    if (coversData && pkgAuth == null) probeSafDataChannel();
                    if (currentDir != null && com.pigpress.core.fs.SafBridge.inManagedTree(currentDir)) loadDirectory(currentDir);
                    if (viewMode == ViewMode.MT_MANAGER) {
                        if (dirLeft != null && com.pigpress.core.fs.SafBridge.inManagedTree(dirLeft)) loadDualPaneLeft();
                        if (dirRight != null && com.pigpress.core.fs.SafBridge.inManagedTree(dirRight)) loadDualPaneRight();
                    }
                } catch (Throwable t) {
                    Toast.makeText(this, "授权保存失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            } else {
                Toast.makeText(this, "未授权——若系统页不允许选中 Android/data，说明 ROM 已封死 SAF 通道，只能借道自带文件管理", Toast.LENGTH_LONG).show();
            }
        }
    }

    /**
     * dev267: SAF Android/data 通道诊断探针——授权成功后自动跑，
     * 逐层试 provider 的真实反应，把异常类名/返回条数/ROM 版本弹成对话框供截图回传。
     * 堵点定位：query 层（枚举被拦）还是 open 层（读被拦）还是根本没拦（那问题在我方代码）。
     */
    /**
     * dev293h: SAF 存量授权复用（MT 2.26.13 同款思路）——系统撤掉 Android/data 授权入口后，
     * 之前拿到的 persistable 授权依然有效。发授权页前先翻存量，命中即免授权直达。
     */
    private boolean reusePersistedGrant(java.io.File dir) {
        try {
            String pkg = com.pigpress.core.fs.SafBridge.pkgOf(dir);
            java.util.List<android.content.UriPermission> perms = getContentResolver().getPersistedUriPermissions();
            android.net.Uri hit = null;
            if (perms != null) {
                for (android.content.UriPermission p : perms) {
                    if (!p.isReadPermission()) continue;
                    android.net.Uri u = p.getUri();
                    String str = String.valueOf(u);
                    boolean covers = pkg != null
                            ? (str.contains("Android%2Fdata%2F" + pkg) || str.contains("Android/data/" + pkg)
                               || com.pigpress.core.fs.SafBridge.isDataCapableTree(u))
                            : com.pigpress.core.fs.SafBridge.isDataCapableTree(u);
                    if (covers) { hit = u; break; }
                }
            }
            if (hit == null) return false;
            String treeDoc = hit.toString();
            String pkgAuth = null;
            if (treeDoc.contains("Android%2Fdata%2F") || treeDoc.contains("Android/data/")) {
                String seg = treeDoc.contains("Android%2Fdata%2F")
                        ? treeDoc.substring(treeDoc.indexOf("Android%2Fdata%2F") + "Android%2Fdata%2F".length())
                        : treeDoc.substring(treeDoc.indexOf("Android/data/") + "Android/data/".length());
                seg = java.net.URLDecoder.decode(seg, "UTF-8");
                if (!seg.isEmpty()) pkgAuth = seg.contains("/") ? seg.substring(0, seg.indexOf('/')) : seg;
            }
            if (pkgAuth != null) com.pigpress.core.fs.SafBridge.saveTreeUriForPackage(this, pkgAuth, hit);
            else com.pigpress.core.fs.SafBridge.saveTreeUri(this, hit);
            Toast.makeText(this, "♻ 检测到存量授权，免重新授权直通" + (pkgAuth != null ? "（包: " + pkgAuth + "）" : ""), Toast.LENGTH_LONG).show();
            com.pigpress.core.LogSession.write("♻ dev293h SAF 存量授权复用: " + hit);
            if (currentDir != null && com.pigpress.core.fs.SafBridge.inManagedTree(currentDir)) loadDirectory(currentDir);
            if (viewMode == ViewMode.MT_MANAGER) {
                if (dirLeft != null && com.pigpress.core.fs.SafBridge.inManagedTree(dirLeft)) loadDualPaneLeft();
                if (dirRight != null && com.pigpress.core.fs.SafBridge.inManagedTree(dirRight)) loadDualPaneRight();
            }
            return true;
        } catch (Throwable t) {
            try { com.pigpress.core.LogSession.write("dev293h 存量授权复用失败: " + t); } catch (Throwable ignored) {}
            return false;
        }
    }

    private void probeSafDataChannel() {
        final String rom = android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " / Android " + android.os.Build.VERSION.RELEASE;
        executor.execute(() -> {
            StringBuilder r = new StringBuilder();
            r.append("ROM: ").append(rom).append("\n");
            android.net.Uri tree = com.pigpress.core.fs.SafBridge.getTreeUri(this);
            r.append("授权树: ").append(tree != null ? tree.toString() : "null").append("\n\n");
            String prov = "com.android.externalstorage.documents";

            // 探针1: query Android/data 子目录（枚举层）
            int n1 = -1; String e1 = null;
            try {
                android.net.Uri q = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                        tree, "primary:Android/data");
                try (android.database.Cursor c = getContentResolver().query(q, null, null, null, null)) {
                    n1 = c == null ? -1 : c.getCount();
                }
            } catch (Throwable t) { e1 = t.getClass().getSimpleName() + ": " + t.getMessage(); }
            r.append("① 枚举 Android/data（query）: ")
             .append(e1 != null ? "异常 " + e1 : (n1 < 0 ? "cursor null" : "成功 " + n1 + " 条")).append("\n");

            // 探针2: query 根（对照组——排除授权树本身失效）
            int n2 = -1; String e2 = null;
            try {
                android.net.Uri q = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                        tree, "primary:");
                try (android.database.Cursor c = getContentResolver().query(q, null, null, null, null)) {
                    n2 = c == null ? -1 : c.getCount();
                }
            } catch (Throwable t) { e2 = t.getClass().getSimpleName() + ": " + t.getMessage(); }
            r.append("② 枚举存储根（对照）: ")
             .append(e2 != null ? "异常 " + e2 : (n2 < 0 ? "cursor null" : "成功 " + n2 + " 条")).append("\n");

            // 探针3: query Android/data/com.x（子包层——FUSE 黑名单的关键判据）
            int n3 = -1; String e3 = null;
            try {
                android.net.Uri q = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                        tree, "primary:Android/data/com.android.providers.downloads");
                try (android.database.Cursor c = getContentResolver().query(q, null, null, null, null)) {
                    n3 = c == null ? -1 : c.getCount();
                }
            } catch (Throwable t) { e3 = t.getClass().getSimpleName() + ": " + t.getMessage(); }
            r.append("③ 枚举子包 com.android.providers.downloads: ")
             .append(e3 != null ? "异常 " + e3 : (n3 < 0 ? "cursor null" : "成功 " + n3 + " 条")).append("\n");

            // 探针4: 读文件（open 层）—— downloads/files/ 下随便挑一个已枚举文件
            String e4 = null; long size4 = -1;
            if (n3 > 0) {
                try {
                    android.net.Uri q = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                            tree, "primary:Android/data/com.android.providers.downloads/files");
                    try (android.database.Cursor c = getContentResolver().query(
                            q, new String[]{android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
                        while (c != null && c.moveToNext()) {
                            String mime = c.getString(1);
                            if (mime != null && !android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                                String docId = c.getString(0);
                                android.net.Uri doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, docId);
                                try (java.io.InputStream is = getContentResolver().openInputStream(doc)) {
                                    size4 = (is != null && is.read() >= 0) ? 1 : 0; // open 没抛 + 能读到字节 = 通
                                }
                                break;
                            }
                        }
                    }
                } catch (Throwable t) { e4 = t.getClass().getSimpleName() + ": " + t.getMessage(); }
            }
            r.append("④ 读子包文件（open）: ")
             .append(n3 <= 0 ? "（③未通，跳过）" : (e4 != null ? "异常 " + e4 : (size4 > 0 ? "成功，可读" : "空结果")));

            final String report = r.toString();
            runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this)
                    .setTitle("🔍 SAF 通道诊断报告")
                    .setMessage(report)
                    .setPositiveButton("好", null).show());
            appendLog("[SAF诊断]\n" + report);
        });
    }

    @Override
    public void onBackPressed() {
        // 如果在多选模式，先退出
        if (inSelectionMode) {
            exitSelectionMode();
            return;
        }
        if (viewMode == ViewMode.MT_MANAGER) {
            File cur = activePanel == 0 ? dirLeft : dirRight;
            File root = getStorageRoot();
            if (cur != null && cur.getParentFile() != null && !cur.equals(root)) {
                if (activePanel == 0) { dirLeft = cur.getParentFile(); loadDualPaneLeft(); }
                else { dirRight = cur.getParentFile(); loadDualPaneRight(); }
                updatePathBar();
            } else {
                super.onBackPressed();
            }
            return;
        }
        // v1.47.40: 包内返回 = 逐级上移，包根再按退出包
        if (inArchive()) {
            if (archPrefix.isEmpty() && archReturnDir != null
                    && archReturnDir.equals(getStorageRoot())) { super.onBackPressed(); return; }
            upArchive();
            return;
        }
        if (currentDir != null && currentDir.getParentFile() != null
                && !currentDir.equals(getStorageRoot())) {
            loadDirectory(currentDir.getParentFile());
        } else {
            super.onBackPressed();
        }
    }

    private void refreshCurrentDir() {
        if (viewMode == ViewMode.MT_MANAGER) {
            loadDualPaneLeft();
            loadDualPaneRight();
        } else if (currentDir != null) {
            loadDirectory(currentDir);
        }
    }

    // ██████████████████████████████████████████████████
    // ===== 任务控制 =====
    // ██████████████████████████████████████████████████

    /** 任务开始: 重置取消标志, 显示停止按钮 */
    private void onTaskStarted() {
        taskCancelled = false;
        // 前台服务保活 + 通知栏进度
        try { CompressTaskService.ensure(this); } catch (Throwable ignored) {}
        runOnUiThread(() -> {
            btnStopTask.setVisibility(View.VISIBLE);
            btnStopTask.setEnabled(true);
        });
    }

    /** 任务结束: 隐藏停止按钮 (取消或完成都会走到这) */
    private void onTaskFinished() {
        runOnUiThread(() -> btnStopTask.setVisibility(View.GONE));
    }

    /** 任务被取消时删除半成品输出文件, 防止用户误用不完整文件 */
    private void cleanupCancelledOutput(String outPath) {
        if (outPath == null) return;
        File f = new File(outPath);
        if (f.exists()) {
            if (f.isDirectory()) deleteRecursive(f);
            else if (f.delete()) appendLog("🗑 已删除半成品: " + f.getName());
        }
    }

    // ██████████████████████████████████████████████████
    // ===== 压缩对话框 =====
    // ██████████████████████████████████████████████████

    /** v1.47.37: 压缩对话框就地选的并行任务数（-1=自动扫描，-2=未打开过对话框走设置页） */
    int mDlgLanes = -2;

    private void showCompressDialog() {
        // dev246: 弹窗本体已迁出至 CompressDialogBuilder（巨石拆分①）
        CompressDialogBuilder.show(this);
    }


    void startCompress(List<FileItem> selected, Spinner spFormat,
            SeekBar[] sbLevel, Spinner[] spDict,
            SeekBar[] sbBitrate, android.widget.CheckBox[] sbWvHybrid, SeekBar[] sbWvBitrate, SeekBar[] sbQuality, SeekBar[] sbSpeed,
            SeekBar[] sbCrf, SeekBar[] sbAv1Speed,
            Spinner[] spSampleRate, Spinner[] spChannels,
            boolean[] coreSelected, CompressFormat[] formats, List<com.pigpress.core.algo.PigpackManager.PackInfo> packs, Spinner spVolume, String[] pwdHolder, boolean[] solidHolder, boolean eachFile, boolean deleteSource) {
                int fmtIndex = spFormat.getSelectedItemPosition();
                CompressFormat fmt = formats[fmtIndex];
                CompressFormat.FormatType type = fmt.getType();

                // 外部算法包：激活目标包（扩展名/名称路由由 handler 内部处理）
                if (fmt == CompressFormat.EXTERNAL_PACK && packs != null) {
                    // 统计 fmtIndex 之前有几个 EXTERNAL_PACK，得到该位置对应的包序号
                    int pIdx = 0;
                    for (int i = 0; i < fmtIndex && i < formats.length; i++) {
                        if (formats[i] == CompressFormat.EXTERNAL_PACK) pIdx++;
                    }
                    com.pigpress.core.format.ExternalAlgoHandler.activate(packs.get(pIdx));
                }

                CompressConfig.Builder builder = new CompressConfig.Builder().format(fmt);

                if (type == CompressFormat.FormatType.ARCHIVE) {
                    // 按格式读取真实级别
                    int level = 5;
                    if (sbLevel[0] != null) {
                        int progress = sbLevel[0].getProgress();
                        switch (fmt) {
                            case ZSTD:  level = progress + 1; break;  // 1-22
                            case LZ4:   level = progress + 1; break;  // 1-12
                            case GZIP:    level = progress + 1; break;  // 1-12 (libdeflate)
                            case BZIP2:   level = progress + 1; break;  // 1-9
                            case BROTLI: case KANZI: case FLAC: case WAVPACK:
                                          level = progress; break;       // 0-11 / 0-9 / 0-8 / 1-9 映射
                            case LZFSE: case Z: case SNAPPY: level = 1; break;         // 无级别
                            default:    level = progress; break;       // 0-9 (ZIP/7z/XZ/LZMA/ZPAQ)
                        }
                    }
                    int[] dictMB = {1, 4, 16, 64, 256};
                    int dictSize = spDict[0] != null ? dictMB[spDict[0].getSelectedItemPosition()] * 1024 * 1024 : 16 * 1024 * 1024;
                    builder.level(level).dictionarySize(dictSize);
                    // dev291: 7z 固实开关（APK 仓库模式）接线
                    if (fmt == CompressFormat.SEVEN_Z && solidHolder != null) {
                        builder.solidArchive(solidHolder[0]);
                    }
                    // v1.33.0 加密压缩 — 仅 ZIP/7z 有加密路由，其他格式忽略密码行
                    if ((fmt == CompressFormat.ZIP || fmt == CompressFormat.SEVEN_Z)
                            && pwdHolder != null && pwdHolder[0] != null && !pwdHolder[0].isEmpty()) {
                        builder.password(pwdHolder[0]);
                    }
                    // WavPack 混合模式（有损）接线
                    builder.wvHybrid(sbWvHybrid[0] != null && sbWvHybrid[0].isChecked());
                    if (sbWvBitrate[0] != null) builder.wvBitrate(sbWvBitrate[0].getProgress() + 32);
                    // v1.47.19: LRZIP 后端接线（设置页选，全局生效）
                    if (fmt == CompressFormat.LRZIP) {
                        builder.lrzipBackend(settingsPrefs().getString("lrzip_backend", "LZMA（默认）"));
                        builder.lrzipWindowMb(settingsPrefs().getInt("lrzip_window_mb", 0));
                    }
                    // Z 码宽设置接线："b9"/"b12"/"b14"/"b16" 强制覆盖，"跟随级别"=0
                    String zBitsPref = settingsPrefs().getString("z_bits", "跟随级别");
                    int zb = 0;
                    if (zBitsPref.startsWith("b")) { try { zb = Integer.parseInt(zBitsPref.substring(1)); } catch (Throwable ignored) {} }
                    if (zb > 0) builder.zBits(zb);
                } else if (type == CompressFormat.FormatType.AUDIO) {
                    int bitrate = sbBitrate[0] != null ? (sbBitrate[0].getProgress() + 16) * 1000 : 64000;
                    int[] rates = {8000, 12000, 16000, 24000, 48000};
                    int sampleRate = spSampleRate[0] != null ? rates[spSampleRate[0].getSelectedItemPosition()] : 48000;
                    int channels = spChannels[0] != null ? spChannels[0].getSelectedItemPosition() + 1 : 2;
                    builder.opusBitrate(bitrate).opusSampleRate(sampleRate).opusChannels(channels);
                } else if (type == CompressFormat.FormatType.IMAGE) {
                    int quality = sbQuality[0] != null ? sbQuality[0].getProgress() + 1 : 60;
                    int speed = sbSpeed[0] != null ? sbSpeed[0].getProgress() : 6;
                    builder.avifQuality(quality).avifSpeed(speed);
                } else if (type == CompressFormat.FormatType.VIDEO) {
                    int crf = sbCrf[0] != null ? sbCrf[0].getProgress() : 32;
                    int speed = sbAv1Speed[0] != null ? sbAv1Speed[0].getProgress() : 6;
                    builder.av1Crf(crf).av1Speed(speed);
                }

                // CPU 核心掩码
                int coreMask = 0;
                for (int i = 0; i < coreSelected.length; i++) {
                    if (coreSelected[i]) coreMask |= (1 << i);
                }
                builder.cpuCoreMask(coreMask);

                // 分卷大小（仅归档格式生效，7-Zip 式 .001 切分）
                if (type == CompressFormat.FormatType.ARCHIVE && spVolume != null
                        && spVolume.getSelectedItemPosition() > 0) {
                    long[] volBytes = {0, 1L << 20, 10L << 20, 50L << 20, 100L << 20, 500L << 20, 1L << 30};
                    builder.volumeSize(volBytes[spVolume.getSelectedItemPosition()]);
                }

                // 批量模式: 每个文件单独压缩 (仅归档格式且多文件)；并行任务数用对话框就地选择
                CompressConfig cfg = builder.build();
                final int dlgLanesSel = mDlgLanes == -2 ? readBatchLanes() : mDlgLanes;
                Runnable launch = () -> {
                    if (eachFile && selected.size() > 1
                            && type == CompressFormat.FormatType.ARCHIVE) {
                        doCompressBatch(selected, cfg, deleteSource, dlgLanesSel);
                    } else {
                        doCompress(selected, cfg, deleteSource);
                    }
                };

                // 内存护栏：高危配置先估内存，超标弹确认（auto 路数时先扫一次拿实际 lanes）
                int guardLanes = dlgLanesSel;
                if (guardLanes < 0) guardLanes = autoScanLanes(selected, cfg);
                if (checkMemoryGuard(cfg, guardLanes, launch)) launch.run();
    }

    /**
     * v1.47.32: PigChat"用 PigPress 极限压缩"跳转。
     * 定位文件目录 → 选中该文件 → 直接弹压缩对话框。
     */
    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // v1.47.44: PigPress 已在后台时 NEW_TASK 只提前台不送 intent——这里补收跳转
        handleJumpIntent(intent);
    }

    private void handleJumpIntent(android.content.Intent intent) {
        if (intent == null || !"com.pigpress.core.action.COMPRESS_PATH".equals(intent.getAction())) return;
        String path = intent.getStringExtra("compress_path");
        if (path == null) return;
        final File target = new File(path);
        if (!target.exists()) {
            Toast.makeText(this, "跳转文件不存在: " + target.getName(), Toast.LENGTH_LONG).show();
            return;
        }
        runOnUiThread(() -> {
            try {
                loadDirectory(target.getParentFile());
                boolean picked = false;
                for (FileItem it : fileAdapter.getItems()) {
                    if (it.getName().equals(target.getName())) { it.setSelected(true); picked = true; break; }
                }
                if (picked) showCompressDialog();
                else Toast.makeText(this, "已定位: " + target.getName(), Toast.LENGTH_SHORT).show();
            } catch (Throwable e) {
                Toast.makeText(this, "跳转处理失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    /** 设置 prefs 访问器（与 SettingsActivity 同一份 "settings"） */
    android.content.SharedPreferences settingsPrefs() {
        return getSharedPreferences("settings", MODE_PRIVATE);
    }

    /**
     * v1.33.0 压缩密码设置框 — 输入两次防手滑。确定不关框直到两次一致；
     * 「清除密码」回到不加密。ZIP→AES-256（WinZip 规格），7z→AES-256+头加密。
     */
    void showPasswordSetDialog(String[] holder, android.widget.Button btn) {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        final android.widget.EditText et1 = new android.widget.EditText(this);
        et1.setHint("密码");
        et1.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        et1.setSingleLine(true);
        box.addView(et1);
        final android.widget.EditText et2 = new android.widget.EditText(this);
        et2.setHint("再输一次（防手滑）");
        et2.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        et2.setSingleLine(true);
        box.addView(et2);

        androidx.appcompat.app.AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("🔒 设置压缩密码")
            .setMessage("ZIP：AES-256（WinZip 规格）\n7z：AES-256 + 文件名加密（列表都看不见）")
            .setView(box)
            .setPositiveButton("确定", null)
            .setNeutralButton("清除密码", null)
            .setNegativeButton("取消", null)
            .create();
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String p1 = et1.getText().toString();
                if (p1.isEmpty()) {
                    Toast.makeText(this, "密码为空 — 不加密请点「清除密码」", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!p1.equals(et2.getText().toString())) {
                    Toast.makeText(this, "两次输入不一致", Toast.LENGTH_SHORT).show();
                    return;
                }
                holder[0] = p1;
                btn.setText("🔒 密码：已设置（点此修改）");
                dlg.dismiss();
            });
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                holder[0] = null;
                et1.setText(""); et2.setText("");
                btn.setText("🔒 密码：未设置（点此加密）");
                dlg.dismiss();
            });
        });
        dlg.show();
    }

    /** v1.33.0 解压密码框 — 探测到加密包后要密码；取消则中止解压 */
    private void promptExtractPassword(String name, Runnable proceed) {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
            .setTitle("🔒 加密包")
            .setMessage("「" + name + "」已加密\n输入解压密码：")
            .setView(et)
            .setPositiveButton("解压", (d, w) -> {
                String pwd = et.getText().toString();
                if (pwd.isEmpty()) {
                    Toast.makeText(this, "密码为空，已取消解压", Toast.LENGTH_SHORT).show();
                    return;
                }
                com.pigpress.core.engine.ExtractOptions.password = pwd;
                proceed.run();
            })
            .setNegativeButton("取消", (d, w) ->
                appendLog("⏹ 已取消解压（未输入密码）: " + name))
            .show();
    }

    /**
     * 内存护栏（真·实装）— 高危配置压缩前预估内存，超过可用量 70% 时弹确认。
     * 必须在 UI 线程调用。返回 false 表示已弹确认框，用户点"继续"时执行 launch。
     */
    /** v1.47.35: 读批量并行路数。返回 -1 = 自动扫描；else 手动指定值（1-6） */
    int readBatchLanes() {
        String v;
        try { v = settingsPrefs().getString("batch_lanes", "auto"); } catch (Throwable e) { v = "auto"; }
        if ("auto".equals(v)) return -1;
        try { return Math.max(1, Math.min(Integer.parseInt(v), 6)); } catch (Throwable e) { return -1; }
    }

    /**
     * v1.47.35: 自动扫描路数——按 可用内存 / CPU 核数 / 文件数 / 格式重量 定 lanes。
     * 原则：轻量格式放开（每路预算 384MB），字典系按字典×线程折算，重型引擎保守 1-2 路。
     */
    private int autoScanLanes(List<FileItem> items, CompressConfig config) {
        int n = items.size();
        if (n <= 1) return 1;
        long availMB;
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            availMB = mi.availMem / (1024 * 1024);
        } catch (Throwable e) { return 1; }
        int cores = Runtime.getRuntime().availableProcessors();
        CompressFormat f = config.getFormat();
        int lanes;
        switch (f) {
            case CMIX:
                return 1; // 无商量：~2GB 模型，永不适并行
            case PAQ8: case LPAQ1: case LRZIP: case ZPAQ:
                // 重型：l7+/z4+/p7+ 前科在案，可用内存 <6GB 一律串行；≥6GB 最多 2 路
                if ((f == CompressFormat.LRZIP && config.getLevel() >= 7)
                        || (f == CompressFormat.ZPAQ && config.getLevel() >= 4)
                        || (f == CompressFormat.PAQ8 && config.getLevel() >= 7)) return 1;
                lanes = availMB >= 6144 ? 2 : 1;
                break;
            case XZ: case LZMA: case LZIP: case SEVEN_Z: {
                // v1.47.39: 小文件放宽——平均 <16MB 的文件大字典撑不满，按核数放开；
                // 大文件才按 每路线程×字典×8 折算（与护栏同口径 70% 红线）
                long total = 0;
                for (FileItem it : items) total += it.getSize();
                long avgMB = total / items.size() / (1024 * 1024);
                if (avgMB < 16) {
                    lanes = Math.min(6, cores);
                } else {
                    long dictMB = Math.max(8, config.getDictionarySize() / (1024 * 1024));
                    lanes = 0;
                    for (int l = 1; l <= 6; l++) {
                        int perLaneThr = Math.max(1, Math.min(cores, 4) / l);
                        long need = (long) l * (perLaneThr * dictMB * 8 + 128);
                        if (need <= availMB * 7 / 10) lanes = l; // 与护栏同一条 70% 红线
                    }
                }
                break;
            }
            default:
                // 轻量（gzip/zstd/brotli/lz4/z...）：核数与内存双封顶
                lanes = (int) Math.min(6, Math.min(cores, Math.max(1, availMB / 384)));
                break;
        }
        lanes = Math.max(1, Math.min(lanes, Math.min(n, 6)));
        appendLog("🔍 自动扫描: 可用 " + (availMB / 1024) + "GB · " + cores + " 核 · "
                + n + " 个文件 · " + f.getDisplayName() + " → " + lanes + " 路");
        return lanes;
    }

    private boolean checkMemoryGuard(CompressConfig config, int lanes, Runnable launch) {
        if (!settingsPrefs().getBoolean("mem_guard", true)) return true;
        long needMB;
        CompressFormat f = config.getFormat();
        switch (f) {
            case CMIX:  needMB = 2048; break;                              // 固定 ~2GB 模型+字典
            case LRZIP: needMB = config.getLevel() >= 7 ? 3072 : 0; break; // l7+ 有 OOM 前科
            case ZPAQ:  needMB = config.getLevel() >= 4 ? 1536 : 0; break;
            // v1.47.48: paq8px 官方口径 -1=583MB 每级约×1.4（-12=24583MB），按真曲线估
            case PAQ8: { long m = 583; for (int i = 1; i < Math.max(1, config.getLevel()); i++) m = m * 14 / 10;
              needMB = Math.min(m, 24583); }
            break;
            case XZ: case LZMA: case LZIP: case SEVEN_Z:
                long dictMB = config.getDictionarySize() / (1024 * 1024);
                // v1.17: XZ 大文件走 CLI 多线程，内存 ≈ 线程×字典×8
                if (f == CompressFormat.XZ) {
                    // v1.47.32: 并行分核时每路线程=核心÷路数，总内存 = 路数×每路(线程×字典×8)
                    int perLaneThr = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 4) / lanes);
                    needMB = lanes * (perLaneThr * Math.max(8, dictMB) * 8 + 128);
                } else {
                    needMB = (dictMB * 10 + 256) * lanes; // v1.47.32: 并行时每路独立字典
                }
                break;
            default: {
                // v1.47.36: 分级修正——只有真重型才拦。gzip/zstd/lz4/brotli/zip 等每路 ~100MB 级，正常放行
                boolean heavy;
                switch (f) {
                    case CMIX: case PAQ8: case LPAQ1: case ZPAQ:
                    case LRZIP: case BSC: // BWT 全块载入内存，按重型对待
                        heavy = true; break;
                    default:
                        heavy = false; // GZIP/ZOPFLI/ZIP/7z/BZIP2/BZIP3/LZ4/ZSTD/BROTLI/Kanzi/Z/LZOP/SNAPPY/PIGM...
                }
                if (heavy && lanes > 1) {
                    android.app.ActivityManager am0 =
                            (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                    android.app.ActivityManager.MemoryInfo mi0 = new android.app.ActivityManager.MemoryInfo();
                    am0.getMemoryInfo(mi0);
                    if (mi0.availMem / (1024 * 1024) < 4096) { // 粗门槛：可用<4GB 禁重型引擎并行
                        new AlertDialog.Builder(this)
                            .setTitle("⚠ 内存护栏")
                            .setMessage("当前批量并行 " + lanes + " 路 + 重型引擎(" + f.getDisplayName()
                                    + ")，内存必然爆炸。请把批量并行路数调回 1（串行），或换轻量格式。")
                            .setPositiveButton("知道了", null).show();
                        return false;
                    }
                }
                needMB = 256L * lanes; // 轻量引擎：每路 256MB 预算（含 JVM 开销余量），走统一 70% 红线
                break;
            }
        }
        android.app.ActivityManager am =
                (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        long availMB = mi.availMem / (1024 * 1024);
        if (needMB <= availMB * 7 / 10) return true;

        new AlertDialog.Builder(this)
            .setTitle("⚠ 内存护栏")
            .setMessage(String.format(java.util.Locale.CHINA,
                "预估此配置需要约 %,d MB 内存，当前可用约 %,d MB。\n\n"
                + "内存不足会 OOM 崩溃（lrzip l7+ 和 cmix 都有前科）。\n\n"
                + "确定要继续吗？", needMB, availMB))
            .setPositiveButton("继续", (d, w) -> launch.run())
            .setNegativeButton("取消", null)
            .show();
        return false;
    }

    /**
     * 批量压缩 — 每个文件单独压成一个压缩包，串行队列
     * 失败继续下一个，⏹ 可随时取消，结束后汇总
     */
    void doCompressBatch(List<FileItem> items, CompressConfig config, boolean deleteSource) {
        doCompressBatch(items, config, deleteSource, readBatchLanes());
    }

    private void doCompressBatch(List<FileItem> items, CompressConfig config, boolean deleteSource, int lanesOverride) {
        // v1.47.37: lanesOverride<0=自动扫描（内存/核数/文件数/格式），else 手动指定覆盖设置页
        int lanes = lanesOverride;
        if (lanes < 0) lanes = autoScanLanes(items, config);
        if (lanes > 1 && items.size() > 1) {
            doCompressBatchParallel(items, config, deleteSource, Math.min(lanes, 6));
            return;
        }
        doCompressBatchSerial(items, config, deleteSource, "批量压缩 " + items.size() + " 个 → " + config.getFormat().getDisplayName());
    }

    /** 把选中核心均分成 lanes 份（余数给前面的路），返回每路掩码 */
    private static int[] splitCoreMask(int mask, int lanes) {
        List<Integer> cores = new ArrayList<>();
        for (int i = 0; i < 32 && mask != 0; i++) if ((mask & (1 << i)) != 0) { cores.add(i); mask &= ~(1 << i); }
        int n = cores.size();
        int[] out = new int[lanes];
        for (int i = 0; i < n; i++) {
            int lane = i % lanes; // 轮转分配，余数自然落到前面的路
            out[lane] |= (1 << cores.get(i));
        }
        return out;
    }

    /** v1.47.39: 并行批量——动态领任务：所有路共享一个文件游标，空闲路自动领下一个（不再静态分堆） */
    private void doCompressBatchParallel(List<FileItem> items, CompressConfig config,
                                         boolean deleteSource, int lanes) {
        int allCores = Runtime.getRuntime().availableProcessors();
        int mask = config.getCpuCoreMask();
        if (mask == 0) mask = (allCores >= 32) ? -1 : ((1 << allCores) - 1); // 未选核=全核
        int coresInMask = Integer.bitCount(mask & 0xFFFF);
        int usableLanes = Math.max(1, Math.min(Math.min(lanes, 6), Math.min(items.size(), Math.max(1, coresInMask))));
        int[] masks = splitCoreMask(mask, usableLanes);
        appendLog("⚡ 并行压缩(动态领任务): " + items.size() + " 个文件 · " + usableLanes
                + " 路 · 空闲路自动领下一个");
        for (int lane = 0; lane < usableLanes; lane++) {
            final CompressConfig laneCfg = config.withCoreMask(masks[lane]);
            final int laneNo = lane + 1;
            final java.util.concurrent.atomic.AtomicInteger nextIdx = new java.util.concurrent.atomic.AtomicInteger(0);
            final long batchStart = System.currentTimeMillis();
            final int[] stats = new int[3]; // ok / fail / cancelled
            appendLog("  第" + laneNo + "路: 核心掩码 0x" + Integer.toHexString(masks[lane])
                    + " (" + Integer.bitCount(masks[lane]) + " 核)");
            com.pigpress.core.model.TaskQueue.get().submitParallel(
                "并行·第" + laneNo + "路 → " + config.getFormat().getDisplayName(),
                "共 " + items.size() + " 个文件动态分配",
                task -> {
                    onTaskStarted();
                    if (NativeLib.isLoaded()) NativeLib.setCpuAffinity(laneCfg.getCpuCoreMask());
                    runBatchFiles(task, nextIdx, items, laneCfg, deleteSource, stats, batchStart, "第" + laneNo + "路");
                    onTaskFinished();
                    runOnUiThread(() -> refreshCurrentDir());
                });
        }
    }

    /**
     * v1.47.39: 批量循环核心——从共享游标领文件（串行=单worker，并行=多worker 同款语义）。
     * stats: [0]=成功 [1]=失败 [2]=已取消。暂停在文件边界生效。
     */
    private void runBatchFiles(com.pigpress.core.model.TaskQueue.Task task,
            java.util.concurrent.atomic.AtomicInteger nextIdx, List<FileItem> items,
            CompressConfig config, boolean deleteSource, int[] stats, long batchStart, String laneTag) {
        String tag = laneTag == null || laneTag.isEmpty() ? "" : "[" + laneTag + "] ";
        while (true) {
            if (taskCancelled) { stats[2] = 1; break; }
            // v1.47.38: 协作式暂停——文件边界挂起，恢复后继续
            while (task.paused && !taskCancelled) {
                task.phase = "⏸ 已暂停 (文件边界)";
                try { Thread.sleep(300); } catch (InterruptedException e) { break; }
            }
            if (taskCancelled) { stats[2] = 1; break; }
            // v1.47.45: 温度护栏——电池 ≥46°C 挂起，≤41°C 恢复（滞回防抖）
            while (!taskCancelled && thermalHot()) {
                task.paused = true;
                if (!thermalAnnounced) {
                    thermalAnnounced = true;
                    appendLog("🌡 过热暂停: 电池 " + thermalTempC() + "°C，降到 41°C 自动继续");
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "🌡 太烫了，过热暂停中（" + thermalTempC() + "°C），凉下来自动继续",
                            Toast.LENGTH_LONG).show());
                }
                task.phase = "🌡 过热暂停 (" + thermalTempC() + "°C)";
                try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
            }
            if (thermalAnnounced && !thermalHot()) {
                thermalAnnounced = false;
                task.paused = false;
                appendLog("❄ 已回凉 (" + thermalTempC() + "°C)，继续");
            }
            if (taskCancelled) { stats[2] = 1; break; }
            int i = nextIdx.getAndIncrement();
            if (i >= items.size()) break; // 领完收工
            task.phase = "";
            FileItem item = items.get(i);
            String displayName = item.getName();
            // 输出: 原名去扩展名 + 目标格式扩展名 (同目录)
            int dotIdx = displayName.lastIndexOf('.');
            boolean append = config.getFormat() != CompressFormat.EXTERNAL_PACK
                    && appendsExtension(config.getFormat());
            String baseName = (!append && dotIdx > 0) ? displayName.substring(0, dotIdx) : displayName;
            // v1.47.30: 目录 + 流式格式 → 组合压缩 (.tar.gz 式)
            boolean itemTar = isStreamCompress(config.getFormat()) && item.getFile().isDirectory();
            File outBase = outputDirFor(item.getFile());
            File outFile = new File(outBase,
                baseName + (itemTar ? ".tar" : "") + config.getFormat().getExtension());
            // 输出路径与源文件相同 (如 mp4→AV1 仍得 .mp4) 时加后缀，防止覆盖源文件
            if (outFile.getAbsolutePath().equals(item.getFile().getAbsolutePath())) {
                outFile = new File(outBase,
                    baseName + "_压缩" + config.getFormat().getExtension());
            }
            String outPath = outFile.getAbsolutePath();

            appendLog(tag + "[" + (i + 1) + "/" + items.size() + "] " + displayName);
            task.percent = i * 100 / items.size();
            task.phase = (i + 1) + "/" + items.size() + " " + displayName;
            try {
                // 同步回调: CompressEngine.compress 在本线程内跑完
                final boolean[] resultOk = {false};
                final boolean[] wasCancelled = {false};
                String batchInput = item.getFile().getAbsolutePath();
                if (itemTar) {
                    File tarTemp = File.createTempFile("pigtar_", ".tar", getCacheDir());
                    appendLog("  目录 → 自动 TAR 打包");
                    com.pigpress.core.format.TarHandler th = (com.pigpress.core.format.TarHandler)
                            CompressEngine.getHandler(CompressFormat.TAR);
                    CompressConfig tarCfg = new CompressConfig.Builder()
                            .format(CompressFormat.TAR).level(0).build();
                    // dev231: TAR 打包失败/空包不再交给下游引擎
                    final boolean[] bTarOk = {false};
                    final String[] bTarErr = {null};
                    th.compress(batchInput, tarTemp.getAbsolutePath(), tarCfg,
                        new ProgressCallback() {
                            @Override public boolean isCancelled() { return taskCancelled; }
                            @Override public void onProgress(long c, long t, String m) { }
                            @Override public void onLog(String msg) { appendLog("  " + msg); }
                            @Override public void onComplete(String path, boolean ok, String err) { bTarOk[0] = ok; bTarErr[0] = err; }
                        });
                    if (!bTarOk[0] || tarTemp.length() == 0) {
                        appendLog("❌ TAR 打包失败（跳过此项）: " + bTarErr[0] + " | 输入: " + batchInput);
                        tarTemp.delete();
                        task.fail();
                        onTaskFinished();
                        return;
                    }
                    batchInput = tarTemp.getAbsolutePath();
                }
                CompressEngine.compress(batchInput, outPath, config,
                    new ProgressCallback() {
                        private long lastLogTime = 0;
                        @Override
                        public boolean isCancelled() { return taskCancelled; }
                        @Override
                        public void onProgress(long current, long total, String message) {
                            // 批量模式节流更狠: 5 秒一条，日志保持清爽
                            long now = System.currentTimeMillis();
                            if (total > 0) {
                                task.percent = (int)(current * 100 / total);
                                if (now - lastLogTime > 5000) {
                                    appendLog("  " + (current * 100 / total) + "% — " + message);
                                    lastLogTime = now;
                                }
                            }
                        }
                        @Override
                        public void onLog(String msg) { appendLog(msg); }
                        @Override
                        public void onComplete(String path, boolean success, String error) {
                            resultOk[0] = success;
                            wasCancelled[0] = !success && taskCancelled;
                        }
                    });
                if (itemTar && batchInput.startsWith(getCacheDir().getAbsolutePath()))
                    new File(batchInput).delete();   // v1.47.30: 临时 TAR 清理
                if (wasCancelled[0]) {
                    appendLog("  ⏹ 已取消，删除半成品");
                    cleanupCancelledOutput(outPath);
                    stats[2] = 1;
                    break;
                } else if (resultOk[0]) {
                    long orig = item.getSize();
                    long comp = outFile.exists() ? outFile.length() : 0;
                    if (orig > 0) {
                        appendLog(String.format(Locale.CHINA, "  ✅ %,d → %,d 字节 (%.1f%%)",
                            orig, comp, 100.0 * comp / orig));
                        com.pigpress.core.model.CompressHistory.add(MainActivity.this,
                            "批量·" + displayName, orig, comp,
                            System.currentTimeMillis() - batchStart);
                    } else {
                        appendLog("  ✅ 完成");
                    }
                    // v1.32.0 压缩后自动完整性校验 — 未通过则保留该源文件
                    boolean postOk = true;
                    if (settingsPrefs().getBoolean("verify_after_compress", true)
                            && outFile.exists()) {
                        task.phase = (i + 1) + "/" + items.size() + " 校验中";
                        // v1.47.28: paq8 回读校验需源文件比对（单文件场景传入）
                        File vSrc = items.size() == 1 ? items.get(0).getFile() : null;
                        com.pigpress.core.engine.ArchiveVerifier.Result vr =
                                com.pigpress.core.engine.ArchiveVerifier.verify(outFile, config.getPassword(), vSrc);
                        appendLog("  🔍 " + vr.detail + " · " + fmtDuration(vr.ms));
                        if (!vr.ok && !vr.skipped) {
                            postOk = false;
                            appendLog("  ❌ 校验未通过：保留源文件 " + displayName);
                        }
                    }
                    if (postOk) {
                        // dev279: 压缩后刷新媒体库（MT 2.26.6 同款）——新包登记进库；删源时把被删路径
                        // 一并扫一遍让相册/文件App 移除陈旧条目（目录源先收集再删，上限 2000）
                        java.util.List<String> mediaPaths = new ArrayList<>();
                        mediaPaths.add(outFile.getAbsolutePath());
                        if (deleteSource) {
                            collectPaths(item.getFile(), mediaPaths, 2000 + 1);
                            deleteRecursive(item.getFile());
                            appendLog("  🗑 已删除源文件: " + displayName);
                        }
                        scanMedia(mediaPaths);
                        stats[0]++;
                    } else {
                        stats[1]++;
                    }
                } else {
                    appendLog("  ❌ 失败，继续下一个");
                    cleanupCancelledOutput(outPath);
                    stats[1]++;
                }
            } catch (Throwable e) {
                appendLog("  ❌ 异常: " + e.getMessage() + "，继续下一个");
                if (taskCancelled) cleanupCancelledOutput(outPath);
                stats[1]++;
            }
        }
        double min = (System.currentTimeMillis() - batchStart) / 60000.0;
        String summary = tag + "批量结束: 成功 " + stats[0] + " / 失败 " + stats[1];
        if (stats[2] == 1) summary += " / 已取消";
        summary += String.format(Locale.CHINA, " | 本路耗时 %.1f 分钟", min);
        appendLog("━━━ " + summary + " ━━━");
    }

    private void doCompressBatchSerial(List<FileItem> items, CompressConfig config,
                                       boolean deleteSource, String titleOverride) {
        String fmtLabel0 = config.getFormat().getDisplayName();
        String title = titleOverride != null ? titleOverride
                : "批量压缩 " + items.size() + " 个 → " + fmtLabel0;
        com.pigpress.core.model.TaskQueue.get().submit(
            title,
            "首文件: " + items.get(0).getName(), task -> {
            onTaskStarted();
            if (NativeLib.isLoaded()) {
                NativeLib.setCpuAffinity(config.getCpuCoreMask());
            }
            appendLog("━━━━━━━━━━━━━━━━━━");
            appendLog("▶ 批量任务: " + items.size() + " 个 → "
                + config.getFormat().getDisplayName() + " (每文件单独压缩)");
            long batchStart = System.currentTimeMillis();
            runBatchFiles(task, new java.util.concurrent.atomic.AtomicInteger(0),
                items, config, deleteSource, new int[3], batchStart, null);
            onTaskFinished();
            runOnUiThread(() -> refreshCurrentDir());
        });
    }

    /**
     * 该格式压缩时是否保留源文件全名（追加 .ext 而非替换原后缀）？
     * 流压缩器（gz/xz/sz/…）必须追加：pig.txt → pig.txt.sz，解压来回到 pig.txt，无损往返。
     * 格式转换器（WOFF2/FLAC/WAVPACK/媒体转码）保持替换语义：song.wav → song.flac。
     * （v1.34.3 修复：此前替换后缀导致解压产物丢后缀，文件管理器不识别）
     */
    /** v1.47.30: 流式压缩格式（只收单文件流的），目录输入时需要 TAR 组合包装 */
    private static boolean isStreamCompress(CompressFormat f) {
        if (f == null || f.getType() != CompressFormat.FormatType.ARCHIVE) return false;
        switch (f) {
            case TAR: case ZIP: case SEVEN_Z:      // 容器格式自吃目录
            case WIM:                              // dev232: WIM 本身就是容器（wimlib capture 直接收目录），不再误套 TAR
            case EXTERNAL_PACK:                    // 外部包内部已自带 TAR 包装
                return false;
            default:
                return true;
        }
    }

    private static boolean appendsExtension(CompressFormat f) {
        if (f == null) return false;
        switch (f) {
            case WOFF2: case FLAC: case WAVPACK: case OPUS:
                return false;                       // 转换器语义：替换原后缀
            default:
                return f.getType() == CompressFormat.FormatType.ARCHIVE;
        }
    }

    /**
     * v1.47.32: 输出目录决策——PigChat 跳转压缩的产物进 Download/PigChat压缩/，
     * 不和聊天包混放；其余场景维持源目录。
     */
    private File outputDirFor(File src) {
        File parent = src.getParentFile();
        File dlPig = new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "PigChat");
        if (dlPig.equals(parent)) {
            File out = new File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS), "PigChat压缩");
            if (!out.exists()) out.mkdirs();
            return out;
        }
        return parent;
    }

    void doCompress(List<FileItem> items, CompressConfig config, boolean deleteSource) {
        File firstFile = items.get(0).getFile();
        File outDir = outputDirFor(firstFile);
        // 流压缩器追加后缀保留全名；转换器去掉原始扩展名再加目标扩展名（外部算法包用激活包的真实扩展名）
        String fileName = items.size() == 1 ? firstFile.getName() : "archive";
        int dotIdx = fileName.lastIndexOf('.');
        boolean append = config.getFormat() != CompressFormat.EXTERNAL_PACK
                && appendsExtension(config.getFormat());
        String baseName = (!append && dotIdx > 0) ? fileName.substring(0, dotIdx) : fileName;
        String outExt = config.getFormat() == CompressFormat.EXTERNAL_PACK
                ? com.pigpress.core.format.ExternalAlgoHandler.activeExtension()
                : config.getFormat().getExtension();
        // v1.47.30: 组合压缩 —— 目录(或多选) + 流式格式 → 自动 TAR 打包再压，输出 .tar.gz 式组合后缀
        final boolean tarCombined = isStreamCompress(config.getFormat())
                && (items.size() > 1 || firstFile.isDirectory());
        if (tarCombined) outExt = ".tar" + config.getFormat().getExtension();
        String outPath = new File(outDir, baseName + outExt).getAbsolutePath();
        // 输出路径与源文件相同时 (如 mp4→AV1 仍得 .mp4) 加后缀，防止覆盖源文件
        if (items.size() == 1 && outPath.equals(firstFile.getAbsolutePath())) {
            outPath = new File(outDir, baseName + "_压缩" + outExt).getAbsolutePath();
        }

        appendLog("━━━━━━━━━━━━━━━━━━");
        String fmtLabel = config.getFormat() == CompressFormat.EXTERNAL_PACK
                ? com.pigpress.core.format.ExternalAlgoHandler.activeName() : config.getFormat().getDisplayName();
        appendLog("▶ 格式: " + fmtLabel);
        CompressFormat.FormatType fmtType = config.getFormat().getType();
        if (fmtType == CompressFormat.FormatType.AUDIO) {
            appendLog("▶ 码率: " + (config.getOpusBitrate() / 1000) + " kbps");
            appendLog("▶ 采样率: " + config.getOpusSampleRate() + " Hz");
            appendLog("▶ 声道: " + config.getOpusChannels());
        } else if (fmtType == CompressFormat.FormatType.IMAGE) {
            appendLog("▶ 质量: " + config.getAvifQuality());
            appendLog("▶ 速度: " + config.getAvifSpeed());
        } else if (fmtType == CompressFormat.FormatType.VIDEO) {
            appendLog("▶ CRF: " + config.getAv1Crf());
            appendLog("▶ 速度: " + config.getAv1Speed());
        } else {
            appendLog("▶ 级别: " + config.getLevel());
            appendLog("▶ 字典: " + (config.getDictionarySize() / 1024 / 1024) + " MB");
        }
        // CPU 核心信息
        int mask = config.getCpuCoreMask();
        StringBuilder cores = new StringBuilder();
        for (int i = 0; i < 32; i++) {
            if ((mask & (1 << i)) != 0) {
                if (cores.length() > 0) cores.append(",");
                cores.append(i);
            }
        }
        appendLog("▶ CPU 核心: " + cores + " (掩码 0x" + Integer.toHexString(mask) + ")");
        appendLog("▶ 输出: " + outPath);

        String inputPath;
        if (items.size() == 1) {
            inputPath = firstFile.getAbsolutePath();
        } else {
            File tempDir = new File(getCacheDir(), "compress_temp");
            if (tempDir.exists()) deleteRecursive(tempDir);
            tempDir.mkdirs();
            for (FileItem item : items) {
                File src = item.getFile();
                File dest = new File(tempDir, src.getName());
                try { copyFile(src, dest); }
                catch (IOException e) { appendLog("❌ 复制失败: " + e.getMessage()); return; }
            }
            inputPath = tempDir.getAbsolutePath() + "/.";  // "/." = 按内容打包，条目名不带 compress_temp 壳
        }

        final String finalInputPath = inputPath;
        final String finalOutPath = outPath;

        String qTitle = "压缩 → " + fmtLabel;
        com.pigpress.core.model.TaskQueue.get().submit(qTitle, outPath, task -> {
            onTaskStarted();
            // 设置 CPU 亲和性
            if (NativeLib.isLoaded()) {
                boolean ok = NativeLib.setCpuAffinity(config.getCpuCoreMask());
                if (!ok) appendLog("⚠ CPU 亲和性设置失败");
            }
            final long compressStart = System.currentTimeMillis();
            try {
                ProgressCallback callback = new ProgressCallback() {
                    private long lastProgressTime = 0;
                    private int lastPct = -1;

                    @Override
                    public boolean isCancelled() { return taskCancelled; }

                    @Override
                    public void onProgress(long current, long total, String message) {
                        if (total > 0) {
                            int pct = (int)(current * 100 / total);
                            task.percent = pct;
                            task.phase = message == null ? "" : message;
                            // 只在整数十变化或 ≥3 秒间隔时记录，避免日志爆炸
                            long now = System.currentTimeMillis();
                            if (pct != lastPct && (pct % 10 == 0 || now - lastProgressTime > 3000)) {
                                appendLog("  " + pct + "% — " + message);
                                lastPct = pct;
                                lastProgressTime = now;
                            }
                        }
                    }
                    @Override
                    public void onLog(String msg) { appendLog(msg); }
                    @Override
                    public void onComplete(String outputPath, boolean success, String error) {
                        if (success) {
                            appendLog("✅ 压缩完成: " + finalOutPath + " " + fmtDuration(System.currentTimeMillis() - compressStart));
                            File outFile = new File(finalOutPath);
                            if (outFile.exists()) {
                                long origSize = 0;
                                for (FileItem item : items) origSize += item.getSize();
                                // v1.47.24: FUSE 假死——刚写完 stat 可能读 0，静置重读（与 ArchiveVerifier 同源）
                                long compSize = com.pigpress.core.engine.ArchiveVerifier.statSizeWithRetry(outFile);
                                double ratio = origSize > 0 ? (100.0 * compSize / origSize) : 0;
                                appendLog(String.format(Locale.CHINA,
                                    "📊 原始: %,d → 压缩后: %,d (%.1f%%)",
                                    origSize, compSize, ratio));
                                com.pigpress.core.model.CompressHistory.add(MainActivity.this,
                                    fmtLabel, origSize, compSize,
                                    System.currentTimeMillis() - compressStart);
                            }
                            // v1.32.0 压缩后自动完整性校验 — 未通过则不删源、不切分卷
                            boolean postOk = true;
                            if (settingsPrefs().getBoolean("verify_after_compress", true)
                                    && outFile.exists()) {
                                task.percent = 100;
                                task.phase = "完整性校验…";
                                com.pigpress.core.engine.ArchiveVerifier.Result vr =
                                        com.pigpress.core.engine.ArchiveVerifier.verify(outFile, config.getPassword(),
                                        items.size() == 1 ? items.get(0).getFile() : null);
                                appendLog("🔍 " + vr.detail + " · " + fmtDuration(vr.ms));
                                if (!vr.ok && !vr.skipped) {
                                    postOk = false;
                                    task.fail();
                                    task.phase = "❌ 完整性校验未通过";
                                    appendLog("❌ 校验未通过：输出可能损坏，已保留源文件（不删除、不分卷）");
                                } else {
                                    task.phase = "";
                                }
                            }
                            if (postOk) {
                                if (deleteSource) {
                                    int n = 0;
                                    for (FileItem it : items) { deleteRecursive(it.getFile()); n++; }
                                    appendLog("🗑 已删除 " + n + " 个源文件");
                                }
                                // 分卷切分（成功且校验通过后）
                                if (config.getVolumeSize() > 0) {
                                    splitToVolumes(new File(finalOutPath), config.getVolumeSize());
                                }
                            }
                        } else if (taskCancelled) {
                            appendLog("⏹ 已取消: " + finalOutPath);
                            cleanupCancelledOutput(finalOutPath);
                        } else {
                            appendLog("❌ 压缩失败: " + error + " " + fmtDuration(System.currentTimeMillis() - compressStart));
                        }
                        File tempDir = new File(getCacheDir(), "compress_temp");
                        if (tempDir.exists()) deleteRecursive(tempDir);
                        onTaskFinished();
                        runOnUiThread(() -> refreshCurrentDir());
                    }
                };

                CompressFormat fmt = config.getFormat();
                boolean isCliMedia = fmt == CompressFormat.FLAC || fmt == CompressFormat.JXL
                        || fmt == CompressFormat.WAVPACK;
                if ((fmt.getType() == CompressFormat.FormatType.AUDIO
                    || fmt.getType() == CompressFormat.FormatType.VIDEO
                    || fmt.getType() == CompressFormat.FormatType.IMAGE) && !isCliMedia) {
                    // 媒体格式只支持单文件
                    if (items.size() > 1) {
                        appendLog("❌ 音频/视频/图片压缩只支持单个文件");
                        task.fail();
                        onTaskFinished();
                        return;
                    }
                    // 检查 native 库
                    if (!NativeLib.isLoaded()) {
                        appendLog("❌ Native 库未加载: " + NativeLib.getLoadError());
                        appendLog("  支持的格式: ZIP/TAR/GZIP 等归档格式");
                        task.fail();
                        onTaskFinished();
                        return;
                    }
                    appendLog("  Native 库: " + NativeLib.getVersions());
                    MediaCompressor.compress(finalInputPath, finalOutPath, config, callback);
                } else {
                    String actualInput = finalInputPath;
                    if (tarCombined) {
                        // v1.47.30: 先打 TAR 再交流式引擎（7-Zip/业界同款组合压缩）
                        // dev231 修复：TAR 打包失败不再把 0KB 空 TAR 交给下游引擎
                        // （症状：输出 archive.tar.bz2 为 0 字节被校验拦截；且失败回调误触 task.fail 双重收尾）
                        File tarTemp = File.createTempFile("pigtar_", ".tar", getCacheDir());
                        appendLog("  目录 → 自动 TAR 打包（" + config.getFormat().getDisplayName() + " 只收单流）");
                        com.pigpress.core.format.TarHandler th = (com.pigpress.core.format.TarHandler)
                                CompressEngine.getHandler(CompressFormat.TAR);
                        CompressConfig tarCfg = new CompressConfig.Builder()
                                .format(CompressFormat.TAR).level(0).build();
                        final boolean[] tarOk = {false};
                        final String[] tarErr = {null};
                        th.compress(finalInputPath, tarTemp.getAbsolutePath(), tarCfg, new com.pigpress.core.engine.ProgressCallback() {
                            @Override public void onComplete(String p, boolean ok, String err) { tarOk[0] = ok; tarErr[0] = err; }
                            @Override public void onLog(String m) { callback.onLog(m); }
                            @Override public void onProgress(long c, long t, String m) { callback.onProgress(c, t, m); }
                            @Override public boolean isCancelled() { return callback.isCancelled(); }
                        });
                        if (!tarOk[0] || tarTemp.length() == 0) {
                            appendLog("❌ TAR 打包失败（不交给下游引擎）: " + tarErr[0]
                                    + " | 输入: " + finalInputPath);
                            tarTemp.delete();
                            task.fail();
                            onTaskFinished();
                            return;
                        }
                        actualInput = tarTemp.getAbsolutePath();
                        appendLog("  TAR 就绪 (" + tarTemp.length() / 1024 + " KB) → 交 " + config.getFormat().getDisplayName());
                    }
                    CompressEngine.compress(actualInput, finalOutPath, config, callback);
                    if (tarCombined) new File(actualInput).delete();   // v1.47.30: 用完即删临时 TAR
                }
            } catch (Throwable e) {
                appendLog("❌ 线程异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                android.util.Log.e("PigPress", "Compress thread error", e);
                if (taskCancelled) cleanupCancelledOutput(finalOutPath);
                onTaskFinished();
            }
        });
    }

    // ===== 任务队列面板 =====
    private void showQueueDialog() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int)(16 * d), (int)(12 * d), (int)(16 * d), (int)(12 * d));

        // v1.38.3 全屏化：自带标题栏（左标题右关闭），底部操作栏吸底
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView tvTitle = new TextView(this);
        tvTitle.setText("▤ 任务队列");
        tvTitle.setTextColor(getColor(R.color.text_accent));
        tvTitle.setTextSize(17);
        tvTitle.setPadding(0, 0, 0, (int)(8 * d));
        titleRow.addView(tvTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView btnClose = new TextView(this);
        btnClose.setText("✕");
        btnClose.setTextSize(18);
        btnClose.setTextColor(getColor(R.color.text_accent));
        btnClose.setGravity(android.view.Gravity.CENTER);
        btnClose.setPadding((int)(12 * d), 0, 0, (int)(8 * d));
        titleRow.addView(btnClose);
        box.addView(titleRow);

        final LinearLayout rowsBox = new LinearLayout(this);
        rowsBox.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(rowsBox);
        box.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        android.app.Dialog[] holder = new android.app.Dialog[1];
        final Handler h = new Handler(Looper.getMainLooper());
        Runnable refresh = new Runnable() {
            @Override public void run() {
                rowsBox.removeAllViews();
                java.util.List<com.pigpress.core.model.TaskQueue.Task> list =
                        com.pigpress.core.model.TaskQueue.get().snapshot();
                if (list.isEmpty()) {
                    TextView tv = new TextView(MainActivity.this);
                    tv.setText("队列空空如也\n压缩/解压任务会出现在这里");
                    tv.setTextColor(getColor(R.color.text_tertiary));
                    tv.setTextSize(12);
                    tv.setPadding(0, (int)(12 * d), 0, (int)(12 * d));
                    rowsBox.addView(tv);
                }
                for (com.pigpress.core.model.TaskQueue.Task t : list) {
                    LinearLayout row = new LinearLayout(MainActivity.this);
                    row.setOrientation(LinearLayout.VERTICAL);
                    row.setPadding(0, (int)(6 * d), 0, (int)(6 * d));
                    TextView tvTitle = new TextView(MainActivity.this);
                    tvTitle.setText(t.title);
                    tvTitle.setTextColor(getColor(R.color.text_accent));
                    tvTitle.setTextSize(13);
                    tvTitle.setSingleLine(true);
                    tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                    TextView tvSub = new TextView(MainActivity.this);
                    String sub = t.statusLabel();
                    if (t.status == com.pigpress.core.model.TaskQueue.Status.RUNNING && t.phase != null && !t.phase.isEmpty()) {
                        sub += " · " + t.phase;
                    } else if ((t.status == com.pigpress.core.model.TaskQueue.Status.DONE
                            || t.status == com.pigpress.core.model.TaskQueue.Status.FAILED)
                            && t.endMs > t.startMs) {
                        sub += " · " + fmtDuration(t.endMs - t.startMs);
                    }
                    tvSub.setText(sub);
                    tvSub.setTextSize(11);
                    tvSub.setSingleLine(true);
                    tvSub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                    boolean active = t.status == com.pigpress.core.model.TaskQueue.Status.QUEUED
                            || t.status == com.pigpress.core.model.TaskQueue.Status.RUNNING;
                    tvSub.setTextColor(active ? getColor(R.color.gold) : getColor(R.color.text_tertiary));
                    if (t.detail != null && !t.detail.isEmpty()) {
                        TextView tvPath = new TextView(MainActivity.this);
                        tvPath.setText(t.detail);
                        tvPath.setTextSize(10);
                        tvPath.setTextColor(getColor(R.color.text_tertiary));
                        tvPath.setSingleLine(true);
                        tvPath.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                        row.addView(tvPath);
                    }
                    row.addView(tvTitle);
                    row.addView(tvSub);
                    if (active) {
                        // v1.47.38: 暂停/停止双按钮替代"点行即终止"
                        LinearLayout ctrl = new LinearLayout(MainActivity.this);
                        ctrl.setOrientation(LinearLayout.HORIZONTAL);
                        ctrl.setPadding(0, (int)(4 * d), 0, 0);
                        TextView btnPause = new TextView(MainActivity.this);
                        btnPause.setText(t.paused ? "▶ 继续" : "⏸ 暂停");
                        btnPause.setTextSize(12);
                        btnPause.setTextColor(getColor(R.color.gold));
                        btnPause.setPadding((int)(12*d), (int)(6*d), (int)(12*d), (int)(6*d));
                        btnPause.setOnClickListener(v -> {
                            if (t.paused) {
                                com.pigpress.core.model.TaskQueue.get().resume(t.id);
                                Toast.makeText(MainActivity.this, "▶ 继续: " + t.title, Toast.LENGTH_SHORT).show();
                            } else {
                                com.pigpress.core.model.TaskQueue.get().pause(t.id);
                                Toast.makeText(MainActivity.this, "⏸ 当前文件压完后暂停: " + t.title, Toast.LENGTH_SHORT).show();
                            }
                        });
                        ctrl.addView(btnPause);
                        TextView btnStop = new TextView(MainActivity.this);
                        btnStop.setText("⏹ 停止");
                        btnStop.setTextSize(12);
                        btnStop.setTextColor(0xFFF44336);
                        btnStop.setPadding((int)(12*d), (int)(6*d), (int)(12*d), (int)(6*d));
                        btnStop.setOnClickListener(v -> {
                            com.pigpress.core.model.TaskQueue.get().cancel(t.id);
                            Toast.makeText(MainActivity.this, "已请求停止: " + t.title, Toast.LENGTH_SHORT).show();
                        });
                        ctrl.addView(btnStop);
                        row.addView(ctrl);
                        row.setClickable(true);
                    }
                    rowsBox.addView(row);
                }
                if (holder[0] != null && holder[0].isShowing()) {
                    h.postDelayed(this, 500);
                }
            }
        };

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, (int)(10 * d), 0, 0);
        // v1.38.2 Material Button 自带 minWidth/inset 把 32dp 挤爆文字被裁 → 扁平 TextView 按钮
        TextView btnCurve = new TextView(this);
        btnCurve.setText("📈 曲线");
        btnCurve.setTextSize(13);
        btnCurve.setTextColor(getColor(R.color.text_accent));
        btnCurve.setGravity(android.view.Gravity.CENTER);
        btnCurve.setBackgroundResource(R.color.bg_main);
        btnCurve.setOnClickListener(v -> showCurveDialog());
        btnRow.addView(btnCurve, new LinearLayout.LayoutParams(
                0, (int)(40 * d), 1f));
        TextView btnClear = new TextView(this);
        btnClear.setText("清除已完成");
        btnClear.setTextSize(13);
        btnClear.setTextColor(getColor(R.color.text_secondary));
        btnClear.setGravity(android.view.Gravity.CENTER);
        btnClear.setBackgroundResource(R.color.bg_main);
        btnClear.setOnClickListener(v -> com.pigpress.core.model.TaskQueue.get().clearFinished());
        btnRow.addView(btnClear, new LinearLayout.LayoutParams(
                0, (int)(40 * d), 1f));
        box.addView(btnRow);

        // v1.38.3 全屏 Dialog：铺满屏幕，底栏吸附
        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.setContentView(box);
        android.view.Window win = dialog.getWindow();
        if (win != null) {
            win.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    getColor(R.color.bg_main)));
        }
        btnClose.setOnClickListener(v -> dialog.dismiss());
        holder[0] = dialog;
        dialog.show();
        refresh.run();
    }

    // ===== 压缩率曲线面板 =====
    private void showCurveDialog() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int)(8 * d), (int)(4 * d), (int)(8 * d), (int)(8 * d));

        com.pigpress.core.ui.CurveView curve = new com.pigpress.core.ui.CurveView(this);
        curve.setColors(getColor(R.color.text_accent), getColor(R.color.text_tertiary));
        curve.setData(com.pigpress.core.model.CompressHistory.load(this));
        box.addView(curve, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int)(220 * d)));

        // 统计摘要
        java.util.List<com.pigpress.core.model.CompressHistory.Entry> all =
                com.pigpress.core.model.CompressHistory.load(this);
        TextView tvStat = new TextView(this);
        if (!all.isEmpty()) {
            long totO = 0, totC = 0;
            for (com.pigpress.core.model.CompressHistory.Entry e : all) { totO += e.origBytes; totC += e.compBytes; }
            tvStat.setText(String.format(Locale.CHINA,
                "共 %d 次压缩 · 累计 %s → %s · 总压缩率 %.1f%%",
                all.size(), humanSize(totO), humanSize(totC), 100.0 * totC / totO));
        } else {
            tvStat.setText("还没有压缩记录");
        }
        tvStat.setTextSize(11);
        tvStat.setTextColor(getColor(R.color.text_tertiary));
        tvStat.setPadding((int)(8 * d), (int)(6 * d), (int)(8 * d), 0);
        box.addView(tvStat);

        Button btnClearH = new Button(this);
        btnClearH.setText("清空历史");
        btnClearH.setTextSize(11);
        btnClearH.setTextColor(getColor(R.color.accent_red));
        btnClearH.setBackgroundResource(R.color.bg_main);
        btnClearH.setOnClickListener(v -> {
            com.pigpress.core.model.CompressHistory.clear(MainActivity.this);
            Toast.makeText(this, "历史已清空", Toast.LENGTH_SHORT).show();
        });
        box.addView(btnClearH, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int)(30 * d)));

        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("📈 压缩率曲线（越低越好）")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ██████████████████████████████████████████████████
    // ===== 工具方法 =====
    // ██████████████████████████████████████████████████

    public static CompressFormat detectFormat(String fileName) {
        String lower = fileName.toLowerCase();
        // 分卷 .001 — 按卷基名识别（xxx.zip.001 → ZIP）
        if (lower.matches(".*\\.\\d{3}")) {
            String base = fileName.replaceAll("\\.[^.]+$", "");
            CompressFormat bf = detectFormat(base);
            if (bf != null) return bf;
        }
        // dev279: 字母序号分卷 x.tar.partaa — 按基名识别（xxx.tar.gz.aa → TAR）
        String alphaBase = com.pigpress.core.format.FormatRegistry.alphaSplitBase(fileName);
        if (alphaBase != null) {
            CompressFormat bf = detectFormat(alphaBase);
            if (bf != null) return bf;
        }
        // 复合 TAR (必须在单层格式之前检测)
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) return CompressFormat.TAR;
        if (lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz")) return CompressFormat.TAR;
        if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) return CompressFormat.TAR;
        if (lower.endsWith(".tar.zst") || lower.endsWith(".tzst")) return CompressFormat.TAR;
        if (lower.endsWith(".tar.lz4")) return CompressFormat.TAR;
        if (lower.endsWith(".tar.lzma") || lower.endsWith(".tlz")) return CompressFormat.TAR;
        // 单层格式
        if (lower.endsWith(".zip")
            // ZIP 变体识别车（工单A）：套 ZIP 引擎直接吃
            || lower.endsWith(".apk") || lower.endsWith(".jar") || lower.endsWith(".ear")
            || lower.endsWith(".war") || lower.endsWith(".xpi") || lower.endsWith(".u3p")
            || lower.endsWith(".ipa")   // v1.44.0 补票：IPA=ZIP 换皮
        ) return CompressFormat.ZIP;
        if (lower.endsWith(".7z")) return CompressFormat.SEVEN_Z;
        if (lower.endsWith(".tar")) return CompressFormat.TAR;
        if (lower.endsWith(".gz")) return CompressFormat.GZIP;
        if (lower.endsWith(".bz2")) return CompressFormat.BZIP2;
        if (lower.endsWith(".bz3")) return CompressFormat.BZIP3;
        if (lower.endsWith(".pz")) return CompressFormat.PCOMPRESS;
        if (lower.endsWith(".xz")) return CompressFormat.XZ;
        if (lower.endsWith(".lz")) return CompressFormat.LZIP;
        if (lower.endsWith(".lzfse")) return CompressFormat.LZFSE;
        if (lower.endsWith(".br")) return CompressFormat.BROTLI;
        if (lower.endsWith(".knz")) return CompressFormat.KANZI;
        if (lower.endsWith(".bsc")) return CompressFormat.BSC;
        if (lower.endsWith(".lrz")) return CompressFormat.LRZIP;
        if (lower.endsWith(".lzo")) return CompressFormat.LZOP;
        if (lower.endsWith(".sz")) return CompressFormat.SNAPPY;
        if (lower.endsWith(".flac")) return CompressFormat.FLAC;
        if (lower.endsWith(".jxl")) return CompressFormat.JXL;
        if (lower.endsWith(".lz4")) return CompressFormat.LZ4;
        if (lower.endsWith(".zst")) return CompressFormat.ZSTD;
        if (lower.endsWith(".zpaq")) return CompressFormat.ZPAQ;
        if (lower.endsWith(".bundle")) return CompressFormat.GITBUNDLE; // dev228: git bundle
        if (lower.endsWith(".cmix")) return CompressFormat.CMIX;
        if (lower.endsWith(".lzma")) return CompressFormat.LZMA;
        if (lower.endsWith(".z")) return CompressFormat.Z;
        if (lower.endsWith(".cpio")) return CompressFormat.CPIO;
        if (lower.endsWith(".ar") || lower.endsWith(".deb")) return CompressFormat.AR;
        if (lower.endsWith(".arj")) return CompressFormat.ARJ;
        if (lower.endsWith(".rpm")) return CompressFormat.RPM;
        if (lower.endsWith(".rar")) return CompressFormat.RAR;
        // v1.44.0: RAR 分卷命名族（.partN.rar / .rNN / .rev 恢复卷）
        if (lower.matches(".*\\.part\\d+\\.rar") || lower.matches(".*\\.r\\d{2}")
            || lower.endsWith(".rev")) return CompressFormat.RAR;
        if (lower.endsWith(".cab")) return CompressFormat.CAB;
        if (lower.endsWith(".iso")) return CompressFormat.ISO9660;
        if (lower.endsWith(".paq8")) return CompressFormat.PAQ8;   // v1.47.37 转正
        if (lower.endsWith(".lzh") || lower.endsWith(".lha")) return CompressFormat.LHA;
        if (lower.endsWith(".chm")) return CompressFormat.CHM;
        if (lower.endsWith(".swm")) return CompressFormat.WIM;   // swm=WIM 分卷，7zz 直接吃首卷
        if (lower.endsWith(".wim")) return CompressFormat.WIM;   // dev230 补票：嗅探器给 handlerExt=.wim 但这里漏了 .wim → 包内浏览报"无法浏览"（.swm 能 .wim 不能的漂移案）
        if (lower.endsWith(".esd")) return CompressFormat.WIM;   // esd=WIM 加密变体（install.esd），7zz 按 wim 家族处理
        // dev230 漏票大扫除：7zz 全量版镜像/分区族在 CompressFormat 枚举里都有，但 detectFormat 全缺
        // （注册表对拍实锤 25 项）——症状：包内浏览报"无法浏览"/解压报"无法识别格式"
        if (lower.endsWith(".xar")) return CompressFormat.XAR;
        if (lower.endsWith(".woff2")) return CompressFormat.WOFF2;
        if (lower.endsWith(".ntfs")) return CompressFormat.NTFS;
        if (lower.endsWith(".fat")) return CompressFormat.FAT;
        if (lower.endsWith(".ext")) return CompressFormat.EXT;
        if (lower.endsWith(".sfs") || lower.endsWith(".squashfs")) return CompressFormat.SQUASHFS;
        if (lower.endsWith(".cramfs")) return CompressFormat.CRAMFS;
        if (lower.endsWith(".hfs")) return CompressFormat.HFS;
        if (lower.endsWith(".apfs")) return CompressFormat.APFS;
        if (lower.endsWith(".dmg")) return CompressFormat.DMG;
        if (lower.endsWith(".vhd")) return CompressFormat.VHD;
        if (lower.endsWith(".vhdx")) return CompressFormat.VHDX;
        if (lower.endsWith(".vdi")) return CompressFormat.VDI;
        if (lower.endsWith(".vmdk")) return CompressFormat.VMDK;
        if (lower.endsWith(".qcow2")) return CompressFormat.QCOW;
        if (lower.endsWith(".udf")) return CompressFormat.UDF;
        if (lower.endsWith(".sparse")) return CompressFormat.SPARSE;
        if (lower.endsWith(".avb")) return CompressFormat.AVB;
        if (lower.endsWith(".mbr")) return CompressFormat.MBR;
        if (lower.endsWith(".gpt")) return CompressFormat.GPT;
        if (lower.endsWith(".apm")) return CompressFormat.APM;
        if (lower.endsWith(".lvm")) return CompressFormat.LVM;
        if (lower.endsWith(".uefi")) return CompressFormat.UEFI;
        if (lower.endsWith(".erofs")) return CompressFormat.EROFS;
        if (lower.endsWith(".pigm")) return CompressFormat.PIGM; // v1.47.32: PigChat 聊天包
        if (lower.endsWith(".pigc")) return CompressFormat.PIGC; // v1.47.32: PigChat 未压缩包
        if (lower.endsWith(".opus")) return CompressFormat.OPUS;
        if (lower.endsWith(".ivf")) return CompressFormat.AV1;
        if (lower.endsWith(".avif")) return CompressFormat.AVIF;
        // 外部算法包扩展名（.rle 等）——命中时激活对应包
        try {
            for (com.pigpress.core.algo.PigpackManager.PackInfo p :
                    com.pigpress.core.algo.PigpackManager.listInstalled(
                            com.pigpress.core.algo.PigpackManager.context())) {
                if (("cli".equals(p.type) ? p.builtin : true) && p.extension != null && lower.endsWith(p.extension)) {
                    com.pigpress.core.format.ExternalAlgoHandler.activate(p);
                    return CompressFormat.EXTERNAL_PACK;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private List<FileItem> sortFiles(File[] files) {
        // 设置：显示隐藏文件（v1.37.3 实装，此前开关是摆设）
        boolean showHidden = getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("show_hidden", false);
        List<FileItem> items = new ArrayList<>();
        for (File f : files) {
            if (showHidden || !f.isHidden()) items.add(new FileItem(f));
        }
        Collections.sort(items, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
            return a.getName().compareToIgnoreCase(b.getName());
        });
        return items;
    }

    /** 安装 APK（v1.43.3）：先查"允许安装未知应用"开关，再调系统安装器 */
    private void installApk(File f) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26
                    && !getPackageManager().canRequestPackageInstalls()) {
                Toast.makeText(this, "首次使用：请在接下来的页面给 PigPress 开『允许安装』开关", Toast.LENGTH_LONG).show();
                Intent st = new android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:" + getPackageName()));
                st.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(st);
                appendLog("📱 安装 APK: 等待用户授予『允许安装未知应用』");
                return;
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this,
                    getPackageName() + ".fileprovider", f);
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(uri, "application/vnd.android.package-archive");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
            appendLog("📱 安装 APK: " + f.getName() + " → 已调起系统安装器");
        } catch (Exception e) {
            Toast.makeText(this, "调起安装器失败: " + e, Toast.LENGTH_LONG).show();
            LogSession.write("⚠ 安装 APK 失败: " + e);
        }
    }

    /** v1.47.20: 错误浮横幅——底部红条一行摘要，点按开日志抽屉滚到底，12s 自动收 */
    private void buildErrorBanner() {
        errorBanner = new TextView(this);
        errorBanner.setBackgroundColor(0xCCD32F2F);
        errorBanner.setTextColor(0xFFFFFFFF);
        errorBanner.setTextSize(13);
        errorBanner.setMaxLines(2);
        errorBanner.setPadding(28, 16, 28, 16);
        errorBanner.setVisibility(View.GONE);
        errorBanner.setClickable(true);
        errorBanner.setOnClickListener(v -> {
            errorBanner.setVisibility(View.GONE);
            drawerLayout.openDrawer(androidx.core.view.GravityCompat.START);
            scrollViewLog.post(() -> scrollViewLog.fullScroll(View.FOCUS_DOWN));
        });
        // v1.47.23: 挂到 Activity 内容 FrameLayout（android.R.id.content 恒为 FrameLayout，
        // 绝不强转）——156 曾强转 drawerLayout.getChild(0) 为 FrameLayout，主内容是
        // LinearLayout 时启动即崩。横幅加在窗口层，盖住一切且不干扰 DrawerLayout 结构。
        android.widget.FrameLayout content = (android.widget.FrameLayout) findViewById(android.R.id.content);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM);
        int m = (int)(10 * getResources().getDisplayMetrics().density);
        lp.setMargins(m, 0, m, m);
        content.addView(errorBanner, lp);
    }

    private void showErrorBanner(String firstLine) {
        if (errorBanner == null) return;
        errorBanner.setText("⚠ " + (firstLine.length() > 120 ? firstLine.substring(0, 120) : firstLine));
        errorBanner.setVisibility(View.VISIBLE);
        errorBannerHandler.removeCallbacksAndMessages(null);
        errorBannerHandler.postDelayed(() -> errorBanner.setVisibility(View.GONE), 12000);
    }

    private void appendLog(String msg) {
        LogSession.write(msg);   // v1.43.0：汇入全程日志管道
        if (msg.contains("❌") || msg.contains("崩溃")) {
            String first = msg.split("\n")[0];
            runOnUiThread(() -> showErrorBanner(first));
        }
        logBuilder.append(msg).append("\n");
        runOnUiThread(() -> {
            tvLog.setText(logBuilder.toString());
            scrollViewLog.post(() -> scrollViewLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    /**
     * 导出日志到文件
     */
    private void exportLog() {
        try {
            String log = logBuilder.toString();
            if (log.isEmpty()) {
                Toast.makeText(this, "日志为空", Toast.LENGTH_SHORT).show();
                return;
            }

            // 加上设备信息
            String timestamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                java.util.Locale.CHINA).format(new java.util.Date());
            String header = String.format(
                "PigPress 日志导出\n时间: %s\n设备: %s %s (Android %s)\nApp版本: %s\n%s\n",
                timestamp,
                android.os.Build.MANUFACTURER,
                android.os.Build.MODEL,
                android.os.Build.VERSION.RELEASE,
                "v" + BuildConfig.VERSION_NAME,
                "========================================\n"
            );

            String fullLog = header + log;

            // 保存到下载目录
            File outDir = new File(
                android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS), "PigPress");
            if (!outDir.exists()) outDir.mkdirs();
            File outFile = new File(outDir, "pigpress_log_" + timestamp + ".txt");

            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                fos.write(fullLog.getBytes("UTF-8"));
            }

            String path = outFile.getAbsolutePath();
            Toast.makeText(this, "已导出到: " + path, Toast.LENGTH_LONG).show();
            appendLog("日志已导出: " + path);

            // 用 FileProvider 分享
            try {
                Intent shareIntent = new Intent(Intent.ACTION_SEND);
                shareIntent.setType("text/plain");
                shareIntent.putExtra(Intent.EXTRA_STREAM,
                    androidx.core.content.FileProvider.getUriForFile(this,
                        getPackageName() + ".fileprovider", outFile));
                shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(shareIntent, "分享日志"));
            } catch (Exception shareEx) {
                // 分享失败没关系，文件已经写好了
                appendLog("提示: 可在 文件管理 → 下载 → PigPress 找到日志文件");
            }
        } catch (Exception e) {
            Toast.makeText(this, "导出失败: " + e.getMessage(),
                Toast.LENGTH_LONG).show();
            appendLog("导出失败: " + e.getMessage());
        }
    }

    /**
     * 打赏对话框 — 显示微信收款码
     */
    /** 设置入口 */
    private void openSettings() {
        startActivity(new android.content.Intent(this, SettingsActivity.class));
    }

    /** v1.38.0 MT 式顶栏"⋮"菜单：任务进程 / 视图切换 */
    private void showTopMoreMenu() {
        String[] items = {"任务进程 ▤", "切换视图"};
        new AlertDialog.Builder(this)
            .setTitle("PigPress")
            .setItems(items, (d, which) -> {
                if (which == 0) showQueueDialog();
                else cycleViewMode();
            })
            .show();
    }

    private void showDonateDialog() {
        // 放大版二维码
        android.widget.ImageView qrView = new android.widget.ImageView(this);
        qrView.setImageResource(R.drawable.ic_donate_qr);
        qrView.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        qrView.setAdjustViewBounds(true);

        // 等比例缩放到屏幕宽度的 85%
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int qrSize = (int)(screenWidth * 0.85);
        LinearLayout qrContainer = new LinearLayout(this);
        qrContainer.setOrientation(LinearLayout.VERTICAL);
        qrContainer.setGravity(android.view.Gravity.CENTER);
        qrContainer.setPadding(20, 20, 20, 20);
        LinearLayout.LayoutParams qrParams = new LinearLayout.LayoutParams(qrSize, qrSize);
        qrView.setLayoutParams(qrParams);
        qrContainer.addView(qrView);

        new AlertDialog.Builder(this)
            .setTitle("☕ 请作者喝杯咖啡")
            .setView(qrContainer)
            .setMessage("微信扫码打赏\n你的支持是我持续更新的动力 💪")
            .setPositiveButton("关闭", null)
            .setNeutralButton("保存到相册", (d, w) -> {
                saveQrToGallery();
            })
            .show();
    }

    /**
     * 把收款码保存到相册
     */
    private void saveQrToGallery() {
        try {
            // 从 drawable 读出图片
            android.graphics.drawable.Drawable drawable = getDrawable(R.drawable.ic_donate_qr);
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(
                drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight(),
                android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
            drawable.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
            drawable.draw(canvas);

            // 保存到 Pictures/PigPress
            File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_PICTURES), "PigPress");
            if (!dir.exists()) dir.mkdirs();
            File outFile = new File(dir, "donate_qr.png");

            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
            }

            // 通知相册刷新
            Intent mediaScanIntent = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE);
            mediaScanIntent.setData(Uri.fromFile(outFile));
            sendBroadcast(mediaScanIntent);

            Toast.makeText(this, "已保存到 Pictures/PigPress/donate_qr.png",
                Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "保存失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] c = f.listFiles();
            if (c != null) for (File child : c) deleteRecursive(child);
        }
        return f.delete();
    }

    private void copyFile(File src, File dest) throws IOException {
        if (src.isDirectory()) {
            copyDirectory(src, dest);
            return;
        }
        try (FileChannel in = new FileInputStream(src).getChannel();
             FileChannel out = new FileOutputStream(dest).getChannel()) {
            out.transferFrom(in, 0, in.size());
        }
    }

    private void copyDirectory(File src, File dest) throws IOException {
        if (!dest.exists()) dest.mkdirs();
        File[] files = src.listFiles();
        if (files == null) return;
        for (File f : files) copyFile(f, new File(dest, f.getName()));
    }

    // ██████████████████████████████████████████████████
    // ===== 权限 =====
    // ██████████████████████████████████████████████████

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
            == PackageManager.PERMISSION_GRANTED;
    }

    private File getStorageRoot() {
        if (hasStoragePermission()) return Environment.getExternalStorageDirectory();
        return getExternalFilesDir(null);
    }

    private void loadStorageRoot() {
        File root = getStorageRoot();
        if (root != null && root.exists()) {
            loadDirectory(root);
            dirLeft = root;
            dirRight = root;
        } else {
            loadAppDir();
        }
    }

    private void loadAppDir() {
        File appDir = getExternalFilesDir(null);
        if (appDir != null && appDir.exists()) {
            loadDirectory(appDir);
            dirLeft = appDir;
            dirRight = appDir;
        } else {
            loadDirectory(getFilesDir());
        }
    }

    private void checkPermissionAndLoad() {
        if (hasStoragePermission()) {
            loadStorageRoot();
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                new AlertDialog.Builder(this)
                    .setTitle("需要存储权限")
                    .setMessage("PigPress 需要访问文件来压缩/解压。请授予「所有文件访问权限」。")
                    .setPositiveButton("去授权", (d, w) -> {
                        try {
                            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                            intent.setData(Uri.parse("package:" + getPackageName()));
                            allFilesLauncher.launch(intent);
                        } catch (Exception e) {
                            try {
                                Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                                intent.setData(Uri.parse("package:" + getPackageName()));
                                allFilesLauncher.launch(intent);
                            } catch (Exception e2) {
                                Toast.makeText(this, "请手动到设置中授权", Toast.LENGTH_LONG).show();
                                loadAppDir();
                            }
                        }
                    })
                    .setNegativeButton("先用App目录", (d, w) -> loadAppDir())
                    .setCancelable(false)
                    .show();
            } else {
                ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                                 Manifest.permission.WRITE_EXTERNAL_STORAGE}, 100);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 100) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                appendLog("✅ 已获得存储权限");
                loadStorageRoot();
            } else {
                appendLog("⚠ 未授权，使用 App 目录");
                loadAppDir();
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopWatchers();
        executor.shutdown();
    }

    /** dev289: dp 换算（重命名 APK 推荐名 UI 用） */
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
}
