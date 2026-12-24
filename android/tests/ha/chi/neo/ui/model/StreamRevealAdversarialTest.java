package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 纯 JVM 极端对抗性压力与混沌模糊测试（零 android.jar 依赖）：
 * - 5,000+ 次 Unicode 字素簇/孤立代理/ZWJ/国旗/Zalgo/CRLF 边界切割不变式检验；
 * - NaN / ±Infinity / 负值 / 极大 dtMs 毒丸注入（验证永不污染 accumDtMs/charCarry 或死循环）；
 * - 前置历史块删除/插入、PermCard 消失、mergeProse 并发偏移、静默历史刷新等结构突变攻击；
 * - 500 轮确定性随机混沌会话（~50,000+ 状态跃迁），逐帧校验无崩溃、无空块、无劈断代理对、
 *   Span/Token 合法裁剪、CodeBlock closed 缓存护栏、有界收敛与 0 空转。
 */
public final class StreamRevealAdversarialTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ParagraphBlock asstPara(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static ParagraphBlock asstPara(String id, String msgId, String variant, int level, int indent,
            String marker, boolean checked, String text, List<InlineSpan> spans) {
        return new ParagraphBlock(id, msgId, "assistant", variant, level, indent, marker, checked, text, spans);
    }

    private static MsgHeaderBlock head(String msgId) {
        return new MsgHeaderBlock(msgId + ":head", msgId, "assistant", "Antigravity", "", true);
    }

    private static MsgFooterBlock foot(String msgId) {
        return new MsgFooterBlock(msgId + ":foot", msgId, "assistant", "", "", false);
    }

    private static PermCardBlock perm(String id, String msgId) {
        return new PermCardBlock(id, msgId, "assistant", id, "Bash", "echo hi", "", "", false);
    }

    public static void main(String[] args) {
        testUnicodeGraphemeTorture();
        testNaNAndExtremeDtPoison();
        testEarlierShiftPermAndHistoryGuards();
        testSurrogateCommonPrefixBoundary();
        testBrutalRandomizedChaosFuzz();
        System.out.println("PASS StreamRevealAdversarialTest (" + passed + " assertions)");
    }

    private static void testUnicodeGraphemeTorture() {
        String[] corpus = {
            "A\uD83D\uDE00B\uD83D\uDE80C\uD840\uDC00D",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66", // family ZWJ
            "\uD83D\uDC69\uD83C\uDFFD\u200D\u2764\uFE0F\u200D\uD83D\uDC8B\u200D\uD83D\uDC68\uD83C\uDFFE", // skin tone kiss ZWJ
            "\uD83C\uDDE8\uD83C\uDDF3\uD83C\uDDFA\uD83C\uDDF8\uD83C\uDDEF\uD83C\uDDF5", // 3 flags
            "\uD83C\uDDE8\uD83C\uDDF3\uD83C\uDDFA", // odd 3 regional indicators
            "1\uFE0F\u20E32\uFE0F\u20E3", // keycap enclosing mark
            "a\r\nb\r\r\nc\r", // CRLF + lone CR
            "e\u0301\u0302\u0303\u0304" + "\u0301".repeat(40) + "X", // Zalgo flood
            "\u200D\u200D\uD83D\uDE00\u200D", // lone/leading/trailing ZWJ
            "\uD83D" + "A" + "\uDE00" + "\uDE00\uD83D", // malformed/reversed surrogates
            "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F", // England tag flag
            "a\u200D\r\nb\u200D\nc", // ZWJ immediately before CRLF / LF
            "\u200D".repeat(50) + "Z", // pathological ZWJ flood
            "你好\uD83D\uDC69\u200D\uD83D\uDCBB世界\r\ncafe\u0301!",
        };
        // Explicit ZWJ mid-cluster targetLen checks (budget landing immediately after U+200D)
        String fam = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66";
        check(StreamRevealText.safeCutIndex(fam, 3) == fam.length(),
            "ZWJ family cut right after first U+200D keeps entire family intact (got " + StreamRevealText.safeCutIndex(fam, 3) + ")");
        check(StreamRevealText.safeCutIndex(fam, 6) == fam.length(),
            "ZWJ family cut right after second U+200D keeps entire family intact");
        check(StreamRevealText.safeCutIndex("a\u200D\r\nb", 1) == 2,
            "ZWJ before CRLF never swallows \\r to split CRLF (got " + StreamRevealText.safeCutIndex("a\u200D\r\nb", 1) + ")");
        for (String s : corpus) {
            int len = s.length();
            check(StreamRevealText.safeCutIndex(s, -100) == 0, "neg target -> 0");
            check(StreamRevealText.safeCutIndex(s, 0) == 0, "zero target -> 0");
            check(StreamRevealText.safeCutIndex(s, len) == len, "exact len -> len");
            check(StreamRevealText.safeCutIndex(s, len + 50) == len, "over len -> len");
            for (int t = 1; t <= len; t++) {
                int cut = StreamRevealText.safeCutIndex(s, t);
                check(cut >= t && cut <= len, "cut monotone & bounded: t=" + t + " cut=" + cut + " len=" + len);
                if (cut > 0 && cut < len) {
                    check(!(Character.isHighSurrogate(s.charAt(cut - 1)) && Character.isLowSurrogate(s.charAt(cut))),
                        "never splits valid surrogate pair at cut=" + cut);
                    check(!(s.charAt(cut - 1) == '\r' && s.charAt(cut) == '\n'),
                        "never splits CRLF at cut=" + cut);
                }
            }
            // Verify stepping by 1 always terminates in <= len steps
            int pos = 0, steps = 0;
            while (pos < len && steps <= len + 1) {
                int next = StreamRevealText.safeCutIndex(s, pos + 1);
                check(next > pos, "strictly advances from " + pos + " to " + next);
                pos = next;
                steps++;
            }
            check(pos == len, "stepping reaches end for all Unicode torture strings");
        }

        // Randomized span & token clipping torture (1,000 iterations)
        Random rng = new Random(0xC0FFEE1234L);
        for (int iter = 0; iter < 500; iter++) {
            int n = 1 + rng.nextInt(120);
            StringBuilder sb = new StringBuilder(n);
            for (int i = 0; i < n; i++) {
                int r = rng.nextInt(10);
                if (r == 0) sb.append("\uD83D\uDE00");
                else if (r == 1) sb.append("\r\n");
                else if (r == 2) sb.append('\u0301');
                else sb.append((char) ('a' + rng.nextInt(26)));
            }
            String txt = sb.toString();
            int actualLen = txt.length();
            List<InlineSpan> spans = new ArrayList<>();
            List<CodeToken> tokens = new ArrayList<>();
            int spanCnt = rng.nextInt(12);
            for (int k = 0; k < spanCnt; k++) {
                int a = rng.nextInt(actualLen + 5) - 2;
                int b = a + rng.nextInt(20);
                spans.add(new InlineSpan(a, b, "bold", ""));
                tokens.add(new CodeToken(a, b, "kw"));
            }
            ParagraphBlock pb = asstPara("p" + iter, "live:r:a0", "body", 0, 0, "", false, txt, spans);
            CodeBlock cb = new CodeBlock("c" + iter, "live:r:a0", "assistant", "java", txt, tokens, true,
                StreamRevealText.countLines(txt), true);
            for (int probe = 0; probe < 5; probe++) {
                int cutReq = rng.nextInt(actualLen + 10) - 3;
                UiBlock sp = StreamRevealText.sliceBlock(pb, cutReq);
                UiBlock sc = StreamRevealText.sliceBlock(cb, cutReq);
                check(sp instanceof ParagraphBlock, "para slice stays ParagraphBlock");
                ParagraphBlock ps = (ParagraphBlock) sp;
                if (ps.text().length() < actualLen) {
                    for (InlineSpan s : ps.spans()) {
                        check(s.start() >= 0 && s.end() > s.start() && s.end() <= ps.text().length(),
                            "clipped InlineSpan in bounds: " + s + " vs len=" + ps.text().length());
                    }
                } else {
                    check(ps == pb, "full ParagraphBlock slice returns original reference");
                }
                CodeBlock cs = (CodeBlock) sc;
                if (cs.code().length() < actualLen) {
                    for (CodeToken tk : cs.tokens()) {
                        check(tk.start() >= 0 && tk.end() > tk.start() && tk.end() <= cs.code().length(),
                            "clipped CodeToken in bounds: " + tk + " vs len=" + cs.code().length());
                    }
                    check(!cs.closed() && !cs.truncated(), "partial CodeBlock must have closed=false, truncated=false");
                } else {
                    check(cs == cb, "full CodeBlock slice returns original reference");
                }
            }
        }
    }

    private static void testNaNAndExtremeDtPoison() {
        String msgId = "live:nan:a0";
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        String full = "Poison dtMs test: NaN, +/-Infinity, negative, zero, and huge frame times must never wedge the revealer!";
        plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, full)), true, false);
        check(plan.isActive(), "active before poison ticks");

        // Inject IEEE-754 poison values!
        plan.tick(Double.NaN, false);
        plan.tick(Double.NaN, true);
        plan.tick(Double.POSITIVE_INFINITY, false);
        plan.tick(Double.NEGATIVE_INFINITY, false);
        plan.tick(0.0, false);
        plan.tick(-9999.0, false);
        plan.tick(1e12, false);
        plan.tick(Double.MIN_VALUE, false);

        // Must still drain cleanly to completion in bounded ticks!
        int ticks = 0;
        StreamRevealPlan.StepResult last = null;
        while (plan.isActive() && ticks++ < 300) {
            last = plan.tick(16.0, false);
        }
        check(!plan.isActive(), "plan recovers from NaN/Inf/negative dtMs and finishes (ticks=" + ticks + ")");
        check(last != null && last.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT
            && full.equals(StreamRevealText.textOf(last.displayedBlocks().get(1))),
            "final block matches authoritative text after dtMs poison");
        StreamRevealPlan.StepResult idle = plan.tick(Double.NaN, false);
        check(idle.kind() == StreamRevealPlan.ActionKind.NONE && !idle.needMoreFrames(), "idle NaN tick is safe no-op");
    }

    private static void testEarlierShiftPermAndHistoryGuards() {
        String msgId = "live:shift:a0";

        // 1) Active live reply after historical messages: deleting an earlier historical block MUST NOT re-type history or rewind live block!
        StreamRevealPlan pHist = new StreamRevealPlan();
        List<UiBlock> init = List.of(
            new MsgHeaderBlock("m0:head", "m0", "assistant", "Antigravity", "", false),
            asstPara("m0:b0", "m0", "Historical paragraph zero that was already shown long ago."),
            asstPara("m1:b0", "m1", "Historical paragraph one that must NEVER vanish or re-typewrite!"),
            head(msgId)
        );
        pHist.snap(init, true);
        List<UiBlock> step1 = new ArrayList<>(init);
        step1.add(asstPara("live:b0", msgId, "Streaming live text that has already revealed several characters here."));
        pHist.onTargetUpdate(step1, true, false);
        for (int i = 0; i < 4; i++) pHist.tick(16.0, false);
        int revBeforeDelete = pHist.revealedChars();
        check(pHist.isActive() && revBeforeDelete > 5 && revBeforeDelete < 65,
            "precondition: live block partially revealed (" + revBeforeDelete + ")");

        // Delete m0:b0 (index 1) while live:b0 grows!
        List<UiBlock> afterHistDel = List.of(
            init.get(0),
            init.get(2), // m1:b0 shifted from index 2 -> 1!
            head(msgId),
            asstPara("live:b0", msgId, "Streaming live text that has already revealed several characters here. Plus more!")
        );
        StreamRevealPlan.StepResult resHistDel = pHist.onTargetUpdate(afterHistDel, true, false);
        check(resHistDel.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && pHist.isActive(),
            "historical deletion triggers structural submit and keeps live block active");
        check(resHistDel.displayedBlocks().size() == 4,
            "m1:b0 is NOT hidden/re-typed (displayed size=" + resHistDel.displayedBlocks().size() + ")");
        check(init.get(2).equals(resHistDel.displayedBlocks().get(1)),
            "shifted historical block m1:b0 remains 100% intact");
        int revAfterDelete = StreamRevealText.textLength(resHistDel.displayedBlocks().get(3));
        check(revAfterDelete >= revBeforeDelete,
            "live:b0 NEVER rewinds on earlier historical block deletion (" + revAfterDelete + " < " + revBeforeDelete + ")");

        // 2) Active live reply with PermCard BEFORE live paragraph: perm_resolved deletes PermCard -> ZERO rewind!
        StreamRevealPlan pPerm = new StreamRevealPlan();
        pPerm.snap(List.of(head(msgId), perm("pc1", msgId)), true);
        pPerm.onTargetUpdate(List.of(head(msgId), perm("pc1", msgId),
            asstPara("s1b0", msgId, "Assistant explanation streaming right below the permission card...")), true, false);
        for (int i = 0; i < 4; i++) pPerm.tick(16.0, false);
        int revBeforePerm = pPerm.revealedChars();
        check(pPerm.isActive() && revBeforePerm > 5, "precondition: s1b0 partially revealed (" + revBeforePerm + ")");

        StreamRevealPlan.StepResult afterPermDel = pPerm.onTargetUpdate(List.of(head(msgId),
            asstPara("s1b0", msgId, "Assistant explanation streaming right below the permission card... and continuing!")), true, false);
        check(afterPermDel.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && pPerm.isActive(),
            "perm_resolved removal emits structural update");
        int revAfterPerm = StreamRevealText.textLength(afterPermDel.displayedBlocks().get(1));
        check(revAfterPerm >= revBeforePerm,
            "perm_resolved removal NEVER rewinds s1b0 (" + revAfterPerm + " < " + revBeforePerm + ")");

        // 3) IDLE live reply with PermCard BEFORE live paragraph: perm_resolved deletes PermCard + appends footer (0 new text, liveStreaming=false) -> snaps immediately!
        StreamRevealPlan pPermIdle = new StreamRevealPlan();
        pPermIdle.snap(List.of(head(msgId), perm("pc2", msgId),
            asstPara("s1b0", msgId, "Already fully displayed text.")), false);
        StreamRevealPlan.StepResult idlePermRes = pPermIdle.onTargetUpdate(
            List.of(head(msgId), asstPara("s1b0", msgId, "Already fully displayed text."), foot(msgId)), false, false);
        check(!pPermIdle.isActive() && !idlePermRes.needMoreFrames() && idlePermRes.displayedBlocks().size() == 3,
            "perm_resolved deletion with 0 new text snaps immediately without re-typing s1b0");

        // 4) Active live reply where a NoteBlock is INSERTED BEFORE the streaming paragraph -> ZERO rewind!
        StreamRevealPlan pIns = new StreamRevealPlan();
        pIns.snap(List.of(head(msgId)), true);
        pIns.onTargetUpdate(List.of(head(msgId),
            asstPara("b0", msgId, "Streaming paragraph when a status note suddenly gets inserted above it.")), true, false);
        for (int i = 0; i < 4; i++) pIns.tick(16.0, false);
        int revBeforeIns = pIns.revealedChars();
        NoteBlock note = new NoteBlock("n0", msgId, "assistant", "nk0", "info", "Background task finished");
        StreamRevealPlan.StepResult afterIns = pIns.onTargetUpdate(List.of(head(msgId), note,
            asstPara("b0", msgId, "Streaming paragraph when a status note suddenly gets inserted above it. More!")), true, false);
        check(afterIns.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT && afterIns.displayedBlocks().size() == 3,
            "earlier NoteBlock insertion shifts b0 cleanly");
        int revAfterIns = StreamRevealText.textLength(afterIns.displayedBlocks().get(2));
        check(revAfterIns >= revBeforeIns,
            "earlier NoteBlock insertion NEVER rewinds b0 (" + revAfterIns + " < " + revBeforeIns + ")");

        // 5) Simultaneous historical deletion + mergeProse on live message -> ZERO history re-type & ZERO prose rewind!
        StreamRevealPlan pCombo = new StreamRevealPlan();
        List<UiBlock> comboInit = List.of(
            asstPara("h0", "m0", "Old message 0"),
            asstPara("h1", "m1", "Old message 1 stay intact!"),
            head(msgId),
            asstPara("s0b0", msgId, "First live para.")
        );
        pCombo.snap(comboInit, true);
        List<UiBlock> comboStep1 = new ArrayList<>(comboInit);
        comboStep1.add(asstPara("s0b1", msgId, "Second live para currently streaming out smoothly right now."));
        pCombo.onTargetUpdate(comboStep1, true, false);
        for (int i = 0; i < 4; i++) pCombo.tick(16.0, false);
        int revB1 = pCombo.revealedChars();
        check(pCombo.isActive() && revB1 > 5, "precondition: s0b1 revealed (" + revB1 + ")");

        MsgProseBlock merged = new MsgProseBlock("s0b0:prose", msgId, "assistant",
            "First live para.\n\nSecond live para currently streaming out smoothly right now. And more!", List.of());
        List<UiBlock> comboStep2 = List.of(
            comboInit.get(1), // h0 deleted, h1 shifted 1 -> 0!
            head(msgId),
            merged
        );
        StreamRevealPlan.StepResult comboRes = pCombo.onTargetUpdate(comboStep2, true, false);
        check(comboRes.displayedBlocks().size() == 3 && comboInit.get(1).equals(comboRes.displayedBlocks().get(0)),
            "h1 stays intact during simultaneous hist delete + mergeProse");
        String shownMerged = StreamRevealText.textOf(comboRes.displayedBlocks().get(2));
        check(shownMerged.startsWith("First live para.\n\n")
                && shownMerged.length() >= "First live para.\n\n".length() + revB1,
            "mergeProse during hist delete preserves all revealed chars: " + shownMerged);

        // 6) Silent refresh replaces old live blocks with persisted history (non-live msgIds) + new live turn while liveStreaming=true:
        //    persisted history MUST appear immediately in prefix (never typewritten!), while new live turn glides smoothly!
        StreamRevealPlan pRef = new StreamRevealPlan();
        pRef.snap(List.of(head("live:old:a0")), true);
        pRef.onTargetUpdate(List.of(head("live:old:a0"), asstPara("live:old:b0", "live:old:a0", "Old live text...")), true, false);
        ParagraphBlock persisted0 = asstPara("p0:b0", "o0:m0", "Persisted historical reply 0 must NOT typewrite!");
        ParagraphBlock persisted1 = asstPara("p1:b0", "o0:m1", "Persisted historical reply 1 must NOT typewrite!");
        String newLive = "live:new:a0";
        ParagraphBlock freshLive = asstPara("live:new:b0", newLive, "Brand new live reply that SHOULD glide smoothly after history.");
        StreamRevealPlan.StepResult refRes = pRef.onTargetUpdate(
            List.of(persisted0, persisted1, head(newLive), freshLive), true, false);
        check(pRef.isActive() && refRes.displayedBlocks().size() == 4
            && persisted0.equals(refRes.displayedBlocks().get(0))
            && persisted1.equals(refRes.displayedBlocks().get(1))
            && StreamRevealText.textLength(refRes.displayedBlocks().get(3)) > 0
            && StreamRevealText.textLength(refRes.displayedBlocks().get(3)) < freshLive.text().length(),
            "silent refresh renders persisted history immediately and glides only new live turn");

        // 7) reconcileFromIdle appending persisted non-live history + new live turn (both non-empty & empty baseline)
        //    MUST NEVER typewrite persisted history blocks!
        StreamRevealPlan pIdleHist = new StreamRevealPlan();
        pIdleHist.snap(List.of(new MsgHeaderBlock("o0:m0:head", "o0:m0", "assistant", "Antigravity", "", false), persisted0), true);
        StreamRevealPlan.StepResult idleHistRes = pIdleHist.onTargetUpdate(List.of(
            new MsgHeaderBlock("o0:m0:head", "o0:m0", "assistant", "Antigravity", "", false),
            persisted0,
            new MsgHeaderBlock("o0:m1:head", "o0:m1", "assistant", "Antigravity", "", false),
            persisted1,
            head(newLive),
            freshLive
        ), true, false);
        check(pIdleHist.isActive() && idleHistRes.displayedBlocks().size() == 6
            && persisted1.equals(idleHistRes.displayedBlocks().get(3))
            && freshLive.blockId().equals(idleHistRes.displayedBlocks().get(5).blockId())
            && StreamRevealText.textLength(idleHistRes.displayedBlocks().get(5)) > 0
            && StreamRevealText.textLength(idleHistRes.displayedBlocks().get(5)) < freshLive.text().length(),
            "reconcileFromIdle never typewrites appended persisted history and glides only new live turn");

        StreamRevealPlan pEmptyBase = new StreamRevealPlan();
        pEmptyBase.snap(List.of(), true);
        StreamRevealPlan.StepResult emptyBaseRes = pEmptyBase.onTargetUpdate(
            List.of(persisted0, persisted1, head(newLive), freshLive), true, false);
        check(pEmptyBase.isActive() && emptyBaseRes.displayedBlocks().size() == 4
            && persisted0.equals(emptyBaseRes.displayedBlocks().get(0))
            && persisted1.equals(emptyBaseRes.displayedBlocks().get(1))
            && freshLive.blockId().equals(emptyBaseRes.displayedBlocks().get(3).blockId()),
            "empty baseline with liveStreaming=true never typewrites persisted history");

        // 8) Null elements inside incoming block list must never throw NullPointerException
        List<UiBlock> withNull = new ArrayList<>();
        withNull.add(head(newLive));
        withNull.add(null);
        withNull.add(freshLive);
        StreamRevealPlan pNull = new StreamRevealPlan();
        StreamRevealPlan.StepResult nullRes = pNull.onTargetUpdate(withNull, true, false);
        check(nullRes.displayedBlocks().size() == 2, "null entries in block list are safely filtered without NPE");
    }

    private static void testSurrogateCommonPrefixBoundary() {
        // Two strings sharing high surrogate \uD83D but differing low surrogate (\uDE00 vs \uDE01)
        int cp = StreamRevealText.commonPrefixLen("Hi \uD83D\uDE00!", "Hi \uD83D\uDE01 more text");
        check(cp == 3, "commonPrefixLen must NOT split surrogate pair (got " + cp + ")");

        // Active reconcile where next text changes such that old revealedChars lands mid-surrogate
        String msgId = "live:sur:a0";
        StreamRevealPlan plan = new StreamRevealPlan();
        plan.snap(List.of(head(msgId)), true);
        plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, "0123456789abcdefghij")), true, false);
        while (plan.isActive() && plan.revealedChars() < 10) plan.tick(10.0, false);
        int r = plan.revealedChars();
        // Craft replacement with a surrogate pair straddling index r-1..r
        String prefix = "x".repeat(Math.max(1, r - 1));
        String tricky = prefix + "\uD83D\uDE00";
        StreamRevealPlan.StepResult res = plan.onTargetUpdate(List.of(head(msgId), asstPara("b0", msgId, tricky)), true, false);
        if (res.displayedBlocks() != null) {
            String t = StreamRevealText.textOf(res.displayedBlocks().get(1));
            check(!Character.isHighSurrogate(t.charAt(t.length() - 1)), "reconcile never emits lone high surrogate");
        }
        if (plan.isActive()) {
            check(plan.revealedChars() != prefix.length() + 1, "internal revealedChars never left mid-surrogate");
        }

        // Idle reconcile where next text is longer and has a surrogate pair straddling prevLast.length()
        StreamRevealPlan pIdleSur = new StreamRevealPlan();
        pIdleSur.snap(List.of(head(msgId), asstPara("b1", msgId, "1234567")), true);
        StreamRevealPlan.StepResult idleSur = pIdleSur.onTargetUpdate(
            List.of(head(msgId), asstPara("b1", msgId, "123456\uD83D\uDE0099999999")), true, false);
        if (idleSur.tailBlock() != null) {
            String t = StreamRevealText.textOf(idleSur.tailBlock());
            check(!Character.isHighSurrogate(t.charAt(t.length() - 1)), "reconcileFromIdle never emits lone high surrogate");
        }
    }

    private static void testBrutalRandomizedChaosFuzz() {
        Random rng = new Random(0xBADF00D5L);
        String[] tokensPool = {
            "hello ", "世界", "foo_bar", "\uD83D\uDE00", "\uD83D\uDC69\u200D\uD83D\uDCBB",
            "\uD83C\uDDE8\uD83C\uDDF3", "cafe\u0301 ", "a\r\nb", "12345 ", "**bold** ", "`code` "
        };

        int totalSteps = 0;
        for (int trial = 0; trial < 500; trial++) {
            StreamRevealPlan plan = new StreamRevealPlan();
            String msgId = "live:fuzz" + trial + ":a0";
            List<UiBlock> cur = new ArrayList<>();
            // Optional historical prefix
            int histCount = rng.nextInt(4);
            for (int h = 0; h < histCount; h++) {
                cur.add(asstPara("h" + h, "hist" + h, "History block " + h + " " + randomText(rng, tokensPool, 5)));
            }
            cur.add(head(msgId));
            plan.snap(cur, true);

            List<UiBlock> lastCommitted = new ArrayList<>(cur);
            int seq = 0;
            int ops = 30 + rng.nextInt(70);
            for (int op = 0; op < ops; op++) {
                totalSteps++;
                int action = rng.nextInt(100);
                if (action < 45) {
                    // Tick with wild frame times (120/144/60Hz, stutters, scrolling, occasional NaN/negative)
                    double dt;
                    int dtKind = rng.nextInt(20);
                    if (dtKind == 0) dt = Double.NaN;
                    else if (dtKind == 1) dt = -5.0;
                    else if (dtKind == 2) dt = Double.POSITIVE_INFINITY;
                    else if (dtKind < 8) dt = 6.94; // 144Hz
                    else if (dtKind < 14) dt = 8.33; // 120Hz
                    else if (dtKind < 18) dt = 16.67; // 60Hz
                    else dt = 1.0 + rng.nextDouble() * 150.0;
                    boolean scrolling = rng.nextInt(5) == 0;
                    StreamRevealPlan.StepResult r = plan.tick(dt, scrolling);
                    lastCommitted = verifyStepResult(plan, r, lastCommitted, "fuzz-tick trial=" + trial + " op=" + op);
                } else if (action < 85) {
                    // Mutate target list in chaotic ways
                    cur = mutateBlocks(rng, cur, msgId, tokensPool, seq++);
                    boolean live = rng.nextInt(5) != 0;
                    boolean forceSnap = rng.nextInt(25) == 0;
                    StreamRevealPlan.StepResult r = plan.onTargetUpdate(cur, live, forceSnap);
                    lastCommitted = verifyStepResult(plan, r, lastCommitted, "fuzz-update trial=" + trial + " op=" + op);
                } else if (action < 92) {
                    plan.onLiveStreamingChanged(rng.nextBoolean());
                } else if (action < 96) {
                    StreamRevealPlan.StepResult r = plan.snap(cur, rng.nextBoolean());
                    lastCommitted = verifyStepResult(plan, r, lastCommitted, "fuzz-snap trial=" + trial);
                } else {
                    // Reset and re-baseline
                    plan.reset();
                    check(!plan.isActive(), "inactive after reset");
                    StreamRevealPlan.StepResult r = plan.onTargetUpdate(cur, true, false);
                    lastCommitted = verifyStepResult(plan, r, lastCommitted, "fuzz-rebaseline trial=" + trial);
                }
            }

            // Drain phase: stop mutations, signal liveStreaming=false, MUST converge cleanly in bounded time!
            plan.onLiveStreamingChanged(false);
            int drainTicks = 0;
            while (plan.isActive() && drainTicks < 2000) {
                StreamRevealPlan.StepResult r = plan.tick(16.0, false);
                lastCommitted = verifyStepResult(plan, r, lastCommitted, "fuzz-drain trial=" + trial + " tick=" + drainTicks);
                drainTicks++;
            }
            check(!plan.isActive(), "fuzz trial=" + trial + " failed to drain within 2000 ticks (rem="
                + StreamRevealText.countPaceableRemaining(plan.authoritativeTarget(), plan.frontierIndex(), plan.revealedChars()) + ")");
            check(lastCommitted.equals(plan.authoritativeTarget()),
                "fuzz trial=" + trial + " final displayed list mismatches authoritativeTarget");

            // Zero idle updates check
            for (int idle = 0; idle < 10; idle++) {
                StreamRevealPlan.StepResult r = plan.tick(16.0, false);
                check(r.kind() == StreamRevealPlan.ActionKind.NONE && !r.needMoreFrames(),
                    "zero idle redraws once caught up (trial=" + trial + ")");
            }
        }
        check(totalSteps > 20000, "executed >20,000 chaos transitions (actual=" + totalSteps + ")");
    }

    private static List<UiBlock> verifyStepResult(
        StreamRevealPlan plan, StreamRevealPlan.StepResult r, List<UiBlock> lastCommitted, String ctx
    ) {
        check(r != null, ctx + ": non-null StepResult");
        if (r.kind() == StreamRevealPlan.ActionKind.NONE) {
            check(r.needMoreFrames() == plan.isActive(), ctx + ": NONE needMoreFrames matches isActive");
            return lastCommitted;
        }
        if (r.kind() == StreamRevealPlan.ActionKind.STRUCTURAL_SUBMIT) {
            List<UiBlock> disp = r.displayedBlocks();
            check(disp != null, ctx + ": structural submit has non-null list");
            if (plan.isActive()) {
                check(r.needMoreFrames(), ctx + ": active structural submit needs more frames");
                check(!disp.isEmpty(), ctx + ": active displayed list not empty");
                UiBlock tail = disp.get(disp.size() - 1);
                verifyBlockIntegrity(tail, plan.authoritativeTarget().get(disp.size() - 1), true, ctx);
                // All blocks before frontier must match authoritativeTarget exactly
                for (int i = 0; i < disp.size() - 1; i++) {
                    check(disp.get(i).equals(plan.authoritativeTarget().get(i)),
                        ctx + ": prefix block " + i + " matches authoritativeTarget");
                }
            } else {
                check(!r.needMoreFrames(), ctx + ": idle structural submit needs 0 more frames");
                check(disp.equals(plan.authoritativeTarget()), ctx + ": snapped list equals authoritativeTarget");
            }
            return new ArrayList<>(disp);
        }
        // IN_PLACE_TAIL_UPDATE
        check(plan.isActive() && r.needMoreFrames(), ctx + ": in-place update implies active & needMoreFrames");
        int idx = r.tailIndex();
        UiBlock tb = r.tailBlock();
        check(tb != null && idx >= 0 && idx == lastCommitted.size() - 1,
            ctx + ": in-place index matches last committed tail (" + idx + " vs " + (lastCommitted.size() - 1) + ")");
        check(StreamRevealText.sameStructure(lastCommitted.get(idx), tb),
            ctx + ": in-place tail preserves ViewType/structure");
        verifyBlockIntegrity(tb, plan.authoritativeTarget().get(idx), true, ctx);
        List<UiBlock> updated = new ArrayList<>(lastCommitted);
        updated.set(idx, tb);
        return updated;
    }

    private static void verifyBlockIntegrity(UiBlock emitted, UiBlock auth, boolean partial, String ctx) {
        if (StreamRevealText.isPaceable(emitted)) {
            String txt = StreamRevealText.textOf(emitted);
            if (partial) {
                check(!txt.isEmpty(), ctx + ": partial frontier block MUST NEVER be empty string");
            }
            if (!txt.isEmpty()) {
                check(!Character.isHighSurrogate(txt.charAt(txt.length() - 1)),
                    ctx + ": emitted text must not end on unpaired high surrogate");
            }
            if (emitted instanceof ParagraphBlock pb) {
                for (InlineSpan sp : pb.spans()) {
                    check(sp.start() >= 0 && sp.end() > sp.start() && sp.end() <= txt.length(),
                        ctx + ": ParagraphBlock span out of bounds");
                }
            } else if (emitted instanceof MsgProseBlock mp) {
                for (InlineSpan sp : mp.spans()) {
                    check(sp.start() >= 0 && sp.end() > sp.start() && sp.end() <= txt.length(),
                        ctx + ": MsgProseBlock span out of bounds");
                }
            } else if (emitted instanceof CodeBlock cb && auth instanceof CodeBlock acb) {
                for (CodeToken tk : cb.tokens()) {
                    check(tk.start() >= 0 && tk.end() > tk.start() && tk.end() <= txt.length(),
                        ctx + ": CodeBlock token out of bounds");
                }
                if (txt.length() < acb.code().length()) {
                    check(!cb.closed(), ctx + ": partial CodeBlock must have closed=false");
                }
            }
        }
    }

    private static List<UiBlock> mutateBlocks(Random rng, List<UiBlock> cur, String msgId, String[] pool, int seq) {
        List<UiBlock> next = new ArrayList<>(cur);
        int mut = rng.nextInt(12);
        if (next.isEmpty() || mut == 0) {
            // Append new paragraph or code block (occasionally huge > 2500 chars)
            boolean huge = rng.nextInt(15) == 0;
            String txt = huge ? "M".repeat(2600 + rng.nextInt(1000)) : randomText(rng, pool, 2 + rng.nextInt(18));
            if (rng.nextInt(4) == 0) {
                next.add(makeCode("c" + seq, msgId, txt, rng.nextBoolean()));
            } else {
                next.add(makePara("p" + seq, msgId, "body", txt, rng));
            }
        } else if (mut <= 3) {
            // Grow tail block if paceable
            int last = next.size() - 1;
            UiBlock b = next.get(last);
            String extra = (rng.nextInt(25) == 0) ? "G".repeat(2500) : randomText(rng, pool, 1 + rng.nextInt(10));
            if (b instanceof ParagraphBlock pb && "assistant".equals(pb.role())) {
                String nt = pb.text() + extra;
                next.set(last, makePara(pb.blockId(), pb.msgId(), pb.variant(), nt, rng));
            } else if (b instanceof MsgProseBlock mp) {
                String nt = mp.text() + extra;
                next.set(last, new MsgProseBlock(mp.blockId(), mp.msgId(), mp.role(), nt, randomSpans(rng, nt.length())));
            } else if (b instanceof CodeBlock cb) {
                String nt = cb.code() + "\n" + extra;
                next.set(last, makeCode(cb.blockId(), cb.msgId(), nt, rng.nextBoolean()));
            } else {
                next.add(makePara("p" + seq, msgId, "body", extra, rng));
            }
        } else if (mut == 4) {
            // Markdown collapse (shrink tail block) or empty string edge case
            int last = next.size() - 1;
            UiBlock b = next.get(last);
            if (b instanceof ParagraphBlock pb && "assistant".equals(pb.role()) && pb.text().length() > 2) {
                int cut = rng.nextInt(pb.text().length());
                String nt = pb.text().substring(0, StreamRevealText.safeCutIndex(pb.text(), cut));
                next.set(last, makePara(pb.blockId(), pb.msgId(), pb.variant(), nt, rng));
            }
        } else if (mut == 5) {
            // mergeProse: merge last two adjacent assistant body paragraphs into MsgProseBlock
            int n = next.size();
            if (n >= 2 && StreamRevealText.isMergeableProse(next.get(n - 2))
                    && StreamRevealText.isMergeableProse(next.get(n - 1))
                    && next.get(n - 2).msgId().equals(next.get(n - 1).msgId())) {
                UiBlock a = next.get(n - 2), b = next.get(n - 1);
                String combined = StreamRevealText.textOf(a) + "\n\n" + StreamRevealText.textOf(b);
                String pid = a.blockId().endsWith(":prose") ? a.blockId() : (a.blockId() + ":prose");
                next.set(n - 2, new MsgProseBlock(pid, a.msgId(), "assistant", combined, randomSpans(rng, combined.length())));
                next.remove(n - 1);
            }
        } else if (mut == 6) {
            // Variant or BlockType mutation on tail (same blockId!)
            int last = next.size() - 1;
            UiBlock b = next.get(last);
            if (b instanceof ParagraphBlock pb && "assistant".equals(pb.role())) {
                String[] variants = { "body", "heading", "list", "quote", "task" };
                String nv = variants[rng.nextInt(variants.length)];
                if (rng.nextInt(3) == 0) {
                    next.set(last, makeCode(pb.blockId(), pb.msgId(), pb.text() + "\nreturn 1;", false));
                } else {
                    next.set(last, asstPara(pb.blockId(), pb.msgId(), nv, "heading".equals(nv) ? 2 : 0,
                        "list".equals(nv) ? 1 : 0, "list".equals(nv) ? "•" : "", "task".equals(nv),
                        pb.text(), randomSpans(rng, pb.text().length())));
                }
            }
        } else if (mut == 7) {
            // Barrier block (Divider / Table / Image / ToolGroup / PermCard / Footer)
            int bk = rng.nextInt(5);
            if (bk == 0) next.add(new DividerBlock("d" + seq, msgId, "assistant"));
            else if (bk == 1) next.add(new TableBlock("t" + seq, msgId, "assistant", List.of("A"), List.of(List.of("1")), List.of("left")));
            else if (bk == 2) next.add(new ToolGroupBlock("tg" + seq, msgId, "assistant", "running", "1 tool", "running", false, List.of()));
            else if (bk == 3) next.add(perm("pc" + seq, msgId));
            else next.add(foot(msgId));
        } else if (mut == 8) {
            // Earlier block content update (e.g. ToolGroup status flips running -> done)
            for (int i = 0; i < next.size(); i++) {
                if (next.get(i) instanceof ToolGroupBlock tg && "running".equals(tg.status())) {
                    next.set(i, new ToolGroupBlock(tg.blockId(), tg.msgId(), tg.role(), "done", tg.title(), "done", false, tg.items()));
                    break;
                }
            }
        } else if (mut == 9 && next.size() > 2) {
            // Earlier block removal (PermCard resolved or earlier block deleted)
            int rmIdx = rng.nextInt(next.size() - 1);
            next.remove(rmIdx);
        } else if (mut == 10 && next.size() >= 1) {
            // Earlier block insertion (NoteBlock inserted before tail)
            int insIdx = rng.nextInt(next.size());
            next.add(insIdx, new NoteBlock("n" + seq, msgId, "assistant", "nk" + seq, "info", "notice " + seq));
        } else {
            // discard_partial: remove 1..2 tail blocks or empty list
            if (rng.nextInt(8) == 0) next.clear();
            else if (!next.isEmpty()) next.remove(next.size() - 1);
        }
        return next;
    }

    private static ParagraphBlock makePara(String id, String msgId, String variant, String text, Random rng) {
        return asstPara(id, msgId, variant, 0, 0, "", false, text, randomSpans(rng, text.length()));
    }

    private static CodeBlock makeCode(String id, String msgId, String code, boolean closed) {
        List<CodeToken> toks = code.length() >= 4 ? List.of(new CodeToken(0, 3, "kw")) : List.of();
        return new CodeBlock(id, msgId, "assistant", "java", code, toks, closed, StreamRevealText.countLines(code), false);
    }

    private static List<InlineSpan> randomSpans(Random rng, int len) {
        if (len <= 1 || rng.nextInt(3) == 0) return List.of();
        List<InlineSpan> out = new ArrayList<>();
        int cnt = 1 + rng.nextInt(3);
        for (int i = 0; i < cnt; i++) {
            int s = rng.nextInt(len);
            int e = Math.min(len, s + 1 + rng.nextInt(Math.max(1, len - s)));
            out.add(new InlineSpan(s, e, i == 0 ? "bold" : "code", ""));
        }
        return out;
    }

    private static String randomText(Random rng, String[] pool, int chunks) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chunks; i++) sb.append(pool[rng.nextInt(pool.length)]);
        return sb.toString();
    }
}
