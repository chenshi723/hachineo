package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SessionsListShape;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/** 原生中栏「会话管理」整页（普通列表 / 多选 / 导出完成 / 回收站四态、300ms 防抖搜索、折叠持久化与流式导入）。 */
public final class SessionsPageView extends FrameLayout implements CenterPageView, SessionsListAdapter.Listener {
    private enum Mode { LIST, SELECT, EXPORTED, TRASH }
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long SEARCH_DEBOUNCE_MS = 300L;
    private static final SessionsPageLogic.TextProvider TR = new SessionsPageLogic.TextProvider() {
        @Override public String t(String zh) { return NativeTheme.t(zh); }
        @Override public String f(String zh, Object... args) { return NativeTheme.f(zh, args); }
    };

    private final Context appCtx;
    private final CenterPageHost host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> { Thread th = new Thread(r, "hachineo-sessions-page"); th.setDaemon(true); return th; });
    private final LinearLayout column, modeBar;
    private final FormControlsKit.SearchBox searchBox;
    private final SessionsChipStrip chipStrip;
    private final RecyclerView recycler;
    private final SessionsListAdapter adapter;
    private final GradientDrawable modeBarBg = new GradientDrawable();
    private final Set<String> selectedIds = new LinkedHashSet<>(), restoringIds = new HashSet<>(), purgingIds = new HashSet<>();
    private final Map<String, Boolean> foldMap = new LinkedHashMap<>();
    private final TextView[] mb = new TextView[5];
    private NativeTheme theme;
    private Mode mode = Mode.LIST;
    private boolean visible, destroyed, importing, exporting, trashing, purgingAll;
    private int insetL, insetT, insetR, insetB, serverTotal, keepDays = 30, searchTotal, sessSeq, trashSeq, searchSeq, auxSeq, sessionLimit = SessionsPageLogic.DEFAULT_PAGE_LIMIT;
    private String activeFilter = "all", searchQuery = "", sessErr = "", trashErr = "", searchErr = "", modeBarKey = "";
    private List<SessionSummary> sessions = List.of();
    private List<DrawerModels.TrashItem> trashItems = List.of();
    private List<DrawerModels.SearchHit> searchHits;
    private List<SessionsPageLogic.ProjectRef> projects = List.of();
    private Set<String> schedSids = Set.of();
    private List<String> visibleIds = List.of(), clearableMiscIds = List.of();
    private List<SessionsChipStrip.FilterSpec> lastFilters = List.of();
    private LiveStatusModels.LiveSnapshot liveSnapshot = LiveStatusModels.LiveSnapshot.EMPTY;
    private NativeDrawerClient.ExportResult exportedResult;
    private Runnable pendingSearch;
    private PopupWindow activePopup;
    private FormControlsKit.GoldenDialog activeDialog;

    public SessionsPageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext(); this.appCtx = app != null ? app : ctx;
        this.host = host; this.theme = theme != null ? theme : NativeTheme.defaultTheme(ctx);
        column = new LinearLayout(ctx); column.setOrientation(LinearLayout.VERTICAL);
        addView(column, new LayoutParams(MP, MP, Gravity.CENTER_HORIZONTAL));
        int g8 = this.theme.dp(8);
        searchBox = new FormControlsKit.SearchBox(ctx, this.theme, NativeTheme.t("搜索对话内容…"));
        searchBox.setHeightDp(40); searchBox.setOnTextChanged(this::onSearchInput); searchBox.setOnSubmit(this::fireSearchNow);
        column.addView(searchBox, SessionsListAdapter.llp(MP, this.theme.dp(40), 0, 0, 0, this.theme.dp(10)));
        // 筛选（全部/在跑/置顶/项目…）与操作（选择/导入/回收站）同一排、同一种胶囊，靠左并排
        chipStrip = new SessionsChipStrip(ctx, this.theme); chipStrip.setOnFilterSelect(id -> { activeFilter = id; renderAll(); });
        column.addView(chipStrip, SessionsListAdapter.llp(MP, WC, 0, 0, 0, this.theme.dp(4)));
        modeBar = new LinearLayout(ctx); modeBar.setOrientation(LinearLayout.VERTICAL); modeBar.setVisibility(GONE);
        column.addView(modeBar, SessionsListAdapter.llp(MP, WC, 0, 0, 0, g8));
        adapter = new SessionsListAdapter(this.theme, this);
        recycler = new RecyclerView(ctx); recycler.setLayoutManager(new LinearLayoutManager(ctx)); recycler.setAdapter(adapter);
        recycler.setItemAnimator(null); recycler.setOverScrollMode(OVER_SCROLL_NEVER); recycler.setClipToPadding(false);
        column.addView(recycler, new LinearLayout.LayoutParams(MP, 0, 1f));
        applyTheme(this.theme);
    }

    @Override public String pageId() { return "sessions"; }
    @Override public View asView() { return this; }
    @Override public void onLeave() { visible = false; sessSeq++; trashSeq++; auxSeq++; cancelPendingSearch(); dismissOverlays(); }
    @Override public void onResume() { if (visible && !destroyed) refreshCurrentView(); }
    @Override public void setInsets(int l, int t, int r, int b) { insetL = Math.max(0, l); insetT = Math.max(0, t); insetR = Math.max(0, r); insetB = Math.max(0, b); syncPadding(); }
    @Override public void destroy() { destroyed = true; visible = false; sessSeq++; trashSeq++; auxSeq++; cancelPendingSearch(); dismissOverlays(); ui.removeCallbacksAndMessages(null); io.shutdownNow(); }
    @Override protected void onMeasure(int ws, int hs) {
        ViewGroup.LayoutParams lp = column.getLayoutParams();
        if (lp != null && theme != null && MeasureSpec.getMode(ws) != MeasureSpec.UNSPECIFIED) lp.width = Math.min(Math.max(0, MeasureSpec.getSize(ws) - getPaddingLeft() - getPaddingRight()), theme.dp(SkinPageMetrics.PAGE_MAX_W_NARROW_DP));
        super.onMeasure(ws, hs);
    }
    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true; foldMap.clear(); foldMap.putAll(SessionsPageLogic.parseFoldMap(UiPrefsStore.getString(appCtx, SessionsPageLogic.FOLD_PREF_KEY, "{}"), UiPrefsStore.getString(appCtx, SessionsPageLogic.LEGACY_PIN_FOLD_KEY, "")));
        liveSnapshot = host != null && host.latestLiveSnapshot() != null ? host.latestLiveSnapshot() : LiveStatusModels.LiveSnapshot.EMPTY;
        if (sessions.isEmpty() && host != null && host.cachedSessions() != null && !host.cachedSessions().isEmpty()) { sessions = List.copyOf(host.cachedSessions()); serverTotal = Math.max(serverTotal, sessions.size()); }
        if ("trash".equals(sub)) enterTrashMode(); else { if (mode == Mode.TRASH) { mode = Mode.LIST; trashSeq++; } renderAll(); loadSessions(); loadAuxData(); }
    }
    @Override public boolean onBackPressed() {
        if (activePopup != null && activePopup.isShowing()) { dismissPopup(); return true; }
        if (mode == Mode.EXPORTED) { mode = Mode.LIST; exportedResult = null; renderAll(); return true; }
        if (mode == Mode.SELECT) { mode = Mode.LIST; selectedIds.clear(); renderAll(); return true; }
        if (mode == Mode.TRASH) { mode = Mode.LIST; trashSeq++; renderAll(); loadSessions(); return true; }
        if (!searchQuery.isEmpty()) { searchBox.setText(""); return true; }
        return false;
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next; setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark)); syncPadding(); searchBox.applyTheme(next); chipStrip.applyTheme(next);
        adapter.setTheme(next); renderChrome();
    }
    @Override public void onLiveSnapshot(LiveStatusModels.LiveSnapshot snap) { if (!destroyed) { liveSnapshot = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap; if (visible && mode != Mode.TRASH) renderAll(); } }
    @Override public void onStreamEvent(NativeStreamEvent ev) {
        if (!visible || destroyed || ev == null) return;
        if (ev instanceof NativeStreamEvent.SessionsChanged) { if (mode == Mode.TRASH) loadTrash(); else loadSessions(); }
        else if (ev instanceof NativeStreamEvent.SessionMeta sm) applyMetaPatch(sm);
        else if (ev instanceof NativeStreamEvent.SessionGone sg) { removeSessionLocal(sg.sessionId()); if (mode == Mode.TRASH) loadTrash(); else loadSessions(); }
        else if (ev instanceof NativeStreamEvent.SchedSignal) loadAuxData();
    }
    @Override public void onLanguageChanged() { if (!destroyed) { searchBox.setHint(NativeTheme.t("搜索对话内容…")); renderAll(); adapter.refreshLocalizedLabels(); } }
    private void syncPadding() { if (theme != null) { int h = theme.dp(16); setPadding(h + insetL, theme.dp(SkinPageMetrics.G3_DP) + insetT, h + insetR, 0); recycler.setPadding(0, 0, 0, theme.dp(SkinPageMetrics.G5_DP) + insetB); } }
    private void refreshCurrentView() { if (mode == Mode.TRASH) loadTrash(); else { loadSessions(); loadAuxData(); } }

    private void loadSessions() {
        final int seq = ++sessSeq, lim = sessionLimit;
        runIo(() -> { DevBridgeClient.SessionsResult r = NativeDrawerClient.fetchSessions(appCtx, lim); postUi(() -> {
            if (seq != sessSeq) return;
            if (r.ok() && r.page() != null) { sessions = r.page().sessions(); serverTotal = r.page().total(); sessErr = ""; if (visible && mode != Mode.TRASH && !searchQuery.trim().isEmpty()) fireSearchNow(searchQuery); else renderAll(); }
            else { sessErr = r.error() == null ? NativeTheme.t("未知错误") : r.error(); renderAll(); }
        }); }, null);
    }
    private void loadAuxData() {
        final int seq = ++auxSeq;
        runIo(() -> { NativeDrawerClient.SessionsAuxResult aux = NativeDrawerClient.fetchSessionsAux(appCtx); NativeDrawerClient.ProjectsResult pr = aux.projects(); Set<String> sids = aux.schedSids(); postUi(() -> {
            if (seq != auxSeq) return;
            if (pr.ok()) { List<SessionsPageLogic.ProjectRef> refs = new ArrayList<>(pr.projects().size()); for (NativeDrawerClient.ProjectItem p : pr.projects()) refs.add(new SessionsPageLogic.ProjectRef(p.id(), p.name(), p.path(), p.color())); projects = List.copyOf(refs); }
            schedSids = sids; if (visible && mode != Mode.TRASH) renderAll();
        }); }, null);
    }
    private void loadTrash() {
        final int seq = ++trashSeq;
        runIo(() -> { NativeDrawerClient.TrashResult r = NativeDrawerClient.fetchTrash(appCtx); postUi(() -> {
            if (seq != trashSeq) return;
            if (r.ok() && r.page() != null) { trashItems = r.page().items(); keepDays = r.page().keepDays(); trashErr = ""; } else trashErr = r.error() == null ? NativeTheme.t("未知错误") : r.error();
            renderAll();
        }); }, null);
    }
    private void onSearchInput(String raw) {
        searchQuery = raw == null ? "" : raw; searchHits = null; searchErr = ""; searchTotal = 0; cancelPendingSearch(); renderAll();
        String q = searchQuery.trim(); if (visible && mode != Mode.TRASH && !q.isEmpty()) { pendingSearch = () -> fireSearchNow(q); ui.postDelayed(pendingSearch, SEARCH_DEBOUNCE_MS); }
    }
    private void fireSearchNow(String raw) {
        cancelPendingSearch(); String q = raw == null ? "" : raw.trim(); if (!visible || mode == Mode.TRASH || q.isEmpty()) return;
        final int seq = ++searchSeq;
        runIo(() -> { NativeDrawerClient.SearchResult r = NativeDrawerClient.searchSessions(appCtx, q); postUi(() -> {
            if (seq != searchSeq || !visible || mode == Mode.TRASH || !searchQuery.trim().equals(q)) return;
            if (r.ok() && r.page() != null) { searchHits = r.page().results(); searchTotal = r.page().total(); searchErr = ""; } else { searchHits = null; searchErr = r.error() == null ? NativeTheme.t("未知错误") : r.error(); }
            renderAll();
        }); }, null);
    }

    private void renderAll() {
        searchBox.setVisibility(mode == Mode.TRASH ? GONE : VISIBLE);
        if (mode == Mode.TRASH) {
            visibleIds = List.of(); clearableMiscIds = List.of(); lastFilters = List.of();
            adapter.submitRows(SessionsPageLogic.buildTrashRows(trashItems, trashErr, restoringIds, TR));
            if (visible && host != null) host.setPageHeader("sessions", NativeTheme.t("回收站"), NativeTheme.f("{0} 个", trashItems.size()));
            renderChrome(); return;
        }
        String curSid = host != null ? host.currentSessionId() : "";
        SessionsPageLogic.BuildResult res = buildView(curSid);
        activeFilter = res.filters().effectiveFilter(); visibleIds = res.visibleIds(); clearableMiscIds = res.clearableMiscIds();
        Set<String> pruned = SessionsPageLogic.pruneSelection(selectedIds, visibleIds);
        if (pruned.size() != selectedIds.size()) { selectedIds.clear(); selectedIds.addAll(pruned); if (mode == Mode.SELECT) res = buildView(curSid); }
        List<SessionsPageLogic.ChipOption> chips = res.filters().chips();
        List<SessionsChipStrip.FilterSpec> specs = new ArrayList<>(chips.size());
        for (SessionsPageLogic.ChipOption c : chips) specs.add(new SessionsChipStrip.FilterSpec(c.id(), c.literalLabel() ? c.label() : NativeTheme.t(c.label())));
        lastFilters = List.copyOf(specs);
        adapter.submitRows(res.rows());
        if (visible && host != null) {
            String base = res.remaining() > 0 ? NativeTheme.f("最近 {0} 个，共 {1} 个", res.shownTotal(), res.totalCount()) : NativeTheme.f("{0} 个", res.shownTotal());
            host.setPageHeader("sessions", NativeTheme.t("对话"), res.liveCount() > 0 ? (base + " · " + NativeTheme.f("{0} 个在跑", res.liveCount())) : base);
        }
        renderChrome();
    }
    private SessionsPageLogic.BuildResult buildView(String curSid) {
        return SessionsPageLogic.buildSessionView(sessions, serverTotal, sessErr, curSid, activeFilter, searchQuery, searchHits, searchTotal, searchErr, mode == Mode.SELECT, selectedIds, foldMap, liveSnapshot, projects, schedSids, System.currentTimeMillis(), TR);
    }

    private void renderChrome() {
        if (mode == Mode.TRASH) {
            chipStrip.setVisibility(GONE);
        } else {
            chipStrip.setVisibility(VISIBLE);
            List<SessionsChipStrip.ActionSpec> acts = List.of(
                new SessionsChipStrip.ActionSpec("select", mode == Mode.SELECT ? NativeTheme.t("取消选择") : NativeTheme.t("选择"), mode == Mode.SELECT, this::toggleSelectMode),
                new SessionsChipStrip.ActionSpec("import", NativeTheme.t("导入"), false, this::startImportZip),
                new SessionsChipStrip.ActionSpec("trash", NativeTheme.t("回收站"), false, this::toggleTrashMode));
            chipStrip.update(lastFilters, activeFilter, acts);
        }
        if (mode == Mode.LIST || (mode == Mode.EXPORTED && exportedResult == null)) { modeBar.setVisibility(GONE); return; }
        String f = mode == Mode.EXPORTED ? exportedResult.file() : "";
        boolean hasFile = !f.isEmpty(), canOpen = hasFile && exportedResult.shared() && !SessionsPageLogic.parentDirOf(f).isEmpty();
        String key = mode == Mode.SELECT ? "S" : (mode == Mode.EXPORTED ? ("E:" + hasFile + ":" + canOpen) : ("T:" + !trashItems.isEmpty()));
        modeBar.setVisibility(VISIBLE); PageShellKit.applyCardChrome(modeBar, theme, modeBarBg, 12, 10);
        if (!key.equals(modeBarKey)) rebuildModeBar(key, hasFile, canOpen);
        syncModeBar();
    }
    private void rebuildModeBar(String key, boolean hasFile, boolean canOpen) {
        modeBarKey = key; modeBar.removeAllViews(); for (int i = 0; i < mb.length; i++) mb[i] = null;
        if (mode == Mode.EXPORTED || mode == Mode.TRASH) { mb[0] = SessionsListAdapter.tv(getContext(), theme, 13f, false, mode == Mode.TRASH ? theme.tokens.fg3Decor : theme.fg); modeBar.addView(mb[0], SessionsListAdapter.llp(MP, WC, 0, 0, 0, theme.dp(8))); }
        HorizontalScrollView hsv = new HorizontalScrollView(getContext()); hsv.setHorizontalScrollBarEnabled(false); hsv.setOverScrollMode(OVER_SCROLL_NEVER);
        LinearLayout row = SessionsListAdapter.hBox(getContext()); hsv.addView(row, new FrameLayout.LayoutParams(WC, WC));
        if (mode == Mode.SELECT) {
            mb[0] = addModeBtn(row, "ghost", this::toggleSelectAll);
            mb[1] = SessionsListAdapter.tv(getContext(), theme, 13f, false, theme.fgSub); row.addView(mb[1], SessionsListAdapter.llp(WC, WC, theme.dp(8), 0, theme.dp(8), 0));
            mb[2] = addModeBtn(row, "primary", () -> confirmExport(new ArrayList<>(selectedIds)));
            mb[3] = addModeBtn(row, "danger", () -> confirmBatchTrash(new ArrayList<>(selectedIds)));
            mb[4] = addModeBtn(row, "ghost", this::toggleSelectMode);
        } else if (mode == Mode.EXPORTED) {
            if (hasFile) {
                mb[1] = addModeBtn(row, "primary", () -> { if (host != null && exportedResult != null) host.saveAsFromGateway(exportedResult.file(), SessionsPageLogic.baseNameOf(exportedResult.file()), "application/zip"); });
                mb[2] = addModeBtn(row, "ghost", () -> { if (host != null && exportedResult != null) host.shareGatewayFile(exportedResult.file(), "application/zip"); });
                if (canOpen) mb[3] = addModeBtn(row, "ghost", () -> { String d = exportedResult == null ? "" : SessionsPageLogic.parentDirOf(exportedResult.file()); if (host != null && !d.isEmpty()) host.openFiles(d); });
            }
            mb[4] = addModeBtn(row, "subtle", () -> { mode = Mode.LIST; exportedResult = null; renderAll(); });
        } else if (mode == Mode.TRASH) {
            if (!trashItems.isEmpty()) mb[1] = addModeBtn(row, "danger", () -> confirmPurge(List.of(), true, NativeTheme.t("清空回收站"), NativeTheme.f("彻底删除回收站里全部 {0} 个会话？不可恢复。", trashItems.size()), NativeTheme.t("全部删除")));
            mb[2] = addModeBtn(row, "ghost", this::toggleTrashMode);
        }
        modeBar.addView(hsv, new LinearLayout.LayoutParams(MP, WC));
    }
    private void syncModeBar() {
        if (mode == Mode.SELECT && mb[0] != null) {
            int n = selectedIds.size();
            styleModeBtn(mb[0], (!visibleIds.isEmpty() && selectedIds.containsAll(visibleIds)) ? NativeTheme.t("全不选") : NativeTheme.t("全选"), "ghost", true);
            SessionsListAdapter.styleTv(mb[1], theme, 13f, false, theme.fgSub); mb[1].setText(NativeTheme.f("已选 {0} 个", n));
            styleModeBtn(mb[2], NativeTheme.t("导出所选"), "primary", n > 0 && !exporting); styleModeBtn(mb[3], NativeTheme.t("删除所选"), "danger", n > 0 && !trashing); styleModeBtn(mb[4], NativeTheme.t("取消选择"), "ghost", true);
        } else if (mode == Mode.EXPORTED && exportedResult != null && mb[0] != null) {
            SessionsListAdapter.styleTv(mb[0], theme, 13f, false, theme.fg); mb[0].setText(NativeTheme.f("已导出 {0} 个会话", exportedResult.count()) + " · " + SessionsPageLogic.baseNameOf(exportedResult.file()));
            styleModeBtn(mb[1], NativeTheme.t("保存到…"), "primary", true); styleModeBtn(mb[2], NativeTheme.t("分享…"), "ghost", true); styleModeBtn(mb[3], NativeTheme.t("在文件浏览器打开"), "ghost", true); styleModeBtn(mb[4], NativeTheme.t("完成"), "subtle", true);
        } else if (mode == Mode.TRASH && mb[0] != null) {
            SessionsListAdapter.styleTv(mb[0], theme, 13f, false, theme.tokens.fg3Decor); mb[0].setText(NativeTheme.f("删除的会话在这里保留 {0} 天，之后自动清除。", keepDays));
            styleModeBtn(mb[1], NativeTheme.t("清空回收站"), "danger", !purgingAll); styleModeBtn(mb[2], NativeTheme.t("返回会话"), "ghost", true);
        }
    }

    private void enterTrashMode() { mode = Mode.TRASH; selectedIds.clear(); cancelPendingSearch(); sessSeq++; renderAll(); loadTrash(); }
    private void toggleSelectMode() { mode = mode == Mode.SELECT ? Mode.LIST : Mode.SELECT; selectedIds.clear(); renderAll(); }
    private void toggleTrashMode() { if (mode == Mode.TRASH) { mode = Mode.LIST; trashSeq++; renderAll(); loadSessions(); } else enterTrashMode(); }
    private void toggleSelectAll() { if (!visibleIds.isEmpty() && selectedIds.containsAll(visibleIds)) selectedIds.clear(); else { selectedIds.clear(); selectedIds.addAll(visibleIds); } renderAll(); }

    private void startImportZip() {
        if (host == null) return;
        if (importing) { toast(NativeTheme.t("上一个导入还没完，等它结束再导")); return; }
        host.pickFiles("application/zip", false, uris -> {
            if (destroyed || importing || uris == null || uris.length == 0 || uris[0] == null) return;
            importing = true; toast(NativeTheme.t("正在导入…"));
            runIo(() -> { SessionsPageLogic.ImportResult r = NativeDrawerClient.importSessionsZip(appCtx, uris[0]); postUi(() -> {
                importing = false; int n = r.imported().size(), skip = r.skipped().size();
                if (r.ok()) {
                    toast(skip > 0 ? NativeTheme.f("已导入 {0} 个会话，跳过 {1} 个已存在的", n, skip) : NativeTheme.f("已导入 {0} 个会话", n));
                    if (r.titleWarning()) toast(NativeTheme.t("会话已导入，但自定义标题没保存上（存储满了或没有权限），重启后会显示原来的标题"));
                } else toast(n > 0 ? NativeTheme.f("已导入 {0} 个，后面的失败：{1}", n, r.error()) : NativeTheme.f("导入失败：{0}", r.error()));
                if (host != null && (r.ok() || n > 0)) host.onDataMutated("/api/sessions/import");
                if (mode == Mode.TRASH) { mode = Mode.LIST; trashSeq++; } loadSessions();
            }); }, () -> importing = false);
        });
    }
    private void confirmExport(List<String> ids) {
        final List<String> targets = ids == null ? List.of() : List.copyOf(ids);
        if (targets.isEmpty() || exporting) return;
        confirm(NativeTheme.t("导出"), NativeTheme.t("会话记录可能含有你贴过的密钥、令牌或文件内容。导出的压缩包请只发给你信任的地方。继续？"), NativeTheme.t("继续"), "primary", () -> {
            if (exporting) return;
            exporting = true; renderChrome(); toast(NativeTheme.t("正在导出…"));
            runIo(() -> { NativeDrawerClient.ExportResult r = NativeDrawerClient.exportSessions(appCtx, targets); postUi(() -> {
                exporting = false;
                if (!r.ok()) { toast(NativeTheme.f("导出失败：{0}", r.error())); renderChrome(); } else { exportedResult = r; mode = Mode.EXPORTED; selectedIds.clear(); renderAll(); }
            }); }, () -> { exporting = false; renderChrome(); });
        });
    }
    private void confirmBatchTrash(List<String> ids) {
        final List<String> targets = ids == null ? List.of() : List.copyOf(ids);
        if (!trashing && !targets.isEmpty()) confirm(NativeTheme.t("删除所选"), NativeTheme.f("把选中的 {0} 个会话移进回收站？{1} 天内可以恢复。", targets.size(), keepDays), NativeTheme.t("移入回收站"), "danger", () -> execBatchTrash(targets, true));
    }
    private void execBatchTrash(List<String> ids, boolean exitSelect) {
        final List<String> targets = ids == null ? List.of() : List.copyOf(ids);
        if (trashing || targets.isEmpty()) return;
        trashing = true; renderChrome();
        runIo(() -> { NativeDrawerClient.BatchTrashResult r = NativeDrawerClient.trashSessionsBatchDetailed(appCtx, targets); postUi(() -> {
            trashing = false;
            if (!r.ok()) { toast(NativeTheme.f("删除失败：{0}", r.error())); renderChrome(); return; }
            if (host != null && !host.currentSessionId().isEmpty() && r.done().contains(host.currentSessionId())) host.newChat("", "", "");
            if (r.failedCount() == 0) toast(NativeTheme.t("已移进回收站"));
            else if (r.goneCount() == 0) toast(NativeTheme.f("{0} 个已删除，{1} 个正在生成没删", r.doneCount(), r.busyCount()));
            else if (r.busyCount() == 0) toast(NativeTheme.f("{0} 个已删除，{1} 个已经不在了（别处删了或已在回收站）", r.doneCount(), r.goneCount()));
            else toast(NativeTheme.f("{0} 个已删除，{1} 个正在生成没删，{2} 个已经不在了", r.doneCount(), r.busyCount(), r.goneCount()));
            if (exitSelect) { mode = Mode.LIST; selectedIds.clear(); }
            if (host != null) host.onDataMutated("/api/sessions/trash"); loadSessions();
        }); }, () -> { trashing = false; renderChrome(); });
    }
    private void confirmPurge(List<String> ids, boolean all, String title, String msg, String btn) {
        final List<String> targets = all ? List.of() : List.copyOf(ids == null ? List.of() : ids);
        if (purgingAll || (!all && (targets.isEmpty() || hasAny(purgingIds, targets)))) return;
        confirm(title, msg, btn, "danger", () -> {
            if (purgingAll || (!all && hasAny(purgingIds, targets))) return;
            Runnable fin = () -> { if (all) purgingAll = false; else purgingIds.removeAll(targets); renderChrome(); };
            if (all) { purgingAll = true; renderChrome(); } else purgingIds.addAll(targets);
            runOp(() -> NativeDrawerClient.purgeTrash(appCtx, targets, all), "/api/trash/purge", NativeTheme.t("已删除"), "删除失败：{0}", this::loadTrash, fin);
        });
    }

    @Override public void onBannerAction(String k) { if ("retry-search".equals(k)) fireSearchNow(searchQuery); else if ("retry-trash".equals(k)) loadTrash(); else loadSessions(); }
    @Override public void onToggleGroup(String k) { foldMap.put(k, !SessionsPageLogic.isGroupFolded(foldMap, k)); UiPrefsStore.putString(appCtx, SessionsPageLogic.FOLD_PREF_KEY, SessionsPageLogic.serializeFoldMap(foldMap)); renderAll(); }
    @Override public void onClearMiscClicked() {
        if (trashing || clearableMiscIds.isEmpty()) return;
        final List<String> targets = List.copyOf(clearableMiscIds);
        confirm(NativeTheme.t("清空杂项"), NativeTheme.f("把杂项里的 {0} 个会话移进回收站？", targets.size()), NativeTheme.t("移入回收站"), "danger", () -> execBatchTrash(targets, false));
    }
    @Override public void onSessionClicked(SessionsPageLogic.SessionRow row) {
        String id = row.summary().id();
        if (mode == Mode.SELECT) { if (!selectedIds.remove(id)) selectedIds.add(id); renderAll(); return; }
        if (host != null) host.openSession(id, row.hitCount() > 0 ? searchQuery.trim() : "");
    }
    @Override public void onMoreClicked(View anchor, SessionSummary s) {
        List<SessionsListAdapter.MenuSpec> specs = new ArrayList<>(DrawerLogic.SESSION_MENU_ORDER.size());
        for (DrawerLogic.SessionMenuAction act : DrawerLogic.SESSION_MENU_ORDER) specs.add(switch (act) {
            case PIN -> new SessionsListAdapter.MenuSpec("ic_pin", s.pinned() > 0L ? NativeTheme.t("取消置顶") : NativeTheme.t("置顶"), false, () -> runOp(() -> NativeDrawerClient.pinSession(appCtx, s.id(), s.pinned() == 0L), "/api/session/" + s.id() + "/pin", "", "操作失败：{0}", this::loadSessions, null));
            case MOVE_PROJECT -> new SessionsListAdapter.MenuSpec("ic_folder", NativeTheme.t("移到项目…"), false, () -> openMoveProject(s));
            case RENAME -> new SessionsListAdapter.MenuSpec("ic_tool_edit", NativeTheme.t("重命名"), false, () -> showTrackedDialog(SessionsPageDialogs.buildRenameDialog(getContext(), theme, s, next -> runOp(() -> NativeDrawerClient.renameSession(appCtx, s.id(), next), "/api/session/" + s.id() + "/rename", NativeTheme.t("已重命名"), "操作失败：{0}", this::loadSessions, null))));
            case MISC -> new SessionsListAdapter.MenuSpec("ic_tool_list", s.misc() ? NativeTheme.t("移出杂项") : NativeTheme.t("归入杂项"), false, () -> runOp(() -> NativeDrawerClient.setMiscSession(appCtx, s.id(), !s.misc()), "/api/session/" + s.id() + "/misc", "", "操作失败：{0}", this::loadSessions, null));
            case EXPORT -> new SessionsListAdapter.MenuSpec("ic_share", NativeTheme.t("导出"), false, () -> confirmExport(List.of(s.id())));
            case TRASH -> new SessionsListAdapter.MenuSpec("ic_trash", NativeTheme.t("删除（进回收站）"), true, () -> trashSingleSession(s));
        });
        openPopup(anchor, s, specs);
    }
    private void trashSingleSession(SessionSummary s) {
        if (trashing) return; trashing = true; renderChrome();
        runOp(() -> NativeDrawerClient.trashSession(appCtx, s.id()), "/api/session/" + s.id(), NativeTheme.f("已移进回收站（{0} 天内可恢复）", keepDays), "删除失败：{0}",
            () -> { if (host != null && s.id().equals(host.currentSessionId())) host.newChat("", "", ""); loadSessions(); }, () -> { trashing = false; renderChrome(); });
    }
    @Override public void onSizeClicked(SessionSummary s) { showTrackedDialog(SessionsPageDialogs.buildSizeDialog(getContext(), theme)); }
    @Override public void onRestoreTrash(String id) {
        if (purgingAll || purgingIds.contains(id) || !restoringIds.add(id)) return;
        renderAll();
        runOp(() -> NativeDrawerClient.restoreTrash(appCtx, List.of(id)), "/api/trash/restore", NativeTheme.t("已恢复"), "恢复失败：{0}", () -> { loadTrash(); loadSessions(); }, () -> { restoringIds.remove(id); renderAll(); });
    }
    @Override public void onPurgeTrash(String id) { confirmPurge(List.of(id), false, NativeTheme.t("彻底删除"), NativeTheme.t("彻底删除这个会话？不可恢复。"), NativeTheme.t("彻底删除")); }
    @Override public void onLoadMoreClicked() { sessionLimit += SessionsPageLogic.PAGE_STEP; loadSessions(); }
    private void openMoveProject(SessionSummary s) {
        if (SessionsPageLogic.LiveSets.fromSnapshot(liveSnapshot).isBusy(s.id())) { toast(NativeTheme.t("这个会话还在跑，等它停下再挪")); return; }
        showTrackedDialog(SessionsPageDialogs.buildMoveProjectDialog(getContext(), theme, s, projects, (pid, pName) ->
            runIo(() -> { NativeDrawerClient.MoveResult r = NativeDrawerClient.moveSessionWithCwd(appCtx, s.id(), pid); postUi(() -> {
                if (r.ok()) { toast(pName == null ? NativeTheme.t("已移出项目") : NativeTheme.f("已移到「{0}」", pName)); if (host != null) host.onDataMutated("/api/sessions/" + s.id() + "/move"); loadSessions(); }
                else toast(NativeTheme.f("操作失败：{0}", r.error()));
            }); }, null)));
    }
    private void runOp(Supplier<NativeDrawerClient.OpResult> call, String mutatePath, String okToast, String errFmt, Runnable onOk, Runnable onFin) {
        runIo(() -> { NativeDrawerClient.OpResult r = call.get(); postUi(() -> {
            if (onFin != null) onFin.run();
            if (!r.ok()) { toast(NativeTheme.f(errFmt, r.error())); return; }
            if (!okToast.isEmpty()) toast(okToast); if (host != null) host.onDataMutated(mutatePath); if (onOk != null) onOk.run();
        }); }, onFin);
    }
    private void applyMetaPatch(NativeStreamEvent.SessionMeta sm) {
        String sid = sm.sessionId(); if (sid == null || sid.isEmpty()) return;
        boolean ren = "rename".equals(sm.op()) && sm.title() != null && !sm.title().isEmpty(), pin = "pin".equals(sm.op()), misc = "misc".equals(sm.op()), hit = false;
        List<SessionSummary> next = new ArrayList<>(sessions.size());
        for (SessionSummary s : sessions) if (sid.equals(s.id())) { next.add(new SessionSummary(s.id(), ren ? sm.title() : s.title(), s.mtime(), pin ? sm.pinned() : s.pinned(), misc ? sm.misc() : s.misc(), s.sizeKb(), s.cwd())); hit = true; } else next.add(s);
        if (hit) sessions = List.copyOf(next);
        if (searchHits != null && !searchHits.isEmpty()) {
            List<DrawerModels.SearchHit> nh = new ArrayList<>(searchHits.size()); boolean hs = false;
            for (DrawerModels.SearchHit h : searchHits) if (sid.equals(h.id())) { nh.add(new DrawerModels.SearchHit(h.id(), ren ? sm.title() : h.title(), h.snippet(), h.count(), h.inTitle(), h.mtime(), pin ? sm.pinned() : h.pinned(), h.sizeKb(), h.cwd())); hs = true; } else nh.add(h);
            if (hs) { searchHits = List.copyOf(nh); hit = true; }
        }
        if (mode != Mode.TRASH) { if (hit) renderAll(); else loadSessions(); }
    }
    private void removeSessionLocal(String sid) {
        if (sid == null || sid.isEmpty()) return;
        List<SessionSummary> next = new ArrayList<>(sessions.size()); for (SessionSummary s : sessions) if (!sid.equals(s.id())) next.add(s);
        if (next.size() != sessions.size()) { sessions = List.copyOf(next); selectedIds.remove(sid); }
    }
    private TextView addModeBtn(LinearLayout row, String var, Runnable fn) { TextView b = PageShellKit.StyledButton.makeButton(getContext(), theme, "", var, true, fn); row.addView(b, SessionsListAdapter.llp(WC, WC, row.getChildCount() > 0 ? theme.dp(6) : 0, 0, 0, 0)); return b; }
    private void styleModeBtn(TextView b, String lbl, String var, boolean en) { if (b == null) return; b.setText(lbl); PageShellKit.StyledButton.styleButton(b, theme, var, true); b.setEnabled(en); b.setAlpha(en ? 1f : 0.45f); }
    private void confirm(String t, String m, String ok, String v, Runnable fn) { showTrackedDialog(SessionsPageDialogs.buildConfirmDialog(getContext(), theme, t, m, ok, v, fn)); }
    private static boolean hasAny(Set<String> set, List<String> ids) { for (String id : ids) if (set.contains(id)) return true; return false; }
    private void openPopup(View anchor, SessionSummary s, List<SessionsListAdapter.MenuSpec> items) {
        dismissPopup();
        String size = SessionsPageLogic.formatSize(s.sizeKb() * 1024L);
        SessionsPageLogic.ProjectRef p = SessionsPageLogic.findProjectForCwd(projects, s.cwd());
        StringBuilder meta = new StringBuilder(size);
        for (String part : new String[] { SessionsListShape.formatStamp(s.mtime(), System.currentTimeMillis()), p == null ? "" : p.name() }) {
            if (!part.isEmpty()) meta.append(meta.length() > 0 ? " · " : "").append(part);
        }
        Runnable sizeInfo = size.isEmpty() ? null : () -> onSizeClicked(s);
        PopupWindow pop = SessionsListAdapter.showPopupMenu(anchor, theme, s.title(), meta.toString(), sizeInfo, items);
        if (pop != null) { activePopup = pop; pop.setOnDismissListener(() -> { if (activePopup == pop) activePopup = null; }); }
    }
    private void showTrackedDialog(FormControlsKit.GoldenDialog d) { dismissDialog(); activeDialog = d; d.setOnDismiss(() -> { if (activeDialog == d) activeDialog = null; }); d.show(); }
    private void cancelPendingSearch() { searchSeq++; if (pendingSearch != null) { ui.removeCallbacks(pendingSearch); pendingSearch = null; } }
    private void dismissPopup() { PopupWindow p = activePopup; activePopup = null; if (p != null) try { if (p.isShowing()) p.dismiss(); } catch (IllegalArgumentException ignored) { /* teardown */ } }
    private void dismissDialog() { FormControlsKit.GoldenDialog d = activeDialog; activeDialog = null; if (d != null) try { if (d.isShowing()) d.dismiss(); } catch (IllegalArgumentException ignored) { /* teardown */ } }
    private void dismissOverlays() { dismissPopup(); dismissDialog(); }
    private void toast(String msg) { if (host != null && msg != null && !msg.isEmpty()) host.toast(msg); }
    private void runIo(Runnable r, Runnable onReject) { if (destroyed || io.isShutdown()) { if (onReject != null) onReject.run(); return; } try { io.execute(r); } catch (RejectedExecutionException ignored) { /* teardown */ if (onReject != null) onReject.run(); } }
    private void postUi(Runnable r) { ui.post(() -> { if (!destroyed) r.run(); }); }
}
