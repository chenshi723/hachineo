package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.chat.core.ChatAdapterDiffHelper;
import ha.chi.neo.ui.chat.core.ChatExpandAnchorHelper;
import ha.chi.neo.ui.chat.core.ChatJumpHighlight;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.model.BlockCodec;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.LiveStatusCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.widgets.PermCardActionsHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Batch 06 展示语义、批操作聚合反馈与多公告逐条确认回归（依赖 android.jar + AppConfig 桩）。
 * 覆盖：#10 删除确认文案、#28 杂项批量移入回收站、#29 多条公告逐条确认、N02 批量允许权限聚合提示。
 */
public final class Batch06UiSemanticsTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    public static void main(String[] args) {
        testDeleteConfirmSemantics();
        testBatchMiscTrashSemantics();
        testNoticeSequentialDismissSemantics();
        testBatchAllowPermOutcomeSemantics();
        testGlobalStreamDispatchForSidebarEvents();
        testNativeAccentUiPatchPayload();
        testAnchoredPageMoveRefreshMode();
        testR107ChatControllerSingleFrameSwitchAndCacheInvalidation();
        testR111AnimationVsBusinessStateContracts();
        testElicitationQuestionSchemaAndPerm422Handling();
        testTailLiveReconciliationScrollAnchor();
        testArea3TopbarManualToggleContract();
        testUiPrefsRemoteSyncGenerationGuard();
        System.out.println("PASS Batch06UiSemanticsTest (" + checks + " assertions)");
    }

    private static void testDeleteConfirmSemantics() {
        String userMsg = NativeWorkspaceSessionOps.deleteConfirmMessage("user");
        String botMsg = NativeWorkspaceSessionOps.deleteConfirmMessage("bot");
        check(userMsg.contains("提问") && userMsg.contains("回复保留") && !userMsg.contains("这一轮对话"),
            "#10 user delete confirm states prompt-only and reply preserved: " + userMsg);
        check(botMsg.contains("回复") && botMsg.contains("工具调用"),
            "#10 bot delete confirm states reply and tool calls deleted: " + botMsg);
        check(NativeWorkspaceSessionOps.computeDeleteDialogWidthPx(1080, 3.0f) == 984,
            "360dp phone delete dialog uses compact 328dp card width instead of fullscreen");
        check(NativeWorkspaceSessionOps.computeDeleteDialogWidthPx(2560, 2.5f) == 1000,
            "tablet delete dialog caps at 400dp card width");
        check(NativeWorkspaceSessionOps.useStackedDeleteActions(true),
            "3-button user delete dialog stacks actions vertically to prevent clipping");
        check(!NativeWorkspaceSessionOps.useStackedDeleteActions(false),
            "2-button assistant delete dialog uses side-by-side row");
    }

    private static void testBatchMiscTrashSemantics() {
        var partialBusy = new NativeDrawerClient.BatchTrashResult(
            true, List.of("B"), List.of("A"), List.of("A"), "");
        check(!NativeDrawerController.shouldLeaveCurrentAfterBatchTrash("A", partialBusy),
            "#28 current running session A stays open when only B is in done");
        check(NativeDrawerController.shouldLeaveCurrentAfterBatchTrash("B", partialBusy),
            "#28 current session B switches to new chat when B is in done");
        String busyToast = NativeDrawerController.formatBatchTrashToast(partialBusy);
        check(busyToast.contains("1") && busyToast.contains("正在生成没删") && !busyToast.contains("杂项已移入回收站"),
            "#28 partial busy toast distinguishes deleted vs busy: " + busyToast);

        var partialGone = new NativeDrawerClient.BatchTrashResult(
            true, List.of("B", "C"), List.of("D"), List.of(), "");
        String goneToast = NativeDrawerController.formatBatchTrashToast(partialGone);
        check(goneToast.contains("2") && goneToast.contains("1") && goneToast.contains("不存在"),
            "#28 partial gone toast distinguishes deleted vs missing: " + goneToast);

        var mixed = new NativeDrawerClient.BatchTrashResult(
            true, List.of("B"), List.of("A", "D"), List.of("A"), "");
        String mixedToast = NativeDrawerController.formatBatchTrashToast(mixed);
        check(mixedToast.contains("正在生成没删") && mixedToast.contains("已不存在"),
            "#28 mixed busy+gone toast distinguishes all three counts: " + mixedToast);

        var allOk = new NativeDrawerClient.BatchTrashResult(true, List.of("A", "B"), List.of(), List.of(), "");
        check("杂项已移入回收站".equals(NativeDrawerController.formatBatchTrashToast(allOk)),
            "#28 all-succeeded toast keeps clean success wording");

        var fail = new NativeDrawerClient.BatchTrashResult(false, List.of(), List.of(), List.of(), "HTTP 500");
        check(!NativeDrawerController.shouldLeaveCurrentAfterBatchTrash("A", fail),
            "#28 failed request never switches away from current session");
        check(NativeDrawerController.formatBatchTrashToast(fail).contains("HTTP 500"),
            "#28 failed request surfaces failure reason");
    }

    private static void testNoticeSequentialDismissSemantics() {
        List<String> two = List.of("n1", "n2");
        List<String> afterFirst = NativeWelcomeHelper.remainingAfterDismissFirst(two);
        check(afterFirst.equals(List.of("n2")),
            "#29 dismissing first of two notices keeps second notice queued");
        List<String> afterSecond = NativeWelcomeHelper.remainingAfterDismissFirst(afterFirst);
        check(afterSecond.isEmpty(),
            "#29 dismissing last remaining notice empties list");
        check(NativeWelcomeHelper.remainingAfterDismissFirst(List.of()).isEmpty(),
            "#29 dismissing empty list returns empty safely");

        String multiHead = NativeWelcomeHelper.formatNoticeHead("2026-12-10", "重要通知", 2);
        check("(1/2) 2026-12-10 · 重要通知".equals(multiHead),
            "#29 multi-notice head displays queue indicator: " + multiHead);
        String singleHead = NativeWelcomeHelper.formatNoticeHead("2026-12-10", "第二条", 1);
        check("2026-12-10 · 第二条".equals(singleHead),
            "#29 single-notice head omits queue indicator: " + singleHead);
    }

    private static void testBatchAllowPermOutcomeSemantics() {
        var rOk = new NativeActionClient.SimpleResult(true, 200, "", "");
        var r409 = new NativeActionClient.SimpleResult(false, 409, "already answered", "");
        var r500 = new NativeActionClient.SimpleResult(false, 500, "gateway timeout", "");

        var mixed = NativeWorkspaceComposerRouter.summarizeBatchAllow(List.of(rOk, r409, r500));
        check(mixed.okCount() == 1 && mixed.alreadyHandledCount() == 1 && mixed.failedCount() == 1
                && "gateway timeout".equals(mixed.firstError()),
            "N02 mixed 1 ok + 1 409 + 1 500 counts accurately and ignores 409 as failure");
        String mixedToast = NativeWorkspaceComposerRouter.formatBatchAllowFailureToast(mixed);
        check(mixedToast.contains("已处理 2 项") && mixedToast.contains("1 项允许失败") && mixedToast.contains("gateway timeout"),
            "N02 mixed failure toast aggregates handled & failed counts: " + mixedToast);

        var okAnd409 = NativeWorkspaceComposerRouter.summarizeBatchAllow(List.of(rOk, r409));
        check(okAnd409.failedCount() == 0
                && NativeWorkspaceComposerRouter.formatBatchAllowFailureToast(okAnd409).isEmpty(),
            "N02 ok + 409 yields no error toast");

        var allFail = NativeWorkspaceComposerRouter.summarizeBatchAllow(List.of(r500, new NativeActionClient.SimpleResult(false, 0, "network down", "")));
        String allFailToast = NativeWorkspaceComposerRouter.formatBatchAllowFailureToast(allFail);
        check(allFail.failedCount() == 2 && allFailToast.contains("批量允许失败（2 项）") && allFailToast.contains("gateway timeout"),
            "N02 all-failed batch reports failed count and first error: " + allFailToast);
    }

    private static void testGlobalStreamDispatchForSidebarEvents() {
        check(NativeChatStreamHelper.needsGlobalDispatch(new NativeStreamEvent.SessionCreated("s1", "r1", "/ws")),
            "SessionCreated must dispatch globally so sidebar refreshes");
        check(NativeChatStreamHelper.needsGlobalDispatch(new NativeStreamEvent.SessionGone("s1")),
            "SessionGone must dispatch globally so permModeTracker and sidebar refresh");
        check(NativeChatStreamHelper.needsGlobalDispatch(new NativeStreamEvent.RunLifecycle("run_start", "s1", "r1", false)),
            "RunLifecycle(run_start) dispatches globally");
        check(NativeChatStreamHelper.needsGlobalDispatch(new NativeStreamEvent.RunLifecycle("run_end", "s1", "r1", false)),
            "RunLifecycle(run_end) dispatches globally");
        check(NativeChatStreamHelper.needsGlobalDispatch(new NativeStreamEvent.Sync(1)),
            "Sync dispatches globally to end SSE replay window");
        check(!NativeChatStreamHelper.needsGlobalDispatch(new NativeStreamEvent.PatchBlocks("s1", "r1", "m1", 1, 0, 0, List.of())),
            "PatchBlocks remains view-local without global dispatch");
    }

    private static void testNativeAccentUiPatchPayload() {
        Map<String, Object> resetPatch = NativeUiSyncHelper.buildAccentUiPatch("");
        check(resetPatch.containsKey("accent") && resetPatch.get("accent") == null
                && "{\"accent\":null}".equals(JsonWriter.stringify(resetPatch)),
            "accent reset builds explicit {\"accent\":null} patch to delete accent in /api/ui");
        Map<String, Object> colorPatch = NativeUiSyncHelper.buildAccentUiPatch("#D23A2F");
        check("{\"accent\":\"#d23a2f\"}".equals(JsonWriter.stringify(colorPatch)),
            "valid uppercase accent builds normalized lowercase /api/ui patch");
        Map<String, Object> invalidPatch = NativeUiSyncHelper.buildAccentUiPatch("not-a-color");
        check("{\"accent\":null}".equals(JsonWriter.stringify(invalidPatch)),
            "malformed accent falls back to null delete patch");
    }

    private static void testAnchoredPageMoveRefreshMode() {
        NativeSessionPage anchoredPage = BlockCodec.decodeSessionPage(
            "{\"id\":\"s-anc\",\"title\":\"Anc\",\"cwd\":\"/ws/projA\",\"schemaEpoch\":1,"
            + "\"cursor\":\"100:0\",\"hasMore\":true,\"nextCursor\":\"200:0\",\"hasMoreNewer\":true,\"anchored\":true,"
            + "\"size\":500,\"busBoot\":\"b1\",\"busSeq\":1,"
            + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b-1\",\"msgId\":\"m-1\",\"role\":\"user\",\"variant\":\"body\",\"text\":\"锚点\"}]}"
        );
        ChatState anchored = ChatState.initial(10L, "s-anc", "Anc").withInitialPage(anchoredPage);
        check(NativeChatController.chooseMoveRefreshMode(anchored, "s-anc")
                == NativeChatController.MoveRefreshMode.CWD_ONLY_KEEP_ANCHOR,
            "R-106: anchored page (hasMoreNewer==true) updates cwd only without jumping viewport");

        ChatState loading = ChatState.initial(11L, "s-anc", "Anc");
        check(NativeChatController.chooseMoveRefreshMode(loading, "s-anc")
                == NativeChatController.MoveRefreshMode.CWD_ONLY_KEEP_ANCHOR,
            "R-106: loadingInitial page keeps CWD_ONLY_KEEP_ANCHOR");

        NativeSessionPage tailPage = BlockCodec.decodeSessionPage(
            "{\"id\":\"s-tail\",\"title\":\"Tail\",\"cwd\":\"/ws/projA\",\"schemaEpoch\":1,"
            + "\"cursor\":\"0:0\",\"hasMore\":false,\"nextCursor\":\"\",\"hasMoreNewer\":false,\"anchored\":false,"
            + "\"size\":100,\"busBoot\":\"b1\",\"busSeq\":2,"
            + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b-2\",\"msgId\":\"m-2\",\"role\":\"user\",\"variant\":\"body\",\"text\":\"最新\"}]}"
        );
        ChatState tail = ChatState.initial(12L, "s-tail", "Tail").withInitialPage(tailPage);
        check(NativeChatController.chooseMoveRefreshMode(tail, "s-tail")
                == NativeChatController.MoveRefreshMode.SILENT_FULL_PAGE,
            "R-106: tail page (!hasMoreNewer && !loadingInitial) uses SILENT_FULL_PAGE");
        check(NativeChatController.chooseMoveRefreshMode(tail, "s-other")
                == NativeChatController.MoveRefreshMode.IGNORE,
            "R-106: background sid returns IGNORE for active refresh mode");
    }

    private static void testR107ChatControllerSingleFrameSwitchAndCacheInvalidation() {
        ChatState stB = ChatState.initial(7L, "B", "B").withInitialPage(new NativeSessionPage(
            "B", "B", "/ws", 1,
            List.of(new ParagraphBlock("b1", "m1", "assistant", "body", 0, 0, "", false, "hi B", List.of())),
            "0:0", false, 0L, "", Map.of()));
        ChatState stA = ChatState.initial(7L, "A", "A").withInitialPage(new NativeSessionPage(
            "A", "A", "/ws", 1,
            List.of(new ParagraphBlock("a1", "m0", "assistant", "body", 0, 0, "", false, "hi A", List.of())),
            "0:0", false, 0L, "", Map.of()));

        // 1. Existing switch A->B with needsRefresh=true & needsAgents=true suppresses duplicate fetchAgents
        var pSwitch = NativeChatController.planBatchPostActions(false, 7L, 7L, stB, "A", "B", true, true);
        check(pSwitch.existingSwitch() && !pSwitch.blankAdopt() && pSwitch.refreshInitialPage() && !pSwitch.fetchAgents(),
            "R-107: existing switch A->B triggers existingSwitch + refreshInitialPage without duplicate fetchAgents");

        // 2. Blank adopt ""->B with needsAgents=true runs blankAdopt + fetchAgents once
        var pAdopt = NativeChatController.planBatchPostActions(false, 7L, 7L, stB, "", "B", false, true);
        check(!pAdopt.existingSwitch() && pAdopt.blankAdopt() && !pAdopt.refreshInitialPage() && pAdopt.fetchAgents(),
            "R-107: blank adopt ''->B triggers blankAdopt and fetchAgents cleanly");

        // 3. Round-trip A->B->A delivers ("", null): zero switch, zero adopt
        var pRound = NativeChatController.planBatchPostActions(false, 7L, 7L, stA, "", null, false, false);
        check(!pRound.existingSwitch() && !pRound.blankAdopt() && !pRound.refreshInitialPage() && !pRound.fetchAgents(),
            "R-107: A->B->A net no-op triggers neither switch nor adopt");
        var pSame = NativeChatController.planBatchPostActions(false, 7L, 7L, stA, "A", "A", false, false);
        check(!pSame.existingSwitch() && !pSame.blankAdopt(),
            "R-107: equal from/to sid never triggers switch or adopt");

        // 4. Stale viewGen or destroyed suppresses all post-commit actions
        var pStale = NativeChatController.planBatchPostActions(false, 6L, 7L, stB, "A", "B", true, true);
        check(!pStale.existingSwitch() && !pStale.blankAdopt() && !pStale.refreshInitialPage() && !pStale.fetchAgents(),
            "R-107: stale viewGen suppresses all post-commit actions");
        var pDead = NativeChatController.planBatchPostActions(true, 7L, 7L, stB, "A", "B", true, true);
        check(!pDead.existingSwitch() && !pDead.blankAdopt() && !pDead.refreshInitialPage() && !pDead.fetchAgents(),
            "R-107: destroyed controller suppresses all post-commit actions");

        // 5. Real NativeChatController instance: single-frame switch invalidates BOTH A & B caches and blocks mixed-view cache writeback
        try {
            var unsafeF = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            unsafeF.setAccessible(true);
            Object unsafe = unsafeF.get(null);
            var alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
            NativeChatController ctrl = (NativeChatController) alloc.invoke(unsafe, NativeChatController.class);
            Store<ChatState> store = new Store<>(stA);
            SessionPageCache cache = new SessionPageCache();
            SessionAuxCache aux = new SessionAuxCache();
            ChatLivenessTracker liveness = new ChatLivenessTracker();
            cache.put("A", new NativeSessionPage("A", "A", "/ws", 1, stA.blocks(), "0:0", false, 0L, "", Map.of()));
            cache.put("B", new NativeSessionPage("B", "B", "/ws", 1, stB.blocks(), "0:0", false, 0L, "", Map.of()));
            cache.put("C", new NativeSessionPage("C", "C", "/ws", 1, stA.blocks(), "0:0", false, 0L, "", Map.of()));

            int[] ioSubmits = { 0 };
            java.util.concurrent.ExecutorService recordingIo = new java.util.concurrent.AbstractExecutorService() {
                @Override public void shutdown() {}
                @Override public List<Runnable> shutdownNow() { return List.of(); }
                @Override public boolean isShutdown() { return false; }
                @Override public boolean isTerminated() { return false; }
                @Override public boolean awaitTermination(long t, java.util.concurrent.TimeUnit u) { return true; }
                @Override public void execute(Runnable command) { ioSubmits[0]++; }
            };
            NativeChatStreamHelper streamHelper = new NativeChatStreamHelper(
                null, null, recordingIo, store, aux, cache, liveness, null,
                new NativeChatStreamHelper.Host() {
                    @Override public long viewGenCounter() { return 7L; }
                    @Override public boolean isDestroyed() { return false; }
                    @Override public ha.chi.neo.ui.theme.NativeTheme theme() { return null; }
                    @Override public NativeChatController.GlobalListener globalListener() { return null; }
                    @Override public void notifyLivenessChanged() {}
                    @Override public void refreshCurrentSilent(long g, String s) {}
                }, 120, 30);

            setField(ctrl, "store", store);
            setField(ctrl, "pageCache", cache);
            setField(ctrl, "aux", aux);
            setField(ctrl, "liveness", liveness);
            setField(ctrl, "streamHelper", streamHelper);
            setField(ctrl, "viewGenCounter", 7L);
            setField(ctrl, "switchedMixedViewGen", -1L);
            setField(ctrl, "destroyed", false);

            List<String> events = new ArrayList<>();
            ctrl.setGlobalListener(new NativeChatController.GlobalListener() {
                @Override public void onGlobalStreamEvent(NativeStreamEvent ev) {}
                @Override public void onSessionAdopted(String sid) { events.add("adopt:" + sid); }
                @Override public void onSessionSwitched(String from, String to) { events.add("switch:" + from + "->" + to); }
                @Override public void onAgentsUpdated() {}
                @Override public void onBookmarksUpdated() {}
                @Override public void onJumpLanded(int blockIndex, String toastMsg) {}
            });

            // Wire real ChatFrameBatcher directly to ctrl::onBatchApplied
            Runnable[] pending = { null };
            ChatFrameBatcher.FrameScheduler syncSched = new ChatFrameBatcher.FrameScheduler() {
                @Override public void schedule(Runnable frameTask) { pending[0] = frameTask; }
                @Override public void cancel() { pending[0] = null; }
            };
            ChatFrameBatcher batcher = new ChatFrameBatcher(store, syncSched, ctrl::onBatchApplied);
            batcher.reset(7L);

            // Round-trip A -> B -> A first: zero switch/adopt, caches A/B/C stay intact, zero IO
            batcher.enqueue(7L, new NativeStreamEvent.SessionSwitched("r0", "A", "B"));
            batcher.enqueue(7L, new NativeStreamEvent.SessionSwitched("r0", "B", "A"));
            pending[0].run();
            check(events.isEmpty() && ioSubmits[0] == 0
                    && cache.get("A") != null && cache.get("B") != null && cache.get("C") != null,
                "R-107: real controller + batcher A->B->A performs zero claim/switch/IO and keeps caches untouched");

            // Real switch A -> B (+ run_end setting needsAgents=true): invalidates BOTH A & B, preserves C,
            // fires 1 switch, and submits exactly 2 aux IO fetches (agents + bookmarks, NOT duplicate agents!)
            batcher.enqueue(7L, new NativeStreamEvent.SessionSwitched("r1", "A", "B"));
            batcher.enqueue(7L, new NativeStreamEvent.RunLifecycle("run_end", "B", "r1", false));
            pending[0].run();
            check(events.equals(List.of("switch:A->B")) && ioSubmits[0] == 2
                    && cache.get("A") == null && cache.get("B") == null && cache.get("C") != null,
                "R-107: real controller switch A->B invalidates both A & B caches, preserves C, delivers 1 switch with 0 duplicate agent refresh");

            // Mixed-view saveCurrentToCache must NOT poison cache for B
            ctrl.saveCurrentToCache();
            check(cache.get("B") == null,
                "R-107: saveCurrentToCache skips mixed switchedMixedViewGen to prevent poisoning B cache");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("R-107 controller integration check failed: " + e, e);
        }
    }

    private static void testR111AnimationVsBusinessStateContracts() {
        // 1. All 8 (D, R, T) combinations verify the 3 distinct predicates are NOT collapsed into one isLive
        boolean[] bools = { false, true };
        for (boolean d : bools) {
            for (boolean r : bools) {
                for (boolean t : bools) {
                    boolean expandLive = NativeChatLayoutHelper.isExpandOrPaginationLive(d, r, t);
                    boolean followTail = NativeChatLayoutHelper.shouldFollowTailOnListCommit(d, r);
                    boolean footerLive = ChatLivenessSync.isFooterLivenessActive(d, t);
                    check(expandLive == (d || r || t),
                        "R-111 expand/pagination predicate D=" + d + " R=" + r + " T=" + t);
                    check(followTail == (d || r),
                        "R-111 tail-follow predicate D=" + d + " R=" + r + " T=" + t);
                    check(footerLive == (d || t),
                        "R-111 footer-liveness predicate D=" + d + " R=" + r + " T=" + t);
                }
            }
        }
        // Key boundary counterexamples:
        // (D=0, R=1, T=0): post-run_end visual reveal catches up tail, keeps expand hold, MUST NOT fabricate footer live
        check(NativeChatLayoutHelper.isExpandOrPaginationLive(false, true, false)
                && NativeChatLayoutHelper.shouldFollowTailOnListCommit(false, true)
                && !ChatLivenessSync.isFooterLivenessActive(false, false),
            "R-111: visual reveal catch-up (D=0,R=1,T=0) follows tail & holds expand, never fabricates footer run");
        // (D=0, R=0, T=1): run started before first text block -> expand hold & footer live, no list-commit tail scroll yet
        check(NativeChatLayoutHelper.isExpandOrPaginationLive(false, false, true)
                && !NativeChatLayoutHelper.shouldFollowTailOnListCommit(false, false)
                && ChatLivenessSync.isFooterLivenessActive(false, true),
            "R-111: pre-text run_start (D=0,R=0,T=1) arms expand hint & footer liveness independently of tail commit");

        // 2. Expand anchoring & manual unstick (展开定位 / 手动离尾)
        ChatExpandAnchorHelper.ToggleAnchorState anchor = new ChatExpandAnchorHelper.ToggleAnchorState();
        anchor.prepare("tg-1", true, 120, true, NativeChatLayoutHelper.isExpandOrPaginationLive(false, false, true));
        check(anchor.hasPending() && anchor.isUserExpandHold() && anchor.pendingTopOffset() == 120,
            "R-111 expand anchor: captures offset and holds user expand during pre-text run");
        check(ChatExpandAnchorHelper.decideToggleCommit(10, false, false, false, anchor.hasPending())
                == ChatExpandAnchorHelper.ExpandCommitAction.ANCHOR_TOGGLE,
            "R-111 expand anchor: toggle commit takes priority over tail follow");
        check(ChatExpandAnchorHelper.shouldKeepUserExpandHold(anchor.isUserExpandHold(), false,
                NativeChatLayoutHelper.isExpandOrPaginationLive(false, true, false), false),
            "R-111 expand anchor: post-run_end reveal tail keeps user expand hold");
        check(!ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(true, -20, true)
                && !ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(true, 20, false)
                && ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(true, 20, true),
            "R-111 expand anchor: only downward scroll near tight bottom releases expand hold");

        // Manual unstick: stickToBottom=false MUST NOT auto-scroll even when D||R or footer liveness is active
        check(ChatPaginationController.decidePrependCommit(
                20, false, false, false, true, false, false,
                NativeChatLayoutHelper.shouldFollowTailOnListCommit(true, true), false)
                == ChatPaginationController.PrependDecision.NONE,
            "R-111 manual unstick: stickToBottom=false yields NONE during live streaming + reveal");
        check(!ChatLivenessSync.shouldScrollForLivenessChange(false, true, false, true, false),
            "R-111 manual unstick: footer liveness transition does not force scroll when user scrolled away");
        check(ChatPaginationController.decidePrependCommit(
                20, false, false, false, true, false, true,
                NativeChatLayoutHelper.shouldFollowTailOnListCommit(false, true), false)
                == ChatPaginationController.PrependDecision.SCROLL_BOTTOM,
            "R-111 tail follow: stickToBottom=true follows tail during post-run_end reveal (D=0,R=1)");

        // 3. ChatJumpHighlight detach/recycle protection, cancel, wait budget & zero business mutation (脱离复用 / 取消)
        ChatLivenessTracker tracker = new ChatLivenessTracker();
        tracker.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_start", "s1", "r1", false));
        ChatJumpHighlight.HighlightSession waitSess = new ChatJumpHighlight.HighlightSession();
        for (int i = 1; i <= ChatJumpHighlight.MAX_WAIT_ATTEMPTS; i++) {
            check(waitSess.shouldRetryBlockWait(5, 2, false), "R-111 jump highlight retries up to attempt " + i);
        }
        check(!waitSess.shouldRetryBlockWait(5, 2, false),
            "R-111 jump highlight stops retrying after MAX_WAIT_ATTEMPTS");
        check(!waitSess.shouldRetryBlockWait(5, 2, true),
            "R-111 jump highlight never retries when destroyed");

        // Normal end restores exact savedForeground once and is idempotent on subsequent cancel
        Object rowA = new Object(), rowB = new Object();
        Object origFgA = new Object(), overlayA = new Object(), recycledFg = new Object();
        ChatJumpHighlight.HighlightSession sNormal = new ChatJumpHighlight.HighlightSession();
        check(sNormal.beginHighlight(rowA, origFgA, overlayA) && sNormal.isHighlighting() && sNormal.canApplyFrameAlpha(),
            "R-111 jump highlight begins cleanly");
        check(sNormal.matchesDetachedTarget(rowA) && !sNormal.matchesDetachedTarget(rowB),
            "R-111 jump highlight detach only matches its own target view");
        ChatJumpHighlight.RestoreDecision endDec = sNormal.clear(overlayA);
        check(endDec.clearedNow() && endDec.shouldRestoreForeground() && endDec.restoredForeground() == origFgA
                && !sNormal.canApplyFrameAlpha() && sNormal.isCleared(),
            "R-111 jump highlight normal end restores original foreground");
        ChatJumpHighlight.RestoreDecision dupEnd = sNormal.clear(overlayA);
        check(!dupEnd.clearedNow() && !dupEnd.shouldRestoreForeground(),
            "R-111 jump highlight repeat clear is idempotent");
        check(tracker.isLive(),
            "R-111: highlight animation completion/cleanup never mutates business liveness tracker");

        // Detach/recycle where target view already received a new foreground MUST NOT overwrite recycled foreground
        ChatJumpHighlight.HighlightSession sRecycled = new ChatJumpHighlight.HighlightSession();
        check(sRecycled.beginHighlight(rowA, origFgA, overlayA), "R-111 recycle session started");
        ChatJumpHighlight.RestoreDecision recDec = sRecycled.clear(recycledFg);
        check(recDec.clearedNow() && !recDec.shouldRestoreForeground() && recDec.restoredForeground() == null,
            "R-111 detach/recycle: mismatched foreground on recycled row is NOT overwritten by stale highlight");

        // Cancelled before beginHighlight blocks late beginHighlight and frame alpha
        ChatJumpHighlight.HighlightSession sCancelled = new ChatJumpHighlight.HighlightSession();
        ChatJumpHighlight.RestoreDecision preCancel = sCancelled.clear(null);
        check(preCancel.clearedNow() && !preCancel.shouldRestoreForeground()
                && !sCancelled.beginHighlight(rowA, origFgA, overlayA)
                && !sCancelled.canApplyFrameAlpha()
                && !sCancelled.shouldRetryBlockWait(5, 2, false),
            "R-111 cancel: cancelling before highlight attaches prevents late overlay & retries");

        // 4. Layout-owned msgActs mask & external image position filter
        int uMask = NativeChatLayoutHelper.parseMsgActsMask(
            "{\"user\":[\"copy\",\"resend\",\"del\"],\"bot\":[\"share\",\"mark\"]}", true);
        int bMask = NativeChatLayoutHelper.parseMsgActsMask(
            "{\"user\":[\"copy\",\"resend\",\"del\"],\"bot\":[\"share\",\"mark\"]}", false);
        check(uMask == (BlockHostCallbacks.HIDE_COPY | BlockHostCallbacks.HIDE_RESEND | BlockHostCallbacks.HIDE_DEL)
                && bMask == (BlockHostCallbacks.HIDE_SHARE | BlockHostCallbacks.HIDE_MARK),
            "R-111 layout helper parses user/bot msgActs hide masks");
        check(NativeChatLayoutHelper.parseMsgActsMask("{broken", true) == 0
                && NativeChatLayoutHelper.parseMsgActsMask(null, false) == 0,
            "R-111 layout helper safely returns 0 on malformed/null msgActs");

        List<UiBlock> imgBlocks = List.of(
            new ImageBlock("i0", "m1", "assistant", "/local/a.png", "https://ex/a.png", "a", 10, 10, false),
            new ImageBlock("i1", "m1", "assistant", "", "https://ex/b.png", "b", 10, 10, false),
            new ParagraphBlock("p2", "m1", "assistant", "body", 0, 0, "", false, "txt", List.of()),
            new ImageBlock("i3", "m1", "assistant", "", "https://ex/c.png", "c", 10, 10, false),
            new ImageBlock("i4", "m1", "assistant", "", "", "empty", 10, 10, false)
        );
        check(List.of(1, 3).equals(NativeChatLayoutHelper.findExternalImagePositions(imgBlocks, null))
                && List.of(3).equals(NativeChatLayoutHelper.findExternalImagePositions(imgBlocks, "https://ex/c.png"))
                && NativeChatLayoutHelper.findExternalImagePositions(imgBlocks, "https://ex/missing.png").isEmpty(),
            "R-111 layout helper filters only remote ImageBlocks without local path");
    }

    private static void testElicitationQuestionSchemaAndPerm422Handling() {
        String statusJson = "{\"running\":true,\"runs\":[{\"id\":\"r1\",\"sessionId\":\"s1\",\"perms\":[{"
            + "\"id\":\"p1\",\"tool\":\"ask_question\",\"input\":{\"questions\":["
            + "{\"question\":\"Target env\",\"description\":\"Select cluster\",\"required\":true,\"default\":\"staging\",\"options\":[{\"label\":\"staging\"},{\"label\":\"prod\"}]},"
            + "{\"question\":\"Max retries\",\"required\":true,\"default\":3,\"options\":[]},"
            + "{\"question\":\"Dry run\",\"default\":true,\"options\":[{\"label\":\"Yes\"},{\"label\":\"No\"}]},"
            + "{\"question\":\"Tags\",\"multiSelect\":true,\"default\":[\"a\",\"b\"],\"options\":[{\"label\":\"a\"},{\"label\":\"b\"}]}"
            + "]}}]}]}";
        LiveStatusModels.LiveSnapshot snap = LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse(statusJson)));
        LiveStatusModels.PendingPermInfo perm = snap.runs().get(0).perms().get(0);
        check(perm.questions().size() == 4, "decoded 4 elicitation questions");
        LiveStatusModels.PermQuestion q0 = perm.questions().get(0);
        LiveStatusModels.PermQuestion q1 = perm.questions().get(1);
        LiveStatusModels.PermQuestion q2 = perm.questions().get(2);
        LiveStatusModels.PermQuestion q3 = perm.questions().get(3);
        check("Select cluster".equals(q0.description()) && q0.required() && q0.hasDefault() && "staging".equals(q0.defaultValue()),
            "PermQuestion decodes description, required, and string default");
        check(q1.required() && q1.hasDefault() && "3".equals(q1.defaultValue()),
            "PermQuestion formats integer default cleanly without trailing .0");
        check(!q2.required() && q2.hasDefault() && "true".equals(q2.defaultValue()),
            "PermQuestion decodes boolean default");
        check(q3.multiSelect() && q3.hasDefault() && "a, b".equals(q3.defaultValue()),
            "PermQuestion joins array default cleanly");

        check(PermCardActionsHelper.canSubmitAskAnswersPayload(perm, Map.of()),
            "elicitation form where all required questions carry defaults allows empty submit");
        LiveStatusModels.PendingPermInfo missingReq = new LiveStatusModels.PendingPermInfo(
            "p2", "r1", "ask_question", "ask_question", "", "", "", "", List.of(), false, "", "", true, false,
            List.of(new LiveStatusModels.PermQuestion("Env", List.of(), false, "", true, "", false)));
        check(!PermCardActionsHelper.canSubmitAskAnswersPayload(missingReq, Map.of()),
            "elicitation form with required field lacking default blocks empty submit");
        LiveStatusModels.PendingPermInfo plainAsk = new LiveStatusModels.PendingPermInfo(
            "p3", "r1", "ask_question", "ask_question", "", "", "", "", List.of(), false, "", "", true, false,
            List.of(new LiveStatusModels.PermQuestion("Pick one", List.of(), false)));
        check(!PermCardActionsHelper.canSubmitAskAnswersPayload(plainAsk, Map.of()),
            "classic ask_question without defaults still blocks empty submit");

        NativeActionClient.SimpleResult err422 = new NativeActionClient.SimpleResult(
            false, 422, "Please fill in the required fields first: Target env", "{\"error\":\"invalid_answers\"}");
        check("Please fill in the required fields first: Target env".equals(NativeWorkspaceActions.formatPermAnswerError(err422)),
            "HTTP 422 surfaces backend validation message directly without redundant prefix");
        NativeActionClient.SimpleResult err500 = new NativeActionClient.SimpleResult(false, 500, "boom", "{}");
        check(NativeWorkspaceActions.formatPermAnswerError(err500).contains("boom"),
            "HTTP 500 still formats error message");
    }

    private static void testTailLiveReconciliationScrollAnchor() {
        ParagraphBlock p0 = new ParagraphBlock("u:0:p0", "u:0", "user", "p", 0, 0, "", false, "hi", List.of());
        ParagraphBlock p1 = new ParagraphBlock("a:1:p0", "a:1", "assistant", "p", 0, 0, "", false, "prev reply", List.of());
        ParagraphBlock liveU = new ParagraphBlock("live:r2:u", "live:r2:u", "user", "p", 0, 0, "", false, "next", List.of());
        ParagraphBlock liveA0 = new ParagraphBlock("live:r2:a0", "live:r2:a", "assistant", "p", 0, 0, "", false, "part 1", List.of());
        ParagraphBlock liveA1 = new ParagraphBlock("live:r2:a1", "live:r2:a", "assistant", "p", 0, 0, "", false, "part 2", List.of());
        ParagraphBlock persU = new ParagraphBlock("u:2:p0", "u:2", "user", "p", 0, 0, "", false, "next", List.of());
        ParagraphBlock persA0 = new ParagraphBlock("a:3:p0", "a:3", "assistant", "p", 0, 0, "", false, "part 1", List.of());
        ParagraphBlock persA1 = new ParagraphBlock("a:3:p1", "a:3", "assistant", "p", 0, 0, "", false, "part 2", List.of());

        List<UiBlock> prev = List.of(p0, p1, liveU, liveA0, liveA1);
        List<UiBlock> next = List.of(p0, p1, persU, persA0, persA1);
        ChatAdapterDiffHelper.TailLiveReplace repl = ChatAdapterDiffHelper.detectTailLiveReplace(prev, next);
        check(repl != null && repl.prevLiveStart() == 2 && repl.nextStart() == 2 && repl.nextSize() == 5,
            "detectTailLiveReplace locates trailing live suffix and persisted replacement start");
        check(repl.mapPosition(1) == -1, "reading older persisted block before live suffix is not remapped");
        check(repl.mapPosition(3) == 3 && repl.mapPosition(4) == 4,
            "reading mid/end of latest live reply maps to corresponding persisted block instead of jumping to previous reply");

        check(ChatAdapterDiffHelper.detectTailLiveReplace(next, next) == null,
            "persisted -> persisted diff does not trigger TailLiveReplace");
        check(ChatAdapterDiffHelper.detectTailLiveReplace(prev, prev) == null,
            "live -> live diff does not trigger TailLiveReplace");
        check(NativeChatLayoutHelper.shouldFollowTailOnListCommit(false, false, true),
            "tailLiveReplaced allows stickToBottom recovery even after liveStreaming turns false");
        check(!NativeChatLayoutHelper.shouldFollowTailOnListCommit(false, false, false),
            "non-streaming non-replaced commit stays false");
    }

    private static void testArea3TopbarManualToggleContract() {
        check(!ChatTopbarMenu.shouldStartExpanded(),
            "Area 3: topbar menu defaults to collapsed (⋯) on app start and new session");
        check(!ChatTopbarMenu.shouldAutoCollapseOnInteraction(),
            "Area 3: expanded topbar stays open on outside taps / tool clicks until user manually collapses or switches session");
    }

    private static final class FakePrefsContext extends android.content.ContextWrapper {
        android.content.SharedPreferences prefs;
        FakePrefsContext() { super(null); }
        @Override public android.content.Context getApplicationContext() { return this; }
        @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    private static void testUiPrefsRemoteSyncGenerationGuard() {
        Map<String, String> backing = new java.util.LinkedHashMap<>();
        android.content.SharedPreferences.Editor ed = (android.content.SharedPreferences.Editor) java.lang.reflect.Proxy.newProxyInstance(
            Batch06UiSemanticsTest.class.getClassLoader(),
            new Class<?>[] { android.content.SharedPreferences.Editor.class },
            (p, m, a) -> {
                switch (m.getName()) {
                    case "putString" -> { backing.put((String) a[0], (String) a[1]); return p; }
                    case "remove" -> { backing.remove(a[0]); return p; }
                    case "commit" -> { return true; }
                    case "apply" -> { return null; }
                    default -> { return p; }
                }
            });
        android.content.SharedPreferences sp = (android.content.SharedPreferences) java.lang.reflect.Proxy.newProxyInstance(
            Batch06UiSemanticsTest.class.getClassLoader(),
            new Class<?>[] { android.content.SharedPreferences.class },
            (p, m, a) -> switch (m.getName()) {
                case "getString" -> backing.getOrDefault(a[0], (String) a[1]);
                case "edit" -> ed;
                case "getAll" -> backing;
                default -> null;
            });
        FakePrefsContext fakeCtx;
        try {
            var uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object unsafe = uf.get(null);
            fakeCtx = (FakePrefsContext) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, FakePrefsContext.class);
            fakeCtx.prefs = sp;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("allocate FakePrefsContext failed", e);
        }

        long gen0 = ha.chi.neo.ui.theme.UiPrefsStore.uiEditGeneration();
        boolean appliedSame = ha.chi.neo.ui.theme.UiPrefsStore.applyRemoteUiJsonIfUnchanged(
            fakeCtx, "{\"theme\":\"midnight\"}", gen0);
        check(appliedSame && "{\"theme\":\"midnight\"}".equals(backing.get("cc.ui")),
            "UiPrefsStore applies remote cc.ui when local generation is unchanged");

        long genBeforeFetch = ha.chi.neo.ui.theme.UiPrefsStore.uiEditGeneration();
        ha.chi.neo.ui.theme.UiPrefsStore.putString(fakeCtx, "cc.ui", "{\"theme\":\"paper\"}");
        long genAfterLocal = ha.chi.neo.ui.theme.UiPrefsStore.uiEditGeneration();
        check(genAfterLocal > genBeforeFetch, "local cc.ui edit increments uiEditGeneration");

        boolean appliedStale = ha.chi.neo.ui.theme.UiPrefsStore.applyRemoteUiJsonIfUnchanged(
            fakeCtx, "{\"theme\":\"midnight\"}", genBeforeFetch);
        check(!appliedStale && "{\"theme\":\"paper\"}".equals(backing.get("cc.ui")),
            "UiPrefsStore rejects stale remote cc.ui after local edit bumped generation");
    }

    private static void setField(Object target, String name, Object val) throws ReflectiveOperationException {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }
}
