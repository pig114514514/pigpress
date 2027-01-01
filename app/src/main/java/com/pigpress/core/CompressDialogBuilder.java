package com.pigpress.core;

import android.app.AlertDialog;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.GridView;

import com.pigpress.core.algo.PigpackManager;
import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.ui.FileAdapter;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.ui.FileItem;
import com.pigpress.core.ui.ViewMode;

import java.util.ArrayList;
import java.util.List;

/** 压缩格式矩阵 + 参数面板 + 开始压缩组装（dev246 自 MainActivity 迁出） */
class CompressDialogBuilder {
    /** dev246: 压缩弹窗构建器 —— 自 MainActivity 迁出（巨石拆分①，机械迁移 act→act，行为零改动） */
    static void show(MainActivity act) {
        act.mDlgLanes = -2;
        FileAdapter activeAdapter = act.fileAdapter;
        if (act.viewMode == ViewMode.MT_MANAGER) {
            activeAdapter = act.activePanel == 0 ? act.adapterLeft : act.adapterRight;
        }
        List<FileItem> selected = activeAdapter.getSelectedItems();
        if (selected.isEmpty()) {
            Toast.makeText(act, "请先选择文件", Toast.LENGTH_SHORT).show();
            return;
        }

        // 检测 CPU 核心数
        int coreCount = Runtime.getRuntime().availableProcessors();
        final boolean[] coreSelected = new boolean[coreCount];
        // 压缩线程数设置接线：0=全部核心 1=8线程 2=4线程 3=2线程
        int thr = act.settingsPrefs().getInt("threads", 0);
        int nOn = thr == 0 ? coreCount
                : Math.min(coreCount, thr == 1 ? 8 : thr == 2 ? 4 : 2);
        for (int i = 0; i < coreCount; i++) coreSelected[i] = i < nOn;

        // 根据选中文件类型过滤可用格式
        boolean hasDirectory = false;
        for (FileItem item : selected) {
            if (item.isDirectory()) { hasDirectory = true; break; }
        }
        // "单文件"= 只选了一个【非目录】项 — 选文件夹不能算（流式算法无法压目录）
        boolean singleFile = selected.size() == 1 && !hasDirectory;
        String singleName = singleFile ? selected.get(0).getName() : "";

        List<CompressFormat> formatList = new ArrayList<>();
        List<com.pigpress.core.algo.PigpackManager.PackInfo> externalPacks = new ArrayList<>();
        for (CompressFormat fmt : CompressFormat.values()) {
            if (fmt == CompressFormat.EXTERNAL_PACK) continue; // 动态追加到末尾
            switch (fmt.getType()) {
                case ARCHIVE:
                    // 流式格式 (xz/zstd/gzip 等) 只能压单文件 — 多选时也显示但置灰
                    formatList.add(fmt);
                    break;
                case ARCHIVE_READONLY:
                    // 只读格式不在压缩列表中显示
                    break;
                case AUDIO:
                    if (singleFile && !hasDirectory && act.isAudioFile(singleName)) {
                        // 无损壳只装真无损源：有损源(mp3等)转 FLAC/WavPack 会膨胀数倍
                        boolean losslessOnly = (fmt == CompressFormat.FLAC || fmt == CompressFormat.WAVPACK);
                        if (losslessOnly && !act.isLosslessAudio(singleName)) break;
                        formatList.add(fmt);
                    }
                    break;
                case VIDEO:
                    if (singleFile && !hasDirectory && act.isVideoFile(singleName))
                        formatList.add(fmt);
                    break;
                case IMAGE:
                    if (singleFile && !hasDirectory && act.isImageFile(singleName))
                        formatList.add(fmt);
                    break;
            }
        }

        // 外部算法包动态追加（📦 标记）—— v1.45.1: 尊重设置里的"算法显示"开关（关=隐藏，解压路由不受影响）
        for (com.pigpress.core.algo.PigpackManager.PackInfo p :
                com.pigpress.core.algo.PigpackManager.listInstalled(act)) {
            // v1.45.0: cli 型仅内置包可运行（nativeLibraryDir 全机型可执行），外装包仍排除
            if ("cli".equals(p.type) && !p.builtin) continue;
            if (p.uiHidden) continue; // v1.46.1: cjxl 等由专属格式条目承担，不重复出现
            if (!act.settingsPrefs().getBoolean("pack_show_" + p.id, true)) continue;
            formatList.add(CompressFormat.EXTERNAL_PACK);
            externalPacks.add(p);
        }

        final CompressFormat[] formats = formatList.toArray(new CompressFormat[0]);
        final List<com.pigpress.core.algo.PigpackManager.PackInfo> packs = externalPacks;
        String[] formatNames = new String[formats.length];
        int packIdx = 0; // EXTERNAL_PACK 在 formats 里靠后，不能用全局下标取 packs
        for (int i = 0; i < formats.length; i++) {
            if (formats[i] == CompressFormat.EXTERNAL_PACK) {
                com.pigpress.core.algo.PigpackManager.PackInfo p = packs.get(packIdx++);
                formatNames[i] = "📦 " + p.name + " (" + p.type + ")";
            } else {
                // 显示为 "算法 — .后缀"
                formatNames[i] = formats[i].getDisplayName() + " — " + formats[i].getExtension();
            }
        }

        LinearLayout layout = new LinearLayout(act);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(50, 30, 50, 30);

        // 批量模式: 每个文件单独压缩成独立压缩包 (仅多选时显示)
        // 先创建 — 流式格式的置灰状态依赖它
        final CheckBox cbEachFile = new CheckBox(act);
        cbEachFile.setText("单独压缩这些文件（每个文件一个独立压缩包）");
        cbEachFile.setVisibility(selected.size() > 1 ? View.VISIBLE : View.GONE);

        // 格式可用性: dev244 全格式恒可用（组合压缩兜底），fmtEnabled 仅保留结构
        final boolean[] fmtEnabled = new boolean[formats.length];
        final boolean fHasDirectory = hasDirectory;
        final boolean fSingleFile = singleFile;
        final Runnable refreshEnabled = new Runnable() {
            @Override public void run() {
                // dev244: 灰显机制整体拆除（TA 钦定"压多文件不变灰"）——
                // 组合压缩兜底后（v1.47.30 自动 TAR 包装 + v1.47.34 解禁），
                // 目录/多选场景流式格式本来就能走 tarCombined，置灰已是死逻辑
                for (int i = 0; i < formats.length; i++) fmtEnabled[i] = true;
            }
        };
        refreshEnabled.run();

        // 格式选择（dev244: 全格式恒可选，不再灰字）
        final Spinner spFormat = new Spinner(act);
        android.widget.ArrayAdapter<String> fmtAdapter =
            new android.widget.ArrayAdapter<>(act,
                android.R.layout.simple_spinner_dropdown_item, formatNames) {
            @Override
            public View getView(int position, View convertView, android.view.ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                ((TextView) v.findViewById(android.R.id.text1)).setTextColor(
                    fmtEnabled[position] ? act.getColor(R.color.text_primary)
                                         : act.getColor(R.color.text_tertiary));
                return v;
            }
            @Override
            public View getDropDownView(int position, View convertView, android.view.ViewGroup parent) {
                View v = super.getDropDownView(position, convertView, parent);
                ((TextView) v.findViewById(android.R.id.text1)).setTextColor(
                    fmtEnabled[position] ? act.getColor(R.color.text_primary)
                                         : act.getColor(R.color.text_tertiary));
                return v;
            }
        };
        spFormat.setAdapter(fmtAdapter);
        layout.addView(spFormat);
        final int[] lastValidPos = {0}; // v1.47.2b: 提前声明（芯片点击直调路径要用）
        // v1.47.2: 格式矩阵 — Spinner 保留作状态中枢（视觉隐藏，级别/字典/启动链全靠它），
        // 上面铺 3 列宫格芯片（朋友建议"矩阵"），点芯片 = setSelection，选中高亮/禁用灰显
        // ⚠ v1.47.2b 实证：GONE 的 Spinner 不参与布局 → onItemSelected 死亡回调，
        //   高亮/参数联动全改芯片直调（buildParams 自带 removeAllViews 可安全直调）
        spFormat.setVisibility(View.GONE);
        final Runnable[] chipRefresh = new Runnable[1]; // listener 阶段才接线，先占位
        final Runnable[] bpRef = new Runnable[1]; // buildParams 转发（声明在下方，lambda 前向引用不允许）
        final Runnable[] restoreLevelRef = new Runnable[1]; // v1.47.7: 级别记忆转发（声明早于芯片 lambda）
        android.widget.GridLayout chipGrid = new android.widget.GridLayout(act);
        chipGrid.setColumnCount(3);
        final TextView[] chipViews = new TextView[formats.length];
        float dens = act.getResources().getDisplayMetrics().density;
        for (int i = 0; i < formats.length; i++) {
            final int idx = i;
            // v1.47.6: 设置里停用的算法直接不显示（TA：看着太乱）；解压不受影响（AlgoGate 语义）
            if (!com.pigpress.core.engine.AlgoGate.on(act, formats[i].name())) {
                chipViews[i] = null;
                continue;
            }
            TextView chip = new TextView(act);
            if (formats[i] == CompressFormat.EXTERNAL_PACK) {
                chip.setText(formatNames[i]); // 📦 包名 (type)，原样
            } else {
                // 名称大字 + 后缀小字
                android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(formats[i].getDisplayName());
                sb.append(" ").append(formats[i].getExtension());
                sb.setSpan(new android.text.style.RelativeSizeSpan(0.68f), formats[i].getDisplayName().length(), sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new android.text.style.ForegroundColorSpan(act.getColor(R.color.text_tertiary)),
                    formats[i].getDisplayName().length(), sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                chip.setText(sb);
            }
            chip.setPadding((int)(14 * dens), (int)(9 * dens), (int)(14 * dens), (int)(9 * dens));
            chip.setGravity(android.view.Gravity.CENTER);
            chip.setBackgroundResource(R.drawable.bg_chip);
            // 初始就给色：可用=深字、禁用=浅字（v1.47.2b：多文件时不再一片灰没区分）
            chip.setTextColor(act.getColor(fmtEnabled[i] ? R.color.text_primary : R.color.text_tertiary));
            android.widget.GridLayout.LayoutParams glp = new android.widget.GridLayout.LayoutParams();
            glp.setMargins((int)(3 * dens), (int)(3 * dens), (int)(3 * dens), (int)(3 * dens));
            glp.width = 0; // 均分列宽
            glp.columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f);
            chip.setLayoutParams(glp);
            chip.setOnClickListener(v -> {
                // dev244: 不再按 fmtEnabled 拦截（灰显已拆，目录/多选走 tarCombined 兜底）
                if (!com.pigpress.core.engine.AlgoGate.on(act, formats[idx].name())) {
                    Toast.makeText(act,
                        "该算法已在 设置→压缩算法启用 中停用（解压不受影响）",
                        Toast.LENGTH_SHORT).show();
                    return;
                }
                spFormat.setSelection(idx, false);
                lastValidPos[0] = idx;
                if (bpRef[0] != null) bpRef[0].run(); // 直调：GONE Spinner 的回调不可靠（v1.47.2b 实证）
                if (restoreLevelRef[0] != null) restoreLevelRef[0].run(); // v1.47.7 级别记忆
                if (chipRefresh[0] != null) chipRefresh[0].run();
            });
            chipViews[i] = chip;
            chipGrid.addView(chip);
        }
        chipRefresh[0] = () -> {
            int sel = lastValidPos[0]; // 用自维护选中位，不依赖 Spinner 回调
            for (int i = 0; i < chipViews.length; i++) {
                if (chipViews[i] == null) continue;
                boolean gate = com.pigpress.core.engine.AlgoGate.on(act, formats[i].name());
                boolean on = i == sel && fmtEnabled[i] && gate;
                chipViews[i].setBackgroundResource(on ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
                chipViews[i].setTextColor(act.getColor(on ? R.color.text_on_button
                    : (fmtEnabled[i] && gate) ? R.color.text_primary : R.color.text_tertiary));
            }
        };
        chipRefresh[0].run(); // 首帧高亮（含算法闸门灰显）
        android.widget.ScrollView chipScroll = new android.widget.ScrollView(act);
        chipScroll.addView(chipGrid);
        layout.addView(chipScroll);
        // 矩阵超过 ~7 行时收进滚动区，防对话框顶穿屏幕
        chipScroll.post(() -> {
            int h = chipGrid.getHeight();
            int max = (int)(300 * dens);
            if (h > max) chipScroll.getLayoutParams().height = max;
        });
        layout.addView(cbEachFile);
        cbEachFile.setOnCheckedChangeListener((b, c) -> {
            refreshEnabled.run();
            fmtAdapter.notifyDataSetChanged();
            if (chipRefresh[0] != null) chipRefresh[0].run(); // 勾选联动禁用态
            // 重新触发选中判定，让 Spinner 重绑已选中的收起态视图
            spFormat.setSelection(spFormat.getSelectedItemPosition(), false);
        });
        // 压缩成功后删除源文件
        final CheckBox cbDeleteSource = new CheckBox(act);
        cbDeleteSource.setText("压缩后删除源文件");
        cbDeleteSource.setChecked(act.settingsPrefs().getBoolean("del_src_default", false)); // 设置默认值接线
        layout.addView(cbDeleteSource);

        // 分卷大小 — 压缩完成后切分为 .001/.002...（7-Zip 式命名）
        TextView tvVolTitle = new TextView(act);
        tvVolTitle.setText("分卷大小:");
        tvVolTitle.setPadding(0, 20, 0, 5);
        layout.addView(tvVolTitle);
        final Spinner spVolume = new Spinner(act);
        spVolume.setAdapter(new android.widget.ArrayAdapter<>(act,
            android.R.layout.simple_spinner_dropdown_item,
            new String[]{"不分卷", "1 MB", "10 MB", "50 MB", "100 MB", "500 MB", "1 GB"}));
        layout.addView(spVolume);

        // 动态参数容器 — 根据格式类型切换内容
        final LinearLayout paramContainer = new LinearLayout(act);
        paramContainer.setOrientation(LinearLayout.VERTICAL);
        layout.addView(paramContainer);

        // CPU 核心选择 — 始终显示在底部
        TextView tvCpuTitle = new TextView(act);
        tvCpuTitle.setText("CPU 核心 (共 " + coreCount + " 核):");
        tvCpuTitle.setPadding(0, 20, 0, 5);
        layout.addView(tvCpuTitle);

        LinearLayout coreRow = new LinearLayout(act);
        coreRow.setOrientation(LinearLayout.HORIZONTAL);
        final android.widget.ToggleButton[] coreButtons = new android.widget.ToggleButton[coreCount];
        for (int i = 0; i < coreCount; i++) {
            final int idx = i;
            android.widget.ToggleButton btn = new android.widget.ToggleButton(act);
            btn.setTextOn("核" + idx);
            btn.setTextOff("核" + idx);
            btn.setText("核" + idx);
            btn.setChecked(coreSelected[idx]); // 线程设置初始态
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            btn.setLayoutParams(lp);
            btn.setOnCheckedChangeListener((button, checked) -> coreSelected[idx] = checked);
            coreButtons[i] = btn;
            coreRow.addView(btn);
        }
        layout.addView(coreRow);

        // 全选/全不选按钮
        LinearLayout coreCtrlRow = new LinearLayout(act);
        coreCtrlRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnAllCores = new Button(act);
        btnAllCores.setText("全选");
        btnAllCores.setOnClickListener(v -> {
            for (int i = 0; i < coreCount; i++) {
                coreButtons[i].setChecked(true);
                coreSelected[i] = true;
            }
        });
        Button btnBigCores = new Button(act);
        btnBigCores.setText("仅大核");
        btnBigCores.setOnClickListener(v -> {
            // 大核通常是后一半的核心
            int bigStart = coreCount / 2;
            for (int i = 0; i < coreCount; i++) {
                boolean big = i >= bigStart;
                coreButtons[i].setChecked(big);
                coreSelected[i] = big;
            }
        });
        Button btnSmallCores = new Button(act);
        btnSmallCores.setText("仅小核");
        btnSmallCores.setOnClickListener(v -> {
            int bigStart = coreCount / 2;
            for (int i = 0; i < coreCount; i++) {
                boolean small = i < bigStart;
                coreButtons[i].setChecked(small);
                coreSelected[i] = small;
            }
        });
        coreCtrlRow.addView(btnAllCores);
        coreCtrlRow.addView(btnBigCores);
        coreCtrlRow.addView(btnSmallCores);
        layout.addView(coreCtrlRow);

        // v1.47.37: 并行任务数 — 就地可调（勾"单独压缩"+多文件时显示）；-1=自动扫描
        act.mDlgLanes = act.readBatchLanes();
        final TextView tvLanes = new TextView(act);
        final Button btnLanes = new Button(act);
        Runnable updLanesLabel = () -> btnLanes.setText(act.mDlgLanes < 0 ? "并行任务数: 自动扫描" : "并行任务数: " + act.mDlgLanes + " 路");
        updLanesLabel.run();
        btnLanes.setOnClickListener(v -> {
            String[] opts = {"自动扫描（按内存/核数/格式定）", "1 路（串行）", "2 路", "3 路", "4 路", "5 路", "6 路"};
            int cur = act.mDlgLanes < 0 ? 0 : Math.min(act.mDlgLanes, 6);
            new AlertDialog.Builder(act)
                .setTitle("并行任务数（批量压缩时同时跑几路）")
                .setSingleChoiceItems(opts, cur, (d, which) -> {
                    act.mDlgLanes = which == 0 ? -1 : which;
                    updLanesLabel.run();
                    d.dismiss();
                })
                .setNegativeButton("取消", null).show();
        });
        tvLanes.setText("并行任务数 (批量时生效):");
        tvLanes.setPadding(0, 20, 0, 5);
        LinearLayout lanesWrap = new LinearLayout(act);
        lanesWrap.setOrientation(LinearLayout.VERTICAL);
        lanesWrap.addView(tvLanes);
        lanesWrap.addView(btnLanes);
        lanesWrap.setVisibility(cbEachFile.isChecked() && selected.size() > 1 ? View.VISIBLE : View.GONE);
        cbEachFile.setOnCheckedChangeListener((b, c) ->
                lanesWrap.setVisibility(c && selected.size() > 1 ? View.VISIBLE : View.GONE));
        layout.addView(lanesWrap);

        // 引用供 lambda 使用
        final SeekBar[] sbLevel = {null};
        final SeekBar[] sbBitrate = {null};
        final android.widget.CheckBox[] sbWvHybrid = {null};
        final SeekBar[] sbWvBitrate = {null};
        final TextView[] tvLevelLabel = {null};
        final TextView[] tvBitrateLabel = {null};
        final TextView[] tvQualityLabel = {null};
        final SeekBar[] sbQuality = {null};
        final TextView[] tvSpeedLabel = {null};
        final SeekBar[] sbSpeed = {null};
        final TextView[] tvCrfLabel = {null};
        final SeekBar[] sbCrf = {null};
        final TextView[] tvAv1SpeedLabel = {null};
        final SeekBar[] sbAv1Speed = {null};
        final Spinner[] spDict = {null};
        final Spinner[] spSampleRate = {null};
        final Spinner[] spChannels = {null};
        // v1.33.0 ZIP/7z 加密压缩密码（对话框级；null=不加密）。放 buildParams 外：切格式再切回来不丢
        // dev291: 7z 固实开关（APK 仓库模式——原包直存，跨包重复内容 solid+大字典免费去重，还原逐字节一致保签名）
        final boolean[] solidHolder = {false};
        final String[] pwdHolder = {null};

        // v1.47.36: LRZIP 后端上压缩面板（原埋设置页，TA 反馈容易找不到）；
        // 对话框级默认取设置页值，面板里改只影响本次，不回写设置
        final String[] LRZIP_BACKENDS = {"LZMA（默认）", "LZO（最快）", "GZIP", "BZIP2", "ZPAQ（怪物档）", "无压缩（仅去重）"};
        final String[] lrzBackendHolder = {act.settingsPrefs().getString("lrzip_backend", "LZMA（默认）")};
        final int[] lrzWindowHolder = {0};  // dev246: 0=自动

        // 根据格式类型构建参数 UI
        Runnable buildParams = () -> {
            paramContainer.removeAllViews();
            CompressFormat fmt = formats[spFormat.getSelectedItemPosition()];
            CompressFormat.FormatType type = fmt.getType();

            // 分卷仅归档格式生效（切分发生在压缩后），音频/视频/图片转码格式藏掉选择器
            boolean volOk = (type == CompressFormat.FormatType.ARCHIVE);
            tvVolTitle.setVisibility(volOk ? View.VISIBLE : View.GONE);
            spVolume.setVisibility(volOk ? View.VISIBLE : View.GONE);

            if (type == CompressFormat.FormatType.ARCHIVE) {
                // 按格式定制参数 — 不同算法有不同级别范围和选项
                switch (fmt) {

                case TAR: {
                    // 纯打包，无压缩参数
                    TextView tv = new TextView(act);
                    tv.setText("TAR 仅打包不压缩，无额外参数");
                    tv.setPadding(0, 20, 0, 5);
                    tv.setTextColor(act.getColor(R.color.text_tertiary));
                    paramContainer.addView(tv);
                    sbLevel[0] = null;
                    spDict[0] = null;
                    break;
                }

                case CMIX: {
                    // cmix: 永远最大压缩，无级别/字典选择
                    // 字典是内置 english.dic，自动加载
                    TextView tv = new TextView(act);
                    tv.setText("cmix 使用最大压缩率 (context mixing + LSTM)\n"
                            + "字典自动加载，无参数可调\n"
                            + "⚠ 速度极慢 (KB/s 级)");
                    tv.setPadding(0, 20, 0, 5);
                    tv.setTextColor(act.getColor(R.color.text_tertiary));
                    paramContainer.addView(tv);
                    sbLevel[0] = null;
                    spDict[0] = null;
                    break;
                }

                case PAQ8: {
                    // v1.47.37: paq8px 级别 1-9（0-12 护栏收窄，TA 钦定保守）
                    TextView tvP = new TextView(act);
                    tvP.setText("压缩级别: 5 (推荐)");
                    tvP.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvP);
                    tvLevelLabel[0] = tvP;
                    SeekBar sbP = new SeekBar(act);
                    sbP.setMax(8); // 1-9
                    sbP.setProgress(4); // 默认 5
                    sbP.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar sb, int pr, boolean f) {
                            int lvl = pr + 1;
                            String desc = lvl <= 2 ? "入门(也吃大内存)" : lvl <= 5 ? "推荐" : lvl <= 7 ? "高压缩(极慢)" : "极限(极慢+3GB内存)";
                            tvP.setText("压缩级别: " + lvl + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar sb) {}
                        public void onStopTrackingTouch(SeekBar sb) {}
                    });
                    paramContainer.addView(sbP);
                    sbLevel[0] = sbP;
                    break;
                }

                case ZPAQ: {
                    // ZPAQ: 级别 0-5
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 3 (较好)");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(5);
                    sb.setProgress(3);
                    String[] zpaqLabels = {"存储(0)", "快速(1)", "较好(2)", "更好(3)", "很好(4)", "最高(5)"};
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            tvL.setText("压缩级别: " + p + " (" + zpaqLabels[p].replaceAll("\\(.*\\)", "") + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                case LRZIP: {
                    // v1.47.36: 后端选择器上面板
                    TextView tvB = new TextView(act);
                    tvB.setText("LRZIP 后端:");
                    tvB.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvB);
                    android.widget.Spinner spBe = new android.widget.Spinner(act);
                    spBe.setAdapter(new android.widget.ArrayAdapter<>(act,
                        android.R.layout.simple_spinner_dropdown_item, LRZIP_BACKENDS));
                    int bi = 0;
                    for (int i = 0; i < LRZIP_BACKENDS.length; i++)
                        if (LRZIP_BACKENDS[i].equals(lrzBackendHolder[0])) bi = i;
                    spBe.setSelection(bi);
                    spBe.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                        @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int pos, long id) {
                            lrzBackendHolder[0] = LRZIP_BACKENDS[pos];
                        }
                        @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
                    });
                    paramContainer.addView(spBe);

                    // dev246: 窗口档（TA 实证手机跑不开大窗口）——UI 标实测内存，自动档跟可用内存走
                    TextView tvW = new TextView(act);
                    tvW.setText("rzip 窗口:");
                    tvW.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvW);
                    final String[] WINS = {"自动（可用内存 >4GB 给猛档）", "安全 64MB（预估驻留 ~250MB）", "猛 256MB（预估驻留 ~1GB · 易被杀）"};
                    android.widget.Spinner spWin = new android.widget.Spinner(act);
                    spWin.setAdapter(new android.widget.ArrayAdapter<>(act,
                        android.R.layout.simple_spinner_dropdown_item, WINS));
                    spWin.setSelection(0);
                    spWin.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                        @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int pos, long id) {
                            lrzWindowHolder[0] = pos == 1 ? 64 : pos == 2 ? 256 : 0;
                        }
                        @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
                    });
                    paramContainer.addView(spWin);
                    break;
                }

                case ZSTD: {
                    // ZSTD: 级别 1-22 (默认 3)
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 3");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(21); // 1-22, progress 0-21
                    sb.setProgress(2); // 默认 3
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            int lvl = p + 1;
                            String desc = lvl <= 3 ? "快速" : lvl <= 10 ? "标准" : lvl <= 15 ? "高压缩" : lvl <= 19 ? "超高" : "极致 (超慢)";
                            tvL.setText("压缩级别: " + lvl + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                case LZ4: {
                    // LZ4: 级别 1-12 (LZ4 HC, 默认 9)
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 9");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(11); // 1-12
                    sb.setProgress(8); // 默认 9
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            int lvl = p + 1;
                            String desc = lvl <= 3 ? "快速" : lvl <= 9 ? "标准" : "高压缩 (HC)";
                            tvL.setText("压缩级别: " + lvl + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                case Z: {
                    TextView tv = new TextView(act);
                    tv.setText(".Z (Unix compress) 无参数 — LZW 16 位，古董兼容");
                    tv.setPadding(0, 20, 0, 5);
                    tv.setTextColor(act.getColor(R.color.text_tertiary));
                    paramContainer.addView(tv);
                    sbLevel[0] = null;
                    spDict[0] = null;
                    break;
                }

                case KANZI: {
                    TextView tvK = new TextView(act);
                    tvK.setText("压缩级别: 3 (纯 Java, 版本锁定)");
                    tvK.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvK);
                    tvLevelLabel[0] = tvK;

                    SeekBar sbK = new SeekBar(act);
                    sbK.setMax(9); sbK.setProgress(3);
                    sbK.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            String d = p <= 3 ? "快速" : p <= 6 ? "标准" : "高压缩";
                            tvK.setText("压缩级别: " + p + " (" + d + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sbK);
                    sbLevel[0] = sbK;
                    spDict[0] = null;
                    break;
                }

                case LZFSE: {
                    TextView tv = new TextView(act);
                    tv.setText("LZFSE (Apple) 无参数 — LZVN 内核，解码极快");
                    tv.setPadding(0, 20, 0, 5);
                    tv.setTextColor(act.getColor(R.color.text_tertiary));
                    paramContainer.addView(tv);
                    sbLevel[0] = null;
                    spDict[0] = null;
                    break;
                }

                case SNAPPY: {
                    TextView tv = new TextView(act);
                    tv.setText("Snappy (Google) 无参数 — 实时压缩，解压速度天花板");
                    tv.setPadding(0, 20, 0, 5);
                    tv.setTextColor(act.getColor(R.color.text_tertiary));
                    paramContainer.addView(tv);
                    sbLevel[0] = null;
                    spDict[0] = null;
                    break;
                }

                case BROTLI: {
                    // Brotli: 级别 0-11（10-11 极限档）
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 11 (标准)");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(11); // 0-11
                    sb.setProgress(11); // 默认 11
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            String desc = p <= 4 ? "快速" : p <= 9 ? "标准" : "极限";
                            tvL.setText("压缩级别: " + p + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                case GZIP: {
                    // GZIP: 级别 1-12（libdeflate 引擎；10-12 为极限档，输出仍是标准 gzip）
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 6 (标准)");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(11); // 1-12
                    sb.setProgress(5); // 默认 6
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            int lvl = p + 1;
                            String desc = lvl <= 3 ? "快速" : lvl <= 6 ? "标准" : lvl <= 9 ? "高压缩" : "极限";
                            tvL.setText("压缩级别: " + lvl + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                case BZIP2: {
                    // BZIP2: 级别 1-9 (默认 6)
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 6");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(8); // 1-9
                    sb.setProgress(5); // 默认 6
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            int lvl = p + 1;
                            String desc = lvl <= 3 ? "快速" : lvl <= 6 ? "标准" : "高压缩";
                            tvL.setText("压缩级别: " + lvl + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                case ZIP: case SEVEN_Z: {
                    // ZIP/7z: 级别 0-9 (0=存储, 默认 5)
                    String fmtName = fmt == CompressFormat.ZIP ? "ZIP" : "7z";
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 5");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(9);
                    sb.setProgress(5);
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            String desc = p == 0 ? "存储" : p <= 3 ? "快速" : p <= 7 ? "标准" : "高压缩";
                            tvL.setText("压缩级别: " + p + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;

                    if (fmt == CompressFormat.SEVEN_Z) {
                        // dev291: 7z 固实 + 字典（APK 仓库模式）。ZIP 无固实语义不显示
                        android.widget.CheckBox cbSolid = new android.widget.CheckBox(act);
                        cbSolid.setAllCaps(false);
                        cbSolid.setText("固实压缩 (APK 仓库模式)");
                        cbSolid.setChecked(solidHolder[0]);
                        cbSolid.setOnCheckedChangeListener((b, ck) -> solidHolder[0] = ck);
                        paramContainer.addView(cbSolid);
                        cbSolid.setOnLongClickListener(v -> {
                            android.widget.Toast.makeText(act, "跨包重复内容只存一份：同应用多版本实测省 90%+，还原逐字节一致保签名。需配大字典 (256MB)", android.widget.Toast.LENGTH_LONG).show();
                            return true;
                        });

                        TextView tvD7 = new TextView(act);
                        tvD7.setText("字典大小:");
                        tvD7.setPadding(0, 20, 0, 5);
                        paramContainer.addView(tvD7);
                        Spinner sp7 = new Spinner(act);
                        sp7.setAdapter(new ArrayAdapter<>(act, android.R.layout.simple_spinner_dropdown_item,
                            new String[]{"1 MB", "4 MB", "16 MB", "64 MB", "256 MB"}));
                        sp7.setSelection(3); // 默认 64MB（mx9 同款）；仓库模式选 256MB
                        paramContainer.addView(sp7);
                        spDict[0] = sp7;
                    } else {
                        spDict[0] = null;
                    }

                    // v1.33.0 加密压缩 — ZIP AES-256 / 7z AES-256+头加密（点按弹密码设置框）
                    android.widget.Button btnPwd = new android.widget.Button(act);
                    btnPwd.setAllCaps(false);
                    btnPwd.setText(pwdHolder[0] != null ? "🔒 密码：已设置（点此修改）" : "🔒 密码：未设置（点此加密）");
                    btnPwd.setOnClickListener(v -> act.showPasswordSetDialog(pwdHolder, btnPwd));
                    paramContainer.addView(btnPwd);
                    break;
                }

                case XZ: case LZMA: {
                    // XZ/LZMA: 级别 0-9 + 字典大小 (默认 16MB)
                    String fmtName = fmt == CompressFormat.XZ ? "XZ/LZMA2" : "LZMA";
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 5");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(9);
                    sb.setProgress(5);
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            String desc = p == 0 ? "存储" : p <= 3 ? "快速" : p <= 7 ? "标准" : "高压缩 (慢)";
                            tvL.setText("压缩级别: " + p + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;

                    TextView tvD = new TextView(act);
                    tvD.setText("字典大小:");
                    tvD.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvD);

                    Spinner sp = new Spinner(act);
                    sp.setAdapter(new ArrayAdapter<>(act, android.R.layout.simple_spinner_dropdown_item,
                        new String[]{"1 MB", "4 MB", "16 MB", "64 MB", "256 MB"}));
                    sp.setSelection(2); // 默认16MB
                    paramContainer.addView(sp);
                    spDict[0] = sp;
                    break;
                }

                case PCOMPRESS: {
                    // PCompress lzmaMt: 级别 1-14（10-14 为 27bit 字典+fb128 重档，内存换压缩率）
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 9");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(14);
                    sb.setProgress(9);
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            String tag = p >= 10 ? " (重档·耗内存)" : "";
                            tvL.setText("压缩级别: " + p + tag);
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                case EXTERNAL_PACK: {
                    // v1.45.4: 插件专属档位说明（paq8 定制；其他插件走通用描述）
                    int pos = spFormat.getSelectedItemPosition();
                    com.pigpress.core.algo.PigpackManager.PackInfo pk = null;
                    int cnt = 0;
                    for (int i = 0; i <= pos && i < formats.length; i++) {
                        if (formats[i] == CompressFormat.EXTERNAL_PACK) pk = packs.get(cnt++);
                    }
                    final boolean isPaq = pk != null && pk.id != null && pk.id.contains("paq8");
                    final TextView tvL = new TextView(act);
                    tvL.setText(isPaq ? "档位: 3" : "压缩级别: 5");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(9);          // progress 即档位 (runCli 已夹 1-9)
                    sb.setProgress(isPaq ? 3 : 5);
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            String desc;
                            if (isPaq) {
                                // 依据 v1.45.3 云端实测：-1 档 ~395MB；高档内存阶梯上涨
                                desc = p <= 1 ? "最省内存 (实测约 400MB)"
                                     : p <= 3 ? "低耗 (手机推荐)"
                                     : p <= 6 ? "标准 (内存渐涨, 1GB+)"
                                     : "重档·手机慎用 (LMK 风险)";
                            } else {
                                desc = p <= 3 ? "快速" : p <= 6 ? "标准" : "高压缩";
                            }
                            tvL.setText((isPaq ? "档位: " : "压缩级别: ") + p + " (" + desc + ")");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }

                default: {
                    // 通用归档格式: 级别 0-9, 无字典
                    TextView tvL = new TextView(act);
                    tvL.setText("压缩级别: 5");
                    tvL.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvL);
                    tvLevelLabel[0] = tvL;

                    SeekBar sb = new SeekBar(act);
                    sb.setMax(9);
                    sb.setProgress(5);
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) { tvL.setText("压缩级别: " + p); }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sb);
                    sbLevel[0] = sb;
                    spDict[0] = null;
                    break;
                }
                } // end switch

            } else if (type == CompressFormat.FormatType.AUDIO) {
                if (fmt == CompressFormat.FLAC) {
                    TextView tvF = new TextView(act);
                    tvF.setText("压缩级别: 5 (无损, 0 最快 8 最小)");
                    tvF.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvF);
                    tvLevelLabel[0] = tvF;

                    SeekBar sbF = new SeekBar(act);
                    sbF.setMax(8); sbF.setProgress(5);
                    sbF.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) { tvF.setText("压缩级别: " + p + " (无损)"); }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sbF);
                    sbLevel[0] = sbF;
                    spDict[0] = null;
                    sbBitrate[0] = null;
                    spSampleRate[0] = null;
                    spChannels[0] = null;
                } else if (fmt == CompressFormat.WAVPACK) {
                    // WavPack：级别滑条 + 混合模式（有损）开关 + 码率
                    TextView tvW = new TextView(act);
                    tvW.setText("压缩级别: 5 (无损, 1-3 快 / 4-6 标准 / 7-9 高)");
                    tvW.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvW);
                    tvLevelLabel[0] = tvW;

                    SeekBar sbW = new SeekBar(act);
                    sbW.setMax(9); sbW.setProgress(5);
                    sbW.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            tvW.setText("压缩级别: " + Math.max(1, p));
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sbW);
                    sbLevel[0] = sbW;
                    spDict[0] = null;

                    final android.widget.CheckBox cbHybrid = new android.widget.CheckBox(act);
                    cbHybrid.setText("混合模式（⚠ 有损：.wv + 损失校正文件分离存档）");
                    paramContainer.addView(cbHybrid);

                    TextView tvK = new TextView(act);
                    tvK.setText("混合码率: 96 kbps");
                    tvK.setPadding(0, 10, 0, 5);
                    tvK.setTextColor(act.getColor(R.color.text_tertiary));
                    paramContainer.addView(tvK);
                    SeekBar sbK2 = new SeekBar(act);
                    sbK2.setMax(288); sbK2.setProgress(64); // 32 + 64 = 96 kbps
                    sbK2.setEnabled(false);
                    sbK2.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            tvK.setText("混合码率: " + (p + 32) + " kbps");
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sbK2);
                    cbHybrid.setOnCheckedChangeListener((b, c) -> {
                        sbK2.setEnabled(c);
                        tvK.setTextColor(act.getColor(c ? R.color.text_primary : R.color.text_tertiary));
                    });
                    sbWvHybrid[0] = cbHybrid;
                    sbWvBitrate[0] = sbK2;
                    sbBitrate[0] = null;
                    spSampleRate[0] = null;
                    spChannels[0] = null;
                } else {
                // 音频: 码率 + 采样率 + 声道
                TextView tvB = new TextView(act);
                tvB.setText("码率: 64 kbps");
                tvB.setPadding(0, 20, 0, 5);
                paramContainer.addView(tvB);
                tvBitrateLabel[0] = tvB;

                SeekBar sb = new SeekBar(act);
                sb.setMax(480); // 16-496 kbps
                sb.setProgress(48); // 64 kbps (16+48=64)
                sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar s, int p, boolean f) {
                        int kbps = p + 16;
                        tvB.setText("码率: " + kbps + " kbps");
                    }
                    public void onStartTrackingTouch(SeekBar s) {}
                    public void onStopTrackingTouch(SeekBar s) {}
                });
                paramContainer.addView(sb);
                sbBitrate[0] = sb;

                TextView tvS = new TextView(act);
                tvS.setText("采样率:");
                tvS.setPadding(0, 20, 0, 5);
                paramContainer.addView(tvS);

                Spinner sp = new Spinner(act);
                sp.setAdapter(new ArrayAdapter<>(act, android.R.layout.simple_spinner_dropdown_item,
                    new String[]{"8000 Hz", "12000 Hz", "16000 Hz", "24000 Hz", "48000 Hz"}));
                sp.setSelection(4); // 默认48000
                paramContainer.addView(sp);
                spSampleRate[0] = sp;

                TextView tvC = new TextView(act);
                tvC.setText("声道:");
                tvC.setPadding(0, 20, 0, 5);
                paramContainer.addView(tvC);

                Spinner spC = new Spinner(act);
                spC.setAdapter(new ArrayAdapter<>(act, android.R.layout.simple_spinner_dropdown_item,
                    new String[]{"单声道 (1)", "立体声 (2)"}));
                spC.setSelection(1);
                paramContainer.addView(spC);
                spChannels[0] = spC;
                }
            } else if (type == CompressFormat.FormatType.IMAGE) {
                if (fmt == CompressFormat.JXL) {
                    TextView tvJ = new TextView(act);
                    tvJ.setText("质量: 90 (无损=100)");
                    tvJ.setPadding(0, 20, 0, 5);
                    paramContainer.addView(tvJ);
                    tvQualityLabel[0] = tvJ;

                    SeekBar sbJ = new SeekBar(act);
                    sbJ.setMax(99); sbJ.setProgress(89);
                    sbJ.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar s, int p, boolean f) {
                            tvJ.setText(p == 99 ? "质量: 100 (无损)" : "质量: " + (p + 1));
                        }
                        public void onStartTrackingTouch(SeekBar s) {}
                        public void onStopTrackingTouch(SeekBar s) {}
                    });
                    paramContainer.addView(sbJ);
                    sbQuality[0] = sbJ;
                    sbSpeed[0] = null;
                } else {
                // 图片: 质量 + 编码速度
                TextView tvQ = new TextView(act);
                tvQ.setText("质量: 60");
                tvQ.setPadding(0, 20, 0, 5);
                paramContainer.addView(tvQ);
                tvQualityLabel[0] = tvQ;

                SeekBar sb = new SeekBar(act);
                sb.setMax(99);
                sb.setProgress(59);
                sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar s, int p, boolean f) { tvQ.setText("质量: " + (p+1)); }
                    public void onStartTrackingTouch(SeekBar s) {}
                    public void onStopTrackingTouch(SeekBar s) {}
                });
                paramContainer.addView(sb);
                sbQuality[0] = sb;

                TextView tvSp = new TextView(act);
                tvSp.setText("编码速度: 6 (越高越快, 质量越低)");
                tvSp.setPadding(0, 20, 0, 5);
                paramContainer.addView(tvSp);
                tvSpeedLabel[0] = tvSp;

                SeekBar sbSp = new SeekBar(act);
                sbSp.setMax(9);
                sbSp.setProgress(6);
                sbSp.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar s, int p, boolean f) { tvSp.setText("编码速度: " + p); }
                    public void onStartTrackingTouch(SeekBar s) {}
                    public void onStopTrackingTouch(SeekBar s) {}
                });
                paramContainer.addView(sbSp);
                sbSpeed[0] = sbSp;
                }
            } else if (type == CompressFormat.FormatType.VIDEO) {
                // 视频: CRF + 速度
                TextView tvC = new TextView(act);
                tvC.setText("CRF: 32 (越大压缩率越高, 质量越低)");
                tvC.setPadding(0, 20, 0, 5);
                paramContainer.addView(tvC);
                tvCrfLabel[0] = tvC;

                SeekBar sb = new SeekBar(act);
                sb.setMax(60);
                sb.setProgress(32);
                sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar s, int p, boolean f) { tvC.setText("CRF: " + p); }
                    public void onStartTrackingTouch(SeekBar s) {}
                    public void onStopTrackingTouch(SeekBar s) {}
                });
                paramContainer.addView(sb);
                sbCrf[0] = sb;

                TextView tvSp = new TextView(act);
                tvSp.setText("编码速度: 6");
                tvSp.setPadding(0, 20, 0, 5);
                paramContainer.addView(tvSp);
                tvAv1SpeedLabel[0] = tvSp;

                SeekBar sbSp = new SeekBar(act);
                sbSp.setMax(9);
                sbSp.setProgress(6);
                sbSp.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar s, int p, boolean f) { tvSp.setText("编码速度: " + p); }
                    public void onStartTrackingTouch(SeekBar s) {}
                    public void onStopTrackingTouch(SeekBar s) {}
                });
                paramContainer.addView(sbSp);
                sbAv1Speed[0] = sbSp;
            }
        };
        bpRef[0] = buildParams; // v1.47.2b: 芯片点击直调转发（lambda 内不能自引）

        // v1.47.7: 级别记忆 — 每个算法记住上次用的级别（"fmt_lvl_<FORMAT>"），切换/重开自动恢复
        Runnable restoreLevel = () -> {
            try {
                if (sbLevel[0] == null || spFormat.getSelectedItemPosition() < 0) return;
                CompressFormat cur = formats[spFormat.getSelectedItemPosition()];
                int saved = act.settingsPrefs().getInt("fmt_lvl_" + cur.name(), -1);
                if (saved < 0) return;
                sbLevel[0].setProgress(Math.min(sbLevel[0].getMax(), saved));
            } catch (Throwable ignored) {}
        };
        restoreLevelRef[0] = restoreLevel;

        spFormat.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                // dev244: 不再按 fmtEnabled 弹回（灰显已拆）
                lastValidPos[0] = position;
                buildParams.run();
                if (restoreLevelRef[0] != null) restoreLevelRef[0].run(); // v1.47.7 级别记忆
                if (chipRefresh[0] != null) chipRefresh[0].run(); // 矩阵高亮跟随
            }
            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });

        buildParams.run();

        // 初始选中第一个可用格式（避免默认停在置灰的流式格式上）
        // v1.47.2b：GONE Spinner 回调死亡 → 直调三件套补位
        for (int i = 0; i < formats.length; i++) {
            if (fmtEnabled[i] && com.pigpress.core.engine.AlgoGate.on(act, formats[i].name())) {
                spFormat.setSelection(i); lastValidPos[0] = i; break;
            }
        }
        buildParams.run();
        if (chipRefresh[0] != null) chipRefresh[0].run();

        // 默认压缩级别设置接线：default_level 0-4 → 级别 1/3/5/7/9
        // （必须在初始 setSelection 之后：listener 重跑 buildParams 会重置滑条）
        // v1.47.7: 有该算法的"上次级别"记忆则优先用记忆，无记忆才落到全局默认
        if (sbLevel[0] != null) {
            CompressFormat curFmt = formats[spFormat.getSelectedItemPosition()];
            int saved = act.settingsPrefs().getInt("fmt_lvl_" + curFmt.name(), -1);
            int max = sbLevel[0].getMax();
            if (saved >= 0) {
                sbLevel[0].setProgress(Math.min(max, saved));
            } else {
            int[] lv = {1, 3, 5, 7, 9};
            int L = lv[act.settingsPrefs().getInt("default_level", 4)];
            int p;
            switch (curFmt) {
                case ZSTD: case LZ4: case GZIP: case BZIP2: p = Math.min(max, L - 1); break; // progress=级别-1
                case LZFSE: case Z: case CMIX: case SNAPPY: p = sbLevel[0].getProgress(); break;          // 无级别概念
                default: p = Math.min(max, L); break;                                        // progress=级别
            }
            sbLevel[0].setProgress(p);
            }
        }

        new AlertDialog.Builder(act)
            .setTitle("压缩配置 — " + selected.size() + " 个文件")
            .setView(layout)
            .setPositiveButton("开始压缩", (d, w) -> {
                int selPos = spFormat.getSelectedItemPosition();
                if (selPos < 0 || !fmtEnabled[selPos]) {
                    Toast.makeText(act, "此算法为单文件压缩", Toast.LENGTH_SHORT).show();
                    return;
                }
                // v1.47.4: 闸门终检（防对话框停留期间用户去设置改开关）
                if (!com.pigpress.core.engine.AlgoGate.on(act, formats[selPos].name())) {
                    Toast.makeText(act, "该算法已在设置中停用", Toast.LENGTH_SHORT).show();
                    return;
                }
                CompressFormat fmt = formats[selPos];
                // v1.47.7: 级别记忆落盘 — 该算法下次自动恢复
                if (sbLevel[0] != null) {
                    act.settingsPrefs().edit().putInt("fmt_lvl_" + fmt.name(), sbLevel[0].getProgress()).apply();
                }

                // cmix 二次警告 — 速度极慢，防止误操作
                if (fmt == CompressFormat.CMIX) {
                    new AlertDialog.Builder(act)
                        .setTitle("⚠ cmix 警告")
                        .setMessage("cmix 是目前压缩率最高的公开算法，但速度极慢 (KB/s 级)。\n\n"
                            + "• 1MB 文件可能需要数分钟\n"
                            + "• 10MB 文件可能需要数十分钟\n"
                            + "• 大文件可能需要数小时\n"
                            + "• 压缩过程中 App 可能看起来卡住，实际在后台运行\n\n"
                            + "确定要继续吗？")
                        .setPositiveButton("我了解，继续", (d2, w2) -> { act.settingsPrefs().edit().putString("lrzip_backend", lrzBackendHolder[0]).putInt("lrzip_window_mb", lrzWindowHolder[0]).apply(); act.startCompress(selected, spFormat, sbLevel, spDict, sbBitrate, sbWvHybrid, sbWvBitrate, sbQuality, sbSpeed, sbCrf, sbAv1Speed, spSampleRate, spChannels, coreSelected, formats, packs, spVolume, pwdHolder, solidHolder, cbEachFile.isChecked(), cbDeleteSource.isChecked()); })
                        .setNegativeButton("取消", null)
                        .show();
                    return;
                }

                act.settingsPrefs().edit().putString("lrzip_backend", lrzBackendHolder[0]).putInt("lrzip_window_mb", lrzWindowHolder[0]).apply();
                act.startCompress(selected, spFormat, sbLevel, spDict, sbBitrate, sbWvHybrid, sbWvBitrate, sbQuality, sbSpeed, sbCrf, sbAv1Speed, spSampleRate, spChannels, coreSelected, formats, packs, spVolume, pwdHolder, solidHolder, cbEachFile.isChecked(), cbDeleteSource.isChecked());
            })
            .setNegativeButton("取消", null)
            .show();
    }
}
