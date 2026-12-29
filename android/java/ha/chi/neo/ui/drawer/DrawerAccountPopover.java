package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.util.List;
import java.util.function.LongSupplier;

/** Account shortcuts anchored above the drawer footer, independently of the navigation accordion. */
public final class DrawerAccountPopover {
    /** Display-ready localized account menu item (label and small are rendered verbatim without re-translation). */
    public record Action(String label, String icon, boolean separated, boolean danger, String small, Runnable open) {
        public Action(String label, String icon, boolean separated, Runnable open) {
            this(label, icon, separated, false, "", open);
        }
    }

    private PopupWindow active;

    void dismiss() {
        PopupWindow pop = active;
        active = null;
        if (pop != null && pop.isShowing()) pop.dismiss();
    }

    void show(View anchor, NativeTheme theme, List<Action> actions) {
        show(anchor, theme, actions, 0L, null);
    }

    void show(View anchor, NativeTheme theme, List<Action> actions, long snapVersion, LongSupplier currentVersion) {
        if (active != null) { dismiss(); return; }
        if (!anchor.isShown() || !anchor.isAttachedToWindow() || actions.isEmpty()) return;
        View parent = anchor;
        while (!(parent instanceof SessionDrawerView) && parent.getParent() instanceof View next) parent = next;
        if (!(parent instanceof SessionDrawerView drawer)) return;
        int sideInset = theme.dp(8), footerGap = theme.dp(6);
        CardSpace space = cardSpace(anchor, drawer, sideInset, footerGap);
        if (space == null || !space.canShow(theme.dp(48))) return;

        Context context = anchor.getContext();
        SkinRules rules = theme.tokens.rules;
        int direction = anchor.getLayoutDirection();
        float radius = theme.dpF(rules.isSoftTonal() ? 12f : 14f);
        int stroke = theme.borderPx(1f);
        GradientDrawable face = shape(rules.isSoftTonal() ? theme.tokens.bg3 : theme.tokens.bg, radius);
        face.setStroke(stroke, rules.isSoftTonal() ? theme.tokens.borderSubtle : theme.tokens.border);

        LinearLayout rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        int padding = theme.dp(6);
        rows.setPadding(padding, padding, padding, padding);
        for (Action action : actions) {
            if (action.separated() && rows.getChildCount() > 0) {
                View separator = new View(context);
                separator.setBackgroundColor(theme.tokens.border);
                separator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    theme.borderPx(1f));
                p.setMargins(theme.dp(4), theme.dp(5), theme.dp(4), theme.dp(5));
                rows.addView(separator, p);
            }
            rows.addView(row(context, theme, action, () -> {
                    if (currentVersion != null && currentVersion.getAsLong() != snapVersion) { dismiss(); return; }
                    dismiss();
                    if (action.open() != null) action.open().run();
                }),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        ScrollView scroll = new ScrollView(context);
        scroll.setLayoutDirection(direction);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setPadding(stroke, stroke, stroke, stroke);
        if (Build.VERSION.SDK_INT >= 28) scroll.setAccessibilityPaneTitle(anchor.getContentDescription());
        if (radius > 0f) {
            scroll.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            scroll.setClipToOutline(true);
        }
        scroll.addView(rows, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.measure(View.MeasureSpec.makeMeasureSpec(space.width(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(space.height(), View.MeasureSpec.AT_MOST));
        int cardHeight = scroll.getMeasuredHeight();

        PopupWindow pop = new PopupWindow(scroll, space.width(), cardHeight, true);
        ThemeDialogHelper.preparePopupWindow(pop, context, face);
        ThemeDialogHelper.setPopupDirection(pop, true);
        pop.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        showAnchored(pop, anchor, drawer, rows.getChildAt(0), space, cardHeight, sideInset, footerGap);
    }

    private void showAnchored(PopupWindow pop, View anchor, View drawer, View firstRow, CardSpace space,
                              int cardHeight, int sideInset, int footerGap) {
        int direction = anchor.getLayoutDirection();
        View.OnAttachStateChangeListener listener = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) { if (active == pop) dismiss(); }
        };
        ViewTreeObserver observer = anchor.getViewTreeObserver();
        // An ancestor can move the drawer to another fold segment without changing the drawer's local frame.
        ViewTreeObserver.OnGlobalLayoutListener layout = () -> {
            if (active == pop && (direction != anchor.getLayoutDirection()
                    || !space.equals(cardSpace(anchor, drawer, sideInset, footerGap)))) dismiss();
        };
        Runnable cleanup = () -> {
            anchor.removeOnAttachStateChangeListener(listener);
            if (observer.isAlive()) observer.removeOnGlobalLayoutListener(layout);
            if (active == pop) active = null;
        };
        pop.setOnDismissListener(cleanup::run);
        active = pop;
        anchor.addOnAttachStateChangeListener(listener);
        observer.addOnGlobalLayoutListener(layout);
        try {
            // The clamp is in physical pixels. Set horizontal gravity once, regardless of row direction.
            pop.showAsDropDown(anchor, space.xOffset(direction == View.LAYOUT_DIRECTION_RTL, 0),
                space.yOffset(cardHeight), Gravity.LEFT);
            if (!anchor.isInTouchMode()) firstRow.requestFocus();
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException ended) {
            // A failed add can still have registered PopupWindow's own anchor listeners.
            try {
                if (pop.isShowing()) pop.dismiss();
            } finally {
                cleanup.run();
            }
        }
    }

    private static CardSpace cardSpace(View anchor, View drawer, int sideInset, int footerGap) {
        if (!anchor.isAttachedToWindow() || !anchor.isShown() || anchor.getHeight() <= 0) return null;
        Rect visible = new Rect(), pane = new Rect();
        if (!drawer.getLocalVisibleRect(pane)) return null;
        int[] location = new int[2];
        drawer.getLocationOnScreen(location);
        pane.offset(location[0], location[1]);
        anchor.getWindowVisibleDisplayFrame(visible);
        if (!visible.intersect(pane)) return null;
        anchor.getLocationOnScreen(location);
        int footerBottom = location[1] + anchor.getHeight();
        if (location[1] >= visible.bottom || footerBottom <= visible.top) return null;
        return CardSpace.above(visible.left, visible.top, visible.right, location[0], location[1],
            anchor.getWidth(), anchor.getHeight(), sideInset, footerGap);
    }

    // Screen-space face bounds, excluding the shadow. Width tracks the visible footer with no 280dp cap.
    record CardSpace(int left, int top, int right, int bottom, int anchorLeft, int anchorBottom) {
        static CardSpace above(int paneLeft, int paneTop, int paneRight, int footerLeft, int footerTop,
                               int footerWidth, int footerHeight, int sideInset, int footerGap) {
            return new CardSpace(Math.max(paneLeft, footerLeft) + sideInset, paneTop + sideInset,
                Math.min(paneRight, footerLeft + footerWidth) - sideInset, footerTop - footerGap,
                footerLeft, footerTop + footerHeight);
        }

        int width() { return right - left; }
        int height() { return bottom - top; }
        boolean canShow(int minHeight) { return width() > 0 && height() >= minHeight; }
        int xOffset(boolean rtl, int hardShadow) { return left - anchorLeft - (rtl ? hardShadow : 0); }
        int yOffset(int cardHeight) { return bottom - anchorBottom - cardHeight; }
    }

    private static View row(Context ctx, NativeTheme theme, Action action, Runnable click) {
        SkinRules rules = theme.tokens.rules;
        float radius = theme.dpF(rules.isSoftTonal() ? 8f : 9f);
        int hover = rules.isSoftTonal() ? theme.tokens.bg4 : theme.tokens.bg2;
        GradientDrawable focused = shape(hover, radius);
        focused.setStroke(theme.borderPx(2f), theme.accent);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] { android.R.attr.state_focused }, focused);
        states.addState(new int[] { android.R.attr.state_hovered }, shape(hover, radius));
        states.addState(new int[0], shape(Color.TRANSPARENT, radius));

        LinearLayout row = new LinearLayout(ctx) {
            @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        };
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(ThemeTokens.withAlpha(theme.fg, 0x1F)),
            states, shape(Color.WHITE, radius)));
        row.setDefaultFocusHighlightEnabled(false);
        row.setPaddingRelative(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        // The web's 14px label at 1.618 line-height plus 8px padding above and below.
        row.setMinimumHeight(theme.dp(39));

        int fgCol = action.danger() ? theme.errColor : theme.fg;
        int iconCol = action.danger() ? theme.errColor : theme.fgSub;
        TextView label = new TextView(ctx);
        label.setText(action.label() == null ? "" : action.label());
        label.setTextColor(fgCol);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        label.setTypeface(theme.uiTypeface);
        label.setIncludeFontPadding(false);
        label.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        Drawable icon = ThemeIcons.get(ctx, action.icon(), iconCol);
        if (icon != null) {
            int size = theme.dp(17);
            icon.setBounds(0, 0, size, size);
            label.setCompoundDrawablesRelative(icon, null, null, null);
            label.setCompoundDrawablePadding(theme.dp(10));
        }
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String small = action.small() == null ? "" : action.small().trim();
        if (!small.isEmpty()) {
            TextView badge = new TextView(ctx);
            badge.setText(small);
            badge.setTextColor(theme.fgMuted);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
            badge.setTypeface(theme.uiTypeface);
            badge.setIncludeFontPadding(false);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(theme.dp(8));
            row.addView(badge, blp);
        }

        row.setFocusable(true);
        row.setOnClickListener(v -> click.run());
        return row;
    }

    private static GradientDrawable shape(int color, float radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        return drawable;
    }
}
