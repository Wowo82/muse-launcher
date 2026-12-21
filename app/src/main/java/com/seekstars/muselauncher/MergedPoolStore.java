package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 合并虚拟账号池存储与额度负载均衡调度器（Android 纯 Java 实现，零外部依赖）。
 * 与 Windows 端 MuseLauncher.Core.MergedPoolStore 共用完全一致的 merged_pools.json v1 协议。
 */
public final class MergedPoolStore {

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final int MAX_THREADS_PER_POOL = 80;
    public static final long DEFAULT_COOLDOWN_MS = 12L * 60L * 60L * 1000L;
    public static final long HANDOFF_MEDIA_TTL_MS = 2L * 60L * 60L * 1000L;
    public static final int MAX_HANDOFF_DIRS_PER_POOL = 2;
    public static final long MAX_HANDOFF_TOTAL_BYTES = 32L * 1024L * 1024L;

    public static final String REASON_MEMBER_REMOVED = "member_removed";
    public static final String REASON_ACCOUNT_DELETED = "account_deleted";
    public static final String REASON_ACCOUNT_LOGGED_OUT = "account_logged_out";
    public static final String REASON_ACCOUNT_CHANGED = "account_changed";
    public static final String REASON_THREAD_MISSING = "thread_missing";

    public static final int CURRENT_QUOTA_POLICY_VERSION = 2;
    public static final int TIER_WEEKLY_AVAILABLE = 0;
    public static final int TIER_WEEKLY_UNKNOWN = 1;
    public static final int TIER_BALANCE_ONLY = 2;
    public static final int TIER_EXHAUSTED = 3;

    public static final String QUOTA_ACTION_OK = "ok";
    public static final String QUOTA_ACTION_SILENT_SWITCH_WEEKLY = "switch_weekly";
    public static final String QUOTA_ACTION_CONFIRM_BALANCE = "confirm_balance";
    public static final String QUOTA_ACTION_SILENT_SWITCH_BALANCE = "switch_balance";
    public static final String QUOTA_ACTION_ALL_EXHAUSTED = "all_exhausted";

    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static final class PoolMemberStats {
        public int dispatchCount;
        public long cooldownUntilMs;
        public String cooldownReason = "";
        public long lastUsedAtMs;
        /** 周额已使用百分比（0~100），-1 表示尚未探测。 */
        public int weeklyPercentUsed = -1;
        /** Muse subscription.usage.quotaStatus（如 SUFFICIENT / LOW / EXHAUSTED）。 */
        public String weeklyQuotaStatus = "";
        /** 周额重置时间戳（Unix 毫秒），0 表示未知。 */
        public long weeklyResetAtMs;
        /** 额外余额（topupBalance），-1 表示尚未探测，0 表示无余额，>0 表示有可用余额。 */
        public long topupBalance = -1L;
        public long topupTotal = -1L;
        public String usageLabel = "";
        public String topupLabel = "";
        public long quotaCheckedAtMs;
    }

    public static final class MergedPoolThread {
        public String id = "";
        public String title = "";
        public long accountId;
        public String accountNameSnapshot = "";
        public String chatUrl = "";
        public boolean heavyMediaSticky;
        public int handoffCount;
        public long stitchedFromAccountId;
        public String stitchedSummary = "";
        public String unavailableReason = "";
        public long unavailableAtMs;
        public long createdAtMs;
        public long updatedAtMs;

        public boolean isUnavailable() {
            return unavailableReason != null && !unavailableReason.isEmpty();
        }
    }

    public static final class MergedAccountPool {
        public String id = "";
        public String name = "";
        public String avatar = "";
        public boolean hasImage;
        public String proxy = "";
        public boolean forceProxy;
        public List<String> tags = new ArrayList<>();
        public String shortcutToken = "";
        public List<Long> memberAccountIds = new ArrayList<>();
        public long activeAccountId;
        public boolean heavyMediaSticky;
        public boolean autoHandoffOnQuota = true;
        public int quotaPolicyVersion = CURRENT_QUOTA_POLICY_VERSION;
        /** 当组内所有账号周额均用完后，用户确认「开始消耗余额」的有效截止时间（至最早周额重置时自动复原）。 */
        public long balanceApprovedUntilResetMs;
        public long createdAtMs;
        public long updatedAtMs;
        public Map<String, PoolMemberStats> memberStats = new LinkedHashMap<>();
        public List<MergedPoolThread> threads = new ArrayList<>();
    }

    public static final class PoolRouteResult {
        public final long accountId;
        public final boolean allInCooldown;
        public final int healthyMemberCount;
        public final int totalMemberCount;
        public final String reason;
        public final boolean allWeeklyExhausted;
        public final boolean willConsumeBalance;

        public PoolRouteResult(long accountId, boolean allInCooldown, int healthyMemberCount, int totalMemberCount, String reason) {
            this(accountId, allInCooldown, healthyMemberCount, totalMemberCount, reason, false, false);
        }

        public PoolRouteResult(long accountId, boolean allInCooldown, int healthyMemberCount, int totalMemberCount,
                               String reason, boolean allWeeklyExhausted, boolean willConsumeBalance) {
            this.accountId = accountId;
            this.allInCooldown = allInCooldown;
            this.healthyMemberCount = healthyMemberCount;
            this.totalMemberCount = totalMemberCount;
            this.reason = reason;
            this.allWeeklyExhausted = allWeeklyExhausted;
            this.willConsumeBalance = willConsumeBalance;
        }
    }

    public static final class QuotaDecision {
        public final String action;
        public final long recommendedAccountId;
        public final int weeklyAvailableCount;
        public final int balanceAvailableCount;
        public final long earliestResetAtMs;
        public final String reason;

        public QuotaDecision(String action, long recommendedAccountId, int weeklyAvailableCount,
                             int balanceAvailableCount, long earliestResetAtMs, String reason) {
            this.action = action;
            this.recommendedAccountId = recommendedAccountId;
            this.weeklyAvailableCount = weeklyAvailableCount;
            this.balanceAvailableCount = balanceAvailableCount;
            this.earliestResetAtMs = earliestResetAtMs;
            this.reason = reason;
        }
    }

    public static final class PoolUpdateResult {
        public final MergedAccountPool pool;
        public final List<Long> removedAccountIds;
        public final int orphanedThreadCount;

        public PoolUpdateResult(MergedAccountPool pool, List<Long> removedAccountIds, int orphanedThreadCount) {
            this.pool = pool;
            this.removedAccountIds = removedAccountIds;
            this.orphanedThreadCount = orphanedThreadCount;
        }
    }

    public static final class HandoffTurn {
        public final String role;
        public final String text;

        public HandoffTurn(String role, String text) {
            this.role = role == null ? "assistant" : role;
            this.text = text == null ? "" : text;
        }
    }

    public static final class ExtractedMediaPayload {
        public final String kind;
        public final String fileName;
        public final String mimeType;
        public final String base64Data;

        public ExtractedMediaPayload(String kind, String fileName, String mimeType, String base64Data) {
            this.kind = kind == null ? "image" : kind;
            this.fileName = fileName == null ? "" : fileName;
            this.mimeType = mimeType == null ? "" : mimeType;
            this.base64Data = base64Data == null ? "" : base64Data;
        }
    }

    public static final class SavedHandoffPackage {
        public final File directory;
        public final File transcriptFile;
        public final List<File> mediaFiles;
        public final List<String> previewDataUrls;
        public final boolean videoUsedKeyframesOnly;
        public final String promptText;
        public final String stitchedHtml;

        public SavedHandoffPackage(File directory, File transcriptFile, List<File> mediaFiles,
                                   List<String> previewDataUrls, boolean videoUsedKeyframesOnly,
                                   String promptText, String stitchedHtml) {
            this.directory = directory;
            this.transcriptFile = transcriptFile;
            this.mediaFiles = mediaFiles;
            this.previewDataUrls = previewDataUrls;
            this.videoUsedKeyframesOnly = videoUsedKeyframesOnly;
            this.promptText = promptText;
            this.stitchedHtml = stitchedHtml;
        }
    }

    private final Object gate = new Object();
    private final File rootDir;
    private final File storeFile;
    private final File mediaRootDir;
    private String activePoolId = "";
    private final List<MergedAccountPool> pools = new ArrayList<>();

    public MergedPoolStore(File rootDirectory) throws IOException {
        if (rootDirectory == null) throw new IllegalArgumentException("rootDirectory == null");
        this.rootDir = rootDirectory;
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw new IOException("Cannot create merged pool dir: " + rootDir);
        }
        this.storeFile = new File(rootDir, "merged_pools.json");
        this.mediaRootDir = new File(rootDir, "handoff_media");
        if (!mediaRootDir.exists()) //noinspection ResultOfMethodCallIgnored
            mediaRootDir.mkdirs();
        loadNoLock();
        cleanupOldMediaNoLock(System.currentTimeMillis(), null);
    }

    public File createHandoffWorkDir(String poolId) throws IOException {
        cleanupOldMediaNoLock(System.currentTimeMillis(), null);
        long stamp = System.currentTimeMillis();
        File dir = new File(new File(mediaRootDir, sanitizeId(poolId)), "ho_" + stamp + "_" + randomHex(3));
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create handoff dir: " + dir);
        return dir;
    }

    public void pruneHandoffMedia() {
        pruneHandoffMedia(System.currentTimeMillis());
    }

    public void pruneHandoffMedia(long nowMs) {
        cleanupOldMediaNoLock(nowMs, null);
    }

    public File getRootDirectory() {
        return rootDir;
    }

    public void reload() {
        synchronized (gate) {
            loadNoLock();
        }
    }

    public List<MergedAccountPool> listPools() {
        synchronized (gate) {
            List<MergedAccountPool> copy = new ArrayList<>(pools.size());
            for (MergedAccountPool p : pools) copy.add(clonePool(p));
            return copy;
        }
    }

    public MergedAccountPool getPool(String poolId) {
        if (poolId == null || poolId.isEmpty()) return null;
        synchronized (gate) {
            for (MergedAccountPool p : pools) {
                if (poolId.equals(p.id)) return clonePool(p);
            }
            return null;
        }
    }

    public MergedAccountPool findPoolForAccount(long accountId) {
        if (accountId <= 0L) return null;
        synchronized (gate) {
            for (MergedAccountPool p : pools) {
                if (p.memberAccountIds.contains(accountId)) return clonePool(p);
            }
            return null;
        }
    }

    public String getActivePoolId() {
        synchronized (gate) {
            if (activePoolId == null || activePoolId.isEmpty()) return null;
            for (MergedAccountPool p : pools) {
                if (activePoolId.equals(p.id)) return activePoolId;
            }
            return null;
        }
    }

    public void setActivePoolId(String poolId) {
        synchronized (gate) {
            if (poolId == null || poolId.isEmpty()) {
                if (!activePoolId.isEmpty()) {
                    activePoolId = "";
                    saveQuietNoLock();
                }
                return;
            }
            for (MergedAccountPool p : pools) {
                if (poolId.equals(p.id)) {
                    if (!poolId.equals(activePoolId)) {
                        activePoolId = poolId;
                        saveQuietNoLock();
                    }
                    return;
                }
            }
        }
    }

    public MergedAccountPool createPool(String name, Collection<Long> memberAccountIds) throws IOException {
        return createPool(name, memberAccountIds, System.currentTimeMillis());
    }

    public MergedAccountPool createPool(String name, Collection<Long> memberAccountIds, long nowMs) throws IOException {
        List<Long> ids = normalizeMemberIds(memberAccountIds);
        if (ids.size() < 2) throw new IllegalArgumentException("合并账号池至少需要选择 2 个账号");
        String cleanName = (name == null || name.trim().isEmpty()) ? "合并工作组" : name.trim();
        if (cleanName.length() > 24) cleanName = cleanName.substring(0, 24);

        synchronized (gate) {
            for (Long id : ids) {
                for (MergedAccountPool p : pools) {
                    if (p.memberAccountIds.contains(id)) {
                        throw new IllegalStateException("账号 #" + id + " 已在合并组「" + p.name + "」中，请先移出再合并");
                    }
                }
            }
            MergedAccountPool pool = new MergedAccountPool();
            pool.id = "pool_" + nowMs + "_" + randomHex(4);
            pool.name = cleanName;
            pool.memberAccountIds.addAll(ids);
            pool.activeAccountId = ids.get(0);
            pool.heavyMediaSticky = false;
            pool.autoHandoffOnQuota = true;
            pool.quotaPolicyVersion = CURRENT_QUOTA_POLICY_VERSION;
            pool.balanceApprovedUntilResetMs = 0L;
            pool.createdAtMs = nowMs;
            pool.updatedAtMs = nowMs;
            for (Long id : ids) pool.memberStats.put(String.valueOf(id), new PoolMemberStats());

            pools.add(pool);
            activePoolId = pool.id;
            saveNoLock();
            return clonePool(pool);
        }
    }

    public PoolUpdateResult updatePoolMembers(String poolId, String newName, Collection<Long> newMemberAccountIds) throws IOException {
        return updatePoolMembers(poolId, newName, newMemberAccountIds, null, System.currentTimeMillis());
    }

    public PoolUpdateResult updatePoolMembers(String poolId, String newName, Collection<Long> newMemberAccountIds, long nowMs) throws IOException {
        return updatePoolMembers(poolId, newName, newMemberAccountIds, null, nowMs);
    }

    public PoolUpdateResult updatePoolMembers(String poolId, String newName, Collection<Long> newMemberAccountIds,
                                              Map<Long, String> accountNameSnapshots, long nowMs) throws IOException {
        List<Long> ids = normalizeMemberIds(newMemberAccountIds);
        if (ids.isEmpty()) throw new IllegalArgumentException("至少需保留 1 个账号（如需清空请直接解散合并组）");

        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) throw new IllegalStateException("合并组不存在");

            for (Long id : ids) {
                for (MergedAccountPool other : pools) {
                    if (!other.id.equals(poolId) && other.memberAccountIds.contains(id)) {
                        throw new IllegalStateException("账号 #" + id + " 已属于合并组「" + other.name + "」");
                    }
                }
            }

            List<Long> removed = new ArrayList<>();
            for (Long old : pool.memberAccountIds) {
                if (!ids.contains(old)) removed.add(old);
            }
            int orphaned = 0;
            for (MergedPoolThread t : pool.threads) {
                if (removed.contains(t.accountId)) {
                    orphaned++;
                    t.unavailableReason = REASON_MEMBER_REMOVED;
                    t.unavailableAtMs = nowMs;
                    if (accountNameSnapshots != null) {
                        String snap = accountNameSnapshots.get(t.accountId);
                        if (snap != null && !snap.trim().isEmpty()) t.accountNameSnapshot = snap.trim();
                    }
                } else if (ids.contains(t.accountId) && REASON_MEMBER_REMOVED.equals(t.unavailableReason)) {
                    t.unavailableReason = "";
                    t.unavailableAtMs = 0L;
                }
            }

            if (newName != null && !newName.trim().isEmpty()) {
                String trimmed = newName.trim();
                pool.name = trimmed.length() > 24 ? trimmed.substring(0, 24) : trimmed;
            }
            pool.memberAccountIds = new ArrayList<>(ids);
            for (Long id : ids) {
                String key = String.valueOf(id);
                if (!pool.memberStats.containsKey(key)) pool.memberStats.put(key, new PoolMemberStats());
            }
            for (Long rem : removed) pool.memberStats.remove(String.valueOf(rem));
            if (!ids.contains(pool.activeAccountId)) pool.activeAccountId = ids.get(0);
            pool.updatedAtMs = nowMs;
            saveNoLock();
            return new PoolUpdateResult(clonePool(pool), removed, orphaned);
        }
    }

    public boolean renamePool(String poolId, String newName) {
        if (poolId == null || poolId.isEmpty() || newName == null || newName.trim().isEmpty()) return false;
        String trimmed = newName.trim();
        if (trimmed.length() > 24) trimmed = trimmed.substring(0, 24);
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return false;
            if (trimmed.equals(pool.name)) return true;
            pool.name = trimmed;
            pool.updatedAtMs = System.currentTimeMillis();
            try {
                saveNoLock();
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    public boolean updatePoolConfig(String poolId, String name, String avatar, boolean hasImage,
                                    String proxy, boolean forceProxy, List<String> tags, String shortcutToken) {
        if (poolId == null || poolId.isEmpty()) return false;
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return false;
            if (name != null && !name.trim().isEmpty()) {
                String trimmed = name.trim();
                pool.name = trimmed.length() > 24 ? trimmed.substring(0, 24) : trimmed;
            }
            pool.avatar = avatar == null ? "" : avatar.trim();
            pool.hasImage = hasImage;
            pool.proxy = proxy == null ? "" : proxy.trim();
            pool.forceProxy = forceProxy;
            pool.tags = new ArrayList<>();
            if (tags != null) {
                for (String t : tags) {
                    if (t == null) continue;
                    String s = t.trim();
                    if (!s.isEmpty()) pool.tags.add(s.length() > 8 ? s.substring(0, 8) : s);
                }
            }
            if (shortcutToken != null) pool.shortcutToken = shortcutToken;
            pool.updatedAtMs = System.currentTimeMillis();
            try {
                saveNoLock();
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    public boolean deletePool(String poolId) {
        synchronized (gate) {
            for (int i = 0; i < pools.size(); i++) {
                if (pools.get(i).id.equals(poolId)) {
                    pools.remove(i);
                    if (poolId.equals(activePoolId)) activePoolId = "";
                    saveQuietNoLock();
                    return true;
                }
            }
            return false;
        }
    }

    public void removeDeletedAccount(long accountId) {
        removeDeletedAccount(accountId, null);
    }

    public void removeDeletedAccount(long accountId, String accountNameSnapshot) {
        if (accountId <= 0L) return;
        long now = System.currentTimeMillis();
        synchronized (gate) {
            boolean changed = false;
            for (int i = pools.size() - 1; i >= 0; i--) {
                MergedAccountPool p = pools.get(i);
                boolean wasMember = p.memberAccountIds.remove(Long.valueOf(accountId));
                boolean markedThread = false;
                for (MergedPoolThread t : p.threads) {
                    if (t.accountId == accountId) {
                        t.unavailableReason = REASON_ACCOUNT_DELETED;
                        t.unavailableAtMs = now;
                        if (accountNameSnapshot != null && !accountNameSnapshot.trim().isEmpty()) {
                            t.accountNameSnapshot = accountNameSnapshot.trim();
                        }
                        markedThread = true;
                    }
                }
                if (!wasMember && !markedThread) continue;
                changed = true;
                p.memberStats.remove(String.valueOf(accountId));
                if (p.memberAccountIds.isEmpty()) {
                    if (p.id.equals(activePoolId)) activePoolId = "";
                    pools.remove(i);
                } else {
                    if (p.activeAccountId == accountId) p.activeAccountId = p.memberAccountIds.get(0);
                    p.updatedAtMs = now;
                }
            }
            if (changed) saveQuietNoLock();
        }
    }

    public int markAccountThreadsUnavailable(String poolId, long accountId, String reason, String accountNameSnapshot, long nowMs) {
        if (accountId <= 0L || reason == null || reason.isEmpty()) return 0;
        synchronized (gate) {
            int count = 0;
            for (MergedAccountPool p : pools) {
                if (poolId != null && !poolId.isEmpty() && !poolId.equals(p.id)) continue;
                boolean touched = false;
                for (MergedPoolThread t : p.threads) {
                    if (t.accountId != accountId) continue;
                    // 已移出/已删除具有更高优先级，不降级覆盖
                    if (REASON_ACCOUNT_DELETED.equals(t.unavailableReason)) continue;
                    if (REASON_MEMBER_REMOVED.equals(t.unavailableReason) && !REASON_ACCOUNT_DELETED.equals(reason)) continue;
                    if (!reason.equals(t.unavailableReason)) {
                        t.unavailableReason = reason;
                        t.unavailableAtMs = nowMs;
                        touched = true;
                        count++;
                    }
                    if (accountNameSnapshot != null && !accountNameSnapshot.trim().isEmpty()) {
                        t.accountNameSnapshot = accountNameSnapshot.trim();
                    }
                }
                if (touched) p.updatedAtMs = nowMs;
            }
            if (count > 0) saveQuietNoLock();
            return count;
        }
    }

    public int clearAccountThreadsUnavailable(String poolId, long accountId, String onlyReason) {
        if (accountId <= 0L) return 0;
        synchronized (gate) {
            int count = 0;
            for (MergedAccountPool p : pools) {
                if (poolId != null && !poolId.isEmpty() && !poolId.equals(p.id)) continue;
                if (!p.memberAccountIds.contains(accountId)) continue;
                for (MergedPoolThread t : p.threads) {
                    if (t.accountId != accountId || t.unavailableReason.isEmpty()) continue;
                    if (onlyReason != null && !onlyReason.isEmpty() && !onlyReason.equals(t.unavailableReason)) continue;
                    t.unavailableReason = "";
                    t.unavailableAtMs = 0L;
                    count++;
                }
            }
            if (count > 0) saveQuietNoLock();
            return count;
        }
    }

    public boolean markThreadUnavailable(String poolId, long accountId, String chatUrl, String reason,
                                         String accountNameSnapshot, long nowMs) {
        String normUrl = normalizeChatUrl(chatUrl);
        if (normUrl.isEmpty() || reason == null || reason.isEmpty()) return false;
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return false;
            for (MergedPoolThread t : pool.threads) {
                if (t.accountId == accountId && t.chatUrl.equalsIgnoreCase(normUrl)) {
                    t.unavailableReason = reason;
                    t.unavailableAtMs = nowMs;
                    if (accountNameSnapshot != null && !accountNameSnapshot.trim().isEmpty()) {
                        t.accountNameSnapshot = accountNameSnapshot.trim();
                    }
                    pool.updatedAtMs = nowMs;
                    saveQuietNoLock();
                    return true;
                }
            }
            return false;
        }
    }

    public boolean removeThread(String poolId, String threadId) {
        if (poolId == null || threadId == null || threadId.isEmpty()) return false;
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return false;
            for (int i = 0; i < pool.threads.size(); i++) {
                if (threadId.equals(pool.threads.get(i).id)) {
                    pool.threads.remove(i);
                    pool.updatedAtMs = System.currentTimeMillis();
                    saveQuietNoLock();
                    return true;
                }
            }
            return false;
        }
    }

    public int removeUnavailableThreads(String poolId) {
        if (poolId == null || poolId.isEmpty()) return 0;
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return 0;
            int removed = 0;
            for (int i = pool.threads.size() - 1; i >= 0; i--) {
                MergedPoolThread t = pool.threads.get(i);
                if (t.isUnavailable() || !pool.memberAccountIds.contains(t.accountId)) {
                    pool.threads.remove(i);
                    removed++;
                }
            }
            if (removed > 0) {
                pool.updatedAtMs = System.currentTimeMillis();
                saveQuietNoLock();
            }
            return removed;
        }
    }

    public void setPoolActiveMember(String poolId, long accountId) {
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null || !pool.memberAccountIds.contains(accountId)) return;
            pool.activeAccountId = accountId;
            pool.updatedAtMs = System.currentTimeMillis();
            saveQuietNoLock();
        }
    }

    public void setHeavyMediaSticky(String poolId, boolean sticky) {
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null || pool.heavyMediaSticky == sticky) return;
            pool.heavyMediaSticky = sticky;
            pool.updatedAtMs = System.currentTimeMillis();
            saveQuietNoLock();
        }
    }

    public void setAutoHandoffOnQuota(String poolId, boolean enabled) {
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null || pool.autoHandoffOnQuota == enabled) return;
            pool.autoHandoffOnQuota = enabled;
            pool.quotaPolicyVersion = CURRENT_QUOTA_POLICY_VERSION;
            pool.updatedAtMs = System.currentTimeMillis();
            saveQuietNoLock();
        }
    }

    public void clearMemberCooldown(String poolId, long accountId) {
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return;
            PoolMemberStats st = ensureStatsNoLock(pool, accountId);
            st.cooldownUntilMs = 0L;
            st.cooldownReason = "";
            pool.updatedAtMs = System.currentTimeMillis();
            saveQuietNoLock();
        }
    }

    public boolean updateMemberQuota(String poolId, long accountId, int weeklyPercentUsed, String weeklyQuotaStatus,
                                     long weeklyResetAtMs, long topupBalance, long topupTotal,
                                     String usageLabel, String topupLabel, long nowMs) {
        if (poolId == null || poolId.isEmpty() || accountId <= 0L) return false;
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null || !pool.memberAccountIds.contains(accountId)) return false;
            PoolMemberStats st = ensureStatsNoLock(pool, accountId);
            if (weeklyPercentUsed >= 0) st.weeklyPercentUsed = Math.min(100, weeklyPercentUsed);
            if (weeklyQuotaStatus != null) st.weeklyQuotaStatus = weeklyQuotaStatus.trim();
            if (weeklyResetAtMs > nowMs) {
                st.weeklyResetAtMs = weeklyResetAtMs;
            } else if (st.weeklyResetAtMs > 0L && st.weeklyResetAtMs <= nowMs) {
                // 已过期的旧重置时间在获得最新探测后必须清零，否则 effectiveWeeklyPercent 会永远把新探测覆盖成 0%（显示周额 100%）
                st.weeklyResetAtMs = 0L;
            }
            if (topupBalance >= 0L) st.topupBalance = topupBalance;
            if (topupTotal >= 0L) st.topupTotal = topupTotal;
            if (usageLabel != null) st.usageLabel = usageLabel.trim();
            if (topupLabel != null) st.topupLabel = topupLabel.trim();
            st.quotaCheckedAtMs = nowMs;

            boolean weeklyExhaustedNow = isWeeklyExhausted(st, nowMs);
            if (!weeklyExhaustedNow && st.weeklyPercentUsed >= 0 && st.weeklyPercentUsed < 100) {
                // 周额充足或已刷新：自动解除周额/旧手动冷却，且复原为“周额优先”模式
                if ("weekly_exhausted".equals(st.cooldownReason)
                        || "auto_weekly".equals(st.cooldownReason)
                        || "quota".equals(st.cooldownReason)) {
                    st.cooldownUntilMs = 0L;
                    st.cooldownReason = "";
                }
                if (pool.balanceApprovedUntilResetMs > 0L) {
                    pool.balanceApprovedUntilResetMs = 0L;
                }
            } else if (weeklyExhaustedNow && st.topupBalance <= 0L) {
                long until = st.weeklyResetAtMs > nowMs ? st.weeklyResetAtMs : (nowMs + DEFAULT_COOLDOWN_MS);
                if (st.cooldownUntilMs < until) {
                    st.cooldownUntilMs = until;
                    st.cooldownReason = "weekly_exhausted";
                }
            }
            pool.updatedAtMs = nowMs;
            saveQuietNoLock();
            return true;
        }
    }

    public boolean approveBalanceConsumption(String poolId, long nowMs) {
        if (poolId == null || poolId.isEmpty()) return false;
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return false;
            long earliestReset = getEarliestWeeklyResetAtMs(pool, nowMs);
            pool.balanceApprovedUntilResetMs = earliestReset > nowMs
                    ? earliestReset
                    : (nowMs + 24L * 60L * 60L * 1000L);
            for (Long id : pool.memberAccountIds) {
                PoolMemberStats st = pool.memberStats.get(String.valueOf(id));
                if (st != null && st.topupBalance > 0L && "weekly_exhausted".equals(st.cooldownReason)) {
                    st.cooldownUntilMs = 0L;
                    st.cooldownReason = "";
                }
            }
            pool.updatedAtMs = nowMs;
            saveQuietNoLock();
            return true;
        }
    }

    public static boolean isExhaustedQuotaStatus(String status) {
        if (status == null || status.trim().isEmpty()) return false;
        String up = status.trim().toUpperCase(Locale.ROOT);
        return up.contains("EXHAUST") || up.contains("DEPLET") || up.contains("REACH")
                || up.contains("LIMIT") || up.contains("OUT_OF") || up.contains("INSUFFICIENT")
                || up.equals("OUT") || up.equals("EMPTY") || up.equals("ZERO") || up.equals("BLOCKED");
    }

    private static boolean hasResetSinceLastCheck(PoolMemberStats st, long nowMs) {
        return st != null
                && st.weeklyResetAtMs > 0L
                && nowMs >= st.weeklyResetAtMs
                && st.quotaCheckedAtMs < st.weeklyResetAtMs;
    }

    public static boolean isWeeklyExhausted(PoolMemberStats st, long nowMs) {
        if (st == null) return false;
        if (hasResetSinceLastCheck(st, nowMs)) return false;
        if (st.weeklyPercentUsed >= 100) return true;
        if (isExhaustedQuotaStatus(st.weeklyQuotaStatus)) return true;
        return st.cooldownUntilMs > nowMs
                && ("weekly_exhausted".equals(st.cooldownReason) || "auto_weekly".equals(st.cooldownReason));
    }

    public static boolean hasHardCooldown(PoolMemberStats st, long nowMs) {
        if (st == null || st.cooldownUntilMs <= nowMs) return false;
        return !"weekly_exhausted".equals(st.cooldownReason) && !"auto_weekly".equals(st.cooldownReason);
    }

    public static boolean hasRemainingBalance(PoolMemberStats st, long nowMs) {
        return st != null && !hasHardCooldown(st, nowMs) && st.topupBalance > 0L;
    }

    public static int classifyMemberTier(MergedAccountPool pool, long accountId, long nowMs) {
        if (pool == null) return TIER_EXHAUSTED;
        PoolMemberStats st = pool.memberStats.get(String.valueOf(accountId));
        if (hasHardCooldown(st, nowMs)) return TIER_EXHAUSTED;
        if (st == null) return TIER_WEEKLY_UNKNOWN;
        if (hasResetSinceLastCheck(st, nowMs)) return TIER_WEEKLY_AVAILABLE;
        if (isWeeklyExhausted(st, nowMs)) {
            return st.topupBalance > 0L ? TIER_BALANCE_ONLY : TIER_EXHAUSTED;
        }
        return st.weeklyPercentUsed >= 0 ? TIER_WEEKLY_AVAILABLE : TIER_WEEKLY_UNKNOWN;
    }

    public static int effectiveWeeklyPercent(PoolMemberStats st, long nowMs) {
        if (st == null) return 50;
        if (hasResetSinceLastCheck(st, nowMs)) return 0;
        return st.weeklyPercentUsed >= 0 ? st.weeklyPercentUsed : 50;
    }

    public static boolean isBalanceApproved(MergedAccountPool pool, long nowMs) {
        return pool != null && pool.balanceApprovedUntilResetMs > nowMs;
    }

    public static long getEarliestWeeklyResetAtMs(MergedAccountPool pool, long nowMs) {
        if (pool == null) return 0L;
        long earliest = 0L;
        for (Long id : pool.memberAccountIds) {
            PoolMemberStats st = pool.memberStats.get(String.valueOf(id));
            if (st != null && st.weeklyResetAtMs > nowMs) {
                if (earliest == 0L || st.weeklyResetAtMs < earliest) earliest = st.weeklyResetAtMs;
            }
        }
        return earliest;
    }

    public static int countWeeklyAvailableMembers(MergedAccountPool pool, long nowMs) {
        if (pool == null) return 0;
        int c = 0;
        for (Long id : pool.memberAccountIds) {
            if (classifyMemberTier(pool, id, nowMs) <= TIER_WEEKLY_UNKNOWN) c++;
        }
        return c;
    }

    public static int countBalanceAvailableMembers(MergedAccountPool pool, long nowMs) {
        if (pool == null) return 0;
        int c = 0;
        for (Long id : pool.memberAccountIds) {
            if (classifyMemberTier(pool, id, nowMs) == TIER_BALANCE_ONLY) c++;
        }
        return c;
    }

    public static boolean areAllWeeklyQuotasExhausted(MergedAccountPool pool, long nowMs) {
        if (pool == null || pool.memberAccountIds.isEmpty()) return false;
        return countWeeklyAvailableMembers(pool, nowMs) == 0;
    }

    /**
     * 周额最优先策略评估器：
     * 1) 当前账号仍有周额（或未探测） -> OK；
     * 2) 当前账号周额已用完/冷却，但组内另有账号有周额（或未探测） -> 无感静默切号（不弹窗、不耗余额）；
     * 3) 组内全部账号周额耗尽，且有账号含余额：未获本周期确认 -> 提醒用户将开始消耗余额；已确认 -> 优先留在当前余额号或无感切换至下一余额号；
     * 4) 全部周额与余额均不可用 -> ALL_EXHAUSTED。
     */
    public QuotaDecision evaluateQuotaAction(String poolId, long currentAccountId, long nowMs) {
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null || pool.memberAccountIds.isEmpty()) {
                return new QuotaDecision(QUOTA_ACTION_OK, currentAccountId, 0, 0, 0L, "");
            }
            int weeklyCount = countWeeklyAvailableMembers(pool, nowMs);
            int balanceCount = countBalanceAvailableMembers(pool, nowMs);
            long earliestReset = getEarliestWeeklyResetAtMs(pool, nowMs);
            int curTier = classifyMemberTier(pool, currentAccountId, nowMs);

            if (curTier <= TIER_WEEKLY_UNKNOWN) {
                return new QuotaDecision(QUOTA_ACTION_OK, currentAccountId, weeklyCount, balanceCount, earliestReset, "当前账号周额可用");
            }

            List<Long> weeklyOthers = new ArrayList<>();
            List<Long> balanceOthers = new ArrayList<>();
            for (Long id : pool.memberAccountIds) {
                if (id == currentAccountId) continue;
                int t = classifyMemberTier(pool, id, nowMs);
                if (t <= TIER_WEEKLY_UNKNOWN) weeklyOthers.add(id);
                else if (t == TIER_BALANCE_ONLY) balanceOthers.add(id);
            }

            if (!weeklyOthers.isEmpty()) {
                sortWeeklyCandidatesNoLock(pool, weeklyOthers, currentAccountId, nowMs, true);
                return new QuotaDecision(QUOTA_ACTION_SILENT_SWITCH_WEEKLY, weeklyOthers.get(0),
                        weeklyCount, balanceCount, earliestReset, "当前账号周额受限，自动切换至有周额成员");
            }

            if (curTier == TIER_BALANCE_ONLY || !balanceOthers.isEmpty()) {
                sortBalanceCandidatesNoLock(pool, balanceOthers);
                long balanceTarget = curTier == TIER_BALANCE_ONLY ? currentAccountId : balanceOthers.get(0);
                if (!isBalanceApproved(pool, nowMs)) {
                    return new QuotaDecision(QUOTA_ACTION_CONFIRM_BALANCE, balanceTarget,
                            0, balanceCount, earliestReset, "组内所有账号周额已用完，继续使用将开始消耗余额");
                }
                if (curTier == TIER_BALANCE_ONLY) {
                    return new QuotaDecision(QUOTA_ACTION_OK, currentAccountId,
                            0, balanceCount, earliestReset, "已确认使用余额模式");
                }
                return new QuotaDecision(QUOTA_ACTION_SILENT_SWITCH_BALANCE, balanceOthers.get(0),
                        0, balanceCount, earliestReset, "当前账号余额受限，自动切换至下一余额成员");
            }

            return new QuotaDecision(QUOTA_ACTION_ALL_EXHAUSTED, 0L,
                    0, 0, earliestReset, "组内所有账号周额与余额均已用完");
        }
    }

    private void sortWeeklyCandidatesNoLock(MergedAccountPool pool, List<Long> candidates,
                                            long curActive, long nowMs, boolean preferLowPercent) {
        Collections.sort(candidates, Comparator
                .comparingInt((Long id) -> classifyMemberTier(pool, id, nowMs))
                .thenComparingInt(id -> preferLowPercent ? effectiveWeeklyPercent(ensureStatsNoLock(pool, id), nowMs) : 0)
                .thenComparingInt(id -> ensureStatsNoLock(pool, id).dispatchCount)
                .thenComparingInt(id -> id == curActive ? 1 : 0)
                .thenComparingLong(id -> ensureStatsNoLock(pool, id).lastUsedAtMs)
                .thenComparingLong(id -> id));
    }

    private void sortBalanceCandidatesNoLock(MergedAccountPool pool, List<Long> candidates) {
        Collections.sort(candidates, (a, b) -> {
            PoolMemberStats sa = ensureStatsNoLock(pool, a);
            PoolMemberStats sb = ensureStatsNoLock(pool, b);
            int cmp = Long.compare(sb.topupBalance, sa.topupBalance);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(sa.dispatchCount, sb.dispatchCount);
            if (cmp != 0) return cmp;
            return Long.compare(sa.lastUsedAtMs, sb.lastUsedAtMs);
        });
    }

    public int countHealthyMembers(MergedAccountPool pool) {
        return countHealthyMembers(pool, System.currentTimeMillis());
    }

    public int countHealthyMembers(MergedAccountPool pool, long nowMs) {
        int c = 0;
        for (Long id : pool.memberAccountIds) {
            if (classifyMemberTier(pool, id, nowMs) <= TIER_BALANCE_ONLY) c++;
        }
        return c;
    }

    public static boolean isInCooldown(MergedAccountPool pool, long accountId, long nowMs) {
        return classifyMemberTier(pool, accountId, nowMs) == TIER_EXHAUSTED;
    }

    public PoolRouteResult pickAccountForNewChat(String poolId, Boolean heavyMediaStickyOverride, long nowMs) throws IOException {
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) throw new IllegalStateException("合并组不存在");
            if (pool.memberAccountIds.isEmpty()) throw new IllegalStateException("合并组内无可用账号");

            boolean sticky = heavyMediaStickyOverride != null ? heavyMediaStickyOverride : pool.heavyMediaSticky;
            List<Long> weeklyPool = new ArrayList<>();
            List<Long> balancePool = new ArrayList<>();
            for (Long id : pool.memberAccountIds) {
                int tier = classifyMemberTier(pool, id, nowMs);
                if (tier <= TIER_WEEKLY_UNKNOWN) weeklyPool.add(id);
                else if (tier == TIER_BALANCE_ONLY) balancePool.add(id);
            }

            long chosen;
            boolean allCooled;
            boolean allWeeklyExhausted;
            boolean willConsumeBalance;
            String reason;
            if (!weeklyPool.isEmpty()) {
                allCooled = false;
                allWeeklyExhausted = false;
                willConsumeBalance = false;
                long curActive = sticky ? -1L : pool.activeAccountId;
                sortWeeklyCandidatesNoLock(pool, weeklyPool, curActive, nowMs, true);
                chosen = weeklyPool.get(0);
                reason = sticky
                        ? "周额优先 · 重度媒体模式：选周额余量最足的子号并粘性驻留"
                        : "周额优先 · 均衡轮转：优先分配给周额余量最足子号";
            } else if (!balancePool.isEmpty()) {
                allCooled = false;
                allWeeklyExhausted = true;
                willConsumeBalance = true;
                sortBalanceCandidatesNoLock(pool, balancePool);
                chosen = balancePool.get(0);
                reason = "组内所有账号周额已用完，已选余额最足子号";
            } else {
                allCooled = true;
                allWeeklyExhausted = true;
                willConsumeBalance = false;
                List<Long> all = new ArrayList<>(pool.memberAccountIds);
                Collections.sort(all, Comparator
                        .comparingLong((Long id) -> {
                            PoolMemberStats st = ensureStatsNoLock(pool, id);
                            if (st.weeklyResetAtMs > nowMs && (st.cooldownUntilMs <= nowMs || st.weeklyResetAtMs < st.cooldownUntilMs)) {
                                return st.weeklyResetAtMs;
                            }
                            return st.cooldownUntilMs;
                        })
                        .thenComparingInt(id -> ensureStatsNoLock(pool, id).dispatchCount));
                chosen = all.get(0);
                reason = "组内所有子号周额与余额均在冷却中，回退最早解冷子号";
            }

            PoolMemberStats st = ensureStatsNoLock(pool, chosen);
            st.dispatchCount++;
            st.lastUsedAtMs = nowMs;
            pool.activeAccountId = chosen;
            pool.updatedAtMs = nowMs;
            saveNoLock();
            int healthyCount = weeklyPool.size() + balancePool.size();
            return new PoolRouteResult(chosen, allCooled, healthyCount, pool.memberAccountIds.size(),
                    reason, allWeeklyExhausted, willConsumeBalance);
        }
    }

    public PoolRouteResult triggerQuotaHandoff(String poolId, long fromAccountId, boolean markFromCooldown,
                                               String reason, long cooldownMs, long nowMs) throws IOException {
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) throw new IllegalStateException("合并组不存在");

            if (markFromCooldown && fromAccountId > 0L && pool.memberAccountIds.contains(fromAccountId)) {
                PoolMemberStats fromSt = ensureStatsNoLock(pool, fromAccountId);
                String cleanReason = (reason == null || reason.trim().isEmpty()) ? "quota" : reason.trim();
                boolean weeklyOnly = "weekly_exhausted".equals(cleanReason) || "auto_weekly".equals(cleanReason);
                if (weeklyOnly) {
                    if (fromSt.weeklyPercentUsed < 100) fromSt.weeklyPercentUsed = 100;
                    if (fromSt.topupBalance <= 0L) {
                        long until = fromSt.weeklyResetAtMs > nowMs
                                ? fromSt.weeklyResetAtMs
                                : (nowMs + Math.max(60_000L, cooldownMs));
                        fromSt.cooldownUntilMs = until;
                        fromSt.cooldownReason = "weekly_exhausted";
                    }
                } else {
                    long until = fromSt.weeklyResetAtMs > nowMs && fromSt.topupBalance <= 0L
                            ? Math.min(fromSt.weeklyResetAtMs, nowMs + Math.max(60_000L, cooldownMs))
                            : (nowMs + Math.max(60_000L, cooldownMs));
                    fromSt.cooldownUntilMs = until;
                    fromSt.cooldownReason = cleanReason;
                }
            }

            List<Long> others = new ArrayList<>();
            for (Long id : pool.memberAccountIds) {
                if (id != fromAccountId) others.add(id);
            }
            if (others.isEmpty()) {
                saveNoLock();
                boolean allWeekly = areAllWeeklyQuotasExhausted(pool, nowMs);
                return new PoolRouteResult(0L, true, 0, pool.memberAccountIds.size(),
                        "合并组内仅剩 1 个子号，无替补可切换", allWeekly, false);
            }

            List<Long> weeklyOthers = new ArrayList<>();
            List<Long> balanceOthers = new ArrayList<>();
            for (Long id : others) {
                int tier = classifyMemberTier(pool, id, nowMs);
                if (tier <= TIER_WEEKLY_UNKNOWN) weeklyOthers.add(id);
                else if (tier == TIER_BALANCE_ONLY) balanceOthers.add(id);
            }

            long target;
            boolean allCooled;
            boolean allWeeklyExhausted = areAllWeeklyQuotasExhausted(pool, nowMs);
            boolean willConsumeBalance;
            String routeReason;
            if (!weeklyOthers.isEmpty()) {
                allCooled = false;
                willConsumeBalance = false;
                sortWeeklyCandidatesNoLock(pool, weeklyOthers, fromAccountId, nowMs, true);
                target = weeklyOthers.get(0);
                routeReason = markFromCooldown
                        ? "周额优先：已自动切换至周额余量最足的替补子号续聊"
                        : "已切换至周额余量最足的替补子号续聊";
            } else if (!balanceOthers.isEmpty()) {
                allCooled = false;
                willConsumeBalance = true;
                sortBalanceCandidatesNoLock(pool, balanceOthers);
                target = balanceOthers.get(0);
                routeReason = "全部账号周额已用完，已切换至有余额的替补子号";
            } else {
                allCooled = true;
                willConsumeBalance = false;
                Collections.sort(others, Comparator
                        .comparingLong((Long id) -> ensureStatsNoLock(pool, id).cooldownUntilMs)
                        .thenComparingInt(id -> ensureStatsNoLock(pool, id).dispatchCount));
                target = others.get(0);
                routeReason = "其他子号均在冷却中，已回退最早解冷替补号";
            }

            PoolMemberStats st = ensureStatsNoLock(pool, target);
            st.dispatchCount++;
            st.lastUsedAtMs = nowMs;
            pool.activeAccountId = target;
            pool.updatedAtMs = nowMs;
            saveNoLock();

            int totalHealthy = countHealthyMembers(pool, nowMs);
            return new PoolRouteResult(target, allCooled, totalHealthy, pool.memberAccountIds.size(),
                    routeReason, allWeeklyExhausted, willConsumeBalance);
        }
    }

    public MergedPoolThread upsertThread(String poolId, long accountId, String chatUrl, String rawTitle,
                                         long stitchedFromAccountId, String stitchedSummary,
                                         Boolean heavyMediaSticky, long nowMs) {
        return upsertThread(poolId, accountId, null, chatUrl, rawTitle, stitchedFromAccountId, stitchedSummary, heavyMediaSticky, nowMs);
    }

    public MergedPoolThread upsertThread(String poolId, long accountId, String accountNameSnapshot,
                                         String chatUrl, String rawTitle,
                                         long stitchedFromAccountId, String stitchedSummary,
                                         Boolean heavyMediaSticky, long nowMs) {
        String normUrl = normalizeChatUrl(chatUrl);
        if (normUrl.isEmpty()) return null;
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null) return null;

            boolean isNewStub = normUrl.toLowerCase(Locale.ROOT).endsWith("/thread/new");
            MergedPoolThread existing = null;
            MergedPoolThread stubToUpgrade = null;
            for (MergedPoolThread t : pool.threads) {
                if (t.accountId != accountId) continue;
                if (t.chatUrl.equalsIgnoreCase(normUrl)) {
                    existing = t;
                } else if (!isNewStub && t.chatUrl.toLowerCase(Locale.ROOT).endsWith("/thread/new")) {
                    stubToUpgrade = t;
                }
            }
            String cleanTitle = cleanThreadTitle(rawTitle, pool.name);
            String snap = accountNameSnapshot == null ? "" : accountNameSnapshot.trim();
            if (existing != null) {
                if (stubToUpgrade != null) pool.threads.remove(stubToUpgrade);
                if (rawTitle != null && !rawTitle.trim().isEmpty()) existing.title = cleanTitle;
                if (!snap.isEmpty()) existing.accountNameSnapshot = snap;
                if (stitchedFromAccountId > 0L) {
                    existing.stitchedFromAccountId = stitchedFromAccountId;
                    existing.handoffCount++;
                }
                if (stitchedSummary != null && !stitchedSummary.trim().isEmpty()) {
                    existing.stitchedSummary = stitchedSummary.trim();
                }
                if (heavyMediaSticky != null) existing.heavyMediaSticky = heavyMediaSticky;
                if (pool.memberAccountIds.contains(accountId) && existing.isUnavailable()) {
                    existing.unavailableReason = "";
                    existing.unavailableAtMs = 0L;
                }
                existing.updatedAtMs = nowMs;
            } else if (stubToUpgrade != null) {
                existing = stubToUpgrade;
                existing.chatUrl = normUrl;
                if (rawTitle != null && !rawTitle.trim().isEmpty()) existing.title = cleanTitle;
                if (!snap.isEmpty()) existing.accountNameSnapshot = snap;
                if (stitchedFromAccountId > 0L) {
                    existing.stitchedFromAccountId = stitchedFromAccountId;
                    existing.handoffCount++;
                }
                if (stitchedSummary != null && !stitchedSummary.trim().isEmpty()) {
                    existing.stitchedSummary = stitchedSummary.trim();
                }
                if (heavyMediaSticky != null) existing.heavyMediaSticky = heavyMediaSticky;
                if (pool.memberAccountIds.contains(accountId) && existing.isUnavailable()) {
                    existing.unavailableReason = "";
                    existing.unavailableAtMs = 0L;
                }
                existing.updatedAtMs = nowMs;
            } else {
                existing = new MergedPoolThread();
                existing.id = "th_" + randomHex(4);
                existing.title = cleanTitle;
                existing.accountId = accountId;
                existing.accountNameSnapshot = snap;
                existing.chatUrl = normUrl;
                existing.heavyMediaSticky = heavyMediaSticky != null ? heavyMediaSticky : pool.heavyMediaSticky;
                existing.handoffCount = stitchedFromAccountId > 0L ? 1 : 0;
                existing.stitchedFromAccountId = stitchedFromAccountId;
                existing.stitchedSummary = stitchedSummary == null ? "" : stitchedSummary.trim();
                existing.createdAtMs = nowMs;
                existing.updatedAtMs = nowMs;
                pool.threads.add(0, existing);
            }
            trimAndSortThreadsNoLock(pool);
            pool.updatedAtMs = nowMs;
            saveQuietNoLock();
            return cloneThread(existing);
        }
    }

    public int syncScrapedThreads(String poolId, long accountId, List<MergedPoolBridgeHelper.HistoryEntry> scraped, long nowMs) {
        return syncScrapedThreads(poolId, accountId, null, scraped, nowMs);
    }

    public int syncScrapedThreads(String poolId, long accountId, String accountNameSnapshot,
                                  List<MergedPoolBridgeHelper.HistoryEntry> scraped, long nowMs) {
        if (scraped == null || scraped.isEmpty()) return 0;
        String snap = accountNameSnapshot == null ? "" : accountNameSnapshot.trim();
        synchronized (gate) {
            MergedAccountPool pool = findPoolRawNoLock(poolId);
            if (pool == null || !pool.memberAccountIds.contains(accountId)) return 0;
            int changed = 0;
            for (int i = 0; i < scraped.size(); i++) {
                MergedPoolBridgeHelper.HistoryEntry e = scraped.get(i);
                String normUrl = normalizeChatUrl(e.url);
                if (normUrl.isEmpty()) continue;
                String title = e.title == null ? "" : e.title.trim();
                if (title.isEmpty()) continue;
                if (title.length() > 64) title = title.substring(0, 64) + "…";

                MergedPoolThread existing = null;
                for (MergedPoolThread t : pool.threads) {
                    if (t.accountId == accountId && t.chatUrl.equalsIgnoreCase(normUrl)) {
                        existing = t;
                        break;
                    }
                }
                if (existing != null) {
                    if (!snap.isEmpty() && !snap.equals(existing.accountNameSnapshot)) {
                        existing.accountNameSnapshot = snap;
                        changed++;
                    }
                    if (!existing.title.equals(title) && !existing.title.startsWith("【" + pool.name + "】")) {
                        existing.title = title;
                        changed++;
                    }
                    if (existing.isUnavailable()) {
                        existing.unavailableReason = "";
                        existing.unavailableAtMs = 0L;
                        changed++;
                    }
                } else {
                    MergedPoolThread nt = new MergedPoolThread();
                    nt.id = "th_" + randomHex(4);
                    nt.title = title;
                    nt.accountId = accountId;
                    nt.accountNameSnapshot = snap;
                    nt.chatUrl = normUrl;
                    nt.createdAtMs = nowMs - (i * 1000L);
                    nt.updatedAtMs = nowMs - (i * 1000L);
                    pool.threads.add(nt);
                    changed++;
                }
            }
            if (changed > 0) {
                trimAndSortThreadsNoLock(pool);
                saveQuietNoLock();
            }
            return changed;
        }
    }

    public SavedHandoffPackage saveHandoffPackage(
            String poolId,
            String poolName,
            String fromAccountName,
            List<HandoffTurn> turns,
            List<ExtractedMediaPayload> mediaPayloads,
            boolean videoUsedKeyframesOnly,
            String userDraftInstruction,
            boolean chinese) throws IOException {
        return saveHandoffPackageWithPreSavedMedia(
                null, poolId, poolName, fromAccountName, turns,
                null, mediaPayloads, null, videoUsedKeyframesOnly, userDraftInstruction, chinese);
    }

    public SavedHandoffPackage saveHandoffPackageWithPreSavedMedia(
            File preCreatedWorkDir,
            String poolId,
            String poolName,
            String fromAccountName,
            List<HandoffTurn> turns,
            List<File> preSavedMedia,
            List<ExtractedMediaPayload> mediaPayloads,
            List<String> extraPreviewDataUrls,
            boolean videoUsedKeyframesOnly,
            String userDraftInstruction,
            boolean chinese) throws IOException {
        long nowMs = System.currentTimeMillis();
        File dir = preCreatedWorkDir;
        if (dir == null) {
            dir = createHandoffWorkDir(poolId);
        } else if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Cannot create handoff dir: " + dir);
        }

        String transcript = buildTranscriptMarkdown(poolName, fromAccountName, turns, userDraftInstruction, chinese);
        File transcriptFile = new File(dir, "handoff_context.md");
        writeUtf8(transcriptFile, transcript);

        List<File> savedMedia = new ArrayList<>();
        if (preSavedMedia != null) {
            for (File f : preSavedMedia) {
                if (f != null && f.isFile() && f.length() > 0L) savedMedia.add(f);
            }
        }
        List<String> previews = new ArrayList<>();
        if (extraPreviewDataUrls != null) {
            for (String p : extraPreviewDataUrls) {
                if (p != null && p.toLowerCase(Locale.ROOT).startsWith("data:image/") && p.length() <= 350_000 && previews.size() < 3) {
                    previews.add(p);
                }
            }
        }
        if (mediaPayloads != null) {
            int idx = savedMedia.size();
            for (ExtractedMediaPayload m : mediaPayloads) {
                if (m == null || m.base64Data.trim().isEmpty()) continue;
                idx++;
                try {
                    String pure = stripDataUrlPrefix(m.base64Data);
                    byte[] bytes = Base64.getDecoder().decode(pure);
                    if (bytes.length == 0) continue;
                    String ext = guessExtension(m.mimeType, m.fileName, m.kind);
                    String fileName = String.format(Locale.ROOT, "%02d_%s%s", idx, sanitizeFileBase(m.fileName, m.kind), ext);
                    File out = new File(dir, fileName);
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(bytes);
                    }
                    savedMedia.add(out);
                    if (("image".equals(m.kind) || "video_keyframe".equals(m.kind))
                            && previews.size() < 3 && bytes.length <= 250 * 1024) {
                        String mime = m.mimeType.isEmpty() ? "image/png" : m.mimeType;
                        previews.add("data:" + mime + ";base64," + pure);
                    }
                } catch (Exception ignored) {
                }
            }
        }

        cleanupOldMediaNoLock(nowMs, dir);

        String prompt = buildHandoffPrompt(poolName, transcript, savedMedia, videoUsedKeyframesOnly, userDraftInstruction, chinese);
        String stitchedHtml = buildStitchedHistoryHtml(poolName, fromAccountName, turns, previews, chinese);
        return new SavedHandoffPackage(dir, transcriptFile, savedMedia, previews, videoUsedKeyframesOnly, prompt, stitchedHtml);
    }

    public static String buildTranscriptMarkdown(String poolName, String fromAccountName,
                                                 List<HandoffTurn> turns, String userDraft, boolean chinese) {
        StringBuilder sb = new StringBuilder();
        sb.append(chinese
                ? "# 【" + poolName + "】跨账号续接上下文（原节点：" + fromAccountName + "）\n\n"
                : "# [" + poolName + "] Cross-Account Continuation Context (From: " + fromAccountName + ")\n\n");
        if (turns == null || turns.isEmpty()) {
            sb.append(chinese ? "（原对话无提取文本，请直接查看所附媒体文件与最新指令。）\n" : "(No prior transcript extracted.)\n");
        } else {
            int start = Math.max(0, turns.size() - 10);
            for (int i = start; i < turns.size(); i++) {
                HandoffTurn t = turns.get(i);
                String role = "user".equalsIgnoreCase(t.role)
                        ? (chinese ? "用户" : "User")
                        : (chinese ? "助手" : "Assistant");
                String body = t.text.trim();
                if (body.length() > 2000) body = body.substring(0, 2000) + "\n…(truncated)";
                sb.append("### ").append(role).append('\n').append(body).append("\n\n");
            }
        }
        if (userDraft != null && !userDraft.trim().isEmpty()) {
            sb.append(chinese ? "### 用户本次待发修改/追问\n" : "### Pending Follow-up Instruction\n")
                    .append(userDraft.trim()).append('\n');
        }
        return sb.toString();
    }

    public static String buildHandoffPrompt(String poolName, String transcriptMarkdown,
                                            List<File> savedMedia, boolean videoUsedKeyframesOnly,
                                            String userDraft, boolean chinese) {
        boolean hasMedia = savedMedia != null && !savedMedia.isEmpty();
        boolean hasDraft = userDraft != null && !userDraft.trim().isEmpty();
        StringBuilder sb = new StringBuilder();
        if (chinese) {
            if (hasDraft) {
                if (videoUsedKeyframesOnly) {
                    sb.append("请参考附件中的前序对话与视频关键帧，按以下要求继续：\n");
                } else if (hasMedia) {
                    sb.append("请结合附件中的前序对话与媒体文件继续：\n");
                } else {
                    sb.append("请参考附件中的前序对话继续：\n");
                }
                sb.append(userDraft.trim());
            } else {
                if (videoUsedKeyframesOnly) {
                    sb.append("已附上刚才的对话记录与原视频关键帧，请确认已承接并等待我的下一步修改指令。");
                } else if (hasMedia) {
                    sb.append("已附上刚才的对话记录与生成的媒体，请确认已承接并等待我的下一步指令。");
                } else {
                    sb.append("已附上刚才的对话记录，请确认已承接并等待我的下一步指令。");
                }
            }
        } else {
            if (hasDraft) {
                if (videoUsedKeyframesOnly) {
                    sb.append("Using the attached prior context and video keyframes, continue with:\n");
                } else if (hasMedia) {
                    sb.append("Continuing from the attached prior context and media:\n");
                } else {
                    sb.append("Continuing from the attached prior context:\n");
                }
                sb.append(userDraft.trim());
            } else {
                if (videoUsedKeyframesOnly) {
                    sb.append("Attached the prior context and video keyframes—please confirm and wait for my next edit.");
                } else if (hasMedia) {
                    sb.append("Attached the prior context and generated media—please confirm and wait for my next instruction.");
                } else {
                    sb.append("Attached the prior conversation context—please confirm and wait for my next instruction.");
                }
            }
        }
        return sb.toString().trim();
    }

    public static String buildStitchedHistoryHtml(String poolName, String fromAccountName,
                                                  List<HandoffTurn> turns, List<String> previewDataUrls, boolean chinese) {
        StringBuilder sb = new StringBuilder();
        if (turns != null && !turns.isEmpty()) {
            List<HandoffTurn> clean = new ArrayList<>();
            for (HandoffTurn t : turns) {
                if (t == null || t.text == null) continue;
                String b = t.text.trim();
                if (b.isEmpty() || "找不到图片".equals(b) || "Image not found".equalsIgnoreCase(b)) continue;
                clean.add(new HandoffTurn(t.role, b));
            }
            int start = Math.max(0, clean.size() - 5);
            List<HandoffTurn> selected = new ArrayList<>();
            boolean hasUser = false;
            for (int i = start; i < clean.size(); i++) {
                HandoffTurn t = clean.get(i);
                if ("user".equalsIgnoreCase(t.role)) hasUser = true;
                selected.add(t);
            }
            if (!hasUser) {
                for (int i = start - 1; i >= 0; i--) {
                    if ("user".equalsIgnoreCase(clean.get(i).role)) {
                        selected.add(0, clean.get(i));
                        break;
                    }
                }
            }
            for (HandoffTurn t : selected) {
                boolean isUser = "user".equalsIgnoreCase(t.role);
                String cls = isUser ? "muse-stitch-turn muse-stitch-user" : "muse-stitch-turn muse-stitch-assistant";
                String body = t.text;
                if (body.length() > 600) body = body.substring(0, 600) + "…";
                sb.append("<div class=\"").append(cls).append("\"><div class=\"muse-stitch-body\">")
                        .append(htmlEncode(body).replace("\n", "<br/>")).append("</div></div>");
            }
        }
        if (previewDataUrls != null && !previewDataUrls.isEmpty()) {
            sb.append("<div class=\"muse-stitch-media\">");
            for (String url : previewDataUrls) {
                if (url == null || !url.toLowerCase(Locale.ROOT).startsWith("data:image/")) continue;
                sb.append("<img src=\"").append(htmlEncode(url)).append("\" class=\"muse-stitch-thumb\"/>");
            }
            sb.append("</div>");
        }
        String divider = chinese
                ? "已承接前序对话"
                : "Continued from prior turns";
        sb.append("<div class=\"muse-stitch-divider\"><span>").append(htmlEncode(divider)).append("</span></div>");
        return sb.toString();
    }

    private MergedAccountPool findPoolRawNoLock(String poolId) {
        if (poolId == null) return null;
        for (MergedAccountPool p : pools) {
            if (poolId.equals(p.id)) return p;
        }
        return null;
    }

    private static PoolMemberStats ensureStatsNoLock(MergedAccountPool pool, long accountId) {
        String key = String.valueOf(accountId);
        PoolMemberStats st = pool.memberStats.get(key);
        if (st == null) {
            st = new PoolMemberStats();
            pool.memberStats.put(key, st);
        }
        return st;
    }

    private static List<Long> normalizeMemberIds(Collection<Long> raw) {
        List<Long> list = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        if (raw == null) return list;
        for (Long id : raw) {
            if (id != null && id > 0L && seen.add(id)) list.add(id);
        }
        return list;
    }

    private static String normalizeChatUrl(String url) {
        if (url == null || url.trim().isEmpty()) return "";
        try {
            URI u = URI.create(url.trim());
            String scheme = u.getScheme();
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return "";
            String path = u.getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) return "";
            String lower = path.toLowerCase(Locale.ROOT);
            if (!(lower.startsWith("/thread/") || lower.startsWith("/chat/") || lower.startsWith("/space/"))) {
                return "";
            }
            return scheme.toLowerCase(Locale.ROOT) + "://" + u.getAuthority() + path;
        } catch (Exception e) {
            return "";
        }
    }

    private static String cleanThreadTitle(String raw, String poolName) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty() || "muse".equalsIgnoreCase(t)) return "【" + poolName + "】新对话";
        if (t.length() > 64) t = t.substring(0, 64) + "…";
        return t;
    }

    private static void trimAndSortThreadsNoLock(MergedAccountPool pool) {
        Collections.sort(pool.threads, (a, b) -> Long.compare(b.updatedAtMs, a.updatedAtMs));
        while (pool.threads.size() > MAX_THREADS_PER_POOL) {
            pool.threads.remove(pool.threads.size() - 1);
        }
    }

    private void loadNoLock() {
        pools.clear();
        activePoolId = "";
        if (!storeFile.isFile()) return;
        try {
            String raw = readUtf8(storeFile);
            if (raw.startsWith("\uFEFF")) raw = raw.substring(1);
            JSONObject root = new JSONObject(raw);
            if (root.optInt("schemaVersion", 0) != CURRENT_SCHEMA_VERSION) return;
            activePoolId = root.optString("activePoolId", "");
            JSONArray arr = root.optJSONArray("pools");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject po = arr.optJSONObject(i);
                if (po == null) continue;
                MergedAccountPool p = new MergedAccountPool();
                p.id = po.optString("id", "");
                p.name = po.optString("name", "合并组");
                p.avatar = po.optString("avatar", "");
                p.hasImage = po.optBoolean("hasImage", false);
                p.proxy = po.optString("proxy", "");
                p.forceProxy = po.optBoolean("forceProxy", false);
                p.shortcutToken = po.optString("shortcutToken", "");
                JSONArray tagArr = po.optJSONArray("tags");
                if (tagArr != null) {
                    for (int ti = 0; ti < tagArr.length(); ti++) {
                        String tg = tagArr.optString(ti, "").trim();
                        if (!tg.isEmpty()) p.tags.add(tg);
                    }
                }
                p.activeAccountId = po.optLong("activeAccountId", 0L);
                p.heavyMediaSticky = po.optBoolean("heavyMediaSticky", false);
                p.quotaPolicyVersion = po.optInt("quotaPolicyVersion", 0);
                if (p.quotaPolicyVersion < CURRENT_QUOTA_POLICY_VERSION) {
                    // 一次性平滑升级旧工作组：默认开启无感自动切号（之后仍允许用户手动关闭）
                    p.autoHandoffOnQuota = true;
                    p.quotaPolicyVersion = CURRENT_QUOTA_POLICY_VERSION;
                } else {
                    p.autoHandoffOnQuota = po.optBoolean("autoHandoffOnQuota", true);
                }
                p.balanceApprovedUntilResetMs = po.optLong("balanceApprovedUntilResetMs", 0L);
                p.createdAtMs = po.optLong("createdAtMs", 0L);
                p.updatedAtMs = po.optLong("updatedAtMs", 0L);

                JSONArray mems = po.optJSONArray("memberAccountIds");
                if (mems != null) {
                    for (int m = 0; m < mems.length(); m++) {
                        long aid = mems.optLong(m, 0L);
                        if (aid > 0L && !p.memberAccountIds.contains(aid)) p.memberAccountIds.add(aid);
                    }
                }
                JSONObject statsObj = po.optJSONObject("memberStats");
                if (statsObj != null) {
                    Iterator<String> keys = statsObj.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        JSONObject so = statsObj.optJSONObject(k);
                        if (so == null) continue;
                        PoolMemberStats st = new PoolMemberStats();
                        st.dispatchCount = so.optInt("dispatchCount", 0);
                        st.cooldownUntilMs = so.optLong("cooldownUntilMs", 0L);
                        st.cooldownReason = so.optString("cooldownReason", "");
                        st.lastUsedAtMs = so.optLong("lastUsedAtMs", 0L);
                        st.weeklyPercentUsed = so.optInt("weeklyPercentUsed", -1);
                        st.weeklyQuotaStatus = so.optString("weeklyQuotaStatus", "");
                        st.weeklyResetAtMs = so.optLong("weeklyResetAtMs", 0L);
                        st.topupBalance = so.optLong("topupBalance", -1L);
                        st.topupTotal = so.optLong("topupTotal", -1L);
                        st.usageLabel = so.optString("usageLabel", "");
                        st.topupLabel = so.optString("topupLabel", "");
                        st.quotaCheckedAtMs = so.optLong("quotaCheckedAtMs", 0L);
                        p.memberStats.put(k, st);
                    }
                }
                JSONArray thArr = po.optJSONArray("threads");
                if (thArr != null) {
                    for (int t = 0; t < thArr.length(); t++) {
                        JSONObject to = thArr.optJSONObject(t);
                        if (to == null) continue;
                        MergedPoolThread th = new MergedPoolThread();
                        th.id = to.optString("id", "");
                        th.title = to.optString("title", "");
                        th.accountId = to.optLong("accountId", 0L);
                        th.accountNameSnapshot = to.optString("accountNameSnapshot", "");
                        th.chatUrl = to.optString("chatUrl", "");
                        th.heavyMediaSticky = to.optBoolean("heavyMediaSticky", false);
                        th.handoffCount = to.optInt("handoffCount", 0);
                        th.stitchedFromAccountId = to.optLong("stitchedFromAccountId", 0L);
                        th.stitchedSummary = to.optString("stitchedSummary", "");
                        th.unavailableReason = to.optString("unavailableReason", "");
                        th.unavailableAtMs = to.optLong("unavailableAtMs", 0L);
                        th.createdAtMs = to.optLong("createdAtMs", 0L);
                        th.updatedAtMs = to.optLong("updatedAtMs", 0L);
                        if (!normalizeChatUrl(th.chatUrl).isEmpty()) p.threads.add(th);
                    }
                }
                if (!p.id.isEmpty()) pools.add(p);
            }
        } catch (Exception ignored) {
        }
    }

    private void saveQuietNoLock() {
        try {
            saveNoLock();
        } catch (IOException ignored) {
        }
    }

    private void saveNoLock() throws IOException {
        try {
            JSONObject root = new JSONObject();
            root.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            root.put("activePoolId", activePoolId == null ? "" : activePoolId);
            JSONArray pArr = new JSONArray();
            for (MergedAccountPool p : pools) {
                JSONObject po = new JSONObject();
                po.put("id", p.id);
                po.put("name", p.name);
                po.put("avatar", p.avatar == null ? "" : p.avatar);
                po.put("hasImage", p.hasImage);
                po.put("proxy", p.proxy == null ? "" : p.proxy);
                po.put("forceProxy", p.forceProxy);
                po.put("shortcutToken", p.shortcutToken == null ? "" : p.shortcutToken);
                JSONArray tagArr = new JSONArray();
                if (p.tags != null) {
                    for (String tg : p.tags) {
                        if (tg != null && !tg.trim().isEmpty()) tagArr.put(tg.trim());
                    }
                }
                po.put("tags", tagArr);
                JSONArray mems = new JSONArray();
                for (Long id : p.memberAccountIds) mems.put(id.longValue());
                po.put("memberAccountIds", mems);
                po.put("activeAccountId", p.activeAccountId);
                po.put("heavyMediaSticky", p.heavyMediaSticky);
                po.put("autoHandoffOnQuota", p.autoHandoffOnQuota);
                po.put("quotaPolicyVersion", p.quotaPolicyVersion);
                po.put("balanceApprovedUntilResetMs", p.balanceApprovedUntilResetMs);
                po.put("createdAtMs", p.createdAtMs);
                po.put("updatedAtMs", p.updatedAtMs);

                JSONObject statsObj = new JSONObject();
                for (Map.Entry<String, PoolMemberStats> en : p.memberStats.entrySet()) {
                    JSONObject so = new JSONObject();
                    so.put("dispatchCount", en.getValue().dispatchCount);
                    so.put("cooldownUntilMs", en.getValue().cooldownUntilMs);
                    so.put("cooldownReason", en.getValue().cooldownReason);
                    so.put("lastUsedAtMs", en.getValue().lastUsedAtMs);
                    so.put("weeklyPercentUsed", en.getValue().weeklyPercentUsed);
                    so.put("weeklyQuotaStatus", en.getValue().weeklyQuotaStatus == null ? "" : en.getValue().weeklyQuotaStatus);
                    so.put("weeklyResetAtMs", en.getValue().weeklyResetAtMs);
                    so.put("topupBalance", en.getValue().topupBalance);
                    so.put("topupTotal", en.getValue().topupTotal);
                    so.put("usageLabel", en.getValue().usageLabel == null ? "" : en.getValue().usageLabel);
                    so.put("topupLabel", en.getValue().topupLabel == null ? "" : en.getValue().topupLabel);
                    so.put("quotaCheckedAtMs", en.getValue().quotaCheckedAtMs);
                    statsObj.put(en.getKey(), so);
                }
                po.put("memberStats", statsObj);

                JSONArray thArr = new JSONArray();
                for (MergedPoolThread t : p.threads) {
                    JSONObject to = new JSONObject();
                    to.put("id", t.id);
                    to.put("title", t.title);
                    to.put("accountId", t.accountId);
                    to.put("accountNameSnapshot", t.accountNameSnapshot == null ? "" : t.accountNameSnapshot);
                    to.put("chatUrl", t.chatUrl);
                    to.put("heavyMediaSticky", t.heavyMediaSticky);
                    to.put("handoffCount", t.handoffCount);
                    to.put("stitchedFromAccountId", t.stitchedFromAccountId);
                    to.put("stitchedSummary", t.stitchedSummary);
                    to.put("unavailableReason", t.unavailableReason == null ? "" : t.unavailableReason);
                    to.put("unavailableAtMs", t.unavailableAtMs);
                    to.put("createdAtMs", t.createdAtMs);
                    to.put("updatedAtMs", t.updatedAtMs);
                    thArr.put(to);
                }
                po.put("threads", thArr);
                pArr.put(po);
            }
            root.put("pools", pArr);

            File tmp = new File(rootDir, "merged_pools.json.tmp." + randomHex(4));
            writeUtf8(tmp, root.toString(2));
            if (!tmp.renameTo(storeFile)) {
                //noinspection ResultOfMethodCallIgnored
                if (storeFile.exists()) storeFile.delete();
                if (!tmp.renameTo(storeFile)) throw new IOException("Failed to write merged_pools.json");
            }
        } catch (JSONException ex) {
            throw new IOException("Serialize merged_pools.json failed", ex);
        }
    }

    private void cleanupOldMediaNoLock(long nowMs, File protectedDir) {
        try {
            File[] pDirs = mediaRootDir.listFiles();
            if (pDirs == null) return;
            long cutoff = nowMs - HANDOFF_MEDIA_TTL_MS;
            List<File> allRemaining = new ArrayList<>();
            for (File pd : pDirs) {
                if (pd == null || !pd.isDirectory()) continue;
                File[] hoDirs = pd.listFiles();
                if (hoDirs == null) continue;
                List<File> poolValid = new ArrayList<>();
                for (File hd : hoDirs) {
                    if (hd == null) continue;
                    if (protectedDir != null && hd.equals(protectedDir)) {
                        poolValid.add(hd);
                        continue;
                    }
                    if (hd.lastModified() < cutoff) {
                        deleteRec(hd);
                    } else {
                        poolValid.add(hd);
                    }
                }
                Collections.sort(poolValid, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (int i = MAX_HANDOFF_DIRS_PER_POOL; i < poolValid.size(); i++) {
                    File victim = poolValid.get(i);
                    if (protectedDir != null && victim.equals(protectedDir)) continue;
                    deleteRec(victim);
                }
                for (int i = 0; i < Math.min(MAX_HANDOFF_DIRS_PER_POOL, poolValid.size()); i++) {
                    if (poolValid.get(i).exists()) allRemaining.add(poolValid.get(i));
                }
            }
            long totalBytes = 0L;
            Map<File, Long> sizes = new HashMap<>();
            for (File d : allRemaining) {
                long sz = dirSizeBytes(d);
                sizes.put(d, sz);
                totalBytes += sz;
            }
            if (totalBytes > MAX_HANDOFF_TOTAL_BYTES) {
                Collections.sort(allRemaining, Comparator.comparingLong(File::lastModified));
                for (File d : allRemaining) {
                    if (totalBytes <= MAX_HANDOFF_TOTAL_BYTES) break;
                    if (protectedDir != null && d.equals(protectedDir)) continue;
                    deleteRec(d);
                    Long sz = sizes.get(d);
                    if (sz != null) totalBytes -= sz;
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static long dirSizeBytes(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        File[] children = f.listFiles();
        if (children == null) return 0L;
        long sum = 0L;
        for (File c : children) sum += dirSizeBytes(c);
        return sum;
    }

    public static String guessExtensionForMedia(String mime, String fileName, String kind) {
        return guessExtension(mime, fileName, kind);
    }

    public static String sanitizeMediaBase(String fileName, String fallback) {
        return sanitizeFileBase(fileName, fallback);
    }

    /** 阅后即焚：目标账号成功接管媒体后立即删除临时大媒体文件，仅保留极小上下文或清理空目录。 */
    public static int deleteTempMediaFiles(Collection<File> files) {
        if (files == null || files.isEmpty()) return 0;
        int deleted = 0;
        Set<File> parents = new HashSet<>();
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            File p = f.getParentFile();
            if (f.delete()) {
                deleted++;
                if (p != null) parents.add(p);
            }
        }
        for (File p : parents) {
            File[] rem = p.listFiles();
            if (rem != null && rem.length == 0) {
                //noinspection ResultOfMethodCallIgnored
                p.delete();
            }
        }
        return deleted;
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRec(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void writeUtf8(File f, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
    }

    private static String readUtf8(File f) throws IOException {
        try (InputStream in = new FileInputStream(f); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String stripDataUrlPrefix(String b64) {
        int idx = b64.toLowerCase(Locale.ROOT).indexOf("base64,");
        return idx >= 0 ? b64.substring(idx + 7) : b64;
    }

    private static String guessExtension(String mime, String fileName, String kind) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (m.contains("webp")) return ".webp";
        if (m.contains("jpeg") || m.contains("jpg")) return ".jpg";
        if (m.contains("gif")) return ".gif";
        if (m.contains("png")) return ".png";
        if (m.contains("webm")) return ".webm";
        if (m.contains("quicktime")) return ".mov";
        if (m.contains("mp4")) return ".mp4";
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0) {
                String ext = fileName.substring(dot).toLowerCase(Locale.ROOT);
                if (ext.equals(".png") || ext.equals(".jpg") || ext.equals(".jpeg")
                        || ext.equals(".webp") || ext.equals(".gif") || ext.equals(".mp4")
                        || ext.equals(".webm") || ext.equals(".mov")) {
                    return ext;
                }
            }
        }
        if ("video".equals(kind)) return ".mp4";
        return ".png";
    }

    private static String sanitizeFileBase(String fileName, String fallback) {
        String raw = fileName == null ? "" : fileName;
        int dot = raw.lastIndexOf('.');
        if (dot > 0) raw = raw.substring(0, dot);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '-') sb.append(ch);
            else sb.append('_');
        }
        String res = sb.toString().replaceAll("^_+|_+$", "");
        if (res.isEmpty()) res = fallback;
        return res.length() > 32 ? res.substring(0, 32) : res;
    }

    private static String sanitizeId(String id) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < id.length(); i++) {
            char ch = id.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '-') sb.append(ch);
        }
        return sb.length() > 0 ? sb.toString() : "pool";
    }

    private static String htmlEncode(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static String randomHex(int byteLen) {
        byte[] b = new byte[byteLen];
        RNG.nextBytes(b);
        char[] out = new char[byteLen * 2];
        for (int i = 0; i < byteLen; i++) {
            int v = b[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static MergedAccountPool clonePool(MergedAccountPool p) {
        MergedAccountPool c = new MergedAccountPool();
        c.id = p.id;
        c.name = p.name;
        c.avatar = p.avatar == null ? "" : p.avatar;
        c.hasImage = p.hasImage;
        c.proxy = p.proxy == null ? "" : p.proxy;
        c.forceProxy = p.forceProxy;
        c.tags = p.tags != null ? new ArrayList<>(p.tags) : new ArrayList<>();
        c.shortcutToken = p.shortcutToken == null ? "" : p.shortcutToken;
        c.memberAccountIds = new ArrayList<>(p.memberAccountIds);
        c.activeAccountId = p.activeAccountId;
        c.heavyMediaSticky = p.heavyMediaSticky;
        c.autoHandoffOnQuota = p.autoHandoffOnQuota;
        c.quotaPolicyVersion = p.quotaPolicyVersion;
        c.balanceApprovedUntilResetMs = p.balanceApprovedUntilResetMs;
        c.createdAtMs = p.createdAtMs;
        c.updatedAtMs = p.updatedAtMs;
        for (Map.Entry<String, PoolMemberStats> en : p.memberStats.entrySet()) {
            PoolMemberStats st = new PoolMemberStats();
            st.dispatchCount = en.getValue().dispatchCount;
            st.cooldownUntilMs = en.getValue().cooldownUntilMs;
            st.cooldownReason = en.getValue().cooldownReason;
            st.lastUsedAtMs = en.getValue().lastUsedAtMs;
            st.weeklyPercentUsed = en.getValue().weeklyPercentUsed;
            st.weeklyQuotaStatus = en.getValue().weeklyQuotaStatus == null ? "" : en.getValue().weeklyQuotaStatus;
            st.weeklyResetAtMs = en.getValue().weeklyResetAtMs;
            st.topupBalance = en.getValue().topupBalance;
            st.topupTotal = en.getValue().topupTotal;
            st.usageLabel = en.getValue().usageLabel == null ? "" : en.getValue().usageLabel;
            st.topupLabel = en.getValue().topupLabel == null ? "" : en.getValue().topupLabel;
            st.quotaCheckedAtMs = en.getValue().quotaCheckedAtMs;
            c.memberStats.put(en.getKey(), st);
        }
        for (MergedPoolThread t : p.threads) c.threads.add(cloneThread(t));
        return c;
    }

    private static MergedPoolThread cloneThread(MergedPoolThread t) {
        MergedPoolThread c = new MergedPoolThread();
        c.id = t.id;
        c.title = t.title;
        c.accountId = t.accountId;
        c.accountNameSnapshot = t.accountNameSnapshot == null ? "" : t.accountNameSnapshot;
        c.chatUrl = t.chatUrl;
        c.heavyMediaSticky = t.heavyMediaSticky;
        c.handoffCount = t.handoffCount;
        c.stitchedFromAccountId = t.stitchedFromAccountId;
        c.stitchedSummary = t.stitchedSummary;
        c.unavailableReason = t.unavailableReason == null ? "" : t.unavailableReason;
        c.unavailableAtMs = t.unavailableAtMs;
        c.createdAtMs = t.createdAtMs;
        c.updatedAtMs = t.updatedAtMs;
        return c;
    }
}
