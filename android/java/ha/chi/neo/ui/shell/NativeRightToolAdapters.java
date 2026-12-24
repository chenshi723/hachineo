package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.webkit.ValueCallback;

import ha.chi.neo.ui.files.WorkspaceArchiveBackend;
import ha.chi.neo.ui.files.WorkspaceArchivePanel;
import ha.chi.neo.ui.files.WorkspaceGitBackend;
import ha.chi.neo.ui.files.WorkspaceGitPanel;
import ha.chi.neo.ui.files.WorkspaceViewerBackend;
import ha.chi.neo.ui.files.WorkspaceViewerPanel;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.model.WorkspaceGitModels;
import ha.chi.neo.ui.net.WorkspaceFileClient;
import ha.chi.neo.ui.net.WorkspaceGitClient;
import ha.chi.neo.ui.net.WorkspaceViewerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.web.BrowserToolPanel;
import ha.chi.neo.ui.web.ToolPanel;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 统一封装右栏工具面板（D 类 WebView ToolPanel 与纯原生 ui/files Git/压缩包面板），
 * 保持 ui/files 零依赖 ui/net 与 ui/web。
 */
final class NativeRightToolAdapters {
    private NativeRightToolAdapters() {}

    interface ArchivePreviewOpener {
        void open(String tempPath, String archivePath, String entryName);
    }

    interface RightPane {
        View view();
        void applyTheme(NativeTheme next);
        boolean back();
        void destroy();
        void focusHeader();
        default boolean isViewerDirty() { return false; }
        default void confirmViewerDiscard(Runnable onDiscard) { if (onDiscard != null) onDiscard.run(); }
        default boolean openInViewer(String path, int line) { return false; }
        default boolean openArchivePreviewInViewer(String tempPath, String archivePath, String entryName) { return false; }
    }

    static RightPane wrapToolPanel(ToolPanel panel) {
        return new RightPane() {
            @Override public View view() { return panel; }
            @Override public void applyTheme(NativeTheme next) { panel.applyTheme(next); }
            @Override public boolean back() { return panel.back(); }
            @Override public void destroy() { panel.destroy(); }
            @Override public void focusHeader() { panel.focusHeader(); }
        };
    }

    static RightPane wrapViewerPanel(
        Activity act, NativeTheme theme, String initialPath, int initialLine,
        String archiveBackPath, String archiveEntryName, WorkspaceViewerBackend.Callbacks callbacks
    ) {
        android.content.Context appCtx = act.getApplicationContext() != null ? act.getApplicationContext() : act;
        WorkspaceViewerBackend backend = new WorkspaceViewerBackend() {
            @Override public StatResult stat(String path) {
                WorkspaceViewerClient.StatResult r = WorkspaceViewerClient.statFile(appCtx, path);
                return new StatResult(r.ok(), r.path(), r.dir(), r.kind(), r.size(), r.mtime(), r.readonly(), r.statusCode(), r.error());
            }
            @Override public RawFileResult readRaw(String path) {
                WorkspaceViewerClient.RawFileResult r = WorkspaceViewerClient.fetchFileRaw(appCtx, path);
                return new RawFileResult(r.ok(), r.bytes(), r.contentType(), r.mtime(), r.tooLarge(), r.contentLength(), r.statusCode(), r.error());
            }
            @Override public ViewerModels.SaveOutcome save(String path, byte[] bytes, long mtime, boolean force) {
                return WorkspaceViewerClient.saveFileBytes(appCtx, path, bytes, mtime, force);
            }
            @Override public String gitDiff(String path) {
                return WorkspaceViewerClient.fetchFileGitDiff(appCtx, path);
            }
            @Override public SimpleResult installApk(String path) {
                WorkspaceViewerClient.SimpleResult r = WorkspaceViewerClient.installApk(appCtx, path);
                return new SimpleResult(r.ok(), r.message(), r.statusCode());
            }
        };
        WorkspaceViewerPanel panel = new WorkspaceViewerPanel(act, theme, backend, callbacks);
        if (archiveBackPath != null && !archiveBackPath.isEmpty()) {
            panel.openArchivePreview(initialPath, archiveBackPath, archiveEntryName);
        } else {
            panel.openFile(initialPath, initialLine);
        }
        return new RightPane() {
            @Override public View view() { return panel; }
            @Override public void applyTheme(NativeTheme next) { panel.applyTheme(next); }
            @Override public boolean back() { return panel.onBackPressed(); }
            @Override public void destroy() { panel.destroy(); }
            @Override public void focusHeader() { panel.requestFocus(); }
            @Override public boolean isViewerDirty() { return panel.isDirty(); }
            @Override public void confirmViewerDiscard(Runnable onDiscard) { panel.confirmClose(onDiscard); }
            @Override public boolean openInViewer(String path, int line) {
                panel.openFile(path, line);
                return true;
            }
            @Override public boolean openArchivePreviewInViewer(String tempPath, String arcPath, String entryName) {
                panel.openArchivePreview(tempPath, arcPath, entryName);
                return true;
            }
        };
    }

    static RightPane wrapGitPanel(
        Activity act, NativeTheme theme, String initialDir,
        Consumer<String> onInsertDraft, BiConsumer<String, Integer> onOpenFile,
        Runnable onClose, BiConsumer<String, Map<String, String>> onGitStatus
    ) {
        WorkspaceGitClient client = new WorkspaceGitClient(act);
        WorkspaceGitBackend backend = new WorkspaceGitBackend() {
            @Override public WorkspaceGitModels.Status status(String dir, String trustFp) throws IOException {
                return client.status(dir, trustFp);
            }
            @Override public WorkspaceGitModels.BranchList branches(String dir, String trustFp) throws IOException {
                return client.branchesWithRemotes(dir, trustFp);
            }
            @Override public WorkspaceGitModels.DiffResult diff(String dir, String filePath, boolean staged, String trustFp) throws IOException {
                return client.diff(dir, filePath, staged, trustFp);
            }
            @Override public WorkspaceGitModels.DiffResult diffCommit(String dir, String commitHash, String filePath, String trustFp) throws IOException {
                return client.diffCommit(dir, commitHash, filePath, trustFp);
            }
            @Override public WorkspaceGitModels.LogPage log(String dir, String filePath, int limit, int skip, String trustFp) throws IOException {
                return client.logPage(dir, filePath, limit, skip, trustFp);
            }
            @Override public WorkspaceGitModels.CommitDetail show(String dir, String hash, String trustFp) throws IOException {
                return client.show(dir, hash, trustFp);
            }
            @Override public WorkspaceGitModels.OpResult initRepo(String dir) throws IOException {
                return client.initRepo(dir);
            }
            @Override public WorkspaceGitModels.OpResult fetch(String dir, String trustFp) throws IOException {
                return client.fetch(dir, trustFp);
            }
            @Override public WorkspaceGitModels.OpResult pull(String dir, String trustFp) throws IOException {
                return client.pull(dir, trustFp);
            }
            @Override public WorkspaceGitModels.OpResult push(String dir, boolean setUpstream, String trustFp) throws IOException {
                return client.push(dir, setUpstream, trustFp);
            }
            @Override public WorkspaceGitModels.OpResult switchBranch(String dir, String branch, boolean create, String trustFp) throws IOException {
                return client.switchBranch(dir, branch, create, trustFp);
            }
            @Override public WorkspaceGitModels.OpResult commit(String dir, String message, List<String> files, String trustFp) throws IOException {
                return client.commit(dir, message, files, trustFp);
            }
            @Override public WorkspaceGitModels.OpResult discard(String dir, List<String> files, String trustFp) throws IOException {
                return client.discard(dir, files, trustFp);
            }
            @Override public WorkspaceGitModels.Identity getIdentity(String dir, String trustFp) throws IOException {
                return client.getIdentity(dir, trustFp);
            }
            @Override public WorkspaceGitModels.OpResult setIdentity(String dir, String name, String email, boolean global, String trustFp) throws IOException {
                return client.setIdentity(dir, name, email, global, trustFp);
            }
            @Override public void trustRepo(String dir, String fp) { client.trustRepo(dir, fp); }
        };
        WorkspaceGitPanel panel = new WorkspaceGitPanel(act, theme, initialDir, backend, new WorkspaceGitBackend.Callbacks() {
            @Override public void onClose() { if (onClose != null) onClose.run(); }
            @Override public void onInsertDraft(String text) { if (onInsertDraft != null) onInsertDraft.accept(text); }
            @Override public void onOpenFile(String absPath, int line) { if (onOpenFile != null) onOpenFile.accept(absPath, line); }
            @Override public void onGitStatusUpdated(String repoRoot, Map<String, String> relStatusMap) {
                if (onGitStatus != null) onGitStatus.accept(repoRoot, relStatusMap);
            }
        });
        return new RightPane() {
            @Override public View view() { return panel; }
            @Override public void applyTheme(NativeTheme next) { panel.applyTheme(next); }
            @Override public boolean back() { return panel.back(); }
            @Override public void destroy() { panel.destroy(); }
            @Override public void focusHeader() { panel.requestFocus(); }
        };
    }

    static RightPane wrapArchivePanel(
        Activity act, NativeTheme theme, String archivePath, String folderPath,
        Consumer<String> onOpenExtractedDir, ArchivePreviewOpener onOpenPreviewFile,
        Runnable onFilesMutated, Runnable onClose
    ) {
        WorkspaceFileClient client = new WorkspaceFileClient(act);
        WorkspaceArchiveBackend backend = new WorkspaceArchiveBackend() {
            @Override public WorkspaceArchiveModels.ArchiveInfo info(String path, String password) throws IOException {
                return client.archiveInfo(path, password);
            }
            @Override public WorkspaceArchiveModels.EntryPage list(String path, String subDir, String password, String encoding) throws IOException {
                return client.archiveList(path, subDir, password, encoding);
            }
            @Override public OpenResult open(String path, String subDir, String password, String encoding) throws IOException {
                WorkspaceFileClient.ArchiveOpen opened = client.archiveOpen(path, subDir, password, encoding);
                return new OpenResult(opened.info(), opened.page());
            }
            @Override public WorkspaceArchiveModels.PreviewResult preview(String path, String entryPath, String password, String encoding) throws IOException {
                return client.archivePreview(path, entryPath, password, encoding);
            }
            @Override public JobStatus startExtract(WorkspaceArchiveModels.ExtractRequest req) throws IOException {
                return toStatus(client.startExtractArchive(req));
            }
            @Override public JobStatus startCreate(WorkspaceArchiveModels.CreateRequest req) throws IOException {
                return toStatus(client.startCreateArchive(req));
            }
            @Override public JobStatus pollJob(String jobId) throws IOException {
                return toStatus(client.getArchiveJob(jobId));
            }
            @Override public boolean cancelJob(String jobId) throws IOException {
                return client.cancelArchiveJob(jobId);
            }
            @Override public List<WorkspaceFiles.Entry> listFolder(String dir) throws IOException {
                return client.list(dir, false).entries();
            }
        };
        WorkspaceArchivePanel panel = new WorkspaceArchivePanel(act, theme, backend, archivePath, folderPath,
            new WorkspaceArchiveBackend.Callbacks() {
                @Override public void onClose() { if (onClose != null) onClose.run(); }
                @Override public void onOpenExtractedDir(String dirPath) {
                    if (onOpenExtractedDir != null) onOpenExtractedDir.accept(dirPath);
                }
                @Override public void onOpenPreviewFile(String tempPath, String entryName, String srcArc) {
                    if (onOpenPreviewFile != null && tempPath != null && !tempPath.isEmpty()) {
                        onOpenPreviewFile.open(tempPath, srcArc == null ? "" : srcArc, entryName == null ? "" : entryName);
                    }
                }
                @Override public void onFilesMutated() { if (onFilesMutated != null) onFilesMutated.run(); }
            });
        return new RightPane() {
            @Override public View view() { return panel; }
            @Override public void applyTheme(NativeTheme next) { panel.applyTheme(next); }
            @Override public boolean back() { return panel.back(); }
            @Override public void destroy() { panel.destroy(); }
            @Override public void focusHeader() { panel.requestFocus(); }
        };
    }

    static final int REQ_BROWSER_FILE = 1803;

    static boolean launchBrowserFileChooser(Activity act, boolean disposed, Intent intent, ValueCallback<Uri[]> unused) {
        if (disposed || intent == null) return false;
        try {
            act.startActivityForResult(intent, REQ_BROWSER_FILE);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean onBrowserActivityResult(RightPane current, int req, int res, Intent data) {
        if (req != REQ_BROWSER_FILE) return false;
        if (current != null && current.view() instanceof BrowserToolPanel bp) bp.onFileChooserResult(res, data);
        return true;
    }

    private static WorkspaceArchiveBackend.JobStatus toStatus(WorkspaceFileClient.ArchiveJob job) {
        return new WorkspaceArchiveBackend.JobStatus(
            job.id(), job.state(), job.error(), job.wrongPassword(), job.pct(), job.dest()
        );
    }
}
