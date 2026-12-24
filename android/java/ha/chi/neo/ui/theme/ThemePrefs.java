package ha.chi.neo.ui.theme;

import android.content.Context;
import android.content.res.Configuration;

import ha.chi.neo.NativeHostBridge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * `"ui"` SharedPreferences 读写与旧主题迁移（纯 JVM 辅助方法零 Stub! 调用）。
 */
public final class ThemePrefs {
    public static final String KEY_SKIN = "skin";
    public static final String KEY_THEME = "theme";
    public static final String KEY_UIFONT = "uifont";
    public static final String KEY_READFONT = "readfont";
    public static final String KEY_FS = "fs";
    public static final String KEY_PAL_LIGHT = "pal_light";
    public static final String KEY_PAL_DARK = "pal_dark";
    public static final String KEY_ACCENT_LIGHT = "accent_light";
    public static final String KEY_ACCENT_DARK = "accent_dark";
    public static final String KEY_ACCENT = "accent";
    public static final String KEY_SHISE_ACCENT_LIGHT = "shise_accent_light";
    public static final String KEY_SHISE_ACCENT_DARK = "shise_accent_dark";
    public static final String KEY_DRAWER_W = "drawer_w";

    public static final int DEFAULT_DRAWER_W_DP = 286;
    public static final int MIN_DRAWER_W_DP = 240;
    public static final int MAX_DRAWER_W_DP = 560;

    public static final String SKIN_SHISE = "shise";
    public static final String SKIN_NATIVE = "native";
    public static final String SKIN_QIUSUO = "qiusuo";
    public static final String SKIN_ZHUYUE = "zhuyue";

    public final String skin;
    public final String mode;
    public final String uifont;
    public final String readfont;
    public final String fs;
    public final String palLight;
    public final String palDark;

    public ThemePrefs(String skin, String mode, String readfont, String fs, String palLight, String palDark) {
        this(skin, mode, "cc", readfont, fs, palLight, palDark);
    }

    public ThemePrefs(String skin, String mode, String uifont, String readfont, String fs, String palLight, String palDark) {
        this.skin = normalizeSkin(skin);
        this.mode = normalizeMode(mode);
        this.uifont = normalizeUiFont(uifont);
        this.readfont = normalizeReadFont(readfont);
        this.fs = normalizeFs(fs);
        this.palLight = palLight == null ? "" : palLight;
        this.palDark = palDark == null ? "" : palDark;
    }

    public static String migrateLegacyPreset(String legacy) {
        if (legacy == null) return SKIN_SHISE;
        return switch (legacy) {
            case "PAPER" -> SKIN_NATIVE;
            case "MONET" -> SKIN_SHISE;
            case "MINIMAL" -> SKIN_QIUSUO;
            case SKIN_SHISE, SKIN_NATIVE, SKIN_QIUSUO, SKIN_ZHUYUE -> legacy;
            default -> SKIN_SHISE;
        };
    }

    public static float fontScaleForKey(String fs) {
        if (fs == null) return 1.0f;
        return switch (fs) {
            case "s" -> 13.5f / 14.5f;
            case "l" -> 16.0f / 14.5f;
            case "xl" -> 18.0f / 14.5f;
            default -> 1.0f;
        };
    }

    public static boolean useSerifForKey(String readfont) {
        return !"sans".equals(readfont);
    }

    public static boolean useSystemUiFont(String uifont) {
        return "system".equals(uifont);
    }

    public ThemePrefs withSkin(String nextSkin) {
        return new ThemePrefs(nextSkin, mode, uifont, readfont, fs, palLight, palDark);
    }

    public ThemePrefs withMode(String nextMode) {
        return new ThemePrefs(skin, nextMode, uifont, readfont, fs, palLight, palDark);
    }

    public ThemePrefs withUiFont(String nextUiFont) {
        return new ThemePrefs(skin, mode, nextUiFont, readfont, fs, palLight, palDark);
    }

    public ThemePrefs withReadFont(String nextReadFont) {
        return new ThemePrefs(skin, mode, uifont, nextReadFont, fs, palLight, palDark);
    }

    /** 将 (skin, mode) 编码为主力 theme.js 约定的 cc.theme 字符串（如 ss-auto / qs-dark / light）。 */
    public String encodeWebThemePref() {
        String prefix = switch (skin) {
            case SKIN_QIUSUO -> "qs-";
            case SKIN_ZHUYUE -> "zy-";
            case SKIN_SHISE -> "ss-";
            default -> "";
        };
        return prefix + mode;
    }

    public ThemePrefs withFs(String nextFs) {
        return new ThemePrefs(skin, mode, uifont, readfont, nextFs, palLight, palDark);
    }

    public static boolean isDarkModePref(String mode, boolean systemNight) {
        if ("dark".equals(mode)) return true;
        if ("light".equals(mode)) return false;
        return systemNight;
    }

    public static boolean isModeDark(Context ctx, String mode) {
        if ("dark".equals(mode)) return true;
        if ("light".equals(mode)) return false;
        if (ctx == null || ctx.getResources() == null || ctx.getResources().getConfiguration() == null) {
            return false;
        }
        return (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    }

    public static ThemePrefs read(Context ctx) {
        return readFrom(NativeHostBridge.readUiPrefs(ctx));
    }

    public static ThemePrefs readFrom(Map<String, String> m) {
        if (m == null) m = Map.of();
        return new ThemePrefs(
            m.get(KEY_SKIN),
            m.get(KEY_THEME),
            m.get(KEY_UIFONT),
            m.get(KEY_READFONT),
            m.get(KEY_FS),
            m.get(KEY_PAL_LIGHT),
            m.get(KEY_PAL_DARK)
        );
    }

    public static void saveSkin(Context ctx, String skin) {
        NativeHostBridge.writeUiPref(ctx, KEY_SKIN, normalizeSkin(skin));
    }

    public static void saveMode(Context ctx, String mode) {
        NativeHostBridge.writeUiPref(ctx, KEY_THEME, normalizeMode(mode));
    }

    public static void saveUiFont(Context ctx, String uifont) {
        NativeHostBridge.writeUiPref(ctx, KEY_UIFONT, normalizeUiFont(uifont));
    }

    public static void saveReadFont(Context ctx, String readfont) {
        NativeHostBridge.writeUiPref(ctx, KEY_READFONT, normalizeReadFont(readfont));
    }

    public static void saveFontSize(Context ctx, String fs) {
        NativeHostBridge.writeUiPref(ctx, KEY_FS, normalizeFs(fs));
    }

    public static void saveAccent(Context ctx, String hex) {
        if (ctx == null) return;
        String norm = AccentAdjuster.normalizeHex6(hex);
        NativeHostBridge.writeUiPref(ctx, KEY_ACCENT_LIGHT, "");
        NativeHostBridge.writeUiPref(ctx, KEY_ACCENT_DARK, "");
        NativeHostBridge.writeUiPref(ctx, KEY_ACCENT, norm);
    }

    /** 纯 JVM 映射 saveAccent 落盘语义（清亮暗专值并写归一化通用强调色），供冷暖启动对拍校验。 */
    public static Map<String, String> withSavedAccent(Map<String, String> prev, String hex) {
        LinkedHashMap<String, String> next = new LinkedHashMap<>();
        if (prev != null) next.putAll(prev);
        next.put(KEY_ACCENT_LIGHT, "");
        next.put(KEY_ACCENT_DARK, "");
        next.put(KEY_ACCENT, AccentAdjuster.normalizeHex6(hex));
        return Collections.unmodifiableMap(next);
    }

    public static void syncShisePalettes(Context ctx, String light8, String dark8) {
        if (isPal8(light8)) NativeHostBridge.writeUiPref(ctx, KEY_PAL_LIGHT, light8);
        if (isPal8(dark8)) NativeHostBridge.writeUiPref(ctx, KEY_PAL_DARK, dark8);
    }

    public static void syncShiseAccentPrefs(Context ctx, String lightHex, String darkHex) {
        if (ctx == null) return;
        if (isHex6(lightHex)) NativeHostBridge.writeUiPref(ctx, KEY_SHISE_ACCENT_LIGHT, lightHex);
        if (isHex6(darkHex)) NativeHostBridge.writeUiPref(ctx, KEY_SHISE_ACCENT_DARK, darkHex);
    }

    public static String readAccentOverride(Context ctx, boolean dark) {
        if (ctx == null) return "";
        return readAccentOverride(NativeHostBridge.readUiPrefs(ctx), dark);
    }

    /** 统一强调色读取优先级（冷启动与运行态共用）：亮暗专值 accent_dark/accent_light -> 通用值 accent -> 空。 */
    public static String readAccentOverride(Map<String, String> m, boolean dark) {
        if (m == null || m.isEmpty()) return "";
        String scoped = AccentAdjuster.normalizeHex6(m.get(dark ? KEY_ACCENT_DARK : KEY_ACCENT_LIGHT));
        if (!scoped.isEmpty()) return scoped;
        return AccentAdjuster.normalizeHex6(m.get(KEY_ACCENT));
    }

    public static int clampDrawerWidthDp(int widthDp) {
        return Math.max(MIN_DRAWER_W_DP, Math.min(MAX_DRAWER_W_DP, widthDp));
    }

    public static int readDrawerWidthDp(Context ctx) {
        if (ctx == null) return DEFAULT_DRAWER_W_DP;
        String raw = NativeHostBridge.readUiPrefs(ctx).get(KEY_DRAWER_W);
        if (raw == null || raw.trim().isEmpty()) return DEFAULT_DRAWER_W_DP;
        try {
            return clampDrawerWidthDp(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            /* 非法宽度字符串回退默认 286dp */
            return DEFAULT_DRAWER_W_DP;
        }
    }

    public static void saveDrawerWidthDp(Context ctx, int widthDp) {
        if (ctx == null) return;
        NativeHostBridge.writeUiPref(ctx, KEY_DRAWER_W, String.valueOf(clampDrawerWidthDp(widthDp)));
    }

    public static boolean isPal8(String v) {
        return v != null && v.matches("#[0-9a-f]{6}(,#[0-9a-f]{6}){7}");
    }

    private static boolean isHex6(String v) {
        return v != null && v.matches("#[0-9a-f]{6}");
    }

    public static String normalizeSkin(String raw) {
        if (raw == null) return SKIN_SHISE;
        return switch (raw) {
            case SKIN_SHISE, SKIN_NATIVE, SKIN_QIUSUO, SKIN_ZHUYUE -> raw;
            default -> migrateLegacyPreset(raw);
        };
    }

    private static String normalizeMode(String m) {
        return "light".equals(m) || "dark".equals(m) ? m : "auto";
    }

    private static String normalizeUiFont(String f) {
        if ("system".equals(f)) return "system";
        return UserFontStore.isUserFontPref(f) ? f : "cc";
    }

    private static String normalizeReadFont(String f) {
        if ("sans".equals(f)) return "sans";
        return UserFontStore.isUserFontPref(f) ? f : "serif";
    }

    private static String normalizeFs(String f) {
        return "s".equals(f) || "l".equals(f) || "xl".equals(f) ? f : "m";
    }
}
