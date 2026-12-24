package ha.chi.neo.ui.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;

/** UsageModels 同包纯 JVM 解码与分桶聚合辅助（零 android.* / org.json.* 依赖）。 */
final class UsageModelParsers {
    private static final long HOUR_MS = 3_600_000L;
    private static final long QUARTER_MS = 900_000L;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private UsageModelParsers() {}

    static UsageModels.UsageData parseUsageFromObject(Map<String, Object> rootObj, TimeZone tz) {
        Map<String, Object> root = SettingsEnvelope.optionalObject(rootObj);
        long sinceMs = MiniJson.numTimestampMs(root, "since", 0L);
        boolean hasImp = root.get("imported") instanceof Number;
        boolean off = MiniJson.bool(root, "off", false);
        boolean imp = MiniJson.bool(root, "importing", false);
        long impMs = hasImp ? MiniJson.numTimestampMs(root, "imported", 0L) : 0L;
        long nowMs = MiniJson.numTimestampMs(root, "now", System.currentTimeMillis());
        Calendar cal = Calendar.getInstance(tz == null ? TimeZone.getDefault() : tz);
        Map<String, MutableDay> acc = new TreeMap<>();
        StringBuilder sig = new StringBuilder(512)
            .append(sinceMs).append('|').append(hasImp).append('|')
            .append(impMs).append('|').append(off).append('|').append(imp);
        mergeBuckets(MiniJson.asObj(root.get("hours")), HOUR_MS, cal, acc, sig, "H:");
        mergeBuckets(MiniJson.asObj(root.get("quarters")), QUARTER_MS, cal, acc, sig, "Q:");
        Map<String, UsageModels.DayTotals> days = new LinkedHashMap<>();
        for (Map.Entry<String, MutableDay> e : acc.entrySet()) {
            days.put(e.getKey(), e.getValue().freeze());
        }
        return new UsageModels.UsageData(
            sinceMs, impMs, hasImp, off, imp, nowMs, sha256Hex(sig.toString()), Collections.unmodifiableMap(days));
    }

    private static void mergeBuckets(
        Map<String, Object> raw, long unitMs, Calendar cal, Map<String, MutableDay> out, StringBuilder sig, String tag
    ) {
        sig.append('|').append(tag);
        if (raw.isEmpty()) return;
        TreeMap<Long, Map<String, Object>> sorted = new TreeMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            long k = parseLongKey(e.getKey());
            if (k >= 0L && e.getValue() instanceof Map<?, ?>) {
                sorted.put(k, MiniJson.asObj(e.getValue()));
            }
        }
        for (Map.Entry<Long, Map<String, Object>> e : sorted.entrySet()) {
            Map<String, Object> b = e.getValue();
            Map<String, Object> md = MiniJson.asObj(b.get("md"));
            Map<String, Object> mt = MiniJson.asObj(b.get("mt"));
            Map<String, Object> st = MiniJson.asObj(b.get("st"));
            long m = EnergyModels.nonNegLong(b.get("m"));
            long t = EnergyModels.nonNegLong(b.get("t"));
            long tl = EnergyModels.nonNegLong(b.get("tl"));
            long i = EnergyModels.nonNegLong(b.get("i"));
            long o = EnergyModels.nonNegLong(b.get("o"));
            long c = EnergyModels.nonNegLong(b.get("c"));
            List<Object> sArr = MiniJson.asArr(b.get("s"));
            sig.append(e.getKey()).append('=').append(m).append(',').append(t).append(',').append(tl)
                .append(',').append(i).append(',').append(o).append(',').append(c).append(',').append(sArr.size());
            appendMapSig(sig, md);
            appendMapSig(sig, mt);
            appendMapSig(sig, st);
            sig.append(';');
            cal.setTimeInMillis(e.getKey() * unitMs);
            int y = cal.get(Calendar.YEAR);
            int mo = cal.get(Calendar.MONTH);
            int dy = cal.get(Calendar.DAY_OF_MONTH);
            String key = UsageModels.dayKey(y, mo, dy);
            out.computeIfAbsent(key, ignored -> new MutableDay(key, y, mo, dy))
                .add(m, t, tl, i, o, c, sArr, md, mt, st, cal.get(Calendar.HOUR_OF_DAY));
        }
    }

    static UsageModels.DayTotals sumRange(UsageModels.UsageData data, Calendar startIncl, Calendar endExcl) {
        if (data == null || data.days().isEmpty()) return UsageModels.DayTotals.EMPTY;
        MutableDay out = new MutableDay("", 0, 0, 0);
        for (Calendar c = (Calendar) startIncl.clone(); c.before(endExcl); c.add(Calendar.DAY_OF_MONTH, 1)) {
            String key = UsageModels.dayKey(c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH));
            UsageModels.DayTotals x = data.days().get(key);
            if (x != null) out.merge(x);
        }
        return out.freeze();
    }

    static UsageModels.LoginStatus parseLoginStatusFromObject(Map<String, Object> rootObj) {
        Map<String, Object> root = SettingsEnvelope.optionalObject(rootObj);
        Map<String, Object> lim = MiniJson.asObj(root.get("limits"));
        boolean loggedIn = MiniJson.bool(root, "loggedIn", false);
        return new UsageModels.LoginStatus(
            loggedIn, MiniJson.bool(root, "unknown", false), MiniJson.bool(root, "stale", false),
            MiniJson.str(root, "email", ""), loggedIn && !lim.isEmpty() ? parseQuotaLimits(lim, root) : null);
    }

    private static UsageModels.QuotaLimits parseQuotaLimits(Map<String, Object> lim, Map<String, Object> root) {
        int cr = lim.get("credits") instanceof Number n && Double.isFinite(n.doubleValue())
            ? (int) Math.floor(n.doubleValue())
            : (root.get("credits") instanceof Number n2 && Double.isFinite(n2.doubleValue())
                ? (int) Math.floor(n2.doubleValue()) : -1);
        List<UsageModels.QuotaGroup> groups = new ArrayList<>();
        for (Object go : MiniJson.asArr(lim.get("groups"))) {
            Map<String, Object> g = MiniJson.asObj(go);
            UsageModels.QuotaWindow gFh = parseQuotaWindow(MiniJson.asObj(g.get("fiveHour")));
            UsageModels.QuotaWindow gSd = parseQuotaWindow(MiniJson.asObj(g.get("sevenDay")));
            if (gFh != null || gSd != null) {
                groups.add(new UsageModels.QuotaGroup(
                    MiniJson.str(g, "key", "g"), MiniJson.str(g, "name", ""), MiniJson.str(g, "shortName", ""), gFh, gSd));
            }
        }
        Map<String, UsageModels.QuotaWindow> mw = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : MiniJson.asObj(lim.get("modelWeek")).entrySet()) {
            UsageModels.QuotaWindow w = parseQuotaWindow(MiniJson.asObj(e.getValue()));
            if (w != null) mw.put(e.getKey(), w);
        }
        return new UsageModels.QuotaLimits(
            MiniJson.numTimestampMs(lim, "at", 0L), MiniJson.bool(lim, "stale", false), MiniJson.str(lim, "staleReason", ""),
            cr, parseQuotaWindow(MiniJson.asObj(lim.get("fiveHour"))), parseQuotaWindow(MiniJson.asObj(lim.get("sevenDay"))),
            Collections.unmodifiableList(groups), Collections.unmodifiableMap(mw));
    }

    private static UsageModels.QuotaWindow parseQuotaWindow(Map<String, Object> m) {
        if (m.isEmpty() || !(m.get("used") instanceof Number u)
                || !Double.isFinite(u.doubleValue()) || u.doubleValue() < 0.0) {
            return null;
        }
        double used = u.doubleValue();
        double rem = m.get("remaining") instanceof Number r && Double.isFinite(r.doubleValue())
            ? Math.max(0.0, r.doubleValue()) : Math.max(0.0, 100.0 - used);
        long resetsAt = m.get("resetsAt") instanceof Number t && Double.isFinite(t.doubleValue())
            ? (long) Math.floor(t.doubleValue()) : 0L;
        return new UsageModels.QuotaWindow(MiniJson.str(m, "id", ""), used, rem, resetsAt);
    }

    static UsageModels.BillingInfo parseBillingFromObject(Map<String, Object> rootObj, TimeZone tz) {
        Map<String, Object> root = SettingsEnvelope.optionalObject(rootObj);
        Map<String, Object> old = MiniJson.asObj(root.get("tokOld"));
        String id = MiniJson.str(root, "id", "");
        String err = MiniJson.str(root, "error", "");
        if (!err.isEmpty()) {
            return new UsageModels.BillingInfo(id, err, 0L, 0L, 0L, 0L, 0L, 0L, 0L, false);
        }
        long mid = UsageModels.localDayStart(System.currentTimeMillis(), tz).getTimeInMillis();
        long tdI = 0L, tdO = 0L, tdC = 0L, allI = 0L, allO = 0L, allC = 0L;
        List<Object> tok = MiniJson.asArr(root.get("tok"));
        for (Object item : tok) {
            List<Object> r = MiniJson.asArr(item);
            if (r.size() < 4) continue;
            long hMs = EnergyModels.nonNegLong(r.get(0));
            long inV = EnergyModels.nonNegLong(r.get(1));
            long outV = EnergyModels.nonNegLong(r.get(2));
            long cV = EnergyModels.nonNegLong(r.get(3));
            allI += inV;
            allO += outV;
            allC += cV;
            if (hMs + HOUR_MS > mid) {
                tdI += inV;
                tdO += outV;
                tdC += cV;
            }
        }
        return new UsageModels.BillingInfo(
            id, "", MiniJson.numTimestampMs(root, "since", 0L), tdI, tdO, tdC,
            allI + EnergyModels.nonNegLong(old.get("in")), allO + EnergyModels.nonNegLong(old.get("out")),
            allC + EnergyModels.nonNegLong(old.get("cache")), !tok.isEmpty());
    }

    private static void appendMapSig(StringBuilder sb, Map<String, Object> m) {
        if (m.isEmpty()) return;
        sb.append('[');
        for (Map.Entry<String, Object> e : new TreeMap<>(m).entrySet()) {
            sb.append(e.getKey()).append(':').append(EnergyModels.nonNegLong(e.getValue())).append(',');
        }
        sb.append(']');
    }

    private static long parseLongKey(String k) {
        if (k == null || k.isEmpty()) return -1L;
        for (int i = 0; i < k.length(); i++) {
            if (k.charAt(i) < '0' || k.charAt(i) > '9') return -1L;
        }
        try {
            return Long.parseLong(k);
        } catch (NumberFormatException ignored) {
            /* Invalid bucket key */
            return -1L;
        }
    }

    private static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[d.length * 2];
            for (int i = 0; i < d.length; i++) {
                int b = d[i] & 0xFF;
                out[i * 2] = HEX[b >>> 4];
                out[i * 2 + 1] = HEX[b & 0xF];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static final class MutableDay {
        final String key;
        final int y, mo, dy;
        long m, t, tl, inTok, outTok, cacheTok;
        final Set<String> sessions = new LinkedHashSet<>();
        final Map<String, Long> md = new LinkedHashMap<>();
        final Map<String, Long> mt = new LinkedHashMap<>();
        final Map<String, Long> st = new LinkedHashMap<>();
        final long[] hr = new long[24];

        MutableDay(String key, int y, int mo, int dy) {
            this.key = key;
            this.y = y;
            this.mo = mo;
            this.dy = dy;
        }

        void add(
            long m, long t, long tl, long i, long o, long c,
            List<Object> sArr, Map<String, Object> mdI, Map<String, Object> mtI, Map<String, Object> stI, int hrIdx
        ) {
            this.m += m;
            this.t += t;
            this.tl += tl;
            this.inTok += i;
            this.outTok += o;
            this.cacheTok += c;
            for (Object s : sArr) {
                if (s instanceof String str && !str.isEmpty()) sessions.add(str);
            }
            addRaw(md, mdI);
            addRaw(mt, mtI);
            addRaw(st, stI);
            if (hrIdx >= 0 && hrIdx < 24) hr[hrIdx] += m;
        }

        void merge(UsageModels.DayTotals x) {
            m += x.m();
            t += x.t();
            tl += x.tl();
            inTok += x.inTok();
            outTok += x.outTok();
            cacheTok += x.cacheTok();
            sessions.addAll(x.sessions());
            addLong(md, x.modelTurns());
            addLong(mt, x.modelTokens());
            addLong(st, x.sessionTokens());
            for (int h = 0; h < 24; h++) hr[h] += x.hours24()[h];
        }

        UsageModels.DayTotals freeze() {
            return new UsageModels.DayTotals(
                key, y, mo, dy, m, t, tl, inTok, outTok, cacheTok, Collections.unmodifiableSet(sessions),
                Collections.unmodifiableMap(md), Collections.unmodifiableMap(mt), Collections.unmodifiableMap(st), hr.clone());
        }

        private static void addRaw(Map<String, Long> d, Map<String, Object> s) {
            for (Map.Entry<String, Object> e : s.entrySet()) {
                long v = EnergyModels.nonNegLong(e.getValue());
                if (v > 0L) d.merge(e.getKey(), v, Long::sum);
            }
        }

        private static void addLong(Map<String, Long> d, Map<String, Long> s) {
            for (Map.Entry<String, Long> e : s.entrySet()) {
                if (e.getValue() != null && e.getValue() > 0L) {
                    d.merge(e.getKey(), e.getValue(), Long::sum);
                }
            }
        }
    }
}
