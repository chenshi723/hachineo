package ha.chi.neo.ui.pages;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SchedRunPolicy;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageDialogs;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** 原生「定时任务」中栏整页（对齐 gateway/web/app/14-projects-sched.js 与 4 皮肤令牌）。 */
public final class SchedPageView extends FrameLayout implements CenterPageView {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long POLL_MS = 5_000L;

    final Context appCtx;
    final CenterPageHost host;
    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService io = Executors.newFixedThreadPool(2, r -> {
        Thread th = new Thread(r, "hachineo-sched-page");
        th.setDaemon(true);
        return th;
    });
    final Set<String> inFlight = new HashSet<>();
    final Set<String> expandedRuns = new HashSet<>();
    final SchedPageActions actions = new SchedPageActions(this);
    private final ScrollView scrollView;
    private final PageShellKit.PageWrap pageWrap;
    private final LinearLayout body;
    private final PageDialogs.Slot dialogSlot = new PageDialogs.Slot();

    NativeTheme theme;
    SchedModels.SchedList schedData;
    SchedModels.TaskDetail taskDetail;
    List<SchedModels.ProjectBrief> projects = List.of();
    boolean projectsLoaded;
    volatile boolean destroyed;
    String curTaskId = "";
    String listFilter = "all";
    String runFilter = "all";
    String listError = "";
    String pendingNewProjectId;
    int openSeq;
    int insetL;
    int insetT;
    int insetR;
    int insetB;
    SchedTaskDialog activeTaskDialog;

    private boolean visible;
    private boolean paused;
    private boolean winVisible = true;
    private PopupWindow activePopup;

    private final Runnable pollTask = () -> {
        if (!canPoll()) {
            return;
        }
        actions.loadList(true);
        if (!curTaskId.isEmpty()) {
            actions.loadDetail(curTaskId, openSeq, true);
        }
        schedulePoll();
    };

    public SchedPageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        this.host = host;
        scrollView = new ScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setClipToPadding(false);
        pageWrap = new PageShellKit.PageWrap(ctx, theme, SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        body = pageWrap.content();
        scrollView.addView(pageWrap, new FrameLayout.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        dialogSlot.attachHost(this);
        applyTheme(theme);
    }

    @Override
    public String pageId() {
        return "sched";
    }

    @Override
    public View asView() {
        return this;
    }

    @Override
    public void onEnter(String sub) {
        if (destroyed) {
            return;
        }
        visible = true;
        paused = false;
        winVisible = !isAttachedToWindow() || getWindowVisibility() == View.VISIBLE;
        pendingNewProjectId = null;
        String target = sub == null ? "" : sub.trim();
        String openNewPid = null;
        if (target.isEmpty() || target.startsWith("new:")) {
            dismissOverlays();
            if (!curTaskId.isEmpty() || taskDetail != null) {
                resetDetail("");
            }
            if (target.startsWith("new:")) {
                String pid = target.substring(4).trim();
                if (pid.isEmpty() || (projectsLoaded && SchedRunPolicy.findProject(projects, pid) != null)) {
                    openNewPid = pid;
                } else {
                    pendingNewProjectId = pid;
                }
            }
        } else if (!target.equals(curTaskId)) {
            dismissOverlays();
            resetDetail(target);
        }
        render();
        updateHeader();
        actions.loadProjects();
        actions.loadList(false);
        if (!curTaskId.isEmpty()) {
            actions.loadDetail(curTaskId, openSeq, false);
        }
        schedulePoll();
        if (openNewPid != null) {
            actions.openTaskDialog(null, null, openNewPid);
        }
    }

    @Override
    public void onLeave() {
        visible = false;
        paused = false;
        pendingNewProjectId = null;
        stopPoll();
        actions.invalidateAll();
        dismissOverlays();
    }

    @Override
    public void onPause() {
        paused = true;
        stopPoll();
        actions.invalidateListAndDetail();
    }

    @Override
    public void onResume() {
        paused = false;
        if (!visible || destroyed) {
            return;
        }
        if (!projectsLoaded) {
            actions.loadProjects();
        }
        actions.loadList(true);
        if (!curTaskId.isEmpty()) {
            actions.loadDetail(curTaskId, openSeq, true);
        }
        schedulePoll();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        winVisible = (visibility == View.VISIBLE);
        if (!winVisible) {
            stopPoll();
            actions.invalidateListAndDetail();
        } else if (canPoll()) {
            schedulePoll();
        }
    }

    @Override
    public boolean onBackPressed() {
        if (activePopup != null && activePopup.isShowing()) {
            dismissPopup();
            return true;
        }
        if (activeTaskDialog != null && activeTaskDialog.isShowing()) {
            activeTaskDialog.dismiss();
            return true;
        }
        if (dialogSlot.onBackPressed()) {
            return true;
        }
        if (!curTaskId.isEmpty()) {
            exitDetail();
            return true;
        }
        return false;
    }

    @Override
    public void applyTheme(NativeTheme next) {
        if (next == null) {
            return;
        }
        theme = next;
        setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        pageWrap.applyTheme(next);
        render();
    }

    @Override
    public void setInsets(int l, int t, int r, int b) {
        int nl = Math.max(0, l);
        int nt = Math.max(0, t);
        int nr = Math.max(0, r);
        int nb = Math.max(0, b);
        if (insetL == nl && insetT == nt && insetR == nr && insetB == nb) {
            return;
        }
        insetL = nl;
        insetT = nt;
        insetR = nr;
        insetB = nb;
        scrollView.setPadding(insetL, insetT, insetR, 0);
        pageWrap.setBottomInset(insetB);
    }

    @Override
    public void onStreamEvent(NativeStreamEvent ev) {
        if (canPoll() && ev instanceof NativeStreamEvent.SchedSignal) {
            actions.loadList(true);
            if (!curTaskId.isEmpty()) {
                actions.loadDetail(curTaskId, openSeq, true);
            }
        }
    }

    @Override
    public void onLanguageChanged() {
        if (!destroyed) {
            render();
            updateHeader();
        }
    }

    @Override
    public void destroy() {
        destroyed = true;
        visible = false;
        paused = false;
        pendingNewProjectId = null;
        stopPoll();
        actions.invalidateAll();
        dismissPopup();
        dialogSlot.destroy();
        dismissTaskDialog();
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
    }

    boolean isVisibleActive() {
        return visible && !destroyed;
    }

    boolean canPoll() {
        return visible && !paused && winVisible && !destroyed;
    }

    private void schedulePoll() {
        stopPoll();
        if (canPoll()) {
            ui.postDelayed(pollTask, POLL_MS);
        }
    }

    private void stopPoll() {
        ui.removeCallbacks(pollTask);
    }

    private void resetDetail(String nextId) {
        curTaskId = nextId;
        openSeq++;
        taskDetail = null;
        expandedRuns.clear();
        actions.resetDetailTracking();
        scrollView.scrollTo(0, 0);
    }

    void enterDetail(String id) {
        pendingNewProjectId = null;
        resetDetail(id);
        render();
        updateHeader();
        actions.loadDetail(id, openSeq, false);
    }

    void exitDetail() {
        resetDetail("");
        render();
        updateHeader();
    }

    void updateHeader() {
        if (!visible || destroyed || host == null) {
            return;
        }
        if (!curTaskId.isEmpty()) {
            SchedModels.SchedTask t = taskDetail != null
                    ? taskDetail.task()
                    : (schedData != null ? schedData.findTask(curTaskId) : null);
            String title = t != null ? t.name() : NativeTheme.t("定时任务");
            String sub = t != null ? NativeSchedClient.freqText(t.freq()) : "";
            host.setPageHeader("sched", title, sub);
            return;
        }
        host.setPageHeader("sched", NativeTheme.t("定时任务"), SchedUiKit.formatListSubtitle(schedData));
    }

    void render() {
        if (destroyed || theme == null) {
            return;
        }
        body.removeAllViews();
        if (!curTaskId.isEmpty()) {
            SchedPageDetailHelper.renderDetail(getContext(), this, body);
        } else {
            SchedPageListHelper.renderList(getContext(), this, body);
        }
        syncTaskDialog();
    }

    boolean isTaskRunning(String id) {
        return SchedRunPolicy.isTaskRunning(schedData, taskDetail, id);
    }

    SchedRunPolicy.RunPermission evalManualRun(SchedModels.SchedTask t, boolean trial) {
        String id = t != null ? t.id() : "";
        boolean sv = activeTaskDialog != null && activeTaskDialog.isSavingFor(id);
        return SchedRunPolicy.evaluateManualRun(
                t, isTaskRunning(id), inFlight.contains("run:" + id), inFlight.contains("del:" + id), sv, false, trial);
    }

    void syncTaskDialog() {
        if (activeTaskDialog != null) {
            activeTaskDialog.syncActionButtons();
        }
    }

    void showTrackedDialog(FormControlsKit.GoldenDialog dlg) {
        dialogSlot.showTracked(getContext(), dlg);
    }

    void showConfirmDialog(
            String title, String bodyText, String confirmLabel, boolean danger, Runnable onConfirm, Runnable onCancel) {
        dialogSlot.confirm(getContext(), theme, title, bodyText, confirmLabel, danger, onConfirm, onCancel);
    }

    void toast(String msg) {
        if (host != null && msg != null && !msg.isEmpty()) {
            host.toast(msg);
        }
    }

    void runIo(Runnable task, Runnable onReject) {
        if (destroyed || io.isShutdown()) {
            if (onReject != null) {
                onReject.run();
            }
            return;
        }
        try {
            io.execute(task);
        } catch (RejectedExecutionException ignored) {
            /* 页面销毁后已关闭 */
            if (onReject != null) {
                onReject.run();
            }
        }
    }

    void postUi(Runnable r) {
        ui.post(() -> {
            if (!destroyed) {
                r.run();
            }
        });
    }

    void openPopup(View anchor, List<SchedUiKit.MenuOpt> items) {
        dismissPopup();
        PopupWindow p = SchedUiKit.showMenuPopup(anchor, theme, items);
        if (p != null) {
            activePopup = p;
            p.setOnDismissListener(() -> {
                if (activePopup == p) {
                    activePopup = null;
                }
            });
        }
    }

    private void dismissPopup() {
        PopupWindow p = activePopup;
        activePopup = null;
        if (p != null) {
            try {
                if (p.isShowing()) {
                    p.dismiss();
                }
            } catch (IllegalArgumentException ignored) {
                /* teardown */
            }
        }
    }

    void dismissTaskDialog() {
        SchedTaskDialog d = activeTaskDialog;
        activeTaskDialog = null;
        if (d != null) {
            d.dismiss();
        }
    }

    private void dismissOverlays() {
        dismissPopup();
        dialogSlot.dismiss();
        dismissTaskDialog();
    }
}
