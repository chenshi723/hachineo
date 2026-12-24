package ha.chi.neo.ui.theme;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Rect;
import android.view.View;
import android.widget.PopupWindow;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.function.BiFunction;

/**
 * 锚定浮动菜单可见安全区计算、窗口存活守卫与自动退场生命周期辅助（供 ThemeAnchorMenu 复用，纯 JVM 可测几何边界）。
 */
public final class ThemeAnchorBounds {
    public record VisibleBounds(int left, int top, int right, int bottom) {
        public int width() { return Math.max(0, right - left); }
        public int height() { return Math.max(0, bottom - top); }
    }

    /**
     * 保留调用方 OnDismissListener 与内部清理监听的轻量 PopupWindow 子类，
     * 避免 showAnchored 注册 detach/layout 清理逻辑时覆盖托管器（DialogHolder / DialogHost）的退场回调。
     */
    static final class ManagedPopupWindow extends PopupWindow {
        private OnDismissListener userListener;
        private Runnable internalCleanup;
        private ThemeDialogControls.ActionGate actionGate;

        ManagedPopupWindow(View contentView, int width, int height, boolean focusable) {
            super(contentView, width, height, focusable);
            super.setOnDismissListener(this::dispatchDismiss);
        }

        @Override public void setOnDismissListener(OnDismissListener listener) {
            userListener = listener;
            super.setOnDismissListener(this::dispatchDismiss);
        }

        void setInternalCleanup(Runnable cleanup) {
            internalCleanup = cleanup;
            super.setOnDismissListener(this::dispatchDismiss);
        }

        void setActionGate(ThemeDialogControls.ActionGate gate) {
            actionGate = gate;
            super.setOnDismissListener(this::dispatchDismiss);
        }

        private void dispatchDismiss() {
            if (actionGate != null) actionGate.cancel();
            Runnable cleanup = internalCleanup;
            internalCleanup = null;
            if (cleanup != null) cleanup.run();
            OnDismissListener ul = userListener;
            if (ul != null) ul.onDismiss();
        }
    }

    private ThemeAnchorBounds() {}

    public static Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        int hops = 0;
        while (cur instanceof ContextWrapper cw && !(cur instanceof Activity) && hops++ < 16) {
            Context base = cw.getBaseContext();
            if (base == null || base == cur) break;
            cur = base;
        }
        return cur instanceof Activity a ? a : null;
    }

    static boolean isAnchorWindowUsable(View anchor) {
        if (anchor == null || !anchor.isAttachedToWindow() || anchor.getWindowToken() == null) return false;
        Activity act = unwrapActivity(anchor.getContext());
        return act == null || (!act.isFinishing() && !act.isDestroyed());
    }

    static VisibleBounds readVisibleBounds(View anchor, int winW, int winH) {
        Rect rect = new Rect();
        int[] rootLoc = new int[2];
        try {
            anchor.getWindowVisibleDisplayFrame(rect);
            View root = anchor.getRootView();
            if (root != null) root.getLocationOnScreen(rootLoc);
        } catch (RuntimeException ignored) { /* 桩环境或未挂窗视图回退全窗区域 */ }
        VisibleBounds base = resolveVisibleBounds(
            rect.left, rect.top, rect.right, rect.bottom, rootLoc[0], rootLoc[1], winW, winH);
        try {
            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(anchor);
            if (rootInsets != null) {
                Insets bars = rootInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars()
                        | WindowInsetsCompat.Type.displayCutout()
                        | WindowInsetsCompat.Type.ime());
                return intersectInsets(base, bars.left, bars.top, bars.right, bars.bottom, winW, winH);
            }
        } catch (RuntimeException ignored) { /* 桩环境或低版本窗口无 insets 时沿用 displayFrame */ }
        return base;
    }

    /** 纯 JVM 可测：将 systemBars/displayCutout/ime 内边距叠裁到可见区（适配 ADJUST_NOTHING 软键盘）。 */
    public static VisibleBounds intersectInsets(
        VisibleBounds base, int insetL, int insetT, int insetR, int insetB, int winW, int winH
    ) {
        int safeW = Math.max(1, winW);
        int safeH = Math.max(1, winH);
        int l = Math.max(base.left(), Math.max(0, insetL));
        int t = Math.max(base.top(), Math.max(0, insetT));
        int r = Math.min(base.right(), safeW - Math.max(0, insetR));
        int b = Math.min(base.bottom(), safeH - Math.max(0, insetB));
        return (r > l && b > t) ? new VisibleBounds(l, t, r, b) : base;
    }

    /**
     * 纯 JVM 可测：将屏幕坐标的 visibleDisplayFrame 平移到根视图窗口坐标系并裁切在 [0, 0, winW, winH] 内；
     * 若输入矩形为空或裁切后退化（如测试环境/未布局态），安全回退为整个窗口。
     */
    public static VisibleBounds resolveVisibleBounds(
        int frameL, int frameT, int frameR, int frameB,
        int rootScreenX, int rootScreenY, int winW, int winH
    ) {
        int safeW = Math.max(1, winW);
        int safeH = Math.max(1, winH);
        if (frameR <= frameL || frameB <= frameT) return new VisibleBounds(0, 0, safeW, safeH);
        int l = Math.max(0, frameL - rootScreenX);
        int t = Math.max(0, frameT - rootScreenY);
        int r = Math.min(safeW, frameR - rootScreenX);
        int b = Math.min(safeH, frameB - rootScreenY);
        if (r <= l || b <= t) return new VisibleBounds(0, 0, safeW, safeH);
        return new VisibleBounds(l, t, r, b);
    }

    /** 纯 JVM 可测：按可见安全区宽度收敛浮窗卡片宽，防止分屏窄窗水平裁切。 */
    public static int clampCardWidth(int cardW, VisibleBounds bounds, int marginPx) {
        int safeW = Math.max(1, bounds.width() - Math.max(0, marginPx) * 2);
        return Math.max(1, Math.min(Math.max(1, cardW), safeW));
    }

    /** 纯 JVM 可测：按可见安全区高度收敛浮窗卡片高，防止矮屏或软键盘下纵向溢出。 */
    public static int clampCardHeight(int maxH, VisibleBounds bounds, int marginPx) {
        int safeH = Math.max(1, bounds.height() - Math.max(0, marginPx) * 2);
        return Math.max(1, Math.min(Math.max(1, maxH), safeH));
    }

    /** 纯 JVM 可测：扣除外部阴影留白后的窗口坐标严格 >= 0，避免负坐标偏移。 */
    public static int computeWindowOffset(int cardPosPx, int shadowPadPx) {
        return Math.max(0, cardPosPx - Math.max(0, shadowPadPx));
    }

    /** 纯 JVM 可测：菜单项动作单次守卫包装（即使调用方 actionGuard == null 仍阻断连点双触发）。 */
    public static Runnable wrapMenuAction(
        PopupWindow pop, Runnable action, ThemeDialogControls.ActionGate gate,
        BiFunction<PopupWindow, Runnable, Runnable> actionGuard
    ) {
        Runnable guarded = actionGuard != null
            ? actionGuard.apply(pop, action)
            : () -> {
                ThemeDialogControls.safeDismiss(pop);
                if (action != null) action.run();
            };
        return () -> {
            if (gate != null && !gate.claim()) return;
            if (guarded != null) guarded.run();
        };
    }

    /** 纯 JVM 可测：在可见安全区 [bounds.left..right, bounds.top..bottom] 内计算浮窗左上角坐标。 */
    public static ThemeAnchorMenu.AnchorPos computeAnchorPopupPositionInBounds(
        int anchorX, int anchorY, int anchorW, int anchorH,
        int popW, int popH, VisibleBounds bounds, int marginPx, int gapPx
    ) {
        return computeAnchorPopupPositionInBounds(
            anchorX, anchorY, anchorW, anchorH, popW, popH, bounds, marginPx, gapPx, false);
    }

    /** 纯 JVM 可测：在可见安全区 [bounds.left..right, bounds.top..bottom] 内计算浮窗左上角坐标（含 RTL 对称）。 */
    public static ThemeAnchorMenu.AnchorPos computeAnchorPopupPositionInBounds(
        int anchorX, int anchorY, int anchorW, int anchorH,
        int popW, int popH, VisibleBounds bounds, int marginPx, int gapPx, boolean isRtl
    ) {
        int m = Math.max(0, marginPx);
        int g = Math.max(0, gapPx);
        int safeL = bounds.left() + m;
        int safeR = bounds.right() - m;
        int maxX = Math.max(safeL, safeR - popW);
        int rawX;
        if (anchorW > 0 && anchorW < popW) {
            rawX = isRtl ? anchorX : (anchorX + anchorW - popW);
        } else {
            int indent = Math.min(m, Math.max(0, anchorW - popW));
            rawX = isRtl ? (anchorX + anchorW - popW - indent) : (anchorX + indent);
        }
        int x = Math.max(safeL, Math.min(rawX, maxX));

        int safeTop = bounds.top() + m;
        int safeBottom = bounds.bottom() - m;
        int maxY = Math.max(safeTop, safeBottom - popH);
        int belowY = anchorY + anchorH + g;
        int aboveY = anchorY - popH - g;
        int belowClamped = Math.max(safeTop, belowY);
        if (belowClamped + popH <= safeBottom) {
            return new ThemeAnchorMenu.AnchorPos(x, belowClamped, false);
        }
        if (aboveY >= safeTop && aboveY + popH <= safeBottom) {
            return new ThemeAnchorMenu.AnchorPos(x, aboveY, true);
        }
        int spaceAbove = anchorY - g - safeTop;
        int spaceBelow = safeBottom - (anchorY + anchorH + g);
        boolean flip = spaceAbove > spaceBelow;
        return new ThemeAnchorMenu.AnchorPos(x, Math.max(safeTop, Math.min(flip ? aboveY : belowY, maxY)), flip);
    }

    /**
     * 挂载自清理的 detach 与根窗尺寸变化监听：锚点摘除、旋转、分屏缩放或软键盘改变窗口尺寸时自动收起浮窗，
     * 并在弹窗 dismiss 时完整注销监听防止内存泄漏。
     */
    static Runnable attachLifecycleGuards(PopupWindow pop, View anchor) {
        View root = anchor.getRootView();
        int initW = root != null ? root.getWidth() : 0;
        int initH = root != null ? root.getHeight() : 0;
        final boolean[] cleaned = { false };
        final View.OnAttachStateChangeListener[] attachRef = new View.OnAttachStateChangeListener[1];
        final View.OnLayoutChangeListener[] layoutRef = new View.OnLayoutChangeListener[1];
        Runnable cleanup = () -> {
            if (cleaned[0]) return;
            cleaned[0] = true;
            if (attachRef[0] != null) anchor.removeOnAttachStateChangeListener(attachRef[0]);
            if (root != null && layoutRef[0] != null) root.removeOnLayoutChangeListener(layoutRef[0]);
        };
        attachRef[0] = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) {
                cleanup.run();
                dismissQuietly(pop);
            }
        };
        anchor.addOnAttachStateChangeListener(attachRef[0]);
        if (root != null) {
            layoutRef[0] = (v, l, t, r, b, ol, ot, or, ob) -> {
                int curW = r - l, curH = b - t;
                int prevW = or - ol, prevH = ob - ot;
                if ((initW > 0 && curW != initW) || (initH > 0 && curH != initH)
                        || (prevW > 0 && curW != prevW) || (prevH > 0 && curH != prevH)) {
                    cleanup.run();
                    dismissQuietly(pop);
                }
            };
            root.addOnLayoutChangeListener(layoutRef[0]);
        }
        if (pop instanceof ManagedPopupWindow mp) {
            mp.setInternalCleanup(cleanup);
        } else {
            pop.setOnDismissListener(cleanup::run);
        }
        return cleanup;
    }

    private static void dismissQuietly(PopupWindow pop) { ThemeDialogControls.safeDismiss(pop); }
}
