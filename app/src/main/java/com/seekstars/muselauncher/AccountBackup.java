package com.seekstars.muselauncher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 账号备份导出 / 导入（纯 Java，可单元测试）。
 *
 * 导出内容只有账号列表：名称、代理、顺序、标签、文字头像。
 * 不导出登录态、Cookie、WebView Profile 数据（那些留在本机），
 * 也不导出图片头像文件和桌面快捷方式令牌（令牌是本机防冒开用的，
 * 导入后需重新创建快捷方式）。
 */
public final class AccountBackup {

    private AccountBackup() {
    }

    /** 导出 JSON；序列化失败返回 null。默认不含代理凭据（见 exportJson 的重载）。 */
    public static String exportJson(List<Account> accounts) {
        return exportJson(accounts, false);
    }

    /**
     * 导出 JSON；序列化失败返回 null。
     *
     * @param includeCredentials false（默认）：代理地址去掉 user:pass@，只留
     *                           协议 + 主机 + 端口，恢复后需重新填账密；
     *                           true：显式勾选后才含凭据，调用方必须先警告用户。
     */
    public static String exportJson(List<Account> accounts, boolean includeCredentials) {
        if (accounts == null) return null;
        List<Account> copies = new ArrayList<>();
        for (Account src : accounts) {
            if (src == null) continue;
            Account a = new Account(src.id, src.name);
            a.avatar = src.avatar;
            a.hasImage = false; // 图片文件不导出，导入后用文字头像
            a.shortcutToken = null;
            a.coreNode = src.coreNode;
            // 内核账号的 proxy 只是本机回环端口，不导出；导入端会重新分配
            a.proxy = src.coreNode != null ? "" : (includeCredentials ? src.proxy : stripProxyCredentials(src.proxy));
            a.tags = src.tags != null ? new ArrayList<>(src.tags) : new ArrayList<>();
            copies.add(a);
        }
        return AccountJsonCodec.toJson(copies);
    }

    /** 去掉代理地址里的账密（user:pass@ / user@），只留协议 + 主机 + 端口；无账密原样返回。 */
    public static String stripProxyCredentials(String proxy) {
        if (proxy == null) return "";
        int at = proxy.indexOf('@');
        if (at < 0) return proxy;
        int scheme = proxy.indexOf("://");
        String head = scheme >= 0 ? proxy.substring(0, scheme + 3) : "";
        return head + proxy.substring(at + 1);
    }

    /**
     * 解析导入文件。
     *
     * @return 顶层不是合法 JSON 数组、或文件为空时返回 null（调用方按损坏文件处理）；
     *         合法数组返回账号列表（单条损坏的条目由编解码器跳过）。
     */
    public static List<Account> parseImport(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        return AccountJsonCodec.fromJsonOrNull(raw);
    }

    /** 导入前确认弹窗用的统计：总数 / 已存在（按 id 覆盖更新）/ 新增。 */
    public static final class ImportSummary {
        public final int total;
        public final int update;
        public final int add;

        public ImportSummary(int total, int update, int add) {
            this.total = total;
            this.update = update;
            this.add = add;
        }
    }

    /** 按 id 统计导入列表：id 已存在于现有账号中为更新，否则为新增；文件内重复的 id 只计一次。 */
    public static ImportSummary summarize(List<Account> existing, List<Account> imported) {
        Set<Long> existingIds = new HashSet<>();
        if (existing != null) {
            for (Account a : existing) {
                if (a != null && a.id > 0) existingIds.add(a.id);
            }
        }
        int update = 0;
        int add = 0;
        Set<Long> seen = new HashSet<>();
        if (imported != null) {
            for (Account src : imported) {
                if (src == null) continue;
                if (src.id > 0 && !seen.add(src.id)) continue; // 文件内重复 id 只计一次
                if (src.id > 0 && existingIds.contains(src.id)) {
                    update++;
                } else {
                    add++;
                }
            }
        }
        return new ImportSummary(update + add, update, add);
    }
}
