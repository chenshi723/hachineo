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

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsDeviceModels.DeviceToolsStatus;
import ha.chi.neo.ui.model.SettingsDeviceModels.NotifyStatus;
import ha.chi.neo.ui.net.ParallelNet;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageDialogs;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 原生设置「设备与权限」分类页（catId = "device"）：Shizuku 提权、通知、工作岛与 13 项设备工具。 */
public final class DeviceSettingsPane extends FrameLayout implements SettingsCatPane {
    private static final String CAT_ID = "device";
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long GRANT_POLL_WINDOW_MS = 60_000L;
    private static final long GRANT_POLL_STEP_MS = 1_500L;
    private static final long RETRY_POLL_MS = 2_000L;

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService statusIo = ParallelNet.newBoundedDaemonPool("hachineo-set-dev-io", 3);
    private final ExecutorService actionIo = DeviceSettingsHelper.daemonIo("hachineo-set-dev-act");
    private final ScrollView scrollView;
    private final TextView headingView;
    private final DeviceShizukuCard shizukuCard;
    private final DeviceWorkIslandCard islandCard;
    private final DeviceSettingsHelper.NotifyViews notifyViews;
    private final DeviceSettingsHelper.DevToolsViews devViews;
    private final List<View> dividers = new ArrayList<>();
    private final AtomicInteger notifySeq = new AtomicInteger(0), notifyPollGen = new AtomicInteger(0);
    private final AtomicInteger devSeq = new AtomicInteger(0), devSetSeq = new AtomicInteger(0), devPollGen = new AtomicInteger(0);
    private NativeTheme theme;
    private NotifyStatus notifyStatus;
    private DeviceToolsStatus lastDev;
    private boolean notifyDoneBusy, notifyAskBusy, paneAttached, windowVisible = true, grantWasOn;
    private volatile boolean destroyed;
    private int activeVisit, leaveGen, grantLeaveGen = -1;
    private long grantDeadlineMs;
    private String grantWasMode = "";
    private Runnable pendingNotifyPoll, pendingDevPoll;
    private final PageDialogs.Slot dialogSlot = new PageDialogs.Slot();

    public DeviceSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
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
        LinearLayout wrap = DeviceShizukuCard.vBox(ctx);
        wrap.setClipChildren(false);
        wrap.setClipToPadding(false);
        wrap.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(28));
        headingView = DeviceShizukuCard.makeTv(ctx, theme, 17f, true, theme.fg);
        wrap.addView(headingView, DeviceShizukuCard.lp(MP, WC, 0, 0, 0, theme.dp(10)));

        shizukuCard = new DeviceShizukuCard(ctx, theme, host, new DeviceShizukuCard.Callbacks() {
            @Override public int activeVisit() { return activeVisit; }
            @Override public boolean isVisible(int visit) { return isPaneVisible(visit); }
            @Override public boolean execStatusIo(Runnable task) { return submit(statusIo, task); }
            @Override public boolean execActionIo(Runnable task) { return submit(actionIo, task); }
            @Override public void showConfirm(String t, String b, String ok, Runnable onOk, Runnable onCan) { showConfirmDialog(t, b, ok, onOk, onCan); }
            @Override public void toast(int visit, String msg) { toastIfVisible(visit, msg); }
        });
        wrap.addView(shizukuCard, DeviceShizukuCard.lp(MP, WC, 0, 0, 0, theme.dp(12)));

        // Section 2: Notifications Card
        notifyViews = new DeviceSettingsHelper.NotifyViews(
            ctx, theme, dividers,
            () -> loadNotify(activeVisit),
            this::onNotifyToggle,
            () -> openSysSettings(() -> SettingsCoreClient.openNotifySettings(appCtx))
        );
        wrap.addView(notifyViews.card, DeviceShizukuCard.lp(MP, WC, 0, 0, 0, theme.dp(12)));

        // Section 2.5: Built-in Work Island Card
        islandCard = new DeviceWorkIslandCard(ctx, theme, new DeviceWorkIslandCard.Callbacks() {
            @Override public int activeVisit() { return activeVisit; }
            @Override public boolean isVisible(int visit) { return isPaneVisible(visit); }
            @Override public boolean execStatusIo(Runnable task) { return submit(statusIo, task); }
            @Override public boolean execActionIo(Runnable task) { return submit(actionIo, task); }
            @Override public void toast(int visit, String msg) { toastIfVisible(visit, msg); }
        });
        wrap.addView(islandCard, DeviceShizukuCard.lp(MP, WC, 0, 0, 0, theme.dp(12)));

        // Section 3: 13 Device Tools & Accessibility Card
        devViews = new DeviceSettingsHelper.DevToolsViews(
            ctx, theme, dividers,
            c -> sendDevSet(Map.of("on", c), c, false),
            () -> loadDev(activeVisit),
            (key, checked) -> sendDevSet(Map.of("tool", key, "enabled", checked), false, false),
            this::onA11yModeSelected,
            this::saveA11yIdle,
            () -> openSysSettings(() -> SettingsCoreClient.openA11ySettings(appCtx))
        );
        wrap.addView(devViews.card, new LinearLayout.LayoutParams(MP, WC));

        scrollView.addView(wrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        dialogSlot.attachHost(this);
        refreshTexts();
        applyTheme(theme);
    }

    @Override public String catId() { return CAT_ID; }
    @Override public View asView() { return this; }

    @Override
    public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        activeVisit = visitToken;
        paneAttached = true;
        if (!isAttachedToWindow() || getWindowVisibility() == VISIBLE) windowVisible = true;
        DeviceShizukuAux.setPageVisible(getContext(), true);
        scrollView.scrollTo(0, 0);
        stopAllPolling();
        loadAll(visitToken);
    }

    @Override
    public void onLeave() {
        DeviceShizukuAux.setPageVisible(getContext(), false);
        leaveGen++;
        paneAttached = false;
        grantDeadlineMs = 0L;
        shizukuCard.onLeave();
        stopAllPolling();
        dialogSlot.dismiss();
    }

    @Override public void onPause() { stopAllPolling(); }

    @Override
    public void onResume(int visitToken) {
        if (destroyed) return;
        activeVisit = visitToken;
        paneAttached = true;
        if (!isAttachedToWindow() || getWindowVisibility() == VISIBLE) windowVisible = true;
        DeviceShizukuAux.setPageVisible(getContext(), true);
        stopAllPolling();
        loadAll(visitToken);
        if (grantDeadlineMs > SystemClock.uptimeMillis() && grantLeaveGen == leaveGen) {
            startA11yGrantPoll(grantLeaveGen, grantWasOn, grantWasMode, grantDeadlineMs);
        }
    }

    @Override public boolean onBackPressed() { return dialogSlot.onBackPressed(); }

    @Override
    public void onLanguageChanged() {
        refreshTexts();
        shizukuCard.onLanguageChanged();
        islandCard.onLanguageChanged();
        if (notifyStatus != null) notifyViews.render(notifyStatus, notifyDoneBusy, notifyAskBusy);
        if (lastDev != null) devViews.render(lastDev, devViews.isErrVisible());
    }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); windowVisible = getWindowVisibility() == VISIBLE; }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = (visibility == VISIBLE);
        if (!windowVisible) stopAllPolling();
    }

    @Override protected void onDetachedFromWindow() { windowVisible = false; stopAllPolling(); super.onDetachedFromWindow(); }

    @Override
    public void destroy() {
        DeviceShizukuAux.setPageVisible(getContext(), false);
        destroyed = true;
        leaveGen++;
        paneAttached = false;
        windowVisible = false;
        grantDeadlineMs = 0L;
        stopAllPolling();
        dialogSlot.destroy();
        shizukuCard.destroy();
        islandCard.destroy();
        mainHandler.removeCallbacksAndMessages(null);
        statusIo.shutdownNow();
        actionIo.shutdownNow();
    }

    @Override
    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        DeviceShizukuCard.styleTv(headingView, next, 17f, true, next.fg);
        shizukuCard.applyTheme(next);
        islandCard.applyTheme(next);
        notifyViews.applyTheme(next);
        DeviceSettingsHelper.applyDividersTheme(dividers, next);
        devViews.applyTheme(next, lastDev);
    }

    private void refreshTexts() {
        headingView.setText(NativeTheme.t("设备与权限"));
        notifyViews.refreshTexts();
        devViews.refreshTexts();
    }

    private void loadAll(int visit) { shizukuCard.loadStatus(visit); loadNotify(visit); islandCard.loadStatus(visit); loadDev(visit); }

    private void stopAllPolling() {
        shizukuCard.stopPolling();
        islandCard.stopPolling();
        notifyPollGen.incrementAndGet();
        devPollGen.incrementAndGet();
        if (pendingNotifyPoll != null) { mainHandler.removeCallbacks(pendingNotifyPoll); pendingNotifyPoll = null; }
        if (pendingDevPoll != null) { mainHandler.removeCallbacks(pendingDevPoll); pendingDevPoll = null; }
    }

    private void loadNotify(int visit) {
        if (destroyed || !isPaneVisible(visit)) return;
        int mySeq = notifySeq.incrementAndGet();
        submit(statusIo, () -> {
            SettingsCoreClient.NotifyResult res = SettingsCoreClient.fetchNotifyStatus(appCtx);
            mainHandler.post(() -> {
                if (destroyed || mySeq != notifySeq.get() || !isPaneVisible(visit)) return;
                NotifyStatus st = res.status();
                if (st != null && st.isUnsupported()) { notifyStatus = st; notifyViews.card.setVisibility(GONE); return; }
                if (!res.ok() || st == null) {
                    notifyViews.card.setVisibility(VISIBLE);
                    notifyViews.errBox.setVisibility(VISIBLE);
                    if (notifyStatus == null) notifyViews.bodyBox.setVisibility(GONE);
                    notifyViews.errBanner.setBanner("warn", UiCopy.readFailed() + (res.error().isEmpty() ? "" : "：" + res.error()));
                    if (DeviceShizukuAux.isTransientErr(res.error())) scheduleNotifyRetry(visit);
                    return;
                }
                notifyPollGen.incrementAndGet();
                if (pendingNotifyPoll != null) { mainHandler.removeCallbacks(pendingNotifyPoll); pendingNotifyPoll = null; }
                notifyStatus = st;
                notifyViews.render(st, notifyDoneBusy, notifyAskBusy);
            });
        });
    }

    private void onNotifyToggle(String field, boolean checked) {
        boolean isDone = "done".equals(field);
        FormControlsKit.ToggleSwitch sw = isDone ? notifyViews.doneSw : notifyViews.askSw;
        if (isDone ? notifyDoneBusy : notifyAskBusy) return;
        int visit = activeVisit;
        if (isDone) notifyDoneBusy = true; else notifyAskBusy = true;
        sw.setEnabled(false);
        notifySeq.incrementAndGet();
        if (!submit(actionIo, () -> {
            SettingsCoreClient.NotifyResult res = SettingsCoreClient.setNotify(appCtx, Map.of(field, checked));
            mainHandler.post(() -> {
                if (destroyed) return;
                if (isDone) notifyDoneBusy = false; else notifyAskBusy = false;
                if (!res.ok()) {
                    toastIfVisible(visit, UiCopy.saveFailed(res.error().isEmpty() ? UiCopy.saveFailed() : res.error()));
                }
                sw.setEnabled(true);
                if (isPaneVisible(visit)) loadNotify(visit);
            });
        })) {
            if (isDone) notifyDoneBusy = false; else notifyAskBusy = false;
            sw.setEnabled(true);
        }
    }

    private void scheduleNotifyRetry(int visit) {
        int myGen = notifyPollGen.incrementAndGet();
        if (pendingNotifyPoll != null) mainHandler.removeCallbacks(pendingNotifyPoll);
        pendingNotifyPoll = () -> {
            pendingNotifyPoll = null;
            if (!destroyed && notifyPollGen.get() == myGen && isPaneVisible(visit)) loadNotify(visit);
        };
        mainHandler.postDelayed(pendingNotifyPoll, RETRY_POLL_MS);
    }

    private void loadDev(int visit) { loadDev(visit, null); }

    private void loadDev(int visit, Runnable afterDone) {
        if (destroyed || !isPaneVisible(visit)) return;
        int mySeq = devSeq.incrementAndGet();
        submit(statusIo, () -> {
            SettingsCoreClient.DeviceToolsResult res = SettingsCoreClient.fetchDeviceStatus(appCtx);
            mainHandler.post(() -> {
                if (destroyed || mySeq != devSeq.get() || !isPaneVisible(visit)) return;
                DeviceToolsStatus st = res.status();
                if (st != null && st.isUnsupported()) { lastDev = st; devViews.card.setVisibility(GONE); return; }
                if (!res.ok() || st == null) {
                    devViews.card.setVisibility(VISIBLE);
                    devViews.errBox.setVisibility(VISIBLE);
                    if (lastDev == null) devViews.bodyBox.setVisibility(GONE); else devViews.render(lastDev, true);
                    devViews.errBanner.setBanner("warn", UiCopy.readFailed() + (res.error().isEmpty() ? "" : "：" + res.error()));
                    if (DeviceShizukuAux.isTransientErr(res.error())) scheduleDevRetry(visit);
                    return;
                }
                lastDev = st;
                devViews.render(st, false);
                if (grantDeadlineMs > 0L && (st.on() != grantWasOn || !grantWasMode.equals(st.a11y().mode()))) grantDeadlineMs = 0L;
                if (!st.message().isEmpty()) toastIfVisible(visit, st.message());
                if (afterDone != null) afterDone.run();
            });
        });
    }

    private void onA11yModeSelected(String mode) {
        if (lastDev == null || !lastDev.on()) {
            devViews.a11ySeg.setSelected(lastDev != null ? lastDev.a11y().mode() : "off");
            return;
        }
        String norm = SettingsDeviceModels.normalizeA11yMode(mode);
        if (!norm.equals(lastDev.a11y().mode())) sendDevSet(Map.of("a11y", norm), false, true);
    }

    private void saveA11yIdle() {
        int clamped = DeviceSettingsHelper.clampIdleMinutes(devViews.a11yIdleInput.getText());
        devViews.a11yIdleInput.setText(String.valueOf(clamped));
        devViews.a11yIdleInput.clearFocus();
        sendDevSet(Map.of("idle", clamped), false, false);
    }

    private void sendDevSet(Map<String, Object> patch, boolean isMasterOn, boolean isA11yChange) {
        int lGen = leaveGen, mySetSeq = devSetSeq.incrementAndGet();
        devSeq.incrementAndGet();
        grantDeadlineMs = 0L;
        Map<String, Object> req = DeviceShizukuAux.withDevSetTicket(getContext(), patch, isMasterOn, isA11yChange);
        submit(actionIo, () -> {
            SettingsCoreClient.DeviceToolsResult res = SettingsCoreClient.setDeviceTools(appCtx, req);
            mainHandler.post(() -> {
                if (destroyed || lGen != leaveGen || !paneAttached || mySetSeq != devSetSeq.get()) return;
                int curVisit = activeVisit;
                if (!res.ok() || res.status() == null) {
                    toastIfVisible(curVisit, res.error().isEmpty() ? UiCopy.saveFailed() : res.error());
                    if (isPaneVisible(curVisit)) loadDev(curVisit);
                    return;
                }
                DeviceToolsStatus st = res.status();
                lastDev = st;
                devViews.render(st, false);
                if (!st.message().isEmpty()) {
                    toastIfVisible(curVisit, st.message());
                    if (isMasterOn || isA11yChange) {
                        startA11yGrantPoll(lGen, st.on(), st.a11y().mode(), SystemClock.uptimeMillis() + GRANT_POLL_WINDOW_MS);
                    }
                }
            });
        });
    }

    private void startA11yGrantPoll(int lGen, boolean wasOn, String wasMode, long deadlineMs) {
        if (destroyed || lGen != leaveGen || !paneAttached) return;
        grantLeaveGen = lGen; grantWasOn = wasOn; grantWasMode = wasMode == null ? "" : wasMode; grantDeadlineMs = deadlineMs;
        int myGen = devPollGen.incrementAndGet();
        if (pendingDevPoll != null) mainHandler.removeCallbacks(pendingDevPoll);
        scheduleA11yGrantTick(myGen, lGen, wasOn, grantWasMode, deadlineMs);
    }

    private void scheduleA11yGrantTick(int myGen, int lGen, boolean wasOn, String wasMode, long deadlineMs) {
        if (destroyed || lGen != leaveGen || !paneAttached || devPollGen.get() != myGen || grantDeadlineMs <= 0L || SystemClock.uptimeMillis() >= deadlineMs) return;
        pendingDevPoll = () -> {
            pendingDevPoll = null;
            if (destroyed || lGen != leaveGen || !paneAttached || devPollGen.get() != myGen || grantDeadlineMs <= 0L) return;
            int curVisit = activeVisit;
            if (!isPaneVisible(curVisit)) return;
            loadDev(curVisit, () -> {
                if (!destroyed && lGen == leaveGen && paneAttached && devPollGen.get() == myGen && grantDeadlineMs > 0L
                        && isPaneVisible(activeVisit) && lastDev != null && lastDev.on() == wasOn
                        && wasMode.equals(lastDev.a11y().mode()) && SystemClock.uptimeMillis() < deadlineMs) {
                    scheduleA11yGrantTick(myGen, lGen, wasOn, wasMode, deadlineMs);
                }
            });
        };
        mainHandler.postDelayed(pendingDevPoll, GRANT_POLL_STEP_MS);
    }

    private void scheduleDevRetry(int visit) {
        int myGen = devPollGen.incrementAndGet();
        if (pendingDevPoll != null) mainHandler.removeCallbacks(pendingDevPoll);
        pendingDevPoll = () -> {
            pendingDevPoll = null;
            if (!destroyed && devPollGen.get() == myGen && isPaneVisible(visit)) loadDev(visit);
        };
        mainHandler.postDelayed(pendingDevPoll, RETRY_POLL_MS);
    }

    private void openSysSettings(Supplier<SettingsCoreClient.OpResult> call) {
        int visit = activeVisit;
        submit(actionIo, () -> {
            SettingsCoreClient.OpResult r = call.get();
            if (!r.ok()) {
                mainHandler.post(() -> toastIfVisible(visit, UiCopy.opFailed(r.message().isEmpty() ? "?" : r.message())));
            }
        });
    }

    private void showConfirmDialog(String title, String bodyText, String okLabel, Runnable onOk, Runnable onCancel) {
        dialogSlot.confirm(getContext(), theme, title, bodyText, okLabel, false, 0, onOk, onCancel);
    }

    private boolean isPaneVisible(int visit) { return !destroyed && windowVisible && host != null && host.isCatVisible(CAT_ID, visit); }
    private void toastIfVisible(int visit, String msg) { if (isPaneVisible(visit) && msg != null && !msg.isEmpty()) host.toast(msg); }

    private boolean submit(ExecutorService ex, Runnable task) {
        if (destroyed) return false;
        try { ex.execute(task); return true; }
        catch (RejectedExecutionException ignored) { /* 销毁过程中忽略异步任务 */ return false; }
    }
}
