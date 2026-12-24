package ha.chi.neo.ui.widgets;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.style.LineHeightSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;

import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.List;

/**
 * RichTextFormatter 零分配富文本度量/绘制 Span 集（字重颜色、行内代码 5dp 真实内边距占位与固定 CSS 行盒高度）。
 */
final class RichTextSpans {
    private RichTextSpans() {}

    static final class CustomTypefaceSpan extends MetricAffectingSpan {
        private final Typeface tf;
        private final int normalFg, strongFg;
        private final boolean applyStrong;

        CustomTypefaceSpan(Typeface tf) { this(tf, 0, 0, false); }
        CustomTypefaceSpan(Typeface tf, int normalFg, int strongFg, boolean applyStrong) {
            this.tf = tf; this.normalFg = normalFg; this.strongFg = strongFg; this.applyStrong = applyStrong;
        }
        @Override public void updateDrawState(TextPaint ds) {
            if (tf != null && ds.getTypeface() != tf) ds.setTypeface(tf);
            if (applyStrong && ds.getColor() == normalFg) ds.setColor(strongFg);
        }
        @Override public void updateMeasureState(TextPaint ds) { if (tf != null && ds.getTypeface() != tf) ds.setTypeface(tf); }
    }

    /** 合并行内代码字体、相对字号、加粗与前景色为单枚 Span（减少 3x TextLine/StaticLayout 样式切换）。 */
    static final class InlineCodeSpan extends MetricAffectingSpan {
        private final Typeface tf;
        private final float relSize;
        private final int color;
        private final boolean hasColor, bold;

        InlineCodeSpan(Typeface tf, float relSize, int color, boolean hasColor, boolean bold) {
            this.tf = tf; this.relSize = relSize; this.color = color; this.hasColor = hasColor; this.bold = bold;
        }
        @Override public void updateMeasureState(TextPaint ds) {
            if (tf != null && ds.getTypeface() != tf) ds.setTypeface(tf);
            ds.setTextSize(ds.getTextSize() * relSize);
            if (bold) ds.setFakeBoldText(true);
        }
        @Override public void updateDrawState(TextPaint ds) { updateMeasureState(ds); if (hasColor) ds.setColor(color); }
    }

    /** 为行内代码首尾字符注入精确 5dp 水平内边距真实占位（零文本偏移改动，长路径中间字符仍自然折行）。 */
    static final class CodeEdgePadSpan extends ReplacementSpan {
        private final Typeface tf;
        private final float relSize, leadPx, trailPx;
        private final int color;
        private final boolean bold;

        CodeEdgePadSpan(Typeface tf, float relSize, int color, boolean bold, float leadPx, float trailPx) {
            this.tf = tf; this.relSize = relSize; this.color = color;
            this.bold = bold; this.leadPx = leadPx; this.trailPx = trailPx;
        }
        @Override public int getSize(Paint p, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            return CodeEdgeMetricsCache.measureEdgeWidth(p, text, start, end, tf, relSize, bold, leadPx, trailPx);
        }
        @Override public void draw(Canvas c, CharSequence text, int start, int end, float x, int top, int y, int bot, Paint p) {
            CodeEdgeMetricsCache.drawEdgeText(c, text, start, end, x, y, p, tf, relSize, color, bold, leadPx);
        }
    }

    /** 固定 CSS 行盒高度（半行距上下均分，消除中文 CC Song 与纯等宽 CC Mono 行距忽大忽小）。 */
    static final class FixedLineHeightSpan implements LineHeightSpan {
        private final int targetPx, paraGapPx;
        FixedLineHeightSpan(int targetPx, int paraGapPx) { this.targetPx = targetPx; this.paraGapPx = paraGapPx; }

        @Override public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int v, Paint.FontMetricsInt fm) {
            if (paraGapPx > 0 && end - start == 1 && start >= 0 && start < text.length() && text.charAt(start) == '\n') {
                fm.ascent = -paraGapPx; fm.descent = 0; fm.top = -paraGapPx; fm.bottom = 0; return;
            }
            if (targetPx <= 0) return;
            int curH = fm.descent - fm.ascent;
            if (curH <= 0 || curH >= targetPx) return;
            int diff = targetPx - curH, addTop = diff / 2, addBot = diff - addTop;
            fm.ascent -= addTop; fm.descent += addBot;
            fm.top = Math.min(fm.top, fm.ascent); fm.bottom = Math.max(fm.bottom, fm.descent);
        }

        @Override public boolean equals(Object o) { return o instanceof FixedLineHeightSpan other && targetPx == other.targetPx && paraGapPx == other.paraGapPx; }
        @Override public int hashCode() { return 31 * targetPx + paraGapPx; }
    }

    static boolean isSpanBold(List<InlineSpan> spans, int st, int en) {
        for (int i = 0, n = spans.size(); i < n; i++) {
            InlineSpan s = spans.get(i);
            if (("bold".equals(s.kind()) || "bold_italic".equals(s.kind())) && s.start() <= st && s.end() >= en) return true;
        }
        return false;
    }

    static int enclosingLinkColor(List<InlineSpan> spans, int st, int en, NativeTheme theme) {
        if (theme == null) return 0;
        for (int i = 0, n = spans.size(); i < n; i++) {
            InlineSpan s = spans.get(i);
            if ("link".equals(s.kind()) && s.start() <= st && s.end() >= en) {
                return RichTextFormatter.isFilePathLink(s.arg()) ? theme.accent : theme.tokens.toolColor;
            }
        }
        return 0;
    }
}
