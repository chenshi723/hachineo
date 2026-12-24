package ha.chi.neo.ui.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.ParallelNet;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.PageDialogs;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 原生设置「更新」分类页（catId = "update"）：应用/工具包/CLI 更新、校验修复、CLI 版本选单、通道与安装包方案、自动更新与网络开关。 */
public final class UpdateSettingsPane extends FrameLayout implements SettingsCatPane {
    private static final int MP = UpdateSettingsHelper.MP;
    private static final int WC = UpdateSettingsHelper.WC;
    private static final long POLL_MS = 1500L, ERR_RETRY_MS = 2000L, FOLLOW_MS = 15_000L, STALE_MS = 600_000L;

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService statusIo = UpdateSettingsHelper.daemonIo("hachineo-set-upd-poll");
    private final ExecutorService actionIo = UpdateSettingsHelper.daemonIo("hachineo-set-upd-act");
    private final ScrollView scrollView;
    private final PageShellKit.CardList versionsCard;
    private final PageShellKit.BannerView errorBanner;
    private final LinearLayout itemsBox;
    private final TextView headingView, versionsTitleView, lastCheckView, checkBtn, logBtn, verifySamplesView;
    private final AtomicInteger loadSeq = new AtomicInteger(0), pollGen = new AtomicInteger(0), leaveGen = new AtomicInteger(0);
    private final PageDialogs.Slot dialogSlot = new PageDialogs.Slot();
    private final UpdateSettingsActionsHelper actions;
    private final UpdateSettingsPrefsHelper prefs;
    private NativeTheme theme;
    private SettingsOpsModels.UpdateStatus status, renderedStatus;
    private boolean hasLoadedStatus, wasBusy, windowVisible = true;
    private volatile boolean destroyed;
    private int activeVisit;
    private long followUntilMs;
    private Runnable pendingPoll;

    public UpdateSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        this.host = host;
        this.actions = new UpdateSettingsActionsHelper(actionsHost);
        this.prefs = new UpdateSettingsPrefsHelper(ctx, theme, prefsHost);

        scrollView = new ScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setFillViewport(true);
        scrollView.setClipChildren(false);
        scrollView.setClipToPadding(false);

        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setClipChildren(false);
        wrap.setClipToPadding(false);
        wrap.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(28));
        headingView = CliVersionsDialog.makeTv(ctx, theme, 17f, true, theme.fg);
        wrap.addView(headingView, CliVersionsDialog.lp(MP, WC, 0, 0, 0, theme.dp(10)));

        versionsCard = new PageShellKit.CardList(ctx, theme);
        versionsCard.setContentPaddingDp(14, 2);
        LinearLayout verBox = new LinearLayout(ctx);
        verBox.setOrientation(LinearLayout.VERTICAL);
        verBox.setPadding(0, theme.dp(12), 0, theme.dp(12));
        versionsTitleView = CliVersionsDialog.makeTv(ctx, theme, 14.5f, true, theme.fg);
        verBox.addView(versionsTitleView, new LinearLayout.LayoutParams(MP, WC));
        lastCheckView = CliVersionsDialog.makeTv(ctx, theme, 12f, false, theme.fgMuted);
        verBox.addView(lastCheckView, CliVersionsDialog.lp(MP, WC, 0, theme.dp(3), 0, 0));
        checkBtn = UpdateSettingsHelper.smBtn(ctx, theme, "primary", actions::onCheckUpdates);
        logBtn = UpdateSettingsHelper.smBtn(ctx, theme, "ghost", () -> host.openPage("changelog", ""));
        FlowRow topActs = new FlowRow(ctx, theme.dp(8), theme.dp(8));
        topActs.setPadding(0, theme.dp(10), 0, 0);
        topActs.addView(checkBtn, new ViewGroup.LayoutParams(WC, WC));
        topActs.addView(logBtn, new ViewGroup.LayoutParams(WC, WC));
        verBox.addView(topActs, new LinearLayout.LayoutParams(MP, WC));
        errorBanner = new PageShellKit.BannerView(ctx, theme, "err", "");
        errorBanner.setVisibility(GONE);
        verBox.addView(errorBanner, CliVersionsDialog.lp(MP, WC, 0, theme.dp(10), 0, 0));
        itemsBox = new LinearLayout(ctx);
        itemsBox.setOrientation(LinearLayout.VERTICAL);
        verBox.addView(itemsBox, CliVersionsDialog.lp(MP, WC, 0, theme.dp(6), 0, 0));
        verifySamplesView = CliVersionsDialog.makeTv(ctx, theme, 11.5f, false, theme.fgMuted);
        verifySamplesView.setTypeface(theme.monoTypeface);
        verifySamplesView.setLineSpacing(theme.dpF(2f), 1f);
        verifySamplesView.setVisibility(GONE);
        verBox.addView(verifySamplesView, CliVersionsDialog.lp(MP, WC, 0, theme.dp(8), 0, 0));
        versionsCard.addRow(verBox);
        wrap.addView(versionsCard, CliVersionsDialog.lp(MP, WC, 0, 0, 0, theme.dp(12)));

        wrap.addView(prefs.view(), new LinearLayout.LayoutParams(MP, WC));
        scrollView.addView(wrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));

        dialogSlot.attachHost(this);
        refreshTexts();
        prefs.syncDividers();
        applyTheme(theme);
    }

    @Override public String catId() { return "update"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        activeVisit = visitToken;
        windowVisible = true;
        scrollView.scrollTo(0, 0);
        loadAll(visitToken, true);
    }
    @Override public void onLeave() { leaveGen.incrementAndGet(); windowVisible = false; cancelPolling(); dismissDialogs(); }
    @Override public void onPause() { windowVisible = false; cancelPolling(); }
    @Override public void onResume(int visitToken) {
        if (destroyed) return;
        activeVisit = visitToken;
        windowVisible = true;
        loadAll(visitToken, false);
    }
    @Override public boolean onBackPressed() { return actions.onBackPressed() || dialogSlot.onBackPressed(); }
    @Override public void onLanguageChanged() {
        refreshTexts();
        renderedStatus = null;
        if (status != null) paintStatus(status, true);
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        windowVisible = getWindowVisibility() == VISIBLE;
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = (visibility == VISIBLE);
        if (!windowVisible) cancelPolling();
    }
    @Override protected void onDetachedFromWindow() {
        windowVisible = false;
        cancelPolling();
        super.onDetachedFromWindow();
    }
    @Override public void destroy() {
        destroyed = true;
        leaveGen.incrementAndGet();
        windowVisible = false;
        cancelPolling();
        dialogSlot.destroy();
        actions.dismissCliDialog();
        mainHandler.removeCallbacksAndMessages(null);
        statusIo.shutdownNow();
        actionIo.shutdownNow();
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        CliVersionsDialog.styleTv(headingView, next, 17f, true, next.fg);
        CliVersionsDialog.styleTv(versionsTitleView, next, 14.5f, true, next.fg);
        int checkCol = status != null && !status.error().isEmpty() ? next.errColor : next.fgMuted;
        CliVersionsDialog.styleTv(lastCheckView, next, 12f, false, checkCol);
        versionsCard.applyTheme(next);
        errorBanner.applyTheme(next);
        PageShellKit.StyledButton.styleButton(checkBtn, next, "primary", true);
        PageShellKit.StyledButton.styleButton(logBtn, next, "ghost", true);
        CliVersionsDialog.styleTv(verifySamplesView, next, 11.5f, false, next.fgMuted);
        verifySamplesView.setTypeface(next.monoTypeface);
        prefs.applyTheme(next);
        renderedStatus = null;
        if (status != null) paintStatus(status, true);
    }

    private void refreshTexts() {
        headingView.setText(NativeTheme.t("更新"));
        versionsTitleView.setText(NativeTheme.t("版本"));
        checkBtn.setText(NativeTheme.t("检查更新"));
        logBtn.setText(NativeTheme.t("更新日志"));
        errorBanner.setAction(NativeTheme.t("重试"), () -> loadAll(activeVisit, false));
        prefs.refreshTexts(status);
        if (!hasLoadedStatus) lastCheckView.setText(NativeTheme.t("检查中…"));
    }

    private void loadAll(int visit, boolean allowAutoCheck) {
        if (destroyed || !windowVisible || !host.isCatVisible("update", visit)) return;
        int mySeq = loadSeq.incrementAndGet();
        int myPrefGen = prefs.currentGen();
        submit(statusIo, () -> {
            var pair = ParallelNet.pair(
                () -> SettingsOpsClient.fetchUpdateStatus(appCtx),
                () -> new SettingsOpsClient.UpdateStatusResult(false, false, null, "?"),
                () -> SettingsCoreClient.fetchSettings(appCtx),
                () -> new SettingsCoreClient.SettingsResult(false, null, "?"));
            SettingsOpsClient.UpdateStatusResult ur = pair.first();
            SettingsCoreClient.SettingsResult sr = pair.second();
            if (destroyed) return;
            mainHandler.post(() -> {
                if (destroyed || !windowVisible || mySeq != loadSeq.get() || !host.isCatVisible("update", visit)) return;
                boolean canApply = prefs.canApply(myPrefGen);
                Boolean sProxy = prefs.applyFetchedSettings(sr, canApply);
                boolean noticesVal = prefs.noticesVal();
                SettingsOpsModels.UpdateStatus raw = ur.status();
                if (isUnsupportedResult(ur)) {
                    status = raw.withPrefs(noticesVal, sProxy);
                    hasLoadedStatus = true;
                    wasBusy = false;
                    cancelPolling();
                    paintStatus(status, true);
                    return;
                }
                if (!ur.ok() || raw == null || !raw.ok()) {
                    String err = (ur.error() == null || ur.error().isEmpty()) ? "?" : ur.error();
                    versionsCard.setVisibility(VISIBLE);
                    errorBanner.setBanner("err", NativeTheme.f("取不到更新状态：{0}", err));
                    errorBanner.setVisibility(VISIBLE);
                    lastCheckView.setText("✗ " + err);
                    lastCheckView.setTextColor(theme.errColor);
                    if (wasBusy || inFollowWindow()) schedulePoll(ERR_RETRY_MS, visit);
                    return;
                }
                SettingsOpsModels.UpdateStatus merged = raw.withPrefs(noticesVal, sProxy);
                if (canApply) prefs.setGhProxyChecked(merged.proxy());
                actions.onStatusObserved(merged.devkitItem());
                status = merged;
                hasLoadedStatus = true;
                errorBanner.setVisibility(GONE);
                int avail = merged.availableCount();
                host.updateCategoryBadge("update", avail > 0 ? String.valueOf(avail) : "", avail > 0);
                paintStatus(merged, false);
                boolean busy = merged.isBusy();
                wasBusy = busy;
                if (busy || inFollowWindow()) {
                    if (busy) armFollow();
                    schedulePoll(POLL_MS, visit);
                } else {
                    cancelPolling();
                    boolean stale = !merged.checkedOnce() || (System.currentTimeMillis() - merged.lastCheck()) >= STALE_MS;
                    if (allowAutoCheck && stale) {
                        armFollow();
                        runAction(() -> SettingsOpsClient.checkUpdates(appCtx), r -> {
                            if (windowVisible && host.isCatVisible("update", visit)) schedulePoll(400L, visit);
                        });
                    }
                }
            });
        });
    }

    public record StatusVisibility(boolean versions, boolean channel, boolean flavor, boolean auto, boolean notices, boolean ghProxy, boolean hideError) {}
    public static boolean isUnsupportedResult(SettingsOpsClient.UpdateStatusResult ur) {
        return ur != null && ur.status() != null && !ur.status().supported();
    }
    public static StatusVisibility resolveVisibility(SettingsOpsModels.UpdateStatus st) {
        boolean sup = st != null && st.supported();
        return new StatusVisibility(sup, sup, sup && st.hasFlavor(), sup, true, true, !sup);
    }

    private void paintStatus(SettingsOpsModels.UpdateStatus st, boolean force) {
        StatusVisibility vis = resolveVisibility(st);
        versionsCard.setVisibility(vis.versions() ? VISIBLE : GONE);
        prefs.paintVisibility(vis);
        if (st == null || !st.supported()) {
            errorBanner.setVisibility(GONE);
            prefs.syncDividers();
            renderedStatus = st;
            return;
        }
        UpdateSettingsHelper.setBtnEnabled(checkBtn, !actions.isCheckingAction() && !st.checking());
        UpdateSettingsHelper.applyLastCheckView(lastCheckView, theme, st);
        prefs.paintSupported(st);
        if (force || !st.equals(renderedStatus)) {
            renderedStatus = st;
            renderItems(st);
        } else {
            actions.syncDevkitButtons();
        }
    }

    private void renderItems(SettingsOpsModels.UpdateStatus st) {
        actions.clearDevkitButtons();
        itemsBox.removeAllViews();
        UpdateSettingsHelper.DevkitButtons dkBtns = new UpdateSettingsHelper.DevkitButtons();
        List<SettingsOpsModels.UpdateItem> items = st.items();
        for (int i = 0; i < items.size(); i++) {
            View div = new View(getContext());
            div.setBackgroundColor(theme.divider);
            itemsBox.addView(div, CliVersionsDialog.lp(MP, theme.borderPx(1f), 0, theme.dp(i == 0 ? 6 : 2), 0, 0));
            itemsBox.addView(
                UpdateSettingsHelper.buildItemRow(getContext(), theme, st, items.get(i), actions.dkActions(), dkBtns, actions),
                new LinearLayout.LayoutParams(MP, WC));
        }
        actions.bindDevkitButtons(dkBtns);
        SettingsOpsModels.UpdateVerify v = st.verify();
        if (v != null && v.hasProblems() && !v.samples().isEmpty()) {
            String suffix = v.missing() + v.changed() > v.samples().size() ? "\n…" : "";
            verifySamplesView.setText(String.join("\n", v.samples()) + suffix);
            verifySamplesView.setVisibility(VISIBLE);
        } else {
            verifySamplesView.setVisibility(GONE);
        }
    }

    private <T> boolean runAction(Supplier<T> work, Consumer<T> onUi) {
        return submit(actionIo, () -> {
            T res = work.get();
            mainHandler.post(() -> { if (!destroyed) onUi.accept(res); });
        });
    }

    private void armFollow() { followUntilMs = SystemClock.uptimeMillis() + FOLLOW_MS; }
    private boolean inFollowWindow() { return SystemClock.uptimeMillis() < followUntilMs; }

    private void schedulePoll(long delayMs, int visit) {
        if (destroyed || !windowVisible || !host.isCatVisible("update", visit)) return;
        if (pendingPoll != null) mainHandler.removeCallbacks(pendingPoll);
        int myGen = pollGen.get();
        Runnable task = () -> {
            pendingPoll = null;
            if (!destroyed && windowVisible && myGen == pollGen.get() && host.isCatVisible("update", visit)) {
                loadAll(visit, false);
            }
        };
        pendingPoll = task;
        mainHandler.postDelayed(task, Math.max(200L, delayMs));
    }

    private void cancelPolling() {
        pollGen.incrementAndGet();
        if (pendingPoll != null) {
            mainHandler.removeCallbacks(pendingPoll);
            pendingPoll = null;
        }
    }

    private void showModal(String title, String body, String okLabel, boolean danger, Runnable onOk, Runnable onCancel) {
        dialogSlot.confirm(getContext(), theme, title, body, okLabel, danger, 420, onOk, onCancel);
    }

    private void dismissDialogs() {
        dialogSlot.dismiss();
        actions.dismissCliDialog();
    }

    private void toastIfVisible(int visit, String msg) {
        if (!destroyed && host.isCatVisible("update", visit) && msg != null && !msg.isEmpty()) host.toast(msg);
    }

    private boolean submit(ExecutorService ex, Runnable task) {
        if (destroyed) return false;
        try {
            ex.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            /* 销毁过程中忽略异步任务 */
            return false;
        }
    }

    private final UpdateSettingsActionsHelper.Host actionsHost = new UpdateSettingsActionsHelper.Host() {
        @Override public Context viewCtx() { return getContext(); }
        @Override public Context appCtx() { return appCtx; }
        @Override public NativeTheme theme() { return theme; }
        @Override public SettingsHost settingsHost() { return host; }
        @Override public SettingsOpsModels.UpdateStatus status() { return status; }
        @Override public boolean isDestroyed() { return destroyed; }
        @Override public int activeVisit() { return activeVisit; }
        @Override public int leaveGen() { return leaveGen.get(); }
        @Override public <T> boolean runAction(Supplier<T> work, Consumer<T> onUi) {
            return UpdateSettingsPane.this.runAction(work, onUi);
        }
        @Override public void armFollow() { UpdateSettingsPane.this.armFollow(); }
        @Override public void schedulePoll(long delayMs, int visit) { UpdateSettingsPane.this.schedulePoll(delayMs, visit); }
        @Override public void toastIfVisible(int visit, String msg) { UpdateSettingsPane.this.toastIfVisible(visit, msg); }
        @Override public void showModal(String t, String b, String ok, boolean d, Runnable onOk, Runnable onCan) {
            UpdateSettingsPane.this.showModal(t, b, ok, d, onOk, onCan);
        }
        @Override public void renderItems(SettingsOpsModels.UpdateStatus st) { UpdateSettingsPane.this.renderItems(st); }
        @Override public void loadAll(int visit, boolean allowAutoCheck) { UpdateSettingsPane.this.loadAll(visit, allowAutoCheck); }
        @Override public void setCheckBtnEnabled(boolean enabled) { UpdateSettingsHelper.setBtnEnabled(checkBtn, enabled); }
    };

    private final UpdateSettingsPrefsHelper.Host prefsHost = new UpdateSettingsPrefsHelper.Host() {
        @Override public Context appCtx() { return appCtx; }
        @Override public SettingsHost settingsHost() { return host; }
        @Override public SettingsOpsModels.UpdateStatus status() { return status; }
        @Override public int activeVisit() { return activeVisit; }
        @Override public int leaveGen() { return leaveGen.get(); }
        @Override public boolean isUpdateVisible(int visit) { return host.isCatVisible("update", visit); }
        @Override public <T> boolean runAction(Supplier<T> work, Consumer<T> onUi) {
            return UpdateSettingsPane.this.runAction(work, onUi);
        }
        @Override public void armFollow() { UpdateSettingsPane.this.armFollow(); }
        @Override public void loadAll(int visit, boolean allowAutoCheck) { UpdateSettingsPane.this.loadAll(visit, allowAutoCheck); }
        @Override public void toastIfVisible(int visit, String msg) { UpdateSettingsPane.this.toastIfVisible(visit, msg); }
        @Override public void showModal(String t, String b, String ok, boolean d, Runnable onOk, Runnable onCan) {
            UpdateSettingsPane.this.showModal(t, b, ok, d, onOk, onCan);
        }
        @Override public void showNotice(String title, String body) { dialogSlot.notice(getContext(), theme, title, body, 420); }
        @Override public void openCliVersions() { actions.openCliVersions(); }
    };
}
