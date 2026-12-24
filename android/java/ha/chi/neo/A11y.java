package ha.chi.neo;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.json.JSONObject;

/**
 * 无障碍服务：给设备工具里的「读屏 / 点按 / 输入 / 滑动 / 截屏」用。默认关。
 *
 * 省电：耗电来自系统不停往服务里推界面事件。这里只订窗口切换一类事件，事件本身也不处理；
 * 「用时自动开」模式下平时整个服务是关的 —— 工具要用时由 DeviceTools 写系统设置打开
 * （Shizuku 激活时顺手拿到的 WRITE_SECURE_SETTINGS），空闲 N 分钟后 disableSelf() 自己关掉。
 *
 * 节点编号与动作执行分别委托给 A11yTreeHelper 与 A11yActionsHelper，本类保留服务生命周期、
 * 受保护应用拦截、系统开关与 settle 静默等待入口。
 */
public class A11y extends AccessibilityService {
    static final String TAG = EngineMeta.currentAppLabel();
    static volatile A11y self;

    static final Set<String> LEGACY_HOST_AND_SYSTEM_PACKAGES = new HashSet<>(Arrays.asList(
        "ha.chi.mia", "cc.codroid", "cc.fork.v4", "com.android.systemui", "com.local.droidhand"
    ));

    static boolean isProtectedPackage(String pkg) { return A11yProtect.isSensitiveAppPackage(pkg); }
    static String firstProtectedPackage(Iterable<String> pkgs) { return A11yProtect.firstSensitiveAppPackage(pkgs); }

    static boolean isProtectedHostOrAutomationPackage(String pkg, String currentCallerPkg) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String p = pkg.trim();
        if (currentCallerPkg != null && !currentCallerPkg.trim().isEmpty() && p.equals(currentCallerPkg.trim())) return true;
        return A11yProtect.isProtectedFromAutomation(p) || LEGACY_HOST_AND_SYSTEM_PACKAGES.contains(p);
    }

    static String firstProtectedForAutomation(Iterable<String> pkgs, String currentCallerPkg) {
        if (pkgs == null) return null;
        for (String pkg : pkgs) if (isProtectedHostOrAutomationPackage(pkg, currentCallerPkg)) return pkg;
        return null;
    }

    static String selfPackageName(A11y s) {
        try { return s == null ? null : s.getPackageName(); } catch (Throwable ignored) { return null; }
    }

    private static void revokeAndClear(String reason) {
        DeviceTools.revokeAllLeases(reason);
        A11yTreeHelper.clearNodes();
    }

    static boolean hasAnyPackage(Iterable<String> pkgs) {
        if (pkgs == null) return false;
        for (String pkg : pkgs) {
            if (pkg != null && !pkg.trim().isEmpty()) return true;
        }
        return false;
    }

    static boolean keyAllowedOnProtected(String key) {
        return "back".equals(key) || "home".equals(key) || "recents".equals(key);
    }

    static boolean shouldRecycleOnSdk(int sdkInt) {
        return sdkInt < 33;
    }

    static void safeRecycle(AccessibilityNodeInfo n) {
        if (n != null && shouldRecycleOnSdk(Build.VERSION.SDK_INT)) {
            try { n.recycle(); } catch (Throwable ignored) { /* 节点已回收时静默忽略 */ }
        }
    }

    static void safeRecycle(AccessibilityWindowInfo w) {
        if (w != null && shouldRecycleOnSdk(Build.VERSION.SDK_INT)) {
            try { w.recycle(); } catch (Throwable ignored) { /* 窗口对象已回收时静默忽略 */ }
        }
    }

    static String protectedVisiblePackage(A11y s) {
        A11yWindowPolicy.Decision d = A11yWindowPolicy.evaluate(A11yTreeHelper.captureSnapshot(s, false), false);
        return d.kind() == A11yWindowPolicy.BlockKind.PROTECTED_PACKAGE ? d.blockedPackage() : null;
    }

    private static volatile long lastUse;
    private static volatile long lastEvt;
    private static volatile int evts;
    private final Handler h = new Handler(Looper.getMainLooper());

    static ComponentName component(Context c) { return new ComponentName(c, A11y.class); }

    @Override protected void onServiceConnected() {
        self = this;
        lastUse = SystemClock.elapsedRealtime();
        Log.i(TAG, "无障碍服务已连接");
        scheduleIdle();
    }

    @Override public boolean onUnbind(Intent i) {
        self = null;
        revokeAndClear("service_disconnect");
        Log.i(TAG, "无障碍服务已断开");
        return super.onUnbind(i);
    }

    @Override public void onDestroy() { self = null; revokeAndClear("service_destroy"); super.onDestroy(); }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) { lastEvt = SystemClock.uptimeMillis(); evts++; }
    @Override public void onInterrupt() { revokeAndClear("service_interrupt"); }

    static void touch() { lastUse = SystemClock.elapsedRealtime(); }

    static boolean idleExpired(long lastUseMono, long nowMono, long idleMin) {
        return nowMono - lastUseMono > idleMin * 60_000L;
    }

    /** 「用时自动开」：空闲够久就自己关。每分钟看一次 */
    private void scheduleIdle() {
        h.removeCallbacksAndMessages(null);
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (self != A11y.this) return;
                SharedPreferences sp = getSharedPreferences(DeviceTools.PREFS, Context.MODE_PRIVATE);
                String mode = DeviceTools.a11yMode(A11y.this);
                int idle = sp.getInt("a11yIdle", 10);
                if (!"on".equals(mode) && idleExpired(lastUse, SystemClock.elapsedRealtime(), idle)) {
                    Log.i(TAG, "无障碍空闲 " + idle + " 分钟，自动关闭");
                    DeviceTools.revokeAllLeases("idle_timeout");
                    disableSelf();
                    return;
                }
                h.postDelayed(this, 60_000);
            }
        }, 60_000);
    }

    // ── 开 / 关（写系统设置；没有 WRITE_SECURE_SETTINGS 时只能让用户自己去系统设置开）──
    static boolean canToggle(Context c) {
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED;
    }

    /** 打开并等它连上。返回 null = 好了；否则是说明为什么开不了 */
    static String enable(Context c, long waitMs) {
        if (self != null) return null;
        if (!canToggle(c)) return A11yProtect.notEnabledMessage(EngineMeta.currentAppLabel());
        String me = A11yProtect.normalizeComponentName(component(c).flattenToString());
        ContentResolver cr = c.getContentResolver();
        String cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        // 别的应用（比如输入法、DSH）的服务原样留着，按规范化组件名去重后追加
        String next = A11yProtect.addEnabledService(cur, me);
        try {
            if (!next.equals(cur == null ? "" : cur)) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            }
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
        } catch (SecurityException e) {
            return Tr.t("写系统设置被拒绝：") + e.getMessage();
        }
        long t0 = SystemClock.elapsedRealtime();
        while (self == null && SystemClock.elapsedRealtime() - t0 < waitMs) {
            try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
        }
        return self != null ? null : Tr.t("已经写了系统设置，但服务没连上（有的系统会拦，去系统的无障碍设置里看看）");
    }

    static void disable(Context c) {
        DeviceTools.revokeAllLeases("user_disable");
        A11y s = self;
        if (s != null) { s.disableSelf(); return; }
        if (!canToggle(c)) return;
        String me = A11yProtect.normalizeComponentName(component(c).flattenToString());
        ContentResolver cr = c.getContentResolver();
        String cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (cur == null) return;
        String next = A11yProtect.removeEnabledService(cur, me);
        try {
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
        } catch (SecurityException ignored) {
            /* 权限不足时静默忽略 */
        }
    }

    static <T> boolean walkParentsAndRecycle(T start,
                                             Function<T, T> parentOf,
                                             Predicate<T> fn,
                                             Consumer<T> recycler) {
        T p = start;
        try {
            while (p != null) {
                if (fn.test(p)) return true;
                T next = parentOf.apply(p);
                if (p != start) recycler.accept(p);
                p = next;
            }
            return false;
        } finally {
            if (p != null && p != start) recycler.accept(p);
        }
    }

    static boolean performWithParents(AccessibilityNodeInfo n, Predicate<AccessibilityNodeInfo> fn) {
        return walkParentsAndRecycle(n, AccessibilityNodeInfo::getParent, fn, A11y::safeRecycle);
    }

    // ── 动作后等界面静下来 ────────────────────────────────────────────────
    // 首个事件最多等 800ms（没来 = 界面没动），之后静默 250ms 算稳，总共最多 2.5 秒。
    // notificationTimeout 平时是 1000（系统攒一秒才推一次），等的时候临时压到 50，不然首个事件就要晚一秒
    static final int EVT_SETTLE = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        | AccessibilityEvent.TYPE_WINDOWS_CHANGED | AccessibilityEvent.TYPE_VIEW_SCROLLED;
    private static final AtomicInteger armCount = new AtomicInteger();

    /** 动作前调用：临时多订事件（引用计数，并发动作不提前撤订）。返回动作前的事件计数，交给 settle */
    static int arm() {
        if (armCount.incrementAndGet() == 1) {
            A11y s = self;
            if (s != null) {
                try {
                    AccessibilityServiceInfo i = s.getServiceInfo();
                    if (i != null) { i.eventTypes = EVT_SETTLE; i.notificationTimeout = 50; s.setServiceInfo(i); }
                } catch (Throwable t) { Log.w(TAG, "settle arm", t); }
            }
        }
        return evts;
    }

    static void disarm() {
        if (armCount.updateAndGet(v -> v > 0 ? v - 1 : 0) == 0) {
            A11y s = self;
            if (s != null) {
                try {
                    AccessibilityServiceInfo i = s.getServiceInfo();
                    if (i != null) {
                        i.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
                        i.notificationTimeout = 1000;
                        s.setServiceInfo(i);
                    }
                } catch (Throwable t) { Log.w(TAG, "settle disarm", t); }
            }
        }
    }

    /** 等界面静下来；返回等了多少毫秒 */
    static long settle(int before) {
        long t0 = SystemClock.uptimeMillis();
        try {
            while (evts == before && SystemClock.uptimeMillis() - t0 < 800) Thread.sleep(20);
            if (evts != before) {
                while (SystemClock.uptimeMillis() - lastEvt < 250 && SystemClock.uptimeMillis() - t0 < 2500) {
                    Thread.sleep(20);
                }
            }
        } catch (InterruptedException ignored) {
            /* 中断时直接结束等待并在 finally 撤订 */
        } finally {
            disarm();
        }
        return SystemClock.uptimeMillis() - t0;
    }

    /** 动作结果后面接上新屏幕。动作没做成也读（多半是编号过期了，新屏幕正好拿来重选），只是不等 */
    static JSONObject withScreen(JSONObject res, int before) throws Exception {
        boolean done = res.optBoolean("ok");
        if (done) res.put("settle_ms", settle(before)); else disarm();
        JSONObject sc;
        try { sc = read(false); } catch (Throwable t) { return res; }
        if (!sc.optBoolean("ok")) return res.put("screen_error", sc.optString("message"));
        for (String k : new String[] { "package", "window", "screen", "count", "tree" }) {
            if (sc.has(k)) res.put(k, sc.get(k));
        }
        return res;
    }

    // ── 读屏与动作委派入口 ────────────────────────────────────────────────
    static JSONObject read(boolean all) throws Exception { return A11yTreeHelper.read(self, all); }
    static JSONObject tap(JSONObject a) throws Exception { return A11yActionsHelper.tap(a); }
    static JSONObject swipe(JSONObject a) throws Exception { return A11yActionsHelper.swipe(a); }
    static JSONObject type(JSONObject a) throws Exception { return A11yActionsHelper.type(a); }
    static JSONObject key(JSONObject a) throws Exception { return A11yActionsHelper.key(a); }
    static JSONObject screenshot(Context c) throws Exception { return A11yActionsHelper.screenshot(c); }
}
