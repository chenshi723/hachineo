package ha.chi.neo.ui.settings;

import android.view.View;

import ha.chi.neo.ui.theme.NativeTheme;

/**
 * 原生设置 9 分类单页统一生命周期契约（general / provider / claude / run / storage / device / update / usage / trouble）。
 * 严禁使用 notifyDataSetChanged / setTextIsSelectable；离页与退后台立即停全部轮询。
 */
public interface SettingsCatPane {
    /** 分类稳定标识（general / provider / claude / run / storage / device / update / usage / trouble）。 */
    String catId();

    /** 挂载到设置内容区的根视图。 */
    View asView();

    /** 每次进入该分类时调用（triggerAction 如 triggerIssue，focusTarget 如 focusProfile）。 */
    default void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {}

    /** 切换至其他分类或关闭设置覆盖层时调用（立即停止全部轮询与未完成弹窗）。 */
    default void onLeave() {}

    /** Activity 退到后台或熄屏时调用（立即暂停全部轮询）。 */
    default void onPause() {}

    /** Activity 回到前台且该分类当前可见时调用（刷新系统权限/通知/Shizuku 状态）。 */
    default void onResume(int visitToken) {}

    /** 额度/账单推送更新。 */
    default void onQuotaSignal() {}

    /** 拦截返回键（返回 true 表示已消费子弹窗或子态）。 */
    default boolean onBackPressed() { return false; }

    /** 主题、皮肤、深浅模式、字号或字体切换时刷新。 */
    void applyTheme(NativeTheme theme);

    /** 应用内切换语言时重建本地化文案。 */
    default void onLanguageChanged() {}

    /** 彻底销毁（停线程池、取消回调、关弹窗、释放位图）。 */
    default void destroy() {}
}
