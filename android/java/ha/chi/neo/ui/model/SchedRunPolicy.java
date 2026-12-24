package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

/**
 * 定时任务运行许可与编辑表单状态机（R-129，纯 JVM 零 Android 依赖）：
 * 1. 列表/详情「立刻跑一次」、更多菜单「立刻跑一次」、编辑弹层「试跑一次」复用同一运行许可谓词；
 * 2. 对齐 gateway/gw/sched.mjs:166-173 & 1068-1079：关停或暂停任务仍允许手动触发与试跑，
 *    但任务在跑、触发请求在途、删除中、保存中或试跑有未保存改动时一律拦截；
 * 3. 管理任务表单的校验、保存中互斥、保存失败保留用户输入与兜底报错。
 */
public final class SchedRunPolicy {
    private SchedRunPolicy() {}

    public enum RunBlock { NONE, NO_TASK, BUSY, SAVING, UNSAVED_CHANGES }

    public record RunPermission(boolean allowed, RunBlock reason, String reasonKey) {
        public RunPermission {
            reason = reason == null ? RunBlock.NONE : reason;
            reasonKey = reasonKey == null ? "" : reasonKey;
        }
        public boolean busyBlocked() { return reason == RunBlock.BUSY || reason == RunBlock.SAVING; }
    }

    public record SaveAttempt(boolean accepted, String validationErrorKey, Map<String, Object> payload) {
        public SaveAttempt { validationErrorKey = validationErrorKey == null ? "" : validationErrorKey; }
    }

    public record SaveOutcome(boolean saved, boolean keepFormOpen, String errorKey, String errorText) {
        public SaveOutcome {
            errorKey = errorKey == null ? "" : errorKey;
            errorText = errorText == null ? "" : errorText;
        }
    }

    /** 统一判定任务是否正在运行（合并列表快照与详情快照，避免两处状态分歧）。 */
    public static boolean isTaskRunning(SchedModels.SchedList list, SchedModels.TaskDetail detail, String taskId) {
        String id = taskId == null ? "" : taskId;
        if (id.isEmpty()) return false;
        if (detail != null && detail.task() != null && id.equals(detail.task().id()) && detail.running()) return true;
        return list != null && list.running().contains(id);
    }

    /**
     * 统一手动触发与试跑许可谓词（详情按钮、更多菜单、编辑表单共用）：
     * - 未保存新任务（无 id）：不可运行（NO_TASK）；
     * - 表单保存中：禁止（SAVING）；
     * - 任务在跑 / 触发请求在途 / 删除中：禁止（BUSY）；
     * - 编辑态试跑且表单有未保存改动：禁止并提示先保存（UNSAVED_CHANGES）；
     * - 任务关停（!on）或暂停中：仍允许手动触发与试跑。
     */
    public static RunPermission evaluateManualRun(
        SchedModels.SchedTask task, boolean taskRunning, boolean runInFlight, boolean deleting,
        boolean formSaving, boolean formDirty, boolean trial
    ) {
        if (task == null || task.id().isEmpty()) return new RunPermission(false, RunBlock.NO_TASK, "");
        if (formSaving) return new RunPermission(false, RunBlock.SAVING, "进行中");
        if (taskRunning || runInFlight || deleting) return new RunPermission(false, RunBlock.BUSY, "这个任务已经在跑了");
        if (trial && formDirty) {
            return new RunPermission(false, RunBlock.UNSAVED_CHANGES, "改动还没保存：试跑跑的是已保存的版本，先点「保存」再试跑");
        }
        return new RunPermission(true, RunBlock.NONE, "");
    }

    public static SaveOutcome resolveSaveOutcome(boolean ok, SchedModels.SchedTask savedTask, String serverError) {
        if (ok && savedTask != null && !savedTask.id().isEmpty()) return new SaveOutcome(true, false, "", "");
        String err = serverError == null ? "" : serverError.trim();
        return new SaveOutcome(false, true, err.isEmpty() ? "保存失败" : "", err);
    }

    /** 定时任务表单自持状态机（供 SchedTaskDialog 驱动，纯 JVM 可直测）。 */
    public static final class FormSession {
        private final SchedModels.SchedTask editingTask;
        private final boolean edit;
        private final String preservedDeletedProjectId;
        private SchedModels.TaskDraft initialDraft;
        private boolean modelsLoading;
        private boolean saving;
        private boolean closed;

        public FormSession(
            SchedModels.SchedTask editingTask,
            String preservedDeletedProjectId,
            SchedModels.TaskDraft initialDraft
        ) {
            this.editingTask = editingTask;
            this.edit = editingTask != null && !editingTask.id().isEmpty();
            this.preservedDeletedProjectId = preservedDeletedProjectId == null ? "" : preservedDeletedProjectId;
            this.initialDraft = initialDraft;
        }

        public boolean isEdit() { return edit; }
        public SchedModels.SchedTask editingTask() { return editingTask; }
        public SchedModels.TaskDraft initialDraft() { return initialDraft; }
        public void setInitialDraft(SchedModels.TaskDraft draft) { this.initialDraft = draft; }
        public boolean isModelsLoading() { return modelsLoading; }
        public void setModelsLoading(boolean loading) { this.modelsLoading = loading; }
        public boolean isSaving() { return saving; }
        public boolean isClosed() { return closed; }
        public void markClosed() { this.closed = true; }

        public boolean isDirty(SchedModels.TaskDraft currentDraft) {
            return SchedModels.isDirty(initialDraft, currentDraft);
        }

        public RunPermission evaluateTrialRun(SchedModels.TaskDraft currentDraft, boolean taskBusy) {
            return evaluateManualRun(editingTask, taskBusy, false, false, saving, isDirty(currentDraft), true);
        }

        public SaveAttempt beginSave(SchedModels.TaskDraft currentDraft) {
            if (saving || closed) return new SaveAttempt(false, "", null);
            String errKey = SchedModels.validateDraft(currentDraft, modelsLoading);
            if (!errKey.isEmpty()) return new SaveAttempt(false, errKey, null);
            saving = true;
            return new SaveAttempt(true, "", SchedModels.buildTaskPayload(currentDraft, preservedDeletedProjectId));
        }

        public SaveOutcome finishSave(boolean ok, SchedModels.SchedTask savedTask, String serverError) {
            saving = false;
            return closed ? new SaveOutcome(false, false, "", "") : resolveSaveOutcome(ok, savedTask, serverError);
        }

        public SaveOutcome abortSaveRejected() {
            saving = false;
            return closed ? new SaveOutcome(false, false, "", "") : new SaveOutcome(false, true, "保存失败", "");
        }
    }

    // ── 纯 JVM 任务表单项目/接口/模型选项与标签（供 SchedTaskDialog 自持表单复用） ──

    public static SchedModels.ProjectBrief findProject(List<SchedModels.ProjectBrief> projects, String id) {
        if (projects != null && id != null && !id.isEmpty()) {
            for (SchedModels.ProjectBrief p : projects) {
                if (id.equals(p.id())) return p;
            }
        }
        return null;
    }

    public static SchedModels.ProviderBrief findProvider(List<SchedModels.ProviderBrief> providers, String id) {
        if (providers != null && id != null && !id.isEmpty()) {
            for (SchedModels.ProviderBrief p : providers) {
                if (id.equals(p.id())) return p;
            }
        }
        return null;
    }

    public static List<SchedModels.ProviderBrief> usableProviders(List<SchedModels.ProviderBrief> all) {
        List<SchedModels.ProviderBrief> out = new ArrayList<>();
        if (all != null) {
            for (SchedModels.ProviderBrief p : all) {
                if (p.usable() && !p.hidden()) out.add(p);
            }
        }
        return out;
    }

    public static String effectiveProvider(
        String providerId, String projectId, List<SchedModels.ProjectBrief> projects
    ) {
        if (providerId != null && !providerId.isEmpty()) return providerId;
        SchedModels.ProjectBrief p = findProject(projects, projectId);
        return p != null ? p.provider() : "";
    }

    public static String projectLabel(
        String pid, List<SchedModels.ProjectBrief> projects,
        UnaryOperator<String> t, BiFunction<String, Object, String> f
    ) {
        if (pid == null || pid.isEmpty()) return t.apply("工作区");
        SchedModels.ProjectBrief p = findProject(projects, pid);
        return p != null ? f.apply("项目：{0}", p.name()) : f.apply("已删除的项目（{0}）", pid);
    }

    public static String providerLabel(
        String pid, List<SchedModels.ProviderBrief> all, boolean en, UnaryOperator<String> t
    ) {
        if (pid == null || pid.isEmpty()) return t.apply("跟随项目 / 全局");
        SchedModels.ProviderBrief p = findProvider(all, pid);
        return p != null ? p.displayLabel(en) : pid;
    }

    public static String modelLabel(String mid, UnaryOperator<String> t) {
        return (mid == null || mid.isEmpty()) ? t.apply("跟随项目 / 全局") : SchedModels.prettyModel(mid);
    }

    public static List<String[]> projectOptions(
        List<SchedModels.ProjectBrief> projects, String preservedDeletedPid,
        UnaryOperator<String> t, BiFunction<String, Object, String> f
    ) {
        List<String[]> o = new ArrayList<>();
        o.add(new String[]{"", t.apply("工作区")});
        if (projects != null) {
            for (SchedModels.ProjectBrief p : projects) {
                o.add(new String[]{p.id(), f.apply("项目：{0}", p.name())});
            }
        }
        if (preservedDeletedPid != null && !preservedDeletedPid.isEmpty()) {
            o.add(new String[]{preservedDeletedPid, f.apply("已删除的项目（{0}）", preservedDeletedPid)});
        }
        return o;
    }

    public static List<String[]> providerOptions(
        List<SchedModels.ProviderBrief> all, String curId, boolean en, UnaryOperator<String> t
    ) {
        List<String[]> o = new ArrayList<>();
        o.add(new String[]{"", t.apply("跟随项目 / 全局")});
        String cur = curId == null ? "" : curId;
        boolean has = cur.isEmpty();
        for (SchedModels.ProviderBrief p : usableProviders(all)) {
            if (p.id().equals(cur)) has = true;
            o.add(new String[]{p.id(), p.displayLabel(en)});
        }
        if (!has) o.add(new String[]{cur, providerLabel(cur, all, en, t)});
        return o;
    }

    public static List<String[]> modelOptions(
        List<SchedModels.ModelBrief> curModels, String curId, UnaryOperator<String> t
    ) {
        List<String[]> o = new ArrayList<>();
        o.add(new String[]{"", t.apply("跟随项目 / 全局")});
        String cur = curId == null ? "" : curId;
        boolean has = cur.isEmpty();
        if (curModels != null) {
            for (SchedModels.ModelBrief m : curModels) {
                if (m.id().equals(cur)) has = true;
                o.add(new String[]{m.id(), SchedModels.prettyModel(m.id())});
            }
        }
        if (!has) o.add(new String[]{cur, SchedModels.prettyModel(cur)});
        return o;
    }

    public static List<String[]> effortOptions(
        List<String> levels, String curVal, UnaryOperator<String> t
    ) {
        List<String[]> o = new ArrayList<>();
        o.add(new String[]{"", t.apply("跟随项目 / 全局")});
        Set<String> s = new LinkedHashSet<>(levels == null ? List.of() : levels);
        if (curVal != null && !curVal.isEmpty()) s.add(curVal);
        for (String ef : s) o.add(new String[]{ef, ef});
        return o;
    }
}
