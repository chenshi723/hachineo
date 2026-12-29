package ha.chi.neo.ui.shell;

import android.content.ComponentCallbacks2;

/**
 * 中栏管理页与表面协调器共享的无环宿主契约及缓存/账号刷新策略。
 */
final class ShellSurfacePolicy {
    private ShellSurfacePolicy() {}

    interface Hooks {
        void onCenterPageVisibilityChanged(boolean open);
        void onOpenFilesAt(String path);
        void onOpenFileSource(String path);
        void onOpenTerminalAt(String cwd);
        default void onOpenTerminalAt(String cwd, String login) { onOpenTerminalAt(cwd); }
        void onCloseOverlayDrawer();
        void onHideKeyboard();
        default void onEvictHiddenTerminal() {}
    }

    static boolean shouldRefreshAccountState(String apiPath) {
        return apiPath != null && (apiPath.startsWith("/api/providers")
            || apiPath.startsWith("/api/codex/provider")
            || apiPath.startsWith("/api/login/")
            || apiPath.startsWith("/api/settings")
            || apiPath.startsWith("/api/app/upd_"));
    }

    static boolean shouldEvictStandbyOnTrim(int level) {
        return (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                && level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND;
    }
}
