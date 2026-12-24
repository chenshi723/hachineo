package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.InlineSpan;

import java.util.ArrayList;
import java.util.List;

/**
 * ParagraphGeometryCache 纯 JVM 契约单测：
 * - 验证键隔离（宽/高/行数/字号/字距/衬线/padding/区间/链接变动均不误命中）与外部数组修改防护；
 * - 验证双预算（条目上限 + 显式字节预算，计入数组与键保留文本/Span）LRU 淘汰与 clear() 彻底归零；
 * - 验证使用端首末行钳位、左边界防负钳位、重叠裁剪与链接偏移与原公式逐像素一致；
 * - 验证 VERIFY 比对器对数量/样式/坐标/NaN 错配精确告警及三态模式校验。
 */
public final class ParagraphGeometryCacheTest {
    private static int passed = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) throw new AssertionError("FAIL: " + name);
        passed++;
    }

    private static void assertEq(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + name + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void assertNear(String name, float expected, float actual, float eps) {
        if (Float.isNaN(actual) || Math.abs(expected - actual) > eps) {
            throw new AssertionError("FAIL: " + name + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    public static void main(String[] args) {
        testKeyIsolationAndImmutability();
        testDualBudgetByteAndCountEvictionAndClear();
        testApplyEntryFirstLastLineAndScrollClamping();
        testCompareOutputsAndVerifyRecord();
        testModeValidation();
        System.out.println("PASS ParagraphGeometryCacheTest (" + passed + " assertions)");
    }

    private static void testKeyIsolationAndImmutability() {
        ParagraphGeometryCache.Store store = new ParagraphGeometryCache.Store(32, 64 * 1024, 16 * 1024);
        int[] ranges = new int[] { 2, 10 };
        List<InlineSpan> links = List.of(new InlineSpan(2, 10, "link", "/sdcard/hachineo/a.txt"));
        ParagraphGeometryCache.Key base = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", ranges, links, 900, 120, 2, 36f, 0.02f, true, 12.5f, 3.75f);
        ParagraphGeometryCache.Entry entry = new ParagraphGeometryCache.Entry(
            new float[] { 10f, 4f, 120f, 36f }, new byte[] { ParagraphGeometryCache.FLAG_FIRST_LINE }, 120f,
            new float[] { 22.5f, 34f, 107.5f, 2f });

        store.put(base.copyImmutable(4), entry);
        // 外部篡改原 ranges 数组不得污染已入库不可变键
        ranges[0] = 99;

        ParagraphGeometryCache.Key same = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", new int[] { 2, 10 }, links, 900, 120, 2, 36f, 0.02f, true, 12.5f, 3.75f);
        assertTrue("exact same key hits", store.get(same) == entry);

        // 任一维度变化均必须 miss
        ParagraphGeometryCache.Key diffW = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", new int[] { 2, 10 }, links, 880, 120, 2, 36f, 0.02f, true, 12.5f, 3.75f);
        ParagraphGeometryCache.Key diffSize = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", new int[] { 2, 10 }, links, 900, 120, 2, 38f, 0.02f, true, 12.5f, 3.75f);
        ParagraphGeometryCache.Key diffLs = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", new int[] { 2, 10 }, links, 900, 120, 2, 36f, 0f, true, 12.5f, 3.75f);
        ParagraphGeometryCache.Key diffSerif = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", new int[] { 2, 10 }, links, 900, 120, 2, 36f, 0.02f, false, 12.5f, 3.75f);
        ParagraphGeometryCache.Key diffRanges = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", new int[] { 2, 11 }, links, 900, 120, 2, 36f, 0.02f, true, 12.5f, 3.75f);
        ParagraphGeometryCache.Key diffLinks = ParagraphGeometryCache.testKey(
            "hello world /sdcard/hachineo/a.txt", new int[] { 2, 10 },
            List.of(new InlineSpan(2, 10, "link", "https://example.com")), 900, 120, 2, 36f, 0.02f, true, 12.5f, 3.75f);

        assertTrue("diff width misses", store.get(diffW) == null);
        assertTrue("diff textSize misses", store.get(diffSize) == null);
        assertTrue("diff letterSpacing misses", store.get(diffLs) == null);
        assertTrue("diff serifCtx misses", store.get(diffSerif) == null);
        assertTrue("diff codeRanges misses", store.get(diffRanges) == null);
        assertTrue("diff linkSpans misses", store.get(diffLinks) == null);
        assertTrue("mutated caller ranges misses", store.get(base) == null);
    }

    private static void testDualBudgetByteAndCountEvictionAndClear() {
        // 1. 字节预算优先触发淘汰（即使条目数远小于 maxEntries）
        ParagraphGeometryCache.Store byteBounded = new ParagraphGeometryCache.Store(100, 3000, 2000);
        String body = "a".repeat(300); // 约 600B UTF-16 + 开销 ~900B/项
        ParagraphGeometryCache.Entry e = new ParagraphGeometryCache.Entry(
            new float[] { 0f, 0f, 50f, 20f }, new byte[] { 3 }, 20f, null);
        for (int i = 0; i < 6; i++) {
            ParagraphGeometryCache.Key k = ParagraphGeometryCache.testKey(
                body + "#" + i, new int[] { 0, 5 }, List.of(), 800, 40, 1, 32f, 0f, true, 10f, 3f);
            byteBounded.put(k.copyImmutable(4), e);
        }
        ParagraphGeometryCache.StatsSnapshot st = byteBounded.snapshot(ParagraphGeometryCache.MODE_ON);
        assertTrue("bytes strictly within maxBytes", st.bytes() <= 3000);
        assertTrue("byte budget evicted entries below maxEntries", st.entries() < 6 && st.evictions() > 0);

        // 2. 单条超限直接拒收并记 bypassed
        String huge = "z".repeat(1500); // > 3000B > maxSingleBytes=2000
        ParagraphGeometryCache.Key hugeKey = ParagraphGeometryCache.testKey(
            huge, new int[] { 0, 5 }, List.of(), 800, 40, 1, 32f, 0f, true, 10f, 3f);
        byteBounded.put(hugeKey.copyImmutable(10), e);
        ParagraphGeometryCache.StatsSnapshot afterHuge = byteBounded.snapshot(ParagraphGeometryCache.MODE_ON);
        assertTrue("oversized single entry bypassed", afterHuge.bypassed() >= 1 && byteBounded.get(hugeKey) == null);

        // 3. 条目数上限独立触发 LRU 淘汰
        ParagraphGeometryCache.Store countBounded = new ParagraphGeometryCache.Store(2, 64 * 1024, 16 * 1024);
        ParagraphGeometryCache.Key k0 = ParagraphGeometryCache.testKey("p0", new int[] { 0, 2 }, List.of(), 500, 30, 1, 30f, 0f, true, 8f, 2f);
        ParagraphGeometryCache.Key k1 = ParagraphGeometryCache.testKey("p1", new int[] { 0, 2 }, List.of(), 500, 30, 1, 30f, 0f, true, 8f, 2f);
        ParagraphGeometryCache.Key k2 = ParagraphGeometryCache.testKey("p2", new int[] { 0, 2 }, List.of(), 500, 30, 1, 30f, 0f, true, 8f, 2f);
        countBounded.put(k0.copyImmutable(1), e);
        countBounded.put(k1.copyImmutable(1), e);
        assertTrue("touch k0 to make k1 eldest", countBounded.get(k0) == e);
        countBounded.put(k2.copyImmutable(1), e);
        assertTrue("k0 retained by LRU", countBounded.get(k0) == e);
        assertTrue("k1 evicted as eldest", countBounded.get(k1) == null);
        assertTrue("k2 retained", countBounded.get(k2) == e);

        // 4. clear() 彻底归零（条目与字节）
        countBounded.clear();
        ParagraphGeometryCache.StatsSnapshot cleared = countBounded.snapshot(ParagraphGeometryCache.MODE_ON);
        assertEq("cleared entries", 0, cleared.entries());
        assertEq("cleared bytes", 0L, cleared.bytes());
    }

    private static void testApplyEntryFirstLastLineAndScrollClamping() {
        // 首行 rawT=-8（超出 layout 顶部），末行 rawB=96（超出 layout 底部 80）
        ParagraphGeometryCache.Entry entry = new ParagraphGeometryCache.Entry(
            new float[] {
                2f, -8f, 90f, 34f,   // 首行胶囊
                86f, -8f, 160f, 34f, // 首行相邻重叠胶囊
                10f, 54f, 120f, 96f  // 末行胶囊
            },
            new byte[] {
                ParagraphGeometryCache.FLAG_FIRST_LINE,
                ParagraphGeometryCache.FLAG_FIRST_LINE,
                ParagraphGeometryCache.FLAG_LAST_LINE
            },
            80f,
            new float[] { 15f, 36f, 80f, 2f }
        );

        // 场景 A：padL=12, padT=10, viewHeight=95 -> 首行 t=max(-10,-8)=-8 -> padT+t=2；末行 b=min(85,96)=85 -> padT+b=95
        List<Float> pillsA = new ArrayList<>();
        List<Float> linksA = new ArrayList<>();
        ParagraphGeometryCache.applyEntryToView(entry, 12f, 10f, 95, new ParagraphGeometryCache.ViewOutputSink() {
            @Override public void appendPill(float l, float t, float r, float b) {
                pillsA.add(l); pillsA.add(t); pillsA.add(r); pillsA.add(b);
            }
            @Override public void appendLink(float x0, float y, float x1, int style) {
                linksA.add(x0); linksA.add(y); linksA.add(x1); linksA.add((float) style);
            }
        });
        float[] pa = toArray(pillsA);
        ParagraphTextView.resolvePillOverlaps(pa, pa.length, 4f);
        assertEq("scenario A pill floats", 12, pa.length);
        assertNear("A first pill top", 2f, pa[1], 1e-4f);
        assertNear("A last pill bottom clamped to viewHeight", 95f, pa[11], 1e-4f);
        assertTrue("A overlap resolved with >=4px gap", pa[4] - pa[2] >= 3.99f);
        assertNear("A link x0", 27f, linksA.get(0), 1e-4f);
        assertNear("A link y", 46f, linksA.get(1), 1e-4f);
        assertNear("A link style", 2f, linksA.get(3), 1e-4f);

        // 场景 B：滚动导致 padL=-10, padT=0, viewHeight=50 -> 首行 left 被钳位至 0，末行因 b=50<=54+1 被安全过滤且不污染 entry
        List<Float> pillsB = new ArrayList<>();
        ParagraphGeometryCache.applyEntryToView(entry, -10f, 0f, 50, new ParagraphGeometryCache.ViewOutputSink() {
            @Override public void appendPill(float l, float t, float r, float b) {
                pillsB.add(l); pillsB.add(t); pillsB.add(r); pillsB.add(b);
            }
            @Override public void appendLink(float x0, float y, float x1, int style) {}
        });
        assertEq("scenario B dropped clipped last-line pill", 8, pillsB.size());
        assertNear("B left clamped to 0", 0f, pillsB.get(0), 1e-4f);
        assertNear("B first pill top clamped to 0", 0f, pillsB.get(1), 1e-4f);

        // 场景 C：viewHeight=0 时末行退回 lastLineBottom=80
        List<Float> pillsC = new ArrayList<>();
        ParagraphGeometryCache.applyEntryToView(entry, 0f, 0f, 0, new ParagraphGeometryCache.ViewOutputSink() {
            @Override public void appendPill(float l, float t, float r, float b) {
                pillsC.add(l); pillsC.add(t); pillsC.add(r); pillsC.add(b);
            }
            @Override public void appendLink(float x0, float y, float x1, int style) {}
        });
        assertEq("scenario C keeps all 3 pills", 12, pillsC.size());
        assertNear("C last pill uses lastLineBottom", 80f, pillsC.get(11), 1e-4f);
    }

    private static void testCompareOutputsAndVerifyRecord() {
        float[] p1 = new float[] { 10f, 2f, 80f, 34f };
        float[] p2 = new float[] { 10.002f, 2f, 79.999f, 34f };
        float[] pBad = new float[] { 10.25f, 2f, 80f, 34f };
        float[] l1 = new float[] { 12f, 33f, 78f, 2f };
        float[] lStyleBad = new float[] { 12f, 33f, 78f, 1f };

        assertEq("within eps matches", null,
            ParagraphGeometryCache.compareOutputs(p1, 4, p2, 4, l1, 4, l1, 4, ParagraphGeometryCache.VERIFY_EPS_PX));
        assertTrue("coord diff flagged",
            ParagraphGeometryCache.compareOutputs(p1, 4, pBad, 4, l1, 4, l1, 4, ParagraphGeometryCache.VERIFY_EPS_PX) != null);
        assertTrue("pill count diff flagged",
            ParagraphGeometryCache.compareOutputs(p1, 4, p1, 0, l1, 4, l1, 4, ParagraphGeometryCache.VERIFY_EPS_PX) != null);
        assertTrue("link style diff flagged",
            ParagraphGeometryCache.compareOutputs(p1, 4, p1, 4, l1, 4, lStyleBad, 4, ParagraphGeometryCache.VERIFY_EPS_PX) != null);
        assertTrue("NaN flagged",
            ParagraphGeometryCache.compareOutputs(new float[] { Float.NaN, 0f, 1f, 2f }, 4, p1, 4, l1, 4, l1, 4, 0.005f) != null);

        ParagraphGeometryCache.Store st = new ParagraphGeometryCache.Store(8, 8192, 4096);
        st.recordVerify(true, null);
        st.recordVerify(false, "pill[0] 10.000!=10.250");
        ParagraphGeometryCache.StatsSnapshot snap = st.snapshot(ParagraphGeometryCache.MODE_VERIFY);
        assertEq("verifyHits", 2L, snap.verifyHits());
        assertEq("verifyMismatches", 1L, snap.verifyMismatches());
        assertEq("firstMismatch", "pill[0] 10.000!=10.250", snap.firstMismatchDetail());
    }

    private static void testModeValidation() {
        int orig = ParagraphGeometryCache.mode();
        try {
            ParagraphGeometryCache.setMode(ParagraphGeometryCache.MODE_OFF);
            assertEq("mode OFF", ParagraphGeometryCache.MODE_OFF, ParagraphGeometryCache.mode());
            ParagraphGeometryCache.setMode(ParagraphGeometryCache.MODE_VERIFY);
            assertEq("mode VERIFY", ParagraphGeometryCache.MODE_VERIFY, ParagraphGeometryCache.mode());
            ParagraphGeometryCache.setMode(99);
            assertEq("invalid mode ignored", ParagraphGeometryCache.MODE_VERIFY, ParagraphGeometryCache.mode());
            ParagraphGeometryCache.setMode(ParagraphGeometryCache.MODE_ON);
            assertEq("mode ON", ParagraphGeometryCache.MODE_ON, ParagraphGeometryCache.mode());
        } finally {
            ParagraphGeometryCache.setMode(orig);
        }
    }

    private static float[] toArray(List<Float> list) {
        float[] a = new float[list.size()];
        for (int i = 0; i < a.length; i++) a[i] = list.get(i);
        return a;
    }
}
