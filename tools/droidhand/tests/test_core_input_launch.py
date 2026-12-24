"""R-136 CoreInput, CoreLaunch & CoreExec isolation, display=0 semantics, and launch verification tests."""

from __future__ import annotations

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import support


_ANDROID_SHIMS: dict[str, str] = {
    "shim/android/net/Uri.java": r"""package android.net;
public class Uri {
    private final String raw;
    private final String scheme;
    private final String authority;
    private final String host;
    private Uri(String raw, String scheme, String authority, String host) {
        this.raw = raw; this.scheme = scheme; this.authority = authority; this.host = host;
    }
    public static Uri parse(String s) {
        if (s == null) return new Uri("", null, null, null);
        int colon = s.indexOf(':');
        String scheme = colon > 0 ? s.substring(0, colon) : null;
        String auth = null, host = null;
        if (colon > 0 && s.startsWith("://", colon)) {
            int start = colon + 3;
            int end = s.indexOf('/', start);
            if (end < 0) end = s.length();
            auth = s.substring(start, end);
            int at = auth.lastIndexOf('@');
            String h = at >= 0 ? auth.substring(at + 1) : auth;
            int port = h.indexOf(':');
            host = port >= 0 ? h.substring(0, port) : h;
        }
        return new Uri(s, scheme, auth, host);
    }
    public String getScheme() { return scheme; }
    public String getAuthority() { return authority; }
    public String getHost() { return host; }
    public String toString() { return raw; }
}
""",
    "shim/android/content/ComponentName.java": r"""package android.content;
public class ComponentName {
    private final String pkg;
    private final String cls;
    public ComponentName(String pkg, String cls) { this.pkg = pkg; this.cls = cls; }
    public static ComponentName unflattenFromString(String str) {
        if (str == null) return null;
        int sep = str.indexOf('/');
        if (sep <= 0 || sep + 1 >= str.length()) return null;
        String p = str.substring(0, sep);
        String c = str.substring(sep + 1);
        if (c.startsWith(".")) c = p + c;
        return new ComponentName(p, c);
    }
    public String getPackageName() { return pkg; }
    public String getClassName() { return cls; }
}
""",
    "shim/android/content/Intent.java": r"""package android.content;
import android.net.Uri;
import java.util.LinkedHashMap;
import java.util.Map;
public class Intent {
    public static final String ACTION_MAIN = "android.intent.action.MAIN";
    public static final String ACTION_VIEW = "android.intent.action.VIEW";
    public static final String CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER";
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;
    public static final int FLAG_ACTIVITY_MULTIPLE_TASK = 0x08000000;
    public static final int FLAG_GRANT_READ_URI_PERMISSION = 0x00000001;
    public static final int FLAG_GRANT_WRITE_URI_PERMISSION = 0x00000002;
    public static final int FLAG_GRANT_PERSISTABLE_URI_PERMISSION = 0x00000040;
    public static final int FLAG_GRANT_PREFIX_URI_PERMISSION = 0x00000080;
    private String action, type, pkg;
    private Uri data;
    private ComponentName component;
    private int flags = FLAG_GRANT_READ_URI_PERMISSION;
    private Intent selector;
    private final Map<String, Object> extras = new LinkedHashMap<>();
    public Intent() { this.selector = new Intent("marker"); }
    public Intent(String action) { this.action = action; this.selector = null; this.flags = 0; }
    public Intent setAction(String a) { this.action = a; return this; }
    public String getAction() { return action; }
    public Intent addCategory(String c) { return this; }
    public Intent setData(Uri u) { this.data = u; this.type = null; return this; }
    public Intent setType(String t) { this.type = t; this.data = null; return this; }
    public Intent setDataAndType(Uri u, String t) { this.data = u; this.type = t; return this; }
    public String getDataString() { return data == null ? null : data.toString(); }
    public String getType() { return type; }
    public Intent setComponent(ComponentName cn) { this.component = cn; return this; }
    public ComponentName getComponent() { return component; }
    public Intent setPackage(String p) { this.pkg = p; return this; }
    public String getPackage() { return pkg; }
    public Intent setFlags(int f) { this.flags = f | FLAG_GRANT_READ_URI_PERMISSION; return this; }
    public int getFlags() { return flags; }
    public void removeFlags(int f) { this.flags &= ~f; }
    public void setSelector(Intent s) { this.selector = s; }
    public Intent getSelector() { return selector; }
    public Intent putExtra(String k, boolean v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, int v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, long v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, double v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, String v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, java.io.Serializable v) { extras.put(k, v); return this; }
    public String getStringExtra(String k) { Object v = extras.get(k); return v instanceof String ? (String) v : null; }
    public int getIntExtra(String k, int d) { Object v = extras.get(k); return v instanceof Integer ? (Integer) v : d; }
}
""",
    "shim/android/view/KeyEvent.java": r"""package android.view;
public class KeyEvent extends InputEvent {
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int KEYCODE_DPAD_UP = 19;
    public static final int KEYCODE_DPAD_DOWN = 20;
    public static final int KEYCODE_DPAD_LEFT = 21;
    public static final int KEYCODE_DPAD_RIGHT = 22;
    public static final int KEYCODE_A = 29;
    public static final int KEYCODE_SPACE = 62;
    public static final int KEYCODE_MOVE_HOME = 122;
    public static final int KEYCODE_MOVE_END = 123;
    public static final int META_ALT_ON = 2;
    public static final int META_ALT_LEFT_ON = 16;
    public static final int META_SHIFT_ON = 1;
    public static final int META_SHIFT_LEFT_ON = 64;
    public static final int META_CTRL_ON = 4096;
    public static final int META_CTRL_LEFT_ON = 8192;
    public KeyEvent(long dt, long et, int act, int code, int rep, int meta, int dev, int scan, int flags, int src) {}
    public int getAction() { return 0; }
    public int getKeyCode() { return 0; }
    public int getRepeatCount() { return 0; }
    public int getMetaState() { return 0; }
    public int getFlags() { return 0; }
    public static int keyCodeFromString(String s) {
        if ("KEYCODE_F1".equals(s)) return 131;
        return 0;
    }
}
""",
    "shim/android/view/InputEvent.java": r"""package android.view;
public abstract class InputEvent {}
""",
}

_CORE_INPUT_LAUNCH_PROBE_JAVA = r"""package com.local.droidhand;

import android.content.Context;
import android.content.Intent;
import android.view.KeyEvent;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class CoreInputLaunchProbe {
    private static void eq(Object a, Object b, String m) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(m + ": " + a + " != " + b);
        }
    }

    private static void check(boolean cond, String m) {
        if (!cond) {
            throw new AssertionError(m);
        }
    }

    private static SlotRegistry makeRegistryWithSlot(int id, int w, int h) {
        SlotRegistry reg = new SlotRegistry(3);
        SlotRegistry.DisplaySlot slot = new SlotRegistry.DisplaySlot(w, h, 280, false);
        slot.displayId = id;
        reg.registerSlot(slot);
        return reg;
    }

    private static final class RecordingInputBackend implements CoreInput.Backend {
        boolean succeed = true;
        long sleepMs = 0L;
        final List<String> calls = new ArrayList<>();
        final AtomicInteger active = new AtomicInteger(0);
        final AtomicInteger maxConcurrent = new AtomicInteger(0);

        private boolean record(String entry) {
            int cur = active.incrementAndGet();
            synchronized (maxConcurrent) {
                if (cur > maxConcurrent.get()) {
                    maxConcurrent.set(cur);
                }
            }
            try {
                if (sleepMs > 0L) {
                    Thread.sleep(sleepMs);
                }
                synchronized (calls) {
                    calls.add(entry);
                }
                return succeed;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } finally {
                active.decrementAndGet();
            }
        }

        @Override public boolean tap(Context c, int d, float x, float y, SlotRegistry.ErrorReporter e) {
            return record("tap:" + d + ":" + (int) x + "," + (int) y);
        }
        @Override public boolean longpress(Context c, int d, float x, float y, int dur, SlotRegistry.ErrorReporter e) {
            return record("longpress:" + d + ":" + dur);
        }
        @Override public boolean swipe(Context c, int d, float x1, float y1, float x2, float y2, int dur,
                                       float curve, boolean hasCtrl, float cx, float cy, SlotRegistry.ErrorReporter e) {
            return record("swipe:" + d + ":" + dur);
        }
        @Override public boolean drag(Context c, int d, float x1, float y1, float x2, float y2,
                                      int hold, int dwell, int dur, SlotRegistry.ErrorReporter e) {
            return record("drag:" + d + ":" + hold + "," + dwell + "," + dur);
        }
        @Override public boolean pinch(Context c, int d, float cx, float cy, float sd, float ed,
                                       float angle, int dur, SlotRegistry.ErrorReporter e) {
            return record("pinch:" + d + ":" + (int) sd + "->" + (int) ed);
        }
        @Override public boolean key(Context c, int d, int code, int meta, SlotRegistry.ErrorReporter e) {
            return record("key:" + d + ":" + code + ":" + meta);
        }
        @Override public boolean text(Context c, int d, String text, SlotRegistry.ErrorReporter e) {
            return record("text:" + d + ":" + text);
        }
    }

    public static void main(String[] args) throws Exception {
        verifyLaunchDisplayThreeStates();
        verifyLaunchPackageAndStartActivityContracts();
        verifyLaunchAmFallbackAndShortcuts();
        verifyInputDisplayZeroSemanticsAndGestures();
        verifyInputKeyTextFallbacksAndSerialLock();
        System.out.println("INPUT_LAUNCH_OK");
    }

    private static void verifyLaunchDisplayThreeStates() {
        // State 1: confirmed on target display #7 (even if Display #0 also mentions package)
        String onTarget = "Display #0 (activities from top to bottom):\n"
                + "  mResumedActivity: ActivityRecord{abc u0 com.demo.app/.Old}\n"
                + "Display #7 (activities from top to bottom):\n"
                + "  * Hist #0: ActivityRecord{def u0 com.demo.app/.Main t99}\n";
        eq(CoreLaunch.parseLaunchedDisplayDump(onTarget, "com.demo.app", 7), 7, "confirmed on target");

        // State 2: confirmed bounced to Display #0 (resumed on 0, absent on 7)
        String bounced = "Display #0 (activities from top to bottom):\n"
                + "  topResumedActivity=ActivityRecord{abc u0 com.demo.app/.Main t1}\n"
                + "Display #7 (activities from top to bottom):\n"
                + "  * Hist #0: ActivityRecord{xyz u0 com.other.app/.Home t2}\n";
        eq(CoreLaunch.parseLaunchedDisplayDump(bounced, "com.demo.app", 7), 0, "confirmed bounced to 0");

        // State 3: indeterminate (only non-resumed ActivityRecord on 0, or missing, or empty)
        String nonResumedZero = "Display #0 (activities from top to bottom):\n"
                + "  * Hist #1: ActivityRecord{abc u0 com.demo.app/.Main t1}\n"
                + "Display #7 (activities from top to bottom):\n";
        eq(CoreLaunch.parseLaunchedDisplayDump(nonResumedZero, "com.demo.app", 7), -1, "non-resumed on 0 is indeterminate");
        eq(CoreLaunch.parseLaunchedDisplayDump("", "com.demo.app", 7), -1, "empty dump indeterminate");
        eq(CoreLaunch.parseLaunchedDisplayDump(bounced, "com.demo.app", 0), -1, "expectedDisplay 0 indeterminate");

        // verifyLaunchedDisplay with failed dumpsys returns -1 (never false-positive bounce)
        int failedDump = CoreLaunch.verifyLaunchedDisplay(
                "com.demo.app", 7, (timeout, argv) -> new CoreExec.ExecResult(1, "error"), 0L);
        eq(failedDump, -1, "failed dumpsys indeterminate");
    }

    private static void verifyLaunchPackageAndStartActivityContracts() throws Exception {
        SlotRegistry reg = makeRegistryWithSlot(7, 720, 1560);
        final int[] verifyState = new int[]{7};
        final List<Intent> capturedIntents = new ArrayList<>();
        final List<Integer> capturedDisplays = new ArrayList<>();
        final AtomicInteger verifyCalls = new AtomicInteger(0);

        CoreLaunch.Backend fakeBackend = new CoreLaunch.Backend() {
            @Override
            public CoreLaunch.LaunchResult launch(Context ctx, Intent intent, int targetDisplayId,
                                                  String comp, boolean mult, SlotRegistry.ErrorReporter err) {
                capturedIntents.add(intent);
                capturedDisplays.add(targetDisplayId);
                return new CoreLaunch.LaunchResult(true, "iam_reflection", 0, "START_CODE=0");
            }

            @Override
            public int verifyLaunchedDisplay(String targetPkg, int expectedDisplayId) {
                verifyCalls.incrementAndGet();
                return verifyState[0];
            }

            @Override
            public String resolveComponent(String pkg) {
                return "com.demo.app".equals(pkg) ? "com.demo.app/.Main" : "";
            }
        };

        CoreLaunch launcher = new CoreLaunch(fakeBackend, (t, argv) -> new CoreExec.ExecResult(0, ""));

        // launchPackage: target confirmed -> ok
        JSONObject okTarget = launcher.launchPackage(null, reg, 7, "", "com.demo.app", false, t -> { });
        check(okTarget.optBoolean("ok", false), "target confirmed ok");
        eq(okTarget.optInt("display_id", -1), 7, "target display 7");
        eq(verifyCalls.get(), 1, "launchPackage verifies display");

        // launchPackage: confirmed bounced to display 0 -> launched_on_wrong_display
        verifyState[0] = 0;
        JSONObject bounced = launcher.launchPackage(null, reg, 7, "com.demo.app/.Main", "", true, t -> { });
        check(!bounced.optBoolean("ok", true), "bounced not ok");
        eq(bounced.optString("error", ""), "launched_on_wrong_display", "bounced error code");
        eq(bounced.optInt("actual_display_id", -1), 0, "actual display 0");

        // launchPackage: indeterminate (-1) -> ok (no false-positive failure)
        verifyState[0] = -1;
        JSONObject indet = launcher.launchPackage(null, reg, 7, "com.demo.app/.Main", "", false, t -> { });
        check(indet.optBoolean("ok", false), "indeterminate succeeds without false positive");

        // launchPackage: protected package blocked before launch
        JSONObject blockedPkg = launcher.launchPackage(null, reg, 7, "", "com.eg.android.AlipayGphone", false, t -> { });
        eq(blockedPkg.optString("error", ""), "protected_package_blocked", "protected package blocked");

        // startActivityEndpoint: explicit display=0 allowed even without slot 0, does NOT call verifyLaunchedDisplay
        int verifyBefore = verifyCalls.get();
        capturedIntents.clear();
        capturedDisplays.clear();
        JSONObject extras = new JSONObject().put("extras", new JSONObject().put("k", "v").put("n", 3));
        JSONObject sa0 = launcher.startActivityEndpoint(
                null, new SlotRegistry(3), 0, "https://example.org/item", "", "", "com.demo.app", "",
                false, extras, t -> { });
        check(sa0.optBoolean("ok", false), "startActivity display=0 ok");
        eq(sa0.optInt("display_id", -1), 0, "startActivity display_id 0");
        eq(verifyCalls.get(), verifyBefore, "startActivity does not run launchPackage bounce check");
        eq(capturedDisplays.get(0), 0, "launched on display 0");
        Intent built = capturedIntents.get(0);
        check(built.getSelector() == null, "intent selector cleared");
        check((built.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0, "grant flags stripped");
        eq(built.getStringExtra("k"), "v", "extra string preserved");
        eq(built.getIntExtra("n", 0), 3, "extra int preserved");

        // startActivityEndpoint security rejections
        for (String badUri : new String[]{
                "file:///etc/hosts", "intent:#Intent;end", "android-app://com.x",
                "content://evil@com.local.droidhand.fileprovider/shared/a"}) {
            JSONObject r = launcher.startActivityEndpoint(
                    null, reg, 7, badUri, "", "", "", "", false, null, t -> { });
            eq(r.optString("error", ""), "uri_scheme_forbidden", "forbidden uri: " + badUri);
        }
        JSONObject badCall = launcher.startActivityEndpoint(
                null, reg, 7, "", "android.intent.action.CALL", "", "", "", false, null, t -> { });
        eq(badCall.optString("error", ""), "action_forbidden", "CALL action forbidden");

        JSONObject badSlot = launcher.startActivityEndpoint(
                null, reg, 99, "https://example.org", "", "", "", "", false, null, t -> { });
        eq(badSlot.optString("error", ""), "display_not_found", "missing virtual display rejected");
    }

    private static void verifyLaunchAmFallbackAndShortcuts() throws Exception {
        final List<String> amCmd = new ArrayList<>();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        CoreLaunch.LaunchResult lr = CoreLaunch.launchIntentWithFallback(
                null, intent, 9, "com.demo.app/.Main", true,
                (timeout, argv) -> {
                    amCmd.addAll(Arrays.asList(argv));
                    return new CoreExec.ExecResult(0, "Starting: Intent");
                },
                t -> { });
        check(lr.ok && "am_start".equals(lr.method), "am_start fallback succeeded");
        check(amCmd.contains("/system/bin/am") && amCmd.contains("--display")
                && amCmd.contains("9") && amCmd.contains("0x18000000"), "am_start args: " + amCmd);

        // Shortcuts retries without --user 0 on Unknown option and flags payment shortcuts
        final AtomicInteger calls = new AtomicInteger(0);
        CoreLaunch scLauncher = new CoreLaunch(null, (timeout, argv) -> {
            if (calls.incrementAndGet() == 1) {
                return new CoreExec.ExecResult(1, "Unknown option: --user");
            }
            String out = "ShortcutInfo {id=scan_pay, shortLabel=扫一扫付款}\n"
                    + "ShortcutInfo {id=orders, shortLabel=我的订单}\n";
            return new CoreExec.ExecResult(0, out);
        });
        JSONObject sc = scLauncher.getShortcuts("com.demo.shop");
        eq(calls.get(), 2, "shortcuts fallback invoked");
        eq(sc.optInt("count", -1), 2, "2 shortcuts parsed");
        JSONArray arr = sc.optJSONArray("shortcuts");
        check(arr.optJSONObject(0).optBoolean("blocked", false), "payment shortcut flagged blocked");
        check(!arr.optJSONObject(1).optBoolean("blocked", true), "normal shortcut not blocked");
    }

    private static void verifyInputDisplayZeroSemanticsAndGestures() throws Exception {
        RecordingInputBackend backend = new RecordingInputBackend();
        CoreInput input = new CoreInput(backend, (t, argv) -> new CoreExec.ExecResult(0, ""));

        // Empty registry: explicit display=0 allowed ONLY for key & text, NEVER for pointer gestures
        SlotRegistry empty = new SlotRegistry(3);
        CoreInput.InputParams keyZero = new CoreInput.InputParams();
        keyZero.requestedDisplay = 0; keyZero.action = "key"; keyZero.keySpec = "enter";
        JSONObject k0 = input.inject(null, empty, keyZero, t -> { });
        check(k0.optBoolean("ok", false) && k0.optInt("display_id", -1) == 0, "key display=0 allowed on empty slots");

        CoreInput.InputParams textZero = new CoreInput.InputParams();
        textZero.requestedDisplay = 0; textZero.action = "text"; textZero.text = "hello";
        JSONObject t0 = input.inject(null, empty, textZero, t -> { });
        check(t0.optBoolean("ok", false) && t0.optInt("display_id", -1) == 0
                && "key_character_map".equals(t0.optString("method", "")), "text display=0 allowed on empty slots");

        for (String gesture : new String[]{"tap", "longpress", "swipe", "drag", "pinch"}) {
            CoreInput.InputParams gp = new CoreInput.InputParams();
            gp.requestedDisplay = 0; gp.action = gesture;
            gp.x = 10; gp.y = 10; gp.x1 = 10; gp.y1 = 10; gp.x2 = 20; gp.y2 = 20; gp.cx = 50; gp.cy = 50;
            JSONObject gr = input.inject(null, empty, gp, t -> { });
            eq(gr.optString("error", ""), "display_not_found", "gesture display=0 must not target primary: " + gesture);
        }

        // With virtual slot 11: explicit display=0 for tap resolves to primary virtual slot 11 (NOT 0!)
        SlotRegistry reg = makeRegistryWithSlot(11, 720, 1560);
        CoreInput.InputParams tapZero = new CoreInput.InputParams();
        tapZero.requestedDisplay = 0; tapZero.action = "tap"; tapZero.x = 100; tapZero.y = 200;
        JSONObject tz = input.inject(null, reg, tapZero, t -> { });
        check(tz.optBoolean("ok", false), "tap resolved to virtual slot");
        eq(tz.optInt("display_id", -1), 11, "tap with display=0 targets virtual slot 11, not display 0");

        // Out-of-bounds tap rejected
        CoreInput.InputParams badTap = new CoreInput.InputParams();
        badTap.requestedDisplay = 11; badTap.action = "tap"; badTap.x = 720; badTap.y = 100;
        eq(input.inject(null, reg, badTap, t -> { }).optString("error", ""), "invalid_coordinates", "x==width rejected");

        // Pinch scale calculation
        CoreInput.InputParams pinch = new CoreInput.InputParams();
        pinch.requestedDisplay = 11; pinch.action = "pinch"; pinch.cx = 360; pinch.cy = 780; pinch.scale = 2.5f;
        check(input.inject(null, reg, pinch, t -> { }).optBoolean("ok", false), "pinch ok");
        check(backend.calls.contains("pinch:11:100->250"), "pinch distance derived from scale");
    }

    private static void verifyInputKeyTextFallbacksAndSerialLock() throws Exception {
        // KeySpec parsing
        int[] ctrlA = CoreInput.parseKeySpec("ctrl+a", 0);
        eq(ctrlA[0], KeyEvent.KEYCODE_A, "ctrl+a keycode");
        check((ctrlA[1] & KeyEvent.META_CTRL_ON) != 0, "ctrl+a meta");
        eq(CoreInput.parseKeySpec("f1", 0)[0], 131, "KEYCODE_F1 fallback");
        boolean zeroKeyThrew = false;
        try { CoreInput.keyCode("0"); } catch (VsCore.InvalidParameterException e) { zeroKeyThrew = true; }
        check(zeroKeyThrew, "keycode 0 throws InvalidParameterException");

        // Fallback rules when InputInjector returns false
        RecordingInputBackend failBackend = new RecordingInputBackend();
        failBackend.succeed = false;
        final List<List<String>> cliCalls = new ArrayList<>();
        CoreInput fallbackInput = new CoreInput(failBackend, (t, argv) -> {
            cliCalls.add(Arrays.asList(argv));
            return new CoreExec.ExecResult(0, "");
        });
        SlotRegistry reg = makeRegistryWithSlot(12, 720, 1560);

        // Plain key falls back to /system/bin/input -d 12 keyevent 66
        CoreInput.InputParams kp = new CoreInput.InputParams();
        kp.requestedDisplay = 12; kp.action = "key"; kp.keySpec = "enter";
        JSONObject kr = fallbackInput.inject(null, reg, kp, t -> { });
        check(kr.optBoolean("ok", false) && "input_cli".equals(kr.optString("method", "")), "plain key CLI fallback");
        eq(cliCalls.get(0), Arrays.asList("/system/bin/input", "-d", "12", "keyevent", "66"), "keyevent args");

        // Meta key does NOT fall back to CLI
        CoreInput.InputParams metaKp = new CoreInput.InputParams();
        metaKp.requestedDisplay = 12; metaKp.action = "key"; metaKp.keySpec = "ctrl+a";
        JSONObject mkr = fallbackInput.inject(null, reg, metaKp, t -> { });
        check(!mkr.optBoolean("ok", true)
                && "input_manager_meta_key_unavailable".equals(mkr.optString("output", "")), "meta key no CLI fallback");

        // ASCII text falls back to CLI with space->%s; non-ASCII returns text_requires_accessibility
        CoreInput.InputParams asciiP = new CoreInput.InputParams();
        asciiP.requestedDisplay = 12; asciiP.action = "text"; asciiP.text = "hi there";
        check(fallbackInput.inject(null, reg, asciiP, t -> { }).optBoolean("ok", false), "ascii fallback ok");
        eq(cliCalls.get(1), Arrays.asList("/system/bin/input", "-d", "12", "text", "hi%sthere"), "text space escape");

        CoreInput.InputParams uniP = new CoreInput.InputParams();
        uniP.requestedDisplay = 12; uniP.action = "text"; uniP.text = "中文";
        eq(fallbackInput.inject(null, reg, uniP, t -> { }).optString("error", ""), "text_requires_accessibility", "non-ascii refused");

        // drag/pinch unavailable without CLI fallback
        CoreInput.InputParams dragP = new CoreInput.InputParams();
        dragP.requestedDisplay = 12; dragP.action = "drag"; dragP.x1 = 10; dragP.y1 = 10; dragP.x2 = 50; dragP.y2 = 50;
        eq(fallbackInput.inject(null, reg, dragP, t -> { }).optString("output", ""), "input_manager_drag_unavailable", "drag no CLI fallback");

        // INPUT_LOCK serializes concurrent injections
        RecordingInputBackend slowBackend = new RecordingInputBackend();
        slowBackend.sleepMs = 25L;
        final CoreInput serialInput = new CoreInput(slowBackend, (t, argv) -> new CoreExec.ExecResult(0, ""));
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            new Thread(() -> {
                try {
                    start.await();
                    CoreInput.InputParams p = new CoreInput.InputParams();
                    p.requestedDisplay = 12; p.action = "tap"; p.x = 10 + idx; p.y = 20;
                    serialInput.inject(null, reg, p, t -> { });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        check(done.await(5L, TimeUnit.SECONDS), "concurrent taps completed");
        eq(slowBackend.maxConcurrent.get(), 1, "INPUT_LOCK strictly serializes input injections");
    }
}
"""


class CoreInputAndLaunchTests(unittest.TestCase):
    def test_reflection_and_state_isolation_contracts(self):
        vs_src = (support.JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        input_src = (support.JAVA_DIR / "CoreInput.java").read_text(encoding="utf-8")
        launch_src = (support.JAVA_DIR / "CoreLaunch.java").read_text(encoding="utf-8")
        exec_src = (support.JAVA_DIR / "CoreExec.java").read_text(encoding="utf-8")

        # VsCore no longer mixes input/launch reflection with core lifecycle state
        for moved in (
            "class InputInjector",
            "INPUT_LOCK",
            "invokeStartActivityAsUser",
            "verifyLaunchedDisplay",
            "DISPLAY_HEADER_PATTERN",
            "GRANT_FLAGS_MASK",
        ):
            self.assertNotIn(moved, vs_src, moved)
        self.assertIn("coreInput.inject(", vs_src)
        self.assertIn("coreLaunch.launchPackage(", vs_src)
        self.assertIn("coreLaunch.startActivityEndpoint(", vs_src)
        self.assertIn("coreLaunch.getShortcuts(", vs_src)

        # Extracted modules never call System.exit or reference App services / mutate SLOTS directly
        for name, src in (("CoreInput", input_src), ("CoreLaunch", launch_src), ("CoreExec", exec_src)):
            clean = support.strip_java_comments(src)
            self.assertNotIn("System.exit(", clean, name)
            self.assertNotIn("HttpServer", clean, name)
            self.assertNotIn("DroidAccessibilityService", clean, name)
            self.assertNotIn("SLOTS_LOCK", clean, name)
            self.assertNotIn("detachAndRelease", clean, name)

        # CoreInput preserves system version reflection order & explicit display=0 guard
        self.assertIn('"android.hardware.input.InputManagerGlobal"', input_src)
        self.assertIn('"android.hardware.input.InputManager"', input_src)
        self.assertIn('InputEvent.class.getMethod("setDisplayId", int.class)', input_src)
        self.assertIn('boolean allowDisplayZero = "key".equals(action) || "text".equals(action);', input_src)

        # CoreLaunch preserves IActivityManager reflection fallback order
        self.assertIn('"android.app.ActivityManager"', launch_src)
        self.assertIn('"android.app.ActivityManagerNative"', launch_src)
        self.assertIn('"startActivityAsUserWithFeature"', launch_src)
        self.assertIn('"startActivityAsUser"', launch_src)

    def test_core_input_and_launch_jvm_runtime_contracts(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not (javac and java):
            self.skipTest("javac/java not available")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            for rel, code in _ANDROID_SHIMS.items():
                dest = base / rel
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_text(code, encoding="utf-8")
            run_cp, has_android = support.compile_jvm_probe(
                base, "CoreInputLaunchProbe", _CORE_INPUT_LAUNCH_PROBE_JAVA, javac=javac,
            )
            if not has_android:
                self.skipTest("android.jar not available for full CoreInputLaunch JVM probe")
            res = subprocess.run(
                [java, "-cp", run_cp, "com.local.droidhand.CoreInputLaunchProbe"],
                capture_output=True, text=True, timeout=30, check=False,
            )
            self.assertEqual(res.returncode, 0, f"stdout={res.stdout}\nstderr={res.stderr}")
            self.assertIn("INPUT_LAUNCH_OK", res.stdout)


if __name__ == "__main__":
    unittest.main()
