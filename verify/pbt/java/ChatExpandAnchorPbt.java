package ha.chi.neo.pbt;

import ha.chi.neo.ui.chat.core.ChatExpandAnchorHelper;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.model.*;

import java.util.*;
import java.util.function.Function;

/**
 * Property-Based Stateful Testing for:
 *  - ChatExpandAnchorHelper (ToggleAnchorState state machine, offset/clamp math, decision precedence, block/row matching)
 *  - ChatPaginationController pure decision & scroll geometry functions
 */
public final class ChatExpandAnchorPbt {

    // ── Property 1: ToggleAnchorState Stateful Machine ────────────────────

    private sealed interface AnchorOp {
        record Prepare(String blockId, boolean hasOffset, int topOffset, boolean expanding, boolean liveStreaming, boolean clampCollapse) implements AnchorOp {}
        record UpdateOffset(int nextTopOffset) implements AnchorOp {}
        record InPlaceToggle(boolean expanding, boolean liveStreaming) implements AnchorOp {}
        record SetLive(boolean live) implements AnchorOp {}
        record SetLiveHint(boolean hint) implements AnchorOp {}
        record ReleaseHold() implements AnchorOp {}
        record ClearPending() implements AnchorOp {}
        record ResetAll() implements AnchorOp {}
        record ApplyNull() implements AnchorOp {}
        record ResampleNull() implements AnchorOp {}
    }

    private static String runToggleAnchorSeq(List<AnchorOp> ops, String onlyCategory) {
        ChatExpandAnchorHelper.ToggleAnchorState st = new ChatExpandAnchorHelper.ToggleAnchorState();
        // Reference model
        String expBid = "";
        boolean expHasOff = false;
        int expOff = 0;
        boolean expClamp = false;
        boolean expHold = false;
        boolean expLive = false;
        boolean expHint = false;

        try {
            for (int i = 0; i < ops.size(); i++) {
                AnchorOp op = ops.get(i);
                if (op instanceof AnchorOp.Prepare p) {
                    st.prepare(p.blockId(), p.hasOffset(), p.topOffset(), p.expanding(), p.liveStreaming(), p.clampCollapse());
                    expBid = p.blockId() == null ? "" : p.blockId();
                    expClamp = !p.expanding() && p.clampCollapse();
                    expHasOff = !expBid.isEmpty() && p.hasOffset();
                    expOff = expHasOff ? ((!p.expanding() && p.clampCollapse() && p.topOffset() < 0) ? 0 : p.topOffset()) : 0;
                    expLive = p.liveStreaming();
                    expHold = p.expanding();
                } else if (op instanceof AnchorOp.UpdateOffset u) {
                    st.updateSampledOffset(u.nextTopOffset());
                    if (!expBid.isEmpty()) {
                        expHasOff = true;
                        expOff = (expClamp && u.nextTopOffset() < 0) ? 0 : u.nextTopOffset();
                    }
                } else if (op instanceof AnchorOp.InPlaceToggle t) {
                    boolean hadPendingBefore = st.hasPending();
                    st.onInPlaceToggle(t.expanding(), t.liveStreaming());
                    expLive = t.liveStreaming();
                    expHold = t.expanding();
                    // Check: if a pending virtualized anchor was awaiting commit and user performs an in-place toggle,
                    // does ToggleAnchorState leave pendingBlockId/clampNonNegative active with conflicting hold state?
                    if (hadPendingBefore && st.hasPending() && !t.expanding() && st.pendingTopOffset() < 0) {
                        // Track separately as an observability check only if invariant violated below
                    }
                } else if (op instanceof AnchorOp.SetLive s) {
                    st.setLastLiveStreaming(s.live());
                    expLive = s.live();
                } else if (op instanceof AnchorOp.SetLiveHint h) {
                    st.setLiveHint(h.hint());
                    expHint = h.hint();
                } else if (op instanceof AnchorOp.ReleaseHold) {
                    st.releaseUserExpandHold();
                    expHold = false;
                } else if (op instanceof AnchorOp.ClearPending) {
                    st.clearPending();
                    expBid = "";
                    expHasOff = false;
                    expOff = 0;
                    expClamp = false;
                } else if (op instanceof AnchorOp.ResetAll) {
                    st.resetAll();
                    expBid = "";
                    expHasOff = false;
                    expOff = 0;
                    expClamp = false;
                    expHold = false;
                    expLive = false;
                    expHint = false;
                } else if (op instanceof AnchorOp.ApplyNull) {
                    boolean res = st.applyAndClear(null, null, null);
                    expBid = "";
                    expHasOff = false;
                    expOff = 0;
                    expClamp = false;
                    if (res) {
                        String err = "apply_null_returned_true :: step=" + i;
                        if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                    }
                } else if (op instanceof AnchorOp.ResampleNull) {
                    st.resampleIfPending(null, null);
                }

                // Invariant 1: hasPending === !pendingBlockId.isEmpty()
                if (st.hasPending() != !st.pendingBlockId().isEmpty()) {
                    String err = "pending_flag_mismatch :: step=" + i;
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }
                // Invariant 2: when !hasPending, no dangling offset
                if (!st.hasPending() && (st.hasPendingOffset() || st.pendingTopOffset() != 0)) {
                    String err = "dangling_offset_without_pending :: step=" + i + " off=" + st.pendingTopOffset();
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }
                // Invariant 3: clampNonNegative guarantees pendingTopOffset >= 0 whenever active
                if (expClamp && st.hasPendingOffset() && st.pendingTopOffset() < 0) {
                    String err = "clamp_non_negative_broken :: step=" + i + " off=" + st.pendingTopOffset();
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }
                // Invariant 4: exact shadow-model equivalence
                if (!Objects.equals(expBid, st.pendingBlockId())
                    || expHasOff != st.hasPendingOffset()
                    || expOff != st.pendingTopOffset()
                    || expHold != st.isUserExpandHold()
                    || (expLive || expHint) != st.lastLiveStreaming()) {
                    String err = "model_divergence :: step=" + i + " op=" + op;
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }
            }
            return null;
        } catch (Throwable ex) {
            String err = "anchor_state_exception_" + ex.getClass().getSimpleName() + " :: " + ex;
            if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
            return null;
        }
    }

    private static void testToggleAnchorStateMachine(PbtCore.SuiteReport report, long baseSeed, int trials) {
        String propName = "ToggleAnchorState_machine";
        String[] bids = { null, "", "tg:1", "code:9", "step:2" };
        int[] extremeOffsets = { Integer.MIN_VALUE, -5000, -18, -1, 0, 1, 120, 5000, Integer.MAX_VALUE };
        long totalSteps = 0;

        for (int t = 0; t < trials; t++) {
            long seed = baseSeed + t;
            PbtCore.Rng rng = new PbtCore.Rng(seed);
            int len = 50;
            List<AnchorOp> ops = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                int k = rng.nextInt(10);
                int off = rng.chance(0.5) ? extremeOffsets[rng.nextInt(extremeOffsets.length)] : rng.nextInt(-3000, 3000);
                switch (k) {
                    case 0, 1 -> ops.add(new AnchorOp.Prepare(rng.pick(bids), rng.nextBool(), off, rng.nextBool(), rng.nextBool(), rng.nextBool()));
                    case 2, 3 -> ops.add(new AnchorOp.UpdateOffset(off));
                    case 4 -> ops.add(new AnchorOp.InPlaceToggle(rng.nextBool(), rng.nextBool()));
                    case 5 -> ops.add(new AnchorOp.SetLive(rng.nextBool()));
                    case 6 -> ops.add(new AnchorOp.SetLiveHint(rng.nextBool()));
                    case 7 -> ops.add(rng.nextBool() ? new AnchorOp.ReleaseHold() : new AnchorOp.ClearPending());
                    case 8 -> ops.add(new AnchorOp.ResetAll());
                    default -> ops.add(rng.nextBool() ? new AnchorOp.ApplyNull() : new AnchorOp.ResampleNull());
                }
            }
            totalSteps += len;

            String err = runToggleAnchorSeq(ops, null);
            if (err != null) {
                String cat = PbtCore.categoryOf(err);
                String key = propName + ":" + cat;
                if (!report.hasFailureKey(key)) {
                    List<AnchorOp> shrunk = PbtCore.shrink(ops, seq -> runToggleAnchorSeq(seq, cat), cat, null);
                    String finalErr = runToggleAnchorSeq(shrunk, cat);
                    report.recordFailure(key, new PbtCore.Failure(propName, cat, seed, ops.size(), shrunk.size(), finalErr,
                        shrunk.stream().map(Object::toString).toList()));
                }
            }
        }
        report.recordRun(trials, totalSteps);
    }

    // ── Property 2: Anchor Offset & Pagination Geometry Math ──────────────

    private static void testOffsetAndGeometryMath(PbtCore.SuiteReport report, long baseSeed, int cases) {
        String propName = "AnchorOffset_and_Geometry";
        PbtCore.Rng rng = new PbtCore.Rng(baseSeed + 100_000L);
        int[] edgeInts = { Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -100000, -1, 0, 1, 28, 320, 100000, Integer.MAX_VALUE - 1, Integer.MAX_VALUE };

        for (int i = 0; i < cases; i++) {
            int x = rng.chance(0.3) ? edgeInts[rng.nextInt(edgeInts.length)] : rng.nextInt(-50000, 50000);
            int y = rng.chance(0.3) ? edgeInts[rng.nextInt(edgeInts.length)] : rng.nextInt(-50000, 50000);
            boolean clamp = rng.nextBool();
            boolean expanding = rng.nextBool();

            // adjustAnchorOffsetPx: idempotent, monotonic, non-negative when (!expanding && clamp)
            int ax = ChatExpandAnchorHelper.adjustAnchorOffsetPx(x, clamp, expanding);
            int aax = ChatExpandAnchorHelper.adjustAnchorOffsetPx(ax, clamp, expanding);
            if (ax != aax) {
                report.recordFailure(propName + ":adjust_not_idempotent",
                    new PbtCore.Failure(propName, "adjust_not_idempotent", baseSeed + i, 1, 1,
                        "adjust(" + x + ")=" + ax + " != adjust(" + ax + ")=" + aax, List.of("adjustAnchorOffsetPx")));
            }
            if (!expanding && clamp && ax < 0) {
                report.recordFailure(propName + ":adjust_negative_when_clamped",
                    new PbtCore.Failure(propName, "adjust_negative_when_clamped", baseSeed + i, 1, 1,
                        "x=" + x + " -> " + ax, List.of("adjustAnchorOffsetPx")));
            }
            int ay = ChatExpandAnchorHelper.adjustAnchorOffsetPx(y, clamp, expanding);
            if (x <= y && ax > ay) {
                report.recordFailure(propName + ":adjust_not_monotonic",
                    new PbtCore.Failure(propName, "adjust_not_monotonic", baseSeed + i, 1, 1,
                        "x=" + x + " y=" + y + " ax=" + ax + " ay=" + ay, List.of("adjustAnchorOffsetPx")));
            }

            // computeAnchorOffsetPx realistic range check (no overflow)
            int decTop = rng.nextInt(-200000, 200000);
            int padTop = rng.nextInt(0, 500);
            int got = ChatExpandAnchorHelper.computeAnchorOffsetPx(decTop, padTop, clamp, expanding);
            long exactDiff = (long) decTop - (long) padTop;
            long want = (!expanding && clamp && exactDiff < 0) ? 0L : exactDiff;
            if (got != want) {
                report.recordFailure(propName + ":compute_offset_mismatch",
                    new PbtCore.Failure(propName, "compute_offset_mismatch", baseSeed + i, 1, 1,
                        "got=" + got + " want=" + want,
                        List.of("computeAnchorOffsetPx(" + decTop + "," + padTop + "," + clamp + "," + expanding + ")")));
            }

            // ChatPaginationController.isNearBottomPx realistic range vs long arithmetic
            int range = rng.nextInt(-10, 500000);
            int extent = rng.nextInt(0, 5000);
            int offset = rng.nextInt(0, Math.max(1, range));
            int thresh = rng.nextInt(-10, 2000);
            boolean canDown = rng.nextBool();
            boolean near = ChatPaginationController.isNearBottomPx(range, extent, offset, thresh, canDown);
            boolean wantNear = (!canDown || range <= 0) || Math.max(0L, (long) range - (long) extent - (long) offset) <= Math.max(0L, (long) thresh);
            if (near != wantNear) {
                report.recordFailure(propName + ":isNearBottomPx_mismatch",
                    new PbtCore.Failure(propName, "isNearBottomPx_mismatch", baseSeed + i, 1, 1,
                        "got=" + near + " want=" + wantNear,
                        List.of("isNearBottomPx(" + range + "," + extent + "," + offset + "," + thresh + "," + canDown + ")")));
            }

            // computeHeightShrinkScrollDy
            int newH = rng.nextInt(-50, 3000);
            int oldH = rng.nextInt(-50, 3000);
            boolean sticking = rng.nextBool();
            int itemCount = rng.nextInt(-5, 100);
            int dy = ChatPaginationController.computeHeightShrinkScrollDy(newH, oldH, sticking, itemCount);
            if (dy < 0) {
                report.recordFailure(propName + ":height_shrink_negative",
                    new PbtCore.Failure(propName, "height_shrink_negative", baseSeed + i, 1, 1,
                        "dy=" + dy, List.of("computeHeightShrinkScrollDy(" + newH + "," + oldH + "," + sticking + "," + itemCount + ")")));
            }
        }
        report.recordRun(1, cases * 4L);
    }

    // ── Property 3: Exhaustive Decision Precedence & Hold Policy ──────────

    private static void testDecisionPrecedence(PbtCore.SuiteReport report) {
        String propName = "DecisionPrecedence_exhaustive";
        int[] counts = { Integer.MIN_VALUE, -1, 0, 1, 36, 100, Integer.MAX_VALUE };
        long checks = 0;

        for (int count : counts) {
            for (int mask = 0; mask < 16; mask++) {
                boolean initScroll = (mask & 1) != 0;
                boolean moreNewer = (mask & 2) != 0;
                boolean prepend = (mask & 4) != 0;
                boolean pendingToggle = (mask & 8) != 0;
                checks++;

                ChatExpandAnchorHelper.ExpandCommitAction act = ChatExpandAnchorHelper.decideToggleCommit(
                    count, initScroll, moreNewer, prepend, pendingToggle);
                boolean keepInit = ChatPaginationController.shouldKeepPendingInitialScrollToEnd(initScroll, moreNewer);

                if (count <= 0 && act != ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD) {
                    report.recordFailure(propName + ":empty_not_delegate",
                        new PbtCore.Failure(propName, "empty_not_delegate", 0, 1, 1, "count=" + count + " act=" + act, List.of("decideToggleCommit")));
                }
                if (keepInit && act != ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD) {
                    report.recordFailure(propName + ":init_scroll_preempted",
                        new PbtCore.Failure(propName, "init_scroll_preempted", 0, 1, 1, "keepInit=true but act=" + act, List.of("decideToggleCommit")));
                }
                if (prepend && act != ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD) {
                    report.recordFailure(propName + ":prepend_double_dispatch",
                        new PbtCore.Failure(propName, "prepend_double_dispatch", 0, 1, 1, "prepend=true but act=" + act, List.of("decideToggleCommit")));
                }
                if (!pendingToggle && act != ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD) {
                    report.recordFailure(propName + ":no_pending_not_delegate",
                        new PbtCore.Failure(propName, "no_pending_not_delegate", 0, 1, 1, "pendingToggle=false but act=" + act, List.of("decideToggleCommit")));
                }
                if (count > 0 && !keepInit && !prepend && pendingToggle && act != ChatExpandAnchorHelper.ExpandCommitAction.ANCHOR_TOGGLE) {
                    report.recordFailure(propName + ":missed_anchor_toggle",
                        new PbtCore.Failure(propName, "missed_anchor_toggle", 0, 1, 1, "expected ANCHOR_TOGGLE", List.of("decideToggleCommit")));
                }

                // Cross-check with decidePrependCommit mutual exclusion
                for (int pmask = 0; pmask < 16; pmask++) {
                    boolean pureTop = (pmask & 1) != 0;
                    boolean attached = (pmask & 2) != 0;
                    boolean hasAnchor = (pmask & 4) != 0;
                    boolean stick = (pmask & 8) != 0;
                    checks++;
                    ChatPaginationController.PrependDecision pd = ChatPaginationController.decidePrependCommit(
                        count, initScroll, prepend, pureTop, attached, hasAnchor, stick, true, moreNewer);
                    if (keepInit && count > 0 && pd != ChatPaginationController.PrependDecision.SCROLL_BOTTOM) {
                        report.recordFailure(propName + ":prepend_init_scroll_broken",
                            new PbtCore.Failure(propName, "prepend_init_scroll_broken", 0, 1, 1, "pd=" + pd, List.of("decidePrependCommit")));
                    }
                    if (moreNewer && pd == ChatPaginationController.PrependDecision.SCROLL_BOTTOM) {
                        report.recordFailure(propName + ":scrolled_bottom_when_moreNewer",
                            new PbtCore.Failure(propName, "scrolled_bottom_when_moreNewer", 0, 1, 1, "moreNewer=true but SCROLL_BOTTOM", List.of("decidePrependCommit")));
                    }
                }
            }
        }

        // Hold & scroll release exhaustive checks
        int[] dys = { Integer.MIN_VALUE, -100, -1, 0, 1, 24, Integer.MAX_VALUE };
        for (int mask = 0; mask < 16; mask++) {
            boolean hold = (mask & 1) != 0;
            boolean canDown = (mask & 2) != 0;
            boolean live = (mask & 4) != 0;
            boolean pending = (mask & 8) != 0;
            checks++;
            boolean keep = ChatExpandAnchorHelper.shouldKeepUserExpandHold(hold, canDown, live, pending);
            if (keep != (hold && (canDown || live || pending))) {
                report.recordFailure(propName + ":keep_hold_mismatch",
                    new PbtCore.Failure(propName, "keep_hold_mismatch", 0, 1, 1, "mask=" + mask, List.of("shouldKeepUserExpandHold")));
            }
            for (int dy : dys) {
                checks++;
                boolean rel = ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(hold, dy, canDown);
                if (rel != (hold && dy > 0 && canDown)) {
                    report.recordFailure(propName + ":release_hold_mismatch",
                        new PbtCore.Failure(propName, "release_hold_mismatch", 0, 1, 1, "hold=" + hold + " dy=" + dy, List.of("shouldReleaseExpandHoldOnScroll")));
                }
            }
        }
        report.recordRun(1, checks);
    }

    // ── Property 4: Block / Row Matching & Empty-Key / Prefix Collisions ──

    private static void testBlockMatching(PbtCore.SuiteReport report, long baseSeed, int cases) {
        String propName = "BlockMatching_invariants";
        PbtCore.Rng rng = new PbtCore.Rng(baseSeed + 200_000L);
        String[] keys = { "", "tg1", "tg1:0", "tg1:run:shell:c1", "tg1:run:shell:c1:1", "c1", ":0", ":foo", "th1", "other", null };

        for (int i = 0; i < cases; i++) {
            String rowStepKey = rng.pick(keys);
            String rowGroupId = rng.pick(keys);
            String groupId = rng.pick(keys);
            String entryId = rng.pick(keys);
            boolean isLast = rng.nextBool();
            List<ToolEntry> entries = rng.nextBool()
                ? List.of()
                : List.of(new ToolEntry(rng.pick("", "c1", "th1"), "tool", "Bash", "ls", "", "", "done"));

            ToolStepRowBlock row = new ToolStepRowBlock(
                "row_" + i, "m1", "assistant", rowGroupId, rowStepKey, rng.nextBool(), "shell", false,
                entries, 0, true, isLast, List.of()
            );
            ToolGroupBlock grp = new ToolGroupBlock(
                groupId, "m1", "assistant", "steps", "", "done", rng.nextBool(), entries
            );
            ParagraphBlock para = new ParagraphBlock("p1", "m1", "assistant", "body", 0, 0, "", false, "hi", List.of());

            try {
                boolean mRow = ChatExpandAnchorHelper.matchesToolStepOnRow(row, entryId);
                boolean mGrp = ChatExpandAnchorHelper.matchesToolStepOnGroup(grp, entryId);

                // Invariant A: type safety & null safety
                if (ChatExpandAnchorHelper.matchesToolStepOnRow(grp, entryId)
                    || ChatExpandAnchorHelper.matchesToolStepOnRow(para, entryId)
                    || ChatExpandAnchorHelper.matchesToolStepOnRow(null, entryId)) {
                    report.recordFailure(propName + ":row_matched_non_row",
                        new PbtCore.Failure(propName, "row_matched_non_row", baseSeed + i, 1, 1, "entryId=" + entryId, List.of("matchesToolStepOnRow")));
                }
                if (ChatExpandAnchorHelper.matchesToolStepOnGroup(row, entryId)
                    || ChatExpandAnchorHelper.matchesToolStepOnGroup(para, entryId)
                    || ChatExpandAnchorHelper.matchesToolStepOnGroup(null, entryId)) {
                    report.recordFailure(propName + ":group_matched_non_group",
                        new PbtCore.Failure(propName, "group_matched_non_group", baseSeed + i, 1, 1, "entryId=" + entryId, List.of("matchesToolStepOnGroup")));
                }
                if (ChatExpandAnchorHelper.matchesToolStepEntry(row, entryId) != mRow
                    || ChatExpandAnchorHelper.matchesToolStepEntry(grp, entryId) != mGrp) {
                    report.recordFailure(propName + ":entry_union_mismatch",
                        new PbtCore.Failure(propName, "entry_union_mismatch", baseSeed + i, 1, 1, "entryId=" + entryId, List.of("matchesToolStepEntry")));
                }

                // Invariant B: Empty stepKey with no matching entry MUST NOT match arbitrary ":..." entryId
                if (row.stepKey().isEmpty() && entries.isEmpty() && mRow) {
                    String key = propName + ":empty_stepKey_false_match";
                    report.recordFailure(key, new PbtCore.Failure(propName, "empty_stepKey_false_match", baseSeed + i, 1, 1,
                        "ToolStepRowBlock(stepKey='', entries=[]) matched entryId='" + entryId + "' via startsWith(stepKey + ':')",
                        List.of("matchesToolStepOnRow(ToolStepRowBlock(stepKey='', entries=[]), '" + entryId + "') == true")));
                }

                // Invariant C: Empty group blockId with no matching item MUST NOT match arbitrary ":..." entryId
                if (grp.blockId().isEmpty() && entries.isEmpty() && mGrp) {
                    String key = propName + ":empty_groupBlockId_false_match";
                    report.recordFailure(key, new PbtCore.Failure(propName, "empty_groupBlockId_false_match", baseSeed + i, 1, 1,
                        "ToolGroupBlock(blockId='', items=[]) matched entryId='" + entryId + "' via startsWith(blockId + ':')",
                        List.of("matchesToolStepOnGroup(ToolGroupBlock(blockId='', items=[]), '" + entryId + "') == true")));
                }

                // Invariant D: Agents strip ownership
                boolean asRow = ChatExpandAnchorHelper.matchesAgentsStripOnStepRow(row, groupId);
                boolean wantAsRow = isLast && groupId != null && !groupId.isEmpty() && groupId.equals(row.groupBlockId());
                if (asRow != wantAsRow) {
                    report.recordFailure(propName + ":agents_strip_row_mismatch",
                        new PbtCore.Failure(propName, "agents_strip_row_mismatch", baseSeed + i, 1, 1,
                            "got=" + asRow + " want=" + wantAsRow, List.of("matchesAgentsStripOnStepRow")));
                }
                boolean asGrp = ChatExpandAnchorHelper.matchesAgentsStripOnGroup(grp, groupId);
                boolean wantAsGrp = groupId != null && !groupId.isEmpty() && groupId.equals(grp.blockId());
                if (asGrp != wantAsGrp) {
                    report.recordFailure(propName + ":agents_strip_grp_mismatch",
                        new PbtCore.Failure(propName, "agents_strip_grp_mismatch", baseSeed + i, 1, 1,
                            "got=" + asGrp + " want=" + wantAsGrp, List.of("matchesAgentsStripOnGroup")));
                }
            } catch (Throwable ex) {
                String cat = "matching_exception_" + ex.getClass().getSimpleName();
                report.recordFailure(propName + ":" + cat, new PbtCore.Failure(propName, cat, baseSeed + i, 1, 1,
                    ex.toString(), List.of("entryId=" + entryId)));
            }
        }
        report.recordRun(1, cases);
    }

    public static void main(String[] args) {
        long seed = PbtCore.parseSeed(args, 2026121102L);
        int baseSteps = PbtCore.parseSteps(args, 15000);
        PbtCore.SuiteReport report = new PbtCore.SuiteReport("Java: ChatExpandAnchorHelper + ChatPaginationController", seed);

        testToggleAnchorStateMachine(report, seed, Math.max(300, baseSteps / 40));
        testOffsetAndGeometryMath(report, seed, Math.max(5000, baseSteps / 2));
        testDecisionPrecedence(report);
        testBlockMatching(report, seed, Math.max(5000, baseSteps / 2));

        report.printSummary();
    }
}
