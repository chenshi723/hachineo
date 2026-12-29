package ha.chi.neo.ui.chat.core;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import ha.chi.neo.ui.theme.ThemeAnchorBounds;

/** 灯箱全屏透明窗口与深色遮罩系统栏外观配置辅助。 */
final class LightboxWindowHelper {
    private LightboxWindowHelper() {}

    @SuppressWarnings("deprecation")
    static void configureWindow(Window win, ChatLightboxDialog.WindowConfigSpec spec) {
        if (win == null || spec == null) return;
        View decor = win.getDecorView();
        win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        decor.setPadding(0, 0, 0, 0);
        decor.setElevation(0f);
        View content = win.findViewById(android.R.id.content);
        if (content != null && content.getParent() instanceof View parent) {
            parent.setFitsSystemWindows(false);
        }
        win.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        win.addFlags(spec.windowFlags());
        if (spec.dimBehind()) {
            win.setDimAmount(spec.dimAmount());
        } else {
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            win.setDimAmount(0f);
        }
        win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        win.setStatusBarColor(Color.TRANSPARENT);
        win.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            win.setStatusBarContrastEnforced(false);
            win.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(false);
        } else {
            decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        WindowManager.LayoutParams wlp = win.getAttributes();
        wlp.width = WindowManager.LayoutParams.MATCH_PARENT;
        wlp.height = WindowManager.LayoutParams.MATCH_PARENT;
        wlp.gravity = Gravity.NO_GRAVITY;
        if (Build.VERSION.SDK_INT >= 30) {
            wlp.setFitInsetsTypes(0);
            wlp.setFitInsetsSides(0);
        }
        if (Build.VERSION.SDK_INT >= 28 && spec.cutoutMode() != 0) {
            wlp.layoutInDisplayCutoutMode = spec.cutoutMode();
        }
        win.setAttributes(wlp);
        applyDarkBackdropBars(win, null);
    }

    static void applyDarkBackdropBars(Window win) {
        applyDarkBackdropBars(win, null);
    }

    @SuppressWarnings("deprecation")
    static void applyDarkBackdropBars(Window win, Configuration liveConfig) {
        if (win == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ic = win.getInsetsController();
            if (ic == null) return;
            ic.setSystemBarsAppearance(0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            Activity act = ThemeAnchorBounds.unwrapActivity(win.getContext());
            if (act != null) {
                Configuration cfg = liveConfig != null
                    ? liveConfig
                    : (act.getResources() != null ? act.getResources().getConfiguration() : null);
                boolean hideByCfg = cfg != null && ChatLightboxDialog.shouldHideStatusBarForConfig(
                    cfg.orientation, cfg.screenHeightDp, act.isInMultiWindowMode());
                View actDecor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
                WindowInsets actInsets = liveConfig == null && actDecor != null ? actDecor.getRootWindowInsets() : null;
                boolean hide = hideByCfg || (actInsets != null && !actInsets.isVisible(WindowInsets.Type.statusBars()));
                if (hide) {
                    ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    ic.hide(WindowInsets.Type.statusBars());
                } else if (liveConfig != null) {
                    ic.show(WindowInsets.Type.statusBars());
                }
            }
            return;
        }
        View decor = win.getDecorView();
        if (decor != null) {
            int lightMask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            decor.setSystemUiVisibility(decor.getSystemUiVisibility() & ~lightMask);
        }
    }
}
