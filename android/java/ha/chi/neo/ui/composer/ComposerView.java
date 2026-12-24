package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;

import java.util.List;
import java.util.function.Consumer;

/**
 * P2 纯安卓原生打字输入区（0 WebView，讯飞/搜狗/外接键盘全原生零断触）：
 * - 集成权限快捷条 / #run-strip / #queue-strip / #intr-card；
 * - 集成 @ 文件与 / 斜杠命令补全浮层、附件栏、草稿 & lost 7 天留底恢复；
 * - 集成模型与思考强度选择入口、额度条、权限模式快捷标签与忙碌态「停止 / 插话⚡」。
 */
public final class ComposerView extends LinearLayout {
    private static final long DOUBLE_TAP_ABORT_GUARD_MS = 600L;

    private final Context ctx;
    private final ComposerCallbacks callbacks;
    private final DraftStore draftStore;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private NativeTheme theme;
    private NativeTheme lastTheme;

    private final View topDivider;
    private final LinearLayout innerColumn;
    private final ComposerStripsView stripsView;
    private final ComposerCompletionView completionView;
    private final ComposerQuoteBar quoteBar;
    private final ComposerAttachmentBar attachmentBar;
    private final ComposerCompletionController completionCtrl;
    private final ComposerReadOnlyHelper readOnlyHelper;
    private final ComposerPillBar pillBar;
    private final ComposerMetaBar metaBar;

    private final ComposerUploadTracker uploadTracker = new ComposerUploadTracker();
    private boolean busy, initialFocusCleared;
    private long lastSendAt, lastRunStartedAtMs, lastTurnDurationMs, fallbackElapsedMs, draftRevision;
    private int lastTurnOutputTokens, insetL, insetR, insetB;
    private String lastNonEmptyTyped = "";
    private ComposerModels.SessionModelInfo lastModelInfo = ComposerModels.SessionModelInfo.EMPTY;
    private ComposerModels.QuotaBrief lastQuotaBrief = ComposerModels.QuotaBrief.EMPTY;

    private final Runnable debouncedSave = this::persistDraftAsync;
    private final Runnable idleStatsFallback = this::applyIdleStatsFallback;

    public ComposerView(Context ctx, NativeTheme theme, ComposerCallbacks callbacks) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.callbacks = callbacks;
        this.draftStore = new DraftStore(ctx);
        setOrientation(VERTICAL);
        setClipToPadding(false);
        setClipChildren(false);

        topDivider = new View(ctx);
        addView(topDivider, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f)));

        innerColumn = new LinearLayout(ctx);
        innerColumn.setOrientation(VERTICAL);
        innerColumn.setClipToPadding(false);
        innerColumn.setClipChildren(false);
        innerColumn.setFocusable(true);
        innerColumn.setFocusableInTouchMode(true);
        innerColumn.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        innerColumn.setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(8));
        addView(innerColumn, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        stripsView = new ComposerStripsView(ctx, theme, callbacks);
        innerColumn.addView(stripsView);

        completionView = new ComposerCompletionView(ctx, theme);
        innerColumn.addView(completionView);

        quoteBar = new ComposerQuoteBar(ctx, theme, this::syncSendButtons);
        innerColumn.addView(quoteBar);

        attachmentBar = new ComposerAttachmentBar(ctx, theme, new ComposerAttachmentBar.Listener() {
            @Override public void onAttachmentsChanged() { syncSendButtons(); scheduleDraftSave(); }
            @Override public void onRestoreRecovery(String text, List<ComposerModels.AttachmentItem> atts) {
                restoreRecoveryContent(text, atts);
            }
            @Override public void onPreviewAttachment(ComposerModels.AttachmentItem att) {
                if (callbacks != null) callbacks.onPreviewAttachment(att);
            }
            @Override public boolean onLoadThumbnail(String path, int reqPx, Consumer<Bitmap> onLoaded) {
                return callbacks != null && callbacks.onLoadAttachmentThumb(path, reqPx, onLoaded);
            }
            @Override public void onRecoveryChanged(String label, boolean visible) {
                metaBar.setRecoveryLink(label, visible, () -> attachmentBar.triggerRecovery());
            }
        });
        innerColumn.addView(attachmentBar);

        readOnlyHelper = new ComposerReadOnlyHelper(ctx, theme);
        innerColumn.addView(readOnlyHelper.bannerView());

        pillBar = new ComposerPillBar(ctx, theme, new ComposerPillBar.Listener() {
            @Override public void onPlusClicked() {
                if (readOnlyHelper.blockIfLocked(ctx, ComposerView.this.theme)) return;
                ComposerPopups.showAttachMenu(
                    ctx, ComposerView.this.theme, pillBar.plusBtn(), callbacks, lastModelInfo, lastQuotaBrief,
                    ComposerView.this::insertAtTrigger, ComposerView.this::insertSlashCommand);
            }
            @Override public void onInterjectClicked() { triggerSend("inject"); }
            @Override public void onSendOrStopClicked() { ComposerView.this.onSendOrStopClicked(); }
            @Override public void onCtrlEnterPressed() { triggerSend("auto"); }
            @Override public void onUserTextEdited(String v) { handleUserTextEdited(v); }
            @Override public void onReceiveContentUris(List<Uri> uris) {
                if (readOnlyHelper.blockIfLocked(ctx, ComposerView.this.theme)) return;
                if (callbacks != null && uris != null && !uris.isEmpty()) callbacks.onReceiveContentUris(uris);
            }
        });
        innerColumn.addView(pillBar, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        completionCtrl = new ComposerCompletionController(pillBar.inputEdit(), completionView, callbacks, (next, caret) -> {
            pillBar.setInputTextAtCaret(next, caret);
            syncSendButtons();
            scheduleDraftSave();
        });

        metaBar = new ComposerMetaBar(ctx, theme, callbacks);
        LayoutParams mlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = theme.dp(5);
        innerColumn.addView(metaBar, mlp);

        applyTheme(theme);
        loadDraftForSession("");
        clearIdleFocus();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!initialFocusCleared) {
            initialFocusCleared = true;
            clearIdleFocus();
        }
    }

    public void clearIdleFocus() {
        pillBar.clearInputFocus();
        innerColumn.requestFocus();
    }

    public void applySystemInsets(int left, int right, int bottom) {
        int nl = Math.max(0, left), nr = Math.max(0, right), nb = Math.max(0, bottom);
        if (nl == insetL && nr == insetR && nb == insetB) return;
        insetL = nl; insetR = nr; insetB = nb;
        updateInnerPadding();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            if (w > 0) applyReadingPaddingForWidth(w);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    private void updateInnerPadding() { applyReadingPaddingForWidth(Math.max(0, getWidth() > 0 ? getWidth() : getMeasuredWidth())); }
    private void applyReadingPaddingForWidth(int widthPx) { ComposerLayoutHelper.applyReadingPadding(innerColumn, theme, widthPx, theme.dp(860), insetL, insetR, insetB); }
    public DraftStore draftStore() { return draftStore; }

    public void setCrossEngineReadOnly(boolean locked, String reason) {
        readOnlyHelper.apply(locked, reason, pillBar, completionCtrl, this::clearIdleFocus, theme);
        syncSendButtons();
    }
    public boolean isCrossEngineReadOnly() { return readOnlyHelper.isLocked(); }

    public void setWorkspaceDir(String dir) {
        String safe = dir == null ? "" : dir;
        completionCtrl.setWorkspaceDir(safe);
        metaBar.updateWorkspaceDir(safe);
    }
    public String currentWorkspaceDir() { return completionCtrl.workspaceDir(); }

    public void setBoundProject(String projectName, boolean hasProjectsAvailable) { metaBar.setBoundProject(projectName, hasProjectsAvailable); }
    public void setEnterKeyMode(String mode) { pillBar.setEnterKeyMode(mode); }
    public void releaseInterruptedClick(String runId) { stripsView.releaseInterruptedClick(runId); }

    public String captureOwnerToken() { return uploadTracker.captureOwnerToken(); }
    public String captureOwnerTokenFor(String sessionId) { return uploadTracker.captureOwnerTokenFor(sessionId); }
    public boolean isCurrentOwner(String ownerOrToken) { return uploadTracker.isCurrentOwner(ownerOrToken); }
    public String resolveStorageSessionId(String ownerOrToken) { return uploadTracker.resolveStorageSessionId(ownerOrToken); }

    public void switchSession(String nextSessionId) {
        String next = nextSessionId == null ? "" : nextSessionId;
        if (next.equals(uploadTracker.currentSessionId())) return;
        persistDraftNow();
        uploadTracker.switchSession(next);
        busy = false;
        lastSendAt = lastRunStartedAtMs = lastTurnDurationMs = fallbackElapsedMs = 0L;
        lastTurnOutputTokens = 0;
        lastModelInfo = ComposerModels.SessionModelInfo.EMPTY;
        completionCtrl.hide();
        completionCtrl.resetBrowseDir();
        stripsView.resetForSession();
        quoteBar.clear();
        ui.removeCallbacks(idleStatsFallback);
        metaBar.updateWorkspaceDir("");
        metaBar.setChatSessionActive(!next.isEmpty());
        metaBar.resetTurnStats();
        metaBar.updateModelAndQuota(ComposerModels.SessionModelInfo.EMPTY, null, null);
        loadDraftForSession(next);
        clearIdleFocus();
    }

    public void adoptNewSessionId(String realSessionId) {
        if (uploadTracker.adoptNewSessionId(realSessionId)) {
            draftStore.adoptNewSession(realSessionId);
            metaBar.setChatSessionActive(true);
        }
    }

    public void adoptSwitchedSession(String fromSid, String toSid) {
        String prev = (fromSid == null || fromSid.isEmpty()) ? uploadTracker.currentSessionId() : fromSid;
        if (uploadTracker.adoptSwitchedSession(prev, toSid)) {
            draftStore.adoptSwitchedSession(prev, toSid);
            metaBar.setChatSessionActive(true);
        }
    }

    public void insertAtTrigger() {
        if (readOnlyHelper.isLocked()) return;
        draftRevision++; ComposerLayoutHelper.insertAtTrigger(pillBar);
        syncSendButtons(); scheduleDraftSave(); completionCtrl.evaluate();
    }

    public String currentInputText() { return pillBar.getInputText(); }
    public long draftRevision() { return draftRevision; }
    public boolean hasInputFocus() { return pillBar.inputEdit().hasFocus(); }
    public void setQuoteText(String text, boolean focus) { if (!readOnlyHelper.isLocked()) { quoteBar.setQuote(text); if (focus) pillBar.inputEdit().requestFocus(); } }
    public void setInputText(String text, boolean focus) { draftRevision++; pillBar.setInputText(text, true, focus); syncSendButtons(); persistDraftNow(); }

    /** For local tools: preserve the current draft and attachments; never initiate a send or change focus. */
    public boolean appendToolDraft(String owner, String text) {
        if (!uploadTracker.isCurrentOwner(owner) || text == null || text.trim().isEmpty() || text.length() > 16000) return false;
        String old = pillBar.getInputText();
        String next = old.isEmpty() ? text : old + "\n\n" + text;
        if (next.length() > 100000) return false;
        setInputText(next, false);
        return true;
    }

    public void appendAwayDraftText(String ownerOrToken, String text) {
        if (text == null || text.trim().isEmpty()) return;
        ComposerUploadTracker.OwnerResolution r = uploadTracker.resolve(ownerOrToken);
        if (r.matchesCurrent()) {
            String old = pillBar.getInputText();
            setInputText(old.isEmpty() ? text : (old + (old.endsWith(" ") ? "" : " ") + text), true);
            return;
        }
        draftStore.putAway(r.storageSessionId(), text, List.of());
    }

    public void insertSlashCommand(String cmd) {
        if (readOnlyHelper.isLocked() || cmd == null || cmd.isEmpty()) return;
        draftRevision++; pillBar.setInputText(ComposerLayoutHelper.buildSlashCommandText(pillBar.getInputText(), cmd), true, true);
        syncSendButtons(); scheduleDraftSave();
    }

    public boolean addAttachment(String ownerOrToken, ComposerModels.AttachmentItem item) {
        if (readOnlyHelper.isLocked() || item == null || item.path().isEmpty()) return false;
        ComposerUploadTracker.OwnerResolution r = uploadTracker.resolve(ownerOrToken);
        if (!r.matchesCurrent()) {
            draftStore.putAway(r.storageSessionId(), "", List.of(item));
            UiToast.show(ctx, theme, NativeTheme.t("附件已放入原会话草稿"));
            return false;
        }
        if (attachmentBar.addItem(item)) { syncSendButtons(); scheduleDraftSave(); return true; }
        return false;
    }

    public void setUploadingCount(int count) { setUploadingCount(uploadTracker.captureOwnerToken(), count); }
    public void setUploadingCount(String ownerOrToken, int count) { uploadTracker.setUploadingCount(ownerOrToken, count); }
    public void adjustUploadingCount(String ownerOrToken, int delta) { uploadTracker.adjustUploadingCount(ownerOrToken, delta); }

    public void restoreFailedSend(String ownerOrToken, String typed, List<ComposerModels.AttachmentItem> atts, boolean unconfirmed) {
        boolean empty = pillBar.getInputText().trim().isEmpty() && attachmentBar.isEmpty();
        ComposerLayoutHelper.RestoreOutcome outcome = ComposerLayoutHelper.restoreFailedSend(
            draftStore, uploadTracker.resolve(ownerOrToken), empty,
            (t, list) -> {
                pillBar.setInputText(t, true, false);
                for (ComposerModels.AttachmentItem a : list) attachmentBar.addItem(a);
            },
            (t, list) -> attachmentBar.offerRecovery(
                NativeTheme.t(unconfirmed ? "找回未确认消息" : "找回刚才的草稿"), t, list),
            typed, atts);
        if (outcome == ComposerLayoutHelper.RestoreOutcome.RESTORED_IN_PLACE) {
            syncSendButtons();
            persistDraftNow();
        }
    }

    public void updateLiveStatus(boolean isBusy, boolean sealed, List<LiveStatusModels.PendingPermInfo> perms, List<LiveStatusModels.TaskItem> tasks, List<LiveStatusModels.BgTaskInfo> bgList, List<LiveStatusModels.QueueEntry> queue, LiveStatusModels.InterruptedRun intr) {
        updateLiveStatus(isBusy, sealed, perms, tasks, bgList, queue, intr, 0L);
    }

    public void updateLiveStatus(
        boolean isBusy, boolean sealed, List<LiveStatusModels.PendingPermInfo> perms,
        List<LiveStatusModels.TaskItem> tasks, List<LiveStatusModels.BgTaskInfo> bgList,
        List<LiveStatusModels.QueueEntry> queue, LiveStatusModels.InterruptedRun intr, long runStartedAtMs
    ) {
        boolean wasBusy = this.busy;
        this.busy = isBusy;
        if (isBusy) {
            ui.removeCallbacks(idleStatsFallback); fallbackElapsedMs = 0L;
            if (!wasBusy) { lastTurnDurationMs = 0L; lastTurnOutputTokens = 0; metaBar.setTurnStats(0L, 0); }
            if (runStartedAtMs > 0L) lastRunStartedAtMs = runStartedAtMs;
            else if (lastRunStartedAtMs <= 0L) lastRunStartedAtMs = System.currentTimeMillis();
        } else {
            if (wasBusy && lastTurnDurationMs <= 0L && lastRunStartedAtMs > 0L) {
                long elapsed = Math.max(0L, System.currentTimeMillis() - lastRunStartedAtMs);
                if (lastTurnOutputTokens > 0) { lastTurnDurationMs = elapsed; metaBar.setTurnStats(elapsed, lastTurnOutputTokens); }
                else { fallbackElapsedMs = elapsed; ui.removeCallbacks(idleStatsFallback); ui.postDelayed(idleStatsFallback, 350L); }
            }
            lastRunStartedAtMs = 0L;
        }
        syncSendButtons();
        stripsView.updateState(perms, tasks, bgList, queue, intr, isBusy, sealed);
        metaBar.setChatSessionActive(!uploadTracker.currentSessionId().isEmpty() || isBusy);
        metaBar.updateRunTimer(isBusy, lastRunStartedAtMs);
    }

    public void setTurnStats(long durationMs, int outputTokens) {
        long dur = Math.max(0L, durationMs);
        int out = Math.max(0, outputTokens);
        if (dur > 0L || out > 0) { ui.removeCallbacks(idleStatsFallback); fallbackElapsedMs = 0L; }
        if (dur > 0L || !busy) this.lastTurnDurationMs = dur;
        this.lastTurnOutputTokens = out;
        metaBar.setTurnStats(this.lastTurnDurationMs, this.lastTurnOutputTokens);
    }

    private void applyIdleStatsFallback() {
        if (!busy && lastTurnDurationMs <= 0L && fallbackElapsedMs > 0L) {
            lastTurnDurationMs = fallbackElapsedMs; metaBar.setTurnStats(lastTurnDurationMs, lastTurnOutputTokens);
        }
    }

    public void updateModelAndQuota(ComposerModels.SessionModelInfo info, ComposerModels.QuotaBrief quota) { updateModelAndQuota(info, quota, null); }

    public void updateModelAndQuota(ComposerModels.SessionModelInfo info, ComposerModels.QuotaBrief quota, String fallbackModel) {
        if (info != null) this.lastModelInfo = info;
        if (quota != null) this.lastQuotaBrief = quota;
        metaBar.updateModelAndQuota(info, quota, fallbackModel);
    }

    public void updatePermMode(String mode) { metaBar.updatePermMode(mode); }
    public void updatePermMode(String mode, boolean noGuard) { metaBar.updatePermMode(mode, noGuard); }
    public boolean hasOverlaysOpen() { return completionCtrl.isOpen(); }
    public boolean dismissOverlaysIfOpen() {
        ComposerAttachMenuHelper.cancelPendingPopupShow();
        return completionCtrl.dismissIfOpen();
    }

    public void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == lastTheme) return;
        this.theme = nextTheme; this.lastTheme = nextTheme;
        setBackgroundColor(theme.bg);
        boolean showTopBorder = theme.tokens.rules.showComposerTopBorder();
        ComposerLayoutHelper.applyTopDivider(topDivider, theme, showTopBorder);
        if (getWidth() > 0) updateInnerPadding();
        stripsView.setTheme(theme);
        completionView.applyTheme(theme);
        quoteBar.applyTheme(theme);
        attachmentBar.applyTheme(theme);
        readOnlyHelper.applyTheme(theme);
        pillBar.applyTheme(theme);
        metaBar.applyTheme(theme);
        syncSendButtons();
    }

    public void destroy() {
        ComposerAttachMenuHelper.cancelPendingPopupShow();
        persistDraftNow();
        stripsView.destroy();
        attachmentBar.destroy();
        metaBar.destroy();
        ui.removeCallbacksAndMessages(null);
    }

    private void handleUserTextEdited(String v) {
        draftRevision++; lastNonEmptyTyped = ComposerLayoutHelper.trackUserEdit(attachmentBar, v, lastNonEmptyTyped);
        syncSendButtons(); scheduleDraftSave(); completionCtrl.evaluate(v);
    }

    private void onSendOrStopClicked() {
        if (readOnlyHelper.blockIfLocked(ctx, theme)) return;
        if (hasDraft() || !busy) { triggerSend("auto"); return; }
        if (System.currentTimeMillis() - lastSendAt < DOUBLE_TAP_ABORT_GUARD_MS) return;
        if (callbacks != null) callbacks.onAbortRun();
    }

    private void triggerSend(String mode) {
        if (readOnlyHelper.blockIfLocked(ctx, theme)) return;
        ComposerUploadTracker.SendSnapshot snap = uploadTracker.captureSendSnapshot(
            quoteBar.composeSendText(pillBar.getInputText()), attachmentBar.snapshot(), mode);
        ComposerLayoutHelper.commitSend(
            draftStore, uploadTracker, snap,
            () -> {
                draftRevision++; lastSendAt = System.currentTimeMillis(); lastNonEmptyTyped = "";
                attachmentBar.hideRecovery(); completionCtrl.hide(); quoteBar.clear();
                pillBar.setInputText("", false, false); attachmentBar.clearItems(); syncSendButtons();
            },
            prep -> {
                if (callbacks != null) callbacks.onSendMessage(snap.typed(), snap.attachments(), prep.idem(), snap.mode());
            },
            uploading -> UiToast.show(ctx, NativeTheme.f("还有 {0} 个附件正在上传，请稍候…", uploading)));
    }

    private void loadDraftForSession(String sid) {
        draftRevision++; lastNonEmptyTyped = ComposerLayoutHelper.loadDraftForSession(draftStore, pillBar, attachmentBar, sid);
        syncSendButtons();
    }

    private void restoreRecoveryContent(String text, List<ComposerModels.AttachmentItem> atts) {
        draftRevision++; ComposerLayoutHelper.restoreRecoveryContent(pillBar, attachmentBar, text, atts);
        syncSendButtons(); persistDraftNow();
    }

    private void syncSendButtons() {
        pillBar.syncSendButtons(busy, hasDraft());
        if (readOnlyHelper.isLocked()) readOnlyHelper.enforceDisabled(pillBar);
    }
    private boolean hasDraft() { return pillBar.hasDraft(!attachmentBar.isEmpty() || !quoteBar.isEmpty()); }
    private void scheduleDraftSave() { ui.removeCallbacks(debouncedSave); ui.postDelayed(debouncedSave, 400L); }
    private void persistDraftAsync() { draftStore.saveDraftAsync(uploadTracker.currentSessionId(), pillBar.getInputText(), attachmentBar.snapshot()); }
    private void persistDraftNow() {
        ui.removeCallbacks(debouncedSave);
        draftStore.saveDraft(uploadTracker.currentSessionId(), pillBar.getInputText(), attachmentBar.snapshot());
    }
}
