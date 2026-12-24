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

    private static final String[] SHISE_DARK = { "#101318", "#171c24", "#212834", "#3b4454", "#e3e8f0", "#b8c3d4", "#8693a6", "#8ab4f8" };
    private static final String[] SHISE_LIGHT = { "#f8faff", "#f0f4fc", "#e6edf9", "#c8d3e6", "#161b24", "#424c5c", "#6c788a", "#1a73e8" };
    private static final String[] ZY_DARK = { "#111111", "#1f1f1f", "#292929", "#2b2b2b", "#f2f2f2", "#bdbdbd", "#7a7a7a", "#f2f2f2" };
    private static final String[] ZY_LIGHT = { "#ffffff", "#ffffff", "#f5f5f5", "#eeeeee", "#141414", "#5c5c5c", "#9a9a9a", "#141414" };
    private static final String[] QS_DARK = { "#151517", "#232324", "#2c2c2e", "#2f3033", "#f9fafb", "#cfd3d6", "#81858c", "#5686fe" };
    private static final String[] QS_LIGHT = { "#ffffff", "#ffffff", "#f1f3f5", "#e5e7eb", "#0f1115", "#61666b", "#81858c", "#4176e6" };
    private static final String[] NATIVE_DARK = { "#1f1e1d", "#262624", "#2f2e2b", "#3a3935", "#ece9e1", "#aaa59b", "#7f7a70", "#d97757" };
    private static final String[] NATIVE_LIGHT = { "#faf9f5", "#faf9f5", "#efece4", "#e0dcd0", "#29261f", "#5d594f", "#8b867a", "#c96442" };

    private static final int ZY_DOT_LIGHT = 0xFF2B80F7;
    private static final int ZY_DOT_DARK = 0xFF3A8EF6;

    private UiPaletteCompat() {}

    public static int pal(Context c, boolean night, String k) {
        return palFromPrefs(NativeHostBridge.readUiPrefs(c), night, k);
    }

    /** 启动标识圆心点取色（供根包 Mark 与冷启动界面调用，复用统一皮肤迁移与强调色读取顺序）。 */
    public static int dotColor(Context c, boolean night) {
        return dotColorFromPrefs(NativeHostBridge.readUiPrefs(c), night);
    }

    /** 纯 JVM 标识圆心点取色：逐月在无有效自定义强调色时用专属蓝，其余情况与 accent 同序。 */
    public static int dotColorFromPrefs(Map<String, String> ui, boolean night) {
        Map<String, String> m = ui == null ? Map.of() : ui;
        String skin = ThemePrefs.normalizeSkin(m.get(ThemePrefs.KEY_SKIN));
        String userAccent = ThemePrefs.readAccentOverride(m, night);
        if (ThemePrefs.SKIN_ZHUYUE.equals(skin) && userAccent.isEmpty()) {
            return night ? ZY_DOT_DARK : ZY_DOT_LIGHT;
        }
        return palFromPrefs(m, night, "accent");
    }

    /**
     * 纯 JVM 冷启动读色解析（与 NativeTheme.resolveTokens 对齐）：
     * - 皮肤统一经 ThemePrefs.normalizeSkin 迁移（含 PAPER/MONET/MINIMAL/goucheng/null）；
     * - 强调色统一经 ThemePrefs.readAccentOverride 按「亮暗专值 -> 通用值 -> 空」读取；
     * - 拾色按自定义强调色种子走 OKLCH 色板，未自定义时读已同步 pal_light/pal_dark（无色板时 accent 回落 shise_accent_* -> 默认）；
     * - 非拾色（原生/求索/逐月）忽略 pal_light/pal_dark，自定义强调色按 AccentAdjuster.readableColor(>=4.5) 调优。
     */
    public static int palFromPrefs(Map<String, String> ui, boolean night, String k) {
        int idx = keyIndex(k);
        if (idx < 0) throw new IllegalArgumentException(String.valueOf(k));
        Map<String, String> m = ui == null ? Map.of() : ui;
        String skin = ThemePrefs.normalizeSkin(m.get(ThemePrefs.KEY_SKIN));
        String userAccent = ThemePrefs.readAccentOverride(m, night);
        if (ThemePrefs.SKIN_SHISE.equals(skin)) {
            if (!userAccent.isEmpty()) {
                ThemeTokens t = OklchMonet.shiseScheme(userAccent, night, 1.0f, false);
                return shiseSlotColor(t, idx);
            }
            String ownPal = m.get(night ? ThemePrefs.KEY_PAL_DARK : ThemePrefs.KEY_PAL_LIGHT);
            if (ThemePrefs.isPal8(ownPal)) {
                return ThemeTokens.parseHex(ownPal.split(",")[idx]);
            }
            if (idx == 7) {
                String shiseAcc = AccentAdjuster.normalizeHex6(
                    m.get(night ? ThemePrefs.KEY_SHISE_ACCENT_DARK : ThemePrefs.KEY_SHISE_ACCENT_LIGHT));
                if (!shiseAcc.isEmpty()) return ThemeTokens.parseHex(shiseAcc);
            }
            return ThemeTokens.parseHex((night ? SHISE_DARK : SHISE_LIGHT)[idx]);
        }
        String[] base = defaultPalette(skin, night);
        if (idx == 7 && !userAccent.isEmpty()) {
            int bg = ThemeTokens.parseHex(base[0]);
            return AccentAdjuster.readableColor(ThemeTokens.parseHex(userAccent), bg, 4.5);
        }
        return ThemeTokens.parseHex(base[idx]);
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

    private static int shiseSlotColor(ThemeTokens t, int idx) {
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

    private static String[] defaultPalette(String skin, boolean night) {
        if (ThemePrefs.SKIN_NATIVE.equals(skin)) return night ? NATIVE_DARK : NATIVE_LIGHT;
        if (ThemePrefs.SKIN_ZHUYUE.equals(skin)) return night ? ZY_DARK : ZY_LIGHT;
        if (ThemePrefs.SKIN_QIUSUO.equals(skin)) return night ? QS_DARK : QS_LIGHT;
        return night ? SHISE_DARK : SHISE_LIGHT;
    }
}
