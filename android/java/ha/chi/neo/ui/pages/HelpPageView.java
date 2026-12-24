package ha.chi.neo.ui.pages;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.HelpDocModel;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.NativeMarkdownListHelper;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** 原生「帮助」中栏整页（CenterPageView，对齐 15-pages.js：响应式 TOC、scroll-spy、步骤卡、图例、已知问题、交流群）。 */
public final class HelpPageView extends FrameLayout implements CenterPageView {
    private static final int MP = HelpPageHelper.MP;
    private static final int WC = HelpPageHelper.WC;

    private final CenterPageHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
        Thread th = new Thread(r, "help-io");
        th.setDaemon(true);
        return th;
    });
    private final AtomicInteger loadGen = new AtomicInteger();
    private final LinearLayout topBar, bodyRow, wideTocCol, contentCol, statusBox, leadBox;
    private final FormControlsKit.SearchBox searchBox;
    private final PageShellKit.SubnavStrip narrowToc;
    private final View topDivider;
    private final ScrollView wideTocScroll, contentScroll;
    private final PageShellKit.EmptyState emptyState;
    private final List<HelpPageSections.SectionSlot> sectionSlots = new ArrayList<>();
    private final List<HelpPageSections.SectionSlot> spyVisibleBuf = new ArrayList<>(16);
    private final List<HelpPageSections.WideTocRow> wideTocRows = new ArrayList<>();
    private final int[][] spyTopsHolder = new int[][] { new int[0] };
    private final HelpPageSections.CommunityController community;
    private NativeTheme theme;
    private HelpDocModel.HelpDoc currentDoc;
    private String loadedDocLang = "", loadedUiLang = "", activeSectionId = "", tocPinId = "";
    private String query = "", pendingAnchor = "", pendingJumpId = "";
    private int insetL, insetT, insetR, insetB;
    private int pendingRestoreY = -1;
    private boolean visible, wideMode, pendingJumpSmooth, layoutHooked;
    private volatile boolean destroyed;

    private final OnLayoutChangeListener postLayoutHook = new OnLayoutChangeListener() {
        @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
            contentCol.removeOnLayoutChangeListener(this);
            layoutHooked = false;
            if (destroyed) return;
            if (!pendingJumpId.isEmpty()) {
                String id = pendingJumpId;
                boolean sm = pendingJumpSmooth;
                pendingJumpId = "";
                pendingRestoreY = -1;
                performScrollToSlot(id, sm);
            } else if (pendingRestoreY >= 0) {
                int y = pendingRestoreY;
                pendingRestoreY = -1;
                contentScroll.scrollTo(0, y);
            }
            updateScrollSpy();
        }
    };

    private final class SpyScrollView extends ScrollView {
        SpyScrollView(Context ctx) { super(ctx); }

        private void clearPinIfTouch(MotionEvent ev) {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) tocPinId = "";
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent ev) { clearPinIfTouch(ev); return super.onInterceptTouchEvent(ev); }
        @Override public boolean onTouchEvent(MotionEvent ev) { clearPinIfTouch(ev); return super.onTouchEvent(ev); }
    }

    public HelpPageView(Context ctx, NativeTheme initialTheme, CenterPageHost host) {
        super(ctx);
        this.host = host;
        this.theme = initialTheme != null ? initialTheme : NativeTheme.defaultTheme(ctx);
        this.community = new HelpPageSections.CommunityController(host, mainHandler, ioExec, () -> destroyed);

        LinearLayout rootCol = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
        addView(rootCol, new LayoutParams(MP, MP));

        topBar = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
        searchBox = new FormControlsKit.SearchBox(ctx, theme, NativeTheme.t("搜帮助…"));
        searchBox.setOnTextChanged(q -> {
            query = q == null ? "" : q.trim();
            applyFilter();
        });
        topBar.addView(searchBox, HelpPageHelper.lp(MP, theme.dp(40)));

        narrowToc = new PageShellKit.SubnavStrip(ctx, theme);
        narrowToc.setVisibility(GONE);
        narrowToc.setOnSelect(id -> scrollToSection(id, true));
        topBar.addView(narrowToc, HelpPageHelper.lp(MP, WC));
        rootCol.addView(topBar, HelpPageHelper.lp(MP, WC));

        topDivider = new View(ctx);
        rootCol.addView(topDivider, HelpPageHelper.lp(MP, theme.borderPx(1f)));

        bodyRow = HelpPageHelper.box(ctx, LinearLayout.HORIZONTAL);
        rootCol.addView(bodyRow, new LinearLayout.LayoutParams(MP, 0, 1f));

        wideTocScroll = new ScrollView(ctx);
        wideTocScroll.setOverScrollMode(OVER_SCROLL_NEVER);
        wideTocScroll.setVerticalScrollBarEnabled(false);
        wideTocScroll.setVisibility(GONE);
        wideTocCol = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
        wideTocScroll.addView(wideTocCol, new LayoutParams(MP, WC));
        bodyRow.addView(wideTocScroll, HelpPageHelper.lp(theme.dp(184), MP));

        contentScroll = new SpyScrollView(ctx);
        contentScroll.setOverScrollMode(OVER_SCROLL_NEVER);
        contentScroll.setClipToPadding(false);
        contentScroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> updateScrollSpy());
        contentCol = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
        contentScroll.addView(contentCol, new LayoutParams(MP, WC));
        bodyRow.addView(contentScroll, new LinearLayout.LayoutParams(0, MP, 1f));

        statusBox = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
        statusBox.setVisibility(GONE);
        contentCol.addView(statusBox, HelpPageHelper.lp(MP, WC));

        emptyState = new PageShellKit.EmptyState(ctx, theme, "ic_search", NativeTheme.t("没有匹配项"), "");
        emptyState.setVisibility(GONE);
        contentCol.addView(emptyState, HelpPageHelper.lp(MP, WC));

        leadBox = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
        leadBox.setVisibility(GONE);
        contentCol.addView(leadBox, HelpPageHelper.lp(MP, WC));
        applyTheme(theme);
    }

    @Override public String pageId() { return "help"; }
    @Override public View asView() { return this; }

    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true;
        if (host != null && visible) host.setPageHeader("help", NativeTheme.t("帮助"), "");
        if (sub != null && !sub.isBlank()) pendingAnchor = sub.trim();
        ensureLoaded(false);
        if (currentDoc != null && !pendingAnchor.isEmpty()) {
            String a = pendingAnchor;
            pendingAnchor = "";
            scrollToSection(a, false);
        }
    }

    @Override public void onLeave() { visible = false; loadGen.incrementAndGet(); }

    @Override public void onLanguageChanged() {
        if (destroyed) return;
        searchBox.setHint(NativeTheme.t("搜帮助…"));
        emptyState.setContent("ic_search", NativeTheme.t("没有匹配项"), "");
        if (host != null && visible) host.setPageHeader("help", NativeTheme.t("帮助"), "");
        if (visible) {
            ensureLoaded(true);
        } else {
            loadedDocLang = "";
            loadedUiLang = "";
        }
    }

    @Override public void setInsets(int left, int top, int right, int bottom) {
        insetL = Math.max(0, left);
        insetT = Math.max(0, top);
        insetR = Math.max(0, right);
        insetB = Math.max(0, bottom);
        if (!destroyed) updateWideAndMetrics(getWidth());
    }

    @Override public void applyTheme(NativeTheme t) {
        if (destroyed || t == null) return;
        theme = t;
        int pageBg = SkinPageMetrics.pageBgColor(t.tokens, t.dark);
        setBackgroundColor(pageBg);
        topBar.setBackgroundColor(pageBg);
        topDivider.setBackgroundColor(t.divider);
        ViewGroup.LayoutParams dlp = topDivider.getLayoutParams();
        if (dlp != null) dlp.height = t.borderPx(1f);
        searchBox.applyTheme(t);
        narrowToc.applyTheme(t);
        emptyState.applyTheme(t);
        syncLayoutMetrics();
        rerenderPreservingScroll();
    }

    @Override public void destroy() {
        destroyed = true;
        visible = false;
        loadGen.incrementAndGet();
        community.destroy();
        mainHandler.removeCallbacksAndMessages(null);
        if (layoutHooked) {
            contentCol.removeOnLayoutChangeListener(postLayoutHook);
            layoutHooked = false;
        }
        ioExec.shutdownNow();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (!destroyed && w > 0) updateWideAndMetrics(w);
    }

    private void updateWideAndMetrics(int w) {
        boolean changed = false;
        if (w > 0) {
            boolean nextWide = (w - insetL - insetR) >= theme.dp(SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
            changed = nextWide != wideMode;
            wideMode = nextWide;
        }
        syncLayoutMetrics();
        syncTocVisibility();
        if (changed) rerenderPreservingScroll();
    }

    private void rerenderPreservingScroll() {
        if (!destroyed && currentDoc != null) {
            pendingRestoreY = contentScroll.getScrollY();
            renderDocument(currentDoc);
        }
    }

    private void syncLayoutMetrics() {
        int usableW = Math.max(0, getWidth() - insetL - insetR);
        int maxW = theme.dp(SkinPageMetrics.PAGE_MAX_W_WIDE_DP);
        int baseH = theme.dp(16);
        int side = usableW > maxW + baseH * 2 ? (usableW - maxW) / 2 : baseH;
        LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) searchBox.getLayoutParams();
        slp.setMargins(insetL + side, insetT + theme.dp(10), insetR + side, theme.dp(wideMode ? 10 : 4));
        searchBox.setLayoutParams(slp);
        bodyRow.setPadding(insetL + (wideMode ? side : 0), 0, insetR + (wideMode ? side : 0), 0);
        wideTocCol.setPadding(0, theme.dp(SkinPageMetrics.G3_DP), theme.dp(16), theme.dp(SkinPageMetrics.G5_DP) + insetB);
        int cPadH = wideMode ? theme.dp(8) : side;
        contentCol.setPadding(cPadH, theme.dp(SkinPageMetrics.G3_DP), cPadH, theme.dp(SkinPageMetrics.G5_DP) + insetB);
    }

    private void ensureLoaded(boolean force) {
        if (destroyed) return;
        String uiLang = NativeHostBridge.lang();
        String docLang = HelpDocModel.pickDocLang(uiLang);
        int gen = loadGen.incrementAndGet();
        if (!force && currentDoc != null && docLang.equals(loadedDocLang) && uiLang.equals(loadedUiLang)) return;
        if (currentDoc != null && docLang.equals(loadedDocLang)) {
            loadedUiLang = uiLang;
            renderDocument(currentDoc);
            return;
        }
        if (currentDoc == null) showStatus(null);
        final Context appCtx = getContext().getApplicationContext();
        String assetPath = HelpDocModel.helpAssetPath(uiLang);
        try {
            ioExec.execute(() -> {
                try {
                    HelpDocModel.HelpDoc doc = HelpDocModel.parse(HelpPageHelper.readHelpAsset(appCtx, assetPath, docLang), docLang);
                    mainHandler.post(() -> {
                        if (destroyed || gen != loadGen.get()) return;
                        currentDoc = doc;
                        loadedDocLang = docLang;
                        loadedUiLang = uiLang;
                        renderDocument(doc);
                        if (!pendingAnchor.isEmpty()) {
                            String a = pendingAnchor;
                            pendingAnchor = "";
                            scrollToSection(a, false);
                        }
                    });
                } catch (Exception e) {
                    String msg = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : e.getClass().getSimpleName();
                    mainHandler.post(() -> {
                        if (!destroyed && gen == loadGen.get()) showStatus(msg);
                    });
                }
            });
        } catch (RejectedExecutionException ignored) { /* 视图已销毁或线程池已关闭 */ }
    }

    private void showStatus(String errMsg) {
        statusBox.removeAllViews();
        if (errMsg == null) {
            TextView tv = HelpPageHelper.makeTv(getContext(), theme, 14f, false, theme.fgMuted, NativeTheme.t("加载中…"));
            tv.setPadding(0, theme.dp(16), 0, theme.dp(16));
            statusBox.addView(tv, HelpPageHelper.lp(MP, WC));
        } else {
            PageShellKit.BannerView b = new PageShellKit.BannerView(
                getContext(), theme, "err", NativeTheme.f("帮助加载失败：{0}", errMsg));
            b.setAction(NativeTheme.t("重试"), () -> ensureLoaded(true));
            statusBox.addView(b, HelpPageHelper.llp(MP, WC, 0, theme.dp(8), 0, theme.dp(8)));
        }
        statusBox.setVisibility(VISIBLE);
    }

    private void renderDocument(HelpDocModel.HelpDoc doc) {
        statusBox.setVisibility(GONE);
        community.clearViewRefs();
        for (HelpPageSections.SectionSlot s : sectionSlots) {
            if (s.divider() != null) contentCol.removeView(s.divider());
            contentCol.removeView(s.view());
        }
        sectionSlots.clear();
        leadBox.removeAllViews();
        Context ctx = getContext();
        if (!doc.introMarkdown().isEmpty()) {
            NativeMarkdownListHelper.renderInto(ctx, theme, leadBox, doc.introMarkdown(), this::handleLink);
            leadBox.setVisibility(VISIBLE);
        } else {
            leadBox.setVisibility(GONE);
        }
        for (int i = 0; i < doc.sections().size(); i++) {
            HelpDocModel.HelpSection sec = doc.sections().get(i);
            View div = i > 0 ? HelpPageHelper.makeDivider(ctx, theme) : null;
            LinearLayout secBox = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
            secBox.addView(
                HelpPageHelper.makeTv(ctx, theme, 17f, true, theme.fg, sec.title()),
                HelpPageHelper.llp(MP, WC, 0, theme.dp(i == 0 ? 6 : 16), 0, theme.dp(10)));
            for (HelpDocModel.SectionPart p : sec.parts()) {
                switch (p.kind()) {
                    case MARKDOWN -> NativeMarkdownListHelper.renderInto(ctx, theme, secBox, p.markdown(), this::handleLink);
                    case STEPS -> HelpPageHelper.addStepsView(ctx, theme, secBox, p.steps(), this::handleLink);
                    case LEGEND -> HelpPageHelper.addLegendView(ctx, theme, secBox, p.legend(), wideMode);
                    case ISSUES -> HelpPageHelper.addIssuesView(ctx, theme, secBox, p.issues(), this::handleLink);
                }
            }
            if (div != null) contentCol.addView(div);
            contentCol.addView(secBox, HelpPageHelper.llp(MP, WC, 0, 0, 0, theme.dp(8)));
            sectionSlots.add(new HelpPageSections.SectionSlot(sec.id(), sec.slug(), sec.title(), sec.searchText(), secBox, div));
        }
        sectionSlots.add(community.addSection(ctx, theme, contentCol, !sectionSlots.isEmpty(), wideMode));
        applyFilter();
    }

    private void applyFilter() {
        boolean filtering = !query.isEmpty();
        leadBox.setVisibility(!filtering && leadBox.getChildCount() > 0 ? VISIBLE : GONE);
        List<PageShellKit.SubnavStrip.TabSpec> tabs = HelpPageSections.rebuildTocAndFilter(
            getContext(), theme, sectionSlots, wideTocCol, wideTocRows, query, id -> scrollToSection(id, true));
        narrowToc.setTabs(tabs);
        emptyState.setVisibility(currentDoc != null && tabs.isEmpty() ? VISIBLE : GONE);
        syncTocVisibility();
        activeSectionId = "";
        if (contentCol.isLaidOut() && !contentCol.isLayoutRequested() && pendingJumpId.isEmpty() && pendingRestoreY < 0) {
            updateScrollSpy();
        } else {
            schedulePostLayout();
        }
    }

    private void schedulePostLayout() {
        if (!layoutHooked) {
            layoutHooked = true;
            contentCol.addOnLayoutChangeListener(postLayoutHook);
        }
    }

    private void syncTocVisibility() {
        boolean hasToc = !wideTocRows.isEmpty();
        wideTocScroll.setVisibility(wideMode && hasToc ? VISIBLE : GONE);
        narrowToc.setVisibility(!wideMode && hasToc ? VISIBLE : GONE);
    }

    private void updateScrollSpy() {
        if (destroyed || !contentCol.isLaidOut()) return;
        String nextId = HelpPageSections.computeNextActiveSection(
            theme, contentScroll, contentCol, sectionSlots, spyVisibleBuf, spyTopsHolder, tocPinId);
        if (nextId.isEmpty() || nextId.equals(activeSectionId)) return;
        activeSectionId = nextId;
        narrowToc.setActive(nextId);
        HelpPageSections.highlightWideToc(theme, wideTocScroll, wideTocRows, nextId);
    }

    private void scrollToSection(String anchor, boolean smooth) {
        if (destroyed || anchor == null || anchor.isBlank()) return;
        HelpPageSections.SectionSlot target = HelpPageSections.findSlotByAnchor(sectionSlots, anchor);
        if (target == null) return;
        if (target.view().getVisibility() != VISIBLE) {
            if (!query.isEmpty() || !searchBox.getText().isEmpty()) {
                pendingJumpId = target.id();
                pendingJumpSmooth = smooth;
                schedulePostLayout();
                searchBox.setText("");
            }
            return;
        }
        if (!contentCol.isLaidOut() || contentCol.isLayoutRequested()) {
            pendingJumpId = target.id();
            pendingJumpSmooth = smooth;
            schedulePostLayout();
            return;
        }
        performScrollToSlot(target.id(), smooth);
    }

    private void performScrollToSlot(String id, boolean smooth) {
        HelpPageSections.SectionSlot hit = HelpPageSections.findVisibleSlotById(sectionSlots, id);
        if (hit == null) return;
        tocPinId = hit.id();
        activeSectionId = "";
        updateScrollSpy();
        int y = Math.max(0, hit.view().getTop() - theme.dp(8));
        if (smooth && UiMotion.enabled()) contentScroll.smoothScrollTo(0, y);
        else contentScroll.scrollTo(0, y);
    }

    private void handleLink(String url) {
        if (url == null || url.isBlank()) return;
        String u = url.trim();
        if (u.startsWith("#")) {
            scrollToSection(u.substring(1), true);
            return;
        }
        if (host != null) {
            if (u.startsWith("http://") || u.startsWith("https://")) host.openExternalUrl(u);
            else host.openPath(u, 0);
        }
    }
}
