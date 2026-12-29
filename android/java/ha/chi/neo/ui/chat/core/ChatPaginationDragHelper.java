package ha.chi.neo.ui.chat.core;

import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** 聊天分页纯决策与触摸拖拽方向辅助（从 ChatPaginationController 拆分以保持单文件 <= 450 行）。 */
final class ChatPaginationDragHelper {
    record TopAnchor(int pos, String blockId, int topOffset) {}

    private ChatPaginationDragHelper() {}

    static TopAnchor sampleTopAnchor(RecyclerView recyclerView, LinearLayoutManager layoutManager) {
        int first = layoutManager.findFirstVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION) return null;
        View child = layoutManager.findViewByPosition(first);
        if (child == null) return null;
        RecyclerView.ViewHolder vh = recyclerView.getChildViewHolder(child);
        String blockId = (vh instanceof SafeBlockBinder.BlockViewHolder bvh && bvh.boundBlockId != null)
            ? bvh.boundBlockId : "";
        int topOffset = layoutManager.getDecoratedTop(child) - recyclerView.getPaddingTop();
        return new TopAnchor(first, blockId, topOffset);
    }

    /** 纯 JVM 可测：真实手指拖拽落定后的边界翻页决策（兼容不足一屏且仅有更新页/双向页场景）。 */
    static ChatPaginationController.IdleEdgeAction decideIdleDragEdgeAction(
        boolean endedDrag, boolean hasMoreOlder, boolean hasMoreNewer,
        boolean canScrollUp, boolean canScrollDown, int dragDirection
    ) {
        if (!endedDrag) return ChatPaginationController.IdleEdgeAction.NONE;
        boolean unscrollable = !canScrollUp && !canScrollDown;
        if (unscrollable) {
            if (hasMoreNewer && !hasMoreOlder) return ChatPaginationController.IdleEdgeAction.LOAD_NEWER;
            if (hasMoreOlder && !hasMoreNewer) return ChatPaginationController.IdleEdgeAction.LOAD_OLDER;
            if (hasMoreOlder && hasMoreNewer) {
                return dragDirection > 0
                    ? ChatPaginationController.IdleEdgeAction.LOAD_NEWER
                    : ChatPaginationController.IdleEdgeAction.LOAD_OLDER;
            }
            return ChatPaginationController.IdleEdgeAction.NONE;
        }
        if (hasMoreNewer && !canScrollDown && canScrollUp && dragDirection >= 0) {
            return ChatPaginationController.IdleEdgeAction.LOAD_NEWER;
        }
        if (hasMoreOlder && !canScrollUp && dragDirection <= 0) {
            return ChatPaginationController.IdleEdgeAction.LOAD_OLDER;
        }
        return ChatPaginationController.IdleEdgeAction.NONE;
    }

    /** 纯 JVM 可测的提交后锚点决策器。 */
    static ChatPaginationController.PrependDecision decidePrependCommit(
        int itemCount, boolean pendingInitialScrollToEnd, boolean pendingPrependCommit, boolean pureTopPrepend,
        boolean hasAttachedChildren, boolean hasAnchorBlockId, boolean stickToBottom, boolean liveStreaming,
        boolean hasMoreNewerOrAnchored
    ) {
        if (itemCount <= 0) return ChatPaginationController.PrependDecision.NONE;
        if (pendingInitialScrollToEnd && !hasMoreNewerOrAnchored) {
            return ChatPaginationController.PrependDecision.SCROLL_BOTTOM;
        }
        if (pendingPrependCommit) {
            if (pureTopPrepend && hasAttachedChildren && hasAnchorBlockId) {
                return ChatPaginationController.PrependDecision.PRESERVE_NATIVE;
            }
            return hasAnchorBlockId
                ? ChatPaginationController.PrependDecision.SCROLL_FALLBACK
                : ChatPaginationController.PrependDecision.NONE;
        }
        return (stickToBottom && liveStreaming && !hasMoreNewerOrAnchored)
            ? ChatPaginationController.PrependDecision.SCROLL_BOTTOM
            : ChatPaginationController.PrependDecision.NONE;
    }

    /** 被动跟踪真实垂直拖拽方向，并在列表不足一屏、RecyclerView 跳过 DRAGGING 态时兜底触发边界翻页。 */
    static final class DragTouchTracker extends RecyclerView.SimpleOnItemTouchListener {
        private final int touchSlopPx;
        private final BooleanSupplier isBlocked;
        private final IntConsumer onUnscrollableDragRelease;
        private float downX, downY;
        private boolean tracking;
        private int lastDir;

        DragTouchTracker(int touchSlopPx, BooleanSupplier isBlocked, IntConsumer onUnscrollableDragRelease) {
            this.touchSlopPx = touchSlopPx;
            this.isBlocked = isBlocked;
            this.onUnscrollableDragRelease = onUnscrollableDragRelease;
        }

        int consumeLastDirection() {
            int d = lastDir;
            lastDir = 0;
            return d;
        }

        void reset() {
            tracking = false;
            lastDir = 0;
        }

        @Override public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                tracking = true;
                downX = e.getX();
                downY = e.getY();
                lastDir = 0;
            } else if (act == MotionEvent.ACTION_MOVE && tracking) {
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (Math.abs(dy) >= touchSlopPx && Math.abs(dy) > Math.abs(dx)) {
                    lastDir = dy < 0f ? 1 : -1;
                }
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                if (act == MotionEvent.ACTION_UP && tracking && !isBlocked.getAsBoolean()
                        && rv.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
                    float dx = e.getX() - downX, dy = e.getY() - downY;
                    if (Math.abs(dy) >= touchSlopPx && Math.abs(dy) > Math.abs(dx)
                            && !rv.canScrollVertically(-1) && !rv.canScrollVertically(1)) {
                        onUnscrollableDragRelease.accept(dy < 0f ? 1 : -1);
                    }
                }
                tracking = false;
            }
            return false;
        }
    }
}
