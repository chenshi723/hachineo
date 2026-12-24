package ha.chi.neo.pbt;

import ha.chi.neo.ui.model.*;

import java.util.*;
import java.util.function.Function;

/**
 * Property-Based Stateful Testing for:
 *  - BlockReducer & BlockReducerHelper (applyEvent / applyBatch equivalence, streaming invariants, tool correlation, pruning)
 *  - ChatState + PageWindowReducer integrated pagination & live-stream lifecycle
 *  - PageWindowReducer direct adversarial stress (30,000+ ops)
 */
public final class BlockReducerPbt {

    // ── Generators ────────────────────────────────────────────────────────

    private static UiBlock makeBlock(PbtCore.Rng rng, String blockId, String msgId, boolean allowToolGroup) {
        int kind = rng.nextInt(allowToolGroup ? 6 : 5);
        return switch (kind) {
            case 0 -> new ParagraphBlock(blockId, msgId, "assistant", "body", 0, 0, "", false, "txt-" + rng.nextInt(100), List.of());
            case 1 -> new MsgHeaderBlock(blockId, msgId, "assistant", "Antigravity", rng.nextBool() ? "等待中" : "", rng.nextBool());
            case 2 -> new MsgFooterBlock(blockId, msgId, "assistant", "meta-" + rng.nextInt(10), "copy", rng.nextBool());
            case 3 -> new NoteBlock(blockId, msgId, "system", "nk-" + rng.nextInt(4), "info", "note-" + rng.nextInt(50));
            case 4 -> new PermCardBlock(blockId, msgId, "assistant", "p-" + rng.nextInt(5), "Bash", "ls", "detail", "", false);
            default -> {
                int n = rng.nextInt(1, 3);
                List<ToolEntry> items = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String tid = "t" + rng.nextInt(1, 8);
                    String st = rng.pick("running", "background", "done", "error", "unknown");
                    items.add(new ToolEntry(tid, rng.nextBool() ? "tool" : "thinking", "Bash", "cmd", "{}", rng.nextBool() ? "" : "out", st));
                }
                yield new ToolGroupBlock(blockId, msgId, "assistant", "tools", "", ToolGroupBlock.computeGroupStatus(items), rng.nextBool(), items);
            }
        };
    }

    private static Map<String, Object> makePatchMap(PbtCore.Rng rng) {
        int kind = rng.nextInt(7);
        Map<String, Object> m = new LinkedHashMap<>();
        switch (kind) {
            case 0 -> m.put("text", "patched-" + rng.nextInt(100));
            case 1 -> {
                m.put("decision", rng.pick("allow", "deny"));
                m.put("resolved", rng.nextBool());
            }
            case 2 -> {
                m.put("streaming", rng.nextBool());
                m.put("badge", rng.pick("", "running", "done"));
                m.put("meta", "m-" + rng.nextInt(10));
            }
            case 3 -> {
                Map<String, Object> tr = new LinkedHashMap<>();
                tr.put("id", "t" + rng.nextInt(1, 8));
                tr.put("ok", rng.nextBool());
                tr.put("cancelled", rng.nextBool());
                tr.put("text", "res-" + rng.nextInt(50));
                m.put("toolResult", tr);
            }
            case 4 -> {
                Map<String, Object> ep = new LinkedHashMap<>();
                ep.put("id", "t" + rng.nextInt(1, 8));
                ep.put("status", rng.pick("running", "done", "error", "background"));
                ep.put("outputPreview", "ep-" + rng.nextInt(50));
                m.put("entryPatch", ep);
                if (rng.nextBool()) m.put("title", "t-" + rng.nextInt(5));
            }
            case 5 -> {
                List<Map<String, Object>> eps = new ArrayList<>();
                for (int i = 0; i < rng.nextInt(1, 3); i++) {
                    Map<String, Object> ep = new LinkedHashMap<>();
                    ep.put("id", "t" + rng.nextInt(1, 8));
                    ep.put("status", rng.pick("running", "done", "error"));
                    eps.add(ep);
                }
                m.put("entryPatches", eps);
            }
            default -> {
                m.put("title", "gt-" + rng.nextInt(10));
                m.put("summary", "gs-" + rng.nextInt(10));
                m.put("status", rng.pick("done", "running", "error"));
            }
        }
        return m;
    }

    private static NativeStreamEvent makeStreamEvent(
        PbtCore.Rng rng,
        String[] msgPool,
        String[] bidPool,
        int baseEpoch,
        boolean adversarial
    ) {
        int kind = rng.nextInt(adversarial ? 10 : 8);
        int epoch = Math.max(1, baseEpoch + rng.nextInt(-1, 2));
        String msgId = rng.pick(msgPool);
        switch (kind) {
            case 0, 1, 2 -> { // PatchBlocks
                int n = rng.nextInt(0, 3);
                List<UiBlock> blks = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String bid = rng.pick(bidPool);
                    String bMsg = (adversarial && rng.chance(0.25)) ? (rng.nextBool() ? "" : rng.pick(msgPool)) : msgId;
                    blks.add(makeBlock(rng, bid, bMsg, true));
                }
                int from = adversarial ? rng.nextInt(-2, 5) : rng.nextInt(0, 3);
                int del = adversarial ? rng.nextInt(-2, 4) : rng.nextInt(0, 3);
                return new NativeStreamEvent.PatchBlocks("s1", "r1", msgId, epoch, from, del, blks);
            }
            case 3 -> { // UpdateBlock
                return new NativeStreamEvent.UpdateBlock("s1", "r1", msgId, epoch, rng.pick(bidPool), makePatchMap(rng));
            }
            case 4 -> { // ResetMsg
                int n = rng.nextInt(0, 3);
                List<UiBlock> blks = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String bMsg = (adversarial && rng.chance(0.25)) ? "" : msgId;
                    blks.add(makeBlock(rng, rng.pick(bidPool), bMsg, true));
                }
                return new NativeStreamEvent.ResetMsg("s1", "r1", msgId, epoch, blks);
            }
            case 5 -> { // ResetLive
                return new NativeStreamEvent.ResetLive(epoch);
            }
            case 6 -> { // AgEvent
                String k = rng.chance(0.8) ? "done" : "spawn";
                String by = rng.pick("", "main", "sub");
                String id = adversarial && rng.chance(0.2) ? "" : "ag" + rng.nextInt(1, 4);
                String name = adversarial && rng.chance(0.2) ? "" : "worker" + rng.nextInt(1, 4);
                String st = rng.pick("done", "completed", "failed", "error", "stopped", "cancelled", "");
                return new NativeStreamEvent.AgEvent(k, "s1", id, name, by, st, "why", "", 100L);
            }
            case 7 -> { // SubDoneEvent
                String id = "t" + rng.nextInt(1, 8);
                String toolId = rng.nextBool() ? id : "t" + rng.nextInt(1, 8);
                String st = rng.pick("done", "completed", "failed", "stopped", "cancelled", "");
                return new NativeStreamEvent.SubDoneEvent("s1", id, toolId, st, rng.nextBool(), "sum", rng.nextBool() ? "" : "err");
            }
            case 8 -> { // Heartbeat / RunLifecycle (no-op for BlockReducer)
                return rng.nextBool()
                    ? new NativeStreamEvent.Heartbeat("hb")
                    : new NativeStreamEvent.RunLifecycle("run_end", "s1", "r1", false);
            }
            default -> { // null event (adversarial)
                return null;
            }
        }
    }

    private static String fmtEvent(NativeStreamEvent ev) {
        if (ev == null) return "null";
        if (ev instanceof NativeStreamEvent.PatchBlocks pb) {
            StringBuilder sb = new StringBuilder();
            sb.append("PatchBlocks(msg='").append(pb.msgId()).append("', ep=").append(pb.schemaEpoch())
              .append(", from=").append(pb.fromIndex()).append(", del=").append(pb.deleteCount()).append(", blks=[");
            for (int i = 0; i < pb.blocks().size(); i++) {
                if (i > 0) sb.append(",");
                UiBlock b = pb.blocks().get(i);
                sb.append(b.blockType()).append("{id='").append(b.blockId()).append("',msg='").append(b.msgId()).append("'}");
            }
            return sb.append("])").toString();
        }
        if (ev instanceof NativeStreamEvent.ResetMsg rm) {
            StringBuilder sb = new StringBuilder();
            sb.append("ResetMsg(msg='").append(rm.msgId()).append("', ep=").append(rm.schemaEpoch()).append(", blks=[");
            for (int i = 0; i < rm.blocks().size(); i++) {
                if (i > 0) sb.append(",");
                UiBlock b = rm.blocks().get(i);
                sb.append(b.blockType()).append("{id='").append(b.blockId()).append("',msg='").append(b.msgId()).append("'}");
            }
            return sb.append("])").toString();
        }
        if (ev instanceof NativeStreamEvent.UpdateBlock ub) {
            return "UpdateBlock(bid='" + ub.blockId() + "', ep=" + ub.schemaEpoch() + ", patch=" + ub.patch().keySet() + ")";
        }
        if (ev instanceof NativeStreamEvent.ResetLive rl) {
            return "ResetLive(ep=" + rl.schemaEpoch() + ")";
        }
        if (ev instanceof NativeStreamEvent.AgEvent ag) {
            return "AgEvent(k='" + ag.k() + "', id='" + ag.id() + "', by='" + ag.by() + "', st='" + ag.status() + "')";
        }
        if (ev instanceof NativeStreamEvent.SubDoneEvent sub) {
            return "SubDone(id='" + sub.id() + "', toolId='" + sub.toolId() + "', st='" + sub.status() + "', ok=" + sub.ok() + ")";
        }
        return ev.getClass().getSimpleName();
    }

    // ── Property 1: applyBatch === sequential applyEvent ──────────────────

    private static void testBatchEquivalence(PbtCore.SuiteReport report, long baseSeed, int trials, boolean adversarial) {
        String propName = adversarial ? "applyBatch_equiv_adversarial" : "applyBatch_equiv_realistic";
        String[] msgPool = adversarial
            ? new String[] { "", "m1", "m2", "live:r1", "live:r2" }
            : new String[] { "m1", "m2", "live:r1", "live:r2" };
        String[] bidPool = new String[] { "b1", "b2", "b3", "b4", "b5", "live:b1" };

        long totalSteps = 0;
        for (int t = 0; t < trials; t++) {
            long seed = baseSeed + (adversarial ? 100_000L : 0L) + t;
            PbtCore.Rng rng = new PbtCore.Rng(seed);

            // Initial doc
            int initN = rng.nextInt(0, 6);
            List<UiBlock> initBlocks = new ArrayList<>(initN);
            for (int i = 0; i < initN; i++) {
                String m = rng.pick(msgPool);
                initBlocks.add(makeBlock(rng, "init_" + i, m, true));
            }
            Map<String, ToolResultPatch> tr = new LinkedHashMap<>();
            if (rng.nextBool()) tr.put("t1", new ToolResultPatch("t1", true, false, "ok1"));
            if (rng.nextBool()) tr.put("t2", new ToolResultPatch("t2", false, true, "cancel2"));
            int initEpoch = rng.nextInt(1, 3);
            int dropped = rng.nextBool() ? 0 : rng.nextInt(1, 4);
            BlockReducer.Document initDoc = new BlockReducer.Document(initEpoch, initBlocks, tr);

            int batchLen = rng.nextInt(2, 24);
            List<NativeStreamEvent> batch = new ArrayList<>(batchLen);
            for (int i = 0; i < batchLen; i++) {
                batch.add(makeStreamEvent(rng, msgPool, bidPool, initEpoch, adversarial));
            }
            totalSteps += batchLen;

            Function<List<NativeStreamEvent>, String> check = seq -> {
                try {
                    BlockReducer.Document seqDoc = initDoc;
                    for (NativeStreamEvent ev : seq) {
                        seqDoc = BlockReducer.applyEvent(seqDoc, ev, dropped);
                    }
                    BlockReducer.Document batchDoc = BlockReducer.applyBatch(initDoc, seq, dropped);
                    if (!seqDoc.equals(batchDoc)) {
                        boolean hasEmptyMsg = seq.stream().anyMatch(e ->
                            (e instanceof NativeStreamEvent.PatchBlocks pb && (pb.msgId().isEmpty() || pb.blocks().stream().anyMatch(b -> b.msgId().isEmpty())))
                            || (e instanceof NativeStreamEvent.ResetMsg rm && (rm.msgId().isEmpty() || rm.blocks().stream().anyMatch(b -> b.msgId().isEmpty())))
                        );
                        String tag = hasEmptyMsg ? "batch_ne_seq_empty_msgId" : "batch_ne_seq_nonempty_msgId";
                        return tag + " :: initEpoch=" + initEpoch + " dropped=" + dropped
                            + " seqEpoch=" + seqDoc.schemaEpoch() + " batchEpoch=" + batchDoc.schemaEpoch()
                            + " seqSize=" + seqDoc.blocks().size() + " batchSize=" + batchDoc.blocks().size()
                            + " seqIds=" + blockBrief(seqDoc.blocks()) + " batchIds=" + blockBrief(batchDoc.blocks());
                    }
                    return null;
                } catch (Throwable ex) {
                    return "batch_exception_" + ex.getClass().getSimpleName() + " :: " + ex;
                }
            };

            String err = check.apply(batch);
            if (err != null) {
                String cat = PbtCore.categoryOf(err);
                String key = propName + ":" + cat;
                if (!report.hasFailureKey(key)) {
                    List<NativeStreamEvent> shrunk = PbtCore.shrink(batch, check, cat, null);
                    String finalErr = check.apply(shrunk);
                    List<String> trace = new ArrayList<>();
                    trace.add("InitDoc(epoch=" + initEpoch + ", dropped=" + dropped + ", blocks=" + blockBrief(initDoc.blocks()) + ")");
                    for (NativeStreamEvent ev : shrunk) trace.add(fmtEvent(ev));
                    report.recordFailure(key, new PbtCore.Failure(propName, cat, seed, batch.size(), shrunk.size(), finalErr, trace));
                }
            }
        }
        report.recordRun(trials, totalSteps);
    }

    private static String blockBrief(List<UiBlock> blocks) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < Math.min(blocks.size(), 10); i++) {
            if (i > 0) sb.append(",");
            UiBlock b = blocks.get(i);
            sb.append(b.blockId()).append("@").append(b.msgId());
        }
        if (blocks.size() > 10) sb.append(",...(").append(blocks.size()).append(")");
        return sb.append("]").toString();
    }

    // ── Property 2: BlockReducer Core Invariants ──────────────────────────

    private sealed interface CoreOp {
        record Ev(NativeStreamEvent ev, int dropped) implements CoreOp {}
        record Prepend(NativeSessionPage older) implements CoreOp {}
        record Prune(int maxUnmatched) implements CoreOp {}
    }

    private static void testBlockReducerCore(PbtCore.SuiteReport report, long baseSeed, int trials) {
        String propName = "BlockReducer_core_invariants";
        String[] msgPool = new String[] { "m1", "m2", "live:r1", "live:r2" };
        String[] bidPool = new String[] { "b1", "b2", "b3", "b4", "live:b1", "live:b2" };
        long totalSteps = 0;

        for (int t = 0; t < trials; t++) {
            long seed = baseSeed + 200_000L + t;
            PbtCore.Rng rng = new PbtCore.Rng(seed);
            int len = 40;
            List<CoreOp> ops = new ArrayList<>(len);
            int approxEpoch = 1;
            for (int i = 0; i < len; i++) {
                int r = rng.nextInt(10);
                if (r < 7) {
                    NativeStreamEvent ev = makeStreamEvent(rng, msgPool, bidPool, approxEpoch, false);
                    if (ev instanceof NativeStreamEvent.ResetLive rl && rl.schemaEpoch() > approxEpoch) approxEpoch = rl.schemaEpoch();
                    ops.add(new CoreOp.Ev(ev, rng.chance(0.2) ? rng.nextInt(1, 5) : 0));
                } else if (r < 9) {
                    int bn = rng.nextInt(0, 3);
                    List<UiBlock> blks = new ArrayList<>(bn);
                    for (int j = 0; j < bn; j++) {
                        blks.add(makeBlock(rng, "old_" + i + "_" + j, "om" + i, true));
                    }
                    Map<String, ToolResultPatch> tr = new LinkedHashMap<>();
                    if (rng.nextBool()) tr.put("t" + rng.nextInt(1, 10), new ToolResultPatch("t1", rng.nextBool(), rng.nextBool(), "oldres"));
                    NativeSessionPage pg = new NativeSessionPage("s1", "t", "", Math.max(1, approxEpoch + rng.nextInt(-1, 1)),
                        blks, i + ":0", true, 100L, "", tr);
                    ops.add(new CoreOp.Prepend(pg));
                } else {
                    ops.add(new CoreOp.Prune(rng.pick(1, 2, 4, 512)));
                }
            }
            totalSteps += len;

            Function<List<CoreOp>, String> check = seq -> {
                BlockReducer.Document doc = BlockReducer.Document.empty(1);
                try {
                    for (int idx = 0; idx < seq.size(); idx++) {
                        CoreOp op = seq.get(idx);
                        BlockReducer.Document prev = doc;
                        if (op instanceof CoreOp.Ev e) {
                            doc = BlockReducer.applyEvent(prev, e.ev(), e.dropped());
                            if (doc.schemaEpoch() < prev.schemaEpoch()) {
                                return "epoch_regressed :: step=" + idx + " prev=" + prev.schemaEpoch() + " next=" + doc.schemaEpoch();
                            }
                            if (e.ev() instanceof NativeStreamEvent.ResetLive rl) {
                                if (rl.schemaEpoch() <= prev.schemaEpoch() && !doc.equals(prev)) {
                                    return "stale_reset_live_mutated :: step=" + idx;
                                }
                                if (rl.schemaEpoch() > prev.schemaEpoch()) {
                                    for (UiBlock b : doc.blocks()) {
                                        if (b.msgId().startsWith("live:")) {
                                            return "reset_live_left_live_block :: step=" + idx + " bid=" + b.blockId() + " msg=" + b.msgId();
                                        }
                                    }
                                    List<UiBlock> expectedNonLive = new ArrayList<>();
                                    for (UiBlock b : prev.blocks()) if (!b.msgId().startsWith("live:")) expectedNonLive.add(b);
                                    if (!doc.blocks().equals(expectedNonLive)) {
                                        return "reset_live_altered_nonlive :: step=" + idx;
                                    }
                                }
                            }
                            if (e.ev() instanceof NativeStreamEvent.PatchBlocks pb) {
                                if (pb.schemaEpoch() < prev.schemaEpoch() && !doc.equals(prev)) {
                                    return "stale_patch_mutated :: step=" + idx;
                                }
                                boolean hadMsg = prev.blocks().stream().anyMatch(b -> pb.msgId().equals(b.msgId()));
                                if (!hadMsg && e.dropped() > 0 && pb.msgId().startsWith("live:") && !doc.equals(prev)) {
                                    return "gap_guard_violated_patch :: step=" + idx + " msg=" + pb.msgId();
                                }
                            }
                            if (e.ev() instanceof NativeStreamEvent.ResetMsg rm) {
                                if (rm.schemaEpoch() < prev.schemaEpoch() && !doc.equals(prev)) {
                                    return "stale_reset_msg_mutated :: step=" + idx;
                                }
                                boolean hadMsg = prev.blocks().stream().anyMatch(b -> rm.msgId().equals(b.msgId()));
                                if (!hadMsg && e.dropped() > 0 && rm.msgId().startsWith("live:") && !doc.equals(prev)) {
                                    return "gap_guard_violated_reset_msg :: step=" + idx + " msg=" + rm.msgId();
                                }
                            }
                            if (e.ev() instanceof NativeStreamEvent.AgEvent ag && "done".equals(ag.k()) && e.dropped() > 0) {
                                // When bottom pages are dropped (scrolled up in history), AgEvent("done") must not append a brand new AgMarkBlock into the middle of history!
                                if (doc.blocks().size() > prev.blocks().size()) {
                                    return "gap_guard_violated_ag_done :: step=" + idx + " dropped=" + e.dropped()
                                        + " appended=" + doc.blocks().get(doc.blocks().size() - 1).blockId();
                                }
                            }
                        } else if (op instanceof CoreOp.Prepend p) {
                            doc = BlockReducer.prependOlderPage(prev, p.older());
                            int expectedEpoch = Math.max(prev.schemaEpoch(), p.older().schemaEpoch());
                            if (doc.schemaEpoch() != expectedEpoch) {
                                return "prepend_epoch_mismatch :: got=" + doc.schemaEpoch() + " want=" + expectedEpoch;
                            }
                            int tailStart = doc.blocks().size() - prev.blocks().size();
                            if (tailStart < 0) return "prepend_shrank_doc :: prev=" + prev.blocks().size() + " next=" + doc.blocks().size();
                            Set<String> prevIds = new HashSet<>();
                            for (UiBlock b : prev.blocks()) prevIds.add(b.blockId());
                            for (int k = 0; k < tailStart; k++) {
                                if (prevIds.contains(doc.blocks().get(k).blockId())) {
                                    return "prepend_dup_blockId :: dup=" + doc.blocks().get(k).blockId();
                                }
                            }
                        } else if (op instanceof CoreOp.Prune pr) {
                            int half = prev.blocks().size() / 2;
                            List<UiBlock> kept = prev.blocks().subList(0, half);
                            Map<String, ToolResultPatch> pruned = BlockReducer.pruneToolResults(prev.blocks(), kept, prev.toolResults(), pr.maxUnmatched());
                            Set<String> keptToolIds = new HashSet<>();
                            for (UiBlock b : kept) {
                                if (b instanceof ToolGroupBlock tg) {
                                    for (ToolEntry te : tg.items()) if (!te.id().isEmpty()) keptToolIds.add(te.id());
                                }
                            }
                            Set<String> droppedOnly = new HashSet<>();
                            for (UiBlock b : prev.blocks()) {
                                if (b instanceof ToolGroupBlock tg) {
                                    for (ToolEntry te : tg.items()) if (!te.id().isEmpty() && !keptToolIds.contains(te.id())) droppedOnly.add(te.id());
                                }
                            }
                            for (String kid : keptToolIds) {
                                if (prev.toolResults().containsKey(kid) && !pruned.containsKey(kid)) {
                                    return "prune_lost_kept_tool_result :: id=" + kid;
                                }
                            }
                            for (String did : droppedOnly) {
                                if (pruned.containsKey(did)) {
                                    return "prune_leaked_dropped_tool_result :: id=" + did;
                                }
                            }
                            int unmatchedCount = 0;
                            for (String k : pruned.keySet()) if (!keptToolIds.contains(k)) unmatchedCount++;
                            if (unmatchedCount > pr.maxUnmatched()) {
                                return "prune_unmatched_exceeded_cap :: count=" + unmatchedCount + " cap=" + pr.maxUnmatched();
                            }
                            doc = new BlockReducer.Document(prev.schemaEpoch(), kept, pruned);
                        }
                        // Non-null contract on every UiBlock
                        for (UiBlock b : doc.blocks()) {
                            if (b == null || b.blockId() == null || b.msgId() == null || b.role() == null
                                || b.blockType() == null || b.fallbackPlainText() == null) {
                                return "null_uiblock_field :: step=" + idx;
                            }
                        }
                    }
                    return null;
                } catch (Throwable ex) {
                    return "core_exception_" + ex.getClass().getSimpleName() + " :: " + ex;
                }
            };

            String err = check.apply(ops);
            if (err != null) {
                String cat = PbtCore.categoryOf(err);
                String key = propName + ":" + cat;
                if (!report.hasFailureKey(key)) {
                    List<CoreOp> shrunk = PbtCore.shrink(ops, check, cat, null);
                    String finalErr = check.apply(shrunk);
                    List<String> trace = new ArrayList<>();
                    for (CoreOp op : shrunk) {
                        if (op instanceof CoreOp.Ev e) trace.add("ApplyEvent(dropped=" + e.dropped() + ", " + fmtEvent(e.ev()) + ")");
                        else if (op instanceof CoreOp.Prepend p) trace.add("PrependOlder(cur=" + p.older().cursor() + ", blks=" + p.older().blocks().size() + ")");
                        else if (op instanceof CoreOp.Prune pr) trace.add("PruneToolResults(cap=" + pr.maxUnmatched() + ")");
                    }
                    report.recordFailure(key, new PbtCore.Failure(propName, cat, seed, ops.size(), shrunk.size(), finalErr, trace));
                }
            }
        }
        report.recordRun(trials, totalSteps);
    }

    // ── Property 3: ChatState + BlockReducer + PageWindowReducer lifecycle ─

    private sealed interface ChatOp {
        record InitPage(int epoch, int blockCount, String cursor, boolean hasMoreOlder, String liveRunId, String nextCur, boolean hasMoreNewer) implements ChatOp {}
        record StreamLivePatch(int runNum, int epoch, int fromIdx, int delCnt, int addCnt, boolean resetMsg) implements ChatOp {}
        record StreamUpdateTail(int epoch) implements ChatOp {}
        record StreamResetLive(int epochDelta) implements ChatOp {}
        record StreamAgDone(String agId, String status) implements ChatOp {}
        record LoadOlder(int epoch, int blockCount, String cursor, boolean hasMoreOlder, boolean overlapFirst) implements ChatOp {}
        record LoadNewer(int epoch, int blockCount, String cursor, String nextCursor, boolean hasMoreNewer, boolean overlapLast, boolean useStateNextCur) implements ChatOp {}
        record RefreshTail(int epochDelta, int blockCount, String cursor, boolean overlapTail, boolean useLastPageCursor, String liveRunId) implements ChatOp {}
        record ToggleTool(String bid) implements ChatOp {}
    }

    private static NativeSessionPage buildPage(String prefix, int epoch, int count, String cursor, boolean hasMoreOlder,
                                               String liveRunId, String nextCursor, boolean hasMoreNewer, UiBlock extraOverlap) {
        List<UiBlock> blks = new ArrayList<>();
        if (extraOverlap != null) blks.add(extraOverlap);
        for (int i = 0; i < count; i++) {
            String id = prefix + "_b" + i;
            String msg = prefix + "_m" + (i / 2);
            blks.add(new ParagraphBlock(id, msg, "assistant", "body", 0, 0, "", false, "p-" + id, List.of()));
        }
        return new NativeSessionPage("s1", "chat", "/ws", epoch, blks, cursor, hasMoreOlder, 100L,
            liveRunId, Collections.emptyMap(), "boot1", 1L, -1, 0L, 0, nextCursor, hasMoreNewer, false, List.of());
    }

    private static String checkChatStateInvariants(List<ChatOp> seq, String onlyCategory) {
        ChatState st = ChatState.initial(1L, "s1", "chat");
        int pageGen = 0;
        int liveSeq = 0;
        try {
            for (int i = 0; i < seq.size(); i++) {
                ChatOp op = seq.get(i);
                ChatState prev = st;
                boolean isPaginationOp = false;
                boolean checkEpochMono = true;

                if (op instanceof ChatOp.InitPage ip) {
                    pageGen++;
                    NativeSessionPage pg = buildPage("init" + pageGen, ip.epoch(), ip.blockCount(), ip.cursor(),
                        ip.hasMoreOlder(), ip.liveRunId(), ip.nextCur(), ip.hasMoreNewer(), null);
                    st = prev.withInitialPage(pg);
                    isPaginationOp = true;
                    checkEpochMono = false; // fresh session load resets state
                } else if (op instanceof ChatOp.StreamLivePatch sp) {
                    int ep = Math.max(1, prev.schemaEpoch() + sp.epoch());
                    String msgId = "live:r" + sp.runNum();
                    List<UiBlock> blks = new ArrayList<>(sp.addCnt());
                    for (int k = 0; k < sp.addCnt(); k++) {
                        liveSeq++;
                        blks.add(new ParagraphBlock("live:b" + liveSeq, msgId, "assistant", "body", 0, 0, "", false, "lv" + liveSeq, List.of()));
                    }
                    NativeStreamEvent ev = sp.resetMsg()
                        ? new NativeStreamEvent.ResetMsg("s1", "r" + sp.runNum(), msgId, ep, blks)
                        : new NativeStreamEvent.PatchBlocks("s1", "r" + sp.runNum(), msgId, ep, sp.fromIdx(), sp.delCnt(), blks);
                    int gapGuard = prev.hasMoreNewer() ? Math.max(1, prev.droppedFromBottom()) : prev.droppedFromBottom();
                    BlockReducer.Document nd = BlockReducer.applyEvent(prev.toDocument(), ev, gapGuard);
                    st = prev.withDocument(nd, true);
                } else if (op instanceof ChatOp.StreamUpdateTail su) {
                    if (!prev.blocks().isEmpty()) {
                        UiBlock tail = prev.blocks().get(prev.blocks().size() - 1);
                        int ep = Math.max(1, prev.schemaEpoch() + su.epoch());
                        NativeStreamEvent ev = new NativeStreamEvent.UpdateBlock("s1", "r1", tail.msgId(), ep,
                            tail.blockId(), Map.of("text", "upd-" + i));
                        int gapGuard = prev.hasMoreNewer() ? Math.max(1, prev.droppedFromBottom()) : prev.droppedFromBottom();
                        BlockReducer.Document nd = BlockReducer.applyEvent(prev.toDocument(), ev, gapGuard);
                        st = prev.withDocument(nd, prev.liveStreaming());
                    }
                } else if (op instanceof ChatOp.StreamResetLive rl) {
                    int ep = Math.max(1, prev.schemaEpoch() + rl.epochDelta());
                    BlockReducer.Document nd = BlockReducer.applyEvent(prev.toDocument(), new NativeStreamEvent.ResetLive(ep));
                    st = prev.withDocument(nd, false);
                } else if (op instanceof ChatOp.StreamAgDone ag) {
                    int gapGuard = prev.hasMoreNewer() ? Math.max(1, prev.droppedFromBottom()) : prev.droppedFromBottom();
                    BlockReducer.Document nd = BlockReducer.applyEvent(prev.toDocument(),
                        new NativeStreamEvent.AgEvent("done", "s1", ag.agId(), "sub", "main", ag.status(), "", "", 1L), gapGuard);
                    st = prev.withDocument(nd, prev.liveStreaming());
                } else if (op instanceof ChatOp.LoadOlder lo) {
                    pageGen++;
                    UiBlock overlap = (lo.overlapFirst() && !prev.blocks().isEmpty()) ? prev.blocks().get(0) : null;
                    NativeSessionPage pg = buildPage("old" + pageGen, Math.max(1, prev.schemaEpoch() + lo.epoch()),
                        lo.blockCount(), lo.cursor(), lo.hasMoreOlder(), "", "", false, overlap);
                    st = prev.withOlderPage(pg);
                    isPaginationOp = true;
                } else if (op instanceof ChatOp.LoadNewer ln) {
                    pageGen++;
                    String cur = ln.useStateNextCur() && !prev.nextCursor().isEmpty() ? prev.nextCursor() : ln.cursor();
                    UiBlock overlap = (ln.overlapLast() && !prev.blocks().isEmpty()) ? prev.blocks().get(prev.blocks().size() - 1) : null;
                    NativeSessionPage pg = buildPage("new" + pageGen, Math.max(1, prev.schemaEpoch() + ln.epoch()),
                        ln.blockCount(), cur, true, "", ln.nextCursor(), ln.hasMoreNewer(), overlap);
                    st = prev.withNewerPage(pg);
                    isPaginationOp = true;
                } else if (op instanceof ChatOp.RefreshTail rt) {
                    pageGen++;
                    String cur;
                    if (rt.useLastPageCursor() && !prev.pages().isEmpty()) {
                        cur = prev.pages().get(prev.pages().size() - 1).pageCursor();
                    } else {
                        cur = rt.cursor();
                    }
                    UiBlock overlap = null;
                    if (rt.overlapTail()) {
                        for (int k = prev.blocks().size() - 1; k >= 0; k--) {
                            UiBlock b = prev.blocks().get(k);
                            if (!b.msgId().startsWith("live:") && !b.blockId().startsWith("live:")) {
                                overlap = b;
                                break;
                            }
                        }
                    }
                    int ep = Math.max(1, prev.schemaEpoch() + rt.epochDelta());
                    NativeSessionPage pg = buildPage("ref" + pageGen, ep, rt.blockCount(), cur, true,
                        rt.liveRunId(), "", false, overlap);
                    st = prev.withRefreshedInitialPage(pg);
                    isPaginationOp = true;
                } else if (op instanceof ChatOp.ToggleTool tt) {
                    st = prev.toggleToolExpanded(tt.bid());
                }

                // ── Invariant checks ──
                // 1. blocksSeq monotonicity & change detection
                if (st.blocksSeq() < prev.blocksSeq()) {
                    String err = "blocksSeq_regressed :: step=" + i + " prev=" + prev.blocksSeq() + " next=" + st.blocksSeq();
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }
                if (!st.blocks().equals(prev.blocks()) && st.blocksSeq() == prev.blocksSeq()) {
                    String err = "blocks_changed_without_blocksSeq_bump :: step=" + i + " op=" + op;
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }

                // 2. prependSeq monotonicity
                if (st.prependSeq() < prev.prependSeq()) {
                    String err = "prependSeq_regressed :: step=" + i;
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }

                // 3. schemaEpoch monotonicity within a session
                if (checkEpochMono && st.schemaEpoch() < prev.schemaEpoch()) {
                    String err = "schemaEpoch_regressed :: step=" + i + " op=" + op
                        + " prevEpoch=" + prev.schemaEpoch() + " nextEpoch=" + st.schemaEpoch();
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }

                // 4. Page window cap
                if (isPaginationOp && st.pages().size() > ChatState.UI_MAX_CACHED_PAGES) {
                    String err = "pages_exceeded_32 :: step=" + i + " pages=" + st.pages().size();
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }

                // 5. pages blockCount sum == non-live block count (checked after pagination ops)
                if (isPaginationOp && !(op instanceof ChatOp.RefreshTail && (prev.droppedFromBottom() > 0 || prev.hasMoreNewer()))) {
                    int pageSum = 0;
                    for (BlockReducer.PageSlice ps : st.pages()) pageSum += ps.blockCount();
                    int nonLive = 0;
                    for (UiBlock b : st.blocks()) {
                        if (!b.msgId().startsWith("live:") && !b.blockId().startsWith("live:")) nonLive++;
                    }
                    if (pageSum != nonLive) {
                        String err = "pages_sum_mismatch_nonlive :: step=" + i + " op=" + op
                            + " pageSum=" + pageSum + " nonLive=" + nonLive + " totalBlocks=" + st.blocks().size()
                            + " pages=" + st.pages().size();
                        if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                    }
                }

                // 6. live:* blocks MUST only appear at tail (never before non-live blocks)
                boolean sawLive = false;
                for (UiBlock b : st.blocks()) {
                    boolean isLive = b.msgId().startsWith("live:") || b.blockId().startsWith("live:");
                    if (isLive) sawLive = true;
                    else if (sawLive) {
                        String err = "nonlive_after_live_block :: step=" + i + " op=" + op
                            + " nonLive=" + b.blockId() + "@" + b.msgId();
                        if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                    }
                }

                // 7. No duplicate blockIds
                Set<String> seenIds = new HashSet<>(st.blocks().size() * 2);
                for (UiBlock b : st.blocks()) {
                    if (!seenIds.add(b.blockId())) {
                        String err = "duplicate_blockId :: step=" + i + " op=" + op + " dup=" + b.blockId();
                        if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                    }
                }

                // 8. RefreshTail gap branch: if droppedFromBottom increased, canLoadNewerOrJumpLatest must not be wedged
                // Specifically: if droppedFromBottom > 0 and hasMoreNewer == false and nextCursor is empty,
                // appendNewerPage will reject ALL newer pages because cursorsContiguous("") == false!
                if (op instanceof ChatOp.RefreshTail && st.droppedFromBottom() > prev.droppedFromBottom()
                    && st.nextCursor().isEmpty() && !st.hasMoreNewer()) {
                    String err = "refresh_gap_sets_dropped_without_nextCursor :: step=" + i
                        + " dropped=" + st.droppedFromBottom() + " nextCursor='' hasMoreNewer=false";
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }
            }
            return null;
        } catch (Throwable ex) {
            String err = "chatstate_exception_" + ex.getClass().getSimpleName() + " :: " + ex;
            if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
            return null;
        }
    }

    private static void testChatStateLifecycle(PbtCore.SuiteReport report, long baseSeed, int trials) {
        String propName = "ChatState_PageWindow_lifecycle";
        // Check each invariant independently so one bug doesn't shadow other bugs!
        String[] targetCategories = {
            "blocksSeq_regressed",
            "blocks_changed_without_blocksSeq_bump",
            "prependSeq_regressed",
            "schemaEpoch_regressed",
            "pages_exceeded_32",
            "pages_sum_mismatch_nonlive",
            "nonlive_after_live_block",
            "duplicate_blockId",
            "refresh_gap_sets_dropped_without_nextCursor"
        };

        long totalSteps = 0;
        for (int t = 0; t < trials; t++) {
            long seed = baseSeed + 300_000L + t;
            PbtCore.Rng rng = new PbtCore.Rng(seed);
            int len = 60;
            List<ChatOp> ops = new ArrayList<>(len);
            // Always begin with an initial page
            ops.add(new ChatOp.InitPage(1, rng.nextInt(1, 4), "500:0", true, "", "", false));
            int curOff = 500;
            for (int i = 1; i < len; i++) {
                int r = rng.nextInt(100);
                if (r < 22) {
                    ops.add(new ChatOp.StreamLivePatch(rng.nextInt(1, 3), rng.nextInt(-1, 2), rng.nextInt(0, 3), rng.nextInt(0, 2), rng.nextInt(1, 3), rng.chance(0.25)));
                } else if (r < 32) {
                    ops.add(new ChatOp.StreamUpdateTail(rng.nextInt(0, 2)));
                } else if (r < 40) {
                    ops.add(new ChatOp.StreamResetLive(rng.pick(0, 1)));
                } else if (r < 48) {
                    ops.add(new ChatOp.StreamAgDone("ag" + rng.nextInt(1, 3), rng.pick("done", "failed", "stopped")));
                } else if (r < 68) {
                    curOff = Math.max(0, curOff - rng.nextInt(10, 40));
                    ops.add(new ChatOp.LoadOlder(rng.nextInt(0, 2), rng.nextInt(0, 3), curOff + ":" + rng.nextInt(0, 3), rng.nextBool(), rng.chance(0.2)));
                } else if (r < 82) {
                    int off = rng.nextInt(400, 700);
                    ops.add(new ChatOp.LoadNewer(rng.nextInt(0, 2), rng.nextInt(0, 3),
                        off + ":" + rng.nextInt(0, 3), (off + 20) + ":0", rng.nextBool(), rng.chance(0.2), rng.chance(0.75)));
                } else if (r < 95) {
                    int off = rng.nextInt(500, 700);
                    ops.add(new ChatOp.RefreshTail(rng.pick(-1, 0, 1), rng.nextInt(0, 3),
                        off + ":0", rng.chance(0.45), rng.chance(0.35), rng.chance(0.2) ? "r9" : ""));
                } else {
                    ops.add(new ChatOp.ToggleTool("b" + rng.nextInt(1, 5)));
                }
            }
            totalSteps += len;

            // Check general exceptions first
            String anyErr = checkChatStateInvariants(ops, null);
            if (anyErr != null && PbtCore.categoryOf(anyErr).startsWith("chatstate_exception")) {
                String cat = PbtCore.categoryOf(anyErr);
                String key = propName + ":" + cat;
                if (!report.hasFailureKey(key)) {
                    List<ChatOp> shrunk = PbtCore.shrink(ops, seq -> checkChatStateInvariants(seq, cat), cat, null);
                    String finalErr = checkChatStateInvariants(shrunk, cat);
                    report.recordFailure(key, new PbtCore.Failure(propName, cat, seed, ops.size(), shrunk.size(), finalErr,
                        shrunk.stream().map(Object::toString).toList()));
                }
            }

            // Probe each distinct invariant category so none is masked
            for (String cat : targetCategories) {
                String key = propName + ":" + cat;
                if (report.hasFailureKey(key)) continue;
                String err = checkChatStateInvariants(ops, cat);
                if (err != null) {
                    List<ChatOp> shrunk = PbtCore.shrink(ops, seq -> checkChatStateInvariants(seq, cat), cat, null);
                    String finalErr = checkChatStateInvariants(shrunk, cat);
                    report.recordFailure(key, new PbtCore.Failure(propName, cat, seed, ops.size(), shrunk.size(), finalErr,
                        shrunk.stream().map(Object::toString).toList()));
                }
            }
        }
        report.recordRun(trials, totalSteps);
    }

    // ── Property 4: PageWindowReducer Direct Adversarial Stress (30,000+ ops) ──

    private static void testPageWindowDirectStress(PbtCore.SuiteReport report, long baseSeed, int totalOps) {
        String propName = "PageWindowReducer_direct_stress";
        PbtCore.Rng rng = new PbtCore.Rng(baseSeed + 400_000L);
        int opsDone = 0;

        // 4a: Realistic + boundary trimPagesFromBottom & trimPagesFromTop
        for (int i = 0; i < totalOps / 2; i++) {
            opsDone++;
            int numPages = rng.nextInt(0, 40);
            int maxPages = rng.pick(-5, 0, 1, 2, 8, 32);
            List<BlockReducer.PageSlice> pages = new ArrayList<>(numPages);
            List<UiBlock> blocks = new ArrayList<>();
            int bid = 0;
            for (int p = 0; p < numPages; p++) {
                int cnt = rng.chance(0.05) ? -rng.nextInt(1, 4) : rng.nextInt(0, 4);
                pages.add(new BlockReducer.PageSlice((p * 10) + ":0", cnt));
                for (int k = 0; k < Math.max(0, cnt); k++) {
                    blocks.add(new ParagraphBlock("pb" + bid, "pm" + bid, "assistant", "body", 0, 0, "", false, "x", List.of()));
                    bid++;
                }
            }
            boolean fromTop = rng.nextBool();
            try {
                BlockReducer.PagedWindow w = fromTop
                    ? PageWindowReducer.trimPagesFromTop(blocks, pages, "0:0", rng.nextBool(), maxPages)
                    : PageWindowReducer.trimPagesFromBottom(blocks, pages, "0:0", rng.nextBool(), maxPages);
                int cap = Math.max(1, maxPages);
                if (w.pages().size() > cap) {
                    String key = propName + ":trim_cap_violated";
                    report.recordFailure(key, new PbtCore.Failure(propName, "trim_cap_violated", baseSeed + 400_000L + i, 1, 1,
                        "pages=" + w.pages().size() + " > cap=" + cap,
                        List.of((fromTop ? "trimPagesFromTop" : "trimPagesFromBottom") + "(pages=" + numPages + ", maxPages=" + maxPages + ")")));
                }
                if (w.droppedFromBottom() < 0) {
                    String key = propName + ":negative_dropped";
                    report.recordFailure(key, new PbtCore.Failure(propName, "negative_dropped", baseSeed + 400_000L + i, 1, 1,
                        "droppedFromBottom=" + w.droppedFromBottom(), List.of("trim")));
                }
            } catch (Throwable ex) {
                String cat = "trim_exception_" + ex.getClass().getSimpleName();
                report.recordFailure(propName + ":" + cat, new PbtCore.Failure(propName, cat, baseSeed + 400_000L + i, 1, 1,
                    ex.toString(), List.of((fromTop ? "trimPagesFromTop" : "trimPagesFromBottom") + "(pages=" + numPages + ", maxPages=" + maxPages + ")")));
            }
        }

        // 4b: Overflow probe on PageSlice.blockCount sum in trimPagesFromBottom / trimPagesFromTop
        {
            opsDone++;
            List<UiBlock> blocks = List.of(new ParagraphBlock("b0", "m0", "assistant", "body", 0, 0, "", false, "x", List.of()));
            List<BlockReducer.PageSlice> overflowPages = List.of(
                new BlockReducer.PageSlice("0:0", Integer.MAX_VALUE),
                new BlockReducer.PageSlice("1:0", 1),
                new BlockReducer.PageSlice("2:0", 1)
            );
            try {
                PageWindowReducer.trimPagesFromBottom(blocks, overflowPages, "0:0", false, 2);
            } catch (Throwable ex) {
                String cat = "trimBottom_int_overflow_" + ex.getClass().getSimpleName();
                report.recordFailure(propName + ":" + cat, new PbtCore.Failure(propName, cat, baseSeed + 450_000L, 1, 1,
                    ex.toString(), List.of("trimPagesFromBottom(1 block, [MAX_VALUE, 1, 1], maxPages=2)")));
            }
            try {
                PageWindowReducer.trimPagesFromTop(blocks, overflowPages, "0:0", false, 1);
            } catch (Throwable ex) {
                String cat = "trimTop_int_overflow_" + ex.getClass().getSimpleName();
                report.recordFailure(propName + ":" + cat, new PbtCore.Failure(propName, cat, baseSeed + 450_001L, 1, 1,
                    ex.toString(), List.of("trimPagesFromTop(1 block, [MAX_VALUE, 1, 1], maxPages=1)")));
            }
        }

        // 4c: Randomized appendNewerPage cursor contiguity & guard stress (remaining half of totalOps)
        String[] weirdCursors = {
            "", "0:0", "10:0", "10:2", "10:5", "20:0", "20:1", "999999999999999999999:0",
            "abc", "10:", ":5", "-1:0", "10:-1", "10:0:1", "0:999999999999999999"
        };
        ChatState st = ChatState.initial(1L, "s1", "t").withInitialPage(
            buildPage("p0", 1, 3, "10:0", true, "", "10:3", true, null)
        );
        for (int i = 0; i < totalOps / 2; i++) {
            opsDone++;
            String cur = rng.pick(weirdCursors);
            String nextCur = rng.pick(weirdCursors);
            boolean moreNewer = rng.nextBool();
            int cnt = rng.nextInt(0, 3);
            NativeSessionPage newer = buildPage("nw" + i, 1, cnt, cur, true, rng.chance(0.2) ? "r1" : "", nextCur, moreNewer, null);
            try {
                ChatState prev = st;
                ChatState next = PageWindowReducer.appendNewerPage(prev, newer);
                if (next.pages().size() > ChatState.UI_MAX_CACHED_PAGES) {
                    report.recordFailure(propName + ":append_exceeded_32",
                        new PbtCore.Failure(propName, "append_exceeded_32", baseSeed + 400_000L + i, 1, 1,
                            "pages=" + next.pages().size(), List.of("appendNewerPage")));
                }
                if (next.droppedFromBottom() < 0) {
                    report.recordFailure(propName + ":append_neg_dropped",
                        new PbtCore.Failure(propName, "append_neg_dropped", baseSeed + 400_000L + i, 1, 1,
                            "dropped=" + next.droppedFromBottom(), List.of("appendNewerPage")));
                }
                // Check: if prev.hasMoreNewer() && prev.nextCursor() is valid compound "10:3" and cur is "20:0" (forward gap!), MUST reject!
                if (prev.hasMoreNewer() && "10:3".equals(prev.nextCursor()) && "20:0".equals(cur) && next != prev) {
                    report.recordFailure(propName + ":append_accepted_forward_gap",
                        new PbtCore.Failure(propName, "append_accepted_forward_gap", baseSeed + 400_000L + i, 1, 1,
                            "accepted gap cursor 20:0 when expecting 10:3", List.of("appendNewerPage(cur=20:0)")));
                }
                // Reset periodically so state stays diverse
                if (i % 50 == 49) {
                    st = ChatState.initial(1L, "s1", "t").withInitialPage(
                        buildPage("r" + i, 1, 2, "10:0", true, "", rng.pick("10:2", "20:0", ""), rng.nextBool(), null)
                    );
                } else {
                    st = next;
                }
            } catch (Throwable ex) {
                String cat = "append_exception_" + ex.getClass().getSimpleName();
                report.recordFailure(propName + ":" + cat, new PbtCore.Failure(propName, cat, baseSeed + 400_000L + i, 1, 1,
                    ex.toString(), List.of("appendNewerPage(cur=" + cur + ", nextCur=" + nextCur + ", moreNewer=" + moreNewer + ")")));
            }
        }
        report.recordRun(3, opsDone);
    }

    public static void main(String[] args) {
        long seed = PbtCore.parseSeed(args, 2026121101L);
        int baseSteps = PbtCore.parseSteps(args, 15000);
        PbtCore.SuiteReport report = new PbtCore.SuiteReport("Java: BlockReducer + ChatState + PageWindowReducer", seed);

        int batchTrials = Math.max(250, baseSteps / 30);
        testBatchEquivalence(report, seed, batchTrials, false);
        testBatchEquivalence(report, seed, batchTrials, true);
        testBlockReducerCore(report, seed, Math.max(300, baseSteps / 40));
        testChatStateLifecycle(report, seed, Math.max(350, baseSteps / 40));
        testPageWindowDirectStress(report, seed, Math.max(30000, baseSteps * 2));

        report.printSummary();
    }
}
