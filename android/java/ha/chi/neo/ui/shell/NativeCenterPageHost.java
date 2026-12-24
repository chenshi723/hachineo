package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import ha.chi.neo.ui.theme.UiToast;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.pages.BookmarksPageView;
import ha.chi.neo.ui.pages.CapsPageView;
import ha.chi.neo.ui.pages.CenterPageHost;
import ha.chi.neo.ui.pages.CenterPageView;
import ha.chi.neo.ui.pages.ChangelogPageView;
import ha.chi.neo.ui.pages.ExtPageView;
import ha.chi.neo.ui.pages.HelpPageView;
import ha.chi.neo.ui.pages.ProjectsPageView;
import ha.chi.neo.ui.pages.SchedPageView;
import ha.chi.neo.ui.pages.SessionsPageView;
import ha.chi.neo.ui.pages.UsagePageView;
import ha.chi.neo.ui.theme.NativeTheme;

import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 原生中栏 9 个管理整页宿主（替代 centerSlotMgr WebView 槽位）：
 * 懒创建、切页即时停轮询、按内存压力回收后台缓存页、零触碰聊天/抽屉热路径。
 */
public final class NativeCenterPageHost implements CenterPageHost {
    interface CoordinatorHooks {
        void onOpenSettings(String cat, boolean triggerIssue, boolean focusProfile);
        void onOpenPath(String path, int line);
        void onCenterPageVisibilityChanged(boolean open);
        void onCloseSettingsIfOpen();
        void onPrepareBeforeOpen();
        void onPickFiles(Intent intent, Consumer<Uri[]> callback);
        void onCancelPendingFilePicks();
    }

    private static final Map<String, String> PAGE_TITLES = Map.of(
        "sessions", "对话", "projects", "项目", "sched", "定时任务",
        "bookmarks", "书签", "usage", "用量", "caps", "能力",
        "ext", "扩展", "help", "帮助", "changelog", "更新日志"
    );

    /** 离页确认闸门：按页对象身份与递增票据交付离页结果，保证批准一次、取消零写、换页/销毁后旧回调作废。 */
    public static final class LeaveGate {
        private Object activePage;
        private long ticket;
        private boolean destroyed;

        public void onPageActivated(Object page) { ticket++; activePage = page; }
        public void onPageCleared() { ticket++; activePage = null; }
        public void onDestroyed() { destroyed = true; ticket++; activePage = null; }
        public long currentTicket() { return ticket; }
        public Object activePage() { return activePage; }

        public void runGuarded(
            Object expectedPage, Function<Runnable, Boolean> confirmLeave, Runnable closeBeforeAfter, Runnable after
        ) {
            if (destroyed) return;
            if (activePage == null) { if (after != null) after.run(); return; }
            if (expectedPage != null && expectedPage != activePage) return;
            final Object pageSnapshot = activePage;
            final long myTicket = ++ticket;
            Runnable approve = () -> {
                if (destroyed || ticket != myTicket || activePage != pageSnapshot) return;
                ticket++;
                if (closeBeforeAfter != null) closeBeforeAfter.run();
                if (!destroyed && after != null) after.run();
            };
            boolean pending = confirmLeave != null && Boolean.TRUE.equals(confirmLeave.apply(approve));
            if (!pending) approve.run();
        }
    }

    private final Activity act;
    private final FrameLayout container;
    private final SessionDrawerView drawerView;
    private final NativeChatView chatView;
    private final ComposerView composerView;
    private final NativeWorkspaceTools tools;
    private final NativeWorkspaceController controller;
    private final NativeUiSyncHelper uiSync;
    private final NativeSurfaceCoordinator.ShellHooks shellHooks;
    private final CoordinatorHooks coordHooks;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService shareIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "center-page-share"); t.setDaemon(true); return t;
    });

    private final Map<String, CenterPageView> cache = new HashMap<>();
    private final Set<String> dirtyThemePages = new HashSet<>();
    private final LeaveGate leaveGate = new LeaveGate();
    private NativeTheme theme;
    private CenterPageView activePage;
    private String activePageId = "";
    private LiveStatusModels.LiveSnapshot latestSnapshot = LiveStatusModels.LiveSnapshot.EMPTY;
    private int insetL, insetT, insetR, insetB;
    private String cachedAppVersion;
    private boolean destroyed;

    NativeCenterPageHost(
        Activity act, NativeTheme theme, FrameLayout container, SessionDrawerView drawerView,
        NativeChatView chatView, ComposerView composerView, NativeWorkspaceTools tools,
        NativeWorkspaceController controller, NativeUiSyncHelper uiSync,
        NativeSurfaceCoordinator.ShellHooks shellHooks, CoordinatorHooks coordHooks
    ) {
        this.act = act; this.theme = theme; this.container = container; this.drawerView = drawerView;
        this.chatView = chatView; this.composerView = composerView; this.tools = tools;
        this.controller = controller; this.uiSync = uiSync; this.shellHooks = shellHooks; this.coordHooks = coordHooks;
    }

    static boolean isSupportedPage(String page) { return page != null && PAGE_TITLES.containsKey(page); }
    boolean isOpen() { return activePage != null; }
    String activePageId() { return activePageId; }

    void open(String page, String sub) {
        if (destroyed || !isSupportedPage(page)) return;
        CenterPageView cur = activePage;
        if (cur != null && !page.equals(activePageId)) {
            leaveGate.runGuarded(cur, cur::confirmLeave, null, () -> openConfirmed(page, sub));
            return;
        }
        openConfirmed(page, sub);
    }

    private void openConfirmed(String page, String sub) {
        if (destroyed || !isSupportedPage(page)) return;
        coordHooks.onCloseSettingsIfOpen();
        coordHooks.onPrepareBeforeOpen();

        boolean wasOpen = activePage != null;
        if (activePage != null && !page.equals(activePageId)) {
            coordHooks.onCancelPendingFilePicks();
            activePage.onLeave();
            activePage.asView().setVisibility(View.GONE);
        }

        CenterPageView target = cache.get(page);
        if (target == null) {
            target = createPage(page);
            if (target == null) return;
            cache.put(page, target);
            container.addView(target.asView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else if (dirtyThemePages.remove(page)) {
            target.applyTheme(theme);
        }

        activePage = target;
        activePageId = page;
        leaveGate.onPageActivated(target);
        target.setInsets(insetL, 0, insetR, insetB);
        target.asView().setVisibility(View.VISIBLE);
        container.setVisibility(View.VISIBLE);

        drawerView.setActivePage(page);
        chatView.setPageHeader(page, NativeTheme.t(PAGE_TITLES.getOrDefault(page, page)), "", this::close);
        if (!wasOpen) coordHooks.onCenterPageVisibilityChanged(true);

        target.onLiveSnapshot(latestSnapshot);
        target.onEnter(sub == null ? "" : sub);
    }

    boolean close() {
        if (destroyed || activePage == null) return false;
        CenterPageView cur = activePage;
        boolean[] closed = { false };
        leaveGate.runGuarded(cur, cur::confirmLeave, this::closeImmediate, () -> closed[0] = true);
        return closed[0];
    }

    public static void closeThenCore(
        boolean hasActive, Consumer<Runnable> confirmLeave, Runnable closeImmediate, Runnable after
    ) {
        LeaveGate g = new LeaveGate();
        if (hasActive) g.onPageActivated(Boolean.TRUE);
        g.runGuarded(hasActive ? Boolean.TRUE : null,
            confirmLeave == null ? null : cb -> { confirmLeave.accept(cb); return true; },
            closeImmediate, after);
    }

    void closeThen(Runnable after) {
        if (destroyed) return;
        CenterPageView cur = activePage;
        leaveGate.runGuarded(cur, cur == null ? null : cur::confirmLeave, this::closeImmediate,
            () -> { if (!destroyed && after != null) after.run(); });
    }

    boolean closeImmediate() {
        CenterPageView closing = activePage;
        if (closing == null) return false;
        activePage = null;
        activePageId = "";
        leaveGate.onPageCleared();
        coordHooks.onCancelPendingFilePicks();
        closing.onLeave();
        closing.asView().setVisibility(View.GONE);
        container.setVisibility(View.GONE);
        drawerView.setActivePage("");
        chatView.setPageHeader("", "", "", null);
        coordHooks.onCenterPageVisibilityChanged(false);
        return true;
    }

    boolean onBackPressed() {
        if (activePage == null) return false;
        if (activePage.onBackPressed()) return true;
        close();
        return true;
    }

    void applyTheme(NativeTheme next) {
        if (destroyed || next == null) return;
        theme = next;
        for (Map.Entry<String, CenterPageView> e : cache.entrySet()) {
            if (e.getValue() == activePage) { dirtyThemePages.remove(e.getKey()); e.getValue().applyTheme(next); }
            else dirtyThemePages.add(e.getKey());
        }
    }

    void setInsets(int l, int t, int r, int b) {
        insetL = Math.max(0, l); insetT = Math.max(0, t); insetR = Math.max(0, r); insetB = Math.max(0, b);
        if (activePage != null) activePage.setInsets(insetL, 0, insetR, insetB);
    }

    void onLiveSnapshot(LiveStatusModels.LiveSnapshot snap) {
        latestSnapshot = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap;
        if (!destroyed && activePage != null) activePage.onLiveSnapshot(latestSnapshot);
    }

    void onQuotaSignal() { if (!destroyed && activePage != null) activePage.onQuotaSignal(); }
    void onStreamEvent(NativeStreamEvent ev) { if (!destroyed && ev != null && activePage != null) activePage.onStreamEvent(ev); }
    void onPause() { if (!destroyed && activePage != null) activePage.onPause(); }
    void onResume() { if (!destroyed && activePage != null) activePage.onResume(); }

    void onLanguageChanged() {
        if (destroyed) return;
        evictInactive();
        if (activePage != null) {
            chatView.setPageHeader(activePageId, NativeTheme.t(PAGE_TITLES.getOrDefault(activePageId, activePageId)), "", this::close);
            activePage.onLanguageChanged();
        }
    }

    void onTrimMemory(int level) { if (!destroyed && NativeSurfaceCoordinator.shouldEvictStandbyOnTrim(level)) evictInactive(); }

    void evictInactive() {
        Iterator<Map.Entry<String, CenterPageView>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, CenterPageView> e = it.next();
            if (e.getValue() == activePage) continue;
            it.remove(); dirtyThemePages.remove(e.getKey());
            container.removeView(e.getValue().asView()); e.getValue().destroy();
        }
    }

    void destroy() {
        destroyed = true;
        leaveGate.onDestroyed();
        shareIo.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        closeImmediate();
        for (CenterPageView page : cache.values()) { container.removeView(page.asView()); page.destroy(); }
        cache.clear(); dirtyThemePages.clear();
    }

    private CenterPageView createPage(String page) {
        return switch (page) {
            case "bookmarks" -> new BookmarksPageView(act, theme, this);
            case "caps" -> new CapsPageView(act, theme, this);
            case "help" -> new HelpPageView(act, theme, this);
            case "changelog" -> new ChangelogPageView(act, theme, this);
            case "sessions" -> new SessionsPageView(act, theme, this);
            case "projects" -> new ProjectsPageView(act, theme, this);
            case "sched" -> new SchedPageView(act, theme, this);
            case "usage" -> new UsagePageView(act, theme, this);
            case "ext" -> new ExtPageView(act, theme, this);
            default -> null;
        };
    }

    // ── CenterPageHost implementation ─────────────────────────────────────

    @Override public String currentSessionId() { return controller.currentSessionId(); }
    @Override public String currentCwd() { return controller.currentEffectiveCwd(); }
    @Override public LiveStatusModels.LiveSnapshot latestLiveSnapshot() { return latestSnapshot; }
    @Override public List<SessionSummary> cachedSessions() { return controller.cachedSessions(); }

    @Override public String appVersion() {
        if (cachedAppVersion != null) return cachedAppVersion;
        try {
            PackageInfo pi = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            cachedAppVersion = pi != null && pi.versionName != null ? pi.versionName : "";
        } catch (Exception ignored) { /* 获取版本号失败时回落空串 */ cachedAppVersion = ""; }
        return cachedAppVersion;
    }

    @Override public void setPageHeader(String page, String title, String subtitle) {
        if (destroyed || activePage == null) return;
        String pg = (page == null || page.isEmpty()) ? activePageId : page;
        if (!pg.equals(activePageId)) return;
        String fallback = NativeTheme.t(PAGE_TITLES.getOrDefault(pg, pg));
        chatView.setPageHeader(pg, (title == null || title.isEmpty()) ? fallback : title,
            subtitle == null ? "" : subtitle, this::close);
    }

    @Override public void closePage() { if (!destroyed) close(); }
    @Override public void openPage(String page, String sub) { if (!destroyed) open(page, sub); }
    @Override public void openSettings(String cat, boolean triggerIssue, boolean focusProfile) { if (!destroyed) coordHooks.onOpenSettings(cat, triggerIssue, focusProfile); }

    @Override public void openSession(String sessionId, String query) {
        if (destroyed || sessionId == null || sessionId.isEmpty()) return;
        coordHooks.onCloseSettingsIfOpen();
        controller.onSwitchToSession(new SessionSummary(sessionId, "", 0L, 0L, false, 0, ""), query == null ? "" : query);
    }

    @Override public void openBookmark(DrawerModels.BookmarkItem item) {
        if (destroyed || item == null || item.sid().isEmpty()) return;
        coordHooks.onCloseSettingsIfOpen();
        controller.onSwitchToBookmark(item);
    }

    @Override public void newChat(String projectId, String projectPath, String projectName) {
        if (destroyed) return;
        coordHooks.onCloseSettingsIfOpen();
        controller.onSwitchToNewChat(projectId == null ? "" : projectId,
            projectPath == null ? "" : projectPath, projectName == null ? "" : projectName);
    }

    @Override public void insertDraft(String text) {
        if (destroyed || text == null || text.isEmpty()) return;
        coordHooks.onCloseSettingsIfOpen();
        closeThen(() -> {
            String cur = composerView.currentInputText();
            String merged = cur.isEmpty() ? (text + " ") : (cur + (cur.endsWith(" ") ? "" : " ") + text + " ");
            composerView.setInputText(merged, true);
        });
    }

    @Override public void openCmdPalette() {
        if (destroyed) return;
        coordHooks.onCloseSettingsIfOpen();
        closeThen(() -> {
            String cur = composerView.currentInputText();
            composerView.setInputText(cur.startsWith("/") ? cur : ("/" + cur), true);
        });
    }

    @Override public void openFiles(String path) { if (!destroyed) shellHooks.onOpenFilesAt(path == null ? "" : path); }
    @Override public void openPath(String path, int line) { if (!destroyed && path != null && !path.isEmpty()) coordHooks.onOpenPath(path, line); }
    @Override public void openTerminal(String cwd, String login) { if (!destroyed) shellHooks.onOpenTerminalAt(cwd == null ? "" : cwd, login == null ? "" : login); }
    @Override public void openGit(String cwd) { if (!destroyed && tools != null) tools.openGit(cwd == null ? "" : cwd); }
    @Override public void openBrowser(String url) { if (!destroyed && tools != null) tools.browser(url == null ? "" : url); }

    @Override public void openExternalUrl(String url) {
        if (destroyed || url == null || url.trim().isEmpty()) return;
        try {
            act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())));
        } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
            toast(NativeTheme.t("这台设备上没有能处理它的应用"));
        }
    }

    @Override public void pickFiles(String mime, boolean multiple, Consumer<Uri[]> callback) {
        if (destroyed || callback == null) return;
        Intent intent = NativeHostBridge.pickFilesIntent(multiple);
        String m = (mime == null || mime.trim().isEmpty()) ? "*/*" : mime.trim();
        if ("application/zip".equalsIgnoreCase(m)) {
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        } else intent.setType(m);
        coordHooks.onPickFiles(intent, callback);
    }

    @Override public void saveAsFromGateway(String gatewayPath, String suggestedName, String mime) { if (!destroyed) NativeSaveAsHelper.startSaveAs(act, gatewayPath, suggestedName, mime); }
    @Override public void saveAsBytes(byte[] data, String suggestedName, String mime) { if (!destroyed) NativeSaveAsHelper.startSaveBytes(act, data, suggestedName, mime, null); }

    @Override public void shareLocalFile(File file, String mime) {
        if (destroyed || file == null) return;
        final Context appCtx = act.getApplicationContext();
        final String mimeHint = mime == null ? "" : mime;
        try {
            shareIo.execute(() -> {
                try {
                    File staged = NativeHostBridge.prepareLocalShareFile(appCtx, file);
                    ui.post(() -> {
                        if (destroyed || act.isFinishing() || act.isDestroyed()) return;
                        try { NativeHostBridge.sendSharedFile(act, staged, mimeHint); }
                        catch (Exception e) { toast(NativeTheme.t("这台设备上没有能处理它的应用")); }
                    });
                } catch (Exception e) {
                    ui.post(() -> { if (!destroyed) toast(NativeTheme.f("加载失败：{0}", e.getMessage() == null ? "error" : e.getMessage())); });
                }
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁期间忽略分享任务 */ }
    }

    @Override public void shareGatewayFile(String path, String mime) { if (!destroyed && path != null && !path.isEmpty()) NativePathRouteHelper.shareFile(act, path, mime == null ? "" : mime); }

    @Override public void onDataMutated(String apiPath) {
        if (destroyed || apiPath == null) return;
        controller.onSurfaceDataMutated(apiPath);
        if (NativeSurfaceCoordinator.shouldRefreshAccountState(apiPath)) uiSync.refreshAccountState();
    }

    @Override public void toast(String message) {
        if (destroyed || message == null || message.isEmpty()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) UiToast.show(act, theme, message);
        else ui.post(() -> { if (!destroyed) UiToast.show(act, theme, message); });
    }

    @Override public void copyText(String label, String text) {
        if (destroyed || text == null) return;
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label == null ? NativeTheme.appLabel() : label, text));
        toast(NativeTheme.t("已复制"));
    }
}
