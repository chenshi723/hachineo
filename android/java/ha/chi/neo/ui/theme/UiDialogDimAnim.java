package ha.chi.neo.ui.theme;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Dialog;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewPropertyAnimator;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.Interpolator;

/**
 * 弹窗背景遮罩与卡片进退场同频淡入/淡出控制器（Option 1：窗内全屏 scrim alpha 动画）：
 * - 主路径：挂载窗内全屏黑色 scrim View，仅经 GPU 合成 View alpha 淡入淡出，彻底消除每帧跨进程 WMS setDimAmount() IPC；
 * - 兜底路径：AlertDialog、非透明窗口背景或特殊非模态弹窗安全回落静态一次性 setDimAmount（永不逐帧调用）；
 * - 宿主离窗或立即关闭时立刻取消 ViewPropertyAnimator 并清理监听，无句柄或叠加遮罩残留。
 */
public final class UiDialogDimAnim {
    private static final int TAG_DIM_STATE = 0x7F0A1914;
    private static final int TAG_SCRIM_DETACH = 0x7F0A1916;

    private UiDialogDimAnim() {}

    /** 纯 JVM 可测：将窗口 dimAmount 规整到 [0, 1]。 */
    public static float clampDim(float raw) {
        if (!Float.isFinite(raw) || raw <= 0f) return 0f;
        return Math.min(1f, raw);
    }

    /** 纯 JVM 可测：仅当窗口启用了 FLAG_DIM_BEHIND 且目标暗度非零时才做遮罩淡入淡出。 */
    public static boolean shouldAnimateDim(int windowFlags, float dimAmount) {
        return (windowFlags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0 && clampDim(dimAmount) > 0.001f;
    }

    /** 纯 JVM 可测：过滤微小浮点抖动（保留旧契约，主路径已改由 GPU View alpha 驱动）。 */
    public static boolean shouldEmitDimStep(float lastApplied, float next, float goal) {
        return Math.abs(next - lastApplied) >= 0.004f || Math.abs(next - goal) < 1e-4f;
    }

    static boolean prepareEnter(Dialog dlg) {
        return prepareEnter(dlg, UiOverlayAnim.resolveDialogStyle(dlg));
    }

    static boolean prepareEnter(Dialog dlg, UiOverlayAnim.Style origStyle) {
        Window w = dlg != null ? dlg.getWindow() : null;
        View decor = w != null ? w.getDecorView() : null;
        WindowManager.LayoutParams lp = w != null ? w.getAttributes() : null;
        if (w == null || decor == null || lp == null) {
            cancel(dlg, false);
            return false;
        }
        DimState existing = peek(decor);
        if (existing != null && existing.scrimHosted) {
            float goal = shouldAnimateDim(lp.flags, lp.dimAmount)
                ? clampDim(lp.dimAmount) : existing.ctrl.targetDim();
            if (existing.scrimView != null && existing.scrimView.getParent() != null) {
                clearWindowDimFlag(w, lp);
                return existing.ctrl.prepareEnter(goal);
            }
            if (goal <= 0.001f) {
                cancel(dlg, false);
                return false;
            }
            DimState reinstalled = mountAndAttach(dlg, w, decor, lp, existing.origStyle);
            return reinstalled.ctrl.prepareEnter(goal);
        }
        if (!shouldAnimateDim(lp.flags, lp.dimAmount)) {
            cancel(dlg, false);
            return false;
        }
        float goal = clampDim(lp.dimAmount);
        DimState st = mountAndAttach(dlg, w, decor, lp, origStyle);
        return st.ctrl.prepareEnter(goal);
    }

    /** 动效总开关关闭时若弹窗已托管窗内 scrim，立即恢复静态暗度（并补齐重设 contentView 后的 scrim），杜绝无背景遮罩。 */
    static void applyImmediateIfHosted(Dialog dlg) {
        Window w = dlg != null ? dlg.getWindow() : null;
        View decor = w != null ? w.getDecorView() : null;
        WindowManager.LayoutParams lp = w != null ? w.getAttributes() : null;
        DimState st = peek(decor);
        if (st == null || !st.scrimHosted || w == null || lp == null) return;
        float goal = shouldAnimateDim(lp.flags, lp.dimAmount) ? clampDim(lp.dimAmount) : st.ctrl.targetDim();
        if (st.scrimView == null || st.scrimView.getParent() == null) {
            st = mountAndAttach(dlg, w, decor, lp, st.origStyle);
        } else {
            clearWindowDimFlag(w, lp);
        }
        st.ctrl.applyImmediate(goal);
    }

    private static DimState mountAndAttach(
        Dialog dlg, Window w, View decor, WindowManager.LayoutParams lp, UiOverlayAnim.Style origStyle
    ) {
        View scrim = UiDialogScrimHost.install(dlg, w, decor, lp, origStyle);
        DimState st = scrim != null
            ? new DimState(true, scrim, origStyle,
                new UiDialogScrimPolicy.DimController(true, new AndroidScrimTarget(scrim)))
            : new DimState(false, null, origStyle,
                new UiDialogScrimPolicy.DimController(false, new StaticWindowDimTarget(dlg)));
        decor.setTag(TAG_DIM_STATE, st);
        if (scrim != null) attachDetachGuard(scrim, st);
        return st;
    }

    private static void clearWindowDimFlag(Window w, WindowManager.LayoutParams lp) {
        if ((lp.flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) {
            lp.flags &= ~WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            lp.dimAmount = 0f;
            w.setAttributes(lp);
        }
    }

    static void startEnter(Dialog dlg, long durationMs) {
        DimState st = peek(dlg);
        if (st != null) st.ctrl.startEnter(durationMs, safeUptimeMs());
    }

    /** onShow 内若再次调整目标暗度（如底部卡片），同步更新进场目标而非生硬打断渐入。 */
    static boolean updateTargetDimIfAnimating(Dialog dlg, float newDim) {
        DimState st = peek(dlg);
        return st != null && st.ctrl.updateTargetDim(newDim, true, safeUptimeMs());
    }

    static void updateTargetDim(Dialog dlg, float newDim) {
        DimState st = peek(dlg);
        if (st != null) st.ctrl.updateTargetDim(newDim, false, safeUptimeMs());
    }

    static boolean updateTargetDimIfHosted(Dialog dlg, float newDim) {
        DimState st = peek(dlg);
        if (st == null || !st.scrimHosted) return false;
        st.ctrl.updateTargetDim(newDim, false, safeUptimeMs());
        return true;
    }

    static boolean isScrimHosted(Dialog dlg) {
        DimState st = peek(dlg);
        return st != null && st.scrimHosted;
    }

    static UiOverlayAnim.Style hostedStyle(Dialog dlg) {
        DimState st = peek(dlg);
        return (st != null && st.scrimHosted) ? st.origStyle : null;
    }

    /** 弹窗打开期间宿主切换深浅主题后，同步刷新窗内全屏遮罩弹窗的系统栏图标明暗。 */
    public static void syncSystemBarAppearance(Dialog dlg) {
        Window w = dlg != null ? dlg.getWindow() : null;
        View decor = w != null ? w.getDecorView() : null;
        if (w != null && decor != null && isScrimHosted(dlg)) {
            UiDialogScrimHost.mirrorActivityBarAppearance(dlg, w, decor);
        }
    }

    static void startExit(Dialog dlg, long durationMs) {
        DimState st = peek(dlg);
        if (st != null) st.ctrl.startExit(durationMs, safeUptimeMs());
    }

    static void cancel(Dialog dlg, boolean restoreTarget) {
        DimState st = peek(dlg);
        if (st != null) st.ctrl.cancel(restoreTarget);
    }

    private static void attachDetachGuard(View scrim, DimState st) {
        if (Boolean.TRUE.equals(scrim.getTag(TAG_SCRIM_DETACH))) return;
        scrim.setTag(TAG_SCRIM_DETACH, Boolean.TRUE);
        scrim.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) { st.ctrl.cancel(false); }
        });
    }

    private static long safeUptimeMs() {
        try { return SystemClock.uptimeMillis(); }
        catch (RuntimeException ignored) { /* 纯 JVM 桩环境回退单调纳秒时钟 */ return System.nanoTime() / 1_000_000L; }
    }

    private static DimState peek(Dialog dlg) {
        Window w = dlg != null ? dlg.getWindow() : null;
        return peek(w != null ? w.getDecorView() : null);
    }

    private static DimState peek(View decor) {
        return decor != null && decor.getTag(TAG_DIM_STATE) instanceof DimState st ? st : null;
    }

    private static final class DimState {
        final boolean scrimHosted;
        final View scrimView;
        final UiOverlayAnim.Style origStyle;
        final UiDialogScrimPolicy.DimController ctrl;

        DimState(boolean scrimHosted, View scrimView, UiOverlayAnim.Style origStyle,
                 UiDialogScrimPolicy.DimController ctrl) {
            this.scrimHosted = scrimHosted;
            this.scrimView = scrimView;
            this.origStyle = origStyle;
            this.ctrl = ctrl;
        }
    }

    private static final class AndroidScrimTarget implements UiDialogScrimPolicy.DimTarget {
        private final View scrim;
        private AnimatorListenerAdapter activeListener;

        AndroidScrimTarget(View scrim) { this.scrim = scrim; }

        @Override public void setScrimAlphaImmediate(float alpha) { scrim.setAlpha(clampDim(alpha)); }

        @Override public void animateScrimAlpha(float from, float to, long durationMs, boolean exit, Runnable onComplete) {
            cancelScrimAnimation();
            scrim.setAlpha(clampDim(from));
            final boolean[] aborted = { false };
            AnimatorListenerAdapter listener = new AnimatorListenerAdapter() {
                @Override public void onAnimationCancel(Animator a) { aborted[0] = true; }
                @Override public void onAnimationEnd(Animator a) {
                    if (activeListener == this) {
                        activeListener = null;
                        scrim.animate().setListener(null);
                    }
                    if (!aborted[0] && onComplete != null) onComplete.run();
                }
            };
            activeListener = listener;
            ViewPropertyAnimator anim = scrim.animate()
                .alpha(clampDim(to))
                .setDuration(Math.max(1L, durationMs))
                .setListener(listener);
            Interpolator interp = exit ? UiMotion.fastOutLinearIn() : UiMotion.linearOutSlowIn();
            if (interp != null) anim.setInterpolator(interp);
            anim.start();
        }

        @Override public void cancelScrimAnimation() {
            activeListener = null;
            scrim.animate().setListener(null).cancel();
        }
        @Override public float currentScrimAlpha() { return clampDim(scrim.getAlpha()); }
        @Override public void applyStaticWindowDimOnce(float dim) { /* 窗内 scrim 路径永不调用 setDimAmount */ }
    }

    private static final class StaticWindowDimTarget implements UiDialogScrimPolicy.DimTarget {
        private final Dialog dlg;

        StaticWindowDimTarget(Dialog dlg) { this.dlg = dlg; }

        @Override public void setScrimAlphaImmediate(float alpha) {}
        @Override public void animateScrimAlpha(float from, float to, long durationMs, boolean exit, Runnable onComplete) {}
        @Override public void cancelScrimAnimation() {}
        @Override public float currentScrimAlpha() { return 0f; }

        @Override public void applyStaticWindowDimOnce(float dim) {
            try {
                Window w = dlg != null && dlg.isShowing() ? dlg.getWindow() : null;
                if (w != null) w.setDimAmount(clampDim(dim));
            } catch (RuntimeException ignored) { /* 窗口正在关闭或宿主离窗时安全忽略 */ }
        }
    }
}
