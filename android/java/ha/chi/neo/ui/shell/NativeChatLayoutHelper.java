package ha.chi.neo.ui.shell;

import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.chat.core.ChatAdapter;
import ha.chi.neo.ui.chat.core.ChatAdapterDiffHelper;
import ha.chi.neo.ui.chat.core.ChatExpandAnchorHelper;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.chat.core.ChatSelectionOverlay;
import ha.chi.neo.ui.chat.core.ChatStreamRevealer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ChatScrollbarOverlay;
import ha.chi.neo.ui.widgets.EdgeFadeOverlay;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 聊天列表分页滚动、实时贴底、选中浮条与 Chrome 浮层装配辅助（抽离自 NativeChatView）。
 */
final class NativeChatLayoutHelper {
    private final NativeChatController controller;
    private final NativeChatChrome chrome;
    private final ChatAdapter adapter;
    private final RecyclerView recyclerView;
    private final LinearLayoutManager layoutManager;
    private final EdgeFadeOverlay edgeFade;
    private final ChatScrollbarOverlay scrollbar;
    private final Runnable onUserDragScroll;
    private ChatPaginationController pagination;
    private final ChatLivenessSync liveSync;
    private final ChatSelectionOverlay selectionOverlay;

    private long lastChromeViewGen = -1L;
    private volatile boolean destroyed;
    private boolean stickUpdatePending;
    private boolean tailFollowPending;
    private boolean tailFollowPreDrawRetried;
    private int preCommitFirstPos = -1;
    private int preCommitTopOffset;
    private ViewTreeObserver tailFollowVto;
    private final Runnable stickUpdateTask = () -> {
        stickUpdatePending = false;
        if (!destroyed) pagination.updateStickState();
    };
    private final Runnable fallbackScrollBottomTask = () -> {
        if (!destroyed) pagination.scrollToBottomImmediate();
    };
    private final ViewTreeObserver.OnPreDrawListener tailFollowPreDraw = new ViewTreeObserver.OnPreDrawListener() {
        @Override public boolean onPreDraw() {
            removeTailFollowPreDraw();
            if (destroyed || !pagination.isStickingToBottom()) return true;
            boolean scrolled = ChatStreamRevealer.followStreamingTail(
                recyclerView, layoutManager, adapter.getItemCount(),
                true, () -> recyclerView.post(fallbackScrollBottomTask)
            );
            if (scrolled && recyclerView.isLayoutRequested() && !tailFollowPreDrawRetried) {
                tailFollowPreDrawRetried = true;
                return false;
            }
            tailFollowPreDrawRetried = false;
            return true;
        }
    };
    private final View.OnAttachStateChangeListener detachSnapListener = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View v) {}
        @Override public void onViewDetachedFromWindow(View v) {
            removeTailFollowPreDraw();
            if (!destroyed) adapter.snapStreamingReveal();
        }
    };

    NativeChatLayoutHelper(NativeChatController controller, NativeChatChrome chrome, ChatAdapter adapter,
                           RecyclerView recyclerView, LinearLayoutManager layoutManager, FrameLayout listHost,
                           NativeTheme theme, BiConsumer<String, String> onCopyText, Runnable onUserDragScroll) {
        this.controller = controller; this.chrome = chrome; this.adapter = adapter;
        this.recyclerView = recyclerView; this.layoutManager = layoutManager;
        this.onUserDragScroll = onUserDragScroll;

        this.pagination = new ChatPaginationController(recyclerView, layoutManager, adapter,
            () -> controller.loadOlderPage(this::markOlderDone, this::markOlderFailed),
            chrome::setJumpBottomVisible);
        this.pagination.setOnNeedLoadNewer(() -> controller.loadNewerPage(this::markNewerDone, this::markNewerFailed, pagination::resetForNewSession));

        this.edgeFade = EdgeFadeOverlay.installOn(listHost, recyclerView, theme);
        this.scrollbar = ChatScrollbarOverlay.installOn(listHost, recyclerView, theme, new ChatScrollbarOverlay.ScrubListener() {
            @Override public void onScrubStart() {
                pagination.onExternalScrubStart();
                notifyUserDragScroll();
            }
            @Override public void onScrubProgress(float prevFrac, float nextFrac, boolean jumped) {
                pagination.onExternalScrubProgress(prevFrac, nextFrac, jumped);
            }
            @Override public void onScrubEnd(float finalFrac, boolean movedUp, boolean movedDown) {
                pagination.onExternalScrubEnd(finalFrac, movedUp, movedDown);
            }
        });
        chrome.attachOverlays(listHost);

        recyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(@androidx.annotation.NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) notifyUserDragScroll();
            }
        });
        this.liveSync = new ChatLivenessSync(controller, chrome, adapter, pagination);
        controller.setOnLivenessChanged(() -> liveSync.onStateOrLivenessChanged(controller.store().getState()));
        adapter.setOnBeforePrependCommit(pagination::preparePrependAnchor);
        adapter.setOnBeforeCommitDispatch(() -> {
            sampleTailLiveAnchorBeforeCommit();
            return pagination.samplePrependAnchorAtCommit();
        });
        adapter.setOnTailRevealed(this::postFollowStreamingTail);
        adapter.setOnListCommitted(pureTopPrepend -> {
            ChatState st = controller.store().getState();
            if (st.hasMoreNewer()) pagination.setHasMoreNewer(true);
            pagination.syncLiveHint(isExpandOrPaginationLiveNow());
            ChatAdapterDiffHelper.TailLiveReplace repl = pureTopPrepend ? null : adapter.lastTailLiveReplace();
            if (repl != null && !pagination.isStickingToBottom() && !st.hasMoreNewer()
                    && preCommitFirstPos >= repl.prevLiveStart()) {
                int target = repl.mapPosition(preCommitFirstPos);
                if (target >= 0 && target < adapter.getItemCount()) {
                    layoutManager.scrollToPositionWithOffset(target, preCommitTopOffset);
                }
            }
            preCommitFirstPos = -1;
            pagination.onListCommitted(
                shouldFollowTailOnListCommit(st.liveStreaming(), adapter.isStreamRevealActive(), repl != null),
                pureTopPrepend
            );
        });
        recyclerView.addOnAttachStateChangeListener(detachSnapListener);
        adapter.attachStore(controller.store());

        this.selectionOverlay = new ChatSelectionOverlay(recyclerView, adapter, theme, onCopyText);
        this.selectionOverlay.setOnSelectionStateChanged(() -> chrome.setSelectionBarVisible(selectionOverlay.hasPointerSelection()));
        recyclerView.addOnItemTouchListener(selectionOverlay);
        recyclerView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int newH = b - t, oldH = ob - ot;
            if (shouldReStickOnHeightShrink(newH, oldH, pagination.isStickingToBottom(), adapter.getItemCount())) {
                pagination.compensateHeightShrink(oldH - newH);
            } else {
                pagination.updateStickState();
            }
        });
    }

    static boolean shouldReStickOnHeightShrink(int newH, int oldH, boolean stickingToBottom, int itemCount) {
        return stickingToBottom && itemCount > 0 && oldH > 0 && newH >= 0 && newH < oldH;
    }

    void scrollToBlockPosition(int index) {
        if (index < 0 || index >= adapter.getBlockCount()) return;
        int pos = adapter.adapterPositionForBlock(index);
        if (pos < 0 || pos >= adapter.getItemCount()) return;
        recyclerView.stopScroll();
        pagination.clearPendingToggleAnchor();
        if (controller.store().getState().hasMoreNewer()) {
            pagination.setAnchoredInitialMode(true);
        }
        layoutManager.scrollToPositionWithOffset(pos, Math.max(0, recyclerView.getHeight() / 4));
        pagination.updateStickState();
        pagination.scheduleUnscrollableOlderCheck();
    }

    boolean scrollToPermId(String permId) {
        if (permId == null || permId.isEmpty()) return false;
        List<UiBlock> list = adapter.currentBlocks();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) instanceof PermCardBlock pc && permId.equals(pc.permId())) { scrollToBlockPosition(i); return true; }
        }
        return false;
    }

    void resetViewCaches(ShellLayoutHelper.FoldState foldState) {
        foldState.clear();
        selectionOverlay.clearPointerSelection();
        chrome.resetBannerDebounce();
        liveSync.reset();
        pagination.resetForNewSession();
        scrollbar.resetHidden();
    }

    void applyScrollbarEdgeInsets(int insetL, int insetR, boolean fromMeasure) {
        scrollbar.applyEdgeInsets(insetL, insetR, fromMeasure);
    }

    void setImeOverlayTranslationY(float overlayTy) {
        scrollbar.setImeBottomLiftPx(Math.max(0f, -overlayTy));
    }

    private void notifyUserDragScroll() {
        if (!destroyed && onUserDragScroll != null) onUserDragScroll.run();
    }

    void prepareAnchoredOpen() { pagination.setAnchoredInitialMode(true); }

    void renderChrome(ChatState s) {
        if (destroyed || s == null || s.viewGen() < lastChromeViewGen) return;
        lastChromeViewGen = s.viewGen();
        chrome.renderChrome(s);
        liveSync.onStateOrLivenessChanged(s);
        pagination.syncLiveHint(isExpandOrPaginationLiveNow());
        pagination.setHasMoreOlder(s.hasMoreOlder(), s.oldestCursor());
        pagination.setHasMoreNewer(s.hasMoreNewer());
        pagination.setHasDroppedFromBottom(s.droppedFromBottom() > 0);
    }

    void onJumpBottomClicked(ShellLayoutHelper.FoldState foldState, Runnable syncImmediate) {
        if (controller.store().getState().canLoadNewerOrJumpLatest()) {
            controller.reloadLatestKeepingView(() -> { recyclerView.stopScroll(); resetViewCaches(foldState); });
            syncImmediate.run();
        } else {
            pagination.scrollToBottomImmediate();
        }
    }

    void onCopySelectionClicked() { selectionOverlay.copyPointerSelection(); }
    String consumePointerSelection() { return selectionOverlay.consumePointerSelection(); }
    void onClearSelectionClicked() { selectionOverlay.clearPointerSelection(); }
    boolean hasActiveSelection() { return selectionOverlay.hasPointerSelection(); }
    boolean isStickingToBottom() { return pagination.isStickingToBottom(); }
    private void markOlderDone() { pagination.markOlderLoadFinished(); }
    private void markOlderFailed() { pagination.markOlderLoadFailed(); }
    private void markNewerDone(boolean listChanged) { pagination.markNewerLoadFinished(listChanged); }
    private void markNewerFailed() { pagination.markNewerLoadFailed(); }

    void postUpdateStickState() {
        if (destroyed || stickUpdatePending) return;
        stickUpdatePending = true;
        recyclerView.post(stickUpdateTask);
    }

    private void postFollowStreamingTail() {
        if (tailFollowPending && (tailFollowVto == null || !tailFollowVto.isAlive())) {
            removeTailFollowPreDraw();
        }
        if (destroyed || tailFollowPending || !pagination.isStickingToBottom() || !recyclerView.isAttachedToWindow()) return;
        ViewTreeObserver vto = recyclerView.getViewTreeObserver();
        if (vto == null || !vto.isAlive()) return;
        tailFollowPending = true;
        tailFollowPreDrawRetried = false;
        tailFollowVto = vto;
        vto.addOnPreDrawListener(tailFollowPreDraw);
    }

    private void removeTailFollowPreDraw() {
        tailFollowPending = false;
        ViewTreeObserver vto = tailFollowVto;
        tailFollowVto = null;
        if (vto != null && vto.isAlive()) {
            vto.removeOnPreDrawListener(tailFollowPreDraw);
        } else {
            ViewTreeObserver cur = recyclerView.getViewTreeObserver();
            if (cur != null && cur.isAlive()) cur.removeOnPreDrawListener(tailFollowPreDraw);
        }
    }

    /** 展开/收起虚拟化工具组时锁定组头顶边并暂停流式贴底，防止组头被向上推走。 */
    void onToggleToolGroup(String blockId) {
        if (destroyed || blockId == null || blockId.isEmpty()) return;
        boolean willExpand = !controller.isToolExpanded(blockId);
        boolean live = isExpandOrPaginationLiveNow();
        recyclerView.stopScroll();
        ChatExpandAnchorHelper.AnchorSample sample =
            ChatExpandAnchorHelper.captureAttachedBlockAnchor(recyclerView, layoutManager, blockId);
        pagination.prepareToggleAnchor(blockId, sample.valid(), sample.topOffset(), willExpand, live);
        controller.toggleToolExpanded(blockId);
        if (!adapter.notifyBlockUpdatedAsync(blockId)) {
            pagination.clearPendingToggleAnchor();
            if (sample.valid() && sample.position() >= 0) {
                layoutManager.scrollToPositionWithOffset(sample.position(), sample.topOffset());
                if (recyclerView.isInLayout()) recyclerView.post(recyclerView::requestLayout);
            }
        }
        postUpdateStickState();
    }

    void onToolPage(ha.chi.neo.ui.model.ToolPageBlock button) {
        if (destroyed) return;
        adapter.turnToolPage(button, groupId -> {
            recyclerView.stopScroll();
            pagination.prepareToolPageAnchor(groupId, isExpandOrPaginationLiveNow());
        });
    }

    void onInPlaceToolStepToggled(String entryId, boolean expanded) {
        if (destroyed || entryId == null || entryId.isEmpty()) return;
        ChatExpandAnchorHelper.AnchorSample sample =
            ChatExpandAnchorHelper.captureToolStepAnchor(recyclerView, layoutManager, adapter, entryId);
        anchorInPlaceToggle(sample, expanded, false);
    }

    void onInPlaceAgentsStripToggled(String groupBlockId, boolean expanded) {
        if (destroyed || groupBlockId == null || groupBlockId.isEmpty()) return;
        ChatExpandAnchorHelper.AnchorSample sample =
            ChatExpandAnchorHelper.captureAgentsStripAnchor(recyclerView, layoutManager, adapter, groupBlockId);
        anchorInPlaceToggle(sample, expanded, false);
    }

    void onInPlaceCodeToggled(String blockId, boolean expanded) {
        if (destroyed || blockId == null || blockId.isEmpty()) return;
        ChatExpandAnchorHelper.AnchorSample sample =
            ChatExpandAnchorHelper.captureAttachedBlockAnchor(recyclerView, layoutManager, blockId);
        anchorInPlaceToggle(sample, expanded, true);
    }

    private void anchorInPlaceToggle(ChatExpandAnchorHelper.AnchorSample sample, boolean expanded, boolean clampCollapse) {
        recyclerView.stopScroll();
        boolean live = isExpandOrPaginationLiveNow();
        if (sample.valid() && sample.position() >= 0) {
            int offset = ChatExpandAnchorHelper.adjustAnchorOffsetPx(sample.topOffset(), clampCollapse, expanded);
            if (adapter.hasPendingCommit()) {
                pagination.prepareToggleAnchor(sample.blockId(), true, offset, expanded, live, clampCollapse);
            } else {
                pagination.markInPlaceExpand(expanded, live);
            }
            layoutManager.scrollToPositionWithOffset(sample.position(), offset);
            if (recyclerView.isInLayout()) recyclerView.post(recyclerView::requestLayout);
        } else {
            pagination.markInPlaceExpand(expanded, live);
        }
        if (!destroyed) {
            ChatExpandAnchorHelper.postAfterLayout(recyclerView, layoutManager, stickUpdateTask);
        }
    }

    /** 展开/分页活动提示条件（D || R || T）：尚未收到正文块但 run 已启动时也需保护展开位置。 */
    public static boolean isExpandOrPaginationLive(
        boolean docLiveStreaming, boolean streamRevealActive, boolean trackerLive
    ) {
        return docLiveStreaming || streamRevealActive || trackerLive;
    }

    /** 列表提交跟尾条件（D || R）：run 结束后视觉揭示尾巴仍可跟尾，不依赖 tracker 业务态 T。 */
    public static boolean shouldFollowTailOnListCommit(
        boolean docLiveStreaming, boolean streamRevealActive
    ) {
        return shouldFollowTailOnListCommit(docLiveStreaming, streamRevealActive, false);
    }

    /** 列表提交跟尾条件（D || R || tailLiveReplaced）：静默刷新替换尾部 live:* 块时也保持原贴底状态。 */
    public static boolean shouldFollowTailOnListCommit(
        boolean docLiveStreaming, boolean streamRevealActive, boolean tailLiveReplaced
    ) {
        return docLiveStreaming || streamRevealActive || tailLiveReplaced;
    }

    private void sampleTailLiveAnchorBeforeCommit() {
        int first = layoutManager.findFirstVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION) { preCommitFirstPos = -1; return; }
        View child = layoutManager.findViewByPosition(first);
        if (child == null) { preCommitFirstPos = -1; return; }
        preCommitFirstPos = first;
        preCommitTopOffset = layoutManager.getDecoratedTop(child) - recyclerView.getPaddingTop();
    }

    private boolean isExpandOrPaginationLiveNow() {
        ChatState st = controller.store().getState();
        return isExpandOrPaginationLive(
            st != null && st.liveStreaming(),
            adapter.isStreamRevealActive(),
            controller.liveness().isLive()
        );
    }

    static int parseMsgActsMask(Object rawVal, boolean isUser) {
        Map<?, ?> m = rawVal instanceof Map<?, ?> map ? map : null;
        if (m == null && rawVal instanceof String s && !s.trim().isEmpty()) {
            try { m = MiniJson.asObj(MiniJson.parse(s)); }
            catch (RuntimeException ignored) { /* 非法配置回退全显 */ return 0; }
        }
        if (m == null || m.isEmpty()) return 0;
        int mask = 0;
        for (Object o : MiniJson.asArr(m.get(isUser ? "user" : "bot"))) {
            String k = o == null ? "" : String.valueOf(o);
            if ("copy".equals(k)) mask |= BlockHostCallbacks.HIDE_COPY;
            else if ("resend".equals(k)) mask |= BlockHostCallbacks.HIDE_RESEND;
            else if ("share".equals(k)) mask |= BlockHostCallbacks.HIDE_SHARE;
            else if ("mark".equals(k)) mask |= BlockHostCallbacks.HIDE_MARK;
            else if ("del".equals(k)) mask |= BlockHostCallbacks.HIDE_DEL;
        }
        return mask;
    }

    static List<Integer> findExternalImagePositions(List<UiBlock> blocks, String targetUrl) {
        if (blocks == null || blocks.isEmpty()) return List.of();
        List<Integer> out = new ArrayList<>();
        for (int i = 0, n = blocks.size(); i < n; i++) {
            if (blocks.get(i) instanceof ImageBlock ib && ib.path().isEmpty()
                    && (targetUrl == null ? !ib.url().isEmpty() : targetUrl.equals(ib.url()))) {
                out.add(i);
            }
        }
        return out;
    }

    static void notifyExternalImages(ChatAdapter adapter, String targetUrl) {
        if (adapter == null) return;
        for (int idx : findExternalImagePositions(adapter.currentBlocks(), targetUrl)) {
            adapter.notifyBlockPositionUpdated(idx);
        }
    }

    void applyTheme(NativeTheme theme, Consumer<NativeTheme> onAdapterUpdated) {
        chrome.applyChromeTheme(theme);
        if (edgeFade != null) edgeFade.applyTheme(theme);
        scrollbar.applyTheme(theme);
        if (onAdapterUpdated != null) onAdapterUpdated.accept(theme);
        selectionOverlay.setTheme(theme);
        postUpdateStickState();
    }

    void destroy() {
        destroyed = true;
        stickUpdatePending = false;
        removeTailFollowPreDraw();
        recyclerView.removeCallbacks(stickUpdateTask);
        recyclerView.removeCallbacks(fallbackScrollBottomTask);
        recyclerView.removeOnAttachStateChangeListener(detachSnapListener);
        scrollbar.destroy();
        liveSync.destroy();
        chrome.destroy();
        adapter.detachStore();
    }
}