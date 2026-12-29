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
    public static final int MAX_PENDING_COMMIT_WAITS = 120;

    public record RestoreDecision(boolean clearedNow, boolean shouldRestoreForeground, Object restoredForeground) {
        public static final RestoreDecision NONE = new RestoreDecision(false, false, null);
    }

    /** 纯 JVM 可测高亮生命周期状态机（覆盖等待定位、在途提交等待、脱离复用保护、重复取消幂等）。 */
    public static final class HighlightSession {
        private boolean cleared;
        private int blockWaitAttempts;
        private int attachWaitAttempts;
        private int pendingCommitWaits;
        private Object targetToken;
        private Object prevForeground;
        private Object overlayToken;

        public boolean isCleared() { return cleared; }
        public boolean isHighlighting() { return !cleared && targetToken != null && overlayToken != null; }

        public boolean shouldRetryBlockWait(int blockIndex, int blockCount, boolean destroyed) {
            if (cleared || destroyed || blockIndex < 0 || blockIndex < blockCount) return false;
            return ++blockWaitAttempts <= MAX_WAIT_ATTEMPTS;
        }

        public boolean shouldWaitForPendingCommit(boolean destroyed) {
            if (cleared || destroyed) return false;
            return ++pendingCommitWaits <= MAX_PENDING_COMMIT_WAITS;
        }

        public boolean shouldRetryHighlightAttach(boolean destroyed) {
            if (cleared || destroyed) return false;
            return ++attachWaitAttempts <= MAX_WAIT_ATTEMPTS;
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

    /** 纯 JVM 可测：优先按稳定 blockId 解析当前索引（抵御聚类/翻旧页偏移）；非空稳定 ID 未命中或提交在途时绝不盲退旧下标。 */
    public static int resolveTargetBlockIndex(
        int fallbackIndex, String targetBlockId, int foundById, int blockCount, boolean hasPendingCommit
    ) {
        if (targetBlockId != null && !targetBlockId.isEmpty()) {
            return (foundById >= 0 && foundById < blockCount) ? foundById : -1;
        }
        if (hasPendingCommit) return -1;
        return (fallbackIndex >= 0 && fallbackIndex < blockCount) ? fallbackIndex : -1;
    }

    /** 纯 JVM 可测：仅当未取消、尚未提示、无在途提交且目标 ViewHolder 已挂载时才允许弹出“已定位”提示（R3-M02）。 */
    public static boolean shouldFireLandedNotice(
        boolean cleared, boolean alreadyNotified, boolean pendingCommit, boolean targetAttached
    ) {
        return !cleared && !alreadyNotified && !pendingCommit && targetAttached;
    }

    public static Runnable scrollAndHighlightBlock(
        RecyclerView rv, ChatAdapter adapter, NativeTheme theme, int blockIndex,
        IntConsumer scrollToBlock, BooleanSupplier isDestroyed, Runnable prevCleanup
    ) {
        return scrollAndHighlightBlock(rv, adapter, theme, blockIndex, "", scrollToBlock, isDestroyed, prevCleanup, null);
    }

    public static Runnable scrollAndHighlightBlock(
        RecyclerView rv, ChatAdapter adapter, NativeTheme theme, int blockIndex, String targetBlockId,
        IntConsumer scrollToBlock, BooleanSupplier isDestroyed, Runnable prevCleanup
    ) {
        return scrollAndHighlightBlock(rv, adapter, theme, blockIndex, targetBlockId, scrollToBlock, isDestroyed, prevCleanup, null);
    }

    public static Runnable scrollAndHighlightBlock(
        RecyclerView rv, ChatAdapter adapter, NativeTheme theme, int blockIndex, String targetBlockId,
        IntConsumer scrollToBlock, BooleanSupplier isDestroyed, Runnable prevCleanup, Runnable onLanded
    ) {
        if (prevCleanup != null) prevCleanup.run();
        if (rv == null || adapter == null || theme == null || blockIndex < 0) return null;
        final String stableId = targetBlockId == null ? "" : targetBlockId;

        final HighlightSession session = new HighlightSession();
        final View[] highlightedView = new View[1];
        final RecyclerView.OnChildAttachStateChangeListener[] childDetachRef =
            new RecyclerView.OnChildAttachStateChangeListener[1];
        final ValueAnimator[] animRef = new ValueAnimator[1];
        final Runnable[] pendingTask = new Runnable[1];
        final Runnable[] commitListenerRef = new Runnable[1];
        final boolean[] landedNotified = { false };

        Runnable detachCommitListener = () -> {
            Runnable cl = commitListenerRef[0];
            commitListenerRef[0] = null;
            if (cl != null) adapter.removeOnListCommittedListener(cl);
        };

        Runnable clear = () -> {
            if (session.isCleared()) return;
            detachCommitListener.run();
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

        commitListenerRef[0] = () -> {
            if (session.isCleared() || isDestroyed.getAsBoolean()) {
                clear.run();
                return;
            }
            Runnable task = pendingTask[0];
            if (task != null) {
                rv.removeCallbacks(task);
                rv.post(task);
            }
        };
        adapter.addOnListCommittedListener(commitListenerRef[0]);

        pendingTask[0] = new Runnable() {
            @Override public void run() {
                if (session.isCleared() || isDestroyed.getAsBoolean()) {
                    clear.run();
                    return;
                }
                int blockCount = adapter.getBlockCount();
                boolean pendingCommit = adapter.hasPendingCommit();
                int foundById = stableId.isEmpty() ? -1 : adapter.findBlockPosition(stableId);
                int resolvedIdx = resolveTargetBlockIndex(blockIndex, stableId, foundById, blockCount, pendingCommit);
                if (resolvedIdx < 0) {
                    if (pendingCommit) {
                        if (session.shouldWaitForPendingCommit(isDestroyed.getAsBoolean())) {
                            rv.postDelayed(this, 45L);
                        } else {
                            clear.run();
                        }
                        return;
                    }
                    int waitIdx = stableId.isEmpty() ? blockIndex : Math.max(blockIndex, blockCount);
                    if (session.shouldRetryBlockWait(waitIdx, blockCount, isDestroyed.getAsBoolean())) {
                        rv.postDelayed(this, 45L);
                    } else {
                        clear.run();
                    }
                    return;
                }
                scrollToBlock.accept(resolvedIdx);
                final int[] lastScrolledIdx = { resolvedIdx };
                Runnable applyHighlight = new Runnable() {
                    @Override public void run() {
                        pendingTask[0] = null;
                        if (session.isCleared() || isDestroyed.getAsBoolean()) {
                            clear.run();
                            return;
                        }
                        int curCount = adapter.getBlockCount();
                        boolean curPending = adapter.hasPendingCommit();
                        int curById = stableId.isEmpty() ? -1 : adapter.findBlockPosition(stableId);
                        int curIdx = resolveTargetBlockIndex(lastScrolledIdx[0], stableId, curById, curCount, curPending);
                        if (curPending) {
                            if (curIdx >= 0 && curIdx != lastScrolledIdx[0]) {
                                lastScrolledIdx[0] = curIdx;
                                scrollToBlock.accept(curIdx);
                            }
                            if (session.shouldWaitForPendingCommit(isDestroyed.getAsBoolean())) {
                                pendingTask[0] = this;
                                rv.postDelayed(this, 45L);
                            } else {
                                clear.run();
                            }
                            return;
                        }
                        if (curIdx < 0) {
                            if (session.shouldRetryHighlightAttach(isDestroyed.getAsBoolean())) {
                                pendingTask[0] = this;
                                rv.postDelayed(this, 45L);
                            } else {
                                clear.run();
                            }
                            return;
                        }
                        if (curIdx != lastScrolledIdx[0]) {
                            lastScrolledIdx[0] = curIdx;
                            scrollToBlock.accept(curIdx);
                            if (session.shouldRetryHighlightAttach(isDestroyed.getAsBoolean())) {
                                pendingTask[0] = this;
                                rv.postDelayed(this, 45L);
                            } else {
                                clear.run();
                            }
                            return;
                        }
                        int pos = adapter.adapterPositionForBlock(curIdx);
                        RecyclerView.ViewHolder vh = pos >= 0 ? rv.findViewHolderForAdapterPosition(pos) : null;
                        if (vh == null || vh.itemView == null || !vh.itemView.isAttachedToWindow()) {
                            if (session.shouldRetryHighlightAttach(isDestroyed.getAsBoolean())) {
                                pendingTask[0] = this;
                                rv.postDelayed(this, 45L);
                            } else {
                                clear.run();
                            }
                            return;
                        }
                        detachCommitListener.run();
                        View target = vh.itemView;
                        Drawable prevFg = target.getForeground();
                        GradientDrawable gd = new GradientDrawable();
                        gd.setCornerRadius(theme.dpF(8f));
                        gd.setColor(Color.argb(38, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent)));
                        gd.setStroke(theme.borderPx(1.5f), theme.accent);
                        if (!session.beginHighlight(target, prevFg, gd)) return;
                        if (shouldFireLandedNotice(session.isCleared(), landedNotified[0], false, true)) {
                            landedNotified[0] = true;
                            if (onLanded != null) onLanded.run();
                        }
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
