package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 JVM 订阅额度与账本配额解码器（从 ComposerCodec 拆分，防单文件超 300 行）。
 */
public final class ComposerQuotaCodec {
    private ComposerQuotaCodec() {}

    public static ComposerModels.QuotaBrief parseLoginQuota(String json, String activeModel) {
        return parseLoginQuota(json, activeModel, false);
    }

    public static ComposerModels.QuotaBrief parseLoginQuota(String json, String activeModel, boolean isCodex) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        if (!MiniJson.bool(root, "loggedIn", false)) return ComposerModels.QuotaBrief.EMPTY;
        Map<String, Object> limits = MiniJson.asObj(root.get("limits"));
        if (limits.isEmpty()) limits = MiniJson.asObj(root.get("rateLimits"));
        if (limits.isEmpty()) return ComposerModels.QuotaBrief.EMPTY;
        Map<String, Object> rl = MiniJson.asObj(limits.get("rateLimits"));
        Map<String, Object> src = rl.isEmpty() ? limits : rl;

        double fh = firstBucketPct(src, "fiveHour", "5h", "five_hour", "primary");
        double sd = firstBucketPct(src, "sevenDay", "7d", "seven_day", "weekly", "secondary");
        double maxPct = Math.max(fh, sd);
        StringBuilder parts = new StringBuilder();
        List<ComposerModels.QuotaBucket> buckets = new ArrayList<>();

        List<Object> groups = MiniJson.asArr(limits.get("groups"));
        boolean multi = groups.size() > 1;
        String mLow = activeModel == null ? "" : activeModel.trim().toLowerCase(Locale.ROOT);
        String wantKey = mLow.isEmpty() ? "" : ((mLow.startsWith("claude") || mLow.startsWith("gpt")) ? "3p" : "gemini");
        double primFh = -1.0, primSd = -1.0;
        boolean foundWant = false;
        for (Object go : groups) {
            Map<String, Object> g = MiniJson.asObj(go);
            Map<String, Object> gFhObj = firstObj(g, "fiveHour", "5h");
            Map<String, Object> gSdObj = firstObj(g, "sevenDay", "7d");
            double gFh = extractBucketPct(gFhObj), gSd = extractBucketPct(gSdObj);
            if (gFh < 0.0 && gSd < 0.0) continue;
            String gKey = MiniJson.str(g, "key", "g");
            String gName = MiniJson.str(g, "shortName", MiniJson.str(g, "name", gKey));
            String pre = multi && !gName.isEmpty() ? (gName + " · ") : "";
            if (gFh >= 0.0) {
                buckets.add(new ComposerModels.QuotaBucket(gKey + "-5h", pre + "5 小时", gFh, formatResetAt(gFhObj)));
            }
            if (gSd >= 0.0) {
                buckets.add(new ComposerModels.QuotaBucket(gKey + "-wk", pre + "每周", gSd, formatResetAt(gSdObj)));
            }
            if (parts.length() > 0) parts.append('\n');
            if (!gName.isEmpty()) parts.append(gName).append(" · ");
            if (gFh >= 0.0) parts.append("5 小时 ").append(Math.round(gFh)).append('%');
            if (gFh >= 0.0 && gSd >= 0.0) parts.append(" · ");
            if (gSd >= 0.0) parts.append("每周 ").append(Math.round(gSd)).append('%');
            boolean match = wantKey.isEmpty() ? "gemini".equalsIgnoreCase(gKey) : wantKey.equalsIgnoreCase(gKey);
            if (!foundWant && (match || (primFh < 0.0 && primSd < 0.0))) {
                primFh = gFh; primSd = gSd; foundWant = match;
            }
            maxPct = Math.max(maxPct, Math.max(gFh, gSd));
        }
        if (!wantKey.isEmpty() && foundWant) { fh = primFh; sd = primSd; }
        else { if (fh < 0.0 && primFh >= 0.0) fh = primFh; if (sd < 0.0 && primSd >= 0.0) sd = primSd; }

        if (groups.isEmpty()) {
            for (Map.Entry<String, Object> e : src.entrySet()) {
                Map<String, Object> item = MiniJson.asObj(e.getValue());
                double pct = extractBucketPct(item);
                if (pct < 0.0) continue;
                maxPct = Math.max(maxPct, pct);
                if (parts.length() > 0) parts.append(" · ");
                String k = e.getKey();
                String dur = MiniJson.str(item, "durationLabel", "").trim();
                String lbl = ("fiveHour".equals(k) || "5h".equals(k) || "five_hour".equals(k) || "primary".equals(k) || "5h".equalsIgnoreCase(dur)) ? "5 小时"
                    : (("sevenDay".equals(k) || "7d".equals(k) || "seven_day".equals(k) || "weekly".equals(k) || "secondary".equals(k) || "7d".equalsIgnoreCase(dur) || "1w".equalsIgnoreCase(dur)) ? "每周" : k);
                parts.append(lbl).append(' ').append(Math.round(pct)).append('%');
                buckets.add(new ComposerModels.QuotaBucket(k, lbl, pct, formatResetAt(item)));
            }
            Map<String, Object> mw = MiniJson.asObj(limits.get("modelWeek"));
            for (Map.Entry<String, Object> e : mw.entrySet()) {
                Map<String, Object> item = MiniJson.asObj(e.getValue());
                double pct = extractBucketPct(item);
                if (pct < 0.0) continue;
                maxPct = Math.max(maxPct, pct);
                buckets.add(new ComposerModels.QuotaBucket("wk-" + e.getKey(), "每周 · " + e.getKey(), pct, formatResetAt(item)));
            }
        }
        int credits = parseCredits(limits, root);
        if (maxPct < 0.0 && credits < 0) return ComposerModels.QuotaBrief.EMPTY;

        String accountLabel = resolveAccountLabel(root, limits, isCodex);
        long updatedAtMs = Math.max(0L, MiniJson.numTimestampMs(limits, "updatedAt",
            MiniJson.numLong(limits, "at", MiniJson.numLong(root, "at", 0L))));
        boolean stale = MiniJson.bool(limits, "stale", false);
        String staleReason = MiniJson.str(limits, "staleReason", "");
        String shortLabel = maxPct >= 0.0 ? ("额度 " + Math.round(maxPct) + "%") : ("Credits " + credits);
        String detail = parts.length() > 0 ? parts.toString() : ("AI Credits 剩余：" + credits);
        return new ComposerModels.QuotaBrief(
            shortLabel,
            detail,
            maxPct,
            maxPct >= 80.0,
            fh,
            sd,
            accountLabel,
            updatedAtMs,
            credits,
            Collections.unmodifiableList(buckets),
            stale,
            staleReason
        );
    }

    public static ComposerModels.QuotaBrief parseBillingQuota(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        if (!MiniJson.str(root, "error", "").isEmpty()) return ComposerModels.QuotaBrief.EMPTY;
        Object bal = root.get("balance");
        if (bal instanceof Number n) {
            String cur = MiniJson.str(root, "currency", "$");
            String txt = String.format(Locale.US, "余额 %s%.2f", cur, n.doubleValue());
            return new ComposerModels.QuotaBrief(txt, txt, -1.0, n.doubleValue() < 1.0);
        }
        long todayTokens = MiniJson.numLong(root, "todayTokens", MiniJson.numLong(root, "tokens", 0L));
        if (todayTokens > 0L) {
            String lbl = todayTokens >= 1_000_000L
                ? String.format(Locale.US, "今日 %.1fM", todayTokens / 1_000_000.0)
                : String.format(Locale.US, "今日 %dk", Math.max(1L, todayTokens / 1000L));
            return new ComposerModels.QuotaBrief(lbl, "本机账本 " + lbl + " tokens", -1.0, false);
        }
        List<Object> tokRows = MiniJson.asArr(root.get("tok"));
        Map<String, Object> tokOld = MiniJson.asObj(root.get("tokOld"));
        if (!tokRows.isEmpty() || !tokOld.isEmpty()) {
            long todayStartMs = localMidnightMs();
            long todayTok = 0L, totalTok = 0L;
            for (Object rowObj : tokRows) {
                List<Object> row = MiniJson.asArr(rowObj);
                if (row.size() < 2) continue;
                long hourMs = asNonNegLong(row.get(0));
                long sum = asNonNegLong(row.get(1))
                    + (row.size() > 2 ? asNonNegLong(row.get(2)) : 0L)
                    + (row.size() > 3 ? asNonNegLong(row.get(3)) : 0L);
                totalTok += sum;
                if (hourMs + 3_600_000L > todayStartMs) todayTok += sum;
            }
            if (!tokOld.isEmpty()) {
                totalTok += Math.max(0L, MiniJson.numLong(tokOld, "in", 0L))
                    + Math.max(0L, MiniJson.numLong(tokOld, "out", 0L))
                    + Math.max(0L, MiniJson.numLong(tokOld, "cache", 0L));
            }
            if (todayTok > 0L || totalTok > 0L) {
                String tdStr = fmtCompact(todayTok);
                String allStr = fmtCompact(totalTok);
                String shortLabel = todayTok > 0L ? ("今日 " + tdStr) : ("累计 " + allStr);
                String detail = "本机账本 · 今日 " + tdStr + " · 累计 " + allStr + " tokens";
                return new ComposerModels.QuotaBrief(shortLabel, detail, -1.0, false);
            }
        }
        return ComposerModels.QuotaBrief.EMPTY;
    }

    private static long localMidnightMs() {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private static long asNonNegLong(Object v) {
        if (!(v instanceof Number n)) return 0L;
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d <= 0.0) return 0L;
        return n instanceof Long l ? Math.max(0L, l) : Math.round(d);
    }

    private static String fmtCompact(long n) {
        if (n <= 0L) return "0";
        if (n < 1_000L) return String.valueOf(n);
        if (n < 999_950L) return fmtScaled(n / 1_000.0, "k");
        if (n < 999_950_000L) return fmtScaled(n / 1_000_000.0, "M");
        return fmtScaled(n / 1_000_000_000.0, "B");
    }

    private static String fmtScaled(double val, String unit) {
        long tenths = Math.round(val * 10.0);
        return (tenths % 10L == 0L) ? ((tenths / 10L) + unit) : String.format(Locale.US, "%.1f%s", tenths / 10.0, unit);
    }

    private static String resolveAccountLabel(Map<String, Object> root, Map<String, Object> limits, boolean isCodex) {
        String explicit = MiniJson.str(root, "accountLabel", "");
        if (!explicit.isEmpty()) return explicit;
        boolean codexPayload = isCodex
            || "chatgpt".equalsIgnoreCase(MiniJson.str(root, "authMethod", ""))
            || !MiniJson.asObj(limits.get("rateLimits")).isEmpty();
        return codexPayload ? "ChatGPT 账户登录 (Codex)" : "Google Antigravity 订阅登录";
    }

    private static int parseCredits(Map<String, Object> limits, Map<String, Object> root) {
        Object cr = limits.get("credits");
        if (!(cr instanceof Number)) cr = root.get("credits");
        if (!(cr instanceof Number n)) return -1;
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d < 0.0) return -1;
        if (d >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) Math.floor(d);
    }

    private static Map<String, Object> firstObj(Map<String, Object> parent, String... keys) {
        if (parent.isEmpty()) return Collections.emptyMap();
        for (String k : keys) {
            Map<String, Object> m = MiniJson.asObj(parent.get(k));
            if (!m.isEmpty()) return m;
        }
        return Collections.emptyMap();
    }

    private static double firstBucketPct(Map<String, Object> parent, String... keys) {
        if (parent.isEmpty()) return -1.0;
        for (String k : keys) {
            double pct = extractBucketPct(MiniJson.asObj(parent.get(k)));
            if (pct >= 0.0) return pct;
        }
        return -1.0;
    }

    private static double extractBucketPct(Map<String, Object> item) {
        if (item.isEmpty()) return -1.0;
        for (String k : new String[] { "usedPercent", "used_percent", "used", "percent", "usedPct" }) {
            if (item.get(k) instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0.0) {
                return n.doubleValue();
            }
        }
        if (item.get("utilization") instanceof Number n) {
            double pct = n.doubleValue();
            return Double.isFinite(pct) && pct >= 0.0 ? (pct <= 1.0 ? pct * 100.0 : pct) : -1.0;
        }
        return -1.0;
    }

    private static String formatResetAt(Map<String, Object> item) {
        if (item.isEmpty()) return "";
        String str = MiniJson.str(item, "resetAt", "");
        if (!str.isEmpty()) return str;
        Object raw = item.get("resetsAt");
        if (raw instanceof String s && !s.isEmpty()) return s;
        if (!(raw instanceof Number n)) return "";
        long v = n.longValue();
        if (v <= 0L) return "";
        long ms = v < 10_000_000_000L ? v * 1000L : v;
        Calendar now = Calendar.getInstance();
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(ms);
        boolean sameDay = now.get(Calendar.YEAR) == cal.get(Calendar.YEAR)
            && now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR);
        int h = cal.get(Calendar.HOUR_OF_DAY);
        int m = cal.get(Calendar.MINUTE);
        if (sameDay) return String.format(Locale.ROOT, "%02d:%02d", h, m);
        return String.format(Locale.ROOT, "%d/%d %02d:%02d",
            cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH), h, m);
    }
}
