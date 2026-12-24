package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.theme.NativeTheme;

/**
 * 共享额度与水平进度细条（零 {@code onDraw} 对象分配，复用 {@link Paint} 与 {@link RectF}）：
 * <ul>
 *   <li>统一额度分档阈值：&lt;70 正常（{@link Tier#NORMAL}）、70–89 警告（{@link Tier#WARN}）、&ge;90 危急（{@link Tier#DANGER}）；</li>
 *   <li>显式区分 {@link WidthMode#MIN_VISIBLE}（非零极小占比保留 {@code h * 0.5f} 最小可见宽）与 {@link WidthMode#STRICT}（严格按比例绘制）；</li>
 *   <li>展示百分比（可超 100%）与绘制比例（夹断到 {@code [0, 1]}）严格分离；通用进度入口不强加额度语义。</li>
 * </ul>
 */
public final class QuotaMeter extends View {
    public static final int WARN_THRESHOLD = 70;
    public static final int DANGER_THRESHOLD = 90;

    public enum Tier { NORMAL, WARN, DANGER }

    public enum WidthMode {
        /** 严格按比例绘制（{@code w * fraction}）。 */
        STRICT,
        /** 非零极小占比保证 {@code h * 0.5f} 最小可见宽（并夹断至不超过轨道总宽）。 */
        MIN_VISIBLE
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private float fraction;
    private float cornerPx;
    private int trackColor;
    private int fillColor;
    private WidthMode widthMode;

    public QuotaMeter(Context ctx) {
        this(ctx, WidthMode.MIN_VISIBLE);
    }

    public QuotaMeter(Context ctx, WidthMode widthMode) {
        super(ctx);
        this.widthMode = widthMode == null ? WidthMode.MIN_VISIBLE : widthMode;
        paint.setStyle(Paint.Style.FILL);
    }

    /** 统一分档判定（0–69 NORMAL，70–89 WARN，90+ DANGER）。 */
    public static Tier tierForPercent(int usedPercent) {
        if (usedPercent >= DANGER_THRESHOLD) return Tier.DANGER;
        if (usedPercent >= WARN_THRESHOLD) return Tier.WARN;
        return Tier.NORMAL;
    }

    public static Tier tierForUsed(double usedPercent) {
        return tierForPercent(displayPercent(usedPercent));
    }

    public static Tier tierForWindow(UsageModels.QuotaWindow window) {
        return tierForPercent(displayPercent(window));
    }

    /** 展示用四舍五入百分比（负数/NaN/Infinity 归 0，大于 100 保留真实超额值）。 */
    public static int displayPercent(double usedPercent) {
        if (!Double.isFinite(usedPercent) || usedPercent <= 0.0) return 0;
        return (int) Math.round(usedPercent);
    }

    public static int displayPercent(UsageModels.QuotaWindow window) {
        return window == null ? 0 : Math.max(0, window.usedPercentRounded());
    }

    /** 绘制用比例夹断至 {@code [0f, 1f]}（NaN/Infinity/负数归 0）。 */
    public static float clampFraction(float fraction) {
        if (!Float.isFinite(fraction) || fraction <= 0f) return 0f;
        return Math.min(1f, fraction);
    }

    /** 由额度使用百分比计算绘制比例（夹断至 {@code [0f, 1f]}，与展示百分比解耦）。 */
    public static float barFraction(double usedPercent) {
        int clamped = Math.min(100, displayPercent(usedPercent));
        return clamped / 100f;
    }

    public static float barFraction(UsageModels.QuotaWindow window) {
        if (window == null) return 0f;
        return clampFraction(window.barPercentClamped() / 100f);
    }

    /** 按分档映射颜色（纯 JVM 可测，适配明暗皮肤任意色板）。 */
    public static int fillColor(Tier tier, int normalColor, int warnColor, int dangerColor) {
        if (tier == Tier.DANGER) return dangerColor;
        if (tier == Tier.WARN) return warnColor;
        return normalColor;
    }

    public static int fillColor(NativeTheme theme, int usedPercent) {
        if (theme == null) return 0;
        return fillColor(tierForPercent(usedPercent), theme.okColor, theme.warnColor, theme.errColor);
    }

    public static int fillColor(NativeTheme theme, int usedPercent, int normalColor) {
        if (theme == null) return normalColor;
        return fillColor(tierForPercent(usedPercent), normalColor, theme.warnColor, theme.errColor);
    }

    /** 数值文字颜色：危急档（&ge;90%）高亮为 errColor，其余保持主前景色。 */
    public static int valueTextColor(NativeTheme theme, int usedPercent) {
        if (theme == null) return 0;
        return tierForPercent(usedPercent) == Tier.DANGER ? theme.errColor : theme.fg;
    }

    /** 状态胶囊样式：&ge;90% 为 err，&ge;70% 或旧缓存为 warn，其余为 acc。 */
    public static String pillKind(int usedPercent, boolean stale) {
        Tier tier = tierForPercent(usedPercent);
        if (tier == Tier.DANGER) return "err";
        if (tier == Tier.WARN || stale) return "warn";
        return "acc";
    }

    /** 计算填充条实际绘制宽度（显式区分 STRICT 与 MIN_VISIBLE，并防越界）。 */
    public static float computeFillWidth(float trackWidth, float trackHeight, float fraction, WidthMode mode) {
        if (!Float.isFinite(trackWidth) || !Float.isFinite(trackHeight) || trackWidth <= 0f || trackHeight <= 0f) {
            return 0f;
        }
        float f = clampFraction(fraction);
        if (f <= 0f) return 0f;
        float raw = trackWidth * f;
        if (mode == WidthMode.MIN_VISIBLE) {
            return Math.min(trackWidth, Math.max(trackHeight * 0.5f, raw));
        }
        return Math.min(trackWidth, raw);
    }

    /** 通用进度配置（不附加额度语义颜色）。 */
    public void configure(float fraction, int trackColor, int fillColor, float cornerPx) {
        configure(fraction, trackColor, fillColor, cornerPx, this.widthMode);
    }

    /** 通用进度配置（显式指定宽度模式，不附加额度语义颜色）。 */
    public void configure(float fraction, int trackColor, int fillColor, float cornerPx, WidthMode mode) {
        this.fraction = clampFraction(fraction);
        this.trackColor = trackColor;
        this.fillColor = fillColor;
        this.cornerPx = Float.isFinite(cornerPx) && cornerPx > 0f ? cornerPx : 0f;
        this.widthMode = mode == null ? WidthMode.MIN_VISIBLE : mode;
        invalidate();
    }

    /** 绑定额度窗口：统一计算分档色阶与夹断后进度比例。 */
    public void bindQuota(NativeTheme theme, UsageModels.QuotaWindow window, float cornerPx, WidthMode mode) {
        if (theme == null) return;
        int pct = displayPercent(window);
        configure(barFraction(window), theme.divider, fillColor(theme, pct), cornerPx, mode);
    }

    public WidthMode widthMode() { return widthMode; }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) return;
        rect.set(0f, 0f, w, h);
        paint.setColor(trackColor);
        c.drawRoundRect(rect, cornerPx, cornerPx, paint);
        float fillW = computeFillWidth(w, h, fraction, widthMode);
        if (fillW > 0f) {
            rect.set(0f, 0f, fillW, h);
            paint.setColor(fillColor);
            c.drawRoundRect(rect, cornerPx, cornerPx, paint);
        }
    }
}
