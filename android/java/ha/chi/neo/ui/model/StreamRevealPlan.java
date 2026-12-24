package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 纯 JVM 流式文本平滑揭示状态机（零 Android 依赖，60/90/120/144Hz 帧率无关）：速率由 StreamRevealPacer 自适应抖动缓冲驱动，
 * 一轮内排空不清空速率记忆；正文排版块与紧急屏障分开处理；超大突增（>2400 字）截断积压；兼容 ui-blocks.js 合并/重拆分不回退。
 */
public final class StreamRevealPlan {
    public enum ActionKind { NONE, IN_PLACE_TAIL_UPDATE, STRUCTURAL_SUBMIT }

    public record StepResult(
        ActionKind kind, List<UiBlock> displayedBlocks, int tailIndex, UiBlock tailBlock, boolean needMoreFrames
    ) {
        static StepResult none(boolean more) { return new StepResult(ActionKind.NONE, null, -1, null, more); }
        static StepResult inPlace(int idx, UiBlock blk, boolean more) { return new StepResult(ActionKind.IN_PLACE_TAIL_UPDATE, null, idx, blk, more); }
        static StepResult structural(List<UiBlock> blocks, boolean more) { return new StepResult(ActionKind.STRUCTURAL_SUBMIT, blocks, -1, null, more); }
    }

    public static final double STREAM_TAU_MS = 650.0;
    public static final double ENDING_TAU_MS = 95.0;
    public static final double STREAM_MIN_CPS = 42.0;
    public static final double ENDING_MIN_CPS = 190.0;
    public static final int MAX_SMOOTH_BACKLOG = 2400;
    public static final int CLAMP_TAIL_CHARS = 240;
    private static final double INITIAL_WAKE_DT_MS = 16.0;

    private final StreamRevealPacer pacer = new StreamRevealPacer();
    private List<UiBlock> target = List.of();
    private boolean targetLive, hasBaseline;
    private int frontierIdx, revealedChars, submittedPrefixLen;
    private double charCarry, accumDtMs;
    private UiBlock submittedTailProto;

    public boolean isActive() { return hasBaseline && frontierIdx < target.size(); }
    public List<UiBlock> authoritativeTarget() { return target; }
    public int frontierIndex() { return frontierIdx; }
    public int revealedChars() { return revealedChars; }
    public double currentCharsPerSecond() { return pacer.currentCps(); }
    public void onIdleElapsed(double idleMs) { pacer.onIdleElapsed(idleMs); }

    /** 静态基准流速曲线计算（供单步速率基线比对；运行期实际步进由 StreamRevealPacer 惯性阻尼驱动）。 */
    public static double computeCharsPerSecond(int remainingChars, boolean ending) {
        if (remainingChars <= 0) return 0.0;
        double tauSec = (ending ? ENDING_TAU_MS : STREAM_TAU_MS) / 1000.0;
        return Math.max(ending ? ENDING_MIN_CPS : STREAM_MIN_CPS, remainingChars / tauSec);
    }

    /** VSYNC 整数倍对齐重排节拍（留出 ~1.5ms 相位抖动余量，避免 60/90/120/144Hz 偶发漏帧掉到半帧率）。 */
    public static double minFrameIntervalMs(UiBlock block, int displayedChars, boolean listScrolling) {
        if (listScrolling) return 32.0;
        if (block instanceof CodeBlock) return displayedChars > 900 ? 20.0 : 13.5;
        if (displayedChars > 2200) return 20.0;
        if (displayedChars > 800) return 13.5;
        return 6.5;
    }

    public void reset() {
        target = List.of(); targetLive = false; hasBaseline = false;
        frontierIdx = 0; revealedChars = 0; charCarry = 0.0; accumDtMs = 0.0;
        submittedTailProto = null; submittedPrefixLen = 0; pacer.reset();
    }

    public StepResult snap(List<UiBlock> blocks, boolean liveStreaming) {
        target = StreamRevealText.safeCopyBlocks(blocks); targetLive = liveStreaming; hasBaseline = true;
        pacer.reset(); return settle();
    }

    public boolean onLiveStreamingChanged(boolean liveStreaming) {
        targetLive = liveStreaming; if (!liveStreaming && !isActive()) pacer.reset();
        return isActive();
    }

    /** 一轮内排空当前目标：落定显示但保留 pacer 速率/间隔记忆（直播中排空≠轮次结束），轮次结束才清零。 */
    private StepResult settle() {
        frontierIdx = target.size(); revealedChars = 0; charCarry = 0.0; accumDtMs = 0.0;
        if (!targetLive) pacer.reset();
        recordSubmittedTail(target); return StepResult.structural(target, false);
    }

    public StepResult onTargetUpdate(List<UiBlock> nextBlocks, boolean liveStreaming, boolean forceSnap) {
        List<UiBlock> next = StreamRevealText.safeCopyBlocks(nextBlocks);
        if (forceSnap || !hasBaseline) return snap(next, liveStreaming);
        if (liveStreaming && !targetLive && !isActive()) pacer.reset();
        List<UiBlock> prev = this.target;
        boolean wasActive = isActive();
        if (!liveStreaming && !wasActive && !StreamRevealText.hasNewLiveAssistantText(prev, next)) return snap(next, false);
        return wasActive ? reconcileWhileActive(prev, next, liveStreaming) : reconcileFromIdle(prev, next, liveStreaming);
    }

    /** Choreographer 逐帧步进：95%+ 帧走 O(1) IN_PLACE_TAIL_UPDATE，完结或跨块才 STRUCTURAL_SUBMIT。 */
    public StepResult tick(double dtMs, boolean listScrolling) {
        if (!isActive()) return StepResult.none(false);
        accumDtMs += Double.isFinite(dtMs) ? Math.max(1.0, Math.min(100.0, dtMs)) : INITIAL_WAKE_DT_MS;
        double minInterval = minFrameIntervalMs(target.get(frontierIdx), revealedChars, listScrolling);
        if (accumDtMs < minInterval) return StepResult.none(true);
        double stepDt = accumDtMs; accumDtMs = 0.0;
        return advanceByDt(stepDt, false);
    }

    private StepResult reconcileWhileActive(List<UiBlock> prev, List<UiBlock> next, boolean liveStreaming) {
        int prevQueued = StreamRevealText.countAllQueuedPaceable(prev, frontierIdx, revealedChars);
        int limit = Math.min(frontierIdx + 1, Math.min(prev.size(), next.size()));
        int diffIdx = StreamRevealAlign.firstStructuralDiverge(prev, next, limit);
        if (diffIdx > frontierIdx && frontierIdx < next.size()) {
            boolean prefixChanged = !StreamRevealAlign.sameContentPrefix(prev, next, frontierIdx);
            UiBlock prevBlk = prev.get(frontierIdx), nextBlk = next.get(frontierIdx);
            String curTxt = StreamRevealText.textOf(nextBlk);
            int prevRev = revealedChars;
            target = next; targetLive = liveStreaming;
            revealedChars = revealedChars > 0 ? StreamRevealText.safeCutIndex(curTxt, Math.min(revealedChars, curTxt.length())) : 0;
            recordArrivalDelta(prevQueued);
            boolean clamped = clampHugeBacklog();
            if (!isActive()) return settle();
            if (revealedChars >= StreamRevealText.textLength(target.get(frontierIdx))) return advancePastCompletedAndEmit();
            if (revealedChars == 0) return revealFirstGraphemeOrAdvance();
            if (prefixChanged || clamped) return emitStructuralFromFrontier();
            boolean sliceMutated = revealedChars != prevRev || !StreamRevealText.sameRevealedSlice(prevBlk, nextBlk, revealedChars);
            return sliceMutated ? emitCurrentFrontier() : StepResult.none(true);
        }
        return reconcileStructuralShift(prev, next, liveStreaming, diffIdx, frontierIdx, revealedChars, prevQueued);
    }

    private StepResult reconcileFromIdle(List<UiBlock> prev, List<UiBlock> next, boolean liveStreaming) {
        int diffIdx = StreamRevealText.firstStructuralDiverge(prev, next, Math.min(prev.size(), next.size()));
        if (diffIdx == prev.size() && next.size() >= prev.size()) {
            int startIdx = prev.size(), startRev = 0;
            boolean prefixChanged = !StreamRevealText.sameContentPrefix(prev, next, Math.max(0, prev.size() - 1));
            if (!prev.isEmpty()) {
                int lastIdx = prev.size() - 1;
                UiBlock prevLast = prev.get(lastIdx), nextLast = next.get(lastIdx);
                if (StreamRevealText.isPaceable(nextLast)
                        && StreamRevealText.textLength(nextLast) > StreamRevealText.textLength(prevLast)) {
                    startIdx = lastIdx;
                    startRev = StreamRevealText.safeCutIndex(
                        StreamRevealText.textOf(nextLast), StreamRevealText.textLength(prevLast));
                } else if (!Objects.equals(prevLast, nextLast)) {
                    prefixChanged = true;
                }
            }
            target = next; targetLive = liveStreaming;
            frontierIdx = startIdx; revealedChars = startRev; charCarry = 0.0; accumDtMs = 0.0;
            skipNonPaceableAtFrontier();
            if (!isActive()) return settle();
            recordArrivalDelta(0);
            clampHugeBacklog();
            if (!isActive()) return settle();
            StepResult r = advanceByDt(INITIAL_WAKE_DT_MS, true);
            return (prefixChanged && r.kind() == ActionKind.IN_PLACE_TAIL_UPDATE) ? emitStructuralFromFrontier() : r;
        }
        int lastPrev = Math.max(0, prev.size() - 1);
        int lastRev = prev.isEmpty() ? 0 : StreamRevealText.textLength(prev.get(lastPrev));
        return reconcileStructuralShift(prev, next, liveStreaming, diffIdx, lastPrev, lastRev, 0);
    }

    private StepResult reconcileStructuralShift(
        List<UiBlock> prev, List<UiBlock> next, boolean liveStreaming,
        int diffIdx, int prevFrontierIdx, int prevRevealed, int prevQueued
    ) {
        StreamRevealAlign.ShiftTarget st = StreamRevealAlign.resolveShiftTarget(
            prev, next, diffIdx, prevFrontierIdx, prevRevealed);
        if (st == null || st.recIdx() < 0 || st.recIdx() >= next.size()) { target = next; targetLive = liveStreaming; return settle(); }
        int nextLen = StreamRevealText.textLength(next.get(st.recIdx()));
        target = next; targetLive = liveStreaming;
        frontierIdx = st.recIdx(); revealedChars = st.matched(); accumDtMs = 0.0;
        if (revealedChars >= nextLen) {
            frontierIdx++; revealedChars = 0; charCarry = 0.0; skipNonPaceableAtFrontier();
            if (!isActive()) return settle();
        }
        recordArrivalDelta(prevQueued);
        clampHugeBacklog();
        if (!isActive()) return settle();
        StepResult stepped = advanceByDt(INITIAL_WAKE_DT_MS, true);
        return stepped.kind() == ActionKind.IN_PLACE_TAIL_UPDATE ? emitStructuralFromFrontier() : stepped;
    }

    private void recordArrivalDelta(int prevQueued) {
        int nextQueued = StreamRevealText.countAllQueuedPaceable(target, frontierIdx, revealedChars);
        int added = Math.max(0, nextQueued - Math.max(0, prevQueued));
        if (added > 0) pacer.onArrival(added, nextQueued);
    }

    private StepResult advanceByDt(double dtMs, boolean ensureMinOneGrapheme) {
        if (!isActive()) return StepResult.none(false);
        int segmentRem = StreamRevealText.countPaceableRemaining(target, frontierIdx, revealedChars);
        if (segmentRem <= 0) return advancePastCompletedAndEmit();
        boolean ending = !targetLive || StreamRevealText.hasUrgentBarrierAhead(target, frontierIdx);
        int effectiveQueued = ending ? segmentRem
            : Math.max(segmentRem, StreamRevealText.countAllQueuedPaceable(target, frontierIdx, revealedChars));
        double exact = charCarry + pacer.stepCps(dtMs, effectiveQueued, ending) * (dtMs / 1000.0);
        int budget = (int) Math.floor(exact);
        if (budget <= 0) {
            if (!ensureMinOneGrapheme) { charCarry = exact; return StepResult.none(true); }
            budget = 1; charCarry = 0.0;
        } else if (budget >= segmentRem) { budget = segmentRem; charCarry = 0.0; }
        else charCarry = exact - budget;
        int startFrontier = frontierIdx;
        advanceFrontierChars(budget);
        skipNonPaceableAtFrontier();
        return frontierIdx == startFrontier ? emitCurrentFrontier() : clampAndEmitAfterSegmentCross();
    }

    private void advanceFrontierChars(int budget) {
        while (frontierIdx < target.size() && budget > 0) {
            UiBlock cur = target.get(frontierIdx);
            if (!StreamRevealText.isPaceable(cur)) { frontierIdx++; revealedChars = 0; continue; }
            String txt = StreamRevealText.textOf(cur);
            int curLen = txt.length(), rem = curLen - revealedChars;
            if (rem <= 0) { frontierIdx++; revealedChars = 0; continue; }
            if (budget < rem) {
                revealedChars = StreamRevealText.safeCutIndex(txt, revealedChars + budget);
                budget = 0;
                if (revealedChars >= curLen) { frontierIdx++; revealedChars = 0; }
            } else {
                budget -= rem; frontierIdx++; revealedChars = 0;
            }
        }
    }

    private StepResult clampAndEmitAfterSegmentCross() {
        if (!isActive()) return settle();
        clampHugeBacklog();
        if (!isActive()) return settle();
        return revealedChars == 0 ? revealFirstGraphemeOrAdvance() : emitStructuralFromFrontier();
    }

    private StepResult revealFirstGraphemeOrAdvance() {
        while (isActive()) {
            skipNonPaceableAtFrontier();
            if (!isActive()) break;
            if (clampHugeBacklog()) {
                if (isActive() && revealedChars > 0) return emitStructuralFromFrontier();
                continue;
            }
            String txt = StreamRevealText.textOf(target.get(frontierIdx));
            revealedChars = StreamRevealText.safeCutIndex(txt, 1);
            if (revealedChars < txt.length()) return emitStructuralFromFrontier();
            frontierIdx++; revealedChars = 0;
        }
        return settle();
    }

    private StepResult advancePastCompletedAndEmit() {
        while (frontierIdx < target.size() && (!StreamRevealText.isPaceable(target.get(frontierIdx))
                || revealedChars >= StreamRevealText.textLength(target.get(frontierIdx)))) {
            frontierIdx++; revealedChars = 0;
        }
        return clampAndEmitAfterSegmentCross();
    }

    private StepResult emitCurrentFrontier() {
        UiBlock cur = target.get(frontierIdx);
        if (submittedPrefixLen == frontierIdx + 1 && StreamRevealText.sameStructure(submittedTailProto, cur)) {
            return StepResult.inPlace(frontierIdx, StreamRevealText.sliceBlock(cur, revealedChars), true);
        }
        return emitStructuralFromFrontier();
    }

    private StepResult emitStructuralFromFrontier() {
        List<UiBlock> displayed = buildDisplayedList();
        recordSubmittedTail(displayed);
        return StepResult.structural(displayed, isActive());
    }

    private List<UiBlock> buildDisplayedList() {
        if (!isActive()) return target;
        List<UiBlock> out = new ArrayList<>(frontierIdx + 1);
        for (int i = 0; i < frontierIdx; i++) out.add(target.get(i));
        out.add(StreamRevealText.sliceBlock(target.get(frontierIdx), revealedChars));
        return Collections.unmodifiableList(out);
    }

    private void recordSubmittedTail(List<UiBlock> submitted) {
        submittedPrefixLen = submitted.size();
        submittedTailProto = submitted.isEmpty() ? null : submitted.get(submitted.size() - 1);
    }

    private boolean clampHugeBacklog() {
        if (!isActive()) return false;
        int totalRem = StreamRevealText.countPaceableRemaining(target, frontierIdx, revealedChars);
        if (totalRem <= MAX_SMOOTH_BACKLOG) return false;
        charCarry = 0.0; advanceFrontierChars(totalRem - CLAMP_TAIL_CHARS);
        skipNonPaceableAtFrontier();
        pacer.onBacklogClamped(isActive()
            ? StreamRevealText.countAllQueuedPaceable(target, frontierIdx, revealedChars) : 0);
        return true;
    }

    private void skipNonPaceableAtFrontier() {
        while (frontierIdx < target.size()) {
            UiBlock b = target.get(frontierIdx);
            if (!StreamRevealText.isPaceable(b) || StreamRevealText.textLength(b) == 0) {
                frontierIdx++; revealedChars = 0;
            } else break;
        }
    }
}
