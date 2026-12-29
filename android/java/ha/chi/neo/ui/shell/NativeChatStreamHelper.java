package ha.chi.neo.ui.shell;

import android.content.Context;
import android.os.Handler;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeChatClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.NativeSseClient;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * 聊天控制器流式增量派发、SSE 生命周期、子代理/书签异步拉取与历史跳转辅助（抽离自 NativeChatController）。
 */
public final class NativeChatStreamHelper {
    interface Host {
        long viewGenCounter();
        boolean isDestroyed();
        NativeTheme theme();
        ChatGlobalListener globalListener();
        void notifyLivenessChanged();
        void refreshCurrentSilent(long gen, String sid);
    }

    private final Context appCtx;
    private final Handler ui;
    private final ExecutorService io;
    private final Store<ChatState> store;
    private final SessionAuxCache aux;
    private final SessionPageCache pageCache;
    private final ChatLivenessTracker liveness;
    private final ChatFrameBatcher batcher;
    private final Host host;
    private final int pageBlockBudget, maxJumpPages;
    private final Object sseLock = new Object();
    private NativeSseClient sseClient;
    private volatile long lastReconnectRefreshMs;

    NativeChatStreamHelper(Context appCtx, Handler ui, ExecutorService io, Store<ChatState> store,
                           SessionAuxCache aux, SessionPageCache pageCache, ChatLivenessTracker liveness,
                           ChatFrameBatcher batcher, Host host, int pageBlockBudget, int maxJumpPages) {
        this.appCtx = appCtx; this.ui = ui; this.io = io; this.store = store; this.aux = aux;
        this.pageCache = pageCache; this.liveness = liveness; this.batcher = batcher;
        this.host = host; this.pageBlockBudget = pageBlockBudget; this.maxJumpPages = maxJumpPages;
    }

    void locateAndJumpAsync(long gen, String sid, ChatState cur, String query, DrawerModels.BookmarkItem bm) {
        ChatState st = cur;
        for (int step = 0; step < maxJumpPages; step++) {
            if (host.isDestroyed() || gen != host.viewGenCounter()) return;
            int idx = bm != null ? DrawerLogic.findBookmarkBlockIndex(st.blocks(), bm.uuid(), bm.para(), bm.excerpt())
                : DrawerLogic.findSearchHitBlockIndex(st.blocks(), query);
            if (idx >= 0) {
                final int hitIdx = idx;
                String blockId = idx < st.blocks().size() ? st.blocks().get(idx).blockId() : "";
                String msg = bm != null
                    ? NativeTheme.t("已定位到书签位置")
                    : NativeTheme.f("已定位到「{0}」", query);
                postJumpLanded(gen, hitIdx, blockId, msg);
                return;
            }
            if (!st.hasMoreOlder()) break;
            NativeChatClient.PageResult older = NativeChatClient.fetchSessionPage(appCtx, sid, st.oldestCursor(), pageBlockBudget);
            if (host.isDestroyed() || gen != host.viewGenCounter() || !older.ok() || older.page() == null) break;
            NativeTheme t = host.theme();
            if (t != null) RichTextFormatter.prewarmBlocks(older.page().blocks(), t);
            st = store.dispatch(s -> s.viewGen() == gen ? s.withOlderPage(older.page()) : s);
        }
        postJumpLanded(gen, -1, "", bm != null
            ? NativeTheme.t("未在当前历史中找到书签位置")
            : NativeTheme.f("未在最近历史中找到「{0}」", query));
    }

    private void postJumpLanded(long gen, int idx, String blockId, String msg) {
        ui.post(() -> {
            ChatGlobalListener gl = host.globalListener();
            if (!host.isDestroyed() && gen == host.viewGenCounter() && gl != null) gl.onJumpLanded(idx, blockId, msg);
        });
    }

    private void submitIo(Runnable task) {
        if (host.isDestroyed() || io.isShutdown()) return;
        try { io.execute(task); }
        catch (RejectedExecutionException ignored) { /* 销毁阶段忽略异步拉取 */ }
    }

    void fetchSessionAgentsAsync(long gen, String sid) {
        submitIo(() -> {
            NativeActionClient.AgentsResult r = NativeActionClient.fetchAgentsLedger(appCtx, sid);
            if (host.isDestroyed() || gen != host.viewGenCounter() || !r.ok()) return;
            ui.post(() -> {
                if (host.isDestroyed() || gen != host.viewGenCounter()) return;
                aux.replaceAgents(r.agents());
                if (host.globalListener() != null) host.globalListener().onAgentsUpdated();
            });
        });
    }

    void fetchSessionBookmarksAsync(long gen, String sid) {
        final long ticket = aux.nextBookmarksTicket();
        submitIo(() -> {
            NativeDrawerClient.BookmarksResult r = NativeDrawerClient.fetchBookmarks(appCtx, sid);
            if (host.isDestroyed() || gen != host.viewGenCounter() || !r.ok() || !aux.isBookmarksTicketCurrent(ticket)) return;
            ui.post(() -> {
                if (host.isDestroyed() || gen != host.viewGenCounter() || !aux.isBookmarksTicketCurrent(ticket)) return;
                aux.replaceBookmarks(r.items());
                if (host.globalListener() != null) host.globalListener().onBookmarksUpdated();
            });
        });
    }

    public static boolean shouldRefreshOnHelloReconnect(boolean resumed, boolean sentSinceCursor) {
        return !resumed && sentSinceCursor;
    }

    void updateSseFocus(String nextSessionId) {
        NativeSseClient c;
        synchronized (sseLock) { c = sseClient; }
        if (c != null) c.updateFocusSessionId(nextSessionId);
    }

    void startSse(long gen, String sid, String initialSince, String skipRunId) {
        NativeSseClient toClose, client;
        synchronized (sseLock) {
            if (host.isDestroyed() || gen != host.viewGenCounter()) return;
            toClose = sseClient;
            client = new NativeSseClient(appCtx, sid, initialSince, skipRunId, new NativeSseClient.Listener() {
                @Override public void onConnected(boolean resumed) { onConnected(resumed, false); }
                @Override public void onConnected(boolean resumed, boolean sentSinceCursor) {
                    store.dispatch(s -> s.viewGen() == gen ? s.withConnection(true) : s);
                    if (shouldRefreshOnHelloReconnect(resumed, sentSinceCursor)) {
                        long now = System.currentTimeMillis();
                        if (now - lastReconnectRefreshMs >= 1500L) {
                            lastReconnectRefreshMs = now;
                            String curSid = store.getState().sessionId();
                            if (!curSid.isEmpty()) host.refreshCurrentSilent(gen, curSid);
                            ui.post(() -> {
                                ChatGlobalListener gl = host.globalListener();
                                if (!host.isDestroyed() && gen == host.viewGenCounter() && gl != null) {
                                    gl.onSseReconnectFullSync();
                                }
                            });
                        }
                    }
                }
                @Override public void onDisconnected(String reason) { store.dispatch(s -> s.viewGen() == gen ? s.withConnection(false) : s); }
                @Override public void onEvent(NativeStreamEvent ev) { handleStreamEvent(gen, ev); }
            });
            sseClient = client;
        }
        if (toClose != null) toClose.close();
        client.start();
    }

    void handleStreamEvent(long gen, NativeStreamEvent ev) {
        if (host.isDestroyed() || gen != host.viewGenCounter() || ev == null) return;
        if (host.globalListener() != null && needsGlobalDispatch(ev)) {
            ui.post(() -> {
                if (!host.isDestroyed() && gen == host.viewGenCounter() && host.globalListener() != null) {
                    host.globalListener().onGlobalStreamEvent(ev);
                }
            });
        }
        String sid = store.getState().sessionId();
        if (liveness.bufferIfAwaitingRun(sid, ev)) return;

        if (ev instanceof NativeStreamEvent.SessionSwitched sw && liveness.matchesSessionSwitch(sid, sw)) {
            liveness.adoptSwitchedRunId(sw.runId());
            updateSseFocus(sw.sessionId());
            batcher.enqueue(gen, sw);
        } else if (ev instanceof NativeStreamEvent.ResetLive) batcher.enqueue(gen, ev);
        else if (ev instanceof NativeStreamEvent.PatchBlocks pb && liveness.matchesCurrentView(sid, pb.sessionId(), pb.runId())) acceptAndEnqueue(gen, ev);
        else if (ev instanceof NativeStreamEvent.UpdateBlock ub && liveness.matchesCurrentView(sid, ub.sessionId(), ub.runId())) acceptAndEnqueue(gen, ev);
        else if (ev instanceof NativeStreamEvent.ResetMsg rm && liveness.matchesCurrentView(sid, rm.sessionId(), rm.runId())) acceptAndEnqueue(gen, ev);
        else if (ev instanceof NativeStreamEvent.RunLifecycle rl && liveness.matchesCurrentView(sid, rl.sessionId(), rl.runId())) {
            acceptAndEnqueue(gen, ev);
            host.notifyLivenessChanged();
        }
        else if (ev instanceof NativeStreamEvent.Usage u && liveness.matchesCurrentView(sid, u.sessionId(), u.runId())) acceptAndEnqueue(gen, ev);
        else if (ev instanceof NativeStreamEvent.Compacted c && liveness.matchesCurrentView(sid, c.sessionId(), c.runId())) acceptAndEnqueue(gen, ev);
        else if (ev instanceof NativeStreamEvent.Compacting cp && liveness.matchesCurrentView(sid, cp.sessionId(), cp.runId())) { acceptAndEnqueue(gen, ev); host.notifyLivenessChanged(); }
        else if (ev instanceof NativeStreamEvent.SessionMeta sm && !sid.isEmpty() && sid.equals(sm.sessionId()) && !sm.title().isEmpty()) batcher.enqueue(gen, sm);
        else if (ev instanceof NativeStreamEvent.BookmarksChanged bc && !sid.isEmpty() && (bc.sessionId().isEmpty() || sid.equals(bc.sessionId()))) fetchSessionBookmarksAsync(gen, sid);
        else if (ev instanceof NativeStreamEvent.SessionGone sg) {
            if (!sg.sessionId().isEmpty()) pageCache.invalidate(sg.sessionId());
            if (!sid.isEmpty() && sid.equals(sg.sessionId())) batcher.enqueue(gen, sg);
        } else if (ev instanceof NativeStreamEvent.PayloadTooLarge ptl
                && (liveness.matchesCurrentView(sid, ptl.sessionId(), ptl.runId()) || (ptl.sessionId().isEmpty() && ptl.runId().isEmpty()))) {
            NativeChatRecoveryHelper.dispatchStreamEvent(appCtx, ptl);
        } else if (ev instanceof NativeStreamEvent.VolumeWarning vw
                && (liveness.matchesCurrentView(sid, vw.sessionId(), vw.runId()) || (vw.sessionId().isEmpty() && vw.runId().isEmpty()))) {
            NativeChatRecoveryHelper.dispatchStreamEvent(appCtx, vw);
        }
    }

    static boolean needsGlobalDispatch(NativeStreamEvent ev) {
        return !(ev instanceof NativeStreamEvent.PatchBlocks
            || ev instanceof NativeStreamEvent.UpdateBlock
            || ev instanceof NativeStreamEvent.ResetMsg
            || ev instanceof NativeStreamEvent.ResetLive
            || ev instanceof NativeStreamEvent.Usage
            || ev instanceof NativeStreamEvent.Compacted
            || ev instanceof NativeStreamEvent.Compacting
            || ev instanceof NativeStreamEvent.BookmarksChanged
            || ev instanceof NativeStreamEvent.SessionSwitched);
    }

    private void acceptAndEnqueue(long gen, NativeStreamEvent ev) { liveness.onAcceptedEvent(ev); batcher.enqueue(gen, ev); }

    void adoptSessionIfBlank(long gen, String evSid) {
        if (evSid == null || evSid.isEmpty() || !store.getState().sessionId().isEmpty()) return;
        store.dispatch(s -> s.viewGen() == gen && s.sessionId().isEmpty() ? ChatFrameBatcher.adoptSessionId(s, evSid) : s);
        ui.post(() -> {
            if (!host.isDestroyed() && gen == host.viewGenCounter() && host.globalListener() != null) {
                host.globalListener().onSessionAdopted(evSid);
            }
        });
    }

    void closeSseOnly() {
        NativeSseClient c;
        synchronized (sseLock) { c = sseClient; sseClient = null; }
        if (c != null) c.close();
    }
}