package com.seekstars.muselauncher;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 进程内轻量本地 HTTP 转发代理（纯 Java，零 Android 依赖，可完整 JVM 单测）。
 *
 * 解决的问题：
 * 1. Chromium WebView ProxyConfig 不支持远程带账密 SOCKS5（Issue #5），且对带账密 HTTP 代理易丢 407 认证；
 *    本地转发层对 WebView 暴露无认证的 http://127.0.0.1:<port>，由本类统一完成上游 HTTP/HTTPS/SOCKS5/SOCKS4 握手与账密认证。
 * 2. 手机切后台、切 5G/Wi-Fi、VPN 重连后，旧 TCP/HTTP2/WebSocket 管道易僵死；
 *    通过 {@link #resetConnections()} 可毫秒级主动断开全部活跃上游/客户端 Socket，打破僵死连接。
 * 3. 支持动态原子切换上游代理，无需频繁反复 tear-down 监听端口。
 */
public final class LocalProxyRelay {

    public enum Scheme {
        DIRECT,
        HTTP,
        HTTPS,
        SOCKS5,
        SOCKS4
    }

    public static final class UpstreamSpec {
        public final Scheme scheme;
        public final String host;
        public final int port;
        public final String user;
        public final String pass;
        public final String rawNormalized;

        public UpstreamSpec(Scheme scheme, String host, int port, String user, String pass, String rawNormalized) {
            this.scheme = scheme;
            this.host = host;
            this.port = port;
            this.user = user;
            this.pass = pass;
            this.rawNormalized = rawNormalized;
        }

        public static UpstreamSpec direct() {
            return new UpstreamSpec(Scheme.DIRECT, "", 0, null, null, "");
        }

        public boolean isDirect() {
            return scheme == Scheme.DIRECT;
        }

        public boolean hasCredentials() {
            return user != null && !user.isEmpty();
        }

        /** 解析代理字符串；空串返回 DIRECT；非法格式返回 null。 */
        public static UpstreamSpec parse(String rawProxy) {
            if (rawProxy == null || rawProxy.trim().isEmpty()) {
                return direct();
            }
            String trimmed = rawProxy.trim();
            String normalized = ProxyHelper.normalize(trimmed);
            try {
                int schemeEnd = normalized.indexOf("://");
                if (schemeEnd <= 0) return null;
                String schemeStr = normalized.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
                Scheme scheme;
                if ("http".equals(schemeStr)) {
                    scheme = Scheme.HTTP;
                } else if ("https".equals(schemeStr)) {
                    scheme = Scheme.HTTPS;
                } else if ("socks5".equals(schemeStr) || "socks".equals(schemeStr)) {
                    scheme = Scheme.SOCKS5;
                } else if ("socks4".equals(schemeStr) || "socks4a".equals(schemeStr)) {
                    scheme = Scheme.SOCKS4;
                } else {
                    return null;
                }

                String rest = normalized.substring(schemeEnd + 3);
                // 去掉尾部路径/查询串
                int slash = rest.indexOf('/');
                if (slash >= 0) rest = rest.substring(0, slash);
                if (rest.isEmpty()) return null;

                String user = null;
                String pass = null;
                String hostPort = rest;
                // 使用最后一个 '@' 分割凭证与主机，兼容密码本身含 '@' 的情况
                int at = rest.lastIndexOf('@');
                if (at >= 0) {
                    String creds = rest.substring(0, at);
                    hostPort = rest.substring(at + 1);
                    if (!creds.isEmpty()) {
                        int colon = creds.indexOf(':');
                        if (colon >= 0) {
                            user = urlDecodeSafe(creds.substring(0, colon));
                            pass = urlDecodeSafe(creds.substring(colon + 1));
                        } else {
                            user = urlDecodeSafe(creds);
                            pass = "";
                        }
                    }
                }

                String host;
                int port;
                if (hostPort.startsWith("[")) {
                    int close = hostPort.indexOf(']');
                    if (close <= 1) return null;
                    host = hostPort.substring(1, close);
                    String tail = hostPort.substring(close + 1);
                    if (!tail.startsWith(":")) return null;
                    port = Integer.parseInt(tail.substring(1));
                } else {
                    int colon = hostPort.lastIndexOf(':');
                    if (colon <= 0) return null;
                    host = hostPort.substring(0, colon);
                    port = Integer.parseInt(hostPort.substring(colon + 1));
                }
                if (host.isEmpty() || port <= 0 || port > 65535) return null;
                return new UpstreamSpec(scheme, host, port, user, pass, normalized);
            } catch (Exception e) {
                return null;
            }
        }

        private static String urlDecodeSafe(String s) {
            if (s == null || s.isEmpty()) return "";
            try {
                return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8.name());
            } catch (Exception e) {
                return s;
            }
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int BUFFER_SIZE = 16 * 1024;

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    public interface DiagnosticLogger {
        void log(String message);
    }

    public static final class RelayFailure {
        public enum Kind {
            AUTH_FAILED,
            CONNECT_FAILED
        }

        public final Kind kind;
        public final String upstreamDisplay;
        public final String detail;
        public final long timestampMs;

        public RelayFailure(Kind kind, String upstreamDisplay, String detail, long timestampMs) {
            this.kind = kind;
            this.upstreamDisplay = upstreamDisplay == null ? "" : upstreamDisplay;
            this.detail = detail == null ? "" : detail;
            this.timestampMs = timestampMs;
        }
    }

    private final AtomicReference<UpstreamSpec> upstreamRef = new AtomicReference<>(UpstreamSpec.direct());
    private final AtomicReference<RelayFailure> lastFailureRef = new AtomicReference<>();
    private final Set<Socket> activeSockets = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile DiagnosticLogger logger;

    public RelayFailure getLastFailure(long maxAgeMs) {
        RelayFailure f = lastFailureRef.get();
        if (f == null) return null;
        if (maxAgeMs > 0L && (System.currentTimeMillis() - f.timestampMs) > maxAgeMs) {
            return null;
        }
        return f;
    }

    public void clearLastFailure() {
        lastFailureRef.set(null);
    }

    private void recordFailure(RelayFailure.Kind kind, UpstreamSpec spec, String detail) {
        String display = (spec == null || spec.isDirect())
                ? "" : (spec.host + ":" + spec.port);
        lastFailureRef.set(new RelayFailure(kind, display, detail, System.currentTimeMillis()));
    }

    public void setLogger(DiagnosticLogger logger) {
        this.logger = logger;
    }

    private void logDiag(String msg) {
        DiagnosticLogger l = this.logger;
        if (l != null) {
            try {
                l.log(msg);
            } catch (Exception ignored) {
            }
        }
    }

    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private ExecutorService executor;

    public synchronized boolean start() {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            return true;
        }
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("127.0.0.1", 0), 64);
            this.serverSocket = ss;
            this.running = true;
            this.executor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "MuseProxyRelay-" + THREAD_SEQ.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
            Thread acceptThread = new Thread(() -> acceptLoop(ss), "MuseProxyRelay-Accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            return true;
        } catch (IOException e) {
            stop();
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        ServerSocket ss = this.serverSocket;
        this.serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        resetConnections();
        ExecutorService ex = this.executor;
        this.executor = null;
        if (ex != null) {
            ex.shutdownNow();
        }
    }

    public boolean isRunning() {
        ServerSocket ss = this.serverSocket;
        return running && ss != null && !ss.isClosed();
    }

    public int getPort() {
        ServerSocket ss = this.serverSocket;
        return (ss != null && !ss.isClosed()) ? ss.getLocalPort() : -1;
    }

    public String getLocalProxyUrl() {
        int port = getPort();
        return port > 0 ? ("http://127.0.0.1:" + port) : null;
    }

    public UpstreamSpec getUpstream() {
        return upstreamRef.get();
    }

    /**
     * 更新上游代理。若上游发生变化，自动断开旧的活跃连接防止跨账号串流或残留旧路由。
     *
     * @return 解析成功返回 true；格式非法返回 false（不覆盖原配置）
     */
    public boolean setUpstream(String rawProxy) {
        return setUpstream(rawProxy, false);
    }

    public boolean setUpstream(String rawProxy, boolean forceReset) {
        UpstreamSpec spec = UpstreamSpec.parse(rawProxy);
        if (spec == null) return false;
        UpstreamSpec prev = upstreamRef.getAndSet(spec);
        boolean changed = prev == null || !spec.rawNormalized.equals(prev.rawNormalized);
        if (changed || forceReset) {
            lastFailureRef.set(null);
            resetConnections();
        }
        return true;
    }

    /** 主动断开全部正在中继的客户端与上游 Socket（用于网络切换 / VPN 重连 / 强制重连）。 */
    public void resetConnections() {
        for (Socket s : new ArrayList<>(activeSockets)) {
            closeQuietly(s);
            activeSockets.remove(s);
        }
    }

    public int getActiveSocketCount() {
        return activeSockets.size();
    }

    private void acceptLoop(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                Socket client = ss.accept();
                if (!running) {
                    closeQuietly(client);
                    break;
                }
                ExecutorService ex = this.executor;
                if (ex == null || ex.isShutdown()) {
                    closeQuietly(client);
                    break;
                }
                ex.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (!running || ss.isClosed()) break;
            }
        }
    }

    private void handleClient(Socket client) {
        activeSockets.add(client);
        Socket upstream = null;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            BufferedInputStream clientIn = new BufferedInputStream(client.getInputStream(), BUFFER_SIZE);
            OutputStream clientOut = client.getOutputStream();

            HeaderBlock req = readHeaderBlock(clientIn);
            if (req == null || req.startLine.isEmpty()) {
                return;
            }
            String[] parts = req.startLine.split(" ");
            if (parts.length < 2) {
                writeHttpError(clientOut, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            String httpVersion = parts.length >= 3 ? parts[2] : "HTTP/1.1";

            UpstreamSpec spec = upstreamRef.get();
            if ("CONNECT".equals(method)) {
                HostPort hp = parseConnectTarget(target);
                if (hp == null) {
                    writeHttpError(clientOut, 400, "Bad Request");
                    return;
                }
                try {
                    upstream = openTunnel(spec, hp.host, hp.port);
                } catch (ProxyAuthException authErr) {
                    recordFailure(RelayFailure.Kind.AUTH_FAILED, spec, authErr.getMessage());
                    logDiag("CONNECT auth failed upstream=" + spec.scheme + "://" + spec.host + ":" + spec.port
                            + " hasCreds=" + spec.hasCredentials() + " err=" + authErr.getMessage());
                    if (spec.hasCredentials()) {
                        // 已携带账号配置的凭据仍被上游拒绝，返回 502 避免 WebView 报 ERR_PROXY_AUTH_UNSUPPORTED
                        writeHttpError(clientOut, 502, "Bad Gateway");
                    } else {
                        writeProxyAuthRequired(clientOut);
                    }
                    return;
                } catch (IOException ioErr) {
                    recordFailure(RelayFailure.Kind.CONNECT_FAILED, spec, ioErr.getMessage());
                    logDiag("CONNECT failed upstream=" + spec.scheme + "://" + spec.host + ":" + spec.port
                            + " err=" + ioErr.getMessage());
                    writeHttpError(clientOut, 502, "Bad Gateway");
                    return;
                }
                lastFailureRef.set(null);
                activeSockets.add(upstream);
                client.setSoTimeout(0);
                upstream.setSoTimeout(0);
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                clientOut.flush();
                relayBidirectional(client, clientIn, clientOut, upstream);
            } else {
                handlePlainHttp(client, clientIn, clientOut, method, target, httpVersion, req.headers, spec);
            }
        } catch (IOException ignored) {
        } finally {
            if (upstream != null) {
                closeQuietly(upstream);
                activeSockets.remove(upstream);
            }
            closeQuietly(client);
            activeSockets.remove(client);
        }
    }

    private void handlePlainHttp(
            Socket client,
            BufferedInputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String httpVersion,
            List<String> headers,
            UpstreamSpec spec) throws IOException {
        Socket upstream = null;
        try {
            if (spec.scheme == Scheme.HTTP || spec.scheme == Scheme.HTTPS) {
                upstream = connectUpstreamProxySocket(spec);
                activeSockets.add(upstream);
                OutputStream upOut = upstream.getOutputStream();

                StringBuilder sb = new StringBuilder(512);
                sb.append(method).append(' ').append(target).append(' ').append(httpVersion).append("\r\n");
                boolean hasProxyAuth = false;
                for (String h : headers) {
                    String lower = h.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("proxy-connection:") || lower.startsWith("connection:")) {
                        continue;
                    }
                    if (lower.startsWith("proxy-authorization:")) {
                        hasProxyAuth = true;
                    }
                    sb.append(h).append("\r\n");
                }
                if (!hasProxyAuth && spec.hasCredentials()) {
                    sb.append("Proxy-Authorization: Basic ")
                            .append(encodeBasicAuth(spec.user, spec.pass)).append("\r\n");
                }
                sb.append("Proxy-Connection: close\r\n");
                sb.append("Connection: close\r\n\r\n");

                upOut.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                upOut.flush();
                client.setSoTimeout(0);
                upstream.setSoTimeout(0);
                relayBidirectional(client, clientIn, clientOut, upstream);
            } else {
                // SOCKS5 / SOCKS4 / DIRECT：解析目标主机与相对路径，建立直达目标的隧道后发送 origin-form HTTP 请求
                ParsedHttpTarget parsed = parsePlainHttpTarget(target, headers);
                if (parsed == null) {
                    writeHttpError(clientOut, 400, "Bad Request");
                    return;
                }
                try {
                    upstream = openTunnel(spec, parsed.host, parsed.port);
                } catch (ProxyAuthException authErr) {
                    recordFailure(RelayFailure.Kind.AUTH_FAILED, spec, authErr.getMessage());
                    logDiag("HTTP auth failed upstream=" + spec.scheme + "://" + spec.host + ":" + spec.port
                            + " hasCreds=" + spec.hasCredentials() + " err=" + authErr.getMessage());
                    if (spec.hasCredentials()) {
                        writeHttpError(clientOut, 502, "Bad Gateway");
                    } else {
                        writeProxyAuthRequired(clientOut);
                    }
                    return;
                } catch (IOException ioErr) {
                    recordFailure(RelayFailure.Kind.CONNECT_FAILED, spec, ioErr.getMessage());
                    logDiag("HTTP failed upstream=" + spec.scheme + "://" + spec.host + ":" + spec.port
                            + " err=" + ioErr.getMessage());
                    writeHttpError(clientOut, 502, "Bad Gateway");
                    return;
                }
                lastFailureRef.set(null);
                activeSockets.add(upstream);
                OutputStream upOut = upstream.getOutputStream();

                StringBuilder sb = new StringBuilder(512);
                sb.append(method).append(' ').append(parsed.originPath).append(' ').append(httpVersion).append("\r\n");
                boolean hasHost = false;
                for (String h : headers) {
                    String lower = h.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("proxy-connection:")
                            || lower.startsWith("proxy-authorization:")
                            || lower.startsWith("connection:")) {
                        continue;
                    }
                    if (lower.startsWith("host:")) hasHost = true;
                    sb.append(h).append("\r\n");
                }
                if (!hasHost) {
                    sb.append("Host: ").append(parsed.host);
                    if (parsed.port != 80) sb.append(':').append(parsed.port);
                    sb.append("\r\n");
                }
                sb.append("Connection: close\r\n\r\n");

                upOut.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                upOut.flush();
                client.setSoTimeout(0);
                upstream.setSoTimeout(0);
                relayBidirectional(client, clientIn, clientOut, upstream);
            }
        } finally {
            if (upstream != null) {
                closeQuietly(upstream);
                activeSockets.remove(upstream);
            }
        }
    }

    /** 通过指定上游代理建立通往 targetHost:targetPort 的 TCP 隧道。 */
    Socket openTunnel(UpstreamSpec spec, String targetHost, int targetPort) throws IOException {
        if (spec == null || spec.isDirect()) {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            return s;
        }
        switch (spec.scheme) {
            case HTTP:
            case HTTPS:
                return openHttpProxyTunnel(spec, targetHost, targetPort);
            case SOCKS5:
                return openSocks5Tunnel(spec, targetHost, targetPort);
            case SOCKS4:
                return openSocks4Tunnel(spec, targetHost, targetPort);
            default:
                throw new IOException("Unsupported proxy scheme: " + spec.scheme);
        }
    }

    private Socket connectUpstreamProxySocket(UpstreamSpec spec) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(spec.host, spec.port), CONNECT_TIMEOUT_MS);
        s.setTcpNoDelay(true);
        s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        if (spec.scheme == Scheme.HTTPS) {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(s, spec.host, spec.port, true);
            ssl.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            ssl.startHandshake();
            return ssl;
        }
        return s;
    }

    private Socket openHttpProxyTunnel(UpstreamSpec spec, String targetHost, int targetPort) throws IOException {
        Socket up = connectUpstreamProxySocket(spec);
        try {
            OutputStream out = up.getOutputStream();
            String authority = formatAuthority(targetHost, targetPort);
            StringBuilder sb = new StringBuilder(256);
            sb.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(authority).append("\r\n");
            if (spec.hasCredentials()) {
                sb.append("Proxy-Authorization: Basic ")
                        .append(encodeBasicAuth(spec.user, spec.pass)).append("\r\n");
            }
            sb.append("Proxy-Connection: Keep-Alive\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            // 直接从原始 InputStream 逐字节读响应头，避免 BufferedInputStream 预读吞掉目标服务端首包字节
            HeaderBlock resp = readHeaderBlock(up.getInputStream());
            if (resp == null || resp.startLine.isEmpty()) {
                throw new IOException("Empty response from HTTP proxy");
            }
            int code = parseStatusCode(resp.startLine);
            if (code == 407) {
                String authHdr = "";
                for (String h : resp.headers) {
                    if (h.toLowerCase(Locale.ROOT).startsWith("proxy-authenticate:")) {
                        authHdr = h.substring("proxy-authenticate:".length()).trim();
                        break;
                    }
                }
                throw new ProxyAuthException("Upstream HTTP proxy returned 407 (" + authHdr + ")");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("Upstream HTTP proxy CONNECT failed: " + resp.startLine);
            }
            return up;
        } catch (IOException e) {
            closeQuietly(up);
            throw e;
        }
    }

    private Socket openSocks5Tunnel(UpstreamSpec spec, String targetHost, int targetPort) throws IOException {
        Socket up = new Socket();
        up.connect(new InetSocketAddress(spec.host, spec.port), CONNECT_TIMEOUT_MS);
        up.setTcpNoDelay(true);
        up.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        try {
            InputStream in = up.getInputStream();
            OutputStream out = up.getOutputStream();

            // 1. 认证方法协商（RFC 1928）
            if (spec.hasCredentials()) {
                out.write(new byte[]{0x05, 0x02, 0x00, 0x02});
            } else {
                out.write(new byte[]{0x05, 0x01, 0x00});
            }
            out.flush();

            byte[] methodReply = readExact(in, 2);
            if (methodReply[0] != 0x05) {
                throw new IOException("Invalid SOCKS5 version: " + (methodReply[0] & 0xFF));
            }
            int chosenMethod = methodReply[1] & 0xFF;
            if (chosenMethod == 0xFF) {
                throw new ProxyAuthException("SOCKS5 proxy rejected auth methods");
            }
            if (chosenMethod == 0x02) {
                // 2. 用户名/密码认证（RFC 1929）
                if (!spec.hasCredentials()) {
                    throw new ProxyAuthException("SOCKS5 proxy requires credentials");
                }
                byte[] uBytes = spec.user.getBytes(StandardCharsets.UTF_8);
                byte[] pBytes = (spec.pass == null ? "" : spec.pass).getBytes(StandardCharsets.UTF_8);
                if (uBytes.length > 255 || pBytes.length > 255) {
                    throw new ProxyAuthException("SOCKS5 credentials exceed 255 bytes");
                }
                ByteArrayOutputStream auth = new ByteArrayOutputStream(3 + uBytes.length + pBytes.length);
                auth.write(0x01);
                auth.write(uBytes.length);
                auth.write(uBytes);
                auth.write(pBytes.length);
                auth.write(pBytes);
                out.write(auth.toByteArray());
                out.flush();

                byte[] authReply = readExact(in, 2);
                if (authReply[1] != 0x00) {
                    throw new ProxyAuthException("SOCKS5 authentication failed: status=" + (authReply[1] & 0xFF));
                }
            } else if (chosenMethod != 0x00) {
                throw new IOException("Unsupported SOCKS5 auth method: " + chosenMethod);
            }

            // 3. 发送 CONNECT 请求（优先远端解析域名 ATYP=0x03，避免本地 DNS 泄漏）
            ByteArrayOutputStream req = new ByteArrayOutputStream(64);
            req.write(0x05); // VER
            req.write(0x01); // CMD = CONNECT
            req.write(0x00); // RSV
            byte[] literalIp = tryParseLiteralIp(targetHost);
            if (literalIp != null && literalIp.length == 4) {
                req.write(0x01);
                req.write(literalIp);
            } else if (literalIp != null && literalIp.length == 16) {
                req.write(0x04);
                req.write(literalIp);
            } else {
                byte[] hostBytes = targetHost.getBytes(StandardCharsets.UTF_8);
                if (hostBytes.length > 255) {
                    throw new IOException("Target hostname too long for SOCKS5");
                }
                req.write(0x03);
                req.write(hostBytes.length);
                req.write(hostBytes);
            }
            req.write((targetPort >> 8) & 0xFF);
            req.write(targetPort & 0xFF);
            out.write(req.toByteArray());
            out.flush();

            // 4. 读取 CONNECT 响应
            byte[] header = readExact(in, 4);
            if (header[0] != 0x05) {
                throw new IOException("Invalid SOCKS5 reply version");
            }
            int rep = header[1] & 0xFF;
            if (rep != 0x00) {
                throw new IOException("SOCKS5 CONNECT failed: rep=" + rep);
            }
            int atyp = header[3] & 0xFF;
            if (atyp == 0x01) {
                readExact(in, 4 + 2);
            } else if (atyp == 0x04) {
                readExact(in, 16 + 2);
            } else if (atyp == 0x03) {
                int len = readExact(in, 1)[0] & 0xFF;
                readExact(in, len + 2);
            } else {
                throw new IOException("Unknown SOCKS5 ATYP: " + atyp);
            }
            return up;
        } catch (IOException e) {
            closeQuietly(up);
            throw e;
        }
    }

    private Socket openSocks4Tunnel(UpstreamSpec spec, String targetHost, int targetPort) throws IOException {
        Socket up = new Socket();
        up.connect(new InetSocketAddress(spec.host, spec.port), CONNECT_TIMEOUT_MS);
        up.setTcpNoDelay(true);
        up.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        try {
            InputStream in = up.getInputStream();
            OutputStream out = up.getOutputStream();

            ByteArrayOutputStream req = new ByteArrayOutputStream(64);
            req.write(0x04); // VN
            req.write(0x01); // CD = CONNECT
            req.write((targetPort >> 8) & 0xFF);
            req.write(targetPort & 0xFF);
            byte[] ipv4 = tryParseLiteralIp(targetHost);
            boolean useSocks4a = (ipv4 == null || ipv4.length != 4);
            if (!useSocks4a) {
                req.write(ipv4);
            } else {
                req.write(new byte[]{0x00, 0x00, 0x00, 0x01});
            }
            if (spec.user != null && !spec.user.isEmpty()) {
                req.write(spec.user.getBytes(StandardCharsets.UTF_8));
            }
            req.write(0x00);
            if (useSocks4a) {
                req.write(targetHost.getBytes(StandardCharsets.UTF_8));
                req.write(0x00);
            }
            out.write(req.toByteArray());
            out.flush();

            byte[] reply = readExact(in, 8);
            if ((reply[1] & 0xFF) != 0x5A) {
                throw new IOException("SOCKS4 CONNECT failed: status=" + (reply[1] & 0xFF));
            }
            return up;
        } catch (IOException e) {
            closeQuietly(up);
            throw e;
        }
    }

    private void relayBidirectional(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            Socket upstream) throws IOException {
        final InputStream upIn = upstream.getInputStream();
        final OutputStream upOut = upstream.getOutputStream();
        ExecutorService ex = this.executor;
        if (ex == null || ex.isShutdown()) return;

        Thread upToClient = new Thread(() -> {
            try {
                copyStream(upIn, clientOut);
                shutdownOutputQuietly(client);
            } catch (IOException ignored) {
                closeQuietly(client);
                closeQuietly(upstream);
            }
        }, "MuseProxyRelay-Down-" + THREAD_SEQ.getAndIncrement());
        upToClient.setDaemon(true);
        upToClient.start();

        try {
            copyStream(clientIn, upOut);
            shutdownOutputQuietly(upstream);
        } catch (IOException ignored) {
            closeQuietly(upstream);
            closeQuietly(client);
        }
        try {
            upToClient.join(5_000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[BUFFER_SIZE];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            out.flush();
        }
    }

    private static final class HeaderBlock {
        final String startLine;
        final List<String> headers;

        HeaderBlock(String startLine, List<String> headers) {
            this.startLine = startLine;
            this.headers = headers;
        }
    }

    private static HeaderBlock readHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
        String startLine = null;
        List<String> headers = new ArrayList<>();
        int totalBytes = 0;

        while (true) {
            lineBuf.reset();
            int prev = -1;
            int b;
            while ((b = in.read()) != -1) {
                totalBytes++;
                if (totalBytes > MAX_HEADER_BYTES) {
                    throw new IOException("HTTP header exceeds limit");
                }
                if (b == '\n') {
                    break;
                }
                lineBuf.write(b);
                prev = b;
            }
            if (b == -1 && lineBuf.size() == 0) {
                return startLine == null ? null : new HeaderBlock(startLine, headers);
            }
            byte[] raw = lineBuf.toByteArray();
            int len = raw.length;
            if (len > 0 && raw[len - 1] == '\r') len--;
            String line = new String(raw, 0, len, StandardCharsets.ISO_8859_1);
            if (startLine == null) {
                if (line.isEmpty()) continue;
                startLine = line;
            } else {
                if (line.isEmpty()) {
                    return new HeaderBlock(startLine, headers);
                }
                headers.add(line);
            }
            if (prev == -1 && b == -1) {
                return new HeaderBlock(startLine, headers);
            }
        }
    }

    private static final class HostPort {
        final String host;
        final int port;

        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    private static HostPort parseConnectTarget(String target) {
        if (target == null || target.isEmpty()) return null;
        try {
            if (target.startsWith("[")) {
                int close = target.indexOf(']');
                if (close <= 1) return null;
                String host = target.substring(1, close);
                String rest = target.substring(close + 1);
                int port = rest.startsWith(":") ? Integer.parseInt(rest.substring(1)) : 443;
                return (port > 0 && port <= 65535) ? new HostPort(host, port) : null;
            }
            int colon = target.lastIndexOf(':');
            if (colon <= 0) return new HostPort(target, 443);
            String host = target.substring(0, colon);
            int port = Integer.parseInt(target.substring(colon + 1));
            return (!host.isEmpty() && port > 0 && port <= 65535) ? new HostPort(host, port) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static final class ParsedHttpTarget {
        final String host;
        final int port;
        final String originPath;

        ParsedHttpTarget(String host, int port, String originPath) {
            this.host = host;
            this.port = port;
            this.originPath = originPath;
        }
    }

    private static ParsedHttpTarget parsePlainHttpTarget(String target, List<String> headers) {
        try {
            if (target.startsWith("http://") || target.startsWith("https://")) {
                URI uri = URI.create(target);
                String host = uri.getHost();
                if (host == null || host.isEmpty()) return null;
                int port = uri.getPort();
                if (port <= 0) port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
                String path = uri.getRawPath();
                if (path == null || path.isEmpty()) path = "/";
                if (uri.getRawQuery() != null) path = path + "?" + uri.getRawQuery();
                return new ParsedHttpTarget(host, port, path);
            }
            for (String h : headers) {
                if (h.toLowerCase(Locale.ROOT).startsWith("host:")) {
                    String val = h.substring(5).trim();
                    HostPort hp = parseConnectTarget(val.contains(":") ? val : (val + ":80"));
                    if (hp != null) return new ParsedHttpTarget(hp.host, hp.port, target);
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] tryParseLiteralIp(String host) {
        if (host == null || host.isEmpty()) return null;
        // 仅在看起来像字面量 IPv4 / IPv6 时解析，避免触发本地 DNS 查询
        boolean maybeIpv4 = true;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                maybeIpv4 = false;
                break;
            }
        }
        boolean maybeIpv6 = host.indexOf(':') >= 0;
        if (!maybeIpv4 && !maybeIpv6) return null;
        try {
            InetAddress addr = InetAddress.getByName(host);
            if (addr instanceof Inet4Address || addr instanceof Inet6Address) {
                return addr.getAddress();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static byte[] readExact(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("Unexpected EOF during proxy handshake");
            off += r;
        }
        return buf;
    }

    private static int parseStatusCode(String statusLine) {
        String[] parts = statusLine.split(" ");
        if (parts.length < 2) return -1;
        try {
            return Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String formatAuthority(String host, int port) {
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            return "[" + host + "]:" + port;
        }
        return host + ":" + port;
    }

    private static String encodeBasicAuth(String user, String pass) {
        String cred = (user == null ? "" : user) + ":" + (pass == null ? "" : pass);
        return Base64.getEncoder().encodeToString(cred.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeProxyAuthRequired(OutputStream out) {
        try {
            String resp = "HTTP/1.1 407 Proxy Authentication Required\r\n"
                    + "Proxy-Authenticate: Basic realm=\"MuseProxy\"\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static void writeHttpError(OutputStream out, int code, String reason) {
        try {
            String resp = "HTTP/1.1 " + code + " " + reason
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static void shutdownOutputQuietly(Socket s) {
        if (s == null) return;
        try {
            if (!s.isClosed() && !s.isOutputShutdown()) s.shutdownOutput();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    static final class ProxyAuthException extends IOException {
        ProxyAuthException(String message) {
            super(message);
        }
    }
}
