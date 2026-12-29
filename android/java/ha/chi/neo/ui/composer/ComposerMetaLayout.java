package ha.chi.neo.ui.composer;

/**
 * ComposerMetaBar 纯 Java 固定单行高度与水平预算布局引擎（零 View 构造依赖，供真实 onMeasure/onLayout 与 JVM 极端回归复用）。
 * - 手机、分屏与平板全尺寸统一锁定单行不折行，最省底部竖向空间；
 * - 行高仅由主题/字号静态指标决定，绝不因耗时/token/恢复草稿/项目胶囊/权限加粗切换发生 1px 上下跳动；
 * - 宽度不足时按优先级依次收窄（项目胶囊 -> 模型名 -> 恢复草稿 -> 耗时/token -> 权限），优先保住权限与耗时/token，
 *   并在极端窄屏下自动消隐孤立分隔符，数学保证永不越出 [0, width]（LTR/RTL 均成立）。
 */
final class ComposerMetaLayout {
    // allViews 索引（与 ComposerMetaBar.allViews 顺序严格一一对应）
    static final int IDX_PROJECT = 0;
    static final int IDX_SEP1 = 1;
    static final int IDX_MODEL = 2;
    static final int IDX_SEP3 = 3;
    static final int IDX_PERM = 4;
    static final int IDX_SEP4 = 5;
    static final int IDX_TIMER = 6;
    static final int IDX_SEP5 = 7;
    static final int IDX_DRAFT = 8;
    static final int CHILD_COUNT = 9;

    // 响应式字号档位：平板/宽屏（availW >= 540dp）适当放大更顺眼，手机/窄栏保持原尺寸不动
    static final int WIDE_TYPOGRAPHY_MIN_DP = 540;
    static final float COMPACT_MAIN_SP = 10.5f;
    static final float COMPACT_STATS_SP = 9.5f;
    static final float WIDE_MAIN_SP = 12.5f;
    static final float WIDE_STATS_SP = 11.5f;

    // Pass 1（柔和收窄至保底宽）：先缩长项目名与长模型名，优先保住权限与耗时/token 完整不截断
    static final int[] SHRINK_ORDER = { IDX_PROJECT, IDX_MODEL, IDX_DRAFT, IDX_TIMER, IDX_PERM };
    // Pass 2（极端超窄屏跌破保底宽）：先让位可选的项目胶囊与恢复草稿，绝不让可选次要项把模型名/权限压到不可读
    static final int[] DROP_ORDER = { IDX_PROJECT, IDX_DRAFT, IDX_MODEL, IDX_TIMER, IDX_PERM };

    static final class Scratch {
        final int[] measureTmp = new int[2];
        final boolean[] vis = new boolean[CHILD_COUNT];
        final int[] natW = new int[CHILD_COUNT], w = new int[CHILD_COUNT], h = new int[CHILD_COUNT];
        final int[] l = new int[CHILD_COUNT], t = new int[CHILD_COUNT], r = new int[CHILD_COUNT], b = new int[CHILD_COUNT];
        final int[] floors = new int[SHRINK_ORDER.length];

        void updateFloors(int projectFloorPx, int modelFloorPx, int draftFloorPx, int timerFloorPx, int permFloorPx) {
            floors[0] = projectFloorPx;
            floors[1] = modelFloorPx;
            floors[2] = draftFloorPx;
            floors[3] = timerFloorPx;
            floors[4] = permFloorPx;
        }
    }

    private ComposerMetaLayout() {}

    /** 按栏内可用宽度判定是否启用平板大字档（UNSPECIFIED 按紧凑档，保证测量确定性）。 */
    static boolean isWideTypography(int availWidthPx, float density) {
        if (availWidthPx <= 0 || availWidthPx == Integer.MAX_VALUE) return false;
        return availWidthPx >= Math.round(WIDE_TYPOGRAPHY_MIN_DP * Math.max(1f, density));
    }

    /** 统一计算锁定单行槽高：仅依赖静态字体与图标上限，绝不随运行时文案或权限加粗状态跳变。 */
    static int computeSingleRowHeight(
        int minRowPx, int modelSlotPx, int permBoldSlotPx, int iconSlotPx,
        int draftSlotPx, int timerSlotPx, int headroomPx
    ) {
        int row1Max = Math.max(Math.max(modelSlotPx, permBoldSlotPx), iconSlotPx);
        int row2Max = Math.max(draftSlotPx, timerSlotPx);
        return Math.max(minRowPx, Math.max(row1Max, row2Max) + Math.max(0, headroomPx));
    }

    static boolean sep1Visible(boolean hasProject) { return hasProject; }
    static boolean sep4Visible(boolean hasTimer, boolean hasDraft) { return hasTimer || hasDraft; }
    static boolean sep5Visible(boolean hasTimer, boolean hasDraft) { return hasTimer && hasDraft; }

    /**
     * 三段优先级水平宽度预算：
     * 1) 若自然宽度之和 <= availW，全部按自然宽度展示，零裁剪；
     * 2) 否则先将可收缩项按优先级依次缩至可读保底宽（长项目名/长模型名先让步，保住权限与耗时/token）；
     * 3) 若极端窄屏/超大字号仍超宽，依次将可收缩项缩至 0，并同步归零其配对的孤立分隔符，最后必要时压缩余下分隔符，
     *    数学保证 sum(outW) <= availW 且绝不留悬空 `·`。
     */
    static int budgetRowWidths(
        int count, int[] natW, boolean[] vis, int[] shrinkOrder, int[] shrinkFloors, int availW, int[] outW
    ) {
        int sum = 0;
        for (int i = 0; i < count; i++) {
            int w = vis[i] ? Math.max(0, natW[i]) : 0;
            outW[i] = w;
            sum += w;
        }
        if (availW == Integer.MAX_VALUE) return sum;
        int cap = Math.max(0, availW);
        if (sum <= cap) return sum;
        int excess = sum - cap;

        for (int k = 0; k < shrinkOrder.length && excess > 0; k++) {
            int idx = shrinkOrder[k];
            if (idx < 0 || idx >= count || !vis[idx]) continue;
            int floor = Math.min(outW[idx], Math.max(0, shrinkFloors[k]));
            int canTrim = outW[idx] - floor;
            if (canTrim > 0) {
                int cut = Math.min(canTrim, excess);
                outW[idx] -= cut;
                excess -= cut;
            }
        }
        int[] pass2Order = (count == CHILD_COUNT && shrinkOrder == SHRINK_ORDER) ? DROP_ORDER : shrinkOrder;
        for (int k = 0; k < pass2Order.length && excess > 0; k++) {
            int idx = pass2Order[k];
            if (idx < 0 || idx >= count || !vis[idx] || outW[idx] <= 0) continue;
            int cut = Math.min(outW[idx], excess);
            outW[idx] -= cut;
            excess -= cut;
            if (outW[idx] == 0 && count == CHILD_COUNT) {
                excess = dropOrphanSeparators(outW, excess);
            }
        }
        for (int i = count - 1; i >= 0 && excess > 0; i--) {
            if (!vis[i] || outW[i] <= 0) continue;
            int cut = Math.min(outW[i], excess);
            outW[i] -= cut;
            excess -= cut;
        }
        if (count == CHILD_COUNT) dropOrphanSeparators(outW, 0);

        int total = 0;
        for (int i = 0; i < count; i++) total += outW[i];
        return total;
    }

    private static int dropOrphanSeparators(int[] outW, int excess) {
        boolean p = outW[IDX_PROJECT] > 0;
        boolean m = outW[IDX_MODEL] > 0;
        boolean r = outW[IDX_PERM] > 0;
        boolean t = outW[IDX_TIMER] > 0;
        boolean d = outW[IDX_DRAFT] > 0;
        if (!(p && (m || r || t || d)) && outW[IDX_SEP1] > 0) {
            excess = Math.max(0, excess - outW[IDX_SEP1]);
            outW[IDX_SEP1] = 0;
        }
        if (!(m && (r || t || d)) && outW[IDX_SEP3] > 0) {
            excess = Math.max(0, excess - outW[IDX_SEP3]);
            outW[IDX_SEP3] = 0;
        }
        if (!(r && (t || d)) && outW[IDX_SEP4] > 0) {
            excess = Math.max(0, excess - outW[IDX_SEP4]);
            outW[IDX_SEP4] = 0;
        }
        if (!(t && d) && outW[IDX_SEP5] > 0) {
            excess = Math.max(0, excess - outW[IDX_SEP5]);
            outW[IDX_SEP5] = 0;
        }
        return excess;
    }

    /**
     * 单行居中放置（支持 LTR 与 RTL），严格钳制在 [padL, padL + availW] 与 [y, y + rowH] 内，
     * 绝不越界、绝不重叠、绝不出现负宽/负高。
     */
    static void placeRow(
        int count, int[] childW, int[] childH, boolean[] vis,
        int y, int rowH, int rowW, int availW, int padL, boolean rtl,
        int[] outL, int[] outT, int[] outR, int[] outB
    ) {
        int safeAvail = Math.max(0, availW);
        int safeRowH = Math.max(0, rowH);
        int minX = padL;
        int maxX = padL + safeAvail;
        int effW = Math.min(Math.max(0, rowW), safeAvail);
        int x = minX + Math.max(0, (safeAvail - effW) / 2) + (rtl ? effW : 0);
        for (int i = 0; i < count; i++) {
            if (!vis[i] || childW[i] <= 0) {
                outL[i] = 0; outT[i] = 0; outR[i] = 0; outB[i] = 0;
                continue;
            }
            int cw = Math.max(0, childW[i]);
            int ch = Math.min(safeRowH, Math.max(0, childH[i]));
            int cy = y + (safeRowH - ch) / 2;
            if (rtl) {
                int cr = Math.min(maxX, x);
                int cl = Math.max(minX, cr - cw);
                outL[i] = cl; outT[i] = cy; outR[i] = cr; outB[i] = cy + ch;
                x = cl;
            } else {
                int cl = Math.max(minX, x);
                int cr = Math.min(maxX, cl + cw);
                outL[i] = cl; outT[i] = cy; outR[i] = cr; outB[i] = cy + ch;
                x = cr;
            }
        }
    }

    record LayoutSnapshot(
        int measuredWidth,
        int measuredHeight,
        int rowTop,
        int rowBottom,
        boolean[] vis,
        int[] childW,
        int[] childH,
        int[] left,
        int[] top,
        int[] right,
        int[] bottom
    ) {}

    /** 纯 Java 端到端 measure+layout 仿真入口（与 ComposerMetaBar.onMeasure/onLayout 使用完全一致的公式与常量）。 */
    static LayoutSnapshot simulateBar(
        int containerWidthPx, boolean widthUnspecified,
        int padL, int padR, int padT, int padB,
        int minBarH, int slotH, int[] floors,
        boolean hasProject, boolean hasTimer, boolean hasDraft,
        int[] natW, int[] natH, boolean rtl
    ) {
        boolean[] vis = new boolean[CHILD_COUNT];
        vis[IDX_PROJECT] = hasProject;
        vis[IDX_SEP1] = sep1Visible(hasProject);
        vis[IDX_MODEL] = true;
        vis[IDX_SEP3] = true;
        vis[IDX_PERM] = true;
        vis[IDX_SEP4] = sep4Visible(hasTimer, hasDraft);
        vis[IDX_TIMER] = hasTimer;
        vis[IDX_SEP5] = sep5Visible(hasTimer, hasDraft);
        vis[IDX_DRAFT] = hasDraft;

        int availW = widthUnspecified ? Integer.MAX_VALUE : Math.max(0, containerWidthPx - padL - padR);
        int[] outW = new int[CHILD_COUNT];
        int[] outH = new int[CHILD_COUNT];
        int[] l = new int[CHILD_COUNT], t = new int[CHILD_COUNT], r = new int[CHILD_COUNT], b = new int[CHILD_COUNT];

        int rw = budgetRowWidths(CHILD_COUNT, natW, vis, SHRINK_ORDER, floors, availW, outW);
        for (int i = 0; i < CHILD_COUNT; i++) {
            outH[i] = (vis[i] && outW[i] > 0) ? Math.min(slotH, Math.max(0, natH[i])) : 0;
        }
        int measW = widthUnspecified ? (rw + padL + padR) : containerWidthPx;
        int measH = Math.max(minBarH, slotH + padT + padB);
        int layAvail = Math.max(0, measW - padL - padR);
        placeRow(CHILD_COUNT, outW, outH, vis, padT, slotH, rw, layAvail, padL, rtl, l, t, r, b);
        return new LayoutSnapshot(measW, measH, padT, padT + slotH, vis, outW, outH, l, t, r, b);
    }
}
