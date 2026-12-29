package ha.chi.neo.ui.chat.core;

import android.os.SystemClock;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.function.Consumer;

/**
 * 144Hz 聊天列表分页与锚点保护控制器（规格 §2.4.3 / R1.2）：
 * 翻旧页提交时实时采样首可见块保位，同步 hasMoreOlder 与自动补拉护栏防死循环。
 */
public final class ChatPaginationController {
    public enum PrependDecision { NONE, SCROLL_BOTTOM, PRESERVE_NATIVE, SCROLL_FALLBACK }
    public enum IdleEdgeAction { NONE, LOAD_OLDER, LOAD_NEWER }

    /** 纯 JVM 可测：不足一屏自动补拉旧页的状态护栏（上限 3 次，0 增量或游标未推进立即止步）。 */
    public static final class AutoOlderGuard {
        public static final int MAX_AUTO_LOADS = 3;
        private int count;
        private boolean halted;
        private int preBlockCount = -1;
        private String lastCursor = "";

        public boolean canTrigger(boolean canScrollUp, boolean canScrollDown) {
            return !canScrollUp && !canScrollDown && !halted && count < MAX_AUTO_LOADS;
        }
        public boolean canSchedule() { return !halted && count < MAX_AUTO_LOADS; }
        public void onTriggered(int blockCount, String cursor) {
            count++; preBlockCount = blockCount; lastCursor = cursor == null ? "" : cursor;
        }
        public void onPageResult(int blockCount, String cursor) {
            if (preBlockCount < 0) return;
            String next = cursor == null ? "" : cursor;
            boolean noGrowth = blockCount <= preBlockCount;
            boolean stalled = !lastCursor.isEmpty() && lastCursor.equals(next);
            if (noGrowth || stalled) halted = true;
            preBlockCount = -1; lastCursor = next;
        }
        public void onPageFailed() { preBlockCount = -1; }
        public void reset() { count = 0; halted = false; preBlockCount = -1; lastCursor = ""; }
        public int count() { return count; }
        public boolean isHalted() { return halted; }
    }

    public static final int LOAD_OLDER_THRESHOLD = 36;
    public static final int STICK_BOTTOM_SLACK_DP = 320;
    private static final long OLDER_RETRY_COOLDOWN_MS = 1000L;

    private final RecyclerView recyclerView;
    private final LinearLayoutManager layoutManager;
    private final ChatAdapter adapter;
    private final Runnable onNeedLoadOlder;
    private Runnable onNeedLoadNewer;
    private final Consumer<Boolean> onJumpBottomVisibility;
    private final int stickThresholdPx, dragUnstickPx;
    private final ChatPaginationDragHelper.DragTouchTracker dragTracker;

    private boolean stickToBottom = true, userDragging, wasDragging, externalScrubbing, pendingInitialScrollToEnd = true;
    private boolean anchoredInitialMode, pendingPrependCommit, olderLoadRequested, newerLoadRequested, pendingNewerCommit;
    private boolean hasDroppedFromBottom, hasMoreOlder, hasMoreNewer, lastJumpVisible;
    private String pendingAnchorBlockId = "", trackedOlderCursor = "";
    private int pendingAnchorTopOffset;
    private long olderCooldownUntilMs, newerCooldownUntilMs;
    private final AutoOlderGuard autoOlderGuard = new AutoOlderGuard();
    private final ChatExpandAnchorHelper.ToggleAnchorState toggleAnchor = new ChatExpandAnchorHelper.ToggleAnchorState();

    public ChatPaginationController(
        RecyclerView recyclerView, LinearLayoutManager layoutManager, ChatAdapter adapter,
        Runnable onNeedLoadOlder, Consumer<Boolean> onJumpBottomVisibility
    ) {
        this.recyclerView = recyclerView; this.layoutManager = layoutManager; this.adapter = adapter;
        this.onNeedLoadOlder = onNeedLoadOlder; this.onJumpBottomVisibility = onJumpBottomVisibility;
        float density = recyclerView.getResources().getDisplayMetrics().density;
        this.stickThresholdPx = Math.round(STICK_BOTTOM_SLACK_DP * density);
        this.dragUnstickPx = Math.round(24f * density);
        int touchSlopPx = Math.max(12, ViewConfiguration.get(recyclerView.getContext()).getScaledTouchSlop());
        this.dragTracker = new ChatPaginationDragHelper.DragTouchTracker(
            touchSlopPx, () -> externalScrubbing || wasDragging, dir -> {
                if (dir < 0) autoOlderGuard.reset();
                handleIdleDragEdge(recyclerView, true, dir);
            });

        layoutManager.setStackFromEnd(false);
        recyclerView.addOnItemTouchListener(dragTracker);
        recyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                userDragging = (newState == RecyclerView.SCROLL_STATE_DRAGGING);
                if (userDragging) { wasDragging = true; autoOlderGuard.reset(); }
                if (newState == RecyclerView.SCROLL_STATE_IDLE && !externalScrubbing) {
                    boolean endedDrag = wasDragging; wasDragging = false;
                    int dir = dragTracker.consumeLastDirection();
                    updateStickState();
                    IdleEdgeAction dragAct = handleIdleDragEdge(rv, endedDrag, dir);
                    if (shouldAutoLoadOlderAfterDrag(dragAct, newerLoadRequested)) maybeLoadOlderIfUnscrollable();
                }
            }

            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (shouldIgnoreLayoutZeroScroll(dx, dy, rv.isInLayout())) return;
                boolean activeDrag = userDragging || externalScrubbing;
                if (dy < 0 && activeDrag) {
                    if (!isCurrentNearBottom(dragUnstickPx) && stickToBottom) { stickToBottom = false; notifyJumpBtn(); }
                } else if (!activeDrag || dy > 0) {
                    if (ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(
                        toggleAnchor.isUserExpandHold(), dy, isCurrentNearBottom(dragUnstickPx))) {
                        toggleAnchor.releaseUserExpandHold();
                    }
                    if (!externalScrubbing) updateStickState();
                }
                if (dy > 0) anchoredInitialMode = false;
                checkEdgePagination(dy < 0, dy > 0);
            }
        });
    }

    /** 纯 JVM 可测：拖拽已触发更新页或更新页在途时，本轮 IDLE 不再并发触发自动补旧（R2-M06）。 */
    public static boolean shouldAutoLoadOlderAfterDrag(IdleEdgeAction dragAct, boolean newerLoadRequested) { return dragAct != IdleEdgeAction.LOAD_NEWER && !newerLoadRequested; }

    /** 纯 JVM 可测：真实手指拖拽落定后的边界翻页决策（兼容不足一屏且仅有更新页/双向页场景）。 */
    public static IdleEdgeAction decideIdleDragEdgeAction(boolean endedDrag, boolean hasMoreOlder, boolean hasMoreNewer, boolean canScrollUp, boolean canScrollDown, int dragDirection) {
        return ChatPaginationDragHelper.decideIdleDragEdgeAction(endedDrag, hasMoreOlder, hasMoreNewer, canScrollUp, canScrollDown, dragDirection);
    }

    private IdleEdgeAction handleIdleDragEdge(RecyclerView rv, boolean endedDrag, int dragDirection) {
        IdleEdgeAction act = decideIdleDragEdgeAction(
            endedDrag, hasMoreOlder, hasMoreNewer, rv.canScrollVertically(-1), rv.canScrollVertically(1), dragDirection);
        if (act == IdleEdgeAction.LOAD_OLDER) checkEdgePagination(true, false);
        else if (act == IdleEdgeAction.LOAD_NEWER) { anchoredInitialMode = false; checkEdgePagination(false, true); }
        return act;
    }

    private void checkEdgePagination(boolean allowOlder, boolean allowNewer) {
        if (hasMoreOlder) {
            int first = layoutManager.findFirstVisibleItemPosition();
            if (first != RecyclerView.NO_POSITION && first > LOAD_OLDER_THRESHOLD + 2) olderCooldownUntilMs = 0L;
            if (allowOlder && first != RecyclerView.NO_POSITION && first <= LOAD_OLDER_THRESHOLD && !olderLoadRequested
                    && SystemClock.uptimeMillis() >= olderCooldownUntilMs) {
                olderLoadRequested = true;
                if (onNeedLoadOlder != null) onNeedLoadOlder.run();
            }
        }
        if (hasMoreNewer) {
            int count = adapter.getItemCount();
            int last = layoutManager.findLastVisibleItemPosition();
            if (last != RecyclerView.NO_POSITION && last < count - LOAD_OLDER_THRESHOLD - 2) newerCooldownUntilMs = 0L;
            if (allowNewer && shouldTriggerLoadNewer(hasMoreNewer, anchoredInitialMode, newerLoadRequested, last, count)
                    && SystemClock.uptimeMillis() >= newerCooldownUntilMs) {
                newerLoadRequested = true;
                if (onNeedLoadNewer != null) onNeedLoadNewer.run();
            }
        }
    }

    /** 纯 JVM 可测：外部滚动条快拖时是否应立刻解除贴底锁（上拖、离底超出阈值或跨页跳转且未到底）。 */
    public static boolean shouldUnstickOnExternalScrub(
        boolean stickToBottom, float prevFrac, float nextFrac, boolean jumped, boolean nearBottomByDragSlack
    ) {
        return stickToBottom && nextFrac < 0.999f && (jumped || nextFrac < prevFrac - 0.0005f || !nearBottomByDragSlack);
    }

    /** 纯 JVM 可测：列表自动跟底提交时，必须同时避开手指拖拽与外部滚动条快拖。 */
    public static boolean canAutoFollowOnCommit(boolean userDragging, boolean externalScrubbing, int scrollState) {
        return !userDragging && !externalScrubbing && scrollState != RecyclerView.SCROLL_STATE_DRAGGING;
    }

    public void onExternalScrubStart() { externalScrubbing = true; autoOlderGuard.reset(); }

    public void onExternalScrubProgress(float prevFrac, float nextFrac, boolean jumped) {
        externalScrubbing = true;
        if (nextFrac > prevFrac + 0.0005f) anchoredInitialMode = false;
        if (shouldUnstickOnExternalScrub(stickToBottom, prevFrac, nextFrac, jumped, isCurrentNearBottom(dragUnstickPx))) {
            stickToBottom = false; notifyJumpBtn();
        } else if (nextFrac >= 0.999f) {
            toggleAnchor.releaseUserExpandHold();
            if (!hasMoreNewer && !stickToBottom) { stickToBottom = true; notifyJumpBtn(); }
        }
        if (jumped && ((hasMoreOlder && nextFrac <= 0.05f) || (hasMoreNewer && nextFrac >= 0.95f))) {
            ChatExpandAnchorHelper.postAfterLayout(recyclerView, layoutManager,
                () -> checkEdgePagination(nextFrac <= 0.05f, nextFrac >= 0.95f));
        }
    }

    public void onExternalScrubEnd(float finalFrac, boolean movedUp, boolean movedDown) {
        externalScrubbing = false;
        ChatExpandAnchorHelper.postAfterLayout(recyclerView, layoutManager, () -> {
            if (externalScrubbing || userDragging) return;
            updateStickState();
            checkEdgePagination(movedUp || finalFrac <= 0.05f, movedDown || finalFrac >= 0.95f);
            maybeLoadOlderIfUnscrollable();
        });
    }

    public void setOnNeedLoadNewer(Runnable onNeedLoadNewer) { this.onNeedLoadNewer = onNeedLoadNewer; }

    public static boolean shouldTriggerLoadNewer(
        boolean hasMoreNewer, boolean anchoredInitialMode, boolean loadingNewer, int lastVisible, int itemCount
    ) {
        return hasMoreNewer && !anchoredInitialMode && !loadingNewer
            && itemCount > 0 && lastVisible >= 0 && lastVisible >= itemCount - LOAD_OLDER_THRESHOLD;
    }

    public void resetForNewSession() {
        stickToBottom = true; userDragging = false; wasDragging = false; externalScrubbing = false;
        dragTracker.reset(); pendingInitialScrollToEnd = true; anchoredInitialMode = false;
        pendingPrependCommit = false; pendingAnchorBlockId = ""; pendingAnchorTopOffset = 0;
        olderLoadRequested = false; olderCooldownUntilMs = 0L; newerLoadRequested = false; pendingNewerCommit = false; newerCooldownUntilMs = 0L;
        hasDroppedFromBottom = false; hasMoreOlder = false; hasMoreNewer = false;
        trackedOlderCursor = ""; autoOlderGuard.reset(); toggleAnchor.resetAll(); notifyJumpBtn();
    }

    public void setAnchoredInitialMode(boolean anchored) {
        anchoredInitialMode = anchored;
        if (anchored) { pendingInitialScrollToEnd = false; stickToBottom = false; }
        notifyJumpBtn();
    }

    public void setHasMoreOlder(boolean hasMoreOlder) {
        this.hasMoreOlder = hasMoreOlder;
        if (hasMoreOlder) scheduleUnscrollableOlderCheck();
    }
    public void setHasMoreOlder(boolean hasMoreOlder, String oldestCursor) { trackedOlderCursor = oldestCursor == null ? "" : oldestCursor; setHasMoreOlder(hasMoreOlder); }
    public void setHasMoreNewer(boolean hasMoreNewer) {
        if (hasMoreNewer) { stickToBottom = false; pendingInitialScrollToEnd = false; anchoredInitialMode = true; }
        if (this.hasMoreNewer != hasMoreNewer) { this.hasMoreNewer = hasMoreNewer; notifyJumpBtn(); }
    }

    /** 列表不足一屏（上下均不可滚）时自动补拉旧页，最多连续 3 次，0 增量或游标停滞即止（更新页在途时不并发拉旧页，R2-M06）。 */
    public void maybeLoadOlderIfUnscrollable() {
        if (!hasMoreOlder || olderLoadRequested || newerLoadRequested || adapter.getItemCount() <= 0) return;
        if (recyclerView.canScrollVertically(-1) || recyclerView.canScrollVertically(1)) return;
        if (!autoOlderGuard.canTrigger(false, false) || SystemClock.uptimeMillis() < olderCooldownUntilMs) return;
        autoOlderGuard.onTriggered(adapter.getBlockCount(), currentOlderMarker());
        olderLoadRequested = true;
        if (onNeedLoadOlder != null) onNeedLoadOlder.run();
    }

    private String currentOlderMarker() {
        if (!trackedOlderCursor.isEmpty()) return trackedOlderCursor;
        if (adapter.getBlockCount() <= 0) return "";
        var head = adapter.getBlock(0);
        return head != null && head.blockId() != null ? head.blockId() : "";
    }

    public void scheduleUnscrollableOlderCheck() {
        if (hasMoreOlder && !olderLoadRequested && !newerLoadRequested && adapter.getItemCount() > 0 && autoOlderGuard.canSchedule()) {
            ChatExpandAnchorHelper.postAfterLayout(recyclerView, layoutManager, this::maybeLoadOlderIfUnscrollable);
        }
    }

    public void markOlderLoadFinished() { autoOlderGuard.onPageResult(adapter.getBlockCount(), currentOlderMarker()); olderLoadRequested = false; olderCooldownUntilMs = 0L; }
    public void markOlderLoadFailed() { autoOlderGuard.onPageFailed(); olderCooldownUntilMs = SystemClock.uptimeMillis() + OLDER_RETRY_COOLDOWN_MS; olderLoadRequested = false; }

    public void markNewerLoadFinished() { markNewerLoadFinished(false); }
    public void markNewerLoadFinished(boolean pendingListCommit) {
        newerCooldownUntilMs = 0L; pendingNewerCommit = pendingListCommit;
        if (!pendingListCommit) newerLoadRequested = false;
    }
    public void markNewerLoadFailed() { newerCooldownUntilMs = SystemClock.uptimeMillis() + OLDER_RETRY_COOLDOWN_MS; pendingNewerCommit = false; newerLoadRequested = false; }
    public static boolean shouldScheduleAutoOlderOnCommit(boolean externalScrubbing, boolean completedNewerCommit, boolean newerLoadRequested) {
        return !externalScrubbing && !completedNewerCommit && !newerLoadRequested;
    }

    /** 标记用户主动展开/收起虚拟化工具组的锚点；展开时立即暂停流式自动贴底。 */
    public void prepareToggleAnchor(String blockId, boolean hasOffset, int topOffset, boolean expanding, boolean liveStreaming) {
        prepareToggleAnchor(blockId, hasOffset, topOffset, expanding, liveStreaming, false);
    }

    public void prepareToggleAnchor(
        String blockId, boolean hasOffset, int topOffset, boolean expanding, boolean liveStreaming, boolean clampCollapse
    ) {
        toggleAnchor.prepare(blockId, hasOffset, topOffset, expanding, liveStreaming, clampCollapse);
        if (expanding) { stickToBottom = false; notifyJumpBtn(); }
    }

    public void prepareToolPageAnchor(String groupId, boolean liveStreaming) {
        toggleAnchor.prepareToolPage(groupId, liveStreaming); stickToBottom = false; notifyJumpBtn();
    }
    public void clearPendingToggleAnchor() { toggleAnchor.clearPending(); }
    public void syncLiveHint(boolean live) { toggleAnchor.setLiveHint(live); }

    /** 就地折叠块（步骤/思考/子代理/代码块）展开时同步暂停流式自动贴底，收起时释放暂停态。 */
    public void markInPlaceExpand(boolean expanding, boolean liveStreaming) {
        toggleAnchor.onInPlaceToggle(expanding, liveStreaming);
        if (expanding) { stickToBottom = false; notifyJumpBtn(); }
    }

    /** 标记即将发生翻旧页提交（不在 diff 前冻结旧像素偏移）。 */
    public void preparePrependAnchor() { pendingPrependCommit = true; pendingAnchorBlockId = ""; pendingAnchorTopOffset = 0; }

    public void setHasDroppedFromBottom(boolean dropped) {
        if (this.hasDroppedFromBottom != dropped) { this.hasDroppedFromBottom = dropped; notifyJumpBtn(); }
    }

    /** 在 AdapterListUpdateCallback 派发首个更新前（UI 线程 0ms）采样实时顶部可见块，严禁调用 adapter.getBlock。 */
    public int samplePrependAnchorAtCommit() {
        toggleAnchor.resampleIfPending(recyclerView, layoutManager);
        if (!pendingPrependCommit) return -1;
        ChatPaginationDragHelper.TopAnchor top = ChatPaginationDragHelper.sampleTopAnchor(recyclerView, layoutManager);
        if (top == null) return -1;
        pendingAnchorBlockId = top.blockId();
        pendingAnchorTopOffset = top.topOffset();
        return top.pos();
    }

    /** 纯 JVM 可测：存在向后未加载内容或处于锚点跳转初开态时，不得自动滚动到锚点页底。 */
    public static boolean shouldKeepPendingInitialScrollToEnd(boolean pendingInitialScrollToEnd, boolean hasMoreNewerOrAnchored) {
        return pendingInitialScrollToEnd && !hasMoreNewerOrAnchored;
    }

    /** 纯 JVM 可测的提交后锚点决策器。 */
    public static PrependDecision decidePrependCommit(
        int itemCount, boolean pendingInitialScrollToEnd, boolean pendingPrependCommit, boolean pureTopPrepend,
        boolean hasAttachedChildren, boolean hasAnchorBlockId, boolean stickToBottom, boolean liveStreaming
    ) {
        return decidePrependCommit(itemCount, pendingInitialScrollToEnd, pendingPrependCommit, pureTopPrepend,
            hasAttachedChildren, hasAnchorBlockId, stickToBottom, liveStreaming, false);
    }

    public static PrependDecision decidePrependCommit(
        int itemCount, boolean pendingInitialScrollToEnd, boolean pendingPrependCommit, boolean pureTopPrepend,
        boolean hasAttachedChildren, boolean hasAnchorBlockId, boolean stickToBottom, boolean liveStreaming,
        boolean hasMoreNewerOrAnchored
    ) {
        return ChatPaginationDragHelper.decidePrependCommit(itemCount, pendingInitialScrollToEnd, pendingPrependCommit,
            pureTopPrepend, hasAttachedChildren, hasAnchorBlockId, stickToBottom, liveStreaming, hasMoreNewerOrAnchored);
    }

    /** AsyncListDiffer 提交完成后按策略保位、降级对齐或贴底跟随。 */
    public void onListCommitted(boolean liveStreaming) { onListCommitted(liveStreaming, false); }
    public void onListCommitted(boolean liveStreaming, boolean pureTopPrepend) {
        toggleAnchor.setLastLiveStreaming(liveStreaming);
        boolean completedNewerCommit = pendingNewerCommit;
        if (completedNewerCommit) { pendingNewerCommit = false; newerLoadRequested = false; }
        int count = adapter.getItemCount();
        String captured = pendingAnchorBlockId; int offset = pendingAnchorTopOffset;
        boolean anchoredOrMoreNewer = hasMoreNewer || anchoredInitialMode;
        if (anchoredOrMoreNewer) pendingInitialScrollToEnd = false;
        PrependDecision decision = decidePrependCommit(
            count, pendingInitialScrollToEnd, pendingPrependCommit, pureTopPrepend,
            layoutManager.getChildCount() > 0, !captured.isEmpty(), stickToBottom, liveStreaming, anchoredOrMoreNewer);
        if (count <= 0) { clearPrependState(); toggleAnchor.clearPending(); return; }
        if (decision == PrependDecision.SCROLL_BOTTOM && pendingInitialScrollToEnd) {
            pendingInitialScrollToEnd = false; clearPrependState(); olderCooldownUntilMs = 0L;
            scrollToBottomImmediate(); scheduleUnscrollableOlderCheck(); return;
        }
        if (anchoredOrMoreNewer) pendingInitialScrollToEnd = false;
        if (pendingPrependCommit) {
            autoOlderGuard.onPageResult(adapter.getBlockCount(), currentOlderMarker());
            clearPrependState(); olderCooldownUntilMs = 0L;
            boolean appliedToggle = decision == PrependDecision.SCROLL_FALLBACK
                && toggleAnchor.applyAndClear(recyclerView, layoutManager, adapter);
            toggleAnchor.clearPending();
            if (!appliedToggle && decision == PrependDecision.SCROLL_FALLBACK) {
                int newPos = adapter.findBlockPosition(captured);
                if (newPos >= 0) layoutManager.scrollToPositionWithOffset(newPos, offset);
            }
            if (decision == PrependDecision.SCROLL_FALLBACK) {
                ChatExpandAnchorHelper.postAfterLayout(recyclerView, layoutManager, () -> { updateStickState(); maybeLoadOlderIfUnscrollable(); });
            } else { updateStickState(); scheduleUnscrollableOlderCheck(); }
            return;
        }
        if (ChatExpandAnchorHelper.decideToggleCommit(
                count, pendingInitialScrollToEnd, anchoredOrMoreNewer, false, toggleAnchor.hasPending())
                == ChatExpandAnchorHelper.ExpandCommitAction.ANCHOR_TOGGLE) {
            toggleAnchor.applyAndClear(recyclerView, layoutManager, adapter);
            notifyJumpBtn();
            ChatExpandAnchorHelper.postAfterLayout(recyclerView, layoutManager, () -> { updateStickState(); maybeLoadOlderIfUnscrollable(); });
            return;
        }
        if (decision == PrependDecision.SCROLL_BOTTOM) {
            if (canAutoFollowOnCommit(userDragging, externalScrubbing, recyclerView.getScrollState())) scrollToBottomImmediate();
        } else if (!externalScrubbing) { updateStickState(); }
        if (shouldScheduleAutoOlderOnCommit(externalScrubbing, completedNewerCommit, newerLoadRequested)) scheduleUnscrollableOlderCheck();
    }

    private void clearPrependState() { pendingPrependCommit = false; pendingAnchorBlockId = ""; pendingAnchorTopOffset = 0; olderLoadRequested = false; }

    public static boolean isNearBottomPx(int range, int extent, int offset, int thresholdPx, boolean canScrollDown) {
        return !canScrollDown || range <= 0 || Math.max(0, range - extent - offset) <= Math.max(0, thresholdPx);
    }
    public static boolean shouldIgnoreLayoutZeroScroll(int dx, int dy, boolean inLayout) { return dx == 0 && dy == 0 && inLayout; }
    public static int computeHeightShrinkScrollDy(int newH, int oldH, boolean stickingToBottom, int itemCount) {
        return (stickingToBottom && itemCount > 0 && oldH > 0 && newH >= 0 && newH < oldH) ? (oldH - newH) : 0;
    }

    /** 高度收缩（软键盘落位/输入区增高）时在当前帧同步上滚补偿，防回跳闪烁。 */
    public void compensateHeightShrink(int deltaPx) {
        if (deltaPx <= 0 || adapter.getItemCount() <= 0) { updateStickState(); return; }
        if (recyclerView.getScrollState() == RecyclerView.SCROLL_STATE_SETTLING) recyclerView.stopScroll();
        if (recyclerView.getChildCount() > 0) recyclerView.scrollBy(0, deltaPx);
        updateStickState();
    }

    public void scrollToBottomImmediate() {
        anchoredInitialMode = false; toggleAnchor.resetAll(); recyclerView.stopScroll();
        int count = adapter.getItemCount();
        if (count <= 0) return;
        stickToBottom = true; pendingAnchorBlockId = "";
        layoutManager.scrollToPositionWithOffset(count - 1, -100000);
        if (recyclerView.isInLayout()) recyclerView.post(recyclerView::requestLayout);
        notifyJumpBtn();
    }

    public boolean isStickingToBottom() { return stickToBottom && !externalScrubbing; }

    private boolean isCurrentNearBottom(int thresholdPx) {
        int range = recyclerView.computeVerticalScrollRange(), extent = recyclerView.computeVerticalScrollExtent();
        int offset = recyclerView.computeVerticalScrollOffset();
        return isNearBottomPx(range, extent, offset, thresholdPx, range > extent && (offset + extent) < range);
    }

    public void updateStickState() {
        if (adapter.getItemCount() <= 0) { stickToBottom = true; notifyJumpBtn(); return; }
        if (layoutManager.findLastVisibleItemPosition() == RecyclerView.NO_POSITION) return;
        int range = recyclerView.computeVerticalScrollRange(), extent = recyclerView.computeVerticalScrollExtent();
        int offset = recyclerView.computeVerticalScrollOffset();
        boolean canDown = range > extent && (offset + extent) < range;
        boolean layoutPending = toggleAnchor.hasPending() || recyclerView.isLayoutRequested();
        if (ChatExpandAnchorHelper.shouldKeepUserExpandHold(
                toggleAnchor.isUserExpandHold(), canDown, toggleAnchor.lastLiveStreaming(), layoutPending)) {
            stickToBottom = false; notifyJumpBtn(); return;
        }
        toggleAnchor.releaseUserExpandHold();
        stickToBottom = !hasMoreNewer && isNearBottomPx(range, extent, offset, stickThresholdPx, canDown);
        notifyJumpBtn();
    }

    private void notifyJumpBtn() {
        boolean nextVisible = hasDroppedFromBottom || hasMoreNewer || (!stickToBottom && adapter.getBlockCount() > 4);
        if (nextVisible != lastJumpVisible) {
            lastJumpVisible = nextVisible;
            if (onJumpBottomVisibility != null) onJumpBottomVisibility.accept(nextVisible);
        }
    }
}
