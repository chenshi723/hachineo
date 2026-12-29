package ha.chi.neo.ui.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.NativeUsageClient;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import ha.chi.neo.ui.widgets.QuotaMeter;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** 原生设置「用量与耗电」分类页（catId = "usage"）：账户 5h/7d 额度摘要、额度推送刷新及整页直达入口。 */
public final class UsageSettingsPane extends FrameLayout implements SettingsCatPane {
    public static final String PAGE_USAGE = "usage";
    public static final String SUB_OVERVIEW = "";
    public static final String SUB_ENERGY = "energy";
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long SIGNAL_DEBOUNCE_MS = 800L;

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread th = new Thread(r, "hachineo-set-usage");
        th.setDaemon(true);
        return th;
    });
    private final AtomicInteger reqGen = new AtomicInteger(0);
    private final ScrollView scrollView;
    private final PageShellKit.CardList quotaCard, entriesCard;
    private final PageShellKit.StatusPill statusPill;
    private final FormControlsKit.SettingRow energyRow;
    private final LinearLayout quotaBox;
    private final TextView headingView, quotaTitleView, providerView, openUsageBtn, refreshBtn, energyBtn;
    private NativeTheme theme;
    private NativeUsageClient.AccountOverview overview;
    private UsageModels.QuotaLimits cachedLimits;
    private String loadErr = "";
    private int activeVisit;
    private boolean visible, windowVisible = true, loading, refreshBusy;
    private Runnable pendingSignal;
    private volatile boolean destroyed;

    public UsageSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        this.host = host;

        scrollView = new ScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setFillViewport(true);
        scrollView.setClipChildren(false);
        scrollView.setClipToPadding(false);

        LinearLayout wrap = vCol(ctx);
        wrap.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(28));
        headingView = makeTv(ctx, theme, 17f, true, theme.fg, false, "");
        wrap.addView(headingView, lp(MP, WC, 0, 0, 0, theme.dp(10)));

        quotaCard = new PageShellKit.CardList(ctx, theme);
        quotaCard.setContentPaddingDp(14, 2);
        LinearLayout panel = vCol(ctx);
        panel.setPadding(0, theme.dp(12), 0, theme.dp(12));
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleCol = vCol(ctx);
        quotaTitleView = makeTv(ctx, theme, 14.5f, true, theme.fg, false, "");
        providerView = makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, "");
        providerView.setVisibility(GONE);
        titleCol.addView(quotaTitleView, new LinearLayout.LayoutParams(MP, WC));
        titleCol.addView(providerView, lp(MP, WC, 0, theme.dp(2), 0, 0));
        head.addView(titleCol, new LinearLayout.LayoutParams(0, WC, 1f));
        statusPill = new PageShellKit.StatusPill(ctx, theme, "neutral", "", false);
        statusPill.setVisibility(GONE);
        head.addView(statusPill, lp(WC, WC, theme.dp(8), 0, 0, 0));
        panel.addView(head, new LinearLayout.LayoutParams(MP, WC));
        quotaBox = vCol(ctx);
        panel.addView(quotaBox, lp(MP, WC, 0, theme.dp(8), 0, 0));

        openUsageBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "primary", false, () -> openUsageEntry(host, false));
        refreshBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", false, () -> loadOverview(activeVisit, true));
        GeneralDialogsHelper.WrapRow ctaBar = new GeneralDialogsHelper.WrapRow(ctx, theme.dp(8), theme.dp(8));
        ctaBar.setClipChildren(false);
        ctaBar.setClipToPadding(false);
        ctaBar.addView(openUsageBtn, new ViewGroup.LayoutParams(WC, WC));
        ctaBar.addView(refreshBtn, new ViewGroup.LayoutParams(WC, WC));
        panel.addView(ctaBar, lp(MP, WC, 0, theme.dp(12), 0, 0));
        quotaCard.addRow(panel);
        wrap.addView(quotaCard, lp(MP, WC, 0, 0, 0, theme.dp(12)));

        entriesCard = new PageShellKit.CardList(ctx, theme);
        entriesCard.setContentPaddingDp(14, 2);
        energyBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, () -> openUsageEntry(host, true));
        energyRow = new FormControlsKit.SettingRow(ctx, theme, "", "", energyBtn);
        energyRow.setCompactControl(true);
        entriesCard.addRow(energyRow);
        wrap.addView(entriesCard, new LinearLayout.LayoutParams(MP, WC));
        scrollView.addView(wrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        refreshStaticCopy();
        renderQuota();
        applyTheme(theme);
    }

    public static String resolveUsageSub(boolean energyDetail) { return energyDetail ? SUB_ENERGY : SUB_OVERVIEW; }
    public static void openUsageEntry(SettingsHost host, boolean energyDetail) {
        if (host != null) host.openPage(PAGE_USAGE, resolveUsageSub(energyDetail));
    }

    @Override public String catId() { return PAGE_USAGE; }
    @Override public View asView() { return this; }
    @Override public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        activeVisit = visitToken;
        visible = true;
        scrollView.scrollTo(0, 0);
        loadOverview(visitToken, false);
    }
    @Override public void onResume(int visitToken) {
        if (destroyed) return;
        activeVisit = visitToken;
        visible = true;
        loadOverview(visitToken, false);
    }
    @Override public void onLeave() {
        visible = false;
        cancelSignal();
        reqGen.incrementAndGet();
        resetRefreshState();
    }
    @Override public void onPause() {
        visible = false;
        cancelSignal();
        reqGen.incrementAndGet();
        resetRefreshState();
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = (visibility == VISIBLE);
        if (!windowVisible) cancelSignal();
    }
    @Override protected void onDetachedFromWindow() {
        visible = false;
        cancelSignal();
        super.onDetachedFromWindow();
    }
    @Override public void onQuotaSignal() {
        if (destroyed || !isLive(activeVisit)) return;
        cancelSignal();
        int visit = activeVisit;
        Runnable task = () -> {
            pendingSignal = null;
            if (!destroyed && isLive(visit) && !refreshBusy) loadOverview(visit, false);
        };
        pendingSignal = task;
        mainHandler.postDelayed(task, SIGNAL_DEBOUNCE_MS);
    }
    @Override public void onLanguageChanged() {
        if (destroyed) return;
        refreshStaticCopy();
        renderQuota();
    }
    @Override public void destroy() {
        destroyed = true;
        visible = false;
        cancelSignal();
        mainHandler.removeCallbacksAndMessages(null);
        io.shutdownNow();
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        styleTv(headingView, next, 17f, true, next.fg, false);
        styleTv(quotaTitleView, next, 14.5f, true, next.fg, false);
        styleTv(providerView, next, 12.5f, false, next.fgMuted, false);
        quotaCard.applyTheme(next);
        statusPill.applyTheme(next);
        entriesCard.applyTheme(next);
        energyRow.applyTheme(next);
        PageShellKit.StyledButton.styleButton(openUsageBtn, next, "primary", false);
        PageShellKit.StyledButton.styleButton(refreshBtn, next, "ghost", false);
        PageShellKit.StyledButton.styleButton(energyBtn, next, "ghost", true);
        renderQuota();
    }

    private void refreshStaticCopy() {
        headingView.setText(NativeTheme.t("用量与耗电"));
        quotaTitleView.setText(NativeTheme.t("额度与消费"));
        openUsageBtn.setText(NativeTheme.t("查看用量"));
        syncRefreshBtn();
        energyRow.setTitle(NativeTheme.t("耗电"));
        energyRow.setDescription(NativeTheme.t("本应用的 CPU 时间与整机掉电"));
        energyBtn.setText(NativeTheme.t("详情"));
    }

    private void loadOverview(int visit, boolean force) {
        if (destroyed || refreshBusy || !isLive(visit)) return;
        if (force) {
            refreshBusy = true;
            syncRefreshBtn();
        }
        loading = true;
        int gen = reqGen.incrementAndGet();
        if (overview == null) renderQuota();
        try {
            io.execute(() -> {
                NativeUsageClient.AccountOverviewResult res = NativeUsageClient.fetchActiveAccountBrief(appCtx, force);
                mainHandler.post(() -> {
                    if (destroyed || gen != reqGen.get()) return;
                    loading = false;
                    if (force) {
                        refreshBusy = false;
                        syncRefreshBtn();
                    }
                    if (!isLive(visit)) return;
                    if (!res.ok() || res.overview() == null) {
                        loadErr = res.error().isEmpty() ? UiCopy.failed() : res.error();
                        if (force) host.toast(NativeTheme.f("刷新失败：{0}", loadErr));
                        renderQuota();
                        return;
                    }
                    loadErr = "";
                    if (force && !res.error().isEmpty()) host.toast(NativeTheme.f("刷新失败：{0}", res.error()));
                    overview = res.overview();
                    UsageModels.LoginStatus ls = overview.loginStatus();
                    if (ls != null && ((!ls.unknown() && !ls.stale()) || ls.limits() != null)) {
                        cachedLimits = ls.loggedIn() ? ls.limits() : null;
                    } else if (overview.activeProvider() != null && !overview.activeProvider().login()) {
                        cachedLimits = null;
                    }
                    renderQuota();
                });
            });
        } catch (RejectedExecutionException ignored) {
            /* 页面销毁过程中忽略额度查询任务 */
            resetRefreshState();
        }
    }

    private void renderQuota() {
        quotaBox.removeAllViews();
        Context ctx = getContext();
        if (overview == null || overview.activeProvider() == null) {
            providerView.setVisibility(GONE);
            statusPill.setVisibility(GONE);
            String msg = loading ? UiCopy.reading() : (!loadErr.isEmpty() ? ("✗ " + loadErr) : NativeTheme.t("查不到这个接口的额度"));
            quotaBox.addView(makeTv(ctx, theme, 12.5f, false, !loading && !loadErr.isEmpty() ? theme.errColor : theme.fgMuted, false, msg));
            return;
        }
        NativeUsageClient.ProviderEntry act = overview.activeProvider();
        providerView.setText(act.localizedLabel(!NativeHostBridge.lang().startsWith("zh")));
        providerView.setVisibility(VISIBLE);
        if (act.login() && cachedLimits != null && cachedLimits.hasAnyWindow()) {
            bindQuotaWindows(ctx, cachedLimits, overview.activeModel());
        } else if (overview.activeBilling() != null) {
            boolean agySync = act.login() && ("antigravity".equals(act.id()) || "antigravity-enterprise".equals(act.id()));
            bindBilling(ctx, overview.activeBilling(), agySync);
        } else {
            statusPill.setVisibility(GONE);
            String tip = act.login()
                ? (NativeTheme.isCodex() ? NativeTheme.t("按 ChatGPT / Codex 账户订阅档位使用，本机 Token 统计见「用量」页") : NativeTheme.t("按 Google Antigravity 账户订阅档位使用，本机 Token 统计见「用量」页"))
                : NativeTheme.t("查不到这个接口的额度");
            quotaBox.addView(makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, tip));
        }
    }

    private void bindQuotaWindows(Context ctx, UsageModels.QuotaLimits l, String activeModel) {
        List<UsageModels.LabeledWindow> ws = l.windows(System.currentTimeMillis() / 1000L);
        UsageModels.QuotaGroup sel = l.selectGroup("", activeModel);
        UsageModels.QuotaWindow primary = sel != null
            ? (sel.sevenDay() != null ? sel.sevenDay() : sel.fiveHour())
            : (l.sevenDay() != null ? l.sevenDay() : l.fiveHour());
        if (primary == null && !ws.isEmpty()) primary = ws.get(0).window();
        if (primary != null) {
            int p = QuotaMeter.displayPercent(primary);
            statusPill.setStatus(QuotaMeter.pillKind(p, l.stale()), NativeTheme.f("已用 {0}%", p));
            statusPill.setVisibility(VISIBLE);
        } else {
            statusPill.setVisibility(GONE);
        }
        float radius = theme.dpF(3f);
        for (UsageModels.LabeledWindow lw : ws) {
            UsageModels.QuotaWindow w = lw.window();
            int pct = QuotaMeter.displayPercent(w);
            String base = "5h".equals(lw.windowKind()) ? NativeTheme.t("5 小时")
                : ("wk-model".equals(lw.windowKind()) ? NativeTheme.f("每周 · {0}", lw.modelSuffix()) : NativeTheme.t("每周"));
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView labelTv = makeTv(ctx, theme, 12.5f, false, theme.fg, false, lw.groupPrefix().isEmpty() ? base : (lw.groupPrefix() + " · " + base));
            labelTv.setSingleLine(true);
            labelTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lblLp = lp(0, WC, 0, 0, theme.dp(8), 0);
            lblLp.weight = 1f;
            TextView pctTv = makeTv(ctx, theme, 12f, false, QuotaMeter.valueTextColor(theme, pct), true, NativeTheme.f("已用 {0}%", pct));
            pctTv.setSingleLine(true);
            row.addView(labelTv, lblLp);
            row.addView(pctTv, new LinearLayout.LayoutParams(WC, WC));
            quotaBox.addView(row, lp(MP, WC, 0, theme.dp(6), 0, 0));
            QuotaMeter bar = new QuotaMeter(ctx, QuotaMeter.WidthMode.STRICT);
            bar.bindQuota(theme, w, radius, QuotaMeter.WidthMode.STRICT);
            quotaBox.addView(bar, lp(MP, theme.dp(6), 0, theme.dp(4), 0, theme.dp(2)));
            if (w.resetsAtSec() > 0L) {
                String resetTxt = NativeTheme.f("{0} 重置", formatReset(w.resetsAtSec(), !"5h".equals(lw.windowKind())));
                quotaBox.addView(makeTv(ctx, theme, 11.5f, false, theme.fgMuted, false, resetTxt), lp(MP, WC, 0, theme.dp(1), 0, theme.dp(2)));
            }
        }
        if (l.credits() >= 0) {
            quotaBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false, NativeTheme.f("AI Credits 剩余：{0}", l.credits())), lp(MP, WC, 0, theme.dp(4), 0, 0));
        }
        if (l.stale()) {
            quotaBox.addView(makeTv(ctx, theme, 12f, false, theme.warnColor, false, NativeTheme.t("订阅额度同步失败，当前显示旧缓存（可能受地区或资格限制）")), lp(MP, WC, 0, theme.dp(4), 0, 0));
        }
        long agoMin = l.atMs() > 0L ? Math.max(0L, Math.round((System.currentTimeMillis() - l.atMs()) / 60_000.0)) : 0L;
        String updTxt = agoMin < 1L ? NativeTheme.t("额度刚刚更新") : NativeTheme.f("额度更新于 {0} 分钟前（每轮对话后刷新）", agoMin);
        quotaBox.addView(makeTv(ctx, theme, 11.5f, false, theme.fgMuted, false, updTxt), lp(MP, WC, 0, theme.dp(4), 0, 0));
    }

    private void bindBilling(Context ctx, UsageModels.BillingInfo b, boolean agySyncNote) {
        if (b.hasTok()) {
            statusPill.setStatus("neutral", NativeTheme.f("今日 {0} tokens", UsageModels.formatCompactCount(b.todayTotal())));
            statusPill.setVisibility(VISIBLE);
        } else {
            statusPill.setVisibility(GONE);
        }
        String td = b.hasTok() ? NativeTheme.f("输入 {0} · 输出 {1} · 缓存 {2}",
            UsageModels.formatCompactCount(b.todayIn()), UsageModels.formatCompactCount(b.todayOut()), UsageModels.formatCompactCount(b.todayCache())) : "—";
        String all = b.hasAnyData() ? NativeTheme.f("输入 {0} · 输出 {1} · 缓存 {2}",
            UsageModels.formatCompactCount(b.totalIn()), UsageModels.formatCompactCount(b.totalOut()), UsageModels.formatCompactCount(b.totalCache())) : "—";
        quotaBox.addView(makeKvRow(ctx, NativeTheme.t("今日 token"), td));
        quotaBox.addView(makeKvRow(ctx, NativeTheme.t("累计 token"), all));
        if (agySyncNote && !NativeTheme.isCodex()) {
            quotaBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false,
                NativeTheme.t("正在同步 Google Antigravity 订阅额度，此处先显示本机 token 用量（点右上角「刷新」可立即查询）。")), lp(MP, WC, 0, theme.dp(4), 0, 0));
        } else if (!b.hasTok()) {
            quotaBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false, NativeTheme.t("用这个接口跑完一轮后开始记录")), lp(MP, WC, 0, theme.dp(4), 0, 0));
        }
    }

    private boolean isLive(int visit) { return visible && windowVisible && host.isCatVisible("usage", visit); }
    private void cancelSignal() {
        if (pendingSignal == null) return;
        mainHandler.removeCallbacks(pendingSignal);
        pendingSignal = null;
    }
    private void resetRefreshState() {
        loading = false;
        if (!refreshBusy) return;
        refreshBusy = false;
        syncRefreshBtn();
    }
    private void syncRefreshBtn() {
        refreshBtn.setEnabled(!refreshBusy);
        refreshBtn.setAlpha(refreshBusy ? 0.45f : 1f);
        refreshBtn.setText(NativeTheme.t(refreshBusy ? "刷新中…" : "刷新"));
    }
    private LinearLayout makeKvRow(Context ctx, String k, String v) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, theme.dp(3), 0, theme.dp(3));
        r.addView(makeTv(ctx, theme, 12.5f, false, theme.fgSub, false, k), lp(WC, WC, 0, 0, theme.dp(10), 0));
        TextView vv = makeTv(ctx, theme, 12.5f, false, theme.fg, true, v);
        vv.setGravity(Gravity.END);
        r.addView(vv, new LinearLayout.LayoutParams(0, WC, 1f));
        return r;
    }
    private static String formatReset(long sec, boolean weekly) {
        Date d = new Date(sec * 1000L);
        Calendar a = Calendar.getInstance(), n = Calendar.getInstance();
        a.setTime(d);
        boolean sameDay = a.get(Calendar.YEAR) == n.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(weekly ? "EEE HH:mm" : (sameDay ? "HH:mm" : "M/d HH:mm"), appLocale()).format(d);
    }
    private static Locale appLocale() {
        String c = NativeHostBridge.lang();
        Locale l = (c == null || c.isEmpty()) ? null : Locale.forLanguageTag(c);
        return (l == null || l.getLanguage().isEmpty()) ? Locale.getDefault() : l;
    }
    private static LinearLayout vCol(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setClipChildren(false);
        l.setClipToPadding(false);
        return l;
    }
    private static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono, String text) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col, mono);
        tv.setText(text);
        return tv;
    }
    private static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col, boolean mono) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(mono ? t.monoTypeface : (bold ? t.uiBoldTypeface : t.uiTypeface));
        if (mono) tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        tv.setTextColor(col);
    }
    private static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMarginStart(ms);
        p.topMargin = mt;
        p.setMarginEnd(me);
        p.bottomMargin = mb;
        return p;
    }
}
