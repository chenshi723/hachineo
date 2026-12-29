package ha.chi.neo.ui.theme;

import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.WindowManager;

/**
 * 弹窗窗内全屏遮罩的纯 JVM 可测策略、几何与状态机：
 * - 判定弹窗是否满足窗内全屏 scrim 挂载条件（不满足则回落静态一次性 setDimAmount）；
 * - 计算升格全屏后的内容对齐、系统栏/刘海/IME 安全区避让与外部点击取消状态机；
 * - DimController 驱动窗内 scrim alpha 进退场与动态调暗，保证主路径 0 次 setDimAmount、兜底路径永不逐帧动画。
 */
public final class UiDialogScrimPolicy {
    public static final int TOUCH_PASS = 0;
    public static final int TOUCH_CONSUME = 1;
    public static final int TOUCH_CANCEL = 2;

    public static final int PHASE_IDLE = 0;
    public static final int PHASE_ENTER_PENDING = 1;
    public static final int PHASE_ENTER_RUNNING = 2;
    public static final int PHASE_EXIT_RUNNING = 3;

    private UiDialogScrimPolicy() {}

    /** 弹窗外部点击取消策略契约（供 SmoothDialog 实现并跨类加载器可见）。 */
    public interface CancelPolicy {
        boolean canCancelOnTouchOutside();
    }

    /** 纯 JVM 可测：后端驱动契约（主路径驱动窗内 scrim alpha，回退路径最多一次静态 setDimAmount）。 */
    public interface DimTarget {
        void setScrimAlphaImmediate(float alpha);
        void animateScrimAlpha(float from, float to, long durationMs, boolean exit, Runnable onComplete);
        void cancelScrimAnimation();
        float currentScrimAlpha();
        void applyStaticWindowDimOnce(float dim);
    }

    /** 纯 JVM 可测：判断该弹窗是否可安全挂载窗内全屏 scrim 层。 */
    public static boolean canHostInWindowScrim(
        boolean isAlertDialog, boolean hasContentContainer, boolean transparentWindowBg,
        int windowFlags, boolean alreadyFullscreen, boolean tracksCancelPolicy
    ) {
        if (isAlertDialog || !hasContentContainer || !transparentWindowBg) return false;
        int unsafe = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        if ((windowFlags & unsafe) != 0) return false;
        return alreadyFullscreen || tracksCancelPolicy;
    }

    /** 纯 JVM 可测：窗口本身是否已是 MATCH_PARENT x MATCH_PARENT 全屏窗口。 */
    public static boolean isAlreadyFullscreen(int layoutWidth, int layoutHeight) {
        return layoutWidth == ViewGroup.LayoutParams.MATCH_PARENT
            && layoutHeight == ViewGroup.LayoutParams.MATCH_PARENT;
    }

    /** 纯 JVM 可测：将 Window.LayoutParams.gravity 规范化为 FrameLayout 子项对齐方式。 */
    public static int resolveContentGravity(int windowGravity) {
        if (windowGravity == Gravity.NO_GRAVITY) return Gravity.CENTER;
        int g = windowGravity;
        if ((g & Gravity.HORIZONTAL_GRAVITY_MASK) == 0) g |= Gravity.CENTER_HORIZONTAL;
        if ((g & Gravity.VERTICAL_GRAVITY_MASK) == 0) g |= Gravity.CENTER_VERTICAL;
        return g;
    }

    /** 纯 JVM 可测：计算全屏升格后内容容器的四边安全区与软键盘内边距 [L, T, R, B]。 */
    public static int[] computeHostInsetsPadding(
        boolean bottomSheet, int sdkInt, int softInputMode,
        int barLeft, int barTop, int barRight, int barBottom, int imeBottom
    ) {
        int l = Math.max(0, barLeft), t = Math.max(0, barTop), r = Math.max(0, barRight);
        int b = Math.max(0, barBottom), ime = Math.max(0, imeBottom);
        boolean adjustIme = (softInputMode & WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
            != WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        if (bottomSheet) {
            return new int[] { l, t, r, (sdkInt < 30 && adjustIme) ? Math.max(0, ime - b) : 0 };
        }
        return new int[] { l, t, r, adjustIme ? Math.max(b, ime) : b };
    }

    /** 纯 JVM 可测：判断触点是否严格落在卡片可视矩形之外（未完成布局时永不误判为外部）。 */
    public static boolean isPointOutsideRect(float x, float y, float left, float top, float right, float bottom) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || right <= left || bottom <= top) return false;
        return x < left || x > right || y < top || y > bottom;
    }

    /** 纯 JVM 可测：结合平移与绕枢轴缩放后的可视矩形外判定（对齐进场缩放/滑动动画期间的真实命中区）。 */
    public static boolean isPointOutsideTransformedRect(
        float x, float y, float left, float top, float right, float bottom,
        float tx, float ty, float scaleX, float scaleY, float pivotX, float pivotY
    ) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || right <= left || bottom <= top) return false;
        float sx = (Float.isFinite(scaleX) && Math.abs(scaleX) > 1e-4f) ? scaleX : 1f;
        float sy = (Float.isFinite(scaleY) && Math.abs(scaleY) > 1e-4f) ? scaleY : 1f;
        float x0 = left + (Float.isFinite(tx) ? tx : 0f) + (Float.isFinite(pivotX) ? pivotX : 0f) * (1f - sx);
        float y0 = top + (Float.isFinite(ty) ? ty : 0f) + (Float.isFinite(pivotY) ? pivotY : 0f) * (1f - sy);
        float x1 = x0 + (right - left) * sx, y1 = y0 + (bottom - top) * sy;
        return isPointOutsideRect(x, y, Math.min(x0, x1), Math.min(y0, y1), Math.max(x0, x1), Math.max(y0, y1));
    }

    /** 纯 JVM 可测：窗内外部点击取消状态机（单指外部 DOWN + UP 且允许取消时触发 cancel；多指/移入卡片自动撤防）。 */
    public static final class OutsideTouchTracker {
        private boolean trackingOutside;
        private boolean armedCancel;

        public int onTouch(int actionMasked, boolean outside, boolean canCancelOnTouchOutside) {
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                trackingOutside = outside;
                armedCancel = outside && canCancelOnTouchOutside;
                return outside ? TOUCH_CONSUME : TOUCH_PASS;
            }
            if (actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                armedCancel = false;
                return trackingOutside ? TOUCH_CONSUME : TOUCH_PASS;
            }
            if (actionMasked == MotionEvent.ACTION_UP) {
                boolean fire = armedCancel && outside && canCancelOnTouchOutside;
                reset();
                return fire ? TOUCH_CANCEL : (outside ? TOUCH_CONSUME : TOUCH_PASS);
            }
            if (actionMasked == MotionEvent.ACTION_CANCEL) {
                reset();
                return TOUCH_PASS;
            }
            return trackingOutside ? TOUCH_CONSUME : TOUCH_PASS;
        }

        public void reset() {
            trackingOutside = false;
            armedCancel = false;
        }
    }

    /** 纯 JVM 可测：弹窗遮罩进退场、动态调暗与静态回落状态机（零每帧 setDimAmount）。 */
    public static final class DimController {
        private final boolean scrimMode;
        private final DimTarget target;
        private int phase = PHASE_IDLE;
        private float targetDim;
        private float lastStaticDim = -1f;
        private long animStartMs;
        private long animDurationMs;
        private int animGen;

        public DimController(boolean scrimMode, DimTarget target) {
            this.scrimMode = scrimMode;
            this.target = target;
        }

        public boolean isScrimMode() { return scrimMode; }
        public int phase() { return phase; }
        public float targetDim() { return targetDim; }

        public boolean prepareEnter(float initialDim) {
            float goal = UiDialogDimAnim.clampDim(initialDim);
            if (goal <= 0.001f) {
                cancel(false);
                return false;
            }
            targetDim = goal;
            if (!scrimMode) {
                phase = PHASE_IDLE;
                lastStaticDim = goal;
                return false;
            }
            cancelActiveAnim();
            phase = PHASE_ENTER_PENDING;
            target.setScrimAlphaImmediate(0f);
            return true;
        }

        public void startEnter(long durationMs, long nowMs) {
            if (!scrimMode || phase != PHASE_ENTER_PENDING) return;
            float goal = UiDialogDimAnim.clampDim(targetDim);
            if (goal <= 0.001f) {
                phase = PHASE_IDLE;
                target.setScrimAlphaImmediate(0f);
                return;
            }
            startScrimAnim(0f, goal, durationMs, false, PHASE_ENTER_RUNNING, nowMs);
        }

        public boolean updateTargetDim(float newDim, boolean onlyIfAnimating, long nowMs) {
            boolean animating = phase == PHASE_ENTER_PENDING || phase == PHASE_ENTER_RUNNING;
            if (onlyIfAnimating && !animating) return false;
            float goal = UiDialogDimAnim.clampDim(newDim);
            if (!scrimMode) {
                targetDim = goal;
                if (Math.abs(goal - lastStaticDim) >= 1e-4f) {
                    lastStaticDim = goal;
                    target.applyStaticWindowDimOnce(goal);
                }
                return true;
            }
            if (goal <= 0.001f) {
                cancelActiveAnim();
                targetDim = 0f;
                phase = PHASE_IDLE;
                target.setScrimAlphaImmediate(0f);
                return !onlyIfAnimating;
            }
            if (phase == PHASE_EXIT_RUNNING) return !onlyIfAnimating;
            if (Math.abs(goal - targetDim) < 1e-4f) {
                if (phase == PHASE_IDLE && Math.abs(target.currentScrimAlpha() - goal) >= 1e-4f) {
                    target.setScrimAlphaImmediate(goal);
                }
                return true;
            }
            targetDim = goal;
            if (phase == PHASE_ENTER_PENDING) return true;
            if (phase == PHASE_ENTER_RUNNING) {
                long elapsed = Math.max(0L, nowMs - animStartMs);
                long rem = Math.max(40L, animDurationMs - elapsed);
                float cur = UiDialogDimAnim.clampDim(target.currentScrimAlpha());
                startScrimAnim(cur, goal, rem, false, PHASE_ENTER_RUNNING, nowMs);
                return true;
            }
            target.setScrimAlphaImmediate(goal);
            return true;
        }

        public void startExit(long durationMs, long nowMs) {
            if (!scrimMode) {
                phase = PHASE_IDLE;
                return;
            }
            boolean wasPendingEnter = phase == PHASE_ENTER_PENDING;
            cancelActiveAnim();
            if (wasPendingEnter) {
                phase = PHASE_IDLE;
                target.setScrimAlphaImmediate(0f);
                return;
            }
            float start = UiDialogDimAnim.clampDim(target.currentScrimAlpha());
            if (start <= 0.001f) {
                phase = PHASE_IDLE;
                target.setScrimAlphaImmediate(0f);
                return;
            }
            startScrimAnim(start, 0f, durationMs, true, PHASE_EXIT_RUNNING, nowMs);
        }

        public void applyImmediate(float dim) {
            float goal = UiDialogDimAnim.clampDim(dim);
            cancelActiveAnim();
            phase = PHASE_IDLE;
            targetDim = goal;
            if (scrimMode) {
                target.setScrimAlphaImmediate(goal);
            } else if (Math.abs(goal - lastStaticDim) >= 1e-4f) {
                lastStaticDim = goal;
                target.applyStaticWindowDimOnce(goal);
            }
        }

        public void cancel(boolean restoreTarget) {
            boolean wasEnter = phase == PHASE_ENTER_PENDING || phase == PHASE_ENTER_RUNNING;
            float goal = UiDialogDimAnim.clampDim(targetDim);
            cancelActiveAnim();
            phase = PHASE_IDLE;
            if (scrimMode) {
                if (restoreTarget && wasEnter && goal > 0.001f) {
                    target.setScrimAlphaImmediate(goal);
                } else if (!restoreTarget) {
                    target.setScrimAlphaImmediate(0f);
                }
            } else if (restoreTarget && wasEnter && goal > 0.001f && Math.abs(goal - lastStaticDim) >= 1e-4f) {
                lastStaticDim = goal;
                target.applyStaticWindowDimOnce(goal);
            }
        }

        private void startScrimAnim(float from, float to, long durationMs, boolean exit, int nextPhase, long nowMs) {
            cancelActiveAnim();
            phase = nextPhase;
            long dur = Math.max(1L, durationMs);
            animStartMs = nowMs;
            animDurationMs = dur;
            final int myGen = ++animGen;
            target.animateScrimAlpha(from, to, dur, exit, () -> {
                if (animGen != myGen) return;
                if (phase == nextPhase) phase = PHASE_IDLE;
                target.setScrimAlphaImmediate(to);
            });
        }

        private void cancelActiveAnim() {
            animGen++;
            if (scrimMode) target.cancelScrimAnimation();
        }
    }
}
