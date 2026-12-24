package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeTokens;
import java.util.List;

/** 用量页 14 日柱图绘制状态与通用图表绘制工具（零 onDraw 分配）。 */
final class UsageChartsHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private UsageChartsHelper() {}

    /** 14 日每日 token 柱状图的预分配绘制与触控状态（零 onDraw 分配）。 */
    static final class DailyBarState {
        private final View host;
        private final Paint gridP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint axisP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hitP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipBgP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipTxtP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path barPath = new Path();
        private final RectF barRect = new RectF();
        private final RectF tipRect = new RectF();
        private final float[] barRadii = new float[8];
        private final long[] values = new long[14];
        private final String[] xLabels = new String[14];
        private final String[] tips = new String[14];
        private final String[] yLabels = new String[8];
        private final double[] yTicks = new double[8];
        private final float touchSlop;

        private NativeTheme theme;
        private int count;
        private int yTickCount;
        private int selIdx = -1;
        private int accentCol;
        private int dimCol;
        private double yMax = 1.0;
        private float downX;
        private float downY;
        private float chartL;
        private float chartT;
        private float chartR;
        private float chartB;
        private float barCornerPx;
        private boolean movedHoriz;

        DailyBarState(View host, Context ctx, NativeTheme t) {
            this.host = host;
            this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
            gridP.setStyle(Paint.Style.STROKE);
            barP.setStyle(Paint.Style.FILL);
            hitP.setStyle(Paint.Style.FILL);
            tipBgP.setStyle(Paint.Style.FILL);
            applyTheme(t);
        }

        void applyTheme(NativeTheme t) {
            if (t == null) {
                return;
            }
            theme = t;
            accentCol = t.accent;
            dimCol = SkinPageMetrics.accentDimColor(t.tokens, t.dark);
            barCornerPx = t.dpF(4f);
            gridP.setColor(t.divider);
            gridP.setStrokeWidth(t.borderPx(1f));
            gridP.setPathEffect(new DashPathEffect(new float[] { t.dpF(2f), t.dpF(3f) }, 0f));
            axisP.setColor(t.tokens.fg3Decor);
            axisP.setTypeface(t.monoTypeface);
            axisP.setTextSize(spPx(host, t, 10.5f));
            hitP.setColor(ThemeTokens.withAlpha(t.fg, 0x0D));
            tipBgP.setColor(t.fg);
            tipTxtP.setColor(t.bg);
            tipTxtP.setTypeface(t.uiTypeface);
            tipTxtP.setTextSize(spPx(host, t, 11.5f));
            host.invalidate();
        }

        void setData(List<UsageModels.DailyPoint> days) {
            count = days == null ? 0 : Math.min(14, days.size());
            selIdx = -1;
            long maxV = 1L;
            String unused = NativeTheme.t("没用");
            for (int i = 0; i < count; i++) {
                UsageModels.DailyPoint p = days.get(i);
                values[i] = p.tokens();
                if (p.tokens() > maxV) {
                    maxV = p.tokens();
                }
                xLabels[i] = String.valueOf(p.dayOfMonth());
                String dt = (p.month0() + 1) + "/" + p.dayOfMonth();
                if (p.tokens() > 0L) {
                    tips[i] = dt + "：" + UsageModels.formatCompactTokens(p.tokens())
                            + " tokens · " + NativeTheme.f("{0} 轮", p.turns());
                } else {
                    tips[i] = dt + "：" + unused;
                }
            }
            double step = UsageModels.niceYStep(maxV);
            yMax = step * Math.ceil(maxV / step);
            yTickCount = 0;
            for (double v = 0.0; v <= yMax + 1e-6 && yTickCount < yTicks.length; v += step) {
                yTicks[yTickCount] = v;
                yLabels[yTickCount++] = UsageModels.formatCompactTokens(Math.round(v));
            }
            host.invalidate();
        }

        int preferredHeightPx() {
            return theme != null ? theme.dp(186) : 360;
        }

        void onSizeChanged(int w, int h) {
            float d = theme != null ? theme.density : 1f;
            chartL = 42f * d;
            chartT = 26f * d;
            chartR = Math.max(chartL + 1f, w - 4f * d);
            chartB = Math.max(chartT + 1f, h - 22f * d);
        }

        boolean onTouchEvent(MotionEvent ev) {
            if (count <= 0) {
                return false;
            }
            int act = ev.getActionMasked();
            float x = ev.getX();
            float y = ev.getY();
            if (act == MotionEvent.ACTION_DOWN) {
                downX = x;
                downY = y;
                movedHoriz = false;
                int hit = indexForX(x);
                if (hit >= 0) {
                    selIdx = (selIdx == hit) ? -1 : hit;
                    host.invalidate();
                    return true;
                }
                return false;
            }
            if (act == MotionEvent.ACTION_MOVE) {
                float dx = Math.abs(x - downX);
                float dy = Math.abs(y - downY);
                if (!movedHoriz && dy > touchSlop && dy > dx) {
                    selIdx = -1;
                    host.invalidate();
                    return false;
                }
                if (dx > touchSlop) {
                    movedHoriz = true;
                    if (host.getParent() != null) {
                        host.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                }
                if (movedHoriz) {
                    int hit = indexForX(x);
                    if (hit >= 0 && hit != selIdx) {
                        selIdx = hit;
                        host.invalidate();
                    }
                }
                return true;
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                if (host.getParent() != null) {
                    host.getParent().requestDisallowInterceptTouchEvent(false);
                }
                if (act == MotionEvent.ACTION_CANCEL && selIdx >= 0) {
                    selIdx = -1;
                    host.invalidate();
                } else if (act == MotionEvent.ACTION_UP) {
                    host.performClick();
                }
            }
            return true;
        }

        private int indexForX(float x) {
            if (count <= 0 || x < chartL || x > chartR) {
                return -1;
            }
            return Math.max(0, Math.min(count - 1, (int) ((x - chartL) / ((chartR - chartL) / count))));
        }

        void draw(Canvas c) {
            if (theme == null || count <= 0) {
                return;
            }
            float cw = chartR - chartL;
            float ch = chartB - chartT;
            if (cw <= 1f || ch <= 1f) {
                return;
            }
            float d = theme.density;
            float slot = cw / count;
            float pad = Math.min(3f * d, slot * 0.2f);
            float bw = Math.max(2f, slot - 2f * pad);
            axisP.setTextAlign(Paint.Align.RIGHT);
            for (int i = 0; i < yTickCount; i++) {
                float py = (float) (chartT + ch * (1.0 - yTicks[i] / yMax));
                c.drawLine(chartL, py, chartR, py, gridP);
                c.drawText(yLabels[i], chartL - 6f * d, py + 3.5f * d, axisP);
            }
            axisP.setTextAlign(Paint.Align.CENTER);
            for (int i = 0; i < count; i++) {
                float sx = chartL + i * slot;
                if (i == selIdx) {
                    c.drawRect(sx, chartT, sx + slot, chartB, hitP);
                }
                float h = (float) ((values[i] / yMax) * ch);
                if (h > 0.5f) {
                    float bx = sx + pad;
                    float top = chartB - h;
                    float r = Math.min(barCornerPx, Math.min(h, bw * 0.5f));
                    barP.setColor(i == count - 1 ? accentCol : dimCol);
                    barRect.set(bx, top, bx + bw, chartB);
                    if (r > 0.5f) {
                        setRadii(barRadii, r, r, 0f, 0f);
                        barPath.rewind();
                        barPath.addRoundRect(barRect, barRadii, Path.Direction.CW);
                        c.drawPath(barPath, barP);
                    } else {
                        c.drawRect(barRect, barP);
                    }
                }
                if ((i & 1) == 1) {
                    c.drawText(xLabels[i], sx + slot * 0.5f, chartB + 14f * d, axisP);
                }
            }
            if (selIdx >= 0 && selIdx < count && tips[selIdx] != null) {
                float cx = chartL + (selIdx + 0.5f) * slot;
                float top = Math.max(2f * d, (float) (chartB - (values[selIdx] / yMax) * ch) - 28f * d);
                drawTip(c, theme, tipBgP, tipTxtP, tipRect, tips[selIdx], cx, top, host.getWidth(), 22f * d);
            }
        }
    }

    static LinearLayout.LayoutParams mlp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    static float spPx(View v, NativeTheme t, float sp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp), v.getResources().getDisplayMetrics());
    }

    static void setRadii(float[] r, float tl, float tr, float br, float bl) {
        r[0] = tl;
        r[1] = tl;
        r[2] = tr;
        r[3] = tr;
        r[4] = br;
        r[5] = br;
        r[6] = bl;
        r[7] = bl;
    }

    static void drawTip(
            Canvas c,
            NativeTheme t,
            Paint bgP,
            Paint txtP,
            RectF rect,
            String tip,
            float cx,
            float top,
            float viewW,
            float boxH) {
        float d = t.density;
        float tw = txtP.measureText(tip);
        float boxW = Math.min(viewW - 8f * d, tw + 16f * d);
        float lx = Math.max(4f * d, Math.min(viewW - 4f * d - boxW, cx - boxW * 0.5f));
        float cr = t.dpF(6f);
        rect.set(lx, top, lx + boxW, top + boxH);
        c.drawRoundRect(rect, cr, cr, bgP);
        c.save();
        c.clipRect(rect);
        txtP.setTextAlign(Paint.Align.CENTER);
        float ty = top + boxH * 0.5f - (txtP.descent() + txtP.ascent()) * 0.5f;
        c.drawText(tip, lx + boxW * 0.5f, ty, txtP);
        c.restore();
    }

    static TextView makeTv(
            Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono, int grav, String text) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setGravity(grav);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(mono ? t.monoTypeface : (bold ? t.uiBoldTypeface : t.uiTypeface));
        if (mono) {
            tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        }
        tv.setTextColor(col);
        tv.setText(text);
        return tv;
    }
}
