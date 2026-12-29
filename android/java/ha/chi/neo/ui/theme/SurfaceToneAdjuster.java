package ha.chi.neo.ui.theme;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 纯 JVM 底色明暗、冷暖与侧栏层级微调引擎（支持全 4 套皮肤 × 深浅独立存储，保持 WCAG AA 对比度）。
 */
public final class SurfaceToneAdjuster {
    public static final String KEY_LIGHT_LIGHT = "bg_light_l";
    public static final String KEY_LIGHT_DARK = "bg_light_d";
    public static final String KEY_WARM_LIGHT = "bg_warm_l";
    public static final String KEY_WARM_DARK = "bg_warm_d";
    public static final String KEY_LAYER = "bg_layer";

    public static final int MIN_LIGHT_STEPS = -12; // -6.0%（步进 0.5%）
    public static final int MAX_LIGHT_STEPS = 10;  // +5.0%
    public static final int LIGHT_SEEK_MAX = MAX_LIGHT_STEPS - MIN_LIGHT_STEPS; // 22

    public static final int MIN_WARM = -10;
    public static final int MAX_WARM = 10;
    public static final int WARM_SEEK_MAX = MAX_WARM - MIN_WARM; // 20

    public static final String LAYER_DARKER = "darker";
    public static final String LAYER_FLAT = "flat";
    public static final String LAYER_RECESSED = "recessed";

    public static final ToneConfig DEFAULT = new ToneConfig(0, 0, LAYER_DARKER);

    public record ToneConfig(int lightSteps, int warm, String layer) {
        public ToneConfig {
            lightSteps = clampLightSteps(lightSteps);
            warm = clampWarm(warm);
            layer = normalizeLayer(layer);
        }

        public float lightPct() { return lightSteps * 0.5f; }
        public boolean isDefault() { return lightSteps == 0 && warm == 0 && LAYER_DARKER.equals(layer); }
        public String cachePart() { return lightSteps + "," + warm + "," + layer; }
    }

    private SurfaceToneAdjuster() {}

    public static int clampLightSteps(int steps) {
        return Math.max(MIN_LIGHT_STEPS, Math.min(MAX_LIGHT_STEPS, steps));
    }

    public static int clampWarm(int warm) {
        return Math.max(MIN_WARM, Math.min(MAX_WARM, warm));
    }

    public static String normalizeLayer(String raw) {
        if (LAYER_FLAT.equals(raw) || LAYER_RECESSED.equals(raw)) return raw;
        return LAYER_DARKER;
    }

    public static int lightStepsToProgress(int steps) {
        return clampLightSteps(steps) - MIN_LIGHT_STEPS;
    }

    public static int progressToLightSteps(int progress) {
        return clampLightSteps(progress + MIN_LIGHT_STEPS);
    }

    public static int warmToProgress(int warm) {
        return clampWarm(warm) - MIN_WARM;
    }

    public static int progressToWarm(int progress) {
        return clampWarm(progress + MIN_WARM);
    }

    public static String formatLightLabel(int steps) {
        int s = clampLightSteps(steps);
        if (s == 0) return "0%";
        String sign = s > 0 ? "+" : "-";
        int abs = Math.abs(s);
        if ((abs & 1) == 0) return sign + (abs / 2) + "%";
        return sign + (abs / 2) + ".5%";
    }

    public static String formatWarmLabel(int warm) {
        int w = clampWarm(warm);
        if (w == 0) return NativeHostBridge.t("原色温");
        if (w > 0) return NativeHostBridge.f("偏暖 +{0}", w);
        return NativeHostBridge.f("偏冷 {0}", w);
    }

    public static ToneConfig read(Context ctx, boolean dark) {
        return ctx == null ? DEFAULT : readFrom(NativeHostBridge.readUiPrefs(ctx), dark);
    }

    public static ToneConfig readFrom(Map<String, String> m, boolean dark) {
        if (m == null || m.isEmpty()) return DEFAULT;
        int lSteps = parseIntOrZero(m.get(dark ? KEY_LIGHT_DARK : KEY_LIGHT_LIGHT));
        int warm = parseIntOrZero(m.get(dark ? KEY_WARM_DARK : KEY_WARM_LIGHT));
        String layer = normalizeLayer(m.get(KEY_LAYER));
        if (lSteps == 0 && warm == 0 && LAYER_DARKER.equals(layer)) return DEFAULT;
        return new ToneConfig(lSteps, warm, layer);
    }

    public static void saveLightSteps(Context ctx, boolean dark, int steps) {
        if (ctx == null) return;
        NativeHostBridge.writeUiPref(ctx, dark ? KEY_LIGHT_DARK : KEY_LIGHT_LIGHT,
            String.valueOf(clampLightSteps(steps)));
    }

    public static void saveWarm(Context ctx, boolean dark, int warm) {
        if (ctx == null) return;
        NativeHostBridge.writeUiPref(ctx, dark ? KEY_WARM_DARK : KEY_WARM_LIGHT,
            String.valueOf(clampWarm(warm)));
    }

    public static void saveLayer(Context ctx, String layer) {
        if (ctx == null) return;
        NativeHostBridge.writeUiPref(ctx, KEY_LAYER, normalizeLayer(layer));
    }

    public static void resetMode(Context ctx, boolean dark) {
        if (ctx == null) return;
        NativeHostBridge.writeUiPref(ctx, dark ? KEY_LIGHT_DARK : KEY_LIGHT_LIGHT, "0");
        NativeHostBridge.writeUiPref(ctx, dark ? KEY_WARM_DARK : KEY_WARM_LIGHT, "0");
        NativeHostBridge.writeUiPref(ctx, KEY_LAYER, LAYER_DARKER);
    }

    /** 纯 JVM 映射落盘状态（供冷暖启动对拍单测使用）。 */
    public static Map<String, String> withTone(Map<String, String> prev, boolean dark, ToneConfig cfg) {
        LinkedHashMap<String, String> next = new LinkedHashMap<>();
        if (prev != null) next.putAll(prev);
        ToneConfig c = cfg == null ? DEFAULT : cfg;
        next.put(dark ? KEY_LIGHT_DARK : KEY_LIGHT_LIGHT, String.valueOf(c.lightSteps()));
        next.put(dark ? KEY_WARM_DARK : KEY_WARM_LIGHT, String.valueOf(c.warm()));
        next.put(KEY_LAYER, c.layer());
        return Collections.unmodifiableMap(next);
    }

    /** 按百分比明暗与冷暖步进微调 ARGB 表面色（保留 alpha）。 */
    public static int adjustArgb(int argb, float lightPct, float warmSteps) {
        if (lightPct == 0f && warmSteps == 0f) return argb;
        int a = (argb >>> 24) & 0xFF;
        float dL = lightPct * 2.55f;
        int r = clampByte(Math.round(((argb >> 16) & 0xFF) + dL + warmSteps * 0.95f));
        int g = clampByte(Math.round(((argb >> 8) & 0xFF) + dL + warmSteps * 0.25f));
        int b = clampByte(Math.round((argb & 0xFF) + dL - warmSteps * 1.15f));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** 计算应用侧栏层级规则后的 [bg, bg2]。 */
    public static int[] resolveBgPair(int bg, int bg2, int liftedBg, boolean dark, String layer) {
        if (LAYER_FLAT.equals(layer)) {
            return new int[] { bg, bg };
        }
        if (LAYER_RECESSED.equals(layer)) {
            if (!dark) {
                return new int[] {
                    SkinRules.mixColors(bg, bg2, 0.45f),
                    SkinRules.mixColors(bg, liftedBg, 0.55f)
                };
            }
            return new int[] {
                adjustArgb(bg, -2.0f, 0f),
                adjustArgb(bg2, 1.8f, 0f)
            };
        }
        return new int[] { bg, bg2 };
    }

    /** 将底色微调应用到整套 ThemeTokens，自动守卫极值下的 WCAG AA (>=4.5:1) 可读性。 */
    public static ThemeTokens apply(ThemeTokens base, boolean dark, ToneConfig cfg) {
        if (base == null || cfg == null || cfg.isDefault()) return base;
        float l = cfg.lightPct();
        float w = cfg.warm();

        int sBg = adjustArgb(base.bg, l, w);
        int sBg2 = adjustArgb(base.bg2, l, w);
        int sBg3 = adjustArgb(base.bg3, l, w);
        int sBg4 = adjustArgb(base.bg4, l, w);
        int sLifted = adjustArgb(base.liftedBg, l, w);
        int sSurfaceAlt = adjustArgb(base.surfaceAlt, l, w);
        int sUserBubble = adjustArgb(base.userBubble, l, w * 0.8f);
        int sUserBorder = adjustArgb(base.userBorder, l, w * 0.7f);
        int sBorder = adjustArgb(base.border, l, w * 0.7f);
        int sBorderSubtle = adjustArgb(base.borderSubtle, l, w * 0.7f);
        int sDivider = adjustArgb(base.divider, l, w * 0.7f);

        int[] bgPair = resolveBgPair(sBg, sBg2, sLifted, dark, cfg.layer());
        int bg = bgPair[0];
        int bg2 = bgPair[1];
        int surface = bg2;

        int sInlineCodeBg = adjustArgb(base.inlineCodeBg, l, w);
        int sInlineCodeBorder = adjustArgb(base.inlineCodeBorder, l, w * 0.7f);
        int sCodeBg = adjustArgb(base.codeBg, l, w);
        int sCodeHeaderBg = adjustArgb(base.codeHeaderBg, l, w);
        int sCodeBorder = adjustArgb(base.codeBorder, l, w * 0.7f);
        int sQuoteBg = adjustArgb(base.quoteBg, l, w);
        int sTableHeaderBg = adjustArgb(base.tableHeaderBg, l, w);
        int sTableBorder = adjustArgb(base.tableBorder, l, w * 0.7f);

        int sAccentSoft = adjustArgb(base.accentSoft, l * 0.7f, w * 0.6f);
        int sNavActiveBg = adjustArgb(base.navActiveBg, l * 0.7f, w * 0.6f);
        int sSc = adjustArgb(base.sc, l * 0.7f, w * 0.6f);
        boolean shise = base.rules != null && base.rules.isSoftTonal();
        int sPc = shise ? sUserBubble : base.pc;

        int fgSub = ensureContrastMulti(base.fgSub, bg, bg2, bg);
        int fgMuted = ensureContrastMulti(base.fgMuted, bg, surface, sCodeBg);
        int codeLineNo = ensureContrast(base.codeLineNo, sCodeBg);
        int hlComment = ensureContrast(base.hlComment, sCodeBg);
        int accent = ensureContrast(base.accent, bg);
        int onPc = shise ? ensureContrast(base.onPc, sPc) : base.onPc;
        int onSc = ensureContrast(base.onSc, sSc);
        int navActiveFg = ensureContrast(base.navActiveFg, sNavActiveBg);
        int selectionBg = ThemeTokens.withAlpha(accent, 0x44);

        return ThemeTokens.builder()
            .surfaces(bg, bg2, sBg3, sBg4, surface, sSurfaceAlt,
                sUserBubble, sUserBorder, sBorder, sBorderSubtle, sDivider)
            .liftedBg(sLifted)
            .textAccent(base.fg, fgSub, base.fg3Decor, fgMuted,
                accent, base.accentBtn, base.onAccent, sAccentSoft,
                sPc, onPc, sSc, onSc, sNavActiveBg, navActiveFg, selectionBg)
            .blocks(sInlineCodeBg, sInlineCodeBorder, base.inlineCodeFg,
                sCodeBg, sCodeHeaderBg, sCodeBorder, codeLineNo,
                base.quoteBar, sQuoteBg, sTableHeaderBg, bg, sTableBorder)
            .status(base.okColor, base.warnColor, base.errColor, base.ctxWarn, base.ctxErr,
                base.dotLive, base.dotWarn, base.dotIdle)
            .zyBlue(base.zyBlue)
            .toolColor(base.toolColor)
            .syntax(base.hlKeyword, base.hlString, base.hlNumber, hlComment, base.hlTitle,
                base.hlType, base.hlAttr, base.hlMeta, base.hlAdd, base.hlDel)
            .geometry(base.fontScale, base.useSerif, base.cornerCardDp, base.cornerBubbleDp,
                base.cornerChipDp, base.borderCardDp, base.borderBubbleDp, base.hasHairline)
            .rules(base.rules)
            .build();
    }

    /** 与 apply() 逐比特一致的冷启动 8 槽调色（供 UiPaletteCompat 拾色 pal8 路径复用）。 */
    public static int adjustColdStartSlot(
        int idx, int baseBg, int baseBg2, int baseLiftedBg, int baseVal, boolean dark, ToneConfig cfg
    ) {
        if (cfg == null || cfg.isDefault()) return baseVal;
        float l = cfg.lightPct();
        float w = cfg.warm();
        int[] pair = resolveBgPair(
            adjustArgb(baseBg, l, w),
            adjustArgb(baseBg2, l, w),
            adjustArgb(baseLiftedBg, l, w),
            dark, cfg.layer());
        return switch (idx) {
            case 0 -> pair[0];
            case 1 -> pair[1];
            case 2 -> adjustArgb(baseVal, l, w);
            case 3 -> adjustArgb(baseVal, l, w * 0.7f);
            case 4, 6 -> baseVal;
            case 5 -> ensureContrastMulti(baseVal, pair[0], pair[1], pair[0]);
            default -> ensureContrast(baseVal, pair[0]);
        };
    }

    private static int ensureContrast(int fg, int bg) {
        if (ThemeTokens.contrastRatio(fg, bg) >= 4.5) return fg;
        return AccentAdjuster.readableColor(fg, bg, 4.5);
    }

    private static int ensureContrastMulti(int fg, int bg1, int bg2, int bg3) {
        int worst = bg1;
        double minR = ThemeTokens.contrastRatio(fg, bg1);
        double r2 = ThemeTokens.contrastRatio(fg, bg2);
        if (r2 < minR) { minR = r2; worst = bg2; }
        double r3 = ThemeTokens.contrastRatio(fg, bg3);
        if (r3 < minR) { minR = r3; worst = bg3; }
        if (minR >= 4.5) return fg;
        int fixed = AccentAdjuster.readableColor(fg, worst, 4.5);
        fixed = ensureContrast(fixed, bg1);
        fixed = ensureContrast(fixed, bg2);
        return ensureContrast(fixed, bg3);
    }

    private static int parseIntOrZero(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            /* 非法数值回退 0 */
            return 0;
        }
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
