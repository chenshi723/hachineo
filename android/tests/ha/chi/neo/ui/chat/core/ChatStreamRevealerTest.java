package ha.chi.neo.ui.chat.core;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Tier-2 流式平滑揭示协调器、零缓存污染与源码契约回归测试（android.jar，零设备依赖）：
 * - 验证 ChatStreamRevealer 逐帧 O(1) IN_PLACE_TAIL_UPDATE 与 0 空转停帧；
 * - 验证不可见退后台立即落定停帧、滚动期 32ms 节流、就地失败降级自愈；
 * - 验证 RichTextFormatter.format(..., cacheable=false) 0 写入 CACHE / PLAIN_LH_CACHE；
 * - 验证 BlockBindContext.isStreamRevealOnlyPayload 合并载荷安全守卫与尾块溢出像素计算。
 */
public final class ChatStreamRevealerTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static String readSrc(String rel) throws Exception {
        return Files.readString(Paths.get(System.getProperty("repo.root", "."), rel));
    }

    private static final class FakeClock implements ChatStreamRevealer.FrameClock {
        ChatStreamRevealer.FrameTick pending;
        int scheduleCount;
        int cancelCount;
        long fakeNowNs;

        @Override public void schedule(ChatStreamRevealer.FrameTick tick) { pending = tick; scheduleCount++; }
        @Override public void cancel() { pending = null; cancelCount++; }
        @Override public long nowNanos() { return fakeNowNs; }

        boolean fire(long nanos) {
            ChatStreamRevealer.FrameTick t = pending;
            if (t == null) return false;
            pending = null;
            t.onFrame(nanos);
            return true;
        }
    }

    private static final class FakeSink implements ChatStreamRevealer.Sink {
        int structuralCount;
        int inPlaceCount;
        int tailRevealedCount;
        boolean lastFollowTail;
        List<UiBlock> lastStructural = List.of();
        UiBlock lastInPlace;
        boolean scrolling;
        boolean smoothAllowed = true;
        boolean acceptInPlace = true;

        @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks) {
            onStructuralSubmit(viewGen, blocks, false);
        }
        @Override public void onStructuralSubmit(long viewGen, List<UiBlock> blocks, boolean followTail) {
            structuralCount++;
            lastStructural = blocks;
            lastFollowTail = followTail;
        }
        @Override public boolean onInPlaceTailUpdate(long viewGen, UiBlock tailBlock) {
            if (!acceptInPlace) return false;
            inPlaceCount++;
            lastInPlace = tailBlock;
            return true;
        }
        @Override public void onTailRevealed() { tailRevealedCount++; }
        @Override public boolean isListScrolling() { return scrolling; }
        @Override public boolean isSmoothRevealAllowed() { return smoothAllowed; }
    }

    private static ParagraphBlock para(String id, String text) {
        return new ParagraphBlock(id, "live:r1:a0", "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static MsgHeaderBlock head() {
        return new MsgHeaderBlock("live:r1:a0:head", "live:r1:a0", "assistant", "Antigravity", "", true);
    }

    public static void main(String[] args) throws Exception {
        testRevealerO1InPlaceAndZeroIdle();
        testVisibilityPauseAndFallback();
        testScrollingThrottleAndLiveEndAcceleration();
        testPayloadAndTailOverflowMath();
        testOverlayCoverViewTypeSafetyAndRevertRebind();
        testRichTextFormatterZeroCachePollution();
        testWiringContracts();
        System.out.println("PASS ChatStreamRevealerTest (" + passed + " assertions)");
    }

    private static void testRevealerO1InPlaceAndZeroIdle() {
        FakeClock clock = new FakeClock();
        FakeSink sink = new FakeSink();
        ChatStreamRevealer rev = new ChatStreamRevealer(sink, clock);

        rev.onStateBlocks(1L, List.of(head()), true, true);
        check(sink.structuralCount == 1 && !rev.isActive() && clock.pending == null,
            "baseline snap commits once with 0 frames scheduled");

        String full = "原生安卓端流式平滑输出验证：常规增长走 O(1) 单槽尾块覆盖，绝不每帧跑 AsyncListDiffer！";
        rev.onStateBlocks(1L, List.of(head(), para("b0", full)), true, false);
        check(sink.structuralCount == 2 && rev.isActive() && clock.pending != null,
            "first live paragraph triggers 1 structural submit and schedules frame");

        long nowNs = 1_000_000_000L;
        int steps = 0;
        while (clock.pending != null && steps < 200) {
            nowNs += 10_000_000L; // 10ms / 100Hz
            clock.fire(nowNs);
            steps++;
        }
        check(!rev.isActive() && !rev.isFrameScheduled() && clock.pending == null,
            "stops Choreographer immediately once caught up (0 idle frames)");
        check(sink.inPlaceCount >= 4, "uses O(1) in-place tail updates during reveal (count=" + sink.inPlaceCount + ")");
        check(sink.tailRevealedCount >= sink.inPlaceCount, "invokes gentle tail-follow callback on reveal");
        check(sink.structuralCount == 3 && sink.lastStructural.size() == 2
            && full.equals(((ParagraphBlock) sink.lastStructural.get(1)).text()),
            "exactly 1 final structural commit with authoritative full text");
    }

    private static void testVisibilityPauseAndFallback() {
        FakeClock clock = new FakeClock();
        FakeSink sink = new FakeSink();
        ChatStreamRevealer rev = new ChatStreamRevealer(sink, clock);
        rev.onStateBlocks(1L, List.of(head()), true, true);

        String full = "A".repeat(200);
        rev.onStateBlocks(1L, List.of(head(), para("b0", full)), true, false);
        check(rev.isActive() && clock.pending != null, "active before hiding");

        // View hidden / app backgrounded -> snaps immediately and stops clock
        sink.smoothAllowed = false;
        clock.fire(2_000_000_000L);
        check(!rev.isActive() && clock.pending == null
            && full.equals(((ParagraphBlock) sink.lastStructural.get(1)).text()),
            "hidden view snaps immediately to full text and stops Choreographer");

        // In-place rejection -> cleanly degrades to structural snap
        sink.smoothAllowed = true;
        sink.acceptInPlace = false;
        String full2 = full + "B".repeat(120);
        rev.onStateBlocks(1L, List.of(head(), para("b0", full2)), true, false);
        check(!rev.isActive() && clock.pending == null
            && full2.equals(((ParagraphBlock) sink.lastStructural.get(1)).text()),
            "rejected in-place update safely degrades to structural snap");
    }

    private static void testScrollingThrottleAndLiveEndAcceleration() {
        FakeClock clock = new FakeClock();
        FakeSink sink = new FakeSink();
        ChatStreamRevealer rev = new ChatStreamRevealer(sink, clock);
        rev.onStateBlocks(1L, List.of(head()), true, true);
        rev.onStateBlocks(1L, List.of(head(), para("b0", "X".repeat(300))), true, false);

        // While scrolling, minFrameIntervalMs >= 32ms: first frame adds 16ms, +8ms -> 24ms (still 0 emits), +8ms -> 32ms (1 emit),
        // then three consecutive 8ms frames (+8/+16/+24ms) stay silent until the 4th 8ms frame hits 32ms (2nd emit).
        sink.scrolling = true;
        int before = sink.inPlaceCount;
        clock.fire(1_000_000_000L); // accum=16ms (<32)
        clock.fire(1_008_000_000L); // accum=24ms (<32)
        check(sink.inPlaceCount == before,
            "while scrolling, frames under 32ms accumulate without rebinding TextView");
        clock.fire(1_016_000_000L); // accum=32ms -> emit #1, accum reset to 0
        check(sink.inPlaceCount == before + 1, "emits #1 once accumulated dt reaches 32ms during scroll");
        clock.fire(1_024_000_000L); // accum=8ms
        clock.fire(1_032_000_000L); // accum=16ms
        clock.fire(1_040_000_000L); // accum=24ms
        check(sink.inPlaceCount == before + 1, "three 8ms frames (24ms) after emit do not rebind while scrolling");
        clock.fire(1_048_000_000L); // accum=32ms -> emit #2
        check(sink.inPlaceCount == before + 2, "emits #2 once next 32ms window elapses during scroll");

        // onLiveStreamingChanged(false) keeps clock alive without extra structural submit
        int structBefore = sink.structuralCount;
        rev.onLiveStreamingChanged(false);
        check(sink.structuralCount == structBefore && rev.isActive() && clock.pending != null,
            "run_end accelerates drain without redundant structural submit");
    }

    private static void testPayloadAndTailOverflowMath() {
        check(!BlockBindContext.isStreamRevealOnlyPayload(null), "null payload -> false");
        check(!BlockBindContext.isStreamRevealOnlyPayload(List.of()), "empty payload -> false");
        check(BlockBindContext.isStreamRevealOnlyPayload(List.of(BlockBindContext.PAYLOAD_STREAM_REVEAL)),
            "single stream_reveal payload -> true");
        check(BlockBindContext.isStreamRevealOnlyPayload(
            List.of(BlockBindContext.PAYLOAD_STREAM_REVEAL, BlockBindContext.PAYLOAD_STREAM_REVEAL)),
            "coalesced stream_reveal payloads -> true");
        check(!BlockBindContext.isStreamRevealOnlyPayload(
            List.of(BlockBindContext.PAYLOAD_STREAM_REVEAL, "theme")),
            "mixed stream_reveal + theme falls back to full bind");
        check(!BlockBindContext.isStreamRevealOnlyPayload(
            List.of(BlockBindContext.PAYLOAD_STREAM_REVEAL, "sel")),
            "mixed stream_reveal + sel falls back to full bind");

        check(ChatStreamRevealer.computeTailOverflowPx(800, 1000, 48) == 0, "inside viewport -> 0 overflow");
        check(ChatStreamRevealer.computeTailOverflowPx(952, 1000, 48) == 0, "exact bottom edge -> 0 overflow");
        check(ChatStreamRevealer.computeTailOverflowPx(980, 1000, 48) == 28, "28px past paddingBottom -> 28px scroll");

        check(ChatStreamRevealer.isViewEligibleForSmoothReveal(true, true, true, true), "all true -> eligible");
        check(!ChatStreamRevealer.isViewEligibleForSmoothReveal(false, true, true, true), "motion off -> ineligible");
        check(!ChatStreamRevealer.isViewEligibleForSmoothReveal(true, false, true, true), "detached -> ineligible");
        check(!ChatStreamRevealer.isViewEligibleForSmoothReveal(true, true, false, true), "hidden -> ineligible");
        check(!ChatStreamRevealer.isViewEligibleForSmoothReveal(true, true, true, false), "window background -> ineligible");
        check(!ChatStreamRevealer.isViewEligibleForSmoothReveal(true, true, true, true, true), "overlayCovered -> ineligible");
    }

    private static void testOverlayCoverViewTypeSafetyAndRevertRebind() {
        // 1) ViewType mismatch detection: same blockId ParagraphBlock vs CodeBlock returns MATCH_VIEW_TYPE_MISMATCH (-2)
        ParagraphBlock pb = para("s0b0", "``");
        CodeBlock cb = new CodeBlock("s0b0", "live:r1:a0", "assistant", "java", "int x = 1;", List.of(), false, 1, false);
        check(ChatStreamRevealer.findMatchingTailPosition(List.of(head(), pb), pb) == 1,
            "same blockId + same ViewType matches exact index");
        check(ChatStreamRevealer.findMatchingTailPosition(List.of(head()), cb) == ChatStreamRevealer.MATCH_NOT_FOUND,
            "missing blockId returns MATCH_NOT_FOUND (-1)");
        check(ChatStreamRevealer.findMatchingTailPosition(List.of(head(), pb), cb) == ChatStreamRevealer.MATCH_VIEW_TYPE_MISMATCH,
            "same blockId with different ViewType returns MATCH_VIEW_TYPE_MISMATCH (-2)");

        // 2) Stale overlay revert detection: differ list equals next list while overlay showed longer transient prefix
        ParagraphBlock orig = para("b0", "Hello");
        ParagraphBlock overlay = para("b0", "Hello world");
        ParagraphBlock grown = para("b0", "Hello world full");
        check(ChatStreamRevealer.needsOverlayRevertRebind(List.of(head(), orig), List.of(head(), orig), "b0", overlay),
            "detects stale overlay when structural submit reverts to item equal to differ list");
        check(!ChatStreamRevealer.needsOverlayRevertRebind(List.of(head(), orig), List.of(head(), grown), "b0", overlay),
            "does not force extra rebind when DiffUtil will already update grown item");

        // 3) setOverlayCovered(true) immediately snaps & stops Choreographer; incoming deltas snap until uncovered
        FakeClock clock = new FakeClock();
        FakeSink sink = new FakeSink();
        ChatStreamRevealer rev = new ChatStreamRevealer(sink, clock);
        rev.onStateBlocks(1L, List.of(head()), true, true);
        String msg1 = "Streaming text that is active before opening terminal or files overlay panel.";
        rev.onStateBlocks(1L, List.of(head(), para("b0", msg1)), true, false);
        check(rev.isActive() && clock.pending != null && sink.lastFollowTail, "active with followTail before overlay");

        rev.setOverlayCovered(true, 1L);
        check(!rev.isActive() && clock.pending == null && !sink.lastFollowTail
            && msg1.equals(((ParagraphBlock) sink.lastStructural.get(1)).text()),
            "setOverlayCovered(true) snaps immediately, stops clock, and does not follow tail");

        String msg2 = msg1 + " More streaming while covered by terminal overlay.";
        rev.onStateBlocks(1L, List.of(head(), para("b0", msg2)), true, false);
        check(!rev.isActive() && clock.pending == null
            && msg2.equals(((ParagraphBlock) sink.lastStructural.get(1)).text()),
            "chunks arriving while overlayCovered snap without scheduling Choreographer");

        rev.setOverlayCovered(false, 1L);
        String msg3 = msg2 + " Smooth reveal resumes immediately after closing overlay!";
        rev.onStateBlocks(1L, List.of(head(), para("b0", msg3)), true, false);
        check(rev.isActive() && clock.pending != null, "smooth reveal resumes cleanly once uncovered");

        // 4) Final msg_footer drain after run_end sets followTail=true so footer scrolls into view after AsyncListDiffer commits
        MsgFooterBlock foot = new MsgFooterBlock("live:r1:a0:foot", "live:r1:a0", "assistant", "", "", false);
        rev.onStateBlocks(1L, List.of(head(), para("b0", msg3), foot), false, false);
        long ns = 5_000_000_000L;
        for (int i = 0; i < 120 && clock.pending != null; i++) {
            ns += 16_000_000L;
            clock.fire(ns);
        }
        check(!rev.isActive() && sink.lastStructural.size() == 3 && sink.lastFollowTail,
            "final post-run_end structural submit with msg_footer keeps followTail=true");

        // 5) FrameClock.nowNanos() gives exact first-frame dtMs at 120Hz (no 16ms burst on frame 1)
        FakeClock clock120 = new FakeClock();
        clock120.fakeNowNs = 1_000_000_000L;
        FakeSink sink120 = new FakeSink();
        sink120.scrolling = true; // minInterval=32ms
        ChatStreamRevealer rev120 = new ChatStreamRevealer(sink120, clock120);
        rev120.onStateBlocks(1L, List.of(head()), true, true);
        rev120.onStateBlocks(1L, List.of(head(), para("b0", "Z".repeat(200))), true, false);
        int inBefore = sink120.inPlaceCount;
        // 3 frames of 8ms = 24ms (<32ms) -> 0 emits (would have emitted if frame 1 assumed 16ms: 16+8+8=32!)
        clock120.fire(1_008_000_000L);
        clock120.fire(1_016_000_000L);
        clock120.fire(1_024_000_000L);
        check(sink120.inPlaceCount == inBefore, "120Hz frame-1 dtMs uses real 8ms elapsed, not hardcoded 16ms");
        clock120.fire(1_032_000_000L);
        check(sink120.inPlaceCount == inBefore + 1, "120Hz scrolling emits once real elapsed reaches 32ms");

        // 6) Inter-burst idle gap (drained buffer waiting 450ms for next SSE packet) feeds onIdleElapsed without rocket spike
        FakeClock burstClk = new FakeClock();
        burstClk.fakeNowNs = 10_000_000_000L;
        FakeSink burstSink = new FakeSink();
        ChatStreamRevealer burstRev = new ChatStreamRevealer(burstSink, burstClk);
        burstRev.onStateBlocks(1L, List.of(head()), true, true);
        burstClk.fakeNowNs += 4_000_000_000L; // 4s thinking delay before token #1
        String chunk1 = "第一包流式内容平稳滑出，排空后等待下一包到达。";
        burstRev.onStateBlocks(1L, List.of(head(), para("b0", chunk1)), true, false);
        while (burstClk.pending != null) {
            burstClk.fakeNowNs += 16_000_000L;
            burstClk.fire(burstClk.fakeNowNs);
        }
        check(!burstRev.isActive(), "chunk1 drained cleanly to idle");
        // Wait 450ms idle before chunk2 arrives -> rev wakes smoothly without snapping or over-jumping
        burstClk.fakeNowNs += 450_000_000L;
        String chunk2 = chunk1 + "第二包大块文本到达后经空闲耗时补偿平稳接续输出，不蹿车不顿挫！".repeat(3);
        burstRev.onStateBlocks(1L, List.of(head(), para("b0", chunk2)), true, false);
        check(burstRev.isActive() && burstClk.pending != null, "wakes smoothly after inter-burst idle gap");
        int firstWakeChars = ((ParagraphBlock) burstSink.lastInPlace).text().length() - chunk1.length();
        check(firstWakeChars >= 1 && firstWakeChars <= 8,
            "wake step after idle gap advances gently without burst jump (step=" + firstWakeChars + ")");
    }

    private static void testRichTextFormatterZeroCachePollution() {
        RichTextFormatter.clearCacheForTest();
        // Plain text with lineHeight (no Android Span allocation needed — WAIT: FixedLineHeightSpan is pure Java!)
        // Note: on android.jar Stub!, SpannableStringBuilder throws Stub!; verify cacheSize stays 0 on early paths & verify source contract!
        int beforeCache = RichTextFormatter.cacheSizeForTest();
        int beforePlain = RichTextFormatter.plainCacheSizeForTest();
        for (int i = 1; i <= 50; i++) {
            RichTextFormatter.Built b = RichTextFormatter.format("prefix " + i, List.of(), null, 0, false, false);
            check(("prefix " + i).equals(b.text().toString()), "streaming plain format preserves text");
        }
        check(RichTextFormatter.cacheSizeForTest() == beforeCache
            && RichTextFormatter.plainCacheSizeForTest() == beforePlain,
            "cacheable=false writes 0 entries to CACHE and PLAIN_LH_CACHE");
    }

    private static void testWiringContracts() throws Exception {
        String richFmt = readSrc("android/java/ha/chi/neo/ui/widgets/RichTextFormatter.java");
        String paraTv = readSrc("android/java/ha/chi/neo/ui/widgets/ParagraphTextView.java");
        String paraBinder = readSrc("android/java/ha/chi/neo/ui/chat/blocks/ParagraphBinder.java");
        String proseBinder = readSrc("android/java/ha/chi/neo/ui/chat/blocks/MsgProseBinder.java");
        String codeBinder = readSrc("android/java/ha/chi/neo/ui/chat/blocks/CodeBinder.java");
        String codeView = readSrc("android/java/ha/chi/neo/ui/widgets/CodeBlockView.java");
        String adapter = readSrc("android/java/ha/chi/neo/ui/chat/core/ChatAdapter.java");
        String revealer = readSrc("android/java/ha/chi/neo/ui/chat/core/ChatStreamRevealer.java");
        String chatView = readSrc("android/java/ha/chi/neo/ui/shell/NativeChatView.java");
        String layoutHelper = readSrc("android/java/ha/chi/neo/ui/shell/NativeChatLayoutHelper.java");

        check(richFmt.contains("boolean cacheable") && richFmt.contains("bindToViewStreaming("),
            "RichTextFormatter exposes cacheable=false and bindToViewStreaming");
        check(paraTv.contains("setStreamingRichContent(") && paraTv.contains("onClick, true, false)"),
            "ParagraphTextView streaming path sets trustedSource=false to protect ParagraphGeometryCache");
        check(paraBinder.contains("isStreamRevealOnlyPayload(") && paraBinder.contains("bindRichTextAndSelectionStreaming(")
            && paraBinder.contains("state.lastMarker") && paraBinder.contains("state.lastChecked"),
            "ParagraphBinder uses guarded cache-free streaming payload fast-path");
        check(proseBinder.contains("isStreamRevealOnlyPayload(") && proseBinder.contains("bindRichTextAndSelectionStreaming("),
            "MsgProseBinder uses cache-free streaming payload fast-path");
        check(codeBinder.contains("isStreamRevealOnlyPayload(") && codeBinder.contains("bindStreaming("),
            "CodeBinder routes streaming reveal payload to CodeBlockView.bindStreaming");
        check(codeView.contains("widthCacheEnabled") && codeView.contains("setTrustedDisplaySource(hlText, displayCode, block.closed())"),
            "CodeBlockView bypasses CodeWidthCache while streaming (closed=false)");
        check(adapter.contains("ChatStreamRevealer") && adapter.contains("setOverlayCovered(")
            && adapter.contains("flushOverlayRebindsAfterCommit(") && revealer.contains("needsOverlayRevertRebind(")
            && !adapter.contains("notifyDataSetChanged("),
            "ChatAdapter integrates ChatStreamRevealer with overlay cover, revert rebind, and 0 notifyDataSetChanged");
        check(chatView.contains("adapter.setOverlayCovered(covered)"),
            "NativeChatView forwards overlay occlusion to ChatAdapter");
        check(layoutHelper.contains("followStreamingTail(") && layoutHelper.contains("snapStreamingReveal()")
            && layoutHelper.contains("isStreamRevealActive()")
            && layoutHelper.contains("OnPreDrawListener") && !layoutHelper.contains("tailFollowRetried"),
            "NativeChatLayoutHelper uses zero-lag OnPreDrawListener tail-follow, post-run_end drain stickiness, and detach snap");
    }
}
