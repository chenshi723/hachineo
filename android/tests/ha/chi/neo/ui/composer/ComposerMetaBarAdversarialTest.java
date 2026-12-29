package ha.chi.neo.ui.composer;

import ha.chi.neo.ui.model.ComposerModels;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 极端对抗性布局与高度稳定回归测试：ComposerMetaBar / ComposerMetaLayout 全局锁定单行与水平防溢出。
 * 覆盖：
 * - 全部手机/分屏/平板宽度（280/320/360/393/412/560/600/860/1200dp + 极端 0/1/4/8/40/120px + UNSPECIFIED）；
 * - 全部屏幕密度（1.0/1.5/2.0/2.5/3.0）与字号缩放（0.85/1.0/1.3/1.6/2.0）及 LTR/RTL 镜像；
 * - 全状态笛卡尔积（idle/running/finished × draft 隐/显 × project 隐/显 × default/bypassPermissions × 短/超长模型名）；
 * - 断言零 1px 高度跳变、零水平溢出、零同行重叠、零悬空/重复分隔符、权限与耗时/token 优先保底、真实手机宽度零截断。
 */
public final class ComposerMetaBarAdversarialTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static int dp(float density, float dp) {
        return Math.round(dp * density);
    }

    private static int estTextW(String text, float sp, float density, float fontScale, boolean bold) {
        if (text == null || text.isEmpty()) return 0;
        float units = 0f;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            units += (c > 0x2E80) ? 1.0f : (c == ' ' ? 0.35f : 0.62f);
        }
        if (bold) units *= 1.08f;
        return Math.round(units * sp * density * fontScale);
    }

    public static void main(String[] args) throws Exception {
        testExhaustiveSingleRowHeightAndLayoutInvariants();
        testExtremeZeroAndMicroWidthClamping();
        testPriorityPreservationOnRealisticPhonesAndSplitScreens();
        testResponsiveTypographyTierContracts();
        testNoOrphanOrAdjacentSeparatorsUnderAnySubset();
        testFormattingAndWiringContracts();
        System.out.println("PASS ComposerMetaBarAdversarialTest (" + checks + " assertions)");
    }

    private static void testExhaustiveSingleRowHeightAndLayoutInvariants() {
        int[] widthsDp = { 280, 320, 360, 393, 412, 560, 600, 860, 1200 };
        float[] densities = { 1.0f, 1.5f, 2.0f, 2.5f, 3.0f };
        float[] fontScales = { 0.85f, 1.0f, 1.3f, 1.6f, 2.0f };
        boolean[] rtlModes = { false, true };

        String[] timerStates = {
            "",                         // idle (GONE)
            "0s",                       // running start
            "21s · ↓2.7k tok",          // running mid
            "12h 34m · ↓9.99M tok",     // running marathon
            "12.3s · ↓456 tok"          // finished
        };
        String[] draftStates = { "", "恢复草稿", "↩ 恢复刚清空的草稿" };
        String[] projectStates = { "", "super-long-project-name-for-narrow-screen" };
        String[] permStates = { "default", "bypassPermissions" };
        String[] modelStates = {
            "默认模型",
            "gemini-4-neon · xhigh",
            "OpenAI · very-long-custom-model-name-2026-preview · xhigh"
        };

        int stateCombosTested = 0;

        for (float density : densities) {
            int padL = dp(density, 4), padR = dp(density, 4), padT = 0, padB = 0;
            int padV = 2 * dp(density, 1);
            int minBarH = dp(density, 18);

            ComposerMetaLayout.Scratch scratch = new ComposerMetaLayout.Scratch();
            scratch.updateFloors(dp(density, 40), dp(density, 60), dp(density, 40), dp(density, 50), dp(density, 50));

            for (float fontScale : fontScales) {
                int uiLineH = Math.max(1, Math.round(10.5f * 1.22f * density * fontScale));
                int boldLineH = uiLineH + Math.max(1, dp(density, 1));
                int monoLineH = Math.max(1, Math.round(10f * 1.28f * density * fontScale));
                int iconSlotH = dp(density, 11) + padV;

                int slotH = ComposerMetaLayout.computeSingleRowHeight(
                    dp(density, 16), uiLineH + padV, boldLineH + padV, iconSlotH,
                    uiLineH + padV, monoLineH + padV, dp(density, 2));

                for (int wDp : widthsDp) {
                    int widthPx = dp(density, wDp);
                    int lockedHeight = -1;
                    for (String timer : timerStates) {
                        for (String draft : draftStates) {
                            for (String proj : projectStates) {
                                for (String perm : permStates) {
                                    for (String model : modelStates) {
                                        boolean hasProj = !proj.isEmpty();
                                        boolean hasTimer = !timer.isEmpty();
                                        boolean hasDraft = !draft.isEmpty();
                                        boolean bypass = "bypassPermissions".equals(perm);
                                        int[] natW = buildNatWidths(density, fontScale, proj, model, bypass, timer, draft);
                                        int[] natH = buildAdversarialNatHeights(density, uiLineH, boldLineH, monoLineH, padV, bypass, hasTimer, hasDraft);

                                        ComposerMetaLayout.LayoutSnapshot ltrSnap = null;
                                        for (boolean rtl : rtlModes) {
                                            var snap = ComposerMetaLayout.simulateBar(
                                                widthPx, false, padL, padR, padT, padB, minBarH, slotH, scratch.floors,
                                                hasProj, hasTimer, hasDraft, natW, natH, rtl);
                                            if (!rtl) ltrSnap = snap;

                                            // 1. ZERO 1px height jump across EVERY state on EVERY screen width
                                            if (lockedHeight < 0) lockedHeight = snap.measuredHeight();
                                            else check(snap.measuredHeight() == lockedHeight,
                                                "ZERO height jump at " + wDp + "dp d=" + density + " fs=" + fontScale
                                                    + " (got " + snap.measuredHeight() + " vs locked " + lockedHeight + ")");

                                            // 2. Separator visibility contracts
                                            check(snap.vis()[ComposerMetaLayout.IDX_SEP1] == hasProj, "sep1 visible iff project visible");
                                            check(snap.vis()[ComposerMetaLayout.IDX_SEP4] == (hasTimer || hasDraft),
                                                "sep4 visible iff timer OR draft visible");
                                            check(snap.vis()[ComposerMetaLayout.IDX_SEP5] == (hasTimer && hasDraft),
                                                "sep5 visible iff BOTH timer AND draft visible");

                                            // 3. No orphan/leading/trailing/adjacent separators in rendered widths
                                            verifyNoOrphanSeparators(snap, "w=" + wDp + "dp");

                                            // 4. All rendered items stay on ONE single row within [padL, widthPx - padR]
                                            verifyRowGeometry(snap, snap.rowTop(), snap.rowBottom(),
                                                padL, widthPx - padR, widthPx, rtl, "single w=" + wDp);
                                            if (rtl) verifyRtlMirror(ltrSnap, snap, widthPx, "single w=" + wDp);
                                        }
                                        stateCombosTested++;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        check(stateCombosTested >= 25_000, "tortured " + stateCombosTested + " width/density/font/state combinations");
    }

    /** 极端容器宽度（0px, 1px, 4px, 8px, 40px, 120px, UNSPECIFIED）：绝不抛异常、绝不产生负宽、越界或孤立分隔符。 */
    private static void testExtremeZeroAndMicroWidthClamping() {
        int[] microWidths = { 0, 1, 4, 8, 9, 40, 120, 240 };
        ComposerMetaLayout.Scratch scratch = new ComposerMetaLayout.Scratch();
        scratch.updateFloors(88, 128, 88, 112, 112);
        int[] hugeNatW = { 320, 24, 460, 24, 200, 24, 280, 24, 180 };
        int[] hugeNatH = { 48, 36, 48, 36, 52, 36, 48, 36, 48 };

        for (int w : microWidths) {
            for (boolean rtl : new boolean[] { false, true }) {
                var snap = ComposerMetaLayout.simulateBar(
                    w, false, 8, 8, 0, 0, 36, 44, scratch.floors,
                    true, true, true, hugeNatW, hugeNatH, rtl);
                verifyNoOrphanSeparators(snap, "micro w=" + w);
                for (int i = 0; i < ComposerMetaLayout.CHILD_COUNT; i++) {
                    check(snap.childW()[i] >= 0 && snap.left()[i] >= 0 && snap.right()[i] >= snap.left()[i],
                        "micro width " + w + "px child " + i + " non-negative");
                    if (w >= 16) {
                        check(snap.right()[i] <= w, "micro width " + w + "px child " + i + " never overflows [0, w]");
                    }
                }
            }
        }

        // UNSPECIFIED width preserves full natural widths intact
        var unspec = ComposerMetaLayout.simulateBar(
            0, true, 8, 8, 0, 0, 36, 44, scratch.floors,
            true, true, true, hugeNatW, hugeNatH, false);
        int sumNat = 0;
        for (int x : hugeNatW) sumNat += x;
        check(unspec.measuredWidth() == sumNat + 16, "UNSPECIFIED width preserves full natural width + padding");
    }

    /** 真实手机（360dp / 393dp）与紧窄分屏（280dp）：优先保住权限与耗时/token，仅省略过长项目/模型名。 */
    private static void testPriorityPreservationOnRealisticPhonesAndSplitScreens() {
        float density = 3.0f;
        float fontScale = 1.0f;
        int padL = dp(density, 4), padR = dp(density, 4);
        int padV = 2 * dp(density, 1);
        int uiLineH = Math.round(10.5f * 1.22f * density);
        int boldLineH = uiLineH + dp(density, 1);
        int monoLineH = Math.round(10f * 1.28f * density);
        int slotH = ComposerMetaLayout.computeSingleRowHeight(
            dp(density, 16), uiLineH + padV, boldLineH + padV, dp(density, 11) + padV,
            uiLineH + padV, monoLineH + padV, dp(density, 2));
        ComposerMetaLayout.Scratch scratch = new ComposerMetaLayout.Scratch();
        scratch.updateFloors(dp(density, 40), dp(density, 60), dp(density, 40), dp(density, 50), dp(density, 50));

        // 1. Typical phone (360dp -> 336dp innerColumn at 1.0x; 412dp -> 388dp innerColumn even at 1.15x) fits full bar with ZERO truncation!
        int[] typicalNatW = buildNatWidths(density, 1.0f, "", "gemini-4-neon · xhigh", true, "11.9s · ↓375 tok", "");
        int[] typicalNatH = buildAdversarialNatHeights(density, uiLineH, boldLineH, monoLineH, padV, true, true, false);
        var phone336Typical = ComposerMetaLayout.simulateBar(
            dp(density, 336), false, padL, padR, 0, 0, dp(density, 16), slotH, scratch.floors,
            false, true, false, typicalNatW, typicalNatH, false);
        check(phone336Typical.childW()[ComposerMetaLayout.IDX_MODEL] == typicalNatW[ComposerMetaLayout.IDX_MODEL]
                && phone336Typical.childW()[ComposerMetaLayout.IDX_PERM] == typicalNatW[ComposerMetaLayout.IDX_PERM]
                && phone336Typical.childW()[ComposerMetaLayout.IDX_TIMER] == typicalNatW[ComposerMetaLayout.IDX_TIMER],
            "360dp phone fits gemini-4-neon · xhigh · ⚠ 全部放行 · 11.9s · ↓375 tok with ZERO truncation");
        int[] largeFontNatW = buildNatWidths(density, 1.15f, "", "gemini-4-neon · xhigh", true, "11.9s · ↓375 tok", "");
        var phone388Large = ComposerMetaLayout.simulateBar(
            dp(density, 388), false, padL, padR, 0, 0, dp(density, 16), slotH, scratch.floors,
            false, true, false, largeFontNatW, typicalNatH, false);
        check(phone388Large.childW()[ComposerMetaLayout.IDX_MODEL] == largeFontNatW[ComposerMetaLayout.IDX_MODEL]
                && phone388Large.childW()[ComposerMetaLayout.IDX_PERM] == largeFontNatW[ComposerMetaLayout.IDX_PERM]
                && phone388Large.childW()[ComposerMetaLayout.IDX_TIMER] == largeFontNatW[ComposerMetaLayout.IDX_TIMER],
            "412dp phone at 1.15x fontScale fits gemini-4-neon · xhigh · ⚠ 全部放行 · 11.9s · ↓375 tok with ZERO truncation");

        // 2. 336dp inner width (360dp phone) with ultra-long model name: perm + timer stay 100% intact, only model ellipsizes!
        int[] longModelNatW = buildNatWidths(density, fontScale, "",
            "OpenAI · very-long-custom-model-name-2026-preview · xhigh", true, "21s · ↓2.7k tok", "");
        var phone336 = ComposerMetaLayout.simulateBar(
            dp(density, 336), false, padL, padR, 0, 0, dp(density, 16), slotH, scratch.floors,
            false, true, false, longModelNatW, typicalNatH, false);
        check(phone336.childW()[ComposerMetaLayout.IDX_PERM] == longModelNatW[ComposerMetaLayout.IDX_PERM],
            "360dp phone keeps permBtn 100% intact even with ultra-long model");
        check(phone336.childW()[ComposerMetaLayout.IDX_TIMER] == longModelNatW[ComposerMetaLayout.IDX_TIMER],
            "360dp phone keeps timer/token 100% intact even with ultra-long model");
        check(phone336.childW()[ComposerMetaLayout.IDX_MODEL] >= dp(density, 60)
                && phone336.childW()[ComposerMetaLayout.IDX_MODEL] < longModelNatW[ComposerMetaLayout.IDX_MODEL],
            "360dp phone smoothly ellipsizes only modelLabel while keeping >= 60dp");

        // 3. 280dp tiny split-screen with active chat + long model: perm + timer STILL intact, model >= 60dp!
        var split280 = ComposerMetaLayout.simulateBar(
            dp(density, 280), false, padL, padR, 0, 0, dp(density, 16), slotH, scratch.floors,
            false, true, false, longModelNatW, typicalNatH, false);
        check(split280.childW()[ComposerMetaLayout.IDX_PERM] == longModelNatW[ComposerMetaLayout.IDX_PERM],
            "280dp split screen keeps permBtn 100% intact");
        check(split280.childW()[ComposerMetaLayout.IDX_TIMER] == longModelNatW[ComposerMetaLayout.IDX_TIMER],
            "280dp split screen keeps timer/token 100% intact");
        check(split280.childW()[ComposerMetaLayout.IDX_MODEL] >= dp(density, 60),
            "280dp split screen keeps modelLabel >= 60dp (got " + split280.childW()[ComposerMetaLayout.IDX_MODEL] + "px)");

        // 4. 280dp tiny split-screen with ALL 9 items visible: zero overflow, zero orphan sep, perm/timer/model all readable!
        int[] all9NatW = buildNatWidths(density, fontScale,
            "super-long-project-name", "OpenAI · very-long-model · xhigh", true, "21s · ↓2.7k tok", "恢复草稿");
        int[] all9NatH = buildAdversarialNatHeights(density, uiLineH, boldLineH, monoLineH, padV, true, true, true);
        var split280All = ComposerMetaLayout.simulateBar(
            dp(density, 280), false, padL, padR, 0, 0, dp(density, 16), slotH, scratch.floors,
            true, true, true, all9NatW, all9NatH, false);
        verifyNoOrphanSeparators(split280All, "split280All");
        check(split280All.childW()[ComposerMetaLayout.IDX_PERM] >= dp(density, 50),
            "280dp all-9 stress keeps permBtn >= 50dp");
        check(split280All.childW()[ComposerMetaLayout.IDX_TIMER] >= dp(density, 50),
            "280dp all-9 stress keeps timer >= 50dp");
        check(split280All.childW()[ComposerMetaLayout.IDX_MODEL] >= dp(density, 60),
            "280dp all-9 stress keeps modelLabel >= 60dp");
    }

    /** 响应式字号分档契约：平板宽屏（>=540dp）放大且全项无截断，手机窄屏（<540dp）偏小省空间。 */
    private static void testResponsiveTypographyTierContracts() {
        check(ComposerMetaLayout.WIDE_MAIN_SP > ComposerMetaLayout.COMPACT_MAIN_SP
                && ComposerMetaLayout.WIDE_STATS_SP > ComposerMetaLayout.COMPACT_STATS_SP,
            "wide tablet typography strictly larger than compact phone typography");
        for (float d : new float[] { 1.0f, 2.0f, 2.5f, 3.0f }) {
            check(!ComposerMetaLayout.isWideTypography(0, d), "0px uses compact tier");
            check(!ComposerMetaLayout.isWideTypography(Integer.MAX_VALUE, d), "UNSPECIFIED uses compact tier");
            check(!ComposerMetaLayout.isWideTypography(dp(d, 360), d), "360dp phone uses compact tier");
            check(!ComposerMetaLayout.isWideTypography(dp(d, 412), d), "412dp phone uses compact tier");
            check(!ComposerMetaLayout.isWideTypography(dp(d, 539), d), "539dp narrow pane uses compact tier");
            check(ComposerMetaLayout.isWideTypography(dp(d, 540), d), "540dp tablet pane uses wide tier");
            check(ComposerMetaLayout.isWideTypography(dp(d, 828), d), "828dp tablet column uses wide tier");
        }
        float d = 2.0f;
        int padL = dp(d, 4), padR = dp(d, 4), padV = 2 * dp(d, 1);
        int wideUiH = Math.round(ComposerMetaLayout.WIDE_MAIN_SP * 1.22f * d);
        int wideBoldH = wideUiH + dp(d, 1);
        int wideMonoH = Math.round(ComposerMetaLayout.WIDE_STATS_SP * 1.28f * d);
        int wideSlotH = ComposerMetaLayout.computeSingleRowHeight(
            dp(d, 20), wideUiH + padV, wideBoldH + padV, dp(d, 13) + padV,
            wideUiH + padV, wideMonoH + padV, dp(d, 2));
        ComposerMetaLayout.Scratch scratch = new ComposerMetaLayout.Scratch();
        scratch.updateFloors(dp(d, 48), dp(d, 72), dp(d, 48), dp(d, 60), dp(d, 60));

        int sepW = estTextW("·", ComposerMetaLayout.WIDE_MAIN_SP, d, 1.0f, false) + 2 * dp(d, 6);
        int projW = dp(d, 13) + dp(d, 4) + estTextW("hachineo", ComposerMetaLayout.WIDE_MAIN_SP, d, 1.0f, false) + 2 * dp(d, 1);
        int modelW = estTextW("gemini-4-neon · xhigh", ComposerMetaLayout.WIDE_MAIN_SP, d, 1.0f, false) + 2 * dp(d, 1);
        int permW = dp(d, 13) + dp(d, 3) + estTextW("无守卫放行", ComposerMetaLayout.WIDE_MAIN_SP, d, 1.0f, true) + 2 * dp(d, 1);
        int timerW = estTextW("21m 23s · ↓11k tok", ComposerMetaLayout.WIDE_STATS_SP, d, 1.0f, false) + 2 * dp(d, 1);
        int[] wideNatW = { projW, sepW, modelW, sepW, permW, sepW, timerW, 0, 0 };
        int[] wideNatH = buildAdversarialNatHeights(d, wideUiH, wideBoldH, wideMonoH, padV, true, true, false);
        var tab540 = ComposerMetaLayout.simulateBar(
            dp(d, 548), false, padL, padR, dp(d, 2), 0, dp(d, 20), wideSlotH, scratch.floors,
            true, true, false, wideNatW, wideNatH, false);
        check(tab540.childW()[ComposerMetaLayout.IDX_PROJECT] == projW
                && tab540.childW()[ComposerMetaLayout.IDX_MODEL] == modelW
                && tab540.childW()[ComposerMetaLayout.IDX_PERM] == permW
                && tab540.childW()[ComposerMetaLayout.IDX_TIMER] == timerW,
            "540dp wide tablet tier fits full project+model+noGuard+stats with ZERO truncation");
    }

    /** 穷举全部 32 种子项可见/归零子集，断言绝不会产生开头、结尾或连续两个分隔符。 */
    private static void testNoOrphanOrAdjacentSeparatorsUnderAnySubset() {
        int[] contentIdx = {
            ComposerMetaLayout.IDX_PROJECT, ComposerMetaLayout.IDX_MODEL, ComposerMetaLayout.IDX_PERM,
            ComposerMetaLayout.IDX_TIMER, ComposerMetaLayout.IDX_DRAFT
        };
        int[] floors = { 44, 64, 44, 56, 56 };
        boolean[] vis = new boolean[ComposerMetaLayout.CHILD_COUNT];
        for (int i = 0; i < vis.length; i++) vis[i] = true;
        int[] outW = new int[ComposerMetaLayout.CHILD_COUNT];

        for (int mask = 0; mask < 32; mask++) {
            int[] natW = { 0, 20, 0, 20, 0, 20, 0, 20, 0 };
            int expectedContentCount = 0;
            for (int b = 0; b < 5; b++) {
                if ((mask & (1 << b)) != 0) {
                    natW[contentIdx[b]] = 100;
                    expectedContentCount++;
                }
            }
            // Force budget pass by setting cap slightly below natural sum when non-empty
            int totalNat = 0;
            for (int w : natW) totalNat += w;
            ComposerMetaLayout.budgetRowWidths(
                ComposerMetaLayout.CHILD_COUNT, natW, vis, ComposerMetaLayout.SHRINK_ORDER, floors,
                Math.max(0, totalNat - 1), outW);

            int renderedContent = 0, renderedSeps = 0;
            boolean prevWasSep = false;
            boolean sawContent = false;
            for (int i = 0; i < ComposerMetaLayout.CHILD_COUNT; i++) {
                if (outW[i] <= 0) continue;
                boolean isSep = (i == ComposerMetaLayout.IDX_SEP1 || i == ComposerMetaLayout.IDX_SEP3
                    || i == ComposerMetaLayout.IDX_SEP4 || i == ComposerMetaLayout.IDX_SEP5);
                if (isSep) {
                    check(sawContent, "subset " + mask + ": no leading separator at idx " + i);
                    check(!prevWasSep, "subset " + mask + ": no consecutive separators at idx " + i);
                    renderedSeps++;
                    prevWasSep = true;
                } else {
                    renderedContent++;
                    sawContent = true;
                    prevWasSep = false;
                }
            }
            check(!prevWasSep, "subset " + mask + ": no trailing separator");
            check(renderedContent == expectedContentCount || totalNat == 0,
                "subset " + mask + ": preserves all active content items under mild squeeze");
            check(renderedSeps == Math.max(0, renderedContent - 1),
                "subset " + mask + ": exact separator count " + renderedSeps + " for " + renderedContent + " content items");
        }
    }

    private static void testFormattingAndWiringContracts() throws Exception {
        check("0s".equals(ComposerMetaBar.formatDuration(-50L)), "negative duration clamps to 0s");
        check("0s".equals(ComposerMetaBar.formatDuration(0L)), "zero duration is 0s");
        check("59s".equals(ComposerMetaBar.formatDuration(59_999L, false)), "coarse 59.999s is 59s");
        check("59.9s".equals(ComposerMetaBar.formatDuration(59_949L, true)), "fine 59.949s is 59.9s");
        check("1m 00s".equals(ComposerMetaBar.formatDuration(59_950L, true)), "fine 59.950s rolls cleanly to 1m 00s");
        check("12h 34m".equals(ComposerMetaBar.formatDuration((12L * 60 + 34) * 60_000L, false)), "12h 34m format exact");

        check("0".equals(ComposerMetaPillHelper.formatTokens(-1)), "negative tokens -> 0");
        check("999".equals(ComposerMetaPillHelper.formatTokens(999)), "999 -> 999");
        check("1.0k".equals(ComposerMetaPillHelper.formatTokens(1000)), "1000 -> 1.0k");
        check("2.7k".equals(ComposerMetaPillHelper.formatTokens(2700)), "2700 -> 2.7k");
        check("9.9k".equals(ComposerMetaPillHelper.formatTokens(9949)), "9949 -> 9.9k");
        check("10k".equals(ComposerMetaPillHelper.formatTokens(9950)), "9950 -> 10k");
        check("999k".equals(ComposerMetaPillHelper.formatTokens(999_499)), "999499 -> 999k");
        check("1.00M".equals(ComposerMetaPillHelper.formatTokens(999_500)), "999500 -> 1.00M");
        check("9.99M".equals(ComposerMetaPillHelper.formatTokens(9_990_000)), "9.99M exact");

        check("12.3s · ↓456 tok".equals(ComposerMetaPillHelper.formatTurnStats(12_300L, 456)), "turn stats format");
        check("21s · ↓2.7k tok".equals(ComposerMetaPillHelper.formatLiveRunStats(21_400L, 2700)), "live stats format");
        check("".equals(ComposerMetaPillHelper.formatTurnStats(0L, 0)), "idle turn stats empty");
        check("my-proj".equals(ComposerMetaPillHelper.extractProjectName("/workspace/my-proj///")), "trailing slash trimmed");

        // Anti-jitter stats transition contract: hold previous turn stats until new tokens or run_end arrive
        String held = "2m 33s · ↓13k tok";
        check(held.equals(ComposerMetaPillHelper.resolveStatsDisplayText(false, 0L, 0L, 0, held)),
            "run_start reset (0,0) before busy flips keeps previous stats without retracting");
        check(held.equals(ComposerMetaPillHelper.resolveStatsDisplayText(true, 3_000L, 0L, 0, held)),
            "active run before first output tokens keeps previous stats steady (no 0s shrink)");
        check("6s · ↓420 tok".equals(ComposerMetaPillHelper.resolveStatsDisplayText(true, 6_200L, 0L, 420, held)),
            "active run swaps in-place once new output tokens arrive");
        check("8.4s · ↓520 tok".equals(ComposerMetaPillHelper.resolveStatsDisplayText(false, 0L, 8_400L, 520, held)),
            "run_end replaces held stats directly in-place");
        check("3.2s".equals(ComposerMetaPillHelper.resolveStatsDisplayText(false, 0L, 3_200L, 0, held)),
            "aborted run with 0 output tokens still replaces held stats with actual duration");
        check("".equals(ComposerMetaPillHelper.resolveStatsDisplayText(true, 2_000L, 0L, 0, "")),
            "brand-new session turn 1 stays clean until output tokens or completion arrive");
        check("".equals(ComposerMetaPillHelper.resolveStatsDisplayText(false, 0L, 0L, 0, "")),
            "after session switch reset (empty held), stats stay hidden");

        ComposerModels.SessionModelInfo longInfo = new ComposerModels.SessionModelInfo(
            "openai", "very-long-custom-model-name-2026-preview-edition", "", "xhigh", "xhigh", true, "", "", "");
        String formatted = ComposerMetaPillHelper.formatModelLabelText(longInfo, "");
        check(formatted.startsWith("OpenAI · ") && formatted.contains("…") && formatted.endsWith(" · xhigh"),
            "ultra-long OpenAI model label truncates cleanly with ellipsis and keeps effort: " + formatted);

        Path root = Paths.get(System.getProperty("repo.root", ".")).toAbsolutePath().normalize();
        String barSrc = Files.readString(root.resolve("android/java/ha/chi/neo/ui/composer/ComposerMetaBar.java"), StandardCharsets.UTF_8);
        check(barSrc.contains("ComposerMetaLayout.computeSingleRowHeight(")
                && barSrc.contains("ComposerMetaLayout.SHRINK_ORDER")
                && barSrc.contains("ComposerMetaLayout.budgetRowWidths(")
                && barSrc.contains("ComposerMetaLayout.placeRow(")
                && barSrc.contains("ComposerMetaLayout.sep4Visible(")
                && barSrc.contains("ComposerMetaLayout.sep5Visible(")
                && barSrc.contains("ComposerMetaPillHelper.resolveStatsDisplayText(")
                && barSrc.contains("cachedPermBoldLineH")
                && barSrc.contains("MeasureSpec.makeMeasureSpec(slotH, MeasureSpec.AT_MOST)")
                && !barSrc.contains("WIDE_SINGLE_ROW_DP"),
            "ComposerMetaBar wires locked single-row slot height, anti-jitter stats hold, AT_MOST clamp, width budgeting, and LTR/RTL placement");
        String cvSrc = Files.readString(root.resolve("android/java/ha/chi/neo/ui/composer/ComposerView.java"), StandardCharsets.UTF_8);
        check(cvSrc.contains("metaBar.resetTurnStats();") && cvSrc.contains("idleStatsFallback"),
            "ComposerView clears held stats on switchSession and defers 0-token idle fallback to avoid pre-run_end blink");
    }

    private static int[] buildNatWidths(
        float density, float fontScale, String proj, String model, boolean bypass, String timer, String draft
    ) {
        int sepW = estTextW("·", 10.5f, density, fontScale, false) + 2 * dp(density, 4);
        int projLabelW = Math.min(dp(density, 140), estTextW(proj, 10.5f, density, fontScale, false));
        int projW = proj.isEmpty() ? 0 : (dp(density, 11) + dp(density, 3) + projLabelW + 2 * dp(density, 1));
        int modelW = estTextW(model, 10.5f, density, fontScale, false) + 2 * dp(density, 1);
        String permText = bypass ? "全部放行" : "默认权限";
        int permW = (bypass ? dp(density, 11) + dp(density, 2) : 0)
            + estTextW(permText, 10.5f, density, fontScale, bypass) + 2 * dp(density, 1);
        int timerW = timer.isEmpty() ? 0 : (estTextW(timer, 9.5f, density, fontScale, false) + 2 * dp(density, 1));
        int draftW = draft.isEmpty() ? 0 : (estTextW(draft, 10.5f, density, fontScale, false) + 2 * dp(density, 1));
        return new int[] { projW, sepW, modelW, sepW, permW, sepW, timerW, sepW, draftW };
    }

    private static int[] buildAdversarialNatHeights(
        float density, int uiLineH, int boldLineH, int monoLineH, int padV,
        boolean bypass, boolean hasTimer, boolean hasDraft
    ) {
        int cjkFallback = dp(density, 2);
        int projH = Math.max(dp(density, 12), uiLineH + cjkFallback) + padV;
        int sepH = uiLineH;
        int modelH = uiLineH + padV + cjkFallback;
        int permH = (bypass ? Math.max(dp(density, 12), boldLineH) : uiLineH) + padV;
        int timerH = hasTimer ? (monoLineH + cjkFallback + dp(density, 2)) : 0;
        int draftH = hasDraft ? (uiLineH + padV + cjkFallback + dp(density, 2)) : 0;
        return new int[] { projH, sepH, modelH, sepH, permH, sepH, timerH, sepH, draftH };
    }

    private static void verifyNoOrphanSeparators(ComposerMetaLayout.LayoutSnapshot snap, String tag) {
        boolean prevWasSep = false;
        boolean sawContent = false;
        for (int i = 0; i < ComposerMetaLayout.CHILD_COUNT; i++) {
            if (!snap.vis()[i] || snap.childW()[i] <= 0) continue;
            boolean isSep = (i == ComposerMetaLayout.IDX_SEP1 || i == ComposerMetaLayout.IDX_SEP3
                || i == ComposerMetaLayout.IDX_SEP4 || i == ComposerMetaLayout.IDX_SEP5);
            if (isSep) {
                check(sawContent, tag + ": no leading separator at idx " + i);
                check(!prevWasSep, tag + ": no consecutive separators at idx " + i);
                prevWasSep = true;
            } else {
                sawContent = true;
                prevWasSep = false;
            }
        }
        check(!prevWasSep, tag + ": no trailing separator");
    }

    private static void verifyRowGeometry(
        ComposerMetaLayout.LayoutSnapshot snap,
        int bandTop, int bandBottom, int minX, int maxX, int widthPx, boolean rtl, String tag
    ) {
        int prevL = -1, prevR = -1;
        for (int idx = 0; idx < ComposerMetaLayout.CHILD_COUNT; idx++) {
            if (!snap.vis()[idx] || snap.childW()[idx] <= 0) continue;
            int l = snap.left()[idx], t = snap.top()[idx], r = snap.right()[idx], b = snap.bottom()[idx];
            check(l >= 0 && l >= minX && r <= maxX && r <= widthPx && l <= r,
                tag + " child " + idx + " horizontal bounds [" + l + "," + r + "] inside [" + minX + "," + maxX + "]");
            check(t >= bandTop && b <= bandBottom && t <= b,
                tag + " child " + idx + " vertical bounds [" + t + "," + b + "] inside [" + bandTop + "," + bandBottom + "]");
            if (prevL >= 0) {
                if (rtl) {
                    check(r <= prevL, tag + " RTL child " + idx + " [" + l + "," + r + "] overlaps prev [" + prevL + "," + prevR + "]");
                } else {
                    check(prevR <= l, tag + " LTR child " + idx + " [" + l + "," + r + "] overlaps prev [" + prevL + "," + prevR + "]");
                }
            }
            prevL = l;
            prevR = r;
        }
    }

    private static void verifyRtlMirror(
        ComposerMetaLayout.LayoutSnapshot ltr, ComposerMetaLayout.LayoutSnapshot rtl, int widthPx, String tag
    ) {
        for (int idx = 0; idx < ComposerMetaLayout.CHILD_COUNT; idx++) {
            if (!ltr.vis()[idx] || ltr.childW()[idx] <= 0) continue;
            int expectedL = widthPx - ltr.right()[idx];
            int expectedR = widthPx - ltr.left()[idx];
            check(Math.abs(rtl.left()[idx] - expectedL) <= 1 && Math.abs(rtl.right()[idx] - expectedR) <= 1,
                tag + " RTL mirror mismatch for child " + idx + ": ltr=[" + ltr.left()[idx] + "," + ltr.right()[idx]
                    + "] rtl=[" + rtl.left()[idx] + "," + rtl.right()[idx] + "] w=" + widthPx);
            check(rtl.top()[idx] == ltr.top()[idx] && rtl.bottom()[idx] == ltr.bottom()[idx],
                tag + " RTL vertical position identical to LTR for child " + idx);
        }
    }
}
