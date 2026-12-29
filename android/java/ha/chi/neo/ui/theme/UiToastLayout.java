package ha.chi.neo.ui.theme;

import android.os.Build;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;

/** UiToast 位置几何与系统安全区读取助手（保持 UiToast.java ≤ 300 行且核心公式纯 JVM 可测）。 */
final class UiToastLayout {
    private UiToastLayout() {}

    static int computeTopOffsetPx(int topInsetPx, float density, float scaledDensity) {
        float d = density > 0f ? density : 1f, sd = scaledDensity > 0f ? scaledDensity : d;
        return Math.max(0, topInsetPx) + Math.max(Math.round(62f * d), Math.round(36f * sd) + Math.round(24f * d));
    }

    /** 底部居中悬浮偏移：贴合底部系统安全区（含软键盘）并在约 50dp 底部操作栏之上留出 14dp 呼吸间距。 */
    static int computeBottomOffsetPx(int bottomInsetPx, float density) {
        float d = density > 0f ? density : 1f;
        return Math.max(0, bottomInsetPx) + Math.round(64f * d);
    }

    static int computeMaxWidthPx(int rootWidthPx, float density) {
        float d = density > 0f ? density : 1f;
        if (rootWidthPx <= 0) return Math.round(320f * d);
        int avail = rootWidthPx - Math.round(40f * d);
        if (avail <= 0) return Math.max(1, rootWidthPx);
        return Math.min(Math.round(380f * d), Math.max(Math.min(rootWidthPx, Math.round(180f * d)), avail));
    }

    static int topSystemInsetPx(View root) {
        WindowInsets wi = root.getRootWindowInsets();
        return wi == null ? -1 : insetTopFrom(wi);
    }

    static int bottomSystemInsetPx(View root) {
        WindowInsets wi = root.getRootWindowInsets();
        return wi == null ? -1 : insetBottomFrom(wi);
    }

    @SuppressWarnings("deprecation")
    static int insetTopFrom(WindowInsets wi) {
        if (wi == null) return 0;
        if (Build.VERSION.SDK_INT >= 30) return Api30.topInsetPx(wi);
        if (Build.VERSION.SDK_INT >= 28) return Api28.topInsetPx(wi);
        return wi.getSystemWindowInsetTop();
    }

    @SuppressWarnings("deprecation")
    static int insetBottomFrom(WindowInsets wi) {
        if (wi == null) return 0;
        if (Build.VERSION.SDK_INT >= 30) return Api30.bottomInsetPx(wi);
        return wi.getSystemWindowInsetBottom();
    }

    private static final class Api30 {
        static int topInsetPx(WindowInsets wi) {
            return wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).top;
        }
        static int bottomInsetPx(WindowInsets wi) {
            return wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime()).bottom;
        }
    }

    private static final class Api28 {
        @SuppressWarnings("deprecation")
        static int topInsetPx(WindowInsets wi) {
            int sys = wi.getSystemWindowInsetTop();
            DisplayCutout dc = wi.getDisplayCutout();
            return dc == null ? sys : Math.max(sys, dc.getSafeInsetTop());
        }
    }
}
