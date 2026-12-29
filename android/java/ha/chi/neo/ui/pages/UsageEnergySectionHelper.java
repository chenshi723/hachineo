package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.EnergyModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** 耗电卡片与可展开明细面板的视图控制器（供 UsageChartsView.EnergySectionView 持有）。 */
final class UsageEnergySectionHelper {
    private static final int MP = UsageChartsHelper.MP;
    private static final int WC = UsageChartsHelper.WC;

    private final LinearLayout host;
    private final ImageView iconIv;
    private final TextView titleTv;
    private final TextView subTv;
    private final TextView moreBtn;
    private final TextView noteTv;
    private final TextView batTv;
    private final TextView capTv;
    private final TextView sysBtn;
    private final LinearLayout kpiRow;
    private final LinearLayout detailBox;
    private final LinearLayout chartsBox;
    private final LinearLayout sysBox;
    private final FormControlsKit.SegmentedBar viewSeg;
    private final UsageChartsView.EnergyChartView batChart;
    private final UsageChartsView.EnergyChartView dropChart;
    private final UsageChartsView.EnergyChartView cpuChart;
    private final UsageChartsView.EnergyChartView screenChart;

    private NativeTheme theme;
    private boolean detailOpen;
    private boolean sysBusy;
    private int selIdx = -1;
    private String curView = EnergyModels.VIEW_HOUR;
    private String todayErr = "";
    private String detailErr = "";
    private String sysErr = "";
    private EnergyModels.EnergyReport todayRep;
    private EnergyModels.EnergyReport detailRep;
    private EnergyModels.EnergySystemStats sysStats;
    private Consumer<String> onViewChange;
    private Runnable onToggleDetail;
    private Runnable onQuerySys;
    private Runnable onOpenDeviceSet;

    UsageEnergySectionHelper(LinearLayout host, Context ctx, NativeTheme t) {
        this.host = host;
        this.theme = t;

        detailBox = new LinearLayout(ctx);
        detailBox.setOrientation(LinearLayout.VERTICAL);
        detailBox.setVisibility(View.GONE);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        iconIv = new ImageView(ctx);
        iconIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        titleTv = UsageChartsHelper.makeTv(ctx, t, 15f, true, t.fg, false, Gravity.START, "");
        subTv = UsageChartsHelper.makeTv(ctx, t, 12.5f, false, t.fgMuted, false, Gravity.START, "");
        moreBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, () -> {
            detailOpen = !detailOpen;
            render();
            if (detailOpen && onToggleDetail != null) {
                onToggleDetail.run();
            }
        });
        head.addView(iconIv, UsageChartsHelper.mlp(t.dp(18), t.dp(18), 0, 0, t.dp(6), 0));
        head.addView(titleTv, UsageChartsHelper.mlp(WC, WC, 0, 0, t.dp(8), 0));
        head.addView(subTv, new LinearLayout.LayoutParams(0, WC, 1f));
        head.addView(moreBtn, new LinearLayout.LayoutParams(WC, WC));
        host.addView(head, UsageChartsHelper.mlp(MP, WC, 0, 0, 0, t.dp(10)));

        kpiRow = new LinearLayout(ctx);
        kpiRow.setOrientation(LinearLayout.HORIZONTAL);
        host.addView(kpiRow, new LinearLayout.LayoutParams(MP, WC));

        noteTv = UsageChartsHelper.makeTv(ctx, t, 12f, false, t.tokens.fg3Decor, false, Gravity.START, "");
        host.addView(noteTv, UsageChartsHelper.mlp(MP, WC, 0, t.dp(6), 0, 0));

        LinearLayout dh = new LinearLayout(ctx);
        dh.setOrientation(LinearLayout.HORIZONTAL);
        dh.setGravity(Gravity.CENTER_VERTICAL);
        viewSeg = new FormControlsKit.SegmentedBar(ctx, t);
        batTv = UsageChartsHelper.makeTv(ctx, t, 12f, false, t.tokens.fg3Decor, false, Gravity.END, "");
        dh.addView(viewSeg, new LinearLayout.LayoutParams(WC, WC));
        dh.addView(batTv, new LinearLayout.LayoutParams(0, WC, 1f));
        detailBox.addView(dh, UsageChartsHelper.mlp(MP, WC, 0, t.dp(12), 0, t.dp(6)));

        chartsBox = new LinearLayout(ctx);
        chartsBox.setOrientation(LinearLayout.VERTICAL);
        detailBox.addView(chartsBox, new LinearLayout.LayoutParams(MP, WC));

        batChart = new UsageChartsView.EnergyChartView(ctx, t, UsageChartsView.EnergyChartView.MODE_BATTERY_LINE);
        dropChart = new UsageChartsView.EnergyChartView(ctx, t, UsageChartsView.EnergyChartView.MODE_SINGLE_BAR);
        cpuChart = new UsageChartsView.EnergyChartView(ctx, t, UsageChartsView.EnergyChartView.MODE_SINGLE_BAR);
        screenChart = new UsageChartsView.EnergyChartView(
                ctx, t, UsageChartsView.EnergyChartView.MODE_STACKED_SCREEN_FG);

        IntConsumer tap = idx -> {
            selIdx = (selIdx == idx) ? -1 : idx;
            dropChart.setSelectedIndex(selIdx);
            cpuChart.setSelectedIndex(selIdx);
            screenChart.setSelectedIndex(selIdx);
            updateCaption();
        };
        dropChart.setOnBarTap(tap);
        cpuChart.setOnBarTap(tap);
        screenChart.setOnBarTap(tap);

        viewSeg.setOnSelect(v -> {
            String nv = EnergyModels.normalizeView(v);
            if (!nv.equals(curView)) {
                curView = nv;
                selIdx = -1;
                dropChart.setSelectedIndex(-1);
                cpuChart.setSelectedIndex(-1);
                screenChart.setSelectedIndex(-1);
                if (onViewChange != null) {
                    onViewChange.accept(nv);
                }
            }
        });

        capTv = UsageChartsHelper.makeTv(ctx, t, 12f, false, t.tokens.fg3Decor, false, Gravity.START, "");
        detailBox.addView(capTv, UsageChartsHelper.mlp(MP, WC, 0, t.dp(6), 0, 0));

        sysBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, () -> {
            if (onQuerySys != null) {
                onQuerySys.run();
            }
        });
        detailBox.addView(sysBtn, UsageChartsHelper.mlp(WC, WC, 0, t.dp(10), 0, 0));

        sysBox = new LinearLayout(ctx);
        sysBox.setOrientation(LinearLayout.VERTICAL);
        detailBox.addView(sysBox, UsageChartsHelper.mlp(MP, WC, 0, t.dp(6), 0, 0));
        host.addView(detailBox, new LinearLayout.LayoutParams(MP, WC));

        syncCopy();
        applyTheme(t);
    }

    boolean isDetailOpen() {
        return detailOpen;
    }

    String currentView() {
        return curView;
    }

    boolean ensureDetailOpen() {
        if (detailOpen) {
            return false;
        }
        detailOpen = true;
        render();
        return true;
    }

    void setCallbacks(Consumer<String> onView, Runnable onToggle, Runnable onSys, Runnable onDevSet) {
        onViewChange = onView;
        onToggleDetail = onToggle;
        onQuerySys = onSys;
        onOpenDeviceSet = onDevSet;
    }

    void syncCopy() {
        titleTv.setText(NativeTheme.t("耗电"));
        subTv.setText(NativeTheme.t("今天"));
        moreBtn.setText(NativeTheme.t("明细"));
        viewSeg.setOptions(
                new String[] { EnergyModels.VIEW_HOUR, EnergyModels.VIEW_DAY, EnergyModels.VIEW_WEEK },
                new String[] { NativeTheme.t("小时"), NativeTheme.t("日"), NativeTheme.t("周") });
        viewSeg.setSelected(curView);
        sysBtn.setText(NativeTheme.t("系统估算（需要 Shizuku）"));
    }

    void applyTheme(NativeTheme t) {
        if (t == null) {
            return;
        }
        theme = t;
        ThemeIcons.applyTo(iconIv, "ic_battery", t.fgSub);
        PageShellKit.StyledButton.styleButton(moreBtn, t, "ghost", true);
        PageShellKit.StyledButton.styleButton(sysBtn, t, "ghost", true);
        viewSeg.applyTheme(t);
        batChart.applyTheme(t);
        dropChart.applyTheme(t);
        cpuChart.applyTheme(t);
        screenChart.applyTheme(t);
        titleTv.setTextColor(t.fg);
        subTv.setTextColor(t.fgMuted);
        noteTv.setTextColor(t.tokens.fg3Decor);
        batTv.setTextColor(t.tokens.fg3Decor);
        capTv.setTextColor(t.tokens.fg3Decor);
        render();
    }

    void bind(
            EnergyModels.EnergyReport today,
            String errToday,
            EnergyModels.EnergyReport detail,
            String errDetail,
            EnergyModels.EnergySystemStats sys,
            boolean queryingSys,
            String errSys) {
        if (detail == null || detailRep == null || !detail.view().equals(detailRep.view())) {
            selIdx = -1;
        }
        todayRep = today;
        todayErr = errToday == null ? "" : errToday;
        detailRep = detail;
        detailErr = errDetail == null ? "" : errDetail;
        sysStats = sys;
        sysBusy = queryingSys;
        sysErr = errSys == null ? "" : errSys;
        render();
    }

    private void render() {
        Context ctx = host.getContext();
        kpiRow.removeAllViews();
        EnergyModels.EnergyBar b = todayRep != null ? todayRep.latestBar() : null;
        if (todayRep != null) {
            if (todayRep.nativeLayer()) {
                String dropVal = b != null && b.dropPct() > 0.0 ? EnergyModels.formatPct1(b.dropPct()) : "—";
                String screenVal = b != null && b.screenSec() > 0.0
                        ? EnergyModels.formatDuration(Math.round(b.screenSec() * 1000.0))
                        : "—";
                addKpi(ctx, dropVal, NativeTheme.t("电量"));
                addKpi(ctx, screenVal, NativeTheme.t("亮屏"));
            }
            String cpuVal = b != null && b.cpuSec() > 0.0
                    ? EnergyModels.formatDuration(Math.round(b.cpuSec() * 1000.0))
                    : "—";
            addKpi(ctx, cpuVal, NativeTheme.t("本应用 CPU"));
            noteTv.setTextColor(theme.tokens.fg3Decor);
            String note;
            if (todayRep.nativeLayer()) {
                note = energyCpuNote(NativeTheme.isCodex());
            } else {
                note = NativeTheme.t("这个版本没有原生层，只记 CPU 时间（电量、亮屏要 HachiNeo）。")
                        .replace("HachiNeo", NativeTheme.appLabel());
            }
            noteTv.setText(note);
        } else {
            noteTv.setTextColor(todayErr.isEmpty() ? theme.tokens.fg3Decor : theme.errColor);
            noteTv.setText(todayErr.isEmpty() ? UiCopy.reading() : ("✗ " + todayErr));
        }

        detailBox.setVisibility(detailOpen ? View.VISIBLE : View.GONE);
        if (!detailOpen) {
            return;
        }
        chartsBox.removeAllViews();
        if (detailRep == null || !curView.equals(detailRep.view())) {
            batTv.setText("");
            if (detailErr.isEmpty()) {
                capTv.setTextColor(theme.tokens.fg3Decor);
                capTv.setText(UiCopy.reading());
            } else {
                capTv.setText("");
                chartsBox.addView(UsageChartsHelper.makeTv(
                        ctx, theme, 12.5f, false, theme.errColor, false, Gravity.START, "✗ " + detailErr));
                chartsBox.addView(
                        PageShellKit.StyledButton.makeButton(ctx, theme, UiCopy.retry(), "ghost", true, () -> {
                            if (onToggleDetail != null) {
                                onToggleDetail.run();
                            }
                        }),
                        UsageChartsHelper.mlp(WC, WC, 0, theme.dp(6), 0, 0));
            }
            renderSys();
            return;
        }

        EnergyModels.BatteryNow bn = detailRep.battery();
        if (bn != null) {
            List<String> bs = new ArrayList<>();
            bs.add(NativeTheme.f("电池 {0}", Math.round(bn.levelPct()) + "%"));
            bs.add(NativeTheme.t(bn.charging() ? "充电中" : "放电中"));
            String ma = bn.formattedMa();
            if (!ma.isEmpty()) {
                bs.add(ma);
            }
            batTv.setText(String.join(" · ", bs));
        } else {
            batTv.setText("");
        }

        if (EnergyModels.VIEW_HOUR.equals(detailRep.view())
                && batChart.setBatteryData(detailRep.levels(), detailRep.nowMs())) {
            addChart(NativeTheme.t("电量"), NativeTheme.t("充电"), batChart);
        } else if (!EnergyModels.VIEW_HOUR.equals(detailRep.view())
                && detailRep.nativeLayer()
                && dropChart.setBarData(detailRep.bars(), detailRep.view(), false, true)) {
            addChart(NativeTheme.t("整机掉电"), "", dropChart);
        }
        if (cpuChart.setBarData(detailRep.bars(), detailRep.view(), false, false)) {
            addChart(NativeTheme.t("本应用 CPU 时间"), "", cpuChart);
        }
        if (detailRep.nativeLayer() && screenChart.setBarData(detailRep.bars(), detailRep.view(), true, false)) {
            addChart(
                    NativeTheme.t("亮屏时间"),
                    NativeTheme.t("亮屏") + " / " + NativeTheme.t("本应用在前台"),
                    screenChart);
        }
        if (!detailRep.hasAnyData()) {
            chartsBox.addView(UsageChartsHelper.makeTv(
                    ctx,
                    theme,
                    12f,
                    false,
                    theme.tokens.fg3Decor,
                    false,
                    Gravity.START,
                    NativeTheme.t("刚开始记录，每 5 分钟采一次，过一会儿再来看。")));
        }
        if (!detailRep.nativeLayer()) {
            String noNative = NativeTheme.t("这个版本没有原生层，只记 CPU 时间（电量、亮屏、前台时长要 HachiNeo）。")
                    .replace("HachiNeo", NativeTheme.appLabel());
            chartsBox.addView(UsageChartsHelper.makeTv(
                    ctx, theme, 12f, false, theme.tokens.fg3Decor, false, Gravity.START, noNative));
        }
        dropChart.setSelectedIndex(selIdx);
        cpuChart.setSelectedIndex(selIdx);
        screenChart.setSelectedIndex(selIdx);
        updateCaption();
        renderSys();
    }

    static String energyCpuNote(boolean codex) {
        return codex
                ? NativeTheme.t("电量是整机今天掉了多少；CPU 是本应用（含 Codex 和它跑的命令）实际干活的时间。")
                : NativeTheme.t("电量是整机今天掉了多少；CPU 是本应用（含 Antigravity 和它跑的命令）实际干活的时间。");
    }

    private void addKpi(Context ctx, String val, String label) {
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, theme.dp(4), theme.dp(10), theme.dp(4));
        col.addView(UsageChartsHelper.makeTv(ctx, theme, 19f, true, theme.fg, true, Gravity.START, val));
        col.addView(UsageChartsHelper.makeTv(ctx, theme, 12f, false, theme.tokens.fg3Decor, false, Gravity.START, label));
        kpiRow.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
    }

    private void addChart(String title, String leg, View ch) {
        Context ctx = host.getContext();
        LinearLayout h = new LinearLayout(ctx);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.addView(
                UsageChartsHelper.makeTv(ctx, theme, 12f, false, theme.fgSub, false, Gravity.START, title),
                new LinearLayout.LayoutParams(0, WC, 1f));
        if (!leg.isEmpty()) {
            h.addView(
                    UsageChartsHelper.makeTv(ctx, theme, 11.5f, false, theme.tokens.fg3Decor, false, Gravity.END, leg),
                    new LinearLayout.LayoutParams(WC, WC));
        }
        chartsBox.addView(h, UsageChartsHelper.mlp(MP, WC, 0, theme.dp(8), 0, theme.dp(2)));
        chartsBox.addView(ch, new LinearLayout.LayoutParams(MP, WC));
    }

    private void updateCaption() {
        UsageEnergyChartHelper.bindCaption(capTv, theme, detailRep, detailErr, selIdx);
    }

    private void renderSys() {
        UsageEnergyChartHelper.bindSystemStats(
                host.getContext(), theme, sysBtn, sysBox, sysBusy, sysErr, sysStats, onOpenDeviceSet);
    }
}
