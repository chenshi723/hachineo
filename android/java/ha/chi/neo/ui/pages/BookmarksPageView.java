package ha.chi.neo.ui.pages;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.NativePagesClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageDialogs;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原生「书签」管理整页（对齐 4 皮肤令牌，支持普通列表 / 批量选择 / 批量删除 / 完整正文 Markdown 导出）。
 * RecyclerView + AsyncListDiffer 零 notifyDataSetChanged / 零 setTextIsSelectable。
 */
public final class BookmarksPageView extends FrameLayout implements CenterPageView {
    private static final int MP = BookmarksPageHelper.MP, WC = BookmarksPageHelper.WC;
    private static final String PAYLOAD_THEME = "theme";

    public sealed interface BmRow permits BannerRow, EmptyRow, GroupRow, ItemRow { String stableId(); }
    public record BannerRow(String msg) implements BmRow { @Override public String stableId() { return "banner"; } }
    public record EmptyRow(boolean error, String msg) implements BmRow { @Override public String stableId() { return "empty"; } }
    public record GroupRow(String sid, String title, int count, boolean stale, boolean first, boolean selectMode, boolean allSelected) implements BmRow {
        public GroupRow(String sid, String title, int count, boolean stale, boolean first) { this(sid, title, count, stale, first, false, false); }
        @Override public String stableId() { return "grp:" + sid; }
    }
    public record ItemRow(DrawerModels.BookmarkItem item, boolean deleting, boolean lastInGroup, boolean selectMode, boolean selected) implements BmRow {
        public ItemRow(DrawerModels.BookmarkItem item, boolean deleting, boolean lastInGroup) { this(item, deleting, lastInGroup, false, false); }
        @Override public String stableId() { return "bm:" + item.id(); }
    }

    /** 纯 JVM 可测：书签导出代次门控（离页/返回/销毁均立即作废在途回调，防止迟到弹窗或状态覆盖）。 */
    public static final class ExportGate {
        private int gen, activeGen;
        public boolean isExporting() { return activeGen != 0; }
        public int begin() { activeGen = ++gen; return activeGen; }
        public boolean complete(int g, boolean destroyed) { if (activeGen == g) activeGen = 0; return !destroyed && g == gen; }
        public boolean cancel() { if (activeGen == 0) return false; gen++; activeGen = 0; return true; }
        public void invalidateAll() { gen++; activeGen = 0; }
    }

    private final CenterPageHost host;
    private final LinearLayout shell;
    private final BookmarksPageHelper.ChromeBar chromeBar;
    private final RecyclerView rv;
    private final BmAdapter adapter;
    private final PageDialogs.Slot dialogSlot = new PageDialogs.Slot();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread th = new Thread(r, "hachineo-bookmarks-page"); th.setDaemon(true); return th;
    });
    private final AtomicInteger loadGen = new AtomicInteger(0);
    private final Set<String> deletingIds = new HashSet<>();
    private final Set<String> selectedIds = new LinkedHashSet<>();
    private final ExportGate exportGate = new ExportGate();

    private NativeTheme theme;
    private BookmarksPageHelper.Mode mode = BookmarksPageHelper.Mode.LIST;
    private NativeDrawerClient.ExportResult exportedResult;
    private List<DrawerModels.BookmarkItem> items = List.of();
    private boolean loaded, unreadable, visible, batchDeleting;
    private volatile boolean destroyed;
    private String loadError = "";
    private int insetL, insetT, insetR, insetB, lastWidthPx;

    public BookmarksPageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        this.theme = theme; this.host = host;
        dialogSlot.attachHost(this);

        shell = new LinearLayout(ctx);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setClipToPadding(false);
        chromeBar = new BookmarksPageHelper.ChromeBar(ctx, theme, new BookmarksPageHelper.ChromeActions() {
            @Override public void onToggleSelectMode() { toggleSelectMode(); }
            @Override public void onToggleSelectAll() { toggleSelectAll(); }
            @Override public void onExportSelected() { exportSelected(); }
            @Override public void onDeleteSelected() { confirmBatchDelete(); }
            @Override public void onSaveExported() {
                if (host != null && exportedResult != null && !exportedResult.file().isEmpty()) {
                    host.saveAsFromGateway(exportedResult.file(), BookmarksPageHelper.baseNameOf(exportedResult.file()), "text/markdown");
                }
            }
            @Override public void onShareExported() {
                if (host != null && exportedResult != null && !exportedResult.file().isEmpty()) host.shareGatewayFile(exportedResult.file(), "text/markdown");
            }
            @Override public void onOpenExportedDir() {
                String dir = exportedResult == null ? "" : BookmarksPageHelper.parentDirOf(exportedResult.file());
                if (host != null && !dir.isEmpty()) host.openFiles(dir);
            }
            @Override public void onDismissExported() { mode = BookmarksPageHelper.Mode.LIST; exportedResult = null; renderAll(); }
        });
        shell.addView(chromeBar.root, new LinearLayout.LayoutParams(MP, WC));

        rv = new RecyclerView(ctx);
        rv.setLayoutManager(new LinearLayoutManager(ctx));
        rv.setClipToPadding(false); rv.setOverScrollMode(OVER_SCROLL_NEVER);
        if (rv.getItemAnimator() instanceof SimpleItemAnimator sia) sia.setSupportsChangeAnimations(false);
        adapter = new BmAdapter(theme, this::onBookmarkTap, this::onBookmarkLongPress, this::onGroupTap, this::onBookmarkDelete, this::loadBookmarks);
        rv.setAdapter(adapter);
        shell.addView(rv, new LinearLayout.LayoutParams(MP, 0, 1f));
        addView(shell, new LayoutParams(MP, MP));
        applyTheme(theme);
    }

    @Override public String pageId() { return "bookmarks"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true; updateHeader();
        if (!loaded) renderAll();
        loadBookmarks();
    }
    @Override public void onLeave() {
        visible = false; loadGen.incrementAndGet(); dialogSlot.dismiss();
        if (!exportGate.cancel()) return;
        if (mode == BookmarksPageHelper.Mode.SELECT) { mode = BookmarksPageHelper.Mode.LIST; selectedIds.clear(); renderAll(); }
        else renderChrome();
    }
    @Override public void onResume() { if (visible && !destroyed) loadBookmarks(); }
    @Override public boolean onBackPressed() {
        if (dialogSlot.onBackPressed()) return true;
        if (mode == BookmarksPageHelper.Mode.EXPORTED) { mode = BookmarksPageHelper.Mode.LIST; exportedResult = null; renderAll(); return true; }
        if (mode == BookmarksPageHelper.Mode.SELECT) {
            if (batchDeleting) return true;
            exportGate.invalidateAll(); mode = BookmarksPageHelper.Mode.LIST; selectedIds.clear(); renderAll(); return true;
        }
        return false;
    }
    @Override public void onStreamEvent(NativeStreamEvent event) {
        if (!visible || destroyed || event == null) return;
        if (event instanceof NativeStreamEvent.BookmarksChanged
            || event instanceof NativeStreamEvent.SessionsChanged
            || event instanceof NativeStreamEvent.SessionMeta
            || event instanceof NativeStreamEvent.SessionGone) loadBookmarks();
    }
    @Override public void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        theme = nextTheme;
        setBackgroundColor(SkinPageMetrics.pageBgColor(nextTheme.tokens, nextTheme.dark));
        syncPadding(); adapter.updateTheme(nextTheme); renderChrome();
    }
    @Override public void setInsets(int left, int top, int right, int bottom) {
        int l = Math.max(0, left), t = Math.max(0, top), r = Math.max(0, right), b = Math.max(0, bottom);
        if (insetL == l && insetT == t && insetR == r && insetB == b) return;
        insetL = l; insetT = t; insetR = r; insetB = b; syncPadding();
    }
    @Override public void onLanguageChanged() {
        if (destroyed) return;
        if (visible) updateHeader();
        renderAll();
        adapter.refreshLocalizedLabels();
    }
    @Override public void destroy() {
        destroyed = true; visible = false; loadGen.incrementAndGet(); exportGate.invalidateAll();
        dialogSlot.destroy(); mainHandler.removeCallbacksAndMessages(null); io.shutdownNow();
    }
    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != lastWidthPx) { lastWidthPx = w; syncPadding(); }
    }

    private void syncPadding() {
        if (theme == null) return;
        int avail = Math.max(0, lastWidthPx - insetL - insetR), maxW = theme.dp(SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        int side = avail > maxW ? Math.max(theme.dp(16), (avail - maxW) / 2) : theme.dp(16);
        shell.setPadding(insetL + side, insetT + theme.dp(SkinPageMetrics.G3_DP), insetR + side, 0);
        rv.setPadding(0, 0, 0, insetB + theme.dp(SkinPageMetrics.G5_DP));
    }

    private void updateHeader() {
        if (visible && !destroyed && host != null) {
            host.setPageHeader("bookmarks", UiCopy.navBookmarks(), loaded ? NativeTheme.f("{0} 个", items.size()) : "");
        }
    }

    private void loadBookmarks() {
        if (destroyed) return;
        final int gen = loadGen.incrementAndGet();
        final Context appCtx = getContext().getApplicationContext();
        try {
            io.execute(() -> {
                NativePagesClient.BookmarksPageResult res = NativePagesClient.fetchBookmarksPage(appCtx);
                mainHandler.post(() -> {
                    if (destroyed || gen != loadGen.get()) return;
                    if (!res.ok()) {
                        String err = res.error() == null || res.error().isEmpty() ? "?" : res.error();
                        if (loaded) { if (host != null) host.toast(err); }
                        else { loadError = err; renderAll(); }
                        return;
                    }
                    List<DrawerModels.BookmarkItem> sorted = new ArrayList<>(res.items());
                    sorted.sort(Comparator.comparingLong(DrawerModels.BookmarkItem::at).reversed());
                    items = List.copyOf(sorted);
                    unreadable = res.unreadable(); loaded = true; loadError = "";
                    pruneSelectionInPlace();
                    updateHeader(); renderAll();
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ }
    }

    private boolean isExporting() { return exportGate.isExporting(); }

    public static Set<String> pruneSelection(Set<String> selectedIds, List<DrawerModels.BookmarkItem> items) {
        return BookmarksPageHelper.pruneSelection(selectedIds, items);
    }

    private void pruneSelectionInPlace() {
        Set<String> kept = BookmarksPageHelper.pruneSelection(selectedIds, items);
        if (!batchDeleting && !deletingIds.isEmpty()) kept.removeAll(deletingIds);
        if (kept.size() != selectedIds.size()) { selectedIds.clear(); selectedIds.addAll(kept); dialogSlot.dismiss(); }
        if (mode == BookmarksPageHelper.Mode.SELECT && items.isEmpty()) { mode = BookmarksPageHelper.Mode.LIST; selectedIds.clear(); }
    }

    private void toggleSelectMode() {
        if (batchDeleting || isExporting()) return;
        if (mode == BookmarksPageHelper.Mode.SELECT) { mode = BookmarksPageHelper.Mode.LIST; selectedIds.clear(); }
        else if (loaded && !items.isEmpty()) { mode = BookmarksPageHelper.Mode.SELECT; exportedResult = null; selectedIds.clear(); }
        renderAll();
    }

    private void toggleSelectAll() {
        if (batchDeleting || isExporting()) return;
        List<String> all = BookmarksPageHelper.allIds(items, deletingIds);
        if (!all.isEmpty() && selectedIds.containsAll(all)) selectedIds.clear();
        else { selectedIds.clear(); selectedIds.addAll(all); }
        renderAll();
    }

    private void onGroupTap(String sid) {
        if (mode != BookmarksPageHelper.Mode.SELECT || batchDeleting || isExporting()) return;
        if (BookmarksPageHelper.toggleGroupSelection(selectedIds, items, deletingIds, sid)) renderAll();
    }

    private void onBookmarkTap(DrawerModels.BookmarkItem item) {
        if (item == null) return;
        if (mode == BookmarksPageHelper.Mode.SELECT) {
            if (batchDeleting || isExporting() || item.id().isEmpty() || deletingIds.contains(item.id())) return;
            if (!selectedIds.remove(item.id())) selectedIds.add(item.id());
            renderAll();
            return;
        }
        if (host != null) host.openBookmark(item);
    }

    private void onBookmarkLongPress(DrawerModels.BookmarkItem item) {
        if (item == null || item.id().isEmpty() || !loaded || batchDeleting || isExporting() || deletingIds.contains(item.id())) return;
        if (mode != BookmarksPageHelper.Mode.SELECT) {
            mode = BookmarksPageHelper.Mode.SELECT; exportedResult = null; selectedIds.clear();
        }
        selectedIds.add(item.id());
        renderAll();
    }

    private void confirmBatchDelete() {
        List<String> targets = new ArrayList<>(selectedIds);
        if (targets.isEmpty() || batchDeleting || isExporting()) return;
        dialogSlot.confirm(
            getContext(), theme, NativeTheme.t("删除书签"),
            NativeTheme.f("确定删除所选的 {0} 个书签？", targets.size()),
            UiCopy.delete(), true, () -> executeBatchDelete(targets), null);
    }

    private void executeBatchDelete(List<String> rawTargets) {
        if (destroyed || batchDeleting || rawTargets.isEmpty()) return;
        List<String> targets = BookmarksPageHelper.filterLiveIds(rawTargets, items, deletingIds);
        if (targets.isEmpty()) { pruneSelectionInPlace(); renderAll(); return; }
        batchDeleting = true; deletingIds.addAll(targets); renderAll();
        final Context appCtx = getContext().getApplicationContext();
        try {
            io.execute(() -> {
                NativeDrawerClient.OpResult res = NativeDrawerClient.deleteBookmarks(appCtx, targets);
                mainHandler.post(() -> {
                    batchDeleting = false; deletingIds.removeAll(targets);
                    if (destroyed) return;
                    if (!res.ok()) { renderAll(); if (host != null) host.toast(UiCopy.deleteFailed(res.error())); return; }
                    Set<String> gone = new HashSet<>(targets);
                    items = BookmarksPageHelper.withoutIds(items, gone);
                    mode = BookmarksPageHelper.Mode.LIST; selectedIds.clear();
                    renderAll();
                    if (host != null) { host.toast(NativeTheme.f("已删除 {0} 个书签", targets.size())); host.onDataMutated("/api/bookmarks/del"); }
                    if (visible) { updateHeader(); loadBookmarks(); }
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ batchDeleting = false; deletingIds.removeAll(targets); }
    }

    private void exportSelected() {
        List<String> targets = new ArrayList<>(selectedIds);
        if (targets.isEmpty() || isExporting() || batchDeleting) return;
        final int gen = exportGate.begin();
        renderChrome();
        if (host != null) host.toast(NativeTheme.t("正在导出…"));
        final Context appCtx = getContext().getApplicationContext();
        try {
            io.execute(() -> {
                NativeDrawerClient.ExportResult r = NativePagesClient.exportBookmarks(appCtx, targets);
                mainHandler.post(() -> {
                    if (!exportGate.complete(gen, destroyed)) return;
                    if (!r.ok()) {
                        if (host != null) host.toast(NativeTheme.f("导出失败：{0}", r.error()));
                        renderChrome();
                    } else {
                        exportedResult = r; mode = BookmarksPageHelper.Mode.EXPORTED; selectedIds.clear(); renderAll();
                    }
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ exportGate.complete(gen, true); }
    }

    /** 纯 JVM 可测：校验单删回调在当前页面状态是否合法，拦截多选切换/批删/导出期间旧 ViewHolder 迟到点击。 */
    public static boolean canAcceptSingleDelete(boolean destroyed, boolean selectMode, boolean batchDeleting, boolean exporting, String itemId, List<DrawerModels.BookmarkItem> currentItems, Set<String> deletingIds) {
        return BookmarksPageHelper.canAcceptSingleDelete(destroyed, selectMode, batchDeleting, exporting, itemId, currentItems, deletingIds);
    }

    private void onBookmarkDelete(DrawerModels.BookmarkItem item) {
        String id = item == null ? "" : item.id();
        if (!canAcceptSingleDelete(destroyed, mode == BookmarksPageHelper.Mode.SELECT, batchDeleting, isExporting(), id, items, deletingIds)) return;
        if (!deletingIds.add(id)) return;
        selectedIds.remove(id); renderAll();
        final Context appCtx = getContext().getApplicationContext();
        try {
            io.execute(() -> {
                NativeDrawerClient.OpResult res = NativeDrawerClient.deleteBookmarks(appCtx, List.of(id));
                mainHandler.post(() -> {
                    deletingIds.remove(id);
                    if (destroyed) return;
                    if (!res.ok()) { renderAll(); if (host != null) host.toast(UiCopy.deleteFailed(res.error())); return; }
                    items = BookmarksPageHelper.withoutIds(items, Set.of(id));
                    pruneSelectionInPlace(); renderAll();
                    if (host != null) host.onDataMutated("/api/bookmarks/del");
                    if (visible) { updateHeader(); loadBookmarks(); }
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ deletingIds.remove(id); }
    }

    private void renderAll() {
        List<SessionSummary> cachedList = host != null ? host.cachedSessions() : null;
        adapter.submitList(buildRows(loaded, unreadable, loadError, items, cachedList, deletingIds, mode == BookmarksPageHelper.Mode.SELECT, selectedIds));
        renderChrome();
    }

    private void renderChrome() {
        List<String> all = BookmarksPageHelper.allIds(items, deletingIds);
        boolean allSel = !all.isEmpty() && selectedIds.containsAll(all);
        chromeBar.render(theme, mode, loaded, items.size(), selectedIds.size(), allSel, isExporting(), batchDeleting, exportedResult);
    }

    public static List<BmRow> buildRows(boolean loaded, boolean unreadable, String loadError, List<DrawerModels.BookmarkItem> items, List<SessionSummary> cachedList, Set<String> deletingIds) {
        return buildRows(loaded, unreadable, loadError, items, cachedList, deletingIds, false, Set.of());
    }
    public static List<BmRow> buildRows(boolean loaded, boolean unreadable, String loadError, List<DrawerModels.BookmarkItem> items, List<SessionSummary> cachedList, Set<String> deletingIds, boolean selectMode, Set<String> selectedIds) {
        return BookmarksPageHelper.buildRows(loaded, unreadable, loadError, items, cachedList, deletingIds, selectMode, selectedIds);
    }

    public static DiffUtil.ItemCallback<BmRow> rowDiffCallback() { return BmAdapter.DIFF; }
    public static List<BmRow> normalizeSubmittedRows(List<BmRow> rows) {
        return rows == null || rows.isEmpty() ? null : List.copyOf(rows);
    }

    private static final class BmAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private static final int VT_BANNER = 0, VT_EMPTY = 1, VT_GROUP = 2, VT_ITEM = 3;
        private static final DiffUtil.ItemCallback<BmRow> DIFF = new DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull BmRow a, @NonNull BmRow b) { return a.stableId().equals(b.stableId()); }
            @Override public boolean areContentsTheSame(@NonNull BmRow a, @NonNull BmRow b) { return a.equals(b); }
        };

        private NativeTheme theme;
        private final BookmarksRowHolders.ItemAction onOpen, onLongPress, onDelete;
        private final BookmarksRowHolders.GroupAction onGroupTap;
        private final Runnable onRetry;
        private final AsyncListDiffer<BmRow> differ = new AsyncListDiffer<>(this, DIFF);

        BmAdapter(
            NativeTheme theme,
            BookmarksRowHolders.ItemAction onOpen,
            BookmarksRowHolders.ItemAction onLongPress,
            BookmarksRowHolders.GroupAction onGroupTap,
            BookmarksRowHolders.ItemAction onDelete,
            Runnable onRetry
        ) {
            this.theme = theme; this.onOpen = onOpen; this.onLongPress = onLongPress;
            this.onGroupTap = onGroupTap; this.onDelete = onDelete; this.onRetry = onRetry;
        }

        void submitList(List<BmRow> rows) { differ.submitList(normalizeSubmittedRows(rows)); }
        void updateTheme(NativeTheme next) { if (next != null && next != theme) { theme = next; refreshLocalizedLabels(); } }
        void refreshLocalizedLabels() { int n = differ.getCurrentList().size(); if (n > 0) notifyItemRangeChanged(0, n, PAYLOAD_THEME); }
        @Override public int getItemCount() { return differ.getCurrentList().size(); }
        @Override public int getItemViewType(int position) {
            BmRow row = differ.getCurrentList().get(position);
            return row instanceof BannerRow ? VT_BANNER : (row instanceof EmptyRow ? VT_EMPTY : (row instanceof GroupRow ? VT_GROUP : VT_ITEM));
        }
        @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            Context c = parent.getContext();
            return switch (vt) {
                case VT_BANNER -> new BookmarksRowHolders.BannerVH(c, theme);
                case VT_EMPTY -> new BookmarksRowHolders.EmptyVH(c, theme);
                case VT_GROUP -> new BookmarksRowHolders.GroupVH(c, theme);
                default -> new BookmarksRowHolders.ItemVH(c, theme);
            };
        }
        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            BmRow row = differ.getCurrentList().get(position);
            if (row instanceof BannerRow br && holder instanceof BookmarksRowHolders.BannerVH h) h.bind(br, theme);
            else if (row instanceof EmptyRow er && holder instanceof BookmarksRowHolders.EmptyVH h) h.bind(er, theme, onRetry);
            else if (row instanceof GroupRow gr && holder instanceof BookmarksRowHolders.GroupVH h) h.bind(gr, theme, onGroupTap);
            else if (row instanceof ItemRow ir && holder instanceof BookmarksRowHolders.ItemVH h) h.bind(ir, theme, onOpen, onLongPress, onDelete);
        }
        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, @NonNull List<Object> payloads) {
            onBindViewHolder(holder, position);
        }
    }

    public static String formatExportSummary(NativeDrawerClient.ExportResult exported) { return BookmarksPageHelper.formatExportSummary(exported); }
}
