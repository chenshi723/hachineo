package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Layout;
import android.text.PrecomputedText;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.LineHeightSpan;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.TextView;

import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 144Hz 零 GC 富文本段控件（严格遵循规格 §2.4.1 / §2.4.2 与护栏 2）：
 * - 行内代码圆角底框、跨块选字高亮与链接下划线均在 onLayout() 经 ParagraphGeometry 纯行几何
 *   拍平为原始 float[]（天然兼容 BiDi 混排与 minSdk 26，零 Region/Path 栅格化与 API 34+ PathIterator）；
 * - onDraw() 仅跑原始下标循环绘制，全程 0 对象分配；
 * - PrecomputedText 严格守卫 SDK_INT >= 28 且 getParams().equals(getTextMetricsParams())；
 * - 严禁调用 setTextIsSelectable，链接点击走轻量坐标命中，不劫持 RecyclerView 快甩手势。
 */
public final class ParagraphTextView extends TextView {
    private static final int[] EMPTY_RANGES = new int[0];

    private final Paint linkUnderlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ParagraphCanvasHelper canvasHelper;

    private int[] codeRanges = EMPTY_RANGES;
    private int selStart = -1;
    private int selEnd = -1;
    private boolean geometryDirty = true;
    private int bindBatchDepth;
    private boolean pendingBatchInvalidate;
    private int lastLayoutWidth = -1;
    private int lastLayoutHeight = -1;
    private long bindGen;
    private NativeTheme boundTheme;
    private CharSequence lastBoundSource;
    private CharSequence cacheSourceText;
    private boolean cacheSourceTrusted;
    private boolean inRichSetText;

    private List<InlineSpan> linkSpans = List.of();
    private Consumer<String> onLinkClick;
    private Runnable onRenderCrash;

    private float downX, downY;
    private boolean hasDownPos;
    private long downAt;
    private boolean trackingTap;
    private final int touchSlop;

    public ParagraphTextView(Context ctx) {
        super(ctx);
        this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        float density = ctx.getResources().getDisplayMetrics().density;
        this.canvasHelper = new ParagraphCanvasHelper(density);
        linkUnderlinePaint.setStyle(Paint.Style.STROKE);
        linkUnderlinePaint.setStrokeCap(Paint.Cap.BUTT);
        linkUnderlinePaint.setStrokeWidth(canvasHelper.defaultLinkStrokePx());
        setIncludeFontPadding(false);
        if (Build.VERSION.SDK_INT >= 23) {
            setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
            setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        }
    }

    public static void clearCache() {
        ParagraphGeometryCache.clear();
    }

    public long nextBindGen() {
        return ++bindGen;
    }

    public void applyTheme(NativeTheme theme) {
        if (theme == null || boundTheme == theme) return;
        NativeTheme prev = boundTheme;
        boundTheme = theme;
        boolean sameGeo = prev != null
            && prev.useSerif == theme.useSerif
            && prev.uiTypeface == theme.uiTypeface
            && prev.readTypeface == theme.readTypeface
            && Float.compare(prev.bodySp, theme.bodySp) == 0
            && Float.compare(prev.fontScale, theme.fontScale) == 0
            && Float.compare(prev.density, theme.density) == 0
            && Float.compare(prev.tokens.rules.inlineCodeCornerDp(), theme.tokens.rules.inlineCodeCornerDp()) == 0;
        float linkStrokePx = canvasHelper.applyTheme(theme);
        linkUnderlinePaint.setColor(theme.tokens.toolColor);
        linkUnderlinePaint.setAlpha(0x66);
        linkUnderlinePaint.setStrokeWidth(linkStrokePx);
        if (!sameGeo) {
            lastBoundSource = null;
            geometryDirty = true;
        } else {
            invalidate();
        }
    }

    public void setInUserBubble(boolean inUserBubble) {
        if (canvasHelper.setInUserBubble(inUserBubble)) {
            invalidate();
        }
    }

    @Override
    public void setText(CharSequence text, BufferType type) {
        hasDownPos = false;
        if (!inRichSetText) {
            cacheSourceText = null;
            cacheSourceTrusted = false;
            lastBoundSource = null;
        }
        super.setText(text, type);
    }

    @Override
    public void setPadding(int left, int top, int right, int bottom) {
        super.setPadding(left, top, right, bottom);
    }

    @Override
    public void setTextSize(int unit, float size) {
        float prev = getTextSize();
        super.setTextSize(unit, size);
        if (getTextSize() != prev) {
            geometryDirty = true;
            lastBoundSource = null;
        }
    }

    @Override
    public void setTypeface(Typeface tf) {
        Typeface prev = getTypeface();
        super.setTypeface(tf);
        if (!Objects.equals(getTypeface(), prev)) {
            geometryDirty = true;
            lastBoundSource = null;
        }
    }

    @Override
    public void setTypeface(Typeface tf, int style) {
        Typeface prev = getTypeface();
        if (tf != null && tf == prev && style == Typeface.NORMAL && !getPaint().isFakeBoldText() && getPaint().getTextSkewX() == 0f) {
            return;
        }
        super.setTypeface(tf, style);
        if (!Objects.equals(getTypeface(), prev)) {
            geometryDirty = true;
            lastBoundSource = null;
        }
    }

    public void setOnRenderCrash(Runnable r) {
        this.onRenderCrash = r;
    }

    /** 合并同次绑定的正文/链接/选区写入，延迟到 endBindBatch 时按最终状态仅重建一次几何。 */
    public void beginBindBatch() {
        bindBatchDepth++;
    }

    public void endBindBatch() {
        if (bindBatchDepth <= 0) return;
        bindBatchDepth--;
        if (bindBatchDepth == 0) {
            boolean inv = pendingBatchInvalidate;
            pendingBatchInvalidate = false;
            if (geometryDirty && getLayout() != null && !isLayoutRequested()) {
                safeRebuildGeometry(inv);
            }
        }
    }

    private void maybeRebuildGeometry(boolean doInvalidate) {
        if (bindBatchDepth > 0) {
            if (doInvalidate) pendingBatchInvalidate = true;
            return;
        }
        if (geometryDirty && getLayout() != null && !isLayoutRequested()) {
            safeRebuildGeometry(doInvalidate);
        }
    }

    public void setLinkHandler(List<InlineSpan> links, Consumer<String> onClick) {
        this.onLinkClick = onClick;
        List<InlineSpan> nextLinks = links == null ? List.of() : links;
        if (!this.linkSpans.equals(nextLinks)) {
            this.linkSpans = nextLinks;
            geometryDirty = true;
            maybeRebuildGeometry(true);
        }
    }

    public void setSelectionRange(int start, int end) {
        int ns = start < 0 || end <= start ? -1 : start;
        int ne = ns < 0 ? -1 : end;
        if (ns == selStart && ne == selEnd) return;
        selStart = ns;
        selEnd = ne;
        geometryDirty = true;
        maybeRebuildGeometry(true);
    }

    /** 严守 SDK>=28 与 TextMetricsParams 一致性后再落 PrecomputedText，避免主线程抛 IllegalArgumentException。 */
    public void setRichContent(CharSequence text, int[] ranges, Object precomputed) {
        setRichContent(text, ranges, precomputed, null, null, false, false);
    }

    /** 合并写入富文本、胶囊区间与链接表，避免同次绑定触发二次 rebuildGeometry。 */
    public void setRichContent(
        CharSequence text, int[] ranges, Object precomputed, List<InlineSpan> links, Consumer<String> onClick
    ) {
        setRichContent(text, ranges, precomputed, links, onClick, true, false);
    }

    /** 仅同包 RichTextFormatter.bindToView 调用：标记来源文本由项目 formatter 产出以允许进入几何缓存白名单校验。 */
    void setFormattedRichContent(
        RichTextFormatter.Built built, Object precomputed, Consumer<String> onClick, boolean updateLinks
    ) {
        setRichContent(built.text(), built.codeRanges(), precomputed, built.linkSpans(), onClick, updateLinks, true);
    }

    /** 仅同包 RichTextFormatter.bindToViewStreaming 调用：流式瞬态前缀直绑，不写入 ParagraphGeometryCache。 */
    void setStreamingRichContent(RichTextFormatter.Built built, Consumer<String> onClick) {
        setRichContent(built.text(), built.codeRanges(), null, built.linkSpans(), onClick, true, false);
    }

    private void setRichContent(
        CharSequence text, int[] ranges, Object precomputed, List<InlineSpan> links,
        Consumer<String> onClick, boolean updateLinks, boolean trustedSource
    ) {
        if (updateLinks) {
            this.onLinkClick = onClick;
            List<InlineSpan> nextLinks = links == null ? List.of() : links;
            if (!this.linkSpans.equals(nextLinks)) {
                this.linkSpans = nextLinks;
                this.geometryDirty = true;
            }
        }
        int[] nextRanges = ranges == null ? EMPTY_RANGES : ranges;
        boolean samePrecomputed = precomputed != null && lastBoundSource == precomputed
            && getText() != null && Arrays.equals(this.codeRanges, nextRanges);
        boolean samePlain = precomputed == null && text != null && getText() != null
            && (lastBoundSource == text
                || (text instanceof String str && lastBoundSource instanceof String prevStr && str.equals(prevStr))
                || isSameLineHeightOnlySpanned(lastBoundSource, text))
            && Arrays.equals(this.codeRanges, nextRanges);
        if (samePrecomputed || samePlain) {
            if (trustedSource) {
                this.cacheSourceText = text;
                this.cacheSourceTrusted = true;
            }
            if (geometryDirty) maybeRebuildGeometry(true);
            return;
        }

        this.codeRanges = nextRanges;
        this.geometryDirty = true;
        this.canvasHelper.clearCounts();
        this.cacheSourceText = trustedSource ? text : null;
        this.cacheSourceTrusted = trustedSource;
        this.inRichSetText = true;
        try {
            if (Build.VERSION.SDK_INT >= 28 && precomputed instanceof PrecomputedText pt
                    && pt.getParams().equals(getTextMetricsParams())) {
                setText(pt);
                this.lastBoundSource = pt;
            } else {
                setText(text);
                this.lastBoundSource = text;
            }
        } finally {
            this.inRichSetText = false;
        }
        maybeRebuildGeometry(false);
    }

    private static boolean isSameLineHeightOnlySpanned(CharSequence prev, CharSequence next) {
        if (!(prev instanceof Spanned sp) || !(next instanceof Spanned sn)) return false;
        if (sp.length() != sn.length() || !TextUtils.equals(sp, sn)) return false;
        Object[] pSpans = sp.getSpans(0, sp.length(), Object.class);
        Object[] nSpans = sn.getSpans(0, sn.length(), Object.class);
        return pSpans != null && nSpans != null && pSpans.length == 1 && nSpans.length == 1
            && pSpans[0] instanceof LineHeightSpan && pSpans[0].equals(nSpans[0]);
    }

    /** 根据屏幕局部坐标换算 UTF-16 字符偏移（供跨块鼠/笔选字控制器使用）。 */
    public int charOffsetAt(float viewX, float viewY) {
        Layout layout = getLayout();
        if (layout == null || getText().length() == 0) return -1;
        float x = Math.max(0f, viewX - getTotalPaddingLeft() + getScrollX());
        float y = Math.max(0f, viewY - getTotalPaddingTop() + getScrollY());
        int line = layout.getLineForVertical(Math.round(y));
        return layout.getOffsetForHorizontal(line, x);
    }

    /** 返回最近一次按下位置对应的 UTF-16 字符偏移（供长按段落锚点定位使用，零滑动开销）。 */
    public int lastTouchCharOffset() {
        return hasDownPos ? charOffsetAt(downX, downY) : -1;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        int w = right - left;
        int h = bottom - top;
        if (changed || geometryDirty || w != lastLayoutWidth || h != lastLayoutHeight) {
            lastLayoutWidth = w;
            lastLayoutHeight = h;
            safeRebuildGeometry(false);
        }
    }

    private void safeRebuildGeometry(boolean doInvalidate) {
        try {
            rebuildGeometry();
            if (doInvalidate) invalidate();
        } catch (Throwable t) {
            canvasHelper.clearCounts();
            if (onRenderCrash != null) onRenderCrash.run();
        }
    }

    /** 纯 JVM 可测几何计算守卫：仅当存在行内代码胶囊、选区或有效链接时才执行几何计算。 */
    public static boolean needsGeometryPass(int[] codeRanges, int selStart, int selEnd, List<InlineSpan> linkSpans) {
        if (codeRanges != null && codeRanges.length >= 2) return true;
        if (selEnd > selStart && selStart >= 0) return true;
        if (linkSpans != null) {
            for (int i = 0, n = linkSpans.size(); i < n; i++) {
                InlineSpan sp = linkSpans.get(i);
                if (sp != null && "link".equals(sp.kind()) && sp.end() > sp.start()) return true;
            }
        }
        return false;
    }

    private void rebuildGeometry() {
        geometryDirty = false;
        float padL = getTotalPaddingLeft() - getScrollX();
        float padT = getTotalPaddingTop() - getScrollY();
        canvasHelper.rebuild(
            this, getLayout(), getText(), cacheSourceText, cacheSourceTrusted,
            getPaint(), padL, padT, getHeight(), codeRanges, selStart, selEnd, linkSpans
        );
    }

    /**
     * 纯 JVM 可测链接下划线 Y 坐标计算：基线下方偏移并对末行（includeFontPadding=false）做防裁切钳位。
     */
    public static float computeLinkUnderlineY(int baseline, int lineBottom, int descent, float minOffsetPx, float strokeWidthPx) {
        return ParagraphGeometry.computeLinkUnderlineY(baseline, lineBottom, descent, minOffsetPx, strokeWidthPx);
    }

    /**
     * 纯 JVM 可测行内代码胶囊防重叠裁剪：对同行（垂直重叠 > 1px）相邻胶囊按中点对分保留 minGapPx 间距。
     */
    public static void resolvePillOverlaps(float[] rects, int floatCount, float minGapPx) {
        if (rects == null || floatCount < 8) return;
        int limit = Math.min(floatCount, rects.length) & ~3;
        float gap = Math.max(0f, minGapPx);
        for (int i = 0; i < limit; i += 4) {
            for (int j = i + 4; j < limit; j += 4) {
                float overlapTop = Math.max(rects[i + 1], rects[j + 1]);
                float overlapBot = Math.min(rects[i + 3], rects[j + 3]);
                if (overlapBot <= overlapTop + 1f) continue;

                float midI = (rects[i] + rects[i + 2]) * 0.5f;
                float midJ = (rects[j] + rects[j + 2]) * 0.5f;
                int leftIdx = midI <= midJ ? i : j;
                int rightIdx = midI <= midJ ? j : i;

                if (rects[leftIdx + 2] > rects[rightIdx] - gap) {
                    float splitMid = (rects[leftIdx + 2] + rects[rightIdx]) * 0.5f;
                    float newRight = Math.max(rects[leftIdx] + 2f, splitMid - gap * 0.5f);
                    float newLeft = Math.min(rects[rightIdx + 2] - 2f, splitMid + gap * 0.5f);
                    rects[leftIdx + 2] = Math.min(rects[leftIdx + 2], newRight);
                    rects[rightIdx] = Math.max(rects[rightIdx], newLeft);
                }
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        try {
            canvasHelper.draw(canvas, linkUnderlinePaint);
            super.onDraw(canvas);
        } catch (Throwable t) {
            if (onRenderCrash != null) onRenderCrash.run();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int act = event.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            hasDownPos = true;
        }
        if (onLinkClick != null && !linkSpans.isEmpty()) {
            if (act == MotionEvent.ACTION_DOWN) {
                downAt = event.getEventTime();
                trackingTap = findLinkAt(downX, downY) != null;
            } else if (act == MotionEvent.ACTION_MOVE && trackingTap) {
                if (Math.hypot(event.getX() - downX, event.getY() - downY) > touchSlop) {
                    trackingTap = false;
                }
            } else if (act == MotionEvent.ACTION_UP && trackingTap) {
                trackingTap = false;
                if (event.getEventTime() - downAt < ViewConfiguration.getLongPressTimeout()) {
                    String url = findLinkAt(event.getX(), event.getY());
                    if (url != null) {
                        cancelLongPress();
                        setPressed(false);
                        onLinkClick.accept(url);
                        return true;
                    }
                }
            } else if (act == MotionEvent.ACTION_CANCEL) {
                trackingTap = false;
            }
        }
        return super.onTouchEvent(event);
    }

    private String findLinkAt(float x, float y) {
        Layout layout = getLayout();
        CharSequence txt = getText();
        if (layout == null || txt == null || txt.length() == 0) return null;
        float lx = x - getTotalPaddingLeft() + getScrollX();
        float ly = y - getTotalPaddingTop() + getScrollY();
        if (ly < 0f || ly > layout.getHeight()) return null;
        int line = layout.getLineForVertical(Math.round(ly));
        if (ly < layout.getLineTop(line) || ly > layout.getLineBottom(line)) return null;
        if (lx < layout.getLineLeft(line) || lx > layout.getLineRight(line)) return null;
        int off = layout.getOffsetForHorizontal(line, lx);
        if (off < 0) return null;
        for (InlineSpan sp : linkSpans) {
            if ("link".equals(sp.kind()) && off >= sp.start() && off < sp.end() && !sp.arg().isEmpty()) {
                return sp.arg();
            }
        }
        return null;
    }
}
