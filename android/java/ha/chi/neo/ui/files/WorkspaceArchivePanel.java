package ha.chi.neo.ui.files;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** 原生压缩包浏览、预览、6 格式打包与异步解压面板（对标 gateway/web/app/06-files.js，适配 4 皮肤 × 2 模式）。 */
public final class WorkspaceArchivePanel extends LinearLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT, MAX_POLL_FAILS = 6;
    private static final long POLL_MS = 400L;
    private record RowItem(String id, String name, boolean dir, long size, long packedSize, boolean encrypted, boolean nestedArchive, boolean checkable, boolean checked, boolean selected, boolean folderArchive) {}
    private record Res<T>(T val, String err) {}

    private final WorkspaceArchiveBackend backend;
    private final WorkspaceArchiveBackend.Callbacks callbacks;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService io = java.util.concurrent.Executors.newFixedThreadPool(3, r -> { Thread t = new Thread(r, "hachineo-archive"); t.setDaemon(true); return t; });
    private final Set<String> checkedPaths = new java.util.LinkedHashSet<>();
    private final LinearLayout crumbsRow, actionBar, jobTrack;
    private final android.widget.HorizontalScrollView crumbsScroll;
    private final PageShellKit.CardList jobStrip, previewBar;
    private final PageShellKit.StatusPill metaPill;
    private final PageShellKit.BannerView banner;
    private final PageShellKit.EmptyState emptyState;
    private final ImageView headerIcon, refreshBtn, closeBtn, previewCloseBtn;
    private final TextView titleView, createBtn, encBtn, jobText, jobCancelBtn, previewName, previewMeta, previewOpenBtn, previewExtractBtn, countLabel, extractSelBtn, extractAllBtn;
    private final View headerDivider, footDivider, jobFill;
    private final RecyclerView listView;
    private final EntryAdapter adapter;
    private final GradientDrawable crumbBg = new GradientDrawable(), trackBg = new GradientDrawable(), fillBg = new GradientDrawable();
    private NativeTheme theme;
    private String archivePath = "", folderPath = "", subDir = "", encoding = "auto", password = "", selectedPath = "", activeJobId = "", activeJobKind = "", activeJobDest = "";
    private boolean inArchive, openedFromFolder, loading, loadFailed, cancelling, creatingArchive, destroyed;
    private int totalCount, pollFails;
    private long loadGen, previewGen, pollGen;
    private WorkspaceArchiveModels.ArchiveInfo archiveInfo;
    private List<WorkspaceArchiveModels.Entry> archiveEntries = List.of();
    private List<WorkspaceFiles.Entry> folderEntries = List.of();
    private WorkspaceArchiveModels.Entry activePreviewEntry;
    private WorkspaceArchiveModels.PreviewResult activePreview;
    private WorkspaceArchiveModels.ExtractRequest lastExtractReq;
    private Future<?> loadWork, previewWork, pollWork;
    private final WorkspaceFileDialogs.DialogHolder dialogs = new WorkspaceFileDialogs.DialogHolder();
    private Runnable pollRunnable;

    public WorkspaceArchivePanel(Context ctx, NativeTheme theme, WorkspaceArchiveBackend backend, String archivePath, String folderPath, WorkspaceArchiveBackend.Callbacks callbacks) {
        super(ctx);
        this.theme = theme; this.backend = backend; this.callbacks = callbacks;
        setOrientation(VERTICAL); setClickable(true); setFocusableInTouchMode(true);
        String aPath = trimPath(archivePath), fPath = trimPath(folderPath);
        this.archivePath = aPath; this.inArchive = !aPath.isEmpty(); this.folderPath = !fPath.isEmpty() ? fPath : (!aPath.isEmpty() ? WorkspaceFiles.parent(aPath) : "/sdcard");

        LinearLayout hdr = hRow(ctx), cb = hRow(ctx), jobBox = vBox(ctx), jobTop = hRow(ctx), pvBox = vBox(ctx), pvTop = hRow(ctx), pvBot = hRow(ctx);
        hdr.setMinimumHeight(theme.dp(44)); hdr.setPadding(theme.dp(10), theme.dp(6), theme.dp(6), theme.dp(6));
        (headerIcon = new ImageView(ctx)).setScaleType(ImageView.ScaleType.CENTER_INSIDE); hdr.addView(headerIcon, llp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(8), 0));
        hdr.addView(titleView = makeTv(ctx, theme, 14.5f, true, theme.fg, android.text.TextUtils.TruncateAt.END), new LayoutParams(0, WC, 1f));
        hdr.addView(metaPill = new PageShellKit.StatusPill(ctx, theme, "neutral", "", false), llp(WC, WC, theme.dp(6), 0, 0, 0));
        hdr.addView(createBtn = mkBtn(ctx, theme, "新建压缩包", "ghost", this::startCreateFlow), llp(WC, WC, theme.dp(6), 0, 0, 0));
        hdr.addView(refreshBtn = iconBtn(ctx, theme, "ic_refresh", "刷新", this::reload), llp(theme.dp(32), theme.dp(32), theme.dp(4), 0, 0, 0));
        hdr.addView(closeBtn = iconBtn(ctx, theme, "ic_close", "关闭", () -> { if (callbacks != null) callbacks.onClose(); }), llp(theme.dp(32), theme.dp(32), theme.dp(2), 0, 0, 0));
        addView(hdr, new LayoutParams(MP, WC)); addView(headerDivider = new View(ctx), new LayoutParams(MP, theme.borderPx(1f)));
        cb.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6)); crumbsScroll = new android.widget.HorizontalScrollView(ctx); crumbsScroll.setOverScrollMode(OVER_SCROLL_NEVER); crumbsScroll.setHorizontalScrollBarEnabled(false);
        crumbsScroll.addView(crumbsRow = hRow(ctx), new ViewGroup.LayoutParams(WC, MP)); cb.addView(crumbsScroll, new LayoutParams(0, theme.dp(32), 1f));
        cb.addView(encBtn = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("自动") + " ▾", "subtle", true, this::showEncodingDialog), llp(WC, WC, theme.dp(8), 0, 0, 0));
        addView(cb, new LayoutParams(MP, WC)); addView(banner = new PageShellKit.BannerView(ctx, theme, "info", ""), llp(MP, WC, theme.dp(10), 0, theme.dp(10), theme.dp(6)));
        (jobStrip = new PageShellKit.CardList(ctx, theme)).setContentPaddingDp(12, 8);
        jobTop.addView(jobText = makeTv(ctx, theme, 12.5f, true, theme.fg, android.text.TextUtils.TruncateAt.END), new LayoutParams(0, WC, 1f));
        jobTop.addView(jobCancelBtn = mkBtn(ctx, theme, "取消", "ghost", this::cancelActiveJob), llp(WC, WC, theme.dp(8), 0, 0, 0)); jobBox.addView(jobTop, new LayoutParams(MP, WC));
        jobTrack = hRow(ctx); jobTrack.setWeightSum(100f); jobTrack.setBackground(trackBg); (jobFill = new View(ctx)).setBackground(fillBg); jobTrack.addView(jobFill, new LayoutParams(0, MP, 0f));
        jobBox.addView(jobTrack, llp(MP, theme.dp(6), 0, theme.dp(6), 0, 0)); jobStrip.addRow(jobBox); addView(jobStrip, llp(MP, WC, theme.dp(10), 0, theme.dp(10), theme.dp(6)));
        android.widget.FrameLayout host = new android.widget.FrameLayout(ctx); listView = new RecyclerView(ctx); listView.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(ctx)); listView.setItemAnimator(null);
        listView.setOverScrollMode(OVER_SCROLL_NEVER); listView.setHasFixedSize(true); listView.setClipToPadding(false); listView.setAdapter(adapter = new EntryAdapter(theme, this::onRowClicked, this::onCheckToggled));
        host.addView(listView, new android.widget.FrameLayout.LayoutParams(MP, MP));
        host.addView(emptyState = new PageShellKit.EmptyState(ctx, theme, "ic_archive", NativeTheme.t("加载中…"), ""), new android.widget.FrameLayout.LayoutParams(MP, WC, android.view.Gravity.CENTER)); addView(host, new LayoutParams(MP, 0, 1f));
        (previewBar = new PageShellKit.CardList(ctx, theme)).setContentPaddingDp(12, 8);
        pvTop.addView(previewName = makeTv(ctx, theme, 13f, true, theme.fg, android.text.TextUtils.TruncateAt.MIDDLE), new LayoutParams(0, WC, 1f));
        pvTop.addView(previewCloseBtn = iconBtn(ctx, theme, "ic_close", "关闭", this::hidePreview), llp(theme.dp(28), theme.dp(28), theme.dp(6), 0, 0, 0)); pvBox.addView(pvTop, new LayoutParams(MP, WC));
        (previewMeta = makeTv(ctx, theme, 11.5f, false, theme.fgSub, null)).setMaxLines(2); previewMeta.setEllipsize(android.text.TextUtils.TruncateAt.END); pvBot.addView(previewMeta, new LayoutParams(0, WC, 1f));
        pvBot.addView(previewOpenBtn = mkBtn(ctx, theme, "查看", "primary", this::openActivePreview), llp(WC, WC, theme.dp(8), 0, 0, 0));
        pvBot.addView(previewExtractBtn = mkBtn(ctx, theme, "解压此项", "ghost", () -> { if (activePreviewEntry != null) showExtractDialog(List.of(activePreviewEntry.path())); }), llp(WC, WC, theme.dp(6), 0, 0, 0));
        pvBox.addView(pvBot, llp(MP, WC, 0, theme.dp(6), 0, 0)); previewBar.addRow(pvBox); addView(previewBar, llp(MP, WC, theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(6)));
        addView(footDivider = new View(ctx), new LayoutParams(MP, theme.borderPx(1f))); actionBar = hRow(ctx); actionBar.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        actionBar.addView(countLabel = makeTv(ctx, theme, 11.5f, false, theme.fgMuted, android.text.TextUtils.TruncateAt.END), new LayoutParams(0, WC, 1f));
        actionBar.addView(extractSelBtn = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.f("解压选中（{0}）", 0), "ghost", true, () -> { if (!checkedPaths.isEmpty()) showExtractDialog(new ArrayList<>(checkedPaths)); }), llp(WC, WC, theme.dp(8), 0, 0, 0));
        actionBar.addView(extractAllBtn = mkBtn(ctx, theme, "全部解压…", "primary", () -> showExtractDialog(null)), llp(WC, WC, theme.dp(6), 0, 0, 0)); addView(actionBar, new LayoutParams(MP, WC));
        for (View v : new View[] { metaPill, encBtn, banner, jobStrip, emptyState, previewBar, footDivider, actionBar }) v.setVisibility(GONE);
        applyTheme(theme); if (inArchive) loadArchive(this.archivePath, "", false, true); else loadFolder();
    }
    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next; SkinRules r = theme.tokens.rules; setBackgroundColor(SkinPageMetrics.pageBgColor(theme.tokens, theme.dark));
        int div = theme.divider, csw = theme.borderPx(r.isSoftTonal() ? 0f : 1f);
        headerDivider.setBackgroundColor(div); footDivider.setBackgroundColor(div); ThemeIcons.applyTo(headerIcon, "ic_archive", theme.accent);
        styleTv(titleView, theme, 14.5f, true, theme.fg); metaPill.applyTheme(theme);
        for (ImageView iv : new ImageView[] { refreshBtn, closeBtn, previewCloseBtn }) { ThemeIcons.applyTo(iv, (String) iv.getTag(), theme.fgSub); iv.setBackground(WorkspaceFilesPane.ripple(theme, 8, 0)); }
        crumbBg.setColor(theme.tokens.bg2); crumbBg.setCornerRadius(theme.dpF(9f)); crumbBg.setStroke(csw, csw > 0 ? theme.border : 0);
        crumbsScroll.setBackground(crumbBg); crumbsScroll.setPadding(theme.dp(8), theme.dp(4), theme.dp(8), theme.dp(4));
        banner.applyTheme(theme); jobStrip.applyTheme(theme); previewBar.applyTheme(theme); emptyState.applyTheme(theme);
        float br = theme.dpF(3f); trackBg.setColor(theme.tokens.bg3); trackBg.setCornerRadius(br); fillBg.setColor(theme.accent); fillBg.setCornerRadius(br);
        styleTv(jobText, theme, 12.5f, true, theme.fg); styleTv(previewName, theme, 13f, true, theme.fg); previewName.setTypeface(theme.monoTypeface);
        styleTv(previewMeta, theme, 11.5f, false, theme.fgSub); styleTv(countLabel, theme, 11.5f, false, theme.fgMuted);
        for (TextView b : new TextView[] { createBtn, jobCancelBtn, previewExtractBtn, extractSelBtn }) PageShellKit.StyledButton.styleButton(b, theme, "ghost", true);
        PageShellKit.StyledButton.styleButton(encBtn, theme, "subtle", true); PageShellKit.StyledButton.styleButton(previewOpenBtn, theme, "primary", true); PageShellKit.StyledButton.styleButton(extractAllBtn, theme, "primary", true);
        listView.setPadding(theme.dp(10), theme.dp(2), theme.dp(10), theme.dp(8)); adapter.applyTheme(theme); renderCrumbs(); syncActionBar();
    }

    public void setInsets(int l, int t, int r, int b) { if (getPaddingLeft() != l || getPaddingTop() != t || getPaddingRight() != r || getPaddingBottom() != b) setPadding(l, t, r, b); }
    public boolean back() {
        if (destroyed) return false;
        if (dialogs.dismissIfShowing() || (previewBar.getVisibility() == VISIBLE && hidePreviewBack())) return true;
        if (inArchive && !subDir.isEmpty()) { int s = subDir.lastIndexOf('/'); loadArchive(archivePath, s > 0 ? subDir.substring(0, s) : "", true, false); return true; }
        if (inArchive && openedFromFolder) { exitArchiveToFolder(); return true; }
        return false;
    }
    private boolean hidePreviewBack() { hidePreview(); return true; }
    public void destroy() { destroyed = true; password = ""; lastExtractReq = null; stopPolling(); cancelFuture(loadWork); loadWork = null; cancelFuture(previewWork); previewWork = null; dialogs.destroy(); io.shutdownNow(); main.removeCallbacksAndMessages(null); }

    private void reload() { if (!destroyed) { if (inArchive) loadArchive(archivePath, subDir, true, archiveInfo == null || !archiveInfo.ok()); else loadFolder(); } }
    private void exitArchiveToFolder() { inArchive = false; openedFromFolder = false; archivePath = ""; subDir = ""; encoding = "auto"; password = ""; lastExtractReq = null; archiveInfo = null; archiveEntries = List.of(); checkedPaths.clear(); hidePreview(); clearBanner(); loadFolder(); }
    private long beginLoad() { cancelFuture(loadWork); loading = true; loadFailed = false; hidePreview(); updateHeader(); renderCrumbs(); renderEmpty("ic_archive", NativeTheme.t("加载中…"), "", null, null); return ++loadGen; }
    private void failLoad(String key, String err, Runnable retry) { loadFailed = true; showBanner("err", err, retry != null ? NativeTheme.t("刷新") : null, retry); renderEmpty("ic_archive", NativeTheme.t(key), err, null, null); updateHeader(); }
    private void loadFolder() {
        clearBanner(); long gen = beginLoad(); String dir = folderPath;
        loadWork = runAsync(() -> backend.listFolder(dir), res -> { if (destroyed || gen != loadGen) return; loading = false; if (!res.err().isEmpty()) { folderEntries = List.of(); failLoad("加载失败", res.err(), this::loadFolder); return; } folderEntries = res.val() == null ? List.of() : List.copyOf(res.val()); renderCurrentList(); updateHeader(); });
    }
    private void loadArchive(String path, String nextSubDir, boolean keepPw, boolean refreshInfo) {
        if (!keepPw || !path.equals(archivePath)) { password = ""; lastExtractReq = null; encoding = "auto"; archiveInfo = null; }
        archivePath = path; inArchive = true; subDir = nextSubDir == null ? "" : nextSubDir; checkedPaths.clear(); selectedPath = ""; if (refreshInfo) clearBanner();
        long gen = beginLoad(); String pw = password, enc = encoding, dir = subDir;
        loadWork = runAsync(() -> refreshInfo ? backend.open(path, dir, pw, enc) : new WorkspaceArchiveBackend.OpenResult(archiveInfo, backend.list(path, dir, pw, enc)), res -> {
            if (destroyed || gen != loadGen) return; loading = false;
            if (!res.err().isEmpty()) { failLoad("无法打开压缩包", NativeTheme.f("打不开压缩包：{0}", res.err()), this::reload); return; }
            if (res.val().info() != null) archiveInfo = res.val().info();
            if (archiveInfo != null && !archiveInfo.error().isEmpty()) { failLoad("无法打开压缩包", archiveInfo.error(), null); return; }
            if (archiveInfo != null && (archiveInfo.headerEncrypted() || archiveInfo.wrongPassword())) { askArchivePassword(archiveInfo.wrongPassword(), () -> loadArchive(archivePath, subDir, true, true)); return; }
            WorkspaceArchiveModels.EntryPage page = res.val().page(); if (page == null) return;
            if (page.needsPassword()) { askArchivePassword(page.wrongPassword(), () -> loadArchive(archivePath, subDir, true, refreshInfo)); return; }
            if (!page.error().isEmpty()) { failLoad("加载失败", page.error(), this::reload); return; }
            subDir = trimSubDir(page.subDir()); archiveEntries = page.entries(); totalCount = page.totalCount();
            if (archiveInfo != null && archiveInfo.encrypted() && password.isEmpty()) showBanner("warn", NativeTheme.t("已加密"), NativeTheme.t("输入密码"), () -> showPasswordDialog(false, np -> { password = np; clearBanner(); reload(); }));
            else if (page.truncated()) showBanner("info", NativeTheme.f("仅列出前 {0} 项，更多条目请解压后查看", archiveEntries.size()), null, null); else clearBanner();
            updateHeader(); renderCrumbs(); renderCurrentList();
        });
    }
    private void askArchivePassword(boolean wrong, Runnable retry) {
        loadFailed = true; archiveEntries = List.of(); adapter.submitList(List.of()); updateHeader(); Runnable ask = () -> showPasswordDialog(wrong, pw -> { password = pw; retry.run(); });
        showBanner(wrong ? "err" : "warn", NativeTheme.t(wrong ? "密码不对，再试一次" : "此压缩包已加密"), NativeTheme.t("输入密码"), ask);
        renderEmpty("ic_lock", NativeTheme.t(wrong ? "密码不对" : "需要密码"), WorkspaceFiles.name(archivePath), NativeTheme.t("输入密码"), ask); ask.run();
    }
    private void updateHeader() {
        titleView.setText(inArchive ? WorkspaceFiles.name(archivePath) : NativeTheme.t("压缩包"));
        if (inArchive && archiveInfo != null && (!archiveInfo.format().isEmpty() || archiveInfo.size() > 0L)) {
            String f = archiveInfo.format().toUpperCase(java.util.Locale.ROOT), sz = archiveInfo.size() > 0L ? WorkspaceFiles.formatSize(archiveInfo.size()) : "";
            metaPill.setStatus(archiveInfo.encrypted() ? "warn" : "neutral", !f.isEmpty() && !sz.isEmpty() ? (f + " · " + sz) : (f + sz)); metaPill.setVisibility(VISIBLE);
        } else if (!inArchive && !loading) { int n = 0; for (WorkspaceFiles.Entry e : folderEntries) if (isFolderArchive(e)) n++; metaPill.setStatus("neutral", String.valueOf(n)); metaPill.setVisibility(VISIBLE); }
        else metaPill.setVisibility(GONE);
        boolean showEnc = inArchive && archiveInfo != null && (archiveInfo.needsEncoding() || "zip".equalsIgnoreCase(archiveInfo.format()) || !"auto".equals(encoding));
        encBtn.setVisibility(showEnc ? VISIBLE : GONE);
        if (showEnc) { String c = "auto".equals(encoding) && !archiveInfo.detectedEncoding().isEmpty() ? archiveInfo.detectedEncoding() : encoding; encBtn.setText(("auto".equalsIgnoreCase(c) ? NativeTheme.t("自动") : c.toUpperCase(java.util.Locale.ROOT)) + " ▾"); }
        boolean showActions = inArchive && !loading && !loadFailed && archiveInfo != null && archiveInfo.ok();
        actionBar.setVisibility(showActions ? VISIBLE : GONE); footDivider.setVisibility(showActions ? VISIBLE : GONE); syncActionBar();
    }
    private void renderCrumbs() {
        crumbsRow.removeAllViews();
        if (!inArchive) { addCrumb(WorkspaceFiles.displayRoot(folderPath), true, null); return; }
        if (openedFromFolder) { addCrumb(NativeTheme.t("压缩包"), false, this::exitArchiveToFolder); addCrumb("/", false, null); }
        String[] parts = subDir.isEmpty() ? new String[0] : subDir.split("/"); addCrumb(NativeTheme.t("根目录"), parts.length == 0, () -> { if (!subDir.isEmpty()) loadArchive(archivePath, "", true, false); });
        StringBuilder acc = new StringBuilder();
        for (int i = 0; i < parts.length; i++) { if (parts[i].isEmpty()) continue; addCrumb("/", false, null); if (acc.length() > 0) acc.append('/'); acc.append(parts[i]); String tgt = acc.toString(); boolean last = i == parts.length - 1; addCrumb(parts[i], last, last ? null : () -> loadArchive(archivePath, tgt, true, false)); }
        crumbsScroll.post(() -> crumbsScroll.fullScroll(View.FOCUS_RIGHT));
    }
    private void addCrumb(String text, boolean cur, Runnable click) {
        boolean sep = "/".equals(text) && click == null && !cur;
        TextView tv = makeTv(getContext(), theme, 12f, cur, sep ? ThemeTokens.withAlpha(theme.fgMuted, 130) : (cur ? theme.accent : theme.fgSub), null);
        tv.setText(text); tv.setSingleLine(true); tv.setPadding(theme.dp(sep ? 2 : 4), theme.dp(sep ? 0 : 2), theme.dp(sep ? 2 : 4), theme.dp(sep ? 0 : 2));
        if (click != null) { tv.setClickable(true); tv.setFocusable(true); tv.setOnClickListener(v -> click.run()); } crumbsRow.addView(tv);
    }
    private void renderCurrentList() {
        List<RowItem> rows = new ArrayList<>();
        if (inArchive) {
            for (WorkspaceArchiveModels.Entry e : archiveEntries) rows.add(new RowItem(e.path(), e.name(), e.dir(), e.size(), e.packedSize(), e.encrypted(), e.isNestedArchive(), true, checkedPaths.contains(e.path()), e.path().equals(selectedPath), false));
            if (rows.isEmpty()) renderEmpty("ic_folder", NativeTheme.t("空目录"), "", null, null); else { emptyState.setVisibility(GONE); listView.setVisibility(VISIBLE); }
        } else {
            for (WorkspaceFiles.Entry e : folderEntries) if (isFolderArchive(e)) rows.add(new RowItem(joinChild(folderPath, e.name()), e.name(), false, e.size(), 0L, false, true, false, false, false, true));
            if (rows.isEmpty()) renderEmpty("ic_archive", NativeTheme.t("暂无压缩包"), WorkspaceFiles.displayRoot(folderPath), NativeTheme.t("新建压缩包"), this::startCreateFlow); else { emptyState.setVisibility(GONE); listView.setVisibility(VISIBLE); }
        }
        adapter.submitList(rows); syncActionBar();
    }
    private void renderEmpty(String ic, String title, String sub, String act, Runnable cb) { listView.setVisibility(GONE); emptyState.setVisibility(VISIBLE); emptyState.setContent(ic, title, sub); emptyState.setAction(act, cb); }
    private void syncActionBar() { if (!inArchive) return; int n = archiveEntries.size(), p = checkedPaths.size(); countLabel.setText(totalCount > n ? NativeTheme.f("{0} / {1} 项", n, totalCount) : NativeTheme.f("{0} 项", n)); extractSelBtn.setText(NativeTheme.f("解压选中（{0}）", p)); extractSelBtn.setEnabled(p > 0); extractSelBtn.setAlpha(p > 0 ? 1f : 0.42f); }
    private void onCheckToggled(RowItem it) { if (!destroyed && inArchive && it != null && it.checkable()) { if (!checkedPaths.remove(it.id())) checkedPaths.add(it.id()); renderCurrentList(); } }
    private void onRowClicked(RowItem it) {
        if (destroyed || it == null) return;
        if (it.folderArchive()) { openedFromFolder = true; loadArchive(it.id(), "", false, true); return; }
        if (it.dir()) { loadArchive(archivePath, it.id(), true, false); return; }
        for (WorkspaceArchiveModels.Entry e : archiveEntries) if (e.path().equals(it.id())) { selectedPath = e.path(); renderCurrentList(); previewEntry(e); return; }
    }

    private void previewEntry(WorkspaceArchiveModels.Entry entry) {
        cancelFuture(previewWork); long gen = ++previewGen; activePreviewEntry = entry; activePreview = null;
        previewBar.setVisibility(VISIBLE); previewName.setText(entry.name()); previewMeta.setText(WorkspaceFiles.formatSize(entry.size()) + " · " + NativeTheme.t("解出中…")); previewOpenBtn.setEnabled(false); previewOpenBtn.setAlpha(0.45f);
        String p = archivePath, ep = entry.path(), pw = password, enc = encoding;
        previewWork = runAsync(() -> backend.preview(p, ep, pw, enc), res -> {
            if (destroyed || gen != previewGen) return;
            if (!res.err().isEmpty()) { previewMeta.setText(res.err()); return; }
            WorkspaceArchiveModels.PreviewResult pv = res.val();
            if (pv.needsPassword()) { boolean wrong = !password.isEmpty(); if (wrong) showBanner("err", NativeTheme.t("密码不对，再试一次"), null, null); previewMeta.setText(NativeTheme.t(wrong ? "密码不对" : "需要密码")); showPasswordDialog(wrong, np -> { password = np; clearBanner(); previewEntry(entry); }); return; }
            if (!pv.ok()) { previewMeta.setText(pv.error().isEmpty() ? NativeTheme.t("读取失败") : pv.error()); return; }
            activePreview = pv; StringBuilder m = new StringBuilder(WorkspaceFiles.formatSize(entry.size()));
            if (entry.packedSize() > 0L && entry.packedSize() != entry.size()) m.append(" · ").append(NativeTheme.f("压缩后 {0}", WorkspaceFiles.formatSize(entry.packedSize())));
            if (pv.nestedArchive()) m.append(" · ").append(NativeTheme.t("嵌套压缩包，建议解压后查看")); else if (pv.truncated()) m.append(" · ").append(NativeTheme.t("只显示开头的一部分"));
            if (entry.encrypted()) m.append(" · ").append(NativeTheme.t("已加密"));
            previewMeta.setText(m.toString()); boolean ok = !pv.text().isEmpty() || !pv.tempPath().isEmpty(); previewOpenBtn.setEnabled(ok); previewOpenBtn.setAlpha(ok ? 1f : 0.45f);
        });
    }
    private void openActivePreview() {
        if (destroyed || activePreview == null) return;
        WorkspaceArchiveModels.PreviewResult pv = activePreview;
        if (!pv.text().isEmpty()) {
            FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(getContext(), theme, pv.name()); TextView tv = makeTv(getContext(), theme, 12.5f, false, theme.fg, null); tv.setTypeface(theme.monoTypeface);
            tv.setText(pv.truncated() ? pv.text() + "\n…(" + NativeTheme.t("只显示开头的一部分") + ")" : pv.text()); gd.body().addView(tv, new LayoutParams(MP, WC));
            if (!pv.tempPath().isEmpty() && callbacks != null) gd.addFooterButton(NativeTheme.t("查看"), "primary", () -> { gd.dismiss(); callbacks.onOpenPreviewFile(pv.tempPath(), pv.name(), archivePath); });
            gd.addFooterButton(NativeTheme.t("关闭"), "ghost", gd::dismiss); trackAndShow(gd, null); return;
        }
        if (!pv.tempPath().isEmpty() && callbacks != null) callbacks.onOpenPreviewFile(pv.tempPath(), pv.name(), archivePath); else toast(getContext(), "无可内嵌预览");
    }
    private void hidePreview() { cancelFuture(previewWork); previewWork = null; previewGen++; activePreviewEntry = null; activePreview = null; selectedPath = ""; previewBar.setVisibility(GONE); if (inArchive && !loading) renderCurrentList(); }

    private void showEncodingDialog() {
        if (destroyed || !inArchive) return;
        List<String> encs = (archiveInfo != null && archiveInfo.encodings().size() > 1) ? archiveInfo.encodings() : WorkspaceArchiveModels.DEFAULT_ENCODINGS;
        String[] labels = new String[encs.size()]; int checked = 0;
        for (int i = 0; i < encs.size(); i++) { String e = encs.get(i); labels[i] = "auto".equalsIgnoreCase(e) ? NativeTheme.t("自动") : e.toUpperCase(java.util.Locale.ROOT); if (e.equalsIgnoreCase(encoding)) checked = i; }
        WorkspaceFileMenuPopover.showSingleChoice(getContext(), theme, encBtn, NativeTheme.t("文件名编码"), labels, checked,
            i -> { encoding = encs.get(i); updateHeader(); loadArchive(archivePath, subDir, true, false); }, dialogs);
    }
    private void showPasswordDialog(boolean wrong, Consumer<String> onSubmit) {
        if (destroyed) return;
        Context ctx = getContext(); FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.t("输入密码"));
        if (gd.dialog().getWindow() != null) gd.dialog().getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        TextView note = makeTv(ctx, theme, 12.5f, false, theme.fgSub, null); note.setText(WorkspaceFiles.name(archivePath)); gd.body().addView(note, llp(MP, WC, 0, 0, 0, theme.dp(8)));
        if (wrong) gd.body().addView(new PageShellKit.BannerView(ctx, theme, "err", NativeTheme.t("密码不对，再试一次")), llp(MP, WC, 0, 0, 0, theme.dp(10)));
        EditText pwIn = styledInput(ctx, theme, NativeTheme.t("输入密码"), true); gd.body().setFocusableInTouchMode(true); gd.body().addView(pwIn, new LayoutParams(MP, WC)); pwIn.clearFocus();
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("确定"), "primary", () -> { String v = pwIn.getText() == null ? "" : pwIn.getText().toString(); pwIn.setText(""); gd.dismiss(); onSubmit.accept(v); });
        trackAndShow(gd, () -> pwIn.setText(""));
    }
    private void showExtractDialog(List<String> items) {
        if (destroyed || !inArchive || archivePath.isEmpty()) return;
        Context ctx = getContext(); String baseDir = WorkspaceFiles.parent(archivePath), stem = archiveStem(WorkspaceFiles.name(archivePath)), defDest = joinChild(baseDir, stem);
        String what = (items == null || items.isEmpty()) ? NativeTheme.t("全部") : (items.size() == 1 ? WorkspaceFiles.name(items.get(0)) : NativeTheme.f("选中的 {0} 项", items.size()));
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.f("解压 {0}", what)); gd.body().setFocusableInTouchMode(true);
        EditText destIn = styledInput(ctx, theme, defDest, false); destIn.setTypeface(theme.monoTypeface); destIn.setText(defDest); destIn.setSelection(defDest.length()); destIn.clearFocus(); addField(gd.body(), ctx, theme, "解压到", destIn, 8);
        LinearLayout q = hRow(ctx); q.addView(PageShellKit.StyledButton.makeButton(ctx, theme, "./" + stem + "/", "ghost", true, () -> destIn.setText(defDest))); q.addView(mkBtn(ctx, theme, "当前目录", "ghost", () -> destIn.setText(baseDir)), llp(WC, WC, theme.dp(8), 0, 0, 0)); gd.body().addView(q, llp(MP, WC, 0, 0, 0, theme.dp(8)));
        TextView hint = makeTv(ctx, theme, 11.5f, false, theme.tokens.fg3Decor, null); hint.setText(NativeTheme.t("目标里已有同名的文件不会被覆盖，新解出来的会改名为「名字 (2)」。软链接不解出。")); gd.body().addView(hint, new LayoutParams(MP, WC));
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("解压"), "primary", () -> { String dest = trimPath(destIn.getText() == null ? "" : destIn.getText().toString()); if (!dest.startsWith("/")) { toast(ctx, "要写完整路径（以 / 开头）"); return; } gd.dismiss(); startExtractJob(new WorkspaceArchiveModels.ExtractRequest(archivePath, dest, items, password, encoding)); });
        trackAndShow(gd, null);
    }
    private void startCreateFlow() {
        if (destroyed || creatingArchive) return; String dir = inArchive ? WorkspaceFiles.parent(archivePath) : folderPath;
        if (!inArchive && !folderEntries.isEmpty()) { pickItemsForCreate(dir, folderEntries); return; }
        creatingArchive = true;
        if (runAsync(() -> backend.listFolder(dir), res -> { creatingArchive = false; if (destroyed) return; List<WorkspaceFiles.Entry> ents = res.val(); if (!res.err().isEmpty() || ents == null || ents.isEmpty()) toastRaw(getContext(), res.err().isEmpty() ? NativeTheme.t("空目录") : res.err()); else pickItemsForCreate(dir, ents); }) == null) creatingArchive = false;
    }
    private void pickItemsForCreate(String dir, List<WorkspaceFiles.Entry> ents) {
        if (ents.size() == 1) { openCreateDialog(dir, List.of(joinChild(dir, ents.get(0).name()))); return; }
        String[] names = new String[ents.size()]; boolean[] picked = new boolean[ents.size()]; int nonArc = 0;
        for (int i = 0; i < ents.size(); i++) { WorkspaceFiles.Entry e = ents.get(i); names[i] = e.directory() ? e.name() + "/" : e.name(); if (!isFolderArchive(e)) { picked[i] = true; nonArc++; } }
        if (nonArc == 0) for (int i = 0; i < picked.length; i++) picked[i] = true;
        trackAndShow(WorkspaceFileDialogs.buildMultiChoiceDialog(getContext(), theme, NativeTheme.t("选择要压缩的项"), names, picked, () -> {
            List<String> chosen = new ArrayList<>();
            for (int i = 0; i < ents.size(); i++) if (picked[i]) chosen.add(joinChild(dir, ents.get(i).name()));
            if (chosen.isEmpty()) toast(getContext(), "请至少选择一项"); else openCreateDialog(dir, chosen);
        }), null);
    }
    /** 6 格式压缩创建弹层（可被文件树多选直接复用；含密码输入栏时对窗口启用 FLAG_SECURE）。 */
    public static FormControlsKit.GoldenDialog showCreateArchiveDialog(Context ctx, NativeTheme theme, String targetDir, List<String> items, Consumer<WorkspaceArchiveModels.CreateRequest> onConfirm) { return showCreateArchiveDialog(ctx, theme, targetDir, items, onConfirm, null); }
    private static FormControlsKit.GoldenDialog showCreateArchiveDialog(Context ctx, NativeTheme theme, String targetDir, List<String> items, Consumer<WorkspaceArchiveModels.CreateRequest> onConfirm, Consumer<android.app.Dialog> onDismiss) {
        if (!ThemeDialogControls.isContextUsable(ctx)) return null;
        List<String> safe = items == null ? List.of() : List.copyOf(items); String dir = trimPath(targetDir); if (dir.isEmpty()) dir = "/sdcard";
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, theme, safe.size() == 1 ? NativeTheme.f("压缩「{0}」", WorkspaceFiles.name(safe.get(0))) : NativeTheme.f("压缩 {0} 项", safe.size()));
        if (gd.dialog().getWindow() != null) gd.dialog().getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        String def = safe.size() == 1 ? archiveStem(WorkspaceFiles.name(safe.get(0))) : WorkspaceFiles.name(dir); if (def.isEmpty() || "/".equals(def)) def = "archive";
        LinearLayout body = gd.body(), lvlBox = vBox(ctx), pwBox = vBox(ctx); body.setFocusableInTouchMode(true);
        EditText nameIn = styledInput(ctx, theme, def, false); nameIn.setText(def); nameIn.setSelection(def.length()); nameIn.clearFocus(); addField(body, ctx, theme, "压缩包名称", nameIn, 10);
        FormControlsKit.SegmentedBar fmtBar = new FormControlsKit.SegmentedBar(ctx, theme), lvlBar = new FormControlsKit.SegmentedBar(ctx, theme);
        List<FormControlsKit.SegmentedBar.Option> opts = new ArrayList<>(); for (WorkspaceArchiveModels.FormatSpec sp : WorkspaceArchiveModels.FORMATS) opts.add(new FormControlsKit.SegmentedBar.Option(sp.id(), sp.ext()));
        fmtBar.setOptions(opts); fmtBar.setSelected("zip"); addField(body, ctx, theme, "格式", fmtBar, 10);
        lvlBar.setOptions(new String[] { "0", "1", "5", "9" }, new String[] { NativeTheme.t("仅存储"), NativeTheme.t("最快"), NativeTheme.t("标准"), NativeTheme.t("极限") });
        lvlBar.setSelected("5"); addField(lvlBox, ctx, theme, "压缩级别", lvlBar, 0); body.addView(lvlBox, llp(MP, WC, 0, 0, 0, theme.dp(10)));
        EditText pwIn = styledInput(ctx, theme, NativeTheme.t("密码（没加密就留空）"), true); pwIn.clearFocus(); addField(pwBox, ctx, theme, "密码（可选，zip / 7z）", pwIn, 0); body.addView(pwBox, llp(MP, WC, 0, 0, 0, theme.dp(6)));
        FormControlsKit.ToggleSwitch encSw = new FormControlsKit.ToggleSwitch(ctx, theme); FormControlsKit.SettingRow encRow = new FormControlsKit.SettingRow(ctx, theme, NativeTheme.t("连文件名一起加密（7z）"), null, encSw); body.addView(encRow, new LayoutParams(MP, WC));
        TextView note = makeTv(ctx, theme, 11.5f, false, theme.tokens.fg3Decor, null); note.setText(NativeTheme.t("zip 加密用 AES-256；老的解压软件可能打不开，要通用就别设密码。.ssh 这类凭据目录不会打进去。")); body.addView(note, llp(MP, WC, 0, theme.dp(8), 0, 0));
        Consumer<String> syncFmt = id -> { WorkspaceArchiveModels.FormatSpec sp = WorkspaceArchiveModels.formatById(id); if (sp == null) return; lvlBox.setVisibility(sp.supportsLevel() ? VISIBLE : GONE); pwBox.setVisibility(sp.supportsPassword() ? VISIBLE : GONE); pwIn.setEnabled(sp.supportsPassword()); if (!sp.supportsPassword()) pwIn.setText(""); encRow.setVisibility(sp.supportsEncryptNames() ? VISIBLE : GONE); if (!sp.supportsEncryptNames()) encSw.setChecked(false); };
        fmtBar.setOnSelect(syncFmt); syncFmt.accept("zip"); final String outDir = dir;
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("压缩"), "primary", () -> {
            WorkspaceArchiveModels.FormatSpec sp = WorkspaceArchiveModels.formatById(fmtBar.getSelectedId()); if (sp == null || safe.isEmpty()) return;
            String raw = nameIn.getText() == null ? "" : nameIn.getText().toString().trim(); if (raw.isEmpty() || ".".equals(raw) || "..".equals(raw) || raw.indexOf('/') >= 0 || raw.indexOf('\0') >= 0) { toast(ctx, "名称里不能有 /"); return; }
            String outName = raw.toLowerCase(java.util.Locale.ROOT).endsWith(sp.ext()) ? raw : (raw + sp.ext()), pw = sp.supportsPassword() && pwIn.getText() != null ? pwIn.getText().toString() : "";
            boolean encNames = sp.supportsEncryptNames() && !pw.isEmpty() && encSw.isChecked(); pwIn.setText(""); gd.dismiss();
            if (onConfirm != null) onConfirm.accept(new WorkspaceArchiveModels.CreateRequest(safe, joinChild(outDir, outName), sp.id(), parseLevel(lvlBar.getSelectedId()), pw, encNames));
        });
        gd.setOnDismiss(() -> { pwIn.setText(""); if (onDismiss != null) onDismiss.accept(gd.dialog()); });
        return WorkspaceFileMenuPopover.safeShowDialog(gd, ctx, theme) ? gd : null;
    }
    private void startExtractJob(WorkspaceArchiveModels.ExtractRequest req) { lastExtractReq = req; startJob("extract", req.dest(), () -> backend.startExtract(req)); }
    private void startCreateJob(WorkspaceArchiveModels.CreateRequest req) { lastExtractReq = null; startJob("create", req.dest(), () -> backend.startCreate(req)); }
    private void startJob(String kind, String dest, java.util.concurrent.Callable<WorkspaceArchiveBackend.JobStatus> starter) {
        if (destroyed) return;
        stopPolling(); long token = ++pollGen; activeJobKind = kind; activeJobDest = dest; activeJobId = ""; cancelling = false; pollFails = 0; showJobStrip(0);
        pollWork = runAsync(starter, res -> { if (destroyed || token != pollGen) return; if (!res.err().isEmpty() || res.val() == null) { hideJobStrip(); showBanner("err", res.err().isEmpty() ? NativeTheme.t("操作失败") : res.err(), null, null); return; } handleJobStatus(res.val(), token); });
    }
    private void handleJobStatus(WorkspaceArchiveBackend.JobStatus st, long token) {
        if (destroyed || token != pollGen) return;
        if (!st.id().isEmpty()) activeJobId = st.id(); if (!st.dest().isEmpty()) activeJobDest = st.dest();
        if (st.isRunning()) { showJobStrip(st.pct()); schedulePoll(token); return; }
        hideJobStrip();
        if (st.isDone()) {
            String msg = "extract".equals(activeJobKind) ? NativeTheme.f("已解压到 {0}", activeJobDest) : NativeTheme.f("已压缩为 {0}", activeJobDest), dirToOpen = "extract".equals(activeJobKind) ? activeJobDest : WorkspaceFiles.parent(activeJobDest);
            toastRaw(getContext(), msg); if (callbacks != null) callbacks.onFilesMutated();
            showBanner("info", msg, NativeTheme.t("打开目录"), () -> { if (callbacks != null) callbacks.onOpenExtractedDir(dirToOpen); });
            if (!inArchive) loadFolder(); else { checkedPaths.clear(); renderCurrentList(); }
            return;
        }
        if ((st.wrongPassword() || "password required".equalsIgnoreCase(st.error()) || "password_required".equalsIgnoreCase(st.error())) && "extract".equals(activeJobKind) && lastExtractReq != null) {
            boolean wrong = !lastExtractReq.password().isEmpty() && st.wrongPassword();
            Runnable retry = () -> { WorkspaceArchiveModels.ExtractRequest p = lastExtractReq; if (p != null) showPasswordDialog(wrong, pw -> { password = pw; clearBanner(); startExtractJob(new WorkspaceArchiveModels.ExtractRequest(p.path(), p.dest(), p.items(), pw, p.encoding())); }); };
            showBanner(wrong ? "err" : "warn", NativeTheme.t(wrong ? "密码不对，再试一次" : "此压缩包已加密"), NativeTheme.t("输入密码"), retry); retry.run(); return;
        }
        showBanner(st.isCancelled() ? "warn" : "err", st.isCancelled() ? NativeTheme.t("已取消") : (st.error().isEmpty() ? NativeTheme.t("操作失败") : st.error()), null, null);
    }
    private void schedulePoll(long token) {
        if (destroyed || activeJobId.isEmpty()) return;
        pollRunnable = () -> { if (destroyed || token != pollGen) return; String id = activeJobId; pollWork = runAsync(() -> backend.pollJob(id), res -> { if (destroyed || token != pollGen) return; if (!res.err().isEmpty() || res.val() == null) { if (++pollFails > MAX_POLL_FAILS) { hideJobStrip(); showBanner("err", res.err().isEmpty() ? NativeTheme.t("操作失败") : res.err(), null, null); } else schedulePoll(token); return; } pollFails = 0; handleJobStatus(res.val(), token); }); };
        main.postDelayed(pollRunnable, POLL_MS);
    }
    private void cancelActiveJob() { String id = activeJobId; if (destroyed || cancelling || id.isEmpty()) return; cancelling = true; jobCancelBtn.setEnabled(false); jobCancelBtn.setAlpha(0.45f); runAsync(() -> backend.cancelJob(id), res -> { if (!destroyed && id.equals(activeJobId) && !res.err().isEmpty()) { cancelling = false; jobCancelBtn.setEnabled(true); jobCancelBtn.setAlpha(1f); toastRaw(getContext(), res.err()); } }); }
    private void showJobStrip(int pct) { int c = Math.max(0, Math.min(100, pct)); jobText.setText(NativeTheme.t("extract".equals(activeJobKind) ? "解压中" : "压缩中") + " " + c + "%"); LayoutParams lp = (LayoutParams) jobFill.getLayoutParams(); lp.weight = c; jobFill.setLayoutParams(lp); boolean ok = !cancelling && !activeJobId.isEmpty(); jobCancelBtn.setEnabled(ok); jobCancelBtn.setAlpha(ok ? 1f : 0.45f); jobStrip.setVisibility(VISIBLE); }
    private void hideJobStrip() { stopPolling(); activeJobId = ""; cancelling = false; jobStrip.setVisibility(GONE); }
    private void stopPolling() { if (pollRunnable != null) { main.removeCallbacks(pollRunnable); pollRunnable = null; } cancelFuture(pollWork); pollWork = null; }
    private void showBanner(String k, String m, String a, Runnable cb) { banner.setBanner(k, m); banner.setAction(a, cb); banner.setVisibility(VISIBLE); }
    private void clearBanner() { banner.setVisibility(GONE); }
    private void trackAndShow(FormControlsKit.GoldenDialog gd, Runnable onDismiss) { dialogs.show(gd, onDismiss); }
    private void openCreateDialog(String dir, List<String> items) {
        dialogs.dismiss(); Runnable[] done = new Runnable[1];
        WorkspaceFileMenuPopover.trackOpenedDialog(showCreateArchiveDialog(getContext(), theme, dir, items, this::startCreateJob, d -> { if (done[0] != null) done[0].run(); }), done, dialogs);
    }
    private <T> Future<?> runAsync(java.util.concurrent.Callable<T> work, Consumer<Res<T>> cb) {
        if (destroyed || io.isShutdown()) return null;
        try { return io.submit(() -> { Res<T> out; try { out = new Res<>(work.call(), ""); } catch (Exception e) { if (Thread.currentThread().isInterrupted()) return; String m = e.getMessage(); out = new Res<>(null, m == null || m.trim().isEmpty() ? NativeTheme.t("操作失败") : m.trim()); } final Res<T> done = out; if (!Thread.currentThread().isInterrupted()) main.post(() -> { if (!destroyed) cb.accept(done); }); }); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { return null; /* 销毁并发期间忽略迟到提交 */ }
    }
    private static void toast(Context c, String key) { UiToast.show(c, NativeTheme.t(key)); }
    private static void toastRaw(Context c, String msg) { UiToast.show(c, msg); }
    private static void cancelFuture(Future<?> f) { if (f != null) f.cancel(true); }
    private static boolean isFolderArchive(WorkspaceFiles.Entry e) { return !e.directory() && (e.isArchive() || WorkspaceArchiveModels.isArchiveFileName(e.name())); }
    private static String trimPath(String p) { String t = p == null ? "" : p.trim(); while (t.length() > 1 && t.endsWith("/")) t = t.substring(0, t.length() - 1); return t; }
    private static String trimSubDir(String d) { String t = d == null ? "" : d.trim(); while (t.startsWith("/")) t = t.substring(1); while (t.endsWith("/")) t = t.substring(0, t.length() - 1); return t; }
    private static String joinChild(String dir, String name) { return "/".equals(dir) ? ("/" + name) : (dir + "/" + name); }
    private static int parseLevel(String id) { try { return Integer.parseInt(id); } catch (Exception ignored) { return 5; /* 默认标准压缩级别 */ } }
    private static String archiveStem(String name) {
        if (name == null || name.isEmpty()) return "archive"; String low = name.toLowerCase(java.util.Locale.ROOT);
        for (String ext : new String[] { ".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst", ".tar.lzma", ".tbz2", ".tzst", ".tgz", ".tbz", ".txz" }) if (low.endsWith(ext) && name.length() > ext.length()) return name.substring(0, name.length() - ext.length());
        int dot = name.lastIndexOf('.'); return (dot > 0 && name.length() - dot <= 7) ? name.substring(0, dot) : name;
    }
    private static LinearLayout hRow(Context ctx) { LinearLayout l = new LinearLayout(ctx); l.setOrientation(HORIZONTAL); l.setGravity(android.view.Gravity.CENTER_VERTICAL); return l; }
    private static LinearLayout vBox(Context ctx) { LinearLayout l = new LinearLayout(ctx); l.setOrientation(VERTICAL); return l; }
    private static LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) { LayoutParams lp = new LayoutParams(w, h); lp.setMarginStart(ms); lp.topMargin = mt; lp.setMarginEnd(me); lp.bottomMargin = mb; return lp; }
    private static TextView mkBtn(Context ctx, NativeTheme t, String key, String var, Runnable cb) { return PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t(key), var, true, cb); }
    private static void addField(LinearLayout host, Context ctx, NativeTheme t, String key, View v, int mbDp) { TextView lbl = makeTv(ctx, t, 12.5f, true, t.fgSub, null); lbl.setText(NativeTheme.t(key)); host.addView(lbl, llp(MP, WC, 0, 0, 0, t.dp(4))); host.addView(v, llp(MP, WC, 0, 0, 0, t.dp(mbDp))); }
    private static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col, android.text.TextUtils.TruncateAt ell) { TextView tv = new TextView(ctx); tv.setIncludeFontPadding(false); styleTv(tv, t, sp, bold, col); if (ell != null) { tv.setSingleLine(true); tv.setEllipsize(ell); } return tv; }
    private static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) { tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp)); tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface); tv.setTextColor(col); }
    private static EditText styledInput(Context ctx, NativeTheme t, String hint, boolean secret) {
        EditText et = new EditText(ctx); et.setSingleLine(true); et.setIncludeFontPadding(false); et.setHint(hint);
        et.setInputType(secret ? (android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD) : (android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        et.setTextColor(t.fg); et.setHintTextColor(t.tokens.fg3Decor); et.setTypeface(t.uiTypeface); et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, t.uiSp(14f)); et.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        GradientDrawable bg = new GradientDrawable(); SkinRules r = t.tokens.rules; bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark)); bg.setCornerRadius(t.dpF(SkinPageMetrics.searchCornerDp(r)));
        int sw = t.borderPx(SkinPageMetrics.searchStrokeDp(r)); bg.setStroke(sw, sw > 0 ? t.border : 0); et.setBackground(bg); FormControlsKit.applyAccentCursor(et, t); et.clearFocus(); return et;
    }
    private static ImageView iconBtn(Context ctx, NativeTheme t, String ic, String descKey, Runnable cb) { ImageView iv = new ImageView(ctx); iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE); int p = t.dp(7); iv.setPadding(p, p, p, p); String d = NativeTheme.t(descKey); iv.setContentDescription(d); iv.setTooltipText(d); iv.setClickable(true); iv.setFocusable(true); iv.setTag(ic); iv.setOnClickListener(v -> cb.run()); return iv; }
    private static final class EntryAdapter extends ListAdapter<RowItem, EntryAdapter.Holder> {
        static final class Holder extends RecyclerView.ViewHolder { final EntryRowView view; Holder(EntryRowView v) { super(v); this.view = v; } }
        private static final androidx.recyclerview.widget.DiffUtil.ItemCallback<RowItem> DIFF = new androidx.recyclerview.widget.DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull RowItem a, @NonNull RowItem b) { return a.id().equals(b.id()); }
            @Override public boolean areContentsTheSame(@NonNull RowItem a, @NonNull RowItem b) { return a.equals(b); }
        };
        private final Consumer<RowItem> onClick, onCheck; private NativeTheme theme;
        EntryAdapter(NativeTheme theme, Consumer<RowItem> onClick, Consumer<RowItem> onCheck) { super(DIFF); this.theme = theme; this.onClick = onClick; this.onCheck = onCheck; }
        void applyTheme(NativeTheme next) { if (theme != next) { theme = next; if (getItemCount() > 0) notifyItemRangeChanged(0, getItemCount(), "theme"); } }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            EntryRowView v = new EntryRowView(parent.getContext(), theme); Holder h = new Holder(v);
            v.setOnClickListener(x -> { int i = h.getBindingAdapterPosition(); if (i != RecyclerView.NO_POSITION) onClick.accept(getItem(i)); });
            v.checkHit.setOnClickListener(x -> { int i = h.getBindingAdapterPosition(); if (i != RecyclerView.NO_POSITION) onCheck.accept(getItem(i)); }); return h;
        }
        @Override public void onBindViewHolder(@NonNull Holder holder, int pos) { holder.view.bind(getItem(pos), theme); }
    }

    private static final class EntryRowView extends LinearLayout {
        final android.widget.FrameLayout checkHit; private final TextView checkBox, nameView, metaView; private final ImageView iconView, lockView;
        private final GradientDrawable cardFill = new GradientDrawable(), chkBg = new GradientDrawable(); private NativeTheme theme;
        EntryRowView(Context ctx, NativeTheme t) {
            super(ctx); setOrientation(HORIZONTAL); setGravity(android.view.Gravity.CENTER_VERTICAL); setMinimumHeight(t.dp(44)); setFocusable(true);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(MP, WC); lp.bottomMargin = t.dp(6); setLayoutParams(lp); setPaddingRelative(t.dp(8), t.dp(7), t.dp(10), t.dp(7));
            checkHit = new android.widget.FrameLayout(ctx); checkHit.setClickable(true); checkHit.setFocusable(true); checkBox = new TextView(ctx); checkBox.setGravity(android.view.Gravity.CENTER); checkBox.setIncludeFontPadding(false); checkBox.setBackground(chkBg);
            checkHit.addView(checkBox, new android.widget.FrameLayout.LayoutParams(t.dp(18), t.dp(18), android.view.Gravity.CENTER)); addView(checkHit, llp(t.dp(30), t.dp(30), 0, 0, t.dp(4), 0));
            (iconView = new ImageView(ctx)).setScaleType(ImageView.ScaleType.CENTER_INSIDE); addView(iconView, llp(t.dp(18), t.dp(18), 0, 0, t.dp(8), 0));
            addView(nameView = makeTv(ctx, t, 13.5f, false, t.fg, android.text.TextUtils.TruncateAt.END), new LayoutParams(0, WC, 1f));
            (lockView = new ImageView(ctx)).setScaleType(ImageView.ScaleType.CENTER_INSIDE); lockView.setVisibility(GONE); addView(lockView, llp(t.dp(14), t.dp(14), t.dp(6), 0, 0, 0));
            addView(metaView = makeTv(ctx, t, 10.5f, false, t.fgMuted, android.text.TextUtils.TruncateAt.END), llp(WC, WC, t.dp(8), 0, 0, 0));
        }
        void bind(RowItem item, NativeTheme next) {
            boolean active = item.selected() || item.checked(); SkinRules r = next.tokens.rules;
            if (theme != next) { theme = next; cardFill.setCornerRadius(theme.dpF(10f)); setBackground(cardFill); setForeground(WorkspaceFilesPane.ripple(theme, 10, 0)); chkBg.setCornerRadius(theme.dpF(5f)); styleTv(checkBox, theme, 11.5f, true, theme.tokens.onAccent); styleTv(nameView, theme, 13.5f, false, theme.fg); styleTv(metaView, theme, 10.5f, false, theme.fgMuted); }
            cardFill.setColor(active ? theme.tokens.accentSoft : SkinPageMetrics.panelBgColor(theme.tokens, theme.dark));
            int sw = theme.borderPx(active ? 1.5f : (r.isSoftTonal() ? 0f : 1f)); cardFill.setStroke(sw, active ? theme.accent : (r.isSoftTonal() ? 0 : theme.border));
            checkHit.setVisibility(item.checkable() ? VISIBLE : GONE); if (item.checkable()) { checkBox.setText(item.checked() ? "✓" : ""); chkBg.setColor(item.checked() ? theme.accent : 0); chkBg.setStroke(theme.borderPx(1.5f), item.checked() ? theme.accent : theme.fgMuted); }
            ThemeIcons.applyTo(iconView, item.dir() ? "ic_folder" : (item.nestedArchive() ? "ic_archive" : "ic_file"), item.dir() ? theme.accent : (item.nestedArchive() ? theme.warnColor : theme.fgSub));
            nameView.setText(item.dir() ? (item.name() + "/") : item.name()); lockView.setVisibility(item.encrypted() ? VISIBLE : GONE); if (item.encrypted()) ThemeIcons.applyTo(lockView, "ic_lock", theme.warnColor);
            String meta = item.dir() ? "" : (item.packedSize() > 0L && item.packedSize() != item.size() ? (WorkspaceFiles.formatSize(item.size()) + " / " + WorkspaceFiles.formatSize(item.packedSize())) : WorkspaceFiles.formatSize(item.size()));
            metaView.setText(meta); metaView.setVisibility(meta.isEmpty() ? GONE : VISIBLE); setSelected(active);
        }
    }
}
