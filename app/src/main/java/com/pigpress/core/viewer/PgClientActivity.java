package com.pigpress.core.viewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** dev247: PostgreSQL 客户端（B+C 双发之 B）—— 连接 Termux/远端 PG 服务器，执行 SQL，导出 CSV。
 *  pgjdbc 纯 Java 驱动；连接参数记忆（密码可选）；默认指向本机 Termux PG (127.0.0.1:5432)。 */
public class PgClientActivity extends Activity {

    private Connection conn;
    private SharedPreferences sp;
    private TextView status;
    private EditText etSql;
    private LinearLayout resultBox;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("pg_client", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(10), dp(14), dp(10));

        TextView title = new TextView(this);
        title.setText("PostgreSQL 客户端");
        title.setTextSize(16);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        TextView tip = new TextView(this);
        tip.setTextSize(12);
        tip.setText("Termux 里先启动服务器： pg_ctl start -D $PREFIX/var/lib/postgresql/data\n默认就是连本机的库（127.0.0.1:5432）");
        root.addView(tip);

        List<EditText> f = connForm(root);
        Button btnConn = new Button(this);
        btnConn.setText("连接");
        btnConn.setOnClickListener(v -> connect(f.get(0), f.get(1), f.get(2), f.get(3), f.get(4)));
        root.addView(btnConn);

        status = new TextView(this);
        status.setTextSize(12);
        status.setPadding(0, dp(6), 0, 0);
        root.addView(status);

        TextView sqlTitle = new TextView(this);
        sqlTitle.setText("SQL 终端（SELECT 自动出表格+CSV 导出；其他语句直接执行）");
        sqlTitle.setTextSize(12);
        sqlTitle.setPadding(0, dp(8), 0, dp(2));
        root.addView(sqlTitle);

        etSql = new EditText(this);
        etSql.setHint("SELECT * FROM mytable LIMIT 50;");
        etSql.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etSql.setMinLines(4);
        root.addView(etSql);

        Button btnRun = new Button(this);
        btnRun.setText("执行");
        btnRun.setEnabled(false);
        btnRun.setOnClickListener(v -> runSql());
        root.addView(btnRun);

        resultBox = new LinearLayout(this);
        resultBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(resultBox);

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        setContentView(sc);
    }

    private List<EditText> connForm(LinearLayout root) {
        String[] labels = {"主机", "端口", "库名", "用户", "密码（不存盘）"};
        String[] defaults = {sp.getString("host", "127.0.0.1"), sp.getString("port", "5432"),
                sp.getString("dbname", "postgres"), sp.getString("user", "postgres"), ""};
        List<EditText> list = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            TextView lbl = new TextView(this);
            lbl.setText(labels[i]);
            lbl.setTextSize(12);
            lbl.setTypeface(null, Typeface.BOLD);
            root.addView(lbl);
            EditText et = new EditText(this);
            et.setText(defaults[i]);
            et.setTextSize(13);
            if (i == 4) et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            if (i == 1) et.setInputType(InputType.TYPE_CLASS_NUMBER);
            root.addView(et);
            list.add(et);
        }
        return list;
    }

    private void connect(EditText h, EditText p, EditText d, EditText u, EditText pw) {
        String host = h.getText().toString().trim();
        String port = p.getText().toString().trim();
        String dbname = d.getText().toString().trim();
        String user = u.getText().toString().trim();
        String pass = pw.getText().toString();
        if (host.isEmpty() || port.isEmpty() || dbname.isEmpty() || user.isEmpty()) {
            toast("主机/端口/库名/用户 不能空"); return;
        }
        status.setText("连接中…");
        new Thread(() -> {
            try {
                if (conn != null) try { conn.close(); } catch (Throwable ig) {}
                String url = "jdbc:postgresql://" + host + ":" + port + "/" + dbname
                        + "?connectTimeout=6&socketTimeout=60";
                conn = DriverManager.getConnection(url, user, pass);
                runOnUiThread(() -> {
                    status.setText("✅ 已连接 " + host + ":" + port + "/" + dbname);
                    toast("连接成功");
                    // 记住连接参数（密码不存）
                    sp.edit().putString("host", host).putString("port", port)
                            .putString("dbname", dbname).putString("user", user).apply();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    status.setText("❌ 连接失败");
                    err("连接失败（检查 Termux 里 PG 是否已启动 / pg_hba.conf 是否放行）", t);
                });
            }
        }, "pg-connect").start();
    }

    private void runSql() {
        if (conn == null) { toast("先连接"); return; }
        String sql = etSql.getText().toString().trim();
        if (sql.isEmpty()) return;
        if (sql.endsWith(";")) sql = sql.substring(0, sql.length() - 1);
        resultBox.removeAllViews();
        status.setText("执行中…");
        final String fSql = sql;
        new Thread(() -> {
            try (Statement st = conn.createStatement()) {
                boolean isQ = st.execute(fSql);
                if (!isQ) {
                    int n = st.getUpdateCount();
                    runOnUiThread(() -> {
                        status.setText("✅ 执行完成，影响 " + n + " 行");
                        toast("完成（" + n + " 行）");
                    });
                    return;
                }
                try (ResultSet rs = st.getResultSet()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int n = md.getColumnCount();
                    List<String> cols = new ArrayList<>();
                    for (int i = 1; i <= n; i++) cols.add(md.getColumnName(i));
                    List<String[]> rows = new ArrayList<>();
                    int guard = 5000; // 内存护栏：最多装载 5000 行
                    long total = 0;
                    while (rs.next()) {
                        total++;
                        if (rows.size() < guard) {
                            String[] r = new String[n];
                            for (int i = 0; i < n; i++) {
                                Object o = rs.getObject(i + 1);
                                r[i] = o == null ? "[空]" : (o instanceof byte[] ? "[BLOB " + ((byte[]) o).length + "B]" : o.toString());
                            }
                            rows.add(r);
                        }
                    }
                    final long fTotal = total;
                    final List<String> fCols = cols;
                    final List<String[]> fRows = rows;
                    runOnUiThread(() -> showResult(fCols, fRows, fTotal));
                }
            } catch (Throwable t) {
                runOnUiThread(() -> { status.setText("❌ 执行失败"); err("执行失败", t); });
            }
        }, "pg-sql").start();
    }

    private void showResult(List<String> cols, List<String[]> rows, long total) {
        status.setText("✅ 查询完成，共 " + total + " 行" + (total > rows.size() ? "（内存护栏装载前 " + rows.size() + "）" : ""));
        TextView head = new TextView(this);
        head.setTypeface(null, Typeface.BOLD);
        head.setTextSize(12);
        StringBuilder hb = new StringBuilder();
        for (String c : cols) hb.append(c).append(" | ");
        head.setText(hb.toString());
        resultBox.addView(head);
        for (int i = 0; i < Math.min(rows.size(), 100); i++) {
            TextView tv = new TextView(this);
            tv.setTextSize(12);
            StringBuilder sb = new StringBuilder();
            for (String v : rows.get(i)) sb.append(clip(v, 16)).append(" | ");
            tv.setText(sb.toString());
            resultBox.addView(tv);
        }
        if (rows.size() > 100) {
            TextView more = new TextView(this);
            more.setTextSize(12);
            more.setText("…（仅展示前 100 行，全量请导出 CSV）");
            resultBox.addView(more);
        }
        Button csv = new Button(this);
        csv.setText("导出 CSV（全量 " + total + " 行）");
        csv.setOnClickListener(v -> exportCsv(cols, rows, total));
        resultBox.addView(csv);
    }

    private void exportCsv(List<String> cols, List<String[]> rows, long total) {
        new Thread(() -> {
            try {
                File out = new File(getExternalFilesDir(null), "pg_export_" + System.currentTimeMillis() + ".csv");
                try (FileOutputStream fo = new FileOutputStream(out)) {
                    fo.write("\uFEFF".getBytes(StandardCharsets.UTF_8)); // BOM：Excel 中文不乱码
                    fo.write(csvLine(cols).getBytes(StandardCharsets.UTF_8));
                    for (String[] r : rows) fo.write(csvLine(java.util.Arrays.asList(r)).getBytes(StandardCharsets.UTF_8));
                }
                runOnUiThread(() -> toast("已导出 → " + out.getAbsolutePath()));
            } catch (Throwable t) {
                runOnUiThread(() -> err("导出失败", t));
            }
        }, "pg-csv").start();
    }

    private String csvLine(List<String> vals) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) sb.append(',');
            String v = vals.get(i);
            if (v.contains(",") || v.contains("\"") || v.contains("\n"))
                v = "\"" + v.replace("\"", "\"\"") + "\"";
            sb.append(v);
        }
        sb.append('\n');
        return sb.toString();
    }

    @Override
    protected void onDestroy() {
        if (conn != null) try { conn.close(); } catch (Throwable ig) {}
        super.onDestroy();
    }

    private String clip(String s, int len) { return s == null ? "" : (s.length() > len ? s.substring(0, len) + "…" : s); }
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    private void err(String head, Throwable t) {
        String msg = t.toString();
        if (t.getCause() != null) msg += "\n\n" + t.getCause().toString();
        new AlertDialog.Builder(this).setTitle(head).setMessage(msg).setPositiveButton("知道了", null).show();
    }
}
