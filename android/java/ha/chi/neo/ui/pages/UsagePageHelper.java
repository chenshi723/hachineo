package ha.chi.neo.ui.pages;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.EnergyModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.NativeUsageClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Consumer;

/** 用量页 KPI、最费会话、标题栏、CSV 导出、管理弹窗及系统耗电/补算辅助。 */
final class UsagePageHelper {
    private static final int MP = UsagePageViews.MP;
    private static final int WC = UsagePageViews.WC;

    private UsagePageHelper() {}

    static void renderKpis(
            UsagePageViews v,
            NativeTheme theme,
            UsageModels.UsageData usageData,
            String usageErr,
            UsageModels.QuotaLimits cachedLimits,
            NativeUsageClient.AccountOverview accountOv,
            String quotaGroupKey) {
        long now = System.currentTimeMillis();
        TimeZone tz = TimeZone.getDefault();
        UsageModels.DayTotals td = UsageModels.todayTotals(usageData, now, tz);
        UsageModels.DayTotals mo = UsageModels.currentMonthTotals(usageData, now, tz);
        UsageModels.QuotaLimits l = cachedLimits;
        List<UsageModels.QuotaGroup> gs = l != null ? l.activeGroups() : List.of();
        String activeModel = accountOv != null ? accountOv.activeModel() : "";
        UsageModels.QuotaGroup selG = l != null ? l.selectGroup(quotaGroupKey, activeModel) : null;
        boolean weekly = selG != null ? selG.sevenDay() != null : (l != null && l.sevenDay() != null);
        UsageModels.QuotaWindow q = selG != null
                ? (selG.sevenDay() != null ? selG.sevenDay() : selG.fiveHour())
                : (l != null ? (l.sevenDay() != null ? l.sevenDay() : l.fiveHour()) : null);
        UsageModels.QuotaWindow q5 = selG != null ? selG.fiveHour() : (l != null ? l.fiveHour() : null);

        if (q != null) {
            v.quotaTile.setVisibility(View.VISIBLE);
            int pct = q.usedPercentRounded();
            int col = pct >= 90 ? theme.errColor : (pct >= 70 ? theme.warnColor : theme.accent);
            String title;
            if (weekly) {
                title = (gs.size() > 1 && selG != null)
                        ? NativeTheme.f("本周已用 · {0}", selG.displayName())
                        : NativeTheme.t("本周已用 · 官方账户");
            } else {
                title = (gs.size() > 1 && selG != null)
                        ? NativeTheme.f("5 小时已用 · {0}", selG.displayName())
                        : NativeTheme.t("5 小时已用 · 官方账户");
            }
            v.quotaTile.setLabel(title);
            v.quotaTile.setValue(pct + "%");
            v.quotaTile.setValueColor(pct >= 70 ? col : 0);
            v.quotaTile.setProgress(q.barPercentClamped() / 100f, col);

            if (gs.size() > 1 && selG != null) {
                v.quotaGroupSeg.setVisibility(View.VISIBLE);
                String[] ids = new String[gs.size()];
                String[] lbls = new String[gs.size()];
                for (int i = 0; i < gs.size(); i++) {
                    ids[i] = gs.get(i).key();
                    lbls[i] = gs.get(i).displayName();
                }
                v.quotaGroupSeg.setOptions(ids, lbls);
                v.quotaGroupSeg.setSelected(selG.key());
            } else {
                v.quotaGroupSeg.setVisibility(View.GONE);
            }

            List<String> sub = new ArrayList<>();
            if (q.resetsAtSec() > 0L) {
                sub.add(NativeTheme.f("{0} 重置", UsagePosterRenderer.formatResetTime(q.resetsAtSec(), weekly)));
            }
            if (weekly && q.resetsAtSec() > 0L) {
                long left = q.resetsAtSec() * 1000L - now;
                double gone = 1.0 - Math.max(0.0, Math.min(1.0, left / (7.0 * 86_400_000.0)));
                String pace = left <= 0L
                        ? NativeTheme.t("已过重置时间，下一轮对话后刷新")
                        : (pct <= gone * 100.0 + 5.0
                                ? NativeTheme.t("按现在的速度够用")
                                : NativeTheme.t("照这个速度会提前用完"));
                sub.add(pace);
            }
            if (q5 != null && q5 != q) {
                sub.add(NativeTheme.t("5 小时已用") + " " + q5.usedPercentRounded() + "%");
            }
            if (l.stale()) {
                sub.add(NativeTheme.t("订阅额度同步失败，当前显示旧缓存（可能受地区或资格限制）"));
            }
            v.quotaTile.setSub(String.join(" · ", sub));
        } else {
            v.quotaTile.setVisibility(View.GONE);
        }

        boolean errEmpty = usageData == null && !usageErr.isEmpty();
        v.todayTile.setLabel(NativeTheme.t("今天"));
        v.todayTile.setValue(errEmpty ? "—" : UsageModels.formatCompactTokens(td.totalTokens()));
        v.todayTile.setSub(errEmpty
                ? UiCopy.readFailed()
                : NativeTheme.f("tokens · {0} 轮对话", UsageModels.formatGrouped(td.t())));

        v.monthTile.setLabel(NativeTheme.t("本月"));
        v.monthTile.setValue(errEmpty ? "—" : UsageModels.formatCompactTokens(mo.totalTokens()));
        v.monthTile.setSub(errEmpty
                ? UiCopy.readFailed()
                : NativeTheme.f("tokens · {0} 个会话", UsageModels.formatGrouped(mo.sessions().size())));

        v.cacheTile.setLabel(NativeTheme.t("缓存命中"));
        int ch = mo.cacheHitPercent();
        v.cacheTile.setValue(!errEmpty && ch >= 0 ? (ch + "%") : "—");
        v.cacheTile.setSub(NativeTheme.t("本月 · 越高越省"));
    }

    static void renderTopSessions(
            Context ctx,
            NativeTheme theme,
            LinearLayout topList,
            UsageModels.UsageData usageData,
            Map<String, String> sessionTitles,
            CenterPageHost host) {
        topList.removeAllViews();
        UsageModels.DayTotals mo = UsageModels.currentMonthTotals(
                usageData, System.currentTimeMillis(), TimeZone.getDefault());
        List<UsageModels.NameValue> top = UsageModels.sortedTop(mo.sessionTokens(), 5);
        if (top.isEmpty()) {
            String msg = usageData != null && !usageData.hasImported()
                    ? "正在从历史会话补算…"
                    : "这个月还没有记录";
            topList.addView(UsagePageViews.makeTv(
                    ctx, theme, 12.5f, false, theme.tokens.fg3Decor, false, NativeTheme.t(msg)));
            return;
        }
        for (int i = 0; i < top.size(); i++) {
            if (i > 0) {
                View d = new View(ctx);
                d.setBackgroundColor(theme.divider);
                topList.addView(d, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
            }
            UsageModels.NameValue nv = top.get(i);
            String title = sessionTitles.getOrDefault(nv.name(), NativeTheme.t("（较早或已删除的会话）"));
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, theme.dp(9), 0, theme.dp(9));
            row.setClickable(true);
            row.setFocusable(true);
            TextView ti = UsagePageViews.makeTv(ctx, theme, 13.5f, false, theme.fg, false, title);
            ti.setSingleLine(true);
            ti.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(
                    UsagePageViews.makeTv(ctx, theme, 12f, false, theme.tokens.fg3Decor, true, String.valueOf(i + 1)),
                    UsagePageViews.mlp(theme.dp(22), WC, 0, 0, theme.dp(6), 0));
            row.addView(ti, new LinearLayout.LayoutParams(0, WC, 1f));
            row.addView(
                    UsagePageViews.makeTv(
                            ctx, theme, 12.5f, false, theme.fgMuted, true, UsageModels.formatCompactTokens(nv.value())),
                    UsagePageViews.mlp(WC, WC, theme.dp(8), 0, 0, 0));
            row.setOnClickListener(v -> {
                if (host != null) {
                    host.openSession(nv.name(), "");
                }
            });
            topList.addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
    }

    static String formatHeaderSubtitle(
            UsageModels.UsageData usageData,
            String usageErr,
            UsageModels.QuotaLimits cachedLimits,
            NativeUsageClient.AccountOverview accountOv,
            String quotaGroupKey) {
        UsageModels.QuotaLimits l = cachedLimits;
        String activeModel = accountOv != null ? accountOv.activeModel() : "";
        UsageModels.QuotaGroup g = l != null ? l.selectGroup(quotaGroupKey, activeModel) : null;
        UsageModels.QuotaWindow q = g != null
                ? (g.sevenDay() != null ? g.sevenDay() : g.fiveHour())
                : (l != null ? (l.sevenDay() != null ? l.sevenDay() : l.fiveHour()) : null);
        boolean wk = g != null ? g.sevenDay() != null : (l != null && l.sevenDay() != null);
        if (q != null) {
            return wk
                    ? NativeTheme.f("本周已用 {0}%", q.usedPercentRounded())
                    : NativeTheme.f("5 小时已用 {0}%", q.usedPercentRounded());
        }
        if (usageData == null && !usageErr.isEmpty()) {
            return UiCopy.readFailed();
        }
        long todayTok = UsageModels.todayTotals(usageData, System.currentTimeMillis(), TimeZone.getDefault())
                .totalTokens();
        return NativeTheme.f("今天 {0} tokens", UsageModels.formatCompactTokens(todayTok));
    }

    static void exportCsv(UsageModels.UsageData usageData, CenterPageHost host) {
        if (usageData == null || host == null) {
            return;
        }
        String[] hdr = {
                NativeTheme.t("日期"),
                NativeTheme.t("消息"),
                NativeTheme.t("回复轮数"),
                NativeTheme.t("工具调用"),
                NativeTheme.t("输入 tokens"),
                NativeTheme.t("输出 tokens"),
                NativeTheme.t("读缓存 tokens")
        };
        Calendar c = UsageModels.localDayStart(System.currentTimeMillis(), TimeZone.getDefault());
        String prefix = NativeTheme.isCodex() ? "codnexture-usage-" : "hachineo-usage-";
        String day = UsageModels.dayKey(c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH));
        host.saveAsBytes(UsageModels.buildUsageCsvBytes(usageData, hdr), prefix + day + ".csv", "text/csv");
    }

    static FormControlsKit.GoldenDialog buildManageDialog(UsagePageView p, UsagePageLoader loader) {
        Calendar c = UsageModels.localDayStart(System.currentTimeMillis(), TimeZone.getDefault());
        return UsagePosterRenderer.showManageDialog(
                p.getContext(),
                p.theme,
                loader.usageData,
                c.get(Calendar.YEAR),
                c.get(Calendar.MONTH),
                new UsagePosterRenderer.ManageCallbacks() {
                    @Override
                    public void onToggleRecording(boolean on, Consumer<Boolean> done) {
                        Context a = p.getContext().getApplicationContext();
                        p.execIo(() -> {
                            NativeUsageClient.OpResult r = NativeUsageClient.setUsageRecording(a, on);
                            p.mainHandler.post(() -> {
                                if (p.destroyed) {
                                    return;
                                }
                                done.accept(r.ok());
                                if (r.ok()) {
                                    loader.loadUsage(false);
                                } else if (p.host != null) {
                                    p.host.toast(r.error());
                                }
                            });
                        });
                    }

                    @Override
                    public void onReimport() {
                        loader.runImport(false);
                    }

                    @Override
                    public void onClearMonth(int y, int m, String lbl) {
                        TimeZone tz = TimeZone.getDefault();
                        long from = UsageModels.localMonthStart(y, m, tz).getTimeInMillis();
                        long to = UsageModels.localMonthStart(y, m + 1, tz).getTimeInMillis();
                        Context a = p.getContext().getApplicationContext();
                        p.execIo(() -> {
                            NativeUsageClient.OpResult r = NativeUsageClient.clearUsageMonth(a, from, to);
                            p.mainHandler.post(() -> {
                                if (p.destroyed) {
                                    return;
                                }
                                if (r.ok()) {
                                    loader.loadUsage(false);
                                } else if (p.host != null) {
                                    p.host.toast(r.error());
                                }
                            });
                        });
                    }

                    @Override
                    public void onClearAll() {
                        Context a = p.getContext().getApplicationContext();
                        p.execIo(() -> {
                            NativeUsageClient.OpResult r = NativeUsageClient.clearUsageAll(a);
                            p.mainHandler.post(() -> {
                                if (p.destroyed) {
                                    return;
                                }
                                if (r.ok()) {
                                    loader.loadUsage(false);
                                } else if (p.host != null) {
                                    p.host.toast(r.error());
                                }
                            });
                        });
                    }

                    @Override
                    public void onShowDialog(FormControlsKit.GoldenDialog d) {
                        p.showTrackedDialog(d);
                    }
                });
    }

    static void applyEnergyResult(
            UsagePageView p,
            String view,
            NativeUsageClient.EnergyResult tdR,
            NativeUsageClient.EnergyResult detR,
            int focusVisit) {
        if (tdR != null) {
            if (tdR.ok() && tdR.report() != null) {
                p.todayEnergy = tdR.report();
                p.todayEnErr = "";
                if (p.todayEnergy.sys() != null && p.sysStats == null) {
                    p.sysStats = p.todayEnergy.sys();
                }
            } else {
                p.todayEnErr = tdR.error().isEmpty() ? "?" : tdR.error();
            }
        }
        if (detR != null && view.equals(p.views.energyCard.currentView())) {
            if (detR.ok() && detR.report() != null) {
                p.detailEnergy = detR.report();
                p.detailEnErr = "";
                if (EnergyModels.VIEW_DAY.equals(p.detailEnergy.view())) {
                    p.todayEnergy = p.detailEnergy;
                    p.todayEnErr = "";
                }
                if (p.detailEnergy.sys() != null) {
                    p.sysStats = p.detailEnergy.sys();
                }
            } else {
                p.detailEnErr = detR.error().isEmpty() ? "?" : detR.error();
            }
        }
        p.bindEnergyCard();
        p.onFocusLoadSettled(focusVisit, UsagePageView.EnergyFocusTracker.LOAD_ENERGY);
    }

    static UsagePageViews.ViewCallbacks createViewCallbacks(UsagePageView p, UsagePageLoader loader) {
        return new UsagePageViews.ViewCallbacks() {
            @Override public void onRefreshAccount() { loader.loadAccount(true); }
            @Override public void onSelectQuotaGroup(String k) { loader.quotaGroupKey = k; loader.renderKpis(); }
            @Override public void onSelectDailyView(String v) { loader.dailyView = "table".equals(v) ? "table" : "chart"; loader.renderDaily(); }
            @Override public void onEnergyViewChange(String v) { p.loadEnergy(false); }
            @Override public void onEnergyToggleDetail() { p.loadEnergy(false); }
            @Override public void onQuerySystemEnergy() { loader.querySystemEnergy(); }
            @Override public void onOpenDeviceSettings() { if (p.host != null) p.host.openSettings("device"); }
            @Override public void onOpenPoster() { loader.openPosterDialog(); }
            @Override public void onExportCsv() { exportCsv(loader.usageData, p.host); }
            @Override public void onOpenManage() { loader.openManageDialog(); }
        };
    }

    static String curDayTz() {
        TimeZone tz = TimeZone.getDefault();
        Calendar c = UsageModels.localDayStart(System.currentTimeMillis(), tz);
        String key = UsageModels.dayKey(c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH));
        return key + "|" + tz.getID();
    }

    static boolean readWarnEnabled(Context ctx) {
        try {
            String raw = UiPrefsStore.getString(ctx, "cc.qbWarn", "{}");
            return MiniJson.bool(MiniJson.asObj(MiniJson.parse(raw)), "quota", true);
        } catch (RuntimeException ignored) {
            /* 默认开启提醒 */
            return true;
        }
    }
}
