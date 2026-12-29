package ha.chi.neo;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerDraftCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.LiveStatusQueries;
import ha.chi.neo.ui.theme.AccentAdjuster;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.OklchMonet;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M6 R4 集中皮肤规则、字体隔离、清理守卫与拆分辅助类回归单测（Tier 2 存根安全，不构造 View 或 NativeTheme）。
 */
public final class SkinRulesRegressionTest {
    private static int passed = 0;
    private static final String[] SKINS = {
        ThemePrefs.SKIN_SHISE,
        ThemePrefs.SKIN_QIUSUO,
        ThemePrefs.SKIN_ZHUYUE,
        ThemePrefs.SKIN_SUJIAN
    };

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkClose(float actual, float expected, String msg) {
        if (Math.abs(actual - expected) > 1e-4f) {
            throw new AssertionError("FAIL: " + msg + " (got " + actual + ", expected " + expected + ")");
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testEnginePropagationMatrix();
        testQiusuoTopDividerAndComposerPillInvariants();
        testFontSeparationAndSpScaling();
        testExactSkinTokenMatrix();
        testSessionRowStyleMatrix();
        testCleanupAndDecentralizationGuards();
        testRefactoredHelperRuntimeContracts();
        testDrawerHeaderBrandAndCollapseButtonContract();

        System.out.println("PASS SkinRulesRegressionTest (" + passed + " assertions)");
    }

    private static void testEnginePropagationMatrix() {
        for (String skin : SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens t = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                check(t != null && t.rules != null, "forWebSkin propagates non-null rules for " + skin + "/" + dark);
                check(skin.equals(t.rules.skin()), "forWebSkin rules.skin() matches " + skin);

                ThemeTokens accented = AccentAdjuster.applyCustomAccent(t, skin, dark, "#1e88e5");
                check(accented != null && accented.rules != null,
                    "applyCustomAccent preserves non-null rules for " + skin + "/" + dark);
                check(skin.equals(accented.rules.skin()),
                    "applyCustomAccent rules.skin() preserves " + skin);
            }
        }

        for (boolean dark : new boolean[] { false, true }) {
            ThemeTokens shise = OklchMonet.shiseScheme("#3b82f6", dark, 1.0f, true);
            check(shise != null && shise.rules != null && shise.rules.isSoftTonal(),
                "OklchMonet.shiseScheme propagates SKIN_SHISE rules (dark=" + dark + ")");
        }

        check(SkinRules.forSkin(null).isSoftTonal(), "SkinRules.forSkin(null) defaults to shise");
        check(SkinRules.forSkin("goucheng").isSoftTonal()
                && ThemePrefs.SKIN_SHISE.equals(SkinRules.forSkin("goucheng").skin()),
            "SkinRules.forSkin(goucheng) silently falls back to shise");
        check(SkinRules.forSkin("native").isSoftTonal()
                && ThemePrefs.SKIN_SHISE.equals(SkinRules.forSkin("native").skin()),
            "SkinRules.forSkin(native) silently falls back to shise");
        check(SkinRules.forSkin("PAPER").isSoftTonal(), "SkinRules.forSkin(PAPER) maps to shise");
        check(SkinRules.forSkin("MINIMAL").isMinimal(), "SkinRules.forSkin(MINIMAL) maps to qiusuo");
    }

    private static void testQiusuoTopDividerAndComposerPillInvariants() {
        for (String skin : SKINS) {
            SkinRules r = SkinRules.forSkin(skin);
            boolean isQiusuo = ThemePrefs.SKIN_QIUSUO.equals(skin);
            check(r.usePlainTopbarBg() == isQiusuo,
                "usePlainTopbarBg() true ONLY for qiusuo (" + skin + ")");
            check(r.useSingleLayerPermStrip() == isQiusuo,
                "useSingleLayerPermStrip() true ONLY for qiusuo (" + skin + ")");
        }

        ThemeTokens qLight = ThemePalettes.forWebSkin(ThemePrefs.SKIN_QIUSUO, "#4285f4", false, 1.0f, false);
        SkinRules.ComposerPillStyle lightPill = qLight.rules.composerPillStyle(qLight, false);
        check(lightPill.bgColor() == 0xFFFFFFFF, "qiusuo light pill bgColor == 0xFFFFFFFF");
        checkClose(lightPill.strokeDp(), 1.0f, "qiusuo light pill strokeDp == 1.0f");
        check(lightPill.strokeColor() == ThemeTokens.withAlpha(qLight.fg, 0x0F), "qiusuo light pill uses a faint semantic outline");
        checkClose(lightPill.cornerDp(), 24f, "qiusuo light pill cornerDp == 24f");
        checkClose(lightPill.elevationDp(), 2f, "qiusuo light pill uses a low elevation");
        check(lightPill.shadowColor() == qLight.rules.cardShadowColor(false), "qiusuo light pill uses the tinted card shadow");
        check(lightPill.sendBtnSizeDp() == 34, "qiusuo light pill sendBtnSizeDp == 34");
        check(lightPill.minHeightDp() == 48, "qiusuo light pill minHeightDp == 48");

        ThemeTokens qDark = ThemePalettes.forWebSkin(ThemePrefs.SKIN_QIUSUO, "#4285f4", true, 1.0f, false);
        SkinRules.ComposerPillStyle darkPill = qDark.rules.composerPillStyle(qDark, true);
        check(darkPill.bgColor() == qDark.bg2, "qiusuo dark pill bgColor == tokens.bg2");
        checkClose(darkPill.strokeDp(), 1f, "qiusuo dark pill strokeDp == 1f");
        check(darkPill.strokeColor() == qDark.border, "qiusuo dark pill strokeColor == tokens.border");
        checkClose(darkPill.cornerDp(), 24f, "qiusuo dark pill cornerDp == 24f");
        checkClose(darkPill.elevationDp(), 0f, "qiusuo dark pill elevationDp == 0f");
        check(darkPill.shadowColor() == 0, "qiusuo dark pill shadowColor == 0");
        check(darkPill.sendBtnSizeDp() == 34, "qiusuo dark pill sendBtnSizeDp == 34");
        check(darkPill.minHeightDp() == 48, "qiusuo dark pill minHeightDp == 48");
    }

    private static void testFontSeparationAndSpScaling() throws IOException {
        check(SkinRules.usesReadTypeface(false, "body"), "assistant body uses readTypeface");
        check(SkinRules.usesReadTypeface(false, "heading"), "assistant heading uses readTypeface");
        check(SkinRules.usesReadTypeface(false, "quote"), "assistant quote uses readTypeface");
        check(SkinRules.usesReadTypeface(false, "list"), "assistant list uses readTypeface");
        check(SkinRules.usesReadTypeface(false, null), "assistant null variant uses readTypeface");
        check(SkinRules.usesReadTypeface(true, "quote"), "user quote uses readTypeface");
        check(!SkinRules.usesReadTypeface(true, "body"), "user body uses uiTypeface");
        check(!SkinRules.usesReadTypeface(true, "heading"), "user heading uses uiTypeface");
        check(!SkinRules.usesReadTypeface(true, "list"), "user list uses uiTypeface");
        check(!SkinRules.usesReadTypeface(true, null), "user null variant uses uiTypeface");

        String paraSrc = readRepoFile("android/java/ha/chi/neo/ui/chat/blocks/ParagraphBinder.java");
        check(paraSrc.contains("(!isUser || \"quote\".equals(variant)) ? theme.readTypeface : theme.uiTypeface")
                && paraSrc.contains("(!isUser || \"quote\".equals(variant)) ? theme.readBoldTypeface : theme.uiBoldTypeface"),
            "ParagraphBinder ternary expressions match SkinRules.usesReadTypeface truth table");

        checkClose(NativeTheme.computeUiSp(15f), 15f * 0.93f, "computeUiSp(15f) == 15f * 0.93f");
        checkClose(NativeTheme.computeUiSp(14f), 14f * 0.93f, "computeUiSp(14f) == 14f * 0.93f");
        checkClose(NativeTheme.computeReadSp(15f, true), 15f * 0.96f, "computeReadSp(15f, true) == 15f * 0.96f");
        checkClose(NativeTheme.computeReadSp(15f, false), 15f * 0.93f, "computeReadSp(15f, false) == 15f * 0.93f");

        String ntSrc = readRepoFile("android/java/ha/chi/neo/ui/theme/NativeTheme.java");
        check(ntSrc.contains("this.uiTypeface = NativeFontLoader.bodyTypeface(ctx, false);")
                && ntSrc.contains("this.uiBoldTypeface = NativeFontLoader.bodyBoldTypeface(ctx, false);"),
            "NativeTheme assigns uiTypeface/uiBoldTypeface independently of useSerif");
        check(ntSrc.contains("this.readTypeface = NativeFontLoader.bodyTypeface(ctx, tokens.useSerif);")
                && ntSrc.contains("this.readBoldTypeface = NativeFontLoader.bodyBoldTypeface(ctx, tokens.useSerif);"),
            "NativeTheme assigns readTypeface/readBoldTypeface from tokens.useSerif");

        String[] criticalFontPaddingChrome = {
            "android/java/ha/chi/neo/ui/composer/ComposerAttachmentBar.java",
            "android/java/ha/chi/neo/ui/composer/ComposerPermStripView.java",
            "android/java/ha/chi/neo/ui/composer/ComposerCompletionView.java",
            "android/java/ha/chi/neo/ui/composer/ComposerPlusSheet.java",
            "android/java/ha/chi/neo/ui/drawer/DrawerChromeViews.java",
            "android/java/ha/chi/neo/ui/drawer/DrawerRowStyleHelper.java",
            "android/java/ha/chi/neo/ui/widgets/CodeBlockView.java",
            "android/java/ha/chi/neo/ui/chat/blocks/PermCardBinder.java",
            "android/java/ha/chi/neo/ui/shell/QuotaPopoverHelper.java",
            "android/java/ha/chi/neo/ui/shell/NativeThemeDialog.java",
            "android/java/ha/chi/neo/ui/theme/UiToast.java"
        };
        for (String rel : criticalFontPaddingChrome) {
            String src = readRepoFile(rel);
            check(src.contains("setIncludeFontPadding(false)"),
                "setIncludeFontPadding(false) anti-regression guard in " + rel);
        }
        // Global ui/ .bodyTypeface/.bodyBoldTypeface ban outside NativeTheme.java is enforced in scripts/native-host-lint.mjs.
    }

    private static void testExactSkinTokenMatrix() {
        for (String skin : SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens t = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                SkinRules r = t.rules;
                checkClose(r.inlineCodeBorderDp(), 0f, "inlineCodeBorderDp() == 0f for " + skin + "/" + dark);
                float expectedTableCorner = ThemePrefs.SKIN_SHISE.equals(skin) ? 12f : 0f;
                checkClose(r.tableCornerDp(), expectedTableCorner,
                    "tableCornerDp() == " + expectedTableCorner + " for " + skin + "/" + dark);
                check(!r.tableShowZebra(), "tableShowZebra() == false for " + skin + "/" + dark);
                check(r.tableHeaderBgColor(t) == t.bg3, "tableHeaderBgColor == t.bg3 for " + skin + "/" + dark);
                check(r.tableCellFgColor(t) == t.fgSub, "tableCellFgColor == t.fgSub for " + skin + "/" + dark);
                if (!ThemePrefs.SKIN_QIUSUO.equals(skin)) {
                    check(r.standaloneThinkTitleInk(t, dark) == t.fgMuted,
                        "non-qiusuo standaloneThinkTitleInk == t.fgMuted for " + skin + "/" + dark);
                }
            }
        }

        // shise
        ThemeTokens shT = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SHISE, "#4285f4", false, 1.0f, false);
        SkinRules sh = shT.rules;
        check(sh.isSoftTonal(), "shise isSoftTonal()");
        check(sh.userBubbleTextColor(shT) == shT.onPc, "shise userBubbleTextColor == t.onPc");
        checkClose(sh.userBubbleTailCornerDp(18f), 6f, "shise userBubbleTailCornerDp(18f) == 6f");
        checkClose(sh.codeBlockCornerDp(), 12f, "shise codeBlockCornerDp() == 12f");
        checkClose(sh.toolCardCornerDp(), 16f, "shise toolCardCornerDp() == 16f");
        check(sh.hideDockedDrawerDivider(), "shise hideDockedDrawerDivider()");
        check(sh.hasDrawerRightRounding(), "shise hasDrawerRightRounding()");
        checkClose(sh.overlayDrawerRightRoundingDp(), 16f, "shise overlayDrawerRightRoundingDp() == 16f");
        checkClose(sh.inlineCodeCornerDp(), 6f, "shise inlineCodeCornerDp() == 6f");
        check(sh.navDividerColor(shT) == shT.borderSubtle, "shise navDividerColor == t.borderSubtle");
        SkinRules.ComposerPillStyle shPill = sh.composerPillStyle(shT, false);
        check(shPill.minHeightDp() == 52, "shise composerPill minHeightDp == 52");
        check(shPill.sendBtnSizeDp() == 40, "shise composerPill sendBtnSizeDp == 40");
        checkClose(shPill.strokeDp(), 0f, "shise composerPill strokeDp == 0f");
        checkClose(shPill.cornerDp(), 28f, "shise composerPill cornerDp == 28f");

        checkClose(SkinRules.forSkin(ThemePrefs.SKIN_QIUSUO).overlayDrawerRightRoundingDp(), 21f,
            "qiusuo overlay drawer rounds outer corners to 21f");
        checkClose(SkinRules.forSkin(ThemePrefs.SKIN_ZHUYUE).overlayDrawerRightRoundingDp(), 21f,
            "zhuyue overlay drawer rounds outer corners to 21f");

        // zhuyue
        ThemeTokens zyT = ThemePalettes.forWebSkin(ThemePrefs.SKIN_ZHUYUE, "#4285f4", false, 1.0f, false);
        SkinRules zy = zyT.rules;
        check(zy.isCrispMono(), "zhuyue isCrispMono()");
        check(zy.topbarBorderDp() == 0, "zhuyue topbarBorderDp() == 0");
        checkClose(zy.toolCardCornerDp(), 10f, "zhuyue toolCardCornerDp() == 10f");
        checkClose(zy.tableCornerDp(), 0f, "zhuyue tableCornerDp() == 0f");
        check(!zy.useSingleLayerPermStrip(), "zhuyue useSingleLayerPermStrip() == false");
        checkClose(zy.inlineCodeCornerDp(), 5f, "zhuyue inlineCodeCornerDp() == 5f");
        SkinRules.ComposerPillStyle zyPill = zy.composerPillStyle(zyT, false);
        check(zyPill.minHeightDp() == 48, "zhuyue composerPill minHeightDp == 48");
        check(zyPill.sendBtnSizeDp() == 34, "zhuyue composerPill sendBtnSizeDp == 34");
        checkClose(zyPill.cornerDp(), 28f, "zhuyue composerPill cornerDp == 28f");
        checkClose(zyPill.elevationDp(), 0f, "zhuyue composerPill elevationDp == 0f");
        check(zy.listMarkerColor(zyT, "task", false, false) == zyT.zyBlue,
            "zhuyue task listMarkerColor uses zyBlue");
        check(zy.listMarkerColor(zyT, "list", true, false) == zyT.zyBlue,
            "zhuyue ordered listMarkerColor uses zyBlue");
        check(zy.contextBarOnFill(zyT) == zyT.fg, "zhuyue contextBarOnFill == t.fg");
        check(zy.contextBarFillStart(zyT) == zyT.bg4, "zhuyue contextBarFillStart == t.bg4");
        check(zy.contextBarFillEnd(zyT) == SkinRules.mixColors(zyT.accent, zyT.bg4, 0.30f),
            "zhuyue contextBarFillEnd == mixColors(accent, bg4, 0.30f)");

        // sujian: 100% zhuyue geometry + warm paper/charcoal palette (no stark #FFFFFF)
        ThemeTokens sjLight = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SUJIAN, "#4285f4", false, 1.0f, false);
        ThemeTokens sjDark = ThemePalettes.forWebSkin(ThemePrefs.SKIN_SUJIAN, "#4285f4", true, 1.0f, false);
        SkinRules sj = sjLight.rules;
        check(sj.isWarmPaper() && !sj.isCrispMono() && !sj.isSoftTonal() && !sj.isMinimal(),
            "sujian rules identity");
        check("素笺".equals(sj.displayNameKey()), "sujian displayNameKey");
        check(sj.topbarBorderDp() == zy.topbarBorderDp(), "sujian topbarBorderDp matches zhuyue");
        checkClose(sj.toolCardCornerDp(), zy.toolCardCornerDp(), "sujian toolCardCornerDp matches zhuyue");
        checkClose(sj.codeBlockCornerDp(), zy.codeBlockCornerDp(), "sujian codeBlockCornerDp matches zhuyue");
        checkClose(sj.tableCornerDp(), zy.tableCornerDp(), "sujian tableCornerDp matches zhuyue");
        checkClose(sj.inlineCodeCornerDp(), zy.inlineCodeCornerDp(), "sujian inlineCodeCornerDp matches zhuyue");
        checkClose(sj.overlayDrawerRightRoundingDp(), zy.overlayDrawerRightRoundingDp(),
            "sujian overlayDrawerRightRoundingDp matches zhuyue");
        check(sj.drawerStyle().equals(zy.drawerStyle()), "sujian drawerStyle matches zhuyue");
        check(sj.blockquoteHasCard() == zy.blockquoteHasCard(), "sujian blockquoteHasCard matches zhuyue");
        check(sj.pageBgColor(sjLight, false) == sjLight.bg2 && sj.pageBgColor(sjDark, true) == sjDark.bg,
            "sujian pageBgColor hierarchy matches zhuyue");
        check(sj.panelBgColor(sjLight, false) == 0xFFFAF8F3 && sj.panelBgColor(sjDark, true) == sjDark.bg3,
            "sujian panelBgColor uses warm ivory light & bg3 dark");
        SkinRules.ComposerPillStyle sjPill = sj.composerPillStyle(sjLight, false);
        check(sjPill.minHeightDp() == zyPill.minHeightDp()
                && sjPill.sendBtnSizeDp() == zyPill.sendBtnSizeDp()
                && sjPill.containerPadVDp() == zyPill.containerPadVDp()
                && sjPill.inputPadVDp() == zyPill.inputPadVDp()
                && sjPill.plusBtnBottomDp() == zyPill.plusBtnBottomDp()
                && sjPill.interjectBtnBottomDp() == zyPill.interjectBtnBottomDp(),
            "sujian composerPill geometry matches zhuyue exactly");
        checkClose(sjPill.cornerDp(), zyPill.cornerDp(), "sujian composerPill cornerDp == 28f");
        checkClose(sjPill.strokeDp(), zyPill.strokeDp(), "sujian composerPill strokeDp == 1f");
        checkClose(sjPill.elevationDp(), zyPill.elevationDp(), "sujian composerPill elevationDp == 0f");
        check(sjPill.bgColor() == 0xFFFAF8F3, "sujian light composerPill avoids stark white");
        check(SkinPageMetrics.inputBgColor(sjLight, false) == 0xFFFAF8F3
                && SkinPageMetrics.inputBgColor(sjDark, true) == sjDark.bg4,
            "sujian inputBgColor avoids stark white and matches zhuyue dark bg4");

        // qiusuo shared card/inline corners & parity rules
        ThemeTokens qsLight = ThemePalettes.forWebSkin(ThemePrefs.SKIN_QIUSUO, "#4285f4", false, 1.0f, false);
        ThemeTokens qsDark = ThemePalettes.forWebSkin(ThemePrefs.SKIN_QIUSUO, "#4285f4", true, 1.0f, false);
        SkinRules qs = qsLight.rules;
        checkClose(qs.toolCardCornerDp(), 10f, "qiusuo toolCardCornerDp() == 10f");
        checkClose(qs.tableCornerDp(), 0f, "qiusuo tableCornerDp() == 0f");
        checkClose(qs.inlineCodeCornerDp(), 5f, "qiusuo inlineCodeCornerDp() == 5f");
        check(qs.listMarkerColor(qsLight, "list", false, false) == qsLight.fg,
            "qiusuo listMarkerColor uses t.fg");
        check(qs.listMarkerColor(qsLight, "task", false, true) == qsLight.okColor,
            "qiusuo checked task listMarkerColor uses t.okColor");
        check(!qs.blockquoteHasCard() && sh.blockquoteHasCard() && zy.blockquoteHasCard(),
            "blockquoteHasCard() false ONLY for qiusuo");
        check(qs.toolCardBorderColor(qsLight, false) == 0xFFEBEEF2,
            "qiusuo light toolCardBorderColor == 0xFFEBEEF2");
        check(qs.toolCardBorderColor(qsDark, true) == qsDark.border,
            "qiusuo dark toolCardBorderColor == t.border");
        check(qs.jumpBottomShadowColor(false) == 0x40000000
                && qs.jumpBottomShadowColor(true) == 0x55000000,
            "qiusuo jumpBottomShadowColor matches light 0x40000000 / dark 0x55000000");
        check(qs.cardShadowColor(false) == 0x180F1115
                && qs.cardShadowColor(true) == 0x55000000,
            "qiusuo cardShadowColor matches light 0x180F1115 / dark 0x55000000");
        check(qs.standaloneThinkTitleInk(qsLight, false) == 0xFF345EBA
                && qs.standaloneThinkTitleInk(qsDark, true) == 0xFF7D9ADF,
            "qiusuo standaloneThinkTitleInk matches 0xFF345EBA light / 0xFF7D9ADF dark");
        check(qs.errBgColor(qsLight, false) == 0xFFFDECEA
                && qs.errLineColor(qsLight, false) == 0xFFF5C2BB
                && qs.errFgColor(qsLight, false) == 0xFFBA2723,
            "qiusuo light err colors match Web");
        check(qs.errBgColor(qsDark, true) == 0xFF3C1F1B
                && qs.errLineColor(qsDark, true) == 0xFF6B2B25
                && qs.errFgColor(qsDark, true) == 0xFFF8A8A0,
            "qiusuo dark err colors match Web");
        check(SkinVisuals.purpleColor(qs, qsLight, false) == 0xFF7650C0
                && SkinVisuals.purpleColor(qs, qsDark, true) == 0xFFB49AE0,
            "qiusuo purpleColor matches 0xFF7650C0 light / 0xFFB49AE0 dark");
        check("\u25B6".equals(SkinRules.toggleTriGlyph(false))
                && "\u25BC".equals(SkinRules.toggleTriGlyph(true)),
            "SkinRules.toggleTriGlyph returns ▶ / ▼");
    }

    private static void testSessionRowStyleMatrix() {
        for (String skin : SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens t = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                SkinRules r = t.rules;
                float wantCorner = SkinPageMetrics.cardCornerDp(r);

                SkinPageMetrics.SessionRowStyle idle = SkinPageMetrics.sessionRowStyle(t, dark, false, false);
                checkClose(idle.cornerDp(), wantCorner, "idle session row corner matches cardCornerDp for " + skin + "/" + dark);
                check(idle.fillColor() == SkinPageMetrics.panelBgColor(t, dark),
                    "idle session row fill matches panelBgColor for " + skin + "/" + dark);
                checkClose(idle.strokeDp(), SkinPageMetrics.cardStrokeDp(r),
                    "idle session row strokeDp matches cardStrokeDp for " + skin + "/" + dark);
                check(idle.strokeColor() == SkinPageMetrics.cardStrokeColor(t),
                    "idle session row strokeColor matches cardStrokeColor for " + skin + "/" + dark);
                check(idle.sizeBgColor() == t.bg3, "idle size pill uses t.bg3 for " + skin + "/" + dark);

                SkinPageMetrics.SessionRowStyle active = SkinPageMetrics.sessionRowStyle(t, dark, true, false);
                checkClose(active.cornerDp(), wantCorner, "active session row corner matches cardCornerDp for " + skin + "/" + dark);
                check(active.fillColor() == r.sessionActiveFill(t, true),
                    "active session row fill matches drawer sessionActiveFill for " + skin + "/" + dark);
                checkClose(active.strokeDp(), 0f, "active session row has no hard outline for " + skin + "/" + dark);
                check(active.titleColor() == r.sessionActiveTextColor(t, true),
                    "active session row titleColor matches sessionActiveTextColor for " + skin + "/" + dark);
                check(active.sizeBgColor() != t.bg3,
                    "active size pill uses translucent tint instead of flat bg3 for " + skin + "/" + dark);
                if (r.isSoftTonal()) {
                    check(active.subColor() == ThemeTokens.withAlpha(t.onSc, 0xCC)
                            && active.mutedColor() == ThemeTokens.withAlpha(t.onSc, 0xB3),
                        "shise active row tints sub/muted text from onSc for dark=" + dark);
                } else {
                    check(active.subColor() == t.fgSub && active.mutedColor() == t.fg3Decor,
                        "non-shise active row keeps standard sub/muted text for " + skin + "/" + dark);
                }

                SkinPageMetrics.SessionRowStyle picked = SkinPageMetrics.sessionRowStyle(t, dark, true, true);
                checkClose(picked.cornerDp(), wantCorner, "picked session row corner matches cardCornerDp for " + skin + "/" + dark);
                check(picked.fillColor() == ThemeTokens.withAlpha(t.accent, dark ? 0x33 : 0x1E),
                    "picked session row fill uses soft accent tint for " + skin + "/" + dark);
                checkClose(picked.strokeDp(), 1f, "picked session row has 1dp accent outline for " + skin + "/" + dark);
                check(picked.titleColor() == t.fg, "picked session row keeps readable fg title for " + skin + "/" + dark);
            }
        }
    }

    private static void testCleanupAndDecentralizationGuards() throws IOException {
        Path uiDir = resolveRepoPath("android/java/ha/chi/neo/ui");
        Path deadSheet = uiDir.resolve("composer/ComposerSheetDialog.java");
        check(!Files.exists(deadSheet), "ComposerSheetDialog.java must not exist");

        String detailSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeDetailDialogs.java");
        check(!detailSrc.contains("showChatMoreMenu"),
            "showChatMoreMenu dead method must not exist in NativeDetailDialogs.java");
        // Global ui/ raw skin literal & ThemePrefs.SKIN_* isolation is enforced in scripts/native-host-lint.mjs.
    }

    private static void testRefactoredHelperRuntimeContracts() {
        // 1. ComposerDraftCodec / ComposerCodec round-trip parity
        ComposerModels.AttachmentItem a1 = new ComposerModels.AttachmentItem("/tmp/a.png", "a.png", "image", 1234L, false);
        ComposerModels.AttachmentItem a2 = new ComposerModels.AttachmentItem("/tmp/b.pdf", "b.pdf", "file", 9_999_999L, true);
        ComposerModels.LostSlot lost = new ComposerModels.LostSlot("unsent msg", List.of(a2), 1700000000123L, "idem-42");
        ComposerModels.DraftSlot slot1 = new ComposerModels.DraftSlot("hello draft", List.of(a1), 1700000000456L, lost);
        ComposerModels.DraftSlot slot2 = new ComposerModels.DraftSlot("second", List.of(), 1700000000789L, null);
        Map<String, ComposerModels.DraftSlot> input = new LinkedHashMap<>();
        input.put("s1", slot1);
        input.put("s2", slot2);

        String encDirect = ComposerDraftCodec.encodeDraftMap(input);
        String encProxy = ComposerCodec.encodeDraftMap(input);
        check(encDirect.equals(encProxy), "ComposerDraftCodec and ComposerCodec encodeDraftMap match");
        Map<String, ComposerModels.DraftSlot> decDirect = ComposerDraftCodec.decodeDraftMap(encDirect);
        Map<String, ComposerModels.DraftSlot> decProxy = ComposerCodec.decodeDraftMap(encProxy);
        check(decDirect.equals(input) && decProxy.equals(input),
            "ComposerDraftCodec / ComposerCodec decodeDraftMap round-trip matches input");
        check(ComposerDraftCodec.decodeDraftMap("").isEmpty() && ComposerDraftCodec.decodeDraftMap(null).isEmpty(),
            "ComposerDraftCodec decodes empty/null to empty map");

        // 2. LiveStatusQueries / LiveStatusModels.LiveSnapshot parity
        LiveStatusModels.PendingPermInfo simplePerm = new LiveStatusModels.PendingPermInfo(
            "p1", "r1", "read_file", "read_file", "sum", "", "", "", List.of(), false, "", "", false, false, List.of());
        LiveStatusModels.PendingPermInfo askPerm = new LiveStatusModels.PendingPermInfo(
            "p2", "r1", "ask_user", "ask_user", "ask", "", "", "", List.of(), false, "", "", true, false, List.of());
        LiveStatusModels.BgTaskInfo bg1 = new LiveStatusModels.BgTaskInfo(
            "bg1", "agent", "inspect", "", 100L, 1000L, 2000L, 0L, false);
        LiveStatusModels.BgTaskInfo bgPool = new LiveStatusModels.BgTaskInfo(
            "bg2", "shell", "build", "", 200L, 3000L, 4000L, 0L, false);
        LiveStatusModels.ActiveRunInfo oldRun = new LiveStatusModels.ActiveRunInfo(
            "r-old", "c1", "s1", "old", "/ws", "", 100L, false, false, "default", List.of(simplePerm), List.of());
        LiveStatusModels.ActiveRunInfo newRun = new LiveStatusModels.ActiveRunInfo(
            "r-new", "c2", "s1", "new", "/ws", "r-old", 200L, false, false, "plan", List.of(simplePerm), List.of(bg1));
        LiveStatusModels.QueueEntry q1 = new LiveStatusModels.QueueEntry(
            "q1", "qc1", "queued", "s1", "", 300L, false, false, false, false);
        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(
            List.of(oldRun, newRun), List.of(q1), List.of(), Map.of("s-acp", List.of(bgPool)), 3, "anthropic", "claude", "s1");

        check(LiveStatusQueries.runForSession(null, "s1", "") == null, "runForSession(null) == null");
        check(snap.runForSession("s1", "") == newRun
                && LiveStatusQueries.runForSession(snap, "s1", "") == newRun,
            "runForSession picks latest startedAt run and matches LiveSnapshot");
        check(LiveStatusQueries.runForSession(snap, "", "r-old") == newRun,
            "runForSession matches follow id and picks newest");
        check(snap.queueForSession("s1", "").equals(List.of(q1))
                && snap.queueForSession("s1", "").equals(LiveStatusQueries.queueForSession(snap, "s1", "")),
            "queueForSession matches LiveStatusQueries");
        check(snap.bgTasksForSession("s1", "").equals(List.of(bg1))
                && snap.bgTasksForSession("s-acp", "").equals(List.of(bgPool))
                && snap.bgTasksForSession("s-acp", "").equals(LiveStatusQueries.bgTasksForSession(snap, "s-acp", "")),
            "bgTasksForSession resolves run bgList and acpBg fallback");
        check("自动接受编辑".equals(LiveStatusQueries.permissionModeLabel("acceptEdits"))
                && "只做计划".equals(LiveStatusModels.permissionModeLabel("plan"))
                && "自动判断".equals(LiveStatusQueries.permissionModeLabel("auto"))
                && "不询问".equals(LiveStatusQueries.permissionModeLabel("dontAsk"))
                && "全部放行".equals(LiveStatusQueries.permissionModeLabel("bypassPermissions"))
                && "逐项确认".equals(LiveStatusQueries.permissionModeLabel("default")),
            "permissionModeLabel covers all modes");
        check(LiveStatusQueries.allSimpleBatchAllowable(List.of(simplePerm))
                && LiveStatusModels.allSimpleBatchAllowable(List.of(simplePerm))
                && !LiveStatusQueries.allSimpleBatchAllowable(List.of(simplePerm, askPerm))
                && !LiveStatusQueries.allSimpleBatchAllowable(List.of())
                && !LiveStatusQueries.allSimpleBatchAllowable(null),
            "allSimpleBatchAllowable truth table");

        // 3. BlockBindContext selection payload truth tables
        check(!BlockBindContext.hasSelectionPayload(null) && !BlockBindContext.isSelectionOnlyPayload(null),
            "null payloads -> (false, false)");
        check(!BlockBindContext.hasSelectionPayload(List.of()) && !BlockBindContext.isSelectionOnlyPayload(List.of()),
            "empty payloads -> (false, false)");
        check(!BlockBindContext.hasSelectionPayload(List.of("x")) && !BlockBindContext.isSelectionOnlyPayload(List.of("x")),
            "[\"x\"] payloads -> (false, false)");
        check(BlockBindContext.hasSelectionPayload(List.of("sel")) && BlockBindContext.isSelectionOnlyPayload(List.of("sel")),
            "[\"sel\"] payloads -> (true, true)");
        check(BlockBindContext.hasSelectionPayload(Arrays.asList("x", "sel"))
                && !BlockBindContext.isSelectionOnlyPayload(Arrays.asList("x", "sel")),
            "[\"x\", \"sel\"] payloads -> (true, false)");
        check(BlockBindContext.hasSelectionPayload(Arrays.asList("sel", "sel"))
                && BlockBindContext.isSelectionOnlyPayload(Arrays.asList("sel", "sel")),
            "[\"sel\", \"sel\"] payloads -> (true, true)");
    }

    private static void testDrawerHeaderBrandAndCollapseButtonContract() throws IOException {
        for (String skin : SKINS) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens t = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                int accent = t.rules.brandAccentColor(t);
                int expected = ThemePrefs.SKIN_ZHUYUE.equals(skin) ? t.zyBlue : t.accent;
                check(accent == expected, "brandAccentColor matches expected for " + skin + "/" + dark);
                check(accent != t.fg, "brandAccentColor contrasts with primary fg for " + skin + "/" + dark);
            }
        }
        check(Arrays.equals(SkinRules.brandAccentSpanRange("HachiNeo"), new int[] { 5, 8 }),
            "brandAccentSpanRange highlights Neo in HachiNeo");
        check(Arrays.equals(SkinRules.brandAccentSpanRange("HachiNeo dev"), new int[] { 5, 8 }),
            "brandAccentSpanRange highlights Neo in HachiNeo dev");
        check(Arrays.equals(SkinRules.brandAccentSpanRange("Codnexture"), new int[] { 3, 10 }),
            "brandAccentSpanRange highlights nexture in Codnexture");
        check(Arrays.equals(SkinRules.brandAccentSpanRange("Codnexture dev"), new int[] { 3, 10 }),
            "brandAccentSpanRange highlights nexture in Codnexture dev");
        check(Arrays.equals(SkinRules.brandAccentSpanRange("Custom"), new int[] { -1, -1 })
                && Arrays.equals(SkinRules.brandAccentSpanRange(""), new int[] { -1, -1 })
                && Arrays.equals(SkinRules.brandAccentSpanRange(null), new int[] { -1, -1 }),
            "brandAccentSpanRange safely skips unknown/empty/null labels");

        String chromeSrc = readRepoFile("android/java/ha/chi/neo/ui/drawer/DrawerChromeViews.java");
        check(chromeSrc.contains("HEADER_BRAND_SP = 22f")
                && chromeSrc.contains("OVERLAY_BRAND_SP = 18f")
                && chromeSrc.contains("HEADER_MIN_HEIGHT_DP = 44"),
            "DrawerChromeViews keeps 22sp docked brand title for tablets and scales overlay phone drawer down ~18% to 18sp");
        check(chromeSrc.contains("dockedMode ? theme.uiBoldTypeface : theme.uiTypeface")
                && chromeSrc.contains("applyBrandTitle();"),
            "DrawerChromeViews lightens brand typeface weight in overlay drawer and refreshes on docked mode change");
        check(chromeSrc.contains("SkinRules.brandAccentSpanRange(") && chromeSrc.contains("brandAccentColor("),
            "DrawerChromeViews applies two-tone brand styling");
        check(!chromeSrc.contains("GradientDrawable.OVAL")
                && chromeSrc.contains("closeBtn.setVisibility(docked ? View.VISIBLE : View.GONE)")
                && chromeSrc.contains("collapseIconColor(theme.tokens, theme.dark)"),
            "DrawerChromeViews keeps bare muted double-chevron collapse button without oval backing and hides it in overlay drawer");

        String drawerSrc = readRepoFile("android/java/ha/chi/neo/ui/drawer/SessionDrawerView.java");
        check(drawerSrc.contains("public void setDockedMode(boolean docked)"),
            "SessionDrawerView exposes setDockedMode");
        String hostSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWorkspaceDrawerHost.java");
        check(hostSrc.contains("drawer.setDockedMode(false)") && hostSrc.contains("drawer.setDockedMode(docked)"),
            "NativeWorkspaceDrawerHost syncs docked mode for both swipe-open and placement sync");
        String shellSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWorkspaceShell.java");
        check(shellSrc.contains("drawerView.setDockedMode(docked)"),
            "NativeWorkspaceShell propagates docked mode on column measurement");

        String iconXml = readRepoFile("android/res/drawable/ic_sidebar_close.xml");
        check(iconXml.contains("M11.5,17.5 L6,12 L11.5,6.5 M18,17.5 L12.5,12 L18,6.5")
                && iconXml.contains("android:autoMirrored=\"true\"")
                && iconXml.contains("android:strokeWidth=\"1.7\""),
            "ic_sidebar_close uses minimal 1.7-stroke double-chevron vector with RTL autoMirrored");
    }

    private static Path resolveRepoPath(String relPath) throws IOException {
        String repoProp = System.getProperty("repo.root", "").trim();
        if (!repoProp.isEmpty()) {
            Path p = Paths.get(repoProp).resolve(relPath);
            if (Files.exists(p)) return p;
        }
        Path cur = Paths.get("").toAbsolutePath();
        while (cur != null) {
            Path candidate = cur.resolve(relPath);
            if (Files.exists(candidate)) return candidate;
            cur = cur.getParent();
        }
        throw new IOException("Cannot locate repo path: " + relPath);
    }

    private static String readRepoFile(String relPath) throws IOException {
        return Files.readString(resolveRepoPath(relPath), StandardCharsets.UTF_8);
    }
}
