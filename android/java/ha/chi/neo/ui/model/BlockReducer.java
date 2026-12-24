package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JVM 增量块归约器（与 gateway/gw/ui-blocks.js applyNativePatch 双向等价）：
 * - 支持 patch_blocks / update_block / reset_msg / reset_live；
 * - 强制丢弃过期 schemaEpoch 乱序补丁；
 * - 支持跨页 tool_result 关联与 8 页消息/页边界窗口裁剪。
 */
public final class BlockReducer {
    public static final int MAX_CACHED_PAGES = 8;
    public static final int MAX_UNMATCHED_TOOL_RESULTS = 512;
    static final long SPAN_NOT_FOUND = -1L;
    static final long SPAN_NON_CONTIGUOUS = Long.MIN_VALUE;

    public record Document(int schemaEpoch, List<UiBlock> blocks, Map<String, ToolResultPatch> toolResults) {
        public Document {
            schemaEpoch = Math.max(1, schemaEpoch);
            blocks = blocks == null ? List.of() : List.copyOf(blocks);
            toolResults = toolResults == null || toolResults.isEmpty()
                ? Collections.emptyMap()
                : Map.copyOf(toolResults);
        }

        public static Document empty(int epoch) {
            return new Document(epoch, List.of(), Collections.emptyMap());
        }
    }

    public record PageSlice(String pageCursor, int blockCount) {}

    public record PagedWindow(
        List<UiBlock> blocks,
        List<PageSlice> pages,
        String oldestCursor,
        boolean hasMoreOlder,
        int droppedFromBottom
    ) {}

    private BlockReducer() {}

    public static Document applyEvent(Document doc, NativeStreamEvent ev) {
        return applyEvent(doc, ev, 0);
    }

    /** 单缓冲批量归约（消除 5,000 事件雪崩下 O(N*M) 重复拷贝，与逐条 applyEvent 100% 等价）。 */
    public static Document applyBatch(Document doc, List<NativeStreamEvent> events, int droppedFromBottom) {
        return BlockReducerHelper.applyBatch(doc, events, droppedFromBottom);
    }

    public static Document applyEvent(Document doc, NativeStreamEvent ev, int droppedFromBottom) {
        if (doc == null) doc = Document.empty(1);
        if (ev == null) return doc;

        if (ev instanceof NativeStreamEvent.ResetLive rl) {
            if (rl.schemaEpoch() <= doc.schemaEpoch()) return doc;
            List<UiBlock> kept = new ArrayList<>(doc.blocks().size());
            for (UiBlock b : doc.blocks()) {
                if (!b.msgId().startsWith("live:")) kept.add(b);
            }
            return new Document(rl.schemaEpoch(), kept, doc.toolResults());
        }

        if (ev instanceof NativeStreamEvent.PatchBlocks pb) {
            if (pb.schemaEpoch() < doc.schemaEpoch()) return doc;
            if (!allBlocksMatchMsgId(pb.blocks(), pb.msgId())) return doc;
            int nextEpoch = Math.max(doc.schemaEpoch(), pb.schemaEpoch());
            List<UiBlock> curBlocks = doc.blocks();
            long span = findContiguousSpan(curBlocks, pb.msgId());
            if (span == SPAN_NON_CONTIGUOUS) return doc;
            int first = span == SPAN_NOT_FOUND ? -1 : spanFirst(span);
            int count = span == SPAN_NOT_FOUND ? 0 : spanCount(span);
            // 断层保护：底部最新页已裁剪出内存窗口时，禁止将未出现的 live:* 块直接追加到历史窗口末尾
            if (first < 0 && droppedFromBottom > 0 && pb.msgId().startsWith("live:")) {
                return doc;
            }
            List<UiBlock> list = new ArrayList<>(curBlocks.size() + pb.blocks().size());
            list.addAll(curBlocks);
            List<UiBlock> incoming = correlateList(pb.blocks(), doc.toolResults());
            if (first < 0) {
                list.addAll(incoming);
            } else if (pb.fromIndex() == 0 && pb.deleteCount() == 0
                && !incoming.isEmpty()
                && incoming.get(0).blockId().equals(list.get(first).blockId())) {
                // SSE 整轮重放与初始页 liveBlocks 重叠时的幂等去重：整段替换该 msgId
                list.subList(first, first + count).clear();
                list.addAll(first, incoming);
            } else {
                int from = Math.max(0, Math.min(count, pb.fromIndex()));
                int del = Math.max(0, Math.min(count - from, pb.deleteCount()));
                if (del > 0) list.subList(first + from, first + from + del).clear();
                list.addAll(first + from, incoming);
            }
            return new Document(nextEpoch, list, doc.toolResults());
        }

        if (ev instanceof NativeStreamEvent.UpdateBlock ub) {
            if (ub.schemaEpoch() < doc.schemaEpoch()) return doc;
            int nextEpoch = Math.max(doc.schemaEpoch(), ub.schemaEpoch());
            List<UiBlock> curBlocks = doc.blocks();
            int hitIdx = -1;
            for (int i = curBlocks.size() - 1; i >= 0; i--) {
                if (ub.blockId().equals(curBlocks.get(i).blockId())) {
                    hitIdx = i;
                    break;
                }
            }
            if (hitIdx < 0) {
                return nextEpoch == doc.schemaEpoch() ? doc : new Document(nextEpoch, curBlocks, doc.toolResults());
            }
            UiBlock cur = curBlocks.get(hitIdx);
            UiBlock patched = BlockReducerHelper.patchBlock(cur, ub.patch());
            if (patched.equals(cur) && nextEpoch == doc.schemaEpoch()) return doc;
            List<UiBlock> list = new ArrayList<>(curBlocks);
            list.set(hitIdx, patched);
            return new Document(nextEpoch, list, doc.toolResults());
        }

        if (ev instanceof NativeStreamEvent.ResetMsg rm) {
            if (rm.schemaEpoch() < doc.schemaEpoch()) return doc;
            if (!allBlocksMatchMsgId(rm.blocks(), rm.msgId())) return doc;
            int nextEpoch = Math.max(doc.schemaEpoch(), rm.schemaEpoch());
            List<UiBlock> curBlocks = doc.blocks();
            long span = findContiguousSpan(curBlocks, rm.msgId());
            if (span == SPAN_NON_CONTIGUOUS) return doc;
            int first = span == SPAN_NOT_FOUND ? -1 : spanFirst(span);
            int count = span == SPAN_NOT_FOUND ? 0 : spanCount(span);
            if (first < 0 && droppedFromBottom > 0 && rm.msgId().startsWith("live:")) {
                return doc;
            }
            List<UiBlock> list = new ArrayList<>(curBlocks.size() + rm.blocks().size());
            list.addAll(curBlocks);
            List<UiBlock> rep = correlateList(rm.blocks(), doc.toolResults());
            if (first < 0) {
                list.addAll(rep);
            } else {
                list.subList(first, first + count).clear();
                list.addAll(first, rep);
            }
            return new Document(nextEpoch, list, doc.toolResults());
        }

        if (ev instanceof NativeStreamEvent.AgEvent ag && "done".equals(ag.k())) {
            return BlockReducerHelper.applyAgDone(doc, ag, droppedFromBottom);
        }

        if (ev instanceof NativeStreamEvent.SubDoneEvent sub) {
            return BlockReducerHelper.applySubDone(doc, sub);
        }

        return doc;
    }

    /** 合并新老两页并执行跨页 tool_result 关联与 blockId 去重。 */
    public static Document prependOlderPage(Document current, NativeSessionPage older) {
        Map<String, ToolResultPatch> mergedResults = new LinkedHashMap<>(current.toolResults());
        mergedResults.putAll(older.toolResults());

        Set<String> existingIds = new HashSet<>(current.blocks().size());
        for (UiBlock b : current.blocks()) existingIds.add(b.blockId());

        List<UiBlock> combined = new ArrayList<>(older.blocks().size() + current.blocks().size());
        for (UiBlock b : older.blocks()) {
            if (existingIds.add(b.blockId())) {
                combined.add(correlateSingle(b, mergedResults));
            }
        }
        for (UiBlock b : current.blocks()) {
            combined.add(correlateSingle(b, mergedResults));
        }
        int nextEpoch = Math.max(current.schemaEpoch(), older.schemaEpoch());
        return new Document(nextEpoch, combined, mergedResults);
    }

    /** 按页边界裁剪至最多 maxPages 页（委托 PageWindowReducer 执行，保持公共签名兼容）。 */
    public static PagedWindow trimPagesFromBottom(
        List<UiBlock> blocks,
        List<PageSlice> pages,
        String oldestCursor,
        boolean hasMoreOlder,
        int maxPages
    ) {
        return PageWindowReducer.trimPagesFromBottom(blocks, pages, oldestCursor, hasMoreOlder, maxPages);
    }

    /** 查找 msgId 的连续区间；若同一 msgId 被其他消息隔断（如 A,B,A），返回 SPAN_NON_CONTIGUOUS 拒绝局部替换（B6-16）。 */
    static long findContiguousSpan(List<UiBlock> blocks, String msgId) {
        if (blocks == null || msgId == null || msgId.isEmpty()) return SPAN_NOT_FOUND;
        int first = -1, count = 0;
        boolean ended = false;
        for (int i = 0, n = blocks.size(); i < n; i++) {
            if (msgId.equals(blocks.get(i).msgId())) {
                if (ended) return SPAN_NON_CONTIGUOUS;
                if (first < 0) first = i;
                count++;
            } else if (first >= 0) {
                ended = true;
            }
        }
        return first < 0 ? SPAN_NOT_FOUND : ((((long) first) << 32) | (count & 0xffffffffL));
    }

    static int spanFirst(long span) { return (int) (span >>> 32); }
    static int spanCount(long span) { return (int) span; }

    static boolean allBlocksMatchMsgId(List<UiBlock> incoming, String targetMsgId) {
        if (incoming == null || incoming.isEmpty()) return true;
        for (UiBlock b : incoming) {
            if (b != null && !b.msgId().isEmpty() && !b.msgId().equals(targetMsgId)) return false;
        }
        return true;
    }

    /** 32 页裁剪时回收已离窗且已关联的工具结果，仅保留窗内引用项与有界未匹配跨页缓存（B6-17）。 */
    public static Map<String, ToolResultPatch> pruneToolResults(
        List<UiBlock> allMergedBlocks,
        List<UiBlock> keptBlocks,
        Map<String, ToolResultPatch> allResults,
        int maxUnmatched
    ) {
        if (allResults == null || allResults.isEmpty()) return Collections.emptyMap();
        Set<String> keptIds = collectToolIds(keptBlocks);
        Set<String> droppedIds = new HashSet<>(collectToolIds(allMergedBlocks));
        droppedIds.removeAll(keptIds);
        int cap = maxUnmatched > 0 ? maxUnmatched : MAX_UNMATCHED_TOOL_RESULTS;
        Map<String, ToolResultPatch> keptMap = new LinkedHashMap<>();
        List<Map.Entry<String, ToolResultPatch>> unmatched = new ArrayList<>();
        for (Map.Entry<String, ToolResultPatch> e : allResults.entrySet()) {
            String k = e.getKey();
            if (keptIds.contains(k)) keptMap.put(k, e.getValue());
            else if (!droppedIds.contains(k)) unmatched.add(e);
        }
        int start = Math.max(0, unmatched.size() - cap);
        for (int i = start; i < unmatched.size(); i++) {
            Map.Entry<String, ToolResultPatch> e = unmatched.get(i);
            keptMap.put(e.getKey(), e.getValue());
        }
        return keptMap.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(keptMap);
    }

    private static Set<String> collectToolIds(List<UiBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return Collections.emptySet();
        Set<String> ids = new HashSet<>();
        for (UiBlock b : blocks) collectToolIdsFromBlock(b, ids);
        return ids;
    }

    private static void collectToolIdsFromBlock(UiBlock b, Set<String> out) {
        if (b instanceof ToolGroupBlock tg) {
            for (ToolEntry e : tg.items()) {
                if (!e.id().isEmpty()) out.add(e.id());
            }
        }
    }

    static List<UiBlock> correlateList(List<UiBlock> list, Map<String, ToolResultPatch> results) {
        if (results == null || results.isEmpty() || list.isEmpty()) return list;
        List<UiBlock> out = new ArrayList<>(list.size());
        for (UiBlock b : list) out.add(correlateSingle(b, results));
        return out;
    }

    private static UiBlock correlateSingle(UiBlock b, Map<String, ToolResultPatch> results) {
        if (b instanceof ToolGroupBlock tg && results != null && !results.isEmpty()) {
            return tg.applyToolResults(results);
        }
        return b;
    }
}
