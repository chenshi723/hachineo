package ha.chi.neo.ui.files;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.concurrent.ExecutorService;

/** 原生文件查看器/编辑器面板（Markdown 双标签分块 144Hz 预览 + 代码编辑 + HTML/APK/兜底卡片 + 4 皮肤适配）。 */
public final class WorkspaceViewerPanel extends FrameLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context appCtx;
    private final WorkspaceViewerBackend backend;
    private final WorkspaceViewerBackend.Callbacks callbacks;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = WorkspaceViewerPanelHelper.newDaemon("hachineo-viewer");
    private final ExecutorService apkIo = WorkspaceViewerPanelHelper.newDaemon("hachineo-viewer-apk");
    private final WorkspaceViewerMdHelper.MdChunkAdapter mdAdapter;
    private final WorkspaceEditorPane editorPane;
    private final WorkspaceViewerPanelViews views;
    private final WorkspaceFileDialogs.DialogHolder dialogs = new WorkspaceFileDialogs.DialogHolder();

    private TextView apkInstallBtn;
    private NativeTheme theme;
    private String currentPath = "", archiveBackPath = "", archiveEntryName = "", currentMime = "";
    private ViewerModels.FileKind currentKind = ViewerModels.FileKind.TEXT;
    private long fileSize, fileMtime;
    private volatile long loadGen, mdRenderSeq;
    private boolean hostReadOnly, hasTextDoc, binarySniffed, mdPreviewActive, installingApk, compactHeader;
    private volatile boolean destroyed;
    private PopupWindow overflowPopup;

    public WorkspaceViewerPanel(Context ctx, NativeTheme theme, WorkspaceViewerBackend backend,
                                WorkspaceViewerBackend.Callbacks callbacks) {
        super(ctx);
        this.appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.theme = theme;
        this.backend = backend;
        this.callbacks = callbacks;
        this.editorPane = new WorkspaceEditorPane(ctx, theme, backend, callbacks);
        this.editorPane.setReloadRequestHandler(this::reloadCurrentFile);
        this.mdAdapter = new WorkspaceViewerMdHelper.MdChunkAdapter(theme, this::onMarkdownLink);
        this.views = new WorkspaceViewerPanelViews(ctx, this, theme, editorPane, mdAdapter,
            new WorkspaceViewerPanelViews.Hooks() {
                @Override public void onSave() { editorPane.saveNow(false, null); }
                @Override public void onShowMore() { showOverflowMenu(); }
                @Override public void onClose() { confirmClose(() -> { if (callbacks != null) callbacks.onClose(); }); }
                @Override public void onArchiveBack() {
                    confirmDiscardIfDirty(() -> {
                        if (callbacks != null && !archiveBackPath.isEmpty()) callbacks.openArchive(archiveBackPath);
                    });
                }
                @Override public void onMdTabSelected(String id) { switchMdMode(id, true); }
                @Override public void onHtmlPreview() { openHtmlInBrowser(); }
            });
        editorPane.setStateListener((d, s, ro, w) -> syncHeaderState());
        applyTheme(theme);
    }

    public void openFile(String path, int line) {
        if (destroyed || path == null || path.isEmpty()) return;
        if (path.equals(currentPath) && archiveBackPath.isEmpty() && hasTextDoc && line > 0) {
            if (currentKind == ViewerModels.FileKind.MARKDOWN && mdPreviewActive) switchMdMode("edit", false);
            editorPane.goLine(line);
            return;
        }
        confirmDiscardIfDirty(() -> startLoad(path, Math.max(0, line), "", "", false, false));
    }

    public void openArchivePreview(String tempPath, String archivePath, String entryName) {
        if (destroyed || tempPath == null || tempPath.isEmpty()) return;
        final String arc = archivePath == null ? "" : archivePath;
        final String entry = entryName == null ? "" : entryName;
        confirmDiscardIfDirty(() -> startLoad(tempPath, 0, arc, entry, false, false));
    }

    public void reloadCurrentFile() {
        if (!destroyed && !currentPath.isEmpty()) {
            startLoad(currentPath, 0, archiveBackPath, archiveEntryName, true, mdPreviewActive);
        }
    }

    public String currentPath() { return currentPath; }
    public boolean isDirty() { return !destroyed && hasTextDoc && editorPane.isDirty(); }

    public void setInsets(int l, int t, int r, int b) {
        if (getPaddingLeft() != l || getPaddingTop() != t || getPaddingRight() != r || getPaddingBottom() != b) {
            setPadding(l, t, r, b);
        }
    }

    public boolean onBackPressed() {
        if (destroyed) return false;
        if (overflowPopup != null && overflowPopup.isShowing()) { dismissPopup(); return true; }
        if (dialogs.dismissIfShowing() || editorPane.dismissDialogIfShowing()) return true;
        if (isDirty()) {
            confirmDiscardIfDirty(() -> { if (callbacks != null) callbacks.onClose(); });
            return true;
        }
        return false;
    }

    public boolean confirmClose(Runnable onConfirmed) {
        if (destroyed || !isDirty()) {
            if (!destroyed && onConfirmed != null) onConfirmed.run();
            return true;
        }
        confirmDiscardIfDirty(onConfirmed);
        return false;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        boolean n = w > 0 && w < theme.dp(360);
        if (n != compactHeader) {
            compactHeader = n;
            syncHeaderState();
        }
    }

    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        dismissPopup();
        compactHeader = getWidth() > 0 && getWidth() < next.dp(360);
        views.applyTheme(this, next, currentKind, mdAdapter, editorPane);
        if (views.infoScroll.getVisibility() == VISIBLE) renderInfoCard();
        syncHeaderState();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        dismissPopup();
        dialogs.dismiss();
    }

    public void destroy() {
        destroyed = true;
        loadGen++;
        mdRenderSeq++;
        main.removeCallbacksAndMessages(null);
        dismissPopup();
        dialogs.destroy();
        editorPane.destroy();
        io.shutdownNow();
        apkIo.shutdownNow();
    }

    private void startLoad(String path, int line, String arcPath, String entryName,
                           boolean clearDraftOnSuccess, boolean keepMdPreview) {
        if (destroyed) return;
        dismissPopup();
        dialogs.dismiss();
        final long gen = ++loadGen;
        mdRenderSeq++;
        currentPath = path;
        archiveBackPath = arcPath;
        archiveEntryName = entryName;
        currentMime = "";
        fileSize = 0L;
        fileMtime = 0L;
        hostReadOnly = !arcPath.isEmpty();
        hasTextDoc = false;
        binarySniffed = false;
        mdPreviewActive = false;
        final String nameHint = !entryName.isEmpty() && ViewerModels.extensionOf(path).isEmpty() ? entryName : path;
        currentKind = ViewerModels.classify(nameHint, "", "", 0L);
        views.resetForLoad(editorPane, mdAdapter, archiveBackPath);
        syncHeaderState();
        views.showEmpty("ic_file", NativeTheme.t("读取中…"), displayTitle(), null, null);
        if (backend == null) {
            views.showEmpty("ic_warn", NativeTheme.t("读取失败"), "", null, null);
            return;
        }
        Runnable retry = () -> startLoad(path, line, arcPath, entryName, clearDraftOnSuccess, keepMdPreview);
        boolean queued = WorkspaceViewerPanelHelper.loadFileAsync(io, main, appCtx, backend, path, nameHint, arcPath,
            line, clearDraftOnSuccess, keepMdPreview, () -> !destroyed && gen == loadGen,
            makeLoadCallbacks(path, line, clearDraftOnSuccess), retry);
        if (!queued) views.showEmpty("ic_warn", NativeTheme.t("读取失败"), "", null, null);
    }

    private void loadAsTextFallback() {
        if (destroyed || currentPath.isEmpty() || backend == null) return;
        final long gen = ++loadGen;
        mdRenderSeq++;
        final String path = currentPath;
        views.showEmpty("ic_file", NativeTheme.t("读取中…"), displayTitle(), null, null);
        WorkspaceViewerPanelHelper.loadTextFallbackAsync(io, main, appCtx, backend, path, fileSize, fileMtime,
            hostReadOnly, () -> !destroyed && gen == loadGen, makeLoadCallbacks(path, 0, false),
            this::loadAsTextFallback);
    }

    private WorkspaceViewerPanelHelper.LoadCallbacks makeLoadCallbacks(String path, int line, boolean clearDraft) {
        return new WorkspaceViewerPanelHelper.LoadCallbacks() {
            @Override public void onError(String err, Runnable retry) {
                views.showEmpty("ic_warn", err, displayTitle(), NativeTheme.t("重试"), retry);
            }
            @Override public void onDir(String dirPath) {
                views.showEmpty("ic_file", NativeTheme.t("目录"), dirPath, null, null);
            }
            @Override public void onInfoCard(ViewerModels.FileKind kind, long sz, String mime, boolean ro, boolean bin) {
                showInfoCard(kind, sz, mime, ro, bin);
            }
            @Override public void onTextLoaded(WorkspaceViewerPanelHelper.LoadedText loaded) {
                applyLoadedText(path, line, clearDraft, loaded);
            }
        };
    }

    private void applyLoadedText(String path, int line, boolean clearDraftOnSuccess,
                                 WorkspaceViewerPanelHelper.LoadedText loaded) {
        currentKind = loaded.kind();
        fileSize = loaded.effSize();
        fileMtime = loaded.effMtime();
        currentMime = loaded.mime();
        hostReadOnly = loaded.ro();
        hasTextDoc = true;
        binarySniffed = false;
        editorPane.bindDocument(
            path, loaded.decoded(), loaded.effMtime(), loaded.effSize(), loaded.ro(),
            clearDraftOnSuccess ? null : loaded.draft());
        if (clearDraftOnSuccess) editorPane.discardDraft();
        mdPreviewActive = views.applyLoadedMode(loaded.kind(), loaded.effRo(), loaded.startPreview(),
            loaded.initialChunks(), mdAdapter, editorPane.isReadOnly());
        if (line > 0) editorPane.goLine(line);
        syncHeaderState();
    }

    private void switchMdMode(String mode, boolean persist) {
        if (destroyed || !hasTextDoc || currentKind != ViewerModels.FileKind.MARKDOWN) return;
        boolean preview = !"edit".equals(mode);
        if (persist && !editorPane.isReadOnly()) {
            UiPrefsStore.putString(appCtx, WorkspaceViewerPanelHelper.PREF_MD_MODE, preview ? "preview" : "edit");
        }
        views.mdTabs.setSelected(preview ? "preview" : "edit");
        mdPreviewActive = preview;
        if (preview) renderMarkdownPreview(editorPane.getText());
        else views.showEditorPane(!editorPane.isReadOnly());
    }

    private void renderMarkdownPreview(String liveText) {
        final long gen = loadGen, seq = ++mdRenderSeq;
        final String text = liveText == null ? "" : liveText;
        views.prepareMdPreview(text.isEmpty(), mdAdapter.getItemCount() > 0, displayTitle(), mdAdapter);
        if (text.isEmpty()) return;
        WorkspaceViewerMdHelper.renderMarkdownAsync(io, main, text,
            () -> !destroyed && gen == loadGen && seq == mdRenderSeq && mdPreviewActive,
            items -> { mdAdapter.submit(items); views.showMdPreviewPane(items.isEmpty()); });
    }

    private void showInfoCard(ViewerModels.FileKind kind, long size, String mime, boolean ro, boolean sniffedBin) {
        currentKind = kind;
        fileSize = Math.max(0L, size);
        currentMime = mime == null ? "" : mime;
        hostReadOnly = ro;
        hasTextDoc = false;
        binarySniffed = sniffedBin;
        views.showInfoPane();
        renderInfoCard();
        syncHeaderState();
    }

    private void renderInfoCard() {
        views.populateInfoHeader(theme, currentKind, displayTitle(), fileSize, currentMime, hostReadOnly, binarySniffed);
        apkInstallBtn = null;
        if (currentKind == ViewerModels.FileKind.APK && !hostReadOnly) {
            apkInstallBtn = views.addInfoAction(getContext(), theme, "", "primary", this::confirmInstallApk);
            WorkspaceViewerPanelViews.syncApkBtn(apkInstallBtn, !installingApk);
        }
        if (currentKind == ViewerModels.FileKind.ARCHIVE && !hostReadOnly && callbacks != null) {
            views.addInfoAction(getContext(), theme, NativeTheme.t("打开压缩包"), "primary",
                () -> callbacks.openArchive(currentPath));
        }
        if (currentKind != ViewerModels.FileKind.TOO_LARGE && !binarySniffed
                && ViewerModels.canOpenAsTextFallback(currentPath, fileSize)) {
            views.addInfoAction(getContext(), theme, NativeTheme.t("当作文本打开"), "subtle", this::loadAsTextFallback);
        }
        if (callbacks != null && !currentPath.isEmpty()) {
            views.addInfoAction(getContext(), theme, NativeTheme.t("分享"), "ghost",
                () -> callbacks.shareFile(currentPath, currentMime));
            views.addInfoAction(getContext(), theme, NativeTheme.t("保存到…"), "ghost",
                () -> callbacks.saveAsFile(currentPath, currentMime));
            views.addInfoAction(getContext(), theme, NativeTheme.t("插入 @路径"), "ghost",
                () -> callbacks.insertPathRef(currentPath));
        }
    }

    private void openHtmlInBrowser() {
        if (destroyed || callbacks == null || currentPath.isEmpty()) return;
        final String htmlPath = currentPath;
        final long gen = loadGen;
        if (!isDirty()) { callbacks.openHtmlPreview(htmlPath); return; }
        FormControlsKit.GoldenDialog gd = newDialog(
            NativeTheme.t("预览") + " HTML", 440, NativeTheme.t("预览显示的是磁盘上的文件。先保存你的修改再预览？"));
        if (gd == null) return;
        Runnable openHtml = () -> {
            if (!destroyed && loadGen == gen && callbacks != null && htmlPath.equals(currentPath)) {
                callbacks.openHtmlPreview(htmlPath);
            }
        };
        gd.addFooterButton(NativeTheme.t("继续"), "subtle", dialogs.guard(gd, openHtml));
        gd.addFooterButton(NativeTheme.t("保存"), "primary",
            dialogs.guard(gd, () -> editorPane.saveNow(false, () -> { if (!isDirty()) openHtml.run(); })));
        dialogs.show(gd);
    }

    private void confirmInstallApk() {
        if (destroyed || installingApk || currentPath.isEmpty()) return;
        final String targetPath = currentPath;
        final long gen = loadGen;
        FormControlsKit.GoldenDialog gd = newDialog(
            NativeTheme.t("安装") + " APK", 440, displayTitle() + " · " + WorkspaceFiles.formatSize(fileSize));
        if (gd == null) return;
        TextView pathTv = WorkspaceViewerPanelHelper.makeApkPathView(gd.dialog().getContext(), theme, targetPath);
        gd.body().addView(pathTv, WorkspaceViewerPanelHelper.llp(MP, WC, 0, theme.dp(6), 0, 0, 0f));
        gd.addFooterButton(NativeTheme.t("安装"), "primary",
            dialogs.guard(gd, () -> { if (loadGen == gen) runInstallApk(targetPath); }));
        dialogs.show(gd);
    }

    private void runInstallApk(String apkPath) {
        if (destroyed || installingApk || backend == null || apkPath.isEmpty()) return;
        installingApk = true;
        WorkspaceViewerPanelViews.syncApkBtn(apkInstallBtn, false);
        boolean queued = WorkspaceViewerPanelHelper.installApkAsync(apkIo, main, backend, apkPath, out -> {
            installingApk = false;
            if (destroyed) return;
            WorkspaceViewerPanelViews.syncApkBtn(apkInstallBtn, true);
            if (!out.ok()) toast(out.message().isEmpty() ? NativeTheme.t("安装失败") : out.message());
            else if (!out.message().isEmpty()) toast(out.message());
        });
        if (!queued) {
            installingApk = false;
            WorkspaceViewerPanelViews.syncApkBtn(apkInstallBtn, true);
        }
    }

    private void confirmDiscardIfDirty(Runnable onConfirmed) {
        if (destroyed) return;
        if (!isDirty()) { if (onConfirmed != null) onConfirmed.run(); return; }
        final long gen = loadGen;
        FormControlsKit.GoldenDialog gd = newDialog(displayTitle(), 420, NativeTheme.t("有未保存的修改，丢弃？"));
        if (gd == null) return;
        Runnable afterSave = () -> {
            if (!destroyed && loadGen == gen && !isDirty() && onConfirmed != null) onConfirmed.run();
        };
        if (!editorPane.isReadOnly() && !editorPane.isSaving()) {
            gd.addFooterButton(NativeTheme.t("保存"), "subtle",
                dialogs.guard(gd, () -> editorPane.saveNow(false, afterSave)));
        }
        gd.addFooterButton(NativeTheme.t("确定"), "danger", dialogs.guard(gd, () -> {
            if (loadGen != gen) return;
            editorPane.discardChanges();
            syncHeaderState();
            if (!destroyed && onConfirmed != null) onConfirmed.run();
        }));
        dialogs.show(gd);
    }

    private FormControlsKit.GoldenDialog newDialog(String title, int maxW, String bodyMsg) {
        if (destroyed) return null;
        Activity act = WorkspaceViewerPanelHelper.findActivity(getContext());
        if (act == null || act.isFinishing() || act.isDestroyed()) return null;
        dialogs.dismiss();
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(act, theme, title, maxW);
        TextView msg = WorkspaceViewerPanelHelper.makeTv(act, false, null);
        WorkspaceViewerPanelHelper.styleTv(msg, theme, 13.5f, false, false, theme.fgSub);
        msg.setText(bodyMsg);
        gd.body().addView(msg, WorkspaceViewerPanelHelper.mw());
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", dialogs::dismiss);
        return gd;
    }

    private void showOverflowMenu() {
        if (destroyed || currentPath.isEmpty() || !views.moreBtn.isAttachedToWindow()) return;
        Activity act = WorkspaceViewerPanelHelper.findActivity(getContext());
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        dismissPopup();
        Context ctx = getContext();
        overflowPopup = WorkspaceViewerPanelHelper.showOverflowPopup(ctx, theme, views.moreBtn, menu -> {
            if (hasTextDoc) {
                WorkspaceViewerPanelHelper.addTextDocMenuRows(ctx, theme, menu, editorPane, callbacks != null,
                    this::dismissPopup, () -> callbacks.openFullDiff(currentPath),
                    () -> confirmDiscardIfDirty(this::reloadCurrentFile));
            }
            if (callbacks != null) {
                WorkspaceViewerPanelHelper.addMenuRow(ctx, theme, menu, "ic_share", NativeTheme.t("分享"),
                    this::dismissPopup, () -> callbacks.shareFile(currentPath, currentMime));
                WorkspaceViewerPanelHelper.addMenuRow(ctx, theme, menu, "ic_download", NativeTheme.t("保存到…"),
                    this::dismissPopup, () -> callbacks.saveAsFile(currentPath, currentMime));
                WorkspaceViewerPanelHelper.addMenuRow(ctx, theme, menu, "ic_open_in_new", NativeTheme.t("插入 @路径"),
                    this::dismissPopup, () -> callbacks.insertPathRef(currentPath));
            }
        }, pop -> { if (overflowPopup == pop) overflowPopup = null; });
    }

    private void syncHeaderState() {
        boolean saving = hasTextDoc && editorPane.isSaving();
        boolean ro = hasTextDoc ? editorPane.isReadOnly() : hostReadOnly;
        long sz = hasTextDoc ? editorPane.currentFileSize() : fileSize;
        if (hasTextDoc) fileSize = sz;
        views.syncHeaderState(theme, currentKind, displayTitle(), hasTextDoc, isDirty(), saving, ro,
            hostReadOnly, sz, editorPane.encodingLabel(), compactHeader);
    }

    private void onMarkdownLink(String rawUrl) {
        if (destroyed || callbacks == null) return;
        WorkspaceViewerMdHelper.dispatchMarkdownLink(rawUrl, currentPath, callbacks, this::openFile);
    }

    private String displayTitle() {
        return !archiveEntryName.isEmpty() ? archiveEntryName : ViewerModels.basenameOf(currentPath);
    }

    private void toast(String msg) {
        if (!destroyed && callbacks != null && msg != null && !msg.isEmpty()) callbacks.toast(msg);
    }

    private void dismissPopup() {
        WorkspaceViewerPanelHelper.dismissPopupSafe(overflowPopup);
        overflowPopup = null;
    }
}
