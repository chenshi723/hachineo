package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.drawer.DrawerAccountPopover.Action;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.List;

/**
 * 左下角账户弹出菜单构造器（1:1 对齐主力 13-nav-menus.js:487-533）：
 * 设置 / 头像与昵称 / 切换接口与账户 / 用量 / 更新(动态角标) / --- / 帮助 / 更新日志 / 到 GitHub 反馈 / 交流群·讨论区
 * + 仅官方登录模式且登录态已知时显示条件分割线与「退出登录」(红字确认)或「登录账户」
 * + 在末尾附加「流畅度压测台」入口（正式版同步开放）。
 */
public final class NativeSettingsEntry {
    interface Router {
        void openSettings(String cat, boolean triggerIssue, boolean focusProfile);
        void openCenterPage(String pageId, String sub);
        void confirmLogout();
        void closeSettings();
    }

    private final Router router;
    private final Runnable onOpenChaosConsole;

    private boolean loginMode;
    private Boolean loggedIn;
    private int updateCount;

    public NativeSettingsEntry(
        NativeSurfaceCoordinator surfaces,
        NativeUiSyncHelper uiSync,
        NativeChatView chat,
        Runnable onOpenChaosConsole
    ) {
        this(new Router() {
            @Override public void openSettings(String cat, boolean triggerIssue, boolean focusProfile) {
                surfaces.openSettings(cat, triggerIssue, focusProfile);
            }
            @Override public void openCenterPage(String pageId, String sub) {
                surfaces.openCenterPage(pageId, sub);
            }
            @Override public void confirmLogout() {
                uiSync.confirmLogout(chat.currentTheme());
            }
            @Override public void closeSettings() {
                surfaces.closeSettings();
            }
        }, onOpenChaosConsole);
    }

    NativeSettingsEntry(Router router, Runnable onOpenChaosConsole) {
        this.router = router;
        this.onOpenChaosConsole = onOpenChaosConsole;
    }

    public void updateAccountState(boolean loginMode, Boolean loggedIn, int updateCount) {
        this.loginMode = loginMode;
        this.loggedIn = loggedIn;
        this.updateCount = Math.max(0, updateCount);
    }

    public List<Action> actions() {
        String updSmall = updateCount > 0 ? NativeTheme.f("有 {0} 项可更新", updateCount) : "";
        List<Action> list = new ArrayList<>(13);
        list.add(new Action("设置", "ic_settings", false, false, "",
            () -> router.openSettings("", false, false)));
        list.add(new Action("头像与昵称", "ic_tool_edit", false, false, "",
            () -> router.openSettings("general", false, true)));
        list.add(new Action("切换接口 / 账户", "ic_swap", false, false, "",
            () -> router.openSettings("provider", false, false)));
        list.add(new Action("用量", "ic_usage", false, false, "",
            () -> router.openCenterPage("usage", "")));
        list.add(new Action("更新", "ic_refresh", false, false, updSmall,
            () -> router.openSettings("update", false, false)));
        list.add(new Action("帮助", "ic_help", true, false, "",
            () -> router.openCenterPage("help", "")));
        list.add(new Action("更新日志", "ic_changelog", false, false, "",
            () -> router.openCenterPage("changelog", "")));
        list.add(new Action("到 GitHub 反馈", "ic_tool_msg", false, false, "",
            () -> router.openSettings("trouble", true, false)));
        list.add(new Action("交流群 · 讨论区", "ic_tool_agent", false, false, "",
            () -> router.openCenterPage("help", "community")));
        if (loginMode && Boolean.TRUE.equals(loggedIn)) {
            list.add(new Action("退出登录", "ic_logout", true, true, "",
                router::confirmLogout));
        } else if (loginMode && Boolean.FALSE.equals(loggedIn)) {
            list.add(new Action("登录账户", "ic_swap", true, false, "",
                () -> router.openSettings("provider", false, false)));
        }
        if (onOpenChaosConsole != null) {
            list.add(new Action("流畅度压测台", "ic_bolt", true, false, "Dev", onOpenChaosConsole));
        }
        return list;
    }

    void destroy() {
        router.closeSettings();
    }
}
