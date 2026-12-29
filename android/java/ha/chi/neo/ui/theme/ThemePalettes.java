package ha.chi.neo.ui.theme;

/**
 * 纯 JVM 调色板表（WCAG AA 静态基准 + Web 4 套皮肤骨架，零 android.* 依赖）。
 */
public final class ThemePalettes {
    public static final String[] WEB_SKINS = { "shise", "qiusuo", "zhuyue", "sujian" };

    private static final ThemeTokens[] DEFAULT_CACHE = new ThemeTokens[8];

    private ThemePalettes() {}

    // 顺序：[bg, surface, codeBg, fgMuted, codeLineNo] × (MONET/MINIMAL × 浅/暗)
    private static final String[][] WCAG_HEX = {
        { "#F1F5F8", "#FAFCFE", "#EAF0F6", "#546576", "#5C6D7E" }, // MONET 浅
        { "#14191F", "#1C232B", "#182028", "#8295A8", "#8496A8" }, // MONET 暗
        { "#FAFAFB", "#FFFFFF", "#F4F5F7", "#5B626E", "#606773" }, // MINIMAL 浅
        { "#111214", "#191B1E", "#16181C", "#8790A0", "#828A98" }, // MINIMAL 暗
    };

    private static String[] hexRow(NativeTheme.Preset p, boolean dark) {
        int idx = (p == null ? NativeTheme.Preset.MONET : p).ordinal() * 2 + (dark ? 1 : 0);
        return WCAG_HEX[idx];
    }

    public static String bgHex(NativeTheme.Preset p, boolean dark) { return hexRow(p, dark)[0]; }
    public static String surfaceHex(NativeTheme.Preset p, boolean dark) { return hexRow(p, dark)[1]; }
    public static String codeBgHex(NativeTheme.Preset p, boolean dark) { return hexRow(p, dark)[2]; }
    public static String fgMutedHex(NativeTheme.Preset p, boolean dark) { return hexRow(p, dark)[3]; }
    public static String codeLineNoHex(NativeTheme.Preset p, boolean dark) { return hexRow(p, dark)[4]; }
    public static String hlCommentHex(boolean dark) { return dark ? "#87909F" : "#58606D"; }

    /** 纯 JVM WCAG 2.x 相对亮度对比度计算（委托 ThemeTokens.contrastRatio）。 */
    public static double contrastRatioHex(String fgHex, String bgHex) {
        return ThemeTokens.contrastRatio(ThemeTokens.parseHex(fgHex), ThemeTokens.parseHex(bgHex));
    }

    private static int h(String hex) { return ThemeTokens.parseHex(hex); }

    /** Web 4 套皮肤色板与几何令牌分发（精确对齐 style.css & theme.js）。 */
    public static ThemeTokens forWebSkin(String skin, String wallHex, boolean dark,
                                         float fontScale, boolean useSerif) {
        String s = skin == null ? "shise" : skin;
        if ("shise".equals(s)) {
            return OklchMonet.shiseScheme(wallHex, dark, fontScale, useSerif);
        }
        return switch (s) {
            case "qiusuo" -> buildSkin("qiusuo", dark, fontScale, useSerif,
                dark ? 0xFF151517 : 0xFFFFFFFF, dark ? 0xFF1B1B1C : 0xFFF9FAFB,
                dark ? 0xFF232324 : 0xFFF1F3F5, dark ? 0xFF2C2C2E : 0xFFEBEEF2,
                dark ? 0xFF2F3033 : 0xFFE5E7EB, dark ? 0xFFF9FAFB : 0xFF0F1115,
                dark ? 0xFFCFD3D6 : 0xFF61666B, 0xFF81858C,
                dark ? 0xFF8F949C : 0xFF676C73, dark ? 0xFF2C2C2E : 0xFFEDF3FE,
                dark ? 0xFF2C2C2E : 0xFFEDF3FE, dark ? 0xFF5686FE : 0xFF4176E6,
                0xFF3563D6, 0xFFFFFFFF, dark ? 0xFF1B1B1C : 0xFFF9FAFB,
                dark ? 0xFF283142 : 0xFFE4EDFD, dark ? 0xFFF9FAFB : 0xFF0F1115,
                dark ? 0xFF4868B2 : 0xFFB7C8FE, 0xFF2B80F7,
                dark ? 0xFF7AAAFF : 0xFF2563EB,
                dark ? 0xFF4ED17E : 0xFF16A34A, dark ? 0xFFF59E0B : 0xFFB45309,
                dark ? 0xFFF25A5A : 0xFFDC2626, dark ? 0xFFB9955F : 0xFFE5B467,
                dark ? 0xFFC46A78 : 0xFFE07B86, 12f, 20f, 12f, 0.5f, 0f, false);
            case "zhuyue" -> buildSkin("zhuyue", dark, fontScale, useSerif,
                dark ? 0xFF111111 : 0xFFFFFFFF, dark ? 0xFF1A1A1A : 0xFFF5F5F5,
                dark ? 0xFF1F1F1F : 0xFFF0F0F0, dark ? 0xFF292929 : 0xFFE8E8E8,
                dark ? 0xFF2B2B2B : 0xFFEEEEEE, dark ? 0xFFF2F2F2 : 0xFF141414,
                dark ? 0xFFBDBDBD : 0xFF5C5C5C, dark ? 0xFF7A7A7A : 0xFF888888,
                dark ? 0xFF8E8E8E : 0xFF666666, dark ? 0xFF292929 : 0xFFF5F5F5,
                dark ? 0xFF292929 : 0xFFF5F5F5, dark ? 0xFFF2F2F2 : 0xFF141414,
                dark ? 0xFFF2F2F2 : 0xFF141414, dark ? 0xFF111111 : 0xFFFFFFFF,
                dark ? 0xFF1A1A1A : 0xFFF7F7F7, dark ? 0xFF262626 : 0xFFEEEEEE,
                dark ? 0xFFF2F2F2 : 0xFF141414, dark ? 0xFF3A8EF6 : 0xFF2B80F7,
                dark ? 0xFF3A8EF6 : 0xFF2B80F7,
                dark ? 0xFF4A95F7 : 0xFF2B80F7,
                dark ? 0xFF3ECF7A : 0xFF16A34A, dark ? 0xFFF0A020 : 0xFFB45309,
                dark ? 0xFFF25A5A : 0xFFDC2626, dark ? 0xFFA8916B : 0xFFD9BD8C,
                dark ? 0xFFB5675F : 0xFFD98A80, 12f, 22f, 12f, 0f, 0f, false);
            case "sujian" -> buildSkin("sujian", dark, fontScale, useSerif,
                dark ? 0xFF1F1E1B : 0xFFF5F2EB, dark ? 0xFF262420 : 0xFFECE7DC,
                dark ? 0xFF2C2925 : 0xFFE4DDD0, dark ? 0xFF35312C : 0xFFDCD4C5,
                dark ? 0xFF38342E : 0xFFDDD5C5, dark ? 0xFFECE7DE : 0xFF1F1D1A,
                dark ? 0xFFBDB6AA : 0xFF544F46, dark ? 0xFF8C857A : 0xFF7D766A,
                dark ? 0xFF9C9488 : 0xFF60594E, dark ? 0xFF2E2B26 : 0xFFE8E1D3,
                dark ? 0xFF2E2B26 : 0xFFE8E1D3, dark ? 0xFFE08256 : 0xFFB54E2A,
                dark ? 0xFFE08256 : 0xFFB54E2A, dark ? 0xFF1B1612 : 0xFFFFFFFF,
                dark ? 0xFF1A1916 : 0xFFEFEAE0, dark ? 0xFF3A2E26 : 0xFFEDE0D5,
                dark ? 0xFFF0B68A : 0xFF8C3B1E, dark ? 0xFFE08256 : 0xFFB54E2A,
                dark ? 0xFFE08256 : 0xFFB54E2A, dark ? 0xFFE08256 : 0xFF9E4826,
                dark ? 0xFF56C884 : 0xFF1F7A4A, dark ? 0xFFEAB34B : 0xFFA86208,
                dark ? 0xFFF0756D : 0xFFC2352B, dark ? 0xFFB9955F : 0xFFE5B467,
                dark ? 0xFFC46A78 : 0xFFE07B86, 12f, 22f, 12f, 0f, 0f, false);
            default -> OklchMonet.shiseScheme(wallHex, dark, fontScale, useSerif);
        };
    }

    /** 默认皮肤静态令牌（零重复色表，供冷启动 UiPaletteCompat 与 SkinPageMetrics 共享唯一真相源）。 */
    public static ThemeTokens defaultSkinTokens(String skin, boolean dark) {
        String norm = ThemePrefs.normalizeSkin(skin);
        int slot = switch (norm) {
            case ThemePrefs.SKIN_QIUSUO -> 2;
            case ThemePrefs.SKIN_ZHUYUE -> 4;
            case ThemePrefs.SKIN_SUJIAN -> 6;
            default -> 0;
        } + (dark ? 1 : 0);
        ThemeTokens cached = DEFAULT_CACHE[slot];
        if (cached != null) return cached;
        ThemeTokens built = forWebSkin(norm, OklchMonet.DEFAULT_SEED, dark, 1.0f, false);
        DEFAULT_CACHE[slot] = built;
        return built;
    }

    /** 各皮肤默认强调色（与 forWebSkin / defaultSkinTokens 唯一真相源逐比特对齐）。 */
    public static int defaultAccent(String skin, boolean dark) {
        return defaultSkinTokens(skin, dark).accent;
    }

    /** 各皮肤默认柔和强调底色（供 SkinPageMetrics.accentDimColor 消费，避免跨文件重复硬编码）。 */
    public static int defaultAccentDim(String skin, boolean dark) {
        String norm = ThemePrefs.normalizeSkin(skin);
        return switch (norm) {
            case ThemePrefs.SKIN_QIUSUO -> defaultSkinTokens(norm, dark).quoteBar;
            case ThemePrefs.SKIN_ZHUYUE -> dark ? 0xFF5A5A5A : 0xFFCFCFCF;
            case ThemePrefs.SKIN_SUJIAN -> dark ? 0xFFA85A3F : 0xFFE0A68C;
            default -> defaultSkinTokens(norm, dark).accentSoft;
        };
    }

    /** 统一语法高亮 10 色表（ThemePalettes 与 OklchMonet 共用唯一定义）。 */
    static ThemeTokens.Builder applySyntax(ThemeTokens.Builder b, boolean dark) {
        return b.syntax(
            dark ? 0xFFC792EA : 0xFF7E22CE, dark ? 0xFFA3D977 : 0xFF1B7F3B,
            dark ? 0xFFF78C6C : 0xFFC2410C, h(hlCommentHex(dark)),
            dark ? 0xFF82AAFF : 0xFF1D4ED8, dark ? 0xFFFFCB6B : 0xFF9A5B00,
            dark ? 0xFF89DDFF : 0xFF0E7490, dark ? 0xFFF07178 : 0xFFBE123C,
            dark ? 0xFF73C991 : 0xFF15803D, dark ? 0xFFF28B82 : 0xFFB91C1C
        );
    }

    private static ThemeTokens buildSkin(String skin, boolean dark, float fontScale, boolean useSerif,
                                         int bg, int bg2, int bg3, int bg4, int line,
                                         int fg, int fgSub, int fg3Decor, int fgMuted,
                                         int userBg, int userLine, int accent, int accentBtn,
                                         int onAccent, int codeBg, int activeBg,
                                         int inlineCodeFg, int quoteBar, int zyBlue, int toolColor,
                                         int ok, int warn, int err, int ctxWarn, int ctxErr,
                                         float cCard, float cBubble, float cChip,
                                         float bCard, float bBubble, boolean hairline) {
        int liftedBg = dark ? bg3 : ("sujian".equals(skin) ? 0xFFFAF8F3 : 0xFFFFFFFF);
        return applySyntax(ThemeTokens.builder()
            .surfaces(bg, bg2, bg3, bg4, bg2, bg3, userBg, userLine, line, line, line)
            .liftedBg(liftedBg)
            .textAccent(fg, fgSub, fg3Decor, fgMuted, accent, accentBtn, onAccent, activeBg,
                accentBtn, onAccent, activeBg, fg, activeBg, fg, ThemeTokens.withAlpha(accent, 0x44))
            .blocks(bg3, line, inlineCodeFg, codeBg, bg2, line, fgMuted, quoteBar, bg2, bg2, bg, line)
            .status(ok, warn, err, ctxWarn, ctxErr, ok, warn, fgMuted)
            .zyBlue(zyBlue)
            .toolColor(toolColor), dark)
            .geometry(fontScale, useSerif, cCard, cBubble, cChip, bCard, bBubble, hairline)
            .rules(SkinRules.forSkin(skin))
            .build();
    }
}
