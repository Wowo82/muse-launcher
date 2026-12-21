package com.seekstars.muselauncher;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;

public class MergedPoolStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void createPool_enforcesMinMembersAndNoDuplicatesAcrossPools() throws Exception {
        File dir = tmp.newFolder("pools1");
        MergedPoolStore store = new MergedPoolStore(dir);
        try {
            store.createPool("TooSmall", Collections.singletonList(1L));
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }

        MergedPoolStore.MergedAccountPool p1 = store.createPool("金融组", Arrays.asList(1L, 2L, 3L), 1_000_000L);
        assertEquals("金融组", p1.name);
        assertEquals(Arrays.asList(1L, 2L, 3L), p1.memberAccountIds);
        assertEquals(1L, p1.activeAccountId);

        try {
            store.createPool("冲突组", Arrays.asList(3L, 4L), 1_001_000L);
            fail("Expected IllegalStateException");
        } catch (IllegalStateException expected) {
        }

        MergedPoolStore reloaded = new MergedPoolStore(dir);
        MergedPoolStore.MergedAccountPool found = reloaded.findPoolForAccount(2L);
        assertNotNull(found);
        assertEquals(p1.id, found.id);
    }

    @Test
    public void pickAccountForNewChat_roundRobinsAndRespectsCooldown() throws Exception {
        MergedPoolStore store = new MergedPoolStore(tmp.newFolder("pools2"));
        MergedPoolStore.MergedAccountPool pool = store.createPool("日常池", Arrays.asList(10L, 20L, 30L), 1_000_000L);

        MergedPoolStore.PoolRouteResult r1 = store.pickAccountForNewChat(pool.id, false, 1_001_000L);
        MergedPoolStore.PoolRouteResult r2 = store.pickAccountForNewChat(pool.id, false, 1_002_000L);
        MergedPoolStore.PoolRouteResult r3 = store.pickAccountForNewChat(pool.id, false, 1_003_000L);
        Set<Long> chosen = new HashSet<>(Arrays.asList(r1.accountId, r2.accountId, r3.accountId));
        assertEquals(new HashSet<>(Arrays.asList(10L, 20L, 30L)), chosen);

        MergedPoolStore.PoolRouteResult ho = store.triggerQuotaHandoff(pool.id, r3.accountId, true, "quota", 600_000L, 1_004_000L);
        assertFalse(ho.allInCooldown);
        assertNotEquals(r3.accountId, ho.accountId);
        assertEquals(2, ho.healthyMemberCount);

        store.clearMemberCooldown(pool.id, r3.accountId);
        assertEquals(3, store.countHealthyMembers(store.getPool(pool.id), 1_005_000L));
    }

    @Test
    public void updatePoolMembers_warnsOrphanedThreadsAndReassignsActive() throws Exception {
        MergedPoolStore store = new MergedPoolStore(tmp.newFolder("pools3"));
        MergedPoolStore.MergedAccountPool pool = store.createPool("视频组", Arrays.asList(1L, 2L, 3L), 1_000_000L);
        store.upsertThread(pool.id, 1L, "https://muse.ai/chat/aaa", "金融早报", 0L, null, null, 1_001_000L);
        store.upsertThread(pool.id, 2L, "https://muse.ai/chat/bbb", "配图优化", 0L, null, null, 1_002_000L);

        MergedPoolStore.PoolUpdateResult res = store.updatePoolMembers(pool.id, "视频组Pro", Arrays.asList(2L, 3L, 4L), 1_003_000L);
        assertEquals("视频组Pro", res.pool.name);
        assertEquals(Collections.singletonList(1L), res.removedAccountIds);
        assertEquals(1, res.orphanedThreadCount);
        assertNotEquals(1L, res.pool.activeAccountId);
    }

    @Test
    public void saveHandoffPackage_andBridgeEventParser_handleMediaAndStitching() throws Exception {
        File dir = tmp.newFolder("pools4");
        MergedPoolStore store = new MergedPoolStore(dir);
        MergedPoolStore.MergedAccountPool pool = store.createPool("图视频组", Arrays.asList(1L, 2L), 1_000_000L);

        String tinyPng = Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 1, 2, 3, 4});
        MergedPoolStore.SavedHandoffPackage pkg = store.saveHandoffPackage(
                pool.id,
                pool.name,
                "Muse 1",
                Arrays.asList(
                        new MergedPoolStore.HandoffTurn("user", "生成一个金融科技开场视频"),
                        new MergedPoolStore.HandoffTurn("assistant", "已生成 10 秒竖屏开场视频")),
                Collections.singletonList(new MergedPoolStore.ExtractedMediaPayload(
                        "video_keyframe", "frame.png", "image/png", "data:image/png;base64," + tinyPng)),
                true,
                "把色调改成深蓝赛博风格",
                true);

        assertTrue(pkg.transcriptFile.isFile());
        assertEquals(1, pkg.mediaFiles.size());
        assertTrue(pkg.mediaFiles.get(0).isFile());
        assertTrue(pkg.promptText.contains("关键帧"));
        assertTrue(pkg.promptText.contains("深蓝赛博风格"));
        assertTrue(pkg.promptText.length() < 200);
        assertTrue(pkg.stitchedHtml.contains("muse-stitch-divider"));
        assertFalse(pkg.stitchedHtml.contains("muse-stitch-header"));
        assertFalse(pkg.stitchedHtml.contains("muse-stitch-role"));

        assertTrue(store.getPool(pool.id).autoHandoffOnQuota);
        store.setAutoHandoffOnQuota(pool.id, false);
        MergedPoolStore reloaded = new MergedPoolStore(dir);
        assertFalse(reloaded.getPool(pool.id).autoHandoffOnQuota);
        reloaded.setAutoHandoffOnQuota(pool.id, true);
        assertTrue(new MergedPoolStore(dir).getPool(pool.id).autoHandoffOnQuota);

        MergedPoolBridgeHelper.ParsedPoolEvent ev = MergedPoolBridgeHelper.parsePoolEvent(
                "{\"__musePool\":true,\"type\":\"HANDOFF_SNAPSHOT\",\"token\":\"tok1\",\"accountId\":1,"
                        + "\"userDraft\":\"改背景\",\"videoUsedKeyframesOnly\":true,"
                        + "\"turns\":[{\"role\":\"user\",\"text\":\"画一只猫\"}],"
                        + "\"media\":[{\"kind\":\"image\",\"fileName\":\"cat.png\",\"mimeType\":\"image/png\",\"base64Data\":\"AAAA\"}]}");
        assertNotNull(ev);
        assertEquals("HANDOFF_SNAPSHOT", ev.type);
        assertEquals("tok1", ev.token);
        assertEquals(1, ev.turns.size());
        assertEquals(1, ev.media.size());
        assertTrue(ev.videoUsedKeyframesOnly);
    }

    @Test
    public void testThreadUpgradeAndHandoffMediaPruning() throws Exception {
        File dir = tmp.newFolder("pool_prune");
        MergedPoolStore store = new MergedPoolStore(dir);
        MergedPoolStore.MergedAccountPool pool = store.createPool("视频组", Arrays.asList(1L, 2L), 1000L);

        // 1) /thread/new 占位记录在真实 /thread/<uuid> 到达时原地升级，不留重复项
        store.upsertThread(pool.id, 1L, "https://muse.ai/thread/new", null, 0L, null, null, 2000L);
        assertNull(store.upsertThread(pool.id, 1L, "https://muse.ai/feed", null, 0L, null, null, 2100L));
        assertNull(store.upsertThread(pool.id, 1L, "https://muse.ai/ideas", null, 0L, null, null, 2200L));
        assertNull(store.upsertThread(pool.id, 1L, "https://muse.ai/library/artifacts", null, 0L, null, null, 2300L));
        store.upsertThread(pool.id, 1L, "https://muse.ai/thread/abc12345-6789", "蓝色小球动画", 0L, null, null, 3000L);
        MergedPoolStore.MergedAccountPool after = store.getPool(pool.id);
        assertEquals(1, after.threads.size());
        assertEquals("蓝色小球动画", after.threads.get(0).title);
        assertEquals("https://muse.ai/thread/abc12345-6789", after.threads.get(0).chatUrl);

        // 2) 每池最多保留 MAX_HANDOFF_DIRS_PER_POOL (4) 个临时续聊包，旧目录自动清理
        File poolMediaDir = new File(new File(dir, "handoff_media"), pool.id);
        for (int i = 0; i < 6; i++) {
            File hd = store.createHandoffWorkDir(pool.id);
            store.saveHandoffPackageWithPreSavedMedia(
                    hd, pool.id, pool.name, "Muse 1",
                    Collections.singletonList(new MergedPoolStore.HandoffTurn("user", "轮次 " + i)),
                    Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("data:image/jpeg;base64,AAAA"),
                    false, "", true);
            //noinspection ResultOfMethodCallIgnored
            hd.setLastModified(System.currentTimeMillis() - (6 - i) * 10_000L);
        }
        store.pruneHandoffMedia();
        File[] remaining = poolMediaDir.listFiles();
        assertNotNull(remaining);
        assertTrue("Expected <= 4 dirs, got " + remaining.length, remaining.length <= MergedPoolStore.MAX_HANDOFF_DIRS_PER_POOL);

        // 3) 虚拟 URL 流式注入脚本不内联 Base64，仅含虚拟路径，且阅后即焚可清掉临时大文件
        File burnDir = tmp.newFolder("burn_dir");
        File fakeVideo = new File(burnDir, "01_prior_video.mp4");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(fakeVideo)) {
            fos.write(new byte[]{1, 2, 3, 4});
        }
        String js = MergedPoolBridgeHelper.buildAttachFilesViaVirtualUrlScript("tok999", Collections.singletonList(fakeVideo));
        assertNotNull(js);
        assertTrue(js.contains("/__muse_pool_handoff__/"));
        assertTrue(js.contains("video/mp4"));
        assertFalse(js.contains("atob("));
        assertEquals(1, MergedPoolStore.deleteTempMediaFiles(Collections.singletonList(fakeVideo)));
        assertFalse(fakeVideo.exists());
        assertFalse(burnDir.exists());
    }

    @Test
    public void poolConfig_andUnavailableThreads_trackRemovalsDeletesAndRestores() throws Exception {
        File dir = tmp.newFolder("pool_cfg_unavail");
        MergedPoolStore store = new MergedPoolStore(dir);
        MergedPoolStore.MergedAccountPool pool = store.createPool("联合工作组", Arrays.asList(1L, 2L, 3L), 1000L);

        // 1) 普通号同款配置持久化：头像/名称/代理/标签/快捷方式令牌
        assertTrue(store.updatePoolConfig(pool.id, "主工作组", "联", true,
                "http://127.0.0.1:7890", true, Arrays.asList("工作", "主力"), "tok-pool-1"));
        MergedPoolStore reloaded = new MergedPoolStore(dir);
        MergedPoolStore.MergedAccountPool p = reloaded.getPool(pool.id);
        assertEquals("主工作组", p.name);
        assertEquals("联", p.avatar);
        assertTrue(p.hasImage);
        assertEquals("http://127.0.0.1:7890", p.proxy);
        assertTrue(p.forceProxy);
        assertEquals(Arrays.asList("工作", "主力"), p.tags);
        assertEquals("tok-pool-1", p.shortcutToken);

        // 2) 记录三个子号的会话
        reloaded.upsertThread(pool.id, 1L, "测试1", "https://muse.ai/thread/11111111-1111", "对话A", 0L, null, null, 2000L);
        reloaded.upsertThread(pool.id, 2L, "测试2", "https://muse.ai/thread/22222222-2222", "对话B", 0L, null, null, 3000L);
        reloaded.upsertThread(pool.id, 3L, "测试3", "https://muse.ai/thread/33333333-3333", "对话C", 0L, null, null, 4000L);

        // 3) 移出成员 1 → 对话A 自动标为 member_removed 并保留原账号名快照
        java.util.Map<Long, String> snaps = new java.util.HashMap<>();
        snaps.put(1L, "测试1");
        snaps.put(2L, "测试2");
        snaps.put(3L, "测试3");
        reloaded.updatePoolMembers(pool.id, "主工作组", Arrays.asList(2L, 3L), snaps, 5000L);
        MergedPoolStore.MergedAccountPool afterRemove = reloaded.getPool(pool.id);
        MergedPoolStore.MergedPoolThread thA = null;
        for (MergedPoolStore.MergedPoolThread t : afterRemove.threads) {
            if ("对话A".equals(t.title)) thA = t;
        }
        assertNotNull(thA);
        assertEquals(MergedPoolStore.REASON_MEMBER_REMOVED, thA.unavailableReason);
        assertEquals("测试1", thA.accountNameSnapshot);

        // 4) 重新把成员 1 加回工作组 → 对话A 自动恢复可用
        reloaded.updatePoolMembers(pool.id, "主工作组", Arrays.asList(1L, 2L, 3L), snaps, 6000L);
        MergedPoolStore.MergedAccountPool afterRestore = reloaded.getPool(pool.id);
        for (MergedPoolStore.MergedPoolThread t : afterRestore.threads) {
            if ("对话A".equals(t.title)) assertFalse(t.isUnavailable());
        }

        // 5) 删除成员 2 → 对话B 标为 account_deleted 且保留原账号名快照
        reloaded.removeDeletedAccount(2L, "测试2");
        MergedPoolStore.MergedAccountPool afterDel = reloaded.getPool(pool.id);
        MergedPoolStore.MergedPoolThread thB = null;
        MergedPoolStore.MergedPoolThread thC = null;
        for (MergedPoolStore.MergedPoolThread t : afterDel.threads) {
            if ("对话B".equals(t.title)) thB = t;
            if ("对话C".equals(t.title)) thC = t;
        }
        assertNotNull(thB);
        assertEquals(MergedPoolStore.REASON_ACCOUNT_DELETED, thB.unavailableReason);
        assertEquals("测试2", thB.accountNameSnapshot);

        // 6) 成员 3 未登录 → 动态解析为 account_logged_out；桥接脚本渲染出不可用标记
        java.util.Map<Long, Boolean> loggedMap = new java.util.HashMap<>();
        loggedMap.put(1L, true);
        loggedMap.put(3L, false);
        assertEquals(MergedPoolStore.REASON_ACCOUNT_LOGGED_OUT,
                MergedPoolBridgeHelper.resolveEffectiveUnavailableReason(thC, new HashSet<>(afterDel.memberAccountIds), loggedMap));
        String js = MergedPoolBridgeHelper.buildInjectMergedHistoryScript(
                afterDel.name, afterDel.threads, null, snaps, new HashSet<>(afterDel.memberAccountIds), loggedMap, true);
        assertTrue(js.contains("已删除·不可用"));
        assertTrue(js.contains("未登录·不可用"));

        // 7) 清理不可用记录仅清掉已失效/已移出/已删除条目
        assertEquals(1, reloaded.removeUnavailableThreads(pool.id));
        assertEquals(2, reloaded.getPool(pool.id).threads.size());
    }

    @Test
    public void weeklyFirstQuota_silentSwitch_andAllExhaustedBalanceConfirm() throws Exception {
        File dir = tmp.newFolder("pool_weekly_first");
        MergedPoolStore store = new MergedPoolStore(dir);
        long t0 = 1_700_000_000_000L;
        long resetAt = t0 + 7L * 24 * 3600 * 1000L;
        MergedPoolStore.MergedAccountPool pool = store.createPool("周额优先组", Arrays.asList(1L, 2L), t0);
        // 默认开启无感自动切号
        assertTrue(pool.autoHandoffOnQuota);

        // 1) 账号1 周额用完 (100%) 但有 40M 余额；账号2 仍有 80% 周额 (已用 20%)
        store.updateMemberQuota(pool.id, 1L, 100, "EXHAUSTED", resetAt, 40_000_000L, 40_000_000L, "已使用 100%", "剩余 10 亿词元", t0 + 1000L);
        store.updateMemberQuota(pool.id, 2L, 20, "SUFFICIENT", resetAt, 0L, 0L, "已使用 20%", "", t0 + 1000L);

        // 在账号1 评估 → 必须无感切到有周额的账号2，而不是消耗账号1的余额或弹窗
        MergedPoolStore.QuotaDecision dec1 = store.evaluateQuotaAction(pool.id, 1L, t0 + 2000L);
        assertEquals(MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_WEEKLY, dec1.action);
        assertEquals(2L, dec1.recommendedAccountId);

        // 新建对话也必须优先选有周额的账号2（即使账号1有 40M 余额）
        MergedPoolStore.PoolRouteResult route1 = store.pickAccountForNewChat(pool.id, false, t0 + 3000L);
        assertEquals(2L, route1.accountId);
        assertFalse(route1.allWeeklyExhausted);
        assertFalse(route1.willConsumeBalance);

        // 2) 账号2 周额也耗尽 (100%) 且无余额 → 全部账号周额耗尽，仅账号1有余额 → 必须先提醒用户确认消耗余额
        store.updateMemberQuota(pool.id, 2L, 100, "EXHAUSTED", resetAt, 0L, 0L, "已使用 100%", "", t0 + 4000L);
        MergedPoolStore.QuotaDecision dec2 = store.evaluateQuotaAction(pool.id, 2L, t0 + 5000L);
        assertEquals(MergedPoolStore.QUOTA_ACTION_CONFIRM_BALANCE, dec2.action);
        assertEquals(1L, dec2.recommendedAccountId);

        // 3) 用户确认启用余额模式 → 账号1 上返回 OK，且不会反复弹窗
        assertTrue(store.approveBalanceConsumption(pool.id, t0 + 6000L));
        MergedPoolStore.QuotaDecision dec3 = store.evaluateQuotaAction(pool.id, 1L, t0 + 7000L);
        assertEquals(MergedPoolStore.QUOTA_ACTION_OK, dec3.action);

        // 4) 若账号2 也有余额且账号1 余额受限冷却 → 静默切到账号2 的余额
        store.updateMemberQuota(pool.id, 2L, 100, "EXHAUSTED", resetAt, 10_000_000L, 10_000_000L, "已使用 100%", "剩余 2 亿词元", t0 + 8000L);
        store.clearMemberCooldown(pool.id, 2L);
        store.triggerQuotaHandoff(pool.id, 1L, true, "out_of_credits", MergedPoolStore.DEFAULT_COOLDOWN_MS, t0 + 9000L);
        MergedPoolStore.QuotaDecision dec4 = store.evaluateQuotaAction(pool.id, 1L, t0 + 10_000L);
        assertEquals(MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_BALANCE, dec4.action);
        assertEquals(2L, dec4.recommendedAccountId);

        // 5) 到了周额重置时间 (resetAt + 1s) → 自动恢复周额优先且清除余额授权
        store.clearMemberCooldown(pool.id, 1L);
        MergedPoolStore.MergedAccountPool afterReset = store.getPool(pool.id);
        assertFalse(MergedPoolStore.areAllWeeklyQuotasExhausted(afterReset, resetAt + 1000L));
        assertFalse(MergedPoolStore.isBalanceApproved(afterReset, resetAt + 1000L));

        // 5b) 旧版手动切号残留的 "quota" 冷却，在服务端实时探针返回 SUFFICIENT (<100%) 时自动自愈解除
        store.triggerQuotaHandoff(pool.id, 1L, true, "quota", MergedPoolStore.DEFAULT_COOLDOWN_MS, t0 + 11_000L);
        assertEquals(MergedPoolStore.TIER_EXHAUSTED,
                MergedPoolStore.classifyMemberTier(store.getPool(pool.id), 1L, t0 + 11_500L));
        store.updateMemberQuota(pool.id, 1L, 0, "SUFFICIENT", resetAt, 40_000_000L, 40_000_000L, "已使用 0%", "剩余 10 亿词元", t0 + 12_000L);
        assertEquals(MergedPoolStore.TIER_WEEKLY_AVAILABLE,
                MergedPoolStore.classifyMemberTier(store.getPool(pool.id), 1L, t0 + 12_500L));

        // 6) 校验 1.7-quota 桥接事件解析 (QUOTA_STATUS / PRE_SEND_GUARD)
        MergedPoolBridgeHelper.ParsedPoolEvent evQ = MergedPoolBridgeHelper.parsePoolEvent(
                "{\"__musePool\":true,\"type\":\"QUOTA_STATUS\",\"accountId\":1,\"weeklyPercentUsed\":95,\"weeklyQuotaStatus\":\"LOW\",\"weeklyResetAtMs\":" + resetAt + ",\"topupBalance\":40000000,\"topupTotal\":40000000,\"usageLabel\":\"已使用 95%\",\"topupLabel\":\"剩余 10 亿\"}");
        assertNotNull(evQ);
        assertEquals(95, evQ.weeklyPercentUsed);
        assertEquals(40_000_000L, evQ.topupBalance);
        assertEquals("已使用 95%", evQ.usageLabel);

        MergedPoolBridgeHelper.ParsedPoolEvent evG = MergedPoolBridgeHelper.parsePoolEvent(
                "{\"__musePool\":true,\"type\":\"PRE_SEND_GUARD\",\"detail\":\"switch_weekly\",\"userDraft\":\"继续写完\"}");
        assertNotNull(evG);
        assertEquals("switch_weekly", evG.detail);
        assertEquals("继续写完", evG.userDraft);

        // 7) 回归测试：旧 weeklyResetAtMs 已过期后收到新的实测周额（如 4%），绝不能被旧重置时间覆盖回 0%（显示周额100%）
        long afterOldReset = resetAt + 3600_000L;
        store.updateMemberQuota(pool.id, 1L, 4, "", 0L, -1L, -1L, "已使用 4%", "已使用 0%（剩余 310 亿个词元）", afterOldReset);
        MergedPoolStore.PoolMemberStats freshSt = store.getPool(pool.id).memberStats.get("1");
        assertNotNull(freshSt);
        assertEquals(4, MergedPoolStore.effectiveWeeklyPercent(freshSt, afterOldReset + 1000L));
        assertEquals(0L, freshSt.weeklyResetAtMs);
    }
}
