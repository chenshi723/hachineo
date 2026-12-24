package ha.chi.neo;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.widget.PopupWindow;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.composer.ComposerCallbacks;
import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MathBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.function.Consumer;

/**
 * M1 黑盒验收单测（纯 JVM + android.jar 存根安全，零 View/Dialog/PopupWindow 实例构造）：
 * 覆盖 qiusuo 令牌（toolColor / inlineCodeBg / inlineCodeFg / quoteBar）、
 * NativeTheme 字体分流与别名契约、ThemeDialogHelper 零动画、no_window_anim.xml 与 styles.xml、
 * ic_stop_solid / ic_file 矢量资源与 NativeHostBridge 映射、
 * BlockBindContext.GROUP_COMPACT_USER_IMAGES 及 ComposerCallbacks / BlockHostCallbacks 默认方法契约。
 */
public final class QiusuoFontTokensTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testQiusuoPaletteTokens();
        testThemeTokensToolColorFallback();
        testNativeThemeTypefaceSeparationContract();
        testBlockBindContextCompactUserImages();
        testComposerCallbacksDefaults();
        testBlockHostCallbacksDefaults();
        testThemeDialogHelperZeroAnimContract();
        testNoWindowAnimAndStylesResources();
        testStopSolidAndFileDrawableMappings();
        testMathPreviewDialogUsesUiTypefaceAndZeroAnim();

        System.out.println("PASS QiusuoFontTokensTest (" + passed + " assertions)");
    }

    private static void testQiusuoPaletteTokens() {
        ThemeTokens light = ThemePalettes.forWebSkin("qiusuo", "#4285f4", false, 1.0f, false);
        check(light.toolColor == 0xFF2563EB, "qiusuo light toolColor == #2563EB");
        check(light.inlineCodeBg == 0xFFF1F3F5, "qiusuo light inlineCodeBg == bg3 (#F1F3F5)");
        check(light.inlineCodeFg == 0xFF0F1115, "qiusuo light inlineCodeFg == #0F1115");
        check(light.quoteBar == 0xFFB7C8FE, "qiusuo light quoteBar == #B7C8FE");
        check(light.bg == 0xFFFFFFFF && light.bg2 == 0xFFF9FAFB, "qiusuo light surfaces bg/bg2 match Web");
        check(ThemeTokens.contrastRatio(light.inlineCodeFg, light.inlineCodeBg) >= 4.5,
            "qiusuo light inlineCodeFg/inlineCodeBg meets WCAG AA (>= 4.5)");
        check(ThemeTokens.contrastRatio(light.toolColor, light.bg) >= 4.5,
            "qiusuo light toolColor/bg meets WCAG AA (>= 4.5)");

        ThemeTokens dark = ThemePalettes.forWebSkin("qiusuo", "#4285f4", true, 1.0f, true);
        check(dark.toolColor == 0xFF7AAAFF, "qiusuo dark toolColor == #7AAAFF");
        check(dark.inlineCodeBg == 0xFF232324, "qiusuo dark inlineCodeBg == bg3 (#232324)");
        check(dark.inlineCodeFg == 0xFFF9FAFB, "qiusuo dark inlineCodeFg == #F9FAFB");
        check(dark.quoteBar == 0xFF4868B2, "qiusuo dark quoteBar == #4868B2");
        check(ThemeTokens.contrastRatio(dark.inlineCodeFg, dark.inlineCodeBg) >= 4.5,
            "qiusuo dark inlineCodeFg/inlineCodeBg meets WCAG AA (>= 4.5)");
        check(ThemeTokens.contrastRatio(dark.toolColor, dark.bg) >= 4.5,
            "qiusuo dark toolColor/bg meets WCAG AA (>= 4.5)");
    }

    private static void testThemeTokensToolColorFallback() {
        ThemeTokens withAccentOnly = ThemeTokens.builder()
            .textAccent(0xFF111111, 0xFF555555, 0xFF777777, 0xFF888888,
                0xFF3366CC, 0xFF3366CC, 0xFFFFFFFF, 0xFFEAF0FF,
                0xFF3366CC, 0xFFFFFFFF, 0xFFEAF0FF, 0xFF111111,
                0xFFEAF0FF, 0xFF3366CC, 0x443366CC)
            .build();
        check(withAccentOnly.toolColor == 0xFF3366CC,
            "ThemeTokens unset toolColor falls back to accent");

        ThemeTokens defaultBuilt = ThemeTokens.builder().build();
        check(defaultBuilt.toolColor == 0xFF2563EB,
            "ThemeTokens unset toolColor & zero accent falls back to #2563EB");

        ThemeTokens explicit = ThemeTokens.builder()
            .textAccent(0xFF111111, 0xFF555555, 0xFF777777, 0xFF888888,
                0xFF3366CC, 0xFF3366CC, 0xFFFFFFFF, 0xFFEAF0FF,
                0xFF3366CC, 0xFFFFFFFF, 0xFFEAF0FF, 0xFF111111,
                0xFFEAF0FF, 0xFF3366CC, 0x443366CC)
            .toolColor(0xFF123456)
            .build();
        check(explicit.toolColor == 0xFF123456,
            "ThemeTokens explicit toolColor overrides accent fallback");
    }

    private static void testNativeThemeTypefaceSeparationContract() throws Exception {
        for (String fieldName : new String[] {
            "uiTypeface", "uiBoldTypeface",
            "readTypeface", "readBoldTypeface",
            "bodyTypeface", "bodyBoldTypeface"
        }) {
            Field f = NativeTheme.class.getField(fieldName);
            check(f.getType() == Typeface.class && Modifier.isFinal(f.getModifiers()),
                "NativeTheme." + fieldName + " is public final Typeface");
        }

        String src = readRepoFile("android/java/ha/chi/neo/ui/theme/NativeTheme.java");
        check(src.contains("this.uiTypeface = NativeFontLoader.bodyTypeface(ctx, false);"),
            "NativeTheme initializes uiTypeface with sans-serif (useSerif=false)");
        check(src.contains("this.uiBoldTypeface = NativeFontLoader.bodyBoldTypeface(ctx, false);"),
            "NativeTheme initializes uiBoldTypeface with sans-serif (useSerif=false)");
        check(src.contains("this.readTypeface = NativeFontLoader.bodyTypeface(ctx, tokens.useSerif);"),
            "NativeTheme initializes readTypeface using tokens.useSerif");
        check(src.contains("this.readBoldTypeface = NativeFontLoader.bodyBoldTypeface(ctx, tokens.useSerif);"),
            "NativeTheme initializes readBoldTypeface using tokens.useSerif");
        check(src.contains("this.bodyTypeface = this.readTypeface;"),
            "NativeTheme preserves bodyTypeface as readTypeface alias");
        check(src.contains("this.bodyBoldTypeface = this.readBoldTypeface;"),
            "NativeTheme preserves bodyBoldTypeface as readBoldTypeface alias");

        check(Math.abs(NativeFontLoader.LINE_SPACING_MULTIPLIER - 1.48f) < 1e-4f,
            "NativeFontLoader.LINE_SPACING_MULTIPLIER stays 1.48f");
        check(Math.abs(NativeFontLoader.readLineSpacingMultiplier(true) - 1.54f) < 1e-4f,
            "NativeFontLoader.readLineSpacingMultiplier(true) == 1.54f");
        check(Math.abs(NativeFontLoader.readLineSpacingMultiplier(false) - 1.48f) < 1e-4f,
            "NativeFontLoader.readLineSpacingMultiplier(false) == 1.48f");
        check(Math.abs(NativeFontLoader.readLetterSpacing(true) - 0.01f) < 1e-4f,
            "NativeFontLoader.readLetterSpacing(true) == 0.01f");
        check(Math.abs(NativeFontLoader.readLetterSpacing(false)) < 1e-4f,
            "NativeFontLoader.readLetterSpacing(false) == 0f");

        String fontSrc = readRepoFile("android/java/ha/chi/neo/ui/theme/NativeFontLoader.java");
        check(fontSrc.contains("CustomFallbackBuilder")
                && fontSrc.contains("inter-400.otf") && fontSrc.contains("hei-400.otf")
                && fontSrc.contains("spectral-400.otf") && fontSrc.contains("song-400.otf")
                && fontSrc.contains("ccmono.ttf"),
            "NativeFontLoader wires bundled CC Inter+Hei, CC Spectral+Song, and CC Mono fallback chains");
    }

    private static void testBlockBindContextCompactUserImages() {
        check(BlockBindContext.GROUP_NONE == 0, "GROUP_NONE == 0");
        check(BlockBindContext.GROUP_JOIN_PREV == 1, "GROUP_JOIN_PREV == 1");
        check(BlockBindContext.GROUP_JOIN_NEXT == 2, "GROUP_JOIN_NEXT == 2");
        check(BlockBindContext.GROUP_COMPACT_USER_IMAGES == 4, "GROUP_COMPACT_USER_IMAGES == 4");

        BlockBindContext compat8 = new BlockBindContext(null, null, null, false, 1, -1, -1, null);
        check(compat8.groupFlags() == BlockBindContext.GROUP_NONE, "8-arg constructor defaults groupFlags to GROUP_NONE");
        check(!compat8.compactUserImages() && !compat8.joinPrev() && !compat8.joinNext(),
            "GROUP_NONE disables joinPrev/joinNext/compactUserImages");

        BlockBindContext joinOnly = new BlockBindContext(
            null, null, null, false, 1, -1, -1, null,
            BlockBindContext.GROUP_JOIN_PREV | BlockBindContext.GROUP_JOIN_NEXT
        );
        check(joinOnly.joinPrev() && joinOnly.joinNext() && !joinOnly.compactUserImages(),
            "JOIN_PREV|JOIN_NEXT leaves compactUserImages false");

        BlockBindContext compactOnly = new BlockBindContext(
            null, null, null, false, 1, -1, -1, null,
            BlockBindContext.GROUP_COMPACT_USER_IMAGES
        );
        check(compactOnly.compactUserImages() && !compactOnly.joinPrev() && !compactOnly.joinNext(),
            "GROUP_COMPACT_USER_IMAGES enables compactUserImages only");

        BlockBindContext combined = new BlockBindContext(
            null, null, null, false, 1, -1, -1, null,
            BlockBindContext.GROUP_JOIN_PREV | BlockBindContext.GROUP_COMPACT_USER_IMAGES
        );
        check(combined.joinPrev() && !combined.joinNext() && combined.compactUserImages(),
            "JOIN_PREV|GROUP_COMPACT_USER_IMAGES preserves both flags");
    }

    private static void testComposerCallbacksDefaults() throws Exception {
        Method onNewSession = ComposerCallbacks.class.getMethod("onNewSession");
        Method onOpenCapabilities = ComposerCallbacks.class.getMethod("onOpenCapabilities");
        check(onNewSession.isDefault() && onNewSession.getReturnType() == void.class,
            "ComposerCallbacks.onNewSession() is a void default method");
        check(onOpenCapabilities.isDefault() && onOpenCapabilities.getReturnType() == void.class,
            "ComposerCallbacks.onOpenCapabilities() is a void default method");

        ComposerCallbacks stub = new ComposerCallbacks() {
            @Override public void onSendMessage(String typedText, List<ComposerModels.AttachmentItem> attachments, String idem, String mode) {}
            @Override public void onAbortRun() {}
            @Override public void onPickFiles() {}
            @Override public void onTakePhoto() {}
            @Override public void onTakeScreenshot() {}
            @Override public void onQuickAllowPerm(String permId) {}
            @Override public void onBatchAllowPerms(List<String> permIds) {}
            @Override public void onJumpToPerm(String permId) {}
            @Override public void onStopBgTask(String taskId) {}
            @Override public void onQueuePromote(String queueId) {}
            @Override public void onQueueRemove(String queueId) {}
            @Override public void onQueueClear(List<String> queueIds) {}
            @Override public void onInterruptedContinue(LiveStatusModels.InterruptedRun run) {}
            @Override public void onInterruptedResend(LiveStatusModels.InterruptedRun run) {}
            @Override public void onInterruptedDismiss(String id) {}
            @Override public void onChangePermMode(String mode) {}
            @Override public void onLoadModelsCatalog(String browseProvider, Consumer<ComposerModels.ModelsCatalog> onLoaded) {}
            @Override public void onSelectSessionModel(String provider, String model, String effort, boolean reset) {}
            @Override public void onQuerySlashCommands(Consumer<List<ComposerModels.SlashCommandItem>> onLoaded) {}
            @Override public void onQueryFiles(String dir, String query, Consumer<ComposerCodec.FilesPage> onLoaded) {}
            @Override public void onOpenQuotaHint() {}
        };
        stub.onNewSession();
        stub.onOpenCapabilities();
        check(true, "ComposerCallbacks default methods execute cleanly on legacy implementations");
    }

    private static void testBlockHostCallbacksDefaults() throws Exception {
        Method isStep = BlockHostCallbacks.class.getMethod("isToolStepExpanded", String.class);
        Method setStep = BlockHostCallbacks.class.getMethod("setToolStepExpanded", String.class, boolean.class);
        Method isAgents = BlockHostCallbacks.class.getMethod("isAgentsStripExpanded", String.class);
        Method setAgents = BlockHostCallbacks.class.getMethod("setAgentsStripExpanded", String.class, boolean.class);
        check(isStep.isDefault() && isStep.getReturnType() == boolean.class,
            "BlockHostCallbacks.isToolStepExpanded(String) is default boolean");
        check(setStep.isDefault() && setStep.getReturnType() == void.class,
            "BlockHostCallbacks.setToolStepExpanded(String, boolean) is default void");
        check(isAgents.isDefault() && isAgents.getReturnType() == boolean.class,
            "BlockHostCallbacks.isAgentsStripExpanded(String) is default boolean");
        check(setAgents.isDefault() && setAgents.getReturnType() == void.class,
            "BlockHostCallbacks.setAgentsStripExpanded(String, boolean) is default void");

        BlockHostCallbacks stub = new BlockHostCallbacks() {
            @Override public void onCopyText(String text, String label) {}
            @Override public void onLinkClick(String url) {}
            @Override public void onImageClick(ImageBlock block) {}
            @Override public void onMathCardClick(MathBlock block) {}
            @Override public void onToggleToolGroup(String blockId) {}
            @Override public void onLongPressMessage(String msgId) {}
            @Override public boolean isToolGroupExpanded(String blockId) { return false; }
            @Override public int getCodeScrollX(String blockId) { return 0; }
            @Override public void saveCodeScrollX(String blockId, int scrollX) {}
        };
        check(!stub.isToolStepExpanded("step-1"), "default isToolStepExpanded returns false");
        check(!stub.isAgentsStripExpanded("tg-1"), "default isAgentsStripExpanded returns false");
        stub.setToolStepExpanded("step-1", true);
        stub.setAgentsStripExpanded("tg-1", true);
        check(true, "default setToolStepExpanded/setAgentsStripExpanded execute cleanly");
    }

    private static void testThemeDialogHelperZeroAnimContract() throws Exception {
        Method pop1 = ThemeDialogHelper.class.getMethod("preparePopupWindow", PopupWindow.class);
        Method pop3 = ThemeDialogHelper.class.getMethod("preparePopupWindow", PopupWindow.class, Context.class, Drawable.class);
        Method sheet1 = ThemeDialogHelper.class.getMethod("prepareBottomSheetDialog", Dialog.class);
        Method sheet2 = ThemeDialogHelper.class.getMethod("prepareBottomSheetDialog", Dialog.class, float.class);
        Method resolveNoAnim = ThemeDialogHelper.class.getMethod("resolveNoWindowAnimStyle", Context.class);

        check(Modifier.isStatic(pop1.getModifiers()) && Modifier.isStatic(pop3.getModifiers()),
            "ThemeDialogHelper exposes static 1-arg and 3-arg preparePopupWindow");
        check(Modifier.isStatic(sheet1.getModifiers()) && Modifier.isStatic(sheet2.getModifiers()),
            "ThemeDialogHelper exposes static 1-arg and 2-arg prepareBottomSheetDialog");
        check(Modifier.isStatic(resolveNoAnim.getModifiers()) && resolveNoAnim.getReturnType() == int.class,
            "ThemeDialogHelper exposes static resolveNoWindowAnimStyle(Context)");

        check(ThemeDialogHelper.resolveNoWindowAnimStyle(null) == 0,
            "resolveNoWindowAnimStyle(null) safely returns 0");
        check(ThemeDialogHelper.resolveNoAnimDialogTheme(null, true) == NativeTheme.resolveAlertDialogTheme(true),
            "resolveNoAnimDialogTheme(null, true) falls back to dark alert theme");
        check(ThemeDialogHelper.resolveNoAnimDialogTheme(null, false) == NativeTheme.resolveAlertDialogTheme(false),
            "resolveNoAnimDialogTheme(null, false) falls back to light alert theme");

        // Safe null invocations
        ThemeDialogHelper.preparePopupWindow(null);
        ThemeDialogHelper.preparePopupWindow(null, null, null);
        ThemeDialogHelper.prepareBottomSheetDialog(null);
        ThemeDialogHelper.prepareBottomSheetDialog(null, 0f);
        check(true, "ThemeDialogHelper null PopupWindow/Dialog calls are safe no-ops");

        String src = stripJavaComments(readRepoFile("android/java/ha/chi/neo/ui/theme/ThemeDialogHelper.java"));
        // Global ui/ setWindowAnimations(0)/setAnimationStyle(0) ban is enforced in scripts/native-host-lint.mjs.
        check(src.contains("getIdentifier(\"NoWindowAnim\", \"style\""),
            "ThemeDialogHelper resolves NoWindowAnim via getResources().getIdentifier");
        check(!src.contains("ha.chi.neo.R"),
            "ThemeDialogHelper must not import or reference ha.chi.neo.R");
        check(src.contains("if (animId != 0)"),
            "ThemeDialogHelper guards setWindowAnimations/setAnimationStyle with animId != 0");
    }

    private static void testNoWindowAnimAndStylesResources() throws IOException {
        String noAnimXml = readRepoFile("android/res/anim/no_window_anim.xml");
        check(noAnimXml.contains("<alpha"), "no_window_anim.xml defines <alpha>");
        check(noAnimXml.contains("android:fromAlpha=\"1.0\"") && noAnimXml.contains("android:toAlpha=\"1.0\""),
            "no_window_anim.xml keeps alpha 1.0 -> 1.0");
        check(noAnimXml.contains("android:duration=\"0\""),
            "no_window_anim.xml specifies android:duration=\"0\"");

        for (String stylePath : new String[] {
            "android/res/values/styles.xml",
            "android/res/values-night/styles.xml"
        }) {
            String xml = readRepoFile(stylePath);
            check(xml.contains("name=\"NoWindowAnim\""), stylePath + " defines NoWindowAnim");
            check(xml.contains("android:windowEnterAnimation\">@anim/no_window_anim</item>"),
                stylePath + " NoWindowAnim windowEnterAnimation -> @anim/no_window_anim");
            check(xml.contains("android:windowExitAnimation\">@anim/no_window_anim</item>"),
                stylePath + " NoWindowAnim windowExitAnimation -> @anim/no_window_anim");
            check(!xml.contains("android:windowEnterAnimation\">@null</item>")
                    && !xml.contains("android:windowExitAnimation\">@null</item>"),
                stylePath + " must not use @null for NoWindowAnim enter/exit animations");
            check(xml.contains("name=\"NoAnimDialogDark\"")
                    && xml.contains("name=\"NoAnimDialogLight\"")
                    && xml.contains("android:windowAnimationStyle\">@style/NoWindowAnim</item>"),
                stylePath + " binds NoAnimDialogDark & NoAnimDialogLight to @style/NoWindowAnim");
        }
    }

    private static void testStopSolidAndFileDrawableMappings() throws IOException {
        String stopSolidXml = readRepoFile("android/res/drawable/ic_stop_solid.xml");
        check(stopSolidXml.contains("<vector") && stopSolidXml.contains("<path"),
            "android/res/drawable/ic_stop_solid.xml is a valid vector drawable");

        String fileXml = readRepoFile("android/res/drawable/ic_file.xml");
        check(fileXml.contains("<vector") && fileXml.contains("<path"),
            "android/res/drawable/ic_file.xml is a valid vector drawable");

        String bridgeSrc = readRepoFile("android/java/ha/chi/neo/NativeHostBridge.java");
        check(bridgeSrc.contains("case \"ic_stop_solid\" -> R.drawable.ic_stop_solid;"),
            "NativeHostBridge maps ic_stop_solid");
        check(bridgeSrc.contains("case \"ic_file\" -> R.drawable.ic_file;"),
            "NativeHostBridge maps ic_file");

        int idStopSolid = NativeHostBridge.drawableId(null, "ic_stop_solid");
        int idFile = NativeHostBridge.drawableId(null, "ic_file");
        check(idStopSolid != 0 && idFile != 0,
            "ic_stop_solid, ic_file resolve to non-zero drawable IDs");
        check(idStopSolid != idFile,
            "ic_stop_solid, ic_file resolve to distinct drawable IDs");
    }

    private static void testMathPreviewDialogUsesUiTypefaceAndZeroAnim() throws IOException {
        String src = readRepoFile("android/java/ha/chi/neo/ui/web/MathPreviewDialog.java");
        check(src.contains("theme.uiBoldTypeface"),
            "MathPreviewDialog uses theme.uiBoldTypeface for UI chrome");
        check(!src.contains("theme.bodyBoldTypeface") && !src.contains("theme.bodyTypeface"),
            "MathPreviewDialog avoids reading bodyTypeface/bodyBoldTypeface");
        check(src.contains("ThemeDialogHelper.resolveNoAnimDialogTheme(")
                && src.contains("ThemeDialogHelper.showZeroAnim("),
            "MathPreviewDialog uses ThemeDialogHelper zero-anim dialog helpers");
    }

    private static String stripJavaComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        for (int i = 0; i < n; ) {
            char c = src.charAt(i);
            char d = i + 1 < n ? src.charAt(i + 1) : '\0';
            if (c == '/' && d == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && d == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) i++;
                i += 2;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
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
}
