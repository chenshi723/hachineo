package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiColorTokens;

/**
 * 回收站页低饱和细描边视觉规范（纯 JVM 可测令牌 + 卡片/胶囊按钮/元信息渲染助手）。
 * 保持原三行卡片结构与交互不变，浅/深色双适配，避免实心刺眼色块与手写体裁切。
 */
public final class TrashUiStyle {
    public enum ButtonVariant { RESTORE, BACK, DANGER }
    public enum DialogButtonVariant { CANCEL, DANGER, PRIMARY }

    public record ButtonPalette(int fill, int pressedFill, int stroke, int text) {}

    public static final int PAGE_SIDE_DP = 14;
    public static final int CARD_GAP_DP = 10;
    public static final float CARD_CORNER_DP = 14f;
    public static final int CARD_PAD_V_DP = 13;
    public static final int CARD_PAD_H_DP = 15;
    public static final float TITLE_SP = 15f;
    public static final float META_SP = 12.5f;
    public static final int META_BTN_GAP_DP = 11;
    public static final int BTN_HEIGHT_DP = 30;
    public static final float BTN_CORNER_DP = 999f;
    public static final int BTN_PAD_H_DP = 14;
    public static final int BTN_PAD_V_DP = 4;
    public static final float BTN_TEXT_SP = 12.5f;
    public static final int BTN_GAP_DP = 8;
    public static final int BTN_WEIGHT = 500;
    public static final float TITLE_LINE_MULT = 1.25f;
    public static final float META_LINE_MULT = 1.35f;
    public static final float HINT_LINE_MULT = 1.4f;
    public static final int CONFIRM_DIALOG_WIDTH_DP = 360;
    public static final int DLG_BTN_HEIGHT_DP = 32;
    public static final int DLG_BTN_PAD_H_DP = 15;
    public static final float DLG_BTN_TEXT_SP = 13f;

    public static final int LIGHT_CARD_BG = UiColorTokens.TRASH_LIGHT_CARD_BG;
    public static final int LIGHT_CARD_BORDER = UiColorTokens.TRASH_LIGHT_CARD_BORDER;
    public static final int LIGHT_TITLE_COLOR = UiColorTokens.TRASH_LIGHT_TITLE;
    public static final int LIGHT_META_COLOR = UiColorTokens.TRASH_LIGHT_META;
    public static final int LIGHT_DOT_COLOR = UiColorTokens.TRASH_LIGHT_DOT;

    private static final ButtonPalette LIGHT_RESTORE = fromTokens(UiColorTokens.TRASH_LIGHT_RESTORE);
    private static final ButtonPalette LIGHT_BACK = fromTokens(UiColorTokens.TRASH_LIGHT_BACK);
    private static final ButtonPalette LIGHT_DANGER = fromTokens(UiColorTokens.TRASH_LIGHT_DANGER);

    private static final ButtonPalette DARK_RESTORE = fromTokens(UiColorTokens.TRASH_DARK_RESTORE);
    private static final ButtonPalette DARK_BACK = fromTokens(UiColorTokens.TRASH_DARK_BACK);
    private static final ButtonPalette DARK_DANGER = fromTokens(UiColorTokens.TRASH_DARK_DANGER);

    private static final ButtonPalette LIGHT_DLG_CANCEL = fromTokens(UiColorTokens.TRASH_LIGHT_DLG_CANCEL);
    private static final ButtonPalette LIGHT_DLG_DANGER = fromTokens(UiColorTokens.TRASH_LIGHT_DLG_DANGER);
    private static final ButtonPalette DARK_DLG_CANCEL = fromTokens(UiColorTokens.TRASH_DARK_DLG_CANCEL);
    private static final ButtonPalette DARK_DLG_DANGER = fromTokens(UiColorTokens.TRASH_DARK_DLG_DANGER);

    private static ButtonPalette fromTokens(UiColorTokens.PillColors c) {
        return new ButtonPalette(c.fill(), c.pressedFill(), c.stroke(), c.text());
    }

    private static volatile Typeface cachedMediumBase, cachedMediumTf;

    private TrashUiStyle() {}

    public static ButtonPalette buttonPalette(ButtonVariant variant, boolean dark) {
        ButtonVariant v = variant == null ? ButtonVariant.BACK : variant;
        return switch (v) {
            case RESTORE -> dark ? DARK_RESTORE : LIGHT_RESTORE;
            case DANGER -> dark ? DARK_DANGER : LIGHT_DANGER;
            case BACK -> dark ? DARK_BACK : LIGHT_BACK;
        };
    }

    public static ButtonPalette dialogButtonPalette(DialogButtonVariant variant, boolean dark) {
        DialogButtonVariant v = variant == null ? DialogButtonVariant.CANCEL : variant;
        return switch (v) {
            case DANGER -> dark ? DARK_DLG_DANGER : LIGHT_DLG_DANGER;
            case PRIMARY -> dark ? DARK_RESTORE : LIGHT_RESTORE;
            case CANCEL -> dark ? DARK_DLG_CANCEL : LIGHT_DLG_CANCEL;
        };
    }

    public static int cardBgColor(ThemeTokens tokens, boolean dark) {
        return dark ? SkinPageMetrics.panelBgColor(tokens, true) : LIGHT_CARD_BG;
    }

    public static int cardBorderColor(ThemeTokens tokens, boolean dark) {
        return dark ? tokens.borderSubtle : LIGHT_CARD_BORDER;
    }

    public static int titleColor(ThemeTokens tokens, boolean dark) {
        return dark ? tokens.fg : LIGHT_TITLE_COLOR;
    }

    public static int metaColor(ThemeTokens tokens, boolean dark) {
        return dark ? tokens.fg3Decor : LIGHT_META_COLOR;
    }

    public static int dotColor(ThemeTokens tokens, boolean dark) {
        return dark ? ThemeTokens.withAlpha(tokens.fg3Decor, 0x80) : LIGHT_DOT_COLOR;
    }

    static void applyCardChrome(View card, NativeTheme t, GradientDrawable gd) {
        if (card == null || t == null || gd == null) return;
        gd.setColor(cardBgColor(t.tokens, t.dark));
        gd.setCornerRadius(t.dpF(CARD_CORNER_DP));
        gd.setStroke(t.borderPx(1f), cardBorderColor(t.tokens, t.dark));
        card.setBackground(gd);
        int ph = t.dp(CARD_PAD_H_DP), pv = t.dp(CARD_PAD_V_DP);
        card.setPadding(ph, pv, ph, pv);
    }

    static void setBottomMargin(View v, int bottomPx) {
        if (v != null && v.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams lp
                && lp.bottomMargin != bottomPx) {
            lp.bottomMargin = bottomPx;
            v.setLayoutParams(lp);
        }
    }

    static TextView addModeBtn(android.widget.LinearLayout row, NativeTheme t, ButtonVariant v, Runnable fn) {
        TextView b = makeButton(row.getContext(), t, "", v, fn);
        int wc = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
        row.addView(b, SessionsListAdapter.llp(wc, wc, row.getChildCount() > 0 ? t.dp(BTN_GAP_DP) : 0, 0, 0, 0));
        return b;
    }

    static TextView makeTitle(Context ctx, NativeTheme t) {
        TextView tv = SessionsListAdapter.tv(ctx, t, TITLE_SP, true, titleColor(t.tokens, t.dark));
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    static TextView makeButton(Context ctx, NativeTheme t, String label, ButtonVariant variant, Runnable onClick) {
        TextView btn = new TextView(ctx);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setIncludeFontPadding(false);
        btn.setGravity(Gravity.CENTER);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setStateListAnimator(null);
        styleButton(btn, t, label, variant, true);
        if (onClick != null) btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    static void styleButton(TextView btn, NativeTheme t, String label, ButtonVariant variant, boolean enabled) {
        if (btn == null || t == null) return;
        if (label != null) btn.setText(label);
        ButtonPalette p = buttonPalette(variant, t.dark);
        int minH = t.dp(BTN_HEIGHT_DP), ph = t.dp(BTN_PAD_H_DP), pv = t.dp(BTN_PAD_V_DP);
        btn.setMinHeight(minH);
        btn.setMinimumHeight(minH);
        btn.setPadding(ph, pv, ph, pv);
        btn.setBackground(ThemeDialogControls.makePressableBg(
            p.fill(), p.pressedFill(), t.borderPx(1f), p.stroke(), t.dpF(BTN_CORNER_DP)));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(BTN_TEXT_SP));
        btn.setTypeface(mediumTypeface(t));
        btn.setTextColor(p.text());
        btn.setEnabled(enabled);
        btn.setAlpha(enabled ? 1f : 0.45f);
    }

    static void styleDialogButton(TextView btn, NativeTheme t, DialogButtonVariant variant) {
        if (btn == null || t == null) return;
        ButtonPalette p = dialogButtonPalette(variant, t.dark);
        int h = t.dp(DLG_BTN_HEIGHT_DP), ph = t.dp(DLG_BTN_PAD_H_DP);
        btn.setMinHeight(h);
        btn.setMinimumHeight(h);
        btn.setPadding(ph, 0, ph, 0);
        if (btn.getLayoutParams() != null) {
            btn.getLayoutParams().height = h;
            btn.setLayoutParams(btn.getLayoutParams());
        }
        btn.setBackground(ThemeDialogControls.makePressableBg(
            p.fill(), p.pressedFill(), t.borderPx(1f), p.stroke(), t.dpF(BTN_CORNER_DP)));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(DLG_BTN_TEXT_SP));
        btn.setTypeface(mediumTypeface(t));
        btn.setTextColor(p.text());
    }

    static void hideDialogCloseButton(android.view.ViewGroup header) {
        if (header == null) return;
        for (int i = 0; i < header.getChildCount(); i++) {
            View ch = header.getChildAt(i);
            if (ch instanceof android.widget.ImageView) ch.setVisibility(View.GONE);
        }
    }

    static void styleTitle(TextView tv, NativeTheme t) {
        if (tv == null || t == null) return;
        tv.setIncludeFontPadding(true);
        tv.setLineSpacing(0f, TITLE_LINE_MULT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(TITLE_SP));
        tv.setTypeface(t.uiBoldTypeface);
        tv.setTextColor(titleColor(t.tokens, t.dark));
    }

    static void styleMeta(TextView tv, NativeTheme t) {
        if (tv == null || t == null) return;
        tv.setIncludeFontPadding(true);
        tv.setLineSpacing(0f, META_LINE_MULT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(META_SP));
        tv.setTypeface(t.uiTypeface);
        tv.setTextColor(metaColor(t.tokens, t.dark));
    }

    static void styleHint(TextView tv, NativeTheme t) {
        if (tv == null || t == null) return;
        tv.setIncludeFontPadding(true);
        tv.setLineSpacing(0f, HINT_LINE_MULT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(META_SP));
        tv.setTypeface(t.uiTypeface);
        tv.setTextColor(metaColor(t.tokens, t.dark));
    }

    static CharSequence formatMeta(String left, String right, NativeTheme t) {
        String l = left == null ? "" : left, r = right == null ? "" : right;
        String sep = " · ";
        SpannableStringBuilder sb = new SpannableStringBuilder(l).append(sep).append(r);
        int start = l.length(), end = start + sep.length();
        sb.setSpan(new ForegroundColorSpan(dotColor(t.tokens, t.dark)), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    private static Typeface mediumTypeface(NativeTheme t) {
        Typeface base = t.uiTypeface;
        if (base == null) return Typeface.DEFAULT;
        if (base == cachedMediumBase && cachedMediumTf != null) return cachedMediumTf;
        Typeface resolved = base;
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                Typeface med = Typeface.create(base, BTN_WEIGHT, false);
                if (med != null) resolved = med;
            } catch (Throwable ignored) { /* 低版本或自定义字体创建失败时回落常规字重 */ }
        }
        cachedMediumBase = base;
        cachedMediumTf = resolved;
        return resolved;
    }
}
