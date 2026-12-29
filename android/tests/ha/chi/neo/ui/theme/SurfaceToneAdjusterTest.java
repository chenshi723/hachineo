package ha.chi.neo.ui.theme;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 底色明暗、冷暖与侧栏层级微调引擎（SurfaceToneAdjuster）全量回归单测：
 * 覆盖零改动恒等、范围夹紧、三档分层、四皮肤极值 WCAG AA 对比度、浮层同步与冷暖启动逐比特对拍。
 */
public final class SurfaceToneAdjusterTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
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

    public static void main(String[] args) {
        testClampingAndFormatting();
        testIdentityAndColorShiftDirections();
        testLayeringAndLiftedSurfaces();
        testAllSkinsExtremeWcagAaAndGeometry();
        testLightDarkIndependenceAndColdStartParity();

        System.out.println("PASS SurfaceToneAdjusterTest (" + passed + " assertions)");
    }

    private static void testClampingAndFormatting() {
        check(SurfaceToneAdjuster.clampLightSteps(-99) == SurfaceToneAdjuster.MIN_LIGHT_STEPS, "clamp light min");
        check(SurfaceToneAdjuster.clampLightSteps(99) == SurfaceToneAdjuster.MAX_LIGHT_STEPS, "clamp light max");
        check(SurfaceToneAdjuster.clampWarm(-99) == SurfaceToneAdjuster.MIN_WARM, "clamp warm min");
        check(SurfaceToneAdjuster.clampWarm(99) == SurfaceToneAdjuster.MAX_WARM, "clamp warm max");

        for (int s = SurfaceToneAdjuster.MIN_LIGHT_STEPS; s <= SurfaceToneAdjuster.MAX_LIGHT_STEPS; s++) {
            int p = SurfaceToneAdjuster.lightStepsToProgress(s);
            check(p >= 0 && p <= SurfaceToneAdjuster.LIGHT_SEEK_MAX, "light progress in range: " + s);
            check(SurfaceToneAdjuster.progressToLightSteps(p) == s, "light progress round-trip: " + s);
        }
        for (int w = SurfaceToneAdjuster.MIN_WARM; w <= SurfaceToneAdjuster.MAX_WARM; w++) {
            int p = SurfaceToneAdjuster.warmToProgress(w);
            check(p >= 0 && p <= SurfaceToneAdjuster.WARM_SEEK_MAX, "warm progress in range: " + w);
            check(SurfaceToneAdjuster.progressToWarm(p) == w, "warm progress round-trip: " + w);
        }

        check("0%".equals(SurfaceToneAdjuster.formatLightLabel(0)), "format 0%");
        check("+2%".equals(SurfaceToneAdjuster.formatLightLabel(4)), "format +2%");
        check("-2.5%".equals(SurfaceToneAdjuster.formatLightLabel(-5)), "format -2.5%");
        check("+0.5%".equals(SurfaceToneAdjuster.formatLightLabel(1)), "format +0.5%");
        check("-6%".equals(SurfaceToneAdjuster.formatLightLabel(-12)), "format -6%");
        check("+5%".equals(SurfaceToneAdjuster.formatLightLabel(10)), "format +5%");

        check(SurfaceToneAdjuster.LAYER_DARKER.equals(SurfaceToneAdjuster.normalizeLayer(null)), "null layer -> darker");
        check(SurfaceToneAdjuster.LAYER_DARKER.equals(SurfaceToneAdjuster.normalizeLayer("bogus")), "unknown layer -> darker");
        check(SurfaceToneAdjuster.LAYER_FLAT.equals(SurfaceToneAdjuster.normalizeLayer("flat")), "flat layer kept");
        check(SurfaceToneAdjuster.LAYER_RECESSED.equals(SurfaceToneAdjuster.normalizeLayer("recessed")), "recessed layer kept");
    }

    private static void testIdentityAndColorShiftDirections() {
        ThemeTokens sj = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SUJIAN, "#4285f4", false, 1.0f, false);
        check(SurfaceToneAdjuster.apply(sj, false, SurfaceToneAdjuster.DEFAULT) == sj,
            "DEFAULT config returns exact same ThemeTokens instance");
        check(SurfaceToneAdjuster.apply(sj, false, null) == sj,
            "null config returns exact same ThemeTokens instance");

        int base = 0x80F0ECE2;
        check(SurfaceToneAdjuster.adjustArgb(base, 0f, 0f) == base, "zero shift keeps argb untouched");
        int dimmer = SurfaceToneAdjuster.adjustArgb(base, -4f, 0f);
        check(((dimmer >>> 24) & 0xFF) == 0x80, "adjustArgb preserves alpha channel");
        check(((dimmer >> 16) & 0xFF) < ((base >> 16) & 0xFF), "negative light lowers R");
        int warmer = SurfaceToneAdjuster.adjustArgb(0xFFE0E0E0, 0f, 8f);
        check(((warmer >> 16) & 0xFF) > 0xE0 && (warmer & 0xFF) < 0xE0, "positive warm raises R and lowers B");
        int cooler = SurfaceToneAdjuster.adjustArgb(0xFFE0E0E0, 0f, -8f);
        check(((cooler >> 16) & 0xFF) < 0xE0 && (cooler & 0xFF) > 0xE0, "negative warm lowers R and raises B");
    }

    private static void testLayeringAndLiftedSurfaces() {
        ThemeTokens sjLight = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SUJIAN, "#4285f4", false, 1.0f, false);
        ThemeTokens flat = SurfaceToneAdjuster.apply(sjLight, false,
            new SurfaceToneAdjuster.ToneConfig(0, 0, SurfaceToneAdjuster.LAYER_FLAT));
        check(flat.bg == sjLight.bg && flat.bg2 == flat.bg && flat.surface == flat.bg,
            "flat layer unifies bg and bg2/surface");
        check(flat.quoteBg != flat.bg && flat.codeHeaderBg != flat.bg,
            "flat layer preserves distinct quote/codeHeader surfaces");

        ThemeTokens recessedL = SurfaceToneAdjuster.apply(sjLight, false,
            new SurfaceToneAdjuster.ToneConfig(0, 0, SurfaceToneAdjuster.LAYER_RECESSED));
        check(recessedL.bg != sjLight.bg && recessedL.bg2 != sjLight.bg2,
            "recessed light adjusts both bg and bg2");
        check(((recessedL.bg >> 16) & 0xFF) < ((recessedL.bg2 >> 16) & 0xFF),
            "recessed light makes chat bg deeper than sidebar bg2");

        ThemeTokens sjDark = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SUJIAN, "#4285f4", true, 1.0f, false);
        ThemeTokens recessedD = SurfaceToneAdjuster.apply(sjDark, true,
            new SurfaceToneAdjuster.ToneConfig(0, 0, SurfaceToneAdjuster.LAYER_RECESSED));
        check(((recessedD.bg >> 16) & 0xFF) < ((sjDark.bg >> 16) & 0xFF)
                && ((recessedD.bg2 >> 16) & 0xFF) > ((sjDark.bg2 >> 16) & 0xFF),
            "recessed dark deepens chat bg and lifts sidebar bg2");

        // Lifted surfaces (panelBg, composerPill, inputBg) follow sliders smoothly without stuck white/ivory
        ThemeTokens dimmed = SurfaceToneAdjuster.apply(sjLight, false,
            new SurfaceToneAdjuster.ToneConfig(-8, 6, SurfaceToneAdjuster.LAYER_DARKER));
        check(dimmed.liftedBg != sjLight.liftedBg, "liftedBg shifts with sliders");
        check(dimmed.rules.panelBgColor(dimmed, false) == dimmed.liftedBg,
            "sujian light panelBgColor follows shifted liftedBg");
        check(dimmed.rules.composerPillStyle(dimmed, false).bgColor() == dimmed.liftedBg,
            "sujian light composerPill follows shifted liftedBg");
        check(SkinPageMetrics.inputBgColor(dimmed, false) == dimmed.liftedBg,
            "sujian light inputBgColor follows shifted liftedBg");
    }

    private static void testAllSkinsExtremeWcagAaAndGeometry() {
        int[] lightSamples = { SurfaceToneAdjuster.MIN_LIGHT_STEPS, 0, SurfaceToneAdjuster.MAX_LIGHT_STEPS };
        int[] warmSamples = { SurfaceToneAdjuster.MIN_WARM, 0, SurfaceToneAdjuster.MAX_WARM };
        String[] layers = {
            SurfaceToneAdjuster.LAYER_DARKER,
            SurfaceToneAdjuster.LAYER_FLAT,
            SurfaceToneAdjuster.LAYER_RECESSED
        };

        for (String skin : ThemePalettes.WEB_SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens base = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                for (int ls : lightSamples) {
                    for (int ws : warmSamples) {
                        for (String lay : layers) {
                            SurfaceToneAdjuster.ToneConfig cfg = new SurfaceToneAdjuster.ToneConfig(ls, ws, lay);
                            ThemeTokens t = SurfaceToneAdjuster.apply(base, dark, cfg);
                            String tag = skin + "/" + (dark ? "dark" : "light") + "(" + ls + "," + ws + "," + lay + ")";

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
                            if (!cfg.isDefault()) checkAa(t.accent, t.bg, tag + " accent/bg");
                            checkAa(t.onSc, t.sc, tag + " onSc/sc");
                            checkAa(t.navActiveFg, t.navActiveBg, tag + " navActiveFg/navActiveBg");
                            if (ThemePrefs.SKIN_SHISE.equals(skin)) {
                                checkAa(t.onPc, t.pc, tag + " onPc/pc");
                            } else {
                                checkAa(t.fg, t.userBubble, tag + " fg/userBubble");
                            }

                            check(t.rules == base.rules
                                    && t.cornerCardDp == base.cornerCardDp
                                    && t.cornerBubbleDp == base.cornerBubbleDp
                                    && t.cornerChipDp == base.cornerChipDp
                                    && t.borderCardDp == base.borderCardDp
                                    && t.borderBubbleDp == base.borderBubbleDp
                                    && t.hasHairline == base.hasHairline,
                                tag + " preserves skin geometry & rules");
                        }
                    }
                }
            }
        }
    }

    private static void testLightDarkIndependenceAndColdStartParity() {
        String wallSeed = "#2e7d32";
        String palL = OklchMonet.pal8CommaString(OklchMonet.shiseScheme(wallSeed, false, 1.0f, false));
        String palD = OklchMonet.pal8CommaString(OklchMonet.shiseScheme(wallSeed, true, 1.0f, false));

        // Light mode edits do NOT bleed into dark mode
        Map<String, String> onlyLightEdited = SurfaceToneAdjuster.withTone(
            Map.of(ThemePrefs.KEY_SKIN, ThemePrefs.SKIN_SUJIAN),
            false,
            new SurfaceToneAdjuster.ToneConfig(-6, 5, SurfaceToneAdjuster.LAYER_DARKER));
        ThemeTokens rtLight = NativeTheme.resolveTokens(onlyLightEdited, null, wallSeed, false, 1.0f, false);
        ThemeTokens rtDark = NativeTheme.resolveTokens(onlyLightEdited, null, wallSeed, true, 1.0f, false);
        ThemeTokens baseDark = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SUJIAN, wallSeed, true, 1.0f, false);
        check(rtLight.bg != ThemePalettes.forWebSkin(ThemePrefs.SKIN_SUJIAN, wallSeed, false, 1.0f, false).bg,
            "light mode tone tweak modifies light bg");
        check(rtDark.bg == baseDark.bg && rtDark.bg2 == baseDark.bg2,
            "light mode tone tweak leaves dark mode untouched");

        // Cold-start UiPaletteCompat vs Runtime NativeTheme.resolveTokens bit-for-bit parity
        SurfaceToneAdjuster.ToneConfig[] configs = {
            new SurfaceToneAdjuster.ToneConfig(-6, 5, SurfaceToneAdjuster.LAYER_DARKER),
            new SurfaceToneAdjuster.ToneConfig(4, -7, SurfaceToneAdjuster.LAYER_FLAT),
            new SurfaceToneAdjuster.ToneConfig(-3, 4, SurfaceToneAdjuster.LAYER_RECESSED)
        };
        String[] keys = { "bg", "card", "field", "line", "fg", "dim", "hint", "accent" };

        for (String skin : ThemePalettes.WEB_SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                for (SurfaceToneAdjuster.ToneConfig cfg : configs) {
                    Map<String, String> base = new LinkedHashMap<>();
                    base.put(ThemePrefs.KEY_SKIN, skin);
                    base.put(ThemePrefs.KEY_PAL_LIGHT, palL);
                    base.put(ThemePrefs.KEY_PAL_DARK, palD);
                    Map<String, String> prefs = SurfaceToneAdjuster.withTone(base, dark, cfg);

                    ThemeTokens rt = NativeTheme.resolveTokens(prefs, null, wallSeed, dark, 1.0f, false);
                    int[] expected = { rt.bg, rt.bg2, rt.bg4, rt.borderSubtle, rt.fg, rt.fgSub, rt.fg3Decor, rt.accent };
                    for (int i = 0; i < keys.length; i++) {
                        int cold = UiPaletteCompat.palFromPrefs(prefs, dark, keys[i]);
                        check(cold == expected[i],
                            "cold/runtime parity " + skin + "/" + dark + "/" + cfg.cachePart() + " key=" + keys[i]
                                + " cold=" + ThemeTokens.toLowerHex(cold) + " rt=" + ThemeTokens.toLowerHex(expected[i]));
                    }
                    int wantDot = ThemePrefs.SKIN_ZHUYUE.equals(skin) ? rt.zyBlue : rt.accent;
                    check(UiPaletteCompat.dotColorFromPrefs(prefs, dark) == wantDot,
                        "UiPaletteCompat dotColor parity with surface tone on " + skin + "/" + dark);
                }
            }
        }
    }
}
