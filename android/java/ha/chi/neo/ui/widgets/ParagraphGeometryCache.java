package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.InlineSpan;

import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 跨 ViewHolder 的纯布局空间段落几何有界缓存（纯 Java 内核，零 Android 依赖）：
 * - 仅存原始 float[]/byte[]，绝不持有 Layout/View/TextPaint/NativeTheme/Context；
 * - 同时受条目数（256）与显式字节预算（512 KB，计入数组及键保留的文本/Span）约束，trimUiCaches 时彻底释放；
 * - 支持 OFF / VERIFY（命中时双算原路径比对并在错配时自动回退） / ON 三态。
 */
public final class ParagraphGeometryCache {
    public static final int MODE_OFF = 0;
    public static final int MODE_VERIFY = 1;
    public static final int MODE_ON = 2;

    public static final int MAX_ENTRIES = 256;
    public static final int MAX_BYTES = 512 * 1024;
    public static final int MAX_SINGLE_ENTRY_BYTES = 64 * 1024;
    public static final int MAX_TEXT_LEN = 8192;
    public static final float VERIFY_EPS_PX = 0.005f;

    static final int[] EMPTY_RANGES = new int[0];
    private static final float[] EMPTY_FLOATS = new float[0];
    private static final byte[] EMPTY_BYTES = new byte[0];

    public static final byte FLAG_FIRST_LINE = 1;
    public static final byte FLAG_LAST_LINE = 2;

    public static final class Entry {
        public final float[] rawPills;   // [rawL, rawT, rawR, rawB] * N
        public final byte[] pillFlags;   // FLAG_FIRST_LINE | FLAG_LAST_LINE
        public final float lastLineBottom;
        public final float[] rawLinks;   // [x0, y, x1, style] * M
        public final int valueBytes;

        public Entry(float[] rawPills, byte[] pillFlags, float lastLineBottom, float[] rawLinks) {
            this.rawPills = rawPills == null || rawPills.length == 0 ? EMPTY_FLOATS : rawPills;
            this.pillFlags = pillFlags == null || pillFlags.length == 0 ? EMPTY_BYTES : pillFlags;
            this.lastLineBottom = lastLineBottom;
            this.rawLinks = rawLinks == null || rawLinks.length == 0 ? EMPTY_FLOATS : rawLinks;
            this.valueBytes = estimateValueBytes(this.rawPills, this.pillFlags, this.rawLinks);
        }
    }

    public static final class Key {
        CharSequence sourceText;
        boolean isString;
        int textLen, spanCount;
        int[] codeRanges = EMPTY_RANGES;
        List<InlineSpan> linkSpans = List.of();

        int layoutWidth, layoutHeight, lineCount, layoutClassTag, paraDir0;
        Object alignment;
        int spacingMultBits, spacingAddBits;

        boolean includeFontPadding, fallbackLineSpacing;
        int breakStrategy, hyphenationFrequency, lineBreakStyle, lineBreakWordStyle;
        int layoutDirection, textDirection, gravity;
        Object textDirHeuristic;

        Object typeface, localesObj, monoTypeface;
        int textSizeBits, letterSpacingBits, textScaleXBits, textSkewXBits, metricFlags, hinting, densityBits;
        String fontFeatures, fontVariations;

        boolean edgePadActive, serifCtx;
        int pillPadHPxBits, pillPadVPxBits, linkOffsetPxBits, linkStrokePxBits;
        int retainedKeyBytes, hash;

        public Key() {}

        void clearRefs() {
            sourceText = null; codeRanges = EMPTY_RANGES; linkSpans = List.of();
            alignment = null; textDirHeuristic = null; typeface = null;
            localesObj = null; fontFeatures = null; fontVariations = null; monoTypeface = null;
        }

        void computeHash() {
            int h = isString ? sourceText.hashCode() : System.identityHashCode(sourceText);
            h = 31 * h + Arrays.hashCode(codeRanges);
            h = 31 * h + linkSpans.hashCode();
            h = 31 * h + layoutWidth; h = 31 * h + layoutHeight; h = 31 * h + lineCount;
            h = 31 * h + layoutClassTag; h = 31 * h + Objects.hashCode(alignment); h = 31 * h + paraDir0;
            h = 31 * h + spacingMultBits; h = 31 * h + spacingAddBits;
            h = 31 * h + (includeFontPadding ? 1231 : 1237); h = 31 * h + (fallbackLineSpacing ? 1231 : 1237);
            h = 31 * h + breakStrategy; h = 31 * h + hyphenationFrequency;
            h = 31 * h + lineBreakStyle; h = 31 * h + lineBreakWordStyle;
            h = 31 * h + layoutDirection; h = 31 * h + textDirection;
            h = 31 * h + Objects.hashCode(textDirHeuristic); h = 31 * h + gravity;
            h = 31 * h + Objects.hashCode(typeface); h = 31 * h + textSizeBits;
            h = 31 * h + letterSpacingBits; h = 31 * h + textScaleXBits; h = 31 * h + textSkewXBits;
            h = 31 * h + metricFlags; h = 31 * h + hinting; h = 31 * h + densityBits;
            h = 31 * h + Objects.hashCode(localesObj);
            h = 31 * h + Objects.hashCode(fontFeatures); h = 31 * h + Objects.hashCode(fontVariations);
            h = 31 * h + (edgePadActive ? 1231 : 1237); h = 31 * h + (serifCtx ? 1231 : 1237);
            h = 31 * h + Objects.hashCode(monoTypeface);
            h = 31 * h + pillPadHPxBits; h = 31 * h + pillPadVPxBits;
            h = 31 * h + linkOffsetPxBits; h = 31 * h + linkStrokePxBits;
            this.hash = h;
        }

        public Key copyImmutable(int verifiedSpanCount) {
            Key k = new Key();
            k.sourceText = sourceText; k.isString = isString; k.textLen = textLen;
            k.spanCount = Math.max(0, verifiedSpanCount);
            k.codeRanges = (codeRanges == null || codeRanges.length == 0) ? EMPTY_RANGES : codeRanges.clone();
            k.linkSpans = (linkSpans == null || linkSpans.isEmpty()) ? List.of() : List.copyOf(linkSpans);
            k.layoutWidth = layoutWidth; k.layoutHeight = layoutHeight; k.lineCount = lineCount;
            k.layoutClassTag = layoutClassTag; k.alignment = alignment; k.paraDir0 = paraDir0;
            k.spacingMultBits = spacingMultBits; k.spacingAddBits = spacingAddBits;
            k.includeFontPadding = includeFontPadding; k.fallbackLineSpacing = fallbackLineSpacing;
            k.breakStrategy = breakStrategy; k.hyphenationFrequency = hyphenationFrequency;
            k.lineBreakStyle = lineBreakStyle; k.lineBreakWordStyle = lineBreakWordStyle;
            k.layoutDirection = layoutDirection; k.textDirection = textDirection;
            k.textDirHeuristic = textDirHeuristic; k.gravity = gravity;
            k.typeface = typeface; k.textSizeBits = textSizeBits; k.letterSpacingBits = letterSpacingBits;
            k.textScaleXBits = textScaleXBits; k.textSkewXBits = textSkewXBits;
            k.metricFlags = metricFlags; k.hinting = hinting; k.densityBits = densityBits;
            k.localesObj = localesObj; k.fontFeatures = fontFeatures; k.fontVariations = fontVariations;
            k.edgePadActive = edgePadActive; k.serifCtx = serifCtx; k.monoTypeface = monoTypeface;
            k.pillPadHPxBits = pillPadHPxBits; k.pillPadVPxBits = pillPadVPxBits;
            k.linkOffsetPxBits = linkOffsetPxBits; k.linkStrokePxBits = linkStrokePxBits;
            k.retainedKeyBytes = estimateKeyBytes(k);
            k.hash = hash;
            return k;
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Key other)) return false;
            if (hash != other.hash || textLen != other.textLen
                || layoutWidth != other.layoutWidth || layoutHeight != other.layoutHeight
                || lineCount != other.lineCount || layoutClassTag != other.layoutClassTag
                || paraDir0 != other.paraDir0 || spacingMultBits != other.spacingMultBits
                || spacingAddBits != other.spacingAddBits || includeFontPadding != other.includeFontPadding
                || fallbackLineSpacing != other.fallbackLineSpacing || breakStrategy != other.breakStrategy
                || hyphenationFrequency != other.hyphenationFrequency
                || lineBreakStyle != other.lineBreakStyle || lineBreakWordStyle != other.lineBreakWordStyle
                || layoutDirection != other.layoutDirection || textDirection != other.textDirection
                || gravity != other.gravity || textSizeBits != other.textSizeBits
                || letterSpacingBits != other.letterSpacingBits || textScaleXBits != other.textScaleXBits
                || textSkewXBits != other.textSkewXBits || metricFlags != other.metricFlags
                || hinting != other.hinting || densityBits != other.densityBits
                || edgePadActive != other.edgePadActive || serifCtx != other.serifCtx
                || pillPadHPxBits != other.pillPadHPxBits || pillPadVPxBits != other.pillPadVPxBits
                || linkOffsetPxBits != other.linkOffsetPxBits || linkStrokePxBits != other.linkStrokePxBits) {
                return false;
            }
            if (sourceText != other.sourceText) {
                if (!isString || !other.isString || !sourceText.equals(other.sourceText)) return false;
            }
            if (codeRanges != other.codeRanges && !Arrays.equals(codeRanges, other.codeRanges)) return false;
            if (linkSpans != other.linkSpans && !Objects.equals(linkSpans, other.linkSpans)) return false;
            return Objects.equals(alignment, other.alignment)
                && Objects.equals(textDirHeuristic, other.textDirHeuristic)
                && Objects.equals(typeface, other.typeface)
                && Objects.equals(localesObj, other.localesObj)
                && Objects.equals(fontFeatures, other.fontFeatures)
                && Objects.equals(fontVariations, other.fontVariations)
                && Objects.equals(monoTypeface, other.monoTypeface);
        }
    }

    public record StatsSnapshot(
        int mode, int entries, long bytes, int maxEntries, int maxBytes,
        long hits, long misses, long bypassed, long evictions,
        long verifyHits, long verifyMismatches, String firstMismatchDetail
    ) {}

    /** 纯 JVM 可测有界双预算（条目 + 字节）LRU 缓存内核。 */
    public static final class Store {
        private static final class Node {
            final Entry entry;
            final int totalBytes;
            Node(Entry entry, int totalBytes) { this.entry = entry; this.totalBytes = totalBytes; }
        }

        private final int maxEntries, maxBytes, maxSingleBytes;
        private final LinkedHashMap<Key, Node> map;
        private long totalBytes, hits, misses, bypassed, evictions, verifyHits, verifyMismatches;
        private String firstMismatchDetail = "";

        public Store(int maxEntries, int maxBytes, int maxSingleBytes) {
            this.maxEntries = Math.max(1, maxEntries);
            this.maxBytes = Math.max(1024, maxBytes);
            this.maxSingleBytes = Math.max(256, maxSingleBytes);
            this.map = new LinkedHashMap<>(32, 0.75f, true);
        }

        public synchronized Entry get(Key key) {
            Node n = map.get(key);
            if (n != null) { hits++; return n.entry; }
            misses++;
            return null;
        }

        public synchronized int put(Key immutableKey, Entry entry) {
            if (immutableKey == null || entry == null) return 0;
            int bytes = immutableKey.retainedKeyBytes + entry.valueBytes;
            if (bytes > maxSingleBytes || bytes > maxBytes) { bypassed++; return 0; }
            Node prev = map.put(immutableKey, new Node(entry, bytes));
            if (prev != null) totalBytes -= prev.totalBytes;
            totalBytes += bytes;
            int evictedNow = 0;
            if (map.size() > maxEntries || totalBytes > maxBytes) {
                Iterator<Map.Entry<Key, Node>> it = map.entrySet().iterator();
                while (it.hasNext() && (map.size() > maxEntries || totalBytes > maxBytes)) {
                    Map.Entry<Key, Node> eldest = it.next();
                    totalBytes -= eldest.getValue().totalBytes;
                    it.remove();
                    evictions++;
                    evictedNow++;
                }
            }
            if (totalBytes < 0L) totalBytes = 0L;
            return evictedNow;
        }

        public synchronized void recordBypass() { bypassed++; }

        public synchronized void recordVerify(boolean matched, String detail) {
            verifyHits++;
            if (!matched) {
                verifyMismatches++;
                if (firstMismatchDetail.isEmpty() && detail != null) firstMismatchDetail = detail;
            }
        }

        public synchronized void clear() { map.clear(); totalBytes = 0L; }

        public synchronized void resetStats() {
            hits = 0L; misses = 0L; bypassed = 0L; evictions = 0L;
            verifyHits = 0L; verifyMismatches = 0L; firstMismatchDetail = "";
        }

        public synchronized StatsSnapshot snapshot(int activeMode) {
            return new StatsSnapshot(
                activeMode, map.size(), totalBytes, maxEntries, maxBytes,
                hits, misses, bypassed, evictions, verifyHits, verifyMismatches, firstMismatchDetail
            );
        }
    }

    private static volatile int mode = MODE_ON;
    private static final Store SHARED = new Store(MAX_ENTRIES, MAX_BYTES, MAX_SINGLE_ENTRY_BYTES);

    private ParagraphGeometryCache() {}

    public static int mode() { return mode; }
    public static void setMode(int next) {
        if (next == MODE_OFF || next == MODE_VERIFY || next == MODE_ON) mode = next;
    }
    public static String modeName(int m) {
        return switch (m) { case MODE_OFF -> "OFF"; case MODE_VERIFY -> "VERIFY"; default -> "ON"; };
    }
    public static void clear() { SHARED.clear(); }
    public static void resetStats() { SHARED.resetStats(); }
    public static StatsSnapshot statsSnapshot() { return SHARED.snapshot(mode); }

    static Entry getShared(Key lookupKey) {
        return SHARED.get(lookupKey);
    }

    static void putShared(Key immutableKey, Entry entry) {
        SHARED.put(immutableKey, entry);
    }

    static void recordBypassShared() {
        SHARED.recordBypass();
    }

    static void recordVerifyShared(boolean matched, String detail) {
        SHARED.recordVerify(matched, detail);
    }

    /** 纯 JVM 可测精确结果比对：校验最终视图坐标系下的胶囊与下划线数量、顺序、样式与坐标。 */
    public static String compareOutputs(
        float[] cachedPills, int cachedPillCnt, float[] origPills, int origPillCnt,
        float[] cachedLinks, int cachedLinkCnt, float[] origLinks, int origLinkCnt, float epsPx
    ) {
        if (cachedPillCnt != origPillCnt) return "pillCount " + cachedPillCnt + "!=" + origPillCnt;
        for (int i = 0; i < cachedPillCnt; i++) {
            float d = Math.abs(cachedPills[i] - origPills[i]);
            if (Float.isNaN(d) || d > epsPx) {
                return String.format(Locale.ROOT, "pill[%d] %.3f!=%.3f (d=%.4f)", i, cachedPills[i], origPills[i], d);
            }
        }
        if (cachedLinkCnt != origLinkCnt) return "linkCount " + cachedLinkCnt + "!=" + origLinkCnt;
        for (int i = 0; i < cachedLinkCnt; i += 4) {
            if ((int) cachedLinks[i + 3] != (int) origLinks[i + 3]) {
                return "linkStyle[" + (i / 4) + "] " + (int) cachedLinks[i + 3] + "!=" + (int) origLinks[i + 3];
            }
            for (int k = 0; k < 3; k++) {
                float d = Math.abs(cachedLinks[i + k] - origLinks[i + k]);
                if (Float.isNaN(d) || d > epsPx) {
                    return String.format(Locale.ROOT, "link[%d.%d] %.3f!=%.3f (d=%.4f)",
                        i / 4, k, cachedLinks[i + k], origLinks[i + k], d);
                }
            }
        }
        return null;
    }

    /** 纯 JVM 可测布局空间条目使用端回填接口（显式应用 padL/padT/viewHeight 钳位与防重叠）。 */
    public interface ViewOutputSink {
        void appendPill(float l, float t, float r, float b);
        void appendLink(float x0, float y, float x1, int style);
    }

    public static void applyEntryToView(Entry entry, float padL, float padT, int viewHeight, ViewOutputSink sink) {
        if (entry == null || sink == null) return;
        float[] rp = entry.rawPills;
        byte[] fl = entry.pillFlags;
        for (int p = 0, fi = 0; p + 3 < rp.length && fi < fl.length; p += 4, fi++) {
            byte f = fl[fi];
            float t = (f & FLAG_FIRST_LINE) != 0 ? Math.max(-padT, rp[p + 1]) : rp[p + 1];
            float b = (f & FLAG_LAST_LINE) != 0
                ? Math.min(viewHeight > 0 ? (viewHeight - padT) : entry.lastLineBottom, rp[p + 3])
                : rp[p + 3];
            if (b <= t + 1f) continue;
            sink.appendPill(Math.max(0f, padL + rp[p]), padT + t, padL + rp[p + 2], padT + b);
        }
        float[] rl = entry.rawLinks;
        for (int i = 0; i + 3 < rl.length; i += 4) {
            sink.appendLink(padL + rl[i], padT + rl[i + 1], padL + rl[i + 2], (int) rl[i + 3]);
        }
    }

    static int estimateKeyBytes(Key k) {
        int bytes = 144 + k.textLen * 2 + k.spanCount * 48;
        bytes += (k.codeRanges != null ? k.codeRanges.length * 4 : 0) + 16;
        if (k.linkSpans != null && !k.linkSpans.isEmpty()) {
            bytes += 24 + k.linkSpans.size() * 64;
            for (int i = 0, n = k.linkSpans.size(); i < n; i++) {
                InlineSpan sp = k.linkSpans.get(i);
                if (sp != null && sp.arg() != null) bytes += sp.arg().length() * 2;
            }
        }
        if (k.fontFeatures != null) bytes += k.fontFeatures.length() * 2 + 24;
        if (k.fontVariations != null) bytes += k.fontVariations.length() * 2 + 24;
        return bytes;
    }

    static int estimateValueBytes(float[] rawPills, byte[] pillFlags, float[] rawLinks) {
        return 64
            + (rawPills.length == 0 ? 0 : rawPills.length * 4 + 16)
            + (pillFlags.length == 0 ? 0 : pillFlags.length + 16)
            + (rawLinks.length == 0 ? 0 : rawLinks.length * 4 + 16);
    }

    public static int floatBits(float v) { return v == 0f ? 0 : Float.floatToIntBits(v); }

    /** 供纯 JVM 单测构造独立 Key（零 Android Stub 依赖）。 */
    public static Key testKey(
        String text, int[] codeRanges, List<InlineSpan> links, int layoutW, int layoutH, int lines,
        float textSize, float letterSp, boolean serifCtx, float padH, float padV
    ) {
        Key k = new Key();
        k.sourceText = text; k.isString = true; k.textLen = text == null ? 0 : text.length(); k.spanCount = 0;
        k.codeRanges = codeRanges == null ? EMPTY_RANGES : codeRanges;
        k.linkSpans = links == null ? List.of() : links;
        k.layoutWidth = layoutW; k.layoutHeight = layoutH; k.lineCount = lines;
        k.textSizeBits = floatBits(textSize); k.letterSpacingBits = floatBits(letterSp);
        k.serifCtx = serifCtx; k.pillPadHPxBits = floatBits(padH); k.pillPadVPxBits = floatBits(padV);
        k.computeHash();
        k.retainedKeyBytes = estimateKeyBytes(k);
        return k;
    }
}
