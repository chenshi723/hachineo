package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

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
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原生「书签」管理整页（对齐 gateway/web/app/18d-bookmarks.js 与 4 皮肤令牌）。
 * RecyclerView + AsyncListDiffer 零 notifyDataSetChanged / 零 setTextIsSelectable。
 */
public final class BookmarksPageView extends FrameLayout implements CenterPageView {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String PAYLOAD_THEME = "theme";

    public sealed interface BmRow permits BannerRow, EmptyRow, GroupRow, ItemRow { String stableId(); }
    public record BannerRow(String msg) implements BmRow { @Override public String stableId() { return "banner"; } }
    public record EmptyRow(boolean error, String msg) implements BmRow { @Override public String stableId() { return "empty"; } }
    public record GroupRow(String sid, String title, int count, boolean stale, boolean first) implements BmRow {
        @Override public String stableId() { return "grp:" + sid; }
    }
    public record ItemRow(DrawerModels.BookmarkItem item, boolean deleting, boolean lastInGroup) implements BmRow {
        @Override public String stableId() { return "bm:" + item.id(); }
    }

    private final CenterPageHost host;
    private final RecyclerView rv;
    private final BmAdapter adapter;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread th = new Thread(r, "hachineo-bookmarks-page"); th.setDaemon(true); return th;
    });
    private final AtomicInteger loadGen = new AtomicInteger(0);
    private final Set<String> deletingIds = new HashSet<>();

    private NativeTheme theme;
    private List<DrawerModels.BookmarkItem> items = List.of();
    private boolean loaded, unreadable, visible;
    private volatile boolean destroyed;
    private String loadError = "";
    private int insetL, insetT, insetR, insetB, lastWidthPx;

    public BookmarksPageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        this.theme = theme; this.host = host;
        rv = new RecyclerView(ctx);
        rv.setLayoutManager(new LinearLayoutManager(ctx));
        rv.setClipToPadding(false); rv.setOverScrollMode(OVER_SCROLL_NEVER);
        if (rv.getItemAnimator() instanceof SimpleItemAnimator sia) sia.setSupportsChangeAnimations(false);
        adapter = new BmAdapter(theme, this::onBookmarkTap, this::onBookmarkDelete, this::loadBookmarks);
        rv.setAdapter(adapter);
        addView(rv, new LayoutParams(MP, MP));
        applyTheme(theme);
    }

    @Override public String pageId() { return "bookmarks"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true; updateHeader();
        if (!loaded) rebuildRows();
        loadBookmarks();
    }
    @Override public void onLeave() { visible = false; loadGen.incrementAndGet(); }
    @Override public void onResume() { if (visible && !destroyed) loadBookmarks(); }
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
        syncRecyclerPadding(); adapter.updateTheme(nextTheme);
    }
    @Override public void setInsets(int left, int top, int right, int bottom) {
        int l = Math.max(0, left), t = Math.max(0, top), r = Math.max(0, right), b = Math.max(0, bottom);
        if (insetL == l && insetT == t && insetR == r && insetB == b) return;
        insetL = l; insetT = t; insetR = r; insetB = b; syncRecyclerPadding();
    }
    @Override public void onLanguageChanged() {
        if (destroyed) return;
        if (visible) updateHeader();
        rebuildRows();
        adapter.refreshLocalizedLabels();
    }
    @Override public void destroy() {
        destroyed = true; visible = false; loadGen.incrementAndGet();
        mainHandler.removeCallbacksAndMessages(null); io.shutdownNow();
    }
    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != lastWidthPx) { lastWidthPx = w; syncRecyclerPadding(); }
    }

    private void syncRecyclerPadding() {
        if (theme == null) return;
        int avail = Math.max(0, lastWidthPx - insetL - insetR), maxW = theme.dp(SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        int side = avail > maxW ? Math.max(theme.dp(16), (avail - maxW) / 2) : theme.dp(16);
        rv.setPadding(insetL + side, insetT + theme.dp(SkinPageMetrics.G3_DP),
            insetR + side, insetB + theme.dp(SkinPageMetrics.G5_DP));
    }

    private void updateHeader() {
        if (visible && !destroyed && host != null) {
            host.setPageHeader("bookmarks", NativeTheme.t("书签"), loaded ? NativeTheme.f("{0} 个", items.size()) : "");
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
                        else { loadError = err; rebuildRows(); }
                        return;
                    }
                    List<DrawerModels.BookmarkItem> sorted = new ArrayList<>(res.items());
                    sorted.sort(Comparator.comparingLong(DrawerModels.BookmarkItem::at).reversed());
                    items = List.copyOf(sorted);
                    unreadable = res.unreadable(); loaded = true; loadError = "";
                    updateHeader(); rebuildRows();
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ }
    }

    private void onBookmarkTap(DrawerModels.BookmarkItem item) { if (host != null && item != null) host.openBookmark(item); }

    private void onBookmarkDelete(DrawerModels.BookmarkItem item) {
        if (destroyed || item == null || item.id().isEmpty() || !deletingIds.add(item.id())) return;
        rebuildRows();
        final String id = item.id();
        final Context appCtx = getContext().getApplicationContext();
        try {
            io.execute(() -> {
                NativeDrawerClient.OpResult res = NativeDrawerClient.deleteBookmarks(appCtx, List.of(id));
                mainHandler.post(() -> {
                    deletingIds.remove(id);
                    if (destroyed) return;
                    if (!res.ok()) {
                        rebuildRows();
                        if (host != null) host.toast(NativeTheme.f("删除失败：{0}", res.error()));
                        return;
                    }
                    List<DrawerModels.BookmarkItem> next = new ArrayList<>(items.size());
                    for (DrawerModels.BookmarkItem b : items) if (!id.equals(b.id())) next.add(b);
                    items = List.copyOf(next);
                    rebuildRows();
                    if (host != null) host.onDataMutated("/api/bookmarks/del");
                    if (visible) { updateHeader(); loadBookmarks(); }
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ deletingIds.remove(id); }
    }

    private void rebuildRows() {
        List<SessionSummary> cachedList = host != null ? host.cachedSessions() : null;
        adapter.submitList(buildRows(loaded, unreadable, loadError, items, cachedList, deletingIds));
    }

    public static List<BmRow> buildRows(
        boolean loaded, boolean unreadable, String loadError,
        List<DrawerModels.BookmarkItem> items, List<SessionSummary> cachedList, Set<String> deletingIds
    ) {
        List<BmRow> rows = new ArrayList<>();
        if (unreadable) rows.add(new BannerRow(NativeTheme.t("部分会话目录暂时无法读取，相关书签已保留。")));
        if (!loaded) {
            rows.add(loadError != null && !loadError.isEmpty() ? new EmptyRow(true, NativeTheme.f("书签读取失败：{0}", loadError))
                : new EmptyRow(false, NativeTheme.t("读取中…")));
            return rows;
        }
        if (items == null || items.isEmpty()) {
            rows.add(new EmptyRow(false, NativeTheme.t("暂无书签。点击消息下方的书签图标即可添加。")));
            return rows;
        }
        Map<String, String> cachedTitles = new HashMap<>();
        if (cachedList != null) {
            for (SessionSummary s : cachedList) {
                if (s != null && !s.id().isEmpty() && !s.title().isEmpty() && !"(无标题)".equals(s.title())) cachedTitles.put(s.id(), s.title());
            }
        }
        Map<String, List<DrawerModels.BookmarkItem>> groups = new LinkedHashMap<>();
        for (DrawerModels.BookmarkItem b : items) groups.computeIfAbsent(b.sid(), k -> new ArrayList<>()).add(b);
        boolean firstGroup = true;
        for (Map.Entry<String, List<DrawerModels.BookmarkItem>> e : groups.entrySet()) {
            String sid = e.getKey(), cached = cachedTitles.get(sid);
            List<DrawerModels.BookmarkItem> list = e.getValue();
            String fb = list.isEmpty() ? "" : list.get(0).title();
            boolean missingTitle = (cached == null || cached.isEmpty()) && (fb == null || fb.isEmpty());
            String title = cached != null && !cached.isEmpty() ? cached
                : (fb != null && !fb.isEmpty() ? fb : NativeTheme.t("（无标题）"));
            rows.add(new GroupRow(sid, title, list.size(), unreadable && missingTitle, firstGroup));
            firstGroup = false;
            for (int i = 0; i < list.size(); i++) {
                DrawerModels.BookmarkItem b = list.get(i);
                boolean del = deletingIds != null && deletingIds.contains(b.id());
                rows.add(new ItemRow(b, del, i == list.size() - 1));
            }
        }
        return rows;
    }

    public static DiffUtil.ItemCallback<BmRow> rowDiffCallback() { return BmAdapter.DIFF; }
    public static List<BmRow> normalizeSubmittedRows(List<BmRow> rows) {
        return rows == null || rows.isEmpty() ? null : List.copyOf(rows);
    }

    private static String formatRelTime(long ms) {
        if (ms <= 0L) return "";
        long d = Math.max(0L, System.currentTimeMillis() - ms);
        if (d < 60_000L) return NativeTheme.t("刚刚");
        if (d < 3_600_000L) return NativeTheme.f("{0} 分钟前", d / 60_000L);
        if (d < 86_400_000L) return NativeTheme.f("{0} 小时前", d / 3_600_000L);
        if (d < 2_592_000_000L) return NativeTheme.f("{0} 天前", d / 86_400_000L);
        return DateFormat.getDateInstance(DateFormat.SHORT, Locale.getDefault()).format(new Date(ms));
    }

    private static final class BmAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private static final int VT_BANNER = 0, VT_EMPTY = 1, VT_GROUP = 2, VT_ITEM = 3;
        private static final DiffUtil.ItemCallback<BmRow> DIFF = new DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull BmRow a, @NonNull BmRow b) { return a.stableId().equals(b.stableId()); }
            @Override public boolean areContentsTheSame(@NonNull BmRow a, @NonNull BmRow b) { return a.equals(b); }
        };
        interface ItemAction { void run(DrawerModels.BookmarkItem item); }

        private NativeTheme theme;
        private final ItemAction onOpen, onDelete;
        private final Runnable onRetry;
        private final AsyncListDiffer<BmRow> differ = new AsyncListDiffer<>(this, DIFF);

        BmAdapter(NativeTheme theme, ItemAction onOpen, ItemAction onDelete, Runnable onRetry) {
            this.theme = theme; this.onOpen = onOpen; this.onDelete = onDelete; this.onRetry = onRetry;
        }

        void submitList(List<BmRow> rows) { differ.submitList(normalizeSubmittedRows(rows)); }
        void updateTheme(NativeTheme next) {
            if (next == null || next == theme) return;
            theme = next; refreshLocalizedLabels();
        }
        void refreshLocalizedLabels() {
            int n = differ.getCurrentList().size();
            if (n > 0) notifyItemRangeChanged(0, n, PAYLOAD_THEME);
        }
        @Override public int getItemCount() { return differ.getCurrentList().size(); }
        @Override public int getItemViewType(int position) {
            BmRow row = differ.getCurrentList().get(position);
            return row instanceof BannerRow ? VT_BANNER : (row instanceof EmptyRow ? VT_EMPTY : (row instanceof GroupRow ? VT_GROUP : VT_ITEM));
        }
        @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            Context c = parent.getContext();
            return switch (vt) {
                case VT_BANNER -> new BannerVH(c, theme);
                case VT_EMPTY -> new EmptyVH(c, theme);
                case VT_GROUP -> new GroupVH(c, theme);
                default -> new ItemVH(c, theme);
            };
        }
        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            BmRow row = differ.getCurrentList().get(position);
            if (row instanceof BannerRow br && holder instanceof BannerVH h) h.bind(br, theme);
            else if (row instanceof EmptyRow er && holder instanceof EmptyVH h) h.bind(er, theme, onRetry);
            else if (row instanceof GroupRow gr && holder instanceof GroupVH h) h.bind(gr, theme);
            else if (row instanceof ItemRow ir && holder instanceof ItemVH h) h.bind(ir, theme, onOpen, onDelete);
        }
        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, @NonNull List<Object> payloads) {
            onBindViewHolder(holder, position);
        }

        private static final class BannerVH extends RecyclerView.ViewHolder {
            final PageShellKit.BannerView banner;
            BannerVH(Context c, NativeTheme t) {
                super(new PageShellKit.BannerView(c, t, "warn", ""));
                banner = (PageShellKit.BannerView) itemView;
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(MP, WC);
                lp.bottomMargin = t.dp(SkinPageMetrics.G3_DP); banner.setLayoutParams(lp);
            }
            void bind(BannerRow row, NativeTheme t) { banner.applyTheme(t); banner.setBanner("warn", row.msg()); }
        }

        private static final class EmptyVH extends RecyclerView.ViewHolder {
            final FrameLayout card;
            final PageShellKit.EmptyState empty;
            final GradientDrawable gd = new GradientDrawable();
            EmptyVH(Context c, NativeTheme t) {
                super(new FrameLayout(c));
                card = (FrameLayout) itemView; card.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
                empty = new PageShellKit.EmptyState(c, t, "ic_bookmark", "", "");
                card.addView(empty, new FrameLayout.LayoutParams(MP, WC));
            }
            void bind(EmptyRow row, NativeTheme t, Runnable onRetry) {
                PageShellKit.applyCardChrome(card, t, gd, 12, 8); empty.applyTheme(t);
                empty.setContent(row.error() ? "ic_warn" : "ic_bookmark", row.msg(), "");
                empty.setAction(row.error() ? NativeTheme.t("重试") : null, row.error() ? onRetry : null);
            }
        }

        private static final class GroupVH extends RecyclerView.ViewHolder {
            final LinearLayout row; final ImageView warnIv; final TextView titleTv, countTv;
            final GradientDrawable countBg = new GradientDrawable();
            GroupVH(Context c, NativeTheme t) {
                super(new LinearLayout(c));
                row = (LinearLayout) itemView;
                row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBaselineAligned(false); row.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
                warnIv = new ImageView(c); warnIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                row.addView(warnIv, llp(t.dp(15), t.dp(15), 0, 0, t.dp(6), 0));
                titleTv = makeTv(c, t, 13f, true, t.tokens.fg3Decor, 1);
                row.addView(titleTv, new LinearLayout.LayoutParams(0, WC, 1f));
                countTv = makeTv(c, t, 11.5f, false, t.tokens.fg3Decor, 1);
                countTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS); countTv.setBackground(countBg);
                row.addView(countTv, llp(WC, WC, t.dp(8), 0, 0, 0));
            }
            void bind(GroupRow g, NativeTheme t) {
                RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) row.getLayoutParams();
                lp.topMargin = t.dp(g.first() ? 2 : SkinPageMetrics.G3_DP); lp.bottomMargin = t.dp(SkinPageMetrics.G2_DP);
                row.setLayoutParams(lp);
                warnIv.setVisibility(g.stale() ? View.VISIBLE : View.GONE);
                if (g.stale()) ThemeIcons.applyTo(warnIv, "ic_warn", t.warnColor);
                styleTv(titleTv, t, 13f, true, g.stale() ? t.warnColor : t.tokens.fg3Decor); titleTv.setText(g.title());
                countTv.setText(String.valueOf(g.count())); countTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
                countTv.setTypeface(t.monoTypeface); countTv.setTextColor(t.tokens.fg3Decor);
                countTv.setPadding(t.dp(7), t.dp(2), t.dp(7), t.dp(2));
                countBg.setColor(t.tokens.bg3); countBg.setCornerRadius(t.dpF(999f));
            }
        }

        private static final class ItemVH extends RecyclerView.ViewHolder {
            final LinearLayout card; final TextView excerptTv, timeTv; final PageShellKit.StatusPill rolePill; final ImageView delBtn;
            final GradientDrawable gd = new GradientDrawable();
            ItemVH(Context c, NativeTheme t) {
                super(new LinearLayout(c));
                card = (LinearLayout) itemView;
                card.setOrientation(LinearLayout.HORIZONTAL); card.setGravity(Gravity.CENTER_VERTICAL);
                card.setBaselineAligned(false); card.setClickable(true); card.setFocusable(true);
                card.setStateListAnimator(null); card.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
                LinearLayout body = new LinearLayout(c); body.setOrientation(LinearLayout.VERTICAL);
                excerptTv = makeTv(c, t, 14.5f, false, t.fg, 2); body.addView(excerptTv, new LinearLayout.LayoutParams(MP, WC));
                LinearLayout meta = new LinearLayout(c);
                meta.setOrientation(LinearLayout.HORIZONTAL); meta.setGravity(Gravity.CENTER_VERTICAL); meta.setBaselineAligned(false);
                rolePill = new PageShellKit.StatusPill(c, t, "neutral", "", false); meta.addView(rolePill, new LinearLayout.LayoutParams(WC, WC));
                timeTv = makeTv(c, t, 12f, false, t.tokens.fg3Decor, 1); meta.addView(timeTv, llp(WC, WC, t.dp(8), 0, 0, 0));
                body.addView(meta, llp(MP, WC, 0, t.dp(6), 0, 0));
                card.addView(body, new LinearLayout.LayoutParams(0, WC, 1f));
                delBtn = new ImageView(c); delBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                delBtn.setClickable(true); delBtn.setFocusable(true); delBtn.setStateListAnimator(null);
                int pad = t.dp(9); delBtn.setPadding(pad, pad, pad, pad);
                card.addView(delBtn, llp(t.dp(36), t.dp(36), t.dp(6), 0, 0, 0));
            }
            void bind(ItemRow r, NativeTheme t, ItemAction onOpen, ItemAction onDelete) {
                DrawerModels.BookmarkItem b = r.item();
                PageShellKit.applyCardChrome(card, t, gd, SkinPageMetrics.G3_DP, 10);
                RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) card.getLayoutParams();
                lp.bottomMargin = t.dp(r.lastInGroup() ? SkinPageMetrics.G2_DP : 6); card.setLayoutParams(lp);
                card.setAlpha(r.deleting() ? 0.45f : 1f);
                excerptTv.setText(b.excerpt().isEmpty() ? "…" : b.excerpt()); styleTv(excerptTv, t, 14.5f, false, t.fg);
                boolean isUser = "user".equals(b.role());
                rolePill.applyTheme(t); rolePill.setStatus(isUser ? "acc" : "neutral", NativeTheme.t(isUser ? "提问" : "回复"));
                String rel = formatRelTime(b.at()); timeTv.setText(rel.isEmpty() ? "" : ("· " + rel));
                styleTv(timeTv, t, 12f, false, t.tokens.fg3Decor);
                delBtn.setContentDescription(NativeTheme.t("删除")); delBtn.setEnabled(!r.deleting());
                ThemeIcons.applyTo(delBtn, "ic_close", t.tokens.fg3Decor);
                card.setOnClickListener(v -> { if (!r.deleting()) onOpen.run(b); });
                delBtn.setOnClickListener(v -> { if (!r.deleting()) onDelete.run(b); });
            }
        }

        private static TextView makeTv(Context c, NativeTheme t, float sp, boolean bold, int col, int maxLines) {
            TextView tv = new TextView(c); tv.setIncludeFontPadding(false); styleTv(tv, t, sp, bold, col);
            if (maxLines > 0) { tv.setMaxLines(maxLines); tv.setEllipsize(TextUtils.TruncateAt.END); }
            return tv;
        }
        private static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp)); tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface); tv.setTextColor(col);
        }
        private static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
            lp.setMarginStart(ms); lp.topMargin = mt; lp.setMarginEnd(me); lp.bottomMargin = mb; return lp;
        }
    }
}
