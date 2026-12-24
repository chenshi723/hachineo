package ha.chi.neo.ui.chat.core;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiMotion;

import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * 聊天跳转目标块滚动定位与纯视图前景高亮动画控制器（归属 chat/core 视图层）：
 * - 动画启动、取消、目标项脱离窗口或回收时仅清理本动画覆写的 foreground，绝不反写任何业务或运行态；
 * - 通过 HighlightSession 纯 JVM 状态机保证幂等清理与复用安全（旧动画绝不覆写被复用行的新 foreground）。
 */
public final class ChatJumpHighlight {
    public static final int MAX_WAIT_ATTEMPTS = 8;

    public record RestoreDecision(boolean clearedNow, boolean shouldRestoreForeground, Object restoredForeground) {
        public static final RestoreDecision NONE = new RestoreDecision(false, false, null);
    }

    /** 纯 JVM 可测高亮生命周期状态机（覆盖等待定位、脱离复用保护、重复取消幂等）。 */
    public static final class HighlightSession {
        private boolean cleared;
        private int waitAttempts;
        private Object targetToken;
        private Object prevForeground;
        private Object overlayToken;

        public boolean isCleared() { return cleared; }
        public boolean isHighlighting() { return !cleared && targetToken != null && overlayToken != null; }

        public boolean shouldRetryBlockWait(int blockIndex, int blockCount, boolean destroyed) {
            if (cleared || destroyed || blockIndex < 0 || blockIndex < blockCount) return false;
            return ++waitAttempts <= MAX_WAIT_ATTEMPTS;
        }

        public boolean beginHighlight(Object target, Object savedForeground, Object overlay) {
            if (cleared || target == null || overlay == null) return false;
            this.targetToken = target;
            this.prevForeground = savedForeground;
            this.overlayToken = overlay;
            return true;
        }

        public boolean canApplyFrameAlpha() {
            return !cleared && overlayToken != null;
        }

        public boolean matchesDetachedTarget(Object detachedTarget) {
            return !cleared && targetToken != null && targetToken == detachedTarget;
        }

        /** 幂等清理：仅当目标当前 foreground 仍为本次覆写的 overlay 时才恢复 savedForeground。 */
        public RestoreDecision clear(Object currentForegroundOnTarget) {
            if (cleared) return RestoreDecision.NONE;
            cleared = true;
            Object saved = prevForeground;
            Object applied = overlayToken;
            boolean hadTarget = targetToken != null;
            targetToken = null;
            prevForeground = null;
            overlayToken = null;
            boolean restore = hadTarget && applied != null && currentForegroundOnTarget == applied;
            return new RestoreDecision(true, restore, restore ? saved : null);
        }
    }

    private ChatJumpHighlight() {}

    public static Runnable scrollAndHighlightBlock(
        RecyclerView rv, ChatAdapter adapter, NativeTheme theme, int blockIndex,
        IntConsumer scrollToBlock, BooleanSupplier isDestroyed, Runnable prevCleanup
    ) {
        if (prevCleanup != null) prevCleanup.run();
        if (rv == null || adapter == null || theme == null || blockIndex < 0) return null;

        final HighlightSession session = new HighlightSession();
        final View[] highlightedView = new View[1];
        final RecyclerView.OnChildAttachStateChangeListener[] childDetachRef =
            new RecyclerView.OnChildAttachStateChangeListener[1];
        final ValueAnimator[] animRef = new ValueAnimator[1];
        final Runnable[] pendingTask = new Runnable[1];

        Runnable clear = () -> {
            if (session.isCleared()) return;
            if (pendingTask[0] != null) {
                rv.removeCallbacks(pendingTask[0]);
                pendingTask[0] = null;
            }
            RecyclerView.OnChildAttachStateChangeListener detachListener = childDetachRef[0];
            childDetachRef[0] = null;
            if (detachListener != null) {
                rv.removeOnChildAttachStateChangeListener(detachListener);
            }
            View v = highlightedView[0];
            highlightedView[0] = null;
            Drawable curFg = v != null ? v.getForeground() : null;
            RestoreDecision decision = session.clear(curFg);
            ValueAnimator anim = animRef[0];
            animRef[0] = null;
            if (anim != null) anim.cancel();
            if (v != null && decision.shouldRestoreForeground()) {
                v.setForeground((Drawable) decision.restoredForeground());
            }
        };

        pendingTask[0] = new Runnable() {
            @Override public void run() {
                if (session.isCleared() || isDestroyed.getAsBoolean()) return;
                int blockCount = adapter.getBlockCount();
                if (blockIndex >= blockCount) {
                    if (session.shouldRetryBlockWait(blockIndex, blockCount, isDestroyed.getAsBoolean())) {
                        rv.postDelayed(this, 45L);
                    }
                    return;
                }
                scrollToBlock.accept(blockIndex);
                Runnable applyHighlight = () -> {
                    pendingTask[0] = null;
                    if (session.isCleared() || isDestroyed.getAsBoolean()) return;
                    int pos = adapter.adapterPositionForBlock(blockIndex);
                    RecyclerView.ViewHolder vh = pos >= 0 ? rv.findViewHolderForAdapterPosition(pos) : null;
                    if (vh == null || vh.itemView == null || !vh.itemView.isAttachedToWindow()) return;
                    View target = vh.itemView;
                    Drawable prevFg = target.getForeground();
                    GradientDrawable gd = new GradientDrawable();
                    gd.setCornerRadius(theme.dpF(8f));
                    gd.setColor(Color.argb(38, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent)));
                    gd.setStroke(theme.borderPx(1.5f), theme.accent);
                    if (!session.beginHighlight(target, prevFg, gd)) return;
                    highlightedView[0] = target;
                    RecyclerView.OnChildAttachStateChangeListener childListener =
                        new RecyclerView.OnChildAttachStateChangeListener() {
                            @Override public void onChildViewAttachedToWindow(@NonNull View view) {}
                            @Override public void onChildViewDetachedFromWindow(@NonNull View view) {
                                if (session.matchesDetachedTarget(view)) clear.run();
                            }
                        };
                    childDetachRef[0] = childListener;
                    rv.addOnChildAttachStateChangeListener(childListener);
                    target.setForeground(gd);
                    if (UiMotion.enabled()) {
                        ValueAnimator va = ValueAnimator.ofInt(255, 0);
                        va.setDuration(900L);
                        va.setStartDelay(250L);
                        va.addUpdateListener(a -> {
                            if (session.canApplyFrameAlpha()) gd.setAlpha((int) a.getAnimatedValue());
                        });
                        va.addListener(new AnimatorListenerAdapter() {
                            @Override public void onAnimationEnd(Animator animation) { clear.run(); }
                            @Override public void onAnimationCancel(Animator animation) { clear.run(); }
                        });
                        animRef[0] = va;
                        va.start();
                    } else {
                        pendingTask[0] = clear;
                        rv.postDelayed(clear, 750L);
                    }
                };
                pendingTask[0] = applyHighlight;
                rv.post(applyHighlight);
            }
        };
        rv.post(pendingTask[0]);
        return clear;
    }
}
