package ha.chi.neo.ui.pages;

import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.widget.LinearLayout;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SchedRunPolicy;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.List;

/** 定时任务表单「更多设置」折叠区构建器（型号 / 条件 / 并发 / 限制 / 跑完 / 有效期）。 */
final class SchedTaskMoreSection {
    private static final int MP = SchedUiKit.MP;
    private static final int WC = SchedUiKit.WC;

    private SchedTaskMoreSection() {}

    static void buildMoreSection(SchedTaskDialog d, LinearLayout moreBody, SchedModels.TaskDraft d0) {
        Context ctx = d.ctx;
        NativeTheme theme = d.theme;

        SchedTaskDialogUi.lbl(ctx, theme, moreBody, "型号", false);
        PageShellKit.CardList modelCard = new PageShellKit.CardList(ctx, theme);
        d.provBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                d.provLbl(d.providerId),
                v -> d.showPick(
                        v,
                        SchedRunPolicy.providerOptions(
                                d.allProviders, d.providerId, NativeSchedClient.isEnLang(), NativeTheme::t),
                        d.providerId,
                        d::onProviderSelected));
        d.provRow = SchedTaskDialogUi.compactRow(ctx, theme, "接口", null, d.provBtn);
        d.provRow.setVisibility(d.providerId.isEmpty() ? View.GONE : View.VISIBLE);
        modelCard.addRow(d.provRow);

        d.modelBtn = SchedUiKit.makePickerBtn(ctx, theme, d.modelLbl(d.modelId), v -> {
            if (!d.form.isModelsLoading()) {
                d.showPick(
                        v,
                        SchedRunPolicy.modelOptions(d.curModels, d.modelId, NativeTheme::t),
                        d.modelId,
                        id -> {
                            d.modelId = id;
                            d.modelBtn.setText(d.modelLbl(id));
                        });
            }
        });
        modelCard.addRow(SchedTaskDialogUi.compactRow(ctx, theme, "型号", null, d.modelBtn));

        String effortLabel = d.effortVal.isEmpty() ? NativeTheme.t("跟随项目 / 全局") : d.effortVal;
        d.effortBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                effortLabel,
                v -> d.showPick(
                        v,
                        SchedRunPolicy.effortOptions(d.effortLevels, d.effortVal, NativeTheme::t),
                        d.effortVal,
                        id -> {
                            d.effortVal = id;
                            d.effortBtn.setText(id.isEmpty() ? NativeTheme.t("跟随项目 / 全局") : id);
                        }));
        String effortTitle = NativeTheme.isCodex() ? "推理力度" : "思考强度";
        modelCard.addRow(SchedTaskDialogUi.compactRow(ctx, theme, effortTitle, null, d.effortBtn));
        moreBody.addView(modelCard);

        SchedTaskDialogUi.lbl(ctx, theme, moreBody, "条件（不满足就跳过这次，记一笔）", true);
        PageShellKit.CardList condCard = new PageShellKit.CardList(ctx, theme);
        d.wifiSw = SchedTaskDialogUi.makeSw(ctx, theme, d0.cond().wifi());
        d.chgSw = SchedTaskDialogUi.makeSw(ctx, theme, d0.cond().charging());
        String batText = d.condBattery == 0 ? NativeTheme.t("不管") : (d.condBattery + "%");
        d.batBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                batText,
                v -> d.showPick(v, NativeSchedClient.batOpts(), String.valueOf(d.condBattery), s -> {
                    d.condBattery = NativeSchedClient.parseIntOr(s, 0);
                    d.batBtn.setText(d.condBattery == 0 ? NativeTheme.t("不管") : (d.condBattery + "%"));
                }));
        condCard.addRow(new FormControlsKit.SettingRow(ctx, theme, NativeTheme.t("只在 Wi-Fi 下"), null, d.wifiSw));
        condCard.addRow(new FormControlsKit.SettingRow(ctx, theme, NativeTheme.t("只在充电时"), null, d.chgSw));
        condCard.addRow(SchedTaskDialogUi.compactRow(ctx, theme, "电量低于多少就跳过", null, d.batBtn));
        moreBody.addView(condCard);

        SchedTaskDialogUi.lbl(ctx, theme, moreBody, "到点时有别的对话在跑", true);
        moreBody.addView(SchedTaskDialogUi.makeSeg(
                ctx,
                theme,
                new String[]{"queue", "skip", "run"},
                new String[]{"排队等它跑完", "跳过这次", "照跑"},
                d.busyMode,
                v -> d.busyMode = v));
        SchedTaskDialogUi.hint(ctx, theme, moreBody, "「照跑」占一个并行名额（设置 → 后台与并行）；排队最多等 30 分钟，等不到算跳过。");

        SchedTaskDialogUi.lbl(ctx, theme, moreBody, "限制", true);
        PageShellKit.CardList limCard = new PageShellKit.CardList(ctx, theme);
        d.costBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                NativeSchedClient.costOptLbl(d.limitCost, d.fxRate),
                v -> d.showPick(
                        v,
                        NativeSchedClient.costOpts(d.limitCost, d.fxRate),
                        String.valueOf(d.limitCost),
                        s -> {
                            d.limitCost = NativeSchedClient.parseDblOr(s, 0.0);
                            d.costBtn.setText(NativeSchedClient.costOptLbl(d.limitCost, d.fxRate));
                        }));
        LinearLayout costBox = SchedUiKit.vBox(ctx);
        costBox.addView(SchedTaskDialogUi.compactRow(ctx, theme, "单次花费上限", "超了就停，记成失败；只对官方接口生效", d.costBtn));
        d.costNoteTv = SchedUiKit.tv(
                ctx, theme, 12f, false, theme.fgMuted, NativeTheme.t("当前使用第三方调用：不计入费用上限，仅受单次时长上限约束。"));
        d.costNoteTv.setVisibility(View.GONE);
        d.subNoteTv = SchedUiKit.tv(
                ctx, theme, 12f, false, theme.warnColor, NativeTheme.t("当前为个人订阅登录：高频定时运行易触发上游风控，建议改用 API Key。"));
        d.subNoteTv.setVisibility(View.GONE);
        costBox.addView(d.costNoteTv, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(6)));
        costBox.addView(d.subNoteTv, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(6)));
        limCard.addRow(costBox);

        d.minBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                NativeSchedClient.minLbl(d.limitMin),
                v -> d.showPick(v, NativeSchedClient.minOpts(d.limitMin), String.valueOf(d.limitMin), s -> {
                    d.limitMin = NativeSchedClient.parseIntOr(s, 15);
                    d.minBtn.setText(NativeSchedClient.minLbl(d.limitMin));
                }));
        limCard.addRow(SchedTaskDialogUi.compactRow(ctx, theme, "单次时长上限", null, d.minBtn));

        d.retryBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                NativeSchedClient.retryLbl(d.retryCount),
                v -> d.showPick(v, NativeSchedClient.retryOpts(d.retryCount), String.valueOf(d.retryCount), s -> {
                    d.retryCount = NativeSchedClient.parseIntOr(s, 0);
                    d.retryBtn.setText(NativeSchedClient.retryLbl(d.retryCount));
                }));
        limCard.addRow(SchedTaskDialogUi.compactRow(ctx, theme, "失败了", "网络断、接口报错、超上限", d.retryBtn));

        d.missedBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                NativeSchedClient.missedLbl(d.missedMode),
                v -> d.showPick(
                        v,
                        List.of(
                                new String[]{"ask", NativeSchedClient.missedLbl("ask")},
                                new String[]{"run", NativeSchedClient.missedLbl("run")},
                                new String[]{"skip", NativeSchedClient.missedLbl("skip")}),
                        d.missedMode,
                        s -> {
                            d.missedMode = s;
                            d.missedBtn.setText(NativeSchedClient.missedLbl(s));
                        }));
        limCard.addRow(SchedTaskDialogUi.compactRow(ctx, theme, "错过了", "关机、被系统冻结、没网", d.missedBtn));
        moreBody.addView(limCard);

        SchedTaskDialogUi.lbl(ctx, theme, moreBody, "跑完", true);
        PageShellKit.CardList doneCard = new PageShellKit.CardList(ctx, theme);
        d.notifyBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                NativeSchedClient.notifyLbl(d.notifyMode),
                v -> d.showPick(
                        v,
                        List.of(
                                new String[]{"all", NativeSchedClient.notifyLbl("all")},
                                new String[]{"fail", NativeSchedClient.notifyLbl("fail")},
                                new String[]{"found", NativeSchedClient.notifyLbl("found")},
                                new String[]{"none", NativeSchedClient.notifyLbl("none")}),
                        d.notifyMode,
                        s -> {
                            d.notifyMode = s;
                            d.notifyBtn.setText(NativeSchedClient.notifyLbl(s));
                            d.quietRow.setVisibility("found".equals(s) ? View.VISIBLE : View.GONE);
                        }));
        doneCard.addRow(SchedTaskDialogUi.compactRow(ctx, theme, "通知", null, d.notifyBtn));

        d.quietRow = SchedUiKit.vBox(ctx);
        d.quietRow.setPadding(0, theme.dp(10), 0, theme.dp(10));
        d.quietRow.addView(SchedUiKit.tv(ctx, theme, 14f, true, theme.fg, NativeTheme.t("没发现时它回的那句话")));
        d.quietRow.addView(
                SchedUiKit.tv(ctx, theme, 12f, false, theme.fgMuted, NativeTheme.t("回复正好是这句就不通知")),
                SchedUiKit.llp(MP, WC, 0, theme.dp(2), 0, theme.dp(6)));
        d.quietEt = SchedTaskDialogUi.edit(ctx, theme, d0.quiet(), NativeTheme.t("全绿"), false, true);
        d.quietRow.addView(d.quietEt);
        d.quietRow.setVisibility("found".equals(d.notifyMode) ? View.VISIBLE : View.GONE);
        doneCard.addRow(d.quietRow);

        d.saveSw = SchedTaskDialogUi.makeSw(ctx, theme, d0.saveSession());
        d.carrySw = SchedTaskDialogUi.makeSw(ctx, theme, d0.carryLast());
        doneCard.addRow(new FormControlsKit.SettingRow(
                ctx, theme, NativeTheme.t("结果存成对话"), NativeTheme.t("列表里带时钟标记；关掉就只记在运行记录里"), d.saveSw));
        doneCard.addRow(new FormControlsKit.SettingRow(
                ctx, theme, NativeTheme.t("把上一次的结果带上"), NativeTheme.t("让它知道上次说了什么（只对「每次新开」有用）"), d.carrySw));
        moreBody.addView(doneCard);

        SchedTaskDialogUi.lbl(ctx, theme, moreBody, "有效期", true);
        d.untilDateBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                d.untilDate.isEmpty() ? "—" : d.untilDate,
                v -> d.openDatePicker(d.untilDate, day -> {
                    d.untilDate = day;
                    d.untilDateBtn.setText(day);
                }));
        String initCnt = String.valueOf(d0.until().count() > 0 ? d0.until().count() : 10);
        d.untilCountEt = SchedTaskDialogUi.edit(ctx, theme, initCnt, "10", false, true);
        d.untilCountEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        moreBody.addView(SchedTaskDialogUi.makeSeg(
                ctx,
                theme,
                new String[]{"ever", "date", "count"},
                new String[]{"一直有效", "到某天为止", "跑满几次就关"},
                d.untilKind,
                k -> {
                    d.untilKind = k;
                    if ("date".equals(k) && d.untilDate.isEmpty()) {
                        d.untilDate = NativeSchedClient.tomorrowYmd();
                        d.untilDateBtn.setText(d.untilDate);
                    }
                    d.syncUntil();
                }));

        LinearLayout uRow = SchedUiKit.hBox(ctx);
        uRow.addView(d.untilDateBtn);
        uRow.addView(d.untilCountEt, new LinearLayout.LayoutParams(theme.dp(110), WC));
        moreBody.addView(uRow, SchedUiKit.llp(MP, WC, 0, theme.dp(8), 0, 0));
        d.syncUntil();
    }
}
