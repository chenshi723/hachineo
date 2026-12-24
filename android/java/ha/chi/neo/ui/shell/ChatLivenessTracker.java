package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.chat.core.ChatLiveFooterHelper;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.UiBlock;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 聊天活跃态与新建会话 Run 绑定追踪器（从 NativeChatController 拆分，≤ 450 行）：
 * - 维护 trackedRunId、awaitingNewRunId 与首轮发送尚未拿到 runId 前的暂存事件队列；
 * - 统一判定 run 级事件（含 Usage / Compacted / Compacting）归属与当前视图匹配；
 * - 追踪活跃轮次阶段（IDLE / WAITING_DOTS / STREAMING_TAIL / COMPACTING）及起始时间戳。
 */
final class ChatLivenessTracker {
    enum TurnPhase { IDLE, WAITING_DOTS, STREAMING_TAIL, COMPACTING }

    private volatile String trackedRunId = "";
    private final LinkedHashSet<String> queuedBlankRunIds = new LinkedHashSet<>();
    private volatile boolean awaitingNewRunId;
    private volatile TurnPhase phase = TurnPhase.IDLE;
    private volatile long liveTurnStartedAtMs;
    private volatile ChatLiveFooterHelper.Phase lastFooterPhase = ChatLiveFooterHelper.Phase.IDLE;
    private volatile long phaseStartedAtMs;
    private volatile long lastActivityAtMs;
    private volatile long activityRev;
    private long lastSeenActivityRev;
    private long lastSeenBlocksSeq = -1L;
    private volatile List<LiveStatusModels.BgTaskInfo> activeBgTasks = List.of();
    private final List<NativeStreamEvent> pendingNewEvents = new ArrayList<>();

    String trackedRunId() { return trackedRunId; }
    String followRunId() {
        String tid = trackedRunId;
        if (!tid.isEmpty()) return tid;
        synchronized (queuedBlankRunIds) {
            String last = "";
            for (String q : queuedBlankRunIds) last = q;
            return last;
        }
    }
    void setQueuedBlankRunId(String runId) {
        if (runId == null || runId.isEmpty()) return;
        synchronized (queuedBlankRunIds) {
            queuedBlankRunIds.remove(runId);
            queuedBlankRunIds.add(runId);
        }
    }
    private boolean hasQueuedBlankRunId(String runId) {
        if (runId == null || runId.isEmpty()) return false;
        synchronized (queuedBlankRunIds) { return queuedBlankRunIds.contains(runId); }
    }
    boolean awaitingNewRunId() { return awaitingNewRunId; }
    TurnPhase phase() { return phase; }
    long liveTurnStartedAtMs() { return liveTurnStartedAtMs; }
    long lastActivityAtMs() { return lastActivityAtMs; }
    boolean isLive() { return phase != TurnPhase.IDLE; }

    long elapsedSec(long nowMs) {
        return liveTurnStartedAtMs > 0L ? Math.max(0L, (nowMs - liveTurnStartedAtMs) / 1000L) : 0L;
    }

    ChatLiveFooterHelper.Phase footerPhase(ChatState state) {
        return toFooterPhase(phase, state);
    }

    ChatLiveFooterHelper.FooterState resolveFooterState(ChatState state, long nowMs) {
        ChatLiveFooterHelper.Phase fp = footerPhase(state);
        long sec;
        if (fp == ChatLiveFooterHelper.Phase.IDLE) {
            lastFooterPhase = ChatLiveFooterHelper.Phase.IDLE;
            phaseStartedAtMs = 0L;
            clearActivityClock();
            sec = 0L;
        } else {
            boolean phaseChanged = fp != lastFooterPhase;
            if (phaseChanged || phaseStartedAtMs == 0L) {
                lastFooterPhase = fp;
                phaseStartedAtMs = (fp == ChatLiveFooterHelper.Phase.WAITING && liveTurnStartedAtMs > 0L)
                    ? liveTurnStartedAtMs : nowMs;
            }
            long curSeq = state != null ? state.blocksSeq() : -1L;
            boolean revChanged = activityRev != lastSeenActivityRev;
            boolean seqChanged = curSeq >= 0L && lastSeenBlocksSeq >= 0L && curSeq != lastSeenBlocksSeq;
            if (phaseChanged || seqChanged || lastActivityAtMs == 0L || lastActivityAtMs > nowMs) {
                lastActivityAtMs = nowMs;
            } else if (revChanged && lastActivityAtMs <= 0L) {
                lastActivityAtMs = nowMs;
            }
            if (revChanged) lastSeenActivityRev = activityRev;
            if (curSeq >= 0L) lastSeenBlocksSeq = curSeq;
            sec = fp == ChatLiveFooterHelper.Phase.THINKING
                ? Math.max(0L, (nowMs - phaseStartedAtMs) / 1000L)
                : elapsedSec(nowMs);
        }
        return ChatLiveFooterHelper.resolveState(state, fp, sec, activeBgTasks, nowMs, lastActivityAtMs);
    }

    private void markActivity() { lastActivityAtMs = System.currentTimeMillis(); activityRev++; }
    private void clearActivityClock() { lastActivityAtMs = 0L; lastSeenActivityRev = activityRev; lastSeenBlocksSeq = -1L; }

    boolean updateBgTasks(LiveStatusModels.ActiveRunInfo run, List<LiveStatusModels.BgTaskInfo> bgTasks) {
        List<LiveStatusModels.BgTaskInfo> next = (bgTasks != null && !bgTasks.isEmpty())
            ? List.copyOf(bgTasks)
            : (run != null && !run.bgList().isEmpty() ? run.bgList() : List.of());
        if (run != null && run.startedAt() > 0L && liveTurnStartedAtMs == 0L) {
            liveTurnStartedAtMs = run.startedAt();
        }
        if (next.equals(activeBgTasks)) return false;
        activeBgTasks = next;
        return true;
    }

    /** 纯 JVM 可测阶段映射：将底层 TurnPhase 与当前活跃轮次积木转为 WAITING / THINKING / TOOLING / STREAMING / COMPACTING。 */
    public static ChatLiveFooterHelper.Phase toFooterPhase(TurnPhase tp, ChatState state) {
        if (tp == TurnPhase.COMPACTING || (state != null && state.contextUsage().compacting())) {
            return ChatLiveFooterHelper.Phase.COMPACTING;
        }
        boolean live = (tp != null && tp != TurnPhase.IDLE) || (state != null && state.liveStreaming());
        if (!live) return ChatLiveFooterHelper.Phase.IDLE;
        List<UiBlock> blocks = state != null ? state.blocks() : null;
        if (blocks != null && !blocks.isEmpty()) {
            boolean hasContent = false;
            for (int i = blocks.size() - 1; i >= 0; i--) {
                UiBlock b = blocks.get(i);
                if (b == null) continue;
                if ("user".equals(b.role())) break;
                if (b instanceof ToolGroupBlock tg) {
                    hasContent = true;
                    ChatLiveFooterHelper.Phase running = detectRunningToolPhase(tg);
                    if (running != null) return running;
                } else if (isAssistantContentBlock(b)) {
                    hasContent = true;
                }
            }
            if (hasContent) return ChatLiveFooterHelper.Phase.STREAMING;
        }
        return ChatLiveFooterHelper.Phase.WAITING;
    }

    private static ChatLiveFooterHelper.Phase detectRunningToolPhase(ToolGroupBlock tg) {
        if (tg == null) return null;
        List<ToolEntry> items = tg.items();
        for (int i = items.size() - 1; i >= 0; i--) {
            ToolEntry e = items.get(i);
            if (e != null && "running".equals(e.status())) {
                String k = e.kind();
                return ("think".equals(k) || "thinking".equals(k))
                    ? ChatLiveFooterHelper.Phase.THINKING
                    : ChatLiveFooterHelper.Phase.TOOLING;
            }
        }
        return "running".equals(tg.status()) ? ChatLiveFooterHelper.Phase.TOOLING : null;
    }

    void reset() {
        trackedRunId = "";
        synchronized (queuedBlankRunIds) { queuedBlankRunIds.clear(); }
        synchronized (pendingNewEvents) {
            awaitingNewRunId = false;
            pendingNewEvents.clear();
        }
        phase = TurnPhase.IDLE; liveTurnStartedAtMs = 0L;
        lastFooterPhase = ChatLiveFooterHelper.Phase.IDLE; phaseStartedAtMs = 0L;
        clearActivityClock(); activeBgTasks = List.of();
    }

    void beginPendingNewSend() {
        if (!trackedRunId.isEmpty()) return;
        synchronized (pendingNewEvents) {
            if (awaitingNewRunId) return;
            awaitingNewRunId = true;
            pendingNewEvents.clear();
        }
        phase = TurnPhase.WAITING_DOTS;
        if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
    }

    void clearAwaitingNewRunId() {
        synchronized (pendingNewEvents) {
            awaitingNewRunId = false;
            pendingNewEvents.clear();
        }
        if (trackedRunId.isEmpty()) { phase = TurnPhase.IDLE; liveTurnStartedAtMs = 0L; clearActivityClock(); }
    }

    void cancelPendingNewSend() {
        clearAwaitingNewRunId();
    }

    List<NativeStreamEvent> setTrackedRunId(String runId) {
        return setTrackedRunId(runId, true);
    }

    List<NativeStreamEvent> setTrackedRunId(String runId, boolean started) {
        this.trackedRunId = runId == null ? "" : runId;
        if (!this.trackedRunId.isEmpty()) {
            synchronized (queuedBlankRunIds) { queuedBlankRunIds.remove(this.trackedRunId); }
        }
        List<NativeStreamEvent> replay = null;
        synchronized (pendingNewEvents) {
            awaitingNewRunId = false;
            if (!this.trackedRunId.isEmpty() && !pendingNewEvents.isEmpty()) {
                replay = new ArrayList<>(pendingNewEvents);
            }
            pendingNewEvents.clear();
        }
        if (!this.trackedRunId.isEmpty() && started && phase == TurnPhase.IDLE) {
            phase = TurnPhase.WAITING_DOTS;
            if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
        }
        return replay == null ? List.of() : replay;
    }

    boolean bufferIfAwaitingRun(String curSid, NativeStreamEvent ev) {
        if (ev == null || !curSid.isEmpty() || !trackedRunId.isEmpty() || !awaitingNewRunId || !isRunScopedEvent(ev)) {
            return false;
        }
        synchronized (pendingNewEvents) {
            if (awaitingNewRunId && pendingNewEvents.size() < 128) {
                pendingNewEvents.add(ev);
                return true;
            }
        }
        return false;
    }

    static boolean isRunScopedEvent(NativeStreamEvent ev) {
        return ev instanceof NativeStreamEvent.PatchBlocks
            || ev instanceof NativeStreamEvent.UpdateBlock
            || ev instanceof NativeStreamEvent.ResetMsg
            || ev instanceof NativeStreamEvent.RunLifecycle
            || ev instanceof NativeStreamEvent.Usage
            || ev instanceof NativeStreamEvent.Compacted
            || ev instanceof NativeStreamEvent.Compacting;
    }

    boolean matchesCurrentView(String curSid, String evSid, String evRunId) {
        if (!trackedRunId.isEmpty() && trackedRunId.equals(evRunId)) return true;
        if ((curSid == null || curSid.isEmpty()) && hasQueuedBlankRunId(evRunId)) return true;
        if (curSid != null && !curSid.isEmpty()) {
            return evSid != null && !evSid.isEmpty() && curSid.equals(evSid);
        }
        return false;
    }

    /** #17 / RT-A06：判定 session_switched 事件是否属于当前视图或正在追踪的 run，防止并发他路 run 劫持当前会话。 */
    boolean matchesSessionSwitch(String curSid, NativeStreamEvent.SessionSwitched sw) {
        if (sw == null || sw.sessionId().isEmpty()) return false;
        if (curSid != null && !curSid.isEmpty()) {
            if (curSid.equals(sw.fromSessionId())) return true;
            if (!trackedRunId.isEmpty()) return trackedRunId.equals(sw.runId());
            return curSid.equals(sw.sessionId());
        }
        if (!trackedRunId.isEmpty()) return trackedRunId.equals(sw.runId());
        if (hasQueuedBlankRunId(sw.runId())) return true;
        return awaitingNewRunId && sw.fromSessionId().isEmpty();
    }

    void adoptTrackedRunIdIfEmpty(String runId) {
        if (trackedRunId.isEmpty() && runId != null && !runId.isEmpty()) {
            trackedRunId = runId;
        }
    }

    void adoptSwitchedRunId(String runId) {
        if (runId != null && !runId.isEmpty()) {
            trackedRunId = runId;
            synchronized (queuedBlankRunIds) { queuedBlankRunIds.remove(runId); }
        }
    }

    void reconcileWithSnapshot(LiveStatusModels.LiveSnapshot snap, String curSid) {
        if (snap == null) return;
        String promotedQId = "";
        synchronized (queuedBlankRunIds) {
            if (!queuedBlankRunIds.isEmpty()) {
                Iterator<String> it = queuedBlankRunIds.iterator();
                while (it.hasNext()) {
                    String q = it.next();
                    if (hasRunId(snap.runs(), q)) {
                        if (promotedQId.isEmpty()) {
                            promotedQId = q;
                            it.remove();
                        }
                    } else if (!hasQueueId(snap.queue(), q)) {
                        it.remove();
                    }
                }
            }
        }
        if (!promotedQId.isEmpty()) {
            trackedRunId = promotedQId;
            synchronized (pendingNewEvents) {
                awaitingNewRunId = false;
                pendingNewEvents.clear();
            }
            if (phase == TurnPhase.IDLE) {
                phase = TurnPhase.WAITING_DOTS;
                if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
            }
        }
        String tid = trackedRunId;
        if (!tid.isEmpty() && !hasRunId(snap.runs(), tid) && !hasQueueId(snap.queue(), tid)) {
            trackedRunId = "";
            if (snap.runForSession(curSid == null ? "" : curSid, "") == null && !awaitingNewRunId) {
                phase = TurnPhase.IDLE; liveTurnStartedAtMs = 0L; clearActivityClock();
            }
        }
    }

    private static boolean hasRunId(List<LiveStatusModels.ActiveRunInfo> runs, String runId) {
        for (LiveStatusModels.ActiveRunInfo r : runs) if (r != null && runId.equals(r.id())) return true;
        return false;
    }

    private static boolean hasQueueId(List<LiveStatusModels.QueueEntry> queue, String runId) {
        for (LiveStatusModels.QueueEntry q : queue) if (q != null && runId.equals(q.id())) return true;
        return false;
    }

    private static String eventRunId(NativeStreamEvent ev) {
        if (ev instanceof NativeStreamEvent.RunLifecycle rl) return rl.runId();
        if (ev instanceof NativeStreamEvent.PatchBlocks pb) return pb.runId();
        if (ev instanceof NativeStreamEvent.UpdateBlock ub) return ub.runId();
        if (ev instanceof NativeStreamEvent.ResetMsg rm) return rm.runId();
        if (ev instanceof NativeStreamEvent.Usage u) return u.runId();
        if (ev instanceof NativeStreamEvent.Compacted c) return c.runId();
        if (ev instanceof NativeStreamEvent.Compacting cp) return cp.runId();
        return "";
    }

    void onAcceptedEvent(NativeStreamEvent ev) {
        String evRunId = eventRunId(ev);
        if (trackedRunId.isEmpty() && !evRunId.isEmpty()) {
            boolean promoted;
            synchronized (queuedBlankRunIds) { promoted = queuedBlankRunIds.remove(evRunId); }
            if (promoted) {
                trackedRunId = evRunId;
                synchronized (pendingNewEvents) {
                    awaitingNewRunId = false;
                    pendingNewEvents.clear();
                }
            }
        }
        if (ev instanceof NativeStreamEvent.RunLifecycle rl) {
            if ("run_start".equals(rl.kind())) {
                if (phase == TurnPhase.IDLE) phase = TurnPhase.WAITING_DOTS;
                if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
            } else {
                if (trackedRunId.isEmpty() || rl.runId().isEmpty() || trackedRunId.equals(rl.runId())) {
                    phase = TurnPhase.IDLE; liveTurnStartedAtMs = 0L; clearActivityClock(); trackedRunId = "";
                }
            }
        } else if (ev instanceof NativeStreamEvent.Compacting) {
            phase = TurnPhase.COMPACTING;
            if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
        } else if (ev instanceof NativeStreamEvent.Usage || ev instanceof NativeStreamEvent.Compacted) {
            if (phase == TurnPhase.COMPACTING) {
                phase = TurnPhase.STREAMING_TAIL;
                markActivity();
            } else if (ev instanceof NativeStreamEvent.Compacted) {
                markActivity();
            }
        } else if (ev instanceof NativeStreamEvent.PatchBlocks pb) {
            if (hasAssistantContent(pb.blocks())) {
                phase = TurnPhase.STREAMING_TAIL;
            } else if (phase == TurnPhase.IDLE) {
                phase = TurnPhase.WAITING_DOTS;
            }
            markActivity();
            if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
        } else if (ev instanceof NativeStreamEvent.UpdateBlock || ev instanceof NativeStreamEvent.ResetMsg) {
            if (phase == TurnPhase.IDLE || phase == TurnPhase.WAITING_DOTS) {
                phase = TurnPhase.STREAMING_TAIL;
            }
            markActivity();
            if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
        }
    }

    void syncFromState(ChatState state) {
        if (state == null) return;
        if (state.contextUsage().compacting()) {
            phase = TurnPhase.COMPACTING;
            if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
        } else if (state.liveStreaming()) {
            phase = hasAssistantContentInLiveTurn(state.blocks())
                ? TurnPhase.STREAMING_TAIL
                : TurnPhase.WAITING_DOTS;
            if (liveTurnStartedAtMs == 0L) liveTurnStartedAtMs = System.currentTimeMillis();
        } else {
            phase = TurnPhase.IDLE; liveTurnStartedAtMs = 0L; clearActivityClock();
        }
    }

    private static boolean hasAssistantContentInLiveTurn(List<UiBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return false;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            UiBlock b = blocks.get(i);
            if (b == null) continue;
            if ("user".equals(b.role())) break;
            if (isAssistantContentBlock(b)) return true;
        }
        return false;
    }

    private static boolean hasAssistantContent(List<UiBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return false;
        for (UiBlock b : blocks) {
            if (isAssistantContentBlock(b)) return true;
        }
        return false;
    }

    private static boolean isAssistantContentBlock(UiBlock b) {
        return b != null
            && "assistant".equals(b.role())
            && !(b instanceof MsgHeaderBlock)
            && !(b instanceof MsgFooterBlock)
            && !(b instanceof DividerBlock);
    }
}
