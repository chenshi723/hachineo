package ha.chi.neo;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.core.ChatAdapterDiffHelper;
import ha.chi.neo.ui.chat.core.ChatLiveFooterHelper;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.drawer.DrawerDialogs;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PageWindowReducer;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolResultPatch;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.shell.ChatFrameBatcher;
import ha.chi.neo.ui.model.WorkspaceDirPolicy;
import ha.chi.neo.ui.shell.NativeBridgeEventsHelper;
import ha.chi.neo.ui.shell.NativeChatChrome;
import ha.chi.neo.ui.shell.NativeChatView;
import ha.chi.neo.ui.shell.NativeContextBarView;
import ha.chi.neo.ui.shell.NativeKeyboardHelper;
import ha.chi.neo.ui.shell.SessionAuxCache;
import ha.chi.neo.ui.shell.SessionPageCache;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.widgets.LivenessDotsView;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M4 Tier-2 黑盒验收集成单测（纯 JVM 零 android.* Stub!，随 sh scripts/java-tests.sh 执行）。
 * 覆盖：SessionPageCache、ChatFrameBatcher（注入同步桩 FrameScheduler）、
 * NativeChatView.shouldReStickOnHeightShrink、NativeKeyboardHelper.computeImeLiftBottom、
 * NativeChatChrome 阅读栏边距与回底按钮锚定、DrawerDialogs/NativeTheme 弹窗主题一致性。
 */
public final class P2UiIntegrationR2Test {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static NativeSessionPage dummyPage(String id, String title, String text) {
        ParagraphBlock b = new ParagraphBlock("b-" + id, "m-" + id, "assistant", "body", 0, 0, "", false, text, List.of());
        return new NativeSessionPage(id, title, "/tmp/" + id, 1, List.of(b), "0:0", false, 1L, "", Collections.emptyMap(), "boot1", 10L);
    }

    private static ParagraphBlock para(String blockId, String msgId, String text) {
        return new ParagraphBlock(blockId, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static final class RecordingScheduler implements ChatFrameBatcher.FrameScheduler {
        int scheduleCalls;
        int cancelCalls;
        Runnable pendingTask;

        @Override
        public void schedule(Runnable frameTask) {
            scheduleCalls++;
            pendingTask = frameTask;
        }

        @Override
        public void cancel() {
            cancelCalls++;
            pendingTask = null;
        }

        void runScheduledFrame() {
            Runnable task = pendingTask;
            pendingTask = null;
            if (task != null) task.run();
        }
    }

    private static final class RecordedBatch {
        final long viewGen;
        final ChatState nextState;
        final String switchedFromSid;
        final String adoptedSessionId;
        final boolean needsRefresh;
        final boolean needsAgents;

        RecordedBatch(
            long viewGen, ChatState nextState, String switchedFromSid, String adoptedSessionId,
            boolean needsRefresh, boolean needsAgents
        ) {
            this.viewGen = viewGen;
            this.nextState = nextState;
            this.switchedFromSid = switchedFromSid;
            this.adoptedSessionId = adoptedSessionId;
            this.needsRefresh = needsRefresh;
            this.needsAgents = needsAgents;
        }
    }

    public static void main(String[] args) throws Exception {
        testSessionPageCacheLruAndSafety();
        testChatFrameBatcherFifoAndGenerationIsolation();
        testChatFrameBatcherResetLiveMetaAndSessionGone();
        testNativeChatViewShouldReStickOnHeightShrink();
        testNativeKeyboardHelperComputeImeLiftBottom();
        testNativeChatChromeReadingPadAndJumpBottomMargin();
        testDrawerDialogsAndNativeThemeAlertDialogParity();
        testChatLiveFooterResolveLivenessMode();
        testChatFrameBatcherContextUsageAndAdoptSessionId();
        testNativeContextBarFormatting();
        testContextUsageHasDisplayDataAndFormatDisplayLabel();
        testChatPaginationSlackAndScrollStateIdle();
        testZeroAnimStylesAndDrawableResources();
        testBatch03SessionSwitchAndNewerPaginationContracts();
        testRtA06BatcherSwitchedFromSidAndCacheIsolation();
        testRtA07BookmarkTicketAndLivePreservation();
        testRtA10AnchoredJumpToBottomDecision();
        testRtB09MoveProjectAnchoredCwdAndCacheInvalidation();
        testR2A04A05SwitchAndRefreshContracts();
        testR44FrameCoalescingNonTailCachePruningAndPartialPayloads();

        System.out.println("PASS P2UiIntegrationR2Test (" + passed + " assertions)");
    }

    private static void testSessionPageCacheLruAndSafety() {
        check(SessionPageCache.DEFAULT_CAPACITY == 20, "SessionPageCache.DEFAULT_CAPACITY == 20");

        SessionPageCache cache = new SessionPageCache();
        check(cache.size() == 0, "new cache starts empty");

        // Null / empty key & null page safety
        NativeSessionPage pSample = dummyPage("s0", "T0", "hello");
        check(cache.get(null) == null, "get(null) returns null");
        check(cache.get("") == null, "get(\"\") returns null");
        cache.put(null, pSample);
        cache.put("", pSample);
        cache.put("s0", null);
        check(cache.size() == 0, "null/empty key or null page puts are ignored");
        cache.invalidate(null);
        cache.invalidate("");
        cache.invalidate("non-existent");
        check(cache.size() == 0, "invalidate null/empty/missing is safe no-op");

        // Fill exactly to capacity 20: s0..s19
        for (int i = 0; i < 20; i++) {
            String sid = "s" + i;
            cache.put(sid, dummyPage(sid, "Title " + i, "Body " + i));
        }
        check(cache.size() == 20, "cache holds all 20 entries at capacity");
        check("Title 0".equals(cache.get("s0").title()), "get(s0) hits and refreshes LRU order");

        // Overwrite existing entry keeps size at 20 and refreshes order
        cache.put("s2", dummyPage("s2", "Title 2 updated", "Body 2b"));
        check(cache.size() == 20, "overwriting existing key keeps size == 20");
        check("Title 2 updated".equals(cache.get("s2").title()), "overwritten entry reflects new page");

        // Insert 21st distinct key s20 -> least recently used s1 must be evicted; s0 and s2..s20 survive
        cache.put("s20", dummyPage("s20", "Title 20", "Body 20"));
        check(cache.size() == 20, "size stays capped at 20 after eviction");
        check(cache.get("s1") == null, "least-recently-used s1 was evicted");
        check(cache.get("s0") != null && "Title 0".equals(cache.get("s0").title()), "recently accessed s0 retained");
        check(cache.get("s2") != null && "Title 2 updated".equals(cache.get("s2").title()), "s2 retained");
        check(cache.get("s20") != null && "Title 20".equals(cache.get("s20").title()), "newly inserted s20 retained");

        // Invalidate removes only target entry
        cache.invalidate("s0");
        check(cache.get("s0") == null, "invalidate(s0) removes s0");
        check(cache.size() == 19, "invalidate decrements size to 19");
        check(cache.get("s20") != null, "invalidate(s0) leaves s20 intact");

        // Clear empties cache
        cache.clear();
        check(cache.size() == 0, "clear() empties cache");
        check(cache.get("s20") == null, "after clear(), previous entries return null");

        // Custom capacity <= 0 clamped to 1
        SessionPageCache minCache = new SessionPageCache(0);
        minCache.put("a", dummyPage("a", "A", "a"));
        minCache.put("b", dummyPage("b", "B", "b"));
        check(minCache.size() == 1 && minCache.get("a") == null && minCache.get("b") != null,
            "capacity <= 0 clamps to 1");
    }

    private static void testChatFrameBatcherFifoAndGenerationIsolation() {
        ChatState init = ChatState.initial(1L, "", "").withInitialPage(
            new NativeSessionPage("", "", "", 1, List.of(), "0:0", false, 0L, "", Collections.emptyMap())
        );
        Store<ChatState> store = new Store<>(init);
        AtomicInteger storeDispatches = new AtomicInteger(0);
        store.subscribe(s -> storeDispatches.incrementAndGet());
        storeDispatches.set(0); // ignore initial subscribe callback

        RecordingScheduler scheduler = new RecordingScheduler();
        List<RecordedBatch> batches = new ArrayList<>();
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, scheduler, (gen, next, from, adopted, refresh, agents) ->
            batches.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batcher.reset(1L);
        check(scheduler.cancelCalls == 1, "reset(1) calls scheduler.cancel()");

        // Null event ignored
        batcher.enqueue(1L, null);
        check(batcher.pendingCount() == 0 && scheduler.scheduleCalls == 0, "null event ignored");

        // Enqueue multiple events within a single frame -> coalesced into 1 schedule call & 1 Store dispatch in FIFO order
        batcher.enqueue(1L, new NativeStreamEvent.RunLifecycle("run_start", "sess-A", "run-1", false));
        batcher.enqueue(1L, new NativeStreamEvent.PatchBlocks(
            "sess-A", "run-1", "live:1", 1, 0, 0,
            List.of(para("b1", "live:1", "first"))
        ));
        batcher.enqueue(1L, new NativeStreamEvent.PatchBlocks(
            "sess-A", "run-1", "live:1", 1, 1, 0,
            List.of(para("b2", "live:1", "second"))
        ));
        batcher.enqueue(1L, new NativeStreamEvent.UpdateBlock(
            "sess-A", "run-1", "live:1", 1, "b1", Map.of("text", "first-updated")
        ));
        batcher.enqueue(1L, new NativeStreamEvent.PatchBlocks(
            "sess-A", "run-1", "live:2", 1, 0, 0,
            List.of(para("b3", "live:2", "third"))
        ));
        batcher.enqueue(1L, new NativeStreamEvent.ResetMsg(
            "sess-A", "run-1", "live:2", 1,
            List.of(para("b3", "live:2", "third-reset"))
        ));

        check(batcher.pendingCount() == 6, "6 events queued before frame tick");
        check(scheduler.scheduleCalls == 1, "multiple enqueues in same frame coalesce to 1 schedule() call");
        check(storeDispatches.get() == 0, "events are not dispatched before frame callback runs");

        // Stale viewGen events are dropped immediately before touching queue or scheduler
        batcher.enqueue(0L, new NativeStreamEvent.PatchBlocks(
            "sess-OLD", "run-0", "live:old", 1, 0, 0,
            List.of(para("bold", "live:old", "stale"))
        ));
        batcher.enqueue(2L, new NativeStreamEvent.SessionGone("sess-A"));
        check(batcher.pendingCount() == 6 && scheduler.scheduleCalls == 1, "wrong viewGen events dropped cleanly");

        // Flush frame
        scheduler.runScheduledFrame();
        check(batcher.pendingCount() == 0, "queue drained after flushFrame");
        check(storeDispatches.get() == 1, "entire frame batch applied in single Store.dispatch");
        check(batches.size() == 1, "BatchListener notified once");

        RecordedBatch b0 = batches.get(0);
        check(b0.viewGen == 1L, "batch viewGen == 1");
        check("sess-A".equals(b0.adoptedSessionId), "adoptedSessionId captured from first RunLifecycle/PatchBlocks");
        check(!b0.needsRefresh && !b0.needsAgents, "no refresh or agents needed while run active");
        check("sess-A".equals(b0.nextState.sessionId()), "Store state adopted sessionId");
        check(b0.nextState.liveStreaming(), "liveStreaming is true after RunLifecycle(run_start) + PatchBlocks");
        List<UiBlock> blocks = b0.nextState.blocks();
        check(blocks.size() == 3, "3 blocks present after FIFO PatchBlocks + UpdateBlock + ResetMsg");
        check("first-updated".equals(((ParagraphBlock) blocks.get(0)).text()), "FIFO UpdateBlock modified b1");
        check("second".equals(((ParagraphBlock) blocks.get(1)).text()), "b2 preserved in FIFO order");
        check("third-reset".equals(((ParagraphBlock) blocks.get(2)).text()), "ResetMsg replaced live:2 in FIFO order");

        // run_end clears liveStreaming and sets needsAgents = true
        batcher.enqueue(1L, new NativeStreamEvent.RunLifecycle("run_end", "sess-A", "run-1", false));
        check(scheduler.scheduleCalls == 2, "next frame schedules again after prior frame flushed");
        scheduler.runScheduledFrame();
        check(batches.size() == 2 && !batches.get(1).nextState.liveStreaming() && batches.get(1).needsAgents,
            "run_end stops liveStreaming and sets needsAgents=true");

        // reset(nextViewGen) cancels pending scheduled frame and drops queued events
        batcher.enqueue(1L, new NativeStreamEvent.PatchBlocks(
            "sess-A", "run-2", "live:3", 1, 0, 0,
            List.of(para("b4", "live:3", "should-be-dropped"))
        ));
        check(batcher.pendingCount() == 1 && scheduler.pendingTask != null, "event queued & frame scheduled before reset");
        int cancelsBefore = scheduler.cancelCalls;
        store.setState(ChatState.initial(2L, "sess-B", "Session B").withInitialPage(
            dummyPage("sess-B", "Session B", "existing-B")
        ));
        batcher.reset(2L);
        check(scheduler.cancelCalls == cancelsBefore + 1, "reset(2) calls scheduler.cancel()");
        check(scheduler.pendingTask == null, "reset(2) cleared scheduled frame task");
        check(batcher.pendingCount() == 0, "reset(2) cleared queued events");

        // Enqueue with old gen 1 after reset(2) is dropped
        batcher.enqueue(1L, new NativeStreamEvent.SessionGone("sess-B"));
        check(batcher.pendingCount() == 0 && scheduler.pendingTask == null, "gen 1 dropped after reset(2)");

        // Even if store advanced to gen 3 behind batcher's back, flushFrame guards on s.viewGen() == gen
        batcher.enqueue(2L, new NativeStreamEvent.SessionGone("sess-B"));
        store.setState(ChatState.initial(3L, "sess-C", "Session C"));
        int batchesBeforeMismatch = batches.size();
        scheduler.runScheduledFrame();
        check(batches.size() == batchesBeforeMismatch && store.getState().error().isEmpty(),
            "flushFrame skips dispatch & listener when store.viewGen != batch viewGen");
    }

    private static void testChatFrameBatcherResetLiveMetaAndSessionGone() {
        NativeSessionPage initialPage = new NativeSessionPage(
            "sess-1", "Old Title", "/tmp", 1,
            List.of(para("c1", "msg-1", "committed"), para("l1", "live:1", "streaming")),
            "0:0", false, 2L, "run-1", Collections.emptyMap()
        );
        Store<ChatState> store = new Store<>(ChatState.initial(5L, "sess-1", "Old Title").withInitialPage(initialPage));
        RecordingScheduler scheduler = new RecordingScheduler();
        List<RecordedBatch> batches = new ArrayList<>();
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, scheduler, (gen, next, from, adopted, refresh, agents) ->
            batches.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batcher.reset(5L);

        // 1. SessionMeta for wrong sessionId or empty title does not overwrite title; matching sessionId updates title
        batcher.enqueue(5L, new NativeStreamEvent.SessionMeta("other-sess", "rename", "Wrong", 0L, false));
        batcher.enqueue(5L, new NativeStreamEvent.SessionMeta("sess-1", "rename", "", 0L, false));
        batcher.enqueue(5L, new NativeStreamEvent.SessionMeta("sess-1", "rename", "New Title", 0L, false));
        // 2. ResetLive with bumped schemaEpoch (2 > 1) strips live:* blocks and sets needsRefresh = true
        batcher.enqueue(5L, new NativeStreamEvent.ResetLive(2));
        // 3. SessionGone for wrong session ignored; for matching session sets error message
        batcher.enqueue(5L, new NativeStreamEvent.SessionGone("other-sess"));
        batcher.enqueue(5L, new NativeStreamEvent.SessionGone("sess-1"));

        scheduler.runScheduledFrame();
        check(batches.size() == 1, "ResetLive + SessionMeta + SessionGone applied in 1 batch");
        RecordedBatch b = batches.get(0);
        check("New Title".equals(b.nextState.title()), "SessionMeta updated matching session title");
        check(b.needsRefresh, "ResetLive with non-empty sessionId sets needsRefresh=true");
        check(b.nextState.schemaEpoch() == 2, "ResetLive bumped schemaEpoch from 1 to 2");
        check(b.nextState.blocks().size() == 1 && "c1".equals(b.nextState.blocks().get(0).blockId()),
            "ResetLive stripped live:* block and kept committed block");
        check("该会话已被移入回收站".equals(b.nextState.error()), "SessionGone set trash error on matching session");

        // Verify SessionMeta / SessionGone / ResetLive with empty sessionId
        Store<ChatState> emptySidStore = new Store<>(ChatState.initial(6L, "", "Draft"));
        List<RecordedBatch> emptyBatches = new ArrayList<>();
        ChatFrameBatcher emptyBatcher = new ChatFrameBatcher(emptySidStore, scheduler, (gen, next, from, adopted, refresh, agents) ->
            emptyBatches.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        emptyBatcher.reset(6L);
        emptyBatcher.enqueue(6L, new NativeStreamEvent.SessionMeta("", "rename", "Ignored", 0L, false));
        emptyBatcher.enqueue(6L, new NativeStreamEvent.SessionGone(""));
        emptyBatcher.enqueue(6L, new NativeStreamEvent.ResetLive(2));
        scheduler.runScheduledFrame();
        check(emptyBatches.size() == 1, "empty-session batch processed");
        check("Draft".equals(emptyBatches.get(0).nextState.title()), "SessionMeta ignored when sessionId empty");
        check(emptyBatches.get(0).nextState.error().isEmpty(), "SessionGone ignored when sessionId empty");
        check(!emptyBatches.get(0).needsRefresh, "ResetLive does not set needsRefresh when sessionId empty");
    }

    private static void testNativeChatViewShouldReStickOnHeightShrink() {
        // Height shrink + sticking + non-empty items + oldH > 0 -> true
        check(NativeChatView.shouldReStickOnHeightShrink(800, 1400, true, 12),
            "height shrink + sticking + items > 0 -> true");
        check(NativeChatView.shouldReStickOnHeightShrink(1399, 1400, true, 1),
            "1px shrink + sticking + 1 item -> true");
        check(NativeChatView.shouldReStickOnHeightShrink(0, 500, true, 3),
            "shrink to 0 + sticking + items > 0 -> true");

        // Height grow or equal -> false
        check(!NativeChatView.shouldReStickOnHeightShrink(1400, 1400, true, 12),
            "equal height -> false");
        check(!NativeChatView.shouldReStickOnHeightShrink(1600, 1400, true, 12),
            "height grow -> false");

        // Not sticking -> false
        check(!NativeChatView.shouldReStickOnHeightShrink(800, 1400, false, 12),
            "not sticking -> false");

        // Empty items -> false
        check(!NativeChatView.shouldReStickOnHeightShrink(800, 1400, true, 0),
            "itemCount == 0 -> false");
        check(!NativeChatView.shouldReStickOnHeightShrink(800, 1400, true, -1),
            "negative itemCount -> false");

        // oldH <= 0 or newH < 0 -> false
        check(!NativeChatView.shouldReStickOnHeightShrink(0, 0, true, 10),
            "oldH == 0 -> false");
        check(!NativeChatView.shouldReStickOnHeightShrink(100, -1, true, 10),
            "oldH < 0 -> false");
        check(!NativeChatView.shouldReStickOnHeightShrink(-1, 500, true, 10),
            "newH < 0 -> false");
    }

    private static void testNativeKeyboardHelperComputeImeLiftBottom() {
        // Normal IME open over gesture bar
        check(NativeKeyboardHelper.computeImeLiftBottom(72, 900) == 828,
            "sysBottom=72, imeBottom=900 -> 828");
        check(NativeKeyboardHelper.computeImeLiftBottom(120, 1080) == 960,
            "sysBottom=120, imeBottom=1080 -> 960");

        // Zero cases
        check(NativeKeyboardHelper.computeImeLiftBottom(0, 0) == 0,
            "sysBottom=0, imeBottom=0 -> 0");
        check(NativeKeyboardHelper.computeImeLiftBottom(0, 800) == 800,
            "sysBottom=0, imeBottom=800 -> 800");
        check(NativeKeyboardHelper.computeImeLiftBottom(72, 72) == 0,
            "sysBottom=72, imeBottom=72 -> 0");

        // Smaller-than-sys cases
        check(NativeKeyboardHelper.computeImeLiftBottom(72, 0) == 0,
            "sysBottom=72, imeBottom=0 -> 0");
        check(NativeKeyboardHelper.computeImeLiftBottom(72, 48) == 0,
            "sysBottom=72, imeBottom=48 -> 0");

        // Negative safety
        check(NativeKeyboardHelper.computeImeLiftBottom(-10, 100) == 100,
            "negative sysBottom clamped to 0");
        check(NativeKeyboardHelper.computeImeLiftBottom(50, -20) == 0,
            "negative imeBottom clamped to 0 lift");
    }

    private static void testNativeChatChromeReadingPadAndJumpBottomMargin() {
        // Wide tablet (3408px landscape, 860dp max reading column):
        // Example densities: 2.0f -> 860dp = 1720px; 2.5f -> 860dp = 2150px
        check(NativeChatChrome.computeReadingSidePad(3408, 1720) == 844,
            "3408px usable with 860dp@2x (1720px) -> sidePad 844");
        check(NativeChatChrome.computeReadingSidePad(3408, 2150) == 629,
            "3408px usable with 860dp@2.5x (2150px) -> sidePad 629");

        // Tablet with docked drawer & right cutout inset: usableW = 3408 - drawerW - insetR
        int insetRight = 80;
        int usableWithInset = 3408 - insetRight; // 3328
        int sidePad = NativeChatChrome.computeReadingSidePad(usableWithInset, 2150);
        check(sidePad == (3328 - 2150) / 2, "usable width subtracts insetRight before centering");

        // Jump-bottom button anchored at reading column bottom-right without double-counting insetRight
        int gap = 40;
        int jumpRightMargin = NativeChatChrome.computeJumpBottomRightMarginPx(insetRight, sidePad, gap);
        check(jumpRightMargin == insetRight + sidePad + gap,
            "jumpBottom rightMargin == insetRight + sidePad + gap (no double insetRight)");
        check(jumpRightMargin != (insetRight * 2 + sidePad + gap),
            "jumpBottom rightMargin must not double-count insetRight");

        // Narrow pane / phone / split-screen: usableW <= maxReadWidth -> sidePad == 0
        check(NativeChatChrome.computeReadingSidePad(1080, 1720) == 0,
            "narrow 1080px pane with 1720px max -> sidePad 0");
        check(NativeChatChrome.computeReadingSidePad(1720, 1720) == 0,
            "exact fit usableW == maxReadW -> sidePad 0");
        check(NativeChatChrome.computeReadingSidePad(0, 1720) == 0,
            "zero usableW -> sidePad 0");
        check(NativeChatChrome.computeReadingSidePad(3408, 0) == 0,
            "zero maxReadW -> sidePad 0");
        check(NativeChatChrome.computeReadingSidePad(-100, 1720) == 0,
            "negative usableW -> sidePad 0");

        // Narrow pane jumpBottom rightMargin with zero sidePad
        check(NativeChatChrome.computeJumpBottomRightMarginPx(0, 0, 32) == 32,
            "narrow pane zero inset -> gap only");
        check(NativeChatChrome.computeJumpBottomRightMarginPx(48, 0, 32) == 80,
            "narrow pane with right cutout -> insetRight + gap");
        check(NativeChatChrome.computeJumpBottomRightMarginPx(-10, -20, -5) == 0,
            "negative margins clamped to 0");
    }

    private static void testDrawerDialogsAndNativeThemeAlertDialogParity() {
        int themeDark = NativeTheme.resolveAlertDialogTheme(true);
        int themeLight = NativeTheme.resolveAlertDialogTheme(false);
        int drawerDark = DrawerDialogs.resolveThemeId(true);
        int drawerLight = DrawerDialogs.resolveThemeId(false);

        check(drawerDark == themeDark, "DrawerDialogs.resolveThemeId(true) matches NativeTheme.resolveAlertDialogTheme(true)");
        check(drawerLight == themeLight, "DrawerDialogs.resolveThemeId(false) matches NativeTheme.resolveAlertDialogTheme(false)");
        check(drawerDark == android.R.style.Theme_Material_Dialog_Alert,
            "dark dialog theme is Theme_Material_Dialog_Alert");
        check(drawerLight == android.R.style.Theme_Material_Light_Dialog_Alert,
            "light dialog theme is Theme_Material_Light_Dialog_Alert");
        check(drawerDark != drawerLight, "dark and light dialog theme IDs differ");
    }

    private static void testChatLiveFooterResolveLivenessMode() {
        check(ChatLiveFooterHelper.resolveLivenessMode(false, false) == LivenessDotsView.Mode.HIDDEN,
            "not streaming + no assistant blocks -> HIDDEN");
        check(ChatLiveFooterHelper.resolveLivenessMode(false, true) == LivenessDotsView.Mode.HIDDEN,
            "not streaming + has assistant blocks -> HIDDEN");
        check(ChatLiveFooterHelper.resolveLivenessMode(true, false) == LivenessDotsView.Mode.DOTS,
            "streaming + no assistant blocks -> DOTS");
        check(ChatLiveFooterHelper.resolveLivenessMode(true, true) == LivenessDotsView.Mode.TAIL,
            "streaming + has assistant blocks -> TAIL");

        check(!ChatLiveFooterHelper.hasAssistantBlocksInLiveTurn(List.of()),
            "empty list has no assistant blocks");
        ParagraphBlock userPara = new ParagraphBlock("u1:0", "u1", "user", "body", 0, 0, "", false, "hi", List.of());
        MsgHeaderBlock headOnly = new MsgHeaderBlock("a1:head", "a1", "assistant", "Claude", "", true);
        MsgFooterBlock footOnly = new MsgFooterBlock("a1:foot", "a1", "assistant", "1s", "", true);
        DividerBlock divOnly = new DividerBlock("a1:div", "a1", "assistant");
        check(!ChatLiveFooterHelper.hasAssistantBlocksInLiveTurn(List.of(userPara, headOnly)),
            "user + msg_header only has no assistant content blocks");
        check(!ChatLiveFooterHelper.hasAssistantBlocksInLiveTurn(List.of(userPara, headOnly, footOnly, divOnly)),
            "msg_header + msg_footer + divider alone stay Mode.DOTS");
        check(ChatLiveFooterHelper.hasAssistantBlocksInLiveTurn(List.of(userPara, headOnly, para("a1:0", "a1", "reply"))),
            "assistant paragraph after user yields hasAssistantBlocks=true");

        ToolGroupBlock toolGroup = new ToolGroupBlock("a1:tg", "a1", "assistant", "Read", "1", "running", false, List.of());
        CodeBlock codeBlock = new CodeBlock("a1:code", "a1", "assistant", "java", "int x = 1;", List.of(), false, 1, false);
        check(ChatLiveFooterHelper.hasAssistantBlocksInLiveTurn(List.of(userPara, toolGroup)),
            "ToolGroupBlock triggers hasAssistantBlocks=true (Mode.TAIL)");
        check(ChatLiveFooterHelper.hasAssistantBlocksInLiveTurn(List.of(userPara, codeBlock)),
            "CodeBlock triggers hasAssistantBlocks=true (Mode.TAIL)");
        check(!ChatLiveFooterHelper.hasAssistantBlocksInLiveTurn(List.of(
                para("a0:0", "a0", "prev reply"), userPara, headOnly)),
            "new user turn resets live turn even after prior assistant blocks");

        // resolveState(ChatState) checks
        ChatState hiddenState = ChatState.initial(1L, "s1", "T").withDocument(
            new ha.chi.neo.ui.model.BlockReducer.Document(1, List.of(userPara, codeBlock), Map.of()), false);
        ChatLiveFooterHelper.FooterState fsHidden = ChatLiveFooterHelper.resolveState(hiddenState);
        check(fsHidden.mode() == LivenessDotsView.Mode.HIDDEN && !fsHidden.showFooter() && fsHidden.label().isEmpty(),
            "!liveStreaming -> Mode.HIDDEN");
        check(ChatLiveFooterHelper.resolveState(null).mode() == LivenessDotsView.Mode.HIDDEN,
            "null ChatState -> Mode.HIDDEN");

        ChatState dotsState = ChatState.initial(1L, "s1", "T").withDocument(
            new ha.chi.neo.ui.model.BlockReducer.Document(1, List.of(userPara, headOnly, footOnly, divOnly), Map.of()), true);
        ChatLiveFooterHelper.FooterState fsDots = ChatLiveFooterHelper.resolveState(dotsState);
        check(fsDots.mode() == LivenessDotsView.Mode.DOTS && fsDots.showFooter() && fsDots.label().isEmpty(),
            "liveStreaming + header/footer/divider alone -> Mode.DOTS");

        ChatState tailToolState = ChatState.initial(1L, "s1", "T").withDocument(
            new ha.chi.neo.ui.model.BlockReducer.Document(1, List.of(userPara, toolGroup), Map.of()), true);
        check(ChatLiveFooterHelper.resolveState(tailToolState).mode() == LivenessDotsView.Mode.TAIL,
            "liveStreaming + ToolGroupBlock -> Mode.TAIL");

        ChatState compactingState = ChatState.initial(1L, "s1", "T")
            .withDocument(new ha.chi.neo.ui.model.BlockReducer.Document(1, List.of(userPara, codeBlock), Map.of()), true)
            .withContextUsage(new ContextUsageState(90000, 100000, 80000, true));
        ChatLiveFooterHelper.FooterState fsComp = ChatLiveFooterHelper.resolveState(compactingState);
        check(fsComp.mode() == LivenessDotsView.Mode.TAIL && "正在压缩上下文…".equals(fsComp.label()),
            "compacting sets compacting label while preserving Mode.TAIL");

        // Boundary guards: isLiveFooterPosition & itemCountFor & resolveFooterDiffOp
        check(!ChatLiveFooterHelper.isLiveFooterPosition(0, 0, false), "hidden footer -> pos 0 not footer");
        check(ChatLiveFooterHelper.isLiveFooterPosition(0, 0, true), "empty list + showFooter -> pos 0 is footer");
        check(ChatLiveFooterHelper.isLiveFooterPosition(5, 5, true), "pos == blockCount + showFooter -> footer");
        check(!ChatLiveFooterHelper.isLiveFooterPosition(4, 5, true), "pos < blockCount -> not footer");
        check(!ChatLiveFooterHelper.isLiveFooterPosition(6, 5, true), "pos > blockCount -> not footer");
        check(!ChatLiveFooterHelper.isLiveFooterPosition(-1, -1, true), "negative blockCount guarded");

        check(ChatLiveFooterHelper.itemCountFor(0, false) == 0, "itemCountFor(0, false) == 0");
        check(ChatLiveFooterHelper.itemCountFor(0, true) == 1, "itemCountFor(0, true) == 1");
        check(ChatLiveFooterHelper.itemCountFor(4, true) == 5, "itemCountFor(4, true) == 5");
        check(ChatLiveFooterHelper.itemCountFor(-3, true) == 1, "itemCountFor negative clamped to 0 + 1");

        check(ChatLiveFooterHelper.resolveFooterDiffOp(ChatLiveFooterHelper.HIDDEN, fsDots)
                == ChatLiveFooterHelper.FooterDiffOp.INSERT,
            "HIDDEN -> DOTS resolves INSERT");
        check(ChatLiveFooterHelper.resolveFooterDiffOp(fsDots, fsComp)
                == ChatLiveFooterHelper.FooterDiffOp.CHANGE,
            "DOTS -> TAIL resolves CHANGE");
        check(ChatLiveFooterHelper.resolveFooterDiffOp(fsComp, ChatLiveFooterHelper.HIDDEN)
                == ChatLiveFooterHelper.FooterDiffOp.REMOVE,
            "TAIL -> HIDDEN resolves REMOVE");
        check(ChatLiveFooterHelper.resolveFooterDiffOp(fsDots, new ChatLiveFooterHelper.FooterState(LivenessDotsView.Mode.DOTS, ""))
                == ChatLiveFooterHelper.FooterDiffOp.NONE,
            "identical FooterState resolves NONE");
    }

    private static void testChatFrameBatcherContextUsageAndAdoptSessionId() {
        // 1. Pre-existing model limits survive adoptSessionId when sessionId starts empty
        ChatState init = ChatState.initial(10L, "", "")
            .withContextUsage(ContextUsageState.EMPTY.withModelLimits(200_000, 160_000));
        Store<ChatState> store = new Store<>(init);
        RecordingScheduler scheduler = new RecordingScheduler();
        List<RecordedBatch> batches = new ArrayList<>();
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, scheduler, (gen, next, from, adopted, refresh, agents) ->
            batches.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batcher.reset(10L);

        batcher.enqueue(10L, new NativeStreamEvent.RunLifecycle("run_start", "sess-adopted", "run-10", false));
        batcher.enqueue(10L, new NativeStreamEvent.Compacting("sess-adopted", "run-10"));
        batcher.enqueue(10L, new NativeStreamEvent.Usage("sess-adopted", "run-10", 88_000, 0));
        scheduler.runScheduledFrame();

        check(batches.size() == 1, "contextUsage batch applied");
        RecordedBatch b0 = batches.get(0);
        check("sess-adopted".equals(b0.adoptedSessionId) && "sess-adopted".equals(b0.nextState.sessionId()),
            "adoptSessionId adopted sess-adopted");
        check(b0.nextState.contextUsage().contextTokens() == 88_000
            && b0.nextState.contextUsage().contextWindow() == 200_000
            && b0.nextState.contextUsage().compactLine() == 160_000
            && !b0.nextState.contextUsage().compacting(),
            "adoptSessionId preserved model limits and Usage updated tokens & cleared compacting");

        // 2. Compacting -> Compacted(-1) preserves tokens & clears compacting -> Compacted(4200) -> Usage(12000, 250000)
        batcher.enqueue(10L, new NativeStreamEvent.Compacting("sess-adopted", "run-10"));
        scheduler.runScheduledFrame();
        check(batches.get(1).nextState.contextUsage().compacting()
            && batches.get(1).nextState.contextUsage().contextTokens() == 88_000,
            "Compacting sets flag without altering tokens");

        batcher.enqueue(10L, new NativeStreamEvent.Compacted("sess-adopted", "run-10", -1));
        batcher.enqueue(10L, new NativeStreamEvent.Compacting("sess-adopted", "run-10"));
        batcher.enqueue(10L, new NativeStreamEvent.Compacted("sess-adopted", "run-10", 4_200));
        batcher.enqueue(10L, new NativeStreamEvent.Usage("sess-adopted", "run-10", 12_000, 250_000));
        scheduler.runScheduledFrame();

        ContextUsageState cu2 = batches.get(2).nextState.contextUsage();
        check(!cu2.compacting() && cu2.contextTokens() == 12_000
            && cu2.contextWindow() == 250_000 && cu2.compactLine() == 160_000,
            "FIFO Compacted(-1) -> Compacting -> Compacted(4200) -> Usage(12000, 250000) reduces in order");

        // 3. run_end clears stuck compacting flag when no compacted/usage arrived
        batcher.enqueue(10L, new NativeStreamEvent.Compacting("sess-adopted", "run-10"));
        batcher.enqueue(10L, new NativeStreamEvent.RunLifecycle("run_end", "sess-adopted", "run-10", false));
        scheduler.runScheduledFrame();

        RecordedBatch b3 = batches.get(3);
        check(!b3.nextState.liveStreaming() && !b3.nextState.contextUsage().compacting()
            && b3.nextState.contextUsage().contextTokens() == 12_000,
            "run_end stops liveStreaming and clears stuck compacting flag");

        // 4. PatchBlocks-triggered adoptSessionId also preserves contextUsage
        ChatState init2 = ChatState.initial(11L, "", "")
            .withContextUsage(new ContextUsageState(35_000, 128_000, 100_000, false));
        Store<ChatState> store2 = new Store<>(init2);
        List<RecordedBatch> batches2 = new ArrayList<>();
        ChatFrameBatcher batcher2 = new ChatFrameBatcher(store2, scheduler, (gen, next, from, adopted, refresh, agents) ->
            batches2.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batcher2.reset(11L);
        batcher2.enqueue(11L, new NativeStreamEvent.PatchBlocks(
            "sess-pb", "run-11", "live:pb", 1, 0, 0,
            List.of(para("pb1", "live:pb", "hello"))
        ));
        scheduler.runScheduledFrame();
        check(batches2.size() == 1 && "sess-pb".equals(batches2.get(0).adoptedSessionId),
            "PatchBlocks adopted sessionId");
        check(batches2.get(0).nextState.contextUsage().equals(new ContextUsageState(35_000, 128_000, 100_000, false)),
            "PatchBlocks-triggered adoptSessionId preserves contextUsage");
    }

    private static void testNativeContextBarFormatting() {
        // null & EMPTY
        check("".equals(NativeContextBarView.formatUsageLabel(null)),
            "formatUsageLabel(null) returns empty string");
        check("".equals(NativeContextBarView.formatPercentText(null)),
            "formatPercentText(null) returns empty string");
        check("".equals(NativeContextBarView.formatUsageLabel(ContextUsageState.EMPTY)),
            "formatUsageLabel(EMPTY) returns empty string");
        check("".equals(NativeContextBarView.formatPercentText(ContextUsageState.EMPTY)),
            "formatPercentText(EMPTY) returns empty string");
        check(ContextUsageState.EMPTY.percent() == -1,
            "EMPTY.percent() == -1");

        // No scale -> !hasBarData -> empty strings
        ContextUsageState noScale = new ContextUsageState(50_000, 0, 0, false);
        check(!noScale.hasBarData() && noScale.percent() == -1,
            "noScale hasBarData() is false and percent() == -1");
        check("".equals(NativeContextBarView.formatUsageLabel(noScale)),
            "formatUsageLabel(noScale) returns empty string");
        check("".equals(NativeContextBarView.formatPercentText(noScale)),
            "formatPercentText(noScale) returns empty string");

        // compacting=true without bar data
        ContextUsageState compactingNoData = new ContextUsageState(-1, 0, 0, true);
        check("正在压缩上下文…".equals(NativeContextBarView.formatUsageLabel(compactingNoData)),
            "formatUsageLabel(compacting without bar data) shows compacting text");
        check("".equals(NativeContextBarView.formatPercentText(compactingNoData)),
            "formatPercentText(compacting without bar data) returns empty string");

        // compacting=true with bar data
        ContextUsageState compactingWithData = new ContextUsageState(40_000, 100_000, 80_000, true);
        check("正在压缩上下文…".equals(NativeContextBarView.formatUsageLabel(compactingWithData)),
            "formatUsageLabel(compacting with bar data) shows compacting text");
        check(compactingWithData.percent() == 50
            && "50%".equals(NativeContextBarView.formatPercentText(compactingWithData)),
            "formatPercentText(compacting with bar data) formats percent");

        // Tokens < 1000
        ContextUsageState zeroTokens = new ContextUsageState(0, 500, 0, false);
        check("0 / 500".equals(NativeContextBarView.formatUsageLabel(zeroTokens)),
            "formatUsageLabel(0 / 500)");
        check(zeroTokens.percent() == 0 && "0%".equals(NativeContextBarView.formatPercentText(zeroTokens)),
            "formatPercentText(0 / 500) -> 0%");

        ContextUsageState subK = new ContextUsageState(512, 900, 0, false);
        check("512 / 900".equals(NativeContextBarView.formatUsageLabel(subK)),
            "formatUsageLabel(512 / 900)");
        check(subK.percent() == 57 && "57%".equals(NativeContextBarView.formatPercentText(subK)),
            "formatPercentText(512 / 900) -> 57%");

        ContextUsageState boundarySubK = new ContextUsageState(999, 1_500, 0, false);
        check("999 / 1.5k".equals(NativeContextBarView.formatUsageLabel(boundarySubK)),
            "formatUsageLabel(999 / 1500) -> 999 / 1.5k");

        // Tokens in thousands (k) and compactLine precedence
        ContextUsageState exactK = new ContextUsageState(1_000, 2_000, 0, false);
        check("1.0k / 2.0k".equals(NativeContextBarView.formatUsageLabel(exactK)),
            "formatUsageLabel(1000 / 2000) -> 1.0k / 2.0k");
        check(exactK.percent() == 50 && "50%".equals(NativeContextBarView.formatPercentText(exactK)),
            "formatPercentText(1000 / 2000) -> 50%");

        ContextUsageState scaledK = new ContextUsageState(88_000, 200_000, 160_000, false);
        check("88.0k / 160.0k".equals(NativeContextBarView.formatUsageLabel(scaledK)),
            "formatUsageLabel uses compactLine (160.0k) over contextWindow (200.0k)");
        check(scaledK.percent() == 55 && "55%".equals(NativeContextBarView.formatPercentText(scaledK)),
            "formatPercentText(88k / 160k) -> 55%");

        // Tokens in millions (M)
        ContextUsageState exactM = new ContextUsageState(1_000_000, 2_000_000, 0, false);
        check("1.00M / 2.00M".equals(NativeContextBarView.formatUsageLabel(exactM)),
            "formatUsageLabel(1M / 2M) -> 1.00M / 2.00M");
        check(exactM.percent() == 50 && "50%".equals(NativeContextBarView.formatPercentText(exactM)),
            "formatPercentText(1M / 2M) -> 50%");

        ContextUsageState fracM = new ContextUsageState(1_250_000, 2_000_000, 0, false);
        check("1.25M / 2.00M".equals(NativeContextBarView.formatUsageLabel(fracM)),
            "formatUsageLabel(1.25M / 2.00M)");
        check(fracM.percent() == 63 && "63%".equals(NativeContextBarView.formatPercentText(fracM)),
            "formatPercentText(1.25M / 2.00M) -> 63%");

        // Over-limit clamped to 100%
        ContextUsageState overLimit = new ContextUsageState(250_000, 200_000, 0, false);
        check(overLimit.percent() == 100 && "100%".equals(NativeContextBarView.formatPercentText(overLimit)),
            "percent() clamped at 100% when contextTokens > effectiveScale");
    }

    private static Path locateRepoPath(String relPath) throws IOException {
        String repoProp = System.getProperty("repo.root", "").trim();
        if (!repoProp.isEmpty()) {
            Path p = Paths.get(repoProp).resolve(relPath);
            if (Files.exists(p)) return p;
        }
        Path cur = Paths.get("").toAbsolutePath();
        while (cur != null) {
            Path candidate = cur.resolve(relPath);
            if (Files.exists(candidate)) return candidate;
            cur = cur.getParent();
        }
        throw new IOException("Cannot locate repo file: " + relPath);
    }

    private static String readRepoFile(String relPath) throws IOException {
        return Files.readString(locateRepoPath(relPath), StandardCharsets.UTF_8);
    }

    private static void testContextUsageHasDisplayDataAndFormatDisplayLabel() {
        check(!ContextUsageState.EMPTY.hasBarData() && !ContextUsageState.EMPTY.hasDisplayData(),
            "EMPTY has neither barData nor displayData");
        ContextUsageState zeroZero = new ContextUsageState(0, 0, 0, false);
        check(!zeroZero.hasBarData() && !zeroZero.hasDisplayData(),
            "zero tokens with contextWindow==0 hasBarData=false and hasDisplayData=false");

        ContextUsageState unknownWindow = new ContextUsageState(50_000, 0, 0, false);
        check(!unknownWindow.hasBarData(),
            "contextWindow == 0 keeps hasBarData() == false");
        check(unknownWindow.hasDisplayData(),
            "contextTokens > 0 with contextWindow == 0 sets hasDisplayData() == true");
        check("".equals(NativeContextBarView.formatUsageLabel(unknownWindow)),
            "formatUsageLabel preserves empty string for unknown contextWindow");
        check("".equals(NativeContextBarView.formatPercentText(unknownWindow)),
            "formatPercentText preserves empty string for unknown contextWindow");
        check("上下文 50.0k · 容量未知".equals(NativeContextBarView.formatDisplayLabel(unknownWindow)),
            "formatDisplayLabel shows unknown-window summary when contextTokens > 0");

        ContextUsageState compactingOnly = new ContextUsageState(-1, 0, 0, true);
        check(!compactingOnly.hasBarData() && compactingOnly.hasDisplayData(),
            "compacting == true with contextWindow == 0 sets hasDisplayData() == true");
        check("正在压缩上下文…".equals(NativeContextBarView.formatDisplayLabel(compactingOnly)),
            "formatDisplayLabel shows compacting text");

        ContextUsageState knownWindow = new ContextUsageState(40_000, 100_000, 0, false);
        check(knownWindow.hasBarData() && knownWindow.hasDisplayData(),
            "known window sets both hasBarData() and hasDisplayData() true");
        check("40.0k / 100.0k".equals(NativeContextBarView.formatDisplayLabel(knownWindow)),
            "formatDisplayLabel formats known window usage");
    }

    private static void testChatPaginationSlackAndScrollStateIdle() {
        check(ChatPaginationController.STICK_BOTTOM_SLACK_DP == 320,
            "ChatPaginationController.STICK_BOTTOM_SLACK_DP == 320");
        int thresholdAt25x = Math.round(ChatPaginationController.STICK_BOTTOM_SLACK_DP * 2.5f);
        check(thresholdAt25x == 800, "320dp @ 2.5x == 800px");
        check(ChatPaginationController.isNearBottomPx(4000, 1000, 2200, thresholdAt25x, true),
            "800px from bottom <= 320dp threshold -> near bottom");
        check(!ChatPaginationController.isNearBottomPx(4000, 1000, 2199, thresholdAt25x, true),
            "801px from bottom > 320dp threshold -> not near bottom");

        // Verify ChatLiveFooterHelper.Phase multi-phase resolution & adapterPositionForBlock
        ParagraphBlock userPara = new ParagraphBlock("u1:0", "u1", "user", "body", 0, 0, "", false, "hi", List.of());
        ParagraphBlock replyPara = para("a1:0", "a1", "reply");
        ChatState waitingState = ChatState.initial(1L, "s1", "T").withDocument(
            new ha.chi.neo.ui.model.BlockReducer.Document(1, List.of(userPara), Map.of()), true);
        ChatLiveFooterHelper.FooterState fsWait = ChatLiveFooterHelper.resolveState(
            waitingState, ChatLiveFooterHelper.Phase.WAITING, 3L);
        check(fsWait.mode() == LivenessDotsView.Mode.DOTS && "等待回复 · 3 秒".equals(fsWait.label()),
            "WAITING phase with elapsed 3s shows DOTS and elapsed label");

        ChatState streamState = ChatState.initial(1L, "s1", "T").withDocument(
            new ha.chi.neo.ui.model.BlockReducer.Document(1, List.of(userPara, replyPara), Map.of()), true);
        for (ChatLiveFooterHelper.Phase p : new ChatLiveFooterHelper.Phase[] {
            ChatLiveFooterHelper.Phase.THINKING,
            ChatLiveFooterHelper.Phase.TOOLING,
            ChatLiveFooterHelper.Phase.STREAMING
        }) {
            ChatLiveFooterHelper.FooterState fs = ChatLiveFooterHelper.resolveState(streamState, p, 3L);
            check(fs.mode() == LivenessDotsView.Mode.TAIL,
                p.name() + " with content resolves Mode.TAIL");
        }
        ChatLiveFooterHelper.FooterState fsCompact = ChatLiveFooterHelper.resolveState(
            streamState, ChatLiveFooterHelper.Phase.COMPACTING, 5L);
        check(fsCompact.mode() == LivenessDotsView.Mode.TAIL && "正在压缩上下文…".equals(fsCompact.label()),
            "COMPACTING phase resolves Mode.TAIL with compacting label");

        check(ChatLiveFooterHelper.adapterPositionForBlock(0, 3) == 0, "adapterPositionForBlock(0,3) == 0");
        check(ChatLiveFooterHelper.adapterPositionForBlock(2, 3) == 2, "adapterPositionForBlock(2,3) == 2");
        check(ChatLiveFooterHelper.adapterPositionForBlock(3, 3) == -1, "adapterPositionForBlock(3,3) == -1");
        check(ChatLiveFooterHelper.adapterPositionForBlock(-1, 3) == -1, "adapterPositionForBlock(-1,3) == -1");
    }

    private static void testZeroAnimStylesAndDrawableResources() throws IOException {
        String noAnimXml = readRepoFile("android/res/anim/no_window_anim.xml");
        check(noAnimXml.contains("<alpha") && noAnimXml.contains("android:duration=\"0\""),
            "android/res/anim/no_window_anim.xml defines 0ms alpha animation");

        for (String stylePath : new String[] {
            "android/res/values/styles.xml",
            "android/res/values-night/styles.xml"
        }) {
            String xml = readRepoFile(stylePath);
            check(xml.contains("name=\"NoWindowAnim\""), stylePath + " defines NoWindowAnim");
            check(xml.contains("android:windowEnterAnimation\">@anim/no_window_anim</item>")
                    && xml.contains("android:windowExitAnimation\">@anim/no_window_anim</item>"),
                stylePath + " NoWindowAnim uses @anim/no_window_anim for enter & exit animations");
            check(xml.contains("name=\"NoAnimDialogDark\"")
                    && xml.contains("name=\"NoAnimDialogLight\"")
                    && xml.contains("android:windowAnimationStyle\">@style/NoWindowAnim</item>"),
                stylePath + " defines NoAnimDialogDark & NoAnimDialogLight with NoWindowAnim");
        }

        check(ThemeDialogHelper.resolveNoAnimDialogTheme(null, true) == NativeTheme.resolveAlertDialogTheme(true),
            "ThemeDialogHelper.resolveNoAnimDialogTheme(null, true) falls back to dark alert theme");
        check(ThemeDialogHelper.resolveNoAnimDialogTheme(null, false) == NativeTheme.resolveAlertDialogTheme(false),
            "ThemeDialogHelper.resolveNoAnimDialogTheme(null, false) falls back to light alert theme");

        for (String iconName : new String[] {
            "ic_arrow_down", "ic_share", "ic_resend",
            "ic_term", "ic_settings", "ic_swap", "ic_logout", "ic_bolt", "ic_bolt_solid"
        }) {
            String iconXml = readRepoFile("android/res/drawable/" + iconName + ".xml");
            check(iconXml.contains("<vector") && iconXml.contains("<path"),
                "android/res/drawable/" + iconName + ".xml is a valid vector drawable");
            int id = NativeHostBridge.drawableId(null, iconName);
            check(id != 0, "NativeHostBridge.drawableId maps " + iconName + " to non-zero R.drawable");
        }
        check(NativeHostBridge.drawableId(null, "ic_palette") == 0,
            "retired topbar ic_palette is no longer mapped by NativeHostBridge.drawableId");
        java.io.File drawDir = new java.io.File(System.getProperty("repo.root", "."), "android/res/drawable");
        java.io.File[] drawXmls = drawDir.listFiles((d, n) -> n.startsWith("ic_") && n.endsWith(".xml"));
        check(drawXmls != null && drawXmls.length >= 65, "res/drawable has all ic_*.xml vector icons");
        if (drawXmls != null) {
            java.util.Set<Integer> seenIds = new java.util.HashSet<>();
            for (java.io.File xml : drawXmls) {
                String nm = xml.getName().substring(0, xml.getName().length() - 4);
                int id = NativeHostBridge.drawableId(null, nm);
                check(id != 0 && seenIds.add(id), "NativeHostBridge.drawableId uniquely maps " + nm);
            }
        }
        int idDown = NativeHostBridge.drawableId(null, "ic_arrow_down");
        int idShare = NativeHostBridge.drawableId(null, "ic_share");
        int idResend = NativeHostBridge.drawableId(null, "ic_resend");
        check(idDown != idShare && idDown != idResend && idShare != idResend,
            "ic_arrow_down, ic_share, ic_resend map to distinct drawable IDs");
    }

    private static void testBatch03SessionSwitchAndNewerPaginationContracts() {
        // #17: ChatFrameBatcher handles SessionSwitched for matching run/session without losing view, ignores other runs
        NativeSessionPage pgA = new NativeSessionPage(
            "acp-A", "ACP A", "/w", 1, List.of(para("b-a1", "m-a1", "初始消息A")),
            "50:0", true, 100L, "run-1", Map.of(), "b1", 1L
        );
        ChatState initA = ChatState.initial(20L, "acp-A", "ACP A").withInitialPage(pgA);
        Store<ChatState> store = new Store<>(initA);
        RecordingScheduler scheduler = new RecordingScheduler();
        List<RecordedBatch> batches = new ArrayList<>();
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, scheduler, (gen, next, from, adopted, refresh, agents) ->
            batches.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batcher.reset(20L);

        batcher.enqueue(20L, new NativeStreamEvent.SessionSwitched("run-1", "acp-A", "acp-B"));
        batcher.enqueue(20L, new NativeStreamEvent.PatchBlocks("acp-B", "run-1", "live:run-1:a0", 1, 0, 0,
            List.of(para("live:run-1:a0:b0", "live:run-1:a0", "assistant", "新正文"))));
        scheduler.runScheduledFrame();

        check(batches.size() == 1, "#17 SessionSwitched batch emitted");
        ChatState sB = batches.get(0).nextState;
        check("acp-B".equals(sB.sessionId()), "#17 ChatState sessionId switched to acp-B");
        check(!sB.hasMoreOlder() && "0:0".equals(sB.oldestCursor()), "#17 older pagination cursor reset on switched session");
        check(sB.blocks().size() == 2 && "b-a1".equals(sB.blocks().get(0).blockId())
            && "live:run-1:a0:b0".equals(sB.blocks().get(1).blockId()),
            "#17 SessionSwitched keeps prior turn and appends new session B stream blocks");

        // Concurrent other run switching must NOT hijack current view acp-B
        batcher.enqueue(20L, new NativeStreamEvent.SessionSwitched("run-other", "acp-X", "acp-Y"));
        scheduler.runScheduledFrame();
        check("acp-B".equals(store.getState().sessionId()),
            "#17 unrelated run SessionSwitched does not hijack acp-B");

        // #18: ChatFrameBatcher blocks unseen live PatchBlocks when hasMoreNewer == true (anchored bookmark window)
        NativeSessionPage anchored = ha.chi.neo.ui.model.BlockCodec.decodeSessionPage(
            "{\"id\":\"s-bm\",\"title\":\"BM\",\"cwd\":\"/w\",\"schemaEpoch\":1,"
            + "\"cursor\":\"100:0\",\"hasMore\":true,\"nextCursor\":\"200:0\",\"hasMoreNewer\":true,\"anchored\":true,"
            + "\"size\":500,\"liveRunId\":\"r-live\",\"busBoot\":\"b1\",\"busSeq\":1,"
            + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b-bm\",\"msgId\":\"m-bm\",\"role\":\"user\",\"variant\":\"body\",\"text\":\"书签内容\"}]}"
        );
        ChatState anchoredState = ChatState.initial(30L, "s-bm", "BM").withInitialPage(anchored);
        Store<ChatState> bmStore = new Store<>(anchoredState);
        ChatFrameBatcher bmBatcher = new ChatFrameBatcher(bmStore, scheduler, (g, n, f, a, r, ag) -> {});
        bmBatcher.reset(30L);
        bmBatcher.enqueue(30L, new NativeStreamEvent.PatchBlocks("s-bm", "r-live", "live:r-live:a9", 1, 0, 0,
            List.of(para("live:r-live:a9:b0", "live:r-live:a9", "assistant", "不应插到书签中间的实时块"))));
        scheduler.runScheduledFrame();
        check(bmStore.getState().blocks().size() == 1 && "b-bm".equals(bmStore.getState().blocks().get(0).blockId()),
            "#18 ChatFrameBatcher guards unseen live PatchBlocks when hasMoreNewer == true");

        // #18: ChatPaginationController.shouldTriggerLoadNewer behavior
        check(ChatPaginationController.shouldTriggerLoadNewer(true, false, false, 15, 20),
            "#18 triggers load-newer when scrolled near bottom of anchored list");
        check(!ChatPaginationController.shouldTriggerLoadNewer(false, false, false, 19, 20),
            "#18 does not trigger load-newer when hasMoreNewer == false");
        check(!ChatPaginationController.shouldTriggerLoadNewer(true, false, true, 19, 20),
            "#18 does not trigger load-newer while already loading");
        check(!ChatPaginationController.shouldTriggerLoadNewer(true, true, false, 19, 20),
            "#18 anchored initial guard suppresses false initial load-newer before user scrolls");

        // #18 Medium: 锚定书签打开存在 hasMoreNewer 或 anchoredInitialMode 时，绝不能因 pendingInitialScrollToEnd 错滚至锚点页底
        check(ChatPaginationController.decidePrependCommit(10, true, false, false, true, false, true, false, true)
                == ChatPaginationController.PrependDecision.NONE,
            "#18 anchored/hasMoreNewer suppresses pendingInitialScrollToEnd (returns NONE instead of SCROLL_BOTTOM)");
        check(!ChatPaginationController.shouldKeepPendingInitialScrollToEnd(true, true),
            "#18 shouldKeepPendingInitialScrollToEnd returns false when anchored/hasMoreNewer");
        check(ChatPaginationController.shouldKeepPendingInitialScrollToEnd(true, false),
            "#18 shouldKeepPendingInitialScrollToEnd keeps true for normal bottom open");
    }

    private static void testRtA06BatcherSwitchedFromSidAndCacheIsolation() {
        // 1. R-107: Existing session switch A -> B delivers from/to in single BatchListener callback (no read-back API)
        boolean hasLegacyReadback = false;
        for (var m : ChatFrameBatcher.class.getDeclaredMethods()) {
            if ("consumeSwitchedFromSid".equals(m.getName())) hasLegacyReadback = true;
        }
        check(!hasLegacyReadback, "R-107: ChatFrameBatcher removed consumeSwitchedFromSid() read-back API");
        boolean hasLegacyField = false;
        for (var f : ChatFrameBatcher.class.getDeclaredFields()) {
            if ("lastSwitchedFromSid".equals(f.getName())) hasLegacyField = true;
        }
        check(!hasLegacyField, "R-107: ChatFrameBatcher removed lastSwitchedFromSid cross-callback field");

        NativeSessionPage pgA = new NativeSessionPage(
            "acp-A", "ACP A", "/w", 1, List.of(para("b-a1", "m-a1", "turn1")),
            "50:0", true, 100L, "run-1", Map.of(), "b1", 1L
        );
        Store<ChatState> store = new Store<>(ChatState.initial(20L, "acp-A", "ACP A").withInitialPage(pgA));
        RecordingScheduler scheduler = new RecordingScheduler();
        List<RecordedBatch> delivered = new ArrayList<>();
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, scheduler, (gen, next, from, adopted, refresh, agents) ->
            delivered.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batcher.reset(20L);
        batcher.enqueue(20L, new NativeStreamEvent.SessionSwitched("run-1", "acp-A", "acp-B"));
        scheduler.runScheduledFrame();
        check(delivered.size() == 1 && "acp-A".equals(delivered.get(0).switchedFromSid)
                && "acp-B".equals(delivered.get(0).adoptedSessionId)
                && !delivered.get(0).needsRefresh && !delivered.get(0).needsAgents,
            "R-107: existing session switch delivers (from=acp-A, to=acp-B) in single frame callback");

        // 2. Blank-to-real adoption delivers empty switchedFromSid and real adoptedSessionId
        Store<ChatState> blankStore = new Store<>(ChatState.initial(21L, "", "新对话"));
        delivered.clear();
        ChatFrameBatcher blankBatcher = new ChatFrameBatcher(blankStore, scheduler, (gen, next, from, adopted, refresh, agents) ->
            delivered.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        blankBatcher.reset(21L);
        blankBatcher.enqueue(21L, new NativeStreamEvent.PatchBlocks("s-new", "r1", "live:r1:a0", 1, 0, 0,
            List.of(para("live:r1:a0:b0", "live:r1:a0", "hi"))));
        scheduler.runScheduledFrame();
        check(delivered.size() == 1 && "".equals(delivered.get(0).switchedFromSid)
                && "s-new".equals(delivered.get(0).adoptedSessionId),
            "R-107: blank-to-real adoption delivers switchedFromSid='', adopted='s-new'");

        // 3. SessionPageCache & SessionAuxCache isolation across switch
        SessionPageCache cache = new SessionPageCache();
        cache.put("acp-A", pgA);
        cache.put("acp-B", dummyPage("acp-B", "ACP B", "old B"));
        cache.put("acp-C", dummyPage("acp-C", "ACP C", "C stays"));
        cache.invalidate("acp-A");
        cache.invalidate("acp-B");
        check(cache.get("acp-A") == null && cache.get("acp-B") == null && cache.get("acp-C") != null,
            "RT-A06: invalidating A and B preserves unrelated C cache");
    }

    private static void testRtA07BookmarkTicketAndLivePreservation() {
        SessionAuxCache aux = new SessionAuxCache();
        DrawerModels.BookmarkItem bm1 = new DrawerModels.BookmarkItem(
            "bm1", "S1", "", "uuid-11111111", 100L, 0, "assistant", "same text", 1000L);

        // Earlier in-flight GET ticket is invalidated once user binds bookmark locally
        long staleGetTicket = aux.nextBookmarksTicket();
        aux.bindBookmarkForMsg("S1", "live:r1:a", bm1);
        check(!aux.isBookmarksTicketCurrent(staleGetTicket),
            "RT-A07: bindBookmarkForMsg invalidates earlier in-flight GET bookmarks ticket");
        check(aux.isMessageBookmarked("live:r1:a"),
            "RT-A07: live:r1:a is bookmarked right after local bind");

        // Even if stale replaceBookmarks([]) runs, subsequent replaceBookmarks([bm1]) recovers live:r1:a
        aux.replaceBookmarks(List.of());
        check(!aux.isMessageBookmarked("live:r1:a"),
            "RT-A07: unbookmarked uuid state reflects current server list");
        aux.replaceBookmarks(List.of(bm1));
        check(aux.isMessageBookmarked("live:r1:a") && List.of("bm1").equals(aux.bookmarkIdsForMsg("live:r1:a")),
            "RT-A07: liveMsgToUuid survives stale empty replaceBookmarks and recovers on [bm1]");

        long beforeClearTicket = aux.nextBookmarksTicket();
        aux.clear();
        check(!aux.isBookmarksTicketCurrent(beforeClearTicket) && !aux.isMessageBookmarked("live:r1:a"),
            "RT-A07: aux.clear() clears liveMsgToUuid and invalidates older tickets");
    }

    private static void testRtA10AnchoredJumpToBottomDecision() {
        // Latest-page bookmark (hasMoreNewer=false) while anchoredInitialMode=true -> NONE
        check(ChatPaginationController.decidePrependCommit(
                20, false, false, false, true, false, true, true, true)
                == ChatPaginationController.PrependDecision.NONE,
            "RT-A10: anchoredInitialMode=true blocks live SCROLL_BOTTOM");
        // After scrollToBottomImmediate() clears anchoredInitialMode (and hasMoreNewer=false) -> SCROLL_BOTTOM
        check(ChatPaginationController.decidePrependCommit(
                20, false, false, false, true, false, true, true, false)
                == ChatPaginationController.PrependDecision.SCROLL_BOTTOM,
            "RT-A10: clearing anchoredInitialMode on latest-page bookmark restores SCROLL_BOTTOM");
    }

    private static void testRtB09MoveProjectAnchoredCwdAndCacheInvalidation() {
        // 1. Anchored session (hasMoreNewer == true) updates cwd without dropping blocks or pagination cursors
        NativeSessionPage anchored = ha.chi.neo.ui.model.BlockCodec.decodeSessionPage(
            "{\"id\":\"s-act\",\"title\":\"Act\",\"cwd\":\"/proj/A\",\"schemaEpoch\":1,"
            + "\"cursor\":\"100:0\",\"hasMore\":true,\"nextCursor\":\"200:0\",\"hasMoreNewer\":true,\"anchored\":true,"
            + "\"size\":500,\"busBoot\":\"b1\",\"busSeq\":1,"
            + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b-1\",\"msgId\":\"m-1\",\"role\":\"user\",\"variant\":\"body\",\"text\":\"锚点页\"}]}"
        );
        ChatState st = ChatState.initial(5L, "s-act", "Act").withInitialPage(anchored);
        ChatState moved = st.withCwd("/proj/B");
        check("/proj/B".equals(moved.cwd()) && moved.hasMoreNewer() && "200:0".equals(moved.nextCursor())
            && moved.blocks().equals(st.blocks()) && moved.pages().equals(st.pages())
            && moved.blocksSeq() == st.blocksSeq(),
            "RT-B09: moving active session while hasMoreNewer==true updates cwd and preserves anchored pagination");

        // 2. WorkspaceDirPolicy.parseMovedSessionIdFromApiPath parses /api/sessions/<sid>/move safely
        check("s-other".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s-other/move")),
            "RT-B09: parses /api/sessions/s-other/move");
        check("s 2".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s%202/move?v=1")),
            "RT-B09: decodes URL-encoded sid and strips query");
        check("s+2".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s%2B2/move")),
            "RT-B09: decodes %2B as literal plus");
        check("s+2".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s+2/move")),
            "RT-B09: preserves literal plus in path segment");
        check("会话1".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/%E4%BC%9A%E8%AF%9D1/move")),
            "RT-B09: decodes UTF-8 multibyte sid");
        check("".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s-other/rename")),
            "RT-B09: ignores non-move session route");
        check("".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions//move")),
            "RT-B09: rejects empty sid move route");
        check("".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/a/b/move")),
            "RT-B09: rejects nested slash sid move route");
    }

    private static void testR2A04A05SwitchAndRefreshContracts() throws Exception {
        // R2-A04: Multi-page session A (including droppedFromBottom > 0) switched to B via adoptSwitchedSession, then refreshed with B
        ChatState multiA = ChatState.initial(1L, "A", "A")
            .withInitialPage(new NativeSessionPage("A", "A", "/ws", 1, List.of(para("a_p1", "a:a1", "A1")), "100:0", true, 0L, "", Map.of()))
            .withOlderPage(new NativeSessionPage("A", "A", "/ws", 1, List.of(para("a_p0", "a:a0", "A0")), "0:0", false, 0L, "", Map.of()));
        var adoptSwitchedM = ChatFrameBatcher.class.getDeclaredMethod("adoptSwitchedSession", ChatState.class, String.class);
        adoptSwitchedM.setAccessible(true);
        ChatState switchedB = (ChatState) adoptSwitchedM.invoke(null, multiA, "B");
        check(switchedB.pages().size() == 1 && switchedB.droppedFromBottom() == 0
                && !switchedB.hasMoreNewer() && switchedB.nextCursor().isEmpty(),
            "R2-A04: adoptSwitchedSession collapses pages to single slice and resets droppedFromBottom/nextCursor/hasMoreNewer");
        NativeSessionPage freshB = new NativeSessionPage("B", "B", "/ws", 1,
            List.of(para("b_u0", "u:bbbbbbbb", "user", "hi B"), para("b_a0", "a:bbbbbbbb", "assistant", "reply B")),
            "0:0", false, 0L, "r_b", Map.of());
        ChatState afterRefreshB = switchedB.withRefreshedInitialPage(freshB);
        check(afterRefreshB.droppedFromBottom() == 0
                && afterRefreshB.blocks().size() == 2
                && "b_u0".equals(afterRefreshB.blocks().get(0).blockId())
                && afterRefreshB.blocks().stream().noneMatch(b -> b.blockId().startsWith("a_p")),
            "R2-A04: withRefreshedInitialPage after multi-page switch replaces A blocks cleanly with B");

        // R-107 / R2-A05: Same-frame net transitions delivered directly in single callback (zero read-back)
        RecordingScheduler sched = new RecordingScheduler();
        Store<ChatState> storeABC = new Store<>(ChatState.initial(1L, "A", "A").withInitialPage(dummyPage("A", "A", "fromA")));
        List<RecordedBatch> abcOut = new ArrayList<>();
        ChatFrameBatcher batchABC = new ChatFrameBatcher(storeABC, sched, (gen, next, from, adopted, refresh, agents) ->
            abcOut.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batchABC.reset(1L);
        batchABC.enqueue(1L, new NativeStreamEvent.SessionSwitched("r1", "A", "B"));
        batchABC.enqueue(1L, new NativeStreamEvent.SessionSwitched("r2", "B", "C"));
        batchABC.enqueue(1L, new NativeStreamEvent.RunLifecycle("run_end", "C", "r2", false));
        sched.runScheduledFrame();
        check(abcOut.size() == 1 && "A".equals(abcOut.get(0).switchedFromSid)
                && "C".equals(abcOut.get(0).adoptedSessionId)
                && !abcOut.get(0).needsRefresh && abcOut.get(0).needsAgents,
            "R-107: same-frame A->B->C+run_end reports switchedFrom='A', adopted='C', needsAgents=true in 1 callback");

        Store<ChatState> storeBlank = new Store<>(ChatState.initial(2L, "", "new").withInitialPage(
            new NativeSessionPage("", "new", "", 1, List.of(), "0:0", false, 0L, "", Map.of())));
        List<RecordedBatch> blankOut = new ArrayList<>();
        ChatFrameBatcher batchBlank = new ChatFrameBatcher(storeBlank, sched, (gen, next, from, adopted, refresh, agents) ->
            blankOut.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batchBlank.reset(2L);
        batchBlank.enqueue(2L, new NativeStreamEvent.RunLifecycle("run_start", "A", "r1", false));
        batchBlank.enqueue(2L, new NativeStreamEvent.SessionSwitched("r1", "A", "B"));
        batchBlank.enqueue(2L, new NativeStreamEvent.ResetLive(2));
        sched.runScheduledFrame();
        check(blankOut.size() == 1 && "".equals(blankOut.get(0).switchedFromSid)
                && "B".equals(blankOut.get(0).adoptedSessionId) && blankOut.get(0).needsRefresh,
            "R-107: same-frame ''->A->B+ResetLive keeps switchedFrom='', adopted='B', needsRefresh=true");

        // R-107: Same-frame A -> B -> A clears both switchedFrom and adoptedSid (no adopt, no switch)
        Store<ChatState> storeRound = new Store<>(ChatState.initial(3L, "A", "A").withInitialPage(dummyPage("A", "A", "fromA")));
        List<RecordedBatch> roundOut = new ArrayList<>();
        ChatFrameBatcher batchRound = new ChatFrameBatcher(storeRound, sched, (gen, next, from, adopted, refresh, agents) ->
            roundOut.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        batchRound.reset(3L);
        batchRound.enqueue(3L, new NativeStreamEvent.SessionSwitched("r1", "A", "B"));
        batchRound.enqueue(3L, new NativeStreamEvent.SessionSwitched("r2", "B", "A"));
        sched.runScheduledFrame();
        check(roundOut.size() == 1 && "".equals(roundOut.get(0).switchedFromSid)
                && roundOut.get(0).adoptedSessionId == null && "A".equals(roundOut.get(0).nextState.sessionId()),
            "R-107: same-frame A->B->A delivers switchedFrom='' and adoptedSid=null (no claim/switch)");

        // R-107: gapGuard stays intact across mixed anchored/trimmed frames (PatchBlocks + AgEvent + SubDone + Usage + RunTokens)
        NativeSessionPage gapAnchored = ha.chi.neo.ui.model.BlockCodec.decodeSessionPage(
            "{\"id\":\"s-gap\",\"title\":\"Gap\",\"cwd\":\"/w\",\"schemaEpoch\":1,"
            + "\"cursor\":\"100:0\",\"hasMore\":true,\"nextCursor\":\"200:0\",\"hasMoreNewer\":true,\"anchored\":true,"
            + "\"size\":500,\"liveRunId\":\"r-g\",\"busBoot\":\"b1\",\"busSeq\":1,"
            + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b-anc\",\"msgId\":\"m-anc\",\"role\":\"user\",\"variant\":\"body\",\"text\":\"锚点\"}]}"
        );
        Store<ChatState> gapStore = new Store<>(ChatState.initial(4L, "s-gap", "Gap").withInitialPage(gapAnchored));
        List<RecordedBatch> gapOut = new ArrayList<>();
        ChatFrameBatcher gapBatcher = new ChatFrameBatcher(gapStore, sched, (gen, next, from, adopted, refresh, agents) ->
            gapOut.add(new RecordedBatch(gen, next, from, adopted, refresh, agents))
        );
        gapBatcher.reset(4L);
        gapBatcher.enqueue(4L, new NativeStreamEvent.PatchBlocks("s-gap", "r-g", "live:r-g:a1", 1, 0, 0,
            List.of(para("live:r-g:a1:b0", "live:r-g:a1", "unseen-tail-1"))));
        gapBatcher.enqueue(4L, new NativeStreamEvent.Usage("s-gap", "r-g", 1200, 100_000));
        gapBatcher.enqueue(4L, new NativeStreamEvent.RunTokens("s-gap", "r-g", 42));
        gapBatcher.enqueue(4L, new NativeStreamEvent.AgEvent("done", "s-gap", "ag-1", "worker", "t-unseen", "done", "", "", 100L));
        gapBatcher.enqueue(4L, new NativeStreamEvent.SubDoneEvent("s-gap", "sub-1", "t-sub-unseen", "done", true, "summary", ""));
        gapBatcher.enqueue(4L, new NativeStreamEvent.PatchBlocks("s-gap", "r-g", "live:r-g:a2", 1, 0, 0,
            List.of(para("live:r-g:a2:b0", "live:r-g:a2", "unseen-tail-2"))));
        sched.runScheduledFrame();
        check(gapOut.size() == 1
                && gapOut.get(0).nextState.hasMoreNewer()
                && "200:0".equals(gapOut.get(0).nextState.nextCursor())
                && gapOut.get(0).nextState.blocks().size() == 1
                && "b-anc".equals(gapOut.get(0).nextState.blocks().get(0).blockId())
                && gapOut.get(0).nextState.lastRunOutputTokens() == 42
                && gapOut.get(0).needsAgents,
            "R-107: gapGuard stays active across entire mixed frame (blocks unseen PatchBlocks/AgEvent/SubDone while preserving metadata)");

        // R-107: gapGuard also holds when droppedFromBottom > 0 (trimmed bottom window)
        ChatState trimmedState = ChatState.initial(5L, "s-trim", "Trim").withInitialPage(dummyPage("s-trim", "Trim", "tail"));
        for (int p = 1; p <= ChatState.UI_MAX_CACHED_PAGES + 1; p++) {
            trimmedState = trimmedState.withOlderPage(new NativeSessionPage("s-trim", "Trim", "/w", 1,
                List.of(para("old-" + p, "m-old-" + p, "old-" + p)), p + ":0", true, 1L, "", Map.of()));
        }
        int beforeTrimBlocks = trimmedState.blocks().size();
        Store<ChatState> trimStore = new Store<>(trimmedState);
        ChatFrameBatcher trimBatcher = new ChatFrameBatcher(trimStore, sched, (g, n, f, a, r, ag) -> {});
        trimBatcher.reset(5L);
        trimBatcher.enqueue(5L, new NativeStreamEvent.PatchBlocks("s-trim", "r-t", "live:r-t:a0", 1, 0, 0,
            List.of(para("live:r-t:a0:b0", "live:r-t:a0", "blocked-by-droppedFromBottom"))));
        sched.runScheduledFrame();
        check(trimStore.getState().droppedFromBottom() > 0 && trimStore.getState().blocks().size() == beforeTrimBlocks,
            "R-107: gapGuard blocks unseen live PatchBlocks when droppedFromBottom > 0");
    }

    private static void testR44FrameCoalescingNonTailCachePruningAndPartialPayloads() {
        // 1. Single-frame coalescing + reset/cancel -> 0 commits + A->B->A / switchedFromSid
        Store<ChatState> coalStore = new Store<>(
            ChatState.initial(50L, "s-coal", "Coal").withInitialPage(dummyPage("s-coal", "Coal", "base")));
        AtomicInteger commits = new AtomicInteger(0);
        coalStore.subscribe(st -> commits.incrementAndGet());
        commits.set(0);

        RecordingScheduler sched = new RecordingScheduler();
        ChatFrameBatcher batcher = new ChatFrameBatcher(coalStore, sched, (g, n, f, a, r, ag) -> {});
        batcher.reset(50L);
        batcher.enqueue(50L, new NativeStreamEvent.PatchBlocks("s-coal", "r1", "live:1", 1, 0, 0,
            List.of(para("live:1:0", "live:1", "delta-1"))));
        batcher.enqueue(50L, new NativeStreamEvent.UpdateBlock("s-coal", "r1", "live:1", 1, "live:1:0",
            Map.of("text", "delta-2")));
        batcher.enqueue(50L, new NativeStreamEvent.UpdateBlock("s-coal", "r1", "live:1", 1, "live:1:0",
            Map.of("text", "delta-3")));
        check(sched.scheduleCalls == 1 && commits.get() == 0,
            "R-44: 3 enqueues in one frame schedule once with 0 immediate commits");
        sched.runScheduledFrame();
        check(commits.get() == 1 && coalStore.getState().blocks().size() == 2
                && "delta-3".equals(((ParagraphBlock) coalStore.getState().blocks().get(1)).text()),
            "R-44: single frame flush commits exactly 1 Store state with final delta");

        // Enqueue then reset/cancel -> 0 commits even if stale frame callback attempted
        batcher.enqueue(50L, new NativeStreamEvent.UpdateBlock("s-coal", "r1", "live:1", 1, "live:1:0",
            Map.of("text", "cancelled-delta")));
        Runnable leakedTask = sched.pendingTask;
        batcher.reset(51L);
        check(sched.pendingTask == null && batcher.pendingCount() == 0,
            "R-44: reset cancels scheduled frame and clears pending queue");
        if (leakedTask != null) leakedTask.run();
        check(commits.get() == 1
                && "delta-3".equals(((ParagraphBlock) coalStore.getState().blocks().get(1)).text()),
            "R-44: cancelled/reset frame yields 0 Store commits");

        // 2. Non-tail page does NOT write cache (hasMoreNewer == true OR droppedFromBottom > 0)
        SessionPageCache cache = new SessionPageCache();
        NativeSessionPage latestTail = dummyPage("s-tail", "Latest", "tail-v1");
        cache.put("s-tail", latestTail);

        NativeSessionPage anchoredNonTail = ha.chi.neo.ui.model.BlockCodec.decodeSessionPage(
            "{\"id\":\"s-tail\",\"title\":\"Anchored\",\"cwd\":\"/w\",\"schemaEpoch\":1,"
            + "\"cursor\":\"50:0\",\"hasMore\":true,\"nextCursor\":\"100:0\",\"hasMoreNewer\":true,\"anchored\":true,"
            + "\"size\":500,\"busBoot\":\"b1\",\"busSeq\":1,"
            + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b-old\",\"msgId\":\"m-old\",\"role\":\"user\",\"variant\":\"body\",\"text\":\"old-anchor\"}]}"
        );
        ChatState anchoredSt = ChatState.initial(60L, "s-tail", "Anchored").withInitialPage(anchoredNonTail);
        boolean anchoredAtTail = !anchoredSt.canLoadNewerOrJumpLatest() && !anchoredNonTail.anchored() && !anchoredNonTail.hasMoreNewer();
        check(anchoredSt.hasMoreNewer() && anchoredSt.canLoadNewerOrJumpLatest() && !anchoredAtTail,
            "R-44: anchored/hasMoreNewer page is NOT at latest tail");
        if (anchoredAtTail) cache.put("s-tail", anchoredNonTail);
        check(cache.get("s-tail") == latestTail,
            "R-44: guarded SessionPageCache skips hasMoreNewer anchored page without poisoning tail cache");

        // Paging beyond UI_MAX_CACHED_PAGES (32) triggers droppedFromBottom > 0 -> NOT at latest tail
        ChatState paged = ChatState.initial(61L, "s-tail", "Latest").withInitialPage(latestTail);
        for (int p = 1; p <= ChatState.UI_MAX_CACHED_PAGES + 1; p++) {
            NativeSessionPage older = new NativeSessionPage("s-tail", "Latest", "/tmp/s-tail", 1,
                List.of(para("b-old-" + p, "m-old-" + p, "old-" + p)), p + ":0", true, 1L, "", Map.of());
            paged = paged.withOlderPage(older);
        }
        boolean droppedAtTail = !paged.canLoadNewerOrJumpLatest();
        check(paged.droppedFromBottom() > 0 && paged.canLoadNewerOrJumpLatest() && !droppedAtTail,
            "R-44: droppedFromBottom > 0 state is NOT at latest tail");
        if (droppedAtTail) {
            cache.put("s-tail", new NativeSessionPage("s-tail", "Poison", "/tmp", 1,
                paged.blocks(), paged.oldestCursor(), true, 1L, "", Map.of()));
        }
        check(cache.get("s-tail") == latestTail,
            "R-44: guarded SessionPageCache skips droppedFromBottom state without poisoning tail cache");

        NativeSessionPage freshTail = dummyPage("s-tail", "Latest v2", "tail-v2");
        ChatState freshTailSt = ChatState.initial(62L, "s-tail", "Latest v2").withInitialPage(freshTail);
        boolean freshAtTail = !freshTailSt.canLoadNewerOrJumpLatest() && !freshTail.anchored() && !freshTail.hasMoreNewer();
        check(freshAtTail, "R-44: non-anchored tail page with hasMoreNewer=false & droppedFromBottom=0 IS at latest tail");
        if (freshAtTail) cache.put("s-tail", freshTail);
        check(cache.get("s-tail") == freshTail,
            "R-44: valid latest-tail page updates SessionPageCache");

        // 3. Compact / window pruning: PageWindowReducer + BlockReducer.pruneToolResults drops evicted toolResults
        ToolGroupBlock tgTop = new ToolGroupBlock("tg-top", "m0", "assistant", "", "", "done", false,
            List.of(new ToolEntry("t-top", "tool", "read_file", "a", "", "ok", "done")));
        ToolGroupBlock tgMid = new ToolGroupBlock("tg-mid", "m1", "assistant", "", "", "done", false,
            List.of(new ToolEntry("t-mid", "tool", "edit_file", "b", "", "ok", "done")));
        ToolGroupBlock tgBot = new ToolGroupBlock("tg-bot", "m2", "assistant", "", "", "done", false,
            List.of(new ToolEntry("t-bot", "tool", "run_command", "c", "", "ok", "done")));
        List<UiBlock> all3 = List.of(tgTop, tgMid, tgBot);
        List<BlockReducer.PageSlice> slices3 = List.of(
            new BlockReducer.PageSlice("10:0", 1),
            new BlockReducer.PageSlice("20:0", 1),
            new BlockReducer.PageSlice("30:0", 1)
        );
        Map<String, ToolResultPatch> allResults = new LinkedHashMap<>();
        allResults.put("t-top", new ToolResultPatch("t-top", true, false, "res-top"));
        allResults.put("t-mid", new ToolResultPatch("t-mid", true, false, "res-mid"));
        allResults.put("t-bot", new ToolResultPatch("t-bot", true, false, "res-bot"));
        allResults.put("t-unmatched-old", new ToolResultPatch("t-unmatched-old", true, false, "u0"));
        allResults.put("t-unmatched-1", new ToolResultPatch("t-unmatched-1", true, false, "u1"));
        allResults.put("t-unmatched-2", new ToolResultPatch("t-unmatched-2", true, false, "u2"));

        BlockReducer.PagedWindow botTrimmed = PageWindowReducer.trimPagesFromBottom(all3, slices3, "10:0", false, 2);
        Map<String, ToolResultPatch> prunedBot = BlockReducer.pruneToolResults(all3, botTrimmed.blocks(), allResults, 2);
        check(botTrimmed.droppedFromBottom() == 1 && botTrimmed.blocks().size() == 2,
            "R-44: PageWindowReducer.trimPagesFromBottom evicts bottom page");
        check(prunedBot.containsKey("t-top") && prunedBot.containsKey("t-mid") && !prunedBot.containsKey("t-bot"),
            "R-44: BlockReducer.pruneToolResults removes bottom-evicted t-bot while keeping in-window tools");
        check(!prunedBot.containsKey("t-unmatched-old") && prunedBot.containsKey("t-unmatched-1")
                && prunedBot.containsKey("t-unmatched-2"),
            "R-44: pruneToolResults caps unmatched entries to maxUnmatched=2 and drops oldest stale entry");

        BlockReducer.PagedWindow topTrimmed = PageWindowReducer.trimPagesFromTop(all3, slices3, "10:0", false, 2);
        Map<String, ToolResultPatch> prunedTop = BlockReducer.pruneToolResults(all3, topTrimmed.blocks(), allResults, 2);
        check(topTrimmed.hasMoreOlder() && "20:0".equals(topTrimmed.oldestCursor()) && topTrimmed.blocks().size() == 2,
            "R-44: PageWindowReducer.trimPagesFromTop evicts top page and updates oldestCursor");
        check(!prunedTop.containsKey("t-top") && prunedTop.containsKey("t-mid") && prunedTop.containsKey("t-bot"),
            "R-44: pruneToolResults removes top-evicted t-top while keeping in-window tools");

        // Compact / ResetLive + refreshed initial page drops stale live blocks and stale toolResults
        BlockReducer.Document liveDoc = new BlockReducer.Document(1,
            List.of(tgTop, para("live:1:0", "live:1", "streaming")), allResults);
        BlockReducer.Document afterReset = BlockReducer.applyEvent(liveDoc, new NativeStreamEvent.ResetLive(2));
        check(afterReset.blocks().size() == 1 && "tg-top".equals(afterReset.blocks().get(0).blockId()),
            "R-44: ResetLive strips live:* blocks on schemaEpoch bump");
        NativeSessionPage compactedPage = new NativeSessionPage("s-cmp", "Cmp", "/w", 2,
            List.of(para("cmp-0", "m-cmp", "上下文已压缩")), "0:0", false, 1L, "", Map.of());
        ChatState afterCompact = ChatState.initial(70L, "s-cmp", "Cmp")
            .withInitialPage(new NativeSessionPage("s-cmp", "Cmp", "/w", 1, all3, "0:0", false, 1L, "", allResults))
            .withRefreshedInitialPage(compactedPage);
        check(afterCompact.blocks().size() == 1 && afterCompact.toolResults().isEmpty(),
            "R-44: compact/refresh replacement drops all stale pre-compact toolResults");

        // 4. Partial payload dispatch (ChatAdapterDiffHelper): getChangePayload, dispatchSelectionDiff, isSelectionOnlyPayload
        ParagraphBlock pOld = para("b1", "m1", "before");
        ParagraphBlock pNew = para("b1", "m1", "after");
        ParagraphBlock pOther = para("b2", "m2", "other");
        check(ChatAdapterDiffHelper.DIFF.areItemsTheSame(pOld, pNew)
                && !ChatAdapterDiffHelper.DIFF.areContentsTheSame(pOld, pNew)
                && ChatAdapterDiffHelper.PAYLOAD_UPDATE.equals(ChatAdapterDiffHelper.DIFF.getChangePayload(pOld, pNew)),
            "R-44: ChatAdapterDiffHelper.DIFF returns PAYLOAD_UPDATE for same blockId with changed content");
        check(!ChatAdapterDiffHelper.DIFF.areItemsTheSame(pOld, pOther),
            "R-44: ChatAdapterDiffHelper.DIFF distinguishes distinct blockIds");

        List<UiBlock> curList = List.of(pOld, pOther, para("b3", "m3", "third"));
        Map<String, int[]> prevSel = Map.of("b1", new int[] { 0, 3 }, "b2", new int[] { 1, 2 });
        Map<String, int[]> nextSel = Map.of("b1", new int[] { 0, 3 }, "b2", new int[] { 1, 4 }, "b3", new int[] { 0, 1 });
        List<Integer> notifiedIdx = new ArrayList<>();
        ChatAdapterDiffHelper.dispatchSelectionDiff(curList, prevSel, nextSel, notifiedIdx::add);
        check(notifiedIdx.equals(List.of(1, 2)),
            "R-44: dispatchSelectionDiff notifies only changed/added selection indices [1, 2] (skips unchanged [0])");

        check(ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL)),
            "R-44: [PAYLOAD_SEL] is selection-only");
        check(ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_SEL)),
            "R-44: duplicate [PAYLOAD_SEL, PAYLOAD_SEL] stays selection-only");
        check(!ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_UPDATE)),
            "R-44: mixed [PAYLOAD_SEL, PAYLOAD_UPDATE] returns false (MUST update content!)");
        check(!ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_UPDATE, ChatAdapterDiffHelper.PAYLOAD_SEL)),
            "R-44: mixed [PAYLOAD_UPDATE, PAYLOAD_SEL] returns false");
        check(!ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_THEME)),
            "R-44: mixed [PAYLOAD_SEL, PAYLOAD_THEME] returns false");
        check(!ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_UPDATE))
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of())
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(null)
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(Collections.singletonList(null)),
            "R-44: update-only, empty, null, and [null] payloads are NOT selection-only");
        check(BlockBindContext.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL))
                && !BlockBindContext.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_UPDATE)),
            "R-44: BlockBindContext.isSelectionOnlyPayload matches ChatAdapterDiffHelper on mixed payloads");
    }

    private static ParagraphBlock para(String blockId, String msgId, String role, String text) {
        return new ParagraphBlock(blockId, msgId, role, "body", 0, 0, "", false, text, List.of());
    }
}
