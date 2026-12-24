package ha.chi.neo.ui.pages;

import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SchedRunPolicy;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 定时任务新建 / 编辑弹层（自持输入与选单；共用 SchedRunPolicy 运行许可与保存失败恢复）。 */
final class SchedTaskDialog {
    interface Callbacks {
        void onSaved(SchedModels.SchedTask saved, boolean isEdit);
        void onTrialRun(SchedModels.SchedTask task);
        void onToast(String msg);
        void onDismissed();
    }

    final Context ctx;
    final Context appCtx;
    final NativeTheme theme;
    final SchedRunPolicy.FormSession form;
    final List<SchedModels.ProjectBrief> projects;
    final double fxRate;
    final String preservedDeletedProjectId;
    final Set<Integer> freqDays = new TreeSet<>();
    final Handler ui = new Handler(Looper.getMainLooper());

    private final ExecutorService io;
    private final BooleanSupplier runBusySupplier;
    private final Callbacks cb;
    private final FormControlsKit.GoldenDialog dlg;
    private final SchedTaskDialogLoader loader;
    private final Runnable previewTask;

    EditText nameEt;
    EditText promptEt;
    EditText toolsEt;
    EditText quietEt;
    EditText untilCountEt;
    LinearLayout freqBox;
    LinearLayout moreBody;
    LinearLayout quietRow;
    TextView nextTv;
    TextView projBtn;
    TextView provBtn;
    TextView modelBtn;
    TextView effortBtn;
    TextView batBtn;
    TextView costBtn;
    TextView minBtn;
    TextView retryBtn;
    TextView missedBtn;
    TextView notifyBtn;
    TextView costNoteTv;
    TextView subNoteTv;
    TextView untilDateBtn;
    FormControlsKit.SettingRow provRow;
    FormControlsKit.ToggleSwitch wifiSw;
    FormControlsKit.ToggleSwitch chgSw;
    FormControlsKit.ToggleSwitch saveSw;
    FormControlsKit.ToggleSwitch carrySw;

    String projectId;
    String freqKind;
    String freqTime;
    String freqDay;
    String freqFrom;
    String freqTo;
    String freqDate;
    String freqCron;
    int freqHours;
    int condBattery;
    int limitMin;
    int retryCount;
    double limitCost;
    String sessionMode;
    String permMode;
    String providerId;
    String modelId;
    String effortVal;
    String busyMode;
    String missedMode;
    String notifyMode;
    String untilKind;
    String untilDate;
    List<SchedModels.ProviderBrief> allProviders = List.of();
    List<SchedModels.ModelBrief> curModels = List.of();
    List<String> effortLevels = NativeTheme.isCodex()
            ? List.of("low", "medium", "high", "xhigh", "max")
            : List.of("low", "medium", "high", "xhigh");
    boolean moreExpanded;

    private TextView saveBtn;
    private TextView trialBtn;
    private PopupWindow activePopup;
    private Dialog activeSystemPicker;

    SchedTaskDialog(
            Context ctx,
            NativeTheme theme,
            SchedModels.SchedTask editTask,
            SchedModels.SchedTask copySource,
            String presetProjectId,
            List<SchedModels.ProjectBrief> projects,
            double fxRate,
            ExecutorService io,
            BooleanSupplier runBusySupplier,
            Callbacks cb) {
        this.ctx = ctx;
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        boolean isEdit = editTask != null && !editTask.id().isEmpty();
        this.projects = projects == null ? List.of() : projects;
        this.fxRate = fxRate;
        this.io = io;
        this.runBusySupplier = runBusySupplier;
        this.cb = cb;
        this.loader = new SchedTaskDialogLoader(this);
        this.previewTask = loader::runPreviewNow;

        SchedModels.TaskDraft d0 = SchedModels.TaskDraft.fromTask(
                isEdit ? editTask : copySource, NativeSchedClient.tomorrowYmd());
        if (!isEdit && copySource != null) {
            d0 = SchedTaskDialogLoader.copyDraft(d0);
        }

        String presetPid = (!isEdit && copySource == null && presetProjectId != null) ? presetProjectId.trim() : "";
        projectId = !presetPid.isEmpty() ? presetPid : d0.projectId();
        boolean missingProj = isEdit
                && !projectId.isEmpty()
                && SchedRunPolicy.findProject(this.projects, projectId) == null;
        preservedDeletedProjectId = missingProj ? projectId : "";

        freqKind = d0.freq().kind();
        freqTime = d0.freq().time();
        freqDays.addAll(d0.freq().days());
        freqDay = d0.freq().day();
        freqHours = d0.freq().hours();
        freqFrom = d0.freq().from();
        freqTo = d0.freq().to();
        freqDate = d0.freq().date();
        freqCron = d0.freq().cron();
        sessionMode = d0.session();
        permMode = d0.perm();
        providerId = d0.provider();
        modelId = d0.model();
        effortVal = d0.effort();
        loader.initLastModelProv(loader.effProv());
        condBattery = d0.cond().battery();
        busyMode = d0.busy();
        limitCost = d0.limitCost();
        limitMin = d0.limitMin();
        retryCount = d0.retry();
        missedMode = d0.missed();
        notifyMode = d0.notifyMode();
        untilKind = d0.until().kind();
        untilDate = d0.until().date();

        form = new SchedRunPolicy.FormSession(editTask, preservedDeletedProjectId, d0);
        dlg = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.t(isEdit ? "编辑定时任务" : "新建定时任务"));
        SchedTaskDialogSections.buildMainFields(this, dlg.body(), d0);
        SchedTaskMoreSection.buildMoreSection(this, moreBody, d0);

        if (isEdit) {
            trialBtn = dlg.addFooterButton(NativeTheme.t("试跑一次"), "ghost", this::onTrialClick);
            dlg.footer().addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1f));
        }
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        saveBtn = dlg.addFooterButton(NativeTheme.t("保存"), "primary", loader::onSaveClick);

        SchedTaskDialogSections.renderFreqSub(this);
        form.setInitialDraft(loader.collectDraft());
        syncActionButtons();
        dlg.setOnDismiss(this::onDismissed);
        schedulePreview();
        loader.loadInitialModels();
    }

    void show() {
        dlg.show();
    }

    boolean isShowing() {
        return dlg.isShowing();
    }

    boolean isSavingFor(String id) {
        return form.isSaving() && form.isEdit() && id != null && id.equals(form.editingTask().id());
    }

    void dismiss() {
        closePopup();
        if (dlg.isShowing()) {
            dlg.dismiss();
        }
    }

    void syncActionButtons() {
        boolean sv = form.isSaving();
        if (saveBtn != null) {
            saveBtn.setEnabled(!sv);
            saveBtn.setAlpha(sv ? 0.5f : 1f);
        }
        if (trialBtn != null) {
            boolean b = evaluateTrialRun().busyBlocked();
            trialBtn.setEnabled(!b);
            trialBtn.setAlpha(b ? 0.45f : 1f);
        }
    }

    private SchedRunPolicy.RunPermission evaluateTrialRun() {
        boolean busy = runBusySupplier != null && runBusySupplier.getAsBoolean();
        return form.evaluateTrialRun(loader.collectDraft(), busy);
    }

    private void onDismissed() {
        form.markClosed();
        loader.cancelPending();
        ui.removeCallbacks(previewTask);
        closePopup();
        if (cb != null) {
            cb.onDismissed();
        }
    }

    void schedulePreview() {
        if (!form.isClosed()) {
            ui.removeCallbacks(previewTask);
            ui.postDelayed(previewTask, 250L);
        }
    }

    private void onTrialClick() {
        SchedRunPolicy.RunPermission rp = evaluateTrialRun();
        if (!rp.allowed()) {
            if (!rp.reasonKey().isEmpty()) {
                toast(NativeTheme.t(rp.reasonKey()));
            }
            syncActionButtons();
            return;
        }
        if (cb != null) {
            cb.onTrialRun(form.editingTask());
        }
        syncActionButtons();
    }

    void notifySaved(SchedModels.SchedTask saved, boolean isEdit) {
        if (cb != null) {
            cb.onSaved(saved, isEdit);
        }
    }

    void onProjectSelected(String pid) {
        loader.onProjectSelected(pid);
    }

    void onProviderSelected(String pid) {
        loader.onProviderSelected(pid);
    }

    void syncUntil() {
        untilDateBtn.setVisibility("date".equals(untilKind) ? View.VISIBLE : View.GONE);
        untilCountEt.setVisibility("count".equals(untilKind) ? View.VISIBLE : View.GONE);
    }

    void showPick(View anchor, List<String[]> opts, String cur, Consumer<String> onPick) {
        if (anchor == null || !anchor.isAttachedToWindow()) {
            return;
        }
        closePopup();
        PopupWindow pop = SchedTaskDialogUi.showPickPopup(anchor, theme, opts, cur, onPick);
        if (pop != null) {
            pop.setOnDismissListener(() -> {
                if (activePopup == pop) {
                    activePopup = null;
                }
            });
            activePopup = pop;
        }
    }

    TextView makeTimeBtn(String init, Consumer<String> onPick) {
        return loader.makeTimeBtn(init, onPick);
    }

    void openDatePicker(String curYmd, Consumer<String> onPick) {
        loader.openDatePicker(curYmd, onPick);
    }

    void showSystemPicker(Dialog d) {
        closePopup();
        activeSystemPicker = d;
        d.setOnDismissListener(x -> {
            if (activeSystemPicker == d) {
                activeSystemPicker = null;
            }
        });
        d.show();
    }

    void runIo(Runnable r, Runnable onReject) {
        if (form.isClosed() || io.isShutdown()) {
            if (onReject != null) {
                onReject.run();
            }
            return;
        }
        try {
            io.execute(r);
        } catch (RejectedExecutionException ignored) {
            /* 后台线程池已关闭 */
            if (onReject != null) {
                onReject.run();
            }
        }
    }

    private void closePopup() {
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
        Dialog d = activeSystemPicker;
        activeSystemPicker = null;
        if (d != null) {
            try {
                if (d.isShowing()) {
                    d.dismiss();
                }
            } catch (IllegalArgumentException ignored) {
                /* teardown */
            }
        }
    }

    void toast(String msg) {
        if (cb != null && msg != null && !msg.isEmpty()) {
            cb.onToast(msg);
        }
    }

    String projLbl(String pid) {
        return SchedRunPolicy.projectLabel(pid, projects, NativeTheme::t, NativeTheme::f);
    }

    String provLbl(String pid) {
        return SchedRunPolicy.providerLabel(pid, allProviders, NativeSchedClient.isEnLang(), NativeTheme::t);
    }

    String modelLbl(String mid) {
        return SchedRunPolicy.modelLabel(mid, NativeTheme::t);
    }
}
