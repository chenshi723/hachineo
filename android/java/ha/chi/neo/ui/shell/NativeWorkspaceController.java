package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.composer.ComposerCallbacks;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.composer.DraftStore;
import ha.chi.neo.ui.drawer.DrawerCallbacks;
import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.DrawerRefreshTracker;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PermModeScopeTracker;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.SettingsProviderClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.UiToast;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** P2 工作台总业务协调器：状态聚合与抽屉/聊天同步，输入回调路由至 NativeWorkspaceComposerRouter。 */
public final class NativeWorkspaceController implements ComposerCallbacks, NativeChatController.GlobalListener, NativeDrawerController.Host, NativeSessionMetaSync.Host {
    private final Activity act;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> { Thread t = new Thread(r, "native-ws-io"); t.setDaemon(true); return t; });
    private final SessionDrawerView drawer;
    private final NativeChatView chatView;
    private final ComposerView composer;
    private final Runnable onCloseDrawerIfOverlay;
    private final NativeDrawerController drawerCtrl;
    private final NativeWorkspaceActions actions;
    private final NativeSessionMetaSync metaSync;
    private final NativeWorkspaceComposerRouter composerRouter;
    private final boolean enableAccountSync;

    private volatile boolean destroyed;
    private final PermModeScopeTracker permModeTracker = new PermModeScopeTracker();
    private final DrawerRefreshTracker drawerRefreshTracker = new DrawerRefreshTracker();
    private LiveStatusModels.LiveSnapshot snapshot = LiveStatusModels.LiveSnapshot.EMPTY;
    private List<LiveStatusModels.TaskItem> currentTasks = List.of();
    private String lastSseTasksSid = "";
    private SettingsProviderModels.ProvidersData accountProviders;
    private long lastSseTasksAtMs, accountRead, lastObservedGen = -1L, lastObservedDurMs = -1L;
    private int lastObservedOutTok = -1;
    private final Runnable unsubscribeStore;
    private final DrawerCallbacks drawerProxy;
    private java.util.function.BiConsumer<String, String> openCenterPage;
    private Consumer<Runnable> closeCenterPageThen;
    private Runnable openFilesPane, quotaSignalSink;
    private Consumer<List<String>> saveNavPins;
    private Consumer<LiveStatusModels.LiveSnapshot> liveSnapshotSink;
    private Consumer<NativeStreamEvent> streamEventSink;
    private Consumer<String> openPathHandler, openLoginTermHandler, workingDirHandler;

    NativeWorkspaceController(Activity act, SessionDrawerView drawer, NativeChatView chatView, ComposerView composer, Runnable onCloseDrawerIfOverlay, NativeWorkspaceTools tools) {
        this.act = act; this.drawer = drawer; this.chatView = chatView;
        this.composer = composer; this.onCloseDrawerIfOverlay = onCloseDrawerIfOverlay;
        this.drawerCtrl = new NativeDrawerController(act, ui, io, drawer, chatView, this);
        this.metaSync = new NativeSessionMetaSync(act, ui, io, chatView, composer, this);
        this.enableAccountSync = tools != null;
        Runnable openUsage = () -> openPageOrFallback("usage", metaSync::onOpenUsageDetail);
        this.drawerProxy = DrawerCallbacks.withNavHandlers(drawerCtrl,
            () -> openPageOrFallback("projects", null), () -> openPageOrFallback("sched", null),
            () -> openPageOrFallback("ext", null), this::onOpenCapabilities, openUsage,
            () -> openPageOrFallback("help", null), () -> openPageOrFallback("changelog", null),
            () -> { /* 原地编辑常驻项已由 DrawerNavViews 接管 */ });
        this.actions = new NativeWorkspaceActions(act, ui, io, chatView, composer, drawerCtrl::onLoadBookmarks, s -> onSwitchToSession(s, ""));
        chatView.setQuotaCallbacks(metaSync::refreshQuotaOnly, openUsage);
        this.composerRouter = new NativeWorkspaceComposerRouter(act, ui, io, chatView, composer, drawerCtrl, metaSync, createRouterHost());
        chatView.controller().setGlobalListener(this);
        this.unsubscribeStore = chatView.controller().store().subscribe(s -> {
            if (destroyed || s == null) return;
            boolean genChanged = s.viewGen() != lastObservedGen;
            if (genChanged) { lastObservedGen = s.viewGen(); if (s.loadingInitial()) metaSync.refreshSessionModel(false); }
            if (genChanged || s.lastRunDurationMs() != lastObservedDurMs || s.lastRunOutputTokens() != lastObservedOutTok) {
                lastObservedDurMs = s.lastRunDurationMs(); lastObservedOutTok = s.lastRunOutputTokens();
                composer.setTurnStats(lastObservedDurMs, lastObservedOutTok);
            }
            applyProjectProjection(metaSync.projectBinding().onStoreStateChanged(s.sessionId(), s.cwd(), s.loadingInitial()));
        });
    }

    DrawerCallbacks drawerCallbacks() { return drawerProxy; }
    ComposerModels.QuotaBrief quotaBrief() { return metaSync.quotaBrief(); }
    NativeSessionMetaSync metaSync() { return metaSync; }
    String currentEffectiveCwd() { return metaSync.currentEffectiveCwd(); }
    void setOnOpenLoginTerminal(Consumer<String> openLoginTerm) { this.openLoginTermHandler = openLoginTerm; }
    void setOnWorkingDirChanged(Consumer<String> workingDir) {
        this.workingDirHandler = workingDir;
        if (metaSync == null) return;
        metaSync.projectBinding().resetDeliveredFilesDir();
        if (workingDir != null && chatView != null) applyProjectProjection(metaSync.currentProjection());
    }
    void setStreamEventSink(Consumer<NativeStreamEvent> sink) { this.streamEventSink = sink; }
    List<SessionSummary> cachedSessions() { return drawerCtrl == null ? List.of() : drawerCtrl.cachedSessions(); }

    void setSurfaceHooks(java.util.function.BiConsumer<String, String> openPage, Consumer<Runnable> closePageThen, Runnable openFiles, Consumer<List<String>> savePins, Consumer<LiveStatusModels.LiveSnapshot> liveSink, Runnable quotaSink, Consumer<String> openPath) {
        this.openCenterPage = openPage; this.closeCenterPageThen = closePageThen; this.openFilesPane = openFiles;
        this.quotaSignalSink = quotaSink; this.saveNavPins = savePins; this.liveSnapshotSink = liveSink; this.openPathHandler = openPath;
        if (liveSink != null) liveSink.accept(snapshot);
    }
    private void openPageOrFallback(String page, Runnable fallback) { if (openCenterPage != null) openCenterPage.accept(page, ""); else if (fallback != null) fallback.run(); }

    void onSurfaceDataMutated(String apiPath) {
        if (destroyed || apiPath == null) return;
        if ((apiPath.startsWith("/api/session") || apiPath.startsWith("/api/trash")) && !metaSync.handleSurfaceMovedApi(apiPath)) drawerCtrl.onRefreshSessions();
        if (apiPath.startsWith("/api/providers") || apiPath.startsWith("/api/codex/provider")
            || apiPath.startsWith("/api/login/") || apiPath.startsWith("/api/settings")) {
            refreshAccountProviders(); metaSync.refreshSessionModel(true); metaSync.refreshQuota(true); chatView.refreshWelcomeAndNotices();
        }
        if (apiPath.startsWith("/api/projects")) {
            metaSync.refreshProjectsAsync();
            ChatState snap = chatView.controller().store().getState();
            WorkspaceProjectBinding.ProjectDeleteDecision del = metaSync.projectBinding().evaluateProjectDeletedApi(apiPath, snap.sessionId(), snap.cwd());
            if (del.refreshSessions()) drawerCtrl.onRefreshSessions();
            if (del.resetToNewChat()) onSwitchToNewChat();
        }
        if (apiPath.startsWith("/api/bookmarks")) { drawerCtrl.onLoadBookmarks(); chatView.refreshFootersForBookmarks(); }
        if (apiPath.startsWith("/api/perm/mode")) metaSync.refreshPermModeAndQuota();
    }

    void onLoggedOutFromMenu() { if (!destroyed) { refreshAccountProviders(); metaSync.refreshSessionModel(true); metaSync.refreshQuota(true); chatView.refreshWelcomeAndNotices(); } }
    void boot() { drawerCtrl.onRefreshSessions(); metaSync.refreshPermModeAndQuota(); metaSync.refreshSessionModel(); metaSync.refreshProjectsAsync(); refreshAccountProviders(); }
    void onHostResume() {
        if (destroyed) return;
        drawerCtrl.onRefreshSessions(); chatView.controller().onHostResume(); metaSync.refreshQuotaOnResume();
        metaSync.refreshProjectsAsync(); refreshAccountProviders(); actions.checkHistoryTx(currentSessionId());
    }
    boolean onActivityResult(int req, int res, Intent data) { return actions.onActivityResult(req, res, data); }
    void onBlockActionFromShell(String action, String blockId, String payload) {
        LiveStatusModels.ActiveRunInfo run = activeRunForCurrent(); actions.handleBlockAction(action, blockId, payload, currentSessionId(), run == null ? "" : run.id());
    }
    LiveStatusModels.PendingPermInfo findPendingPermPublic(String permId) {
        if (permId == null || permId.isEmpty()) return null;
        for (LiveStatusModels.ActiveRunInfo r : snapshot.runs()) for (LiveStatusModels.PendingPermInfo p : r.perms()) if (permId.equals(p.id())) return p;
        return null;
    }
    void destroy() {
        destroyed = true; unsubscribeStore.run(); actions.destroy(); NativeWorkspaceSessionOps.dismissUndoBannerFor(chatView);
        drawerCtrl.dismissDialogs(); metaSync.destroy(); NativeDetailDialogs.dismissQuotaPopover();
        ui.removeCallbacksAndMessages(null); io.shutdownNow();
    }
    @Override public String currentSessionId() { return chatView.controller().store().getState().sessionId(); }
    @Override public boolean isDestroyed() { return destroyed; }
    @Override public void onOpenSessionsPage() { openPageOrFallback("sessions", null); }
    @Override public void onOpenBookmarksPage() { openPageOrFallback("bookmarks", drawerCtrl::onLoadBookmarks); }
    @Override public void onNavPinsChanged(List<String> pins) { if (saveNavPins != null) saveNavPins.accept(pins); }
    @Override public void applyGlobalPermissionMode(String mode) { permModeTracker.applyGlobal(mode); composer.updatePermMode(permModeTracker.effectiveModeForRun(currentSessionId(), activeRunForCurrent(), chatView.controller().trackedRunId()), snapshot.noGuard()); }
    @Override public void onWorkspaceDirDetected(String ws) { metaSync.setDefaultWorkspace(ws); }
    @Override public void onMoveSessionToProject(SessionSummary summary) { metaSync.onMoveSessionToProject(summary); }
    @Override public void onRefreshDrawerSessions() { drawerCtrl.onRefreshSessions(); }
    @Override public void onProjectProjectionChanged(WorkspaceProjectBinding.Projection projection) { applyProjectProjection(projection); }

    private void applyProjectProjection(WorkspaceProjectBinding.Projection proj) {
        if (destroyed || proj == null) return;
        WorkspaceProjectBinding binding = metaSync.projectBinding();
        if (!proj.composerDir().isEmpty() && binding.markComposerDirDelivered(proj.composerDir())) composer.setWorkspaceDir(proj.composerDir());
        if (workingDirHandler != null && binding.markFilesDirDelivered(proj.filesDir())) workingDirHandler.accept(proj.filesDir());
        composer.setBoundProject(proj.pillName(), proj.pillVisible());
    }
    @Override public boolean isSessionRunning(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        for (LiveStatusModels.ActiveRunInfo r : snapshot.runs()) if (sessionId.equals(r.sessionId()) && !r.idle()) return true;
        return false;
    }

    private void commitUserSwitch(String targetSid, String summaryCwd, String readOnlyReason, Runnable openTarget) {
        if (destroyed) return;
        Runnable commit = () -> {
            if (destroyed) return;
            drawerCtrl.markUserActed();
            actions.cancelPendingAgentDialog(); actions.releaseSensitiveBlocks(); NativeWorkspaceSessionOps.dismissUndoBannerFor(chatView);
            metaSync.projectBinding().onUserSwitch(targetSid, summaryCwd);
            currentTasks = List.of(); drawerCtrl.noteActiveSession(targetSid);
            drawer.setActiveSessionId(targetSid); composer.switchSession(targetSid);
            boolean roLocked = readOnlyReason != null && !readOnlyReason.isEmpty();
            composer.setCrossEngineReadOnly(roLocked, readOnlyReason); if (roLocked) toast(readOnlyReason);
            openTarget.run(); applyProjectProjection(metaSync.currentProjection());
            syncStripsAndDrawer(); metaSync.refreshSessionModel();
            if (targetSid != null && !targetSid.isEmpty()) actions.checkHistoryTx(targetSid);
            if (onCloseDrawerIfOverlay != null) onCloseDrawerIfOverlay.run();
        };
        if (closeCenterPageThen != null) closeCenterPageThen.accept(commit); else commit.run();
    }
    @Override public void onSwitchToNewChat() { onSwitchToNewChat("", "", ""); }
    void onSwitchToNewChat(String projectId, String projectPath, String projectName) {
        String pid = projectId == null ? "" : projectId, path = projectPath == null ? "" : projectPath, name = projectName == null ? "" : projectName;
        commitUserSwitch("", "", "", () -> {
            metaSync.clearPendingNewPin(); chatView.openNewConversation();
            if (!pid.isEmpty() || !path.isEmpty() || !name.isEmpty()) metaSync.setDraftProject(pid, path, name);
        });
    }
    record ClearedProjectTarget(String id, String path, String name) {
        static final ClearedProjectTarget NONE = new ClearedProjectTarget("", "", "");
        boolean present() { return !id.isEmpty() || !path.isEmpty() || !name.isEmpty(); }
    }
    static ClearedProjectTarget resolvePreservedProjectForClear(WorkspaceProjectBinding b, String oldSid, String cwd) {
        if (b == null) return ClearedProjectTarget.NONE;
        if (oldSid == null || oldSid.isEmpty()) return new ClearedProjectTarget(b.draftProjectId(), b.draftProjectPath(), b.draftProjectName());
        NativeDrawerClient.ProjectItem p = WorkspaceProjectBinding.findProjectByCwd(b.cachedProjects(), cwd);
        return p == null ? ClearedProjectTarget.NONE
            : new ClearedProjectTarget(p.id() == null ? "" : p.id(), p.path() == null ? "" : p.path(), p.name() == null ? "" : p.name());
    }
    static void clearSessionDraft(DraftStore drafts, String sessionId) {
        if (drafts == null) return;
        String sid = sessionId == null ? "" : sessionId;
        for (ComposerModels.LostSlot lost : drafts.getAliveLostList(sid)) drafts.dropLost(sid, lost.idem());
        drafts.saveDraft(sid, "", List.of());
    }
    static String resolveClearSessionId(String curSid, LiveStatusModels.ActiveRunInfo run) {
        return (curSid != null && !curSid.isEmpty()) ? curSid : (run != null && run.sessionId() != null ? run.sessionId() : "");
    }
    void onClearCurrentChat() {
        if (destroyed) return;
        String curSid = currentSessionId(), tracked = chatView.controller().trackedRunId();
        LiveStatusModels.ActiveRunInfo run = snapshot.runForSession(curSid, tracked);
        String oldSid = resolveClearSessionId(curSid, run);
        String abortRunId = (run != null && !run.idle() && !run.id().isEmpty()) ? run.id() : "";
        List<String> queueIds = new ArrayList<>();
        for (LiveStatusModels.QueueEntry q : snapshot.queueForSession(oldSid, tracked)) if (q != null && !q.id().isEmpty()) queueIds.add(q.id());
        ClearedProjectTarget keep = resolvePreservedProjectForClear(metaSync.projectBinding(), curSid, metaSync.currentEffectiveCwd());
        clearSessionDraft(composer.draftStore(), curSid); if (!oldSid.equals(curSid)) clearSessionDraft(composer.draftStore(), oldSid);
        commitUserSwitch("", "", "", () -> {
            metaSync.clearPendingNewPin(); clearSessionDraft(composer.draftStore(), oldSid); chatView.clearAndOpenNewConversation(oldSid);
            if (keep.present()) metaSync.setDraftProject(keep.id(), keep.path(), keep.name());
            if ((!oldSid.isEmpty() || !abortRunId.isEmpty() || !queueIds.isEmpty()) && !io.isShutdown()) io.execute(() -> cleanupClearedAsync(oldSid, abortRunId, queueIds));
            toast(NativeTheme.t("已清空当前对话"));
        });
    }
    private void cleanupClearedAsync(String oldSid, String abortRunId, List<String> queueIds) {
        if (!queueIds.isEmpty()) NativeActionClient.queueClear(act, queueIds);
        if (!abortRunId.isEmpty()) NativeActionClient.abortRun(act, abortRunId);
        if (oldSid.isEmpty()) return;
        NativeWorkspaceSessionOps.trashWithBusyBackoff(() -> NativeDrawerClient.trashSession(act, oldSid), () -> destroyed);
        ui.post(() -> { if (!destroyed) drawerCtrl.onRefreshSessions(); });
    }
    @Override public void onSwitchToSession(SessionSummary summary, String searchQuery) {
        if (summary == null) return;
        String roReason = CodexShellGuard.readOnlyReasonFor(CodexShellGuard.checkSessionSwitch(summary));
        commitUserSwitch(summary.id(), summary.cwd(), roReason, () -> {
            if (searchQuery != null && !searchQuery.isEmpty()) chatView.openSessionWithSearch(summary, searchQuery); else chatView.openSession(summary);
        });
    }
    @Override public void onSwitchToBookmark(DrawerModels.BookmarkItem bm) {
        if (bm == null || bm.sid().isEmpty()) return;
        String roReason = CodexShellGuard.findReadOnlyReason(bm.sid(), cachedSessions());
        SessionSummary target = new SessionSummary(bm.sid(), bm.title().isEmpty() ? "(无标题)" : bm.title(), bm.at(), 0L, false, 0, "");
        commitUserSwitch(bm.sid(), "", roReason, () -> chatView.openSessionAtBookmark(target, bm));
    }

    private LiveStatusModels.ActiveRunInfo activeRunForCurrent() { return snapshot.runForSession(currentSessionId(), chatView.controller().trackedRunId()); }
    private void syncStripsAndDrawer() {
        String sid = currentSessionId(), tracked = chatView.controller().trackedRunId();
        LiveStatusModels.ActiveRunInfo run = snapshot.runForSession(sid, tracked);
        boolean busy = run != null && !run.idle(), sealed = run != null && run.sealed();
        List<LiveStatusModels.PendingPermInfo> perms = snapshot.pendingPermsForSession(sid, tracked);
        List<LiveStatusModels.BgTaskInfo> bgTasks = snapshot.bgTasksForSession(sid, tracked);
        chatView.setLiveStatus(!perms.isEmpty(), snapshot, tracked);
        composer.updateLiveStatus(busy, sealed, perms, currentTasks, bgTasks,
            snapshot.queueForSession(sid, tracked), snapshot.interruptedForSession(sid), busy ? run.startedAt() : 0L);
        chatView.controller().updateLiveRunBg(run, bgTasks); drawer.setLiveSnapshot(snapshot);
        if (accountProviders == null) syncDrawerAccountInfo();
        composer.updatePermMode(permModeTracker.effectiveModeForRun(sid, run, tracked), snapshot.noGuard());
    }

    @Override public void onGlobalStreamEvent(NativeStreamEvent ev) {
        if (destroyed || ev == null) return;
        if (streamEventSink != null) streamEventSink.accept(ev);
        var refreshAction = drawerRefreshTracker.onEvent(ev);
        if (refreshAction == DrawerRefreshTracker.Action.IMMEDIATE) drawerCtrl.onRefreshSessions();
        else if (refreshAction == DrawerRefreshTracker.Action.DELAYED) drawerCtrl.scheduleRefreshSessions(500L);
        if (ev instanceof NativeStreamEvent.Hello h) {
            CodexShellGuard.onStreamHello(h.bootId(), h.engineEpoch(), h.resume());
            snapshot = h.snapshot(); permModeTracker.onSnapshotHello(!h.resume(), snapshot.permMode()); permModeTracker.syncFromRuns(snapshot.runs());
            metaSync.setServerModel(snapshot.model(), snapshot.provider());
            if (liveSnapshotSink != null) liveSnapshotSink.accept(snapshot);
            chatView.controller().reconcileLiveness(snapshot, currentSessionId());
            refreshAccountProviders(); tryAdoptFromSnapshot(); syncStripsAndDrawer(); chatView.refreshInteractiveBlocks();
        } else if (ev instanceof NativeStreamEvent.StateSnapshot ss) {
            LiveStatusModels.LiveSnapshot prev = snapshot; snapshot = ss.snapshot();
            boolean epochChanged = CodexShellGuard.onStreamState(snapshot.bootId(), snapshot.engineEpoch());
            permModeTracker.onSnapshotState(snapshot.permMode()); permModeTracker.syncFromRuns(snapshot.runs()); metaSync.setServerModel(snapshot.model(), snapshot.provider());
            if (liveSnapshotSink != null) liveSnapshotSink.accept(snapshot);
            if (!prev.provider().equals(snapshot.provider())) { refreshAccountProviders(); chatView.refreshWelcomeAndNotices(); }
            chatView.controller().reconcileLiveness(snapshot, currentSessionId());
            tryAdoptFromSnapshot();
            String sid = currentSessionId(), tracked = chatView.controller().trackedRunId();
            boolean permsChanged = !prev.pendingPermsForSession(sid, tracked).equals(snapshot.pendingPermsForSession(sid, tracked));
            boolean runChanged = !Objects.equals(prev.runForSession(sid, tracked), snapshot.runForSession(sid, tracked));
            syncStripsAndDrawer();
            if (permsChanged || runChanged || epochChanged || prev.engineEpoch() != snapshot.engineEpoch() || !prev.bootId().equals(snapshot.bootId())) chatView.refreshInteractiveBlocks(false);
        } else if (ev instanceof NativeStreamEvent.TasksUpdate tu) {
            if (tu.sessionId().isEmpty() || tu.sessionId().equals(currentSessionId())) {
                lastSseTasksAtMs = System.currentTimeMillis(); lastSseTasksSid = currentSessionId(); currentTasks = tu.tasks(); syncStripsAndDrawer();
            }
        } else if (ev instanceof NativeStreamEvent.PermModeChanged pm) {
            LiveStatusModels.ActiveRunInfo curRun = activeRunForCurrent(); String tracked = chatView.controller().trackedRunId();
            if (permModeTracker.onPermModeEvent(pm, currentSessionId(), tracked, curRun != null ? curRun.id() : null)) {
                composer.updatePermMode(permModeTracker.effectiveModeForRun(currentSessionId(), curRun, tracked), snapshot.noGuard());
            }
        } else if (ev instanceof NativeStreamEvent.SessionModelChanged sm) { if (sm.sessionId().equals(currentSessionId())) metaSync.refreshSessionModel(true); }
        else if (ev instanceof NativeStreamEvent.SessionGone sg) permModeTracker.onSessionGone(sg.sessionId());
        else if (ev instanceof NativeStreamEvent.SessionsChanged sc && "move".equals(sc.op())) metaSync.handleSessionsMoved(sc);
        else if (ev instanceof NativeStreamEvent.QuotaSignal || ev instanceof NativeStreamEvent.BillingSignal) {
            metaSync.scheduleQuotaRefresh(); if (quotaSignalSink != null) quotaSignalSink.run(); if (ev instanceof NativeStreamEvent.QuotaSignal) chatView.refreshWelcomeModelStatus();
        } else if (ev instanceof NativeStreamEvent.RunLifecycle rl && !"run_start".equals(rl.kind())) {
            permModeTracker.onRunEnded(rl.runId(), rl.sessionId()); chatView.onRunLifecycleEnded(rl.kind(), rl.aborted(), rl.runId());
            if (rl.sessionId().isEmpty() || rl.sessionId().equals(currentSessionId())) {
                metaSync.scheduleQuotaRefresh(); if (quotaSignalSink != null) quotaSignalSink.run();
                composer.updatePermMode(permModeTracker.effectiveModeForRun(currentSessionId(), activeRunForCurrent(), chatView.controller().trackedRunId()), snapshot.noGuard());
            }
        } else if (ev instanceof NativeStreamEvent.RunTokens rt) chatView.controller().applyRunTokens(rt);
        else if (ev instanceof NativeStreamEvent.AgEvent ag) chatView.controller().applyAgEvent(ag);
        else if (ev instanceof NativeStreamEvent.SubDoneEvent sub && (sub.sessionId().isEmpty() || sub.sessionId().equals(currentSessionId()))) {
            chatView.controller().applySubDoneEvent(sub);
        }
    }

    @Override public void onSseReconnectFullSync() { if (!destroyed) drawerCtrl.onRefreshSessions(); }
    @Override public void onSessionAdopted(String newSessionId) { onSessionSwitched("", newSessionId); }
    @Override public void onSessionSwitched(String fromSid, String toSid) {
        boolean realSwitch = fromSid != null && !fromSid.isEmpty() && !fromSid.equals(toSid);
        if (realSwitch) currentTasks = List.of();
        composer.adoptSwitchedSession(realSwitch ? fromSid : "", toSid); drawer.setActiveSessionId(toSid); drawerCtrl.noteActiveSession(toSid); drawerCtrl.markUserActed();
        metaSync.projectBinding().onSessionAdoptedOrSwitched(fromSid, toSid); metaSync.clearPendingNewPin();
        applyProjectProjection(metaSync.currentProjection()); drawerCtrl.onRefreshSessions(); metaSync.refreshSessionModel();
        if (realSwitch) syncStripsAndDrawer();
    }
    public static boolean shouldApplyPageTasks(long fetchStartMs, long lastSseTasksAtMs) { return fetchStartMs >= lastSseTasksAtMs; }
    @Override public void onSessionPageTasks(String sid, List<LiveStatusModels.TaskItem> tasks, long fetchStartMs) {
        if (destroyed || sid == null || !sid.equals(currentSessionId())) return;
        long sseAt = sid.equals(lastSseTasksSid) ? lastSseTasksAtMs : 0L;
        if (shouldApplyPageTasks(fetchStartMs, sseAt)) { currentTasks = tasks == null ? List.of() : tasks; syncStripsAndDrawer(); }
    }
    @Override public void onAgentsUpdated() { chatView.refreshInteractiveBlocks(); }
    @Override public void onBookmarksUpdated() { chatView.refreshFootersForBookmarks(); }
    @Override public void onJumpLanded(int blockIndex, String toastMsg) {
        if (blockIndex >= 0) chatView.scrollToBlockAndHighlight(blockIndex); if (toastMsg != null && !toastMsg.isEmpty()) toast(toastMsg);
    }
    @Override public void onSendMessage(String typedText, List<ComposerModels.AttachmentItem> atts, String idem, String mode) { composerRouter.onSendMessage(typedText, atts, idem, mode); }
    @Override public void onAbortRun() { composerRouter.onAbortRun(); }
    @Override public void onPickFiles() { actions.pickFiles(currentSessionId()); }
    @Override public void onTakePhoto() { actions.takePhoto(currentSessionId()); }
    @Override public void onTakeScreenshot() { actions.takeScreenshot(currentSessionId()); }
    @Override public void onQuickAllowPerm(String permId) { composerRouter.onQuickAllowPerm(permId); }
    @Override public void onBatchAllowPerms(List<String> permIds) { composerRouter.onBatchAllowPerms(permIds); }
    @Override public void onJumpToPerm(String permId) { if (!chatView.scrollToPermId(permId)) toast("正在定位待确认卡片…"); }
    @Override public void onStopBgTask(String taskId) { composerRouter.onStopBgTask(taskId); }
    @Override public void onQueuePromote(String queueId) { io.execute(() -> { NativeActionClient.SimpleResult r = NativeActionClient.queuePromote(act, queueId); if (!r.ok()) ui.post(() -> toast("立即发送失败：" + r.message())); }); }
    @Override public void onQueueRemove(String queueId) { io.execute(() -> { NativeActionClient.SimpleResult r = NativeActionClient.queueRemove(act, queueId); if (!r.ok()) ui.post(() -> toast("撤销失败：" + r.message())); }); }
    @Override public void onQueueClear(List<String> queueIds) { io.execute(() -> { NativeActionClient.SimpleResult r = NativeActionClient.queueClear(act, queueIds); if (!r.ok()) ui.post(() -> toast("清空队列失败：" + r.message())); }); }
    @Override public void onInterruptedContinue(LiveStatusModels.InterruptedRun run) { if (run != null) composerRouter.onSendMessage("上一轮被系统中断了，请从断开的地方接着做完。", List.of(), InterruptedResendHelper.continueIdem(run.id()), "auto", () -> onInterruptedDismiss(run.id()), () -> composer.releaseInterruptedClick(run.id())); }
    @Override public void onInterruptedResend(LiveStatusModels.InterruptedRun run) {
        if (run == null) return;
        if (!run.text().isEmpty()) composer.setInputText(run.text(), true);
        metaSync.applyInterruptedResend(run); onInterruptedDismiss(run.id());
    }
    @Override public void onInterruptedDismiss(String id) {
        if (destroyed || io.isShutdown()) { composer.releaseInterruptedClick(id); return; }
        io.execute(() -> { if (!NativeActionClient.dismissInterrupted(act, id).ok()) ui.post(() -> { if (!destroyed) composer.releaseInterruptedClick(id); }); });
    }
    @Override public void onChangePermMode(String mode) { composerRouter.onChangePermMode(mode); }
    @Override public void onLoadModelsCatalog(String browseProvider, Consumer<ComposerModels.ModelsCatalog> onLoaded) { composerRouter.onLoadModelsCatalog(browseProvider, onLoaded); }
    @Override public void onSelectSessionModel(String provider, String model, String effort, boolean reset) { metaSync.onSelectSessionModel(provider, model, effort, reset); }
    @Override public void onQuerySlashCommands(Consumer<List<ComposerModels.SlashCommandItem>> onLoaded) { composerRouter.onQuerySlashCommands(composer.currentWorkspaceDir(), onLoaded); }
    @Override public void onQueryFiles(String dir, String query, Consumer<ComposerCodec.FilesPage> onLoaded) { composerRouter.onQueryFiles(dir, query, onLoaded); }
    @Override public void onOpenQuotaHint() { metaSync.onOpenQuotaHint(); }
    @Override public void onOpenUsagePage() { openPageOrFallback("usage", metaSync::onOpenQuotaHint); }
    @Override public boolean onBrowseFiles() { if (openFilesPane == null) return false; openFilesPane.run(); return true; }
    @Override public void onNewSession() { onSwitchToNewChat(); }
    @Override public void onPreviewAttachment(ComposerModels.AttachmentItem att) {
        if (att == null || att.path().isEmpty()) { toast(att != null && !att.name().isEmpty() ? ComposerTextUtil.displayAttachmentName(att.path(), att.name()) : NativeTheme.t("（无详细内容）")); return; }
        String label = ComposerTextUtil.displayAttachmentName(att.path(), att.name());
        if (!att.isImage()) { if (openPathHandler != null) openPathHandler.accept(att.path()); else toast(label.isEmpty() ? att.path() : label); return; }
        ChatLightboxDialog.show(act, new ImageBlock("att:" + att.path(), "", "user", att.path(), "", label, 0, 0, false), chatView.imageLoader(), chatView.currentTheme(), NativePathRouteHelper.LIGHTBOX_SHARE);
    }
    @Override public boolean onLoadAttachmentThumb(String path, int reqPx, Consumer<android.graphics.Bitmap> onLoaded) { return chatView.loadThumb(path, reqPx, onLoaded); }
    @Override public void onTakeScreenshotDelayed(int delaySec) { actions.takeScreenshot(currentSessionId(), delaySec); }
    @Override public void onProjectClick() { metaSync.onProjectClick(isSessionRunning(currentSessionId())); }
    @Override public void onReceiveContentUris(List<android.net.Uri> uris) { if (!destroyed && uris != null && !uris.isEmpty()) actions.uploadUris(uris); }
    @Override public void onOpenCapabilities() {
        if (openCenterPage != null) { openCenterPage.accept("caps", ""); return; }
        String cwd = currentEffectiveCwd();
        ThemeCompactDialog.showInfo(act, chatView.currentTheme(), NativeTheme.t("能力与工具"), NativeTheme.t("工作目录") + "：" + (cwd.isEmpty() ? "-" : cwd) + "\n\n" + NativeTheme.t("输入 / 调用技能和命令"));
    }

    private NativeWorkspaceComposerRouter.Host createRouterHost() {
        return new NativeWorkspaceComposerRouter.Host() {
            @Override public String currentSessionId() { return NativeWorkspaceController.this.currentSessionId(); }
            @Override public boolean isDestroyed() { return destroyed; }
            @Override public LiveStatusModels.ActiveRunInfo activeRunForCurrent() { return NativeWorkspaceController.this.activeRunForCurrent(); }
            @Override public LiveStatusModels.PendingPermInfo findPendingPerm(String permId) { return findPendingPermPublic(permId); }
            @Override public void onSwitchToNewChat() { NativeWorkspaceController.this.onSwitchToNewChat(); }
            @Override public void onClearCurrentChat() { NativeWorkspaceController.this.onClearCurrentChat(); }
            @Override public void tryAdoptFromSnapshot() { NativeWorkspaceController.this.tryAdoptFromSnapshot(); }
            @Override public void syncStripsAndDrawer() { NativeWorkspaceController.this.syncStripsAndDrawer(); }
            @Override public void toast(String msg) { NativeWorkspaceController.this.toast(msg); }
            @Override public void onLocalPermModeApplied(String mode) { permModeTracker.onLocalGlobalModeChanged(mode); }
            @Override public void onOpenLoginTerminal(String method) { if (openLoginTermHandler != null) openLoginTermHandler.accept(method); }
            @Override public void onSendConflictCheckTx(String sid) { actions.checkHistoryTx(sid); }
        };
    }
    private void refreshAccountProviders() {
        if (destroyed || io.isShutdown() || !enableAccountSync) return;
        long ticket = ++accountRead; Context appCtx = act.getApplicationContext(), reqCtx = appCtx != null ? appCtx : act;
        io.execute(() -> {
            SettingsProviderClient.ProvidersResult res = SettingsProviderClient.fetchProviders(reqCtx);
            if (!res.ok() || res.data() == null || res.data().activeId().isEmpty()) return;
            SettingsProviderModels.ProvidersData loaded = res.data();
            ui.post(() -> { if (!destroyed && ticket == accountRead) { accountProviders = loaded; syncDrawerAccountInfo(); } });
        });
    }
    public static String resolveDrawerAccountLabel(SettingsProviderModels.ProvidersData accountProviders, String snapshotProvider, boolean en) {
        String id = (accountProviders != null && !accountProviders.activeId().isEmpty()) ? accountProviders.activeId() : (snapshotProvider == null ? "" : snapshotProvider);
        if (id.isEmpty()) return "";
        var provider = accountProviders == null ? null : accountProviders.find(id);
        return provider == null ? id : provider.localizedLabel(en);
    }
    private void syncDrawerAccountInfo() {
        String label = resolveDrawerAccountLabel(accountProviders, snapshot.provider(), !NativeHostBridge.lang().startsWith("zh"));
        if (!label.isEmpty()) drawer.setAccountInfo(label);
    }
    private void tryAdoptFromSnapshot() {
        String curSid = currentSessionId(), tracked = chatView.controller().trackedRunId();
        LiveStatusModels.ActiveRunInfo run = snapshot.runForSession(curSid, tracked);
        if (run == null || run.sessionId().isEmpty()) return;
        if (curSid.isEmpty()) chatView.controller().adoptSessionFromSnapshot(run.sessionId());
        else if (!curSid.equals(run.sessionId()) && run.id().equals(tracked)) chatView.controller().adoptSwitchedSessionFromSnapshot(curSid, run.sessionId());
    }
    private void toast(String msg) { UiToast.show(act, chatView.currentTheme(), msg); }
}
