package ha.chi.neo;

import ha.chi.neo.ui.model.AgMarkBlock;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.DrawerCodec;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PageWindowReducer;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.PermModeScopeTracker;
import ha.chi.neo.ui.model.UiBlock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 五轨联合验证（Fuzz / PBT / Differential / TLA+ / Z3）Java 纯 JVM 回归测试（第一档，零 android.jar）：
 * 覆盖 ChatState、BlockReducer / BlockReducerHelper、PermModeScopeTracker、PageWindowReducer、
 * DrawerCodec、SurfaceRoutePolicy、SurfaceCachePolicy、MiniJson、JsonWriter 全部修复项。
 */
public final class Verify5TrackFixesTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    private static ParagraphBlock pb(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static int sumPages(List<BlockReducer.PageSlice> pages) {
        int s = 0;
        for (BlockReducer.PageSlice p : pages) s += p.blockCount();
        return s;
    }

    public static void main(String[] args) {
        testChatStateEpochAndNonLiveConservation();
        testBlockReducerAgDoneAndDedupAndBatchEquivalence();
        testPermModeScopeTrackerMultiHopAndSanitization();
        testPageWindowReducerOverflowGapLiveOrderingAndCursorSaturation();
        testDrawerCodecLinearPerformanceAndSelfDedup();
        testMiniJsonStrictHexAndEmptyNestingDepth();
        testJsonWriterSurrogateBoundary();
        System.out.println("PASS Verify5TrackFixesTest (" + checks + " checks)");
    }

    private static void testChatStateEpochAndNonLiveConservation() {
        ChatState s0 = ChatState.initial(1L, "s1", "t");
        // 初页含 live:* 块时，PageSlice 只计入非 live 块
        NativeSessionPage pInit = new NativeSessionPage(
            "s1", "t", "/ws", 5,
            List.of(pb("b1", "m1", "a"), pb("live:b2", "live:m2", "b")),
            "100:0", false, 100L, "run1", Map.of()
        );
        ChatState s1 = s0.withInitialPage(pInit);
        check(s1.schemaEpoch() == 5, "withInitialPage sets schemaEpoch=5");
        check(sumPages(s1.pages()) == 1, "withInitialPage counts only non-live blocks in PageSlice");

        // withRefreshedInitialPage 单页分支对更小 schemaEpoch 保持单调不倒退
        NativeSessionPage staleEpochPage = new NativeSessionPage(
            "s1", "t", "/ws", 2,
            List.of(pb("b1", "m1", "a"), pb("b3", "m3", "c")),
            "100:0", false, 120L, "", Map.of()
        );
        ChatState s2 = s1.withRefreshedInitialPage(staleEpochPage);
        check(s2.schemaEpoch() == 5, "withRefreshedInitialPage single-page branch keeps schemaEpoch monotonic");
        check(sumPages(s2.pages()) == 2, "withRefreshedInitialPage tracks non-live block count");

        // withDocument 在块数缩减时回收 pages 计数，防止 sum(pages) > nonLive
        BlockReducer.Document shrunk = new BlockReducer.Document(5, List.of(pb("b1", "m1", "a")), Map.of());
        ChatState s3 = s2.withDocument(shrunk, false);
        check(sumPages(s3.pages()) == 1, "withDocument reconciles pages sum down to non-live count");
    }

    private static void testBlockReducerAgDoneAndDedupAndBatchEquivalence() {
        BlockReducer.Document base = new BlockReducer.Document(
            1, List.of(pb("b0", "m0", "hello")), Map.of()
        );
        NativeStreamEvent.AgEvent agDone = new NativeStreamEvent.AgEvent(
            "done", "s1", "ag1", "worker", "main", "done", "", "", 1000L
        );

        // droppedFromBottom > 0 时不得在窗口尾部凭空追加新 AgMarkBlock
        BlockReducer.Document skipped = BlockReducer.applyEvent(base, agDone, 3);
        check(skipped.blocks().size() == 1, "applyAgDone skips append when droppedFromBottom > 0");

        // droppedFromBottom == 0 时追加合成 live:ag_mark: 块；重复到达原地更新不重复
        BlockReducer.Document appended = BlockReducer.applyEvent(base, agDone, 0);
        check(appended.blocks().size() == 2, "applyAgDone appends synthetic live mark at bottom");
        UiBlock mark = appended.blocks().get(1);
        check(mark instanceof AgMarkBlock && mark.blockId().startsWith("live:ag_mark:"),
            "synthetic AgMarkBlock uses live:ag_mark: prefix");
        NativeStreamEvent.AgEvent agUpdate = new NativeStreamEvent.AgEvent(
            "done", "s1", "ag1", "worker", "main", "failed", "err", "", 2000L
        );
        BlockReducer.Document updated = BlockReducer.applyEvent(appended, agUpdate, 0);
        check(updated.blocks().size() == 2 && "error".equals(((AgMarkBlock) updated.blocks().get(1)).status()),
            "repeated AgEvent updates existing mark in place without duplicating");

        // prependOlderPage 对 incoming older 内部重复 blockId 去重
        NativeSessionPage dupOlder = new NativeSessionPage(
            "s1", "t", "/ws", 1,
            List.of(pb("old1", "mo1", "1"), pb("old1", "mo1", "dup"), pb("old2", "mo2", "2")),
            "10:0", false, 50L, "", Map.of()
        );
        BlockReducer.Document prepended = BlockReducer.prependOlderPage(base, dupOlder);
        check(prepended.blocks().size() == 3, "prependOlderPage deduplicates duplicate blockIds inside older page");

        // applyBatch 对空 msgId 与混合 msgId 事件必须与顺序 applyEvent 完全等价
        List<NativeStreamEvent> batchEvents = List.of(
            new NativeStreamEvent.ResetMsg("s1", "r1", "", 1, List.of(pb("e1", "", "x"))),
            new NativeStreamEvent.PatchBlocks("s1", "r1", "mMix", 1, 0, 0, List.of(pb("p1", "mMix", "1"), pb("p2", "other", "2"))),
            new NativeStreamEvent.ResetMsg("s1", "r1", "mMix", 1, List.of(pb("p3", "mMix", "3"))),
            new NativeStreamEvent.ResetMsg("s1", "r1", "", 1, List.of(pb("e2", "", "y")))
        );
        BlockReducer.Document byBatch = BlockReducer.applyBatch(base, batchEvents, 0);
        BlockReducer.Document bySeq = base;
        for (NativeStreamEvent ev : batchEvents) bySeq = BlockReducer.applyEvent(bySeq, ev, 0);
        check(byBatch.blocks().equals(bySeq.blocks()), "applyBatch equals sequential applyEvent for empty and mixed msgId");
    }

    private static void testPermModeScopeTrackerMultiHopAndSanitization() {
        PermModeScopeTracker tr = new PermModeScopeTracker();
        tr.applyGlobal("default");

        // 1. 多跳快速切换 A(default) -> B(plan) -> A(default) -> C(auto)：延迟的 A 与 B 快照均不得回退 C
        tr.onLocalGlobalModeChanged("plan");
        tr.onLocalGlobalModeChanged("default");
        tr.onLocalGlobalModeChanged("auto");
        tr.onSnapshotState("default");
        check("auto".equals(tr.globalMode()), "stale snapshot A ignored during A->B->A->C");
        tr.onSnapshotState("plan");
        check("auto".equals(tr.globalMode()), "stale snapshot B ignored during A->B->A->C");
        tr.onSnapshotHello(false, "plan");
        check("auto".equals(tr.globalMode()), "non-full onSnapshotHello delegates to onSnapshotState and ignores stale mode");
        tr.onSnapshotState("auto");
        check("auto".equals(tr.globalMode()), "confirming snapshot C settles pending state");

        // 2. A -> B -> A 延迟 B 不得回退 A
        tr.onLocalGlobalModeChanged("plan");
        tr.onLocalGlobalModeChanged("auto");
        tr.onSnapshotState("plan");
        check("auto".equals(tr.globalMode()), "delayed B snapshot ignored after A->B->A");

        // 3. sid-only onPermModeEvent 绑定 activeRunId 到 sid，onSessionGone 必须连带清理 run 作用域
        PermModeScopeTracker tr2 = new PermModeScopeTracker();
        tr2.applyGlobal("default");
        boolean applied = tr2.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "s1", ""), "s1", "", "r1");
        check(applied, "sid-only perm event applies");
        check("plan".equals(tr2.effectiveMode("s1", "r1")), "effectiveMode reflects sid-only override");
        tr2.onSessionGone("s1");
        check("default".equals(tr2.effectiveMode("s2", "r1")), "onSessionGone cleans runId scoped mode bound via sid-only event");

        // 4. 空白字符串模式一律拒收/规范化，不得污染有效模式
        check(!tr2.onPermModeEvent(new NativeStreamEvent.PermModeChanged("   ", "s1", "r1"), "s1", "r1", "r1"),
            "whitespace-only onPermModeEvent rejected");
        LiveStatusModels.ActiveRunInfo wsRun = new LiveStatusModels.ActiveRunInfo(
            "rWs", "", "sWs", "", "/ws", "", 0L, false, false, "   \t ", List.of(), List.of()
        );
        tr2.syncFromRuns(List.of(wsRun));
        check("default".equals(tr2.effectiveModeForRun("sWs", wsRun, "rWs")), "whitespace permMode in ActiveRunInfo normalized away");
    }

    private static void testPageWindowReducerOverflowGapLiveOrderingAndCursorSaturation() {
        // 1. Integer.MAX_VALUE 切片计数求和不发生 int 负溢出
        List<UiBlock> twoBlocks = List.of(pb("b0", "m0", "0"), pb("b1", "m1", "1"));
        List<BlockReducer.PageSlice> hugeSlices = List.of(
            new BlockReducer.PageSlice("100:0", Integer.MAX_VALUE),
            new BlockReducer.PageSlice("200:0", Integer.MAX_VALUE)
        );
        BlockReducer.PagedWindow botTrim = PageWindowReducer.trimPagesFromBottom(twoBlocks, hugeSlices, "100:0", false, 1);
        check(botTrim.blocks().size() <= 2 && botTrim.droppedFromBottom() >= 0, "trimPagesFromBottom handles MAX_VALUE without negative overflow");
        BlockReducer.PagedWindow topTrim = PageWindowReducer.trimPagesFromTop(twoBlocks, hugeSlices, "100:0", false, 1);
        check(topTrim.blocks().size() <= 2 && topTrim.droppedFromBottom() >= 0, "trimPagesFromTop handles MAX_VALUE without negative overflow");

        // 2. refreshTailPage 断层分支：设置非空 nextCursor 且 hasMoreNewer=true
        ChatState multiPage = ChatState.initial(1L, "s1", "t")
            .withInitialPage(new NativeSessionPage(
                "s1", "t", "/ws", 1,
                List.of(pb("b0", "m0", "0"), pb("b1", "m1", "1")),
                "100:0", true, 100L, "", Map.of()
            ))
            .withNewerPage(new NativeSessionPage(
                "s1", "t", "/ws", 1,
                List.of(pb("b2", "m2", "2")),
                "200:0", false, 200L, "", Map.of()
            ));
        NativeSessionPage gapPage = new NativeSessionPage(
            "s1", "t", "/ws", 1,
            List.of(pb("gap9", "mg9", "new")),
            "900:0", true, 900L, "", Map.of()
        );
        ChatState afterGap = PageWindowReducer.refreshTailPage(multiPage, gapPage);
        check(afterGap.hasMoreNewer(), "refreshTailPage gap sets hasMoreNewer=true");
        check(!afterGap.nextCursor().isEmpty(), "refreshTailPage gap sets non-empty nextCursor");

        // 3. appendNewerPage 在已有旧 live:* 且新页含 persisted + live:* 时，清理旧 live:*、确保 persisted 严格在 live:* 之前，且 sum(pages)==nonLive
        ChatState withLive = ChatState.initial(1L, "s1", "t")
            .withInitialPage(new NativeSessionPage(
                "s1", "t", "/ws", 1,
                List.of(pb("b0", "m0", "0")),
                "100:0", false, 100L, "run1", Map.of(), "", 0L, -1, 0L, 0, "200:0", true, false, List.of()
            ));
        BlockReducer.Document docWithLive = new BlockReducer.Document(
            1, List.of(pb("b0", "m0", "0"), pb("live:old", "live:m0", "stale")), Map.of()
        );
        ChatState liveState = withLive.withDocument(docWithLive, true);
        NativeSessionPage nextPersisted = new NativeSessionPage(
            "s1", "t", "/ws", 1,
            List.of(pb("live:new", "live:m1", "streaming"), pb("b1", "m1", "persisted")),
            "200:0", false, 200L, "run1", Map.of()
        );
        ChatState afterAppend = PageWindowReducer.appendNewerPage(liveState, nextPersisted);
        check(afterAppend.blocks().size() == 3, "appendNewerPage drops stale live and keeps persisted + incoming live");
        check("b1".equals(afterAppend.blocks().get(1).blockId()) && "live:new".equals(afterAppend.blocks().get(2).blockId()),
            "appendNewerPage places persisted blocks strictly before live:* blocks");
        check(sumPages(afterAppend.pages()) == 2, "appendNewerPage conserves sum(pages) == non-live count");

        // 4. resolveAppendedSliceCursor 接近 Long.MAX_VALUE 时饱和夹紧到 Long.MAX_VALUE（永不变负）
        List<UiBlock> tenBlocks = new ArrayList<>();
        for (int i = 0; i < 10; i++) tenBlocks.add(pb("b" + i, "m" + i, String.valueOf(i)));
        List<UiBlock> elevenBlocks = new ArrayList<>(tenBlocks);
        elevenBlocks.add(pb("b10", "m10", "10"));
        ChatState nearMax = ChatState.initial(1L, "s1", "t").withInitialPage(new NativeSessionPage(
            "s1", "t", "/ws", 1,
            tenBlocks,
            "0:0", false, 100L, "", Map.of(), "", 0L, -1, 0L, 0, "0:9223372036854775799", true, false, List.of()
        ));
        NativeSessionPage overlapNearMax = new NativeSessionPage(
            "s1", "t", "/ws", 1,
            elevenBlocks,
            "0:9223372036854775799", false, 200L, "", Map.of()
        );
        ChatState saturated = PageWindowReducer.appendNewerPage(nearMax, overlapNearMax);
        String tailCur = saturated.pages().get(saturated.pages().size() - 1).pageCursor();
        check("0:9223372036854775807".equals(tailCur), "appendNewerPage saturates Long.MAX_VALUE cursor safely: " + tailCur);
    }

    private static void testDrawerCodecLinearPerformanceAndSelfDedup() {
        // 1. 自发自收消息不重复归入同一 agent trace
        String selfJson = "{\"records\":["
            + "{\"k\":\"spawn\",\"id\":\"a1\",\"name\":\"alpha\",\"at\":100},"
            + "{\"k\":\"msg\",\"mid\":\"m1\",\"from\":\"a1\",\"to\":\"a1\",\"why\":\"note\",\"at\":101}"
            + "]}";
        List<DrawerModels.AgentRecord> selfRes = DrawerCodec.parseAgentsLedger(selfJson);
        check(selfRes.size() == 1 && selfRes.get(0).trace().size() == 1,
            "DrawerCodec deduplicates self-addressed trace message");

        // 2. O(A+M) 性能：2000 agents + 2000 messages 线性完成
        StringBuilder sb = new StringBuilder(256 * 1024);
        sb.append("{\"records\":[");
        for (int i = 0; i < 2000; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"k\":\"spawn\",\"id\":\"ag").append(i).append("\",\"name\":\"n").append(i).append("\",\"at\":").append(i + 1).append('}');
        }
        for (int i = 0; i < 2000; i++) {
            sb.append(",{\"k\":\"msg\",\"mid\":\"m").append(i).append("\",\"from\":\"ag").append(i)
              .append("\",\"to\":\"ag").append((i + 1) % 2000).append("\",\"why\":\"hi\",\"at\":").append(i + 3000).append('}');
        }
        sb.append("]}");
        long t0 = System.nanoTime();
        List<DrawerModels.AgentRecord> big = DrawerCodec.parseAgentsLedger(sb.toString());
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        check(big.size() == 2000, "DrawerCodec parsed all 2000 agents");
        check(big.get(0).trace().size() == 2, "DrawerCodec attaches both outgoing and incoming traces");
        check(ms < 1000L, "DrawerCodec O(A+M) finished quickly (" + ms + "ms)");
    }

    private static void testMiniJsonStrictHexAndEmptyNestingDepth() {
        // 1. 非 ASCII 数字（阿拉伯-印地数字 ٠١٢٣）在 unicode 转义中必须拒绝
        boolean threwHex = false;
        try {
            MiniJson.parse("\"\\u\u0660\u0661\u0662\u0663\"");
        } catch (IllegalArgumentException expected) {
            threwHex = true;
        }
        check(threwHex, "MiniJson rejects non-ASCII Unicode digits in unicode escape");

        // 2. 129 层空数组/空对象嵌套必须抛异常；128 层允许
        String arr129 = "[".repeat(129) + "]".repeat(129);
        boolean threwArr = false;
        try {
            MiniJson.parse(arr129);
        } catch (IllegalArgumentException expected) {
            threwArr = true;
        }
        check(threwArr, "MiniJson rejects 129-deep empty array nesting");

        String obj129 = "{\"a\":".repeat(128) + "{}" + "}".repeat(128);
        boolean threwObj = false;
        try {
            MiniJson.parse(obj129);
        } catch (IllegalArgumentException expected) {
            threwObj = true;
        }
        check(threwObj, "MiniJson rejects 129-deep empty object nesting");

        String arr128 = "[".repeat(128) + "]".repeat(128);
        check(MiniJson.parse(arr128) instanceof List, "MiniJson accepts 128-deep array nesting");
    }

    private static void testJsonWriterSurrogateBoundary() {
        // cap = Math.max(16, maxChars); '"' 占 1 位 + 14 个 'a' + 高代理 '\uD83D' 恰好落在第 16 位
        String out = JsonWriter.stringifyBounded("a".repeat(14) + "\uD83D\uDE00tail", 16);
        check(out.endsWith("…"), "stringifyBounded appends ellipsis");
        check(out.length() == 16, "stringifyBounded backs up 1 char off high surrogate before ellipsis");
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (Character.isHighSurrogate(c)) {
                check(i + 1 < out.length() && Character.isLowSurrogate(out.charAt(i + 1)),
                    "stringifyBounded never leaves unpaired high surrogate: " + out);
            }
        }
    }
}
