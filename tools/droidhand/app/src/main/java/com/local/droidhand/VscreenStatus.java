package com.local.droidhand;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 虚拟屏完整状态组合器（R-138）：
 * 在调用上层将 {@link VscreenManager#status(Context, int)} 的核心/注册/显示状态
 * 与无障碍窗口摘要合成完整响应，彻底解除 {@link VscreenManager} 对
 * {@link DroidAccessibilityService} 的反向依赖。
 *
 * <p>供 {@link ManageRoutes}（HTTP 桥 {@code /vscreen/status}、{@code /vscreen/create}）
 * 与 {@link MainActivity} 首页状态面板共用。
 */
final class VscreenStatus {

    @FunctionalInterface
    interface BaseStatusSource {
        JSONObject fetch(int requestedDisplay) throws Exception;
    }

    @FunctionalInterface
    interface WindowSummarySource {
        JSONObject currentWindow(int displayId);
    }

    private VscreenStatus() {
    }

    /** 查询完整虚拟屏状态（活跃副屏附带无障碍窗口摘要）。 */
    static JSONObject query(Context context, int requestedDisplay) throws Exception {
        return query(context, requestedDisplay, false);
    }

    /** 查询虚拟屏状态；{@code brief=true} 时跳过无障碍窗口摘要查询。 */
    static JSONObject query(Context context, int requestedDisplay, boolean brief)
            throws Exception {
        return compose(
                display -> VscreenManager.status(context, display),
                VscreenStatus::defaultWindowSummary,
                requestedDisplay,
                brief);
    }

    /**
     * 可注入组合入口：供生产路径与 JVM 单测共同验证字段对拍与跳过条件。
     * 仅在 {@code !brief && status.active && status.display_id > 0} 时查询窗口摘要。
     */
    static JSONObject compose(BaseStatusSource baseSource,
                              WindowSummarySource windowSource,
                              int requestedDisplay,
                              boolean brief) throws Exception {
        JSONObject status = baseSource.fetch(requestedDisplay);
        if (status == null) {
            return null;
        }
        attachWindowSummary(status, windowSource, brief);
        return status;
    }

    /** 按需向活跃副屏状态附加 {@code package} 与 {@code window_count} 字段。 */
    static void attachWindowSummary(JSONObject status,
                                    WindowSummarySource windowSource,
                                    boolean brief) throws JSONException {
        if (status == null || brief || !status.optBoolean("active", false)) {
            return;
        }
        int activeDisplay = status.optInt("display_id", 0);
        if (activeDisplay <= 0 || windowSource == null) {
            return;
        }
        JSONObject window;
        try {
            window = windowSource.currentWindow(activeDisplay);
        } catch (Throwable ignored) {
            // 无障碍窗口摘要读取异常时降级省略，不影响核心状态返回
            return;
        }
        if (window != null && window.optBoolean("ok", false)) {
            status.put("package", window.optString("package", ""));
            status.put("window_count", window.optInt("windowCount", 0));
        }
    }

    static JSONObject defaultWindowSummary(int displayId) {
        if (displayId <= 0) {
            return null;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return null;
        }
        try {
            JSONObject current = service.currentWindow(displayId);
            return current != null && current.optBoolean("ok", false) ? current : null;
        } catch (Throwable ignored) {
            // 无障碍窗口摘要读取异常时降级省略，不影响核心状态返回
            return null;
        }
    }
}
