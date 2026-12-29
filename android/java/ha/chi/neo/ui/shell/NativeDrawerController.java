package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.os.Handler;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.widgets.FormControlsKit;

import ha.chi.neo.ui.drawer.DrawerCallbacks;
import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 左栏抽屉业务控制器（会话列表/分页/搜索/置顶/改名/杂项/回收站/书签），从 NativeWorkspaceController 拆分保持 ≤ 450 行。
 */
final class NativeDrawerController implements DrawerCallbacks {
    interface Host {
        String currentSessionId();
        void onSwitchToNewChat();
        void onSwitchToSession(SessionSummary summary, String searchQuery);
        void onSwitchToBookmark(DrawerModels.BookmarkItem bm);
        void onWorkspaceDirDetected(String workspaceDir);
        default void onMoveSessionToProject(SessionSummary summary) {}
        boolean isSessionRunning(String sessionId);
        boolean isDestroyed();
        default void onOpenSessionsPage() {}
        default void onOpenBookmarksPage() {}
    }

    private static final String PREF_UI = "hachineo_native_ui";
    private static final String KEY_ACTIVE_SID = "active_sid";

    private final Activity act;
    private final Handler ui;
    private final ExecutorService io;
    private final SessionDrawerView drawer;
    private final NativeChatView chatView;
    private final Host host;

    private int sessionLimit = 150;
    private volatile List<SessionSummary> cachedSessions = List.of();
    private boolean openedInitialSession;
    private boolean userActedBeforeBoot;
    private Dialog activeDialog;
    private final AtomicLong refreshTicket = new AtomicLong();
    private final Runnable delayedRefreshTask = this::onRefreshSessions;

    NativeDrawerController(
        Activity act,
        Handler ui,
        ExecutorService io,
        SessionDrawerView drawer,
        NativeChatView chatView,
        Host host
    ) {
        this.act = act;
        this.ui = ui;
        this.io = io;
        this.drawer = drawer;
        this.chatView = chatView;
        this.host = host;
    }

    List<SessionSummary> cachedSessions() { return cachedSessions; }

    @Override public void onNewChat() { host.onSwitchToNewChat(); }
    @Override public void onOpenSessionsPage() { host.onOpenSessionsPage(); }
    @Override public void onOpenBookmarksPage() { host.onOpenBookmarksPage(); }
    @Override public void onSelectSession(SessionSummary summary, String searchQuery) { host.onSwitchToSession(summary, searchQuery); }

    void dismissDialogs() {
        if (activeDialog != null) {
            try { activeDialog.dismiss(); } catch (Exception ignored) { /* 窗口已摘除时忽略关闭异常 */ }
            activeDialog = null;
        }
    }

    private void runIo(Runnable task) {
        if (host.isDestroyed() || io.isShutdown()) return;
        try {
            io.execute(task);
        } catch (RejectedExecutionException ignored) { /* 控制器销毁并发期间忽略迟到提交 */ }
    }

    private void postUi(Runnable task) {
        ui.post(() -> {
            if (!host.isDestroyed()) task.run();
        });
    }

    void markUserActed() {
        userActedBeforeBoot = true;
        openedInitialSession = true;
    }

    void noteActiveSession(String sid) {
        try {
            act.getSharedPreferences(PREF_UI, android.content.Context.MODE_PRIVATE)
                .edit().putString(KEY_ACTIVE_SID, sid == null ? "" : sid).apply();
        } catch (RuntimeException ignored) { /* 测试或无上下文环境忽略持久化 */ }
    }

    void scheduleRefreshSessions(long delayMs) {
        if (host.isDestroyed()) return;
        ui.removeCallbacks(delayedRefreshTask);
        if (delayMs <= 0L) onRefreshSessions();
        else ui.postDelayed(delayedRefreshTask, delayMs);
    }

    @Override
    public void onRefreshSessions() {
        ui.removeCallbacks(delayedRefreshTask);
        final long ticket = refreshTicket.incrementAndGet();
        final int lim = sessionLimit;
        runIo(() -> {
            DevBridgeClient.SessionsResult res = DevBridgeClient.fetchSessions(act, lim);
            postUi(() -> {
                if (ticket != refreshTicket.get()) return;
                if (!res.ok() || res.page() == null) {
                    drawer.setSessions(List.of(), 0, NativeTheme.f("未连上主力网关：{0}", res.error()));
                    return;
                }
                if (!res.page().workspace().isEmpty()) host.onWorkspaceDirDetected(res.page().workspace());
                List<SessionSummary> list = res.page().sessions();
                cachedSessions = list == null ? List.of() : List.copyOf(list);
                drawer.setSessions(list, res.page().total(), "");
                if (!openedInitialSession) {
                    openedInitialSession = true;
                    boolean hasPref = false;
                    String savedSid = "";
                    try {
                        var sp = act.getSharedPreferences(PREF_UI, android.content.Context.MODE_PRIVATE);
                        hasPref = sp.contains(KEY_ACTIVE_SID);
                        savedSid = sp.getString(KEY_ACTIVE_SID, "");
                    } catch (RuntimeException ignored) { /* 无持久化偏好时按首次启动处理 */ }
                    DrawerLogic.BootSessionDecision dec = DrawerLogic.resolveBootSession(savedSid, hasPref, list, userActedBeforeBoot);
                    if (dec.action() == DrawerLogic.BootAction.OPEN_SESSION && dec.session() != null) {
                        host.onSwitchToSession(dec.session(), "");
                    } else if (dec.action() == DrawerLogic.BootAction.OPEN_NEW_CHAT) {
                        host.onSwitchToNewChat();
                    }
                }
            });
        });
    }

    @Override
    public void onLoadMoreSessions() {
        sessionLimit += 150;
        onRefreshSessions();
    }

    @Override
    public void onSearchSessions(String query) {
        runIo(() -> {
            NativeDrawerClient.SearchResult r = NativeDrawerClient.searchSessions(act, query);
            postUi(() -> {
                if (r.ok() && r.page() != null) drawer.setSearchResult(query, r.page().results(), r.page().total(), "");
                else drawer.setSearchResult(query, null, 0, r.error());
            });
        });
    }

    @Override
    public void onPinSession(SessionSummary summary, boolean pin) {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.pinSession(act, summary.id(), pin);
            postUi(() -> { if (r.ok()) onRefreshSessions(); else toast(NativeTheme.f("置顶失败：{0}", r.error())); });
        });
    }

    @Override
    public void onRenameSession(SessionSummary summary, String newTitle) {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.renameSession(act, summary.id(), newTitle);
            postUi(() -> {
                if (r.ok()) { toast(NativeTheme.t("已重命名")); onRefreshSessions(); }
                else toast(NativeTheme.f("重命名失败：{0}", r.error()));
            });
        });
    }

    @Override
    public void onSetMiscSession(SessionSummary summary, boolean misc) {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.setMiscSession(act, summary.id(), misc);
            postUi(() -> { if (r.ok()) onRefreshSessions(); else toast(UiCopy.opFailed(r.error())); });
        });
    }

    @Override
    public void onTrashSession(SessionSummary summary) {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.trashSession(act, summary.id());
            postUi(() -> {
                if (r.ok()) {
                    toast(NativeTheme.t("已移入回收站"));
                    if (summary.id().equals(host.currentSessionId())) host.onSwitchToNewChat();
                    onRefreshSessions();
                } else {
                    toast(UiCopy.deleteFailed(r.error()));
                }
            });
        });
    }

    static boolean shouldLeaveCurrentAfterBatchTrash(String currentSessionId, NativeDrawerClient.BatchTrashResult r) {
        return r != null && r.ok() && currentSessionId != null && !currentSessionId.isEmpty()
            && r.done() != null && r.done().contains(currentSessionId);
    }

    static String formatBatchTrashToast(NativeDrawerClient.BatchTrashResult r) {
        if (r == null || !r.ok()) {
            String err = r == null ? "" : r.error();
            return NativeTheme.f("清空杂项失败：{0}", err.isEmpty() ? UiCopy.unknownError() : NativeTheme.t(err));
        }
        if (r.failedCount() == 0) return NativeTheme.t("杂项已移入回收站");
        int done = r.doneCount(), busy = r.busyCount(), gone = r.goneCount();
        if (gone == 0) return NativeTheme.f("{0} 个已删除，{1} 个正在生成没删", done, busy);
        if (busy == 0) return NativeTheme.f("{0} 个已删除，{1} 个已不存在或无法删除", done, gone);
        return NativeTheme.f("{0} 个已删除，{1} 个正在生成没删，{2} 个已不存在", done, busy, gone);
    }

    @Override
    public void onClearMiscSessions(List<String> ids) {
        runIo(() -> {
            NativeDrawerClient.BatchTrashResult r = NativeDrawerClient.trashSessionsBatchDetailed(act, ids);
            postUi(() -> {
                toast(formatBatchTrashToast(r));
                if (r.ok()) {
                    if (shouldLeaveCurrentAfterBatchTrash(host.currentSessionId(), r)) host.onSwitchToNewChat();
                    onRefreshSessions();
                }
            });
        });
    }

    @Override
    public void onLoadTrash() {
        runIo(() -> {
            NativeDrawerClient.TrashResult r = NativeDrawerClient.fetchTrash(act);
            postUi(() -> {
                if (r.ok() && r.page() != null) drawer.setTrash(r.page().items(), r.page().keepDays(), "");
                else drawer.setTrash(List.of(), 30, r.error());
            });
        });
    }

    @Override
    public void onRestoreTrash(String id) {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.restoreTrash(act, List.of(id));
            postUi(() -> {
                if (r.ok()) { toast(NativeTheme.t("已恢复")); onLoadTrash(); onRefreshSessions(); }
                else toast(NativeTheme.f("恢复失败：{0}", r.error()));
            });
        });
    }

    @Override
    public void onPurgeTrash(String id) {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.purgeTrash(act, List.of(id), false);
            postUi(() -> { if (r.ok()) { toast(NativeTheme.t("已彻底删除")); onLoadTrash(); } else toast(r.error()); });
        });
    }

    @Override
    public void onEmptyTrash() {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.purgeTrash(act, List.of(), true);
            postUi(() -> { if (r.ok()) { toast(NativeTheme.t("回收站已清空")); onLoadTrash(); } else toast(r.error()); });
        });
    }

    @Override
    public void onLoadBookmarks() {
        runIo(() -> {
            NativeDrawerClient.BookmarksResult r = NativeDrawerClient.fetchBookmarks(act, null);
            postUi(() -> {
                if (r.ok()) drawer.setBookmarks(r.items(), "");
                else drawer.setBookmarks(List.of(), r.error());
            });
        });
    }

    @Override public void onOpenBookmark(DrawerModels.BookmarkItem bm) { host.onSwitchToBookmark(bm); }

    @Override
    public void onDeleteBookmark(String bookmarkId) {
        runIo(() -> {
            NativeDrawerClient.OpResult r = NativeDrawerClient.deleteBookmarks(act, List.of(bookmarkId));
            postUi(() -> {
                if (r.ok()) { onLoadBookmarks(); chatView.controller().refreshSessionBookmarks(); }
                else toast(NativeTheme.f("删除书签失败：{0}", r.error()));
            });
        });
    }

    @Override
    public void onMoveSessionToProject(SessionSummary summary) {
        if (!host.isDestroyed() && summary != null && !summary.id().isEmpty()) {
            host.onMoveSessionToProject(summary);
        }
    }

    @Override
    public void onExportSession(SessionSummary summary) {
        if (host.isDestroyed() || summary == null || summary.id().isEmpty()) return;
        NativeTheme theme = chatView.currentTheme();
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(act, null);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(act, t, NativeTheme.t("导出"), 420);
        TextView msg = new TextView(act);
        msg.setIncludeFontPadding(false);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14f));
        msg.setTypeface(t.uiTypeface);
        msg.setTextColor(t.fgSub);
        msg.setLineSpacing(t.dpF(3f), 1f);
        msg.setText(NativeTheme.t("会话记录可能含有你贴过的密钥、令牌或文件内容。导出的压缩包请只发给你信任的地方。继续？"));
        gd.body().addView(msg, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final boolean[] settled = { false };
        gd.addFooterButton(UiCopy.cancel(), "ghost", gd::dismiss);
        gd.addFooterButton(UiCopy.cont(), "primary", () -> {
            if (settled[0]) return;
            settled[0] = true;
            gd.dismiss();
            performExport(summary);
        });
        dismissDialogs();
        Dialog dlg = gd.dialog();
        activeDialog = dlg;
        gd.setOnDismiss(() -> { if (activeDialog == dlg) activeDialog = null; });
        gd.show();
    }

    private void performExport(SessionSummary summary) {
        runIo(() -> {
            NativeDrawerClient.ExportResult r = NativeDrawerClient.exportSession(act, summary.id());
            postUi(() -> {
                if (!r.ok()) {
                    toast(NativeTheme.f("导出失败：{0}", r.error()));
                    return;
                }
                toast(NativeTheme.f("已导出 {0} 个会话：{1}", r.count(), r.file()));
                if (r.file() != null && !r.file().isEmpty()) {
                    NativePathRouteHelper.shareFile(act, r.file(), "application/zip");
                }
            });
        });
    }

    private void toast(String msg) { UiToast.show(act, msg); }
}
