package ha.chi.neo.ui.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 原生设置「排障」分类页（catId = "trouble"）：诊断包、GitHub 反馈、恢复初始设置、本机自检、核对记录与修补、修复账本、运行状态与 cli doctor。 */
public final class TroubleSettingsPane extends FrameLayout implements SettingsCatPane {
    private static final String CAT_ID = TroubleSettingsHelper.CAT_ID;
    private static final int MP = TroubleSettingsHelper.MP;
    private static final int WC = TroubleSettingsHelper.WC;
    private static final int B_SHARE = TroubleSettingsHelper.B_SHARE;
    private static final int B_ISSUE = TroubleSettingsHelper.B_ISSUE;
    private static final int B_RESET = TroubleSettingsHelper.B_RESET;

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = TroubleSettingsHelper.daemonPool("hachineo-set-trouble-io", 2);
    private final ExecutorService actionIo = TroubleSettingsHelper.daemonPool("hachineo-set-trouble-act", 2);
    private final boolean[] busy = new boolean[8];
    private final ScrollView scrollView;
    private final PageShellKit.PageWrap pageWrap;
    private final PageShellKit.SectionHeader header;
    private final PageShellKit.CardList actionsCard;
    private final TroubleBackupCard backupCard;
    private final FormControlsKit.SettingRow shareLogsRow, issueRow, factoryResetRow;
    private final TextView shareLogsBtn, issueBtn, factoryResetBtn;
    private final TroubleEnvHelper envHelper;
    private final TroubleReconcileHelper reconcileHelper;
    private final TroubleStatusHelper statusHelper;
    private NativeTheme theme;
    private FormControlsKit.GoldenDialog activeDialog;
    private boolean actionsIsApp = true, visible, paused, windowVisible = true;
    private volatile boolean destroyed;
    private int activeVisit;

    public TroubleSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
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

        pageWrap = new PageShellKit.PageWrap(ctx, theme, SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        LinearLayout root = pageWrap.content();
        header = new PageShellKit.SectionHeader(ctx, theme, "ic_wrench", theme.accent, "", null);
        ((LinearLayout.LayoutParams) header.getLayoutParams()).topMargin = theme.dp(4);
        root.addView(header);

        actionsCard = TroubleSettingsHelper.makeCard(ctx, theme);
        shareLogsBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "primary", true, this::confirmShareLogs);
        shareLogsRow = TroubleSettingsHelper.makeRow(ctx, theme, shareLogsBtn, false);
        issueBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "ghost", true, () -> launchIssueDraft(activeVisit));
        issueRow = TroubleSettingsHelper.makeRow(ctx, theme, issueBtn, false);
        factoryResetBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "danger", true, this::confirmFactoryReset);
        factoryResetRow = TroubleSettingsHelper.makeRow(ctx, theme, factoryResetBtn, false);
        rebuildActionRows(true);
        root.addView(actionsCard, TroubleSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(12)));

        backupCard = new TroubleBackupCard(ctx, theme, host);
        root.addView(backupCard.view(), TroubleSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(12)));

        envHelper = new TroubleEnvHelper(ctx, theme, sectionHost);
        envHelper.mountInto(root);

        reconcileHelper = new TroubleReconcileHelper(ctx, theme, sectionHost);
        reconcileHelper.mountInto(root);

        statusHelper = new TroubleStatusHelper(ctx, theme, sectionHost, isApp -> {
            if (actionsIsApp != isApp) rebuildActionRows(isApp);
        });
        statusHelper.mountInto(root);

        scrollView.addView(pageWrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        refreshTexts();
        applyTheme(theme);
    }

    @Override public String catId() { return CAT_ID; }
    @Override public View asView() { return this; }
    @Override public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        scrollView.scrollTo(0, 0);
        activateAndReload(visitToken, true);
        if (triggerAction) launchIssueDraft(visitToken);
    }
    @Override public void onLeave() {
        visible = false;
        backupCard.onLeave();
        stopAllPolling();
        dismissActiveDialog();
    }
    @Override public void onPause() { paused = true; stopAllPolling(); }
    @Override public void onResume(int visitToken) {
        if (!destroyed) activateAndReload(visitToken, statusHelper.isLedgerExpanded());
    }
    @Override public boolean onBackPressed() {
        FormControlsKit.GoldenDialog d = activeDialog;
        if (d != null && d.isShowing()) {
            dismissActiveDialog();
            return true;
        }
        return false;
    }
    @Override public void onLanguageChanged() { refreshTexts(); renderAllDynamic(); }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == VISIBLE;
        if (!windowVisible) stopAllPolling();
    }
    @Override protected void onDetachedFromWindow() {
        windowVisible = false;
        stopAllPolling();
        super.onDetachedFromWindow();
    }
    @Override public void destroy() {
        destroyed = true;
        visible = false;
        paused = true;
        windowVisible = false;
        backupCard.destroy();
        stopAllPolling();
        dismissActiveDialog();
        mainHandler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        actionIo.shutdownNow();
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        pageWrap.applyTheme(next);
        header.setIcon("ic_wrench", next.accent);
        header.applyTheme(next);
        actionsCard.applyTheme(next);
        backupCard.applyTheme(next);
        shareLogsRow.applyTheme(next);
        issueRow.applyTheme(next);
        factoryResetRow.applyTheme(next);
        TroubleSettingsHelper.styleBtns(next, "primary", shareLogsBtn);
        TroubleSettingsHelper.styleBtns(next, "danger", factoryResetBtn);
        TroubleSettingsHelper.styleBtns(next, "ghost", issueBtn);
        envHelper.applyTheme(next);
        reconcileHelper.applyTheme(next);
        statusHelper.applyTheme(next);
        renderAllDynamic();
    }

    private void activateAndReload(int visitToken, boolean fetchLedgerNow) {
        activeVisit = visitToken;
        visible = true;
        paused = false;
        if (!isAttachedToWindow() || getWindowVisibility() == VISIBLE) windowVisible = true;
        stopAllPolling();
        backupCard.onEnter();
        statusHelper.loadRuntimeStatus(visitToken, false);
        envHelper.load(visitToken);
        reconcileHelper.loadReconcile(visitToken, false, false);
        if (fetchLedgerNow) statusHelper.loadLedger(visitToken);
    }

    private void refreshTexts() {
        header.setTitle(NativeTheme.t("排障"));
        TroubleSettingsHelper.setCopy(shareLogsRow, "打包诊断", "导出脱敏日志与环境状态（不含密钥、邮箱与对话内容），便于排查或附入 Issue。");
        shareLogsBtn.setText(NativeTheme.t("导出诊断包"));
        TroubleSettingsHelper.setCopy(issueRow, "到 GitHub 反馈", "打开新建 Issue 页面并预填机型、系统版本与自检结果（不含日志与对话）。");
        issueBtn.setText(NativeTheme.t(busy[B_ISSUE] ? "加载中…" : "到 GitHub 反馈"));
        TroubleSettingsHelper.setCopy(factoryResetRow, "恢复初始设置", "重置用户级配置、应用设置与 shell 启动文件，原文件备份至 ~/.ccapp-reset；会话、工作区与工具包保留（密钥默认保留）。");
        factoryResetBtn.setText(NativeTheme.t("恢复初始设置"));
        envHelper.refreshTexts();
        reconcileHelper.refreshTexts();
        statusHelper.refreshTexts();
        backupCard.refreshTexts();
    }

    private void renderAllDynamic() {
        envHelper.render();
        reconcileHelper.render();
        statusHelper.renderAll();
    }

    private void confirmShareLogs() {
        if (destroyed || busy[B_SHARE]) return;
        showConfirmDialog(NativeTheme.t("打包诊断"), TroubleSettingsHelper.shareLogsConfirmBody(),
            UiCopy.cont(), "primary", () -> {
                int v = activeVisit;
                if (runGuarded(B_SHARE, shareLogsBtn, actionIo, () -> SettingsOpsClient.shareLogs(appCtx), res -> {
                    if (!res.ok()) {
                        String detail = !res.message().isEmpty() ? res.message() : res.error();
                        toastIfVisible(v, NativeTheme.f("没分享成：{0}", detail));
                    }
                })) {
                    toastIfVisible(v, NativeTheme.t("正在打包日志…"));
                }
            });
    }

    private void launchIssueDraft(int visit) {
        if (!runGuarded(B_ISSUE, issueBtn, actionIo, () -> SettingsOpsClient.fetchIssueDraft(appCtx), res -> {
            issueBtn.setText(NativeTheme.t("到 GitHub 反馈"));
            if (!host.isCatVisible(CAT_ID, visit)) return;
            if (!res.ok() || res.draft() == null) {
                toastIfVisible(visit, res.error().isEmpty() ? UiCopy.opFailed() : res.error());
            } else {
                showTrackedDialog(NativeTheme.t("到 GitHub 反馈"),
                    dlg -> TroubleSettingsHelper.populateIssueDraftDialog(getContext(), theme, host, dlg, res.draft()));
            }
        })) {
            return;
        }
        issueBtn.setText(UiCopy.loading());
    }

    private void confirmFactoryReset() {
        if (destroyed || busy[B_RESET]) return;
        showConfirmDialog(NativeTheme.t("恢复初始设置？"), TroubleSettingsHelper.factoryResetConfirmBody(),
            NativeTheme.t("恢复初始设置"), "danger", () -> {
                int v = activeVisit;
                runGuarded(B_RESET, factoryResetBtn, actionIo, () -> SettingsOpsClient.factoryReset(appCtx), res -> {
                    if (!res.ok()) {
                        String msg = !res.message().isEmpty() ? res.message()
                            : (!res.error().isEmpty() ? res.error() : NativeTheme.t("没弹出确认框"));
                        toastIfVisible(v, msg);
                    }
                });
            });
    }

    private void showConfirmDialog(String title, String bodyText, String okLabel, String okVariant, Runnable onConfirm) {
        showTrackedDialog(title, dlg -> {
            Context ctx = getContext();
            TroubleSettingsHelper.addText(ctx, theme, dlg.body(), bodyText, 13.5f, false, theme.fgSub, false, 0, 14);
            TextView cancelBtn = TroubleSettingsHelper.makeBtn(ctx, theme, UiCopy.cancel(), "ghost", false, dlg::dismiss);
            TextView okBtn = TroubleSettingsHelper.makeBtn(ctx, theme, okLabel, okVariant, false, () -> {
                dlg.dismiss();
                if (onConfirm != null) onConfirm.run();
            });
            dlg.body().addView(TroubleSettingsHelper.btnBar(ctx, theme.dp(2), theme.dp(8), cancelBtn, okBtn));
        });
    }

    private void showTrackedDialog(String title, Consumer<FormControlsKit.GoldenDialog> buildBody) {
        if (destroyed) return;
        dismissActiveDialog();
        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(getContext(), theme, title);
        activeDialog = dlg;
        buildBody.accept(dlg);
        dlg.setOnDismiss(() -> { if (activeDialog == dlg) activeDialog = null; });
        try {
            dlg.show();
        } catch (RuntimeException ignored) {
            /* 窗口无效或销毁阶段忽略展示异常 */
            if (activeDialog == dlg) activeDialog = null;
        }
    }

    private void dismissActiveDialog() {
        FormControlsKit.GoldenDialog d = activeDialog;
        activeDialog = null;
        if (d == null) return;
        try {
            if (d.isShowing()) d.dismiss();
        } catch (IllegalArgumentException ignored) {
            /* 窗口分离阶段忽略 */
        }
    }

    private void stopAllPolling() {
        envHelper.stopPolling();
        reconcileHelper.stopPolling();
    }

    private <T> void runPolled(
            AtomicInteger gen, Runnable task, int visit, Supplier<T> work, BiConsumer<T, Integer> onLive) {
        int myGen = gen.incrementAndGet();
        mainHandler.removeCallbacks(task);
        submit(io, () -> {
            T r = work.get();
            if (!destroyed && gen.get() == myGen) {
                mainHandler.post(() -> {
                    if (!destroyed && gen.get() == myGen && isPollLive(visit)) onLive.accept(r, myGen);
                });
            }
        });
    }

    private <T> boolean runGuarded(
            int slot, TextView btn, ExecutorService exec, Supplier<T> work, Consumer<T> onDone) {
        if (destroyed || busy[slot]) return false;
        busy[slot] = true;
        if (btn != null) btn.setEnabled(false);
        if (!submit(exec, () -> {
            T r = work.get();
            mainHandler.post(() -> {
                if (destroyed) return;
                busy[slot] = false;
                if (btn != null) btn.setEnabled(true);
                onDone.accept(r);
            });
        })) {
            busy[slot] = false;
            if (btn != null) btn.setEnabled(true);
            return false;
        }
        return true;
    }

    private void rebuildActionRows(boolean isApp) {
        actionsIsApp = isApp;
        actionsCard.clearRows();
        if (isApp) {
            actionsCard.addRow(shareLogsRow);
            actionsCard.addRow(issueRow);
        }
        actionsCard.addRow(factoryResetRow);
        if (backupCard != null) backupCard.setAppMode(isApp);
    }

    private boolean isPollLive(int visit) {
        return !destroyed && visible && !paused && windowVisible && host.isCatVisible(CAT_ID, visit);
    }

    private void toastIfVisible(int visit, String msg) {
        if (!destroyed && host.isCatVisible(CAT_ID, visit) && msg != null && !msg.isEmpty()) host.toast(msg);
    }

    private boolean submit(ExecutorService ex, Runnable task) {
        if (destroyed) return false;
        try {
            ex.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            /* 销毁阶段忽略异步任务 */
            return false;
        }
    }

    private final TroubleSettingsHelper.SectionHost sectionHost = new TroubleSettingsHelper.SectionHost() {
        @Override public Context viewCtx() { return getContext(); }
        @Override public Context appCtx() { return appCtx; }
        @Override public SettingsHost settingsHost() { return host; }
        @Override public Handler mainHandler() { return mainHandler; }
        @Override public ExecutorService io() { return io; }
        @Override public ExecutorService actionIo() { return actionIo; }
        @Override public int activeVisit() { return activeVisit; }
        @Override public boolean isDestroyed() { return destroyed; }
        @Override public boolean isPollLive(int visit) { return TroubleSettingsPane.this.isPollLive(visit); }
        @Override public boolean isCatVisible(int visit) { return host.isCatVisible(CAT_ID, visit); }
        @Override public boolean isBusy(int slot) { return busy[slot]; }
        @Override public void toastIfVisible(int visit, String msg) { TroubleSettingsPane.this.toastIfVisible(visit, msg); }
        @Override public boolean submit(ExecutorService ex, Runnable task) { return TroubleSettingsPane.this.submit(ex, task); }
        @Override public <T> void runPolled(AtomicInteger g, Runnable t, int v, Supplier<T> w, BiConsumer<T, Integer> cb) {
            TroubleSettingsPane.this.runPolled(g, t, v, w, cb);
        }
        @Override public <T> boolean runGuarded(int s, TextView b, ExecutorService e, Supplier<T> w, Consumer<T> cb) {
            return TroubleSettingsPane.this.runGuarded(s, b, e, w, cb);
        }
        @Override public void showConfirmDialog(String t, String b, String ok, String v, Runnable cb) {
            TroubleSettingsPane.this.showConfirmDialog(t, b, ok, v, cb);
        }
    };
}
