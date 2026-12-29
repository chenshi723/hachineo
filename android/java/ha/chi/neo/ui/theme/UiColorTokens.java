package ha.chi.neo.ui.theme;

/**
 * 纯 JVM 全局语义/分类/图表/遮罩/灯箱/回收站与兜底色板单一真相源（零 android.* 依赖）。
 * 皮肤主色板收口在 {@link ThemePalettes}，其余跨页面非皮肤语义色统一收口于此。
 */
public final class UiColorTokens {
    // ── 基础高对比中性墨色 ────────────────────────────────────────────────
    public static final int INK_WHITE = 0xFFFFFFFF;
    public static final int INK_NEAR_BLACK = 0xFF141414;
    public static final int INK_PURE_BLACK = 0xFF000000;

    // ── 分类、扩展分区、存储条与图表系列色 ─────────────────────────────────
    public static final int CAT_TERRACOTTA = 0xFFC96442;
    public static final int CAT_RUST = 0xFFB5532F;
    public static final int CAT_BLUE = 0xFF2F6AA8;
    public static final int CAT_PURPLE = 0xFF7650C0;
    public static final int CAT_AMBER = 0xFF9A6A00;
    public static final int CAT_GREEN = 0xFF3D7A2A;
    public static final int CAT_NEUTRAL = 0xFF5D594F;
    public static final int CHART_GOLD = 0xFFD6A84A;
    public static final int CHART_TAUPE = 0xFF8B867A;

    public static final int STORAGE_MODULES = CAT_TERRACOTTA;
    public static final int STORAGE_COMPONENTS = CAT_BLUE;

    // ── 图片灯箱全屏覆盖层色板 ────────────────────────────────────────────
    public static final int LIGHTBOX_BACKDROP = 0xF0000000;
    public static final int LIGHTBOX_CAPTION = 0xFFD0D5DC;
    public static final int LIGHTBOX_LOADING = 0xFFCCCCCC;
    public static final int LIGHTBOX_BTN_TEXT = INK_WHITE;
    public static final int LIGHTBOX_BTN_BG = 0x26FFFFFF;
    public static final int LIGHTBOX_BTN_STROKE = 0x4DFFFFFF;

    // ── 遮罩层与降级/空主题兜底色 ─────────────────────────────────────────
    public static final int SCRIM_SETTINGS_MINIMAL_LIGHT = 0x2E000000;
    public static final int SCRIM_SETTINGS_LIGHT = 0x52000000;
    public static final int SCRIM_SETTINGS_DARK = 0x73000000;
    public static final int SCRIM_DRAWER_LIGHT = 0x3D000000;
    public static final int SCRIM_DRAWER_DARK = 0x80000000;

    public static final int DEV_BADGE_BG = 0xFFC62828;
    public static final int DEV_BADGE_FG = INK_WHITE;
    public static final int HUD_FPS_BG = 0xCC111827;
    public static final int HUD_FPS_FG = INK_WHITE;
    public static final int CONTEXT_BAR_ALERT_INK = 0xFF111111;

    // ── 头像裁剪与取色器浮层覆盖色 ────────────────────────────────────────
    public static final int CROP_MASK = 0x99000000;
    public static final int CROP_FRAME = INK_WHITE;
    public static final int CROP_GRID = 0x66FFFFFF;
    public static final int PICKER_RING_OUTER = 0xCC000000;
    public static final int PICKER_RING_INNER = INK_WHITE;
    public static final int PICKER_THUMB = INK_WHITE;

    // ── 工作岛实时通知与悬浮胶囊色板（供根包 WorkIsland / WorkIslandOverlay 消费） ─
    public static final int WORK_ISLAND_WORKING = 0xFF3B82F6;
    public static final int WORK_ISLAND_WAITING = 0xFFE59F3D;
    public static final int WORK_ISLAND_DONE = 0xFF3DA36D;
    public static final int WORK_ISLAND_ERROR = 0xFFD9534F;
    public static final int WORK_ISLAND_RING_TRACK = 0x5CFFFFFF;
    public static final int WORK_ISLAND_RING_ARC = INK_WHITE;
    public static final int WORK_ISLAND_OVERLAY_BG = 0xEB18181A;
    public static final int WORK_ISLAND_OVERLAY_BORDER = 0x33FFFFFF;
    public static final int WORK_ISLAND_OVERLAY_TITLE = 0xFFFAF9F5;
    public static final int WORK_ISLAND_OVERLAY_TEXT = 0xB8FAF9F5;
    public static final int WORK_ISLAND_OVERLAY_TIME = 0x99FAF9F5;
    public static final int WORK_ISLAND_OVERLAY_SEG_EMPTY = 0x33FFFFFF;

    public static final int FALLBACK_DARK_SURFACE = 0xFF1E1E1E;
    public static final int FALLBACK_LIGHT_TEXT = 0xFFEAEAEA;
    public static final int FALLBACK_MERMAID_DARK = INK_NEAR_BLACK;
    public static final int FALLBACK_MERMAID_LIGHT = 0xFFFAFAFA;
    public static final int FALLBACK_ACCENT_BLUE = 0xFF2B80F7;
    public static final int FALLBACK_SCROLL_DARK = 0x48FFFFFF;
    public static final int FALLBACK_SCROLL_LIGHT = 0x42000000;
    public static final int FALLBACK_SCROLL_DRAG = 0xCC2B80F7;

    // ── 回收站页低饱和细描边视觉色板（供 TrashUiStyle 消费） ───────────────
    public static final int TRASH_LIGHT_CARD_BG = 0xFFFFFFFF;
    public static final int TRASH_LIGHT_CARD_BORDER = 0xFFEBEBEB;
    public static final int TRASH_LIGHT_TITLE = 0xFF191919;
    public static final int TRASH_LIGHT_META = 0xFF8E8E8E;
    public static final int TRASH_LIGHT_DOT = 0xFFCCCCCC;

    public record PillColors(int fill, int pressedFill, int stroke, int text) {}

    public static final PillColors TRASH_LIGHT_RESTORE = new PillColors(0xFFF5F8FC, 0xFFE8F0FA, 0xFFD4E1F0, 0xFF325E99);
    public static final PillColors TRASH_LIGHT_BACK = new PillColors(0xFFFFFFFF, 0xFFF0F5FB, 0xFFD4E1F0, 0xFF325E99);
    public static final PillColors TRASH_LIGHT_DANGER = new PillColors(0xFFFFFFFF, 0xFFFCF2F2, 0xFFEDD9D8, 0xFFB24640);

    public static final PillColors TRASH_DARK_RESTORE = new PillColors(0x1F609BE6, 0x38609BE6, 0x4778AFF5, 0xFF8CB8EE);
    public static final PillColors TRASH_DARK_BACK = new PillColors(0x00000000, 0x1F609BE6, 0x4778AFF5, 0xFF8CB8EE);
    public static final PillColors TRASH_DARK_DANGER = new PillColors(0x00000000, 0x24E07670, 0x4DE07670, 0xFFE08680);

    public static final PillColors TRASH_LIGHT_DLG_CANCEL = new PillColors(0xFFFFFFFF, 0xFFF2F2F2, 0xFFE2E2E2, 0xFF555555);
    public static final PillColors TRASH_LIGHT_DLG_DANGER = new PillColors(0xFFFDF5F5, 0xFFF8E6E5, 0xFFE8C5C3, 0xFFB24640);
    public static final PillColors TRASH_DARK_DLG_CANCEL = new PillColors(0x00000000, 0x1FFFFFFF, 0xFF3A3F47, 0xFFC5CBD3);
    public static final PillColors TRASH_DARK_DLG_DANGER = new PillColors(0x24E07670, 0x3DE07670, 0x57E07670, 0xFFE6948E);

    private UiColorTokens() {}

    /** 扩展页组件分类图标主色。 */
    public static int extCategoryColor(String category) {
        if (category == null) return CAT_NEUTRAL;
        return switch (category) {
            case "gpu", "cad" -> CAT_TERRACOTTA;
            case "media" -> CAT_RUST;
            case "office", "net" -> CAT_BLUE;
            case "science", "mcp" -> CAT_PURPLE;
            case "eda" -> CAT_AMBER;
            case "ai" -> CAT_GREEN;
            default -> CAT_NEUTRAL;
        };
    }

    /** 用量页模型占比堆叠条 4 色系列（返回防御性拷贝）。 */
    public static int[] usageModelChartColors() {
        return new int[] { CAT_TERRACOTTA, CAT_BLUE, CHART_GOLD, CHART_TAUPE };
    }

    /** 宽屏设置浮层背景遮罩色。 */
    public static int settingsScrimColor(SkinRules rules, boolean dark) {
        if (rules != null && rules.isMinimal() && !dark) return SCRIM_SETTINGS_MINIMAL_LIGHT;
        return dark ? SCRIM_SETTINGS_DARK : SCRIM_SETTINGS_LIGHT;
    }

    /** 窄屏浮层抽屉背景遮罩色。 */
    public static int drawerScrimColor(boolean dark) {
        return dark ? SCRIM_DRAWER_DARK : SCRIM_DRAWER_LIGHT;
    }

    /** 选字/引用浮层窗口背景变暗比例。 */
    public static float quoteDialogDimAmount(SkinRules rules, boolean dark) {
        if (dark) return 0.42f;
        boolean crispOrLightCard = rules != null && (rules.isMinimal() || rules.isCrispMono() || rules.isWarmPaper());
        return crispOrLightCard ? 0.18f : 0.20f;
    }
}
