package ha.chi.neo.ui.shell;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiMotion;

import java.util.function.Supplier;

/**
 * 原生会话上下文用量条（16dp 单行居中，支持额度联合展示，对齐 Web #ctxbar 满高填充与双色裁切文字）。
 */
public final class NativeContextBarView extends View {
    private static final double MIN_TEXT_CONTRAST = 4.5;

    private NativeTheme theme;
    private ContextUsageState lastUsage = ContextUsageState.EMPTY;
    private ComposerModels.QuotaBrief lastQuota = ComposerModels.QuotaBrief.EMPTY;
    private Supplier<ComposerModels.QuotaBrief> quotaSupplier;
    private Runnable onRefreshQuota;
    private Runnable onOpenUsage;

    private final Paint fillPaint = new Paint();
    private final Paint divPaint = new Paint();
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics textFm = new Paint.FontMetrics();

    private String combinedText = "";
    private String cachedEllipSrc = "";
    private float cachedEllipAvailW = -1f;
    private String cachedDrawStr = "";
    private float cachedDrawFullW;
    private float cachedDrawPrefixW;
    private int cachedQuotaStart = -1;
    private String quotaSuffixText = "";
    private int quotaWarnLevel;
    private int cachedWarnLevel = -1;
    private ContextUsageState.Level lastLevel = ContextUsageState.Level.NORMAL;
    private boolean lastLiveStreaming;
    private String lastSkin = "";
    private int fillC0, fillC1, labelColor, onFillColor;
    private int insetLeft, insetRight;
    private int lastFillW = -1, lastFillH = -1;
    private LinearGradient fillGradient;
    private float animatedPct = -1f;
    private ValueAnimator pctAnimator;

    public NativeContextBarView(Context ctx, NativeTheme theme) {
        super(ctx);
        this.theme = theme;
        fillPaint.setStyle(Paint.Style.FILL);
        divPaint.setStyle(Paint.Style.FILL);
        textPaint.setTextAlign(Paint.Align.CENTER);
        setMinimumHeight(0);
        setClickable(true);
        setFocusable(true);
        setStateListAnimator(null);
        setOnClickListener(v -> NativeDetailDialogs.showContextUsagePopover(
            this, this.theme, lastUsage, currentQuota(), onRefreshQuota, onOpenUsage));
        applyTheme(theme);
        setVisibility(GONE);
    }

    public void setQuotaSupplier(Supplier<ComposerModels.QuotaBrief> supplier) {
        this.quotaSupplier = supplier;
        render(lastUsage, theme);
    }

    public void setQuotaCallbacks(Runnable onRefreshQuota, Runnable onOpenUsage) {
        this.onRefreshQuota = onRefreshQuota;
        this.onOpenUsage = onOpenUsage;
    }

    private ComposerModels.QuotaBrief currentQuota() {
        ComposerModels.QuotaBrief q = quotaSupplier != null ? quotaSupplier.get() : null;
        return q == null ? ComposerModels.QuotaBrief.EMPTY : q;
    }

    public void render(ContextUsageState usage, NativeTheme nextTheme) {
        render(usage, nextTheme, lastLiveStreaming);
    }

    public void render(ContextUsageState usage, NativeTheme nextTheme, boolean liveStreaming) {
        ContextUsageState safe = usage == null ? ContextUsageState.EMPTY : usage;
        ComposerModels.QuotaBrief quota = currentQuota();
        if (nextTheme != null && nextTheme != this.theme) {
            applyTheme(nextTheme);
        }
        boolean show = safe.hasDisplayData() || quota.hasData();
        int nextVis = show ? VISIBLE : GONE;
        if (getVisibility() != nextVis) setVisibility(nextVis);

        if (!safe.equals(lastUsage) || !quota.equals(lastQuota) || liveStreaming != lastLiveStreaming) {
            lastUsage = safe;
            lastQuota = quota;
            lastLiveStreaming = liveStreaming;
            String nextText = formatCombinedBarText(safe, quota, liveStreaming);
            String nextQuotaSuffix = ContextUsageFormat.formatQuotaPart(quota);
            boolean textChanged = !nextText.equals(combinedText) || !nextQuotaSuffix.equals(quotaSuffixText);
            combinedText = nextText;
            quotaSuffixText = nextQuotaSuffix;
            if (textChanged) cachedEllipAvailW = -1f;
            quotaWarnLevel = resolveQuotaWarnLevel(quota);
            if (safe.level() != lastLevel) {
                lastLevel = safe.level();
                applyLevelColors(lastLevel);
            }
            updateAnimatedPct(targetPct(safe));
            if (textChanged || show) invalidate();
        }
    }

    private static float targetPct(ContextUsageState u) {
        if (u == null) return 0f;
        if (u.compacting() && !u.hasBarData()) return 100f;
        if (!u.hasBarData()) return 0f;
        return Math.max(0f, Math.min(100f, u.percent()));
    }

    private void updateAnimatedPct(float target) {
        if (pctAnimator != null) {
            pctAnimator.cancel();
            pctAnimator = null;
        }
        if (animatedPct < 0f || !UiMotion.enabled() || !isAttachedToWindow() || Math.abs(target - animatedPct) < 0.5f) {
            animatedPct = target;
            return;
        }
        pctAnimator = ValueAnimator.ofFloat(animatedPct, target);
        pctAnimator.setDuration(320L);
        pctAnimator.setInterpolator(new DecelerateInterpolator());
        pctAnimator.addUpdateListener(a -> {
            animatedPct = (float) a.getAnimatedValue();
            invalidate();
        });
        pctAnimator.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (pctAnimator != null) {
            pctAnimator.cancel();
            pctAnimator = null;
        }
        super.onDetachedFromWindow();
    }

    public void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        divPaint.setColor(theme.tokens.border);
        textPaint.setTypeface(theme.uiTypeface);
        textPaint.setTextSize(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10f), getResources().getDisplayMetrics()));
        textPaint.getFontMetrics(textFm);
        cachedEllipAvailW = -1f;
        applyLevelColors(lastLevel);
        requestLayout();
        invalidate();
    }

    public void applyHorizontalInsets(int leftPx, int rightPx) {
        int nl = Math.max(0, leftPx), nr = Math.max(0, rightPx);
        if (nl != insetLeft || nr != insetRight) {
            insetLeft = nl;
            insetRight = nr;
            invalidate();
        }
    }

    public ContextUsageState lastUsage() {
        return lastUsage;
    }

    private void applyLevelColors(ContextUsageState.Level level) {
        int c0, c1;
        if (level == ContextUsageState.Level.DANGER) {
            c0 = theme.tokens.ctxWarn;
            c1 = theme.tokens.ctxErr;
        } else if (level == ContextUsageState.Level.WARN) {
            c0 = theme.tokens.ctxWarn;
            c1 = theme.tokens.ctxWarn;
        } else {
            c0 = theme.tokens.rules.contextBarFillStart(theme.tokens);
            c1 = theme.tokens.rules.contextBarFillEnd(theme.tokens);
        }
        if (c0 != fillC0 || c1 != fillC1 || !theme.skin.equals(lastSkin)) {
            fillC0 = c0;
            fillC1 = c1;
            lastSkin = theme.skin;
            fillGradient = null;
        }
        int ink = level == ContextUsageState.Level.NORMAL ? theme.fgSub : theme.fg;
        labelColor = resolveLegibleInk(ink, theme.fg, theme.tokens.bg2, MIN_TEXT_CONTRAST);
        onFillColor = level == ContextUsageState.Level.NORMAL
            ? theme.tokens.rules.contextBarOnFill(theme.tokens)
            : 0xFF111111;
    }

    /** 纯 JVM 可测：把 ink 逐步向 towards 混色，直到对 bg 的对比度 ≥ minRatio（towards 本身不达标时返回 towards）。 */
    public static int resolveLegibleInk(int ink, int towards, int bg, double minRatio) {
        int out = ink;
        for (int i = 0; i < 20 && ThemeTokens.contrastRatio(out, bg) < minRatio; i++) {
            out = mixColors(towards, ink, Math.min(1f, (i + 1) * 0.05f));
        }
        return ThemeTokens.contrastRatio(out, bg) >= minRatio ? out : towards;
    }

    /** 纯 JVM 可测：额度预警段墨色（警告/危险色向正文色混合后再做对比度兜底）。 */
    public static int quotaWarnInk(ThemeTokens t, int fg, int warnLevel) {
        int base = warnLevel >= 2 ? mixColors(t.ctxErr, fg, 0.75f) : mixColors(t.ctxWarn, fg, 0.70f);
        return resolveLegibleInk(base, fg, t.bg2, MIN_TEXT_CONTRAST);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = getVisibility() == GONE ? 0 : theme.dp(16);
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        int divH = Math.min(h, theme.borderPx(1f));
        int barH = Math.max(0, h - divH);

        fillPaint.setShader(null);
        fillPaint.setColor(theme.tokens.bg2);
        canvas.drawRect(0f, 0f, w, h, fillPaint);

        float pct = animatedPct >= 0f ? animatedPct : targetPct(lastUsage);
        int fillW = Math.round(w * (pct / 100f));
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        int fillLeft = rtl ? (w - fillW) : 0;
        int fillRight = rtl ? w : fillW;

        if (fillW > 0 && barH > 0) {
            if (fillC0 != fillC1) {
                if (fillGradient == null || lastFillW != fillW || lastFillH != barH) {
                    lastFillW = fillW;
                    lastFillH = barH;
                    fillGradient = new LinearGradient(
                        fillLeft, 0f, fillRight, 0f,
                        fillC0, fillC1, Shader.TileMode.CLAMP);
                }
                fillPaint.setShader(fillGradient);
            } else {
                fillPaint.setShader(null);
                fillPaint.setColor(fillC0);
            }
            canvas.drawRect(fillLeft, 0f, fillRight, barH, fillPaint);
        }

        if (divH > 0) {
            canvas.drawRect(0f, barH, w, h, divPaint);
        }

        if (!combinedText.isEmpty() && barH > 0) {
            int padH = theme.dp(12);
            float availW = Math.max(0f, w - insetLeft - insetRight - padH * 2f);
            boolean hotBold = lastLevel == ContextUsageState.Level.NORMAL && quotaWarnLevel >= 2;
            int measureKey = hotBold ? 2 : (quotaWarnLevel > 0 ? 1 : 0);
            if (availW != cachedEllipAvailW || !combinedText.equals(cachedEllipSrc) || cachedWarnLevel != measureKey) {
                cachedEllipAvailW = availW;
                cachedEllipSrc = combinedText;
                cachedWarnLevel = measureKey;
                textPaint.setTypeface(theme.uiTypeface);
                cachedDrawStr = availW > 0f
                    ? TextUtils.ellipsize(combinedText, textPaint, availW, TextUtils.TruncateAt.END).toString()
                    : "";
                cachedQuotaStart = (!quotaSuffixText.isEmpty() && cachedDrawStr.endsWith(quotaSuffixText))
                    ? (cachedDrawStr.length() - quotaSuffixText.length()) : -1;
                if (cachedQuotaStart >= 0) {
                    cachedDrawPrefixW = cachedQuotaStart > 0 ? textPaint.measureText(cachedDrawStr, 0, cachedQuotaStart) : 0f;
                    if (hotBold) textPaint.setTypeface(theme.uiBoldTypeface);
                    float suffixW = textPaint.measureText(cachedDrawStr, cachedQuotaStart, cachedDrawStr.length());
                    if (hotBold) textPaint.setTypeface(theme.uiTypeface);
                    cachedDrawFullW = cachedDrawPrefixW + suffixW;
                }
            }
            if (!cachedDrawStr.isEmpty()) {
                float cx = insetLeft + Math.max(0, w - insetLeft - insetRight) * 0.5f;
                float baselineY = barH * 0.5f - (textFm.ascent + textFm.descent) * 0.5f;
                boolean tintQuota = lastLevel == ContextUsageState.Level.NORMAL
                    && quotaWarnLevel > 0 && cachedQuotaStart >= 0;
                if (fillW <= 0) {
                    drawLabelText(canvas, cx, baselineY, labelColor, tintQuota, hotBold);
                } else if (fillW >= w) {
                    drawLabelText(canvas, cx, baselineY, onFillColor, false, hotBold);
                } else {
                    canvas.save();
                    if (rtl) canvas.clipRect(0, 0, fillLeft, barH);
                    else canvas.clipRect(fillRight, 0, w, barH);
                    drawLabelText(canvas, cx, baselineY, labelColor, tintQuota, hotBold);
                    canvas.restore();

                    canvas.save();
                    canvas.clipRect(fillLeft, 0, fillRight, barH);
                    drawLabelText(canvas, cx, baselineY, onFillColor, false, hotBold);
                    canvas.restore();
                }
            }
        }
    }

    private void drawLabelText(Canvas canvas, float cx, float baselineY, int baseColor, boolean tintQuota, boolean hotBold) {
        textPaint.setColor(baseColor);
        if (tintQuota) {
            float leftX = cx - cachedDrawFullW * 0.5f;
            textPaint.setTextAlign(Paint.Align.LEFT);
            if (cachedQuotaStart > 0) {
                canvas.drawText(cachedDrawStr, 0, cachedQuotaStart, leftX, baselineY, textPaint);
            }
            textPaint.setColor(quotaWarnInk(theme.tokens, theme.fg, quotaWarnLevel));
            if (hotBold) textPaint.setTypeface(theme.uiBoldTypeface);
            canvas.drawText(cachedDrawStr, cachedQuotaStart, cachedDrawStr.length(),
                leftX + cachedDrawPrefixW, baselineY, textPaint);
            if (hotBold) textPaint.setTypeface(theme.uiTypeface);
            textPaint.setTextAlign(Paint.Align.CENTER);
        } else {
            canvas.drawText(cachedDrawStr, 0, cachedDrawStr.length(), cx, baselineY, textPaint);
        }
    }

    public static String formatCombinedBarText(ContextUsageState u, ComposerModels.QuotaBrief quota) {
        return ContextUsageFormat.formatCombinedBarText(u, quota, false);
    }

    public static String formatCombinedBarText(ContextUsageState u, ComposerModels.QuotaBrief quota, boolean liveStreaming) {
        return ContextUsageFormat.formatCombinedBarText(u, quota, liveStreaming);
    }

    public static int resolveQuotaWarnLevel(ComposerModels.QuotaBrief quota) {
        if (quota == null || !quota.hasData()) return 0;
        double mx = Math.max(quota.fiveHourPct(), quota.sevenDayPct());
        return mx >= 90.0 ? 2 : (mx >= 70.0 || quota.stale() ? 1 : 0);
    }

    public static int mixColors(int c1, int c2, float w1) {
        float w2 = 1f - w1;
        return (Math.round(((c1 >>> 24) & 0xFF) * w1 + ((c2 >>> 24) & 0xFF) * w2) << 24)
            | (Math.round(((c1 >>> 16) & 0xFF) * w1 + ((c2 >>> 16) & 0xFF) * w2) << 16)
            | (Math.round(((c1 >>> 8) & 0xFF) * w1 + ((c2 >>> 8) & 0xFF) * w2) << 8)
            | Math.round((c1 & 0xFF) * w1 + (c2 & 0xFF) * w2);
    }

    public static String formatUsageLabel(ContextUsageState u) {
        return ContextUsageFormat.formatUsageLabel(u);
    }

    public static String formatDisplayLabel(ContextUsageState u) {
        return ContextUsageFormat.formatDisplayLabel(u);
    }

    public static String formatPercentText(ContextUsageState u) {
        return ContextUsageFormat.formatPercentText(u);
    }
}
