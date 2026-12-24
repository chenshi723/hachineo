package ha.chi.neo.ui.pages;

import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SchedRunPolicy;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

/** 定时任务表单主字段与频率子区构建器（供 SchedTaskDialog 调用）。 */
final class SchedTaskDialogSections {
    private static final int MP = SchedUiKit.MP;
    private static final int WC = SchedUiKit.WC;

    private SchedTaskDialogSections() {}

    static String promptFieldLabel(boolean codex) {
        return codex ? NativeTheme.t("要 Codex 做什么") : NativeTheme.t("要 Antigravity 做什么");
    }

    static void buildMainFields(SchedTaskDialog d, LinearLayout body, SchedModels.TaskDraft d0) {
        Context ctx = d.ctx;
        NativeTheme theme = d.theme;

        SchedTaskDialogUi.lbl(ctx, theme, body, "名称", false);
        d.nameEt = SchedTaskDialogUi.edit(ctx, theme, d0.name(), NativeTheme.t("比如：每天早上看 CI"), false, true);
        body.addView(d.nameEt);

        String promptLabel = promptFieldLabel(NativeTheme.isCodex());
        body.addView(
                SchedUiKit.tv(ctx, theme, 12.5f, true, theme.fgSub, promptLabel),
                SchedUiKit.llp(MP, WC, 0, theme.dp(10), 0, theme.dp(4)));
        d.promptEt = SchedTaskDialogUi.edit(
                ctx, theme, d0.prompt(), NativeTheme.t("写清楚做什么、做完怎么交代。没人在旁边：它不能问你问题。"), false, false);
        d.promptEt.setMinLines(3);
        d.promptEt.setGravity(Gravity.TOP | Gravity.START);
        body.addView(d.promptEt);
        SchedTaskDialogUi.hint(
                ctx, theme, body, "想「没事就别吵我」：让它没发现时只回一句固定的话（比如「全绿」），下面的通知选「只在有发现时」。");

        SchedTaskDialogUi.lbl(ctx, theme, body, "在哪跑", true);
        d.projBtn = SchedUiKit.makePickerBtn(
                ctx,
                theme,
                d.projLbl(d.projectId),
                v -> d.showPick(
                        v,
                        SchedRunPolicy.projectOptions(
                                d.projects, d.preservedDeletedProjectId, NativeTheme::t, NativeTheme::f),
                        d.projectId,
                        d::onProjectSelected));
        body.addView(d.projBtn, new LinearLayout.LayoutParams(MP, WC));

        SchedTaskDialogUi.lbl(ctx, theme, body, "什么时候", true);
        body.addView(
                SchedTaskDialogUi.makeSeg(
                        ctx,
                        theme,
                        new String[]{"daily", "weekly", "monthly", "every", "once", "cron"},
                        new String[]{"每天", "每周", "每月", "每隔几小时", "仅一次", "自定义"},
                        d.freqKind,
                        k -> {
                            d.freqKind = k;
                            renderFreqSub(d);
                            d.schedulePreview();
                        }),
                SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(8)));

        d.freqBox = SchedUiKit.vBox(ctx);
        body.addView(d.freqBox);
        d.nextTv = SchedUiKit.tv(ctx, theme, 12f, false, theme.fgMuted, "");
        body.addView(d.nextTv, SchedUiKit.llp(MP, WC, 0, theme.dp(6), 0, 0));

        SchedTaskDialogUi.lbl(ctx, theme, body, "会话", true);
        body.addView(SchedTaskDialogUi.radioGroup(
                ctx,
                theme,
                new String[][]{
                        {"new", NativeTheme.t("每次新开一个对话"), NativeTheme.t("互不干扰；结果一次一个，好翻")},
                        {"same", NativeTheme.t("接着同一个对话"), NativeTheme.t("带着上次的上下文（适合「和上次比有什么变化」）；越跑越长，会自动压缩")}
                },
                d.sessionMode,
                v -> d.sessionMode = v));

        SchedTaskDialogUi.lbl(ctx, theme, body, "权限", true);
        d.toolsEt = SchedTaskDialogUi.edit(ctx, theme, d0.tools(), "Bash(git *),WebFetch,Read", true, true);
        d.toolsEt.setVisibility("custom".equals(d.permMode) ? View.VISIBLE : View.GONE);
        body.addView(SchedTaskDialogUi.radioGroup(
                ctx,
                theme,
                new String[][]{
                        {"ro", NativeTheme.t("只读"), NativeTheme.t("能看文件、跑查询类命令，不改任何东西（先这样试几天）")},
                        {"proj", NativeTheme.t("可以改项目目录里的文件"), NativeTheme.t("目录外的写入、安装软件、删除等一律当作拒绝")},
                        {"custom", NativeTheme.t("自己挑允许的工具"), NativeTheme.t("比如只允许 Bash(git *) 和 WebFetch；其余一律拒绝")}
                },
                d.permMode,
                v -> {
                    d.permMode = v;
                    d.toolsEt.setVisibility("custom".equals(v) ? View.VISIBLE : View.GONE);
                }));
        body.addView(d.toolsEt, SchedUiKit.llp(MP, WC, 0, theme.dp(6), 0, 0));

        LinearLayout moreHead = SchedUiKit.hBox(ctx);
        moreHead.setClickable(true);
        moreHead.setFocusable(true);
        moreHead.setPadding(0, theme.dp(10), 0, theme.dp(6));
        ImageView moreChev = SchedUiKit.iv(ctx);
        ThemeIcons.applyTo(moreChev, "ic_chev_right", theme.fgSub);
        moreHead.addView(moreChev, SchedUiKit.llp(theme.dp(16), theme.dp(16), 0, 0, theme.dp(6), 0));
        moreHead.addView(SchedUiKit.tv(ctx, theme, 13.5f, true, theme.fgSub, NativeTheme.t("更多设置")));

        d.moreBody = SchedUiKit.vBox(ctx);
        d.moreBody.setVisibility(View.GONE);
        moreHead.setOnClickListener(v -> {
            d.moreExpanded = !d.moreExpanded;
            d.moreBody.setVisibility(d.moreExpanded ? View.VISIBLE : View.GONE);
            ThemeIcons.applyTo(moreChev, d.moreExpanded ? "ic_chev_down" : "ic_chev_right", theme.fgSub);
        });
        body.addView(moreHead, SchedUiKit.llp(MP, WC, 0, theme.dp(6), 0, 0));
        body.addView(d.moreBody);
    }

    static void renderFreqSub(SchedTaskDialog d) {
        Context ctx = d.ctx;
        NativeTheme theme = d.theme;
        d.freqBox.removeAllViews();
        switch (d.freqKind) {
            case "daily" -> SchedTaskDialogUi.addInlineTemplate(
                    ctx,
                    theme,
                    d.freqBox,
                    "每天的 {0}",
                    d.makeTimeBtn(d.freqTime, t -> {
                        d.freqTime = t;
                        d.schedulePreview();
                    }));
            case "weekly" -> {
                LinearLayout row = SchedUiKit.hBox(ctx);
                for (int dayNum = 1; dayNum <= 7; dayNum++) {
                    final int day = dayNum;
                    TextView b = SchedUiKit.tv(ctx, theme, 12.5f, false, theme.fg, NativeSchedClient.dayShort(dayNum));
                    b.setGravity(Gravity.CENTER);
                    b.setClickable(true);
                    b.setFocusable(true);
                    SchedTaskDialogUi.styleDayBtn(theme, b, d.freqDays.contains(dayNum));
                    b.setOnClickListener(v -> {
                        if (!d.freqDays.remove(day)) {
                            d.freqDays.add(day);
                        }
                        SchedTaskDialogUi.styleDayBtn(theme, b, d.freqDays.contains(day));
                        d.schedulePreview();
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, theme.dp(34), 1f);
                    if (dayNum > 1) {
                        lp.setMarginStart(theme.dp(4));
                    }
                    row.addView(b, lp);
                }
                d.freqBox.addView(row, SchedUiKit.llp(MP, WC, 0, 0, 0, theme.dp(8)));
                SchedTaskDialogUi.addInlineTemplate(
                        ctx,
                        theme,
                        d.freqBox,
                        "这几天的 {0}",
                        d.makeTimeBtn(d.freqTime, t -> {
                            d.freqTime = t;
                            d.schedulePreview();
                        }));
            }
            case "monthly" -> SchedTaskDialogUi.addInlineTemplate(
                    ctx,
                    theme,
                    d.freqBox,
                    "每月 {0} 的 {1}",
                    SchedUiKit.makePickerBtn(
                            ctx,
                            theme,
                            NativeSchedClient.monthDayLbl(d.freqDay),
                            v -> d.showPick(v, NativeSchedClient.monthDayOpts(d.freqDay), d.freqDay, day -> {
                                d.freqDay = day;
                                renderFreqSub(d);
                                d.schedulePreview();
                            })),
                    d.makeTimeBtn(d.freqTime, t -> {
                        d.freqTime = t;
                        d.schedulePreview();
                    }));
            case "every" -> SchedTaskDialogUi.addInlineTemplate(
                    ctx,
                    theme,
                    d.freqBox,
                    "每隔 {0} 小时，只在 {1} 到 {2} 之间",
                    SchedUiKit.makePickerBtn(
                            ctx,
                            theme,
                            String.valueOf(d.freqHours),
                            v -> d.showPick(
                                    v,
                                    NativeSchedClient.hourOpts(d.freqHours),
                                    String.valueOf(d.freqHours),
                                    h -> {
                                        d.freqHours = NativeSchedClient.parseIntOr(h, 2);
                                        renderFreqSub(d);
                                        d.schedulePreview();
                                    })),
                    d.makeTimeBtn(d.freqFrom.isEmpty() ? "08:00" : d.freqFrom, t -> {
                        d.freqFrom = t;
                        d.schedulePreview();
                    }),
                    d.makeTimeBtn(d.freqTo.isEmpty() ? "23:00" : d.freqTo, t -> {
                        d.freqTo = t;
                        d.schedulePreview();
                    }));
            case "once" -> {
                LinearLayout row = SchedUiKit.hBox(ctx);
                String initDate = d.freqDate.isEmpty() ? NativeSchedClient.tomorrowYmd() : d.freqDate;
                TextView dt = SchedUiKit.makePickerBtn(ctx, theme, initDate, null);
                dt.setOnClickListener(v -> d.openDatePicker(d.freqDate, day -> {
                    d.freqDate = day;
                    dt.setText(day);
                    d.schedulePreview();
                }));
                row.addView(dt, SchedUiKit.llp(WC, WC, 0, 0, theme.dp(8), 0));
                row.addView(d.makeTimeBtn(d.freqTime, t -> {
                    d.freqTime = t;
                    d.schedulePreview();
                }));
                d.freqBox.addView(row);
                SchedTaskDialogUi.hint(ctx, theme, d.freqBox, "跑完自动关掉。");
            }
            case "cron" -> {
                EditText et = SchedTaskDialogUi.edit(ctx, theme, d.freqCron, "30 8 * * 1-5", true, true);
                et.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}

                    @Override
                    public void afterTextChanged(Editable s) {
                        d.freqCron = s == null ? "" : s.toString();
                        d.schedulePreview();
                    }
                });
                d.freqBox.addView(et);
                SchedTaskDialogUi.hint(ctx, theme, d.freqBox, "标准五段式 cron：分 时 日 月 周。");
            }
            default -> {}
        }
    }
}
