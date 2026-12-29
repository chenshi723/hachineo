package ha.chi.neo.ui.theme;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.PopupWindow;
import android.widget.ScrollView;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

/**
 * 零装饰性动效弹窗与浮窗辅助类（SPEC 1.6：通过 @anim/no_window_anim 彻底剥离入退场与窗口动画，零 ha.chi.neo.R 引用）。
 */
public final class ThemeDialogHelper {
    private ThemeDialogHelper() {}

    private static int resolveStyleId(Context ctx, String styleName) {
        if (ctx == null || ctx.getResources() == null) return 0;
        try { return ctx.getResources().getIdentifier(styleName, "style", ctx.getPackageName()); }
        catch (Exception ignored) { /* 桩环境或资源缺失时回退默认值 */ return 0; }
    }

    public static int resolveNoAnimDialogTheme(Context ctx, boolean dark) {
        int id = resolveStyleId(ctx, dark ? "NoAnimDialogDark" : "NoAnimDialogLight");
        return id != 0 ? id : NativeTheme.resolveAlertDialogTheme(dark);
    }

    public static int resolveNoAnimFullscreenDialogTheme(Context ctx) {
        int id = resolveStyleId(ctx, "NoAnimFullscreenDialog");
        return id != 0 ? id : resolveNoAnimDialogTheme(ctx, true);
    }

    public static int resolveNoWindowAnimStyle(Context ctx) {
        if (ctx == null || ctx.getResources() == null) return 0;
        try { return ctx.getResources().getIdentifier("NoWindowAnim", "style", ctx.getPackageName()); }
        catch (Exception ignored) { /* 桩环境或资源缺失时返回 0（不写入动画 style） */ return 0; }
    }

    static boolean isAlertDialog(Dialog dlg) { return dlg instanceof AlertDialog; }

    public static AlertDialog.Builder alertBuilder(Context ctx, NativeTheme theme) {
        boolean dark = theme != null && theme.dark;
        return new AlertDialog.Builder(ctx, resolveNoAnimDialogTheme(ctx, dark));
    }

    public static Dialog createDialog(Context ctx, int themeResId) {
        return UiOverlayAnim.createDialog(ctx, themeResId);
    }

    public static void dismissImmediately(Dialog dlg) {
        UiOverlayAnim.dismissImmediately(dlg);
    }

    public static void setPopupDirection(PopupWindow pop, boolean upward) {
        if (pop != null) UiOverlayAnim.setPopupDirection(pop.getContentView(), upward);
    }

    public static void showZeroAnim(Dialog dlg) {
        showZeroAnim(dlg, null);
    }

    private static Activity findHostActivity(Context ctx) {
        Context cur = ctx;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (cur instanceof Activity a) return a;
            if (cur instanceof ContextWrapper cw) cur = cw.getBaseContext();
            else break;
        }
        return null;
    }

    public static void showZeroAnim(Dialog dlg, DialogInterface.OnShowListener extraListener) {
        if (dlg == null) return;
        Activity hostAct = findHostActivity(dlg.getContext());
        if (hostAct != null && (hostAct.isFinishing() || hostAct.isDestroyed())) return;
        stripWindowAnimations(dlg);
        dlg.setOnShowListener(d -> {
            stripWindowAnimations(dlg);
            if (dlg instanceof AlertDialog ad) disableDialogButtonAnimators(ad);
            disableDialogOverscroll(dlg);
            if (extraListener != null) extraListener.onShow(d);
        });
        try { dlg.show(); }
        catch (WindowManager.BadTokenException ignored) { /* Activity 销毁竞态，安全放弃展示 */ return; }
        stripWindowAnimations(dlg);
        if (dlg instanceof AlertDialog ad) disableDialogButtonAnimators(ad);
        disableDialogOverscroll(dlg);
        UiOverlayAnim.animateDialogEnter(dlg);
    }

    public static void stripWindowAnimations(Dialog dlg) {
        if (dlg == null) return;
        Window w = dlg.getWindow();
        if (w == null) return;
        int animId = resolveNoWindowAnimStyle(dlg.getContext());
        if (animId != 0) {
            WindowManager.LayoutParams lp = w.getAttributes();
            if (lp != null && lp.windowAnimations == animId) return;
            w.setWindowAnimations(animId);
            lp = w.getAttributes();
            if (lp != null && lp.windowAnimations != animId) {
                lp.windowAnimations = animId;
                w.setAttributes(lp);
            }
        }
    }

    public static void preparePopupWindow(PopupWindow pop) {
        if (pop == null) return;
        applyPopupAnim(pop, pop.getContentView() != null ? pop.getContentView().getContext() : null);
    }

    public static void preparePopupWindow(PopupWindow pop, Context ctx, Drawable bg) {
        preparePopupWindow(pop, ctx, bg, 0f);
    }

    public static void preparePopupWindow(PopupWindow pop, Context ctx, Drawable bg, float elevationPx) {
        if (pop == null) return;
        Context resolved = ctx != null ? ctx
            : (pop.getContentView() != null ? pop.getContentView().getContext() : null);
        pop.setBackgroundDrawable(bg != null ? bg : new ColorDrawable(Color.TRANSPARENT));
        pop.setOutsideTouchable(true);
        pop.setFocusable(true);
        pop.setElevation(0f);
        applyPopupAnim(pop, resolved);
    }

    private static void applyPopupAnim(PopupWindow pop, Context ctx) {
        int animId = resolveNoWindowAnimStyle(ctx);
        if (animId != 0) pop.setAnimationStyle(animId);
        if (Build.VERSION.SDK_INT >= 23) { pop.setEnterTransition(null); pop.setExitTransition(null); }
        UiOverlayAnim.attachPopupAutoEnter(pop.getContentView());
    }

    public static void applyLightShadow(View v, float elevationPx, int shadowColor) {
        if (v == null) return;
        v.setElevation(0f);
    }

    /** Opt in only where a stationary component needs a small, tinted shadow. */
    public static void applyLowElevation(View v, float elevationPx, int shadowColor) {
        v.setElevation(Build.VERSION.SDK_INT >= 28 ? Math.max(0f, elevationPx) : 0f);
        if (Build.VERSION.SDK_INT >= 28 && elevationPx > 0f) {
            v.setOutlineAmbientShadowColor(shadowColor);
            v.setOutlineSpotShadowColor(shadowColor);
        }
    }

    /** Read-only details and appearance controls should not black out the workspace. */
    public static void softenDetailDialog(Dialog dlg, NativeTheme theme) {
        Window window = dlg.getWindow();
        if (window != null && theme != null && theme.tokens.rules.isMinimal() && !theme.dark) {
            if (!UiDialogDimAnim.updateTargetDimIfHosted(dlg, 0.18f)) {
                window.setDimAmount(0.18f);
            }
        }
    }

    public static void prepareBottomSheetDialog(Dialog dlg) {
        prepareBottomSheetDialog(dlg, 0.24f);
    }

    public static void prepareBottomSheetDialog(Dialog dlg, float dimAmount) {
        if (dlg == null) return;
        stripWindowAnimations(dlg);
        if (UiDialogDimAnim.isScrimHosted(dlg)) {
            UiDialogDimAnim.updateTargetDim(dlg, dimAmount);
            if (dlg instanceof AlertDialog ad) disableDialogButtonAnimators(ad);
            return;
        }
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            WindowCompat.setDecorFitsSystemWindows(w, false);
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                w.setNavigationBarContrastEnforced(false);
            }
            View decor = w.getDecorView();
            if (decor != null) {
                int vis = decor.getSystemUiVisibility();
                decor.setSystemUiVisibility(vis
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
            w.setSoftInputMode(Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                : WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            if (dimAmount > 0f) {
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                if (!UiDialogDimAnim.updateTargetDimIfAnimating(dlg, dimAmount)) {
                    w.setDimAmount(dimAmount);
                }
            } else {
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp != null) {
                    lp.dimAmount = 0f;
                    w.setAttributes(lp);
                }
            }
        }
        if (dlg instanceof AlertDialog ad) {
            disableDialogButtonAnimators(ad);
        }
    }

    public static void applyBottomSheetInsets(View sheetContent) {
        if (sheetContent == null) return;
        final int padL = sheetContent.getPaddingLeft();
        final int padT = sheetContent.getPaddingTop();
        final int padR = sheetContent.getPaddingRight();
        final int minPadB = sheetContent.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(sheetContent, (v, insets) -> {
            int types = WindowInsetsCompat.Type.navigationBars()
                | WindowInsetsCompat.Type.displayCutout();
            if (Build.VERSION.SDK_INT >= 30) {
                types |= WindowInsetsCompat.Type.ime();
            }
            Insets bars = insets.getInsets(types);
            int padB = Math.max(minPadB, bars.bottom);
            if (v.getPaddingLeft() != padL || v.getPaddingTop() != padT
                || v.getPaddingRight() != padR || v.getPaddingBottom() != padB) {
                v.setPadding(padL, padT, padR, padB);
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(sheetContent);
    }

    public static void disableButtonEffects(View... views) {
        if (views == null) return;
        for (View v : views) {
            if (v == null) continue;
            v.setStateListAnimator(null);
        }
    }

    public static void disableDialogButtonAnimators(AlertDialog dlg) {
        if (dlg == null) return;
        Button pos = dlg.getButton(DialogInterface.BUTTON_POSITIVE);
        Button neg = dlg.getButton(DialogInterface.BUTTON_NEGATIVE);
        Button neu = dlg.getButton(DialogInterface.BUTTON_NEUTRAL);
        disableButtonEffects(pos, neg, neu);
    }

    public static void disableDialogOverscroll(Dialog dlg) {
        if (dlg == null) return;
        if (dlg instanceof AlertDialog ad && ad.getListView() != null) ad.getListView().setOverScrollMode(View.OVER_SCROLL_NEVER);
        Window w = dlg.getWindow();
        if (w != null && w.getDecorView() != null) disableTreeOverscroll(w.getDecorView());
    }

    private static void disableTreeOverscroll(View v) {
        if (v == null) return;
        if (v instanceof ScrollView) { v.setOverScrollMode(View.OVER_SCROLL_NEVER); v.setVerticalScrollBarEnabled(false); }
        else if (v instanceof HorizontalScrollView) { v.setOverScrollMode(View.OVER_SCROLL_NEVER); v.setHorizontalScrollBarEnabled(false); }
        else if (v instanceof AbsListView) v.setOverScrollMode(View.OVER_SCROLL_NEVER);
        if (v instanceof ViewGroup vg) {
            for (int i = 0, n = vg.getChildCount(); i < n; i++) disableTreeOverscroll(vg.getChildAt(i));
        }
    }
}
