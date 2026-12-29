package ha.chi.neo.ui.settings;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 「排障」分类页的状态核对与修补区块（/api/reconcile 与 /api/reconcile/fix，修补中 1.5s 轮询）。 */
final class TroubleReconcileHelper {
    private static final int MP = TroubleSettingsHelper.MP;
    private static final int WC = TroubleSettingsHelper.WC;
    private static final int MAX_POLL_FAILS = TroubleSettingsHelper.MAX_POLL_FAILS;
    private static final int B_CHECK = TroubleSettingsHelper.B_CHECK;
    private static final int B_FIX = TroubleSettingsHelper.B_FIX;
    private static final long FIX_POLL_MS = 1500L, FIX_INIT_MS = 1000L, FIX_RETRY_MS = 2000L;

    private final TroubleSettingsHelper.SectionHost secHost;
    private final PageShellKit.CardList reconcileCard;
    private final FormControlsKit.SettingBlock reconcileBlock;
    private final TextView reconcileCheckBtn, reconcileFixAllBtn, reconcileSummaryTv;
    private final LinearLayout reconcileListBox;
    private final AtomicInteger fixPollGen = new AtomicInteger(0);
    private final AtomicInteger reconcileSeq = new AtomicInteger(0);
    private NativeTheme theme;
    private SettingsOpsModels.ReconcileStatus reconcileStatus;
    private SettingsOpsModels.ReconcileFixProgress fixProgress;
    private boolean reconcileAlwaysShow;
    private int fixPollFails;
    private final Runnable fixPollTask = this::pollReconcileFixTick;
    private final Runnable fixRefreshTask;

    TroubleReconcileHelper(Context ctx, NativeTheme theme, TroubleSettingsHelper.SectionHost secHost) {
        this.theme = theme;
        this.secHost = secHost;
        this.fixRefreshTask = () -> {
            int v = secHost.activeVisit();
            if (secHost.isPollLive(v)) {
                fixProgress = null;
                loadReconcile(v, false, true);
            }
        };

        reconcileCard = TroubleSettingsHelper.makeCard(ctx, theme);
        reconcileBlock = TroubleSettingsHelper.makeBlock(ctx, theme, true);
        reconcileCheckBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "ghost", true, this::onCheckReconcile);
        reconcileFixAllBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "primary", true, () -> confirmReconcileFix(true, null));
        reconcileFixAllBtn.setVisibility(View.GONE);
        reconcileBlock.addBodyView(TroubleSettingsHelper.btnBar(ctx, theme.dp(4), theme.dp(8), reconcileCheckBtn, reconcileFixAllBtn));
        reconcileSummaryTv = TroubleSettingsHelper.makeHiddenTv(ctx, theme, 12.5f, false, theme.fgMuted);
        TroubleSettingsHelper.addBody(theme, reconcileBlock, reconcileSummaryTv, MP, 8, 0);
        reconcileListBox = TroubleSettingsHelper.vBox(ctx);
        reconcileListBox.setVisibility(View.GONE);
        TroubleSettingsHelper.addBody(theme, reconcileBlock, reconcileListBox, MP, 6, 0);
    }

    void mountInto(LinearLayout root) {
        TroubleSettingsHelper.mountCard(theme, root, reconcileCard, reconcileBlock, 12);
    }

    void applyTheme(NativeTheme next) {
        theme = next;
        reconcileCard.applyTheme(next);
        reconcileBlock.applyTheme(next);
        TroubleSettingsHelper.styleBtns(next, "primary", reconcileFixAllBtn);
        TroubleSettingsHelper.styleBtns(next, "ghost", reconcileCheckBtn);
    }

    void refreshTexts() {
        TroubleSettingsHelper.setCopy(reconcileBlock.headerRow(), "核对记录", "组件、模块、包清单与磁盘是否一致");
        reconcileCheckBtn.setText(NativeTheme.t("核对记录"));
        reconcileFixAllBtn.setText(NativeTheme.t("全部修补"));
    }

    void stopPolling() {
        fixPollGen.incrementAndGet();
        secHost.mainHandler().removeCallbacks(fixPollTask);
        secHost.mainHandler().removeCallbacks(fixRefreshTask);
    }

    void loadReconcile(int visit, boolean run, boolean alwaysShow) {
        int mySeq = reconcileSeq.incrementAndGet();
        Consumer<SettingsOpsClient.ReconcileResult> onRes = res -> {
            if (mySeq != reconcileSeq.get() || !secHost.isPollLive(visit)) return;
            if (!res.ok() || res.status() == null) {
                if (run) secHost.toastIfVisible(visit, NativeTheme.t("核对失败"));
                return;
            }
            reconcileStatus = res.status();
            if (alwaysShow || run) reconcileAlwaysShow = true;
            if (!reconcileStatus.supported()) {
                fixProgress = null;
                if (run) secHost.toastIfVisible(visit, NativeTheme.t("这里没有工具包，不用核对"));
            }
            render();
            if (reconcileStatus.supported()) {
                secHost.runPolled(fixPollGen, fixPollTask, visit, () -> SettingsOpsClient.fetchReconcileFixStatus(secHost.appCtx()), (fr, myGen) -> {
                    if (mySeq != reconcileSeq.get() || !fr.ok() || fr.progress() == null) return;
                    SettingsOpsModels.ReconcileFixProgress p = fr.progress();
                    long fixTs = p.endMs() > 0L ? p.endMs() : p.atMs();
                    if (p.running()) {
                        fixPollFails = 0;
                        applyFixProgress(p, visit, myGen);
                    } else if (fixProgress != null) {
                        boolean keepHanded = !run && !secHost.isBusy(B_CHECK) && p.hasHanded()
                            && !(fixTs > 0L && reconcileStatus.atMs() >= fixTs);
                        SettingsOpsModels.ReconcileFixProgress next = keepHanded ? p : null;
                        if (next == null || !next.equals(fixProgress)) {
                            fixProgress = next;
                            render();
                        }
                    }
                });
            }
        };
        if (run) {
            if (secHost.runGuarded(B_CHECK, reconcileCheckBtn, secHost.actionIo(),
                    () -> SettingsOpsClient.fetchReconcile(secHost.appCtx(), true), onRes)) {
                secHost.toastIfVisible(visit, NativeTheme.t("正在核对…"));
            }
        } else {
            secHost.submit(secHost.io(), () -> {
                SettingsOpsClient.ReconcileResult r = SettingsOpsClient.fetchReconcile(secHost.appCtx(), false);
                if (!secHost.isDestroyed()) {
                    secHost.mainHandler().post(() -> { if (!secHost.isDestroyed()) onRes.accept(r); });
                }
            });
        }
    }

    private void onCheckReconcile() {
        if (secHost.isDestroyed() || secHost.isBusy(B_CHECK)) return;
        stopPolling();
        fixProgress = null;
        loadReconcile(secHost.activeVisit(), true, true);
    }

    private void confirmReconcileFix(boolean all, SettingsOpsModels.ReconcileFinding one) {
        if (secHost.isDestroyed() || secHost.isBusy(B_FIX)) return;
        List<SettingsOpsModels.ReconcileFinding> targets = all
            ? (reconcileStatus != null ? reconcileStatus.fixableFindings() : List.of())
            : (one != null ? List.of(one) : List.of());
        if (targets.isEmpty()) return;
        Set<String> lines = new LinkedHashSet<>();
        for (SettingsOpsModels.ReconcileFinding f : targets) {
            lines.add("· " + f.msg() + "\n   → " + TroubleBackupCard.fixWhatLabel(f.act()));
        }
        String body = NativeTheme.t(all ? "按下面的顺序修补，做完自动再核对一次：" : "修补这一项：")
            + "\n\n" + String.join("\n", lines)
            + "\n\n" + NativeTheme.t("重装要联网下载；你自己的文件、会话和设置不受影响。继续？");
        secHost.showConfirmDialog(
            NativeTheme.t(all ? "全部修补" : "修补"), body, UiCopy.cont(), "primary",
            () -> startReconcileFix(secHost.activeVisit(), all, all ? List.of() : List.of(one.key())));
    }

    private void startReconcileFix(int visit, boolean all, List<String> keys) {
        reconcileSeq.incrementAndGet();
        int myGen = fixPollGen.incrementAndGet();
        secHost.mainHandler().removeCallbacks(fixPollTask);
        secHost.mainHandler().removeCallbacks(fixRefreshTask);
        if (!secHost.runGuarded(B_FIX, reconcileFixAllBtn, secHost.io(),
                () -> SettingsOpsClient.startReconcileFix(secHost.appCtx(), all, keys), res -> {
                    if (!res.ok() || res.progress() == null) {
                        render();
                        secHost.toastIfVisible(visit, res.error().isEmpty() ? UiCopy.failed() : res.error());
                        return;
                    }
                    if (fixPollGen.get() != myGen || !secHost.isPollLive(visit)) return;
                    fixPollFails = 0;
                    fixProgress = res.progress();
                    render();
                    if (fixProgress.running()) {
                        secHost.mainHandler().postDelayed(fixPollTask, FIX_INIT_MS);
                    } else {
                        applyFixProgress(fixProgress, visit, myGen);
                    }
                })) {
            return;
        }
        render();
    }

    private void pollReconcileFixTick() {
        int visit = secHost.activeVisit();
        if (!secHost.isPollLive(visit)) return;
        secHost.runPolled(fixPollGen, fixPollTask, visit, () -> SettingsOpsClient.fetchReconcileFixStatus(secHost.appCtx()), (res, myGen) -> {
            if (!res.ok() || res.progress() == null) {
                if (++fixPollFails <= MAX_POLL_FAILS) secHost.mainHandler().postDelayed(fixPollTask, FIX_RETRY_MS);
                return;
            }
            fixPollFails = 0;
            applyFixProgress(res.progress(), visit, myGen);
        });
    }

    private void applyFixProgress(SettingsOpsModels.ReconcileFixProgress prog, int visit, int gen) {
        fixProgress = prog;
        render();
        secHost.mainHandler().removeCallbacks(fixPollTask);
        secHost.mainHandler().removeCallbacks(fixRefreshTask);
        if (prog.running()) {
            if (fixPollGen.get() == gen && secHost.isPollLive(visit)) {
                secHost.mainHandler().postDelayed(fixPollTask, FIX_POLL_MS);
            }
            return;
        }
        int failed = prog.failedCount();
        if (prog.hasHanded()) {
            secHost.toastIfVisible(visit, NativeTheme.t("交给应用的步骤还在进行，做完后再点「核对记录」"));
            return;
        }
        secHost.toastIfVisible(visit, failed > 0 ? NativeTheme.f("修补结束，有 {0} 步没成", failed) : NativeTheme.t("修补结束"));
        if (fixPollGen.get() == gen && secHost.isPollLive(visit)) {
            secHost.mainHandler().postDelayed(fixRefreshTask, failed > 0 ? 8000L : 3000L);
        }
    }

    void render() {
        reconcileListBox.removeAllViews();
        Context ctx = secHost.viewCtx();
        if (fixProgress != null && !fixProgress.steps().isEmpty()) {
            renderFixSteps(ctx);
            return;
        }
        if (reconcileStatus == null) {
            reconcileFixAllBtn.setVisibility(View.GONE);
            reconcileSummaryTv.setVisibility(View.GONE);
            reconcileListBox.setVisibility(View.GONE);
            return;
        }
        if (!reconcileStatus.supported()) {
            reconcileFixAllBtn.setVisibility(View.GONE);
            reconcileListBox.setVisibility(View.GONE);
            reconcileSummaryTv.setVisibility(reconcileAlwaysShow ? View.VISIBLE : View.GONE);
            reconcileSummaryTv.setText(NativeTheme.t("这里没有工具包，不用核对"));
            TroubleSettingsHelper.styleTv(reconcileSummaryTv, theme, 12.5f, false, theme.fgMuted);
            return;
        }
        int bad = reconcileStatus.badCount();
        reconcileFixAllBtn.setVisibility(reconcileStatus.fixableFindings().size() > 1 ? View.VISIBLE : View.GONE);
        reconcileFixAllBtn.setEnabled(!secHost.isBusy(B_FIX));
        reconcileSummaryTv.setVisibility(reconcileStatus.atMs() > 0L ? View.VISIBLE : View.GONE);
        if (reconcileStatus.atMs() > 0L) {
            String head = bad > 0 ? NativeTheme.f("记录和磁盘有 {0} 处对不上：", bad) : NativeTheme.t("记录和磁盘一致");
            reconcileSummaryTv.setText(head + " · " + TroubleSettingsHelper.formatTime(reconcileStatus.atMs()));
            TroubleSettingsHelper.styleTv(reconcileSummaryTv, theme, 12.5f, false, bad > 0 ? theme.warnColor : theme.fgMuted);
        }
        if ((!reconcileAlwaysShow && bad == 0) || reconcileStatus.findings().isEmpty()) {
            reconcileListBox.setVisibility(View.GONE);
            return;
        }
        reconcileListBox.setVisibility(View.VISIBLE);
        for (SettingsOpsModels.ReconcileFinding f : reconcileStatus.findings()) {
            LinearLayout card = TroubleSettingsHelper.makeItemBox(ctx, theme, f.isBad());
            TextView fb = f.isFixable()
                ? TroubleSettingsHelper.makeBtn(ctx, theme, NativeTheme.t("修补"), "ghost", true, () -> confirmReconcileFix(false, f))
                : null;
            if (fb != null) fb.setEnabled(!secHost.isBusy(B_FIX));
            TroubleSettingsHelper.addTitleRow(ctx, theme, card, f.msg(), f.isBad(), fb);
            if (!f.fix().isEmpty()) {
                TroubleSettingsHelper.addText(ctx, theme, card, NativeTheme.t("怎么办：") + f.fix(), 12f, false, theme.fgMuted, false, 4, 0);
            }
            if (!f.samples().isEmpty()) {
                String joined = String.join("\n", f.samples().subList(0, Math.min(5, f.samples().size())));
                TroubleSettingsHelper.addText(ctx, theme, card, joined, 11.5f, false, theme.fgSub, true, 4, 0);
            }
            reconcileListBox.addView(card, TroubleSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(8)));
        }
    }

    private void renderFixSteps(Context ctx) {
        reconcileFixAllBtn.setVisibility(View.GONE);
        reconcileSummaryTv.setVisibility(View.VISIBLE);
        reconcileListBox.setVisibility(View.VISIBLE);
        String summaryKey = fixProgress.running()
            ? "正在修补，关掉这一页也不影响，做完会自动再核对："
            : (fixProgress.hasHanded() ? "还有步骤在应用里进行：" : "修补结束：");
        reconcileSummaryTv.setText(NativeTheme.t(summaryKey));
        TroubleSettingsHelper.styleTv(reconcileSummaryTv, theme, 12.5f, false, theme.fgMuted);
        for (SettingsOpsModels.ReconcileFixStep s : fixProgress.steps()) {
            LinearLayout card = TroubleSettingsHelper.makeItemBox(ctx, theme, "fail".equals(s.state()));
            PageShellKit.StatusPill pill = new PageShellKit.StatusPill(
                ctx, theme,
                TroubleBackupCard.STEP_KIND.getOrDefault(s.state(), "neutral"),
                TroubleSettingsHelper.tMap(TroubleBackupCard.STEP_LABEL, s.state(), s.state()),
                true);
            TroubleSettingsHelper.addTitleRow(ctx, theme, card, s.msg(), true, pill);
            String sub = TroubleBackupCard.fixWhatLabel(s.act()) + (s.note().isEmpty() ? "" : " · " + s.note());
            if (!sub.isEmpty()) {
                TroubleSettingsHelper.addText(ctx, theme, card, sub, 12f, false, theme.fgMuted, false, 4, 0);
            }
            reconcileListBox.addView(card, TroubleSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(8)));
        }
        if (fixProgress.hasHanded()) {
            TroubleSettingsHelper.addText(ctx, theme, reconcileListBox,
                NativeTheme.t("交给应用的那几步在「设置 → 更新」里看进度，做完后再点「核对记录」。"),
                12.5f, false, theme.fgMuted, false, 4, 4);
        }
    }
}
