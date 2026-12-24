package ha.chi.neo.ui.widgets;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 跨 ViewHolder 的代码块最终测量宽度有界 LRU 缓存（纯 Java，零 Android 依赖）：
 * - 第一版保守缓存“相同条件下原生 TextView.onMeasure(UNSPECIFIED, hSpec) 产出的最终 getMeasuredWidth()”，
 *   绝不反推固有内容宽，也绝不额外调用 getDesiredWidth()；
 * - 键包含实际显示切片文本（精确 String.equals 判等，不靠长度+hash）、完整排版度量指纹、
 *   compound padding 与 min/max/ems 宽度约束；任何一项变化直接 miss；
 * - 同时受条数上限（128）与字节预算（512 KB，计入保留的文本与键开销）约束，并接入 CodeBlockView.clearCache()；
 * - 支持三态：MODE_OFF（原路径）、MODE_VERIFY（命中时仍走原生测量并逐次比对预测宽度）、MODE_ON（命中时以 EXACTLY 复用宽度）。
 */
public final class CodeWidthCache {
    public static final int MODE_OFF = 0;
    public static final int MODE_VERIFY = 1;
    public static final int MODE_ON = 2;

    public static final int MAX_ENTRIES = 128;
    public static final int MAX_ENTRY_CHARS = 32_768;
    public static final int MAX_BYTES = 512 * 1024;
    static final int ENTRY_OVERHEAD_BYTES = 192;

    private static final Object LOCK = new Object();
    private static final Map<Key, Entry> CACHE = new LinkedHashMap<>(64, 0.75f, true);

    private static volatile int mode = MODE_ON;
    private static long usedBytes;

    private static long statCalls;
    private static long statEligible;
    private static long statHits;
    private static long statMisses;
    private static long statBypassed;
    private static long statEvictions;
    private static long statVerifyChecks;
    private static long statVerifyMismatches;
    private static String firstMismatchDetail = "";

    private CodeWidthCache() {}

    public static int mode() { return mode; }

    public static void setMode(int nextMode) {
        if (nextMode != MODE_OFF && nextMode != MODE_VERIFY && nextMode != MODE_ON) return;
        mode = nextMode;
    }

    public static String modeName(int m) {
        if (m == MODE_ON) return "ON";
        if (m == MODE_VERIFY) return "VERIFY";
        return "OFF";
    }

    public static void clear() {
        synchronized (LOCK) {
            CACHE.clear();
            usedBytes = 0L;
        }
    }

    public static void resetStats() {
        synchronized (LOCK) {
            statCalls = 0L;
            statEligible = 0L;
            statHits = 0L;
            statMisses = 0L;
            statBypassed = 0L;
            statEvictions = 0L;
            statVerifyChecks = 0L;
            statVerifyMismatches = 0L;
            firstMismatchDetail = "";
        }
    }

    public static void recordBypass() {
        synchronized (LOCK) {
            statCalls++;
            statBypassed++;
        }
    }

    /**
     * 查询缓存的最终测量宽度；命中返回 >0 像素值，未命中返回 -1。
     * 注意：VERIFY 模式下调用方不得拿命中值替换原生测量，必须先跑原生再调 recordVerify()。
     */
    public static int lookup(Key key) {
        if (key == null) {
            recordBypass();
            return -1;
        }
        int found = -1;
        synchronized (LOCK) {
            statCalls++;
            statEligible++;
            Entry e = CACHE.get(key);
            if (e != null && e.measuredWidthPx > 0) {
                found = e.measuredWidthPx;
                statHits++;
            } else {
                statMisses++;
            }
        }
        return found;
    }

    /** 仅查询不记 calls/hits/misses（供 VERIFY 或单测检查缓存是否存在）。 */
    public static int peek(Key key) {
        if (key == null) return -1;
        synchronized (LOCK) {
            Entry e = CACHE.get(key);
            return e != null ? e.measuredWidthPx : -1;
        }
    }

    /** 写入原生实测宽度；受条数与字节预算双重约束，超预算按 LRU 淘汰。 */
    public static boolean put(Key key, int measuredWidthPx) {
        if (key == null || measuredWidthPx <= 0) return false;
        if (key.text.length() > MAX_ENTRY_CHARS) return false;
        int bytes = estimateEntryBytes(key);
        if (bytes > MAX_BYTES) return false;
        synchronized (LOCK) {
            Entry prev = CACHE.remove(key);
            if (prev != null) {
                usedBytes = Math.max(0L, usedBytes - prev.bytes);
            }
            Entry next = new Entry(measuredWidthPx, bytes);
            CACHE.put(key, next);
            usedBytes += bytes;
            evictIfNeededLocked();
        }
        return true;
    }

    public static boolean recordVerify(String blockId, int predictedW, int actualW, int textChars) {
        boolean match = predictedW == actualW;
        synchronized (LOCK) {
            statVerifyChecks++;
            if (!match) {
                statVerifyMismatches++;
                if (firstMismatchDetail.isEmpty()) {
                    firstMismatchDetail = "block=" + (blockId == null ? "" : blockId)
                        + " predictedW=" + predictedW + " actualW=" + actualW + " chars=" + textChars;
                }
            }
        }
        return match;
    }

    private static void evictIfNeededLocked() {
        Iterator<Map.Entry<Key, Entry>> it = CACHE.entrySet().iterator();
        while ((CACHE.size() > MAX_ENTRIES || usedBytes > MAX_BYTES) && it.hasNext()) {
            Map.Entry<Key, Entry> eldest = it.next();
            usedBytes = Math.max(0L, usedBytes - eldest.getValue().bytes);
            it.remove();
            statEvictions++;
        }
    }

    static int estimateEntryBytes(Key key) {
        int strBytes = key.text.length() * 2;
        if (key.fontFeatureSettings != null) strBytes += key.fontFeatureSettings.length() * 2;
        if (key.fontVariationSettings != null) strBytes += key.fontVariationSettings.length() * 2;
        if (key.textLocales != null) strBytes += key.textLocales.length() * 2;
        return ENTRY_OVERHEAD_BYTES + strBytes;
    }

    public static StatsSnapshot statsSnapshot() {
        synchronized (LOCK) {
            return new StatsSnapshot(
                mode, statCalls, statEligible, statHits, statMisses, statBypassed,
                statEvictions, statVerifyChecks, statVerifyMismatches,
                CACHE.size(), usedBytes, firstMismatchDetail
            );
        }
    }

    private static final class Entry {
        final int measuredWidthPx;
        final int bytes;

        Entry(int measuredWidthPx, int bytes) {
            this.measuredWidthPx = measuredWidthPx;
            this.bytes = bytes;
        }
    }

    /** 精确代码宽度缓存键（所有文本与度量/约束字段逐项判等，绝不靠长度+hash 近似）。 */
    public static final class Key {
        public final String text;
        public final Object typefaceRef;
        public final int typefaceStyle;
        public final int textSizeBits;
        public final int textScaleXBits;
        public final int letterSpacingBits;
        public final int textSkewXBits;
        public final int paintFlags;
        public final int densityBits;
        public final String fontFeatureSettings;
        public final String fontVariationSettings;
        public final String textLocales;
        public final int styleFlags;
        public final int breakStrategy;
        public final int hyphenationFrequency;
        public final int lineSpacingAddBits;
        public final int lineSpacingMultBits;
        public final int padLeft;
        public final int padRight;
        public final int padTop;
        public final int padBottom;
        public final int minWidth;
        public final int maxWidth;
        public final int suggestedMinWidth;
        public final int minEms;
        public final int maxEms;
        private final int hash;

        public Key(
            String text, Object typefaceRef, int typefaceStyle,
            int textSizeBits, int textScaleXBits, int letterSpacingBits, int textSkewXBits,
            int paintFlags, int densityBits,
            String fontFeatureSettings, String fontVariationSettings, String textLocales,
            int styleFlags, int breakStrategy, int hyphenationFrequency,
            int lineSpacingAddBits, int lineSpacingMultBits,
            int padLeft, int padRight, int padTop, int padBottom,
            int minWidth, int maxWidth, int suggestedMinWidth, int minEms, int maxEms
        ) {
            this.text = text == null ? "" : text;
            this.typefaceRef = typefaceRef;
            this.typefaceStyle = typefaceStyle;
            this.textSizeBits = textSizeBits;
            this.textScaleXBits = textScaleXBits;
            this.letterSpacingBits = letterSpacingBits;
            this.textSkewXBits = textSkewXBits;
            this.paintFlags = paintFlags;
            this.densityBits = densityBits;
            this.fontFeatureSettings = fontFeatureSettings;
            this.fontVariationSettings = fontVariationSettings;
            this.textLocales = textLocales == null ? "" : textLocales;
            this.styleFlags = styleFlags;
            this.breakStrategy = breakStrategy;
            this.hyphenationFrequency = hyphenationFrequency;
            this.lineSpacingAddBits = lineSpacingAddBits;
            this.lineSpacingMultBits = lineSpacingMultBits;
            this.padLeft = padLeft;
            this.padRight = padRight;
            this.padTop = padTop;
            this.padBottom = padBottom;
            this.minWidth = minWidth;
            this.maxWidth = maxWidth;
            this.suggestedMinWidth = suggestedMinWidth;
            this.minEms = minEms;
            this.maxEms = maxEms;
            this.hash = computeHash();
        }

        private int computeHash() {
            int h = text.hashCode();
            h = 31 * h + Objects.hashCode(typefaceRef);
            h = 31 * h + typefaceStyle;
            h = 31 * h + textSizeBits;
            h = 31 * h + textScaleXBits;
            h = 31 * h + letterSpacingBits;
            h = 31 * h + textSkewXBits;
            h = 31 * h + paintFlags;
            h = 31 * h + densityBits;
            h = 31 * h + Objects.hashCode(fontFeatureSettings);
            h = 31 * h + Objects.hashCode(fontVariationSettings);
            h = 31 * h + textLocales.hashCode();
            h = 31 * h + styleFlags;
            h = 31 * h + breakStrategy;
            h = 31 * h + hyphenationFrequency;
            h = 31 * h + lineSpacingAddBits;
            h = 31 * h + lineSpacingMultBits;
            h = 31 * h + padLeft;
            h = 31 * h + padRight;
            h = 31 * h + padTop;
            h = 31 * h + padBottom;
            h = 31 * h + minWidth;
            h = 31 * h + maxWidth;
            h = 31 * h + suggestedMinWidth;
            h = 31 * h + minEms;
            h = 31 * h + maxEms;
            return h;
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof Key o)) return false;
            if (hash != o.hash) return false;
            return typefaceStyle == o.typefaceStyle
                && textSizeBits == o.textSizeBits
                && textScaleXBits == o.textScaleXBits
                && letterSpacingBits == o.letterSpacingBits
                && textSkewXBits == o.textSkewXBits
                && paintFlags == o.paintFlags
                && densityBits == o.densityBits
                && styleFlags == o.styleFlags
                && breakStrategy == o.breakStrategy
                && hyphenationFrequency == o.hyphenationFrequency
                && lineSpacingAddBits == o.lineSpacingAddBits
                && lineSpacingMultBits == o.lineSpacingMultBits
                && padLeft == o.padLeft
                && padRight == o.padRight
                && padTop == o.padTop
                && padBottom == o.padBottom
                && minWidth == o.minWidth
                && maxWidth == o.maxWidth
                && suggestedMinWidth == o.suggestedMinWidth
                && minEms == o.minEms
                && maxEms == o.maxEms
                && Objects.equals(typefaceRef, o.typefaceRef)
                && Objects.equals(fontFeatureSettings, o.fontFeatureSettings)
                && Objects.equals(fontVariationSettings, o.fontVariationSettings)
                && textLocales.equals(o.textLocales)
                && text.equals(o.text);
        }
    }

    public record StatsSnapshot(
        int mode, long calls, long eligible, long hits, long misses, long bypassed,
        long evictions, long verifyChecks, long verifyMismatches,
        int entries, long usedBytes, String firstMismatchDetail
    ) {}
}
