package com.local.droidhand;

import android.content.ClipboardManager;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.function.IntSupplier;

/**
 * 管理与状态域路由（R-134）：处理健康检查、剪贴板、急停开关、通知监听、虚拟屏管理与 IME 租约。
 */
final class ManageRoutes {

    private final Context context;
    private final String token;
    private final IntSupplier portSupplier;

    ManageRoutes(Context context, String token, IntSupplier portSupplier) {
        this.context = context;
        this.token = token == null ? "" : token;
        this.portSupplier = portSupplier;
    }

    JSONObject health() throws JSONException {
        boolean a11yReady = DroidAccessibilityService.isConnected();
        boolean vscreenReg = VscreenManager.meta(context) != null;
        boolean killActive = SafetyPolicy.isKillSwitchActive();
        boolean imeReady = DroidHandImeService.isConnected();
        boolean notifReady = DroidNotificationListener.isConnected();
        JSONObject result = Json.ok();
        result.put("service", "droidhand");
        result.put("version", HttpServer.VERSION);
        result.put("protocol", 3);
        result.put("protocolVersion", 3);
        result.put("buildId", HttpServer.BUILD_ID);
        result.put("features", buildFeatures(a11yReady, vscreenReg, killActive, imeReady, notifReady));
        JSONObject confirmPolicy = new JSONObject();
        confirmPolicy.put("single_use_per_scope", true);
        confirmPolicy.put("session_extension", false);
        confirmPolicy.put("restore_on_reconnect", false);
        confirmPolicy.put("revocation_epoch", SafetyPolicy.getRevocationEpoch());
        result.put("confirm_policy", confirmPolicy);
        result.put("accessibility", a11yReady);
        result.put("multi_window", true);
        result.put("vscreen", true);
        result.put("vscreen_registered", vscreenReg);
        result.put("kill_switch", killActive);
        result.put("ime_connected", imeReady);
        result.put("notifications_connected", notifReady);
        result.put("port", portSupplier.getAsInt());
        result.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        result.put("sdk", Build.VERSION.SDK_INT);
        result.put("screen", screenSize(context));
        result.put("token_required", !token.isEmpty());
        result.put("time", System.currentTimeMillis());
        return result;
    }

    private Map<String, Boolean> buildFeatureMap() {
        boolean a11yReady = DroidAccessibilityService.isConnected();
        boolean vscreenReg = VscreenManager.meta(context) != null;
        boolean writable = !SafetyPolicy.isKillSwitchActive();
        boolean a11yWrite = a11yReady && writable;
        Map<String, Boolean> m = new HashMap<>();
        m.put("screen_read", a11yReady);
        m.put("screenshot", a11yReady);
        m.put("screen_tap", a11yWrite);
        m.put("screen_swipe", a11yWrite);
        m.put("screen_input", a11yWrite);
        m.put("clipboard", writable);
        m.put("joint_action", a11yWrite);
        m.put("vscreen", vscreenReg && writable);
        m.put("ime", DroidHandImeService.isConnected() && writable);
        m.put("notifications", DroidNotificationListener.isConnected());
        m.put("intent_open", writable);
        m.put("intent_share", writable);
        return m;
    }

    JSONObject handshake(JSONObject body) throws JSONException {
        JSONObject res = SafetyPolicy.handshake(body, buildFeatureMap());
        JSONObject confirmPolicy = new JSONObject();
        confirmPolicy.put("single_use_per_scope", true);
        confirmPolicy.put("session_extension", false);
        confirmPolicy.put("restore_on_reconnect", false);
        confirmPolicy.put("revocation_epoch", SafetyPolicy.getRevocationEpoch());
        res.put("confirm_policy", confirmPolicy);
        return res;
    }

    private static JSONObject buildFeatures(boolean a11yReady, boolean vscreenReg,
                                            boolean killActive, boolean imeReady,
                                            boolean notifReady) throws JSONException {
        boolean writable = !killActive;
        boolean a11yWrite = a11yReady && writable;
        JSONObject features = new JSONObject();
        features.put("screen_read", a11yReady);
        features.put("screenshot", a11yReady);
        features.put("screen_tap", a11yWrite);
        features.put("screen_swipe", a11yWrite);
        features.put("screen_input", a11yWrite);
        features.put("clipboard", writable);
        features.put("joint_action", a11yWrite);
        features.put("vscreen", vscreenReg && writable);
        features.put("ime", imeReady && writable);
        features.put("notifications", notifReady);
        features.put("intent_open", writable);
        features.put("intent_share", writable);
        return features;
    }

    /** 写系统剪贴板，供 0 节点页面的盲贴输入使用。 */
    JSONObject clipboardSet(BridgeParams.Query uri, JSONObject body) throws JSONException {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "clipboard", true);
        if (gate != null) return gate;
        boolean hasText = (body != null && body.has("text")) || uri.has("text");
        if (!hasText) {
            return Json.error("missing_text");
        }
        String text = BridgeParams.param(body, uri, "text");
        if (ClipboardHelper.isTooLarge(text)) {
            JSONObject error = Json.error("clipboard_too_large");
            error.put("chars", text.length());
            error.put("max_chars", ClipboardHelper.MAX_CLIPBOARD_CHARS);
            error.put("hint", "剪贴板文本超过 64KB（65536 字符）上限");
            return error;
        }
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                return Json.error("clipboard_unavailable");
            }
            if (text.isEmpty()) {
                ClipboardHelper.clearImmediately(clipboard);
            } else {
                ClipboardHelper.setSensitiveClipboard(clipboard, "DroidHand", text);
            }
        } catch (Throwable t) {
            JSONObject error = Json.error("clipboard_write_failed");
            error.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
            return error;
        }
        JSONObject result = Json.ok();
        result.put("chars", text.length());
        result.put("cleared", text.isEmpty());
        result.put("method", "clipboard");
        return result;
    }

    JSONObject killSwitch(String method, BridgeParams.Query uri, JSONObject body)
            throws JSONException {
        if ("POST".equals(method)) {
            boolean hasActive = (body != null && body.has("active") && !body.isNull("active"))
                    || uri.has("active");
            if (hasActive) {
                SafetyPolicy.setKillSwitchActive(
                        BridgeParams.boolParam(body, uri, "active", true));
            } else if (BridgeParams.boolParam(body, uri, "toggle", false)) {
                SafetyPolicy.toggleKillSwitch();
            } else {
                SafetyPolicy.setKillSwitchActive(true);
            }
            HttpBridgeService.refreshNotification(context);
        }
        JSONObject res = Json.ok();
        res.put("active", SafetyPolicy.isKillSwitchActive());
        return res;
    }

    JSONObject notificationsList(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "notifications", false);
        if (gate != null) return gate;
        int limit = BridgeParams.intParam(
                body, uri, "limit", 50, 0, DroidNotificationListener.MAX_ENTRIES);
        String pkg = BridgeParams.param(body, uri, "package").trim();
        long sinceId = BridgeParams.longParam(body, uri, "since_id", 0L);
        return DroidNotificationListener.listNotifications(context, limit, pkg, sinceId);
    }

    JSONObject notificationsWait(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "notifications", false);
        if (gate != null) return gate;
        String pkg = BridgeParams.param(body, uri, "package").trim();
        long afterId = BridgeParams.longParam(body, uri, "after_id", 0L);
        long timeoutMs = BridgeParams.longParam(body, uri, "timeout_ms", 10000L);
        return DroidNotificationListener.waitNotification(context, pkg, afterId, timeoutMs);
    }

    JSONObject notificationsReply(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "notifications", true);
        if (gate != null) return gate;
        String key = BridgeParams.param(body, uri, "key").trim();
        long id = BridgeParams.longParam(body, uri, "id", 0L);
        String text = BridgeParams.param(body, uri, "text");
        String policy = BridgeParams.readPolicy(body, uri);
        String confirmToken = BridgeParams.param(body, uri, "confirm_token").trim();
        return DroidNotificationListener.replyNotification(
                context, key, id, text, policy, confirmToken);
    }

    /**
     * App 自己无法创建 PUBLIC 虚拟屏（CAPTURE_VIDEO_OUTPUT 是签名权限），
     * 创建由 CLI 通过 priv 启动 shell 核心完成；这里只在核心已注册时返回复用结果。
     */
    JSONObject vscreenCreate(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "vscreen", true);
        if (gate != null) return gate;
        int display = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        JSONObject status = VscreenStatus.query(context, display);
        if (status.optBoolean("active", false)) {
            status.put("reused", true);
            return status;
        }
        JSONObject error = Json.error("privileged_create_required");
        error.put("registered", status.optBoolean("registered", false));
        error.put("app_uid", android.os.Process.myUid());
        error.put("capture_video_output", false);
        error.put("hint", "普通 App 缺少 CAPTURE_VIDEO_OUTPUT 签名权限，不能创建能承载其他应用的 "
                + "PUBLIC 虚拟屏。请在终端运行 ./droidhand.py vscreen create，"
                + "由 priv（shell）启动虚拟屏核心。");
        error.put("cli", "./droidhand.py vscreen create");
        error.put("status", status);
        return error;
    }

    JSONObject vscreenStatus(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "vscreen", false);
        if (gate != null) return gate;
        int display = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean brief = BridgeParams.boolParam(body, uri, "brief", false);
        return VscreenStatus.query(context, display, brief);
    }

    JSONObject vscreenRegister(JSONObject body) throws Exception {
        return VscreenManager.register(context, body, portSupplier.getAsInt());
    }

    JSONObject vscreenDestroy() throws Exception {
        return VscreenManager.destroy(context);
    }

    /**
     * 清理虚拟屏前台残余弹窗/协议框并退回干净状态（仅作用于 display > 0 虚拟屏）：
     * 安全发送 back（收起模态框）+ home（移走残留前台任务），绝不点任何授权按钮。
     */
    JSONObject vscreenClear(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "vscreen", true);
        if (gate != null) return gate;
        int display = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        if (display <= 0) {
            JSONObject meta = VscreenManager.meta(context);
            if (meta != null) {
                display = meta.optInt("display_id", 0);
            }
        }
        if (display <= 0) {
            JSONObject err = Json.error("vscreen_not_active");
            err.put("hint", "当前没有活跃虚拟屏可清理");
            return err;
        }
        JSONObject mismatch = ActionChecks.checkDisplayMismatch(context, display);
        if (mismatch != null) {
            return mismatch;
        }
        int backCount = BridgeParams.intParam(body, uri, "back_count", 2, 0, 4);
        boolean goHome = BridgeParams.boolParam(body, uri, "go_home", true);
        String observeMode = BridgeParams.readObserveMode(body, uri);
        boolean norm = BridgeParams.boolParam(body, uri, "norm", false);

        VscreenManager.touch(context);
        int backSent = 0;
        for (int i = 0; i < backCount; i++) {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", "back");
            JSONObject step = VscreenManager.input(context, display, payload);
            if (step == null || !step.optBoolean("ok", false)) {
                return step != null ? step : Json.error("core_unreachable");
            }
            backSent++;
            if (i + 1 < backCount || goHome) {
                try {
                    Thread.sleep(120L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        boolean homeSent = false;
        if (goHome) {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", "home");
            JSONObject step = VscreenManager.input(context, display, payload);
            if (step == null || !step.optBoolean("ok", false)) {
                return step != null ? step : Json.error("core_unreachable");
            }
            homeSent = true;
        }
        SnapshotCache.clear(display);
        DroidAccessibilityService.invalidateRequestScope();

        JSONObject result = Json.ok();
        result.put("cleared", true);
        result.put("display", display);
        result.put("back_sent", backSent);
        result.put("home_sent", homeSent);
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service != null && ActionChecks.wantsObserve(observeMode)) {
            return ActionChecks.attachObserve(
                    service, display, observeMode, norm, result, false, 0L, "");
        }
        return result;
    }

    JSONObject vscreenSlots() throws Exception {
        return VscreenManager.slots(context);
    }

    JSONObject vscreenSlotCreate(JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        return VscreenManager.createSlot(context, body);
    }

    JSONObject vscreenSlotDestroy(BridgeParams.Query uri, JSONObject body) throws Exception {
        int displayId = BridgeParams.intParam(body, uri, "display_id", -1);
        if (displayId < 0) {
            displayId = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        }
        return VscreenManager.destroySlot(context, displayId);
    }

    JSONObject vscreenSlotIdle(BridgeParams.Query uri, JSONObject body) throws Exception {
        int displayId = BridgeParams.intParam(body, uri, "display_id", -1);
        if (displayId < 0) {
            displayId = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        }
        boolean idle = BridgeParams.boolParam(body, uri, "idle", true);
        return VscreenManager.setSlotIdle(context, displayId, idle);
    }

    JSONObject imeStatus() throws Exception {
        JSONObject local = DroidHandImeService.ImeLeaseManager.getStatus(context);
        try {
            JSONObject core = VscreenManager.imeStatus(context);
            if (core != null && core.optBoolean("ok", false)) {
                local.put("active_ime", core.optString("active_ime", ""));
                local.put("previous_ime", core.optString("previous_ime", ""));
                local.put("core_lease_remaining_ms", core.optLong("lease_remaining_ms", 0L));
            }
        } catch (Throwable ignored) {
            // 核心 IME 状态查询失败时仅返回本地租约状态
        }
        return local;
    }

    JSONObject imeRestore() {
        return DroidHandImeService.ImeLeaseManager.releaseLease(context);
    }

    private static JSONArray screenSize(Context context) {
        try {
            DisplayManager manager =
                    (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);
                return new JSONArray().put(metrics.widthPixels).put(metrics.heightPixels);
            }
        } catch (Throwable ignored) {
            // DisplayManager 不可用时退回 Resources 屏幕尺寸
        }
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        return new JSONArray().put(metrics.widthPixels).put(metrics.heightPixels);
    }
}
