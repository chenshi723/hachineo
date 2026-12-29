package ha.chi.neo.ui.settings;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 「排障」分类页的本机自检区块（/api/env-facts，运行中 5s 轮询）。 */
final class TroubleEnvHelper {
    private static final int MP = TroubleSettingsHelper.MP;
    private static final int WC = TroubleSettingsHelper.WC;
    private static final int MAX_POLL_FAILS = TroubleSettingsHelper.MAX_POLL_FAILS;
    private static final int B_ENV = TroubleSettingsHelper.B_ENV;
    private static final long ENV_POLL_MS = 5000L;

    private final TroubleSettingsHelper.SectionHost secHost;
    private final PageShellKit.CardList envCard;
    private final FormControlsKit.SettingBlock envBlock;
    private final TextView envRerunBtn, envSummaryTv, envErrTv, envFailToggleTv;
    private final PageShellKit.StatusPill envRunningPill;
    private final LinearLayout envFailListBox;
    private final AtomicInteger envPollGen = new AtomicInteger(0);
    private NativeTheme theme;
    private SettingsOpsModels.EnvFacts envFacts;
    private boolean envRunning, envFailExpanded;
    private int envPollFails;
    private final Runnable envPollTask;

    TroubleEnvHelper(Context ctx, NativeTheme theme, TroubleSettingsHelper.SectionHost secHost) {
        this.theme = theme;
        this.secHost = secHost;
        this.envPollTask = () -> {
            int v = secHost.activeVisit();
            if (secHost.isPollLive(v)) load(v);
        };

        envCard = TroubleSettingsHelper.makeCard(ctx, theme);
        envBlock = TroubleSettingsHelper.makeBlock(ctx, theme, true);
        envRerunBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "ghost", true, this::onRerun);
        envBlock.headerRow().setControl(envRerunBtn);
        envBlock.headerRow().setCompactControl(false);
        envRunningPill = new PageShellKit.StatusPill(ctx, theme, "warn", "", true);
        envRunningPill.setVisibility(View.GONE);
        TroubleSettingsHelper.addBody(theme, envBlock, envRunningPill, WC, 4, 4);
        envSummaryTv = TroubleSettingsHelper.makeTv(ctx, theme, 13f, false, theme.fgMuted);
        envSummaryTv.setLineSpacing(theme.dpF(2f), 1f);
        TroubleSettingsHelper.addBody(theme, envBlock, envSummaryTv, MP, 2, 0);
        envErrTv = TroubleSettingsHelper.makeHiddenTv(ctx, theme, 12.5f, false, theme.warnColor);
        TroubleSettingsHelper.addBody(theme, envBlock, envErrTv, MP, 4, 0);
        envFailToggleTv = TroubleSettingsHelper.makeHiddenTv(ctx, theme, 12.5f, true, theme.fgSub);
        envFailToggleTv.setClickable(true);
        envFailToggleTv.setFocusable(true);
        envFailToggleTv.setPadding(0, theme.dp(6), 0, theme.dp(4));
        envFailToggleTv.setOnClickListener(v -> {
            envFailExpanded = !envFailExpanded;
            render();
        });
        envBlock.addBodyView(envFailToggleTv);
        envFailListBox = TroubleSettingsHelper.vBox(ctx);
        envFailListBox.setVisibility(View.GONE);
        envBlock.addBodyView(envFailListBox);
    }

    void mountInto(LinearLayout root) {
        TroubleSettingsHelper.mountCard(theme, root, envCard, envBlock, 12);
    }

    void applyTheme(NativeTheme next) {
        theme = next;
        envCard.applyTheme(next);
        envBlock.applyTheme(next);
        envRunningPill.applyTheme(next);
        TroubleSettingsHelper.styleBtns(next, "ghost", envRerunBtn);
        TroubleSettingsHelper.styleTv(envErrTv, next, 12.5f, false, next.warnColor);
        TroubleSettingsHelper.styleTv(envFailToggleTv, next, 12.5f, true, next.fgSub);
    }

    void refreshTexts() {
        envBlock.headerRow().setTitle(NativeTheme.t("本机自检"));
        envBlock.headerRow().setDescription(NativeTheme.isCodex()
            ? NativeTheme.t("检测编译器、Python、Node、git 等可用状态并同步给 Codex（更新后自动重测）。")
            : NativeTheme.t("检测编译器、Python、Node、git 等可用状态并同步给 Antigravity（更新后自动重测）。"));
        envRerunBtn.setText(NativeTheme.t("重新自检"));
        envRunningPill.setStatus("warn", NativeTheme.t("自检进行中"));
    }

    void stopPolling() {
        envPollGen.incrementAndGet();
        secHost.mainHandler().removeCallbacks(envPollTask);
    }

    void load(int visit) {
        secHost.runPolled(envPollGen, envPollTask, visit, () -> SettingsOpsClient.fetchEnvFacts(secHost.appCtx()), (res, myGen) -> {
            if (res.ok() && res.facts() != null) {
                apply(res.facts(), visit, myGen);
                return;
            }
            if (envRunning) {
                if (++envPollFails <= MAX_POLL_FAILS) {
                    secHost.mainHandler().postDelayed(envPollTask, ENV_POLL_MS);
                } else {
                    envRunning = false;
                    render();
                }
            }
        });
    }

    private void onRerun() {
        if (secHost.isDestroyed() || secHost.isBusy(B_ENV) || envRunning) return;
        int visit = secHost.activeVisit();
        int myGen = envPollGen.incrementAndGet();
        secHost.mainHandler().removeCallbacks(envPollTask);
        if (secHost.runGuarded(B_ENV, envRerunBtn, secHost.io(), () -> SettingsOpsClient.rerunEnvFacts(secHost.appCtx()), res -> {
            boolean own = envPollGen.get() == myGen || !secHost.isPollLive(visit);
            if (res.ok() && res.facts() != null) {
                if (envPollGen.get() == myGen && secHost.isPollLive(visit)) {
                    apply(res.facts(), visit, myGen);
                } else if (own) {
                    envFacts = res.facts();
                    envRunning = res.facts().running();
                    render();
                }
            } else {
                if (own) {
                    envRunning = false;
                    render();
                }
                secHost.toastIfVisible(visit, res.error().isEmpty() ? UiCopy.opFailed() : res.error());
            }
        })) {
            envRunning = true;
            render();
        }
    }

    private void apply(SettingsOpsModels.EnvFacts facts, int visit, int gen) {
        envFacts = facts;
        envRunning = facts.running();
        envPollFails = 0;
        render();
        secHost.mainHandler().removeCallbacks(envPollTask);
        if (envRunning && envPollGen.get() == gen && secHost.isPollLive(visit)) {
            secHost.mainHandler().postDelayed(envPollTask, ENV_POLL_MS);
        }
    }

    void render() {
        if (envFacts == null) {
            envCard.setVisibility(View.VISIBLE);
            envRunningPill.setVisibility(View.GONE);
            envErrTv.setVisibility(View.GONE);
            envFailToggleTv.setVisibility(View.GONE);
            envFailListBox.setVisibility(View.GONE);
            envSummaryTv.setText(UiCopy.reading());
            TroubleSettingsHelper.styleTv(envSummaryTv, theme, 13f, false, theme.fgMuted);
            envRerunBtn.setEnabled(!secHost.isBusy(B_ENV) && !envRunning);
            return;
        }
        envCard.setVisibility(envFacts.supported() ? View.VISIBLE : View.GONE);
        if (!envFacts.supported()) return;
        envRerunBtn.setEnabled(!secHost.isBusy(B_ENV) && !envRunning);
        envRunningPill.setVisibility(envRunning ? View.VISIBLE : View.GONE);
        envRunningPill.setStatus("warn", NativeTheme.t("自检进行中"));
        envSummaryTv.setText(TroubleSettingsHelper.formatEnvSummary(envFacts, envRunning));
        TroubleSettingsHelper.styleTv(envSummaryTv, theme, 13f, false, envFacts.hasResult() || envRunning ? theme.fgSub : theme.fgMuted);
        boolean showErr = !envFacts.error().isEmpty() && !envRunning;
        envErrTv.setVisibility(showErr ? View.VISIBLE : View.GONE);
        if (showErr) envErrTv.setText(TroubleSettingsHelper.formatEnvError(envFacts.error()));
        List<String> fails = envFacts.failItems();
        envFailToggleTv.setVisibility(fails.isEmpty() ? View.GONE : View.VISIBLE);
        envFailListBox.removeAllViews();
        envFailListBox.setVisibility(!fails.isEmpty() && envFailExpanded ? View.VISIBLE : View.GONE);
        if (!fails.isEmpty()) {
            envFailToggleTv.setText(SkinRules.toggleTriGlyph(envFailExpanded) + " " + NativeTheme.t("失败项") + " (" + fails.size() + ")");
            if (envFailExpanded) {
                for (String item : fails) {
                    TroubleSettingsHelper.addText(secHost.viewCtx(), theme, envFailListBox, "· " + item, 12f, false, theme.fgSub, true, 2, 2);
                }
            }
        }
    }
}
