package ha.chi.neo.ui.files;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.widget.EditText;
import android.widget.LinearLayout;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.model.WorkspaceGitModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** 原生 Git 面板（改动 / 历史 / 分支三标签 + 同步栏 + 提交区 + 虚拟化 Diff 视图，4 皮肤 × 2 模式）。 */
public final class WorkspaceGitPanel extends LinearLayout {
    private final WorkspaceGitBackend backend;
    private final WorkspaceGitBackend.Callbacks callbacks;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "hachineo-git");
        t.setDaemon(true);
        return t;
    });
    private final WorkspaceGitListAdapter adapter;
    private final WorkspaceGitPanelViews views;
    private final WorkspaceGitPanelOps ops;
    private final List<WorkspaceGitModels.LogEntry> logEntries = new ArrayList<>();
    private final Set<String> checkedPaths = new LinkedHashSet<>();
    private final Set<String> knownPaths = new LinkedHashSet<>();

    private NativeTheme theme;
    private String dir = "";
    private String activeTab = "changes";
    private String historyFile = "";
    private String activeCommitHash = "";
    private String pendingOpenFile = "";
    private WorkspaceGitModels.Status status;
    private WorkspaceGitModels.CommitDetail activeCommit;
    private boolean logHasMore, showingDiff, viewingCommitFileDiff, destroyed;
    private long statusGen, bodyGen;
    private Dialog activeDialog;

    public WorkspaceGitPanel(Context ctx, NativeTheme theme, String initialDir,
                             WorkspaceGitBackend backend, WorkspaceGitBackend.Callbacks callbacks) {
        super(ctx);
        this.theme = theme;
        this.backend = backend;
        this.callbacks = callbacks != null ? callbacks : new WorkspaceGitBackend.Callbacks() {
            @Override public void onClose() {}
            @Override public void onInsertDraft(String t) {}
            @Override public void onOpenFile(String p, int l) {}
        };
        this.ops = new WorkspaceGitPanelOps(backend, this.callbacks, new WorkspaceGitPanelOps.Host() {
            @Override public boolean isDestroyed() { return destroyed; }
            @Override public NativeTheme theme() { return WorkspaceGitPanel.this.theme; }
            @Override public WorkspaceGitModels.Status status() { return status; }
            @Override public String opDir() { return WorkspaceGitPanel.this.opDir(); }
            @Override public List<String> selectedFiles() { return WorkspaceGitPanel.this.selectedFiles(); }
            @Override public EditText commitInput() { return views.commitInput; }
            @Override public Activity activity() { return act(); }
            @Override public void onBusyChanged() { views.renderSyncBar(status, ops.busyOp()); syncSelectAllUi(); }
            @Override public void clearCheckedAndKnown() { checkedPaths.clear(); knownPaths.clear(); }
            @Override public void closeDiffView() { WorkspaceGitPanel.this.closeDiffView(); }
            @Override public void refresh() { WorkspaceGitPanel.this.refresh(); }
            @Override public void trackDialog(Dialog d) { WorkspaceGitPanel.this.trackDialog(d); }
            @Override public void toast(String msg) { WorkspaceGitPanel.this.toast(msg); }
            @Override public <T> void submit(Callable<T> t, Consumer<T> ok, Consumer<String> err) {
                WorkspaceGitPanel.this.submit(t, ok, err);
            }
        });
        this.adapter = new WorkspaceGitListAdapter(theme, new WorkspaceGitListAdapter.RowCallbacks() {
            @Override
            public void onToggleCheck(String path) {
                if (!checkedPaths.remove(path)) checkedPaths.add(path);
                renderTab();
            }
            @Override public void onOpenChangeDiff(String path) { openWorkingDiff(path); }
            @Override public void onDiscardChange(WorkspaceGitModels.FileChange ch) { ops.confirmDiscard(ch, ch.path()); }
            @Override public void onOpenCommit(String hash) { openCommitDetail(hash); }
            @Override public void onSwitchBranch(WorkspaceGitModels.Branch b) { ops.onSwitchBranch(b); }
            @Override public void onLoadMoreHistory() { loadHistory(true); }
        });
        WorkspaceGitPanelViews.Hooks hooks = new WorkspaceGitPanelViews.Hooks() {
            @Override public void onRefresh() { refresh(); }
            @Override public void onClose() { WorkspaceGitPanel.this.callbacks.onClose(); }
            @Override public void onSwitchTab(String tab) { switchTab(tab); }
            @Override public void onFetch() { ops.doFetch(); }
            @Override public void onPull() { ops.doPull(); }
            @Override public void onPush() { ops.doPush(); }
            @Override public void onToggleSelectAll() { toggleSelectAll(); }
            @Override public void onClearHistoryFilter() { historyFile = ""; loadHistory(false); }
            @Override public void onNewBranch() { ops.promptNewBranch(); }
            @Override public void onAiCommit() { ops.insertAiCommitDraft(); }
            @Override public void onCommit() { ops.doCommit(false, ""); }
        };
        WorkspaceGitDiffView.Actions diffActions = new WorkspaceGitDiffView.Actions() {
            @Override public void onBack() { back(); }
            @Override public void onOpenFile(String p, int line) { openRepoFile(p, line); }
            @Override public void onDiscardFile(String p) { ops.confirmDiscard(findChange(p), p); }
            @Override
            public void onFileHistory(String p) {
                closeDiffView();
                historyFile = p;
                activeTab = "history";
                views.tabs.setSelected("history");
                renderTab();
            }
            @Override public void onSelectCommitFile(String p) { openCommitDiff(activeCommitHash, p); }
            @Override public void onShowFullCommitDiff() { openCommitDiff(activeCommitHash, ""); }
        };
        this.views = new WorkspaceGitPanelViews(ctx, this, theme, adapter, hooks, diffActions);
        applyTheme(theme);
        if (initialDir != null && !initialDir.isEmpty()) open(initialDir, "", "changes");
    }

    public void open(String nextDir) { open(nextDir, "", "changes"); }

    public void open(String nextDir, String filePath, String initialTab) {
        if (destroyed) return;
        String clean = nextDir == null ? "" : nextDir.trim();
        if (!clean.equals(dir)) {
            views.commitInput.setText("");
            checkedPaths.clear();
            knownPaths.clear();
        }
        dir = clean;
        status = null;
        logEntries.clear();
        activeCommit = null;
        activeCommitHash = "";
        activeTab = ("history".equals(initialTab) || "branches".equals(initialTab)) ? initialTab : "changes";
        historyFile = "history".equals(activeTab) && filePath != null ? filePath : "";
        pendingOpenFile = (filePath != null && !filePath.isEmpty() && !"history".equals(activeTab)) ? filePath : "";
        views.tabs.setSelected(activeTab);
        closeDiffView();
        views.hdrSub.setText(WorkspaceFiles.name(dir));
        refresh();
    }

    public void setInsets(int l, int t, int r, int b) {
        if (getPaddingLeft() != l || getPaddingTop() != t || getPaddingRight() != r || getPaddingBottom() != b) {
            setPadding(l, t, r, b);
        }
    }

    public boolean back() {
        if (!showingDiff) return false;
        if (viewingCommitFileDiff && activeCommit != null) {
            bodyGen++;
            viewingCommitFileDiff = false;
            views.diffView.showCommit(activeCommit, NativeTheme.t("← 返回历史"));
            return true;
        }
        closeDiffView();
        return true;
    }

    public void destroy() {
        destroyed = true;
        dismissDialog();
        io.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }

    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        adapter.theme = next;
        views.applyTheme(this, next);
        syncSelectAllUi();
        views.diffView.applyTheme(next);
        if (adapter.getItemCount() > 0) adapter.notifyItemRangeChanged(0, adapter.getItemCount(), "theme");
    }

    public void refresh() {
        if (destroyed || dir.isEmpty()) return;
        if (showingDiff) closeDiffView();
        final String reqDir = dir;
        final long gen = ++statusGen;
        bodyGen++;
        views.showEmpty("ic_git_branch", UiCopy.reading(), "", null, null);
        submit(() -> backend.status(reqDir, ""), st -> onStatusLoaded(reqDir, gen, st), err -> {
            if (!destroyed && gen == statusGen && reqDir.equals(dir)) {
                status = null;
                pendingOpenFile = "";
                views.hideChrome();
                views.showEmpty("ic_warn", err, "", null, null);
            }
        });
    }

    private void onStatusLoaded(String reqDir, long gen, WorkspaceGitModels.Status st) {
        if (destroyed || gen != statusGen || !reqDir.equals(dir)) return;
        if (!st.isRepo()) {
            status = null;
            pendingOpenFile = "";
            views.hideChrome();
            String t = st.root().isEmpty() ? reqDir : st.root();
            views.hdrSub.setText(WorkspaceFiles.name(t));
            views.showEmpty("ic_git_branch", NativeTheme.t("这个文件夹还不是 git 仓库。"), t,
                NativeTheme.t("在这里建一个仓库"), () -> ops.doInitRepo(reqDir));
            return;
        }
        if (!st.rawError().isEmpty()) {
            status = null;
            pendingOpenFile = "";
            views.hideChrome();
            views.showEmpty("ic_warn", st.rawError(), "", null, null);
            return;
        }
        status = st;
        Set<String> present = new LinkedHashSet<>();
        Map<String, String> relMap = new LinkedHashMap<>();
        for (WorkspaceGitModels.FileChange f : st.changes()) {
            present.add(f.path());
            relMap.put(f.path(), f.status());
            if (!knownPaths.contains(f.path())) checkedPaths.add(f.path());
        }
        checkedPaths.retainAll(present);
        knownPaths.clear();
        knownPaths.addAll(present);
        callbacks.onGitStatusUpdated(st.root(), Map.copyOf(relMap));
        String name = WorkspaceFiles.name(opDir());
        String summary = st.changes().isEmpty()
            ? NativeTheme.t("没有改动")
            : NativeTheme.f("{0} 个文件有改动", st.changes().size());
        views.hdrSub.setText(name + " · " + summary);
        views.renderSyncBar(status, ops.busyOp());
        views.tabs.setVisibility(VISIBLE);
        renderTab();
        String pf = pendingOpenFile;
        pendingOpenFile = "";
        if (!pf.isEmpty()) openWorkingDiff(pf);
    }

    private void switchTab(String next) {
        if (next == null || next.isEmpty()) return;
        activeTab = next;
        historyFile = "";
        pendingOpenFile = "";
        closeDiffView();
        renderTab();
    }

    private void renderTab() {
        if (status == null) return;
        views.selectBar.setVisibility(GONE);
        views.filterBar.setVisibility(GONE);
        views.branchTopBar.setVisibility(GONE);
        views.commitBox.setVisibility(GONE);
        if ("history".equals(activeTab)) { loadHistory(false); return; }
        if ("branches".equals(activeTab)) { loadBranches(); return; }
        List<WorkspaceGitModels.FileChange> list = status.changes();
        if (list.isEmpty()) {
            views.showEmpty("ic_check", NativeTheme.t("工作区是干净的：上次提交之后没有改动。"), "", null, null);
            return;
        }
        views.hideEmpty();
        views.selectBar.setVisibility(VISIBLE);
        views.commitBox.setVisibility(VISIBLE);
        syncSelectAllUi();
        adapter.submitList(WorkspaceGitPanelOps.buildChangeRows(list, checkedPaths));
    }

    private void loadHistory(boolean append) {
        final String reqDir = opDir(), reqFile = historyFile;
        final long gen = ++bodyGen;
        if (!append) {
            logEntries.clear();
            logHasMore = false;
            views.showEmpty("ic_git_branch", UiCopy.reading(), "", null, null);
        }
        submit(() -> backend.log(reqDir, reqFile, 50, append ? logEntries.size() : 0, ""), page -> {
            if (destroyed || gen != bodyGen || !"history".equals(activeTab) || !reqDir.equals(opDir())) return;
            logEntries.addAll(page.entries());
            logHasMore = page.hasMore();
            views.filterBar.setVisibility(reqFile.isEmpty() ? GONE : VISIBLE);
            if (!reqFile.isEmpty()) views.filterLabel.setText(NativeTheme.f("只看 {0} 的历史", reqFile));
            if (logEntries.isEmpty()) {
                views.showEmpty("ic_git_branch", NativeTheme.t("还没有提交记录。"), "", null, null);
                return;
            }
            views.hideEmpty();
            adapter.submitList(WorkspaceGitPanelOps.buildHistoryRows(logEntries, logHasMore));
        }, err -> { if (!destroyed && gen == bodyGen) views.showEmpty("ic_warn", err, "", null, null); });
    }

    private void loadBranches() {
        final String reqDir = opDir();
        final long gen = ++bodyGen;
        views.branchTopBar.setVisibility(VISIBLE);
        views.showEmpty("ic_git_branch", UiCopy.reading(), "", null, null);
        submit(() -> backend.branches(reqDir, ""), bl -> {
            if (destroyed || gen != bodyGen || !"branches".equals(activeTab) || !reqDir.equals(opDir())) return;
            views.hideEmpty();
            adapter.submitList(WorkspaceGitPanelOps.buildBranchRows(bl));
        }, err -> { if (!destroyed && gen == bodyGen) views.showEmpty("ic_warn", err, "", null, null); });
    }

    private <T> void loadDiff(boolean cf, String bl, Callable<T> task, Consumer<T> onOk) {
        final long gen = ++bodyGen;
        showingDiff = true;
        viewingCommitFileDiff = cf;
        views.diffView.setVisibility(VISIBLE);
        views.tabBody.setVisibility(GONE);
        views.diffView.showLoading(bl);
        submit(task,
            val -> { if (!destroyed && gen == bodyGen && showingDiff) onOk.accept(val); },
            err -> { if (!destroyed && gen == bodyGen && showingDiff) views.diffView.showError(bl, err); });
    }

    private void openWorkingDiff(String rel) {
        String d = opDir(), bl = NativeTheme.t("← 返回改动列表");
        loadDiff(false, bl, () -> backend.diff(d, rel, false, ""),
            dr -> views.diffView.showDiff(dr.files(), dr.truncated(), bl, rel, true, findChange(rel) != null));
    }

    private void openCommitDetail(String h) {
        String d = opDir(), bl = NativeTheme.t("← 返回历史");
        activeCommitHash = h;
        activeCommit = null;
        loadDiff(false, bl, () -> backend.show(d, h, ""), dt -> {
            activeCommit = dt;
            views.diffView.showCommit(dt, bl);
        });
    }

    private void openCommitDiff(String h, String rel) {
        if (h == null || h.isEmpty()) return;
        String d = opDir(), bl = NativeTheme.t("← 返回这次提交");
        loadDiff(true, bl, () -> backend.diffCommit(d, h, rel, ""),
            dr -> views.diffView.showDiff(dr.files(), dr.truncated(), bl, rel, false, false));
    }

    private void closeDiffView() {
        bodyGen++;
        showingDiff = false;
        viewingCommitFileDiff = false;
        views.diffView.setVisibility(GONE);
        views.tabBody.setVisibility(VISIBLE);
    }

    private String opDir() { return (status != null && !status.root().isEmpty()) ? status.root() : dir; }

    private void toggleSelectAll() {
        if (status == null || status.changes().isEmpty()) return;
        if (checkedPaths.size() >= status.changes().size()) checkedPaths.clear();
        else for (WorkspaceGitModels.FileChange f : status.changes()) checkedPaths.add(f.path());
        renderTab();
    }

    private void syncSelectAllUi() {
        int total = status == null ? 0 : status.changes().size();
        views.syncSelectAllUi(theme, selectedFiles().size(), total, ops.busyOp() != null);
    }

    private List<String> selectedFiles() {
        if (status == null) return List.of();
        List<String> o = new ArrayList<>();
        for (WorkspaceGitModels.FileChange f : status.changes()) {
            if (checkedPaths.contains(f.path())) o.add(f.path());
        }
        return o;
    }

    private WorkspaceGitModels.FileChange findChange(String p) {
        if (status != null && p != null) {
            for (WorkspaceGitModels.FileChange f : status.changes()) {
                if (p.equals(f.path())) return f;
            }
        }
        return null;
    }

    private void openRepoFile(String rel, int line) {
        if (rel == null || rel.isEmpty()) return;
        String base = opDir();
        String full = rel.startsWith("/") ? rel : (base.endsWith("/") ? base + rel : base + "/" + rel);
        callbacks.onOpenFile(full, Math.max(0, line));
    }

    private void trackDialog(Dialog d) {
        dismissDialog();
        activeDialog = d;
        if (d != null) d.setOnDismissListener(x -> { if (activeDialog == d) activeDialog = null; });
    }

    private void dismissDialog() {
        if (activeDialog == null) return;
        try {
            activeDialog.dismiss();
        } catch (Exception ignored) {
            /* 窗口已销毁时忽略 */
        }
        activeDialog = null;
    }

    private void toast(String msg) {
        if (!destroyed && msg != null && !msg.isEmpty()) UiToast.show(getContext(), theme, msg);
    }

    private Activity act() {
        for (Context c = getContext(); c instanceof ContextWrapper cw; c = cw.getBaseContext()) {
            if (c instanceof Activity a) return a;
        }
        return getContext() instanceof Activity a ? a : null;
    }

    private <T> void submit(Callable<T> task, Consumer<T> onOk, Consumer<String> onErr) {
        if (destroyed || io.isShutdown()) return;
        try {
            io.submit(() -> {
                try {
                    T val = task.call();
                    main.post(() -> { if (!destroyed) onOk.accept(val); });
                } catch (Exception e) {
                    String m = e.getMessage();
                    String err = (m == null || m.trim().isEmpty())
                        ? UiCopy.opFailed()
                        : (m.length() > 220 ? m.substring(0, 220) + "…" : m);
                    main.post(() -> { if (!destroyed) onErr.accept(err); });
                }
            });
        } catch (RejectedExecutionException ignored) {
            /* 销毁并发期间忽略 */
        }
    }
}
