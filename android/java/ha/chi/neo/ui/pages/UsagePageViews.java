package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

/** 用量页骨架视图构建、主题刷新与静态文案同步器（供 UsagePageView 持有）。 */
final class UsagePageViews {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    interface ViewCallbacks {
        void onRefreshAccount();
        void onSelectQuotaGroup(String key);
        void onSelectDailyView(String view);
        void onEnergyViewChange(String view);
        void onEnergyToggleDetail();
        void onQuerySystemEnergy();
        void onOpenDeviceSettings();
        void onOpenPoster();
        void onExportCsv();
        void onOpenManage();
    }

    final PageShellKit.BannerView errBanner;
    final UsageChartsView.EnergySectionView energyCard;
    final LinearLayout acctCard;
    final LinearLayout acctCurBox;
    final LinearLayout acctOthersBox;
    final LinearLayout dailyCard;
    final LinearLayout dailyTableBox;
    final LinearLayout modelsCard;
    final LinearLayout topCard;
    final LinearLayout topList;
    final GradientDrawable[] cardGds = new GradientDrawable[5];
    final TextView acctTitleTv;
    final TextView acctNameTv;
    final TextView acctRefBtn;
    final TextView warnLblTv;
    final TextView dailyTitleTv;
    final TextView dailySubTv;
    final TextView modelsTitleTv;
    final TextView modelsSubTv;
    final TextView topTitleTv;
    final TextView topSubTv;
    final TextView posterBtn;
    final TextView csvBtn;
    final TextView manageBtn;
    final TextView importTv;
    final FormControlsKit.ToggleSwitch warnSwitch;
    final FormControlsKit.SegmentedBar quotaGroupSeg;
    final FormControlsKit.SegmentedBar dailyViewSeg;
    final UsageChartsView.KpiGrid kpiGrid;
    final PageShellKit.KpiTile quotaTile;
    final PageShellKit.KpiTile todayTile;
    final PageShellKit.KpiTile monthTile;
    final PageShellKit.KpiTile cacheTile;
    final UsageChartsView.DailyBarChartView dailyChart;
    final UsageChartsView.ModelStackedBarView modelBar;

    UsagePageViews(Context ctx, NativeTheme theme, LinearLayout body, ViewCallbacks cb) {
        for (int i = 0; i < cardGds.length; i++) {
            cardGds[i] = new GradientDrawable();
        }
        errBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
        errBanner.setVisibility(View.GONE);
        body.addView(errBanner, mlp(MP, WC, 0, 0, 0, theme.dp(12)));

        acctCard = makeCard(ctx);
        acctTitleTv = makeTv(ctx, theme, 15f, true, theme.fg, false, "");
        acctNameTv = makeTv(ctx, theme, 13f, false, theme.fgMuted, false, "");
        acctRefBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, cb::onRefreshAccount);
        acctCard.addView(makeCardHead(ctx, theme, acctTitleTv, acctNameTv, acctRefBtn));
        acctCurBox = makeCol(ctx);
        acctCard.addView(acctCurBox, new LinearLayout.LayoutParams(MP, WC));
        acctOthersBox = makeCol(ctx);
        acctCard.addView(acctOthersBox, new LinearLayout.LayoutParams(MP, WC));

        LinearLayout warnRow = new LinearLayout(ctx);
        warnRow.setOrientation(LinearLayout.HORIZONTAL);
        warnRow.setGravity(Gravity.CENTER_VERTICAL);
        warnSwitch = new FormControlsKit.ToggleSwitch(ctx, theme);
        warnSwitch.setChecked(UsagePageHelper.readWarnEnabled(ctx));
        warnSwitch.setOnCheckedChange(
                on -> UiPrefsStore.putString(ctx.getApplicationContext(), "cc.qbWarn", "{\"quota\":" + on + "}"));
        warnLblTv = makeTv(ctx, theme, 13f, false, theme.fgSub, false, "");
        warnRow.addView(warnSwitch, mlp(WC, WC, 0, 0, theme.dp(10), 0));
        warnRow.addView(warnLblTv, new LinearLayout.LayoutParams(0, WC, 1f));
        acctCard.addView(warnRow, mlp(MP, WC, 0, theme.dp(12), 0, 0));
        body.addView(acctCard, mlp(MP, WC, 0, 0, 0, theme.dp(12)));

        kpiGrid = new UsageChartsView.KpiGrid(ctx, theme.dp(10));
        quotaTile = new PageShellKit.KpiTile(ctx, theme, "", "—", "");
        quotaTile.setVisibility(View.GONE);
        quotaGroupSeg = new FormControlsKit.SegmentedBar(ctx, theme);
        quotaGroupSeg.setCompact(true);
        quotaGroupSeg.setVisibility(View.GONE);
        quotaGroupSeg.setOnSelect(cb::onSelectQuotaGroup);
        quotaTile.addView(quotaGroupSeg, 1, mlp(WC, WC, 0, theme.dp(6), 0, 0));
        todayTile = new PageShellKit.KpiTile(ctx, theme, "", "0", "");
        monthTile = new PageShellKit.KpiTile(ctx, theme, "", "0", "");
        cacheTile = new PageShellKit.KpiTile(ctx, theme, "", "—", "");
        kpiGrid.addView(quotaTile);
        kpiGrid.addView(todayTile);
        kpiGrid.addView(monthTile);
        kpiGrid.addView(cacheTile);
        body.addView(kpiGrid, mlp(MP, WC, 0, 0, 0, theme.dp(12)));

        dailyCard = makeCard(ctx);
        dailyTitleTv = makeTv(ctx, theme, 15f, true, theme.fg, false, "");
        dailySubTv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, "");
        dailyViewSeg = new FormControlsKit.SegmentedBar(ctx, theme);
        dailyViewSeg.setOnSelect(cb::onSelectDailyView);
        dailyCard.addView(makeCardHead(ctx, theme, dailyTitleTv, dailySubTv, dailyViewSeg));
        dailyChart = new UsageChartsView.DailyBarChartView(ctx, theme);
        dailyTableBox = makeCol(ctx);
        dailyTableBox.setVisibility(View.GONE);
        dailyCard.addView(dailyChart, new LinearLayout.LayoutParams(MP, WC));
        dailyCard.addView(dailyTableBox, new LinearLayout.LayoutParams(MP, WC));
        body.addView(dailyCard, mlp(MP, WC, 0, 0, 0, theme.dp(12)));

        modelsCard = makeCard(ctx);
        modelsCard.setVisibility(View.GONE);
        modelsTitleTv = makeTv(ctx, theme, 15f, true, theme.fg, false, "");
        modelsSubTv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, "");
        modelsCard.addView(makeCardHead(ctx, theme, modelsTitleTv, modelsSubTv, null));
        modelBar = new UsageChartsView.ModelStackedBarView(ctx, theme);
        modelsCard.addView(modelBar, new LinearLayout.LayoutParams(MP, WC));
        body.addView(modelsCard, mlp(MP, WC, 0, 0, 0, theme.dp(12)));

        topCard = makeCard(ctx);
        topTitleTv = makeTv(ctx, theme, 15f, true, theme.fg, false, "");
        topSubTv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, "");
        topCard.addView(makeCardHead(ctx, theme, topTitleTv, topSubTv, null));
        topList = makeCol(ctx);
        topCard.addView(topList, new LinearLayout.LayoutParams(MP, WC));
        body.addView(topCard, mlp(MP, WC, 0, 0, 0, theme.dp(12)));

        energyCard = new UsageChartsView.EnergySectionView(ctx, theme);
        energyCard.setCallbacks(
                cb::onEnergyViewChange,
                cb::onEnergyToggleDetail,
                cb::onQuerySystemEnergy,
                cb::onOpenDeviceSettings);
        body.addView(energyCard, mlp(MP, WC, 0, 0, 0, theme.dp(12)));

        HorizontalScrollView actsScroll = new HorizontalScrollView(ctx);
        actsScroll.setHorizontalScrollBarEnabled(false);
        actsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout acts = new LinearLayout(ctx);
        acts.setOrientation(LinearLayout.HORIZONTAL);
        acts.setGravity(Gravity.CENTER_VERTICAL);
        posterBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "primary", false, cb::onOpenPoster);
        csvBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", false, cb::onExportCsv);
        manageBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", false, cb::onOpenManage);
        acts.addView(posterBtn, mlp(WC, WC, 0, 0, theme.dp(8), 0));
        acts.addView(csvBtn, mlp(WC, WC, 0, 0, theme.dp(8), 0));
        acts.addView(manageBtn, new LinearLayout.LayoutParams(WC, WC));
        actsScroll.addView(acts, new FrameLayout.LayoutParams(WC, WC));
        body.addView(actsScroll, new LinearLayout.LayoutParams(MP, WC));

        importTv = makeTv(ctx, theme, 12.5f, false, theme.tokens.fg3Decor, false, "");
        importTv.setVisibility(View.GONE);
        body.addView(importTv, mlp(MP, WC, 0, theme.dp(8), 0, 0));
    }

    void applyTheme(NativeTheme next) {
        View[] cards = { acctCard, dailyCard, modelsCard, topCard, energyCard };
        for (int i = 0; i < cards.length; i++) {
            PageShellKit.applyCardChrome(cards[i], next, cardGds[i], 14, 12);
        }
        errBanner.applyTheme(next);
        warnSwitch.applyTheme(next);
        quotaGroupSeg.applyTheme(next);
        dailyViewSeg.applyTheme(next);
        kpiGrid.setGapPx(next.dp(10));
        quotaTile.applyTheme(next);
        todayTile.applyTheme(next);
        monthTile.applyTheme(next);
        cacheTile.applyTheme(next);
        dailyChart.applyTheme(next);
        modelBar.applyTheme(next);
        energyCard.applyTheme(next);
        PageShellKit.StyledButton.styleButton(acctRefBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(posterBtn, next, "primary", false);
        PageShellKit.StyledButton.styleButton(csvBtn, next, "ghost", false);
        PageShellKit.StyledButton.styleButton(manageBtn, next, "ghost", false);
        for (TextView tv : new TextView[] { acctTitleTv, dailyTitleTv, modelsTitleTv, topTitleTv }) {
            styleTv(tv, next, 15f, true, next.fg);
        }
        for (TextView tv : new TextView[] { acctNameTv, dailySubTv, modelsSubTv, topSubTv }) {
            styleTv(tv, next, 12.5f, false, next.fgMuted);
        }
        styleTv(warnLblTv, next, 13f, false, next.fgSub);
        styleTv(importTv, next, 12.5f, false, next.tokens.fg3Decor);
    }

    void syncStaticCopy(boolean acctBusy, String dailyView) {
        acctTitleTv.setText(NativeTheme.t("额度与消费"));
        acctRefBtn.setText(NativeTheme.t(acctBusy ? "刷新中…" : "刷新"));
        warnLblTv.setText(NativeTheme.t("额度用到 80% 和 95% 时提醒"));
        dailyTitleTv.setText(NativeTheme.t("每天用量"));
        dailySubTv.setText(NativeTheme.t("最近 14 天 · tokens"));
        dailyViewSeg.setOptions(
                new String[] { "chart", "table" },
                new String[] { NativeTheme.t("图"), NativeTheme.t("表格") });
        dailyViewSeg.setSelected(dailyView);
        modelsTitleTv.setText(NativeTheme.t("按型号"));
        modelsSubTv.setText(NativeTheme.t("本月 tokens 占比"));
        topTitleTv.setText(NativeTheme.t("最费的对话"));
        topSubTv.setText(NativeTheme.t("本月"));
        energyCard.syncCopy();
        posterBtn.setText(NativeTheme.t("生成月报图"));
        csvBtn.setText(NativeTheme.t("导出 CSV"));
        manageBtn.setText(NativeTheme.t("管理统计数据"));
    }

    void syncButtons(boolean hasData) {
        for (TextView b : new TextView[] { csvBtn, posterBtn, manageBtn }) {
            b.setEnabled(hasData);
            b.setAlpha(hasData ? 1f : 0.45f);
        }
    }

    private static LinearLayout makeCard(Context ctx) {
        LinearLayout l = makeCol(ctx);
        l.setClipChildren(false);
        l.setClipToPadding(false);
        return l;
    }

    private static LinearLayout makeCol(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private static LinearLayout makeCardHead(
            Context ctx, NativeTheme t, TextView title, TextView sub, View trailing) {
        LinearLayout h = new LinearLayout(ctx);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.addView(title, mlp(WC, WC, 0, 0, t.dp(8), 0));
        h.addView(sub, new LinearLayout.LayoutParams(0, WC, 1f));
        if (trailing != null) {
            h.addView(trailing, mlp(WC, WC, t.dp(8), 0, 0, 0));
        }
        h.setLayoutParams(mlp(MP, WC, 0, 0, 0, t.dp(10)));
        return h;
    }

    static TextView makeTv(
            Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono, String text) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col);
        if (mono) {
            tv.setTypeface(t.monoTypeface);
            tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        }
        tv.setText(text);
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(col);
    }

    static int scrollToEnergyCard(
            ScrollView scrollView, View pageWrap, View energyCard, NativeTheme theme) {
        int vh = scrollView.getHeight() - scrollView.getPaddingTop() - scrollView.getPaddingBottom();
        int ch = pageWrap.getHeight();
        int eh = energyCard.getHeight();
        if (vh <= 0 || ch <= 0 || eh <= 0) {
            return 0;
        }
        int relTop = UsagePageView.computeRelativeTop(energyCard, pageWrap);
        int y = UsagePageView.computeScrollTargetY(relTop, theme.dp(12), ch, vh);
        if (y >= 0) {
            scrollView.scrollTo(0, y);
            return 1;
        }
        return -1;
    }

    static LinearLayout.LayoutParams mlp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }
}
