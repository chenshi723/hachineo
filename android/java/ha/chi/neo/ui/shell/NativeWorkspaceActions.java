package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.SettingsProviderClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PermCardStateHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * 封装附件选择/拍照上传与聊天块交互动作（权限决议、步骤详情、子代理过程懒拉取），消息操作委托 NativeWorkspaceSessionOps。
 */
final class NativeWorkspaceActions {
    static final int REQ_NATIVE_PICK = 21;
    static final int REQ_NATIVE_CAM = 22;

    private final Activity act;
    private final Handler ui;
    private final ExecutorService io;
    private final NativeChatView chatView;
    private final ComposerView composer;
    private final NativeWorkspaceSessionOps sessionOps;

    private File pendingCamFile;
    private String pendingAttachOwner = "";
    private final Set<String> sensitiveBlocks = new HashSet<>();
    private boolean destroyed;

    NativeWorkspaceActions(
        Activity act,
        Handler ui,
        ExecutorService io,
        NativeChatView chatView,
        ComposerView composer,
        Runnable onBookmarksMutated,
        Consumer<SessionSummary> onOpenSession
    ) {
        this.act = act;
        this.ui = ui;
        this.io = io;
        this.chatView = chatView;
        this.composer = composer;
        this.sessionOps = new NativeWorkspaceSessionOps(
            act, ui, io, chatView, composer, onBookmarksMutated);
        NativeChatRecoveryHelper.attach(act, ui, io, chatView, new NativeChatRecoveryHelper.RecoveryTarget() {
            @Override public String currentSessionId() { return chatView.controller().store().getState().sessionId(); }
            @Override public String trackedRunId() { return chatView.controller().trackedRunId(); }
            @Override public String currentCwd() { return chatView.controller().store().getState().cwd(); }
            @Override public NativeTheme currentTheme() { return chatView.currentTheme(); }
            @Override public void addBannerView(android.view.View banner, android.widget.FrameLayout.LayoutParams lp) { chatView.addView(banner, lp); }
            @Override public void reloadCurrent() { chatView.controller().reloadCurrent(); }
        }, onOpenSession);
    }

    void cancelPendingAgentDialog() {}

    void destroy() {
        destroyed = true;
        NativeChatRecoveryHelper.detach(act, chatView);
        CodexShellGuard.releaseAllSensitiveBlocks(act, sensitiveBlocks);
        cancelPendingAgentDialog();
    }

    void releaseSensitiveBlocks() {
        CodexShellGuard.clearSensitiveBlocks(act, sensitiveBlocks);
    }

    void checkHistoryTx(String sessionId) {
        if (!destroyed) sessionOps.checkHistoryTx(sessionId);
    }

    void queuePromote(String queueId) {
        if (destroyed || io.isShutdown()) return;
        try {
            io.execute(() -> {
                NativeActionClient.SimpleResult r = NativeActionClient.queuePromote(act, queueId);
                if (!r.ok()) ui.post(() -> { if (!destroyed) toast(NativeTheme.f("立即发送失败：{0}", r.message())); });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁阶段忽略提交 */ }
    }

    void queueRemove(String queueId) {
        if (destroyed || io.isShutdown()) return;
        try {
            io.execute(() -> {
                NativeActionClient.SimpleResult r = NativeActionClient.queueRemove(act, queueId);
                if (!r.ok()) ui.post(() -> { if (!destroyed) toast(NativeTheme.f("撤销失败：{0}", r.message())); });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁阶段忽略提交 */ }
    }

    void queueClear(List<String> queueIds) {
        if (destroyed || io.isShutdown()) return;
        try {
            io.execute(() -> {
                NativeActionClient.SimpleResult r = NativeActionClient.queueClear(act, queueIds);
                if (!r.ok()) ui.post(() -> { if (!destroyed) toast(NativeTheme.f("清空队列失败：{0}", r.message())); });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁阶段忽略提交 */ }
    }

    void cleanupClearedSession(String oldSid, String abortRunId, List<String> queueIds, Runnable onRefreshed) {
        if (destroyed || io.isShutdown()) return;
        if (oldSid.isEmpty() && abortRunId.isEmpty() && queueIds.isEmpty()) return;
        try {
            io.execute(() -> {
                if (!queueIds.isEmpty()) NativeActionClient.queueClear(act, queueIds);
                if (!abortRunId.isEmpty()) NativeActionClient.abortRun(act, abortRunId);
                if (oldSid.isEmpty()) return;
                NativeWorkspaceSessionOps.trashWithBusyBackoff(() -> NativeDrawerClient.trashSession(act, oldSid), () -> destroyed);
                ui.post(() -> { if (!destroyed && onRefreshed != null) onRefreshed.run(); });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁阶段忽略提交 */ }
    }

    void dismissInterrupted(String id) {
        if (destroyed || io.isShutdown()) { composer.releaseInterruptedClick(id); return; }
        try {
            io.execute(() -> {
                if (!NativeActionClient.dismissInterrupted(act, id).ok()) {
                    ui.post(() -> { if (!destroyed) composer.releaseInterruptedClick(id); });
                }
            });
        } catch (RejectedExecutionException ignored) { composer.releaseInterruptedClick(id); /* 销毁阶段忽略 */ }
    }

    void fetchAccountProviders(Consumer<SettingsProviderModels.ProvidersData> onLoaded) {
        if (destroyed || io.isShutdown()) return;
        android.content.Context appCtx = act.getApplicationContext();
        android.content.Context reqCtx = appCtx != null ? appCtx : act;
        try {
            io.execute(() -> {
                SettingsProviderClient.ProvidersResult res = SettingsProviderClient.fetchProviders(reqCtx);
                if (!res.ok() || res.data() == null || res.data().activeId().isEmpty()) return;
                SettingsProviderModels.ProvidersData loaded = res.data();
                ui.post(() -> { if (!destroyed && onLoaded != null) onLoaded.accept(loaded); });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁阶段忽略 */ }
    }

    void previewAttachment(ComposerModels.AttachmentItem att, Consumer<String> openPathHandler) {
        if (att == null || att.path().isEmpty()) {
            toast(att != null && !att.name().isEmpty()
                ? ComposerTextUtil.displayAttachmentName(att.path(), att.name())
                : NativeTheme.t("（无详细内容）"));
            return;
        }
        String label = ComposerTextUtil.displayAttachmentName(att.path(), att.name());
        if (!att.isImage()) {
            if (openPathHandler != null) openPathHandler.accept(att.path());
            else toast(label.isEmpty() ? att.path() : label);
            return;
        }
        ImageBlock img = new ImageBlock("att:" + att.path(), "", "user", att.path(), "", label, 0, 0, false);
        ChatLightboxDialog.show(act, img, chatView.imageLoader(), chatView.currentTheme(), NativePathRouteHelper.LIGHTBOX_SHARE);
    }

    void showExtensionsToolsFallback(String cwd) {
        String body = NativeTheme.t("工作目录") + "：" + (cwd.isEmpty() ? "-" : cwd)
            + "\n\n" + NativeTheme.t("输入 / 调用技能和命令");
        ThemeCompactDialog.showInfo(act, chatView.currentTheme(), NativeTheme.t("扩展与工具"), body);
    }

    void pickFiles(String sessionId) {
        pendingAttachOwner = composer.captureOwnerTokenFor(sessionId);
        try {
            act.startActivityForResult(NativeHostBridge.pickFilesIntent(true), REQ_NATIVE_PICK);
        } catch (Exception e) {
            toast(NativeTheme.f("无法打开文件选择器：{0}", safeErr(e.getMessage())));
        }
    }

    void takePhoto(String sessionId) {
        pendingAttachOwner = composer.captureOwnerTokenFor(sessionId);
        try {
            File f = NativeHostBridge.newCameraFile(act);
            pendingCamFile = f;
            act.startActivityForResult(NativeHostBridge.cameraIntent(act, f), REQ_NATIVE_CAM);
        } catch (Exception e) {
            toast(NativeTheme.f("打不开相机：{0}", safeErr(e.getMessage())));
        }
    }

    boolean onActivityResult(int req, int res, Intent data) {
        if (req == REQ_NATIVE_PICK) {
            Uri[] uris = NativeHostBridge.extractPickedUris(act, res, data);
            if (uris == null || uris.length == 0) return true;
            uploadUris(pendingAttachOwner, Arrays.asList(uris));
            return true;
        }
        if (req == REQ_NATIVE_CAM) {
            File f = pendingCamFile;
            pendingCamFile = null;
            final String owner = pendingAttachOwner;
            if (f == null) return true;
            if (res != Activity.RESULT_OK || destroyed || io.isShutdown()) {
                if (!io.isShutdown()) {
                    try { io.execute(() -> { if (!f.delete()) { /* 清理未提交拍照临时文件 */ } }); }
                    catch (RejectedExecutionException ignored) { /* 销毁阶段跳过清理任务 */ }
                }
                return true;
            }
            bumpUpload(owner, 1);
            try {
                io.execute(() -> {
                    if (!f.exists()) {
                        ui.post(() -> bumpUpload(owner, -1));
                        return;
                    }
                    boolean ok = NativeHostBridge.shrinkCameraFile(f);
                    NativeActionClient.UploadResult up = null;
                    if (ok) {
                        try {
                            byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
                            up = NativeActionClient.uploadAttachment(act, f.getName(), bytes, "image/jpeg");
                        } catch (Exception e) {
                            up = new NativeActionClient.UploadResult(false, null, e.getMessage());
                        }
                    }
                    if (!f.delete()) { /* 释放临时拍照文件 */ }
                    final NativeActionClient.UploadResult finalUp = up;
                    ui.post(() -> {
                        bumpUpload(owner, -1);
                        if (destroyed) return;
                        if (!ok) toast(NativeTheme.t("没拿到照片"));
                        else if (finalUp != null && finalUp.ok() && finalUp.item() != null) {
                            if (composer.addAttachment(owner, finalUp.item())) {
                                toast(NativeTheme.f("已附加 {0}", ComposerTextUtil.displayAttachmentName(finalUp.item().path(), finalUp.item().name())));
                            }
                        } else {
                            toast(NativeTheme.f("「{0}」附加失败：{1}", f.getName(), safeErr(finalUp == null ? "" : finalUp.error())));
                        }
                    });
                });
            } catch (RejectedExecutionException ignored) {
                bumpUpload(owner, -1);
            }
            return true;
        }
        return false;
    }

    void handleBlockAction(String action, String blockId, String payload, String curSessionId, String fallbackRunId) {
        if ("perm_answer".equals(action)) {
            handlePermAnswer(blockId, payload, fallbackRunId);
        } else if ("codex_sensitive_window".equals(action)) {
            CodexShellGuard.handleSensitiveBlockToggle(act, sensitiveBlocks, blockId, payload);
        } else if ("toggle_bookmark".equals(action)) {
            sessionOps.handleToggleBookmark(curSessionId, blockId, payload, fallbackRunId);
        } else if ("share_msg".equals(action)) {
            sessionOps.handleShareMsg(payload);
        } else if ("resend_msg".equals(action)) {
            sessionOps.handleResendMsg(payload);
        } else if ("delete_msg".equals(action)) {
            sessionOps.handleDeleteMsg(curSessionId, blockId, payload);
        } else if ("quote_text".equals(action)) {
            composer.setQuoteText(payload, false);
        }
    }

    private void handlePermAnswer(String blockId, String payload, String fallbackRunId) {
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(payload));
            String permId = MiniJson.str(m, "permId", "");
            String rawRunId = MiniJson.str(m, "runId", "");
            final String runId = rawRunId.isEmpty() ? (fallbackRunId == null ? "" : fallbackRunId) : rawRunId;
            Map<String, Object> fields = MiniJson.asObj(m.get("fields"));
            var epochVerdict = CodexShellGuard.verifyPermEpoch(fields, permId);
            if (!epochVerdict.allowed()) {
                PermCardStateHelper.clearSubmitting(runId, permId);
                toast(NativeTheme.t("后台引擎已重启，该审批请求已失效，未执行任何改动。"));
                chatView.refreshBlockById(blockId);
                return;
            }
            final Map<String, Object> wireFields = CodexShellGuard.prepareWirePermFields(fields, permId);
            if (destroyed || io.isShutdown()) {
                PermCardStateHelper.clearSubmitting(runId, permId);
                return;
            }
            try {
                io.execute(() -> {
                    NativeActionClient.SimpleResult r = NativeActionClient.answerPerm(act, runId, permId, wireFields);
                    ui.post(() -> {
                        PermCardStateHelper.clearSubmitting(runId, permId);
                        if (destroyed) return;
                        if (!r.ok()) {
                            String errMsg = formatPermAnswerError(r);
                            if (!errMsg.isEmpty()) toast(errMsg);
                            chatView.refreshBlockById(blockId);
                            if (r.statusCode() == 409) {
                                chatView.refreshInteractiveBlocks();
                            }
                        }
                    });
                });
            } catch (RejectedExecutionException ignored) {
                PermCardStateHelper.clearSubmitting(runId, permId);
            }
        } catch (Exception e) {
            toast(NativeTheme.f("权限参数解析失败：{0}", safeErr(e.getMessage())));
        }
    }

    static String formatPermAnswerError(NativeActionClient.SimpleResult r) {
        if (r == null || r.ok()) return "";
        String msg = r.message() == null ? "" : r.message().trim();
        if (r.statusCode() == 409) {
            String raw = r.rawBody() == null ? "" : r.rawBody();
            if (raw.contains("stale_epoch") || msg.contains("stale_epoch")) {
                return NativeTheme.t("后台引擎已重启，该审批请求已失效，未执行任何改动。");
            }
            return msg.isEmpty() ? NativeTheme.t("这一轮已经结束了") : msg;
        }
        if (r.statusCode() == 422 && !msg.isEmpty()) {
            return msg;
        }
        return NativeTheme.f("权限响应失败：{0}", safeErr(r.message()));
    }

    void uploadUris(List<Uri> uris) {
        uploadUris(composer.captureOwnerTokenFor(chatView.controller().store().getState().sessionId()), uris);
    }

    void uploadUris(String ownerToken, List<Uri> uris) {
        if (destroyed || io.isShutdown() || uris == null || uris.isEmpty()) return;
        List<Uri> valid = new ArrayList<>(uris.size());
        for (Uri u : uris) if (u != null) valid.add(u);
        if (valid.isEmpty()) return;
        String owner = ownerToken == null ? "" : ownerToken;
        UploadBatch batch = new UploadBatch(valid.size());
        for (Uri u : valid) uploadUriAsync(owner, u, batch);
    }

    private void uploadUriAsync(String ownerToken, Uri uri, UploadBatch batch) {
        if (destroyed || io.isShutdown()) { batch.done++; return; }
        bumpUpload(ownerToken, 1);
        try {
            io.execute(() -> {
                String name = NativeHostBridge.readContentDisplayName(act, uri);
                NativeActionClient.UploadResult res = NativeActionClient.uploadUriStream(act, uri, name);
                ui.post(() -> {
                    bumpUpload(ownerToken, -1);
                    if (destroyed) return;
                    batch.done++;
                    if (res.ok() && res.item() != null) {
                        if (composer.isCurrentOwner(ownerToken)) {
                            if (composer.addAttachment(ownerToken, res.item())) {
                                batch.ok++;
                                if (batch.firstOkName.isEmpty()) {
                                    batch.firstOkName = ComposerTextUtil.displayAttachmentName(res.item().path(), res.item().name());
                                }
                            }
                        } else {
                            composer.draftStore().putAway(composer.resolveStorageSessionId(ownerToken), "", List.of(res.item()));
                            batch.away++;
                        }
                    } else {
                        batch.fail++;
                        if (batch.firstFailName.isEmpty()) batch.firstFailName = name;
                        if (batch.firstErr.isEmpty()) batch.firstErr = safeErr(res.error());
                    }
                    if (batch.done >= batch.total) emitBatchToast(batch);
                });
            });
        } catch (RejectedExecutionException ignored) {
            /* 销毁并发期间忽略新上传任务 */
            bumpUpload(ownerToken, -1);
            batch.done++;
        }
    }

    private void emitBatchToast(UploadBatch b) {
        int attached = b.ok + b.away;
        if (b.fail > 0) {
            if (attached == 0 && b.fail == 1) toast(NativeTheme.f("「{0}」附加失败：{1}", b.firstFailName, b.firstErr));
            else toast(NativeTheme.f("已附加 {0} 个，{1} 个失败：{2}", attached, b.fail, b.firstErr));
            return;
        }
        if (b.ok > 0 && b.away == 0) {
            toast(b.ok == 1 ? NativeTheme.f("已附加 {0}", b.firstOkName) : NativeTheme.f("已附加 {0} 个文件", b.ok));
        } else if (b.away > 0 && b.ok == 0) {
            toast(NativeTheme.f("{0} 个文件已附加到刚才那个会话的草稿", b.away));
        } else if (attached > 0) {
            toast(NativeTheme.f("已附加 {0} 个文件", attached));
        }
    }

    private static String safeErr(String err) {
        return (err == null || err.trim().isEmpty()) ? UiCopy.opFailed() : err.trim();
    }

    private static final class UploadBatch {
        final int total;
        int done, ok, fail, away;
        String firstOkName = "", firstFailName = "", firstErr = "";
        UploadBatch(int total) { this.total = total; }
    }

    private void bumpUpload(String ownerToken, int delta) {
        composer.adjustUploadingCount(ownerToken, delta);
    }

    private void toast(String msg) {
        UiToast.show(act, chatView.currentTheme(), msg);
    }
}
