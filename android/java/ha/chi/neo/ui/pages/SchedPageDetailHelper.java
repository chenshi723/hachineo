package ha.chi.neo.ui.pages;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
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
import ha.chi.neo.ui.widgets.NativeMarkdownListHelper;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;

/** 定时任务详情页渲染与预算上限弹窗构建器（供 SchedPageView 调用）。 */
final class SchedPageDetailHelper {
    private static final int MP = SchedUiKit.MP;
    private static final int WC = SchedUiKit.WC;

    private SchedPageDetailHelper() {}

    static void renderDetail(Context c, SchedPageView p, LinearLayout body) {
        NativeTheme theme = p.theme;
        LinearLayout top = SchedUiKit.hBox(c);
        top.addView(PageShellKit.StyledButton.makeButton(
                c, theme, "← " + NativeTheme.t("返回"), "ghost", true, p::exitDetail));
        top.addView(new View(c), new LinearLayout.LayoutParams(0, 1, 1f));
        if (p.taskDetail != null) {
            SchedModels.SchedTask x = p.taskDetail.task();
            top.addView(
                    PageShellKit.StyledButton.makeButton(
                            c, theme, NativeTheme.t("编辑"), "ghost", true, () -> p.actions.openTaskDialog(x, null, "")),
                    SchedUiKit.llp(WC, WC, 0, 0, theme.dp(6), 0));
            ImageView more = SchedUiKit.iv(c);
            more.setContentDescription(NativeTheme.t("更多"));
            more.setClickable(true);
            more.setFocusable(true);
            more.setPadding(theme.dp(8), theme.dp(6), theme.dp(8), theme.dp(6));
            ThemeIcons.applyTo(more, "ic_more_horiz", theme.fgSub);
            more.setOnClickListener(v -> p.actions.showTaskMenu(v, x));
            top.addView(more, new LinearLayout.LayoutParams(theme.dp(36), theme.dp(34)));
        }
        body.addView(top, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G3_DP)));

        if (p.taskDetail == null) {
            TextView loading = SchedUiKit.tv(c, theme, 13.5f, false, theme.fgMuted, NativeTheme.t("加载中…"));
            body.addView(loading, SchedUiKit.llp(MP, WC, 0, theme.dp(12), 0, 0));
            return;
        }

        SchedModels.SchedTask x = p.taskDetail.task();
        double fx = p.schedData != null ? p.schedData.fxRate() : 0.0;
        PageShellKit.CardList stCard = new PageShellKit.CardList(c, theme);
        FormControlsKit.ToggleSwitch sw = SchedUiKit.makeToggle(
                c, theme, x.on(), !p.inFlight.contains("toggle:" + x.id()), NativeTheme.t("开关"));
        sw.setOnCheckedChange(on -> p.actions.toggleTask(x.id(), on, sw));
        String nextText = x.on()
                ? (x.nextAt() > 0L ? NativeTheme.f("下次 {0}", NativeSchedClient.whenText(x.nextAt())) : NativeTheme.t("不会再跑"))
                : NativeTheme.t("不会自己跑");
        stCard.addRow(new FormControlsKit.SettingRow(
                c,
                theme,
                NativeTheme.t(x.on() ? "开着" : "关着"),
                NativeSchedClient.freqText(x.freq()) + " · " + nextText,
                sw));

        String pm = x.pauseMode(System.currentTimeMillis());
        TextView pBtn = SchedUiKit.makePickerBtn(
                c, theme, NativeSchedClient.pauseLabel(pm), v -> p.actions.showPauseMenu(v, x, pm));
        pBtn.setEnabled(!p.inFlight.contains("pause:" + x.id()));
        String pauseDesc = "until".equals(pm)
                ? NativeTheme.f("暂停到 {0}，到时间自动恢复", NativeSchedClient.whenText(x.pausedUntil()))
                : NativeTheme.t("到时间自动恢复");
        FormControlsKit.SettingRow pr = new FormControlsKit.SettingRow(
                c, theme, NativeTheme.t("暂停一阵"), pauseDesc, pBtn);
        pr.setCompactControl(true);
        stCard.addRow(pr);
        body.addView(stCard);

        body.addView(new PageShellKit.SectionHeader(c, theme, NativeTheme.t("要做的事")));
        PageShellKit.CardList pCard = new PageShellKit.CardList(c, theme);
        pCard.setContentPaddingDp(13, 12);
        TextView pTv = SchedUiKit.tv(c, theme, 14f, false, theme.fg, x.prompt());
        pTv.setLineSpacing(theme.dpF(4f), 1f);
        pCard.addRow(pTv);
        body.addView(pCard);

        body.addView(new PageShellKit.SectionHeader(c, theme, NativeTheme.t("怎么跑")));
        PageShellKit.CardList kvCard = new PageShellKit.CardList(c, theme);
        kvCard.setContentPaddingDp(13, 10);
        SchedModels.ProjectBrief proj = SchedRunPolicy.findProject(p.projects, x.projectId());
        boolean warn = proj == null && !x.projectId().isEmpty() && p.projectsLoaded;
        String[][] pairs = NativeSchedClient.buildKvPairs(x, proj, fx, p.projectsLoaded);
        LinearLayout grid = SchedUiKit.vBox(c);
        for (int i = 0; i < pairs.length; i++) {
            LinearLayout r = SchedUiKit.hBox(c);
            r.setGravity(Gravity.TOP);
            TextView k = SchedUiKit.tv(c, theme, 13f, false, theme.fgMuted, pairs[i][0]);
            k.setMinWidth(theme.dp(88));
            r.addView(k, SchedUiKit.llp(WC, WC, 0, 0, theme.dp(10), 0));
            if (i == 0 && proj != null) {
                r.addView(
                        SchedUiKit.makeProjectDot(c, theme, proj.color()),
                        SchedUiKit.llp(theme.dp(8), theme.dp(8), 0, theme.dp(5), theme.dp(5), 0));
            }
            int valCol = (i == 0 && warn) ? theme.warnColor : theme.fg;
            r.addView(SchedUiKit.tv(c, theme, 13f, false, valCol, pairs[i][1]), new LinearLayout.LayoutParams(0, WC, 1f));
            grid.addView(r, SchedUiKit.llp(MP, WC, 0, i == 0 ? 0 : theme.dp(6), 0, 0));
        }
        kvCard.addRow(grid);
        body.addView(kvCard);

        LinearLayout runHead = SchedUiKit.hBox(c);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, WC, 1f);
        rlp.setMarginEnd(theme.dp(8));
        runHead.addView(SchedUiKit.tv(c, theme, 15.5f, true, theme.fg, NativeTheme.t("运行记录")), rlp);
        TextView runBtn = PageShellKit.StyledButton.makeButton(
                c,
                theme,
                NativeTheme.t(p.isTaskRunning(x.id()) ? "在跑…" : "立刻跑一次"),
                "primary",
                true,
                () -> p.actions.runTaskNow(x, false));
        runBtn.setEnabled(p.evalManualRun(x, false).allowed());
        runHead.addView(runBtn);
        body.addView(
                runHead,
                SchedUiKit.llp(MP, WC, 0, theme.dp(SkinPageMetrics.G4_DP), 0, theme.dp(SkinPageMetrics.G2_DP)));

        FormControlsKit.SegmentedBar rseg = new FormControlsKit.SegmentedBar(c, theme);
        rseg.setOptions(
                new String[]{"all", "bad"},
                new String[]{NativeTheme.t("全部"), NativeTheme.t("没成的")});
        rseg.setSelected(p.runFilter);
        rseg.setOnSelect(id -> {
            if (!id.equals(p.runFilter)) {
                p.runFilter = id;
                p.render();
            }
        });
        body.addView(rseg, SchedUiKit.llp(WC, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G2_DP)));

        PageShellKit.CardList runCard = new PageShellKit.CardList(c, theme);
        List<SchedModels.RunRecord> filtered = new ArrayList<>();
        for (SchedModels.RunRecord r : p.taskDetail.runs()) {
            if ("all".equals(p.runFilter) || !"ok".equals(r.st())) {
                filtered.add(r);
            }
        }
        if (filtered.isEmpty()) {
            runCard.addRow(SchedUiKit.emptyTv(c, theme, NativeTheme.t("还没跑过")));
        } else {
            for (SchedModels.RunRecord r : filtered) {
                runCard.addRow(buildRunRow(c, p, r, fx));
            }
        }
        if (p.taskDetail.runsTotal() > p.taskDetail.runs().size()) {
            String footText = NativeTheme.f(
                    "只列出最近 {0} 次，一共跑过 {1} 次", p.taskDetail.runs().size(), p.taskDetail.runsTotal());
            TextView foot = SchedUiKit.tv(c, theme, 12f, false, theme.fgMuted, footText);
            foot.setPadding(0, theme.dp(10), 0, theme.dp(10));
            runCard.addRow(foot);
        }
        body.addView(runCard);
    }

    private static View buildRunRow(Context c, SchedPageView p, SchedModels.RunRecord r, double fx) {
        NativeTheme theme = p.theme;
        LinearLayout wrap = SchedUiKit.vBox(c);
        LinearLayout row = SchedUiKit.hBox(c);
        LinearLayout col = SchedUiKit.vBox(c);
        wrap.setPadding(0, theme.dp(10), 0, theme.dp(10));

        boolean openSess = !r.sid().isEmpty() && !r.trial();
        boolean hasMd = !openSess && !r.full().isEmpty();
        boolean exp = hasMd && p.expandedRuns.contains(r.expandKey());

        FrameLayout badge = new FrameLayout(c);
        int icCol = "ok".equals(r.st())
                ? theme.okColor
                : ("err".equals(r.st()) ? theme.errColor : theme.fgMuted);
        int badgeBg = "ok".equals(r.st())
                ? ThemeTokens.withAlpha(theme.okColor, 0x24)
                : ("err".equals(r.st()) ? theme.tokens.rules.errBgColor(theme.tokens, theme.dark) : theme.tokens.bg3);
        badge.setBackground(SchedUiKit.roundBg(theme, badgeBg, 999f, 0, 0));

        ImageView stIv = SchedUiKit.iv(c);
        String stIcon = "ok".equals(r.st()) ? "ic_check" : ("err".equals(r.st()) ? "ic_close" : "ic_skip");
        ThemeIcons.applyTo(stIv, stIcon, icCol);
        badge.addView(stIv, new FrameLayout.LayoutParams(theme.dp(12), theme.dp(12), Gravity.CENTER));
        row.addView(badge, SchedUiKit.llp(theme.dp(22), theme.dp(22), 0, 0, theme.dp(10), 0));

        col.addView(SchedUiKit.tv(c, theme, 13.5f, false, theme.fg, r.msg().isEmpty() ? "—" : r.msg()));
        List<String> meta = new ArrayList<>(5);
        meta.add(NativeSchedClient.whenText(r.at()));
        if (r.dur() > 0L) {
            meta.add(NativeSchedClient.durText(r.dur()));
        }
        if (!"skip".equals(r.st())) {
            meta.add(NativeSchedClient.costText(r.cost(), fx));
        }
        if (r.trial()) {
            meta.add(NativeTheme.t("试跑"));
        }
        if (r.attempt() > 0) {
            meta.add(NativeTheme.f("第 {0} 次重试", r.attempt()));
        }
        col.addView(
                SchedUiKit.tv(c, theme, 12f, false, theme.fgMuted, String.join(" · ", meta)),
                SchedUiKit.llp(MP, WC, 0, theme.dp(2), 0, 0));
        row.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));

        if (openSess) {
            row.addView(
                    SchedUiKit.tv(c, theme, 12f, true, theme.accent, NativeTheme.t("打开")),
                    SchedUiKit.llp(WC, WC, theme.dp(6), 0, theme.dp(2), 0));
            ImageView ch = SchedUiKit.iv(c);
            ThemeIcons.applyTo(ch, "ic_chev_right", theme.fgMuted);
            row.addView(ch, new LinearLayout.LayoutParams(theme.dp(16), theme.dp(16)));
        } else if (hasMd) {
            ImageView ch = SchedUiKit.iv(c);
            ThemeIcons.applyTo(ch, exp ? "ic_chev_up" : "ic_chev_down", theme.fgMuted);
            row.addView(ch, SchedUiKit.llp(theme.dp(16), theme.dp(16), theme.dp(6), 0, 0, 0));
        }
        wrap.addView(row);

        if (exp) {
            LinearLayout mdBox = SchedUiKit.vBox(c);
            mdBox.setBackground(SchedUiKit.roundBg(theme, theme.tokens.bg2, 10f, 0, 0));
            mdBox.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
            NativeMarkdownListHelper.renderInto(c, theme, mdBox, r.full(), url -> {
                if (p.host != null) {
                    p.host.openBrowser(url);
                }
            });
            wrap.addView(mdBox, SchedUiKit.llp(MP, WC, theme.dp(32), theme.dp(8), 0, 0));
        }

        if (openSess || hasMd) {
            wrap.setClickable(true);
            wrap.setFocusable(true);
            wrap.setOnClickListener(v -> {
                if (openSess) {
                    if (p.host != null) {
                        p.host.openSession(r.sid(), "");
                    }
                } else {
                    String k = r.expandKey();
                    if (!p.expandedRuns.remove(k)) {
                        p.expandedRuns.add(k);
                    }
                    p.render();
                }
            });
        }
        return wrap;
    }

    static FormControlsKit.GoldenDialog buildBudgetDialog(
            Context c, NativeTheme theme, double cur, DoubleConsumer onSave) {
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(c, theme, NativeTheme.t("改上限"), 420);
        TextView desc = SchedUiKit.tv(
                c,
                theme,
                13f,
                false,
                theme.fgSub,
                NativeTheme.t("每日上限（美元，0 = 不设）。定时任务当天累计花费到这里就跳过其余任务。"));
        desc.setLineSpacing(theme.dpF(3f), 1f);
        dlg.body().addView(desc, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(10)));

        EditText et = SchedUiKit.makeEdit(c, theme, "0", false);
        et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        et.setText(cur == Math.floor(cur) ? String.valueOf((long) cur) : String.valueOf(cur));
        dlg.body().addView(et);
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("保存"), "primary", () -> {
            String raw = et.getText() == null ? "" : et.getText().toString().trim();
            double daily = Math.max(0.0, NativeSchedClient.parseDblOr(raw, 0.0));
            dlg.dismiss();
            onSave.accept(daily);
        });
        return dlg;
    }
}
