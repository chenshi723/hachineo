package ha.chi.neo.ui.theme;

import java.util.Locale;

/**
 * 纯 JVM 强调色对比度调优器（精确对齐 gateway/web/theme.js，零 android.* 依赖）。
 */
public final class AccentAdjuster {
    private AccentAdjuster() {}

    public static String normalizeHex6(String hex) {
        if (hex == null) return "";
        String s = hex.trim();
        if (s.matches("#[0-9a-fA-F]{6}")) return s.toLowerCase(Locale.ROOT);
        if (s.matches("#[0-9a-fA-F]{8}")) return "#" + s.substring(3).toLowerCase(Locale.ROOT);
        return "";
    }

    /** 将 accentHex 沿离开 bgHex 亮度的方向微调至对比度 >= minContrast（最多 60 步 × 0.015）。 */
    public static String readableHex(String accentHex, String bgHex, double minContrast) {
        String norm = normalizeHex6(accentHex);
        if (norm.isEmpty()) return "";
        String bgNorm = normalizeHex6(bgHex);
        if (bgNorm.isEmpty()) return norm;
        int acc = ThemeTokens.parseHex(norm);
        int bg = ThemeTokens.parseHex(bgNorm);
        return ThemeTokens.toLowerHex(readableColor(acc, bg, minContrast));
    }

    public static int readableColor(int accentArgb, int bgArgb, double minContrast) {
        double[] hsl = rgbToHsl(accentArgb);
        double h = hsl[0];
        double s = hsl[1];
        double l = hsl[2];
        int out = accentArgb | 0xFF000000;
        double dir = relLum(bgArgb) > 0.4 ? -1.0 : 1.0;
        for (int i = 0; i < 60 && ThemeTokens.contrastRatio(out, bgArgb) < minContrast; i++) {
            l = Math.max(0.0, Math.min(1.0, l + dir * 0.015));
            out = hslToArgb(h, s, l);
        }
        return out;
    }

    public static int mixColor(int c1, int c2, double p) {
        double t = Math.max(0.0, Math.min(1.0, p));
        int r = (int) Math.round(((c1 >> 16) & 0xFF) * t + ((c2 >> 16) & 0xFF) * (1.0 - t));
        int g = (int) Math.round(((c1 >> 8) & 0xFF) * t + ((c2 >> 8) & 0xFF) * (1.0 - t));
        int b = (int) Math.round((c1 & 0xFF) * t + (c2 & 0xFF) * (1.0 - t));
        return 0xFF000000 | (clampByte(r) << 16) | (clampByte(g) << 8) | clampByte(b);
    }

    /** 为任意色块背景挑选更高对比度的前景墨色（纯白 vs 近黑）。 */
    public static int contrastInk(int bgArgb) {
        return ThemeTokens.contrastRatio(UiColorTokens.INK_WHITE, bgArgb)
                >= ThemeTokens.contrastRatio(UiColorTokens.INK_NEAR_BLACK, bgArgb)
            ? UiColorTokens.INK_WHITE : UiColorTokens.INK_NEAR_BLACK;
    }

    public static ThemeTokens applyCustomAccent(ThemeTokens base, String skin, boolean dark, String accentHex) {
        if (base == null) return null;
        String norm = normalizeHex6(accentHex);
        if (norm.isEmpty()) return base;
        if (ThemePrefs.SKIN_SHISE.equals(skin)) {
            return OklchMonet.shiseScheme(norm, dark, base.fontScale, base.useSerif);
        }
        int adj = readableColor(ThemeTokens.parseHex(norm), base.bg, 4.5);
        int on = contrastInk(adj);
        int soft = mixColor(adj, base.bg, relLum(base.bg) > 0.4 ? 0.12 : 0.20);
        int sel = ThemeTokens.withAlpha(adj, 0x44);

        return ThemeTokens.builder()
            .surfaces(base.bg, base.bg2, base.bg3, base.bg4, base.surface, base.surfaceAlt,
                base.userBubble, base.userBorder, base.border, base.borderSubtle, base.divider)
            .liftedBg(base.liftedBg)
            .textAccent(base.fg, base.fgSub, base.fg3Decor, base.fgMuted,
                adj, adj, on, soft,
                adj, on, soft, base.fg, soft, base.fg, sel)
            .blocks(base.inlineCodeBg, base.inlineCodeBorder, base.inlineCodeFg,
                base.codeBg, base.codeHeaderBg, base.codeBorder, base.codeLineNo,
                base.quoteBar, base.quoteBg, base.tableHeaderBg, base.tableStripeBg, base.tableBorder)
            .status(base.okColor, base.warnColor, base.errColor, base.ctxWarn, base.ctxErr,
                base.dotLive, base.dotWarn, base.dotIdle)
            .zyBlue(adj)
            .toolColor(base.toolColor)
            .syntax(base.hlKeyword, base.hlString, base.hlNumber, base.hlComment, base.hlTitle,
                base.hlType, base.hlAttr, base.hlMeta, base.hlAdd, base.hlDel)
            .geometry(base.fontScale, base.useSerif, base.cornerCardDp, base.cornerBubbleDp,
                base.cornerChipDp, base.borderCardDp, base.borderBubbleDp, base.hasHairline)
            .rules(SkinRules.forSkin(skin))
            .build();
    }

    private static double relLum(int argb) {
        return 0.2126 * srgbLin((argb >> 16) & 0xFF)
            + 0.7152 * srgbLin((argb >> 8) & 0xFF)
            + 0.0722 * srgbLin(argb & 0xFF);
    }

    private static double srgbLin(int c) {
        double v = c / 255.0;
        return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    private static double[] rgbToHsl(int argb) {
        double r = ((argb >> 16) & 0xFF) / 255.0;
        double g = ((argb >> 8) & 0xFF) / 255.0;
        double b = (argb & 0xFF) / 255.0;
        double mx = Math.max(r, Math.max(g, b));
        double mn = Math.min(r, Math.min(g, b));
        double l = (mx + mn) * 0.5;
        double d = mx - mn;
        if (d == 0.0) return new double[] { 0.0, 0.0, l };
        double s = l > 0.5 ? d / (2.0 - mx - mn) : d / (mx + mn);
        double h;
        if (mx == r) h = (g - b) / d + (g < b ? 6.0 : 0.0);
        else if (mx == g) h = (b - r) / d + 2.0;
        else h = (r - g) / d + 4.0;
        return new double[] { h / 6.0, s, l };
    }

    private static int hslToArgb(double h, double s, double l) {
        int r = clampByte((int) Math.round(hueChannel(0.0, h, s, l) * 255.0));
        int g = clampByte((int) Math.round(hueChannel(8.0, h, s, l) * 255.0));
        int b = clampByte((int) Math.round(hueChannel(4.0, h, s, l) * 255.0));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static double hueChannel(double n, double h, double s, double l) {
        double k = (n + h * 12.0) % 12.0;
        double a = s * Math.min(l, 1.0 - l);
        return l - a * Math.max(-1.0, Math.min(Math.min(k - 3.0, 9.0 - k), 1.0));
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
