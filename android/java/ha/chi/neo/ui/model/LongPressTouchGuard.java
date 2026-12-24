package ha.chi.neo.ui.model;

/**
 * 长按延迟截屏手势防误触状态机（纯 JVM、零 Android 依赖）：
 * - ACTION_DOWN 启动带代次编号的长按计时；
 * - ACTION_MOVE 滑出按钮边界或欧氏位移超过 touchSlop 时立即取消计时、复位按压态并抑制后续误点；
 * - ACTION_CANCEL / 视图 detach / 弹窗关闭时立即取消计时并递增代次，彻底隔离过期回调。
 */
public final class LongPressTouchGuard {
    public static final long DEFAULT_HOLD_DELAY_MS = 500L;

    public record DownResult(long generation, boolean scheduleHold) {}

    public record MoveResult(boolean cancelHold, boolean clearPressed) {
        public static final MoveResult KEEP = new MoveResult(false, false);
        public static final MoveResult CANCEL = new MoveResult(true, true);
    }

    public record UpResult(boolean cancelHold, boolean consumeClick, boolean clearPressed) {}

    public record CancelResult(boolean cancelHold, boolean clearPressed) {
        public static final CancelResult CANCEL = new CancelResult(true, true);
    }

    public record TimeoutResult(boolean fireLongPress) {
        public static final TimeoutResult FIRE = new TimeoutResult(true);
        public static final TimeoutResult IGNORE = new TimeoutResult(false);
    }

    private final float touchSlopPx;
    private boolean tracking;
    private boolean longPressTriggered;
    private boolean cancelled;
    private float downX;
    private float downY;
    private long generation;

    public LongPressTouchGuard(float touchSlopPx) {
        this.touchSlopPx = Math.max(0f, touchSlopPx);
    }

    public float touchSlopPx() { return touchSlopPx; }
    public boolean isTracking() { return tracking; }
    public boolean isLongPressTriggered() { return longPressTriggered; }
    public boolean isCancelled() { return cancelled; }
    public long generation() { return generation; }

    public DownResult onDown(float x, float y) {
        generation++;
        tracking = true;
        longPressTriggered = false;
        cancelled = false;
        downX = x;
        downY = y;
        return new DownResult(generation, true);
    }

    public MoveResult onMove(float x, float y, float viewWidth, float viewHeight) {
        if (!tracking || longPressTriggered || cancelled) {
            return MoveResult.KEEP;
        }
        boolean outOfBounds = x < 0f || y < 0f
            || (viewWidth > 0f && x > viewWidth)
            || (viewHeight > 0f && y > viewHeight);
        float dx = x - downX;
        float dy = y - downY;
        boolean exceededSlop = (dx * dx + dy * dy) > (touchSlopPx * touchSlopPx);
        if (outOfBounds || exceededSlop) {
            generation++;
            tracking = false;
            cancelled = true;
            return MoveResult.CANCEL;
        }
        return MoveResult.KEEP;
    }

    public TimeoutResult onTimeout(long expectedGeneration) {
        if (tracking && !cancelled && !longPressTriggered && expectedGeneration == generation) {
            longPressTriggered = true;
            tracking = false;
            return TimeoutResult.FIRE;
        }
        return TimeoutResult.IGNORE;
    }

    public UpResult onUp() {
        generation++;
        boolean consumed = longPressTriggered || cancelled;
        tracking = false;
        longPressTriggered = false;
        cancelled = false;
        return new UpResult(true, consumed, consumed);
    }

    public CancelResult onCancel() {
        generation++;
        tracking = false;
        longPressTriggered = false;
        cancelled = false;
        return CancelResult.CANCEL;
    }

    public CancelResult onDetach() {
        return onCancel();
    }
}
