package ha.chi.neo.ui.theme;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.view.View;

/**
 * 左侧浮层抽屉动效驱动（纯血 Android 官方原生标准，彻底零回弹、零瞬移、零起步发愣）：
 * - 曲线：Android SDK 原生 DecelerateInterpolator(1.5f) = 1 - (1 - t)^3；
 * - 基准时长：打开 250ms、关闭 220ms；
 * - 半途松手按剩余路程线性等比例缩放时长（下限 120ms），保持任意释放点起步速度一致，遮罩透明度逐帧绑定位移进度。
 */
public final class DrawerCurveAnim {
    public static final long OPEN_BASE_DURATION_MS = 250L;
    public static final long CLOSE_BASE_DURATION_MS = 220L;
    public static final long MIN_DURATION_MS = 120L;
    public static final float POSITION_EPSILON_PX = 0.5f;

    /** DecelerateInterpolator(1.5f) = 1 - (1 - t)^3 在 t=0 处的精确数学一阶导数（3.0）。 */
    private static final float ANDROID_DECEL_INITIAL_SLOPE = 3.0f;
    private static final int TAG_ANIM = 0x7F0A1903;

    private DrawerCurveAnim() {}

    /** 约束抽屉位移在屏内展开态与屏外收起态之间（LTR [-w, 0]，RTL [0, w]）。 */
    public static float clampDrawerX(float x, float widthPx, boolean rtl) {
        float w = Math.max(1f, widthPx);
        return rtl ? Math.max(0f, Math.min(w, x)) : Math.max(-w, Math.min(0f, x));
    }

    /** 遮罩透明度严格与抽屉位移进度 [0, 1] 绑定：完全展开 1.0，完全关闭 0.0。 */
    public static float computeScrimAlpha(float translationX, float widthPx) {
        float w = Math.max(1f, widthPx);
        float progress = 1f - Math.abs(translationX) / w;
        return Math.max(0f, Math.min(1f, progress));
    }

    /** 计算朝向目标方向的有效初速度（px/s，正向朝目标、反向或无效归 0）。 */
    public static float towardsTargetVelocity(float startX, float targetX, float velocityPxPerSec) {
        if (!Float.isFinite(velocityPxPerSec)) return 0f;
        float dir = targetX - startX;
        if (Math.abs(dir) <= POSITION_EPSILON_PX) return 0f;
        float signed = dir > 0f ? velocityPxPerSec : -velocityPxPerSec;
        return Math.max(0f, Math.min(6000f, signed));
    }

    /** 纯 JVM 可测：按剩余路程线性比例与松手初速度计算落定时长（ms）。 */
    public static long computeDurationMs(
        float startX, float targetX, float widthPx, float velocityPxPerSec, boolean open
    ) {
        float w = Math.max(1f, widthPx);
        float dist = Math.abs(targetX - startX);
        if (dist <= POSITION_EPSILON_PX) return 0L;
        long baseFull = open ? OPEN_BASE_DURATION_MS : CLOSE_BASE_DURATION_MS;
        float remain = Math.min(1f, dist / w);
        float scaled = baseFull * remain;
        float towardsVel = towardsTargetVelocity(startX, targetX, velocityPxPerSec);
        if (towardsVel > 1f) {
            float velDurMs = (ANDROID_DECEL_INITIAL_SLOPE * dist / towardsVel) * 1000f;
            if (velDurMs < scaled) scaled = velDurMs;
        }
        return Math.max(MIN_DURATION_MS, Math.min(baseFull, Math.round(scaled)));
    }

    /** 纯 JVM 精确三次贝塞尔求值（用于校验 Material 2 原版曲线单调零过冲）。 */
    public static float evalCubicBezier(float x1, float y1, float x2, float y2, float x) {
        if (x <= 0f) return 0f;
        if (x >= 1f) return 1f;
        double cx = 3.0 * x1, bx = 3.0 * (x2 - x1) - cx, ax = 1.0 - cx - bx;
        double cy = 3.0 * y1, by = 3.0 * (y2 - y1) - cy, ay = 1.0 - cy - by;
        double lo = 0.0, hi = 1.0, t = x;
        for (int i = 0; i < 24; i++) {
            t = (lo + hi) * 0.5;
            double sx = ((ax * t + bx) * t + cx) * t;
            if (sx < x) lo = t; else hi = t;
        }
        return (float) (((ay * t + by) * t + cy) * t);
    }

    /** Android SDK 原生 DecelerateInterpolator(1.5f) = 1 - (1 - t)^3。 */
    public static float evalAndroidDecelerate(float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        float inv = 1f - t;
        return 1f - inv * inv * inv;
    }

    /** Google Material 2 官方原版 LinearOutSlowIn (0, 0, 0.2, 1)。 */
    public static float evalLinearOutSlowIn(float t) {
        return evalCubicBezier(0f, 0f, 0.2f, 1f, t);
    }

    /** Google Material 2 官方原版 FastOutLinearIn (0.4, 0, 1, 1)。 */
    public static float evalFastOutLinearIn(float t) {
        return evalCubicBezier(0.4f, 0f, 1f, 1f, t);
    }

    /** Google Material 2 官方原版 FastOutSlowIn (0.4, 0, 0.2, 1)。 */
    public static float evalFastOutSlowIn(float t) {
        return evalCubicBezier(0.4f, 0f, 0.2f, 1f, t);
    }

    static boolean isRunning(View panel) {
        return panel != null && panel.getTag(TAG_ANIM) instanceof ActiveAnim a && !a.ended && a.animator.isRunning();
    }

    public static void cancel(View panel, View scrim) {
        if (panel != null) {
            panel.animate().setListener(null).cancel();
            if (panel.getTag(TAG_ANIM) instanceof ActiveAnim a) {
                a.ended = true;
                panel.setTag(TAG_ANIM, null);
                a.animator.cancel();
            }
        }
        if (scrim != null) scrim.animate().setListener(null).cancel();
    }

    static void start(
        View panel, View scrim, float startX, float targetX, float widthPx, boolean rtl,
        float velocityPxPerSec, boolean open, boolean resetAfterEnd, Runnable onEnd
    ) {
        if (panel == null) { if (onEnd != null) onEnd.run(); return; }
        cancel(panel, scrim);
        float w = Math.max(1f, widthPx);
        float clampedStart = clampDrawerX(startX, w, rtl);
        float clampedTarget = clampDrawerX(targetX, w, rtl);
        long durMs = computeDurationMs(clampedStart, clampedTarget, w, velocityPxPerSec, open);

        panel.setTranslationX(clampedStart);
        if (scrim != null) scrim.setAlpha(computeScrimAlpha(clampedStart, w));

        if (!UiMotion.enabled() || durMs <= 0L) {
            panel.setTranslationX(clampedTarget);
            if (scrim != null) scrim.setAlpha(computeScrimAlpha(clampedTarget, w));
            if (onEnd != null) onEnd.run();
            if (resetAfterEnd && panel.getTag(TAG_ANIM) == null) {
                panel.setTranslationX(0f);
                if (scrim != null) scrim.setAlpha(1f);
            }
            return;
        }

        ValueAnimator anim = ValueAnimator.ofFloat(clampedStart, clampedTarget);
        anim.setDuration(durMs);
        TimeInterpolator interp = UiMotion.androidDecelerate();
        if (interp != null) anim.setInterpolator(interp);

        ActiveAnim state = new ActiveAnim(anim);
        panel.setTag(TAG_ANIM, state);

        Runnable finish = () -> {
            if (state.ended || panel.getTag(TAG_ANIM) != state) return;
            state.ended = true;
            panel.setTag(TAG_ANIM, null);
            panel.setTranslationX(clampedTarget);
            if (scrim != null) scrim.setAlpha(computeScrimAlpha(clampedTarget, w));
            if (onEnd != null) onEnd.run();
            if (resetAfterEnd && panel.getTag(TAG_ANIM) == null) {
                panel.setTranslationX(0f);
                if (scrim != null) scrim.setAlpha(1f);
            }
        };

        anim.addUpdateListener(a -> {
            if (state.ended || panel.getTag(TAG_ANIM) != state) { a.cancel(); return; }
            float x = clampDrawerX((float) a.getAnimatedValue(), w, rtl);
            panel.setTranslationX(x);
            if (scrim != null) scrim.setAlpha(computeScrimAlpha(x, w));
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationCancel(Animator a) {
                if (!state.ended) {
                    state.ended = true;
                    if (panel.getTag(TAG_ANIM) == state) panel.setTag(TAG_ANIM, null);
                }
            }
            @Override public void onAnimationEnd(Animator a) { finish.run(); }
        });
        anim.start();
    }

    private static final class ActiveAnim {
        final ValueAnimator animator;
        boolean ended;
        ActiveAnim(ValueAnimator animator) { this.animator = animator; }
    }
}
