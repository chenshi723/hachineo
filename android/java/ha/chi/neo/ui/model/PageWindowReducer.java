package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 纯 JVM 页窗口滑窗裁剪器（从 BlockReducer 拆分，严禁引入 android.* / org.json.*）。
 * 保持 BlockReducer.PageSlice 与 BlockReducer.PagedWindow 公共类型不变。
 */
public final class PageWindowReducer {
    private PageWindowReducer() {}

    /** 按页边界从底部裁剪至最多 maxPages 页（向上翻看旧页时控制窗口上限）。 */
    public static BlockReducer.PagedWindow trimPagesFromBottom(
        List<UiBlock> blocks, List<BlockReducer.PageSlice> pages, String oldestCursor, boolean hasMoreOlder, int maxPages
    ) {
        int cap = Math.max(1, maxPages);
        List<UiBlock> safeBlocks = blocks == null ? List.of() : blocks;
        if (pages == null || pages.size() <= cap) {
            return new BlockReducer.PagedWindow(safeBlocks, pages == null ? List.of() : pages, oldestCursor, hasMoreOlder, 0);
        }
        List<BlockReducer.PageSlice> keptPages = new ArrayList<>(pages.subList(0, cap));
        long keepBlocksLong = 0L;
        for (BlockReducer.PageSlice p : keptPages) keepBlocksLong += Math.max(0, p.blockCount());
        int keepBlocks = (int) Math.min(keepBlocksLong, (long) safeBlocks.size());
        int dropped = Math.max(0, safeBlocks.size() - keepBlocks);
        List<UiBlock> keptBlocks = new ArrayList<>(safeBlocks.subList(0, keepBlocks));
        return new BlockReducer.PagedWindow(
            Collections.unmodifiableList(keptBlocks), Collections.unmodifiableList(keptPages), oldestCursor, hasMoreOlder, dropped);
    }

    /** 按页边界从顶部裁剪至最多 maxPages 页（向最新方向扩展窗口时的对称裁剪辅助）。 */
    public static BlockReducer.PagedWindow trimPagesFromTop(
        List<UiBlock> blocks, List<BlockReducer.PageSlice> pages, String oldestCursor, boolean hasMoreOlder, int maxPages
    ) {
        int cap = Math.max(1, maxPages);
        List<UiBlock> safeBlocks = blocks == null ? List.of() : blocks;
        if (pages == null || pages.size() <= cap) {
            return new BlockReducer.PagedWindow(safeBlocks, pages == null ? List.of() : pages, oldestCursor, hasMoreOlder, 0);
        }
        int dropPages = pages.size() - cap;
        long dropBlocksLong = 0L;
        for (int i = 0; i < dropPages; i++) dropBlocksLong += Math.max(0, pages.get(i).blockCount());
        int dropBlocks = (int) Math.min(dropBlocksLong, (long) safeBlocks.size());
        List<BlockReducer.PageSlice> keptPages = new ArrayList<>(pages.subList(dropPages, pages.size()));
        List<UiBlock> keptBlocks = new ArrayList<>(safeBlocks.subList(dropBlocks, safeBlocks.size()));
        String nextCursor = keptPages.isEmpty() ? oldestCursor : keptPages.get(0).pageCursor();
        return new BlockReducer.PagedWindow(
            Collections.unmodifiableList(keptBlocks), Collections.unmodifiableList(keptPages), nextCursor, hasMoreOlder || dropBlocks > 0, 0);
    }

    /** N01：在多页上滑态且未丢弃底部页面时，保留历史旧页并就地合并刷新后的尾页与 toolResults。 */
    public static ChatState refreshTailPage(ChatState s, NativeSessionPage page) {
        boolean streaming = !page.liveRunId().isEmpty();
        String nextSid = page.id().isEmpty() ? s.sessionId() : page.id();
        String nextTitle = page.title().isEmpty() ? s.title() : page.title();
        String nextCwd = page.cwd().isEmpty() ? s.cwd() : page.cwd();
        int nextEpoch = Math.max(s.schemaEpoch(), page.schemaEpoch());
        ContextUsageState nextCtx = mergePageContext(s, page, streaming);
        long nextDur = page.lastRunDurationMs() > 0L ? page.lastRunDurationMs() : s.lastRunDurationMs();
        int nextOut = page.lastRunOutputTokens() > 0 ? page.lastRunOutputTokens() : s.lastRunOutputTokens();

        List<UiBlock> nonLive = filterNonLive(s.blocks());
        java.util.LinkedHashMap<String, ToolResultPatch> combined = new java.util.LinkedHashMap<>(s.toolResults());
        combined.putAll(page.toolResults());
        java.util.HashSet<String> tailIds = new java.util.HashSet<>(page.blocks().size() * 2);
        for (UiBlock b : page.blocks()) tailIds.add(b.blockId());
        int cut = nonLive.size();
        for (int i = 0; i < nonLive.size(); i++) {
            if (tailIds.contains(nonLive.get(i).blockId())) { cut = i; break; }
        }
        if (s.pages().size() > 1 && cut == nonLive.size()) {
            String lastCur = s.pages().get(s.pages().size() - 1).pageCursor();
            if (lastCur.equals(page.cursor())) {
                long prefixCountLong = 0L;
                for (int i = 0; i < s.pages().size() - 1; i++) prefixCountLong += Math.max(0, s.pages().get(i).blockCount());
                cut = (int) Math.min((long) nonLive.size(), prefixCountLong);
            } else {
                List<UiBlock> corrExisting = Collections.unmodifiableList(BlockReducer.correlateList(nonLive, combined));
                java.util.Map<String, ToolResultPatch> prunedTr = BlockReducer.pruneToolResults(
                    nonLive, corrExisting, combined, BlockReducer.MAX_UNMATCHED_TOOL_RESULTS);
                List<BlockReducer.PageSlice> gapPages = new ArrayList<>(s.pages().size());
                int remaining = fillPrefixSlices(s.pages(), corrExisting.size(), gapPages);
                if (remaining > 0) gapPages.add(new BlockReducer.PageSlice(lastCur, remaining));
                List<BlockReducer.PageSlice> finalGapPages = Collections.unmodifiableList(gapPages);
                boolean changed = !corrExisting.equals(s.blocks()) || !prunedTr.equals(s.toolResults())
                    || !finalGapPages.equals(s.pages());
                long nextBlocksSeq = changed ? (s.blocksSeq() + 1L) : s.blocksSeq();
                int nextDropped = Math.max(1, s.droppedFromBottom() + 1);
                String gapNextCur = !s.nextCursor().isEmpty() ? s.nextCursor() : (!lastCur.isEmpty() ? lastCur : page.cursor());
                boolean gapMoreNewer = s.hasMoreNewer() || !gapNextCur.isEmpty();
                return new ChatState(
                    s.viewGen(), nextSid, nextTitle, nextCwd, nextEpoch, corrExisting, finalGapPages, prunedTr,
                    s.oldestCursor(), s.hasMoreOlder(), false, s.loadingOlder(), false, s.sseConnected(), "",
                    s.expandedToolIds(), nextBlocksSeq, s.prependSeq(), nextDropped, nextCtx, nextDur, nextOut, gapNextCur, gapMoreNewer);
            }
        }
        List<UiBlock> merged = new ArrayList<>(cut + page.blocks().size());
        for (int i = 0; i < cut; i++) merged.add(nonLive.get(i));
        merged.addAll(page.blocks());
        List<UiBlock> correlated = Collections.unmodifiableList(BlockReducer.correlateList(merged, combined));

        List<BlockReducer.PageSlice> nextPages = new ArrayList<>(s.pages().size() + 1);
        if (s.pages().size() <= 1) {
            if (cut > 0) nextPages.add(new BlockReducer.PageSlice(s.oldestCursor(), cut));
            if (!page.blocks().isEmpty()) nextPages.add(new BlockReducer.PageSlice(page.cursor(), page.blocks().size()));
        } else {
            int remaining = fillPrefixSlices(s.pages(), cut, nextPages);
            if (remaining > 0) nextPages.add(new BlockReducer.PageSlice(s.pages().get(s.pages().size() - 1).pageCursor(), remaining));
            if (!page.blocks().isEmpty()) nextPages.add(new BlockReducer.PageSlice(page.cursor(), page.blocks().size()));
        }

        String nextOldest = cut == 0 ? page.cursor() : s.oldestCursor();
        boolean nextMoreOlder = cut == 0 ? page.hasMore() : s.hasMoreOlder();
        BlockReducer.PagedWindow trimmed = nextPages.size() > ChatState.UI_MAX_CACHED_PAGES
            ? trimPagesFromTop(correlated, nextPages, nextOldest, nextMoreOlder, ChatState.UI_MAX_CACHED_PAGES)
            : new BlockReducer.PagedWindow(correlated, Collections.unmodifiableList(nextPages), nextOldest, nextMoreOlder, 0);
        java.util.Map<String, ToolResultPatch> prunedTr = BlockReducer.pruneToolResults(
            correlated, trimmed.blocks(), combined, BlockReducer.MAX_UNMATCHED_TOOL_RESULTS);
        boolean changed = !trimmed.blocks().equals(s.blocks()) || !prunedTr.equals(s.toolResults())
            || !trimmed.pages().equals(s.pages());
        long nextBlocksSeq = changed ? (s.blocksSeq() + 1L) : s.blocksSeq();
        return new ChatState(
            s.viewGen(), nextSid, nextTitle, nextCwd, nextEpoch, trimmed.blocks(), trimmed.pages(), prunedTr,
            trimmed.oldestCursor(), trimmed.hasMoreOlder(), false, s.loadingOlder(), streaming, s.sseConnected(), "",
            s.expandedToolIds(), nextBlocksSeq, s.prependSeq(), s.droppedFromBottom(), nextCtx, nextDur, nextOut,
            s.nextCursor(), s.hasMoreNewer());
    }

    /** #18：按 ?after= 顺序向最新方向续读一页（去重合并并在超限时从顶部裁剪，不增加 prependSeq）。 */
    public static ChatState appendNewerPage(ChatState s, NativeSessionPage newer) {
        // 仅在持久化（非 live:*）块之上拼接新页，避免 persisted 块落在 live:* 之后并破坏页计数守恒（PBT-P1-4）
        List<UiBlock> nonLive = filterNonLive(s.blocks());
        java.util.HashSet<String> seen = new java.util.HashSet<>(nonLive.size() * 2);
        for (UiBlock b : nonLive) seen.add(b.blockId());
        int newerNonLiveCount = 0;
        boolean hasOverlap = false;
        for (UiBlock b : newer.blocks()) {
            if (b.msgId().startsWith("live:") || b.blockId().startsWith("live:")) continue;
            newerNonLiveCount++;
            if (seen.contains(b.blockId())) hasOverlap = true;
        }
        boolean needGuard = s.droppedFromBottom() > 0 || (s.nextCursor() != null && !s.nextCursor().isEmpty());
        String lastSliceCursor = s.pages().isEmpty() ? s.oldestCursor() : s.pages().get(s.pages().size() - 1).pageCursor();
        if (needGuard && !cursorsContiguous(
            s.nextCursor(), newer.cursor(), newer.nextCursor(), newer.hasMoreNewer(),
            s.droppedFromBottom() > 0, newerNonLiveCount, hasOverlap, lastSliceCursor
        )) return s;
        java.util.LinkedHashMap<String, ToolResultPatch> combined = new java.util.LinkedHashMap<>(s.toolResults());
        combined.putAll(newer.toolResults());
        List<UiBlock> merged = new ArrayList<>(nonLive.size() + newer.blocks().size());
        merged.addAll(nonLive);
        List<UiBlock> newerLive = null;
        int added = 0;
        int skippedPrefix = 0;
        boolean countingPrefix = true;
        for (UiBlock b : newer.blocks()) {
            boolean isLive = b.msgId().startsWith("live:") || b.blockId().startsWith("live:");
            if (isLive) {
                if (!newer.hasMoreNewer() && seen.add(b.blockId())) {
                    if (newerLive == null) newerLive = new ArrayList<>();
                    newerLive.add(b);
                }
                continue;
            }
            if (seen.add(b.blockId())) {
                countingPrefix = false;
                merged.add(b);
                added++;
            } else if (countingPrefix) {
                skippedPrefix++;
            }
        }
        List<UiBlock> correlated = Collections.unmodifiableList(BlockReducer.correlateList(merged, combined));
        List<BlockReducer.PageSlice> nextPages = new ArrayList<>(s.pages().size() + 1);
        for (BlockReducer.PageSlice ps : s.pages()) {
            if (ps.blockCount() > 0) nextPages.add(ps);
        }
        if (added > 0) {
            String sliceCursor = resolveAppendedSliceCursor(s.nextCursor(), newer.cursor(), skippedPrefix);
            nextPages.add(new BlockReducer.PageSlice(sliceCursor, added));
        }

        BlockReducer.PagedWindow trimmed = trimPagesFromTop(correlated, nextPages, s.oldestCursor(), s.hasMoreOlder(), ChatState.UI_MAX_CACHED_PAGES);
        List<UiBlock> finalBlocks = trimmed.blocks();
        if (newerLive != null && !newerLive.isEmpty()) {
            List<UiBlock> withLive = new ArrayList<>(finalBlocks.size() + newerLive.size());
            withLive.addAll(finalBlocks);
            withLive.addAll(BlockReducer.correlateList(newerLive, combined));
            finalBlocks = Collections.unmodifiableList(withLive);
        }
        java.util.Map<String, ToolResultPatch> prunedTr = BlockReducer.pruneToolResults(correlated, finalBlocks, combined, BlockReducer.MAX_UNMATCHED_TOOL_RESULTS);
        boolean moreNewer = newer.hasMoreNewer();
        String nextCur = moreNewer ? newer.nextCursor() : "";
        int nextDropped = !moreNewer ? 0 : Math.max(0, s.droppedFromBottom() - added);
        boolean streaming = !newer.liveRunId().isEmpty() && !moreNewer && nextDropped == 0;
        ContextUsageState nextCtx = moreNewer ? s.contextUsage() : mergePageContext(s, newer, streaming);
        long nextSeq = !finalBlocks.equals(s.blocks()) || !trimmed.pages().equals(s.pages()) || !prunedTr.equals(s.toolResults())
            ? (s.blocksSeq() + 1L) : s.blocksSeq();
        return new ChatState(
            s.viewGen(), s.sessionId(), s.title(), s.cwd(), Math.max(s.schemaEpoch(), newer.schemaEpoch()),
            finalBlocks, trimmed.pages(), prunedTr,
            trimmed.oldestCursor(), trimmed.hasMoreOlder(), false, false, streaming, s.sseConnected(), "",
            s.expandedToolIds(), nextSeq, s.prependSeq(), nextDropped, nextCtx,
            newer.lastRunDurationMs() > 0L ? newer.lastRunDurationMs() : s.lastRunDurationMs(),
            newer.lastRunOutputTokens() > 0 ? newer.lastRunOutputTokens() : s.lastRunOutputTokens(),
            nextCur, moreNewer
        );
    }

    static ContextUsageState mergePageContext(ChatState s, NativeSessionPage page, boolean streaming) {
        boolean allowClear = (page.contextCleared() || page.contextUnknown()) && !(s.liveStreaming() && s.sseConnected());
        ContextUsageState next = s.contextUsage().withPageTokens(page.contextTokens(), allowClear, page.contextEstimated(), allowClear);
        return (!streaming && next.compacting()) ? next.withCompacting(false) : next;
    }

    private static List<UiBlock> filterNonLive(List<UiBlock> blocks) {
        List<UiBlock> out = new ArrayList<>(blocks.size());
        for (UiBlock b : blocks) {
            if (!b.msgId().startsWith("live:") && !b.blockId().startsWith("live:")) out.add(b);
        }
        return out;
    }

    private static int fillPrefixSlices(List<BlockReducer.PageSlice> pages, int budget, List<BlockReducer.PageSlice> out) {
        int remaining = budget;
        for (int i = 0; i < pages.size() - 1; i++) {
            BlockReducer.PageSlice ps = pages.get(i);
            int cnt = Math.min(remaining, Math.max(0, ps.blockCount()));
            remaining -= cnt;
            if (cnt > 0) out.add(new BlockReducer.PageSlice(ps.pageCursor(), cnt));
        }
        return remaining;
    }

    private static boolean cursorsContiguous(
        String expectedNext, String actualCursor, String newerNextCursor, boolean newerHasMore,
        boolean strictSameOffset, int newerNonLiveCount, boolean hasOverlap, String lastSliceCursor
    ) {
        if (expectedNext == null || expectedNext.isEmpty()) return false;
        if (expectedNext.equals(actualCursor)) return true;
        long[] p1 = parseCompoundCursor(expectedNext);
        long[] p2 = parseCompoundCursor(actualCursor);
        if (p1 == null || p2 == null) return false;
        long[] pLast = parseCompoundCursor(lastSliceCursor);
        boolean strictlyAfterLastSlice = pLast != null && p2[0] > pLast[0];
        if (p1[0] == p2[0]) {
            if (p2[1] > p1[1]) return false;
            return hasOverlap
                || saturatingAdd(p2[1], Math.max(0, newerNonLiveCount)) >= p1[1]
                || (!newerHasMore && (newerNonLiveCount <= 0 || (strictSameOffset && strictlyAfterLastSlice)));
        }
        if (strictSameOffset || p2[0] > p1[0]) return false;
        // 未丢弃底部页时，到达 EOF 的回退页必须与当前窗口重叠、为空页，或严格晚于末页起点，绝不把 0:0 等旧页误拼到底部（R2-H04 / R3-H03）
        if (!newerHasMore) return hasOverlap || newerNonLiveCount <= 0 || strictlyAfterLastSlice;
        long[] pEnd = parseCompoundCursor(newerNextCursor);
        return pEnd != null && (pEnd[0] > p1[0] || (pEnd[0] == p1[0] && pEnd[1] >= p1[1]));
    }

    private static String resolveAppendedSliceCursor(String expectedNext, String actualCursor, int skippedPrefix) {
        long[] p1 = parseCompoundCursor(expectedNext);
        long[] p2 = parseCompoundCursor(actualCursor);
        if (p1 != null && p2 != null && p1[0] == p2[0]) {
            long effIdx = Math.max(saturatingAdd(p2[1], Math.max(0, skippedPrefix)), p1[1]);
            return p2[0] + ":" + effIdx;
        }
        if (p2 != null && skippedPrefix > 0) {
            return p2[0] + ":" + saturatingAdd(p2[1], skippedPrefix);
        }
        return actualCursor;
    }

    private static long saturatingAdd(long a, long b) {
        return b <= 0L ? a : (a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b);
    }

    private static long[] parseCompoundCursor(String c) {
        if (c == null || c.isEmpty()) return null;
        int colon = c.indexOf(':');
        if (colon <= 0 || colon >= c.length() - 1) return null;
        long off = parseNonNegDecimal(c, 0, colon), idx = parseNonNegDecimal(c, colon + 1, c.length());
        return (off < 0L || idx < 0L) ? null : new long[] { off, idx };
    }

    private static long parseNonNegDecimal(String s, int start, int end) {
        if (start >= end) return -1L;
        long val = 0L;
        for (int i = start; i < end; i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9' || val > (Long.MAX_VALUE - 9L) / 10L) return -1L;
            val = val * 10L + (ch - '0');
        }
        return val;
    }
}
