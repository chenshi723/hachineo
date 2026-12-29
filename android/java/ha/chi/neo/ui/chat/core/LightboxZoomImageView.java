package ha.chi.neo.ui.chat.core;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;
import android.widget.ImageView;

/** 全屏图片灯箱缩放视图（圆角裁切、流畅双指缩放、边界约束平移与尺寸变化复位）。 */
public final class LightboxZoomImageView extends ImageView {
    public static final float MIN_SCALE = 1f;
    public static final float MAX_SCALE = 4f;
    public static final float SNAP_RESET_THRESHOLD = 1.01f;
    public static final long DOUBLE_TAP_TIMEOUT_MS = 280L;

    private final Matrix matrix = new Matrix();
    private final ScaleGestureDetector scaleDetector;
    private final RectF imgBounds = new RectF();
    private final Path clipPath = new Path();
    private final PanState pan = new PanState();
    private final DoubleTapState doubleTap;
    private final float[] panDelta = new float[2];
    private final float cornerPx;
    private float scale = MIN_SCALE;

    LightboxZoomImageView(Context ctx, float cornerPx) {
        super(ctx);
        this.cornerPx = Math.max(0f, cornerPx);
        ViewConfiguration vc = ViewConfiguration.get(ctx);
        float touchSlop = vc != null ? Math.max(8f, vc.getScaledTouchSlop()) : 24f;
        float doubleTapSlop = vc != null ? Math.max(touchSlop * 2f, vc.getScaledDoubleTapSlop()) : 240f;
        this.doubleTap = new DoubleTapState(touchSlop, doubleTapSlop);
        setScaleType(ScaleType.FIT_CENTER);
        scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                pan.reset();
                doubleTap.reset();
                return true;
            }

            @Override public boolean onScale(ScaleGestureDetector d) {
                float sf = d.getScaleFactor();
                if (getDrawable() == null || !Float.isFinite(sf) || sf <= 0f) return false;
                float next = computeNextScale(scale, sf);
                float factor = next / scale;
                scale = next;
                if (shouldResetOnScale(scale)) {
                    resetZoom();
                } else {
                    if (getScaleType() != ScaleType.MATRIX) {
                        matrix.set(getImageMatrix());
                        setScaleType(ScaleType.MATRIX);
                    }
                    matrix.postScale(factor, factor, d.getFocusX() - getPaddingLeft(), d.getFocusY() - getPaddingTop());
                    clampMatrix();
                    setImageMatrix(matrix);
                }
                return true;
            }

            @Override public void onScaleEnd(ScaleGestureDetector d) {
                if (shouldSnapResetOnScaleEnd(scale)) resetZoom();
            }
        });
        scaleDetector.setQuickScaleEnabled(false);
    }

    /** 纯 JVM 可测：将累计缩放倍率规整到 [1, 4]，过滤非有限或非正比例因子。 */
    public static float computeNextScale(float curScale, float scaleFactor) {
        float base = (Float.isFinite(curScale) && curScale >= MIN_SCALE) ? Math.min(MAX_SCALE, curScale) : MIN_SCALE;
        if (!Float.isFinite(scaleFactor) || scaleFactor <= 0f) return base;
        return Math.max(MIN_SCALE, Math.min(MAX_SCALE, base * scaleFactor));
    }

    /** 纯 JVM 可测：缩放过程中仅在真正退回 1x 时复位，避免高刷屏小步幅外扩被 1.01 阈值反复清零。 */
    public static boolean shouldResetOnScale(float scale) {
        return !Float.isFinite(scale) || scale <= MIN_SCALE;
    }

    /** 纯 JVM 可测：双指抬起时吸附回 1x FIT_CENTER（恢复圆角与居中）。 */
    public static boolean shouldSnapResetOnScaleEnd(float scale) {
        return !Float.isFinite(scale) || scale <= SNAP_RESET_THRESHOLD;
    }

    /**
     * 纯 JVM 可测：计算单轴平移夹紧偏移（C0 连续，非对称安全区下 1x->1.005x 零跳动，且禁止拖出可视边界）：
     * - 图尺寸 <= 视口：完全位于 [0, viewSize] 内时偏移为 0，触边即止；
     * - 图尺寸 > 视口：保证左右/上下边缘永不向内拉出黑边空隙。
     */
    public static float computePanClampDelta(float rectStart, float rectEnd, float viewSize) {
        if (!Float.isFinite(rectStart) || !Float.isFinite(rectEnd) || !Float.isFinite(viewSize) || viewSize <= 0f) {
            return 0f;
        }
        float size = rectEnd - rectStart;
        if (size <= 0f) return 0f;
        if (size <= viewSize) {
            if (rectStart < 0f) return -rectStart;
            if (rectEnd > viewSize) return viewSize - rectEnd;
            return 0f;
        }
        if (rectStart > 0f) return -rectStart;
        if (rectEnd < viewSize) return viewSize - rectEnd;
        return 0f;
    }

    /**
     * 纯 JVM 可测：计算 ACTION_POINTER_UP 后接管单指平移的剩余触点下标；
     * 仅当抬起后恰好剩余 1 根手指（pointerCount == 2）且仍处于缩放态时返回剩余触点下标，否则返回 -1。
     */
    public static int resolvePointerUpHandoffIndex(int pointerCount, int upIndex, boolean zoomed) {
        if (!zoomed || pointerCount != 2 || upIndex < 0 || upIndex >= pointerCount) return -1;
        return upIndex == 0 ? 1 : 0;
    }

    /** 纯 JVM 可测：单指平移与双指抬起无缝接管状态机（跟踪 activePointerId 与锚点坐标，杜绝换指跳变）。 */
    public static final class PanState {
        public static final int INVALID_POINTER = MotionEvent.INVALID_POINTER_ID;
        private int activePointerId = INVALID_POINTER;
        private float lastX;
        private float lastY;
        private boolean dragging;

        public int activePointerId() { return activePointerId; }
        public float lastX() { return lastX; }
        public float lastY() { return lastY; }
        public boolean isDragging() { return dragging; }

        public void reset() {
            activePointerId = INVALID_POINTER;
            dragging = false;
        }

        public void onDown(int pointerId, float x, float y, boolean zoomed) {
            if (!zoomed || pointerId == INVALID_POINTER || !Float.isFinite(x) || !Float.isFinite(y)) {
                reset();
                return;
            }
            activePointerId = pointerId;
            lastX = x;
            lastY = y;
            dragging = true;
        }

        public void onPointerDown() {
            reset();
        }

        public boolean onPointerUp(
            int pointerCount, int upIndex, int handoffPointerId, float handoffX, float handoffY, boolean zoomed
        ) {
            int idx = resolvePointerUpHandoffIndex(pointerCount, upIndex, zoomed);
            if (idx < 0 || handoffPointerId == INVALID_POINTER
                    || !Float.isFinite(handoffX) || !Float.isFinite(handoffY)) {
                reset();
                return false;
            }
            activePointerId = handoffPointerId;
            lastX = handoffX;
            lastY = handoffY;
            dragging = true;
            return true;
        }

        /** 计算当前活跃触点的平移增量写入 outDelta[0..1]；无活跃平移返回 false。 */
        public boolean onMove(int pointerIndex, float x, float y, boolean scalingInProgress, float[] outDelta) {
            if (!dragging || scalingInProgress || activePointerId == INVALID_POINTER
                    || outDelta == null || outDelta.length < 2) {
                return false;
            }
            if (pointerIndex < 0 || !Float.isFinite(x) || !Float.isFinite(y)) {
                reset();
                return false;
            }
            outDelta[0] = x - lastX;
            outDelta[1] = y - lastY;
            lastX = x;
            lastY = y;
            return true;
        }
    }

    /** 纯 JVM 可测：双击复位状态机（累计位移撤防避免 120Hz 慢拖误复位，容差半径避免异位连点误复位）。 */
    public static final class DoubleTapState {
        private final float touchSlopSq;
        private final float doubleTapSlopSq;
        private boolean hasTap;
        private boolean tap1Active;
        private long tap1DownAt;
        private float tap1X;
        private float tap1Y;

        public DoubleTapState(float touchSlopPx, float doubleTapSlopPx) {
            float ts = (Float.isFinite(touchSlopPx) && touchSlopPx > 0f) ? touchSlopPx : 24f;
            float dts = (Float.isFinite(doubleTapSlopPx) && doubleTapSlopPx >= ts)
                ? doubleTapSlopPx : Math.max(ts * 2f, 240f);
            this.touchSlopSq = ts * ts;
            this.doubleTapSlopSq = dts * dts;
        }

        public boolean hasPendingTap() { return hasTap; }

        public void reset() {
            hasTap = false;
            tap1Active = false;
            tap1DownAt = 0L;
        }

        /** 处理单指 ACTION_DOWN；在时限与容差半径内命中双击时返回 true 并清零状态。 */
        public boolean onDown(long eventTimeMs, float x, float y) {
            if (!Float.isFinite(x) || !Float.isFinite(y)) {
                reset();
                return false;
            }
            if (hasTap && eventTimeMs >= tap1DownAt && eventTimeMs - tap1DownAt < DOUBLE_TAP_TIMEOUT_MS) {
                float dx = x - tap1X;
                float dy = y - tap1Y;
                if (dx * dx + dy * dy <= doubleTapSlopSq) {
                    reset();
                    return true;
                }
            }
            hasTap = true;
            tap1Active = true;
            tap1DownAt = eventTimeMs;
            tap1X = x;
            tap1Y = y;
            return false;
        }

        /** 按距首击落点的累计位移判定拖移，防 120Hz 慢速平移每帧小步幅逃逸。 */
        public void onMove(float x, float y) {
            if (!tap1Active) return;
            if (!Float.isFinite(x) || !Float.isFinite(y)) {
                reset();
                return;
            }
            float dx = x - tap1X;
            float dy = y - tap1Y;
            if (dx * dx + dy * dy > touchSlopSq) reset();
        }

        public void onUp(float x, float y) {
            onMove(x, y);
            tap1Active = false;
        }
    }

    private boolean computeDisplayedImageRect(RectF out) {
        Drawable d = getDrawable();
        if (d == null || d.getIntrinsicWidth() <= 0 || d.getIntrinsicHeight() <= 0) return false;
        out.set(0f, 0f, d.getIntrinsicWidth(), d.getIntrinsicHeight());
        getImageMatrix().mapRect(out);
        out.offset(getPaddingLeft(), getPaddingTop());
        return !out.isEmpty();
    }

    private void clampMatrix() {
        Drawable d = getDrawable();
        int vw = getWidth();
        int vh = getHeight();
        if (d == null || d.getIntrinsicWidth() <= 0 || d.getIntrinsicHeight() <= 0 || vw <= 0 || vh <= 0) return;
        imgBounds.set(0f, 0f, d.getIntrinsicWidth(), d.getIntrinsicHeight());
        matrix.mapRect(imgBounds);
        imgBounds.offset(getPaddingLeft(), getPaddingTop());
        float dx = computePanClampDelta(imgBounds.left, imgBounds.right, vw);
        float dy = computePanClampDelta(imgBounds.top, imgBounds.bottom, vh);
        if (dx != 0f || dy != 0f) matrix.postTranslate(dx, dy);
    }

    void resetZoom() {
        scale = MIN_SCALE;
        pan.reset();
        doubleTap.reset();
        matrix.reset();
        setScaleType(ScaleType.FIT_CENTER);
        setImageMatrix(matrix);
    }

    boolean isZoomed() {
        return scale > MIN_SCALE || getScaleType() == ScaleType.MATRIX;
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (oldw > 0 && oldh > 0 && (w != oldw || h != oldh) && isZoomed()) resetZoom();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (cornerPx > 0f && !isZoomed() && computeDisplayedImageRect(imgBounds)) {
            clipPath.reset();
            clipPath.addRoundRect(imgBounds, cornerPx, cornerPx, Path.Direction.CW);
            int saved = canvas.save();
            canvas.clipPath(clipPath);
            super.onDraw(canvas);
            canvas.restoreToCount(saved);
            return;
        }
        super.onDraw(canvas);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN && !isZoomed() && e.getPointerCount() == 1) {
            if (!computeDisplayedImageRect(imgBounds) || !imgBounds.contains(e.getX(), e.getY())) {
                doubleTap.reset();
                return false;
            }
        }
        scaleDetector.onTouchEvent(e);
        if (act == MotionEvent.ACTION_DOWN) {
            if (e.getPointerCount() <= 0) return true;
            float x = e.getX(0);
            float y = e.getY(0);
            if (doubleTap.onDown(e.getEventTime(), x, y)) {
                if (isZoomed()) resetZoom();
                return true;
            }
            pan.onDown(e.getPointerId(0), x, y, isZoomed());
        } else if (act == MotionEvent.ACTION_MOVE) {
            if (e.getPointerCount() == 1) {
                int pid = pan.activePointerId();
                int idx = pid != PanState.INVALID_POINTER ? e.findPointerIndex(pid) : 0;
                if (idx >= 0 && idx < e.getPointerCount()) {
                    float x = e.getX(idx);
                    float y = e.getY(idx);
                    doubleTap.onMove(x, y);
                    if (pan.onMove(idx, x, y, scaleDetector.isInProgress(), panDelta)) {
                        matrix.postTranslate(panDelta[0], panDelta[1]);
                        clampMatrix();
                        setImageMatrix(matrix);
                    }
                } else if (pid != PanState.INVALID_POINTER) {
                    pan.reset();
                    doubleTap.reset();
                }
            } else {
                doubleTap.reset();
            }
        } else if (act == MotionEvent.ACTION_POINTER_DOWN) {
            pan.onPointerDown();
            doubleTap.reset();
        } else if (act == MotionEvent.ACTION_POINTER_UP) {
            int count = e.getPointerCount();
            int upIdx = e.getActionIndex();
            int nextIdx = resolvePointerUpHandoffIndex(count, upIdx, isZoomed());
            if (nextIdx >= 0) {
                pan.onPointerUp(count, upIdx, e.getPointerId(nextIdx), e.getX(nextIdx), e.getY(nextIdx), true);
            } else {
                pan.reset();
            }
            doubleTap.reset();
        } else if (act == MotionEvent.ACTION_UP) {
            if (e.getPointerCount() > 0) doubleTap.onUp(e.getX(0), e.getY(0));
            pan.reset();
        } else if (act == MotionEvent.ACTION_CANCEL) {
            doubleTap.reset();
            pan.reset();
        }
        return true;
    }
}
