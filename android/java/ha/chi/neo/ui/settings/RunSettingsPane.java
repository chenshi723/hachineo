package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** 原生设置「后台与并行」分类页（catId = "run"）：厂商防冻结引导、并行会话、执行方式与重启轮询、cc-mem 内存管家。 */
public final class RunSettingsPane extends FrameLayout implements SettingsCatPane {
    private static final int MP = RunSettingsHelper.MP;
    private static final int WC = RunSettingsHelper.WC;

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = RunSettingsHelper.daemonIo("hachineo-set-run");
    private final ExecutorService pollIo = RunSettingsHelper.daemonIo("hachineo-set-run-poll");
    private final ExecutorService memIo = RunSettingsHelper.daemonIo("hachineo-set-run-mem");
    private final ScrollView scrollView;
    private final RunSettingsHelper.BgFreezeCard bgFreezeCard;
    private final PageShellKit.CardList mainCard;
    private final FormControlsKit.SettingRow parallelRow;
    private final FormControlsKit.SegmentedBar parallelSeg;
    private final LinearLayout parallelCustomRow;
    private final EditText parallelInput;
    private final GradientDrawable parallelInputBg = new GradientDrawable();
    private final TextView headingView, parallelSaveBtn;
    private final RunSettingsExecHelper execSection;
    private final RunSettingsMemHelper memSection;
    private final AtomicInteger saveGen = new AtomicInteger(0), pendingSaves = new AtomicInteger(0);
    private final AtomicInteger parallelGen = new AtomicInteger(0), memSeq = new AtomicInteger(0);
    private NativeTheme theme;
    private SettingsDeviceModels.CoreSettings settings = SettingsDeviceModels.CoreSettings.DEFAULT;
    private SettingsDeviceModels.BgFreezeGuide frozenGuide = SettingsDeviceModels.BgFreezeGuide.NONE;
    private boolean parallelCustomOpen, parallelFocused;
    private volatile boolean destroyed;
    private int activeVisit;
    private FormControlsKit.GoldenDialog confirmDialog;

    public RunSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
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

        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setClipChildren(false);
        wrap.setClipToPadding(false);
        wrap.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(28));
        headingView = RunSettingsHelper.makeTv(ctx, theme, 17f, true, theme.fg);
        wrap.addView(headingView, RunSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(10)));

        bgFreezeCard = new RunSettingsHelper.BgFreezeCard(ctx, theme, this::onOpenAppSettings, this::onAckFreeze);
        wrap.addView(bgFreezeCard.view(), RunSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(12)));

        mainCard = new PageShellKit.CardList(ctx, theme);
        mainCard.setContentPaddingDp(14, 2);

        LinearLayout parallelCtrl = new LinearLayout(ctx);
        parallelCtrl.setOrientation(LinearLayout.VERTICAL);
        parallelSeg = new FormControlsKit.SegmentedBar(ctx, theme);
        parallelSeg.setOnSelect(this::onParallelSegSelected);
        parallelCtrl.addView(parallelSeg, new LinearLayout.LayoutParams(WC, WC));
        parallelCustomRow = RunSettingsHelper.hRow(ctx);
        parallelCustomRow.setPadding(0, theme.dp(8), 0, 0);
        parallelCustomRow.setVisibility(GONE);
        parallelInput = new EditText(ctx);
        parallelInput.setSingleLine(true);
        parallelInput.setIncludeFontPadding(false);
        parallelInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        parallelInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        parallelInput.setBackground(parallelInputBg);
        parallelInput.setMinimumWidth(theme.dp(72));
        parallelInput.setOnFocusChangeListener((v, f) -> {
            parallelFocused = f;
            RunSettingsHelper.styleInputBg(this.theme, parallelInputBg, f);
        });
        parallelInput.setOnEditorActionListener((v, act, ev) -> {
            if (act != EditorInfo.IME_ACTION_DONE) return false;
            saveCustomParallel();
            return true;
        });
        parallelSaveBtn = RunSettingsHelper.smBtn(ctx, theme, "primary", this::saveCustomParallel);
        parallelCustomRow.addView(parallelInput, RunSettingsHelper.lp(theme.dp(80), WC, 0, 0, theme.dp(8), 0));
        parallelCustomRow.addView(parallelSaveBtn, new LinearLayout.LayoutParams(WC, WC));
        parallelCtrl.addView(parallelCustomRow, new LinearLayout.LayoutParams(WC, WC));
        parallelRow = new FormControlsKit.SettingRow(ctx, theme, "", "", parallelCtrl);
        parallelRow.setClampDescription(true);
        mainCard.addRow(parallelRow);

        execSection = new RunSettingsExecHelper(ctx, appCtx, theme, mainHandler, pollIo, new RunSettingsExecHelper.Host() {
            @Override public int activeVisit() { return activeVisit; }
            @Override public boolean isDestroyed() { return destroyed; }
            @Override public boolean isRunVisible(int visit) { return host.isCatVisible("run", visit); }
            @Override public void onDataMutated(String path) { host.onDataMutated(path); }
            @Override public void toast(String msg) { host.toast(msg); }
            @Override public void toastIfVisible(int visit, String msg) { RunSettingsPane.this.toastIfVisible(visit, msg); }
            @Override public void reloadAll(int visit) { loadAll(visit); }
            @Override public void showConfirm(String t, String b, String ok, Runnable onOk, Runnable onCancel) {
                showConfirmDialog(t, b, ok, onOk, onCancel);
            }
            @Override public boolean submitIo(Runnable task) { return submit(io, task); }
        });
        mainCard.addRow(execSection.view());

        memSection = new RunSettingsMemHelper(ctx, appCtx, theme, mainHandler, new RunSettingsMemHelper.Host() {
            @Override public int activeVisit() { return activeVisit; }
            @Override public boolean isDestroyed() { return destroyed; }
            @Override public void showConfirm(String t, String b, String ok, Runnable onOk, Runnable onCancel) {
                showConfirmDialog(t, b, ok, onOk, onCancel);
            }
            @Override public void saveMemGuard(Map<String, Object> patch, Runnable onOk, Runnable onRevert) {
                RunSettingsPane.this.saveMemGuard(patch, onOk, onRevert);
            }
            @Override public void toastIfVisible(int visit, String msg) { RunSettingsPane.this.toastIfVisible(visit, msg); }
            @Override public boolean submitMem(Runnable task) { return submit(memIo, task); }
        });
        mainCard.addRow(memSection.view());

        wrap.addView(mainCard, new LinearLayout.LayoutParams(MP, WC));
        scrollView.addView(wrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        refreshTexts();
        paintParallel();
        execSection.paint();
        memSection.bind(settings.memGuard());
        applyTheme(theme);
    }

    @Override public String catId() { return "run"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        activeVisit = visitToken;
        scrollView.scrollTo(0, 0);
        memSection.onEnter();
        loadAll(visitToken);
    }
    @Override public void onLeave() { execSection.cancelRestartPoll(); dismissDialog(); }
    @Override public void onPause() { execSection.cancelRestartPoll(); }
    @Override public void onResume(int visitToken) {
        if (destroyed) return;
        activeVisit = visitToken;
        loadAll(visitToken);
    }
    @Override public boolean onBackPressed() {
        if (confirmDialog != null && confirmDialog.isShowing()) {
            confirmDialog.dismiss();
            return true;
        }
        return false;
    }
    @Override public void onLanguageChanged() {
        refreshTexts();
        bgFreezeCard.render(frozenGuide);
        paintParallel();
        execSection.paint();
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) execSection.cancelRestartPoll();
    }
    @Override protected void onDetachedFromWindow() {
        execSection.cancelRestartPoll();
        super.onDetachedFromWindow();
    }
    @Override public void destroy() {
        destroyed = true;
        execSection.cancelRestartPoll();
        dismissDialog();
        mainHandler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        pollIo.shutdownNow();
        memIo.shutdownNow();
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        RunSettingsHelper.styleTv(headingView, next, 17f, true, next.fg);
        bgFreezeCard.applyTheme(next, frozenGuide);
        mainCard.applyTheme(next);
        parallelRow.applyTheme(next);
        parallelSeg.applyTheme(next);
        execSection.applyTheme(next);
        memSection.applyTheme(next);
        RunSettingsHelper.styleEditText(parallelInput, next, parallelInputBg, parallelFocused);
        PageShellKit.StyledButton.styleButton(parallelSaveBtn, next, "primary", true);
    }

    private void refreshTexts() {
        headingView.setText(NativeTheme.t("后台与并行"));
        bgFreezeCard.refreshTexts();
        parallelRow.setTitle(NativeTheme.t("最多同时跑几个会话"));
        parallelRow.setDescription(NativeTheme.t("不同会话可并行运行（每个约占数百 MB 内存；设为 1 则串行）。"));
        parallelSeg.setOptions(new String[] { "1", "2", "3", "4", "__more" }, new String[] { "1", "2", "3", "4", NativeTheme.t("更多") });
        parallelSaveBtn.setText(NativeTheme.t("保存"));
        execSection.refreshTexts();
        memSection.refreshTexts();
    }

    private void loadAll(int visit) {
        submitIo(() -> {
            int gen = saveGen.get();
            int eSeq = execSection.currentSeq();
            SettingsCoreClient.RunPaneBundle b = SettingsCoreClient.fetchRunPaneBundle(appCtx);
            SettingsCoreClient.SettingsResult sr = b.settings();
            SettingsCoreClient.ExecModeResult er = b.execMode();
            SettingsCoreClient.PrivStatusResult pr = b.privStatus();
            if (destroyed) return;
            mainHandler.post(() -> {
                if (destroyed || !host.isCatVisible("run", visit)) return;
                if (sr.ok() && sr.settings() != null && pendingSaves.get() == 0 && gen == saveGen.get()) {
                    settings = sr.settings();
                    paintParallel();
                    memSection.bind(settings.memGuard());
                }
                execSection.onLoaded(er, eSeq);
                if (pr.ok() && pr.status() != null) {
                    frozenGuide = pr.status().frozen();
                    bgFreezeCard.render(frozenGuide);
                }
            });
        });
    }

    private void onOpenAppSettings() {
        int visit = activeVisit;
        submitIo(() -> {
            SettingsCoreClient.OpResult r = SettingsCoreClient.openAppSettings(appCtx);
            if (!r.ok()) mainHandler.post(() -> toastIfVisible(visit, NativeTheme.f("操作失败：{0}", r.message().isEmpty() ? "?" : r.message())));
        });
    }

    private void onAckFreeze() {
        int visit = activeVisit;
        bgFreezeCard.setAckEnabled(false);
        submitIo(() -> {
            SettingsCoreClient.PrivStatusResult r = SettingsCoreClient.ackFreeze(appCtx);
            mainHandler.post(() -> {
                if (destroyed) return;
                bgFreezeCard.setAckEnabled(true);
                if (r.ok()) {
                    frozenGuide = r.status() != null ? r.status().frozen() : SettingsDeviceModels.BgFreezeGuide.NONE;
                    bgFreezeCard.render(frozenGuide);
                } else {
                    toastIfVisible(visit, NativeTheme.f("操作失败：{0}", r.error().isEmpty() ? "?" : r.error()));
                }
            });
        });
    }

    private void paintParallel() {
        int v = Math.max(1, settings.maxParallel());
        boolean preset = v >= 1 && v <= 4;
        parallelSeg.setSelected(preset && !parallelCustomOpen ? String.valueOf(v) : "__more");
        parallelCustomRow.setVisibility(preset && !parallelCustomOpen ? GONE : VISIBLE);
        if (!parallelInput.hasFocus()) parallelInput.setText(String.valueOf(v));
    }

    private void onParallelSegSelected(String id) {
        if ("__more".equals(id)) {
            parallelCustomOpen = true;
            parallelCustomRow.setVisibility(VISIBLE);
            parallelInput.setText(String.valueOf(Math.max(1, settings.maxParallel())));
            parallelInput.requestFocus();
            return;
        }
        parallelCustomOpen = false;
        try {
            saveMaxParallel(Integer.parseInt(id));
        } catch (NumberFormatException ignored) {
            /* 忽略非法选项 ID */
        }
    }

    private void saveCustomParallel() {
        int v;
        try {
            v = Integer.parseInt(parallelInput.getText() == null ? "" : parallelInput.getText().toString().trim());
        } catch (NumberFormatException ignored) {
            /* 非数字输入回退当前值 */
            paintParallel();
            return;
        }
        if (v < 1) {
            paintParallel();
            return;
        }
        v = Math.min(Math.max(1, settings.maxParallelCap()), v);
        parallelCustomOpen = v > 4;
        parallelInput.clearFocus();
        saveMaxParallel(v);
    }

    private void saveMaxParallel(int val) {
        int visit = activeVisit;
        int myGen = parallelGen.incrementAndGet();
        saveGen.incrementAndGet();
        pendingSaves.incrementAndGet();
        submitIo(() -> {
            SettingsCoreClient.SettingsResult res;
            try {
                res = SettingsCoreClient.saveSettings(appCtx, Map.of("maxParallel", val));
            } finally {
                pendingSaves.decrementAndGet();
            }
            mainHandler.post(() -> {
                if (destroyed) return;
                if (res.ok() && res.settings() != null) {
                    settings = res.settings();
                    parallelCustomOpen = settings.maxParallel() > 4;
                    paintParallel();
                    host.onDataMutated("/api/settings");
                    toastIfVisible(visit, NativeTheme.t("已保存"));
                } else {
                    if (parallelGen.get() == myGen) {
                        parallelCustomOpen = settings.maxParallel() > 4;
                        paintParallel();
                    }
                    toastIfVisible(visit, res.error().isEmpty() ? NativeTheme.t("保存失败") : res.error());
                }
            });
        });
    }

    private void saveMemGuard(Map<String, Object> memPatch, Runnable onOk, Runnable onRevert) {
        int mySeq = memSeq.incrementAndGet();
        int visit = activeVisit;
        saveGen.incrementAndGet();
        pendingSaves.incrementAndGet();
        submitIo(() -> {
            SettingsCoreClient.SettingsResult res;
            try {
                res = SettingsCoreClient.saveSettings(appCtx, Map.of("memGuard", memPatch));
            } finally {
                pendingSaves.decrementAndGet();
            }
            mainHandler.post(() -> {
                if (destroyed) return;
                boolean stale = mySeq != memSeq.get();
                if (res.ok() && res.settings() != null) {
                    if (!stale) {
                        settings = res.settings();
                        memSection.bind(settings.memGuard());
                        if (onOk != null) onOk.run();
                    }
                    host.onDataMutated("/api/settings");
                } else {
                    if (!stale && onRevert != null) onRevert.run();
                    if (host.isCatVisible("run", visit)) {
                        memSection.setMemResult("err", "✗ " + (res.error().isEmpty() ? NativeTheme.t("失败") : res.error()));
                    }
                }
            });
        });
    }

    private void showConfirmDialog(String title, String bodyText, String okLabel, Runnable onOk, Runnable onCancel) {
        if (destroyed) return;
        dismissDialog();
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(getContext(), theme, title);
        confirmDialog = dlg;
        final boolean[] confirmed = { false };
        TextView tv = RunSettingsHelper.makeTv(getContext(), theme, 14f, false, theme.fgSub);
        tv.setLineSpacing(theme.dpF(3f), 1f);
        tv.setText(bodyText);
        dlg.body().addView(tv, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(okLabel, "primary", () -> {
            confirmed[0] = true;
            dlg.dismiss();
            if (onOk != null) onOk.run();
        });
        dlg.setOnDismiss(() -> {
            if (confirmDialog == dlg) confirmDialog = null;
            if (!confirmed[0] && onCancel != null) onCancel.run();
        });
        dlg.show();
    }

    private void dismissDialog() {
        if (confirmDialog != null && confirmDialog.isShowing()) confirmDialog.dismiss();
        confirmDialog = null;
    }

    private void toastIfVisible(int visit, String msg) {
        if (!destroyed && host.isCatVisible("run", visit) && msg != null && !msg.isEmpty()) host.toast(msg);
    }

    private void submitIo(Runnable task) { submit(io, task); }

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
}
