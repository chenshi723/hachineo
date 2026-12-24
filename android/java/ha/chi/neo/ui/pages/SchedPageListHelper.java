package ha.chi.neo.ui.pages;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SchedRunPolicy;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 定时任务列表页视图渲染器（供 SchedPageView 调用）。 */
final class SchedPageListHelper {
    private static final int MP = SchedUiKit.MP;
    private static final int WC = SchedUiKit.WC;

    private SchedPageListHelper() {}

    static void renderList(Context c, SchedPageView p, LinearLayout body) {
        NativeTheme theme = p.theme;
        LinearLayout top = SchedUiKit.hBox(c);
        TextView headTv = SchedUiKit.tv(c, theme, 13f, false, theme.fgSub, NativeTheme.t("定时任务"));
        top.addView(headTv, new LinearLayout.LayoutParams(0, WC, 1f));
        top.addView(PageShellKit.StyledButton.makeButton(
                c, theme, "+ " + NativeTheme.t("新建定时任务"), "primary", true,
                () -> p.actions.openTaskDialog(null, null, "")));
        body.addView(top, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G2_DP)));

        if (p.schedData == null && !p.listError.isEmpty()) {
            addBanner(c, p, body, "err", NativeTheme.f("定时任务读取失败：{0}", p.listError));
            return;
        }
        if (p.schedData == null) {
            TextView loading = SchedUiKit.tv(c, theme, 13.5f, false, theme.fgMuted, NativeTheme.t("加载中…"));
            body.addView(loading, SchedUiKit.llp(MP, WC, 0, theme.dp(12), 0, 0));
            return;
        }
        if (!p.listError.isEmpty()) {
            addBanner(c, p, body, "warn", NativeTheme.f("刷新失败，显示的是上次读到的：{0}", p.listError));
        }

        for (SchedModels.MissedItem mi : p.schedData.missed()) {
            SchedModels.SchedTask mt = p.schedData.findTask(mi.taskId());
            if (mt != null) {
                View mc = buildMissedCard(c, p, mt, mi);
                body.addView(mc, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G2_DP)));
            }
        }

        TextView note = SchedUiKit.tv(
                c,
                theme,
                12.5f,
                false,
                theme.fgSub,
                NativeTheme.t("到点在指定目录自动运行，结果存为会话；无人值守期间需确认的操作自动拒绝，错过任务按各任务策略处理。"));
        note.setLineSpacing(theme.dpF(3f), 1f);
        note.setBackground(SchedUiKit.roundBg(theme, theme.tokens.bg2, 12f, 0, 0));
        note.setPadding(theme.dp(12), theme.dp(9), theme.dp(12), theme.dp(9));
        body.addView(note, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G3_DP)));

        List<SchedModels.SchedTask> all = p.schedData.tasks();
        List<SchedModels.SchedTask> shown = new ArrayList<>();
        if (!all.isEmpty()) {
            FormControlsKit.SegmentedBar seg = new FormControlsKit.SegmentedBar(c, theme);
            seg.setOptions(
                    new String[]{"all", "on", "off"},
                    new String[]{NativeTheme.t("全部"), NativeTheme.t("开着的"), NativeTheme.t("关着的")});
            seg.setSelected(p.listFilter);
            seg.setOnSelect(id -> {
                if (!id.equals(p.listFilter)) {
                    p.listFilter = id;
                    p.render();
                }
            });
            body.addView(seg, SchedUiKit.llp(WC, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G2_DP)));
        }
        for (SchedModels.SchedTask t : all) {
            if ("all".equals(p.listFilter) || ("on".equals(p.listFilter) ? t.on() : !t.on())) {
                shown.add(t);
            }
        }

        Set<String> blocked = p.schedData.allowLogin() ? Set.of() : p.schedData.loginTasks();
        PageShellKit.CardList card = new PageShellKit.CardList(c, theme);
        if (shown.isEmpty()) {
            String emptyMsg = NativeTheme.t(all.isEmpty() ? "还没有定时任务。比如每天早上让它看一眼 CI。" : "没有");
            card.addRow(SchedUiKit.emptyTv(c, theme, emptyMsg));
        } else {
            for (SchedModels.SchedTask t : shown) {
                card.addRow(buildTaskRow(c, p, t, blocked.contains(t.id())));
            }
        }
        body.addView(card);
        body.addView(new PageShellKit.SectionHeader(c, theme, NativeTheme.t("花费与额度")));
        body.addView(buildBudgetCard(c, p, p.schedData.budget()));
        body.addView(new PageShellKit.SectionHeader(c, theme, NativeTheme.t("订阅账户")));
        body.addView(buildAllowLoginCard(c, p, p.schedData.allowLogin(), blocked.size()));
        body.addView(new PageShellKit.SectionHeader(c, theme, NativeTheme.t("叫醒")));
        body.addView(buildWakeCard(c, p));
    }

    private static void addBanner(Context c, SchedPageView p, LinearLayout body, String kind, String msg) {
        NativeTheme theme = p.theme;
        PageShellKit.BannerView bv = new PageShellKit.BannerView(c, theme, kind, msg);
        bv.setAction(NativeTheme.t("重试"), () -> {
            p.listError = "";
            p.render();
            p.actions.loadList(false);
        });
        body.addView(bv, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G3_DP)));
    }

    private static View buildMissedCard(
            Context c, SchedPageView p, SchedModels.SchedTask t, SchedModels.MissedItem mi) {
        NativeTheme theme = p.theme;
        LinearLayout card = SchedUiKit.vBox(c);
        LinearLayout top = SchedUiKit.hBox(c);
        LinearLayout acts = SchedUiKit.hBox(c);
        card.setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10));
        int bgCol = ThemeTokens.withAlpha(theme.warnColor, theme.dark ? 0x24 : 0x1A);
        card.setBackground(SchedUiKit.roundBg(theme, bgCol, 12f, 1f, ThemeTokens.withAlpha(theme.warnColor, 0x60)));

        ImageView ic = SchedUiKit.iv(c);
        ThemeIcons.applyTo(ic, "ic_tool_clock", theme.warnColor);
        top.addView(ic, SchedUiKit.llp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(8), 0));
        String title = NativeTheme.t("错过 1 次：") + NativeTheme.f("「{0}」{1}", t.name(), NativeSchedClient.whenText(mi.at()));
        top.addView(SchedUiKit.tv(c, theme, 13.5f, false, theme.fg, title), new LinearLayout.LayoutParams(0, WC, 1f));

        acts.setGravity(Gravity.END);
        boolean busy = p.inFlight.contains("missed:" + mi.taskId() + ":" + mi.at());
        TextView rb = PageShellKit.StyledButton.makeButton(
                c, theme, NativeTheme.t("立即补跑"), "primary", true, () -> p.actions.handleMissed(mi, "run"));
        rb.setEnabled(!busy);
        TextView sb = PageShellKit.StyledButton.makeButton(
                c, theme, NativeTheme.t("忽略"), "ghost", true, () -> p.actions.handleMissed(mi, "skip"));
        sb.setEnabled(!busy);
        acts.addView(rb, SchedUiKit.llp(WC, WC, 0, theme.dp(8), theme.dp(8), 0));
        acts.addView(sb, SchedUiKit.llp(WC, WC, 0, theme.dp(8), 0, 0));
        card.addView(top);
        card.addView(acts);
        return card;
    }

    private static View buildTaskRow(Context c, SchedPageView p, SchedModels.SchedTask t, boolean blocked) {
        NativeTheme theme = p.theme;
        LinearLayout row = SchedUiKit.hBox(c);
        LinearLayout col = SchedUiKit.vBox(c);
        LinearLayout sub = SchedUiKit.hBox(c);
        LinearLayout pills = SchedUiKit.hBox(c);
        row.setPadding(0, theme.dp(11), 0, theme.dp(11));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> p.enterDetail(t.id()));

        TextView name = SchedUiKit.tv(c, theme, 14.5f, true, theme.fg, t.name());
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(name);

        SchedModels.ProjectBrief proj = SchedRunPolicy.findProject(p.projects, t.projectId());
        String nx = t.on()
                ? (t.nextAt() > 0L ? NativeTheme.f("下次 {0}", NativeSchedClient.whenText(t.nextAt())) : NativeTheme.t("不会再跑"))
                : NativeTheme.t("已关");
        int baseW = p.getWidth() > 0 ? p.getWidth() : c.getResources().getDisplayMetrics().widthPixels;
        int availPx = Math.max(
                theme.dp(180),
                Math.min(baseW - p.insetL - p.insetR, theme.dp(SkinPageMetrics.PAGE_MAX_W_NARROW_DP)) - theme.dp(112));

        TextView freqTv = SchedUiKit.tv(c, theme, 12.5f, false, theme.fgMuted, NativeSchedClient.freqText(t.freq()));
        freqTv.setSingleLine(true);
        freqTv.setEllipsize(TextUtils.TruncateAt.END);
        freqTv.setMaxWidth((int) (availPx * (proj != null ? 0.36f : 0.52f)));
        sub.addView(freqTv);
        if (proj != null) {
            sub.addView(SchedUiKit.tv(c, theme, 12.5f, false, theme.fgMuted, " · "));
            sub.addView(
                    SchedUiKit.makeProjectDot(c, theme, proj.color()),
                    SchedUiKit.llp(theme.dp(7), theme.dp(7), 0, 0, theme.dp(4), 0));
            TextView pTv = SchedUiKit.tv(c, theme, 12.5f, false, theme.fgMuted, proj.name());
            pTv.setSingleLine(true);
            pTv.setEllipsize(TextUtils.TruncateAt.END);
            pTv.setMaxWidth((int) (availPx * 0.24f));
            sub.addView(pTv);
        }
        TextView nxTv = SchedUiKit.tv(c, theme, 12.5f, false, theme.fgMuted, " · " + nx);
        nxTv.setSingleLine(true);
        nxTv.setEllipsize(TextUtils.TruncateAt.END);
        sub.addView(nxTv, new LinearLayout.LayoutParams(0, WC, 1f));
        col.addView(sub, SchedUiKit.llp(MP, WC, 0, theme.dp(3), 0, 0));

        if (blocked) {
            pills.addView(
                    new PageShellKit.StatusPill(c, theme, "err", NativeTheme.t("订阅账户 · 不会跑"), false),
                    SchedUiKit.llp(WC, WC, 0, 0, theme.dp(6), 0));
        } else if (!t.projectId().isEmpty() && proj == null && p.projectsLoaded) {
            pills.addView(
                    new PageShellKit.StatusPill(c, theme, "err", NativeTheme.t("项目已删除 · 不会跑"), false),
                    SchedUiKit.llp(WC, WC, 0, 0, theme.dp(6), 0));
        }
        if (p.schedData != null && p.schedData.running().contains(t.id())) {
            pills.addView(new PageShellKit.StatusPill(c, theme, "acc", NativeTheme.t("在跑"), true));
        } else if (t.last() != null) {
            String kind = "ok".equals(t.last().st()) ? "ok" : ("err".equals(t.last().st()) ? "err" : "neutral");
            pills.addView(new PageShellKit.StatusPill(c, theme, kind, NativeSchedClient.whenText(t.last().at()), false));
        } else {
            pills.addView(new PageShellKit.StatusPill(c, theme, "neutral", NativeTheme.t("没跑过"), false));
        }

        pills.setOnClickListener(v -> p.enterDetail(t.id()));
        HorizontalScrollView pillsScroll = new HorizontalScrollView(c);
        pillsScroll.setHorizontalScrollBarEnabled(false);
        pillsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        pillsScroll.addView(pills, new HorizontalScrollView.LayoutParams(WC, WC));
        col.addView(pillsScroll, SchedUiKit.llp(MP, WC, 0, theme.dp(6), 0, 0));
        row.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));

        FormControlsKit.ToggleSwitch sw = SchedUiKit.makeToggle(
                c, theme, t.on(), !p.inFlight.contains("toggle:" + t.id()), NativeTheme.t("开关"));
        sw.setOnCheckedChange(on -> p.actions.toggleTask(t.id(), on, sw));
        row.addView(sw, SchedUiKit.llp(WC, WC, theme.dp(12), 0, 0, 0));
        return row;
    }

    private static View buildBudgetCard(Context c, SchedPageView p, SchedModels.Budget b) {
        NativeTheme theme = p.theme;
        PageShellKit.CardList card = new PageShellKit.CardList(c, theme);
        double fx = p.schedData != null ? p.schedData.fxRate() : 0.0;
        LinearLayout r1 = SchedUiKit.hBox(c);
        LinearLayout col = SchedUiKit.vBox(c);
        r1.setPadding(0, theme.dp(11), 0, theme.dp(11));

        String budgetTitle = b.daily() > 0.0
                ? NativeTheme.f(
                        "今天 {0} / 每日上限 {1}",
                        NativeSchedClient.costText(b.today(), fx),
                        NativeSchedClient.costText(b.daily(), fx))
                : NativeTheme.f("今天 {0} · 不设每日上限", NativeSchedClient.costText(b.today(), fx));
        col.addView(SchedUiKit.tv(c, theme, 14f, true, theme.fg, budgetTitle));

        if (b.daily() > 0.0) {
            float frac = (float) Math.max(0.0, Math.min(1.0, b.today() / b.daily()));
            LinearLayout bar = SchedUiKit.hBox(c);
            bar.setBackground(SchedUiKit.roundBg(theme, theme.tokens.bg3, 3f, 0, 0));
            View fill = new View(c);
            fill.setBackground(SchedUiKit.roundBg(theme, frac >= 1f ? theme.errColor : theme.accent, 3f, 0, 0));
            bar.addView(fill, new LinearLayout.LayoutParams(0, MP, frac));
            bar.addView(new View(c), new LinearLayout.LayoutParams(0, MP, 1f - frac));
            col.addView(bar, SchedUiKit.llp(MP, theme.dp(6), 0, theme.dp(7), 0, 0));
        }

        TextView desc = SchedUiKit.tv(
                c, theme, 12.5f, false, theme.fgMuted,
                NativeTheme.t("达上限后跳过当日剩余任务（仅统计官方接口费用，第三方调用不计入）。"));
        col.addView(desc, SchedUiKit.llp(MP, WC, 0, theme.dp(4), 0, 0));
        r1.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
        TextView editBtn = PageShellKit.StyledButton.makeButton(
                c, theme, NativeTheme.t("改上限"), "ghost", true, () -> p.actions.openBudgetDialog(b.daily()));
        r1.addView(editBtn, SchedUiKit.llp(WC, WC, theme.dp(10), 0, 0, 0));
        card.addRow(r1);

        SchedModels.MonthStats m = b.month();
        card.addRow(new FormControlsKit.SettingRow(
                c,
                theme,
                NativeTheme.f("本月 {0} · 跑了 {1} 次", NativeSchedClient.costText(m.cost(), fx), m.runs()),
                NativeTheme.f("成功 {0} · 失败 {1} · 跳过 {2}", m.ok(), m.err(), m.skip()),
                null));
        return card;
    }

    private static View buildAllowLoginCard(Context c, SchedPageView p, boolean allowLogin, int blockedCount) {
        NativeTheme theme = p.theme;
        PageShellKit.CardList card = new PageShellKit.CardList(c, theme);
        FormControlsKit.ToggleSwitch sw = SchedUiKit.makeToggle(
                c, theme, allowLogin, !p.inFlight.contains("allow-login"), NativeTheme.t("允许用订阅账户跑"));
        sw.setOnCheckedChange(on -> p.actions.handleAllowLogin(on, sw));
        LinearLayout wrap = SchedUiKit.vBox(c);
        wrap.addView(new FormControlsKit.SettingRow(
                c,
                theme,
                NativeTheme.t("允许用订阅账户跑"),
                NativeTheme.t("个人订阅默认禁用定时任务；开启前请确认符合上游服务条款（API Key 不受限）。"),
                sw));
        if (blockedCount > 0) {
            TextView warn = SchedUiKit.tv(
                    c, theme, 12.5f, false, theme.warnColor,
                    NativeTheme.f("{0} 个任务会用订阅账户，现在不会跑", blockedCount));
            wrap.addView(warn, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(10)));
        }
        card.addRow(wrap);
        return card;
    }

    private static View buildWakeCard(Context c, SchedPageView p) {
        NativeTheme theme = p.theme;
        PageShellKit.CardList card = new PageShellKit.CardList(c, theme);
        card.addRow(new FormControlsKit.SettingRow(
                c,
                theme,
                NativeTheme.t("App 活着就准点跑"),
                NativeTheme.t("计时在网关里：App 开着或在后台运行时到点就跑；被系统清掉、关机时会错过，下次打开按任务的「错过了」设置处理。"),
                null));
        TextView goBtn = PageShellKit.StyledButton.makeButton(
                c, theme, NativeTheme.t("去设置"), "ghost", true, () -> {
                    if (p.host != null) {
                        p.host.openSettings("run");
                    }
                });
        FormControlsKit.SettingRow r2 = new FormControlsKit.SettingRow(
                c,
                theme,
                NativeTheme.t("后台运行"),
                NativeTheme.t("锁屏后要能接着跑完，得允许后台运行、不被省电策略冻结"),
                goBtn);
        r2.setCompactControl(true);
        card.addRow(r2);
        return card;
    }
}
