package com.seekstars.muselauncher;

import android.util.Log;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.util.concurrent.Executor;

/**
 * 按账号应用/清除 WebView 代理。
 *
 * 架构说明：
 * 1. ProxyController 是 App 级全局开关；所有非空代理优先经由进程内 {@link LocalProxyRelay} 转发，
 *    使 WebView 始终稳定连接无认证本地 HTTP 代理（http://127.0.0.1:<port>），由本地转发层统一完成
 *    HTTP / HTTPS / SOCKS5 / SOCKS4 及账密认证（彻底修复 Issue #5 带账密 SOCKS5）。
 * 2. 严禁添加 .addDirect() 隐式直连回退：代理抖动时绝不静默掉直连或污染 Chromium 坏代理黑名单
 *    （修复 Issue #6 闲置/切号后走直连持续报错的问题）。
 * 3. 支持 force 强制刷新代理覆盖 + onApplied 生效回调 + resetActiveConnections() 断开僵死上游 Socket。
 */
public class ProxyHelper {

    private static ProxyController controller;
    private static final Executor EXEC = Runnable::run;
    /** 进程内共享的轻量转发代理实例（懒启动） */
    private static final LocalProxyRelay RELAY = new LocalProxyRelay();
    static {
        RELAY.setLogger(msg -> Log.w("MuseProxy", "relay: " + msg));
    }
    /** 记录最近一次已下发给 ProxyController 的逻辑上游代理归一化值 */
    private static String lastApplied;
    /** 最近一次实际下发给 ProxyController 的地址（本地转发地址或直连空串） */
    private static String lastEffectiveProxy;
    /** 最近一次应用代理的账号 id（-1 表示未指定账号的通用调用） */
    private static long lastAppliedAccountId = -1;

    private ProxyHelper() {
    }

    public static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
    }

    public static void apply(String proxy) {
        applyForAccount(-1L, proxy, false, null);
    }

    public static void apply(String proxy, boolean force, Runnable onApplied) {
        applyForAccount(-1L, proxy, force, onApplied);
    }

    /**
     * 按账号应用代理：先设代理，再由调用方加载/激活该账号的 WebView。
     * 记一条脱敏日志（账号 id + 协议/主机/端口，绝不含账密）。
     */
    public static void applyForAccount(long accountId, String proxy) {
        applyForAccount(accountId, proxy, false, null);
    }

    /**
     * 按账号应用代理（支持强制刷新网络栈与异步生效回调）。
     *
     * @param force     true 时绕过缓存，主动断开旧连接并重新触发 ProxyController（用于强制重连/网络切换恢复）
     * @param onApplied ProxyController 生效后触发的回调（可为 null）
     */
    public static void applyForAccount(long accountId, String proxy, boolean force, Runnable onApplied) {
        if (!supported()) {
            runSafe(onApplied);
            return;
        }
        String trimmed = proxy == null ? "" : proxy.trim();
        String target = trimmed.isEmpty() ? "" : normalize(trimmed);

        if (!force && target.equals(lastApplied) && accountId == lastAppliedAccountId) {
            // 若配置了代理但转发层被意外停止，自动拉起
            if (target.isEmpty() || RELAY.isRunning()) {
                runSafe(onApplied);
                return;
            }
        }

        try {
            if (controller == null) controller = ProxyController.getInstance();
            if (target.isEmpty()) {
                RELAY.setUpstream("", force);
                lastApplied = "";
                lastEffectiveProxy = "";
                lastAppliedAccountId = accountId;
                Log.i("MuseProxy", "apply id=" + accountId + " proxy=(direct)" + (force ? " [force]" : ""));
                controller.clearProxyOverride(EXEC, () -> runSafe(onApplied));
                return;
            }

            // 优先通过进程内本地 HTTP 转发代理路由（原生支持带账密 SOCKS5 / HTTP / HTTPS / SOCKS4 + 连接重置）
            String effectiveProxy = target;
            boolean relayReady = RELAY.start() && RELAY.setUpstream(target, force);
            if (relayReady && RELAY.getLocalProxyUrl() != null) {
                effectiveProxy = RELAY.getLocalProxyUrl();
            }

            boolean needReapplyController = force || !effectiveProxy.equals(lastEffectiveProxy);
            lastApplied = target;
            lastAppliedAccountId = accountId;
            Log.i("MuseProxy", "apply id=" + accountId
                    + " proxy=" + sanitizeForLog(target)
                    + (relayReady ? " via=" + effectiveProxy : " [direct-rule]")
                    + (force ? " [force]" : ""));

            if (!needReapplyController) {
                runSafe(onApplied);
                return;
            }

            final String finalEffective = effectiveProxy;
            // 不添加 .addDirect()：避免代理短暂波动时静默掉直连并进入 Chromium bad-proxy 缓存；
            // 直接调用 setProxyOverride（不再先 clear 再 set），消除 force 期间几毫秒直连竞态窗口
            ProxyConfig config = new ProxyConfig.Builder()
                    .addProxyRule(finalEffective)
                    .build();
            controller.setProxyOverride(config, EXEC, () -> {
                lastEffectiveProxy = finalEffective;
                runSafe(onApplied);
            });
        } catch (Exception ignored) {
            runSafe(onApplied);
        }
    }

    /**
     * 立即断开本地转发代理的全部活跃 Socket（用于 5G/Wi-Fi/VPN 切换或手动强制重连），
     * 打破半开/僵死的 TCP/HTTP2/WebSocket 管道。
     */
    public static void resetActiveConnections() {
        RELAY.resetConnections();
    }

    /** 获取最近一次本地代理中继失败原因（用于错误遮罩清晰提示代理 407 过期或连不通）。 */
    public static LocalProxyRelay.RelayFailure getRecentRelayFailure(long maxAgeMs) {
        if (lastApplied == null || lastApplied.isEmpty()) return null;
        return RELAY.getLastFailure(maxAgeMs);
    }

    /** 供原生 HttpURLConnection（如检查更新、下载）复用的本地 HTTP 转发地址；未启用或无上游时返回 null。 */
    public static String getLocalRelayUrlFor(String proxyUrl) {
        if (proxyUrl == null || proxyUrl.trim().isEmpty()) return null;
        String normalized = normalize(proxyUrl.trim());
        if (RELAY.isRunning() && normalized.equals(lastApplied)) {
            return RELAY.getLocalProxyUrl();
        }
        return null;
    }

    /** 停止本地转发代理并清理状态（Activity 彻底退出时调用）。 */
    public static void shutdownRelay() {
        RELAY.stop();
        lastEffectiveProxy = null;
        lastApplied = null;
        lastAppliedAccountId = -1L;
    }

    /** 解析代理 URL 中的 [user, pass]，无凭证返回 null（供 WebView 407 兜底使用）。 */
    public static String[] parseCredentials(String proxy) {
        LocalProxyRelay.UpstreamSpec spec = LocalProxyRelay.UpstreamSpec.parse(proxy);
        if (spec == null || !spec.hasCredentials()) return null;
        return new String[]{spec.user, spec.pass == null ? "" : spec.pass};
    }

    /** 最近一次应用代理的账号 id（测试/日志用）。 */
    public static long getLastAppliedAccountId() {
        return lastAppliedAccountId;
    }

    /** 脱敏：只保留协议 + 主机 + 端口，去掉 user:pass@，空代理显示 (direct)。 */
    public static String sanitizeForLog(String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) return "(direct)";
        String p = proxy.trim();
        int at = p.lastIndexOf('@');
        if (at < 0) return p;
        int scheme = p.indexOf("://");
        String head = scheme >= 0 ? p.substring(0, scheme + 3) : "";
        return head + p.substring(at + 1);
    }

    /** 统一代理地址格式：补全 scheme（默认 http） */
    public static String normalize(String p) {
        String lower = p.toLowerCase();
        // curl / mihomo 常见写法：socks5h（远端解析 DNS）、socks4a。Chromium 的 socks5:// 本就由代理端解析域名，
        // 且 java.net.Proxy 只认 socks5/socks4，这里统一折成标准写法，避免被当成 http:// 加前缀。
        if (lower.startsWith("socks5h://")) return "socks5://" + p.substring("socks5h://".length());
        if (lower.startsWith("socks4a://")) return "socks4://" + p.substring("socks4a://".length());
        if (lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("socks5://") || lower.startsWith("socks4://")
                || lower.startsWith("socks4a://") || lower.startsWith("socks://")) {
            return p;
        }
        return "http://" + p;
    }

    private static void runSafe(Runnable r) {
        if (r != null) {
            try {
                r.run();
            } catch (Exception ignored) {
            }
        }
    }
}
