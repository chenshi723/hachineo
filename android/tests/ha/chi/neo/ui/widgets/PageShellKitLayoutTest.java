package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.UsageModels;

import java.util.List;

/**
 * 契约单测：验证 PageShellKit.SubnavStrip 宽屏居中对齐、BarStrip 轨道区间、
 * FlowRow 流式换行布局，以及 QuotaMeter 分档色阶、超界夹断与双宽度绘制模式。
 */
public final class PageShellKitLayoutTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        // 1. SubnavStrip 宽屏对齐 PageWrap 居中内容列
        check(PageShellKit.SubnavStrip.alignedHorizontalPaddingPx(1648, 1349, 23) == 149,
            "tablet wide pane aligns to centered 920dp column");
        check(PageShellKit.SubnavStrip.alignedHorizontalPaddingPx(1395, 1349, 23) == 23,
            "exact threshold matches min edge padding");
        check(PageShellKit.SubnavStrip.alignedHorizontalPaddingPx(1080, 2760, 48) == 48,
            "narrow phone clamps to min edge padding");
        check(PageShellKit.SubnavStrip.alignedHorizontalPaddingPx(1648, 0, 24) == 24,
            "disabled maxContentWidth keeps min edge padding");
        check(PageShellKit.SubnavStrip.alignedHorizontalPaddingPx(0, 1349, 24) == 24,
            "zero width falls back to min edge padding");
        check(PageShellKit.SubnavStrip.alignedHorizontalPaddingPx(-10, 100, -5) == 0,
            "negative inputs clamp to zero");

        // 2. BarStrip 双段占比条：真实 2.6 GB / 4.2 GB / 163 GB 比例
        float[] seg = new float[4];
        float tot = 2.6f + 4.2f + 163f;
        PageShellKit.BarStrip.computeTwoSegmentBounds(1306f, 2.6f / tot, 4.2f / tot, 6f, seg);
        check(seg[0] == 0f && seg[1] > 18f && seg[1] < 22f, "mod segment proportional width");
        check(seg[2] > seg[1] && (seg[2] - seg[1]) >= 2.5f, "crisp gap separates two segments");
        check(seg[3] > seg[2] && (seg[3] - seg[2]) > (seg[1] - seg[0]), "comp segment wider than mod segment");
        check(seg[3] <= 1306f, "segments stay inside track width");

        // 3. 极小非零占比与极端不对称占比不越界、不消失
        PageShellKit.BarStrip.computeTwoSegmentBounds(1000f, 0.0001f, 0.0002f, 6f, seg);
        check(seg[1] >= 4f && seg[2] > seg[1] && (seg[3] - seg[2]) >= 4f && seg[3] <= 1000f,
            "tiny non-zero dual segments remain visible with gap");

        PageShellKit.BarStrip.computeTwoSegmentBounds(1000f, 0.9999f, 0.0001f, 6f, seg);
        check(seg[1] > 900f && seg[2] > seg[1] && (seg[3] - seg[2]) >= 4f && seg[3] <= 1000.01f,
            "asymmetric full bar keeps second segment visible without overflow");

        // 4. 满载 40% + 60% 精准铺满轨道
        PageShellKit.BarStrip.computeTwoSegmentBounds(500f, 0.4f, 0.6f, 6f, seg);
        check(seg[0] == 0f && seg[2] > seg[1] && Math.abs(seg[3] - 500f) < 0.01f,
            "full two-segment bar fills track exactly");

        // 5. 单段进度条（下载进度 / 仅模块）与仅组件
        PageShellKit.BarStrip.computeTwoSegmentBounds(400f, 0.5f, 0f, 3f, seg);
        check(seg[0] == 0f && Math.abs(seg[1] - 200f) < 0.01f && seg[2] == 0f && seg[3] == 0f,
            "single-segment progress bar uses exact fraction");

        PageShellKit.BarStrip.computeTwoSegmentBounds(400f, 0f, 0.25f, 6f, seg);
        check(seg[0] == 0f && seg[1] == 0f && seg[2] == 0f && Math.abs(seg[3] - 100f) < 0.01f,
            "second-only segment starts at track origin");

        // 6. 越界与零宽输入安全收口
        PageShellKit.BarStrip.computeTwoSegmentBounds(0f, 0.5f, 0.5f, 6f, seg);
        check(seg[0] == 0f && seg[1] == 0f && seg[2] == 0f && seg[3] == 0f, "zero track width produces empty bounds");

        PageShellKit.BarStrip.computeTwoSegmentBounds(200f, 1.5f, 0.5f, 6f, seg);
        check(seg[0] == 0f && seg[1] == 200f && seg[2] == 0f && seg[3] == 0f, "f1 > 1 clamps cleanly");

        PageShellKit.BarStrip.computeTwoSegmentBounds(200f, -0.2f, -0.3f, 6f, seg);
        check(seg[0] == 0f && seg[1] == 0f && seg[2] == 0f && seg[3] == 0f, "negative fractions clamp to zero");

        testFlowRowMeasureAndLayoutContracts();
        testQuotaMeterTierAndWidthModeContracts();

        System.out.println("PASS PageShellKitLayoutTest (" + checks + " checks)");
    }

    private static void testFlowRowMeasureAndLayoutContracts() {
        // 1. First item GONE / hidden: no stray leading gap, starts cleanly at padL
        List<FlowRow.ChildSpec> firstGone = List.of(
            new FlowRow.ChildSpec(120, 40, true),
            new FlowRow.ChildSpec(80, 32, false),
            new FlowRow.ChildSpec(70, 32, false)
        );
        FlowRow.MeasureResult mFirstGone = FlowRow.computeMeasure(200, 8, 6, 10, 4, 12, 6, firstGone);
        check(mFirstGone.width() == 10 + 80 + 8 + 70 + 12 && mFirstGone.height() == 4 + 32 + 6 && mFirstGone.rowCount() == 1,
            "FlowRow first item GONE leaves no stray leading gap or extra height: " + mFirstGone);
        List<FlowRow.ChildPlacement> lFirstGone = FlowRow.computeLayout(222, 8, 6, 10, 4, 12, false, firstGone);
        check(lFirstGone.get(0) == null
                && lFirstGone.get(1).equals(new FlowRow.ChildPlacement(10, 4, 90, 36))
                && lFirstGone.get(2).equals(new FlowRow.ChildPlacement(98, 4, 168, 36)),
            "FlowRow LTR layout skips GONE first child without leading gap: " + lFirstGone);

        // 2. All items GONE -> collapses to padding only with 0 rows
        FlowRow.MeasureResult mAllGone = FlowRow.computeMeasure(200, 8, 6, 10, 4, 12, 6, List.of(
            new FlowRow.ChildSpec(90, 36, true), new FlowRow.ChildSpec(60, 36, true)));
        check(mAllGone.width() == 22 && mAllGone.height() == 10 && mAllGone.rowCount() == 0,
            "FlowRow all GONE children collapse to padding only: " + mAllGone);

        // 3. Exact wrap boundary (80 + 8 + 80 = 168) vs +1px overflow (167)
        List<FlowRow.ChildSpec> pair = List.of(
            new FlowRow.ChildSpec(80, 32, false),
            new FlowRow.ChildSpec(80, 32, false)
        );
        FlowRow.MeasureResult mExact = FlowRow.computeMeasure(168, 8, 6, 0, 0, 0, 0, pair);
        check(mExact.width() == 168 && mExact.height() == 32 && mExact.rowCount() == 1,
            "FlowRow exact width fit stays on 1 row: " + mExact);
        FlowRow.MeasureResult mWrap = FlowRow.computeMeasure(167, 8, 6, 0, 0, 0, 0, pair);
        check(mWrap.width() == 80 && mWrap.height() == 32 + 6 + 32 && mWrap.rowCount() == 2,
            "FlowRow 1px over boundary wraps cleanly to 2 rows: " + mWrap);

        // 4. Long / oversized label wider than maxW: occupies row 0 without phantom blank line, next wraps to row 1
        List<FlowRow.ChildSpec> oversized = List.of(
            new FlowRow.ChildSpec(260, 48, false),
            new FlowRow.ChildSpec(90, 36, false)
        );
        FlowRow.MeasureResult mLong = FlowRow.computeMeasure(200, 8, 10, 0, 0, 0, 0, oversized);
        check(mLong.width() == 260 && mLong.height() == 48 + 10 + 36 && mLong.rowCount() == 2,
            "FlowRow oversized long label occupies first row without phantom blank row: " + mLong);

        // 5. Large-font tall & mixed-height items: each row uses max height, next row offsets by rowH + vGap
        List<FlowRow.ChildSpec> largeFont = List.of(
            new FlowRow.ChildSpec(110, 44, false),
            new FlowRow.ChildSpec(120, 62, false),
            new FlowRow.ChildSpec(130, 56, false),
            new FlowRow.ChildSpec(100, 50, false)
        );
        FlowRow.MeasureResult mLarge = FlowRow.computeMeasure(250, 8, 10, 0, 4, 0, 6, largeFont);
        check(mLarge.rowCount() == 2 && mLarge.width() == 238 && mLarge.height() == 4 + 62 + 10 + 56 + 6,
            "FlowRow large-font mixed heights use max row height per wrapped line: " + mLarge);
        List<FlowRow.ChildPlacement> lLarge = FlowRow.computeLayout(250, 8, 10, 0, 4, 0, false, largeFont);
        check(lLarge.get(0).equals(new FlowRow.ChildPlacement(0, 4, 110, 48))
                && lLarge.get(1).equals(new FlowRow.ChildPlacement(118, 4, 238, 66))
                && lLarge.get(2).equals(new FlowRow.ChildPlacement(0, 76, 130, 132))
                && lLarge.get(3).equals(new FlowRow.ChildPlacement(138, 76, 238, 126)),
            "FlowRow large-font wrap positions children accurately across rows: " + lLarge);

        // 6. RTL mirroring with asymmetric padding (padL=6, padR=14) and multi-row wrapping + middle GONE
        List<FlowRow.ChildSpec> rtlSpecs = List.of(
            new FlowRow.ChildSpec(80, 30, false),
            new FlowRow.ChildSpec(999, 99, true),
            new FlowRow.ChildSpec(70, 40, false),
            new FlowRow.ChildSpec(90, 34, false)
        );
        // totalW=200, padL=6, padR=14 -> avail=180; row0: 80 + 8 + 70 = 158 <= 180; row1: 90
        // RTL x from right edge (200 - 14 = 186): item0 [106..186], item2 [28..98], item3 [96..186] at y=4+40+6=50
        List<FlowRow.ChildPlacement> lRtl = FlowRow.computeLayout(200, 8, 6, 6, 4, 14, true, rtlSpecs);
        check(lRtl.get(0).equals(new FlowRow.ChildPlacement(106, 4, 186, 34))
                && lRtl.get(1) == null
                && lRtl.get(2).equals(new FlowRow.ChildPlacement(28, 4, 98, 44))
                && lRtl.get(3).equals(new FlowRow.ChildPlacement(96, 50, 186, 84)),
            "FlowRow RTL mirrors from right padding across wrapped rows and ignores GONE: " + lRtl);

        // 7. UNSPECIFIED width (-1) keeps all visible items on a single row
        FlowRow.MeasureResult mUnbounded = FlowRow.computeMeasure(-1, 8, 6, 0, 0, 0, 0, largeFont);
        check(mUnbounded.rowCount() == 1 && mUnbounded.width() == 110 + 8 + 120 + 8 + 130 + 8 + 100
                && mUnbounded.height() == 62,
            "FlowRow UNSPECIFIED width lays out single row: " + mUnbounded);

        // 8. Duplicate FlowWrapBar classes removed from CliVersionsDialog & RunSettingsPane
        for (Class<?> hostCls : List.of(
                ha.chi.neo.ui.settings.CliVersionsDialog.class,
                ha.chi.neo.ui.settings.RunSettingsPane.class)) {
            for (Class<?> inner : hostCls.getDeclaredClasses()) {
                check(!"FlowWrapBar".equals(inner.getSimpleName()),
                    "R-116: " + hostCls.getSimpleName() + " no longer duplicates FlowWrapBar");
            }
        }
    }

    private static void testQuotaMeterTierAndWidthModeContracts() {
        // 1. Threshold boundaries: 0, 69/70, 89/90, 100 and out-of-range inputs
        check(QuotaMeter.WARN_THRESHOLD == 70 && QuotaMeter.DANGER_THRESHOLD == 90,
            "R-118: canonical thresholds are 70 (warn) and 90 (danger)");
        check(QuotaMeter.tierForPercent(-10) == QuotaMeter.Tier.NORMAL
                && QuotaMeter.tierForPercent(0) == QuotaMeter.Tier.NORMAL
                && QuotaMeter.tierForPercent(69) == QuotaMeter.Tier.NORMAL,
            "R-118: <=69 maps to NORMAL tier");
        check(QuotaMeter.tierForPercent(70) == QuotaMeter.Tier.WARN
                && QuotaMeter.tierForPercent(89) == QuotaMeter.Tier.WARN,
            "R-118: 70..89 maps to WARN tier");
        check(QuotaMeter.tierForPercent(90) == QuotaMeter.Tier.DANGER
                && QuotaMeter.tierForPercent(100) == QuotaMeter.Tier.DANGER
                && QuotaMeter.tierForPercent(135) == QuotaMeter.Tier.DANGER,
            "R-118: >=90 maps to DANGER tier");

        // 2. Rounding boundaries & displayPercent vs clamped barFraction separation
        check(QuotaMeter.displayPercent(69.4) == 69 && QuotaMeter.tierForUsed(69.4) == QuotaMeter.Tier.NORMAL,
            "R-118: 69.4 rounds to 69 (NORMAL)");
        check(QuotaMeter.displayPercent(69.5) == 70 && QuotaMeter.tierForUsed(69.5) == QuotaMeter.Tier.WARN,
            "R-118: 69.5 rounds to 70 (WARN)");
        check(QuotaMeter.displayPercent(89.4) == 89 && QuotaMeter.tierForUsed(89.4) == QuotaMeter.Tier.WARN,
            "R-118: 89.4 rounds to 89 (WARN)");
        check(QuotaMeter.displayPercent(89.5) == 90 && QuotaMeter.tierForUsed(89.5) == QuotaMeter.Tier.DANGER,
            "R-118: 89.5 rounds to 90 (DANGER)");
        check(QuotaMeter.displayPercent(0.0) == 0 && QuotaMeter.barFraction(0.0) == 0f,
            "R-118: 0% displays 0 and draws 0 fraction");
        check(QuotaMeter.displayPercent(100.0) == 100 && QuotaMeter.barFraction(100.0) == 1f,
            "R-118: 100% displays 100 and draws 1.0 fraction");
        check(QuotaMeter.displayPercent(135.4) == 135 && QuotaMeter.barFraction(135.4) == 1f,
            "R-118: over-100% preserves display percent 135 while clamping bar fraction to 1.0");
        check(QuotaMeter.displayPercent(-5.0) == 0 && QuotaMeter.barFraction(-5.0) == 0f
                && QuotaMeter.displayPercent(Double.NaN) == 0 && QuotaMeter.barFraction(Double.NaN) == 0f
                && QuotaMeter.displayPercent(Double.POSITIVE_INFINITY) == 0
                && QuotaMeter.barFraction(Double.POSITIVE_INFINITY) == 0f,
            "R-118: negative and non-finite inputs clamp cleanly to 0");

        UsageModels.QuotaWindow overWin = new UsageModels.QuotaWindow("5h", 125.0, 0.0, 0L);
        check(QuotaMeter.displayPercent(overWin) == 125
                && QuotaMeter.barFraction(overWin) == 1f
                && QuotaMeter.tierForWindow(overWin) == QuotaMeter.Tier.DANGER,
            "R-118: QuotaWindow helpers keep 125% display with clamped 1.0 bar and DANGER tier");
        check(QuotaMeter.displayPercent((UsageModels.QuotaWindow) null) == 0
                && QuotaMeter.barFraction((UsageModels.QuotaWindow) null) == 0f
                && QuotaMeter.tierForWindow(null) == QuotaMeter.Tier.NORMAL,
            "R-118: null QuotaWindow safely defaults to 0 / NORMAL");

        // 3. Color tier & pillKind mapping (works identically across light & dark color palettes)
        final int okLight = 0xFF2E7D32, warnLight = 0xFFD97706, errLight = 0xFFC62828;
        final int okDark = 0xFF66BB6A, warnDark = 0xFFFFB74D, errDark = 0xFFEF5350;
        check(QuotaMeter.fillColor(QuotaMeter.tierForPercent(69), okLight, warnLight, errLight) == okLight
                && QuotaMeter.fillColor(QuotaMeter.tierForPercent(70), okLight, warnLight, errLight) == warnLight
                && QuotaMeter.fillColor(QuotaMeter.tierForPercent(89), okLight, warnLight, errLight) == warnLight
                && QuotaMeter.fillColor(QuotaMeter.tierForPercent(90), okLight, warnLight, errLight) == errLight,
            "R-118: light palette switches at exact 70 and 90 boundaries");
        check(QuotaMeter.fillColor(QuotaMeter.tierForPercent(69), okDark, warnDark, errDark) == okDark
                && QuotaMeter.fillColor(QuotaMeter.tierForPercent(70), okDark, warnDark, errDark) == warnDark
                && QuotaMeter.fillColor(QuotaMeter.tierForPercent(89), okDark, warnDark, errDark) == warnDark
                && QuotaMeter.fillColor(QuotaMeter.tierForPercent(90), okDark, warnDark, errDark) == errDark,
            "R-118: dark palette switches at exact 70 and 90 boundaries");
        check("acc".equals(QuotaMeter.pillKind(0, false))
                && "acc".equals(QuotaMeter.pillKind(69, false))
                && "warn".equals(QuotaMeter.pillKind(69, true))
                && "warn".equals(QuotaMeter.pillKind(70, false))
                && "warn".equals(QuotaMeter.pillKind(89, false))
                && "err".equals(QuotaMeter.pillKind(90, false))
                && "err".equals(QuotaMeter.pillKind(90, true))
                && "err".equals(QuotaMeter.pillKind(100, false)),
            "R-118: pillKind honors 70/90 thresholds and stale warning");

        // 4. Explicit WidthMode separation: STRICT vs MIN_VISIBLE
        check(QuotaMeter.computeFillWidth(200f, 12f, 0f, QuotaMeter.WidthMode.STRICT) == 0f
                && QuotaMeter.computeFillWidth(200f, 12f, 0f, QuotaMeter.WidthMode.MIN_VISIBLE) == 0f,
            "R-118: 0% draws zero width in both STRICT and MIN_VISIBLE modes");
        float tinyStrict = QuotaMeter.computeFillWidth(200f, 12f, 0.005f, QuotaMeter.WidthMode.STRICT);
        float tinyMinVis = QuotaMeter.computeFillWidth(200f, 12f, 0.005f, QuotaMeter.WidthMode.MIN_VISIBLE);
        check(Math.abs(tinyStrict - 1.0f) < 0.001f && Math.abs(tinyMinVis - 6.0f) < 0.001f,
            "R-118: tiny non-zero fraction draws exact proportional width in STRICT (1px) and h*0.5 in MIN_VISIBLE (6px)");
        float midStrict = QuotaMeter.computeFillWidth(200f, 12f, 0.5f, QuotaMeter.WidthMode.STRICT);
        float midMinVis = QuotaMeter.computeFillWidth(200f, 12f, 0.5f, QuotaMeter.WidthMode.MIN_VISIBLE);
        check(Math.abs(midStrict - 100f) < 0.001f && Math.abs(midMinVis - 100f) < 0.001f,
            "R-118: 50% draws identical 100px width in both modes");
        check(QuotaMeter.computeFillWidth(200f, 12f, 1.0f, QuotaMeter.WidthMode.STRICT) == 200f
                && QuotaMeter.computeFillWidth(200f, 12f, 1.5f, QuotaMeter.WidthMode.MIN_VISIBLE) == 200f,
            "R-118: 100% and >100% clamp cleanly to track width");
        check(QuotaMeter.computeFillWidth(4f, 12f, 0.25f, QuotaMeter.WidthMode.MIN_VISIBLE) == 4f
                && Math.abs(QuotaMeter.computeFillWidth(4f, 12f, 0.25f, QuotaMeter.WidthMode.STRICT) - 1f) < 0.001f,
            "R-118: MIN_VISIBLE clamps to narrow track width without overflow");
        check(QuotaMeter.computeFillWidth(0f, 12f, 0.5f, QuotaMeter.WidthMode.MIN_VISIBLE) == 0f
                && QuotaMeter.computeFillWidth(200f, 0f, 0.5f, QuotaMeter.WidthMode.STRICT) == 0f
                && QuotaMeter.computeFillWidth(200f, 12f, -0.3f, QuotaMeter.WidthMode.MIN_VISIBLE) == 0f
                && QuotaMeter.computeFillWidth(200f, 12f, Float.NaN, QuotaMeter.WidthMode.STRICT) == 0f,
            "R-118: zero/negative/NaN track or fraction safely returns 0");

        // 5. Structural check: duplicate ThinBarView / QuotaBarView removed from migrated callers
        for (Class<?> inner : ha.chi.neo.ui.pages.UsageChartsView.class.getDeclaredClasses()) {
            check(!"ThinBarView".equals(inner.getSimpleName()),
                "R-118: UsageChartsView removed duplicate ThinBarView");
        }
        for (Class<?> hostCls : List.of(
                ha.chi.neo.ui.settings.ProviderLoginCard.class,
                ha.chi.neo.ui.settings.UsageSettingsPane.class)) {
            for (Class<?> inner : hostCls.getDeclaredClasses()) {
                check(!"QuotaBarView".equals(inner.getSimpleName()),
                    "R-118: " + hostCls.getSimpleName() + " removed duplicate QuotaBarView");
            }
        }
    }
}
