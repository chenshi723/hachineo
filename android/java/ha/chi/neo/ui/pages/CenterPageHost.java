package ha.chi.neo.ui.pages;

import android.net.Uri;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.SessionSummary;

import java.io.File;
import java.util.List;
import java.util.function.Consumer;

/**
 * 原生中栏管理整页（9 页）对主控外壳的反向回调门面。
 * 由 ui/shell/NativeCenterPageHost 实现，严禁 ui/pages 直接依赖 ui/shell、ui/files 或 ui/web。
 */
public interface CenterPageHost {
    /** 当前活跃会话 ID（无则空串）。 */
    String currentSessionId();

    /** 当前工作目录（无则空串）。 */
    String currentCwd();

    /** 最近一次实时运行态快照（非 null）。 */
    LiveStatusModels.LiveSnapshot latestLiveSnapshot();

    /** 左栏已缓存的会话摘要列表（仅供首帧快速占位，各页按需拉取最新接口）。 */
    default List<SessionSummary> cachedSessions() { return List.of(); }

    /** 当前应用版本名（供 changelog 标注当前版本，空则由页面自查）。 */
    default String appVersion() { return ""; }

    /** 更新原生顶栏标题与副标题（进入整页或切入二级详情时调用）。 */
    void setPageHeader(String page, String title, String subtitle);

    /** 关闭当前中栏整页并返回对话主视图。 */
    void closePage();

    /** 跳转到另一中栏整页（sub 可为空串，如项目/任务/扩展锚点）。 */
    void openPage(String page, String sub);

    /** 打开全窗设置覆盖层指定分类。 */
    void openSettings(String cat, boolean triggerIssue, boolean focusProfile);

    default void openSettings(String cat) { openSettings(cat, false, false); }

    /** 打开指定会话并可选定位搜索词。 */
    void openSession(String sessionId, String query);

    /** 跳转到指定书签位置。 */
    void openBookmark(DrawerModels.BookmarkItem item);

    /** 新建对话并绑定可选项目上下文。 */
    void newChat(String projectId, String projectPath, String projectName);

    /** 关闭整页并向输入框草稿追加文本（如斜杠命令 / 引用）。 */
    void insertDraft(String text);

    /** 关闭整页并唤起输入框斜杠命令面板。 */
    void openCmdPalette();

    /** 在右栏文件浏览器中打开目录。 */
    void openFiles(String path);

    /** 打开工作区文件路径并可选定位行号（0 表示不指定行）。 */
    void openPath(String path, int line);

    default void openPath(String path) { openPath(path, 0); }

    /** 在右栏打开终端（login 可为空串）。 */
    void openTerminal(String cwd, String login);

    default void openTerminal(String cwd) { openTerminal(cwd, ""); }

    /** 在右栏打开 Git 面板。 */
    void openGit(String cwd);

    /** 在右栏内置浏览器中打开 URL。 */
    void openBrowser(String url);

    /** 用系统外部浏览器/Intent 打开链接。 */
    void openExternalUrl(String url);

    /** 发起系统文件选择（回调在主线程，取消或关闭时传 null）。 */
    void pickFiles(String mime, boolean multiple, Consumer<Uri[]> callback);

    /** 通过系统 SAF 另存网关流式文件（如导出 ZIP / CSV / 月报卡）。 */
    void saveAsFromGateway(String gatewayPath, String suggestedName, String mime);

    /** 通过系统 SAF 另存内存字节（如本地生成的 CSV / 月报 PNG）。 */
    void saveAsBytes(byte[] data, String suggestedName, String mime);

    /** 分享本地临时文件。 */
    void shareLocalFile(File file, String mime);

    /** 分享工作区或网关导出的文件。 */
    void shareGatewayFile(String path, String mime);

    /** 通知宿主某 API 发生数据变更（刷新左栏/计数/账户态）。 */
    void onDataMutated(String apiPath);

    /** 轻量主线程提示。 */
    void toast(String message);

    /** 复制文本到剪贴板并给出一致提示。 */
    void copyText(String label, String text);
}
