package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Intent;
import android.view.View;
import ha.chi.neo.ui.theme.UiToast;

import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.files.WorkspaceFilesController;
import ha.chi.neo.ui.files.WorkspaceViewerBackend;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.PathTarget;
import ha.chi.neo.ui.model.ToolBrowserPolicy;
import ha.chi.neo.ui.model.ToolDocument;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.net.WorkspaceFileClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.web.BrowserToolPanel;
import ha.chi.neo.ui.web.DocumentToolPanel;
import ha.chi.neo.ui.web.PdfToolboxPanel;
import ha.chi.neo.ui.web.ToolPanel;

import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Dev-only non-terminal tool router. Owns one right-side pane and its choice dialogs. */
public final class NativeWorkspaceTools {
    private final Activity act;
    private final WorkspaceColumns columns;
    private final WorkspaceFilesController files;
    private final ComposerView composer;
    private final NativeChatView chatView;
    private final Supplier<ChatState> state;
    private final Runnable beforeOpen, showFiles;
    private final PdfFileChooser pdfFiles;
    private final ExecutorService statIo = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "tools-path-stat"); t.setDaemon(true); return t; });
    private final PdfToolboxPanel.Jobs pdfJobs = new PdfToolboxPanel.Jobs() {
        private volatile String id = "";
        @Override public String latest() { return id; }
        @Override public void remember(String next) { id = next; }
    };
    private NativeRightToolAdapters.RightPane current;
    private NativeTheme theme;
    private Runnable pickSystemFileAction;
    private BiPredicate<String, String> saveAsHandler;
    private boolean disposed;
    private long routeGen;

    NativeWorkspaceTools(Activity act, NativeTheme theme, WorkspaceColumns columns, WorkspaceFilesController files,
                         ComposerView composer, NativeChatView chatView, Supplier<ChatState> state,
                         Runnable beforeOpen, Runnable showFiles, Consumer<String> openTerminal) {
        this.act = act;
        this.theme = theme;
        this.columns = columns;
        this.files = files;
        this.composer = composer;
        this.chatView = chatView;
        this.state = state;
        this.beforeOpen = beforeOpen;
        this.showFiles = showFiles;
        pdfFiles = new PdfFileChooser(act, () -> this.theme);
        files.setToolOpener(this::openFileFromTree);
        files.setHostActions(new WorkspaceFilesController.HostActions() {
            @Override public boolean openImage(String path) {
                if (disposed || path == null || path.isEmpty()) return false;
                ImageBlock blk = new ImageBlock("fs:" + path, "", "assistant", path, "", WorkspaceFiles.name(path), 0, 0, false);
                ChatLightboxDialog.show(act, blk, chatView.imageLoader(), NativeWorkspaceTools.this.theme, NativePathRouteHelper.LIGHTBOX_SHARE);
                return true;
            }
            @Override public boolean openArchive(String path) { return !disposed && NativeWorkspaceTools.this.openArchive(path); }
            @Override public void openGit() { openGitForFiles(); }
            @Override public void openPdfToolbox() { openPdfTools(""); }
            @Override public void openArchives() { openArchiveFolder(files.folder()); }
            @Override public void openCodeEditor(String path) { NativeWorkspaceTools.this.openCodeEditor(path, 0); }
            @Override public void insertPath(String path) {
                if (disposed || path == null || path.isEmpty()) return;
                try { draft().accept("@" + path); } catch (IllegalStateException ignored) { /* draft() already toasted */ }
            }
            @Override public void openTerminal(String dir) { if (!disposed && openTerminal != null) openTerminal.accept(dir); }
            @Override public void pickSystemFile() { if (!disposed && pickSystemFileAction != null) pickSystemFileAction.run(); }
            @Override public void saveAsFile(String path, String mime) { if (!disposed && saveAsHandler != null) saveAsHandler.test(path, mime); }
            @Override public void shareFile(String path, String mime) { if (!disposed) NativePathRouteHelper.shareFile(act, path, mime); }
            @Override public void compressItems(List<String> items, String destPath) {
                if (!disposed) NativePathRouteHelper.compressItems(act, items, destPath, files::reloadVisible);
            }
            @Override public void extractArchive(String path, String destDir) {
                if (!disposed) NativePathRouteHelper.extractArchive(act, path, destDir, files::reloadVisible);
            }
            @Override public void installApk(String path) { if (!disposed) NativePathRouteHelper.installApk(act, path); }
            @Override public void openMedia(String path, String mime) { if (!disposed) NativePathRouteHelper.openMedia(act, path, mime); }
        });
    }

    void setPickSystemFileAction(Runnable action) { pickSystemFileAction = action; }
    void setSaveAsHandler(BiPredicate<String, String> handler) { saveAsHandler = handler; }
    View current() { return current == null ? null : current.view(); }
    void focusCurrentHeader() { if (current != null) current.focusHeader(); }
    void applyTheme(NativeTheme next) { theme = next; if (current != null) current.applyTheme(next); }

    public static boolean requiresDirtyConfirm(boolean hasPanel, boolean isSurfaceViewer, boolean isDirty) {
        return hasPanel && isSurfaceViewer && isDirty;
    }

    public static PathTarget preserveProgrammaticPath(String rawPath, PathTarget parsed) {
        if (rawPath != null && rawPath.startsWith("/") && !rawPath.equals(rawPath.trim())
                && parsed != null && rawPath.trim().equals(parsed.path())) {
            return new PathTarget(rawPath, parsed.line(), parsed.kind());
        }
        return parsed;
    }

    private void runAfterDirtyCheck(Runnable nextAction) {
        if (disposed) return;
        if (current != null && requiresDirtyConfirm(true, true, current.isViewerDirty())) {
            current.confirmViewerDiscard(() -> { if (!disposed) nextAction.run(); });
            return;
        }
        nextAction.run();
    }

    private void show(Supplier<ToolPanel> panel) {
        showRightPane(() -> NativeRightToolAdapters.wrapToolPanel(panel.get()));
    }

    private void showRightPane(Supplier<NativeRightToolAdapters.RightPane> paneFactory) {
        routeGen++;
        runAfterDirtyCheck(() -> { closeImmediate(); beforeOpen.run(); current = paneFactory.get(); columns.setTool(current.view()); });
    }

    private boolean openFileFromTree(String path) {
        if (disposed || path == null || path.isEmpty()) return false;
        if (ToolDocument.of(path) != null) return openFile(path);
        return openFileViewer(path, 0);
    }

    boolean openFile(String path) {
        var file = ToolDocument.of(path);
        if (file == null || disposed) return false;
        if (file.kind() == ToolDocument.Kind.HTML) {
            var append = draft();
            show(() -> new BrowserToolPanel(act, theme, file, this::close, () -> openFileViewer(file.path(), 0),
                append, "", () -> NativePathRouteHelper.shareFile(act, file.path(), "text/html"),
                (it, cb) -> NativeRightToolAdapters.launchBrowserFileChooser(act, disposed, it, cb)));
        } else {
            Runnable toolbox = file.kind() == ToolDocument.Kind.PDF ? () -> openPdfTools(file.path()) : null;
            show(() -> new DocumentToolPanel(act, theme, file, this::close, toolbox,
                () -> NativePathRouteHelper.shareFile(act, file.path(), "")));
        }
        return true;
    }

    public static PathTarget resolveClassifiedLocal(NativeChatView.LinkAction link) {
        if (link == null) return null;
        if (!link.exactPath().isEmpty()) return PathTarget.ofExactPath(link.exactPath(), link.line());
        String t = link.target();
        if (t == null || t.isEmpty()) return null;
        return (t.startsWith("/") && new File(t).exists())
            ? PathTarget.ofExactPath(t, 0) : PathTarget.parseClassifiedLocal(t, 0);
    }

    public static PathTarget resolveOpenPath(String rawPath, int explicitLine) {
        if (rawPath == null || rawPath.isEmpty()) return null;
        if (rawPath.startsWith("/")) {
            return (new File(rawPath).exists() || explicitLine > 0)
                ? PathTarget.ofExactPath(rawPath, explicitLine)
                : preserveProgrammaticPath(rawPath, PathTarget.parseBareLocal(rawPath));
        }
        return PathTarget.parse(rawPath, explicitLine);
    }

    boolean openLink(NativeChatView.LinkAction link) {
        if (link == null) return false;
        if (link.kind() == NativeChatView.LinkKind.LOCAL_IMAGE || link.kind() == NativeChatView.LinkKind.LOCAL_FILE) {
            if (disposed) return false;
            if (!link.exactPath().isEmpty()) return openResolvedTarget(PathTarget.ofExactPath(link.exactPath(), link.line()));
            String t = link.target();
            if (t == null || t.isEmpty()) return false;
            return t.startsWith("/") ? resolveAndOpenAsync(() -> resolveClassifiedLocal(link))
                : openResolvedTarget(PathTarget.parseClassifiedLocal(t, 0));
        }
        if (link.kind() != NativeChatView.LinkKind.EXTERNAL) return false;
        var url = ToolBrowserPolicy.webUrl(link.target());
        if (url == null) return false; // Keep the existing handler for non-HTTP intents.
        browser(url.toASCIIString());
        return true;
    }

    boolean openPath(String rawPath, int explicitLine) {
        if (disposed || rawPath == null || rawPath.isEmpty()) return false;
        if (rawPath.startsWith("/") && explicitLine <= 0) return resolveAndOpenAsync(() -> resolveOpenPath(rawPath, 0));
        return openResolvedTarget(resolveOpenPath(rawPath, explicitLine));
    }

    private boolean openResolvedTarget(PathTarget target) {
        if (target == null || target.path().isEmpty()) return false;
        if (target.kind() == PathTarget.Kind.DIRECTORY) { openDirectory(target.path()); return true; }
        return resolveAndOpenAsync(() -> target);
    }

    private boolean resolveAndOpenAsync(Supplier<PathTarget> targetResolver) {
        if (disposed || statIo.isShutdown()) return false;
        final long gen = ++routeGen;
        try {
            statIo.execute(() -> {
                PathTarget target = targetResolver.get();
                if (target == null || target.path().isEmpty()) return;
                if (target.kind() == PathTarget.Kind.DIRECTORY) { postIfRouteCurrent(gen, () -> openDirectory(target.path())); return; }
                File local = new File(target.path());
                boolean isDir = local.isDirectory(), exists = isDir || local.exists();
                if (isDir) { postIfRouteCurrent(gen, () -> openDirectory(target.path())); return; }
                if (!exists && target.kind() == PathTarget.Kind.TEXT_OR_CODE) {
                    try {
                        WorkspaceFileClient.Stat st = new WorkspaceFileClient(act).stat(target.path());
                        postIfRouteCurrent(gen, () -> {
                            if (st.dir()) openDirectory(st.path());
                            else {
                                PathTarget resolved = PathTarget.ofExactPath(st.path(), target.line());
                                routeFileTarget(resolved != null ? resolved : target, st.size(), st.readonly());
                            }
                        });
                    } catch (Exception e) {
                        postIfRouteCurrent(gen, () -> {
                            String msg = e.getMessage(), trimmed = msg == null ? "" : msg.trim();
                            String notice = "not found".equalsIgnoreCase(trimmed)
                                ? (NativeTheme.t("文件不存在：") + WorkspaceFiles.name(target.path()))
                                : UiCopy.loadFailed(trimmed.isEmpty() ? UiCopy.readFailed() : trimmed);
                            UiToast.show(act, theme, notice);
                        });
                    }
                    return;
                }
                long len = local.isFile() ? local.length() : -1L;
                postIfRouteCurrent(gen, () -> routeFileTarget(target, len, false));
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ignored) { /* 销毁阶段忽略 */ return false; }
    }

    private void postIfRouteCurrent(long gen, Runnable action) {
        act.runOnUiThread(() -> { if (!disposed && gen == routeGen && !act.isFinishing() && !act.isDestroyed()) action.run(); });
    }

    void openDirectory(String path) {
        if (disposed || path == null || path.isEmpty()) return;
        routeGen++;
        runAfterDirtyCheck(() -> { closeImmediate(); showFiles.run(); files.browseFolder(path); });
    }

    private boolean routeFileTarget(PathTarget target, long knownSize, boolean readonly) {
        switch (target.kind()) {
            case DIRECTORY -> { openDirectory(target.path()); return true; }
            case IMAGE -> {
                ChatLightboxDialog.show(act, new ImageBlock("path:" + target.path().hashCode(), "",
                    "assistant", target.path(), "", WorkspaceFiles.name(target.path()), 0, 0, false),
                    chatView.imageLoader(), theme, NativePathRouteHelper.LIGHTBOX_SHARE);
                return true;
            }
            case APK -> { NativePathRouteHelper.installApk(act, target.path()); return true; }
            case ARCHIVE -> { return openArchive(target.path()); }
            case DOCUMENT -> {
                ToolDocument doc = ToolDocument.of(target.path());
                if (target.line() > 0 && doc != null && doc.kind() == ToolDocument.Kind.HTML) {
                    return openFileViewer(target.path(), target.line());
                }
                return openFile(target.path());
            }
            case MEDIA -> { NativePathRouteHelper.openMedia(act, target.path(), target.mimeHint()); return true; }
            case TEXT_OR_CODE -> { return openFileViewer(target.path(), target.line()); }
        }
        return false;
    }

    boolean openArchive(String path) {
        if (disposed || path == null || path.isEmpty()) return false;
        if (PathTarget.isApkPath(path)) { NativePathRouteHelper.installApk(act, path); return true; }
        String parent = WorkspaceFiles.parent(path);
        showRightPane(() -> NativeRightToolAdapters.wrapArchivePanel(act, theme, path,
            parent == null ? currentWorkspace() : parent, this::openDirectory, this::openArchiveEntryPreview, files::reloadVisible, this::close));
        return true;
    }

    void openArchiveFolder(String dir) {
        if (disposed) return;
        String target = (dir == null || dir.isEmpty()) ? currentWorkspace() : dir;
        showRightPane(() -> NativeRightToolAdapters.wrapArchivePanel(act, theme, "", target,
            this::openDirectory, this::openArchiveEntryPreview, files::reloadVisible, this::close));
    }

    private void openArchiveEntryPreview(String tempPath, String archivePath, String entryName) {
        if (disposed || tempPath == null || tempPath.isEmpty()) return;
        String hint = (entryName != null && !entryName.isEmpty()) ? entryName : tempPath;
        String probe = hint.startsWith("/") ? hint : ("/" + hint);
        PathTarget pt = PathTarget.ofExactPath(probe, 0);
        ToolDocument doc = ToolDocument.of(probe);
        if (pt != null && (pt.kind() == PathTarget.Kind.IMAGE || pt.kind() == PathTarget.Kind.MEDIA || pt.kind() == PathTarget.Kind.APK)) {
            openPath(tempPath, 0); return;
        }
        if (doc != null && doc.kind() != ToolDocument.Kind.HTML) { openFile(tempPath); return; }
        if (current != null && current.openArchivePreviewInViewer(tempPath, archivePath, entryName)) return;
        showRightPane(() -> NativeRightToolAdapters.wrapViewerPanel(act, theme, tempPath, 0, archivePath, entryName, viewerCallbacks()));
    }

    boolean openFileViewer(String path, int line) {
        if (disposed || path == null || path.isEmpty()) return false;
        if (current != null && current.openInViewer(path, line)) return true;
        showRightPane(() -> NativeRightToolAdapters.wrapViewerPanel(act, theme, path, line, "", "", viewerCallbacks()));
        return true;
    }

    private WorkspaceViewerBackend.Callbacks viewerCallbacks() {
        return new WorkspaceViewerBackend.Callbacks() {
            @Override public void openHtmlPreview(String htmlPath) { openFile(htmlPath); }
            @Override public void openExternalUrl(String url) { browser(url); }
            @Override public void openArchive(String archivePath) { NativeWorkspaceTools.this.openArchive(archivePath); }
            @Override public void shareFile(String p, String mime) { NativePathRouteHelper.shareFile(act, p, mime == null ? "" : mime); }
            @Override public void saveAsFile(String p, String mime) { if (saveAsHandler != null) saveAsHandler.test(p, mime == null ? "" : mime); }
            @Override public void insertPathRef(String p) {
                if (p == null || p.isEmpty()) return;
                try { draft().accept("@" + p); } catch (IllegalStateException ignored) { /* draft() already toasted */ }
            }
            @Override public void toast(String msg) { if (msg != null && !msg.isEmpty()) UiToast.show(act, theme, msg); }
            @Override public void onFileSaved(String p) { files.reloadVisible(); }
            @Override public void openFullDiff(String p) {
                openGit(p != null && p.startsWith("/") ? WorkspaceFiles.parent(p) : currentWorkspace());
            }
            @Override public void onClose() { close(); }
        };
    }

    void openCodeEditor(String path, int line) {
        if (disposed || path == null || path.isEmpty()) return;
        openFileViewer(path, line);
    }

    void browser() { browser(""); }
    void browser(String url) {
        var append = draft();
        show(() -> new BrowserToolPanel(act, theme, null, this::close, null, append, url, null,
            (it, cb) -> NativeRightToolAdapters.launchBrowserFileChooser(act, disposed, it, cb)));
    }
    boolean onActivityResult(int req, int res, Intent data) {
        return NativeRightToolAdapters.onBrowserActivityResult(current, req, res, data);
    }

    private String currentWorkspace() {
        String workspace = state.get().cwd();
        return workspace.isEmpty() ? files.folder() : workspace;
    }

    void openGitForFiles() { String cwd = files.folder(); openGit(cwd.isEmpty() ? state.get().cwd() : cwd); }

    void openGit(String workspaceOverride) {
        if (disposed) return;
        var append = draft();
        String pinned = (workspaceOverride == null || workspaceOverride.isEmpty()) ? currentWorkspace() : workspaceOverride;
        showRightPane(() -> NativeRightToolAdapters.wrapGitPanel(
            act, theme, pinned, text -> {
                try { append.accept(text); } catch (IllegalStateException ignored) { /* draft() already toasted */ }
            }, this::openPath, this::close, null
        ));
    }

    void openPdfTools(String file) {
        show(() -> new PdfToolboxPanel(act, theme, file, files.folder(), pdfJobs, this::close, pdfFiles::show, target -> {
            if (target.endsWith("/")) {
                close(); showFiles.run(); files.browseFolder(target.substring(0, target.length() - 1));
            } else openFile(target);
        }, target -> NativePathRouteHelper.shareFile(act, target, "")));
    }

    private Consumer<String> draft() {
        var owner = state.get();
        return text -> {
            var active = state.get();
            if (disposed) return;
            if (owner.viewGen() != active.viewGen() || !owner.sessionId().equals(active.sessionId())) {
                toast(NativeTheme.t("会话已切换，未插入草稿"));
                throw new IllegalStateException("Draft owner changed");
            }
            if (!composer.appendToolDraft(owner.sessionId(), text)) {
                toast(NativeTheme.t("未能插入草稿"));
                throw new IllegalStateException("Draft rejected");
            }
            toast(NativeTheme.t("已插入草稿，尚未发送"));
        };
    }

    private void toast(String message) { UiToast.show(act, theme, message); }

    boolean back() {
        if (current == null) return false;
        if (!current.back()) close();
        return true;
    }

    public static void closeThenCore(boolean disposed, boolean hasCurrent, boolean needsConfirm,
                                     Consumer<Runnable> confirmDiscard, Runnable closeImmediate, Runnable afterClosed) {
        if (disposed) return;
        if (!hasCurrent) { afterClosed.run(); return; }
        if (needsConfirm) { confirmDiscard.accept(() -> { closeImmediate.run(); afterClosed.run(); }); return; }
        closeImmediate.run();
        afterClosed.run();
    }

    void closeThen(Runnable afterClosed) {
        Runnable next = afterClosed == null ? () -> {} : afterClosed;
        boolean needsConfirm = current != null && requiresDirtyConfirm(true, true, current.isViewerDirty());
        closeThenCore(disposed, current != null, needsConfirm,
            cb -> current.confirmViewerDiscard(() -> { if (!disposed) cb.run(); }),
            this::closeImmediate, next);
    }

    boolean close() {
        if (current == null) return false;
        if (requiresDirtyConfirm(true, true, current.isViewerDirty())) {
            current.confirmViewerDiscard(this::closeImmediate);
            return false;
        }
        return closeImmediate();
    }

    private boolean closeImmediate() {
        routeGen++;
        if (current == null) return false;
        pdfFiles.close();
        var panel = current;
        current = null;
        panel.destroy();
        columns.setTool(null);
        return true;
    }

    void destroy() { disposed = true; routeGen++; closeImmediate(); pdfFiles.close(); statIo.shutdownNow(); }
}
