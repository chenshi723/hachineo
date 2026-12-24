package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ExtManageModels;
import ha.chi.neo.ui.net.NativeExtClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 扩展页「常用指令」双作用域编辑器与「MCP 服务器」增删改查/安全守卫分区（≤ 450 行）。 */
final class ExtMcpCmdsSection {
    private static final int MP = ExtPageHelper.MP, WC = ExtPageHelper.WC;
    private static final String PREF_CMD_SCOPE = "cc.cmdScope";

    private final ExtPageView page;
    private final LinearLayout cmdsRoot, mcpRoot;
    private final PageShellKit.SectionHeader cmdsHeader, mcpHeader;
    private final FormControlsKit.SegmentedBar cmdScopeBar;
    private final PageShellKit.CardList cmdsList, mcpList;
    private final FormControlsKit.SearchBox mcpSearchBox;
    private final PageShellKit.FilterChipStrip mcpFilterStrip;
    private final Set<String> mcpBusy = new HashSet<>(), cmdBusy = new HashSet<>();
    private ExtManageModels.CommandsResponse cmdsData = ExtManageModels.CommandsResponse.EMPTY;
    private List<ExtManageModels.McpItem> mcpItems = List.of();
    private List<PageShellKit.FilterChipStrip.ChipSpec> lastMcpChips = List.of();
    private String cmdScope = "user", cmdsErr = "", mcpErr = "", mcpFilter = "", mcpQuery = "", mcpRev = "";
    private boolean cmdsLoaded, mcpLoaded, mcpSaving, cmdSaving;
    private int cmdsSeq, mcpSeq, mcpEditSeq;
    private FormControlsKit.GoldenDialog subConfirmDialog;

    ExtMcpCmdsSection(Context ctx, NativeTheme t, ExtPageView page) {
        this.page = page;
        this.cmdScope = "project".equals(UiPrefsStore.getString(page.appCtx, PREF_CMD_SCOPE, "user")) ? "project" : "user";
        cmdsRoot = ExtPageHelper.vBox(ctx);
        cmdsHeader = new PageShellKit.SectionHeader(ctx, t, "ic_slash", t.accent, "", "");
        cmdScopeBar = new FormControlsKit.SegmentedBar(ctx, t);
        cmdScopeBar.setOnSelect(id -> {
            if (cmdSaving) return;
            cmdScope = "project".equals(id) ? "project" : "user";
            UiPrefsStore.putString(page.appCtx, PREF_CMD_SCOPE, cmdScope);
            renderCommands();
        });
        cmdsList = new PageShellKit.CardList(ctx, t);
        cmdsRoot.addView(cmdsHeader);
        cmdsRoot.addView(cmdScopeBar, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(10)));
        cmdsRoot.addView(cmdsList, new LinearLayout.LayoutParams(MP, WC));

        mcpRoot = ExtPageHelper.vBox(ctx);
        mcpHeader = new PageShellKit.SectionHeader(ctx, t, "ic_plug", 0xFF7650C0, "", null);
        mcpSearchBox = new FormControlsKit.SearchBox(ctx, t, NativeTheme.t("搜索"));
        mcpSearchBox.setHeightDp(36);
        mcpSearchBox.setOnTextChanged(q -> { mcpQuery = q == null ? "" : q; renderMcp(); });
        mcpFilterStrip = new PageShellKit.FilterChipStrip(ctx, t);
        mcpFilterStrip.setVisibility(View.GONE);
        mcpFilterStrip.setOnSelect(id -> { mcpFilter = id; renderMcp(); });
        mcpList = new PageShellKit.CardList(ctx, t);
        mcpRoot.addView(mcpHeader);
        mcpRoot.addView(mcpSearchBox, ExtPageHelper.llp(MP, t.dp(36), 0, 0, 0, t.dp(8)));
        mcpRoot.addView(mcpFilterStrip, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(10)));
        mcpRoot.addView(mcpList, new LinearLayout.LayoutParams(MP, WC));
        syncStaticCopy();
    }

    LinearLayout commandsRoot() { return cmdsRoot; }
    LinearLayout mcpRoot() { return mcpRoot; }
    int commandsCount() { return cmdsData.totalCount(); }
    int mcpCount() { return mcpLoaded && mcpErr.isEmpty() ? mcpItems.size() : -1; }
    void loadAllOnEnter() { loadCommands(); loadMcp(); }
    void onLeave() { cmdsSeq++; mcpSeq++; mcpEditSeq++; dismissSubConfirm(); }

    boolean onBackPressed() {
        if (subConfirmDialog != null && subConfirmDialog.isShowing()) { dismissSubConfirm(); return true; }
        return false;
    }

    void onLanguageChanged() { syncStaticCopy(); renderCommands(); renderMcp(); }

    void applyTheme(NativeTheme t) {
        cmdsHeader.setIcon("ic_slash", t.accent); cmdsHeader.applyTheme(t);
        cmdScopeBar.applyTheme(t); cmdsList.applyTheme(t);
        mcpHeader.setIcon("ic_plug", 0xFF7650C0); mcpHeader.applyTheme(t);
        mcpSearchBox.applyTheme(t); mcpFilterStrip.applyTheme(t); mcpList.applyTheme(t);
        renderCommands(); renderMcp();
    }

    private void syncStaticCopy() {
        cmdsHeader.setTitle(NativeTheme.t("常用指令"));
        cmdsHeader.setAction(NativeTheme.t("新建指令"), () -> openCommandDialog(null));
        cmdsHeader.setSubtitle(NativeTheme.isCodex()
            ? NativeTheme.t("常发的长提示存成一条指令，输入框里打 / 就能选。/指令名 后面跟的话会填进正文里的 $ARGUMENTS，发给 Codex 时由网关自动展开。")
            : NativeTheme.t("常发的长提示存成一条指令，输入框里打 / 就能选。/指令名 后面跟的话会填进正文里的 $ARGUMENTS，发给 Antigravity 时由网关自动展开。"));
        mcpHeader.setTitle(NativeTheme.t("MCP 服务器"));
        mcpHeader.setAction(NativeTheme.t("添加 MCP 服务器"), () -> openMcpFormDialog(null));
        mcpSearchBox.setHint(NativeTheme.t("搜索"));
    }

    // ── 常用指令 ──────────────────────────────────────────────────────────

    void loadCommands() {
        if (!page.visible || page.destroyed) return;
        final int seq = ++cmdsSeq;
        final String cwd = page.host != null ? page.host.currentCwd() : "";
        page.runIo(() -> {
            NativeExtClient.CommandsResult r = NativeExtClient.fetchCommands(page.appCtx, cwd);
            page.postUi(() -> {
                if (seq != cmdsSeq || !page.visible) return;
                if (!r.ok() || r.data() == null) {
                    if (cmdsLoaded) page.toast(r.error());
                    else { cmdsErr = r.error(); renderCommands(); }
                    return;
                }
                cmdsLoaded = true; cmdsErr = ""; cmdsData = r.data();
                renderCommands(); page.syncSummaryAndChrome();
            });
        }, null);
    }

    private void renderCommands() {
        cmdsList.clearRows();
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        if (!cmdsErr.isEmpty() && !cmdsLoaded) { ExtPageHelper.addNoticeRow(cmdsList, ctx, t, cmdsErr); return; }
        cmdScopeBar.setOptions(ExtMcpCmdsHelper.buildCmdScopeOptions(cmdsData));
        cmdScopeBar.setSelected(cmdScope);

        ExtManageModels.CmdScope sc = cmdsData.scope(cmdScope);
        if (sc == null) { ExtPageHelper.addNoticeRow(cmdsList, ctx, t, NativeTheme.t("加载中…")); return; }
        if (!sc.error().isEmpty()) { ExtPageHelper.addLine(cmdsList, t, 12.5f, t.warnColor, sc.error(), 8); return; }
        if (sc.items().isEmpty()) {
            ExtPageHelper.addNoticeRow(cmdsList, ctx, t, "user".equals(cmdScope)
                ? NativeTheme.t("还没有常用指令。点「新建指令」存一条。")
                : (NativeTheme.isCodex()
                    ? NativeTheme.t("这个项目还没有自己的指令。存在这里的指令写进项目的 .codex/commands，项目进了 git 会跟着仓库走。")
                    : NativeTheme.t("这个项目还没有自己的指令。存在这里的指令写进项目的 .claude/commands，项目进了 git 会跟着仓库走。")));
            return;
        }
        for (ExtManageModels.CmdItem c : sc.items()) {
            boolean dis = cmdSaving || cmdBusy.contains(c.name());
            cmdsList.addRow(ExtMcpCmdsHelper.buildCommandRow(ctx, t, c, dis,
                () -> { if (page.host != null) page.host.insertDraft("/" + c.name()); },
                () -> openCommandDialog(c),
                () -> page.showConfirm(NativeTheme.t("删除"), NativeTheme.f("删除指令 /{0}？", c.name()),
                    NativeTheme.t("删除"), "danger", () -> deleteCommand(c.name()))));
        }
    }

    private void openCommandDialog(ExtManageModels.CmdItem editing) {
        if (cmdSaving) return;
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        String title = editing == null ? NativeTheme.t("新建指令") : (NativeTheme.t("修改") + " /" + editing.name());
        FormControlsKit.GoldenDialog d = new FormControlsKit.GoldenDialog(ctx, t, title);
        ExtMcpCmdsHelper.CmdFormFields f = ExtMcpCmdsHelper.populateCommandForm(ctx, t, d.body(), editing);

        d.addFooterButton(NativeTheme.t("取消"), "ghost", d::dismiss);
        TextView saveBtn = d.addFooterButton(editing != null ? NativeTheme.t("保存修改") : NativeTheme.t("添加"), "primary", null);
        saveBtn.setOnClickListener(v -> {
            if (cmdSaving) return;
            String nm = ExtMcpCmdsHelper.textOf(f.nameEt());
            String bd = ExtMcpCmdsHelper.textOf(f.bodyEt());
            String valErr = ExtManageModels.validateCommand(nm, bd);
            if (!valErr.isEmpty()) { f.errTv().setText(NativeTheme.t(valErr)); f.errTv().setVisibility(View.VISIBLE); return; }
            f.errTv().setVisibility(View.GONE);
            String dir = !cmdsData.workspace().isEmpty() ? cmdsData.workspace() : (page.host != null ? page.host.currentCwd() : "");
            Map<String, Object> payload = ExtManageModels.buildSaveCommandPayload(
                cmdScope, dir, nm, editing == null ? "" : editing.name(),
                ExtMcpCmdsHelper.textOf(f.descEt()), ExtMcpCmdsHelper.textOf(f.hintEt()), bd);
            cmdSaving = true; saveBtn.setEnabled(false); saveBtn.setAlpha(0.45f);
            page.runIo(() -> {
                NativeExtClient.CmdSaveResult r = NativeExtClient.saveCommand(page.appCtx, payload);
                page.postUi(() -> {
                    cmdSaving = false; saveBtn.setEnabled(true); saveBtn.setAlpha(1f);
                    if (!r.ok()) {
                        String err = NativeTheme.f("保存失败：{0}", NativeTheme.t(r.error()));
                        if (d.isShowing()) {
                            f.errTv().setText(err);
                            f.errTv().setVisibility(View.VISIBLE);
                        } else {
                            page.toast(err);
                        }
                        return;
                    }
                    if (d.isShowing()) d.dismiss();
                    page.toast(NativeTheme.f("已保存 /{0}，输入框里打 / 就能用", r.name()));
                    page.onMutated("/api/commands/save");
                    loadCommands();
                });
            }, () -> { cmdSaving = false; saveBtn.setEnabled(true); saveBtn.setAlpha(1f); });
        });
        page.showDialog(d);
    }

    private void deleteCommand(String name) {
        if (cmdSaving || !cmdBusy.add(name)) return;
        renderCommands();
        String dir = !cmdsData.workspace().isEmpty() ? cmdsData.workspace() : (page.host != null ? page.host.currentCwd() : "");
        Map<String, Object> payload = ExtManageModels.buildDeleteCommandPayload(cmdScope, dir, name);
        page.runIo(() -> {
            NativeExtClient.OpResult r = NativeExtClient.deleteCommand(page.appCtx, payload);
            page.postUi(() -> {
                cmdBusy.remove(name);
                if (!r.ok()) page.toast(r.message());
                else page.onMutated("/api/commands/del");
                loadCommands();
            });
        }, () -> { cmdBusy.remove(name); renderCommands(); });
    }

    // ── MCP 服务器 ────────────────────────────────────────────────────────

    void loadMcp() {
        if (!page.visible || page.destroyed) return;
        final int seq = ++mcpSeq;
        if (!mcpLoaded) renderMcp();
        page.runIo(() -> {
            NativeExtClient.McpListResult r = NativeExtClient.fetchMcpList(page.appCtx);
            page.postUi(() -> {
                if (seq != mcpSeq || !page.visible) return;
                mcpLoaded = true;
                if (!r.ok()) {
                    if (!mcpItems.isEmpty()) { page.toast(r.error()); return; }
                    mcpErr = r.error(); renderMcp(); page.syncSummaryAndChrome();
                    return;
                }
                mcpErr = ""; mcpItems = r.items(); mcpRev = r.revision();
                renderMcp(); page.syncSummaryAndChrome();
            });
        }, null);
    }

    private void renderMcp() {
        mcpList.clearRows();
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        if (!mcpLoaded) { ExtPageHelper.addNoticeRow(mcpList, ctx, t, NativeTheme.t("查询中…（要逐个试连，稍等几秒）")); return; }
        if (!mcpErr.isEmpty() && mcpItems.isEmpty()) {
            ExtPageHelper.addNoticeRow(mcpList, ctx, t, mcpErr);
            mcpFilterStrip.setVisibility(View.GONE);
            return;
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = ExtMcpCmdsHelper.buildMcpFilterSpecs(mcpItems);
        mcpFilter = ExtPageHelper.applyFilterChips(mcpFilterStrip, specs, lastMcpChips, mcpFilter);
        if (specs.size() > 2 || !mcpFilter.isEmpty()) lastMcpChips = List.copyOf(specs);

        List<ExtManageModels.McpItem> shown = ExtManageModels.filterMcp(mcpItems, mcpFilter, mcpQuery);
        if (shown.isEmpty()) {
            ExtPageHelper.addNoticeRow(mcpList, ctx, t, mcpItems.isEmpty() ? NativeTheme.t("还没有 MCP 服务器。") : NativeTheme.t("没有匹配项"));
            return;
        }
        ExtMcpCmdsHelper.McpRowActions actions = new ExtMcpCmdsHelper.McpRowActions() {
            @Override public void onEnable(ExtManageModels.McpItem m) {
                page.showConfirm(NativeTheme.t("启用"),
                    NativeTheme.f("启用 MCP 服务器 {0}？会加回这条：{1}", m.name(), m.target().isEmpty() ? "?" : m.target()),
                    NativeTheme.t("启用"), "primary", () -> runMcpAction("enable", m.name()));
            }
            @Override public void onDisable(ExtManageModels.McpItem m) {
                page.showConfirm(NativeTheme.t("停用"),
                    NativeTheme.f("停用 MCP 服务器 {0}？它的设置会先存起来，随时能启用。", m.name()),
                    NativeTheme.t("停用"), "primary", () -> runMcpAction("disable", m.name()));
            }
            @Override public void onEdit(ExtManageModels.McpItem m) { openMcpEdit(m.name()); }
            @Override public void onForget(ExtManageModels.McpItem m) {
                page.showConfirm(NativeTheme.t("移除"),
                    NativeTheme.f("删掉停用着的 MCP 服务器 {0}？删了就不能一键启用了。", m.name()),
                    NativeTheme.t("移除"), "danger", () -> runMcpAction("forget", m.name()));
            }
            @Override public void onRemove(ExtManageModels.McpItem m) {
                page.showConfirm(NativeTheme.t("移除"), NativeTheme.f("移除 MCP 服务器 {0}？", m.name()),
                    NativeTheme.t("移除"), "danger", () -> runMcpAction("remove", m.name()));
            }
        };
        for (ExtManageModels.McpItem m : shown) {
            mcpList.addRow(ExtMcpCmdsHelper.buildMcpRow(ctx, t, m, mcpBusy.contains(m.name()) || mcpSaving, actions));
        }
    }

    private void runMcpAction(String action, String name) {
        if (!mcpBusy.add(name)) return;
        renderMcp();
        final String expRev = mcpRev;
        page.runIo(() -> {
            NativeExtClient.OpResult r = NativeExtClient.mcpAction(page.appCtx, action, name, expRev);
            page.postUi(() -> {
                mcpBusy.remove(name);
                if (!r.currentRevision().isEmpty()) mcpRev = r.currentRevision();
                if (r.ok()) { page.toast(NativeTheme.t("完成")); page.onMutated("/api/ext/mcp/" + action); }
                else page.toast(r.conflict() ? NativeTheme.t("配置已在别处修改，已刷新列表，请重新操作") : NativeTheme.f("失败：{0}", r.message()));
                loadMcp();
            });
        }, () -> { mcpBusy.remove(name); renderMcp(); });
    }

    private void openMcpEdit(String name) {
        if (mcpSaving) return;
        final int seq = ++mcpEditSeq;
        page.runIo(() -> {
            NativeExtClient.McpDetailResult r = NativeExtClient.fetchMcpDetail(page.appCtx, name);
            page.postUi(() -> {
                if (seq != mcpEditSeq || !page.visible || mcpSaving) return;
                if (!r.ok() || r.detail() == null) { page.toast(NativeTheme.f("打不开编辑：{0}", r.error())); return; }
                openMcpFormDialog(r.detail());
            });
        }, null);
    }

    private void openMcpFormDialog(ExtManageModels.McpDetail editing) {
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        boolean isEdit = editing != null;
        FormControlsKit.GoldenDialog d = new FormControlsKit.GoldenDialog(
            ctx, t, isEdit ? (NativeTheme.t("编辑") + " · " + editing.name()) : NativeTheme.t("添加 MCP 服务器"));

        final String[] curTr = { isEdit ? editing.transport() : "stdio" };
        final String[] formRev = { isEdit && !editing.revision().isEmpty() ? editing.revision() : mcpRev };
        final Set<String> dropEnv = new LinkedHashSet<>(), dropHdr = new LinkedHashSet<>();
        ExtMcpCmdsHelper.McpFormFields f = ExtMcpCmdsHelper.populateMcpForm(ctx, t, d.body(), editing, curTr, dropEnv, dropHdr);

        d.addFooterButton(NativeTheme.t("取消"), "ghost", d::dismiss);
        TextView submitBtn = d.addFooterButton(isEdit ? NativeTheme.t("保存修改") : NativeTheme.t("添加"), "primary", null);
        submitBtn.setOnClickListener(v -> {
            if (mcpSaving) return;
            String nm = ExtMcpCmdsHelper.textOf(f.nameEt()).trim();
            String tg = ExtMcpCmdsHelper.textOf(f.targetEt()).trim();
            String tr = curTr[0];
            ExtManageModels.ParsedKv kv = ExtManageModels.parseEnvOrHeaders(ExtMcpCmdsHelper.textOf(f.envEt()));
            ExtManageModels.McpValidation val = ExtManageModels.validateMcpForm(nm, tr, tg, kv);
            if (!val.ok()) {
                String msg = val.errorArg().isEmpty() ? NativeTheme.t(val.errorKey()) : NativeTheme.f(val.errorKey(), val.errorArg());
                f.errTv().setText(msg); f.errTv().setVisibility(View.VISIBLE);
                return;
            }
            f.errTv().setVisibility(View.GONE);
            Runnable doSubmit = () -> submitMcpForm(
                d, submitBtn, f.errTv(), isEdit ? editing.name() : null, nm, tr, tg, kv, dropEnv, dropHdr, formRev);
            if (isEdit) {
                List<String> dropped = ExtManageModels.droppedHeadersOnStdioSwitch(tr, editing.headerNames(), dropHdr);
                if (!dropped.isEmpty()) {
                    showSubConfirm(NativeTheme.t("保存修改"),
                        NativeTheme.f("stdio 不保存请求头：{0} 会被丢掉，继续吗？", ExtPageHelper.joinList(dropped)),
                        NativeTheme.t("继续"), doSubmit);
                    return;
                }
            }
            doSubmit.run();
        });
        page.showDialog(d);
    }

    private void submitMcpForm(
        FormControlsKit.GoldenDialog d, TextView btn, TextView errTv, String origName, String newName,
        String tr, String target, ExtManageModels.ParsedKv kv, Set<String> dropEnv, Set<String> dropHdr, String[] formRev
    ) {
        boolean isEdit = origName != null;
        Map<String, Object> payload = isEdit
            ? ExtManageModels.buildEditMcpPayload(origName, newName, tr, target, kv, dropEnv, dropHdr)
            : ExtManageModels.buildAddMcpPayload(newName, tr, target, kv);
        String expRev = (formRev != null && !formRev[0].isEmpty()) ? formRev[0] : mcpRev;
        if (!expRev.isEmpty()) payload.put("expectedRevision", expRev);
        mcpSaving = true; btn.setEnabled(false); btn.setAlpha(0.45f);
        page.runIo(() -> {
            NativeExtClient.OpResult r = isEdit ? NativeExtClient.editMcp(page.appCtx, payload) : NativeExtClient.addMcp(page.appCtx, payload);
            page.postUi(() -> {
                mcpSaving = false; btn.setEnabled(true); btn.setAlpha(1f);
                if (!r.currentRevision().isEmpty()) {
                    mcpRev = r.currentRevision();
                    if (formRev != null) formRev[0] = r.currentRevision();
                }
                if (!r.ok()) {
                    if (r.conflict()) loadMcp();
                    String err = r.conflict()
                        ? NativeTheme.t("配置已在别处修改，已获取最新版本，请核对后再次点击提交")
                        : (isEdit ? NativeTheme.f("编辑失败：{0}", r.message()) : NativeTheme.f("添加失败：{0}", r.message()));
                    if (d.isShowing()) { errTv.setText(err); errTv.setVisibility(View.VISIBLE); }
                    else page.toast(err);
                    return;
                }
                if (d.isShowing()) d.dismiss();
                page.toast(isEdit ? NativeTheme.f("已保存修改 {0}", newName) : NativeTheme.f("已添加 {0}", newName));
                page.onMutated(isEdit ? "/api/ext/mcp/edit" : "/api/ext/mcp/add");
                loadMcp();
            });
        }, () -> { mcpSaving = false; btn.setEnabled(true); btn.setAlpha(1f); });
    }

    private void showSubConfirm(String title, String message, String okLabel, Runnable onOk) {
        dismissSubConfirm();
        FormControlsKit.GoldenDialog cd = ExtMcpCmdsHelper.buildSubConfirmDialog(
            page.getContext(), page.theme, title, message, okLabel, onOk);
        subConfirmDialog = cd;
        cd.setOnDismiss(() -> { if (subConfirmDialog == cd) subConfirmDialog = null; });
        cd.show();
    }

    private void dismissSubConfirm() {
        FormControlsKit.GoldenDialog cd = subConfirmDialog;
        subConfirmDialog = null;
        if (cd != null) {
            try { if (cd.isShowing()) cd.dismiss(); } catch (IllegalArgumentException ignored) { /* teardown */ }
        }
    }
}
