package ha.chi.neo.ui.pages;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ChangelogModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.NativeMarkdownListHelper;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原生「更新日志」中栏整页（CenterPageView，对齐 15-pages.js）：
 * 响应式版本目录（窄屏吸顶横条 / 宽屏 ≥760dp 左侧版本轨）、AsyncListDiffer 零主线程 Diff、
 * 后台线程预解析 MdBlock 不可变缓存、当前版本与预览版 StatusPill 徽章。
 */
public final class ChangelogPageView extends FrameLayout implements CenterPageView {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final Object PAYLOAD_THEME = new Object();
    private static final DiffUtil.ItemCallback<ChangelogModels.ReleaseEntry> DIFF = new DiffUtil.ItemCallback<>() {
        @Override public boolean areItemsTheSame(@NonNull ChangelogModels.ReleaseEntry a, @NonNull ChangelogModels.ReleaseEntry b) { return a.stableKey().equals(b.stableKey()); }
        @Override public boolean areContentsTheSame(@NonNull ChangelogModels.ReleaseEntry a, @NonNull ChangelogModels.ReleaseEntry b) { return a.equals(b); }
    };

    private record WideTocRow(String key, View row, View bar, TextView label) {}

    private final CenterPageHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> { Thread th = new Thread(r, "hachineo-changelog-io"); th.setDaemon(true); return th; });
    private final AtomicInteger loadGen = new AtomicInteger();

    private final LinearLayout topBar, bodyRow, wideTocCol, statusBox;
    private final FormControlsKit.SearchBox searchBox;
    private final TextView countView;
    private final PageShellKit.SubnavStrip narrowToc;
    private final View topDivider;
    private final ScrollView wideTocScroll;
    private final RecyclerView recyclerView;
    private final LinearLayoutManager layoutManager;
    private final ReleaseAdapter adapter;
    private final PageShellKit.EmptyState emptyState;
    private final List<WideTocRow> wideTocRows = new ArrayList<>();

    private NativeTheme theme;
    private List<ChangelogModels.ReleaseEntry> allEntries = List.of(), filteredEntries = List.of();
    private Map<String, List<NativeMarkdownListHelper.MdBlock>> mdBlocks = Map.of();
    private String loadedDocLang = "", loadedUiLang = "", appVersion = "", currentEntryKey = "";
    private String query = "", pendingVersion = "", activeTocKey = "", tocPinKey = "";
    private int insetL, insetT, insetR, insetB, themeEpoch, contentEpoch;
    private boolean visible, wideMode, hasLoaded;
    private volatile boolean destroyed;

    public ChangelogPageView(Context ctx, NativeTheme initialTheme, CenterPageHost host) {
        super(ctx);
        this.host = host; this.theme = initialTheme != null ? initialTheme : NativeTheme.defaultTheme(ctx);
        this.appVersion = resolveAppVersion();

        LinearLayout rootCol = box(ctx, LinearLayout.VERTICAL); addView(rootCol, new LayoutParams(MP, MP));
        topBar = box(ctx, LinearLayout.VERTICAL);
        searchBox = new FormControlsKit.SearchBox(ctx, theme, NativeTheme.t("搜更新日志…"));
        searchBox.setOnTextChanged(q -> { query = q == null ? "" : q.trim(); applyFilter(false); });
        topBar.addView(searchBox, lp(MP, theme.dp(40)));
        countView = makeTv(12f, false, theme.tokens.fg3Decor, ""); countView.setVisibility(GONE);
        topBar.addView(countView, lp(MP, WC));
        narrowToc = new PageShellKit.SubnavStrip(ctx, theme); narrowToc.setVisibility(GONE); narrowToc.setOnSelect(this::jumpToKey);
        topBar.addView(narrowToc, lp(MP, WC)); rootCol.addView(topBar, lp(MP, WC));
        topDivider = new View(ctx); rootCol.addView(topDivider, lp(MP, theme.borderPx(1f)));

        bodyRow = box(ctx, LinearLayout.HORIZONTAL); rootCol.addView(bodyRow, new LinearLayout.LayoutParams(MP, 0, 1f));
        wideTocScroll = new ScrollView(ctx); wideTocScroll.setOverScrollMode(OVER_SCROLL_NEVER); wideTocScroll.setVerticalScrollBarEnabled(false); wideTocScroll.setVisibility(GONE);
        wideTocCol = box(ctx, LinearLayout.VERTICAL); wideTocScroll.addView(wideTocCol, new LayoutParams(MP, WC));
        bodyRow.addView(wideTocScroll, lp(theme.dp(156), MP));

        FrameLayout listHost = new FrameLayout(ctx);
        bodyRow.addView(listHost, new LinearLayout.LayoutParams(0, MP, 1f));
        recyclerView = new RecyclerView(ctx); layoutManager = new LinearLayoutManager(ctx);
        recyclerView.setLayoutManager(layoutManager); recyclerView.setOverScrollMode(OVER_SCROLL_NEVER);
        recyclerView.setClipToPadding(false); recyclerView.setItemAnimator(null);
        adapter = new ReleaseAdapter(); recyclerView.setAdapter(adapter);
        recyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int state) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) tocPinKey = "";
                if (state == RecyclerView.SCROLL_STATE_IDLE) updateScrollSpy();
            }
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) { if (dy != 0) updateScrollSpy(); }
        });
        listHost.addView(recyclerView, new LayoutParams(MP, MP));
        statusBox = box(ctx, LinearLayout.VERTICAL); statusBox.setVisibility(GONE); listHost.addView(statusBox, new LayoutParams(MP, WC));
        emptyState = new PageShellKit.EmptyState(ctx, theme, "ic_changelog", NativeTheme.t("没有相关的版本"), "");
        emptyState.setVisibility(GONE); listHost.addView(emptyState, new LayoutParams(MP, WC, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        applyTheme(theme);
    }

    @Override public String pageId() { return "changelog"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true; String nextVer = resolveAppVersion();
        if (!nextVer.equals(appVersion)) {
            appVersion = nextVer; currentEntryKey = ChangelogModels.resolveCurrentEntryKey(allEntries, appVersion);
            if (hasLoaded) { themeEpoch++; adapter.refreshTheme(); }
        }
        updateHeader(); if (sub != null && !sub.isBlank()) pendingVersion = sub.trim();
        ensureLoaded(false); if (hasLoaded && !pendingVersion.isEmpty()) consumePendingVersion();
    }
    @Override public void onLeave() { visible = false; loadGen.incrementAndGet(); }
    @Override public void onLanguageChanged() {
        if (destroyed) return;
        searchBox.setHint(NativeTheme.t("搜更新日志…")); emptyState.setContent("ic_changelog", NativeTheme.t("没有相关的版本"), "");
        updateHeader(); if (visible) ensureLoaded(true); else { loadedDocLang = ""; loadedUiLang = ""; }
    }
    @Override public void setInsets(int left, int top, int right, int bottom) {
        insetL = Math.max(0, left); insetT = Math.max(0, top); insetR = Math.max(0, right); insetB = Math.max(0, bottom);
        if (!destroyed) updateWideAndMetrics(getWidth());
    }
    @Override public void applyTheme(NativeTheme t) {
        if (destroyed || t == null) return;
        theme = t; int pageBg = SkinPageMetrics.pageBgColor(t.tokens, t.dark);
        setBackgroundColor(pageBg); topBar.setBackgroundColor(pageBg); topDivider.setBackgroundColor(t.divider);
        ViewGroup.LayoutParams dlp = topDivider.getLayoutParams(); if (dlp != null) dlp.height = t.borderPx(1f);
        searchBox.applyTheme(t); narrowToc.applyTheme(t); emptyState.applyTheme(t);
        countView.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12f)); countView.setTypeface(t.uiTypeface); countView.setTextColor(t.tokens.fg3Decor);
        syncWideToc(false); syncLayoutMetrics(); themeEpoch++; adapter.refreshTheme();
    }
    @Override public void destroy() {
        destroyed = true; visible = false; loadGen.incrementAndGet();
        mainHandler.removeCallbacksAndMessages(null); ioExec.shutdownNow();
        mdBlocks = Map.of(); wideTocRows.clear(); recyclerView.setAdapter(null);
    }
    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) { super.onSizeChanged(w, h, oldw, oldh); if (!destroyed && w > 0) updateWideAndMetrics(w); }
    private void updateWideAndMetrics(int w) {
        if (w > 0) wideMode = (w - insetL - insetR) >= theme.dp(SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        syncLayoutMetrics(); syncTocVisibility();
    }
    private void syncLayoutMetrics() {
        int usableW = Math.max(0, getWidth() - insetL - insetR), maxW = theme.dp(SkinPageMetrics.PAGE_MAX_W_CHANGELOG_DP), baseH = theme.dp(16);
        int side = usableW > maxW + baseH * 2 ? (usableW - maxW) / 2 : baseH;
        LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) searchBox.getLayoutParams();
        slp.setMargins(insetL + side, insetT + theme.dp(10), insetR + side, theme.dp(wideMode && countView.getVisibility() == GONE ? 10 : 4)); searchBox.setLayoutParams(slp);
        LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) countView.getLayoutParams();
        clp.setMargins(insetL + side + theme.dp(2), theme.dp(2), insetR + side, theme.dp(wideMode ? 6 : 2)); countView.setLayoutParams(clp);
        bodyRow.setPadding(insetL + (wideMode ? side : 0), 0, insetR + (wideMode ? side : 0), 0);
        wideTocCol.setPadding(0, theme.dp(SkinPageMetrics.G3_DP), theme.dp(12), theme.dp(SkinPageMetrics.G5_DP) + insetB);
        int padH = wideMode ? theme.dp(8) : side;
        recyclerView.setPadding(padH, theme.dp(SkinPageMetrics.G3_DP), padH, theme.dp(SkinPageMetrics.G5_DP) + insetB);
        statusBox.setPadding(padH, theme.dp(SkinPageMetrics.G3_DP), padH, theme.dp(16));
    }

    private void ensureLoaded(boolean force) {
        if (destroyed) return;
        String uiLang = NativeHostBridge.lang(), docLang = ChangelogModels.pickDocLang(uiLang);
        int gen = loadGen.incrementAndGet();
        if (!force && hasLoaded && docLang.equals(loadedDocLang) && uiLang.equals(loadedUiLang)) return;
        if (hasLoaded && docLang.equals(loadedDocLang) && statusBox.getVisibility() != VISIBLE) {
            loadedUiLang = uiLang; themeEpoch++; adapter.refreshTheme(); updateCountAndHeader(); return;
        }
        if (!hasLoaded || statusBox.getVisibility() == VISIBLE) showStatus(null);
        final Context appCtx = getContext().getApplicationContext();
        String assetPath = ChangelogModels.changelogAssetPath(uiLang);
        try {
            ioExec.execute(() -> {
                try {
                    List<ChangelogModels.ReleaseEntry> parsed = ChangelogModels.parseJsonOrThrow(readAssetUtf8(appCtx, assetPath));
                    Map<String, List<NativeMarkdownListHelper.MdBlock>> blockMap = new HashMap<>(parsed.size() * 2);
                    for (ChangelogModels.ReleaseEntry e : parsed) blockMap.put(e.stableKey(), NativeMarkdownListHelper.parseBlocks(e.markdown()));
                    Map<String, List<NativeMarkdownListHelper.MdBlock>> frozenBlocks = Map.copyOf(blockMap);
                    mainHandler.post(() -> {
                        if (destroyed || gen != loadGen.get()) return;
                        allEntries = parsed; mdBlocks = frozenBlocks;
                        currentEntryKey = ChangelogModels.resolveCurrentEntryKey(parsed, appVersion);
                        hasLoaded = true; loadedDocLang = docLang; loadedUiLang = uiLang;
                        contentEpoch++; themeEpoch++; statusBox.setVisibility(GONE);
                        applyFilter(true);
                    });
                } catch (Exception e) {
                    String msg = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : e.getClass().getSimpleName();
                    mainHandler.post(() -> { if (!destroyed && gen == loadGen.get()) showStatus(msg); });
                }
            });
        } catch (RejectedExecutionException ignored) { /* 视图已销毁或线程池已关闭 */ }
    }

    private void showStatus(String errMsg) {
        statusBox.removeAllViews();
        if (errMsg == null) {
            TextView tv = makeTv(14f, false, theme.fgMuted, NativeTheme.t("加载中…"));
            tv.setPadding(0, theme.dp(16), 0, theme.dp(16));
            statusBox.addView(tv, lp(MP, WC));
        } else {
            PageShellKit.BannerView b = new PageShellKit.BannerView(
                getContext(), theme, "err", NativeTheme.f("更新日志加载失败：{0}", errMsg));
            b.setAction(NativeTheme.t("重试"), () -> ensureLoaded(true));
            statusBox.addView(b, llp(MP, WC, 0, theme.dp(8), 0, theme.dp(8)));
        }
        statusBox.setVisibility(VISIBLE);
        emptyState.setVisibility(GONE);
        recyclerView.setVisibility(GONE);
        syncTocVisibility();
    }
    private void applyFilter(boolean forceRebind) {
        filteredEntries = ChangelogModels.filterEntries(allEntries, query);
        boolean showingStatus = statusBox.getVisibility() == VISIBLE, empty = hasLoaded && !showingStatus && filteredEntries.isEmpty();
        emptyState.setVisibility(empty ? VISIBLE : GONE); recyclerView.setVisibility(!showingStatus && !empty ? VISIBLE : GONE);
        rebuildToc(); syncTocVisibility(); updateCountAndHeader(); syncLayoutMetrics();
        adapter.submit(filteredEntries, () -> {
            if (destroyed) return;
            if (forceRebind) adapter.refreshTheme();
            if (!pendingVersion.isEmpty()) consumePendingVersion();
            updateScrollSpy();
        });
    }
    private void rebuildToc() {
        List<PageShellKit.SubnavStrip.TabSpec> tabs = new ArrayList<>(filteredEntries.size());
        wideTocCol.removeAllViews(); wideTocRows.clear(); activeTocKey = ""; Context ctx = getContext();
        for (int i = 0, n = filteredEntries.size(); i < n; i++) {
            ChangelogModels.ReleaseEntry e = filteredEntries.get(i);
            String key = e.stableKey(), label = !e.displayVersion().isEmpty() ? e.displayVersion() : (e.date().isEmpty() ? "#" + (i + 1) : e.date());
            tabs.add(new PageShellKit.SubnavStrip.TabSpec(key, label, -1));
            LinearLayout row = box(ctx, LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
            row.setClickable(true); row.setFocusable(true); row.setPadding(0, theme.dp(5), theme.dp(6), theme.dp(5));
            View bar = new View(ctx); row.addView(bar, llp(theme.dp(2), theme.dp(16), 0, 0, theme.dp(8), 0));
            TextView tv = makeTv(12.5f, false, theme.tokens.fg3Decor, label);
            tv.setTypeface(theme.monoTypeface); tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f)); row.setOnClickListener(v -> jumpToKey(key));
            wideTocCol.addView(row, lp(MP, WC)); wideTocRows.add(new WideTocRow(key, row, bar, tv));
        }
        narrowToc.setTabs(tabs);
    }
    private void syncTocVisibility() {
        boolean show = hasLoaded && statusBox.getVisibility() != VISIBLE && !wideTocRows.isEmpty();
        wideTocScroll.setVisibility(wideMode && show ? VISIBLE : GONE); narrowToc.setVisibility(!wideMode && show ? VISIBLE : GONE);
    }
    private void syncWideToc(boolean scrollToActive) {
        for (int i = 0, n = wideTocRows.size(); i < n; i++) {
            WideTocRow r = wideTocRows.get(i); boolean on = r.key().equals(activeTocKey);
            r.bar().setBackgroundColor(on ? theme.accent : 0); r.label().setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            r.label().setTextColor(on ? theme.fg : theme.tokens.fg3Decor); r.label().setTypeface(on ? theme.uiBoldTypeface : theme.monoTypeface);
            if (scrollToActive && on && wideTocScroll.getHeight() > 0) wideTocScroll.smoothScrollTo(0, Math.max(0, r.row().getTop() - wideTocScroll.getHeight() / 2));
        }
    }
    private void jumpToKey(String key) {
        if (destroyed || key == null || key.isEmpty()) return;
        int idx = adapter.indexOfKey(key); if (idx < 0) return;
        tocPinKey = key; applyTocHighlight(key); layoutManager.scrollToPositionWithOffset(idx, theme.dp(8));
    }
    private void updateScrollSpy() {
        if (destroyed || !hasLoaded || statusBox.getVisibility() == VISIBLE) return;
        int count = adapter.getItemCount(); if (count == 0) return;
        String nextKey = "";
        if (!tocPinKey.isEmpty() && adapter.indexOfKey(tocPinKey) >= 0) nextKey = tocPinKey;
        else {
            int pos = !recyclerView.canScrollVertically(1) ? count - 1 : layoutManager.findFirstVisibleItemPosition();
            if (pos >= 0 && pos < count - 1) { View first = layoutManager.findViewByPosition(pos); if (first != null && first.getBottom() < theme.dp(40)) pos++; }
            ChangelogModels.ReleaseEntry cur = adapter.itemAt(Math.max(0, pos)); if (cur != null) nextKey = cur.stableKey();
        }
        if (!nextKey.isEmpty() && !nextKey.equals(activeTocKey)) applyTocHighlight(nextKey);
    }
    private void applyTocHighlight(String key) { activeTocKey = key; narrowToc.setActive(key); syncWideToc(true); }
    private void updateCountAndHeader() {
        if (!hasLoaded) { countView.setVisibility(GONE); updateHeader(); return; }
        if (!query.isEmpty()) { countView.setText(NativeTheme.f("{0} / {1} 项", filteredEntries.size(), allEntries.size())); countView.setVisibility(VISIBLE); }
        else countView.setVisibility(GONE);
        updateHeader();
    }
    private void updateHeader() {
        if (host == null || !visible || destroyed) return;
        String sub = "";
        if (hasLoaded) {
            if (!query.isEmpty()) sub = NativeTheme.f("{0} / {1} 项", filteredEntries.size(), allEntries.size());
            else if (!appVersion.isEmpty()) sub = "v" + appVersion + " · " + NativeTheme.f("{0} 条", allEntries.size());
            else sub = NativeTheme.f("{0} 条", allEntries.size());
        }
        host.setPageHeader("changelog", NativeTheme.t("更新日志"), sub);
    }
    private void consumePendingVersion() {
        if (destroyed || pendingVersion.isEmpty()) return;
        String target = pendingVersion; int idx = ChangelogModels.findVersionIndex(filteredEntries, target);
        if (idx >= 0) {
            if (idx >= adapter.getItemCount()) return;
            pendingVersion = ""; String key = filteredEntries.get(idx).stableKey();
            tocPinKey = key; applyTocHighlight(key); layoutManager.scrollToPositionWithOffset(idx, theme.dp(8));
        } else if ((!query.isEmpty() || !searchBox.getText().isEmpty()) && ChangelogModels.findVersionIndex(allEntries, target) >= 0) {
            searchBox.setText("");
        } else pendingVersion = "";
    }
    private void handleLink(String url) {
        if (host == null || url == null || url.isBlank()) return;
        String u = url.trim(); if (u.startsWith("http://") || u.startsWith("https://")) host.openExternalUrl(u);
    }
    private String resolveAppVersion() {
        String fromHost = host != null ? host.appVersion() : "";
        if (fromHost != null && !fromHost.isBlank()) return ChangelogModels.normalizeVersion(fromHost);
        try {
            Context appCtx = getContext().getApplicationContext();
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            return ChangelogModels.normalizeVersion(pi != null ? pi.versionName : "");
        } catch (Exception ignored) { /* 宿主或桩环境下包信息不可用时回退空串 */ return ""; }
    }

    private TextView makeTv(float sp, boolean bold, int col, String text) {
        TextView tv = new TextView(getContext()); tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp)); tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setTextColor(col); tv.setText(text == null ? "" : text); return tv;
    }
    private static LinearLayout box(Context ctx, int orient) { LinearLayout l = new LinearLayout(ctx); l.setOrientation(orient); return l; }
    private static LinearLayout.LayoutParams lp(int w, int h) { return new LinearLayout.LayoutParams(w, h); }
    private static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }
    private static String readAssetUtf8(Context ctx, String path) throws IOException {
        try (InputStream in = ctx.getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(32768); byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private final class ReleaseAdapter extends RecyclerView.Adapter<ReleaseHolder> {
        private final AsyncListDiffer<ChangelogModels.ReleaseEntry> differ = new AsyncListDiffer<>(this, DIFF);

        void submit(List<ChangelogModels.ReleaseEntry> next, Runnable onCommit) {
            differ.submitList(next == null || next.isEmpty() ? null : List.copyOf(next), onCommit);
        }
        void refreshTheme() { int n = differ.getCurrentList().size(); if (n > 0) notifyItemRangeChanged(0, n, PAYLOAD_THEME); }
        ChangelogModels.ReleaseEntry itemAt(int pos) { List<ChangelogModels.ReleaseEntry> list = differ.getCurrentList(); return pos >= 0 && pos < list.size() ? list.get(pos) : null; }
        int indexOfKey(String key) {
            List<ChangelogModels.ReleaseEntry> list = differ.getCurrentList();
            for (int i = 0, n = list.size(); i < n; i++) if (list.get(i).stableKey().equals(key)) return i;
            return -1;
        }
        @Override public int getItemCount() { return differ.getCurrentList().size(); }
        @NonNull @Override public ReleaseHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) { return new ReleaseHolder(parent.getContext()); }
        @Override public void onBindViewHolder(@NonNull ReleaseHolder holder, int position) { holder.bind(differ.getCurrentList().get(position)); }
        @Override public void onBindViewHolder(@NonNull ReleaseHolder holder, int position, @NonNull List<Object> payloads) { holder.bind(differ.getCurrentList().get(position)); }
    }

    private final class ReleaseHolder extends RecyclerView.ViewHolder {
        private final LinearLayout card, pillRow, mdBody;
        private final GradientDrawable cardBg = new GradientDrawable();
        private final TextView versionTv, dateTv, titleTv;
        private final PageShellKit.StatusPill currentPill, prePill;
        private final View divider;
        private String boundKey = "";
        private int boundThemeEpoch = -1, boundContentEpoch = -1;

        ReleaseHolder(Context ctx) {
            super(new FrameLayout(ctx));
            FrameLayout wrap = (FrameLayout) itemView;
            wrap.setLayoutParams(new RecyclerView.LayoutParams(MP, WC)); wrap.setPadding(0, 0, 0, theme.dp(SkinPageMetrics.G3_DP));
            card = box(ctx, LinearLayout.VERTICAL); wrap.addView(card, new FrameLayout.LayoutParams(MP, WC));

            LinearLayout head = box(ctx, LinearLayout.HORIZONTAL); head.setGravity(Gravity.CENTER_VERTICAL); head.setBaselineAligned(false);
            versionTv = makeTv(17f, true, theme.fg, ""); versionTv.setSingleLine(true); versionTv.setEllipsize(TextUtils.TruncateAt.END);
            versionTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            head.addView(versionTv, llp(0, WC, 0, 0, theme.dp(8), 0)); ((LinearLayout.LayoutParams) versionTv.getLayoutParams()).weight = 1f;
            dateTv = makeTv(12.5f, false, theme.tokens.fg3Decor, ""); dateTv.setSingleLine(true); dateTv.setGravity(Gravity.END);
            dateTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            head.addView(dateTv, lp(WC, WC)); card.addView(head, lp(MP, WC));

            pillRow = box(ctx, LinearLayout.HORIZONTAL); pillRow.setGravity(Gravity.CENTER_VERTICAL); pillRow.setVisibility(GONE);
            currentPill = new PageShellKit.StatusPill(ctx, theme, "acc", NativeTheme.t("当前版本"), false); currentPill.setVisibility(GONE);
            pillRow.addView(currentPill, llp(WC, WC, 0, 0, theme.dp(6), 0));
            prePill = new PageShellKit.StatusPill(ctx, theme, "warn", NativeTheme.t("预览版"), false); prePill.setVisibility(GONE);
            pillRow.addView(prePill, lp(WC, WC)); card.addView(pillRow, llp(MP, WC, 0, theme.dp(6), 0, 0));

            titleTv = makeTv(14.5f, true, theme.fg, ""); titleTv.setVisibility(GONE); card.addView(titleTv, llp(MP, WC, 0, theme.dp(6), 0, 0));
            divider = new View(ctx); card.addView(divider, llp(MP, theme.borderPx(1f), 0, theme.dp(10), 0, theme.dp(10)));
            mdBody = box(ctx, LinearLayout.VERTICAL); card.addView(mdBody, lp(MP, WC));
        }

        void bind(ChangelogModels.ReleaseEntry e) {
            boolean themeDirty = boundThemeEpoch != themeEpoch;
            boolean contentDirty = boundContentEpoch != contentEpoch || !e.stableKey().equals(boundKey);
            if (themeDirty) {
                PageShellKit.applyCardChrome(card, theme, cardBg, 16, 14);
                versionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(17f)); versionTv.setTypeface(theme.uiBoldTypeface); versionTv.setTextColor(theme.fg);
                dateTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f)); dateTv.setTypeface(theme.uiTypeface); dateTv.setTextColor(theme.tokens.fg3Decor);
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14.5f)); titleTv.setTypeface(theme.uiBoldTypeface); titleTv.setTextColor(theme.fg);
                currentPill.setStatus("acc", NativeTheme.t("当前版本")); currentPill.applyTheme(theme);
                prePill.setStatus("warn", NativeTheme.t("预览版")); prePill.applyTheme(theme);
                divider.setBackgroundColor(theme.divider);
                ViewGroup.LayoutParams dlp = divider.getLayoutParams(); if (dlp != null) dlp.height = theme.borderPx(1f);
            }
            if (contentDirty || themeDirty) {
                versionTv.setText(e.displayVersion().isEmpty() ? e.version() : e.displayVersion());
                boolean isCur = !currentEntryKey.isEmpty() && currentEntryKey.equals(e.stableKey());
                boolean isPre = e.prerelease();
                currentPill.setVisibility(isCur ? VISIBLE : GONE); prePill.setVisibility(isPre ? VISIBLE : GONE);
                pillRow.setVisibility(isCur || isPre ? VISIBLE : GONE);
                dateTv.setText(e.date().isEmpty() ? NativeTheme.t("未发布") : e.date());
                if (!e.title().isEmpty()) { titleTv.setText(e.title()); titleTv.setVisibility(VISIBLE); } else titleTv.setVisibility(GONE);
                mdBody.removeAllViews();
                List<NativeMarkdownListHelper.MdBlock> blocks = mdBlocks.getOrDefault(e.stableKey(), List.of());
                NativeMarkdownListHelper.renderBlocks(itemView.getContext(), theme, mdBody, blocks, ChangelogPageView.this::handleLink, null);
                boundKey = e.stableKey(); boundThemeEpoch = themeEpoch; boundContentEpoch = contentEpoch;
            }
        }
    }
}
