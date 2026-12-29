package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.theme.AccentAdjuster;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.theme.UiPrefsStore;

import android.widget.ImageView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 原生外观弹窗分段控件与标题行辅助（从 NativeThemeDialog 拆分，保持单文件 <= 450 行）。
 */
final class NativeThemeSegHelper {
    record SegmentGroup(
        LinearLayout track,
        GradientDrawable trackBg,
        List<SegmentItem> items,
        Function<ThemePrefs, String> selector
    ) {}

    record SegmentItem(
        String key,
        TextView btn,
        GradientDrawable btnBg,
        boolean fontPreview
    ) {}

    private NativeThemeSegHelper() {}

    static TextView addSectionTitle(Activity act, NativeTheme t, LinearLayout parent, String text, boolean topSpace) {
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = t.dp(topSpace ? 12 : 4);
        lp.bottomMargin = t.dp(6);
        parent.addView(tv, lp);
        return tv;
    }

    static SegmentGroup buildSegmentGroup(
        Activity act,
        NativeTheme t,
        LinearLayout parent,
        String[][] options,
        boolean fontPreview,
        Function<ThemePrefs, String> selector,
        Consumer<String> onPick
    ) {
        HorizontalScrollView scroll = new HorizontalScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipChildren(false);
        scroll.setClipToPadding(false);

        LinearLayout track = new LinearLayout(act);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setGravity(Gravity.CENTER_VERTICAL);
        track.setClipChildren(false);
        track.setClipToPadding(false);
        int pad = t.dp(2);
        track.setPadding(pad, pad, pad, pad);
        GradientDrawable trackBg = new GradientDrawable();
        track.setBackground(trackBg);

        List<SegmentItem> items = new ArrayList<>(options.length);
        for (int i = 0; i < options.length; i++) {
            String key = options[i][0];
            String label = NativeHostBridge.t(options[i][1]);
            TextView btn = new TextView(act);
            btn.setText(label);
            btn.setGravity(Gravity.CENTER);
            btn.setSingleLine(true);
            btn.setIncludeFontPadding(false);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13f));
            btn.setPadding(t.dp(12), t.dp(6), t.dp(12), t.dp(6));
            btn.setClickable(true);
            btn.setFocusable(true);
            btn.setStateListAnimator(null);

            GradientDrawable btnBg = new GradientDrawable();
            btn.setBackground(btnBg);
            btn.setOnClickListener(v -> onPick.accept(key));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.setMarginStart(t.dp(2));
            track.addView(btn, lp);
            items.add(new SegmentItem(key, btn, btnBg, fontPreview));
        }

        scroll.addView(track, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new SegmentGroup(track, trackBg, items, selector);
    }

    static int trackPadDp(SkinRules rules) {
        return (rules != null && rules.isSoftTonal()) ? 0 : 2;
    }

    static int itemPadVDp(SkinRules rules) {
        return (rules != null && rules.isSoftTonal()) ? 8 : 6;
    }

    static void styleSegmentGroups(Activity act, NativeTheme t, ThemePrefs p, List<SegmentGroup> groups) {
        SkinRules rules = t.tokens.rules;
        int hairlinePx = t.tokens.borderCardDp > 0f ? t.borderPx(t.tokens.borderCardDp) : 0;
        float trackRadius = t.dpF(rules.isSoftTonal() ? 18f : 10f);
        float pillRadius = t.dpF(rules.isSoftTonal() ? 16f : 8f);
        int trackPad = t.dp(trackPadDp(rules));
        int btnPadH = t.dp(12);
        int btnPadV = t.dp(itemPadVDp(rules));
        int trackBgColor = rules.isSoftTonal() ? Color.TRANSPARENT : t.tokens.bg3;
        int trackStrokePx = rules.isSoftTonal() ? Math.max(1, hairlinePx) : 0;
        int trackStrokeCol = t.tokens.borderSubtle;
        int panelBg = rules.panelBgColor(t.tokens, t.dark);
        int shadowCol = SkinVisuals.cardShadowColor(rules, t.dark);
        float activeElev = rules.isSoftTonal() ? 0f : t.dpF(1.5f);

        for (SegmentGroup group : groups) {
            group.track().setPadding(trackPad, trackPad, trackPad, trackPad);
            group.trackBg().setCornerRadius(trackRadius);
            group.trackBg().setColor(trackBgColor);
            group.trackBg().setStroke(trackStrokePx, trackStrokeCol);
            String selected = group.selector().apply(p);
            for (SegmentItem item : group.items()) {
                boolean active = item.key().equals(selected);
                item.btn().setPadding(btnPadH, btnPadV, btnPadH, btnPadV);
                item.btnBg().setCornerRadius(pillRadius);
                if (active) {
                    int fill = rules.isSoftTonal() ? t.tokens.sc : panelBg;
                    int ink = rules.isSoftTonal() ? t.tokens.onSc : t.fg;
                    item.btnBg().setColor(fill);
                    item.btn().setTextColor(ink);
                    ThemeDialogHelper.applyLightShadow(item.btn(), activeElev, shadowCol);
                } else {
                    item.btnBg().setColor(Color.TRANSPARENT);
                    item.btn().setTextColor(t.fgSub);
                    ThemeDialogHelper.applyLightShadow(item.btn(), 0f, 0);
                }
                Typeface base = item.fontPreview()
                    ? ("serif".equals(item.key()) ? NativeFontLoader.serifTypeface(act) : t.uiTypeface)
                    : t.uiTypeface;
                item.btn().setTypeface(active ? mediumOrBold(base) : base);
            }
        }
    }

    static final String[] ACCENT_PRESETS = buildAccentPresets();

    private static String[] buildAccentPresets() {
        List<SettingsGeneralModels.AccentPreset> src = SettingsGeneralModels.ACCENT_PRESETS;
        String[] out = new String[src.size() + 1];
        out[0] = "";
        for (int i = 0; i < src.size(); i++) out[i + 1] = src.get(i).hex();
        return out;
    }

    record AccentDot(String hex, ImageView view, GradientDrawable bg) {}

    static List<AccentDot> buildAccentRow(
        Activity act, NativeTheme t, LinearLayout parent, Consumer<String> onPick
    ) {
        HorizontalScrollView scroll = new HorizontalScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(t.dp(2), t.dp(2), t.dp(2), t.dp(2));
        List<AccentDot> dots = new ArrayList<>(ACCENT_PRESETS.length);
        int sz = t.dp(28);
        int pad = t.dp(6);
        for (int i = 0; i < ACCENT_PRESETS.length; i++) {
            String hex = ACCENT_PRESETS[i];
            ImageView iv = new ImageView(act);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setPadding(pad, pad, pad, pad);
            iv.setClickable(true);
            iv.setFocusable(true);
            iv.setStateListAnimator(null);
            iv.setContentDescription(hex.isEmpty() ? UiCopy.defaultLabel() : hex);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            iv.setBackground(bg);
            iv.setOnClickListener(v -> onPick.accept(hex));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
            if (i > 0) lp.setMarginStart(t.dp(8));
            row.addView(iv, lp);
            dots.add(new AccentDot(hex, iv, bg));
        }
        scroll.addView(row, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return dots;
    }

    static void styleAccentRow(Activity act, NativeTheme t, ThemePrefs p, String wallHex, List<AccentDot> dots) {
        boolean dark = ThemePrefs.isModeDark(act, p.mode);
        String cur = ThemePrefs.readAccentOverride(act, dark);
        ThemeTokens base = ThemePalettes.forWebSkin(p.skin, wallHex, dark, 1.0f, false);
        int strokeNormal = Math.max(1, t.dp(1f));
        int strokeActive = t.borderPx(2f);
        int normalRing = ThemeTokens.withAlpha(t.fg, 0x33);
        for (AccentDot d : dots) {
            boolean active = d.hex().equals(cur);
            int fill = d.hex().isEmpty()
                ? base.accent
                : AccentAdjuster.readableColor(ThemeTokens.parseHex(d.hex()), base.bg, 4.5);
            d.bg().setColor(fill);
            d.bg().setStroke(active ? strokeActive : strokeNormal, active ? t.fg : normalRing);
            if (active) {
                d.view().setImageDrawable(ThemeIcons.get(act, "ic_check", AccentAdjuster.contrastInk(fill)));
            } else {
                d.view().setImageDrawable(null);
            }
        }
    }

    private static final ExecutorService ACCENT_SYNC_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-accent-sync");
        t.setDaemon(true);
        return t;
    });

    static Map<String, Object> buildAccentUiPatch(String hex) {
        String norm = AccentAdjuster.normalizeHex6(hex);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("accent", norm.isEmpty() ? null : norm);
        return payload;
    }

    /** 同步原生外观选择器改过的强调色到 surfacePrefs("cc.ui") 与网关 /api/ui，防止冷启动 uiSync() 回滚。 */
    static void syncAccentAsync(Context ctx, String hex) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        Context reqCtx = app != null ? app : ctx;
        String norm = AccentAdjuster.normalizeHex6(hex);
        String merged = UiPrefsCodec.mergeUiJsonWithAccent(UiPrefsStore.getUiJson(reqCtx), norm);
        UiPrefsStore.putString(reqCtx, "cc.ui", merged);
        Map<String, Object> payload = buildAccentUiPatch(norm);
        ACCENT_SYNC_IO.execute(() -> DevBridgeClient.postJsonWithAutoRefresh(reqCtx, "/api/ui", payload, 8000));
    }

    private static Typeface mediumOrBold(Typeface base) {
        if (base == null) return Typeface.DEFAULT;
        if (Build.VERSION.SDK_INT >= 28) {
            return Typeface.create(base, 500, false);
        }
        return base;
    }
}
