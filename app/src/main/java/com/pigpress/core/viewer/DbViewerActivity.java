package com.pigpress.core.viewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/** dev247: SQLite 数据库编辑器（巨石功能·B+C 双发之 C）。
 *  表列表 → 分页行数据(500/页) → 点行编辑字段 / 长按行删 / ＋插行 / SQL 终端。
 *  护栏 dev252：每个库首次写入前自动 .bak（固定名只备一次）；开库清 0B 残留 journal；加密库友好提示。 */
public class DbViewerActivity extends Activity {

    private SQLiteDatabase db;
    private String dbPath;
    private List<String> tables = new ArrayList<>();
    private String curTable;
    private int curPage = 0;
    private static final int PAGE = 500;
    private boolean wrote = false;      // 本会话是否已写入（bak 只做一次）
    private LinearLayout rowsBox;
    private LinearLayout tablesBox;   // dev249: 提为成员——建表后可整体刷新
    private TextView titleView, tableTitle, pageInfo;  // dev249: titleView 提成员供刷新
    private Button btnPrev, btnNext;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dbPath = getIntent().getStringExtra("path");
        File f = new File(dbPath);
        if (f == null || !f.exists()) { finish(); return; }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(10), dp(14), dp(10));

        TextView title = titleView = new TextView(this);
        title.setText("SQLite 数据库 · " + f.getName());
        title.setTextSize(16);
        title.setTypeface(null, Typeface.BOLD);
        title.setOnClickListener(v -> { if (db != null) showDbInfo(); });   // dev288: 点标题看库信息
        root.addView(title);

        TextView meta = new TextView(this);
        meta.setTextSize(12);
        meta.setText("点表浏览数据 · 点行编辑 · 长按行删除/SQL · 点表名看建表语句");
        root.addView(meta);

        // 表列表容器（打开成功后填充）
        tablesBox = new LinearLayout(this);
        tablesBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(tablesBox);

        tableTitle = new TextView(this);
        tableTitle.setTextSize(14);
        tableTitle.setTypeface(null, Typeface.BOLD);
        tableTitle.setPadding(0, dp(8), 0, dp(4));
        root.addView(tableTitle);

        pageInfo = new TextView(this);
        pageInfo.setTextSize(12);
        root.addView(pageInfo);

        rowsBox = new LinearLayout(this);
        rowsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(rowsBox);

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        setContentView(sc);

        try {
            // dev252: 开库先清 0B 残留 journal（上次进程被杀的尸体，0B 无信息可清）
            File jrn = new File(dbPath + "-journal");
            if (jrn.isFile() && jrn.length() == 0) jrn.delete();
            File wal = new File(dbPath + "-wal"), shm = new File(dbPath + "-shm");
            if (wal.isFile() && wal.length() == 0) wal.delete();
            if (shm.isFile() && shm.length() == 0) shm.delete();
            db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE);
            // 加密库探测：明文 SQLite 必能读到 sqlite_master；读不动=加密/损坏
            try (Cursor c = db.rawQuery("SELECT count(*) FROM sqlite_master", null)) {
                c.moveToFirst();
            } catch (Throwable t) {
                db.close(); db = null;
                encyptedDialog(t.getMessage());
                return;
            }
            loadTables(tablesBox, title, f);
        } catch (Throwable t) {
            if (db != null) { try { db.close(); } catch (Throwable ig) {} db = null; }
            encyptedDialog(t.getMessage());
        }
    }

    private void encyptedDialog(String err) {
        new AlertDialog.Builder(this)
                .setTitle("打不开这个库")
                .setMessage("不是明文 SQLite（可能是加密库如微信聊天库，或已损坏）。\n\n技术细节: " + err)
                .setPositiveButton("知道了", (d, w) -> finish())
                .show();
    }

    private void loadTables(LinearLayout box, TextView title, File f) {
        box.removeAllViews();
        tables.clear();
        try (Cursor c = db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name", null)) {
            while (c.moveToNext()) tables.add(c.getString(0));
        }
        long size = f.length();
        String wal = new File(dbPath + "-wal").exists() ? " · ⚠ 含未合并 WAL 日志" : "";
        title.setText("SQLite 数据库 · " + f.getName() + "\n" + tables.size() + " 张表 · " + fmtSize(size) + wal);
        for (String t : tables) {
            TextView tv = new TextView(this);
            long cnt = 0;
            try (Cursor c = db.rawQuery("SELECT count(*) FROM \"" + t + "\"", null)) { c.moveToFirst(); cnt = c.getLong(0); } catch (Throwable ig) {}
            boolean sys = t.equals("android_metadata");  // dev250: 系统自建表标注，防误入
            tv.setText("▦ " + t + (sys ? "（系统表，可无视）" : "") + "  (" + cnt + " 行)");
            if (sys) tv.setTextColor(0xFF888888);
            tv.setTextSize(15);
            tv.setPadding(dp(6), dp(10), dp(6), dp(10));
            tv.setOnClickListener(v -> openTable(t));
            tv.setOnLongClickListener(v -> { showTableMenu(t); return true; });  // dev251: 菜单化（看SQL/删表）
            box.addView(tv);
        }
        if (tables.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("(空库——点下面建一张表开始)");
            tv.setPadding(dp(6), dp(12), 0, 0);
            box.addView(tv);
        }
        // dev249: 图形化建表入口（零 SQL）——建完自动刷新表列表
        Button addTable = new Button(this);
        addTable.setText("＋ 建表");
        addTable.setTextSize(13);
        addTable.setOnClickListener(v -> showCreateTableDialog());
        box.addView(addTable);
    }

    // ===== dev249: 图形化建表（零 SQL） =====

    /** 表名 + 动态列行（默认 2 列，可加可删）→ CREATE TABLE */
    private void showCreateTableDialog() {
        android.widget.EditText etName = new android.widget.EditText(this);
        etName.setText("新表");
        etName.setHint("表名");

        LinearLayout colsBox = new LinearLayout(this);
        colsBox.setOrientation(LinearLayout.VERTICAL);
        final List<android.widget.EditText> colInputs = new ArrayList<>();
        Runnable[] addColRow = new Runnable[1];
        addColRow[0] = () -> {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            android.widget.EditText et = new android.widget.EditText(this);
            et.setHint("列名" + (colInputs.size() + 1));
            et.setTextSize(13);
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            et.setLayoutParams(lp);
            row.addView(et);
            Button del = new Button(this);
            del.setText("−");
            del.setTextSize(12);
            del.setPadding(dp(8), 0, dp(8), 0);
            del.setOnClickListener(v2 -> {
                if (colInputs.size() > 1) {  // 至少留一列
                    colsBox.removeView(row);
                    colInputs.remove(et);
                } else {
                    toast("至少留一列");
                }
            });
            row.addView(del);
            colsBox.addView(row);
            colInputs.add(et);
        };
        addColRow[0].run();  // 默认 2 列
        addColRow[0].run();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(6), dp(14), dp(6));
        TextView l1 = new TextView(this);
        l1.setText("表名：");
        l1.setTextSize(12); l1.setTypeface(null, Typeface.BOLD);
        box.addView(l1);
        box.addView(etName);
        TextView l2 = new TextView(this);
        l2.setText("列（竖着存的数据项，如：名称 / 数量 / 备注）：");
        l2.setTextSize(12); l2.setTypeface(null, Typeface.BOLD);
        l2.setPadding(0, dp(8), 0, dp(2));
        box.addView(l2);
        box.addView(colsBox);
        Button addCol = new Button(this);
        addCol.setText("＋ 加一列");
        addCol.setTextSize(12);
        addCol.setOnClickListener(v2 -> addColRow[0].run());
        box.addView(addCol);

        new AlertDialog.Builder(this)
                .setTitle("建表（零 SQL）")
                .setView(wrapScroll(box))
                .setPositiveButton("建", (d, w) -> {
                    String tname = etName.getText().toString().trim();
                    List<String> cols = new ArrayList<>();
                    for (android.widget.EditText e : colInputs) {
                        String cn = e.getText().toString().trim();
                        if (!cn.isEmpty() && !cols.contains(cn)) cols.add(cn);
                    }
                    createTable(tname, cols);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void createTable(String tname, List<String> cols) {
        if (tname.isEmpty()) { toast("表名不能为空"); return; }
        if (cols.isEmpty()) { toast("至少要一个列名"); return; }
        if (cols.size() > MAX_COLS) { toast("护栏：最多 " + MAX_COLS + " 列（当前 " + cols.size() + "）"); return; }
        if (tables.contains(tname)) { toast("已有同名表"); return; }
        backupOnce();
        try {
            StringBuilder sb = new StringBuilder("CREATE TABLE \"");
            sb.append(tname.replace("\"", "\"\"")).append("\" (");
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append("\"").append(cols.get(i).replace("\"", "\"\"")).append("\" TEXT");
            }
            sb.append(")");
            db.execSQL(sb.toString());
            wrote = true;
            toast("表已建好，点它开始填数据");
            loadTables(tablesBox, titleView, new File(dbPath));  // 刷新表列表
        } catch (Throwable t) { err("建表失败", t); }
    }

    private void showCreateSql(String t) {
        String sql = "";
        try (Cursor c = db.rawQuery("SELECT sql FROM sqlite_master WHERE name=?", new String[]{t})) {
            if (c.moveToFirst()) sql = c.getString(0);
        } catch (Throwable ig) {}
        new AlertDialog.Builder(this).setTitle("建表语句 · " + t).setMessage(sql).setPositiveButton("关", null).show();
    }

    // ===== dev251: 长按表名菜单（看建表语句/删表） =====

    private void showTableMenu(String t) {
        if (t.equals("android_metadata")) {
            toast("系统表不让删，无视它就好");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("▦ " + t)
                .setItems(new String[]{"📋 看建表语句", "⬇ 导出 CSV", "🗑 删除此表（连数据一起）"}, (d, w) -> {
                    if (w == 0) showCreateSql(t);
                    else if (w == 1) exportCsv(t);   // dev288: A 级·CSV 导出
                    else dropTable(t);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ===== dev288: A 级·CSV 导出（流式写防 OOM，Excel 中文 BOM 兼容） =====

    private void exportCsv(String t) {
        File src = new File(dbPath);
        File out = new File(src.getParentFile(), t + ".csv");
        try {
            long t0 = System.currentTimeMillis();
            long chars = 0;
            try (Cursor c = db.rawQuery("SELECT * FROM \"" + t.replace("\"", "\"\"") + "\"", null);
                 FileOutputStream fo = new FileOutputStream(out);
                 java.io.OutputStreamWriter ow = new java.io.OutputStreamWriter(fo, "UTF-8");
                 java.io.BufferedWriter bw = new java.io.BufferedWriter(ow, 65536)) {
                bw.write('\uFEFF');  // BOM：Excel 打开中文不乱码
                int n = c.getColumnCount();
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < n; i++) { if (i > 0) sb.append(','); sb.append(csvField(c.getColumnName(i))); }
                bw.write(sb.toString()); bw.write('\n');
                long rows = 0;
                while (c.moveToNext()) {
                    sb.setLength(0);
                    for (int i = 0; i < n; i++) {
                        if (i > 0) sb.append(',');
                        String v = c.getType(i) == Cursor.FIELD_TYPE_BLOB ? "[BLOB]" : c.getString(i);
                        sb.append(csvField(v));
                        chars += v == null ? 4 : v.length();
                    }
                    bw.write(sb.toString()); bw.write('\n');
                    rows++;
                }
                bw.flush();
                new AlertDialog.Builder(this)
                        .setTitle("导出完成 ✓")
                        .setMessage(out.getName() + "\n" + rows + " 行 × " + n + " 列 · " + fmtSize(out.length())
                                + " · 耗时 " + (System.currentTimeMillis() - t0) + "ms\n\n位置：和库文件同目录")
                        .setPositiveButton("关", null).show();
            }
        } catch (Throwable e) { err("CSV 导出失败", e); }
    }

    /** CSV 字段转义：含逗号/引号/换行 → 双引号包裹+引号翻倍 */
    private String csvField(String v) {
        if (v == null) return "";
        boolean need = v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r");
        return need ? '"' + v.replace("\"", "\"\"") + '"' : v;
    }

    // ===== dev288: A 级·元数据页（库信息 + quick_check） =====

    private void showDbInfo() {
        StringBuilder sb = new StringBuilder();
        String[][] pragmas = {
                {"sqlite 版本", "SELECT sqlite_version() AS v"},
                {"页大小", "PRAGMA page_size"},
                {"页数", "PRAGMA page_count"},
                {"journal 模式", "PRAGMA journal_mode"},
                {"文本编码", "PRAGMA encoding"},
                {"user_version", "PRAGMA user_version"},
        };
        for (String[] p : pragmas) {
            try (Cursor c = db.rawQuery(p[1], null)) { if (c.moveToFirst()) sb.append(p[0]).append(": ").append(c.getString(0)).append('\n'); }
            catch (Throwable ig) {}
        }
        int tbls = 0, idx = 0, views = 0, trig = 0;
        try (Cursor c = db.rawQuery("SELECT type, count(*) FROM sqlite_master GROUP BY type", null)) {
            while (c.moveToNext()) {
                String ty = c.getString(0); long ct = c.getLong(1);
                if ("table".equals(ty)) tbls = (int) ct; else if ("index".equals(ty)) idx = (int) ct;
                else if ("view".equals(ty)) views = (int) ct; else if ("trigger".equals(ty)) trig = (int) ct;
            }
        } catch (Throwable ig) {}
        File f = new File(dbPath);
        sb.append("表: ").append(tbls).append(" · 索引: ").append(idx)
                .append(" · 视图: ").append(views).append(" · 触发器: ").append(trig).append('\n');
        sb.append("库文件: ").append(f.getName()).append(" · ").append(fmtSize(f.length()));
        File wal = new File(dbPath + "-wal");
        if (wal.exists()) sb.append("\n⚠ WAL 未合并: ").append(fmtSize(wal.length()));
        new AlertDialog.Builder(this)
                .setTitle("📊 库信息 · " + f.getName())
                .setMessage(sb.toString())
                .setPositiveButton("关", null)
                .setNeutralButton("健康检查 (quick_check)", (d, w) -> runQuickCheck())
                .show();
    }

    private void runQuickCheck() {
        try {
            StringBuilder sb = new StringBuilder();
            try (Cursor c = db.rawQuery("PRAGMA quick_check", null)) {
                int shown = 0;
                while (c.moveToNext() && shown++ < 20) sb.append(c.getString(0)).append('\n');
            }
            boolean ok = sb.toString().startsWith("ok");
            new AlertDialog.Builder(this)
                    .setTitle(ok ? "✅ 完整性检查通过" : "⚠ 发现问题")
                    .setMessage(ok ? "quick_check: ok——库结构完好，没有损坏页。" : sb.toString())
                    .setPositiveButton("关", null).show();
        } catch (Throwable t) { err("检查失败", t); }
    }

    // ===== dev288: A 级·SQL 控制台升级（历史/多语句/耗时/复制） =====

    private final List<String> sqlHistory = new ArrayList<>();

    private void sqlTerminal() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(6), dp(14), dp(6));
        EditText et = new EditText(this);
        et.setHint("任意 SQL（多语句用分号分隔）…");
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setMinLines(3);
        box.addView(et);
        LinearLayout hl = new LinearLayout(this);
        hl.setOrientation(LinearLayout.HORIZONTAL);
        Button hist = navBtn("🕘 历史(" + sqlHistory.size() + ")", v -> {
            if (sqlHistory.isEmpty()) { toast("本会话还没执行过"); return; }
            String[] arr = sqlHistory.toArray(new String[0]);
            new AlertDialog.Builder(this)
                    .setTitle("本会话 SQL 历史（点击回填）")
                    .setItems(arr, (d2, w2) -> et.setText(arr[w2]))
                    .setNegativeButton("关", null).show();
        });
        Button copy = navBtn("📋 复制结果", v -> {
            Object tag = et.getTag();   // dev288: 单 tag——此 EditText 无其他用途 tag，复用安全
            if (tag instanceof String && !((String) tag).isEmpty()) {
                ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                        .setPrimaryClip(android.content.ClipData.newPlainText("sql", (String) tag));
                toast("结果已复制");
            } else toast("还没有可复制的结果");
        });
        hl.addView(hist); hl.addView(copy);
        box.addView(hl);
        new AlertDialog.Builder(this)
                .setTitle("SQL 控制台 · " + (curTable != null ? curTable : dbPath))
                .setView(wrapScroll(box))
                .setPositiveButton("执行", (d, w) -> execSqlMulti(et))
                .setNegativeButton("取消", null)
                .show();
    }

    /** dev288: 多语句分号拆分逐条执行——SELECT 出表格+耗时，写语句走护栏；结果挂在 tag 供复制 */
    private void execSqlMulti(EditText et) {
        String all = et.getText().toString().trim();
        if (all.isEmpty()) return;
        String[] stmts = all.split(";\\s*(?:\n|$)");
        StringBuilder out = new StringBuilder();
        long t0 = System.currentTimeMillis();
        for (String sql0 : stmts) {
            String sql = sql0.trim();
            if (sql.isEmpty()) continue;
            if (sqlHistory.size() == 0 || !sqlHistory.get(0).equals(sql)) {
                sqlHistory.add(0, sql);
                if (sqlHistory.size() > 20) sqlHistory.remove(sqlHistory.size() - 1);
            }
            out.append("▶ ").append(clip(sql, 60)).append('\n');
            if (sql.toLowerCase().startsWith("select") || sql.toLowerCase().startsWith("pragma")
                    || sql.toLowerCase().startsWith("explain")) {
                try (Cursor c = db.rawQuery(sql, null)) {
                    int n = c.getColumnCount(), shown = 0;
                    for (int i = 0; i < n; i++) out.append(c.getColumnName(i)).append(" | ");
                    out.append('\n');
                    while (c.moveToNext() && shown++ < 200) {
                        for (int i = 0; i < n; i++) out.append(clip(cellText(c, i), 24)).append(" | ");
                        out.append('\n');
                    }
                    out.append("（").append(c.getCount()).append(" 行").append(c.getCount() > 200 ? "，展示前 200" : "")
                            .append("）\n");
                } catch (Throwable t) { out.append("✗ ").append(t.getMessage()).append('\n'); }
            } else {
                backupOnce();
                try {
                    db.execSQL(sql);
                    wrote = true;
                    out.append("✓ 已执行\n");
                } catch (Throwable t) { out.append("✗ ").append(t.getMessage()).append('\n'); }
            }
            out.append("（").append(System.currentTimeMillis() - t0).append("ms 累计）\n\n");
        }
        String result = out.toString();
        et.setTag(result);  // 结果挂 tag 供复制按钮取
    }

    // ===== dev288: A 级·护栏（256 列 / 400 万字符，对齐 MT 2.26.12） =====

    private static final int MAX_COLS = 256;
    private static final int MAX_CELL_CHARS = 4_000_000;

    private void dropTable(String t) {
        new AlertDialog.Builder(this)
                .setTitle("删除表 " + t + "？")
                .setMessage("表里所有数据一并消失。\n\n护栏：动手前自动备份整个库文件（.bak），后悔药管够。")
                .setPositiveButton("删", (d, w) -> {
                    try {
                        backupOnce();  // 删除前先把完好的库存一份
                        db.execSQL("DROP TABLE \"" + t.replace("\"", "\"\"") + "\"");
                        wrote = true;
                        curTable = null;
                        tableTitle.setText("已删表 " + t);
                        pageInfo.setText("");
                        rowsBox.removeAllViews();
                        loadTables(tablesBox, titleView, new File(dbPath));
                        toast("表已删除");
                    } catch (Throwable e) { err("删表失败", e); }
                })
                .setNegativeButton("手滑了", null)
                .show();
    }

    private void openTable(String t) {
        curTable = t; curPage = 0;
        renderPage();
    }

    private void renderPage() {
        rowsBox.removeAllViews();
        tableTitle.setText("▦ " + curTable);
        List<String> cols = new ArrayList<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(\"" + curTable + "\")", null)) {
            while (c.moveToNext()) cols.add(c.getString(1));
        }
        List<List<String>> rows = new ArrayList<>();
        List<Long> rowids = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT rowid, * FROM \"" + curTable + "\" ORDER BY rowid LIMIT " + PAGE + " OFFSET " + (curPage * PAGE), null)) {
            int n = c.getColumnCount();
            while (c.moveToNext()) {
                rowids.add(c.getLong(0));
                List<String> r = new ArrayList<>();
                for (int i = 1; i < n; i++) r.add(cellText(c, i));
                rows.add(r);
            }
        }
        pageInfo.setText(cols + " → 第 " + (curPage + 1) + " 页 · 本页 " + rows.size() + " 行（共 " + totalRows() + "）");

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        btnPrev = navBtn("◀ 上一页", v -> { if (curPage > 0) { curPage--; renderPage(); } });
        btnNext = navBtn("下一页 ▶", v -> { if ((curPage + 1) * PAGE < totalRows()) { curPage++; renderPage(); } });
        Button add = navBtn("＋插行", v -> insertRow());
        Button sql = navBtn("SQL", v -> sqlTerminal());
        nav.addView(btnPrev); nav.addView(pageInfoMini()); nav.addView(btnNext); nav.addView(add); nav.addView(sql);
        rowsBox.addView(nav);

        // 表头
        TextView head = new TextView(this);
        head.setTypeface(null, Typeface.BOLD);
        head.setTextSize(12);
        StringBuilder hb = new StringBuilder("rowid | ");
        for (String col : cols) hb.append(col).append(" | ");
        head.setText(hb.toString());
        head.setPadding(dp(4), dp(6), dp(4), dp(6));
        rowsBox.addView(head);

        for (int i = 0; i < rows.size(); i++) {
            TextView tv = new TextView(this);
            tv.setTextSize(12);
            StringBuilder sb = new StringBuilder(rowids.get(i) + " | ");
            for (String v : rows.get(i)) sb.append(clip(v, 18)).append(" | ");
            tv.setText(sb.toString());
            tv.setPadding(dp(4), dp(8), dp(4), dp(8));
            tv.setBackgroundColor((i % 2 == 0) ? Color.TRANSPARENT : 0x14000000);
            final List<String> r = rows.get(i);
            final long rid = rowids.get(i);
            tv.setOnClickListener(v -> editRow(rid, cols, r));
            tv.setOnLongClickListener(v -> { deleteRow(rid); return true; });
            rowsBox.addView(tv);
        }

        // dev250: 空表引导——告诉用户下一步点哪
        if (rows.isEmpty()) {
            TextView hint = new TextView(this);
            hint.setText("（表还是空的——点上面「＋插行」添加第一行数据）");
            hint.setTextSize(13);
            hint.setTextColor(0xFF888888);
            hint.setPadding(dp(4), dp(14), dp(4), dp(4));
            rowsBox.addView(hint);
        }
    }

    private TextView pageInfoMini() { TextView t = new TextView(this); t.setTextSize(12); t.setPadding(dp(8), 0, dp(8), 0); return t; }

    private Button navBtn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setPadding(dp(10), dp(2), dp(10), dp(2));
        b.setOnClickListener(l);
        return b;
    }

    private String cellText(Cursor c, int i) {
        int type = c.getType(i);
        if (c.isNull(i)) return "[空]";
        switch (type) {
            case Cursor.FIELD_TYPE_BLOB: return "[BLOB " + c.getBlob(i).length + "字节]";
            default: return c.getString(i);
        }
    }

    private void editRow(long rid, List<String> cols, List<String> vals) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(6), dp(14), dp(6));
        final EditText[] inputs = new EditText[cols.size()];
        for (int i = 0; i < cols.size(); i++) {
            TextView lbl = new TextView(this);
            lbl.setText(cols.get(i) + " =");
            lbl.setTypeface(null, Typeface.BOLD);
            lbl.setTextSize(12);
            box.addView(lbl);
            EditText et = new EditText(this);
            String v = vals.get(i);
            boolean blob = v != null && v.startsWith("[BLOB");
            et.setText(blob ? "" : v);
            if (blob) et.setHint("[BLOB 只读展示，改值请用 SQL 终端]");
            if (v != null && v.startsWith("[空]")) et.setText("");
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            inputs[i] = et;
            box.addView(et);
        }
        new AlertDialog.Builder(this)
                .setTitle("编辑行 rowid=" + rid)
                .setView(wrapScroll(box))
                .setPositiveButton("保存", (d, w) -> {
                    // dev288 护栏：单格 400 万字符上限（防粘贴炸弹，MT 同款）
                    for (int i = 0; i < inputs.length; i++) {
                        if (inputs[i].getText().length() > MAX_CELL_CHARS) {
                            toast("护栏：单元格最多 " + MAX_CELL_CHARS + " 字符（第 " + (i + 1) + " 列超限）");
                            return;
                        }
                    }
                    backupOnce();
                    try {
                        StringBuilder sb = new StringBuilder("UPDATE \"" + curTable + "\" SET ");
                        List<Object> args = new ArrayList<>();
                        for (int i = 0; i < cols.size(); i++) {
                            if (i > 0) sb.append(", ");
                            sb.append("\"").append(cols.get(i)).append("\"=?");
                            args.add(inputs[i].getText().toString());
                        }
                        sb.append(" WHERE rowid=?");
                        args.add(rid);
                        db.execSQL(sb.toString(), args.toArray());
                        wrote = true;
                        toast("已保存");
                        renderPage();
                    } catch (Throwable t) { err("保存失败", t); }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteRow(long rid) {
        new AlertDialog.Builder(this)
                .setTitle("删除行")
                .setMessage("确认删除 " + curTable + " rowid=" + rid + " ？\n（首次修改前会自动备份原库文件）")
                .setPositiveButton("删", (d, w) -> {
                    backupOnce();
                    try {
                        db.execSQL("DELETE FROM \"" + curTable + "\" WHERE rowid=?", new Object[]{rid});
                        wrote = true;
                        toast("已删除");
                        renderPage();
                    } catch (Throwable t) { err("删除失败", t); }
                })
                .setNegativeButton("算了", null)
                .show();
    }

    private void insertRow() {
        List<String> cols = new ArrayList<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(\"" + curTable + "\")", null)) {
            while (c.moveToNext()) cols.add(c.getString(1));
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(6), dp(14), dp(6));
        final EditText[] inputs = new EditText[cols.size()];
        for (int i = 0; i < cols.size(); i++) {
            TextView lbl = new TextView(this);
            lbl.setText(cols.get(i) + " (留空=NULL):");
            lbl.setTextSize(12); lbl.setTypeface(null, Typeface.BOLD);
            box.addView(lbl);
            EditText et = new EditText(this); inputs[i] = et;
            box.addView(et);
        }
        new AlertDialog.Builder(this)
                .setTitle("插入行 · " + curTable)
                .setView(wrapScroll(box))
                .setPositiveButton("插入", (d, w) -> {
                    backupOnce();
                    try {
                        StringBuilder sb = new StringBuilder("INSERT INTO \"" + curTable + "\" (");
                        StringBuilder ph = new StringBuilder();
                        List<Object> args = new ArrayList<>();
                        boolean any = false;
                        for (int i = 0; i < cols.size(); i++) {
                            String v = inputs[i].getText().toString();
                            if (v.isEmpty()) continue;
                            if (any) { sb.append(", "); ph.append(","); }
                            sb.append("\"").append(cols.get(i)).append("\"");
                            ph.append("?");
                            args.add(v);
                            any = true;
                        }
                        sb.append(any ? ") VALUES (" : ") DEFAULT VALUES");
                        if (any) sb.append(ph).append(")");
                        db.execSQL(sb.toString(), any ? args.toArray() : null);
                        wrote = true;
                        toast("已插入");
                        renderPage();
                    } catch (Throwable t) { err("插入失败", t); }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 护栏 dev252：每个库只备份一次——固定名 .bak，存在即跳过（永远是改动前的原始状态，不再堆积） */
    private void backupOnce() {
        if (wrote) return;
        try {
            File src = new File(dbPath);
            File bak = new File(src.getParentFile(), src.getName() + ".bak");
            if (!bak.exists()) {
                try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(bak)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                toast("已自动备份 → " + bak.getName());
            }
        } catch (Throwable t) { err("自动备份失败（继续写入）", t); }
        wrote = true;
    }

    @Override
    protected void onDestroy() {
        if (db != null) {
            try { db.execSQL("PRAGMA wal_checkpoint(FULL)"); } catch (Throwable ig) {}
            db.close();
        }
        super.onDestroy();
    }

    private long totalRows() {
        try (Cursor c = db.rawQuery("SELECT count(*) FROM \"" + curTable + "\"", null)) { c.moveToFirst(); return c.getLong(0); }
        catch (Throwable t) { return 0; }
    }

    private ScrollView wrapScroll(LinearLayout box) { ScrollView s = new ScrollView(this); s.addView(box); return s; }
    private String clip(String s, int len) { if (s == null) return ""; return s.length() > len ? s.substring(0, len) + "…" : s; }
    private String fmtSize(long n) { return n < 1024 ? n + "B" : n < 1048576 ? String.format("%.1fKB", n / 1024.0) : String.format("%.1fMB", n / 1048576.0); }
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    private void err(String head, Throwable t) { new AlertDialog.Builder(this).setTitle(head).setMessage(t.toString()).setPositiveButton("知道了", null).show(); }
}
