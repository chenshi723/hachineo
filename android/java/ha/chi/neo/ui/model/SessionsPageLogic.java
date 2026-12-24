package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Pure-JVM state, filtering, grouping, fold persistence, and import codec for SessionsPageView. */
public final class SessionsPageLogic {
    public static final int DEFAULT_PAGE_LIMIT = 150, PAGE_STEP = 150;
    public static final String FOLD_PREF_KEY = "cc.sessFold", LEGACY_PIN_FOLD_KEY = "cc.pinFold";

    public enum LiveBadge { NONE, WAITING_PERM, GENERATING, BG_TASK, INTERRUPTED }
    public interface TextProvider { String t(String zh); String f(String zh, Object... args); }
    public static final TextProvider IDENTITY_TEXT = new TextProvider() {
        @Override public String t(String zh) { return zh == null ? "" : zh; }
        @Override public String f(String zh, Object... a) {
            String s = t(zh);
            if (a != null) {
                for (int i = 0; i < a.length; i++) s = s.replace("{" + i + "}", String.valueOf(a[i]));
            }
            return s;
        }
    };

    public record ProjectRef(String id, String name, String path, String color) {
        public ProjectRef { id = UiBlock.safe(id); name = (name == null || name.isEmpty()) ? id : name; path = UiBlock.safe(path); color = sanitizeHexColor(color); }
    }
    public record ChipOption(String id, String label, boolean literalLabel) {}
    public record FilterResolution(String effectiveFilter, List<ChipOption> chips) {}
    public record ImportResult(boolean ok, List<String> imported, List<String> skipped, boolean titleWarning, String error) {}
    public record RelTimeParts(String unit, long value) {}

    public record LiveSets(Set<String> askSids, Set<String> liveSids, Set<String> idleSids, Set<String> intrSids, Set<String> busySids) {
        public static LiveSets fromSnapshot(LiveStatusModels.LiveSnapshot snap) {
            LiveStatusModels.LiveSnapshot s = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap;
            Set<String> ask = new HashSet<>(), live = new HashSet<>(), idle = new HashSet<>(), intr = new HashSet<>(), busy = new HashSet<>();
            for (LiveStatusModels.ActiveRunInfo r : s.runs()) {
                if (r == null || r.sessionId().isEmpty()) continue;
                String sid = r.sessionId(); busy.add(sid);
                if (!r.perms().isEmpty()) ask.add(sid);
                if (r.idle()) idle.add(sid); else live.add(sid);
            }
            for (Map.Entry<String, List<LiveStatusModels.BgTaskInfo>> e : s.acpBg().entrySet())
                if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) { idle.add(e.getKey()); busy.add(e.getKey()); }
            for (LiveStatusModels.InterruptedRun it : s.interrupted()) if (it != null && !it.sessionId().isEmpty()) intr.add(it.sessionId());
            return new LiveSets(Set.copyOf(ask), Set.copyOf(live), Set.copyOf(idle), Set.copyOf(intr), Set.copyOf(busy));
        }
        public boolean isLive(String sid) { return sid != null && (liveSids.contains(sid) || idleSids.contains(sid) || askSids.contains(sid)); }
        public boolean isBusy(String sid) { return sid != null && busySids.contains(sid); }
        public LiveBadge badgeFor(String sid) {
            if (sid == null || sid.isEmpty()) return LiveBadge.NONE;
            if (askSids.contains(sid)) return LiveBadge.WAITING_PERM;
            if (liveSids.contains(sid)) return LiveBadge.GENERATING;
            return idleSids.contains(sid) ? LiveBadge.BG_TASK : (intrSids.contains(sid) ? LiveBadge.INTERRUPTED : LiveBadge.NONE);
        }
    }

    public sealed interface Row permits BannerRow, EmptyRow, GroupHeaderRow, SessionRow, TrashRow, LoadMoreRow, TipRow, ExpandRow { String stableId(); }
    public record BannerRow(String id, String kind, String message, String actionLabel, String actionKey) implements Row { @Override public String stableId() { return "banner:" + id; } }
    public record EmptyRow(String id, String iconName, String title, String subtitle) implements Row { @Override public String stableId() { return "empty:" + id; } }
    public record GroupHeaderRow(String key, String label, int count, boolean folded, boolean showClearMisc) implements Row { @Override public String stableId() { return "grp:" + key; } }
    public record SessionRow(SessionSummary summary, boolean active, boolean selecting, boolean selected, LiveBadge badge, String projectName, String projectColor, boolean scheduled, String snippet, int hitCount, String query) implements Row {
        @Override public String stableId() { return "sess:" + summary.id(); }
    }
    public record TrashRow(DrawerModels.TrashItem item, boolean restoring) implements Row { @Override public String stableId() { return "trash:" + item.id(); } }
    public record LoadMoreRow(int remaining, int nextStep) implements Row { @Override public String stableId() { return "footer:load-more"; } }
    public record TipRow(String id, String text) implements Row { @Override public String stableId() { return "tip:" + id; } }
    public record ExpandRow(String groupKey, String toggleKey, int hidden, boolean expanded) implements Row { @Override public String stableId() { return "expand:" + groupKey; } }
    public record BuildResult(List<Row> rows, List<String> visibleIds, List<String> clearableMiscIds, FilterResolution filters, int shownTotal, int totalCount, int remaining, int liveCount) {}

    private SessionsPageLogic() {}

    public static Map<String, Boolean> parseFoldMap(String rawJson, String legacyPinFold) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        if (rawJson != null && !rawJson.trim().isEmpty()) {
            try { if (MiniJson.parse(rawJson) instanceof Map<?, ?> m) for (Map.Entry<?, ?> e : m.entrySet()) if (e.getKey() instanceof String k && !k.isEmpty() && e.getValue() instanceof Boolean b) out.put(k, b); }
            catch (RuntimeException ignored) { /* Malformed cc.sessFold falls back to defaults */ }
        }
        if (!out.containsKey("pin") && "1".equals(legacyPinFold)) out.put("pin", Boolean.TRUE);
        return out;
    }
    public static String serializeFoldMap(Map<String, Boolean> foldMap) {
        if (foldMap == null || foldMap.isEmpty()) return "{}";
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Boolean> e : foldMap.entrySet()) if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null) out.put(e.getKey(), e.getValue());
        return JsonWriter.stringify(out);
    }
    public static boolean isGroupFolded(Map<String, Boolean> foldMap, String groupKey) {
        return groupKey != null && !groupKey.isEmpty() && ((foldMap != null && foldMap.containsKey(groupKey)) ? Boolean.TRUE.equals(foldMap.get(groupKey)) : groupKey.startsWith("m:"));
    }
    public static String normalizePath(String p) {
        String s = p == null ? "" : p.trim();
        if (s.equals("/sdcard")) s = "/storage/emulated/0";
        else if (s.startsWith("/sdcard/")) s = "/storage/emulated/0" + s.substring(7);
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
    public static String sanitizeHexColor(String c) { String s = c == null ? "" : c.trim(); return s.matches("#[0-9a-fA-F]{6}") ? s : ""; }
    public static ProjectRef findProjectForCwd(List<ProjectRef> projects, String cwd) {
        String c = normalizePath(cwd); ProjectRef best = null; int bestLen = -1;
        if (c.isEmpty() || projects == null) return null;
        for (ProjectRef p : projects) {
            if (p == null) continue;
            String r = normalizePath(p.path());
            if (!r.isEmpty() && (c.equals(r) || c.startsWith(r + "/")) && r.length() > bestLen) { best = p; bestLen = r.length(); }
        }
        return best;
    }
    public static boolean matchesFilter(SessionSummary s, String filterKey, LiveSets live, List<ProjectRef> projects, Set<String> schedSids) {
        if (s == null) return false;
        String flt = (filterKey == null || filterKey.isEmpty()) ? "all" : filterKey;
        if (flt.startsWith("p:")) { ProjectRef p = findProjectForCwd(projects, s.cwd()); return p != null && flt.substring(2).equals(p.id()); }
        return switch (flt) {
            case "all" -> true;
            case "live" -> live != null && live.isLive(s.id());
            case "pin" -> s.pinned() > 0L;
            case "none" -> findProjectForCwd(projects, s.cwd()) == null;
            case "sched" -> schedSids != null && schedSids.contains(s.id());
            default -> true;
        };
    }
    public static FilterResolution resolveFilters(List<SessionSummary> allSessions, String requestedFilter, LiveSets live, List<ProjectRef> projects, Set<String> schedSids) {
        List<SessionSummary> src = allSessions == null ? List.of() : allSessions;
        List<ChipOption> cand = new ArrayList<>();
        cand.add(new ChipOption("all", "全部", false)); cand.add(new ChipOption("live", "在跑", false)); cand.add(new ChipOption("pin", "置顶", false));
        if (projects != null && !projects.isEmpty()) {
            cand.add(new ChipOption("none", "不在项目里", false));
            for (ProjectRef p : projects) if (p != null && !p.id().isEmpty()) cand.add(new ChipOption("p:" + p.id(), p.name(), true));
        }
        cand.add(new ChipOption("sched", "定时任务", false));
        List<ChipOption> vis = new ArrayList<>(); String eff = "all";
        for (ChipOption c : cand) {
            boolean keep = "all".equals(c.id());
            if (!keep) for (SessionSummary s : src) if (matchesFilter(s, c.id(), live, projects, schedSids)) { keep = true; break; }
            if (keep) { vis.add(c); if (c.id().equals(requestedFilter)) eff = c.id(); }
        }
        return new FilterResolution(eff, List.copyOf(vis));
    }
    public static Set<String> pruneSelection(Set<String> selected, List<String> visibleIds) {
        if (selected == null || selected.isEmpty() || visibleIds == null || visibleIds.isEmpty()) return Set.of();
        Set<String> vis = new HashSet<>(visibleIds), out = new LinkedHashSet<>();
        for (String id : selected) if (vis.contains(id)) out.add(id);
        return out;
    }
    public static List<String> eligibleMiscIds(List<SessionSummary> baseSessions, List<String> visibleMiscIds, LiveSets live) {
        if (baseSessions == null || visibleMiscIds == null || visibleMiscIds.isEmpty()) return List.of();
        Set<String> vis = new HashSet<>(visibleMiscIds); List<String> out = new ArrayList<>();
        for (SessionSummary s : baseSessions) if (s != null && s.misc() && s.pinned() == 0L && vis.contains(s.id()) && (live == null || !live.isBusy(s.id()))) out.add(s.id());
        return List.copyOf(out);
    }
    public static BuildResult buildSessionView(
        List<SessionSummary> baseSessions, int serverTotal, String loadErr, String activeSessionId, String requestedFilter,
        String rawQuery, List<DrawerModels.SearchHit> searchHits, int searchTotal, String searchErr, boolean selecting,
        Set<String> selectedIds, Map<String, Boolean> foldMap, LiveStatusModels.LiveSnapshot snap,
        List<ProjectRef> projects, Set<String> schedSids, long nowMs, TextProvider tr
    ) {
        TextProvider tx = tr == null ? IDENTITY_TEXT : tr;
        List<SessionSummary> base = baseSessions == null ? List.of() : baseSessions;
        LiveStatusModels.LiveSnapshot liveSnap = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap;
        LiveSets live = LiveSets.fromSnapshot(liveSnap);
        List<SessionSummary> all = DrawerLogic.mergeWithLiveRuns(base, liveSnap.runs());
        String q = rawQuery == null ? "" : rawQuery.trim();
        int total = Math.max(serverTotal, base.size()) + Math.max(0, all.size() - base.size()), rem = Math.max(0, total - all.size()), liveCnt = 0;
        for (SessionSummary s : all) if (live.isLive(s.id())) liveCnt++;
        FilterResolution filters = resolveFilters(all, requestedFilter, live, projects, schedSids);
        String flt = filters.effectiveFilter();
        Set<String> sel = selectedIds == null ? Set.of() : selectedIds, sc = schedSids == null ? Set.of() : schedSids;
        List<Row> rows = new ArrayList<>(); List<String> visIds = new ArrayList<>();
        if (q.isEmpty() && all.isEmpty()) {
            rows.add(loadErr != null && !loadErr.isEmpty()
                ? new BannerRow("sess-err", "err", tx.f("会话列表没读到：{0}", loadErr), tx.t("重试"), "retry-sessions")
                : new EmptyRow("sess-empty", "ic_sessions", tx.t("还没有历史会话。"), ""));
            return new BuildResult(List.copyOf(rows), List.of(), List.of(), filters, 0, total, 0, liveCnt);
        }
        if (!q.isEmpty()) {
            Map<String, SessionSummary> byId = new HashMap<>(base.size() * 2 + 1);
            for (SessionSummary s : base) if (s != null) byId.putIfAbsent(s.id(), s);
            if (searchErr != null && !searchErr.isEmpty()) rows.add(new BannerRow("search-err", "err", tx.f("搜索失败：{0}", searchErr), tx.t("重试"), "retry-search"));
            else if (searchHits == null) rows.add(new BannerRow("searching", "info", tx.t("正在搜索对话内容…"), "", ""));
            if (searchHits != null) {
                for (DrawerModels.SearchHit h : searchHits) {
                    SessionSummary merged = mergeSearchHit(h, byId.get(h.id()));
                    if (matchesFilter(merged, flt, live, projects, sc)) {
                        visIds.add(h.id());
                        rows.add(makeRow(merged, activeSessionId, selecting, sel.contains(h.id()), live, projects, sc, h.snippet(), h.count(), q));
                    }
                }
            } else {
                String lo = q.toLowerCase(Locale.ROOT);
                for (SessionSummary s : base) if (s != null && s.title().toLowerCase(Locale.ROOT).contains(lo) && matchesFilter(s, flt, live, projects, sc)) {
                    visIds.add(s.id()); rows.add(makeRow(s, activeSessionId, selecting, sel.contains(s.id()), live, projects, sc, "", 0, q));
                }
            }
            if (visIds.isEmpty() && searchHits != null) rows.add(new EmptyRow("search-none", "ic_search", tx.f("没有找到包含「{0}」的会话。", q), ""));
            else if (searchHits != null && searchTotal > searchHits.size()) rows.add(new TipRow("search-cap", tx.f("只显示前 {0} 个，一共命中 {1} 个，换个更具体的词试试", searchHits.size(), searchTotal)));
            return new BuildResult(List.copyOf(rows), List.copyOf(visIds), List.of(), filters, all.size(), total, rem, liveCnt);
        }
        if (loadErr != null && !loadErr.isEmpty()) rows.add(new BannerRow("sess-stale", "err", tx.f("列表没刷新上（下面是上次的）：{0}", loadErr), tx.t("重试"), "retry-sessions"));
        List<SessionSummary> shown = new ArrayList<>();
        for (SessionSummary s : all) if (matchesFilter(s, flt, live, projects, sc)) shown.add(s);
        long[] b = DrawerLogic.localDayBoundaries(nowMs);
        List<DrawerModels.SessionGroup> groups = DrawerLogic.groupSessions(shown, b[0], b[1], b[2]);
        List<String> visMisc = new ArrayList<>();
        for (DrawerModels.SessionGroup g : groups) if ("misc".equals(g.key())) for (SessionSummary s : g.items()) visMisc.add(s.id());
        List<String> clearable = eligibleMiscIds(base, visMisc, live);
        for (DrawerModels.SessionGroup g : groups) {
            boolean folded = isGroupFolded(foldMap, g.key());
            rows.add(new GroupHeaderRow(g.key(), g.label(), g.items().size(), folded, "misc".equals(g.key()) && !selecting && !clearable.isEmpty()));
            boolean actBeyond = "pin".equals(g.key()) && activeSessionId != null && !activeSessionId.isEmpty() && indexIn(g.items(), activeSessionId) >= SessionsListShape.PIN_PREVIEW;
            int cap = SessionsListShape.pinCap(g.key(), g.items().size(), actBeyond, folded, selecting, flt, foldMap), shownN = 0, hidden = 0;
            for (SessionSummary s : g.items()) {
                boolean act = s.id().equals(activeSessionId);
                if (folded && !act) continue;
                if (cap > 0 && shownN >= cap && !act) { hidden++; continue; }
                shownN++; visIds.add(s.id()); rows.add(makeRow(s, activeSessionId, selecting, sel.contains(s.id()), live, projects, sc, "", 0, ""));
            }
            if (cap == SessionsListShape.EXPANDED || hidden > 0) rows.add(new ExpandRow(g.key(), SessionsListShape.PIN_EXPAND_KEY, hidden, cap == SessionsListShape.EXPANDED));
        }
        if (rem > 0) rows.add(new LoadMoreRow(rem, Math.min(PAGE_STEP, rem)));
        return new BuildResult(List.copyOf(rows), List.copyOf(visIds), clearable, filters, all.size(), total, rem, liveCnt);
    }

    private static int indexIn(List<SessionSummary> items, String sid) { for (int i = 0; i < items.size(); i++) if (sid.equals(items.get(i).id())) return i; return -1; }
    private static SessionSummary mergeSearchHit(DrawerModels.SearchHit h, SessionSummary b) {
        SessionSummary hs = h.toSummary();
        if (b == null) return hs;
        String title = ("(无标题)".equals(hs.title()) && !b.title().isEmpty()) ? b.title() : hs.title();
        return new SessionSummary(hs.id(), title, hs.mtime() > 0L ? hs.mtime() : b.mtime(), hs.pinned() > 0L ? hs.pinned() : b.pinned(), b.misc(), hs.sizeKb() > 0 ? hs.sizeKb() : b.sizeKb(), hs.cwd().isEmpty() ? b.cwd() : hs.cwd());
    }
    private static SessionRow makeRow(SessionSummary s, String activeSid, boolean selecting, boolean selected, LiveSets live, List<ProjectRef> projects, Set<String> schedSids, String snippet, int hitCount, String query) {
        ProjectRef p = findProjectForCwd(projects, s.cwd());
        return new SessionRow(s, s.id().equals(activeSid), selecting, selected, live.badgeFor(s.id()), p == null ? "" : p.name(), p == null ? "" : p.color(), schedSids.contains(s.id()), snippet, hitCount, query);
    }
    public static List<Row> buildTrashRows(List<DrawerModels.TrashItem> items, String err, Set<String> restoringIds, TextProvider tr) {
        TextProvider tx = tr == null ? IDENTITY_TEXT : tr; List<Row> rows = new ArrayList<>();
        if (err != null && !err.isEmpty()) rows.add(new BannerRow("trash-err", "err", tx.f("回收站没读到：{0}", err), tx.t("重试"), "retry-trash"));
        if (items == null || items.isEmpty()) { if (rows.isEmpty()) rows.add(new EmptyRow("trash-empty", "ic_trash", tx.t("回收站是空的。"), "")); return List.copyOf(rows); }
        Set<String> rest = restoringIds == null ? Set.of() : restoringIds;
        for (DrawerModels.TrashItem it : items) if (it != null) rows.add(new TrashRow(it, rest.contains(it.id())));
        return List.copyOf(rows);
    }
    public static ImportResult parseImportResponse(int statusCode, String body, String transportError) {
        boolean ok2xx = statusCode >= 200 && statusCode < 300;
        String fallback = (transportError == null || transportError.isEmpty()) ? "导入失败" : transportError;
        try {
            if (!(MiniJson.parse(body) instanceof Map<?, ?> parsed)) return new ImportResult(false, List.of(), List.of(), false, fallback);
            Map<String, Object> m = MiniJson.asObj(parsed);
            List<String> imp = toStringList(m.get("imported")), skip = toStringList(m.get("skipped"));
            String msg = MiniJson.str(m, "message", MiniJson.str(m, "error", fallback));
            if (!ok2xx || (m.containsKey("ok") && !MiniJson.bool(m, "ok", false))) return new ImportResult(false, imp, skip, false, msg.isEmpty() ? fallback : msg);
            return new ImportResult(true, imp, skip, MiniJson.bool(m, "titleWarning", false), "");
        } catch (Exception e) { return new ImportResult(false, List.of(), List.of(), false, ok2xx ? (e.getMessage() == null ? fallback : e.getMessage()) : fallback); }
    }
    public static Set<String> parseSchedSids(String json) {
        if (json == null || json.isEmpty()) return Set.of();
        try { return Set.copyOf(toStringList(MiniJson.asObj(MiniJson.parse(json)).get("sids"))); }
        catch (Exception ignored) { /* Malformed /api/sched falls back to empty set */ return Set.of(); }
    }
    public static String formatSize(long bytes) {
        if (bytes <= 0L) return "";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1048576L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return bytes < 1073741824L ? String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0) : String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
    }
    public static RelTimeParts relativeTimeParts(long ms, long nowMs) {
        long diff = Math.max(0L, (nowMs > 0L ? nowMs : System.currentTimeMillis()) - ms);
        if (diff < 60_000L) return new RelTimeParts("just", 0L);
        if (diff < 3_600_000L) return new RelTimeParts("min", diff / 60_000L);
        if (diff < 86_400_000L) return new RelTimeParts("hour", diff / 3_600_000L);
        return diff < 2_592_000_000L ? new RelTimeParts("day", diff / 86_400_000L) : new RelTimeParts("date", ms);
    }
    public static List<int[]> findMatchRanges(String text, String query) {
        if (text == null || text.isEmpty() || query == null || query.trim().isEmpty()) return List.of();
        String lo = text.toLowerCase(Locale.ROOT), needle = query.trim().toLowerCase(Locale.ROOT);
        if (lo.length() != text.length() || needle.isEmpty()) return List.of();
        List<int[]> out = new ArrayList<>();
        for (int i = 0, j; (j = lo.indexOf(needle, i)) >= 0; i = j + needle.length()) out.add(new int[] { j, j + needle.length() });
        return out;
    }
    public static String baseNameOf(String path) {
        if (path == null || path.isEmpty()) return "sessions.zip";
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return (i >= 0 && i + 1 < path.length()) ? path.substring(i + 1) : path;
    }
    public static String parentDirOf(String path) { int i = path == null ? -1 : path.lastIndexOf('/'); return i > 0 ? path.substring(0, i) : ""; }
    private static List<String> toStringList(Object raw) {
        List<Object> arr = MiniJson.asArr(raw); List<String> out = new ArrayList<>(arr.size());
        for (Object o : arr) if (o instanceof String s && !s.isEmpty()) out.add(s);
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }
}
