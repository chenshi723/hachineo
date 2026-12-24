package ha.chi.neo.ui.pages;

import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.view.View;
import android.widget.TextView;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SchedRunPolicy;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** 定时任务表单的异步预览、模型加载、草稿收集、保存与日期/时间选择器协调器。 */
final class SchedTaskDialogLoader {
    private final SchedTaskDialog d;
    private final Map<String, List<SchedModels.ModelBrief>> provModelCache = new LinkedHashMap<>();
    private int previewSeq;
    private int modelsSeq;
    private String globalProvider = "";
    private String lastModelProv = "";

    SchedTaskDialogLoader(SchedTaskDialog dialog) {
        this.d = dialog;
    }

    void initLastModelProv(String prov) {
        this.lastModelProv = prov;
    }

    void cancelPending() {
        previewSeq++;
        modelsSeq++;
    }

    static SchedModels.TaskDraft copyDraft(SchedModels.TaskDraft d0) {
        return new SchedModels.TaskDraft(
                d0.name() + " " + NativeTheme.t("（副本）"),
                d0.prompt(),
                d0.projectId(),
                d0.freq(),
                d0.session(),
                d0.perm(),
                d0.tools(),
                d0.model(),
                d0.effort(),
                d0.provider(),
                d0.cond(),
                d0.busy(),
                d0.limitCost(),
                d0.limitMin(),
                d0.retry(),
                d0.missed(),
                d0.notifyMode(),
                d0.quiet(),
                d0.saveSession(),
                d0.carryLast(),
                d0.until());
    }

    void runPreviewNow() {
        if (d.form.isClosed()) {
            return;
        }
        final int seq = ++previewSeq;
        final Map<String, Object> fmap = currentFreq().toMap();
        d.runIo(() -> {
            NativeSchedClient.PreviewResult r = NativeSchedClient.previewFreq(d.appCtx, fmap);
            d.ui.post(() -> {
                if (d.form.isClosed() || seq != previewSeq) {
                    return;
                }
                if (!r.ok() || r.preview() == null) {
                    d.nextTv.setText(NativeTheme.f("算不出下次时间：{0}", r.error()));
                    return;
                }
                SchedModels.PreviewResult pv = r.preview();
                if (!pv.error().isEmpty()) {
                    d.nextTv.setText(NativeTheme.f("看不懂：{0}", pv.error()));
                    return;
                }
                List<Long> nx = pv.nextRuns();
                if (nx.isEmpty()) {
                    d.nextTv.setText(NativeTheme.t("算不出下一次（时间已经过了？）"));
                } else {
                    String s = NativeTheme.f("下次 {0}", NativeSchedClient.whenText(nx.get(0)));
                    if (nx.size() > 1) {
                        s += NativeTheme.f("，再下次 {0}", NativeSchedClient.whenText(nx.get(1)));
                    }
                    d.nextTv.setText(s);
                }
            });
        }, null);
    }

    void loadInitialModels() {
        final int seq = ++modelsSeq;
        setModelsBusy(true);
        d.runIo(() -> {
            NativeSchedClient.ModelsResult r = NativeSchedClient.fetchModels(d.appCtx, "");
            d.ui.post(() -> {
                if (d.form.isClosed() || seq != modelsSeq) {
                    return;
                }
                if (!r.ok() || r.snapshot() == null) {
                    setModelsBusy(false);
                    return;
                }
                SchedModels.ModelsSnapshot sn = r.snapshot();
                applyModelMeta(sn);
                if (!globalProvider.isEmpty()) {
                    provModelCache.put(globalProvider, sn.models());
                }
                String eff = effProv();
                if (!eff.isEmpty() && !eff.equals(globalProvider)) {
                    loadModelsFor(eff, true);
                } else {
                    d.curModels = sn.models();
                    lastModelProv = eff;
                    setModelsBusy(false);
                    d.modelBtn.setText(d.modelLbl(d.modelId));
                    updateCostNotes();
                }
            });
        }, () -> setModelsBusy(false));
    }

    void loadModelsFor(String targetProv, boolean keep) {
        final int seq = ++modelsSeq;
        final String pid = targetProv == null ? "" : targetProv;
        lastModelProv = pid;
        if (!keep) {
            d.modelId = "";
            d.modelBtn.setText(d.modelLbl(""));
        }
        String key = pid.isEmpty() ? globalProvider : pid;
        if (!key.isEmpty() && provModelCache.containsKey(key)) {
            d.curModels = provModelCache.get(key);
            setModelsBusy(false);
            d.modelBtn.setText(d.modelLbl(d.modelId));
            updateCostNotes();
            return;
        }
        setModelsBusy(true);
        d.runIo(() -> {
            NativeSchedClient.ModelsResult r = NativeSchedClient.fetchModels(d.appCtx, pid);
            d.ui.post(() -> {
                if (d.form.isClosed() || seq != modelsSeq) {
                    return;
                }
                setModelsBusy(false);
                if (r.ok() && r.snapshot() != null) {
                    applyModelMeta(r.snapshot());
                    d.curModels = r.snapshot().models();
                    String ck = pid.isEmpty() ? globalProvider : pid;
                    if (!ck.isEmpty()) {
                        provModelCache.put(ck, d.curModels);
                    }
                } else {
                    d.curModels = List.of();
                }
                d.modelBtn.setText(d.modelLbl(d.modelId));
                updateCostNotes();
            });
        }, () -> setModelsBusy(false));
    }

    private void applyModelMeta(SchedModels.ModelsSnapshot sn) {
        String gp = sn.globalProvider().isEmpty() ? sn.provider() : sn.globalProvider();
        if (!gp.isEmpty()) {
            globalProvider = gp;
        }
        if (!sn.providers().isEmpty()) {
            d.allProviders = sn.providers();
        }
        if (!sn.effortLevels().isEmpty()) {
            d.effortLevels = sn.effortLevels();
        }
        boolean showProv = SchedRunPolicy.usableProviders(d.allProviders).size() > 1 || !d.providerId.isEmpty();
        d.provRow.setVisibility(showProv ? View.VISIBLE : View.GONE);
        d.provBtn.setText(d.provLbl(d.providerId));
    }

    private void setModelsBusy(boolean busy) {
        d.form.setModelsLoading(busy);
        d.modelBtn.setEnabled(!busy);
        d.modelBtn.setAlpha(busy ? 0.45f : 1f);
    }

    void onProjectSelected(String pid) {
        d.projectId = pid;
        d.projBtn.setText(d.projLbl(pid));
        updateCostNotes();
        if (d.providerId.isEmpty() && !effProv().equals(lastModelProv)) {
            loadModelsFor(effProv(), false);
        }
    }

    void onProviderSelected(String pid) {
        if (pid.equals(d.providerId)) {
            return;
        }
        d.providerId = pid;
        d.provBtn.setText(d.provLbl(pid));
        updateCostNotes();
        loadModelsFor(effProv(), false);
    }

    void updateCostNotes() {
        String key = effProv().isEmpty() ? globalProvider : effProv();
        SchedModels.ProviderBrief pv = SchedRunPolicy.findProvider(d.allProviders, key);
        d.costNoteTv.setVisibility(pv != null && !pv.nativeModels() ? View.VISIBLE : View.GONE);
        d.subNoteTv.setVisibility(pv != null && pv.login() ? View.VISIBLE : View.GONE);
    }

    String effProv() {
        return SchedRunPolicy.effectiveProvider(d.providerId, d.projectId, d.projects);
    }

    void onSaveClick() {
        SchedRunPolicy.SaveAttempt attempt = d.form.beginSave(collectDraft());
        if (!attempt.accepted()) {
            if (!attempt.validationErrorKey().isEmpty()) {
                d.toast(NativeTheme.t(attempt.validationErrorKey()));
            }
            return;
        }
        d.syncActionButtons();
        final Map<String, Object> body = attempt.payload();
        d.runIo(() -> {
            NativeSchedClient.TaskResult r = d.form.isEdit()
                    ? NativeSchedClient.updateTask(d.appCtx, d.form.editingTask().id(), body)
                    : NativeSchedClient.createTask(d.appCtx, body);
            d.ui.post(() -> {
                SchedRunPolicy.SaveOutcome out = d.form.finishSave(r.ok(), r.task(), r.error());
                d.syncActionButtons();
                if (!out.saved()) {
                    if (out.keepFormOpen()) {
                        d.toast(!out.errorText().isEmpty() ? out.errorText() : NativeTheme.t(out.errorKey()));
                    }
                    return;
                }
                d.dismiss();
                d.notifySaved(r.task(), d.form.isEdit());
            });
        }, () -> {
            SchedRunPolicy.SaveOutcome out = d.form.abortSaveRejected();
            d.syncActionButtons();
            if (out.keepFormOpen()) {
                d.toast(NativeTheme.t(out.errorKey()));
            }
        });
    }

    SchedModels.Freq currentFreq() {
        return new SchedModels.Freq(
                d.freqKind,
                d.freqTime,
                new ArrayList<>(d.freqDays),
                d.freqDay,
                d.freqHours,
                d.freqFrom,
                d.freqTo,
                d.freqDate,
                d.freqCron);
    }

    SchedModels.TaskDraft collectDraft() {
        int untilCount = NativeSchedClient.parseIntOr(SchedTaskDialogUi.textOf(d.untilCountEt).trim(), 0);
        return new SchedModels.TaskDraft(
                SchedTaskDialogUi.textOf(d.nameEt),
                SchedTaskDialogUi.textOf(d.promptEt),
                d.projectId,
                currentFreq(),
                d.sessionMode,
                d.permMode,
                SchedTaskDialogUi.textOf(d.toolsEt),
                d.modelId,
                d.effortVal,
                d.providerId,
                new SchedModels.Cond(d.wifiSw.isChecked(), d.chgSw.isChecked(), d.condBattery),
                d.busyMode,
                d.limitCost,
                d.limitMin,
                d.retryCount,
                d.missedMode,
                d.notifyMode,
                SchedTaskDialogUi.textOf(d.quietEt),
                d.saveSw.isChecked(),
                d.carrySw.isChecked(),
                new SchedModels.Until(d.untilKind, d.untilDate, untilCount));
    }

    TextView makeTimeBtn(String init, Consumer<String> onPick) {
        String label = (init == null || init.isEmpty()) ? "09:00" : init;
        TextView b = SchedUiKit.makePickerBtn(d.ctx, d.theme, label, null);
        b.setOnClickListener(v -> {
            if (d.form.isClosed()) {
                return;
            }
            int[] hm = NativeSchedClient.parseHm(b.getText().toString());
            TimePickerDialog picker = new TimePickerDialog(
                    d.ctx,
                    NativeTheme.resolveAlertDialogTheme(d.theme.dark),
                    (vw, h, m) -> {
                        if (d.form.isClosed()) {
                            return;
                        }
                        String n = String.format(Locale.US, "%02d:%02d", h, m);
                        b.setText(n);
                        onPick.accept(n);
                    },
                    hm[0],
                    hm[1],
                    true);
            d.showSystemPicker(picker);
        });
        return b;
    }

    void openDatePicker(String curYmd, Consumer<String> onPick) {
        if (d.form.isClosed()) {
            return;
        }
        Calendar cal = Calendar.getInstance();
        String src = (curYmd == null || curYmd.isEmpty()) ? NativeSchedClient.tomorrowYmd() : curYmd;
        String[] p = src.split("-");
        int y = cal.get(Calendar.YEAR);
        int m = cal.get(Calendar.MONTH);
        int day = cal.get(Calendar.DAY_OF_MONTH);
        if (p.length == 3) {
            y = NativeSchedClient.parseIntOr(p[0], y);
            m = NativeSchedClient.parseIntOr(p[1], m + 1) - 1;
            day = NativeSchedClient.parseIntOr(p[2], day);
        }
        DatePickerDialog picker = new DatePickerDialog(
                d.ctx,
                NativeTheme.resolveAlertDialogTheme(d.theme.dark),
                (vw, yy, mm, dd) -> {
                    if (d.form.isClosed()) {
                        return;
                    }
                    onPick.accept(String.format(Locale.US, "%04d-%02d-%02d", yy, mm + 1, dd));
                },
                y,
                m,
                day);
        d.showSystemPicker(picker);
    }
}
