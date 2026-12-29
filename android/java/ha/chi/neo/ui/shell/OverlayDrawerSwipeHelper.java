package ha.chi.neo.ui.shell;

import android.graphics.Insets;
import android.os.Build;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.HorizontalScrollView;

import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 手机/窄屏浮层侧栏横滑开合手势（对齐旧 Web 19-boot.js：8dp 死区 + 45° 横向主导 + 1/5 距离或轻甩落定）。 */
public final class OverlayDrawerSwipeHelper {
    public static final float FLICK_VEL_DP_PER_MS = 0.30f;
    public static final float SETTLE_FRACTION = 0.20f;
    private static final float SWIPE_SLOP_DP = 8f;
    private static final long VELOCITY_STALE_MS = 80L;

    interface Host {
        boolean canSwipeOpen();
        boolean canSwipeClose();
        boolean hitOverlaySplitter(float rawX, float rawY);
        int overlayWidthPx();
        float density();
        float onSwipeStart(boolean opening);
        void onSwipeProgress(boolean opening, float progressPx);
        void onSwipeFinish(boolean settleOpen);
        default void onSwipeFinish(boolean settleOpen, float velocityPxPerSec) { onSwipeFinish(settleOpen); }
    }

    private enum Mode { NONE, CANDIDATE_OPEN, CANDIDATE_CLOSE, DRAGGING_OPEN, DRAGGING_CLOSE }

    private final ViewGroup shellRoot, centerTarget, overlayTarget;
    private final View composerView;
    private final Host host;
    private final float[] mappedPt = new float[2];
    private Mode mode = Mode.NONE;
    private int pointerId = -1;
    private float downRawX, downRawY, downTargetX, downTargetY, lastRawX, baseProgressPx, progressPx;
    private long lastMoveTime;
    private boolean rtlAtDown;
    private VelocityTracker velocityTracker;

    OverlayDrawerSwipeHelper(ViewGroup shellRoot, ViewGroup centerTarget, ViewGroup overlayTarget, View composerView, Host host) {
        this.shellRoot = shellRoot; this.centerTarget = centerTarget; this.overlayTarget = overlayTarget;
        this.composerView = composerView; this.host = host;
    }

    static OverlayDrawerSwipeHelper attach(
        ViewGroup shellRoot, ViewGroup centerTarget, NativeWorkspaceDrawerHost drawerHost,
        SessionDrawerView drawerView, NativeChatView chatView, ComposerView composerView,
        NativeSurfaceCoordinator surfaces, BooleanSupplier isDestroyed, BooleanSupplier isOverlayOpen,
        Consumer<Boolean> setOverlayOpen, Supplier<WorkspaceGeometry.Plan> planRef, Supplier<NativeTheme> themeRef
    ) {
        return new OverlayDrawerSwipeHelper(shellRoot, centerTarget, drawerHost.overlayLayer, composerView, new Host() {
            @Override public boolean canSwipeOpen() {
                WorkspaceGeometry.Plan plan = planRef.get();
                return !isDestroyed.getAsBoolean() && plan != null && !plan.canDockDrawer() && !plan.drawerDocked()
                    && !isOverlayOpen.getAsBoolean() && !surfaces.isSettingsOpen() && !surfaces.isCenterPageOpen()
                    && !plan.filesOverlay() && !plan.terminalOverlay()
                    && !chatView.hasActiveSelection() && !composerView.hasOverlaysOpen();
            }
            @Override public boolean canSwipeClose() {
                WorkspaceGeometry.Plan plan = planRef.get();
                return !isDestroyed.getAsBoolean() && plan != null && !plan.drawerDocked()
                    && isOverlayOpen.getAsBoolean() && !surfaces.isSettingsOpen();
            }
            @Override public boolean hitOverlaySplitter(float rawX, float rawY) {
                return drawerHost.hitOverlaySplitter(rawX, rawY);
            }
            @Override public int overlayWidthPx() { return drawerHost.overlayWidthPx(); }
            @Override public float density() { return themeRef.get().density; }
            @Override public float onSwipeStart(boolean opening) {
                if (opening) {
                    WorkspaceGeometry.Plan plan = planRef.get();
                    if (plan != null) drawerHost.syncOverlayWidth(plan.chat().width());
                    return drawerHost.beginSwipeOpen(drawerView);
                }
                return drawerHost.beginSwipeClose(drawerView);
            }
            @Override public void onSwipeProgress(boolean opening, float progressPx) {
                drawerHost.updateSwipeProgress(opening, progressPx);
            }
            @Override public void onSwipeFinish(boolean settleOpen) { onSwipeFinish(settleOpen, 0f); }
            @Override public void onSwipeFinish(boolean settleOpen, float velocityPxPerSec) {
                setOverlayOpen.accept(settleOpen);
                if (!settleOpen) {
                    drawerView.dismissAccountActions();
                }
                WorkspaceGeometry.Plan plan = planRef.get();
                chatView.setOverlayCovered(settleOpen || (plan != null && plan.filesOverlay()));
                drawerHost.finishSwipe(settleOpen, velocityPxPerSec);
            }
        });
    }

    /** 仅响应手指/未知触控（排除鼠标与手写笔，避免抢占正文跨块拖拽划选）。 */
    public static boolean isSupportedPointerTool(int toolType) {
        return toolType != MotionEvent.TOOL_TYPE_MOUSE && toolType != MotionEvent.TOOL_TYPE_STYLUS;
    }

    /** 判断起点是否落在系统横向边缘返回手势区内。 */
    public static boolean inSystemHorizontalEdge(
        float x, int totalW, int leftInset, int rightInset, boolean checkLeft, boolean checkRight
    ) {
        if (totalW <= 0) return false;
        if (checkLeft && leftInset > 0 && x < leftInset) return true;
        return checkRight && rightInset > 0 && x >= totalW - rightInset;
    }

    /** 纯 JVM 方向锁定：0 = 仍在死区内，1 = 锁定横滑接管，-1 = 放弃交还竖滚/反向滑。 */
    public static int decideSwipeLock(float signedDx, float dy, float slop) {
        float s = Math.max(1f, slop);
        if (Math.abs(signedDx) < s && Math.abs(dy) < s) return 0;
        return (signedDx > 0f && signedDx >= Math.abs(dy)) ? 1 : -1;
    }

    /** 扣除起步死区后的有效推进像素（夹紧在 [0, drawerWidthPx]）。 */
    public static float swipeProgressPx(float signedDx, float slop, int drawerWidthPx) {
        return swipeProgressPx(signedDx, slop, 0f, drawerWidthPx);
    }

    /** 叠加动画中途续接起点的有效推进像素（夹紧在 [0, drawerWidthPx]）。 */
    public static float swipeProgressPx(float signedDx, float slop, float baseProgressPx, int drawerWidthPx) {
        float max = Math.max(1f, drawerWidthPx);
        float base = Math.max(0f, Math.min(max, baseProgressPx));
        return Math.max(0f, Math.min(max, base + signedDx - Math.max(0f, slop)));
    }

    /** 跟手阶段的面板水平位移（LTR 左出右入，RTL 自动镜像）。 */
    public static float swipeTranslationX(boolean opening, float progressPx, int drawerWidthPx, boolean rtl) {
        return WorkspaceGeometry.swipeTranslationX(opening, progressPx, drawerWidthPx, rtl);
    }

    /** 跟手阶段的遮罩透明度（展开 0→1，收回 1→0）。 */
    public static float swipeScrimAlpha(boolean opening, float progressPx, int drawerWidthPx) {
        return WorkspaceGeometry.swipeScrimAlpha(opening, progressPx, drawerWidthPx);
    }

    /** 松手落定判定：强轻甩按方向优先（支持反向甩回），慢滑按是否跨过 1/5 抽屉宽落定。 */
    public static boolean shouldSettleOpen(
        boolean opening, float progressPx, int drawerWidthPx, float velocityPxPerMs, float density
    ) {
        float d = Math.max(1f, density);
        float w = Math.max(1f, drawerWidthPx);
        float flick = FLICK_VEL_DP_PER_MS * d;
        boolean crossed;
        if (velocityPxPerMs > flick) crossed = true;
        else if (velocityPxPerMs < -flick) crossed = false;
        else crossed = progressPx > w * SETTLE_FRACTION;
        return opening ? crossed : !crossed;
    }

    boolean onInterceptTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) { beginCandidate(ev); return false; }
        if (action == MotionEvent.ACTION_POINTER_DOWN) { if (isDragging()) settle(false, ev.getEventTime()); else reset(); return false; }
        if (action == MotionEvent.ACTION_CANCEL) { if (isDragging()) cancelDragRevert(); else reset(); return false; }
        if (action == MotionEvent.ACTION_UP) { if (isDragging()) settle(true, ev.getEventTime()); else reset(); return false; }
        if (action != MotionEvent.ACTION_MOVE) return false;
        if (isDragging()) return true;
        if (mode != Mode.CANDIDATE_OPEN && mode != Mode.CANDIDATE_CLOSE) return false;
        trackVelocity(ev);
        return tryLockFromMove(ev);
    }

    boolean onTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) return mode == Mode.CANDIDATE_OPEN || mode == Mode.CANDIDATE_CLOSE;
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (isDragging()) settle(false, ev.getEventTime()); else reset();
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            trackVelocity(ev);
            if (mode == Mode.CANDIDATE_OPEN || mode == Mode.CANDIDATE_CLOSE) {
                return tryLockFromMove(ev) || mode == Mode.CANDIDATE_OPEN || mode == Mode.CANDIDATE_CLOSE;
            }
            if (!isDragging()) return false;
            int idx = ev.findPointerIndex(pointerId);
            if (idx < 0) { settle(false, ev.getEventTime()); return true; }
            applyMove(rawX(ev, idx), ev.getEventTime());
            return true;
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            int idx = ev.getActionIndex();
            if (isDragging() && ev.getPointerId(idx) == pointerId) {
                updateProgressAtRelease(rawX(ev, idx));
                settle(true, ev.getEventTime());
            } else if (!isDragging() && ev.getPointerId(idx) == pointerId) reset();
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            if (isDragging()) {
                int idx = ev.findPointerIndex(pointerId);
                if (idx >= 0) updateProgressAtRelease(rawX(ev, idx));
                settle(true, ev.getEventTime());
                return true;
            }
            reset(); return false;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            if (isDragging()) { cancelDragRevert(); return true; }
            reset(); return false;
        }
        return isDragging();
    }

    void cancel() { reset(); }
    private boolean isDragging() { return mode == Mode.DRAGGING_OPEN || mode == Mode.DRAGGING_CLOSE; }
    private float slopPx() { return SWIPE_SLOP_DP * Math.max(1f, host.density()); }
    private void trackVelocity(MotionEvent ev) { if (velocityTracker != null) velocityTracker.addMovement(ev); }

    private void beginCandidate(MotionEvent ev) {
        if (isDragging()) cancelDragRevert();
        else reset();
        if (ev.getPointerCount() != 1 || !isSupportedPointerTool(ev.getToolType(0))) return;
        float rx = ev.getRawX(), ry = ev.getRawY(), lx = ev.getX(), ly = ev.getY();
        boolean rtl = shellRoot.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int sgLeft = 0, sgRight = 0;
        if (Build.VERSION.SDK_INT >= 29) {
            WindowInsets wi = shellRoot.getRootWindowInsets();
            if (wi != null) { Insets sg = wi.getSystemGestureInsets(); sgLeft = sg.left; sgRight = sg.right; }
        }
        if (host.canSwipeClose()) {
            if (inSystemHorizontalEdge(lx, shellRoot.getWidth(), sgLeft, sgRight, rtl, !rtl)
                    || host.hitOverlaySplitter(rx, ry)
                    || !mapPointToDescendant(shellRoot, overlayTarget, lx, ly, mappedPt)
                    || hasEditOrWebAt(overlayTarget, mappedPt[0], mappedPt[1])) return;
            arm(Mode.CANDIDATE_CLOSE, ev, rx, ry, mappedPt[0], mappedPt[1], rtl);
        } else if (host.canSwipeOpen()) {
            if (inSystemHorizontalEdge(lx, shellRoot.getWidth(), sgLeft, sgRight, true, true)
                    || !mapPointToDescendant(shellRoot, centerTarget, lx, ly, mappedPt)
                    || hasExcludedTargetForOpen(centerTarget, composerView, mappedPt[0], mappedPt[1], false)) return;
            arm(Mode.CANDIDATE_OPEN, ev, rx, ry, mappedPt[0], mappedPt[1], rtl);
        }
    }

    private void arm(Mode next, MotionEvent ev, float rx, float ry, float tx, float ty, boolean rtl) {
        mode = next; pointerId = ev.getPointerId(0);
        downRawX = rx; downRawY = ry; downTargetX = tx; downTargetY = ty;
        lastRawX = rx; lastMoveTime = ev.getEventTime();
        baseProgressPx = 0f; progressPx = 0f; rtlAtDown = rtl;
        velocityTracker = VelocityTracker.obtain();
        velocityTracker.addMovement(ev);
    }

    private boolean tryLockFromMove(MotionEvent ev) {
        int idx = ev.findPointerIndex(pointerId);
        if (idx < 0) { reset(); return false; }
        boolean opening = mode == Mode.CANDIDATE_OPEN;
        if (opening ? !host.canSwipeOpen() : !host.canSwipeClose()) { reset(); return false; }
        float rx = rawX(ev, idx);
        float ry = rawY(ev, idx);
        float rawDx = rx - downRawX;
        float signedDx = (opening ? rawDx : -rawDx) * (rtlAtDown ? -1f : 1f);
        int decision = decideSwipeLock(signedDx, ry - downRawY, slopPx());
        if (decision == 0) return false;
        if (decision < 0) { reset(); return false; }
        int scrollDir = rawDx > 0f ? -1 : 1;
        ViewGroup activeRoot = opening ? centerTarget : overlayTarget;
        if (canDescendantScrollHorizontally(activeRoot, downTargetX, downTargetY, scrollDir)) {
            reset();
            return false;
        }
        mode = opening ? Mode.DRAGGING_OPEN : Mode.DRAGGING_CLOSE;
        baseProgressPx = host.onSwipeStart(opening);
        applyMove(rx, ev.getEventTime());
        return true;
    }

    private void applyMove(float rx, long now) {
        boolean opening = mode == Mode.DRAGGING_OPEN;
        int w = Math.max(1, host.overlayWidthPx());
        float rawDx = rx - downRawX;
        float signedDx = (opening ? rawDx : -rawDx) * (rtlAtDown ? -1f : 1f);
        if (Math.abs(rx - lastRawX) >= 1f) {
            lastRawX = rx;
            lastMoveTime = now;
        }
        progressPx = swipeProgressPx(signedDx, slopPx(), baseProgressPx, w);
        host.onSwipeProgress(opening, progressPx);
    }

    private void updateProgressAtRelease(float rx) {
        boolean opening = mode == Mode.DRAGGING_OPEN;
        int w = Math.max(1, host.overlayWidthPx());
        float rawDx = rx - downRawX;
        float signedDx = (opening ? rawDx : -rawDx) * (rtlAtDown ? -1f : 1f);
        progressPx = swipeProgressPx(signedDx, slopPx(), baseProgressPx, w);
    }

    private void settle(boolean allowFlick, long eventTime) {
        boolean opening = mode == Mode.DRAGGING_OPEN;
        float v = 0f, rawVxPxPerSec = 0f;
        if (allowFlick && velocityTracker != null && eventTime - lastMoveTime <= VELOCITY_STALE_MS) {
            velocityTracker.computeCurrentVelocity(1);
            float vx = velocityTracker.getXVelocity(pointerId);
            v = (opening ? vx : -vx) * (rtlAtDown ? -1f : 1f);
            rawVxPxPerSec = vx * 1000f;
        }
        int w = Math.max(1, host.overlayWidthPx());
        boolean open = shouldSettleOpen(opening, progressPx, w, v, host.density());
        reset();
        host.onSwipeFinish(open, rawVxPxPerSec);
    }

    private void cancelDragRevert() {
        boolean opening = mode == Mode.DRAGGING_OPEN;
        reset();
        host.onSwipeFinish(!opening, 0f);
    }

    private void reset() {
        mode = Mode.NONE;
        pointerId = -1;
        baseProgressPx = 0f;
        progressPx = 0f;
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    private static float rawX(MotionEvent ev, int idx) {
        return Build.VERSION.SDK_INT >= 29 ? ev.getRawX(idx) : ev.getRawX() + ev.getX(idx) - ev.getX();
    }

    private static float rawY(MotionEvent ev, int idx) {
        return Build.VERSION.SDK_INT >= 29 ? ev.getRawY(idx) : ev.getRawY() + ev.getY(idx) - ev.getY();
    }

    private static boolean mapPointToDescendant(ViewGroup root, View target, float x, float y, float[] out) {
        if (target == null || target.getVisibility() != View.VISIBLE) return false;
        float ox = 0f, oy = 0f;
        View cur = target;
        while (cur != null && cur != root) {
            if (cur.getVisibility() != View.VISIBLE) return false;
            if (!(cur.getParent() instanceof View parent)) return false;
            ox += cur.getLeft() + cur.getTranslationX() - parent.getScrollX();
            oy += cur.getTop() + cur.getTranslationY() - parent.getScrollY();
            cur = parent;
        }
        if (cur != root) return false;
        float tx = x - ox;
        float ty = y - oy;
        if (tx < 0f || tx >= target.getWidth() || ty < 0f || ty >= target.getHeight()) return false;
        out[0] = tx;
        out[1] = ty;
        return true;
    }

    private static boolean hasEditOrWebAt(ViewGroup root, float x, float y) {
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            View child = root.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            float cx = x + root.getScrollX() - child.getLeft() - child.getTranslationX();
            float cy = y + root.getScrollY() - child.getTop() - child.getTranslationY();
            if (cx < 0f || cx >= child.getWidth() || cy < 0f || cy >= child.getHeight()) continue;
            if (child instanceof EditText || child instanceof WebView) return true;
            if (child instanceof ViewGroup vg && hasEditOrWebAt(vg, cx, cy)) return true;
        }
        return false;
    }

    private static boolean hasExcludedTargetForOpen(
        ViewGroup root, View composer, float x, float y, boolean inComposer
    ) {
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            View child = root.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            float cx = x + root.getScrollX() - child.getLeft() - child.getTranslationX();
            float cy = y + root.getScrollY() - child.getTop() - child.getTranslationY();
            if (cx < 0f || cx >= child.getWidth() || cy < 0f || cy >= child.getHeight()) continue;
            boolean nextInComposer = inComposer || child == composer;
            if (child instanceof EditText || child instanceof WebView) return true;
            if (nextInComposer && (child.isClickable() || child instanceof HorizontalScrollView)) return true;
            if (child instanceof ViewGroup vg && hasExcludedTargetForOpen(vg, composer, cx, cy, nextInComposer)) {
                return true;
            }
        }
        return false;
    }

    private static boolean canDescendantScrollHorizontally(ViewGroup root, float x, float y, int direction) {
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            View child = root.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            float cx = x + root.getScrollX() - child.getLeft() - child.getTranslationX();
            float cy = y + root.getScrollY() - child.getTop() - child.getTranslationY();
            if (cx < 0f || cx >= child.getWidth() || cy < 0f || cy >= child.getHeight()) continue;
            if (child instanceof ViewGroup vg && canDescendantScrollHorizontally(vg, cx, cy, direction)) return true;
            if (child.canScrollHorizontally(direction)) return true;
        }
        return false;
    }
}
