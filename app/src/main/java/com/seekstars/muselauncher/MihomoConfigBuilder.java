package com.seekstars.muselauncher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 生成内置 mihomo 的 config.yaml（纯 Java，可单元测试）。
 *
 * 结构：一个全局订阅（proxy-providers.sub）；每个启用内核的账号一个策略组 + 一个只绑定
 * 127.0.0.1 的 mixed 监听端口，监听的 proxy 直接指向该账号的策略组，因此账号之间互不影响，
 * 不依赖规则。账号只需要把代理设成 http://127.0.0.1:端口。
 */
public final class MihomoConfigBuilder {

    public static final String DEFAULT_HEALTH_URL = "https://www.gstatic.com/generate_204";
    public static final int PORT_MIN = 20001;
    public static final int PORT_MAX = 20999;

    private static final Pattern LOCAL_URL = Pattern.compile("^http://127\\.0\\.0\\.1:(\\d{1,5})/?$");

    private MihomoConfigBuilder() {
    }

    /** 一个账号的入站：group=策略组名，port=监听端口，node=null/空表示自动选最低延迟。 */
    public static final class Entry {
        public final String group;
        public final int port;
        public final String node;

        public Entry(String group, int port, String node) {
            this.group = group;
            this.port = port;
            this.node = node == null ? "" : node;
        }

        /** 固定节点（相对于"自动选最低延迟"）。 */
        public boolean pinned() {
            return MihomoNodeRef.parse(node).pinned();
        }
    }

    public static String groupName(long accountId) {
        return "acc_" + accountId;
    }

    /** 从账号列表取出启用内核且端口有效的入站。 */
    public static List<Entry> entriesFor(List<Account> accounts) {
        List<Entry> out = new ArrayList<>();
        if (accounts == null) return out;
        for (Account a : accounts) {
            if (a == null || a.coreNode == null) continue;
            int port = portOf(a.proxy);
            if (port < PORT_MIN || port > PORT_MAX) continue;
            out.add(new Entry(groupName(a.id), port, a.coreNode));
        }
        return out;
    }

    /** http://127.0.0.1:端口 → 端口；其它返回 0。 */
    public static int portOf(String proxyUrl) {
        if (proxyUrl == null) return 0;
        Matcher m = LOCAL_URL.matcher(proxyUrl.trim());
        if (!m.matches()) return 0;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static String localProxyUrl(int port) {
        return "http://127.0.0.1:" + port;
    }

    /**
     * 给启用内核的账号分配 / 修正监听端口：已有有效且不冲突的保留，其余从 PORT_MIN 起取最小空闲值。
     *
     * @return 是否改动了任何账号（调用方据此落盘）
     */
    public static boolean assignPorts(List<Account> accounts) {
        if (accounts == null) return false;
        Set<Integer> used = new HashSet<>();
        List<Account> needs = new ArrayList<>();
        for (Account a : accounts) {
            if (a == null || a.coreNode == null) continue;
            int port = portOf(a.proxy);
            if (port >= PORT_MIN && port <= PORT_MAX && used.add(port)) continue;
            needs.add(a);
        }
        boolean changed = false;
        int next = PORT_MIN;
        for (Account a : needs) {
            while (next <= PORT_MAX && used.contains(next)) next++;
            if (next > PORT_MAX) break; // 999 个账号用不完，防御性退出
            used.add(next);
            a.proxy = localProxyUrl(next);
            changed = true;
        }
        return changed;
    }

    /** 单订阅便捷重载（id 固定为 s1），主要给测试用。 */
    public static String build(String subUrl, int controllerPort, String secret, List<Entry> entries) {
        return build(singleSub(subUrl), controllerPort, secret, entries, DEFAULT_HEALTH_URL);
    }

    public static String build(String subUrl, int controllerPort, String secret, List<Entry> entries,
                               String healthUrl) {
        return build(singleSub(subUrl), controllerPort, secret, entries, healthUrl);
    }

    private static List<MihomoSub> singleSub(String url) {
        List<MihomoSub> l = new ArrayList<>();
        if (url != null && !url.trim().isEmpty()) l.add(new MihomoSub("s1", "", url));
        return l;
    }

    /**
     * 失败即断网（实测 mihomo v1.19）：策略组里一个可用节点都没有时，mihomo 会回落到 COMPATIBLE（= 直连），
     * 订阅没加载 / 节点被订阅删掉时账号会悄悄暴露真实 IP。所以每个组都把 REJECT 放在第一位：
     * 没有可用节点 → 默认落在 REJECT（拦截）；固定节点由 MihomoCore 在启动 / 重载后通过控制接口选中；
     * 自动组靠 url-test 测速后切到最快的节点。账号引用了已被删除的订阅时，该账号的组只有 REJECT。
     *
     * 多订阅：每个订阅一个 proxy-provider（名字就是订阅 id）。账号可以指定某个订阅，也可以跨全部订阅。
     *
     * @param subs      订阅列表；为空则不生成 provider 与策略组（只剩一个空壳内核）
     * @param healthUrl 测速地址（自动组和订阅健康检查共用）
     */
    public static String build(List<MihomoSub> subs, int controllerPort, String secret, List<Entry> entries,
                               String healthUrl) {
        String hurl = healthUrl == null || healthUrl.trim().isEmpty() ? DEFAULT_HEALTH_URL : healthUrl.trim();
        List<MihomoSub> usable = new ArrayList<>();
        if (subs != null) {
            for (MihomoSub s : subs) {
                if (s != null && MihomoSub.validId(s.id) && !s.url.trim().isEmpty()) usable.add(s);
            }
        }
        boolean hasSub = !usable.isEmpty();
        List<Entry> use = hasSub && entries != null ? entries : new ArrayList<Entry>();

        StringBuilder y = new StringBuilder();
        y.append("# 由 muse-launcher 自动生成，手改会被覆盖\n");
        y.append("mode: rule\n");
        y.append("log-level: warning\n");
        y.append("allow-lan: false\n");
        y.append("ipv6: false\n");
        y.append("unified-delay: true\n");
        y.append("external-controller: 127.0.0.1:").append(controllerPort).append('\n');
        y.append("secret: ").append(yamlQuote(secret == null ? "" : secret)).append('\n');
        // Android 上 Go 纯解析器读不到 /etc/resolv.conf，必须显式给 DNS（仅用于解析订阅域名和节点域名）
        y.append("dns:\n");
        y.append("  enable: true\n");
        y.append("  ipv6: false\n");
        y.append("  default-nameserver:\n");
        y.append("    - 223.5.5.5\n");
        y.append("    - 119.29.29.29\n");
        y.append("  nameserver:\n");
        y.append("    - 223.5.5.5\n");
        y.append("    - 119.29.29.29\n");

        if (hasSub) {
            y.append("proxy-providers:\n");
            for (MihomoSub sub : usable) {
                y.append("  ").append(sub.id).append(":\n");
                y.append("    type: http\n");
                y.append("    url: ").append(yamlQuote(sub.url.trim())).append('\n');
                y.append("    path: ./providers/").append(sub.id).append(".yaml\n");
                y.append("    interval: 3600\n");
                y.append("    health-check:\n");
                y.append("      enable: true\n");
                y.append("      url: ").append(yamlQuote(hurl)).append('\n');
                y.append("      interval: 600\n");
                y.append("      lazy: true\n");
            }
        }

        if (use.isEmpty()) {
            y.append("proxy-groups: []\n");
            y.append("listeners: []\n");
        } else {
            y.append("proxy-groups:\n");
            for (Entry e : use) {
                MihomoNodeRef ref = MihomoNodeRef.parse(e.node);
                List<String> ids = providerIdsFor(ref, usable);
                y.append("  - name: ").append(e.group).append('\n');
                if (ids.isEmpty()) {
                    // 引用的订阅已被删除：只剩 REJECT，失败即断网
                    y.append("    type: select\n");
                    y.append("    proxies:\n");
                    y.append("      - REJECT\n");
                    continue;
                }
                if (!ref.pinned()) {
                    y.append("    type: url-test\n");
                    y.append("    url: ").append(yamlQuote(hurl)).append('\n');
                    y.append("    interval: 600\n");
                    y.append("    tolerance: 50\n");
                    y.append("    lazy: false\n");
                } else {
                    y.append("    type: select\n");
                    y.append("    filter: ").append(yamlQuote("^" + regexEscape(ref.name) + "$")).append('\n');
                }
                y.append("    proxies:\n");
                y.append("      - REJECT\n");
                y.append("    use:\n");
                for (String id : ids) y.append("      - ").append(id).append('\n');
            }
            y.append("listeners:\n");
            for (Entry e : use) {
                y.append("  - name: in_").append(e.group).append('\n');
                y.append("    type: mixed\n");
                y.append("    listen: 127.0.0.1\n");
                y.append("    port: ").append(e.port).append('\n');
                y.append("    proxy: ").append(e.group).append('\n');
            }
        }
        y.append("rules:\n");
        y.append("  - MATCH,DIRECT\n");
        return y.toString();
    }

    /** 账号引用的订阅里可用的 provider id；指定了订阅但它已不存在 → 空列表（调用方据此失败即断网）。 */
    static List<String> providerIdsFor(MihomoNodeRef ref, List<MihomoSub> usable) {
        List<String> ids = new ArrayList<>();
        for (MihomoSub s : usable) {
            if (ref.subId == null || ref.subId.equals(s.id)) ids.add(s.id);
        }
        return ids;
    }

    /** YAML 双引号字符串：转义反斜杠、引号、换行。 */
    static String yamlQuote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '"': b.append("\\\""); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default: b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** Go RE2 正则转义：节点名里常见 | ( ) [ ] . + * ? 等元字符。 */
    static String regexEscape(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ("\\.+*?()|[]{}^$".indexOf(c) >= 0) b.append('\\');
            b.append(c);
        }
        return b.toString();
    }
}
