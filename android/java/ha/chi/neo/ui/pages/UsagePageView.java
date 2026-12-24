package ha.chi.neo.ui.pages;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import ha.chi.neo.ui.model.EnergyModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.net.NativeUsageClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** 原生「用量」整页（对齐 11-usage.js / 09b-quota-brief.js / 10-settings-device.js）。 */
public final class UsagePageView extends FrameLayout implements CenterPageView {
    public static final String SUB_ENERGY = "energy";
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    final CenterPageHost host;
    final Handler mainHandler = new Handler(Looper.getMainLooper());
    final UsagePageViews views;
    private final ScrollView scrollView;
    private final PageShellKit.PageWrap pageWrap;
    private final UsagePageLoader loader;
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> {
        Thread th = new Thread(r, "hachineo-usage-page");
        th.setDaemon(true);
        return th;
    });
    private final AtomicInteger enGen = new AtomicInteger(0);
    private final EnergyFocusTracker energyFocus = new EnergyFocusTracker();

    NativeTheme theme;
    EnergyModels.EnergySystemStats sysStats;
    EnergyModels.EnergyReport todayEnergy;
    EnergyModels.EnergyReport detailEnergy;
    String todayEnErr = "";
    String detailEnErr = "";
    boolean visible;
    volatile boolean destroyed;

    private FormControlsKit.GoldenDialog activeDialog;
    private Runnable pendingEnergyScroll;
    private int insetL;
    private int insetT;
    private int insetR;
    private int insetB;
    private boolean paused;

    public UsagePageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        this.theme = theme;
        this.host = host;

        scrollView = new ScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setClipToPadding(false);
        scrollView.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                cancelEnergyScroll(true);
            }
            return false;
        });

        pageWrap = new PageShellKit.PageWrap(ctx, theme, SkinPageMetrics.PAGE_MAX_W_WIDE_DP);
        scrollView.addView(pageWrap, new FrameLayout.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));

        loader = new UsagePageLoader(this);
        views = new UsagePageViews(ctx, theme, pageWrap.content(), UsagePageHelper.createViewCallbacks(this, loader));
        views.syncStaticCopy(loader.acctBusy, loader.dailyView);
        applyTheme(theme);
    }

    @Override public String pageId() { return "usage"; }
    @Override public View asView() { return this; }

    @Override
    public void onEnter(String sub) {
        if (destroyed) {
            return;
        }
        visible = true;
        paused = false;
        loader.onEnterPrep();
        cancelEnergyScroll(false);
        int visit = energyFocus.onEnter(sub);
        boolean toEnergy = energyFocus.isEnergyTarget();
        if (toEnergy) {
            views.energyCard.ensureDetailOpen();
        } else {
            scrollView.scrollTo(0, 0);
        }
        views.warnSwitch.setChecked(UsagePageHelper.readWarnEnabled(getContext()));
        loader.updateHeader();
        int fv = toEnergy ? visit : 0;
        loader.loadUsage(false, fv);
        loader.loadAccount(false, false, fv);
        loadEnergy(true, fv);
        loader.syncSessions();
        loader.armPoll();
        if (toEnergy) {
            scheduleEnergyScroll(visit, 0);
        }
    }

    @Override
    public void onLeave() {
        visible = false;
        paused = false;
        energyFocus.onLeave();
        cancelEnergyScroll(false);
        dismissDialog();
        loader.onLeaveReset();
        enGen.incrementAndGet();
    }

    @Override
    public void onPause() {
        paused = true;
        cancelEnergyScroll(false);
        loader.pauseTimers();
    }

    @Override
    public void onResume() {
        paused = false;
        if (!visible || destroyed) {
            return;
        }
        if (loader.dayMoved() && loader.usageData != null) {
            loader.renderUsageSections();
        }
        loader.loadUsage(false);
        loader.loadAccount(false);
        loader.armPoll();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) {
            loader.pauseTimers();
        } else if (isActiveVisible()) {
            loader.armPoll();
        }
    }

    @Override
    public boolean onBackPressed() {
        if (activeDialog != null && activeDialog.isShowing()) {
            dismissDialog();
            return true;
        }
        return false;
    }

    @Override
    public void onQuotaSignal() {
        loader.scheduleQuotaRefresh();
    }

    @Override
    public void onStreamEvent(NativeStreamEvent ev) {
        if (ev instanceof NativeStreamEvent.QuotaSignal || ev instanceof NativeStreamEvent.BillingSignal) {
            loader.scheduleQuotaRefresh();
        }
    }

    @Override
    public void onLanguageChanged() {
        if (!destroyed) {
            views.syncStaticCopy(loader.acctBusy, loader.dailyView);
            if (visible) {
                loader.updateHeader();
            }
            loader.renderAll();
        }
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
    public void applyTheme(NativeTheme next) {
        if (next == null) {
            return;
        }
        theme = next;
        setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        pageWrap.applyTheme(next);
        views.applyTheme(next);
        loader.renderAll();
    }

    @Override
    public void destroy() {
        destroyed = true;
        visible = false;
        energyFocus.onLeave();
        cancelEnergyScroll(false);
        loader.disarmPoll();
        mainHandler.removeCallbacksAndMessages(null);
        dismissDialog();
        io.shutdownNow();
    }

    boolean isActiveVisible() {
        return visible && !paused && !destroyed;
    }

    void bindEnergyCard() {
        views.energyCard.bind(
                todayEnergy, todayEnErr, detailEnergy, detailEnErr, sysStats, loader.sysBusy, loader.sysErr);
    }

    void loadEnergy(boolean alsoToday) {
        loadEnergy(alsoToday, 0);
    }

    private void loadEnergy(boolean alsoToday, int focusVisit) {
        if (destroyed) {
            return;
        }
        final String view = views.energyCard.currentView();
        final boolean needDetail = views.energyCard.isDetailOpen();
        final boolean fetchToday = alsoToday || todayEnergy == null;
        if (fetchToday) {
            todayEnErr = "";
        }
        if (needDetail) {
            detailEnErr = "";
            if (detailEnergy != null && !view.equals(detailEnergy.view())) {
                detailEnergy = null;
            }
        }
        bindEnergyCard();
        final int gen = enGen.incrementAndGet();
        final Context appCtx = getContext().getApplicationContext();
        execIo(() -> {
            NativeUsageClient.EnergyPairResult ep = NativeUsageClient.fetchEnergyPair(appCtx, fetchToday, needDetail, view);
            mainHandler.post(() -> {
                if (destroyed || gen != enGen.get()) {
                    return;
                }
                UsagePageHelper.applyEnergyResult(this, view, ep.today(), ep.detail(), focusVisit);
            });
        });
    }

    void onFocusLoadSettled(int visit, int bit) {
        if (energyFocus.onInitialLoadSettled(visit, bit)) {
            scheduleEnergyScroll(visit, 0);
        }
    }

    private void cancelEnergyScroll(boolean userAction) {
        if (userAction) {
            energyFocus.onUserScroll();
        }
        if (pendingEnergyScroll != null) {
            scrollView.removeCallbacks(pendingEnergyScroll);
            pendingEnergyScroll = null;
        }
    }

    private void scheduleEnergyScroll(int visit, int retry) {
        if (!isActiveVisible() || !energyFocus.canScroll(visit)) {
            return;
        }
        cancelEnergyScroll(false);
        final Runnable[] ref = { null };
        ref[0] = () -> {
            if (pendingEnergyScroll == ref[0]) {
                pendingEnergyScroll = null;
            }
            scrollToEnergyNow(visit, retry);
        };
        pendingEnergyScroll = ref[0];
        scrollView.post(ref[0]);
    }

    private void scrollToEnergyNow(int visit, int retry) {
        if (!isActiveVisible() || !energyFocus.canScroll(visit)) {
            return;
        }
        int res = UsagePageViews.scrollToEnergyCard(scrollView, pageWrap, views.energyCard, theme);
        if (res == 0) {
            if (retry < 2) {
                scheduleEnergyScroll(visit, retry + 1);
            }
        } else if (res > 0) {
            energyFocus.markScrollExecuted(visit);
        }
    }

    void showTrackedDialog(FormControlsKit.GoldenDialog d) {
        dismissDialog();
        activeDialog = d;
        d.setOnDismiss(() -> clearDialogIf(d));
        d.show();
    }

    void setActiveDialogAndShow(FormControlsKit.GoldenDialog d) {
        activeDialog = d;
        d.show();
    }

    void clearDialogIf(FormControlsKit.GoldenDialog d) {
        if (activeDialog == d) {
            activeDialog = null;
        }
    }

    void dismissDialog() {
        FormControlsKit.GoldenDialog d = activeDialog;
        activeDialog = null;
        if (d != null) {
            try {
                if (d.isShowing()) {
                    d.dismiss();
                }
            } catch (IllegalArgumentException ignored) {
                /* 窗口已销毁 */
            }
        }
    }

    void execIo(Runnable r) {
        try {
            io.execute(r);
        } catch (RejectedExecutionException ignored) {
            /* 页面销毁后 executor 已关闭 */
        }
    }

    public static boolean isEnergySub(String sub) {
        return sub != null && SUB_ENERGY.equalsIgnoreCase(sub.trim());
    }

    public static int computeRelativeTop(View target, View ancestor) {
        if (target == null || ancestor == null) {
            return -1;
        }
        int top = 0;
        View cur = target;
        while (cur != null && cur != ancestor) {
            top += cur.getTop();
            if (!(cur.getParent() instanceof View)) {
                return -1;
            }
            cur = (View) cur.getParent();
        }
        return cur == ancestor ? top : -1;
    }

    public static int computeScrollTargetY(int relTop, int topGapPx, int contentH, int viewportH) {
        if (relTop < 0) {
            return -1;
        }
        int maxScroll = Math.max(0, contentH - Math.max(0, viewportH));
        return Math.min(Math.max(0, relTop - Math.max(0, topGapPx)), maxScroll);
    }

    /** 按访次消费 `sub = "energy"` 的一次性展开与滚动定位（离页或用户拖动立即失效）。 */
    public static final class EnergyFocusTracker {
        public static final int LOAD_USAGE = 1;
        public static final int LOAD_ACCOUNT = 2;
        public static final int LOAD_ENERGY = 4;
        public static final int LOAD_ALL = 7;

        private int visitSeq;
        private int pendingLoads;
        private boolean energyTarget;
        private boolean scrollActive;
        private boolean userInterrupted;

        public int onEnter(String sub) {
            visitSeq++;
            energyTarget = isEnergySub(sub);
            scrollActive = energyTarget;
            userInterrupted = false;
            pendingLoads = energyTarget ? LOAD_ALL : 0;
            return visitSeq;
        }

        public void onLeave() {
            visitSeq++;
            energyTarget = false;
            scrollActive = false;
            userInterrupted = false;
            pendingLoads = 0;
        }

        public void onUserScroll() {
            userInterrupted = true;
            scrollActive = false;
            pendingLoads = 0;
        }

        public int visitSeq() { return visitSeq; }
        public boolean isEnergyTarget() { return energyTarget; }
        public int pendingLoads() { return pendingLoads; }

        public boolean canScroll(int visit) {
            return visit > 0 && visit == visitSeq && scrollActive && !userInterrupted;
        }

        public boolean onInitialLoadSettled(int visit, int loadBit) {
            if (!canScroll(visit) || (pendingLoads & loadBit) == 0) {
                return false;
            }
            pendingLoads &= ~loadBit;
            return true;
        }

        public void markScrollExecuted(int visit) {
            if (visit == visitSeq && pendingLoads == 0) {
                scrollActive = false;
            }
        }
    }
}
