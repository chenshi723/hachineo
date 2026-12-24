package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.List;

/**
 * 窄屏自动折行流式容器（RTL 感知、跳过 GONE、支持 padding；供操作栏与徽标条防止窄屏与大字号裁剪）。
 */
public final class FlowRow extends ViewGroup {
    public record ChildSpec(int width, int height, boolean gone) {}
    public record MeasureResult(int width, int height, int rowCount) {}
    public record ChildPlacement(int left, int top, int right, int bottom) {}

    private static final class LineCursor {
        int x, y, rowH, usedW, rows;
        boolean hasVisible;

        int place(int cw, int ch, int maxW, int hGap, int vGap) {
            int w = Math.max(0, cw);
            int h = Math.max(0, ch);
            if (!hasVisible) {
                hasVisible = true;
                rows = 1;
            } else if (x > 0 && x + hGap + w > maxW) {
                y += rowH + vGap;
                x = 0;
                rowH = 0;
                rows++;
            }
            int start = x > 0 ? x + hGap : 0;
            x = start + w;
            rowH = Math.max(rowH, h);
            usedW = Math.max(usedW, x);
            return start;
        }

        int contentHeight() { return hasVisible ? (y + rowH) : 0; }
    }

    private final int hGap;
    private final int vGap;

    public FlowRow(Context ctx, int hGap, int vGap) {
        super(ctx);
        this.hGap = Math.max(0, hGap);
        this.vGap = Math.max(0, vGap);
        setClipChildren(false);
        setClipToPadding(false);
    }

    public int horizontalGap() { return hGap; }
    public int verticalGap() { return vGap; }

    public static int childLeft(int totalW, int padL, int padR, int startInRow, int childW, boolean rtl) {
        return rtl ? (totalW - padR - startInRow - childW) : (padL + startInRow);
    }

    public static MeasureResult computeMeasure(
        int maxContentWidth, int hGap, int vGap, int padL, int padT, int padR, int padB, List<ChildSpec> children
    ) {
        int hg = Math.max(0, hGap);
        int vg = Math.max(0, vGap);
        int pl = Math.max(0, padL);
        int pt = Math.max(0, padT);
        int pr = Math.max(0, padR);
        int pb = Math.max(0, padB);
        int maxW = maxContentWidth < 0 ? Integer.MAX_VALUE : maxContentWidth;
        LineCursor cur = new LineCursor();
        if (children != null) {
            for (ChildSpec c : children) {
                if (c == null || c.gone()) continue;
                cur.place(c.width(), c.height(), maxW, hg, vg);
            }
        }
        return new MeasureResult(cur.usedW + pl + pr, cur.contentHeight() + pt + pb, cur.rows);
    }

    public static List<ChildPlacement> computeLayout(
        int totalWidth, int hGap, int vGap, int padL, int padT, int padR, boolean rtl, List<ChildSpec> children
    ) {
        int hg = Math.max(0, hGap);
        int vg = Math.max(0, vGap);
        int pl = Math.max(0, padL);
        int pt = Math.max(0, padT);
        int pr = Math.max(0, padR);
        int avail = Math.max(0, totalWidth - pl - pr);
        LineCursor cur = new LineCursor();
        cur.y = pt;
        List<ChildPlacement> out = new ArrayList<>(children == null ? 0 : children.size());
        if (children != null) {
            for (ChildSpec c : children) {
                if (c == null || c.gone()) {
                    out.add(null);
                    continue;
                }
                int cw = Math.max(0, c.width());
                int ch = Math.max(0, c.height());
                int st = cur.place(cw, ch, avail, hg, vg);
                int cl = childLeft(totalWidth, pl, pr, st, cw, rtl);
                out.add(new ChildPlacement(cl, cur.y, cl + cw, cur.y + ch));
            }
        }
        return out;
    }

    @Override
    protected void onMeasure(int ws, int hs) {
        int pl = getPaddingLeft(), pr = getPaddingRight(), pt = getPaddingTop(), pb = getPaddingBottom();
        int maxW = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED
            ? Integer.MAX_VALUE : Math.max(0, MeasureSpec.getSize(ws) - pl - pr);
        int cwSpec = maxW == Integer.MAX_VALUE
            ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            : MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST);
        int chSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        LineCursor cur = new LineCursor();
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            if (c.getVisibility() == GONE) continue;
            c.measure(cwSpec, chSpec);
            cur.place(c.getMeasuredWidth(), c.getMeasuredHeight(), maxW, hGap, vGap);
        }
        setMeasuredDimension(resolveSize(cur.usedW + pl + pr, ws), resolveSize(cur.contentHeight() + pt + pb, hs));
    }

    @Override
    protected void onLayout(boolean chg, int l, int t, int r, int b) {
        int totalW = r - l;
        int pl = getPaddingLeft(), pr = getPaddingRight();
        int avail = Math.max(0, totalW - pl - pr);
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        LineCursor cur = new LineCursor();
        cur.y = getPaddingTop();
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            if (c.getVisibility() == GONE) continue;
            int cw = c.getMeasuredWidth(), ch = c.getMeasuredHeight();
            int st = cur.place(cw, ch, avail, hGap, vGap);
            int cl = childLeft(totalW, pl, pr, st, cw, rtl);
            c.layout(cl, cur.y, cl + cw, cur.y + ch);
        }
    }
}
