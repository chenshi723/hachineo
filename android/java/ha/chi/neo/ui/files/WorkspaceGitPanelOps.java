package ha.chi.neo.ui.files;

import android.app.Activity;
import android.app.Dialog;
import android.widget.EditText;
import ha.chi.neo.ui.model.WorkspaceGitModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/** WorkspaceGitPanel 的 Git 写操作、信任/身份/撤销弹窗编排与列表行构建辅助。 */
final class WorkspaceGitPanelOps {
    @FunctionalInterface
    interface OpCall {
        WorkspaceGitModels.OpResult run(String trustFp) throws IOException;
    }

    interface Host {
        boolean isDestroyed();
        NativeTheme theme();
        WorkspaceGitModels.Status status();
        String opDir();
        List<String> selectedFiles();
        EditText commitInput();
        Activity activity();
        void onBusyChanged();
        void clearCheckedAndKnown();
        void closeDiffView();
        void refresh();
        void trackDialog(Dialog d);
        void toast(String msg);
        <T> void submit(Callable<T> task, Consumer<T> onOk, Consumer<String> onErr);
    }

    private final WorkspaceGitBackend backend;
    private final WorkspaceGitBackend.Callbacks callbacks;
    private final Host host;
    private String busyOp;

    WorkspaceGitPanelOps(WorkspaceGitBackend backend, WorkspaceGitBackend.Callbacks callbacks, Host host) {
        this.backend = backend;
        this.callbacks = callbacks;
        this.host = host;
    }

    String busyOp() { return busyOp; }

    void doInitRepo(String reqDir) {
        runOp("init", reqDir, fp -> backend.initRepo(reqDir),
            r -> finishOp(reqDir, r, NativeTheme.t("已建好仓库")), "");
    }

    void doFetch() {
        String d = host.opDir();
        runOp("fetch", d, fp -> backend.fetch(d, fp), r -> finishOp(d, r, UiCopy.done()), "");
    }

    void doPull() {
        WorkspaceGitModels.Status st = host.status();
        String d = host.opDir();
        String br = st != null ? st.branch() : "";
        String up = st != null ? st.upstream() : "";
        runOp("pull", d, fp -> backend.pull(d, fp), r -> {
            if (r.isDiverged()) {
                host.trackDialog(WorkspaceGitDiffView.showDivergedHelpDialog(
                    host.activity(), host.theme(), d, br, up, p -> {
                        callbacks.onInsertDraft(p);
                        callbacks.onClose();
                    }));
            } else {
                finishOp(d, r, UiCopy.done());
            }
        }, "");
    }

    void doPush() {
        WorkspaceGitModels.Status st = host.status();
        if (st == null) return;
        String d = host.opDir();
        boolean noUp = st.upstream().isEmpty();
        Runnable exec = () -> runOp("push", d, fp -> backend.push(d, noUp, fp),
            r -> finishOp(d, r, UiCopy.done()), "");
        if (noUp) {
            String msg = NativeTheme.f("第一次推送 {0}：会在远端建一个同名分支并关联起来。继续？", st.branch());
            host.trackDialog(WorkspaceGitDiffView.showConfirmDialog(
                host.activity(), host.theme(), NativeTheme.t("推送"), msg, UiCopy.cont(), false, exec));
        } else {
            exec.run();
        }
    }

    void doCommit(boolean retriedId, String trustFp) {
        if (host.status() == null) return;
        List<String> files = host.selectedFiles();
        if (files.isEmpty()) {
            host.toast(NativeTheme.t("没选要提交的文件"));
            return;
        }
        EditText input = host.commitInput();
        String msg = input.getText() == null ? "" : input.getText().toString().trim();
        if (msg.isEmpty()) {
            host.toast(NativeTheme.t("写一句提交说明"));
            input.requestFocus();
            return;
        }
        String d = host.opDir();
        runOp("commit", d, fp -> backend.commit(d, msg, files, fp), r -> {
            if (r.isNoIdentity() && !retriedId) {
                promptIdentityAndCommit(d);
                return;
            }
            if (r.ok() && d.equals(host.opDir())) {
                host.clearCheckedAndKnown();
                String cur = input.getText() == null ? "" : input.getText().toString().trim();
                if (msg.equals(cur)) input.setText("");
            }
            finishOp(d, r, NativeTheme.t("已提交"));
        }, trustFp);
    }

    private void promptIdentityAndCommit(String reqDir) {
        host.submit(() -> {
            try {
                return backend.getIdentity(reqDir, "");
            } catch (IOException ignored) {
                /* 查询失败允许手填 */
                return new WorkspaceGitModels.Identity("", "", true);
            }
        }, id -> host.trackDialog(WorkspaceGitDiffView.showIdentityDialog(
            host.activity(), host.theme(), id, (n, e) ->
                runOp("identity", reqDir, fp -> backend.setIdentity(reqDir, n, e, true, fp), r -> {
                    if (r.ok() && reqDir.equals(host.opDir())) doCommit(true, "");
                    else if (!r.ok()) host.toast(r.error().isEmpty() ? UiCopy.opFailed() : r.error());
                }, ""))), host::toast);
    }

    void confirmDiscard(WorkspaceGitModels.FileChange ch, String rel) {
        if (rel == null || rel.isEmpty()) return;
        String d = host.opDir();
        Runnable exec = () -> runOp("discard", d, fp -> backend.discard(d, List.of(rel), fp), r -> {
            if (r.ok() && d.equals(host.opDir())) host.closeDiffView();
            finishOp(d, r, NativeTheme.t("已撤销"));
        }, "");
        if (ch != null && (ch.untracked() || "A".equals(ch.status()))) {
            String msg = NativeTheme.f("{0} 是新文件，撤销就是删掉它。确定？", rel);
            host.trackDialog(WorkspaceGitDiffView.showConfirmDialog(
                host.activity(), host.theme(), NativeTheme.t("撤销改动"), msg, NativeTheme.t("撤销改动"), true, exec));
        } else {
            host.trackDialog(WorkspaceGitDiffView.showDiscardConfirmDialog(
                host.activity(), host.theme(), List.of(rel), exec));
        }
    }

    void execSwitch(String name, boolean create) {
        String d = host.opDir();
        runOp("switch", d, fp -> backend.switchBranch(d, name, create, fp), r -> {
            if (r.ok() && d.equals(host.opDir())) host.clearCheckedAndKnown();
            finishOp(d, r, NativeTheme.t("已切换"));
        }, "");
    }

    void promptNewBranch() {
        host.trackDialog(WorkspaceGitDiffView.showNewBranchDialog(
            host.activity(), host.theme(), n -> execSwitch(n, true)));
    }

    void onSwitchBranch(WorkspaceGitModels.Branch b) {
        if (b == null || b.current()) return;
        WorkspaceGitModels.Status st = host.status();
        if (st != null && !st.changes().isEmpty()) {
            String lbl = NativeTheme.t(b.remote() ? "检出" : "切换");
            String msg = NativeTheme.f("{0} 个文件有改动", st.changes().size())
                + "\n" + NativeTheme.t("新分支从当前提交开始；没提交的改动会跟着带过去。");
            host.trackDialog(WorkspaceGitDiffView.showConfirmDialog(
                host.activity(), host.theme(), lbl + " " + b.name(), msg, lbl, false, () -> execSwitch(b.name(), false)));
        } else {
            execSwitch(b.name(), false);
        }
    }

    void insertAiCommitDraft() {
        List<String> files = host.selectedFiles();
        if (files.isEmpty()) return;
        callbacks.onInsertDraft(NativeTheme.f(
            "请看一下 {0} 里这些文件的改动，写一句简洁的提交说明，然后只提交它们：{1}",
            host.opDir(), String.join("、", files)));
        callbacks.onClose();
    }

    private void runOp(String op, String reqDir, OpCall call,
                       Consumer<WorkspaceGitModels.OpResult> onDone, String trustFp) {
        if (host.isDestroyed() || busyOp != null) return;
        busyOp = op;
        host.onBusyChanged();
        host.submit(() -> call.run(trustFp == null ? "" : trustFp), res -> {
            busyOp = null;
            host.onBusyChanged();
            if (res.isUntrusted()) {
                if (!reqDir.equals(host.opDir())) return;
                WorkspaceGitModels.UntrustedRepo u = res.untrusted();
                String trustDir = !reqDir.isEmpty() ? reqDir : u.dir();
                WorkspaceGitModels.UntrustedRepo shown = trustDir.equals(u.dir())
                    ? u
                    : new WorkspaceGitModels.UntrustedRepo(trustDir, u.fp(), u.risks(), u.message());
                host.trackDialog(WorkspaceGitDiffView.showUntrustedDialog(host.activity(), host.theme(), shown, () -> {
                    backend.trustRepo(trustDir, u.fp());
                    runOp(op, trustDir, call, onDone, u.fp());
                }));
                return;
            }
            onDone.accept(res);
        }, err -> {
            busyOp = null;
            host.onBusyChanged();
            host.toast(err);
        });
    }

    private void finishOp(String reqDir, WorkspaceGitModels.OpResult r, String okFallback) {
        if (!r.ok()) {
            host.toast(r.error().isEmpty() ? UiCopy.opFailed() : r.error());
            return;
        }
        host.toast(r.output().isEmpty() ? okFallback : r.output());
        if (reqDir.equals(host.opDir())) host.refresh();
    }

    static List<WorkspaceGitListAdapter.ListRow> buildChangeRows(
            List<WorkspaceGitModels.FileChange> list, Set<String> checkedPaths) {
        List<WorkspaceGitListAdapter.ListRow> rows = new ArrayList<>(list.size());
        for (WorkspaceGitModels.FileChange f : list) {
            rows.add(new WorkspaceGitListAdapter.ListRow(
                WorkspaceGitListAdapter.ROW_CHANGE, "ch:" + f.path(), f,
                checkedPaths.contains(f.path()), null, null, ""));
        }
        return rows;
    }

    static List<WorkspaceGitListAdapter.ListRow> buildHistoryRows(
            List<WorkspaceGitModels.LogEntry> logEntries, boolean hasMore) {
        List<WorkspaceGitListAdapter.ListRow> rows = new ArrayList<>(logEntries.size() + 1);
        for (WorkspaceGitModels.LogEntry e : logEntries) {
            rows.add(new WorkspaceGitListAdapter.ListRow(
                WorkspaceGitListAdapter.ROW_LOG, "log:" + e.hash(), null, false, e, null, ""));
        }
        if (hasMore) {
            rows.add(new WorkspaceGitListAdapter.ListRow(
                WorkspaceGitListAdapter.ROW_MORE, "more:" + logEntries.size(), null, false, null, null,
                NativeTheme.t("加载更多")));
        }
        return rows;
    }

    static List<WorkspaceGitListAdapter.ListRow> buildBranchRows(WorkspaceGitModels.BranchList bl) {
        List<WorkspaceGitListAdapter.ListRow> rows = new ArrayList<>();
        List<WorkspaceGitModels.Branch> local = new ArrayList<>();
        List<WorkspaceGitModels.Branch> remote = new ArrayList<>();
        for (WorkspaceGitModels.Branch b : bl.branches()) (b.remote() ? remote : local).add(b);
        rows.add(WorkspaceGitListAdapter.secRow("sec:l", "本地分支"));
        if (local.isEmpty()) {
            rows.add(WorkspaceGitListAdapter.secRow("sec:nl", "还没有提交，所以也还没有分支。"));
        } else {
            for (WorkspaceGitModels.Branch b : local) {
                rows.add(new WorkspaceGitListAdapter.ListRow(
                    WorkspaceGitListAdapter.ROW_BRANCH, "br:l:" + b.name(), null, false, null, b, ""));
            }
        }
        if (!remote.isEmpty()) {
            rows.add(WorkspaceGitListAdapter.secRow("sec:r", "只在远端的分支"));
            for (WorkspaceGitModels.Branch b : remote) {
                rows.add(new WorkspaceGitListAdapter.ListRow(
                    WorkspaceGitListAdapter.ROW_BRANCH, "br:r:" + b.name(), null, false, null, b, ""));
            }
        }
        if (bl.remotes().isEmpty()) {
            rows.add(WorkspaceGitListAdapter.secRow("sec:nr", "这个仓库还没有设置远端（remote），推送和拉取用不了。"));
        }
        return rows;
    }
}
