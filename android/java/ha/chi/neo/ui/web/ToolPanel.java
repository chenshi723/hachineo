package ha.chi.neo.ui.web;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

/** Native window chrome. A closed non-terminal panel always discards its content view. */
public abstract class ToolPanel extends LinearLayout {
    /** Idempotent lazy Chromium hardening entry point (safe to call before any WebView creation). */
    public static void ensureWebViewHardened() { ToolWebPane.ensureWebViewHardened(); }
    public static void setWebContentsDebuggingDesired(boolean desired) { ToolWebPane.setWebContentsDebuggingDesired(desired); }
    public static boolean isWebViewInitialized() { return ToolWebPane.isWebViewInitialized(); }
    public static boolean isWebContentsDebuggingDesired() { return ToolWebPane.isWebContentsDebuggingDesired(); }
    /** Backwards-compatible alias for explicit WebView hardening; not called on pure-native cold start. */
    public static void initializeDevProcess() { ToolWebPane.ensureWebViewHardened(); }

    // Match the web toolbar's compact actions and 20dp icon without shrinking the 44dp close hit area.
    private static final int HEADER_DP = 44;
    private static final int ACTION_DP = 36;
    private static final int ICON_DP = 19;
    protected final FrameLayout body;
    protected final LinearLayout header;
    protected NativeTheme theme;
    private final TextView title, status;
    private final ImageButton close;
    private final View headerLine;
    private boolean statusError;

    ToolPanel(Context context, NativeTheme theme, String caption, Runnable onClose) {
        super(context);
        this.theme = theme;
        setOrientation(VERTICAL);
        setClickable(true);
        header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBaselineAligned(false);
        header.setPaddingRelative(theme.dp(10), 0, theme.dp(2), 0);
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        title = label(caption);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setFocusableInTouchMode(true);
        title.setIncludeFontPadding(false);
        title.setLetterSpacing(.2f / 15f);
        header.addView(title, new LayoutParams(0, theme.dp(HEADER_DP), 1f));
        close = new ImageButton(context);
        int iconPadding = theme.dp((HEADER_DP - ICON_DP) / 2f);
        close.setPadding(iconPadding, iconPadding, iconPadding, iconPadding);
        close.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        clickTarget(close, NativeTheme.t("关闭"), onClose);
        header.addView(close, new LayoutParams(theme.dp(HEADER_DP), theme.dp(HEADER_DP)));
        headerLine = new View(context);
        addView(headerLine, new LayoutParams(LayoutParams.MATCH_PARENT, theme.borderPx(1)));
        status = label("");
        status.setPadding(theme.dp(12), theme.dp(6), theme.dp(12), theme.dp(6));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(status);
        status.setVisibility(GONE);
        body = new FrameLayout(context);
        addView(body, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        colorChrome();
    }

    protected void title(String text) { title.setText(text); }
    protected void addBelowHeader(View view) { addView(view, indexOfChild(headerLine) + 1); }
    protected void status(String text) { status(text, false); }
    protected void status(String text, boolean isError) {
        statusError = isError;
        status.setText(text);
        styleStatus();
        status.setVisibility(text.isEmpty() ? GONE : VISIBLE);
    }

    protected TextView action(String text, String desc, Runnable click) {
        TextView view = button(text, desc, click);
        header.addView(view, header.getChildCount() - 1);
        return view;
    }

    protected ImageButton iconAction(String iconName, String desc, Runnable click) {
        ImageButton btn = new ImageButton(getContext());
        int padH = theme.dp((ACTION_DP - ICON_DP) / 2f);
        int padV = theme.dp((HEADER_DP - ICON_DP) / 2f);
        btn.setPadding(padH, padV, padH, padV);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setTag(iconName);
        clickTarget(btn, desc, click);
        styleIconAction(btn);
        header.addView(btn, header.getChildCount() - 1, new LayoutParams(theme.dp(ACTION_DP), theme.dp(HEADER_DP)));
        return btn;
    }

    protected void refreshIconAction(ImageButton btn) {
        if (btn != null) styleIconAction(btn);
    }

    protected void refreshAction(TextView btn) {
        if (btn != null) styleAction(btn);
    }

    protected TextView label(String text) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setTextSize(theme.uiSp(14));
        view.setTypeface(theme.uiTypeface);
        view.setTextColor(theme.fg);
        return view;
    }

    private TextView button(String text, String desc, Runnable click) {
        TextView view = label(text);
        view.setSingleLine(true);
        view.setGravity(Gravity.CENTER);
        view.setMinimumWidth(theme.dp(ACTION_DP));
        view.setMinimumHeight(theme.dp(HEADER_DP));
        view.setPadding(theme.dp(6), 0, theme.dp(6), 0);
        clickTarget(view, desc, click);
        styleAction(view);
        return view;
    }

    private static void clickTarget(View view, String desc, Runnable click) {
        view.setContentDescription(desc);
        view.setTooltipText(desc);
        view.setFocusable(true);
        view.setOnClickListener(v -> click.run());
    }

    private void styleAction(TextView view) {
        boolean sel = view.isSelected();
        view.setTextSize(theme.uiSp(13.5f));
        view.setTypeface(sel ? theme.uiBoldTypeface : theme.uiTypeface);
        view.setTextColor(new ColorStateList(
            new int[][] { { -android.R.attr.state_enabled }, { android.R.attr.state_selected }, {} },
            new int[] { theme.tokens.fg3Decor, theme.accent, theme.fgSub }));
        view.setBackground(sel ? selectedActionBackground() : actionBackground());
    }

    private void styleIconAction(ImageButton btn) {
        String iconName = btn.getTag() instanceof String s ? s : "";
        boolean sel = btn.isSelected();
        boolean en = btn.isEnabled();
        int tint = sel ? theme.accent : (en ? theme.fgSub : theme.tokens.fg3Decor);
        if (!iconName.isEmpty()) ThemeIcons.applyTo(btn, iconName, tint);
        btn.setAlpha(en ? 1f : 0.35f);
        btn.setBackground(sel ? selectedActionBackground() : actionBackground());
    }

    private Drawable selectedActionBackground() {
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(theme.tokens.accentSoft);
        fill.setCornerRadius(theme.dpF(8f));
        InsetDrawable inset = new InsetDrawable(fill, theme.dp(2), theme.dp(5), theme.dp(2), theme.dp(5));
        var feedback = new ColorStateList(
            new int[][] { { android.R.attr.state_pressed }, { android.R.attr.state_focused }, { android.R.attr.state_hovered }, {} },
            new int[] { ThemeTokens.withAlpha(theme.accent, 38), ThemeTokens.withAlpha(theme.accent, 58),
                        ThemeTokens.withAlpha(theme.accent, 24), Color.TRANSPARENT });
        return new RippleDrawable(feedback, inset, inset);
    }

    private void styleStatus() {
        var rules = theme.tokens.rules;
        if (statusError) {
            status.setBackgroundColor(rules.errBgColor(theme.tokens, theme.dark));
            status.setTextColor(rules.errFgColor(theme.tokens, theme.dark));
        } else {
            status.setBackgroundColor(theme.tokens.bg2);
            status.setTextColor(theme.fgSub);
        }
        status.setTypeface(theme.uiTypeface);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
    }

    private RippleDrawable actionBackground() {
        var mask = new GradientDrawable();
        var tokens = theme.tokens;
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(theme.dpF(tokens.rules.isSoftTonal() ? HEADER_DP / 2f : 10f));
        var feedback = new ColorStateList(
            new int[][] { { android.R.attr.state_pressed }, { android.R.attr.state_focused }, { android.R.attr.state_hovered }, {} },
            new int[] { ThemeTokens.withAlpha(theme.fg, 26), ThemeTokens.withAlpha(theme.accent, 58),
                        ThemeTokens.withAlpha(theme.fg, 18), Color.TRANSPARENT });
        return new RippleDrawable(feedback, null, mask);
    }

    public void applyTheme(NativeTheme next) { theme = next; colorChrome(); }
    private void colorChrome() {
        setBackgroundColor(theme.bg);
        header.setBackgroundColor(theme.bg);
        headerLine.setBackgroundColor(theme.divider);
        title.setTextColor(theme.fg);
        title.setTypeface(theme.uiBoldTypeface);
        title.setTextSize(theme.uiSp(15));
        for (int i = 1; i < header.getChildCount() - 1; i++) {
            View child = header.getChildAt(i);
            if (child instanceof TextView text) {
                styleAction(text);
            } else if (child instanceof ImageButton ib) {
                styleIconAction(ib);
            }
        }
        close.setContentDescription(NativeTheme.t("关闭"));
        close.setTooltipText(close.getContentDescription());
        ThemeIcons.applyTo(close, "ic_close", theme.fgSub);
        // Clear the platform ImageButton's default background in favor of the pane's own feedback.
        close.setBackground(actionBackground());
        styleStatus();
    }

    public void focusHeader() { if (!hasFocus()) title.requestFocus(); }
    public void setHostActive(boolean active) {}
    public boolean back() { return false; }
    public abstract void destroy();
}
