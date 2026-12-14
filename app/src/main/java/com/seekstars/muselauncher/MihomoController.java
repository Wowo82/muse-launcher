package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * mihomo（Clash.Meta 内核）external-controller 探测（纯 Java，可单元测试）。
 *
 * 作用：不再靠"猜端口"，而是直接问内核本身在监听什么：
 * - GET /version  → {"meta":true,"version":"..."}，用来确认对端是 mihomo/Clash.Meta；
 * - GET /configs  → mixed-port / port / socks-port，用来拿到真实的本地入站端口。
 *
 * 只发 HTTP/1.0 请求走原始 Socket（与 ProxyProbe 一致，不受 Android 明文流量策略影响，
 * 也不走任何系统代理）。仅用于回环地址。
 *
 * 局限：controller 设了 secret 时需要带上，否则 401；mihomo 若给入站配置了
 * authentication（账号密码），/configs 不会返回账密，需要用户自己补到代理地址里。
 */
public final class MihomoController {

    /** mihomo 默认 external-controller 端口；Clash Verge / Verge Rev 等常用 9097。 */
    public static final int[] DEFAULT_CONTROLLER_PORTS = {9090, 9097};

    static final int CONNECT_TIMEOUT_MS = 500;
    static final int READ_TIMEOUT_MS = 1000;
    static final int MAX_BODY_BYTES = 64 * 1024;

    private MihomoController() {
    }

    public static final class Info {
        public final String version;
        public final int mixedPort;
        public final int httpPort;
        public final int socksPort;

        public Info(String version, int mixedPort, int httpPort, int socksPort) {
            this.version = version == null ? "" : version;
            this.mixedPort = mixedPort;
            this.httpPort = httpPort;
            this.socksPort = socksPort;
        }

        /** 选出最适合 WebView 的本地入站：mixed > http > socks5；都没有返回 null。 */
        public String proxyUrl() {
            if (mixedPort > 0) return ProxyProbe.proxyUrlFor(mixedPort, ProxyProbe.PROTOCOL_HTTP);
            if (httpPort > 0) return ProxyProbe.proxyUrlFor(httpPort, ProxyProbe.PROTOCOL_HTTP);
            if (socksPort > 0) return ProxyProbe.proxyUrlFor(socksPort, ProxyProbe.PROTOCOL_SOCKS5);
            return null;
        }

        /** 与 proxyUrl() 对应的端口，供界面提示。 */
        public int chosenPort() {
            if (mixedPort > 0) return mixedPort;
            if (httpPort > 0) return httpPort;
            return Math.max(socksPort, 0);
        }
    }

    /**
     * 询问 host:port 上的 controller。是 mihomo 且能拿到入站端口返回 Info，否则 null
     * （连不上 / 不是 Clash.Meta / 401 / 没开任何入站）。
     */
    public static Info query(String host, int controllerPort, String secret) {
        try {
            String version = get(host, controllerPort, "/version", secret);
            if (!isMeta(version)) return null;
            String configs = get(host, controllerPort, "/configs", secret);
            if (configs == null) return null;
            Info info = parseConfigs(extractString(version, "version"), configs);
            return info.proxyUrl() == null ? null : info;
        } catch (Exception e) {
            return null;
        }
    }

    /** 依次试默认 controller 端口。 */
    public static Info probeDefaults(String host, String secret) {
        for (int p : DEFAULT_CONTROLLER_PORTS) {
            Info info = query(host, p, secret);
            if (info != null) return info;
        }
        return null;
    }

    // ---------- 解析（纯函数，便于测试） ----------

    /** /version 响应里 "meta":true 才算 mihomo / Clash.Meta（原版 Clash 没有这个字段）。 */
    static boolean isMeta(String versionJson) {
        if (versionJson == null) return false;
        return Pattern.compile("\"meta\"\\s*:\\s*true").matcher(versionJson).find();
    }

    static Info parseConfigs(String version, String configsJson) {
        return new Info(version,
                extractInt(configsJson, "mixed-port"),
                extractInt(configsJson, "port"),
                extractInt(configsJson, "socks-port"));
    }

    /** 取顶层数字字段；缺失 / 非数字返回 0。key 带引号精确匹配，"port" 不会误中 "mixed-port"。 */
    static int extractInt(String json, String key) {
        if (json == null) return 0;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        if (!m.find()) return 0;
        try {
            int v = Integer.parseInt(m.group(1));
            return v > 0 && v <= 65535 ? v : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String extractString(String json, String key) {
        if (json == null) return "";
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    // ---------- 极简 HTTP 客户端（原始 Socket，HTTP/1.0） ----------

    /** 响应：状态码 + 响应体（解析失败 code = -1）。 */
    static final class Response {
        final int code;
        final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }

        boolean ok() {
            return code >= 200 && code < 300;
        }
    }

    /** 200 返回响应体，其它状态码（含 401）返回 null。 */
    static String get(String host, int port, String path, String secret) throws Exception {
        Response r = request("GET", host, port, path, null, secret, READ_TIMEOUT_MS);
        return r.code == 200 ? r.body : null;
    }

    /**
     * @param readTimeoutMs 读超时。重载配置 / 更新订阅会阻塞到 mihomo 拉完订阅，需要给足时间。
     */
    static Response request(String method, String host, int port, String path, String body,
                            String secret, int readTimeoutMs) throws Exception {
        byte[] payload = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(readTimeoutMs);
            StringBuilder req = new StringBuilder()
                    .append(method).append(' ').append(path).append(" HTTP/1.0\r\n")
                    .append("Host: ").append(host).append(':').append(port).append("\r\n")
                    .append("Accept: application/json\r\n");
            if (secret != null && !secret.isEmpty()) {
                req.append("Authorization: Bearer ").append(secret).append("\r\n");
            }
            if (payload != null) {
                req.append("Content-Type: application/json\r\n")
                        .append("Content-Length: ").append(payload.length).append("\r\n");
            }
            req.append("\r\n");
            OutputStream out = s.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            if (payload != null) out.write(payload);
            out.flush();
            return parseFullResponse(readAll(s.getInputStream()));
        }
    }

    static Response parseFullResponse(byte[] raw) {
        if (raw == null || raw.length == 0) return new Response(-1, "");
        String text = new String(raw, StandardCharsets.UTF_8);
        int headEnd = text.indexOf("\r\n\r\n");
        int lineEnd = text.indexOf("\r\n");
        if (headEnd < 0 || lineEnd < 0) return new Response(-1, "");
        String[] parts = text.substring(0, lineEnd).split(" ");
        if (parts.length < 2) return new Response(-1, "");
        int code;
        try {
            code = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return new Response(-1, "");
        }
        return new Response(code, text.substring(headEnd + 4));
    }

    static String parseResponse(byte[] raw) {
        Response r = parseFullResponse(raw);
        return r.code == 200 ? r.body : null;
    }

    // ---------- 内置内核管理用接口 ----------

    /** /version 返回 200 即视为 controller 存活。 */
    public static boolean alive(String host, int port, String secret) {
        return alive(host, port, secret, READ_TIMEOUT_MS);
    }

    /** 读超时可调：后台被冻结 / 刚解冻的内核响应会慢，2~3 秒才不会误判成"没在跑"。 */
    public static boolean alive(String host, int port, String secret, int readTimeoutMs) {
        try {
            return request("GET", host, port, "/version", null, secret, readTimeoutMs).code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /** 让内核重新加载磁盘上的配置文件（mihomo 要求路径在其 home 目录内）。 */
    public static boolean reload(String host, int port, String secret, String configPath) {
        try {
            String body = new JSONObject().put("path", configPath).toString();
            return request("PUT", host, port, "/configs?force=true", body, secret, 60_000).ok();
        } catch (Exception e) {
            return false;
        }
    }

    /** 立即更新某个 proxy-provider（即重新拉订阅）。阻塞到内核拉取完成。 */
    public static boolean updateProvider(String host, int port, String secret, String provider) {
        try {
            return request("PUT", host, port, "/providers/proxies/" + provider, null, secret, 60_000).ok();
        } catch (Exception e) {
            return false;
        }
    }

    /** 让内核自己重启（用于接管上一次遗留、本进程没有句柄的内核进程）。 */
    public static boolean restart(String host, int port, String secret) {
        try {
            return request("POST", host, port, "/restart", "{}", secret, 5000).ok();
        } catch (Exception e) {
            return false;
        }
    }

    /** 选中 select 组的某个节点（节点不在组内时 mihomo 返回 400，保持 REJECT 兜底）。 */
    public static boolean selectProxy(String host, int port, String secret, String group, String node) {
        try {
            String body = new JSONObject().put("name", node).toString();
            return request("PUT", host, port, "/proxies/" + group, body, secret, 5000).ok();
        } catch (Exception e) {
            return false;
        }
    }

    /** 立即对 provider 全部节点测速（阻塞到测完，结果进入各节点 history）。 */
    public static boolean healthCheck(String host, int port, String secret, String provider) {
        try {
            return request("GET", host, port, "/providers/proxies/" + provider + "/healthcheck",
                    null, secret, 40_000).ok();
        } catch (Exception e) {
            return false;
        }
    }

    /** 节点名 + 最近一次测速延迟（毫秒；0 表示超时 / 不通 / 还没测）。 */
    public static final class Node {
        /** 所属订阅 id（MihomoSub.id）；旧缓存 / 测试里可能为空串。 */
        public final String sub;
        public final String name;
        public final int delayMs;

        public Node(String sub, String name, int delayMs) {
            this.sub = sub == null ? "" : sub;
            this.name = name;
            this.delayMs = delayMs;
        }

        public Node(String name, int delayMs) {
            this("", name, delayMs);
        }
    }

    /** 读取 provider 里的节点（含最近延迟）；失败返回 null。 */
    public static List<Node> providerNodeInfo(String host, int port, String secret, String provider) {
        try {
            Response r = request("GET", host, port, "/providers/proxies/" + provider, null, secret, 5000);
            return r.code == 200 ? parseProviderNodeInfo(r.body, provider) : null;
        } catch (Exception e) {
            return null;
        }
    }

    static List<Node> parseProviderNodeInfo(String json) {
        return parseProviderNodeInfo(json, "");
    }

    static List<Node> parseProviderNodeInfo(String json, String subId) {
        List<Node> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONObject(json).optJSONArray("proxies");
            if (arr == null) return out;
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", "");
                if (name.isEmpty() || !seen.add(name)) continue;
                int delay = 0;
                JSONArray h = o.optJSONArray("history");
                if (h != null && h.length() > 0) {
                    JSONObject last = h.optJSONObject(h.length() - 1);
                    if (last != null) delay = Math.max(last.optInt("delay", 0), 0);
                }
                out.add(new Node(subId, name, delay));
            }
        } catch (Exception e) {
            return null;
        }
        return out;
    }

    /** 读取 provider 里的节点名；失败返回 null。 */
    public static List<String> providerNodes(String host, int port, String secret, String provider) {
        try {
            Response r = request("GET", host, port, "/providers/proxies/" + provider, null, secret, 5000);
            return r.code == 200 ? parseProviderNodes(r.body) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** {"proxies":[{"name":"..."},...]} → 节点名列表（保持订阅顺序、去重、忽略空名）。 */
    static List<String> parseProviderNodes(String json) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONObject(json).optJSONArray("proxies");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", "");
                if (!name.isEmpty() && !out.contains(name)) out.add(name);
            }
        } catch (Exception e) {
            return null;
        }
        return out;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        try {
            while ((n = in.read(buf)) >= 0) {
                bos.write(buf, 0, n);
                if (bos.size() >= MAX_BODY_BYTES) break;
            }
        } catch (java.net.SocketTimeoutException ignored) {
            // 已读到的部分仍可用
        }
        return bos.toByteArray();
    }
}
