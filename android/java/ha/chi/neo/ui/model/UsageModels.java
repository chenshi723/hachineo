package ha.chi.neo.ui.model;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure-JVM usage, monthly poster stats, quota & billing models (zero android.* / org.json.*). */
public final class UsageModels {
    private static final Pattern CLAUDE_MODEL_RE = Pattern.compile("^claude-(opus|sonnet|haiku|fable)-(\\d+)-(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern POSTER_DATE_RE = Pattern.compile("-\\d{8}$");

    private UsageModels() {}

    public record DayTotals(String dayKey, int year, int month0, int dayOfMonth, long m, long t, long tl, long inTok, long outTok, long cacheTok,
                            Set<String> sessions, Map<String, Long> modelTurns, Map<String, Long> modelTokens, Map<String, Long> sessionTokens, long[] hours24) {
        public static final DayTotals EMPTY = new DayTotals("", 0, 0, 0, 0L, 0L, 0L, 0L, 0L, 0L, Set.of(), Map.of(), Map.of(), Map.of(), new long[24]);
        public long totalTokens() { return inTok + outTok; }
        public int cacheHitPercent() { return cacheTok > 0L && inTok > 0L ? (int) Math.round(cacheTok * 100.0 / inTok) : -1; }
    }
    public record UsageData(long sinceMs, long importedMs, boolean hasImported, boolean off, boolean importing, long nowMs, String signature, Map<String, DayTotals> days) {
        public static final UsageData EMPTY = new UsageData(0L, 0L, false, false, false, 0L, "", Map.of());
    }
    public record DailyPoint(String dayKey, int year, int month0, int dayOfMonth, long tokens, long turns, long msgs) {}
    public record MonthBar(int year, int month0, long msgs) {}
    public record CalDay(int dayOfMonth, int weekdayMon0, long msgs, boolean future, boolean isToday) {}
    public record NameValue(String name, long value) {}
    public record MonthStats(int year, int month0, DayTotals tot, DayTotals prev, boolean partial, List<CalDay> cal,
                             int activeDays, int bestStreak, int topDayOfMonth, long topMsgs, int peakHour, List<NameValue> models, int daysInMonth, int firstWeekdayMon0) {
        public Integer deltaPercent() { return prev != null && prev.m() > 0L ? (int) Math.round((tot.m() - prev.m()) * 100.0 / prev.m()) : null; }
    }
    public record QuotaWindow(String id, double used, double remaining, long resetsAtSec) {
        public int usedPercentRounded() { return (int) Math.round(Math.max(0.0, used)); }
        public int barPercentClamped() { return Math.min(100, usedPercentRounded()); }
    }
    public record QuotaGroup(String key, String name, String shortName, QuotaWindow fiveHour, QuotaWindow sevenDay) {
        public String displayName() { return !shortName.isEmpty() ? shortName : (!name.isEmpty() ? name : key); }
    }
    public record LabeledWindow(String key, String groupPrefix, String windowKind, String modelSuffix, QuotaWindow window) {}
    public record QuotaLimits(long atMs, boolean stale, String staleReason, int credits, QuotaWindow fiveHour, QuotaWindow sevenDay,
                              List<QuotaGroup> groups, Map<String, QuotaWindow> modelWeek) {
        public boolean hasAnyWindow() { return fiveHour != null || sevenDay != null || !groups.isEmpty() || !modelWeek.isEmpty(); }
        public List<QuotaGroup> activeGroups() {
            List<QuotaGroup> out = new ArrayList<>(); for (QuotaGroup g : groups) if (g.sevenDay() != null || g.fiveHour() != null) out.add(g); return out;
        }
        public QuotaGroup selectGroup(String wantedKey, String curModel) {
            List<QuotaGroup> gs = activeGroups(); if (gs.isEmpty()) return null;
            String m = curModel == null ? "" : curModel.toLowerCase(Locale.ROOT);
            String defKey = (m.contains("claude") || m.contains("gpt")) ? "3p" : "gemini";
            String pick = (wantedKey != null && !wantedKey.isEmpty()) ? wantedKey : defKey;
            for (QuotaGroup g : gs) if (g.key().equals(pick)) return g;
            for (QuotaGroup g : gs) if (g.key().equals(defKey)) return g;
            return gs.get(0);
        }
        public List<LabeledWindow> windows(long nowSec) {
            List<LabeledWindow> out = new ArrayList<>(); List<QuotaGroup> gs = activeGroups();
            if (!gs.isEmpty()) {
                for (QuotaGroup g : gs) {
                    String pre = gs.size() > 1 ? g.displayName() : "";
                    if (g.fiveHour() != null) out.add(new LabeledWindow(g.key() + "-5h", pre, "5h", "", g.fiveHour()));
                    if (g.sevenDay() != null) out.add(new LabeledWindow(g.key() + "-wk", pre, "wk", "", g.sevenDay()));
                }
                return out;
            }
            if (fiveHour != null) out.add(new LabeledWindow("5h", "", "5h", "", fiveHour));
            if (sevenDay != null) out.add(new LabeledWindow("wk", "", "wk", "", sevenDay));
            for (String[] pair : new String[][] { { "opus", "Opus" }, { "sonnet", "Sonnet" } }) {
                QuotaWindow w = modelWeek.get(pair[0]);
                if (w != null && (w.resetsAtSec() <= 0L || w.resetsAtSec() > nowSec)) out.add(new LabeledWindow("wk-" + pair[0], "", "wk-model", pair[1], w));
            }
            return out;
        }
    }
    public record LoginStatus(boolean loggedIn, boolean unknown, boolean stale, String email, QuotaLimits limits) {
        public static final LoginStatus EMPTY = new LoginStatus(false, false, false, "", null);
    }
    public record BillingInfo(String id, String error, long sinceMs, long todayIn, long todayOut, long todayCache, long totalIn, long totalOut, long totalCache, boolean hasTok) {
        public long todayTotal() { return todayIn + todayOut + todayCache; }
        public boolean hasAnyData() { return hasTok || totalIn > 0L || totalOut > 0L || totalCache > 0L; }
    }

    public static UsageData parseUsage(String json) { return parseUsage(json, TimeZone.getDefault()); }
    public static UsageData parseUsage(String json, TimeZone tz) {
        return parseUsageFromObject(MiniJson.asObj(MiniJson.parse(json)), tz);
    }
    public static UsageData parseUsageFromObject(Map<String, Object> rootObj, TimeZone tz) {
        return UsageModelParsers.parseUsageFromObject(rootObj, tz);
    }

    public static DayTotals sumRange(UsageData data, Calendar startIncl, Calendar endExcl) {
        return UsageModelParsers.sumRange(data, startIncl, endExcl);
    }
    public static DayTotals todayTotals(UsageData d, long nowMs, TimeZone tz) {
        Calendar d0 = localDayStart(nowMs, tz);
        Calendar d1 = (Calendar) d0.clone();
        d1.add(Calendar.DAY_OF_MONTH, 1);
        return sumRange(d, d0, d1);
    }
    public static DayTotals currentMonthTotals(UsageData d, long nowMs, TimeZone tz) {
        Calendar d0 = localDayStart(nowMs, tz);
        Calendar d1 = (Calendar) d0.clone();
        d1.add(Calendar.DAY_OF_MONTH, 1);
        return sumRange(d, localMonthStart(d0.get(Calendar.YEAR), d0.get(Calendar.MONTH), tz), d1);
    }
    public static List<DailyPoint> last14Days(UsageData data, long nowMs, TimeZone tz) {
        Calendar d0 = localDayStart(nowMs, tz); List<DailyPoint> out = new ArrayList<>(14);
        for (int i = 0; i < 14; i++) {
            Calendar d = (Calendar) d0.clone(); d.add(Calendar.DAY_OF_MONTH, i - 13);
            int y = d.get(Calendar.YEAR), mo = d.get(Calendar.MONTH), dy = d.get(Calendar.DAY_OF_MONTH);
            String k = dayKey(y, mo, dy); DayTotals x = data == null ? null : data.days().get(k);
            out.add(new DailyPoint(k, y, mo, dy, x == null ? 0L : x.totalTokens(), x == null ? 0L : x.t(), x == null ? 0L : x.m()));
        }
        return out;
    }
    public static List<MonthBar> last12Months(UsageData data, long nowMs, TimeZone tz) {
        Calendar now = localDayStart(nowMs, tz); List<MonthBar> out = new ArrayList<>(12);
        for (int i = 0; i < 12; i++) {
            Calendar a = localMonthStart(now.get(Calendar.YEAR), now.get(Calendar.MONTH) - 11 + i, tz);
            out.add(new MonthBar(a.get(Calendar.YEAR), a.get(Calendar.MONTH), sumRange(data, a, localMonthStart(a.get(Calendar.YEAR), a.get(Calendar.MONTH) + 1, tz)).m()));
        }
        return out;
    }
    public static MonthStats monthStats(UsageData data, int year, int month0, long nowMs, TimeZone tz) {
        Calendar a = localMonthStart(year, month0, tz), b = localMonthStart(year, month0 + 1, tz), today = localDayStart(nowMs, tz), p0 = localMonthStart(year, month0 - 1, tz), pEnd = a;
        boolean partial = b.after(today) && !a.after(today);
        if (partial) { Calendar cand = (Calendar) p0.clone(); cand.add(Calendar.DAY_OF_MONTH, today.get(Calendar.DAY_OF_MONTH)); if (cand.before(a)) pEnd = cand; }
        DayTotals tot = sumRange(data, a, b), prev = sumRange(data, p0, pEnd);
        String todayKey = dayKey(today.get(Calendar.YEAR), today.get(Calendar.MONTH), today.get(Calendar.DAY_OF_MONTH));
        List<CalDay> calList = new ArrayList<>(31);
        int active = 0, streak = 0, best = 0, topDay = 0, firstWd = monBasedWeekday(a), peak = 0; long topMsgs = 0L;
        for (Calendar cur = (Calendar) a.clone(); cur.before(b); cur.add(Calendar.DAY_OF_MONTH, 1)) {
            int dy = cur.get(Calendar.DAY_OF_MONTH); String k = dayKey(cur.get(Calendar.YEAR), cur.get(Calendar.MONTH), dy);
            DayTotals x = data == null ? null : data.days().get(k); long n = x == null ? 0L : x.m();
            calList.add(new CalDay(dy, monBasedWeekday(cur), n, cur.after(today), k.equals(todayKey)));
            if (n > 0L) { active++; if (++streak > best) best = streak; if (n > topMsgs) { topMsgs = n; topDay = dy; } } else streak = 0;
        }
        for (int h = 1; h < 24; h++) if (tot.hours24()[h] > tot.hours24()[peak]) peak = h;
        return new MonthStats(a.get(Calendar.YEAR), a.get(Calendar.MONTH), tot, prev, partial, Collections.unmodifiableList(calList), active, best, topDay, topMsgs, peak, sortedTop(tot.modelTurns(), Integer.MAX_VALUE), calList.size(), firstWd);
    }
    public static List<NameValue> sortedTop(Map<String, Long> map, int limit) {
        if (map == null || map.isEmpty() || limit <= 0) return List.of();
        List<NameValue> list = new ArrayList<>(map.size());
        for (Map.Entry<String, Long> e : map.entrySet()) if (e.getValue() != null && e.getValue() > 0L) list.add(new NameValue(e.getKey(), e.getValue()));
        list.sort((a, b) -> Long.compare(b.value(), a.value()));
        return list.size() > limit ? List.copyOf(list.subList(0, limit)) : List.copyOf(list);
    }

    public static LoginStatus parseLoginStatus(String json) {
        return parseLoginStatusFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid login status object"));
    }
    public static LoginStatus parseLoginStatusFromObject(Map<String, Object> rootObj) {
        return UsageModelParsers.parseLoginStatusFromObject(rootObj);
    }
    public static BillingInfo parseBilling(String json, TimeZone tz) {
        return parseBillingFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid billing object"), tz);
    }
    public static BillingInfo parseBillingFromObject(Map<String, Object> rootObj, TimeZone tz) {
        return UsageModelParsers.parseBillingFromObject(rootObj, tz);
    }

    public static double niceYStep(double rawMax) {
        double raw = Math.max(1.0, rawMax), mag = Math.pow(10.0, Math.floor(Math.log10(raw)));
        for (double k : new double[] { 1.0, 2.0, 2.5, 5.0, 10.0 }) if (raw / (k * mag) <= 4.0) return k * mag;
        return mag * 10.0;
    }
    public static String buildUsageCsv(UsageData data, String[] headers) {
        String[] h = (headers != null && headers.length == 7) ? headers : new String[] { "日期", "消息", "回复轮数", "工具调用", "输入 tokens", "输出 tokens", "读缓存 tokens" };
        StringBuilder sb = new StringBuilder(512);
        for (int i = 0; i < 7; i++) { if (i > 0) sb.append(','); sb.append(csvCell(h[i])); }
        if (data != null && !data.days().isEmpty()) {
            List<String> keys = new ArrayList<>(data.days().keySet());
            Collections.sort(keys);
            for (String k : keys) {
                DayTotals x = data.days().get(k);
                sb.append('\n').append(k)
                    .append(',').append(x.m())
                    .append(',').append(x.t())
                    .append(',').append(x.tl())
                    .append(',').append(x.inTok())
                    .append(',').append(x.outTok())
                    .append(',').append(x.cacheTok());
            }
        }
        return sb.toString();
    }
    public static byte[] buildUsageCsvBytes(UsageData data, String[] headers) { return ("\uFEFF" + buildUsageCsv(data, headers)).getBytes(StandardCharsets.UTF_8); }
    public static String formatCompactTokens(long n) { return formatCompact(n, true); }
    public static String formatCompactCount(long n) { return formatCompact(n, false); }
    public static String formatGrouped(long n) { return String.format(Locale.US, "%,d", n); }
    public static String formatDuration(long ms) { return EnergyModels.formatDuration(ms); }
    public static String dayKey(int y, int mo, int d) { return String.format(Locale.ROOT, "%04d-%02d-%02d", y, mo + 1, d); }
    public static int monBasedWeekday(Calendar c) { return (c.get(Calendar.DAY_OF_WEEK) + 5) % 7; }
    public static String shortPosterModel(String name) { return name == null || name.isEmpty() ? "" : POSTER_DATE_RE.matcher(name.startsWith("claude-") ? name.substring(7) : name).replaceFirst(""); }
    public static String prettyModel(String name) {
        if (name == null || name.isEmpty()) return "";
        Matcher m = CLAUDE_MODEL_RE.matcher(name); if (!m.find()) return name;
        String f = m.group(1); return Character.toUpperCase(f.charAt(0)) + f.substring(1).toLowerCase(Locale.ROOT) + " " + m.group(2) + "." + m.group(3);
    }
    public static Calendar localDayStart(long ms, TimeZone tz) {
        Calendar c = Calendar.getInstance(tz == null ? TimeZone.getDefault() : tz);
        c.setTimeInMillis(ms);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c;
    }
    public static Calendar localMonthStart(int y, int mo, TimeZone tz) {
        Calendar c = Calendar.getInstance(tz == null ? TimeZone.getDefault() : tz);
        c.clear();
        c.set(y, mo, 1, 0, 0, 0);
        return c;
    }
    private static String formatCompact(long n, boolean twoDecM) {
        if (n <= 0L) return "0"; if (n < 1_000L) return String.valueOf(n);
        double div = n < 1_000_000L ? 1e3 : (n < 1_000_000_000L ? 1e6 : 1e9); String unit = n < 1_000_000L ? "K" : (n < 1_000_000_000L ? "M" : "B");
        int dec = (n >= 1_000_000L && twoDecM) ? 2 : 1; double p = dec == 2 ? 100.0 : 10.0, r = Math.round((n / div) * p) / p;
        if (r >= 1000.0 && !"B".equals(unit)) { r /= 1000.0; unit = "K".equals(unit) ? "M" : "B"; }
        if (r == Math.rint(r)) return ((long) r) + unit;
        String s = String.format(Locale.US, dec == 2 ? "%.2f" : "%.1f", r); while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        return (s.endsWith(".") ? s.substring(0, s.length() - 1) : s) + unit;
    }
    private static String csvCell(String s) { return s == null ? "" : ((s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0) ? ("\"" + s.replace("\"", "\"\"") + "\"") : s); }
}
