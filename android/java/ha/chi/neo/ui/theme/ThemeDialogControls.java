package ha.chi.neo.ui.theme;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

/**
 * 4 皮肤紧凑弹窗共享控件原语（图标徽章、按压态背景、按钮、带清空键与内联报错的输入框、自动弹键盘）。
 */
public final class ThemeDialogControls {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private ThemeDialogControls() {}

    public static final class InputField {
        public final LinearLayout container;
        public final EditText input;
        public final TextView errorView;
        private final GradientDrawable boxBg;
        private final NativeTheme theme;
        private boolean hasError;

        InputField(LinearLayout container, EditText input, TextView errorView, GradientDrawable boxBg, NativeTheme theme) {
            this.container = container; this.input = input; this.errorView = errorView;
            this.boxBg = boxBg; this.theme = theme;
        }

        public void setError(String msg) {
            String text = msg == null ? "" : msg.trim();
            hasError = !text.isEmpty();
            errorView.setText(text);
            errorView.setVisibility(hasError ? View.VISIBLE : View.GONE);
            syncStroke();
        }

        void syncStroke() {
            boolean focused = input.hasFocus();
            int color = hasError ? theme.errColor : (focused ? theme.accent : theme.border);
            float w = (hasError || focused) ? 1.5f : 1f;
            boxBg.setStroke(theme.borderPx(w), color);
            container.invalidate();
        }
    }

    public static View makeIconBadge(Context ctx, NativeTheme t, String iconName, int toneColor) {
        FrameLayout box = new FrameLayout(ctx);
        int tint = toneColor != 0 ? toneColor : t.accent;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.sectionIconBgColor(t.tokens, tint));
        bg.setCornerRadius(t.dpF(SkinPageMetrics.sectionIconCornerDp(t.tokens.rules)));
        box.setBackground(bg);
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(iv, iconName, tint);
        box.addView(iv, new FrameLayout.LayoutParams(t.dp(17), t.dp(17), Gravity.CENTER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(t.dp(32), t.dp(32));
        lp.setMarginEnd(t.dp(10));
        box.setLayoutParams(lp);
        return box;
    }

    public static ImageView makeCircleIconButton(
        Context ctx, NativeTheme t, String icon, String desc, int tint, int padDp, Runnable onClick
    ) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        iv.setClickable(true); iv.setFocusable(true); iv.setFocusableInTouchMode(false); iv.setStateListAnimator(null);
        int p = t.dp(padDp); iv.setPadding(p, p, p, p);
        iv.setBackground(makePressableBg(Color.TRANSPARENT, ThemeTokens.withAlpha(t.fg, t.dark ? 0x1A : 0x10), 0, 0, t.dpF(999f)));
        ThemeIcons.applyTo(iv, icon, tint);
        if (onClick != null) iv.setOnClickListener(v -> onClick.run());
        return iv;
    }

    public static StateListDrawable makePressableBg(int idleCol, int pressCol, int strokePx, int strokeCol, float radPx) {
        GradientDrawable idle = new GradientDrawable();
        idle.setColor(idleCol); idle.setCornerRadius(radPx);
        if (strokePx > 0 && strokeCol != 0) idle.setStroke(strokePx, strokeCol);
        GradientDrawable press = new GradientDrawable();
        press.setColor(pressCol); press.setCornerRadius(radPx);
        if (strokePx > 0 && strokeCol != 0) press.setStroke(strokePx, strokeCol);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[] { android.R.attr.state_pressed }, press);
        sld.addState(new int[] { android.R.attr.state_focused }, press);
        sld.addState(new int[0], idle);
        return sld;
    }

    public static TextView makeText(Context ctx, NativeTheme t, float sp, boolean bold, int color) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(color);
        return tv;
    }

    public static TextView makeStyledButton(Context ctx, NativeTheme t, String label, String variant, Runnable onClick) {
        SkinRules r = t.tokens.rules;
        boolean pri = "primary".equals(variant), dan = "danger".equals(variant), sub = "subtle".equals(variant);
        int bgColor = pri ? t.tokens.accentBtn : dan ? SkinPageMetrics.errBtnBgColor(t.tokens, t.dark)
            : sub ? t.tokens.bg3 : (r.isSoftTonal() ? t.tokens.bg3 : t.bg);
        int fgColor = pri ? t.tokens.onAccent : dan ? SkinPageMetrics.onErrBtnColor(t.tokens, t.dark)
            : sub ? t.fgSub : (r.isSoftTonal() ? t.fgSub : t.fg);
        int strokePx = (!pri && !dan && !sub && !r.isSoftTonal()) ? t.borderPx(1f) : 0;
        int pressTarget = (pri || dan) ? ((r.isCrispMono() && !t.dark) || t.dark ? Color.WHITE : Color.BLACK) : t.fg;
        int pressBg = SkinRules.mixColors(bgColor, pressTarget, (pri || dan) ? 0.86f : 0.90f);
        TextView btn = makeText(ctx, t, 14f, pri || dan, fgColor);
        btn.setText(label == null ? "" : label);
        btn.setSingleLine(true); btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setGravity(Gravity.CENTER); btn.setClickable(true); btn.setFocusable(true);
        btn.setStateListAnimator(null);
        btn.setBackground(makePressableBg(bgColor, pressBg, strokePx, strokePx > 0 ? t.border : 0, t.dpF(SkinPageMetrics.buttonCornerDp(r, false))));
        btn.setPadding(t.dp(15), t.dp(9), t.dp(15), t.dp(9));
        if (onClick != null) btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    public static InputField makeInputField(Context ctx, NativeTheme t, String hint, String initial, int selectEnd) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setMinimumHeight(t.dp(44));
        box.setPadding(t.dp(12), 0, t.dp(6), 0);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        boxBg.setCornerRadius(t.dpF(10f));
        boxBg.setStroke(t.borderPx(1f), t.border);
        box.setBackground(boxBg);

        EditText input = new EditText(ctx);
        input.setBackground(null);
        input.setSingleLine(true); input.setIncludeFontPadding(false);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setTextColor(t.fg); input.setHintTextColor(t.tokens.fg3Decor);
        input.setTypeface(t.uiTypeface); input.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14.5f));
        input.setPadding(0, t.dp(10), t.dp(4), t.dp(10));
        if (hint != null) input.setHint(hint);
        if (initial != null && !initial.isEmpty()) {
            input.setText(initial);
            int end = Math.max(0, Math.min(initial.length(), selectEnd));
            if (end > 0) input.setSelection(0, end);
            else input.setSelection(initial.length());
        }
        applyCursorStyle(input, t);
        box.addView(input, new LinearLayout.LayoutParams(0, WC, 1f));

        ImageView clearBtn = makeCircleIconButton(ctx, t, "ic_close", NativeTheme.t("清空"), t.fgMuted, 6, () -> {
            input.setText(""); input.requestFocus();
        });
        clearBtn.setVisibility(initial == null || initial.isEmpty() ? View.GONE : View.VISIBLE);
        box.addView(clearBtn, new LinearLayout.LayoutParams(t.dp(26), t.dp(26)));
        wrap.addView(box, new LinearLayout.LayoutParams(MP, WC));

        TextView err = makeText(ctx, t, 12f, false, t.errColor);
        err.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(MP, WC);
        elp.topMargin = t.dp(6); elp.setMarginStart(t.dp(2));
        wrap.addView(err, elp);

        InputField field = new InputField(wrap, input, err, boxBg, t);
        input.setOnFocusChangeListener((v, has) -> field.syncStroke());
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                clearBtn.setVisibility(s == null || s.length() == 0 ? View.GONE : View.VISIBLE);
            }
        });
        return field;
    }

    public static EditText makeStyledInput(Context ctx, NativeTheme t, String hint, String initial) {
        EditText input = new EditText(ctx);
        input.setSingleLine(true); input.setIncludeFontPadding(false);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setTextColor(t.fg); input.setHintTextColor(t.tokens.fg3Decor);
        input.setTypeface(t.uiTypeface); input.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14.5f));
        input.setMinimumHeight(t.dp(44)); input.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        if (hint != null) input.setHint(hint);
        if (initial != null && !initial.isEmpty()) { input.setText(initial); input.setSelection(initial.length()); }
        applyCursorStyle(input, t);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(10f)); bg.setStroke(t.borderPx(1f), t.border);
        input.setBackground(bg);
        input.setOnFocusChangeListener((v, hasFocus) -> {
            bg.setStroke(t.borderPx(hasFocus ? 1.5f : 1f), hasFocus ? t.accent : t.border);
            input.invalidate();
        });
        return input;
    }

    public static void attachAutoKeyboard(Dialog dlg, EditText input) {
        if (dlg == null || input == null) return;
        Window w = dlg.getWindow();
        if (w != null) {
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        try { input.requestFocus(); } catch (RuntimeException ignored) { /* 桩环境忽略同步聚焦异常 */ }
        Runnable showIme = () -> {
            try {
                if (!input.isAttachedToWindow()) return;
                if (!input.hasFocus()) input.requestFocus();
                InputMethodManager imm = (InputMethodManager) input.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            } catch (Exception ignored) { /* 桩环境无输入法服务时忽略 */ }
        };
        if (input.hasWindowFocus()) { input.post(showIme); return; }
        ViewTreeObserver vto = input.getViewTreeObserver();
        if (vto == null || !vto.isAlive()) { input.post(showIme); return; }
        final boolean[] fired = { false };
        final ViewTreeObserver.OnWindowFocusChangeListener[] focusRef = new ViewTreeObserver.OnWindowFocusChangeListener[1];
        final View.OnAttachStateChangeListener[] detachRef = new View.OnAttachStateChangeListener[1];
        Runnable cleanup = () -> {
            ViewTreeObserver cur = input.getViewTreeObserver();
            if (cur != null && cur.isAlive() && focusRef[0] != null) cur.removeOnWindowFocusChangeListener(focusRef[0]);
            if (detachRef[0] != null) input.removeOnAttachStateChangeListener(detachRef[0]);
        };
        focusRef[0] = hasFocus -> {
            if (!hasFocus || fired[0]) return;
            fired[0] = true; cleanup.run(); input.post(showIme);
        };
        detachRef[0] = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) { fired[0] = true; cleanup.run(); }
        };
        vto.addOnWindowFocusChangeListener(focusRef[0]);
        input.addOnAttachStateChangeListener(detachRef[0]);
    }

    /** 纯 JVM 可测：单次结算闸门（取消/关闭立即阻断同帧二次确认或连点触发）。 */
    public static final class ActionGate {
        private boolean settled;
        public boolean isSettled() { return settled; }
        public boolean claim() { if (settled) return false; settled = true; return true; }
        public void cancel() { settled = true; }
    }
    public static boolean isContextUsable(Context ctx) {
        if (ctx == null) return false;
        Activity act = ThemeAnchorBounds.unwrapActivity(ctx);
        return act == null || (!act.isFinishing() && !act.isDestroyed());
    }
    public static boolean safeShow(Dialog d, Context ctx) {
        if (d == null || !isContextUsable(ctx != null ? ctx : d.getContext())) return false;
        try { ThemeDialogHelper.showZeroAnim(d); return true; }
        catch (RuntimeException ignored) { /* 宿主窗口已销毁或令牌失效时跳过展示 */ return false; }
    }
    public static void safeDismiss(Dialog d) {
        if (d != null) { try { if (d.isShowing()) d.dismiss(); } catch (RuntimeException ignored) { /* 窗口销毁期忽略 */ } }
    }
    public static void safeDismiss(PopupWindow p) {
        if (p != null) { try { if (p.isShowing()) p.dismiss(); } catch (RuntimeException ignored) { /* 浮窗销毁期忽略 */ } }
    }
    public static void safeRunAll(Runnable... tasks) {
        if (tasks == null) return;
        for (Runnable r : tasks) if (r != null) { try { r.run(); } catch (RuntimeException ignored) { /* 销毁期单项异常忽略 */ } }
    }
    private static void applyCursorStyle(EditText input, NativeTheme t) {
        input.setHighlightColor(ThemeTokens.withAlpha(t.accent, 0x38));
        if (Build.VERSION.SDK_INT < 29) return;
        GradientDrawable cur = new GradientDrawable();
        cur.setShape(GradientDrawable.RECTANGLE); cur.setColor(t.accent);
        cur.setSize(Math.max(2, Math.round(2f * t.density)), -1);
        input.setTextCursorDrawable(cur);
    }
}
