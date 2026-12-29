package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;
import android.text.PrecomputedText;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.SpannedString;
import android.util.TypedValue;
import android.text.style.ForegroundColorSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.SubscriptSpan;
import android.text.style.SuperscriptSpan;
import android.text.style.TypefaceSpan;

import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MsgProseBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UserBubbleClusterBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * 纯展示富文本跨度构造器（供 ParagraphBinder / MsgProseBinder / MathBinder 复用）：
 * - 提取行内代码 int[] codeRanges 交给 ParagraphTextView 的零 GC 纯行几何底框绘制；
 * - 内置线程安全 1024 项有界 LRU 缓存与 256 项 PrecomputedText LRU 预热缓存；
 * - PrecomputedText.create 严格在锁外执行，单次直绑，绝不在已显示控件上二次 post setText。
 */
public final class RichTextFormatter {
    public static final int MAX_CACHE_ENTRIES = 1024;
    public static final int MIN_PRECOMPUTE_LEN = 32;
    public static final int STYLE_BODY = 0;
    public static final int STYLE_QUOTE = 1;
    public static final int STYLE_H1 = 2;
    public static final int STYLE_H2 = 3;
    public static final int STYLE_H3 = 4;
    public static final int STYLE_H4 = 5;
    public static final int STYLE_USER_BODY = 6;
    private static final int STYLE_COUNT = 7;
    private static final int MAX_PRECOMPUTED_ENTRIES = 256;
    private static final int MAX_CACHEABLE_TEXT_LEN = 8192;
    private static final int[] EMPTY_RANGES = new int[0];

    public record Built(CharSequence text, int[] codeRanges, List<InlineSpan> linkSpans) {}

    public record FormatKey(String raw, List<InlineSpan> spans, int inlineCodeFg, int accent, int fg) {
        public FormatKey {
            raw = raw == null ? "" : raw;
            spans = spans == null || spans.isEmpty() ? List.of() : List.copyOf(spans);
        }
    }

    @SuppressWarnings("serial")
    public static final class LruCacheMap<K, V> extends LinkedHashMap<K, V> {
        private final int maxEntries;

        public LruCacheMap(int maxEntries) {
            super(16, 0.75f, true);
            this.maxEntries = Math.max(1, maxEntries);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
            return size() > maxEntries;
        }
    }

    private static final class PrecomputedKey {
        final CharSequence text;
        final Object params;
        final boolean isString;
        final int hash;

        PrecomputedKey(CharSequence text, Object params) {
            this.text = text;
            this.params = params;
            this.isString = text instanceof String;
            int th = isString ? text.hashCode() : System.identityHashCode(text);
            this.hash = 31 * th + (params != null ? params.hashCode() : 0);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PrecomputedKey other)) return false;
            if (hash != other.hash) return false;
            if (!Objects.equals(params, other.params)) return false;
            if (text == other.text) return true;
            if (isString && other.isString) return text.equals(other.text);
            return false;
        }
    }

    private record PlainLhKey(String raw, int lineHeightPx, int paraGapPx) {}

    private record AltFormatKey(FormatKey base, int lineHeightPx, boolean useSerif, String fontTag, int brandAccent, int padHPx10) {}

    private static final Object CACHE_LOCK = new Object();
    private static final LruCacheMap<AltFormatKey, Built> CACHE = new LruCacheMap<>(MAX_CACHE_ENTRIES);
    private static final LruCacheMap<PlainLhKey, Built> PLAIN_LH_CACHE = new LruCacheMap<>(512);
    private static final Object PRECOMPUTED_LOCK = new Object();
    private static final LruCacheMap<PrecomputedKey, Object> PRECOMPUTED_CACHE =
        new LruCacheMap<>(MAX_PRECOMPUTED_ENTRIES);
    private static final AtomicReferenceArray<Object> METRICS_PARAMS = new AtomicReferenceArray<>(STYLE_COUNT);
    private static final LruCacheMap<String, Object[]> METRICS_SNAPSHOT_CACHE = new LruCacheMap<>(8);
    private static volatile String lastWarmedMetricsKey = "";

    private RichTextFormatter() {}

    /** Web code { font-size: .86em } 与 CC Mono 无 size-adjust 对齐：补偿正文 0.96 / 0.93 系数。 */
    public static float inlineCodeRelativeSize(boolean useSerif) {
        return 0.86f / (useSerif ? NativeTheme.SERIF_SIZE_ADJUST : NativeTheme.UI_SIZE_ADJUST);
    }

    /** Web 正文 CSS line-height：衬线 1.78、无衬线 1.70。 */
    public static float cssLineHeightRatio(boolean useSerif) {
        return useSerif ? 1.78f : 1.70f;
    }

    /** 按 CSS px × ratio 换算固定行盒像素（兼容 scaledDensity）。 */
    public static int computeLineHeightPx(NativeTheme theme, float cssSp, float ratio) {
        if (theme == null || cssSp <= 0f || ratio <= 0f) return 0;
        float sd = theme.scaledDensity > 0f ? theme.scaledDensity : Math.max(1f, theme.density);
        return Math.max(1, Math.round(cssSp * ratio * sd));
    }

    /** 构造自定义字重/字体 Span（供工具步骤动词对齐 Web 600 = inter-500，避免 StyleSpan.BOLD 过粗）。 */
    public static MetricAffectingSpan typefaceSpan(Typeface tf) {
        return new RichTextSpans.CustomTypefaceSpan(tf);
    }

    /** 识别 Web a.fpath 本机路径链接（file:// 或 /...，渲染品牌蓝 + 1px 虚线下划线）。 */
    public static boolean isFilePathLink(String url) {
        return url != null && (url.startsWith("file://") || url.startsWith("/"));
    }

    /** 识别 Web 01-core.js 风格本机绝对路径（行内代码自动标为可点击路径链接）。 */
    public static boolean isLocalPathCode(String s) {
        if (s == null || s.length() < 6 || s.indexOf('\n') >= 0) return false;
        return s.startsWith("/storage/") || s.startsWith("/sdcard/")
            || s.startsWith("/data/") || s.startsWith("/mnt/");
    }

    public static boolean shouldCache(String raw, List<InlineSpan> spans) {
        return raw != null && !raw.isEmpty() && raw.length() <= MAX_CACHEABLE_TEXT_LEN
            && spans != null && !spans.isEmpty();
    }

    public static boolean shouldPrecompute(CharSequence text) {
        return text != null && text.length() >= MIN_PRECOMPUTE_LEN
            && text.length() <= MAX_CACHEABLE_TEXT_LEN;
    }

    public static void registerMetricsParams(int styleKey, Object params) {
        if (styleKey >= 0 && styleKey < STYLE_COUNT && params != null) {
            METRICS_PARAMS.set(styleKey, params);
        }
    }

    public static int styleKeyForParagraph(String role, String variant, int level) {
        if ("quote".equals(variant)) return STYLE_QUOTE;
        if ("heading".equals(variant)) {
            return switch (level) {
                case 1 -> STYLE_H1;
                case 2 -> STYLE_H2;
                case 3 -> STYLE_H3;
                default -> STYLE_H4;
            };
        }
        return STYLE_BODY;
    }

    public static int metricsStyleKeyForParagraph(String role, String variant, int level) {
        if ("user".equals(role) && !"quote".equals(variant)) return STYLE_USER_BODY;
        return styleKeyForParagraph(role, variant, level);
    }

    public static void clearCacheForTest() {
        synchronized (CACHE_LOCK) {
            CACHE.clear();
            PLAIN_LH_CACHE.clear();
        }
        synchronized (PRECOMPUTED_LOCK) {
            PRECOMPUTED_CACHE.clear();
            METRICS_SNAPSHOT_CACHE.clear();
            lastWarmedMetricsKey = "";
        }
        ParagraphGeometryCache.clear();
    }

    public static int cacheSizeForTest() {
        synchronized (CACHE_LOCK) {
            return CACHE.size();
        }
    }

    public static int plainCacheSizeForTest() {
        synchronized (CACHE_LOCK) {
            return PLAIN_LH_CACHE.size();
        }
    }
    public static Built format(String raw, List<InlineSpan> spans, NativeTheme theme) {
        int lhPx = theme != null
            ? computeLineHeightPx(theme, theme.bodySp, cssLineHeightRatio(theme.useSerif))
            : 0;
        return format(raw, spans, theme, lhPx, theme != null && theme.useSerif, true);
    }

    public static Built format(String raw, List<InlineSpan> spans, NativeTheme theme, int lineHeightPx, boolean useSerif) {
        return format(raw, spans, theme, lineHeightPx, useSerif, true);
    }

    public static Built format(
        String raw, List<InlineSpan> spans, NativeTheme theme, int lineHeightPx, boolean useSerif, boolean cacheable
    ) {
        String s = raw == null ? "" : ParagraphGeometry.sanitizeCombiningFlood(raw);
        boolean hasSpans = spans != null && !spans.isEmpty();
        boolean hasParaBreak = !s.isEmpty() && s.indexOf("\n\n") >= 0;
        if (s.isEmpty() || (!hasSpans && lineHeightPx <= 0 && !hasParaBreak)) {
            return new Built(s, EMPTY_RANGES, List.of());
        }
        int paraGapPx = (lineHeightPx > 0 && hasParaBreak && theme != null) ? theme.dp(10) : 0;
        PlainLhKey plainKey = (cacheable && !hasSpans && lineHeightPx > 0 && s.length() <= MAX_CACHEABLE_TEXT_LEN)
            ? new PlainLhKey(s, lineHeightPx, paraGapPx)
            : null;
        if (plainKey != null) {
            synchronized (CACHE_LOCK) {
                Built hit = PLAIN_LH_CACHE.get(plainKey);
                if (hit != null) return hit;
            }
        }
        boolean baseCacheable = cacheable && shouldCache(s, spans) && theme != null;
        float codePadHPx = (theme != null && theme.density > 0f) ? theme.dpF(ParagraphGeometry.inlineCodePadHDp()) : 0f;
        AltFormatKey cacheKey = baseCacheable
            ? new AltFormatKey(new FormatKey(s, spans, theme.inlineCodeFg, theme.tokens.toolColor, theme.fg),
                lineHeightPx, useSerif, NativeFontLoader.activeFontTag(), theme.accent, Math.round(codePadHPx * 10f))
            : null;
        if (cacheKey != null) {
            synchronized (CACHE_LOCK) {
                Built hit = CACHE.get(cacheKey);
                if (hit != null) return hit;
            }
        }

        SpannableStringBuilder sb = new SpannableStringBuilder(s);
        int len = s.length();
        List<Integer> codeList = null;
        List<InlineSpan> links = null;
        float codeRel = inlineCodeRelativeSize(useSerif);

        if (hasSpans) for (InlineSpan sp : spans) {
            int st = Math.max(0, Math.min(len, sp.start()));
            int en = Math.max(st, Math.min(len, sp.end()));
            if (en <= st) continue;
            switch (sp.kind()) {
                case "bold" -> {
                    Typeface boldTf = theme != null ? (useSerif ? theme.readBoldTypeface : theme.uiBoldTypeface) : null;
                    int strongCol = theme != null ? theme.tokens.rules.strongTextInk(theme.dark) : 0;
                    sb.setSpan(
                        boldTf != null
                            ? new RichTextSpans.CustomTypefaceSpan(boldTf, theme.fg, strongCol, true)
                            : new StyleSpan(Typeface.BOLD),
                        st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                case "italic" -> sb.setSpan(new StyleSpan(Typeface.ITALIC), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                case "bold_italic" -> sb.setSpan(new StyleSpan(Typeface.BOLD_ITALIC), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                case "strike" -> sb.setSpan(new StrikethroughSpan(), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                case "code" -> {
                    String codeText = s.substring(st, en);
                    boolean localPath = theme != null && isLocalPathCode(codeText);
                    boolean boldCode = RichTextSpans.isSpanBold(spans, st, en);
                    int linkCol = RichTextSpans.enclosingLinkColor(spans, st, en, theme);
                    int fgCol = linkCol != 0 ? linkCol : (localPath ? theme.accent
                        : (theme != null ? (boldCode ? theme.tokens.rules.strongTextInk(theme.dark) : theme.inlineCodeFg) : 0));
                    if (codePadHPx > 0f) {
                        int firstEnd = Math.min(en, Character.offsetByCodePoints(s, st, 1));
                        if (firstEnd >= en) {
                            sb.setSpan(new RichTextSpans.CodeEdgePadSpan(theme.monoTypeface, codeRel, fgCol, boldCode, codePadHPx, codePadHPx),
                                st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        } else {
                            int lastStart = Math.max(firstEnd, Character.offsetByCodePoints(s, en, -1));
                            sb.setSpan(new RichTextSpans.CodeEdgePadSpan(theme.monoTypeface, codeRel, fgCol, boldCode, codePadHPx, 0f),
                                st, firstEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                            if (lastStart > firstEnd) {
                                sb.setSpan(new RichTextSpans.InlineCodeSpan(theme.monoTypeface, codeRel, fgCol, true, boldCode),
                                    firstEnd, lastStart, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                            sb.setSpan(new RichTextSpans.CodeEdgePadSpan(theme.monoTypeface, codeRel, fgCol, boldCode, 0f, codePadHPx),
                                lastStart, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                    } else if (theme != null && theme.monoTypeface != null) {
                        sb.setSpan(new RichTextSpans.InlineCodeSpan(theme.monoTypeface, codeRel, fgCol, true, boldCode),
                            st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    } else {
                        sb.setSpan(new TypefaceSpan("monospace"), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        sb.setSpan(new RelativeSizeSpan(codeRel), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        if (theme != null) sb.setSpan(new ForegroundColorSpan(fgCol), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    if (localPath) {
                        if (links == null) links = new ArrayList<>(4);
                        links.add(new InlineSpan(st, en, "link", codeText));
                    }
                    if (codeList == null) codeList = new ArrayList<>(8);
                    codeList.add(st);
                    codeList.add(en);
                }
                case "link" -> {
                    if (theme != null) {
                        boolean fpath = isFilePathLink(sp.arg());
                        sb.setSpan(fpath ? new ForegroundColorSpan(theme.accent) : new ForegroundColorSpan(theme.tokens.toolColor),
                            st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    if (links == null) links = new ArrayList<>(4);
                    links.add(new InlineSpan(st, en, "link", sp.arg()));
                }
                case "math" -> {
                    sb.setSpan(new TypefaceSpan("serif"), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (theme != null) {
                        sb.setSpan(new ForegroundColorSpan(theme.fg), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
                case "sup" -> {
                    sb.setSpan(new SuperscriptSpan(), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    sb.setSpan(new RelativeSizeSpan(0.75f), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                case "sub" -> {
                    sb.setSpan(new SubscriptSpan(), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    sb.setSpan(new RelativeSizeSpan(0.75f), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                default -> { /* 未知行内 span 静默忽略，保正文可读 */ }
            }
        }

        if (lineHeightPx > 0) {
            sb.setSpan(new RichTextSpans.FixedLineHeightSpan(lineHeightPx, paraGapPx), 0, len, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else if (hasParaBreak) {
            for (int pos = s.indexOf("\n\n"); pos >= 0 && pos + 2 <= len; pos = s.indexOf("\n\n", pos + 2)) {
                sb.setSpan(new RelativeSizeSpan(0.38f), pos + 1, pos + 2, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }

        int[] ranges;
        if (codeList == null || codeList.isEmpty()) {
            ranges = EMPTY_RANGES;
        } else {
            ranges = new int[codeList.size()];
            for (int i = 0; i < codeList.size(); i++) ranges[i] = codeList.get(i);
        }
        List<InlineSpan> immutableLinks = links == null ? List.of() : List.copyOf(links);
        Built built = new Built(new SpannedString(sb), ranges, immutableLinks);
        if (cacheKey != null) {
            synchronized (CACHE_LOCK) {
                CACHE.put(cacheKey, built);
            }
        } else if (plainKey != null) {
            synchronized (CACHE_LOCK) {
                PLAIN_LH_CACHE.put(plainKey, built);
            }
        }
        return built;
    }

    /** 主动从主题预登记全部 7 组 TextMetricsParams（按排版指纹去重，纯换色/深浅切换 0 开销跳过）。 */
    public static void warmMetricsFromTheme(Context ctx, NativeTheme theme) {
        if (ctx == null || theme == null || Build.VERSION.SDK_INT < 28) return;
        String mKey = theme.useSerif + "|" + NativeFontLoader.activeFontTag() + "|" + theme.bodySp
            + "|" + theme.fontScale + "|" + theme.density + "|" + theme.scaledDensity;
        if (mKey.equals(lastWarmedMetricsKey) && METRICS_PARAMS.get(STYLE_BODY) != null) return;
        Object[] cached;
        synchronized (METRICS_SNAPSHOT_CACHE) { cached = METRICS_SNAPSHOT_CACHE.get(mKey); }
        if (cached != null && cached.length == STYLE_COUNT) {
            for (int i = 0; i < STYLE_COUNT; i++) registerMetricsParams(i, cached[i]);
            lastWarmedMetricsKey = mKey;
            return;
        }
        try {
            Object[] snap = new Object[STYLE_COUNT];
            ParagraphTextView probe = new ParagraphTextView(ctx);
            probe.setIncludeFontPadding(false);
            ParagraphBindHelper.applyCssLineBase(probe);
            float readLs = NativeFontLoader.readLetterSpacing(theme.useSerif);
            probe.setTypeface(theme.readTypeface, Typeface.NORMAL);
            probe.setLetterSpacing(readLs);
            probe.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(theme.bodySp));
            snap[STYLE_BODY] = probe.getTextMetricsParams();
            probe.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(UserBubbleHelper.textSizeSpForParagraph(theme, "quote", 0)));
            snap[STYLE_QUOTE] = probe.getTextMetricsParams();
            probe.setTypeface(theme.readBoldTypeface, Typeface.NORMAL);
            for (int lv = 1; lv <= 4; lv++) {
                probe.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(UserBubbleHelper.textSizeSpForParagraph(theme, "heading", lv)));
                snap[metricsStyleKeyForParagraph("assistant", "heading", lv)] = probe.getTextMetricsParams();
            }
            probe.setTypeface(theme.uiTypeface, Typeface.NORMAL);
            probe.setLetterSpacing(0f);
            probe.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.bodySp * NativeFontLoader.uiFontSizeAdjust());
            snap[STYLE_USER_BODY] = probe.getTextMetricsParams();
            for (int i = 0; i < STYLE_COUNT; i++) registerMetricsParams(i, snap[i]);
            synchronized (METRICS_SNAPSHOT_CACHE) { METRICS_SNAPSHOT_CACHE.put(mKey, snap); }
            lastWarmedMetricsKey = mKey;
        } catch (Throwable ignored) {
            // 非 UI 环境或定制 ROM 构造探针异常时保持原有懒登记路径
        }
    }

    /** 后台线程预热富文本 Span 缓存、代码块高亮与 PrecomputedText（锁外执行 PrecomputedText.create）。 */
    public static void prewarmBlocks(List<UiBlock> blocks, NativeTheme theme) {
        if (blocks == null || blocks.isEmpty() || theme == null) return;
        for (int i = 0, n = blocks.size(); i < n; i++) {
            UiBlock b = blocks.get(i);
            if (b instanceof ParagraphBlock pb) {
                prewarmParagraph(pb, theme);
            } else if (b instanceof UserBubbleClusterBlock ubc) {
                for (ParagraphBlock pb : ubc.items()) prewarmParagraph(pb, theme);
            } else if (b instanceof MsgProseBlock mp) {
                Built built = format(mp.text(), mp.spans(), theme);
                prewarmPrecomputed(built.text(), STYLE_BODY);
            } else if (b instanceof CodeBlock cb) {
                CodeBlockView.prewarmBlock(cb, theme);
            }
        }
    }

    private static void prewarmParagraph(ParagraphBlock pb, NativeTheme theme) {
        boolean isUser = "user".equals(pb.role());
        String variant = pb.variant();
        boolean useRead = !isUser || "quote".equals(variant);
        float cssSp = (isUser && !"quote".equals(variant))
            ? theme.bodySp
            : UserBubbleHelper.textSizeSpForParagraph(theme, variant, pb.level());
        float lhRatio = "heading".equals(variant)
            ? 1.35f
            : cssLineHeightRatio(useRead && theme.useSerif);
        int lhPx = computeLineHeightPx(theme, cssSp, lhRatio);
        Built built = format(pb.text(), pb.spans(), theme, lhPx, useRead && theme.useSerif);
        int sk = metricsStyleKeyForParagraph(pb.role(), variant, pb.level());
        prewarmPrecomputed(built.text(), sk);
    }

    private static void prewarmPrecomputed(CharSequence text, int styleKey) {
        if (Build.VERSION.SDK_INT < 28 || !shouldPrecompute(text)) return;
        Object params = METRICS_PARAMS.get(styleKey);
        if (!(params instanceof PrecomputedText.Params p)) return;
        PrecomputedKey key = new PrecomputedKey(text, p);
        synchronized (PRECOMPUTED_LOCK) {
            if (PRECOMPUTED_CACHE.get(key) != null) return;
        }
        try {
            PrecomputedText pt = PrecomputedText.create(text, p);
            synchronized (PRECOMPUTED_LOCK) {
                PRECOMPUTED_CACHE.put(key, pt);
            }
        } catch (Throwable ignored) {
            // 预热异常时静默退回普通排版，避免影响后台预热流程
        }
    }

    /** 单次直绑富文本到 ParagraphTextView，绝不在已显示控件上异步回写第二次 setText。 */
    public static void bindToView(ParagraphTextView tv, Built built, Runnable onCrash) {
        Object params = Build.VERSION.SDK_INT >= 28 ? tv.getTextMetricsParams() : null;
        bindToView(tv, built, params, onCrash);
    }

    /** 单次直绑富文本（复用调用方缓存的 TextMetricsParams 命中 PrecomputedText 缓存）。 */
    public static void bindToView(ParagraphTextView tv, Built built, Object metricsParams, Runnable onCrash) {
        bindToView(tv, built, metricsParams, onCrash, null, false);
    }

    /** 单次直绑富文本并同步写入链接表（零二次几何重建）。 */
    public static void bindToView(
        ParagraphTextView tv, Built built, Object metricsParams, Runnable onCrash, java.util.function.Consumer<String> onLinkClick
    ) {
        bindToView(tv, built, metricsParams, onCrash, onLinkClick, true);
    }

    private static void bindToView(
        ParagraphTextView tv, Built built, Object metricsParams, Runnable onCrash,
        java.util.function.Consumer<String> onLinkClick, boolean withLinks
    ) {
        tv.nextBindGen();
        Object precomputed = null;
        if (Build.VERSION.SDK_INT >= 28 && metricsParams != null && shouldPrecompute(built.text())) {
            PrecomputedKey key = new PrecomputedKey(built.text(), metricsParams);
            synchronized (PRECOMPUTED_LOCK) {
                precomputed = PRECOMPUTED_CACHE.get(key);
            }
        }
        tv.setFormattedRichContent(built, precomputed, onLinkClick, withLinks);
    }

    /** 流式揭示瞬态前缀直绑：跳过 PrecomputedText 缓存锁与几何缓存写入，避免冲刷已落定历史块。 */
    public static void bindToViewStreaming(
        ParagraphTextView tv, Built built, java.util.function.Consumer<String> onLinkClick
    ) {
        tv.nextBindGen();
        tv.setStreamingRichContent(built, onLinkClick);
    }
}
