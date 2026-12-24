package ha.chi.neo.ui.theme;

/**
 * 纯 JVM Material You OKLCH 拾色引擎（精确移植 gateway/web/theme.js:154-192，零 android.* 依赖）。
 */
public final class OklchMonet {
    public static final String DEFAULT_SEED = "#4285f4";

    private OklchMonet() {}

    public static String normalizeSeed(String hex) {
        if (hex == null) return DEFAULT_SEED;
        String t = hex.trim();
        if (t.matches("#[0-9a-fA-F]{6}")) return t.toLowerCase(java.util.Locale.ROOT);
        if (t.matches("#[0-9a-fA-F]{8}")) return "#" + t.substring(3).toLowerCase(java.util.Locale.ROOT);
        return DEFAULT_SEED;
    }

    public static double[] rgbToOklch(String hex) {
        int argb = ThemeTokens.parseHex(normalizeSeed(hex));
        double r = lin(((argb >> 16) & 0xFF) / 255.0);
        double g = lin(((argb >> 8) & 0xFF) / 255.0);
        double b = lin((argb & 0xFF) / 255.0);
        double l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
        double m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
        double s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
        double a = 1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s;
        double bVal = 0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s;
        double L = 0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s;
        return new double[] { L, Math.hypot(a, bVal), Math.atan2(bVal, a) };
    }

    public static int fromOklch(double L, double C, double H) {
        for (double c = Math.max(0.0, C); ; c = Math.max(0.0, c - 0.004)) {
            double a = c * Math.cos(H);
            double bVal = c * Math.sin(H);
            double l = cube(L + 0.3963377774 * a + 0.2158037573 * bVal);
            double m = cube(L - 0.1055613458 * a - 0.0638541728 * bVal);
            double s = cube(L - 0.0894841775 * a - 1.291485548 * bVal);
            double r = 4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s;
            double g = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s;
            double b = -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s;
            if (c <= 0.0 || (inGamut(r) && inGamut(g) && inGamut(b))) {
                int ri = toByte(r);
                int gi = toByte(g);
                int bi = toByte(b);
                return 0xFF000000 | (ri << 16) | (gi << 8) | bi;
            }
        }
    }

    public static int tone(double H, double C, double t) {
        return fromOklch(0.12 + 0.88 * (t / 100.0), C, H);
    }

    private static int fixedTone(double deg, double C, double t) {
        return tone(deg * Math.PI / 180.0, C, t);
    }

    public static ThemeTokens shiseScheme(String wallHex, boolean dark, float fontScale, boolean useSerif) {
        double[] lch = rgbToOklch(wallHex);
        double C = lch[1];
        double H = lch[2];
        boolean gray = C < 0.02;
        double cP = gray ? 0.012 : Math.max(C, 0.11);
        double cPc = gray ? 0.010 : Math.min(Math.max(C, 0.045), 0.075);
        double cS = gray ? 0.008 : 0.04;
        double cN = gray ? 0.004 : 0.011;
        double cNv = gray ? 0.008 : 0.02;

        int bg = tone(H, cN, dark ? 4 : 99);
        int bg2 = tone(H, cN, dark ? 8 : 96);
        int bg3 = tone(H, cN, dark ? 11 : 94);
        int bg4 = tone(H, cN, dark ? 15 : 91);
        int fg = tone(H, cN, dark ? 92 : 10);
        int fgSub = tone(H, cNv, dark ? 80 : 30);
        int fg3Decor = tone(H, cNv, dark ? 62 : 48);
        int fgMuted = tone(H, cNv, dark ? 65 : 44);
        int border = tone(H, cNv, dark ? 26 : 88);
        int ov = tone(H, cNv, dark ? 28 : 80);

        int accent = tone(H, cP, dark ? 78 : 42);
        int onAccent = dark ? tone(H, cP, 18) : 0xFFFFFFFF;
        int pc = tone(H, cPc, dark ? 26 : 92);
        int onPc = tone(H, cP, dark ? 92 : 12);
        int sc = tone(H, cS, dark ? 26 : 92);
        int onSc = tone(H, cS, dark ? 92 : 12);
        int dim = tone(H, cP, dark ? 42 : 78);

        int okColor = fixedTone(145, 0.11, dark ? 80 : 40);
        int warnColor = fixedTone(80, 0.11, dark ? 80 : 45);
        int errColor = fixedTone(28, 0.17, dark ? 80 : 40);
        int ctxWarn = fixedTone(80, 0.11, dark ? 80 : 72);
        int ctxErr = fixedTone(28, 0.17, dark ? 80 : 68);

        int hlComment = ThemeTokens.parseHex(ThemePalettes.hlCommentHex(dark));
        int inlineFg = dark ? 0xFFF0B984 : 0xFF9B3D1F;

        return ThemeTokens.builder()
            .surfaces(bg, bg2, bg3, bg4, bg2, bg3, pc, pc, border, ov, border)
            .textAccent(fg, fgSub, fg3Decor, fgMuted, accent, accent, onAccent, sc,
                pc, onPc, sc, onSc, sc, onSc, ThemeTokens.withAlpha(accent, 0x44))
            .blocks(bg3, ov, inlineFg, bg3, bg2, ov, fgMuted, dim, bg2, bg2, bg, ov)
            .status(okColor, warnColor, errColor, ctxWarn, ctxErr, okColor, warnColor, fgMuted)
            .syntax(
                dark ? 0xFFC792EA : 0xFF7E22CE,
                dark ? 0xFFA3D977 : 0xFF1B7F3B,
                dark ? 0xFFF78C6C : 0xFFC2410C,
                hlComment,
                dark ? 0xFF82AAFF : 0xFF1D4ED8,
                dark ? 0xFFFFCB6B : 0xFF9A5B00,
                dark ? 0xFF89DDFF : 0xFF0E7490,
                dark ? 0xFFF07178 : 0xFFBE123C,
                dark ? 0xFF73C991 : 0xFF15803D,
                dark ? 0xFFF28B82 : 0xFFB91C1C
            )
            .geometry(fontScale, useSerif, 16f, 20f, 16f, 0f, 0f, false)
            .rules(SkinRules.forSkin(ThemePrefs.SKIN_SHISE))
            .build();
    }

    public static String pal8CommaString(ThemeTokens t) {
        return String.join(",",
            ThemeTokens.toLowerHex(t.bg),
            ThemeTokens.toLowerHex(t.bg2),
            ThemeTokens.toLowerHex(t.bg4),
            ThemeTokens.toLowerHex(t.borderSubtle),
            ThemeTokens.toLowerHex(t.fg),
            ThemeTokens.toLowerHex(t.fgSub),
            ThemeTokens.toLowerHex(t.fg3Decor),
            ThemeTokens.toLowerHex(t.accent));
    }

    public static String pal8CommaString(String wallHex, boolean dark) {
        return pal8CommaString(shiseScheme(wallHex, dark, 1.0f, false));
    }

    private static double lin(double c) {
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static double gam(double c) {
        return c <= 0.0031308 ? 12.92 * c : 1.055 * Math.pow(c, 1.0 / 2.4) - 0.055;
    }

    private static double cube(double v) {
        return v * v * v;
    }

    private static boolean inGamut(double v) {
        return v >= -0.001 && v <= 1.001;
    }

    private static int toByte(double v) {
        double clamped = Math.min(1.0, Math.max(0.0, v));
        long b = Math.round(gam(clamped) * 255.0);
        return (int) Math.min(255L, Math.max(0L, b));
    }
}
