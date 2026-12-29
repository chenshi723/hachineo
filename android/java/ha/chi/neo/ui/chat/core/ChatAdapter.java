package ha.chi.neo.ui.chat.core;

import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AdapterListUpdateCallback;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.chat.contract.BlockActionSink;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ToolPageBlock;
import ha.chi.neo.ui.model.ToolPageWindow;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/**
 * 144Hz 原生聊天流核心 Adapter：
 * - AsyncListDiffer（带 viewGen 守卫防切会话旧 Diff 回写）；
 * - 全部 12 类积木统一外套 BlockShellFrame + SafeBlockBinder；
 * - Store<ChatState> 挂在 Adapter / Controller 层（严禁挂 ViewHolder 退订）；
 * - 严禁 notifyDataSetChanged，主题/选字/尾块全部走局部 payload 通知。
 */
public final class ChatAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
    public interface OnListCommittedListener {
        void onListCommitted(boolean pureTopPrepend);
    }

    public static final int VT_UNKNOWN    = ChatViewTypes.VT_UNKNOWN;
    public static final int VT_MSG_HEADER = ChatViewTypes.VT_MSG_HEADER;
    public static final int VT_PARAGRAPH  = ChatViewTypes.VT_PARAGRAPH;
    public static final int VT_MSG_PROSE  = ChatViewTypes.VT_MSG_PROSE;
    public static final int VT_CODE       = ChatViewTypes.VT_CODE;
    public static final int VT_MERMAID    = ChatViewTypes.VT_MERMAID;
    public static final int VT_TABLE      = ChatViewTypes.VT_TABLE;
    public static final int VT_MATH       = ChatViewTypes.VT_MATH;
    public static final int VT_IMAGE      = ChatViewTypes.VT_IMAGE;
    public static final int VT_TOOL_GROUP = ChatViewTypes.VT_TOOL_GROUP;
    public static final int VT_PERM_CARD  = ChatViewTypes.VT_PERM_CARD;
    public static final int VT_NOTE       = ChatViewTypes.VT_NOTE;
    public static final int VT_DIVIDER      = ChatViewTypes.VT_DIVIDER;
    public static final int VT_MSG_FOOTER   = ChatViewTypes.VT_MSG_FOOTER;
    public static final int VT_PARA_USER    = ChatViewTypes.VT_PARA_USER;
    public static final int VT_PARA_HEADING = ChatViewTypes.VT_PARA_HEADING;
    public static final int VT_PARA_LIST    = ChatViewTypes.VT_PARA_LIST;
    public static final int VT_PARA_QUOTE   = ChatViewTypes.VT_PARA_QUOTE;
    public static final int VT_LIVE_FOOTER  = ChatViewTypes.VT_LIVE_FOOTER;
    public static final int VT_USER_BUBBLE_CLUSTER = ChatViewTypes.VT_USER_BUBBLE_CLUSTER;
    public static final int VT_USER_IMAGE_GRID     = ChatViewTypes.VT_USER_IMAGE_GRID;
    public static final int VT_AG_MARK             = ChatViewTypes.VT_AG_MARK;

    public static final long CLEAR_GRACE_MS = 64L;

    private final AsyncListDiffer<UiBlock> differ;
    private final BlockHostCallbacks callbacks;
    private final ImageFetcher imageFetcher;
    private final BlockActionSink actionSink;
    private final BlockActionSink guardedActionSink;
    private final boolean devMode;

    private NativeTheme theme;
    private final ChatAdapterDiffHelper.BinderSet binders;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private long activeViewGen;
    private long committedViewGen = -1L;
    private long projectedGen = -1L;
    private long pendingSubmitSeq;
    private long completedSubmitSeq;
    private int activeSchemaEpoch = 1;
    private long lastBlocksSeq = -1L;
    private long lastPrependSeq = -1L;
    private boolean lastLoadingInitial;
    private boolean lastLiveStreaming;
    private String lastError = "";
    private String activeCwd = "";
    private Runnable pendingClearTask;
    private Runnable storeUnsubscribe;
    private OnListCommittedListener onListCommitted;
    private final List<Runnable> commitListeners = new java.util.ArrayList<>();
    private Runnable onBeforePrependCommit;
    private IntSupplier onBeforeCommitDispatch;
    private final ChatStreamRevealer streamRevealer;
    private final PrependAwareUpdateCallback updateCallback = new PrependAwareUpdateCallback(
        new AdapterListUpdateCallback(this),
        () -> onBeforeCommitDispatch != null ? onBeforeCommitDispatch.getAsInt() : -1
    );
    private final Map<String, int[]> selectionRanges = new HashMap<>();
    private final Set<String> pendingPageClicks = new HashSet<>();
    private final Map<String, ToolPageWindow.Range> pinnedToolPages = new HashMap<>();
    private List<UiBlock> lastClusteredBlocks = List.of();
    private Map<String, ChatAdapterDiffHelper.CachedGroupRows> groupRowsCache = Collections.emptyMap();
    private List<UiBlock> committedList = List.of();
    private ChatAdapterDiffHelper.TailLiveReplace lastTailLiveReplace;
    private final IntConsumer userBubbleChangedNotifier = idx -> notifyItemChanged(idx, ChatAdapterDiffHelper.PAYLOAD_UPDATE);
    private ChatLiveFooterHelper.FooterState liveFooter = ChatLiveFooterHelper.HIDDEN;

    public static void configurePool(RecyclerView.RecycledViewPool pool) { ChatViewTypes.configurePool(pool); }
    /** 纯 JVM 可测 Differ 归一化：空/null 列表统一转为 null，恢复 AsyncListDiffer 同步快路径。 */
    public static List<UiBlock> normalizeForDiffer(List<UiBlock> blocks) { return ChatAdapterDiffHelper.normalizeForDiffer(blocks); }
    /** 纯 JVM 可测切会话延迟清屏守卫：仅当正在加载新会话首屏、块为空且当前有旧项时启用 64ms 宽限窗。 */
    public static boolean shouldDeferInitialClear(boolean loadingInitial, boolean blocksEmpty, boolean hasExistingItems) {
        return ChatAdapterDiffHelper.shouldDeferInitialClear(loadingInitial, blocksEmpty, hasExistingItems);
    }
    public static int computeUserBubbleGroupFlags(List<UiBlock> list, int position) { return ChatViewTypes.computeUserBubbleGroupFlags(list, position); }

    public ChatAdapter(NativeTheme theme, BlockHostCallbacks callbacks, ImageFetcher imageFetcher, BlockActionSink actionSink, boolean devMode) {
        this.theme = theme;
        this.callbacks = callbacks;
        this.imageFetcher = imageFetcher;
        this.actionSink = actionSink;
        this.guardedActionSink = actionSink == null ? null : (action, blockId, payload) -> {
            if (pendingClearTask != null || projectedGen != activeViewGen) return;
            actionSink.onBlockAction(action, blockId, payload);
        };
        this.devMode = devMode;
        this.binders = new ChatAdapterDiffHelper.BinderSet(theme);
        this.differ = ChatAdapterDiffHelper.createDiffer(updateCallback);
        this.streamRevealer = ChatStreamRevealer.forAdapter(this);
    }

    public void setOnListCommitted(OnListCommittedListener cb) { this.onListCommitted = cb; }
    public void addOnListCommittedListener(Runnable cb) { if (cb != null && !commitListeners.contains(cb)) commitListeners.add(cb); }
    public void removeOnListCommittedListener(Runnable cb) { commitListeners.remove(cb); }
    public void setOnBeforePrependCommit(Runnable cb) { this.onBeforePrependCommit = cb; }
    public void setOnBeforeCommitDispatch(IntSupplier cb) { this.onBeforeCommitDispatch = cb; }
    public void setOnTailRevealed(Runnable cb) { streamRevealer.setOnTailRevealed(cb); }
    public void setOverlayCovered(boolean covered) { streamRevealer.setOverlayCovered(covered, activeViewGen); }
    public void snapStreamingReveal() { streamRevealer.snapCurrent(activeViewGen); }
    public boolean isStreamRevealActive() { return streamRevealer.isActive(); }

    @Override public void onAttachedToRecyclerView(@NonNull RecyclerView rv) { super.onAttachedToRecyclerView(rv); streamRevealer.onAttached(rv); }
    @Override public void onDetachedFromRecyclerView(@NonNull RecyclerView rv) { streamRevealer.onDetached(rv); super.onDetachedFromRecyclerView(rv); }

    /** 在 Adapter / Controller 生命周期挂载 Store<ChatState> 订阅。 */
    public void attachStore(Store<ChatState> store) {
        detachStore();
        if (store == null) return;
        ChatState init = store.getState();
        if (init != null) {
            lastPrependSeq = init.prependSeq();
            lastLoadingInitial = init.loadingInitial();
            lastLiveStreaming = init.liveStreaming();
            lastError = init.error();
            activeCwd = init.cwd();
        }
        storeUnsubscribe = store.subscribe(this::onState);
    }

    public void detachStore() {
        cancelPendingClear();
        streamRevealer.reset();
        if (storeUnsubscribe != null) { storeUnsubscribe.run(); storeUnsubscribe = null; }
    }

    private void cancelPendingClear() {
        if (pendingClearTask != null) { mainHandler.removeCallbacks(pendingClearTask); pendingClearTask = null; }
    }

    private void recordStateSeqs(ChatState state) {
        activeViewGen = state.viewGen();
        activeSchemaEpoch = state.schemaEpoch();
        lastBlocksSeq = state.blocksSeq();
        lastPrependSeq = state.prependSeq();
        lastLoadingInitial = state.loadingInitial();
        lastLiveStreaming = state.liveStreaming();
        lastError = state.error();
        activeCwd = state.cwd();
    }

    private void onState(ChatState state) { applyState(state, false); }

    /** 切会话 / 清理 / 重载时在 UI 线程同步对齐 Adapter 与状态版本，消除 1 帧旧会话残影。 */
    public void syncImmediate(ChatState state) { applyState(state, true); }

    private void applyState(ChatState state, boolean forceSnap) {
        if (state == null || state.viewGen() < activeViewGen) return;
        boolean genChanged = state.viewGen() > activeViewGen;
        boolean wasLoadingInitial = lastLoadingInitial;
        if (genChanged) {
            streamRevealer.reset();
            pendingPageClicks.clear(); pinnedToolPages.clear(); groupRowsCache = Collections.emptyMap();
        }
        boolean cwdChanged = !Objects.equals(state.cwd(), activeCwd);
        boolean sameCore = !genChanged && state.blocksSeq() == lastBlocksSeq && state.prependSeq() == lastPrependSeq
            && state.loadingInitial() == lastLoadingInitial && Objects.equals(state.error(), lastError);
        if (sameCore) {
            if (state.liveStreaming() != lastLiveStreaming) {
                lastLiveStreaming = state.liveStreaming();
                streamRevealer.onLiveStreamingChanged(state.liveStreaming());
            }
            if (cwdChanged) {
                activeCwd = state.cwd();
                int count = getBlockCount();
                if (count > 0) notifyItemRangeChanged(0, count, ChatAdapterDiffHelper.PAYLOAD_UPDATE);
            }
            if (forceSnap && streamRevealer.isActive()) {
                streamRevealer.snapCurrent(activeViewGen);
            }
            return;
        }
        if (genChanged && shouldDeferInitialClear(state.loadingInitial(), state.blocks().isEmpty(), getBlockCount() > 0)) {
            cancelPendingClear();
            recordStateSeqs(state);
            // 立即递增 AsyncListDiffer 代号以作废旧会话在途异步 Diff，同时保留当前已展示快照 64ms 不闪屏
            lastClusteredBlocks = List.of();
            groupRowsCache = Collections.emptyMap();
            projectedGen = -1L;
            completedSubmitSeq = pendingSubmitSeq;
            differ.submitList(differ.getCurrentList());
            final long targetGen = state.viewGen();
            final List<UiBlock> emptyBlocks = state.blocks();
            pendingClearTask = () -> {
                pendingClearTask = null;
                if (targetGen != activeViewGen) return;
                streamRevealer.onStateBlocks(targetGen, emptyBlocks, false, true);
            };
            mainHandler.postDelayed(pendingClearTask, CLEAR_GRACE_MS);
            return;
        }
        if (!genChanged && pendingClearTask != null && state.loadingInitial() && state.blocks().isEmpty()) {
            lastLoadingInitial = state.loadingInitial();
            lastLiveStreaming = state.liveStreaming();
            lastError = state.error();
            return;
        }
        cancelPendingClear();
        boolean isPrepend = !genChanged && state.prependSeq() > lastPrependSeq;
        recordStateSeqs(state);
        if (isPrepend && onBeforePrependCommit != null) onBeforePrependCommit.run();
        boolean mustSnap = forceSnap || genChanged || isPrepend || wasLoadingInitial
            || state.loadingInitial() || state.hasMoreNewer();
        streamRevealer.onStateBlocks(state.viewGen(), state.blocks(), state.liveStreaming(), mustSnap);
    }

    public void submitBlocks(long viewGen, List<UiBlock> blocks, Runnable afterCommit) {
        submitBlocks(viewGen, blocks, afterCommit == null ? null : pureTopPrepend -> afterCommit.run());
    }

    public void submitBlocks(long viewGen, List<UiBlock> blocks, OnListCommittedListener afterCommit) {
        if (viewGen != activeViewGen) streamRevealer.reset();
        else streamRevealer.resetKeepingDirtyOverlays();
        submitBlocksInternal(viewGen, blocks, afterCommit, false);
    }

    void commitRevealedList(long viewGen, List<UiBlock> blocks, boolean followTail) {
        submitBlocksInternal(viewGen, blocks, onListCommitted, followTail);
    }
    boolean canApplyTailOverlay(long viewGen) { return viewGen == activeViewGen && pendingClearTask == null && projectedGen == activeViewGen; }
    List<UiBlock> currentDifferList() { return differ.getCurrentList(); }

    private void submitBlocksInternal(
        long viewGen, List<UiBlock> blocks, OnListCommittedListener afterCommit, boolean followTail
    ) {
        if (viewGen < activeViewGen) return;
        cancelPendingClear();
        streamRevealer.clearOverlay();
        if (viewGen != activeViewGen) { streamRevealer.clearDirtyOverlays(); pendingPageClicks.clear(); pinnedToolPages.clear(); groupRowsCache = Collections.emptyMap(); }
        activeViewGen = viewGen;
        projectedGen = viewGen;
        List<UiBlock> clustered = ChatAdapterDiffHelper.prepareListForSubmit(blocks);
        lastClusteredBlocks = clustered == null ? List.of() : clustered;
        List<UiBlock> projected = reprojectToolGroups(clustered);
        submitProjectedList(viewGen, projected, afterCommit, followTail);
    }

    private List<UiBlock> reprojectToolGroups(List<UiBlock> clustered) {
        Map<String, ChatAdapterDiffHelper.CachedGroupRows> nextCache = new HashMap<>();
        List<UiBlock> list = ChatAdapterDiffHelper.expandVirtualizedToolGroups(clustered, callbacks, groupRowsCache, nextCache, pinnedToolPages, activeViewGen);
        groupRowsCache = nextCache.isEmpty() ? Collections.emptyMap() : nextCache;
        if (!pinnedToolPages.isEmpty()) pinnedToolPages.keySet().retainAll(nextCache.keySet());
        return list;
    }

    private void submitProjectedList(long viewGen, List<UiBlock> list, OnListCommittedListener afterCommit) {
        submitProjectedList(viewGen, list, afterCommit, false);
    }

    private void submitProjectedList(
        long viewGen, List<UiBlock> list, OnListCommittedListener afterCommit, boolean followTail
    ) {
        final long commitGen = viewGen;
        final long mySeq = ++pendingSubmitSeq;
        updateCallback.reset();
        differ.submitList(list, () -> {
            completedSubmitSeq = Math.max(completedSubmitSeq, mySeq);
            PrependAwareUpdateCallback.BatchSnapshot snap = updateCallback.consumeBatchSnapshot();
            if (commitGen != activeViewGen) return;
            pendingPageClicks.clear(); // A winning diff now owns the visible buttons.
            boolean sameSession = commitGen == committedViewGen;
            committedViewGen = commitGen;
            List<UiBlock> prevCommitted = committedList;
            List<UiBlock> curDiffer = differ.getCurrentList();
            lastTailLiveReplace = sameSession ? ChatAdapterDiffHelper.detectTailLiveReplace(prevCommitted, curDiffer) : null;
            committedList = ChatAdapterDiffHelper.commitUserBubbleChanges(
                prevCommitted, curDiffer, snap, userBubbleChangedNotifier
            );
            streamRevealer.flushOverlayRebindsAfterCommit(prevCommitted, curDiffer, this);
            if (afterCommit != null) afterCommit.onListCommitted(snap.pureTopPrepend());
            if (!commitListeners.isEmpty()) for (Runnable r : List.copyOf(commitListeners)) r.run();
            if (followTail) streamRevealer.onRevealCommitLanded();
        });
    }

    public ChatAdapterDiffHelper.TailLiveReplace lastTailLiveReplace() { return lastTailLiveReplace; }
    public boolean hasPendingCommit() { return pendingSubmitSeq > completedSubmitSeq || pendingClearTask != null; }

    public void updateTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == this.theme) return;
        this.theme = nextTheme;
        binders.setTheme(nextTheme);
        int count = getItemCount();
        if (count > 0) notifyItemRangeChanged(0, count, ChatAdapterDiffHelper.PAYLOAD_THEME);
    }

    public void notifyBlockUpdated(String blockId) {
        notifyBlockUpdatedAsync(blockId);
    }

    /** 局部更新块或重投影虚拟化工具组；返回 true 表示已派发异步列表提交（将触发 onListCommitted）。 */
    public boolean notifyBlockUpdatedAsync(String blockId) {
        if (blockId == null || blockId.isEmpty() || pendingClearTask != null || projectedGen != activeViewGen) return false;
        if (ChatAdapterDiffHelper.containsToolGroup(lastClusteredBlocks, blockId)) {
            submitProjectedList(activeViewGen, reprojectToolGroups(lastClusteredBlocks), onListCommitted);
            return true;
        }
        int pos = ChatAdapterDiffHelper.findBlockPosition(differ.getCurrentList(), blockId);
        if (pos >= 0) notifyItemChanged(pos, ChatAdapterDiffHelper.PAYLOAD_UPDATE);
        return false;
    }

    /** A recycled/stale button must never page a different session, collapsed group or newer manual selection. */
    public void turnToolPage(ToolPageBlock button, Consumer<String> beforeSubmit) {
        if (button == null || pendingClearTask != null || committedViewGen != activeViewGen || projectedGen != activeViewGen) return;
        var cached = groupRowsCache.get(button.groupBlockId());
        if (cached == null || !button.equals(getBlock(findBlockPosition(button.blockId())))) return;
        int size = cached.source().items().size();
        var displayed = new ToolPageWindow.Range(button.start(), button.end());
        var pin = pinnedToolPages.get(button.groupBlockId());
        if (!ToolPageWindow.canTurn(size, pin, button, activeViewGen, pendingPageClicks.contains(button.groupBlockId()))) return;
        pendingPageClicks.add(button.groupBlockId());
        var dest = ToolPageWindow.move(size, displayed, button.older());
        if (dest == null) pinnedToolPages.remove(button.groupBlockId());
        else pinnedToolPages.put(button.groupBlockId(), dest);
        Map<String, ChatAdapterDiffHelper.CachedGroupRows> nextCache = new HashMap<>();
        var projected = ChatAdapterDiffHelper.expandVirtualizedToolGroups(lastClusteredBlocks, callbacks, groupRowsCache, nextCache, pinnedToolPages, activeViewGen);
        groupRowsCache = nextCache;
        beforeSubmit.accept(button.groupBlockId());
        submitProjectedList(activeViewGen, projected, onListCommitted);
    }

    public void notifyBlockPositionUpdated(int pos) {
        if (pos >= 0 && pos < getBlockCount()) notifyItemChanged(pos, ChatAdapterDiffHelper.PAYLOAD_UPDATE);
    }

    public void setSelectionRanges(Map<String, int[]> nextRanges) {
        Map<String, int[]> prev = new HashMap<>(selectionRanges);
        selectionRanges.clear();
        if (nextRanges != null) selectionRanges.putAll(nextRanges);
        ChatAdapterDiffHelper.dispatchSelectionDiff(differ.getCurrentList(), prev, selectionRanges, idx -> notifyItemChanged(idx, ChatAdapterDiffHelper.PAYLOAD_SEL));
    }

    public List<UiBlock> currentBlocks() { return Collections.unmodifiableList(differ.getCurrentList()); }
    public long committedViewGen() { return committedViewGen; }
    public int getBlockCount() { return differ.getCurrentList().size(); }
    public int adapterPositionForBlock(int blockIndex) { return ChatLiveFooterHelper.adapterPositionForBlock(blockIndex, getBlockCount()); }
    public int findBlockPosition(String blockId) { return ChatAdapterDiffHelper.findBlockPosition(differ.getCurrentList(), blockId); }

    public UiBlock getBlock(int position) {
        List<UiBlock> list = differ.getCurrentList();
        return streamRevealer.overlayOrOriginal(position >= 0 && position < list.size() ? list.get(position) : null);
    }

    public void setLiveFooter(ChatLiveFooterHelper.FooterState next) {
        ChatLiveFooterHelper.FooterState prev = this.liveFooter;
        this.liveFooter = ChatLiveFooterHelper.normalize(next);
        ChatLiveFooterHelper.applyFooterState(this, prev, this.liveFooter, getBlockCount());
    }

    @Override public int getItemCount() { return ChatLiveFooterHelper.itemCountFor(getBlockCount(), liveFooter.showFooter()); }

    @Override public int getItemViewType(int position) {
        if (ChatLiveFooterHelper.isLiveFooterPosition(position, getBlockCount(), liveFooter.showFooter())) return ChatViewTypes.VT_LIVE_FOOTER;
        return ChatViewTypes.viewTypeFor(getBlock(position));
    }

    @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        if (viewType == ChatViewTypes.VT_LIVE_FOOTER) return ChatLiveFooterHelper.createHolder(parent.getContext(), theme);
        return SafeBlockBinder.createHolder(parent.getContext(), binders.forType(viewType), theme, ChatViewTypes.typeLabel(viewType));
    }

    @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        onBindViewHolder(holder, position, Collections.emptyList());
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, @NonNull List<Object> payloads) {
        if (getItemViewType(position) == ChatViewTypes.VT_LIVE_FOOTER || holder instanceof ChatLiveFooterHelper.FooterViewHolder) {
            bindLiveFooter(holder);
            return;
        }
        bindInternal((SafeBlockBinder.BlockViewHolder) holder, position, payloads);
    }

    @Override
    public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewRecycled(holder);
        if (holder instanceof SafeBlockBinder.BlockViewHolder bh) {
            SafeBlockBinder.unbindHolder(bh, binders.forType(bh.getItemViewType()));
        }
    }

    private void bindLiveFooter(RecyclerView.ViewHolder holder) {
        if (holder instanceof ChatLiveFooterHelper.FooterViewHolder fh) {
            ChatLiveFooterHelper.bindHolder(fh, liveFooter.mode(), liveFooter.label(), theme, liveFooter.slow());
        }
    }

    private void bindInternal(SafeBlockBinder.BlockViewHolder holder, int position, List<Object> payloads) {
        List<UiBlock> currentList = differ.getCurrentList();
        UiBlock block = streamRevealer.overlayOrOriginal(position >= 0 && position < currentList.size() ? currentList.get(position) : null);
        int groupFlags = computeUserBubbleGroupFlags(currentList, position);
        int[] sel = block == null ? null : selectionRanges.get(block.blockId());
        int selS = sel != null && sel.length >= 2 ? sel[0] : -1;
        int selE = sel != null && sel.length >= 2 ? sel[1] : -1;
        SafeBlockBinder.bindHolder(
            holder, binders.forType(holder.getItemViewType()), block, payloads, theme,
            callbacks, imageFetcher, guardedActionSink, devMode, activeSchemaEpoch, selS, selE, groupFlags, activeCwd
        );
    }
}
