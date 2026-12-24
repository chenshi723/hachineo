package ha.chi.neo.ui.composer;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * 输入区专属实心错位阴影 + 边框背景 Drawable（遵循 MATRIX 无 ui/widgets 跨包依赖约束）。
 */
final class ComposerShadowDrawable extends Drawable {
    private int fillColor;
    private int borderColor;
    private int focusBorderColor;
    private boolean focused;
    private float borderWidthPx;
    private float cornerRadiusPx;
    private int shadowColor;
    private float shadowDxPx;
    private float shadowDyPx;
    private boolean configured;

    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF boxRect = new RectF();
    private final RectF shadowRect = new RectF();
    private final RectF strokeRect = new RectF();
    private int contentPadL, contentPadT, contentPadR, contentPadB;

    ComposerShadowDrawable() {
        shadowPaint.setStyle(Paint.Style.FILL);
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.SQUARE);
        strokePaint.setStrokeJoin(Paint.Join.MITER);
    }

    boolean configure(
        int fillColor,
        int borderColor,
        int focusBorderColor,
        boolean focused,
        float borderWidthPx,
        float cornerRadiusPx,
        int shadowColor,
        float shadowDxPx,
        float shadowDyPx
    ) {
        float bw = Math.max(0f, borderWidthPx);
        float cr = Math.max(0f, cornerRadiusPx);
        boolean changed = !configured
            || this.fillColor != fillColor
            || this.borderColor != borderColor
            || this.focusBorderColor != focusBorderColor
            || this.focused != focused
            || Float.compare(this.borderWidthPx, bw) != 0
            || Float.compare(this.cornerRadiusPx, cr) != 0
            || this.shadowColor != shadowColor
            || Float.compare(this.shadowDxPx, shadowDxPx) != 0
            || Float.compare(this.shadowDyPx, shadowDyPx) != 0;
        if (!changed) return false;
        this.configured = true;
        this.fillColor = fillColor;
        this.borderColor = borderColor;
        this.focusBorderColor = focusBorderColor;
        this.focused = focused;
        this.borderWidthPx = bw;
        this.cornerRadiusPx = cr;
        this.shadowColor = shadowColor;
        this.shadowDxPx = shadowDxPx;
        this.shadowDyPx = shadowDyPx;
        syncPaints();
        invalidateSelf();
        return true;
    }

    void setFocused(boolean focused) {
        if (this.focused == focused) return;
        this.focused = focused;
        syncPaints();
        invalidateSelf();
    }

    int shadowInsetLeftPx() { return (int) Math.ceil(Math.max(0f, -shadowDxPx)); }
    int shadowInsetTopPx() { return (int) Math.ceil(Math.max(0f, -shadowDyPx)); }
    int shadowInsetRightPx() { return (int) Math.ceil(Math.max(0f, shadowDxPx)); }
    int shadowInsetBottomPx() { return (int) Math.ceil(Math.max(0f, shadowDyPx)); }

    void applyPaddingTo(View view, int contentL, int contentT, int contentR, int contentB) {
        contentPadL = Math.max(0, contentL);
        contentPadT = Math.max(0, contentT);
        contentPadR = Math.max(0, contentR);
        contentPadB = Math.max(0, contentB);
        if (view != null) {
            view.setPadding(
                contentPadL + shadowInsetLeftPx(),
                contentPadT + shadowInsetTopPx(),
                contentPadR + shadowInsetRightPx(),
                contentPadB + shadowInsetBottomPx()
            );
        }
        invalidateSelf();
    }

    @Override
    public boolean getPadding(Rect padding) {
        if (padding == null) return false;
        padding.set(
            contentPadL + shadowInsetLeftPx(),
            contentPadT + shadowInsetTopPx(),
            contentPadR + shadowInsetRightPx(),
            contentPadB + shadowInsetBottomPx()
        );
        return true;
    }

    @Override
    public void getOutline(Outline outline) {
        Rect b = getBounds();
        if (b.isEmpty()) {
            outline.setEmpty();
            return;
        }
        int l = b.left + shadowInsetLeftPx();
        int t = b.top + shadowInsetTopPx();
        int r = Math.max(l, b.right - shadowInsetRightPx());
        int bt = Math.max(t, b.bottom - shadowInsetBottomPx());
        float maxR = Math.min((r - l) * 0.5f, (bt - t) * 0.5f);
        outline.setRoundRect(l, t, r, bt, Math.min(cornerRadiusPx, maxR));
    }

    private void syncPaints() {
        shadowPaint.setColor(shadowColor);
        fillPaint.setColor(fillColor);
        int activeBorder = (focused && focusBorderColor != 0) ? focusBorderColor : borderColor;
        strokePaint.setColor(activeBorder);
        strokePaint.setStrokeWidth(borderWidthPx);
    }

    @Override
    public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        if (bounds.isEmpty()) return;

        float sl = Math.max(0f, -shadowDxPx);
        float st = Math.max(0f, -shadowDyPx);
        float sr = Math.max(0f, shadowDxPx);
        float sb = Math.max(0f, shadowDyPx);

        float l = bounds.left + sl;
        float t = bounds.top + st;
        float r = bounds.right - sr;
        float b = bounds.bottom - sb;
        if (r <= l || b <= t) return;

        float maxR = Math.min((r - l) * 0.5f, (b - t) * 0.5f);
        float cr = Math.min(cornerRadiusPx, maxR);

        if ((shadowDxPx != 0f || shadowDyPx != 0f) && ((shadowColor >>> 24) != 0)) {
            shadowRect.set(l + shadowDxPx, t + shadowDyPx, r + shadowDxPx, b + shadowDyPx);
            if (cr > 0f) canvas.drawRoundRect(shadowRect, cr, cr, shadowPaint);
            else canvas.drawRect(shadowRect, shadowPaint);
        }

        boxRect.set(l, t, r, b);
        if (cr > 0f) canvas.drawRoundRect(boxRect, cr, cr, fillPaint);
        else canvas.drawRect(boxRect, fillPaint);

        if (borderWidthPx > 0f && ((strokePaint.getColor() >>> 24) != 0)) {
            float half = borderWidthPx * 0.5f;
            strokeRect.set(l + half, t + half, r - half, b - half);
            float innerR = Math.max(0f, cr - half);
            if (innerR > 0f) canvas.drawRoundRect(strokeRect, innerR, innerR, strokePaint);
            else canvas.drawRect(strokeRect, strokePaint);
        }
    }

    @Override
    public void setAlpha(int alpha) {
        shadowPaint.setAlpha(alpha);
        fillPaint.setAlpha(alpha);
        strokePaint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        shadowPaint.setColorFilter(colorFilter);
        fillPaint.setColorFilter(colorFilter);
        strokePaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
