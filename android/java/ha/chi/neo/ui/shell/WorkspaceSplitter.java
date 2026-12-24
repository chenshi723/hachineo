package ha.chi.neo.ui.shell;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Build;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;

import ha.chi.neo.ui.theme.NativeTheme;

import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/** 两道分割线共用的触区。拖动只在显示帧提交最后一个位置，结束才存宽度。 */
final class WorkspaceSplitter extends View {
    private final Paint paint = new Paint();
    private final boolean atEnd;
    private final IntSupplier paneWidth;
    private final IntConsumer onDrag;
    private final Runnable onCommit, reset;
    private final GestureDetector gestures;
    private final float slop;
    private boolean active, moved, posted;
    private float downX;
    private int widthAtDown, pendingPx, dragColor, stroke, verticalInsetPx, pointerId = -1;
    private final Runnable flush = this::flushMove;

    WorkspaceSplitter(Context context, boolean atEnd, IntSupplier paneWidth, IntConsumer onDrag,
                      Runnable onCommit, Runnable reset) {
        super(context);
        this.atEnd = atEnd;
        this.paneWidth = paneWidth;
        this.onDrag = onDrag;
        this.onCommit = onCommit;
        this.reset = reset;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setFocusable(true);
        setClickable(true);
        setOnClickListener(v -> this.reset.run());
        if (Build.VERSION.SDK_INT >= 24) setPointerIcon(PointerIcon.getSystemIcon(context, PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW));
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onDoubleTap(MotionEvent e) { WorkspaceSplitter.this.reset.run(); return true; }
        });
        gestures.setIsLongpressEnabled(false);
    }

    void applyTheme(NativeTheme theme) {
        dragColor = theme.accent;
        stroke = theme.borderPx(1f);
        invalidate();
    }

    void setVerticalInsetPx(int insetPx) {
        int safe = Math.max(0, insetPx);
        if (verticalInsetPx != safe) { verticalInsetPx = safe; invalidate(); }
    }

    @Override protected void onDraw(Canvas c) {
        if (!active && !isFocused()) return;
        int size = active ? stroke * 2 : stroke;
        int x = (getWidth() - size) / 2;
        int top = Math.min(verticalInsetPx, getHeight() / 2);
        paint.setColor(dragColor);
        c.drawRect(x, top, x + size, getHeight() - top, paint);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (e.getPointerCount() == 1) gestures.onTouchEvent(e);
        else if (e.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN) {
            MotionEvent cancel = MotionEvent.obtain(e);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            gestures.onTouchEvent(cancel);
            cancel.recycle();
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                active = true;
                moved = false;
                pointerId = e.getPointerId(0);
                downX = e.getRawX();
                widthAtDown = paneWidth.getAsInt();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                invalidate();
            }
            case MotionEvent.ACTION_MOVE -> {
                int index = e.findPointerIndex(pointerId);
                if (active && index >= 0) moveTo(rawX(e, index));
            }
            case MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                int index = e.getActionIndex();
                if (active && e.getPointerId(index) == pointerId) {
                    if (moved) moveTo(rawX(e, index));
                    finish(true);
                }
            }
            case MotionEvent.ACTION_CANCEL -> finish(true);
            default -> { /* A second finger never takes over the active drag. */ }
        }
        return true;
    }

    private static float rawX(MotionEvent event, int index) {
        return Build.VERSION.SDK_INT >= 29 ? event.getRawX(index)
            : event.getRawX() + event.getX(index) - event.getX();
    }

    private void moveTo(float x) {
        float dx = x - downX;
        if (!moved && Math.abs(dx) <= slop) return;
        moved = true;
        if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) dx = -dx;
        pendingPx = Math.round(widthAtDown + (atEnd ? -dx : dx));
        if (!posted) {
            posted = true;
            postOnAnimation(flush);
        }
    }

    private void flushMove() {
        if (!posted) return;
        posted = false;
        if (active && getVisibility() == VISIBLE) onDrag.accept(pendingPx);
    }

    void finish(boolean commit) {
        if (!active) return;
        removeCallbacks(flush);
        if (commit) flushMove();
        posted = false;
        active = false;
        pointerId = -1;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        if (commit && moved) onCommit.run();
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        finish(false);
        super.onDetachedFromWindow();
    }
}
