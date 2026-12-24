package ha.chi.neo;

import ha.chi.neo.ui.model.BlockCodec;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PageWindowReducer;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.StreamEventCodec;

import java.util.Collections;
import java.util.List;

/**
 * 纯 JVM（Tier-1，零 android.* 依赖）上下文压缩四态模型与解码/归约回归测试：
 * 覆盖全新会话（NONE）、真实用量（ACTUAL）、压缩后估算（ESTIMATED）、压缩后未知（UNKNOWN_AFTER_COMPACT），
 * 以及 BlockCodec、StreamEventCodec、ChatState 与 PageWindowReducer 全链路一致性。
 */
public final class ContextUsageCompactionTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ParagraphBlock para(String id, String text) {
        return new ParagraphBlock(id, "m-" + id, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static NativeSessionPage makePage(
        List<ha.chi.neo.ui.model.UiBlock> blocks, String cursor, String liveRunId,
        int ctxTokens, boolean ctxCleared, boolean ctxEst, boolean ctxUnk
    ) {
        return new NativeSessionPage(
            "s-cmp", "Cmp", "/w", 1, blocks, cursor, false,
            1L, liveRunId, Collections.emptyMap(), "boot1", 10L,
            ctxTokens, 0L, 0, "", false, false, List.of(),
            ctxCleared, ctxEst, ctxUnk
        );
    }

    public static void main(String[] args) {
        testFourStateModelTransitions();
        testBlockCodecFourStates();
        testStreamEventCodecFourStates();
        testChatStateAndPageWindowReducer();
        System.out.println("PASS ContextUsageCompactionTest (" + passed + " assertions)");
    }

    private static void testFourStateModelTransitions() {
        // 1. 全新空会话（-1 tokens，有压缩线）→ NONE，非 unknownAfterCompact
        ContextUsageState fresh = new ContextUsageState(-1, 200_000, 163_000, false);
        check(fresh.usageSource() == ContextUsageState.UsageSource.NONE, "fresh session usageSource is NONE");
        check(!fresh.estimated() && !fresh.unknownAfterCompact(), "fresh session is neither estimated nor unknownAfterCompact");
        check(!fresh.hasBarData() && fresh.hasDisplayData() && fresh.percent() == -1,
            "fresh session hasDisplayData=true, hasBarData=false, percent=-1");

        // 2. 已知真实 0 tokens → ACTUAL
        ContextUsageState knownZero = new ContextUsageState(0, 200_000, 163_000, false);
        check(knownZero.usageSource() == ContextUsageState.UsageSource.ACTUAL, "knownZero usageSource is ACTUAL");
        check(knownZero.hasBarData() && knownZero.percent() == 0, "knownZero renders 0% bar");

        // 3. 压缩前真实用量 150k → ACTUAL
        ContextUsageState pre = fresh.withUsageEvent(150_000, 200_000);
        check(pre.usageSource() == ContextUsageState.UsageSource.ACTUAL, "pre-compact usage is ACTUAL");
        check(pre.contextTokens() == 150_000 && pre.percent() == 92, "pre-compact 150k/163k is 92%");

        // 4. 压缩进行中 → 保持当前用量，compacting=true
        ContextUsageState compacting = pre.withCompacting(true);
        check(compacting.compacting() && compacting.contextTokens() == 150_000, "withCompacting preserves tokens");

        // 5. 压缩完成且获得重算估算值 3200 → ESTIMATED
        ContextUsageState est = compacting.withCompacted(3_200, true);
        check(est.usageSource() == ContextUsageState.UsageSource.ESTIMATED, "estimated post-compact is ESTIMATED");
        check(est.estimated() && !est.unknownAfterCompact() && !est.compacting(), "estimated flags exact");
        check(est.contextTokens() == 3_200 && est.hasBarData() && est.percent() == 2,
            "estimated 3200/163000 is 2% with bar data");

        // 6. 仅携带 contextWindow 的 run_end（tokens=-1）绝不可误清 estimated
        ContextUsageState estAfterWinOnly = est.withUsageEvent(-1, 256_000);
        check(estAfterWinOnly.usageSource() == ContextUsageState.UsageSource.ESTIMATED
                && estAfterWinOnly.contextTokens() == 3_200 && estAfterWinOnly.contextWindow() == 256_000
                && estAfterWinOnly.estimated() && !estAfterWinOnly.unknownAfterCompact(),
            "window-only withUsageEvent(-1, win) preserves estimated state");

        // 7. 压缩完成且无可用 post → UNKNOWN_AFTER_COMPACT（即使无 window/line 也必须 hasDisplayData=true）
        ContextUsageState unk = compacting.withCompacted(-1, false);
        check(unk.usageSource() == ContextUsageState.UsageSource.UNKNOWN_AFTER_COMPACT, "null post-compact is UNKNOWN_AFTER_COMPACT");
        check(unk.unknownAfterCompact() && !unk.estimated() && !unk.compacting(), "unknown flags exact");
        check(unk.contextTokens() == -1 && !unk.hasBarData() && unk.hasDisplayData() && unk.percent() == -1,
            "unknownAfterCompact hasBarData=false, percent=-1, hasDisplayData=true");

        ContextUsageState unkNoLimits = ContextUsageState.EMPTY.withCompacted(-1);
        check(unkNoLimits.unknownAfterCompact() && unkNoLimits.hasDisplayData()
                && !unkNoLimits.hasBarData() && unkNoLimits.percent() == -1,
            "unknownAfterCompact with 0 window/line still displays unknown notice instead of disappearing");

        // 8. 仅携带 contextWindow 的 run_end（tokens=-1）绝不可误清 unknownAfterCompact
        ContextUsageState unkAfterWinOnly = unk.withUsageEvent(-1, 256_000);
        check(unkAfterWinOnly.usageSource() == ContextUsageState.UsageSource.UNKNOWN_AFTER_COMPACT
                && unkAfterWinOnly.contextTokens() == -1 && unkAfterWinOnly.contextWindow() == 256_000
                && unkAfterWinOnly.unknownAfterCompact(),
            "window-only withUsageEvent(-1, win) preserves unknownAfterCompact");

        // 9. 下一轮真实 usage 到达时自动清除 estimated 与 unknownAfterCompact
        ContextUsageState recoveredFromEst = estAfterWinOnly.withUsageEvent(3_500, 200_000);
        check(recoveredFromEst.usageSource() == ContextUsageState.UsageSource.ACTUAL
                && !recoveredFromEst.estimated() && !recoveredFromEst.unknownAfterCompact()
                && recoveredFromEst.contextTokens() == 3_500,
            "next-turn actual usage clears estimated");

        ContextUsageState recoveredFromUnk = unkAfterWinOnly.withUsageEvent(3_500, 200_000);
        check(recoveredFromUnk.usageSource() == ContextUsageState.UsageSource.ACTUAL
                && !recoveredFromUnk.estimated() && !recoveredFromUnk.unknownAfterCompact()
                && recoveredFromUnk.contextTokens() == 3_500,
            "next-turn actual usage clears unknownAfterCompact");

        // 10. 构造器归一化不变量：contextTokens < 0 强制 estimated=false；contextTokens >= 0 强制 unknownAfterCompact=false
        ContextUsageState normNeg = new ContextUsageState(-1, 200_000, 163_000, false, true, true);
        check(!normNeg.estimated() && normNeg.unknownAfterCompact(), "negative tokens forces estimated=false");
        ContextUsageState normPos = new ContextUsageState(3_200, 200_000, 163_000, false, true, true);
        check(normPos.estimated() && !normPos.unknownAfterCompact(), "non-negative tokens forces unknownAfterCompact=false");

        // 11. withModelLimits 与 withCompacting 保留四态标记
        ContextUsageState estLim = est.withModelLimits(300_000, 240_000).withCompacting(true);
        check(estLim.estimated() && !estLim.unknownAfterCompact() && estLim.compacting() && estLim.compactLine() == 240_000,
            "withModelLimits/withCompacting preserve estimated");
        ContextUsageState unkLim = unk.withModelLimits(300_000, 240_000).withCompacting(true);
        check(unkLim.unknownAfterCompact() && !unkLim.estimated() && unkLim.compacting(),
            "withModelLimits/withCompacting preserve unknownAfterCompact");
    }

    private static void testBlockCodecFourStates() {
        // 1. 压缩后估算值页面
        NativeSessionPage pEst = BlockCodec.decodeSessionPage(
            "{\"id\":\"s1\",\"title\":\"t\",\"cwd\":\"/w\",\"blocks\":[],\"contextTokens\":3200,\"contextEstimated\":true}"
        );
        check(pEst.contextTokens() == 3_200 && pEst.contextEstimated() && !pEst.contextUnknown() && !pEst.contextCleared(),
            "BlockCodec decodes contextTokens + contextEstimated=true");

        // 2. 压缩后未知页面
        NativeSessionPage pUnk = BlockCodec.decodeSessionPage(
            "{\"id\":\"s2\",\"title\":\"t\",\"cwd\":\"/w\",\"blocks\":[],\"contextCleared\":true,\"contextUnknown\":true}"
        );
        check(pUnk.contextTokens() == -1 && pUnk.contextCleared() && pUnk.contextUnknown() && !pUnk.contextEstimated(),
            "BlockCodec decodes contextCleared=true + contextUnknown=true");

        // 3. 真实用量页面
        NativeSessionPage pAct = BlockCodec.decodeSessionPage(
            "{\"id\":\"s3\",\"title\":\"t\",\"cwd\":\"/w\",\"blocks\":[],\"contextTokens\":3500}"
        );
        check(pAct.contextTokens() == 3_500 && !pAct.contextEstimated() && !pAct.contextUnknown() && !pAct.contextCleared(),
            "BlockCodec decodes actual contextTokens without estimated/unknown");

        // 4. 全新空会话页面
        NativeSessionPage pFresh = BlockCodec.decodeSessionPage(
            "{\"id\":\"s4\",\"title\":\"t\",\"cwd\":\"/w\",\"blocks\":[]}"
        );
        check(pFresh.contextTokens() == -1 && !pFresh.contextEstimated() && !pFresh.contextUnknown() && !pFresh.contextCleared(),
            "BlockCodec decodes fresh empty page with all flags false");
    }

    private static void testStreamEventCodecFourStates() {
        // 1. compacted 带 estimated=true 与 approx=true
        NativeStreamEvent ev1 = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"compacted\",\"sessionId\":\"s1\",\"post\":3200,\"estimated\":true}"
        );
        check(ev1 instanceof NativeStreamEvent.Compacted c1 && c1.postTokens() == 3_200 && c1.estimated(),
            "StreamEventCodec decodes compacted with estimated=true");

        NativeStreamEvent ev2 = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"compacted\",\"sessionId\":\"s1\",\"post\":3200,\"approx\":true}"
        );
        check(ev2 instanceof NativeStreamEvent.Compacted c2 && c2.postTokens() == 3_200 && c2.estimated(),
            "StreamEventCodec decodes compacted with approx=true alias");

        NativeStreamEvent ev3 = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"compacted\",\"sessionId\":\"s1\"}"
        );
        check(ev3 instanceof NativeStreamEvent.Compacted c3 && c3.postTokens() == -1 && !c3.estimated(),
            "StreamEventCodec decodes compacted without post -> postTokens=-1");

        // 2. usage 带 estimated=true 与非估算
        NativeStreamEvent uEst = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"usage\",\"sessionId\":\"s1\",\"contextTokens\":3200,\"contextWindow\":200000,\"estimated\":true}"
        );
        check(uEst instanceof NativeStreamEvent.Usage u1
                && u1.contextTokens() == 3_200 && u1.contextWindow() == 200_000 && u1.estimated(),
            "StreamEventCodec decodes usage with estimated=true");

        NativeStreamEvent uAct = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"usage\",\"sessionId\":\"s1\",\"context_tokens\":3500,\"context_window\":200000}"
        );
        check(uAct instanceof NativeStreamEvent.Usage u2
                && u2.contextTokens() == 3_500 && u2.contextWindow() == 200_000 && !u2.estimated(),
            "StreamEventCodec decodes actual usage with estimated=false");

        // 3. run_end 带 context_estimated / context_unknown / 仅 context_window
        NativeStreamEvent reEst = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"run_end\",\"sessionId\":\"s1\",\"usage\":{\"context_tokens\":3200,\"context_estimated\":true,\"context_window\":200000}}"
        );
        check(reEst instanceof NativeStreamEvent.RunLifecycle rl1
                && rl1.contextTokens() == 3_200 && rl1.contextEstimated() && !rl1.contextUnknown()
                && rl1.contextWindow() == 200_000,
            "StreamEventCodec decodes run_end with context_estimated=true");

        NativeStreamEvent reUnk = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"run_end\",\"sessionId\":\"s1\",\"usage\":{\"context_unknown\":true,\"context_window\":200000}}"
        );
        check(reUnk instanceof NativeStreamEvent.RunLifecycle rl2
                && rl2.contextTokens() == -1 && !rl2.contextEstimated() && rl2.contextUnknown()
                && rl2.contextWindow() == 200_000,
            "StreamEventCodec decodes run_end with context_unknown=true");

        NativeStreamEvent reWinOnly = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"run_end\",\"sessionId\":\"s1\",\"usage\":{\"context_window\":200000}}"
        );
        check(reWinOnly instanceof NativeStreamEvent.RunLifecycle rl3
                && rl3.contextTokens() == -1 && !rl3.contextEstimated() && !rl3.contextUnknown()
                && rl3.contextWindow() == 200_000,
            "StreamEventCodec decodes window-only run_end without setting estimated or unknown");
    }

    private static void testChatStateAndPageWindowReducer() {
        ChatState base = ChatState.initial(1L, "s-cmp", "Cmp")
            .withContextUsage(new ContextUsageState(-1, 200_000, 163_000, false));

        // 1. withInitialPage 载入估算页面
        NativeSessionPage pageEst = makePage(List.of(para("b1", "hi")), "0:0", "", 3_200, false, true, false);
        ChatState sEst = base.withInitialPage(pageEst);
        check(sEst.contextUsage().contextTokens() == 3_200
                && sEst.contextUsage().estimated()
                && !sEst.contextUsage().unknownAfterCompact(),
            "withInitialPage propagates contextEstimated=true");

        // 2. withInitialPage 载入未知页面（清旧估算并标 unknownAfterCompact）
        NativeSessionPage pageUnk = makePage(List.of(para("b1", "hi")), "0:0", "", -1, true, false, true);
        ChatState sUnk = sEst.withInitialPage(pageUnk);
        check(sUnk.contextUsage().contextTokens() == -1
                && !sUnk.contextUsage().estimated()
                && sUnk.contextUsage().unknownAfterCompact(),
            "withInitialPage propagates contextUnknown=true");

        // 3. withOlderPage 翻旧页绝不覆盖当前 estimated / unknownAfterCompact
        NativeSessionPage olderPage = makePage(List.of(para("b0", "old")), "0:0", "", 99_000, false, false, false);
        ChatState sEstOlder = sEst.withOlderPage(olderPage);
        check(sEstOlder.contextUsage().contextTokens() == 3_200 && sEstOlder.contextUsage().estimated(),
            "withOlderPage never overwrites estimated state");
        ChatState sUnkOlder = sUnk.withOlderPage(olderPage);
        check(sUnkOlder.contextUsage().contextTokens() == -1 && sUnkOlder.contextUsage().unknownAfterCompact(),
            "withOlderPage never overwrites unknownAfterCompact state");

        // 4. 多页上滑态 refreshTailPage 透传 contextEstimated / contextUnknown，并在 liveStreaming&&sseConnected 时保护实时态
        NativeSessionPage tailAct = makePage(List.of(para("b1", "hi"), para("b2", "next")), "0:1", "", 3_500, false, false, false);
        ChatState multiEst = sEstOlder.withRefreshedInitialPage(tailAct);
        check(multiEst.contextUsage().contextTokens() == 3_500 && !multiEst.contextUsage().estimated(),
            "multi-page refreshTailPage upgrades estimated -> actual");

        ChatState multiUnk = sEstOlder.withRefreshedInitialPage(
            makePage(List.of(para("b1", "hi")), "0:1", "", -1, true, false, true)
        );
        check(multiUnk.contextUsage().contextTokens() == -1 && multiUnk.contextUsage().unknownAfterCompact(),
            "multi-page refreshTailPage propagates contextUnknown when idle");

        ChatState liveConnected = multiEst.withDocument(multiEst.toDocument(), true).withConnection(true);
        ChatState protectedLive = PageWindowReducer.refreshTailPage(liveConnected,
            makePage(List.of(para("b1", "hi")), "0:1", "run1", -1, true, false, true)
        );
        check(protectedLive.contextUsage().contextTokens() == 3_500 && !protectedLive.contextUsage().unknownAfterCompact(),
            "liveStreaming && sseConnected protects live tokens from silent contextUnknown refresh");

        // 5. appendNewerPage 到达最新尾页时透传 contextEstimated 与 contextUnknown
        ChatState dropped = new ChatState(
            1L, "s-cmp", "Cmp", "/w", 1, List.of(para("b0", "old")),
            List.of(new ha.chi.neo.ui.model.BlockReducer.PageSlice("0:0", 1)),
            Collections.emptyMap(), "0:0", false, false, false, false, false, "",
            Collections.emptySet(), 1L, 0L, 1,
            new ContextUsageState(150_000, 200_000, 163_000, false), 0L, 0, "0:1", true
        );
        ChatState appendedEst = dropped.withNewerPage(
            makePage(List.of(para("b1", "after")), "0:1", "", 3_200, false, true, false)
        );
        check(appendedEst.contextUsage().contextTokens() == 3_200 && appendedEst.contextUsage().estimated(),
            "appendNewerPage reaching tail propagates contextEstimated");

        ChatState appendedUnk = dropped.withNewerPage(
            makePage(List.of(para("b1", "after")), "0:1", "", -1, true, false, true)
        );
        check(appendedUnk.contextUsage().contextTokens() == -1 && appendedUnk.contextUsage().unknownAfterCompact(),
            "appendNewerPage reaching tail propagates contextUnknown");
    }
}
