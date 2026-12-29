package ha.chi.neo.ui.theme;

/**
 * 纯 JVM 皮肤结构与视觉规则令牌表（零 android.* 依赖，统一 4 套皮肤 × 深浅 2 模式行为）。
 */
public final class SkinRules {
    public record ComposerPillStyle(
        int bgColor, int strokeColor, float strokeDp, float cornerDp,
        int minHeightDp, int containerPadVDp, int inputPadVDp, float elevationDp, int shadowColor,
        int sendBtnSizeDp, int sendIconPadDp, int plusBtnBottomDp, int interjectBtnBottomDp
    ) {}

    public record DrawerStyle(
        int newChatPadHDp, int newChatPadVDp, float newChatCornerDp, float newChatStrokeDp,
        float newChatElevationDp, float searchStrokeDp, float sessionActiveCornerDp, float navActiveCornerDp
    ) {}

    private static final SkinRules SHISE = new SkinRules("shise");
    private static final SkinRules QIUSUO = new SkinRules("qiusuo");
    private static final SkinRules ZHUYUE = new SkinRules("zhuyue");
    private static final SkinRules SUJIAN = new SkinRules("sujian");

    private final String skin;
    private final DrawerStyle drawer;

    private SkinRules(String skin) {
        this.skin = skin;
        boolean shise = "shise".equals(skin);
        this.drawer = new DrawerStyle(
            shise ? 16 : 12,
            shise ? 13 : 9,
            shise ? 16f : 12f,
            shise ? 0f : 1f,
            shise ? 2f : 0f,
            shise ? 0f : 1f,
            shise ? 999f : 9f,
            shise ? 999f : 10f
        );
    }

    public static SkinRules forSkin(String skin) {
        if (skin == null) return SHISE;
        return switch (skin) {
            case "qiusuo", "MINIMAL" -> QIUSUO;
            case "zhuyue" -> ZHUYUE;
            case "sujian" -> SUJIAN;
            default -> SHISE;
        };
    }

    public static boolean usesReadTypeface(boolean isUser, String variant) {
        return !isUser || "quote".equals(variant);
    }

    public String skin() { return skin; }
    public boolean isSoftTonal() { return this == SHISE; }
    public boolean isMinimal() { return this == QIUSUO; }
    public boolean isCrispMono() { return this == ZHUYUE; }
    public boolean isWarmPaper() { return this == SUJIAN; }
    public String displayNameKey() {
        if (isSoftTonal()) return "拾色";
        if (isMinimal()) return "求索";
        if (isCrispMono()) return "逐月";
        return "素笺";
    }

    public boolean usePlainTopbarBg() { return isMinimal(); }
    public int topbarBorderDp() { return (isSoftTonal() || isCrispMono() || isWarmPaper()) ? 0 : 1; }
    public boolean useSingleLayerPermStrip() { return isMinimal(); }
    public boolean hideDockedDrawerDivider() { return isSoftTonal(); }
    public int dockedDrawerDividerDp() { return isSoftTonal() ? 0 : 1; }
    public boolean hasDrawerRightRounding() { return isSoftTonal(); }
    public float drawerRightRoundingDp() { return isSoftTonal() ? 16f : 0f; }
    /** 手机/窄屏浮层抽屉外侧两角圆角（对齐 Web style.css：--g4 = 21dp；拾色 16dp）。 */
    public float overlayDrawerRightRoundingDp() { return isSoftTonal() ? 16f : 21f; }

    public float codeBlockCornerDp() { return isSoftTonal() ? 12f : 10f; }
    public float codeBlockStrokeDp() { return 0.5f; }
    public float toolCardCornerDp() { return isSoftTonal() ? 16f : 10f; }
    public float userBubbleTailCornerDp(float baseCornerDp) {
        return isSoftTonal() ? 6f : baseCornerDp;
    }
    public float inlineCodeCornerDp() { return isSoftTonal() ? 6f : 5f; }
    public float inlineCodeBorderDp() { return 0f; }

    public int cardOutlineColor(ThemeTokens t, int shiseAlpha) {
        return isSoftTonal() ? ThemeTokens.withAlpha(t.borderSubtle, shiseAlpha) : t.border;
    }

    public int toolCardOutlineColor(ThemeTokens t) { return cardOutlineColor(t, 0x73); }
    public int codeCardOutlineColor(ThemeTokens t) { return cardOutlineColor(t, 0x66); }

    public int panelBgColor(ThemeTokens t, boolean dark) {
        if (isSoftTonal()) return t.bg2;
        if (isWarmPaper()) return dark ? t.bg3 : t.liftedBg;
        if (dark) return isCrispMono() ? t.bg3 : t.bg2;
        return t.liftedBg;
    }

    public int pageBgColor(ThemeTokens t, boolean dark) {
        return ((isCrispMono() || isWarmPaper()) && !dark) ? t.bg2 : t.bg;
    }

    public int userBubbleTextColor(ThemeTokens t) { return isSoftTonal() ? t.onPc : t.fg; }

    public int listMarkerColor(ThemeTokens t, String variant, boolean isOrdered, boolean checked) {
        if (isCrispMono() && ("task".equals(variant) || isOrdered)) return t.zyBlue;
        if ("task".equals(variant) && checked) return t.okColor;
        return isMinimal() ? t.fg : t.accent;
    }

    public boolean blockquoteHasCard() { return !isMinimal(); }

    public int toolCardBorderColor(ThemeTokens t, boolean dark) {
        return (isMinimal() && !dark) ? t.bg4 : toolCardOutlineColor(t);
    }

    /** 卡片内浮起白/深层底色（供 Mermaid 节点/复制胶囊、工具浮起项共享，避免跨文件硬编码 0xFFFFFFFF）。 */
    public int elevatedCardBg(ThemeTokens t, boolean dark) {
        if (dark) return t.bg3;
        return (isCrispMono() || isMinimal()) ? t.liftedBg : t.bg;
    }

    /** 轻浮层主卡片底色（选字/引用与 Mermaid 全屏弹窗共享）。 */
    public int dialogCardBg(ThemeTokens t, boolean dark) {
        if (dark) return t.bg2;
        return (isCrispMono() || isMinimal()) ? t.liftedBg : t.bg;
    }

    /** 选项卡片未选中态底色（供提问/表单选择项共享）。 */
    public int optionTileBg(ThemeTokens t, boolean dark) {
        if (isCrispMono() || isMinimal()) return dark ? t.bg3 : t.liftedBg;
        return isWarmPaper() ? panelBgColor(t, dark) : t.bg;
    }

    /** 主强调色填充/前景/文字（逐月单色皮肤自动映射至 zyBlue 并按实测填充色动态选高对比墨色，其余跟随主题 accent）。 */
    public int emphasisFill(ThemeTokens t) { return isCrispMono() ? t.zyBlue : t.accentBtn; }
    public int onEmphasisFill(ThemeTokens t) { return isCrispMono() ? AccentAdjuster.contrastInk(t.zyBlue) : t.onAccent; }
    public int emphasisInk(ThemeTokens t) { return isCrispMono() ? t.zyBlue : t.accent; }

    /** 标题与加粗正文高对比墨色（深色纯白、浅色纯黑）。 */
    public int strongTextInk(boolean dark) {
        return dark ? UiColorTokens.INK_WHITE : UiColorTokens.INK_PURE_BLACK;
    }

    public static String toggleTriGlyph(boolean expanded) {
        return expanded ? "\u25BC" : "\u25B6";
    }

    public int runningStatusInk(ThemeTokens t) { return isMinimal() ? t.fg3Decor : t.warnColor; }

    public int standaloneThinkTitleInk(ThemeTokens t, boolean dark) {
        return SkinVisuals.standaloneThinkTitleInk(this, t, dark);
    }

    public int errBgColor(ThemeTokens t, boolean dark) { return SkinVisuals.errBgColor(this, t, dark); }
    public int errLineColor(ThemeTokens t, boolean dark) { return SkinVisuals.errLineColor(this, t, dark); }
    public int errFgColor(ThemeTokens t, boolean dark) { return SkinVisuals.errFgColor(this, t, dark); }
    public int purpleColor(ThemeTokens t, boolean dark) { return SkinVisuals.purpleColor(this, t, dark); }
    public float tableCornerDp() { return SkinVisuals.tableCornerDp(this); }
    public boolean tableShowZebra() { return SkinVisuals.tableShowZebra(); }
    public int tableHeaderBgColor(ThemeTokens t) { return SkinVisuals.tableHeaderBgColor(t); }
    public int tableCellFgColor(ThemeTokens t) { return SkinVisuals.tableCellFgColor(t); }
    public int jumpBottomShadowColor(boolean dark) { return SkinVisuals.jumpBottomShadowColor(dark); }
    public int cardShadowColor(boolean dark) { return SkinVisuals.cardShadowColor(this, dark); }

    public int contextBarFillStart(ThemeTokens t) { return isCrispMono() ? t.bg4 : t.accentBtn; }

    public int contextBarFillEnd(ThemeTokens t) {
        return isCrispMono() ? mixColors(t.accent, t.bg4, 0.30f) : t.accentBtn;
    }

    public int contextBarOnFill(ThemeTokens t) { return isCrispMono() ? t.fg : t.onAccent; }

    public ComposerPillStyle composerPillStyle(ThemeTokens t, boolean dark) {
        boolean shise = isSoftTonal();
        boolean qiusuo = isMinimal();
        boolean zhuyue = isCrispMono();
        boolean sujian = isWarmPaper();
        boolean qiusuoLight = qiusuo && !dark;
        int fill = shise ? t.bg4 : (dark ? t.bg2 : t.liftedBg);
        float cornerDp = (shise || zhuyue || sujian) ? 28f : (qiusuo ? 24f : 18f);
        float strokeDp = shise ? 0f : 1f;
        int strokeCol = shise ? 0 : (qiusuoLight ? ThemeTokens.withAlpha(t.fg, 0x0F) : t.border);
        int minH = shise ? 52 : 48;
        float elev = qiusuoLight ? 2f : 0f;
        int shadowCol = qiusuoLight ? SkinVisuals.cardShadowColor(this, false) : 0;
        return new ComposerPillStyle(
            fill, strokeCol, strokeDp, cornerDp, minH,
            6,
            shise ? 8 : 5,
            elev, shadowCol,
            shise ? 40 : 34, shise ? 10 : 8,
            shise ? 4 : 1, shise ? 3 : 0
        );
    }

    public DrawerStyle drawerStyle() { return drawer; }
    /** 侧栏顶部品牌双色后半段强调色：逐月极简黑白皮肤取 zyBlue，其余皮肤跟随当前主题 accent。 */
    public int brandAccentColor(ThemeTokens t) { return isCrispMono() ? t.zyBlue : t.accent; }
    /** 计算侧栏顶部品牌双色高亮区间 [start, end)：HachiNeo 高亮 Neo，Codnexture 高亮 nexture。 */
    public static int[] brandAccentSpanRange(String rawTitle) {
        if (rawTitle == null || rawTitle.isEmpty()) return new int[] { -1, -1 };
        String lower = rawTitle.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("hachineo")) return new int[] { 5, 8 };
        if (lower.startsWith("codnexture")) return new int[] { 3, 10 };
        return new int[] { -1, -1 };
    }
    public int newChatBgColor(ThemeTokens t) { return isSoftTonal() ? t.pc : t.bg; }
    public int newChatStrokeColor(ThemeTokens t) { return isSoftTonal() ? 0 : t.border; }
    public int newChatIconColor(ThemeTokens t) { return isSoftTonal() ? t.onPc : t.accent; }
    public int newChatTextColor(ThemeTokens t) { return isSoftTonal() ? t.onPc : t.fg; }

    public int sessionActiveFill(ThemeTokens t, boolean active) {
        if (!active) return 0;
        return isSoftTonal() ? t.sc : t.bg4;
    }

    public int sessionActiveTextColor(ThemeTokens t, boolean active) {
        return (active && isSoftTonal()) ? t.onSc : t.fg;
    }

    public int pinActiveColor(ThemeTokens t, boolean active) {
        return (active && isSoftTonal()) ? t.onSc : t.accent;
    }

    public int navActiveFill(ThemeTokens t, boolean active) {
        if (!active) return 0;
        return isSoftTonal() ? t.sc : t.navActiveBg;
    }

    public int navItemTextColor(ThemeTokens t, boolean active) {
        if (!active) return t.fgSub;
        return isSoftTonal() ? t.onSc : t.accent;
    }

    public int navDividerColor(ThemeTokens t) { return isSoftTonal() ? t.borderSubtle : t.border; }

    public static int mixColors(int c1, int c2, float w1) {
        float w2 = 1f - w1;
        int a = Math.round(((c1 >>> 24) & 0xFF) * w1 + ((c2 >>> 24) & 0xFF) * w2);
        int r = Math.round(((c1 >>> 16) & 0xFF) * w1 + ((c2 >>> 16) & 0xFF) * w2);
        int g = Math.round(((c1 >>> 8) & 0xFF) * w1 + ((c2 >>> 8) & 0xFF) * w2);
        int b = Math.round((c1 & 0xFF) * w1 + (c2 & 0xFF) * w2);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
