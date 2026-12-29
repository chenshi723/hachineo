package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.NativeUsageClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import ha.chi.neo.ui.widgets.QuotaMeter;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;

/** 「额度与消费」卡片绑定器及「管理统计数据」弹窗构建器。 */
final class UsageAccountCardHelper {
    private static final int MP = UsagePosterRenderer.MP;
    private static final int WC = UsagePosterRenderer.WC;

    private UsageAccountCardHelper() {}

    static FormControlsKit.GoldenDialog showManageDialog(
            Context ctx,
            NativeTheme theme,
            UsageModels.UsageData data,
            int curY,
            int curM,
            UsagePosterRenderer.ManageCallbacks cb) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.t("管理统计数据"), 460);
        FormControlsKit.ToggleSwitch sw = new FormControlsKit.ToggleSwitch(ctx, theme);
        sw.setChecked(data != null && !data.off());
        sw.setEnabled(data != null);
        sw.setOnCheckedChange(want -> {
            sw.setEnabled(false);
            cb.onToggleRecording(want, ok -> {
                if (!ok) {
                    sw.setChecked(!want, false);
                }
                sw.setEnabled(true);
            });
        });
        dlg.body().addView(
                new FormControlsKit.SettingRow(ctx, theme, NativeTheme.t("记录使用统计"), buildStatsNote(data), sw));

        LinearLayout acts = new LinearLayout(ctx);
        acts.setOrientation(LinearLayout.VERTICAL);
        String monthTitle = UsagePosterRenderer.formatMonthTitle(curY, curM);
        acts.addView(
                PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("从历史会话重新补算"), "ghost", false, () -> {
                    dlg.dismiss();
                    String since = data != null && data.sinceMs() > 0L
                            ? DateFormat.getDateInstance(DateFormat.MEDIUM, UsagePosterRenderer.appLocale())
                                    .format(new Date(data.sinceMs()))
                            : "";
                    String msg = NativeTheme.f("按现存的会话记录重新补算 {0} 之前的统计？删掉的会话补不回来，那部分会变少。", since);
                    cb.onShowDialog(buildConfirm(
                            ctx, theme, NativeTheme.t("从历史会话重新补算"), msg, UiCopy.confirm(), "primary", cb::onReimport));
                }),
                new LinearLayout.LayoutParams(MP, WC));
        acts.addView(
                PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("清除这个月"), "danger", false, () -> {
                    dlg.dismiss();
                    cb.onShowDialog(buildConfirm(
                            ctx,
                            theme,
                            NativeTheme.t("清除这个月"),
                            NativeTheme.f("清除 {0} 的统计？", monthTitle),
                            UiCopy.clear(),
                            "danger",
                            () -> cb.onClearMonth(curY, curM, monthTitle)));
                }),
                UsagePosterRenderer.mlp(MP, WC, 0, theme.dp(8), 0, 0));
        acts.addView(
                PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("清空全部"), "danger", false, () -> {
                    dlg.dismiss();
                    cb.onShowDialog(buildConfirm(
                            ctx,
                            theme,
                            NativeTheme.t("清空全部"),
                            NativeTheme.t("清空全部使用统计？之后从现在重新开始记。"),
                            UiCopy.clear(),
                            "danger",
                            cb::onClearAll));
                }),
                UsagePosterRenderer.mlp(MP, WC, 0, theme.dp(8), 0, 0));
        dlg.body().addView(acts, UsagePosterRenderer.mlp(MP, WC, 0, theme.dp(10), 0, 0));
        return dlg;
    }

    private static FormControlsKit.GoldenDialog buildConfirm(
            Context ctx, NativeTheme t, String title, String msg, String okLbl, String variant, Runnable onOk) {
        FormControlsKit.GoldenDialog d = FormControlsKit.GoldenDialog.compact(ctx, t, title, 420);
        TextView tv = UsagePosterRenderer.makeTv(ctx, t, 14f, false, t.fgSub, false, msg);
        tv.setLineSpacing(t.dpF(3f), 1f);
        d.body().addView(tv, new LinearLayout.LayoutParams(MP, WC));
        d.addFooterButton(UiCopy.cancel(), "ghost", d::dismiss);
        d.addFooterButton(okLbl, variant, () -> {
            d.dismiss();
            onOk.run();
        });
        return d;
    }

    private static String buildStatsNote(UsageModels.UsageData d) {
        if (d == null) {
            return "";
        }
        String head = d.off()
                ? NativeTheme.t("已暂停记录。")
                : NativeTheme.f(
                        "从 {0} 起实时记录。",
                        DateFormat.getDateInstance(DateFormat.MEDIUM, UsagePosterRenderer.appLocale())
                                .format(new Date(d.sinceMs())));
        StringBuilder sb = new StringBuilder(head);
        if (d.hasImported()) {
            sb.append(' ').append(NativeTheme.t("更早的部分是从历史会话补算的（删掉的会话补不回来）。"));
        }
        return sb.append(' ').append(NativeTheme.t("只记次数和用量，不记对话内容；数据只存在本机。")).toString();
    }

    static void bindAccountCard(
            Context ctx,
            NativeTheme t,
            NativeUsageClient.AccountOverview ov,
            UsageModels.QuotaLimits cachedLimits,
            TextView acctNameTv,
            LinearLayout curBox,
            LinearLayout othersBox,
            Set<String> expandedOthers) {
        curBox.removeAllViews();
        othersBox.removeAllViews();
        if (ov == null || ov.activeProvider() == null) {
            acctNameTv.setText("");
            curBox.addView(UsagePosterRenderer.makeTv(
                    ctx, t, 12.5f, false, t.tokens.fg3Decor, false, UiCopy.reading()));
            return;
        }
        boolean en = !NativeHostBridge.lang().startsWith("zh");
        NativeUsageClient.ProviderEntry act = ov.activeProvider();
        acctNameTv.setText(act.localizedLabel(en));
        if (act.login()) {
            if (cachedLimits != null && cachedLimits.hasAnyWindow()) {
                addQuotaViews(ctx, t, curBox, cachedLimits);
            } else if (ov.activeBilling() != null) {
                addBillingViews(ctx, t, curBox, ov.activeBilling());
                if ("antigravity".equals(act.id()) || "antigravity-enterprise".equals(act.id())) {
                    curBox.addView(UsagePosterRenderer.makeTv(
                            ctx,
                            t,
                            12f,
                            false,
                            t.tokens.fg3Decor,
                            false,
                            NativeTheme.t("正在同步 Google Antigravity 订阅额度，此处先显示本机 token 用量（点右上角「刷新」可立即查询）。")));
                }
            } else {
                String note = NativeTheme.isCodex()
                        ? NativeTheme.t("按 ChatGPT / Codex 账户订阅档位使用，本机 Token 统计见「用量」页")
                        : NativeTheme.t("按 Google Antigravity 账户订阅档位使用，本机 Token 统计见「用量」页");
                curBox.addView(UsagePosterRenderer.makeTv(ctx, t, 12f, false, t.tokens.fg3Decor, false, note));
            }
        } else if (ov.activeBilling() != null) {
            addBillingViews(ctx, t, curBox, ov.activeBilling());
        } else {
            curBox.addView(UsagePosterRenderer.makeTv(
                    ctx, t, 12f, false, t.tokens.fg3Decor, false, NativeTheme.t("查不到这个接口的额度")));
        }
        if (!ov.others().isEmpty()) {
            othersBox.addView(
                    UsagePosterRenderer.makeTv(ctx, t, 12f, true, t.fgSub, false, NativeTheme.t("其他接口")),
                    UsagePosterRenderer.mlp(MP, WC, 0, t.dp(12), 0, t.dp(4)));
            for (NativeUsageClient.OtherProviderState o : ov.others()) {
                addOtherProviderRow(ctx, t, othersBox, o, en, expandedOthers);
            }
        }
    }

    private static void addOtherProviderRow(
            Context ctx,
            NativeTheme t,
            LinearLayout parent,
            NativeUsageClient.OtherProviderState o,
            boolean en,
            Set<String> expanded) {
        String pid = o.provider().id();
        boolean open = expanded.contains(pid);
        View div = new View(ctx);
        div.setBackgroundColor(t.divider);
        parent.addView(div, new LinearLayout.LayoutParams(MP, t.borderPx(1f)));

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, t.dp(8), 0, t.dp(8));
        head.setClickable(true);
        head.setFocusable(true);

        String brief;
        if (o.provider().login()) {
            brief = (o.loginStatus() != null && o.loginStatus().limits() != null)
                    ? quotaBriefText(o.loginStatus().limits())
                    : NativeTheme.t("发一条消息后显示");
        } else {
            brief = o.billing() != null
                    ? NativeTheme.f("今日 {0} tokens", UsageModels.formatCompactCount(o.billing().todayTotal()))
                    : "—";
        }
        ImageView chev = new ImageView(ctx);
        chev.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(chev, open ? "ic_chev_up" : "ic_chev_down", t.tokens.fg3Decor);
        head.addView(
                UsagePosterRenderer.makeTv(ctx, t, 13.5f, false, t.fg, false, o.provider().localizedLabel(en)),
                new LinearLayout.LayoutParams(0, WC, 1f));
        head.addView(
                UsagePosterRenderer.makeTv(ctx, t, 12f, false, t.tokens.fg3Decor, false, brief),
                UsagePosterRenderer.mlp(WC, WC, t.dp(6), 0, t.dp(6), 0));
        head.addView(chev, new LinearLayout.LayoutParams(t.dp(16), t.dp(16)));

        LinearLayout det = new LinearLayout(ctx);
        det.setOrientation(LinearLayout.VERTICAL);
        det.setVisibility(open ? View.VISIBLE : View.GONE);
        if (open) {
            fillOtherDetail(ctx, t, det, o);
        }
        head.setOnClickListener(v -> {
            if (expanded.contains(pid)) {
                expanded.remove(pid);
            } else {
                expanded.add(pid);
            }
            boolean on = expanded.contains(pid);
            det.setVisibility(on ? View.VISIBLE : View.GONE);
            ThemeIcons.applyTo(chev, on ? "ic_chev_up" : "ic_chev_down", t.tokens.fg3Decor);
            if (on && det.getChildCount() == 0) {
                fillOtherDetail(ctx, t, det, o);
            }
        });
        parent.addView(head, new LinearLayout.LayoutParams(MP, WC));
        parent.addView(det, new LinearLayout.LayoutParams(MP, WC));
    }

    private static void fillOtherDetail(
            Context ctx, NativeTheme t, LinearLayout det, NativeUsageClient.OtherProviderState o) {
        det.removeAllViews();
        det.setPadding(0, 0, 0, t.dp(8));
        if (o.provider().login() && o.loginStatus() != null && o.loginStatus().limits() != null) {
            addQuotaViews(ctx, t, det, o.loginStatus().limits());
        } else if (o.billing() != null) {
            addBillingViews(ctx, t, det, o.billing());
        }
    }

    private static void addQuotaViews(
            Context ctx, NativeTheme t, LinearLayout box, UsageModels.QuotaLimits l) {
        for (UsageModels.LabeledWindow lw : l.windows(System.currentTimeMillis() / 1000L)) {
            UsageModels.QuotaWindow w = lw.window();
            int pct = QuotaMeter.displayPercent(w);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            String baseLbl = "5h".equals(lw.windowKind())
                    ? NativeTheme.t("5 小时")
                    : ("wk-model".equals(lw.windowKind())
                            ? NativeTheme.f("每周 · {0}", lw.modelSuffix())
                            : NativeTheme.t("每周"));
            QuotaMeter bar = new QuotaMeter(ctx, QuotaMeter.WidthMode.MIN_VISIBLE);
            bar.bindQuota(t, w, t.dpF(3f), QuotaMeter.WidthMode.MIN_VISIBLE);
            String rowLbl = lw.groupPrefix().isEmpty() ? baseLbl : (lw.groupPrefix() + " · " + baseLbl);
            row.addView(
                    UsagePosterRenderer.makeTv(ctx, t, 12.5f, false, t.fg, false, rowLbl),
                    UsagePosterRenderer.mlp(WC, WC, 0, 0, t.dp(8), 0));
            row.addView(bar, new LinearLayout.LayoutParams(0, t.dp(6), 1f));
            row.addView(
                    UsagePosterRenderer.makeTv(
                            ctx, t, 12f, false, QuotaMeter.valueTextColor(t, pct), true, NativeTheme.f("已用 {0}%", pct)),
                    UsagePosterRenderer.mlp(WC, WC, t.dp(8), 0, 0, 0));
            box.addView(row, UsagePosterRenderer.mlp(MP, WC, 0, t.dp(4), 0, 0));
            if (w.resetsAtSec() > 0L) {
                String resetTxt = NativeTheme.f("{0} 重置", UsagePosterRenderer.formatResetTime(w.resetsAtSec(), false));
                box.addView(
                        UsagePosterRenderer.makeTv(ctx, t, 11.5f, false, t.tokens.fg3Decor, false, resetTxt),
                        UsagePosterRenderer.mlp(MP, WC, 0, t.dp(1), 0, t.dp(2)));
            }
        }
        if (l.credits() >= 0) {
            box.addView(
                    UsagePosterRenderer.makeTv(
                            ctx, t, 12f, false, t.tokens.fg3Decor, false, NativeTheme.f("AI Credits 剩余：{0}", l.credits())),
                    UsagePosterRenderer.mlp(MP, WC, 0, t.dp(4), 0, 0));
        }
        if (l.stale()) {
            box.addView(
                    UsagePosterRenderer.makeTv(
                            ctx,
                            t,
                            12f,
                            false,
                            t.warnColor,
                            false,
                            NativeTheme.t("订阅额度同步失败，当前显示旧缓存（可能受地区或资格限制）")),
                    UsagePosterRenderer.mlp(MP, WC, 0, t.dp(4), 0, 0));
        }
        long agoMin = l.atMs() > 0L ? Math.max(0L, Math.round((System.currentTimeMillis() - l.atMs()) / 60_000.0)) : 0L;
        String agoTxt = agoMin < 1L
                ? NativeTheme.t("额度刚刚更新")
                : NativeTheme.f("额度更新于 {0} 分钟前（每轮对话后刷新）", agoMin);
        box.addView(
                UsagePosterRenderer.makeTv(ctx, t, 11.5f, false, t.tokens.fg3Decor, false, agoTxt),
                UsagePosterRenderer.mlp(MP, WC, 0, t.dp(4), 0, 0));
    }

    private static void addBillingViews(
            Context ctx, NativeTheme t, LinearLayout box, UsageModels.BillingInfo b) {
        String td = b.hasTok()
                ? NativeTheme.f(
                        "输入 {0} · 输出 {1} · 缓存 {2}",
                        UsageModels.formatCompactCount(b.todayIn()),
                        UsageModels.formatCompactCount(b.todayOut()),
                        UsageModels.formatCompactCount(b.todayCache()))
                : "—";
        String all = b.hasAnyData()
                ? NativeTheme.f(
                        "输入 {0} · 输出 {1} · 缓存 {2}",
                        UsageModels.formatCompactCount(b.totalIn()),
                        UsageModels.formatCompactCount(b.totalOut()),
                        UsageModels.formatCompactCount(b.totalCache()))
                : "—";
        box.addView(makeKvRow(ctx, t, NativeTheme.t("今日 token"), td));
        box.addView(makeKvRow(ctx, t, NativeTheme.t("累计 token"), all));
        if (!b.hasTok()) {
            box.addView(
                    UsagePosterRenderer.makeTv(
                            ctx, t, 12f, false, t.tokens.fg3Decor, false, NativeTheme.t("用这个接口跑完一轮后开始记录")),
                    UsagePosterRenderer.mlp(MP, WC, 0, t.dp(4), 0, 0));
        }
    }

    private static String quotaBriefText(UsageModels.QuotaLimits l) {
        List<UsageModels.LabeledWindow> ws = l.windows(System.currentTimeMillis() / 1000L);
        if (ws.isEmpty()) {
            return "";
        }
        List<String> ps = new ArrayList<>();
        for (int i = 0; i < Math.min(2, ws.size()); i++) {
            String k = "5h".equals(ws.get(i).windowKind()) ? NativeTheme.t("5 小时已用") : NativeTheme.t("每周已用");
            ps.add(k + " " + ws.get(i).window().usedPercentRounded() + "%");
        }
        if (l.stale()) {
            ps.add(NativeTheme.t("缓存"));
        }
        return String.join(" · ", ps);
    }

    private static LinearLayout makeKvRow(Context ctx, NativeTheme t, String k, String v) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, t.dp(3), 0, t.dp(3));
        r.addView(
                UsagePosterRenderer.makeTv(ctx, t, 12.5f, false, t.fgSub, false, k),
                UsagePosterRenderer.mlp(WC, WC, 0, 0, t.dp(10), 0));
        TextView vv = UsagePosterRenderer.makeTv(ctx, t, 12.5f, false, t.fg, true, v);
        vv.setGravity(Gravity.END);
        r.addView(vv, new LinearLayout.LayoutParams(0, WC, 1f));
        return r;
    }
}
