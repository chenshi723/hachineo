package ha.chi.neo.ui.shell;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.net.NativeChatClient;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 原生聊天会话数据、LRU 首屏秒开缓存、SSE 增量流帧合批、子代理联络簿懒拉取、书签与搜索精准跳转控制器。
 */
final class NativeChatController {
    private static final int PAGE_BLOCK_BUDGET = 120;
    private static final int MAX_JUMP_PAGES = 30;

    interface GlobalListener extends ChatGlobalListener {}

    private final Context appCtx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-chat-io"); t.setDaemon(true); return t;
    });
    private final Store<ChatState> store;
    private final SessionAuxCache aux = new SessionAuxCache();
    private final SessionPageCache pageCache = new SessionPageCache();
    private final ChatLivenessTracker liveness = new ChatLivenessTracker();
    private ChatFrameBatcher batcher;
    private NativeChatStreamHelper streamHelper;

    private GlobalListener globalListener;
    private Runnable onLivenessChanged;
    private volatile long viewGenCounter;
    private volatile long switchedMixedViewGen = -1L;
    private volatile NativeTheme theme;
    private volatile boolean destroyed;

    NativeChatController(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.store = new Store<>(ChatState.initial(0L, "", "新对话"), ui::post);
        this.batcher = new ChatFrameBatcher(this.store, this.ui, this::onBatchApplied);
        this.streamHelper = new NativeChatStreamHelper(
            this.appCtx, this.ui, this.io, this.store, this.aux, this.pageCache, this.liveness, this.batcher,
            createStreamHost(), PAGE_BLOCK_BUDGET, MAX_JUMP_PAGES);
    }

    record BatchPostActions(boolean existingSwitch, boolean blankAdopt, boolean refreshInitialPage, boolean fetchAgents) {
        static final BatchPostActions NONE = new BatchPostActions(false, false, false, false);
    }

    static BatchPostActions planBatchPostActions(
        boolean destroyed, long gen, long currentViewGen, ChatState next,
        String switchedFromSid, String adoptedSid, boolean needsRefresh, boolean needsAgents
    ) {
        if (destroyed || gen != currentViewGen || next == null) return BatchPostActions.NONE;
        String from = switchedFromSid == null ? "" : switchedFromSid;
        String to = adoptedSid == null ? "" : adoptedSid;
        boolean existingSwitch = !from.isEmpty() && !to.isEmpty() && !from.equals(to);
        boolean blankAdopt = !existingSwitch && from.isEmpty() && !to.isEmpty();
        boolean hasSid = !next.sessionId().isEmpty();
        return new BatchPostActions(existingSwitch, blankAdopt, needsRefresh && hasSid, needsAgents && !existingSwitch && hasSid);
    }

    void onBatchApplied(
        long gen, ChatState next, String switchedFromSid, String adoptedSid, boolean needsRefresh, boolean needsAgents
    ) {
        BatchPostActions plan = planBatchPostActions(
            destroyed, gen, viewGenCounter, next, switchedFromSid, adoptedSid, needsRefresh, needsAgents);
        if (plan.existingSwitch()) onExistingSessionSwitched(gen, switchedFromSid, adoptedSid);
        else if (plan.blankAdopt() && globalListener != null) globalListener.onSessionAdopted(adoptedSid);
        if (plan.refreshInitialPage()) fetchInitialPage(gen, next.sessionId(), null, null, true);
        if (plan.fetchAgents()) streamHelper.fetchSessionAgentsAsync(gen, next.sessionId());
    }

    public void setTheme(NativeTheme theme) { this.theme = theme; }

    void setGlobalListener(GlobalListener listener) { this.globalListener = listener; }
    void setOnLivenessChanged(Runnable listener) { this.onLivenessChanged = listener; }
    Store<ChatState> store() { return store; }
    String trackedRunId() { return liveness.trackedRunId(); }
    String followRunId() { return liveness.followRunId(); }
    ChatLivenessTracker liveness() { return liveness; }

    void beginPendingNewSend() { liveness.beginPendingNewSend(); notifyLivenessChanged(); }
    void cancelPendingNewSend() { liveness.cancelPendingNewSend(); notifyLivenessChanged(); }
    void clearAwaitingNewRunId() { liveness.clearAwaitingNewRunId(); notifyLivenessChanged(); }
    void setQueuedBlankRunId(String runId) { liveness.setQueuedBlankRunId(runId); notifyLivenessChanged(); }
    void reconcileLiveness(LiveStatusModels.LiveSnapshot snap, String curSid) { liveness.reconcileWithSnapshot(snap, curSid); notifyLivenessChanged(); }
    void updateLiveRunBg(LiveStatusModels.ActiveRunInfo run, List<LiveStatusModels.BgTaskInfo> bgTasks) {
        if (liveness.updateBgTasks(run, bgTasks)) notifyLivenessChanged();
    }

    void setTrackedRunId(String runId) { setTrackedRunId(runId, true); }
    void setTrackedRunId(String runId, boolean started) {
        List<NativeStreamEvent> replay = liveness.setTrackedRunId(runId, started);
        if (!replay.isEmpty()) {
            final long gen = viewGenCounter;
            for (NativeStreamEvent ev : replay) streamHelper.handleStreamEvent(gen, ev);
        }
        notifyLivenessChanged();
    }

    private void notifyLivenessChanged() { Runnable cb = onLivenessChanged; if (cb != null && !destroyed) ui.post(cb); }

    void updateSessionCwd(String sid, String nextCwd) {
        if (sid == null || sid.isEmpty()) return;
        pageCache.invalidate(sid);
        store.dispatch(s -> sid.equals(s.sessionId()) ? s.withCwd(nextCwd) : s);
    }

    void invalidateCachedSession(String sid) { if (sid != null && !sid.isEmpty()) pageCache.invalidate(sid); }

    enum MoveRefreshMode { IGNORE, SILENT_FULL_PAGE, CWD_ONLY_KEEP_ANCHOR }

    static MoveRefreshMode chooseMoveRefreshMode(ChatState cur, String sid) {
        if (cur == null || sid == null || sid.isEmpty() || !sid.equals(cur.sessionId())) return MoveRefreshMode.IGNORE;
        return (!cur.hasMoreNewer() && !cur.loadingInitial())
            ? MoveRefreshMode.SILENT_FULL_PAGE
            : MoveRefreshMode.CWD_ONLY_KEEP_ANCHOR;
    }

    void refreshMovedSession(String sid, Consumer<String> onCwdOnUi) {
        if (destroyed || sid == null || sid.isEmpty()) return;
        pageCache.invalidate(sid);
        ChatState cur = store.getState();
        MoveRefreshMode mode = chooseMoveRefreshMode(cur, sid);
        if (mode == MoveRefreshMode.IGNORE) return;
        if (mode == MoveRefreshMode.SILENT_FULL_PAGE) {
            fetchInitialPage(cur.viewGen(), sid, null, null, true, onCwdOnUi);
            return;
        }
        final long gen = cur.viewGen();
        submitIo(() -> {
            NativeChatClient.PageResult res = NativeChatClient.fetchSessionPage(appCtx, sid, null, 20);
            if (destroyed || gen != viewGenCounter || !res.ok() || res.page() == null || res.page().cwd().isEmpty()) return;
            final String nextCwd = res.page().cwd();
            ui.post(() -> { if (!destroyed && gen == viewGenCounter) { updateSessionCwd(sid, nextCwd); if (onCwdOnUi != null) onCwdOnUi.accept(nextCwd); } });
        });
    }

    void adoptSessionFromSnapshot(String sid) { if (sid != null && !sid.isEmpty()) streamHelper.adoptSessionIfBlank(viewGenCounter, sid); }

    void adoptSwitchedSessionFromSnapshot(String fromSid, String toSid) {
        if (toSid == null || toSid.isEmpty() || toSid.equals(fromSid)) return;
        final long gen = viewGenCounter;
        ChatState next = store.dispatch(s -> s.viewGen() == gen && s.sessionId().equals(fromSid) ? ChatFrameBatcher.adoptSwitchedSession(s, toSid) : s);
        if (next.viewGen() == gen && toSid.equals(next.sessionId())) {
            streamHelper.updateSseFocus(toSid);
            boolean realSwitch = fromSid != null && !fromSid.isEmpty();
            if (realSwitch) resetCachesOnSwitch(gen, fromSid, toSid);
            ui.post(() -> {
                if (!destroyed && gen == viewGenCounter && globalListener != null) {
                    if (realSwitch) globalListener.onSessionSwitched(fromSid, toSid);
                    else globalListener.onSessionAdopted(toSid);
                }
            });
        }
    }

    private void onExistingSessionSwitched(long gen, String fromSid, String toSid) {
        resetCachesOnSwitch(gen, fromSid, toSid);
        if (globalListener != null) globalListener.onSessionSwitched(fromSid, toSid);
    }

    private void resetCachesOnSwitch(long gen, String fromSid, String toSid) {
        switchedMixedViewGen = gen; pageCache.invalidate(fromSid); pageCache.invalidate(toSid); aux.clear(); fetchSessionAuxAsync(gen, toSid);
    }

    void onHostResume() {
        if (destroyed) return;
        ChatState cur = store.getState();
        if (!cur.sessionId().isEmpty() && !cur.loadingInitial() && !cur.hasMoreNewer()) {
            fetchInitialPage(cur.viewGen(), cur.sessionId(), null, null, true);
        }
    }

    private long resetStreamAndGeneration() {
        streamHelper.closeSseOnly(); liveness.reset(); aux.clear();
        long gen = ++viewGenCounter; batcher.reset(gen);
        return gen;
    }

    private void resetToBlankConversation() {
        long gen = resetStreamAndGeneration();
        store.setState(ChatState.initial(gen, "", "新对话").withInitialPage(
            new NativeSessionPage("", "新对话", "", 1, List.of(), "0:0", false, 0L, "", Map.of())));
        streamHelper.startSse(gen, "", "", "");
    }

    void openNewConversation() { saveCurrentToCache(); resetToBlankConversation(); }
    void clearAndOpenNewConversation(String evictSid) {
        pageCache.invalidate(evictSid); pageCache.invalidate(store.getState().sessionId());
        resetToBlankConversation();
    }
    void openSession(SessionSummary summary) { openSessionInternal(summary, null, null); }
    void openSessionWithSearch(SessionSummary summary, String query) { openSessionInternal(summary, query, null); }
    void openSessionAtBookmark(SessionSummary summary, DrawerModels.BookmarkItem bm) { openSessionInternal(summary, null, bm); }

    private void openSessionInternal(SessionSummary summary, String searchQuery, DrawerModels.BookmarkItem bm) {
        if (summary == null) return;
        saveCurrentToCache();
        long gen = resetStreamAndGeneration();
        boolean exactJump = bm != null || (searchQuery != null && !searchQuery.trim().isEmpty());
        NativeSessionPage cached = exactJump ? null : pageCache.get(summary.id());
        if (cached != null && !cached.anchored() && !cached.hasMoreNewer()) {
            ChatState next = ChatState.initial(gen, summary.id(), summary.title()).withInitialPage(cached);
            liveness.syncFromState(next);
            store.setState(next);
            fetchInitialPage(gen, summary.id(), null, null, true);
        } else {
            store.setState(ChatState.initial(gen, summary.id(), summary.title()));
            fetchInitialPage(gen, summary.id(), searchQuery, bm, false);
        }
        fetchSessionAuxAsync(gen, summary.id());
    }

    void reloadCurrent() {
        ChatState cur = store.getState();
        if (cur.sessionId().isEmpty()) { openNewConversation(); return; }
        resetAndReloadSession(cur, null, true);
    }
    void reloadLatestKeepingView(Runnable onBeforeResetUi) {
        ChatState cur = store.getState();
        if (!cur.sessionId().isEmpty()) resetAndReloadSession(cur, onBeforeResetUi, false);
    }

    private void resetAndReloadSession(ChatState cur, Runnable onBeforeResetUi, boolean fetchAux) {
        pageCache.invalidate(cur.sessionId());
        streamHelper.closeSseOnly();
        long gen = ++viewGenCounter;
        batcher.reset(gen);
        if (onBeforeResetUi != null) onBeforeResetUi.run();
        store.setState(ChatState.initial(gen, cur.sessionId(), cur.title())
            .withContextUsage(cur.contextUsage().withCompacting(false))
            .withTurnStats(cur.lastRunDurationMs(), cur.lastRunOutputTokens()));
        fetchInitialPage(gen, cur.sessionId(), null, null, false);
        if (fetchAux) fetchSessionAuxAsync(gen, cur.sessionId());
    }

    private boolean submitIo(Runnable task) {
        if (destroyed || io.isShutdown()) return false;
        try { io.execute(task); return true; } catch (java.util.concurrent.RejectedExecutionException ignored) { /* 销毁阶段忽略 */ return false; }
    }

    void loadOlderPage(Runnable onDoneUi, Runnable onFailUi) {
        ChatState cur = store.getState();
        if (cur.loadingInitial() || cur.loadingOlder()) { if (onFailUi != null) onFailUi.run(); return; }
        if (!cur.hasMoreOlder() || cur.sessionId().isEmpty()) { if (onDoneUi != null) onDoneUi.run(); return; }
        final long gen = cur.viewGen();
        final String sid = cur.sessionId(), cursor = cur.oldestCursor();
        store.dispatch(s -> s.viewGen() == gen ? s.withLoadingOlder(true) : s);
        if (!submitIo(() -> {
            NativeChatClient.PageResult res = NativeChatClient.fetchSessionPage(appCtx, sid, cursor, PAGE_BLOCK_BUDGET);
            if (destroyed || gen != viewGenCounter) return;
            if (!res.ok() || res.page() == null) {
                store.dispatch(s -> s.viewGen() == gen ? s.withLoadingOlder(false) : s);
                if (onFailUi != null) ui.post(() -> { if (!destroyed && gen == viewGenCounter) onFailUi.run(); });
            } else {
                NativeTheme t = this.theme;
                if (t != null) RichTextFormatter.prewarmBlocks(res.page().blocks(), t);
                store.dispatch(s -> s.viewGen() == gen ? s.withOlderPage(res.page()) : s);
            }
        })) { store.dispatch(s -> s.viewGen() == gen ? s.withLoadingOlder(false) : s); if (onFailUi != null) onFailUi.run(); }
    }

    public static boolean isNewerCursorOutOfRange(NativeChatClient.PageResult res) { return res != null && !res.ok() && res.statusCode() == 409; }
    void loadNewerPage(Runnable onDoneUi, Runnable onFailUi) { loadNewerPage(onDoneUi == null ? null : changed -> onDoneUi.run(), onFailUi, null); }
    void loadNewerPage(Consumer<Boolean> onDoneUi, Runnable onFailUi, Runnable onCursorResetUi) {
        ChatState cur = store.getState();
        if (cur.loadingInitial() || !cur.hasMoreNewer() || cur.nextCursor().isEmpty() || cur.sessionId().isEmpty()) {
            if (onDoneUi != null) onDoneUi.accept(false);
            return;
        }
        final long gen = cur.viewGen();
        final String sid = cur.sessionId(), afterCursor = cur.nextCursor();
        if (!submitIo(() -> {
            NativeChatClient.PageResult res = NativeChatClient.fetchSessionPageAfter(appCtx, sid, afterCursor, PAGE_BLOCK_BUDGET);
            if (destroyed || gen != viewGenCounter) return;
            if (!res.ok() || res.page() == null) {
                if (isNewerCursorOutOfRange(res)) {
                    ui.post(() -> {
                        if (destroyed || gen != viewGenCounter) return;
                        if (onFailUi != null) onFailUi.run();
                        reloadLatestKeepingView(onCursorResetUi);
                    });
                } else if (onFailUi != null) ui.post(() -> { if (!destroyed && gen == viewGenCounter) onFailUi.run(); });
                return;
            }
            NativeTheme t = this.theme;
            if (t != null) RichTextFormatter.prewarmBlocks(res.page().blocks(), t);
            long[] prevSeq = { -1L };
            ChatState next = store.dispatch(s -> {
                if (s.viewGen() != gen) return s;
                prevSeq[0] = s.blocksSeq();
                return s.withNewerPage(res.page());
            });
            boolean listChanged = next.viewGen() == gen && prevSeq[0] >= 0L && next.blocksSeq() != prevSeq[0];
            if (next.viewGen() == gen) liveness.syncFromState(next);
            if (onDoneUi != null) ui.post(() -> { if (!destroyed && gen == viewGenCounter) onDoneUi.accept(listChanged); });
        })) { if (onFailUi != null) onFailUi.run(); }
    }

    void toggleToolExpanded(String blockId) { store.dispatch(s -> s.toggleToolExpanded(blockId)); }
    boolean isToolExpanded(String blockId) { return store.getState().expandedToolIds().contains(blockId); }
    List<DrawerModels.AgentRecord> agentsForToolIds(List<String> tids) { return aux.agentsForToolIds(tids); }
    boolean isMessageBookmarked(String msgId) { return aux.isMessageBookmarked(msgId); }
    List<String> bookmarkIdsForMsg(String msgId) { return aux.bookmarkIdsForMsg(msgId); }

    void bindBookmarkLocally(String sid, String msgId, DrawerModels.BookmarkItem bm) { aux.bindBookmarkForMsg(sid, msgId, bm); }
    void removeBookmarkLocally(String sid, String bmId, String msgId) { aux.removeBookmark(sid, bmId, msgId); }

    void refreshSessionBookmarks() { ChatState cur = store.getState(); if (!cur.sessionId().isEmpty()) streamHelper.fetchSessionBookmarksAsync(cur.viewGen(), cur.sessionId()); }
    void applyRunTokens(NativeStreamEvent.RunTokens rt) {
        if (destroyed || rt == null) return;
        ChatState cur = store.getState();
        if (liveness.matchesCurrentView(cur.sessionId(), rt.sessionId(), rt.runId())) batcher.enqueue(cur.viewGen(), rt);
    }
    void applyAgEvent(NativeStreamEvent.AgEvent ag) {
        if (destroyed || ag == null) return;
        ChatState cur = store.getState();
        if (cur.sessionId().isEmpty() || (!ag.sessionId().isEmpty() && !cur.sessionId().equals(ag.sessionId()))) return;
        if ("done".equals(ag.k())) batcher.enqueue(cur.viewGen(), ag);
        else streamHelper.fetchSessionAgentsAsync(cur.viewGen(), cur.sessionId());
    }
    void applySubDoneEvent(NativeStreamEvent.SubDoneEvent sub) {
        if (destroyed || sub == null) return;
        ChatState cur = store.getState();
        if (sub.sessionId().isEmpty() || cur.sessionId().equals(sub.sessionId())) batcher.enqueue(cur.viewGen(), sub);
    }

    public ChatState closeSession() {
        saveCurrentToCache();
        long gen = resetStreamAndGeneration();
        ChatState cleared = new ChatState(gen, "", "", "", 1, List.of(), List.of(), Collections.emptyMap(),
            "0:0", false, false, false, false, false, "", Collections.emptySet(), 0L, 0L, 0, ContextUsageState.EMPTY);
        return store.setState(cleared);
    }

    void destroy() {
        destroyed = true;
        batcher.reset(-1L);
        streamHelper.closeSseOnly();
        store.clearListeners();
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
    }

    void saveCurrentToCache() {
        ChatState cur = store.getState();
        if (cur.viewGen() == switchedMixedViewGen) return;
        if (cur.sessionId().isEmpty() || cur.loadingInitial() || cur.droppedFromBottom() > 0 || cur.hasMoreNewer() || cur.blocks().isEmpty()) return;
        List<BlockReducer.PageSlice> pages = cur.pages();
        if (pages.isEmpty()) return;
        int prefix = 0;
        for (int i = 0; i < pages.size() - 1; i++) prefix += Math.max(0, pages.get(i).blockCount());
        List<UiBlock> tailBlocks = cur.blocks().subList(Math.min(prefix, cur.blocks().size()), cur.blocks().size());
        if (tailBlocks.isEmpty()) return;
        BlockReducer.PageSlice tail = pages.get(pages.size() - 1);
        pageCache.put(cur.sessionId(), new NativeSessionPage(
            cur.sessionId(), cur.title(), cur.cwd(), cur.schemaEpoch(), tailBlocks, tail.pageCursor(),
            pages.size() > 1 || cur.hasMoreOlder(), 0L, cur.liveStreaming() ? liveness.trackedRunId() : "",
            cur.toolResults(), "", 0L, cur.contextUsage().contextTokens(),
            cur.lastRunDurationMs(), cur.lastRunOutputTokens(), "", false, false, List.of(), cur.contextUsage().contextTokens() < 0));
    }

    private void fetchInitialPage(long gen, String sid, String searchQuery, DrawerModels.BookmarkItem bm, boolean silentRefresh) {
        fetchInitialPage(gen, sid, searchQuery, bm, silentRefresh, null);
    }

    private void fetchInitialPage(long gen, String sid, String searchQuery, DrawerModels.BookmarkItem bm,
                                  boolean silentRefresh, Consumer<String> onRefreshedCwd) {
        submitIo(() -> {
            if (destroyed || gen != viewGenCounter) return;
            long fetchStartedAt = System.currentTimeMillis();
            NativeChatClient.PageResult res = bm != null
                ? NativeChatClient.fetchSessionPageAnchored(appCtx, sid, bm.uuid(), bm.off(), PAGE_BLOCK_BUDGET)
                : NativeChatClient.fetchSessionPage(appCtx, sid, null, PAGE_BLOCK_BUDGET);
            if (destroyed || gen != viewGenCounter) return;
            if (!res.ok() || res.page() == null) {
                if (!silentRefresh) store.dispatch(s -> s.viewGen() == gen ? s.withError(res.error()) : s);
                streamHelper.startSse(gen, sid, "", "");
                return;
            }
            NativeSessionPage page = res.page();
            if (bm == null && !page.anchored() && !page.hasMoreNewer()) pageCache.put(sid, page);
            NativeTheme t = this.theme;
            if (t != null) RichTextFormatter.prewarmBlocks(page.blocks(), t);
            ChatState next = store.dispatch(s -> s.viewGen() != gen ? s
                : (silentRefresh ? s.withRefreshedInitialPage(page) : s.withInitialPage(page)));
            if (next.viewGen() == gen) {
                liveness.syncFromState(next);
                final List<LiveStatusModels.TaskItem> pageTasks = page.tasks();
                final String refreshedCwd = (silentRefresh && onRefreshedCwd != null && !page.cwd().isEmpty()) ? page.cwd() : "";
                ui.post(() -> {
                    if (destroyed || gen != viewGenCounter) return;
                    if (!refreshedCwd.isEmpty()) onRefreshedCwd.accept(refreshedCwd);
                    if (globalListener != null) globalListener.onSessionPageTasks(sid, pageTasks, fetchStartedAt);
                });
            }
            String since = !page.busBoot().isEmpty() ? (page.busBoot() + "." + page.busSeq()) : "";
            streamHelper.startSse(gen, sid, since, page.liveRunId());
            if (bm != null) streamHelper.locateAndJumpAsync(gen, sid, next, null, bm);
            else if (searchQuery != null && !searchQuery.trim().isEmpty()) {
                streamHelper.locateAndJumpAsync(gen, sid, next, searchQuery.trim(), null);
            }
        });
    }

    private void fetchSessionAuxAsync(long gen, String sid) {
        streamHelper.fetchSessionAgentsAsync(gen, sid); streamHelper.fetchSessionBookmarksAsync(gen, sid);
    }

    private NativeChatStreamHelper.Host createStreamHost() {
        return new NativeChatStreamHelper.Host() {
            @Override public long viewGenCounter() { return viewGenCounter; }
            @Override public boolean isDestroyed() { return destroyed; }
            @Override public NativeTheme theme() { return theme; }
            @Override public GlobalListener globalListener() { return globalListener; }
            @Override public void notifyLivenessChanged() { NativeChatController.this.notifyLivenessChanged(); }
            @Override public void refreshCurrentSilent(long g, String s) {
                if (!destroyed && g == viewGenCounter && s != null && !s.isEmpty()) {
                    fetchInitialPage(g, s, null, null, true);
                }
            }
        };
    }
}
