package ha.chi.neo.ui.composer;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.IBinder;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.function.Consumer;

/**
 * ComposerPopups 附件菜单委托与通用面板/弹窗样式工厂。
 */
final class ComposerAttachMenuHelper {
    private static final long IME_SETTLE_TIMEOUT_MS = 320L;
    private static int pendingShowSeq;

    private ComposerAttachMenuHelper() {}

    static void cancelPendingPopupShow() {
        pendingShowSeq++;
    }

    static void clearFocusAndHideIme(Context ctx, View anchor) {
        ComposerView composer = findComposerView(anchor);
        Context resolvedCtx = ctx != null ? ctx : (anchor != null ? anchor.getContext() : null);
        Activity act = resolveActivity(resolvedCtx);
        View curFocus = act != null ? act.getCurrentFocus() : null;
        if (composer == null && curFocus != null) {
            composer = findComposerView(curFocus);
        }
        if (composer != null) {
            composer.clearIdleFocus();
        }
        if (curFocus instanceof EditText && curFocus.hasFocus()) {
            curFocus.clearFocus();
        }
        InputMethodManager imm = resolvedCtx != null ? resolvedCtx.getSystemService(InputMethodManager.class) : null;
        IBinder token = null;
        if (anchor != null && anchor.getWindowToken() != null) token = anchor.getWindowToken();
        else if (composer != null && composer.getWindowToken() != null) token = composer.getWindowToken();
        else if (curFocus != null && curFocus.getWindowToken() != null) token = curFocus.getWindowToken();
        else if (act != null && act.getWindow() != null && act.getWindow().getDecorView() != null) {
            token = act.getWindow().getDecorView().getWindowToken();
        }
        if (imm != null && token != null) {
            imm.hideSoftInputFromWindow(token, 0);
        }
    }

    static boolean isComposerImeLifted(View anchor, View composer) {
        if (composer != null && Math.abs(composer.getTranslationY()) > 0.5f) return true;
        if (anchor == null) return false;
        if (Build.VERSION.SDK_INT >= 30) {
            if (hasImeInsetApi30(anchor.getRootWindowInsets())) return true;
            if (composer != null) {
                for (ViewParent p = composer.getParent(); p instanceof View v; p = v.getParent()) {
                    if (v.getId() == android.R.id.content) break;
                    if (v.getPaddingBottom() > 0) return true;
                }
            }
            return false;
        }
        View root = anchor.getRootView();
        if (root == null || root.getHeight() <= 0) return false;
        Rect rect = new Rect();
        anchor.getWindowVisibleDisplayFrame(rect);
        if (rect.bottom <= 0) return false;
        int[] rootLoc = new int[2];
        root.getLocationOnScreen(rootLoc);
        float density = anchor.getResources() != null && anchor.getResources().getDisplayMetrics() != null
            ? Math.max(1f, anchor.getResources().getDisplayMetrics().density) : 1f;
        return (rootLoc[1] + root.getHeight()) - rect.bottom > Math.round(120f * density);
    }

    private static boolean hasImeInsetApi30(WindowInsets wi) {
        if (wi == null || Build.VERSION.SDK_INT < 30) return false;
        Insets sys = wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        Insets ime = wi.getInsets(WindowInsets.Type.ime());
        return ime.bottom > sys.bottom;
    }

    static void dismissImeAndRunWhenSettled(Context ctx, View anchor, Runnable action) {
        if (action == null) return;
        final int seq = ++pendingShowSeq;
        clearFocusAndHideIme(ctx, anchor);
        final ComposerView composer = findComposerView(anchor);
        if (anchor == null || !anchor.isAttachedToWindow() || !isComposerImeLifted(anchor, composer)) {
            action.run();
            return;
        }
        final boolean[] fired = { false };
        final ViewTreeObserver vto = anchor.getViewTreeObserver();
        final ViewTreeObserver.OnPreDrawListener[] preDrawRef = new ViewTreeObserver.OnPreDrawListener[1];
        final View.OnAttachStateChangeListener[] attachRef = new View.OnAttachStateChangeListener[1];
        final Runnable[] timeoutRef = new Runnable[1];

        final Runnable cleanup = () -> {
            if (timeoutRef[0] != null) anchor.removeCallbacks(timeoutRef[0]);
            if (attachRef[0] != null) anchor.removeOnAttachStateChangeListener(attachRef[0]);
            if (preDrawRef[0] != null) {
                ViewTreeObserver curVto = anchor.getViewTreeObserver();
                if (curVto != null && curVto.isAlive()) curVto.removeOnPreDrawListener(preDrawRef[0]);
                else if (vto != null && vto.isAlive()) vto.removeOnPreDrawListener(preDrawRef[0]);
            }
        };

        final Runnable trigger = () -> {
            if (fired[0]) return;
            fired[0] = true;
            cleanup.run();
            if (seq != pendingShowSeq || !anchor.isAttachedToWindow()) return;
            Activity act = resolveActivity(ctx != null ? ctx : anchor.getContext());
            if (act != null && (act.isFinishing() || act.isDestroyed())) return;
            action.run();
        };

        preDrawRef[0] = () -> {
            if (fired[0]) return true;
            if (seq != pendingShowSeq || !anchor.isAttachedToWindow()) {
                fired[0] = true;
                cleanup.run();
                return true;
            }
            if (!isComposerImeLifted(anchor, composer)) {
                trigger.run();
            }
            return true;
        };

        attachRef[0] = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) {
                if (!fired[0]) {
                    fired[0] = true;
                    cleanup.run();
                }
            }
        };

        timeoutRef[0] = trigger;
        anchor.addOnAttachStateChangeListener(attachRef[0]);
        if (vto != null && vto.isAlive()) {
            vto.addOnPreDrawListener(preDrawRef[0]);
        }
        anchor.postDelayed(timeoutRef[0], IME_SETTLE_TIMEOUT_MS);
    }

    private static ComposerView findComposerView(View view) {
        if (view == null) return null;
        if (view instanceof ComposerView cv) return cv;
        for (ViewParent p = view.getParent(); p instanceof View v; p = v.getParent()) {
            if (v instanceof ComposerView cv) return cv;
        }
        return null;
    }

    private static Activity resolveActivity(Context ctx) {
        Context c = ctx;
        while (c instanceof ContextWrapper cw) {
            if (c instanceof Activity a) return a;
            c = cw.getBaseContext();
        }
        return c instanceof Activity a ? a : null;
    }

    static void showAttachMenu(
        Context ctx, NativeTheme theme, View anchor, ComposerCallbacks cb,
        ComposerModels.SessionModelInfo curInfo, ComposerModels.QuotaBrief quota,
        Runnable onInsertAt, Consumer<String> onInsertCommand
    ) {
        ComposerPlusSheet.show(ctx, theme, anchor, cb, curInfo, quota, onInsertAt, onInsertCommand);
    }

    static Drawable popoverPanelBg(NativeTheme theme, int fill, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(theme.dpF(radiusDp));
        d.setStroke(theme.borderPx(1f), theme.tokens.border);
        return d;
    }

    static GradientDrawable sheetTopPanelBg(NativeTheme theme) {
        float r = theme.dpF(18f);
        GradientDrawable d = new GradientDrawable();
        d.setColor(ComposerPopups.panelColor(theme));
        d.setCornerRadii(new float[] { r, r, r, r, 0f, 0f, 0f, 0f });
        return d;
    }

    static Drawable pressableRowBg(NativeTheme theme, int activeBg, boolean active, float radiusDp) {
        float r = theme.dpF(radiusDp);
        if (active) {
            GradientDrawable d = new GradientDrawable();
            d.setColor(activeBg); d.setCornerRadius(r);
            return d;
        }
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(theme.tokens.bg3); pressed.setCornerRadius(r);
        GradientDrawable idle = new GradientDrawable();
        idle.setColor(Color.TRANSPARENT); idle.setCornerRadius(r);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[] { android.R.attr.state_pressed }, pressed);
        sld.addState(new int[] { android.R.attr.state_focused }, pressed);
        sld.addState(new int[0], idle);
        return sld;
    }

    static TextView makeUiText(Context ctx, NativeTheme theme, String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text); tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        tv.setTextColor(color); tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    static void applyAccentCursor(EditText edit, NativeTheme theme) {
        if (edit == null || theme == null) return;
        edit.setHighlightColor((theme.accent & 0x00FFFFFF) | 0x38000000);
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = new GradientDrawable();
            cursor.setShape(GradientDrawable.RECTANGLE);
            cursor.setColor(theme.accent);
            cursor.setSize(Math.max(2, Math.round(2f * theme.density)), -1);
            edit.setTextCursorDrawable(cursor);
        }
    }

    static LinearLayout makeCappedPanel(Context ctx, int capH) {
        LinearLayout panel = new LinearLayout(ctx) {
            @Override protected void onMeasure(int wSpec, int hSpec) {
                int hm = MeasureSpec.getMode(hSpec), hs = MeasureSpec.getSize(hSpec);
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(hm == MeasureSpec.UNSPECIFIED ? capH : Math.min(hs, capH), MeasureSpec.AT_MOST));
            }
        };
        panel.setOrientation(LinearLayout.VERTICAL);
        return panel;
    }

    static ImageView makeCloseIconBtn(Context ctx, NativeTheme theme, Runnable onClose) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE); iv.setContentDescription(UiCopy.close());
        iv.setClickable(true); iv.setFocusable(true); iv.setStateListAnimator(null);
        int pad = theme.dp(6); iv.setPadding(pad, pad, pad, pad);
        ThemeIcons.applyTo(iv, "ic_close", theme.fgSub); iv.setOnClickListener(v -> onClose.run());
        return iv;
    }

    static HorizontalScrollView makeSegRow(Context ctx, NativeTheme theme, LinearLayout[] troughOut) {
        LinearLayout trough = new LinearLayout(ctx);
        trough.setOrientation(LinearLayout.HORIZONTAL); trough.setGravity(Gravity.CENTER_VERTICAL);
        trough.setClipChildren(false); trough.setClipToPadding(false);
        int pad = theme.dp(2); trough.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.tokens.bg3);
        bg.setCornerRadius(theme.dpF(10f));
        trough.setBackground(bg);
        troughOut[0] = trough;
        HorizontalScrollView hs = new HorizontalScrollView(ctx);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setFillViewport(true);
        hs.setClipChildren(false);
        hs.setClipToPadding(false);
        hs.addView(trough, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return hs;
    }
}
