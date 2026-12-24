package ha.chi.neo.ui.drawer;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.SessionSummary;

import java.util.List;

/**
 * 左栏原生抽屉向宿主 ui/shell 派发的业务动作回调（严格遵守 ui/drawer 禁依赖 ui/net 红线）。
 */
public interface DrawerCallbacks {
    void onNewChat();
    void onSelectSession(SessionSummary summary, String searchQuery);
    void onRefreshSessions();
    void onLoadMoreSessions();
    void onSearchSessions(String query);
    void onPinSession(SessionSummary summary, boolean pin);
    void onRenameSession(SessionSummary summary, String newTitle);
    void onSetMiscSession(SessionSummary summary, boolean misc);
    void onTrashSession(SessionSummary summary);
    void onClearMiscSessions(List<String> ids);
    void onLoadTrash();
    void onRestoreTrash(String id);
    void onPurgeTrash(String id);
    void onEmptyTrash();
    void onLoadBookmarks();
    void onOpenBookmark(DrawerModels.BookmarkItem bm);
    void onDeleteBookmark(String bookmarkId);
    default void onOpenSessionsPage() {}
    default void onOpenBookmarksPage() {}
    default void onOpenProjects() {}
    default void onOpenScheduledTasks() {}
    default void onOpenExtensions() {}
    default void onOpenCapabilities() {}
    default void onOpenUsage() {}
    default void onOpenHelp() {}
    default void onOpenChangelog() {}
    default void onCustomizePins() {}
    default void onNavPinsChanged(List<String> pins) {}
    default void onToggleBookmarks() {}
    default void onToggleTrash() {}
    default void onToggleSearch() {}
    default void onMoveSessionToProject(SessionSummary summary) {}
    default void onExportSession(SessionSummary summary) {}

    static DrawerCallbacks withNavHandlers(
        DrawerCallbacks base,
        Runnable onProjects,
        Runnable onScheduledTasks,
        Runnable onExtensions
    ) {
        return withNavHandlers(base, onProjects, onScheduledTasks, onExtensions, null, null, null, null, null);
    }

    static DrawerCallbacks withNavHandlers(
        DrawerCallbacks base,
        Runnable onProjects,
        Runnable onScheduledTasks,
        Runnable onExtensions,
        Runnable onCapabilities,
        Runnable onUsage,
        Runnable onHelp,
        Runnable onChangelog,
        Runnable onCustomizePins
    ) {
        return new DrawerCallbacks() {
            @Override public void onNewChat() { if (base != null) base.onNewChat(); }
            @Override public void onSelectSession(SessionSummary s, String q) { if (base != null) base.onSelectSession(s, q); }
            @Override public void onRefreshSessions() { if (base != null) base.onRefreshSessions(); }
            @Override public void onLoadMoreSessions() { if (base != null) base.onLoadMoreSessions(); }
            @Override public void onSearchSessions(String q) { if (base != null) base.onSearchSessions(q); }
            @Override public void onPinSession(SessionSummary s, boolean p) { if (base != null) base.onPinSession(s, p); }
            @Override public void onRenameSession(SessionSummary s, String n) { if (base != null) base.onRenameSession(s, n); }
            @Override public void onSetMiscSession(SessionSummary s, boolean m) { if (base != null) base.onSetMiscSession(s, m); }
            @Override public void onTrashSession(SessionSummary s) { if (base != null) base.onTrashSession(s); }
            @Override public void onClearMiscSessions(List<String> ids) { if (base != null) base.onClearMiscSessions(ids); }
            @Override public void onLoadTrash() { if (base != null) base.onLoadTrash(); }
            @Override public void onRestoreTrash(String id) { if (base != null) base.onRestoreTrash(id); }
            @Override public void onPurgeTrash(String id) { if (base != null) base.onPurgeTrash(id); }
            @Override public void onEmptyTrash() { if (base != null) base.onEmptyTrash(); }
            @Override public void onLoadBookmarks() { if (base != null) base.onLoadBookmarks(); }
            @Override public void onOpenBookmark(DrawerModels.BookmarkItem b) { if (base != null) base.onOpenBookmark(b); }
            @Override public void onDeleteBookmark(String id) { if (base != null) base.onDeleteBookmark(id); }
            @Override public void onOpenSessionsPage() { if (base != null) base.onOpenSessionsPage(); }
            @Override public void onOpenBookmarksPage() { if (base != null) base.onOpenBookmarksPage(); }
            @Override public void onNavPinsChanged(List<String> pins) { if (base != null) base.onNavPinsChanged(pins); }
            @Override public void onOpenProjects() { if (onProjects != null) onProjects.run(); }
            @Override public void onOpenScheduledTasks() { if (onScheduledTasks != null) onScheduledTasks.run(); }
            @Override public void onOpenExtensions() { if (onExtensions != null) onExtensions.run(); }
            @Override public void onOpenCapabilities() {
                if (onCapabilities != null) onCapabilities.run();
                else if (base != null) base.onOpenCapabilities();
            }
            @Override public void onOpenUsage() {
                if (onUsage != null) onUsage.run();
                else if (base != null) base.onOpenUsage();
            }
            @Override public void onOpenHelp() {
                if (onHelp != null) onHelp.run();
                else if (base != null) base.onOpenHelp();
            }
            @Override public void onOpenChangelog() {
                if (onChangelog != null) onChangelog.run();
                else if (base != null) base.onOpenChangelog();
            }
            @Override public void onCustomizePins() {
                if (onCustomizePins != null) onCustomizePins.run();
                else if (base != null) base.onCustomizePins();
            }
            @Override public void onToggleBookmarks() { if (base != null) base.onToggleBookmarks(); }
            @Override public void onToggleTrash() { if (base != null) base.onToggleTrash(); }
            @Override public void onToggleSearch() { if (base != null) base.onToggleSearch(); }
            @Override public void onMoveSessionToProject(SessionSummary s) { if (base != null) base.onMoveSessionToProject(s); }
            @Override public void onExportSession(SessionSummary s) { if (base != null) base.onExportSession(s); }
        };
    }
}
