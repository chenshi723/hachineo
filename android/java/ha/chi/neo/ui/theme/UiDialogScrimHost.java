package ha.chi.neo.ui.theme;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

/**
 * 弹窗窗内全屏遮罩宿主（Option 1）：
 * - 在弹窗自身 Window 内挂载独立全屏黑色遮罩层（GPU View alpha 合成，0 跨进程 setDimAmount IPC）；
 * - 非全屏透明背景 SmoothDialog 自动升格为全屏边到边窗口，保留居中/底贴布局、安全区/IME 避让与外部点击取消；
 * - AlertDialog、非透明窗口背景或特殊非模态弹窗返回 null，交由调用方回落静态一次性 setDimAmount。
 */
final class UiDialogScrimHost {
    private static final int TAG_SCRIM_VIEW = 0x7F0A1915;
    private static final int TAG_HOST_SPEC = 0x7F0A1917;

    private record HostSpec(
        boolean promotedFromFloating, int origW, int origH, int origGravity, int origSoftInput, UiOverlayAnim.Style origStyle
    ) {}

    private UiDialogScrimHost() {}

    static boolean resolveDefaultCloseOnTouchOutside(Context ctx) {
        if (ctx == null) return true;
        TypedArray a = null;
        try {
            a = ctx.obtainStyledAttributes(new int[] { android.R.attr.windowCloseOnTouchOutside });
            return a.getBoolean(0, true);
        } catch (RuntimeException ignored) {
            /* 桩环境或主题缺失属性时遵循 Material Dialog 默认外部点击关闭 */
            return true;
        } finally {
            if (a != null) {
                try { a.recycle(); } catch (RuntimeException ignored) { /* 桩环境安全忽略 */ }
            }
        }
    }

    static boolean isTransparentBackground(Drawable bg) {
        return bg == null || (bg instanceof ColorDrawable cd && Color.alpha(cd.getColor()) == 0);
    }

    static boolean isScrimView(View v) { return v != null && Boolean.TRUE.equals(v.getTag(TAG_SCRIM_VIEW)); }

    /** 返回 android.R.id.content 下的真实弹窗根视图（自动跳过 scrim 并解包 ScrimContentHost）。 */
    static View findContentRoot(ViewGroup content) {
        if (content == null) return null;
        for (int i = 0, n = content.getChildCount(); i < n; i++) {
            View ch = content.getChildAt(i);
            if (isScrimView(ch)) continue;
            return (ch instanceof ScrimContentHost host && host.getChildCount() > 0) ? host.getChildAt(0) : ch;
        }
        return null;
    }

    static View install(Dialog dlg, Window w, View decor, WindowManager.LayoutParams lp, UiOverlayAnim.Style origStyle) {
        if (dlg == null || w == null || decor == null || lp == null) return null;
        FrameLayout content = w.findViewById(android.R.id.content) instanceof FrameLayout fl ? fl : null;
        if (content != null && content.getChildCount() > 0 && isScrimView(content.getChildAt(0))) {
            return content.getChildAt(0);
        }
        HostSpec saved = decor.getTag(TAG_HOST_SPEC) instanceof HostSpec hs ? hs : null;
        boolean alreadyFull = saved != null ? !saved.promotedFromFloating
            : UiDialogScrimPolicy.isAlreadyFullscreen(lp.width, lp.height);
        boolean ok = UiDialogScrimPolicy.canHostInWindowScrim(
            ThemeDialogHelper.isAlertDialog(dlg),
            content != null && content.getChildCount() > 0,
            isTransparentBackground(decor.getBackground()),
            lp.flags, alreadyFull, dlg instanceof UiDialogScrimPolicy.CancelPolicy
        );
        if (!ok) return null;

        int origW = saved != null ? saved.origW : lp.width;
        int origH = saved != null ? saved.origH : lp.height;
        int origGravity = saved != null ? saved.origGravity : lp.gravity;
        int origSoftInput = saved != null ? saved.origSoftInput : lp.softInputMode;
        UiOverlayAnim.Style resolvedStyle = saved != null ? saved.origStyle : origStyle;
        if (saved == null) {
            decor.setTag(TAG_HOST_SPEC, new HostSpec(!alreadyFull, origW, origH, origGravity, origSoftInput, resolvedStyle));
        }

        View scrim = new View(dlg.getContext());
        scrim.setBackgroundColor(Color.BLACK);
        scrim.setAlpha(0f);
        scrim.setClickable(false);
        scrim.setFocusable(false);
        scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        scrim.setTag(TAG_SCRIM_VIEW, Boolean.TRUE);

        lp.flags &= ~WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        lp.dimAmount = 0f;

        if (!alreadyFull) {
            promoteWindowEdgeToEdge(dlg, w, decor, lp);
            wrapContentWithHost(dlg, w, content, scrim, origW, origH, origGravity, origSoftInput,
                resolvedStyle == UiOverlayAnim.Style.BOTTOM_SHEET);
        } else {
            applyEdgeToEdgeWindowAttrs(lp);
            w.setAttributes(lp);
            decor.setPadding(0, 0, 0, 0);
            if (Build.VERSION.SDK_INT >= 29) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT < 30 && (lp.flags & WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) != 0) {
                applyLegacyEdgeToEdgeFlags(decor);
            }
            int mp = ViewGroup.LayoutParams.MATCH_PARENT;
            content.addView(scrim, 0, new FrameLayout.LayoutParams(mp, mp));
        }
        return scrim;
    }

    @SuppressWarnings("deprecation")
    private static void promoteWindowEdgeToEdge(Dialog dlg, Window w, View decor, WindowManager.LayoutParams lp) {
        WindowCompat.setDecorFitsSystemWindows(w, false);
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        lp.gravity = Gravity.NO_GRAVITY;
        lp.flags |= WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS;
        applyEdgeToEdgeWindowAttrs(lp);
        w.setAttributes(lp);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
            w.setNavigationBarContrastEnforced(false);
        }
        decor.setPadding(0, 0, 0, 0);
        if (Build.VERSION.SDK_INT < 30) applyLegacyEdgeToEdgeFlags(decor);
        mirrorActivityBarAppearance(dlg, w, decor);
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacyEdgeToEdgeFlags(View decor) {
        decor.setSystemUiVisibility(decor.getSystemUiVisibility()
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    private static void applyEdgeToEdgeWindowAttrs(WindowManager.LayoutParams lp) {
        lp.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR;
        if (Build.VERSION.SDK_INT >= 30) { lp.setFitInsetsTypes(0); lp.setFitInsetsSides(0); }
        if (Build.VERSION.SDK_INT >= 28 && lp.layoutInDisplayCutoutMode == 0) {
            lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
    }

    @SuppressWarnings("deprecation")
    static void mirrorActivityBarAppearance(Dialog dlg, Window w, View decor) {
        Activity act = ThemeAnchorBounds.unwrapActivity(dlg.getContext());
        Window actWin = act != null ? act.getWindow() : null;
        if (actWin == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController src = actWin.getInsetsController();
            WindowInsetsController dst = w.getInsetsController();
            if (src != null && dst != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                dst.setSystemBarsAppearance(src.getSystemBarsAppearance() & mask, mask);
                View actDecor = actWin.getDecorView();
                WindowInsets actInsets = actDecor != null ? actDecor.getRootWindowInsets() : null;
                if (actInsets != null && !actInsets.isVisible(WindowInsets.Type.statusBars())) {
                    dst.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    dst.hide(WindowInsets.Type.statusBars());
                }
            }
        } else if (actWin.getDecorView() != null) {
            int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            int vis = (decor.getSystemUiVisibility() & ~mask) | (actWin.getDecorView().getSystemUiVisibility() & mask);
            decor.setSystemUiVisibility(vis);
        }
    }

    private static void wrapContentWithHost(
        Dialog dlg, Window w, FrameLayout content, View scrim,
        int origW, int origH, int origGravity, int origSoftInput, boolean bottomSheet
    ) {
        View focused = content.findFocus();
        View dialogRoot = content.getChildAt(0);
        content.removeViewAt(0);
        ScrimContentHost host = new ScrimContentHost(dlg, dialogRoot);
        host.setClipChildren(false);
        host.setClipToPadding(false);
        int g = UiDialogScrimPolicy.resolveContentGravity(origGravity);
        host.addView(dialogRoot, new FrameLayout.LayoutParams(origW, origH, g));
        int mp = ViewGroup.LayoutParams.MATCH_PARENT;
        content.addView(scrim, 0, new FrameLayout.LayoutParams(mp, mp));
        content.addView(host, 1, new FrameLayout.LayoutParams(mp, mp));
        if (focused != null && !focused.hasFocus()) {
            try { focused.requestFocus(); } catch (RuntimeException ignored) { /* 桩环境安全忽略 */ }
        }
        ViewCompat.setOnApplyWindowInsetsListener(host, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            WindowManager.LayoutParams cur = w.getAttributes();
            int liveSoft = cur != null ? cur.softInputMode : origSoftInput;
            int[] pad = UiDialogScrimPolicy.computeHostInsetsPadding(
                bottomSheet, Build.VERSION.SDK_INT, liveSoft,
                bars.left, bars.top, bars.right, bars.bottom, ime.bottom);
            if (v.getPaddingLeft() != pad[0] || v.getPaddingTop() != pad[1]
                    || v.getPaddingRight() != pad[2] || v.getPaddingBottom() != pad[3]) {
                v.setPadding(pad[0], pad[1], pad[2], pad[3]);
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(host);
    }

    private static final class ScrimContentHost extends FrameLayout {
        private final Dialog dialog;
        private final View dialogRoot;
        private final UiDialogScrimPolicy.OutsideTouchTracker tracker = new UiDialogScrimPolicy.OutsideTouchTracker();
        private final Rect hitRect = new Rect();

        ScrimContentHost(Dialog dialog, View dialogRoot) {
            super(dialog.getContext());
            this.dialog = dialog;
            this.dialogRoot = dialogRoot;
        }

        @Override
        protected void measureChildWithMargins(
            View child, int parentWidthMeasureSpec, int widthUsed,
            int parentHeightMeasureSpec, int heightUsed
        ) {
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            int availW = MeasureSpec.getMode(parentWidthMeasureSpec) != MeasureSpec.UNSPECIFIED
                ? Math.max(0, MeasureSpec.getSize(parentWidthMeasureSpec) - getPaddingLeft() - getPaddingRight() - widthUsed) : 0;
            int availH = MeasureSpec.getMode(parentHeightMeasureSpec) != MeasureSpec.UNSPECIFIED
                ? Math.max(0, MeasureSpec.getSize(parentHeightMeasureSpec) - getPaddingTop() - getPaddingBottom() - heightUsed) : 0;
            boolean clampW = lp != null && lp.width > 0 && availW > 0 && lp.width > availW;
            boolean clampH = lp != null && lp.height > 0 && availH > 0 && lp.height > availH;
            if (clampW || clampH) {
                int cw = clampW ? MeasureSpec.makeMeasureSpec(availW, MeasureSpec.EXACTLY)
                    : getChildMeasureSpec(parentWidthMeasureSpec, getPaddingLeft() + getPaddingRight() + widthUsed, lp.width);
                int ch = clampH ? MeasureSpec.makeMeasureSpec(availH, MeasureSpec.EXACTLY)
                    : getChildMeasureSpec(parentHeightMeasureSpec, getPaddingTop() + getPaddingBottom() + heightUsed, lp.height);
                child.measure(cw, ch);
                return;
            }
            super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed, parentHeightMeasureSpec, heightUsed);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (ev == null) return false;
            boolean outside = isOutsideTarget(ev.getX(), ev.getY());
            boolean canCancel = dialog instanceof UiDialogScrimPolicy.CancelPolicy cp && cp.canCancelOnTouchOutside();
            int outcome = tracker.onTouch(ev.getActionMasked(), outside, canCancel);
            if (outcome == UiDialogScrimPolicy.TOUCH_CANCEL && dialog.isShowing()) {
                try { dialog.cancel(); } catch (RuntimeException ignored) { /* 窗口正在关闭时安全忽略 */ }
                return true;
            }
            return outcome != UiDialogScrimPolicy.TOUCH_PASS;
        }

        private boolean isOutsideTarget(float x, float y) {
            View target = (dialogRoot instanceof FrameLayout fl
                && fl.getBackground() == null && !fl.isClickable() && fl.getChildCount() == 1)
                ? fl.getChildAt(0) : dialogRoot;
            if (target == null || target.getWidth() <= 0 || target.getHeight() <= 0) return false;
            hitRect.set(0, 0, target.getWidth(), target.getHeight());
            try { offsetDescendantRectToMyCoords(target, hitRect); }
            catch (IllegalArgumentException ignored) { /* 目标节点分离时不做外部取消误判 */ return false; }
            float tx = target.getTranslationX() + (target != dialogRoot ? dialogRoot.getTranslationX() : 0f);
            float ty = target.getTranslationY() + (target != dialogRoot ? dialogRoot.getTranslationY() : 0f);
            return UiDialogScrimPolicy.isPointOutsideTransformedRect(
                x, y, hitRect.left, hitRect.top, hitRect.right, hitRect.bottom,
                tx, ty, target.getScaleX(), target.getScaleY(), target.getPivotX(), target.getPivotY());
        }
    }
}
