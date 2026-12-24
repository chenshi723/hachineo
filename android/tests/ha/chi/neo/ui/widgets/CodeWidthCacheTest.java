package ha.chi.neo.ui.widgets;

/**
 * 纯 JVM 回归单测：验证 CodeWidthCache 的精确键判等（防同长同 hash 误命中）、
 * 全维度排版/padding/约束隔离、条数与字节预算双重淘汰、三态与 VERIFY 错配记录
 * 以及 clear() 彻底释放。
 */
public final class CodeWidthCacheTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static CodeWidthCache.Key baseKey(String text) {
        return new CodeWidthCache.Key(
            text, "mono-tf", 0,
            Float.floatToIntBits(34.5f), Float.floatToIntBits(1.0f),
            Float.floatToIntBits(0.0f), Float.floatToIntBits(0.0f),
            129, Float.floatToIntBits(2.5f),
            "'liga' 0", null, "zh-CN",
            1, 0, 0,
            Float.floatToIntBits(0f), Float.floatToIntBits(1.6f),
            25, 30, 25, 25,
            0, Integer.MAX_VALUE, 0, -1, -1
        );
    }

    public static void main(String[] args) {
        check(CodeWidthCache.mode() == CodeWidthCache.MODE_ON, "default mode must be MODE_ON after B1 retention");
        CodeWidthCache.clear();
        CodeWidthCache.resetStats();
        CodeWidthCache.setMode(CodeWidthCache.MODE_OFF);
        check(CodeWidthCache.mode() == CodeWidthCache.MODE_OFF, "set OFF");
        check("OFF".equals(CodeWidthCache.modeName(CodeWidthCache.MODE_OFF)), "modeName OFF");
        check("VERIFY".equals(CodeWidthCache.modeName(CodeWidthCache.MODE_VERIFY)), "modeName VERIFY");
        check("ON".equals(CodeWidthCache.modeName(CodeWidthCache.MODE_ON)), "modeName ON");

        // 1. 基础读写与精确文本判等（"Aa" 与 "BB" 长度相同且 Java String.hashCode() 均为 2112）
        CodeWidthCache.setMode(CodeWidthCache.MODE_ON);
        String s1 = "Aa_same_hash_prefix";
        String s2 = "BB_same_hash_prefix";
        check(s1.length() == s2.length() && s1.hashCode() == s2.hashCode() && !s1.equals(s2),
            "sanity: colliding length and hashCode strings");
        CodeWidthCache.Key k1 = baseKey(s1);
        CodeWidthCache.Key k2 = baseKey(s2);
        check(k1.hashCode() == k2.hashCode() && !k1.equals(k2), "keys must compare exact text not hash only");

        check(CodeWidthCache.lookup(k1) == -1, "cold miss returns -1");
        check(CodeWidthCache.put(k1, 1015), "put k1=1015");
        check(CodeWidthCache.lookup(baseKey(new String(s1.toCharArray()))) == 1015, "distinct String instance with identical text hits");
        check(CodeWidthCache.lookup(k2) == -1, "colliding hash with different text must miss");
        check(CodeWidthCache.put(k2, 1135), "put k2=1135");
        check(CodeWidthCache.lookup(k1) == 1015 && CodeWidthCache.lookup(k2) == 1135, "both colliding entries coexist accurately");

        // 2. 排版/padding/约束任一字段变化必须 miss
        CodeWidthCache.clear();
        CodeWidthCache.resetStats();
        CodeWidthCache.Key ref = baseKey("int x = 1;\nint y = 2;");
        CodeWidthCache.put(ref, 420);
        CodeWidthCache.Key diffPadR = new CodeWidthCache.Key(
            ref.text, ref.typefaceRef, ref.typefaceStyle,
            ref.textSizeBits, ref.textScaleXBits, ref.letterSpacingBits, ref.textSkewXBits,
            ref.paintFlags, ref.densityBits, ref.fontFeatureSettings, ref.fontVariationSettings, ref.textLocales,
            ref.styleFlags, ref.breakStrategy, ref.hyphenationFrequency, ref.lineSpacingAddBits, ref.lineSpacingMultBits,
            ref.padLeft, ref.padRight + 110, ref.padTop, ref.padBottom,
            ref.minWidth, ref.maxWidth, ref.suggestedMinWidth, ref.minEms, ref.maxEms
        );
        CodeWidthCache.Key diffSize = new CodeWidthCache.Key(
            ref.text, ref.typefaceRef, ref.typefaceStyle,
            Float.floatToIntBits(42.0f), ref.textScaleXBits, ref.letterSpacingBits, ref.textSkewXBits,
            ref.paintFlags, ref.densityBits, ref.fontFeatureSettings, ref.fontVariationSettings, ref.textLocales,
            ref.styleFlags, ref.breakStrategy, ref.hyphenationFrequency, ref.lineSpacingAddBits, ref.lineSpacingMultBits,
            ref.padLeft, ref.padRight, ref.padTop, ref.padBottom,
            ref.minWidth, ref.maxWidth, ref.suggestedMinWidth, ref.minEms, ref.maxEms
        );
        CodeWidthCache.Key diffTf = new CodeWidthCache.Key(
            ref.text, "other-tf", ref.typefaceStyle,
            ref.textSizeBits, ref.textScaleXBits, ref.letterSpacingBits, ref.textSkewXBits,
            ref.paintFlags, ref.densityBits, ref.fontFeatureSettings, ref.fontVariationSettings, ref.textLocales,
            ref.styleFlags, ref.breakStrategy, ref.hyphenationFrequency, ref.lineSpacingAddBits, ref.lineSpacingMultBits,
            ref.padLeft, ref.padRight, ref.padTop, ref.padBottom,
            ref.minWidth, ref.maxWidth, ref.suggestedMinWidth, ref.minEms, ref.maxEms
        );
        CodeWidthCache.Key diffMinW = new CodeWidthCache.Key(
            ref.text, ref.typefaceRef, ref.typefaceStyle,
            ref.textSizeBits, ref.textScaleXBits, ref.letterSpacingBits, ref.textSkewXBits,
            ref.paintFlags, ref.densityBits, ref.fontFeatureSettings, ref.fontVariationSettings, ref.textLocales,
            ref.styleFlags, ref.breakStrategy, ref.hyphenationFrequency, ref.lineSpacingAddBits, ref.lineSpacingMultBits,
            ref.padLeft, ref.padRight, ref.padTop, ref.padBottom,
            500, ref.maxWidth, ref.suggestedMinWidth, ref.minEms, ref.maxEms
        );
        CodeWidthCache.Key diffLocale = new CodeWidthCache.Key(
            ref.text, ref.typefaceRef, ref.typefaceStyle,
            ref.textSizeBits, ref.textScaleXBits, ref.letterSpacingBits, ref.textSkewXBits,
            ref.paintFlags, ref.densityBits, ref.fontFeatureSettings, ref.fontVariationSettings, "ar-EG",
            ref.styleFlags, ref.breakStrategy, ref.hyphenationFrequency, ref.lineSpacingAddBits, ref.lineSpacingMultBits,
            ref.padLeft, ref.padRight, ref.padTop, ref.padBottom,
            ref.minWidth, ref.maxWidth, ref.suggestedMinWidth, ref.minEms, ref.maxEms
        );
        check(CodeWidthCache.lookup(diffPadR) == -1, "padding change misses");
        check(CodeWidthCache.lookup(diffSize) == -1, "textSize change misses");
        check(CodeWidthCache.lookup(diffTf) == -1, "typeface change misses");
        check(CodeWidthCache.lookup(diffMinW) == -1, "minWidth change misses");
        check(CodeWidthCache.lookup(diffLocale) == -1, "locale change misses");
        check(CodeWidthCache.lookup(ref) == 420, "original key still hits");

        // 3. 字节预算（512 KB）与条数上限（128）双重 LRU 淘汰
        CodeWidthCache.clear();
        CodeWidthCache.resetStats();
        String tenK = "a".repeat(10_000); // ~20 KB/entry -> 35 entries > 512 KB
        for (int i = 0; i < 35; i++) {
            check(CodeWidthCache.put(baseKey(i + ":" + tenK), 1000 + i), "put 10k #" + i);
        }
        CodeWidthCache.StatsSnapshot byteSnap = CodeWidthCache.statsSnapshot();
        check(byteSnap.usedBytes() <= CodeWidthCache.MAX_BYTES, "usedBytes bounded by MAX_BYTES");
        check(byteSnap.entries() < 35 && byteSnap.evictions() > 0, "byte budget evicted old entries");
        check(CodeWidthCache.peek(baseKey("0:" + tenK)) == -1, "oldest entry evicted");
        check(CodeWidthCache.peek(baseKey("34:" + tenK)) == 1034, "newest entry retained");

        CodeWidthCache.clear();
        CodeWidthCache.resetStats();
        for (int i = 0; i < CodeWidthCache.MAX_ENTRIES + 20; i++) {
            CodeWidthCache.put(baseKey("short-" + i), 300 + i);
        }
        CodeWidthCache.StatsSnapshot cntSnap = CodeWidthCache.statsSnapshot();
        check(cntSnap.entries() == CodeWidthCache.MAX_ENTRIES, "entry count bounded by MAX_ENTRIES");
        check(cntSnap.evictions() == 20, "evictions=20 for MAX_ENTRIES+20");

        // 4. 非法输入与超长切片拒绝写入
        check(!CodeWidthCache.put(baseKey("x"), 0), "width=0 rejected");
        check(!CodeWidthCache.put(baseKey("x"), -10), "negative width rejected");
        check(!CodeWidthCache.put(baseKey("z".repeat(CodeWidthCache.MAX_ENTRY_CHARS + 1)), 999), "oversized text rejected");

        // 5. VERIFY 匹配 / 错配记录 + clear() 释放
        CodeWidthCache.clear();
        CodeWidthCache.resetStats();
        check(CodeWidthCache.recordVerify("l3-diff", 1015, 1015, 4973), "verify match returns true");
        check(!CodeWidthCache.recordVerify("l3-diff", 1015, 1020, 4973), "verify mismatch returns false");
        CodeWidthCache.StatsSnapshot vSnap = CodeWidthCache.statsSnapshot();
        check(vSnap.verifyChecks() == 2 && vSnap.verifyMismatches() == 1, "verify stats match");
        check(vSnap.firstMismatchDetail().contains("predictedW=1015") && vSnap.firstMismatchDetail().contains("actualW=1020"),
            "firstMismatchDetail captures both widths");

        CodeWidthCache.clear();
        CodeWidthCache.resetStats();
        CodeWidthCache.Key lk = baseKey("diff_line_1");
        CodeWidthCache.lookup(lk); // miss
        CodeWidthCache.put(lk, 1015);
        CodeWidthCache.lookup(lk); // hit
        CodeWidthCache.recordBypass(); // bypass
        CodeWidthCache.StatsSnapshot statSnap = CodeWidthCache.statsSnapshot();
        check(statSnap.hits() == 1 && statSnap.misses() == 1 && statSnap.bypassed() == 1,
            "statsSnapshot tracks hits/misses/bypassed");

        CodeWidthCache.clear();
        CodeWidthCache.StatsSnapshot cleared = CodeWidthCache.statsSnapshot();
        check(cleared.entries() == 0 && cleared.usedBytes() == 0L, "clear() releases all entries & bytes");
        CodeWidthCache.setMode(CodeWidthCache.MODE_ON);
        System.out.println("PASS CodeWidthCacheTest (" + checks + " checks)");
    }
}
