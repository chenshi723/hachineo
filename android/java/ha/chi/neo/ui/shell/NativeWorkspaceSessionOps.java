package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.SessionForkClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * 封装消息书签、转发、重发、撤回与删除编排（弹窗与撤销条 UI 委托 NativeWorkspaceSessionUi）。
 */
final class NativeWorkspaceSessionOps {
    private final Activity act;
    private final Handler ui;
    private final ExecutorService io;
    private final NativeChatView chatView;
    private final ComposerView composer;
    private final Runnable onBookmarksMutated;
    private final Set<String> pendingBookmarkMsgs = new HashSet<>();

    NativeWorkspaceSessionOps(Activity act, Handler ui, ExecutorService io,
                              NativeChatView chatView, ComposerView composer, Runnable onBookmarksMutated) {
        this.act = act; this.ui = ui; this.io = io;
        this.chatView = chatView; this.composer = composer;
        this.onBookmarksMutated = onBookmarksMutated;
    }

    private boolean submitIo(Runnable task) {
        if (io.isShutdown() || act.isFinishing() || act.isDestroyed()) return false;
        try { io.execute(task); return true; }
        catch (RejectedExecutionException ignored) { /* 销毁阶段忽略提交 */ return false; }
    }

    void handleToggleBookmark(String sessionId, String blockId, String payload) {
        handleToggleBookmark(sessionId, blockId, payload, "");
    }

    void handleToggleBookmark(String sessionId, String blockId, String payload, String fallbackRunId) {
        if (sessionId == null || sessionId.isEmpty()) { toast(NativeTheme.t("这个会话还没存下来，答完一轮再加书签")); return; }
        String lockedMsgId = "";
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(payload));
            String msgId = MiniJson.str(m, "msgId", ""), role = MiniJson.str(m, "role", "assistant"), copyText = MiniJson.str(m, "copyText", "");
            if (msgId.isEmpty() || !pendingBookmarkMsgs.add(msgId)) return;
            lockedMsgId = msgId;
            List<String> existing = chatView.controller().bookmarkIdsForMsg(msgId);
            if (!existing.isEmpty()) {
                if (!submitIo(() -> {
                    NativeDrawerClient.OpResult r = NativeDrawerClient.deleteBookmarks(act, existing);
                    ui.post(() -> {
                        pendingBookmarkMsgs.remove(msgId);
                        if (act.isFinishing() || act.isDestroyed()) return;
                        boolean sameSession = sessionId.equals(chatView.controller().store().getState().sessionId());
                        if (r.ok()) {
                            if (sameSession) {
                                for (String bmId : existing) chatView.controller().removeBookmarkLocally(sessionId, bmId, msgId);
                                chatView.refreshFootersForBookmarks();
                                chatView.controller().refreshSessionBookmarks();
                            }
                            toast(NativeTheme.t("已取消书签"));
                            if (onBookmarksMutated != null) onBookmarksMutated.run();
                        } else toast(UiCopy.deleteFailed(r.error()));
                    });
                })) {
                    pendingBookmarkMsgs.remove(msgId);
                }
                lockedMsgId = "";
                return;
            }
            String uuid = DrawerLogic.extractUuidFromMsgId(msgId);
            String activeRunId = chatView.controller().store().getState().liveStreaming()
                ? ((fallbackRunId != null && !fallbackRunId.isEmpty()) ? fallbackRunId : chatView.controller().trackedRunId())
                : "";
            int nth = uuid.isEmpty()
                ? DrawerLogic.countLaterBookmarkMatches(chatView.controller().store().getState().blocks(), blockId, role, copyText, activeRunId)
                : 0;
            String head = DrawerLogic.normalizeBookmarkHead(copyText);
            String excerpt = head.replaceAll("\\s+", " ").trim();
            if (excerpt.length() > 120) {
                int cut = Character.isHighSurrogate(excerpt.charAt(119)) ? 119 : 120;
                excerpt = excerpt.substring(0, cut);
            }
            final String fHead = head, fExcerpt = excerpt;
            if (!submitIo(() -> {
                NativeDrawerClient.AddBookmarkResult r = NativeDrawerClient.addBookmark(act, sessionId, uuid, fHead, role, 0, fExcerpt, nth);
                ui.post(() -> {
                    pendingBookmarkMsgs.remove(msgId);
                    if (act.isFinishing() || act.isDestroyed()) return;
                    boolean sameSession = sessionId.equals(chatView.controller().store().getState().sessionId());
                    if (r.ok()) {
                        if (sameSession) {
                            if (r.item() != null) chatView.controller().bindBookmarkLocally(sessionId, msgId, r.item());
                            chatView.refreshFootersForBookmarks();
                            chatView.controller().refreshSessionBookmarks();
                        }
                        toast(NativeTheme.t("已加书签"));
                        if (onBookmarksMutated != null) onBookmarksMutated.run();
                    } else toast(r.statusCode() == 409 ? NativeTheme.f("这个会话的书签已满 {0} 个，先删掉一些", 50)
                        : (r.error() == null || r.error().isEmpty() ? NativeTheme.t("书签没保存上：存储满了或没有权限") : r.error()));
                });
            })) {
                pendingBookmarkMsgs.remove(msgId);
            }
            lockedMsgId = "";
        } catch (Exception e) {
            if (!lockedMsgId.isEmpty()) pendingBookmarkMsgs.remove(lockedMsgId);
            toast(e.getMessage() == null || e.getMessage().isEmpty() ? NativeTheme.t("书签没保存上：存储满了或没有权限") : e.getMessage());
        }
    }

    void handleShareMsg(String payload) {
        try {
            String copyText = MiniJson.str(MiniJson.asObj(MiniJson.parse(payload)), "copyText", "");
            if (copyText.isEmpty()) return;
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, copyText);
            act.startActivity(Intent.createChooser(send, NativeTheme.t("转发")));
        } catch (Exception e) { toast(e.getMessage() == null ? NativeTheme.t("分享失败") : e.getMessage()); }
    }

    void handleResendMsg(String payload) {
        try {
            String copyText = MiniJson.str(MiniJson.asObj(MiniJson.parse(payload)), "copyText", "");
            if (!copyText.isEmpty()) composer.setInputText(copyText, true);
        } catch (Exception ignored) { /* 忽略格式异常的重发负载 */ }
    }

    private record TurnAnchor(String which, String userText, int after, String uuid, String replyUuid) {}

    /** 纯 JVM 可测：计算锚点轮次后方的用户轮数；在带 hasMoreNewer 的中间分页窗口内若无稳定 uuid，拒绝按窗口局部计数错删（R3-L02）。 */
    static int resolveTurnAfterCount(List<UiBlock> blocks, int turnUserIdx, String uuid, boolean hasMoreNewer) {
        if ((uuid == null || uuid.isEmpty()) && hasMoreNewer) return -1;
        int afterCount = 0;
        for (int i = turnUserIdx + 1; i < blocks.size(); i++) {
            if (blocks.get(i) instanceof MsgFooterBlock fb && "user".equals(fb.role())) afterCount++;
        }
        return afterCount;
    }

    private TurnAnchor locateTurn(String blockId, String payload) {
        String msgId = "", role = "";
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(payload));
            msgId = MiniJson.str(m, "msgId", "");
            role = MiniJson.str(m, "role", "");
        } catch (Exception ignored) { /* 降级按 blockId 定位 */ }

        ChatState state = chatView.controller().store().getState();
        List<UiBlock> blocks = state.blocks();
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
        String uuid = DrawerLogic.extractUuidFromMsgId(turnUserFooter.msgId());
        int afterCount = resolveTurnAfterCount(blocks, turnUserIdx, uuid, state.hasMoreNewer());
        if (afterCount < 0) return null;
        String replyUuid = "user".equals(which) ? "" : DrawerLogic.extractUuidFromMsgId(targetFooter.msgId());
        return new TurnAnchor(which, turnUserFooter.copyText(), afterCount, uuid, replyUuid);
    }

    void handleDeleteMsg(String sessionId, String blockId, String payload) {
        if (sessionId == null || sessionId.isEmpty()) { toast(NativeTheme.t("请等待首轮回复保存后再删除")); return; }
        if (chatView.controller().store().getState().liveStreaming()) { toast(NativeTheme.t("正在生成，等它答完再删")); return; }
        TurnAnchor anchor = locateTurn(blockId, payload);
        if (anchor == null) { toast(UiCopy.deleteFailed(NativeTheme.t("找不到对应提问"))); return; }
        final String which = anchor.which();
        final String userText = anchor.userText();
        final int after = anchor.after();
        final String uuid = anchor.uuid();
        final String replyUuid = anchor.replyUuid();
        final boolean isUser = "user".equals(which);

        final long draftRevBefore = composer.draftRevision();
        Runnable doRewind = () -> submitIo(() -> {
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

        Runnable doDelete = () -> submitIo(() -> {
            NativeActionClient.SimpleResult r = NativeActionClient.deleteMessage(
                act, sessionId, userText, after, which, uuid, replyUuid, List.of());
            ui.post(() -> {
                if (act.isFinishing() || act.isDestroyed()) return;
                if (!r.ok()) { toast(UiCopy.deleteFailed(r.message())); return; }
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
