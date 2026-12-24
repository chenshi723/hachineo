package com.local.droidhand;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 虚拟屏应用启动、活动直达、落屏三态验证与快捷方式查询（R-136）：
 * - 原样保留 IActivityManager.startActivityAsUser* 进程内反射适配与 /system/bin/am start 兜底；
 * - 保持 launchPackage（校验落屏三态）与 startActivityEndpoint（直达封装）既有契约差异；
 * - 与 SlotRegistry 仅通过只读解析协作，不持有任何槽位写权。
 */
final class CoreLaunch {

    private static final Pattern DISPLAY_HEADER_PATTERN =
            Pattern.compile("^Display #(\\d+)\\b");
    private static final Pattern PAYMENT_SHORTCUT_PATTERN =
            Pattern.compile("(付款|收款|转账|扫一扫|pay|wallet|transfer)", Pattern.CASE_INSENSITIVE);
    private static final int GRANT_FLAGS_MASK =
            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    static final class LaunchResult {
        final boolean ok;
        final String method;
        final int exit;
        final String output;

        LaunchResult(boolean ok, String method, int exit, String output) {
            this.ok = ok;
            this.method = method;
            this.exit = exit;
            this.output = output;
        }
    }

    /** 可注入的启动执行与落屏探测后端，便于在纯 JVM 中回归验证三态与回落逻辑。 */
    interface Backend {
        LaunchResult launch(Context context, Intent intent, int targetDisplayId,
                            String componentStr, boolean multipleTask,
                            SlotRegistry.ErrorReporter errorReporter);
        int verifyLaunchedDisplay(String targetPkg, int expectedDisplayId);
        String resolveComponent(String pkg);
    }

    private final Backend backend;
    private final CoreExec.Runner execRunner;

    private static final class SystemBackend implements Backend {
        private final CoreExec.Runner runner;
        SystemBackend(CoreExec.Runner runner) { this.runner = runner; }
        @Override public LaunchResult launch(Context ctx, Intent intent, int targetDisplayId,
                                             String comp, boolean mult, SlotRegistry.ErrorReporter err) {
            return launchIntentWithFallback(ctx, intent, targetDisplayId, comp, mult, runner, err);
        }
        @Override public int verifyLaunchedDisplay(String targetPkg, int expectedDisplayId) {
            return CoreLaunch.verifyLaunchedDisplay(targetPkg, expectedDisplayId, runner, 150L);
        }
        @Override public String resolveComponent(String pkg) {
            return CoreLaunch.resolveComponent(pkg, runner);
        }
    }

    CoreLaunch() {
        this(new SystemBackend(CoreExec.SYSTEM_RUNNER), CoreExec.SYSTEM_RUNNER);
    }

    CoreLaunch(Backend backend, CoreExec.Runner execRunner) {
        this.backend = backend;
        this.execRunner = execRunner;
    }

    JSONObject launchPackage(Context context, SlotRegistry slots,
                             int requestedDisplay, String component, String pkg,
                             boolean multipleTask,
                             SlotRegistry.ErrorReporter errorReporter) throws Exception {
        SlotRegistry.DisplaySlot slot = slots.resolveSlot(requestedDisplay);
        if (slot == null) {
            return Json.error("display_not_found");
        }
        String comp = component == null ? "" : component;
        String pkgName = pkg == null ? "" : pkg;
        if (!pkgName.isEmpty() && ProtectedPackages.isBlockedOrProtected(pkgName)) {
            return blockedPackageError(pkgName, "");
        }
        if (comp.isEmpty() && !pkgName.isEmpty()) {
            comp = backend.resolveComponent(pkgName);
        }
        if (comp.isEmpty()) {
            return Json.error("missing_component");
        }
        if (!comp.matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")) {
            return Json.error("invalid_component");
        }
        int slash = comp.indexOf('/');
        String targetPkg = slash > 0 ? comp.substring(0, slash) : pkgName;
        if (ProtectedPackages.isBlockedOrProtected(targetPkg)) {
            return blockedPackageError(targetPkg, comp);
        }

        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        intent.setComponent(ComponentName.unflattenFromString(comp));
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | (multipleTask ? Intent.FLAG_ACTIVITY_MULTIPLE_TASK : 0));

        LaunchResult lr = backend.launch(
                context, intent, slot.displayId, comp, multipleTask, errorReporter);
        if (lr.ok && backend.verifyLaunchedDisplay(targetPkg, slot.displayId) == 0) {
            return buildLaunchResponse(
                    Json.error("launched_on_wrong_display"), slot.displayId, lr)
                    .put("actual_display_id", 0)
                    .put("component", comp)
                    .put("hint", "目标应用已路由到主屏(display 0)；可尝试 multiple_task=true");
        }
        return buildLaunchResponse(
                lr.ok ? Json.ok() : Json.error("launch_failed"), slot.displayId, lr)
                .put("component", comp);
    }

    private static JSONObject buildLaunchResponse(JSONObject base, int displayId, LaunchResult lr)
            throws Exception {
        return base.put("display_id", displayId)
                .put("method", lr.method)
                .put("exit", lr.exit)
                .put("output", CoreExec.trim(lr.output, 1200));
    }

    JSONObject startActivityEndpoint(Context context, SlotRegistry slots,
                                     int requestedDisplay,
                                     String uriStr, String action,
                                     String componentStr, String pkg, String mime,
                                     boolean multipleTask, JSONObject body,
                                     SlotRegistry.ErrorReporter errorReporter) throws Exception {
        int targetDisplayId = requestedDisplay >= 0 ? requestedDisplay : slots.primaryDisplayId();
        if (targetDisplayId > 0 && slots.resolveSlot(targetDisplayId) == null) {
            return Json.error("display_not_found");
        }
        uriStr = uriStr == null ? "" : uriStr.trim();
        action = action == null ? "" : action.trim();
        componentStr = componentStr == null ? "" : componentStr.trim();
        pkg = pkg == null ? "" : pkg.trim();
        mime = mime == null ? "" : mime.trim();

        Uri parsedUri = null;
        if (!uriStr.isEmpty()) {
            parsedUri = Uri.parse(uriStr);
            String scheme = parsedUri.getScheme() == null
                    ? "" : parsedUri.getScheme().trim().toLowerCase(Locale.ROOT);
            String lowerRaw = uriStr.toLowerCase(Locale.ROOT);
            if ("file".equals(scheme)
                    || "intent".equals(scheme)
                    || "android-app".equals(scheme)
                    || lowerRaw.startsWith("file:")
                    || lowerRaw.startsWith("intent:")
                    || lowerRaw.startsWith("android-app:")) {
                return Json.error("uri_scheme_forbidden");
            }
            if ("content".equals(scheme) || lowerRaw.startsWith("content:")) {
                String auth = parsedUri.getAuthority();
                if (auth != null) {
                    int at = auth.lastIndexOf('@');
                    if (at >= 0) {
                        auth = auth.substring(at + 1);
                    }
                } else {
                    auth = "";
                }
                String authLower = auth.trim().toLowerCase(Locale.ROOT);
                String hostLower = parsedUri.getHost() == null
                        ? "" : parsedUri.getHost().trim().toLowerCase(Locale.ROOT);
                if (authLower.startsWith("com.local.droidhand")
                        || hostLower.startsWith("com.local.droidhand")) {
                    return Json.error("uri_scheme_forbidden");
                }
            }
        }
        if ("android.intent.action.CALL".equalsIgnoreCase(action)) {
            return Json.error("action_forbidden");
        }
        if (!pkg.isEmpty() && ProtectedPackages.isBlockedOrProtected(pkg)) {
            return blockedPackageError(pkg, "");
        }
        ComponentName componentName = null;
        if (!componentStr.isEmpty()) {
            componentName = ComponentName.unflattenFromString(componentStr);
            if (componentName == null) {
                return Json.error("invalid_component");
            }
            if (ProtectedPackages.isBlockedOrProtected(componentName.getPackageName())) {
                return blockedPackageError(componentName.getPackageName(), componentStr);
            }
        }

        Intent intent = buildActivityIntent(
                action, parsedUri, mime, componentName, pkg, multipleTask, body);
        intent.setSelector(null);
        intent.removeFlags(GRANT_FLAGS_MASK);

        String[] resolvedOut = new String[]{pkg};
        JSONObject blocked = checkResolvedPackages(context, intent, resolvedOut);
        if (blocked != null) {
            return blocked;
        }

        LaunchResult lr = backend.launch(
                context, intent, targetDisplayId, componentStr, multipleTask, errorReporter);
        return buildLaunchResponse(
                lr.ok ? Json.ok() : Json.error("start_activity_failed"), targetDisplayId, lr)
                .put("package", resolvedOut[0]);
    }

    private static Intent buildActivityIntent(String action, Uri parsedUri, String mime,
                                              ComponentName componentName, String pkg,
                                              boolean multipleTask, JSONObject body) {
        Intent intent = new Intent();
        if (!action.isEmpty()) {
            intent.setAction(action);
        } else if (parsedUri != null) {
            intent.setAction(Intent.ACTION_VIEW);
        } else if (componentName != null) {
            intent.setAction(Intent.ACTION_MAIN);
        }
        if (parsedUri != null) {
            if (!mime.isEmpty()) {
                intent.setDataAndType(parsedUri, mime);
            } else {
                intent.setData(parsedUri);
            }
        } else if (!mime.isEmpty()) {
            intent.setType(mime);
        }
        if (componentName != null) {
            intent.setComponent(componentName);
        } else if (!pkg.isEmpty()) {
            intent.setPackage(pkg);
        }
        applyExtras(intent, body);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | (multipleTask ? Intent.FLAG_ACTIVITY_MULTIPLE_TASK : 0));
        return intent;
    }

    private static void applyExtras(Intent intent, JSONObject body) {
        JSONObject extrasObj = body != null ? body.optJSONObject("extras") : null;
        JSONArray keys = extrasObj != null ? extrasObj.names() : null;
        if (keys == null) {
            return;
        }
        for (int i = 0; i < keys.length(); i++) {
            String k = keys.optString(i, "");
            if (k.isEmpty()) continue;
            Object v = extrasObj.opt(k);
            if (v instanceof Boolean) intent.putExtra(k, (Boolean) v);
            else if (v instanceof Integer) intent.putExtra(k, (Integer) v);
            else if (v instanceof Long) intent.putExtra(k, (Long) v);
            else if (v instanceof Double) intent.putExtra(k, (Double) v);
            else if (v != null && v != JSONObject.NULL) intent.putExtra(k, String.valueOf(v));
        }
    }

    private static JSONObject checkResolvedPackages(Context context, Intent intent,
                                                    String[] resolvedPkgHolder) throws Exception {
        if (context == null || intent == null) return null;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return null;
            List<ResolveInfo> resolvedList = pm.queryIntentActivities(intent, 0);
            if (resolvedList != null) {
                for (ResolveInfo ri : resolvedList) {
                    JSONObject blocked = inspectResolveInfo(ri, resolvedPkgHolder);
                    if (blocked != null) return blocked;
                }
            }
            return inspectResolveInfo(pm.resolveActivity(intent, 0), resolvedPkgHolder);
        } catch (Throwable ignored) {
            // PackageManager 不可用时继续走启动，前端显式包名/组件名已完成受保护拦截
            return null;
        }
    }

    private static JSONObject inspectResolveInfo(ResolveInfo ri, String[] resolvedPkgHolder)
            throws Exception {
        if (ri == null || ri.activityInfo == null) {
            return null;
        }
        String rPkg = ri.activityInfo.packageName;
        if (ProtectedPackages.isBlockedOrProtected(rPkg)) {
            return blockedPackageError(rPkg, "");
        }
        if (resolvedPkgHolder[0].isEmpty()) {
            resolvedPkgHolder[0] = rPkg;
        }
        return null;
    }

    private static JSONObject blockedPackageError(String pkg, String component) throws Exception {
        JSONObject blocked = Json.error("protected_package_blocked");
        blocked.put("package", pkg);
        if (component != null && !component.isEmpty()) {
            blocked.put("component", component);
        }
        return blocked;
    }

    private static void addOpt(List<String> cmd, String flag, String value) {
        if (value != null && !value.isEmpty()) {
            cmd.add(flag);
            cmd.add(value);
        }
    }

    static LaunchResult launchIntentWithFallback(Context context, Intent intent,
                                                 int targetDisplayId, String componentStr,
                                                 boolean multipleTask, CoreExec.Runner runner,
                                                 SlotRegistry.ErrorReporter errorReporter) {
        // 1. 优先通过 IActivityManager.startActivityAsUser 进程内反射直启动
        try {
            int code = invokeStartActivityAsUser(context, intent, targetDisplayId);
            if (code >= 0) {
                return new LaunchResult(true, "iam_reflection", code, "START_CODE=" + code);
            }
        } catch (Throwable t) {
            errorReporter.report(t);
        }

        // 2. 兜底 /system/bin/am start --display
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("--user");
            cmd.add("current");
            if (targetDisplayId >= 0) {
                addOpt(cmd, "--display", String.valueOf(targetDisplayId));
            }
            addOpt(cmd, "-a", intent.getAction());
            addOpt(cmd, "-d", intent.getDataString());
            addOpt(cmd, "-t", intent.getType());
            if (!componentStr.isEmpty()) {
                addOpt(cmd, "-n", componentStr);
            } else {
                addOpt(cmd, "-p", intent.getPackage());
            }
            addOpt(cmd, "-f", multipleTask ? "0x18000000" : "0x10000000");
            CoreExec.ExecResult er = runner.exec(8000L, cmd.toArray(new String[0]));
            boolean ok = er.exit == 0 && !er.output.contains("Error")
                    && !er.output.contains("Exception");
            return new LaunchResult(ok, "am_start", er.exit, er.output);
        } catch (Throwable t) {
            return new LaunchResult(false, "am_start", -1,
                    t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static int invokeStartActivityAsUser(Context context, Intent intent,
                                                 int targetDisplayId) throws Exception {
        Object am = null;
        try {
            Class<?> amClass = Class.forName("android.app.ActivityManager");
            am = amClass.getMethod("getService").invoke(null);
        } catch (Throwable ignored) {
            // 低版本系统无 ActivityManager.getService 时回落到 ActivityManagerNative
        }
        if (am == null) {
            Class<?> amn = Class.forName("android.app.ActivityManagerNative");
            am = amn.getMethod("getDefault").invoke(null);
        }
        if (am == null) {
            throw new IllegalStateException("IActivityManager unavailable");
        }

        ActivityOptions opts = ActivityOptions.makeBasic();
        if (targetDisplayId >= 0) {
            opts.setLaunchDisplayId(targetDisplayId);
        }
        Bundle optsBundle = opts.toBundle();
        String callingPkg = context != null ? context.getPackageName() : "com.android.shell";

        Method targetMethod = null;
        for (String methodName : new String[]{"startActivityAsUserWithFeature", "startActivityAsUser"}) {
            for (Method m : am.getClass().getMethods()) {
                if (!methodName.equals(m.getName())) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                if (p.length >= 11 && p[p.length - 1] == int.class && p[p.length - 2] == Bundle.class) {
                    targetMethod = m;
                    break;
                }
            }
            if (targetMethod != null) {
                break;
            }
        }
        if (targetMethod == null) {
            throw new NoSuchMethodException("startActivityAsUser");
        }

        Class<?>[] p = targetMethod.getParameterTypes();
        Object[] args = new Object[p.length];
        int intentIdx = -1;
        for (int i = 0; i < p.length; i++) {
            if (p[i] == Intent.class) {
                intentIdx = i;
                break;
            }
        }
        if (intentIdx < 2) {
            throw new IllegalStateException("unexpected startActivityAsUser signature");
        }
        args[0] = null; // IApplicationThread caller
        args[1] = callingPkg;
        for (int i = 2; i < intentIdx; i++) {
            args[i] = null; // callingFeatureId
        }
        args[intentIdx] = intent;
        args[intentIdx + 1] = intent.getType();
        args[intentIdx + 2] = null; // resultTo
        args[intentIdx + 3] = null; // resultWho
        args[intentIdx + 4] = 0; // requestCode
        args[intentIdx + 5] = 0; // start flags
        args[intentIdx + 6] = null; // ProfilerInfo
        args[p.length - 2] = optsBundle;
        args[p.length - 1] = -2; // UserHandle.USER_CURRENT

        targetMethod.setAccessible(true);
        Object res = targetMethod.invoke(am, args);
        return res instanceof Number ? ((Number) res).intValue() : -1;
    }

    /**
     * 检查目标包是否被系统回弹到 display 0。返回 targetDisplayId 表示确认在目标屏，
     * 返回 0 表示确认主屏出现且目标屏未出现，返回 -1 表示无法确定（不误报失败）。
     */
    static int verifyLaunchedDisplay(String targetPkg, int expectedDisplayId,
                                     CoreExec.Runner runner, long settleDelayMs) {
        if (targetPkg == null || targetPkg.isEmpty() || expectedDisplayId <= 0) {
            return -1;
        }
        if (settleDelayMs > 0L) {
            try {
                Thread.sleep(settleDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
        }
        try {
            CoreExec.ExecResult dump = runner.exec(
                    3000L, "/system/bin/dumpsys", "activity", "activities");
            if (dump.exit != 0 || dump.output.isEmpty()) {
                return -1;
            }
            return parseLaunchedDisplayDump(dump.output, targetPkg, expectedDisplayId);
        } catch (Throwable ignored) {
            // dumpsys 失败时保持“无法确定”语义，不误报回弹主屏
            return -1;
        }
    }

    static int parseLaunchedDisplayDump(String dumpOutput, String targetPkg,
                                        int expectedDisplayId) {
        if (dumpOutput == null || dumpOutput.isEmpty()
                || targetPkg == null || targetPkg.isEmpty() || expectedDisplayId <= 0) {
            return -1;
        }
        int currentDisplay = -1;
        boolean foundOnExpected = false;
        boolean foundResumedOnZero = false;
        String needle = targetPkg + "/";
        for (String rawLine : dumpOutput.split("\\r?\\n")) {
            String trimmed = rawLine.trim();
            Matcher m = DISPLAY_HEADER_PATTERN.matcher(trimmed);
            if (m.find()) {
                try {
                    currentDisplay = Integer.parseInt(m.group(1));
                } catch (NumberFormatException ignored) {
                    currentDisplay = -1;
                }
                continue;
            }
            if (currentDisplay < 0 || !trimmed.contains(needle)) {
                continue;
            }
            if (currentDisplay == expectedDisplayId) {
                if (trimmed.contains("ActivityRecord{") || trimmed.contains("ResumedActivity")) {
                    foundOnExpected = true;
                }
            } else if (currentDisplay == 0) {
                if (trimmed.contains("ResumedActivity")
                        || trimmed.contains("topResumedActivity")
                        || trimmed.contains("mResumedActivity")) {
                    foundResumedOnZero = true;
                }
            }
        }
        return foundOnExpected ? expectedDisplayId : (foundResumedOnZero ? 0 : -1);
    }

    static String resolveComponent(String pkg, CoreExec.Runner runner) {
        try {
            CoreExec.ExecResult result = runner.exec(5000L, "/system/bin/cmd", "package",
                    "resolve-activity", "--brief", "--user", "current",
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER", pkg);
            for (String line : result.output.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith(pkg + "/")
                        && trimmed.matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")) {
                    return trimmed;
                }
            }
        } catch (Throwable ignored) {
            // resolve-activity 失败时交由调用方返回 missing_component
        }
        return "";
    }

    JSONObject getShortcuts(String rawPkg) throws Exception {
        String pkg = rawPkg == null ? "" : rawPkg.trim();
        if (pkg.isEmpty()) {
            return Json.error("missing_package");
        }
        if (!pkg.matches("[A-Za-z0-9_.]+")) {
            return Json.error("invalid_package");
        }
        if (ProtectedPackages.isBlockedOrProtected(pkg)) {
            return blockedPackageError(pkg, "");
        }
        CoreExec.ExecResult er = execRunner.exec(5000L, "/system/bin/cmd", "shortcut",
                "get-shortcuts", "--user", "0", pkg);
        if (er.exit != 0 || er.output.contains("Unknown option")) {
            er = execRunner.exec(5000L, "/system/bin/cmd", "shortcut", "get-shortcuts", pkg);
        }
        JSONArray list = new JSONArray();
        if (er.exit == 0 && !er.output.isEmpty()) {
            for (String rawLine : er.output.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (!line.contains("ShortcutInfo")) continue;
                String id = extractField(line, "id=");
                if (id.isEmpty()) continue;
                String shortLabel = extractField(line, "shortLabel=");
                String longLabel = extractField(line, "longLabel=");
                String label = !shortLabel.isEmpty() ? shortLabel : longLabel;
                boolean disabled = line.contains("Disabled")
                        || (line.contains("flags=0x") && line.contains("DISABLED"));
                boolean blocked = PAYMENT_SHORTCUT_PATTERN.matcher(label + " " + id).find();
                JSONObject item = new JSONObject()
                        .put("id", id).put("label", label)
                        .put("enabled", !disabled).put("blocked", blocked);
                if (!shortLabel.isEmpty()) item.put("short_label", shortLabel);
                if (!longLabel.isEmpty()) item.put("long_label", longLabel);
                list.put(item);
            }
        }
        return Json.ok().put("package", pkg).put("count", list.length()).put("shortcuts", list);
    }

    private static String extractField(String line, String key) {
        int idx = line.indexOf(key);
        if (idx < 0) return "";
        int start = idx + key.length();
        int end = start;
        while (end < line.length()) {
            char c = line.charAt(end);
            if (c == ',' || c == '}' || c == '\n' || c == '\r') break;
            end++;
        }
        String val = line.substring(start, end).trim();
        return "null".equals(val) ? "" : val;
    }
}
