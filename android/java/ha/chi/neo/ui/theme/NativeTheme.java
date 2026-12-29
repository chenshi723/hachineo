package ha.chi.neo.ui.theme;

import android.content.Context;
import android.graphics.Typeface;
import android.util.DisplayMetrics;

import ha.chi.neo.NativeHostBridge;

/**
 * 4 套 Web 同步外观（拾色/求索/逐月/素笺）+ 兼容 Preset 令牌与字体缓存门面。
 */
public final class NativeTheme {
    public static final float UI_SIZE_ADJUST = 0.93f;
    public static final float SERIF_SIZE_ADJUST = 0.96f;
    private static volatile String lastResolvedKey = "";
    private static volatile NativeTheme lastResolvedTheme;

    public enum Preset { MONET, MINIMAL }

    public final ThemeTokens tokens;
    public final Preset preset;
    public final boolean dark;
    public final float density;
    public final float scaledDensity;
    public final String skin;
    public final String mode;
    public final String readfont;
    public final String fs;
    public final float fontScale;
    public final boolean useSerif;
    public final float lineSpacingMultiplier;
    public final float bodySp;
    private final boolean webSkin;

    // 表面与层级 / 文字与强调
    public final int bg, surface, surfaceAlt, userBubble, userBorder, border, divider;
    public final int fg, fgSub, fgMuted, accent, accentSoft, selectionBg;

    // 行内代码 / 代码块 / 引用 / 表格
    public final int inlineCodeBg, inlineCodeBorder, inlineCodeFg;
    public final int codeBg, codeHeaderBg, codeBorder, codeLineNo;
    public final int quoteBar, quoteBg, tableHeaderBg, tableStripeBg, tableBorder;

    // 状态色与语法高亮调色板（对齐 hljs token 类别）
    public final int okColor, warnColor, errColor;
    public final int hlKeyword, hlString, hlNumber, hlComment, hlTitle, hlType, hlAttr, hlMeta, hlAdd, hlDel;

    public final Typeface uiTypeface;
    public final Typeface uiBoldTypeface;
    public final Typeface readTypeface;
    public final Typeface readBoldTypeface;
    public final Typeface bodyTypeface;
    public final Typeface bodyBoldTypeface;
    public final Typeface monoTypeface;

    private NativeTheme(Context ctx, Preset preset, boolean dark,
                        float density, float scaledDensity, ThemeTokens tokens,
                        String skin, String mode, String readfont, String fs, boolean webSkin) {
        this.tokens = tokens;
        this.preset = preset;
        this.dark = dark;
        this.density = density;
        this.scaledDensity = scaledDensity;
        this.skin = skin;
        this.mode = mode;
        this.readfont = readfont;
        this.fs = fs;
        this.fontScale = tokens.fontScale;
        this.useSerif = tokens.useSerif;
        this.lineSpacingMultiplier = NativeFontLoader.LINE_SPACING_MULTIPLIER;
        this.bodySp = NativeFontLoader.bodySpForFs(fs);
        this.webSkin = webSkin;
        this.uiTypeface = NativeFontLoader.bodyTypeface(ctx, false);
        this.uiBoldTypeface = NativeFontLoader.bodyBoldTypeface(ctx, false);
        this.readTypeface = NativeFontLoader.bodyTypeface(ctx, tokens.useSerif);
        this.readBoldTypeface = NativeFontLoader.bodyBoldTypeface(ctx, tokens.useSerif);
        this.bodyTypeface = this.readTypeface;
        this.bodyBoldTypeface = this.readBoldTypeface;
        this.monoTypeface = NativeFontLoader.monoTypeface(ctx);

        this.bg = tokens.bg;
        this.surface = tokens.surface;
        this.surfaceAlt = tokens.surfaceAlt;
        this.userBubble = tokens.userBubble;
        this.userBorder = tokens.userBorder;
        this.border = tokens.border;
        this.divider = tokens.divider;

        this.fg = tokens.fg;
        this.fgSub = tokens.fgSub;
        this.fgMuted = tokens.fgMuted;
        this.accent = tokens.accent;
        this.accentSoft = tokens.accentSoft;
        this.selectionBg = tokens.selectionBg;

        this.inlineCodeBg = tokens.inlineCodeBg;
        this.inlineCodeBorder = tokens.inlineCodeBorder;
        this.inlineCodeFg = tokens.inlineCodeFg;
        this.codeBg = tokens.codeBg;
        this.codeHeaderBg = tokens.codeHeaderBg;
        this.codeBorder = tokens.codeBorder;
        this.codeLineNo = tokens.codeLineNo;
        this.quoteBar = tokens.quoteBar;
        this.quoteBg = tokens.quoteBg;
        this.tableHeaderBg = tokens.tableHeaderBg;
        this.tableStripeBg = tokens.tableStripeBg;
        this.tableBorder = tokens.tableBorder;

        this.okColor = tokens.okColor;
        this.warnColor = tokens.warnColor;
        this.errColor = tokens.errColor;

        this.hlKeyword = tokens.hlKeyword;
        this.hlString = tokens.hlString;
        this.hlNumber = tokens.hlNumber;
        this.hlComment = tokens.hlComment;
        this.hlTitle = tokens.hlTitle;
        this.hlType = tokens.hlType;
        this.hlAttr = tokens.hlAttr;
        this.hlMeta = tokens.hlMeta;
        this.hlAdd = tokens.hlAdd;
        this.hlDel = tokens.hlDel;
    }

    /** 纯 JVM 运行态主题令牌解析核心（与 UiPaletteCompat 共用 ThemePrefs 皮肤迁移、强调色优先级与底色微调）。 */
    public static ThemeTokens resolveTokens(
        java.util.Map<String, String> rawPrefs, ThemePrefs prefs, String wallHex,
        boolean dark, float scale, boolean serif
    ) {
        ThemePrefs p = prefs == null ? ThemePrefs.readFrom(rawPrefs) : prefs;
        String userAccent = ThemePrefs.readAccentOverride(rawPrefs, dark);
        ThemeTokens resolved;
        if (ThemePrefs.SKIN_SHISE.equals(p.skin)) {
            String seed = !userAccent.isEmpty() ? userAccent : wallHex;
            resolved = OklchMonet.shiseScheme(seed, dark, scale, serif);
        } else {
            ThemeTokens base = ThemePalettes.forWebSkin(p.skin, wallHex, dark, scale, serif);
            resolved = !userAccent.isEmpty()
                ? AccentAdjuster.applyCustomAccent(base, p.skin, dark, userAccent)
                : base;
        }
        return SurfaceToneAdjuster.apply(resolved, dark, SurfaceToneAdjuster.readFrom(rawPrefs, dark));
    }

    public static NativeTheme resolve(Context ctx, ThemePrefs prefs) {
        java.util.Map<String, String> raw = NativeHostBridge.readUiPrefs(ctx);
        ThemePrefs p = prefs == null ? ThemePrefs.readFrom(raw) : prefs;
        NativeFontLoader.setFontSlots(p.uifont, p.readfont);
        boolean dark = ThemePrefs.isModeDark(ctx, p.mode);
        String wallHex = NativeHostBridge.wallColor(ctx);
        float scale = ThemePrefs.fontScaleForKey(p.fs);
        boolean serif = ThemePrefs.useSerifForKey(p.readfont);
        String userAccentLight = ThemePrefs.readAccentOverride(raw, false);
        String userAccentDark = ThemePrefs.readAccentOverride(raw, true);
        SurfaceToneAdjuster.ToneConfig tone = SurfaceToneAdjuster.readFrom(raw, dark);
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        String cacheKey = resolveCacheKey(p, dark, wallHex, userAccentLight, userAccentDark,
            tone, dm.density, dm.scaledDensity, UserFontStore.generation(), NativeHostBridge.lang());
        NativeTheme cached = lastResolvedTheme;
        if (cached != null && cacheKey.equals(lastResolvedKey)) return cached;
        ThemeTokens t;
        if (ThemePrefs.SKIN_SHISE.equals(p.skin)) {
            ThemeTokens baseLight = OklchMonet.shiseScheme(!userAccentLight.isEmpty() ? userAccentLight : wallHex, false, scale, serif);
            ThemeTokens baseDark = OklchMonet.shiseScheme(!userAccentDark.isEmpty() ? userAccentDark : wallHex, true, scale, serif);
            ThemePrefs.syncShisePalettes(ctx,
                OklchMonet.pal8CommaString(baseLight), OklchMonet.pal8CommaString(baseDark));
            ThemePrefs.syncShiseAccentPrefs(ctx,
                ThemeTokens.toLowerHex(baseLight.accent), ThemeTokens.toLowerHex(baseDark.accent));
            t = SurfaceToneAdjuster.apply(dark ? baseDark : baseLight, dark, tone);
        } else {
            t = resolveTokens(raw, p, wallHex, dark, scale, serif);
        }
        Preset compat = switch (p.skin) {
            case ThemePrefs.SKIN_QIUSUO -> Preset.MINIMAL;
            default -> Preset.MONET;
        };
        NativeTheme built = new NativeTheme(ctx, compat, dark, dm.density, dm.scaledDensity,
            t, p.skin, p.mode, p.readfont, p.fs, true);
        lastResolvedKey = cacheKey;
        lastResolvedTheme = built;
        return built;
    }

    public static int resolveAlertDialogTheme(boolean dark) {
        return dark ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert;
    }

    public static String bgHex(Preset p, boolean dark) { return ThemePalettes.bgHex(p, dark); }
    public static String surfaceHex(Preset p, boolean dark) { return ThemePalettes.surfaceHex(p, dark); }
    public static String codeBgHex(Preset p, boolean dark) { return ThemePalettes.codeBgHex(p, dark); }
    public static String fgMutedHex(Preset p, boolean dark) { return ThemePalettes.fgMutedHex(p, dark); }
    public static String codeLineNoHex(Preset p, boolean dark) { return ThemePalettes.codeLineNoHex(p, dark); }
    public static String hlCommentHex(boolean dark) { return ThemePalettes.hlCommentHex(dark); }
    public static double contrastRatioHex(String fgHex, String bgHex) { return ThemePalettes.contrastRatioHex(fgHex, bgHex); }

    public static NativeTheme defaultTheme(Context ctx) {
        return resolve(ctx, ThemePrefs.read(ctx));
    }

    public static boolean isDevBuild() {
        return NativeHostBridge.withDevBridge();
    }

    static String resolveCacheKey(
        ThemePrefs p, boolean dark, String wallHex, String userAccentLight, String userAccentDark,
        SurfaceToneAdjuster.ToneConfig tone, float density, float scaledDensity, int fontGen, String lang
    ) {
        return p.skin + "|" + p.mode + "|" + dark + "|" + p.uifont + "|" + p.readfont + "|" + p.fs + "|"
            + wallHex + "|" + userAccentLight + "|" + userAccentDark + "|" + tone.cachePart() + "|"
            + density + "|" + scaledDensity + "|" + fontGen + "|" + (lang == null ? "" : lang);
    }

    public static String appEngine() { return NativeHostBridge.appEngine(); }
    public static boolean isCodex() { return NativeHostBridge.isCodex(); }
    public static String appLabel() { return NativeHostBridge.appLabel(); }
    public static String lang() { return NativeHostBridge.lang(); }

    public static String t(String zh) {
        return NativeHostBridge.t(zh);
    }

    public static String f(String zh, Object... args) {
        return NativeHostBridge.f(zh, args);
    }

    public int dp(float v) { return Math.round(v * density); }
    public float dpF(float v) { return v * density; }
    /** 对齐 Chromium BorderPainter：CSS 1px 边框按 floor(cssPx * density) 贴齐物理像素，防止 1.5x/2.5x/2.75x 向上取整显粗。 */
    public int borderPx(float cssPx) {
        return cssPx <= 0f ? 0 : Math.max(1, (int) Math.floor(cssPx * density));
    }
    public float uiSp(float cssPx) { return cssPx * UI_SIZE_ADJUST; }
    public float readSp(float cssPx) { return cssPx * (useSerif ? SERIF_SIZE_ADJUST : UI_SIZE_ADJUST); }
    public static float computeUiSp(float cssPx) { return cssPx * UI_SIZE_ADJUST; }
    public static float computeReadSp(float cssPx, boolean useSerif) {
        return cssPx * (useSerif ? SERIF_SIZE_ADJUST : UI_SIZE_ADJUST);
    }

    public int colorForToken(String cls) {
        if (cls == null || cls.isEmpty()) return fg;
        return switch (cls) {
            case "keyword", "literal" -> hlKeyword;
            case "string" -> hlString;
            case "number" -> hlNumber;
            case "comment" -> hlComment;
            case "title", "built_in" -> hlTitle;
            case "type" -> hlType;
            case "attr", "variable" -> hlAttr;
            case "meta" -> hlMeta;
            case "addition" -> hlAdd;
            case "deletion" -> hlDel;
            default -> fg;
        };
    }

    public String presetLabel() {
        return NativeHostBridge.t(tokens.rules.displayNameKey()) + " · " + NativeHostBridge.t(dark ? "深色" : "浅色");
    }
}
