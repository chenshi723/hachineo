package ha.chi.neo;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * A11y 动作执行与截屏协作者：负责 tap / swipe / type / key / screenshot 与手势派发。
 * 所有入口先经 guardActionScreen 检查受保护应用与可见窗口，严守金融/系统/宿主自保护红线。
 */
final class A11yActionsHelper {
    private static final String SCREENSHOT_PROTECTED_PREFIX =
        Tr.t("当前界面属于支付、网银、动态口令、密码管理或系统授权受保护应用，已拒绝截屏：");

    private A11yActionsHelper() {}

    static JSONObject guardActionScreen(A11y s, String protMsg) throws Exception {
        A11yWindowPolicy.Decision d = A11yWindowPolicy.evaluate(A11yTreeHelper.captureSnapshot(s, false), false);
        if (!d.allowed()) {
            A11yTreeHelper.clearNodes();
            return fail(A11yWindowPolicy.formatBlockMessage(d, protMsg));
        }
        return null;
    }

    private static void safeRecycleBitmap(Bitmap b) {
        if (b != null && !b.isRecycled()) {
            try { b.recycle(); } catch (Throwable ignored) { /* Bitmap 已回收时静默忽略 */ }
        }
    }

    private static java.nio.file.Path trustedScreenshotBaseDir(Context c) {
        File base = c == null ? null : c.getCacheDir();
        if (base == null && c != null) base = c.getFilesDir();
        return base == null ? null : base.toPath();
    }

    static JSONObject tap(JSONObject a) throws Exception {
        A11y.touch();
        JSONObject blocked = guardActionScreen(A11y.self, Tr.t("当前界面属于支付、网银、动态口令、密码管理或系统授权受保护应用，已拒绝操作："));
        if (blocked != null) return blocked;
        boolean lng = a.optBoolean("long", false);
        if (a.has("node")) {
            String[] miss = new String[1];
            AccessibilityNodeInfo n = A11yTreeHelper.node(a.getInt("node"), miss);
            if (n == null) return fail(miss[0]);
            try {
                int act = lng ? AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK;
                // 文字本身不可点时，往上找第一个可点的父节点（列表项常见）
                if (A11y.performWithParents(n, p -> (lng ? p.isLongClickable() : p.isClickable()) && p.performAction(act))) {
                    return ok("action");
                }
                Rect b = new Rect();
                n.getBoundsInScreen(b);
                return gesture(b.centerX(), b.centerY(), b.centerX(), b.centerY(), lng ? 700 : 60)
                    ? ok("gesture") : fail(Tr.t("点不动"));
            } finally {
                A11y.safeRecycle(n);
            }
        }
        if (!a.has("x") || !a.has("y")) return fail(Tr.t("要给 node（screen_read 里的编号），或者 x、y 坐标"));
        int x = a.getInt("x"), y = a.getInt("y");
        return gesture(x, y, x, y, lng ? 700 : 60) ? ok("gesture") : fail(Tr.t("手势被系统取消了"));
    }

    static JSONObject swipe(JSONObject a) throws Exception {
        A11y.touch();
        JSONObject blocked = guardActionScreen(A11y.self, Tr.t("当前界面属于支付、网银、动态口令、密码管理或系统授权受保护应用，已拒绝操作："));
        if (blocked != null) return blocked;
        if (a.has("node")) {
            String[] miss = new String[1];
            AccessibilityNodeInfo n = A11yTreeHelper.node(a.getInt("node"), miss);
            if (n == null) return fail(miss[0]);
            try {
                boolean back = "backward".equals(a.optString("direction", "forward"));
                int act = back ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
                if (A11y.performWithParents(n, p -> p.isScrollable() && p.performAction(act))) return ok("scroll");
                return fail(Tr.t("这个元素和它的上层都不能滚动"));
            } finally {
                A11y.safeRecycle(n);
            }
        }
        int dur = Math.max(50, Math.min(a.optInt("duration_ms", 300), 5000));
        return gesture(a.getInt("x1"), a.getInt("y1"), a.getInt("x2"), a.getInt("y2"), dur)
            ? ok("gesture") : fail(Tr.t("手势被系统取消了"));
    }

    static JSONObject type(JSONObject a) throws Exception {
        A11y.touch();
        A11y s = A11y.self;
        JSONObject blocked = guardActionScreen(s, Tr.t("当前界面属于支付、网银、动态口令、密码管理或系统授权受保护应用，已拒绝操作："));
        if (blocked != null) return blocked;
        AccessibilityNodeInfo n = null, root = null;
        try {
            if (a.has("node")) {
                String[] miss = new String[1];
                n = A11yTreeHelper.node(a.getInt("node"), miss);
                if (n == null) return fail(miss[0]);
            } else {
                root = s.getRootInActiveWindow();
                if (root != null) n = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            }
            if (n == null || !n.isEditable()) {
                return fail(Tr.t("没找到输入框：给 node（screen_read 里带 edit 的编号），或先点一下输入框"));
            }
            String text = a.optString("text", "");
            if (a.optBoolean("append", false) && n.isPassword()) {
                return fail(Tr.t("密码框不读原有内容，不能追加：请给出完整内容，不带 append"));
            }
            if (a.optBoolean("append", false) && n.getText() != null) text = n.getText() + text;
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return fail(Tr.t("这个输入框不接受直接填字"));
            if (a.optBoolean("submit", false)) {
                // 回车 / 搜索：安卓 11+ 有 IME 动作
                if (Build.VERSION.SDK_INT >= 30) {
                    n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                }
            }
            return ok("set_text");
        } finally {
            if (n != root) A11y.safeRecycle(n);
            A11y.safeRecycle(root);
        }
    }

    static JSONObject key(JSONObject a) throws Exception {
        A11y.touch();
        String k = a.optString("key");
        int g;
        switch (k) {
            case "back": g = AccessibilityService.GLOBAL_ACTION_BACK; break;
            case "home": g = AccessibilityService.GLOBAL_ACTION_HOME; break;
            case "recents": g = AccessibilityService.GLOBAL_ACTION_RECENTS; break;
            case "notifications": g = AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quick_settings": g = AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "lock_screen": g = AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN; break;
            default: return fail(Tr.t("不认识的按键：") + k);
        }
        A11y s = A11y.self;
        if (s == null) return fail(A11yProtect.notEnabledMessage(EngineMeta.currentAppLabel()));
        if (!A11y.keyAllowedOnProtected(k)) {
            JSONObject blocked = guardActionScreen(s, Tr.t("当前界面属于支付、网银、动态口令、密码管理或系统授权受保护应用，已拒绝操作："));
            if (blocked != null) return blocked;
        }
        return s.performGlobalAction(g) ? ok(k) : fail(Tr.t("系统没执行"));
    }

    /** 截屏 → JPEG（长边缩到 1280，省 token）。绑定授权代次与窗口快照，交付前二次复核，超时迟到立即丢弃并 recycle()。 */
    static JSONObject screenshot(Context c) throws Exception {
        A11y.touch();
        if (Build.VERSION.SDK_INT < 30) return fail(Tr.t("截屏要安卓 11 以上"));
        A11y s = A11y.self;
        A11yWindowPolicy.ScreenSnapshot preSnap = A11yTreeHelper.captureSnapshot(s, true);
        A11yWindowPolicy.Decision preDec = A11yWindowPolicy.evaluate(preSnap, true);
        if (!preDec.allowed()) {
            A11yTreeHelper.clearNodes();
            return fail(A11yWindowPolicy.formatBlockMessage(preDec, SCREENSHOT_PROTECTED_PREFIX));
        }
        A11yWindowPolicy.ScreenshotDeliveryGate<Bitmap> gate =
            new A11yWindowPolicy.ScreenshotDeliveryGate<>(A11yActionsHelper::safeRecycleBitmap);
        s.takeScreenshot(Display.DEFAULT_DISPLAY, c.getMainExecutor(), new AccessibilityService.TakeScreenshotCallback() {
            @Override public void onSuccess(AccessibilityService.ScreenshotResult r) {
                HardwareBuffer hb = r.getHardwareBuffer();
                Bitmap hw = null;
                Bitmap copy = null;
                try {
                    if (gate.isClosed()) return;
                    hw = Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                    if (hw == null) {
                        gate.fail(Tr.t("截屏失败"));
                        return;
                    }
                    copy = hw.copy(Bitmap.Config.ARGB_8888, false);
                    if (copy == null) {
                        gate.fail(Tr.t("截屏失败"));
                        return;
                    }
                    if (gate.complete(copy)) copy = null;
                } catch (Throwable t) {
                    gate.fail(t.toString());
                } finally {
                    safeRecycleBitmap(copy);
                    safeRecycleBitmap(hw);
                    if (hb != null) hb.close();
                }
            }
            @Override public void onFailure(int code) {
                gate.fail(code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
                    ? Tr.t("截得太快了，隔一秒再截")
                    : Tr.t("系统拒绝截屏，错误码 ") + code);
            }
        });
        A11yWindowPolicy.ScreenshotDeliveryGate.Outcome<Bitmap> out = gate.awaitAndTake(5_000L);
        if (out.timedOut()) return fail(Tr.t("截屏超时"));
        Bitmap orig = out.value();
        if (orig == null) return fail(out.error() != null ? out.error() : Tr.t("截屏失败"));
        Bitmap scaled = null;
        int w, hh, sw, sh;
        byte[] jpg;
        try {
            // 异步截屏结果交付前二次复核：授权代次、无障碍连通性、工具开关、密码框与窗口身份须全部一致
            A11yWindowPolicy.ScreenSnapshot postSnap = A11yTreeHelper.captureSnapshot(s, true);
            boolean stillAuth = (A11y.self == s)
                && (postSnap.authEpoch() == preSnap.authEpoch())
                && (DeviceTools.revocationEpoch() == preSnap.authEpoch())
                && (c == null || DeviceTools.screenReady(c, "screenshot"));
            A11yWindowPolicy.Decision postDec =
                A11yWindowPolicy.evaluateContinuation(preSnap, postSnap, true, true, stillAuth);
            if (!postDec.allowed()) {
                A11yTreeHelper.clearNodes();
                return fail(A11yWindowPolicy.formatBlockMessage(postDec, SCREENSHOT_PROTECTED_PREFIX));
            }
            w = orig.getWidth();
            hh = orig.getHeight();
            int max = Math.max(w, hh);
            Bitmap b = orig;
            if (max > 1280) {
                float k = 1280f / max;
                scaled = Bitmap.createScaledBitmap(orig, Math.round(w * k), Math.round(hh * k), true);
                b = scaled;
            }
            sw = b.getWidth();
            sh = b.getHeight();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, 80, bo);
            jpg = bo.toByteArray();
        } finally {
            if (scaled != null && scaled != orig) safeRecycleBitmap(scaled);
            safeRecycleBitmap(orig);
        }
        java.nio.file.Path saved = A11yWindowPolicy.ScreenCacheStore.saveAndRotate(
            trustedScreenshotBaseDir(c), A11yWindowPolicy.ScreenCacheStore.DEFAULT_SUBDIR, jpg, 20);
        return ok("screenshot").put("path", saved.toString()).put("size", w + "x" + hh)
            .put("scaled", sw + "x" + sh)
            .put("jpeg", Base64.encodeToString(jpg, Base64.NO_WRAP));
    }

    private static boolean gesture(int x1, int y1, int x2, int y2, long ms) throws InterruptedException {
        Path p = new Path();
        p.moveTo(x1, y1);
        if (x1 != x2 || y1 != y2) p.lineTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder()
            .addStroke(new GestureDescription.StrokeDescription(p, 0, ms)).build();
        CountDownLatch done = new CountDownLatch(1);
        boolean[] okk = {false};
        new Handler(Looper.getMainLooper()).post(() -> {
            boolean sent = A11y.self != null && A11y.self.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
                @Override public void onCompleted(GestureDescription d) { okk[0] = true; done.countDown(); }
                @Override public void onCancelled(GestureDescription d) { done.countDown(); }
            }, null);
            if (!sent) done.countDown();
        });
        done.await(ms + 3000, TimeUnit.MILLISECONDS);
        return okk[0];
    }

    static JSONObject ok(String via) throws Exception { return new JSONObject().put("ok", true).put("via", via); }
    static JSONObject fail(String m) throws Exception { return new JSONObject().put("ok", false).put("message", m); }
}
