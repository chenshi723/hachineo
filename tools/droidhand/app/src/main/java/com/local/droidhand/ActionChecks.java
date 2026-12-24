package com.local.droidhand;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;
import java.util.Set;

/**
 * 动作共用预检与单步辅助（R-134）：
 * - 供单步路由与 {@link BatchExecutor} 共享等价预检（坐标归一化、全局按键识别、
 *   捏合距离归一化、预览图原始分辨率协商与 L2 确认入口）；
 * - 确认状态与令牌签发/核销由 {@link SafetyPolicy} 独占；
 * - 显式保留单步（双头成对采用）与批处理（单轴回退）在单头缺失时的差异语义。
 */
final class ActionChecks {

    private ActionChecks() {
    }

    /** 单步写操作通用的公共选项快照。 */
    static final class CommonOpts {
        final int display;
        final int waitMs;
        final String observeMode;
        final boolean norm;
        final String policy;
        final boolean dryRun;
        final String confirmToken;

        private CommonOpts(int display, int waitMs, String observeMode, boolean norm,
                           String policy, boolean dryRun, String confirmToken) {
            this.display = display;
            this.waitMs = waitMs;
            this.observeMode = observeMode;
            this.norm = norm;
            this.policy = policy;
            this.dryRun = dryRun;
            this.confirmToken = confirmToken;
        }

        static CommonOpts parse(BridgeParams.Query uri, JSONObject body)
                throws BridgeParams.InvalidParameterException {
            return new CommonOpts(
                    BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE),
                    BridgeParams.readWaitMs(body, uri),
                    BridgeParams.readObserveMode(body, uri),
                    BridgeParams.boolParam(body, uri, "norm", false),
                    BridgeParams.readPolicy(body, uri),
                    BridgeParams.boolParam(body, uri, "dry_run", false),
                    BridgeParams.param(body, uri, "confirm_token").trim());
        }
    }

    static int resolveCoord(int raw, boolean norm, int screenDim) {
        if (raw < 0) {
            return -1;
        }
        if (!norm) {
            return raw;
        }
        if (raw > 1000) {
            return -1;
        }
        if (screenDim <= 1) {
            return 0;
        }
        return Math.min(screenDim - 1, Math.max(0, Math.round((raw * (screenDim - 1)) / 1000.0f)));
    }

    static boolean isGlobalAccessibilityKey(String key) {
        if (key == null) {
            return false;
        }
        String k = key.trim().toLowerCase(Locale.ROOT);
        return "back".equals(k) || "home".equals(k) || "recents".equals(k)
                || "recent".equals(k) || "notifications".equals(k)
                || "notification".equals(k) || "quick_settings".equals(k)
                || "quicksettings".equals(k) || "power".equals(k)
                || "power_dialog".equals(k) || "lock".equals(k)
                || "lock_screen".equals(k);
    }

    static int[] resolvePinchDistances(float scale, int startDist, int endDist) {
        if (startDist > 0 && endDist > 0) {
            return new int[]{startDist, endDist};
        }
        if (scale > 0f) {
            if (scale >= 1.0f) {
                return new int[]{100, Math.min(800, Math.round(100f * scale))};
            }
            return new int[]{300, Math.max(20, Math.round(300f * scale))};
        }
        return new int[]{120, 260};
    }

    /**
     * 解析副屏预览图的原始屏幕分辨率：
     * - {@code requirePaired == true}（单步路由）：仅当宽、高头同时为正整数时才覆盖回退值；
     * - {@code requirePaired == false}（BatchExecutor）：宽、高各自独立解析，缺失轴使用回退值。
     */
    static int[] resolvePreviewScreenSize(int fallbackW, int fallbackH,
                                          String headerW, String headerH,
                                          boolean requirePaired) {
        if (requirePaired) {
            int hdrW = BridgeParams.parsePositiveInt(headerW, 0);
            int hdrH = BridgeParams.parsePositiveInt(headerH, 0);
            if (hdrW > 0 && hdrH > 0) {
                return new int[]{hdrW, hdrH};
            }
            return new int[]{fallbackW, fallbackH};
        }
        int resolvedW = BridgeParams.parsePositiveInt(headerW, fallbackW);
        int resolvedH = BridgeParams.parsePositiveInt(headerH, fallbackH);
        return new int[]{resolvedW, resolvedH};
    }

    /**
     * 共用 L2 预览抓取与确认入口：确认令牌生命周期完全由 {@link SafetyPolicy} 独占。
     */
    static JSONObject checkL2Gate(DroidAccessibilityService service, int display,
                                  String action, String targetDesc, Rect targetBounds,
                                  String policy, boolean dryRun, String confirmToken,
                                  Context context, boolean requirePairedScreenHeaders) {
        boolean needPreview = dryRun
                || ("safe".equals(policy)
                        && (SafetyPolicy.isL2HighRiskText(targetDesc)
                                || SafetyPolicy.isL2HighRiskText(action)));
        if (!needPreview) {
            return null;
        }
        Context sizeContext = context != null ? context : service;
        int[] screenDims = sizeContext != null
                ? WindowCollector.screenSize(sizeContext, display) : new int[]{0, 0};
        int screenW = screenDims[0];
        int screenH = screenDims[1];
        Bitmap previewBmp = null;
        try {
            boolean safeToCapture = service == null
                    || service.checkScreenshotSafety(display) == null;
            if (safeToCapture) {
                if (display == 0 && service != null) {
                    previewBmp = service.takeScreenshotBitmap();
                } else if (display > 0 && sizeContext != null) {
                    VscreenManager.CoreResponse resp = VscreenManager.request(
                            sizeContext, display, "GET",
                            "/snapshot?format=jpg&quality=65&max=768", null, 5000);
                    if (resp != null && resp.code == 200 && resp.body.length > 0) {
                        int[] resolved = resolvePreviewScreenSize(
                                screenW, screenH,
                                resp.header("x-droidhand-screen-width"),
                                resp.header("x-droidhand-screen-height"),
                                requirePairedScreenHeaders);
                        screenW = resolved[0];
                        screenH = resolved[1];
                        previewBmp = BitmapFactory.decodeByteArray(
                                resp.body, 0, resp.body.length);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 预览截图不可用时退化为无底图 L2 确认，仍由 SafetyPolicy 拦截执行
        }
        try {
            return SafetyPolicy.checkOrCreateConfirmation(
                    previewBmp, targetBounds, screenW, screenH, display, action, targetDesc,
                    policy, dryRun, confirmToken);
        } finally {
            if (previewBmp != null && !previewBmp.isRecycled()) {
                previewBmp.recycle();
            }
        }
    }

    /** 屏幕路由前置就绪上下文（display 校验 + 无障碍服务 + 可选虚拟屏保活）。 */
    static final class ScreenContext {
        final DroidAccessibilityService service;
        final JSONObject error;

        ScreenContext(DroidAccessibilityService service, JSONObject error) {
            this.service = service;
            this.error = error;
        }
    }

    /** 输入/盲输目标解析结果（元素 ref 或坐标）。 */
    static final class TargetCoords {
        final int x, y;
        final Rect bounds;
        final String desc;
        final JSONObject error;

        TargetCoords(int x, int y, Rect bounds, String desc, JSONObject error) {
            this.x = x;
            this.y = y;
            this.bounds = bounds;
            this.desc = desc == null ? "" : desc;
            this.error = error;
        }
    }

    static ScreenContext prepareScreen(Context context, int display, boolean touchVscreen)
            throws JSONException {
        JSONObject mismatch = checkDisplayMismatch(context, display);
        if (mismatch != null) {
            return new ScreenContext(null, mismatch);
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return new ScreenContext(null, noService());
        }
        if (touchVscreen && display > 0) {
            VscreenManager.touch(context);
        }
        return new ScreenContext(service, null);
    }

    static TargetCoords resolveInputCoords(
            Context context, BridgeParams.Query uri, JSONObject body,
            DroidAccessibilityService service, int display, String ref, boolean norm,
            String observeMode, long preRev, String prePkg) throws Exception {
        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved = service.resolveElementRef(
                    display, ref, BridgeParams.longParam(body, uri, "rev", 0L),
                    BridgeParams.param(body, uri, "sig").trim());
            if (!resolved.ok) {
                String obsMode = "stale_element_ref".equals(resolved.error)
                        && "none".equals(observeMode) ? "auto" : observeMode;
                return new TargetCoords(-1, -1, null, "", attachObserve(
                        service, display, obsMode, norm, resolved.toErrorJson(),
                        false, preRev, prePkg));
            }
            if (resolved.entry.password) {
                return new TargetCoords(-1, -1, null, "", Json.error("password_field_refused"));
            }
            return new TargetCoords(resolved.entry.centerX, resolved.entry.centerY,
                    resolved.entry.bounds, resolved.entry.label, null);
        }
        if (body.has("x") || uri.has("x")) {
            int[] screenDims = WindowCollector.screenSize(context, display);
            int x = resolveCoord(BridgeParams.intParam(body, uri, "x", -1), norm, screenDims[0]);
            int y = resolveCoord(BridgeParams.intParam(body, uri, "y", -1), norm, screenDims[1]);
            return (x < 0 || y < 0)
                    ? new TargetCoords(-1, -1, null, "", Json.error("invalid_coordinates"))
                    : new TargetCoords(x, y, null, "", null);
        }
        return new TargetCoords(-1, -1, null, "", null);
    }

    static int[] resolveTwoPoints(BridgeParams.Query uri, JSONObject body,
                                  boolean norm, int[] screenDims)
            throws BridgeParams.InvalidParameterException {
        int x1 = resolveCoord(BridgeParams.intParam(body, uri, "x1", -1), norm, screenDims[0]);
        int y1 = resolveCoord(BridgeParams.intParam(body, uri, "y1", -1), norm, screenDims[1]);
        int x2 = resolveCoord(BridgeParams.intParam(body, uri, "x2", -1), norm, screenDims[0]);
        int y2 = resolveCoord(BridgeParams.intParam(body, uri, "y2", -1), norm, screenDims[1]);
        return (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) ? null : new int[]{x1, y1, x2, y2};
    }

    static JSONObject checkDualSafetyAndL2(Context context, DroidAccessibilityService service,
                                           int display, String action,
                                           int x1, int y1, int x2, int y2, CommonOpts opts) {
        JSONObject s1 = service.checkActionSafety(display, x1, y1);
        if (s1 != null) {
            return s1;
        }
        JSONObject s2 = service.checkActionSafety(display, x2, y2);
        if (s2 != null) {
            return s2;
        }
        Rect rect = new Rect(Math.min(x1, x2), Math.min(y1, y2),
                Math.max(x1, x2), Math.max(y1, y2));
        return checkL2Gate(service, display, action, "", rect,
                opts.policy, opts.dryRun, opts.confirmToken, context, true);
    }

    static JSONObject checkDisplayMismatch(Context context, int display) throws JSONException {
        if (display <= 0) {
            return null;
        }
        JSONObject meta = VscreenManager.meta(context);
        if (meta == null) {
            return null;
        }
        if (VscreenManager.isRegisteredDisplay(context, display)) {
            return null;
        }
        int registeredDisplay = meta.optInt("display_id", 0);
        Set<Integer> registeredSet = VscreenManager.registeredDisplays(context);
        JSONArray registeredArr = new JSONArray();
        for (Integer id : registeredSet) {
            if (id != null && id > 0) {
                registeredArr.put(id);
            }
        }
        JSONObject err = Json.error("display_mismatch");
        err.put("display", display);
        err.put("registered_display", registeredDisplay);
        err.put("registered_displays", registeredArr);
        err.put("hint", "请求 display=" + display + " 与当前注册虚拟屏不一致");
        return err;
    }

    static JSONObject blockedPackageError(String pkg) throws JSONException {
        JSONObject error = Json.error("protected_package_blocked");
        if (pkg != null && !pkg.isEmpty()) {
            error.put("package", pkg);
        }
        error.put("hint", "目标应用属于受保护/宿主屏蔽列表，禁止自动拉起或操控");
        return error;
    }

    static JSONObject noService() throws JSONException {
        JSONObject error = Json.error("accessibility_service_not_connected");
        error.put("hint", "请在 DroidHand App 中打开无障碍服务");
        return error;
    }

    static String currentSnapshotPackage(int display) {
        SnapshotCache.DisplaySnapshot snap = SnapshotCache.getSnapshot(display);
        return snap != null ? snap.packageName : "";
    }

    static boolean wantsObserve(String observeMode) {
        if (observeMode == null) {
            return false;
        }
        String mode = observeMode.trim().toLowerCase(Locale.ROOT);
        return !mode.isEmpty() && !"none".equals(mode);
    }

    static JSONObject sleepWait(JSONObject result, int waitMs) {
        if (waitMs > 0) {
            try {
                Thread.sleep(Math.min(waitMs, 3000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return result;
    }

    static JSONObject attachObserve(DroidAccessibilityService service, int display,
                                    String observeMode, boolean norm, JSONObject result,
                                    boolean isTapOrSwipe, long preRev, String prePkg)
            throws JSONException {
        return attachObserve(service, display, observeMode, norm, result,
                isTapOrSwipe, preRev, prePkg, false, 0L);
    }

    static JSONObject attachObserve(DroidAccessibilityService service, int display,
                                    String observeMode, boolean norm, JSONObject result,
                                    boolean isTapOrSwipe, long preRev, String prePkg,
                                    boolean alreadySettled)
            throws JSONException {
        return attachObserve(service, display, observeMode, norm, result,
                isTapOrSwipe, preRev, prePkg, alreadySettled, 0L);
    }

    static JSONObject attachObserve(DroidAccessibilityService service, int display,
                                    String observeMode, boolean norm, JSONObject result,
                                    boolean isTapOrSwipe, long preRev, String prePkg,
                                    boolean alreadySettled, long preFrameSeq)
            throws JSONException {
        if (service == null || result == null) {
            return result;
        }
        String mode = observeMode == null ? "none" : observeMode.trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || "none".equals(mode)) {
            return result;
        }
        String err = result.optString("error", "");
        if ("dry_run_preview".equals(err)
                || "confirmation_required".equals(err)
                || "kill_switch_active".equals(err)) {
            return result;
        }
        JSONObject obs = service.buildObservePayload(
                display, mode, norm, result.optBoolean("ok", false), err,
                isTapOrSwipe, preRev, prePkg, alreadySettled, preFrameSeq);
        if (obs != null) {
            result.put("observation", obs);
        }
        return result;
    }
}
