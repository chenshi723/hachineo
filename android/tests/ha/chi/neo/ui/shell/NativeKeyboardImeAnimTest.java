package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.chat.core.ChatPaginationController;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 纯 JVM Issue 1 软键盘 120Hz 平移几何与状态机黑盒验收单测（Tier-2 随 sh scripts/java-tests.sh 执行）。
 * 覆盖 SPEC §2.2 / §2.3 / §2.4 全部 9 组契约用例。
 */
public final class NativeKeyboardImeAnimTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(int actual, int expected, String msg) {
        if (actual != expected) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkNear(float actual, float expected, float eps, String msg) {
        if (Float.isNaN(actual) || Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static final class RecordingHost implements NativeKeyboardHelper.ImeAnimController.Host {
        int paddingBottom = 0;
        boolean laidOut = true;
        boolean motionEnabled = true;

        boolean stickingToBottom = true;
        int childCount = 3;
        boolean canScrollUp = false;
        int scrollOffsetPx = 0;
        int lastBottomPx = 412;
        int rvHeightPx = 1400;
        Integer overrideListLiftPx = null;

        Runnable pendingSettle = null;
        int scheduleCalls = 0;
        int cancelCalls = 0;
        long lastScheduleDelayMs = -1L;

        int applyPaddingCalls = 0;
        int translationCalls = 0;
        float lastComposerTy = 0f;
        float lastListTy = 0f;
        final List<float[]> translationHistory = new ArrayList<>();
        final List<Integer> paddingHistory = new ArrayList<>();

        @Override
        public int getPaddingBottom() {
            return paddingBottom;
        }

        @Override
        public boolean isLaidOut() {
            return laidOut;
        }

        @Override
        public boolean isMotionEnabled() {
            return motionEnabled;
        }

        @Override
        public void applyPaddingBottom(int bottom) {
            applyPaddingCalls++;
            paddingBottom = bottom;
            paddingHistory.add(bottom);
        }

        @Override
        public void scheduleSettle(Runnable task, long delayMs) {
            scheduleCalls++;
            lastScheduleDelayMs = delayMs;
            pendingSettle = task;
        }

        @Override
        public void cancelSettle(Runnable task) {
            cancelCalls++;
            if (pendingSettle == task || task == null) {
                pendingSettle = null;
            }
        }

        @Override
        public int computeListLiftPx(int startLift, int endLift) {
            if (overrideListLiftPx != null) return overrideListLiftPx;
            return NativeKeyboardHelper.computeImeListLiftPx(
                startLift, endLift, stickingToBottom, childCount,
                canScrollUp, scrollOffsetPx, lastBottomPx, rvHeightPx);
        }

        @Override
        public void onImeTranslation(float composerTy, float listTy) {
            translationCalls++;
            lastComposerTy = composerTy;
            lastListTy = listTy;
            translationHistory.add(new float[] { composerTy, listTy });
        }

        void runPendingSettle() {
            Runnable task = pendingSettle;
            pendingSettle = null;
            if (task != null) task.run();
        }
    }

    public static void main(String[] args) {
        testShortChatOpenGeometry();
        testCloseGeometryWithoutDoubleSubtraction();
        testSmallScrollOffsetCloseGeometry();
        testStaleListRatioResetAcrossSessions();
        testHyperOsMissingApplyInsetsAndProgressiveBoundsZeroFallback();
        testLateApplyInsetsDoesNotSnapBackToMinusSpan();
        testPreAnimCloseDeferralAndSmoothTransition();
        testNonAnimatedAndUnfollowedApplyInsetsSettle();
        testStaleOnEndIsolation();
        testUnrelatedApplyInsetsStartLiftBetweenPrepareAndStart();
        testInterruptedOpenToCloseReversalBeforeOnEnd();
        testPrePrepareApplyInsetsOnInterruptedOpenToCloseReversal();
        testPhysicsLateApplyInsetsAfterProvisionalClose();
        testPhysicsCloseToOpenReversalBeforePrepare();
        testPhysicsCloseWithinStickBottomSlack();
        testNonImeOnProgressCancelsStaleSettle();
        testStalePreAnimTargetDoesNotPoisonBounds();
        testImeShrinkResizeSingleLayoutWithBoundsZero();
        testAbortedPrepareOnEndMinusOnePreservesPreAnimTarget();
        testColdStartSysBottomSeedAndFoldableProtectedSpace();
        testPartialOverlapInterruptedReversalAndSpringOvershoot();
        testRandomizedPhysicsFuzzer5000Trials();
        testHeightShrinkSyncCompensationHandoffAndStaticContracts();

        System.out.println("PASS NativeKeyboardImeAnimTest (" + passed + " assertions)");
    }

    /** Case 1: 短对话打开几何 + 部分抬升 + 长对话 + 未粘底 + 空列表 */
    private static void testShortChatOpenGeometry() {
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, true, 3, false, 0, 412, 1400), 0,
            "short chat fitting above keyboard needs 0 list lift");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, true, 3, false, 0, 900, 1400), 328,
            "partial overlap open returns exact 900 - (1400 - 828) = 328");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, true, 3, true, 120, 1400, 1400), 828,
            "long chat with canScrollUp=true returns full span 828");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, false, 3, true, 500, 1400, 1400), 0,
            "unstick stickingToBottom=false returns 0");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, true, 0, false, 0, 0, 1400), 0,
            "empty childCount=0 returns 0");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(828, 828, true, 3, true, 500, 1400, 1400), 0,
            "zero span returns 0");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, true, 3, false, 0, 300, 1500), 0,
            "SPEC §2.2 boundary short chat 300 - 672 -> 0");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, true, 3, false, 0, 900, 1500), 228,
            "SPEC §2.2 boundary partial overlap 900 - 672 -> 228");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(0, 828, true, 3, false, 0, 1500, 1500), 828,
            "SPEC §2.2 boundary full overlap 1500 - 672 -> 828");
    }

    /** Case 2: 收起时 rvHeightPx 已是缩高后高度，不得二次减 span */
    private static void testCloseGeometryWithoutDoubleSubtraction() {
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(828, 0, true, 3, false, 0, 412, 572), 0,
            "close geometry on short chat must not double-subtract span from rvHeightPx=572");
    }

    /** Case 3: 微小滚动偏移收起只回退实际 scrollOffsetPx */
    private static void testSmallScrollOffsetCloseGeometry() {
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(828, 0, true, 5, true, 24, 572, 572), 24,
            "small scrollOffsetPx=24 close returns 24 instead of 828");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(828, 0, true, 5, true, 2000, 572, 572), 828,
            "deep scrollOffsetPx=2000 close clamps to span 828");
    }

    /** Case 4: 跨会话切换（长对话 -> 短对话）必须重置残留 listRatio */
    private static void testStaleListRatioResetAcrossSessions() {
        RecordingHost host = new RecordingHost();
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);

        // Session 1: long chat open -> listRatio = 1.0f
        host.paddingBottom = 0;
        host.canScrollUp = true;
        host.lastBottomPx = 1400;
        Object tok1 = new Object();
        ctrl.onPrepare(tok1);
        ctrl.onStart(tok1, 72, 900);
        boolean handled1 = ctrl.onProgress(72, 400, true);
        check(handled1, "long chat onProgress handled");
        checkNear(host.lastComposerTy, -400f, 0.01f, "long chat composerTy=-400");
        checkNear(host.lastListTy, -400f, 0.01f, "long chat listTy=-400 (listRatio=1)");
        ctrl.onEnd(tok1, 828);
        checkEq(host.paddingBottom, 828, "session 1 end sets paddingBottom=828");

        // Switch to Session 2: short chat, paddingBottom reset to 0
        host.paddingBottom = 0;
        host.canScrollUp = false;
        host.lastBottomPx = 412;
        host.rvHeightPx = 1400;
        host.translationHistory.clear();

        // Missing onApplyWindowInsets between onPrepare and onStart
        Object tok2 = new Object();
        ctrl.onPrepare(tok2);
        ctrl.onStart(tok2, 72, 900);

        check(ctrl.onProgress(72, 400, true), "short chat frame 1 handled");
        checkNear(host.lastComposerTy, -400f, 0.01f, "short chat frame 1 composerTy=-400");
        checkNear(host.lastListTy, 0f, 0.001f, "short chat frame 1 listTy must be 0 (no stale listRatio)");
        checkEq(host.paddingBottom, 0, "paddingBottom stays 0 during short chat open");

        check(ctrl.onProgress(72, 828, true), "short chat frame 2 handled");
        checkNear(host.lastComposerTy, -828f, 0.01f, "short chat frame 2 composerTy=-828");
        checkNear(host.lastListTy, 0f, 0.001f, "short chat frame 2 listTy must be 0");
        checkEq(host.paddingBottom, 0, "paddingBottom still 0 before onEnd");

        for (float[] pair : host.translationHistory) {
            checkNear(pair[1], 0f, 0.001f, "every frame listTy in short chat must remain 0");
        }

        ctrl.onEnd(tok2, 828);
        checkNear(host.lastComposerTy, 0f, 0.001f, "onEnd zeroes composerTy");
        checkNear(host.lastListTy, 0f, 0.001f, "onEnd zeroes listTy");
        checkEq(host.paddingBottom, 828, "onEnd lands paddingBottom at 828");
    }

    /** Case 5: HyperOS 缺失 onApplyWindowInsets 时 onStart 与 bounds=(0,0) 渐进 onProgress 兜底 */
    private static void testHyperOsMissingApplyInsetsAndProgressiveBoundsZeroFallback() {
        // Part A: onPrepare -> onStart(72, 900) -> onProgress on short chat
        RecordingHost hostA = new RecordingHost();
        hostA.canScrollUp = false;
        hostA.lastBottomPx = 412;
        hostA.rvHeightPx = 1400;
        NativeKeyboardHelper.ImeAnimController ctrlA = new NativeKeyboardHelper.ImeAnimController(hostA, true);

        Object tokA = new Object();
        ctrlA.onPrepare(tokA);
        ctrlA.onStart(tokA, 72, 900);
        check(ctrlA.onProgress(72, 300, true), "Part A onProgress(300) handled");
        checkNear(hostA.lastComposerTy, -300f, 0.01f, "Part A composerTy tracks -300");
        checkNear(hostA.lastListTy, 0f, 0.001f, "Part A short chat listTy=0");

        // Part B: bounds=(0, 0) progressive monotonic re-evaluation as curLift grows
        RecordingHost hostB = new RecordingHost();
        hostB.canScrollUp = false;
        hostB.lastBottomPx = 900;
        hostB.rvHeightPx = 1400;
        NativeKeyboardHelper.ImeAnimController ctrlB = new NativeKeyboardHelper.ImeAnimController(hostB, true);

        Object tokB = new Object();
        ctrlB.onPrepare(tokB);
        ctrlB.onStart(tokB, 0, 0);

        // curLift=50 -> 1400 - 50 = 1350 > 900 -> listLift=0, listTy=0
        check(ctrlB.onProgress(72, 50, true), "Part B onProgress(50) handled");
        checkNear(hostB.lastComposerTy, -50f, 0.01f, "Part B frame 1 composerTy=-50");
        checkNear(hostB.lastListTy, 0f, 0.001f, "Part B frame 1 listTy=0 while 900 fits in 1350");

        // curLift=828 -> 1400 - 828 = 572 < 900 -> monotonic re-eval -> listLift=328, listTy=-328
        check(ctrlB.onProgress(72, 828, true), "Part B onProgress(828) handled");
        checkNear(hostB.lastComposerTy, -828f, 0.01f, "Part B frame 2 composerTy=-828");
        checkNear(hostB.lastListTy, -328f, 0.1f, "Part B frame 2 listTy monotonically re-evaluates to -328");
    }

    /** Case 6: onProgress 已走后迟到 onApplyInsets 不得倒弹回 -span */
    private static void testLateApplyInsetsDoesNotSnapBackToMinusSpan() {
        RecordingHost host = new RecordingHost();
        host.paddingBottom = 828;
        host.canScrollUp = true;
        host.scrollOffsetPx = 1200;
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);

        // Seed lastSysBottom=72 while already resting at paddingBottom=828
        ctrl.onApplyInsets(72, 828);
        checkEq(host.paddingBottom, 828, "resting padding remains 828");

        Object tok = new Object();
        ctrl.onPrepare(tok);
        ctrl.onStart(tok, 0, 0);

        // Provisional close frame at curLift=400
        check(ctrl.onProgress(72, 400, true), "provisional close onProgress(400) handled");
        checkNear(host.lastComposerTy, -400f, 0.01f, "provisional close emits composerTy=-400");

        // Late onApplyInsets(72, 0) arrives after progressStarted=true
        host.translationHistory.clear();
        ctrl.onApplyInsets(72, 0);
        checkEq(host.paddingBottom, 0, "late close onApplyInsets applies target padding 0");
        check(!host.translationHistory.isEmpty(), "late onApplyInsets updates translation immediately");
        for (float[] pair : host.translationHistory) {
            checkNear(pair[0], -400f, 0.01f, "late onApplyInsets must compute from lastCurLift=400 and never snap back to -828");
        }
        checkNear(host.lastListTy, -400f, 0.01f, "late onApplyInsets keeps listTy at -400");
    }

    /** Case 7: !imeAnimating 时提前到达的 onApplyInsets(lift=0) 延迟落 padding，不闪烁坠落 */
    private static void testPreAnimCloseDeferralAndSmoothTransition() {
        RecordingHost host = new RecordingHost();
        host.paddingBottom = 828;
        host.laidOut = true;
        host.motionEnabled = true;
        host.canScrollUp = true;
        host.scrollOffsetPx = 2000;
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);

        // Pre-anim close onApplyInsets(72, 0) before onPrepare
        ctrl.onApplyInsets(72, 0);
        checkEq(host.paddingBottom, 828, "pre-anim close must NOT drop paddingBottom immediately");
        check(host.pendingSettle != null && host.scheduleCalls == 1, "pre-anim close schedules settleTask");

        // Animation starts: onPrepare -> onStart
        Object tok = new Object();
        ctrl.onPrepare(tok);
        check(host.pendingSettle == null && host.cancelCalls >= 1, "onPrepare cancels settleTask");
        ctrl.onStart(tok, 0, 0);

        checkEq(host.paddingBottom, 0, "onStart consumes preAnimTargetLift=0 and applies closing padding 0");
        checkNear(host.lastComposerTy, -828f, 0.01f, "onStart immediately compensates with composerTy=-828");
        checkNear(host.lastListTy, -828f, 0.01f, "onStart immediately compensates with listTy=-828");

        check(ctrl.onProgress(72, 400, true), "close progress(400) handled");
        checkNear(host.lastComposerTy, -400f, 0.01f, "close progress(400) -> composerTy=-400");
        check(ctrl.onProgress(72, 0, true), "close progress(0) handled");
        checkNear(host.lastComposerTy, 0f, 0.01f, "close progress(0) -> composerTy=0");

        ctrl.onEnd(tok, 0);
        checkNear(host.lastComposerTy, 0f, 0.001f, "close onEnd -> composerTy=0");
        checkNear(host.lastListTy, 0f, 0.001f, "close onEnd -> listTy=0");
        checkEq(host.paddingBottom, 0, "close onEnd -> paddingBottom=0");
    }

    /** Case 8: 关动效立即落位 + 有动效但无后续动画时 settleTask 兜底落位 */
    private static void testNonAnimatedAndUnfollowedApplyInsetsSettle() {
        // Subcase A: !isMotionEnabled applies immediately
        RecordingHost hostOff = new RecordingHost();
        hostOff.paddingBottom = 828;
        hostOff.laidOut = true;
        hostOff.motionEnabled = false;
        NativeKeyboardHelper.ImeAnimController ctrlOff = new NativeKeyboardHelper.ImeAnimController(hostOff, true);

        ctrlOff.onApplyInsets(72, 0);
        checkEq(hostOff.paddingBottom, 0, "!isMotionEnabled applies paddingBottom=0 immediately");
        checkNear(hostOff.lastComposerTy, 0f, 0.001f, "!isMotionEnabled resets composerTy=0");
        checkNear(hostOff.lastListTy, 0f, 0.001f, "!isMotionEnabled resets listTy=0");
        check(hostOff.pendingSettle == null, "!isMotionEnabled does not leave settleTask pending");

        // Subcase B: isMotionEnabled and onPrepare never arrives -> settleTask settles
        RecordingHost hostTimeout = new RecordingHost();
        hostTimeout.paddingBottom = 828;
        hostTimeout.laidOut = true;
        hostTimeout.motionEnabled = true;
        NativeKeyboardHelper.ImeAnimController ctrlTimeout = new NativeKeyboardHelper.ImeAnimController(hostTimeout, true);

        ctrlTimeout.onApplyInsets(72, 0);
        checkEq(hostTimeout.paddingBottom, 828, "deferred before settleTask fires");
        check(hostTimeout.pendingSettle != null, "settleTask scheduled when onPrepare has not arrived");

        hostTimeout.runPendingSettle();
        checkEq(hostTimeout.paddingBottom, 0, "settleTask applies deferred paddingBottom=0");
        checkNear(hostTimeout.lastComposerTy, 0f, 0.001f, "settleTask zeros composerTy");
        checkNear(hostTimeout.lastListTy, 0f, 0.001f, "settleTask zeros listTy");
    }

    /** Case 9: 过期动画 onEnd 不得打断新动画 */
    private static void testStaleOnEndIsolation() {
        RecordingHost host = new RecordingHost();
        host.paddingBottom = 0;
        host.canScrollUp = true;
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);

        Object oldTok = new Object();
        ctrl.onPrepare(oldTok);
        ctrl.onStart(oldTok, 72, 900);
        check(ctrl.onProgress(72, 400, true), "old animation progress handled");

        // New animation supersedes before oldTok ends
        Object newTok = new Object();
        ctrl.onPrepare(newTok);
        ctrl.onStart(newTok, 72, 900);
        check(ctrl.onProgress(72, 200, true), "new animation frame 1 handled");
        checkNear(host.lastComposerTy, -200f, 0.01f, "new animation composerTy=-200");

        int padCallsBeforeStaleEnd = host.applyPaddingCalls;
        int transCallsBeforeStaleEnd = host.translationCalls;
        ctrl.onEnd(oldTok, 0);

        checkEq(host.applyPaddingCalls, padCallsBeforeStaleEnd, "stale onEnd must not apply padding");
        checkEq(host.translationCalls, transCallsBeforeStaleEnd, "stale onEnd must not zero translation");
        check(ctrl.onProgress(72, 500, true), "active new animation still handles onProgress after stale onEnd");
        checkNear(host.lastComposerTy, -500f, 0.01f, "active new animation tracks composerTy=-500");

        ctrl.onEnd(newTok, 828);
        checkEq(host.paddingBottom, 828, "matching newTok onEnd settles paddingBottom=828");
        checkNear(host.lastComposerTy, 0f, 0.001f, "matching newTok onEnd zeros composerTy");
    }

    /** Case 10: onPrepare 与 onStart 之间收到无关的 onApplyInsets(..., startLift) 不得锁死 targetConfirmed */
    private static void testUnrelatedApplyInsetsStartLiftBetweenPrepareAndStart() {
        // Subcase A: Open (startLift=0) receives onApplyInsets(72, 0) between onPrepare and onStart(72, 900)
        RecordingHost hostOpen = new RecordingHost();
        hostOpen.paddingBottom = 0;
        hostOpen.canScrollUp = true;
        hostOpen.childCount = 5;
        NativeKeyboardHelper.ImeAnimController ctrlOpen = new NativeKeyboardHelper.ImeAnimController(hostOpen, true);

        Object a1 = new Object();
        ctrlOpen.onPrepare(a1);
        ctrlOpen.onApplyInsets(72, 0);
        ctrlOpen.onStart(a1, 72, 900);

        check(ctrlOpen.onProgress(72, 400, true), "open after unrelated onApplyInsets(0) handles progress(400)");
        checkNear(hostOpen.lastComposerTy, -400f, 0.01f, "open composerTy=-400");
        checkNear(hostOpen.lastListTy, -400f, 0.01f, "open listTy=-400 (NOT 0f)");

        check(ctrlOpen.onProgress(72, 828, true), "open after unrelated onApplyInsets(0) handles progress(828)");
        checkNear(hostOpen.lastComposerTy, -828f, 0.01f, "open composerTy=-828");
        checkNear(hostOpen.lastListTy, -828f, 0.01f, "open listTy=-828 (NOT 0f)");

        ctrlOpen.onEnd(a1, 828);
        checkEq(hostOpen.paddingBottom, 828, "open onEnd sets paddingBottom=828");
        checkNear(hostOpen.lastComposerTy, 0f, 0.001f, "open onEnd zeros composerTy");
        checkNear(hostOpen.lastListTy, 0f, 0.001f, "open onEnd zeros listTy");

        // Subcase B: Close (startLift=828) receives onApplyInsets(72, 828) between onPrepare and onStart(72, 900)
        RecordingHost hostClose = new RecordingHost();
        hostClose.paddingBottom = 828;
        hostClose.canScrollUp = true;
        hostClose.scrollOffsetPx = 2000;
        hostClose.childCount = 5;
        NativeKeyboardHelper.ImeAnimController ctrlClose = new NativeKeyboardHelper.ImeAnimController(hostClose, true);

        Object a2 = new Object();
        ctrlClose.onPrepare(a2);
        ctrlClose.onApplyInsets(72, 828);
        ctrlClose.onStart(a2, 72, 900);

        check(ctrlClose.onProgress(72, 400, true), "close after unrelated onApplyInsets(828) handles progress(400)");
        checkEq(hostClose.paddingBottom, 0, "close paddingBottom must become 0 (NOT frozen at 828)");
        checkNear(hostClose.lastComposerTy, -400f, 0.01f, "close composerTy=-400 (NOT frozen)");
        checkNear(hostClose.lastListTy, -400f, 0.01f, "close listTy=-400 (NOT 0f)");

        ctrlClose.onEnd(a2, 0);
        checkEq(hostClose.paddingBottom, 0, "close onEnd keeps paddingBottom=0");
        checkNear(hostClose.lastComposerTy, 0f, 0.001f, "close onEnd zeros composerTy");
        checkNear(hostClose.lastListTy, 0f, 0.001f, "close onEnd zeros listTy");
    }

    /** Case 11: 打开中途未 onEnd 即反向收起（onPrepare(a2) 接棒），列表必须平滑回落不得闪跳回 0f */
    private static void testInterruptedOpenToCloseReversalBeforeOnEnd() {
        RecordingHost host = new RecordingHost();
        host.paddingBottom = 0;
        host.canScrollUp = true;
        host.scrollOffsetPx = 2000;
        host.childCount = 5;
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);

        // Open starts and reaches curLift=400 without onEnd
        Object a1 = new Object();
        ctrl.onPrepare(a1);
        ctrl.onStart(a1, 72, 900);
        check(ctrl.onProgress(72, 400, true), "interrupted open progress(400) handled");
        checkNear(host.lastComposerTy, -400f, 0.01f, "open composerTy=-400");
        checkNear(host.lastListTy, -400f, 0.01f, "open listTy=-400");

        // Reversal before onEnd(a1)
        Object a2 = new Object();
        ctrl.onPrepare(a2);
        ctrl.onApplyInsets(72, 0);
        ctrl.onStart(a2, 72, 900);

        check(ctrl.onProgress(72, 350, true), "reversal progress(350) handled");
        checkNear(host.lastComposerTy, -350f, 0.01f, "reversal composerTy=-350");
        checkNear(host.lastListTy, -350f, 0.01f, "reversal listTy=-350 (smooth glide, NOT snapped to 0f)");

        check(ctrl.onProgress(72, 0, true), "reversal progress(0) handled");
        checkNear(host.lastComposerTy, 0f, 0.01f, "reversal progress(0) composerTy=0");
        checkNear(host.lastListTy, 0f, 0.01f, "reversal progress(0) listTy=0");

        ctrl.onEnd(a2, 0);
        checkEq(host.paddingBottom, 0, "reversal onEnd lands paddingBottom=0");
        checkNear(host.lastComposerTy, 0f, 0.001f, "reversal onEnd lands composerTy=0");
        checkNear(host.lastListTy, 0f, 0.001f, "reversal onEnd lands listTy=0");
    }

    /** Case 12: 打开中途未 onEnd 时先来 onApplyInsets(0) 再来 onPrepare(a2)，不得闪跳回 0f 且接棒后平滑收起 */
    private static void testPrePrepareApplyInsetsOnInterruptedOpenToCloseReversal() {
        RecordingHost host = new RecordingHost();
        host.paddingBottom = 0;
        host.canScrollUp = true;
        host.scrollOffsetPx = 2000;
        host.childCount = 5;
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);

        Object a1 = new Object();
        ctrl.onPrepare(a1);
        ctrl.onApplyInsets(72, 828);
        ctrl.onStart(a1, 72, 900);
        check(ctrl.onProgress(72, 400, true), "open progress(400) handled");
        checkNear(host.lastComposerTy, -400f, 0.01f, "open composerTy=-400");
        checkNear(host.lastListTy, -400f, 0.01f, "open listTy=-400");

        // onApplyInsets(72, 0) arrives BEFORE onPrepare(a2)
        ctrl.onApplyInsets(72, 0);
        checkNear(host.lastListTy, -400f, 0.01f, "pre-onPrepare onApplyInsets(0) must keep listTy at -400 (NOT snap to 0f)");
        checkNear(host.lastComposerTy, -400f, 0.01f, "pre-onPrepare onApplyInsets(0) must keep composerTy at -400");

        Object a2 = new Object();
        ctrl.onPrepare(a2);
        ctrl.onStart(a2, 0, 0);

        check(ctrl.onProgress(72, 350, true), "reversal progress(350) handled");
        checkNear(host.lastComposerTy, -350f, 0.01f, "reversal progress(350) composerTy=-350");
        checkNear(host.lastListTy, -350f, 0.01f, "reversal progress(350) listTy=-350 (NOT 0f)");

        check(ctrl.onProgress(72, 0, true), "reversal progress(0) handled");
        checkNear(host.lastComposerTy, 0f, 0.01f, "reversal progress(0) composerTy=0");
        checkNear(host.lastListTy, 0f, 0.01f, "reversal progress(0) listTy=0");

        ctrl.onEnd(a2, 0);
        checkEq(host.paddingBottom, 0, "reversal onEnd lands paddingBottom=0");
        checkNear(host.lastComposerTy, 0f, 0.001f, "reversal onEnd zeros composerTy");
        checkNear(host.lastListTy, 0f, 0.001f, "reversal onEnd zeros listTy");
    }

    /** 带真实 RecyclerView 布局反馈的物理宿主机（applyPaddingBottom 真实增减 rvHeight 与 scrollOffset）。 */
    private static final class PhysicsHost implements NativeKeyboardHelper.ImeAnimController.Host {
        final int fullRvHeight, contentHeight, stickSlackPx;
        int paddingBottom, rvHeight, scrollOffset, layoutCount;
        boolean stickingToBottom, laidOut = true, motionEnabled = true;
        Runnable pendingSettle;
        float composerTy, listTy;

        PhysicsHost(int fullRvHeight, int contentHeight, int initialPad, int initialScroll) {
            this(fullRvHeight, contentHeight, initialPad, initialScroll, 960);
        }

        PhysicsHost(int fullRvHeight, int contentHeight, int initialPad, int initialScroll, int stickSlackPx) {
            this.fullRvHeight = fullRvHeight;
            this.contentHeight = contentHeight;
            this.stickSlackPx = stickSlackPx;
            this.paddingBottom = initialPad;
            this.rvHeight = Math.max(0, fullRvHeight - initialPad);
            this.scrollOffset = Math.max(0, Math.min(maxScroll(), initialScroll));
            updateStick();
        }

        int maxScroll() { return Math.max(0, contentHeight - rvHeight); }
        int remainingBelow() { return Math.max(0, maxScroll() - scrollOffset); }
        boolean canScrollUp() { return scrollOffset > 0; }
        int lastBottomPx() { return Math.max(0, contentHeight - scrollOffset); }
        float visualLastBottomY() { return lastBottomPx() + listTy; }
        float visualComposerLift() { return paddingBottom - composerTy; }
        void updateStick() { stickingToBottom = remainingBelow() <= stickSlackPx; }

        @Override public int getPaddingBottom() { return paddingBottom; }
        @Override public boolean isLaidOut() { return laidOut; }
        @Override public boolean isMotionEnabled() { return motionEnabled; }
        @Override public void applyPaddingBottom(int bottom) {
            if (bottom == paddingBottom) return;
            int oldH = rvHeight;
            paddingBottom = bottom;
            rvHeight = Math.max(0, fullRvHeight - bottom);
            layoutCount++;
            if (rvHeight < oldH) {
                // 模拟真实 RecyclerView.dispatchLayoutStep3(): onLayout 内先派发 onScrolled(0, 0, inLayout=true)
                if (!ChatPaginationController.shouldIgnoreLayoutZeroScroll(0, 0, true)) updateStick();
                int dy = ChatPaginationController.computeHeightShrinkScrollDy(
                    rvHeight, oldH, stickingToBottom, contentHeight > 0 ? 5 : 0);
                if (dy > 0) scrollOffset = Math.min(maxScroll(), scrollOffset + dy);
                else scrollOffset = Math.min(scrollOffset, maxScroll());
            } else if (rvHeight > oldH && scrollOffset > maxScroll()) scrollOffset = maxScroll();
            updateStick();
        }
        @Override public void scheduleSettle(Runnable task, long delayMs) { pendingSettle = task; }
        @Override public void cancelSettle(Runnable task) { if (pendingSettle == task || task == null) pendingSettle = null; }
        @Override public int computeListLiftPx(int startLift, int endLift) {
            return NativeKeyboardHelper.computeImeListLiftPx(startLift, endLift, stickingToBottom,
                contentHeight > 0 ? 5 : 0, canScrollUp(), scrollOffset, remainingBelow(), lastBottomPx(), rvHeight);
        }
        @Override public void onImeTranslation(float cTy, float lTy) { composerTy = cTy; listTy = lTy; }
        void fireSettleIfPending() { Runnable r = pendingSettle; pendingSettle = null; if (r != null) r.run(); }
    }

    /** Case 13 (P0-2): 临时收起触发真实 RV 撑高后，迟到 onApplyInsets(0) 不得重算 listRatio 导致半路暴跳 */
    private static void testPhysicsLateApplyInsetsAfterProvisionalClose() {
        PhysicsHost host = new PhysicsHost(1400, 1072, 828, 500);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        ctrl.onApplyInsets(72, 828);
        Object tok = new Object();
        ctrl.onPrepare(tok, 72);
        ctrl.onStart(tok, 0, 0, 72);
        ctrl.onProgress(72, 700, true);
        checkEq(host.paddingBottom, 0, "provisional close applies pad=0");
        checkEq(host.scrollOffset, 0, "real RV layout zeroed scrollOffset after growing");
        ctrl.onProgress(72, 400, true);
        float visBefore = host.visualLastBottomY();
        float listTyBefore = host.listTy;
        ctrl.onApplyInsets(72, 0);
        checkNear(host.visualLastBottomY(), visBefore, 0.05f, "late onApplyInsets(0) must not snap visual list Y");
        checkNear(host.listTy, listTyBefore, 0.05f, "late onApplyInsets(0) preserves locked listRatio");
    }

    /** Case 14 (P0-1): 关->开中途反向打断（onApplyInsets(828) 先于 onPrepare(a2)）输入框与列表不得瞬移 */
    private static void testPhysicsCloseToOpenReversalBeforePrepare() {
        PhysicsHost host = new PhysicsHost(1400, 3000, 828, 2428);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        ctrl.onApplyInsets(72, 828);
        Object a1 = new Object();
        ctrl.onPrepare(a1, 72);
        ctrl.onApplyInsets(72, 0);
        ctrl.onStart(a1, 72, 900, 72);
        ctrl.onProgress(72, 400, true);
        checkNear(host.visualComposerLift(), 400f, 0.01f, "mid-close visual lift=400");
        ctrl.onApplyInsets(72, 828);
        checkNear(host.visualComposerLift(), 400f, 0.01f, "close->open reversal keeps visual lift at 400");
        checkNear(host.listTy, -400f, 0.01f, "close->open reversal keeps listTy at -400");
        ctrl.onProgress(72, 450, true);
        checkNear(host.visualComposerLift(), 450f, 0.01f, "reopening frame tracks visual lift=450");
        checkNear(host.listTy, -450f, 0.01f, "reopening frame tracks listTy=-450");
    }

    /** Case 15 (P0-3): 上滑 600px/900px 仍在 320dp 贴底容差内收键盘，扣除 remainingBelowPx 零倒跳 */
    private static void testPhysicsCloseWithinStickBottomSlack() {
        PhysicsHost host = new PhysicsHost(1400, 3000, 828, 1828); // remainingBelow=600 <= 960
        float contentTopBefore = -host.scrollOffset + host.listTy;
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        ctrl.onApplyInsets(72, 828);
        Object tok = new Object();
        ctrl.onPrepare(tok, 72);
        ctrl.onApplyInsets(72, 0);
        float contentTopAfter = -host.scrollOffset + host.listTy;
        checkNear(host.listTy, -228f, 0.05f, "scrolled up 600px close only compensates 828-600=228px");
        checkNear(contentTopAfter, contentTopBefore, 0.05f, "frame-1 visual list jump is 0px");
        checkEq(NativeKeyboardHelper.computeImeListLiftPx(828, 0, true, 5, true, 1528, 900, 1472, 572), 0,
            "remainingBelow=900 >= span=828 needs 0 list lift on close");
    }

    /** Case 16 (P1-1): 非 IME onProgress 必须取消过期 settleTask，防止 80ms 后踩坏 paddingBottom */
    private static void testNonImeOnProgressCancelsStaleSettle() {
        PhysicsHost host = new PhysicsHost(1400, 2000, 828, 1428);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        ctrl.onApplyInsets(72, 0);
        check(host.pendingSettle != null, "pre-anim close armed settleTask");
        ctrl.onProgress(72, 828, false);
        check(host.pendingSettle == null, "non-IME onProgress cancelled stale settleTask");
        host.fireSettleIfPending();
        checkEq(host.paddingBottom, 828, "paddingBottom remains 828 after non-IME progress");
    }

    /** Case 17 (P1-2): 过期 preAnimTargetLift=0 与真实 bounds=(900,1052) 冲突时必须服从真实 bounds */
    private static void testStalePreAnimTargetDoesNotPoisonBounds() {
        PhysicsHost host = new PhysicsHost(1400, 3000, 828, 2428);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        ctrl.onApplyInsets(72, 0);
        Object tok = new Object();
        ctrl.onPrepare(tok, 72);
        ctrl.onStart(tok, 900, 1052, 72);
        ctrl.onProgress(72, 900, true);
        checkEq(host.paddingBottom, 828, "828->980 expansion keeps paddingBottom at 828");
        checkNear(host.visualComposerLift(), 900f, 0.01f, "828->980 expansion tracks visual lift=900");
    }

    /** Case 18 (P1-3): 键盘变矮 980->828 在 bounds=(0,0)+迟到 onApplyInsets 下最多 1 次重排且视觉连续 */
    private static void testImeShrinkResizeSingleLayoutWithBoundsZero() {
        PhysicsHost host = new PhysicsHost(1400, 3000, 980, 2580);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        ctrl.onApplyInsets(72, 980);
        int layoutsBefore = host.layoutCount;
        Object tok = new Object();
        ctrl.onPrepare(tok, 72);
        ctrl.onStart(tok, 0, 0, 72);
        ctrl.onProgress(72, 940, true);
        checkNear(host.visualComposerLift(), 940f, 0.01f, "shrink@940 tracks visual lift=940");
        ctrl.onApplyInsets(72, 828);
        checkEq(host.layoutCount - layoutsBefore, 1, "late onApplyInsets(828) causes zero second relayout");
        ctrl.onProgress(72, 860, true);
        checkNear(host.visualComposerLift(), 860f, 0.01f, "shrink@860 tracks visual lift=860");
        ctrl.onEnd(tok, 828);
        checkEq(host.paddingBottom, 828, "shrink onEnd settles to 828");
    }

    /** Case 19 (P1-4): 预动画 onApplyInsets(0) 后 onPrepare 被中止（onEnd(-1)）不得丢失目标 0 */
    private static void testAbortedPrepareOnEndMinusOnePreservesPreAnimTarget() {
        PhysicsHost host = new PhysicsHost(1400, 2000, 828, 1428);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        ctrl.onApplyInsets(72, 0);
        Object tok = new Object();
        ctrl.onPrepare(tok, 72);
        ctrl.onEnd(tok, -1);
        checkEq(host.paddingBottom, 0, "aborted onEnd(-1) still settles deferred preAnimTargetLift=0");
    }

    /** Case 20 (P2-1 & P1-6): 冷启动 sysBottom 种子 + 折叠屏底部留白有效跨度换算 */
    private static void testColdStartSysBottomSeedAndFoldableProtectedSpace() {
        PhysicsHost host = new PhysicsHost(1400, 800, 0, 0);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        Object tok = new Object();
        ctrl.onPrepare(tok, 72);
        ctrl.onStart(tok, 72, 900, 72);
        ctrl.onProgress(72, 828, true);
        checkNear(host.listTy, -228f, 0.5f, "cold-start sysBottom=72 yields exact partial overlap -228");

        // Foldable tabletop: below=400, open 0->828 (effSpan=428), rvHeight=1400, lastBottom=1100 -> effLift=128
        int effShort = NativeKeyboardHelper.computeImeListLiftPx(0, 428, true, 3, false, 0, 0, 800, 1400);
        checkEq(effShort, 0, "foldable short chat below 972 needs 0 effective lift");
        int effPart = NativeKeyboardHelper.computeImeListLiftPx(0, 428, true, 3, false, 0, 0, 1100, 1400);
        checkEq(effPart, 128, "foldable partial chat 1100 - 972 = 128");
        int scaled = NativeKeyboardHelper.scaleListLiftForProtectedSpace(0, 828, 400, effPart);
        float ratio = scaled / 828f;
        float finalListTy = (-828f * ratio) * (428f / 828f);
        checkNear(finalListTy, -128f, 1.0f, "foldable scaled listTy lands on exact -128 after protectedBelowChat deduction");
    }

    /** Case 21: 部分重叠对话中断反向（bounds=(0,0)）与 HyperOS 弹簧过冲回弹 */
    private static void testPartialOverlapInterruptedReversalAndSpringOvershoot() {
        PhysicsHost host = new PhysicsHost(1400, 900, 0, 0);
        NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
        Object a1 = new Object();
        ctrl.onPrepare(a1, 72);
        ctrl.onApplyInsets(72, 828);
        ctrl.onStart(a1, 72, 900, 72);
        ctrl.onProgress(72, 400, true);
        float expectedRatio = 328f / 828f;
        checkNear(host.listTy, -400f * expectedRatio, 0.5f, "partial open@400 listTy");
        ctrl.onApplyInsets(72, 0);
        Object a2 = new Object();
        ctrl.onPrepare(a2, 72);
        ctrl.onStart(a2, 0, 0, 72);
        ctrl.onProgress(72, 350, true);
        checkNear(host.listTy, -350f * expectedRatio, 0.5f, "partial interrupted reversal glides smoothly without snapping to 0");
        ctrl.onEnd(a2, 0);

        // Spring overshoot on open: 828 -> 860 -> 828
        Object a3 = new Object();
        ctrl.onPrepare(a3, 72);
        ctrl.onApplyInsets(72, 828);
        ctrl.onStart(a3, 72, 900, 72);
        ctrl.onProgress(72, 860, true);
        checkNear(host.visualComposerLift(), 860f, 0.01f, "spring overshoot@860 tracks composer lift=860");
        ctrl.onProgress(72, 828, true);
        checkNear(host.visualComposerLift(), 828f, 0.01f, "spring rebound@828 tracks composer lift=828");
        ctrl.onEnd(a3, 828);
        checkEq(host.paddingBottom, 828, "spring overshoot settles cleanly at 828");
    }

    /** Case 22: 5,000 轮随机物理状态机 Fuzzer（验证零输入框瞬移、短对话零误抬、结束必归零） */
    private static void testRandomizedPhysicsFuzzer5000Trials() {
        Random rng = new Random(20261210L);
        int composerViolations = 0, shortChatViolations = 0, stuckEndViolations = 0;
        for (int trial = 0; trial < 5000; trial++) {
            int fullH = 1400, scenario = rng.nextInt(4), sysB = 72;
            int contentH = scenario == 0 ? 350 : (scenario == 1 ? 850 : 3000);
            int initPad = rng.nextBoolean() ? 0 : 828;
            int maxS = Math.max(0, contentH - (fullH - initPad));
            int initScroll = scenario == 3 ? Math.max(0, maxS - 400) : maxS;
            PhysicsHost host = new PhysicsHost(fullH, contentH, initPad, initScroll);
            NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
            ctrl.onApplyInsets(sysB, initPad);
            int realIme = initPad, targetIme = initPad;
            Object tok = null;
            for (int step = 0; step < 12; step++) {
                int ev = rng.nextInt(7);
                if (ev == 0) {
                    int[] choices = { 0, 828, 980 };
                    targetIme = choices[rng.nextInt(choices.length)];
                    if (rng.nextBoolean()) ctrl.onApplyInsets(sysB, targetIme);
                    tok = new Object();
                    ctrl.onPrepare(tok, sysB);
                    if (rng.nextBoolean()) ctrl.onApplyInsets(sysB, targetIme);
                    boolean zeroB = rng.nextBoolean();
                    ctrl.onStart(tok, zeroB ? 0 : Math.min(realIme, targetIme) + sysB,
                        zeroB ? 0 : Math.max(realIme, targetIme) + sysB, sysB);
                } else if (ev == 1 && tok != null) {
                    realIme = (realIme + targetIme) / 2;
                    ctrl.onProgress(sysB, realIme, true);
                    if (Math.abs(host.visualComposerLift() - realIme) > 1f) composerViolations++;
                    if (scenario == 0 && Math.abs(host.listTy) > 0.5f) shortChatViolations++;
                } else if (ev == 2) {
                    targetIme = rng.nextInt(3) == 0 ? 0 : (rng.nextBoolean() ? 828 : 980);
                    ctrl.onApplyInsets(sysB, targetIme);
                } else if (ev == 3 && tok != null) {
                    realIme = targetIme;
                    ctrl.onEnd(tok, realIme);
                    tok = null;
                    if (host.paddingBottom != realIme || host.composerTy != 0f || host.listTy != 0f) stuckEndViolations++;
                } else if (ev == 4) {
                    host.fireSettleIfPending();
                } else if (ev == 5) {
                    ctrl.onProgress(sysB, realIme, false);
                } else {
                    ctrl.onEnd(new Object(), 0);
                }
            }
        }
        checkEq(composerViolations, 0, "5000-trial physics fuzzer has 0 composer visual-lift violations");
        checkEq(shortChatViolations, 0, "5000-trial physics fuzzer has 0 short-chat listTy violations");
        checkEq(stuckEndViolations, 0, "5000-trial physics fuzzer has 0 stuck post-onEnd violations");
    }

    /** Case 23: onEnd 高度收缩同步 scrollBy 零跳变交接（含 320dp 容差内保留残余偏移）与静态防回归契约 */
    private static void testHeightShrinkSyncCompensationHandoffAndStaticContracts() {
        check(ChatPaginationController.shouldIgnoreLayoutZeroScroll(0, 0, true),
            "dispatchLayoutStep3 (0,0) while inLayout must be ignored so stickToBottom survives until OnLayoutChangeListener");
        check(!ChatPaginationController.shouldIgnoreLayoutZeroScroll(0, 0, false),
            "(0,0) outside layout still updates stick state");
        check(!ChatPaginationController.shouldIgnoreLayoutZeroScroll(0, 810, true),
            "synchronous scrollBy(0, 810) inside OnLayoutChangeListener must NOT be ignored");
        check(!ChatPaginationController.shouldIgnoreLayoutZeroScroll(0, -10, true),
            "upward scroll must NOT be ignored");

        checkEq(ChatPaginationController.computeHeightShrinkScrollDy(1090, 1900, true, 12), 810,
            "shrink 1900->1090 while sticking returns exact 810");
        checkEq(ChatPaginationController.computeHeightShrinkScrollDy(1090, 1900, false, 12), 0,
            "shrink while not sticking returns 0");
        checkEq(ChatPaginationController.computeHeightShrinkScrollDy(1900, 1090, true, 12), 0,
            "grow 1090->1900 returns 0");
        checkEq(ChatPaginationController.computeHeightShrinkScrollDy(1090, 1090, true, 12), 0,
            "unchanged height returns 0");
        checkEq(ChatPaginationController.computeHeightShrinkScrollDy(1090, 1900, true, 0), 0,
            "empty adapter returns 0");
        checkEq(ChatPaginationController.computeHeightShrinkScrollDy(-1, 1900, true, 12), 0,
            "negative newH returns 0");

        // Five open-animation handoff cases: visualLastBottomY before onEnd MUST match after onEnd to 0.0px
        int[][] cases = {
            // { fullH, contentH, initialScroll, imeLift, stickSlackPx }
            { 1900, 3800, 1900, 810, 720 }, // long chat at exact bottom with imeLift (810) > stickSlackPx (720 = 320dp@2.25x)
            { 1900, 3800, 1700, 810, 720 }, // long chat scrolled up 200px within 320dp slack
            { 1400, 900, 0, 828, 720 },     // partial-overlap short chat
            { 1400, 400, 0, 828, 720 },     // very short chat above keyboard
            { 1900, 4000, 300, 810, 720 }   // unstuck scrolled-up chat (remainingBelow > 720)
        };
        for (int idx = 0; idx < cases.length; idx++) {
            int[] c = cases[idx];
            PhysicsHost host = new PhysicsHost(c[0], c[1], 0, c[2], c[4]);
            NativeKeyboardHelper.ImeAnimController ctrl = new NativeKeyboardHelper.ImeAnimController(host, true);
            ctrl.onApplyInsets(0, 0);
            Object tok = new Object();
            ctrl.onPrepare(tok, 0);
            ctrl.onApplyInsets(0, c[3]);
            ctrl.onStart(tok, 0, c[3], 0);
            ctrl.onProgress(0, c[3] / 2, true);
            ctrl.onProgress(0, c[3], true);
            float visBeforeEnd = host.visualLastBottomY();
            float compBeforeEnd = host.visualComposerLift();
            int remBeforeEnd = host.remainingBelow();
            ctrl.onEnd(tok, c[3]);
            checkNear(host.visualLastBottomY(), visBeforeEnd, 0.5f,
                "open handoff case " + idx + " must preserve exact visualLastBottomY at onEnd (0px jump)");
            checkNear(host.visualComposerLift(), compBeforeEnd, 0.5f,
                "open handoff case " + idx + " must preserve exact visualComposerLift at onEnd");
            if (idx == 1) {
                checkEq(host.remainingBelow(), remBeforeEnd,
                    "scrolled-up within 320dp slack preserves exact remainingBelow after scrollBy(0, deltaH)");
            }
        }

        // Static contracts preventing AOSP View.layout() swallowed requestLayout regression & drawer pop-in
        String root = System.getProperty("repo.root", ".");
        try {
            String layoutHelper = Files.readString(
                Path.of(root, "android/java/ha/chi/neo/ui/shell/NativeChatLayoutHelper.java"), StandardCharsets.UTF_8);
            int lcIdx = layoutHelper.indexOf("addOnLayoutChangeListener");
            check(lcIdx >= 0, "NativeChatLayoutHelper registers addOnLayoutChangeListener");
            String lcSlice = layoutHelper.substring(lcIdx, Math.min(layoutHelper.length(), lcIdx + 420));
            check(lcSlice.contains("compensateHeightShrink"),
                "NativeChatLayoutHelper uses synchronous compensateHeightShrink on height shrink");
            check(!lcSlice.contains("scrollToBottomImmediate"),
                "NativeChatLayoutHelper must NOT call scrollToBottomImmediate inside OnLayoutChangeListener");

            String pagination = Files.readString(
                Path.of(root, "android/java/ha/chi/neo/ui/chat/core/ChatPaginationController.java"), StandardCharsets.UTF_8);
            check(pagination.contains("recyclerView.scrollBy(0, deltaPx)"),
                "ChatPaginationController.compensateHeightShrink scrolls synchronously via scrollBy");
            check(pagination.contains("shouldIgnoreLayoutZeroScroll(dx, dy, rv.isInLayout())"),
                "ChatPaginationController.onScrolled ignores dispatchLayoutStep3 (0,0) during layout");
            check(pagination.contains("recyclerView.isInLayout()"),
                "ChatPaginationController.scrollToBottomImmediate guards isInLayout requestLayout");

            String shell = Files.readString(
                Path.of(root, "android/java/ha/chi/neo/ui/shell/NativeWorkspaceShell.java"), StandardCharsets.UTF_8);
            check(shell.contains("drawerView.setImeFooterTranslationY(composerTy)"),
                "NativeWorkspaceShell translates docked drawer account footer with IME animation");

            String footer = Files.readString(
                Path.of(root, "android/java/ha/chi/neo/ui/drawer/DrawerAccountFooter.java"), StandardCharsets.UTF_8);
            check(footer.contains("setImeTranslationY") && footer.contains("theme.tokens.bg2"),
                "DrawerAccountFooter paints opaque bg2 backdrop while translating over drawer list");

            // Welcome empty state ("有什么可以帮你？") centered in listHost must track 0.5 * overlayTy for 0px jump on open/close handoff
            checkNear(NativeChatView.computeWelcomeImeTranslationY(0f), 0f, 0.0001f,
                "welcome IME ty at 0 returns 0");
            check(Float.floatToRawIntBits(NativeChatView.computeWelcomeImeTranslationY(-0.0f)) == Float.floatToRawIntBits(0f),
                "welcome IME ty normalizes -0.0f to +0.0f");
            checkNear(NativeChatView.computeWelcomeImeTranslationY(-270f), -135f, 0.0001f,
                "welcome IME ty tracks exact half of composer lift (-270 -> -135)");
            float listH = 1200f, boxH = 80f, lift = 540f;
            float centerBefore = (listH - boxH) * 0.5f;
            float centerVisualAtEndOfAnim = centerBefore + NativeChatView.computeWelcomeImeTranslationY(-lift);
            float centerAfterLayout = ((listH - lift) - boxH) * 0.5f;
            checkNear(centerVisualAtEndOfAnim, centerAfterLayout, 0.001f,
                "welcome Gravity.CENTER visual Y before onEnd matches post-padding layout Y with 0px jump");

            String chatViewSrc = Files.readString(
                Path.of(root, "android/java/ha/chi/neo/ui/shell/NativeChatView.java"), StandardCharsets.UTF_8);
            String chatChromeSrc = Files.readString(
                Path.of(root, "android/java/ha/chi/neo/ui/shell/NativeChatChrome.java"), StandardCharsets.UTF_8);
            String welcomeSrc = Files.readString(
                Path.of(root, "android/java/ha/chi/neo/ui/shell/NativeWelcomeHelper.java"), StandardCharsets.UTF_8);
            check(chatViewSrc.contains("chrome.setWelcomeImeTranslationY(computeWelcomeImeTranslationY(overlayTy))"),
                "NativeChatView.setImeTranslationY forwards half-lift translation to welcome overlay");
            check(chatChromeSrc.contains("welcomeHelper.setImeTranslationY(ty)"),
                "NativeChatChrome forwards welcome IME translation to NativeWelcomeHelper");
            check(welcomeSrc.contains("centerBox.setTranslationY(ty)"),
                "NativeWelcomeHelper applies IME translationY to centered welcome box");
        } catch (Exception e) {
            throw new AssertionError("Failed to read source files for static contract check: " + e.getMessage(), e);
        }
    }
}
