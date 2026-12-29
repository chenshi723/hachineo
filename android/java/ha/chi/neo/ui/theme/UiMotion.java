package ha.chi.neo.ui.theme;

import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;

import ha.chi.neo.ui.model.UiPrefsCodec;

/**
 * 原生轻量动效辅助（纯血 Android / Material 2 官方原版零回弹曲线体系）：
 * - 三档模式："auto"（遵循系统 ValueAnimator.areAnimatorsEnabled()）、"on"（强制开启）、"off"（强制关闭）；
 * - 统一提供 Android Decelerate(1.5)（抽屉）、LinearOutSlowIn（进场）、FastOutLinearIn（退场）与 FastOutSlowIn（屏内切换）；
 * - 纯轻量属性动画，不触碰 WindowManager 窗口动画，0 内存泄漏。
 */
public final class UiMotion {
    public static final String MODE_AUTO = "auto";
    public static final String MODE_ON = "on";
    public static final String MODE_OFF = "off";

    private static final int TAG_PULSE = 0x7F0A1901;

    private static volatile String motionMode = MODE_AUTO;

    /** 懒加载插值器：避免纯 JVM 单测加载 UiMotion.class 时触发 Android Stub 异常。 */
    private static final class Interp {
        static final Interpolator ANDROID_DECELERATE = safeDecelerate(1.5f);
        static final Interpolator LINEAR_OUT_SLOW_IN = safePath(0f, 0f, 0.2f, 1f);
        static final Interpolator FAST_OUT_LINEAR_IN = safePath(0.4f, 0f, 1f, 1f);
        static final Interpolator FAST_OUT_SLOW_IN = safePath(0.4f, 0f, 0.2f, 1f);

        private static Interpolator safePath(float x1, float y1, float x2, float y2) {
            try {
                return new PathInterpolator(x1, y1, x2, y2);
            } catch (RuntimeException e) {
                if ("Stub!".equals(e.getMessage())) return null;
                throw e;
            }
        }

        private static Interpolator safeDecelerate(float factor) {
            try {
                return new DecelerateInterpolator(factor);
            } catch (RuntimeException e) {
                if ("Stub!".equals(e.getMessage())) return null;
                throw e;
            }
        }
    }

    private UiMotion() {}

    /** Android SDK 原生 DecelerateInterpolator(1.5)（1 - (1 - t)^3）：抽屉开合滑行。 */
    public static Interpolator androidDecelerate() { return Interp.ANDROID_DECELERATE; }

    /** Google Material 2 官方原版 LinearOutSlowIn (0, 0, 0.2, 1)：弹窗/卡片/菜单/提示条进场。 */
    public static Interpolator linearOutSlowIn() { return Interp.LINEAR_OUT_SLOW_IN; }

    /** Google Material 2 官方原版 FastOutLinearIn (0.4, 0, 1, 1)：弹窗/卡片/提示条退场。 */
    public static Interpolator fastOutLinearIn() { return Interp.FAST_OUT_LINEAR_IN; }

    /** Google Material 2 官方原版 FastOutSlowIn (0.4, 0, 0.2, 1)：开关与列表排序等屏内切换。 */
    public static Interpolator fastOutSlowIn() { return Interp.FAST_OUT_SLOW_IN; }

    public static void setMode(String mode) {
        motionMode = UiPrefsCodec.normalizeMotionMode(mode);
    }

    public static String mode() {
        return motionMode;
    }

    public static void setEnabled(boolean enabled) {
        motionMode = enabled ? MODE_AUTO : MODE_OFF;
    }

    public static boolean enabled() {
        String m = motionMode;
        if (MODE_OFF.equals(m)) return false;
        if (MODE_ON.equals(m)) return true;
        try {
            return ValueAnimator.areAnimatorsEnabled();
        } catch (RuntimeException e) {
            return "Stub!".equals(e.getMessage());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static float resolveDrawerWidthPx(View panel, float widthPx) {
        if (widthPx > 0f) return widthPx;
        return panel.getWidth() > 0 ? panel.getWidth() : panel.getResources().getDisplayMetrics().density * 300f;
    }

    /** 立即取消正在执行的抽屉动画与遮罩过渡（用于手势中途接管或销毁）。 */
    public static void cancelDrawerAnim(View panel, View scrim) {
        DrawerCurveAnim.cancel(panel, scrim);
    }

    /** 浮层抽屉平滑减速滑入（遮罩逐帧严格跟随位移进度）。 */
    public static void drawerSlideIn(View panel, View scrim, boolean rtl) {
        drawerSlideIn(panel, scrim, rtl, 0f);
    }

    /** 浮层抽屉平滑减速滑入（可显式传入当前抽屉宽，支持中途平滑折返）。 */
    public static void drawerSlideIn(View panel, View scrim, boolean rtl, float widthPx) {
        if (panel == null) return;
        boolean wasRunning = DrawerCurveAnim.isRunning(panel);
        DrawerCurveAnim.cancel(panel, scrim);
        float w = resolveDrawerWidthPx(panel, widthPx);
        float startX = wasRunning ? panel.getTranslationX() : (rtl ? w : -w);
        DrawerCurveAnim.start(panel, scrim, startX, 0f, w, rtl, 0f, true, false, null);
    }

    /** 浮层抽屉平滑减速滑出（遮罩逐帧跟随，零起步发愣）。 */
    public static void drawerSlideOut(View panel, View scrim, boolean rtl, Runnable onEnd) {
        drawerSlideOut(panel, scrim, rtl, 0f, onEnd);
    }

    /** 浮层抽屉平滑减速滑出（显式抽屉宽版本）。 */
    public static void drawerSlideOut(View panel, View scrim, boolean rtl, float widthPx, Runnable onEnd) {
        if (panel == null) { if (onEnd != null) onEnd.run(); return; }
        DrawerCurveAnim.cancel(panel, scrim);
        float w = resolveDrawerWidthPx(panel, widthPx);
        float targetX = rtl ? w : -w;
        DrawerCurveAnim.start(panel, scrim, panel.getTranslationX(), targetX, w, rtl, 0f, false, true, onEnd);
    }

    /** 浮层抽屉从当前跟手位置平滑落定（无初速度兼容重载）。 */
    public static void drawerSettle(View panel, View scrim, boolean open, boolean rtl, float widthPx, Runnable onEnd) {
        drawerSettle(panel, scrim, open, rtl, widthPx, 0f, onEnd);
    }

    /** 浮层抽屉从当前跟手位置承接松手瞬时速度（px/s）平滑落定。 */
    public static void drawerSettle(
        View panel, View scrim, boolean open, boolean rtl, float widthPx, float velocityPxPerSec, Runnable onEnd
    ) {
        if (panel == null) { if (onEnd != null) onEnd.run(); return; }
        DrawerCurveAnim.cancel(panel, scrim);
        float w = resolveDrawerWidthPx(panel, widthPx);
        float targetX = open ? 0f : (rtl ? w : -w);
        DrawerCurveAnim.start(panel, scrim, panel.getTranslationX(), targetX, w, rtl, velocityPxPerSec, open, !open, onEnd);
    }

    private static final long PULSE_PERIOD_MS = 1400L;
    private static final long PULSE_FRAME_MS = 48L;
    private static final long PULSE_HIDDEN_POLL_MS = 500L;

    /** 呼吸圆点（1.4s 1.0 ↔ 0.3；隐藏/离屏 0 帧零空转，可见时 ~20fps 节流）。 */
    public static void setPulseRunning(View v, boolean running) {
        if (v == null) return;
        Object existing = v.getTag(TAG_PULSE);
        if (!running || !enabled()) {
            if (existing instanceof PulseRunner pr) pr.stop();
            v.setTag(TAG_PULSE, null);
            if (v.getAlpha() != 1f) v.setAlpha(1f);
            return;
        }
        if (existing instanceof PulseRunner pr && pr.active) return;
        if (existing instanceof PulseRunner pr) pr.stop();
        PulseRunner runner = new PulseRunner(v);
        v.setTag(TAG_PULSE, runner);
        runner.start();
    }

    private static final class PulseRunner implements Runnable, View.OnAttachStateChangeListener {
        private final View view;
        private final long startMs = SystemClock.uptimeMillis();
        boolean active;
        PulseRunner(View view) { this.view = view; }
        void start() {
            active = true;
            view.addOnAttachStateChangeListener(this);
            if (view.isAttachedToWindow()) schedule(0L);
        }
        void stop() {
            active = false;
            view.removeCallbacks(this);
            view.removeOnAttachStateChangeListener(this);
        }
        private void schedule(long delayMs) {
            if (!active) return;
            view.removeCallbacks(this);
            view.postDelayed(this, delayMs);
        }
        @Override public void run() {
            if (!active || view.getTag(TAG_PULSE) != this) { stop(); return; }
            if (!view.isAttachedToWindow()) return;
            if (!view.isShown() || view.getWindowVisibility() != View.VISIBLE) { schedule(PULSE_HIDDEN_POLL_MS); return; }
            long elapsed = Math.max(0L, SystemClock.uptimeMillis() - startMs);
            float wave = (float) (0.5 + 0.5 * Math.cos(2.0 * Math.PI * (elapsed / (double) PULSE_PERIOD_MS)));
            float nextAlpha = 0.3f + 0.7f * wave;
            if (Math.abs(view.getAlpha() - nextAlpha) > 0.01f) view.setAlpha(nextAlpha);
            schedule(PULSE_FRAME_MS);
        }
        @Override public void onViewAttachedToWindow(View v) { if (active && v.getTag(TAG_PULSE) == this) schedule(0L); }
        @Override public void onViewDetachedFromWindow(View v) {
            stop();
            v.setAlpha(1f);
            if (v.getTag(TAG_PULSE) == this) v.setTag(TAG_PULSE, null);
        }
    }
}
