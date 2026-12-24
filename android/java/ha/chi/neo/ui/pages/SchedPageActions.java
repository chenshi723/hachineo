package ha.chi.neo.ui.pages;

import android.view.View;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.model.SchedRunPolicy;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 定时任务页的异步数据加载、写操作、弹层与受保护请求协调器（供 SchedPageView 持有）。 */
final class SchedPageActions {
    private final SchedPageView p;
    private final AtomicInteger listGen = new AtomicInteger(0);
    private final AtomicInteger detailGen = new AtomicInteger(0);
    private final AtomicInteger projGen = new AtomicInteger(0);
    private String lastDetailPauseMode = "";
    private long lastListMinuteBucket = -1L;
    private long lastDetailMinuteBucket = -1L;

    SchedPageActions(SchedPageView page) {
        this.p = page;
    }

    void invalidateListAndDetail() {
        listGen.incrementAndGet();
        detailGen.incrementAndGet();
    }

    void invalidateAll() {
        listGen.incrementAndGet();
        detailGen.incrementAndGet();
        projGen.incrementAndGet();
    }

    void resetDetailTracking() {
        detailGen.incrementAndGet();
        lastDetailMinuteBucket = -1L;
        lastDetailPauseMode = "";
    }

    void loadProjects() {
        final int gen = projGen.incrementAndGet();
        p.runIo(() -> {
            NativeSchedClient.ProjectsResult r = NativeSchedClient.fetchProjects(p.appCtx);
            p.postUi(() -> {
                if (gen != projGen.get()) {
                    return;
                }
                if (r.ok()) {
                    boolean changed = !p.projectsLoaded || !r.projects().equals(p.projects);
                    p.projects = r.projects();
                    p.projectsLoaded = true;
                    if (changed) {
                        p.render();
                    }
                }
                String pid = p.pendingNewProjectId;
                p.pendingNewProjectId = null;
                if (pid != null && p.isVisibleActive() && p.curTaskId.isEmpty()) {
                    openTaskDialog(null, null, pid);
                }
            });
        }, null);
    }

    void loadList(boolean poll) {
        final int gen = listGen.incrementAndGet();
        p.runIo(() -> {
            NativeSchedClient.ListResult r = NativeSchedClient.fetchSchedList(p.appCtx);
            p.postUi(() -> {
                if (gen != listGen.get()) {
                    return;
                }
                if (!r.ok() || r.data() == null) {
                    p.listError = r.error().isEmpty() ? "?" : r.error();
                    if (p.curTaskId.isEmpty()) {
                        p.render();
                    }
                    return;
                }
                long mb = System.currentTimeMillis() / 60_000L;
                boolean same = r.data().equals(p.schedData) && p.listError.isEmpty() && mb == lastListMinuteBucket;
                p.schedData = r.data();
                p.listError = "";
                if (p.curTaskId.isEmpty()) {
                    lastListMinuteBucket = mb;
                }
                p.updateHeader();
                if ((!poll || !same) && p.curTaskId.isEmpty()) {
                    p.render();
                } else {
                    p.syncTaskDialog();
                }
            });
        }, null);
    }

    void loadDetail(String id, int seq, boolean poll) {
        if (id == null || id.isEmpty()) {
            return;
        }
        final int gen = detailGen.incrementAndGet();
        p.runIo(() -> {
            NativeSchedClient.DetailResult r = NativeSchedClient.fetchSchedDetail(p.appCtx, id);
            p.postUi(() -> {
                if (gen != detailGen.get() || !id.equals(p.curTaskId) || seq != p.openSeq) {
                    return;
                }
                if (!r.ok() || r.detail() == null) {
                    if (!poll) {
                        p.toast(NativeTheme.f("任务详情读取失败：{0}", r.error()));
                    }
                    if (p.taskDetail == null || r.statusCode() == 404) {
                        p.exitDetail();
                    }
                    return;
                }
                long now = System.currentTimeMillis();
                long mb = now / 60_000L;
                String pm = r.detail().task().pauseMode(now);
                boolean same = r.detail().equals(p.taskDetail)
                        && mb == lastDetailMinuteBucket
                        && pm.equals(lastDetailPauseMode);
                p.taskDetail = r.detail();
                lastDetailMinuteBucket = mb;
                lastDetailPauseMode = pm;
                p.updateHeader();
                if (!poll || !same) {
                    p.render();
                } else {
                    p.syncTaskDialog();
                }
            });
        }, null);
    }

    void showTaskMenu(View anchor, SchedModels.SchedTask x) {
        String runLabel = NativeTheme.t(p.isTaskRunning(x.id()) ? "在跑…" : "立刻跑一次");
        p.openPopup(anchor, List.of(
                new SchedUiKit.MenuOpt(
                        runLabel, "ic_play", false, false, p.evalManualRun(x, false).allowed(), () -> runTaskNow(x, false)),
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("编辑"), "ic_tool_edit", false, false, true, () -> openTaskDialog(x, null, "")),
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("复制一份"), "ic_copy", false, false, true, () -> openTaskDialog(null, x, "")),
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("导出 JSON（复制到剪贴板）"), "ic_share", false, false, true, () -> {
                            if (p.host != null) {
                                p.host.copyText(x.name(), x.exportJson());
                            }
                        }),
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("删除"), "ic_trash", true, false, true, () -> confirmDelete(x))));
    }

    void showPauseMenu(View anchor, SchedModels.SchedTask x, String cur) {
        p.openPopup(anchor, List.of(
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("不暂停"), "", false, "none".equals(cur), true, () -> pauseTask(x.id(), "none")),
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("跳过下一次"), "", false, "skip".equals(cur), true, () -> pauseTask(x.id(), "skip")),
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("暂停 1 天"), "", false, false, true, () -> pauseTask(x.id(), "1d")),
                new SchedUiKit.MenuOpt(
                        NativeTheme.t("暂停 1 周"), "", false, false, true, () -> pauseTask(x.id(), "1w"))));
    }

    void openTaskDialog(SchedModels.SchedTask editTask, SchedModels.SchedTask copySource, String presetProjectId) {
        if (p.destroyed) {
            return;
        }
        p.pendingNewProjectId = null;
        p.dismissTaskDialog();
        String editId = editTask != null ? editTask.id() : "";
        double fx = p.schedData != null ? p.schedData.fxRate() : 0.0;
        p.activeTaskDialog = new SchedTaskDialog(
                p.getContext(),
                p.theme,
                editTask,
                copySource,
                presetProjectId,
                p.projects,
                fx,
                p.io,
                () -> p.isTaskRunning(editId)
                        || p.inFlight.contains("run:" + editId)
                        || p.inFlight.contains("del:" + editId),
                new SchedTaskDialog.Callbacks() {
                    @Override
                    public void onSaved(SchedModels.SchedTask s, boolean isEdit) {
                        if (p.destroyed) {
                            return;
                        }
                        p.toast(isEdit
                                ? NativeTheme.t("已保存")
                                : NativeTheme.f("已创建：{0}", NativeSchedClient.freqText(s.freq())));
                        if (p.host != null) {
                            p.host.onDataMutated("/api/sched");
                        }
                        p.enterDetail(s.id());
                        loadList(false);
                    }

                    @Override
                    public void onTrialRun(SchedModels.SchedTask task) {
                        runTaskNow(task, true);
                    }

                    @Override
                    public void onToast(String msg) {
                        p.toast(msg);
                    }

                    @Override
                    public void onDismissed() {
                        p.activeTaskDialog = null;
                    }
                });
        p.activeTaskDialog.show();
    }

    void openBudgetDialog(double cur) {
        FormControlsKit.GoldenDialog dlg = SchedPageDetailHelper.buildBudgetDialog(p.getContext(), p.theme, cur, daily ->
                runGuarded("budget", () -> NativeSchedClient.updateBudget(p.appCtx, daily), r -> {
                    if (!r.ok()) {
                        p.toast(r.error());
                    } else {
                        if (p.host != null) {
                            p.host.onDataMutated("/api/sched/budget");
                        }
                        loadList(false);
                    }
                }, null));
        p.showTrackedDialog(dlg);
    }

    void handleAllowLogin(boolean on, FormControlsKit.ToggleSwitch sw) {
        if (!on) {
            sendAllowLogin(false, sw);
            return;
        }
        p.showConfirmDialog(
                NativeTheme.t("允许用订阅账户跑"),
                SchedUiKit.allowLoginConfirmMessage(),
                NativeTheme.t("确定"),
                false,
                () -> sendAllowLogin(true, sw),
                () -> {
                    sw.setChecked(false, false);
                    if (!sw.isAttachedToWindow()) {
                        p.render();
                    }
                });
    }

    private void sendAllowLogin(boolean on, FormControlsKit.ToggleSwitch sw) {
        runSwitch("allow-login", sw, on, () -> NativeSchedClient.setAllowLogin(p.appCtx, on), r -> {
            if (!r.ok()) {
                sw.setChecked(!on, false);
                p.toast(r.error());
                p.render();
            } else {
                p.toast(NativeTheme.t(on ? "已允许用订阅账户跑定时任务" : "已关闭：订阅账户不跑定时任务"));
                if (p.host != null) {
                    p.host.onDataMutated("/api/sched/allow-login");
                }
                loadList(false);
            }
        });
    }

    void toggleTask(String id, boolean on, FormControlsKit.ToggleSwitch sw) {
        runSwitch("toggle:" + id, sw, on, () -> NativeSchedClient.toggleTask(p.appCtx, id, on), r -> {
            if (!r.ok() || r.task() == null) {
                sw.setChecked(!on, false);
                p.toast(r.error());
                p.render();
            } else {
                String msg = on
                        ? NativeTheme.f("已打开：{0}", NativeSchedClient.freqText(r.task().freq()))
                        : NativeTheme.t("已关掉");
                p.toast(msg);
                if (p.host != null) {
                    p.host.onDataMutated("/api/sched");
                }
                loadList(false);
                if (id.equals(p.curTaskId)) {
                    loadDetail(id, p.openSeq, false);
                }
            }
        });
    }

    void pauseTask(String id, String mode) {
        runGuarded("pause:" + id, () -> NativeSchedClient.pauseTask(p.appCtx, id, mode), r -> {
            if (!r.ok()) {
                p.toast(r.error());
                p.render();
            } else {
                if (p.host != null) {
                    p.host.onDataMutated("/api/sched");
                }
                loadList(false);
                if (id.equals(p.curTaskId)) {
                    loadDetail(id, p.openSeq, false);
                }
            }
        }, p::render);
    }

    void runTaskNow(SchedModels.SchedTask t, boolean trial) {
        SchedRunPolicy.RunPermission rp = p.evalManualRun(t, trial);
        if (!rp.allowed()) {
            if (!rp.reasonKey().isEmpty()) {
                p.toast(NativeTheme.t(rp.reasonKey()));
            }
            p.syncTaskDialog();
            return;
        }
        runGuarded("run:" + t.id(), () -> NativeSchedClient.runTaskNow(p.appCtx, t.id(), trial), r -> {
            if (!r.ok()) {
                p.toast(r.error().isEmpty()
                        ? NativeTheme.t("没能开始（条件不满足或今天的额度用完了，看运行记录）")
                        : r.error());
            } else {
                String msg = r.queued()
                        ? "有别的对话在跑：已排队，轮到了就跑"
                        : (trial ? "试跑开始：不计入记录，结果在新对话里" : "已开始：会话出现在「最近」里，跑完按设置通知");
                p.toast(NativeTheme.t(msg));
                if (p.host != null) {
                    p.host.onDataMutated("/api/sched");
                }
            }
            p.render();
            p.ui.postDelayed(() -> {
                if (p.canPoll()) {
                    loadList(true);
                    if (!p.curTaskId.isEmpty()) {
                        loadDetail(p.curTaskId, p.openSeq, true);
                    }
                }
            }, 800L);
        }, p::render);
    }

    void handleMissed(SchedModels.MissedItem mi, String act) {
        String key = "missed:" + mi.taskId() + ":" + mi.at();
        runGuarded(key, () -> NativeSchedClient.handleMissed(p.appCtx, mi.taskId(), mi.at(), act), r -> {
            p.toast(r.ok() ? NativeTheme.t("run".equals(act) ? "已开始补跑" : "已忽略本次") : r.error());
            if (r.ok() && p.host != null) {
                p.host.onDataMutated("/api/sched/missed");
            }
            loadList(false);
        }, p::render);
    }

    private void confirmDelete(SchedModels.SchedTask x) {
        p.showConfirmDialog(
                NativeTheme.t("删除"),
                NativeTheme.f("删除定时任务「{0}」？它的运行记录在界面上就看不到了，存下的对话不受影响。", x.name()),
                NativeTheme.t("删除"),
                true,
                () -> runGuarded("del:" + x.id(), () -> NativeSchedClient.deleteTask(p.appCtx, x.id()), r -> {
                    if (!r.ok()) {
                        p.toast(r.error());
                        p.render();
                        return;
                    }
                    p.toast(NativeTheme.t("已删除"));
                    if (p.host != null) {
                        p.host.onDataMutated("/api/sched");
                    }
                    p.exitDetail();
                    loadList(false);
                }, p::render),
                null);
    }

    private <T> void runSwitch(
            String key, FormControlsKit.ToggleSwitch sw, boolean on, Supplier<T> work, Consumer<T> onDone) {
        if (!p.inFlight.add(key)) {
            sw.setChecked(!on, false);
            return;
        }
        sw.setEnabled(false);
        p.runIo(() -> {
            T r = work.get();
            p.postUi(() -> {
                p.inFlight.remove(key);
                sw.setEnabled(true);
                onDone.accept(r);
            });
        }, () -> {
            p.inFlight.remove(key);
            sw.setEnabled(true);
            sw.setChecked(!on, false);
            p.render();
        });
    }

    private <T> void runGuarded(String key, Supplier<T> work, Consumer<T> onDone, Runnable onStart) {
        if (!p.inFlight.add(key)) {
            return;
        }
        if (onStart != null) {
            onStart.run();
        }
        p.runIo(() -> {
            T r = work.get();
            p.postUi(() -> {
                p.inFlight.remove(key);
                onDone.accept(r);
            });
        }, () -> {
            p.inFlight.remove(key);
            p.render();
        });
    }
}
