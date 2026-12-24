package ha.chi.neo.ui.theme;

/**
 * 纯 JVM 皮肤扩展视觉令牌（错误盒、紫标、表格圆角与表头色、轻投影色，零 android.* 依赖）。
 */
public final class SkinVisuals {
    private static final double ERR_RAD = 28.0 * Math.PI / 180.0;
    private static final double PURP_RAD = 300.0 * Math.PI / 180.0;

    private SkinVisuals() {}

    public static int standaloneThinkTitleInk(SkinRules r, ThemeTokens t, boolean dark) {
        if (r != null && r.isMinimal()) {
            return dark ? 0xFF7D9ADF : 0xFF345EBA;
        }
        return t != null ? t.fgMuted : 0xFF81858C;
    }

    public static int standaloneThinkTitleInk(ThemeTokens t, boolean dark) {
        return standaloneThinkTitleInk(t != null ? t.rules : null, t, dark);
    }

    public static int errBgColor(SkinRules r, ThemeTokens t, boolean dark) {
        SkinRules sr = resolveRules(r, t);
        if (sr.isMinimal()) return dark ? 0xFF3C1F1B : 0xFFFDECEA;
        if (sr.isPaper()) return dark ? 0xFF311D1A : 0xFFFCEFEC;
        if (sr.isCrispMono()) return dark ? 0xFF3A1D1D : 0xFFFDECEA;
        return OklchMonet.tone(ERR_RAD, 0.17, dark ? 25.0 : 92.0);
    }

    public static int errBgColor(ThemeTokens t, boolean dark) {
        return errBgColor(null, t, dark);
    }

    public static int errLineColor(SkinRules r, ThemeTokens t, boolean dark) {
        SkinRules sr = resolveRules(r, t);
        if (sr.isMinimal()) return dark ? 0xFF6B2B25 : 0xFFF5C2BB;
        if (sr.isPaper()) return dark ? 0xFF6B3229 : 0xFFEFC0B6;
        if (sr.isCrispMono()) return dark ? 0xFF6B2B2B : 0xFFF5C2BB;
        return OklchMonet.tone(ERR_RAD, 0.17, dark ? 35.0 : 80.0);
    }

    public static int errLineColor(ThemeTokens t, boolean dark) {
        return errLineColor(null, t, dark);
    }

    public static int errFgColor(SkinRules r, ThemeTokens t, boolean dark) {
        SkinRules sr = resolveRules(r, t);
        if (sr.isMinimal()) return dark ? 0xFFF8A8A0 : 0xFFBA2723;
        if (sr.isPaper()) return dark ? 0xFFF3B1A6 : 0xFF9E2A1C;
        if (sr.isCrispMono()) return dark ? 0xFFF6A6A0 : 0xFFBA2723;
        return OklchMonet.tone(ERR_RAD, 0.17, dark ? 90.0 : 25.0);
    }

    public static int errFgColor(ThemeTokens t, boolean dark) {
        return errFgColor(null, t, dark);
    }

    public static int purpleColor(SkinRules r, ThemeTokens t, boolean dark) {
        SkinRules sr = resolveRules(r, t);
        if (sr.isMinimal() || sr.isPaper()) return dark ? 0xFFB49AE0 : 0xFF7650C0;
        if (sr.isCrispMono()) return dark ? 0xFFA78BFA : 0xFF7650C0;
        return OklchMonet.tone(PURP_RAD, 0.11, dark ? 80.0 : 40.0);
    }

    public static int purpleColor(ThemeTokens t, boolean dark) {
        return purpleColor(null, t, dark);
    }

    public static int sysBgColor(SkinRules r, ThemeTokens t, boolean dark) {
        SkinRules sr = resolveRules(r, t);
        if (sr.isMinimal()) return dark ? 0xFF1F222B : 0xFFF5F6FA;
        if (sr.isPaper()) return dark ? 0xFF25232A : 0xFFF8F5FB;
        if (sr.isCrispMono()) return dark ? 0xFF1A1A1A : 0xFFF5F5F5;
        return t != null ? t.bg2 : (dark ? 0xFF1E1E22 : 0xFFF4F5F8);
    }

    public static float tableCornerDp(SkinRules r) {
        return r != null && r.isSoftTonal() ? 12f : 0f;
    }

    public static boolean tableShowZebra() {
        return false;
    }

    public static int tableHeaderBgColor(ThemeTokens t) {
        return t != null ? t.bg3 : 0;
    }

    public static int tableCellFgColor(ThemeTokens t) {
        return t != null ? t.fgSub : 0;
    }

    public static int jumpBottomShadowColor(boolean dark) {
        return dark ? 0x55000000 : 0x40000000;
    }

    public static int cardShadowColor(SkinRules r, boolean dark) {
        if (dark) return 0x55000000;
        if (r == null || r.isMinimal()) return 0x180F1115;
        if (r.isPaper()) return 0x2429261F;
        if (r.isCrispMono()) return 0x14000000;
        return 0x26000000;
    }

    public static int cardShadowColor(boolean dark) {
        return dark ? 0x55000000 : 0x180F1115;
    }

    private static SkinRules resolveRules(SkinRules r, ThemeTokens t) {
        if (r != null) return r;
        if (t != null && t.rules != null) return t.rules;
        return SkinRules.forSkin(ThemePrefs.SKIN_SHISE);
    }
}
