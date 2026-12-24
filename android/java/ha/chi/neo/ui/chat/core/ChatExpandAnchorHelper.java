package ha.chi.neo.ui.chat.core;

import android.content.Context;
import android.graphics.Rect;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.widgets.ToolStepBatchHelper;

import java.util.List;
import java.util.function.Predicate;

/**
 * 聊天折叠块展开/收起向下锚点与焦点防劫持辅助（纯 JVM 可测决策 + RecyclerView 锚点采样）：
 * 1. 抑制非文本输入子控件（如消息底栏按钮、代码块底部展开按钮）在布局时抢占 LinearLayoutManager 锚点或触发上推滚动；
 * 2. 虚拟化工具组与就地折叠块展开时固定当前块顶边，并暂停流式 320dp 自动贴底直到用户主动回底。
 */
public final class ChatExpandAnchorHelper {
    public enum ExpandCommitAction {
        DELEGATE_STANDARD,
        ANCHOR_TOGGLE
    }

    public record AnchorSample(String blockId, int position, int topOffset, boolean valid) {
        public static final AnchorSample EMPTY = new AnchorSample("", -1, 0, false);
    }

    /**
     * 聊天流专用 LinearLayoutManager：
     * - 布局期间仅认可 EditText（如权限卡输入）作为焦点锚点，防止下方按钮接管锚点导致向上展开；
     * - 仅允许 EditText 触发 requestChildOnScreen / requestChildRectangleOnScreen 自动滚动；
     * - 支持在 onLayoutCompleted 后投递一次后置回调，确保在真实布局落位后再重算贴底态。
     */
    public static final class ChatLinearLayoutManager extends LinearLayoutManager {
        private boolean inLayoutChildren;
        private Runnable pendingAfterLayout;

        public ChatLinearLayoutManager(Context context) {
            super(context);
        }

        public void scheduleAfterNextLayout(RecyclerView rv, Runnable action) {
            if (rv == null || action == null) return;
            if (!rv.isLayoutRequested()) {
                rv.post(action);
                return;
            }
            pendingAfterLayout = () -> rv.post(action);
        }

        @Override
        public void onLayoutChildren(RecyclerView.Recycler recycler, RecyclerView.State state) {
            inLayoutChildren = true;
            try {
                super.onLayoutChildren(recycler, state);
            } finally {
                inLayoutChildren = false;
            }
        }

        @Override
        public void onLayoutCompleted(RecyclerView.State state) {
            super.onLayoutCompleted(state);
            Runnable next = pendingAfterLayout;
            if (next != null) {
                pendingAfterLayout = null;
                next.run();
            }
        }

        @Override
        public void onDetachedFromWindow(RecyclerView view, RecyclerView.Recycler recycler) {
            pendingAfterLayout = null;
            super.onDetachedFromWindow(view, recycler);
        }

        @Override
        public View getFocusedChild() {
            View focused = super.getFocusedChild();
            if (inLayoutChildren && focused != null && !isEditableFocused(focused)) {
                return null;
            }
            return focused;
        }

        @Override
        public boolean onRequestChildFocus(
            @NonNull RecyclerView parent,
            @NonNull RecyclerView.State state,
            @NonNull View child,
            View focused
        ) {
            if (!shouldAllowFocusScroll(isEditableView(focused) || isEditableFocused(child))) {
                return true;
            }
            return super.onRequestChildFocus(parent, state, child, focused);
        }

        @Override
        public boolean requestChildRectangleOnScreen(
            @NonNull RecyclerView parent,
            @NonNull View child,
            @NonNull Rect rect,
            boolean immediate,
            boolean focusedChildVisible
        ) {
            if (!shouldAllowFocusScroll(isEditableFocused(child))) {
                return false;
            }
            return super.requestChildRectangleOnScreen(parent, child, rect, immediate, focusedChildVisible);
        }
    }

    /** 挂在 ChatPaginationController 内的展开锚点与暂停贴底状态机（纯 JVM 可单测）。 */
    public static final class ToggleAnchorState {
        private String pendingBlockId = "";
        private String pendingPageGroupId = "";
        private boolean hasPendingOffset;
        private int pendingTopOffset;
        private boolean clampNonNegative;
        private boolean userExpandHold;
        private boolean lastLiveStreaming;
        private boolean liveHint;

        public void prepare(String blockId, boolean hasOffset, int topOffset, boolean expanding, boolean liveStreaming) {
            prepare(blockId, hasOffset, topOffset, expanding, liveStreaming, false);
        }

        public void prepare(
            String blockId,
            boolean hasOffset,
            int topOffset,
            boolean expanding,
            boolean liveStreaming,
            boolean clampNonNegativeOnCollapse
        ) {
            pendingPageGroupId = "";
            pendingBlockId = blockId == null ? "" : blockId;
            clampNonNegative = !expanding && clampNonNegativeOnCollapse;
            hasPendingOffset = !pendingBlockId.isEmpty() && hasOffset;
            pendingTopOffset = hasPendingOffset
                ? adjustAnchorOffsetPx(topOffset, clampNonNegativeOnCollapse, expanding) : 0;
            lastLiveStreaming = liveStreaming;
            userExpandHold = expanding;
        }

        /** 翻页固定目标页首行到顶边；不从旧页已挂载的组头或步骤行重采样偏移。 */
        public void prepareToolPage(String groupId, boolean liveStreaming) {
            clearPending();
            pendingPageGroupId = groupId == null ? "" : groupId;
            hasPendingOffset = !pendingPageGroupId.isEmpty();
            onInPlaceToggle(true, liveStreaming);
        }

        public void onInPlaceToggle(boolean expanding, boolean liveStreaming) {
            lastLiveStreaming = liveStreaming;
            userExpandHold = expanding;
        }

        public void setLastLiveStreaming(boolean liveStreaming) { this.lastLiveStreaming = liveStreaming; }
        public void setLiveHint(boolean liveHint) { this.liveHint = liveHint; }
        public boolean lastLiveStreaming() { return lastLiveStreaming || liveHint; }
        public boolean isUserExpandHold() { return userExpandHold; }
        public void releaseUserExpandHold() { userExpandHold = false; }
        public boolean hasPending() { return !pendingBlockId.isEmpty() || !pendingPageGroupId.isEmpty(); }
        public String pendingBlockId() { return pendingBlockId; }
        public boolean hasPendingOffset() { return hasPendingOffset; }
        public int pendingTopOffset() { return pendingTopOffset; }

        public void updateSampledOffset(int nextTopOffset) {
            if (!pendingBlockId.isEmpty()) {
                hasPendingOffset = true;
                pendingTopOffset = (clampNonNegative && nextTopOffset < 0) ? 0 : nextTopOffset;
            }
        }

        public void clearPending() {
            pendingBlockId = "";
            pendingPageGroupId = "";
            hasPendingOffset = false;
            pendingTopOffset = 0;
            clampNonNegative = false;
        }

        public void resetAll() {
            clearPending();
            userExpandHold = false;
            lastLiveStreaming = false;
            liveHint = false;
        }

        public void resampleIfPending(RecyclerView rv, LinearLayoutManager lm) {
            if (pendingBlockId.isEmpty() || rv == null || lm == null) return;
            AnchorSample fresh = captureAttachedBlockAnchor(rv, lm, pendingBlockId);
            if (fresh.valid()) {
                updateSampledOffset(fresh.topOffset());
            }
        }

        public int resolveBlockIndex(List<UiBlock> committed) {
            if (pendingPageGroupId.isEmpty()) return ChatAdapterDiffHelper.findBlockPosition(committed, pendingBlockId);
            for (int i = 0; i < committed.size(); i++) {
                if (committed.get(i) instanceof ToolStepRowBlock row && pendingPageGroupId.equals(row.groupBlockId())) return i;
            }
            return -1;
        }

        public boolean applyAndClear(RecyclerView rv, LinearLayoutManager lm, ChatAdapter adapter) {
            int index = hasPendingOffset && adapter != null ? resolveBlockIndex(adapter.currentBlocks()) : -1;
            int off = pendingTopOffset;
            clearPending();
            if (index < 0 || rv == null || lm == null) return false;
            int pos = adapter.adapterPositionForBlock(index);
            if (pos < 0) return false;
            lm.scrollToPositionWithOffset(pos, off);
            if (rv.isInLayout()) rv.post(rv::requestLayout);
            return true;
        }
    }

    private ChatExpandAnchorHelper() {}

    /** 在布局落位后执行一次回调（若当前未挂起布局则直接 post）。 */
    public static void postAfterLayout(RecyclerView rv, LinearLayoutManager lm, Runnable action) {
        if (rv == null || action == null) return;
        if (lm instanceof ChatLinearLayoutManager clm) {
            clm.scheduleAfterNextLayout(rv, action);
        } else {
            rv.post(action);
        }
    }

    /** 纯 JVM 可测：是否应以用户展开/收起锚点接管本次提交（首屏滚底与翻旧页优先）。 */
    public static ExpandCommitAction decideToggleCommit(
        int itemCount,
        boolean pendingInitialScrollToEnd,
        boolean hasMoreNewerOrAnchored,
        boolean pendingPrependCommit,
        boolean hasPendingToggleBlockId
    ) {
        if (itemCount <= 0) return ExpandCommitAction.DELEGATE_STANDARD;
        if (ChatPaginationController.shouldKeepPendingInitialScrollToEnd(pendingInitialScrollToEnd, hasMoreNewerOrAnchored)) {
            return ExpandCommitAction.DELEGATE_STANDARD;
        }
        if (pendingPrependCommit || !hasPendingToggleBlockId) {
            return ExpandCommitAction.DELEGATE_STANDARD;
        }
        return ExpandCommitAction.ANCHOR_TOGGLE;
    }

    /** 纯 JVM 可测：用户展开后若下方仍有内容、仍在流式输出或布局尚未完成，则保持暂不回吸 320dp 贴底。 */
    public static boolean shouldKeepUserExpandHold(boolean userExpandHold, boolean canScrollDown, boolean liveStreaming) {
        return shouldKeepUserExpandHold(userExpandHold, canScrollDown, liveStreaming, false);
    }

    public static boolean shouldKeepUserExpandHold(
        boolean userExpandHold,
        boolean canScrollDown,
        boolean liveStreaming,
        boolean layoutPending
    ) {
        return userExpandHold && (canScrollDown || liveStreaming || layoutPending);
    }

    /** 纯 JVM 可测：仅当用户主动下滚并贴近真实底部时释放展开暂停态。 */
    public static boolean shouldReleaseExpandHoldOnScroll(boolean userExpandHold, int dy, boolean nearBottomTight) {
        return userExpandHold && dy > 0 && nearBottomTight;
    }

    /** 纯 JVM 可测：仅允许可编辑输入控件触发焦点滚动，防止按钮焦点上推展开块。 */
    public static boolean shouldAllowFocusScroll(boolean focusedIsEditable) {
        return focusedIsEditable;
    }

    /** 纯 JVM 可测：计算锚点顶边偏移；底部触发收起的块（如代码块）若顶边在屏外则钳回 0。 */
    public static int computeAnchorOffsetPx(
        int decoratedTop,
        int paddingTop,
        boolean clampNonNegativeOnCollapse,
        boolean expanding
    ) {
        return adjustAnchorOffsetPx(decoratedTop - paddingTop, clampNonNegativeOnCollapse, expanding);
    }

    public static int adjustAnchorOffsetPx(int topOffsetPx, boolean clampNonNegativeOnCollapse, boolean expanding) {
        return (!expanding && clampNonNegativeOnCollapse && topOffsetPx < 0) ? 0 : topOffsetPx;
    }

    /** 纯 JVM 可测：优先匹配虚拟化步骤行（避免命中上方已展开的 ToolGroupBlock 组头）。 */
    public static boolean matchesToolStepOnRow(UiBlock block, String entryId) {
        if (!(block instanceof ToolStepRowBlock row) || entryId == null || entryId.isEmpty()) return false;
        String rowKey = row.stepKey();
        if (!rowKey.isEmpty() && (entryId.equals(rowKey) || entryId.startsWith(rowKey + ":"))) return true;
        for (int i = 0; i < row.entries().size(); i++) {
            String key = ToolStepBatchHelper.childStepKey(row.groupBlockId(), row.startIndex() + i, row.entries().get(i));
            if (entryId.equals(key)) return true;
        }
        return false;
    }

    /** 纯 JVM 可测：回退匹配独立思考块或单步解包 ToolGroupBlock。 */
    public static boolean matchesToolStepOnGroup(UiBlock block, String entryId) {
        if (!(block instanceof ToolGroupBlock tg) || entryId == null || entryId.isEmpty()) return false;
        String bid = tg.blockId();
        return (!bid.isEmpty() && (entryId.equals(bid) || entryId.startsWith(bid + ":")))
            || containsEntryId(tg.items(), entryId);
    }

    /** 纯 JVM 可测：判断 UiBlock 是否承载指定 entryId 的就地工具步骤/思考过程。 */
    public static boolean matchesToolStepEntry(UiBlock block, String entryId) {
        return matchesToolStepOnRow(block, entryId) || matchesToolStepOnGroup(block, entryId);
    }

    /** 纯 JVM 可测：虚拟化展开时子代理条挂在末行 ToolStepRowBlock，收起或单步解包时挂在 ToolGroupBlock。 */
    public static boolean matchesAgentsStripOnStepRow(UiBlock block, String groupBlockId) {
        return block instanceof ToolStepRowBlock row
            && groupBlockId != null && !groupBlockId.isEmpty()
            && row.last() && groupBlockId.equals(row.groupBlockId());
    }

    public static boolean matchesAgentsStripOnGroup(UiBlock block, String groupBlockId) {
        return block instanceof ToolGroupBlock tg
            && groupBlockId != null && !groupBlockId.isEmpty()
            && groupBlockId.equals(tg.blockId());
    }

    private static boolean containsEntryId(List<ToolEntry> entries, String entryId) {
        if (entries == null || entries.isEmpty()) return false;
        for (int i = 0, n = entries.size(); i < n; i++) {
            ToolEntry e = entries.get(i);
            if (e != null && entryId.equals(e.id())) return true;
        }
        return false;
    }

    public static AnchorSample captureAttachedBlockAnchor(RecyclerView rv, LinearLayoutManager lm, String blockId) {
        if (rv == null || lm == null || blockId == null || blockId.isEmpty()) return AnchorSample.EMPTY;
        int padTop = rv.getPaddingTop();
        for (int i = 0, n = rv.getChildCount(); i < n; i++) {
            View child = rv.getChildAt(i);
            if (child == null) continue;
            RecyclerView.ViewHolder vh = rv.getChildViewHolder(child);
            if (vh instanceof SafeBlockBinder.BlockViewHolder bvh && blockId.equals(bvh.boundBlockId)) {
                int pos = lm.getPosition(child);
                if (pos >= 0) {
                    return new AnchorSample(blockId, pos, lm.getDecoratedTop(child) - padTop, true);
                }
            }
        }
        return AnchorSample.EMPTY;
    }

    public static AnchorSample captureAttachedBlockAnchor(
        RecyclerView rv,
        LinearLayoutManager lm,
        ChatAdapter adapter,
        Predicate<UiBlock> matcher
    ) {
        if (rv == null || lm == null || adapter == null || matcher == null) return AnchorSample.EMPTY;
        int padTop = rv.getPaddingTop();
        for (int i = 0, n = rv.getChildCount(); i < n; i++) {
            View child = rv.getChildAt(i);
            if (child == null) continue;
            int pos = lm.getPosition(child);
            if (pos < 0) continue;
            UiBlock blk = adapter.getBlock(pos);
            if (blk == null || !matcher.test(blk)) continue;
            RecyclerView.ViewHolder vh = rv.getChildViewHolder(child);
            if (vh instanceof SafeBlockBinder.BlockViewHolder bvh
                && bvh.boundBlockId != null && !bvh.boundBlockId.isEmpty()
                && !bvh.boundBlockId.equals(blk.blockId())) {
                continue;
            }
            return new AnchorSample(blk.blockId(), pos, lm.getDecoratedTop(child) - padTop, true);
        }
        return AnchorSample.EMPTY;
    }

    public static AnchorSample captureToolStepAnchor(
        RecyclerView rv,
        LinearLayoutManager lm,
        ChatAdapter adapter,
        String entryId
    ) {
        if (entryId == null || entryId.isEmpty()) return AnchorSample.EMPTY;
        AnchorSample stepRow = captureAttachedBlockAnchor(
            rv, lm, adapter, blk -> matchesToolStepOnRow(blk, entryId)
        );
        if (stepRow.valid()) return stepRow;
        return captureAttachedBlockAnchor(rv, lm, adapter, blk -> matchesToolStepOnGroup(blk, entryId));
    }

    public static AnchorSample captureAgentsStripAnchor(
        RecyclerView rv,
        LinearLayoutManager lm,
        ChatAdapter adapter,
        String groupBlockId
    ) {
        if (groupBlockId == null || groupBlockId.isEmpty()) return AnchorSample.EMPTY;
        AnchorSample stepRow = captureAttachedBlockAnchor(
            rv, lm, adapter, blk -> matchesAgentsStripOnStepRow(blk, groupBlockId)
        );
        if (stepRow.valid()) return stepRow;
        return captureAttachedBlockAnchor(rv, lm, groupBlockId);
    }

    static boolean isEditableView(View v) {
        return v instanceof EditText;
    }

    static boolean isEditableFocused(View child) {
        if (child == null) return false;
        if (child instanceof EditText) return true;
        return child.findFocus() instanceof EditText;
    }
}
