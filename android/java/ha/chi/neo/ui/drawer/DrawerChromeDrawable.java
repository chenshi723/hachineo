package ha.chi.neo.ui.drawer;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * 抽屉行与导航项自绘背景（取代 MATCH_PARENT activeBar 子视图，支持内绘 RTL 自适应起始色条）。
 */
final class DrawerChromeDrawable extends Drawable {
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stripePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private int fillColor = Color.TRANSPARENT;
    private float cornerRadiusPx;
    private int strokeWidthPx;
    private int strokeColor = Color.TRANSPARENT;
    private int stripeWidthPx;
    private int stripeColor = Color.TRANSPARENT;

    DrawerChromeDrawable() {
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        stripePaint.setStyle(Paint.Style.FILL);
    }

    void setStyle(
        int fillColor,
        float cornerRadiusPx,
        int strokeWidthPx,
        int strokeColor,
        int stripeWidthPx,
        int stripeColor
    ) {
        if (this.fillColor == fillColor
            && Float.compare(this.cornerRadiusPx, cornerRadiusPx) == 0
            && this.strokeWidthPx == strokeWidthPx
            && this.strokeColor == strokeColor
            && this.stripeWidthPx == stripeWidthPx
            && this.stripeColor == stripeColor) {
            return;
        }
        this.fillColor = fillColor;
        this.cornerRadiusPx = Math.max(0f, cornerRadiusPx);
        this.strokeWidthPx = Math.max(0, strokeWidthPx);
        this.strokeColor = strokeColor;
        this.stripeWidthPx = Math.max(0, stripeWidthPx);
        this.stripeColor = stripeColor;
        invalidateSelf();
    }

    @Override
    public boolean onLayoutDirectionChanged(int layoutDirection) {
        invalidateSelf();
        return true;
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (b.isEmpty()) return;

        if (Color.alpha(fillColor) != 0) {
            fillPaint.setColor(fillColor);
            if (cornerRadiusPx > 0f) {
                rect.set(b);
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint);
            } else {
                canvas.drawRect(b, fillPaint);
            }
        }

        if (strokeWidthPx > 0 && Color.alpha(strokeColor) != 0) {
            strokePaint.setColor(strokeColor);
            strokePaint.setStrokeWidth(strokeWidthPx);
            float half = strokeWidthPx * 0.5f;
            rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            if (cornerRadiusPx > 0f) {
                float r = Math.max(0f, cornerRadiusPx - half);
                canvas.drawRoundRect(rect, r, r, strokePaint);
            } else {
                canvas.drawRect(rect, strokePaint);
            }
        }

        if (stripeWidthPx > 0 && Color.alpha(stripeColor) != 0) {
            stripePaint.setColor(stripeColor);
            int sw = Math.min(stripeWidthPx, b.width());
            boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            if (rtl) {
                canvas.drawRect(b.right - sw, b.top, b.right, b.bottom, stripePaint);
            } else {
                canvas.drawRect(b.left, b.top, b.left + sw, b.bottom, stripePaint);
            }
        }
    }

    @Override
    public void setAlpha(int alpha) {
        fillPaint.setAlpha(alpha);
        strokePaint.setAlpha(alpha);
        stripePaint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        fillPaint.setColorFilter(colorFilter);
        strokePaint.setColorFilter(colorFilter);
        stripePaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
