package com.seekstars.muselauncher;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.View;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 全局设置 → 内置 mihomo：订阅地址、更新 / 测速、节点一览、日志、重启。
 * 账号配置页只负责从这里缓存的节点里选一个。
 */
public class CoreSettingsActivity extends AppCompatActivity {

    private AccountsStore store;
    private EditText subInput;
    private TextView statusView;
    private TextView nodesView;
    private TextView updateBtn;
    private TextView restartBtn;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new AccountsStore(this);
        setContentView(R.layout.activity_core_settings);

        subInput = findViewById(R.id.coreSub);
        statusView = findViewById(R.id.coreStatus);
        nodesView = findViewById(R.id.coreNodes);
        updateBtn = findViewById(R.id.coreBtnUpdate);
        restartBtn = findViewById(R.id.coreBtnRestart);
        TextView logBtn = findViewById(R.id.coreBtnLog);

        findViewById(R.id.coreBack).setOnClickListener(v -> finish());
        subInput.setText(store.getSubscriptionUrl());

        final boolean bundled = MihomoCore.isBundled(this);
        if (!bundled) {
            subInput.setEnabled(false);
            updateBtn.setEnabled(false);
            restartBtn.setEnabled(false);
        }
        updateBtn.setOnClickListener(v -> updateSubscription());
        restartBtn.setOnClickListener(v -> restartCore());
        logBtn.setOnClickListener(v -> showLog());

        renderNodes();
        refreshStatus(null);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 订阅地址随手保存，避免填了没点更新就退出后丢失
        String url = subInput.getText().toString().trim();
        if (!url.equals(store.getSubscriptionUrl())) store.setSubscriptionUrl(url);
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
                statusView.setText(getString(alive ? R.string.core_status_running : R.string.core_status_stopped,
                        c.nodes.size(), usingAccounts()));
            });
        }).start();
    }

    private void renderNodes() {
        MihomoNodeCache c = store.getCoreNodeCache();
        if (c.nodes.isEmpty()) {
            nodesView.setText(R.string.core_nodes_empty);
            return;
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (MihomoController.Node n : c.nodes) {
            if (shown++ >= 40) {
                sb.append("…  ").append(getString(R.string.core_nodes_more, c.nodes.size() - 40));
                break;
            }
            sb.append(n.name);
            sb.append(n.delayMs > 0 ? "  ·  " + n.delayMs + " ms" : "  ·  ✕").append('\n');
        }
        String when = DateFormat.format("MM-dd HH:mm", new Date(c.updatedAt)).toString();
        nodesView.setText(getString(R.string.core_nodes_header, c.nodes.size(), when) + "\n\n" + sb.toString().trim());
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
        updateBtn.setEnabled(!b && MihomoCore.isBundled(this));
        restartBtn.setEnabled(!b && MihomoCore.isBundled(this));
        if (message != null) statusView.setText(message);
    }

    private void updateSubscription() {
        if (busy) return;
        final String url = subInput.getText().toString().trim();
        if (url.isEmpty()) {
            statusView.setText(R.string.config_core_need_sub);
            return;
        }
        store.setSubscriptionUrl(url);
        setBusy(true, getString(R.string.config_core_loading));
        final List<Account> list = accountsSnapshot();
        final Context app = getApplicationContext();
        MihomoCore.runOnCoreThread(() -> {
            MihomoCore.Result r = MihomoCore.ensureRunning(app, url, list);
            List<MihomoController.Node> nodes = null;
            if (r.ok) {
                MihomoCore.refreshSubscription(app);
                nodes = MihomoCore.fetchNodesWithDelay(app);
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
        final String url = subInput.getText().toString().trim();
        final List<Account> list = accountsSnapshot();
        final Context app = getApplicationContext();
        MihomoCore.runOnCoreThread(() -> {
            MihomoCore.Result r = MihomoCore.restart(app, url, list);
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
        int pad = (int) (14 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(this);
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
