package ha.chi.neo.ui.files;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** 原生压缩包浏览、预览、6 格式打包与异步解压面板（视图/弹窗/任务拆入 Chrome、Views、Dialogs 与 JobCtrl）。 */
public final class WorkspaceArchivePanel extends LinearLayout {
    private final WorkspaceArchiveBackend backend;
    private final WorkspaceArchiveBackend.Callbacks callbacks;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "hachineo-archive");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> checkedPaths = new LinkedHashSet<>();
    private final WorkspaceFileDialogs.DialogHolder dialogs = new WorkspaceFileDialogs.DialogHolder();
    private final WorkspaceArchiveChrome chrome;
    private final WorkspaceArchiveJobCtrl jobs;

    private NativeTheme theme;
    private String archivePath = "", folderPath = "", subDir = "", encoding = "auto", password = "", selectedPath = "";
    private boolean inArchive, openedFromFolder, loading, loadFailed, creatingArchive, destroyed;
    private int totalCount;
    private long loadGen, previewGen;
    private WorkspaceArchiveModels.ArchiveInfo archiveInfo;
    private List<WorkspaceArchiveModels.Entry> archiveEntries = Collections.emptyList();
    private List<WorkspaceFiles.Entry> folderEntries = Collections.emptyList();
    private WorkspaceArchiveModels.Entry activePreviewEntry;
    private WorkspaceArchiveModels.PreviewResult activePreview;
    private Future<?> loadWork, previewWork;

    public WorkspaceArchivePanel(
        Context ctx, NativeTheme theme, WorkspaceArchiveBackend backend,
        String archivePath, String folderPath, WorkspaceArchiveBackend.Callbacks callbacks
    ) {
        super(ctx);
        this.theme = theme;
        this.backend = backend;
        this.callbacks = callbacks;
        setOrientation(VERTICAL);
        setClickable(true);
        setFocusableInTouchMode(true);
        String aPath = WorkspaceArchiveViews.trimPath(archivePath);
        String fPath = WorkspaceArchiveViews.trimPath(folderPath);
        this.archivePath = aPath;
        this.inArchive = !aPath.isEmpty();
        this.folderPath = !fPath.isEmpty() ? fPath : (!aPath.isEmpty() ? WorkspaceFiles.parent(aPath) : "/sdcard");

        this.chrome = new WorkspaceArchiveChrome(this, ctx, theme, createChromeHooks());
        this.jobs = new WorkspaceArchiveJobCtrl(ctx, main, backend, createJobHost());
        applyTheme(theme);
        if (inArchive) loadArchive(this.archivePath, "", false, true); else loadFolder();
    }

    private WorkspaceArchiveChrome.Hooks createChromeHooks() {
        return new WorkspaceArchiveChrome.Hooks() {
            @Override public void onCreateClick() { startCreateFlow(); }
            @Override public void onReloadClick() { reload(); }
            @Override public void onCloseClick() { if (callbacks != null) callbacks.onClose(); }
            @Override public void onEncodingClick() { showEncodingDialog(); }
            @Override public void onCancelJobClick() { jobs.cancelActiveJob(); }
            @Override public void onRowClick(WorkspaceArchiveViews.RowItem it) { onRowClicked(it); }
            @Override public void onCheckToggle(WorkspaceArchiveViews.RowItem it) { onCheckToggled(it); }
            @Override public void onHidePreviewClick() { hidePreview(); }
            @Override public void onOpenPreviewClick() { openActivePreview(); }
            @Override public void onExtractPreviewClick() {
                if (activePreviewEntry != null) showExtractDialog(Collections.singletonList(activePreviewEntry.path()));
            }
            @Override public void onExtractSelectedClick() { if (!checkedPaths.isEmpty()) showExtractDialog(new ArrayList<>(checkedPaths)); }
            @Override public void onExtractAllClick() { showExtractDialog(null); }
            @Override public void onExitArchiveToFolder() { exitArchiveToFolder(); }
            @Override public void onOpenSubDir(String tgt) { loadArchive(archivePath, tgt, true, false); }
        };
    }

    private WorkspaceArchiveJobCtrl.Host createJobHost() {
        return new WorkspaceArchiveJobCtrl.Host() {
            @Override public boolean isDestroyed() { return destroyed; }
            @Override public <T> Future<?> runAsync(Callable<T> w, Consumer<WorkspaceArchiveJobCtrl.AsyncRes<T>> cb) {
                return WorkspaceArchivePanel.this.runAsync(w, cb);
            }
            @Override public void showJobStrip(String kind, int pct, boolean canCancel) { chrome.showJobStrip(kind, pct, canCancel); }
            @Override public void hideJobStrip() { chrome.hideJobStrip(); }
            @Override public void setJobCancelEnabled(boolean enabled) { chrome.setJobCancelEnabled(enabled); }
            @Override public void showBanner(String k, String m, String a, Runnable cb) { chrome.showBanner(k, m, a, cb); }
            @Override public void clearBanner() { chrome.clearBanner(); }
            @Override public void askExtractPassword(boolean wrong, Consumer<String> onPw) {
                showPasswordDialog(wrong, pw -> { password = pw; onPw.accept(pw); });
            }
            @Override public void onJobSucceeded(String kind, String dest) {
                if (callbacks != null) callbacks.onFilesMutated();
                String dirToOpen = WorkspaceArchiveJobCtrl.doneOpenDir(kind, dest);
                chrome.showBanner("info", WorkspaceArchiveJobCtrl.doneBannerMessage(kind, dest), NativeTheme.t("打开目录"),
                    () -> { if (callbacks != null) callbacks.onOpenExtractedDir(dirToOpen); });
                if (!inArchive) loadFolder(); else { checkedPaths.clear(); renderCurrentList(); }
            }
        };
    }

    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        chrome.applyTheme(this, theme);
        chrome.renderCrumbs(theme, inArchive, openedFromFolder, folderPath, subDir);
        chrome.syncActionBar(inArchive, archiveEntries.size(), totalCount, checkedPaths.size());
    }

    public void setInsets(int l, int t, int r, int b) {
        if (getPaddingLeft() != l || getPaddingTop() != t || getPaddingRight() != r || getPaddingBottom() != b) setPadding(l, t, r, b);
    }

    public boolean back() {
        if (destroyed) return false;
        if (dialogs.dismissIfShowing() || (chrome.previewBar.getVisibility() == VISIBLE && hidePreviewBack())) return true;
        if (inArchive && !subDir.isEmpty()) {
            int s = subDir.lastIndexOf('/');
            loadArchive(archivePath, s > 0 ? subDir.substring(0, s) : "", true, false);
            return true;
        }
        if (inArchive && openedFromFolder) { exitArchiveToFolder(); return true; }
        return false;
    }

    private boolean hidePreviewBack() { hidePreview(); return true; }

    public void destroy() {
        destroyed = true;
        password = "";
        jobs.destroy();
        cancelFuture(loadWork); loadWork = null;
        cancelFuture(previewWork); previewWork = null;
        dialogs.destroy();
        io.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }

    private void reload() {
        if (destroyed) return;
        if (inArchive) loadArchive(archivePath, subDir, true, archiveInfo == null || !archiveInfo.ok());
        else loadFolder();
    }

    private void exitArchiveToFolder() {
        inArchive = false; openedFromFolder = false; archivePath = ""; subDir = "";
        encoding = "auto"; password = ""; jobs.clearLastExtractReq(); archiveInfo = null;
        archiveEntries = Collections.emptyList(); checkedPaths.clear();
        hidePreview(); chrome.clearBanner(); loadFolder();
    }

    private long beginLoad() {
        cancelFuture(loadWork);
        loading = true; loadFailed = false;
        hidePreview(); updateHeader();
        chrome.renderCrumbs(theme, inArchive, openedFromFolder, folderPath, subDir);
        chrome.renderEmpty("ic_archive", UiCopy.loading(), "", null, null);
        return ++loadGen;
    }

    private void failLoad(String key, String err, Runnable retry) {
        loadFailed = true;
        chrome.showBanner("err", err, retry != null ? UiCopy.refresh() : null, retry);
        chrome.renderEmpty("ic_archive", NativeTheme.t(key), err, null, null);
        updateHeader();
    }

    private void loadFolder() {
        chrome.clearBanner();
        long gen = beginLoad();
        String dir = folderPath;
        loadWork = runAsync(() -> backend.listFolder(dir), res -> {
            if (destroyed || gen != loadGen) return;
            loading = false;
            if (!res.err().isEmpty()) {
                folderEntries = Collections.emptyList();
                failLoad("加载失败", res.err(), this::loadFolder);
                return;
            }
            folderEntries = res.val() == null ? Collections.emptyList() : new ArrayList<>(res.val());
            renderCurrentList();
            updateHeader();
        });
    }

    private void loadArchive(String path, String nextSubDir, boolean keepPw, boolean refreshInfo) {
        if (!keepPw || !path.equals(archivePath)) {
            password = ""; jobs.clearLastExtractReq(); encoding = "auto"; archiveInfo = null;
        }
        archivePath = path; inArchive = true;
        subDir = nextSubDir == null ? "" : nextSubDir;
        checkedPaths.clear(); selectedPath = "";
        if (refreshInfo) chrome.clearBanner();
        long gen = beginLoad();
        String pw = password, enc = encoding, dir = subDir;
        loadWork = runAsync(() -> refreshInfo ? backend.open(path, dir, pw, enc)
                : new WorkspaceArchiveBackend.OpenResult(archiveInfo, backend.list(path, dir, pw, enc)), res -> {
            if (destroyed || gen != loadGen) return;
            loading = false;
            if (!res.err().isEmpty()) { failLoad("无法打开压缩包", NativeTheme.f("打不开压缩包：{0}", res.err()), this::reload); return; }
            if (res.val().info() != null) archiveInfo = res.val().info();
            if (archiveInfo != null && !archiveInfo.error().isEmpty()) { failLoad("无法打开压缩包", archiveInfo.error(), null); return; }
            if (archiveInfo != null && (archiveInfo.headerEncrypted() || archiveInfo.wrongPassword())) {
                askArchivePassword(archiveInfo.wrongPassword(), () -> loadArchive(archivePath, subDir, true, true));
                return;
            }
            WorkspaceArchiveModels.EntryPage page = res.val().page();
            if (page == null) return;
            if (page.needsPassword()) {
                askArchivePassword(page.wrongPassword(), () -> loadArchive(archivePath, subDir, true, refreshInfo));
                return;
            }
            if (!page.error().isEmpty()) { failLoad("加载失败", page.error(), this::reload); return; }
            subDir = WorkspaceArchiveViews.trimSubDir(page.subDir());
            archiveEntries = page.entries();
            totalCount = page.totalCount();
            if (archiveInfo != null && archiveInfo.encrypted() && password.isEmpty()) {
                chrome.showBanner("warn", NativeTheme.t("已加密"), NativeTheme.t("输入密码"),
                    () -> showPasswordDialog(false, np -> { password = np; chrome.clearBanner(); reload(); }));
            } else if (page.truncated()) {
                chrome.showBanner("info", NativeTheme.f("仅列出前 {0} 项，更多条目请解压后查看", archiveEntries.size()), null, null);
            } else {
                chrome.clearBanner();
            }
            updateHeader();
            chrome.renderCrumbs(theme, inArchive, openedFromFolder, folderPath, subDir);
            renderCurrentList();
        });
    }

    private void askArchivePassword(boolean wrong, Runnable retry) {
        loadFailed = true;
        archiveEntries = Collections.emptyList();
        chrome.adapter.submitList(Collections.emptyList());
        updateHeader();
        Runnable ask = () -> showPasswordDialog(wrong, pw -> { password = pw; retry.run(); });
        chrome.showBanner(wrong ? "err" : "warn", NativeTheme.t(wrong ? "密码不对，再试一次" : "此压缩包已加密"), NativeTheme.t("输入密码"), ask);
        chrome.renderEmpty("ic_lock", NativeTheme.t(wrong ? "密码不对" : "需要密码"), WorkspaceFiles.name(archivePath), NativeTheme.t("输入密码"), ask);
        ask.run();
    }

    private void updateHeader() {
        chrome.updateHeader(inArchive, loading, loadFailed, archivePath, encoding, archiveInfo, folderEntries);
        chrome.syncActionBar(inArchive, archiveEntries.size(), totalCount, checkedPaths.size());
    }

    private void renderCurrentList() {
        List<WorkspaceArchiveViews.RowItem> rows = new ArrayList<>();
        if (inArchive) {
            for (WorkspaceArchiveModels.Entry e : archiveEntries) {
                rows.add(new WorkspaceArchiveViews.RowItem(e.path(), e.name(), e.dir(), e.size(), e.packedSize(),
                    e.encrypted(), e.isNestedArchive(), true, checkedPaths.contains(e.path()), e.path().equals(selectedPath), false));
            }
            if (rows.isEmpty()) chrome.renderEmpty("ic_folder", NativeTheme.t("空目录"), "", null, null);
            else chrome.showList();
        } else {
            for (WorkspaceFiles.Entry e : folderEntries) {
                if (WorkspaceArchiveViews.isFolderArchive(e)) {
                    rows.add(new WorkspaceArchiveViews.RowItem(WorkspaceArchiveViews.joinChild(folderPath, e.name()),
                        e.name(), false, e.size(), 0L, false, true, false, false, false, true));
                }
            }
            if (rows.isEmpty()) {
                chrome.renderEmpty("ic_archive", NativeTheme.t("暂无压缩包"), WorkspaceFiles.displayRoot(folderPath),
                    NativeTheme.t("新建压缩包"), this::startCreateFlow);
            } else chrome.showList();
        }
        chrome.adapter.submitList(rows);
        chrome.syncActionBar(inArchive, archiveEntries.size(), totalCount, checkedPaths.size());
    }

    private void onCheckToggled(WorkspaceArchiveViews.RowItem it) {
        if (!destroyed && inArchive && it != null && it.checkable()) {
            if (!checkedPaths.remove(it.id())) checkedPaths.add(it.id());
            renderCurrentList();
        }
    }

    private void onRowClicked(WorkspaceArchiveViews.RowItem it) {
        if (destroyed || it == null) return;
        if (it.folderArchive()) { openedFromFolder = true; loadArchive(it.id(), "", false, true); return; }
        if (it.dir()) { loadArchive(archivePath, it.id(), true, false); return; }
        for (WorkspaceArchiveModels.Entry e : archiveEntries) {
            if (e.path().equals(it.id())) { selectedPath = e.path(); renderCurrentList(); previewEntry(e); return; }
        }
    }

    private void previewEntry(WorkspaceArchiveModels.Entry entry) {
        cancelFuture(previewWork);
        long gen = ++previewGen;
        activePreviewEntry = entry; activePreview = null;
        chrome.previewBar.setVisibility(VISIBLE);
        chrome.previewName.setText(entry.name());
        chrome.previewMeta.setText(WorkspaceFiles.formatSize(entry.size()) + " · " + NativeTheme.t("解出中…"));
        chrome.previewOpenBtn.setEnabled(false); chrome.previewOpenBtn.setAlpha(0.45f);
        String p = archivePath, ep = entry.path(), pw = password, enc = encoding;
        previewWork = runAsync(() -> backend.preview(p, ep, pw, enc), res -> {
            if (destroyed || gen != previewGen) return;
            if (!res.err().isEmpty()) { chrome.previewMeta.setText(res.err()); return; }
            WorkspaceArchiveModels.PreviewResult pv = res.val();
            if (pv.needsPassword()) {
                boolean wrong = !password.isEmpty();
                if (wrong) chrome.showBanner("err", NativeTheme.t("密码不对，再试一次"), null, null);
                chrome.previewMeta.setText(NativeTheme.t(wrong ? "密码不对" : "需要密码"));
                showPasswordDialog(wrong, np -> { password = np; chrome.clearBanner(); previewEntry(entry); });
                return;
            }
            if (!pv.ok()) { chrome.previewMeta.setText(pv.error().isEmpty() ? UiCopy.readFailed() : pv.error()); return; }
            activePreview = pv;
            StringBuilder m = new StringBuilder(WorkspaceFiles.formatSize(entry.size()));
            if (entry.packedSize() > 0L && entry.packedSize() != entry.size()) {
                m.append(" · ").append(NativeTheme.f("压缩后 {0}", WorkspaceFiles.formatSize(entry.packedSize())));
            }
            if (pv.nestedArchive()) m.append(" · ").append(NativeTheme.t("嵌套压缩包，建议解压后查看"));
            else if (pv.truncated()) m.append(" · ").append(NativeTheme.t("只显示开头的一部分"));
            if (entry.encrypted()) m.append(" · ").append(NativeTheme.t("已加密"));
            chrome.previewMeta.setText(m.toString());
            boolean ok = !pv.text().isEmpty() || !pv.tempPath().isEmpty();
            chrome.previewOpenBtn.setEnabled(ok); chrome.previewOpenBtn.setAlpha(ok ? 1f : 0.45f);
        });
    }

    private void openActivePreview() {
        if (destroyed || activePreview == null) return;
        WorkspaceArchiveModels.PreviewResult pv = activePreview;
        if (!pv.text().isEmpty()) {
            WorkspaceArchiveDialogs.showTextPreviewDialog(getContext(), theme, pv, archivePath, callbacks, dialogs);
            return;
        }
        if (!pv.tempPath().isEmpty() && callbacks != null) callbacks.onOpenPreviewFile(pv.tempPath(), pv.name(), archivePath);
        else UiToast.show(getContext(), NativeTheme.t("无可内嵌预览"));
    }

    private void hidePreview() {
        cancelFuture(previewWork); previewWork = null; previewGen++;
        activePreviewEntry = null; activePreview = null; selectedPath = "";
        chrome.previewBar.setVisibility(GONE);
        if (inArchive && !loading) renderCurrentList();
    }

    private void showEncodingDialog() {
        if (destroyed || !inArchive) return;
        WorkspaceArchiveDialogs.showEncodingDialog(getContext(), theme, chrome.encBtn, archiveInfo, encoding,
            next -> { encoding = next; updateHeader(); loadArchive(archivePath, subDir, true, false); }, dialogs);
    }

    private void showPasswordDialog(boolean wrong, Consumer<String> onSubmit) {
        if (!destroyed) WorkspaceArchiveDialogs.showPasswordDialog(getContext(), theme, archivePath, wrong, onSubmit, dialogs);
    }

    private void showExtractDialog(List<String> items) {
        if (destroyed || !inArchive || archivePath.isEmpty()) return;
        WorkspaceArchiveDialogs.showExtractDialog(getContext(), theme, archivePath, items, password, encoding, jobs::startExtractJob, dialogs);
    }

    private void startCreateFlow() {
        if (destroyed || creatingArchive) return;
        String dir = inArchive ? WorkspaceFiles.parent(archivePath) : folderPath;
        if (!inArchive && !folderEntries.isEmpty()) { pickItemsForCreate(dir, folderEntries); return; }
        creatingArchive = true;
        Future<?> fut = runAsync(() -> backend.listFolder(dir), res -> {
            creatingArchive = false;
            if (destroyed) return;
            List<WorkspaceFiles.Entry> ents = res.val();
            if (!res.err().isEmpty() || ents == null || ents.isEmpty()) {
                UiToast.show(getContext(), res.err().isEmpty() ? NativeTheme.t("空目录") : res.err());
            } else pickItemsForCreate(dir, ents);
        });
        if (fut == null) creatingArchive = false;
    }

    private void pickItemsForCreate(String dir, List<WorkspaceFiles.Entry> ents) {
        if (ents.size() == 1) {
            openCreateDialog(dir, Collections.singletonList(WorkspaceArchiveViews.joinChild(dir, ents.get(0).name())));
            return;
        }
        WorkspaceArchiveDialogs.showPickItemsDialog(getContext(), theme, dir, ents, chosen -> openCreateDialog(dir, chosen), dialogs);
    }

    /** 6 格式压缩创建弹层（可被文件树多选直接复用；含密码输入栏时对窗口启用 FLAG_SECURE）。 */
    public static FormControlsKit.GoldenDialog showCreateArchiveDialog(
        Context ctx, NativeTheme theme, String targetDir, List<String> items,
        Consumer<WorkspaceArchiveModels.CreateRequest> onConfirm
    ) {
        return WorkspaceArchiveDialogs.showCreateArchiveDialog(ctx, theme, targetDir, items, onConfirm, null);
    }

    private void openCreateDialog(String dir, List<String> items) {
        dialogs.dismiss();
        Runnable[] done = new Runnable[1];
        FormControlsKit.GoldenDialog gd = WorkspaceArchiveDialogs.showCreateArchiveDialog(
            getContext(), theme, dir, items, jobs::startCreateJob, d -> { if (done[0] != null) done[0].run(); });
        WorkspaceFileMenuPopover.trackOpenedDialog(gd, done, dialogs);
    }

    private <T> Future<?> runAsync(Callable<T> work, Consumer<WorkspaceArchiveJobCtrl.AsyncRes<T>> cb) {
        if (destroyed || io.isShutdown()) return null;
        try {
            return io.submit(() -> {
                WorkspaceArchiveJobCtrl.AsyncRes<T> out;
                try { out = new WorkspaceArchiveJobCtrl.AsyncRes<>(work.call(), ""); }
                catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) return;
                    String m = e.getMessage();
                    out = new WorkspaceArchiveJobCtrl.AsyncRes<>(null, m == null || m.trim().isEmpty() ? UiCopy.opFailed() : m.trim());
                }
                final WorkspaceArchiveJobCtrl.AsyncRes<T> done = out;
                if (!Thread.currentThread().isInterrupted()) main.post(() -> { if (!destroyed) cb.accept(done); });
            });
        } catch (RejectedExecutionException ignored) { return null; /* 销毁并发期间忽略迟到提交 */ }
    }

    private static void cancelFuture(Future<?> f) { if (f != null) f.cancel(true); }
}
