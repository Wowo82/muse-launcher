package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** MihomoController：JSON 字段解析、/version 判定、假 controller 实测（含 secret / 401 / 原版 Clash）。 */
public class MihomoControllerTest {

    private static final String VERSION_META = "{\"meta\":true,\"version\":\"v1.19.0\"}";
    private static final String VERSION_PREMIUM = "{\"premium\":true,\"version\":\"2023.08.17\"}";

    @Test
    public void extractIntMatchesExactKey() {
        String json = "{\"port\":7891,\"socks-port\":7892,\"mixed-port\":7890,\"redir-port\":0}";
        assertEquals(7890, MihomoController.extractInt(json, "mixed-port"));
        assertEquals(7891, MihomoController.extractInt(json, "port"));
        assertEquals(7892, MihomoController.extractInt(json, "socks-port"));
        assertEquals(0, MihomoController.extractInt(json, "redir-port"));
        assertEquals(0, MihomoController.extractInt(json, "tproxy-port"));
        assertEquals(0, MihomoController.extractInt(null, "port"));
    }

    @Test
    public void extractIntRejectsOutOfRange() {
        assertEquals(0, MihomoController.extractInt("{\"port\":70000}", "port"));
        assertEquals(0, MihomoController.extractInt("{\"port\":99999999999}", "port"));
    }

    @Test
    public void isMetaNeedsMetaTrue() {
        assertTrue(MihomoController.isMeta(VERSION_META));
        assertTrue(MihomoController.isMeta("{\"meta\": true, \"version\": \"alpha-1\"}"));
        assertFalse(MihomoController.isMeta(VERSION_PREMIUM));
        assertFalse(MihomoController.isMeta("{\"meta\":false}"));
        assertFalse(MihomoController.isMeta(null));
    }

    @Test
    public void proxyUrlPrefersMixedThenHttpThenSocks() {
        assertEquals("http://127.0.0.1:7890",
                new MihomoController.Info("v", 7890, 7891, 7892).proxyUrl());
        assertEquals("http://127.0.0.1:7891",
                new MihomoController.Info("v", 0, 7891, 7892).proxyUrl());
        assertEquals("socks5://127.0.0.1:7892",
                new MihomoController.Info("v", 0, 0, 7892).proxyUrl());
        assertNull(new MihomoController.Info("v", 0, 0, 0).proxyUrl());
    }

    @Test
    public void parseResponseOnlyAccepts200() {
        assertEquals("{}", MihomoController.parseResponse(
                "HTTP/1.0 200 OK\r\nContent-Type: application/json\r\n\r\n{}".getBytes()));
        assertNull(MihomoController.parseResponse(
                "HTTP/1.0 401 Unauthorized\r\n\r\n{\"message\":\"Unauthorized\"}".getBytes()));
        assertNull(MihomoController.parseResponse(new byte[0]));
        assertNull(MihomoController.parseResponse("garbage".getBytes()));
    }

    @Test
    public void queryAgainstFakeMihomo() throws Exception {
        try (FakeController c = new FakeController(VERSION_META,
                "{\"port\":0,\"socks-port\":0,\"mixed-port\":7890,\"allow-lan\":false}", null)) {
            MihomoController.Info info = MihomoController.query("127.0.0.1", c.port(), null);
            assertNotNull(info);
            assertEquals("v1.19.0", info.version);
            assertEquals("http://127.0.0.1:7890", info.proxyUrl());
        }
    }

    @Test
    public void queryWithSecret() throws Exception {
        try (FakeController c = new FakeController(VERSION_META,
                "{\"mixed-port\":7893}", "s3cret")) {
            assertNull(MihomoController.query("127.0.0.1", c.port(), null));
            assertNull(MihomoController.query("127.0.0.1", c.port(), "wrong"));
            MihomoController.Info info = MihomoController.query("127.0.0.1", c.port(), "s3cret");
            assertNotNull(info);
            assertEquals(7893, info.chosenPort());
        }
    }

    @Test
    public void queryRejectsPlainClash() throws Exception {
        try (FakeController c = new FakeController(VERSION_PREMIUM, "{\"mixed-port\":7890}", null)) {
            assertNull(MihomoController.query("127.0.0.1", c.port(), null));
        }
    }

    @Test
    public void queryRejectsMetaWithoutInbound() throws Exception {
        try (FakeController c = new FakeController(VERSION_META,
                "{\"port\":0,\"socks-port\":0,\"mixed-port\":0}", null)) {
            assertNull(MihomoController.query("127.0.0.1", c.port(), null));
        }
    }

    @Test
    public void queryClosedPortReturnsNull() throws Exception {
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        assertNull(MihomoController.query("127.0.0.1", port, null));
    }

    /** 极简假 controller：/version、/configs，可选 Bearer secret。 */
    private static final class FakeController implements AutoCloseable {
        private final ServerSocket server;
        private final Thread thread;
        private volatile boolean running = true;

        FakeController(String version, String configs, String secret) throws Exception {
            server = new ServerSocket(0);
            thread = new Thread(() -> {
                while (running) {
                    try (Socket s = server.accept()) {
                        // 读到请求头结束为止：一次 read 可能只拿到半个请求（慢机器上偶发）
                        s.setSoTimeout(3000);
                        InputStream in = s.getInputStream();
                        StringBuilder sbReq = new StringBuilder();
                        byte[] buf = new byte[1024];
                        int n;
                        while (!sbReq.toString().contains("\r\n\r\n") && (n = in.read(buf)) > 0) {
                            sbReq.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        }
                        String req = sbReq.toString();
                        if (req.isEmpty()) continue;
                        boolean authed = secret == null
                                || req.contains("Authorization: Bearer " + secret + "\r\n");
                        String body;
                        int code = 200;
                        if (!authed) {
                            code = 401;
                            body = "{\"message\":\"Unauthorized\"}";
                        } else if (req.startsWith("GET /version ")) {
                            body = version;
                        } else if (req.startsWith("GET /configs ")) {
                            body = configs;
                        } else {
                            code = 404;
                            body = "{}";
                        }
                        OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.0 " + code + " X\r\nContent-Type: application/json\r\n\r\n"
                                + body).getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } catch (Exception ignored) {
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            running = false;
            server.close();
        }
    }
}
