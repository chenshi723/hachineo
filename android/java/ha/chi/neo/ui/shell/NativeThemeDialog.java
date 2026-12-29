package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.theme.UiDialogDimAnim;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 原生外观与排版实时选择器（4 套皮肤 + 明暗 + 字体 + 字号，R3 零动画即点即现，<= 450 行）。
 */
public final class NativeThemeDialog {
    private static final String[][] SKIN_OPTIONS = buildSkinOptions();
    private static final String[][] MODE_OPTIONS = toPairs(SettingsGeneralModels.MODE_OPTIONS);
    private static final String[][] FONT_OPTIONS = toPairs(SettingsGeneralModels.READ_FONT_OPTIONS);
    private static final String[][] SIZE_OPTIONS = toPairs(SettingsGeneralModels.FONT_SIZE_OPTIONS);

    private NativeThemeDialog() {}

    private static String[][] buildSkinOptions() {
        String[][] out = new String[ThemePalettes.WEB_SKINS.length][2];
        for (int i = 0; i < ThemePalettes.WEB_SKINS.length; i++) {
            String key = ThemePalettes.WEB_SKINS[i];
            out[i][0] = key;
            out[i][1] = SkinRules.forSkin(key).displayNameKey();
        }
        return out;
    }

    private static String[][] toPairs(List<SettingsGeneralModels.ChoiceOption> src) {
        String[][] out = new String[src.size()][2];
        for (int i = 0; i < src.size(); i++) {
            out[i][0] = src.get(i).value();
            out[i][1] = src.get(i).label();
        }
        return out;
    }

    static String[] skinKeys() {
        return ThemePalettes.WEB_SKINS.clone();
    }

    public static void show(Activity act, NativeTheme current, Consumer<NativeTheme> onThemeSelected) {
        if (act == null || act.isFinishing() || onThemeSelected == null) return;

        final ThemePrefs[] prefsRef = { ThemePrefs.read(act) };
        final NativeTheme[] themeRef = {
            current != null ? current : NativeTheme.resolve(act, prefsRef[0])
        };
        final String wallHex = NativeHostBridge.wallColor(act);
        final NativeTheme init = themeRef[0];

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable dialogBg = new GradientDrawable();
        root.setBackground(dialogBg);

        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(init.dp(20), init.dp(14), init.dp(12), init.dp(10));

        TextView titleView = new TextView(act);
        titleView.setText(NativeHostBridge.t("外观与排版"));
        titleView.setIncludeFontPadding(false);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, init.uiSp(17f));
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView closeBtn = new ImageView(act);
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(init.dp(34), init.dp(34)));
        int cp = init.dp(7);
        closeBtn.setPadding(cp, cp, cp, cp);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setContentDescription(UiCopy.close());
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setStateListAnimator(null);
        header.addView(closeBtn);
        root.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View headerDiv = new View(act);
        root.addView(headerDiv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, init.borderPx(1f)));

        ScrollView scroll = new ScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(init.dp(20), init.dp(10), init.dp(20), init.dp(18));
        scroll.addView(body, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final List<TextView> sectionTitles = new ArrayList<>();
        final List<SkinRow> skinRows = new ArrayList<>();
        final List<NativeThemeSegHelper.SegmentGroup> segmentGroups = new ArrayList<>();
        final List<NativeThemeSegHelper.AccentDot> accentDots = new ArrayList<>();
        final NativeThemeToneHelper.Section[] toneRef = new NativeThemeToneHelper.Section[1];
        final Dialog dialog = ThemeDialogHelper.createDialog(act, ThemeDialogHelper.resolveNoAnimDialogTheme(act, init.dark));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        closeBtn.setOnClickListener(v -> dialog.dismiss());

        final TextView previewTv = new TextView(act);
        previewTv.setIncludeFontPadding(false);
        previewTv.setPadding(init.dp(12), init.dp(10), init.dp(12), init.dp(10));
        GradientDrawable previewBg = new GradientDrawable();
        previewTv.setBackground(previewBg);

        final Runnable restyle = () -> {
            NativeTheme t = themeRef[0];
            ThemePrefs p = prefsRef[0];
            boolean effectiveDark = ThemePrefs.isModeDark(act, p.mode);
            SkinRules rules = t.tokens.rules;

            titleView.setTextColor(t.fg);
            titleView.setTypeface(t.uiBoldTypeface);
            ThemeIcons.applyTo(closeBtn, "ic_close", t.fgSub);
            headerDiv.setBackgroundColor(t.divider);

            for (TextView st : sectionTitles) {
                st.setTextColor(t.fgSub);
                st.setTypeface(t.uiBoldTypeface);
            }

            float cardRadius = t.dpF(10f);
            int hairlinePx = t.tokens.borderCardDp > 0f
                ? t.borderPx(t.tokens.borderCardDp) : 0;
            int activeStrokePx = t.borderPx(1.5f);
            int dotStrokeColor = ThemeTokens.withAlpha(t.fg, 0x33);
            int dotStrokePx = Math.max(1, t.dp(0.75f));

            for (SkinRow row : skinRows) {
                boolean active = row.key().equals(p.skin);
                ThemeTokens preview = ThemePalettes.forWebSkin(row.key(), wallHex, effectiveDark, 1.0f, false);
                row.cardBg().setCornerRadius(cardRadius);
                row.cardBg().setColor(active ? t.tokens.navActiveBg : t.tokens.bg3);
                row.cardBg().setStroke(active ? activeStrokePx : hairlinePx,
                    active ? t.accent : t.tokens.borderSubtle);

                row.dotBgDr().setColor(preview.bg);
                row.dotBgDr().setStroke(dotStrokePx, dotStrokeColor);
                row.dotBubbleDr().setColor(preview.userBubble);
                row.dotBubbleDr().setStroke(dotStrokePx, dotStrokeColor);
                row.dotAccentDr().setColor(preview.accent);
                row.dotAccentDr().setStroke(dotStrokePx, dotStrokeColor);

                row.label().setTextColor(active ? t.tokens.navActiveFg : t.fg);
                row.label().setTypeface(active ? t.uiBoldTypeface : t.uiTypeface);

                Drawable checkDr = active ? ThemeIcons.get(act, "ic_check", t.accent) : null;
                row.check().setImageDrawable(checkDr);
                row.check().setVisibility(active && checkDr != null ? View.VISIBLE : View.INVISIBLE);
            }

            NativeThemeSegHelper.styleSegmentGroups(act, t, p, segmentGroups);
            NativeThemeSegHelper.styleAccentRow(act, t, p, wallHex, accentDots);
            if (toneRef[0] != null) toneRef[0].style(t, effectiveDark);

            previewBg.setColor(t.tokens.bg2);
            previewBg.setCornerRadius(cardRadius);
            previewBg.setStroke(Math.max(1, hairlinePx), t.tokens.borderSubtle);
            previewTv.setText(t.presetLabel() + " · " + (NativeTheme.isCodex() ? NativeTheme.t("Codex 回复正文的字体") : NativeHostBridge.t("Antigravity 回复正文的字体")));
            previewTv.setTextColor(t.fg);
            previewTv.setTypeface(t.readTypeface);
            previewTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.readSp(t.bodySp));

            dialogBg.setColor(rules.panelBgColor(t.tokens, t.dark));
            dialogBg.setCornerRadius(t.dpF(t.tokens.cornerCardDp));
            int dlgStrokePx = t.tokens.borderCardDp > 0f
                ? t.borderPx(t.tokens.borderCardDp) : 0;
            dialogBg.setStroke(dlgStrokePx, t.tokens.borderSubtle);
            ThemeDialogHelper.applyLightShadow(root, t.dpF(8f),
                SkinVisuals.cardShadowColor(rules, t.dark));
        };

        final Consumer<ThemePrefs> applyPrefs = updated -> {
            prefsRef[0] = updated;
            NativeTheme next = NativeTheme.resolve(act, updated);
            themeRef[0] = next;
            onThemeSelected.accept(next);
            restyle.run();
            UiDialogDimAnim.syncSystemBarAppearance(dialog);
        };

        sectionTitles.add(NativeThemeSegHelper.addSectionTitle(act, init, body, NativeHostBridge.t("皮肤"), false));
        for (int i = 0; i < SKIN_OPTIONS.length; i++) {
            String key = SKIN_OPTIONS[i][0];
            String labelKey = SKIN_OPTIONS[i][1];
            SkinRow row = buildSkinRow(act, init, key, NativeHostBridge.t(labelKey));
            row.card().setOnClickListener(v -> {
                ThemePrefs.saveSkin(act, key);
                applyPrefs.accept(prefsRef[0].withSkin(key));
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = init.dp(i == SKIN_OPTIONS.length - 1 ? 2 : 6);
            body.addView(row.card(), lp);
            skinRows.add(row);
        }

        sectionTitles.add(NativeThemeSegHelper.addSectionTitle(act, init, body, NativeHostBridge.t("明暗"), true));
        segmentGroups.add(NativeThemeSegHelper.buildSegmentGroup(act, init, body, MODE_OPTIONS, false, p -> p.mode, key -> {
            ThemePrefs.saveMode(act, key);
            applyPrefs.accept(prefsRef[0].withMode(key));
        }));

        sectionTitles.add(NativeThemeSegHelper.addSectionTitle(act, init, body, NativeHostBridge.t("强调色"), true));
        accentDots.addAll(NativeThemeSegHelper.buildAccentRow(act, init, body, hex -> {
            ThemePrefs.saveAccent(act, hex);
            NativeThemeSegHelper.syncAccentAsync(act, hex);
            applyPrefs.accept(prefsRef[0]);
        }));

        toneRef[0] = NativeThemeToneHelper.build(act, init, body, () -> applyPrefs.accept(prefsRef[0]));

        sectionTitles.add(NativeThemeSegHelper.addSectionTitle(act, init, body, NativeHostBridge.t("字体"), true));
        segmentGroups.add(NativeThemeSegHelper.buildSegmentGroup(act, init, body, FONT_OPTIONS, true, p -> p.readfont, key -> {
            ThemePrefs.saveReadFont(act, key);
            applyPrefs.accept(prefsRef[0].withReadFont(key));
        }));

        sectionTitles.add(NativeThemeSegHelper.addSectionTitle(act, init, body, NativeHostBridge.t("字号"), true));
        segmentGroups.add(NativeThemeSegHelper.buildSegmentGroup(act, init, body, SIZE_OPTIONS, false, p -> p.fs, key -> {
            ThemePrefs.saveFontSize(act, key);
            applyPrefs.accept(prefsRef[0].withFs(key));
        }));

        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pLp.topMargin = init.dp(12);
        body.addView(previewTv, pLp);

        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            int maxW = act.getResources().getDisplayMetrics().widthPixels;
            window.setLayout(Math.min(maxW - init.dp(32), init.dp(460)), WindowManager.LayoutParams.WRAP_CONTENT);
        }

        restyle.run();
        ThemeDialogHelper.softenDetailDialog(dialog, init);
        ThemeDialogHelper.showZeroAnim(dialog);
    }

    private static SkinRow buildSkinRow(Activity act, NativeTheme t, String key, String label) {
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        card.setClickable(true);
        card.setFocusable(true);
        card.setStateListAnimator(null);

        GradientDrawable cardBg = new GradientDrawable();
        card.setBackground(cardBg);

        GradientDrawable dotBgDr = new GradientDrawable();
        dotBgDr.setShape(GradientDrawable.OVAL);
        card.addView(makeDot(act, t, dotBgDr, 5));

        GradientDrawable dotBubbleDr = new GradientDrawable();
        dotBubbleDr.setShape(GradientDrawable.OVAL);
        card.addView(makeDot(act, t, dotBubbleDr, 5));

        GradientDrawable dotAccentDr = new GradientDrawable();
        dotAccentDr.setShape(GradientDrawable.OVAL);
        card.addView(makeDot(act, t, dotAccentDr, 10));

        TextView tv = new TextView(act);
        tv.setText(label);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14f));
        tv.setSingleLine(true);
        card.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView check = new ImageView(act);
        check.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(t.dp(18), t.dp(18));
        checkLp.leftMargin = t.dp(8);
        card.addView(check, checkLp);

        return new SkinRow(key, card, cardBg, dotBgDr, dotBubbleDr, dotAccentDr, tv, check);
    }

    private static View makeDot(Activity act, NativeTheme t, GradientDrawable bg, int marginEndDp) {
        View v = new View(act);
        v.setBackground(bg);
        int size = t.dp(14);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.rightMargin = t.dp(marginEndDp);
        v.setLayoutParams(lp);
        return v;
    }

    private record SkinRow(
        String key, LinearLayout card, GradientDrawable cardBg,
        GradientDrawable dotBgDr, GradientDrawable dotBubbleDr,
        GradientDrawable dotAccentDr, TextView label, ImageView check
    ) {}
}
