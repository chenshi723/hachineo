package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯 JVM 流式平滑揭示引擎全路径单元测试（零 android.jar 依赖）：
 * 覆盖字素簇安全切分、Span/Token 裁剪、60/90/120/144Hz 帧率无关流速、O(1) 就地尾块刷新、
 * mergeProse / safeSplit / finalizeTextSegment 合并无闪烁续播、Markdown 闭合收缩、超大突增防积压与零空转。
 */
public final class StreamRevealPlanTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ParagraphBlock asstPara(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static ParagraphBlock asstParaSpans(String id, String msgId, String text, List<InlineSpan> spans) {
        return new ParagraphBlock(id, msgId, "assistant", "body", 0, 0, "", false, text, spans);
    }

    private static ParagraphBlock userPara(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "user", "body", 0, 0, "", false, text, List.of());
    }

    private static MsgHeaderBlock head(String msgId) {
        return new MsgHeaderBlock(msgId + ":head", msgId, "assistant", "Antigravity", "", true);
    }

    private static MsgFooterBlock foot(String msgId) {
        return new MsgFooterBlock(msgId + ":foot", msgId, "assistant", "", "", false);
    }

    public static void main(String[] args) {
        testGraphemeSafeCut();
        testSpanAndCodeClipping();
        testFrameRateIndependence();
        testInPlaceAndZeroIdle();
        testMidRevealArrivalAndEarlierBlockUpdate();
        testParagraphViewTypeChangeForcesStructural();
        testMergeProseAndFinalizeNoRetype();
        testMarkdownCollapseAndDiscardPartial();
        testHugeBacklogClamp();
        testNonPaceableAndSnapGuards();
        testSingleFrameFastLiveReply();
        testAdversarialEdgeCases();
        testPostBarrierBacklogClamping();
        testBurstyPacingSmoothnessAndBarriers();
        testMidTurnDrainKeepsPacerMemory();
        testSplitBurstNoSpikeAndGeminiTimeline();
        testProseUnmergeAndRollingRemergeZeroRewind();
        System.out.println("PASS StreamRevealPlanTest (" + passed + " assertions)");
    }

    private static void testGraphemeSafeCut() {
        check(StreamRevealText.safeCutIndex(null, 5) == 0, "null text -> 0");
        check(StreamRevealText.safeCutIndex("", 5) == 0, "empty text -> 0");
        check(StreamRevealText.safeCutIndex("abc", 0) == 0, "target 0 -> 0");
        check(StreamRevealText.safeCutIndex("abc", -3) == 0, "negative target -> 0");
        check(StreamRevealText.safeCutIndex("abc", 99) == 3, "target > len -> len");
        check(StreamRevealText.safeCutIndex("你好世界", 2) == 2, "CJK exact cut");

        // Surrogate pair emoji: 😀 is 2 UTF-16 code units
        String emoji = "A😀B";
        check(StreamRevealText.safeCutIndex(emoji, 2) == 3, "surrogate pair not split");
        check(!Character.isHighSurrogate(emoji.charAt(StreamRevealText.safeCutIndex(emoji, 2) - 1)),
            "never ends on lone high surrogate");

        // Combining diacritic: e + U+0301
        String comb = "cafe\u0301!";
        check(StreamRevealText.safeCutIndex(comb, 4) == 5, "combining mark kept with base");

        // Variation selector: ❤️ = U+2764 + U+FE0F
        String heart = "a\u2764\uFE0Fb";
        check(StreamRevealText.safeCutIndex(heart, 2) == 3, "variation selector kept intact");

        // Skin tone modifier: 👍🏽 (4 UTF-16 units)
        String thumb = "x\uD83D\uDC4D\uD83C\uDFFD!";
        check(StreamRevealText.safeCutIndex(thumb, 2) == 5, "skin tone modifier kept intact");

        // ZWJ sequence: 👩‍💻 = U+1F469 U+200D U+1F4BB (5 UTF-16 units)
        String zwj = "Hi\uD83D\uDC69\u200D\uD83D\uDCBBok";
        check(StreamRevealText.safeCutIndex(zwj, 3) == 7, "ZWJ emoji sequence kept intact");

        // Regional indicator flags: 🇨🇳🇺🇸 (4 + 4 UTF-16 units)
        String flags = "\uD83C\uDDE8\uD83C\uDDF3\uD83C\uDDFA\uD83C\uDDF8";
        check(StreamRevealText.safeCutIndex(flags, 2) == 4, "first flag kept as pair");
        check(StreamRevealText.safeCutIndex(flags, 4) == 4, "boundary between two flags does not swallow second");

        // Malicious Zalgo flood capped by MAX_CLUSTER_EXTEND
        StringBuilder zalgo = new StringBuilder("A");
        for (int i = 0; i < 80; i++) zalgo.append('\u0301');
        zalgo.append("Z");
        int cutZ = StreamRevealText.safeCutIndex(zalgo.toString(), 1);
        check(cutZ <= 17 && cutZ > 1, "combining flood bounded by MAX_CLUSTER_EXTEND");

        // CRLF kept intact & Unicode tag subdivision flag (England: U+1F3F4 + tag chars) kept intact
        check(StreamRevealText.safeCutIndex("a\r\nb", 2) == 3, "CRLF never split between \\r and \\n");
        String englandFlag = "X\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7FY";
        check(StreamRevealText.safeCutIndex(englandFlag, 2) == englandFlag.length() - 1,
            "Unicode tag flag sequence kept intact");
    }

    private static void testSpanAndCodeClipping() {
        List<InlineSpan> spans = List.of(
            new InlineSpan(0, 4, "bold", ""),
            new InlineSpan(3, 10, "code", ""),
            new InlineSpan(10, 15, "link", "https://example.com")
        );
        ParagraphBlock pb = asstParaSpans("b0", "live:r1:a0", "Hello world test!", spans);
        UiBlock sliced = StreamRevealText.sliceBlock(pb, 6);
        check(sliced instanceof ParagraphBlock sp && "Hello ".equals(sp.text()) && sp.spans().size() == 2
            && sp.spans().get(0).end() == 4 && sp.spans().get(1).start() == 3 && sp.spans().get(1).end() == 6,
            "ParagraphBlock spans clipped accurately");
        check(StreamRevealText.sliceBlock(pb, 100) == pb, "full slice returns original identity");

        CodeBlock cb = new CodeBlock("c0", "live:r1:a0", "assistant", "java",
            "int a = 1;\nint b = 2;\nint c = 3;",
            List.of(new CodeToken(0, 3, "kw"), new CodeToken(11, 14, "kw"), new CodeToken(22, 25, "kw")),
            true, 3, true);
        UiBlock cs = StreamRevealText.sliceBlock(cb, 13);
        check(cs instanceof CodeBlock sc && sc.code().length() == 13 && !sc.closed() && !sc.truncated()
            && sc.lineCount() == 2 && sc.tokens().size() == 2 && sc.tokens().get(1).end() == 13,
            "CodeBlock slice clips tokens, tracks lineCount, forces closed=false");
        check(StreamRevealText.sliceBlock(cb, 999) == cb, "full CodeBlock slice returns original closed block");
    }

    private static void testFrameRateIndependence() {
        String burst = "这是一段用于测试不同刷新率下流式文本平滑输出速度一致性的中文与English混合长文本，确保60Hz、90Hz、120Hz和144Hz都能呈现出完全一致的丝滑流动体验。".repeat(2);
        double t60 = simulateTotalMs(burst, 1000.0 / 60.0);
        double t90 = simulateTotalMs(burst, 1000.0 / 90.0);
        double t120 = simulateTotalMs(burst, 1000.0 / 120.0);
        double t144 = simulateTotalMs(burst, 1000.0 / 144.0);
        check(t60 > 180.0 && t60 < 1200.0, "60Hz smooth reveal duration reasonable: " + t60);
        check(Math.abs(t120 - t60) < t60 * 0.20, "120Hz matches 60Hz visual speed (" + t120 + " vs " + t60 + ")");
        check(Math.abs(t144 - t60) < t60 * 0.20, "144Hz matches 60Hz visual speed (" + t144 + " vs " + t60 + ")");
        check(Math.abs(t90 - t60) < t60 * 0.20, "90Hz matches 60Hz visual speed (" + t90 + " vs " + t60 + ")");

        // Ending mode drains faster than streaming mode
        check(StreamRevealPlan.computeCharsPerSecond(100, true) > StreamRevealPlan.computeCharsPerSecond(100, false) * 2.0,
            "ending velocity is >2x streaming velocity");

        // VSYNC-aligned frame intervals protect 144Hz budget while avoiding 60/90/120/144Hz phase-jitter half-rate drops
        ParagraphBlock p = asstPara("p", "m", "x");
        CodeBlock c = new CodeBlock("c", "m", "assistant", "js", "x", List.of(), false, 1, false);
        check(StreamRevealPlan.minFrameIntervalMs(p, 200, false) == 6.5, "short para <= 800 -> 6.5ms");
        check(StreamRevealPlan.minFrameIntervalMs(p, 1200, false) == 13.5, "medium para 801..2200 -> 13.5ms");
        check(StreamRevealPlan.minFrameIntervalMs(p, 2500, false) == 20.0, "long para > 2200 -> 20.0ms");
        check(StreamRevealPlan.minFrameIntervalMs(c, 400, false) == 13.5, "short code <= 900 -> 13.5ms");
        check(StreamRevealPlan.minFrameIntervalMs(c, 1200, false) == 20.0, "long code > 900 -> 20.0ms");
        check(StreamRevealPlan.minFrameIntervalMs(p, 100, true) >= 32.0, "scrolling throttles to >= 32ms");
    }

    private static double simulateTotalMs(String text, double dtMs) {
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head("live:r:a0")), true);
        plan.onTargetUpdate(List.of(head("live:r:a0"), asstPara("b0", "live:r:a0", text)), true, false);
        double elapsed = 0.0;
        int guard = 0;
        while (plan.isActive() && guard++ < 2000) {
            plan.tick(dtMs, false);
            elapsed += dtMs;
        }
        check(!plan.isActive(), "simulation finished cleanly");
        return elapsed;
    }

    private static void testInPlaceAndZeroIdle() {
        StreamRevealPlan plan = new StreamRevealPlan();
        String msgId = "live:r1:a0";
        plan.snap(List.of(head(msgId)), true);

        String text = "Streaming text should glide smoothly frame by frame without triggering AsyncListDiffer on every tick!";
        StreamRevealPlan.StepResult r0 = plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, text)), true, false);
        check(r0.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && r0.needMoreFrames(),
            "new block enters with 1 structural submit");
        check(r0.displayedBlocks().size() == 2 && StreamRevealText.textLength(r0.displayedBlocks().get(1)) > 0
            && StreamRevealText.textLength(r0.displayedBlocks().get(1)) < text.length(),
            "new block enters with non-empty partial prefix");

        int inPlaceCount = 0;
        int structuralDuringReveal = 0;
        int prevLen = StreamRevealText.textLength(r0.displayedBlocks().get(1));
        StreamRevealPlan.StepResult last = r0;
        for (int f = 0; f < 500 && plan.isActive(); f++) {
            last = plan.tick(10.0, false);
            if (last.kind() == StreamRevealPlan.ActionKind.IN_PLACE_TAIL_UPDATE) {
                inPlaceCount++;
                int curLen = StreamRevealText.textLength(last.tailBlock());
                check(curLen > prevLen && curLen < text.length(), "in-place length monotonically increases");
                prevLen = curLen;
            } else if (last.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT) {
                structuralDuringReveal++;
            }
        }
        check(inPlaceCount >= 5, "majority of reveal frames use O(1) IN_PLACE_TAIL_UPDATE (actual=" + inPlaceCount + ")");
        check(structuralDuringReveal == 1 && !last.needMoreFrames(), "exactly 1 final structural commit on completion");
        check(!plan.isActive(), "plan becomes idle after finishing");
        StreamRevealPlan.StepResult idle = plan.tick(16.0, false);
        check(idle.kind() == StreamRevealPlan.ActionKind.NONE && !idle.needMoreFrames(), "0 idle updates once caught up");
    }

    private static void testMidRevealArrivalAndEarlierBlockUpdate() {
        StreamRevealPlan plan = new StreamRevealPlan();
        String msgId = "live:r2:a0";
        ToolGroupBlock tgRunning = new ToolGroupBlock("tg0", msgId, "assistant", "running", "1 tool", "running", false, List.of());
        ToolGroupBlock tgDone = new ToolGroupBlock("tg0", msgId, "assistant", "done", "1 tool", "done", false, List.of());
        plan.snap(List.of(head(msgId), tgRunning), true);

        StreamRevealPlan.StepResult r0 = plan.onTargetUpdate(
            List.of(head(msgId), tgRunning, asstPara("b0", msgId, "First chunk of text that is long enough.")), true, false);
        check(r0.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && r0.needMoreFrames(), "initial chunk enters");

        // Mid-reveal chunk grows ONLY b0 -> NONE (no duplicate same-frame bind; next tick continues)
        StreamRevealPlan.StepResult r1 = plan.onTargetUpdate(
            List.of(head(msgId), tgRunning, asstPara("b0", msgId, "First chunk of text that is long enough. Second chunk appended!")), true, false);
        check(r1.kind() == StreamRevealPlan.ActionKind.NONE && r1.needMoreFrames(),
            "mid-reveal tail growth defers to running frame loop without duplicate rebind");

        // Earlier tool_group changes status while b0 is still revealing -> STRUCTURAL_SUBMIT with updated tgDone + sliced b0
        StreamRevealPlan.StepResult r2 = plan.onTargetUpdate(
            List.of(head(msgId), tgDone, asstPara("b0", msgId, "First chunk of text that is long enough. Second chunk appended!")), true, false);
        check(r2.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && r2.needMoreFrames()
            && r2.displayedBlocks().get(1) == tgDone
            && StreamRevealText.textLength(r2.displayedBlocks().get(2)) < 60,
            "earlier block update emitted immediately while preserving active tail reveal");
    }

    private static void testParagraphViewTypeChangeForcesStructural() {
        StreamRevealPlan plan = new StreamRevealPlan();
        String msgId = "live:r3:a0";
        plan.snap(List.of(head(msgId)), true);

        ParagraphBlock bodyHash = new ParagraphBlock("s0b0", msgId, "assistant", "body", 0, 0, "", false, "# Heading text loading...", List.of());
        plan.onTargetUpdate(List.of(head(msgId), bodyHash), true, false);

        ParagraphBlock heading = new ParagraphBlock("s0b0", msgId, "assistant", "heading", 1, 0, "", false, "Heading text loading complete", List.of());
        StreamRevealPlan.StepResult res = plan.onTargetUpdate(List.of(head(msgId), heading), true, false);
        check(res.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT,
            "body -> heading variant change forces STRUCTURAL_SUBMIT so RecyclerView ViewType updates");
    }

    private static void testMergeProseAndFinalizeNoRetype() {
        String msgId = "live:r4:a0";
        // Scenario 1: Para("s0b0", "Hello") + Para("s0b1", "World wide web") -> MsgProse("s0b0:prose", "Hello\n\nWorld wide web") + Para("s0b2", "Third")
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId), asstPara("s0b0", msgId, "Hello")), true);
        plan.onTargetUpdate(List.of(head(msgId), asstPara("s0b0", msgId, "Hello"),
            asstPara("s0b1", msgId, "World wide web is very long and keeps flowing here")), true, false);
        // Tick a couple times so s0b1 is partially revealed
        int shownInB1 = 0;
        for (int i = 0; i < 4; i++) {
            StreamRevealPlan.StepResult t = plan.tick(16.0, false);
            if (t.kind() == StreamRevealPlan.ActionKind.IN_PLACE_TAIL_UPDATE) {
                shownInB1 = StreamRevealText.textLength(t.tailBlock());
            }
        }
        check(shownInB1 > 0 && shownInB1 < 45, "s0b1 partially revealed before merge (" + shownInB1 + ")");

        MsgProseBlock merged = new MsgProseBlock("s0b0:prose", msgId, "assistant",
            "Hello\n\nWorld wide web is very long and keeps flowing here", List.of());
        ParagraphBlock b2 = asstPara("s0b2", msgId, "Third paragraph arriving right after.");
        StreamRevealPlan.StepResult afterMerge = plan.onTargetUpdate(List.of(head(msgId), merged, b2), true, false);
        check(afterMerge.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && afterMerge.needMoreFrames(),
            "mergeProse transition emits structural submit");
        String shownMerged = StreamRevealText.textOf(afterMerge.displayedBlocks().get(1));
        check(shownMerged.startsWith("Hello\n\n") && shownMerged.length() >= "Hello\n\n".length() + shownInB1,
            "mergeProse NEVER erases or re-types already displayed text: " + shownMerged);

        // Scenario 2: finalizeTextSegment merges s0b2 into s0b0:prose + appends msg_footer
        StreamRevealPlan p2 = new StreamRevealPlan();
        MsgProseBlock mp1 = new MsgProseBlock("s0b0:prose", msgId, "assistant", "Alpha\n\nBeta", List.of());
        p2.snap(List.of(head(msgId), mp1), true);
        p2.onTargetUpdate(List.of(head(msgId), mp1, asstPara("s0b2", msgId, "Gamma delta epsilon zeta eta theta")), true, false);
        int shownB2 = p2.revealedChars();
        check(shownB2 > 0 && shownB2 < 30, "s0b2 partially revealed (" + shownB2 + ")");

        MsgProseBlock mpFinal = new MsgProseBlock("s0b0:prose", msgId, "assistant",
            "Alpha\n\nBeta\n\nGamma delta epsilon zeta eta theta", List.of());
        StreamRevealPlan.StepResult fin = p2.onTargetUpdate(List.of(head(msgId), mpFinal, foot(msgId)), false, false);
        check(fin.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && fin.needMoreFrames(),
            "finalizeTextSegment keeps draining tail before revealing msg_footer");
        String finShown = StreamRevealText.textOf(fin.displayedBlocks().get(1));
        check(finShown.startsWith("Alpha\n\nBeta\n\n") && finShown.length() >= "Alpha\n\nBeta\n\n".length() + shownB2,
            "finalizeTextSegment NEVER rewinds already revealed text");

        // Drain to completion -> msg_footer appears at end
        StreamRevealPlan.StepResult end = fin;
        for (int i = 0; i < 100 && p2.isActive(); i++) end = p2.tick(16.0, false);
        check(!p2.isActive() && end.displayedBlocks().size() == 3
            && "msg_footer".equals(end.displayedBlocks().get(2).blockType()),
            "msg_footer appears cleanly once final prose drains");

        // Scenario 3: IDLE Para("s0b0", "Hello") promoted to MsgProse("s0b0:prose", "Hello\n\nSecond paragraph here")
        StreamRevealPlan p3 = new StreamRevealPlan();
        p3.snap(List.of(head(msgId), asstPara("s0b0", msgId, "Hello")), true);
        MsgProseBlock mp3 = new MsgProseBlock("s0b0:prose", msgId, "assistant",
            "Hello\n\nSecond paragraph arriving now with plenty of words.", List.of());
        StreamRevealPlan.StepResult promo = p3.onTargetUpdate(List.of(head(msgId), mp3), true, false);
        String promoShown = StreamRevealText.textOf(promo.displayedBlocks().get(1));
        check(promoShown.startsWith("Hello\n\n") && promoShown.length() > "Hello\n\n".length() && promo.needMoreFrames(),
            "IDLE Para -> MsgProse keeps Hello intact and smoothly glides second paragraph");
    }

    private static void testMarkdownCollapseAndDiscardPartial() {
        String msgId = "live:r5:a0";
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "**bold text still growing...")), true, false);
        for (int i = 0; i < 6; i++) plan.tick(16.0, false);

        // Collapse markdown markers: shorter text with bold span
        ParagraphBlock collapsed = asstParaSpans("b0", msgId, "bold text", List.of(new InlineSpan(0, 9, "bold", "")));
        StreamRevealPlan.StepResult res = plan.onTargetUpdate(List.of(head(msgId), collapsed), true, false);
        check(res.kind() != StreamRevealPlan.ActionKind.NONE, "markdown collapse updates cleanly");

        // discard_partial removes tail block completely
        StreamRevealPlan.StepResult discarded = plan.onTargetUpdate(List.of(head(msgId)), true, false);
        check(!plan.isActive() && discarded.displayedBlocks().size() == 1, "discard_partial snaps cleanly");
    }

    private static void testHugeBacklogClamp() {
        String msgId = "live:r6:a0";
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        String huge = "A".repeat(5000);
        StreamRevealPlan.StepResult r = plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, huge)), true, false);
        check(r.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && r.needMoreFrames(), "huge burst clamps backlog");
        int shown = StreamRevealText.textLength(r.displayedBlocks().get(1));
        check(shown >= 5000 - StreamRevealPlan.CLAMP_TAIL_CHARS && shown < 5000,
            "huge 5000-char burst snaps first ~4760 chars and smoothly reveals tail (shown=" + shown + ")");
    }

    private static void testNonPaceableAndSnapGuards() {
        StreamRevealPlan plan = new StreamRevealPlan();
        // First call without baseline always snaps (opening a session never typewrites history)
        List<UiBlock> history = List.of(
            userPara("u0", "m0", "Question"),
            asstPara("a0", "m1", "Long historical answer that must appear instantaneously without typewriter effect.")
        );
        StreamRevealPlan.StepResult init = plan.onTargetUpdate(history, false, false);
        check(!plan.isActive() && !init.needMoreFrames() && init.displayedBlocks().size() == 2,
            "first update (initial load) snaps immediately");

        // Appending user message + assistant header -> snaps immediately
        List<UiBlock> withUser = new ArrayList<>(history);
        withUser.add(userPara("u1", "live:r7:u0", "Second question from user"));
        withUser.add(head("live:r7:a0"));
        StreamRevealPlan.StepResult userRes = plan.onTargetUpdate(withUser, true, false);
        check(!plan.isActive() && !userRes.needMoreFrames() && userRes.displayedBlocks().size() == 4,
            "user message and msg_header snap immediately");

        // forceSnap=true always snaps even during liveStreaming
        List<UiBlock> withLive = new ArrayList<>(withUser);
        withLive.add(asstPara("b0", "live:r7:a0", "Text that must snap when forceSnap is true."));
        StreamRevealPlan.StepResult forced = plan.onTargetUpdate(withLive, true, true);
        check(!plan.isActive() && !forced.needMoreFrames() && forced.displayedBlocks().size() == 5,
            "forceSnap=true snaps immediately");

        // Non-live history refresh (non-live msgId, liveStreaming=false) snaps immediately
        List<UiBlock> refreshed = List.of(
            userPara("u0", "m0", "Question"),
            asstPara("a0", "m1", "Answer 1"),
            asstPara("a1", "m2", "Persisted answer from refresh that should snap immediately")
        );
        StreamRevealPlan.StepResult refRes = plan.onTargetUpdate(refreshed, false, false);
        check(!plan.isActive() && !refRes.needMoreFrames() && refRes.displayedBlocks().size() == 3,
            "non-live history refresh snaps immediately");
    }

    private static void testSingleFrameFastLiveReply() {
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(userPara("u0", "m0", "Hi")), false);
        String msgId = "live:r8:a0";
        // Entire short reply + run_end (liveStreaming=false) arrives in a single frame
        List<UiBlock> burst = List.of(
            userPara("u0", "m0", "Hi"),
            head(msgId),
            asstPara("b0", msgId, "这是一条在单帧内完整到达的快捷流式回复，依然应该丝滑地滑出来。"),
            foot(msgId)
        );
        StreamRevealPlan.StepResult r = plan.onTargetUpdate(burst, false, false);
        check(plan.isActive() && r.needMoreFrames() && r.displayedBlocks().size() == 3,
            "single-frame live reply smoothly glides before showing footer");
    }

    private static void testAdversarialEdgeCases() {
        String msgId = "live:r9:a0";

        // 1) Active backlog clamp landing on next block must NEVER emit empty "" block or compare stale nextLen
        StreamRevealPlan pClamp = new StreamRevealPlan();
        pClamp.snap(List.of(head(msgId)), true);
        // Start with 2000 chars (<= 2400 so not clamped initially)
        pClamp.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "A".repeat(2000))), true, false);
        // Now grow b0 to 2500 and append 240-char b1 -> totalRem > 2400 -> clamp consumes all of b0 and lands at b1 with revealedChars=0!
        StreamRevealPlan.StepResult clampedRes = pClamp.onTargetUpdate(
            List.of(head(msgId), asstPara("b0", msgId, "A".repeat(2500)), asstPara("b1", msgId, "B".repeat(240))), true, false);
        check(clampedRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && clampedRes.needMoreFrames(),
            "clamp across block boundary submits structurally");
        check(clampedRes.displayedBlocks().size() == 3, "b0 completed and b1 entered");
        UiBlock tailAfterClamp = clampedRes.displayedBlocks().get(2);
        check(StreamRevealText.textLength(tailAfterClamp) > 0 && StreamRevealText.textLength(tailAfterClamp) < 240,
            "clamp landing on fresh block NEVER emits empty string block (len=" + StreamRevealText.textLength(tailAfterClamp) + ")");

        // 2) Active backlog clamp where b0=100 chars and b1=3000 chars (revealedChars > b0.len must not miscompare)
        StreamRevealPlan pClamp2 = new StreamRevealPlan();
        pClamp2.snap(List.of(head(msgId)), true);
        pClamp2.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "A".repeat(100))), true, false);
        StreamRevealPlan.StepResult clamped2 = pClamp2.onTargetUpdate(
            List.of(head(msgId), asstPara("b0", msgId, "A".repeat(100)), asstPara("b1", msgId, "C".repeat(3000))), true, false);
        check(clamped2.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && clamped2.needMoreFrames()
            && clamped2.displayedBlocks().size() == 3
            && StreamRevealText.textLength(clamped2.displayedBlocks().get(2)) >= 2700
            && StreamRevealText.textLength(clamped2.displayedBlocks().get(2)) < 3000,
            "clamp jumping to long b1 uses b1 length rather than stale b0 length");

        // 3) Markdown collapse shrinking b0 below revealedChars + appending b1 in same frame must NEVER emit empty "" b1
        StreamRevealPlan pShrink = new StreamRevealPlan();
        pShrink.snap(List.of(head(msgId)), true);
        pShrink.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "**hello world**")), true, false);
        for (int i = 0; i < 30 && pShrink.isActive() && pShrink.revealedChars() < 13; i++) pShrink.tick(16.0, false);
        check(pShrink.isActive() && pShrink.revealedChars() >= 13, "precondition: b0 revealed >= 13 before collapse");
        ParagraphBlock collapsed = asstParaSpans("b0", msgId, "hello world", List.of(new InlineSpan(0, 11, "bold", "")));
        StreamRevealPlan.StepResult shrinkRes = pShrink.onTargetUpdate(
            List.of(head(msgId), collapsed, asstPara("b1", msgId, "Following paragraph after bold collapse.")), true, false);
        check(shrinkRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && shrinkRes.needMoreFrames()
            && shrinkRes.displayedBlocks().size() == 3
            && StreamRevealText.textLength(shrinkRes.displayedBlocks().get(2)) > 0,
            "markdown collapse advancing to b1 reveals first grapheme immediately (never empty)");

        // 4) IDLE Para -> MsgProse + msg_footer with liveStreaming=false (delta + run_end coalesced) must glide new prose!
        StreamRevealPlan pMergeEnd = new StreamRevealPlan();
        pMergeEnd.snap(List.of(head(msgId), asstPara("s0b0", msgId, "First paragraph.")), true);
        MsgProseBlock mergedEnd = new MsgProseBlock("s0b0:prose", msgId, "assistant",
            "First paragraph.\n\nSecond paragraph arrived together with run_end and must glide smoothly instead of popping!", List.of());
        StreamRevealPlan.StepResult meRes = pMergeEnd.onTargetUpdate(List.of(head(msgId), mergedEnd, foot(msgId)), false, false);
        check(pMergeEnd.isActive() && meRes.needMoreFrames() && meRes.displayedBlocks().size() == 2,
            "IDLE Para -> MsgProse + run_end smoothly glides new second paragraph before footer");
        String meShown = StreamRevealText.textOf(meRes.displayedBlocks().get(1));
        check(meShown.startsWith("First paragraph.\n\n") && meShown.length() < mergedEnd.text().length(),
            "keeps First paragraph intact and glides only new text: " + meShown);

        // 5) IDLE MsgProse + Para merged by finalizeTextSegment with new text + run_end (liveStreaming=false) must glide!
        StreamRevealPlan pFinEnd = new StreamRevealPlan();
        pFinEnd.snap(List.of(head(msgId), new MsgProseBlock("s0b0:prose", msgId, "assistant", "P1\n\nP2", List.of()),
            asstPara("s0b2", msgId, "P3")), true);
        MsgProseBlock finMerged = new MsgProseBlock("s0b0:prose", msgId, "assistant",
            "P1\n\nP2\n\nP3 with a brand new long sentence arriving together with run_end!", List.of());
        StreamRevealPlan.StepResult feRes = pFinEnd.onTargetUpdate(List.of(head(msgId), finMerged, foot(msgId)), false, false);
        check(pFinEnd.isActive() && feRes.needMoreFrames() && feRes.displayedBlocks().size() == 2,
            "IDLE finalizeTextSegment with new text + run_end glides new text instead of popping");

        // 6) Pure finalizeTextSegment with ZERO new text + run_end snaps immediately (0 wasted frames)
        StreamRevealPlan pPureFin = new StreamRevealPlan();
        pPureFin.snap(List.of(head(msgId), asstPara("s0b0", msgId, "Alpha"), asstPara("s0b1", msgId, "Beta")), true);
        MsgProseBlock pureMerged = new MsgProseBlock("s0b0:prose", msgId, "assistant", "Alpha\n\nBeta", List.of());
        StreamRevealPlan.StepResult pfRes = pPureFin.onTargetUpdate(List.of(head(msgId), pureMerged, foot(msgId)), false, false);
        check(!pPureFin.isActive() && !pfRes.needMoreFrames() && pfRes.displayedBlocks().size() == 3,
            "pure finalizeTextSegment without new text snaps immediately with footer");

        // 7) Structural shift where block becomes non-paceable (Para -> TableBlock) + trailing paceable Para still glides!
        StreamRevealPlan pTbl = new StreamRevealPlan();
        pTbl.snap(List.of(head(msgId)), true);
        pTbl.onTargetUpdate(List.of(head(msgId), asstPara("s0b0", msgId, "| col1 | col2 |")), true, false);
        TableBlock tbl = new TableBlock("s0b0", msgId, "assistant", List.of("col1", "col2"),
            List.of(List.of("a", "b")), List.of("left", "left"));
        ParagraphBlock afterTbl = asstPara("s0b1", msgId,
            "This explanation paragraph following the newly formed Markdown table should glide smoothly!");
        StreamRevealPlan.StepResult tblRes = pTbl.onTargetUpdate(List.of(head(msgId), tbl, afterTbl), true, false);
        check(pTbl.isActive() && tblRes.needMoreFrames() && tblRes.displayedBlocks().size() == 3
            && tblRes.displayedBlocks().get(1) == tbl
            && StreamRevealText.textLength(tblRes.displayedBlocks().get(2)) > 0
            && StreamRevealText.textLength(tblRes.displayedBlocks().get(2)) < afterTbl.text().length(),
            "Para -> TableBlock shift renders table immediately and still smoothly glides trailing paragraph");
    }

    private static void testPostBarrierBacklogClamping() {
        String msgId = "live:r10:a0";

        // 1) Small pre-barrier block finishes inside tick() -> advanceByDt (after run_end, no further onTargetUpdate)
        //    and crosses DividerBlock onto huge (>2400 chars) post-barrier block -> MUST clamp immediately!
        StreamRevealPlan pDiv = new StreamRevealPlan();
        pDiv.snap(List.of(head(msgId)), true);
        ParagraphBlock pre = asstPara("b0", msgId, "Short pre-barrier intro text that finishes in a few ticks.");
        DividerBlock div = new DividerBlock("div0", msgId, "assistant");
        ParagraphBlock postHuge = asstPara("b1", msgId, "H".repeat(5000));
        StreamRevealPlan.StepResult r0 = pDiv.onTargetUpdate(List.of(head(msgId), pre, div, postHuge, foot(msgId)), false, false);
        check(pDiv.isActive() && r0.displayedBlocks().size() == 2,
            "starts gliding pre-barrier block without prematurely clamping post-barrier block");
        StreamRevealPlan.StepResult crossRes = null;
        int ticksToCross = 0;
        while (pDiv.isActive() && ticksToCross++ < 120) {
            StreamRevealPlan.StepResult tr = pDiv.tick(16.0, false);
            if (tr.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
                    && tr.displayedBlocks() != null && tr.displayedBlocks().size() == 4) {
                crossRes = tr;
                break;
            }
        }
        check(crossRes != null && crossRes.needMoreFrames(), "crossed DividerBlock onto post-barrier block via tick()");
        int postShown = StreamRevealText.textLength(crossRes.displayedBlocks().get(3));
        check(postShown >= 5000 - StreamRevealPlan.CLAMP_TAIL_CHARS && postShown < 5000,
            "crossing DividerBlock clamps huge 5000-char post-barrier block (shown=" + postShown + ")");
        int drainTicks = 0;
        while (pDiv.isActive() && drainTicks++ < 120) pDiv.tick(16.0, false);
        check(!pDiv.isActive() && drainTicks < 80, "clamped post-barrier tail drains quickly (ticks=" + drainTicks + ")");

        // 2) Post-barrier huge block + 240-char tail block: clamp consumes huge block and lands at revealedChars=0 on tail ->
        //    MUST keep at least 1 visible grapheme (and never split ZWJ emoji) instead of emitting empty "" block!
        StreamRevealPlan pTail = new StreamRevealPlan();
        pTail.snap(List.of(head(msgId)), true);
        TableBlock tbl = new TableBlock("tbl0", msgId, "assistant", List.of("k"), List.of(List.of("v")), List.of("left"));
        String emojiTail = "\uD83D\uDC69\u200D\uD83D\uDCBB" + "T".repeat(235);
        pTail.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "Pre-table short line."),
            tbl, asstPara("b1", msgId, "M".repeat(2500)), asstPara("b2", msgId, emojiTail), foot(msgId)), false, false);
        StreamRevealPlan.StepResult landRes = null;
        for (int i = 0; i < 120 && pTail.isActive(); i++) {
            StreamRevealPlan.StepResult tr = pTail.tick(16.0, false);
            if (tr.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
                    && tr.displayedBlocks() != null && tr.displayedBlocks().size() >= 4) {
                landRes = tr;
                break;
            }
        }
        check(landRes != null && landRes.needMoreFrames() && landRes.displayedBlocks().size() == 5,
            "crossing TableBlock clamps b1 completely and lands on b2");
        String b2Shown = StreamRevealText.textOf(landRes.displayedBlocks().get(4));
        check(b2Shown.startsWith("\uD83D\uDC69\u200D\uD83D\uDCBB") && b2Shown.length() < emojiTail.length(),
            "post-barrier clamp landing on fresh block keeps >= 1 intact visible grapheme (len=" + b2Shown.length() + ")");

        // 3) Single-frame overshoot across ImageBlock barrier (reconcileFromIdle -> initial advanceByDt overshoots "Hi")
        StreamRevealPlan pImg = new StreamRevealPlan();
        pImg.snap(List.of(head(msgId)), true);
        ImageBlock img = new ImageBlock("img0", msgId, "assistant", "/a.png", "", "pic", 100, 100, false);
        StreamRevealPlan.StepResult imgRes = pImg.onTargetUpdate(
            List.of(head(msgId), asstPara("b0", msgId, "Hi"), img, asstPara("b1", msgId, "Z".repeat(5000)), foot(msgId)),
            false, false);
        check(pImg.isActive() && imgRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && imgRes.displayedBlocks().size() == 4
            && StreamRevealText.textLength(imgRes.displayedBlocks().get(3)) >= 5000 - StreamRevealPlan.CLAMP_TAIL_CHARS
            && StreamRevealText.textLength(imgRes.displayedBlocks().get(3)) < 5000,
            "single-frame overshoot across ImageBlock clamps huge post-barrier block immediately");

        // 4) Multiple consecutive barriers each followed by huge blocks both get clamped cleanly
        StreamRevealPlan pMulti = new StreamRevealPlan();
        pMulti.snap(List.of(head(msgId)), true);
        pMulti.onTargetUpdate(List.of(
            head(msgId), asstPara("b0", msgId, "Start."),
            new DividerBlock("d1", msgId, "assistant"), asstPara("b1", msgId, "A".repeat(4000)),
            new DividerBlock("d2", msgId, "assistant"), asstPara("b2", msgId, "B".repeat(4000)),
            foot(msgId)), false, false);
        int totalTicks = 0;
        while (pMulti.isActive() && totalTicks++ < 200) pMulti.tick(16.0, false);
        check(!pMulti.isActive() && totalTicks < 140,
            "consecutive post-barrier huge blocks both clamp and drain quickly (ticks=" + totalTicks + ")");

        // 5) Markdown collapse shrinking pre-barrier block in reconcileWhileActive (advancePastCompletedAndEmit)
        //    crossing DividerBlock onto huge post-barrier block -> MUST clamp immediately!
        StreamRevealPlan pCollapse = new StreamRevealPlan();
        pCollapse.snap(List.of(head(msgId)), true);
        pCollapse.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "**hello world**")), true, false);
        for (int i = 0; i < 30 && pCollapse.isActive() && pCollapse.revealedChars() < 13; i++) pCollapse.tick(16.0, false);
        check(pCollapse.isActive() && pCollapse.revealedChars() >= 13, "precondition for post-barrier collapse clamp");
        ParagraphBlock collapsed = asstParaSpans("b0", msgId, "hello world", List.of(new InlineSpan(0, 11, "bold", "")));
        StreamRevealPlan.StepResult colRes = pCollapse.onTargetUpdate(
            List.of(head(msgId), collapsed, new DividerBlock("d3", msgId, "assistant"), asstPara("b1", msgId, "Q".repeat(5000))),
            false, false);
        check(pCollapse.isActive() && colRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && colRes.displayedBlocks().size() == 4
            && StreamRevealText.textLength(colRes.displayedBlocks().get(3)) >= 5000 - StreamRevealPlan.CLAMP_TAIL_CHARS
            && StreamRevealText.textLength(colRes.displayedBlocks().get(3)) < 5000,
            "collapse crossing barrier via advancePastCompletedAndEmit clamps post-barrier huge block");

        // 6) Exact MAX_SMOOTH_BACKLOG + 1 (2401 chars) post-barrier block at normal 16ms:
        //    pre-barrier budget MUST cap at pre-barrier totalRem so overshoot does not drop 2401 -> 2400 and bypass clamp!
        StreamRevealPlan pEdge = new StreamRevealPlan();
        pEdge.snap(List.of(head(msgId)), true);
        StreamRevealPlan.StepResult edgeRes = pEdge.onTargetUpdate(
            List.of(head(msgId), asstPara("b0", msgId, "Hi"), new DividerBlock("d4", msgId, "assistant"),
                asstPara("b1", msgId, "X".repeat(StreamRevealPlan.MAX_SMOOTH_BACKLOG + 1)), foot(msgId)),
            false, false);
        check(pEdge.isActive() && edgeRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && edgeRes.displayedBlocks().size() == 4
            && StreamRevealText.textLength(edgeRes.displayedBlocks().get(3))
                == StreamRevealPlan.MAX_SMOOTH_BACKLOG + 1 - StreamRevealPlan.CLAMP_TAIL_CHARS,
            "2401-char post-barrier block clamps cleanly without pre-barrier overshoot bypassing MAX_SMOOTH_BACKLOG");

        // 7) Slow 100ms frame while draining large pre-barrier block (ending tau=55ms -> budget > totalRem)
        //    MUST NOT bleed excess budget into post-barrier 3000-char block (bypassing clamp) or wipe out normal 800-char block!
        StreamRevealPlan pSlowHuge = new StreamRevealPlan();
        pSlowHuge.snap(List.of(head(msgId)), true);
        pSlowHuge.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "A".repeat(2000)),
            new DividerBlock("d5", msgId, "assistant"), asstPara("b1", msgId, "B".repeat(3000)), foot(msgId)),
            false, false);
        StreamRevealPlan.StepResult slowHugeRes = pSlowHuge.tick(100.0, false);
        check(pSlowHuge.isActive() && slowHugeRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && slowHugeRes.displayedBlocks().size() == 4
            && StreamRevealText.textLength(slowHugeRes.displayedBlocks().get(3)) == 3000 - StreamRevealPlan.CLAMP_TAIL_CHARS,
            "100ms stutter crossing barrier still clamps 3000-char post-barrier block to exact CLAMP_TAIL_CHARS");

        StreamRevealPlan pSlowNorm = new StreamRevealPlan();
        pSlowNorm.snap(List.of(head(msgId)), true);
        pSlowNorm.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "A".repeat(2000)),
            new DividerBlock("d6", msgId, "assistant"), asstPara("b1", msgId, "C".repeat(800)), foot(msgId)),
            false, false);
        StreamRevealPlan.StepResult slowNormRes = pSlowNorm.tick(100.0, false);
        check(pSlowNorm.isActive() && slowNormRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && slowNormRes.displayedBlocks().size() == 4
            && StreamRevealText.textLength(slowNormRes.displayedBlocks().get(3)) == 1,
            "100ms stutter crossing barrier reveals post-barrier normal block from 1st grapheme instead of wiping it out");

        // 8) Post-barrier lone 1-grapheme emoji block immediately before 2nd barrier + huge block,
        //    and post-barrier clamp landing on a lone 1-char block before a tail block (never loops, never emits empty)
        StreamRevealPlan pLoneBarrier = new StreamRevealPlan();
        pLoneBarrier.snap(List.of(head(msgId)), true);
        StreamRevealPlan.StepResult loneRes = pLoneBarrier.onTargetUpdate(List.of(
            head(msgId), asstPara("b0", msgId, "Hi"),
            new DividerBlock("d7", msgId, "assistant"), asstPara("b1", msgId, "\uD83D\uDE00"),
            new DividerBlock("d8", msgId, "assistant"), asstPara("b2", msgId, "Z".repeat(2401)),
            foot(msgId)), false, false);
        check(pLoneBarrier.isActive() && loneRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && loneRes.displayedBlocks().size() == 6
            && StreamRevealText.textLength(loneRes.displayedBlocks().get(5))
                == 2401 - StreamRevealPlan.CLAMP_TAIL_CHARS,
            "lone 1-grapheme block between two barriers advances cleanly and clamps 2nd post-barrier huge block");

        StreamRevealPlan pClampLone = new StreamRevealPlan();
        pClampLone.snap(List.of(head(msgId)), true);
        StreamRevealPlan.StepResult clampLoneRes = pClampLone.onTargetUpdate(List.of(
            head(msgId), asstPara("b0", msgId, "Hi"),
            new DividerBlock("d9", msgId, "assistant"),
            asstPara("b1", msgId, "A".repeat(2161)),
            asstPara("b2", msgId, "X"),
            asstPara("b3", msgId, "Y".repeat(239)),
            foot(msgId)), false, false);
        check(pClampLone.isActive() && clampLoneRes.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && clampLoneRes.displayedBlocks().size() == 6
            && "X".equals(StreamRevealText.textOf(clampLoneRes.displayedBlocks().get(4)))
            && StreamRevealText.textLength(clampLoneRes.displayedBlocks().get(5)) == 1,
            "post-barrier clamp landing on lone 1-char block advances to tail block with 1 visible grapheme");
    }

    private static void testBurstyPacingSmoothnessAndBarriers() {
        String msgId = "live:burst:a0";
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        // Pre-first-token thinking delay (5 seconds) must NOT pollute arrival rate estimator
        plan.onIdleElapsed(5000.0);

        StringBuilder acc = new StringBuilder();
        double maxCps = 0.0;
        double maxFrameStepCps = 0.0;
        double prevCps = -1.0;
        int idleFrames = 0;
        int activeFrames = 0;

        // Simulate 10 irregular upstream bursts (90..150 chars every ~800ms = ~150 cps average)
        int[] burstSizes = { 120, 140, 95, 150, 110, 135, 100, 145, 115, 130 };
        int[] gapFrames = { 48, 54, 42, 60, 45, 52, 40, 56, 46, 48 }; // at 16.67ms/frame => 667ms..1000ms gaps!
        for (int b = 0; b < burstSizes.length; b++) {
            acc.append("平滑流式速率控制压测".repeat(burstSizes[b] / 10)).append("X".repeat(burstSizes[b] % 10));
            plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, acc.toString())), true, false);
            double idleMsThisGap = 0.0;
            for (int f = 0; f < gapFrames[b]; f++) {
                if (plan.isActive()) {
                    plan.tick(16.67, false);
                    double cps = plan.currentCharsPerSecond();
                    if (cps > maxCps) maxCps = cps;
                    if (prevCps > 0.0) {
                        double jump = Math.abs(cps - prevCps);
                        if (jump > maxFrameStepCps) maxFrameStepCps = jump;
                    }
                    prevCps = cps;
                    activeFrames++;
                } else {
                    idleFrames++;
                    idleMsThisGap += 16.67;
                }
            }
            if (!plan.isActive() && idleMsThisGap > 0.0) {
                plan.onIdleElapsed(idleMsThisGap);
            }
        }
        // Old memoryless tau=150ms spiked >1000 cps and froze ~45% of frames; new pacer stays smooth & continuous
        check(maxCps < 360.0, "bursty ~150cps stream never spikes into rocket mode (maxCps=" + maxCps + ")");
        check(maxFrameStepCps < 65.0, "frame-to-frame velocity change is inertia-damped (maxJump=" + maxFrameStepCps + ")");
        check(idleFrames < (activeFrames + idleFrames) * 0.12,
            "650ms playout cushion absorbs 0.7s-1.0s burst gaps with <12% stall (idle=" + idleFrames + "/" + (activeFrames + idleFrames) + ")");

        // Barrier classification: DividerBlock / TableBlock / MathBlock do NOT trigger urgent 4x ending surge while live
        DividerBlock div = new DividerBlock("div_live", msgId, "assistant");
        TableBlock tbl = new TableBlock("tbl_live", msgId, "assistant", List.of("A"), List.of(List.of("1")), List.of("left"));
        MathBlock math = new MathBlock("math_live", msgId, "assistant", "E=mc^2", "E=mc²", List.of(), false);
        List<UiBlock> contentFlow = List.of(head(msgId), asstPara("p1", msgId, "A".repeat(120)), div, tbl, math,
            asstPara("p2", msgId, "B".repeat(150)));
        check(!StreamRevealText.hasUrgentBarrierAhead(contentFlow, 1),
            "Divider/Table/Math inside live assistant prose are content flow, NOT urgent barriers");
        check(StreamRevealText.countAllQueuedPaceable(contentFlow, 1, 20) >= 250,
            "countAllQueuedPaceable looks across Divider/Table/Math so velocity never dips before dividers");

        ToolGroupBlock tg = new ToolGroupBlock("tg_urg", msgId, "assistant", "running", "1 tool", "running", false, List.of());
        List<UiBlock> withTool = List.of(head(msgId), asstPara("p1", msgId, "A".repeat(120)), tg);
        check(StreamRevealText.hasUrgentBarrierAhead(withTool, 1),
            "ToolGroupBlock ahead IS an urgent barrier that accelerates prose drain");
    }

    /** v1 回归：直播中排空会调用 snap() 清空 pacer，下一包冷启动冲到 ~300cps；现在排空必须保留速率记忆。 */
    private static void testMidTurnDrainKeepsPacerMemory() {
        String msgId = "live:drain:a0";
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        String acc = "第一包".repeat(10);
        plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, acc)), true, false);
        int guard = 0;
        while (plan.isActive() && guard++ < 2000) plan.tick(16.0, false);
        check(!plan.isActive(), "precondition: first chunk drained while still live");
        acc += "第二包".repeat(12);
        plan.onIdleElapsed(400.0);
        plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, acc)), true, false);
        while (plan.isActive() && guard++ < 4000) plan.tick(16.0, false);
        plan.onIdleElapsed(1100.0);
        acc += "大包".repeat(110);
        plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, acc)), true, false);
        double maxCps = 0.0;
        for (int f = 0; f < 60 && plan.isActive(); f++) {
            plan.tick(16.0, false);
            maxCps = Math.max(maxCps, plan.currentCharsPerSecond());
        }
        check(maxCps < 240.0, "220-char burst after 1.1s mid-turn pause does NOT cold-start into rocket mode (maxCps=" + maxCps + ")");
        plan.onLiveStreamingChanged(false);
        while (plan.isActive() && guard++ < 8000) plan.tick(16.0, false);
        check(!plan.isActive(), "turn end drains cleanly");
    }

    /** 分包不变性 + gemini 式 180~240 字/1.0~1.4s 突发：第 3 包之后几乎不再停顿，速度无尖峰。 */
    private static void testSplitBurstNoSpikeAndGeminiTimeline() {
        String msgId = "live:gem:a0";
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        plan.onIdleElapsed(4000.0);
        java.util.Random rnd = new java.util.Random(7);
        StringBuilder acc = new StringBuilder();
        double dt = 1000.0 / 144.0, idleMs = 0.0, maxCps = 0.0;
        int stall = 0, frames = 0;
        for (int b = 0; b < 12; b++) {
            int n = 180 + rnd.nextInt(61), first = 10 + rnd.nextInt(10);
            int gapFrames = (int) ((1000 + rnd.nextInt(400)) / dt), splitFrames = (int) (45 / dt);
            for (int f = 0; f < gapFrames; f++) {
                int add = f == 0 ? first : (f == splitFrames ? n - first : 0);
                if (add > 0) {
                    acc.append("流".repeat(add));
                    if (!plan.isActive() && idleMs > 0.0) plan.onIdleElapsed(idleMs);
                    idleMs = 0.0;
                    plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, acc.toString())), true, false);
                }
                if (plan.isActive()) plan.tick(dt, false); else idleMs += dt;
                if (b >= 3) {
                    frames++;
                    if (!plan.isActive()) stall++;
                    if (plan.isActive()) maxCps = Math.max(maxCps, plan.currentCharsPerSecond());
                }
            }
        }
        check(maxCps < 300.0, "split sub-packets (15 chars then ~200 chars 45ms later) never spike the rate (maxCps=" + maxCps + ")");
        check(stall < frames * 0.02, "adaptive jitter buffer absorbs 1.0-1.4s gaps: stall frames " + stall + "/" + frames);
    }

    private static void testProseUnmergeAndRollingRemergeZeroRewind() {
        String msgId = "live:unmerge:a0";
        String p1 = "First paragraph with thirty-seven ch."; // 37 chars
        String p2Part = "Second paragraph already revealed deep into sentence"; // 52 chars
        String p2Full = p2Part + "\nNow second paragraph gets a newline and safeSplit freezes p1!";

        // 1) ui-blocks.js live sequence: MsgProse("s0b0:prose", p1 + "\n\n" + p2Part) -> splits into [Para("s0b0", p1), Para("s0b1", p2Full)]
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        MsgProseBlock merged01 = new MsgProseBlock("s0b0:prose", msgId, "assistant", p1 + "\n\n" + p2Part, List.of());
        plan.onTargetUpdate(List.of(head(msgId), merged01), true, false);
        while (plan.isActive() && plan.revealedChars() < p1.length() + 2 + 30) {
            plan.tick(16.0, false);
        }
        int shownInP2BeforeSplit = plan.revealedChars() - (p1.length() + 2);
        check(shownInP2BeforeSplit >= 30, "precondition: revealed >=30 chars into p2 inside MsgProse (" + shownInP2BeforeSplit + ")");

        StreamRevealPlan.StepResult afterSplit = plan.onTargetUpdate(
            List.of(head(msgId), asstPara("s0b0", msgId, p1), asstPara("s0b1", msgId, p2Full)), true, false);
        check(afterSplit.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && plan.isActive(),
            "MsgProse -> Paragraph+Paragraph split emits structural update and continues gliding");
        check(afterSplit.displayedBlocks().size() == 3
            && p1.equals(StreamRevealText.textOf(afterSplit.displayedBlocks().get(1))),
            "frozen p1 remains 100% intact after un-merge");
        int shownInP2AfterSplit = StreamRevealText.textLength(afterSplit.displayedBlocks().get(2));
        check(shownInP2AfterSplit >= shownInP2BeforeSplit,
            "MsgProse -> Paragraph+Paragraph split NEVER rewinds p2 (" + shownInP2AfterSplit + " vs " + shownInP2BeforeSplit + ")");

        // 2) Rolling re-merge: [Para("s0b0", p1), MsgProse("s0b1:prose", p2Full + "\n\n" + p3Part)]
        //    -> [MsgProse("s0b0:prose", p1 + "\n\n" + p2Full), Para("s0b2", p3Full)]
        String p3Part = "Third paragraph also partially revealed before p2 freezes";
        String p3Full = p3Part + "\nAnd now p3 has a newline too!";
        MsgProseBlock merged12 = new MsgProseBlock("s0b1:prose", msgId, "assistant", p2Full + "\n\n" + p3Part, List.of());
        plan.onTargetUpdate(List.of(head(msgId), asstPara("s0b0", msgId, p1), merged12), true, false);
        while (plan.isActive() && (plan.frontierIndex() < 2 || plan.revealedChars() < p2Full.length() + 2 + 22)) {
            plan.tick(16.0, false);
        }
        int shownInP3Before = plan.revealedChars() - (p2Full.length() + 2);
        check(shownInP3Before >= 22, "precondition: revealed >=22 chars into p3 inside s0b1:prose (" + shownInP3Before + ")");

        MsgProseBlock remerged01 = new MsgProseBlock("s0b0:prose", msgId, "assistant", p1 + "\n\n" + p2Full, List.of());
        StreamRevealPlan.StepResult afterRemerge = plan.onTargetUpdate(
            List.of(head(msgId), remerged01, asstPara("s0b2", msgId, p3Full)), true, false);
        check(afterRemerge.displayedBlocks().size() == 3
            && (p1 + "\n\n" + p2Full).equals(StreamRevealText.textOf(afterRemerge.displayedBlocks().get(1))),
            "re-merged s0b0:prose (p1+p2) stays 100% intact");
        int shownInP3After = StreamRevealText.textLength(afterRemerge.displayedBlocks().get(2));
        check(shownInP3After >= shownInP3Before,
            "rolling re-merge NEVER rewinds p3 (" + shownInP3After + " vs " + shownInP3Before + ")");
    }
}
