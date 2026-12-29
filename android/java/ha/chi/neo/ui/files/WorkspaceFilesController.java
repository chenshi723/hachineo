package ha.chi.neo.ui.files;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Owns directory browsing, single/multi selection, inline preview actions and request lifetimes. */
public final class WorkspaceFilesController {
    public interface Source {
        WorkspaceFiles.Directory list(String path) throws IOException;
        default WorkspaceFiles.Directory list(String path, boolean hidden) throws IOException { return list(path); }
        WorkspaceFiles.Document file(String path) throws IOException;
        WorkspaceFiles.Document diff(String path) throws IOException;
        default void createFile(String path) throws IOException { throw new IOException("unsupported"); }
        default void mkdir(String path) throws IOException { throw new IOException("unsupported"); }
        default void rename(String from, String newName) throws IOException { throw new IOException("unsupported"); }
        default void delete(String path) throws IOException { throw new IOException("unsupported"); }
    }

    public interface HostActions {
        default boolean openImage(String path) { return false; }
        default boolean openArchive(String path) { return false; }
        default void openGit() {}
        default void openPdfToolbox() {}
        default void openArchives() {}
        default void openCodeEditor(String path) {}
        default void insertPath(String path) {}
        default void openTerminal(String dir) {}
        default void pickSystemFile() {}
        default void saveAsFile(String path, String mime) {}
        default void shareFile(String path, String mime) {}
        default void compressItems(List<String> items, String destPath) {}
        default void extractArchive(String path, String destDir) {}
        default void installApk(String path) {}
        default void openMedia(String path, String mime) {}
    }

    private record Result<T>(T value, String error) {}
    private final Context context;
    private final Source source;
    private final Runnable onClose;
    private Predicate<String> tool = path -> false;
    private HostActions hostActions = new HostActions() {};
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS,
        new LinkedBlockingDeque<>(), r -> new Thread(r, "hachineo-files"));
    private final WorkspaceFileTree tree = new WorkspaceFileTree();
    private final Set<String> pickedPaths = new LinkedHashSet<>();
    private WorkspaceFilesPane pane;
    private NativeTheme theme;
    private final WorkspaceFileDialogs.DialogHolder dialogs = new WorkspaceFileDialogs.DialogHolder();
    private Future<?> directoryWork, documentWork;
    private long directoryGen, documentGen, treeGen;
    private String currentFolder = "", workingDir = "", requestedFolder = "", directoryError = "";
    private String file = "", filterQuery = "", selectedPath = "";
    private boolean followWorkingDir = true, visible, destroyed, rootLoading, showingDiff, textCandidate, showHidden, multiMode;
    private boolean storageKnown, lastStorageOk, reloadOnGatewayReady, staleStorageTree, themeDirtyForTree;
    private int left, top, right, bottom;
    private List<String> roots = List.of();
    private WorkspaceFiles.Document code, diff;
    private final Runnable deferredStorageReload = () -> { if (visible && !destroyed && reloadOnGatewayReady) reloadVisible(); };
    private final Runnable bridgeReadyListener = () -> main.post(() -> {
        if (destroyed || !reloadOnGatewayReady) return;
        reloadOnGatewayReady = false; main.removeCallbacks(deferredStorageReload);
        if (visible && file.isEmpty()) reloadVisible();
    });

    public WorkspaceFilesController(Context context, NativeTheme theme, Source source, Runnable onClose) {
        this.context = context; this.theme = theme; this.source = source; this.onClose = onClose;
        io.allowCoreThreadTimeOut(true);
    }

    public void setToolOpener(Predicate<String> opener) { tool = opener; }
    public void setHostActions(HostActions actions) { hostActions = actions == null ? new HostActions() {} : actions; }
    public String folder() { return currentFolder.isEmpty() ? workingDir : currentFolder; }
    public void browseFolder(String path) { if (visible && !destroyed) navigate(path, false); }

    public void showSource(String path) {
        if (!visible || destroyed) return;
        showTree(); file = path; textCandidate = true; selectMode(false, true);
    }

    public View view() {
        if (pane == null) {
            pane = new WorkspaceFilesPane(context, theme, new WorkspaceFilesPane.Actions() {
                @Override public void browse() { returnToTree(); }
                @Override public void reload() { reloadVisible(); }
                @Override public void close() { onClose.run(); }
                @Override public void up() { goUp(); }
                @Override public void code() { selectMode(false, false); }
                @Override public void diff() { selectMode(true, false); }
                @Override public void root(String path) { navigate(path, path.equals(workingDir)); }
                @Override public void filter(String query) { filterQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT); renderTree(); }
                @Override public void insertCurrentPath() { if (!file.isEmpty()) hostActions.insertPath(file); }
                @Override public void editCurrentFile() { if (!file.isEmpty()) hostActions.openCodeEditor(file); }
                @Override public void shareCurrentFile() { if (!file.isEmpty()) hostActions.shareFile(file, ""); }
                @Override public void toggleHidden() { showHidden = !showHidden; pane.setShowHidden(showHidden); reloadVisible(); }
                @Override public void toggleMulti() { multiMode = !multiMode; pickedPaths.clear(); if (multiMode) selectedPath = ""; renderTree(); }
                @Override public void pickSystemFile() { hostActions.pickSystemFile(); }
                @Override public void newFile() { promptCreate(false); }
                @Override public void newFolder() { promptCreate(true); }
                @Override public void openGit() { hostActions.openGit(); }
                @Override public void openPdfToolbox() { hostActions.openPdfToolbox(); }
                @Override public void openSelected() { WorkspaceFileTree.Row r = findRow(selectedPath); if (r != null) openFileRow(r); }
                @Override public void shareSelected() { WorkspaceFileTree.Row r = findRow(selectedPath); if (r != null && !r.entry().directory()) hostActions.shareFile(r.path(), ""); }
                @Override public void openSelectedMenu(View anchor) { WorkspaceFileTree.Row r = findRow(selectedPath); if (r != null) showRowMenu(r, anchor); }
                @Override public void renameSelected() { WorkspaceFileTree.Row r = findRow(selectedPath); if (r != null) promptRename(r.path(), r.entry().name(), r.entry().directory()); }
                @Override public void clearSelection() { selectedPath = ""; renderTree(); }
                @Override public void insertSelected() { onInsertFooter(); }
                @Override public void deletePicked() { confirmDeletePicked(); }
                @Override public void grantStoragePermission() { pane.launchStoragePermission(); }
                @Override public void onHostResumeCheck() { checkStoragePermissionResume(); }
            }, this::activateRow, this::onLongPressRow);
            pane.setInsets(left, top, right, bottom);
            NativeHostBridge.addBridgeReadyListener(bridgeReadyListener);
        }
        return pane;
    }

    public void applyTheme(NativeTheme next) {
        theme = next;
        if (pane != null) { pane.applyTheme(next); if (visible && file.isEmpty()) renderTree(); else themeDirtyForTree = true; }
    }
    public void onGeometryChanged() { if (pane != null) pane.dismissLocations(); dialogs.dismissPopoverIfShowing(); }

    public void setInsets(int left, int top, int right, int bottom) {
        this.left = left; this.top = top; this.right = right; this.bottom = bottom;
        if (pane != null) pane.setInsets(left, top, right, bottom);
    }

    public void setWorkingDirectory(String path) {
        String next = path != null && path.startsWith("/") ? path : "";
        if (workingDir.equals(next)) return;
        workingDir = next;
        if (visible && followWorkingDir && !requestedFolder.equals(workingDir)) navigate(workingDir, true);
        else if (visible) renderTree();
    }

    public void setVisible(boolean next) {
        if (destroyed || visible == next) return;
        visible = next;
        if (next) {
            view();
            boolean permChanged = syncStorageState();
            if (tree.root() == null) navigate(workingDir, true);
            else if (followWorkingDir && !requestedFolder.equals(workingDir)) navigate(workingDir, true);
            else if (permChanged || staleStorageTree) navigate(folder(), followWorkingDir);
            else { pane.showTree(currentFolder); renderTree(); }
        } else {
            main.removeCallbacks(deferredStorageReload);
            dialogs.dismiss(); cancelFolderRequests(); rootLoading = false; tree.cancelLoads(); showTree();
        }
    }

    public boolean back() {
        if (!visible) return false;
        if (dialogs.dismissIfShowing()) return true;
        if (!file.isEmpty()) { returnToTree(); return true; }
        if (multiMode) { multiMode = false; pickedPaths.clear(); renderTree(); return true; }
        return false;
    }

    private void returnToTree() { showTree(); if (staleStorageTree) reloadVisible(); else if (themeDirtyForTree) renderTree(); }

    private boolean syncStorageState() {
        boolean now = WorkspaceFilesPane.hasFullExternalStorageAccess(context);
        boolean changed = storageKnown && lastStorageOk != now;
        storageKnown = true; lastStorageOk = now;
        return changed;
    }

    private void checkStoragePermissionResume() {
        if (destroyed || !syncStorageState()) return;
        staleStorageTree = true;
        if (!visible || !file.isEmpty()) return;
        if (lastStorageOk) {
            reloadOnGatewayReady = true; rootLoading = true; directoryError = "";
            renderTree();
            main.removeCallbacks(deferredStorageReload);
            main.postDelayed(deferredStorageReload, 4000);
        } else reloadVisible();
    }

    private void resetSelectionAndFilter() { filterQuery = ""; selectedPath = ""; pickedPaths.clear(); pane.clearFilter(); pane.scrollTreeToTop(); }

    private void navigate(String path, boolean nextFollow) {
        if (!visible || destroyed) return;
        main.removeCallbacks(deferredStorageReload);
        cancelFolderRequests();
        showTree();
        boolean hadLoaded = tree.root() != null;
        rootLoading = true; directoryError = "";
        if (!hadLoaded) { requestedFolder = path; currentFolder = path; resetSelectionAndFilter(); renderTree(); }
        long gen = directoryGen;
        boolean hidden = showHidden;
        directoryWork = request(() -> source.list(path, hidden), result -> {
            if (!visible || gen != directoryGen) return;
            directoryWork = null;
            WorkspaceFiles.Directory data = result.value();
            if (data != null) {
                rootLoading = false; followWorkingDir = nextFollow; requestedFolder = path; currentFolder = data.path();
                roots = data.roots(); directoryError = "";
                reloadOnGatewayReady = false; staleStorageTree = false;
                resetSelectionAndFilter(); tree.reset(data); treeGen++; renderTree();
                return;
            }
            if (reloadOnGatewayReady) { rootLoading = true; renderTree(); return; }
            rootLoading = false;
            String err = result.error();
            if (hadLoaded && tree.root() != null) {
                UiToast.showBottom(context, theme, NativeTheme.f("打开目录失败：{0}", err));
            } else directoryError = err;
            renderTree();
        });
    }

    private void cancelFolderRequests() { directoryGen++; cancel(directoryWork); directoryWork = null; }

    private void goUp() {
        if (!visible || rootLoading || currentFolder.isEmpty() || "/".equals(currentFolder)) return;
        var root = tree.root(); String parent = root != null ? root.parent() : WorkspaceFiles.parent(currentFolder);
        if (!parent.equals(currentFolder)) navigate(parent, false);
    }

    /** 纯 JVM 可测行代次校验：拒绝异步 submitList 尚未落定前的旧目录行事件。 */
    public static boolean isCurrentTreeRow(long itemTreeGen, long currentTreeGen, boolean rowStillPresent) {
        return itemTreeGen == currentTreeGen && rowStillPresent;
    }

    private void activateRow(WorkspaceFileListView.RowItem item) {
        if (destroyed || !visible || !file.isEmpty() || item == null) return;
        WorkspaceFileTree.Row row = item.row();
        if (row == null || !isCurrentTreeRow(item.treeGen(), treeGen, findRow(row.path()) != null)) return;
        if (multiMode) { if (!pickedPaths.remove(row.path())) pickedPaths.add(row.path()); renderTree(); return; }
        if (row.entry().directory()) { navigate(row.path(), false); return; }
        selectedPath = row.path(); renderTree(); openFileRow(row);
    }

    private void openFileRow(WorkspaceFileTree.Row row) {
        if (WorkspaceFileActionsHelper.openFileRow(row, hostActions, tool)) return;
        file = row.path(); textCandidate = row.entry().textCandidate(); selectMode(false, true);
    }

    private void onInsertFooter() {
        if (multiMode) {
            String payload = WorkspaceFileActionsHelper.buildMultiInsertPayload(pickedPaths, this::findRow);
            if (payload.isEmpty()) return;
            hostActions.insertPath(payload); multiMode = false; pickedPaths.clear(); onClose.run(); return;
        }
        if (!selectedPath.isEmpty()) { hostActions.insertPath(selectedPath); onClose.run(); }
    }

    private void confirmDeletePicked() {
        if (destroyed || pickedPaths.isEmpty()) return;
        List<String> targets = new ArrayList<>(pickedPaths);
        WorkspaceFileDialogTransition.showBatchDeleteConfirm(context, theme, targets.size(), () -> runOptimisticDelete(targets), dialogs);
    }

    private void promptRename(String path, String currentName, boolean dir) {
        if (destroyed) return;
        WorkspaceFileDialogTransition.showNamePrompt(context, theme, "重命名", currentName, WorkspaceFiles.parent(path), "ic_tool_edit", dir,
            next -> runMutation(() -> { source.rename(path, next); return null; }, NativeTheme.t("已重命名")), dialogs);
    }

    private void onLongPressRow(WorkspaceFileListView.RowItem item, View anchor) {
        if (destroyed || !visible || !file.isEmpty() || item == null) return;
        WorkspaceFileTree.Row row = item.row();
        if (row != null && isCurrentTreeRow(item.treeGen(), treeGen, findRow(row.path()) != null)) showRowMenu(row, anchor);
    }

    private void showRowMenu(WorkspaceFileTree.Row row, View anchor) {
        WorkspaceFileActionsHelper.showRowMenu(context, theme, anchor, row, hostActions, new WorkspaceFileActionsHelper.RowOps() {
            @Override public void openFolder(String path) { navigate(path, false); }
            @Override public void rename(String path, String currentName, boolean dir) { promptRename(path, currentName, dir); }
            @Override public void delete(String path, boolean dir) {
                if (destroyed) return;
                WorkspaceFileDialogTransition.showDeleteConfirm(context, theme, path, dir,
                    () -> runOptimisticDelete(List.of(path)), dialogs);
            }
            @Override public void showDialog(ha.chi.neo.ui.widgets.FormControlsKit.GoldenDialog gd) { dialogs.show(gd); }
        }, dialogs);
    }

    private void promptCreate(boolean dir) {
        if (destroyed) return;
        String base = folder();
        if (base == null || !base.startsWith("/")) return;
        WorkspaceFileDialogTransition.showNamePrompt(context, theme, dir ? "新建文件夹" : "新建文件", "", base, dir ? "ic_folder_plus" : "ic_file_plus", dir, name -> {
            String target = "/".equals(base) ? ("/" + name) : (base + "/" + name);
            runMutation(() -> { if (dir) source.mkdir(target); else source.createFile(target); return null; },
                dir ? NativeTheme.t("已创建文件夹") : NativeTheme.t("已创建文件"));
        }, dialogs);
    }

    /** 乐观删除：同步清空选中条并从列表即时移除目标项，后台逐项落盘删除；仅失败项回滚并底部提示。 */
    private void runOptimisticDelete(List<String> targets) {
        if (destroyed || targets == null || targets.isEmpty()) return;
        if (targets.contains(selectedPath)) selectedPath = "";
        pickedPaths.removeAll(targets);
        long dirGen = directoryGen;
        List<WorkspaceFileTree.RemovedEntry> snapshot = tree.removePaths(targets);
        treeGen++; renderTree();
        request(() -> WorkspaceFileActionsHelper.executeDeletes(source, targets), res -> {
            WorkspaceFileActionsHelper.BatchDeleteOutcome out = res.value();
            if (!res.error().isEmpty()) {
                if (directoryGen == dirGen && tree.restoreRemoved(snapshot)) { treeGen++; renderTree(); }
                UiToast.showBottom(context, theme, res.error()); return;
            }
            if (out != null && !out.failedPaths().isEmpty()) {
                var toRestore = WorkspaceFileActionsHelper.selectFailedEntries(snapshot, out.failedPaths());
                if (directoryGen == dirGen && tree.restoreRemoved(toRestore)) { treeGen++; renderTree(); }
                UiToast.showBottom(context, theme, out.firstError()); return;
            }
            UiToast.showBottom(context, theme, NativeTheme.t("已删除"));
        });
    }

    private void runMutation(Callable<Void> action, String okMsg) {
        if (destroyed) return;
        request(action, res -> {
            if (!res.error().isEmpty()) { UiToast.showBottom(context, theme, res.error()); return; }
            UiToast.showBottom(context, theme, okMsg); reloadVisible();
        });
    }

    private WorkspaceFileTree.Row findRow(String path) { return tree.findRow(path); }

    private void renderTree() {
        themeDirtyForTree = false;
        var root = tree.root();
        List<WorkspaceFileTree.Row> filtered = WorkspaceFileActionsHelper.filterRows(tree.rows(), filterQuery);
        WorkspaceFileTree.Row selRow = findRow(selectedPath);
        if (selRow == null) selectedPath = "";
        List<WorkspaceFileListView.RowItem> items = new ArrayList<>(filtered.size());
        for (WorkspaceFileTree.Row r : filtered) {
            items.add(new WorkspaceFileListView.RowItem(r, !multiMode && r.path().equals(selectedPath),
                multiMode, multiMode && pickedPaths.contains(r.path()), treeGen));
        }
        String status = rootLoading ? UiCopy.loading() : !directoryError.isEmpty() ? UiCopy.loadFailed(directoryError)
            : items.isEmpty() ? NativeTheme.t(filterQuery.isEmpty() ? "空目录" : "没有匹配项") : "";
        boolean canUp = !rootLoading && !currentFolder.isEmpty() && !"/".equals(currentFolder)
            && (root == null || !root.path().equals(root.parent()));
        pane.setDirectoryView(currentFolder, canUp, root != null && root.truncated(), roots, items, status, selRow, multiMode, pickedPaths.size());
    }

    private void showTree() {
        documentGen++; cancel(documentWork); documentWork = null; file = ""; code = null; diff = null;
        if (pane != null) pane.showTree(currentFolder);
    }

    public void reloadVisible() {
        if (!visible) return;
        if (file.isEmpty()) navigate(currentFolder.isEmpty() ? workingDir : currentFolder, followWorkingDir);
        else selectMode(showingDiff, true);
    }

    private void selectMode(boolean nextDiff, boolean force) {
        if (!visible || file.isEmpty()) return;
        if (!force && showingDiff == nextDiff && documentWork != null && !documentWork.isDone()) return;
        showingDiff = nextDiff; long gen = ++documentGen; cancel(documentWork); documentWork = null; String path = file;
        if (!nextDiff && !textCandidate) { pane.showPreview(path, false, null, NativeTheme.t("此文件类型暂不支持预览")); return; }
        WorkspaceFiles.Document cached = nextDiff ? diff : code;
        if (!force && cached != null) { renderDocument(path, nextDiff, cached, ""); return; }
        if (nextDiff) diff = null; else code = null;
        pane.showPreview(path, nextDiff, null, UiCopy.loading());
        documentWork = request(() -> nextDiff ? source.diff(path) : source.file(path), result -> {
            if (!visible || gen != documentGen) return;
            documentWork = null; if (nextDiff) diff = result.value(); else code = result.value();
            renderDocument(path, nextDiff, result.value(), result.error());
        });
    }

    private void renderDocument(String path, boolean diffMode, WorkspaceFiles.Document data, String error) {
        String status = !error.isEmpty() ? UiCopy.loadFailed(error)
            : data.partial() ? NativeTheme.t("只显示开头的一部分")
            : data.block().code().isEmpty() ? NativeTheme.t(diffMode ? "没有未提交的改动" : "文件是空的") : "";
        pane.showPreview(path, diffMode, data, status);
    }

    private <T> Future<?> request(Callable<T> body, Consumer<Result<T>> receive) {
        if (destroyed || io.isShutdown()) return null;
        try {
            return io.submit(() -> {
                Result<T> result;
                try { result = new Result<>(body.call(), ""); }
                catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) return;
                    String detail = e.getMessage();
                    if (detail == null || detail.trim().isEmpty()) detail = UiCopy.readFailed();
                    result = new Result<>(null, detail.length() > 220 ? detail.substring(0, 220) + "…" : detail);
                }
                Result<T> done = result;
                if (!Thread.currentThread().isInterrupted()) main.post(() -> { if (!destroyed) receive.accept(done); });
            });
        } catch (RejectedExecutionException ignored) { return null; /* 销毁并发期间忽略迟到提交 */ }
    }

    private void cancel(Future<?> work) {
        if (work == null) return;
        work.cancel(true);
        if (work instanceof Runnable task) io.remove(task);
    }

    public void destroy() {
        destroyed = true; NativeHostBridge.removeBridgeReadyListener(bridgeReadyListener);
        dialogs.destroy(); cancelFolderRequests(); showTree(); io.shutdownNow(); main.removeCallbacksAndMessages(null);
    }
}
