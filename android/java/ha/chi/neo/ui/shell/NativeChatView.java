package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.chat.contract.BlockActionSink;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.chat.core.ChatAdapter;
import ha.chi.neo.ui.chat.core.ChatExpandAnchorHelper;
import ha.chi.neo.ui.chat.core.ChatJumpHighlight;
import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MathBlock;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.web.MathPreviewDialog;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.util.List;
import java.util.function.Consumer;

/**
 * P1/P2 纯安卓原生 144Hz 聊天页面视图层（常驻 0 WebView）：
 * - 外框顶栏、悬浮胶囊与浮动按钮拆入 NativeChatChrome；
 * - 专注协调 RecyclerView、ChatAdapter、ChatPaginationController、ChatSelectionOverlay 与 P2 交互块回调。
 */
public final class NativeChatView extends FrameLayout implements BlockHostCallbacks, ShellLayoutHelper.ChatInsetsTarget {
    public enum LinkKind { EXTERNAL, LOCAL_IMAGE, LOCAL_FILE, UNSUPPORTED }

    public record LinkAction(LinkKind kind, String target, String exactPath, int line) implements LinkClassifier.LinkRef {
        public LinkAction(LinkKind kind, String target) { this(kind, target, "", 0); }
    }

    interface HostDelegate {
        void onThemeChanged(NativeTheme nextTheme);
        void onBlockAction(String action, String blockId, String payload);
        LiveStatusModels.PendingPermInfo getPendingPerm(String permId);
        void onNewChat();
        ComposerModels.QuotaBrief getQuotaBrief();
        default boolean onOpenToolLink(LinkAction link) { return false; }
        default void onUserDragScroll() {}
    }

    private final Activity act;
    private final NativeChatController controller;
    private final NativeImageLoader imageLoader;
    private final NativeChatChrome chrome;
    private final ChatAdapter adapter;
    private final NativeChatLayoutHelper layoutHelper;
    private final RecyclerView recyclerView;

    private NativeTheme theme;
    private HostDelegate hostDelegate;
    private Runnable onRefreshQuota;
    private Runnable onOpenUsage;

    private final ShellLayoutHelper.FoldState foldState = new ShellLayoutHelper.FoldState();
    private int insetL, insetT, insetR, insetB;
    private int lastPadL = -1, lastPadR = -1, userMsgActsHideMask, botMsgActsHideMask;
    private volatile boolean destroyed;
    private boolean inMeasure;
    private Runnable cancelJumpHighlight;
    private android.app.Dialog activeMathDialog;

    public NativeChatView(Activity act, Runnable onBackOrDrawer) {
        this(act, NativeTheme.defaultTheme(act), onBackOrDrawer);
    }

    NativeChatView(Activity act, NativeTheme initialTheme, Runnable onBackOrDrawer) {
        super(act);
        this.act = act;
        this.theme = initialTheme != null ? initialTheme : NativeTheme.defaultTheme(act);
        RichTextFormatter.warmMetricsFromTheme(act, this.theme);
        this.controller = new NativeChatController(act);
        this.controller.setTheme(this.theme);
        this.imageLoader = new NativeImageLoader(act);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        addView(root, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        chrome = new NativeChatChrome(
            act, theme, root,
            () -> { if (onBackOrDrawer != null) onBackOrDrawer.run(); },
            () -> { if (hostDelegate != null) hostDelegate.onNewChat(); },
            this::openThemeDialog, this::onOpenContextUsage, this::onOpenSessionInfo,
            this::onReloadClicked, this::onRetryClicked, this::onJumpBottomClicked,
            this::onCopySelectionClicked, this::onClearSelectionClicked);
        chrome.contextBarView().setQuotaSupplier(this::quotaBrief);

        FrameLayout listHost = new FrameLayout(act);
        root.addView(listHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        RecyclerView rv = new RecyclerView(act);
        this.recyclerView = rv;
        LinearLayoutManager lm = new ChatExpandAnchorHelper.ChatLinearLayoutManager(act);
        lm.setStackFromEnd(false);
        lm.setInitialPrefetchItemCount(8);
        rv.setLayoutManager(lm);
        rv.setHasFixedSize(true);
        rv.setItemViewCacheSize(16);
        ChatAdapter.configurePool(rv.getRecycledViewPool());
        if (rv.getItemAnimator() instanceof SimpleItemAnimator sia) sia.setSupportsChangeAnimations(false);
        rv.setItemAnimator(null);
        rv.setOverScrollMode(RecyclerView.OVER_SCROLL_NEVER);
        rv.setClipToPadding(false);
        rv.setPadding(0, theme.dp(14), 0, theme.dp(24));
        listHost.addView(rv, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        BlockActionSink sink = (action, bid, payload) -> {
            if (controller.store().getState().loadingInitial()) return;
            if (hostDelegate != null) hostDelegate.onBlockAction(action, bid, payload);
        };
        adapter = new ChatAdapter(theme, this, imageLoader, sink, NativeTheme.isDevBuild());
        rv.setAdapter(adapter);

        layoutHelper = new NativeChatLayoutHelper(
            controller, chrome, adapter, rv, lm, listHost, theme, this::onCopyText,
            () -> { if (hostDelegate != null) hostDelegate.onUserDragScroll(); });
        chrome.setOnQuoteSelection(() -> onQuoteText(layoutHelper.consumePointerSelection()));

        controller.store().subscribe(this::renderChrome);
        layoutHelper.applyTheme(theme, null);
        UserFontSync.ensureActiveCached(act, () -> { if (!destroyed) applySelectedTheme(NativeTheme.defaultTheme(act)); });
    }

    void setHostDelegate(HostDelegate delegate) { this.hostDelegate = delegate; }
    void setFilesAction(Runnable action) { chrome.setFilesAction(action); }
    void setTerminalAction(Runnable action) { chrome.setTerminalAction(action); }
    void setBrowserAction(Runnable action) { chrome.setBrowserAction(action); }
    void setFilesOpen(boolean open) { chrome.setFilesOpen(open); }
    void applyTopbarConfig(List<String> order, List<String> pin, List<String> off) { chrome.applyTopbarConfig(order, pin, off); }
    void configureWelcome(Runnable onSetup, Consumer<String> onUrl) { chrome.configureWelcome(onSetup, onUrl); }
    void onRunLifecycleEnded(String kind, boolean aborted, String runId) { chrome.onRunLifecycleEnded(kind, aborted, runId); }
    void refreshWelcomeAndNotices() { chrome.refreshWelcomeAndNotices(); }
    void refreshWelcomeModelStatus() { chrome.refreshWelcomeModelStatus(); }
    void setPageHeader(String pageId, String title, String sub, Runnable onClose) { chrome.setPageHeader(pageId, title, sub, onClose); }
    View topBarView() { return chrome.topBar(); }
    void setQuotaCallbacks(Runnable onRefreshQuota, Runnable onOpenUsage) {
        this.onRefreshQuota = onRefreshQuota; this.onOpenUsage = onOpenUsage;
        chrome.contextBarView().setQuotaCallbacks(onRefreshQuota, onOpenUsage);
    }
    NativeChatController controller() { return controller; }
    NativeImageLoader imageLoader() { return imageLoader; }
    boolean loadThumb(String path, int reqPx, Consumer<Bitmap> onLoaded) {
        if (path == null || path.isEmpty() || onLoaded == null) return false;
        imageLoader.loadImage(path, "", reqPx, reqPx, new ImageFetcher.Callback() {
            @Override public void onLoaded(Bitmap bitmap) { onLoaded.accept(bitmap); }
            @Override public void onError(String message) {}
        });
        return true;
    }
    NativeTheme currentTheme() { return theme; }
    View quotaPopoverAnchor() {
        View bar = chrome.contextBarView();
        return (bar.getVisibility() == View.VISIBLE && bar.getHeight() > 0) ? bar : chrome.topBar();
    }
    void setHasPendingPerm(boolean hasPending) { chrome.setHasPendingPerm(hasPending); }
    void setLiveStatus(boolean hasPending, LiveStatusModels.LiveSnapshot snap, String trackedRunId) { chrome.setLiveStatus(hasPending, snap, trackedRunId); }
    void setOverlayCovered(boolean covered) {
        chrome.setOverlayCovered(covered);
        adapter.setOverlayCovered(covered);
    }

    int computeImeListLiftPx(int startLift, int endLift) {
        int cc = recyclerView.getChildCount();
        if (cc <= 0) return 0;
        View first = recyclerView.getChildAt(0), last = recyclerView.getChildAt(cc - 1);
        RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
        int firstPos = recyclerView.getChildAdapterPosition(first), lastPos = recyclerView.getChildAdapterPosition(last);
        int scrollOff = (firstPos == 0 && lm != null)
            ? Math.max(0, recyclerView.getPaddingTop() - lm.getDecoratedTop(first)) : recyclerView.computeVerticalScrollOffset();
        int lastBot = (lm != null ? lm.getDecoratedBottom(last) : last.getBottom()) + recyclerView.getPaddingBottom();
        int remainBelow = !recyclerView.canScrollVertically(1) ? 0
            : (lastPos == adapter.getItemCount() - 1 ? Math.max(0, lastBot - recyclerView.getHeight())
                : Math.max(0, recyclerView.computeVerticalScrollRange() - recyclerView.computeVerticalScrollExtent() - recyclerView.computeVerticalScrollOffset()));
        return NativeKeyboardHelper.computeImeListLiftPx(startLift, endLift, layoutHelper.isStickingToBottom(),
            cc, recyclerView.canScrollVertically(-1), scrollOff, remainBelow, lastBot, recyclerView.getHeight());
    }

    public static float computeWelcomeImeTranslationY(float overlayTy) {
        return overlayTy == 0f ? 0f : overlayTy * 0.5f;
    }

    void setImeTranslationY(float overlayTy, float listTy) {
        if (recyclerView.getTranslationY() != listTy) recyclerView.setTranslationY(listTy);
        chrome.setWelcomeImeTranslationY(computeWelcomeImeTranslationY(overlayTy));
        layoutHelper.setImeOverlayTranslationY(overlayTy);
        View jb = chrome.jumpBottomBtn();
        if (jb.getTranslationY() != overlayTy) jb.setTranslationY(overlayTy);
        View sb = chrome.selectionBar();
        if (sb.getTranslationY() != overlayTy) sb.setTranslationY(overlayTy);
    }
    void refreshContextBar() {
        if (destroyed) return;
        ChatState st = controller.store().getState();
        chrome.refreshContextBar(st);
        NativeDetailDialogs.updateOpenQuotaPopover(theme, st.contextUsage(), quotaBrief());
    }

    private void openWithReset(boolean anchored, Runnable openAction) {
        dismissMathDialog();
        chrome.collapseTopbarMenu();
        NativeDetailDialogs.dismissQuotaPopover();
        recyclerView.stopScroll();
        resetViewCaches();
        if (anchored) layoutHelper.prepareAnchoredOpen();
        openAction.run();
        syncStateImmediate();
    }

    public void openNewConversation() { openWithReset(false, controller::openNewConversation); }
    public void clearAndOpenNewConversation(String evictSid) { openWithReset(false, () -> controller.clearAndOpenNewConversation(evictSid)); }
    public void openSession(SessionSummary summary) { if (summary != null) openWithReset(false, () -> controller.openSession(summary)); }
    public void openSessionWithSearch(SessionSummary summary, String query) { if (summary != null) openWithReset(true, () -> controller.openSessionWithSearch(summary, query)); }
    public void openSessionAtBookmark(SessionSummary summary, DrawerModels.BookmarkItem bm) { if (summary != null) openWithReset(true, () -> controller.openSessionAtBookmark(summary, bm)); }

    public void scrollToBlockPosition(int index) { layoutHelper.scrollToBlockPosition(index); }
    public void scrollToBlockAndHighlight(int index) { scrollToBlockAndHighlight(index, "", null); }
    public void scrollToBlockAndHighlight(int index, String targetBlockId) { scrollToBlockAndHighlight(index, targetBlockId, null); }
    public void scrollToBlockAndHighlight(int index, String targetBlockId, Runnable onLanded) {
        cancelJumpHighlight = ChatJumpHighlight.scrollAndHighlightBlock(
            recyclerView, adapter, theme, index, targetBlockId, layoutHelper::scrollToBlockPosition, () -> destroyed, cancelJumpHighlight, onLanded);
    }
    public boolean scrollToPermId(String permId) { return layoutHelper.scrollToPermId(permId); }

    /** 局部刷新权限卡/工具组/书签按钮，绝不调用 notifyDataSetChanged（单遍 O(N) 按位派发）。 */
    public void refreshInteractiveBlocks() { refreshInteractiveBlocks(true); }

    public void refreshInteractiveBlocks(boolean includeCompletedToolGroups) {
        List<UiBlock> blocks = adapter.currentBlocks();
        boolean touched = false;
        for (int i = 0, n = blocks.size(); i < n; i++) {
            UiBlock b = blocks.get(i);
            if (b instanceof PermCardBlock || (includeCompletedToolGroups
                    && b instanceof ToolStepRowBlock step && !step.trailingAgentToolIds().isEmpty())) {
                adapter.notifyBlockPositionUpdated(i); touched = true;
            } else if (b instanceof ToolGroupBlock tg
                    && (includeCompletedToolGroups || "running".equals(tg.status()) || "background".equals(tg.status()))) {
                adapter.notifyBlockPositionUpdated(i); touched = true;
            }
        }
        if (touched) layoutHelper.postUpdateStickState();
    }

    public void refreshFootersForBookmarks() {
        List<UiBlock> blocks = adapter.currentBlocks();
        for (int i = 0, n = blocks.size(); i < n; i++) {
            if ("msg_footer".equals(blocks.get(i).blockType())) adapter.notifyBlockPositionUpdated(i);
        }
    }

    public static int parseMsgActsHideMask(String rawJson, boolean isUser) {
        return NativeChatLayoutHelper.parseMsgActsMask(rawJson, isUser);
    }

    void applyMsgActs(Object val) {
        int nu = NativeChatLayoutHelper.parseMsgActsMask(val, true);
        int nb = NativeChatLayoutHelper.parseMsgActsMask(val, false);
        if (nu == userMsgActsHideMask && nb == botMsgActsHideMask) return;
        userMsgActsHideMask = nu; botMsgActsHideMask = nb;
        refreshFootersForBookmarks();
    }

    void refreshExternalImages() { NativeChatLayoutHelper.notifyExternalImages(adapter, null); }

    public void refreshBlockById(String blockId) {
        if (blockId != null && !blockId.isEmpty()) { adapter.notifyBlockUpdated(blockId); layoutHelper.postUpdateStickState(); }
    }

    public void closeSession() {
        dismissMathDialog();
        chrome.collapseTopbarMenu();
        NativeDetailDialogs.dismissQuotaPopover();
        recyclerView.stopScroll();
        resetViewCaches();
        ChatState closed = controller.closeSession();
        adapter.syncImmediate(closed);
        renderChrome(closed);
    }

    public void destroy() {
        destroyed = true; dismissMathDialog(); clearJumpHighlight();
        NativeDetailDialogs.dismissQuotaPopover(); layoutHelper.destroy(); controller.destroy(); imageLoader.destroy();
    }
    private void dismissMathDialog() {
        android.app.Dialog d = activeMathDialog; activeMathDialog = null;
        if (d != null) { try { d.dismiss(); } catch (Throwable ignored) { /* 销毁清理数学预览窗 */ } }
    }
    @Override protected void onDetachedFromWindow() { clearJumpHighlight(); super.onDetachedFromWindow(); }
    private void clearJumpHighlight() { if (cancelJumpHighlight != null) { cancelJumpHighlight.run(); cancelJumpHighlight = null; } }
    public static boolean shouldReStickOnHeightShrink(int newH, int oldH, boolean stickingToBottom, int itemCount) {
        return NativeChatLayoutHelper.shouldReStickOnHeightShrink(newH, oldH, stickingToBottom, itemCount);
    }
    public void applySystemInsets(int l, int t, int r, int b) { applySystemInsets(l, t, r, b, false); }

    @Override public void applySystemInsets(int l, int t, int r, int b, boolean fromMeasure) {
        int nl = Math.max(0, l), nt = Math.max(0, t), nr = Math.max(0, r), nb = Math.max(0, b);
        if (nl == insetL && nt == insetT && nr == insetR && nb == insetB) return;
        insetL = nl; insetT = nt; insetR = nr; insetB = nb;
        if (fromMeasure || inMeasure || getWidth() <= 0) return;
        applyReadingInsetsForWidth(getWidth(), false);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        inMeasure = true;
        try {
            int mode = MeasureSpec.getMode(widthMeasureSpec);
            int size = MeasureSpec.getSize(widthMeasureSpec);
            if (mode != MeasureSpec.UNSPECIFIED && size > 0) {
                applyReadingInsetsForWidth(size, true);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        } finally {
            inMeasure = false;
        }
    }

    private void applyReadingInsetsForWidth(int widthPx, boolean fromMeasure) {
        if (widthPx <= 0) return;
        int usableW = Math.max(0, widthPx - insetL - insetR);
        int sidePad = ShellLayoutHelper.horizontalReadingPadPx(usableW, theme.dp(860), 0);
        int padL = insetL + sidePad, padR = insetR + sidePad;
        if (padL != lastPadL || padR != lastPadR) {
            lastPadL = padL;
            lastPadR = padR;
            recyclerView.setPadding(padL, theme.dp(14), padR, theme.dp(24));
        }
        chrome.applyLayoutInsets(sidePad, insetL, insetT, insetR, insetB, fromMeasure);
        layoutHelper.applyScrollbarEdgeInsets(insetL, insetR, fromMeasure);
    }

    private void resetViewCaches() { clearJumpHighlight(); layoutHelper.resetViewCaches(foldState); }

    private void syncStateImmediate() {
        ChatState init = controller.store().getState();
        adapter.syncImmediate(init);
        renderChrome(init);
    }

    private void onReloadClicked() {
        recyclerView.stopScroll();
        resetViewCaches();
        controller.reloadCurrent();
        syncStateImmediate();
    }

    private void onRetryClicked() { onReloadClicked(); }

    private void onJumpBottomClicked() { layoutHelper.onJumpBottomClicked(foldState, this::syncStateImmediate); }
    private void onCopySelectionClicked() { layoutHelper.onCopySelectionClicked(); }
    private void onClearSelectionClicked() { layoutHelper.onClearSelectionClicked(); }
    boolean hasActiveSelection() { return layoutHelper.hasActiveSelection(); }
    private void renderChrome(ChatState s) {
        if (destroyed) return;
        layoutHelper.renderChrome(s);
        if (s != null) NativeDetailDialogs.updateOpenQuotaPopover(theme, s.contextUsage(), quotaBrief());
    }

    private ComposerModels.QuotaBrief quotaBrief() { return hostDelegate != null ? hostDelegate.getQuotaBrief() : ComposerModels.QuotaBrief.EMPTY; }
    private void onOpenContextUsage() {
        NativeDetailDialogs.showContextUsagePopover(quotaPopoverAnchor(), theme, controller.store().getState().contextUsage(), quotaBrief(), onRefreshQuota, onOpenUsage);
    }
    private void onOpenSessionInfo() { NativeDetailDialogs.showSessionInfoDialog(act, theme, controller.store().getState()); }
    public void openThemeDialog() { NativeThemeDialog.show(act, theme, this::applySelectedTheme); }

    void applySelectedTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        RichTextFormatter.warmMetricsFromTheme(act, theme);
        controller.setTheme(theme);
        layoutHelper.applyTheme(theme, adapter::updateTheme);
        NativeHostBridge.applySystemBars(act, theme.dark);
        if (hostDelegate != null) hostDelegate.onThemeChanged(theme);
        UserFontSync.ensureActiveCached(act, () -> { if (!destroyed) applySelectedTheme(NativeTheme.defaultTheme(act)); });
    }

    public static LinkAction classifyLinkTarget(String url) {
        LinkClassifier.Result r = LinkClassifier.classify(url);
        LinkKind kind = switch (r.kind()) {
            case EXTERNAL -> LinkKind.EXTERNAL; case LOCAL_IMAGE -> LinkKind.LOCAL_IMAGE;
            case LOCAL_FILE -> LinkKind.LOCAL_FILE; case UNSUPPORTED -> LinkKind.UNSUPPORTED;
        };
        return new LinkAction(kind, r.target(), r.exactPath(), r.line());
    }
    @Override public void onCopyText(String text, String label) { ChatLivenessSync.copyText(act, text, label); }
    @Override public void onLinkClick(String url) { if (hostDelegate == null || !hostDelegate.onOpenToolLink(classifyLinkTarget(url))) ChatLivenessSync.openLink(act, url, imageLoader, theme); }
    @Override public void onImageClick(ImageBlock block) { ChatLightboxDialog.show(act, block, imageLoader, theme, NativePathRouteHelper.LIGHTBOX_SHARE); }
    @Override public void onMathCardClick(MathBlock block) {
        dismissMathDialog();
        activeMathDialog = MathPreviewDialog.show(act, block, theme, () -> onCopyText(block.tex(), NativeTheme.t("公式 TeX")));
    }
    @Override public void onMermaidClick(ha.chi.neo.ui.model.CodeBlock block) { MermaidPreviewDialog.show(act, block, theme, this::onCopyText); }
    @Override public void onToolPage(ha.chi.neo.ui.model.ToolPageBlock button) { if (!controller.store().getState().loadingInitial()) layoutHelper.onToolPage(button); }
    @Override public void onToggleToolGroup(String blockId) { if (!controller.store().getState().loadingInitial()) layoutHelper.onToggleToolGroup(blockId); }

    @Override public void onLongPressMessage(String msgId) { onLongPressMessage(msgId, "", -1); }
    @Override public void onLongPressMessage(String msgId, String blockId, int charOff) {
        MessageQuoteDialog.show(act, theme, controller.store().getState().blocks(), msgId, blockId, charOff, this::onQuoteText, this::onCopyText); }
    private void onQuoteText(String text) { if (hostDelegate != null && text != null && !text.trim().isEmpty()) hostDelegate.onBlockAction("quote_text", "", text.trim()); }
    @Override public int getMsgActsHideMask(boolean isUser) { return isUser ? userMsgActsHideMask : botMsgActsHideMask; }
    @Override public void onAllowExternalImage(String url) {
        if (url == null || url.isEmpty()) return;
        imageLoader.allowExternalUrl(url);
        NativeChatLayoutHelper.notifyExternalImages(adapter, url);
    }
    @Override public boolean isToolGroupExpanded(String blockId) { return controller.isToolExpanded(blockId); }
    @Override public boolean isCodeExpanded(String blockId) { return foldState.isCodeExpanded(blockId); }
    @Override public void setCodeExpanded(String blockId, boolean expanded) { foldState.setCodeExpanded(blockId, expanded); layoutHelper.onInPlaceCodeToggled(blockId, expanded); }
    @Override public int getCodeScrollX(String blockId) { return foldState.getCodeScrollX(blockId); }
    @Override public void saveCodeScrollX(String blockId, int scrollX) { foldState.saveCodeScrollX(blockId, scrollX); }

    @Override public boolean isToolStepExpanded(String entryId) { return foldState.isToolStepExpanded(entryId); }
    @Override public void setToolStepExpanded(String entryId, boolean expanded) {
        foldState.setToolStepExpanded(entryId, expanded);
        layoutHelper.onInPlaceToolStepToggled(entryId, expanded);
    }
    @Override public boolean isAgentsStripExpanded(String blockId) { return foldState.isAgentsStripExpanded(blockId, !(theme.tokens.rules.isMinimal() && !theme.dark)); }
    @Override public void setAgentsStripExpanded(String blockId, boolean expanded) {
        foldState.setAgentsStripExpanded(blockId, expanded);
        layoutHelper.onInPlaceAgentsStripToggled(blockId, expanded);
    }

    @Override public LiveStatusModels.PendingPermInfo getPendingPerm(String permId) { return hostDelegate != null ? hostDelegate.getPendingPerm(permId) : null; }
    @Override public List<DrawerModels.AgentRecord> getAgentsForToolIds(List<String> toolIds) { return controller.agentsForToolIds(toolIds); }
    @Override public boolean isMessageBookmarked(String msgId) { return controller.isMessageBookmarked(msgId); }
}
