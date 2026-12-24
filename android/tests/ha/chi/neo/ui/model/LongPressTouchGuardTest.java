package ha.chi.neo.ui.model;

import ha.chi.neo.ui.model.LongPressTouchGuard.CancelResult;
import ha.chi.neo.ui.model.LongPressTouchGuard.DownResult;
import ha.chi.neo.ui.model.LongPressTouchGuard.MoveResult;
import ha.chi.neo.ui.model.LongPressTouchGuard.TimeoutResult;
import ha.chi.neo.ui.model.LongPressTouchGuard.UpResult;

/**
 * 纯 JVM 单元测试：
 * 覆盖长按延迟截屏手势防误触状态机（长按触发、短按不触发、微抖容忍、滑出边界取消、超 touchSlop 取消、cancel/detach 取消）。
 */
public final class LongPressTouchGuardTest {
    private static int passed;
    private static int failed;

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + msg);
        }
    }

    public static void main(String[] args) {
        testLongPressFireAndShortPress();
        testLongPressMoveOutOfBoundsAndSlop();
        testLongPressCancelDetachAndGenerationIsolation();

        if (failed > 0) {
            throw new AssertionError("LongPressTouchGuardTest failed: " + failed + " / " + (passed + failed));
        }
        System.out.println("PASS LongPressTouchGuardTest (" + passed + " assertions)");
    }

    private static void testLongPressFireAndShortPress() {
        LongPressTouchGuard g = new LongPressTouchGuard(24f);

        // Long press with minor finger jitter <= touchSlop fires and consumes UP click
        DownResult d1 = g.onDown(50f, 50f);
        check(d1.scheduleHold() && g.isTracking(), "onDown schedules hold and starts tracking");
        MoveResult jitter = g.onMove(60f, 58f, 100f, 100f); // dist ~ 12.8 <= 24
        check(!jitter.cancelHold() && !jitter.clearPressed() && g.isTracking(),
            "small jitter inside bounds and within touchSlop does not cancel hold");
        TimeoutResult t1 = g.onTimeout(d1.generation());
        check(t1.fireLongPress() && g.isLongPressTriggered() && !g.isTracking(),
            "timeout with matching generation fires long press");
        UpResult u1 = g.onUp();
        check(u1.cancelHold() && u1.consumeClick() && u1.clearPressed() && !g.isLongPressTriggered(),
            "onUp after long press consumes click and clears pressed state");

        // Short press releases before timeout -> does not fire long press, allows normal click
        DownResult d2 = g.onDown(40f, 40f);
        UpResult u2 = g.onUp();
        check(u2.cancelHold() && !u2.consumeClick() && !u2.clearPressed(),
            "short press cancels hold and lets normal click pass through");
        check(!g.onTimeout(d2.generation()).fireLongPress(),
            "late timeout after short press is ignored");
    }

    private static void testLongPressMoveOutOfBoundsAndSlop() {
        LongPressTouchGuard g = new LongPressTouchGuard(24f);

        // Slide outside right edge (even if delta < slop!) cancels immediately
        DownResult dRight = g.onDown(95f, 50f);
        MoveResult mRight = g.onMove(102f, 50f, 100f, 100f);
        check(mRight.cancelHold() && mRight.clearPressed() && g.isCancelled() && !g.isTracking(),
            "sliding past right edge cancels hold and clears pressed state");
        check(!g.onTimeout(dRight.generation()).fireLongPress(),
            "timeout after right-edge slide-out does not fire");
        UpResult uRight = g.onUp();
        check(uRight.consumeClick() && uRight.clearPressed(),
            "UP after slide-out suppresses accidental instant click");

        // Slide outside left / top / bottom edges
        g.onDown(5f, 50f);
        check(g.onMove(-1f, 50f, 100f, 100f).cancelHold(), "left-edge slide-out cancels hold");
        g.onUp();

        g.onDown(50f, 5f);
        check(g.onMove(50f, -2f, 100f, 100f).cancelHold(), "top-edge slide-out cancels hold");
        g.onUp();

        g.onDown(50f, 95f);
        check(g.onMove(50f, 101f, 100f, 100f).cancelHold(), "bottom-edge slide-out cancels hold");
        g.onUp();

        // Stay inside large tile but move > touchSlop (e.g. 25px > 24px) cancels immediately
        DownResult dSlop = g.onDown(50f, 50f);
        MoveResult mSlop = g.onMove(75f, 50f, 200f, 200f);
        check(mSlop.cancelHold() && mSlop.clearPressed() && g.isCancelled(),
            "moving beyond touchSlop inside bounds cancels hold and clears pressed state");
        check(!g.onTimeout(dSlop.generation()).fireLongPress(),
            "timeout after exceeding touchSlop does not fire");
        // Subsequent moves after cancellation do not re-trigger
        check(!g.onMove(80f, 50f, 200f, 200f).cancelHold(),
            "further move after cancellation is idempotent no-op");
        UpResult uSlop = g.onUp();
        check(uSlop.consumeClick() && uSlop.clearPressed(),
            "UP after slop cancellation suppresses accidental click");
    }

    private static void testLongPressCancelDetachAndGenerationIsolation() {
        LongPressTouchGuard g = new LongPressTouchGuard(16f);

        // ACTION_CANCEL cancels hold & clears pressed
        DownResult dCancel = g.onDown(30f, 30f);
        CancelResult c1 = g.onCancel();
        check(c1.cancelHold() && c1.clearPressed() && !g.isTracking(),
            "ACTION_CANCEL cancels hold and resets pressed state");
        check(!g.onTimeout(dCancel.generation()).fireLongPress(),
            "stale timeout after ACTION_CANCEL is ignored");

        // View detach / popup dismiss cancels hold & prevents delayed trigger
        DownResult dDetach = g.onDown(30f, 30f);
        CancelResult c2 = g.onDetach();
        check(c2.cancelHold() && c2.clearPressed() && !g.isTracking(),
            "detach/dismiss cancels hold and resets pressed state");
        check(!g.onTimeout(dDetach.generation()).fireLongPress(),
            "stale timeout after detach/dismiss is ignored");

        // Rapid second down invalidates first down's timer generation
        DownResult dOld = g.onDown(20f, 20f);
        DownResult dNew = g.onDown(25f, 25f);
        check(dNew.generation() > dOld.generation(), "consecutive downs increment generation");
        check(!g.onTimeout(dOld.generation()).fireLongPress(), "old generation timeout ignored");
        check(g.onTimeout(dNew.generation()).fireLongPress(), "current generation timeout fires");
    }
}
