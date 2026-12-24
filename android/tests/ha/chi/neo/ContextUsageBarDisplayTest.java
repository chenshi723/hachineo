package ha.chi.neo;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.shell.ChatFrameBatcher;
import ha.chi.neo.ui.shell.NativeContextBarView;
import ha.chi.neo.ui.store.Store;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Tier-2（android.jar，零 View 实例构造，agy/codex 双变体均执行）上下文压缩全链路展示回归测试：
 * 覆盖 ChatFrameBatcher 事件时序（含 run_end 无 tokens 不误清 estimated/unknownAfterCompact）、
 * NativeContextBarView 顶部条四态文案、QuotaPopoverHelper 标题摘要与 NativeDetailDialogs 详情正文一致性。
 */
public final class ContextUsageBarDisplayTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final class SyncScheduler implements ChatFrameBatcher.FrameScheduler {
        Runnable pending;

        @Override public void schedule(Runnable frameTask) { pending = frameTask; }
        @Override public void cancel() { pending = null; }

        void flush() {
            Runnable r = pending;
            pending = null;
            if (r != null) r.run();
        }
    }

    public static void main(String[] args) throws Exception {
        testChatFrameBatcherCompactionSequences();
        testContextBarFourStateCopy();
        testPopoverAndDetailDialogParity();
        System.out.println("PASS ContextUsageBarDisplayTest (" + passed + " assertions)");
    }

    private static void testChatFrameBatcherCompactionSequences() {
        ContextUsageState pre = new ContextUsageState(150_000, 200_000, 163_000, false);
        Store<ChatState> store = new Store<>(ChatState.initial(1L, "s1", "T").withContextUsage(pre));
        SyncScheduler sched = new SyncScheduler();
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, sched);
        batcher.reset(1L);

        // 序列 1：Compacting → Compacted(3200, estimated=true) → run_end(contextTokens=-1, contextWindow=200000)
        // 断言：窗口-only 的 run_end 绝不可误清 estimated 与 3200！
        batcher.enqueue(1L, new NativeStreamEvent.Compacting("s1", "r1"));
        batcher.enqueue(1L, new NativeStreamEvent.Compacted("s1", "r1", 3_200, true));
        batcher.enqueue(1L, new NativeStreamEvent.RunLifecycle("run_end", "s1", "r1", false, 500L, -1, 200_000, 0, false, false));
        sched.flush();

        ContextUsageState u1 = store.getState().contextUsage();
        check(u1.contextTokens() == 3_200 && u1.estimated() && !u1.unknownAfterCompact() && !u1.compacting(),
            "batcher preserves estimated 3200 across window-only run_end: " + u1);
        check(u1.hasBarData() && u1.percent() == 2, "batcher estimated bar percent is 2%");

        // 序列 2：下一轮真实 Usage(3500) 清除 estimated
        batcher.enqueue(1L, new NativeStreamEvent.Usage("s1", "r2", 3_500, 200_000, false));
        sched.flush();
        ContextUsageState u2 = store.getState().contextUsage();
        check(u2.contextTokens() == 3_500 && !u2.estimated() && !u2.unknownAfterCompact(),
            "next-turn real usage clears estimated flag: " + u2);

        // 序列 3：Compacting → Compacted(-1, false) → run_end(contextTokens=-1, contextWindow=200000)
        // 断言：保持 unknownAfterCompact=true，绝不回退为新会话 0%！
        batcher.enqueue(1L, new NativeStreamEvent.Compacting("s1", "r3"));
        batcher.enqueue(1L, new NativeStreamEvent.Compacted("s1", "r3", -1, false));
        batcher.enqueue(1L, new NativeStreamEvent.RunLifecycle("run_end", "s1", "r3", false, 400L, -1, 200_000, 0, false, false));
        sched.flush();

        ContextUsageState u3 = store.getState().contextUsage();
        check(u3.contextTokens() == -1 && u3.unknownAfterCompact() && !u3.estimated() && !u3.compacting(),
            "batcher preserves unknownAfterCompact across window-only run_end: " + u3);
        check(!u3.hasBarData() && u3.hasDisplayData() && u3.percent() == -1,
            "batcher unknownAfterCompact has no bar fill and percent=-1");

        // 序列 4：轮内引擎自动压缩直接通过 run_end 上报 contextEstimated=true
        batcher.enqueue(1L, new NativeStreamEvent.RunLifecycle("run_end", "s1", "r4", false, 900L, 4_800, 200_000, 120, true, false));
        sched.flush();
        ContextUsageState u4 = store.getState().contextUsage();
        check(u4.contextTokens() == 4_800 && u4.estimated() && !u4.unknownAfterCompact(),
            "in-turn run_end with contextEstimated=true sets estimated 4800: " + u4);

        // 序列 5：轮内引擎自动压缩直接通过 run_end 上报 contextUnknown=true
        batcher.enqueue(1L, new NativeStreamEvent.RunLifecycle("run_end", "s1", "r5", false, 800L, -1, 256_000, 100, false, true));
        sched.flush();
        ContextUsageState u5 = store.getState().contextUsage();
        check(u5.contextTokens() == -1 && u5.unknownAfterCompact() && !u5.estimated() && u5.contextWindow() == 256_000,
            "in-turn run_end with contextUnknown=true sets unknownAfterCompact & updates window: " + u5);

        // 序列 6：下一轮真实 Usage 恢复 ACTUAL
        batcher.enqueue(1L, new NativeStreamEvent.Usage("s1", "r6", 6_000, 256_000, false));
        sched.flush();
        ContextUsageState u6 = store.getState().contextUsage();
        check(u6.contextTokens() == 6_000 && !u6.estimated() && !u6.unknownAfterCompact(),
            "real usage clears unknownAfterCompact: " + u6);
    }

    private static void testContextBarFourStateCopy() {
        ComposerModels.QuotaBrief emptyQuota = ComposerModels.QuotaBrief.EMPTY;
        ComposerModels.QuotaBrief quota = new ComposerModels.QuotaBrief("额度 40%", "d", 40.0, false, 28.0, 40.0);

        // 1. 压缩前真实用量
        ContextUsageState pre = new ContextUsageState(150_000, 200_000, 163_000, false);
        check("上下文 150k / 压缩线 163k · 92%".equals(NativeContextBarView.formatCombinedBarText(pre, emptyQuota)),
            "pre-compact bar text: " + NativeContextBarView.formatCombinedBarText(pre, emptyQuota));

        // 2. 压缩进行中（无条数据时）
        ContextUsageState compactingNoBar = new ContextUsageState(-1, 200_000, 163_000, true);
        check("正在压缩上下文…".equals(NativeContextBarView.formatCombinedBarText(compactingNoBar, emptyQuota)),
            "compacting no-bar text");

        // 3. 压缩完成且获得估算值（压缩线 / 仅窗口 / 无窗口 / 流式超线）
        ContextUsageState estLine = new ContextUsageState(3_200, 200_000, 163_000, false, true, false);
        check("上下文约 3.2k / 压缩线 163k · 2%".equals(NativeContextBarView.formatCombinedBarText(estLine, emptyQuota)),
            "estimated with compact line: " + NativeContextBarView.formatCombinedBarText(estLine, emptyQuota));
        check("约 3.2k / 163.0k".equals(NativeContextBarView.formatUsageLabel(estLine)),
            "estimated usage label: " + NativeContextBarView.formatUsageLabel(estLine));
        check("2%".equals(NativeContextBarView.formatPercentText(estLine)), "estimated percent text");

        ContextUsageState estWin = new ContextUsageState(3_200, 200_000, 0, false, true, false);
        check("上下文约 3.2k / 200k · 2%".equals(NativeContextBarView.formatCombinedBarText(estWin, emptyQuota)),
            "estimated window-only: " + NativeContextBarView.formatCombinedBarText(estWin, emptyQuota));

        ContextUsageState estNoWin = new ContextUsageState(3_200, 0, 0, false, true, false);
        check("上下文约 3.2k · 容量未知".equals(NativeContextBarView.formatCombinedBarText(estNoWin, emptyQuota)),
            "estimated unknown window: " + NativeContextBarView.formatCombinedBarText(estNoWin, emptyQuota));
        check("上下文约 3.2k · 容量未知".equals(NativeContextBarView.formatDisplayLabel(estNoWin)),
            "estimated unknown window display label");

        ContextUsageState estOverLine = new ContextUsageState(165_000, 200_000, 163_000, false, true, false);
        check("上下文约 165k / 压缩线 163k · 轮末压缩".equals(NativeContextBarView.formatCombinedBarText(estOverLine, emptyQuota, true)),
            "estimated over compact line while liveStreaming: " + NativeContextBarView.formatCombinedBarText(estOverLine, emptyQuota, true));

        // 4. 压缩完成但无法获得可信用量 → 绝不伪装成 0%！
        ContextUsageState unkLine = new ContextUsageState(-1, 200_000, 163_000, false, false, true);
        String unkLineTxt = NativeContextBarView.formatCombinedBarText(unkLine, emptyQuota);
        check("上下文 — / 压缩线 163k · 用量待更新".equals(unkLineTxt) && !unkLineTxt.contains("0%"),
            "unknownAfterCompact with compact line never fakes 0%: " + unkLineTxt);
        check("".equals(NativeContextBarView.formatPercentText(unkLine)), "unknownAfterCompact percent text is empty");
        check("上下文 — · 用量待更新".equals(NativeContextBarView.formatDisplayLabel(unkLine)),
            "unknownAfterCompact display label");

        String unkWithQuota = NativeContextBarView.formatCombinedBarText(unkLine, quota);
        check("上下文 — / 压缩线 163k · 用量待更新 · 5 小时已用 28% · 每周已用 40%".equals(unkWithQuota),
            "unknownAfterCompact + quota combined bar: " + unkWithQuota);

        ContextUsageState unkWin = new ContextUsageState(-1, 200_000, 0, false, false, true);
        check("上下文 — / 200k · 用量待更新".equals(NativeContextBarView.formatCombinedBarText(unkWin, emptyQuota)),
            "unknownAfterCompact window-only: " + NativeContextBarView.formatCombinedBarText(unkWin, emptyQuota));

        ContextUsageState unkBare = new ContextUsageState(-1, 0, 0, false, false, true);
        check("上下文 — · 用量待更新".equals(NativeContextBarView.formatCombinedBarText(unkBare, emptyQuota)),
            "unknownAfterCompact bare: " + NativeContextBarView.formatCombinedBarText(unkBare, emptyQuota));

        // 5. 全新会话真实零用量（非 unknownAfterCompact）→ 仍显示 0 / 压缩线 163k · 0%
        ContextUsageState freshLine = new ContextUsageState(-1, 0, 163_000, false);
        check("上下文 0 / 压缩线 163k · 0%".equals(NativeContextBarView.formatCombinedBarText(freshLine, emptyQuota)),
            "fresh session keeps 0%: " + NativeContextBarView.formatCombinedBarText(freshLine, emptyQuota));

        ContextUsageState realZero = new ContextUsageState(0, 0, 163_000, false);
        check("上下文 0 / 压缩线 163k · 0%".equals(NativeContextBarView.formatCombinedBarText(realZero, emptyQuota)),
            "explicit zero tokens keeps 0%: " + NativeContextBarView.formatCombinedBarText(realZero, emptyQuota));
    }

    private static void testPopoverAndDetailDialogParity() throws Exception {
        Class<?> popoverCls = Class.forName("ha.chi.neo.ui.shell.QuotaPopoverHelper");
        Method mHeadline = popoverCls.getDeclaredMethod("formatContextHeadline", ContextUsageState.class);
        Method mShowEmpty = popoverCls.getDeclaredMethod("shouldShowEmptyQuotaNotice", ContextUsageState.class, ComposerModels.QuotaBrief.class);
        mHeadline.setAccessible(true);
        mShowEmpty.setAccessible(true);

        Class<?> dialogsCls = Class.forName("ha.chi.neo.ui.shell.NativeDetailDialogs");
        Method mDialogBody = dialogsCls.getDeclaredMethod("formatContextUsageDialogBody", ContextUsageState.class, ComposerModels.QuotaBrief.class);
        mDialogBody.setAccessible(true);

        ContextUsageState est = new ContextUsageState(3_200, 200_000, 163_000, false, true, false);
        ContextUsageState estNoScale = new ContextUsageState(3_200, 0, 0, false, true, false);
        ContextUsageState unk = new ContextUsageState(-1, 200_000, 163_000, false, false, true);
        ContextUsageState fresh = new ContextUsageState(-1, 200_000, 163_000, false);
        ContextUsageState actual = new ContextUsageState(3_500, 200_000, 163_000, false);

        // Popover headlines
        String hEst = String.valueOf(mHeadline.invoke(null, est));
        check("约 3.2k · 2% (估算)".equals(hEst), "popover headline estimated: " + hEst);
        String hEstNoScale = String.valueOf(mHeadline.invoke(null, estNoScale));
        check("约 3.2k (估算)".equals(hEstNoScale), "popover headline estimated no scale: " + hEstNoScale);
        String hUnk = String.valueOf(mHeadline.invoke(null, unk));
        check("— · 用量待更新".equals(hUnk) && !hUnk.contains("0%"), "popover headline unknownAfterCompact: " + hUnk);
        check("—".equals(mHeadline.invoke(null, fresh)), "popover headline fresh session");
        check("3.5k · 2%".equals(mHeadline.invoke(null, actual)), "popover headline actual");

        // Unknown after compact with no quota must NOT show empty quota notice
        check(Boolean.FALSE.equals(mShowEmpty.invoke(null, new ContextUsageState(-1, 0, 0, false, false, true), ComposerModels.QuotaBrief.EMPTY)),
            "popover shows context section even for bare unknownAfterCompact");

        // Detail dialog body
        String bodyEst = String.valueOf(mDialogBody.invoke(null, est, ComposerModels.QuotaBrief.EMPTY));
        check(bodyEst.contains("约 3.2k (3200 tokens · 估算)") && bodyEst.contains("上下文用量：2% (估算)"),
            "dialog body estimated parity: " + bodyEst);

        String bodyUnk = String.valueOf(mDialogBody.invoke(null, unk, ComposerModels.QuotaBrief.EMPTY));
        check(bodyUnk.contains("当前上下文：— · 用量待更新")
                && bodyUnk.contains("上下文用量：用量待更新")
                && !bodyUnk.contains("0%"),
            "dialog body unknownAfterCompact shows 待更新 and never 0%: " + bodyUnk);

        String bodyAct = String.valueOf(mDialogBody.invoke(null, actual, ComposerModels.QuotaBrief.EMPTY));
        check(bodyAct.contains("当前上下文：3.5k (3500 tokens)") && bodyAct.contains("上下文用量：2%")
                && !bodyAct.contains("估算") && !bodyAct.contains("用量待更新"),
            "dialog body actual clean: " + bodyAct);

        ComposerModels.QuotaBrief quota = new ComposerModels.QuotaBrief(
            "额度 40%", "d", 40.0, false, 28.0, 40.0, "ChatGPT Plus", 1000L, -1, List.of()
        );
        String bodyUnkQuota = String.valueOf(mDialogBody.invoke(null, unk, quota));
        check(bodyUnkQuota.contains("当前上下文：— · 用量待更新") && bodyUnkQuota.contains("ChatGPT Plus"),
            "dialog body combines unknownAfterCompact with quota cleanly");
    }
}
