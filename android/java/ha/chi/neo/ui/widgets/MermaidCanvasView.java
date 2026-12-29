package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import ha.chi.neo.ui.model.MermaidDiagram;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiColorTokens;

import java.util.List;

/**
 * 纯 Android Canvas 原生 Mermaid 渲染控件（零 WebView、零常驻线程、零 onDraw 分配）。
 * 仿 Google NotebookLM 风格：点阵白板底纹、柔和色调强调节点、三遍绘制防标签遮挡、支持缩放监听与按钮缩放。
 */
public final class MermaidCanvasView extends View {
    public interface ZoomListener {
        void onZoomChanged(int percent);
    }

    private static final int MAX_INLINE_HEIGHT_DP = 340, MIN_INLINE_HEIGHT_DP = 104;
    private static final float MIN_SCALE = 0.30f, MAX_SCALE = 4.50f;
    private static final int MAX_DOT_FLOATS = 9600;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG), accentFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint diamondFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG), strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG), arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sgFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG), sgStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG), pillStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint accentTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path scratchPath = new Path();
    private final RectF scratchRect = new RectF();
    private DashPathEffect dashEffect, sgDashEffect;

    private MermaidDiagram diagram;
    private NativeTheme theme;
    private MermaidLayoutEngine.Result layout;
    private boolean interactive, showDotGrid = true, transformReady, dragging;
    private float userScale = 1f, baseFitScale = 1f, transX = 0f, transY = 0f, lastTouchX, lastTouchY;
    private int emphasisAccentColor, normalBorderColor, stageBgColor;
    private ZoomListener zoomListener;

    private float[] dotPts = new float[0];
    private int dotFloatCount, cachedDotW, cachedDotH;
    private float cachedDotPitch;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    public MermaidCanvasView(Context ctx) {
        super(ctx);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        edgePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setStrokeCap(Paint.Cap.ROUND);
        edgePaint.setStrokeJoin(Paint.Join.ROUND);
        arrowPaint.setStyle(Paint.Style.FILL);
        sgFillPaint.setStyle(Paint.Style.FILL);
        sgStrokePaint.setStyle(Paint.Style.STROKE);
        pillPaint.setStyle(Paint.Style.FILL);
        pillStrokePaint.setStyle(Paint.Style.STROKE);
        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setStrokeCap(Paint.Cap.ROUND);
        textPaint.setTextAlign(Paint.Align.CENTER);
        accentTextPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTextAlign(Paint.Align.CENTER);

        scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                if (!interactive) return false;
                applyScaleAround(userScale * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        gestureDetector = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (!interactive) return false;
                resetTransform();
                return true;
            }
        });
    }

    public static int resolveStageBgColor(ThemeTokens tokens, boolean dark) {
        if (tokens == null) return dark ? UiColorTokens.FALLBACK_MERMAID_DARK : UiColorTokens.FALLBACK_MERMAID_LIGHT;
        return dark ? tokens.bg : tokens.codeBg;
    }

    public static int resolveAccentColor(ThemeTokens tokens) {
        if (tokens == null) return UiColorTokens.FALLBACK_ACCENT_BLUE;
        return tokens.rules != null ? tokens.rules.emphasisInk(tokens) : tokens.accent;
    }

    public static int computeZoomPercent(float currentScale, float fitScale) {
        float denom = fitScale > 0.01f ? fitScale : 1f;
        return Math.max(10, Math.min(999, Math.round((currentScale / denom) * 100f)));
    }

    public void setInteractive(boolean interactive) {
        this.interactive = interactive;
        this.transformReady = false;
        if (showDotGrid && getWidth() > 0 && getHeight() > 0) rebuildDotGrid(getWidth(), getHeight());
        invalidate();
    }

    public void setShowDotGrid(boolean show) {
        if (this.showDotGrid != show) {
            this.showDotGrid = show;
            if (show && getWidth() > 0 && getHeight() > 0) rebuildDotGrid(getWidth(), getHeight());
            invalidate();
        }
    }

    public void setZoomListener(ZoomListener listener) { this.zoomListener = listener; notifyZoom(); }

    public int currentZoomPercent() { return computeZoomPercent(userScale, baseFitScale); }

    public void zoomBy(float factor) {
        if (!interactive || getWidth() <= 0 || getHeight() <= 0) return;
        if (!transformReady) fitInteractiveTransform(getWidth(), getHeight());
        applyScaleAround(userScale * factor, getWidth() * 0.5f, getHeight() * 0.5f);
    }

    public void resetTransform() { transformReady = false; fitInteractiveTransform(getWidth(), getHeight()); invalidate(); }

    public void setDiagram(MermaidDiagram nextDiagram, NativeTheme nextTheme) {
        boolean changed = (this.diagram != nextDiagram) || (this.theme != nextTheme);
        this.diagram = nextDiagram;
        this.theme = nextTheme;
        if (!changed && layout != null) return;
        applyThemePaints();
        layout = (diagram != null && diagram.isRenderable() && theme != null)
            ? MermaidLayoutEngine.compute(diagram, theme, textPaint, labelPaint)
            : null;
        transformReady = false;
        if (showDotGrid && getWidth() > 0 && getHeight() > 0) rebuildDotGrid(getWidth(), getHeight());
        requestLayout();
        invalidate();
    }

    private void applyScaleAround(float rawNext, float fx, float fy) {
        float prev = userScale;
        float minS = Math.min(MIN_SCALE, baseFitScale * 0.45f);
        float maxS = Math.max(MAX_SCALE, baseFitScale * 3.5f);
        float next = Math.max(minS, Math.min(maxS, rawNext));
        if (Math.abs(next - prev) < 0.0005f) return;
        transX = fx - (fx - transX) * (next / prev);
        transY = fy - (fy - transY) * (next / prev);
        userScale = next;
        notifyZoom();
        invalidate();
    }

    private void notifyZoom() { if (zoomListener != null) zoomListener.onZoomChanged(currentZoomPercent()); }

    private void applyThemePaints() {
        if (theme == null) return;
        float d = theme.density;
        dashEffect = new DashPathEffect(new float[] { 6f * d, 4.5f * d }, 0f);
        sgDashEffect = new DashPathEffect(new float[] { 5f * d, 4f * d }, 0f);
        stageBgColor = resolveStageBgColor(theme.tokens, theme.dark);
        emphasisAccentColor = resolveAccentColor(theme.tokens);
        normalBorderColor = ThemeTokens.withAlpha(theme.fg, theme.dark ? 0x2B : 0x20);

        int cardSurface = theme.tokens.rules.elevatedCardBg(theme.tokens, theme.dark);
        fillPaint.setColor(cardSurface);
        accentFillPaint.setColor(SkinRules.mixColors(emphasisAccentColor, stageBgColor, theme.dark ? 0.18f : 0.10f));
        diamondFillPaint.setColor(SkinRules.mixColors(emphasisAccentColor, cardSurface, theme.dark ? 0.14f : 0.06f));

        strokePaint.setColor(normalBorderColor);
        strokePaint.setStrokeWidth(Math.max(1f, 1.25f * d));
        edgePaint.setColor(withAlpha(theme.fgSub, theme.dark ? 196 : 185));
        edgePaint.setStrokeWidth(Math.max(1f, 1.45f * d));
        arrowPaint.setColor(withAlpha(theme.fgSub, theme.dark ? 215 : 205));
        sgFillPaint.setColor(withAlpha(emphasisAccentColor, theme.dark ? 22 : 14));
        sgStrokePaint.setColor(withAlpha(emphasisAccentColor, theme.dark ? 112 : 90));
        sgStrokePaint.setStrokeWidth(Math.max(1f, 1f * d));
        sgStrokePaint.setPathEffect(sgDashEffect);

        pillPaint.setColor(cardSurface);
        pillStrokePaint.setColor(ThemeTokens.withAlpha(theme.fg, theme.dark ? 0x24 : 0x16));
        pillStrokePaint.setStrokeWidth(Math.max(1f, 0.9f * d));
        dotPaint.setColor(ThemeTokens.withAlpha(theme.fg, theme.dark ? 0x1E : 0x1A));
        dotPaint.setStrokeWidth(Math.max(1.5f, 1.8f * d));

        textPaint.setTypeface(theme.uiTypeface);
        textPaint.setColor(theme.fg);
        textPaint.setTextSize(theme.dpF(12.4f * theme.fontScale));
        accentTextPaint.setTypeface(theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
        accentTextPaint.setColor(SkinRules.mixColors(emphasisAccentColor,
            theme.tokens.rules.strongTextInk(theme.dark), theme.dark ? 0.44f : 0.34f));
        accentTextPaint.setTextSize(theme.dpF(12.4f * theme.fontScale));
        labelPaint.setTypeface(theme.uiTypeface);
        labelPaint.setColor(theme.fgSub);
        labelPaint.setTextSize(theme.dpF(10.8f * theme.fontScale));
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (interactive) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        int availW = MeasureSpec.getSize(widthMeasureSpec);
        if (availW <= 0) availW = theme != null ? theme.dp(320) : 640;
        if (layout == null || theme == null) {
            setMeasuredDimension(availW, theme != null ? theme.dp(MIN_INLINE_HEIGHT_DP) : 180);
            return;
        }
        float pad = theme.dpF(14f);
        float scale = Math.min(1f, Math.max(0.2f, (availW - pad * 2f) / layout.contentW));
        int rawH = Math.round(layout.contentH * scale + pad * 1.4f);
        setMeasuredDimension(availW, Math.max(theme.dp(MIN_INLINE_HEIGHT_DP), Math.min(theme.dp(MAX_INLINE_HEIGHT_DP), rawH)));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) rebuildDotGrid(w, h);
        if (interactive && !transformReady && w > 0 && h > 0) fitInteractiveTransform(w, h);
    }

    private float cachedDotBasePitch;

    private void rebuildDotGrid(int vw, int vh) {
        if (theme == null || vw <= 0 || vh <= 0) {
            dotFloatCount = 0;
            return;
        }
        float basePitch = theme.dpF(interactive ? 20f : 18f);
        if (vw == cachedDotW && vh == cachedDotH && Math.abs(basePitch - cachedDotBasePitch) < 0.1f && dotFloatCount > 0) return;
        cachedDotW = vw;
        cachedDotH = vh;
        cachedDotBasePitch = basePitch;
        float pitch = basePitch;
        int cols = (int) Math.ceil(vw / pitch) + 2;
        int rows = (int) Math.ceil(vh / pitch) + 2;
        int totalFloats = cols * rows * 2;
        if (totalFloats > MAX_DOT_FLOATS) {
            pitch *= (float) Math.sqrt((double) totalFloats / MAX_DOT_FLOATS);
            cols = (int) Math.ceil(vw / pitch) + 2;
            rows = (int) Math.ceil(vh / pitch) + 2;
            totalFloats = Math.min(MAX_DOT_FLOATS, cols * rows * 2);
        }
        cachedDotPitch = pitch;
        if (dotPts.length < totalFloats) dotPts = new float[totalFloats];
        int idx = 0;
        for (int r = 0; r < rows && idx + 1 < dotPts.length; r++) {
            float y = r * pitch;
            for (int c = 0; c < cols && idx + 1 < dotPts.length; c++) {
                dotPts[idx++] = c * pitch;
                dotPts[idx++] = y;
            }
        }
        dotFloatCount = idx;
    }

    private void fitInteractiveTransform(int vw, int vh) {
        if (layout == null || vw <= 0 || vh <= 0) return;
        float padX = theme != null ? theme.dpF(30f) : 48f;
        float padTop = theme != null ? theme.dpF(24f) : 36f;
        float padBottom = theme != null ? theme.dpF(64f) : 96f;
        float availW = Math.max(40f, vw - padX * 2f);
        float availH = Math.max(40f, vh - padTop - padBottom);
        baseFitScale = Math.max(MIN_SCALE, Math.min(1.45f, Math.min(availW / layout.contentW, availH / layout.contentH)));
        userScale = baseFitScale;
        transX = (vw - layout.contentW * userScale) * 0.5f;
        transY = padTop + (availH - layout.contentH * userScale) * 0.5f;
        transformReady = true;
        notifyZoom();
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!interactive) return super.onTouchEvent(ev);
        gestureDetector.onTouchEvent(ev);
        scaleDetector.onTouchEvent(ev);
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            lastTouchX = ev.getX();
            lastTouchY = ev.getY();
            dragging = true;
        } else if (action == MotionEvent.ACTION_MOVE && dragging && !scaleDetector.isInProgress() && ev.getPointerCount() == 1) {
            transX += ev.getX() - lastTouchX;
            transY += ev.getY() - lastTouchY;
            lastTouchX = ev.getX();
            lastTouchY = ev.getY();
            invalidate();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            dragging = false;
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (layout == null || diagram == null || theme == null) return;
        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0) return;

        canvas.drawColor(stageBgColor);
        if (showDotGrid) {
            if (cachedDotW != vw || cachedDotH != vh) rebuildDotGrid(vw, vh);
            if (dotFloatCount >= 2 && cachedDotPitch > 1f) {
                canvas.save();
                if (interactive) {
                    float ox = ((transX % cachedDotPitch) + cachedDotPitch) % cachedDotPitch - cachedDotPitch;
                    float oy = ((transY % cachedDotPitch) + cachedDotPitch) % cachedDotPitch - cachedDotPitch;
                    canvas.translate(ox, oy);
                }
                canvas.drawPoints(dotPts, 0, dotFloatCount, dotPaint);
                canvas.restore();
            }
        }

        canvas.save();
        if (interactive) {
            if (!transformReady) fitInteractiveTransform(vw, vh);
            canvas.translate(transX, transY);
            canvas.scale(userScale, userScale);
        } else {
            float pad = theme.dpF(10f);
            float scale = Math.min(1f, Math.min(Math.max(1f, vw - pad * 2f) / layout.contentW,
                Math.max(1f, vh - pad * 2f) / layout.contentH));
            canvas.translate((vw - layout.contentW * scale) * 0.5f, (vh - layout.contentH * scale) * 0.5f);
            canvas.scale(scale, scale);
        }

        if (diagram.kind() == MermaidDiagram.Kind.FLOWCHART) drawFlowchart(canvas);
        else if (diagram.kind() == MermaidDiagram.Kind.SEQUENCE) drawSequence(canvas);
        canvas.restore();
    }

    private void drawFlowchart(Canvas canvas) {
        float d = theme.density;
        for (MermaidLayoutEngine.SgBox sg : layout.subgraphs) {
            canvas.drawRoundRect(sg.rect, 12f * d, 12f * d, sgFillPaint);
            canvas.drawRoundRect(sg.rect, 12f * d, 12f * d, sgStrokePaint);
            labelPaint.setTextAlign(Paint.Align.LEFT);
            canvas.drawText(sg.title, sg.rect.left + 12f * d, sg.rect.top + 17f * d, labelPaint);
            labelPaint.setTextAlign(Paint.Align.CENTER);
        }
        boolean horiz = diagram.direction() == MermaidDiagram.Direction.LR || diagram.direction() == MermaidDiagram.Direction.RL;
        for (MermaidDiagram.Edge edge : diagram.edges()) {
            MermaidLayoutEngine.NodeBox a = layout.byId.get(edge.from()), b = layout.byId.get(edge.to());
            if (a != null && b != null) drawFlowEdge(canvas, a, b, edge, horiz, false);
        }
        for (MermaidLayoutEngine.NodeBox nb : layout.nodes) drawFlowNode(canvas, nb);
        for (MermaidDiagram.Edge edge : diagram.edges()) {
            if (edge.label().isEmpty()) continue;
            MermaidLayoutEngine.NodeBox a = layout.byId.get(edge.from()), b = layout.byId.get(edge.to());
            if (a != null && b != null) drawFlowEdge(canvas, a, b, edge, horiz, true);
        }
    }

    private void drawFlowEdge(Canvas canvas, MermaidLayoutEngine.NodeBox a, MermaidLayoutEngine.NodeBox b,
                              MermaidDiagram.Edge edge, boolean horiz, boolean labelPass) {
        float d = theme.density;
        float sx, sy, ex, ey, c1x, c1y, c2x, c2y, mx, my;
        if (a == b) {
            sx = a.x + a.w; sy = a.cy() - a.h * 0.2f;
            ex = a.x + a.w; ey = a.cy() + a.h * 0.2f;
            c1x = sx + 32f * d; c1y = sy - 18f * d;
            c2x = ex + 32f * d; c2y = ey + 18f * d;
            mx = sx + 30f * d; my = a.cy();
        } else if (horiz) {
            boolean forward = b.cx() >= a.cx();
            sx = forward ? a.x + a.w : a.x; sy = a.cy();
            ex = forward ? b.x : b.x + b.w; ey = b.cy();
            float dx = Math.max(26f * d, Math.abs(ex - sx) * 0.45f) * (forward ? 1f : -1f);
            c1x = sx + dx; c1y = sy; c2x = ex - dx; c2y = ey;
            mx = (sx + ex) * 0.5f; my = (sy + ey) * 0.5f;
        } else {
            boolean forward = b.cy() >= a.cy();
            sx = a.cx(); sy = forward ? a.y + a.h : a.y;
            ex = b.cx(); ey = forward ? b.y : b.y + b.h;
            float dy = Math.max(22f * d, Math.abs(ey - sy) * 0.45f) * (forward ? 1f : -1f);
            c1x = sx; c1y = sy + dy; c2x = ex; c2y = ey - dy;
            mx = (sx + ex) * 0.5f; my = (sy + ey) * 0.5f;
        }
        if (labelPass) {
            drawEdgeLabelPill(canvas, edge.label(), mx, my, true);
            return;
        }
        edgePaint.setPathEffect(edge.style() == MermaidDiagram.EdgeStyle.DASHED ? dashEffect : null);
        edgePaint.setStrokeWidth(edge.style() == MermaidDiagram.EdgeStyle.THICK ? 2.4f * d : Math.max(1f, 1.45f * d));
        scratchPath.reset();
        scratchPath.moveTo(sx, sy);
        scratchPath.cubicTo(c1x, c1y, c2x, c2y, ex, ey);
        canvas.drawPath(scratchPath, edgePaint);
        edgePaint.setPathEffect(null);
        if (edge.style() != MermaidDiagram.EdgeStyle.LINE) drawArrowHead(canvas, c2x, c2y, ex, ey, 6.8f * d);
    }

    private void drawFlowNode(Canvas canvas, MermaidLayoutEngine.NodeBox nb) {
        float d = theme.density;
        scratchRect.set(nb.x, nb.y, nb.x + nb.w, nb.y + nb.h);
        MermaidDiagram.Shape sh = nb.node.shape();
        boolean isPillAccent = sh == MermaidDiagram.Shape.STADIUM || sh == MermaidDiagram.Shape.CIRCLE;
        boolean isDiamond = sh == MermaidDiagram.Shape.DIAMOND;
        Paint nodeFill = isPillAccent ? accentFillPaint : (isDiamond ? diamondFillPaint : fillPaint);
        strokePaint.setColor((isPillAccent || isDiamond)
            ? withAlpha(emphasisAccentColor, theme.dark ? 228 : 218) : normalBorderColor);
        strokePaint.setStrokeWidth((isPillAccent || isDiamond) ? Math.max(1.2f, 1.45f * d) : Math.max(1f, 1.2f * d));

        if (isDiamond) {
            scratchPath.reset();
            scratchPath.moveTo(nb.cx(), nb.y);
            scratchPath.lineTo(nb.x + nb.w, nb.cy());
            scratchPath.lineTo(nb.cx(), nb.y + nb.h);
            scratchPath.lineTo(nb.x, nb.cy());
            scratchPath.close();
            canvas.drawPath(scratchPath, nodeFill);
            canvas.drawPath(scratchPath, strokePaint);
        } else if (sh == MermaidDiagram.Shape.CIRCLE) {
            canvas.drawOval(scratchRect, nodeFill);
            canvas.drawOval(scratchRect, strokePaint);
        } else if (sh == MermaidDiagram.Shape.CYLINDER) {
            float ry = Math.min(8f * d, nb.h * 0.22f);
            canvas.drawRoundRect(scratchRect, 10f * d, ry, nodeFill);
            canvas.drawRoundRect(scratchRect, 10f * d, ry, strokePaint);
            scratchRect.set(nb.x, nb.y, nb.x + nb.w, nb.y + ry * 2f);
            canvas.drawArc(scratchRect, 0f, 180f, false, strokePaint);
        } else {
            float r = sh == MermaidDiagram.Shape.STADIUM ? nb.h * 0.5f
                : (sh == MermaidDiagram.Shape.ROUND ? 16f * d : 11f * d);
            canvas.drawRoundRect(scratchRect, r, r, nodeFill);
            canvas.drawRoundRect(scratchRect, r, r, strokePaint);
        }
        drawCenteredLines(canvas, nb.lines, nb.cx(), nb.cy(), isPillAccent ? accentTextPaint : textPaint);
    }

    private void drawSequence(Canvas canvas) {
        float d = theme.density;
        List<MermaidDiagram.Participant> parts = diagram.participants();
        edgePaint.setStrokeWidth(Math.max(1f, 1.2f * d));
        edgePaint.setColor(normalBorderColor);
        edgePaint.setPathEffect(dashEffect);
        for (int i = 0; i < parts.size(); i++) {
            canvas.drawLine(layout.seqColX[i], layout.seqTopY + layout.seqBoxH, layout.seqColX[i], layout.seqBotY, edgePaint);
        }
        edgePaint.setPathEffect(null);
        edgePaint.setColor(withAlpha(theme.fgSub, theme.dark ? 210 : 200));
        edgePaint.setStrokeWidth(Math.max(1f, 1.45f * d));
        for (int i = 0; i < parts.size(); i++) {
            List<String> pl = layout.seqPartLines.get(i);
            boolean accentHead = parts.get(i).actor() || i == 0;
            drawSeqBox(canvas, accentHead, pl, layout.seqColX[i], layout.seqTopY, layout.seqColW[i], layout.seqBoxH);
            drawSeqBox(canvas, accentHead, pl, layout.seqColX[i], layout.seqBotY, layout.seqColW[i], layout.seqBoxH);
        }
        float y = layout.seqTopY + layout.seqBoxH + layout.seqRowStep * 0.78f;
        for (MermaidDiagram.SeqMessage msg : diagram.messages()) {
            float x1 = layout.seqColX[msg.fromIdx()], x2 = layout.seqColX[msg.toIdx()];
            edgePaint.setPathEffect(msg.dashed() ? dashEffect : null);
            if (msg.fromIdx() == msg.toIdx()) {
                float loopW = 32f * d, loopH = 18f * d;
                scratchPath.reset();
                scratchPath.moveTo(x1, y - loopH * 0.4f);
                scratchPath.lineTo(x1 + loopW, y - loopH * 0.4f);
                scratchPath.lineTo(x1 + loopW, y + loopH * 0.6f);
                scratchPath.lineTo(x1, y + loopH * 0.6f);
                canvas.drawPath(scratchPath, edgePaint);
                edgePaint.setPathEffect(null);
                if (msg.arrow()) drawArrowHead(canvas, x1 + loopW, y + loopH * 0.6f, x1, y + loopH * 0.6f, 6.4f * d);
                if (!msg.label().isEmpty()) drawEdgeLabelPill(canvas, msg.label(), x1 + loopW + 8f * d, y - loopH * 0.8f, false);
            } else {
                canvas.drawLine(x1, y, x2, y, edgePaint);
                edgePaint.setPathEffect(null);
                if (msg.arrow()) drawArrowHead(canvas, x1, y, x2, y, 6.8f * d);
                if (!msg.label().isEmpty()) drawEdgeLabelPill(canvas, msg.label(), (x1 + x2) * 0.5f, y - 13f * d, false);
            }
            y += layout.seqRowStep;
        }
    }

    private void drawSeqBox(Canvas canvas, boolean accentPill, List<String> lines, float cx, float topY, float w, float h) {
        float d = theme.density;
        scratchRect.set(cx - w * 0.5f, topY, cx + w * 0.5f, topY + h);
        strokePaint.setColor(accentPill ? withAlpha(emphasisAccentColor, theme.dark ? 228 : 215) : normalBorderColor);
        strokePaint.setStrokeWidth(accentPill ? Math.max(1.2f, 1.4f * d) : Math.max(1f, 1.2f * d));
        float r = accentPill ? h * 0.5f : 10f * d;
        canvas.drawRoundRect(scratchRect, r, r, accentPill ? accentFillPaint : fillPaint);
        canvas.drawRoundRect(scratchRect, r, r, strokePaint);
        drawCenteredLines(canvas, lines, cx, topY + h * 0.5f, accentPill ? accentTextPaint : textPaint);
    }

    private void drawArrowHead(Canvas canvas, float fx, float fy, float tx, float ty, float size) {
        double ang = Math.atan2(ty - fy, tx - fx);
        scratchPath.reset();
        scratchPath.moveTo(tx, ty);
        scratchPath.lineTo((float) (tx - size * Math.cos(ang - 0.45)), (float) (ty - size * Math.sin(ang - 0.45)));
        scratchPath.lineTo((float) (tx - size * Math.cos(ang + 0.45)), (float) (ty - size * Math.sin(ang + 0.45)));
        scratchPath.close();
        canvas.drawPath(scratchPath, arrowPaint);
    }

    private void drawEdgeLabelPill(Canvas canvas, String text, float cx, float cy, boolean bordered) {
        float d = theme.density;
        String t = MermaidLayoutEngine.trimEdgeLabel(text);
        float tw = labelPaint.measureText(t);
        Paint.FontMetrics fm = labelPaint.getFontMetrics();
        float th = fm.descent - fm.ascent;
        float padH = bordered ? 8f * d : 6f * d, padV = bordered ? 3.5f * d : 2.5f * d;
        scratchRect.set(cx - tw * 0.5f - padH, cy - th * 0.5f - padV, cx + tw * 0.5f + padH, cy + th * 0.5f + padV);
        float r = bordered ? scratchRect.height() * 0.5f : 6f * d;
        if (bordered) {
            canvas.drawRoundRect(scratchRect, r, r, pillPaint);
            canvas.drawRoundRect(scratchRect, r, r, pillStrokePaint);
        } else {
            pillPaint.setColor(stageBgColor);
            canvas.drawRoundRect(scratchRect, r, r, pillPaint);
            pillPaint.setColor(fillPaint.getColor());
        }
        canvas.drawText(t, cx, cy - (fm.ascent + fm.descent) * 0.5f, labelPaint);
    }

    private void drawCenteredLines(Canvas canvas, List<String> lines, float cx, float cy, TextPaint tp) {
        if (lines.isEmpty()) return;
        Paint.FontMetrics fm = tp.getFontMetrics();
        float lineH = (fm.descent - fm.ascent) * 1.15f;
        float startY = cy - (lines.size() - 1) * lineH * 0.5f - (fm.ascent + fm.descent) * 0.5f;
        for (int i = 0; i < lines.size(); i++) canvas.drawText(lines.get(i), cx, startY + i * lineH, tp);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(Math.max(0, Math.min(255, alpha)), Color.red(color), Color.green(color), Color.blue(color));
    }
}
