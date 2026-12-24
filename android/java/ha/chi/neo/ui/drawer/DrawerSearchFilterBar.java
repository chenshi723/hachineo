package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;

/** 抽屉搜索框与筛选标签条（抽离自 DrawerChromeViews，驱动搜索/过滤与 SkinRules 样式）。 */
final class DrawerSearchFilterBar {
    private NativeTheme theme;
    private final LinearLayout searchBox;
    private final ImageView searchIcon;
    private final EditText searchEdit;
    private final ImageView searchClearBtn;
    private final GradientDrawable searchClearBg = new GradientDrawable();
    private final LinearLayout filterBar;
    private final LinearLayout segTrack;
    private final GradientDrawable segTrackBg = new GradientDrawable();
    private final TextView fltAll, fltLive, fltPin;
    private final GradientDrawable searchBoxBg = new GradientDrawable();
    private final GradientDrawable fltAllBg = new GradientDrawable();
    private final GradientDrawable fltLiveBg = new GradientDrawable();
    private final GradientDrawable fltPinBg = new GradientDrawable();
    private boolean searchFocused;

    DrawerSearchFilterBar(Context ctx, NativeTheme theme, DrawerChromeViews.Listener listener) {
        this.theme = theme;
        searchBox = new LinearLayout(ctx);
        searchBox.setOrientation(LinearLayout.HORIZONTAL);
        searchBox.setGravity(Gravity.CENTER_VERTICAL);
        searchBox.setMinimumHeight(theme.dp(40));
        searchBox.setPadding(theme.dp(12), 0, theme.dp(8), 0);
        searchBox.setBackground(searchBoxBg);

        searchIcon = new ImageView(ctx);
        searchIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams silp = new LinearLayout.LayoutParams(theme.dp(17), theme.dp(17));
        silp.rightMargin = theme.dp(8);
        searchBox.addView(searchIcon, silp);

        searchEdit = new EditText(ctx);
        searchEdit.setBackground(null);
        searchEdit.setHint(NativeTheme.t("搜索对话内容…"));
        searchEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14.5f));
        searchEdit.setIncludeFontPadding(false);
        searchEdit.setSingleLine(true);
        searchEdit.setPadding(0, 0, theme.dp(4), 0);
        searchBox.addView(searchEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        searchClearBtn = DrawerChromeViews.makeIconBtn(ctx, theme, NativeTheme.t("清空"), 24, 24, 6);
        searchClearBtn.setBackground(searchClearBg);
        searchClearBtn.setVisibility(View.GONE);
        searchClearBtn.setOnClickListener(v -> {
            searchEdit.setText("");
            searchEdit.requestFocus();
        });
        searchBox.addView(searchClearBtn);

        filterBar = new LinearLayout(ctx);
        filterBar.setOrientation(LinearLayout.HORIZONTAL);
        filterBar.setClipChildren(false);
        filterBar.setClipToPadding(false);

        segTrack = new LinearLayout(ctx);
        segTrack.setOrientation(LinearLayout.HORIZONTAL);
        segTrack.setGravity(Gravity.CENTER_VERTICAL);
        segTrack.setClipChildren(false);
        segTrack.setClipToPadding(false);
        int segPad = theme.dp(2);
        segTrack.setPadding(segPad, segPad, segPad, segPad);
        segTrack.setBackground(segTrackBg);

        fltAll = makeFilterChip(ctx, NativeTheme.t("全部"), "all", fltAllBg, listener);
        fltLive = makeFilterChip(ctx, NativeTheme.t("在跑"), "live", fltLiveBg, listener);
        fltLive.setVisibility(View.GONE);
        fltPin = makeFilterChip(ctx, NativeTheme.t("置顶"), "pin", fltPinBg, listener);
        segTrack.addView(fltAll);
        segTrack.addView(fltLive);
        segTrack.addView(fltPin);
        filterBar.addView(segTrack, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        searchEdit.setOnFocusChangeListener((v, hasFocus) -> {
            searchFocused = hasFocus;
            syncSearchFocusStyle();
        });
        searchEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                String q = s == null ? "" : s.toString();
                searchClearBtn.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                if (listener != null) listener.onSearchTextChanged(q);
            }
        });
    }

    LinearLayout searchBox() { return searchBox; }
    LinearLayout filterBar() { return filterBar; }

    void applyInsets(int edge, int insetL, int insetR) {
        if (searchBox.getLayoutParams() instanceof LinearLayout.LayoutParams lp) {
            lp.height = theme.dp(40);
            lp.setMargins(edge + insetL, 0, edge + insetR, theme.dp(6));
            searchBox.setLayoutParams(lp);
        }
        filterBar.setPadding(edge + insetL, 0, edge + insetR, theme.dp(6));
    }

    void applyTheme(NativeTheme nextTheme, String filter) {
        this.theme = nextTheme;
        searchBox.setMinimumHeight(theme.dp(40));
        syncSearchFocusStyle();
        searchEdit.setTextColor(theme.fg);
        searchEdit.setHintTextColor(theme.tokens.fg3Decor);
        searchEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14.5f));
        searchEdit.setTypeface(theme.uiTypeface);
        searchEdit.setHighlightColor((theme.accent & 0x00FFFFFF) | 0x38000000);
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = new GradientDrawable();
            cursor.setShape(GradientDrawable.RECTANGLE);
            cursor.setColor(theme.accent);
            cursor.setSize(Math.max(2, Math.round(2f * theme.density)), -1);
            searchEdit.setTextCursorDrawable(cursor);
        }

        searchClearBg.setColor(theme.tokens.bg3);
        searchClearBg.setCornerRadius(theme.dpF(999f));
        ThemeIcons.applyTo(searchClearBtn, "ic_close", theme.fgSub);

        segTrackBg.setColor(theme.tokens.bg3);
        segTrackBg.setCornerRadius(theme.dpF(10f));
        segTrackBg.setStroke(0, 0);
        syncFilterStyles(filter);
    }

    private void syncSearchFocusStyle() {
        SkinRules rules = theme.tokens.rules;
        searchBoxBg.setColor(rules.panelBgColor(theme.tokens, theme.dark));
        searchBoxBg.setCornerRadius(theme.dpF(13f));
        int strokeW = theme.borderPx(1f);
        int strokeCol = searchFocused ? theme.accent : theme.tokens.border;
        searchBoxBg.setStroke(strokeW, strokeCol);
        ThemeIcons.applyTo(searchIcon, "ic_search", searchFocused ? theme.accent : theme.tokens.fg3Decor);
    }

    void syncFilterStyles(String filter) {
        SkinRules rules = theme.tokens.rules;
        float radius = theme.dpF(8f);
        styleChip(fltAll, fltAllBg, "all".equals(filter), radius, rules);
        styleChip(fltLive, fltLiveBg, "live".equals(filter), radius, rules);
        styleChip(fltPin, fltPinBg, "pin".equals(filter), radius, rules);
    }

    private void styleChip(TextView tv, GradientDrawable bg, boolean active, float radius, SkinRules rules) {
        int fill = active ? rules.panelBgColor(theme.tokens, theme.dark) : Color.TRANSPARENT;
        int fgCol = active ? theme.fg : theme.fgSub;
        DrawerChromeViews.stylePill(theme, tv, bg, fgCol, fill, theme.fg, 0, radius, false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        if (active && Build.VERSION.SDK_INT >= 28) {
            tv.setTypeface(Typeface.create(theme.uiTypeface, 500, false));
        } else {
            tv.setTypeface(theme.uiTypeface);
        }
        float elev = active ? theme.dpF(1.5f) : 0f;
        ThemeDialogHelper.applyLightShadow(tv, elev, rules.cardShadowColor(theme.dark));
    }

    void updateLiveCount(int liveCount) {
        fltLive.setText(NativeTheme.t("在跑"));
        fltLive.setVisibility(liveCount < 2 ? View.GONE : View.VISIBLE);
    }

    void clearText() {
        if (searchEdit.getText() != null && searchEdit.getText().length() > 0) searchEdit.setText("");
    }

    boolean hasQuery() {
        return searchEdit.getText() != null && !searchEdit.getText().toString().trim().isEmpty();
    }

    private TextView makeFilterChip(Context ctx, String label, String key, GradientDrawable bg,
                                    DrawerChromeViews.Listener listener) {
        TextView tv = DrawerChromeViews.makePill(ctx, theme, label, bg);
        tv.setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(4));
        tv.setOnClickListener(v -> { if (listener != null) listener.onFilterSelected(key); });
        return tv;
    }
}
