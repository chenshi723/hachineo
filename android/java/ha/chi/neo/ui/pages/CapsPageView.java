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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.CapsModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.net.NativePagesClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原生「能力」整页（对齐 gateway/web/app/12-model-caps.js 与 index.html #tab-caps）。
 * 含 6 个 KPI 跳转磁贴、实时搜索、2 列斜杠命令网格、工具权限胶囊、按需 MCP 查询与扩展跳转。
 */
public final class CapsPageView extends FrameLayout implements CenterPageView {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int IDX_CMD = 0, IDX_TOOL = 1, IDX_SKILL = 2, IDX_AGENT = 3, IDX_MCP = 4, IDX_PLUGIN = 5, MAX_MCP_ROWS = 40;
    private static final long SEARCH_DEBOUNCE_MS = 120L;
    private static final String[] SEC_KEYS = { "cmd", "tool", "skill", "agent", "mcp", "plugin" };
    private static final String[] SEC_TITLES = { "斜杠命令", "工具", "技能", "子代理", "MCP", "插件" };
    private static final String[] SEC_ICONS = { "ic_slash", "ic_hammer", "ic_spark", "ic_nodes", "ic_plug", "ic_puzzle" };

    private final CenterPageHost host;
    private final ScrollView scrollView;
    private final PageShellKit.PageWrap pageWrap;
    private final TextView leadTv;
    private final PageShellKit.BannerView errBanner;
    private final GridBox tilesGrid, cmdGrid;
    private final FormControlsKit.SearchBox searchBox;
    private final PageShellKit.EmptyState noMatchView;
    private final PageShellKit.KpiTile[] tiles = new PageShellKit.KpiTile[6];
    private final LinearLayout[] sections = new LinearLayout[6];
    private final PageShellKit.SectionHeader[] headers = new PageShellKit.SectionHeader[6];
    private final PageShellKit.CardList[] cardLists = new PageShellKit.CardList[6];
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2, r -> {
        Thread th = new Thread(r, "hachineo-caps-page"); th.setDaemon(true); return th;
    });
    private final AtomicInteger loadGen = new AtomicInteger(0);
    private final McpState mcp = new McpState();

    private NativeTheme theme;
    private CapsModels.CapsData capsData;
    private CapsModels.PermState permState = CapsModels.PermState.DEFAULT;
    private String capsErr = "", searchQuery = "", pendingSub = "";
    private boolean visible;
    private volatile boolean destroyed;
    private final Runnable searchTask = () -> { if (!destroyed) renderSections(); };
    private int insetL, insetT, insetR, insetB;

    public CapsPageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        this.theme = theme; this.host = host;
        scrollView = new ScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER); scrollView.setClipToPadding(false);
        pageWrap = new PageShellKit.PageWrap(ctx, theme, SkinPageMetrics.PAGE_MAX_W_WIDE_DP);
        scrollView.addView(pageWrap, new FrameLayout.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));

        LinearLayout body = pageWrap.content();
        leadTv = makeTv(ctx, theme, 13f, false, theme.fgMuted, 0);
        body.addView(leadTv, mlp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G3_DP)));
        errBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
        errBanner.setVisibility(GONE);
        body.addView(errBanner, mlp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G3_DP)));

        tilesGrid = new GridBox(ctx, theme.dp(104), 6, theme.dp(10));
        for (int i = 0; i < 6; i++) {
            final int idx = i;
            PageShellKit.KpiTile tile = new PageShellKit.KpiTile(ctx, theme, "", "0", "");
            tile.setClickable(true); tile.setFocusable(true); tile.setStateListAnimator(null);
            tile.setOnClickListener(v -> scrollToSectionIndex(idx));
            tiles[i] = tile; tilesGrid.addView(tile);
        }
        body.addView(tilesGrid, mlp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G3_DP)));

        searchBox = new FormControlsKit.SearchBox(ctx, theme, NativeTheme.t("搜命令、工具、技能…"));
        searchBox.setOnTextChanged(q -> {
            searchQuery = q == null ? "" : q; mainHandler.removeCallbacks(searchTask);
            if (!destroyed) { if (searchQuery.isEmpty()) renderSections(); else mainHandler.postDelayed(searchTask, SEARCH_DEBOUNCE_MS); }
        });
        searchBox.setOnSubmit(q -> { searchQuery = q == null ? "" : q; mainHandler.removeCallbacks(searchTask); if (!destroyed) renderSections(); });
        body.addView(searchBox, mlp(MP, theme.dp(40), 0, 0, 0, theme.dp(SkinPageMetrics.G2_DP)));
        noMatchView = new PageShellKit.EmptyState(ctx, theme, "ic_search", NativeTheme.t("没有匹配项"), "");
        noMatchView.setVisibility(GONE);
        body.addView(noMatchView, new LinearLayout.LayoutParams(MP, WC));

        cmdGrid = new GridBox(ctx, theme.dp(155), 2, theme.dp(8));
        for (int i = 0; i < 6; i++) {
            LinearLayout sec = new LinearLayout(ctx);
            sec.setOrientation(LinearLayout.VERTICAL); sec.setClipChildren(false); sec.setClipToPadding(false);
            PageShellKit.SectionHeader hdr = new PageShellKit.SectionHeader(ctx, theme, SEC_ICONS[i], iconTone(i, theme), "", null);
            sec.addView(hdr);
            if (i == IDX_CMD) sec.addView(cmdGrid, new LinearLayout.LayoutParams(MP, WC));
            else { cardLists[i] = new PageShellKit.CardList(ctx, theme); sec.addView(cardLists[i], new LinearLayout.LayoutParams(MP, WC)); }
            sections[i] = sec; headers[i] = hdr;
            body.addView(sec, new LinearLayout.LayoutParams(MP, WC));
        }
        headers[IDX_MCP].setOnClickListener(v -> { if (host != null) host.openPage("ext", "mcp"); });
        syncStaticCopy(); applyTheme(theme);
    }

    @Override public String pageId() { return "caps"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true; pendingSub = sub == null ? "" : sub.trim(); updateHeader(); loadAll(false);
    }
    @Override public void onLeave() { visible = false; mainHandler.removeCallbacks(searchTask); loadGen.incrementAndGet(); mcp.cancelInFlight(); }
    @Override public void onResume() { if (visible && !destroyed) loadAll(false); }
    @Override public void onStreamEvent(NativeStreamEvent event) {
        if (!visible || destroyed || event == null) return;
        if (event instanceof NativeStreamEvent.CapsUpdated) loadAll(true);
        else if (event instanceof NativeStreamEvent.PermModeChanged) loadAll(false);
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        pageWrap.applyTheme(next);
        leadTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, next.uiSp(13f));
        leadTv.setTypeface(next.uiTypeface); leadTv.setTextColor(next.fgMuted); leadTv.setLineSpacing(next.dpF(3f), 1f);
        errBanner.applyTheme(next); searchBox.applyTheme(next); noMatchView.applyTheme(next);
        tilesGrid.configure(next.dp(104), 6, next.dp(10)); cmdGrid.configure(next.dp(155), 2, next.dp(8));
        for (int i = 0; i < 6; i++) {
            tiles[i].applyTheme(next); headers[i].setIcon(SEC_ICONS[i], iconTone(i, next)); headers[i].applyTheme(next);
            if (cardLists[i] != null) cardLists[i].applyTheme(next);
        }
        renderAll();
    }
    @Override public void setInsets(int left, int top, int right, int bottom) {
        int l = Math.max(0, left), t = Math.max(0, top), r = Math.max(0, right), b = Math.max(0, bottom);
        if (insetL == l && insetT == t && insetR == r && insetB == b) return;
        insetL = l; insetT = t; insetR = r; insetB = b;
        scrollView.setPadding(insetL, insetT, insetR, 0); pageWrap.setBottomInset(insetB);
    }
    @Override public void onLanguageChanged() { if (!destroyed) { syncStaticCopy(); if (visible) updateHeader(); renderAll(); } }
    @Override public void destroy() {
        destroyed = true; visible = false; loadGen.incrementAndGet(); mcp.cancelInFlight();
        mainHandler.removeCallbacksAndMessages(null); io.shutdownNow();
    }

    private int iconTone(int idx, NativeTheme t) { return idx == IDX_TOOL ? t.tokens.toolColor : (idx == IDX_MCP ? t.okColor : t.accent); }

    private void syncStaticCopy() {
        leadTv.setText(NativeTheme.isCodex() ? NativeTheme.t("当前 Codex 可用的斜杠命令、工具、技能与扩展。点斜杠命令插进输入框；工具的「允许 / 询问 / 拒绝」跟着权限模式和规则走。") : NativeTheme.t("当前 Antigravity 可用的斜杠命令、工具、技能与扩展。点斜杠命令插进输入框；工具的「允许 / 询问 / 拒绝」跟着权限模式和规则走。"));
        searchBox.setHint(NativeTheme.t("搜命令、工具、技能…"));
        noMatchView.setContent("ic_search", NativeTheme.t("没有匹配项"), "");
        for (int i = 0; i < 6; i++) { String l = NativeTheme.t(SEC_TITLES[i]); tiles[i].setLabel(l); headers[i].setTitle(l); }
        headers[IDX_TOOL].setAction(NativeTheme.t("编辑规则"), () -> { if (host != null) host.openSettings("claude"); });
        headers[IDX_SKILL].setAction(NativeTheme.t("扩展"), () -> { if (host != null) host.openPage("ext", "skill"); });
        headers[IDX_MCP].setSubtitle(NativeTheme.t("装卸在 扩展 → MCP"));
        headers[IDX_MCP].setAction(NativeTheme.t("查询 MCP"), this::queryMcpStatus);
        headers[IDX_PLUGIN].setAction(NativeTheme.t("扩展"), () -> { if (host != null) host.openPage("ext", "plugin"); });
    }

    private void updateHeader() {
        if (!visible || destroyed || host == null) return;
        List<String> parts = new ArrayList<>(3);
        String ver = capsData == null ? "" : capsData.version();
        parts.add(ver.isEmpty() ? (NativeTheme.isCodex() ? "Codex" : "Antigravity") : ((NativeTheme.isCodex() ? "Codex " : "Antigravity ") + ver));
        if (capsData != null && !capsData.tier().isEmpty()) parts.add(capsData.tier());
        parts.add(NativeTheme.t("当前可用的能力"));
        host.setPageHeader("caps", NativeTheme.t("能力"), String.join(" · ", parts));
    }

    private void loadAll(boolean resetMcp) {
        if (destroyed) return;
        final int gen = loadGen.incrementAndGet();
        final Context appCtx = getContext().getApplicationContext();
        try {
            io.execute(() -> {
                NativePagesClient.CapsPermBundle bundle = NativePagesClient.fetchCapabilitiesAndPerm(appCtx);
                NativePagesClient.CapsResult cr = bundle.caps();
                NativePagesClient.PermStateResult pr = bundle.perm();
                mainHandler.post(() -> {
                    if (destroyed || gen != loadGen.get()) return;
                    boolean accepted = cr.ok() && cr.data() != null;
                    if (accepted) { capsData = cr.data(); capsErr = ""; }
                    else capsErr = cr.error() == null || cr.error().isEmpty() ? "?" : cr.error();
                    mcp.onCapsLoaded(accepted, resetMcp);
                    permState = CapsModels.mergePermState(capsData, pr.ok() ? pr.permState() : null);
                    updateHeader(); renderAll();
                    if (visible && !pendingSub.isEmpty()) { String target = pendingSub; pendingSub = ""; post(() -> { if (visible && !destroyed) scrollToSectionKey(target); }); }
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ }
    }

    private void queryMcpStatus() {
        if (destroyed) return;
        final int gen = mcp.beginQuery();
        if (gen < 0) return;
        renderSections();
        final Context appCtx = getContext().getApplicationContext();
        try {
            io.execute(() -> {
                NativePagesClient.McpStatusResult res = NativePagesClient.fetchMcpListStatus(appCtx);
                mainHandler.post(() -> {
                    if (!destroyed && mcp.applyQueryResult(gen, res.ok(), res.servers(), res.error())) { renderTiles(); renderSections(); }
                });
            });
        } catch (RejectedExecutionException ignored) { /* 页面销毁后 executor 已关闭 */ mcp.cancelInFlight(); }
    }

    private CapsModels.CapsData effectiveCaps() { return capsData != null ? capsData : CapsModels.CapsData.EMPTY; }
    private void renderAll() { renderBanner(); renderTiles(); renderSections(); }

    private void renderBanner() {
        if (capsErr.isEmpty()) { errBanner.setVisibility(GONE); return; }
        boolean firstFail = capsData == null;
        errBanner.setVisibility(VISIBLE);
        errBanner.setBanner(firstFail ? "err" : "warn", firstFail
            ? NativeTheme.f("能力清单读取失败：{0}", capsErr) : NativeTheme.f("刷新失败，显示的是上次读到的清单：{0}", capsErr));
        errBanner.setAction(NativeTheme.t("重试"), () -> loadAll(true));
    }

    private void renderTiles() {
        if (capsData == null && !capsErr.isEmpty()) { tilesGrid.setVisibility(GONE); return; }
        tilesGrid.setVisibility(VISIBLE);
        CapsModels.CapsData c = effectiveCaps();
        List<CapsModels.McpServer> mcpList = mcp.checked() != null ? mcp.checked() : c.mcpServers();
        int mcpOk = 0;
        for (CapsModels.McpServer m : mcpList) if (m.isHealthy()) mcpOk++;
        tiles[IDX_CMD].setValue(String.valueOf(c.slashCommands().size()));
        tiles[IDX_TOOL].setValue(String.valueOf(c.tools().size()));
        tiles[IDX_SKILL].setValue(String.valueOf(c.skills().size()));
        tiles[IDX_AGENT].setValue(String.valueOf(c.agents().size()));
        tiles[IDX_MCP].setValue(!mcpList.isEmpty() && mcpOk < mcpList.size() ? (mcpOk + "/" + mcpList.size()) : String.valueOf(mcpList.size()));
        tiles[IDX_PLUGIN].setValue(String.valueOf(c.plugins().size()));
    }

    private void renderSections() {
        CapsModels.CapsData view = CapsModels.filterCapabilities(effectiveCaps(), searchQuery);
        boolean filtering = !searchQuery.trim().isEmpty();
        headers[IDX_TOOL].setSubtitle(NativeTheme.f("权限模式：{0} · 规则 {1} 条",
            NativeTheme.t(CapsModels.modeLabelKey(permState.permissionMode())), permState.rules().totalCount()));

        sections[IDX_CMD].setVisibility(filtering && view.slashCommands().isEmpty() ? GONE : VISIBLE);
        renderCmdCards(view.slashCommands());

        sections[IDX_TOOL].setVisibility(filtering && view.tools().isEmpty() ? GONE : VISIBLE);
        cardLists[IDX_TOOL].clearRows();
        if (view.tools().isEmpty()) cardLists[IDX_TOOL].addRow(makeEmptyRow());
        else for (String tool : view.tools()) cardLists[IDX_TOOL].addRow(makeToolRow(tool));

        renderSimpleSection(IDX_SKILL, view.skills(), filtering);
        renderSimpleSection(IDX_AGENT, view.agents(), filtering);
        List<CapsModels.McpServer> mcpList = filteredMcpList(view.mcpServers());
        sections[IDX_MCP].setVisibility(filtering && !mcp.checking() && mcp.err().isEmpty() && mcpList.isEmpty() ? GONE : VISIBLE);
        renderMcpSection(mcpList);
        renderSimpleSection(IDX_PLUGIN, view.plugins(), filtering);

        boolean anyVisible = false;
        for (LinearLayout sec : sections) if (sec.getVisibility() == VISIBLE) { anyVisible = true; break; }
        noMatchView.setVisibility(filtering && !anyVisible ? VISIBLE : GONE);
    }

    private List<CapsModels.McpServer> filteredMcpList(List<CapsModels.McpServer> fallback) {
        return mcp.checked() == null ? fallback : CapsModels.filterMcpServers(mcp.checked(), searchQuery);
    }

    private void renderMcpSection(List<CapsModels.McpServer> src) {
        PageShellKit.CardList list = cardLists[IDX_MCP];
        list.clearRows();
        if (mcp.checking()) { list.addRow(makeNoticeRow(NativeTheme.t("查询中…"))); return; }
        if (!mcp.err().isEmpty()) { list.addRow(makeNoticeRow(NativeTheme.f("查询失败：{0}", mcp.err()))); return; }
        if (src.isEmpty()) { list.addRow(makeNoticeRow(NativeTheme.t(mcp.checked() != null ? "(无 MCP 服务器)" : "（暂无数据，先发一条消息即可从 CLI 获取）"))); return; }
        for (int i = 0, lim = Math.min(MAX_MCP_ROWS, src.size()); i < lim; i++) list.addRow(makeMcpRow(src.get(i)));
    }

    private void renderSimpleSection(int idx, List<String> items, boolean filtering) {
        sections[idx].setVisibility(filtering && items.isEmpty() ? GONE : VISIBLE);
        PageShellKit.CardList list = cardLists[idx]; list.clearRows();
        if (items.isEmpty()) list.addRow(makeEmptyRow());
        else for (String s : items) list.addRow(makeMonoRow(s, null));
    }

    private void renderCmdCards(List<CapsModels.SlashCommand> cmds) {
        cmdGrid.removeAllViews();
        Context ctx = getContext();
        if (cmds.isEmpty()) {
            PageShellKit.CardList emptyCard = new PageShellKit.CardList(ctx, theme);
            emptyCard.addRow(makeEmptyRow()); cmdGrid.addView(emptyCard); return;
        }
        for (CapsModels.SlashCommand cmd : cmds) {
            String clean = CapsModels.stripLeadingSlash(cmd.name()); if (clean.isEmpty()) continue;
            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(LinearLayout.VERTICAL); card.setClickable(true); card.setFocusable(true); card.setStateListAnimator(null);
            PageShellKit.applyCardChrome(card, theme, new GradientDrawable(), 11, 8);
            String slash = "/" + clean;
            TextView nameTv = makeTv(ctx, theme, 13f, true, theme.accent, 1);
            nameTv.setTypeface(theme.monoTypeface); nameTv.setText(slash);
            card.addView(nameTv, new LinearLayout.LayoutParams(MP, WC));
            String desc = cmd.desc().isEmpty() ? "" : NativeTheme.t(cmd.desc());
            if (!desc.isEmpty()) { TextView descTv = makeTv(ctx, theme, 12f, false, theme.tokens.fg3Decor, 2); descTv.setText(desc); card.addView(descTv, mlp(MP, WC, 0, theme.dp(3), 0, 0)); }
            card.setOnClickListener(v -> { if (host != null) host.insertDraft(slash); });
            cmdGrid.addView(card);
        }
    }

    private View makeToolRow(String tool) {
        String v = CapsModels.toolPerm(tool, permState);
        String kind = "allow".equals(v) ? "ok" : ("deny".equals(v) ? "err" : ("rule".equals(v) ? "acc" : "neutral"));
        String label = NativeTheme.t("allow".equals(v) ? "允许" : ("deny".equals(v) ? "拒绝" : ("rule".equals(v) ? "按规则" : "询问")));
        return makeMonoRow(tool, new PageShellKit.StatusPill(getContext(), theme, kind, label, false));
    }

    private View makeMcpRow(CapsModels.McpServer m) {
        String st = m.status(), kind, label;
        if ("connected".equalsIgnoreCase(st)) { kind = "ok"; label = NativeTheme.t("已连接"); }
        else if ("enabled".equalsIgnoreCase(st)) { kind = "ok"; label = NativeTheme.t("已启用"); }
        else if ("disabled".equalsIgnoreCase(st)) { kind = "err"; label = NativeTheme.t("已停用"); }
        else if (m.isAuthNeeded()) { kind = "warn"; label = NativeTheme.t("未登录"); }
        else if (m.isFailed()) { kind = "err"; label = NativeTheme.t("没连上"); }
        else if ("configured".equalsIgnoreCase(st)) { kind = "neutral"; label = NativeTheme.t("已配置"); }
        else { kind = "neutral"; label = st.isEmpty() ? "—" : st; }
        return makeMonoRow(m.name(), new PageShellKit.StatusPill(getContext(), theme, kind, label, true));
    }

    private View makeMonoRow(String text, View trailing) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false); row.setPadding(0, theme.dp(10), 0, theme.dp(10));
        TextView tv = makeTv(getContext(), theme, 13f, false, theme.fg, 2);
        tv.setTypeface(theme.monoTypeface); tv.setText(text);
        row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
        if (trailing != null) row.addView(trailing, mlp(WC, WC, theme.dp(8), 0, 0, 0));
        return row;
    }

    private View makeEmptyRow() { return makeNoticeRow(NativeTheme.t("（暂无数据，先发一条消息即可从 CLI 获取）")); }
    private View makeNoticeRow(String msg) {
        TextView tv = makeTv(getContext(), theme, 12.5f, false, theme.tokens.fg3Decor, 0);
        tv.setText(msg); tv.setPadding(0, theme.dp(10), 0, theme.dp(10)); return tv;
    }

    private void scrollToSectionKey(String key) {
        for (int i = 0; i < SEC_KEYS.length; i++) if (SEC_KEYS[i].equals(key)) { scrollToSectionIndex(i); return; }
    }
    private void scrollToSectionIndex(int idx) {
        if (idx < 0 || idx >= sections.length) return;
        View target = sections[idx];
        if (target.getVisibility() != VISIBLE && !searchQuery.isEmpty()) { searchBox.setText(""); post(() -> scrollToView(target)); return; }
        scrollToView(target);
    }
    private void scrollToView(View target) {
        if (destroyed || !visible || target == null || target.getVisibility() != VISIBLE) return;
        int y = 0;
        for (View cur = target; cur != null && cur != scrollView; cur = cur.getParent() instanceof View pv ? pv : null) y += cur.getTop();
        int dst = Math.max(0, y - theme.dp(12));
        if (UiMotion.enabled()) scrollView.smoothScrollTo(0, dst); else scrollView.scrollTo(0, dst);
    }

    private static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col, int maxLines) {
        TextView tv = new TextView(ctx); tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface); tv.setTextColor(col);
        if (maxLines > 0) { tv.setMaxLines(maxLines); tv.setEllipsize(TextUtils.TruncateAt.END); }
        return tv;
    }
    private static LinearLayout.LayoutParams mlp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms); lp.topMargin = mt; lp.setMarginEnd(me); lp.bottomMargin = mb; return lp;
    }

    public static final class McpState {
        private final AtomicInteger gen = new AtomicInteger(0);
        private List<CapsModels.McpServer> checked;
        private String err = "";
        private boolean checking;
        public int beginQuery() { if (checking) return -1; checking = true; err = ""; return gen.incrementAndGet(); }
        public void cancelInFlight() { gen.incrementAndGet(); checking = false; }
        public void onCapsLoaded(boolean accepted, boolean resetMcp) { if (accepted && resetMcp) { gen.incrementAndGet(); checking = false; checked = null; err = ""; } }
        public boolean applyQueryResult(int qGen, boolean ok, List<CapsModels.McpServer> servers, String error) {
            if (qGen != gen.get()) return false;
            checking = false; if (ok) { checked = servers; err = ""; } else err = error == null || error.isEmpty() ? "?" : error; return true;
        }
        public boolean checking() { return checking; }
        public List<CapsModels.McpServer> checked() { return checked; }
        public String err() { return err; }
    }

    private static final class GridBox extends ViewGroup {
        private int minColPx, maxCols, gapPx, cols = 2;
        private int[] rowH = new int[0];
        GridBox(Context ctx, int minColPx, int maxCols, int gapPx) {
            super(ctx); setClipChildren(false); setClipToPadding(false); configure(minColPx, maxCols, gapPx);
        }
        void configure(int minColPx, int maxCols, int gapPx) {
            this.minColPx = Math.max(1, minColPx); this.maxCols = Math.max(1, maxCols); this.gapPx = Math.max(0, gapPx); requestLayout();
        }
        @Override protected void onMeasure(int ws, int hs) {
            int pH = getPaddingLeft() + getPaddingRight(), pV = getPaddingTop() + getPaddingBottom(), vis = 0;
            int avail = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED
                ? getResources().getDisplayMetrics().widthPixels - pH : Math.max(0, MeasureSpec.getSize(ws) - pH);
            for (int i = 0; i < getChildCount(); i++) if (getChildAt(i).getVisibility() != GONE) vis++;
            cols = (vis == 1 && maxCols == 2) ? 1 : Math.max(1, Math.min(maxCols, (avail + gapPx) / Math.max(1, minColPx + gapPx)));
            int cw = Math.max(1, (avail - gapPx * (cols - 1)) / cols), rows = vis == 0 ? 0 : (vis + cols - 1) / cols;
            if (rowH.length < rows) rowH = new int[rows];
            for (int r = 0; r < rows; r++) rowH[r] = 0;
            int idx = 0, cwS = MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), chS = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i); if (ch.getVisibility() == GONE) continue;
                ch.measure(cwS, chS); int r = idx++ / cols; if (ch.getMeasuredHeight() > rowH[r]) rowH[r] = ch.getMeasuredHeight();
            }
            idx = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i); if (ch.getVisibility() == GONE) continue;
                int rh = rowH[idx++ / cols]; if (ch.getMeasuredHeight() != rh) ch.measure(cwS, MeasureSpec.makeMeasureSpec(rh, MeasureSpec.EXACTLY));
            }
            int totH = pV; for (int r = 0; r < rows; r++) totH += rowH[r] + (r > 0 ? gapPx : 0);
            setMeasuredDimension(resolveSize(avail + pH, ws), resolveSize(totH, hs));
        }
        @Override protected void onLayout(boolean chg, int l, int t, int r, int b) {
            int pl = getPaddingLeft(), pr = getPaddingRight(), y = getPaddingTop(), idx = 0;
            int avail = Math.max(0, (r - l) - pl - pr), cw = Math.max(1, (avail - gapPx * (cols - 1)) / cols);
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i); if (ch.getVisibility() == GONE) continue;
                int row = idx / cols, col = idx++ % cols;
                if (col == 0 && row > 0) y += rowH[row - 1] + gapPx;
                int x = rtl ? ((r - l) - pr - (col + 1) * cw - col * gapPx) : (pl + col * (cw + gapPx));
                ch.layout(x, y, x + cw, y + rowH[row]);
            }
        }
    }
}
