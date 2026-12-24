package ha.chi.neo.ui.files;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.text.Layout;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.EditText;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/** 视口高度零 GC 行号与 Git Hunk 槽（仅绘制 [scrollY, scrollY+h] 可见行）。 */
final class WorkspaceEditorGutterView extends View {
    private final EditText edit;
    private final Consumer<ViewerModels.GitHunkMark> onHunkClick;
    private final Paint numP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hiP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgP = new Paint();
    private final Paint borderP = new Paint();
    private final Paint markP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path triPath = new Path();
    private final int touchSlop;

    private int[] lineStarts = new int[0];
    private int[] lineMarkIdx = new int[0];
    private String[] labels = new String[0];
    private List<ViewerModels.GitHunkMark> hunks = List.of();
    private int lineCount;
    private int hiLine;
    private int scrollYOffset;
    private int trailingDelIdx = -1;
    private int cachedDigits;
    private int desiredW;
    private int padL;
    private int padR;
    private int borderPx;
    private int addCol;
    private int modCol;
    private int delCol;
    private float markLeft;
    private float barW;
    private float triW;
    private float triHalf;
    private float hitTol;
    private float downX;
    private float downY;
    private boolean widthSyncPosted;

    WorkspaceEditorGutterView(Context c, EditText edit, NativeTheme t,
                              Consumer<ViewerModels.GitHunkMark> onHunkClick) {
        super(c);
        this.edit = edit;
        this.onHunkClick = onHunkClick;
        this.touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
        numP.setTextAlign(Paint.Align.RIGHT);
        hiP.setTextAlign(Paint.Align.RIGHT);
        hiP.setFakeBoldText(true);
        bgP.setStyle(Paint.Style.FILL);
        borderP.setStyle(Paint.Style.FILL);
        markP.setStyle(Paint.Style.FILL);
        applyTheme(t, edit.getTextSize());
    }

    void applyTheme(NativeTheme t, float textPx) {
        float gPx = Math.max(10f, textPx * 0.80f);
        numP.setTypeface(t.monoTypeface);
        numP.setTextSize(gPx);
        numP.setColor(t.codeLineNo);
        hiP.setTypeface(t.monoTypeface);
        hiP.setTextSize(gPx);
        hiP.setColor(t.accent);
        bgP.setColor(t.tokens.bg2);
        borderP.setColor(t.divider);
        addCol = t.okColor;
        modCol = t.tokens.zyBlue;
        delCol = t.errColor;
        padL = t.dp(10);
        padR = t.dp(7);
        borderPx = t.borderPx(1f);
        markLeft = t.dpF(1.5f);
        barW = t.dpF(3.5f);
        triW = t.dpF(6f);
        triHalf = t.dpF(4f);
        hitTol = t.dpF(12f);
        cachedDigits = 0;
        if (recomputeWidth(true)) requestLayout();
        invalidate();
    }

    void clear() {
        lineStarts = new int[0];
        lineMarkIdx = new int[0];
        lineCount = 0;
        hunks = List.of();
        trailingDelIdx = -1;
        hiLine = 0;
        scrollYOffset = 0;
        setVisibility(GONE);
        invalidate();
    }

    void disable() {
        lineStarts = new int[0];
        lineMarkIdx = new int[0];
        lineCount = 0;
        setVisibility(GONE);
    }

    void setHiLine(int ln) {
        if (hiLine != ln) {
            hiLine = ln;
            invalidate();
        }
    }

    void setScrollYOffset(int sy) {
        int next = Math.max(0, sy);
        if (scrollYOffset != next) {
            scrollYOffset = next;
            if (getVisibility() == VISIBLE) invalidate();
        }
    }

    void setHunks(List<ViewerModels.GitHunkMark> list) {
        hunks = list == null ? List.of() : list;
        rebuildMarkIndex();
        invalidate();
    }

    void setLines(int[] starts) {
        lineStarts = starts;
        lineCount = starts.length;
        if (getVisibility() != VISIBLE) setVisibility(VISIBLE);
        if (labels.length < lineCount) {
            int o = labels.length;
            labels = Arrays.copyOf(labels, lineCount);
            for (int i = o; i < lineCount; i++) {
                labels[i] = Integer.toString(i + 1);
            }
        }
        rebuildMarkIndex();
        if (recomputeWidth(false)) requestLayout();
        invalidate();
    }

    void postWidthSyncIfNeeded() {
        if (desiredW != getWidth() && !widthSyncPosted) {
            widthSyncPosted = true;
            post(() -> {
                widthSyncPosted = false;
                if (desiredW != getWidth()) requestLayout();
            });
        }
    }

    private void rebuildMarkIndex() {
        trailingDelIdx = -1;
        if (lineCount <= 0 || hunks.isEmpty()) {
            lineMarkIdx = new int[0];
            return;
        }
        if (lineMarkIdx.length < lineCount) lineMarkIdx = new int[lineCount];
        Arrays.fill(lineMarkIdx, 0, lineCount, -1);
        for (int h = 0; h < hunks.size(); h++) {
            ViewerModels.GitHunkMark mk = hunks.get(h);
            if (mk.kind() == ViewerModels.GitHunkMark.Kind.DELETED) {
                if (mk.startLine() > lineCount) trailingDelIdx = h;
                else if (mk.startLine() >= 1) lineMarkIdx[mk.startLine() - 1] = h;
            } else {
                int end = Math.min(lineCount, mk.endLine());
                for (int ln = Math.max(1, mk.startLine()); ln <= end; ln++) {
                    lineMarkIdx[ln - 1] = h;
                }
            }
        }
    }

    private boolean recomputeWidth(boolean force) {
        int d = lineCount < 10 ? 1 : lineCount < 100 ? 2 : lineCount < 1000 ? 3 : lineCount < 10000 ? 4 : 5;
        if (!force && d == cachedDigits && desiredW > 0) return false;
        cachedDigits = d;
        int textW = lineCount > 0 ? (int) Math.ceil(numP.measureText(labels[lineCount - 1])) : 0;
        int nw = padL + textW + padR + borderPx;
        if (nw != desiredW) {
            desiredW = nw;
            return true;
        }
        return false;
    }

    @Override
    protected void onMeasure(int ws, int hs) {
        setMeasuredDimension(
            resolveSize(desiredW, ws),
            resolveSize(getSuggestedMinimumHeight(), hs)
        );
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        c.drawRect(0f, 0f, w, h, bgP);
        Layout l = edit.getLayout();
        if (l != null && lineCount > 0) {
            drawVisibleLines(c, l, w, h);
        }
        if (w > borderPx) c.drawRect(w - borderPx, 0f, w, h, borderP);
    }

    private void drawVisibleLines(Canvas c, Layout l, int w, int h) {
        int visTop = scrollYOffset;
        int visBot = scrollYOffset + h;
        int y = edit.getTotalPaddingTop();
        int lc = l.getLineCount();
        int tl = l.getText() == null ? 0 : l.getText().length();
        int lo = 0;
        int hi = lineCount;
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            int lineTop = y + l.getLineTop(l.getLineForOffset(Math.min(lineStarts[m], tl)));
            if (lineTop < visTop) lo = m + 1;
            else hi = m;
        }
        float x = w - padR - borderPx;
        for (int i = Math.max(0, lo - 1); i < lineCount; i++) {
            int st = Math.min(lineStarts[i], tl);
            int v0 = l.getLineForOffset(st);
            if (v0 < 0 || v0 >= lc) continue;
            int docTop = y + l.getLineTop(v0);
            if (docTop > visBot) break;
            int v1 = i + 1 < lineCount
                ? l.getLineForOffset(Math.max(st, Math.min(lineStarts[i + 1] - 1, tl)))
                : lc - 1;
            int docBot = y + l.getLineBottom(Math.min(lc - 1, Math.max(v0, v1)));
            if (docBot < visTop) continue;
            float drawTop = docTop - scrollYOffset;
            float drawBot = docBot - scrollYOffset;
            c.drawText(labels[i], x, y + l.getLineBaseline(v0) - scrollYOffset, hiLine == i + 1 ? hiP : numP);
            int mi = i < lineMarkIdx.length ? lineMarkIdx[i] : -1;
            if (mi >= 0 && mi < hunks.size()) {
                ViewerModels.GitHunkMark mk = hunks.get(mi);
                if (mk.kind() == ViewerModels.GitHunkMark.Kind.DELETED) {
                    drawDelTri(c, drawTop);
                } else {
                    markP.setColor(mk.kind() == ViewerModels.GitHunkMark.Kind.ADDED ? addCol : modCol);
                    c.drawRect(markLeft, drawTop, markLeft + barW, Math.max(drawTop + 2f, drawBot), markP);
                }
            }
        }
        if (trailingDelIdx >= 0 && trailingDelIdx < hunks.size() && lc > 0) {
            int docEy = y + l.getLineBottom(lc - 1);
            if (docEy + triHalf >= visTop && docEy - triHalf <= visBot) {
                drawDelTri(c, docEy - scrollYOffset);
            }
        }
    }

    private void drawDelTri(Canvas c, float cy) {
        markP.setColor(delCol);
        triPath.rewind();
        triPath.moveTo(markLeft, cy - triHalf);
        triPath.lineTo(markLeft + triW, cy);
        triPath.lineTo(markLeft, cy + triHalf);
        triPath.close();
        c.drawPath(triPath, markP);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (hunks.isEmpty() || lineCount <= 0) return false;
        int act = ev.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            downX = ev.getX();
            downY = ev.getY();
            return true;
        }
        if (act == MotionEvent.ACTION_UP && Math.hypot(ev.getX() - downX, ev.getY() - downY) <= touchSlop) {
            ViewerModels.GitHunkMark hit = hitTestHunk(ev.getY() + scrollYOffset);
            if (hit != null) {
                if (onHunkClick != null) onHunkClick.accept(hit);
                return true;
            }
        }
        return act == MotionEvent.ACTION_MOVE;
    }

    private ViewerModels.GitHunkMark hitTestHunk(float py) {
        Layout l = edit.getLayout();
        if (l == null || lineCount <= 0) return null;
        int y = edit.getTotalPaddingTop();
        int lc = l.getLineCount();
        if (trailingDelIdx >= 0 && trailingDelIdx < hunks.size() && lc > 0
                && Math.abs(py - (y + l.getLineBottom(lc - 1))) <= hitTol) {
            return hunks.get(trailingDelIdx);
        }
        int vLine = Math.max(0, Math.min(l.getLineForVertical(Math.max(0, Math.round(py) - y)), lc - 1));
        int off = l.getLineStart(vLine);
        int lo = 0;
        int hi = lineCount - 1;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (lineStarts[m] <= off) lo = m + 1;
            else hi = m - 1;
        }
        int idx = Math.max(0, hi);
        if (idx < lineMarkIdx.length && lineMarkIdx[idx] >= 0) {
            return hunks.get(lineMarkIdx[idx]);
        }
        if (idx + 1 < lineMarkIdx.length && lineMarkIdx[idx + 1] >= 0
                && hunks.get(lineMarkIdx[idx + 1]).kind() == ViewerModels.GitHunkMark.Kind.DELETED) {
            int tl = l.getText() == null ? 0 : l.getText().length();
            int nextTop = y + l.getLineTop(l.getLineForOffset(Math.min(lineStarts[idx + 1], tl)));
            if (Math.abs(py - nextTop) <= hitTol) return hunks.get(lineMarkIdx[idx + 1]);
        }
        return null;
    }
}
