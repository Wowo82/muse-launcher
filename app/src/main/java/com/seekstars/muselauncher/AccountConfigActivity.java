package com.seekstars.muselauncher;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.View;
import android.webkit.HttpAuthHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 账号配置页：头像（文字/图片） / 名称 / 代理 / 标签，代理测活，桌面快捷方式 */
public class AccountConfigActivity extends AppCompatActivity {

    private static final String TEST_URL = "https://www.gstatic.com/generate_204";
    /** 出口 IP 查询（ipwho.is HTTPS，无需 key）：测活成功后在同一 WebView 加载，走同一代理（含 407 账密应答） */
    private static final String IP_LOOKUP_URL = "https://ipwho.is/?fields=success,ip,country";
    private static final long TEST_TIMEOUT_MS = 10000;
    /** Clash 本地监听端口扫描范围：7890..7899，由 ProxyProbe 逐口判定 HTTP / SOCKS5 协议 */
    static final int CLASH_PORT_START = 7890;
    static final int CLASH_PORT_END = 7899;

    private AccountsStore store;
    private Account account;
    private MergedPoolStore poolStore;
    private MergedPoolStore.MergedAccountPool pool;
    private boolean isPoolMode;
    private String initialPoolProxy = "";
    private String initialPoolAvatar = "";

    private android.widget.FrameLayout tileFrame;
    private TextView avatarStatus;
    private TextView avatarClearBtn;
    private EditText avatarInput;
    private EditText nameInput;
    private EditText proxyInput;
    private EditText tagsInput;
    private TextView detectBtn;
    private TextView testBtn;

    // 内置 mihomo 内核（仅账号模式）：订阅在全局设置里管理，这里只选节点
    private View coreCard;
    private Spinner coreNodeSpinner;
    private TextView coreStatus;
    /** 下拉项 index>=1 对应的节点引用（MihomoNodeRef 格式）；index 0 = 不使用内核 */
    private final List<String> coreNames = new ArrayList<>();
    private int coreApplied;
    private boolean coreBusy;
    private TextView testStatus;

    /** 头像图片草稿：选择后仅驻内存预览，点保存才写盘（失败/取消不污染正在使用的配置） */
    private byte[] pendingPng;
    private Bitmap pendingPreview;
    private boolean pendingClear;
    private Uri importingUri;
    private Thread imageThread;
    private int imageGeneration;
    private boolean importing;

    private ActivityResultLauncher<String[]> pickImage;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable timeoutRunnable;
    private WebView testWebView;
    private boolean testing = false;
    private boolean detecting = false;
    /** 测活两阶段：generate_204 通过后，第二阶段在同一 WebView 加载出口 IP 查询页 */
    private boolean ipLookupStage = false;
    /** proxy_save 调试模式：测活通过后自动入库（免触摸配置代理） */
    private boolean pendingSave = false;
    /** 测活时代理 URL 内嵌的账密（供 407 挑战应答） */
    private String[] testCreds;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        store = new AccountsStore(this);
        LocaleHelper.applyLanguage(store.getLanguage());
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_config);

        String poolId = getIntent().getStringExtra("pool_id");
        if (poolId != null && !poolId.isEmpty()) {
            isPoolMode = true;
            try {
                poolStore = new MergedPoolStore(new java.io.File(getFilesDir(), "merged_pools"));
                pool = poolStore.getPool(poolId);
            } catch (Exception ignored) {
                pool = null;
            }
            if (pool == null) {
                finish();
                return;
            }
        } else {
            long id = getIntent().getLongExtra("account_id", -1L);
            account = store.findById(id);
            if (account == null) {
                finish();
                return;
            }
        }

        tileFrame = findViewById(R.id.cfgTile);
        avatarStatus = findViewById(R.id.cfgAvatarStatus);
        avatarClearBtn = findViewById(R.id.cfgAvatarClear);
        avatarInput = findViewById(R.id.cfgAvatar);
        nameInput = findViewById(R.id.cfgName);
        proxyInput = findViewById(R.id.cfgProxy);
        tagsInput = findViewById(R.id.cfgTags);
        detectBtn = findViewById(R.id.cfgProxyDetect);
        testBtn = findViewById(R.id.cfgProxyTest);
        testStatus = findViewById(R.id.cfgProxyStatus);

        findViewById(R.id.cfgBack).setOnClickListener(v -> finish());
        findViewById(R.id.cfgSave).setOnClickListener(v -> save());
        testBtn.setOnClickListener(v -> testProxy());
        detectBtn.setOnClickListener(v -> detectProxy());

        // 头像图片：系统文件选择器（位图 + SVG），解码裁方后仅存草稿，保存时才写盘
        pickImage = registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
            if (uri != null) onImagePicked(uri);
        });
        findViewById(R.id.cfgAvatarPick).setOnClickListener(v ->
                pickImage.launch(new String[]{"image/*", "image/svg+xml"}));
        avatarClearBtn.setOnClickListener(v -> {
            cancelImageImport();
            pendingPng = null;
            pendingPreview = null;
            pendingClear = true;
            updateTile();
        });
        findViewById(R.id.cfgShortcut).setOnClickListener(v -> createShortcut());
        View syncOnlineBtn = findViewById(R.id.cfgSyncOnline);
        if (syncOnlineBtn != null) {
            if (isPoolMode) {
                syncOnlineBtn.setVisibility(View.GONE);
            } else {
                syncOnlineBtn.setOnClickListener(v -> {
                    if (persist()) {
                        setResult(RESULT_OK, new Intent()
                                .putExtra("account_id", account.id)
                                .putExtra("sync_online_profile", true));
                        finish();
                    }
                });
            }
        }

        if (isPoolMode) {
            Account activeMember = store.findById(pool.activeAccountId);
            String initAvatar = pool.avatar != null && !pool.avatar.isEmpty()
                    ? pool.avatar : (activeMember != null ? activeMember.avatar : "m");
            String initProxy = pool.proxy != null && !pool.proxy.isEmpty()
                    ? pool.proxy : (activeMember != null && activeMember.proxy != null ? activeMember.proxy : "");
            initialPoolAvatar = AvatarTile.normalize(initAvatar);
            initialPoolProxy = initProxy;
            avatarInput.setText(initAvatar);
            nameInput.setText(pool.name);
            proxyInput.setText(initProxy);
            tagsInput.setText(TextUtils.join(", ", pool.tags));
        } else {
            avatarInput.setText(account.avatar);
            nameInput.setText(account.name);
            proxyInput.setText(account.proxy);
            tagsInput.setText(TextUtils.join(", ", account.tags));
        }
        if (savedInstanceState != null) {
            pendingPng = savedInstanceState.getByteArray("avatar_png");
            pendingPreview = pendingPng != null
                    ? BitmapFactory.decodeByteArray(pendingPng, 0, pendingPng.length) : null;
            pendingClear = savedInstanceState.getBoolean("avatar_clear");
            String uri = savedInstanceState.getString("avatar_import_uri");
            if (uri != null) avatarInput.post(() -> onImagePicked(Uri.parse(uri)));
        }
        setupCore();
        updateTile();
        avatarInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                updateTile();
            }
        });

        if (!ProxyHelper.supported()) {
            testStatus.setText(R.string.config_proxy_unsupported);
            testBtn.setEnabled(false);
            detectBtn.setEnabled(false);
        }

        // 调试入口：预填代理 + 自动测活/自动保存（真机无法 adb 触摸，用于验证与配置代理）
        String preset = getIntent().getStringExtra("proxy_preset");
        if (preset != null) {
            proxyInput.setText(preset);
            if (getIntent().getBooleanExtra("proxy_save", false)) {
                pendingSave = true;
                proxyInput.post(this::testProxy);
            } else if (getIntent().getBooleanExtra("proxy_autotest", false)) {
                proxyInput.post(this::testProxy);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putByteArray("avatar_png", pendingPng);
        state.putBoolean("avatar_clear", pendingClear);
        if (importingUri != null) state.putString("avatar_import_uri", importingUri.toString());
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        cancelImageImport();
        if (testWebView != null) {
            testWebView.destroy();
            testWebView = null;
        }
        handler.removeCallbacksAndMessages(null);
        // 恢复当前账号的代理（测活时临时改过全局代理）
        Account cur = store.findById(store.getCurrentId());
        if (cur != null) ProxyHelper.applyForAccount(cur.id, cur.proxy);
        else ProxyHelper.apply("");
        super.onDestroy();
    }

    /** 预览磁贴：图片头像（新选草稿优先）优先，否则文字实时预览（按字宽自动缩放） */
    private void updateTile() {
        Bitmap bmp = pendingPreview;
        if (bmp == null && !pendingClear) {
            if (isPoolMode) {
                if (pool != null && pool.hasImage) bmp = AvatarStore.loadPool(this, pool.id);
            } else if (account != null && account.hasImage) {
                bmp = AvatarStore.load(this, account.id);
            }
        }
        tileFrame.removeAllViews();
        if (bmp != null) {
            tileFrame.addView(AvatarTile.image(this, dp(64), bmp));
        } else {
            tileFrame.addView(AvatarTile.text(this, dp(64), 32f,
                    avatarInput.getText().toString()));
        }
        boolean hasImg = bmp != null;
        avatarStatus.setVisibility(hasImg ? View.VISIBLE : View.GONE);
        avatarClearBtn.setVisibility(hasImg ? View.VISIBLE : View.GONE);
    }

    /** 异步结果按代次发布；清除、退出或新选择不会被旧解码结果覆盖。 */
    private void onImagePicked(Uri uri) {
        cancelImageImport();
        importing = true;
        importingUri = uri;
        int generation = imageGeneration;
        updateSaveButtons();
        imageThread = new Thread(() -> {
            byte[] png = AvatarStore.readAndConvert(getApplicationContext(), uri);
            Bitmap preview = png != null
                    ? BitmapFactory.decodeByteArray(png, 0, png.length) : null;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || generation != imageGeneration) return;
                importing = false;
                importingUri = null;
                imageThread = null;
                updateSaveButtons();
                if (preview == null) {
                    Toast.makeText(this, R.string.toast_avatar_invalid,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                pendingPng = png;
                pendingPreview = preview;
                pendingClear = false;
                updateTile();
            });
        }, "avatar-convert");
        imageThread.start();
    }

    private void cancelImageImport() {
        imageGeneration++;
        if (imageThread != null) imageThread.interrupt();
        imageThread = null;
        importingUri = null;
        importing = false;
        updateSaveButtons();
    }

    private void updateSaveButtons() {
        View save = findViewById(R.id.cfgSave);
        View shortcut = findViewById(R.id.cfgShortcut);
        if (save != null) save.setEnabled(!importing);
        if (shortcut != null) shortcut.setEnabled(!importing);
    }

    /** 创建桌面快捷方式：若有未保存的名称/头像草稿则先自动保存，确保桌面图标与当前预览一致 */
    private void createShortcut() {
        if (importing) return;
        if (hasUnsavedChanges()) {
            if (!persist()) return;
        } else if (!refreshTarget()) {
            return;
        }
        if (isPoolMode) {
            if (pool.shortcutToken == null || pool.shortcutToken.isEmpty()) {
                pool.shortcutToken = UUID.randomUUID().toString();
                if (!poolStore.updatePoolConfig(pool.id, pool.name, pool.avatar, pool.hasImage,
                        pool.proxy, pool.forceProxy, pool.tags, pool.shortcutToken)) {
                    Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
                    refreshTarget();
                    return;
                }
            }
            Account fb = store.findById(pool.activeAccountId);
            boolean ok = ShortcutsHelper.pinPool(this, pool, AvatarStore.poolShortcutIcon(this, pool, fb));
            Toast.makeText(this,
                    ok ? R.string.toast_shortcut_requested : R.string.toast_shortcut_unsupported,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (account.shortcutToken == null) {
            account.shortcutToken = UUID.randomUUID().toString();
            if (!store.save()) {
                Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
                refreshTarget();
                return;
            }
        }
        boolean ok = ShortcutsHelper.pin(this, account, AvatarStore.shortcutIcon(this, account));
        Toast.makeText(this,
                ok ? R.string.toast_shortcut_requested : R.string.toast_shortcut_unsupported,
                Toast.LENGTH_SHORT).show();
    }

    private boolean hasUnsavedChanges() {
        if (pendingPng != null || pendingClear) return true;
        if (isPoolMode) {
            if (pool == null) return false;
            String avatar = AvatarTile.normalize(avatarInput.getText().toString());
            if (!TextUtils.equals(avatar, initialPoolAvatar)) return true;
            String name = nameInput.getText().toString().trim();
            if (!name.isEmpty()) {
                String clipped = name.length() > 24 ? name.substring(0, 24) : name;
                if (!TextUtils.equals(clipped, pool.name)) return true;
            }
            String proxy = proxyInput.getText().toString().trim();
            if (!TextUtils.equals(proxy, initialPoolProxy)) return true;
            String tags = TextUtils.join(", ", pool.tags);
            return !TextUtils.equals(tagsInput.getText().toString().trim(), tags);
        }
        if (account == null) return false;
        String avatar = AvatarTile.normalize(avatarInput.getText().toString());
        if (!TextUtils.equals(avatar, account.avatar)) return true;
        String name = nameInput.getText().toString().trim();
        if (!name.isEmpty()) {
            String clipped = name.length() > 16 ? name.substring(0, 16) : name;
            if (!TextUtils.equals(clipped, account.name)) return true;
        }
        String proxy = proxyInput.getText().toString().trim();
        if (!TextUtils.equals(proxy, account.proxy != null ? account.proxy : "")) return true;
        String tags = TextUtils.join(", ", account.tags);
        return !TextUtils.equals(tagsInput.getText().toString().trim(), tags);
    }

    private boolean refreshTarget() {
        store.reload();
        if (isPoolMode) {
            if (poolStore == null || pool == null) {
                finish();
                return false;
            }
            poolStore.reload();
            MergedPoolStore.MergedAccountPool fresh = poolStore.getPool(pool.id);
            if (fresh == null) {
                finish();
                return false;
            }
            pool = fresh;
            return true;
        }
        Account fresh = store.findById(account.id);
        if (fresh == null) {
            finish();
            return false;
        }
        account = fresh;
        return true;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void save() {
        if (persist()) finish();
    }

    /** 图片先原子写入，元数据失败时恢复旧图片；只有两者成功才清除草稿。 */
    private boolean persist() {
        if (importing || !refreshTarget()) return false;
        List<String> tags = new ArrayList<>();
        for (String t : tagsInput.getText().toString().split("[,，]")) {
            String tag = t.trim();
            if (!tag.isEmpty()) tags.add(tag.length() > 8 ? tag.substring(0, 8) : tag);
        }
        String proxy = proxyInput.getText().toString().trim();
        String avatar = AvatarTile.normalize(avatarInput.getText().toString());
        String name = nameInput.getText().toString().trim();

        if (isPoolMode) {
            byte[] previousImage = null;
            boolean nextHasImage = pool.hasImage;
            if (pendingPng != null) {
                previousImage = AvatarStore.savedPoolBytes(this, pool.id);
                if (pool.hasImage && previousImage == null
                        || !AvatarStore.persistPool(this, pool.id, pendingPng)) {
                    Toast.makeText(this, R.string.toast_avatar_save_failed, Toast.LENGTH_SHORT).show();
                    return false;
                }
                nextHasImage = true;
            } else if (pendingClear) {
                nextHasImage = false;
            }
            String nextName = name.isEmpty() ? pool.name : (name.length() > 24 ? name.substring(0, 24) : name);
            boolean proxyChanged = !TextUtils.equals(proxy, initialPoolProxy);
            String savedPoolProxy = proxyChanged ? proxy : (pool.proxy != null ? pool.proxy : "");
            String savedPoolAvatar = TextUtils.equals(avatar, initialPoolAvatar) && (pool.avatar == null || pool.avatar.isEmpty())
                    ? "" : avatar;
            if (!poolStore.updatePoolConfig(pool.id, nextName, savedPoolAvatar, nextHasImage, savedPoolProxy, pool.forceProxy, tags, pool.shortcutToken)) {
                if (pendingPng != null) {
                    if (previousImage != null) AvatarStore.persistPool(this, pool.id, previousImage);
                    else AvatarStore.clearPool(this, pool.id);
                }
                Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
                refreshTarget();
                return false;
            }
            // 仅当用户主动修改了代理输入时，才同步写入组内全部子账号，避免仅改头像/标签时覆盖不同成员的独立代理
            if (proxyChanged) {
                boolean anyMemberChanged = false;
                for (Long mid : pool.memberAccountIds) {
                    Account member = store.findById(mid);
                    if (member != null && !TextUtils.equals(proxy, member.proxy != null ? member.proxy : "")) {
                        member.proxy = proxy;
                        member.coreNode = null;
                        anyMemberChanged = true;
                    }
                }
                if (anyMemberChanged) store.save();
                initialPoolProxy = proxy;
            }
            initialPoolAvatar = avatar;
            if (pendingClear) AvatarStore.clearPool(this, pool.id);
            pool = poolStore.getPool(pool.id);
            pendingPng = null;
            pendingPreview = null;
            pendingClear = false;
            setResult(RESULT_OK, new Intent().putExtra("pool_id", pool.id));
            Account fb = store.findById(pool.activeAccountId);
            ShortcutsHelper.refreshPool(this, pool, AvatarStore.poolShortcutIcon(this, pool, fb));
            updateTile();
            return true;
        }

        byte[] previousImage = null;
        if (pendingPng != null) {
            previousImage = AvatarStore.savedBytes(this, account.id);
            if (account.hasImage && previousImage == null
                    || !AvatarStore.persist(this, account.id, pendingPng)) {
                Toast.makeText(this, R.string.toast_avatar_save_failed, Toast.LENGTH_SHORT).show();
                return false;
            }
            account.hasImage = true;
        } else if (pendingClear) {
            account.hasImage = false;
        }
        account.avatar = avatar;
        if (!name.isEmpty()) account.name = name.length() > 16 ? name.substring(0, 16) : name;
        boolean coreOn = isCoreOn();
        if (coreOn && store.getSubscriptions().isEmpty()) {
            Toast.makeText(this, R.string.config_core_need_sub, Toast.LENGTH_SHORT).show();
            return false;
        }
        account.coreNode = coreOn ? selectedCoreNode() : null;
        account.proxy = proxy;
        account.tags = tags;
        if (!store.save()) {
            if (pendingPng != null) {
                if (previousImage != null) AvatarStore.persist(this, account.id, previousImage);
                else AvatarStore.clear(this, account.id);
            }
            Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
            refreshTarget();
            return false;
        }
        if (pendingClear) AvatarStore.clear(this, account.id);
        pendingPng = null;
        pendingPreview = null;
        pendingClear = false;
        setResult(RESULT_OK, new Intent().putExtra("account_id", account.id));
        MihomoCore.ensureRunningAsync(this, store);
        ShortcutsHelper.refresh(this, account, AvatarStore.shortcutIcon(this, account));
        updateTile();
        return true;
    }

    // ---------- 代理测活 ----------

    private void testProxy() {
        if (testing) return;
        if (!isCoreOn()) {
            runProxyTest();
            return;
        }
        // 内核代理：先确保内核按当前（未保存的）设置运行，再测
        if (coreBusy) return;
        final List<MihomoSub> subs = store.getSubscriptions();
        if (subs.isEmpty()) {
            testStatus.setText(R.string.config_core_need_sub);
            return;
        }
        coreBusy = true;
        testBtn.setEnabled(false);
        testStatus.setText(R.string.config_core_loading);
        final List<Account> list = provisionalAccounts();
        final android.content.Context app = getApplicationContext();
        MihomoCore.runOnCoreThread(() -> {
            MihomoCore.Result r = MihomoCore.ensureRunning(app, subs, list);
            runOnUiThread(() -> {
                coreBusy = false;
                testBtn.setEnabled(true);
                if (isFinishing() || isDestroyed()) return;
                if (r.ok) {
                    runProxyTest();
                } else {
                    testStatus.setText(coreErrorText(r.message));
                }
            });
        });
    }

    private void runProxyTest() {
        if (testing) return;
        final String proxy = proxyInput.getText().toString().trim();
        if (proxy.isEmpty()) {
            testStatus.setText(R.string.config_proxy_empty);
            return;
        }
        testing = true;
        testBtn.setEnabled(false);
        testBtn.setText(R.string.config_proxy_testing);
        testStatus.setText("");

        // 临时应用被测代理（强制刷新网络栈并等回调生效后再发测活请求，兼容远程带账密 SOCKS5/HTTP）
        testCreds = ProxyHelper.parseCredentials(proxy);
        final long start = SystemClock.uptimeMillis();
        ipLookupStage = false;

        testWebView = new WebView(this);
        testWebView.getSettings().setJavaScriptEnabled(true);
        testWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                if (!testing) return;
                if (!ipLookupStage) {
                    ipLookupStage = true;
                    v.loadUrl(IP_LOOKUP_URL);
                    return;
                }
                v.evaluateJavascript("document.body ? document.body.innerText : ''",
                        value -> {
                            if (!testing) return;
                            ExitIpInfo info = ExitIpInfo.parse(unquoteJsString(value));
                            finishTestOkWithIp(info, SystemClock.uptimeMillis() - start);
                        });
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest request,
                                        WebResourceError error) {
                if (request.isForMainFrame()) {
                    if (ipLookupStage) {
                        finishTestOkWithIp(null, SystemClock.uptimeMillis() - start);
                    } else {
                        finishTest(false, String.valueOf(error.getDescription()), 0);
                    }
                }
            }

            @Override
            public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler handler,
                                                  String host, String realm) {
                // 代理 407 挑战：用 URL 内嵌账密应答（本地转发层未启用时的兜底）
                if (testCreds != null) {
                    handler.proceed(testCreds[0], testCreds[1]);
                } else {
                    handler.cancel();
                }
            }
        });
        timeoutRunnable = () -> {
            if (ipLookupStage) {
                finishTestOkWithIp(null, SystemClock.uptimeMillis() - start);
            } else {
                finishTest(false, null, 0);
            }
        };
        handler.postDelayed(timeoutRunnable, TEST_TIMEOUT_MS);
        ProxyHelper.apply(proxy, true, () -> runOnUiThread(() -> {
            if (testing && testWebView != null) {
                testWebView.loadUrl(TEST_URL);
            }
        }));
    }

    /** evaluateJavascript 回调值是 JSON 字符串字面量（带双引号、转义），还原成原文 */
    static String unquoteJsString(String value) {
        if (value == null || "null".equals(value)) return null;
        try {
            org.json.JSONArray arr = new org.json.JSONArray("[" + value + "]");
            return arr.optString(0, null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 测活成功后的收尾：清理 WebView 与超时定时器，显示“连接成功 · 协议 · 出口 IP …”。 */
    private void finishTestOkWithIp(ExitIpInfo info, long ms) {
        if (!testing) return;
        testing = false;
        handler.removeCallbacks(timeoutRunnable);
        if (testWebView != null) {
            testWebView.destroy();
            testWebView = null;
        }
        testBtn.setEnabled(true);
        testBtn.setText(R.string.config_proxy_test);
        String protocol = ProxyProbe.protocolLabel(proxyInput.getText().toString().trim());
        String base = getString(R.string.config_proxy_ok) + "（" + ms + " ms）· " + protocol + " · "
                + (info != null
                ? getString(R.string.config_proxy_exit_ip_fmt, info.display())
                : getString(R.string.config_proxy_exit_ip_unknown));
        if (pendingSave) {
            pendingSave = false;
            persist();
            testStatus.setText(getString(R.string.config_proxy_saved) + " · " + base);
        } else {
            testStatus.setText(base);
        }
    }

    /** 从代理地址解析 [user, pass]，无凭证返回 null */
    private static String[] parseProxyCreds(String p) {
        int at = p.indexOf('@');
        if (at < 0) return null;
        String head = p.substring(0, at);
        int si = head.indexOf("://");
        String creds = si >= 0 ? head.substring(si + 3) : head;
        if (creds.isEmpty()) return null;
        int c = creds.indexOf(':');
        if (c < 0) return new String[]{creds, ""};
        return new String[]{creds.substring(0, c), creds.substring(c + 1)};
    }

    // ---------- Clash 端口探测 ----------

    private void detectProxy() {
        if (detecting) return;
        detecting = true;
        detectBtn.setEnabled(false);
        testStatus.setText(R.string.config_proxy_detecting);
        new Thread(() -> {
            ProxyProbe.Result found = ProxyProbe.detect(CLASH_PORT_START, CLASH_PORT_END, null);
            runOnUiThread(() -> {
                detecting = false;
                detectBtn.setEnabled(true);
                if (found != null) {
                    proxyInput.setText(found.proxyUrl());
                    int msg = ProxyProbe.CORE_MIHOMO.equals(found.core)
                            ? R.string.config_proxy_detect_found_mihomo
                            : R.string.config_proxy_detect_found;
                    testStatus.setText(getString(msg,
                            found.port, ProxyProbe.protocolLabel(found.proxyUrl())));
                } else {
                    testStatus.setText(R.string.config_proxy_detect_none);
                }
            });
        }).start();
    }

    /** 探测本机 Clash 监听端口（7890..7899 顺序扫描），返回首个在监听的端口，未找到返回 0 */
    static int probeLocalProxy() {
        ProxyProbe.Result found = ProxyProbe.probeRange(CLASH_PORT_START, CLASH_PORT_END);
        return found != null ? found.port : 0;
    }

    /** 按探测到的协议拼代理地址（兼容旧单参调用，默认 HTTP）。 */
    static String proxyUrlForPort(int port) {
        return ProxyProbe.proxyUrlFor(port, ProxyProbe.PROTOCOL_HTTP);
    }

    static String proxyUrlForPort(int port, String protocol) {
        return ProxyProbe.proxyUrlFor(port, protocol);
    }

    private void finishTest(boolean ok, String err, long ms) {
        if (!testing) return;
        testing = false;
        handler.removeCallbacks(timeoutRunnable);
        if (testWebView != null) {
            testWebView.destroy();
            testWebView = null;
        }
        testBtn.setEnabled(true);
        testBtn.setText(R.string.config_proxy_test);
        if (ok) {
            testStatus.setText(getString(R.string.config_proxy_ok) + "（" + ms + " ms）");
            if (pendingSave) {
                pendingSave = false;
                persist();
                testStatus.setText(getString(R.string.config_proxy_saved)
                        + " · " + getString(R.string.config_proxy_ok) + "（" + ms + " ms）");
            }
        } else if (err == null) {
            testStatus.setText(R.string.config_proxy_timeout);
        } else {
            testStatus.setText(getString(R.string.config_proxy_fail) + err);
        }
    }

    // ---------- 内置 mihomo 内核（只选节点） ----------

    @Override
    protected void onResume() {
        super.onResume();
        // 从全局设置回来后订阅 / 节点可能变了，刷新下拉并保持当前选择
        if (!isPoolMode && coreNodeSpinner != null) bindCoreChoices(currentCoreState());
    }

    private void setupCore() {
        coreCard = findViewById(R.id.cfgCoreCard);
        if (isPoolMode) {
            coreCard.setVisibility(View.GONE);
            return;
        }
        coreNodeSpinner = findViewById(R.id.cfgCoreNode);
        coreStatus = findViewById(R.id.cfgCoreStatus);
        findViewById(R.id.cfgCoreSettings).setOnClickListener(
                v -> startActivity(new Intent(this, CoreSettingsActivity.class)));

        bindCoreChoices(account.coreNode); // null = 不使用, "" = 自动, 其它 = 节点名
        if (!MihomoCore.isBundled(this)) {
            coreNodeSpinner.setEnabled(false);
            coreStatus.setText(R.string.config_core_missing);
        }
        coreNodeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (position == coreApplied) return;
                coreApplied = position;
                onCoreChoiceChanged(position > 0);
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });
        applyCoreMode(account.coreNode != null && MihomoCore.isBundled(this));
    }

    /**
     * 下拉项与状态一一对应：0 = 不使用；1 = 自动（全部订阅）；之后是（订阅较多时）各订阅的自动项，
     * 再往后是各订阅里的节点。coreRefs 存放 index>=1 项对应的节点引用（见 MihomoNodeRef）。
     */
    private String currentCoreState() {
        if (coreNodeSpinner == null || coreNodeSpinner.getAdapter() == null) return account.coreNode;
        int pos = coreNodeSpinner.getSelectedItemPosition();
        if (pos <= 0) return null;
        int idx = pos - 1;
        return idx < coreNames.size() ? coreNames.get(idx) : "";
    }

    private void bindCoreChoices(String state) {
        MihomoNodeCache cache = store.getCoreNodeCache();
        List<MihomoSub> subs = store.getSubscriptions();
        boolean multi = subs.size() > 1;
        coreNames.clear();
        List<String> labels = new ArrayList<>();
        labels.add(getString(R.string.config_core_choice_off));

        coreNames.add("");
        labels.add(getString(multi ? R.string.config_core_auto_all : R.string.config_core_auto));
        if (multi) {
            for (MihomoSub s : subs) {
                coreNames.add(MihomoNodeRef.encode(s.id, ""));
                labels.add(getString(R.string.config_core_auto_sub, s.displayName()));
            }
        }
        java.util.Map<String, String> subNames = new java.util.HashMap<>();
        for (MihomoSub s : subs) subNames.put(s.id, s.displayName());
        for (MihomoController.Node n : cache.nodes) {
            String subName = subNames.get(n.sub);
            if (subName == null) continue; // 订阅已被删除，缓存里的旧节点不再展示
            coreNames.add(MihomoNodeRef.encode(n.sub, n.name));
            String d = n.delayMs > 0 ? "  ·  " + n.delayMs + " ms" : "  ·  ✕";
            labels.add((multi ? "[" + subName + "] " : "") + n.name + d);
        }

        int pos = 0;
        if (state != null) {
            int idx = coreNames.indexOf(state);
            if (idx < 0 && !state.isEmpty() && !state.startsWith("@")) {
                // 旧版本只保存了节点名：按名字找到当前订阅里的同名节点
                for (int i = 0; i < coreNames.size(); i++) {
                    if (MihomoNodeRef.parse(coreNames.get(i)).name.equals(state)) {
                        idx = i;
                        break;
                    }
                }
            }
            if (idx < 0) {
                // 订阅或节点已不存在：保留选择但标出来（运行时会被拦截，不会直连）
                coreNames.add(state);
                labels.add(getString(R.string.config_core_node_gone, MihomoNodeRef.parse(state).name.isEmpty()
                        ? state : MihomoNodeRef.parse(state).name));
                idx = coreNames.size() - 1;
            }
            pos = idx + 1;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        coreApplied = pos;
        coreNodeSpinner.setAdapter(adapter);
        coreNodeSpinner.setSelection(pos);
        if (subs.isEmpty()) {
            coreStatus.setText(R.string.config_core_status_nosub);
        } else {
            coreStatus.setText(getString(R.string.config_core_status_subs, subs.size(), cache.nodes.size()));
        }
    }

    private void onCoreChoiceChanged(boolean on) {
        if (on) {
            // 立刻分配本账号的监听端口，代理框显示 http://127.0.0.1:端口
            Account tmp = new Account(account.id, account.name);
            tmp.coreNode = "";
            tmp.proxy = MihomoConfigBuilder.portOf(account.proxy) > 0 ? account.proxy : "";
            List<Account> list = new ArrayList<>();
            for (Account a : store.all()) if (a.id != account.id) list.add(a);
            list.add(tmp);
            MihomoConfigBuilder.assignPorts(list);
            proxyInput.setText(tmp.proxy);
        } else if (MihomoConfigBuilder.portOf(proxyInput.getText().toString()) > 0) {
            proxyInput.setText("");
        }
        applyCoreMode(on);
    }

    private void applyCoreMode(boolean on) {
        proxyInput.setEnabled(!on);
        detectBtn.setEnabled(!on && ProxyHelper.supported());
    }

    private boolean isCoreOn() {
        return !isPoolMode && coreNodeSpinner != null && coreNodeSpinner.getSelectedItemPosition() > 0
                && MihomoCore.isBundled(this);
    }

    /** 空串 = 自动；其它 = 节点名。仅在 isCoreOn() 时有意义。 */
    private String selectedCoreNode() {
        String s = currentCoreState();
        return s == null ? "" : s;
    }

    /** 其它账号 + 当前页面（未保存的）设置，用来让内核先按这份配置跑起来。 */
    private List<Account> provisionalAccounts() {
        List<Account> list = new ArrayList<>();
        for (Account a : store.all()) if (a.id != account.id) list.add(a);
        if (isCoreOn()) {
            Account tmp = new Account(account.id, account.name);
            tmp.coreNode = selectedCoreNode();
            tmp.proxy = proxyInput.getText().toString().trim();
            list.add(tmp);
        }
        return list;
    }

    private String coreErrorText(String message) {
        if (message.startsWith("core_missing")) return getString(R.string.config_core_missing);
        if (message.startsWith("no_subscription")) return getString(R.string.config_core_need_sub);
        return getString(R.string.config_core_fail, message);
    }
}
