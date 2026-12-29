package ha.chi.neo.ui.shell;

import android.os.Handler;
import android.view.Choreographer;

import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * UI 线程 Choreographer 按帧合批 SSE 增量归约器（144Hz 零冗余重排）：
 * - 后台线程仅入队并合并调度一次帧回调；
 * - 帧回调在单次 Store.dispatch 内按 FIFO 顺序连续归约同一帧内全部增量事件；
 * - 通过可注入 FrameScheduler 实现纯 JVM 零 Stub! 单元测试。
 */
public final class ChatFrameBatcher {
    public interface FrameScheduler {
        void schedule(Runnable frameTask);
        void cancel();
    }

    public interface BatchListener {
        void onBatchApplied(
            long viewGen, ChatState nextState, String switchedFromSid, String adoptedSessionId,
            boolean needsRefresh, boolean needsAgents
        );
    }

    private record QueuedEvent(long viewGen, NativeStreamEvent event) {}

    private final Store<ChatState> store;
    private final FrameScheduler scheduler;
    private final BatchListener listener;
    private final ArrayDeque<QueuedEvent> queue = new ArrayDeque<>();
    private final AtomicBoolean scheduled = new AtomicBoolean(false);
    private volatile long activeViewGen;

    public ChatFrameBatcher(Store<ChatState> store, Handler ui, BatchListener listener) {
        this(store, new DefaultFrameScheduler(Objects.requireNonNull(ui, "ui handler")), listener);
    }
    public ChatFrameBatcher(Store<ChatState> store, FrameScheduler scheduler) { this(store, scheduler, null); }
    public ChatFrameBatcher(Store<ChatState> store, FrameScheduler scheduler, BatchListener listener) {
        this.store = Objects.requireNonNull(store, "store");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.listener = listener;
    }

    public void reset(long nextViewGen) {
        synchronized (queue) { activeViewGen = nextViewGen; queue.clear(); scheduled.set(false); }
        scheduler.cancel();
    }

    public void enqueue(long viewGen, NativeStreamEvent event) {
        if (event == null) return;
        boolean needSchedule = false;
        synchronized (queue) {
            if (viewGen != activeViewGen) return;
            QueuedEvent last = queue.peekLast();
            if (last != null && last.viewGen() == viewGen && canCoalescePatch(last.event(), event)) {
                queue.pollLast();
            }
            queue.addLast(new QueuedEvent(viewGen, event));
            needSchedule = scheduled.compareAndSet(false, true);
        }
        if (needSchedule) scheduler.schedule(this::flushFrame);
    }

    public int pendingCount() { synchronized (queue) { return queue.size(); } }

    public void flushFrame() {
        final List<NativeStreamEvent> batch;
        final long gen;
        synchronized (queue) {
            scheduled.set(false);
            gen = activeViewGen;
            if (queue.isEmpty()) return;
            batch = new ArrayList<>(queue.size());
            while (!queue.isEmpty()) {
                QueuedEvent qe = queue.pollFirst();
                if (qe != null && qe.viewGen() == gen) batch.add(qe.event());
            }
        }
        if (batch.isEmpty()) return;
        final List<NativeStreamEvent> coalesced = coalesceBatch(batch);

        final boolean[] applied = { false };
        final String[] switchedFromSid = { "" };
        final String[] adoptedSid = { null };
        final boolean[] flags = new boolean[2]; // [0]=needsRefresh, [1]=needsAgents
        ChatState next = store.dispatch(s -> {
            if (s.viewGen() != gen) {
                applied[0] = false;
                return s;
            }
            applied[0] = true;
            switchedFromSid[0] = "";
            adoptedSid[0] = null;
            flags[0] = false;
            flags[1] = false;
            ChatState cur = s;
            final String initialSid = s.sessionId();
            BlockReducer.Document doc = s.toDocument();
            boolean docChanged = false;
            boolean live = s.liveStreaming();
            List<NativeStreamEvent> pendingDocEvents = null;
            for (int i = 0, n = coalesced.size(); i < n; i++) {
                NativeStreamEvent ev = coalesced.get(i);
                if (ev instanceof NativeStreamEvent.PatchBlocks pb) {
                    if (cur.sessionId().isEmpty() && !pb.sessionId().isEmpty()) {
                        cur = adoptSessionId(cur, pb.sessionId());
                    }
                    if (pendingDocEvents == null) pendingDocEvents = new ArrayList<>(Math.min(n - i, 64));
                    pendingDocEvents.add(pb);
                    live = true;
                } else if (ev instanceof NativeStreamEvent.UpdateBlock || ev instanceof NativeStreamEvent.ResetMsg) {
                    if (pendingDocEvents == null) pendingDocEvents = new ArrayList<>(Math.min(n - i, 16));
                    pendingDocEvents.add(ev);
                } else {
                    int gapGuard = cur.hasMoreNewer() ? Math.max(1, cur.droppedFromBottom()) : cur.droppedFromBottom();
                    if (pendingDocEvents != null && !pendingDocEvents.isEmpty()) {
                        BlockReducer.Document nd = BlockReducer.applyBatch(doc, pendingDocEvents, gapGuard);
                        if (nd != doc) { doc = nd; docChanged = true; }
                        pendingDocEvents.clear();
                    }
                    if (ev instanceof NativeStreamEvent.ResetLive rl) {
                        BlockReducer.Document nd = BlockReducer.applyEvent(doc, rl);
                        if (nd != doc) { doc = nd; docChanged = true; }
                        if (!cur.sessionId().isEmpty()) flags[0] = true;
                    } else if (ev instanceof NativeStreamEvent.SessionSwitched sw) {
                        if (matchesSwitchForState(cur, sw)) {
                            cur = adoptSwitchedSession(cur, sw.sessionId());
                        }
                    } else if (ev instanceof NativeStreamEvent.RunLifecycle rl) {
                        if (cur.sessionId().isEmpty() && !rl.sessionId().isEmpty()) {
                            cur = adoptSessionId(cur, rl.sessionId());
                        }
                        live = "run_start".equals(rl.kind());
                        if (live) {
                            cur = cur.withTurnStats(0L, 0);
                        } else {
                            if (rl.contextTokens() >= 0) {
                                cur = cur.withContextUsage(cur.contextUsage().withUsageEvent(
                                    rl.contextTokens(), rl.contextWindow(), rl.contextEstimated()));
                            } else if (rl.contextUnknown()) {
                                ContextUsageState nextU = cur.contextUsage();
                                if (rl.contextWindow() > 0) nextU = nextU.withUsageEvent(-1, rl.contextWindow());
                                cur = cur.withContextUsage(nextU.withCompacted(-1, false));
                            } else if (rl.contextWindow() > 0 || cur.contextUsage().compacting()) {
                                cur = cur.withContextUsage(cur.contextUsage().withUsageEvent(-1, rl.contextWindow()));
                            }
                            if (rl.durationMs() > 0L || rl.outputTokens() > 0) {
                                cur = cur.withTurnStats(
                                    rl.durationMs() > 0L ? rl.durationMs() : -1L,
                                    rl.outputTokens() > 0 ? rl.outputTokens() : -1);
                            }
                            if (!cur.sessionId().isEmpty()) flags[1] = true;
                        }
                    } else if (ev instanceof NativeStreamEvent.RunTokens rt) {
                        if (rt.out() > 0) {
                            cur = cur.withTurnStats(-1L, rt.out());
                        }
                    } else if (ev instanceof NativeStreamEvent.AgEvent ag) {
                        if ("done".equals(ag.k())) {
                            BlockReducer.Document nd = BlockReducer.applyEvent(doc, ag, gapGuard);
                            if (nd != doc) { doc = nd; docChanged = true; }
                        }
                        if (!cur.sessionId().isEmpty()) flags[1] = true;
                    } else if (ev instanceof NativeStreamEvent.SubDoneEvent sub) {
                        BlockReducer.Document nd = BlockReducer.applyEvent(doc, sub, gapGuard);
                        if (nd != doc) { doc = nd; docChanged = true; }
                        if (!cur.sessionId().isEmpty()) flags[1] = true;
                    } else if (ev instanceof NativeStreamEvent.Usage u) {
                        cur = cur.withContextUsage(cur.contextUsage().withUsageEvent(
                            u.contextTokens(), u.contextWindow(), u.estimated()));
                    } else if (ev instanceof NativeStreamEvent.Compacted c) {
                        cur = cur.withContextUsage(cur.contextUsage().withCompacted(c.postTokens(), c.estimated()));
                    } else if (ev instanceof NativeStreamEvent.Compacting) {
                        cur = cur.withContextUsage(cur.contextUsage().withCompacting(true));
                    } else if (ev instanceof NativeStreamEvent.SessionMeta sm) {
                        if (!cur.sessionId().isEmpty() && cur.sessionId().equals(sm.sessionId()) && !sm.title().isEmpty()) {
                            cur = cur.withTitle(sm.title());
                        }
                    } else if (ev instanceof NativeStreamEvent.SessionGone sg) {
                        if (!cur.sessionId().isEmpty() && cur.sessionId().equals(sg.sessionId())) {
                            cur = cur.withError(NativeTheme.t("该会话已被移入回收站"));
                        }
                    }
                }
            }
            if (pendingDocEvents != null && !pendingDocEvents.isEmpty()) {
                int gapGuard = cur.hasMoreNewer() ? Math.max(1, cur.droppedFromBottom()) : cur.droppedFromBottom();
                BlockReducer.Document nd = BlockReducer.applyBatch(doc, pendingDocEvents, gapGuard);
                if (nd != doc) { doc = nd; docChanged = true; }
            }
            if (docChanged || live != cur.liveStreaming()) {
                cur = cur.withDocument(doc, live);
            }
            String finalSid = cur.sessionId();
            if (initialSid.equals(finalSid)) {
                switchedFromSid[0] = "";
                adoptedSid[0] = null;
            } else {
                switchedFromSid[0] = initialSid;
                adoptedSid[0] = finalSid.isEmpty() ? null : finalSid;
            }
            return cur;
        });
        if (listener != null && applied[0] && next.viewGen() == gen) {
            listener.onBatchApplied(gen, next, switchedFromSid[0], adoptedSid[0], flags[0], flags[1]);
        }
    }

    private static boolean canCoalescePatch(NativeStreamEvent prevEv, NativeStreamEvent curEv) {
        return prevEv instanceof NativeStreamEvent.PatchBlocks prev
            && curEv instanceof NativeStreamEvent.PatchBlocks cur
            && cur.schemaEpoch() >= prev.schemaEpoch()
            && prev.msgId().equals(cur.msgId())
            && prev.fromIndex() == 0 && cur.fromIndex() == 0
            && prev.deleteCount() > 0 && prev.deleteCount() == cur.deleteCount()
            && prev.blocks().size() == prev.deleteCount()
            && cur.blocks().size() == cur.deleteCount();
    }

    /** 合并同帧相邻且完全覆写同一槽位的 PatchBlocks（语义 100% 等价，避免 5,000 条雪崩冗余归约）。 */
    private static List<NativeStreamEvent> coalesceBatch(List<NativeStreamEvent> raw) {
        int n = raw.size();
        if (n < 2) return raw;
        List<NativeStreamEvent> out = new ArrayList<>(Math.min(n, 64));
        for (int i = 0; i < n; i++) {
            NativeStreamEvent ev = raw.get(i);
            if (!out.isEmpty() && canCoalescePatch(out.get(out.size() - 1), ev)) {
                out.set(out.size() - 1, ev);
            } else {
                out.add(ev);
            }
        }
        return out;
    }

    static boolean matchesSwitchForState(ChatState s, NativeStreamEvent.SessionSwitched sw) {
        if (s == null || sw == null || sw.sessionId().isEmpty()) return false;
        String cur = s.sessionId();
        return cur.isEmpty() ? sw.fromSessionId().isEmpty() : cur.equals(sw.fromSessionId());
    }

    static ChatState adoptSwitchedSession(ChatState s, String sid) {
        List<BlockReducer.PageSlice> collapsed = s.blocks().isEmpty()
            ? List.of()
            : List.of(new BlockReducer.PageSlice("0:0", s.blocks().size()));
        return new ChatState(s.viewGen(), sid, s.title(), s.cwd(), s.schemaEpoch(), s.blocks(), collapsed,
            s.toolResults(), "0:0", false, false, s.loadingOlder(),
            s.liveStreaming(), s.sseConnected(), s.error(), s.expandedToolIds(),
            s.blocksSeq() + 1L, s.prependSeq(), 0, s.contextUsage(),
            s.lastRunDurationMs(), s.lastRunOutputTokens(), "", false);
    }

    static ChatState adoptSessionId(ChatState s, String sid) {
        return new ChatState(s.viewGen(), sid, s.title(), s.cwd(), s.schemaEpoch(), s.blocks(), s.pages(),
            s.toolResults(), s.oldestCursor(), s.hasMoreOlder(), s.loadingInitial(), s.loadingOlder(),
            s.liveStreaming(), s.sseConnected(), s.error(), s.expandedToolIds(),
            s.blocksSeq(), s.prependSeq(), s.droppedFromBottom(), s.contextUsage(),
            s.lastRunDurationMs(), s.lastRunOutputTokens(), s.nextCursor(), s.hasMoreNewer());
    }

    private static final class DefaultFrameScheduler implements FrameScheduler {
        private final Handler ui;
        private final AtomicLong token = new AtomicLong();
        private Choreographer choreographer;
        private Choreographer.FrameCallback pendingCb;

        DefaultFrameScheduler(Handler ui) { this.ui = ui; }

        @Override public void schedule(Runnable frameTask) {
            final long myToken = token.incrementAndGet();
            ui.post(() -> {
                if (myToken != token.get()) return;
                if (choreographer == null) choreographer = Choreographer.getInstance();
                if (pendingCb != null) choreographer.removeFrameCallback(pendingCb);
                pendingCb = nanos -> { pendingCb = null; if (myToken == token.get()) frameTask.run(); };
                choreographer.postFrameCallback(pendingCb);
            });
        }

        @Override public void cancel() {
            token.incrementAndGet();
            ui.post(() -> {
                if (choreographer != null && pendingCb != null) { choreographer.removeFrameCallback(pendingCb); pendingCb = null; }
            });
        }
    }
}
