package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.graphics.Bitmap;
import android.net.Uri;
import android.util.DisplayMetrics;
import android.view.View;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.composer.ComposerCallbacks;
import ha.chi.neo.ui.drawer.DrawerCallbacks;
import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.LiveStatusQueries;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemePrefs;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 纯 JVM 响应式布局计算与折叠状态缓存辅助（零动画，≤ 450 行）。
 */
public final class ShellLayoutHelper {
    private ShellLayoutHelper() {}

    public static boolean isWideWindowPx(int widthPx, int minWidePx) {
        return widthPx > 0 && minWidePx > 0 && widthPx >= minWidePx;
    }

    public static final int OVERLAY_DRAWER_MIN_DP = 200;
    public static final int OVERLAY_DRAWER_MAX_DP = ThemePrefs.MAX_DRAWER_W_DP;
    public static final int OVERLAY_DRAWER_MARGIN_DP = 40;

    public static int drawerWidthPx(int containerW, float density, int maxCapPx) {
        float d = Math.max(1f, density);
        int minPx = Math.round(240f * d);
        int cap = maxCapPx > 0 ? maxCapPx : Math.round(560f * d);
        if (containerW <= 0) return cap;
        int marginPx = Math.round(56f * d);
        int avail = Math.max(0, containerW - marginPx);
        int target = Math.min(cap, Math.max(minPx, avail));
        return Math.min(containerW, Math.max(0, target));
    }

    public static int clampOverlayDrawerDp(int widthDp) {
        return Math.max(OVERLAY_DRAWER_MIN_DP, Math.min(OVERLAY_DRAWER_MAX_DP, widthDp));
    }

    public static int parseOverlayDrawerDp(String raw) {
        if (raw == null || raw.trim().isEmpty()) return ThemePrefs.DEFAULT_DRAWER_W_DP;
        try {
            return clampOverlayDrawerDp(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            /* 非法宽度字符串回退默认 286dp */
            return ThemePrefs.DEFAULT_DRAWER_W_DP;
        }
    }

    /** 浮层抽屉可拖拽宽度：窄屏可缩至 200dp，最宽留出 40dp 遮罩触区（且不超过 560dp 与容器宽度）。 */
    public static int overlayDrawerWidthPx(int containerW, float density, int wantedPx) {
        float d = Math.max(1f, density);
        int minPx = Math.round(OVERLAY_DRAWER_MIN_DP * d);
        int maxCapPx = Math.round(OVERLAY_DRAWER_MAX_DP * d);
        if (containerW <= 0) return Math.max(minPx, Math.min(maxCapPx, wantedPx));
        int marginPx = Math.round(OVERLAY_DRAWER_MARGIN_DP * d);
        int avail = Math.max(0, containerW - marginPx);
        int maxPx = Math.min(containerW, Math.min(maxCapPx, Math.max(minPx, avail)));
        int floorPx = Math.min(minPx, maxPx);
        return Math.max(floorPx, Math.min(maxPx, wantedPx));
    }

    /** 浮层抽屉是否具备有效缩放空间（超小自由窗口 ≤ 240dp 时隐藏外缘拖拽条，避免盖住抽屉内按钮）。 */
    public static boolean canResizeOverlayDrawer(int containerW, float density) {
        if (containerW <= 0) return false;
        float d = Math.max(1f, density);
        int minPx = Math.round(OVERLAY_DRAWER_MIN_DP * d);
        int marginPx = Math.round(OVERLAY_DRAWER_MARGIN_DP * d);
        return containerW - marginPx > minPx;
    }

    /** 浮层外框宽度 = 抽屉宽度 + 半个分栏条触区，使拖拽条正好骑在抽屉外缘且不溢出容器。 */
    public static int overlayPanelWidthPx(int containerW, int drawerWidthPx, int splitHitPx) {
        int safeDrawer = Math.max(0, drawerWidthPx);
        int halfHit = Math.max(0, splitHitPx) / 2;
        int desired = safeDrawer + halfHit;
        return containerW > 0 ? Math.min(containerW, desired) : desired;
    }

    public static int horizontalReadingPadPx(int widthPx, int colCapPx, int basePadPx) {
        int safeBase = Math.max(0, basePadPx);
        if (widthPx <= 0 || colCapPx <= 0 || widthPx <= colCapPx) return safeBase;
        return safeBase + (widthPx - colCapPx) / 2;
    }

    public static int clampInputMinWidthPx(int pillWidthPx, int minEditPx) {
        int safeMin = Math.max(1, minEditPx);
        if (pillWidthPx <= 0) return safeMin;
        return Math.max(1, Math.min(pillWidthPx, safeMin));
    }

    public static final class FoldState {
        private final Set<String> expandedToolSteps = new HashSet<>();
        private final Map<String, Boolean> agentStripExpansion = new HashMap<>();
        private final Set<String> expandedCodeIds = new HashSet<>();
        private final Map<String, Integer> codeScrollX = new HashMap<>();

        public boolean isToolStepExpanded(String entryId) {
            return entryId != null && !entryId.isEmpty() && expandedToolSteps.contains(entryId);
        }

        public void setToolStepExpanded(String entryId, boolean expanded) {
            if (entryId == null || entryId.isEmpty()) return;
            if (expanded) expandedToolSteps.add(entryId);
            else expandedToolSteps.remove(entryId);
        }

        public boolean isAgentsStripExpanded(String blockId) {
            return isAgentsStripExpanded(blockId, true);
        }

        public boolean isAgentsStripExpanded(String blockId, boolean defaultExpanded) {
            return blockId != null && !blockId.isEmpty() && agentStripExpansion.getOrDefault(blockId, defaultExpanded);
        }

        public void setAgentsStripExpanded(String blockId, boolean expanded) {
            if (blockId != null && !blockId.isEmpty()) agentStripExpansion.put(blockId, expanded);
        }

        public boolean isCodeExpanded(String blockId) {
            return blockId != null && !blockId.isEmpty() && expandedCodeIds.contains(blockId);
        }

        public void setCodeExpanded(String blockId, boolean expanded) {
            if (blockId == null || blockId.isEmpty()) return;
            if (expanded) expandedCodeIds.add(blockId);
            else expandedCodeIds.remove(blockId);
        }

        public int getCodeScrollX(String blockId) {
            Integer v = codeScrollX.get(blockId);
            return v == null ? 0 : v;
        }

        public void saveCodeScrollX(String blockId, int scrollX) {
            if (blockId != null && !blockId.isEmpty()) codeScrollX.put(blockId, scrollX);
        }

        public void clear() {
            expandedToolSteps.clear();
            agentStripExpansion.clear();
            expandedCodeIds.clear();
            codeScrollX.clear();
        }
    }

    static int resolveInitialDrawerWidthDp(Activity act, NativeTheme theme) {
        if (NativeHostBridge.readUiPrefs(act).containsKey(ThemePrefs.KEY_DRAWER_W)) {
            return ThemePrefs.readDrawerWidthDp(act);
        }
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        float d = Math.max(1f, theme.density);
        float wDp = dm.widthPixels / d;
        float hDp = dm.heightPixels / d;
        if (hDp < 500f && wDp > hDp && wDp >= 720f) return ThemePrefs.MIN_DRAWER_W_DP;
        return ThemePrefs.DEFAULT_DRAWER_W_DP;
    }

    static boolean samePlacement(WorkspaceGeometry.Plan a, WorkspaceGeometry.Plan b) {
        return a.drawerDocked() == b.drawerDocked() && a.canDockDrawer() == b.canDockDrawer()
            && (a.files().width() > 0) == (b.files().width() > 0) && a.filesOverlay() == b.filesOverlay()
            && a.terminalDocked() == b.terminalDocked() && a.terminalOverlay() == b.terminalOverlay()
            && (a.chat().start() == 0) == (b.chat().start() == 0)
            && (a.files().start() == 0) == (b.files().start() == 0);
    }

    static int edgeInset(WorkspaceGeometry.Span span, int total, boolean rtl, boolean left, int sysL, int sysR) {
        int x = span.physicalStart(total, rtl);
        int cutout = left ? sysL - x : sysR - (total - x - span.width());
        return Math.max(0, Math.min(cutout, span.width()));
    }

    static void dispatchSplitInsets(
        WorkspaceColumns columns, WorkspaceGeometry.Plan plan,
        int sysL, int sysT, int sysR, int sysB, boolean inMeasure,
        ha.chi.neo.ui.drawer.SessionDrawerView drawerView,
        NativeChatView chatView, ha.chi.neo.ui.composer.ComposerView composerView,
        NativeSurfaceCoordinator surfaces, ha.chi.neo.ui.files.WorkspaceFilesController files, View endPane
    ) {
        boolean rtl = columns.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int total = columns.windowWidth();
        int top = Math.max(0, sysT - columns.readingHeight().start());
        int bottom = Math.max(0, sysB - (columns.windowHeight() - columns.readingHeight().end()));
        int chatLeft = edgeInset(plan.chat(), total, rtl, true, sysL, sysR);
        int chatRight = edgeInset(plan.chat(), total, rtl, false, sysL, sysR);
        WorkspaceGeometry.Span side = plan.drawerDocked() ? plan.drawer() : plan.chat();
        drawerView.applySystemInsets(edgeInset(side, total, rtl, true, sysL, sysR), top,
            edgeInset(side, total, rtl, false, sysL, sysR), bottom);
        chatView.applySystemInsets(chatLeft, top, chatRight, 0, inMeasure);
        composerView.applySystemInsets(chatLeft, chatRight, bottom);
        if (surfaces != null) {
            surfaces.setCenterInsets(chatLeft, top, chatRight, bottom);
            surfaces.setWindowInsets(sysL, sysT, sysR, sysB);
        }
        files.setInsets(edgeInset(plan.files(), total, rtl, true, sysL, sysR), top,
            edgeInset(plan.files(), total, rtl, false, sysL, sysR), bottom);
        if (endPane != null) {
            WorkspaceGeometry.Span span = plan.terminal();
            int l = edgeInset(span, total, rtl, true, sysL, sysR), r = edgeInset(span, total, rtl, false, sysL, sysR);
            if (endPane.getPaddingLeft() != l || endPane.getPaddingTop() != top
                    || endPane.getPaddingRight() != r || endPane.getPaddingBottom() != bottom) {
                endPane.setPadding(l, top, r, bottom);
            }
        }
    }

    static void syncTopAndChatInsets(
        WorkspaceColumns columns, WorkspaceGeometry.Plan plan,
        int sysL, int sysT, int sysR, boolean inMeasure, NativeChatView chatView
    ) {
        int total = columns.windowWidth();
        boolean rtl = columns.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int top = Math.max(0, sysT - columns.readingHeight().start());
        chatView.applySystemInsets(
            edgeInset(plan.chat(), total, rtl, true, sysL, sysR), top,
            edgeInset(plan.chat(), total, rtl, false, sysL, sysR), 0, inMeasure);
    }

    static ha.chi.neo.ui.files.WorkspaceFilesController.Source fileSource(ha.chi.neo.ui.net.WorkspaceFileClient c) {
        return new ha.chi.neo.ui.files.WorkspaceFilesController.Source() {
            @Override public ha.chi.neo.ui.model.WorkspaceFiles.Directory list(String p) throws java.io.IOException { return c.list(p); }
            @Override public ha.chi.neo.ui.model.WorkspaceFiles.Directory list(String p, boolean h) throws java.io.IOException { return c.list(p, h); }
            @Override public ha.chi.neo.ui.model.WorkspaceFiles.Document file(String p) throws java.io.IOException { return c.file(p); }
            @Override public ha.chi.neo.ui.model.WorkspaceFiles.Document diff(String p) throws java.io.IOException { return c.diff(p); }
            @Override public void createFile(String p) throws java.io.IOException { c.createFile(p); }
            @Override public void mkdir(String p) throws java.io.IOException { c.mkdir(p); }
            @Override public void rename(String f, String n) throws java.io.IOException { c.rename(f, n); }
            @Override public void delete(String p) throws java.io.IOException { c.delete(p); }
        };
    }

    public static DrawerCallbacks drawerProxy(java.util.function.Supplier<DrawerCallbacks> ref) {
        return new DrawerDelegateProxy(ref);
    }

    static DrawerCallbacks drawerProxy(NativeWorkspaceController[] ref) {
        return drawerProxy(() -> ref == null || ref.length == 0 || ref[0] == null ? null : ref[0].drawerCallbacks());
    }

    public static ComposerCallbacks composerProxy(Supplier<? extends ComposerCallbacks> ref) {
        return new ComposerDelegateProxy(ref);
    }

    static ComposerCallbacks composerProxy(NativeWorkspaceController[] ref) {
        return composerProxy(() -> ref == null || ref.length == 0 ? null : ref[0]);
    }

    private static final class ComposerDelegateProxy implements ComposerCallbacks {
        private final Supplier<? extends ComposerCallbacks> ref;
        ComposerDelegateProxy(Supplier<? extends ComposerCallbacks> ref) { this.ref = ref; }
        private ComposerCallbacks c() { return ref == null ? null : ref.get(); }
        @Override public void onSendMessage(String t, List<ComposerModels.AttachmentItem> a, String i, String m) { var c = c(); if (c != null) c.onSendMessage(t, a, i, m); }
        @Override public void onAbortRun() { var c = c(); if (c != null) c.onAbortRun(); }
        @Override public void onPickFiles() { var c = c(); if (c != null) c.onPickFiles(); }
        @Override public void onTakePhoto() { var c = c(); if (c != null) c.onTakePhoto(); }
        @Override public void onTakeScreenshot() { var c = c(); if (c != null) c.onTakeScreenshot(); }
        @Override public void onQuickAllowPerm(String p) { var c = c(); if (c != null) c.onQuickAllowPerm(p); }
        @Override public void onBatchAllowPerms(List<String> ps) { var c = c(); if (c != null) c.onBatchAllowPerms(ps); }
        @Override public void onJumpToPerm(String p) { var c = c(); if (c != null) c.onJumpToPerm(p); }
        @Override public void onStopBgTask(String t) { var c = c(); if (c != null) c.onStopBgTask(t); }
        @Override public void onQueuePromote(String q) { var c = c(); if (c != null) c.onQueuePromote(q); }
        @Override public void onQueueRemove(String q) { var c = c(); if (c != null) c.onQueueRemove(q); }
        @Override public void onQueueClear(List<String> qs) { var c = c(); if (c != null) c.onQueueClear(qs); }
        @Override public void onInterruptedContinue(LiveStatusModels.InterruptedRun r) { var c = c(); if (c != null) c.onInterruptedContinue(r); }
        @Override public void onInterruptedResend(LiveStatusModels.InterruptedRun r) { var c = c(); if (c != null) c.onInterruptedResend(r); }
        @Override public void onInterruptedDismiss(String id) { var c = c(); if (c != null) c.onInterruptedDismiss(id); }
        @Override public void onChangePermMode(String m) { var c = c(); if (c != null) c.onChangePermMode(m); }
        @Override public void onLoadModelsCatalog(String b, Consumer<ComposerModels.ModelsCatalog> cb) { var c = c(); if (c != null) c.onLoadModelsCatalog(b, cb); }
        @Override public void onSelectSessionModel(String p, String m, String e, boolean r) { var c = c(); if (c != null) c.onSelectSessionModel(p, m, e, r); }
        @Override public void onQuerySlashCommands(Consumer<List<ComposerModels.SlashCommandItem>> cb) { var c = c(); if (c != null) c.onQuerySlashCommands(cb); }
        @Override public void onQueryFiles(String d, String q, Consumer<ComposerCodec.FilesPage> cb) { var c = c(); if (c != null) c.onQueryFiles(d, q, cb); }
        @Override public void onOpenQuotaHint() { var c = c(); if (c != null) c.onOpenQuotaHint(); }
        @Override public void onOpenUsagePage() { var c = c(); if (c != null) c.onOpenUsagePage(); }
        @Override public boolean onBrowseFiles() { var c = c(); return c != null && c.onBrowseFiles(); }
        @Override public void onNewSession() { var c = c(); if (c != null) c.onNewSession(); }
        @Override public void onOpenCapabilities() { var c = c(); if (c != null) c.onOpenCapabilities(); }
        @Override public void onPreviewAttachment(ComposerModels.AttachmentItem att) { var c = c(); if (c != null) c.onPreviewAttachment(att); }
        @Override public boolean onLoadAttachmentThumb(String p, int px, Consumer<Bitmap> cb) { var c = c(); return c != null && c.onLoadAttachmentThumb(p, px, cb); }
        @Override public void onTakeScreenshotDelayed(int delaySec) { var c = c(); if (c != null) c.onTakeScreenshotDelayed(delaySec); }
        @Override public void onProjectClick() { var c = c(); if (c != null) c.onProjectClick(); }
        @Override public void onReceiveContentUris(List<Uri> uris) { var c = c(); if (c != null) c.onReceiveContentUris(uris); }
    }

    private static final class DrawerDelegateProxy implements DrawerCallbacks {
        private final java.util.function.Supplier<DrawerCallbacks> ref;
        DrawerDelegateProxy(java.util.function.Supplier<DrawerCallbacks> ref) { this.ref = ref; }
        private DrawerCallbacks d() { return ref == null ? null : ref.get(); }
        @Override public void onNewChat() { if (d() != null) d().onNewChat(); }
        @Override public void onSelectSession(ha.chi.neo.ui.model.SessionSummary s, String q) { if (d() != null) d().onSelectSession(s, q); }
        @Override public void onRefreshSessions() { if (d() != null) d().onRefreshSessions(); }
        @Override public void onLoadMoreSessions() { if (d() != null) d().onLoadMoreSessions(); }
        @Override public void onSearchSessions(String q) { if (d() != null) d().onSearchSessions(q); }
        @Override public void onPinSession(ha.chi.neo.ui.model.SessionSummary s, boolean p) { if (d() != null) d().onPinSession(s, p); }
        @Override public void onRenameSession(ha.chi.neo.ui.model.SessionSummary s, String n) { if (d() != null) d().onRenameSession(s, n); }
        @Override public void onSetMiscSession(ha.chi.neo.ui.model.SessionSummary s, boolean m) { if (d() != null) d().onSetMiscSession(s, m); }
        @Override public void onTrashSession(ha.chi.neo.ui.model.SessionSummary s) { if (d() != null) d().onTrashSession(s); }
        @Override public void onClearMiscSessions(java.util.List<String> ids) { if (d() != null) d().onClearMiscSessions(ids); }
        @Override public void onLoadTrash() { if (d() != null) d().onLoadTrash(); }
        @Override public void onRestoreTrash(String id) { if (d() != null) d().onRestoreTrash(id); }
        @Override public void onPurgeTrash(String id) { if (d() != null) d().onPurgeTrash(id); }
        @Override public void onEmptyTrash() { if (d() != null) d().onEmptyTrash(); }
        @Override public void onLoadBookmarks() { if (d() != null) d().onLoadBookmarks(); }
        @Override public void onOpenBookmark(ha.chi.neo.ui.model.DrawerModels.BookmarkItem b) { if (d() != null) d().onOpenBookmark(b); }
        @Override public void onDeleteBookmark(String id) { if (d() != null) d().onDeleteBookmark(id); }
        @Override public void onOpenSessionsPage() { if (d() != null) d().onOpenSessionsPage(); }
        @Override public void onOpenBookmarksPage() { if (d() != null) d().onOpenBookmarksPage(); }
        @Override public void onNavPinsChanged(java.util.List<String> pins) { if (d() != null) d().onNavPinsChanged(pins); }
        @Override public void onOpenProjects() { if (d() != null) d().onOpenProjects(); }
        @Override public void onOpenScheduledTasks() { if (d() != null) d().onOpenScheduledTasks(); }
        @Override public void onOpenExtensions() { if (d() != null) d().onOpenExtensions(); }
        @Override public void onOpenCapabilities() { if (d() != null) d().onOpenCapabilities(); }
        @Override public void onOpenUsage() { if (d() != null) d().onOpenUsage(); }
        @Override public void onOpenHelp() { if (d() != null) d().onOpenHelp(); }
        @Override public void onOpenChangelog() { if (d() != null) d().onOpenChangelog(); }
        @Override public void onCustomizePins() { if (d() != null) d().onCustomizePins(); }
        @Override public void onToggleBookmarks() { if (d() != null) d().onToggleBookmarks(); }
        @Override public void onToggleTrash() { if (d() != null) d().onToggleTrash(); }
        @Override public void onToggleSearch() { if (d() != null) d().onToggleSearch(); }
        @Override public void onMoveSessionToProject(ha.chi.neo.ui.model.SessionSummary s) { if (d() != null) d().onMoveSessionToProject(s); }
        @Override public void onExportSession(ha.chi.neo.ui.model.SessionSummary s) { if (d() != null) d().onExportSession(s); }
    }

    static String formatSubtitle(LiveStatusQueries.ChatSubtitleStatus st) {
        return switch (st.kind()) {
            case CLOSED -> "";
            case LOADING -> NativeTheme.t("加载中…");
            case ERROR -> NativeTheme.t("出错");
            case WAITING_PERM -> NativeTheme.t("等待确认");
            case GENERATING -> NativeTheme.t("生成中…");
            case OTHER_PERM_DRAFT -> NativeTheme.t("有新对话待确认 · 见侧栏「未保存的新对话」");
            case OTHER_PERM_SESSION -> NativeTheme.t("另一个会话在等你确认 · 打开会话列表查看");
            case IDLE_BG_TASKS -> NativeTheme.f("就绪 · {0} 个后台任务运行中", st.count());
            case IDLE_BG_WRAPPING -> NativeTheme.t("就绪 · 后台任务收尾中");
            case OTHER_RUNNING -> NativeTheme.f("另有 {0} 个会话在生成", st.count());
            case READY -> NativeTheme.t("就绪");
            case CONNECTING -> NativeTheme.t("连接中…");
        };
    }

    static int subtitleColor(LiveStatusQueries.ChatSubtitleStatus st, NativeTheme theme) {
        return switch (st.kind()) {
            case ERROR -> theme.errColor;
            case WAITING_PERM, OTHER_PERM_DRAFT, OTHER_PERM_SESSION -> theme.warnColor;
            case GENERATING -> theme.accent;
            case CONNECTING -> theme.fgMuted;
            default -> theme.fgSub;
        };
    }
}
