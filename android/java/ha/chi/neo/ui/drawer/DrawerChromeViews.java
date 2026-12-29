package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

/**
 * 左栏抽屉顶部 chrome 视图群（#side-head、左对齐 #side-new、竖排 #side-nav、回收站栏、状态提示行）。
 * 严格遵循 MATRIX 依赖（仅 ui/model, ui/store, ui/theme）。
 */
final class DrawerChromeViews {
    interface Listener {
        void onNewChat();
        void onCloseDrawer();
        void onEmptyTrash();
    }

    static final float HEADER_BRAND_SP = 22f;
    static final float OVERLAY_BRAND_SP = 18f;
    static final float HEADER_BRAND_LETTER_SPACING = -0.02f;
    static final int HEADER_MIN_HEIGHT_DP = 44;

    private final Listener listener;
    private final DrawerNavViews navViews;
    private final String rawTitle;
    private NativeTheme theme;
    private boolean dockedMode;

    private final LinearLayout header;
    private final TextView titleView;
    private final ImageView closeBtn;
    private final LinearLayout newChatBtn;
    private final ImageView newChatIcon;
    private final TextView newChatLabel;
    private final LinearLayout trashBar;
    private final TextView trashHint;
    private final TextView trashEmptyBtn;
    private final TextView statusLine;

    private final GradientDrawable newChatBoxDr = new GradientDrawable();
    private final GradientDrawable trashEmptyBg = new GradientDrawable();
    private int insetL, insetT, insetR;

    DrawerChromeViews(
        Context ctx,
        NativeTheme theme,
        String headerTitle,
        LinearLayout topHost,
        LinearLayout scrollHost,
        DrawerNavViews navViews,
        Listener listener
    ) {
        this.theme = theme;
        this.navViews = navViews;
        this.listener = listener;
        this.rawTitle = (headerTitle == null || headerTitle.isEmpty()) ? NativeTheme.appLabel() : headerTitle;

        header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(theme.dp(HEADER_MIN_HEIGHT_DP));
        topHost.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        titleView = new TextView(ctx);
        titleView.setSingleLine(true);
        titleView.setIncludeFontPadding(false);
        titleView.setPadding(theme.dp(10), 0, 0, 0);
        applyBrandTitle();
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 手机/窄窗浮层抽屉隐藏收起键，平板/宽屏常驻通过 setDockedMode(true) 显示极轻无底托双折角收起键。
        closeBtn = makeIconBtn(ctx, theme, NativeTheme.t("收起侧栏"), 36, 34, 6);
        closeBtn.setVisibility(View.GONE);
        closeBtn.setOnClickListener(v -> { if (this.listener != null) this.listener.onCloseDrawer(); });
        header.addView(closeBtn);

        newChatBtn = new LinearLayout(ctx);
        newChatBtn.setOrientation(LinearLayout.HORIZONTAL);
        newChatBtn.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        newChatBtn.setClickable(true);
        newChatBtn.setFocusable(true);
        newChatBtn.setStateListAnimator(null);
        newChatBtn.setBackground(newChatBoxDr);
        newChatBtn.setOnClickListener(v -> { if (this.listener != null) this.listener.onNewChat(); });
        LinearLayout.LayoutParams nclp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nclp.setMargins(theme.dp(8), theme.dp(4), theme.dp(8), theme.dp(6));
        topHost.addView(newChatBtn, nclp);

        newChatIcon = new ImageView(ctx);
        newChatIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        newChatBtn.addView(newChatIcon, new LinearLayout.LayoutParams(theme.dp(18), theme.dp(18)));

        newChatLabel = new TextView(ctx);
        newChatLabel.setText(NativeTheme.t("新对话"));
        newChatLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        newChatLabel.setSingleLine(true);
        newChatLabel.setIncludeFontPadding(false);
        newChatBtn.addView(newChatLabel, leftGap(theme, 10));

        scrollHost.addView(navViews.navView(), new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        trashBar = new LinearLayout(ctx);
        trashBar.setOrientation(LinearLayout.HORIZONTAL);
        trashBar.setGravity(Gravity.CENTER_VERTICAL);
        trashBar.setVisibility(View.GONE);
        scrollHost.addView(trashBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        trashHint = new TextView(ctx);
        trashHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        trashHint.setIncludeFontPadding(false);
        trashBar.addView(trashHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        trashEmptyBtn = makePill(ctx, theme, NativeTheme.t("清空回收站"), trashEmptyBg);
        trashEmptyBtn.setOnClickListener(v -> { if (this.listener != null) this.listener.onEmptyTrash(); });
        trashBar.addView(trashEmptyBtn);

        statusLine = new TextView(ctx);
        statusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        statusLine.setIncludeFontPadding(false);
        statusLine.setVisibility(View.GONE);
        scrollHost.addView(statusLine);
    }

    void setDockedMode(boolean docked) {
        if (dockedMode == docked) return;
        dockedMode = docked;
        closeBtn.setVisibility(docked ? View.VISIBLE : View.GONE);
        applyBrandTitle();
    }

    static float brandTextSp(boolean docked) {
        return docked ? HEADER_BRAND_SP : OVERLAY_BRAND_SP;
    }

    static int collapseIconColor(ThemeTokens tokens, boolean dark) {
        return ThemeTokens.withAlpha(tokens.fg3Decor, dark ? 0x9E : 0x94);
    }

    private void applyBrandTitle() {
        titleView.setTextColor(theme.fg);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(brandTextSp(dockedMode)));
        titleView.setTypeface(dockedMode ? theme.uiBoldTypeface : theme.uiTypeface);
        titleView.setLetterSpacing(HEADER_BRAND_LETTER_SPACING);
        int[] range = SkinRules.brandAccentSpanRange(rawTitle);
        if (range[0] >= 0 && range[1] <= rawTitle.length() && range[0] < range[1]) {
            SpannableString sp = new SpannableString(rawTitle);
            int accentColor = theme.tokens.rules.brandAccentColor(theme.tokens);
            sp.setSpan(new ForegroundColorSpan(accentColor), range[0], range[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            titleView.setText(sp);
        } else {
            titleView.setText(rawTitle);
        }
    }

    void applyInsets(int insetL, int insetT, int insetR) {
        this.insetL = insetL;
        this.insetT = insetT;
        this.insetR = insetR;
        int edge = theme.dp(8);
        int safeTop = Math.max(0, insetT - theme.dp(6));
        header.setMinimumHeight(theme.dp(HEADER_MIN_HEIGHT_DP));
        header.setPadding(edge + theme.dp(2) + insetL, safeTop, edge + theme.dp(2) + insetR, theme.dp(4));
        if (newChatBtn.getLayoutParams() instanceof LinearLayout.LayoutParams nlp) {
            nlp.setMargins(edge + insetL, theme.dp(4), edge + insetR, theme.dp(6));
            newChatBtn.setLayoutParams(nlp);
        }
        navViews.applyNavInsets(insetL, insetR);
        trashBar.setPadding(edge + theme.dp(4) + insetL, 0, edge + insetR, theme.dp(6));
        statusLine.setPadding(edge + theme.dp(4) + insetL, 0, edge + theme.dp(4) + insetR, theme.dp(6));
    }

    void applyTheme(NativeTheme nextTheme, SessionDrawerView.Mode mode) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        SkinRules rules = theme.tokens.rules;
        SkinRules.DrawerStyle ds = rules.drawerStyle();
        float chipRadius = theme.dpF(theme.tokens.cornerChipDp);

        applyBrandTitle();
        closeBtn.setContentDescription(NativeTheme.t("收起侧栏"));
        ThemeIcons.applyTo(closeBtn, "ic_sidebar_close", collapseIconColor(theme.tokens, theme.dark));

        int ncPadH = theme.dp(ds.newChatPadHDp());
        int ncPadV = theme.dp(ds.newChatPadVDp());
        newChatBtn.setMinimumHeight(theme.dp(rules.isSoftTonal() ? 50 : 44));
        newChatBtn.setPadding(ncPadH, ncPadV, ncPadH, ncPadV);
        float ncRadius = theme.dpF(ds.newChatCornerDp());
        newChatBoxDr.setCornerRadius(ncRadius);
        newChatBoxDr.setColor(rules.newChatBgColor(theme.tokens));
        int ncStrokeW = ds.newChatStrokeDp() > 0f ? theme.borderPx(ds.newChatStrokeDp()) : 0;
        newChatBoxDr.setStroke(ncStrokeW, rules.newChatStrokeColor(theme.tokens));
        newChatBtn.setElevation(0f);

        ThemeIcons.applyTo(newChatIcon, "ic_plus", rules.newChatIconColor(theme.tokens));
        newChatLabel.setText(NativeTheme.t("新对话"));
        newChatLabel.setTextColor(rules.newChatTextColor(theme.tokens));
        newChatLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        newChatLabel.setTypeface(theme.uiBoldTypeface);

        trashEmptyBtn.setText(NativeTheme.t("清空回收站"));
        stylePill(theme, trashEmptyBtn, trashEmptyBg, theme.errColor, theme.tokens.bg3,
            theme.tokens.border, 0, chipRadius, true);
        trashHint.setTextColor(theme.fgMuted);
        trashHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        trashHint.setTypeface(theme.uiTypeface);
        statusLine.setTextColor(theme.fgSub);
        statusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        statusLine.setTypeface(theme.uiTypeface);

        navViews.applyTheme(theme, mode);
        applyInsets(insetL, insetT, insetR);
    }

    void syncNavMode(SessionDrawerView.Mode mode) { navViews.syncActiveMode(mode); }

    void updateModeVisibility(SessionDrawerView.Mode mode) {
        trashBar.setVisibility(mode == SessionDrawerView.Mode.TRASH ? View.VISIBLE : View.GONE);
    }

    void updateTrashBar(int keepDays, boolean empty) {
        trashHint.setText(NativeTheme.f("已删除会话保留 {0} 天", keepDays));
        trashEmptyBtn.setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    void setStatusText(String txt) {
        if (txt == null || txt.isEmpty()) statusLine.setVisibility(View.GONE);
        else { statusLine.setText(txt); statusLine.setVisibility(View.VISIBLE); }
    }

    static ImageView makeIconBtn(Context ctx, NativeTheme theme, String desc, int wDp, int hDp, int padDp) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        int p = theme.dp(padDp);
        iv.setPadding(p, p, p, p);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        iv.setLayoutParams(new LinearLayout.LayoutParams(theme.dp(wDp), theme.dp(hDp)));
        return iv;
    }

    static TextView makePill(Context ctx, NativeTheme theme, String label, GradientDrawable bg) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        tv.setTypeface(theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setPadding(theme.dp(11), theme.dp(5), theme.dp(11), theme.dp(5));
        tv.setStateListAnimator(null);
        tv.setBackground(bg);
        return tv;
    }

    static void stylePill(NativeTheme theme, TextView tv, GradientDrawable bg, int fg, int fill,
                          int stroke, int strokeW, float radius, boolean bold) {
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        bg.setColor(fill);
        bg.setCornerRadius(radius);
        bg.setStroke(strokeW, stroke);
    }

    static LinearLayout.LayoutParams leftGap(NativeTheme theme, int dp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = theme.dp(dp);
        return lp;
    }
}
