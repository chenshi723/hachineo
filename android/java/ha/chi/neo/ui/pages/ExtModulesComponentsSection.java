package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.model.ExtLifecyclePolicy;
import ha.chi.neo.ui.net.NativeExtClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiColorTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 扩展页「工具包模块」「可选组件」与「GitHub CLI 设备码认证」分区（≤ 450 行）。 */
final class ExtModulesComponentsSection {
    private static final int MP = ExtPageHelper.MP, WC = ExtPageHelper.WC;

    private final ExtPageView page;
    private final LinearLayout modRoot, compRoot, compListBox;
    private final PageShellKit.SectionHeader modHeader, compHeader;
    private final PageShellKit.CardList modList;
    private final PageShellKit.FilterChipStrip compFilterStrip;
    private final PageShellKit.BannerView modOffBanner, compWarnBanner;
    private final ExtModulesCompHelper.GhAuthController ghCtrl;
    private final Set<String> modExpanded = new HashSet<>(), compExpanded = new HashSet<>();
    private final Set<String> modBusy = new HashSet<>(), compBusy = new HashSet<>(), compRemoving = new HashSet<>();
    private ExtCoreModels.ModulesResponse modData = ExtCoreModels.ModulesResponse.UNSUPPORTED;
    private ExtCoreModels.ComponentsResponse compData = ExtCoreModels.ComponentsResponse.UNSUPPORTED;
    private final ExtLifecyclePolicy.OffListState modOffState = new ExtLifecyclePolicy.OffListState();
    private final ExtLifecyclePolicy.OffListState compOffState = new ExtLifecyclePolicy.OffListState();
    private List<PageShellKit.FilterChipStrip.ChipSpec> lastCompChips = List.of();
    private String compFilter = "";
    private int modSeq, compSeq, renderEpoch;
    private boolean modHasItems, modMoving, modTouched, compHasItems, compMoving, compTouched;
    private List<Object> lastModKey, lastCompKey;

    ExtModulesComponentsSection(Context ctx, NativeTheme t, ExtPageView page) {
        this.page = page;
        modRoot = ExtPageHelper.vBox(ctx);
        modRoot.setVisibility(View.GONE);
        modHeader = new PageShellKit.SectionHeader(ctx, t, "ic_layers", t.accent, "", "");
        modOffBanner = new PageShellKit.BannerView(ctx, t, "warn", "");
        modOffBanner.setVisibility(View.GONE);
        modList = new PageShellKit.CardList(ctx, t);
        modRoot.addView(modHeader);
        modRoot.addView(modOffBanner, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(8)));
        modRoot.addView(modList, new LinearLayout.LayoutParams(MP, WC));

        compRoot = ExtPageHelper.vBox(ctx);
        compRoot.setVisibility(View.GONE);
        compHeader = new PageShellKit.SectionHeader(ctx, t, "ic_cube", UiColorTokens.CAT_BLUE, "", "");
        compWarnBanner = new PageShellKit.BannerView(ctx, t, "err", "");
        compWarnBanner.setVisibility(View.GONE);
        compFilterStrip = new PageShellKit.FilterChipStrip(ctx, t);
        compFilterStrip.setVisibility(View.GONE);
        compFilterStrip.setOnSelect(id -> {
            compFilter = id == null ? "" : id;
            renderComponents();
        });
        compListBox = ExtPageHelper.vBox(ctx);
        compRoot.addView(compHeader);
        compRoot.addView(compWarnBanner, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(8)));
        compRoot.addView(compFilterStrip, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(10)));
        compRoot.addView(compListBox, new LinearLayout.LayoutParams(MP, WC));

        ghCtrl = new ExtModulesCompHelper.GhAuthController(ctx, t, page);
        syncStaticCopy();
    }

    LinearLayout modulesRoot() { return modRoot; }
    LinearLayout componentsRoot() { return compRoot; }
    LinearLayout ghStandaloneRoot() { return ghCtrl.standaloneRoot(); }
    boolean modulesVisible() { return modRoot.getVisibility() == View.VISIBLE; }
    boolean componentsVisible() { return compRoot.getVisibility() == View.VISIBLE; }
    int modulesCount() { return modData.active() ? modData.items().size() : -1; }
    int componentsCount() { return compData.supported() ? compData.items().size() : -1; }
    ExtCoreModels.StorageSummary storageSummary() { return ExtCoreModels.StorageSummary.compute(modData, compData); }
    void loadAllOnEnter() { loadModules(); loadComponents(60, false); }
    void onLeave() { modSeq++; compSeq++; ghCtrl.onLeave(); }
    void loadGhAuth(boolean force) { ghCtrl.loadAuth(force); }

    void resumeActivePolls() {
        if (!page.visible || page.destroyed) return;
        if (modMoving) page.schedulePoll("mod", ExtCoreModels.MOD_POLL_MS, this::loadModules);
        long cd = ExtCoreModels.nextComponentPollDelayMs(compMoving, false, compData.refreshing());
        if (cd > 0L) page.schedulePoll("comp", cd, () -> loadComponents(0, false));
        ghCtrl.resumePollIfActive();
    }

    void onLanguageChanged() {
        renderEpoch++;
        syncStaticCopy();
        renderModules();
        renderComponents();
        if (!ghCtrl.hasInlineBox()) ghCtrl.renderCard();
    }

    void applyTheme(NativeTheme t) {
        renderEpoch++;
        modHeader.setIcon("ic_layers", t.accent); modHeader.applyTheme(t); modOffBanner.applyTheme(t); modList.applyTheme(t);
        compHeader.setIcon("ic_cube", UiColorTokens.CAT_BLUE); compHeader.applyTheme(t);
        compWarnBanner.applyTheme(t); compFilterStrip.applyTheme(t);
        ghCtrl.applyTheme(t);
        renderModules(); renderComponents();
    }

    private void syncStaticCopy() {
        modHeader.setTitle(NativeTheme.t("工具包模块"));
        modHeader.setSubtitle(NativeTheme.t("开发工具包按用途拆成模块，用得上的才装。基础模块必装；共享运行库跟着用它的模块自动装卸。"));
        compHeader.setTitle(NativeTheme.t("可选组件"));
        compHeader.setSubtitle(NativeTheme.t("体积大的工具不随应用安装；卸载只删组件自己的文件。带盾牌的是在真机上验证过这一版工具包的。"));
        compHeader.setAction(NativeTheme.t("检查更新"), () -> loadComponents(1, true));
    }

    void loadModules() {
        page.cancelPoll("mod");
        if (!page.visible || page.destroyed) return;
        final int seq = ++modSeq;
        page.runIo(() -> {
            NativeExtClient.ModulesResult r = NativeExtClient.fetchModules(page.appCtx);
            page.postUi(() -> {
                if (seq != modSeq || !page.visible) return;
                if (!r.ok() || r.data() == null) {
                    if (modHasItems && modMoving) page.schedulePoll("mod", ExtCoreModels.MOD_POLL_MS, this::loadModules);
                    return;
                }
                if (r.offOk()) modOffState.onSuccess(r.off().mod());
                else modOffState.onFailure(r.offError());
                modData = r.data();
                if (!modData.active()) {
                    modHasItems = false; modMoving = false; lastModKey = null;
                    modRoot.setVisibility(View.GONE);
                    page.syncSummaryAndChrome();
                    return;
                }
                modHasItems = true;
                modRoot.setVisibility(View.VISIBLE);
                renderModules();
                page.syncSummaryAndChrome();
        if (modMoving) page.schedulePoll("mod", ExtCoreModels.MOD_POLL_MS, this::loadModules);
        else if (modTouched) { modTouched = false; loadComponents(0, false); }
            });
        }, null);
    }

    private List<Object> modKey() {
        return List.of(
            modData.active(), modData.snapshot(), modData.items(),
            modOffState.offIds(), modOffState.canToggle(), modOffState.stale(), Set.copyOf(modBusy), Set.copyOf(modExpanded), renderEpoch);
    }

    private void renderModules() {
        if (!modData.active()) { modList.clearRows(); modOffBanner.setVisibility(View.GONE); lastModKey = null; modMoving = false; return; }
        List<ExtCoreModels.ModuleItem> all = modData.items();
        modMoving = false;
        for (ExtCoreModels.ModuleItem m : all) if (m.isBusy()) { modMoving = true; break; }
        List<Object> key = modKey();
        if (key.equals(lastModKey)) return;
        lastModKey = key;
        if (modOffState.stale()) { modOffBanner.setBanner("warn", NativeTheme.t("停用状态读取失败，已暂禁启停开关（保留上次状态）")); modOffBanner.setAction(UiCopy.retry(), this::loadModules); modOffBanner.setVisibility(View.VISIBLE); }
        else modOffBanner.setVisibility(View.GONE);
        modList.clearRows();
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        boolean zh = page.isZh();
        Map<String, ExtCoreModels.ModuleItem> byId = new LinkedHashMap<>(all.size());
        for (ExtCoreModels.ModuleItem m : all) byId.put(m.id(), m);
        ExtModulesCompViews.ModRowActions actions = new ExtModulesCompViews.ModRowActions() {
            @Override public void onInstall(ExtCoreModels.ModuleItem m, List<ExtCoreModels.ModuleItem> chain) { onModInstall(m, chain, zh); }
            @Override public void onCancel(String id) { runModAction(id, "cancel"); }
            @Override public void onToggleOff(String id, boolean isOff) { toggleOff("mod", id, isOff); }
            @Override public void onRemove(ExtCoreModels.ModuleItem m) { onModRemove(m, all, zh); }
            @Override public void onToggleExpand(String id, LinearLayout moreView) {
                boolean op = !modExpanded.remove(id);
                if (op) modExpanded.add(id);
                moreView.setVisibility(op ? View.VISIBLE : View.GONE);
                if (lastModKey != null) lastModKey = modKey();
            }
        };
        for (ExtCoreModels.ModuleItem m : all) {
            modList.addRow(ExtModulesCompViews.buildModRow(
                ctx, t, m, all, byId, modData.snapshot(), modOffState.offIds(), modOffState.canToggle(), modBusy, modExpanded, zh, actions));
        }
    }

    private void onModInstall(ExtCoreModels.ModuleItem m, List<ExtCoreModels.ModuleItem> chain, boolean zh) {
        if (chain.size() > 1) {
            List<String> names = new ArrayList<>(chain.size());
            for (ExtCoreModels.ModuleItem it : chain) names.add(it.displayLabel(zh));
            page.showConfirm(UiCopy.install(),
                NativeTheme.f("会一起装上：{0}。继续？", ExtPageHelper.joinList(names)),
                UiCopy.install(), "primary", () -> runModAction(m.id(), "install"));
        } else {
            runModAction(m.id(), "install");
        }
    }

    private void onModRemove(ExtCoreModels.ModuleItem m, List<ExtCoreModels.ModuleItem> all, boolean zh) {
        List<String> used = ExtCoreModels.resolveModUsedByLabels(m, all, zh);
        if (!used.isEmpty()) { page.toast(NativeTheme.f("{0} 要用它，先卸载那些", ExtPageHelper.joinList(used))); return; }
        page.showConfirm(UiCopy.uninstall(),
            NativeTheme.t("卸载这个模块？它的命令会从工具包里删掉，别的模块和组件还在用的文件会留下。以后可以随时再装。"),
            UiCopy.uninstall(), "danger", () -> runModAction(m.id(), "remove"));
    }

    private void runModAction(String id, String action) {
        if (!modBusy.add(id)) return;
        renderModules();
        page.runActionIo(() -> {
            NativeExtClient.OpResult r = NativeExtClient.moduleAction(page.appCtx, action, id);
            page.postUi(() -> {
                modBusy.remove(id);
                if (!r.ok()) page.toast(r.message());
                else { modTouched = true; page.onMutated("/api/devkit/modules/" + action); }
                page.schedulePoll("mod", 300L, this::loadModules);
            });
        }, () -> { modBusy.remove(id); renderModules(); });
    }

    void loadComponents(int refreshParam, boolean showToast) {
        page.cancelPoll("comp");
        if (!page.visible || page.destroyed) return;
        final int seq = ++compSeq;
        page.runIo(() -> {
            NativeExtClient.ComponentsResult r = NativeExtClient.fetchComponents(page.appCtx, refreshParam);
            page.postUi(() -> {
                if (seq != compSeq || !page.visible) return;
                boolean netErr = !r.ok() || r.data() == null;
                if (netErr && compHasItems) {
                    if (refreshParam != 1 || compMoving) {
                        page.schedulePoll("comp", 1500L, () -> loadComponents(0, false));
                    }
                    if (showToast) page.toast(NativeTheme.f("组件清单取不到：{0}", r.error()));
                    return;
                }
                compData = netErr
                    ? new ExtCoreModels.ComponentsResponse(true, "", r.error(), false, false, List.of())
                    : r.data();
                if (r.offOk()) compOffState.onSuccess(r.off().comp());
                else compOffState.onFailure(r.offError());
                if (!compData.supported()) {
                    compHasItems = false; compMoving = false; ghCtrl.clearInlineBox(); lastCompKey = null;
                    compRoot.setVisibility(View.GONE);
                    page.syncSummaryAndChrome();
                    ghCtrl.loadStandalone();
                    return;
                }
                ghCtrl.hideStandalone();
                compRoot.setVisibility(View.VISIBLE);
                if (!compData.items().isEmpty()) compHasItems = true;
                else if (compData.indexError().isEmpty()) compHasItems = false;
                boolean hadGh = ghCtrl.hasInlineBox();
                boolean wasMoving = compMoving;
                renderComponents();
                if ((wasMoving || compTouched) && !compMoving) {
                    compTouched = false;
                    page.onRelatedMutated("comp_install_done");
                }
                page.syncSummaryAndChrome();
                if (ghCtrl.hasInlineBox() && (refreshParam == 1 || (hadGh && !ghCtrl.isPolling()))) {
                    ghCtrl.loadAuth(refreshParam == 1);
                }
                if (showToast) {
                    page.toast(compData.indexError().isEmpty()
                        ? NativeTheme.t("已检查组件更新")
                        : NativeTheme.f("组件清单取不到：{0}", compData.indexError()));
                }
                long delay = ExtCoreModels.nextComponentPollDelayMs(compMoving, netErr, compData.refreshing());
                if (delay > 0L) page.schedulePoll("comp", delay, () -> loadComponents(0, false));
            });
        }, null);
    }

    private List<Object> compKey() {
        return List.of(
            compData.supported(), compData.allowUnsigned(), compData.indexError(), compData.items(),
            compOffState.offIds(), compOffState.canToggle(), compOffState.stale(), Set.copyOf(compBusy), Set.copyOf(compRemoving), compFilter, Set.copyOf(compExpanded), renderEpoch);
    }

    private void renderComponents() {
        if (!compData.supported()) { compListBox.removeAllViews(); ghCtrl.clearInlineBox(); lastCompKey = null; compMoving = false; return; }
        List<ExtCoreModels.ComponentItem> all = compData.items();
        compMoving = !compRemoving.isEmpty();
        for (ExtCoreModels.ComponentItem c : all) if (c.isBusy()) { compMoving = true; break; }
        if (compKey().equals(lastCompKey)) { ghCtrl.ensurePoll(true); return; }
        boolean hadGh = ghCtrl.hasInlineBox();
        compListBox.removeAllViews();
        ghCtrl.clearInlineBox();
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        boolean zh = page.isZh();
        boolean showBanner = compData.allowUnsigned() || !compData.indexError().isEmpty() || compOffState.stale();
        if (showBanner) {
            List<String> lines = new ArrayList<>(3);
            if (compData.allowUnsigned()) lines.add(NativeTheme.t("组件签名检查已关闭（网关带了测试开关启动）"));
            if (!compData.indexError().isEmpty()) lines.add(all.isEmpty() ? NativeTheme.f("组件清单取不到：{0}", compData.indexError()) : NativeTheme.f("部分组件清单取不到：{0}", compData.indexError()));
            if (compOffState.stale()) lines.add(NativeTheme.t("停用状态读取失败，已暂禁启停开关（保留上次状态）"));
            boolean hasErr = compData.allowUnsigned() || !compData.indexError().isEmpty();
            compWarnBanner.setBanner(hasErr ? "err" : "warn", String.join("\n", lines));
            compWarnBanner.setVisibility(View.VISIBLE);
            boolean canRetry = !compData.indexError().isEmpty() || compOffState.stale();
            compWarnBanner.setAction(canRetry ? UiCopy.retry() : null, canRetry ? () -> loadComponents(compData.indexError().isEmpty() ? 0 : 1, false) : null);
        } else {
            compWarnBanner.setVisibility(View.GONE);
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = ExtModulesCompHelper.buildCompFilterSpecs(all, compRemoving);
        compFilter = ExtPageHelper.applyFilterChips(compFilterStrip, specs, lastCompChips, compFilter);
        if (specs.size() > 2 || !compFilter.isEmpty()) lastCompChips = List.copyOf(specs);

        ExtModulesCompViews.CompCardActions actions = new ExtModulesCompViews.CompCardActions() {
            @Override public void onInlineGhBoxCreated(LinearLayout box) { ghCtrl.attachInlineBox(box); }
            @Override public void onOpenHomepage(String url) { if (page.host != null) page.host.openExternalUrl(url); }
            @Override public void onInstall(ExtCoreModels.ComponentItem c, String name) { onCompInstall(c, name); }
            @Override public void onCancel(String id) { runCompAction(id, "cancel"); }
            @Override public void onToggleOff(String id, boolean isOff) { toggleOff("comp", id, isOff); }
            @Override public void onRemove(ExtCoreModels.ComponentItem c, String name) { onCompRemove(c, name, zh); }
            @Override public void onCheckUpdates() { loadComponents(1, false); }
            @Override public void onToggleExpand(String id, LinearLayout moreView) {
                boolean op = !compExpanded.remove(id);
                if (op) compExpanded.add(id);
                moreView.setVisibility(op ? View.VISIBLE : View.GONE);
                if (lastCompKey != null) lastCompKey = compKey();
            }
        };
        int shown = 0;
        for (ExtCoreModels.ComponentItem c : all) {
            String st = compRemoving.contains(c.id()) ? "removing" : c.state();
            if (!ExtModulesCompHelper.matchesCompFilter(compFilter, c, st)) continue;
            View card = ExtModulesCompViews.buildCompCard(
                ctx, t, c, st, compOffState.offIds(), compOffState.canToggle(), compBusy, compRemoving, compExpanded, zh, actions);
            compListBox.addView(card, ExtPageHelper.llp(MP, WC, 0, shown++ == 0 ? 0 : t.dp(10), 0, 0));
        }
        if (shown == 0 && compData.indexError().isEmpty()) {
            ExtPageHelper.addLine(compListBox, t, 12.5f, t.tokens.fg3Decor, NativeTheme.t("暂时没有可装的组件。"), 4);
        }
        lastCompKey = compKey();
        ghCtrl.ensurePoll(hadGh);
    }

    private void onCompInstall(ExtCoreModels.ComponentItem c, String name) {
        if (!c.verified()) {
            page.showConfirm(UiCopy.install(),
                NativeTheme.f("{0} 还没人在真机上验证过，可能装不上或用不了。仍然安装？", name),
                NativeTheme.t("仍然安装"), "primary", () -> runCompAction(c.id(), "install"));
        } else {
            runCompAction(c.id(), "install");
        }
    }

    private void runCompAction(String id, String action) {
        if (!compBusy.add(id)) return;
        renderComponents();
        page.runActionIo(() -> {
            NativeExtClient.OpResult r = NativeExtClient.componentAction(page.appCtx, action, id);
            page.postUi(() -> {
                compBusy.remove(id);
                if (!r.ok()) page.toast(UiCopy.failed(r.message()));
                else { if ("install".equals(action)) compTouched = true; page.onMutated("/api/components/" + action); }
                loadComponents(0, false);
            });
        }, () -> { compBusy.remove(id); renderComponents(); });
    }

    private void onCompRemove(ExtCoreModels.ComponentItem c, String name, boolean zh) {
        if (compRemoving.contains(c.id())) return;
        if (!c.usedBy().isEmpty()) {
            List<String> us = ExtModulesCompHelper.collectCompDepNames(c.usedBy(), zh);
            page.toast(NativeTheme.f("{0} 要用它，先卸载那些组件", ExtPageHelper.joinList(us)));
            return;
        }
        page.showConfirm(UiCopy.uninstall(),
            NativeTheme.f("卸载组件 {0}？（你自己的文件不受影响）", name),
            UiCopy.uninstall(), "danger", () -> execCompRemove(c.id(), name));
    }

    private void execCompRemove(String id, String name) {
        if (!compRemoving.add(id)) return;
        renderComponents();
        page.runActionIo(() -> {
            NativeExtClient.CompRemoveResult r = NativeExtClient.removeComponent(page.appCtx, id);
            page.postUi(() -> {
                compRemoving.remove(id);
                if (!r.ok()) {
                    page.toast(UiCopy.failed(r.error()));
                } else {
                    page.toast(NativeTheme.t("已卸载"));
                    page.onMutated("/api/components/remove");
                    page.onRelatedMutated("comp_remove");
                    ExtCoreModels.PurgeInfo pi = r.purgeInfo();
                    if (page.visible && !page.destroyed && !page.paused && pi != null && pi.bytes() > 0L) {
                        page.showConfirm(NativeTheme.t("立即清理"),
                            NativeTheme.f("同时清理 {0} 残留的 {1} 运行缓存（{2}）？", name, ExtCoreModels.formatSize(pi.bytes()), pi.path()),
                            NativeTheme.t("立即清理"), "danger", () -> runPurgeComponent(id));
                    }
                }
                loadComponents(0, false);
            });
        }, () -> { compRemoving.remove(id); renderComponents(); });
    }

    private void runPurgeComponent(String id) {
        page.runActionIo(() -> {
            NativeExtClient.OpResult p = NativeExtClient.purgeComponent(page.appCtx, id);
            page.postUi(() -> {
                page.toast(p.ok() ? NativeTheme.t("运行数据已删除") : UiCopy.failed(p.message()));
                if (p.ok()) { page.syncSummaryAndChrome(); loadModules(); }
            });
        }, null);
    }

    private void toggleOff(String kind, String id, boolean on) {
        ExtLifecyclePolicy.OffListState offSt = "mod".equals(kind) ? modOffState : compOffState;
        if (!offSt.canToggle()) return;
        Set<String> busySet = "mod".equals(kind) ? modBusy : compBusy;
        if (!busySet.add(id)) return;
        if ("mod".equals(kind)) renderModules();
        else renderComponents();
        page.runActionIo(() -> {
            NativeExtClient.OpResult r = NativeExtClient.toggleExtOff(page.appCtx, kind, id, on);
            page.postUi(() -> {
                busySet.remove(id);
                page.toast(r.ok()
                    ? (on ? NativeTheme.t("已启用") : (NativeTheme.t("已停用") + " · " + ExtPageHelper.offTip()))
                    : UiCopy.failed(r.message()));
                if (r.ok()) { page.onMutated("/api/ext/off"); if ("comp".equals(kind)) page.onRelatedMutated("comp_toggle"); }
                if ("comp".equals(kind)) loadComponents(0, false); else loadModules();
            });
        }, () -> { busySet.remove(id); if ("mod".equals(kind)) renderModules(); else renderComponents(); });
    }
}
