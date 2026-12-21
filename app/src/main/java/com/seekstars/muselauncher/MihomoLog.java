package com.seekstars.muselauncher;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 内核日志展示用工具（纯 Java）：脱敏订阅链接、截取末尾。 */
public final class MihomoLog {

    private static final Pattern URL =
            Pattern.compile("(https?)://([^/\\s\"'\\\\?#]+)([^\\s\"'\\\\]*)");

    private MihomoLog() {
    }

    /**
     * 日志里的 URL 只保留 协议://主机，路径和查询参数换成 /***。
     * mihomo 拉订阅失败时会把完整订阅地址（常带 token）写进日志，复制给别人排错前必须先脱敏。
     */
    public static String maskUrls(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = URL.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String rest = m.group(3);
            String masked = m.group(1) + "://" + m.group(2) + (rest.isEmpty() ? "" : "/***");
            m.appendReplacement(sb, Matcher.quoteReplacement(masked));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 取末尾 maxChars 个字符，并从下一个换行开始，避免第一行被截断一半。 */
    public static String tail(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        String t = text.substring(text.length() - maxChars);
        int nl = t.indexOf('\n');
        return nl >= 0 && nl + 1 < t.length() ? t.substring(nl + 1) : t;
    }
}
