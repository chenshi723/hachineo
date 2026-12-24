package ha.chi.neo.ui.widgets;

/**
 * 纯逻辑 JVM 回归：覆盖 CodeEdgeMetricsCache 非零 letterSpacing 三态准入、ExactMetricTable 精确度量态保护、
 * 负零归一化与状态切换失效。
 */
public final class CodeEdgeMetricsCacheTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        // 1. 字距准入判定（仅有限浮点字距）
        check(CodeEdgeMetricsCache.isEligibleLetterSpacing(0f), "accepts 0f");
        check(CodeEdgeMetricsCache.isEligibleLetterSpacing(-0.0f), "accepts -0.0f");
        check(CodeEdgeMetricsCache.isEligibleLetterSpacing(0.01f), "accepts 0.01f");
        check(CodeEdgeMetricsCache.isEligibleLetterSpacing(-0.02f), "accepts -0.02f");
        check(!CodeEdgeMetricsCache.isEligibleLetterSpacing(Float.NaN), "rejects NaN");
        check(!CodeEdgeMetricsCache.isEligibleLetterSpacing(Float.POSITIVE_INFINITY), "rejects +Inf");
        check(!CodeEdgeMetricsCache.isEligibleLetterSpacing(Float.NEGATIVE_INFINITY), "rejects -Inf");

        // 2. 负零归一化
        check(Float.floatToRawIntBits(CodeEdgeMetricsCache.normalizeZero(-0.0f)) == Float.floatToRawIntBits(0.0f), "-0.0f normalized to +0.0f");
        check(Float.compare(CodeEdgeMetricsCache.normalizeZero(0.01f), 0.01f) == 0, "0.01f preserved");

        // 3. ExactMetricTable：同态命中、0 <-> 0.01em 切换失效、字体/字号/flags/locale 切换失效
        CodeEdgeMetricsCache.ExactMetricTable tbl = new CodeEdgeMetricsCache.ExactMetricTable();
        Object tfMono = "CC-Mono";
        Object tfSerif = "CC-Serif";
        Object locZh = "zh-CN";
        Object locEn = "en-US";

        check(!tbl.activateState(tfMono, 38.75f, 1, 1, 0f, null, locZh), "initial activate is not a switch");
        tbl.put('T', 22.4f);
        tbl.put('a', 22.4f);
        check(Math.abs(tbl.get('T') - 22.4f) < 1e-6f, "hit T at 0f");
        // -0.0f 等价于 +0.0f，不应触发切换或失效
        check(!tbl.activateState(tfMono, 38.75f, 1, 1, -0.0f, null, locZh), "-0.0f matches +0.0f without switch");
        check(Math.abs(tbl.get('T') - 22.4f) < 1e-6f, "still hit after -0.0f");

        // 0f -> 0.01f 必须触发切换且旧值失效
        check(tbl.activateState(tfMono, 38.75f, 1, 1, 0.01f, null, locZh), "0f -> 0.01f triggers switch");
        check(tbl.get('T') < 0f, "T invalidated after 0f -> 0.01f");
        tbl.put('T', 22.8f);
        check(Math.abs(tbl.get('T') - 22.8f) < 1e-6f, "hit T at 0.01f");

        // 0.01f -> 0f 必须再次失效，绝不串用
        check(tbl.activateState(tfMono, 38.75f, 1, 1, 0f, null, locZh), "0.01f -> 0f triggers switch");
        check(tbl.get('T') < 0f, "T invalidated after 0.01f -> 0f");

        // 字体/字号/flags/hinting/features/locale 任一变化均必须失效
        tbl.put('a', 22.0f);
        check(tbl.activateState(tfSerif, 38.75f, 1, 1, 0f, null, locZh), "tf change switches");
        check(tbl.get('a') < 0f, "invalidated on tf change");
        tbl.put('a', 21.0f);
        check(tbl.activateState(tfSerif, 42.0f, 1, 1, 0f, null, locZh), "size change switches");
        check(tbl.get('a') < 0f, "invalidated on size change");
        tbl.put('a', 25.0f);
        check(tbl.activateState(tfSerif, 42.0f, 33, 1, 0f, null, locZh), "flags (bold) change switches");
        check(tbl.get('a') < 0f, "invalidated on flags change");
        tbl.put('a', 26.0f);
        check(tbl.activateState(tfSerif, 42.0f, 33, 0, 0f, null, locZh), "hinting change switches");
        check(tbl.get('a') < 0f, "invalidated on hinting change");
        tbl.put('a', 26.5f);
        check(tbl.activateState(tfSerif, 42.0f, 33, 0, 0f, "tnum", locZh), "features change switches");
        check(tbl.get('a') < 0f, "invalidated on features change");
        tbl.put('a', 27.0f);
        check(tbl.activateState(tfSerif, 42.0f, 33, 0, 0f, "tnum", locEn), "locales change switches");
        check(tbl.get('a') < 0f, "invalidated on locales change");

        // 4. ChaosFixtures 9 个行内代码边界字符在同一度量态下 0 哈希槽冲突，全部可同时命中
        tbl.clear();
        check(tbl.get('T') < 0f, "clear resets table");
        check(!tbl.activateState(tfMono, 38.75f, 1, 1, 0.01f, null, locZh), "activate after clear is not switch");
        char[] chaosEdgeChars = { 'T', 'a', 'C', 'B', 'Y', 'M', 'e', '/', 'n' };
        for (int i = 0; i < chaosEdgeChars.length; i++) tbl.put(chaosEdgeChars[i], 20.0f + i);
        for (int i = 0; i < chaosEdgeChars.length; i++) {
            check(Math.abs(tbl.get(chaosEdgeChars[i]) - (20.0f + i)) < 1e-6f, "no slot collision for '" + chaosEdgeChars[i] + "'");
        }

        System.out.println("PASS CodeEdgeMetricsCacheTest (" + passed + " assertions)");
    }
}
