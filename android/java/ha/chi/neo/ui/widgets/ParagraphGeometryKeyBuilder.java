package ha.chi.neo.ui.widgets;

import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.text.BoringLayout;
import android.text.Layout;
import android.text.SpannedString;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.SubscriptSpan;
import android.text.style.SuperscriptSpan;
import android.text.style.TypefaceSpan;
import android.widget.TextView;

import ha.chi.neo.ui.model.InlineSpan;

import java.util.List;

/**
 * Android 端段落几何缓存键构造与 Span 不可变精确类白名单核验（宁可少命中绝不错命中）：
 * - 仅接受 RichTextFormatter 产出且静态排版参数完全可枚举的 StaticLayout / BoringLayout；
 * - 凡带省略、变换、非零字间拉伸、两端对齐、行数裁切或未知/子类 Span 一律返回 false / -1 绕过。
 */
final class ParagraphGeometryKeyBuilder {
    private static final int METRIC_FLAGS_MASK =
        ~(Paint.UNDERLINE_TEXT_FLAG | Paint.STRIKE_THRU_TEXT_FLAG | Paint.DITHER_FLAG | Paint.FILTER_BITMAP_FLAG);

    private ParagraphGeometryKeyBuilder() {}

    static boolean populate(
        ParagraphGeometryCache.Key out, TextView tv, Layout layout, CharSequence txt, CharSequence sourceText,
        boolean trustedSource, TextPaint paint, int[] codeRanges, List<InlineSpan> linkSpans,
        boolean edgePadActive, boolean serifCtx, Typeface monoTypeface,
        float pillPadHPx, float pillPadVPx, float linkOffsetPx, float linkStrokePx
    ) {
        if (out == null || tv == null || layout == null || txt == null || paint == null) return false;
        if (!trustedSource || sourceText == null) return false;
        int len = sourceText.length();
        if (len <= 0 || len > ParagraphGeometryCache.MAX_TEXT_LEN || txt.length() != len) return false;
        boolean isStr = sourceText instanceof String;
        if (!isStr && !(sourceText instanceof SpannedString)) return false;
        CharSequence layoutText = layout.getText();
        if (layoutText == null || layoutText.length() != len) return false;
        int lineCount = layout.getLineCount();
        if (lineCount <= 0 || layout.getWidth() <= 0 || layout.getHeight() <= 0) return false;
        int layoutClassTag;
        if (layout instanceof StaticLayout) layoutClassTag = 0;
        else if (layout instanceof BoringLayout) layoutClassTag = 1;
        else return false;

        if (tv.getEllipsize() != null || tv.getTransformationMethod() != null) return false;
        int maxLines = tv.getMaxLines();
        if (maxLines != Integer.MAX_VALUE && lineCount >= maxLines) return false;
        if (layout.getEllipsisCount(lineCount - 1) > 0) return false;
        if (Build.VERSION.SDK_INT >= 26 && tv.getJustificationMode() != Layout.JUSTIFICATION_MODE_NONE) return false;
        if (Build.VERSION.SDK_INT >= 29 && paint.getWordSpacing() != 0f) return false;

        out.sourceText = sourceText;
        out.isString = isStr;
        out.textLen = len;
        out.spanCount = 0;
        out.codeRanges = codeRanges == null ? ParagraphGeometryCache.EMPTY_RANGES : codeRanges;
        out.linkSpans = linkSpans == null ? List.of() : linkSpans;

        out.layoutWidth = layout.getWidth();
        out.layoutHeight = layout.getHeight();
        out.lineCount = lineCount;
        out.layoutClassTag = layoutClassTag;
        out.alignment = layout.getAlignment();
        out.paraDir0 = layout.getParagraphDirection(0);
        out.spacingMultBits = ParagraphGeometryCache.floatBits(layout.getSpacingMultiplier());
        out.spacingAddBits = ParagraphGeometryCache.floatBits(layout.getSpacingAdd());

        out.includeFontPadding = tv.getIncludeFontPadding();
        out.fallbackLineSpacing = Build.VERSION.SDK_INT >= 28 && tv.isFallbackLineSpacing();
        out.breakStrategy = Build.VERSION.SDK_INT >= 23 ? tv.getBreakStrategy() : 0;
        out.hyphenationFrequency = Build.VERSION.SDK_INT >= 23 ? tv.getHyphenationFrequency() : 0;
        out.lineBreakStyle = Build.VERSION.SDK_INT >= 33 ? tv.getLineBreakStyle() : 0;
        out.lineBreakWordStyle = Build.VERSION.SDK_INT >= 33 ? tv.getLineBreakWordStyle() : 0;
        out.layoutDirection = tv.getLayoutDirection();
        out.textDirection = tv.getTextDirection();
        out.textDirHeuristic = Build.VERSION.SDK_INT >= 29 ? tv.getTextDirectionHeuristic() : null;
        out.gravity = tv.getGravity();

        out.typeface = paint.getTypeface();
        out.textSizeBits = ParagraphGeometryCache.floatBits(paint.getTextSize());
        out.letterSpacingBits = ParagraphGeometryCache.floatBits(paint.getLetterSpacing());
        out.textScaleXBits = ParagraphGeometryCache.floatBits(paint.getTextScaleX());
        out.textSkewXBits = ParagraphGeometryCache.floatBits(paint.getTextSkewX());
        out.metricFlags = paint.getFlags() & METRIC_FLAGS_MASK;
        out.hinting = paint.getHinting();
        out.densityBits = ParagraphGeometryCache.floatBits(paint.density);
        out.localesObj = Build.VERSION.SDK_INT >= 24 ? paint.getTextLocales() : paint.getTextLocale();
        out.fontFeatures = paint.getFontFeatureSettings();
        out.fontVariations = Build.VERSION.SDK_INT >= 26 ? paint.getFontVariationSettings() : null;

        out.edgePadActive = edgePadActive;
        out.serifCtx = serifCtx;
        out.monoTypeface = monoTypeface;
        out.pillPadHPxBits = ParagraphGeometryCache.floatBits(pillPadHPx);
        out.pillPadVPxBits = ParagraphGeometryCache.floatBits(pillPadVPx);
        out.linkOffsetPxBits = ParagraphGeometryCache.floatBits(linkOffsetPx);
        out.linkStrokePxBits = ParagraphGeometryCache.floatBits(linkStrokePx);
        out.computeHash();
        return true;
    }

    /** 精确类白名单核验 Span 不可变性（仅在未命中写回前执行）；发现任意未知或自定义子类即返回 -1 拒收。 */
    static int countAndVerifyImmutableSpans(CharSequence sourceText) {
        if (sourceText instanceof String) return 0;
        if (!(sourceText instanceof SpannedString sp)) return -1;
        Object[] spans = sp.getSpans(0, sp.length(), Object.class);
        if (spans == null || spans.length == 0) return 0;
        for (int i = 0; i < spans.length; i++) {
            Object o = spans[i];
            if (o == null) continue;
            Class<?> c = o.getClass();
            if (c == RichTextSpans.CustomTypefaceSpan.class
                || c == RichTextSpans.InlineCodeSpan.class
                || c == RichTextSpans.CodeEdgePadSpan.class
                || c == RichTextSpans.FixedLineHeightSpan.class
                || c == StyleSpan.class
                || c == RelativeSizeSpan.class
                || c == SuperscriptSpan.class
                || c == SubscriptSpan.class
                || c == ForegroundColorSpan.class
                || c == StrikethroughSpan.class) {
                continue;
            }
            if (c == TypefaceSpan.class) {
                TypefaceSpan ts = (TypefaceSpan) o;
                if (ts.getFamily() != null && (Build.VERSION.SDK_INT < 28 || ts.getTypeface() == null)) continue;
            }
            return -1;
        }
        return spans.length;
    }
}
