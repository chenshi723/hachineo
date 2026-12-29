package ha.chi.neo;

import ha.chi.neo.ui.shell.NativeContextBarView;
import ha.chi.neo.ui.theme.AccentAdjuster;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.OklchMonet;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiPaletteCompat;
import ha.chi.neo.ui.widgets.ParagraphGeometry;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 4 套 Web 皮肤 WCAG AA 对比度与几何令牌回归单测。
 * 零 android.graphics.Color.parseColor，零 Context（Tier-2 -cp "$OUT:$AJAR" 执行）。
 */
public final class ThemeContrastTest {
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

    private static void checkAa(int fg, int bg, String label) {
        double ratio = ThemeTokens.contrastRatio(fg, bg);
        if (Double.isNaN(ratio) || ratio < 4.5) {
            throw new AssertionError("FAIL AA (<4.5): " + label + " ratio=" + ratio
                + " fg=" + ThemeTokens.toLowerHex(fg) + " bg=" + ThemeTokens.toLowerHex(bg));
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testWebSkinsRegistry();
        testContrastRatioHexCompatibility();
        testAllSkinsWcagAaAndGeometry();
        testTypographyForwardingAndFallback();
        testSizeAdjustAndFontMetrics();
        testAccentAdjuster();
        testDrawerWidthClampAndPrefs();
        testPureJvmGeometry();
        testStartupRuntimeColorOrderParity();

        System.out.println("PASS ThemeContrastTest (" + passed + " assertions)");
    }

    private static void testWebSkinsRegistry() {
        List<String> skins = Arrays.asList(ThemePalettes.WEB_SKINS);
        check(skins.size() == 4, "WEB_SKINS has exact 4 skins");
        check(skins.containsAll(List.of("shise", "qiusuo", "zhuyue", "sujian")),
            "WEB_SKINS contains shise, qiusuo, zhuyue, sujian");
        check(!skins.contains("native"), "WEB_SKINS does not contain removed native skin");
        check(!skins.contains("goucheng"), "WEB_SKINS does not contain removed goucheng skin");
    }

    private static void testContrastRatioHexCompatibility() {
        checkClose(ThemePalettes.contrastRatioHex("#FFFFFF", "#000000"), 21.0, 0.05,
            "contrastRatioHex(#FFFFFF, #000000) ~ 21:1");
        checkClose(ThemePalettes.contrastRatioHex("#000000", "#000000"), 1.0, 0.001,
            "contrastRatioHex identical == 1:1");
        checkClose(ThemePalettes.contrastRatioHex("#804285F4", "#FAF9F5"),
            ThemePalettes.contrastRatioHex("#FAF9F5", "#4285F4"), 1e-6,
            "contrastRatioHex strips alpha and is symmetric");

        ThemeTokens t = ThemePalettes.forWebSkin("qiusuo", "#4285f4", false, 1.0f, false);
        checkClose(ThemePalettes.contrastRatioHex(ThemeTokens.toLowerHex(t.fg), ThemeTokens.toLowerHex(t.bg)),
            ThemeTokens.contrastRatio(t.fg, t.bg), 1e-9,
            "contrastRatioHex matches ThemeTokens.contrastRatio");
    }

    private static void testAllSkinsWcagAaAndGeometry() {
        String[] shiseSeeds = {
            "#4285f4", "#e53935", "#2e7d32", "#808080", "#fbc02d", "#000000", "#ffffff"
        };

        for (String skin : ThemePalettes.WEB_SKINS) {
            String[] seeds = "shise".equals(skin) ? shiseSeeds : new String[] { "#4285f4" };
            for (String seed : seeds) {
                for (boolean dark : new boolean[] { false, true }) {
                    String tag = skin + "(" + seed + "," + (dark ? "dark" : "light") + ")";
                    ThemeTokens t = ThemePalettes.forWebSkin(skin, seed, dark, 1.0f, false);

                    checkAa(t.fg, t.bg, tag + " fg/bg");
                    checkAa(t.fg, t.surface, tag + " fg/surface");
                    checkAa(t.fgSub, t.bg, tag + " fgSub/bg");
                    checkAa(t.fgSub, t.bg2, tag + " fgSub/bg2");
                    checkAa(t.fgMuted, t.bg, tag + " fgMuted/bg");
                    checkAa(t.fgMuted, t.surface, tag + " fgMuted/surface");
                    checkAa(t.fgMuted, t.codeBg, tag + " fgMuted/codeBg");
                    checkAa(t.codeLineNo, t.codeBg, tag + " codeLineNo/codeBg");
                    checkAa(t.hlComment, t.codeBg, tag + " hlComment/codeBg");
                    checkAa(t.onAccent, t.accentBtn, tag + " onAccent/accentBtn");

                    if ("shise".equals(skin)) {
                        checkAa(t.onPc, t.pc, tag + " onPc/pc");
                    } else {
                        checkAa(t.fg, t.userBubble, tag + " fg/userBubble");
                    }

                    checkAa(0xFF111111, t.ctxWarn, tag + " barText/ctxWarn");
                    checkAa(0xFF111111, t.ctxErr, tag + " barText/ctxErr");
                    checkAa(t.onSc, t.sc, tag + " onSc/sc");
                    checkAa(t.navActiveFg, t.navActiveBg, tag + " navActiveFg/navActiveBg");

                    if ("zhuyue".equals(skin)) {
                        checkAa(t.fg, t.bg4, tag + " zhuyue fg/bg4");
                        checkAa(t.fg, NativeContextBarView.mixColors(t.accent, t.bg4, 0.30f),
                            tag + " zhuyue fg/mix(accent,bg4,0.30)");
                    }

                    checkAa(NativeContextBarView.resolveLegibleInk(t.fgSub, t.fg, t.bg2, 4.5), t.bg2,
                        tag + " ctxbar label/bg2");
                    for (int lv = 1; lv <= 2; lv++) {
                        checkAa(NativeContextBarView.quotaWarnInk(t, t.fg, lv), t.bg2,
                            tag + " ctxbar quotaInk L" + lv + "/bg2");
                    }

                    assertGeometryInvariants(skin, dark, t, tag);
                }
            }
        }
    }

    private static void assertGeometryInvariants(String skin, boolean dark, ThemeTokens t, String tag) {
        switch (skin) {
            case "shise":
                checkClose(t.borderCardDp, 0f, 1e-5, tag + " borderCardDp == 0");
                checkClose(t.borderBubbleDp, 0f, 1e-5, tag + " borderBubbleDp == 0");
                check(!t.hasHairline, tag + " !hasHairline");
                checkClose(t.cornerCardDp, 16f, 1e-5, tag + " cornerCardDp == 16");
                checkClose(t.cornerBubbleDp, 20f, 1e-5, tag + " cornerBubbleDp == 20");
                checkClose(t.cornerChipDp, 16f, 1e-5, tag + " cornerChipDp == 16");
                break;
            case "qiusuo":
                check(!t.hasHairline, tag + " !hasHairline");
                checkClose(t.cornerCardDp, 12f, 1e-5, tag + " cornerCardDp == 12");
                checkClose(t.cornerBubbleDp, 20f, 1e-5, tag + " cornerBubbleDp == 20");
                checkClose(t.cornerChipDp, 12f, 1e-5, tag + " cornerChipDp == 12");
                checkClose(t.borderCardDp, 0.5f, 1e-5, tag + " borderCardDp == 0.5");
                checkClose(t.borderBubbleDp, 0f, 1e-5, tag + " borderBubbleDp == 0");
                break;
            case "zhuyue":
                check(!t.hasHairline, tag + " !hasHairline");
                checkClose(t.cornerCardDp, 12f, 1e-5, tag + " cornerCardDp == 12");
                checkClose(t.cornerBubbleDp, 22f, 1e-5, tag + " cornerBubbleDp == 22");
                checkClose(t.cornerChipDp, 12f, 1e-5, tag + " cornerChipDp == 12");
                checkClose(t.borderCardDp, 0f, 1e-5, tag + " borderCardDp == 0");
                checkClose(t.borderBubbleDp, 0f, 1e-5, tag + " borderBubbleDp == 0");
                check(t.zyBlue == (dark ? 0xFF3A8EF6 : 0xFF2B80F7), tag + " zyBlue matches zhuyue palette");
                break;
            case "sujian":
                check(!t.hasHairline, tag + " !hasHairline");
                checkClose(t.cornerCardDp, 12f, 1e-5, tag + " cornerCardDp == 12 (zhuyue geometry)");
                checkClose(t.cornerBubbleDp, 22f, 1e-5, tag + " cornerBubbleDp == 22 (zhuyue geometry)");
                checkClose(t.cornerChipDp, 12f, 1e-5, tag + " cornerChipDp == 12 (zhuyue geometry)");
                checkClose(t.borderCardDp, 0f, 1e-5, tag + " borderCardDp == 0 (zhuyue geometry)");
                checkClose(t.borderBubbleDp, 0f, 1e-5, tag + " borderBubbleDp == 0 (zhuyue geometry)");
                check(t.bg == (dark ? 0xFF1F1E1B : 0xFFF5F2EB), tag + " sujian warm paper/charcoal bg");
                break;
            default:
                throw new AssertionError("Unexpected skin: " + skin);
        }
    }

    private static void testTypographyForwardingAndFallback() {
        ThemeTokens scaled = ThemePalettes.forWebSkin("zhuyue", "#4285f4", true, 16.0f / 14.5f, true);
        checkClose(scaled.fontScale, 16.0f / 14.5f, 1e-5, "forWebSkin forwards fontScale");
        check(scaled.useSerif, "forWebSkin forwards useSerif=true");

        ThemeTokens fallback = ThemePalettes.forWebSkin("nonexistent", "#4285f4", false, 1.0f, false);
        ThemeTokens shiseLight = ThemePalettes.forWebSkin("shise", "#4285f4", false, 1.0f, false);
        ThemeTokens shiseDark = ThemePalettes.forWebSkin("shise", "#4285f4", true, 1.0f, false);
        check(fallback.bg == shiseLight.bg && fallback.accent == shiseLight.accent && !fallback.hasHairline,
            "unknown skin falls back to shise");

        for (String removedSkin : new String[] { "native", "goucheng" }) {
            ThemeTokens fbLight = ThemePalettes.forWebSkin(removedSkin, "#4285f4", false, 1.0f, false);
            check(fbLight.bg == shiseLight.bg && fbLight.accent == shiseLight.accent
                    && fbLight.rules.isSoftTonal() && !fbLight.hasHairline,
                "removed " + removedSkin + " light silently falls back to shise");
            ThemeTokens fbDark = ThemePalettes.forWebSkin(removedSkin, "#4285f4", true, 1.0f, false);
            check(fbDark.bg == shiseDark.bg && fbDark.accent == shiseDark.accent
                    && fbDark.rules.isSoftTonal() && !fbDark.hasHairline,
                "removed " + removedSkin + " dark silently falls back to shise");
        }
    }

    private static String readRepoFile(String relPath) throws IOException {
        String repoProp = System.getProperty("repo.root", "").trim();
        if (!repoProp.isEmpty()) {
            Path p = Paths.get(repoProp).resolve(relPath);
            if (Files.exists(p)) return Files.readString(p, StandardCharsets.UTF_8);
        }
        Path cur = Paths.get("").toAbsolutePath();
        while (cur != null) {
            Path candidate = cur.resolve(relPath);
            if (Files.exists(candidate)) return Files.readString(candidate, StandardCharsets.UTF_8);
            cur = cur.getParent();
        }
        throw new IOException("Cannot locate repo file: " + relPath);
    }

    private static void testSizeAdjustAndFontMetrics() throws Exception {
        checkClose(NativeTheme.UI_SIZE_ADJUST, 0.93f, 1e-6, "NativeTheme.UI_SIZE_ADJUST == 0.93f");
        checkClose(NativeTheme.SERIF_SIZE_ADJUST, 0.96f, 1e-6, "NativeTheme.SERIF_SIZE_ADJUST == 0.96f");
        checkClose(15f * NativeTheme.UI_SIZE_ADJUST, 13.95f, 1e-4, "uiSp(15f) == 13.95f");
        checkClose(14.5f * NativeTheme.UI_SIZE_ADJUST, 13.485f, 1e-4, "readSp(14.5f) sans == 13.485f");
        checkClose(14.5f * NativeTheme.SERIF_SIZE_ADJUST, 13.92f, 1e-4, "readSp(14.5f) serif == 13.92f");

        // NativeFontLoader.bodySpForFs contract aligned with gateway/web/style.css:2643-2645
        checkClose(NativeFontLoader.bodySpForFs("s"), 13.5f, 1e-5, "bodySpForFs(s) == 13.5f");
        checkClose(NativeFontLoader.bodySpForFs("m"), 14.5f, 1e-5, "bodySpForFs(m) == 14.5f");
        checkClose(NativeFontLoader.bodySpForFs("l"), 16.0f, 1e-5, "bodySpForFs(l) == 16.0f");
        checkClose(NativeFontLoader.bodySpForFs("xl"), 18.0f, 1e-5, "bodySpForFs(xl) == 18.0f");

        // Verify uiSp(float) & readSp(float) public API and implementation contract
        Method uiSpMethod = NativeTheme.class.getMethod("uiSp", float.class);
        Method readSpMethod = NativeTheme.class.getMethod("readSp", float.class);
        check(uiSpMethod.getReturnType() == float.class, "uiSp(float) returns float");
        check(readSpMethod.getReturnType() == float.class, "readSp(float) returns float");
        String ntSrc = readRepoFile("android/java/ha/chi/neo/ui/theme/NativeTheme.java");
        check(ntSrc.contains("public float uiSp(float cssPx) { return cssPx * UI_SIZE_ADJUST; }"),
            "NativeTheme.uiSp uses UI_SIZE_ADJUST (0.93f)");
        check(ntSrc.contains("public float readSp(float cssPx) { return cssPx * (useSerif ? SERIF_SIZE_ADJUST : UI_SIZE_ADJUST); }"),
            "NativeTheme.readSp switches SERIF_SIZE_ADJUST (0.96f) vs UI_SIZE_ADJUST (0.93f)");
    }

    private static void testAccentAdjuster() throws Exception {
        check("#2b6fd6".equals(AccentAdjuster.normalizeHex6("  #2B6FD6  ")), "normalizeHex6 trims & lowercases");
        check("#2b6fd6".equals(AccentAdjuster.normalizeHex6("#FF2B6FD6")), "normalizeHex6 strips ARGB alpha");
        check("".equals(AccentAdjuster.normalizeHex6("bad")), "normalizeHex6 rejects invalid");

        // Contrast adjustment on light & dark backgrounds
        String brightOnLight = AccentAdjuster.readableHex("#99ccff", "#faf7ef", 4.5);
        check(ThemeTokens.contrastRatio(ThemeTokens.parseHex(brightOnLight), ThemeTokens.parseHex("#faf7ef")) >= 4.5,
            "readableHex adjusts light accent on light bg to >= 4.5");
        String darkOnDark = AccentAdjuster.readableHex("#1a2b4c", "#151412", 4.5);
        check(ThemeTokens.contrastRatio(ThemeTokens.parseHex(darkOnDark), ThemeTokens.parseHex("#151412")) >= 4.5,
            "readableHex adjusts dark accent on dark bg to >= 4.5");

        // Custom accent across qiusuo, zhuyue, sujian
        String customAccent = "#2b6fd6";
        for (String skin : new String[] { "qiusuo", "zhuyue", "sujian" }) {
            for (boolean dark : new boolean[] { false, true }) {
                String tag = "accent-" + skin + "-" + (dark ? "dark" : "light");
                ThemeTokens base = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                ThemeTokens adj = AccentAdjuster.applyCustomAccent(base, skin, dark, customAccent);
                check(adj.accent == adj.accentBtn && adj.accent == adj.pc && adj.accent == adj.zyBlue,
                    tag + " overrides accent, accentBtn, pc, zyBlue");
                checkAa(adj.accent, adj.bg, tag + " adjusted accent vs bg");
                int altOn = adj.onAccent == 0xFFFFFFFF ? 0xFF141414 : 0xFFFFFFFF;
                check(adj.onAccent == 0xFFFFFFFF || adj.onAccent == 0xFF141414,
                    tag + " onAccent picks #ffffff or #141414");
                check(ThemeTokens.contrastRatio(adj.onAccent, adj.accent)
                        >= ThemeTokens.contrastRatio(altOn, adj.accent)
                        && ThemeTokens.contrastRatio(adj.onAccent, adj.accent) >= 3.0,
                    tag + " onAccent picks higher-contrast fg (>= 3.0)");
                check(adj.accent != base.accent, tag + " accent differs from default skin accent");
                check(adj.quoteBar == base.quoteBar, tag + " keeps base quoteBar");
                checkClose(adj.cornerCardDp, base.cornerCardDp, 1e-5, tag + " preserves cornerCardDp");
                checkClose(adj.cornerBubbleDp, base.cornerBubbleDp, 1e-5, tag + " preserves cornerBubbleDp");
                checkClose(adj.borderCardDp, base.borderCardDp, 1e-5, tag + " preserves borderCardDp");
                checkClose(adj.borderBubbleDp, base.borderBubbleDp, 1e-5, tag + " preserves borderBubbleDp");
                check(adj.hasHairline == base.hasHairline, tag + " preserves hasHairline");
            }
        }

        // shise delegates custom accent to OKLCH seed
        ThemeTokens shiseBase = ThemePalettes.forWebSkin("shise", "#e53935", false, 1.0f, false);
        ThemeTokens shiseBlue = AccentAdjuster.applyCustomAccent(shiseBase, "shise", false, customAccent);
        int bCh = shiseBlue.accent & 0xFF;
        int rCh = (shiseBlue.accent >> 16) & 0xFF;
        check(bCh > rCh, "shise custom blue accent shifts OKLCH scheme to blue-dominant");

        // NativeTheme.resolve() must NOT wipe user accent_light / accent_dark
        String ntSrc = readRepoFile("android/java/ha/chi/neo/ui/theme/NativeTheme.java");
        check(!ntSrc.contains("syncAccentPrefs(ctx, \"\", \"\")"),
            "NativeTheme.resolve() must NOT wipe user accent_light/accent_dark");
        check((ntSrc.contains("ThemePrefs.readAccentOverride(raw, false)") || ntSrc.contains("ThemePrefs.readAccentOverride(ctx, false)"))
                && (ntSrc.contains("ThemePrefs.readAccentOverride(raw, true)") || ntSrc.contains("ThemePrefs.readAccentOverride(ctx, true)"))
                && ntSrc.contains("ThemePrefs.syncShiseAccentPrefs(")
                && ntSrc.contains("AccentAdjuster.applyCustomAccent("),
            "NativeTheme.resolve() reads user accent overrides, stores shise accent separately, and applies AccentAdjuster");
    }

    private static void testDrawerWidthClampAndPrefs() {
        check(ThemePrefs.DEFAULT_DRAWER_W_DP == 286, "ThemePrefs.DEFAULT_DRAWER_W_DP == 286");
        check(ThemePrefs.MIN_DRAWER_W_DP == 240, "ThemePrefs.MIN_DRAWER_W_DP == 240");
        check(ThemePrefs.MAX_DRAWER_W_DP == 560, "ThemePrefs.MAX_DRAWER_W_DP == 560");
        check(ThemePrefs.clampDrawerWidthDp(0) == 240, "clampDrawerWidthDp(0) == 240");
        check(ThemePrefs.clampDrawerWidthDp(239) == 240, "clampDrawerWidthDp(239) == 240");
        check(ThemePrefs.clampDrawerWidthDp(240) == 240, "clampDrawerWidthDp(240) == 240");
        check(ThemePrefs.clampDrawerWidthDp(286) == 286, "clampDrawerWidthDp(286) == 286");
        check(ThemePrefs.clampDrawerWidthDp(560) == 560, "clampDrawerWidthDp(560) == 560");
        check(ThemePrefs.clampDrawerWidthDp(561) == 560, "clampDrawerWidthDp(561) == 560");
        check(ThemePrefs.clampDrawerWidthDp(1200) == 560, "clampDrawerWidthDp(1200) == 560");
        check(ThemePrefs.readDrawerWidthDp(null) == 286, "readDrawerWidthDp(null) falls back to 286");
    }

    private static void testPureJvmGeometry() {
        checkClose(ParagraphGeometry.inlineCodeCornerDp("goucheng"), 6f, 1e-5,
            "ParagraphGeometry.inlineCodeCornerDp(goucheng) falls back to shise == 6f");
        checkClose(ParagraphGeometry.inlineCodeCornerDp("native"), 6f, 1e-5,
            "ParagraphGeometry.inlineCodeCornerDp(native) falls back to shise == 6f");
        checkClose(ParagraphGeometry.inlineCodeCornerDp("shise"), 6f, 1e-5,
            "ParagraphGeometry.inlineCodeCornerDp(shise) == 6f");
        checkClose(ParagraphGeometry.inlineCodeCornerDp("qiusuo"), 5f, 1e-5,
            "ParagraphGeometry.inlineCodeCornerDp(qiusuo) == 5f");
        checkClose(ParagraphGeometry.inlineCodeCornerDp("zhuyue"), 5f, 1e-5,
            "ParagraphGeometry.inlineCodeCornerDp(zhuyue) == 5f");
        checkClose(ParagraphGeometry.inlineCodeCornerDp("sujian"), 5f, 1e-5,
            "ParagraphGeometry.inlineCodeCornerDp(sujian) == 5f");
        checkClose(ParagraphGeometry.inlineCodePadHDp(), 5f, 1e-5, "inlineCodePadHDp == 5f");
        checkClose(ParagraphGeometry.inlineCodePadVDp(), 1.5f, 1e-5, "inlineCodePadVDp == 1.5f");

        for (String skin : ThemePalettes.WEB_SKINS) {
            checkClose(ParagraphGeometry.inlineCodeBorderDp(skin), 0f, 1e-5,
                "ParagraphGeometry.inlineCodeBorderDp(" + skin + ") == 0f");
        }
        checkClose(ParagraphGeometry.inlineCodeBorderDp(null), 0f, 1e-5,
            "ParagraphGeometry.inlineCodeBorderDp(null) == 0f");
    }

    private static void testStartupRuntimeColorOrderParity() {
        // 1) 浅暗模式判定在冷启动与运行态严格一致
        for (String mode : new String[] { "light", "dark", "auto", "", "unknown", null }) {
            Map<String, String> prefs = new LinkedHashMap<>();
            if (mode != null) prefs.put(ThemePrefs.KEY_THEME, mode);
            for (boolean sysNight : new boolean[] { false, true }) {
                boolean expected = ThemePrefs.isDarkModePref(mode, sysNight);
                check(UiPaletteCompat.isNightFromPrefs(prefs, sysNight) == expected,
                    "R-127 night parity mode=" + mode + " sysNight=" + sysNight);
            }
        }

        // 2) 全 3 皮肤 × 浅/暗默认态对拍：含逐月圆心点蓝、求索原色、拾色壁纸同步色板
        String wallSeed = "#2e7d32";
        ThemeTokens shiseWallLight = OklchMonet.shiseScheme(wallSeed, false, 1.0f, false);
        ThemeTokens shiseWallDark = OklchMonet.shiseScheme(wallSeed, true, 1.0f, false);
        String palWallLight = OklchMonet.pal8CommaString(shiseWallLight);
        String palWallDark = OklchMonet.pal8CommaString(shiseWallDark);

        for (String skin : ThemePalettes.WEB_SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                Map<String, String> prefs = new LinkedHashMap<>();
                prefs.put(ThemePrefs.KEY_SKIN, skin);
                prefs.put(ThemePrefs.KEY_PAL_LIGHT, palWallLight);
                prefs.put(ThemePrefs.KEY_PAL_DARK, palWallDark);
                ThemeTokens rt = NativeTheme.resolveTokens(prefs, null, wallSeed, dark, 1.0f, false);
                check(UiPaletteCompat.palFromPrefs(prefs, dark, "bg") == rt.bg
                        && UiPaletteCompat.palFromPrefs(prefs, dark, "fg") == rt.fg
                        && UiPaletteCompat.palFromPrefs(prefs, dark, "accent") == rt.accent,
                    "R-127 default startup vs runtime bg/fg/accent parity for " + skin + "/" + dark);
                int wantDot = ThemePrefs.SKIN_ZHUYUE.equals(skin) ? rt.zyBlue : rt.accent;
                check(Mark.dotColorFromPrefs(prefs, dark) == wantDot
                        && UiPaletteCompat.dotColorFromPrefs(prefs, dark) == wantDot,
                    "R-127 default Mark.dotColor parity for " + skin + "/" + dark);
            }
        }

        // 3) 旧偏好键迁移（PAPER/native/MONET/MINIMAL/goucheng/null）：冷启动与运行态读色顺序一致
        Map<String, String> legacySkins = Map.of(
            "PAPER", ThemePrefs.SKIN_SHISE,
            "native", ThemePrefs.SKIN_SHISE,
            "MONET", ThemePrefs.SKIN_SHISE,
            "MINIMAL", ThemePrefs.SKIN_QIUSUO,
            "goucheng", ThemePrefs.SKIN_SHISE
        );
        for (Map.Entry<String, String> e : legacySkins.entrySet()) {
            for (boolean dark : new boolean[] { false, true }) {
                Map<String, String> legPrefs = Map.of(
                    ThemePrefs.KEY_SKIN, e.getKey(),
                    ThemePrefs.KEY_PAL_LIGHT, palWallLight,
                    ThemePrefs.KEY_PAL_DARK, palWallDark
                );
                Map<String, String> normPrefs = Map.of(
                    ThemePrefs.KEY_SKIN, e.getValue(),
                    ThemePrefs.KEY_PAL_LIGHT, palWallLight,
                    ThemePrefs.KEY_PAL_DARK, palWallDark
                );
                ThemeTokens rt = NativeTheme.resolveTokens(legPrefs, null, wallSeed, dark, 1.0f, false);
                check(UiPaletteCompat.palFromPrefs(legPrefs, dark, "bg") == UiPaletteCompat.palFromPrefs(normPrefs, dark, "bg")
                        && UiPaletteCompat.palFromPrefs(legPrefs, dark, "accent") == rt.accent
                        && Mark.dotColorFromPrefs(legPrefs, dark) == rt.accent,
                    "R-127 legacy skin migration parity: " + e.getKey() + " -> " + e.getValue() + "/" + dark);
            }
        }

        // 4) 亮暗专值 > 通用强调色 > 清空默认，含 saveAccent 清专值后冷启动不丢通用强调色
        Map<String, String> scopedAndUniversal = Map.of(
            ThemePrefs.KEY_SKIN, ThemePrefs.SKIN_QIUSUO,
            ThemePrefs.KEY_ACCENT_LIGHT, "#123456",
            ThemePrefs.KEY_ACCENT, "  #FF4285F4  ",
            ThemePrefs.KEY_PAL_LIGHT, palWallLight
        );
        check("#123456".equals(ThemePrefs.readAccentOverride(scopedAndUniversal, false))
                && "#4285f4".equals(ThemePrefs.readAccentOverride(scopedAndUniversal, true)),
            "R-127 readAccentOverride prefers scoped accent_light in light mode and falls back to universal accent in dark mode");
        ThemeTokens qsLightScoped = NativeTheme.resolveTokens(scopedAndUniversal, null, wallSeed, false, 1.0f, false);
        ThemeTokens qsDarkFallback = NativeTheme.resolveTokens(scopedAndUniversal, null, wallSeed, true, 1.0f, false);
        check(UiPaletteCompat.palFromPrefs(scopedAndUniversal, false, "accent") == qsLightScoped.accent
                && UiPaletteCompat.palFromPrefs(scopedAndUniversal, false, "accent") == 0xFF123456
                && UiPaletteCompat.palFromPrefs(scopedAndUniversal, true, "accent") == qsDarkFallback.accent
                && Mark.dotColorFromPrefs(scopedAndUniversal, true) == qsDarkFallback.accent,
            "R-127 qiusuo scoped light + universal dark fallback match runtime tokens bit-for-bit");

        // 无效专值须回落通用强调色，不能误判为已自定
        Map<String, String> badScoped = Map.of(
            ThemePrefs.KEY_SKIN, ThemePrefs.SKIN_ZHUYUE,
            ThemePrefs.KEY_ACCENT_LIGHT, "invalid",
            ThemePrefs.KEY_ACCENT, "#e53935"
        );
        ThemeTokens zyFallback = NativeTheme.resolveTokens(badScoped, null, wallSeed, false, 1.0f, false);
        check(UiPaletteCompat.palFromPrefs(badScoped, false, "accent") == zyFallback.accent
                && Mark.dotColorFromPrefs(badScoped, false) == zyFallback.zyBlue
                && Mark.dotColorFromPrefs(badScoped, false) == zyFallback.accent,
            "R-127 invalid scoped accent falls back to universal accent on zhuyue cold start & Mark");

        // 5) 模拟 saveAccent(hex) 与 saveAccent("") 清空后，全 3 皮肤冷启动与运行态完全一致
        for (String skin : ThemePalettes.WEB_SKINS) {
            Map<String, String> base = new LinkedHashMap<>();
            base.put(ThemePrefs.KEY_SKIN, skin);
            base.put(ThemePrefs.KEY_PAL_LIGHT, palWallLight);
            base.put(ThemePrefs.KEY_PAL_DARK, palWallDark);
            base.put(ThemePrefs.KEY_ACCENT_LIGHT, "#123456");
            base.put(ThemePrefs.KEY_ACCENT_DARK, "#654321");

            Map<String, String> savedCustom = ThemePrefs.withSavedAccent(base, "#4285f4");
            check("".equals(savedCustom.get(ThemePrefs.KEY_ACCENT_LIGHT))
                    && "".equals(savedCustom.get(ThemePrefs.KEY_ACCENT_DARK))
                    && "#4285f4".equals(savedCustom.get(ThemePrefs.KEY_ACCENT)),
                "R-127 saveAccent clears scoped keys and persists normalized universal accent");

            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens rtCustom = NativeTheme.resolveTokens(savedCustom, null, wallSeed, dark, 1.0f, false);
                check(UiPaletteCompat.palFromPrefs(savedCustom, dark, "bg") == rtCustom.bg
                        && UiPaletteCompat.palFromPrefs(savedCustom, dark, "fg") == rtCustom.fg
                        && UiPaletteCompat.palFromPrefs(savedCustom, dark, "accent") == rtCustom.accent
                        && Mark.dotColorFromPrefs(savedCustom, dark) == rtCustom.accent,
                    "R-127 after saveAccent(#4285f4), cold startup & Mark match runtime on " + skin + "/" + dark);
                if (ThemePrefs.SKIN_QIUSUO.equals(skin) && !dark) {
                    check(UiPaletteCompat.palFromPrefs(savedCustom, false, "accent") == 0xFF1E6EF2
                            && Mark.dotColorFromPrefs(savedCustom, false) == 0xFF1E6EF2,
                        "R-127 qiusuo light custom #4285f4 adjusts to #1e6ef2 in cold startup matching runtime");
                }
                if (ThemePrefs.SKIN_SHISE.equals(skin)) {
                    // 自定义拾色应优先使用自定义强调色种子生成 OKLCH 整套色板，而不是停留在旧壁纸 pal_light/pal_dark
                    check(UiPaletteCompat.palFromPrefs(savedCustom, dark, "card") == rtCustom.bg2
                            && UiPaletteCompat.palFromPrefs(savedCustom, dark, "field") == rtCustom.bg4
                            && UiPaletteCompat.palFromPrefs(savedCustom, dark, "line") == rtCustom.borderSubtle
                            && UiPaletteCompat.palFromPrefs(savedCustom, dark, "dim") == rtCustom.fgSub
                            && UiPaletteCompat.palFromPrefs(savedCustom, dark, "hint") == rtCustom.fg3Decor
                            && UiPaletteCompat.palFromPrefs(savedCustom, dark, "accent") != (dark ? shiseWallDark.accent : shiseWallLight.accent),
                        "R-127 custom shise accent overrides stale wallpaper pal8 across all 8 keys in cold startup");
                }
            }

            // 强调色清空：恢复皮肤默认色（拾色恢复壁纸 pal8，逐月圆心点恢复专属蓝，求索恢复默认蓝）
            Map<String, String> cleared = ThemePrefs.withSavedAccent(savedCustom, "");
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens rtCleared = NativeTheme.resolveTokens(cleared, null, wallSeed, dark, 1.0f, false);
                int wantDot = ThemePrefs.SKIN_ZHUYUE.equals(skin) ? rtCleared.zyBlue : rtCleared.accent;
                check(UiPaletteCompat.palFromPrefs(cleared, dark, "bg") == rtCleared.bg
                        && UiPaletteCompat.palFromPrefs(cleared, dark, "accent") == rtCleared.accent
                        && Mark.dotColorFromPrefs(cleared, dark) == wantDot,
                    "R-127 after clearing accent, cold startup & Mark revert cleanly on " + skin + "/" + dark);
            }
        }

        // 6) 拾色缺 pal8 但存在 shise_accent_* 时兜底，并确认废弃 syncAccentPrefs 已移除
        Map<String, String> shiseAccOnly = Map.of(
            ThemePrefs.KEY_SKIN, ThemePrefs.SKIN_SHISE,
            ThemePrefs.KEY_SHISE_ACCENT_LIGHT, "#2255aa",
            ThemePrefs.KEY_SHISE_ACCENT_DARK, "#99bbff"
        );
        check(UiPaletteCompat.palFromPrefs(shiseAccOnly, false, "accent") == 0xFF2255AA
                && UiPaletteCompat.palFromPrefs(shiseAccOnly, true, "accent") == 0xFF99BBFF,
            "R-127 shise falls back to shise_accent_light/dark when pal8 is absent");
        for (Method m : ThemePrefs.class.getDeclaredMethods()) {
            check(!"syncAccentPrefs".equals(m.getName()),
                "R-127 dead ThemePrefs.syncAccentPrefs removed while keeping saveAccent & syncShiseAccentPrefs");
        }
    }
}
