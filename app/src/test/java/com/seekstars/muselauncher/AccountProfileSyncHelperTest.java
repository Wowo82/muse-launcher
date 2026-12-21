package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

/** 验证周额校准、额外额度 xxxB 格式化、顶部联合工作组条与在线资料同步解析。 */
public class AccountProfileSyncHelperTest {

    @Test
    public void parseAndNormalizePercentUsed_fixesDecimalScaleAndLabelMismatch() {
        assertEquals(4, AccountProfileSyncHelper.parsePercentUsedFromLabel("已使用 4%"));
        assertEquals(4, AccountProfileSyncHelper.parsePercentUsedFromLabel("4% used"));
        assertEquals(100, AccountProfileSyncHelper.parsePercentUsedFromLabel("已使用 100%"));
        assertEquals(-1, AccountProfileSyncHelper.parsePercentUsedFromLabel(""));

        // 0.04 小数尺度换算为 4%，不再四舍五入成 0% 导致顶部误显示 100%
        assertEquals(4, AccountProfileSyncHelper.normalizePercentUsed(0.04, ""));
        // 数值为 0 但文案明确写「已使用 4%」时以文案为准
        assertEquals(4, AccountProfileSyncHelper.normalizePercentUsed(0, "已使用 4%"));
        assertEquals(0, AccountProfileSyncHelper.normalizePercentUsed(0, "已使用 0%"));
        assertEquals(95, AccountProfileSyncHelper.normalizePercentUsed(95, "已使用 95%"));
    }

    @Test
    public void formatExtraQuotaB_handlesChineseYiEnglishBAndFallback() {
        // 对应真机截图：「已使用 0%（剩余 310 亿个词元）」-> 31B
        assertEquals("31B", AccountProfileSyncHelper.formatExtraQuotaB("已使用 0%（剩余 310 亿个词元）", 0L));
        assertEquals("1B", AccountProfileSyncHelper.formatExtraQuotaB("剩余 10 亿词元", 40_000_000L));
        assertEquals("1.25B", AccountProfileSyncHelper.formatExtraQuotaB("剩余 12.5 亿个词元", 0L));
        assertEquals("0.5B", AccountProfileSyncHelper.formatExtraQuotaB("剩余 5 亿个词元", 0L));
        assertEquals("31B", AccountProfileSyncHelper.formatExtraQuotaB("0% used (31B tokens remaining)", 0L));
        assertEquals("0.5B", AccountProfileSyncHelper.formatExtraQuotaB("500M tokens remaining", 0L));
        assertEquals("31B", AccountProfileSyncHelper.formatExtraQuotaB("", 31_000_000_000L));
        assertEquals("", AccountProfileSyncHelper.formatExtraQuotaB("", 0L));
        assertEquals("", AccountProfileSyncHelper.formatExtraQuotaB("", -1L));
    }

    @Test
    public void formatPoolBarMemberLabel_displaysBothWeeklyAndExtraB() {
        // 对应真机截图：测试2，周额已用 4%（剩余 96%），额外剩余 310 亿词元（31B）
        assertEquals("测试2 · 周额96% · 31B",
                AccountProfileSyncHelper.formatPoolBarMemberLabel("测试2", 96, "31B", true, false, true));
        assertEquals("测试2 · 96% · 31B",
                AccountProfileSyncHelper.formatPoolBarMemberLabel("测试2", 96, "31B", true, false, false));
        assertEquals("测试2 · 周额0% · 31B",
                AccountProfileSyncHelper.formatPoolBarMemberLabel("测试2", 0, "31B", true, true, true));
        assertEquals("测试2 · 周额96%",
                AccountProfileSyncHelper.formatPoolBarMemberLabel("测试2", 96, "", true, false, true));
        assertNull(AccountProfileSyncHelper.formatPoolBarMemberLabel("测试2", 0, "", false, false, true));
    }

    @Test
    public void formatDrawerQuotaBadge_respectsWeeklyResetAndExtraB() {
        long now = 2_000_000_000_000L;
        assertEquals("周额96% · 31B", AccountProfileSyncHelper.formatDrawerQuotaBadge(
                4, now + 86_400_000L, "已使用 0%（剩余 310 亿个词元）", 0L, now, true));
        // 超过周额重置时间自动复原为 100%
        assertEquals("周额100% · 31B", AccountProfileSyncHelper.formatDrawerQuotaBadge(
                80, now - 1000L, "已使用 0%（剩余 310 亿个词元）", 0L, now, true));
        assertEquals("", AccountProfileSyncHelper.formatDrawerQuotaBadge(-1, 0L, "", -1L, now, true));
    }

    @Test
    public void parsePoolEvent_normalizesFractionalAndLabelWeeklyPercent() {
        MergedPoolBridgeHelper.ParsedPoolEvent ev = MergedPoolBridgeHelper.parsePoolEvent(
                "{\"__musePool\":true,\"type\":\"QUOTA_STATUS\",\"accountId\":2,"
                        + "\"weeklyPercentUsed\":0,\"usageLabel\":\"已使用 4%\","
                        + "\"topupBalance\":31000000000,\"topupLabel\":\"已使用 0%（剩余 310 亿个词元）\"}");
        assertNotNull(ev);
        assertEquals(4, ev.weeklyPercentUsed);
        assertEquals("31B", AccountProfileSyncHelper.formatExtraQuotaB(ev.topupLabel, ev.topupBalance));
    }

    @Test
    public void parseProfileSyncJson_andAccountJsonCodecQuotaRoundTrip() {
        AccountProfileSyncHelper.SyncedProfile p = AccountProfileSyncHelper.parseProfileSyncJson(
                "{\"name\":\"SeekStars\",\"avatarDataUrl\":\"data:image/png;base64,AAAA\"}");
        assertNotNull(p);
        assertTrue(p.hasAnyData());
        assertEquals("SeekStars", p.name);
        assertEquals("data:image/png;base64,AAAA", p.avatarDataUrl);

        AccountProfileSyncHelper.SyncedProfile empty = AccountProfileSyncHelper.parseProfileSyncJson(
                "{\"name\":\"\",\"avatarDataUrl\":\"javascript:alert(1)\"}");
        assertNotNull(empty);
        assertFalse(empty.hasAnyData());

        // 剥离 Muse 顶部胶囊附带的「空闲中/正在预热」等状态文字，且默认名 Muse 不覆盖原备注名
        assertEquals("", AccountProfileSyncHelper.sanitizeOnlineProfileName("Muse空闲中"));
        assertEquals("", AccountProfileSyncHelper.sanitizeOnlineProfileName("Muse ⚡ 正在预热"));
        assertEquals("", AccountProfileSyncHelper.sanitizeOnlineProfileName("Muse Idle"));
        assertEquals("Kavi", AccountProfileSyncHelper.sanitizeOnlineProfileName("Kavi空闲中"));
        assertEquals("Kavi", AccountProfileSyncHelper.sanitizeOnlineProfileName("Kavi · 正在预热"));
        AccountProfileSyncHelper.SyncedProfile museIdle = AccountProfileSyncHelper.parseProfileSyncJson(
                "{\"name\":\"Muse空闲中\",\"avatarDataUrl\":\"data:image/png;base64,AAAA\"}");
        assertNotNull(museIdle);
        assertEquals("", museIdle.name);
        assertEquals("data:image/png;base64,AAAA", museIdle.avatarDataUrl);

        Account a = new Account(7, "测试2");
        a.weeklyPercentUsed = 4;
        a.weeklyResetAtMs = 1_800_000_000_000L;
        a.topupBalance = 31_000_000_000L;
        a.topupLabel = "已使用 0%（剩余 310 亿个词元）";
        String json = AccountJsonCodec.toJson(Collections.singletonList(a));
        List<Account> decoded = AccountJsonCodec.fromJsonOrNull(json);
        assertNotNull(decoded);
        assertEquals(1, decoded.size());
        assertEquals(4, decoded.get(0).weeklyPercentUsed);
        assertEquals(1_800_000_000_000L, decoded.get(0).weeklyResetAtMs);
        assertEquals(31_000_000_000L, decoded.get(0).topupBalance);
        assertEquals("已使用 0%（剩余 310 亿个词元）", decoded.get(0).topupLabel);
    }

    @Test
    public void buildDrawerQuotaState_formatsProgressAndRemainingTokens() {
        java.util.TimeZone utc = java.util.TimeZone.getTimeZone("UTC");
        // 2026-12-21T00:00:00Z -> reset on 2026-12-27T00:00:00Z
        java.util.Calendar cNow = java.util.Calendar.getInstance(utc);
        cNow.set(2026, java.util.Calendar.DECEMBER, 21, 0, 0, 0);
        cNow.set(java.util.Calendar.MILLISECOND, 0);
        long now = cNow.getTimeInMillis();
        long resetDec27 = now + 6L * 86_400_000L;

        // 正常周额 + 刷新日 + 剩余额外词元（31B）
        AccountProfileSyncHelper.DrawerQuotaState normal = AccountProfileSyncHelper.buildDrawerQuotaState(
                4, resetDec27, false, "已使用 0%（剩余 310 亿个词元）", 0L, now, true, utc);
        assertTrue(normal.weeklyKnown);
        assertEquals(96, normal.weeklyRemainingPercent);
        assertFalse(normal.weeklyExhausted);
        assertEquals("12月27日刷新", normal.resetDayLabel);
        assertEquals("31B", normal.extraQuotaB);
        assertEquals("周额 96% · 12月27日刷新", normal.weeklyLabel);
        assertEquals("剩余词元 31B", normal.tokenLabel);

        // 周额已用完但仍有额外词元 + 刷新日
        AccountProfileSyncHelper.DrawerQuotaState exhausted = AccountProfileSyncHelper.buildDrawerQuotaState(
                100, resetDec27, true, "剩余 12.5 亿个词元", 0L, now, true, utc);
        assertTrue(exhausted.weeklyKnown);
        assertEquals(0, exhausted.weeklyRemainingPercent);
        assertTrue(exhausted.weeklyExhausted);
        assertEquals("1.25B", exhausted.extraQuotaB);
        assertEquals("周额已用完 · 12月27日刷新", exhausted.weeklyLabel);
        assertEquals("剩余词元 1.25B", exhausted.tokenLabel);

        // 已探测但无额外词元（英文模式）
        AccountProfileSyncHelper.DrawerQuotaState noExtra = AccountProfileSyncHelper.buildDrawerQuotaState(
                25, resetDec27, false, "", 0L, now, false, utc);
        assertTrue(noExtra.weeklyKnown);
        assertEquals(75, noExtra.weeklyRemainingPercent);
        assertEquals("", noExtra.extraQuotaB);
        assertEquals("Resets Dec 27", noExtra.resetDayLabel);
        assertEquals("Weekly 75% · Resets Dec 27", noExtra.weeklyLabel);
        assertEquals("Tokens 0", noExtra.tokenLabel);

        // 无刷新时间时不拼接分隔符
        AccountProfileSyncHelper.DrawerQuotaState noReset = AccountProfileSyncHelper.buildDrawerQuotaState(
                25, 0L, false, "", 0L, now, true, utc);
        assertEquals("", noReset.resetDayLabel);
        assertEquals("周额 75%", noReset.weeklyLabel);

        // 已登录但尚未探测
        AccountProfileSyncHelper.DrawerQuotaState pending = AccountProfileSyncHelper.buildDrawerQuotaState(
                -1, 0L, false, "", -1L, now, true, utc);
        assertFalse(pending.weeklyKnown);
        assertEquals(-1, pending.weeklyRemainingPercent);
        assertEquals("周额 待同步", pending.weeklyLabel);
        assertEquals("剩余词元 --", pending.tokenLabel);

        // 超过周额重置时间自动复原 100% 且不再显示过期刷新日
        AccountProfileSyncHelper.DrawerQuotaState reset = AccountProfileSyncHelper.buildDrawerQuotaState(
                90, now - 1_000L, false, "", 10_000_000_000L, now, true, utc);
        assertEquals(100, reset.weeklyRemainingPercent);
        assertEquals("", reset.resetDayLabel);
        assertEquals("周额 100%", reset.weeklyLabel);
        assertEquals("剩余词元 10B", reset.tokenLabel);
    }

    @Test
    public void hibernatedFlag_roundTripsAndSkipsFirstActiveAccount() {
        Account a1 = new Account(1, "休眠号");
        a1.hibernated = true;
        Account a2 = new Account(2, "活跃号");
        a2.hibernated = false;

        String json = AccountJsonCodec.toJson(java.util.Arrays.asList(a1, a2));
        List<Account> decoded = AccountJsonCodec.fromJsonOrNull(json);
        assertNotNull(decoded);
        assertEquals(2, decoded.size());
        assertTrue(decoded.get(0).hibernated);
        assertFalse(decoded.get(1).hibernated);

        AccountsStoreTest.FakeKv kv = new AccountsStoreTest.FakeKv();
        kv.putString("list", json);
        kv.putLong("nextId", 3L);
        kv.putLong("currentId", 1L);
        AccountsStore store = new AccountsStore(kv);
        Account first = store.firstActiveAccount();
        assertNotNull(first);
        assertEquals(2L, first.id);

        // 全部休眠时 firstActiveAccount 返回 null
        first.hibernated = true;
        assertNull(store.firstActiveAccount());
    }
}
