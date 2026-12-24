package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** SettingsOpsModels 同包纯 JVM JSON 解码辅助（零 android.* / org.json.* 依赖）。 */
final class SettingsOpsModelParsers {
    private SettingsOpsModelParsers() {}

    static SettingsOpsModels.StorageReport parseStorage(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        Map<String, Object> autoObj = MiniJson.asObj(root.get("auto"));
        Map<String, Object> scan = MiniJson.asObj(root.get("scan"));
        long lastAutoAt = MiniJson.numTimestampMs(autoObj, "lastAt", 0L);
        long lastAutoFreed = 0L;
        for (Object ho : MiniJson.asArr(root.get("history"))) {
            Map<String, Object> hm = MiniJson.asObj(ho);
            if (b(hm, "auto", false)) {
                long at = MiniJson.numTimestampMs(hm, "at", 0L);
                if (at > 0L) lastAutoAt = at;
                lastAutoFreed = nonNegLong(hm.get("freed"));
                break;
            }
        }
        SettingsOpsModels.AutoCleanConfig autoCfg = new SettingsOpsModels.AutoCleanConfig(
            b(autoObj, "enabled", true), MiniJson.str(autoObj, "every", "week"), lastAutoAt, lastAutoFreed);
        boolean ok = b(root, "ok", s(root, "error").isEmpty());
        String err = ok ? "" : firstNonEmpty(s(root, "message"), s(root, "error"));
        if (scan.isEmpty()) {
            return new SettingsOpsModels.StorageReport(
                ok, b(root, "scanning", false), false, 0L, 0L, -1L, -1L, -1L, autoCfg,
                List.of(), List.of(), List.of(), List.of(), 0, -1L, -1L, err);
        }
        Map<String, Object> dev = MiniJson.asObj(scan.get("device"));
        Map<String, Object> cache = MiniJson.asObj(scan.get("cache"));
        Map<String, Object> tmp = MiniJson.asObj(scan.get("tmp"));
        Map<String, Object> junk = MiniJson.asObj(scan.get("junk"));
        Map<String, Object> sess = MiniJson.asObj(scan.get("sessions"));
        Map<String, Object> ent = MiniJson.asObj(scan.get("entries"));
        List<SettingsOpsModels.StorageDetailRow> cacheRows = new ArrayList<>();
        List<SettingsOpsModels.StorageDetailRow> entRows = new ArrayList<>();
        List<SettingsOpsModels.StorageDetailRow> progRows = parseProgramRows(MiniJson.asObj(scan.get("programs")));
        for (Object o : MiniJson.asArr(cache.get("items"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = s(m, "id");
            if (!id.isEmpty()) {
                cacheRows.add(new SettingsOpsModels.StorageDetailRow(
                    "cache", id, s(m, "path"), "", nonNegLong(m.get("bytes")), ni(m, "count", 0), false));
            }
        }
        List<SettingsOpsModels.TempPickItem> tmpTop = new ArrayList<>();
        int tmpAutoCnt = 0;
        for (Object o : MiniJson.asArr(tmp.get("top"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String rel = s(m, "rel");
            if (rel.isEmpty()) continue;
            boolean auto = b(m, "auto", false);
            if (auto) tmpAutoCnt++;
            tmpTop.add(new SettingsOpsModels.TempPickItem(
                rel, nonNegLong(m.get("bytes")), MiniJson.numTimestampMs(m, "newest", 0L),
                b(m, "inUse", false), b(m, "active", false), auto));
        }
        List<SettingsOpsModels.TopSessionItem> topSess = new ArrayList<>();
        for (Object o : MiniJson.asArr(sess.get("top"))) {
            if (topSess.size() >= SettingsOpsModels.TOP_SESSIONS_LIMIT) break;
            Map<String, Object> m = MiniJson.asObj(o);
            String id = s(m, "id");
            if (!id.isEmpty()) {
                topSess.add(new SettingsOpsModels.TopSessionItem(id, s(m, "title"), nonNegLong(m.get("bytes"))));
            }
        }
        long progSum = 0L;
        for (SettingsOpsModels.StorageDetailRow r : progRows) {
            if (r.bytes() > 0L) progSum += r.bytes();
        }
        Map<String, Object> trash = MiniJson.asObj(ent.get("trash"));
        Map<String, Object> cd = MiniJson.asObj(ent.get("compData"));
        Map<String, Object> us = MiniJson.asObj(ent.get("usage"));
        int trashCnt = ni(trash, "count", 0);
        long trashB = trash.isEmpty() ? -1L : nonNegLong(trash.get("bytes"));
        long usageB = us.isEmpty() ? -1L : nonNegLong(us.get("bytes"));
        long entSum = Math.max(0L, trashB) + Math.max(0L, usageB);
        if (!trash.isEmpty()) {
            entRows.add(new SettingsOpsModels.StorageDetailRow("trash", "trash", "", "", trashB, trashCnt, false));
        }
        List<SettingsOpsModels.OrphanCompItem> orphans = new ArrayList<>();
        for (Object o : MiniJson.asArr(cd.get("items"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = s(m, "id");
            if (id.isEmpty()) continue;
            long bytes = nonNegLong(m.get("bytes"));
            String p = s(m, "path");
            orphans.add(new SettingsOpsModels.OrphanCompItem(id, p, bytes));
            entRows.add(new SettingsOpsModels.StorageDetailRow("orphan", id, p, "", bytes, 1, false));
            entSum += bytes;
        }
        if (!us.isEmpty()) {
            entRows.add(new SettingsOpsModels.StorageDetailRow("usage", "usage", "", "", usageB, 0, false));
        }
        List<SettingsOpsModels.StorageCat> cats = List.of(
            new SettingsOpsModels.StorageCat(
                "cache", nonNegLong(cache.get("bytes")), nonNegLong(cache.get("bytes")),
                cacheRows.size(), cacheRows.size(), true, cacheRows),
            new SettingsOpsModels.StorageCat(
                "tmp", nonNegLong(tmp.get("bytes")), nonNegLong(tmp.get("auto")),
                ni(tmp, "count", tmpTop.size()), tmpAutoCnt, true, List.of()),
            new SettingsOpsModels.StorageCat(
                "junk", nonNegLong(junk.get("bytes")), nonNegLong(junk.get("auto")),
                ni(junk, "count", 0), ni(junk, "autoCount", 0), true, List.of()),
            new SettingsOpsModels.StorageCat(
                "sessions", nonNegLong(sess.get("bytes")), 0L, ni(sess, "count", topSess.size()), 0, false, List.of()),
            new SettingsOpsModels.StorageCat("programs", progSum, 0L, progRows.size(), 0, false, progRows),
            new SettingsOpsModels.StorageCat("entries", entSum, 0L, entRows.size(), orphans.size(), false, entRows));
        return new SettingsOpsModels.StorageReport(
            ok, b(root, "scanning", false), true, MiniJson.numTimestampMs(scan, "at", 0L),
            nonNegLong(scan.get("ms")), optLong(scan.get("app")), optLong(dev.get("free")), optLong(dev.get("total")),
            autoCfg, cats, tmpTop, topSess, orphans, trashCnt, trashB, usageB, err);
    }

    private static List<SettingsOpsModels.StorageDetailRow> parseProgramRows(Map<String, Object> p) {
        List<SettingsOpsModels.StorageDetailRow> out = new ArrayList<>();
        if (p.isEmpty()) return out;
        long tk = optLong(p.get("toolkit"));
        long cp = optLong(p.get("components"));
        long cd = optLong(p.get("compData"));
        long ws = optLong(p.get("workspace"));
        long sh = optLong(p.get("shared"));
        if (tk >= 0L) out.add(new SettingsOpsModels.StorageDetailRow("toolkit", "toolkit", "", "", tk, 0, false));
        if (cp > 0L) out.add(new SettingsOpsModels.StorageDetailRow("components", "components", "", "", cp, 0, false));
        if (cd > 0L) out.add(new SettingsOpsModels.StorageDetailRow("compData", "compData", "", "", cd, 0, false));
        List<Object> clis = MiniJson.asArr(p.get("claude"));
        if (clis.isEmpty()) clis = MiniJson.asArr(p.get("agy"));
        for (Object o : clis) {
            Map<String, Object> m = MiniJson.asObj(o);
            String v = s(m, "version");
            if (!v.isEmpty()) {
                out.add(new SettingsOpsModels.StorageDetailRow(
                    "cli", MiniJson.str(m, "engine", "agy"), v, "", optLong(m.get("bytes")), 0, b(m, "current", false)));
            }
        }
        for (Object o : MiniJson.asArr(p.get("pkgs"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String n = s(m, "name");
            if (!n.isEmpty()) {
                out.add(new SettingsOpsModels.StorageDetailRow(
                    "pkg", n, s(m, "version"), "", nonNegLong(m.get("bytes")), 0, false));
            }
        }
        if (ws >= 0L) out.add(new SettingsOpsModels.StorageDetailRow("workspace", "workspace", "", "", ws, 0, false));
        if (sh >= 0L) {
            out.add(new SettingsOpsModels.StorageDetailRow(
                "shared", MiniJson.str(p, "sharedPath", "/sdcard/hachineo"), "", "", sh, 0, false));
        }
        for (Object o : MiniJson.asArr(p.get("home"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String hp = s(m, "path");
            if (!hp.isEmpty()) {
                out.add(new SettingsOpsModels.StorageDetailRow("home", hp, hp, "", nonNegLong(m.get("bytes")), 0, false));
            }
        }
        return out;
    }

    static SettingsOpsModels.StorageCleanResult parseStorageClean(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        return new SettingsOpsModels.StorageCleanResult(
            b(m, "ok", false), nonNegLong(m.get("freed")), ni(m, "n", 0), ni(m, "skipped", 0),
            MiniJson.numTimestampMs(m, "at", 0L), firstNonEmpty(s(m, "message"), s(m, "error")));
    }

    static SettingsOpsModels.UpdateStatus parseUpdateStatus(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        Map<String, Object> vm = MiniJson.asObj(m.get("verify"));
        boolean ok = b(m, "ok", false);
        boolean sup = !"unsupported".equals(s(m, "state")) && (!ok || m.get("items") instanceof List<?>);
        List<SettingsOpsModels.UpdateItem> items = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("items"))) {
            Map<String, Object> im = MiniJson.asObj(o);
            String id = s(im, "id");
            if (!id.isEmpty()) {
                items.add(new SettingsOpsModels.UpdateItem(
                    id, MiniJson.str(im, "name", id), s(im, "current"), s(im, "latest"),
                    MiniJson.str(im, "state", "unknown"), s(im, "message"),
                    nonNegLong(im.get("done")), nonNegLong(im.get("total"))));
            }
        }
        SettingsOpsModels.UpdateVerify verify = vm.isEmpty() ? null : new SettingsOpsModels.UpdateVerify(
            b(vm, "manifest", false), ni(vm, "total", 0), ni(vm, "missing", 0), ni(vm, "changed", 0),
            b(vm, "full", false), MiniJson.numTimestampMs(vm, "at", 0L), strList(vm.get("samples")));
        Object o36 = m.get("only36");
        String only36 = o36 instanceof String st ? st : (Boolean.TRUE.equals(o36) ? "only36" : "");
        String err = s(m, "error");
        String msg = s(m, "message");
        String resolvedErr = ok ? err : firstNonEmpty(msg, err);
        return new SettingsOpsModels.UpdateStatus(
            ok, sup, b(m, "checking", false), b(m, "checkedOnce", true), b(m, "auto", true),
            b(m, "remoteNotices", true), b(m, "ghProxy", false), MiniJson.str(m, "channel", "stable"),
            s(m, "pin"), s(m, "flavor"), MiniJson.str(m, "flavorPref", "auto"), s(m, "wantFlavor"),
            only36, MiniJson.numTimestampMs(m, "lastCheck", 0L), MiniJson.numTimestampMs(m, "lastAutoCheck", 0L),
            resolvedErr, s(m, "state"), b(m, "refused", false), items, verify);
    }

    static SettingsOpsModels.CliVersionsCatalog parseCliVersions(String json, String currentVer, String pinnedVer) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        String stable = s(root, "stable");
        String latest = s(root, "latest");
        String cur = safe(currentVer);
        String pin = safe(pinnedVer);
        Map<String, List<SettingsOpsModels.VerifiedRecord>> verMap = new LinkedHashMap<>();
        Map<String, SettingsOpsModels.BadVersionInfo> badMap = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : MiniJson.asObj(root.get("verified")).entrySet()) {
            List<SettingsOpsModels.VerifiedRecord> recs = new ArrayList<>();
            for (Object ro : MiniJson.asArr(e.getValue())) {
                Map<String, Object> rm = MiniJson.asObj(ro);
                recs.add(new SettingsOpsModels.VerifiedRecord(
                    s(rm, "device"), s(rm, "android"), s(rm, "at"), s(rm, "app"), ni(rm, "targetSdk", 0)));
            }
            if (!recs.isEmpty()) verMap.put(e.getKey(), List.copyOf(recs));
        }
        for (Map.Entry<String, Object> e : MiniJson.asObj(root.get("bad")).entrySet()) {
            Map<String, Object> bm = MiniJson.asObj(e.getValue());
            String t = s(bm, "text");
            if (!t.isEmpty()) badMap.put(e.getKey(), new SettingsOpsModels.BadVersionInfo(t, s(bm, "fixed")));
        }
        List<SettingsOpsModels.CliVersionItem> items = new ArrayList<>();
        for (Object vo : MiniJson.asArr(root.get("versions"))) {
            String v = vo instanceof String st ? st.trim() : s(MiniJson.asObj(vo), "version").trim();
            if (v.isEmpty()) continue;
            Map<String, Object> vm = vo instanceof Map<?, ?> ? MiniJson.asObj(vo) : Map.of();
            List<SettingsOpsModels.VerifiedRecord> vRecs = verMap.getOrDefault(v, List.of());
            SettingsOpsModels.VerifiedRecord first = vRecs.isEmpty() ? null : vRecs.get(0);
            SettingsOpsModels.BadVersionInfo bad = badMap.get(v);
            items.add(new SettingsOpsModels.CliVersionItem(
                v, first != null ? first.at() : s(vm, "date"), !vRecs.isEmpty() || b(vm, "verified", false),
                first != null ? first.targetSdk() : ni(vm, "targetSdk", 0), vRecs,
                bad != null ? bad.text() : MiniJson.str(vm, "knownIssue", s(vm, "warning")),
                bad != null ? bad.fixed() : s(vm, "fixed"),
                (!cur.isEmpty() && cur.equals(v)) || b(vm, "current", false),
                v.equals(stable), v.equals(latest), !pin.isEmpty() && pin.equals(v), s(vm, "notes")));
        }
        return new SettingsOpsModels.CliVersionsCatalog(
            b(root, "ok", !items.isEmpty()), stable, latest, s(root, "message"),
            s(root, "verifiedError"), items, verMap, badMap);
    }

    static String s(Map<String, Object> m, String k) { return MiniJson.str(m, k, ""); }
    static boolean b(Map<String, Object> m, String k, boolean d) { return MiniJson.bool(m, k, d); }
    static int ni(Map<String, Object> m, String k, int d) { return Math.max(0, MiniJson.numInt(m, k, d)); }
    static String safe(String s) { return s == null ? "" : s; }
    static String firstNonEmpty(String a, String b) { return !a.isEmpty() ? a : b; }

    static List<String> strList(Object raw) {
        List<Object> arr = MiniJson.asArr(raw);
        if (arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            if (o instanceof String st) out.add(st);
        }
        return List.copyOf(out);
    }

    static long nonNegLong(Object v) {
        if (v instanceof Long l) return Math.max(0L, l);
        return v instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0.0
            ? Math.round(n.doubleValue()) : 0L;
    }

    static long optLong(Object v) {
        if (v instanceof Long l) return l >= 0L ? l : -1L;
        return v instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0.0
            ? Math.round(n.doubleValue()) : -1L;
    }
}
