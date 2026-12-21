package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 本地转发代理测试：验证远程带账密 SOCKS5 / HTTP 隧道（Issue #5）、绝不直连回退与僵死连接重置（Issue #6）。 */
public class LocalProxyRelayTest {

    private LocalProxyRelay relay;

    @After
    public void tearDown() {
        if (relay != null) {
            relay.stop();
            relay = null;
        }
    }

    @Test
    public void upstreamSpec_parsesAllSchemesAndSpecialPasswords() {
        LocalProxyRelay.UpstreamSpec direct = LocalProxyRelay.UpstreamSpec.parse("");
        assertNotNull(direct);
        assertTrue(direct.isDirect());

        LocalProxyRelay.UpstreamSpec s5 = LocalProxyRelay.UpstreamSpec.parse(
                "socks5://alice:p@ss:123@10.0.0.1:1080");
        assertNotNull(s5);
        assertEquals(LocalProxyRelay.Scheme.SOCKS5, s5.scheme);
        assertEquals("10.0.0.1", s5.host);
        assertEquals(1080, s5.port);
        assertEquals("alice", s5.user);
        assertEquals("p@ss:123", s5.pass);

        LocalProxyRelay.UpstreamSpec http = LocalProxyRelay.UpstreamSpec.parse("127.0.0.1:7890");
        assertNotNull(http);
        assertEquals(LocalProxyRelay.Scheme.HTTP, http.scheme);
        assertEquals("127.0.0.1", http.host);
        assertEquals(7890, http.port);
        assertFalse(http.hasCredentials());

        LocalProxyRelay.UpstreamSpec ipv6 = LocalProxyRelay.UpstreamSpec.parse("socks5://[::1]:1080");
        assertNotNull(ipv6);
        assertEquals("::1", ipv6.host);
        assertEquals(1080, ipv6.port);

        assertNull(LocalProxyRelay.UpstreamSpec.parse("ftp://1.2.3.4:21"));
        assertNull(LocalProxyRelay.UpstreamSpec.parse("socks5://no-port"));
    }

    @Test
    public void proxyHelper_sanitizeAndParseCredentialsHandleAtInPassword() {
        String raw = "socks5://alice:p@ss@proxy.example.com:1080";
        assertEquals("socks5://proxy.example.com:1080", ProxyHelper.sanitizeForLog(raw));
        String[] creds = ProxyHelper.parseCredentials(raw);
        assertNotNull(creds);
        assertEquals("alice", creds[0]);
        assertEquals("p@ss", creds[1]);
        assertEquals("(direct)", ProxyHelper.sanitizeForLog(""));
        assertNull(ProxyHelper.parseCredentials("http://127.0.0.1:7890"));
    }

    @Test
    public void connectTunnel_viaAuthenticatedSocks5_usesRemoteDomainAndRelaysBidirectionally() throws Exception {
        // 1. 启动回声目标服务
        try (ServerSocket echoServer = new ServerSocket(0)) {
            int echoPort = echoServer.getLocalPort();
            startEchoOnce(echoServer);

            // 2. 启动要求 RFC 1929 账密认证的本地模拟 SOCKS5 代理（把域名目标转发到 echoServer）
            AtomicReference<String> seenUser = new AtomicReference<>();
            AtomicReference<String> seenPass = new AtomicReference<>();
            AtomicReference<String> seenHost = new AtomicReference<>();
            try (ServerSocket socksServer = new ServerSocket(0)) {
                int socksPort = socksServer.getLocalPort();
                startMockSocks5Server(socksServer, "demo", "s3cr3t@1", echoPort, seenUser, seenPass, seenHost);

                // 3. 启动 LocalProxyRelay 并指向带账密 SOCKS5
                relay = new LocalProxyRelay();
                assertTrue(relay.start());
                assertTrue(relay.setUpstream("socks5://demo:s3cr3t@1@127.0.0.1:" + socksPort));

                // 4. 客户端按 WebView 方式向 LocalProxyRelay 发 HTTP CONNECT
                try (Socket client = new Socket("127.0.0.1", relay.getPort())) {
                    client.setSoTimeout(5000);
                    OutputStream out = client.getOutputStream();
                    InputStream in = client.getInputStream();
                    out.write(("CONNECT muse.test:" + echoPort + " HTTP/1.1\r\n"
                            + "Host: muse.test:" + echoPort + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();

                    String status = readLine(in);
                    assertTrue("Expected 200 Connection Established, got: " + status,
                            status != null && status.contains("200"));
                    // 消费空行
                    assertEquals("", readLine(in));

                    byte[] payload = "hello-muse-socks5".getBytes(StandardCharsets.UTF_8);
                    out.write(payload);
                    out.flush();
                    client.shutdownOutput();

                    byte[] echoed = readAll(in);
                    assertEquals("hello-muse-socks5", new String(echoed, StandardCharsets.UTF_8));
                }

                assertEquals("demo", seenUser.get());
                assertEquals("s3cr3t@1", seenPass.get());
                assertEquals("muse.test", seenHost.get());
            }
        }
    }

    @Test
    public void connectTunnel_viaSocks5WrongPassword_returns407WithoutDirectFallback() throws Exception {
        AtomicBoolean directTouched = new AtomicBoolean(false);
        try (ServerSocket echoServer = new ServerSocket(0);
             ServerSocket socksServer = new ServerSocket(0)) {
            int echoPort = echoServer.getLocalPort();
            int socksPort = socksServer.getLocalPort();

            Thread directWatcher = new Thread(() -> {
                try (Socket s = echoServer.accept()) {
                    directTouched.set(true);
                } catch (IOException ignored) {
                }
            });
            directWatcher.setDaemon(true);
            directWatcher.start();

            startMockSocks5Server(socksServer, "demo", "correct-pass", echoPort,
                    new AtomicReference<>(), new AtomicReference<>(), new AtomicReference<>());

            relay = new LocalProxyRelay();
            assertTrue(relay.start());
            assertTrue(relay.setUpstream("socks5://demo:wrong-pass@127.0.0.1:" + socksPort));

            try (Socket client = new Socket("127.0.0.1", relay.getPort())) {
                client.setSoTimeout(5000);
                OutputStream out = client.getOutputStream();
                out.write(("CONNECT 127.0.0.1:" + echoPort + " HTTP/1.1\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String status = readLine(client.getInputStream());
                assertTrue("Expected 502 when supplied SOCKS5 credentials are rejected, got: " + status,
                        status != null && status.contains("502"));
            }
            assertFalse("Proxy auth failure must never fall back to direct", directTouched.get());
        }
    }

    @Test
    public void connectTunnel_viaAuthenticatedHttpProxy_injectsBasicAuthHeader() throws Exception {
        String expectedAuth = "Basic " + Base64.getEncoder()
                .encodeToString("u1:p1".getBytes(StandardCharsets.UTF_8));
        AtomicReference<String> seenAuth = new AtomicReference<>();

        try (ServerSocket echoServer = new ServerSocket(0);
             ServerSocket httpProxy = new ServerSocket(0)) {
            int echoPort = echoServer.getLocalPort();
            startEchoOnce(echoServer);

            Thread proxyThread = new Thread(() -> {
                try (Socket s = httpProxy.accept()) {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                    String reqLine = br.readLine();
                    assertNotNull(reqLine);
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase().startsWith("proxy-authorization:")) {
                            seenAuth.set(line.substring("proxy-authorization:".length()).trim());
                        }
                    }
                    if (!expectedAuth.equals(seenAuth.get())) {
                        s.getOutputStream().write("HTTP/1.1 407 Proxy Auth Required\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                        return;
                    }
                    try (Socket target = new Socket("127.0.0.1", echoPort)) {
                        s.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                        s.getOutputStream().flush();
                        pipeOnce(s, target);
                    }
                } catch (IOException ignored) {
                }
            });
            proxyThread.setDaemon(true);
            proxyThread.start();

            relay = new LocalProxyRelay();
            assertTrue(relay.start());
            assertTrue(relay.setUpstream("http://u1:p1@127.0.0.1:" + httpProxy.getLocalPort()));

            try (Socket client = new Socket("127.0.0.1", relay.getPort())) {
                client.setSoTimeout(5000);
                OutputStream out = client.getOutputStream();
                out.write(("CONNECT 127.0.0.1:" + echoPort + " HTTP/1.1\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String status = readLine(client.getInputStream());
                assertTrue(status != null && status.contains("200"));
                assertEquals("", readLine(client.getInputStream()));

                out.write("ping-http-proxy".getBytes(StandardCharsets.UTF_8));
                out.flush();
                client.shutdownOutput();
                assertEquals("ping-http-proxy",
                        new String(readAll(client.getInputStream()), StandardCharsets.UTF_8));
            }
            assertEquals(expectedAuth, seenAuth.get());
        }
    }

    @Test
    public void resetConnections_immediatelyTearsDownStalledTunnel() throws Exception {
        CountDownLatch accepted = new CountDownLatch(1);
        try (ServerSocket silentServer = new ServerSocket(0)) {
            int port = silentServer.getLocalPort();
            Thread holdThread = new Thread(() -> {
                try (Socket s = silentServer.accept()) {
                    accepted.countDown();
                    // 模拟网络切 5G/VPN 后远端静默挂死不再回包
                    s.getInputStream().read();
                } catch (IOException ignored) {
                }
            });
            holdThread.setDaemon(true);
            holdThread.start();

            relay = new LocalProxyRelay();
            assertTrue(relay.start());
            assertTrue(relay.setUpstream(""));

            try (Socket client = new Socket("127.0.0.1", relay.getPort())) {
                client.setSoTimeout(3000);
                OutputStream out = client.getOutputStream();
                out.write(("CONNECT 127.0.0.1:" + port + " HTTP/1.1\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String status = readLine(client.getInputStream());
                assertTrue(status != null && status.contains("200"));
                assertEquals("", readLine(client.getInputStream()));
                assertTrue(accepted.await(2, TimeUnit.SECONDS));

                // 触发连接重置：客户端阻塞读应立即收到 EOF 或断开异常而非超时卡死
                relay.resetConnections();
                int r;
                try {
                    r = client.getInputStream().read();
                } catch (IOException expected) {
                    r = -1;
                }
                assertEquals(-1, r);
            }
        }
    }

    private static void startEchoOnce(ServerSocket server) {
        Thread t = new Thread(() -> {
            try (Socket s = server.accept()) {
                byte[] data = readAll(s.getInputStream());
                s.getOutputStream().write(data);
                s.getOutputStream().flush();
            } catch (IOException ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static void startMockSocks5Server(
            ServerSocket server,
            String expectUser,
            String expectPass,
            int forwardPort,
            AtomicReference<String> seenUser,
            AtomicReference<String> seenPass,
            AtomicReference<String> seenHost) {
        Thread t = new Thread(() -> {
            try (Socket s = server.accept()) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                int ver = in.read();
                int nMethods = in.read();
                byte[] methods = readExact(in, nMethods);
                boolean supportsUserPass = false;
                for (byte m : methods) {
                    if ((m & 0xFF) == 0x02) supportsUserPass = true;
                }
                if (ver != 0x05 || !supportsUserPass) {
                    out.write(new byte[]{0x05, (byte) 0xFF});
                    out.flush();
                    return;
                }
                out.write(new byte[]{0x05, 0x02});
                out.flush();

                // RFC 1929
                int authVer = in.read();
                int uLen = in.read();
                String u = new String(readExact(in, uLen), StandardCharsets.UTF_8);
                int pLen = in.read();
                String p = new String(readExact(in, pLen), StandardCharsets.UTF_8);
                seenUser.set(u);
                seenPass.set(p);
                if (authVer != 0x01 || !expectUser.equals(u) || !expectPass.equals(p)) {
                    out.write(new byte[]{0x01, 0x01});
                    out.flush();
                    return;
                }
                out.write(new byte[]{0x01, 0x00});
                out.flush();

                // CONNECT request
                byte[] reqHead = readExact(in, 4);
                int atyp = reqHead[3] & 0xFF;
                if (atyp == 0x03) {
                    int hLen = in.read();
                    seenHost.set(new String(readExact(in, hLen), StandardCharsets.UTF_8));
                } else if (atyp == 0x01) {
                    readExact(in, 4);
                    seenHost.set("ipv4");
                }
                readExact(in, 2); // port

                try (Socket target = new Socket()) {
                    target.connect(new InetSocketAddress("127.0.0.1", forwardPort), 3000);
                    out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0});
                    out.flush();
                    pipeOnce(s, target);
                }
            } catch (IOException ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static void pipeOnce(Socket a, Socket b) throws IOException {
        Thread t = new Thread(() -> {
            try {
                byte[] buf = new byte[4096];
                int n;
                while ((n = b.getInputStream().read(buf)) != -1) {
                    a.getOutputStream().write(buf, 0, n);
                    a.getOutputStream().flush();
                }
                a.shutdownOutput();
            } catch (IOException ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = a.getInputStream().read(buf)) != -1) {
                b.getOutputStream().write(buf, 0, n);
                b.getOutputStream().flush();
            }
            b.shutdownOutput();
        } catch (IOException ignored) {
        }
        try {
            t.join(3000);
        } catch (InterruptedException ignored) {
        }
    }

    private static byte[] readExact(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("EOF");
            off += r;
        }
        return b;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    @Test
    public void relayFailure_recordsAuthAndConnectErrorsAndClearsOnUpstreamChange() throws Exception {
        // 1. 模拟始终返回 407 的已过期上游 HTTP 代理
        try (ServerSocket authFailProxy = new ServerSocket(0)) {
            int p407 = authFailProxy.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = authFailProxy.accept()) {
                    s.setSoTimeout(3000);
                    InputStream in = s.getInputStream();
                    String line;
                    while ((line = readLine(in)) != null && !line.isEmpty()) {
                        // consume headers
                    }
                    OutputStream out = s.getOutputStream();
                    out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"proxy\"\r\nContent-Length: 0\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } catch (IOException ignored) {
                }
            });
            t.setDaemon(true);
            t.start();

            relay = new LocalProxyRelay();
            assertTrue(relay.start());
            assertTrue(relay.setUpstream("http://expired:pass@127.0.0.1:" + p407));

            try (Socket client = new Socket("127.0.0.1", relay.getPort())) {
                client.setSoTimeout(5000);
                client.getOutputStream().write("CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                client.getOutputStream().flush();
                String resp = readLine(client.getInputStream());
                assertTrue("Expected 502 on expired credentials, got: " + resp,
                        resp != null && resp.contains("502"));
            }

            LocalProxyRelay.RelayFailure f = relay.getLastFailure(10_000L);
            assertNotNull(f);
            assertEquals(LocalProxyRelay.RelayFailure.Kind.AUTH_FAILED, f.kind);
            assertEquals("127.0.0.1:" + p407, f.upstreamDisplay);

            // 切换上游后自动清除旧失败状态
            assertTrue(relay.setUpstream(""));
            assertNull(relay.getLastFailure(10_000L));
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
