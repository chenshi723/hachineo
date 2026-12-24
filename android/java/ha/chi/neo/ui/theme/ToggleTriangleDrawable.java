package ha.chi.neo.ui.theme;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * 零 GC 矢量等边折叠三角（▶ / ▼）：
 * 折叠与展开复用同一几何 Path 绕光学中心旋转 90°，彻底消除不同字体中 ▶ 与 ▼ 字形大小不一致的缺陷。
 */
public final class ToggleTriangleDrawable extends Drawable {
    public static final float BOX_DP = 10f;
    public static final float TOOL_SIDE_DP = 6.8f;
    public static final float THINK_SIDE_DP = 5.4f;
    private static final float SQRT3_OVER_2 = 0.8660254f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private float sidePx = -1f;
    private float builtSidePx = -1f;
    private int color;
    private boolean expanded;

    public ToggleTriangleDrawable() {
        paint.setStyle(Paint.Style.FILL);
    }

    public static float sideDp(boolean thinking) {
        return thinking ? THINK_SIDE_DP : TOOL_SIDE_DP;
    }

    public void configure(int color, float sidePx) {
        boolean changed = false;
        if (this.color != color) {
            this.color = color;
            paint.setColor(color);
            changed = true;
        }
        float clamped = Math.max(2f, sidePx);
        if (Math.abs(this.sidePx - clamped) > 0.05f) {
            this.sidePx = clamped;
            changed = true;
        }
        if (changed) invalidateSelf();
    }

    public void setExpanded(boolean expanded) {
        if (this.expanded == expanded) return;
        this.expanded = expanded;
        invalidateSelf();
    }

    public boolean isExpanded() {
        return expanded;
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (b.width() <= 0 || b.height() <= 0) return;
        float s = sidePx > 0f ? sidePx : Math.min(b.width(), b.height()) * 0.68f;
        if (Math.abs(s - builtSidePx) > 0.05f) {
            builtSidePx = s;
            float halfBase = s * 0.5f;
            float alt = s * SQRT3_OVER_2;
            float baseX = -alt * 0.45f;
            float tipX = alt * 0.55f;
            path.rewind();
            path.moveTo(baseX, -halfBase);
            path.lineTo(tipX, 0f);
            path.lineTo(baseX, halfBase);
            path.close();
        }
        float cx = b.exactCenterX();
        float cy = b.exactCenterY();
        boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        canvas.save();
        canvas.translate(cx, cy);
        if (expanded) {
            canvas.rotate(90f);
        } else if (rtl) {
            canvas.scale(-1f, 1f);
        }
        canvas.drawPath(path, paint);
        canvas.restore();
    }

    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
