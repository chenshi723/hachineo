package com.local.droidhand;

import android.content.ComponentName;
import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * 应用与 Intent 域路由（R-134）：处理应用列表、拉起、快捷方式以及显式 Intent/分享。
 */
final class AppRoutes {

    private final Context context;

    AppRoutes(Context context) {
        this.context = context;
    }

    JSONObject appList(BridgeParams.Query uri, JSONObject body) throws JSONException {
        boolean forceRefresh = BridgeParams.boolParam(body, uri, "refresh", false);
        List<AppIndex.Entry> entries = forceRefresh
                ? AppIndex.refresh(context)
                : AppIndex.getCached(context);
        String query = BridgeParams.param(body, uri, "q").toLowerCase(Locale.ROOT);
        boolean launchableOnly = BridgeParams.boolParam(body, uri, "launchable", false);
        JSONArray filtered = new JSONArray();
        for (AppIndex.Entry entry : entries) {
            if (entry == null) {
                continue;
            }
            if (launchableOnly && !entry.launchable) {
                continue;
            }
            if (!query.isEmpty()) {
                String label = entry.label == null ? "" : entry.label.toLowerCase(Locale.ROOT);
                String pkg = entry.packageName == null
                        ? "" : entry.packageName.toLowerCase(Locale.ROOT);
                if (!label.contains(query) && !pkg.contains(query)) {
                    continue;
                }
            }
            filtered.put(entry.toJson());
        }
        JSONObject result = Json.ok();
        result.put("count", filtered.length());
        result.put("apps", filtered);
        return result;
    }

    JSONObject appLaunch(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "intent_open", true);
        if (gate != null) return gate;
        String query = BridgeParams.param(body, uri, "package");
        if (query.isEmpty()) {
            query = BridgeParams.param(body, uri, "name");
        }
        if (query.isEmpty()) {
            query = BridgeParams.param(body, uri, "q");
        }
        if (query.isEmpty()) {
            return Json.error("missing_query");
        }
        if (ProtectedPackages.isBlockedOrProtected(context, query)) {
            return ActionChecks.blockedPackageError(query);
        }
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        int waitMs = opts.waitMs;
        String observeMode = opts.observeMode;

        JSONObject mismatch = ActionChecks.checkDisplayMismatch(context, display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return ActionChecks.noService();
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject resolved = service.resolveLaunch(query);
        String resolvedPkg = resolved.optBoolean("ok") ? resolved.optString("package", "") : "";
        if (!resolvedPkg.isEmpty() && ProtectedPackages.isBlockedOrProtected(context, resolvedPkg)) {
            return ActionChecks.blockedPackageError(resolvedPkg);
        }
        if (!resolved.optBoolean("ok")
                && "protected_package_blocked".equals(resolved.optString("error"))) {
            return resolved;
        }

        String l2Target = !resolvedPkg.isEmpty() ? (resolvedPkg + " " + query) : query;
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "launch", l2Target, null,
                opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject result = display > 0
                ? launchOnVirtualDisplay(display, resolved, resolvedPkg)
                : service.launchApp(query);
        if (result.optBoolean("ok", false)) {
            result.put("status", "submitted");
            result.put("executed", false);
        }

        ActionChecks.sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (result.optBoolean("ok", false) && waitMs <= 0
                && ActionChecks.wantsObserve(observeMode)) {
            service.waitForActivityTransition(
                    display, result.optString("package", resolvedPkg), prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return ActionChecks.attachObserve(service, display, observeMode, opts.norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    private JSONObject launchOnVirtualDisplay(int display, JSONObject resolved, String resolvedPkg)
            throws Exception {
        if (!resolved.optBoolean("ok")) {
            return resolved;
        }
        String component = resolved.optString("component", "");
        if (!component.isEmpty()) {
            ComponentName cn = ComponentName.unflattenFromString(component);
            String compPkg = cn != null ? cn.getPackageName() : "";
            if (ProtectedPackages.isBlockedOrProtected(context, compPkg)) {
                return ActionChecks.blockedPackageError(compPkg);
            }
        }
        if (component.isEmpty()) {
            JSONObject error = Json.error("app_not_launchable");
            error.put("package", resolvedPkg);
            error.put("label", resolved.optString("label"));
            return error;
        }
        JSONObject launched = VscreenManager.launch(context, display, component);
        if (!launched.optBoolean("ok")) {
            launched.put("package", resolvedPkg);
            launched.put("label", resolved.optString("label"));
            launched.put("display", display);
            return launched;
        }
        JSONObject result = Json.ok();
        result.put("package", resolvedPkg);
        result.put("label", resolved.optString("label"));
        result.put("component", component);
        result.put("display", display);
        result.put("core", launched);
        return result;
    }

    JSONObject appShortcuts(BridgeParams.Query uri, JSONObject body) throws JSONException {
        String pkg = BridgeParams.param(body, uri, "package");
        if (pkg.isEmpty()) {
            pkg = BridgeParams.param(body, uri, "q");
        }
        return IntentLauncher.getShortcuts(context, pkg);
    }

    JSONObject appShortcutLaunch(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "intent_open", true);
        if (gate != null) return gate;
        String pkg = BridgeParams.param(body, uri, "package").trim();
        String id = BridgeParams.param(body, uri, "id").trim();
        if (id.isEmpty()) {
            id = BridgeParams.param(body, uri, "shortcut_id").trim();
        }
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        int waitMs = opts.waitMs;
        String observeMode = opts.observeMode;

        JSONObject mismatch = ActionChecks.checkDisplayMismatch(context, display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "shortcut",
                pkg + " " + id, null, opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject result = IntentLauncher.launchShortcut(context, pkg, id, display);
        if (result.optBoolean("ok", false)) {
            result.put("status", "submitted");
            result.put("executed", false);
        }
        ActionChecks.sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (service != null && result.optBoolean("ok", false)
                && waitMs <= 0 && ActionChecks.wantsObserve(observeMode)) {
            service.waitForActivityTransition(
                    display, result.optString("package", pkg), prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return ActionChecks.attachObserve(service, display, observeMode, opts.norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    JSONObject intentStart(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "intent_open", true);
        if (gate != null) return gate;
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        int waitMs = opts.waitMs;
        String observeMode = opts.observeMode;

        JSONObject mismatch = ActionChecks.checkDisplayMismatch(context, display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        String targetDesc = (BridgeParams.param(body, uri, "uri") + " "
                + BridgeParams.param(body, uri, "alias") + " "
                + BridgeParams.param(body, uri, "action") + " "
                + BridgeParams.param(body, uri, "package") + " "
                + BridgeParams.param(body, uri, "component")).trim();
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "open", targetDesc, null,
                opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject effectiveBody = copyBodyWithDisplay(body, display);
        JSONObject result = IntentLauncher.startIntent(context, service, effectiveBody);
        if (result.optBoolean("ok", false)) {
            result.put("status", "prefilled");
            result.put("executed", false);
        }
        ActionChecks.sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (service != null && result.optBoolean("ok", false)
                && waitMs <= 0 && ActionChecks.wantsObserve(observeMode)) {
            String expectedPkg = result.optString(
                    "package", BridgeParams.param(body, uri, "package").trim());
            service.waitForActivityTransition(
                    display, expectedPkg, prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return ActionChecks.attachObserve(service, display, observeMode, opts.norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    JSONObject intentShare(BridgeParams.Query uri, JSONObject body) throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(uri, body, "intent_share", true);
        if (gate != null) return gate;
        ActionChecks.CommonOpts opts = ActionChecks.CommonOpts.parse(uri, body);
        int display = opts.display;
        int waitMs = opts.waitMs;
        String observeMode = opts.observeMode;

        JSONObject mismatch = ActionChecks.checkDisplayMismatch(context, display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = ActionChecks.currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && ActionChecks.wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        String targetDesc = (BridgeParams.param(body, uri, "package") + " "
                + BridgeParams.param(body, uri, "filename") + " "
                + BridgeParams.param(body, uri, "file_path")).trim();
        JSONObject l2Gate = ActionChecks.checkL2Gate(service, display, "share", targetDesc, null,
                opts.policy, opts.dryRun, opts.confirmToken, context, true);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject effectiveBody = copyBodyWithDisplay(body, display);
        JSONObject result = IntentLauncher.shareFile(context, service, effectiveBody);
        if (result.optBoolean("ok", false)) {
            result.put("status", "prefilled");
            result.put("executed", false);
        }
        ActionChecks.sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (service != null && result.optBoolean("ok", false)
                && waitMs <= 0 && ActionChecks.wantsObserve(observeMode)) {
            String expectedPkg = result.optString(
                    "package", BridgeParams.param(body, uri, "package").trim());
            service.waitForActivityTransition(
                    display, expectedPkg, prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return ActionChecks.attachObserve(service, display, observeMode, opts.norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    private static JSONObject copyBodyWithDisplay(JSONObject body, int display)
            throws JSONException {
        JSONObject effectiveBody = body != null ? new JSONObject(body.toString()) : new JSONObject();
        if (!effectiveBody.has("display") && display > 0) {
            effectiveBody.put("display", display);
        }
        return effectiveBody;
    }
}
