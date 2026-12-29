package ha.chi.neo.ui.settings;

import android.content.Context;
import android.os.Handler;
import android.view.View;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** 「后台与并行」页的执行方式区块与网关重启轮询控制器。 */
final class RunSettingsExecHelper {
    interface Host {
        int activeVisit();
        boolean isDestroyed();
        boolean isRunVisible(int visit);
        void onDataMutated(String path);
        void toast(String msg);
        void toastIfVisible(int visit, String msg);
        void reloadAll(int visit);
        void showConfirm(String title, String bodyText, String okLabel, Runnable onOk, Runnable onCancel);
        boolean submitIo(Runnable task);
    }

    private final Context appCtx;
    private final Handler mainHandler;
    private final ExecutorService pollIo;
    private final Host execHost;
    private final FormControlsKit.SettingBlock execBlock;
    private final FormControlsKit.SegmentedBar execSeg;
    private final TextView execNowView;
    private final AtomicInteger pollGen = new AtomicInteger(0);
    private final AtomicInteger execSeq = new AtomicInteger(0);
    private final AtomicInteger execInFlight = new AtomicInteger(0);
    private NativeTheme theme;
    private SettingsDeviceModels.ExecModeStatus execStatus = SettingsDeviceModels.ExecModeStatus.EMPTY;
    private volatile Future<?> restartPollFuture;

    RunSettingsExecHelper(
            Context ctx, Context appCtx, NativeTheme theme, Handler mainHandler, ExecutorService pollIo, Host execHost) {
        this.appCtx = appCtx;
        this.theme = theme;
        this.mainHandler = mainHandler;
        this.pollIo = pollIo;
        this.execHost = execHost;

        execBlock = new FormControlsKit.SettingBlock(ctx, theme, "", "");
        execBlock.headerRow().setClampDescription(true);
        execSeg = new FormControlsKit.SegmentedBar(ctx, theme);
        execSeg.setOnSelect(this::onExecModeSelected);
        execBlock.headerRow().setControl(execSeg);
        execNowView = RunSettingsHelper.makeTv(ctx, theme, 12.5f, false, theme.fgSub);
        execNowView.setVisibility(View.GONE);
        execBlock.addBodyView(RunSettingsHelper.withMargins(execNowView, 0, theme.dp(2), 0, 0));
    }

    FormControlsKit.SettingBlock view() { return execBlock; }
    int currentSeq() { return execSeq.get(); }

    void applyTheme(NativeTheme next) {
        theme = next;
        execBlock.applyTheme(next);
        execSeg.applyTheme(next);
        RunSettingsHelper.styleTv(execNowView, next, 12.5f, false, execStatus.ldsoMismatch() ? next.warnColor : next.fgSub);
    }

    void refreshTexts() {
        execBlock.headerRow().setTitle(NativeTheme.t("执行方式"));
        execBlock.headerRow().setDescription(NativeTheme.t("自动按安装包选择：targetSdk 28 默认直接执行，targetSdk 36 经系统加载器运行（重启网关生效）。"));
        execSeg.setOptions(
            new String[] { "auto", "direct", "loader" },
            new String[] { NativeTheme.t("自动"), NativeTheme.t("直接执行"), NativeTheme.t("经加载器") });
    }

    void onLoaded(SettingsCoreClient.ExecModeResult er, int seqSnapshot) {
        if (er.ok() && er.status() != null && execInFlight.get() == 0 && seqSnapshot == execSeq.get()) {
            execStatus = er.status();
            paint();
        }
    }

    void paint() {
        execSeg.setSelected(execStatus.pref());
        execSeg.setOptionEnabled("direct", !execStatus.directDisabled());
        if (!execStatus.supported() && execStatus.pid() <= 0L) {
            execNowView.setVisibility(View.GONE);
            return;
        }
        String text = NativeTheme.f("现在是：{0}", NativeTheme.t("loader".equals(execStatus.active()) ? "经加载器" : "直接执行"));
        if (execStatus.ldsoMismatch()) {
            text += " · " + NativeTheme.t("安装包里的 glibc 加载器和工具包里的不是同一版，经加载器暂时用不了：先更新工具包");
        }
        execNowView.setText(text);
        execNowView.setTextColor(execStatus.ldsoMismatch() ? theme.warnColor : theme.fgSub);
        execNowView.setVisibility(View.VISIBLE);
    }

    void cancelRestartPoll() {
        pollGen.incrementAndGet();
        Future<?> f = restartPollFuture;
        restartPollFuture = null;
        if (f != null) f.cancel(true);
    }

    private void onExecModeSelected(String mode) {
        if (mode == null) return;
        if ("direct".equals(mode) && execStatus.directDisabled()) {
            execSeg.setSelected(execStatus.pref());
            execHost.toast(NativeTheme.f("这个版本（targetSdk {0}）只能经加载器运行，不能切到直接执行", execStatus.targetSdk()));
            return;
        }
        if (mode.equals(execStatus.pref()) && execInFlight.get() == 0) return;
        int mySeq = execSeq.incrementAndGet();
        int visit = execHost.activeVisit();
        execInFlight.incrementAndGet();
        if (!execHost.submitIo(() -> {
            SettingsCoreClient.ExecModeResult res = SettingsCoreClient.setExecMode(appCtx, mode);
            mainHandler.post(() -> {
                if (execHost.isDestroyed()) return;
                execInFlight.decrementAndGet();
                if (mySeq != execSeq.get()) return;
                if (!res.ok()) {
                    paint();
                    execHost.toastIfVisible(visit, res.error().isEmpty() ? UiCopy.saveFailed() : res.error());
                    return;
                }
                if (res.status() != null) execStatus = RunSettingsHelper.mergeExecStatus(execStatus, res.status());
                paint();
                execHost.onDataMutated("/api/exec-mode");
                if (execHost.isRunVisible(visit)) {
                    execHost.showConfirm(NativeTheme.t("执行方式"),
                        NativeTheme.t("执行方式已保存。现在重启网关让它生效吗？打开的终端会断开。"),
                        UiCopy.confirm(), () -> startRestartAndPoll(visit, execStatus.pid()), null);
                }
            });
        })) {
            execInFlight.decrementAndGet();
        }
    }

    private void startRestartAndPoll(int visit, long oldPid) {
        cancelRestartPoll();
        int myPoll = pollGen.get();
        if (execHost.isDestroyed()) return;
        try {
            restartPollFuture = pollIo.submit(() -> {
                long basePid = oldPid;
                if (basePid <= 0L) {
                    SettingsCoreClient.ExecModeResult cur = SettingsCoreClient.fetchExecMode(appCtx);
                    if (execHost.isDestroyed() || pollGen.get() != myPoll) return;
                    if (cur.ok() && cur.status() != null && cur.status().pid() > 0L) basePid = cur.status().pid();
                }
                SettingsCoreClient.OpResult rr = SettingsCoreClient.restartExecMode(appCtx);
                if (execHost.isDestroyed() || pollGen.get() != myPoll) return;
                if (!rr.ok()) {
                    mainHandler.post(() -> {
                        execHost.toastIfVisible(visit, rr.message().isEmpty() ? UiCopy.opFailed() : rr.message());
                        execHost.reloadAll(visit);
                    });
                    return;
                }
                mainHandler.post(() -> execHost.toastIfVisible(visit, NativeTheme.t("网关重启中…")));
                SettingsCoreClient.ExecModeResult polled = SettingsCoreClient.pollExecModeRestart(appCtx, basePid, 40, 750L);
                if (execHost.isDestroyed() || pollGen.get() != myPoll) return;
                SettingsCoreClient.ExecModeResult latest = polled.ok() ? polled : SettingsCoreClient.fetchExecMode(appCtx);
                if (execHost.isDestroyed() || pollGen.get() != myPoll) return;
                mainHandler.post(() -> {
                    if (!execHost.isDestroyed() && pollGen.get() == myPoll && execHost.isRunVisible(visit)
                            && latest.ok() && latest.status() != null) {
                        execStatus = latest.status();
                        paint();
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
            /* 销毁过程中忽略重启轮询 */
        }
    }
}
