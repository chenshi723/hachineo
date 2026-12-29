package ha.chi.neo.ui.theme;

import java.util.Locale;

/**
 * 纯 JVM 不可变主题颜色与几何令牌包（零 android.* 依赖）。
 */
public final class ThemeTokens {
    // 表面与层级
    public final int bg;
    public final int bg2;
    public final int bg3;
    public final int bg4;
    public final int surface;
    public final int surfaceAlt;
    public final int liftedBg;
    public final int userBubble;
    public final int userBorder;
    public final int border;
    public final int borderSubtle;
    public final int divider;

    // 文字与强调
    public final int fg;
    public final int fgSub;
    public final int fg3Decor;
    public final int fgMuted;
    public final int accent;
    public final int accentBtn;
    public final int onAccent;
    public final int accentSoft;
    public final int pc;
    public final int onPc;
    public final int sc;
    public final int onSc;
    public final int navActiveBg;
    public final int navActiveFg;
    public final int selectionBg;

    // 行内代码 / 代码块 / 引用 / 表格
    public final int inlineCodeBg;
    public final int inlineCodeBorder;
    public final int inlineCodeFg;
    public final int codeBg;
    public final int codeHeaderBg;
    public final int codeBorder;
    public final int codeLineNo;
    public final int quoteBar;
    public final int quoteBg;
    public final int tableHeaderBg;
    public final int tableStripeBg;
    public final int tableBorder;

    // 状态、#ctxbar 与抽屉活跃点
    public final int okColor;
    public final int warnColor;
    public final int errColor;
    public final int ctxWarn;
    public final int ctxErr;
    public final int dotLive;
    public final int dotWarn;
    public final int dotIdle;
    public final int zyBlue;
    public final int toolColor;

    // 语法高亮
    public final int hlKeyword;
    public final int hlString;
    public final int hlNumber;
    public final int hlComment;
    public final int hlTitle;
    public final int hlType;
    public final int hlAttr;
    public final int hlMeta;
    public final int hlAdd;
    public final int hlDel;

    // 几何与排版令牌
    public final float fontScale;
    public final boolean useSerif;
    public final float cornerCardDp;
    public final float cornerBubbleDp;
    public final float cornerChipDp;
    public final float borderCardDp;
    public final float borderBubbleDp;
    public final boolean hasHairline;
    public final SkinRules rules;

    private ThemeTokens(Builder b) {
        this.bg = b.bg;
        this.bg2 = b.bg2;
        this.bg3 = b.bg3;
        this.bg4 = b.bg4;
        this.surface = b.surface;
        this.surfaceAlt = b.surfaceAlt;
        this.liftedBg = b.liftedBg != 0 ? b.liftedBg : b.bg;
        this.userBubble = b.userBubble;
        this.userBorder = b.userBorder;
        this.border = b.border;
        this.borderSubtle = b.borderSubtle;
        this.divider = b.divider;
        this.fg = b.fg;
        this.fgSub = b.fgSub;
        this.fg3Decor = b.fg3Decor;
        this.fgMuted = b.fgMuted;
        this.accent = b.accent;
        this.accentBtn = b.accentBtn;
        this.onAccent = b.onAccent;
        this.accentSoft = b.accentSoft;
        this.pc = b.pc;
        this.onPc = b.onPc;
        this.sc = b.sc;
        this.onSc = b.onSc;
        this.navActiveBg = b.navActiveBg;
        this.navActiveFg = b.navActiveFg;
        this.selectionBg = b.selectionBg;
        this.inlineCodeBg = b.inlineCodeBg;
        this.inlineCodeBorder = b.inlineCodeBorder;
        this.inlineCodeFg = b.inlineCodeFg;
        this.codeBg = b.codeBg;
        this.codeHeaderBg = b.codeHeaderBg;
        this.codeBorder = b.codeBorder;
        this.codeLineNo = b.codeLineNo;
        this.quoteBar = b.quoteBar;
        this.quoteBg = b.quoteBg;
        this.tableHeaderBg = b.tableHeaderBg;
        this.tableStripeBg = b.tableStripeBg;
        this.tableBorder = b.tableBorder;
        this.okColor = b.okColor;
        this.warnColor = b.warnColor;
        this.errColor = b.errColor;
        this.ctxWarn = b.ctxWarn;
        this.ctxErr = b.ctxErr;
        this.dotLive = b.dotLive;
        this.dotWarn = b.dotWarn;
        this.dotIdle = b.dotIdle;
        this.zyBlue = b.zyBlue;
        this.toolColor = b.toolColor != 0 ? b.toolColor : (b.accent != 0 ? b.accent : 0xFF2563EB);
        this.hlKeyword = b.hlKeyword;
        this.hlString = b.hlString;
        this.hlNumber = b.hlNumber;
        this.hlComment = b.hlComment;
        this.hlTitle = b.hlTitle;
        this.hlType = b.hlType;
        this.hlAttr = b.hlAttr;
        this.hlMeta = b.hlMeta;
        this.hlAdd = b.hlAdd;
        this.hlDel = b.hlDel;
        this.fontScale = b.fontScale;
        this.useSerif = b.useSerif;
        this.cornerCardDp = b.cornerCardDp;
        this.cornerBubbleDp = b.cornerBubbleDp;
        this.cornerChipDp = b.cornerChipDp;
        this.borderCardDp = b.borderCardDp;
        this.borderBubbleDp = b.borderBubbleDp;
        this.hasHairline = b.hasHairline;
        this.rules = b.rules;
    }

    public static int parseHex(String hex) {
        if (hex == null) throw new IllegalArgumentException("null hex");
        String s = hex.startsWith("#") ? hex.substring(1) : hex;
        if (s.length() == 6) return 0xFF000000 | Integer.parseUnsignedInt(s, 16);
        if (s.length() == 8) return Integer.parseUnsignedInt(s, 16);
        throw new IllegalArgumentException("invalid hex: " + hex);
    }

    public static String toLowerHex(int argb) {
        return String.format(Locale.ROOT, "#%06x", argb & 0xFFFFFF);
    }

    public static int withAlpha(int argb, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return (a << 24) | (argb & 0x00FFFFFF);
    }

    /** 纯 JVM WCAG 2.x 相对亮度对比度计算（剥离 alpha，不依赖 android.graphics.Color）。 */
    public static double contrastRatio(int argbFg, int argbBg) {
        double l1 = relLum(argbFg & 0xFFFFFF);
        double l2 = relLum(argbBg & 0xFFFFFF);
        return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
    }

    private static double relLum(int rgb) {
        return 0.2126 * srgbLin((rgb >> 16) & 0xFF)
            + 0.7152 * srgbLin((rgb >> 8) & 0xFF)
            + 0.0722 * srgbLin(rgb & 0xFF);
    }

    private static double srgbLin(int c) {
        double v = c / 255.0;
        return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private int bg, bg2, bg3, bg4, surface, surfaceAlt, liftedBg, userBubble, userBorder, border, borderSubtle, divider;
        private int fg, fgSub, fg3Decor, fgMuted, accent, accentBtn, onAccent, accentSoft;
        private int pc, onPc, sc, onSc, navActiveBg, navActiveFg, selectionBg;
        private int inlineCodeBg, inlineCodeBorder, inlineCodeFg, codeBg, codeHeaderBg, codeBorder, codeLineNo;
        private int quoteBar, quoteBg, tableHeaderBg, tableStripeBg, tableBorder;
        private int okColor, warnColor, errColor, ctxWarn, ctxErr, dotLive, dotWarn, dotIdle;
        private int zyBlue = 0xFF2B80F7;
        private int toolColor = 0;
        private int hlKeyword, hlString, hlNumber, hlComment, hlTitle, hlType, hlAttr, hlMeta, hlAdd, hlDel;
        private float fontScale = 1.0f;
        private boolean useSerif = false;
        private float cornerCardDp = 10f;
        private float cornerBubbleDp = 12f;
        private float cornerChipDp = 9f;
        private float borderCardDp = 1f;
        private float borderBubbleDp = 1f;
        private boolean hasHairline = true;
        private SkinRules rules = SkinRules.forSkin(ThemePrefs.SKIN_SHISE);

        public Builder surfaces(int bg, int bg2, int bg3, int bg4, int surface, int surfaceAlt,
                                int userBubble, int userBorder, int border, int borderSubtle, int divider) {
            this.bg = bg; this.bg2 = bg2; this.bg3 = bg3; this.bg4 = bg4;
            this.surface = surface; this.surfaceAlt = surfaceAlt;
            this.userBubble = userBubble; this.userBorder = userBorder;
            this.border = border; this.borderSubtle = borderSubtle; this.divider = divider;
            return this;
        }

        public Builder liftedBg(int liftedBg) {
            this.liftedBg = liftedBg;
            return this;
        }

        public Builder textAccent(int fg, int fgSub, int fg3Decor, int fgMuted,
                                  int accent, int accentBtn, int onAccent, int accentSoft,
                                  int pc, int onPc, int sc, int onSc,
                                  int navActiveBg, int navActiveFg, int selectionBg) {
            this.fg = fg; this.fgSub = fgSub; this.fg3Decor = fg3Decor; this.fgMuted = fgMuted;
            this.accent = accent; this.accentBtn = accentBtn; this.onAccent = onAccent; this.accentSoft = accentSoft;
            this.pc = pc; this.onPc = onPc; this.sc = sc; this.onSc = onSc;
            this.navActiveBg = navActiveBg; this.navActiveFg = navActiveFg; this.selectionBg = selectionBg;
            return this;
        }

        public Builder blocks(int inlineCodeBg, int inlineCodeBorder, int inlineCodeFg,
                              int codeBg, int codeHeaderBg, int codeBorder, int codeLineNo,
                              int quoteBar, int quoteBg, int tableHeaderBg, int tableStripeBg, int tableBorder) {
            this.inlineCodeBg = inlineCodeBg; this.inlineCodeBorder = inlineCodeBorder; this.inlineCodeFg = inlineCodeFg;
            this.codeBg = codeBg; this.codeHeaderBg = codeHeaderBg; this.codeBorder = codeBorder; this.codeLineNo = codeLineNo;
            this.quoteBar = quoteBar; this.quoteBg = quoteBg;
            this.tableHeaderBg = tableHeaderBg; this.tableStripeBg = tableStripeBg; this.tableBorder = tableBorder;
            return this;
        }

        public Builder status(int okColor, int warnColor, int errColor, int ctxWarn, int ctxErr,
                              int dotLive, int dotWarn, int dotIdle) {
            this.okColor = okColor; this.warnColor = warnColor; this.errColor = errColor;
            this.ctxWarn = ctxWarn; this.ctxErr = ctxErr;
            this.dotLive = dotLive; this.dotWarn = dotWarn; this.dotIdle = dotIdle;
            return this;
        }

        public Builder zyBlue(int zyBlue) {
            this.zyBlue = zyBlue;
            return this;
        }

        public Builder toolColor(int toolColor) {
            this.toolColor = toolColor;
            return this;
        }

        public Builder syntax(int hlKeyword, int hlString, int hlNumber, int hlComment, int hlTitle,
                              int hlType, int hlAttr, int hlMeta, int hlAdd, int hlDel) {
            this.hlKeyword = hlKeyword; this.hlString = hlString; this.hlNumber = hlNumber;
            this.hlComment = hlComment; this.hlTitle = hlTitle; this.hlType = hlType;
            this.hlAttr = hlAttr; this.hlMeta = hlMeta; this.hlAdd = hlAdd; this.hlDel = hlDel;
            return this;
        }

        public Builder geometry(float fontScale, boolean useSerif, float cornerCardDp, float cornerBubbleDp,
                                float cornerChipDp, float borderCardDp, float borderBubbleDp, boolean hasHairline) {
            this.fontScale = fontScale > 0f ? fontScale : 1.0f;
            this.useSerif = useSerif;
            this.cornerCardDp = cornerCardDp; this.cornerBubbleDp = cornerBubbleDp;
            this.cornerChipDp = cornerChipDp; this.borderCardDp = borderCardDp;
            this.borderBubbleDp = borderBubbleDp; this.hasHairline = hasHairline;
            return this;
        }

        public Builder rules(SkinRules rules) {
            this.rules = rules != null ? rules : SkinRules.forSkin(ThemePrefs.SKIN_SHISE);
            return this;
        }

        public ThemeTokens build() { return new ThemeTokens(this); }
    }
}
