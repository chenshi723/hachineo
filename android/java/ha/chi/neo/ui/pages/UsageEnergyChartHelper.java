package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.EnergyModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.function.IntConsumer;

/** 耗电图表视图的预分配几何与绘制状态（零 onDraw 分配，供 UsageChartsView.EnergyChartView 持有）。 */
final class UsageEnergyChartHelper {
    private final View host;
    private final Paint gridP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lineP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bandP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint areaP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path linePath = new Path();
    private final Path areaPath = new Path();
    private final RectF rect = new RectF();
    private final float[] bandX0 = new float[64];
    private final float[] bandX1 = new float[64];
    private final float[] hourFracs = new float[5];
    private final float[] pVals = new float[32];
    private final float[] sVals = new float[32];
    private final String[] hourLabels = new String[5];
    private final String[] xLabels = new String[32];

    private NativeTheme theme;
    private int mode;
    private int bandCount;
    private int hourTickCount;
    private int barCount;
    private int labelEvery = 6;
    private int selIdx = -1;
    private float maxVal;
    private float barCornerPx;
    private String maxLabel = "";
    private long winStartMs;
    private long winSpanMs = EnergyModels.WINDOW_24H_MS;
    private List<List<EnergyModels.BatterySample>> levelSegs = List.of();
    private List<EnergyModels.TimeBand> chargeBands = List.of();
    private IntConsumer onBarTap;

    UsageEnergyChartHelper(View host, NativeTheme t, int mode) {
        this.host = host;
        this.mode = mode;
        gridP.setStyle(Paint.Style.STROKE);
        fillP.setStyle(Paint.Style.FILL);
        lineP.setStyle(Paint.Style.STROKE);
        lineP.setStrokeJoin(Paint.Join.ROUND);
        lineP.setStrokeCap(Paint.Cap.ROUND);
        bandP.setStyle(Paint.Style.FILL);
        areaP.setStyle(Paint.Style.FILL);
        applyTheme(t);
    }

    void setOnBarTap(IntConsumer cb) {
        onBarTap = cb;
    }

    void setSelectedIndex(int idx) {
        if (selIdx != idx) {
            selIdx = idx;
            host.invalidate();
        }
    }

    void applyTheme(NativeTheme t) {
        if (t == null) {
            return;
        }
        theme = t;
        barCornerPx = t.dpF(2f);
        gridP.setColor(t.divider);
        gridP.setStrokeWidth(t.borderPx(0.8f));
        axisP.setColor(t.tokens.fg3Decor);
        axisP.setTypeface(t.monoTypeface);
        axisP.setTextSize(UsageChartsHelper.spPx(host, t, 9.5f));
        lineP.setColor(t.okColor);
        lineP.setStrokeWidth(t.dpF(1.6f));
        areaP.setColor(ThemeTokens.withAlpha(t.okColor, 0x24));
        bandP.setColor(ThemeTokens.withAlpha(t.okColor, 0x38));
        host.invalidate();
    }

    boolean setBatteryData(List<EnergyModels.BatterySample> levels, long nowMs) {
        mode = UsageChartsView.EnergyChartView.MODE_BATTERY_LINE;
        winSpanMs = EnergyModels.WINDOW_24H_MS;
        winStartMs = nowMs - winSpanMs;
        levelSegs = EnergyModels.splitLevelSegments(levels, EnergyModels.LEVEL_GAP_BREAK_MS);
        chargeBands = EnergyModels.extractChargingBands(levels, EnergyModels.LEVEL_GAP_BREAK_MS);
        hourTickCount = 0;
        Calendar cal = Calendar.getInstance(TimeZone.getDefault());
        for (int h = 0; h < 24 && hourTickCount < hourLabels.length; h += 6) {
            cal.setTimeInMillis(nowMs - (24L - h) * 3_600_000L);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            long ts = cal.getTimeInMillis() + 3_600_000L;
            cal.setTimeInMillis(ts);
            hourFracs[hourTickCount] = (float) (ts - winStartMs) / winSpanMs;
            hourLabels[hourTickCount++] = String.format(Locale.ROOT, "%02d", cal.get(Calendar.HOUR_OF_DAY));
        }
        rebuildBatteryGeometry(host.getWidth(), host.getHeight());
        host.invalidate();
        return !levelSegs.isEmpty();
    }

    boolean setBarData(
            List<EnergyModels.EnergyBar> bars, String view, boolean stackedScreenFg, boolean isDropPct) {
        mode = stackedScreenFg
                ? UsageChartsView.EnergyChartView.MODE_STACKED_SCREEN_FG
                : UsageChartsView.EnergyChartView.MODE_SINGLE_BAR;
        labelEvery = EnergyModels.labelIntervalForView(view);
        barCount = bars == null ? 0 : Math.min(32, bars.size());
        maxVal = 0f;
        TimeZone tz = TimeZone.getDefault();
        for (int i = 0; i < barCount; i++) {
            EnergyModels.EnergyBar b = bars.get(i);
            float p = stackedScreenFg
                    ? (float) b.screenSec()
                    : (float) (isDropPct ? b.dropPct() : b.cpuSec());
            float s = stackedScreenFg ? (float) b.fgSec() : 0f;
            pVals[i] = p;
            sVals[i] = s;
            if (p > maxVal) {
                maxVal = p;
            }
            if (s > maxVal) {
                maxVal = s;
            }
            xLabels[i] = EnergyModels.labelForBar(b, view, false, tz);
        }
        maxLabel = maxVal > 0f
                ? (isDropPct ? EnergyModels.formatPct1(maxVal) : EnergyModels.formatDuration(Math.round(maxVal * 1000.0)))
                : "";
        host.invalidate();
        return maxVal > 0f;
    }

    int preferredHeightPx() {
        return theme != null ? theme.dp(106) : 210;
    }

    void onSizeChanged(int w, int h) {
        if (mode == UsageChartsView.EnergyChartView.MODE_BATTERY_LINE) {
            rebuildBatteryGeometry(w, h);
        }
    }

    private void rebuildBatteryGeometry(int w, int h) {
        linePath.rewind();
        areaPath.rewind();
        bandCount = 0;
        if (w <= 0 || h <= 0 || theme == null) {
            return;
        }
        float d = theme.density;
        float top = 12f * d;
        float bot = Math.max(top + 1f, h - 18f * d);
        float ch = bot - top;
        for (EnergyModels.TimeBand tb : chargeBands) {
            if (bandCount >= bandX0.length) {
                break;
            }
            bandX0[bandCount] = Math.max(0f, ((float) (tb.startMs() - winStartMs) / winSpanMs) * w);
            bandX1[bandCount] = Math.min(w, ((float) (tb.endMs() - winStartMs) / winSpanMs) * w);
            if (bandX1[bandCount] > bandX0[bandCount]) {
                bandCount++;
            }
        }
        for (List<EnergyModels.BatterySample> seg : levelSegs) {
            if (seg.size() < 2) {
                continue;
            }
            float lastX = 0f;
            for (int i = 0; i < seg.size(); i++) {
                EnergyModels.BatterySample s = seg.get(i);
                float px = ((float) (s.tsMs() - winStartMs) / winSpanMs) * w;
                float py = bot - (s.levelPct() / 100f) * ch;
                if (i == 0) {
                    linePath.moveTo(px, py);
                    areaPath.moveTo(px, bot);
                    areaPath.lineTo(px, py);
                } else {
                    linePath.lineTo(px, py);
                    areaPath.lineTo(px, py);
                }
                lastX = px;
            }
            areaPath.lineTo(lastX, bot);
            areaPath.close();
        }
    }

    boolean onTouchEvent(MotionEvent ev) {
        if (mode == UsageChartsView.EnergyChartView.MODE_BATTERY_LINE || barCount <= 0 || onBarTap == null) {
            return false;
        }
        if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
            float w = host.getWidth();
            if (w > 0f) {
                int idx = Math.max(0, Math.min(barCount - 1, (int) (ev.getX() / (w / barCount))));
                onBarTap.accept(idx);
            }
            host.performClick();
            return true;
        }
        return ev.getActionMasked() == MotionEvent.ACTION_DOWN;
    }

    void draw(Canvas c) {
        if (theme == null) {
            return;
        }
        float w = host.getWidth();
        float h = host.getHeight();
        float d = theme.density;
        if (w <= 0f || h <= 0f) {
            return;
        }
        float top = 12f * d;
        float bot = Math.max(top + 1f, h - 18f * d);
        float ch = bot - top;
        if (mode == UsageChartsView.EnergyChartView.MODE_BATTERY_LINE) {
            drawBatteryLine(c, w, h, d, top, bot, ch);
            return;
        }
        if (barCount <= 0 || maxVal <= 0f) {
            return;
        }
        drawBars(c, w, h, d, top, bot, ch);
    }

    private void drawBatteryLine(Canvas c, float w, float h, float d, float top, float bot, float ch) {
        axisP.setTextAlign(Paint.Align.RIGHT);
        float y50 = bot - ch * 0.5f;
        c.drawLine(0f, top, w, top, gridP);
        c.drawText("100%", w, top - 2f * d, axisP);
        c.drawLine(0f, y50, w, y50, gridP);
        c.drawText("50%", w, y50 - 2f * d, axisP);
        c.drawLine(0f, bot, w, bot, gridP);
        c.drawText("0%", w, bot - 2f * d, axisP);
        for (int i = 0; i < bandCount; i++) {
            c.drawRect(bandX0[i], top, bandX1[i], bot, bandP);
        }
        c.drawPath(areaPath, areaP);
        c.drawPath(linePath, lineP);
        axisP.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < hourTickCount; i++) {
            float px = hourFracs[i] * w;
            if (px >= 10f * d && px <= w - 10f * d) {
                c.drawText(hourLabels[i], px, h - 3f * d, axisP);
            }
        }
    }

    private void drawBars(Canvas c, float w, float h, float d, float top, float bot, float ch) {
        c.drawLine(0f, top, w, top, gridP);
        c.drawLine(0f, bot, w, bot, gridP);
        axisP.setTextAlign(Paint.Align.RIGHT);
        c.drawText(maxLabel, w, top - 2f * d, axisP);

        float slot = w / barCount;
        float bw = Math.max(2f * d, slot * 0.68f);
        boolean stacked = mode == UsageChartsView.EnergyChartView.MODE_STACKED_SCREEN_FG;
        int pCol = stacked ? ThemeTokens.withAlpha(theme.tokens.fg3Decor, 0x73) : theme.accent;
        int sCol = theme.tokens.toolColor;
        axisP.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < barCount; i++) {
            float x = i * slot + (slot - bw) * 0.5f;
            boolean dim = selIdx >= 0 && selIdx != i;
            float hp = (pVals[i] / maxVal) * ch;
            if (hp > 0f) {
                fillP.setColor(dim ? ThemeTokens.withAlpha(pCol, ((pCol >>> 24) * 3) / 10) : pCol);
                rect.set(x, bot - Math.max(hp, 1f * d), x + bw, bot);
                c.drawRoundRect(rect, barCornerPx, barCornerPx, fillP);
            }
            if (stacked) {
                float hs = (sVals[i] / maxVal) * ch;
                if (hs > 0f) {
                    fillP.setColor(dim ? ThemeTokens.withAlpha(sCol, 0x4D) : sCol);
                    rect.set(x, bot - Math.max(hs, 1f * d), x + bw, bot);
                    c.drawRoundRect(rect, barCornerPx, barCornerPx, fillP);
                }
            }
            if (i % labelEvery == 0 && xLabels[i] != null) {
                c.drawText(xLabels[i], i * slot + slot * 0.5f, h - 3f * d, axisP);
            }
        }
    }

    static void bindCaption(
            TextView capTv, NativeTheme theme, EnergyModels.EnergyReport detailRep, String detailErr, int selIdx) {
        if (detailRep == null) {
            return;
        }
        if (!detailErr.isEmpty()) {
            capTv.setTextColor(theme.errColor);
            capTv.setText("✗ " + detailErr);
            return;
        }
        EnergyModels.EnergyBar tot = detailRep.sumSelected(selIdx);
        String hd;
        if (selIdx >= 0 && selIdx < detailRep.bars().size()) {
            hd = EnergyModels.labelForBar(detailRep.bars().get(selIdx), detailRep.view(), true, TimeZone.getDefault());
        } else {
            String key = EnergyModels.VIEW_DAY.equals(detailRep.view())
                    ? "近 14 天"
                    : (EnergyModels.VIEW_WEEK.equals(detailRep.view()) ? "近 12 周" : "近 24 小时");
            hd = NativeTheme.t(key);
        }
        List<String> ps = new ArrayList<>();
        ps.add(NativeTheme.f("本应用 CPU {0}", EnergyModels.formatDuration(Math.round(tot.cpuSec() * 1000.0))));
        if (detailRep.nativeLayer()) {
            ps.add(NativeTheme.f("前台 {0}", EnergyModels.formatDuration(Math.round(tot.fgSec() * 1000.0))));
            ps.add(NativeTheme.f("亮屏 {0}", EnergyModels.formatDuration(Math.round(tot.screenSec() * 1000.0))));
            ps.add(NativeTheme.f("整机掉电 {0}", tot.dropPct() > 0.0 ? EnergyModels.formatPct1(tot.dropPct()) : "—"));
        }
        capTv.setTextColor(theme.tokens.fg3Decor);
        capTv.setText(hd + " · " + String.join(" · ", ps));
    }

    static void bindSystemStats(
            Context ctx,
            NativeTheme theme,
            TextView sysBtn,
            LinearLayout sysBox,
            boolean sysBusy,
            String sysErr,
            EnergyModels.EnergySystemStats sysStats,
            Runnable onOpenDeviceSet) {
        sysBtn.setEnabled(!sysBusy);
        sysBtn.setAlpha(sysBusy ? 0.45f : 1f);
        sysBox.removeAllViews();
        if (sysBusy) {
            sysBox.addView(UsageChartsHelper.makeTv(
                    ctx, theme, 12f, false, theme.tokens.fg3Decor, false, Gravity.START, NativeTheme.t("正在向系统查询…")));
            return;
        }
        if (!sysErr.isEmpty()) {
            sysBox.addView(UsageChartsHelper.makeTv(
                    ctx,
                    theme,
                    12.5f,
                    false,
                    theme.errColor,
                    false,
                    Gravity.START,
                    NativeTheme.f("查不到：{0}（要先到 设置 → 设备与权限 开好 Shizuku）", sysErr)));
            sysBox.addView(
                    PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("去设置"), "ghost", true, () -> {
                        if (onOpenDeviceSet != null) {
                            onOpenDeviceSet.run();
                        }
                    }),
                    UsageChartsHelper.mlp(UsageChartsHelper.WC, UsageChartsHelper.WC, 0, theme.dp(6), 0, 0));
            return;
        }
        if (sysStats == null) {
            return;
        }
        EnergyModels.SysMe me = sysStats.me();
        String ago = EnergyModels.formatDuration(sysStats.sinceMs());
        String sum = me != null
                ? NativeTheme.f(
                        "系统估算（自上次充满，{0}）：本应用约 {1} mAh，占整机已用 {2} mAh 的 {3}；其中屏幕 {4} mAh。在 {5} 个应用里排第 {6}。",
                        ago,
                        Math.round(me.mah()),
                        Math.round(sysStats.usedMah()),
                        sysStats.mySharePercent(),
                        Math.round(me.screenMah()),
                        sysStats.appCount(),
                        me.rank())
                : NativeTheme.f(
                        "系统估算（自上次充满，{0}）：整机已用 {1} mAh，本应用没有记录。",
                        ago,
                        Math.round(sysStats.usedMah()));
        sysBox.addView(UsageChartsHelper.makeTv(ctx, theme, 12f, false, theme.fgSub, false, Gravity.START, sum));
        for (EnergyModels.SysAppEntry a : sysStats.top()) {
            LinearLayout r = new LinearLayout(ctx);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setPadding(0, theme.dp(3), 0, theme.dp(3));
            r.addView(
                    UsageChartsHelper.makeTv(
                            ctx, theme, 12.5f, a.me(), a.me() ? theme.accent : theme.fgSub, false, Gravity.START, a.name()),
                    new LinearLayout.LayoutParams(0, UsageChartsHelper.WC, 1f));
            r.addView(
                    UsageChartsHelper.makeTv(
                            ctx, theme, 12.5f, false, theme.fg, true, Gravity.END, EnergyModels.formatMah1(a.mah())),
                    new LinearLayout.LayoutParams(UsageChartsHelper.WC, UsageChartsHelper.WC));
            sysBox.addView(r);
        }
        String at = new SimpleDateFormat("M/d HH:mm", UsagePosterRenderer.appLocale()).format(new Date(sysStats.atMs()));
        String foot = NativeTheme.f(
                "安卓把亮屏时的屏幕耗电记在前台应用头上，开着看得越久排名越靠前；CPU 那部分才是应用自己干活用掉的。{0} 查询。", at);
        sysBox.addView(
                UsageChartsHelper.makeTv(ctx, theme, 11.5f, false, theme.tokens.fg3Decor, false, Gravity.START, foot),
                UsageChartsHelper.mlp(UsageChartsHelper.MP, UsageChartsHelper.WC, 0, theme.dp(4), 0, 0));
    }
}
