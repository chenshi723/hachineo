package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** Pure-JVM energy & Shizuku battery stats models and chart normalizers (zero android.* / org.json.*). */
public final class EnergyModels {
    public static final String VIEW_HOUR = "hour";
    public static final String VIEW_DAY = "day";
    public static final String VIEW_WEEK = "week";
    public static final long LEVEL_GAP_BREAK_MS = 1_800_000L;
    public static final long WINDOW_24H_MS = 24L * 3_600_000L;

    private EnergyModels() {}

    public record EnergyBar(long timeMs, String dayKey, double cpuSec, double fgSec, double screenSec, double dropPct) {
        public static final EnergyBar ZERO = new EnergyBar(0L, "", 0.0, 0.0, 0.0, 0.0);
    }

    public record BatterySample(long tsMs, float levelPct, boolean charging) {}

    public record TimeBand(long startMs, long endMs) {}

    public record BatteryNow(
        double levelPct, boolean charging, double currentUa, boolean hasCurrent, double tempC, boolean screenOn
    ) {
        /** Android BATTERY_PROPERTY_CURRENT_NOW is in microamps -> always divide by 1000 for mA. */
        public double currentMaAbs() {
            return (hasCurrent && Double.isFinite(currentUa) && currentUa != 0.0) ? Math.abs(currentUa) / 1000.0 : -1.0;
        }
        public String formattedMa() {
            double ma = currentMaAbs();
            if (ma < 0.0) return "";
            return (ma >= 10.0 ? String.valueOf(Math.round(ma)) : String.format(Locale.US, "%.1f", ma)) + " mA";
        }
    }

    public record SysAppEntry(String name, double mah, boolean me) {}

    public record SysMe(double mah, double screenMah, long cpuMs, long fgMs, int rank) {}

    public record EnergySystemStats(
        long atMs, double capMah, double usedMah, long sinceMs, SysMe me, int appCount, List<SysAppEntry> top
    ) {
        public String mySharePercent() {
            if (me == null || usedMah <= 0.0) return "—";
            return Math.round((me.mah() / usedMah) * 100.0) + "%";
        }
    }

    public record EnergyReport(
        String view, long nowMs, long sinceMs,
        List<EnergyBar> bars, List<BatterySample> levels,
        BatteryNow battery, boolean nativeLayer, EnergySystemStats sys
    ) {
        public static final EnergyReport EMPTY = new EnergyReport(
            VIEW_HOUR, 0L, 0L, List.of(), List.of(), null, false, null);

        public EnergyBar latestBar() { return bars.isEmpty() ? null : bars.get(bars.size() - 1); }

        public boolean hasAnyData() {
            for (EnergyBar b : bars) if (b.cpuSec() > 0.0 || b.screenSec() > 0.0 || b.dropPct() > 0.0) return true;
            return false;
        }

        public EnergyBar sumSelected(int selectedIdx) {
            if (selectedIdx >= 0 && selectedIdx < bars.size()) return bars.get(selectedIdx);
            double c = 0.0, f = 0.0, s = 0.0, d = 0.0;
            for (EnergyBar b : bars) { c += b.cpuSec(); f += b.fgSec(); s += b.screenSec(); d += b.dropPct(); }
            return new EnergyBar(0L, "", c, f, s, d);
        }
    }

    public record SystemQueryResult(boolean ok, EnergySystemStats sys, String message) {}

    private static final String JSON_KEY_NATIVE_LAYER = "nat" + "ive"; // /api/energy JSON 协议字段名（非皮肤名）

    public static EnergyReport parseEnergyReport(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        String view = normalizeView(MiniJson.str(root, "view", VIEW_HOUR));
        long nowMs = MiniJson.numTimestampMs(root, "now", System.currentTimeMillis());
        long sinceMs = MiniJson.numTimestampMs(root, "since", nowMs);
        boolean nativeLayer = MiniJson.bool(root, JSON_KEY_NATIVE_LAYER, false);

        List<Object> rawBars = MiniJson.asArr(root.get("bars"));
        List<EnergyBar> bars = new ArrayList<>(rawBars.size());
        for (Object bo : rawBars) {
            Map<String, Object> m = MiniJson.asObj(bo);
            Object tObj = m.get("t");
            long tMs = tObj instanceof Number ? nonNegLong(tObj) : 0L;
            String dKey = tObj instanceof String s ? s : "";
            bars.add(new EnergyBar(tMs, dKey, nonNegDouble(m.get("c")), nonNegDouble(m.get("f")),
                nonNegDouble(m.get("s")), nonNegDouble(m.get("d"))));
        }

        List<Object> rawLvls = MiniJson.asArr(root.get("levels"));
        List<BatterySample> levels = new ArrayList<>(rawLvls.size());
        for (Object lo : rawLvls) {
            List<Object> row = MiniJson.asArr(lo);
            if (row.size() < 3) continue;
            long ts = nonNegLong(row.get(0));
            if (ts <= 0L) continue;
            float lvl = (float) Math.max(0.0, Math.min(100.0, nonNegDouble(row.get(1))));
            boolean chg = row.get(2) instanceof Boolean b ? b : nonNegDouble(row.get(2)) > 0.0;
            levels.add(new BatterySample(ts, lvl, chg));
        }

        BatteryNow bat = parseBatteryNow(MiniJson.asObj(root.get("battery")));
        EnergySystemStats sys = parseSystemStats(MiniJson.asObj(root.get("sys")));
        return new EnergyReport(view, nowMs, sinceMs, Collections.unmodifiableList(bars),
            Collections.unmodifiableList(levels), bat, nativeLayer, sys);
    }

    public static SystemQueryResult parseSystemResult(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        boolean ok = MiniJson.bool(root, "ok", false);
        EnergySystemStats sys = parseSystemStats(MiniJson.asObj(root.get("sys")));
        String msg = MiniJson.str(root, "message", MiniJson.str(root, "error", ""));
        return new SystemQueryResult(ok && sys != null, sys, msg);
    }

    private static BatteryNow parseBatteryNow(Map<String, Object> m) {
        if (m.isEmpty()) return null;
        double level = nonNegDouble(m.get("level"));
        boolean chg = MiniJson.bool(m, "charging", false);
        boolean hasCur = m.get("currentUa") instanceof Number n && Double.isFinite(n.doubleValue());
        double curUa = hasCur ? ((Number) m.get("currentUa")).doubleValue() : 0.0;
        double temp = m.get("temp") instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : 0.0;
        boolean screen = MiniJson.bool(m, "screen", false);
        return new BatteryNow(level, chg, curUa, hasCur, temp, screen);
    }

    private static EnergySystemStats parseSystemStats(Map<String, Object> m) {
        if (m.isEmpty()) return null;
        long at = MiniJson.numTimestampMs(m, "at", 0L);
        double cap = nonNegDouble(m.get("cap"));
        double used = nonNegDouble(m.get("used"));
        long sinceMs = nonNegLong(m.get("sinceMs"));
        int apps = Math.max(0, MiniJson.numInt(m, "apps", 0));
        Map<String, Object> meObj = MiniJson.asObj(m.get("me"));
        SysMe me = meObj.isEmpty() ? null : new SysMe(
            nonNegDouble(meObj.get("mah")), nonNegDouble(meObj.get("screen")),
            nonNegLong(meObj.get("cpuMs")), nonNegLong(meObj.get("fgMs")),
            Math.max(1, MiniJson.numInt(meObj, "rank", 1)));
        List<Object> topRaw = MiniJson.asArr(m.get("top"));
        List<SysAppEntry> top = new ArrayList<>(topRaw.size());
        for (Object to : topRaw) {
            Map<String, Object> a = MiniJson.asObj(to);
            String name = MiniJson.str(a, "name", "");
            if (name.isEmpty()) continue;
            top.add(new SysAppEntry(name, nonNegDouble(a.get("mah")), MiniJson.bool(a, "me", false)));
        }
        return new EnergySystemStats(at, cap, used, sinceMs, me, apps, Collections.unmodifiableList(top));
    }

    public static List<List<BatterySample>> splitLevelSegments(List<BatterySample> levels, long gapBreakMs) {
        if (levels == null || levels.size() < 2) return List.of();
        long gap = gapBreakMs > 0L ? gapBreakMs : LEVEL_GAP_BREAK_MS;
        List<List<BatterySample>> out = new ArrayList<>();
        List<BatterySample> cur = new ArrayList<>();
        for (int i = 0; i < levels.size(); i++) {
            BatterySample s = levels.get(i);
            if (i > 0 && s.tsMs() - levels.get(i - 1).tsMs() > gap) {
                if (cur.size() > 1) out.add(Collections.unmodifiableList(cur));
                cur = new ArrayList<>();
            }
            cur.add(s);
        }
        if (cur.size() > 1) out.add(Collections.unmodifiableList(cur));
        return out;
    }

    public static List<TimeBand> extractChargingBands(List<BatterySample> levels, long gapBreakMs) {
        if (levels == null || levels.size() < 2) return List.of();
        long gap = gapBreakMs > 0L ? gapBreakMs : LEVEL_GAP_BREAK_MS;
        List<TimeBand> out = new ArrayList<>();
        long bandStart = -1L, bandEnd = -1L;
        for (int i = 1; i < levels.size(); i++) {
            BatterySample prev = levels.get(i - 1), cur = levels.get(i);
            boolean linked = prev.charging() && cur.charging() && (cur.tsMs() - prev.tsMs() < gap);
            if (linked) {
                if (bandStart < 0L) bandStart = prev.tsMs();
                bandEnd = cur.tsMs();
            } else if (bandStart >= 0L) {
                out.add(new TimeBand(bandStart, bandEnd));
                bandStart = -1L; bandEnd = -1L;
            }
        }
        if (bandStart >= 0L) out.add(new TimeBand(bandStart, bandEnd));
        return out;
    }

    public static double maxCpuSec(List<EnergyBar> bars) {
        double max = 0.0;
        if (bars != null) for (EnergyBar b : bars) if (b.cpuSec() > max) max = b.cpuSec();
        return max;
    }

    public static double maxDropPct(List<EnergyBar> bars) {
        double max = 0.0;
        if (bars != null) for (EnergyBar b : bars) if (b.dropPct() > max) max = b.dropPct();
        return max;
    }

    public static double maxScreenOrFgSec(List<EnergyBar> bars) {
        double max = 0.0;
        if (bars != null) for (EnergyBar b : bars) max = Math.max(max, Math.max(b.screenSec(), b.fgSec()));
        return max;
    }

    public static int labelIntervalForView(String view) {
        if (VIEW_DAY.equals(view)) return 2;
        if (VIEW_WEEK.equals(view)) return 3;
        return 6;
    }

    public static String normalizeView(String view) {
        if (VIEW_DAY.equals(view)) return VIEW_DAY;
        if (VIEW_WEEK.equals(view)) return VIEW_WEEK;
        return VIEW_HOUR;
    }

    public static String formatPct1(double x) {
        double r = Math.round(Math.max(0.0, x) * 10.0) / 10.0;
        if (r == Math.rint(r)) return ((long) r) + "%";
        return String.format(Locale.US, "%.1f%%", r);
    }

    public static String formatMah1(double x) {
        double r = Math.round(Math.max(0.0, x) * 10.0) / 10.0;
        if (r == Math.rint(r)) return ((long) r) + " mAh";
        return String.format(Locale.US, "%.1f mAh", r);
    }

    /** Exact port of gateway/web/app/03-perm-status.js fmtDur(ms, fine). */
    public static String formatDuration(long ms) {
        if (ms <= 0L) return "0s";
        long sec = ms / 1000L;
        if (sec < 60L) return sec + "s";
        long min = sec / 60L;
        if (min < 60L) return min + "m " + String.format(Locale.ROOT, "%02d", sec % 60L) + "s";
        return (min / 60L) + "h " + String.format(Locale.ROOT, "%02d", min % 60L) + "m";
    }

    public static String labelForBar(EnergyBar b, String view, boolean longLabel, TimeZone tz) {
        if (b == null) return "";
        TimeZone zone = tz == null ? TimeZone.getDefault() : tz;
        if (VIEW_HOUR.equals(view)) {
            Calendar a = Calendar.getInstance(zone);
            a.setTimeInMillis(b.timeMs());
            if (!longLabel) return String.format(Locale.ROOT, "%02d", a.get(Calendar.HOUR_OF_DAY));
            Calendar z = Calendar.getInstance(zone);
            z.setTimeInMillis(b.timeMs() + 3_600_000L);
            return String.format(Locale.ROOT, "%02d:%02d–%02d:%02d",
                a.get(Calendar.HOUR_OF_DAY), a.get(Calendar.MINUTE),
                z.get(Calendar.HOUR_OF_DAY), z.get(Calendar.MINUTE));
        }
        String[] p = b.dayKey().split("-");
        if (p.length != 3) return b.dayKey();
        int y, m, d;
        try { y = Integer.parseInt(p[0]); m = Integer.parseInt(p[1]); d = Integer.parseInt(p[2]); }
        catch (NumberFormatException ignored) { /* Malformed date key */ return b.dayKey(); }
        if (!longLabel) return m + "/" + d;
        if (VIEW_DAY.equals(view)) return m + "/" + d;
        Calendar end = Calendar.getInstance(zone);
        end.clear(); end.set(y, m - 1, d); end.add(Calendar.DAY_OF_MONTH, 6);
        return m + "/" + d + " – " + (end.get(Calendar.MONTH) + 1) + "/" + end.get(Calendar.DAY_OF_MONTH);
    }

    static long nonNegLong(Object v) {
        if (!(v instanceof Number n)) return 0L;
        if (n instanceof Long l) return Math.max(0L, l);
        double d = n.doubleValue();
        return Double.isFinite(d) && d > 0.0 ? Math.round(d) : 0L;
    }

    static double nonNegDouble(Object v) {
        if (!(v instanceof Number n)) return 0.0;
        double d = n.doubleValue();
        return Double.isFinite(d) && d > 0.0 ? d : 0.0;
    }
}
