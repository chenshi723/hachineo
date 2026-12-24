package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.SessionForkClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/**
 * 封装消息书签、转发、重发、分叉、撤回与删除编排（弹窗与撤销条 UI 委托 NativeWorkspaceSessionUi）。
 */
final class NativeWorkspaceSessionOps {
    private final Activity act;
    private final Handler ui;
    private final ExecutorService io;
    private final NativeChatView chatView;
    private final ComposerView composer;
    private final Runnable onBookmarksMutated;
    private final Consumer<SessionSummary> onOpenSession;
    private final Set<String> pendingBookmarkMsgs = new HashSet<>();
    private boolean forking;

    NativeWorkspaceSessionOps(Activity act, Handler ui, ExecutorService io,
                              NativeChatView chatView, ComposerView composer, Runnable onBookmarksMutated) {
        this(act, ui, io, chatView, composer, onBookmarksMutated, null);
    }

    NativeWorkspaceSessionOps(Activity act, Handler ui, ExecutorService io,
                              NativeChatView chatView, ComposerView composer, Runnable onBookmarksMutated,
                              Consumer<SessionSummary> onOpenSession) {
        this.act = act; this.ui = ui; this.io = io;
        this.chatView = chatView; this.composer = composer;
        this.onBookmarksMutated = onBookmarksMutated;
        this.onOpenSession = onOpenSession;
    }

    void handleToggleBookmark(String sessionId, String blockId, String payload) {
        handleToggleBookmark(sessionId, blockId, payload, "");
    }

    void handleToggleBookmark(String sessionId, String blockId, String payload, String fallbackRunId) {
        if (sessionId == null || sessionId.isEmpty()) { toast("请等待首轮回复保存后再添加书签"); return; }
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(payload));
            String msgId = MiniJson.str(m, "msgId", ""), role = MiniJson.str(m, "role", "assistant"), copyText = MiniJson.str(m, "copyText", "");
            if (msgId.isEmpty() || !pendingBookmarkMsgs.add(msgId)) return;
            List<String> existing = chatView.controller().bookmarkIdsForMsg(msgId);
            if (!existing.isEmpty()) {
                io.execute(() -> {
                    NativeDrawerClient.OpResult r = NativeDrawerClient.deleteBookmarks(act, existing);
                    ui.post(() -> {
                        pendingBookmarkMsgs.remove(msgId);
                        if (r.ok()) {
                            for (String bmId : existing) chatView.controller().removeBookmarkLocally(sessionId, bmId, msgId);
                            chatView.refreshFootersForBookmarks();
                            toast("已取消书签");
                            chatView.controller().refreshSessionBookmarks();
                            if (onBookmarksMutated != null) onBookmarksMutated.run();
                        } else toast("取消书签失败：" + r.error());
                    });
                });
                return;
            }
            String uuid = DrawerLogic.extractUuidFromMsgId(msgId);
            String activeRunId = chatView.controller().store().getState().liveStreaming()
                ? ((fallbackRunId != null && !fallbackRunId.isEmpty()) ? fallbackRunId : chatView.controller().trackedRunId())
                : "";
            int nth = uuid.isEmpty()
                ? DrawerLogic.countLaterBookmarkMatches(chatView.controller().store().getState().blocks(), blockId, role, copyText, activeRunId)
                : 0;
            String head = copyText.trim();
            if (head.length() > 200) head = head.substring(0, 200);
            String excerpt = head.replaceAll("\\s+", " ");
            if (excerpt.length() > 120) excerpt = excerpt.substring(0, 120);
            final String fHead = head, fExcerpt = excerpt;
            io.execute(() -> {
                NativeDrawerClient.AddBookmarkResult r = NativeDrawerClient.addBookmark(act, sessionId, uuid, fHead, role, 0, fExcerpt, nth);
                ui.post(() -> {
                    pendingBookmarkMsgs.remove(msgId);
                    if (r.ok()) {
                        if (r.item() != null) chatView.controller().bindBookmarkLocally(sessionId, msgId, r.item());
                        chatView.refreshFootersForBookmarks();
                        toast("已添加书签");
                        chatView.controller().refreshSessionBookmarks();
                        if (onBookmarksMutated != null) onBookmarksMutated.run();
                    } else toast(r.statusCode() == 409 ? "该会话书签数量已达上限" : ("添加书签失败：" + r.error()));
                });
            });
        } catch (Exception e) { toast("书签操作失败：" + e.getMessage()); }
    }

    void handleShareMsg(String payload) {
        try {
            String copyText = MiniJson.str(MiniJson.asObj(MiniJson.parse(payload)), "copyText", "");
            if (copyText.isEmpty()) return;
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, copyText);
            act.startActivity(Intent.createChooser(send, NativeTheme.t("转发")));
        } catch (Exception e) { toast(e.getMessage() == null ? "分享失败" : e.getMessage()); }
    }

    void handleResendMsg(String payload) {
        try {
            String copyText = MiniJson.str(MiniJson.asObj(MiniJson.parse(payload)), "copyText", "");
            if (!copyText.isEmpty()) composer.setInputText(copyText, true);
        } catch (Exception ignored) { /* 忽略格式异常的重发负载 */ }
    }

    private record TurnAnchor(String which, String userText, int after, String uuid, String replyUuid) {}

    private TurnAnchor locateTurn(String blockId, String payload) {
        String msgId = "", role = "";
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(payload));
            msgId = MiniJson.str(m, "msgId", "");
            role = MiniJson.str(m, "role", "");
        } catch (Exception ignored) { /* 降级按 blockId 定位 */ }

        List<UiBlock> blocks = chatView.controller().store().getState().blocks();
        int targetIdx = -1;
        for (int i = 0; i < blocks.size(); i++) {
            if (blocks.get(i) instanceof MsgFooterBlock fb
                    && ((blockId != null && !blockId.isEmpty() && blockId.equals(fb.blockId()))
                        || (!msgId.isEmpty() && msgId.equals(fb.msgId())))) {
                targetIdx = i;
                break;
            }
        }
        if (targetIdx < 0) return null;
        MsgFooterBlock targetFooter = (MsgFooterBlock) blocks.get(targetIdx);
        String which = ("user".equals(targetFooter.role()) || "user".equals(role)) ? "user" : "bot";

        int turnUserIdx = "user".equals(which) ? targetIdx : -1;
        MsgFooterBlock turnUserFooter = "user".equals(which) ? targetFooter : null;
        if (!"user".equals(which)) {
            for (int i = targetIdx - 1; i >= 0; i--) {
                if (blocks.get(i) instanceof MsgFooterBlock fb && "user".equals(fb.role())) {
                    turnUserIdx = i; turnUserFooter = fb; break;
                }
            }
        }
        if (turnUserFooter == null) return null;
        int afterCount = 0;
        for (int i = turnUserIdx + 1; i < blocks.size(); i++) {
            if (blocks.get(i) instanceof MsgFooterBlock fb && "user".equals(fb.role())) afterCount++;
        }
        String uuid = DrawerLogic.extractUuidFromMsgId(turnUserFooter.msgId());
        String replyUuid = "user".equals(which) ? "" : DrawerLogic.extractUuidFromMsgId(targetFooter.msgId());
        return new TurnAnchor(which, turnUserFooter.copyText(), afterCount, uuid, replyUuid);
    }

    void handleForkMsg(String sessionId, String blockId, String payload) {
        if (sessionId == null || sessionId.isEmpty()) { toast(NativeTheme.t("请等待首轮回复保存后再分叉")); return; }
        if (chatView.controller().store().getState().liveStreaming()) { toast(NativeTheme.t("正在生成，等它答完再分叉")); return; }
        if (forking || io.isShutdown()) return;
        TurnAnchor anchor = locateTurn(blockId, payload);
        if (anchor == null) { toast(NativeTheme.f("分叉失败：{0}", NativeTheme.t("找不到对应提问"))); return; }
        forking = true;
        toast(NativeTheme.t("正在分叉会话…"));
        io.execute(() -> {
            SessionForkClient.ForkResult r = SessionForkClient.forkSession(
                act, sessionId, anchor.userText(), anchor.after(), anchor.uuid());
            ui.post(() -> {
                forking = false;
                if (act.isFinishing() || act.isDestroyed()) return;
                if (r.ok() && !r.sessionId().isEmpty()) {
                    String title = r.title().isEmpty() ? "(无标题)" : r.title();
                    SessionSummary summary = new SessionSummary(
                        r.sessionId(), title, System.currentTimeMillis(), 0L, false, 0, r.cwd());
                    if (onOpenSession != null) onOpenSession.accept(summary);
                    toast(r.truncatedEarlier()
                        ? (r.engineTruncated() ? NativeTheme.t("已从此处分叉到新会话") : NativeTheme.t("已分叉到新会话（仅本地截断）"))
                        : NativeTheme.t("已分叉到新会话"));
                } else {
                    toast(NativeTheme.f("分叉失败：{0}", r.message()));
                }
            });
        });
    }

    void handleDeleteMsg(String sessionId, String blockId, String payload) {
        if (sessionId == null || sessionId.isEmpty()) { toast(NativeTheme.t("请等待首轮回复保存后再删除")); return; }
        if (chatView.controller().store().getState().liveStreaming()) { toast(NativeTheme.t("正在生成，等它答完再删")); return; }
        TurnAnchor anchor = locateTurn(blockId, payload);
        if (anchor == null) { toast(NativeTheme.f("删除失败：{0}", NativeTheme.t("找不到对应提问"))); return; }
        final String which = anchor.which();
        final String userText = anchor.userText();
        final int after = anchor.after();
        final String uuid = anchor.uuid();
        final String replyUuid = anchor.replyUuid();
        final boolean isUser = "user".equals(which);

        final long draftRevBefore = composer.draftRevision();
        Runnable doRewind = () -> io.execute(() -> {
            SessionForkClient.RewindResult r = SessionForkClient.rewindTurn(act, sessionId, userText, after, uuid);
            ui.post(() -> {
                if (act.isFinishing() || act.isDestroyed()) return;
                boolean same = sessionId.equals(chatView.controller().store().getState().sessionId());
                if (!r.ok()) {
                    boolean reconciling = "reconciling".equals(r.txStatus())
                        || "HISTORY_TX_RECONCILING".equals(r.code())
                        || "HISTORY_TX_LOCKED".equals(r.code());
                    if (same && reconciling) {
                        NativeWorkspaceSessionUi.showReconcileBanner(
                            act, ui, io, chatView, sessionId, NativeTheme.t("撤回结果待对账，会话已锁定"), this::toast);
                    }
                    toast(NativeTheme.f("撤回失败：{0}", r.message()));
                    return;
                }
                if (same) {
                    chatView.controller().reloadCurrent();
                    if (!r.restoredText().isEmpty() && composer.draftRevision() == draftRevBefore) {
                        composer.setInputText(r.restoredText(), true);
                    }
                }
                String label = r.backendReverted()
                    ? NativeTheme.t("已撤回这一轮（文件未改动）")
                    : NativeTheme.t("已撤回本地记录（仅改本地，文件未改动）");
                if (same && !r.undo().isEmpty()) showUndoBanner(sessionId, r.undo(), label, 10000L);
                else toast(label);
            });
        });

        Runnable doDelete = () -> io.execute(() -> {
            NativeActionClient.SimpleResult r = NativeActionClient.deleteMessage(
                act, sessionId, userText, after, which, uuid, replyUuid, List.of());
            ui.post(() -> {
                if (act.isFinishing() || act.isDestroyed()) return;
                if (!r.ok()) { toast(NativeTheme.f("删除失败：{0}", r.message())); return; }
                String undoToken = "";
                try { undoToken = MiniJson.str(MiniJson.asObj(MiniJson.parse(r.rawBody())), "undo", ""); }
                catch (Exception ignored) { /* 无 undo 字段时仅刷新列表 */ }
                boolean same = sessionId.equals(chatView.controller().store().getState().sessionId());
                if (same) chatView.controller().reloadCurrent();
                if (same && !undoToken.isEmpty()) showUndoBanner(sessionId, undoToken, NativeTheme.t("已删除该消息"), 5000L);
                else toast(NativeTheme.t("已删除"));
            });
        });

        NativeWorkspaceSessionUi.showDeleteConfirmDialog(act, chatView.currentTheme(), isUser, which, doRewind, doDelete);
    }

    public static int computeDeleteDialogWidthPx(int screenWidthPx, float density) {
        return NativeWorkspaceSessionUi.computeDeleteDialogWidthPx(screenWidthPx, density);
    }

    public static boolean useStackedDeleteActions(boolean isUser) {
        return NativeWorkspaceSessionUi.useStackedDeleteActions(isUser);
    }

    static String deleteConfirmMessage(String which) {
        return NativeWorkspaceSessionUi.deleteConfirmMessage(which);
    }

    static void dismissUndoBannerFor(NativeChatView view) {
        NativeWorkspaceSessionUi.dismissUndoBannerFor(view);
    }

    void dismissUndoBanner() {
        NativeWorkspaceSessionUi.dismissUndoBannerFor(chatView);
    }

    void checkHistoryTx(String sessionId) {
        NativeWorkspaceSessionUi.checkHistoryTxAsync(act, ui, io, chatView, sessionId, this::toast);
    }

    private void showUndoBanner(String sessionId, String undoToken, String bannerLabel, long durationMs) {
        NativeWorkspaceSessionUi.showUndoBanner(act, ui, io, chatView, sessionId, undoToken, bannerLabel, durationMs, this::toast);
    }

    static final int[] CLEAR_TRASH_RETRY_WAITS_MS = { 150, 250, 400, 600, 800, 1000, 1200 };

    static NativeDrawerClient.OpResult trashWithBusyBackoff(
        java.util.function.Supplier<NativeDrawerClient.OpResult> trashCall,
        java.util.function.BooleanSupplier isCancelled
    ) {
        return trashWithBusyBackoff(trashCall, isCancelled, ms -> {
            try { Thread.sleep(ms); return true; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        });
    }

    static NativeDrawerClient.OpResult trashWithBusyBackoff(
        java.util.function.Supplier<NativeDrawerClient.OpResult> trashCall,
        java.util.function.BooleanSupplier isCancelled,
        java.util.function.IntPredicate sleeper
    ) {
        NativeDrawerClient.OpResult tr = trashCall.get();
        for (int waitMs : CLEAR_TRASH_RETRY_WAITS_MS) {
            if (tr.ok() || !tr.busy() || isCancelled.getAsBoolean() || !sleeper.test(waitMs) || isCancelled.getAsBoolean()) break;
            tr = trashCall.get();
        }
        return tr;
    }

    private void toast(String msg) { UiToast.show(act, chatView.currentTheme(), msg); }
}
