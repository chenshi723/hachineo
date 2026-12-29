package ha.chi.neo.ui.pages;

import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.net.NativeExtClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiColorTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** 扩展页插件分区与技能/存储条/滚动锚点渲染辅助（从 ExtPageView 拆分，保持单文件 <= 450 行）。 */
final class ExtPluginsSkillsHelper {
    private static final int MP = ExtPageHelper.MP;
    private static final int WC = ExtPageHelper.WC;

    record ImportSummary(List<String> okDirs, List<String> badMsgs) {}

    interface SkillRowActions {
        void onPickMode(ExtCoreModels.SkillItem s);
        void onDelete(ExtCoreModels.SkillItem s);
    }

    private ExtPluginsSkillsHelper() {}

    static final class PluginsSection {
        private final ExtPageView page;
        private final LinearLayout root;
        private final PageShellKit.SectionHeader header;
        private final PageShellKit.FilterChipStrip filterStrip;
        private final PageShellKit.CardList list;
        private final Set<String> busy = new HashSet<>();
        private int seq;
        private boolean loaded;
        private String filter = "", err = "";
        private List<ExtCoreModels.PluginItem> items = List.of();
        private List<PageShellKit.FilterChipStrip.ChipSpec> lastChips = List.of();

        PluginsSection(Context ctx, NativeTheme t, ExtPageView page) {
            this.page = page;
            root = ExtPageHelper.vBox(ctx);
            header = new PageShellKit.SectionHeader(ctx, t, "ic_puzzle", t.accent, "", null);
            filterStrip = new PageShellKit.FilterChipStrip(ctx, t);
            filterStrip.setVisibility(View.GONE);
            filterStrip.setOnSelect(id -> { filter = id; render(); });
            list = new PageShellKit.CardList(ctx, t);
            root.addView(header);
            root.addView(filterStrip, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(10)));
            root.addView(list, new LinearLayout.LayoutParams(MP, WC));
            if (NativeTheme.isCodex()) root.setVisibility(View.GONE);
            syncStaticCopy();
        }

        LinearLayout root() { return root; }
        int count() { return loaded ? items.size() : -1; }
        void onLeave() { seq++; }
        void syncStaticCopy() { header.setTitle(NativeTheme.t("插件")); }

        void applyTheme(NativeTheme t) {
            header.setIcon("ic_puzzle", t.accent);
            header.applyTheme(t);
            filterStrip.applyTheme(t);
            list.applyTheme(t);
            render();
        }

        void load() {
            if (!page.visible || page.destroyed || NativeTheme.isCodex()) return;
            final int mySeq = ++seq;
            page.runIo(() -> {
                NativeExtClient.PluginsResult r = NativeExtClient.fetchPlugins(page.appCtx);
                page.postUi(() -> {
                    if (mySeq != seq || !page.visible) return;
                    if (!r.ok()) {
                        if (!items.isEmpty()) page.toast(r.error());
                        else { err = r.error(); render(); }
                        return;
                    }
                    err = "";
                    loaded = true;
                    items = r.items();
                    render();
                    page.syncSummaryAndChrome();
                });
            }, null);
        }

        void render() {
            list.clearRows();
            Context ctx = page.getContext();
            NativeTheme t = page.theme;
            if (!err.isEmpty() && items.isEmpty()) {
                list.addRow(ExtPageHelper.makeErrRow(ctx, t, err, this::load));
                filterStrip.setVisibility(View.GONE);
                return;
            }
            List<PageShellKit.FilterChipStrip.ChipSpec> specs = ExtPageHelper.buildPluginFilterSpecs(items);
            filter = ExtPageHelper.applyFilterChips(filterStrip, specs, lastChips, filter);
            if (specs.size() > 2 || !filter.isEmpty()) lastChips = List.copyOf(specs);
            int shown = 0;
            for (ExtCoreModels.PluginItem p : items) {
                if (!filter.isEmpty() && !matchesPluginFilter(filter, p)) continue;
                shown++;
                LinearLayout row = ExtPageHelper.vBox(ctx);
                row.setPadding(0, t.dp(10), 0, t.dp(10));
                ExtPageHelper.WrapRow head = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(4));
                head.addView(ExtPageHelper.tv(ctx, t, 14.5f, true, t.fg, p.name()));
                if (!p.enabled()) head.addView(new PageShellKit.StatusPill(ctx, t, "warn", NativeTheme.t("已停用"), false));
                row.addView(head, new LinearLayout.LayoutParams(MP, WC));
                List<String> meta = new ArrayList<>(3);
                if (!p.marketplace().isEmpty()) meta.add(p.marketplace());
                if (!p.version().isEmpty()) meta.add(p.version());
                if (!p.scope().isEmpty()) meta.add(p.scope());
                if (!meta.isEmpty()) ExtPageHelper.addLine(row, t, 12f, t.tokens.fg3Decor, String.join(" · ", meta), 2);
                ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
                boolean dis = busy.contains(p.id());
                ExtPageHelper.addActBtn(acts, ctx, t, p.enabled() ? UiCopy.disable() : UiCopy.enable(), "ghost", !dis,
                    () -> runOp(p.enabled() ? "disable" : "enable", p.id()));
                ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.uninstall(), "ghost", !dis,
                    () -> page.showConfirm(UiCopy.uninstall(), NativeTheme.f("卸载插件 {0}？", p.id()),
                        UiCopy.uninstall(), "danger", () -> runOp("uninstall", p.id())));
                row.addView(acts, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));
                list.addRow(row);
            }
            if (shown == 0) ExtPageHelper.addNoticeRow(list, ctx, t, NativeTheme.t("还没装插件。"));
        }

        private void runOp(String op, String id) {
            if (!busy.add(id)) return;
            render();
            page.runActionIo(() -> {
                NativeExtClient.OpResult r = NativeExtClient.pluginAction(page.appCtx, op, id);
                page.postUi(() -> {
                    busy.remove(id);
                    page.toast(r.ok() ? UiCopy.done() : UiCopy.failed(r.message()));
                    if (r.ok()) { page.onMutated("/api/ext/plugins/" + op); page.onRelatedMutated("plugin"); }
                    load();
                });
            }, () -> { busy.remove(id); render(); });
        }

        private static boolean matchesPluginFilter(String flt, ExtCoreModels.PluginItem p) {
            if ("on".equals(flt)) return p.enabled();
            if ("off".equals(flt)) return !p.enabled();
            return flt.equals("m:" + p.marketplace());
        }
    }

    static int renderSkillRows(
        Context ctx, NativeTheme theme, PageShellKit.CardList skillList,
        List<ExtCoreModels.SkillItem> skills, String skillFilter,
        Set<String> skillBusy, boolean readOnlyStale, boolean zh, SkillRowActions actions
    ) {
        int shown = 0;
        for (ExtCoreModels.SkillItem s : skills) {
            if (!skillFilter.isEmpty() && !skillFilter.equals(s.categoryTag())) continue;
            shown++;
            LinearLayout row = ExtPageHelper.vBox(ctx);
            row.setPadding(0, theme.dp(10), 0, theme.dp(10));
            ExtPageHelper.WrapRow head = new ExtPageHelper.WrapRow(ctx, theme.dp(6), theme.dp(4));
            head.addView(ExtPageHelper.tv(ctx, theme, 14.5f, true, theme.fg, s.name()));
            String mode = s.normalizedMode();
            boolean isCodex = NativeTheme.isCodex();
            if (isCodex && !"on".equals(mode)) {
                head.addView(new PageShellKit.StatusPill(
                    ctx, theme, "off".equals(mode) ? "warn" : "acc", ExtPageHelper.skillModeLabel(mode), false));
            }
            if (s.readonly()) {
                head.addView(new PageShellKit.StatusPill(
                    ctx, theme, "neutral", skillSourceLabel(s.source()), false));
            }
            row.addView(head, new LinearLayout.LayoutParams(MP, WC));
            String desc = s.orphan()
                ? NativeTheme.t("这个文件夹里没有 SKILL.md（可能是以前导入到一半失败留下的），可以删掉。")
                : s.effectiveDesc(zh);
            if (!desc.isEmpty()) {
                TextView dv = ExtPageHelper.addLine(row, theme, 12.5f, theme.fgSub, desc, 3);
                dv.setMaxLines(3);
                dv.setEllipsize(TextUtils.TruncateAt.END);
            }
            boolean canToggle = isCodex && !s.orphan() && s.toggleable();
            boolean canDelete = s.deletable();
            if (canToggle || canDelete) {
                ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, theme.dp(6), theme.dp(6));
                boolean dis = readOnlyStale || skillBusy.contains(s.dir());
                if (canToggle) {
                    ExtPageHelper.addActBtn(
                        acts, ctx, theme, ExtPageHelper.skillModeLabel(mode) + " ▾", "ghost", !dis,
                        () -> actions.onPickMode(s));
                }
                if (canDelete) {
                    ExtPageHelper.addActBtn(acts, ctx, theme, UiCopy.delete(), "ghost", !dis, () -> actions.onDelete(s));
                }
                row.addView(acts, ExtPageHelper.llp(MP, WC, 0, theme.dp(6), 0, 0));
            }
            skillList.addRow(row);
        }
        return shown;
    }

    private static String skillSourceLabel(String src) {
        if (src == null || src.isEmpty()) return UiCopy.readOnly();
        if (src.startsWith("plugin:") && src.length() > 7) return NativeTheme.f("插件 · {0}", src.substring(7));
        if ("system".equals(src)) return NativeTheme.t("系统内置");
        if ("agents".equals(src)) return "~/.agents/skills";
        if ("antigravity".equals(src)) return "~/.gemini/antigravity-cli";
        return src;
    }

    static FormControlsKit.GoldenDialog buildSkillModeDialog(
        Context ctx, NativeTheme theme, ExtCoreModels.SkillItem s, Consumer<String> onSelectMode
    ) {
        FormControlsKit.GoldenDialog d = new FormControlsKit.GoldenDialog(
            ctx, theme, NativeTheme.t("技能模式") + " · " + s.name());
        List<String> modes = NativeTheme.isCodex() ? List.of("on", "off") : ExtCoreModels.SKILL_MODES;
        String cur = NativeTheme.isCodex() && !"off".equals(s.normalizedMode()) ? "on" : s.normalizedMode();
        for (String m : modes) {
            TextView btn = PageShellKit.StyledButton.makeButton(
                ctx, theme, ExtPageHelper.skillModeLabel(m), m.equals(cur) ? "primary" : "ghost", false, () -> {
                    d.dismiss();
                    if (!m.equals(cur)) onSelectMode.accept(m);
                });
            d.body().addView(btn, ExtPageHelper.llp(MP, WC, 0, theme.dp(6), 0, 0));
        }
        return d;
    }

    static ImportSummary importSkillUris(Context appCtx, Uri[] uris) {
        List<String> okDirs = new ArrayList<>();
        List<String> badMsgs = new ArrayList<>();
        for (Uri u : uris) {
            if (u == null) continue;
            NativeExtClient.SkillImportOutcome res = NativeExtClient.importSkillFile(appCtx, u);
            if (res.ok()) okDirs.addAll(res.dirs());
            else badMsgs.add(res.fileName() + "：" + res.error());
            for (ExtCoreModels.SkillImportSkip sk : res.skipped()) badMsgs.add(sk.name() + "：" + sk.why());
        }
        return new ImportSummary(okDirs, badMsgs);
    }

    static String formatImportToast(ImportSummary res) {
        if (!res.okDirs().isEmpty()) {
            return NativeTheme.f("已安装技能 {0}", ExtPageHelper.joinList(res.okDirs()))
                + (res.badMsgs().isEmpty() ? "" : ("\n" + NativeTheme.f("未装：{0}", String.join("；", res.badMsgs()))));
        }
        if (!res.badMsgs().isEmpty()) {
            return NativeTheme.f("安装失败：{0}", String.join("；", res.badMsgs()));
        }
        return "";
    }

    static void syncStorageBar(
        Context ctx, NativeTheme theme, LinearLayout storageBox,
        PageShellKit.BarStrip storageBar, ExtPageHelper.WrapRow storageLegend, ExtCoreModels.StorageSummary s
    ) {
        storageBox.setVisibility(s.hasData() ? View.VISIBLE : View.GONE);
        if (!s.hasData()) return;
        long tot = Math.max(1L, s.totalBytes());
        storageBar.cfg((float) s.modBytes() / tot, (float) s.compBytes() / tot,
            theme.tokens.bg3, UiColorTokens.STORAGE_MODULES, UiColorTokens.STORAGE_COMPONENTS, theme.dpF(4f));
        storageLegend.removeAllViews();
        storageLegend.addView(ExtPageHelper.makeSwatch(
            ctx, theme, UiColorTokens.STORAGE_MODULES, NativeTheme.t("工具包") + " " + ExtCoreModels.formatGb(s.modBytes())));
        storageLegend.addView(ExtPageHelper.makeSwatch(
            ctx, theme, UiColorTokens.STORAGE_COMPONENTS, NativeTheme.t("组件") + " " + ExtCoreModels.formatGb(s.compBytes())));
        if (s.freeBytes() >= 0L) {
            storageLegend.addView(ExtPageHelper.tv(
                ctx, theme, 12f, false, theme.tokens.fg3Decor,
                NativeTheme.t("剩余") + " " + ExtCoreModels.formatGb(s.freeBytes())));
        }
    }

    static List<PageShellKit.SubnavStrip.TabSpec> buildSubnavTabs(
        ExtModulesComponentsSection modCompSec, ExtMcpCmdsSection mcpCmdsSec,
        ExtCapabilitiesSection capsSec, int pluginsCount, int skillsCount
    ) {
        List<PageShellKit.SubnavStrip.TabSpec> tabs = new ArrayList<>(9);
        if (modCompSec.modulesVisible()) {
            tabs.add(new PageShellKit.SubnavStrip.TabSpec("mod", NativeTheme.t("工具包模块"), modCompSec.modulesCount()));
        }
        if (modCompSec.componentsVisible()) {
            tabs.add(new PageShellKit.SubnavStrip.TabSpec("comp", NativeTheme.t("组件"), modCompSec.componentsCount()));
        }
        if (modCompSec.ghStandaloneRoot().getVisibility() == View.VISIBLE) {
            tabs.add(new PageShellKit.SubnavStrip.TabSpec("gh", "GitHub", -1));
        }
        if (!NativeTheme.isCodex()) {
            tabs.add(new PageShellKit.SubnavStrip.TabSpec("plugin", NativeTheme.t("插件"), pluginsCount));
        }
        tabs.add(new PageShellKit.SubnavStrip.TabSpec("ucmd", NativeTheme.t("指令"), mcpCmdsSec.commandsCount()));
        tabs.add(new PageShellKit.SubnavStrip.TabSpec("skill", NativeTheme.t("技能"), skillsCount));
        tabs.add(new PageShellKit.SubnavStrip.TabSpec("mcp", "MCP", mcpCmdsSec.mcpCount()));
        tabs.add(new PageShellKit.SubnavStrip.TabSpec("tool", NativeTheme.t("工具"), capsSec.toolsCount()));
        tabs.add(new PageShellKit.SubnavStrip.TabSpec("agent", NativeTheme.t("子代理"), capsSec.agentsCount()));
        return tabs;
    }

    static String computeNextActiveAnchor(
        NativeTheme theme, ScrollView scrollView, PageShellKit.PageWrap pageWrap,
        View[] secViews, int[] secTops, String[] secIds, String pinSubId
    ) {
        int sy = scrollView.getScrollY();
        int pad = theme.dp(32);
        int topPad = pageWrap.getPaddingTop();
        int visCount = 0;
        for (View secView : secViews) {
            if (secView.getVisibility() == View.VISIBLE) secTops[visCount++] = topPad + secView.getTop();
        }
        if (visCount == 0) return "";
        boolean atBottom = scrollView.getHeight() > 0 && sy + scrollView.getHeight() >= pageWrap.getHeight() - theme.dp(6);
        int chosen = atBottom ? (visCount - 1) : 0;
        if (!atBottom) {
            for (int i = 0; i < visCount; i++) {
                if (secTops[i] <= sy + pad) chosen = i;
                else break;
            }
        }
        String nextId = "";
        int vIdx = 0;
        for (int i = 0; i < secViews.length; i++) {
            if (secViews[i].getVisibility() == View.VISIBLE && vIdx++ == chosen) {
                nextId = secIds[i];
                break;
            }
        }
        if (!pinSubId.isEmpty()) {
            for (int i = 0; i < secIds.length; i++) {
                if (secIds[i].equals(pinSubId) && secViews[i].getVisibility() == View.VISIBLE) {
                    nextId = pinSubId;
                    break;
                }
            }
        }
        return nextId;
    }
}
