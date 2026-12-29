package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.os.Handler;
import ha.chi.neo.ui.theme.UiToast;

import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.WorkspaceDirPolicy;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.ParallelNet;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** 会话模型、权限模式、额度、上下文上限与项目/cwd 绑定单源协调器（≤ 450 行）。 */
public final class NativeSessionMetaSync {
    public record ResendResult(
        boolean restoreProject, String projectId, String projectPath, String projectName,
        boolean restorePin, Map<String, String> pin, boolean showTextCutNotice
    ) {
        static final ResendResult NONE = new ResendResult(false, "", "", "", false, Map.of(), false);
    }
    public static ResendResult planInterruptedResend(String curSid, LiveStatusModels.InterruptedRun run,
            List<NativeDrawerClient.ProjectItem> projects, boolean hasText) {
        InterruptedResendHelper.ResendPlan p = InterruptedResendHelper.plan(curSid, run, projects, hasText);
        if (p == InterruptedResendHelper.ResendPlan.NONE) return ResendResult.NONE;
        return new ResendResult(p.restoreProject(), p.projectId(), p.projectPath(), p.projectName(),
            p.restorePin(), p.pin(), p.showTextCutNotice());
    }
    interface Host {
        boolean isDestroyed();
        String currentSessionId();
        void applyGlobalPermissionMode(String mode);
        default boolean isSessionRunning(String sessionId) { return false; }
        default void onRefreshDrawerSessions() {}
        default void onProjectProjectionChanged(WorkspaceProjectBinding.Projection projection) {}
    }

    private final Activity act;
    private final Handler ui;
    private final ExecutorService io;
    private final NativeChatView chatView;
    private final ComposerView composer;
    private final Host host;
    private final WorkspaceProjectBinding projectBinding = new WorkspaceProjectBinding();
    private final WorkspaceProjectPicker projectPicker;

    private static final long[] QUOTA_RETRY_DELAYS_MS = { 4500L, 10000L };
    private static final long RESUME_QUOTA_THROTTLE_MS = 5000L;
    private static final long SSE_QUOTA_DEBOUNCE_MS = 800L;
    private static final int QUOTA_REFRESH_TIMEOUT_MS = 25_000;

    private ComposerModels.SessionModelInfo modelInfo = ComposerModels.SessionModelInfo.EMPTY;
    private ComposerModels.QuotaBrief quotaBrief = ComposerModels.QuotaBrief.EMPTY;
    private Map<String, Object> pendingNewPin;
    private String lastModelSyncSid;
    private long lastModelSyncGen = -1L, modelRead, quotaRead;
    private String lastModel = "";
    private String serverModel = "";
    private String serverProvider = "";
    private String lastLoginBody = "";
    private String qbWarnPref = "", qbWarnedPref = "";
    private int quotaRetryAttempt;
    private long lastQuotaFetchAtMs;
    private final Runnable quotaRetryTask;
    private final Runnable quotaDebounceTask;

    NativeSessionMetaSync(Activity act, Handler ui, ExecutorService io, NativeChatView chatView, ComposerView composer, Host host) {
        this.act = act; this.ui = ui; this.io = io; this.chatView = chatView; this.composer = composer; this.host = host;
        this.quotaRetryTask = () -> { if (!this.host.isDestroyed()) fetchQuotaAsync(false, false); };
        this.quotaDebounceTask = () -> { if (!this.host.isDestroyed()) fetchQuotaAsync(false, false); };
        this.projectPicker = new WorkspaceProjectPicker(act, ui, io, chatView, projectBinding, new WorkspaceProjectPicker.Host() {
            @Override public boolean isDestroyed() { return host.isDestroyed(); }
            @Override public boolean isSessionRunning(String sid) { return host.isSessionRunning(sid); }
            @Override public void onProjectsSnapshotLoaded(List<NativeDrawerClient.ProjectItem> p, String ws) { applyProjectsSnapshot(p, ws); }
            @Override public void onMoveResolved(String sid, String cwd) { handleMoveSignal(sid, cwd, true); }
        });
    }

    ComposerModels.SessionModelInfo modelInfo() { return modelInfo; }
    ComposerModels.QuotaBrief quotaBrief() { return quotaBrief; }

    void setServerModel(String model, String provider) {
        String nextM = model == null ? "" : model.trim();
        String nextP = provider == null ? "" : provider.trim();
        if (nextM.equals(serverModel) && nextP.equals(serverProvider)) return;
        serverModel = nextM;
        serverProvider = nextP;
        lastModel = resolvedActiveModel(modelInfo);
        composer.updateModelAndQuota(modelInfo, quotaBrief, applicableServerModel(modelInfo));
        reparseQuotaForCurrentModel();
    }

    private String applicableServerModel(ComposerModels.SessionModelInfo info) {
        if (serverModel.isEmpty()) return "";
        if (info == null || info.provider().isEmpty() || serverProvider.isEmpty()
            || info.provider().equals(serverProvider)) {
            return serverModel;
        }
        return "";
    }

    private String resolvedActiveModel(ComposerModels.SessionModelInfo info) {
        if (info == null) return serverModel;
        String eff = info.effectiveModelName(applicableServerModel(info));
        return "默认".equals(eff) ? "" : eff;
    }

    void destroy() {
        projectPicker.dismiss();
        ui.removeCallbacks(quotaRetryTask);
        ui.removeCallbacks(quotaDebounceTask);
    }

    private void reparseQuotaForCurrentModel() {
        if (lastLoginBody.isEmpty()) return;
        try {
            ComposerModels.QuotaBrief qb = ComposerCodec.parseLoginQuota(lastLoginBody, lastModel);
            if (qb.hasData()) {
                quotaBrief = qb;
                composer.updateModelAndQuota(modelInfo, quotaBrief, applicableServerModel(modelInfo));
                chatView.refreshContextBar();
            }
        } catch (Exception ignored) { /* 保留已有额度 */ }
    }

    void setQbWarnPref(String v) { qbWarnPref = v == null ? "" : v; }
    void setQbWarnedPref(String v) { qbWarnedPref = v == null ? "" : v; }
    void clearPendingNewPin() { pendingNewPin = null; }

    WorkspaceProjectBinding projectBinding() { return projectBinding; }
    void setDraftProject(String id, String path, String name) { projectBinding.setDraftProject(id, path, name); notifyProjectionChanged(); }
    WorkspaceProjectBinding.Projection currentProjection() {
        ChatState snap = chatView.controller().store().getState();
        return projectBinding.computeProjection(snap.sessionId(), snap.cwd());
    }
    String currentEffectiveCwd() {
        ChatState snap = chatView.controller().store().getState();
        return projectBinding.effectiveSessionCwd(snap.sessionId(), snap.cwd());
    }
    String pendingProjectIdForSend(String ownerSid) { return projectBinding.pendingProjectIdForSend(ownerSid); }

    void handleSessionsMoved(NativeStreamEvent.SessionsChanged sc) {
        if (sc == null || !"move".equals(sc.op())) return;
        for (String sid : sc.ids()) {
            if (sid != null && !sid.isEmpty()) handleMoveSignal(sid, sc.cwd(), !sc.cwd().isEmpty());
        }
    }

    boolean handleSurfaceMovedApi(String apiPath) {
        String sid = WorkspaceDirPolicy.parseMovedSessionIdFromApiPath(apiPath);
        if (sid.isEmpty()) return false;
        handleMoveSignal(sid, "", false);
        return true;
    }

    void handleMoveSignal(String movedSid, String nextCwd, boolean explicitCwdKnown) {
        if (host.isDestroyed()) return;
        ChatState snap = chatView.controller().store().getState();
        WorkspaceProjectBinding.MoveDecision dec = projectBinding.reconcileMove(
            movedSid, nextCwd, explicitCwdKnown, snap.sessionId(), snap.cwd());
        switch (dec.action()) {
            case IGNORE -> { /* 重复或已过期移动信号，忽略 */ }
            case COMMIT_DRAFT -> { host.onProjectProjectionChanged(dec.projection()); refreshSessionModel(true); }
            case COMMIT_ACTIVE -> {
                host.onProjectProjectionChanged(dec.projection());
                if (!dec.effectiveCwd().equals(snap.cwd())) chatView.controller().updateSessionCwd(dec.sid(), dec.effectiveCwd());
                refreshSessionModel(true); host.onRefreshDrawerSessions(); refreshProjectsAsync();
            }
            case REFRESH_ACTIVE -> {
                host.onRefreshDrawerSessions();
                chatView.controller().refreshMovedSession(dec.sid(), c -> handleMoveSignal(dec.sid(), c, true));
            }
            case INVALIDATE_BACKGROUND -> {
                chatView.controller().invalidateCachedSession(dec.sid());
                host.onRefreshDrawerSessions(); refreshProjectsAsync();
            }
        }
    }

    private void notifyProjectionChanged() { if (!host.isDestroyed()) host.onProjectProjectionChanged(currentProjection()); }

    Map<String, Object> pendingNewPinForSend(String ownerSid) {
        if (ownerSid != null && !ownerSid.isEmpty()) return null;
        return pendingNewPin == null ? null : new LinkedHashMap<>(pendingNewPin);
    }

    private boolean submitIo(Runnable task) {
        if (host.isDestroyed() || io.isShutdown()) return false;
        try { io.execute(task); return true; }
        catch (RejectedExecutionException ignored) { /* 销毁阶段忽略提交 */ return false; }
    }

    void refreshSessionModel() {
        refreshSessionModel(false);
    }

    void refreshSessionModel(boolean force) {
        Store<ChatState> store = chatView.controller().store();
        ChatState snap = store.getState();
        final String sid = snap.sessionId();
        final long capturedGen = snap.viewGen();
        if (!force && capturedGen == lastModelSyncGen && sid.equals(lastModelSyncSid)) {
            return;
        }
        lastModelSyncSid = sid;
        lastModelSyncGen = capturedGen;
        final long ticket = ++modelRead;
        final Map<String, Object> pin = pendingNewPinForSend(sid);
        final String pProj = pendingProjectIdForSend(sid);
        final String pProv = pin != null && pin.get("provider") instanceof String s ? s : null;
        final String pMod = pin != null && pin.get("model") instanceof String s ? s : null;
        final String pEff = pin != null && pin.get("effort") instanceof String s ? s : null;
        if (!submitIo(() -> {
            var pair = ParallelNet.pair(
                () -> NativeActionClient.fetchSessionModel(act, sid, pProv, pMod, pEff), () -> ComposerModels.SessionModelInfo.EMPTY,
                () -> NativeActionClient.fetchModelsCatalog(act, sid, null, pin, pProj), () -> null);
            ComposerModels.SessionModelInfo info = pair.first();
            ComposerModels.ModelsCatalog cat = pair.second();
            ui.post(() -> {
                ChatState current = store.getState();
                if (host.isDestroyed() || ticket != modelRead || current.viewGen() != capturedGen
                        || !sid.equals(current.sessionId())) return;
                if (info.provider().isEmpty()) {
                    lastModelSyncGen = -1L; // Keep the last result; a failed read is not a model change.
                    return;
                }
                acceptModel(info);
                if (cat != null && cat.provider().equals(info.provider())) {
                    store.dispatch(s -> s.viewGen() == capturedGen && sid.equals(s.sessionId())
                        ? s.withContextUsage(s.contextUsage().withModelLimits(cat.contextWindow(), cat.compactLine()))
                        : s);
                }
            });
        })) lastModelSyncGen = -1L;
    }

    private void acceptModel(ComposerModels.SessionModelInfo info) {
        boolean providerChanged = !info.provider().equals(modelInfo.provider());
        modelInfo = info;
        lastModel = resolvedActiveModel(info);
        if (providerChanged) {
            lastLoginBody = "";
            quotaBrief = ComposerModels.QuotaBrief.EMPTY;
            refreshQuota(false);
        } else reparseQuotaForCurrentModel();
        composer.updateModelAndQuota(modelInfo, quotaBrief, applicableServerModel(modelInfo));
        if (providerChanged) chatView.refreshContextBar();
    }

    void refreshPermModeAndQuota() {
        submitIo(() -> {
            String mode = NativeActionClient.fetchCurrentPermissionMode(act);
            ui.post(() -> { if (!host.isDestroyed() && !mode.isEmpty()) host.applyGlobalPermissionMode(mode); });
        });
        refreshQuota(false);
    }

    void refreshQuota(boolean forceRefresh) {
        ui.removeCallbacks(quotaRetryTask);
        ui.removeCallbacks(quotaDebounceTask);
        quotaRetryAttempt = 0;
        fetchQuotaAsync(forceRefresh, false);
    }

    void refreshQuotaOnly() {
        ui.removeCallbacks(quotaRetryTask);
        ui.removeCallbacks(quotaDebounceTask);
        quotaRetryAttempt = 0;
        fetchQuotaAsync(true, true);
    }

    void refreshQuotaOnResume() {
        long now = System.currentTimeMillis();
        if (quotaBrief.hasData() && now - lastQuotaFetchAtMs < RESUME_QUOTA_THROTTLE_MS) return;
        refreshQuota(false);
    }

    void scheduleQuotaRefresh() {
        ui.removeCallbacks(quotaDebounceTask);
        ui.postDelayed(quotaDebounceTask, SSE_QUOTA_DEBOUNCE_MS);
    }

    private void fetchQuotaAsync(boolean forceRefresh, boolean quotaOnly) {
        final long ticket = ++quotaRead;
        final String provId = modelInfo.provider();
        final String curModel = !lastModel.isEmpty() ? lastModel : modelInfo.model();
        final boolean hadSubQuota = quotaBrief.hasData() && !quotaBrief.buckets().isEmpty();
        final String loginPath = forceRefresh
            ? (quotaOnly ? "/api/login/status?refresh=quota" : "/api/login/status?refresh=1")
            : "/api/login/status";
        submitIo(() -> {
            String loginBody = "";
            ComposerModels.QuotaBrief qb = ComposerModels.QuotaBrief.EMPTY;
            DevBridgeClient.FetchResult loginRes = forceRefresh
                ? DevBridgeClient.getJsonWithAutoRefresh(act, loginPath, QUOTA_REFRESH_TIMEOUT_MS)
                : DevBridgeClient.getJsonWithAutoRefresh(act, loginPath);
            boolean loginParsed = false;
            if (loginRes.ok()) {
                loginBody = loginRes.body() == null ? "" : loginRes.body();
                try {
                    if (MiniJson.parse(loginBody) instanceof Map<?, ?>) {
                        loginParsed = true;
                        qb = ComposerCodec.parseLoginQuota(loginBody, curModel);
                    }
                } catch (Exception ignored) { /* 解析失败不视为明确未登录 */ }
            }
            // 已有订阅额度时若强刷/探活失败或 200 畸形体，绝不拿 /api/billing 本地账本盖掉订阅额度
            if (shouldFallbackToBilling(loginRes.ok(), loginParsed, qb.hasData(), hadSubQuota)
                && (loginRes.ok() || !hadSubQuota)) {
                qb = NativeActionClient.fetchQuotaBrief(act, provId);
            }
            final String fLogin = loginParsed ? loginBody : "";
            final boolean fOk = loginRes.ok() && loginParsed;
            final ComposerModels.QuotaBrief fQb = qb;
            ui.post(() -> {
                if (host.isDestroyed() || ticket != quotaRead || !provId.equals(modelInfo.provider())) return;
                lastQuotaFetchAtMs = System.currentTimeMillis();
                if (!fOk && quotaBrief.hasData() && (!fQb.hasData() || !quotaBrief.buckets().isEmpty())) {
                    if (forceRefresh) toast(UiCopy.refresh() + " " + UiCopy.failed());
                    NativeDetailDialogs.updateOpenQuotaPopover(
                        chatView.currentTheme(), chatView.controller().store().getState().contextUsage(), quotaBrief);
                    return;
                }
                if (!fLogin.isEmpty()) lastLoginBody = fLogin;
                quotaBrief = fQb;
                String latestModel = !lastModel.isEmpty() ? lastModel : resolvedActiveModel(modelInfo);
                if (!fLogin.isEmpty() && !latestModel.equals(curModel)) reparseQuotaForCurrentModel();
                composer.updateModelAndQuota(modelInfo, quotaBrief, applicableServerModel(modelInfo));
                chatView.refreshContextBar();
                evaluateQuotaWarnings();
                if (!quotaBrief.hasData() && quotaRetryAttempt < QUOTA_RETRY_DELAYS_MS.length) {
                    long delayMs = QUOTA_RETRY_DELAYS_MS[quotaRetryAttempt++];
                    ui.removeCallbacks(quotaRetryTask);
                    ui.postDelayed(quotaRetryTask, delayMs);
                }
            });
        });
    }

    public static boolean shouldFallbackToBilling(boolean transportOk, boolean parseOk, boolean hasLoginQuota, boolean hadSubQuota) {
        if (hasLoginQuota) return false;
        return !hadSubQuota || (transportOk && parseOk);
    }

    void onLoadModelsCatalog(String browseProvider, Consumer<ComposerModels.ModelsCatalog> onLoaded) {
        String sid = host.currentSessionId();
        Map<String, Object> pin = pendingNewPinForSend(sid);
        String pProj = pendingProjectIdForSend(sid);
        submitIo(() -> {
            ComposerModels.ModelsCatalog cat = NativeActionClient.fetchModelsCatalog(act, sid, browseProvider, pin, pProj);
            ui.post(() -> {
                if (!host.isDestroyed() && onLoaded != null) onLoaded.accept(cat);
            });
        });
    }

    void onSelectSessionModel(String provider, String model, String effort, boolean reset) {
        String sid = host.currentSessionId();
        if (sid.isEmpty()) {
            if (reset) pendingNewPin = null;
            else {
                Map<String, Object> next = pendingNewPin == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(pendingNewPin);
                if (provider != null && !provider.isEmpty()) next.put("provider", provider);
                if (model != null) next.put("model", model);
                if (effort != null) next.put("effort", effort);
                pendingNewPin = next;
            }
            refreshSessionModel(true);
            return;
        }
        long capturedGen = chatView.controller().store().getState().viewGen();
        Map<String, Object> patch = new LinkedHashMap<>();
        if (provider != null && !provider.isEmpty()) patch.put("provider", provider);
        if (model != null) patch.put("model", model);
        if (effort != null) patch.put("effort", effort);
        submitIo(() -> {
            ComposerModels.SessionModelInfo updated = NativeActionClient.setSessionModel(act, sid, patch, reset);
            ui.post(() -> {
                if (host.isDestroyed()) return;
                if (updated != null) {
                    if (sid.equals(host.currentSessionId()) && capturedGen == chatView.controller().store().getState().viewGen()
                            && !updated.provider().isEmpty()) {
                        acceptModel(updated);
                    }
                    toast(NativeTheme.t("已更新模型配置"));
                    refreshSessionModel(true);
                } else {
                    toast(NativeTheme.t("切换模型失败"));
                }
            });
        });
    }

    void onOpenQuotaHint() {
        NativeDetailDialogs.showContextUsagePopover(chatView.quotaPopoverAnchor(), chatView.currentTheme(),
            chatView.controller().store().getState().contextUsage(), quotaBrief, this::refreshQuotaOnly, this::onOpenUsageDetail);
    }
    void onOpenUsageDetail() { NativeDetailDialogs.showContextUsageDialog(act, chatView.currentTheme(), chatView.controller().store().getState().contextUsage(), quotaBrief); }
    private void toast(String msg) { UiToast.show(act, msg); }
    private void evaluateQuotaWarnings() {
        QuotaPopoverHelper.QuotaWarnResult res = QuotaPopoverHelper.evaluateQuotaWarnings(qbWarnPref, qbWarnedPref, quotaBrief);
        if (!res.updatedWarnedJson().equals(qbWarnedPref)) { qbWarnedPref = res.updatedWarnedJson(); UiPrefsStore.putString(act, "cc.qbWarned", qbWarnedPref); }
        if (!res.message().isEmpty()) UiToast.showLong(act, res.message());
    }
    void setDefaultWorkspace(String ws) { projectBinding.setDefaultWorkspace(ws); notifyProjectionChanged(); }
    void applyProjectsSnapshot(List<NativeDrawerClient.ProjectItem> projects, String workspace) {
        projectBinding.applyProjectsSnapshot(projects, workspace);
        notifyProjectionChanged();
    }
    void refreshProjectsAsync() { projectPicker.refreshProjectsAsync(); }
    void onProjectClick(boolean sessionRunning) { projectPicker.openForCurrentSession(host.currentSessionId(), sessionRunning); }
    void onMoveSessionToProject(SessionSummary summary) { projectPicker.openForDrawerSession(summary); }

    void applyInterruptedResend(LiveStatusModels.InterruptedRun run) {
        if (run == null) return;
        ResendResult res = planInterruptedResend(host.currentSessionId(), run, projectBinding.cachedProjects(), !run.text().isEmpty());
        if (res.restoreProject()) {
            setDraftProject(res.projectId(), res.projectPath(), res.projectName());
            if (res.projectPath().isEmpty()) refreshProjectsAsync();
        }
        if (res.restorePin()) { pendingNewPin = new LinkedHashMap<>(res.pin()); refreshSessionModel(true); }
        if (res.showTextCutNotice()) toast(NativeTheme.t("原消息太长，只恢复了前 6.5 万字"));
    }
}
