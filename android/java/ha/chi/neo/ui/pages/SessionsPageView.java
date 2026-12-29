package ha.chi.neo.ui.pages;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** 原生中栏「会话管理」整页（四态列表、300ms 防抖搜索与折叠持久化；导入/导出/回收站操作拆入 SessionsPageActions）。 */
public final class SessionsPageView extends FrameLayout implements CenterPageView, SessionsListAdapter.Listener, SessionsPageActions.Host {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long SEARCH_DEBOUNCE_MS = 300L;
    private static final SessionsPageLogic.TextProvider TR = new SessionsPageLogic.TextProvider() {
        @Override public String t(String zh) { return NativeTheme.t(zh); }
        @Override public String f(String zh, Object... args) { return NativeTheme.f(zh, args); }
    };

    private final Context appCtx;
    private final CenterPageHost host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread th = new Thread(r, "hachineo-sessions-page"); th.setDaemon(true); return th;
    });
    private final LinearLayout column;
    private final SessionsPageModeBar modeBarCtrl;
    private final SessionsPageActions actions;
    private final FormControlsKit.SearchBox searchBox;
    private final SessionsChipStrip chipStrip;
    private final RecyclerView recycler;
    private final SessionsListAdapter adapter;
    private final Set<String> selectedIds = new LinkedHashSet<>();
    private final Set<String> purgingIds = new HashSet<>();
    private final Map<String, Boolean> foldMap = new LinkedHashMap<>();

    private NativeTheme theme;
    private SessionsPageModeBar.Mode mode = SessionsPageModeBar.Mode.LIST;
    private boolean visible, destroyed, purgingAll;
    private int insetL, insetT, insetR, insetB, serverTotal, keepDays = 30, searchTotal;
    private int sessSeq, trashSeq, searchSeq, auxSeq, sessionLimit = SessionsPageLogic.DEFAULT_PAGE_LIMIT;
    private String activeFilter = "all", searchQuery = "", sessErr = "", trashErr = "", searchErr = "";
    private List<SessionSummary> sessions = Collections.emptyList();
    private List<DrawerModels.TrashItem> trashItems = Collections.emptyList();
    private List<DrawerModels.SearchHit> searchHits;
    private List<SessionsPageLogic.ProjectRef> projects = Collections.emptyList();
    private List<String> visibleIds = Collections.emptyList();
    private List<String> clearableMiscIds = Collections.emptyList();
    private List<SessionsChipStrip.FilterSpec> lastFilters = Collections.emptyList();
    private LiveStatusModels.LiveSnapshot liveSnapshot = LiveStatusModels.LiveSnapshot.EMPTY;
    private NativeDrawerClient.ExportResult exportedResult;
    private Runnable pendingSearch;

    public SessionsPageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.host = host;
        this.theme = theme != null ? theme : NativeTheme.defaultTheme(ctx);
        this.actions = new SessionsPageActions(this);
        column = new LinearLayout(ctx);
        column.setOrientation(LinearLayout.VERTICAL);
        addView(column, new LayoutParams(MP, MP, Gravity.CENTER_HORIZONTAL));
        searchBox = new FormControlsKit.SearchBox(ctx, this.theme, NativeTheme.t("搜索对话内容…"));
        searchBox.setHeightDp(40);
        searchBox.setOnTextChanged(this::onSearchInput);
        searchBox.setOnSubmit(this::fireSearchNow);
        column.addView(searchBox, SessionsListAdapter.llp(MP, this.theme.dp(40), 0, 0, 0, this.theme.dp(10)));
        chipStrip = new SessionsChipStrip(ctx, this.theme);
        chipStrip.setOnFilterSelect(id -> { activeFilter = id; renderAll(); });
        column.addView(chipStrip, SessionsListAdapter.llp(MP, WC, 0, 0, 0, this.theme.dp(4)));
        LinearLayout modeBar = new LinearLayout(ctx);
        modeBar.setOrientation(LinearLayout.VERTICAL);
        modeBar.setVisibility(GONE);
        column.addView(modeBar, SessionsListAdapter.llp(MP, WC, 0, 0, 0, this.theme.dp(8)));
        modeBarCtrl = new SessionsPageModeBar(ctx, modeBar, createModeBarActions());
        adapter = new SessionsListAdapter(this.theme, this);
        recycler = new RecyclerView(ctx);
        recycler.setLayoutManager(new LinearLayoutManager(ctx));
        recycler.setAdapter(adapter);
        recycler.setItemAnimator(null);
        recycler.setOverScrollMode(OVER_SCROLL_NEVER);
        recycler.setClipToPadding(false);
        column.addView(recycler, new LinearLayout.LayoutParams(MP, 0, 1f));
        applyTheme(this.theme);
    }

    private SessionsPageModeBar.Actions createModeBarActions() {
        return new SessionsPageModeBar.Actions() {
            @Override public void onToggleSelectAll() { toggleSelectAll(); }
            @Override public void onConfirmExportSelected() { actions.confirmExport(new ArrayList<>(selectedIds)); }
            @Override public void onConfirmTrashSelected() { actions.confirmBatchTrash(new ArrayList<>(selectedIds)); }
            @Override public void onExitSelectMode() { toggleSelectMode(); }
            @Override public void onSaveExportedAs() {
                if (host != null && exportedResult != null) host.saveAsFromGateway(exportedResult.file(), SessionsPageLogic.baseNameOf(exportedResult.file()), "application/zip");
            }
            @Override public void onShareExported() {
                if (host != null && exportedResult != null) host.shareGatewayFile(exportedResult.file(), "application/zip");
            }
            @Override public void onOpenExportedDir() {
                String d = exportedResult == null ? "" : SessionsPageLogic.parentDirOf(exportedResult.file());
                if (host != null && !d.isEmpty()) host.openFiles(d);
            }
            @Override public void onCloseExported() { mode = SessionsPageModeBar.Mode.LIST; exportedResult = null; renderAll(); }
            @Override public void onConfirmEmptyTrash() {
                confirmPurge(Collections.emptyList(), true, NativeTheme.t("清空回收站"),
                    NativeTheme.f("彻底删除回收站里全部 {0} 个会话？不可恢复。", trashItems.size()), NativeTheme.t("全部删除"));
            }
            @Override public void onExitTrashMode() { toggleTrashMode(); }
        };
    }

    @Override public Context uiContext() { return getContext(); }
    @Override public Context appContext() { return appCtx; }
    @Override public CenterPageHost centerHost() { return host; }
    @Override public NativeTheme theme() { return theme; }
    @Override public boolean isDestroyed() { return destroyed; }
    @Override public int keepDays() { return keepDays; }
    @Override public LiveStatusModels.LiveSnapshot liveSnapshot() { return liveSnapshot; }
    @Override public List<SessionsPageLogic.ProjectRef> projects() { return projects; }
    @Override public void exitTrashIfNeeded() { if (mode == SessionsPageModeBar.Mode.TRASH) { mode = SessionsPageModeBar.Mode.LIST; trashSeq++; } }
    @Override public void onExportSucceeded(NativeDrawerClient.ExportResult r) { exportedResult = r; mode = SessionsPageModeBar.Mode.EXPORTED; selectedIds.clear(); renderAll(); }
    @Override public void onBatchTrashDone(boolean exitSelect) { if (exitSelect) { mode = SessionsPageModeBar.Mode.LIST; selectedIds.clear(); } loadSessions(); }

    @Override public String pageId() { return "sessions"; }
    @Override public View asView() { return this; }
    @Override public void onLeave() { visible = false; sessSeq++; trashSeq++; auxSeq++; cancelPendingSearch(); actions.dismissOverlays(); }
    @Override public void onResume() { if (visible && !destroyed) refreshCurrentView(); }
    @Override public void setInsets(int l, int t, int r, int b) {
        insetL = Math.max(0, l); insetT = Math.max(0, t); insetR = Math.max(0, r); insetB = Math.max(0, b);
        syncPadding();
    }
    @Override public void destroy() {
        destroyed = true; visible = false; sessSeq++; trashSeq++; auxSeq++;
        cancelPendingSearch(); actions.dismissOverlays(); ui.removeCallbacksAndMessages(null); io.shutdownNow();
    }
    @Override protected void onMeasure(int ws, int hs) {
        ViewGroup.LayoutParams lp = column.getLayoutParams();
        if (lp != null && theme != null && MeasureSpec.getMode(ws) != MeasureSpec.UNSPECIFIED) {
            int avail = Math.max(0, MeasureSpec.getSize(ws) - getPaddingLeft() - getPaddingRight());
            lp.width = Math.min(avail, theme.dp(SkinPageMetrics.PAGE_MAX_W_NARROW_DP));
        }
        super.onMeasure(ws, hs);
    }

    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true;
        foldMap.clear();
        foldMap.putAll(SessionsPageLogic.parseFoldMap(
            UiPrefsStore.getString(appCtx, SessionsPageLogic.FOLD_PREF_KEY, "{}"),
            UiPrefsStore.getString(appCtx, SessionsPageLogic.LEGACY_PIN_FOLD_KEY, "")));
        liveSnapshot = host != null && host.latestLiveSnapshot() != null
            ? host.latestLiveSnapshot() : LiveStatusModels.LiveSnapshot.EMPTY;
        if (sessions.isEmpty() && host != null && host.cachedSessions() != null && !host.cachedSessions().isEmpty()) {
            sessions = new ArrayList<>(host.cachedSessions());
            serverTotal = Math.max(serverTotal, sessions.size());
        }
        if ("trash".equals(sub)) enterTrashMode();
        else {
            if (mode == SessionsPageModeBar.Mode.TRASH) { mode = SessionsPageModeBar.Mode.LIST; trashSeq++; }
            renderAll(); loadSessions(); loadAuxData();
        }
    }

    @Override public boolean onBackPressed() {
        if (actions.dismissPopupIfShowing()) return true;
        if (mode == SessionsPageModeBar.Mode.EXPORTED) { mode = SessionsPageModeBar.Mode.LIST; exportedResult = null; renderAll(); return true; }
        if (mode == SessionsPageModeBar.Mode.SELECT) { mode = SessionsPageModeBar.Mode.LIST; selectedIds.clear(); renderAll(); return true; }
        if (mode == SessionsPageModeBar.Mode.TRASH) { mode = SessionsPageModeBar.Mode.LIST; trashSeq++; renderAll(); loadSessions(); return true; }
        if (!searchQuery.isEmpty()) { searchBox.setText(""); return true; }
        return false;
    }

    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        syncPadding(); searchBox.applyTheme(next); chipStrip.applyTheme(next);
        adapter.setTheme(next); renderChrome();
    }

    @Override public void onLiveSnapshot(LiveStatusModels.LiveSnapshot snap) {
        if (destroyed) return;
        liveSnapshot = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap;
        if (visible && mode != SessionsPageModeBar.Mode.TRASH) renderAll();
    }

    @Override public void onStreamEvent(NativeStreamEvent ev) {
        if (!visible || destroyed || ev == null) return;
        if (ev instanceof NativeStreamEvent.SessionsChanged) {
            if (mode == SessionsPageModeBar.Mode.TRASH) loadTrash(); else loadSessions();
        } else if (ev instanceof NativeStreamEvent.SessionMeta sm) {
            String sid = sm.sessionId();
            if (sid == null || sid.isEmpty()) return;
            boolean[] hit = { false };
            sessions = SessionsPageActions.patchSessionsForMeta(sessions, sm, hit);
            searchHits = SessionsPageActions.patchSearchHitsForMeta(searchHits, sm, hit);
            if (mode != SessionsPageModeBar.Mode.TRASH) { if (hit[0]) renderAll(); else loadSessions(); }
        } else if (ev instanceof NativeStreamEvent.SessionGone sg) {
            if (sg.sessionId() != null && !sg.sessionId().isEmpty()) {
                sessions = SessionsPageActions.removeSessionFromList(sessions, sg.sessionId());
                selectedIds.remove(sg.sessionId());
            }
            if (mode == SessionsPageModeBar.Mode.TRASH) loadTrash(); else loadSessions();
        }
    }

    @Override public void onLanguageChanged() {
        if (!destroyed) { searchBox.setHint(NativeTheme.t("搜索对话内容…")); renderAll(); adapter.refreshLocalizedLabels(); }
    }

    private void syncPadding() {
        if (theme == null) return;
        int h = theme.dp(mode == SessionsPageModeBar.Mode.TRASH ? TrashUiStyle.PAGE_SIDE_DP : 16);
        int pl = h + insetL, pt = theme.dp(SkinPageMetrics.G3_DP) + insetT, pr = h + insetR;
        int pb = theme.dp(SkinPageMetrics.G5_DP) + insetB;
        if (getPaddingLeft() != pl || getPaddingTop() != pt || getPaddingRight() != pr || getPaddingBottom() != 0) setPadding(pl, pt, pr, 0);
        if (recycler.getPaddingBottom() != pb) recycler.setPadding(0, 0, 0, pb);
    }

    private void refreshCurrentView() { if (mode == SessionsPageModeBar.Mode.TRASH) loadTrash(); else { loadSessions(); loadAuxData(); } }

    @Override public void loadSessions() {
        final int seq = ++sessSeq, lim = sessionLimit;
        runIo(() -> {
            DevBridgeClient.SessionsResult r = NativeDrawerClient.fetchSessions(appCtx, lim);
            postUi(() -> {
                if (seq != sessSeq) return;
                if (r.ok() && r.page() != null) {
                    sessions = r.page().sessions(); serverTotal = r.page().total(); sessErr = "";
                    if (visible && mode != SessionsPageModeBar.Mode.TRASH && !searchQuery.trim().isEmpty()) fireSearchNow(searchQuery);
                    else renderAll();
                } else { sessErr = r.error() == null ? UiCopy.unknownError() : r.error(); renderAll(); }
            });
        }, null);
    }

    private void loadAuxData() {
        final int seq = ++auxSeq;
        runIo(() -> {
            NativeDrawerClient.ProjectsResult pr = NativeDrawerClient.fetchProjects(appCtx);
            postUi(() -> {
                if (seq != auxSeq) return;
                if (pr.ok()) {
                    List<SessionsPageLogic.ProjectRef> refs = new ArrayList<>(pr.projects().size());
                    for (NativeDrawerClient.ProjectItem p : pr.projects()) {
                        refs.add(new SessionsPageLogic.ProjectRef(p.id(), p.name(), p.path(), p.color()));
                    }
                    projects = refs;
                }
                if (visible && mode != SessionsPageModeBar.Mode.TRASH) renderAll();
            });
        }, null);
    }

    @Override public void loadTrash() {
        final int seq = ++trashSeq;
        runIo(() -> {
            NativeDrawerClient.TrashResult r = NativeDrawerClient.fetchTrash(appCtx);
            postUi(() -> {
                if (seq != trashSeq) return;
                if (r.ok() && r.page() != null) { trashItems = r.page().items(); keepDays = r.page().keepDays(); trashErr = ""; }
                else trashErr = r.error() == null ? UiCopy.unknownError() : r.error();
                renderAll();
            });
        }, null);
    }

    private void onSearchInput(String raw) {
        searchQuery = raw == null ? "" : raw; searchHits = null; searchErr = ""; searchTotal = 0;
        cancelPendingSearch(); renderAll();
        String q = searchQuery.trim();
        if (visible && mode != SessionsPageModeBar.Mode.TRASH && !q.isEmpty()) {
            pendingSearch = () -> fireSearchNow(q);
            ui.postDelayed(pendingSearch, SEARCH_DEBOUNCE_MS);
        }
    }

    private void fireSearchNow(String raw) {
        cancelPendingSearch();
        String q = raw == null ? "" : raw.trim();
        if (!visible || mode == SessionsPageModeBar.Mode.TRASH || q.isEmpty()) return;
        final int seq = ++searchSeq;
        runIo(() -> {
            NativeDrawerClient.SearchResult r = NativeDrawerClient.searchSessions(appCtx, q);
            postUi(() -> {
                if (seq != searchSeq || !visible || mode == SessionsPageModeBar.Mode.TRASH || !searchQuery.trim().equals(q)) return;
                if (r.ok() && r.page() != null) { searchHits = r.page().results(); searchTotal = r.page().total(); searchErr = ""; }
                else { searchHits = null; searchErr = r.error() == null ? UiCopy.unknownError() : r.error(); }
                renderAll();
            });
        }, null);
    }

    @Override public void renderAll() {
        searchBox.setVisibility(mode == SessionsPageModeBar.Mode.TRASH ? GONE : VISIBLE);
        if (mode == SessionsPageModeBar.Mode.TRASH) {
            visibleIds = Collections.emptyList(); clearableMiscIds = Collections.emptyList(); lastFilters = Collections.emptyList();
            adapter.submitRows(SessionsPageLogic.buildTrashRows(trashItems, trashErr, actions.restoringIds(), TR));
            if (visible && host != null) host.setPageHeader("sessions", UiCopy.navTrash(), NativeTheme.f("{0} 个", trashItems.size()));
            renderChrome(); return;
        }
        String curSid = host != null ? host.currentSessionId() : "";
        SessionsPageLogic.BuildResult res = buildView(curSid);
        activeFilter = res.filters().effectiveFilter();
        visibleIds = res.visibleIds(); clearableMiscIds = res.clearableMiscIds();
        Set<String> pruned = SessionsPageLogic.pruneSelection(selectedIds, visibleIds);
        if (pruned.size() != selectedIds.size()) {
            selectedIds.clear(); selectedIds.addAll(pruned);
            if (mode == SessionsPageModeBar.Mode.SELECT) res = buildView(curSid);
        }
        List<SessionsPageLogic.ChipOption> chips = res.filters().chips();
        List<SessionsChipStrip.FilterSpec> specs = new ArrayList<>(chips.size());
        for (SessionsPageLogic.ChipOption c : chips) {
            specs.add(new SessionsChipStrip.FilterSpec(c.id(), c.literalLabel() ? c.label() : NativeTheme.t(c.label())));
        }
        lastFilters = specs;
        adapter.submitRows(res.rows());
        if (visible && host != null) {
            String base = res.remaining() > 0
                ? NativeTheme.f("最近 {0} 个，共 {1} 个", res.shownTotal(), res.totalCount())
                : NativeTheme.f("{0} 个", res.shownTotal());
            String sub = res.liveCount() > 0 ? (base + " · " + NativeTheme.f("{0} 个在跑", res.liveCount())) : base;
            host.setPageHeader("sessions", UiCopy.navSessions(), sub);
        }
        renderChrome();
    }

    private SessionsPageLogic.BuildResult buildView(String curSid) {
        return SessionsPageLogic.buildSessionView(
            sessions, serverTotal, sessErr, curSid, activeFilter, searchQuery, searchHits, searchTotal, searchErr,
            mode == SessionsPageModeBar.Mode.SELECT, selectedIds, foldMap, liveSnapshot, projects, System.currentTimeMillis(), TR);
    }

    @Override public void renderChrome() {
        syncPadding();
        if (mode == SessionsPageModeBar.Mode.TRASH) {
            chipStrip.setVisibility(GONE);
        } else {
            chipStrip.setVisibility(VISIBLE);
            List<SessionsChipStrip.ActionSpec> acts = Arrays.asList(
                new SessionsChipStrip.ActionSpec("select", mode == SessionsPageModeBar.Mode.SELECT ? NativeTheme.t("取消选择") : NativeTheme.t("选择"),
                    mode == SessionsPageModeBar.Mode.SELECT, this::toggleSelectMode),
                new SessionsChipStrip.ActionSpec("import", NativeTheme.t("导入"), false, actions::startImportZip),
                new SessionsChipStrip.ActionSpec("trash", UiCopy.navTrash(), false, this::toggleTrashMode));
            chipStrip.update(lastFilters, activeFilter, acts);
        }
        boolean allSel = !visibleIds.isEmpty() && selectedIds.containsAll(visibleIds);
        modeBarCtrl.render(theme, mode, exportedResult, !trashItems.isEmpty(), selectedIds.size(), allSel,
            actions.isExporting(), actions.isTrashing(), purgingAll, keepDays);
    }

    private void enterTrashMode() {
        mode = SessionsPageModeBar.Mode.TRASH; selectedIds.clear(); cancelPendingSearch(); sessSeq++; renderAll(); loadTrash();
    }
    private void toggleSelectMode() {
        mode = mode == SessionsPageModeBar.Mode.SELECT ? SessionsPageModeBar.Mode.LIST : SessionsPageModeBar.Mode.SELECT;
        selectedIds.clear(); renderAll();
    }
    private void toggleTrashMode() {
        if (mode == SessionsPageModeBar.Mode.TRASH) { mode = SessionsPageModeBar.Mode.LIST; trashSeq++; renderAll(); loadSessions(); }
        else enterTrashMode();
    }
    private void toggleSelectAll() {
        if (!visibleIds.isEmpty() && selectedIds.containsAll(visibleIds)) selectedIds.clear();
        else { selectedIds.clear(); selectedIds.addAll(visibleIds); }
        renderAll();
    }

    private void confirmPurge(List<String> ids, boolean all, String title, String msg, String btn) {
        final List<String> targets = all ? Collections.emptyList() : new ArrayList<>(ids == null ? Collections.emptyList() : ids);
        if (purgingAll || (!all && (targets.isEmpty() || hasAny(purgingIds, targets)))) return;
        actions.confirm(title, msg, btn, "danger", () -> {
            if (purgingAll || (!all && hasAny(purgingIds, targets))) return;
            Runnable fin = () -> { if (all) purgingAll = false; else purgingIds.removeAll(targets); renderChrome(); };
            if (all) { purgingAll = true; renderChrome(); } else purgingIds.addAll(targets);
            actions.runOp(() -> NativeDrawerClient.purgeTrash(appCtx, targets, all), "/api/trash/purge", "", "删除失败：{0}", this::loadTrash, fin);
        });
    }

    @Override public void onBannerAction(String k) {
        if ("retry-search".equals(k)) fireSearchNow(searchQuery);
        else if ("retry-trash".equals(k)) loadTrash();
        else loadSessions();
    }
    @Override public void onToggleGroup(String k) {
        foldMap.put(k, !SessionsPageLogic.isGroupFolded(foldMap, k));
        UiPrefsStore.putString(appCtx, SessionsPageLogic.FOLD_PREF_KEY, SessionsPageLogic.serializeFoldMap(foldMap));
        renderAll();
    }
    @Override public void onClearMiscClicked() { actions.clearMisc(clearableMiscIds); }
    @Override public void onSessionClicked(SessionsPageLogic.SessionRow row) {
        String id = row.summary().id();
        if (mode == SessionsPageModeBar.Mode.SELECT) { if (!selectedIds.remove(id)) selectedIds.add(id); renderAll(); return; }
        if (host != null) host.openSession(id, row.hitCount() > 0 ? searchQuery.trim() : "");
    }
    @Override public void onMoreClicked(View anchor, SessionSummary s) { actions.openMoreMenu(anchor, s); }
    @Override public void onSizeClicked(SessionSummary s) { actions.openSizeDialog(); }
    @Override public void onRestoreTrash(String id) { actions.restoreTrash(id, purgingAll || purgingIds.contains(id)); }
    @Override public void onPurgeTrash(String id) {
        confirmPurge(Collections.singletonList(id), false, NativeTheme.t("彻底删除"), NativeTheme.t("彻底删除这个会话？不可恢复。"), NativeTheme.t("彻底删除"));
    }
    @Override public void onLoadMoreClicked() { sessionLimit += SessionsPageLogic.PAGE_STEP; loadSessions(); }

    private static boolean hasAny(Set<String> set, List<String> ids) { for (String id : ids) if (set.contains(id)) return true; return false; }
    private void cancelPendingSearch() { searchSeq++; if (pendingSearch != null) { ui.removeCallbacks(pendingSearch); pendingSearch = null; } }
    @Override public void toast(String msg) { if (host != null && msg != null && !msg.isEmpty()) host.toast(msg); }
    @Override public void runIo(Runnable r, Runnable onReject) {
        if (destroyed || io.isShutdown()) { if (onReject != null) onReject.run(); return; }
        try { io.execute(r); }
        catch (RejectedExecutionException ignored) { /* teardown */ if (onReject != null) onReject.run(); }
    }
    @Override public void postUi(Runnable r) { ui.post(() -> { if (!destroyed) r.run(); }); }
}
