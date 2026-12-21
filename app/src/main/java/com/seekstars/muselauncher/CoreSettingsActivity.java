package com.seekstars.muselauncher;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全局设置 → 内置 mihomo：多个订阅（同时使用）、更新 / 测速、节点一览、日志、重启。
 * 账号配置页只负责从这里缓存的节点里选一个。
 */
public class CoreSettingsActivity extends AppCompatActivity {

    private AccountsStore store;
    private LinearLayout subList;
    private TextView statusView;
    private TextView nodesView;
    private TextView updateBtn;
    private TextView restartBtn;
    private TextView addBtn;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new AccountsStore(this);
        setContentView(R.layout.activity_core_settings);

        subList = findViewById(R.id.coreSubList);
        statusView = findViewById(R.id.coreStatus);
        nodesView = findViewById(R.id.coreNodes);
        updateBtn = findViewById(R.id.coreBtnUpdate);
        restartBtn = findViewById(R.id.coreBtnRestart);
        addBtn = findViewById(R.id.coreBtnAdd);
        TextView logBtn = findViewById(R.id.coreBtnLog);

        findViewById(R.id.coreBack).setOnClickListener(v -> finish());

        List<MihomoSub> subs = store.getSubscriptions();
        for (MihomoSub s : subs) subList.addView(buildSubRow(s.id, s.name, s.url));
        if (subs.isEmpty()) subList.addView(buildSubRow(null, "", ""));

        final boolean bundled = MihomoCore.isBundled(this);
        if (!bundled) {
            addBtn.setEnabled(false);
            updateBtn.setEnabled(false);
            restartBtn.setEnabled(false);
        }
        addBtn.setOnClickListener(v -> subList.addView(buildSubRow(null, "", "")));
        updateBtn.setOnClickListener(v -> updateSubscriptions());
        restartBtn.setOnClickListener(v -> restartCore());
        logBtn.setOnClickListener(v -> showLog());

        renderNodes();
        refreshStatus(null);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 随手保存，避免填了没点更新就退出后丢失
        saveSubscriptions();
    }

    // ---------- 订阅行 ----------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private EditText styledInput(String hint, String text, int inputType, float sp) {
        EditText e = new EditText(this);
        e.setBackgroundResource(R.drawable.bg_input);
        e.setHint(hint);
        e.setText(text);
        e.setInputType(inputType);
        e.setMaxLines(1);
        e.setPadding(dp(11), dp(11), dp(11), dp(11));
        e.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        e.setHintTextColor(ContextCompat.getColor(this, R.color.text_dim));
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return e;
    }

    /** id 为空表示新增行，保存时才分配 id。 */
    private View buildSubRow(String id, String name, String url) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        row.setLayoutParams(lp);
        row.setTag(id);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        EditText nameInput = styledInput(getString(R.string.core_sub_name_ph), name,
                InputType.TYPE_CLASS_TEXT, 13f);
        head.addView(nameInput, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView del = new TextView(this);
        del.setText("✕");
        del.setContentDescription(getString(R.string.core_sub_remove));
        del.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        del.setTextColor(ContextCompat.getColor(this, R.color.text_muted));
        del.setPadding(dp(14), dp(8), dp(6), dp(8));
        del.setOnClickListener(v -> subList.removeView(row));
        head.addView(del);
        row.addView(head);

        EditText urlInput = styledInput(getString(R.string.config_core_sub_ph), url,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 14f);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(6);
        row.addView(urlInput, ulp);
        row.setTag(R.id.coreSubList, new EditText[]{nameInput, urlInput});
        return row;
    }

    /** 读出界面上的订阅并落盘；空地址的行忽略，新行分配新 id。返回保存后的列表。 */
    private List<MihomoSub> saveSubscriptions() {
        List<MihomoSub> out = new ArrayList<>();
        int shown = 0;
        for (int i = 0; i < subList.getChildCount(); i++) {
            View row = subList.getChildAt(i);
            EditText[] fields = (EditText[]) row.getTag(R.id.coreSubList);
            if (fields == null) continue;
            String url = fields[1].getText().toString().trim();
            if (url.isEmpty()) continue;
            String name = fields[0].getText().toString().trim();
            String id = (String) row.getTag();
            if (id == null) {
                id = store.nextSubId();
                row.setTag(id); // 之后再保存沿用同一个 id
            }
            out.add(new MihomoSub(id, name, url));
        }
        store.setSubscriptions(out);
        return out;
    }

    // ---------- 状态 ----------

    private int usingAccounts() {
        int n = 0;
        for (Account a : store.all()) if (a.coreNode != null) n++;
        return n;
    }

    /** @param override 非空时直接显示这条（操作进度 / 错误），否则异步探测内核状态。 */
    private void refreshStatus(String override) {
        if (override != null) {
            statusView.setText(override);
            return;
        }
        if (!MihomoCore.isBundled(this)) {
            statusView.setText(R.string.config_core_missing);
            return;
        }
        final Context app = getApplicationContext();
        new Thread(() -> {
            final boolean alive = MihomoCore.isAlive(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || busy) return;
                MihomoNodeCache c = store.getCoreNodeCache();
                String text = getString(alive ? R.string.core_status_running : R.string.core_status_stopped,
                        c.nodes.size(), usingAccounts());
                if (MihomoCore.isVpnActive(this)) text += "\n" + getString(R.string.core_vpn_warning);
                statusView.setText(text);
            });
        }).start();
    }

    private void renderNodes() {
        MihomoNodeCache c = store.getCoreNodeCache();
        List<MihomoSub> subs = store.getSubscriptions();
        Map<String, List<MihomoController.Node>> bySub = new LinkedHashMap<>();
        for (MihomoSub s : subs) bySub.put(s.id, new ArrayList<MihomoController.Node>());
        int total = 0;
        for (MihomoController.Node n : c.nodes) {
            List<MihomoController.Node> l = bySub.get(n.sub);
            if (l != null) {
                l.add(n);
                total++;
            }
        }
        if (total == 0) {
            nodesView.setText(R.string.core_nodes_empty);
            return;
        }
        StringBuilder sb = new StringBuilder();
        String when = DateFormat.format("MM-dd HH:mm", new Date(c.updatedAt)).toString();
        sb.append(getString(R.string.core_nodes_header, total, when));
        for (MihomoSub s : subs) {
            List<MihomoController.Node> l = bySub.get(s.id);
            if (l == null || l.isEmpty()) continue;
            sb.append("\n\n").append(s.displayName()).append(" (").append(l.size()).append(")");
            int shown = 0;
            for (MihomoController.Node n : l) {
                if (shown++ >= 30) {
                    sb.append("\n…  ").append(getString(R.string.core_nodes_more, l.size() - 30));
                    break;
                }
                sb.append('\n').append(n.name);
                sb.append(n.delayMs > 0 ? "  ·  " + n.delayMs + " ms" : "  ·  ✕");
            }
        }
        nodesView.setText(sb.toString());
    }

    // ---------- 操作 ----------

    private List<Account> accountsSnapshot() {
        synchronized (store) {
            MihomoCore.prepare(store);
            return new ArrayList<>(store.all());
        }
    }

    private void setBusy(boolean b, String message) {
        busy = b;
        boolean bundled = MihomoCore.isBundled(this);
        updateBtn.setEnabled(!b && bundled);
        restartBtn.setEnabled(!b && bundled);
        addBtn.setEnabled(!b && bundled);
        if (message != null) statusView.setText(message);
    }

    private void updateSubscriptions() {
        if (busy) return;
        final List<MihomoSub> subs = saveSubscriptions();
        if (subs.isEmpty()) {
            statusView.setText(R.string.config_core_need_sub);
            return;
        }
        setBusy(true, getString(R.string.config_core_loading));
        final List<Account> list = accountsSnapshot();
        final Context app = getApplicationContext();
        MihomoCore.runOnCoreThread(() -> {
            MihomoCore.Result r = MihomoCore.ensureRunning(app, subs, list);
            List<MihomoController.Node> nodes = null;
            if (r.ok) {
                MihomoCore.refreshSubscriptions(app, subs);
                nodes = MihomoCore.fetchNodesWithDelay(app, subs);
                if (nodes != null && !nodes.isEmpty()) store.setCoreNodes(nodes);
            }
            final List<MihomoController.Node> got = nodes;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                setBusy(false, null);
                if (!r.ok) {
                    refreshStatus(coreErrorText(r.message));
                } else if (got == null || got.isEmpty()) {
                    refreshStatus(getString(R.string.config_core_nodes_none));
                } else {
                    refreshStatus(null);
                }
                renderNodes();
            });
        });
    }

    private void restartCore() {
        if (busy) return;
        setBusy(true, getString(R.string.core_restarting));
        final List<MihomoSub> subs = saveSubscriptions();
        final List<Account> list = accountsSnapshot();
        final Context app = getApplicationContext();
        MihomoCore.runOnCoreThread(() -> {
            MihomoCore.Result r = MihomoCore.restart(app, subs, list);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                setBusy(false, null);
                refreshStatus(r.ok ? null : coreErrorText(r.message));
            });
        });
    }

    private String coreErrorText(String message) {
        if (message.startsWith("core_missing")) return getString(R.string.config_core_missing);
        if (message.startsWith("no_subscription")) return getString(R.string.config_core_need_sub);
        return getString(R.string.config_core_fail, message);
    }

    // ---------- 日志 ----------

    private void showLog() {
        final TextView tv = new TextView(this);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(14), dp(14), dp(14));
        final ScrollView sv = new ScrollView(this);
        sv.addView(tv);

        final Context app = getApplicationContext();
        final Runnable load = () -> new Thread(() -> {
            final String text = MihomoCore.readLogs(app, 24_000);
            runOnUiThread(() -> {
                tv.setText(text);
                sv.post(() -> sv.fullScroll(View.FOCUS_DOWN));
            });
        }).start();
        tv.setText(R.string.core_log_loading);
        load.run();

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.core_btn_log)
                .setView(sv)
                .setPositiveButton(R.string.core_log_copy, null)
                .setNeutralButton(R.string.core_log_clear, null)
                .setNegativeButton(R.string.core_log_close, null)
                .create();
        dialog.show();
        // 复制 / 清空后不关闭对话框
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("mihomo-log", tv.getText()));
                Toast.makeText(this, R.string.core_log_copied, Toast.LENGTH_SHORT).show();
            }
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            MihomoCore.clearLogs(app);
            load.run();
        });
    }
}
