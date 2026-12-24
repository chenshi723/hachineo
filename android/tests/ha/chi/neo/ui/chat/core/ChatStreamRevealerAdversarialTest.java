package ha.chi.neo.ui.chat.core;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.MsgProseBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.TableBlock;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

/**
 * Tier-2 极端对抗性压力与竞态测试（android.jar，零设备依赖）：
 * - 虚拟 AsyncListDiffer 异步延迟提交仿真（模拟后台 DiffUtil 乱序/晚到/被新提交覆盖），
 *   严格检验 ViewHolder 类型强转零崩溃与覆盖槽回退重绑（防止 superseded commit 丢 rebind 致永久残影）；
 * - ViewType 暴风突变（Paragraph/Heading/List/Quote/Code/Table/MsgProse 同 blockId 频繁切换）；
 * - 回调重入风暴（在 Sink 回调内同步重入 onStateBlocks/snapCurrent/setOverlayCovered/reset）；
 * - 隐藏/遮挡/解绑期间 onLiveStreamingChanged 零偷跑调度、乱序/负值/回拨帧时间戳、0 高度视口防误滚；
 * - 2,000 次流式无缓存污染压测与关键代码契约验收（含 CodeBinder 流式复制最新代码、ViewTreeObserver 失效恢复）。
 */
public final class ChatStreamRevealerAdversarialTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static String readSrc(String rel) throws Exception {
        return Files.readString(Paths.get(System.getProperty("repo.root", "."), rel));
    }

    private static final class ChaosClock implements ChatStreamRevealer.FrameClock {
        ChatStreamRevealer.FrameTick pending;
        int scheduleCount;
        int cancelCount;
        long nowNs = 10_000_000_000L;

        @Override public void schedule(ChatStreamRevealer.FrameTick tick) { pending = tick; scheduleCount++; }
        @Override public void cancel() { pending = null; cancelCount++; }
        @Override public long nowNanos() { return nowNs; }

        boolean fire(long frameNs) {
            ChatStreamRevealer.FrameTick t = pending;
            if (t == null) return false;
            pending = null;
            t.onFrame(frameNs);
            return true;
        }
    }

    private static ParagraphBlock para(String id, String variant, String text) {
        return new ParagraphBlock(id, "live:adv:a0", "assistant", variant, "heading".equals(variant) ? 2 : 0,
            "list".equals(variant) ? 1 : 0, "list".equals(variant) ? "•" : "", false, text, List.of());
    }

    private static CodeBlock code(String id, String text, boolean closed) {
        return new CodeBlock(id, "live:adv:a0", "assistant", "java", text, List.of(), closed, 1, false);
    }

    private static MsgHeaderBlock head() {
        return new MsgHeaderBlock("live:adv:a0:head", "live:adv:a0", "assistant", "Antigravity", "", true);
    }

    private static MsgFooterBlock foot() {
        return new MsgFooterBlock("live:adv:a0:foot", "live:adv:a0", "assistant", "", "", false);
    }

    /**
     * 严格模拟 ChatAdapter + AsyncListDiffer 异步延迟、被覆盖取消、Overlay 覆盖槽与 ViewHolder 类型强转校验。
     * 任何时刻若向不匹配 ViewType 的 ViewHolder 绑定错误 UiBlock，立即抛 AssertionError 暴露崩溃！
     */
    private static final class VirtualAdapterHarness implements ChatStreamRevealer.Sink {
        record PendingDiff(long gen, List<UiBlock> nextList, boolean followTail) {}
        static final class VirtualHolder {
            final int viewType;
            UiBlock displayed;
            VirtualHolder(int vt, UiBlock init) { this.viewType = vt; this.displayed = init; }
        }

        List<UiBlock> differList = List.of();
        final List<VirtualHolder> holders = new ArrayList<>();
        PendingDiff pendingDiff;
        long activeGen = 1L;
        String tailOverlayId;
        UiBlock tailOverlayBlock;
        final Map<String, UiBlock> dirtyOverlays = new HashMap<>(); // mirrors ChatStreamRevealer.dirtyOverlays
        boolean smoothAllowed = true;
        boolean scrolling;
        int structuralSubmits;
        int inPlaceUpdates;
        int tailFollows;
        int totalDiffCommits;

        boolean hasPendingCommit() { return pendingDiff != null; }

        UiBlock overlayOrOriginal(UiBlock b) {
            return (b != null && tailOverlayBlock != null && b.blockId().equals(tailOverlayId))
                ? tailOverlayBlock : b;
        }

        @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks) {
            onStructuralSubmit(viewGen, blocks, false);
        }

        @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks, boolean followTail) {
            structuralSubmits++;
            tailOverlayId = null;
            tailOverlayBlock = null;
            List<UiBlock> next = blocks == null ? List.of() : List.copyOf(blocks);
            // Superseding a previous pendingDiff drops its callback (exact AsyncListDiffer mMaxScheduledGeneration behavior)
            pendingDiff = new PendingDiff(viewGen, next, followTail);
        }

        @Override public boolean onInPlaceTailUpdate(long viewGen, UiBlock tailBlock) {
            if (tailBlock == null || viewGen != activeGen) return false;
            int pos = ChatStreamRevealer.findMatchingTailPosition(differList, tailBlock);
            if (pos >= 0) {
                tailOverlayId = tailBlock.blockId();
                tailOverlayBlock = tailBlock;
                dirtyOverlays.put(tailOverlayId, tailBlock);
                // Simulate RecyclerView notifyItemChanged(pos, PAYLOAD_STREAM_REVEAL) -> binds existing ViewHolder!
                VirtualHolder vh = holders.get(pos);
                UiBlock bound = overlayOrOriginal(differList.get(pos));
                int actualVt = ChatViewTypes.viewTypeFor(bound);
                check(vh.viewType == actualVt,
                    "FATAL ClassCastException risk: ViewHolder vt=" + vh.viewType + " bound with vt=" + actualVt);
                vh.displayed = bound;
                inPlaceUpdates++;
                return true;
            }
            if (pos == ChatStreamRevealer.MATCH_NOT_FOUND && hasPendingCommit()) {
                tailOverlayId = tailBlock.blockId();
                tailOverlayBlock = tailBlock;
                dirtyOverlays.put(tailOverlayId, tailBlock);
                inPlaceUpdates++;
                return true;
            }
            tailOverlayId = null;
            tailOverlayBlock = null;
            return pos == ChatStreamRevealer.MATCH_VIEW_TYPE_MISMATCH && hasPendingCommit();
        }

        void flushPendingDiff() {
            PendingDiff pd = pendingDiff;
            if (pd == null) return;
            pendingDiff = null;
            if (pd.gen() != activeGen) return;
            List<UiBlock> prev = differList;
            List<UiBlock> next = pd.nextList();
            // Simulate DiffUtil: items with same blockId and equals(prev, next) are NOT rebound!
            Map<String, VirtualHolder> oldById = new HashMap<>();
            Map<String, UiBlock> oldBlockById = new HashMap<>();
            for (int i = 0; i < prev.size(); i++) {
                oldById.put(prev.get(i).blockId(), holders.get(i));
                oldBlockById.put(prev.get(i).blockId(), prev.get(i));
            }
            List<VirtualHolder> nextHolders = new ArrayList<>(next.size());
            for (UiBlock nb : next) {
                UiBlock eff = overlayOrOriginal(nb);
                int vt = ChatViewTypes.viewTypeFor(eff);
                UiBlock ob = oldBlockById.get(nb.blockId());
                VirtualHolder ovh = oldById.get(nb.blockId());
                if (ob != null && ovh != null && Objects.equals(ob, nb) && ovh.viewType == ChatViewTypes.viewTypeFor(nb)) {
                    // DiffUtil did NOT rebind this holder! It keeps whatever it previously displayed!
                    nextHolders.add(ovh);
                } else {
                    nextHolders.add(new VirtualHolder(vt, eff));
                }
            }
            differList = next;
            holders.clear();
            holders.addAll(nextHolders);
            totalDiffCommits++;
            List<String> rebindIds = ChatStreamRevealer.collectDirtyOverlayRebinds(prev, differList, dirtyOverlays, tailOverlayId);
            for (String rid : rebindIds) {
                for (int i = 0; i < differList.size(); i++) {
                    if (rid.equals(differList.get(i).blockId())) {
                        UiBlock eff = overlayOrOriginal(differList.get(i));
                        check(holders.get(i).viewType == ChatViewTypes.viewTypeFor(eff), "rebind viewType safe");
                        holders.get(i).displayed = eff;
                    }
                }
            }
            if (pd.followTail()) tailFollows++;
        }

        @Override public void onTailRevealed() { tailFollows++; }
        @Override public boolean isListScrolling() { return scrolling; }
        @Override public boolean isSmoothRevealAllowed() { return smoothAllowed; }
    }

    public static void main(String[] args) throws Exception {
        testSupersededAsyncSubmitAndViewTypeStorm();
        testReentrancyAndLifecycleChaos();
        testHiddenDetachedOnLiveStreamingChangedZeroSchedule();
        testTimestampChaosAndViewportZeroGuard();
        testStreamingCacheZeroPollutionStress();
        testHardenedWiringContracts();
        System.out.println("PASS ChatStreamRevealerAdversarialTest (" + passed + " assertions)");
    }

    private static void testSupersededAsyncSubmitAndViewTypeStorm() {
        ChaosClock clock = new ChaosClock();
        VirtualAdapterHarness harness = new VirtualAdapterHarness();
        ChatStreamRevealer rev = new ChatStreamRevealer(harness, clock);

        // Baseline: [head, b0("Hello")]
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello")), true, true);
        harness.flushPendingDiff();
        check(harness.holders.size() == 2, "baseline committed");

        // Grow b0 -> overlay advances holder[1] past "Hello" without structural submit
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello world this is a long streaming line")), true, false);
        long t = 11_000_000_000L;
        for (int i = 0; i < 4 && clock.pending != null; i++) {
            t += 12_000_000L;
            clock.fire(t);
        }
        check(harness.inPlaceUpdates > 0 && ((ParagraphBlock) harness.holders.get(1).displayed).text().length() > 5,
            "holder[1] displays transient overlay text longer than differ's 'Hello'");

        // Submit #1: markdown collapse reverts b0 back to EXACT "Hello" (matching differList!) -> pendingDiff #1 has rebindId="b0"
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello")), true, false);
        check(harness.hasPendingCommit(), "revert submit #1 is in flight");

        // BEFORE submit #1's AsyncListDiffer returns, submit #2 arrives (adds ToolGroup, keeping b0="Hello") -> supersedes #1!
        ToolGroupBlock tg = new ToolGroupBlock("tg0", "live:adv:a0", "assistant", "running", "1 tool", "running", false, List.of());
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello"), tg), true, false);
        harness.flushPendingDiff();
        check("Hello".equals(((ParagraphBlock) harness.holders.get(1).displayed).text()),
            "superseded commit still clears stale overlay on holder[1]");

        // Even nastier race: intermediate Submit #1 DIFFERS from differList (completes b0 & starts b1 -> clears tailOverlay),
        // then Submit #2 supersedes #1 BEFORE #1 lands and REVERTS b0 back to differList's exact "Hello"!
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello")), true, true);
        harness.flushPendingDiff();
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello world intermediate race text")), true, false);
        for (int i = 0; i < 4 && clock.pending != null; i++) {
            t += 12_000_000L;
            clock.fire(t);
        }
        check(((ParagraphBlock) harness.holders.get(1).displayed).text().length() > 5,
            "precondition: holder[1] displays overlay text before intermediate submit");
        // Submit #1: b0 completes to "Hello world intermediate race text" + appends b1 -> DIFFERS from differList ("Hello")!
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello world intermediate race text"), para("b1", "body", "Next")), true, true);
        check(harness.tailOverlayId == null && harness.hasPendingCommit(), "intermediate submit #1 cleared overlay and is in flight");
        // Submit #2 supersedes #1 BEFORE #1 finishes, reverting b0 back to "Hello" (identical to differList!)
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "Hello")), true, true);
        harness.flushPendingDiff();
        check("Hello".equals(((ParagraphBlock) harness.holders.get(1).displayed).text()),
            "dirtyOverlays clears stale overlay even when superseded intermediate submit differed from differList");

        // ViewType storm: mutate same blockId "s0" across Paragraph(body)/Heading/List/Quote/Code/Table/MsgProse with delayed diffs!
        Random rng = new Random(0x5702A1L);
        UiBlock[] shapes = {
            para("s0", "body", "Body paragraph with plenty of characters to animate smoothly over frames."),
            para("s0", "heading", "Heading line with plenty of characters to animate smoothly over frames."),
            para("s0", "list", "List item with plenty of characters to animate smoothly over frames."),
            para("s0", "quote", "Quote block with plenty of characters to animate smoothly over frames."),
            code("s0", "public class X {\n  int a = 1;\n  int b = 2;\n  int c = 3;\n}", false),
            new TableBlock("s0", "live:adv:a0", "assistant", List.of("A"), List.of(List.of("1")), List.of("left")),
            new MsgProseBlock("s0", "live:adv:a0", "assistant", "Merged prose paragraph one.\n\nParagraph two streaming.", List.of()),
        };
        for (int step = 0; step < 200; step++) {
            int act = rng.nextInt(3);
            if (act == 0) {
                UiBlock chosen = shapes[rng.nextInt(shapes.length)];
                rev.onStateBlocks(1L, List.of(head(), chosen), rng.nextBoolean(), rng.nextInt(15) == 0);
            } else if (act == 1 && clock.pending != null) {
                t += (7 + rng.nextInt(25)) * 1_000_000L;
                clock.fire(t);
            } else {
                harness.flushPendingDiff();
            }
        }
        // Final convergence: submit final list, drain clock & flush diff -> every holder must match authoritative target!
        List<UiBlock> finalList = List.of(head(), para("s0", "body", "Final settled text after storm."), foot());
        rev.onStateBlocks(1L, finalList, false, false);
        for (int i = 0; i < 300 && (clock.pending != null || harness.hasPendingCommit()); i++) {
            harness.flushPendingDiff();
            if (clock.pending != null) { t += 16_000_000L; clock.fire(t); }
        }
        harness.flushPendingDiff();
        check(!rev.isActive() && clock.pending == null, "converges cleanly after ViewType storm");
        check(harness.holders.size() == 3
            && "Final settled text after storm.".equals(((ParagraphBlock) harness.holders.get(1).displayed).text()),
            "every ViewHolder displays exact final authoritative text after ViewType storm");
    }

    private static void testReentrancyAndLifecycleChaos() {
        ChaosClock clock = new ChaosClock();
        ChatStreamRevealer[] holder = new ChatStreamRevealer[1];
        int[] mode = { 0 }; // 1=re-enter onStateBlocks, 2=cover overlay, 3=reset, 4=snap
        int[] submits = { 0 };
        int[] inPlaces = { 0 };
        ChatStreamRevealer.Sink sink = new ChatStreamRevealer.Sink() {
            @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks) { onStructuralSubmit(viewGen, blocks, false); }
            @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks, boolean followTail) {
                submits[0]++;
                int m = mode[0];
                if (m != 0) {
                    mode[0] = 0;
                    if (m == 1) holder[0].onStateBlocks(viewGen, List.of(head(), para("b0", "body", "Re-entrant updated text that is even longer!")), true, false);
                    else if (m == 2) holder[0].setOverlayCovered(true, viewGen);
                    else if (m == 3) holder[0].reset();
                    else if (m == 4) holder[0].snapCurrent(viewGen);
                }
            }
            @Override public boolean onInPlaceTailUpdate(long viewGen, UiBlock tailBlock) {
                inPlaces[0]++;
                int m = mode[0];
                if (m != 0) {
                    mode[0] = 0;
                    if (m == 1) holder[0].onStateBlocks(viewGen, List.of(head(), para("b0", "body", "Re-entrant during in-place update with extra text!!")), true, false);
                    else if (m == 2) holder[0].setOverlayCovered(true, viewGen);
                    else if (m == 3) holder[0].reset();
                    else if (m == 4) holder[0].snapCurrent(viewGen);
                }
                return true;
            }
            @Override public void onTailRevealed() {}
            @Override public boolean isListScrolling() { return false; }
            @Override public boolean isSmoothRevealAllowed() { return true; }
        };
        ChatStreamRevealer rev = new ChatStreamRevealer(sink, clock);
        holder[0] = rev;

        // 1) Re-entrant setOverlayCovered(true) inside in-place update during Choreographer frame -> MUST NOT reschedule clock!
        rev.onStateBlocks(1L, List.of(head()), true, true);
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "A".repeat(120))), true, false);
        mode[0] = 2;
        clock.fire(12_000_000_000L);
        check(!rev.isActive() && !rev.isFrameScheduled() && clock.pending == null,
            "re-entrant setOverlayCovered(true) stops frame loop with 0 residual frames");

        // 2) Uncover + re-entrant reset() inside in-place update -> MUST NOT reschedule clock!
        rev.setOverlayCovered(false, 1L);
        rev.onStateBlocks(1L, List.of(head()), true, true);
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "B".repeat(120))), true, false);
        mode[0] = 3;
        clock.fire(13_000_000_000L);
        check(!rev.isActive() && !rev.isFrameScheduled() && clock.pending == null,
            "re-entrant reset() stops frame loop with 0 residual frames");

        // 3) Re-entrant onStateBlocks inside in-place update -> schedules at most 1 frame (no double schedule)
        rev.onStateBlocks(2L, List.of(head()), true, true);
        rev.onStateBlocks(2L, List.of(head(), para("b0", "body", "C".repeat(120))), true, false);
        int schedBefore = clock.scheduleCount;
        mode[0] = 1;
        clock.fire(14_000_000_000L);
        check(clock.scheduleCount == schedBefore + 1 && rev.isFrameScheduled(),
            "re-entrant onStateBlocks schedules exactly 1 frame (delta=" + (clock.scheduleCount - schedBefore) + ")");

        // 4) Re-entrant onStateBlocks inside baseline snap's dispatchResult (outer res.needMoreFrames() == false)
        //    MUST NOT cancel the inner active Choreographer frame!
        mode[0] = 1;
        rev.onStateBlocks(3L, List.of(head()), true, true);
        check(rev.isActive() && rev.isFrameScheduled() && clock.pending != null,
            "re-entrant onStateBlocks inside baseline snap keeps active Choreographer loop alive");
        long rt = 15_000_000_000L;
        for (int i = 0; i < 120 && clock.pending != null; i++) {
            rt += 16_000_000L;
            clock.fire(rt);
        }
        check(!rev.isActive() && clock.pending == null, "re-entrant baseline snap stream drains cleanly to completion");

        // 5) View becomes ineligible (isSmoothRevealAllowed flips false) DURING onStateBlocks dispatchResult -> snaps immediately with 0 frames!
        ChaosClock hideClk = new ChaosClock();
        boolean[] hideAllowed = { true };
        ChatStreamRevealer[] hideRev = new ChatStreamRevealer[1];
        ChatStreamRevealer hRev = new ChatStreamRevealer(new ChatStreamRevealer.Sink() {
            @Override public void onStructuralSubmit(long g, List<UiBlock> b) {
                if (b.size() == 2) hideAllowed[0] = false;
            }
            @Override public boolean onInPlaceTailUpdate(long g, UiBlock tb) { return true; }
            @Override public void onTailRevealed() {}
            @Override public boolean isListScrolling() { return false; }
            @Override public boolean isSmoothRevealAllowed() { return hideAllowed[0]; }
        }, hideClk);
        hideRev[0] = hRev;
        hRev.onStateBlocks(1L, List.of(head()), true, true);
        hRev.onStateBlocks(1L, List.of(head(), para("b0", "body", "H".repeat(120))), true, false);
        check(!hRev.isActive() && !hRev.isFrameScheduled() && hideClk.pending == null,
            "view becoming ineligible during onStateBlocks dispatchResult snaps immediately without scheduling frames");
    }

    private static void testHiddenDetachedOnLiveStreamingChangedZeroSchedule() {
        ChaosClock clock = new ChaosClock();
        boolean[] allowed = { true };
        int[] submits = { 0 };
        ChatStreamRevealer.Sink sink = new ChatStreamRevealer.Sink() {
            @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks) { submits[0]++; }
            @Override public boolean onInPlaceTailUpdate(long viewGen, UiBlock tailBlock) { return true; }
            @Override public void onTailRevealed() {}
            @Override public boolean isListScrolling() { return false; }
            @Override public boolean isSmoothRevealAllowed() { return allowed[0]; }
        };
        ChatStreamRevealer rev = new ChatStreamRevealer(sink, clock);
        rev.onStateBlocks(1L, List.of(head()), true, true);
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "D".repeat(160))), true, false);
        check(rev.isActive() && clock.pending != null, "active before detach/hide");

        // Simulate view becoming detached/hidden and cancel() stopping clock (as in onDetached)
        allowed[0] = false;
        rev.cancel();
        check(clock.pending == null, "clock cancelled");
        int schedBefore = clock.scheduleCount;

        // Now run_end fires onLiveStreamingChanged(false) while hidden/detached -> MUST NOT schedule Choreographer!
        rev.onLiveStreamingChanged(false);
        check(clock.pending == null && !rev.isFrameScheduled() && clock.scheduleCount == schedBefore,
            "onLiveStreamingChanged while hidden/detached MUST NOT schedule any Choreographer frame");
        check(!rev.isActive(), "snaps authoritative target instead of leaving plan dangling");
    }

    private static void testTimestampChaosAndViewportZeroGuard() {
        ChaosClock clock = new ChaosClock();
        int[] inPlaces = { 0 };
        ChatStreamRevealer.Sink sink = new ChatStreamRevealer.Sink() {
            @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks) {}
            @Override public boolean onInPlaceTailUpdate(long viewGen, UiBlock tailBlock) { inPlaces[0]++; return true; }
            @Override public void onTailRevealed() {}
            @Override public boolean isListScrolling() { return false; }
            @Override public boolean isSmoothRevealAllowed() { return true; }
        };
        ChatStreamRevealer rev = new ChatStreamRevealer(sink, clock);
        rev.onStateBlocks(1L, List.of(head()), true, true);
        rev.onStateBlocks(1L, List.of(head(), para("b0", "body", "E".repeat(300))), true, false);

        // Adversarial timestamps: 0, negative, backwards, duplicate, huge jump
        long[] wildNs = { 0L, -5_000_000L, 100_000_000L, 50_000_000L, 50_000_000L, Long.MAX_VALUE - 10L, 1_000_000L };
        for (long ns : wildNs) {
            if (clock.pending != null) clock.fire(ns);
        }
        long ns = 20_000_000_000L;
        int guard = 0;
        while (clock.pending != null && guard++ < 200) {
            ns += 16_000_000L;
            clock.fire(ns);
        }
        check(!rev.isActive() && clock.pending == null, "converges cleanly after adversarial frame timestamps");

        // Zero / negative viewportHeight guard
        check(ChatStreamRevealer.computeTailOverflowPx(500, 0, 48) == 0, "viewportHeight=0 -> 0 overflow");
        check(ChatStreamRevealer.computeTailOverflowPx(500, -100, 48) == 0, "negative viewportHeight -> 0 overflow");
        check(ChatStreamRevealer.computeTailOverflowPx(1000, 900, 48) == 148, "normal overflow still exact");
    }

    private static void testStreamingCacheZeroPollutionStress() {
        RichTextFormatter.clearCacheForTest();
        for (int i = 1; i <= 2000; i++) {
            String s = "Streaming prefix #" + i + " 你好世界";
            RichTextFormatter.Built b = RichTextFormatter.format(s, List.of(), null, 0, false, false);
            check(s.equals(b.text().toString()), "streaming format #" + i + " preserves exact text");
        }
        check(RichTextFormatter.cacheSizeForTest() == 0 && RichTextFormatter.plainCacheSizeForTest() == 0,
            "2,000 streaming format calls write 0 entries to CACHE and PLAIN_LH_CACHE");
    }

    private static void testHardenedWiringContracts() throws Exception {
        String codeBinder = readSrc("android/java/ha/chi/neo/ui/chat/blocks/CodeBinder.java");
        String codeView = readSrc("android/java/ha/chi/neo/ui/widgets/CodeBlockView.java");
        String adapter = readSrc("android/java/ha/chi/neo/ui/chat/core/ChatAdapter.java");
        String layoutHelper = readSrc("android/java/ha/chi/neo/ui/shell/NativeChatLayoutHelper.java");
        String revealer = readSrc("android/java/ha/chi/neo/ui/chat/core/ChatStreamRevealer.java");

        check(codeView.contains("public CodeBlock currentBlock()") && codeBinder.contains("view.currentBlock()"),
            "CodeBinder reads latest bound CodeBlock on copy so mid-stream copy never copies stale initial prefix");
        check(codeView.contains("boundBlockId = \"\"") && codeView.contains("boundBlock == null || boundTheme != theme"),
            "CodeBlockView clears boundBlockId on recycle and guards bindStreaming against recycled null callbacks");
        check(adapter.contains("flushOverlayRebindsAfterCommit") && revealer.contains("collectDirtyOverlayRebinds"),
            "ChatAdapter + ChatStreamRevealer track dirtyOverlays across superseded intermediate commits");
        check(adapter.contains("streamRevealer.reset();") && !adapter.contains("streamRevealer.cancel();\n        streamRevealer.clearOverlay();"),
            "ChatAdapter.detachStore resets streamRevealer baseline cleanly");
        check(!adapter.contains("} else if (forceSnap && streamRevealer.isActive())"),
            "ChatAdapter handles cwdChanged and forceSnap independently in sameCore path");
        check(layoutHelper.contains("tailFollowVto == null || !tailFollowVto.isAlive()")
            && layoutHelper.contains("fallbackScrollBottomTask"),
            "NativeChatLayoutHelper recovers dead ViewTreeObserver and guards fallback scroll against destroy()");
        check(revealer.contains("rv.getHeight() <= 0") && revealer.contains("syncFrameLoopAfterDispatch()"),
            "ChatStreamRevealer guards 0-height RecyclerView and uses live plan.isActive() after re-entrant dispatch");
    }
}
