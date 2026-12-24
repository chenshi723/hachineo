package ha.chi.neo.ui.shell;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

import ha.chi.neo.ui.theme.NativeTheme;

/**
 * 顶栏（#topbar）定制背景 Drawable：
 * - shise / zhuyue：0dp 无底边；
 * - native / qiusuo：1dp line 底边。
 */
final class TopbarChromeDrawable extends Drawable {
    private final Paint bgPaint = new Paint();
    private final Paint borderPaint = new Paint();

    private int bgColor;
    private int borderColor;
    private float borderHeightPx;

    TopbarChromeDrawable(NativeTheme theme) {
        bgPaint.setStyle(Paint.Style.FILL);
        borderPaint.setStyle(Paint.Style.FILL);
        applyTheme(theme);
    }

    void applyTheme(NativeTheme theme) {
        if (theme == null) return;
        this.bgColor = theme.bg;
        int borderDp = theme.tokens.rules.topbarBorderDp();
        this.borderColor = theme.tokens.border;
        this.borderHeightPx = borderDp <= 0 ? 0f : Math.max((float) borderDp, theme.dpF(borderDp));

        bgPaint.setColor(bgColor);
        borderPaint.setColor(borderColor);
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (b.isEmpty()) return;
        canvas.drawRect(b, bgPaint);

        if (borderHeightPx > 0f && ((borderColor >>> 24) != 0)) {
            canvas.drawRect(b.left, b.bottom - borderHeightPx, b.right, b.bottom, borderPaint);
        }
    }

    @Override
    public void setAlpha(int alpha) {
        bgPaint.setAlpha(alpha);
        borderPaint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        bgPaint.setColorFilter(colorFilter);
        borderPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.OPAQUE;
    }
}
