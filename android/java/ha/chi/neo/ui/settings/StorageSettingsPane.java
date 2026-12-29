package ha.chi.neo.ui.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** 原生设置「存储」分类页（catId = "storage"）：自动扫描与 1.5s 轮询、自动清理周期及 6 类存储卡片。 */
public final class StorageSettingsPane extends FrameLayout implements SettingsCatPane {
    private static final int MP = StorageSettingsHelper.MP;
    private static final int WC = StorageSettingsHelper.WC;
    private static final int MAX_POLL_FAILS = 6;
    private static final long POLL_MS = 1_500L, KICK_POLL_MS = 800L, ERR_RETRY_MS = 2_000L;

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = StorageSettingsHelper.daemonIo("hachineo-set-storage");
    private final ExecutorService cleanIo = StorageSettingsHelper.daemonIo("hachineo-set-storage-clean");
    private final ScrollView scrollView;
    private final TextView headingView;
    private final StorageSettingsHelper.SummarySection summary;
    private final LinearLayout cardsBox;
    private final Set<String> tmpPicks = new LinkedHashSet<>(), purgingIds = new TreeSet<>();
    private final AtomicInteger pollGen = new AtomicInteger(0), loadSeq = new AtomicInteger(0);
    private final AtomicInteger autoSeq = new AtomicInteger(0), autoInFlight = new AtomicInteger(0), cleanSeq = new AtomicInteger(0);
    private NativeTheme theme;
    private SettingsOpsModels.StorageReport report = SettingsOpsModels.StorageReport.EMPTY;
    private String committedAutoClean = "week", lastCardsKey = "";
    private boolean scanning, scanTriggering, cleaning, tmpOpen, tmpPicksInit, autoScanKicked, visible, windowVisible = true;
    private int activeVisit, pollFails, themeEpoch;
    private Runnable pendingPoll;
    private FormControlsKit.GoldenDialog activeDialog;
    private volatile boolean destroyed;

    public StorageSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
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

        LinearLayout wrap = StorageSettingsHelper.vCol(ctx);
        wrap.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(28));
        headingView = StorageSettingsHelper.makeTv(ctx, theme, 17f, true, theme.fg, false, "");
        wrap.addView(headingView, StorageSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(10)));

        summary = new StorageSettingsHelper.SummarySection(ctx, theme, () -> triggerScan(activeVisit), this::onAutoCleanSelected);
        summary.mountInto(wrap);

        cardsBox = StorageSettingsHelper.vCol(ctx);
        wrap.addView(cardsBox, new LinearLayout.LayoutParams(MP, WC));
        scrollView.addView(wrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        refreshStaticCopy();
        paintSummary();
        applyTheme(theme);
    }

    @Override public String catId() { return "storage"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        activeVisit = visitToken;
        visible = true;
        scrollView.scrollTo(0, 0);
        summary.syncResultView();
        loadStorage(visitToken);
    }
    @Override public void onLeave() { visible = false; cancelPoll(); dismissDialog(); }
    @Override public void onPause() { visible = false; cancelPoll(); }
    @Override public void onResume(int visitToken) {
        if (destroyed) return;
        activeVisit = visitToken;
        visible = true;
        loadStorage(visitToken);
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = (visibility == VISIBLE);
        if (!windowVisible) {
            cancelPoll();
        } else if (visible && !destroyed && scanning && host.isCatVisible("storage", activeVisit)) {
            schedulePoll(POLL_MS, activeVisit);
        }
    }
    @Override protected void onDetachedFromWindow() {
        visible = false;
        cancelPoll();
        super.onDetachedFromWindow();
    }
    @Override public boolean onBackPressed() {
        if (activeDialog != null && activeDialog.isShowing()) {
            dismissDialog();
            return true;
        }
        return false;
    }
    @Override public void onLanguageChanged() {
        if (destroyed) return;
        lastCardsKey = "";
        refreshStaticCopy();
        paintAll();
    }
    @Override public void destroy() {
        destroyed = true;
        visible = false;
        cancelPoll();
        dismissDialog();
        mainHandler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        cleanIo.shutdownNow();
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        themeEpoch++;
        StorageSettingsHelper.styleTv(headingView, next, 17f, true, next.fg, false);
        summary.applyTheme(next, !scanning && !scanTriggering);
        renderCards();
    }

    private void refreshStaticCopy() {
        headingView.setText(NativeTheme.t("存储"));
        summary.refreshStaticCopy(committedAutoClean);
    }

    private void loadStorage(int visit) {
        if (destroyed || !isLive(visit)) return;
        cancelPoll();
        int mySeq = loadSeq.incrementAndGet();
        submit(io, () -> {
            SettingsOpsClient.StorageResult res = SettingsOpsClient.fetchStorage(appCtx);
            mainHandler.post(() -> {
                if (destroyed || mySeq != loadSeq.get() || !isLive(visit)) return;
                if (!res.ok() || res.report() == null) {
                    if (scanning && pollFails < MAX_POLL_FAILS) {
                        pollFails++;
                        schedulePoll(ERR_RETRY_MS, visit);
                        return;
                    }
                    scanning = false;
                    syncScanButton();
                    paintSummary();
                    summary.setResult("err", "✗ " + StorageSettingsHelper.errMsg(res.error()));
                    return;
                }
                pollFails = 0;
                SettingsOpsModels.StorageReport next = res.report();
                if (autoInFlight.get() > 0) {
                    next = StorageSettingsHelper.withAutoClean(next, report.autoClean());
                } else {
                    committedAutoClean = StorageSettingsHelper.autoCleanValueOf(next.autoClean());
                }
                scanning = next.scanning();
                report = next;
                paintAll();
                if (next.scanning()) {
                    schedulePoll(POLL_MS, visit);
                } else if (!next.hasScan() && !autoScanKicked) {
                    autoScanKicked = true;
                    triggerScan(visit);
                }
            });
        });
    }

    private void triggerScan(int visit) {
        if (destroyed || !isLive(visit) || scanTriggering) return;
        cancelPoll();
        scanTriggering = true;
        scanning = true;
        pollFails = 0;
        syncScanButton();
        paintSummary();
        if (!submit(io, () -> {
            SettingsOpsClient.OpResult res = SettingsOpsClient.triggerStorageScan(appCtx);
            mainHandler.post(() -> {
                scanTriggering = false;
                if (destroyed) return;
                if (!isLive(visit)) {
                    scanning = false;
                    syncScanButton();
                    return;
                }
                if (!res.ok()) summary.setResult("err", "✗ " + StorageSettingsHelper.errMsg(res.error()));
                schedulePoll(KICK_POLL_MS, visit);
            });
        })) {
            scanTriggering = false;
            scanning = false;
            syncScanButton();
            paintSummary();
        }
    }

    private void onAutoCleanSelected(String value) {
        if (destroyed || value == null || (value.equals(committedAutoClean) && autoInFlight.get() == 0)) return;
        String prev = committedAutoClean;
        int mySeq = autoSeq.incrementAndGet();
        int visit = activeVisit;
        autoInFlight.incrementAndGet();
        if (!submit(io, () -> {
            SettingsOpsClient.OpResult res = SettingsOpsClient.setStorageAutoClean(appCtx, value);
            mainHandler.post(() -> {
                if (destroyed) return;
                autoInFlight.decrementAndGet();
                if (mySeq != autoSeq.get()) return;
                if (res.ok()) {
                    committedAutoClean = value;
                    boolean en = !"off".equals(value);
                    SettingsOpsModels.AutoCleanConfig old = report.autoClean();
                    report = StorageSettingsHelper.withAutoClean(
                        report, new SettingsOpsModels.AutoCleanConfig(en, en ? value : old.every(), old.lastAtMs(), old.lastFreedBytes()));
                    paintSummary();
                    host.onDataMutated("/api/settings");
                    toastIfVisible(visit, UiCopy.saved());
                } else {
                    committedAutoClean = prev;
                    summary.setSelectedAutoClean(prev);
                    String err = res.error().isEmpty() ? UiCopy.saveFailed() : res.error();
                    summary.setResult("err", "✗ " + err);
                    toastIfVisible(visit, err);
                }
            });
        })) {
            autoInFlight.decrementAndGet();
            summary.setSelectedAutoClean(prev);
        }
    }

    private void paintAll() {
        paintSummary();
        renderCards();
    }

    private void paintSummary() {
        String autoSelect = null;
        if (autoInFlight.get() == 0) {
            committedAutoClean = StorageSettingsHelper.autoCleanValueOf(report.autoClean());
            autoSelect = committedAutoClean;
        }
        summary.paint(report, scanning, !scanning && !scanTriggering, autoSelect);
    }

    private void renderCards() {
        String key = buildCardsKey();
        if (key.equals(lastCardsKey)) return;
        lastCardsKey = key;
        cardsBox.removeAllViews();
        if (!report.hasScan()) return;
        if (!tmpPicksInit) {
            tmpPicks.clear();
            tmpPicks.addAll(report.defaultTempPickRels());
            tmpPicksInit = true;
        } else {
            tmpPicks.retainAll(report.selectableTempPickRels());
        }
        StorageSettingsCardsHelper.renderAllCards(
            getContext(), theme, cardsBox, report, cleaning, tmpOpen, tmpPicks, purgingIds, cardCallbacks);
    }

    private final StorageSettingsCardsHelper.Callbacks cardCallbacks = new StorageSettingsCardsHelper.Callbacks() {
        @Override public boolean isCleaning() { return cleaning; }
        @Override public void onClean(String cat, List<String> picks) { runClean(cat, picks); }
        @Override public void onToggleTempOpen() { tmpOpen = !tmpOpen; renderCards(); }
        @Override public void onDeleteSelectedTemps() { StorageSettingsPane.this.onDeleteSelectedTemps(); }
        @Override public void onConfirm(String t, String b, String ok, String v, Runnable onOk) {
            showConfirmDialog(t, b, ok, v, onOk);
        }
        @Override public void onPurgeOrphan(String id) { purgeOrphan(id); }
        @Override public void onOpenPage(String page, String sub) { host.openPage(page, sub); }
        @Override public void onOpenSession(String id, String sub) { host.openSession(id, sub); }
        @Override public void onSwitchCategory(String catId) { host.switchCategory(catId); }
    };

    private String buildCardsKey() {
        String purging = purgingIds.isEmpty() ? "" : String.join(",", purgingIds);
        return report.hasScan() + "|" + report.scannedAt() + "|" + report.totalBytes() + "|" + tmpOpen
            + "|" + cleaning + "|" + purging + "|" + themeEpoch + "|" + NativeHostBridge.lang();
    }

    private void onDeleteSelectedTemps() {
        List<String> picks = report.filterSelectablePicks(tmpPicks);
        tmpPicks.clear();
        tmpPicks.addAll(picks);
        if (picks.isEmpty()) {
            summary.setResult("err", NativeTheme.t("没有勾选"));
            return;
        }
        showConfirmDialog(NativeTheme.t("临时文件"), NativeTheme.f("删除勾选的 {0} 项临时文件？删了找不回来。", picks.size()),
            NativeTheme.t("删除勾选的"), "danger", () -> runClean("tmp", picks));
    }

    private void runClean(String cat, List<String> picks) {
        if (destroyed || cleaning) return;
        cleaning = true;
        int mySeq = cleanSeq.incrementAndGet();
        int visit = activeVisit;
        summary.setResult("busy", NativeTheme.t("正在清理…"));
        renderCards();
        if (!submit(cleanIo, () -> {
            SettingsOpsClient.StorageCleanOutcome out = SettingsOpsClient.cleanStorage(appCtx, cat, picks);
            mainHandler.post(() -> {
                if (destroyed) return;
                cleaning = false;
                if (mySeq == cleanSeq.get()) {
                    if (!out.ok() || out.result() == null) {
                        summary.setResult("err", "✗ " + StorageSettingsHelper.errMsg(out.error()));
                    } else {
                        summary.setResult("ok", StorageSettingsHelper.formatCleanResult(out.result()));
                        tmpPicks.clear();
                        tmpPicksInit = true;
                        host.onDataMutated("/api/storage/clean");
                        if (isLive(visit)) schedulePoll(KICK_POLL_MS, visit);
                    }
                }
                renderCards();
            });
        })) {
            cleaning = false;
            renderCards();
        }
    }

    private void purgeOrphan(String id) {
        if (destroyed || id == null || id.isEmpty() || !purgingIds.add(id)) return;
        int visit = activeVisit;
        renderCards();
        if (!submit(cleanIo, () -> {
            SettingsOpsClient.OpResult res = SettingsOpsClient.purgeOrphanComponent(appCtx, id);
            mainHandler.post(() -> {
                purgingIds.remove(id);
                if (destroyed) return;
                if (res.ok()) {
                    summary.setResult("ok", NativeTheme.t("✓ 已删除"));
                    host.onDataMutated("/api/components/purge");
                    if (isLive(visit)) triggerScan(visit);
                    else renderCards();
                } else {
                    summary.setResult("err", "✗ " + StorageSettingsHelper.errMsg(res.error()));
                    renderCards();
                }
            });
        })) {
            purgingIds.remove(id);
            renderCards();
        }
    }

    private void showConfirmDialog(String title, String bodyText, String okLabel, String okVariant, Runnable onOk) {
        if (destroyed || !StorageSettingsHelper.canShowInContext(getContext())) return;
        dismissDialog();
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(getContext(), theme, title, 420);
        activeDialog = dlg;
        TextView tv = StorageSettingsHelper.makeTv(getContext(), theme, 14f, false, theme.fgSub, false, bodyText);
        tv.setLineSpacing(theme.dpF(3f), 1f);
        dlg.body().addView(tv, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", () -> StorageSettingsHelper.safeDismiss(dlg));
        dlg.addFooterButton(okLabel, okVariant, () -> {
            StorageSettingsHelper.safeDismiss(dlg);
            if (onOk != null) onOk.run();
        });
        dlg.setOnDismiss(() -> { if (activeDialog == dlg) activeDialog = null; });
        try {
            dlg.show();
        } catch (WindowManager.BadTokenException | IllegalArgumentException ignored) {
            /* 宿主窗口已销毁时安全忽略弹窗显示异常 */
            if (activeDialog == dlg) activeDialog = null;
        }
    }

    private void dismissDialog() {
        FormControlsKit.GoldenDialog d = activeDialog;
        activeDialog = null;
        StorageSettingsHelper.safeDismiss(d);
    }

    private void cancelPoll() {
        pollGen.incrementAndGet();
        if (pendingPoll != null) {
            mainHandler.removeCallbacks(pendingPoll);
            pendingPoll = null;
        }
    }

    private void schedulePoll(long delayMs, int visit) {
        if (destroyed || !isLive(visit)) return;
        cancelPoll();
        int myGen = pollGen.get();
        Runnable task = () -> {
            pendingPoll = null;
            if (!destroyed && pollGen.get() == myGen && isLive(visit)) loadStorage(visit);
        };
        pendingPoll = task;
        mainHandler.postDelayed(task, delayMs);
    }

    private boolean isLive(int visit) { return visible && windowVisible && host.isCatVisible("storage", visit); }
    private void syncScanButton() { summary.syncScanButton(!scanning && !scanTriggering); }
    private void toastIfVisible(int visit, String msg) {
        if (!destroyed && isLive(visit) && msg != null && !msg.isEmpty()) host.toast(msg);
    }

    private boolean submit(ExecutorService ex, Runnable task) {
        if (destroyed) return false;
        try {
            ex.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            /* 页面销毁过程中忽略异步任务 */
            return false;
        }
    }
}
