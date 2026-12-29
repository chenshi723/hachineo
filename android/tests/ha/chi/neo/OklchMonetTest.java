package ha.chi.neo;

import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.OklchMonet;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UserFontStore;

/**
 * 纯 JVM OKLCH Monet 拾色引擎与 ThemePrefs / NativeFontLoader 排版偏好单测。
 * 零 android.graphics.Color.parseColor，零 Context（Tier-2 -cp "$OUT:$AJAR" 执行）。
 */
public final class OklchMonetTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkClose(double actual, double expected, double eps, String msg) {
        if (Double.isNaN(actual) || Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static double relLum(int argb) {
        return 0.2126 * lin((argb >> 16) & 0xFF)
            + 0.7152 * lin((argb >> 8) & 0xFF)
            + 0.0722 * lin(argb & 0xFF);
    }

    private static double lin(int c) {
        double v = c / 255.0;
        return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    private static int r(int argb) { return (argb >> 16) & 0xFF; }
    private static int g(int argb) { return (argb >> 8) & 0xFF; }
    private static int b(int argb) { return argb & 0xFF; }

    private static double angularDiff(double h1, double h2) {
        double d = Math.abs(h1 - h2) % (2.0 * Math.PI);
        return d > Math.PI ? (2.0 * Math.PI - d) : d;
    }

    public static void main(String[] args) {
        testNormalizeSeed();
        testShiseDefaultSeedLightAndDark();
        testCustomRedAndGreenSeeds();
        testGrayGuard();
        testPal8CommaStringAndIsPal8();
        testThemePrefsAndFontSizing();

        System.out.println("PASS OklchMonetTest (" + passed + " assertions)");
    }

    private static void testNormalizeSeed() {
        check(OklchMonet.DEFAULT_SEED.equals("#4285f4"), "DEFAULT_SEED == #4285f4");
        check("#4285f4".equals(OklchMonet.normalizeSeed(null)), "null -> default seed");
        check("#4285f4".equals(OklchMonet.normalizeSeed("")), "empty -> default seed");
        check("#4285f4".equals(OklchMonet.normalizeSeed("   ")), "blank -> default seed");
        check("#4285f4".equals(OklchMonet.normalizeSeed("invalid")), "invalid -> default seed");
        check("#4285f4".equals(OklchMonet.normalizeSeed("#xyz123")), "non-hex -> default seed");
        check("#4285f4".equals(OklchMonet.normalizeSeed("#12345")), "5-char hex -> default seed");
        check("#4285f4".equals(OklchMonet.normalizeSeed("#1234567")), "7-char hex -> default seed");
        check("#abcdef".equals(OklchMonet.normalizeSeed("#ABCDEF")), "6-char uppercase -> lowercase");
        check("#4285f4".equals(OklchMonet.normalizeSeed("  #4285F4  ")), "trimmed uppercase -> lowercase");
        check("#12ab34".equals(OklchMonet.normalizeSeed("#FF12AB34")), "8-char ARGB strips alpha & lowercases");
        check("#e53935".equals(OklchMonet.normalizeSeed("#80E53935")), "8-char translucent ARGB strips alpha");
    }

    private static void testShiseDefaultSeedLightAndDark() {
        ThemeTokens light = OklchMonet.shiseScheme("#4285f4", false, 1.0f, false);
        ThemeTokens dark = OklchMonet.shiseScheme("#4285f4", true, 1.1f, true);

        // Light luminance ordering: bg > bg2 > bg3 > bg4 > fg
        check(relLum(light.bg) > relLum(light.bg2), "shise light: L(bg) > L(bg2)");
        check(relLum(light.bg2) > relLum(light.bg3), "shise light: L(bg2) > L(bg3)");
        check(relLum(light.bg3) > relLum(light.bg4), "shise light: L(bg3) > L(bg4)");
        check(relLum(light.bg) > relLum(light.fg), "shise light: L(bg) > L(fg)");
        check(relLum(light.fgSub) > relLum(light.fg), "shise light: fgSub softer than fg");
        check(relLum(light.pc) > relLum(light.onPc), "shise light: L(pc) > L(onPc)");

        // Dark luminance ordering: bg < bg2 < bg3 < bg4 < fg
        check(relLum(dark.bg) < relLum(dark.bg2), "shise dark: L(bg) < L(bg2)");
        check(relLum(dark.bg2) < relLum(dark.bg3), "shise dark: L(bg2) < L(bg3)");
        check(relLum(dark.bg3) < relLum(dark.bg4), "shise dark: L(bg3) < L(bg4)");
        check(relLum(dark.bg) < relLum(dark.fg), "shise dark: L(bg) < L(fg)");
        check(relLum(dark.fgSub) < relLum(dark.fg), "shise dark: fgSub softer than fg");
        check(relLum(dark.pc) < relLum(dark.onPc), "shise dark: L(pc) < L(onPc)");

        // Cross-mode polarity
        check(relLum(light.bg) > relLum(dark.bg), "shise light bg brighter than dark bg");
        check(relLum(dark.fg) > relLum(light.fg), "shise dark fg brighter than light fg");

        // Blue channel dominance for default blue seed
        check(b(light.accent) > r(light.accent) && b(light.accent) > g(light.accent),
            "shise #4285f4 light accent is blue-dominant");
        check(b(dark.accent) > r(dark.accent) && b(dark.accent) > g(dark.accent),
            "shise #4285f4 dark accent is blue-dominant");

        // Zero-border geometry + typography forwarding
        checkClose(light.borderCardDp, 0f, 1e-5, "shise light borderCardDp == 0");
        checkClose(light.borderBubbleDp, 0f, 1e-5, "shise light borderBubbleDp == 0");
        check(!light.hasHairline, "shise light !hasHairline");
        checkClose(light.cornerCardDp, 16f, 1e-5, "shise light cornerCardDp == 16");
        checkClose(light.cornerBubbleDp, 20f, 1e-5, "shise light cornerBubbleDp == 20");
        checkClose(light.cornerChipDp, 16f, 1e-5, "shise light cornerChipDp == 16");
        checkClose(light.fontScale, 1.0f, 1e-5, "shise light fontScale == 1.0");
        check(!light.useSerif, "shise light useSerif == false");

        checkClose(dark.borderCardDp, 0f, 1e-5, "shise dark borderCardDp == 0");
        checkClose(dark.borderBubbleDp, 0f, 1e-5, "shise dark borderBubbleDp == 0");
        check(!dark.hasHairline, "shise dark !hasHairline");
        checkClose(dark.fontScale, 1.1f, 1e-5, "shise dark fontScale == 1.1");
        check(dark.useSerif, "shise dark useSerif == true");
    }

    private static void testCustomRedAndGreenSeeds() {
        double redSeedHue = OklchMonet.rgbToOklch("#e53935")[2];
        for (boolean dark : new boolean[] { false, true }) {
            String tag = "red-" + (dark ? "dark" : "light");
            ThemeTokens t = OklchMonet.shiseScheme("#e53935", dark, 1.0f, false);
            check(r(t.accent) > g(t.accent) && r(t.accent) > b(t.accent), tag + " accent R-dominant");
            check(r(t.pc) > g(t.pc) && r(t.pc) > b(t.pc), tag + " pc R-dominant");
            check(r(t.sc) > g(t.sc) && r(t.sc) > b(t.sc), tag + " sc R-dominant");
            double accentHue = OklchMonet.rgbToOklch(ThemeTokens.toLowerHex(t.accent))[2];
            check(angularDiff(redSeedHue, accentHue) < 0.25, tag + " zero arbitrary hue shift on red accent");
        }

        double greenSeedHue = OklchMonet.rgbToOklch("#2e7d32")[2];
        for (boolean dark : new boolean[] { false, true }) {
            String tag = "green-" + (dark ? "dark" : "light");
            ThemeTokens t = OklchMonet.shiseScheme("#2e7d32", dark, 1.0f, false);
            check(g(t.accent) > r(t.accent) && g(t.accent) > b(t.accent), tag + " accent G-dominant");
            check(g(t.pc) > r(t.pc) && g(t.pc) > b(t.pc), tag + " pc G-dominant");
            check(g(t.sc) > r(t.sc) && g(t.sc) > b(t.sc), tag + " sc G-dominant");
            double accentHue = OklchMonet.rgbToOklch(ThemeTokens.toLowerHex(t.accent))[2];
            check(angularDiff(greenSeedHue, accentHue) < 0.25, tag + " zero arbitrary hue shift on green accent");
        }
    }

    private static void testGrayGuard() {
        String[] grays = { "#808080", "#000000", "#ffffff" };
        for (String seed : grays) {
            double[] lch = OklchMonet.rgbToOklch(seed);
            check(lch[1] < 0.02, "gray seed " + seed + " has C < 0.02");
            for (boolean dark : new boolean[] { false, true }) {
                String tag = "gray(" + seed + "," + (dark ? "dark" : "light") + ")";
                ThemeTokens t = OklchMonet.shiseScheme(seed, dark, 1.0f, false);
                double accentC = OklchMonet.rgbToOklch(ThemeTokens.toLowerHex(t.accent))[1];
                double bgC = OklchMonet.rgbToOklch(ThemeTokens.toLowerHex(t.bg))[1];
                double pcC = OklchMonet.rgbToOklch(ThemeTokens.toLowerHex(t.pc))[1];
                check(accentC <= 0.02, tag + " accent stays neutral (C <= 0.02)");
                check(bgC <= 0.015, tag + " bg stays neutral (C <= 0.015)");
                check(pcC <= 0.02, tag + " pc stays neutral (C <= 0.02)");
                if (dark) {
                    check(relLum(t.fg) > relLum(t.bg), tag + " dark fg brighter than bg");
                } else {
                    check(relLum(t.bg) > relLum(t.fg), tag + " light bg brighter than fg");
                }
            }
        }
    }

    private static void testPal8CommaStringAndIsPal8() {
        String[] seeds = { "#4285f4", "#e53935", "#2e7d32", "#808080" };
        for (String seed : seeds) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens t = OklchMonet.shiseScheme(seed, dark, 1.0f, false);
                String pal = OklchMonet.pal8CommaString(t);
                String palFromHex = OklchMonet.pal8CommaString(seed, dark);
                check(pal.equals(palFromHex), "pal8CommaString overloads match for " + seed + " dark=" + dark);
                check(pal.matches("#[0-9a-f]{6}(,#[0-9a-f]{6}){7}"),
                    "pal8CommaString matches lowercase 8-hex pattern");
                check(ThemePrefs.isPal8(pal), "ThemePrefs.isPal8 accepts generated palette");

                String[] parts = pal.split(",");
                check(parts.length == 8, "pal8CommaString has exactly 8 entries");
                check(parts[0].equals(ThemeTokens.toLowerHex(t.bg)), "pal8[0] == bg");
                check(parts[1].equals(ThemeTokens.toLowerHex(t.bg2)), "pal8[1] == bg2");
                check(parts[2].equals(ThemeTokens.toLowerHex(t.bg4)), "pal8[2] == bg4");
                check(parts[3].equals(ThemeTokens.toLowerHex(t.borderSubtle)), "pal8[3] == borderSubtle");
                check(parts[4].equals(ThemeTokens.toLowerHex(t.fg)), "pal8[4] == fg");
                check(parts[5].equals(ThemeTokens.toLowerHex(t.fgSub)), "pal8[5] == fgSub");
                check(parts[6].equals(ThemeTokens.toLowerHex(t.fg3Decor)), "pal8[6] == fg3Decor");
                check(parts[7].equals(ThemeTokens.toLowerHex(t.accent)), "pal8[7] == accent");
            }
        }

        check(!ThemePrefs.isPal8(null), "isPal8(null) == false");
        check(!ThemePrefs.isPal8(""), "isPal8(\"\") == false");
        check(!ThemePrefs.isPal8("#FFFFFF,#111111,#222222,#333333,#444444,#555555,#666666,#777777"),
            "isPal8 rejects uppercase hex");
        check(!ThemePrefs.isPal8("#111111,#222222,#333333,#444444,#555555,#666666,#777777"),
            "isPal8 rejects 7 entries");
        check(!ThemePrefs.isPal8("#111111,#222222,#333333,#444444,#555555,#666666,#777777,#888888,#999999"),
            "isPal8 rejects 9 entries");
        check(!ThemePrefs.isPal8("#111111,#222222,#333333,#444444,#555555,#666666,#777777,#gggggg"),
            "isPal8 rejects non-hex chars");
    }

    private static void testThemePrefsAndFontSizing() {
        // Legacy preset migration
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.migrateLegacyPreset("PAPER")), "PAPER -> shise");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.migrateLegacyPreset("MONET")), "MONET -> shise");
        check(ThemePrefs.SKIN_QIUSUO.equals(ThemePrefs.migrateLegacyPreset("MINIMAL")), "MINIMAL -> qiusuo");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.migrateLegacyPreset("shise")), "shise passthrough");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.migrateLegacyPreset("native")), "removed native -> shise");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.normalizeSkin("native")), "normalizeSkin(native) -> shise");
        check(ThemePrefs.SKIN_QIUSUO.equals(ThemePrefs.migrateLegacyPreset("qiusuo")), "qiusuo passthrough");
        check(ThemePrefs.SKIN_ZHUYUE.equals(ThemePrefs.migrateLegacyPreset("zhuyue")), "zhuyue passthrough");
        check(ThemePrefs.SKIN_SUJIAN.equals(ThemePrefs.migrateLegacyPreset("sujian")), "sujian passthrough");
        check(ThemePrefs.SKIN_SUJIAN.equals(ThemePrefs.normalizeSkin("sujian")), "normalizeSkin(sujian)");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.migrateLegacyPreset("goucheng")), "removed goucheng -> shise");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.normalizeSkin("goucheng")), "normalizeSkin(goucheng) -> shise");
        ThemePrefs legacyGc = new ThemePrefs("goucheng", "light", "serif", "m", "", "");
        check(ThemePrefs.SKIN_SHISE.equals(legacyGc.skin), "ctor falls back removed goucheng -> shise");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.migrateLegacyPreset(null)), "null -> shise");
        check(ThemePrefs.SKIN_SHISE.equals(ThemePrefs.migrateLegacyPreset("BOGUS")), "unknown -> shise");

        // Font scale & bodySp (aligned with gateway/web/style.css:2643-2645: 13.5 / 14.5 / 16 / 18)
        checkClose(ThemePrefs.fontScaleForKey("s"), 13.5f / 14.5f, 1e-5, "fontScaleForKey(s)");
        checkClose(ThemePrefs.fontScaleForKey("m"), 1.0f, 1e-5, "fontScaleForKey(m)");
        checkClose(ThemePrefs.fontScaleForKey("l"), 16.0f / 14.5f, 1e-5, "fontScaleForKey(l)");
        checkClose(ThemePrefs.fontScaleForKey("xl"), 18.0f / 14.5f, 1e-5, "fontScaleForKey(xl)");
        checkClose(ThemePrefs.fontScaleForKey(null), 1.0f, 1e-5, "fontScaleForKey(null) -> 1.0");
        checkClose(ThemePrefs.fontScaleForKey("unknown"), 1.0f, 1e-5, "fontScaleForKey(unknown) -> 1.0");

        checkClose(NativeFontLoader.bodySpForFs("s"), 13.5f, 1e-5, "bodySpForFs(s) == 13.5");
        checkClose(NativeFontLoader.bodySpForFs("m"), 14.5f, 1e-5, "bodySpForFs(m) == 14.5");
        checkClose(NativeFontLoader.bodySpForFs("l"), 16.0f, 1e-5, "bodySpForFs(l) == 16.0");
        checkClose(NativeFontLoader.bodySpForFs("xl"), 18.0f, 1e-5, "bodySpForFs(xl) == 18.0");
        checkClose(NativeFontLoader.bodySpForFs(null), 14.5f, 1e-5, "bodySpForFs(null) -> 14.5");
        checkClose(NativeFontLoader.bodySpForFs("xxl"), 14.5f, 1e-5, "bodySpForFs(unknown) -> 14.5");
        checkClose(NativeFontLoader.LINE_SPACING_MULTIPLIER, 1.48f, 1e-5, "LINE_SPACING_MULTIPLIER == 1.48f");
        check("tnum".equals(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS), "MONO_FONT_FEATURE_SETTINGS == tnum");

        // useSerifForKey & useSystemUiFont & ThemePrefs pure-JVM helpers (aligned with theme.js default readfont=serif)
        check(ThemePrefs.useSerifForKey(null), "useSerifForKey(null) == true (Web default serif)");
        check(!ThemePrefs.useSerifForKey("sans"), "useSerifForKey(sans) == false");
        check(ThemePrefs.useSerifForKey("serif"), "useSerifForKey(serif) == true");
        check(!ThemePrefs.useSystemUiFont(null), "useSystemUiFont(null) == false (Web default cc)");
        check(!ThemePrefs.useSystemUiFont("cc"), "useSystemUiFont(cc) == false");
        check(ThemePrefs.useSystemUiFont("system"), "useSystemUiFont(system) == true");

        ThemePrefs base = new ThemePrefs("PAPER", "bad", "serif", "bad", null, null);
        check(ThemePrefs.SKIN_SHISE.equals(base.skin), "ctor migrates PAPER -> shise");
        check("ss-auto".equals(base.encodeWebThemePref()), "shise encodes explicit ss- prefix");
        check("qs-auto".equals(base.withSkin("qiusuo").encodeWebThemePref()), "qiusuo encodes explicit qs- prefix");
        check("zy-auto".equals(base.withSkin("zhuyue").encodeWebThemePref()), "zhuyue encodes explicit zy- prefix");
        check("sj-auto".equals(base.withSkin("sujian").encodeWebThemePref()), "sujian encodes explicit sj- prefix");
        check("auto".equals(base.mode), "ctor normalizes invalid mode -> auto");
        check("serif".equals(base.readfont), "ctor preserves serif");
        check("cc".equals(base.uifont), "6-arg ctor defaults uifont -> cc");
        check("m".equals(base.fs), "ctor normalizes invalid fs -> m");
        check("".equals(base.palLight) && "".equals(base.palDark), "ctor normalizes null pal -> empty");

        ThemePrefs defaultRf = new ThemePrefs("qiusuo", "light", null, "m", "", "");
        check("serif".equals(defaultRf.readfont), "ctor normalizes null readfont -> serif");

        // User-imported custom font slot ("u:<12-hex>") preservation & validation
        check(UserFontStore.isUserFontPref("u:2c460a7a7106"), "isUserFontPref accepts valid 12-hex id");
        check(!UserFontStore.isUserFontPref("u:2C460A7A7106"), "isUserFontPref rejects uppercase hex");
        check(!UserFontStore.isUserFontPref("u:short"), "isUserFontPref rejects short id");
        check("2c460a7a7106".equals(UserFontStore.userFontId("u:2c460a7a7106")), "userFontId extracts 12-hex id");
        check("".equals(UserFontStore.userFontId("serif")), "userFontId empty for builtin slot");
        ThemePrefs customFonts = new ThemePrefs("qiusuo", "light", "u:2c460a7a7106", "u:2c460a7a7106", "s", "", "");
        check("u:2c460a7a7106".equals(customFonts.uifont) && "u:2c460a7a7106".equals(customFonts.readfont),
            "ThemePrefs preserves valid user-imported u:<id> in both uifont and readfont");
        check(ThemePrefs.useSerifForKey(customFonts.readfont),
            "user-imported readfont keeps serif fallback & 1.78 line-height (matching Web)");
        ThemePrefs badCustom = new ThemePrefs("qiusuo", "light", "u:../evil", "u:zzzzzzzzzzzz", "m", "", "");
        check("cc".equals(badCustom.uifont) && "serif".equals(badCustom.readfont),
            "ThemePrefs rejects invalid u: values cleanly");

        ThemePrefs mutated = base.withSkin("zhuyue").withMode("dark").withReadFont("sans").withUiFont("system").withFs("xl");
        check("zhuyue".equals(mutated.skin) && "dark".equals(mutated.mode)
            && "sans".equals(mutated.readfont) && "system".equals(mutated.uifont)
            && "xl".equals(mutated.fs), "with* copy helpers update fields");
        check(ThemePrefs.SKIN_SHISE.equals(base.withSkin("goucheng").skin),
            "withSkin(goucheng) silently falls back to shise");
        check("shise".equals(base.skin) && "auto".equals(base.mode) && "cc".equals(base.uifont),
            "with* keeps original immutable");

        check(ThemePrefs.isModeDark(null, "dark"), "isModeDark(null, dark) == true");
        check(!ThemePrefs.isModeDark(null, "light"), "isModeDark(null, light) == false");
        check(!ThemePrefs.isModeDark(null, "auto"), "isModeDark(null, auto) == false");
    }
}
