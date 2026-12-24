package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.theme.NativeTheme;
import java.util.List;
import java.util.Locale;

/** 14 日用量表格与按型号水平堆叠占比条自绘视图（零 onDraw 分配）。 */
final class UsageModelBarHelper {
    private static final int MP = UsageChartsHelper.MP;
    private static final int WC = UsageChartsHelper.WC;

    private UsageModelBarHelper() {}

    static LinearLayout buildDailyTableView(Context ctx, NativeTheme t, List<UsageModels.DailyPoint> days) {
        LinearLayout table = new LinearLayout(ctx);
        table.setOrientation(LinearLayout.VERTICAL);
        table.addView(makeTableRow(ctx, t, NativeTheme.t("日期"), NativeTheme.t("轮"), "tokens", true));
        if (days != null) {
            for (int i = days.size() - 1; i >= 0; i--) {
                UsageModels.DailyPoint p = days.get(i);
                String dt = String.format(Locale.ROOT, "%02d/%02d", p.month0() + 1, p.dayOfMonth());
                String turns = p.turns() > 0L ? String.valueOf(p.turns()) : "—";
                String toks = p.tokens() > 0L ? UsageModels.formatCompactTokens(p.tokens()) : "—";
                table.addView(makeTableRow(ctx, t, dt, turns, toks, false));
            }
        }
        return table;
    }

    private static View makeTableRow(
            Context ctx, NativeTheme t, String c1, String c2, String c3, boolean hdr) {
        LinearLayout wrap = new LinearLayout(ctx);
        LinearLayout row = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(t.dp(4), t.dp(6), t.dp(4), t.dp(6));
        int col = hdr ? t.tokens.fg3Decor : t.fg;
        row.addView(
                UsageChartsHelper.makeTv(ctx, t, 13f, hdr, col, false, Gravity.START, c1),
                new LinearLayout.LayoutParams(0, WC, 1.2f));
        row.addView(
                UsageChartsHelper.makeTv(ctx, t, 13f, hdr, col, !hdr, Gravity.END, c2),
                new LinearLayout.LayoutParams(0, WC, 0.8f));
        row.addView(
                UsageChartsHelper.makeTv(ctx, t, 13f, hdr, col, !hdr, Gravity.END, c3),
                new LinearLayout.LayoutParams(0, WC, 1f));
        wrap.addView(row, new LinearLayout.LayoutParams(MP, WC));
        View div = new View(ctx);
        div.setBackgroundColor(t.divider);
        wrap.addView(div, new LinearLayout.LayoutParams(MP, t.borderPx(1f)));
        return wrap;
    }

    static boolean bindModelStackedBar(
            Context ctx,
            NativeTheme theme,
            ModelBarStripView strip,
            LinearLayout legendBox,
            List<UsageModels.NameValue> items) {
        legendBox.removeAllViews();
        long sum = 0L;
        for (UsageModels.NameValue nv : items) {
            sum += nv.value();
        }
        if (sum <= 0L) {
            strip.clear();
            return false;
        }
        int n = Math.min(3, items.size());
        int parts = n + (items.size() > 3 ? 1 : 0);
        String[] names = new String[parts];
        float[] fracs = new float[parts];
        int[] pcts = new int[parts];
        int[] cols = new int[parts];
        for (int i = 0; i < n; i++) {
            UsageModels.NameValue nv = items.get(i);
            names[i] = UsageModels.prettyModel(nv.name());
            fracs[i] = (float) nv.value() / sum;
            pcts[i] = Math.max(1, Math.round(fracs[i] * 100f));
            cols[i] = UsageChartsView.MODEL_COLORS[i];
        }
        if (items.size() > 3) {
            long oth = 0L;
            for (int i = 3; i < items.size(); i++) {
                oth += items.get(i).value();
            }
            names[n] = NativeTheme.t("其他");
            fracs[n] = (float) oth / sum;
            pcts[n] = Math.max(1, Math.round(fracs[n] * 100f));
            cols[n] = UsageChartsView.MODEL_COLORS[3];
        }
        strip.setSegments(names, fracs, pcts, cols);

        LinearLayout curRow = null;
        for (int i = 0; i < parts; i++) {
            if ((i & 1) == 0) {
                curRow = new LinearLayout(ctx);
                curRow.setOrientation(LinearLayout.HORIZONTAL);
                curRow.setGravity(Gravity.CENTER_VERTICAL);
                legendBox.addView(curRow, UsageChartsHelper.mlp(MP, WC, 0, theme.dp(i == 0 ? 8 : 4), 0, 0));
            }
            LinearLayout item = new LinearLayout(ctx);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            View sw = new View(ctx);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(cols[i]);
            gd.setCornerRadius(theme.dpF(2f));
            sw.setBackground(gd);
            item.addView(sw, UsageChartsHelper.mlp(theme.dp(8), theme.dp(8), 0, 0, theme.dp(6), 0));
            TextView tv = UsageChartsHelper.makeTv(
                    ctx, theme, 12.5f, false, theme.fgSub, false, Gravity.START, names[i] + " " + pcts[i] + "%");
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            item.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
            LinearLayout.LayoutParams ilp = UsageChartsHelper.mlp(0, WC, 0, 0, (i & 1) == 0 ? theme.dp(10) : 0, 0);
            ilp.weight = 1f;
            curRow.addView(item, ilp);
        }
        return true;
    }

    /** 按型号水平堆叠占比条自绘视图（零 onDraw 分配）。 */
    static final class ModelBarStripView extends View {
        private final Paint segP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipBgP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipTxtP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path segPath = new Path();
        private final RectF segRect = new RectF();
        private final RectF tipRect = new RectF();
        private final float[] radii = new float[8];
        private final float[] fracs = new float[4];
        private final float[] segL = new float[4];
        private final float[] segR = new float[4];
        private final int[] cols = new int[4];
        private final String[] tips = new String[4];
        private NativeTheme theme;
        private int segCount;
        private int selIdx = -1;

        ModelBarStripView(Context ctx, NativeTheme t) {
            super(ctx);
            segP.setStyle(Paint.Style.FILL);
            tipBgP.setStyle(Paint.Style.FILL);
            applyTheme(t);
        }

        void applyTheme(NativeTheme t) {
            if (t == null) {
                return;
            }
            theme = t;
            tipBgP.setColor(t.fg);
            tipTxtP.setColor(t.bg);
            tipTxtP.setTypeface(t.uiTypeface);
            tipTxtP.setTextSize(UsageChartsHelper.spPx(this, t, 11.5f));
            invalidate();
        }

        void clear() {
            segCount = 0;
            selIdx = -1;
            invalidate();
        }

        void setSegments(String[] names, float[] f, int[] pcts, int[] c) {
            segCount = Math.min(4, names.length);
            selIdx = -1;
            for (int i = 0; i < segCount; i++) {
                fracs[i] = f[i];
                cols[i] = c[i];
                tips[i] = names[i] + "：" + pcts[i] + "%";
            }
            invalidate();
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int h = theme != null ? theme.dp(selIdx >= 0 ? 40 : 16) : 32;
            setMeasuredDimension(resolveSize(getSuggestedMinimumWidth(), ws), resolveSize(h, hs));
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (segCount <= 0) {
                return false;
            }
            if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                float x = ev.getX();
                int hit = -1;
                for (int i = 0; i < segCount; i++) {
                    if (x >= segL[i] && x <= segR[i]) {
                        hit = i;
                        break;
                    }
                }
                int next = (hit == selIdx) ? -1 : hit;
                if (next != selIdx) {
                    selIdx = next;
                    requestLayout();
                    invalidate();
                }
                performClick();
                return true;
            }
            return ev.getActionMasked() == MotionEvent.ACTION_DOWN;
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (theme == null || segCount <= 0) {
                return;
            }
            float w = getWidth();
            float h = getHeight();
            float d = theme.density;
            if (w <= 0f || h <= 0f) {
                return;
            }
            float gap = 2f * d;
            float barH = 14f * d;
            float barT = h - barH;
            float cr = theme.dpF(4f);
            float avail = Math.max(1f, w - gap * (segCount - 1));
            float x = 0f;
            for (int i = 0; i < segCount; i++) {
                float sw = (i == segCount - 1)
                        ? Math.max(3f * d, w - x)
                        : Math.max(3f * d, avail * fracs[i]);
                segL[i] = Math.min(w, x);
                segR[i] = Math.max(segL[i], Math.min(w, segL[i] + sw));
                if (segR[i] > segL[i]) {
                    segP.setColor(cols[i]);
                    segRect.set(segL[i], barT, segR[i], barT + barH);
                    float rl = i == 0 ? cr : 0f;
                    float rr = i == segCount - 1 ? cr : 0f;
                    if (rl > 0f || rr > 0f) {
                        UsageChartsHelper.setRadii(radii, rl, rr, rr, rl);
                        segPath.rewind();
                        segPath.addRoundRect(segRect, radii, Path.Direction.CW);
                        c.drawPath(segPath, segP);
                    } else {
                        c.drawRect(segRect, segP);
                    }
                }
                x = segR[i] + gap;
            }
            if (selIdx >= 0 && selIdx < segCount && tips[selIdx] != null) {
                float cx = (segL[selIdx] + segR[selIdx]) * 0.5f;
                UsageChartsHelper.drawTip(c, theme, tipBgP, tipTxtP, tipRect, tips[selIdx], cx, 0f, w, 20f * d);
            }
        }
    }
}
