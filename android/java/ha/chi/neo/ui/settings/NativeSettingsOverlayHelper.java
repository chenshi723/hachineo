package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** {@link NativeSettingsOverlay} 的分类清单、导航行渲染、双栏壳层排版与宿主代理辅助。 */
final class NativeSettingsOverlayHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    record CatSpec(String id, String labelKey, String icon) {}

    static final List<CatSpec> CATS = List.of(
        new CatSpec("general", "通用", "ic_set_general"),
        new CatSpec("provider", "接口与型号", "ic_star"),
        new CatSpec("claude", "Antigravity 行为", "ic_spark"),
        new CatSpec("run", "后台与并行", "ic_set_run"),
        new CatSpec("storage", "存储", "ic_storage"),
        new CatSpec("device", "设备与权限", "ic_device"),
        new CatSpec("update", "更新", "ic_refresh"),
        new CatSpec("usage", "用量与耗电", "ic_gauge"),
        new CatSpec("trouble", "排障", "ic_wrench")
    );

    static final class NavRow {
        final CatSpec spec;
        final LinearLayout root;
        final View divider;
        final ImageView icon;
        final ImageView chev;
        final TextView label;
        final TextView badge;
        final GradientDrawable rowBg = new GradientDrawable();
        final GradientDrawable badgeBg = new GradientDrawable();
        String badgeText = "";
        boolean badgeHighlight;

        NavRow(CatSpec s, LinearLayout r, View dv, ImageView ic, TextView lb, TextView bg, ImageView ch) {
            spec = s;
            root = r;
            divider = dv;
            icon = ic;
            label = lb;
            badge = bg;
            chev = ch;
        }
    }

    interface ProxyDelegate {
        void closeOverlay();
        void closeOverlaySilent();
        int currentVisitToken();
        boolean isCatVisible(String catId, int visit);
        void onUpdateBadge(String catId, String text, boolean highlight);
        void switchCategory(String catId);
    }

    private NativeSettingsOverlayHelper() {}

    static CatSpec findSpec(String id) {
        for (CatSpec s : CATS) {
            if (s.id().equals(id)) return s;
        }
        return null;
    }

    static String catLabel(CatSpec sp) {
        if ("claude".equals(sp.id()) && NativeTheme.isCodex()) {
            return NativeTheme.t("Codex 行为");
        }
        return NativeTheme.t(sp.labelKey());
    }

    static void buildNavRows(
        Context ctx,
        NativeTheme theme,
        LinearLayout navList,
        Map<String, NavRow> navRows,
        Consumer<String> onSelect
    ) {
        for (int i = 0; i < CATS.size(); i++) {
            CatSpec spec = CATS.get(i);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setClickable(true);
            row.setFocusable(true);
            row.setStateListAnimator(null);

            ImageView ic = new ImageView(ctx);
            ic.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            row.addView(ic, lp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(10), 0));

            TextView lb = makeTv(ctx, theme, 14f, false, theme.fgSub);
            lb.setSingleLine(true);
            lb.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(lb, new LinearLayout.LayoutParams(0, WC, 1f));

            TextView bg = makeTv(ctx, theme, 11f, true, theme.tokens.onAccent);
            bg.setSingleLine(true);
            bg.setGravity(Gravity.CENTER);
            bg.setVisibility(View.GONE);
            row.addView(bg, lp(WC, WC, theme.dp(6), 0, 0, 0));

            ImageView ch = new ImageView(ctx);
            ch.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ch.setVisibility(View.GONE);
            row.addView(ch, lp(theme.dp(16), theme.dp(16), theme.dp(6), 0, 0, 0));

            View div = i + 1 < CATS.size() ? new View(ctx) : null;
            NavRow nr = new NavRow(spec, row, div, ic, lb, bg, ch);
            row.setBackground(nr.rowBg);
            bg.setBackground(nr.badgeBg);
            row.setOnClickListener(v -> onSelect.accept(spec.id()));
            navList.addView(row, new LinearLayout.LayoutParams(MP, WC));
            if (div != null) {
                navList.addView(div, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
            }
            navRows.put(spec.id(), nr);
        }
    }

    static void syncNavRow(NavRow nr, NativeTheme theme, boolean wideMode, String activeCat) {
        SkinRules r = theme.tokens.rules;
        boolean active = wideMode && nr.spec.id().equals(activeCat);
        int fg = wideMode ? r.navItemTextColor(theme.tokens, active) : theme.fg;
        nr.rowBg.setColor(active ? r.navActiveFill(theme.tokens, true) : 0);
        nr.rowBg.setCornerRadius(theme.dpF(wideMode ? r.drawerStyle().navActiveCornerDp() : 0f));
        int pv = theme.dp(wideMode ? 9 : 13);
        int ph = theme.dp(wideMode ? 10 : 4);
        nr.root.setPadding(ph, pv, ph, pv);
        int iconTint = active ? fg : (wideMode ? theme.fgSub : theme.accent);
        ThemeIcons.applyTo(nr.icon, nr.spec.icon(), iconTint);
        nr.label.setText(catLabel(nr.spec));
        styleTv(nr.label, theme, wideMode ? 14f : 15f, active, fg);

        if (nr.badgeText.isEmpty()) {
            nr.badge.setVisibility(View.GONE);
        } else {
            nr.badge.setVisibility(View.VISIBLE);
            nr.badge.setText(nr.badgeText);
            nr.badgeBg.setColor(nr.badgeHighlight ? theme.accent : theme.tokens.bg3);
            nr.badgeBg.setCornerRadius(theme.dpF(999f));
            nr.badge.setPadding(theme.dp(6), theme.dp(2), theme.dp(6), theme.dp(2));
            int badgeFg = nr.badgeHighlight ? theme.tokens.onAccent : theme.fgSub;
            styleTv(nr.badge, theme, 11f, nr.badgeHighlight, badgeFg);
        }

        nr.chev.setVisibility(wideMode ? View.GONE : View.VISIBLE);
        if (!wideMode) {
            ThemeIcons.applyTo(nr.chev, "ic_chev_right", theme.tokens.fg3Decor);
        }
        if (nr.divider != null) {
            nr.divider.setVisibility(wideMode ? View.GONE : View.VISIBLE);
            nr.divider.setBackgroundColor(theme.divider);
            setDividerDim(nr.divider, theme, false);
        }
    }

    static void syncLayoutChrome(
        FrameLayout overlay,
        LinearLayout sheet,
        LinearLayout headerBar,
        ScrollView navScroll,
        LinearLayout navList,
        GradientDrawable sheetBg,
        GradientDrawable navCardBg,
        NativeTheme theme,
        boolean wideMode,
        int totalW,
        int totalH,
        int insetL,
        int insetT,
        int insetR,
        int insetB
    ) {
        SkinRules r = theme.tokens.rules;
        if (wideMode) {
            overlay.setBackgroundColor(r.isMinimal() && !theme.dark ? 0x2E000000 : (theme.dark ? 0x73000000 : 0x52000000));
            overlay.setPadding(insetL, insetT, insetR, insetB);
            int safeW = Math.max(1, totalW - insetL - insetR - theme.dp(48));
            int safeH = Math.max(1, totalH - insetT - insetB - theme.dp(24));
            int cardW = Math.min(safeW, theme.dp(SkinPageMetrics.SETTINGS_MODAL_W_DP));
            int cardH = Math.min(safeH, Math.round(cardW / SkinPageMetrics.GOLDEN_RATIO));
            sheetBg.setColor(theme.bg);
            sheetBg.setCornerRadius(theme.dpF(SkinPageMetrics.dialogCornerDp(r)));
            int sw = theme.borderPx(SkinPageMetrics.dialogStrokeDp(r));
            sheetBg.setStroke(sw, sw > 0 ? theme.border : 0);
            sheet.setBackground(sheetBg);
            sheet.setClipToOutline(true);
            sheet.setPadding(0, 0, 0, 0);
            ThemeDialogHelper.applyLowElevation(sheet, theme.dpF(10f), SkinVisuals.cardShadowColor(r, theme.dark));
            applySheetLp(sheet, cardW, cardH, Gravity.CENTER);
            headerBar.setPadding(theme.dp(18), theme.dp(10), theme.dp(10), theme.dp(10));
            applyNavScrollLp(navScroll, theme.dp(SkinPageMetrics.SETTINGS_RAIL_W_DP));
            navScroll.setPadding(0, 0, 0, 0);
            navList.setBackground(null);
            navList.setPadding(theme.dp(8), theme.dp(8), theme.dp(8), theme.dp(8));
        } else {
            overlay.setBackgroundColor(theme.bg);
            overlay.setPadding(0, 0, 0, 0);
            sheet.setBackgroundColor(theme.bg);
            sheet.setClipToOutline(false);
            sheet.setElevation(0f);
            sheet.setPadding(insetL, Math.max(0, insetT - theme.dp(6)), insetR, insetB);
            applySheetLp(sheet, MP, MP, FrameLayout.LayoutParams.UNSPECIFIED_GRAVITY);
            headerBar.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
            applyNavScrollLp(navScroll, MP);
            navScroll.setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(24));
            PageShellKit.applyCardChrome(navList, theme, navCardBg, 12, 4);
        }
    }

    private static void applySheetLp(LinearLayout sheet, int w, int h, int grav) {
        ViewGroup.LayoutParams cur = sheet.getLayoutParams();
        if (!(cur instanceof FrameLayout.LayoutParams flp) || flp.width != w || flp.height != h || flp.gravity != grav) {
            sheet.setLayoutParams(grav == FrameLayout.LayoutParams.UNSPECIFIED_GRAVITY
                ? new FrameLayout.LayoutParams(w, h)
                : new FrameLayout.LayoutParams(w, h, grav));
        }
    }

    private static void applyNavScrollLp(ScrollView navScroll, int w) {
        ViewGroup.LayoutParams cur = navScroll.getLayoutParams();
        if (cur == null || cur.width != w || cur.height != MP) {
            navScroll.setLayoutParams(new LinearLayout.LayoutParams(w, MP));
        }
    }

    static void setDividerDim(View d, NativeTheme theme, boolean vertical) {
        ViewGroup.LayoutParams p = d.getLayoutParams();
        if (p != null) {
            if (vertical) p.width = theme.borderPx(1f);
            else p.height = theme.borderPx(1f);
        }
    }

    static int resolveWidth(View v, int wPx) {
        if (wPx > 0) return wPx;
        if (v.getWidth() > 0) return v.getWidth();
        for (ViewParent p = v.getParent(); p instanceof View pv; p = pv.getParent()) {
            if (pv.getWidth() > 0) return pv.getWidth();
        }
        return v.getResources().getDisplayMetrics().widthPixels;
    }

    static int resolveHeight(View v, int hPx) {
        if (hPx > 0) return hPx;
        if (v.getHeight() > 0) return v.getHeight();
        for (ViewParent p = v.getParent(); p instanceof View pv; p = pv.getParent()) {
            if (pv.getHeight() > 0) return pv.getHeight();
        }
        return v.getResources().getDisplayMetrics().heightPixels;
    }

    static ImageView makeIconBtn(Context ctx, NativeTheme theme, String descKey, Runnable onClick) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(NativeTheme.t(descKey));
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        int p = theme.dp(8);
        iv.setPadding(p, p, p, p);
        iv.setOnClickListener(v -> onClick.run());
        return iv;
    }

    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col);
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(col);
    }

    static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMarginStart(ms);
        p.topMargin = mt;
        p.setMarginEnd(me);
        p.bottomMargin = mb;
        return p;
    }

    static SettingsHost createHostProxy(SettingsHost outerHost, ProxyDelegate delegate) {
        return new SettingsHost() {
            @Override public void closeSettings() { delegate.closeOverlay(); }
            @Override public void openPage(String page, String sub) { delegate.closeOverlaySilent(); if (outerHost != null) outerHost.openPage(page, sub); }
            @Override public void openSession(String sid, String q) { delegate.closeOverlaySilent(); if (outerHost != null) outerHost.openSession(sid, q); }
            @Override public void openTerminal(String cwd, String login) { delegate.closeOverlaySilent(); if (outerHost != null) outerHost.openTerminal(cwd, login); }
            @Override public void openBrowser(String url) { delegate.closeOverlaySilent(); if (outerHost != null) outerHost.openBrowser(url); }
            @Override public void openExternalUrl(String url) { if (outerHost != null) outerHost.openExternalUrl(url); }
            @Override public void editNavPins() { delegate.closeOverlaySilent(); if (outerHost != null) outerHost.editNavPins(); }
            @Override public void onThemePreferenceChanged() { if (outerHost != null) outerHost.onThemePreferenceChanged(); }
            @Override public void onUiPrefChanged(String key, Object value) { if (outerHost != null) outerHost.onUiPrefChanged(key, value); }
            @Override public void onProfileChanged(String profileJson) { if (outerHost != null) outerHost.onProfileChanged(profileJson); }
            @Override public void onLanguageChanged(String lang) { if (outerHost != null) outerHost.onLanguageChanged(lang); }
            @Override public void onDataMutated(String apiPath) { if (outerHost != null) outerHost.onDataMutated(apiPath); }
            @Override public void pickFiles(String mime, boolean mult, Consumer<Uri[]> cb) { if (outerHost != null) outerHost.pickFiles(mime, mult, cb); }
            @Override public void requestPickDevkit() { if (outerHost != null) outerHost.requestPickDevkit(); }
            @Override public void requestUninstall(String item) { if (outerHost != null) outerHost.requestUninstall(item); }
            @Override public void saveAsBytes(byte[] data, String name, String mime) { if (outerHost != null) outerHost.saveAsBytes(data, name, mime); }
            @Override public void toast(String message) { if (outerHost != null) outerHost.toast(message); }
            @Override public void copyText(String label, String text) { if (outerHost != null) outerHost.copyText(label, text); }
            @Override public int currentVisitToken() { return delegate.currentVisitToken(); }
            @Override public boolean isCatVisible(String catId, int visit) { return delegate.isCatVisible(catId, visit); }
            @Override public void updateCategoryBadge(String catId, String text, boolean hl) {
                delegate.onUpdateBadge(catId, text, hl);
                if (outerHost != null) outerHost.updateCategoryBadge(catId, text, hl);
            }
            @Override public void switchCategory(String catId) { delegate.switchCategory(catId); }
        };
    }
}
