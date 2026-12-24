package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.HorizontalScrollView;

import ha.chi.neo.ui.model.TableBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinVisuals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单 View Canvas 表格控件（规格 §2.4.3）：
 * - 内部单自绘 View 直接绘制表头底纹、斑马行、细边框与预建 StaticLayout；
 * - 全部 StaticLayout / 列宽 / 行高仅在数据或宽度变化时于 onMeasure 重算，onDraw 0 对象分配；
 * - 护栏 2：onMeasure / onDraw 全量异常保护，失败时上报防爆舱降级。
 */
public final class TableBlockView extends HorizontalScrollView {
    private final TableCanvasView canvasView;
    private NativeTheme theme;
    private final int touchSlop;
    private float downX;
    private float downY;
    private boolean suppressInitialAwaken;
    private boolean userTouchScroll;
    private Runnable onLongPressAction;
    private final OnLongClickListener longPressListener = v -> {
        if (onLongPressAction != null) onLongPressAction.run();
        return true;
    };

    public static void clearCache() { TableCanvasView.clearCache(); }

    public TableBlockView(Context ctx, NativeTheme theme) {
        super(ctx);
        this.theme = theme;
        this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        setHorizontalScrollBarEnabled(true);
        setOverScrollMode(View.OVER_SCROLL_NEVER);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                NativeTheme t = TableBlockView.this.theme;
                float r = t != null ? t.dpF(SkinVisuals.tableCornerDp(t.tokens.rules)) : 0f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        setClipToOutline(true);
        ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(theme.dp(13), theme.dp(9), theme.dp(13), theme.dp(9));
        setLayoutParams(lp);

        canvasView = new TableCanvasView(ctx, theme);
        addView(canvasView, new LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setOnLongClickListener(longPressListener);
        canvasView.setOnLongClickListener(longPressListener);
    }

    /** 纯 JVM 可测视口宽度解析：优先采用父容器 MeasureSpec 赋予宽度（减去自身水平 padding），UNSPECIFIED 时回退。 */
    public static int resolveViewportWidth(
            boolean isUnspecified, int widthSpecSize, int horizontalPadding, int fallbackWidth) {
        if (!isUnspecified && widthSpecSize > 0) {
            return Math.max(1, widthSpecSize - Math.max(0, horizontalPadding));
        }
        return Math.max(1, fallbackWidth);
    }

    /** 纯 JVM 可测列宽分配：窄表均匀拉伸至 availWidth（避免留白且不越界），宽表保持自然列宽以启用横向滚动。 */
    public static int computeColumnWidthsAndTotal(int[] colWidths, int availWidth) {
        if (colWidths == null || colWidths.length == 0) return 0;
        int sumW = 0;
        for (int w : colWidths) sumW += w;
        if (sumW < availWidth && sumW > 0) {
            int extra = availWidth - sumW;
            int colCount = colWidths.length;
            int addEach = extra / colCount;
            for (int c = 0; c < colCount; c++) colWidths[c] += addEach;
            colWidths[colCount - 1] += extra - addEach * colCount;
            return availWidth;
        }
        return sumW;
    }

    @Override
    protected void onAttachedToWindow() {
        userTouchScroll = false;
        suppressInitialAwaken = true;
        try {
            super.onAttachedToWindow();
        } finally {
            suppressInitialAwaken = false;
        }
    }

    @Override
    protected boolean awakenScrollBars(int startDelay, boolean invalidate) {
        return userTouchScroll && !suppressInitialAwaken && super.awakenScrollBars(startDelay, invalidate);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        boolean isUnspecified = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED;
        int specSize = MeasureSpec.getSize(widthMeasureSpec);
        int hPad = getPaddingLeft() + getPaddingRight();
        int fallback = getResources().getDisplayMetrics().widthPixels - theme.dp(28);
        int viewportW = resolveViewportWidth(isUnspecified, specSize, hPad, fallback);
        canvasView.setViewportWidth(viewportW);
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        int act = ev.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            downX = ev.getX();
            downY = ev.getY();
            return super.onInterceptTouchEvent(ev);
        }
        if (act == MotionEvent.ACTION_MOVE) {
            float dx = ev.getX() - downX;
            float dy = ev.getY() - downY;
            float adx = Math.abs(dx);
            float ady = Math.abs(dy);
            if (adx > touchSlop && adx > ady && canScrollHorizontally(dx < 0 ? 1 : -1)) {
                userTouchScroll = true;
                return super.onInterceptTouchEvent(ev);
            }
            return false;
        }
        return super.onInterceptTouchEvent(ev);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) userTouchScroll = true;
        return super.onTouchEvent(ev);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent ev) {
        userTouchScroll = true;
        return super.onGenericMotionEvent(ev);
    }

    public void bind(TableBlock block, NativeTheme theme, Runnable onRenderCrash, Runnable onLongPress) {
        userTouchScroll = false;
        this.onLongPressAction = onLongPress;
        if (theme != null && this.theme != theme) {
            this.theme = theme;
            invalidateOutline();
        }
        canvasView.bind(block, theme, onRenderCrash);
    }

    private static final class TableCanvasView extends View {
        private record LayoutCacheKey(
            TableBlock block, int availWidth, float bodySp, float fontScale, float density, boolean useSerif, String fontTag
        ) {}
        private record CachedTableLayout(
            int colCount, int rowCount, int[] colWidths, int[] colLefts,
            int[] rowHeights, int[] rowTops, StaticLayout[] layouts,
            String[] fastTexts, float[] fastWidths, byte[] colAligns,
            float headerBaseOff, float cellBaseOff, int totalWidth, int totalHeight
        ) {}
        private static final int LAYOUT_CACHE_MAX = 16;
        private static final int LAYOUT_CACHE_MAX_CELLS = 400;
        private static final Map<LayoutCacheKey, CachedTableLayout> LAYOUT_CACHE = new LinkedHashMap<>(32, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<LayoutCacheKey, CachedTableLayout> e) {
                return size() > LAYOUT_CACHE_MAX;
            }
        };

        static void clearCache() {
            synchronized (LAYOUT_CACHE) { LAYOUT_CACHE.clear(); }
        }

        private final TextPaint headerPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint cellPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outerBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect clipBounds = new Rect();

        private TableBlock block;
        private NativeTheme theme;
        private Runnable onRenderCrash;

        private int colCount;
        private int rowCount; // 含表头行（0 = header）
        private int[] colWidths = new int[0];
        private int[] colLefts = new int[0];
        private int[] rowHeights = new int[0];
        private int[] rowTops = new int[0];
        private StaticLayout[] layouts = new StaticLayout[0]; // 仅多行折行单元格使用 StaticLayout
        private String[] fastTexts = new String[0];
        private float[] fastWidths = new float[0];
        private byte[] colAligns = new byte[0];
        private float headerBaseOff, cellBaseOff;
        private int totalWidth;
        private int totalHeight;
        private int viewportWidth;
        private int lastAvailWidth = -1;
        private boolean dirty = true;

        void setViewportWidth(int w) {
            this.viewportWidth = w;
        }

        TableCanvasView(Context ctx, NativeTheme theme) {
            super(ctx);
            applyTheme(theme);
        }

        void applyTheme(NativeTheme t) {
            if (t == null || this.theme == t) return;
            NativeTheme prev = this.theme;
            boolean typoChanged = prev == null
                || prev.useSerif != t.useSerif
                || prev.readTypeface != t.readTypeface
                || prev.readBoldTypeface != t.readBoldTypeface
                || Float.compare(prev.bodySp, t.bodySp) != 0
                || Float.compare(prev.fontScale, t.fontScale) != 0
                || Float.compare(prev.density, t.density) != 0;
            this.theme = t;
            float textPx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, t.readSp(t.bodySp * 0.862f), getResources().getDisplayMetrics());
            headerPaint.setTextSize(textPx);
            headerPaint.setTypeface(t.readBoldTypeface);
            headerPaint.setColor(t.fg);

            cellPaint.setTextSize(textPx);
            cellPaint.setTypeface(t.readTypeface);
            cellPaint.setColor(SkinVisuals.tableCellFgColor(t.tokens));

            fillPaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setColor(t.tableBorder);
            borderPaint.setStrokeWidth(t.borderPx(1f));

            outerBorderPaint.setStyle(Paint.Style.STROKE);
            outerBorderPaint.setColor(t.tableBorder);
            outerBorderPaint.setStrokeWidth(t.borderPx(1f));

            invalidateOutline();
            if (typoChanged) {
                dirty = true;
                requestLayout();
            }
            invalidate();
        }

        void bind(TableBlock next, NativeTheme t, Runnable crashCb) {
            this.onRenderCrash = crashCb;
            applyTheme(t);
            if (!next.equals(this.block)) {
                this.block = next;
                this.dirty = true;
                requestLayout();
                invalidate();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            try {
                int avail = viewportWidth > 0 ? viewportWidth : MeasureSpec.getSize(widthMeasureSpec);
                if (avail <= 0) {
                    avail = Math.max(1, getResources().getDisplayMetrics().widthPixels - theme.dp(28));
                }
                if (dirty || avail != lastAvailWidth) {
                    lastAvailWidth = avail;
                    rebuildLayouts(avail);
                }
                setMeasuredDimension(Math.max(1, totalWidth), Math.max(1, totalHeight));
            } catch (Throwable t) {
                setMeasuredDimension(1, 1);
                if (onRenderCrash != null) onRenderCrash.run();
            }
        }

        private void rebuildLayouts(int availWidth) {
            dirty = false;
            if (block == null) {
                colCount = 0; rowCount = 0; totalWidth = 0; totalHeight = 0;
                return;
            }
            LayoutCacheKey ck = new LayoutCacheKey(
                block, availWidth, theme.bodySp, theme.fontScale, theme.density, theme.useSerif, NativeFontLoader.activeFontTag());
            CachedTableLayout hit;
            synchronized (LAYOUT_CACHE) { hit = LAYOUT_CACHE.get(ck); }
            if (hit != null) {
                colCount = hit.colCount; rowCount = hit.rowCount;
                colWidths = hit.colWidths; colLefts = hit.colLefts;
                rowHeights = hit.rowHeights; rowTops = hit.rowTops;
                layouts = hit.layouts; fastTexts = hit.fastTexts;
                fastWidths = hit.fastWidths; colAligns = hit.colAligns;
                headerBaseOff = hit.headerBaseOff; cellBaseOff = hit.cellBaseOff;
                totalWidth = hit.totalWidth; totalHeight = hit.totalHeight;
                return;
            }
            List<String> headers = block.headers();
            List<List<String>> rows = block.rows();
            colCount = headers.size();
            for (List<String> r : rows) if (r.size() > colCount) colCount = r.size();
            if (colCount == 0) {
                rowCount = 0; totalWidth = 0; totalHeight = 0;
                return;
            }
            rowCount = 1 + rows.size();
            int padH = theme.dp(9);
            int padV = theme.dp(5);
            int minCol = theme.dp(36);
            int totalCells = rowCount * colCount;
            String[] cellStrs = new String[totalCells];
            float[] cellW = new float[totalCells];

            colWidths = new int[colCount];
            for (int c = 0; c < colCount; c++) {
                String hTxt = c < headers.size() ? headers.get(c) : "";
                cellStrs[c] = hTxt;
                float w = hTxt.isEmpty() ? 0f : headerPaint.measureText(hTxt);
                cellW[c] = w;
                for (int r = 0; r < rows.size(); r++) {
                    List<String> row = rows.get(r);
                    String txt = c < row.size() ? row.get(c) : "";
                    int idx = (r + 1) * colCount + c;
                    cellStrs[idx] = txt;
                    float cw = txt.isEmpty() ? 0f : cellPaint.measureText(txt);
                    cellW[idx] = cw;
                    if (cw > w) w = cw;
                }
                int colW = (int) Math.ceil(w) + padH * 2 + theme.dp(2);
                colWidths[c] = Math.max(minCol, colW);
            }

            int sumW = computeColumnWidthsAndTotal(colWidths, availWidth);

            colLefts = new int[colCount];
            colAligns = new byte[colCount];
            List<String> aligns = block.alignments();
            int x = 0;
            for (int c = 0; c < colCount; c++) {
                colLefts[c] = x;
                x += colWidths[c];
                String a = c < aligns.size() ? aligns.get(c) : "left";
                colAligns[c] = "center".equals(a) ? (byte) 1 : ("right".equals(a) ? (byte) 2 : (byte) 0);
            }
            totalWidth = sumW;

            Paint.FontMetricsInt hFm = headerPaint.getFontMetricsInt();
            Paint.FontMetricsInt cFm = cellPaint.getFontMetricsInt();
            int hSingleH = Math.max(1, hFm.descent - hFm.ascent);
            int cSingleH = Math.max(1, cFm.descent - cFm.ascent);
            headerBaseOff = -hFm.ascent;
            cellBaseOff = -cFm.ascent;

            layouts = new StaticLayout[totalCells];
            fastTexts = new String[totalCells];
            fastWidths = cellW;
            rowHeights = new int[rowCount];
            rowTops = new int[rowCount];

            int y = 0;
            for (int r = 0; r < rowCount; r++) {
                rowTops[r] = y;
                int maxH = theme.dp(26);
                TextPaint tp = r == 0 ? headerPaint : cellPaint;
                int singleH = r == 0 ? hSingleH : cSingleH;
                int base = r * colCount;
                for (int c = 0; c < colCount; c++) {
                    int idx = base + c;
                    String txt = cellStrs[idx];
                    int innerW = Math.max(1, colWidths[c] - padH * 2);
                    if (txt.isEmpty() || (txt.indexOf('\n') < 0 && cellW[idx] <= innerW + 0.5f)) {
                        fastTexts[idx] = txt;
                        int cellH = singleH + padV * 2;
                        if (cellH > maxH) maxH = cellH;
                    } else {
                        Layout.Alignment align = alignmentFor(c < aligns.size() ? aligns.get(c) : "left");
                        StaticLayout sl = StaticLayout.Builder.obtain(txt, 0, txt.length(), tp, innerW)
                            .setAlignment(align)
                            .setIncludePad(false)
                            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                            .build();
                        layouts[idx] = sl;
                        int cellH = sl.getHeight() + padV * 2;
                        if (cellH > maxH) maxH = cellH;
                    }
                }
                rowHeights[r] = maxH;
                y += maxH;
            }
            totalHeight = y;
            if (totalCells <= LAYOUT_CACHE_MAX_CELLS) {
                CachedTableLayout built = new CachedTableLayout(
                    colCount, rowCount, colWidths, colLefts, rowHeights, rowTops, layouts,
                    fastTexts, fastWidths, colAligns, headerBaseOff, cellBaseOff, totalWidth, totalHeight);
                synchronized (LAYOUT_CACHE) { LAYOUT_CACHE.put(ck, built); }
            }
        }

        private static Layout.Alignment alignmentFor(String a) {
            if ("center".equals(a)) return Layout.Alignment.ALIGN_CENTER;
            if ("right".equals(a)) return Layout.Alignment.ALIGN_OPPOSITE;
            return Layout.Alignment.ALIGN_NORMAL;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (colCount == 0 || rowCount == 0 || totalWidth <= 0 || totalHeight <= 0) return;
            try {
                float r = theme.dpF(SkinVisuals.tableCornerDp(theme.tokens.rules));
                int padH = theme.dp(9);
                int padV = theme.dp(5);

                boolean hasClip = canvas.getClipBounds(clipBounds);
                int clipL = hasClip ? clipBounds.left : 0;
                int clipT = hasClip ? clipBounds.top : 0;
                int clipR = hasClip ? clipBounds.right : totalWidth;
                int clipB = hasClip ? clipBounds.bottom : totalHeight;

                // 底背景
                fillPaint.setColor(theme.bg);
                canvas.drawRoundRect(0f, 0f, totalWidth, totalHeight, r, r, fillPaint);

                // 表头背景（th bg3）与可选斑马纹
                if (rowHeights[0] >= clipT && 0 <= clipB) {
                    fillPaint.setColor(SkinVisuals.tableHeaderBgColor(theme.tokens));
                    canvas.drawRect(0f, 0f, totalWidth, rowHeights[0], fillPaint);
                }

                if (SkinVisuals.tableShowZebra()) {
                    fillPaint.setColor(theme.tableStripeBg);
                    for (int row = 2; row < rowCount; row += 2) {
                        int rt = rowTops[row], rb = rt + rowHeights[row];
                        if (rb < clipT || rt > clipB) continue;
                        canvas.drawRect(0f, rt, totalWidth, rb, fillPaint);
                    }
                }

                // 横向分割线与纵向列线（仅绘制可见区）
                for (int row = 1; row < rowCount; row++) {
                    int ly = rowTops[row];
                    if (ly < clipT - 2 || ly > clipB + 2) continue;
                    canvas.drawLine(clipL, ly, clipR, ly, borderPaint);
                }
                for (int col = 1; col < colCount; col++) {
                    int lx = colLefts[col];
                    if (lx < clipL - 2 || lx > clipR + 2) continue;
                    canvas.drawLine(lx, clipT, lx, clipB, borderPaint);
                }

                // 绘制可见区内的单元格（单行零 save/restore 直绘 + 多行 StaticLayout 回退）
                for (int row = 0; row < rowCount; row++) {
                    int rt = rowTops[row], rb = rt + rowHeights[row];
                    if (rb < clipT || rt > clipB) continue;
                    int top = rt + padV;
                    int base = row * colCount;
                    TextPaint tp = row == 0 ? headerPaint : cellPaint;
                    float baseY = top + (row == 0 ? headerBaseOff : cellBaseOff);
                    for (int col = 0; col < colCount; col++) {
                        int cl = colLefts[col], cr = cl + colWidths[col];
                        if (cr < clipL || cl > clipR) continue;
                        int idx = base + col;
                        StaticLayout sl = layouts[idx];
                        if (sl != null) {
                            canvas.save();
                            canvas.translate(cl + padH, top);
                            sl.draw(canvas);
                            canvas.restore();
                        } else {
                            String txt = fastTexts[idx];
                            if (txt == null || txt.isEmpty()) continue;
                            float innerW = Math.max(0f, colWidths[col] - padH * 2f);
                            byte al = colAligns[col];
                            float dx = al == 1 ? Math.max(0f, (innerW - fastWidths[idx]) * 0.5f)
                                : (al == 2 ? Math.max(0f, innerW - fastWidths[idx]) : 0f);
                            canvas.drawText(txt, cl + padH + dx, baseY, tp);
                        }
                    }
                }

                // 全皮肤外框 1dp 描边
                float half = outerBorderPaint.getStrokeWidth() * 0.5f;
                if (r > 0f) {
                    canvas.drawRoundRect(half, half, totalWidth - half, totalHeight - half, r, r, outerBorderPaint);
                } else {
                    canvas.drawRect(half, half, totalWidth - half, totalHeight - half, outerBorderPaint);
                }
            } catch (Throwable t) {
                if (onRenderCrash != null) onRenderCrash.run();
            }
        }
    }
}
