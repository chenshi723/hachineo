package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.theme.AccentAdjuster;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.OklchMonet;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** {@link GeneralSettingsPane} 的强调色块渲染、远端偏好对账、字体选项构建与主题样式辅助。 */
final class GeneralSettingsHelper {
    record AccentSwatch(String key, String labelKey, ImageView view, GradientDrawable bg) {}

    private GeneralSettingsHelper() {}

    static ExecutorService daemonIo() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread th = new Thread(r, "hachineo-set-general");
            th.setDaemon(true);
            return th;
        });
    }

    static AccentSwatch addAccentSwatch(
        Context ctx,
        NativeTheme theme,
        GeneralDialogsHelper.WrapRow accentWrap,
        String key,
        String label,
        Runnable onClick
    ) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = theme.dp(6);
        int sz = theme.dp(28);
        iv.setPadding(pad, pad, pad, pad);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        iv.setBackground(bg);
        iv.setOnClickListener(v -> onClick.run());
        accentWrap.addView(iv, new ViewGroup.LayoutParams(sz, sz));
        return new AccentSwatch(key, label, iv, bg);
    }

    static void renderAccentSwatches(Context appCtx, NativeTheme theme, List<AccentSwatch> swatches) {
        if (theme == null) return;
        ThemePrefs tp = ThemePrefs.read(appCtx);
        String cur = readRawAccentSeed(appCtx);
        String wall = NativeHostBridge.wallColor(appCtx);
        boolean isShise = theme.tokens.rules.isSoftTonal();
        boolean customOn = !cur.isEmpty() && !SettingsGeneralModels.isPresetAccent(cur);
        ThemeTokens base = ThemePalettes.forWebSkin(tp.skin, wall, theme.dark, 1f, false);
        int stOff = Math.max(1, theme.dp(1f));
        int stOn = theme.borderPx(2f);
        int ring = ThemeTokens.withAlpha(theme.fg, 0x33);
        for (AccentSwatch sw : swatches) {
            boolean on;
            int fill;
            if (sw.key().isEmpty()) {
                on = cur.isEmpty();
                fill = isShise ? OklchMonet.shiseScheme(wall, theme.dark, 1f, false).accent : theme.tokens.bg3;
                sw.view().setContentDescription(NativeTheme.t(isShise ? "跟随壁纸" : "默认"));
                if (on) ThemeIcons.applyTo(sw.view(), "ic_check", contrastInk(fill));
                else if (!isShise) ThemeIcons.applyTo(sw.view(), "ic_slash", theme.tokens.fg3Decor);
                else sw.view().setImageDrawable(null);
            } else if ("custom".equals(sw.key())) {
                on = customOn;
                fill = on ? previewAccent(theme, cur, isShise, base.bg) : theme.tokens.bg3;
                sw.view().setContentDescription(NativeTheme.t("自定颜色"));
                ThemeIcons.applyTo(sw.view(), "ic_color_palette", on ? contrastInk(fill) : theme.fgSub);
            } else {
                on = sw.key().equals(cur);
                fill = previewAccent(theme, sw.key(), isShise, base.bg);
                sw.view().setContentDescription(NativeTheme.t(sw.labelKey()));
                if (on) ThemeIcons.applyTo(sw.view(), "ic_check", contrastInk(fill));
                else sw.view().setImageDrawable(null);
            }
            sw.bg().setColor(fill);
            sw.bg().setStroke(on ? stOn : stOff, on ? theme.fg : ring);
        }
    }

    static String readRawAccentSeed(Context appCtx) {
        String raw = AccentAdjuster.normalizeHex6(NativeHostBridge.readUiPrefs(appCtx).get(ThemePrefs.KEY_ACCENT));
        if (!raw.isEmpty()) return raw;
        return AccentAdjuster.normalizeHex6(MiniJson.str(UiPrefsCodec.parseUiMap(UiPrefsStore.getUiJson(appCtx)), "accent", ""));
    }

    static int previewAccent(NativeTheme theme, String hex, boolean isShise, int baseBg) {
        if (isShise) return OklchMonet.shiseScheme(hex, theme.dark, 1f, false).accent;
        return AccentAdjuster.readableColor(ThemeTokens.parseHex(hex), baseBg, 4.5);
    }

    static int contrastInk(int bg) {
        return ThemeTokens.contrastRatio(0xFFFFFFFF, bg) >= ThemeTokens.contrastRatio(0xFF141414, bg) ? 0xFFFFFFFF : 0xFF141414;
    }

    static void styleProfile(
        NativeTheme theme,
        GradientDrawable avatarBg,
        ImageView avatarIv,
        TextView avatarInitialTv,
        GradientDrawable profileNameBg,
        EditText profileNameEdit
    ) {
        avatarBg.setCornerRadius(theme.dpF(20f));
        avatarBg.setColor(theme.tokens.accentBtn);
        avatarBg.setStroke(0, 0);
        avatarIv.invalidateOutline();
        avatarInitialTv.setTextColor(theme.tokens.onAccent);
        avatarInitialTv.setTypeface(theme.uiBoldTypeface);
        profileNameBg.setColor(SkinPageMetrics.inputBgColor(theme.tokens, theme.dark));
        profileNameBg.setCornerRadius(theme.dpF(10f));
        profileNameBg.setStroke(theme.borderPx(1f), theme.border);
        profileNameEdit.setPadding(theme.dp(10), theme.dp(7), theme.dp(10), theme.dp(7));
        profileNameEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        profileNameEdit.setTypeface(theme.uiTypeface);
        profileNameEdit.setTextColor(theme.fg);
        profileNameEdit.setHintTextColor(theme.tokens.fg3Decor);
        FormControlsKit.applyAccentCursor(profileNameEdit, theme);
    }

    static void syncFontSlotBar(
        String slot,
        FormControlsKit.SegmentedBar bar,
        String curPref,
        List<SettingsDeviceModels.UserFontItem> userFonts
    ) {
        List<SettingsGeneralModels.ChoiceOption> base = "uifont".equals(slot)
            ? SettingsGeneralModels.UI_FONT_OPTIONS
            : SettingsGeneralModels.READ_FONT_OPTIONS;
        String custom = NativeTheme.t("自选…");
        boolean isUser = curPref != null && curPref.startsWith("u:");
        if (isUser) {
            String id = curPref.substring(2);
            for (SettingsDeviceModels.UserFontItem f : userFonts) {
                if (f.id().equals(id)) {
                    custom = f.name();
                    break;
                }
            }
        }
        List<FormControlsKit.SegmentedBar.Option> opts = new ArrayList<>(base.size() + 1);
        for (SettingsGeneralModels.ChoiceOption o : base) {
            opts.add(new FormControlsKit.SegmentedBar.Option(o.value(), NativeTheme.t(o.label())));
        }
        opts.add(new FormControlsKit.SegmentedBar.Option("pick", custom));
        bar.setOptions(opts);
        bar.setSelected(isUser ? "pick" : curPref);
    }

    static void saveFontSlot(Context appCtx, String slot, String prefVal) {
        if ("uifont".equals(slot)) {
            ThemePrefs.saveUiFont(appCtx, prefVal);
            UiPrefsStore.putString(appCtx, "ccapp.uifont", prefVal);
        } else {
            ThemePrefs.saveReadFont(appCtx, prefVal);
            UiPrefsStore.putString(appCtx, "ccapp.readfont", prefVal);
        }
    }

    static boolean reconcileMissingFonts(Context appCtx, List<SettingsDeviceModels.UserFontItem> userFonts) {
        ThemePrefs tp = ThemePrefs.read(appCtx);
        boolean ch = false;
        if (isMissingUserFont(tp.uifont, userFonts)) { saveFontSlot(appCtx, "uifont", "cc"); ch = true; }
        if (isMissingUserFont(tp.readfont, userFonts)) { saveFontSlot(appCtx, "readfont", "serif"); ch = true; }
        return ch;
    }

    static boolean isMissingUserFont(String pref, List<SettingsDeviceModels.UserFontItem> userFonts) {
        if (pref == null || !pref.startsWith("u:")) return false;
        String id = pref.substring(2);
        for (SettingsDeviceModels.UserFontItem f : userFonts) {
            if (f.id().equals(id)) return false;
        }
        return true;
    }

    static boolean reconcileRemoteUiPrefs(Context appCtx, Map<String, Object> remote, SettingsHost host) {
        Map<String, Object> prevUi = UiPrefsCodec.parseUiMap(UiPrefsStore.getUiJson(appCtx));
        Map<String, Object> nextUi = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : remote.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) nextUi.put(e.getKey(), e.getValue());
        }
        Map<String, String> prev = NativeHostBridge.readUiPrefs(appCtx);
        String prevAcc = AccentAdjuster.normalizeHex6(prev.get(ThemePrefs.KEY_ACCENT));
        String nextAcc = AccentAdjuster.normalizeHex6(MiniJson.str(nextUi, "accent", ""));
        boolean staleScoped = nextAcc.isEmpty()
            && (!prev.getOrDefault(ThemePrefs.KEY_ACCENT_LIGHT, "").isEmpty()
                || !prev.getOrDefault(ThemePrefs.KEY_ACCENT_DARK, "").isEmpty());
        if (staleScoped) ThemePrefs.saveAccent(appCtx, "");
        UiPrefsStore.putString(appCtx, "cc.ui", JsonWriter.stringify(nextUi));
        if (!Objects.equals(prevUi.get("topbar"), nextUi.get("topbar"))) {
            host.onUiPrefChanged("topbar", nextUi.get("topbar"));
        }
        return !nextAcc.equals(prevAcc) || staleScoped;
    }

    static List<GeneralDialogsHelper.ChoiceItem> buildLanguageChoices() {
        List<GeneralDialogsHelper.ChoiceItem> items = new ArrayList<>(SettingsGeneralModels.LANGUAGES.size() + 1);
        items.add(new GeneralDialogsHelper.ChoiceItem("auto", NativeTheme.t("跟随系统"), ""));
        for (SettingsGeneralModels.LangOption l : SettingsGeneralModels.LANGUAGES) {
            items.add(new GeneralDialogsHelper.ChoiceItem(l.code(), l.nativeName(), ""));
        }
        return items;
    }

    static List<GeneralDialogsHelper.ChoiceItem> buildEnterKeyChoices() {
        List<GeneralDialogsHelper.ChoiceItem> items = new ArrayList<>(2);
        for (SettingsGeneralModels.ChoiceOption o : SettingsGeneralModels.ENTER_KEY_OPTIONS) {
            items.add(new GeneralDialogsHelper.ChoiceItem(o.value(), NativeTheme.t(o.label()), ""));
        }
        return items;
    }

    static String enterKeyLabel(String pref) {
        return NativeTheme.t("newline".equals(pref) ? "换行（Ctrl + 回车或点发送键发出）" : "发送（Shift + 回车换行）");
    }

    static String skinDescription() {
        return NativeTheme.isCodex()
            ? NativeTheme.t("默认拾色（Codnexture 莫奈取色），可切换原生、「求索」「逐月」")
            : NativeTheme.t("默认拾色（AGY 莫奈取色），可切换原生、「求索」「逐月」");
    }

    static String readFontDescription() {
        return NativeTheme.isCodex() ? NativeTheme.t("Codex 回复正文的字体") : NativeTheme.t("Antigravity 回复正文的字体");
    }

    static String deleteFontConfirmMessage(ThemePrefs tp, SettingsDeviceModels.UserFontItem item) {
        String pref = "u:" + item.id();
        if (pref.equals(tp.uifont) || pref.equals(tp.readfont)) {
            return NativeTheme.f("删除字体 {0}？正在用它的地方会换回默认字体。", item.name());
        }
        return NativeTheme.f("删除字体 {0}？", item.name());
    }

    static List<FormControlsKit.SegmentedBar.Option> toSegOptions(List<SettingsGeneralModels.ChoiceOption> src) {
        List<FormControlsKit.SegmentedBar.Option> out = new ArrayList<>(src.size());
        for (SettingsGeneralModels.ChoiceOption o : src) {
            out.add(new FormControlsKit.SegmentedBar.Option(o.value(), NativeTheme.t(o.label())));
        }
        return out;
    }

    static List<FormControlsKit.SegmentedBar.Option> buildSkinOptions() {
        List<FormControlsKit.SegmentedBar.Option> out = new ArrayList<>(ThemePalettes.WEB_SKINS.length);
        for (String key : ThemePalettes.WEB_SKINS) {
            SkinRules r = SkinRules.forSkin(key);
            String lbl = r.isSoftTonal() ? "拾色" : (r.isPaper() ? "原生" : (r.isMinimal() ? "求索" : "逐月"));
            out.add(new FormControlsKit.SegmentedBar.Option(key, NativeTheme.t(lbl)));
        }
        return out;
    }

    static void setRowCopy(FormControlsKit.SettingRow r, String tKey, String dKey) {
        r.setTitle(NativeTheme.t(tKey));
        r.setDescription(dKey == null ? null : NativeTheme.t(dKey));
    }

    static void recycleSafe(Bitmap b) {
        if (b != null && !b.isRecycled()) b.recycle();
    }

    static void dismissDialogQuietly(FormControlsKit.GoldenDialog d) {
        if (d != null) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (IllegalArgumentException ignored) {
                /* teardown */
            }
        }
    }
}
