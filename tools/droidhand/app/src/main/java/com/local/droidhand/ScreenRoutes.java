package com.local.droidhand;

import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 屏幕观测与交互域路由（R-134）：处理树抓取、窗口/元素查找、等待、点击/长按、
 * 文本与盲输、滑动/捏合/拖拽、按键及宏批处理分派。
 */
final class ScreenRoutes {

    private final Context context;

    ScreenRoutes(Context context) {
        this.context = context;
    }

    JSONObject screenTree(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_read", false); if (reqGate != null) return reqGate;
        int limit = BridgeParams.intParam(body, uri, "limit", 400, 0, Integer.MAX_VALUE);
        int depth = BridgeParams.intParam(body, uri, "depth", 60, 0, Integer.MAX_VALUE);
        String packageFilter = BridgeParams.param(body, uri, "package");
        boolean raw = BridgeParams.boolParam(body, uri, "raw", false);
        boolean textOnly = BridgeParams.boolParam(body, uri, "text_only", false);
        int display = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean norm = BridgeParams.boolParam(body, uri, "norm", false);
        boolean actionable = BridgeParams.boolParam(body, uri, "actionable", false);
        boolean brief = BridgeParams.boolParam(body, uri, "brief", false);
        boolean compact = BridgeParams.boolParam(body, uri, "compact", false);
        boolean important = BridgeParams.boolParam(body, uri, "important", false);
        long diffFrom = BridgeParams.longParam(body, uri, "diff_from", 0L);

        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, true);
        if (sc.error != null) return sc.error;
        long started = SystemClock.elapsedRealtime();
        JSONObject result = sc.service.dumpTree(limit, depth, packageFilter, raw, display,
                textOnly, norm, actionable, brief, compact, important, diffFrom);
        result.put("took_ms", SystemClock.elapsedRealtime() - started);
        return result;
    }

    JSONObject screenCurrent(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_read", false); if (reqGate != null) return reqGate;
        int display = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, true);
        return sc.error != null ? sc.error : sc.service.currentWindow(display);
    }

    JSONObject screenFind(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_read", false); if (reqGate != null) return reqGate;
        String query = BridgeParams.param(body, uri, "text");
        if (query.isEmpty()) query = BridgeParams.param(body, uri, "desc");
        boolean exact = BridgeParams.boolParam(body, uri, "exact", false);
        int limit = BridgeParams.intParam(body, uri, "limit", 20, 0, Integer.MAX_VALUE);
        String packageFilter = BridgeParams.param(body, uri, "package");
        boolean raw = BridgeParams.boolParam(body, uri, "raw", false);
        int display = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, true);
        return sc.error != null ? sc.error
                : sc.service.find(query, exact, limit, packageFilter, raw, display);
    }

    JSONObject screenWait(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_read", true); if (reqGate != null) return reqGate;
        String text = BridgeParams.param(body, uri, "text");
        String desc = BridgeParams.param(body, uri, "desc");
        boolean gone = BridgeParams.boolParam(body, uri, "gone", false);
        String pkg = BridgeParams.param(body, uri, "package");
        boolean stable = BridgeParams.boolParam(body, uri, "stable", false);
        long stableMs = BridgeParams.longParam(body, uri, "stable_ms", 400L);
        String anyPattern = BridgeParams.param(body, uri, "any");
        boolean exact = BridgeParams.boolParam(body, uri, "exact", false);
        int display = BridgeParams.intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        long timeoutMs = BridgeParams.longParam(body, uri, "timeout_ms", 10000L);
        String observeMode = BridgeParams.readObserveMode(body, uri);
        boolean norm = BridgeParams.boolParam(body, uri, "norm", false);

        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, true);
        if (sc.error != null) return sc.error;
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        JSONObject result = sc.service.waitForCondition(
                text, desc, gone, pkg, stable, stableMs, anyPattern, exact, display, timeoutMs);
        return ActionChecks.attachObserve(
                sc.service, display, observeMode, norm, result, false, preRev, prePkg);
    }

    JSONObject screenTap(BridgeParams.Query uri, JSONObject body, boolean longPress)
            throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_tap", true); if (reqGate != null) return reqGate;
        String actionName = longPress ? "longpress" : "tap";
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        String ref = BridgeParams.param(body, uri, "ref").trim();
        long expectedRev = BridgeParams.longParam(body, uri, "rev", 0L);
        String expectedSig = BridgeParams.param(body, uri, "sig").trim();
        String anchor = BridgeParams.param(body, uri, "anchor").trim().toLowerCase(Locale.ROOT);
        if (!DroidAccessibilityService.isValidAnchor(anchor)) {
            throw new BridgeParams.InvalidParameterException("anchor");
        }
        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, true);
        if (sc.error != null) return sc.error;
        DroidAccessibilityService service = sc.service;
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        int[] screenDims = WindowCollector.screenSize(context, display);
        boolean hasRef = !ref.isEmpty();
        boolean hasCoords = !hasRef && (body.has("x") || uri.has("x"));
        String packageFilter = BridgeParams.param(body, uri, "package");
        boolean raw = BridgeParams.boolParam(body, uri, "raw", false);

        if (hasRef || hasCoords) {
            return handleCoordOrRefTap(uri, body, service, opts, actionName, longPress,
                    ref, expectedRev, expectedSig, anchor, hasRef, packageFilter, raw,
                    screenDims, preRev, prePkg);
        }

        String textQuery = BridgeParams.param(body, uri, "text");
        String descQuery = BridgeParams.param(body, uri, "desc");
        String query = !textQuery.isEmpty() ? textQuery : descQuery;
        if (query.isEmpty()) return Json.error("missing_target");
        boolean exact = BridgeParams.boolParam(body, uri, "exact", false);
        int index = BridgeParams.intParam(body, uri, "index", 0, 0, Integer.MAX_VALUE);
        JSONObject safety = service.checkActionSafety(display, -1, -1);
        if (safety != null) return safety;
        DroidAccessibilityService.TargetInfo target = service.resolveTargetByText(
                display, textQuery, descQuery, exact, index, packageFilter, raw);
        if (target != null && target.errorJson != null) {
            return "protected_package_blocked".equals(target.error) ? target.errorJson
                    : ActionChecks.attachObserve(service, display, opts.observeMode, opts.norm,
                            target.errorJson, false, preRev, prePkg);
        }
        if (target != null && target.password) return Json.error("password_field_refused");
        String l2Label = (target != null && target.found && !target.label.isEmpty())
                ? target.label : query;
        Rect l2Bounds = (target != null && target.found) ? target.bounds : null;
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, actionName, l2Label, l2Bounds,
                opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) return l2Gate;
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(opts.observeMode)
                && opts.waitMs <= 0) ? VscreenManager.currentFrameSeq(context, display) : 0L;
        JSONObject result = service.tapByText(
                query, exact, index, longPress, packageFilter, raw, display);
        if (!result.optBoolean("ok") && display > 0
                && "gesture_requires_core".equals(result.optString("error"))) {
            result = fallbackCoreTapByText(
                    service, display, actionName, packageFilter, raw, result);
        }
        ActionChecks.sleepWait(result, opts.waitMs);
        return ActionChecks.attachObserve(service, display, opts.observeMode, opts.norm, result,
                true, preRev, prePkg, false, preFrameSeq);
    }

    private JSONObject handleCoordOrRefTap(
            BridgeParams.Query uri, JSONObject body, DroidAccessibilityService service,
            ActionChecks.CommonOpts opts, String actionName, boolean longPress, String ref,
            long expectedRev, String expectedSig, String anchor, boolean hasRef,
            String packageFilter, boolean raw, int[] screenDims, long preRev, String prePkg)
            throws Exception {
        int display = opts.display;
        int x, y;
        Rect targetBounds = null;
        String targetDesc = "";
        SnapshotCache.SnapshotEntry resolvedEntry = null;
        if (hasRef) {
            SnapshotCache.ResolvedRef resolved =
                    service.resolveElementRef(display, ref, expectedRev, expectedSig);
            if (!resolved.ok) {
                String obsMode = "stale_element_ref".equals(resolved.error)
                        && "none".equals(opts.observeMode) ? "auto" : opts.observeMode;
                return ActionChecks.attachObserve(service, display, obsMode, opts.norm,
                        resolved.toErrorJson(), false, preRev, prePkg);
            }
            if (resolved.entry.password) return Json.error("password_field_refused");
            resolvedEntry = resolved.entry;
            int[] pt = DroidAccessibilityService.resolveAnchorPoint(
                    resolved.entry.bounds, anchor, screenDims[0], screenDims[1]);
            x = pt[0];
            y = pt[1];
            targetBounds = resolved.entry.bounds;
            targetDesc = resolved.entry.label;
        } else {
            x = ActionChecks.resolveCoord(
                    BridgeParams.intParam(body, uri, "x", -1), opts.norm, screenDims[0]);
            y = ActionChecks.resolveCoord(
                    BridgeParams.intParam(body, uri, "y", -1), opts.norm, screenDims[1]);
            if (x < 0 || y < 0) return Json.error("invalid_coordinates");
        }
        JSONObject safety = service.checkActionSafety(display, x, y);
        if (safety != null) return safety;
        JSONObject pwdSafety = service.checkPasswordSafety(display, x, y, packageFilter, raw);
        if (pwdSafety != null) return pwdSafety;
        if (!hasRef && ("safe".equals(opts.policy) || opts.dryRun)) {
            DroidAccessibilityService.TargetInfo info = service.resolveTargetAt(display, x, y, null);
            if (info != null) {
                targetDesc = info.label;
                targetBounds = info.bounds;
            }
            if (targetBounds == null) {
                targetBounds = new Rect(Math.max(0, x - 24), Math.max(0, y - 24), x + 24, y + 24);
            }
        }
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, actionName, targetDesc,
                targetBounds, opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) return l2Gate;
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(opts.observeMode)
                && opts.waitMs <= 0) ? VscreenManager.currentFrameSeq(context, display) : 0L;
        JSONObject result = null;
        if ("a11y".equals(anchor) && resolvedEntry != null) {
            result = service.clickElementByRefA11y(display, resolvedEntry, longPress);
        }
        if (result == null) {
            if (display > 0) {
                JSONObject payload = new JSONObject();
                payload.put("action", actionName).put("x", x).put("y", y);
                result = sendVscreenAction(display, payload);
            } else {
                result = service.tap(x, y, longPress);
            }
        }
        if (hasRef && result.optBoolean("ok", false)) {
            result.put("ref", ref);
            if (!result.has("center")) result.put("center", new JSONArray().put(x).put(y));
            if (!anchor.isEmpty() && !"center".equals(anchor)) result.put("anchor", anchor);
        }
        ActionChecks.sleepWait(result, opts.waitMs);
        return ActionChecks.attachObserve(service, display, opts.observeMode, opts.norm, result,
                true, preRev, prePkg, false, preFrameSeq);
    }

    private JSONObject fallbackCoreTapByText(DroidAccessibilityService service, int display,
                                             String actionName, String packageFilter,
                                             boolean raw, JSONObject result) throws Exception {
        JSONArray center = result.optJSONArray("center");
        if (center == null || center.length() < 2) return result;
        int cx = center.optInt(0);
        int cy = center.optInt(1);
        JSONObject coordSafety = service.checkActionSafety(display, cx, cy);
        if (coordSafety != null) return coordSafety;
        JSONObject coordPwd = service.checkPasswordSafety(display, cx, cy, packageFilter, raw);
        if (coordPwd != null) return coordPwd;
        JSONObject payload = new JSONObject();
        payload.put("action", actionName).put("x", cx).put("y", cy);
        JSONObject core = VscreenManager.input(context, display, payload);
        if (core.optBoolean("ok")) {
            JSONObject merged = Json.ok();
            merged.put("method", "core_gesture").put("display", display);
            for (String k : new String[]{"matched", "index", "text", "package", "bounds", "center"}) {
                if (result.has(k)) merged.put(k, result.opt(k));
            }
            return merged;
        }
        core.put("original_error", result.optString("error"))
                .put("text", result.optString("text")).put("center", center);
        return core;
    }

    JSONObject screenInput(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_input", true); if (reqGate != null) return reqGate;
        if (!(body.has("text") || uri.has("text"))) return Json.error("missing_text");
        String text = BridgeParams.param(body, uri, "text");
        String ref = BridgeParams.param(body, uri, "ref").trim();
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        boolean norm = opts.norm;
        String observeMode = opts.observeMode;
        String packageFilter = BridgeParams.param(body, uri, "package");
        boolean raw = BridgeParams.boolParam(body, uri, "raw", false);
        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, true);
        if (sc.error != null) return sc.error;
        DroidAccessibilityService service = sc.service;
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        ActionChecks.TargetCoords target = ActionChecks.resolveInputCoords(
                context, uri, body, service, display, ref, norm, observeMode, preRev, prePkg);
        if (target.error != null) return target.error;
        int x = target.x, y = target.y;
        boolean hasCoords = x >= 0 && y >= 0;
        boolean tapWanted = hasCoords && BridgeParams.boolParam(body, uri, "tap", true);
        if (hasCoords) {
            JSONObject pwSafety = service.checkPasswordSafety(display, x, y, packageFilter, raw);
            if (pwSafety != null) {
                if (!pwSafety.has("display")) pwSafety.put("display", display);
                if ("password_field_refused".equals(pwSafety.optString("error"))
                        && !pwSafety.has("stage")) pwSafety.put("stage", "pre_tap");
                return pwSafety;
            }
        }
        JSONObject safety = service.checkActionSafety(
                display, hasCoords ? x : -1, hasCoords ? y : -1);
        if (safety != null) return safety;
        Rect targetBounds = target.bounds;
        String targetDesc = target.desc;
        if (hasCoords && ref.isEmpty() && ("safe".equals(opts.policy) || opts.dryRun)) {
            DroidAccessibilityService.TargetInfo info = service.resolveTargetAt(display, x, y, null);
            if (info != null) {
                targetDesc = info.label;
                targetBounds = info.bounds;
            }
        }
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "input",
                targetDesc.isEmpty() ? text : (targetDesc + " " + text),
                targetBounds, opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) return l2Gate;
        boolean clear = BridgeParams.boolParam(body, uri, "clear", false);
        boolean submit = BridgeParams.boolParam(body, uri, "submit", false);
        boolean imeLease = BridgeParams.boolParam(body, uri, "ime_lease", display == 0);
        boolean restoreClipboard = BridgeParams.boolParam(body, uri, "restore_clipboard", false);

        JSONObject result;
        if (display > 0) {
            if (tapWanted) {
                JSONObject payload = new JSONObject();
                payload.put("action", "tap").put("x", x).put("y", y);
                JSONObject tapped = VscreenManager.input(context, display, payload);
                if (!tapped.optBoolean("ok")) {
                    tapped.put("stage", "tap").put("display", display);
                    ActionChecks.sleepWait(tapped, opts.waitMs);
                    return ActionChecks.attachObserve(
                            service, display, observeMode, norm, tapped, false, preRev, prePkg);
                }
                service.waitForFocus(350L);
            }
            result = service.inputText(text, x, y, false, packageFilter, raw, display,
                    clear, submit, imeLease, restoreClipboard);
        } else {
            result = service.inputText(text, x, y, tapWanted, packageFilter, raw, 0,
                    clear, submit, imeLease, restoreClipboard);
        }
        result.put("tapped", tapWanted);
        if (!ref.isEmpty() && result.optBoolean("ok", false)) result.put("ref", ref);
        ActionChecks.sleepWait(result, opts.waitMs);
        boolean imeSettled = result.optBoolean("post_commit_settled", false);
        return ActionChecks.attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, imeSettled);
    }

    JSONObject screenBlindInput(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_input", true); if (reqGate != null) return reqGate;
        if (!(body.has("text") || uri.has("text"))) return Json.error("missing_text");
        String text = BridgeParams.param(body, uri, "text");
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        boolean norm = opts.norm;
        String observeMode = opts.observeMode;
        String ref = BridgeParams.param(body, uri, "ref").trim();

        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, true);
        if (sc.error != null) return sc.error;
        DroidAccessibilityService service = sc.service;
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        ActionChecks.TargetCoords target = ActionChecks.resolveInputCoords(
                context, uri, body, service, display, ref, norm, observeMode, preRev, prePkg);
        if (target.error != null) return target.error;
        int x = target.x, y = target.y;
        Rect targetBounds = target.bounds;
        String targetDesc = target.desc;
        boolean tapWanted = (x >= 0 && y >= 0) && BridgeParams.boolParam(body, uri, "tap", true);
        boolean submit = BridgeParams.boolParam(body, uri, "submit", false);
        boolean restoreClipboard = BridgeParams.boolParam(body, uri, "restore_clipboard", false);

        JSONObject safety = service.checkActionSafety(
                display, tapWanted ? x : -1, tapWanted ? y : -1);
        if (safety != null) return safety;
        if (x >= 0 && y >= 0) {
            JSONObject pwSafety = service.checkPasswordSafety(display, x, y, "", false);
            if (pwSafety != null) return pwSafety;
            if (ref.isEmpty() && ("safe".equals(opts.policy) || opts.dryRun)) {
                DroidAccessibilityService.TargetInfo info =
                        service.resolveTargetAt(display, x, y, null);
                if (info != null) {
                    targetDesc = info.label;
                    targetBounds = info.bounds;
                }
            }
        }
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "blind_input",
                targetDesc.isEmpty() ? text : (targetDesc + " " + text),
                targetBounds, opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) return l2Gate;
        JSONObject result = service.blindInput(
                text, x, y, tapWanted, submit, restoreClipboard, display);
        if (!result.optBoolean("ok", false) && "priv_required".equals(result.optString("error"))) {
            return result;
        }
        ActionChecks.sleepWait(result, opts.waitMs);
        boolean imeSettled = result.optBoolean("post_commit_settled", false);
        return ActionChecks.attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, imeSettled);
    }

    JSONObject screenSwipe(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_swipe", true); if (reqGate != null) return reqGate;
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, false);
        if (sc.error != null) return sc.error;
        DroidAccessibilityService service = sc.service;
        int[] screenDims = WindowCollector.screenSize(context, display);
        int[] pts = ActionChecks.resolveTwoPoints(uri, body, opts.norm, screenDims);
        if (pts == null) return Json.error("invalid_coordinates");
        int x1 = pts[0], y1 = pts[1], x2 = pts[2], y2 = pts[3];
        int duration = BridgeParams.intParam(body, uri, "duration", 300, 0, Integer.MAX_VALUE);
        float curve = BridgeParams.floatParam(body, uri, "curve", 0f);
        boolean hasCtrlPt = (body.has("cx") || uri.has("cx")) && (body.has("cy") || uri.has("cy"));
        float ctrlX = hasCtrlPt ? ActionChecks.resolveCoord(
                BridgeParams.intParam(body, uri, "cx", 0), opts.norm, screenDims[0]) : 0f;
        float ctrlY = hasCtrlPt ? ActionChecks.resolveCoord(
                BridgeParams.intParam(body, uri, "cy", 0), opts.norm, screenDims[1]) : 0f;

        JSONObject gate = ActionChecks.checkDualSafetyAndL2(
                context, service, display, "swipe", x1, y1, x2, y2, opts);
        if (gate != null) return gate;
        if (display > 0) VscreenManager.touch(context);
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(opts.observeMode)
                && opts.waitMs <= 0) ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject().put("action", "swipe")
                    .put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2)
                    .put("duration", duration);
            if (Math.abs(curve) > 0.01f) payload.put("curve", curve);
            if (hasCtrlPt) payload.put("cx", ctrlX).put("cy", ctrlY);
            result = sendVscreenAction(display, payload);
        } else {
            result = service.swipe(x1, y1, x2, y2, duration, curve, hasCtrlPt, ctrlX, ctrlY);
        }
        ActionChecks.sleepWait(result, opts.waitMs);
        return ActionChecks.attachObserve(service, display, opts.observeMode, opts.norm, result,
                true, preRev, prePkg, false, preFrameSeq);
    }

    JSONObject screenPinch(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_swipe", true); if (reqGate != null) return reqGate;
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, false);
        if (sc.error != null) return sc.error;
        DroidAccessibilityService service = sc.service;
        int[] screenDims = WindowCollector.screenSize(context, display);
        int rawCx = (body.has("cx") || uri.has("cx"))
                ? BridgeParams.intParam(body, uri, "cx", -1) : (opts.norm ? 500 : screenDims[0] / 2);
        int rawCy = (body.has("cy") || uri.has("cy"))
                ? BridgeParams.intParam(body, uri, "cy", -1) : (opts.norm ? 500 : screenDims[1] / 2);
        int cx = ActionChecks.resolveCoord(rawCx, opts.norm, screenDims[0]);
        int cy = ActionChecks.resolveCoord(rawCy, opts.norm, screenDims[1]);
        if (cx < 0 || cy < 0) return Json.error("invalid_coordinates");
        int[] dists = ActionChecks.resolvePinchDistances(
                BridgeParams.floatParam(body, uri, "scale", 0f),
                BridgeParams.intParam(body, uri, "start_dist", -1),
                BridgeParams.intParam(body, uri, "end_dist", -1));
        float angle = BridgeParams.floatParam(body, uri, "angle", 0f);
        long duration = Math.max(80L,
                Math.min(BridgeParams.longParam(body, uri, "duration", 300L), 3000L));

        JSONObject safety = service.checkActionSafety(display, cx, cy);
        if (safety != null) return safety;
        Rect rect = new Rect(Math.max(0, cx - 40), Math.max(0, cy - 40), cx + 40, cy + 40);
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "pinch", "", rect,
                opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) return l2Gate;
        if (display > 0) VscreenManager.touch(context);
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);

        JSONObject result = display > 0
                ? sendVscreenAction(display, new JSONObject().put("action", "pinch")
                        .put("cx", cx).put("cy", cy).put("start_dist", dists[0])
                        .put("end_dist", dists[1]).put("angle", angle).put("duration", duration))
                : service.pinch(cx, cy, dists[0], dists[1], angle, duration);
        ActionChecks.sleepWait(result, opts.waitMs);
        return ActionChecks.attachObserve(
                service, display, opts.observeMode, opts.norm, result, false, preRev, prePkg);
    }

    JSONObject screenDrag(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_swipe", true); if (reqGate != null) return reqGate;
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, false);
        if (sc.error != null) return sc.error;
        DroidAccessibilityService service = sc.service;
        int[] screenDims = WindowCollector.screenSize(context, display);
        int[] pts = ActionChecks.resolveTwoPoints(uri, body, opts.norm, screenDims);
        if (pts == null) return Json.error("invalid_coordinates");
        int x1 = pts[0], y1 = pts[1], x2 = pts[2], y2 = pts[3];
        long holdStart = BridgeParams.longParam(body, uri, "hold_start", 300L);
        long dwellEnd = BridgeParams.longParam(body, uri, "dwell_end", 150L);
        long duration = BridgeParams.longParam(body, uri, "duration", 500L);

        JSONObject gate = ActionChecks.checkDualSafetyAndL2(
                context, service, display, "drag", x1, y1, x2, y2, opts);
        if (gate != null) return gate;
        if (display > 0) VscreenManager.touch(context);
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);

        JSONObject result = display > 0
                ? sendVscreenAction(display, new JSONObject().put("action", "drag")
                        .put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2)
                        .put("hold_start", holdStart).put("dwell_end", dwellEnd)
                        .put("duration", duration))
                : service.drag(x1, y1, x2, y2, holdStart, dwellEnd, duration);
        ActionChecks.sleepWait(result, opts.waitMs);
        return ActionChecks.attachObserve(
                service, display, opts.observeMode, opts.norm, result, false, preRev, prePkg);
    }

    JSONObject screenKey(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject reqGate = SafetyPolicy.checkRequestGate(uri, body, "screen_input", true); if (reqGate != null) return reqGate;
        String key = BridgeParams.param(body, uri, "key");
        if (key.isEmpty()) key = BridgeParams.param(body, uri, "name");
        if (key.isEmpty()) return Json.error("missing_key");
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        int meta = BridgeParams.intParam(
                body, uri, "meta_state", BridgeParams.intParam(body, uri, "meta", 0));

        ActionChecks.ScreenContext sc = ActionChecks.prepareScreen(context, display, false);
        if (sc.error != null) return sc.error;
        DroidAccessibilityService service = sc.service;
        if (!ProtectedPackages.isKeyAllowedOnProtected(key)) {
            JSONObject safety = service.checkActionSafety(display, -1, -1);
            if (safety != null) return safety;
        }
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "key", key, null,
                opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) return l2Gate;
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(opts.observeMode)
                && opts.waitMs <= 0) ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject result;
        if (display > 0) {
            VscreenManager.touch(context);
            result = sendVscreenAction(display, buildKeyPayload(key, meta));
        } else if (ActionChecks.isGlobalAccessibilityKey(key) && meta == 0) {
            result = service.globalKey(key);
        } else {
            JSONObject payload = buildKeyPayload(key, meta);
            JSONObject coreRes = VscreenManager.input(context, 0, payload);
            if (coreRes == null || (!coreRes.optBoolean("ok", false)
                    && "core_unreachable".equals(coreRes.optString("error")))) {
                JSONObject err = Json.error("vscreen_core_required");
                err.put("key", key).put("display", 0)
                        .put("hint", "主屏非全局按键（如 enter/delete/tab/方向键/组合键）需要虚拟屏核心在线（VsCore）");
                result = err;
            } else {
                result = coreRes;
            }
        }
        ActionChecks.sleepWait(result, opts.waitMs);
        return ActionChecks.attachObserve(service, display, opts.observeMode, opts.norm, result,
                false, preRev, prePkg, false, preFrameSeq);
    }

    JSONObject screenBatch(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject g = SafetyPolicy.checkRequestGate(uri, body, "joint_action", true); if (g != null) return g;
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        return service == null ? ActionChecks.noService()
                : SafetyPolicy.tagExecuted(BatchExecutor.executeBatch(context, service, body));
    }

    private JSONObject sendVscreenAction(int display, JSONObject payload) throws Exception {
        JSONObject result = VscreenManager.input(context, display, payload);
        result.put("display", display);
        return result;
    }

    private static JSONObject buildKeyPayload(String key, int meta) throws Exception {
        JSONObject payload = new JSONObject().put("action", "key").put("key", key);
        if (meta != 0) payload.put("meta_state", meta);
        return payload;
    }
}
