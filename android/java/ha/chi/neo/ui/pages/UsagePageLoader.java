package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.View;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.NativeUsageClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

/** 用量页异步加载、轮询刷新、卡片渲染与弹层协调器（供 UsagePageView 持有）。 */
final class UsagePageLoader {
    private static final long POLL_MS = 20_000L;
    private static final long QUOTA_DEBOUNCE_MS = 800L;
    private static final long QUOTA_STALE_MS = 15_000L;
    private static final long QUOTA_AUTO_MS = 60_000L;
    private static final long SESS_SYNC_MS = 15_000L;

    private final UsagePageView p;
    private final AtomicInteger usageGen = new AtomicInteger(0);
    private final AtomicInteger acctGen = new AtomicInteger(0);
    private final AtomicInteger sysGen = new AtomicInteger(0);
    private final Map<String, String> sessionTitles = new HashMap<>();
    private final Set<String> expandedOthers = new HashSet<>();

    UsageModels.UsageData usageData;
    NativeUsageClient.AccountOverview accountOv;
    UsageModels.QuotaLimits cachedLimits;
    String usageErr = "";
    String quotaGroupKey = "";
    String dailyView = "chart";
    String seenDayTz;
    boolean acctBusy;
    boolean importing;
    boolean sysBusy;
    String sysErr = "";

    private boolean needEnterRefresh;
    private long lastQuotaPollAt;
    private long lastAutoAcctAt;
    private long lastSessSyncAt;

    private final Runnable pollTask = this::onPollTick;
    private final Runnable quotaTask;

    UsagePageLoader(UsagePageView page) {
        this.p = page;
        this.seenDayTz = UsagePageHelper.curDayTz();
        this.quotaTask = () -> {
            if (p.isActiveVisible()) {
                loadAccount(false);
            }
        };
    }

    void onEnterPrep() {
        needEnterRefresh = true;
    }

    void onLeaveReset() {
        needEnterRefresh = false;
        disarmPoll();
        p.mainHandler.removeCallbacks(quotaTask);
        usageGen.incrementAndGet();
        acctGen.incrementAndGet();
        if (acctBusy) {
            acctBusy = false;
            p.views.acctRefBtn.setEnabled(true);
            p.views.acctRefBtn.setText(UiCopy.refresh());
        }
    }

    void pauseTimers() {
        disarmPoll();
        p.mainHandler.removeCallbacks(quotaTask);
    }

    void scheduleQuotaRefresh() {
        if (!p.isActiveVisible()) {
            return;
        }
        p.mainHandler.removeCallbacks(quotaTask);
        p.mainHandler.postDelayed(quotaTask, QUOTA_DEBOUNCE_MS);
    }

    void armPoll() {
        disarmPoll();
        if (p.isActiveVisible()) {
            p.mainHandler.postDelayed(pollTask, POLL_MS);
        }
    }

    void disarmPoll() {
        p.mainHandler.removeCallbacks(pollTask);
    }

    private void onPollTick() {
        if (!p.isActiveVisible()) {
            return;
        }
        if (!importing && usageData != null) {
            loadUsage(true);
        }
        long now = System.currentTimeMillis();
        boolean due = cachedLimits == null || cachedLimits.atMs() <= 0L || now - cachedLimits.atMs() >= QUOTA_AUTO_MS;
        if (now - lastQuotaPollAt >= QUOTA_AUTO_MS && due) {
            lastQuotaPollAt = now;
            loadAccount(false);
        }
        armPoll();
    }

    void loadUsage(boolean silentPoll) {
        loadUsage(silentPoll, 0);
    }

    void loadUsage(boolean silentPoll, int focusVisit) {
        if (p.destroyed) {
            return;
        }
        final int gen = usageGen.incrementAndGet();
        final Context appCtx = p.getContext().getApplicationContext();
        p.execIo(() -> {
            NativeUsageClient.UsageResult res = NativeUsageClient.fetchUsage(appCtx);
            p.mainHandler.post(() -> {
                if (p.destroyed || gen != usageGen.get()) {
                    return;
                }
                if (!res.ok() || res.data() == null) {
                    if (!silentPoll) {
                        usageErr = res.error().isEmpty() ? "?" : res.error();
                        renderBanner();
                        renderKpis();
                        p.views.syncButtons(usageData != null);
                        updateHeader();
                    }
                    p.onFocusLoadSettled(focusVisit, UsagePageView.EnergyFocusTracker.LOAD_USAGE);
                    return;
                }
                boolean moved = dayMoved();
                if (silentPoll && !moved && usageData != null && res.data().signature().equals(usageData.signature())) {
                    return;
                }
                usageData = res.data();
                usageErr = "";
                if (!importing
                        && p.views.importTv.getText() != null
                        && p.views.importTv.getText().toString().startsWith("✗")) {
                    p.views.importTv.setText("");
                    p.views.importTv.setVisibility(View.GONE);
                }
                renderBanner();
                renderUsageSections();
                updateHeader();
                p.onFocusLoadSettled(focusVisit, UsagePageView.EnergyFocusTracker.LOAD_USAGE);
                if (!usageData.hasImported() && !usageData.importing() && !importing) {
                    runImport(true);
                }
            });
        });
    }

    void loadAccount(boolean force) {
        loadAccount(force, false, 0);
    }

    void loadAccount(boolean force, boolean quiet, int focusVisit) {
        if (p.destroyed) {
            return;
        }
        if (acctBusy) {
            p.onFocusLoadSettled(focusVisit, UsagePageView.EnergyFocusTracker.LOAD_ACCOUNT);
            return;
        }
        if (force) {
            acctBusy = true;
            p.views.acctRefBtn.setEnabled(false);
            p.views.acctRefBtn.setText(NativeTheme.t("刷新中…"));
        }
        final int gen = acctGen.incrementAndGet();
        final Context appCtx = p.getContext().getApplicationContext();
        p.execIo(() -> {
            NativeUsageClient.AccountOverviewResult res = NativeUsageClient.fetchAccountOverview(appCtx, force);
            p.mainHandler.post(() -> {
                if (p.destroyed || gen != acctGen.get()) {
                    return;
                }
                if (force) {
                    acctBusy = false;
                    p.views.acctRefBtn.setEnabled(true);
                    p.views.acctRefBtn.setText(UiCopy.refresh());
                }
                if (!res.ok() || res.overview() == null) {
                    if (force && !quiet && p.host != null) {
                        p.host.toast(NativeTheme.f("刷新失败：{0}", res.error().isEmpty() ? "?" : res.error()));
                    }
                    p.onFocusLoadSettled(focusVisit, UsagePageView.EnergyFocusTracker.LOAD_ACCOUNT);
                    return;
                }
                if (force && !quiet && !res.error().isEmpty() && p.host != null) {
                    p.host.toast(NativeTheme.f("刷新失败：{0}", res.error()));
                }
                accountOv = res.overview();
                UsageModels.LoginStatus ls = accountOv.loginStatus();
                if (ls != null && ((!ls.unknown() && !ls.stale()) || ls.limits() != null)) {
                    cachedLimits = ls.loggedIn() ? ls.limits() : null;
                } else if (accountOv.activeProvider() != null && !accountOv.activeProvider().login()) {
                    cachedLimits = null;
                }
                renderAccountCard();
                renderKpis();
                updateHeader();
                p.onFocusLoadSettled(focusVisit, UsagePageView.EnergyFocusTracker.LOAD_ACCOUNT);
                if (needEnterRefresh && !force && p.isActiveVisible()) {
                    needEnterRefresh = false;
                    long now = System.currentTimeMillis();
                    boolean stale = cachedLimits == null
                            || cachedLimits.atMs() <= 0L
                            || cachedLimits.stale()
                            || now - cachedLimits.atMs() >= QUOTA_STALE_MS;
                    boolean loginProv = accountOv.activeProvider() != null && accountOv.activeProvider().login();
                    if (loginProv && stale && now - lastAutoAcctAt >= QUOTA_AUTO_MS) {
                        lastAutoAcctAt = now;
                        loadAccount(true, true, 0);
                    }
                }
            });
        });
    }

    void syncSessions() {
        if (p.host != null) {
            for (SessionSummary s : p.host.cachedSessions()) {
                if (s != null && !s.id().isEmpty() && !s.title().isEmpty()) {
                    sessionTitles.put(s.id(), s.title());
                }
            }
        }
        long now = System.currentTimeMillis();
        if (!sessionTitles.isEmpty() && now - lastSessSyncAt < SESS_SYNC_MS) {
            return;
        }
        lastSessSyncAt = now;
        final Context appCtx = p.getContext().getApplicationContext();
        p.execIo(() -> {
            NativeUsageClient.SessionTitlesResult res = NativeUsageClient.fetchSessionTitles(appCtx);
            p.mainHandler.post(() -> {
                if (p.destroyed || !res.ok()) {
                    return;
                }
                sessionTitles.putAll(res.titles());
                if (p.visible && usageData != null) {
                    renderTopSessions();
                }
            });
        });
    }

    void querySystemEnergy() {
        if (p.destroyed || sysBusy) {
            return;
        }
        sysBusy = true;
        sysErr = "";
        p.bindEnergyCard();
        final int gen = sysGen.incrementAndGet();
        final Context appCtx = p.getContext().getApplicationContext();
        p.execIo(() -> {
            NativeUsageClient.EnergySystemResult res = NativeUsageClient.queryEnergySystem(appCtx);
            p.mainHandler.post(() -> {
                if (p.destroyed || gen != sysGen.get()) {
                    return;
                }
                sysBusy = false;
                if (res.ok() && res.sys() != null) {
                    p.sysStats = res.sys();
                    sysErr = "";
                } else {
                    sysErr = res.message().isEmpty() ? UiCopy.failed() : res.message();
                }
                p.bindEnergyCard();
            });
        });
    }

    void runImport(boolean auto) {
        if (p.destroyed || importing) {
            return;
        }
        importing = true;
        p.views.importTv.setText(NativeTheme.t("正在从历史会话补算…"));
        p.views.importTv.setVisibility(View.VISIBLE);
        final Context appCtx = p.getContext().getApplicationContext();
        p.execIo(() -> {
            NativeUsageClient.ImportResult res = NativeUsageClient.importUsage(appCtx);
            p.mainHandler.post(() -> {
                importing = false;
                if (p.destroyed) {
                    return;
                }
                if (!res.ok()) {
                    p.views.importTv.setText("✗ " + res.error());
                    return;
                }
                String done = res.aborted()
                        ? NativeTheme.t("补算期间使用统计被清空了，这次补算的结果已丢弃。")
                        : NativeTheme.f(
                                "补算完成：{0} 个会话记录、{1} 条消息。",
                                res.files(),
                                UsageModels.formatGrouped(res.prompts()));
                p.views.importTv.setText(done);
                if (!auto || res.prompts() > 0L) {
                    loadUsage(false);
                }
            });
        });
    }

    void renderAll() {
        renderBanner();
        renderAccountCard();
        renderUsageSections();
        p.bindEnergyCard();
    }

    void renderUsageSections() {
        renderKpis();
        renderDaily();
        renderModels();
        renderTopSessions();
        p.views.syncButtons(usageData != null);
    }

    void renderAccountCard() {
        UsagePosterRenderer.bindAccountCard(
                p.getContext(),
                p.theme,
                accountOv,
                cachedLimits,
                p.views.acctNameTv,
                p.views.acctCurBox,
                p.views.acctOthersBox,
                expandedOthers);
    }

    void renderBanner() {
        if (usageErr.isEmpty()) {
            p.views.errBanner.setVisibility(View.GONE);
            return;
        }
        boolean first = usageData == null;
        p.views.errBanner.setVisibility(View.VISIBLE);
        p.views.errBanner.setBanner(
                first ? "err" : "warn",
                first
                        ? NativeTheme.f("用量读取失败：{0}", usageErr)
                        : NativeTheme.f("刷新失败，显示的是上次读到的数：{0}", usageErr));
        p.views.errBanner.setAction(UiCopy.retry(), () -> loadUsage(false));
    }

    void renderKpis() {
        UsagePageHelper.renderKpis(p.views, p.theme, usageData, usageErr, cachedLimits, accountOv, quotaGroupKey);
    }

    void renderDaily() {
        List<UsageModels.DailyPoint> days = UsageModels.last14Days(
                usageData, System.currentTimeMillis(), TimeZone.getDefault());
        boolean table = "table".equals(dailyView);
        p.views.dailyChart.setVisibility(table ? View.GONE : View.VISIBLE);
        p.views.dailyTableBox.setVisibility(table ? View.VISIBLE : View.GONE);
        if (table) {
            p.views.dailyTableBox.removeAllViews();
            p.views.dailyTableBox.addView(UsageChartsView.buildDailyTableView(p.getContext(), p.theme, days));
        } else {
            p.views.dailyChart.setData(days);
        }
    }

    void renderModels() {
        UsageModels.DayTotals mo = UsageModels.currentMonthTotals(
                usageData, System.currentTimeMillis(), TimeZone.getDefault());
        boolean shown = p.views.modelBar.setData(UsageModels.sortedTop(mo.modelTokens(), 20));
        p.views.modelsCard.setVisibility(shown ? View.VISIBLE : View.GONE);
    }

    void renderTopSessions() {
        UsagePageHelper.renderTopSessions(p.getContext(), p.theme, p.views.topList, usageData, sessionTitles, p.host);
    }

    void openPosterDialog() {
        if (p.destroyed || usageData == null) {
            return;
        }
        String email = accountOv != null && accountOv.loginStatus() != null ? accountOv.loginStatus().email() : "";
        p.dismissDialog();
        final FormControlsKit.GoldenDialog[] holder = { null };
        holder[0] = UsagePosterRenderer.showPreviewDialog(
                p.getContext(), p.theme, p.host, usageData, email, p.mainHandler, () -> p.clearDialogIf(holder[0]));
        p.setActiveDialogAndShow(holder[0]);
    }

    void openManageDialog() {
        if (p.destroyed || usageData == null) {
            return;
        }
        p.showTrackedDialog(UsagePageHelper.buildManageDialog(p, this));
    }

    void updateHeader() {
        if (!p.visible || p.destroyed || p.host == null) {
            return;
        }
        String sub = UsagePageHelper.formatHeaderSubtitle(usageData, usageErr, cachedLimits, accountOv, quotaGroupKey);
        p.host.setPageHeader("usage", UiCopy.navUsage(), sub);
    }

    boolean dayMoved() {
        String s = UsagePageHelper.curDayTz();
        if (s.equals(seenDayTz)) {
            return false;
        }
        seenDayTz = s;
        return true;
    }
}
