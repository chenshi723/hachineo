package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.chat.core.ChatLiveFooterHelper;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.widgets.LivenessDotsView;
import ha.chi.neo.ui.widgets.PermCardStateHelper;

import java.util.List;
import java.util.Map;

/**
 * 纯 JVM ChatLivenessTracker 阶段映射与流式生命周期回归单测（Tier-2 随 sh scripts/java-tests.sh 执行）。
 */
public final class ChatLivenessTrackerTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ChatState stateWith(boolean liveStreaming, boolean compacting, List<UiBlock> blocks) {
        return ChatState.initial(1L, "s1", "Test")
            .withDocument(new BlockReducer.Document(1, blocks, Map.of()), liveStreaming)
            .withContextUsage(new ContextUsageState(10_000, 100_000, 80_000, compacting));
    }

    public static void main(String[] args) {
        testToFooterPhaseMapping();
        testTrackerLifecycleEvents();
        testRtA06RunEndAndAcpSwitch();
        testR2A01AndR2A08LivenessFixes();
        testStreamingSilenceAndConfigPermCards();

        System.out.println("PASS ChatLivenessTrackerTest (" + passed + " assertions)");
    }

    private static void testToFooterPhaseMapping() {
        ParagraphBlock user = new ParagraphBlock("u1:0", "u1", "user", "body", 0, 0, "", false, "hello", List.of());
        MsgHeaderBlock head = new MsgHeaderBlock("a1:head", "a1", "assistant", "Claude", "", true);
        MsgFooterBlock foot = new MsgFooterBlock("a1:foot", "a1", "assistant", "", "", true);
        DividerBlock div = new DividerBlock("a1:div", "a1", "assistant");
        ParagraphBlock reply = new ParagraphBlock("a1:0", "a1", "assistant", "body", 0, 0, "", false, "world", List.of());

        // 1. IDLE when neither TurnPhase nor ChatState is live
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.IDLE, null)
                == ChatLiveFooterHelper.Phase.IDLE,
            "IDLE + null -> Phase.IDLE");
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.IDLE,
                stateWith(false, false, List.of(user, reply)))
                == ChatLiveFooterHelper.Phase.IDLE,
            "IDLE + non-live ChatState -> Phase.IDLE");

        // 2. WAITING when live without assistant content blocks
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.WAITING_DOTS, null)
                == ChatLiveFooterHelper.Phase.WAITING,
            "WAITING_DOTS + null -> Phase.WAITING");
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.WAITING_DOTS,
                stateWith(true, false, List.of(user, head, foot, div)))
                == ChatLiveFooterHelper.Phase.WAITING,
            "WAITING_DOTS + user/header/footer/divider only -> Phase.WAITING");

        // 3. THINKING when latest active tool entry is think / thinking and running
        ToolEntry runningThink = new ToolEntry("t1", "think", "Thinking", "思考中", "", "", "running");
        ToolGroupBlock tgThink = new ToolGroupBlock("a1:tg1", "a1", "assistant", "思考", "1", "running", false,
            List.of(runningThink));
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
                stateWith(true, false, List.of(user, tgThink)))
                == ChatLiveFooterHelper.Phase.THINKING,
            "running kind=think -> Phase.THINKING");

        ToolEntry runningThinking = new ToolEntry("t2", "thinking", "Thinking", "深度思考", "", "", "running");
        ToolGroupBlock tgThinking = new ToolGroupBlock("a1:tg2", "a1", "assistant", "思考", "1", "running", false,
            List.of(runningThinking));
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
                stateWith(true, false, List.of(user, tgThinking)))
                == ChatLiveFooterHelper.Phase.THINKING,
            "running kind=thinking -> Phase.THINKING");

        // 4. TOOLING when latest active tool entry is non-think running tool, or group status == running
        ToolEntry runningShell = new ToolEntry("t3", "shell", "Bash", "ls", "", "", "running");
        ToolGroupBlock tgShell = new ToolGroupBlock("a1:tg3", "a1", "assistant", "工具", "1", "running", false,
            List.of(runningThink.withResult(true, false, "done"), runningShell));
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
                stateWith(true, false, List.of(user, tgShell)))
                == ChatLiveFooterHelper.Phase.TOOLING,
            "running kind=shell -> Phase.TOOLING");

        ToolGroupBlock tgGroupRunning = new ToolGroupBlock("a1:tg4", "a1", "assistant", "工具", "1", "running", false,
            List.of());
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
                stateWith(true, false, List.of(user, tgGroupRunning)))
                == ChatLiveFooterHelper.Phase.TOOLING,
            "group status=running with empty items -> Phase.TOOLING");

        // 4b. background subagent ToolEntry / ToolGroupBlock must NOT trigger Phase.TOOLING
        ToolEntry bgEntry = new ToolEntry("t_bg", "tool", "invoke_subagent", "Researcher", "", "", "background");
        ToolGroupBlock tgBg = new ToolGroupBlock("a1:tg_bg", "a1", "assistant", "1 个步骤", "委派 · Researcher", "background", false,
            List.of(bgEntry));
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
                stateWith(true, false, List.of(user, tgBg)))
                == ChatLiveFooterHelper.Phase.STREAMING,
            "background tool entry does NOT trigger Phase.TOOLING while streaming");
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.IDLE,
                stateWith(false, false, List.of(user, tgBg)))
                == ChatLiveFooterHelper.Phase.IDLE,
            "background tool entry after run_end returns Phase.IDLE (not stuck in TOOLING)");

        // 5. STREAMING when assistant prose or completed tools exist in current turn
        ToolGroupBlock tgDone = new ToolGroupBlock("a1:tg5", "a1", "assistant", "工具", "1", "done", false,
            List.of(runningShell.withResult(true, false, "ok")));
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
                stateWith(true, false, List.of(user, tgDone, reply)))
                == ChatLiveFooterHelper.Phase.STREAMING,
            "completed tool + assistant prose -> Phase.STREAMING");

        // Prior turn running tool does not bleed past a new user turn
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.WAITING_DOTS,
                stateWith(true, false, List.of(tgThink, user)))
                == ChatLiveFooterHelper.Phase.WAITING,
            "prior turn tool before new user turn -> Phase.WAITING");

        // 6. COMPACTING takes priority from either TurnPhase.COMPACTING or ContextUsageState.compacting()
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.COMPACTING,
                stateWith(true, false, List.of(user, reply)))
                == ChatLiveFooterHelper.Phase.COMPACTING,
            "TurnPhase.COMPACTING -> Phase.COMPACTING");
        check(ChatLivenessTracker.toFooterPhase(ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
                stateWith(true, true, List.of(user, tgShell)))
                == ChatLiveFooterHelper.Phase.COMPACTING,
            "state.contextUsage().compacting() overrides active phase -> Phase.COMPACTING");
    }

    private static void testTrackerLifecycleEvents() {
        ChatLivenessTracker tracker = new ChatLivenessTracker();
        ChatState idleState = stateWith(false, false, List.of());
        check(tracker.footerPhase(idleState) == ChatLiveFooterHelper.Phase.IDLE,
            "fresh tracker footerPhase is IDLE");

        tracker.beginPendingNewSend();
        check(tracker.phase() == ChatLivenessTracker.TurnPhase.WAITING_DOTS
                && tracker.footerPhase(idleState) == ChatLiveFooterHelper.Phase.WAITING,
            "beginPendingNewSend sets WAITING_DOTS -> Phase.WAITING");

        tracker.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_start", "s1", "r1", false));
        check(tracker.phase() == ChatLivenessTracker.TurnPhase.WAITING_DOTS,
            "run_start keeps WAITING_DOTS");

        tracker.onAcceptedEvent(new NativeStreamEvent.Compacting("s1", "r1"));
        check(tracker.phase() == ChatLivenessTracker.TurnPhase.COMPACTING
                && tracker.footerPhase(idleState) == ChatLiveFooterHelper.Phase.COMPACTING,
            "Compacting sets TurnPhase.COMPACTING -> Phase.COMPACTING");

        tracker.onAcceptedEvent(new NativeStreamEvent.Usage("s1", "r1", 12_000, 100_000));
        check(tracker.phase() == ChatLivenessTracker.TurnPhase.STREAMING_TAIL,
            "Usage after Compacting transitions to STREAMING_TAIL");

        tracker.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_end", "s1", "r1", false));
        check(tracker.phase() == ChatLivenessTracker.TurnPhase.IDLE
                && tracker.footerPhase(idleState) == ChatLiveFooterHelper.Phase.IDLE,
            "run_end returns tracker to IDLE");

        // Post-run_end AgEvent(k="done") / SubDoneEvent transitions background -> done in BlockReducer without triggering TOOLING
        ToolEntry bgEntry = new ToolEntry("t_bg", "tool", "invoke_subagent", "Researcher", "", "", "background");
        ToolGroupBlock tgBg = new ToolGroupBlock("a1:tg_bg", "a1", "assistant", "1 个步骤", "委派 · Researcher", "background", false,
            List.of(bgEntry));
        BlockReducer.Document docAfterEnd = new BlockReducer.Document(1, List.of(tgBg), Map.of());
        BlockReducer.Document docAfterSubDone = BlockReducer.applyEvent(docAfterEnd,
            new NativeStreamEvent.SubDoneEvent("s1", "ag1", "t_bg", "done", true, "finished", ""));
        ChatState afterSubState = stateWith(false, false, docAfterSubDone.blocks());
        check("done".equals(((ToolGroupBlock) docAfterSubDone.blocks().get(0)).status())
                && tracker.footerPhase(afterSubState) == ChatLiveFooterHelper.Phase.IDLE,
            "post-run_end SubDoneEvent settles background tool to done and keeps tracker IDLE");

        // resolveFooterState propagates slow() for silent >=90s bg tasks
        long nowMs = 10_000_000L;
        LiveStatusModels.BgTaskInfo silentBg = new LiveStatusModels.BgTaskInfo(
            "bg1", "agent", "Researcher", "", 512L, nowMs - 150_000L, nowMs - 95_000L, 0L, false, true);
        LiveStatusModels.ActiveRunInfo runInfo = new LiveStatusModels.ActiveRunInfo(
            "r1", "c1", "s1", "hi", "/ws", "", nowMs - 150_000L, false, false, "default", List.of(), List.of(silentBg));
        tracker.updateBgTasks(runInfo, List.of(silentBg));
        tracker.beginPendingNewSend();
        ChatLiveFooterHelper.FooterState slowFooter = tracker.resolveFooterState(stateWith(true, false, List.of(tgBg)), nowMs);
        check(slowFooter.slow() && slowFooter.label().contains("静默"),
            "ChatLivenessTracker.resolveFooterState propagates slow=true for >=90s silent bg task: " + slowFooter.label());
    }

    private static void testRtA06RunEndAndAcpSwitch() {
        ChatLivenessTracker tracker = new ChatLivenessTracker();
        // Turn 1: run_start -> run_end must clear trackedRunId
        tracker.setTrackedRunId("r1");
        tracker.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_start", "A", "r1", false));
        tracker.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_end", "A", "r1", false));
        check(tracker.trackedRunId().isEmpty(),
            "RT-A06: run_end clears trackedRunId (got '" + tracker.trackedRunId() + "')");

        // Turn 2: queued/background run r2 on A triggers ACP switch A -> B
        NativeStreamEvent.SessionSwitched sw = new NativeStreamEvent.SessionSwitched("r2", "A", "B");
        check(tracker.matchesSessionSwitch("A", sw),
            "RT-A06: Turn 2 SessionSwitched(A->B) matches after Turn 1 run_end");
        tracker.adoptTrackedRunIdIfEmpty(sw.runId());
        check("r2".equals(tracker.trackedRunId()), "RT-A06: adopts switched runId r2");
        check(tracker.matchesCurrentView("A", "B", "r2"),
            "RT-A06: r2 delta with sid=B matches while store is transitioning from A");

        // Even if trackedRunId still holds stale r1 on A, fromSessionId==A must allow A->B switch
        tracker.setTrackedRunId("r1");
        check(tracker.matchesSessionSwitch("A", new NativeStreamEvent.SessionSwitched("r2", "A", "B")),
            "RT-A06: curSid==fromSessionId allows SessionSwitched even when trackedRunId is stale");

        // Isolation: user on C (reset) or on B with rB must NOT be hijacked by unrelated runs
        tracker.reset();
        check(!tracker.matchesSessionSwitch("C", new NativeStreamEvent.SessionSwitched("r1", "A", "B")),
            "RT-A06 defense: user on C rejects SessionSwitched(A->B)");
        tracker.setTrackedRunId("rB");
        check(!tracker.matchesSessionSwitch("B", new NativeStreamEvent.SessionSwitched("r-other", "A", "B")),
            "RT-A06 defense: user on B with rB rejects unrelated SessionSwitched(r-other, A->B)");

        // GlobalListener default onSessionSwitched delegates to onSessionAdopted(toSid)
        final String[] adopted = { "" };
        NativeChatController.GlobalListener compatListener = new NativeChatController.GlobalListener() {
            @Override public void onGlobalStreamEvent(NativeStreamEvent ev) {}
            @Override public void onSessionAdopted(String newSessionId) { adopted[0] = newSessionId; }
            @Override public void onAgentsUpdated() {}
            @Override public void onBookmarksUpdated() {}
            @Override public void onJumpLanded(int blockIndex, String toastMsg) {}
        };
        compatListener.onSessionSwitched("A", "B");
        check("B".equals(adopted[0]), "RT-A06: GlobalListener.onSessionSwitched default delegates to onSessionAdopted");
    }

    private static void testR2A01AndR2A08LivenessFixes() {
        // R2-A01 (1): Blank chat sends M1(started=true, r1), then M2 before S1 arrives -> beginPendingNewSend is no-op when trackedRunId != ""
        ChatLivenessTracker t1 = new ChatLivenessTracker();
        t1.beginPendingNewSend();
        t1.setTrackedRunId("r1", true);
        t1.beginPendingNewSend(); // must NOT re-arm awaitingNewRunId when trackedRunId="r1"
        check(!t1.awaitingNewRunId(), "R2-A01: beginPendingNewSend ignored while trackedRunId='r1'");
        t1.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_end", "", "r1", false));
        check(!t1.awaitingNewRunId() && t1.trackedRunId().isEmpty()
                && !t1.matchesSessionSwitch("", new NativeStreamEvent.SessionSwitched("r_other", "", "S_OTHER"))
                && !t1.bufferIfAwaitingRun("", new NativeStreamEvent.PatchBlocks("S_OTHER", "r_other", "live:r_other:a", 1, 0, 0, List.of())),
            "R2-A01: no leaked awaitingNewRunId after r1 ends");

        // R2-A01 (2): Blank chat queued q1 (started=false) clears awaitingNewRunId, resets IDLE, tracks via followRunId(), promotes on run_start
        ChatLivenessTracker t2 = new ChatLivenessTracker();
        t2.beginPendingNewSend();
        check(t2.awaitingNewRunId() && t2.phase() == ChatLivenessTracker.TurnPhase.WAITING_DOTS,
            "R2-A01: beginPendingNewSend arms awaitingNewRunId & WAITING_DOTS");
        t2.clearAwaitingNewRunId();
        t2.setQueuedBlankRunId("q1");
        check(!t2.awaitingNewRunId() && t2.trackedRunId().isEmpty() && "q1".equals(t2.followRunId()),
            "R2-A01: queued blank q1 uses queuedBlankRunId & followRunId without polluting trackedRunId");
        check(t2.phase() == ChatLivenessTracker.TurnPhase.IDLE && !t2.isLive()
                && t2.footerPhase(stateWith(false, false, List.of())) == ChatLiveFooterHelper.Phase.IDLE,
            "R2-A01: queued blank q1 resets IDLE (no stuck WAITING_DOTS)");
        check(t2.matchesCurrentView("", "", "q1"), "R2-A01: matchesCurrentView recognizes queuedBlankRunId q1");
        check(t2.matchesSessionSwitch("", new NativeStreamEvent.SessionSwitched("q1", "", "S_Q1")),
            "R2-A01: matchesSessionSwitch recognizes queuedBlankRunId q1");
        t2.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_start", "S_Q1", "q1", false));
        check("q1".equals(t2.trackedRunId()) && "q1".equals(t2.followRunId()) && t2.isLive(),
            "R2-A01: run_start promotes queuedBlankRunId q1 -> trackedRunId");

        // R2-A01 (3): reconcileWithSnapshot promotes queued run in runs(), clears removed queue entry & stale trackedRunId
        ChatLivenessTracker t3 = new ChatLivenessTracker();
        t3.setQueuedBlankRunId("q_snap");
        LiveStatusModels.LiveSnapshot snapWithRun = new LiveStatusModels.LiveSnapshot(
            List.of(new LiveStatusModels.ActiveRunInfo("q_snap", "c", "", "hi", "", "", 1000L, false, false, "default", List.of(), List.of())),
            List.of(), List.of(), Map.of(), 3, "claude", "", "", "default");
        t3.reconcileWithSnapshot(snapWithRun, "");
        check("q_snap".equals(t3.trackedRunId()) && t3.isLive(),
            "R2-A01: reconcileWithSnapshot promotes queuedBlankRunId when present in snap.runs()");

        LiveStatusModels.LiveSnapshot emptySnap = LiveStatusModels.LiveSnapshot.EMPTY;
        t3.reconcileWithSnapshot(emptySnap, "");
        check(t3.trackedRunId().isEmpty() && t3.followRunId().isEmpty() && !t3.isLive(),
            "R2-A01: reconcileWithSnapshot clears stale trackedRunId & phase when absent from runs/queue");

        ChatLivenessTracker t4 = new ChatLivenessTracker();
        t4.setQueuedBlankRunId("q_removed");
        t4.reconcileWithSnapshot(emptySnap, "");
        check(t4.followRunId().isEmpty(), "R2-A01: reconcileWithSnapshot clears cancelled queuedBlankRunId");

        // R2-A08: Late run_end for different runId r1 while r2 is active must NOT clear phase or liveTurnStartedAtMs
        ChatLivenessTracker t5 = new ChatLivenessTracker();
        t5.setTrackedRunId("r2", true);
        t5.onAcceptedEvent(new NativeStreamEvent.PatchBlocks("S1", "r2", "live:r2:a", 1, 0, 0,
            List.of(new ParagraphBlock("live:r2:a:0", "live:r2:a", "assistant", "body", 0, 0, "", false, "streaming", List.of()))));
        ChatLivenessTracker.TurnPhase beforePhase = t5.phase();
        long beforeStart = t5.liveTurnStartedAtMs();
        check(beforePhase == ChatLivenessTracker.TurnPhase.STREAMING_TAIL && beforeStart > 0L,
            "R2-A08: r2 enters STREAMING_TAIL with non-zero start timestamp");
        t5.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_end", "S1", "r1", false));
        check("r2".equals(t5.trackedRunId()) && t5.phase() == beforePhase && t5.liveTurnStartedAtMs() == beforeStart,
            "R2-A08: late run_end(r1) preserves r2 trackedRunId, phase, and liveTurnStartedAtMs");

        // R2-A01 regression (Challenger Gate 2):
        // 1) Blank chat sends M1(queued q1) -> M2(queued q2) -> q1 starts first; q2 must NOT overwrite/drop q1!
        ChatLivenessTracker tDoubleQ = new ChatLivenessTracker();
        tDoubleQ.beginPendingNewSend();
        tDoubleQ.clearAwaitingNewRunId();
        tDoubleQ.setQueuedBlankRunId("q1");
        tDoubleQ.beginPendingNewSend();
        tDoubleQ.clearAwaitingNewRunId();
        tDoubleQ.setQueuedBlankRunId("q2");
        check(tDoubleQ.matchesSessionSwitch("", new NativeStreamEvent.SessionSwitched("q1", "", "S_Q1")),
            "R2-A01: blank double-queue preserves q1 in matchesSessionSwitch after q2 queued");
        check(tDoubleQ.matchesCurrentView("", "S_Q1", "q1"),
            "R2-A01: blank double-queue preserves q1 in matchesCurrentView after q2 queued");
        LiveStatusModels.LiveSnapshot snapQ1RunQ2Queue = new LiveStatusModels.LiveSnapshot(
            List.of(new LiveStatusModels.ActiveRunInfo("q1", "c1", "S_Q1", "m1", "", "", 1000L, false, false, "default", List.of(), List.of())),
            List.of(new LiveStatusModels.QueueEntry("q2", "c2", "m2", "", "q1", 2000L, false, false, false, false)),
            List.of(), Map.of(), 1, "claude", "", "", "default");
        tDoubleQ.reconcileWithSnapshot(snapQ1RunQ2Queue, "");
        check("q1".equals(tDoubleQ.trackedRunId()) && tDoubleQ.isLive(),
            "R2-A01: reconcileWithSnapshot promotes running q1 even while q2 remains queued");

        // 2) Blank chat sends M1 (early SSE buffered) -> M2 sent before M1 HTTP returns -> beginPendingNewSend must NOT wipe M1's buffered events
        ChatLivenessTracker tBuf2 = new ChatLivenessTracker();
        tBuf2.beginPendingNewSend();
        check(tBuf2.bufferIfAwaitingRun("", new NativeStreamEvent.RunLifecycle("run_start", "S1", "r1", false)),
            "R2-A01: early run_start buffered for M1");
        tBuf2.beginPendingNewSend();
        List<NativeStreamEvent> replayedAfterM2 = tBuf2.setTrackedRunId("r1", true);
        check(replayedAfterM2.size() == 1,
            "R2-A01: second blank send while awaitingNewRunId must NOT wipe M1 buffered events");
    }

    private static void testStreamingSilenceAndConfigPermCards() {
        // Track 5: STREAMING silent >= 4s shows "正在处理 · Ns", >= 30s sets slow=true, resets on content update
        ChatLivenessTracker tr = new ChatLivenessTracker();
        ParagraphBlock user = new ParagraphBlock("u1:0", "u1", "user", "body", 0, 0, "", false, "hi", List.of());
        ParagraphBlock p1 = new ParagraphBlock("a1:0", "a1", "assistant", "body", 0, 0, "", false, "part1", List.of());
        ParagraphBlock p2 = new ParagraphBlock("a1:0", "a1", "assistant", "body", 0, 0, "", false, "part1+2", List.of());
        ChatState s1 = stateWith(true, false, List.of(user, p1));
        ChatState s2 = s1.withDocument(new BlockReducer.Document(2, List.of(user, p2), Map.of()), true);

        tr.setTrackedRunId("r_sil", true);
        tr.onAcceptedEvent(new NativeStreamEvent.PatchBlocks("s1", "r_sil", "a1", 1, 0, 0, List.of(p1)));
        long t0 = 50_000_000L;
        ChatLiveFooterHelper.FooterState f0 = tr.resolveFooterState(s1, t0);
        check(f0.mode() == LivenessDotsView.Mode.TAIL && f0.label().isEmpty() && !f0.slow(),
            "Track 5: active streaming at 0s keeps clean TAIL cursor");
        check(ChatLivenessSync.shouldScheduleWaitTick(f0, true),
            "Audit4 P0-1: waitTick must be scheduled during Phase.STREAMING even when TAIL label is empty");
        check(!ChatLivenessSync.shouldScheduleWaitTick(f0, false),
            "Audit4 P0-1: waitTick must NOT be scheduled when nextLive is false");
        check(!ChatLivenessSync.shouldScheduleWaitTick(ChatLiveFooterHelper.HIDDEN, true),
            "Audit4 P0-1: waitTick must NOT be scheduled when footer is HIDDEN");
        check(ChatLivenessSync.shouldScheduleWaitTick(new ChatLiveFooterHelper.FooterState(LivenessDotsView.Mode.DOTS, ""), true),
            "Audit4 P0-1: waitTick must be scheduled for DOTS while live");

        ChatLiveFooterHelper.FooterState f3 = tr.resolveFooterState(s1, t0 + 3_999L);
        check(f3.mode() == LivenessDotsView.Mode.TAIL && f3.label().isEmpty() && !f3.slow(),
            "Track 5: silent < 4s keeps clean TAIL cursor");
        check(ChatLivenessSync.shouldScheduleWaitTick(f3, true),
            "Audit4 P0-1: waitTick stays scheduled at 3.9s before 4s silence threshold");

        ChatLiveFooterHelper.FooterState f4 = tr.resolveFooterState(s1, t0 + 4_000L);
        check(f4.mode() == LivenessDotsView.Mode.TAIL && "正在处理 · 4s".equals(f4.label()) && !f4.slow(),
            "Track 5: silent 4s shows '正在处理 · 4s' (got '" + f4.label() + "')");

        ChatLiveFooterHelper.FooterState f30 = tr.resolveFooterState(s1, t0 + 30_000L);
        check(f30.mode() == LivenessDotsView.Mode.TAIL && "正在处理 · 30s".equals(f30.label()) && f30.slow(),
            "Track 5: silent 30s shows slow=true (got '" + f30.label() + "', slow=" + f30.slow() + ")");

        ChatLiveFooterHelper.FooterState fResume = tr.resolveFooterState(s2, t0 + 31_000L);
        check(fResume.mode() == LivenessDotsView.Mode.TAIL && fResume.label().isEmpty() && !fResume.slow(),
            "Track 5: blocksSeq advance resets silence timer back to clean TAIL cursor");

        tr.onAcceptedEvent(new NativeStreamEvent.RunLifecycle("run_end", "s1", "r_sil", false));
        check(tr.lastActivityAtMs() == 0L, "Track 5: run_end resets lastActivityAtMs");

        // Track 3: UserConfig / ProjectConfig localized names & legacy raw JSON suppression
        check("用户级配置".equals(PermCardStateHelper.displayToolName("UserConfig")),
            "Track 3: UserConfig display name");
        check("项目配置".equals(PermCardStateHelper.displayToolName("ProjectConfig")),
            "Track 3: ProjectConfig display name");
        check("Bash".equals(PermCardStateHelper.displayToolName("Bash")),
            "Track 3: non-config tool name unchanged");

        String rawUserJson = "{\"first\":true,\"changes\":[{\"rel\":\".codex/config.toml\",\"kind\":\"changed\",\"preview\":\"model=ds\"}],\"procs\":[{\"pid\":42,\"cmd\":\"node\"}]}";
        String resolvedSummary = PermCardStateHelper.formatResolvedArg("UserConfig", rawUserJson, "");
        check(resolvedSummary.contains(".codex/config.toml") && resolvedSummary.contains("1 个后台进程") && !resolvedSummary.startsWith("{"),
            "Track 3: legacy raw UserConfig JSON decoded cleanly (got '" + resolvedSummary + "')");

        String truncatedWithRel = "{\"first\":true,\"changes\":[{\"rel\":\".codex/config.toml\"...";
        String resolvedTruncRel = PermCardStateHelper.formatResolvedArg("UserConfig", truncatedWithRel, "");
        check("~/.codex/config.toml".equals(resolvedTruncRel),
            "Track 3: truncated legacy UserConfig JSON extracts rel path (got '" + resolvedTruncRel + "')");

        String truncatedOpaque = "{\"first\":true,\"changes\":[...";
        check(PermCardStateHelper.formatResolvedArg("UserConfig", truncatedOpaque, "").isEmpty(),
            "Track 3: opaque truncated raw UserConfig JSON suppressed");

        String detailUser = PermCardStateHelper.formatConfigDetailText("UserConfig", rawUserJson, null);
        check(detailUser.contains(".codex/config.toml") && detailUser.contains("42") && !detailUser.startsWith("{"),
            "Track 3: UserConfig pending detail formatted cleanly");

        String rawProjJson = "{\"dir\":\"/ws/app\",\"risks\":[{\"kind\":\"symlink\",\"rel\":\".codex/config.toml\"}]}";
        String detailProj = PermCardStateHelper.formatConfigDetailText("ProjectConfig", rawProjJson, null);
        check(detailProj.contains("/ws/app") && detailProj.contains(".codex/config.toml") && !detailProj.startsWith("{"),
            "Track 3: ProjectConfig pending detail formatted cleanly");
    }
}
