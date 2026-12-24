package ha.chi.neo.ui.drawer;

import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 纯行列表构造器（将对话/搜索/回收站/书签状态转为扁平 DrawerRow 列表，供 SessionDrawerView 提交给 ListAdapter）。
 */
public final class DrawerRowBuilder {
    record SessionBuildResult(List<DrawerRow> rows, List<String> clearableMiscIds, int liveCount) {}

    public record RowSnapshot(
        String kind, String stableId, String text, String sessionId,
        boolean active, String statusBadge, int badgeTone
    ) {}

    public record SessionRowsResult(List<RowSnapshot> rows, List<String> clearableMiscIds, int liveCount) {}

    private DrawerRowBuilder() {}

    static List<DrawerRow> buildTrashRows(List<DrawerModels.TrashItem> trashItems) {
        if (trashItems == null || trashItems.isEmpty()) {
            return List.of(new DrawerRow.FooterRow("trash-empty", NativeTheme.t("回收站是空的"), false));
        }
        List<DrawerRow> rows = new ArrayList<>(trashItems.size());
        for (DrawerModels.TrashItem t : trashItems) rows.add(new DrawerRow.TrashRow(t));
        return rows;
    }

    static List<DrawerRow> buildBookmarkRows(
        List<DrawerModels.BookmarkItem> bookmarks,
        List<SessionSummary> sessions
    ) {
        if (bookmarks == null || bookmarks.isEmpty()) {
            return List.of(new DrawerRow.FooterRow("bm-empty", NativeTheme.t("暂无书签，点消息底部的书签图标即可添加"), false));
        }
        Map<String, String> titles = new LinkedHashMap<>();
        if (sessions != null) {
            for (SessionSummary s : sessions) titles.put(s.id(), s.title());
        }
        Map<String, List<DrawerModels.BookmarkItem>> grouped = new LinkedHashMap<>();
        for (DrawerModels.BookmarkItem b : bookmarks) {
            grouped.computeIfAbsent(b.sid(), k -> new ArrayList<>()).add(b);
        }
        List<DrawerRow> rows = new ArrayList<>();
        for (Map.Entry<String, List<DrawerModels.BookmarkItem>> e : grouped.entrySet()) {
            List<DrawerModels.BookmarkItem> grp = e.getValue();
            String title = titles.getOrDefault(e.getKey(), grp.get(0).title());
            rows.add(new DrawerRow.BookmarkGroup(e.getKey(), title));
            for (DrawerModels.BookmarkItem b : grp) rows.add(new DrawerRow.BookmarkRow(b));
        }
        return rows;
    }

    static SessionBuildResult buildSessionRows(
        List<SessionSummary> sessions,
        int totalSessions,
        String activeSessionId,
        String filter,
        String searchQuery,
        List<DrawerModels.SearchHit> searchHits,
        int searchTotal,
        String searchError,
        LiveStatusModels.LiveSnapshot liveSnapshot,
        Predicate<String> isGroupFolded
    ) {
        return buildSessionRows(sessions, totalSessions, activeSessionId, filter, searchQuery,
            searchHits, searchTotal, searchError, liveSnapshot, isGroupFolded, false);
    }

    static SessionBuildResult buildSessionRows(
        List<SessionSummary> sessions,
        int totalSessions,
        String activeSessionId,
        String filter,
        String searchQuery,
        List<DrawerModels.SearchHit> searchHits,
        int searchTotal,
        String searchError,
        LiveStatusModels.LiveSnapshot liveSnapshot,
        Predicate<String> isGroupFolded,
        boolean showSrHint
    ) {
        return buildSessionRows(sessions, totalSessions, activeSessionId, filter, searchQuery,
            searchHits, searchTotal, searchError, liveSnapshot, isGroupFolded, showSrHint, System.currentTimeMillis());
    }

    static SessionBuildResult buildSessionRows(
        List<SessionSummary> sessions,
        int totalSessions,
        String activeSessionId,
        String filter,
        String searchQuery,
        List<DrawerModels.SearchHit> searchHits,
        int searchTotal,
        String searchError,
        LiveStatusModels.LiveSnapshot liveSnapshot,
        Predicate<String> isGroupFolded,
        boolean showSrHint,
        long nowMs
    ) {
        List<SessionSummary> safeSessions = sessions == null ? List.of() : sessions;
        Set<String> askSids = new HashSet<>();
        Set<String> liveSids = new HashSet<>();
        Set<String> idleSids = new HashSet<>();
        Set<String> intrSids = new HashSet<>();
        LiveStatusModels.LiveSnapshot snap = liveSnapshot == null ? LiveStatusModels.LiveSnapshot.EMPTY : liveSnapshot;
        for (LiveStatusModels.ActiveRunInfo r : snap.runs()) {
            if (r.sessionId().isEmpty()) continue;
            if (!r.perms().isEmpty()) askSids.add(r.sessionId());
            if (r.idle()) idleSids.add(r.sessionId());
            else liveSids.add(r.sessionId());
        }
        idleSids.addAll(snap.acpBg().keySet());
        for (LiveStatusModels.InterruptedRun it : snap.interrupted()) {
            if (!it.sessionId().isEmpty()) intrSids.add(it.sessionId());
        }
        Set<String> anyLive = new HashSet<>(liveSids);
        anyLive.addAll(idleSids);
        anyLive.addAll(askSids);

        List<DrawerRow> rows = new ArrayList<>();
        String q = searchQuery == null ? "" : searchQuery.trim();
        if (!q.isEmpty()) {
            if (searchError != null && !searchError.isEmpty()) {
                rows.add(new DrawerRow.FooterRow("search-err", NativeTheme.f("搜索失败：{0}", searchError), false));
            } else if (searchHits == null) {
                rows.add(new DrawerRow.FooterRow("searching", NativeTheme.t("正在搜索全文内容…"), false));
                String lo = q.toLowerCase(Locale.ROOT);
                for (SessionSummary s : safeSessions) {
                    if (s.title().toLowerCase(Locale.ROOT).contains(lo)) {
                        rows.add(makeRow(s, activeSessionId, askSids, liveSids, idleSids, intrSids, "", 0));
                    }
                }
            } else if (searchHits.isEmpty()) {
                rows.add(new DrawerRow.FooterRow("search-none", NativeTheme.f("没有找到包含「{0}」的会话", q), false));
            } else {
                for (DrawerModels.SearchHit h : searchHits) {
                    rows.add(makeRow(h.toSummary(), activeSessionId, askSids, liveSids, idleSids, intrSids, h.snippet(), h.count()));
                }
                if (searchTotal > searchHits.size()) {
                    rows.add(new DrawerRow.FooterRow("search-cap",
                        NativeTheme.f("仅展示前 {0} 条，共命中 {1} 条", searchHits.size(), searchTotal), false));
                }
            }
            return new SessionBuildResult(rows, List.of(), anyLive.size());
        }

        List<SessionSummary> merged = DrawerLogic.mergeWithLiveRuns(safeSessions, snap.runs());
        List<SessionSummary> filtered = DrawerLogic.filterSessions(merged, filter, anyLive);
        if (filtered.isEmpty()) {
            rows.add(new DrawerRow.FooterRow("sess-empty", NativeTheme.t("暂无对话"), false));
            return new SessionBuildResult(rows, List.of(), anyLive.size());
        }

        List<DrawerModels.SessionGroup> groups = DrawerLogic.groupSidebarSessions(filtered, nowMs);
        List<String> miscIds = new ArrayList<>();
        boolean anyOpen = false;
        for (DrawerModels.SessionGroup g : groups) {
            boolean folded = isGroupFolded != null && isGroupFolded.test(g.key());
            if (!folded) anyOpen = true;
            boolean isMisc = "misc".equals(g.key());
            if (isMisc) {
                for (SessionSummary ms : g.items()) {
                    if (!anyLive.contains(ms.id())) miscIds.add(ms.id());
                }
            }
            rows.add(new DrawerRow.GroupHeader(g.key(), g.label(), g.items().size(), folded, isMisc && !miscIds.isEmpty()));
            for (SessionSummary s : g.items()) {
                if (folded) continue;
                rows.add(makeRow(s, activeSessionId, askSids, liveSids, idleSids, intrSids, "", 0));
            }
        }
        int remaining = totalSessions - safeSessions.size();
        if (remaining > 0 && "all".equals(filter)) {
            rows.add(new DrawerRow.FooterRow("load-more", NativeTheme.f("还有 {0} 个更早会话 · 点此加载更多", remaining), true));
        }
        if (showSrHint && anyOpen) {
            rows.add(new DrawerRow.FooterRow("sr-hint", NativeTheme.t("长按会话：置顶、重命名、导出、删除"), false));
        }
        return new SessionBuildResult(rows, miscIds, anyLive.size());
    }

    private static DrawerRow.SessionRow makeRow(
        SessionSummary s,
        String activeSid,
        Set<String> askSids,
        Set<String> liveSids,
        Set<String> idleSids,
        Set<String> intrSids,
        String snippet,
        int hitCount
    ) {
        String badge = "";
        int tone = 0;
        if (askSids.contains(s.id())) { badge = NativeTheme.t("等你确认"); tone = 2; }
        else if (liveSids.contains(s.id())) { badge = NativeTheme.t("生成中"); tone = 1; }
        else if (idleSids.contains(s.id())) { badge = NativeTheme.t("后台任务"); tone = 0; }
        else if (intrSids.contains(s.id())) { badge = NativeTheme.t("已中断"); tone = 2; }
        return new DrawerRow.SessionRow(s, s.id().equals(activeSid), badge, tone, snippet, hitCount);
    }

    public static SessionRowsResult buildSessionRowsSnapshot(
        List<SessionSummary> sessions, int totalSessions, String activeSessionId, String filter,
        String searchQuery, List<DrawerModels.SearchHit> searchHits, int searchTotal, String searchError,
        LiveStatusModels.LiveSnapshot liveSnapshot, Predicate<String> isGroupFolded
    ) {
        return toSnapshotResult(buildSessionRows(sessions, totalSessions, activeSessionId, filter, searchQuery,
            searchHits, searchTotal, searchError, liveSnapshot, isGroupFolded));
    }

    public static SessionRowsResult buildSessionRowsSnapshot(
        List<SessionSummary> sessions, int totalSessions, String activeSessionId, String filter,
        String searchQuery, List<DrawerModels.SearchHit> searchHits, int searchTotal, String searchError,
        LiveStatusModels.LiveSnapshot liveSnapshot, Predicate<String> isGroupFolded, boolean showSrHint
    ) {
        return toSnapshotResult(buildSessionRows(sessions, totalSessions, activeSessionId, filter, searchQuery,
            searchHits, searchTotal, searchError, liveSnapshot, isGroupFolded, showSrHint));
    }

    public static SessionRowsResult buildSessionRowsSnapshot(
        List<SessionSummary> sessions, int totalSessions, String activeSessionId, String filter,
        String searchQuery, List<DrawerModels.SearchHit> searchHits, int searchTotal, String searchError,
        LiveStatusModels.LiveSnapshot liveSnapshot, Predicate<String> isGroupFolded, boolean showSrHint, long nowMs
    ) {
        return toSnapshotResult(buildSessionRows(sessions, totalSessions, activeSessionId, filter, searchQuery,
            searchHits, searchTotal, searchError, liveSnapshot, isGroupFolded, showSrHint, nowMs));
    }

    private static SessionRowsResult toSnapshotResult(SessionBuildResult res) {
        List<RowSnapshot> out = new ArrayList<>(res.rows().size());
        for (DrawerRow row : res.rows()) out.add(toRowSnapshot(row));
        return new SessionRowsResult(List.copyOf(out), List.copyOf(res.clearableMiscIds()), res.liveCount());
    }

    private static RowSnapshot toRowSnapshot(DrawerRow row) {
        if (row instanceof DrawerRow.GroupHeader g)
            return new RowSnapshot("group", g.stableId(), g.label(), "", false, "", 0);
        if (row instanceof DrawerRow.SessionRow s)
            return new RowSnapshot("session", s.stableId(), s.summary().title(), s.summary().id(),
                s.active(), s.statusBadge(), s.badgeTone());
        if (row instanceof DrawerRow.TrashRow t)
            return new RowSnapshot("trash", t.stableId(), t.item().title(), t.item().id(), false, "", 0);
        if (row instanceof DrawerRow.BookmarkGroup bg)
            return new RowSnapshot("bookmark-group", bg.stableId(), bg.title(), bg.sid(), false, "", 0);
        if (row instanceof DrawerRow.BookmarkRow b)
            return new RowSnapshot("bookmark", b.stableId(), b.item().excerpt(), b.item().sid(), false, "", 0);
        DrawerRow.FooterRow f = (DrawerRow.FooterRow) row;
        return new RowSnapshot("footer", f.stableId(), f.text(), "", false, "", 0);
    }
}
