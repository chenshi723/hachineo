package ha.chi.neo;

import ha.chi.neo.ui.chat.core.PrependAwareUpdateCallback;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.widgets.CodeEdgeMetricsCache;
import ha.chi.neo.ui.widgets.ToolGroupHeadHelper;

import java.util.List;

/**
 * 波次 2 零视觉改动性能优化回归单测：
 * - W2-02: CodeEdgeMetricsCache 扁平测宽表命中、度量切换失效与取整契约
 * - W2-03a: PrependAwareUpdateCallback.consumeBatchSnapshot 保留单次纯插入边界（不再先 reset 失效）
 * - W2-04c: ToolGroupHeadHelper.formatGroupSummary 延迟分配分支结果完全等价
 */
public final class ReviewWave2PerfRegressionTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void testCodeEdgeMetricsTable() {
        CodeEdgeMetricsCache.CharAdvanceTable table = new CodeEdgeMetricsCache.CharAdvanceTable();
        check(table.get(101, 'a') < 0f, "cold table returns miss");
        table.put(101, 'a', 14.5f);
        table.put(101, '/', 11.25f);
        check(Float.compare(table.get(101, 'a'), 14.5f) == 0, "same signature hits cached width");
        check(Float.compare(table.get(101, '/'), 11.25f) == 0, "distinct char hits independently");
        check(table.get(101, 'z') < 0f, "absent char misses");
        // 换字号/字体后度量签名变化，旧缓存自动失效
        check(table.get(202, 'a') < 0f, "changed metric signature must miss");
        table.put(202, 'a', 18.0f);
        check(Float.compare(table.get(202, 'a'), 18.0f) == 0, "new signature stores cleanly");
        check(table.get(101, 'a') < 0f, "old signature invalidated after reset");

        // 取整顺序与原 Math.max(0, Math.round(leadPx + w + trailPx)) 逐位一致
        check(CodeEdgeMetricsCache.computePaddedWidth(5.4f, 10.2f, 5.4f) == Math.round(5.4f + 10.2f + 5.4f),
            "rounding order matches legacy formula");
        check(CodeEdgeMetricsCache.computePaddedWidth(-20f, 5f, 0f) == 0, "negative width clamped to 0");
    }

    private static void testPrependSnapshotPreservesSinglePureInsert() {
        PrependAwareUpdateCallback cb = new PrependAwareUpdateCallback(null, () -> 0);
        // 1) 纯前插：在 0 位置插入 20 项
        cb.onInserted(0, 20);
        PrependAwareUpdateCallback.BatchSnapshot snap = cb.consumeBatchSnapshot();
        check(snap.pureTopPrepend(), "pure prepend at pos 0 detected");
        check(snap.singlePureInsert(), "singlePureInsert MUST stay true in snapshot");
        check(snap.insertPos() == 0 && snap.insertCount() == 20, "insertPos=0 insertCount=20 preserved");
        // consume 后已复位，下一批互不污染
        check(!cb.isSinglePureInsert() && cb.lastInsertCount() == 0, "callback reset after consumeBatchSnapshot");

        // 2) 纯尾部追加：在 42 位置插入 1 项
        cb.onInserted(42, 1);
        PrependAwareUpdateCallback.BatchSnapshot tail = cb.consumeBatchSnapshot();
        check(!tail.pureTopPrepend(), "tail append is not top prepend");
        check(tail.singlePureInsert(), "tail append hits O(1) singlePureInsert fast path");
        check(tail.insertPos() == 42 && tail.insertCount() == 1, "tail insertPos=42 insertCount=1 preserved");

        // 3) 混合删除+插入：不得走 singlePureInsert
        cb.onInserted(0, 5);
        cb.onRemoved(10, 2);
        PrependAwareUpdateCallback.BatchSnapshot mixed = cb.consumeBatchSnapshot();
        check(!mixed.singlePureInsert(), "insert+remove is not singlePureInsert");
    }

    private static void testToolGroupSummaryEquivalence() {
        ToolEntry r1 = new ToolEntry("t1", "tool", "read_file", "/ws/a.java", "", "", "done");
        ToolEntry r2 = new ToolEntry("t2", "tool", "read_file", "/ws/b.java", "", "", "done");
        ToolEntry run3 = new ToolEntry("t3", "tool", "run_command", "npm test", "", "", "running");
        ToolGroupBlock doneGroup = new ToolGroupBlock("g1", "m1", "assistant", "", "", "done", false, List.of(r1, r2));
        ToolGroupBlock activeGroup = new ToolGroupBlock("g2", "m2", "assistant", "", "", "running", false, List.of(r1, r2, run3));

        String collapsedDone = ToolGroupHeadHelper.formatGroupSummary(doneGroup, false, "/ws");
        String expandedDone = ToolGroupHeadHelper.formatGroupSummary(doneGroup, true, "/ws");
        check(!collapsedDone.isEmpty() && collapsedDone.equals(expandedDone),
            "completed >=2 group uses category summary both collapsed and expanded");

        String collapsedActive = ToolGroupHeadHelper.formatGroupSummary(activeGroup, false, "/ws");
        check(collapsedActive.contains("npm test"), "active collapsed group shows running step without wasting summary list");
        String expandedActive = ToolGroupHeadHelper.formatGroupSummary(activeGroup, true, "/ws");
        check(!expandedActive.contains("npm test") && !expandedActive.isEmpty(), "expanded active group shows category summary");
    }

    public static void main(String[] args) {
        testCodeEdgeMetricsTable();
        testPrependSnapshotPreservesSinglePureInsert();
        testToolGroupSummaryEquivalence();
        System.out.println("PASS ReviewWave2PerfRegressionTest (" + checks + " checks)");
    }
}
