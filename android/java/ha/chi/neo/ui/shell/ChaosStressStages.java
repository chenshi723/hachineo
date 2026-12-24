package ha.chi.neo.ui.shell;

import android.view.Choreographer;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.widgets.ToolStepContentFormatter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * 正式包内置的本地手动压测各关卡执行器（仅由 NativePerfBench 手动触发；覆盖标准基线 + L1/L2/L3/L4/L7/L8/L9/L10 原生链路）。
 */
final class ChaosStressStages {
    static final Set<String> COMPOSITE_ONLY_STAGE_IDS = Set.of("tool_group_collapse");
    static final Set<String> EXPAND_PREREQ_STAGE_IDS = Set.of("tool_group_expand_50", "tool_group_expand_200");

    private static final String[] SKINS = NativeThemeDialog.skinKeys();
    private static final Map<String, BiConsumer<NativePerfBenchFixtures.StageHost, Runnable>> STAGE_RUNNERS = buildRunners();

    private ChaosStressStages() {}

    private static Map<String, BiConsumer<NativePerfBenchFixtures.StageHost, Runnable>> buildRunners() {
        Map<String, BiConsumer<NativePerfBenchFixtures.StageHost, Runnable>> map = new LinkedHashMap<>();
        map.put("cold_scroll_dense", (h, done) ->
            runScroll(h, "cold_scroll_dense", "高密度长对话 144Hz 连续滚动", h.baseBlocks(), 120, done));
        map.put("dense_pills_scroll", (h, done) ->
            runScroll(h, "dense_pills_scroll", "行内代码胶囊 + 衬线中文滚动", ChaosFixtures.buildDensePillsConversation(), 100, done));
        map.put("tool_group_expand_50", (h, done) ->
            runToolGroupExpand(h, "tool_group_expand_50", "虚拟化展开 50 步工具组 + 滚动", ChaosFixtures.TG_50_ID, done));
        map.put("tool_group_expand_200", (h, done) ->
            runToolGroupExpand(h, "tool_group_expand_200", "极限虚拟化展开 200 步工具组 + 狂滑", ChaosFixtures.TG_200_ID, done));
        map.put("tool_group_collapse", ChaosStressStages::runToolGroupCollapse);
        map.put("l1_stream_chaos", ChaosStressStages::runL1StreamChaos);
        map.put("l2_ansi_code_waterfall", ChaosStressStages::runL2AnsiWaterfall);
        map.put("l3_huge_diff_switch", ChaosStressStages::runL3HugeDiffSwitch);
        map.put("l4_layout_theme_shred", ChaosStressStages::runL4LayoutThemeShred);
        map.put("l7_byte_split_poison", ChaosDestructionStages::runL7Poison);
        map.put("l8_multitouch_2mb_binder", ChaosDestructionStages::runL8MultiTouchAndBinder);
        map.put("l9_trim_memory_recovery", ChaosDestructionStages::runL9TrimMemory);
        map.put("l10_freeze_avalanche", ChaosDestructionStages::runL10FreezeAvalanche);
        map.put("idle_zero_redraw", ChaosDestructionStages::runIdleZeroRedraw);
        return Collections.unmodifiableMap(map);
    }

    static Set<String> dispatchableStageIds() {
        return Collections.unmodifiableSet(STAGE_RUNNERS.keySet());
    }

    static void validateStageSequence(List<String> stages, boolean singleMode) {
        if (stages == null || stages.isEmpty()) throw new IllegalArgumentException("Perf bench stage list is empty");
        Set<String> seen = new HashSet<>();
        boolean expandedBefore = false;
        for (String sid : stages) {
            if (sid == null || !STAGE_RUNNERS.containsKey(sid)) {
                throw new IllegalArgumentException("Unregistered perf bench stageId: " + sid);
            }
            if (!seen.add(sid)) throw new IllegalArgumentException("Duplicate perf bench stageId: " + sid);
            if (COMPOSITE_ONLY_STAGE_IDS.contains(sid)) {
                if (singleMode) {
                    throw new IllegalArgumentException("Composite-only stage cannot run standalone: " + sid);
                }
                if (!expandedBefore) {
                    throw new IllegalArgumentException("Collapse stage requires preceding expand stage: " + sid);
                }
            }
            if (EXPAND_PREREQ_STAGE_IDS.contains(sid)) expandedBefore = true;
        }
    }

    static void verifyPresetCatalog(
        Map<String, List<String>> presets, String fullPresetKey, List<String> singleStageIds
    ) {
        Set<String> dispatchable = dispatchableStageIds();
        if (dispatchable.isEmpty()) throw new IllegalStateException("No dispatchable stages");
        Set<String> union = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> e : presets.entrySet()) {
            validateStageSequence(e.getValue(), false);
            union.addAll(e.getValue());
        }
        if (!union.equals(dispatchable)) {
            throw new IllegalStateException("Preset union mismatch: presets=" + union + " vs dispatch=" + dispatchable);
        }
        List<String> full = presets.get(fullPresetKey);
        if (full == null || !new LinkedHashSet<>(full).equals(dispatchable)) {
            throw new IllegalStateException("Full preset must cover all dispatchable stages");
        }
        if (singleStageIds != null) {
            Set<String> singleSet = new LinkedHashSet<>();
            for (String sid : singleStageIds) {
                validateStageSequence(List.of(sid), true);
                if (!singleSet.add(sid)) throw new IllegalStateException("Duplicate single stageId: " + sid);
            }
            Set<String> combined = new LinkedHashSet<>(singleSet);
            combined.addAll(COMPOSITE_ONLY_STAGE_IDS);
            if (!combined.equals(dispatchable)) {
                throw new IllegalStateException("Single + composite stages mismatch dispatchable set: " + combined);
            }
        }
    }

    static void runStage(NativePerfBenchFixtures.StageHost h, String stageId, Runnable onDone) {
        BiConsumer<NativePerfBenchFixtures.StageHost, Runnable> runner = STAGE_RUNNERS.get(stageId);
        if (runner == null) throw new IllegalArgumentException("Unknown chaos stageId: " + stageId);
        if (h.isStopped()) { onDone.run(); return; }
        runner.accept(h, onDone);
    }

    private static void runScroll(NativePerfBenchFixtures.StageHost h, String id, String label, List<UiBlock> blocks, int totalFrames, Runnable next) {
        NativePerfBenchFixtures.setBlocks(h, blocks, false);
        h.ui().postDelayed(() -> {
            if (h.isStopped()) { next.run(); return; }
            h.rv().scrollToPosition(Math.max(0, h.adapter().getItemCount() - 1));
            ChaosMetrics.Bucket b = h.begin(id, label);
            final int stepPx = h.theme().dp(62);
            final int[] f = { 0 };
            Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                @Override public void doFrame(long frameTimeNanos) {
                    if (h.isStopped()) {
                        h.end(b, next);
                        return;
                    }
                    int cur = f[0]++;
                    if (cur >= totalFrames) {
                        h.end(b, next);
                        return;
                    }
                    long t0 = System.nanoTime();
                    int dir = (cur < totalFrames / 2) ? -1 : 1;
                    h.rv().scrollBy(0, dir * stepPx);
                    b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
                    Choreographer.getInstance().postFrameCallback(this);
                }
            });
        }, 160L);
    }

    private static void runToolGroupExpand(NativePerfBenchFixtures.StageHost h, String id, String label, String tgId, Runnable next) {
        h.expandedGroups().clear();
        NativePerfBenchFixtures.setBlocks(h, h.baseBlocks(), false);
        h.ui().postDelayed(() -> {
            if (h.isStopped()) { next.run(); return; }
            int pos = h.adapter().findBlockPosition(tgId);
            if (pos >= 0) h.lm().scrollToPositionWithOffset(pos, h.theme().dp(48));
            h.ui().postDelayed(() -> {
                if (h.isStopped()) { next.run(); return; }
                ChaosMetrics.Bucket b = h.begin(id, label);
                long t0 = System.nanoTime();
                h.expandedGroups().add(tgId);
                h.adapter().notifyBlockUpdated(tgId);
                b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
                final int[] step = { 0 };
                final int total = ChaosFixtures.TG_200_ID.equals(tgId) ? 72 : 36;
                h.ui().postDelayed(new Runnable() {
                    @Override public void run() {
                        if (h.isStopped()) { h.end(b, next); return; }
                        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                            @Override public void doFrame(long ns) {
                                if (h.isStopped() || step[0]++ >= total) { h.end(b, next); return; }
                                h.rv().scrollBy(0, h.theme().dp(58));
                                Choreographer.getInstance().postFrameCallback(this);
                            }
                        });
                    }
                }, 90L);
            }, 140L);
        }, 160L);
    }

    private static void runToolGroupCollapse(NativePerfBenchFixtures.StageHost h, Runnable next) {
        ChaosMetrics.Bucket b = h.begin("tool_group_collapse", "折叠 200 步工具组验证 View 回收");
        long t0 = System.nanoTime();
        List<String> open = new ArrayList<>(h.expandedGroups());
        h.expandedGroups().clear();
        for (String id : open) h.adapter().notifyBlockUpdated(id);
        b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
        h.ui().postDelayed(() -> h.end(b, next), 180L);
    }

    /** L1：2~5ms 极速混合流直轰 ChatFrameBatcher + 高速 fling(±25000) + Abort/viewGen 防幽灵串台。 */
    private static void runL1StreamChaos(NativePerfBenchFixtures.StageHost h, Runnable next) {
        NativePerfBenchFixtures.setBlocks(h, h.baseBlocks(), true);
        h.ui().postDelayed(() -> {
            if (h.isStopped()) { next.run(); return; }
            ChaosMetrics.Bucket b = h.begin("l1_stream_chaos", "L1 极速混合流 + Fling ±25000 + Abort 竞态");
            ChatFrameBatcher batcher = new ChatFrameBatcher(h.store(), h.ui(), null);
            long startGen = h.currentViewGen();
            batcher.reset(startGen);
            Random rnd = new Random(h.seed() ^ 0x1111L);
            StringBuilder para = new StringBuilder("L1 极速流式验证：");
            StringBuilder code = new StringBuilder("function chaosL1() {\n");
            int baseCount = h.baseBlocks().size();
            final int totalBursts = 70;
            final int[] tick = { 0 };
            final int[] ghosts = { 0 };
            final long[] activeGen = { startGen };

            h.ui().post(new Runnable() {
                @Override public void run() {
                    if (h.isStopped()) { batcher.reset(activeGen[0] + 1); b.ghostCount = ghosts[0]; h.end(b, next); return; }
                    int t = tick[0]++;
                    if (t >= totalBursts) {
                        batcher.flushFrame();
                        // 检验旧 viewGen 残片不得窜入当前新状态
                        for (UiBlock ub : h.store().getState().blocks()) {
                            if (ub.blockId().startsWith("ghost-stale-")) ghosts[0]++;
                        }
                        b.ghostCount = ghosts[0];
                        h.rv().stopScroll();
                        h.end(b, next);
                        return;
                    }
                    long t0 = System.nanoTime();
                    // 每 tick 模拟 4 帧 2~5ms 连续事件合批涌入
                    for (int k = 0; k < 4; k++) {
                        para.append("片段").append(t).append('-').append(k).append(" `ChatFrameBatcher` ");
                        code.append("  const k").append(t).append('_').append(k).append(" = ").append(t * 7 + k).append(";\n");
                        List<InlineSpan> sp = List.of(new InlineSpan(0, Math.min(8, para.length()), "bold", ""));
                        List<UiBlock> tail = List.of(
                            new ParagraphBlock("l1-p", "m-l1", "assistant", "body", 0, 0, "", false, para.toString(), sp),
                            new CodeBlock("l1-c", "m-l1", "assistant", "js", code.toString(), List.of(), false, t * 4 + k + 2, true)
                        );
                        batcher.enqueue(activeGen[0], new NativeStreamEvent.PatchBlocks(
                            "chaos-s-" + activeGen[0], "run-" + activeGen[0], "m-l1", 1, baseCount, 2, tail));
                    }
                    // 每 14 步触发一次 Abort + 新 viewGen，随后故意向旧 gen 投递延迟毒丸验证 0 串台
                    if (t > 0 && t % 14 == 0) {
                        long staleGen = activeGen[0];
                        activeGen[0] = h.nextViewGen();
                        batcher.reset(activeGen[0]);
                        h.store().setState(NativePerfBenchFixtures.stateWithGen(activeGen[0], h.nextSeq(), h.baseBlocks(), true, h.expandedGroups()));
                        ParagraphBlock staleGhost = new ParagraphBlock("ghost-stale-" + t, "m-stale", "assistant",
                            "body", 0, 0, "", false, "STALE_GHOST", List.of());
                        batcher.enqueue(staleGen, new NativeStreamEvent.PatchBlocks(
                            "chaos-s-" + staleGen, "run-stale", "m-stale", 1, baseCount, 0, List.of(staleGhost)));
                        para.setLength(0); para.append("Abort 重发轮 #").append(t).append("：");
                        code.setLength(0); code.append("// after abort #").append(t).append('\n');
                    }
                    if (t % 7 == 0) {
                        int vel = (rnd.nextBoolean() ? 1 : -1) * 25000;
                        h.rv().fling(0, vel);
                    }
                    b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
                    h.ui().postDelayed(this, 18L);
                }
            });
        }, 140L);
    }

    /** L2-P2：50,000 行 ANSI TrueColor + 进度条覆写 + 宽字符输出直轰格式化器与 CodeBlockView。 */
    private static void runL2AnsiWaterfall(NativePerfBenchFixtures.StageHost h, Runnable next) {
        String waterfall = ChaosFixtures.buildAnsiWaterfall(50_000);
        String sample = waterfall.substring(0, Math.min(12_000, waterfall.length()));
        int tailStart = Math.max(0, waterfall.length() - 48_000);
        String ringTail = waterfall.substring(tailStart);
        List<UiBlock> blocks = List.of(
            new ParagraphBlock("l2-h", "m-l2", "assistant", "heading", 2, 0, "", false, "L2-P2 终端 ANSI 瀑布环形缓冲验证", List.of()),
            new CodeBlock("l2-code", "m-l2", "assistant", "bash", ringTail, List.of(), true, 800, false)
        );
        ChaosMetrics.Bucket b = h.begin("l2_ansi_code_waterfall", "L2-P2 5万行 ANSI/宽字符瀑布 + 高速回滚");
        b.checkLeak = true;
        long t0 = System.nanoTime();
        ToolStepContentFormatter.formatToolOutput(sample, h.theme());
        NativePerfBenchFixtures.setBlocks(h, blocks, false);
        b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
        final int[] f = { 0 };
        h.ui().postDelayed(() -> Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override public void doFrame(long ns) {
                if (h.isStopped() || f[0]++ >= 48) {
                    h.endWithGc(b, next);
                    return;
                }
                h.rv().scrollBy(0, (f[0] < 24 ? 1 : -1) * h.theme().dp(72));
                Choreographer.getInstance().postFrameCallback(this);
            }
        }), 120L);
    }

    /** L3-P2：12,000 行 Git Diff + 巨型表格 + 60 次秒切会话 + 双 GC 内存泄漏检测。 */
    private static void runL3HugeDiffSwitch(NativePerfBenchFixtures.StageHost h, Runnable next) {
        List<UiBlock> diffBlocks = List.of(
            new ParagraphBlock("l3-h", "m-l3", "assistant", "heading", 2, 0, "", false, "L3 12,000 行 Git Diff + 16x6 表格", List.of()),
            ChaosFixtures.buildTokenizedCode("l3-diff", "m-l3", "diff", 12_000, (int) (h.seed() & 0xFFFF)),
            ChaosFixtures.buildDenseTable("l3-tbl", "m-l3", 16, 6)
        );
        List<UiBlock> altBlocks = ChaosFixtures.buildDensePillsConversation();
        ChaosMetrics.Bucket b = h.begin("l3_huge_diff_switch", "L3-P2 1.2万行 Diff + 60次秒切 + GC 泄漏检");
        b.checkLeak = true;
        final int[] swaps = { 0 };
        final int totalSwaps = 60;
        h.ui().post(new Runnable() {
            @Override public void run() {
                if (h.isStopped()) { h.end(b, next); return; }
                int s = swaps[0]++;
                if (s >= totalSwaps) {
                    NativePerfBenchFixtures.setBlocks(h, h.baseBlocks(), false);
                    h.ui().postDelayed(() -> h.endWithGc(b, next), 120L);
                    return;
                }
                long t0 = System.nanoTime();
                long g = h.nextViewGen();
                List<UiBlock> pick = (s % 3 == 0) ? diffBlocks : ((s % 3 == 1) ? altBlocks : h.baseBlocks());
                h.store().setState(NativePerfBenchFixtures.stateWithGen(g, h.nextSeq(), pick, false, h.expandedGroups()));
                b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
                h.ui().postDelayed(this, 36L);
            }
        });
    }

    /** L4：单栏↔宽屏抽屉尺寸粉碎 + 4 皮肤/明暗/字体连翻 20 轮 + 40 轮断连幂等补齐。 */
    private static void runL4LayoutThemeShred(NativePerfBenchFixtures.StageHost h, Runnable next) {
        SessionDrawerView drawer = new SessionDrawerView(h.act(), h.theme(), "HachiNeo chaos", null);
        drawer.setSessions(ChaosFixtures.buildDrawerSessions(80), 80, "");
        drawer.setActiveSessionId("cs-0");
        h.root().addView(drawer, new FrameLayout.LayoutParams(h.theme().dp(290), ViewGroup.LayoutParams.MATCH_PARENT));

        ThemePrefs initPrefs = ThemePrefs.read(h.act());
        ChaosMetrics.Bucket b = h.begin("l4_layout_theme_shred", "L4 布局粉碎 + 4皮肤明暗连翻 + 40次重连幂等");
        b.checkLeak = true;
        final int[] round = { 0 };
        final int totalRounds = 20;
        h.ui().post(new Runnable() {
            @Override public void run() {
                if (h.isStopped() || round[0] >= totalRounds) {
                    h.applyTheme(h.theme());
                    h.root().removeView(drawer);
                    drawer.destroy();
                    b.ghostCount = verifyReconnectIdempotency(h);
                    h.endWithGc(b, next);
                    return;
                }
                int r = round[0]++;
                long t0 = System.nanoTime();
                ThemePrefs p = initPrefs
                    .withSkin(SKINS[r % SKINS.length])
                    .withMode(r % 2 == 0 ? "dark" : "light")
                    .withReadFont(r % 3 == 0 ? "sans" : "serif");
                NativeTheme nextT = NativeTheme.resolve(h.act(), p);
                h.applyTheme(nextT);
                drawer.applyTheme(nextT);
                ViewGroup.LayoutParams lp = drawer.getLayoutParams();
                if (lp != null) {
                    lp.width = h.theme().dp(r % 2 == 0 ? 260 : 320);
                    drawer.setLayoutParams(lp);
                }
                drawer.setVisibility(r % 4 == 3 ? View.GONE : View.VISIBLE);
                b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
                h.ui().postDelayed(this, 75L);
            }
        });
    }

    private static int verifyReconnectIdempotency(NativePerfBenchFixtures.StageHost h) {
        long g = h.nextViewGen();
        Store<ChatState> local = new Store<>(NativePerfBenchFixtures.stateWithGen(g, 1L, List.of(), true, Set.of()), Runnable::run);
        ChatFrameBatcher fb = new ChatFrameBatcher(local, new ChatFrameBatcher.FrameScheduler() {
            @Override public void schedule(Runnable task) { task.run(); }
            @Override public void cancel() {}
        });
        fb.reset(g);
        for (int i = 0; i < 40; i++) {
            ParagraphBlock pb = new ParagraphBlock("idem-" + i, "m-idem", "assistant", "body", 0, 0, "", false, "msg-" + i, List.of());
            fb.enqueue(g, new NativeStreamEvent.PatchBlocks("s", "r", "m-idem", 1, i, 0, List.of(pb)));
            // 故意重复重放同一块（模拟重连重复推送）
            fb.enqueue(g, new NativeStreamEvent.PatchBlocks("s", "r", "m-idem", 1, i, 1, List.of(pb)));
        }
        int sz = local.getState().blocks().size();
        return sz == 40 ? 0 : Math.abs(sz - 40);
    }
}
