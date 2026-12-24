package ha.chi.neo.ui.chat.core;

import android.os.Looper;
import android.view.Choreographer;
import android.view.View;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.model.StreamRevealPlan;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.theme.UiMotion;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 聊天流式平滑揭示协调器（驱动 Choreographer VSYNC 步进 + O(1) 尾块局部刷新 + 轻量贴底跟随）：
 * - 常规流式单块增长走 IN_PLACE_TAIL_UPDATE（0 次 AsyncListDiffer、0 次三层 LRU 缓存污染）；
 * - 仅在首屏/切会话/翻页/跨块/完结时走 STRUCTURAL_SUBMIT，完结时一次性回填最终缓存；
 * - 不可见/退后台/关闭动效/解绑时立刻停帧并落定，保证 0 空转重绘；
 * - 通过可注入 FrameClock 支持纯 JVM / Tier-2 确定性逐帧回归测试。
 */
public final class ChatStreamRevealer {
    public interface FrameTick {
        void onFrame(long frameTimeNanos);
    }

    public interface FrameClock {
        void schedule(FrameTick tick);
        void cancel();
        default long nowNanos() { return 0L; }
    }

    public interface Sink {
        void onStructuralSubmit(long viewGen, List<UiBlock> displayedBlocks);
        default void onStructuralSubmit(long viewGen, List<UiBlock> displayedBlocks, boolean followTail) {
            onStructuralSubmit(viewGen, displayedBlocks);
        }
        boolean onInPlaceTailUpdate(long viewGen, UiBlock tailBlock);
        void onTailRevealed();
        boolean isListScrolling();
        boolean isSmoothRevealAllowed();
    }

    private static final class ChoreographerClock implements FrameClock {
        private Choreographer choreographer;
        private Choreographer.FrameCallback activeCallback;

        @Override
        public void schedule(FrameTick tick) {
            if (tick == null) return;
            cancel();
            try {
                if (Looper.myLooper() == null) return;
                if (choreographer == null) choreographer = Choreographer.getInstance();
                activeCallback = frameTimeNanos -> {
                    activeCallback = null;
                    tick.onFrame(frameTimeNanos);
                };
                choreographer.postFrameCallback(activeCallback);
            } catch (RuntimeException ignored) {
                /* 非 UI / Stub! 环境安全跳过帧调度，由上层即时落定 */
                activeCallback = null;
            }
        }

        @Override
        public void cancel() {
            if (choreographer != null && activeCallback != null) {
                try {
                    choreographer.removeFrameCallback(activeCallback);
                } catch (RuntimeException ignored) {
                    /* 忽略 Stub! 或销毁时移除异常 */
                }
            }
            activeCallback = null;
        }
        @Override
        public long nowNanos() {
            return System.nanoTime();
        }
    }

    static final int MATCH_NOT_FOUND = -1;
    static final int MATCH_VIEW_TYPE_MISMATCH = -2;

    private final StreamRevealPlan plan = new StreamRevealPlan();
    private final Sink sink;
    private final FrameClock clock;
    private final FrameTick frameTick = this::onChoreographerFrame;

    private long activeViewGen;
    private boolean frameScheduled;
    private boolean overlayCovered;
    private long lastFrameNanos;
    private long scheduledAtNanos;
    private long idleSinceNanos;
    private RecyclerView attachedRv;
    private Runnable onTailRevealed;
    private String tailOverlayId;
    private UiBlock tailOverlayBlock;
    private final Map<String, UiBlock> dirtyOverlays = new HashMap<>();

    public ChatStreamRevealer(Sink sink) {
        this(sink, new ChoreographerClock());
    }

    public ChatStreamRevealer(Sink sink, FrameClock clock) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    static ChatStreamRevealer forAdapter(ChatAdapter adapter) {
        ChatStreamRevealer[] holder = new ChatStreamRevealer[1];
        ChatStreamRevealer rev = new ChatStreamRevealer(new Sink() {
            @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks) {
                onStructuralSubmit(viewGen, blocks, false);
            }
            @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks, boolean followTail) {
                holder[0].clearOverlay();
                adapter.commitRevealedList(viewGen, blocks, followTail);
            }
            @Override public boolean onInPlaceTailUpdate(long viewGen, UiBlock tailBlock) {
                return holder[0].applyOverlayToAdapter(adapter, viewGen, tailBlock);
            }
            @Override public void onTailRevealed() {
                Runnable cb = holder[0].onTailRevealed;
                if (cb != null) cb.run();
            }
            @Override public boolean isListScrolling() {
                RecyclerView rv = holder[0].attachedRv;
                return rv != null && rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE;
            }
            @Override public boolean isSmoothRevealAllowed() {
                return isRecyclerViewEligible(holder[0].attachedRv, holder[0].overlayCovered);
            }
        });
        holder[0] = rev;
        return rev;
    }

    void setOnTailRevealed(Runnable cb) { this.onTailRevealed = cb; }
    void onRevealCommitLanded() { sink.onTailRevealed(); }
    void onAttached(RecyclerView rv) { this.attachedRv = rv; }
    void onDetached(RecyclerView rv) {
        if (this.attachedRv == rv) this.attachedRv = null;
        snapCurrent(activeViewGen);
        clearOverlay();
    }
    void clearOverlay() { tailOverlayId = null; tailOverlayBlock = null; }
    void clearDirtyOverlays() { dirtyOverlays.clear(); }
    void resetKeepingDirtyOverlays() { cancelFrame(); clearOverlay(); idleSinceNanos = 0L; plan.reset(); }

    void flushOverlayRebindsAfterCommit(List<UiBlock> prevCommitted, List<UiBlock> nextCommitted, ChatAdapter adapter) {
        if (dirtyOverlays.isEmpty()) return;
        List<String> rebindIds = collectDirtyOverlayRebinds(prevCommitted, nextCommitted, dirtyOverlays, tailOverlayId);
        for (int i = 0, n = rebindIds.size(); i < n; i++) {
            int rp = adapter.findBlockPosition(rebindIds.get(i));
            if (rp >= 0) adapter.notifyItemChanged(rp, ChatAdapterDiffHelper.PAYLOAD_UPDATE);
        }
    }

    public void setOverlayCovered(boolean covered, long viewGen) {
        if (this.overlayCovered == covered) return;
        this.overlayCovered = covered;
        if (covered) snapCurrent(viewGen);
    }

    UiBlock overlayOrOriginal(UiBlock block) {
        return (block != null && tailOverlayBlock != null && block.blockId().equals(tailOverlayId))
            ? tailOverlayBlock : block;
    }

    private boolean applyOverlayToAdapter(ChatAdapter adapter, long viewGen, UiBlock tailBlock) {
        if (tailBlock == null || !adapter.canApplyTailOverlay(viewGen)) return false;
        int pos = findMatchingTailPosition(adapter.currentDifferList(), tailBlock);
        if (pos >= 0) {
            tailOverlayId = tailBlock.blockId();
            tailOverlayBlock = tailBlock;
            dirtyOverlays.put(tailOverlayId, tailBlock);
            adapter.notifyItemChanged(pos, BlockBindContext.PAYLOAD_STREAM_REVEAL);
            return true;
        }
        if (pos == MATCH_NOT_FOUND && adapter.hasPendingCommit()) {
            tailOverlayId = tailBlock.blockId();
            tailOverlayBlock = tailBlock;
            dirtyOverlays.put(tailOverlayId, tailBlock);
            return true;
        }
        // ViewType 不一致时严禁提前安装新类型 overlay（防止旧 ViewHolder 强转崩溃）
        clearOverlay();
        return pos == MATCH_VIEW_TYPE_MISMATCH && adapter.hasPendingCommit();
    }

    public boolean isActive() {
        return plan.isActive();
    }

    public boolean isFrameScheduled() {
        return frameScheduled;
    }

    public void reset() {
        cancelFrame();
        clearOverlay();
        dirtyOverlays.clear();
        idleSinceNanos = 0L;
        plan.reset();
    }

    public void cancel() {
        cancelFrame();
    }

    public void onLiveStreamingChanged(boolean liveStreaming) {
        boolean stillActive = plan.onLiveStreamingChanged(liveStreaming);
        if (!stillActive) return;
        if (overlayCovered || !sink.isSmoothRevealAllowed()) {
            snapCurrent(activeViewGen);
        } else if (!frameScheduled) {
            scheduleNextFrame();
        }
    }

    /** 立即落定到当前权威目标并停止帧回调（用于退后台、覆盖遮挡、解绑或同步对齐）。 */
    public void snapCurrent(long viewGen) {
        cancelFrame();
        idleSinceNanos = 0L;
        if (!plan.isActive()) return;
        activeViewGen = viewGen;
        StreamRevealPlan.StepResult res = plan.snap(plan.authoritativeTarget(), false);
        dispatchResult(viewGen, res, false);
    }

    /** 接入新一帧 ChatState 块列表。 */
    public void onStateBlocks(long viewGen, List<UiBlock> blocks, boolean liveStreaming, boolean forceSnap) {
        activeViewGen = viewGen;
        boolean mustSnap = forceSnap || overlayCovered || !sink.isSmoothRevealAllowed();
        if (!mustSnap && !plan.isActive() && idleSinceNanos > 0L) {
            long now = clock.nowNanos();
            if (now > idleSinceNanos) {
                plan.onIdleElapsed((now - idleSinceNanos) / 1_000_000.0);
            }
        }
        idleSinceNanos = 0L;
        StreamRevealPlan.StepResult res = plan.onTargetUpdate(blocks, liveStreaming, mustSnap);
        if (!mustSnap && !plan.isActive() && liveStreaming) {
            long now = clock.nowNanos();
            if (now > 0L) idleSinceNanos = now;
        }
        boolean liveTail = !mustSnap && (res.needMoreFrames() || liveStreaming
            || (blocks != null && !blocks.isEmpty() && blocks.get(blocks.size() - 1).msgId().startsWith("live:")));
        dispatchResult(viewGen, res, liveTail);
        syncFrameLoopAfterDispatch();
    }

    private void onChoreographerFrame(long frameTimeNanos) {
        frameScheduled = false;
        if (!plan.isActive()) {
            lastFrameNanos = 0L;
            scheduledAtNanos = 0L;
            return;
        }
        if (overlayCovered || !sink.isSmoothRevealAllowed()) {
            snapCurrent(activeViewGen);
            return;
        }
        double dtMs;
        if (lastFrameNanos > 0L && frameTimeNanos > lastFrameNanos) {
            dtMs = (frameTimeNanos - lastFrameNanos) / 1_000_000.0;
        } else if (scheduledAtNanos > 0L && frameTimeNanos > scheduledAtNanos) {
            dtMs = Math.min(33.0, (frameTimeNanos - scheduledAtNanos) / 1_000_000.0);
        } else {
            dtMs = 16.0;
        }
        scheduledAtNanos = 0L;
        lastFrameNanos = frameTimeNanos;
        StreamRevealPlan.StepResult res = plan.tick(dtMs, sink.isListScrolling());
        if (!plan.isActive() && frameTimeNanos > 0L) {
            idleSinceNanos = frameTimeNanos;
        }
        dispatchResult(activeViewGen, res, true);
        syncFrameLoopAfterDispatch();
    }

    private void syncFrameLoopAfterDispatch() {
        if (plan.isActive()) {
            if (overlayCovered || !sink.isSmoothRevealAllowed()) {
                snapCurrent(activeViewGen);
            } else if (!frameScheduled) {
                scheduleNextFrame();
            }
        } else {
            cancelFrame();
        }
    }

    private void dispatchResult(long viewGen, StreamRevealPlan.StepResult res, boolean followTail) {
        if (res == null) return;
        if (res.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT) {
            sink.onStructuralSubmit(viewGen, res.displayedBlocks(), followTail);
        } else if (res.kind() == StreamRevealPlan.ActionKind.IN_PLACE_TAIL_UPDATE && res.tailBlock() != null) {
            boolean applied = sink.onInPlaceTailUpdate(viewGen, res.tailBlock());
            if (applied) {
                sink.onTailRevealed();
            } else {
                // 视图类型或底层列表不同步时安全降级为结构化提交
                StreamRevealPlan.StepResult fallback = plan.snap(plan.authoritativeTarget(), false);
                sink.onStructuralSubmit(viewGen, fallback.displayedBlocks(), followTail);
                cancelFrame();
            }
        }
    }

    private void scheduleNextFrame() {
        frameScheduled = true;
        if (lastFrameNanos == 0L) scheduledAtNanos = clock.nowNanos();
        clock.schedule(frameTick);
        // 若 Choreographer 不可用（例如无 Looper），立即落定避免内容滞留
        if (!frameScheduled) return;
        if (clock instanceof ChoreographerClock cc && cc.activeCallback == null) {
            frameScheduled = false;
            snapCurrent(activeViewGen);
        }
    }

    private void cancelFrame() {
        frameScheduled = false;
        lastFrameNanos = 0L;
        scheduledAtNanos = 0L;
        clock.cancel();
    }

    /** 倒序 O(1) 查找当前列表中同 blockId 位置：>=0 同 ViewType，-1 未找到，-2 ViewType 不一致。 */
    static int findMatchingTailPosition(List<UiBlock> list, UiBlock tailBlock) {
        if (list == null || list.isEmpty() || tailBlock == null) return MATCH_NOT_FOUND;
        String id = tailBlock.blockId();
        int targetVt = ChatViewTypes.viewTypeFor(tailBlock);
        for (int i = list.size() - 1; i >= 0; i--) {
            UiBlock b = list.get(i);
            if (b != null && id.equals(b.blockId())) {
                return ChatViewTypes.viewTypeFor(b) == targetVt ? i : MATCH_VIEW_TYPE_MISMATCH;
            }
        }
        return MATCH_NOT_FOUND;
    }

    /** 纯 JVM 可测：在赢得竞态的 AsyncListDiffer 落盘时核对所有脏覆盖槽，防止中间提交被覆盖导致残留旧瞬态文本。 */
    static List<String> collectDirtyOverlayRebinds(
        List<UiBlock> prevCommitted, List<UiBlock> nextCommitted,
        Map<String, UiBlock> dirtyOverlays, String activeOverlayId
    ) {
        if (dirtyOverlays == null || dirtyOverlays.isEmpty()) return List.of();
        List<String> out = null;
        Iterator<Map.Entry<String, UiBlock>> it = dirtyOverlays.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, UiBlock> e = it.next();
            String id = e.getKey();
            if (id != null && id.equals(activeOverlayId)) continue;
            it.remove();
            if (needsOverlayRevertRebind(prevCommitted, nextCommitted, id, e.getValue())) {
                if (out == null) out = new ArrayList<>(2);
                out.add(id);
            }
        }
        return out == null ? List.of() : out;
    }

    /** 纯 JVM 可测：当覆盖槽显示过瞬态内容而底层 Differ 列表与新提交相等时，需显式补发局部刷新清掉残留文本。 */
    static boolean needsOverlayRevertRebind(
        List<UiBlock> currentDifferList, List<UiBlock> nextList, String prevOverlayId, UiBlock prevOverlayBlock
    ) {
        if (prevOverlayId == null || prevOverlayId.isEmpty() || prevOverlayBlock == null) return false;
        UiBlock oldItem = findByIdReverse(currentDifferList, prevOverlayId);
        if (oldItem == null) return false;
        UiBlock newItem = findByIdReverse(nextList, prevOverlayId);
        return newItem != null && Objects.equals(oldItem, newItem) && !Objects.equals(prevOverlayBlock, newItem);
    }

    private static UiBlock findByIdReverse(List<UiBlock> list, String id) {
        if (list == null || list.isEmpty() || id == null) return null;
        for (int i = list.size() - 1; i >= 0; i--) {
            UiBlock b = list.get(i);
            if (b != null && id.equals(b.blockId())) return b;
        }
        return null;
    }

    /** 纯 JVM 可测：计算视口可见性、遮挡态与动效开关组合判定。 */
    public static boolean isViewEligibleForSmoothReveal(boolean motionEnabled, boolean attached, boolean shown, boolean windowVisible) {
        return isViewEligibleForSmoothReveal(motionEnabled, attached, shown, windowVisible, false);
    }

    public static boolean isViewEligibleForSmoothReveal(
        boolean motionEnabled, boolean attached, boolean shown, boolean windowVisible, boolean overlayCovered
    ) {
        return motionEnabled && attached && shown && windowVisible && !overlayCovered;
    }

    static boolean isRecyclerViewEligible(RecyclerView rv, boolean overlayCovered) {
        if (!UiMotion.enabled() || overlayCovered || rv == null) return false;
        return isViewEligibleForSmoothReveal(
            true, rv.isAttachedToWindow(), rv.isShown(), rv.getWindowVisibility() == View.VISIBLE, false
        );
    }

    /** 纯 JVM 可测：计算流式尾块增长后的像素溢出量（<=0 表示当前行高未变，无需任何滚动）。 */
    public static int computeTailOverflowPx(int childDecoratedBottom, int viewportHeight, int paddingBottom) {
        if (viewportHeight <= 0) return 0;
        return Math.max(0, childDecoratedBottom - (viewportHeight - paddingBottom));
    }

    /** 贴底且未拖动时按溢出像素轻量 scrollBy(0, overflow)，返回是否执行了滚动偏移。 */
    public static boolean followStreamingTail(
        RecyclerView rv, LinearLayoutManager lm, int itemCount,
        boolean stickingToBottom, Runnable fallbackScrollBottom
    ) {
        if (rv == null || lm == null || itemCount <= 0 || !stickingToBottom) return false;
        if (rv.getHeight() <= 0 || rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) return false;
        View lastChild = lm.findViewByPosition(itemCount - 1);
        if (lastChild != null) {
            int overflow = computeTailOverflowPx(lm.getDecoratedBottom(lastChild), rv.getHeight(), rv.getPaddingBottom());
            if (overflow > 0) {
                rv.scrollBy(0, overflow);
                return true;
            }
            return false;
        }
        if (fallbackScrollBottom != null) fallbackScrollBottom.run();
        return false;
    }
}
