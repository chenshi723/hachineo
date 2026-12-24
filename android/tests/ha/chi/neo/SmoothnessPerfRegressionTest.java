package ha.chi.neo;

import android.view.View;

import ha.chi.neo.ui.chat.blocks.MsgFooterBinder;
import ha.chi.neo.ui.chat.blocks.NoteBinder;
import ha.chi.neo.ui.chat.blocks.ParagraphBinder;
import ha.chi.neo.ui.chat.blocks.ToolGroupBinder;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.core.ChatAdapterDiffHelper;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.NoteBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolResultPatch;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.shell.ChatFrameBatcher;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.widgets.RichTextFormatter;
import ha.chi.neo.ui.widgets.ToolStepBatchHelper;
import ha.chi.neo.ui.widgets.ToolStepViewHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 原生 P2 144Hz 流畅度、零空转重绘与防闪屏回归测试（纯 JVM 行为契约）。
 */
public final class SmoothnessPerfRegressionTest {
    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        testChatStateFastEqualsAndReverseBlockCompare();
        testBlockReducerNoOpZeroCopyAndMapCopyOf();
        testChatFrameBatcherSingleDispatchCoalescing();
        testRichTextFormatterFastPathAndUserMetricsIsolation();
        testSmoothnessBehavioralRegressions();
        testCountableLazyBindingAndMixedPayloadContracts();

        if (failed > 0) {
            System.err.println("FAIL SmoothnessPerfRegressionTest (" + failed + " failed, " + passed + " passed)");
            System.exit(1);
        }
        System.out.println("PASS SmoothnessPerfRegressionTest (" + passed + " assertions)");
    }

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("  FAIL: " + msg);
        }
    }

    private static ParagraphBlock para(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static void testChatStateFastEqualsAndReverseBlockCompare() {
        List<UiBlock> blocksA = new ArrayList<>();
        List<UiBlock> blocksB = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            ParagraphBlock b = para("b" + i, "m" + i, "paragraph-" + i);
            blocksA.add(b);
            blocksB.add(para("b" + i, "m" + i, "paragraph-" + i));
        }

        ChatState s1 = new ChatState(
            1L, "sid-1", "Title", "/tmp", 1,
            blocksA, List.of(new BlockReducer.PageSlice("c0", 64)), Collections.emptyMap(),
            "0:0", false, false, false, false, true, "", Collections.emptySet(),
            10L, 0L, 0, ContextUsageState.EMPTY
        );
        ChatState s2 = new ChatState(
            1L, "sid-1", "Title", "/tmp", 1,
            blocksB, List.of(new BlockReducer.PageSlice("c0", 64)), Collections.emptyMap(),
            "0:0", false, false, false, false, true, "", Collections.emptySet(),
            10L, 0L, 0, ContextUsageState.EMPTY
        );
        check(s1.equals(s2), "ChatState equal across equivalent block lists");
        check(s1.hashCode() == s2.hashCode(), "ChatState hashCode consistent when equal");

        // Different blocksSeq -> fast scalar short-circuit
        ChatState sSeq = new ChatState(
            1L, "sid-1", "Title", "/tmp", 1,
            blocksA, List.of(new BlockReducer.PageSlice("c0", 64)), Collections.emptyMap(),
            "0:0", false, false, false, false, true, "", Collections.emptySet(),
            11L, 0L, 0, ContextUsageState.EMPTY
        );
        check(!s1.equals(sSeq), "ChatState detects blocksSeq change");

        // Same blocksSeq, tail diff -> reverse scan detects immediately
        List<UiBlock> blocksTailDiff = new ArrayList<>(blocksA);
        blocksTailDiff.set(63, para("b63", "m63", "paragraph-63-updated"));
        ChatState sTail = new ChatState(
            1L, "sid-1", "Title", "/tmp", 1,
            blocksTailDiff, List.of(new BlockReducer.PageSlice("c0", 64)), Collections.emptyMap(),
            "0:0", false, false, false, false, true, "", Collections.emptySet(),
            10L, 0L, 0, ContextUsageState.EMPTY
        );
        check(!s1.equals(sTail), "ChatState detects tail block diff with same blocksSeq");

        // Same blocksSeq, head diff -> reverse scan still verifies all items
        List<UiBlock> blocksHeadDiff = new ArrayList<>(blocksA);
        blocksHeadDiff.set(0, para("b0", "m0", "paragraph-0-updated"));
        ChatState sHead = new ChatState(
            1L, "sid-1", "Title", "/tmp", 1,
            blocksHeadDiff, List.of(new BlockReducer.PageSlice("c0", 64)), Collections.emptyMap(),
            "0:0", false, false, false, false, true, "", Collections.emptySet(),
            10L, 0L, 0, ContextUsageState.EMPTY
        );
        check(!s1.equals(sHead), "ChatState detects head block diff with same blocksSeq");
    }

    private static void testBlockReducerNoOpZeroCopyAndMapCopyOf() {
        ParagraphBlock b0 = para("b0", "m0", "hello");
        Map<String, ToolResultPatch> tr = Map.of("t1", new ToolResultPatch("t1", true, false, "ok"));
        BlockReducer.Document doc = new BlockReducer.Document(1, List.of(b0), tr);
        // No-op UpdateBlock on missing blockId returns identical Document reference
        BlockReducer.Document afterMissing = BlockReducer.applyEvent(
            doc, new NativeStreamEvent.UpdateBlock("sid", "r1", "m1", 1, "missing-id", Map.of("text", "x"))
        );
        check(afterMissing == doc, "UpdateBlock on missing id returns identical Document (zero-copy)");

        // No-op UpdateBlock with identical block content returns identical Document reference
        BlockReducer.Document afterSame = BlockReducer.applyEvent(
            doc, new NativeStreamEvent.UpdateBlock("sid", "r1", "m0", 1, "b0", Map.of("text", "hello"))
        );
        check(afterSame == doc, "UpdateBlock with equal block returns identical Document (zero-copy)");

        // Real UpdateBlock updates target cleanly and keeps toolResults intact
        BlockReducer.Document afterReal = BlockReducer.applyEvent(
            doc, new NativeStreamEvent.UpdateBlock("sid", "r1", "m0", 1, "b0", Map.of("text", "world"))
        );
        check(afterReal != doc && "world".equals(((ParagraphBlock) afterReal.blocks().get(0)).text()),
            "UpdateBlock with changed content produces updated Document");
        check(afterReal.toolResults().equals(tr), "Document preserves toolResults via Map.copyOf");
    }

    private static void testChatFrameBatcherSingleDispatchCoalescing() {
        NativeSessionPage page = new NativeSessionPage(
            "sess-perf", "Perf", "/tmp", 1,
            List.of(para("b0", "m0", "init")), "0:0", false, 1L, "", Collections.emptyMap()
        );
        Store<ChatState> store = new Store<>(ChatState.initial(1L, "sess-perf", "Perf").withInitialPage(page));
        int[] notifyCount = { 0 };
        store.subscribe(st -> notifyCount[0]++);
        int baselineNotifies = notifyCount[0];

        Runnable[] pending = { null };
        ChatFrameBatcher.FrameScheduler sched = new ChatFrameBatcher.FrameScheduler() {
            @Override public void schedule(Runnable frameTask) { pending[0] = frameTask; }
            @Override public void cancel() { pending[0] = null; }
        };
        int[] batchCallbacks = { 0 };
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, sched,
            (gen, next, fromSid, adopted, refresh, agents) -> batchCallbacks[0]++);
        batcher.reset(1L);

        // Enqueue 20 streaming deltas in a single frame
        batcher.enqueue(1L, new NativeStreamEvent.PatchBlocks(
            "sess-perf", "run-1", "live:1", 1, 0, 0,
            List.of(para("live:1:p0", "live:1", "tok-0"))
        ));
        for (int i = 1; i <= 19; i++) {
            batcher.enqueue(1L, new NativeStreamEvent.UpdateBlock(
                "sess-perf", "run-1", "live:1", 1, "live:1:p0", Map.of("text", "tok-" + i)
            ));
        }
        check(pending[0] != null, "ChatFrameBatcher scheduled 1 frame callback");
        Runnable task = pending[0];
        pending[0] = null;
        task.run();

        check(batchCallbacks[0] == 1, "20 streaming patches coalesced into 1 batch callback");
        check(notifyCount[0] == baselineNotifies + 1, "20 streaming patches produced exactly 1 Store notification");
        List<UiBlock> out = store.getState().blocks();
        check(out.size() == 2 && "tok-19".equals(((ParagraphBlock) out.get(1)).text()),
            "coalesced final block matches last streaming token");
        check(store.getState().blocksSeq() == 2L,
            "coalesced single-frame document commit bumps blocksSeq once");
    }

    private static void testRichTextFormatterFastPathAndUserMetricsIsolation() {
        // 1. User bubble metrics key is isolated from assistant STYLE_BODY
        check(RichTextFormatter.STYLE_USER_BODY != RichTextFormatter.STYLE_BODY,
            "STYLE_USER_BODY distinct from STYLE_BODY");
        check(RichTextFormatter.metricsStyleKeyForParagraph("user", "body", 0) == RichTextFormatter.STYLE_USER_BODY,
            "metricsStyleKeyForParagraph user body -> STYLE_USER_BODY");
        check(RichTextFormatter.metricsStyleKeyForParagraph("user", "quote", 0) == RichTextFormatter.STYLE_QUOTE,
            "metricsStyleKeyForParagraph user quote -> STYLE_QUOTE");
        check(RichTextFormatter.metricsStyleKeyForParagraph("assistant", "body", 0) == RichTextFormatter.STYLE_BODY,
            "metricsStyleKeyForParagraph assistant body -> STYLE_BODY");
        check(RichTextFormatter.metricsStyleKeyForParagraph("assistant", "heading", 2) == RichTextFormatter.STYLE_H2,
            "metricsStyleKeyForParagraph assistant h2 -> STYLE_H2");
        // Backward-compat styleKeyForParagraph preserved
        check(RichTextFormatter.styleKeyForParagraph("user", "body", 0) == RichTextFormatter.STYLE_BODY,
            "legacy styleKeyForParagraph user body preserved");

        // 2. Zero-alloc plain text fast path when lineHeightPx == 0 & no spans/para-break
        String raw = "plain paragraph without spans or breaks";
        RichTextFormatter.Built built = RichTextFormatter.format(raw, List.of(), null, 0, false);
        check(built.text() == raw, "plain format with lineHeightPx=0 returns exact raw String (zero-alloc)");
        check(built.codeRanges().length == 0 && built.linkSpans().isEmpty(),
            "plain format returns empty ranges and links");
        check(!RichTextFormatter.shouldCache(raw, List.of()), "shouldCache remains false for empty spans");
        check(RichTextFormatter.shouldCache(raw, List.of(new InlineSpan(0, 5, "bold", ""))),
            "shouldCache true for non-empty spans");
    }

    private static boolean hasMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            cls.getMethod(name, params);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static void testSmoothnessBehavioralRegressions() {
        // 1. Truncated JSON peek resilience
        String truncJson = "{\"Path\":\"/ws/android/java/ha/chi/neo/ui/widgets/ToolStepViewHelper.java\",\"Replacement\":\"unterminated string...";
        ToolStepBatchHelper.FoldedStep truncBatch = new ToolStepBatchHelper.FoldedStep(
            true, "edit", false, "batch:edit:0", List.of(
                new ToolEntry("e1", "tool", "edit_file", "edit", truncJson, "ok", "done"),
                new ToolEntry("e2", "tool", "edit_file", "edit", truncJson, "ok", "done"),
                new ToolEntry("e3", "tool", "edit_file", "edit", truncJson, "ok", "done")
            ), 0);
        String peek = ToolStepBatchHelper.extractBatchPeek(truncBatch, "/ws");
        check("ToolStepViewHelper.java".equals(peek),
            "ToolStepBatchHelper.extractBatchPeek survives truncated JSON without fallback crash: " + peek);

        // 2. Line-range suffix & virtualized tool step view type
        check(ToolStepBatchHelper.isLineRangeSuffix("a.java:10-25", 7), "isLineRangeSuffix accepts :10-25");
        check(ToolStepBatchHelper.isLineRangeSuffix("a.java:42", 7), "isLineRangeSuffix accepts :42");
        check(!ToolStepBatchHelper.isLineRangeSuffix("a.java:abc", 7), "isLineRangeSuffix rejects non-digits");
        check(!ToolStepBatchHelper.isLineRangeSuffix("a.java:10-20-30", 7), "isLineRangeSuffix rejects double-dash");

        ha.chi.neo.ui.model.ToolStepRowBlock rowBlock = new ha.chi.neo.ui.model.ToolStepRowBlock(
            "tg1#step:s0", "m1", "assistant", "tg1", "s0", false, "", false,
            List.of(new ToolEntry("s0", "tool", "read_file", "read a.java", "", "ok", "done")), 0, true, true, List.of());
        check(ha.chi.neo.ui.chat.core.ChatViewTypes.viewTypeFor(rowBlock) == ha.chi.neo.ui.chat.core.ChatViewTypes.VT_TOOL_STEP_ROW,
            "ToolStepRowBlock maps to VT_TOOL_STEP_ROW for viewport-level RecyclerView virtualization");

        // 3. 300k single-line ANR guard
        String normalCode = "int a = 1;\nint b = 2;";
        check(normalCode.equals(ha.chi.neo.ui.widgets.CodeBlockView.clampForDisplay(normalCode)),
            "CodeBlockView.clampForDisplay preserves normal code verbatim");
        String single300k = "x".repeat(300_000);
        String clamped = ha.chi.neo.ui.widgets.CodeBlockView.clampForDisplay(single300k);
        check(clamped.length() < 9000 && clamped.contains("300000"),
            "CodeBlockView.clampForDisplay safely clamps 300k single-line poison against ANR");

        // 4. Huge code folding & single-buffer 5,000-event avalanche batching
        StringBuilder hugeDiff = new StringBuilder(660_000);
        List<ha.chi.neo.ui.model.CodeToken> diffToks = new ArrayList<>(1500);
        for (int i = 0; i < 12_000; i++) {
            int st = hugeDiff.length();
            hugeDiff.append("+ final int row_").append(i).append(" = ").append(i * 7).append("; // diff line ").append(i).append('\n');
            if (diffToks.size() < 1500) diffToks.add(new ha.chi.neo.ui.model.CodeToken(st, st + 2, "str"));
        }
        ha.chi.neo.ui.widgets.CodeBlockSlicer.DisplaySlice collapsedDiff =
            ha.chi.neo.ui.widgets.CodeBlockSlicer.sliceForDisplay(hugeDiff.toString(), diffToks, 12_000, false);
        check(collapsedDiff.truncated() && collapsedDiff.collapsible()
                && collapsedDiff.displayCode().length() <= ha.chi.neo.ui.widgets.CodeBlockSlicer.MAX_COLLAPSED_CHARS
                && collapsedDiff.totalLines() == 12_000 && !collapsedDiff.displayTokens().isEmpty(),
            "CodeBlockSlicer collapses 12,000-line diff into O(output) <=5KB preview with clipped tokens");
        ha.chi.neo.ui.widgets.CodeBlockSlicer.DisplaySlice expandedDiff =
            ha.chi.neo.ui.widgets.CodeBlockSlicer.sliceForDisplay(hugeDiff.toString(), diffToks, 12_000, true);
        check(expandedDiff.collapsible()
                && expandedDiff.displayCode().length() > collapsedDiff.displayCode().length()
                && expandedDiff.displayCode().length() <= ha.chi.neo.ui.widgets.CodeBlockSlicer.MAX_EXPANDED_CHARS,
            "CodeBlockSlicer expanded mode expands safely under MAX_EXPANDED_CHARS");
        ha.chi.neo.ui.widgets.CodeBlockSlicer.DisplaySlice shortSlice =
            ha.chi.neo.ui.widgets.CodeBlockSlicer.sliceForDisplay(normalCode, List.of(), 2, false);
        check(!shortSlice.truncated() && !shortSlice.collapsible() && shortSlice.displayCode() == normalCode,
            "CodeBlockSlicer keeps normal short code zero-copy and non-collapsible");

        List<ha.chi.neo.ui.model.UiBlock> base140 = new ArrayList<>(140);
        for (int i = 0; i < 140; i++) {
            base140.add(new ha.chi.neo.ui.model.DividerBlock("d-" + i, "m-" + (i / 5), "assistant"));
        }
        ha.chi.neo.ui.model.BlockReducer.Document initDoc =
            new ha.chi.neo.ui.model.BlockReducer.Document(1, base140, java.util.Map.of());
        List<ha.chi.neo.ui.model.NativeStreamEvent> avalanche = new ArrayList<>(5000);
        for (int i = 0; i < 5000; i++) {
            ha.chi.neo.ui.model.ParagraphBlock tail = new ha.chi.neo.ui.model.ParagraphBlock(
                "l10-t", "m-l10", "assistant", "body", 0, 0, "", false, "seq=" + i, List.of());
            avalanche.add(new ha.chi.neo.ui.model.NativeStreamEvent.PatchBlocks("s", "r", "m-l10", 1, 0, 1, List.of(tail)));
        }
        long batchT0 = System.nanoTime();
        ha.chi.neo.ui.model.BlockReducer.Document batchRes = ha.chi.neo.ui.model.BlockReducer.applyBatch(initDoc, avalanche, 0);
        double batchMs = (System.nanoTime() - batchT0) / 1_000_000.0;
        check(batchRes.blocks().size() == 141
                && batchRes.blocks().get(140) instanceof ha.chi.neo.ui.model.ParagraphBlock pb5k
                && "seq=4999".equals(pb5k.text()) && batchMs < 100.0,
            "BlockReducer.applyBatch reduces 5,000 patches in single buffer (<100ms, exact 141 blocks, actual=" + String.format(java.util.Locale.ROOT, "%.2fms", batchMs) + ")");

        List<ha.chi.neo.ui.model.NativeStreamEvent> mixed = List.of(
            new ha.chi.neo.ui.model.NativeStreamEvent.PatchBlocks("s", "r", "m-x", 1, 0, 0,
                List.of(new ha.chi.neo.ui.model.ParagraphBlock("x0", "m-x", "assistant", "body", 0, 0, "", false, "a", List.of()))),
            new ha.chi.neo.ui.model.NativeStreamEvent.PatchBlocks("s", "r", "m-x", 1, 1, 0,
                List.of(new ha.chi.neo.ui.model.ParagraphBlock("x1", "m-x", "assistant", "body", 0, 0, "", false, "b", List.of()))),
            new ha.chi.neo.ui.model.NativeStreamEvent.PatchBlocks("s", "r", "m-x", 1, 0, 1,
                List.of(new ha.chi.neo.ui.model.ParagraphBlock("x0", "m-x", "assistant", "body", 0, 0, "", false, "a2", List.of()))),
            new ha.chi.neo.ui.model.NativeStreamEvent.ResetMsg("s", "r", "m-x", 2,
                List.of(new ha.chi.neo.ui.model.ParagraphBlock("x9", "m-x", "assistant", "body", 0, 0, "", false, "final", List.of())))
        );
        ha.chi.neo.ui.model.BlockReducer.Document seqDoc = initDoc;
        for (ha.chi.neo.ui.model.NativeStreamEvent ev : mixed) seqDoc = ha.chi.neo.ui.model.BlockReducer.applyEvent(seqDoc, ev, 0);
        ha.chi.neo.ui.model.BlockReducer.Document fastDoc = ha.chi.neo.ui.model.BlockReducer.applyBatch(initDoc, mixed, 0);
        check(seqDoc.equals(fastDoc), "BlockReducer.applyBatch matches sequential applyEvent 100%");

        // 5. Zalgo DoS guard & enqueue coalescing
        String normalZalgo = "正常中文 + English + Việt Nam + café";
        check(ha.chi.neo.ui.widgets.ParagraphGeometry.sanitizeCombiningFlood(normalZalgo) == normalZalgo,
            "ParagraphGeometry.sanitizeCombiningFlood is zero-copy on normal multilingual text");
        StringBuilder zalgo50 = new StringBuilder("A");
        for (int i = 0; i < 50; i++) zalgo50.append((char) (0x0300 + (i % 48)));
        String cleanZalgo = ha.chi.neo.ui.widgets.ParagraphGeometry.sanitizeCombiningFlood(zalgo50.toString());
        check(cleanZalgo.length() == 7, "ParagraphGeometry.sanitizeCombiningFlood clamps 50-layer Zalgo to 6 combining marks");

        ha.chi.neo.ui.store.Store<ha.chi.neo.ui.model.ChatState> enqStore = new ha.chi.neo.ui.store.Store<>(
            new ha.chi.neo.ui.model.ChatState(1L, "s1", "t", "", 1, base140, List.of(), java.util.Map.of(),
                "0:0", false, false, false, true, true, "", java.util.Set.of(), 1L, 0L, 0),
            Runnable::run);
        ha.chi.neo.ui.shell.ChatFrameBatcher enqBatcher = new ha.chi.neo.ui.shell.ChatFrameBatcher(enqStore,
            new ha.chi.neo.ui.shell.ChatFrameBatcher.FrameScheduler() {
                @Override public void schedule(Runnable r) {}
                @Override public void cancel() {}
            });
        enqBatcher.reset(1L);
        for (int i = 0; i < 5000; i++) {
            ha.chi.neo.ui.model.ParagraphBlock tail = new ha.chi.neo.ui.model.ParagraphBlock(
                "t", "m-l10", "assistant", "body", 0, 0, "", false, "seq=" + i, List.of());
            enqBatcher.enqueue(1L, new ha.chi.neo.ui.model.NativeStreamEvent.PatchBlocks("s1", "r", "m-l10", 1, 0, 1, List.of(tail)));
        }
        check(enqBatcher.pendingCount() == 1, "ChatFrameBatcher.enqueue coalesces 5,000 same-slot patches to pendingCount == 1");
        enqBatcher.flushFrame();
        check(enqStore.getState().blocks().size() == 141
                && enqStore.getState().blocks().get(140) instanceof ha.chi.neo.ui.model.ParagraphBlock pLast
                && "seq=4999".equals(pLast.text()),
            "ChatFrameBatcher enqueue-coalesced flush delivers exact final seq=4999 block");

        // 6. Tier 2 & Tier 3 UiMotion reflection checks
        check(hasMethod(UiMotion.class, "enabled"), "UiMotion.enabled() preserved");
        check(hasMethod(UiMotion.class, "drawerSlideIn", View.class, View.class, boolean.class),
            "UiMotion.drawerSlideIn(View, View, boolean) preserved");
        check(hasMethod(UiMotion.class, "drawerSlideOut", View.class, View.class, boolean.class, Runnable.class),
            "UiMotion.drawerSlideOut(View, View, boolean, Runnable) preserved");
        check(hasMethod(UiMotion.class, "setPulseRunning", View.class, boolean.class),
            "UiMotion.setPulseRunning(View, boolean) preserved");

        // 7. HEIF/AVIF pre-upload transcoding, UiToast geometry & ComposerTextUtil contracts
        byte[] heicHdr = new byte[] { 0, 0, 0, 24, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c', 0, 0, 0, 0, 'm', 'i', 'f', '1', 'h', 'e', 'i', 'c' };
        byte[] miafHeic = new byte[] { 0, 0, 0, 24, 'f', 't', 'y', 'p', 'm', 'i', 'a', 'f', 0, 0, 0, 0, 'm', 'i', 'f', '1', 'h', 'e', 'i', 'c' };
        byte[] avifHdr = new byte[] { 0, 0, 0, 20, 'f', 't', 'y', 'p', 'a', 'v', 'i', 'f', 0, 0, 0, 0, 'm', 'i', 'f', '1' };
        byte[] mp4Hdr = new byte[] { 0, 0, 0, 24, 'f', 't', 'y', 'p', 'm', 'p', '4', '2', 0, 0, 0, 0, 'i', 's', 'o', 'm', 'h', 'e', 'v', 'c' };
        check("heif".equals(ha.chi.neo.ImageTranscode.sniffFtypFormat(heicHdr, heicHdr.length)), "ImageTranscode detects heic major brand");
        check("heif".equals(ha.chi.neo.ImageTranscode.sniffFtypFormat(miafHeic, miafHeic.length)), "ImageTranscode detects miaf+heic compatible brand");
        check("avif".equals(ha.chi.neo.ImageTranscode.sniffFtypFormat(avifHdr, avifHdr.length)), "ImageTranscode detects avif major brand");
        check(ha.chi.neo.ImageTranscode.sniffFtypFormat(mp4Hdr, mp4Hdr.length) == null, "ImageTranscode ignores mp42 video container");
        check("comment_1.jpg".equals(ha.chi.neo.ImageTranscode.replaceExtensionWithJpg("comment_1.heic")), "replaceExtensionWithJpg rewrites .heic -> .jpg");
        check("photo.jpg".equals(ha.chi.neo.ImageTranscode.replaceExtensionWithJpg("photo")), "replaceExtensionWithJpg appends .jpg when extensionless");
        check(ha.chi.neo.ImageTranscode.isImageCandidate("a.heic", null) && !ha.chi.neo.ImageTranscode.isImageCandidate("a.mp4", "video/mp4"),
            "isImageCandidate accepts images and rejects videos");
        int[] fit = ha.chi.neo.ImageTranscode.fitWithin(8000, 4000, 4096, 4096);
        check(fit[0] == 4096 && fit[1] == 2048, "fitWithin preserves aspect ratio within bounds");
        check("巨婴模型完整解释.docx".equals(NoteBinder.formatUserFilePillLabel(
                "📎 /data/user/0/ha.chi.neo/files/home/workspace/uploads/20261211092356-巨婴模型完整解释.docx")),
            "NoteBinder hides upload timestamp stamp on user file pill");

        // UiToast pure-JVM geometry & overlay API contracts
        check(UiToast.computeTopOffsetPx(90, 3f, 3f) == 276,
            "UiToast.computeTopOffsetPx uses 62dp baseline offset on standard font scale");
        check(UiToast.computeTopOffsetPx(90, 3f, 4.5f) == 324,
            "UiToast.computeTopOffsetPx scales above 62dp for large font scale (36sp + 24dp)");
        check(UiToast.computeTopOffsetPx(-12, 0f, 0f) == 62,
            "UiToast.computeTopOffsetPx clamps negative inset and invalid density safely");
        check(UiToast.computeMaxWidthPx(1440, 3f) == 1140,
            "UiToast.computeMaxWidthPx relaxes cap to 380dp on wide screens");
        check(UiToast.computeMaxWidthPx(1080, 3f) == 960,
            "UiToast.computeMaxWidthPx keeps 40dp side margins on 360dp phone");
        check(UiToast.computeMaxWidthPx(0, 2f) == 640 && UiToast.computeMaxWidthPx(160, 1f) == 160,
            "UiToast.computeMaxWidthPx handles unmeasured and narrow roots");
        check(hasMethod(UiToast.class, "bindDialog", android.app.Dialog.class)
                && hasMethod(UiToast.class, "registerOverlayHost", android.view.ViewGroup.class)
                && hasMethod(UiToast.class, "unregisterOverlayHost", android.view.ViewGroup.class),
            "UiToast exposes Dialog & overlay host stack APIs");
        check(hasMethod(UiMotion.class, "drawerSlideIn", View.class, View.class, boolean.class, float.class),
            "UiMotion exposes drawerSlideIn overload with explicit widthPx");

        // ComposerTextUtil timestamp & uploads direct-parent boundary contracts
        check("report.pdf".equals(ComposerTextUtil.stripUploadStamp("20261211092356-report.pdf"))
                && "a.txt".equals(ComposerTextUtil.stripUploadStamp("20260101000000-a.txt"))
                && "z.png".equals(ComposerTextUtil.stripUploadStamp("20261231235959-z.png")),
            "stripUploadStamp strips valid calendar timestamps");
        for (String badStamp : new String[] {
            "20260011092356-a.pdf", "20261311092356-a.pdf",
            "20261200092356-a.pdf", "20261232092356-a.pdf",
            "20261211242356-a.pdf", "20261211096056-a.pdf", "20261211092360-a.pdf",
            "20261211092356-   ", "20261211092356-.", "20261211092356-..", "20261211092356-.docx"
        }) {
            check(badStamp.equals(ComposerTextUtil.stripUploadStamp(badStamp)),
                "stripUploadStamp preserves invalid/unsafe name: " + badStamp);
        }
        check("doc.pdf".equals(ComposerTextUtil.displayAttachmentName("/ws/uploads/20261211092356-doc.pdf", ""))
                && "doc.pdf".equals(ComposerTextUtil.displayAttachmentName("C:\\ws\\uploads\\20261211092356-doc.pdf", ""))
                && "doc.pdf".equals(ComposerTextUtil.displayAttachmentName("/ws/uploads/20261211092356-doc.pdf/", "")),
            "displayAttachmentName strips direct uploads children across slash, backslash and trailing slash");
        check("20261211092356-doc.pdf".equals(ComposerTextUtil.displayAttachmentName("/project/uploads/sub/20261211092356-doc.pdf", ""))
                && "20261211092356-doc.pdf".equals(ComposerTextUtil.displayAttachmentName("/project/my-uploads/20261211092356-doc.pdf", "")),
            "displayAttachmentName does not strip nested subdirs under uploads or unrelated dirs");
        check(ComposerTextUtil.isImagePath("favicon.ico"), "ComposerTextUtil.isImagePath recognizes .ico");
    }

    private static void testCountableLazyBindingAndMixedPayloadContracts() {
        // R-45: Countable LazyBodyBindState for ToolStepViewHelper & ToolStepBatchHelper rows
        ToolStepViewHelper.LazyBodyBindState lazy = new ToolStepViewHelper.LazyBodyBindState();
        int[] bindCount = { 0 };
        if (lazy.onBind(false, "step-1")) bindCount[0]++;
        check(bindCount[0] == 0 && !lazy.isBound(),
            "R-45 LazyBodyBindState: collapsed initial bind triggers 0 body binds");
        if (lazy.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 1 && lazy.isBound(),
            "R-45 LazyBodyBindState: first expand triggers 1 body bind");
        if (lazy.onToggle(false)) bindCount[0]++;
        if (lazy.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 1 && lazy.isBound(),
            "R-45 LazyBodyBindState: collapse + re-expand stays at 1 bind (no duplicate rebind)");
        if (lazy.onBind(false, "step-2")) bindCount[0]++;
        check(bindCount[0] == 1 && !lazy.isBound(),
            "R-45 LazyBodyBindState: recycled rebind to collapsed step resets state with 0 extra binds");
        if (lazy.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 2 && lazy.isBound(),
            "R-45 LazyBodyBindState: expanding recycled step increments bind count to 2");
        if (lazy.onBind(true, "step-3")) bindCount[0]++;
        check(bindCount[0] == 3 && lazy.isBound(),
            "R-45 LazyBodyBindState: initially expanded bind binds immediately (count=3)");
        if (lazy.onToggle(false)) bindCount[0]++;
        if (lazy.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 3, "R-45 LazyBodyBindState: toggling after expanded initial bind does not rebind");
        lazy.reset();
        check(!lazy.isBound() && !lazy.isExpanded() && lazy.boundKey().isEmpty(),
            "R-45 LazyBodyBindState: reset clears bound flag, expanded flag, and key");
        if (lazy.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 4, "R-45 LazyBodyBindState: toggle after reset binds cleanly");

        // R-126: Unified single-row & batch-child interactive toggle contract (childStepKey + StepExpandState)
        java.util.Set<String> expandedKeys = new java.util.HashSet<>();
        ToolStepViewHelper.StepExpandState expState = new ToolStepViewHelper.StepExpandState() {
            @Override public boolean isExpanded(String entryId) { return expandedKeys.contains(entryId); }
            @Override public void setExpanded(String entryId, boolean expanded) {
                if (expanded) expandedKeys.add(entryId); else expandedKeys.remove(entryId);
            }
        };
        List<ToolEntry> batchEntries = List.of(
            new ToolEntry("", "tool", "read_file", "a.java", "", "outA", "done"),
            new ToolEntry("", "tool", "read_file", "b.java", "", "outB", "done"),
            new ToolEntry("named-3", "tool", "read_file", "c.java", "", "outC", "done")
        );
        List<ToolStepBatchHelper.FoldedStep> foldedBatch = ToolStepBatchHelper.foldRuns(batchEntries, "tg-r126", 10);
        check(foldedBatch.size() == 1 && foldedBatch.get(0).isBatch(),
            "R-126 grouping remains in ToolStepBatchHelper.foldRuns");
        ToolStepBatchHelper.FoldedStep bStep = foldedBatch.get(0);
        String childKey0 = ToolStepBatchHelper.childStepKey("tg-r126", bStep.startIndex(), bStep.entries().get(0));
        String childKey1 = ToolStepBatchHelper.childStepKey("tg-r126", bStep.startIndex() + 1, bStep.entries().get(1));
        String childKey2 = ToolStepBatchHelper.childStepKey("tg-r126", bStep.startIndex() + 2, bStep.entries().get(2));
        check("tg-r126:10".equals(childKey0) && "tg-r126:11".equals(childKey1) && "named-3".equals(childKey2),
            "R-126 childStepKey produces unique stable keys for anonymous & named batch children");

        ToolStepViewHelper.LazyBodyBindState pooledRow = new ToolStepViewHelper.LazyBodyBindState();
        int[] batchBindCount = { 0 };
        if (pooledRow.onBind(expState.isExpanded(childKey0), childKey0)) batchBindCount[0]++;
        check(batchBindCount[0] == 0 && !pooledRow.isBound() && !pooledRow.isExpanded()
                && childKey0.equals(pooledRow.boundKey()),
            "R-126 batch child collapsed bind -> 0 body binds");

        ToolStepViewHelper.ToggleResult open1 = pooledRow.toggle(expState);
        if (open1.shouldBindBody()) batchBindCount[0]++;
        check(open1.expanded() && open1.shouldBindBody() && batchBindCount[0] == 1
                && expState.isExpanded(childKey0)
                && open1.showBody(true) && !open1.showBody(false)
                && open1.showTopDivider(true, false) && !open1.showTopDivider(true, true),
            "R-126 first click expands batch child, binds body once, persists childStepKey, honors divider rule");

        ToolStepViewHelper.ToggleResult close1 = pooledRow.toggle(expState);
        if (close1.shouldBindBody()) batchBindCount[0]++;
        check(!close1.expanded() && !close1.shouldBindBody() && batchBindCount[0] == 1
                && !expState.isExpanded(childKey0) && !close1.showBody(true),
            "R-126 second click collapses batch child without rebinding");

        ToolStepViewHelper.ToggleResult reopen1 = pooledRow.toggle(expState);
        if (reopen1.shouldBindBody()) batchBindCount[0]++;
        check(reopen1.expanded() && !reopen1.shouldBindBody() && batchBindCount[0] == 1
                && expState.isExpanded(childKey0),
            "R-126 re-expanding same batch child does not increment bind count");

        // Rebind same pooled row holder to another collapsed batch child -> resets state cleanly without leaking childKey0
        if (pooledRow.onBind(expState.isExpanded(childKey1), childKey1)) batchBindCount[0]++;
        check(batchBindCount[0] == 1 && !pooledRow.isBound() && !pooledRow.isExpanded()
                && childKey1.equals(pooledRow.boundKey()) && expState.isExpanded(childKey0),
            "R-126 pooled rebind to different collapsed childStepKey resets bound/expanded cleanly");

        ToolStepViewHelper.ToggleResult openChild1 = pooledRow.toggle(expState);
        if (openChild1.shouldBindBody()) batchBindCount[0]++;
        check(openChild1.expanded() && openChild1.shouldBindBody() && batchBindCount[0] == 2
                && expState.isExpanded(childKey0) && expState.isExpanded(childKey1),
            "R-126 expanding rebound batch child triggers 1 new bind and persists childKey1 independently");

        // Rebind back to already-expanded childKey0 -> immediately binds once (count=3) and re-toggle stays 3
        if (pooledRow.onBind(expState.isExpanded(childKey0), childKey0)) batchBindCount[0]++;
        check(batchBindCount[0] == 3 && pooledRow.isBound() && pooledRow.isExpanded(),
            "R-126 rebinding to already-expanded childKey0 binds body immediately");
        pooledRow.toggle(expState);
        if (pooledRow.toggle(expState).shouldBindBody()) batchBindCount[0]++;
        check(batchBindCount[0] == 3, "R-126 collapse+reopen after expanded rebind stays at 3 binds");

        // Countable typeface refresh memoization guard (ParagraphBinder)
        int[] tfRefreshes = { 0 };
        if (ParagraphBinder.shouldRefreshTypeface(false, false, "body", false, "body")) tfRefreshes[0]++;
        if (ParagraphBinder.shouldRefreshTypeface(false, false, "body", false, "heading")) tfRefreshes[0]++;
        if (ParagraphBinder.shouldRefreshTypeface(false, true, "body", true, "body")) tfRefreshes[0]++;
        check(tfRefreshes[0] == 0,
            "R-45 ParagraphBinder.shouldRefreshTypeface skips redundant typeface refreshes within same font family");
        if (ParagraphBinder.shouldRefreshTypeface(false, true, "body", false, "body")) tfRefreshes[0]++;
        if (ParagraphBinder.shouldRefreshTypeface(false, true, "body", true, "quote")) tfRefreshes[0]++;
        if (ParagraphBinder.shouldRefreshTypeface(true, false, "body", false, "body")) tfRefreshes[0]++;
        check(tfRefreshes[0] == 3,
            "R-45 ParagraphBinder.shouldRefreshTypeface refreshes on role/quote switch and theme changes");

        // Binder decision sanity checks (NoteBinder, ToolGroupBinder, MsgFooterBinder)
        check(NoteBinder.resolveLayoutMode(new NoteBlock("n1", "u1", "user", "", "info", "📎 /tmp/a.pdf"))
                == NoteBinder.NoteLayoutMode.USER_FILE,
            "R-45 NoteBinder resolves USER_FILE mode");
        ToolGroupBlock singleTg = new ToolGroupBlock("tg1", "m1", "assistant", "", "", "done", false,
            List.of(new ToolEntry("r1", "tool", "read_file", "a", "", "ok", "done")));
        check(ToolGroupBinder.resolveGroupDisplayMode(singleTg) == ToolGroupBinder.GroupDisplayMode.SINGLE_UNWRAP,
            "R-45 ToolGroupBinder resolves SINGLE_UNWRAP mode");
        check(!MsgFooterBinder.resolveFooterActions(new MsgFooterBlock("f1", "m1", "system", "", "", false)).visible(),
            "R-45 MsgFooterBinder collapses empty system footer");

        // R-44/R-45: Mixed payload safety (selection-only fast path must NOT drop content/theme updates)
        check(ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL))
                && BlockBindContext.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL)),
            "R-44/R-45: pure [PAYLOAD_SEL] takes selection-only fast path");
        check(!ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_UPDATE))
                && !BlockBindContext.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_UPDATE)),
            "R-44/R-45: mixed [PAYLOAD_SEL, PAYLOAD_UPDATE] forces full content update");
        check(!ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_THEME))
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of())
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(null),
            "R-44/R-45: theme-mixed, empty, and null payloads bypass selection-only fast path");
    }
}
