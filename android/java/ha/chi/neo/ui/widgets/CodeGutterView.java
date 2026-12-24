package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.Layout;
import android.view.View;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;

import java.util.Arrays;

/**
 * 1:1 跟随 codeView.getLayout() 基线的零 GC 粘滞行号槽（含 1dp 右竖线边框）。
 */
final class CodeGutterView extends View {
    private final TextView codeView;
    private final View scrollContainer;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint();
    private final Rect clipRect = new Rect();
    private int[] lineStarts = new int[0];
    private String[] lineLabels = new String[0];
    private int lineCount;
    private int cachedDigits;
    private int leftPadPx;
    private int rightPadPx;
    private int borderPx;
    private int desiredWidthPx;

    CodeGutterView(Context ctx, TextView codeView, NativeTheme theme) {
        this(ctx, codeView, null, theme);
    }

    CodeGutterView(Context ctx, TextView codeView, View scrollContainer, NativeTheme theme) {
        super(ctx);
        this.codeView = codeView;
        this.scrollContainer = scrollContainer;
        paint.setTypeface(theme.monoTypeface);
        paint.setTextSize(codeView.getTextSize());
        paint.setTextAlign(Paint.Align.RIGHT);
        paint.setColor(theme.codeLineNo);
        borderPaint.setStyle(Paint.Style.FILL);
        borderPaint.setColor(theme.tokens.border);
        leftPadPx = theme.dp(12);
        rightPadPx = theme.dp(8);
        borderPx = theme.borderPx(1f);
    }

    void applyTheme(NativeTheme theme, float textSizePx) {
        paint.setTypeface(theme.monoTypeface);
        paint.setTextSize(textSizePx);
        paint.setColor(theme.codeLineNo);
        borderPaint.setColor(theme.tokens.border);
        leftPadPx = theme.dp(12);
        rightPadPx = theme.dp(8);
        borderPx = theme.borderPx(1f);
        cachedDigits = 0;
        recomputeWidth(true);
        invalidate();
    }

    void setLines(int[] starts) {
        this.lineStarts = starts;
        this.lineCount = starts.length;
        if (lineLabels.length < lineCount) {
            int oldLen = lineLabels.length;
            lineLabels = Arrays.copyOf(lineLabels, lineCount);
            for (int i = oldLen; i < lineCount; i++) {
                lineLabels[i] = Integer.toString(i + 1);
            }
        }
        recomputeWidth(false);
        invalidate();
    }

    private static int digitCount(int n) {
        if (n < 10) return 1;
        if (n < 100) return 2;
        if (n < 1000) return 3;
        if (n < 10000) return 4;
        return 5;
    }

    private void recomputeWidth(boolean force) {
        int digits = lineCount > 0 ? digitCount(lineCount) : 0;
        if (!force && digits == cachedDigits && desiredWidthPx > 0) return;
        cachedDigits = digits;
        int labelW = lineCount > 0
            ? (int) Math.ceil(paint.measureText(lineLabels[lineCount - 1]))
            : 0;
        int nextW = leftPadPx + labelW + rightPadPx + borderPx;
        if (nextW != desiredWidthPx) {
            desiredWidthPx = nextW;
            requestLayout();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = resolveSize(desiredWidthPx, widthMeasureSpec);
        int hMode = MeasureSpec.getMode(heightMeasureSpec);
        int hSize = MeasureSpec.getSize(heightMeasureSpec);
        int codeH = codeView.getMeasuredHeight();
        if (scrollContainer != null) {
            codeH = Math.max(codeH, scrollContainer.getMeasuredHeight());
        }
        int h = hMode == MeasureSpec.EXACTLY ? hSize : Math.max(codeH, getSuggestedMinimumHeight());
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Layout layout = codeView.getLayout();
        if (layout == null || lineCount <= 0) return;
        boolean hasClip = canvas.getClipBounds(clipRect);
        int clipTop = hasClip ? clipRect.top : Integer.MIN_VALUE;
        int clipBot = hasClip ? clipRect.bottom : Integer.MAX_VALUE;
        int containerTop = (scrollContainer != null && scrollContainer.getParent() == getParent())
            ? scrollContainer.getTop() : 0;
        int yOffset = (containerTop + codeView.getTop() - getTop()) + codeView.getTotalPaddingTop();
        int layoutLineCount = layout.getLineCount();
        CharSequence txt = layout.getText();
        int textLen = txt == null ? 0 : txt.length();
        float x = getWidth() - rightPadPx - borderPx;
        for (int i = 0; i < lineCount; i++) {
            int start = lineStarts[i];
            if (start > textLen) start = textLen;
            int visLine = layout.getLineForOffset(start);
            if (visLine < 0 || visLine >= layoutLineCount) continue;
            int lineTop = yOffset + layout.getLineTop(visLine);
            int lineBot = yOffset + layout.getLineBottom(visLine);
            if (lineBot < clipTop) continue;
            if (lineTop > clipBot) break;
            float baselineY = yOffset + layout.getLineBaseline(visLine);
            canvas.drawText(lineLabels[i], x, baselineY, paint);
        }
        int w = getWidth();
        int h = getHeight();
        if (w > borderPx && h > 0) {
            canvas.drawRect(w - borderPx, 0f, w, h, borderPaint);
        }
    }
}
