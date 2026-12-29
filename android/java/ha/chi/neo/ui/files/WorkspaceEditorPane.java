package ha.chi.neo.ui.files;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** 原生等宽代码/文本编辑器（144Hz 视口裁剪行号与 Git Hunk 槽 + 异步草稿/编码/Diff + X-Mtime/409 冲突弹窗 + 无焦点 goLine）。 */
public final class WorkspaceEditorPane extends LinearLayout {
    public interface StateListener {
        void onEditorStateChanged(boolean dirty, boolean saving, boolean readOnly, boolean wrap);
    }

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String PREF_WRAP = "cc.vw.wrap";
    private static final long DRAFT_DEBOUNCE_MS = 800L;
    private static final long GUTTER_DEBOUNCE_MS = 60L;
    private static final long HI_CLEAR_MS = 1800L;

    private final Context appCtx;
    private final WorkspaceViewerBackend backend;
    private final WorkspaceViewerBackend.Callbacks callbacks;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService draftIo = WorkspaceEditorPaneHelper.SHARED_DRAFT_IO;
    private final ExecutorService saveIo = WorkspaceEditorPaneHelper.newDaemon("hachineo-editor-save");
    private final ExecutorService diffIo = WorkspaceEditorPaneHelper.newDaemon("hachineo-editor-diff");
    private final WorkspaceEditorPaneViews views;
    private final WorkspaceFileDialogs.DialogHolder dialogs = new WorkspaceFileDialogs.DialogHolder();
    private final Runnable draftSaveTask = this::flushDraftNow;
    private final Runnable gutterRebuildTask = this::rebuildGutterNow;
    private final Runnable clearHiTask;

    private NativeTheme theme;
    private StateListener stateListener;
    private Runnable reloadRequestHandler;
    private ViewerModels.DraftPayload pendingDraft;
    private String currentPath = "";
    private String encodingLabel = "UTF-8";
    private boolean hasUtf8Bom, pureCrlf, readOnly, dirty, saving, ready, wrap, suppressText;
    private volatile boolean destroyed;
    private volatile long docGen, diffSeq;
    private long baseMtime, fileSize, textGen;
    private int pendingGoLine;

    public WorkspaceEditorPane(Context ctx, NativeTheme theme, WorkspaceViewerBackend backend,
                               WorkspaceViewerBackend.Callbacks callbacks) {
        super(ctx);
        this.appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.theme = theme;
        this.backend = backend;
        this.callbacks = callbacks;
        this.wrap = !"0".equals(UiPrefsStore.getString(appCtx, PREF_WRAP, "1"));
        this.views = new WorkspaceEditorPaneViews(ctx, this, theme, new WorkspaceEditorPaneViews.Hooks() {
            @Override public void onRestoreDraft() { restorePendingDraft(); }
            @Override public void onDismissDraft() { dismissPendingDraft(); }
            @Override public void onHunkClick(ViewerModels.GitHunkMark mark) { showHunkDialog(mark); }
            @Override public void onTextChanged(Editable s) { onEditorTextChanged(s); }
            @Override public boolean hasPendingGoLine() { return pendingGoLine > 0; }
            @Override public void onLayoutMaybeGoLine() { if (pendingGoLine > 0) applyGoLineIfReady(); }
            @Override public void onViewportChanged() { views.syncWrapLayout(wrap); }
        });
        this.clearHiTask = views::clearHighlight;
        applyTheme(theme);
        views.syncWrapLayout(wrap);
    }

    public void setStateListener(StateListener l) { this.stateListener = l; }
    public void setReloadRequestHandler(Runnable onReloadRequested) { this.reloadRequestHandler = onReloadRequested; }
    public EditText editText() { return views.editText; }
    public String getText() { Editable e = views.editText.getText(); return e == null ? "" : e.toString(); }
    public String currentPath() { return currentPath; }
    public String encodingLabel() { return encodingLabel; }
    public long currentFileSize() { return fileSize; }
    public boolean isDirty() { return dirty; }
    public boolean isSaving() { return saving; }
    public boolean isReadOnly() { return readOnly; }
    public boolean isWrap() { return wrap; }
    boolean dismissDialogIfShowing() { return dialogs.dismissIfShowing(); }
    public void toggleWrap() { setWrap(!wrap); }

    public void discardDraft() {
        if (!currentPath.isEmpty()) clearDraftAsync(currentPath);
        pendingDraft = null;
        views.hideDraftBanner();
    }

    public void discardChanges() {
        dirty = false;
        main.removeCallbacks(draftSaveTask);
        pendingDraft = null;
        views.hideDraftBanner();
        if (!currentPath.isEmpty()) clearDraftAsync(currentPath);
        notifyStateChanged();
    }

    public void clearDocument() {
        resetDocumentState("", "UTF-8", false, false, 0L, 0L, false);
        setTextProgrammatic("");
        views.clearDocumentUi();
        notifyStateChanged();
    }

    /** 绑定已解码文本（保留路径末尾空格，绝不 trim）；可选传入预加载草稿避免 UI 线程重复同步读盘。 */
    public void bindDocument(String path, ViewerModels.DecodedText decoded, long mtime, long size, boolean hostReadOnly) {
        bindDocumentInternal(path, decoded, mtime, size, hostReadOnly, null, false);
    }

    public void bindDocument(String path, ViewerModels.DecodedText decoded, long mtime, long size,
                             boolean hostReadOnly, ViewerModels.DraftPayload preloadedDraft) {
        bindDocumentInternal(path, decoded, mtime, size, hostReadOnly, preloadedDraft, true);
    }

    private void bindDocumentInternal(String path, ViewerModels.DecodedText decoded, long mtime, long size,
                                      boolean hostReadOnly, ViewerModels.DraftPayload preloadedDraft, boolean hasPreloaded) {
        if (destroyed) return;
        ViewerModels.DecodedText d = decoded != null
            ? decoded
            : new ViewerModels.DecodedText("", "UTF-8", false, false, hostReadOnly, "", false);
        final long gen = resetDocumentState(
            path == null ? "" : path,
            d.encodingLabel().isEmpty() ? "UTF-8" : d.encodingLabel(),
            d.hasUtf8Bom(), d.pureCrlf(), Math.max(0L, mtime), Math.max(0L, size), true);
        setReadOnly(hostReadOnly || d.readonly());
        setTextProgrammatic(d.text());
        views.gutter.setHunks(List.of());
        views.clearHighlight();
        views.resetScroll();
        rebuildGutterNow();
        if (!readOnly && !currentPath.isEmpty()) {
            if (hasPreloaded) applyLoadedDraft(currentPath, d.text(), preloadedDraft);
            else loadDraftAsync(currentPath, d.text(), gen);
        }
        notifyStateChanged();
        if (!readOnly && !currentPath.isEmpty()) refreshGitHunks();
    }

    private long resetDocumentState(String path, String enc, boolean bom, boolean crlf,
                                    long mtime, long size, boolean isReady) {
        cancelScheduledTasks();
        dialogs.dismiss();
        long gen = ++docGen;
        diffSeq++;
        textGen = 0L;
        currentPath = path;
        encodingLabel = enc;
        hasUtf8Bom = bom;
        pureCrlf = crlf;
        baseMtime = mtime;
        fileSize = size;
        dirty = false;
        saving = false;
        ready = isReady;
        pendingGoLine = 0;
        pendingDraft = null;
        views.hideDraftBanner();
        return gen;
    }

    public void setTextProgrammatic(String text) {
        suppressText = true;
        try {
            views.editText.setText(text == null ? "" : text);
            views.editText.clearFocus();
        } finally {
            suppressText = false;
        }
    }

    public void setReadOnly(boolean ro) {
        this.readOnly = ro;
        views.setReadOnlyUi(ro);
        notifyStateChanged();
    }

    public void setWrap(boolean next) {
        if (wrap == next) return;
        wrap = next;
        UiPrefsStore.putString(appCtx, PREF_WRAP, wrap ? "1" : "0");
        views.syncWrapLayout(wrap);
        notifyStateChanged();
    }

    public void refreshGitHunks() {
        if (destroyed || backend == null || currentPath.isEmpty()) return;
        final String p = currentPath;
        final long gen = docGen, seq = ++diffSeq;
        WorkspaceEditorPaneHelper.fetchGitHunksAsync(diffIo, main, backend, p,
            () -> !destroyed && docGen == gen && diffSeq == seq,
            marks -> { if (p.equals(currentPath)) views.gutter.setHunks(marks); });
    }

    public void goLine(int line1Based) {
        if (line1Based <= 0) return;
        pendingGoLine = line1Based;
        views.editText.clearFocus();
        applyGoLineIfReady();
        post(this::applyGoLineIfReady);
    }

    public void insertSnippet(String prefix, String suffix) {
        WorkspaceEditorPaneHelper.insertSnippet(views.editText, readOnly, prefix, suffix);
    }

    public void insertLinePrefix(String prefix) {
        WorkspaceEditorPaneHelper.insertLinePrefix(views.editText, readOnly, prefix);
    }

    /** 立即保存（后台编码 + X-Mtime 乐观锁 + 409 gone/changed 确认框 + 保存中续写保护）。 */
    public void saveNow(boolean force, Runnable onSaved) {
        if (destroyed || backend == null || currentPath.isEmpty()) return;
        if (readOnly) { toast(WorkspaceEditorPaneHelper.readOnlySaveMessage(encodingLabel)); return; }
        if (!ready || (baseMtime == 0L && fileSize > 0L)) {
            toast(NativeTheme.t("文件还没读完，等一下再保存"));
            return;
        }
        if (saving || (!dirty && !force)) {
            if (!saving) toast(NativeTheme.t("没有改动"));
            return;
        }
        final String savePath = currentPath, snapText = getText();
        final boolean snapBom = hasUtf8Bom, snapCrlf = pureCrlf;
        final long saveDocGen = docGen, saveTextGen = textGen, snapMtime = baseMtime;
        saving = true;
        notifyStateChanged();
        boolean queued = WorkspaceEditorPaneHelper.saveAsync(saveIo, main, backend, savePath, snapText,
            snapBom, snapCrlf, snapMtime, force,
            (res, savedBytes) -> handleSaveOutcome(res, savePath, saveDocGen, saveTextGen, savedBytes, onSaved));
        if (!queued) {
            saving = false;
            notifyStateChanged();
        }
    }

    public void reloadFromDisk() {
        if (destroyed) return;
        if (reloadRequestHandler != null) { reloadRequestHandler.run(); return; }
        if (backend == null || currentPath.isEmpty()) return;
        final String p = currentPath;
        final long gen = docGen;
        WorkspaceEditorPaneHelper.reloadAsync(saveIo, main, backend, p,
            (dec, raw) -> {
                if (!destroyed && docGen == gen && p.equals(currentPath)) {
                    clearDraftAsync(p);
                    bindDocument(p, dec, raw.mtime(), raw.bytes().length, false, null);
                }
            },
            err -> { if (!destroyed && docGen == gen) toast(err); });
    }

    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        this.theme = next;
        views.applyTheme(this, next);
    }

    @Override protected void onDetachedFromWindow() { super.onDetachedFromWindow(); dialogs.dismiss(); }

    public void destroy() {
        // 先以不受 destroyed 门控的终态任务投递到共享串行草稿队列，保证重开同文件按 FIFO 读到最新草稿
        if (!destroyed && dirty && !readOnly && !currentPath.isEmpty()) {
            WorkspaceEditorPaneHelper.flushFinalDraftAsync(draftIo, appCtx, currentPath, getText(), baseMtime, System.currentTimeMillis());
        }
        destroyed = true; docGen++; diffSeq++;
        main.removeCallbacksAndMessages(null);
        dialogs.destroy(); saveIo.shutdownNow(); diffIo.shutdownNow();
    }

    private void cancelScheduledTasks() {
        main.removeCallbacks(draftSaveTask); main.removeCallbacks(gutterRebuildTask); main.removeCallbacks(clearHiTask);
    }

    private void onEditorTextChanged(Editable s) {
        if (destroyed || suppressText) return;
        textGen++;
        if (pendingDraft != null) {
            pendingDraft = null;
            views.hideDraftBanner();
        }
        if (!readOnly) {
            boolean was = dirty;
            dirty = true;
            if (!was) notifyStateChanged();
            scheduleDraftSave();
        }
        int len = s == null ? 0 : s.length();
        main.removeCallbacks(gutterRebuildTask);
        if (len > ViewerModels.GUTTER_MAX_BYTES) disableGutter();
        else if (len < 32_768) rebuildGutterNow();
        else main.postDelayed(gutterRebuildTask, GUTTER_DEBOUNCE_MS);
    }

    private void scheduleDraftSave() {
        main.removeCallbacks(draftSaveTask);
        if (!destroyed && dirty && !readOnly && !currentPath.isEmpty()) {
            main.postDelayed(draftSaveTask, DRAFT_DEBOUNCE_MS);
        }
    }

    private void flushDraftNow() {
        if (destroyed || !dirty || readOnly || currentPath.isEmpty()) return;
        WorkspaceEditorPaneHelper.saveDraftAsync(draftIo, appCtx, () -> destroyed, currentPath, getText(), baseMtime, System.currentTimeMillis());
    }

    private void clearDraftAsync(String path) {
        if (path == null || path.isEmpty()) return;
        if (path.equals(currentPath)) main.removeCallbacks(draftSaveTask);
        WorkspaceEditorPaneHelper.submit(draftIo, () -> UiPrefsStore.saveDraft(appCtx, path, null));
    }

    private void loadDraftAsync(String path, String diskText, long gen) {
        WorkspaceEditorPaneHelper.loadDraftAsync(draftIo, main, appCtx, path,
            () -> !destroyed && docGen == gen,
            dp -> { if (path.equals(currentPath)) applyLoadedDraft(path, diskText, dp); });
    }

    private void applyLoadedDraft(String path, String diskText, ViewerModels.DraftPayload dp) {
        if (dp == null || readOnly) return;
        if (dp.text().equals(diskText)) { clearDraftAsync(path); return; }
        pendingDraft = dp;
        views.showDraftBanner(WorkspaceEditorPaneHelper.formatDraftBanner(dp.savedAt()));
    }

    private void restorePendingDraft() {
        ViewerModels.DraftPayload dp = pendingDraft;
        pendingDraft = null;
        views.hideDraftBanner();
        if (dp == null || readOnly) return;
        setTextProgrammatic(dp.text());
        textGen++;
        dirty = true;
        rebuildGutterNow();
        notifyStateChanged();
        toast(NativeTheme.t("已恢复"));
    }

    private void dismissPendingDraft() {
        pendingDraft = null;
        views.hideDraftBanner();
        if (!currentPath.isEmpty()) clearDraftAsync(currentPath);
    }

    private void handleSaveOutcome(ViewerModels.SaveOutcome out, String savePath, long saveDocGen,
                                   long saveTextGen, int savedBytes, Runnable onSaved) {
        if (destroyed) return;
        if (saveDocGen != docGen || !savePath.equals(currentPath)) {
            if (out.ok()) {
                clearDraftAsync(savePath);
                if (callbacks != null) callbacks.onFileSaved(savePath);
                toast(UiCopy.saved());
            }
            return;
        }
        saving = false;
        if (out.isConflict()) { notifyStateChanged(); showConflictDialog(out.isGone(), onSaved); return; }
        if (!out.ok()) {
            notifyStateChanged();
            toast(UiCopy.saveFailed(out.error().isEmpty() ? UiCopy.opFailed() : out.error()));
            return;
        }
        baseMtime = out.newMtime();
        fileSize = savedBytes;
        boolean clean = (textGen == saveTextGen);
        if (clean) { dirty = false; clearDraftAsync(savePath); }
        else { dirty = true; scheduleDraftSave(); }
        notifyStateChanged();
        if (callbacks != null) callbacks.onFileSaved(savePath);
        toast(UiCopy.saved());
        refreshGitHunks();
        if (onSaved != null && clean) onSaved.run();
    }

    private void showConflictDialog(boolean gone, Runnable onSaved) {
        if (destroyed) return;
        Activity act = WorkspaceEditorPaneHelper.findActivity(getContext());
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final long expectedDocGen = docGen;
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(act, theme, NativeTheme.t("有冲突"), 460);
        TextView bodyTv = WorkspaceEditorPaneHelper.makeDialogTv(
            act, theme, 13.5f, false, theme.fgSub, WorkspaceEditorPaneHelper.conflictDialogBody(gone));
        gd.body().addView(bodyTv, new LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.cancel(), "ghost", dialogs::dismiss);
        if (!gone) {
            gd.addFooterButton(NativeTheme.t("重新载入"), "subtle",
                dialogs.guard(gd, () -> { if (docGen == expectedDocGen) reloadFromDisk(); }));
        }
        gd.addFooterButton(UiCopy.confirm(), "danger",
            dialogs.guard(gd, () -> { if (docGen == expectedDocGen) saveNow(true, onSaved); }));
        dialogs.show(gd);
    }

    private void showHunkDialog(ViewerModels.GitHunkMark mark) {
        if (destroyed) return;
        Activity act = WorkspaceEditorPaneHelper.findActivity(getContext());
        if (act == null || act.isFinishing() || act.isDestroyed() || mark == null) return;
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(act, theme, NativeTheme.t("对比"), 500);
        WorkspaceEditorPaneHelper.populateHunkDialogBody(act, theme, gd.body(), mark);
        final long expectedDocGen = docGen;
        final String pathForDiff = currentPath;
        if (!pathForDiff.isEmpty() && callbacks != null) {
            gd.addFooterButton(NativeTheme.t("看整个文件的对比"), "ghost",
                dialogs.guard(gd, () -> { if (docGen == expectedDocGen) callbacks.openFullDiff(pathForDiff); }));
        }
        gd.addFooterButton(UiCopy.close(), "primary", dialogs::dismiss);
        dialogs.show(gd);
    }

    private void disableGutter() {
        views.gutter.disable();
        views.editText.setLineStarts(new int[0]);
    }

    private void rebuildGutterNow() {
        int[] starts = WorkspaceEditorPaneHelper.computeLineStarts(views.editText.getText(), fileSize);
        if (starts == null) { disableGutter(); return; }
        views.gutter.setLines(starts);
        views.editText.setLineStarts(starts);
    }

    private void applyGoLineIfReady() {
        int line = pendingGoLine;
        if (line <= 0 || !views.applyGoLine(line)) return;
        pendingGoLine = 0;
        main.removeCallbacks(clearHiTask);
        main.postDelayed(clearHiTask, HI_CLEAR_MS);
    }

    private void toast(String msg) { if (callbacks != null) callbacks.toast(msg); }
    private void notifyStateChanged() { if (stateListener != null) stateListener.onEditorStateChanged(dirty, saving, readOnly, wrap); }
}
