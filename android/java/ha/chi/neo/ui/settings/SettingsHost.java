package ha.chi.neo.ui.settings;

import android.net.Uri;

import java.util.function.Consumer;

/**
 * 原生全窗 9 分类设置覆盖层对宿主壳的反向回调门面。
 * 由 ui/shell/ 适配实现，严禁 ui/settings 反向依赖 ui/shell、ui/pages、ui/files 或 ui/web。
 */
public interface SettingsHost {
    /** 关闭全窗设置覆盖层。 */
    void closeSettings();

    /** 关闭设置并打开指定中栏管理整页（如 usage / sessions / ext）。 */
    void openPage(String page, String sub);

    /** 关闭设置并打开指定会话（如存储页 Top 10 会话直达）。 */
    void openSession(String sessionId, String query);

    /** 关闭设置并在右栏打开终端（login 用于终端登录透传）。 */
    void openTerminal(String cwd, String login);

    default void openTerminal(String cwd) { openTerminal(cwd, ""); }

    /** 在右栏内置浏览器中打开 URL。 */
    void openBrowser(String url);

    /** 用系统外部浏览器 / Intent 打开链接（OAuth / GitHub Issue / 外部帮助）。 */
    void openExternalUrl(String url);

    /** 皮肤、深浅模式、强调色、字号或字体变动后立即刷新全局主题。 */
    void onThemePreferenceChanged();

    /** 通用 /api/ui 字段变更同步（如 topbar、skin、accent、font、fontSize、bodyFont）。 */
    void onUiPrefChanged(String key, Object value);

    /** 个人头像/昵称 cc.profile 变更同步。 */
    void onProfileChanged(String profileJson);

    /** 应用内切换语言（更新 Tr + 刷新中栏与设置全部文案）。 */
    void onLanguageChanged(String lang);

    /** 通知宿主某网关 API 发生变更（刷新左栏/账户/额度/模型态）。 */
    void onDataMutated(String apiPath);

    /** 发起系统文件选择（头像图片 / 自定义字体文件；取消时传 null）。 */
    void pickFiles(String mime, boolean multiple, Consumer<Uri[]> callback);

    /** 启动本地工具包导入选择器（委托 NativeHostBridge.requestPickDevkit）。 */
    void requestPickDevkit();

    /** 启动本地 Codex CLI 离线包导入选择器（委托 NativeHostBridge.requestPickCodex）。 */
    default void requestPickCodex() {}

    /** 请求卸载应用/组件（委托 NativeHostBridge.requestUninstall）。 */
    void requestUninstall(String item);

    /** 通过 SAF 另存内存字节（如日志或导出 JSON）。 */
    void saveAsBytes(byte[] data, String suggestedName, String mime);

    /** 轻量主线程提示。 */
    void toast(String message);

    /** 复制文本到剪贴板并给出一致提示。 */
    void copyText(String label, String text);

    /** 单调递增值：每次切分类或关闭设置都会自增，供各分类取消过时异步响应。 */
    int currentVisitToken();

    /** 校验分类是否仍处于当前可见且 visit 未过时（等价 Web setVisible(cat, visit)）。 */
    boolean isCatVisible(String catId, int visitToken);

    /** 在左侧设置导航项上更新徽标（如更新角标数或设备告警点）。 */
    default void updateCategoryBadge(String catId, String badgeText, boolean highlight) {}

    /** 在设置内部跳转到另一分类（如从行为/通用跳厂商或排障）。 */
    default void switchCategory(String catId) {}
}
