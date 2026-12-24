package ha.chi.neo.ui.theme;

/**
 * 纯 JVM 调色板表（WCAG AA 静态基准 + Web 4 套皮肤骨架，零 android.* 依赖）。
 */
public final class ThemePalettes {
    public static final String[] WEB_SKINS = { "shise", "native", "qiusuo", "zhuyue" };

    private ThemePalettes() {}

    // 顺序：[bg, surface, codeBg, fgMuted, codeLineNo] × (PAPER/MONET/MINIMAL × 浅/暗)
    private static final String[][] WCAG_HEX = {
        { "#F6F2E9", "#FCF9F2", "#F2ECE0", "#655C4F", "#6B6256" }, // PAPER 浅
        { "#1A1917", "#23211E", "#1E1D1B", "#9A9184", "#91897C" }, // PAPER 暗
        { "#F1F5F8", "#FAFCFE", "#EAF0F6", "#546576", "#5C6D7E" }, // MONET 浅
        { "#14191F", "#1C232B", "#182028", "#8295A8", "#8496A8" }, // MONET 暗
        { "#FAFAFB", "#FFFFFF", "#F4F5F7", "#5B626E", "#606773" }, // MINIMAL 浅
        { "#111214", "#191B1E", "#16181C", "#8790A0", "#828A98" }, // MINIMAL 暗
    };

    private static String[] hexRow(NativeTheme.Preset p, boolean dark) {
        int idx = (p == null ? NativeTheme.Preset.PAPER : p).ordinal() * 2 + (dark ? 1 : 0);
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

    public static ThemeTokens forLegacyPreset(NativeTheme.Preset preset, boolean dark) {
        NativeTheme.Preset p = preset == null ? NativeTheme.Preset.PAPER : preset;
        int bg = h(bgHex(p, dark));
        int surface = h(surfaceHex(p, dark));
        int fgMuted = h(fgMutedHex(p, dark));
        int codeBg = h(codeBgHex(p, dark));
        int codeLineNo = h(codeLineNoHex(p, dark));

        int surfaceAlt, userBubble, userBorder, border, divider, fg, fgSub, accent, accentSoft, selectionBg;
        int inlineCodeBg, inlineCodeBorder, inlineCodeFg, codeHeaderBg, codeBorder;
        int quoteBar, quoteBg, tableHeaderBg, tableStripeBg, tableBorder;

        if (p == NativeTheme.Preset.PAPER) {
            surfaceAlt       = dark ? 0xFF2B2824 : 0xFFEFE9DC;
            userBubble       = dark ? 0xFF2A2F38 : 0xFFE8EFE8;
            userBorder       = dark ? 0xFF3B4250 : 0xFFD1DFD3;
            border           = dark ? 0xFF35312C : 0xFFE2DACB;
            divider          = dark ? 0xFF302C27 : 0xFFE5DEC9;
            fg               = dark ? 0xFFECE7DE : 0xFF24211D;
            fgSub            = dark ? 0xFFB3AA9C : 0xFF5D5549;
            accent           = dark ? 0xFF84B4FF : 0xFF2A62B8;
            accentSoft       = dark ? 0xFF243247 : 0xFFE4EEFA;
            selectionBg      = dark ? 0x445D89B8 : 0x442A62B8;
            inlineCodeBg     = dark ? 0xFF2E2B26 : 0xFFECE5D6;
            inlineCodeBorder = dark ? 0xFF3F3A33 : 0xFFDDD4C2;
            inlineCodeFg     = dark ? 0xFFF0B984 : 0xFF9B3D1F;
            codeHeaderBg     = dark ? 0xFF282622 : 0xFFE7DFCF;
            codeBorder       = dark ? 0xFF36332D : 0xFFDCD3C1;
            quoteBar         = dark ? 0xFF7B9AC7 : 0xFF8CA7C9;
            quoteBg          = dark ? 0xFF22201D : 0xFFF1EBD9;
            tableHeaderBg    = dark ? 0xFF2B2823 : 0xFFEAE2D1;
            tableStripeBg    = dark ? 0xFF201E1B : 0xFFF8F4EA;
            tableBorder      = dark ? 0xFF3A352E : 0xFFDCD2BE;
        } else if (p == NativeTheme.Preset.MONET) {
            surfaceAlt       = dark ? 0xFF242D37 : 0xFFE5EDF3;
            userBubble       = dark ? 0xFF213244 : 0xFFE0ECF8;
            userBorder       = dark ? 0xFF314962 : 0xFFC4DBEF;
            border           = dark ? 0xFF2B3541 : 0xFFD4DFE9;
            divider          = dark ? 0xFF26303B : 0xFFDCE6EE;
            fg               = dark ? 0xFFE8EEF5 : 0xFF1B242E;
            fgSub            = dark ? 0xFF9FB0C2 : 0xFF4E6073;
            accent           = dark ? 0xFF7EB6FF : 0xFF1D64B8;
            accentSoft       = dark ? 0xFF1E324A : 0xFFDCEAF9;
            selectionBg      = dark ? 0x447EB6FF : 0x441D64B8;
            inlineCodeBg     = dark ? 0xFF242E39 : 0xFFE3ECF4;
            inlineCodeBorder = dark ? 0xFF334150 : 0xFFCDDCE9;
            inlineCodeFg     = dark ? 0xFFE7A97C : 0xFF8C3B2A;
            codeHeaderBg     = dark ? 0xFF202A34 : 0xFFDDE7F0;
            codeBorder       = dark ? 0xFF2D3A47 : 0xFFCCD9E5;
            quoteBar         = dark ? 0xFF6B9FD4 : 0xFF6698CC;
            quoteBg          = dark ? 0xFF1A222A : 0xFFE8F0F6;
            tableHeaderBg    = dark ? 0xFF212B35 : 0xFFDFE9F2;
            tableStripeBg    = dark ? 0xFF182028 : 0xFFF4F8FB;
            tableBorder      = dark ? 0xFF303D4B : 0xFFCBD8E4;
        } else {
            surfaceAlt       = dark ? 0xFF22252A : 0xFFF1F3F5;
            userBubble       = dark ? 0xFF202938 : 0xFFEBF2FE;
            userBorder       = dark ? 0xFF303D52 : 0xFFCFDFF9;
            border           = dark ? 0xFF2A2D34 : 0xFFE4E7EC;
            divider          = dark ? 0xFF25282E : 0xFFEAECF0;
            fg               = dark ? 0xFFF0F2F5 : 0xFF181A1F;
            fgSub            = dark ? 0xFFA2AAB8 : 0xFF535B68;
            accent           = dark ? 0xFF7AA2F7 : 0xFF2563EB;
            accentSoft       = dark ? 0xFF1E2A42 : 0xFFE7EEFD;
            selectionBg      = dark ? 0x447AA2F7 : 0x442563EB;
            inlineCodeBg     = dark ? 0xFF252830 : 0xFFEEF0F4;
            inlineCodeBorder = dark ? 0xFF353944 : 0xFFDCE0E7;
            inlineCodeFg     = dark ? 0xFFF2A679 : 0xFFB03A2E;
            codeHeaderBg     = dark ? 0xFF1E2127 : 0xFFEAECEF;
            codeBorder       = dark ? 0xFF2C3038 : 0xFFDCE0E6;
            quoteBar         = dark ? 0xFF6A768C : 0xFF9AA4B5;
            quoteBg          = dark ? 0xFF181A1E : 0xFFF4F5F8;
            tableHeaderBg    = dark ? 0xFF1F2228 : 0xFFECEFF3;
            tableStripeBg    = dark ? 0xFF15171A : 0xFFF8F9FB;
            tableBorder      = dark ? 0xFF2E323A : 0xFFDDE1E7;
        }

        int ok = dark ? 0xFF73C991 : 0xFF1D7A46;
        int warn = dark ? 0xFFE5B567 : 0xFFB26B00;
        int err = dark ? 0xFFF28B82 : 0xFFC62828;

        String compatSkin = switch (p) {
            case PAPER -> "native";
            case MONET -> "shise";
            case MINIMAL -> "qiusuo";
        };
        return ThemeTokens.builder()
            .surfaces(bg, surface, surfaceAlt, surfaceAlt, surface, surfaceAlt,
                userBubble, userBorder, border, border, divider)
            .textAccent(fg, fgSub, fgMuted, fgMuted, accent, accent, 0xFFFFFFFF, accentSoft,
                userBubble, fg, accentSoft, fg, accentSoft, accent, selectionBg)
            .blocks(inlineCodeBg, inlineCodeBorder, inlineCodeFg, codeBg, codeHeaderBg, codeBorder,
                codeLineNo, quoteBar, quoteBg, tableHeaderBg, tableStripeBg, tableBorder)
            .status(ok, warn, err, warn, err, ok, warn, fgMuted)
            .syntax(
                dark ? 0xFFC792EA : 0xFF7E22CE, dark ? 0xFFA3D977 : 0xFF1B7F3B,
                dark ? 0xFFF78C6C : 0xFFC2410C, h(hlCommentHex(dark)),
                dark ? 0xFF82AAFF : 0xFF1D4ED8, dark ? 0xFFFFCB6B : 0xFF9A5B00,
                dark ? 0xFF89DDFF : 0xFF0E7490, dark ? 0xFFF07178 : 0xFFBE123C,
                dark ? 0xFF73C991 : 0xFF15803D, dark ? 0xFFF28B82 : 0xFFB91C1C
            )
            .geometry(1.0f, false, 10f, 12f, 9f, 1f, 1f, true)
            .rules(SkinRules.forSkin(compatSkin))
            .build();
    }

    /** Web 4 套皮肤色板与几何令牌分发（精确对齐 style.css & theme.js）。 */
    public static ThemeTokens forWebSkin(String skin, String wallHex, boolean dark,
                                         float fontScale, boolean useSerif) {
        String s = skin == null ? "shise" : skin;
        if ("shise".equals(s)) {
            return OklchMonet.shiseScheme(wallHex, dark, fontScale, useSerif);
        }
        return switch (s) {
            case "native" -> buildSkin("native", dark, fontScale, useSerif,
                dark ? 0xFF1F1E1D : 0xFFFAF9F5, dark ? 0xFF262624 : 0xFFF3F1EA,
                dark ? 0xFF2F2E2B : 0xFFEBE8DF, dark ? 0xFF383732 : 0xFFE3DFD4,
                dark ? 0xFF3A3935 : 0xFFE0DCD0, dark ? 0xFFECE9E1 : 0xFF29261F,
                dark ? 0xFFAAA59B : 0xFF5D594F, dark ? 0xFF7F7A70 : 0xFF8B867A,
                dark ? 0xFF938E83 : 0xFF6B665C, dark ? 0xFF2F2E2B : 0xFFEFECE4,
                dark ? 0xFF2F2E2B : 0xFFEFECE4, dark ? 0xFFD97757 : 0xFFC96442,
                0xFFB4553A, 0xFFFFFFFF, dark ? 0xFF191817 : 0xFFF3F1EA,
                dark ? 0xFF2C221D : 0xFFF8EBE4, dark ? 0xFFF0B984 : 0xFF9B3D1F,
                dark ? 0xFF7B9AC7 : 0xFF8CA7C9, 0xFF2B80F7,
                dark ? 0xFF8FB0D4 : 0xFF2F6AA8,
                dark ? 0xFF7FB069 : 0xFF3D7A2A, dark ? 0xFFD6A24A : 0xFF9A6A00,
                dark ? 0xFFE5675A : 0xFFC0392B, dark ? 0xFFC98F4E : 0xFFDBA15C,
                dark ? 0xFFC95F4A : 0xFFCF6A4C, 12f, 18f, 10f, 0.5f, 0f, true);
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
            default -> OklchMonet.shiseScheme(wallHex, dark, fontScale, useSerif);
        };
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
        return ThemeTokens.builder()
            .surfaces(bg, bg2, bg3, bg4, bg2, bg3, userBg, userLine, line, line, line)
            .textAccent(fg, fgSub, fg3Decor, fgMuted, accent, accentBtn, onAccent, activeBg,
                accentBtn, onAccent, activeBg, fg, activeBg, fg, ThemeTokens.withAlpha(accent, 0x44))
            .blocks(bg3, line, inlineCodeFg, codeBg, bg2, line, fgMuted, quoteBar, bg2, bg2, bg, line)
            .status(ok, warn, err, ctxWarn, ctxErr, ok, warn, fgMuted)
            .zyBlue(zyBlue)
            .toolColor(toolColor)
            .syntax(
                dark ? 0xFFC792EA : 0xFF7E22CE, dark ? 0xFFA3D977 : 0xFF1B7F3B,
                dark ? 0xFFF78C6C : 0xFFC2410C, h(hlCommentHex(dark)),
                dark ? 0xFF82AAFF : 0xFF1D4ED8, dark ? 0xFFFFCB6B : 0xFF9A5B00,
                dark ? 0xFF89DDFF : 0xFF0E7490, dark ? 0xFFF07178 : 0xFFBE123C,
                dark ? 0xFF73C991 : 0xFF15803D, dark ? 0xFFF28B82 : 0xFFB91C1C
            )
            .geometry(fontScale, useSerif, cCard, cBubble, cChip, bCard, bBubble, hairline)
            .rules(SkinRules.forSkin(skin))
            .build();
    }
}
