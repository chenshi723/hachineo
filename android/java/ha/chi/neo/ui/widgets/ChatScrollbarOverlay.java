package ha.chi.neo.ui.widgets;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiColorTokens;
import ha.chi.neo.ui.theme.UiMotion;

/**
 * 聊天列表右侧隐现悬浮胶囊滚动条（零 GC 144Hz 绘制 + 按住快拖 + 停手自动淡出）：
 * - 平时完全隐藏（INVISIBLE，零空转重绘）；滑动时 90ms 柔显，停手 900ms 后 320ms 淡出；
 * - 无底轨、无阴影，细胶囊配色严格跟随当前皮肤 ThemeTokens，快拖时平滑加粗至 6dp 并点亮主题强调色。
 */
public final class ChatScrollbarOverlay extends View {
    public static final float IDLE_WIDTH_DP = 3.5f;
    public static final float DRAG_WIDTH_DP = 6.0f;
    public static final float RIGHT_INSET_DP = 3.5f;
    public static final float DRAG_RIGHT_INSET_DP = 3.0f;
    public static final float TOUCH_STRIP_WIDTH_DP = 20.0f;
    public static final float TRACK_TOP_PAD_DP = 12.0f;
    public static final float TRACK_BOTTOM_PAD_DP = 16.0f;
    public static final float MIN_THUMB_HEIGHT_DP = 36.0f;
    public static final float MAX_THUMB_RATIO = 0.45f;
    public static final float MIN_EXCESS_DP = 12.0f;
    public static final float HIT_SLOP_Y_DP = 22.0f;

    private static final long FADE_IN_MS = 90L;
    private static final long HOLD_MS = 900L;
    private static final long FADE_OUT_MS = 320L;

    /** 外部快拖生命周期回调：与 ChatPaginationController 同步贴底锁、翻页与键盘收起。 */
    public interface ScrubListener {
        default void onScrubStart() {}
        default void onScrubProgress(float prevFrac, float nextFrac, boolean jumped) {}
        default void onScrubEnd(float finalFrac, boolean movedUp, boolean movedDown) {}
    }

    /** 纯 JVM 可测滑块几何快照。 */
    public record ThumbGeometry(boolean visible, float topPx, float heightPx, float fraction) {}

    /** 纯 JVM 可测：按布局方向计算胶囊水平区间 [left, right]（RTL 镜像贴左，零 GC 写入复用数组）。 */
    public static void computeThumbHorizontalBounds(
        int viewWidth, float thumbWidth, float edgeInset, boolean rtl, float[] outLeftRight
    ) {
        float vw = Math.max(0f, viewWidth);
        float w = Math.max(0f, thumbWidth);
        float inset = Math.max(0f, edgeInset);
        float left;
        float right;
        if (rtl) {
            left = inset;
            right = left + w;
            if (right > vw) {
                right = vw;
                left = Math.max(0f, vw - w);
            }
        } else {
            right = vw - inset;
            left = right - w;
            if (left < 0f) {
                left = 0f;
                right = Math.min(vw, w);
            }
        }
        outLeftRight[0] = left;
        outLeftRight[1] = right;
    }

    public static ThumbGeometry computeThumbGeometry(
        int range, int extent, int offset,
        float trackTopPx, float trackBottomPx,
        float minThumbPx, float maxRatio, int minExcessPx
    ) {
        if (range <= 0 || extent <= 0 || range <= extent + Math.max(0, minExcessPx)) {
            return new ThumbGeometry(false, 0f, 0f, 0f);
        }
        float trackH = trackBottomPx - trackTopPx;
        if (trackH <= 1f) {
            return new ThumbGeometry(false, 0f, 0f, 0f);
        }
        float minH = Math.max(1f, minThumbPx);
        float maxH = Math.max(minH, trackH * Math.max(0.1f, Math.min(1f, maxRatio)));
        float rawH = trackH * ((float) extent / (float) range);
        float thumbH = Math.min(trackH, Math.max(minH, Math.min(maxH, rawH)));
        int maxScroll = Math.max(1, range - extent);
        float frac = Math.max(0f, Math.min(1f, (float) offset / (float) maxScroll));
        float top = trackTopPx + frac * Math.max(0f, trackH - thumbH);
        return new ThumbGeometry(true, top, thumbH, frac);
    }

    public static float mapTouchYToFraction(
        float touchY, float grabOffsetPx, float trackTopPx, float trackBottomPx, float thumbHeightPx
    ) {
        float travel = Math.max(0f, (trackBottomPx - trackTopPx) - thumbHeightPx);
        if (travel <= 0.5f) return 0f;
        float top = touchY - grabOffsetPx;
        return Math.max(0f, Math.min(1f, (top - trackTopPx) / travel));
    }

    public static int mapFractionToAdapterPosition(float fraction, int itemCount) {
        if (itemCount <= 1) return 0;
        float f = Math.max(0f, Math.min(1f, fraction));
        return Math.min(itemCount - 1, Math.max(0, Math.round(f * (itemCount - 1))));
    }

    public static int resolveIdleThumbColor(ThemeTokens tokens, boolean dark) {
        if (tokens == null) return dark ? UiColorTokens.FALLBACK_SCROLL_DARK : UiColorTokens.FALLBACK_SCROLL_LIGHT;
        if (dark) return ThemeTokens.withAlpha(tokens.fg, 0x48);
        boolean crisp = tokens.rules != null && tokens.rules.isCrispMono();
        return ThemeTokens.withAlpha(crisp ? tokens.fg : tokens.fgMuted, crisp ? 0x3D : 0x52);
    }

    public static int resolveDragThumbColor(ThemeTokens tokens, boolean dark) {
        if (tokens == null) return UiColorTokens.FALLBACK_SCROLL_DRAG;
        boolean crisp = tokens.rules != null && tokens.rules.isCrispMono();
        int accent = crisp ? tokens.zyBlue : tokens.accent;
        return ThemeTokens.withAlpha(accent, dark ? 0xE6 : 0xCC);
    }

    private final RecyclerView recyclerView;
    private final ScrubListener scrubListener;
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF thumbRect = new RectF();
    private final float[] drawXBounds = new float[2];

    private NativeTheme theme;
    private int idleColor;
    private int dragColor;
    private float idleWidthPx;
    private float dragWidthPx;
    private float rightInsetPx;
    private float dragRightInsetPx;
    private float trackTopPadPx;
    private float trackBottomPadPx;
    private float minThumbPx;
    private float hitSlopYPx;
    private int minExcessPx;

    private float imeBottomLiftPx;
    private int lastInsetL;
    private int lastInsetR;
    private int appliedEndMargin = -1;
    private float thumbTopPx;
    private float thumbHeightPx;
    private float lastThumbFrac;
    private float lastScrubFrac;
    private boolean scrubMovedUp;
    private boolean scrubMovedDown;
    private boolean scrollableNow;
    private boolean shown;
    private boolean dragging;
    private boolean destroyed;
    private float dragGrabOffsetPx;
    private int scrollState = RecyclerView.SCROLL_STATE_IDLE;
    private int fadeGen;

    private final Runnable fadeOutTask = this::beginFadeOut;
    private final RecyclerView.OnScrollListener scrollListener = new RecyclerView.OnScrollListener() {
        @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
            scrollState = newState;
            if (destroyed) return;
            if (newState == RecyclerView.SCROLL_STATE_DRAGGING || newState == RecyclerView.SCROLL_STATE_SETTLING) {
                syncGeometryAndReveal(true);
            } else if (!dragging && shown) {
                scheduleFadeOut();
            }
        }

        @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
            if (destroyed || dragging) return;
            if (dy != 0 && (scrollState != RecyclerView.SCROLL_STATE_IDLE || dy < 0)) {
                syncGeometryAndReveal(true);
            } else if (shown) {
                syncGeometryAndReveal(false);
            }
        }
    };
    private final OnLayoutChangeListener layoutListener = (v, l, t, r, b, ol, ot, or, ob) -> {
        if (!destroyed && shown && !dragging) {
            syncGeometryAndReveal(false);
        }
    };

    private ChatScrollbarOverlay(Context ctx, RecyclerView rv, NativeTheme theme, ScrubListener scrubListener) {
        super(ctx);
        this.recyclerView = rv;
        this.scrubListener = scrubListener;
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setAlpha(0f);
        setVisibility(INVISIBLE);
        thumbPaint.setStyle(Paint.Style.FILL);
        applyTheme(theme);
    }

    public static ChatScrollbarOverlay installOn(
        FrameLayout host, RecyclerView rv, NativeTheme theme, Runnable onScrubStart
    ) {
        ScrubListener listener = onScrubStart == null ? null : new ScrubListener() {
            @Override public void onScrubStart() { onScrubStart.run(); }
        };
        return installOn(host, rv, theme, listener);
    }

    public static ChatScrollbarOverlay installOn(
        FrameLayout host, RecyclerView rv, NativeTheme theme, ScrubListener scrubListener
    ) {
        ChatScrollbarOverlay overlay = new ChatScrollbarOverlay(host.getContext(), rv, theme, scrubListener);
        int stripW = theme != null ? Math.round(theme.dpF(TOUCH_STRIP_WIDTH_DP)) : 40;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            stripW, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END | Gravity.TOP);
        host.addView(overlay, lp);
        rv.addOnScrollListener(overlay.scrollListener);
        rv.addOnLayoutChangeListener(overlay.layoutListener);
        return overlay;
    }

    public void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        this.idleColor = resolveIdleThumbColor(nextTheme.tokens, nextTheme.dark);
        this.dragColor = resolveDragThumbColor(nextTheme.tokens, nextTheme.dark);
        this.idleWidthPx = nextTheme.dpF(IDLE_WIDTH_DP);
        this.dragWidthPx = nextTheme.dpF(DRAG_WIDTH_DP);
        this.rightInsetPx = nextTheme.dpF(RIGHT_INSET_DP);
        this.dragRightInsetPx = nextTheme.dpF(DRAG_RIGHT_INSET_DP);
        this.trackTopPadPx = nextTheme.dpF(TRACK_TOP_PAD_DP);
        this.trackBottomPadPx = nextTheme.dpF(TRACK_BOTTOM_PAD_DP);
        this.minThumbPx = nextTheme.dpF(MIN_THUMB_HEIGHT_DP);
        this.hitSlopYPx = nextTheme.dpF(HIT_SLOP_Y_DP);
        this.minExcessPx = Math.max(1, Math.round(nextTheme.dpF(MIN_EXCESS_DP)));
        if (getLayoutParams() instanceof FrameLayout.LayoutParams lp) {
            int stripW = Math.round(nextTheme.dpF(TOUCH_STRIP_WIDTH_DP));
            if (lp.width != stripW) {
                lp.width = stripW;
                setLayoutParams(lp);
            }
        }
        if (shown || dragging) invalidate();
    }

    public void applyEdgeInsets(int insetL, int insetR, boolean fromMeasure) {
        lastInsetL = Math.max(0, insetL);
        lastInsetR = Math.max(0, insetR);
        applyRightInset(getLayoutDirection() == LAYOUT_DIRECTION_RTL ? lastInsetL : lastInsetR, fromMeasure);
    }

    public void applyRightInset(int insetEnd, boolean fromMeasure) {
        int safeEnd = Math.max(0, insetEnd);
        if (safeEnd == appliedEndMargin) return;
        if (getLayoutParams() instanceof FrameLayout.LayoutParams lp) {
            appliedEndMargin = safeEnd;
            lp.setMarginEnd(safeEnd);
            if (!fromMeasure) setLayoutParams(lp);
        }
    }

    @Override
    public void onRtlPropertiesChanged(int layoutDirection) {
        super.onRtlPropertiesChanged(layoutDirection);
        int targetEnd = layoutDirection == LAYOUT_DIRECTION_RTL ? lastInsetL : lastInsetR;
        appliedEndMargin = -1;
        applyRightInset(targetEnd, false);
        if (shown || dragging) invalidate();
    }

    public void setImeBottomLiftPx(float liftPx) {
        float clamped = Math.max(0f, liftPx);
        if (Math.abs(clamped - imeBottomLiftPx) < 0.5f) return;
        imeBottomLiftPx = clamped;
        if (shown && !dragging) syncGeometryAndReveal(false);
    }

    public void resetHidden() {
        dragging = false;
        scrollableNow = false;
        removeCallbacks(fadeOutTask);
        animate().setListener(null).cancel();
        fadeGen++;
        shown = false;
        if (getAlpha() != 0f) setAlpha(0f);
        if (getVisibility() != INVISIBLE) setVisibility(INVISIBLE);
    }

    public void destroy() {
        destroyed = true;
        resetHidden();
        recyclerView.removeOnScrollListener(scrollListener);
        recyclerView.removeOnLayoutChangeListener(layoutListener);
    }

    @Override
    protected void onDetachedFromWindow() {
        boolean wasDragging = dragging;
        resetHidden();
        if (wasDragging && !destroyed && scrubListener != null) {
            scrubListener.onScrubEnd(lastScrubFrac, scrubMovedUp, scrubMovedDown);
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        if (!scrollableNow || thumbHeightPx <= 0f) return;
        float w = dragging ? dragWidthPx : idleWidthPx;
        float inset = dragging ? dragRightInsetPx : rightInsetPx;
        computeThumbHorizontalBounds(
            getWidth(), w, inset, getLayoutDirection() == LAYOUT_DIRECTION_RTL, drawXBounds);
        float radius = w * 0.5f;
        thumbRect.set(drawXBounds[0], thumbTopPx, drawXBounds[1], thumbTopPx + thumbHeightPx);
        thumbPaint.setColor(dragging ? dragColor : idleColor);
        canvas.drawRoundRect(thumbRect, radius, radius, thumbPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (destroyed || !scrollableNow || !shown || getVisibility() != VISIBLE || getAlpha() < 0.12f) {
            return false;
        }
        int action = event.getActionMasked();
        float y = event.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            if (y < thumbTopPx - hitSlopYPx || y > thumbTopPx + thumbHeightPx + hitSlopYPx) {
                return false;
            }
            dragging = true;
            lastScrubFrac = lastThumbFrac;
            scrubMovedUp = false;
            scrubMovedDown = false;
            dragGrabOffsetPx = Math.max(0f, Math.min(thumbHeightPx, y - thumbTopPx));
            removeCallbacks(fadeOutTask);
            animate().setListener(null).cancel();
            setAlpha(1f);
            ViewParent p = getParent();
            if (p != null) p.requestDisallowInterceptTouchEvent(true);
            recyclerView.stopScroll();
            if (scrubListener != null) scrubListener.onScrubStart();
            invalidate();
            return true;
        }
        if (!dragging) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            scrubToTouchY(y);
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            dragging = false;
            ViewParent p = getParent();
            if (p != null) p.requestDisallowInterceptTouchEvent(false);
            if (scrubListener != null) scrubListener.onScrubEnd(lastScrubFrac, scrubMovedUp, scrubMovedDown);
            if (!recyclerView.isLayoutRequested()) syncGeometryAndReveal(false);
            scheduleFadeOut();
            invalidate();
            return true;
        }
        return true;
    }

    private void scrubToTouchY(float touchY) {
        float trackTop = trackTopPadPx;
        float trackBottom = Math.max(trackTop, getHeight() - trackBottomPadPx - imeBottomLiftPx);
        float prevFrac = lastScrubFrac;
        float frac = mapTouchYToFraction(touchY, dragGrabOffsetPx, trackTop, trackBottom, thumbHeightPx);
        if (frac < prevFrac - 0.0005f) scrubMovedUp = true;
        else if (frac > prevFrac + 0.0005f) scrubMovedDown = true;
        lastScrubFrac = frac;
        lastThumbFrac = frac;
        float travel = Math.max(0f, (trackBottom - trackTop) - thumbHeightPx);
        float nextTop = trackTop + frac * travel;
        if (Math.abs(nextTop - thumbTopPx) >= 0.5f) {
            thumbTopPx = nextTop;
            invalidate();
        }
        boolean jumped = scrollRecyclerToFraction(frac, prevFrac);
        if (scrubListener != null) scrubListener.onScrubProgress(prevFrac, frac, jumped);
    }

    private boolean scrollRecyclerToFraction(float frac, float prevFrac) {
        RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
        int count = adapter == null ? 0 : adapter.getItemCount();
        if (count <= 0) return false;
        RecyclerView.LayoutManager rawLm = recyclerView.getLayoutManager();
        if (frac <= 0.001f && rawLm instanceof LinearLayoutManager lm) {
            if (prevFrac <= 0.001f && !recyclerView.canScrollVertically(-1)) return false;
            lm.scrollToPositionWithOffset(0, 0);
            if (recyclerView.isInLayout()) recyclerView.post(recyclerView::requestLayout);
            return true;
        }
        if (frac >= 0.999f && rawLm instanceof LinearLayoutManager lm) {
            if (prevFrac >= 0.999f && !recyclerView.canScrollVertically(1)) return false;
            lm.scrollToPositionWithOffset(count - 1, -100000);
            if (recyclerView.isInLayout()) recyclerView.post(recyclerView::requestLayout);
            return true;
        }
        int range = recyclerView.computeVerticalScrollRange();
        int extent = recyclerView.computeVerticalScrollExtent();
        int curOffset = recyclerView.computeVerticalScrollOffset();
        int maxScroll = Math.max(0, range - extent);
        int targetOffset = Math.round(frac * maxScroll);
        int delta = targetOffset - curOffset;
        if (Math.abs(delta) <= Math.max(extent * 2, 1) || !(rawLm instanceof LinearLayoutManager lm)) {
            if (delta != 0) recyclerView.scrollBy(0, delta);
            return false;
        }
        lm.scrollToPositionWithOffset(mapFractionToAdapterPosition(frac, count), 0);
        if (recyclerView.isInLayout()) recyclerView.post(recyclerView::requestLayout);
        return true;
    }

    private void syncGeometryAndReveal(boolean reveal) {
        int h = getHeight();
        if (h <= 0) return;
        int range = recyclerView.computeVerticalScrollRange();
        int extent = recyclerView.computeVerticalScrollExtent();
        int offset = recyclerView.computeVerticalScrollOffset();
        float trackTop = trackTopPadPx;
        float trackBottom = Math.max(trackTop, h - trackBottomPadPx - imeBottomLiftPx);
        ThumbGeometry g = computeThumbGeometry(
            range, extent, offset, trackTop, trackBottom, minThumbPx, MAX_THUMB_RATIO, minExcessPx);
        if (!g.visible()) {
            if (scrollableNow || shown) resetHidden();
            return;
        }
        boolean geomChanged = !scrollableNow
            || Math.abs(g.topPx() - thumbTopPx) >= 0.5f
            || Math.abs(g.heightPx() - thumbHeightPx) >= 0.5f;
        scrollableNow = true;
        thumbTopPx = g.topPx();
        thumbHeightPx = g.heightPx();
        lastThumbFrac = g.fraction();
        if (reveal) {
            revealNow();
            if (scrollState == RecyclerView.SCROLL_STATE_IDLE && !dragging) {
                scheduleFadeOut();
            } else {
                removeCallbacks(fadeOutTask);
            }
        }
        if (geomChanged && (shown || dragging)) invalidate();
    }

    private void revealNow() {
        removeCallbacks(fadeOutTask);
        if (shown && getVisibility() == VISIBLE && getAlpha() >= 0.99f) return;
        fadeGen++;
        shown = true;
        animate().setListener(null).cancel();
        if (getVisibility() != VISIBLE) setVisibility(VISIBLE);
        if (!UiMotion.enabled()) {
            setAlpha(1f);
            invalidate();
            return;
        }
        animate().alpha(1f).setDuration(FADE_IN_MS).start();
    }

    private void scheduleFadeOut() {
        removeCallbacks(fadeOutTask);
        if (destroyed || !shown || dragging) return;
        postDelayed(fadeOutTask, HOLD_MS);
    }

    private void beginFadeOut() {
        if (destroyed || dragging || scrollState != RecyclerView.SCROLL_STATE_IDLE) return;
        final int gen = ++fadeGen;
        shown = false;
        animate().setListener(null).cancel();
        if (!UiMotion.enabled()) {
            setAlpha(0f);
            setVisibility(INVISIBLE);
            return;
        }
        animate().alpha(0f).setDuration(FADE_OUT_MS).setListener(new AnimatorListenerAdapter() {
            private boolean cancelled;
            @Override public void onAnimationCancel(Animator animation) { cancelled = true; }
            @Override public void onAnimationEnd(Animator animation) {
                if (cancelled || gen != fadeGen) return;
                animate().setListener(null);
                setVisibility(INVISIBLE);
            }
        }).start();
    }
}
