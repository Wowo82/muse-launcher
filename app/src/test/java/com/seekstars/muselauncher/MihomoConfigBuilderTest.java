package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 内置内核：配置生成、端口分配、账号字段序列化。 */
public class MihomoConfigBuilderTest {

    private static Account core(long id, String node, String proxy) {
        Account a = new Account(id, "A" + id);
        a.coreNode = node;
        a.proxy = proxy;
        return a;
    }

    @Test
    public void portOfOnlyAcceptsLoopbackHttp() {
        assertEquals(20001, MihomoConfigBuilder.portOf("http://127.0.0.1:20001"));
        assertEquals(20001, MihomoConfigBuilder.portOf(" http://127.0.0.1:20001/ "));
        assertEquals(0, MihomoConfigBuilder.portOf("socks5://127.0.0.1:20001"));
        assertEquals(0, MihomoConfigBuilder.portOf("http://10.0.0.1:20001"));
        assertEquals(0, MihomoConfigBuilder.portOf("http://u:p@127.0.0.1:20001"));
        assertEquals(0, MihomoConfigBuilder.portOf(""));
        assertEquals(0, MihomoConfigBuilder.portOf(null));
    }

    @Test
    public void assignPortsKeepsValidAndFixesConflicts() {
        Account keep = core(1, "", "http://127.0.0.1:20005");
        Account fresh = core(2, "", "");
        Account dup = core(3, "x", "http://127.0.0.1:20005");
        Account outOfRange = core(4, "", "http://127.0.0.1:7890");
        Account plain = core(5, null, "http://1.2.3.4:8080");
        List<Account> list = new ArrayList<>(Arrays.asList(keep, fresh, dup, outOfRange, plain));

        assertTrue(MihomoConfigBuilder.assignPorts(list));
        assertEquals("http://127.0.0.1:20005", keep.proxy);
        assertEquals("http://127.0.0.1:20001", fresh.proxy);
        assertEquals("http://127.0.0.1:20002", dup.proxy);
        assertEquals("http://127.0.0.1:20003", outOfRange.proxy);
        assertEquals("http://1.2.3.4:8080", plain.proxy); // 非内核账号不动
        // 再跑一次应当稳定
        assertFalse(MihomoConfigBuilder.assignPorts(list));
    }

    @Test
    public void entriesSkipNonCoreAndInvalidPorts() {
        List<Account> list = Arrays.asList(
                core(1, "", "http://127.0.0.1:20001"),
                core(2, null, "http://127.0.0.1:20002"),
                core(3, "n", ""));
        List<MihomoConfigBuilder.Entry> e = MihomoConfigBuilder.entriesFor(list);
        assertEquals(1, e.size());
        assertEquals("acc_1", e.get(0).group);
        assertEquals(20001, e.get(0).port);
    }

    @Test
    public void buildAutoAndPinnedGroups() {
        List<MihomoConfigBuilder.Entry> entries = Arrays.asList(
                new MihomoConfigBuilder.Entry("acc_1", 20001, ""),
                new MihomoConfigBuilder.Entry("acc_2", 20002, "HK | 01 (IPLC)"));
        String y = MihomoConfigBuilder.build("https://example.com/sub?token=a\"b", 19090, "s3c", entries);

        assertTrue(y.contains("external-controller: 127.0.0.1:19090\n"));
        assertTrue(y.contains("secret: \"s3c\"\n"));
        assertTrue(y.contains("    url: \"https://example.com/sub?token=a\\\"b\"\n"));
        assertTrue(y.contains("  - name: acc_1\n    type: url-test\n"));
        assertTrue(y.contains("    lazy: false\n    proxies:\n      - REJECT\n    use:\n      - s1\n"));
        assertTrue(y.contains("  - name: acc_2\n    type: select\n    filter: \"^HK \\\\| 01 \\\\(IPLC\\\\)$\"\n    proxies:\n      - REJECT\n"));
        assertTrue(y.contains("    port: 20002\n    proxy: acc_2\n"));
        assertTrue(y.contains("    listen: 127.0.0.1\n"));
        assertTrue(y.contains("default-nameserver:"));
        assertTrue(y.endsWith("rules:\n  - MATCH,DIRECT\n"));
    }

    @Test
    public void buildWithoutSubscriptionHasNoGroups() {
        List<MihomoConfigBuilder.Entry> entries = Arrays.asList(
                new MihomoConfigBuilder.Entry("acc_1", 20001, ""));
        String y = MihomoConfigBuilder.build("  ", 19090, "k", entries);
        assertFalse(y.contains("proxy-providers"));
        assertTrue(y.contains("proxy-groups: []\n"));
        assertTrue(y.contains("listeners: []\n"));
    }

    @Test
    public void escapes() {
        assertEquals("\"a\\\\b\\\"c\\nd\"", MihomoConfigBuilder.yamlQuote("a\\b\"c\nd"));
        assertEquals("\\[A\\]\\.\\*\\+\\?\\(\\)\\|\\{\\}\\^\\$\\\\",
                MihomoConfigBuilder.regexEscape("[A].*+?()|{}^$\\"));
        assertEquals("日本 01", MihomoConfigBuilder.regexEscape("日本 01"));
    }

    @Test
    public void parseProviderNodes() {
        String json = "{\"name\":\"sub\",\"proxies\":[{\"name\":\"HK 01\",\"type\":\"Vmess\"},"
                + "{\"name\":\"日本 02\",\"type\":\"Trojan\"},{\"name\":\"HK 01\"},{\"type\":\"x\"}],"
                + "\"vehicleType\":\"HTTP\"}";
        List<String> n = MihomoController.parseProviderNodes(json);
        assertNotNull(n);
        assertEquals(Arrays.asList("HK 01", "日本 02"), n);
        assertEquals(0, MihomoController.parseProviderNodes("{\"name\":\"sub\"}").size());
        assertNull(MihomoController.parseProviderNodes("not json"));
    }

    @Test
    public void everyGroupFailsClosedWithRejectFirst() {
        List<MihomoConfigBuilder.Entry> entries = Arrays.asList(
                new MihomoConfigBuilder.Entry("acc_1", 20001, ""),
                new MihomoConfigBuilder.Entry("acc_2", 20002, "n"));
        String y = MihomoConfigBuilder.build("https://s", 19090, "k", entries, "http://127.0.0.1:1/");
        int groups = y.split("    proxies:\\n      - REJECT\\n    use:\\n", -1).length - 1;
        assertEquals(2, groups);
        assertTrue(y.contains("url: \"http://127.0.0.1:1/\""));
        assertFalse(y.contains("gstatic"));
    }

    @Test
    public void parseNodeDelays() {
        String json = "{\"proxies\":[{\"name\":\"a\",\"history\":[{\"delay\":50},{\"delay\":120}]},"
                + "{\"name\":\"b\",\"history\":[{\"delay\":0}]},{\"name\":\"c\"},{\"name\":\"a\"}]}";
        List<MihomoController.Node> n = MihomoController.parseProviderNodeInfo(json);
        assertEquals(3, n.size());
        assertEquals(120, n.get(0).delayMs);
        assertEquals(0, n.get(1).delayMs);
        assertEquals("c", n.get(2).name);
        assertEquals(0, n.get(2).delayMs);
    }

    @Test
    public void accountCodecRoundTripsCoreNode() {
        Account a = core(1, "HK 01", "http://127.0.0.1:20001");
        Account auto = core(2, "", "http://127.0.0.1:20002");
        Account plain = core(3, null, "http://1.2.3.4:8080");
        String json = AccountJsonCodec.toJson(Arrays.asList(a, auto, plain));
        List<Account> back = AccountJsonCodec.fromJsonOrNull(json);
        assertNotNull(back);
        assertEquals("HK 01", back.get(0).coreNode);
        assertEquals("", back.get(1).coreNode);
        assertNull(back.get(2).coreNode);
        // 老数据（没有 core_node 字段）应读成未启用
        List<Account> old = AccountJsonCodec.fromJsonOrNull("[{\"id\":9,\"name\":\"x\",\"proxy\":\"\"}]");
        assertNull(old.get(0).coreNode);
    }

    @Test
    public void logMasksSubscriptionUrls() {
        String raw = "level=error msg=\"Get \\\"https://sub.example.com/api/v1/client/subscribe?token=SECRET123\\\": EOF\"\n"
                + "http://127.0.0.1:31091/bad and https://a.b/";
        String m = MihomoLog.maskUrls(raw);
        assertFalse(m.contains("SECRET123"));
        assertFalse(m.contains("/api/v1"));
        assertTrue(m.contains("https://sub.example.com/***"));
        assertTrue(m.contains("http://127.0.0.1:31091/***"));
        assertTrue(m.contains("https://a.b/***"));
        assertEquals("", MihomoLog.maskUrls(null));
        assertEquals("no urls here", MihomoLog.maskUrls("no urls here"));
    }

    @Test
    public void logTailStartsOnLineBoundary() {
        assertEquals("abc", MihomoLog.tail("abc", 10));
        assertEquals("line3\nline4", MihomoLog.tail("line1\nline2\nline3\nline4", 14));
        assertEquals("", MihomoLog.tail(null, 5));
    }

    @Test
    public void nodeCacheRoundTrip() {
        List<MihomoController.Node> nodes = Arrays.asList(
                new MihomoController.Node("HK | 01", 120), new MihomoController.Node("日本 \"02\"", 0));
        MihomoNodeCache back = MihomoNodeCache.fromJson(new MihomoNodeCache(12345L, nodes).toJson());
        assertEquals(12345L, back.updatedAt);
        assertEquals(2, back.nodes.size());
        assertEquals("HK | 01", back.nodes.get(0).name);
        assertEquals(120, back.nodes.get(0).delayMs);
        assertEquals("日本 \"02\"", back.nodes.get(1).name);
        assertEquals(0, MihomoNodeCache.fromJson("").nodes.size());
        assertEquals(0, MihomoNodeCache.fromJson("garbage").nodes.size());
        assertEquals(0L, MihomoNodeCache.fromJson(null).updatedAt);
    }

    @Test
    public void multipleSubscriptionsBecomeSeparateProviders() {
        List<MihomoSub> subs = Arrays.asList(
                new MihomoSub("s1", "A", "https://a.example/sub"),
                new MihomoSub("s2", "B", "https://b.example/sub"));
        List<MihomoConfigBuilder.Entry> entries = Arrays.asList(
                new MihomoConfigBuilder.Entry("acc_1", 20001, ""),
                new MihomoConfigBuilder.Entry("acc_2", 20002, "@s2:"),
                new MihomoConfigBuilder.Entry("acc_3", 20003, "@s2:HK 01"),
                new MihomoConfigBuilder.Entry("acc_4", 20004, "HK 01"),
                new MihomoConfigBuilder.Entry("acc_5", 20005, "@s9:gone"));
        String y = MihomoConfigBuilder.build(subs, 19090, "k", entries, null);

        assertTrue(y.contains("proxy-providers:\n  s1:\n    type: http\n    url: \"https://a.example/sub\"\n    path: ./providers/s1.yaml\n"));
        assertTrue(y.contains("  s2:\n    type: http\n    url: \"https://b.example/sub\"\n    path: ./providers/s2.yaml\n"));
        // 自动 + 全部订阅
        assertTrue(y.contains("  - name: acc_1\n    type: url-test\n"));
        assertTrue(y.contains("    use:\n      - s1\n      - s2\n  - name: acc_2\n"));
        // 自动 + 仅 s2
        assertTrue(y.contains("  - name: acc_2\n    type: url-test\n"));
        assertTrue(y.contains("    use:\n      - s2\n  - name: acc_3\n"));
        // 固定节点：限定在 s2，过滤只用节点名（不带 @s2:）
        assertTrue(y.contains("  - name: acc_3\n    type: select\n    filter: \"^HK 01$\"\n    proxies:\n      - REJECT\n    use:\n      - s2\n"));
        // 旧版本只存节点名：跨全部订阅按名字匹配
        assertTrue(y.contains("  - name: acc_4\n    type: select\n    filter: \"^HK 01$\"\n    proxies:\n      - REJECT\n    use:\n      - s1\n      - s2\n"));
        // 引用了已删除的订阅：只剩 REJECT，失败即断网
        assertTrue(y.contains("  - name: acc_5\n    type: select\n    proxies:\n      - REJECT\nlisteners:\n"));
    }

    @Test
    public void invalidOrEmptySubscriptionsAreSkipped() {
        List<MihomoSub> subs = Arrays.asList(
                new MihomoSub("bad id", "", "https://x/y"),
                new MihomoSub("s2", "", "   "));
        String y = MihomoConfigBuilder.build(subs, 19090, "k",
                Arrays.asList(new MihomoConfigBuilder.Entry("acc_1", 20001, "")), null);
        assertFalse(y.contains("proxy-providers"));
        assertTrue(y.contains("proxy-groups: []\n"));
    }

    @Test
    public void nodeRefParseAndEncode() {
        assertNull(MihomoNodeRef.parse("").subId);
        assertFalse(MihomoNodeRef.parse("").pinned());
        assertEquals("s2", MihomoNodeRef.parse("@s2:").subId);
        assertFalse(MihomoNodeRef.parse("@s2:").pinned());
        MihomoNodeRef r = MihomoNodeRef.parse("@s2:HK: 01 | 日本");
        assertEquals("s2", r.subId);
        assertEquals("HK: 01 | 日本", r.name);
        assertTrue(r.pinned());
        MihomoNodeRef legacy = MihomoNodeRef.parse("HK 01");
        assertNull(legacy.subId);
        assertEquals("HK 01", legacy.name);
        assertNull(MihomoNodeRef.parse("@bad name:x").subId); // 不合法的订阅 id 当作旧式节点名
        assertEquals("@s3:n", MihomoNodeRef.encode("s3", "n"));
        assertEquals("@s3:", MihomoNodeRef.encode("s3", null));
        assertEquals("n:1", MihomoNodeRef.parse(MihomoNodeRef.encode("s3", "n:1")).name);
    }

    @Test
    public void subscriptionJsonRoundTrip() {
        List<MihomoSub> subs = Arrays.asList(
                new MihomoSub("s1", "机场 A", "https://a/x?token=1"),
                new MihomoSub("s7", "", "https://b/y"));
        List<MihomoSub> back = MihomoSub.fromJson(MihomoSub.toJson(subs));
        assertEquals(2, back.size());
        assertEquals("机场 A", back.get(0).name);
        assertEquals("https://a/x?token=1", back.get(0).url);
        assertEquals("s7", back.get(1).displayName());
        // 非法 id / 空地址 / 坏 JSON
        assertEquals(0, MihomoSub.fromJson("[{\"id\":\"a b\",\"url\":\"u\"},{\"id\":\"s1\",\"url\":\"\"}]").size());
        assertEquals(0, MihomoSub.fromJson("garbage").size());
        assertEquals(0, MihomoSub.fromJson(null).size());
    }

    @Test
    public void nodeCacheKeepsSubscriptionId() {
        List<MihomoController.Node> nodes = Arrays.asList(
                new MihomoController.Node("s1", "HK", 10), new MihomoController.Node("s2", "HK", 0));
        MihomoNodeCache back = MihomoNodeCache.fromJson(new MihomoNodeCache(1L, nodes).toJson());
        assertEquals("s1", back.nodes.get(0).sub);
        assertEquals("s2", back.nodes.get(1).sub);
        // 旧缓存没有 s 字段
        assertEquals("", MihomoNodeCache.fromJson("{\"t\":1,\"nodes\":[{\"n\":\"x\",\"d\":5}]}").nodes.get(0).sub);
    }
}
