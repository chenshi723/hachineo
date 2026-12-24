package ha.chi.neo.ui.pages;

import android.view.View;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.theme.NativeTheme;

/**
 * 原生中栏管理整页统一生命周期契约（9 页共享）。
 * 所有实现必须遵循 144Hz 规则：列表项禁 setTextIsSelectable / notifyDataSetChanged，切页暂停轮询。
 */
public interface CenterPageView {
    /** 页面稳定路由标识（bookmarks / caps / help / changelog / sessions / projects / sched / usage / ext）。 */
    String pageId();

    /** 挂载到中栏槽位的根视图。 */
    View asView();

    /** 每次进入该整页或切换子参数时调用（启动拉取/恢复轮询）。 */
    default void onEnter(String sub) {}

    /** 离开或隐藏该整页时调用（停止轮询、释放非必要临时句柄）。 */
    default void onLeave() {}

    /** Activity 退到后台或被全窗设置覆盖层遮挡时调用（立即暂停可见轮询）。 */
    default void onPause() {}

    /** Activity 回到前台且本页当前可见时调用。 */
    default void onResume() {}

    /** 离开前确认未保存修改（返回 true 表示已弹出确认窗，用户确认后由页面回调 proceed）。 */
    default boolean confirmLeave(Runnable proceed) { return false; }

    /** 拦截系统返回键（返回 true 表示已消费，如退出多选/回收站/二级详情）。 */
    default boolean onBackPressed() { return false; }

    /** 动态切换皮肤、深浅模式、字号或自定义字体时刷新视图。 */
    void applyTheme(NativeTheme theme);

    /** 同步中栏安全区边距（特别是底部导航栏 safeB）。 */
    default void setInsets(int left, int top, int right, int bottom) {}

    /** 实时运行态快照更新（活跃运行、队列、待确认权限、中断态）。 */
    default void onLiveSnapshot(LiveStatusModels.LiveSnapshot snapshot) {}

    /** 额度/账单推送更新。 */
    default void onQuotaSignal() {}

    /** 网关 SSE 增量事件透传（BookmarksChanged / SessionsChanged / SchedSignal / CapsUpdated 等）。 */
    default void onStreamEvent(NativeStreamEvent event) {}

    /** 语言切换时重建本地化文案与文档。 */
    default void onLanguageChanged() {}

    /** 彻底销毁页面（取消异步任务、解绑监听、回收自绘资源）。 */
    default void destroy() {}
}
