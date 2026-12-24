package ha.chi.neo.ui.theme;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;

import ha.chi.neo.ui.model.UiPrefsCodec;

/**
 * 原生轻量动效辅助（对齐 Web 01-core.js MO + style.css 动效体系）：
 * - 三档模式："auto"（遵循系统 ValueAnimator.areAnimatorsEnabled()）、"on"（强制开启）、"off"（强制关闭）；
 * - 纯 ViewPropertyAnimator / 轻量属性动画，不触碰 WindowManager 窗口动画，0 内存泄漏。
 */
public final class UiMotion {
    public static final String MODE_AUTO = "auto";
    public static final String MODE_ON = "on";
    public static final String MODE_OFF = "off";

    private static final int TAG_PULSE = 0x7F0A1901;
    private static final int TAG_DRAWER_GEN = 0x7F0A1902;
    private static final class Interp {
        static final Interpolator EASE_OUT_SNAP = new PathInterpolator(0.22f, 1f, 0.36f, 1f);
        static final Interpolator EASE_IN_OUT = new DecelerateInterpolator();
        static final Interpolator EASE_IN_EXIT = new AccelerateInterpolator();
    }

    private static volatile String motionMode = MODE_AUTO;

    private UiMotion() {}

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

    private static int nextGen(View v, int tag) {
        int next = (v.getTag(tag) instanceof Integer g ? g : 0) + 1;
        v.setTag(tag, next);
        return next;
    }

    /** 浮层抽屉滑入（对齐 Web mo-drawer + mo-fade-in）。 */
    public static void drawerSlideIn(View panel, View scrim, boolean rtl) {
        drawerSlideIn(panel, scrim, rtl, 0f);
    }

    /** 浮层抽屉滑入（可显式传入当前抽屉宽，避免首次展开布局前按 300dp 估算）。 */
    public static void drawerSlideIn(View panel, View scrim, boolean rtl, float widthPx) {
        if (panel == null) return;
        nextGen(panel, TAG_DRAWER_GEN);
        panel.animate().setListener(null).cancel();
        if (scrim != null) scrim.animate().setListener(null).cancel();
        if (!enabled()) { panel.setTranslationX(0f); if (scrim != null) scrim.setAlpha(1f); return; }
        if (scrim != null) {
            scrim.setAlpha(0f);
            scrim.animate().alpha(1f).setDuration(180L).setInterpolator(Interp.EASE_IN_OUT).start();
        }
        float w = widthPx > 0f ? widthPx
            : (panel.getWidth() > 0 ? panel.getWidth() : panel.getResources().getDisplayMetrics().density * 300f);
        panel.setTranslationX(rtl ? w : -w);
        panel.animate().translationX(0f).setDuration(220L).setInterpolator(Interp.EASE_OUT_SNAP).start();
    }

    /** 浮层抽屉滑出（对齐 Web mo-slide-out）。 */
    public static void drawerSlideOut(View panel, View scrim, boolean rtl, Runnable onEnd) {
        if (panel == null) { if (onEnd != null) onEnd.run(); return; }
        final int gen = nextGen(panel, TAG_DRAWER_GEN);
        panel.animate().setListener(null).cancel();
        if (scrim != null) scrim.animate().setListener(null).cancel();
        if (!enabled()) { panel.setTranslationX(0f); if (scrim != null) scrim.setAlpha(1f); if (onEnd != null) onEnd.run(); return; }
        if (scrim != null) scrim.animate().alpha(0f).setDuration(160L).setInterpolator(Interp.EASE_IN_EXIT).start();
        float w = panel.getWidth() > 0 ? panel.getWidth() : panel.getResources().getDisplayMetrics().density * 300f;
        panel.animate().translationX(rtl ? w : -w).setDuration(170L).setInterpolator(Interp.EASE_IN_EXIT)
            .setListener(new AnimatorListenerAdapter() {
                private boolean cancelled;
                @Override public void onAnimationCancel(Animator animation) { cancelled = true; }
                @Override public void onAnimationEnd(Animator animation) {
                    if (cancelled || !Integer.valueOf(gen).equals(panel.getTag(TAG_DRAWER_GEN))) return;
                    panel.animate().setListener(null);
                    panel.setTranslationX(0f);
                    if (scrim != null) scrim.setAlpha(1f);
                    if (onEnd != null) onEnd.run();
                }
            }).start();
    }

    /** 浮层抽屉从当前跟手位置平滑落定（展开回 0 或收起至屏外），避免松手跳帧或重播整段动画。 */
    public static void drawerSettle(View panel, View scrim, boolean open, boolean rtl, float widthPx, Runnable onEnd) {
        if (panel == null) { if (onEnd != null) onEnd.run(); return; }
        final int gen = nextGen(panel, TAG_DRAWER_GEN);
        panel.animate().setListener(null).cancel();
        if (scrim != null) scrim.animate().setListener(null).cancel();
        float w = widthPx > 0f ? widthPx
            : (panel.getWidth() > 0 ? panel.getWidth() : panel.getResources().getDisplayMetrics().density * 300f);
        float targetX = open ? 0f : (rtl ? w : -w);
        float targetAlpha = open ? 1f : 0f;
        float remain = Math.min(1f, Math.abs(targetX - panel.getTranslationX()) / Math.max(1f, w));
        if (!enabled() || remain <= 0.005f) {
            if (onEnd != null) onEnd.run();
            panel.setTranslationX(0f);
            if (scrim != null) scrim.setAlpha(1f);
            return;
        }
        long dur = open
            ? Math.max(110L, Math.min(220L, Math.round(remain * 220f)))
            : Math.max(95L, Math.min(180L, Math.round(remain * 180f)));
        Interpolator interp = open ? Interp.EASE_OUT_SNAP : Interp.EASE_IN_EXIT;
        if (scrim != null) scrim.animate().alpha(targetAlpha).setDuration(dur).setInterpolator(interp).start();
        panel.animate().translationX(targetX).setDuration(dur).setInterpolator(interp)
            .setListener(new AnimatorListenerAdapter() {
                private boolean cancelled;
                @Override public void onAnimationCancel(Animator animation) { cancelled = true; }
                @Override public void onAnimationEnd(Animator animation) {
                    if (cancelled || !Integer.valueOf(gen).equals(panel.getTag(TAG_DRAWER_GEN))) return;
                    panel.animate().setListener(null);
                    if (onEnd != null) onEnd.run();
                    panel.setTranslationX(0f);
                    if (scrim != null) scrim.setAlpha(1f);
                }
            }).start();
    }

    private static final long PULSE_PERIOD_MS = 1400L;
    private static final long PULSE_FRAME_MS = 48L;
    private static final long PULSE_HIDDEN_POLL_MS = 500L;

    /** 呼吸圆点（对齐 Web sr-pulse：1.4s 1.0 ↔ 0.3；隐藏/离屏 0 帧零空转，可见时 ~20fps 节流）。 */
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
