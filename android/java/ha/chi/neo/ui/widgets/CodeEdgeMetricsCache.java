package ha.chi.neo.ui.widgets;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;

import java.util.Locale;
import java.util.Objects;

/**
 * 线程局部行内代码边缘测宽与绘制缓存（消除 CodeEdgePadSpan 反复 Paint.setTypeface/restore 与重复 nGetTextAdvances）：
 * - 每个线程独立持有 measurePaint / drawPaint 与定长扁平单字测宽表（UI 线程与后台 PrecomputedText 零锁竞争）；
 * - 严格按精确度量态（Typeface、字号、flags、粗体、缩放/倾斜/字距/locale/特性）命中；任一异构绘制态自动走完整副本回退；
 * - 保留原取整顺序 max(0, Math.round(leadPx + w + trailPx)) 与原 fakeBold 继承语义（origBold || spanBold），逐像素等价。
 */
public final class CodeEdgeMetricsCache {
    private static final int TABLE_SIZE = 256;
    private static final int TABLE_MASK = TABLE_SIZE - 1;
    private static final int METRIC_FLAGS_MASK =
        ~(Paint.UNDERLINE_TEXT_FLAG | Paint.STRIKE_THRU_TEXT_FLAG | Paint.DITHER_FLAG | Paint.FILTER_BITMAP_FLAG);

    private static final ThreadLocal<ThreadState> STATE = ThreadLocal.withInitial(ThreadState::new);

    private CodeEdgeMetricsCache() {}

    /** 纯 JVM 可测最终宽度取整契约（与旧实现 Math.max(0, Math.round(leadPx + w + trailPx)) 一致）。 */
    public static int computePaddedWidth(float leadPx, float glyphWidthPx, float trailPx) {
        return Math.max(0, Math.round(leadPx + glyphWidthPx + trailPx));
    }

    /** 纯 JVM 可测字距准入判定：允许任意有限浮点字距。 */
    public static boolean isEligibleLetterSpacing(float letterSp) {
        return Float.isFinite(letterSp);
    }

    /** 归一化 -0.0f 为 +0.0f，避免浮点负零造成无意义的度量态切换。 */
    public static float normalizeZero(float v) {
        return v == 0f ? 0f : v;
    }

    /** 纯 JVM 可测单字测宽扁平哈希表（同度量签名命中、异签名覆盖，零装箱）。 */
    public static final class CharAdvanceTable {
        private final long[] keys = new long[TABLE_SIZE];
        private final float[] values = new float[TABLE_SIZE];
        private int metricSig;
        private boolean initialized;

        public float get(int sig, char ch) {
            if (!initialized || sig != metricSig) return -1f;
            long k = ((long) sig << 16) | (ch & 0xFFFFL);
            int slot = mix(ch) & TABLE_MASK;
            return keys[slot] == k ? values[slot] : -1f;
        }

        public void put(int sig, char ch, float width) {
            if (!initialized || sig != metricSig) {
                for (int i = 0; i < TABLE_SIZE; i++) keys[i] = Long.MIN_VALUE;
                metricSig = sig;
                initialized = true;
            }
            long k = ((long) sig << 16) | (ch & 0xFFFFL);
            int slot = mix(ch) & TABLE_MASK;
            keys[slot] = k;
            values[slot] = width;
        }

        public void reset() {
            initialized = false;
        }

        private static int mix(char ch) {
            int h = ch;
            h ^= (h >>> 7);
            return h * 0x9E3779B1 >>> 24;
        }
    }

    /**
     * 纯 JVM 可测精确度量态保护的单字测宽表：
     * 用全字段精确比对（含归一化 letterSp）取代 32 位哈希，彻底杜绝度量态哈希碰撞；
     * 任一字段变化时 O(1) 复位底层表并递增代号，返回是否发生了度量态切换。
     */
    public static final class ExactMetricTable {
        private final CharAdvanceTable advances = new CharAdvanceTable();
        private Object tfKey;
        private float size = Float.NaN;
        private int metricFlags = -1;
        private int hinting = -1;
        private float letterSp = Float.NaN;
        private String features;
        private Object localesKey;
        private boolean valid;
        private int gen;

        public boolean activateState(
            Object tfKey, float size, int metricFlags, int hinting,
            float letterSp, String features, Object localesKey
        ) {
            float nSize = normalizeZero(size);
            float nLs = normalizeZero(letterSp);
            if (valid
                && (this.tfKey == tfKey || Objects.equals(this.tfKey, tfKey))
                && Float.compare(this.size, nSize) == 0
                && this.metricFlags == metricFlags
                && this.hinting == hinting
                && Float.compare(this.letterSp, nLs) == 0
                && Objects.equals(this.features, features)
                && Objects.equals(this.localesKey, localesKey)) {
                return false;
            }
            boolean switched = valid;
            this.tfKey = tfKey;
            this.size = nSize;
            this.metricFlags = metricFlags;
            this.hinting = hinting;
            this.letterSp = nLs;
            this.features = features;
            this.localesKey = localesKey;
            this.valid = true;
            this.gen++;
            this.advances.reset();
            return switched;
        }

        public float get(char ch) {
            return valid ? advances.get(gen, ch) : -1f;
        }

        public void put(char ch, float width) {
            if (valid && width >= 0f) advances.put(gen, ch, width);
        }

        public void clear() {
            valid = false;
            tfKey = null;
            size = Float.NaN;
            metricFlags = -1;
            hinting = -1;
            letterSp = Float.NaN;
            features = null;
            localesKey = null;
            advances.reset();
        }
    }

    private static final class ThreadState {
        final Paint measurePaint = new Paint();
        final Paint drawPaint = new Paint();
        final Paint fallbackPaint = new Paint();
        final ExactMetricTable exactTable = new ExactMetricTable();

        Typeface mTf;
        float mSize = Float.NaN, mScaleX = 1f, mSkewX = 0f, mLetterSpacing = 0f;
        int mFlags = -1, mHinting = -1;
        String mFeatures;
        Locale mLocale;

        Typeface dTf;
        float dSize = Float.NaN, dScaleX = 1f, dSkewX = 0f, dLetterSpacing = 0f;
        int dColor, dFlags = -1, dHinting = -1;
        boolean dColorSet;
        Paint.Align dAlign;
        String dFeatures;
        Locale dLocale;
    }

    static int measureEdgeWidth(
        Paint p, CharSequence text, int start, int end,
        Typeface tf, float relSize, boolean bold, float leadPx, float trailPx
    ) {
        Typeface effTf = tf != null ? tf : Typeface.MONOSPACE;
        float effSize = normalizeZero(p.getTextSize() * relSize);
        int srcFlags = p.getFlags();
        int effFlags = bold ? (srcFlags | Paint.FAKE_BOLD_TEXT_FLAG) : srcFlags;
        int metricFlags = effFlags & METRIC_FLAGS_MASK;
        float scaleX = p.getTextScaleX();
        float skewX = p.getTextSkewX();
        float rawLetterSp = p.getLetterSpacing();
        float letterSp = normalizeZero(rawLetterSp);
        int hinting = p.getHinting();
        String features = p.getFontFeatureSettings();
        Locale locale = p.getTextLocale();
        Object localesKey = Build.VERSION.SDK_INT >= 24 ? p.getTextLocales() : locale;
        String variation = Build.VERSION.SDK_INT >= 26 ? p.getFontVariationSettings() : null;
        float wordSp = Build.VERSION.SDK_INT >= 29 ? p.getWordSpacing() : 0f;

        ThreadState st = STATE.get();
        boolean eligible = (end - start == 1) && scaleX == 1f && skewX == 0f && variation == null
            && Float.isFinite(effSize) && wordSp == 0f && isEligibleLetterSpacing(rawLetterSp);

        if (eligible) {
            st.exactTable.activateState(effTf, effSize, metricFlags, hinting, letterSp, features, localesKey);
            char ch = text.charAt(start);
            float cached = st.exactTable.get(ch);
            if (cached >= 0f) {
                return computePaddedWidth(leadPx, cached, trailPx);
            }
        }

        if (variation != null) {
            float w = measureWithClone(st, p, text, start, end, effTf, effSize, bold);
            return computePaddedWidth(leadPx, w, trailPx);
        }

        Paint mp = st.measurePaint;
        syncMeasurePaint(st, mp, effTf, effSize, effFlags, hinting, scaleX, skewX, rawLetterSp, features, locale);
        float w = mp.measureText(text, start, end);
        if (eligible && w >= 0f) st.exactTable.put(text.charAt(start), w);
        return computePaddedWidth(leadPx, w, trailPx);
    }

    private static float measureWithClone(
        ThreadState st, Paint p, CharSequence text, int start, int end,
        Typeface effTf, float effSize, boolean bold
    ) {
        Paint fp = st.fallbackPaint;
        fp.set(p);
        fp.setTypeface(effTf);
        fp.setTextSize(effSize);
        if (bold) fp.setFakeBoldText(true);
        return fp.measureText(text, start, end);
    }

    static void drawEdgeText(
        Canvas c, CharSequence text, int start, int end, float x, int y, Paint p,
        Typeface tf, float relSize, int color, boolean bold, float leadPx
    ) {
        Typeface effTf = tf != null ? tf : Typeface.MONOSPACE;
        float effSize = p.getTextSize() * relSize;
        ThreadState st = STATE.get();

        boolean exotic = p.getStyle() != Paint.Style.FILL
            || p.getShader() != null || p.getColorFilter() != null
            || p.getMaskFilter() != null || p.getPathEffect() != null
            || (Build.VERSION.SDK_INT >= 26 && p.getFontVariationSettings() != null)
            || (Build.VERSION.SDK_INT >= 29 && p.getShadowLayerRadius() != 0f);
        if (exotic) {
            Paint fp = st.fallbackPaint;
            fp.set(p);
            fp.setTypeface(effTf);
            fp.setTextSize(effSize);
            fp.setColor(color);
            if (bold) fp.setFakeBoldText(true);
            c.drawText(text, start, end, x + leadPx, y, fp);
            return;
        }

        int srcFlags = p.getFlags();
        int effFlags = bold ? (srcFlags | Paint.FAKE_BOLD_TEXT_FLAG) : srcFlags;
        Paint dp = st.drawPaint;
        if (st.dTf != effTf) { dp.setTypeface(effTf); st.dTf = effTf; }
        if (Float.compare(st.dSize, effSize) != 0) { dp.setTextSize(effSize); st.dSize = effSize; }
        if (st.dFlags != effFlags) { dp.setFlags(effFlags); st.dFlags = effFlags; }
        if (!st.dColorSet || st.dColor != color) { dp.setColor(color); st.dColor = color; st.dColorSet = true; }
        int hinting = p.getHinting();
        if (st.dHinting != hinting) { dp.setHinting(hinting); st.dHinting = hinting; }
        float scaleX = p.getTextScaleX();
        if (Float.compare(st.dScaleX, scaleX) != 0) { dp.setTextScaleX(scaleX); st.dScaleX = scaleX; }
        float skewX = p.getTextSkewX();
        if (Float.compare(st.dSkewX, skewX) != 0) { dp.setTextSkewX(skewX); st.dSkewX = skewX; }
        float letterSp = p.getLetterSpacing();
        if (Float.compare(st.dLetterSpacing, letterSp) != 0) { dp.setLetterSpacing(letterSp); st.dLetterSpacing = letterSp; }
        Paint.Align align = p.getTextAlign();
        if (st.dAlign != align) { dp.setTextAlign(align); st.dAlign = align; }
        String features = p.getFontFeatureSettings();
        if (!Objects.equals(st.dFeatures, features)) { dp.setFontFeatureSettings(features); st.dFeatures = features; }
        Locale locale = p.getTextLocale();
        if (!Objects.equals(st.dLocale, locale)) { dp.setTextLocale(locale); st.dLocale = locale; }
        c.drawText(text, start, end, x + leadPx, y, dp);
    }

    private static void syncMeasurePaint(
        ThreadState st, Paint mp, Typeface effTf, float effSize, int effFlags, int hinting,
        float scaleX, float skewX, float letterSp, String features, Locale locale
    ) {
        if (st.mTf != effTf) { mp.setTypeface(effTf); st.mTf = effTf; }
        if (Float.compare(st.mSize, effSize) != 0) { mp.setTextSize(effSize); st.mSize = effSize; }
        if (st.mFlags != effFlags) { mp.setFlags(effFlags); st.mFlags = effFlags; }
        if (st.mHinting != hinting) { mp.setHinting(hinting); st.mHinting = hinting; }
        if (Float.compare(st.mScaleX, scaleX) != 0) { mp.setTextScaleX(scaleX); st.mScaleX = scaleX; }
        if (Float.compare(st.mSkewX, skewX) != 0) { mp.setTextSkewX(skewX); st.mSkewX = skewX; }
        if (Float.compare(st.mLetterSpacing, letterSp) != 0) { mp.setLetterSpacing(letterSp); st.mLetterSpacing = letterSp; }
        if (!Objects.equals(st.mFeatures, features)) { mp.setFontFeatureSettings(features); st.mFeatures = features; }
        if (!Objects.equals(st.mLocale, locale)) { mp.setTextLocale(locale); st.mLocale = locale; }
    }
}
