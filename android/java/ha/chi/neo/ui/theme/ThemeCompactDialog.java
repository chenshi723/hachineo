package ha.chi.neo.ui.theme;

import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 4 皮肤轻卡片确认/输入/提示弹窗原语（与 FormControlsKit.GoldenDialog.compact 保持一致，
 * 供 ui/web、ui/drawer、ui/composer 等不依赖 ui/widgets 的子包统一替代系统原生 AlertDialog）。
 */
public final class ThemeCompactDialog {
    public static final int DEFAULT_WIDTH_DP = 420;
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Dialog dialog;
    private final NativeTheme theme;
    private final LinearLayout header, body, footer;
    private final ThemeDialogControls.ActionGate gate = new ThemeDialogControls.ActionGate();
    private EditText autoFocusInput;

    private ThemeCompactDialog(Context ctx, NativeTheme theme, String title, int maxWidthDp) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        this.theme = t;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        boolean wide = isWideScreen(dm.widthPixels, t.density);
        SkinRules rules = t.tokens.rules;

        dialog = ThemeDialogHelper.createDialog(ctx, ThemeDialogHelper.resolveNoAnimDialogTheme(ctx, t.dark));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true); dialog.setCanceledOnTouchOutside(true);
        dialog.setOnCancelListener(d -> gate.cancel());

        FrameLayout outer = new FrameLayout(ctx);
        outer.setClipChildren(false); outer.setClipToPadding(false);

        BoundedCard card = new BoundedCard(ctx, maxWidthDp, t.density);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(t.bg); cardBg.setCornerRadius(t.dpF(SkinPageMetrics.dialogCornerDp(rules)));
        int strokeW = t.borderPx(SkinPageMetrics.dialogStrokeDp(rules));
        cardBg.setStroke(strokeW, strokeW > 0 ? t.border : 0);
        card.setBackground(cardBg); card.setClipToOutline(true);
        ThemeDialogHelper.applyLowElevation(card, t.dpF(10f), SkinVisuals.cardShadowColor(rules, t.dark));
        outer.addView(card, new FrameLayout.LayoutParams(WC, WC, Gravity.CENTER));

        int padH = t.dp(wide ? 21 : 16);
        header = buildHeader(ctx, t, title, padH);
        card.content.addView(header, new LinearLayout.LayoutParams(MP, WC));

        ScrollView scroll = new ScrollView(ctx);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL); body.setPadding(padH, t.dp(4), padH, t.dp(16));
        scroll.addView(body, new ViewGroup.LayoutParams(MP, WC));
        card.bodyHost = scroll;
        card.content.addView(scroll, new LinearLayout.LayoutParams(MP, WC));

        footer = new LinearLayout(ctx);
        footer.setOrientation(LinearLayout.HORIZONTAL); footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        footer.setPadding(padH, t.dp(2), padH, t.dp(16)); footer.setVisibility(View.GONE);
        card.content.addView(footer, new LinearLayout.LayoutParams(MP, WC));

        dialog.setContentView(outer); UiToast.bindDialog(dialog);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WC, WC); w.setGravity(Gravity.CENTER);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        ThemeDialogHelper.softenDetailDialog(dialog, t);
    }

    public static ThemeCompactDialog create(Context ctx, NativeTheme theme, String title) {
        return new ThemeCompactDialog(ctx, theme, title, DEFAULT_WIDTH_DP);
    }

    public Dialog dialog() { return dialog; }
    public LinearLayout body() { return body; }
    public NativeTheme theme() { return theme; }

    public void setHeaderBadge(String iconName, int toneColor) {
        if (iconName == null || iconName.isEmpty()) return;
        header.addView(ThemeDialogControls.makeIconBadge(dialog.getContext(), theme, iconName, toneColor), 0);
    }

    public void addMessage(CharSequence message) {
        TextView msg = ThemeDialogControls.makeText(dialog.getContext(), theme, 14f, false, theme.fgSub);
        msg.setLineSpacing(theme.dpF(4f), 1f);
        msg.setText(message == null ? "" : message);
        body.addView(msg, new LinearLayout.LayoutParams(MP, WC));
    }

    private LinearLayout buildHeader(Context ctx, NativeTheme t, String title, int padH) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(padH, t.dp(16), t.dp(12), t.dp(8));
        TextView tv = ThemeDialogControls.makeText(ctx, t, 17f, true, t.fg);
        tv.setText(title == null ? "" : title);
        tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
        ImageView closeBtn = ThemeDialogControls.makeCircleIconButton(
            ctx, t, "ic_close", UiCopy.close(), t.fgMuted, 8, this::cancelAndDismiss);
        closeBtn.setFocusableInTouchMode(false);
        row.addView(closeBtn, new LinearLayout.LayoutParams(t.dp(34), t.dp(34)));
        return row;
    }

    private void cancelAndDismiss() { gate.cancel(); ThemeDialogControls.safeDismiss(dialog); }

    public static boolean isWideScreen(int widthPx, float density) {
        return widthPx / Math.max(1f, density) >= SkinPageMetrics.SETTINGS_BREAKPOINT_DP;
    }

    public static int computeCardWidthPx(int screenWidthPx, float density, int maxWidthDp) {
        float d = Math.max(1f, density);
        int minDp = isWideScreen(screenWidthPx, d) ? 320 : 280;
        return Math.max(1, Math.min(screenWidthPx - Math.round(32f * d), Math.round(Math.max(minDp, maxWidthDp) * d)));
    }

    public static int computeMaxHeightPx(int cardW, int screenH, int vMargin) {
        return Math.min(Math.max(1, screenH - vMargin), Math.round(cardW * SkinPageMetrics.GOLDEN_RATIO));
    }

    /** 纯 JVM 可测：BoundedCard 总高度严格 <= cap（chromeH >= cap 时整卡进 ScrollView，绝不裁切底栏按钮）。 */
    public static int computeBoundedCardHeight(int capPx, int chromePx, int bodyNaturalPx) {
        int safeCap = Math.max(1, capPx), safeChrome = Math.max(0, chromePx), safeBody = Math.max(0, bodyNaturalPx);
        return safeChrome < safeCap ? (safeChrome + Math.min(safeBody, safeCap - safeChrome)) : safeCap;
    }

    public static Dialog showInfo(Context ctx, NativeTheme theme, String title, CharSequence message) {
        if (!ThemeDialogControls.isContextUsable(ctx)) return null;
        ThemeCompactDialog dlg = create(ctx, theme, title);
        dlg.addMessage(message);
        dlg.addFooterButton(UiCopy.close(), "ghost", dlg::cancelAndDismiss);
        dlg.show();
        return dlg.dialog;
    }

    public static Dialog buildConfirm(
        Context ctx, NativeTheme theme, String title, CharSequence message,
        String okLabel, boolean danger, Runnable onConfirm
    ) {
        ThemeCompactDialog dlg = create(ctx, theme, title);
        if (danger) dlg.setHeaderBadge("ic_warn", dlg.theme.errColor);
        dlg.addMessage(message);
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::cancelAndDismiss);
        dlg.addFooterButton(okLabel, danger ? "danger" : "primary", () -> {
            if (!dlg.gate.claim()) return;
            ThemeDialogControls.safeDismiss(dlg.dialog);
            if (onConfirm != null) onConfirm.run();
        });
        return dlg.dialog;
    }

    public static Dialog showConfirm(
        Context ctx, NativeTheme theme, String title, CharSequence message,
        String okLabel, boolean danger, Runnable onConfirm
    ) {
        if (!ThemeDialogControls.isContextUsable(ctx)) return null;
        Dialog dlg = buildConfirm(ctx, theme, title, message, okLabel, danger, onConfirm);
        if (ThemeDialogControls.safeShow(dlg, ctx)) UiToast.bindDialog(dlg);
        return dlg;
    }

    public static boolean isSubmittableInput(String raw) { return raw != null && !raw.trim().isEmpty(); }

    public static Dialog showInput(
        Context ctx, NativeTheme theme, String title, String initial, String hint,
        String okLabel, Predicate<String> validator, Consumer<String> onConfirm
    ) {
        if (!ThemeDialogControls.isContextUsable(ctx)) return null;
        ThemeCompactDialog dlg = create(ctx, theme, title);
        String init = initial == null ? "" : initial;
        ThemeDialogControls.InputField field = ThemeDialogControls.makeInputField(
            ctx, dlg.theme, hint != null ? hint : NativeTheme.t("请输入内容…"), init, init.length());
        dlg.body.addView(field.container, new LinearLayout.LayoutParams(MP, WC));
        dlg.autoFocusInput = field.input;
        final TextView[] okBtnRef = new TextView[1];
        Runnable submit = () -> {
            if (dlg.gate.isSettled()) return;
            String raw = field.input.getText() == null ? "" : field.input.getText().toString();
            if (!isSubmittableInput(raw) || (okBtnRef[0] != null && !okBtnRef[0].isEnabled())) return;
            String val = raw.trim();
            if (validator != null && !validator.test(val)) { field.setError(NativeTheme.t("名称无效")); return; }
            if (!dlg.gate.claim()) return;
            ThemeDialogControls.safeDismiss(dlg.dialog);
            if (onConfirm != null) onConfirm.accept(val);
        };
        field.input.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId != EditorInfo.IME_ACTION_DONE && actionId != EditorInfo.IME_ACTION_GO) return false;
            submit.run(); return true;
        });
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::cancelAndDismiss);
        TextView okBtn = dlg.addFooterButton(okLabel, "primary", submit);
        okBtnRef[0] = okBtn;
        Runnable syncOk = () -> {
            boolean ready = isSubmittableInput(field.input.getText() == null ? null : field.input.getText().toString());
            okBtn.setEnabled(ready); okBtn.setAlpha(ready ? 1f : 0.42f);
        };
        syncOk.run();
        field.input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { field.setError(""); syncOk.run(); }
        });
        dlg.show(); return dlg.dialog;
    }

    public static EditText makeStyledInput(Context ctx, NativeTheme t, String hint, String initial) {
        return ThemeDialogControls.makeStyledInput(ctx, t, hint, initial);
    }

    public TextView addFooterButton(String label, String variant, Runnable onClick) {
        footer.setVisibility(View.VISIBLE);
        TextView btn = ThemeDialogControls.makeStyledButton(dialog.getContext(), theme, label, variant, onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WC, WC);
        if (footer.getChildCount() > 0) lp.setMarginStart(theme.dp(8));
        footer.addView(btn, lp); return btn;
    }

    public void show() {
        if (!ThemeDialogControls.isContextUsable(dialog.getContext())) return;
        if (autoFocusInput != null) ThemeDialogControls.attachAutoKeyboard(dialog, autoFocusInput);
        if (ThemeDialogControls.safeShow(dialog, dialog.getContext())) UiToast.bindDialog(dialog);
    }

    private static final class BoundedCard extends FrameLayout {
        final int maxWidthDp;
        final float density;
        final LinearLayout content;
        View bodyHost;

        BoundedCard(Context ctx, int maxWidthDp, float density) {
            super(ctx);
            this.maxWidthDp = maxWidthDp; this.density = Math.max(1f, density);
            setClipChildren(false); setClipToPadding(false);
            ScrollView cardScroll = new ScrollView(ctx);
            cardScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            cardScroll.setVerticalScrollBarEnabled(false); cardScroll.setFillViewport(true);
            content = new LinearLayout(ctx); content.setOrientation(LinearLayout.VERTICAL);
            cardScroll.addView(content, new ViewGroup.LayoutParams(MP, WC));
            addView(cardScroll, new FrameLayout.LayoutParams(MP, WC));
        }

        @Override protected void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); requestLayout(); }

        @Override protected void onMeasure(int ws, int hs) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int wMode = MeasureSpec.getMode(ws), hMode = MeasureSpec.getMode(hs);
            int availW = wMode != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(ws) > 0 ? MeasureSpec.getSize(ws) : dm.widthPixels;
            int availH = hMode != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(hs) > 0 ? MeasureSpec.getSize(hs) : dm.heightPixels;
            int cardW = computeCardWidthPx(availW, density, maxWidthDp);
            int vMargin = Math.round((isWideScreen(availW, density) ? 48f : 64f) * density);
            int cap = computeMaxHeightPx(cardW, availH, vMargin);
            if (hMode != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(hs) > 0) cap = Math.min(cap, Math.max(1, MeasureSpec.getSize(hs)));
            int cardWs = MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY);
            if (bodyHost == null) { super.onMeasure(cardWs, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)); return; }
            int cws = MeasureSpec.makeMeasureSpec(Math.max(0, cardW - getPaddingLeft() - getPaddingRight()), MeasureSpec.EXACTLY);
            int chromeH = getPaddingTop() + getPaddingBottom();
            for (int i = 0; i < content.getChildCount(); i++) {
                View ch = content.getChildAt(i);
                if (ch == bodyHost || ch.getVisibility() == GONE) continue;
                int lpH = ch.getLayoutParams() != null ? ch.getLayoutParams().height : WC;
                ch.measure(cws, MeasureSpec.makeMeasureSpec(lpH >= 0 ? Math.min(cap, lpH) : cap, lpH >= 0 ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST));
                chromeH += ch.getMeasuredHeight();
            }
            int bodyCap = chromeH < cap ? (cap - chromeH) : cap;
            bodyHost.measure(cws, MeasureSpec.makeMeasureSpec(bodyCap, MeasureSpec.AT_MOST));
            int bodyNat = Math.max(0, bodyHost.getMeasuredHeight());
            if (bodyHost.getLayoutParams() != null) bodyHost.getLayoutParams().height = chromeH < cap ? Math.min(bodyCap, bodyNat) : WC;
            super.onMeasure(cardWs, MeasureSpec.makeMeasureSpec(computeBoundedCardHeight(cap, chromeH, bodyNat), MeasureSpec.EXACTLY));
        }
    }
}
