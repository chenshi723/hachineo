package ha.chi.neo.ui.model;

import java.util.List;
import java.util.Objects;

/**
 * 纯 JVM 流式揭示列表对齐、屏障分级与合并/拆分前缀连续性辅助（零 Android 依赖）：
 * - 定位结构变化、前置块插入/删除偏移锚点（防历史块重打与活块回退）；
 * - 双向兼容 ui-blocks.js mergeProse / safeSplit / finalizeTextSegment 合并与重拆分的跨块已显字数继承；
 * - 区分正文排版块（分割线/表格/公式/图片）与紧急生命周期屏障（工具卡/权限卡/页脚），消除跨段骤快骤慢。
 */
final class StreamRevealAlign {
    private static final int CONTENT_FLOW_VIRTUAL_CHARS = 20;

    record ShiftTarget(int recIdx, int matched) {}

    private StreamRevealAlign() {}

    static int firstStructuralDiverge(List<UiBlock> a, List<UiBlock> b, int limit) {
        for (int i = 0; i < limit; i++) if (!StreamRevealText.sameStructure(a.get(i), b.get(i))) return i;
        return limit;
    }

    static boolean sameContentPrefix(List<UiBlock> a, List<UiBlock> b, int count) {
        for (int i = 0; i < count; i++) {
            if (a.get(i) != b.get(i) && !Objects.equals(a.get(i), b.get(i))) return false;
        }
        return true;
    }

    /** 属于同轮助手正文排版流的非逐字块（不应触发 4 倍速紧急排空阶跃）。 */
    static boolean isContentFlowBlock(UiBlock b) {
        return b != null && "assistant".equals(b.role()) && b.msgId().startsWith("live:")
            && (b instanceof DividerBlock || b instanceof TableBlock || b instanceof MathBlock || b instanceof ImageBlock);
    }

    static boolean hasBarrierAhead(List<UiBlock> list, int fromIdx) {
        for (int i = fromIdx + 1, n = list.size(); i < n; i++) if (!StreamRevealText.isPaceable(list.get(i))) return true;
        return false;
    }

    /** 仅当后续存在工具卡、权限卡、消息页脚或跨轮块等真正紧急屏障时才触发提速排空。 */
    static boolean hasUrgentBarrierAhead(List<UiBlock> list, int fromIdx) {
        for (int i = fromIdx + 1, n = list.size(); i < n; i++) {
            UiBlock b = list.get(i);
            if (!StreamRevealText.isPaceable(b) && !isContentFlowBlock(b)) return true;
        }
        return false;
    }

    /** 当前连续可步进段剩余字数（遇到任意非可步进块即停，用于单步跨屏障截断护栏）。 */
    static int countPaceableRemaining(List<UiBlock> list, int frontierIdx, int revealedChars) {
        int total = 0;
        for (int i = frontierIdx, n = list.size(); i < n; i++) {
            UiBlock b = list.get(i);
            if (!StreamRevealText.isPaceable(b)) break;
            int len = StreamRevealText.textLength(b);
            total += (i == frontierIdx) ? Math.max(0, len - revealedChars) : len;
        }
        return total;
    }

    /** 穿透正文排版块统计本轮全部排队待显字数，供速率平滑器维持跨分割线/表格的恒定巡航流速。 */
    static int countAllQueuedPaceable(List<UiBlock> list, int frontierIdx, int revealedChars) {
        int total = 0;
        for (int i = frontierIdx, n = list.size(); i < n; i++) {
            UiBlock b = list.get(i);
            if (StreamRevealText.isPaceable(b)) {
                int len = StreamRevealText.textLength(b);
                int rem = (i == frontierIdx) ? Math.max(0, len - revealedChars) : len;
                total += rem > StreamRevealPlan.MAX_SMOOTH_BACKLOG ? StreamRevealPlan.CLAMP_TAIL_CHARS : rem;
            } else if (i > frontierIdx && isContentFlowBlock(b)) {
                total += CONTENT_FLOW_VIRTUAL_CHARS;
            } else if (!isContentFlowBlock(b)) {
                break;
            }
        }
        return total;
    }

    static int findSameStructureIndex(List<UiBlock> list, UiBlock target) {
        if (list == null || list.isEmpty() || target == null) return -1;
        String id = target.blockId();
        for (int i = list.size() - 1; i >= 0; i--) {
            UiBlock b = list.get(i);
            if (b != null && id.equals(b.blockId()) && StreamRevealText.sameStructure(b, target)) return i;
        }
        return -1;
    }

    static boolean isAlreadyShownInPrev(List<UiBlock> prev, int prevFrontierIdx, int prevRevealed, UiBlock target) {
        if (prev == null || prev.isEmpty() || target == null) return false;
        String id = target.blockId();
        int len = StreamRevealText.textLength(target);
        int end = Math.min(prevFrontierIdx, prev.size() - 1);
        for (int i = end; i >= 0; i--) {
            UiBlock p = prev.get(i);
            if (id.equals(p.blockId())) {
                if (!StreamRevealText.sameStructure(p, target)) return false;
                int shown = (i == prevFrontierIdx) ? Math.min(prevRevealed, StreamRevealText.textLength(p)) : StreamRevealText.textLength(p);
                return shown >= len;
            }
        }
        return false;
    }

    static boolean hasNewLiveAssistantText(List<UiBlock> prev, List<UiBlock> next) {
        if (next.isEmpty()) return false;
        int diffIdx = firstStructuralDiverge(prev, next, Math.min(prev.size(), next.size()));
        if (diffIdx == prev.size() && next.size() >= prev.size()) {
            if (!prev.isEmpty()) {
                UiBlock pl = prev.get(prev.size() - 1), nl = next.get(prev.size() - 1);
                if (StreamRevealText.sameStructure(pl, nl) && StreamRevealText.isPaceable(nl) && nl.msgId().startsWith("live:")
                        && StreamRevealText.textLength(nl) > StreamRevealText.textLength(pl)) return true;
            }
            for (int i = prev.size(), n = next.size(); i < n; i++) {
                UiBlock b = next.get(i);
                if (StreamRevealText.isPaceable(b) && b.msgId().startsWith("live:") && StreamRevealText.textLength(b) > 0) return true;
            }
            return false;
        }
        int lastPrev = Math.max(0, prev.size() - 1);
        int lastRev = prev.isEmpty() ? 0 : StreamRevealText.textLength(prev.get(lastPrev));
        int recIdx = resolveReconcileIndex(prev, next, diffIdx, lastPrev);
        if (recIdx < 0 || recIdx >= next.size()) return false;
        for (int i = recIdx, n = next.size(); i < n; i++) {
            UiBlock b = next.get(i);
            if (!StreamRevealText.isPaceable(b) || !b.msgId().startsWith("live:") || StreamRevealText.textLength(b) == 0) continue;
            if (isAlreadyShownInPrev(prev, lastPrev, lastRev, b)) continue;
            if (StreamRevealText.isMergeableProse(b)) {
                ShiftTarget pst = resolveProseSpanTarget(prev, next, i, lastPrev, lastRev);
                if (StreamRevealText.textLength(next.get(pst.recIdx())) > pst.matched()) return true;
                i = pst.recIdx();
                continue;
            }
            if (StreamRevealText.textLength(b) > computeMatchedPrefix(prev, b, i, lastPrev, lastRev)) return true;
        }
        return false;
    }

    static String concatRevealedProse(List<UiBlock> blocks, int start, int endIdx, int tailRevealed, String msgId) {
        if (blocks == null || start < 0 || start >= blocks.size() || start > endIdx) return "";
        int last = Math.min(endIdx, blocks.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i <= last; i++) {
            UiBlock b = blocks.get(i);
            if (!StreamRevealText.isMergeableProse(b) || !Objects.equals(msgId, b.msgId())) break;
            String txt = StreamRevealText.textOf(b);
            if (i == endIdx && tailRevealed < txt.length()) txt = txt.substring(0, Math.max(0, tailRevealed));
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(txt);
        }
        return sb.toString();
    }

    static int resolveReconcileIndex(List<UiBlock> prev, List<UiBlock> next, int diffIdx, int prevFrontierIdx) {
        int recIdx = Math.min(diffIdx, Math.min(prevFrontierIdx, next.size() - 1));
        if (recIdx > 0 && recIdx - 1 < prev.size() && recIdx - 1 < next.size()) {
            UiBlock pPrev = prev.get(recIdx - 1), nPrev = next.get(recIdx - 1);
            String fMsgId = prevFrontierIdx < prev.size() ? prev.get(prevFrontierIdx).msgId() : "";
            if (StreamRevealText.isMergeableProse(pPrev) && StreamRevealText.isMergeableProse(nPrev)
                    && Objects.equals(pPrev.msgId(), fMsgId)
                    && StreamRevealText.textLength(nPrev) > StreamRevealText.textLength(pPrev)) {
                return recIdx - 1;
            }
        }
        return recIdx;
    }

    private static String stripProseSuffix(String id) {
        return (id != null && id.endsWith(":prose")) ? id.substring(0, id.length() - 6) : id;
    }

    private static int findAnchorInPrev(List<UiBlock> prev, UiBlock nextBlock, int fallbackIdx, int prevFrontierIdx, boolean allowProseBase) {
        if (prev == null || prev.isEmpty() || nextBlock == null) return fallbackIdx;
        String id = nextBlock.blockId();
        String baseId = allowProseBase ? stripProseSuffix(id) : null;
        int end = Math.min(prevFrontierIdx, prev.size() - 1);
        for (int i = end; i >= 0; i--) {
            String pid = prev.get(i).blockId();
            if (Objects.equals(id, pid) || (baseId != null && Objects.equals(baseId, stripProseSuffix(pid)))) return i;
        }
        return fallbackIdx;
    }

    static int computeMatchedPrefix(List<UiBlock> prev, UiBlock nextAtRec, int recIdx, int prevFrontierIdx, int prevRevealed) {
        String alreadyShown;
        if (!StreamRevealText.isMergeableProse(nextAtRec)) {
            int pIdx = findAnchorInPrev(prev, nextAtRec, recIdx, prevFrontierIdx, false);
            if (pIdx >= 0 && pIdx < prev.size() && Objects.equals(prev.get(pIdx).blockId(), nextAtRec.blockId())) {
                String pTxt = StreamRevealText.textOf(prev.get(pIdx));
                int keep = (pIdx == prevFrontierIdx) ? Math.min(prevRevealed, pTxt.length()) : pTxt.length();
                alreadyShown = pTxt.substring(0, Math.max(0, keep));
            } else {
                alreadyShown = "";
            }
        } else {
            int pStart = findAnchorInPrev(prev, nextAtRec, recIdx, prevFrontierIdx, true);
            alreadyShown = concatRevealedProse(prev, pStart, prevFrontierIdx, prevRevealed, nextAtRec.msgId());
        }
        String nextText = StreamRevealText.textOf(nextAtRec);
        int matched = StreamRevealText.commonPrefixLen(alreadyShown, nextText);
        if (matched > 0 && matched == alreadyShown.length() && matched + 2 <= nextText.length()
                && nextText.charAt(matched) == '\n' && nextText.charAt(matched + 1) == '\n') {
            matched += 2;
        }
        return Math.min(matched, nextText.length());
    }

    /** 跨合并/重拆分段落链精确推进已展示前缀（消除 MsgProse -> Paragraph+Paragraph 拆分时的尾段回退重打）。 */
    static ShiftTarget resolveProseSpanTarget(
        List<UiBlock> prev, List<UiBlock> next, int startIdx, int prevFrontierIdx, int prevRevealed
    ) {
        UiBlock first = next.get(startIdx);
        int pStart = findAnchorInPrev(prev, first, startIdx, prevFrontierIdx, true);
        String alreadyShown = concatRevealedProse(prev, pStart, prevFrontierIdx, prevRevealed, first.msgId());
        int off = 0, curIdx = startIdx;
        while (curIdx < next.size()) {
            String curText = StreamRevealText.textOf(next.get(curIdx));
            String remShown = off < alreadyShown.length() ? alreadyShown.substring(off) : "";
            int m = StreamRevealText.commonPrefixLen(remShown, curText);
            if (m < curText.length()) {
                if (m > 0 && m == remShown.length() && m + 2 <= curText.length()
                        && curText.charAt(m) == '\n' && curText.charAt(m + 1) == '\n') {
                    m += 2;
                }
                return new ShiftTarget(curIdx, Math.min(m, curText.length()));
            }
            off += curText.length();
            if (off + 2 <= alreadyShown.length() && alreadyShown.charAt(off) == '\n' && alreadyShown.charAt(off + 1) == '\n') {
                off += 2;
            }
            if (off < alreadyShown.length() && curIdx + 1 < next.size()
                    && StreamRevealText.isMergeableProse(next.get(curIdx + 1))
                    && StreamRevealText.textLength(next.get(curIdx + 1)) > 0
                    && Objects.equals(first.msgId(), next.get(curIdx + 1).msgId())) {
                curIdx++;
            } else {
                return new ShiftTarget(curIdx, curText.length());
            }
        }
        return new ShiftTarget(startIdx, 0);
    }

    static ShiftTarget resolveShiftTarget(
        List<UiBlock> prev, List<UiBlock> next, int diffIdx, int prevFrontierIdx, int prevRevealed
    ) {
        String prevMsgId = (prevFrontierIdx >= 0 && prevFrontierIdx < prev.size())
            ? prev.get(prevFrontierIdx).msgId() : "";
        int shiftedIdx = (prevFrontierIdx >= 0 && prevFrontierIdx < prev.size())
            ? findSameStructureIndex(next, prev.get(prevFrontierIdx)) : -1;
        if (shiftedIdx >= 0) {
            UiBlock shifted = next.get(shiftedIdx);
            if (StreamRevealText.isPaceable(shifted)) {
                String txt = StreamRevealText.textOf(shifted);
                int matched = prevRevealed > 0 ? StreamRevealText.safeCutIndex(txt, Math.min(prevRevealed, txt.length())) : 0;
                return new ShiftTarget(shiftedIdx, matched);
            }
            int recIdx = advanceToNextPaceable(prev, next, shiftedIdx + 1, prevFrontierIdx, prevRevealed, prevMsgId);
            return recIdx < 0 ? null : new ShiftTarget(recIdx, 0);
        }
        int start = resolveReconcileIndex(prev, next, diffIdx, prevFrontierIdx);
        if (start < 0) return null;
        int recIdx = advanceToNextPaceable(prev, next, start, prevFrontierIdx, prevRevealed, prevMsgId);
        if (recIdx < 0) return null;
        UiBlock recBlock = next.get(recIdx);
        if (StreamRevealText.isMergeableProse(recBlock)) {
            return resolveProseSpanTarget(prev, next, recIdx, prevFrontierIdx, prevRevealed);
        }
        return new ShiftTarget(recIdx, computeMatchedPrefix(prev, recBlock, recIdx, prevFrontierIdx, prevRevealed));
    }

    private static int advanceToNextPaceable(
        List<UiBlock> prev, List<UiBlock> next, int start, int prevFrontierIdx, int prevRevealed, String prevMsgId
    ) {
        int i = start;
        while (i < next.size()) {
            UiBlock b = next.get(i);
            boolean nonLiveForeign = !b.msgId().startsWith("live:") && !Objects.equals(prevMsgId, b.msgId());
            if (!StreamRevealText.isPaceable(b) || StreamRevealText.textLength(b) == 0
                    || nonLiveForeign || isAlreadyShownInPrev(prev, prevFrontierIdx, prevRevealed, b)) {
                i++;
            } else {
                return i;
            }
        }
        return -1;
    }
}
