package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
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
import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.net.NativeExtClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** 原生「扩展」整页（模块 / 组件 + GitHub 设备码 / 插件 / 指令 / 技能 / MCP；统一协调轮询暂停与销毁）。 */
public final class ExtPageView extends FrameLayout implements CenterPageView {
    static final int MP = ExtPageHelper.MP;
    static final int WC = ExtPageHelper.WC;
    private static final String[] SEC_IDS = { "mod", "comp", "gh", "plugin", "ucmd", "skill", "mcp" };

    final Context appCtx;
    final CenterPageHost host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> {
        Thread th = new Thread(r, "hachineo-ext-page");
        th.setDaemon(true);
        return th;
    });
    private final Map<String, Runnable> polls = new HashMap<>();
    private final PageShellKit.SubnavStrip subnav;
    private final View topDivider;
    private final SpyScrollView scrollView;
    private final PageShellKit.PageWrap pageWrap;
    private final LinearLayout storageBox, skillRoot;
    private final GradientDrawable storageBg = new GradientDrawable();
    private final PageShellKit.BarStrip storageBar;
    private final ExtPageHelper.WrapRow storageLegend;
    private final TextView nextTurnTip;
    private final PageShellKit.SectionHeader skillHeader;
    private final PageShellKit.FilterChipStrip skillFilterStrip;
    private final PageShellKit.CardList skillList;
    private final ExtModulesComponentsSection modCompSec;
    private final ExtPluginsSkillsHelper.PluginsSection pluginsSec;
    private final ExtMcpCmdsSection mcpCmdsSec;
    private final View[] secViews = new View[7];
    private final int[] secTops = new int[7];
    private final Set<String> skillBusy = new HashSet<>();
    NativeTheme theme;
    boolean visible, destroyed, paused;
    private boolean layoutHooked, skillImporting, winVisible = true;
    private int insetL, insetT, insetR, insetB, skillSeq;
    private String activeSubId = "", pinSubId = "", pendingSub = "";
    private String skillFilter = "", skillErr = "", skillRev = "";
    private List<ExtCoreModels.SkillItem> skills = List.of();
    private List<PageShellKit.SubnavStrip.TabSpec> lastTabs = List.of();
    private List<PageShellKit.FilterChipStrip.ChipSpec> lastSkillChips = List.of();
    private FormControlsKit.GoldenDialog activeDialog;

    private final View.OnLayoutChangeListener postLayoutHook = (v, l, t, r, b, ol, ot, or, ob) -> onPostLayout(v);

    private void onPostLayout(View v) {
        if (destroyed || !layoutHooked) return;
        v.removeOnLayoutChangeListener(postLayoutHook);
        layoutHooked = false;
        if (visible && !pendingSub.isEmpty() && isAnchorVisible(pendingSub)) {
            String target = pendingSub;
            pendingSub = "";
            scrollToAnchor(target, false);
        } else {
            updateScrollSpy();
        }
    }

    private final class SpyScrollView extends ScrollView {
        SpyScrollView(Context ctx) { super(ctx); }

        private void clearPin(MotionEvent ev) {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                pinSubId = "";
                pendingSub = "";
            }
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent ev) { clearPin(ev); return super.onInterceptTouchEvent(ev); }
        @Override public boolean onTouchEvent(MotionEvent ev) { clearPin(ev); return super.onTouchEvent(ev); }
    }

    public ExtPageView(Context ctx, NativeTheme initialTheme, CenterPageHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.host = host;
        this.theme = initialTheme != null ? initialTheme : NativeTheme.defaultTheme(ctx);

        LinearLayout rootCol = ExtPageHelper.vBox(ctx);
        addView(rootCol, new LayoutParams(MP, MP));
        subnav = new PageShellKit.SubnavStrip(ctx, theme);
        subnav.setMaxContentWidthDp(SkinPageMetrics.PAGE_MAX_W_WIDE_DP);
        subnav.setOnSelect(id -> { pendingSub = ""; scrollToAnchor(id, true); });
        rootCol.addView(subnav, new LinearLayout.LayoutParams(MP, WC));
        topDivider = new View(ctx);
        rootCol.addView(topDivider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
        scrollView = new SpyScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setClipToPadding(false);
        scrollView.setOnScrollChangeListener((v, sx, sy, osx, osy) -> updateScrollSpy());
        pageWrap = new PageShellKit.PageWrap(ctx, theme, SkinPageMetrics.PAGE_MAX_W_WIDE_DP);
        scrollView.addView(pageWrap, new FrameLayout.LayoutParams(MP, WC));
        rootCol.addView(scrollView, new LinearLayout.LayoutParams(MP, 0, 1f));

        LinearLayout body = pageWrap.content();
        storageBox = ExtPageHelper.vBox(ctx);
        storageBox.setVisibility(GONE);
        storageBar = new PageShellKit.BarStrip(ctx);
        storageBox.addView(storageBar, new LinearLayout.LayoutParams(MP, theme.dp(8)));
        storageLegend = new ExtPageHelper.WrapRow(ctx, theme.dp(14), theme.dp(4));
        storageLegend.setPushLastToEnd(true);
        storageBox.addView(storageLegend, ExtPageHelper.llp(MP, WC, 0, theme.dp(8), 0, 0));
        body.addView(storageBox, ExtPageHelper.llp(MP, WC, 0, 0, 0, theme.dp(8)));

        modCompSec = new ExtModulesComponentsSection(ctx, theme, this);
        body.addView(modCompSec.modulesRoot(), new LinearLayout.LayoutParams(MP, WC));
        body.addView(modCompSec.componentsRoot(), new LinearLayout.LayoutParams(MP, WC));
        body.addView(modCompSec.ghStandaloneRoot(), new LinearLayout.LayoutParams(MP, WC));
        nextTurnTip = ExtPageHelper.tv(ctx, theme, 12.5f, false, theme.tokens.fg3Decor, "");
        body.addView(nextTurnTip, ExtPageHelper.llp(MP, WC, theme.dp(2), theme.dp(14), 0, 0));

        pluginsSec = new ExtPluginsSkillsHelper.PluginsSection(ctx, theme, this);
        body.addView(pluginsSec.root(), new LinearLayout.LayoutParams(MP, WC));

        mcpCmdsSec = new ExtMcpCmdsSection(ctx, theme, this);
        body.addView(mcpCmdsSec.commandsRoot(), new LinearLayout.LayoutParams(MP, WC));

        skillRoot = ExtPageHelper.vBox(ctx);
        skillHeader = new PageShellKit.SectionHeader(ctx, theme, "ic_spark", 0xFF3D7A2A, "", null);
        skillFilterStrip = new PageShellKit.FilterChipStrip(ctx, theme);
        skillFilterStrip.setVisibility(GONE);
        skillFilterStrip.setOnSelect(id -> { skillFilter = id; renderSkills(); });
        skillList = new PageShellKit.CardList(ctx, theme);
        skillRoot.addView(skillHeader);
        skillRoot.addView(skillFilterStrip, ExtPageHelper.llp(MP, WC, 0, 0, 0, theme.dp(10)));
        skillRoot.addView(skillList, new LinearLayout.LayoutParams(MP, WC));
        body.addView(skillRoot, new LinearLayout.LayoutParams(MP, WC));
        body.addView(mcpCmdsSec.mcpRoot(), new LinearLayout.LayoutParams(MP, WC));

        secViews[0] = modCompSec.modulesRoot();
        secViews[1] = modCompSec.componentsRoot();
        secViews[2] = modCompSec.ghStandaloneRoot();
        secViews[3] = pluginsSec.root();
        secViews[4] = mcpCmdsSec.commandsRoot();
        secViews[5] = skillRoot;
        secViews[6] = mcpCmdsSec.mcpRoot();
        syncStaticCopy();
        applyTheme(theme);
    }

    @Override public String pageId() { return "ext"; }
    @Override public View asView() { return this; }

    @Override public boolean onBackPressed() {
        if (mcpCmdsSec.onBackPressed()) return true;
        if (activeDialog != null && activeDialog.isShowing()) {
            dismissDialog();
            return true;
        }
        return false;
    }

    @Override public void onPause() { paused = true; cancelAllPolls(); }
    @Override public void onResume() { paused = false; if (visible && !destroyed) loadAll(); }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        winVisible = (visibility == VISIBLE);
        if (!winVisible) cancelAllPolls();
        else if (visible && !destroyed && !paused) modCompSec.resumeActivePolls();
    }

    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true; paused = false;
        pendingSub = ExtPageHelper.normalizeAnchor(sub);
        syncSummaryAndChrome(); loadAll();
    }

    @Override public void onLeave() {
        visible = false; paused = false; pendingSub = "";
        cancelAllPolls(); skillSeq++;
        pluginsSec.onLeave(); modCompSec.onLeave(); mcpCmdsSec.onLeave();
        dismissDialog();
    }

    @Override public void applyTheme(NativeTheme next) {
        if (destroyed || next == null) return;
        theme = next;
        setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        subnav.applyTheme(next);
        topDivider.setBackgroundColor(next.divider);
        ViewGroup.LayoutParams dlp = topDivider.getLayoutParams();
        if (dlp != null) dlp.height = next.borderPx(1f);
        pageWrap.applyTheme(next);
        PageShellKit.applyCardChrome(storageBox, next, storageBg, 14, 12);
        ExtPageHelper.styleTv(nextTurnTip, next, 12.5f, false, next.tokens.fg3Decor);
        skillHeader.setIcon("ic_spark", 0xFF3D7A2A); skillHeader.applyTheme(next);
        skillFilterStrip.applyTheme(next); skillList.applyTheme(next);
        pluginsSec.applyTheme(next); modCompSec.applyTheme(next); mcpCmdsSec.applyTheme(next);
        renderSkills(); syncSummaryAndChrome();
    }

    @Override public void setInsets(int l, int t, int r, int b) {
        l = Math.max(0, l); t = Math.max(0, t); r = Math.max(0, r); b = Math.max(0, b);
        if (insetL == l && insetT == t && insetR == r && insetB == b) return;
        insetL = l; insetT = t; insetR = r; insetB = b;
        subnav.setPadding(insetL, insetT, insetR, 0);
        scrollView.setPadding(insetL, 0, insetR, 0);
        pageWrap.setBottomInset(insetB);
    }

    @Override public void onLanguageChanged() {
        if (destroyed) return;
        syncStaticCopy();
        modCompSec.onLanguageChanged();
        mcpCmdsSec.onLanguageChanged();
        pluginsSec.render();
        renderSkills();
        syncSummaryAndChrome();
    }

    @Override public void destroy() {
        destroyed = true; visible = false; cancelAllPolls(); skillSeq++;
        pluginsSec.onLeave(); modCompSec.onLeave(); mcpCmdsSec.onLeave();
        if (layoutHooked) { pageWrap.content().removeOnLayoutChangeListener(postLayoutHook); layoutHooked = false; }
        dismissDialog(); ui.removeCallbacksAndMessages(null); io.shutdownNow();
    }

    private void loadAll() { modCompSec.loadAllOnEnter(); pluginsSec.load(); loadSkills(); mcpCmdsSec.loadAllOnEnter(); }

    private void syncStaticCopy() {
        nextTurnTip.setText(NativeTheme.t("修改自下条消息生效。"));
        pluginsSec.syncStaticCopy();
        skillHeader.setTitle(NativeTheme.t("技能"));
        skillHeader.setAction(NativeTheme.t("从 zip 安装技能"), this::startImportSkills);
    }

    void loadSkills() {
        if (!visible || destroyed) return;
        final int seq = ++skillSeq;
        runIo(() -> {
            NativeExtClient.SkillsResult r = NativeExtClient.fetchSkills(appCtx);
            postUi(() -> {
                if (seq != skillSeq || !visible) return;
                if (!r.ok()) {
                    if (!skills.isEmpty()) toast(NativeTheme.f("技能列表读取失败：{0}", r.error()));
                    else { skillErr = r.error(); renderSkills(); }
                    return;
                }
                skillErr = ""; skills = r.items(); skillRev = r.revision();
                renderSkills(); syncSummaryAndChrome();
            });
        }, null);
    }

    private void renderSkills() {
        skillList.clearRows();
        Context ctx = getContext();
        if (!skillErr.isEmpty() && skills.isEmpty()) {
            skillList.addRow(ExtPageHelper.makeErrRow(ctx, theme, NativeTheme.f("技能列表读取失败：{0}", skillErr), this::loadSkills));
            skillFilterStrip.setVisibility(GONE);
            return;
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = ExtPageHelper.buildSkillFilterSpecs(skills);
        skillFilter = ExtPageHelper.applyFilterChips(skillFilterStrip, specs, lastSkillChips, skillFilter);
        if (specs.size() > 2 || !skillFilter.isEmpty()) lastSkillChips = List.copyOf(specs);
        int shown = ExtPluginsSkillsHelper.renderSkillRows(
            ctx, theme, skillList, skills, skillFilter, skillBusy, isZh(),
            new ExtPluginsSkillsHelper.SkillRowActions() {
                @Override public void onPickMode(ExtCoreModels.SkillItem s) {
                    showDialog(ExtPluginsSkillsHelper.buildSkillModeDialog(getContext(), theme, s, m -> runSkillOp(s.dir(), m)));
                }
                @Override public void onDelete(ExtCoreModels.SkillItem s) {
                    showConfirm(NativeTheme.t("删除"), NativeTheme.f("删除技能 {0}？文件夹会被整个删掉。", s.dir()),
                        NativeTheme.t("删除"), "danger", () -> runSkillOp(s.dir(), null));
                }
            });
        if (shown == 0) {
            ExtPageHelper.addNoticeRow(skillList, ctx, theme, NativeTheme.isCodex()
                ? NativeTheme.t("~/.codex/skills 和 ~/.agents/skills 里还没有技能，可点右上角从 zip 安装。")
                : NativeTheme.t("~/.claude/skills 里还没有技能。插件也可能自带技能。"));
        }
    }

    private void runSkillOp(String dir, String nextModeOrNull) {
        if (!skillBusy.add(dir)) return;
        renderSkills();
        final String expRev = skillRev;
        runIo(() -> {
            NativeExtClient.OpResult r = nextModeOrNull != null
                ? NativeExtClient.setSkillMode(appCtx, dir, nextModeOrNull, expRev)
                : NativeExtClient.deleteSkill(appCtx, dir);
            postUi(() -> {
                skillBusy.remove(dir);
                if (!r.currentRevision().isEmpty()) skillRev = r.currentRevision();
                if (r.ok()) {
                    toast(nextModeOrNull != null ? NativeTheme.t("下一轮对话起生效") : NativeTheme.t("完成"));
                    onMutated(nextModeOrNull != null ? "/api/ext/skills/mode" : "/api/ext/skills/delete");
                } else {
                    toast(r.conflict() ? NativeTheme.t("配置已在别处修改，已刷新列表，请重新操作") : NativeTheme.f("失败：{0}", r.message()));
                }
                loadSkills();
            });
        }, () -> { skillBusy.remove(dir); renderSkills(); });
    }

    private void startImportSkills() {
        if (host == null) return;
        if (skillImporting) { toast(NativeTheme.t("上一个导入还没完，等它结束再导")); return; }
        host.pickFiles("*/*", true, uris -> {
            if (destroyed || skillImporting || uris == null || uris.length == 0) return;
            skillImporting = true;
            toast(NativeTheme.t("正在导入…"));
            runIo(() -> {
                ExtPluginsSkillsHelper.ImportSummary res = ExtPluginsSkillsHelper.importSkillUris(appCtx, uris);
                postUi(() -> {
                    skillImporting = false;
                    String msg = ExtPluginsSkillsHelper.formatImportToast(res);
                    if (!msg.isEmpty()) toast(msg);
                    if (!res.okDirs().isEmpty()) onMutated("/api/ext/skills/import");
                    loadSkills();
                });
            }, () -> skillImporting = false);
        });
    }

    void syncSummaryAndChrome() {
        ExtPluginsSkillsHelper.syncStorageBar(getContext(), theme, storageBox, storageBar, storageLegend, modCompSec.storageSummary());
        List<PageShellKit.SubnavStrip.TabSpec> tabs = ExtPluginsSkillsHelper.buildSubnavTabs(
            modCompSec, mcpCmdsSec, pluginsSec.count(), skills.size());
        if (!tabs.equals(lastTabs)) { lastTabs = List.copyOf(tabs); subnav.setTabs(lastTabs); }
        if (visible && host != null) {
            StringBuilder sub = new StringBuilder();
            if (modCompSec.modulesCount() > 0) sub.append(NativeTheme.f("{0} 个模块", modCompSec.modulesCount()));
            if (modCompSec.componentsCount() > 0) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(NativeTheme.f("{0} 个组件", modCompSec.componentsCount()));
            }
            host.setPageHeader("ext", NativeTheme.t("扩展"), sub.toString());
        }
        if (visible && !pendingSub.isEmpty() && isAnchorVisible(pendingSub)) schedulePostLayout();
        else updateScrollSpy();
    }

    private void schedulePostLayout() {
        if (!layoutHooked) { layoutHooked = true; pageWrap.content().addOnLayoutChangeListener(postLayoutHook); }
        pageWrap.content().requestLayout();
    }

    private void updateScrollSpy() {
        if (destroyed || !pageWrap.content().isLaidOut()) return;
        String nextId = ExtPluginsSkillsHelper.computeNextActiveAnchor(
            theme, scrollView, pageWrap, secViews, secTops, SEC_IDS, pinSubId);
        if (!nextId.isEmpty() && !nextId.equals(activeSubId)) { activeSubId = nextId; subnav.setActive(nextId); }
    }

    private void scrollToAnchor(String raw, boolean smooth) {
        String id = ExtPageHelper.normalizeAnchor(raw);
        int idx = anchorIndex(id);
        if (idx < 0 || secViews[idx].getVisibility() != VISIBLE) return;
        pinSubId = id; activeSubId = ""; updateScrollSpy();
        int y = Math.max(0, secViews[idx].getTop() - theme.dp(8));
        if (smooth && UiMotion.enabled()) scrollView.smoothScrollTo(0, y);
        else scrollView.scrollTo(0, y);
    }

    private static int anchorIndex(String id) {
        for (int i = 0; i < SEC_IDS.length; i++) if (SEC_IDS[i].equals(id)) return i;
        return -1;
    }

    private boolean isAnchorVisible(String id) { int idx = anchorIndex(id); return idx >= 0 && secViews[idx].getVisibility() == VISIBLE; }
    boolean isZh() { return ExtCoreModels.isZhLang(NativeHostBridge.lang()); }
    void toast(String msg) { if (host != null && msg != null && !msg.isEmpty()) host.toast(msg); }
    void onMutated(String p) { if (host != null) host.onDataMutated(p); }
    void postUi(Runnable r) { ui.post(() -> { if (!destroyed) r.run(); }); }

    void runIo(Runnable r, Runnable onReject) {
        if (destroyed || io.isShutdown()) { if (onReject != null) onReject.run(); return; }
        try { io.execute(r); } catch (RejectedExecutionException ignored) { /* 页面已销毁 */ if (onReject != null) onReject.run(); }
    }

    void schedulePoll(String key, long delayMs, Runnable task) {
        cancelPoll(key);
        if (!visible || destroyed || paused || !winVisible || delayMs <= 0L) return;
        Runnable w = () -> { polls.remove(key); if (visible && !destroyed && !paused && winVisible) task.run(); };
        polls.put(key, w); ui.postDelayed(w, delayMs);
    }

    boolean hasPoll(String key) { return polls.containsKey(key); }
    void cancelPoll(String key) { Runnable prev = polls.remove(key); if (prev != null) ui.removeCallbacks(prev); }
    private void cancelAllPolls() { for (Runnable r : polls.values()) ui.removeCallbacks(r); polls.clear(); }

    void showDialog(FormControlsKit.GoldenDialog d) {
        dismissDialog(); activeDialog = d;
        d.setOnDismiss(() -> { if (activeDialog == d) activeDialog = null; });
        d.show();
    }

    private void dismissDialog() {
        FormControlsKit.GoldenDialog d = activeDialog; activeDialog = null;
        if (d != null) {
            try { if (d.isShowing()) d.dismiss(); } catch (IllegalArgumentException ignored) { /* teardown */ }
        }
    }

    void showConfirm(String title, String message, String okLabel, String variant, Runnable onOk) {
        FormControlsKit.GoldenDialog d = FormControlsKit.GoldenDialog.compact(getContext(), theme, title);
        TextView msg = ExtPageHelper.tv(getContext(), theme, 14f, false, theme.fgSub, message);
        msg.setLineSpacing(theme.dpF(3f), 1f);
        d.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        d.addFooterButton(NativeTheme.t("取消"), "ghost", d::dismiss);
        d.addFooterButton(okLabel, variant, () -> { d.dismiss(); if (onOk != null) onOk.run(); });
        showDialog(d);
    }
}
