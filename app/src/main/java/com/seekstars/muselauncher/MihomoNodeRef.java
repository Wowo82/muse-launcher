package com.seekstars.muselauncher;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 账号里保存的节点引用（Account.coreNode 的非 null 取值），纯 Java。
 *
 * 格式：
 *  ""                 自动，所有订阅里最低延迟
 *  "@s2:"             自动，仅限订阅 s2
 *  "@s2:HK 01"        订阅 s2 里的固定节点（不同订阅可能有同名节点，所以必须带订阅 id）
 *  "HK 01"            旧版本留下的写法（只有节点名）：在所有订阅里按名字匹配
 */
public final class MihomoNodeRef {

    private static final Pattern WITH_SUB = Pattern.compile("^@([A-Za-z0-9_-]{1,32}):(.*)$", Pattern.DOTALL);

    /** null = 不限订阅。 */
    public final String subId;
    /** 空 = 自动选最低延迟。 */
    public final String name;

    private MihomoNodeRef(String subId, String name) {
        this.subId = subId;
        this.name = name == null ? "" : name;
    }

    public boolean pinned() {
        return !name.isEmpty();
    }

    public static MihomoNodeRef parse(String s) {
        if (s == null || s.isEmpty()) return new MihomoNodeRef(null, "");
        Matcher m = WITH_SUB.matcher(s);
        if (m.matches()) return new MihomoNodeRef(m.group(1), m.group(2));
        return new MihomoNodeRef(null, s);
    }

    public static String encode(String subId, String name) {
        return "@" + subId + ":" + (name == null ? "" : name);
    }
}
