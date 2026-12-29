package ha.chi.neo.ui.files;

import android.content.Context;
import android.os.Handler;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** 压缩包异步解压/新建任务的提交、轮询、取消与密码重试控制器。 */
final class WorkspaceArchiveJobCtrl {
    record AsyncRes<T>(T val, String err) {}

    interface Host {
        boolean isDestroyed();
        <T> Future<?> runAsync(Callable<T> work, Consumer<AsyncRes<T>> cb);
        void showJobStrip(String kind, int pct, boolean canCancel);
        void hideJobStrip();
        void setJobCancelEnabled(boolean enabled);
        void showBanner(String kind, String msg, String act, Runnable cb);
        void clearBanner();
        void askExtractPassword(boolean wrong, Consumer<String> onPassword);
        void onJobSucceeded(String kind, String dest);
    }

    private static final int MAX_POLL_FAILS = 6;
    private static final long POLL_MS = 400L;

    private final Context ctx;
    private final Handler main;
    private final WorkspaceArchiveBackend backend;
    private final Host host;

    private String activeJobId = "", activeJobKind = "", activeJobDest = "";
    private boolean cancelling;
    private int pollFails;
    private long pollGen;
    private WorkspaceArchiveModels.ExtractRequest lastExtractReq;
    private Future<?> pollWork;
    private Runnable pollRunnable;

    WorkspaceArchiveJobCtrl(Context ctx, Handler main, WorkspaceArchiveBackend backend, Host host) {
        this.ctx = ctx;
        this.main = main;
        this.backend = backend;
        this.host = host;
    }

    void clearLastExtractReq() { lastExtractReq = null; }

    void startExtractJob(WorkspaceArchiveModels.ExtractRequest req) {
        lastExtractReq = req;
        startJob("extract", req.dest(), () -> backend.startExtract(req));
    }

    void startCreateJob(WorkspaceArchiveModels.CreateRequest req) {
        lastExtractReq = null;
        startJob("create", req.dest(), () -> backend.startCreate(req));
    }

    private void startJob(String kind, String dest, Callable<WorkspaceArchiveBackend.JobStatus> starter) {
        if (host.isDestroyed()) return;
        stopPolling();
        long token = ++pollGen;
        activeJobKind = kind;
        activeJobDest = dest;
        activeJobId = "";
        cancelling = false;
        pollFails = 0;
        host.showJobStrip(kind, 0, false);
        pollWork = host.runAsync(starter, res -> {
            if (host.isDestroyed() || token != pollGen) return;
            if (!res.err().isEmpty() || res.val() == null) {
                hideJobStrip();
                host.showBanner("err", res.err().isEmpty() ? UiCopy.opFailed() : res.err(), null, null);
                return;
            }
            handleJobStatus(res.val(), token);
        });
    }

    private void handleJobStatus(WorkspaceArchiveBackend.JobStatus st, long token) {
        if (host.isDestroyed() || token != pollGen) return;
        if (!st.id().isEmpty()) activeJobId = st.id();
        if (!st.dest().isEmpty()) activeJobDest = st.dest();
        if (st.isRunning()) {
            host.showJobStrip(activeJobKind, st.pct(), !cancelling && !activeJobId.isEmpty());
            schedulePoll(token);
            return;
        }
        hideJobStrip();
        if (st.isDone()) {
            String msg = "extract".equals(activeJobKind)
                ? NativeTheme.f("已解压到 {0}", activeJobDest) : NativeTheme.f("已压缩为 {0}", activeJobDest);
            UiToast.show(ctx, msg);
            host.onJobSucceeded(activeJobKind, activeJobDest);
            return;
        }
        boolean pwErr = st.wrongPassword()
            || "password required".equalsIgnoreCase(st.error())
            || "password_required".equalsIgnoreCase(st.error());
        if (pwErr && "extract".equals(activeJobKind) && lastExtractReq != null) {
            boolean wrong = !lastExtractReq.password().isEmpty() && st.wrongPassword();
            Runnable retry = () -> {
                WorkspaceArchiveModels.ExtractRequest p = lastExtractReq;
                if (p != null) {
                    host.askExtractPassword(wrong, pw -> {
                        host.clearBanner();
                        startExtractJob(new WorkspaceArchiveModels.ExtractRequest(p.path(), p.dest(), p.items(), pw, p.encoding()));
                    });
                }
            };
            host.showBanner(wrong ? "err" : "warn", NativeTheme.t(wrong ? "密码不对，再试一次" : "此压缩包已加密"), NativeTheme.t("输入密码"), retry);
            retry.run();
            return;
        }
        String errText = st.isCancelled() ? UiCopy.cancelled() : (st.error().isEmpty() ? UiCopy.opFailed() : st.error());
        host.showBanner(st.isCancelled() ? "warn" : "err", errText, null, null);
    }

    private void schedulePoll(long token) {
        if (host.isDestroyed() || activeJobId.isEmpty()) return;
        pollRunnable = () -> {
            if (host.isDestroyed() || token != pollGen) return;
            String id = activeJobId;
            pollWork = host.runAsync(() -> backend.pollJob(id), res -> {
                if (host.isDestroyed() || token != pollGen) return;
                if (!res.err().isEmpty() || res.val() == null) {
                    if (++pollFails > MAX_POLL_FAILS) {
                        hideJobStrip();
                        host.showBanner("err", res.err().isEmpty() ? UiCopy.opFailed() : res.err(), null, null);
                    } else schedulePoll(token);
                    return;
                }
                pollFails = 0;
                handleJobStatus(res.val(), token);
            });
        };
        main.postDelayed(pollRunnable, POLL_MS);
    }

    void cancelActiveJob() {
        String id = activeJobId;
        if (host.isDestroyed() || cancelling || id.isEmpty()) return;
        cancelling = true;
        host.setJobCancelEnabled(false);
        host.runAsync(() -> backend.cancelJob(id), res -> {
            if (!host.isDestroyed() && id.equals(activeJobId) && !res.err().isEmpty()) {
                cancelling = false;
                host.setJobCancelEnabled(true);
                UiToast.show(ctx, res.err());
            }
        });
    }

    private void hideJobStrip() {
        stopPolling();
        activeJobId = "";
        cancelling = false;
        host.hideJobStrip();
    }

    void stopPolling() {
        if (pollRunnable != null) { main.removeCallbacks(pollRunnable); pollRunnable = null; }
        if (pollWork != null) { pollWork.cancel(true); pollWork = null; }
    }

    void destroy() { lastExtractReq = null; stopPolling(); }

    static String doneBannerMessage(String kind, String dest) {
        return "extract".equals(kind) ? NativeTheme.f("已解压到 {0}", dest) : NativeTheme.f("已压缩为 {0}", dest);
    }

    static String doneOpenDir(String kind, String dest) {
        return "extract".equals(kind) ? dest : WorkspaceFiles.parent(dest);
    }
}
