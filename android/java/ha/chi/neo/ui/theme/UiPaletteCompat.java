package ha.chi.neo.ui.theme;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;

import ha.chi.neo.NativeHostBridge;

import java.util.Map;

/**
 * 冷启动壳层调色板、深浅判定与标识圆心点取色（与 NativeTheme / ThemePrefs 共用同一皮肤迁移与强调色优先级；
 * keys: bg / card / field / line / fg / dim / hint / accent）。
 */
public final class UiPaletteCompat {
    private static final String[] KEYS = { "bg", "card", "field", "line", "fg", "dim", "hint", "accent" };

    private UiPaletteCompat() {}

    public static int pal(Context c, boolean night, String k) {
        return palFromPrefs(NativeHostBridge.readUiPrefs(c), night, k);
    }

    /** 启动标识圆心点取色（供根包 Mark 与冷启动界面调用，复用统一皮肤迁移与强调色读取顺序）。 */
    public static int dotColor(Context c, boolean night) {
        return dotColorFromPrefs(NativeHostBridge.readUiPrefs(c), night);
    }

    /** 纯 JVM 标识圆心点取色：逐月在无有效自定义强调色时取 ThemePalettes 专属蓝，其余情况与 accent 同序。 */
    public static int dotColorFromPrefs(Map<String, String> ui, boolean night) {
        Map<String, String> m = ui == null ? Map.of() : ui;
        String skin = ThemePrefs.normalizeSkin(m.get(ThemePrefs.KEY_SKIN));
        String userAccent = ThemePrefs.readAccentOverride(m, night);
        if (ThemePrefs.SKIN_ZHUYUE.equals(skin) && userAccent.isEmpty()) {
            return ThemePalettes.defaultSkinTokens(ThemePrefs.SKIN_ZHUYUE, night).zyBlue;
        }
        return palFromPrefs(m, night, "accent");
    }

    /**
     * 纯 JVM 冷启动读色解析（与 NativeTheme.resolveTokens 共用 ThemePalettes / OklchMonet 单一真相源）：
     * - 皮肤统一经 ThemePrefs.normalizeSkin 迁移（含 PAPER/MONET/MINIMAL/goucheng/null）；
     * - 强调色统一经 ThemePrefs.readAccentOverride 按「亮暗专值 -> 通用值 -> 空」读取；
     * - 拾色按自定义强调色种子走 OKLCH 色板，未自定义时读已同步 pal_light/pal_dark（无色板时回落默认 OKLCH 色板及 shise_accent_*）；
     * - 非拾色（求索/逐月/素笺）直接派生自 ThemePalettes.defaultSkinTokens，零重复色表。
     */
    public static int palFromPrefs(Map<String, String> ui, boolean night, String k) {
        int idx = keyIndex(k);
        if (idx < 0) throw new IllegalArgumentException(String.valueOf(k));
        Map<String, String> m = ui == null ? Map.of() : ui;
        String skin = ThemePrefs.normalizeSkin(m.get(ThemePrefs.KEY_SKIN));
        String userAccent = ThemePrefs.readAccentOverride(m, night);
        SurfaceToneAdjuster.ToneConfig tone = SurfaceToneAdjuster.readFrom(m, night);
        if (ThemePrefs.SKIN_SHISE.equals(skin)) {
            if (!userAccent.isEmpty()) {
                ThemeTokens t = SurfaceToneAdjuster.apply(
                    OklchMonet.shiseScheme(userAccent, night, 1.0f, false), night, tone);
                return slotColor(t, idx);
            }
            String ownPal = m.get(night ? ThemePrefs.KEY_PAL_DARK : ThemePrefs.KEY_PAL_LIGHT);
            if (ThemePrefs.isPal8(ownPal)) {
                String[] parts = ownPal.split(",");
                int baseVal = ThemeTokens.parseHex(parts[idx]);
                if (tone.isDefault()) return baseVal;
                int baseBg = ThemeTokens.parseHex(parts[0]);
                int baseBg2 = ThemeTokens.parseHex(parts[1]);
                return SurfaceToneAdjuster.adjustColdStartSlot(idx, baseBg, baseBg2, baseBg, baseVal, night, tone);
            }
            ThemeTokens def = ThemePalettes.defaultSkinTokens(ThemePrefs.SKIN_SHISE, night);
            int baseVal = slotColor(def, idx);
            if (idx == 7) {
                String shiseAcc = AccentAdjuster.normalizeHex6(
                    m.get(night ? ThemePrefs.KEY_SHISE_ACCENT_DARK : ThemePrefs.KEY_SHISE_ACCENT_LIGHT));
                if (!shiseAcc.isEmpty()) baseVal = ThemeTokens.parseHex(shiseAcc);
            }
            if (tone.isDefault()) return baseVal;
            return SurfaceToneAdjuster.adjustColdStartSlot(idx, def.bg, def.bg2, def.bg, baseVal, night, tone);
        }
        ThemeTokens baseT = ThemePalettes.defaultSkinTokens(skin, night);
        ThemeTokens accT = !userAccent.isEmpty()
            ? AccentAdjuster.applyCustomAccent(baseT, skin, night, userAccent)
            : baseT;
        ThemeTokens finalT = tone.isDefault() ? accT : SurfaceToneAdjuster.apply(accT, night, tone);
        return slotColor(finalT, idx);
    }

    public static boolean isNightFromPrefs(Map<String, String> ui, boolean systemNight) {
        String p = ui == null ? "auto" : ui.get(ThemePrefs.KEY_THEME);
        return ThemePrefs.isDarkModePref(p, systemNight);
    }

    public static boolean night(Context c) {
        String p = c == null ? "auto" : NativeHostBridge.readUiPrefs(c).get(ThemePrefs.KEY_THEME);
        if ("dark".equals(p)) return true;
        if ("light".equals(p)) return false;
        return (Resources.getSystem().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int keyIndex(String k) {
        if (k == null) return -1;
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i].equals(k)) return i;
        }
        return -1;
    }

    private static int slotColor(ThemeTokens t, int idx) {
        return switch (idx) {
            case 0 -> t.bg;
            case 1 -> t.bg2;
            case 2 -> t.bg4;
            case 3 -> t.borderSubtle;
            case 4 -> t.fg;
            case 5 -> t.fgSub;
            case 6 -> t.fg3Decor;
            default -> t.accent;
        };
    }
}
