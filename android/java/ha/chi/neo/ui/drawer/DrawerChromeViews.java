package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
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

/**
 * 左栏抽屉顶部 chrome 视图群（#side-head、左对齐 #side-new、竖排 #side-nav、搜索/筛选条、回收站栏、状态提示行）。
 * 严格遵循 MATRIX 依赖（仅 ui/model, ui/store, ui/theme）。
 */
final class DrawerChromeViews {
    interface Listener {
        void onNewChat();
        void onCloseDrawer();
        void onSearchTextChanged(String query);
        void onFilterSelected(String key);
        void onEmptyTrash();
    }

    private final Listener listener;
    private final DrawerNavViews navViews;
    private final DrawerSearchFilterBar searchFilterBar;
    private NativeTheme theme;

    private final LinearLayout header;
    private final TextView titleView;
    private final ImageView closeBtn;
    private final LinearLayout newChatBtn;
    private final ImageView newChatIcon;
    private final TextView newChatLabel;
    private final LinearLayout searchBox;
    private final LinearLayout filterBar;
    private final LinearLayout trashBar;
    private final TextView trashHint;
    private final TextView trashEmptyBtn;
    private final TextView statusLine;

    private final GradientDrawable newChatBoxDr = new GradientDrawable();
    private final GradientDrawable trashEmptyBg = new GradientDrawable();
    private int insetL, insetT, insetR;
    private boolean searchFilterExpanded;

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

        header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(theme.dp(44));
        topHost.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        titleView = new TextView(ctx);
        titleView.setText(headerTitle == null || headerTitle.isEmpty() ? NativeTheme.appLabel() : headerTitle);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        titleView.setTypeface(theme.uiBoldTypeface);
        titleView.setIncludeFontPadding(false);
        titleView.setPadding(theme.dp(6), 0, 0, 0);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Web #side-head only has brand title + collapse button; full-text search lives in the center "对话" page.
        closeBtn = makeIconBtn(ctx, theme, NativeTheme.t("收起侧栏"), 38, 34, 7);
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

        searchFilterBar = new DrawerSearchFilterBar(ctx, theme, listener);
        searchBox = searchFilterBar.searchBox();
        searchBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sblp.setMargins(theme.dp(8), 0, theme.dp(8), theme.dp(6));
        scrollHost.addView(searchBox, sblp);

        filterBar = searchFilterBar.filterBar();
        filterBar.setVisibility(View.GONE);
        scrollHost.addView(filterBar, new LinearLayout.LayoutParams(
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

    void applyInsets(int insetL, int insetT, int insetR) {
        this.insetL = insetL;
        this.insetT = insetT;
        this.insetR = insetR;
        int edge = theme.dp(8);
        int safeTop = Math.max(0, insetT - theme.dp(6));
        header.setMinimumHeight(theme.dp(44));
        header.setPadding(edge + theme.dp(2) + insetL, safeTop, edge + theme.dp(2) + insetR, theme.dp(6));
        if (newChatBtn.getLayoutParams() instanceof LinearLayout.LayoutParams nlp) {
            nlp.setMargins(edge + insetL, theme.dp(4), edge + insetR, theme.dp(6));
            newChatBtn.setLayoutParams(nlp);
        }
        navViews.applyNavInsets(insetL, insetR);
        searchFilterBar.applyInsets(edge, insetL, insetR);
        trashBar.setPadding(edge + theme.dp(4) + insetL, 0, edge + insetR, theme.dp(6));
        statusLine.setPadding(edge + theme.dp(4) + insetL, 0, edge + theme.dp(4) + insetR, theme.dp(6));
    }

    void applyTheme(NativeTheme nextTheme, SessionDrawerView.Mode mode, String filter) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        SkinRules rules = theme.tokens.rules;
        SkinRules.DrawerStyle ds = rules.drawerStyle();
        float chipRadius = theme.dpF(theme.tokens.cornerChipDp);

        titleView.setTextColor(theme.fg);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        titleView.setTypeface(theme.uiBoldTypeface);
        ThemeIcons.applyTo(closeBtn, "ic_sidebar_close", theme.fgSub);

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
        newChatLabel.setTextColor(rules.newChatTextColor(theme.tokens));
        newChatLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        newChatLabel.setTypeface(theme.uiBoldTypeface);

        stylePill(theme, trashEmptyBtn, trashEmptyBg, theme.errColor, theme.tokens.bg3,
            theme.tokens.border, 0, chipRadius, true);
        trashHint.setTextColor(theme.fgMuted);
        trashHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        trashHint.setTypeface(theme.uiTypeface);
        statusLine.setTextColor(theme.fgSub);
        statusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        statusLine.setTypeface(theme.uiTypeface);

        navViews.applyTheme(theme, mode);
        searchFilterBar.applyTheme(theme, filter);
        applyInsets(insetL, insetT, insetR);
    }

    void syncNavMode(SessionDrawerView.Mode mode) { navViews.syncActiveMode(mode); }
    void syncFilterStyles(String filter) { searchFilterBar.syncFilterStyles(filter); }
    boolean isSearchFilterExpanded() { return searchFilterExpanded; }

    void setSearchFilterExpanded(boolean expanded, SessionDrawerView.Mode mode) {
        // Sidebar search/filter stays hidden to match main app; full-text search lives on the center 对话 page.
        this.searchFilterExpanded = false;
        searchFilterBar.clearText();
        updateModeVisibility(mode, false);
        navViews.syncActiveMode(mode);
    }

    void updateModeVisibility(SessionDrawerView.Mode mode, boolean searching) {
        searchBox.setVisibility(View.GONE);
        filterBar.setVisibility(View.GONE);
        trashBar.setVisibility(mode == SessionDrawerView.Mode.TRASH ? View.VISIBLE : View.GONE);
    }

    void setFilterBarVisible(boolean visible) {
        filterBar.setVisibility(View.GONE);
    }

    void updateLiveCount(int liveCount) { searchFilterBar.updateLiveCount(liveCount); }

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
