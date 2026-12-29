package ha.chi.neo.ui.theme;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * 居中弹窗、底部卡片与锚定小菜单统一纯血 Android / Material 2 官方原版动效（彻底零回弹）：
 * - 进场：首帧 OnPreDraw 设初态，LinearOutSlowIn (0, 0, 0.2, 1) 零闪屏柔顺落稳；
 * - 退场：SmoothDialog 拦截交互关闭，FastOutLinearIn (0.4, 0, 1, 1) 利落离场；
 * - 全程遵循 UiMotion.enabled() 总开关，宿主销毁/离窗时立刻同步关闭，零 WindowLeaked。
 */
public final class UiOverlayAnim {
    public enum Style { DIALOG_CENTER, DIALOG_FULL, BOTTOM_SHEET, POPUP_UP, POPUP_DOWN }

    public static final long DIALOG_ENTER_MS = 220L;
    public static final long DIALOG_EXIT_MS = 140L;
    public static final long SHEET_ENTER_MS = 260L;
    public static final long SHEET_EXIT_MS = 160L;
    public static final long POPUP_ENTER_MS = 190L;
    public static final float DIALOG_ENTER_SCALE = 0.93f;
    public static final float DIALOG_EXIT_SCALE = 0.95f;
    public static final float POPUP_ENTER_SCALE = 0.93f;

    private static final int TAG_PREDRAW = 0x7F0A1911;
    private static final int TAG_AUTO_ATTACH = 0x7F0A1912;
    private static final int TAG_POPUP_UPWARD = 0x7F0A1913;

    private UiOverlayAnim() {}

    /** 创建支持丝滑退场且防连点/防泄漏的轻量 Dialog。 */
    public static Dialog createDialog(Context ctx, int themeResId) { return new SmoothDialog(ctx, themeResId); }

    /** 立即同步关闭弹窗（不播放离场动画），用于弹窗切换/取消场景避免双层背景遮罩叠加闪黑。 */
    public static void dismissImmediately(Dialog dlg) {
        if (dlg == null) return;
        UiToast.unbindDialog(dlg);
        if (dlg instanceof SmoothDialog sd) { sd.dismissImmediately(); return; }
        UiDialogDimAnim.cancel(dlg, false);
        try { dlg.dismiss(); } catch (RuntimeException ignored) { /* 宿主已销毁或窗口分离时安全忽略 */ }
    }

    /** 纯 JVM 可测：按窗口 Gravity 与宽高自动推断弹窗动效风格。 */
    public static Style resolveDialogStyle(int gravity, int layoutWidth, int layoutHeight) {
        if ((gravity & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.BOTTOM) return Style.BOTTOM_SHEET;
        boolean full = layoutWidth == ViewGroup.LayoutParams.MATCH_PARENT
            && layoutHeight == ViewGroup.LayoutParams.MATCH_PARENT;
        return full ? Style.DIALOG_FULL : Style.DIALOG_CENTER;
    }

    /** 纯 JVM 可测：底部卡片进场起始下移像素（矮卡片从底边完整升起，高卡片上限 320dp 防飞太猛）。 */
    public static float computeSheetStartY(int heightPx, float density) {
        float d = Math.max(1f, density);
        float h = heightPx > 0 ? heightPx : 180f * d;
        return Math.max(56f * d, Math.min(320f * d, h));
    }

    /** 纯 JVM 可测：底部卡片退场下滑像素（利落退出底边）。 */
    public static float computeSheetExitY(int heightPx, float density) {
        float d = Math.max(1f, density);
        float h = heightPx > 0 ? heightPx : 160f * d;
        return Math.max(48f * d, Math.min(280f * d, h));
    }

    /** 纯 JVM 可测：返回指定风格的进场与退场时长（ms）。 */
    public static long enterDurationMs(Style style) {
        if (style == Style.BOTTOM_SHEET) return SHEET_ENTER_MS;
        if (style == Style.POPUP_UP || style == Style.POPUP_DOWN) return POPUP_ENTER_MS;
        return DIALOG_ENTER_MS;
    }

    public static long exitDurationMs(Style style) { return style == Style.BOTTOM_SHEET ? SHEET_EXIT_MS : DIALOG_EXIT_MS; }

    /** 为已调用 show() 的 Dialog 内容卡片与窗口背景遮罩附加首帧零闪屏同步进场动效。 */
    public static void animateDialogEnter(Dialog dlg) {
        if (dlg == null) return;
        if (!UiMotion.enabled()) { UiDialogDimAnim.applyImmediateIfHosted(dlg); return; }
        if (resolveDialogTarget(dlg) == null) return;
        Style style = resolveDialogStyle(dlg);
        UiDialogDimAnim.prepareEnter(dlg, style);
        View target = resolveDialogTarget(dlg);
        if (target != null) animateEnter(target, style, dlg);
    }

    /** 在 PopupWindow showAtLocation 前标记展开方向（true=向上生长，false=向下展开）。 */
    public static void setPopupDirection(View content, boolean upward) {
        if (content == null) return;
        content.setTag(TAG_POPUP_UPWARD, upward);
        attachPopupAutoEnter(content);
    }

    /** 在 preparePopupWindow 统一挂接挂窗自动进场（使用真窗口 ViewTreeObserver，离窗自动清理）。 */
    public static void attachPopupAutoEnter(View content) {
        if (content == null || content.getTag(TAG_AUTO_ATTACH) instanceof View.OnAttachStateChangeListener) return;
        View.OnAttachStateChangeListener listener = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                if (!UiMotion.enabled()) return;
                boolean upward = Boolean.TRUE.equals(v.getTag(TAG_POPUP_UPWARD));
                animateEnter(v, upward ? Style.POPUP_UP : Style.POPUP_DOWN);
            }
            @Override public void onViewDetachedFromWindow(View v) {
                clearPendingPreDraw(v);
                v.animate().setListener(null).cancel();
                resetVisual(v);
            }
        };
        content.setTag(TAG_AUTO_ATTACH, listener);
        content.addOnAttachStateChangeListener(listener);
    }

    static void animateEnter(View target, Style style) { animateEnter(target, style, null); }

    private static void animateEnter(View target, Style style, Dialog dimOwner) {
        if (target == null || style == null) return;
        if (!UiMotion.enabled()) { if (dimOwner != null) UiDialogDimAnim.applyImmediateIfHosted(dimOwner); return; }
        clearPendingPreDraw(target);
        target.animate().setListener(null).cancel();
        target.setAlpha(0f);
        PendingGuard guard = new PendingGuard(target, style, dimOwner);
        target.setTag(TAG_PREDRAW, guard);
        target.addOnAttachStateChangeListener(guard);
        ViewTreeObserver vto = target.getViewTreeObserver();
        if (vto != null && vto.isAlive()) vto.addOnPreDrawListener(guard);
        else guard.runNow();
    }

    private static void runEnterMotion(View v, Style style) {
        float d = v.getResources() != null ? Math.max(1f, v.getResources().getDisplayMetrics().density) : 1f;
        int w = v.getWidth(), h = v.getHeight();
        long dur = enterDurationMs(style);
        v.animate().setListener(null).cancel();
        switch (style) {
            case BOTTOM_SHEET -> {
                v.setScaleX(1f); v.setScaleY(1f);
                v.setTranslationY(computeSheetStartY(h, d)); v.setAlpha(0.25f);
                v.animate().translationY(0f).alpha(1f).setDuration(dur)
                    .setInterpolator(UiMotion.linearOutSlowIn()).start();
            }
            case DIALOG_FULL -> {
                v.setScaleX(1f); v.setScaleY(1f);
                v.setTranslationY(18f * d); v.setAlpha(0f);
                v.animate().translationY(0f).alpha(1f).setDuration(dur)
                    .setInterpolator(UiMotion.linearOutSlowIn()).start();
            }
            case POPUP_UP, POPUP_DOWN -> {
                v.setPivotX(w > 0 ? w * 0.5f : 0f);
                v.setPivotY(style == Style.POPUP_UP ? h : 0f);
                v.setScaleX(POPUP_ENTER_SCALE); v.setScaleY(POPUP_ENTER_SCALE);
                v.setTranslationY((style == Style.POPUP_UP ? 8f : -6f) * d); v.setAlpha(0f);
                v.animate().scaleX(1f).scaleY(1f).translationY(0f).alpha(1f).setDuration(dur)
                    .setInterpolator(UiMotion.linearOutSlowIn()).start();
            }
            default -> {
                v.setPivotX(w > 0 ? w * 0.5f : 0f); v.setPivotY(h > 0 ? h * 0.5f : 0f);
                v.setScaleX(DIALOG_ENTER_SCALE); v.setScaleY(DIALOG_ENTER_SCALE);
                v.setTranslationY(10f * d); v.setAlpha(0f);
                v.animate().scaleX(1f).scaleY(1f).translationY(0f).alpha(1f).setDuration(dur)
                    .setInterpolator(UiMotion.linearOutSlowIn()).start();
            }
        }
    }

    static Style resolveDialogStyle(Dialog dlg) {
        Style hosted = UiDialogDimAnim.hostedStyle(dlg);
        if (hosted != null) return hosted;
        Window w = dlg != null ? dlg.getWindow() : null;
        WindowManager.LayoutParams lp = w != null ? w.getAttributes() : null;
        return lp == null ? Style.DIALOG_CENTER : resolveDialogStyle(lp.gravity, lp.width, lp.height);
    }

    static View resolveDialogTarget(Dialog dlg) {
        Window w = dlg != null ? dlg.getWindow() : null;
        View content = w != null ? w.findViewById(android.R.id.content) : null;
        View root = content instanceof ViewGroup vg ? UiDialogScrimHost.findContentRoot(vg) : null;
        if (root == null) return null;
        return (root instanceof FrameLayout fl && fl.getBackground() == null && fl.getChildCount() == 1)
            ? fl.getChildAt(0) : root;
    }

    private static void clearPendingPreDraw(View v) {
        if (v != null && v.getTag(TAG_PREDRAW) instanceof PendingGuard g) g.detachOnly();
    }

    private static void resetVisual(View v) {
        if (v == null) return;
        v.setAlpha(1f); v.setScaleX(1f); v.setScaleY(1f); v.setTranslationY(0f);
    }

    private static final class PendingGuard implements ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        private final View target; private final Style style; private final Dialog dimOwner; private boolean done;
        PendingGuard(View target, Style style, Dialog dimOwner) { this.target = target; this.style = style; this.dimOwner = dimOwner; }
        void detachOnly() {
            done = true;
            if (target.getTag(TAG_PREDRAW) == this) target.setTag(TAG_PREDRAW, null);
            target.removeOnAttachStateChangeListener(this);
            ViewTreeObserver vto = target.getViewTreeObserver();
            if (vto != null && vto.isAlive()) vto.removeOnPreDrawListener(this);
        }
        void runNow() {
            if (done) return;
            detachOnly();
            runEnterMotion(target, style);
            if (dimOwner != null) UiDialogDimAnim.startEnter(dimOwner, enterDurationMs(style));
        }
        @Override public boolean onPreDraw() { runNow(); return true; }
        @Override public void onViewAttachedToWindow(View v) {}
        @Override public void onViewDetachedFromWindow(View v) {
            detachOnly(); v.animate().setListener(null).cancel(); resetVisual(v);
            if (dimOwner != null) UiDialogDimAnim.cancel(dimOwner, false);
        }
    }

    private static final class SmoothDialog extends Dialog implements UiDialogScrimPolicy.CancelPolicy {
        private boolean dismissing, cancelable = true, canceledOnTouchOutside;
        private View exitTarget;
        private View.OnAttachStateChangeListener exitDetachWatch;
        SmoothDialog(Context ctx, int themeResId) {
            super(ctx, themeResId);
            canceledOnTouchOutside = UiDialogScrimHost.resolveDefaultCloseOnTouchOutside(getContext());
        }
        @Override public void setCancelable(boolean flag) { cancelable = flag; super.setCancelable(flag); }
        @Override public void setCanceledOnTouchOutside(boolean cancel) {
            if (cancel && !cancelable) cancelable = true;
            canceledOnTouchOutside = cancel; super.setCanceledOnTouchOutside(cancel);
        }
        @Override public boolean canCancelOnTouchOutside() { return cancelable && canceledOnTouchOutside; }
        @Override public boolean dispatchTouchEvent(MotionEvent ev) { return dismissing || super.dispatchTouchEvent(ev); }
        void dismissImmediately() {
            UiToast.unbindDialog(this);
            View t = exitTarget != null ? exitTarget : resolveDialogTarget(this);
            clearPendingPreDraw(t);
            if (t != null) { t.animate().setListener(null).cancel(); resetVisual(t); }
            finishDismissNow();
        }
        @Override public void dismiss() {
            UiToast.unbindDialog(this);
            Activity act = ThemeAnchorBounds.unwrapActivity(getContext());
            Window w = getWindow(); View decor = w != null ? w.getDecorView() : null;
            View target = resolveDialogTarget(this);
            boolean urgent = !isShowing() || !UiMotion.enabled() || target == null || decor == null
                || !decor.isAttachedToWindow() || (act != null && (act.isFinishing() || act.isDestroyed()));
            if (dismissing || urgent) { if (urgent) finishDismissNow(); return; }
            dismissing = true; exitTarget = target;
            clearPendingPreDraw(target); target.animate().setListener(null).cancel();
            Style style = resolveDialogStyle(this);
            float d = target.getResources() != null ? Math.max(1f, target.getResources().getDisplayMetrics().density) : 1f;
            long dur = exitDurationMs(style);
            UiDialogDimAnim.startExit(this, dur);
            exitDetachWatch = new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override public void onViewDetachedFromWindow(View v) {
                    v.removeOnAttachStateChangeListener(this);
                    target.animate().setListener(null).cancel();
                    UiDialogDimAnim.cancel(SmoothDialog.this, false);
                }
            };
            target.addOnAttachStateChangeListener(exitDetachWatch);
            AnimatorListenerAdapter end = new AnimatorListenerAdapter() {
                private boolean completed;
                @Override public void onAnimationEnd(Animator a) { done(); }
                @Override public void onAnimationCancel(Animator a) { done(); }
                private void done() { if (!completed) { completed = true; finishDismissNow(); } }
            };
            if (style == Style.BOTTOM_SHEET) {
                target.animate().translationY(computeSheetExitY(target.getHeight(), d)).alpha(0f)
                    .setDuration(dur).setInterpolator(UiMotion.fastOutLinearIn()).setListener(end).start();
            } else if (style == Style.DIALOG_FULL) {
                target.animate().translationY(14f * d).alpha(0f)
                    .setDuration(dur).setInterpolator(UiMotion.fastOutLinearIn()).setListener(end).start();
            } else {
                target.setPivotX(target.getWidth() * 0.5f); target.setPivotY(target.getHeight() * 0.5f);
                target.animate().scaleX(DIALOG_EXIT_SCALE).scaleY(DIALOG_EXIT_SCALE).translationY(8f * d).alpha(0f)
                    .setDuration(dur).setInterpolator(UiMotion.fastOutLinearIn()).setListener(end).start();
            }
        }
        private void finishDismissNow() {
            dismissing = false; UiDialogDimAnim.cancel(this, false);
            View t = exitTarget; exitTarget = null;
            View.OnAttachStateChangeListener watch = exitDetachWatch; exitDetachWatch = null;
            if (t != null) {
                if (watch != null) t.removeOnAttachStateChangeListener(watch);
                t.animate().setListener(null).cancel(); resetVisual(t);
            }
            try { super.dismiss(); } catch (RuntimeException ignored) { /* 宿主已销毁或窗口分离时安全忽略 */ }
        }
    }
}
