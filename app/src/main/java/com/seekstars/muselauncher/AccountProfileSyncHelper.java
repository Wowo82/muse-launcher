package com.seekstars.muselauncher;

import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 账号在线头像/名称手动同步 & 额度解析/格式化工具（纯 Java，完整 JVM 单测）。
 *
 * 1. 额度校准与展示：
 *    - 修复周额百分比（兼容 0~1 小数与 0~100 整数，并与「已使用 4% / 4% used」文案交叉校验）；
 *    - 将剩余额外额度统一格式化为 xxxB（例如「已使用 0%（剩余 310 亿个词元）」-> "31B"，"剩余 10 亿词元" -> "1B"）。
 * 2. 在线头像/名称同步（Issue #3）：
 *    - 仅在用户主动点击「同步头像与名称」按钮时执行，绝不静默覆盖用户自定义名称或头像。
 */
public final class AccountProfileSyncHelper {

    private static final Pattern RE_PCT_USED_ZH = Pattern.compile("已使用\\s*(\\d+(?:\\.\\d+)?)\\s*%");
    private static final Pattern RE_PCT_USED_EN = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*%\\s*(?:used)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_REMAIN_YI = Pattern.compile("(?:剩余|remaining\\s*:?)?\\s*(\\d+(?:[.,]\\d+)?)\\s*亿", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_REMAIN_WAN = Pattern.compile("(?:剩余|remaining\\s*:?)?\\s*(\\d+(?:[.,]\\d+)?)\\s*万", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_REMAIN_B = Pattern.compile("(\\d+(?:[.,]\\d+)?)\\s*(?:B|billion)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_REMAIN_M = Pattern.compile("(\\d+(?:[.,]\\d+)?)\\s*(?:M|million)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_REMAIN_RAW_TOKENS = Pattern.compile("(?:剩余|remaining)?\\s*(\\d[\\d,]{6,})\\s*(?:个?词元|tokens?)?", Pattern.CASE_INSENSITIVE);

    private AccountProfileSyncHelper() {
    }

    public static final class SyncedProfile {
        public final String name;
        public final String avatarDataUrl;

        public SyncedProfile(String name, String avatarDataUrl) {
            this.name = name == null ? "" : name.trim();
            this.avatarDataUrl = avatarDataUrl == null ? "" : avatarDataUrl.trim();
        }

        public boolean hasAnyData() {
            return !name.isEmpty() || !avatarDataUrl.isEmpty();
        }
    }

    public static final class QuotaSnapshot {
        public final int weeklyPercentUsed;
        public final long weeklyResetAtMs;
        public final long topupBalance;
        public final String usageLabel;
        public final String topupLabel;
        public final String discoveredActionId;

        public QuotaSnapshot(int weeklyPercentUsed, long weeklyResetAtMs, long topupBalance,
                             String usageLabel, String topupLabel) {
            this(weeklyPercentUsed, weeklyResetAtMs, topupBalance, usageLabel, topupLabel, "");
        }

        public QuotaSnapshot(int weeklyPercentUsed, long weeklyResetAtMs, long topupBalance,
                             String usageLabel, String topupLabel, String discoveredActionId) {
            this.weeklyPercentUsed = weeklyPercentUsed;
            this.weeklyResetAtMs = weeklyResetAtMs;
            this.topupBalance = topupBalance;
            this.usageLabel = usageLabel == null ? "" : usageLabel.trim();
            this.topupLabel = topupLabel == null ? "" : topupLabel.trim();
            this.discoveredActionId = discoveredActionId == null ? "" : discoveredActionId.trim();
        }
    }

    /** 侧栏展开态每个已登录账号下方的周额进度条与剩余词元展示状态。 */
    public static final class DrawerQuotaState {
        public final boolean weeklyKnown;
        /** 剩余周额百分比（0~100；未知为 -1）。 */
        public final int weeklyRemainingPercent;
        public final boolean weeklyExhausted;
        /** 周额刷新日期文案（到日，如 "12月27日刷新" / "Resets Dec 27"，未知为空串）。 */
        public final String resetDayLabel;
        /** 剩余额外词元（如 "31B"，无剩余或未探测为空串）。 */
        public final String extraQuotaB;
        public final boolean extraKnown;
        public final String weeklyLabel;
        public final String tokenLabel;

        public DrawerQuotaState(boolean weeklyKnown, int weeklyRemainingPercent, boolean weeklyExhausted,
                                String resetDayLabel, String extraQuotaB, boolean extraKnown,
                                String weeklyLabel, String tokenLabel) {
            this.weeklyKnown = weeklyKnown;
            this.weeklyRemainingPercent = weeklyRemainingPercent;
            this.weeklyExhausted = weeklyExhausted;
            this.resetDayLabel = resetDayLabel == null ? "" : resetDayLabel;
            this.extraQuotaB = extraQuotaB == null ? "" : extraQuotaB;
            this.extraKnown = extraKnown;
            this.weeklyLabel = weeklyLabel == null ? "" : weeklyLabel;
            this.tokenLabel = tokenLabel == null ? "" : tokenLabel;
        }
    }

    private static final String[] SHORT_MONTHS_EN = {
            "Jan", "Feb", "Mar", "Apr", "May", "Jun",
            "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
    };

    /** 将周额重置时间戳格式化到日（如 "12月27日刷新" / "Resets Dec 27"）；未提供或已过期返回空串。 */
    public static String formatResetDay(long weeklyResetAtMs, long nowMs, boolean chinese) {
        return formatResetDay(weeklyResetAtMs, nowMs, chinese, java.util.TimeZone.getDefault());
    }

    static String formatResetDay(long weeklyResetAtMs, long nowMs, boolean chinese, java.util.TimeZone tz) {
        if (weeklyResetAtMs <= 0L || weeklyResetAtMs <= nowMs) return "";
        java.util.Calendar cal = java.util.Calendar.getInstance(tz != null ? tz : java.util.TimeZone.getDefault());
        cal.setTimeInMillis(weeklyResetAtMs);
        int month = cal.get(java.util.Calendar.MONTH) + 1;
        int day = cal.get(java.util.Calendar.DAY_OF_MONTH);
        if (chinese) {
            return month + "月" + day + "日刷新";
        }
        String mName = (month >= 1 && month <= 12) ? SHORT_MONTHS_EN[month - 1] : String.valueOf(month);
        return "Resets " + mName + " " + day;
    }

    public static DrawerQuotaState buildDrawerQuotaState(
            int weeklyPercentUsed,
            long weeklyResetAtMs,
            boolean weeklyExhaustedOverride,
            String topupLabel,
            long topupBalance,
            long nowMs,
            boolean chinese) {
        return buildDrawerQuotaState(weeklyPercentUsed, weeklyResetAtMs, weeklyExhaustedOverride,
                topupLabel, topupBalance, nowMs, chinese, java.util.TimeZone.getDefault());
    }

    static DrawerQuotaState buildDrawerQuotaState(
            int weeklyPercentUsed,
            long weeklyResetAtMs,
            boolean weeklyExhaustedOverride,
            String topupLabel,
            long topupBalance,
            long nowMs,
            boolean chinese,
            java.util.TimeZone tz) {
        boolean weeklyKnown = weeklyPercentUsed >= 0;
        int rem = -1;
        boolean exhausted = false;
        if (weeklyKnown) {
            int effUsed = (weeklyResetAtMs > 0L && nowMs >= weeklyResetAtMs)
                    ? 0 : Math.max(0, Math.min(100, weeklyPercentUsed));
            rem = weeklyExhaustedOverride ? 0 : Math.max(0, 100 - effUsed);
            exhausted = rem == 0;
        }
        String resetDay = weeklyKnown ? formatResetDay(weeklyResetAtMs, nowMs, chinese, tz) : "";
        String extraB = formatExtraQuotaB(topupLabel, topupBalance);
        boolean extraKnown = !extraB.isEmpty() || topupBalance >= 0L || weeklyKnown;

        String weeklyLabel;
        if (!weeklyKnown) {
            weeklyLabel = chinese ? "周额 待同步" : "Weekly --";
        } else if (exhausted) {
            weeklyLabel = chinese ? "周额已用完" : "Weekly 0%";
        } else {
            weeklyLabel = chinese ? ("周额 " + rem + "%") : ("Weekly " + rem + "%");
        }
        if (!resetDay.isEmpty()) {
            weeklyLabel = weeklyLabel + " · " + resetDay;
        }

        String tokenLabel;
        if (!extraB.isEmpty()) {
            tokenLabel = chinese ? ("剩余词元 " + extraB) : ("Tokens " + extraB);
        } else if (extraKnown) {
            tokenLabel = chinese ? "剩余词元 0" : "Tokens 0";
        } else {
            tokenLabel = chinese ? "剩余词元 --" : "Tokens --";
        }

        return new DrawerQuotaState(weeklyKnown, rem, exhausted, resetDay, extraB, extraKnown, weeklyLabel, tokenLabel);
    }

    /** 从「已使用 4%」「4% used」等文案中提取已用百分比（0~100）；解析不到返回 -1。 */
    public static int parsePercentUsedFromLabel(String usageLabel) {
        if (usageLabel == null || usageLabel.trim().isEmpty()) return -1;
        String s = usageLabel.trim();
        Matcher m = RE_PCT_USED_ZH.matcher(s);
        if (!m.find()) {
            m = RE_PCT_USED_EN.matcher(s);
            if (!m.find()) return -1;
        }
        try {
            double v = Double.parseDouble(m.group(1));
            return Math.max(0, Math.min(100, (int) Math.round(v)));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * 归一化周额已使用百分比（0~100）：
     * - 若 rawPercentUsed 为 0~1 之间的小数（如 0.04），换算为 4%；
     * - 若 usageLabel 明确给出了非 0 百分比而数值为 0 或 -1，以文案为准，避免顶部错显 100%。
     */
    public static int normalizePercentUsed(double rawPercentUsed, String usageLabel) {
        int fromLabel = parsePercentUsedFromLabel(usageLabel);
        int fromNum = -1;
        if (!Double.isNaN(rawPercentUsed) && rawPercentUsed >= 0.0) {
            if (rawPercentUsed > 0.0 && rawPercentUsed < 1.0) {
                fromNum = Math.max(1, Math.min(100, (int) Math.round(rawPercentUsed * 100.0)));
            } else {
                fromNum = Math.max(0, Math.min(100, (int) Math.round(rawPercentUsed)));
            }
        }
        if (fromLabel >= 0) {
            if (fromNum < 0 || (fromNum == 0 && fromLabel > 0)) {
                return fromLabel;
            }
            if (fromNum != fromLabel) {
                return fromLabel;
            }
        }
        return fromNum;
    }

    /**
     * 将额外使用额度格式化为 xxxB（例如：
     * - "已使用 0%（剩余 310 亿个词元）" -> "31B"
     * - "剩余 10 亿词元" -> "1B"
     * - "剩余 12.5 亿个词元" -> "1.25B"
     * - "0% used (31B tokens remaining)" -> "31B"
     * - "500M tokens remaining" -> "0.5B"
     * 无剩余额外额度或未探测到返回空串 ""。
     */
    public static String formatExtraQuotaB(String topupLabel, long topupBalance) {
        Double billions = parseExtraQuotaBillions(topupLabel);
        if (billions != null) {
            return billions > 0.0 ? formatBillions(billions) : "";
        }
        if (topupBalance > 0L) {
            double b = topupBalance / 1_000_000_000.0;
            return formatBillions(b);
        }
        return "";
    }

    static Double parseExtraQuotaBillions(String topupLabel) {
        if (topupLabel == null || topupLabel.trim().isEmpty()) return null;
        String s = topupLabel.trim();
        // 优先截取括号或「剩余」后的子串，避免误匹配前面的「已使用 0%」
        String focus = s;
        int remIdx = s.indexOf("剩余");
        if (remIdx >= 0) {
            focus = s.substring(remIdx);
        } else {
            int paren = Math.max(s.indexOf('('), s.indexOf('（'));
            if (paren >= 0) focus = s.substring(paren);
        }

        Matcher mYi = RE_REMAIN_YI.matcher(focus);
        if (mYi.find()) {
            Double v = parseNumber(mYi.group(1));
            if (v != null) return v / 10.0; // 1 亿 = 0.1B
        }
        Matcher mWan = RE_REMAIN_WAN.matcher(focus);
        if (mWan.find()) {
            Double v = parseNumber(mWan.group(1));
            if (v != null) return v / 100_000.0; // 1 万 = 1e-5 B
        }
        Matcher mB = RE_REMAIN_B.matcher(focus);
        if (mB.find()) {
            return parseNumber(mB.group(1));
        }
        Matcher mM = RE_REMAIN_M.matcher(focus);
        if (mM.find()) {
            Double v = parseNumber(mM.group(1));
            if (v != null) return v / 1000.0;
        }
        Matcher mRaw = RE_REMAIN_RAW_TOKENS.matcher(focus);
        if (mRaw.find()) {
            Double v = parseNumber(mRaw.group(1));
            if (v != null) return v / 1_000_000_000.0;
        }
        return null;
    }

    private static Double parseNumber(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return Double.parseDouble(raw.replace(",", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String formatBillions(double billions) {
        if (billions <= 0.0) return "";
        if (billions < 0.01) return "<0.01B";
        int scale = billions >= 100.0 ? 0 : (billions >= 10.0 ? 1 : 2);
        BigDecimal bd = BigDecimal.valueOf(billions)
                .setScale(scale, RoundingMode.HALF_UP)
                .stripTrailingZeros();
        return bd.toPlainString() + "B";
    }

    /**
     * 格式化联合工作组顶部当前账号额度徽标：同时展示当前剩余周额与剩余额外额度（xxxB）。
     * 示例："测试2 · 周额96% · 31B"（中文）、"测试2 · 96% · 31B"（英文）。
     * 当周额与额外额度均尚未探测到时返回 null，由调用方回退到默认健康数文案。
     */
    public static String formatPoolBarMemberLabel(
            String acctName,
            int weeklyRemainPct,
            String extraB,
            boolean weeklyKnown,
            boolean weeklyExhausted,
            boolean chinese) {
        String name = (acctName == null || acctName.trim().isEmpty()) ? "Muse" : acctName.trim();
        String extra = extraB == null ? "" : extraB.trim();
        if (!weeklyKnown && extra.isEmpty()) return null;
        StringBuilder sb = new StringBuilder(name);
        if (weeklyKnown) {
            int rem = weeklyExhausted ? 0 : Math.max(0, Math.min(100, weeklyRemainPct));
            sb.append(" · ");
            if (chinese) sb.append("周额").append(rem).append('%');
            else sb.append(rem).append('%');
        }
        if (!extra.isEmpty()) {
            sb.append(" · ").append(extra);
        }
        return sb.toString();
    }

    /** 格式化抽屉账号副标题中的额度摘要（如 "周额96% · 31B"）；无探测数据时返回空串。 */
    public static String formatDrawerQuotaBadge(
            int weeklyPercentUsed,
            long weeklyResetAtMs,
            String topupLabel,
            long topupBalance,
            long nowMs,
            boolean chinese) {
        boolean weeklyKnown = weeklyPercentUsed >= 0;
        int rem = 0;
        if (weeklyKnown) {
            int effUsed = (weeklyResetAtMs > 0L && nowMs >= weeklyResetAtMs)
                    ? 0 : Math.max(0, Math.min(100, weeklyPercentUsed));
            rem = Math.max(0, 100 - effUsed);
        }
        String extraB = formatExtraQuotaB(topupLabel, topupBalance);
        if (!weeklyKnown && extraB.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if (weeklyKnown) {
            if (chinese) sb.append("周额").append(rem).append('%');
            else sb.append("Weekly ").append(rem).append('%');
        }
        if (!extraB.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(extraB);
        }
        return sb.toString();
    }

    private static final Pattern RE_STATUS_NOISE = Pattern.compile(
            "(?:空闲中?|正在预热|预热中|思考中|努力工作中|工作中|生成中|连接中|已连接|在线|离线|"
                    + "\\bidle\\b|warming\\s*up|\\bthinking\\b|\\bworking\\b|\\bgenerating\\b|\\bconnecting\\b|\\bonline\\b|\\boffline\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_BAD_PROFILE_NAME = Pattern.compile(
            "^(?:muse|meta|meta\\s*ai|meta\\s*账户|meta\\s*account|通用|设置|settings|general|chat|聊天|免费版|free|pro|plus|upgrade|升级|登录|sign\\s*in|log\\s*in|you|你)$",
            Pattern.CASE_INSENSITIVE);

    /** 清洗从 Muse 顶部角色胶囊提取到的名称：剥离「空闲中/正在预热」等状态词与图标符号，默认名 "Muse" 返回空串避免覆盖用户备注名。 */
    public static String sanitizeOnlineProfileName(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String s = RE_STATUS_NOISE.matcher(raw).replaceAll(" ");
        s = s.replaceAll("[\\u2600-\\u27BF\\u2B00-\\u2BFF\\uFE0F•●·⚡☀]+", " ");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.isEmpty() || s.length() > 24) return "";
        if (s.matches("^\\d+[:：]\\d+$")) return "";
        if (RE_BAD_PROFILE_NAME.matcher(s).matches()) return "";
        if (s.length() > 16) s = s.substring(0, 16);
        return s;
    }

    public static SyncedProfile parseProfileSyncJson(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(rawJson);
            String name = sanitizeOnlineProfileName(obj.optString("name", ""));
            String avatar = obj.optString("avatarDataUrl", "").trim();
            if (!avatar.startsWith("data:image/")) avatar = "";
            return new SyncedProfile(name, avatar);
        } catch (Exception e) {
            return null;
        }
    }

    public static QuotaSnapshot parseStandaloneQuotaJson(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(rawJson);
            String usageLabel = obj.optString("usageLabel", "");
            String topupLabel = obj.optString("topupLabel", "");
            double rawPct = obj.has("weeklyPercentUsed") ? obj.optDouble("weeklyPercentUsed", -1.0) : -1.0;
            int pct = normalizePercentUsed(rawPct, usageLabel);
            long resetAt = obj.optLong("weeklyResetAtMs", 0L);
            long topupBal = obj.optLong("topupBalance", -1L);
            String actionId = obj.optString("actionId", "").trim();
            if (pct < 0 && topupBal < 0 && topupLabel.trim().isEmpty()) return null;
            return new QuotaSnapshot(pct, resetAt, topupBal, usageLabel, topupLabel, actionId);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 用户主动点击「同步头像与名称」后执行的在线信息抓取脚本：
     * 1. 优先抓取对话页顶部中央的 Muse 角色（Hatch）头像（支持 img / blob: / canvas / video）与自定义角色名（如 Kavi）；
     * 2. 兼容旁聊/过渡态：若顶部无可见头像，回退查找 DOM 中仍挂载的同源 blob: 角色图；
     * 3. 内置最多 4 秒自动轮询等待，解决刚切号/水合期间图片尚未渲染完成导致的误报。
     */
    public static String buildExtractOnlineProfileScript() {
        return "(function(){'use strict';"
                + "function send(name,avatarDataUrl){try{if(window.MusePool&&typeof window.MusePool.onProfileSync==='function'){window.MusePool.onProfileSync(JSON.stringify({name:String(name||'').trim(),avatarDataUrl:String(avatarDataUrl||'')}));}}catch(e){}}"
                + "function cleanCandidateName(raw){"
                + "  if(!raw)return '';"
                + "  return String(raw)"
                + "    .replace(/(?:空闲中?|正在预热|预热中|思考中|努力工作中|工作中|生成中|连接中|已连接|在线|离线|\\bidle\\b|warming\\s*up|\\bthinking\\b|\\bworking\\b|\\bgenerating\\b|\\bconnecting\\b|\\bonline\\b|\\boffline\\b)/gi,' ')"
                + "    .replace(/[\\u2600-\\u27BF\\u2B00-\\u2BFF\\uFE0F•●·⚡☀]+/g,' ')"
                + "    .replace(/\\s+/g,' ').trim();"
                + "}"
                + "function isBadName(n){"
                + "  var s=cleanCandidateName(n);"
                + "  if(s.length<1||s.length>24)return true;"
                + "  if(/^\\d+[:：]\\d+$/.test(s))return true;"
                + "  return /^(muse|meta|meta\\s*ai|meta\\s*账户|meta\\s*account|通用|设置|settings|general|chat|聊天|免费版|free|pro|plus|upgrade|升级|登录|sign\\s*in|log\\s*in|you|你)$/i.test(s);"
                + "}"
                + "function isBadImg(u){"
                + "  if(!u)return true;var s=String(u);"
                + "  return s.indexOf('data:image/svg')===0||s.indexOf('favicon')!==-1;"
                + "}"
                + "function isSquareLike(w,h){if(!w||!h)return false;var r=Math.max(w/h,h/w);return r<=1.5;}"
                + "function findCompanionMedia(){"
                + "  var vw=window.innerWidth||390;"
                + "  var els=document.querySelectorAll('img,video,canvas');"
                + "  var best=null,bestScore=-1,hiddenBlob=null;"
                + "  for(var i=0;i<els.length;i++){"
                + "    var el=els[i],tag=el.tagName;"
                + "    var src=(tag==='IMG')?(el.currentSrc||el.src||''):'';"
                + "    if(tag==='IMG'){if(!src||isBadImg(src))continue;}"
                + "    if(tag==='VIDEO'&&(el.readyState<2||el.videoWidth<24||el.videoHeight<24))continue;"
                + "    if(tag==='CANVAS'&&(el.width<24||el.height<24))continue;"
                + "    var r=el.getBoundingClientRect();"
                + "    if(tag==='IMG'&&src.indexOf('blob:')===0&&el.naturalWidth>=24&&el.naturalHeight>=24&&isSquareLike(el.naturalWidth,el.naturalHeight)&&!hiddenBlob){hiddenBlob=el;}"
                + "    if(!r||r.width<24||r.height<24||r.width>200||r.height>200)continue;"
                + "    if(!isSquareLike(r.width,r.height))continue;"
                + "    var cx=r.left+r.width/2;"
                + "    var nearTop=r.top>=-10&&r.top<260;"
                + "    var nearCenter=Math.abs(cx-vw/2)<vw*0.32;"
                + "    var isBlob=(tag==='IMG'&&src.indexOf('blob:')===0);"
                + "    var inMsg=!!(el.closest&&el.closest('[data-message-item=\"true\"]'));"
                + "    if(inMsg)continue;"
                + "    var score=(nearTop?40:0)+(nearCenter?40:0)+(isBlob?25:(tag==='IMG'?10:5))+(r.width>=36&&r.width<=130?15:0);"
                + "    if(score>bestScore){bestScore=score;best=el;}"
                + "  }"
                + "  if(bestScore>=55)return best;"
                + "  return hiddenBlob;"
                + "}"
                + "function extractCompanionNameNear(el){"
                + "  if(!el)return '';"
                + "  var alt=cleanCandidateName((el.getAttribute&&el.getAttribute('alt'))||'');"
                + "  if(alt&&!isBadName(alt)&&!/avatar|profile|头像/i.test(alt))return alt;"
                + "  var ar=el.getBoundingClientRect();"
                + "  var cur=el.parentElement;"
                + "  for(var depth=0;depth<5&&cur&&cur!==document.body;depth++){"
                + "    var cr=cur.getBoundingClientRect();"
                + "    if(cr&&cr.width>0&&cr.width<=280&&cr.height<=240){"
                + "      var leaves=cur.querySelectorAll('span,div,p,strong,b,h1,h2,h3');"
                + "      for(var lj=0;lj<leaves.length;lj++){"
                + "        if(leaves[lj].children&&leaves[lj].children.length>0)continue;"
                + "        var lc=cleanCandidateName(leaves[lj].textContent||'');"
                + "        if(lc&&!isBadName(lc))return lc;"
                + "      }"
                + "      var lines=(cur.innerText||'').split(/\\r?\\n+/);"
                + "      for(var li=0;li<lines.length;li++){"
                + "        var cand=cleanCandidateName(lines[li]);"
                + "        if(cand&&!isBadName(cand))return cand;"
                + "      }"
                + "    }"
                + "    cur=cur.parentElement;"
                + "  }"
                + "  if(ar&&ar.width>0){"
                + "    var acx=ar.left+ar.width/2;"
                + "    var nodes=document.querySelectorAll('span,div,p,button,h1,h2,h3');"
                + "    for(var ei=0;ei<nodes.length;ei++){"
                + "      var nd=nodes[ei];if(nd.children&&nd.children.length>2)continue;"
                + "      if(nd.closest&&nd.closest('[data-message-item=\"true\"]'))continue;"
                + "      var er=nd.getBoundingClientRect();"
                + "      if(!er||er.width<8||er.height<8||er.height>44||er.width>220)continue;"
                + "      var ecx=er.left+er.width/2;"
                + "      if(Math.abs(ecx-acx)>90)continue;"
                + "      if(er.top<ar.top||er.top>ar.bottom+54)continue;"
                + "      var lines2=(nd.innerText||'').split(/\\r?\\n+/);"
                + "      for(var j=0;j<lines2.length;j++){"
                + "        var c2=cleanCandidateName(lines2[j]);"
                + "        if(c2&&!isBadName(c2))return c2;"
                + "      }"
                + "    }"
                + "  }"
                + "  return '';"
                + "}"
                + "function toPngDataUrlFromEl(el){"
                + "  try{"
                + "    var tag=el.tagName;"
                + "    var w=tag==='IMG'?(el.naturalWidth||el.width||0):(tag==='VIDEO'?el.videoWidth:el.width);"
                + "    var h=tag==='IMG'?(el.naturalHeight||el.height||0):(tag==='VIDEO'?el.videoHeight:el.height);"
                + "    if(w<16||h<16)return '';"
                + "    var side=Math.min(w,h);"
                + "    var sx=Math.max(0,Math.floor((w-side)/2));"
                + "    var sy=Math.max(0,Math.floor((h-side)/4));"
                + "    var sz=Math.min(256,side);"
                + "    var c=document.createElement('canvas');c.width=sz;c.height=sz;"
                + "    var ctx=c.getContext('2d');"
                + "    ctx.drawImage(el,sx,sy,side,side,0,0,sz,sz);"
                + "    var px=ctx.getImageData(Math.floor(sz/2),Math.floor(sz/2),1,1).data;"
                + "    var px2=ctx.getImageData(Math.floor(sz/3),Math.floor(sz/3),1,1).data;"
                + "    if(tag==='CANVAS'&&px[3]===0&&px2[3]===0)return '';"
                + "    return c.toDataURL('image/png');"
                + "  }catch(e){return '';}"
                + "}"
                + "function blobToDataUrl(blob){return new Promise(function(res){try{var r=new FileReader();r.onloadend=function(){res(String(r.result||''));};r.onerror=function(){res('');};r.readAsDataURL(blob);}catch(e){res('');}});}"
                + "async function attemptOnce(){"
                + "  var el=findCompanionMedia();"
                + "  if(!el)return null;"
                + "  var name=extractCompanionNameNear(el);"
                + "  var dataUrl=toPngDataUrlFromEl(el);"
                + "  if(!dataUrl&&el.tagName==='IMG'){"
                + "    var src=el.currentSrc||el.src||'';"
                + "    if(src){try{var resp=await fetch(src,{credentials:'include'});if(resp&&resp.ok){var b=await resp.blob();if(b&&b.size>0&&b.size<4*1024*1024){var du=await blobToDataUrl(b);if(du.indexOf('data:image/')===0)dataUrl=du;}}}catch(e){}}"
                + "  }"
                + "  if(dataUrl||name)return {name:name,dataUrl:dataUrl};"
                + "  return null;"
                + "}"
                + "(async function(){"
                + "  for(var tries=0;tries<9;tries++){"
                + "    var res=await attemptOnce();"
                + "    if(res){send(res.name,res.dataUrl);return;}"
                + "    if(tries<8)await new Promise(function(r){setTimeout(r,450);});"
                + "  }"
                + "  send('','');"
                + "})();})();";
    }

    /**
     * 独立账号（未加入联合工作组）的持久额度探测与监听脚本：
     * 1. 扫描 window.__next_f 初始 RSC 数据；
     * 2. 自动发现并缓存最新的 fetchSubscriptionAction Next-Action ID（兼容压缩后的 bundle 形态），
     *    并按「发现值 → 本地缓存值 → 默认值」顺序请求当前路径与根路径；
     * 3. 挂载轻量 window.fetch 拦截器 + 设置页「使用情况」DOM 监听（幂等安装），
     *    一旦 Muse 自身拉取订阅数据或打开设置页即刻实时同步并回传最新 Next-Action ID。
     */
    public static String buildStandaloneQuotaProbeScript() {
        return buildStandaloneQuotaProbeScript("");
    }

    public static String buildStandaloneQuotaProbeScript(String cachedActionId) {
        String safeCached = (cachedActionId != null && cachedActionId.trim().matches("^[0-9a-fA-F]{32,64}$"))
                ? cachedActionId.trim() : "";
        return "(function(){'use strict';"
                + "var DEFAULT_SUB_ACT='" + MergedPoolBridgeHelper.DEFAULT_SUBSCRIPTION_ACTION_ID + "';"
                + "var CACHED_SUB_ACT='" + safeCached + "';"
                + "if(CACHED_SUB_ACT&&!window.__museSubActionId)window.__museSubActionId=CACHED_SUB_ACT;"
                + "function emitQuota(pct,resetMs,tb,usageLabel,topupLabel,actId){"
                + "  try{if(window.MusePool&&typeof window.MusePool.onStandaloneQuota==='function'){"
                + "    window.MusePool.onStandaloneQuota(JSON.stringify({weeklyPercentUsed:pct,weeklyResetAtMs:resetMs||0,topupBalance:tb,usageLabel:String(usageLabel||''),topupLabel:String(topupLabel||''),actionId:String(actId||'')}));"
                + "  }}catch(e){}"
                + "}"
                + "function findSub(obj,d){"
                + "  if(!obj||typeof obj!=='object'||d>6)return null;"
                + "  if(obj.subscription&&typeof obj.subscription==='object')return obj.subscription;"
                + "  if(('usageRowValueLabel' in obj)||('topupRowValueLabel' in obj)||('topupBalance' in obj))return obj;"
                + "  if(Array.isArray(obj)){for(var i=0;i<obj.length;i++){var r=findSub(obj[i],d+1);if(r)return r;}return null;}"
                + "  var ks=Object.keys(obj);for(var j=0;j<ks.length;j++){var r2=findSub(obj[ks[j]],d+1);if(r2)return r2;}"
                + "  return null;"
                + "}"
                + "function parsePct(raw,label){"
                + "  var lm=String(label||'').match(/(\\d+(?:\\.\\d+)?)\\s*%/);"
                + "  var lp=lm?Math.max(0,Math.min(100,Math.round(parseFloat(lm[1])))):-1;"
                + "  var np=-1;if(typeof raw==='number'&&isFinite(raw)&&raw>=0){np=(raw>0&&raw<1)?Math.round(raw*100):Math.round(raw);np=Math.max(0,Math.min(100,np));}"
                + "  return lp>=0?lp:np;"
                + "}"
                + "function parseMonthDayText(txt){"
                + "  if(!txt)return 0;var s=String(txt);"
                + "  var now=new Date(),mo=-1,dy=-1;"
                + "  var mZh=s.match(/(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*日/);"
                + "  if(mZh){mo=parseInt(mZh[1],10);dy=parseInt(mZh[2],10);}"
                + "  if(mo<1){var ms={jan:1,feb:2,mar:3,apr:4,may:5,jun:6,jul:7,aug:8,sep:9,oct:10,nov:11,dec:12};"
                + "    var mEn=s.match(/\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\.?\\s+(\\d{1,2})\\b/i);"
                + "    if(mEn){mo=ms[mEn[1].toLowerCase().slice(0,3)]||-1;dy=parseInt(mEn[2],10);}"
                + "  }"
                + "  if(mo<1||mo>12||dy<1||dy>31)return 0;"
                + "  var y=now.getFullYear();var d=new Date(y,mo-1,dy,23,59,59);"
                + "  if(d.getTime()<now.getTime()-86400000)d=new Date(y+1,mo-1,dy,23,59,59);"
                + "  return d.getTime();"
                + "}"
                + "function parseResetVal(v){"
                + "  if(typeof v==='number'&&isFinite(v)&&v>0)return v<100000000000?Math.round(v*1000):Math.round(v);"
                + "  if(typeof v==='string'&&v.trim()){"
                + "    var s=v.trim();if(s.indexOf('$D')===0)s=s.slice(2);"
                + "    if(/^\\d{10,13}$/.test(s)){var n=parseInt(s,10);return n<100000000000?n*1000:n;}"
                + "    var dp=Date.parse(s);if(isFinite(dp)&&dp>0)return Math.round(dp);"
                + "    return parseMonthDayText(s);"
                + "  }"
                + "  return 0;"
                + "}"
                + "function resolveResetMs(u,sub){"
                + "  var cands=[u.resetsAt,u.resetAt,u.nextResetAt,u.periodEnd,u.windowEndsAt,u.resetTime,sub.resetsAt,sub.resetAt,sub.usageResetAt,sub.weeklyResetAt,sub.usageRowSubtitle,sub.usageRowSubLabel,sub.usageRowDescription,u.resetLabel,u.subtitle];"
                + "  for(var i=0;i<cands.length;i++){var ms=parseResetVal(cands[i]);if(ms>0)return ms;}"
                + "  return 0;"
                + "}"
                + "function emitFromSub(sub,actId){"
                + "  if(!sub||typeof sub!=='object')return false;"
                + "  var u=sub.usage||sub.weeklyUsage||sub.weekly||{};var st=String(u.state||sub.state||'');"
                + "  var uLabel=String(sub.usageRowValueLabel||u.rowValueLabel||u.label||'');"
                + "  var tLabel=String(sub.topupRowValueLabel||sub.extraUsageRowValueLabel||'');"
                + "  var rawPct=(typeof u.percentUsed==='number')?u.percentUsed:(typeof u.usedPercent==='number'?u.usedPercent:(typeof u.percentage==='number'?u.percentage:(typeof u.percent==='number'?u.percent:(typeof sub.percentUsed==='number'?sub.percentUsed:-1))));"
                + "  var pct=(st==='UNLIMITED')?0:parsePct(rawPct,uLabel);"
                + "  var resetMs=resolveResetMs(u,sub);"
                + "  var tb=(typeof sub.topupBalance==='number')?Math.max(0,Math.round(sub.topupBalance)):-1;"
                + "  if(pct>=0||tb>=0||tLabel){"
                + "    if(actId)window.__museSubActionId=actId;"
                + "    emitQuota(pct,resetMs,tb,uLabel,tLabel,actId||'');"
                + "    return true;"
                + "  }"
                + "  return false;"
                + "}"
                + "function parseRscText(txt,actId){"
                + "  if(!txt||(txt.indexOf('\"subscription\"')===-1&&txt.indexOf('usageRowValueLabel')===-1&&txt.indexOf('topupBalance')===-1))return false;"
                + "  var lines=txt.split('\\n');"
                + "  for(var i=0;i<lines.length;i++){"
                + "    var ln=lines[i];var idx=ln.indexOf('{');if(idx<0)continue;"
                + "    if(ln.indexOf('subscription')===-1&&ln.indexOf('usageRowValueLabel')===-1&&ln.indexOf('topupBalance')===-1)continue;"
                + "    try{var sub=findSub(JSON.parse(ln.slice(idx)),0);if(sub&&emitFromSub(sub,actId))return true;}catch(e){}"
                + "  }"
                + "  return false;"
                + "}"
                + "function scanNextF(){"
                + "  try{"
                + "    var chunks=window.__next_f;if(!Array.isArray(chunks))return false;"
                + "    for(var i=0;i<chunks.length;i++){"
                + "      var it=chunks[i];var s=Array.isArray(it)&&typeof it[1]==='string'?it[1]:(typeof it==='string'?it:'');"
                + "      if(s&&parseRscText(s,''))return true;"
                + "    }"
                + "  }catch(e){}"
                + "  return false;"
                + "}"
                + "function scrapeUsageDom(){"
                + "  try{"
                + "    if(document.hidden)return false;"
                + "    var txt=(document.body&&document.body.innerText)||'';"
                + "    if(!/(使用情况|周限额|额外的使用额度|Extra\\s+usage|Weekly\\s+limit)/i.test(txt))return false;"
                + "    var wm=txt.match(/(?:免费版|Pro|Plus|周限额|Weekly\\s+limit)[\\s\\S]{0,120}?(已使用\\s*\\d+(?:\\.\\d+)?%|\\d+(?:\\.\\d+)?%\\s*used)/i)||txt.match(/(已使用\\s*\\d+(?:\\.\\d+)?%|\\d+(?:\\.\\d+)?%\\s*used)/i);"
                + "    var em=txt.match(/(?:额外的使用额度|Extra\\s+usage)[\\s\\S]{0,140}?((?:已使用\\s*\\d+(?:\\.\\d+)?%\\s*[（(][^）)]+[）)])|(?:剩余\\s*\\d+(?:[.,]\\d+)?\\s*(?:亿|万|B|M)[^\\n]{0,20})|(?:\\d+(?:[.,]\\d+)?\\s*(?:B|M)\\s*tokens?\\s*remaining))/i);"
                + "    var uLabel=wm?wm[1].replace(/\\s+/g,' ').trim():'';"
                + "    var tLabel=em?em[1].replace(/\\s+/g,' ').trim():'';"
                + "    var rm=txt.match(/(?:周限额重置时间|重置时间|Resets?|Refreshes?)[：:\\s]{0,8}([^\\n]{2,24})/i);"
                + "    var resetMs=rm?parseMonthDayText(rm[1]):0;"
                + "    var pct=parsePct(-1,uLabel);"
                + "    if(pct>=0||tLabel){"
                + "      var sig=pct+'|'+resetMs+'|'+uLabel+'|'+tLabel;"
                + "      if(window.__museLastDomQuotaSig!==sig){window.__museLastDomQuotaSig=sig;emitQuota(pct,resetMs,-1,uLabel,tLabel,'');}"
                + "      return true;"
                + "    }"
                + "  }catch(e){}"
                + "  return false;"
                + "}"
                + "function readReqActionId(args){"
                + "  try{"
                + "    var init=args&&args[1];var h=init&&init.headers;"
                + "    if(h){if(typeof h.get==='function'){return h.get('Next-Action')||h.get('next-action')||'';}var ks=Object.keys(h);for(var i=0;i<ks.length;i++){if(ks[i].toLowerCase()==='next-action')return String(h[ks[i]]||'');}}"
                + "    var inp=args&&args[0];if(inp&&inp.headers&&typeof inp.headers.get==='function')return inp.headers.get('Next-Action')||inp.headers.get('next-action')||'';"
                + "  }catch(e){}"
                + "  return '';"
                + "}"
                + "if(!window.__museStandaloneQuotaHooked){"
                + "  window.__museStandaloneQuotaHooked=true;"
                + "  try{"
                + "    if(typeof window.fetch==='function'&&!window.fetch.__musePoolWrapped&&!window.fetch.__museQuotaWrapped){"
                + "      var origF=window.fetch;"
                + "      var wf=function(){"
                + "        var args=arguments;var reqAct=readReqActionId(args);"
                + "        return origF.apply(this,args).then(function(resp){"
                + "          try{if(resp&&resp.ok){var ct=(resp.headers&&resp.headers.get&&resp.headers.get('content-type'))||'';"
                + "            if(ct.indexOf('text/x-component')!==-1||ct.indexOf('application/json')!==-1){"
                + "              resp.clone().text().then(function(tx){parseRscText(tx,reqAct);}).catch(function(){});"
                + "            }"
                + "          }}catch(e){}"
                + "          return resp;"
                + "        });"
                + "      };"
                + "      wf.__museQuotaWrapped=true;wf.__museOrigFetch=origF;window.fetch=wf;"
                + "    }"
                + "  }catch(e){}"
                + "  setInterval(scrapeUsageDom,4000);"
                + "}"
                + "async function discoverAct(){"
                + "  var urls=[];var seen={};"
                + "  try{var res=performance.getEntriesByType('resource');for(var i=0;i<res.length;i++){var u=res[i]&&res[i].name||'';if(u.indexOf('/_next/static/')!==-1&&u.indexOf('.js')!==-1&&!seen[u]){seen[u]=1;urls.push(u);}}}catch(e){}"
                + "  try{var sc=document.querySelectorAll('script[src]');for(var j=0;j<sc.length;j++){var su=sc[j].src||'';if(su.indexOf('/_next/static/')!==-1&&su.indexOf('.js')!==-1&&!seen[su]){seen[su]=1;urls.push(su);}}}catch(e){}"
                + "  var re1=/createServerReference\\([\"']([0-9a-f]{32,64})[\"'][^)]{0,180}fetchSubscription/i;"
                + "  var re2=/[\"']([0-9a-f]{40,64})[\"'][^;]{0,180}fetchSubscription/i;"
                + "  var re3=/fetchSubscription[^;]{0,180}[\"']([0-9a-f]{40,64})[\"']/i;"
                + "  var rawF=(window.fetch&&window.fetch.__museOrigFetch)||window.fetch;"
                + "  for(var k=0;k<urls.length;k++){"
                + "    try{var r=await rawF(urls[k],{cache:'force-cache'});if(!r.ok)continue;var t=await r.text();if(t.indexOf('fetchSubscription')===-1)continue;"
                + "      var m=t.match(re1)||t.match(re2)||t.match(re3);"
                + "      if(m&&m[1]){window.__museSubActionId=m[1];return {id:m[1],chunks:urls.length,found:true};}"
                + "    }catch(e){}"
                + "  }"
                + "  return {id:'',chunks:urls.length,found:false};"
                + "}"
                + "async function tryPost(actId){"
                + "  var rawF=(window.fetch&&window.fetch.__museOrigFetch)||window.fetch;"
                + "  var paths=[];var p=location.pathname||'/';paths.push(p);if(p!=='/')paths.push('/');"
                + "  var lastStatus=0,lastLen=0;"
                + "  for(var i=0;i<paths.length;i++){"
                + "    try{"
                + "      var resp=await rawF(paths[i],{method:'POST',credentials:'include',headers:{'Accept':'text/x-component','Content-Type':'text/plain;charset=UTF-8','Next-Action':actId},body:'[{\"includeAgreement\":false}]'});"
                + "      lastStatus=resp?resp.status:0;"
                + "      if(!resp||!resp.ok)continue;"
                + "      var txt=await resp.text();lastLen=txt?txt.length:0;"
                + "      if(parseRscText(txt,actId))return {ok:true,status:lastStatus,len:lastLen,path:paths[i]};"
                + "    }catch(e){}"
                + "  }"
                + "  return {ok:false,status:lastStatus,len:lastLen};"
                + "}"
                + "(async function(){"
                + "  if(scrapeUsageDom())return;"
                + "  if(scanNextF())return;"
                + "  var tried={};"
                + "  async function runCand(id){if(!id||tried[id])return false;tried[id]=1;var r=await tryPost(id);return !!(r&&r.ok);}"
                + "  if(await runCand(window.__museSubActionId))return;"
                + "  if(await runCand(CACHED_SUB_ACT))return;"
                + "  var disc=await discoverAct();"
                + "  if(await runCand(disc.id))return;"
                + "  await runCand(DEFAULT_SUB_ACT);"
                + "})();})();";
    }
}
