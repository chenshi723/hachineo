package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Canvas;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import ha.chi.neo.ui.model.EnergyModels;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiColorTokens;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** 原生「用量」零 onDraw 分配自绘 Canvas 图表集合（14 日柱图 / 模型占比条 / 耗电卡与曲线 / KPI 网格）。 */
public final class UsageChartsView {
    public static final int[] MODEL_COLORS = UiColorTokens.usageModelChartColors();
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private UsageChartsView() {}

    /** 响应式 KPI 网格（窄屏 2×2、宽屏 4×1 或 3×1）。 */
    public static final class KpiGrid extends ViewGroup {
        private int gapPx;
        private int cols = 2;
        private final int[] rowH = new int[4];

        public KpiGrid(Context ctx, int gapPx) {
            super(ctx);
            this.gapPx = gapPx;
        }

        public void setGapPx(int px) {
            gapPx = Math.max(0, px);
            requestLayout();
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int avail = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED
                    ? getResources().getDisplayMetrics().widthPixels
                    : MeasureSpec.getSize(ws);
            int vis = 0;
            for (int i = 0; i < getChildCount(); i++) {
                if (getChildAt(i).getVisibility() != GONE) {
                    vis++;
                }
            }
            float density = Math.max(1f, getResources().getDisplayMetrics().density);
            cols = vis <= 1 ? 1 : (avail / density >= 620f ? Math.min(4, vis) : 2);
            int cw = Math.max(1, (avail - gapPx * (cols - 1)) / cols);
            int rows = (vis + cols - 1) / cols;
            int cwS = MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY);
            int chS = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            for (int r = 0; r < rows; r++) {
                rowH[r] = 0;
            }
            int idx = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) {
                    continue;
                }
                c.measure(cwS, chS);
                int r = idx++ / cols;
                if (c.getMeasuredHeight() > rowH[r]) {
                    rowH[r] = c.getMeasuredHeight();
                }
            }
            idx = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) {
                    continue;
                }
                int rh = rowH[idx++ / cols];
                if (c.getMeasuredHeight() != rh) {
                    c.measure(cwS, MeasureSpec.makeMeasureSpec(rh, MeasureSpec.EXACTLY));
                }
            }
            int totH = 0;
            for (int r = 0; r < rows; r++) {
                totH += rowH[r] + (r > 0 ? gapPx : 0);
            }
            setMeasuredDimension(resolveSize(avail, ws), resolveSize(totH, hs));
        }

        @Override
        protected void onLayout(boolean chg, int l, int t, int r, int b) {
            int avail = Math.max(0, r - l);
            int cw = Math.max(1, (avail - gapPx * (cols - 1)) / cols);
            int y = 0;
            int idx = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) {
                    continue;
                }
                int row = idx / cols;
                int col = idx++ % cols;
                if (col == 0 && row > 0) {
                    y += rowH[row - 1] + gapPx;
                }
                int left = col * (cw + gapPx);
                c.layout(left, y, left + cw, y + rowH[row]);
            }
        }
    }

    /** 最近 14 天每日 token 柱状图（零 onDraw 分配，今天用 t.accent，支持触控/拖动浮泡提示）。 */
    public static final class DailyBarChartView extends View {
        private final UsageChartsHelper.DailyBarState state;

        public DailyBarChartView(Context ctx, NativeTheme t) {
            super(ctx);
            this.state = new UsageChartsHelper.DailyBarState(this, ctx, t);
        }

        public void applyTheme(NativeTheme t) {
            state.applyTheme(t);
        }

        public void setData(List<UsageModels.DailyPoint> days) {
            state.setData(days);
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            setMeasuredDimension(
                    resolveSize(getSuggestedMinimumWidth(), ws),
                    resolveSize(state.preferredHeightPx(), hs));
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            state.onSizeChanged(w, h);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            return state.onTouchEvent(ev);
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }

        @Override
        protected void onDraw(Canvas c) {
            state.draw(c);
        }
    }

    /** 14 日表格视图构造器（对齐 11-usage.js:317 倒序日期 / 轮 / tokens）。 */
    public static LinearLayout buildDailyTableView(Context ctx, NativeTheme t, List<UsageModels.DailyPoint> days) {
        return UsageModelBarHelper.buildDailyTableView(ctx, t, days);
    }

    /** 按型号水平堆叠占比条 + 图例（前 3 型号 + 其他，零 onDraw 分配）。 */
    public static final class ModelStackedBarView extends LinearLayout {
        private final UsageModelBarHelper.ModelBarStripView strip;
        private final LinearLayout legendBox;
        private NativeTheme theme;
        private List<UsageModels.NameValue> lastItems = List.of();

        public ModelStackedBarView(Context ctx, NativeTheme t) {
            super(ctx);
            setOrientation(VERTICAL);
            strip = new UsageModelBarHelper.ModelBarStripView(ctx, t);
            addView(strip, new LayoutParams(MP, WC));
            legendBox = new LinearLayout(ctx);
            legendBox.setOrientation(VERTICAL);
            addView(legendBox, new LayoutParams(MP, WC));
            applyTheme(t);
        }

        public void applyTheme(NativeTheme t) {
            if (t == null) {
                return;
            }
            theme = t;
            strip.applyTheme(t);
            setData(lastItems);
        }

        public boolean setData(List<UsageModels.NameValue> sorted) {
            lastItems = sorted == null ? List.of() : sorted;
            return UsageModelBarHelper.bindModelStackedBar(getContext(), theme, strip, legendBox, lastItems);
        }
    }

    /** 耗电图表视图（零 onDraw 分配，支持 24h 电量曲线+充电带 / 单序列柱图 / 亮屏+前台叠柱）。 */
    public static final class EnergyChartView extends View {
        public static final int MODE_BATTERY_LINE = 0;
        public static final int MODE_SINGLE_BAR = 1;
        public static final int MODE_STACKED_SCREEN_FG = 2;

        private final UsageEnergyChartHelper state;

        public EnergyChartView(Context ctx, NativeTheme t, int mode) {
            super(ctx);
            this.state = new UsageEnergyChartHelper(this, t, mode);
        }

        public void setOnBarTap(IntConsumer cb) {
            state.setOnBarTap(cb);
        }

        public void setSelectedIndex(int idx) {
            state.setSelectedIndex(idx);
        }

        public void applyTheme(NativeTheme t) {
            state.applyTheme(t);
        }

        public boolean setBatteryData(List<EnergyModels.BatterySample> levels, long nowMs) {
            return state.setBatteryData(levels, nowMs);
        }

        public boolean setBarData(
                List<EnergyModels.EnergyBar> bars, String view, boolean stackedScreenFg, boolean isDropPct) {
            return state.setBarData(bars, view, stackedScreenFg, isDropPct);
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            setMeasuredDimension(
                    resolveSize(getSuggestedMinimumWidth(), ws),
                    resolveSize(state.preferredHeightPx(), hs));
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            state.onSizeChanged(w, h);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            return state.onTouchEvent(ev);
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }

        @Override
        protected void onDraw(Canvas c) {
            state.draw(c);
        }
    }

    /** 今天耗电卡片与可展开明细面板（小时/日/周 3 图 + Shizuku 系统估算板 + 跳转设备设置）。 */
    public static final class EnergySectionView extends LinearLayout {
        private final UsageEnergySectionHelper ctrl;

        public EnergySectionView(Context ctx, NativeTheme t) {
            super(ctx);
            setOrientation(VERTICAL);
            setClipChildren(false);
            setClipToPadding(false);
            this.ctrl = new UsageEnergySectionHelper(this, ctx, t);
        }

        public boolean isDetailOpen() {
            return ctrl.isDetailOpen();
        }

        public String currentView() {
            return ctrl.currentView();
        }

        public boolean ensureDetailOpen() {
            return ctrl.ensureDetailOpen();
        }

        public void setCallbacks(Consumer<String> onView, Runnable onToggle, Runnable onSys, Runnable onDevSet) {
            ctrl.setCallbacks(onView, onToggle, onSys, onDevSet);
        }

        public void syncCopy() {
            ctrl.syncCopy();
        }

        public void applyTheme(NativeTheme t) {
            ctrl.applyTheme(t);
        }

        public void bind(
                EnergyModels.EnergyReport today,
                String errToday,
                EnergyModels.EnergyReport detail,
                String errDetail,
                EnergyModels.EnergySystemStats sys,
                boolean queryingSys,
                String errSys) {
            ctrl.bind(today, errToday, detail, errDetail, sys, queryingSys, errSys);
        }
    }
}
