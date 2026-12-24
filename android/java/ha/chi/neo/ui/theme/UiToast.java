package ha.chi.neo.ui.theme;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * 顶部轻量浮层提示胶囊（替代系统底部白色大 Toast）：
 * - 优先锚定于栈顶可见 Dialog / 覆层宿主，无弹窗时锚定于 Activity 内容层，不被全屏弹层遮盖；
 * - 跟随应用内 NativeTheme / SkinRules（深浅色、圆角/描边、轻投影一致）；
 * - 单实例复用：连发平滑续播无闪烁，仅非 Activity 上下文回退系统 Toast。
 */
public final class UiToast {
    public static final long DURATION_SHORT_MS = 2100L;
    public static final long DURATION_LONG_MS = 3400L;
    private static final int TAG_TOAST_HOLDER = 0x7F0A1931;
    private static final int TAG_OVERLAY_BOUND = 0x7F0A1932;
    private static final List<WeakReference<Object>> OVERLAYS = new ArrayList<>();
    private static final class Main { static final Handler HANDLER = new Handler(Looper.getMainLooper()); }

    private UiToast() {}

    public static void show(Context ctx, CharSequence msg) { show(ctx, null, msg, DURATION_SHORT_MS); }
    public static void showLong(Context ctx, CharSequence msg) { show(ctx, null, msg, DURATION_LONG_MS); }
    public static void show(Context ctx, NativeTheme theme, CharSequence msg) { show(ctx, theme, msg, DURATION_SHORT_MS); }
    public static void showLong(Context ctx, NativeTheme theme, CharSequence msg) { show(ctx, theme, msg, DURATION_LONG_MS); }

    public static void show(Context ctx, NativeTheme theme, CharSequence msg, long durationMs) {
        if (ctx == null || msg == null) return;
        String text = msg.toString().trim();
        if (text.isEmpty()) return;
        long dur = Math.max(800L, durationMs);
        runMain(() -> showOnMain(ctx, theme, text, dur));
    }

    /** 绑定 Dialog 到活跃覆层栈，窗口 detach 时自动清理弱引用，确保弹窗内 Toast 始终位于顶层。 */
    public static void bindDialog(Dialog dialog) {
        if (dialog != null) runMain(() -> pushOverlay(dialog, dialog.getWindow() == null ? null : dialog.getWindow().getDecorView(), true));
    }

    /** 注册自定义覆层宿主（如 PopupWindow 根容器），detach 或反注册时自动移出。 */
    public static void registerOverlayHost(ViewGroup host) {
        if (host != null) runMain(() -> pushOverlay(host, host, false));
    }

    public static void unregisterOverlayHost(ViewGroup host) {
        if (host != null) runMain(() -> removeOverlay(host));
    }

    /** 纯 JVM 可测：计算避开状态栏/刘海与大字号上下文条/Banner 的顶部偏移像素。 */
    public static int computeTopOffsetPx(int topInsetPx, float density, float scaledDensity) {
        float d = density > 0f ? density : 1f, sd = scaledDensity > 0f ? scaledDensity : d;
        return Math.max(0, topInsetPx) + Math.max(Math.round(62f * d), Math.round(36f * sd) + Math.round(24f * d));
    }

    /** 纯 JVM 可测：按容器宽度计算胶囊最大宽度像素（上限放宽至 380dp）。 */
    public static int computeMaxWidthPx(int rootWidthPx, float density) {
        float d = density > 0f ? density : 1f;
        if (rootWidthPx <= 0) return Math.round(320f * d);
        int avail = rootWidthPx - Math.round(40f * d);
        if (avail <= 0) return Math.max(1, rootWidthPx);
        return Math.min(Math.round(380f * d), Math.max(Math.min(rootWidthPx, Math.round(180f * d)), avail));
    }

    private static void runMain(Runnable task) {
        if (Looper.myLooper() == Looper.getMainLooper()) task.run();
        else Main.HANDLER.post(task);
    }

    private static void pushOverlay(Object target, View attachView, boolean repushOnAttach) {
        removeOverlay(target);
        OVERLAYS.add(new WeakReference<>(target));
        if (attachView != null && !Boolean.TRUE.equals(attachView.getTag(TAG_OVERLAY_BOUND))) {
            attachView.setTag(TAG_OVERLAY_BOUND, Boolean.TRUE);
            WeakReference<Object> ref = new WeakReference<>(target);
            attachView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {
                    Object o = ref.get();
                    if (repushOnAttach && o != null) { removeOverlay(o); OVERLAYS.add(new WeakReference<>(o)); }
                }
                @Override public void onViewDetachedFromWindow(View v) { removeOverlay(ref.get()); }
            });
        }
    }

    private static void removeOverlay(Object target) {
        for (int i = OVERLAYS.size() - 1; i >= 0; i--) {
            Object o = OVERLAYS.get(i).get();
            if (o == null || o == target) OVERLAYS.remove(i);
        }
    }

    private static OverlayTarget findActiveOverlayRoot() {
        for (int i = OVERLAYS.size() - 1; i >= 0; i--) {
            Object o = OVERLAYS.get(i).get();
            if (o == null) { OVERLAYS.remove(i); continue; }
            boolean isDialog = o instanceof Dialog;
            View v = isDialog ? (((Dialog) o).isShowing() && ((Dialog) o).getWindow() != null ? ((Dialog) o).getWindow().getDecorView() : null)
                : (o instanceof ViewGroup h ? h : null);
            if (v == null || !v.isAttachedToWindow() || v.getWindowVisibility() != View.VISIBLE) continue;
            FrameLayout fl = v.findViewById(android.R.id.content) instanceof FrameLayout c ? c : (v instanceof FrameLayout f ? f : null);
            if (fl != null) return new OverlayTarget(fl, isDialog);
        }
        return null;
    }

    private static void showOnMain(Context ctx, NativeTheme providedTheme, String text, long durationMs) {
        Activity act = findActivity(ctx);
        if (act != null && (act.isFinishing() || act.isDestroyed())) return;
        OverlayTarget overlay = findActiveOverlayRoot();
        FrameLayout root = overlay != null ? overlay.root : null;
        if (root == null && act != null && act.findViewById(android.R.id.content) instanceof FrameLayout fl) root = fl;
        if (root == null) {
            if (act == null) {
                Context app = ctx.getApplicationContext();
                Toast.makeText(app != null ? app : ctx, text,
                    durationMs >= DURATION_LONG_MS ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            }
            return;
        }
        NativeTheme theme = providedTheme != null ? providedTheme : NativeTheme.defaultTheme(act != null ? act : root.getContext());
        getOrCreate(root, theme).show(root, theme, text, durationMs, overlay != null, overlay != null && overlay.isDialog);
    }

    private static Holder getOrCreate(FrameLayout root, NativeTheme theme) {
        if (root.getTag(TAG_TOAST_HOLDER) instanceof Holder h && h.view.getParent() == root) return h;
        Holder h = new Holder(root.getContext(), theme);
        root.addView(h.view, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        root.setTag(TAG_TOAST_HOLDER, h);
        return h;
    }

    private static Activity findActivity(Context ctx) {
        Context cur = ctx;
        for (int depth = 0; cur != null && depth < 12; depth++) {
            if (cur instanceof Activity a) return a;
            if (cur instanceof ContextWrapper cw) cur = cw.getBaseContext();
            else break;
        }
        return null;
    }

    private static int topSystemInsetPx(View root) {
        WindowInsets wi = root.getRootWindowInsets();
        return wi == null ? -1 : insetTopFrom(wi);
    }

    @SuppressWarnings("deprecation")
    private static int insetTopFrom(WindowInsets wi) {
        if (wi == null) return 0;
        if (Build.VERSION.SDK_INT >= 30) return Api30.topInsetPx(wi);
        if (Build.VERSION.SDK_INT >= 28) return Api28.topInsetPx(wi);
        return wi.getSystemWindowInsetTop();
    }

    private static final class Api30 {
        static int topInsetPx(WindowInsets wi) {
            return wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).top;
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

    private record OverlayTarget(FrameLayout root, boolean isDialog) {}

    private static final class Holder {
        final TextView view;
        private final GradientDrawable bg = new GradientDrawable();
        private Runnable pendingHide;
        private boolean showing;
        private int gen;

        Holder(Context ctx, NativeTheme theme) {
            view = new TextView(ctx);
            view.setBackground(bg); view.setGravity(Gravity.CENTER); view.setMaxLines(4);
            view.setEllipsize(TextUtils.TruncateAt.END); view.setIncludeFontPadding(false);
            view.setClickable(false); view.setFocusable(false); view.setVisibility(View.GONE);
            view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { /* 无额外订阅 */ }
                @Override public void onViewDetachedFromWindow(View v) {
                    gen++; showing = false; cancelPendingHide();
                    view.setOnApplyWindowInsetsListener(null); view.animate().cancel();
                }
            });
            applyTheme(theme);
        }

        private void cancelPendingHide() {
            if (pendingHide != null) { Main.HANDLER.removeCallbacks(pendingHide); pendingHide = null; }
        }

        private void applyTheme(NativeTheme theme) {
            SkinRules rules = theme.tokens.rules;
            bg.setColor(theme.tokens.bg2);
            bg.setCornerRadius(theme.dpF(12f));
            bg.setStroke(theme.borderPx(1f), theme.tokens.border);
            view.setTextColor(theme.fg); view.setTypeface(theme.uiTypeface);
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            view.setPadding(theme.dp(14), theme.dp(8), theme.dp(14), theme.dp(8));
            ThemeDialogHelper.applyLowElevation(view, theme.dpF(4f),
                SkinVisuals.cardShadowColor(rules, theme.dark));
        }

        private void applyMargins(FrameLayout root, NativeTheme theme, boolean fromOverlay, boolean isDialog, int topInsetPx) {
            if (!(view.getLayoutParams() instanceof FrameLayout.LayoutParams lp)) return;
            DisplayMetrics dm = view.getResources().getDisplayMetrics();
            float sd = theme.scaledDensity > 0f ? theme.scaledDensity : (dm != null ? dm.scaledDensity : theme.density);
            int rh = root.getHeight();
            boolean floatDialog = fromOverlay && isDialog && topInsetPx <= 0 && dm != null && rh > 0 && rh < dm.heightPixels - theme.dp(80);
            boolean compactHost = fromOverlay && !isDialog && rh > 0 && rh < theme.dp(460);
            int top = floatDialog ? theme.dp(10) : (compactHost ? (Math.max(0, topInsetPx) + theme.dp(8)) : computeTopOffsetPx(topInsetPx, theme.density, sd));
            if (fromOverlay && rh > 0) top = Math.min(top, Math.max(theme.dp(8), rh - theme.dp(56)));
            int side = theme.dp(20);
            if (lp.topMargin != top || lp.leftMargin != side || lp.rightMargin != side) {
                lp.topMargin = top; lp.leftMargin = side; lp.rightMargin = side; view.setLayoutParams(lp);
            }
        }

        @SuppressWarnings("deprecation")
        void show(FrameLayout root, NativeTheme theme, String text, long durationMs, boolean fromOverlay, boolean isDialog) {
            final int myGen = ++gen;
            cancelPendingHide(); view.setOnApplyWindowInsetsListener(null); view.animate().cancel();
            applyTheme(theme);
            view.setMaxWidth(computeMaxWidthPx(root.getWidth(), theme.density));
            int rawInset = topSystemInsetPx(root);
            applyMargins(root, theme, fromOverlay, isDialog, Math.max(0, rawInset));
            if (rawInset < 0 || root.getWidth() <= 0) {
                view.setOnApplyWindowInsetsListener((v, insets) -> {
                    v.setOnApplyWindowInsetsListener(null);
                    if (gen == myGen) {
                        applyMargins(root, theme, fromOverlay, isDialog, insetTopFrom(insets));
                        if (root.getWidth() > 0) view.setMaxWidth(computeMaxWidthPx(root.getWidth(), theme.density));
                    }
                    return insets;
                });
                view.requestApplyInsets();
                root.post(() -> {
                    if (gen != myGen) return;
                    int latest = topSystemInsetPx(root);
                    if (latest >= 0) applyMargins(root, theme, fromOverlay, isDialog, latest);
                    if (root.getWidth() > 0) view.setMaxWidth(computeMaxWidthPx(root.getWidth(), theme.density));
                });
            }
            view.setText(text); view.bringToFront();
            boolean wasShowing = showing && view.getVisibility() == View.VISIBLE;
            showing = true; view.setVisibility(View.VISIBLE); view.announceForAccessibility(text);
            if (!UiMotion.enabled()) {
                view.setAlpha(1f); view.setTranslationY(0f);
            } else if (wasShowing) {
                if (view.getAlpha() < 0.99f || Math.abs(view.getTranslationY()) > 0.5f) {
                    view.animate().alpha(1f).translationY(0f).setDuration(110L).setListener(null).start();
                } else { view.setAlpha(1f); view.setTranslationY(0f); }
            } else {
                view.setAlpha(0f); view.setTranslationY(-theme.dpF(6f));
                view.animate().alpha(1f).translationY(0f).setDuration(130L).setListener(null).start();
            }
            pendingHide = () -> { pendingHide = null; if (gen == myGen) hide(); };
            Main.HANDLER.postDelayed(pendingHide, durationMs);
        }

        private void hide() {
            if (!showing && view.getVisibility() != View.VISIBLE) return;
            if (!UiMotion.enabled()) { showing = false; view.setVisibility(View.GONE); return; }
            final int myGen = gen;
            view.animate().alpha(0f).translationY(-view.getResources().getDisplayMetrics().density * 4f)
                .setDuration(160L).withEndAction(() -> {
                    if (gen == myGen) { showing = false; view.setVisibility(View.GONE); view.setTranslationY(0f); view.setAlpha(1f); }
                }).start();
        }
    }
}
