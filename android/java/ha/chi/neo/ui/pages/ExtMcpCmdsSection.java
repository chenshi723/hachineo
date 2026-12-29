package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ExtLifecyclePolicy;
import ha.chi.neo.ui.model.ExtManageModels;
import ha.chi.neo.ui.net.NativeExtClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiColorTokens;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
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
    private final PageShellKit.BannerView mcpStaleBanner;
    private final FormControlsKit.SearchBox mcpSearchBox;
    private final PageShellKit.FilterChipStrip mcpFilterStrip;
    private final Set<String> mcpBusy = new HashSet<>(), cmdBusy = new HashSet<>();
    private final ExtLifecyclePolicy.CommandContextState cmdState = new ExtLifecyclePolicy.CommandContextState();
    private final ExtLifecyclePolicy.RevisionListState<ExtManageModels.McpItem> mcpState = new ExtLifecyclePolicy.RevisionListState<>();
    private List<PageShellKit.FilterChipStrip.ChipSpec> lastMcpChips = List.of();
    private String cmdScope = "user", mcpFilter = "", mcpQuery = "";
    private boolean mcpSaving, cmdSaving;
    private FormControlsKit.GoldenDialog subConfirmDialog, activeCmdDialog;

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
        mcpHeader = new PageShellKit.SectionHeader(ctx, t, "ic_plug", UiColorTokens.CAT_PURPLE, "", null);
        mcpStaleBanner = new PageShellKit.BannerView(ctx, t, "warn", "");
        mcpStaleBanner.setVisibility(View.GONE);
        mcpSearchBox = new FormControlsKit.SearchBox(ctx, t, NativeTheme.t("搜索"));
        mcpSearchBox.setHeightDp(36);
        mcpSearchBox.setOnTextChanged(q -> { mcpQuery = q == null ? "" : q; renderMcp(); });
        mcpFilterStrip = new PageShellKit.FilterChipStrip(ctx, t);
        mcpFilterStrip.setVisibility(View.GONE);
        mcpFilterStrip.setOnSelect(id -> { mcpFilter = id; renderMcp(); });
        mcpList = new PageShellKit.CardList(ctx, t);
        mcpRoot.addView(mcpHeader);
        mcpRoot.addView(mcpStaleBanner, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(8)));
        mcpRoot.addView(mcpSearchBox, ExtPageHelper.llp(MP, t.dp(36), 0, 0, 0, t.dp(8)));
        mcpRoot.addView(mcpFilterStrip, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(10)));
        mcpRoot.addView(mcpList, new LinearLayout.LayoutParams(MP, WC));
        syncStaticCopy();
    }

    LinearLayout commandsRoot() { return cmdsRoot; }
    LinearLayout mcpRoot() { return mcpRoot; }
    int commandsCount() { return cmdState.loaded() ? cmdState.data().totalCount() : -1; }
    int mcpCount() { return mcpState.loaded() && mcpState.loadError().isEmpty() ? mcpState.items().size() : -1; }
    void loadAllOnEnter() { loadCommands(); loadMcp(); }
    void onLeave() { cmdState.invalidateLoads(); mcpState.invalidateLoads(); activeCmdDialog = null; dismissSubConfirm(); }
    boolean onBackPressed() { if (subConfirmDialog != null && subConfirmDialog.isShowing()) { dismissSubConfirm(); return true; } return false; }
    void onLanguageChanged() { syncStaticCopy(); renderCommands(); renderMcp(); }

    void applyTheme(NativeTheme t) {
        cmdsHeader.setIcon("ic_slash", t.accent); cmdsHeader.applyTheme(t); cmdScopeBar.applyTheme(t); cmdsList.applyTheme(t);
        mcpHeader.setIcon("ic_plug", UiColorTokens.CAT_PURPLE); mcpHeader.applyTheme(t); mcpStaleBanner.applyTheme(t);
        mcpSearchBox.applyTheme(t); mcpFilterStrip.applyTheme(t); mcpList.applyTheme(t);
        renderCommands(); renderMcp();
    }

    private void syncStaticCopy() {
        cmdsHeader.setTitle(NativeTheme.t("常用指令"));
        cmdsHeader.setAction(NativeTheme.t("新建指令"), () -> openCommandDialog(null, cmdState.bindRow(cmdScope, "")));
        cmdsHeader.setSubtitle(NativeTheme.isCodex()
            ? NativeTheme.t("常发的长提示存成一条指令，输入框里打 / 就能选。/指令名 后面跟的话会填进正文里的 $ARGUMENTS，发给 Codex 时由网关自动展开。")
            : NativeTheme.t("常发的长提示存成一条指令，输入框里打 / 就能选。/指令名 后面跟的话会填进正文里的 $ARGUMENTS，发给 Antigravity 时由网关自动展开。"));
        mcpHeader.setTitle(NativeTheme.t("MCP 服务器"));
        mcpHeader.setAction(NativeTheme.t("添加 MCP 服务器"), () -> openMcpFormDialog(null));
        mcpSearchBox.setHint(NativeTheme.t("搜索"));
    }

    private String currentHostCwd() { return page.host != null ? page.host.currentCwd() : ""; }

    // ── 常用指令（H10：切项目即清空旧行并绑定上下文代次） ───────────────────

    void loadCommands() {
        if (!page.visible || page.destroyed) return;
        final String cwd = currentHostCwd();
        boolean switched = cmdState.onWorkspaceObserved(cwd);
        if (switched) { cmdBusy.clear(); dismissSubConfirm(); if (activeCmdDialog != null && activeCmdDialog.isShowing()) page.dismissDialog(); activeCmdDialog = null; renderCommands(); }
        final int seq = cmdState.beginLoad(cwd);
        page.runIo(() -> {
            NativeExtClient.CommandsResult r = NativeExtClient.fetchCommands(page.appCtx, cwd);
            page.postUi(() -> {
                if (!page.visible) return;
                if (!r.ok() || r.data() == null) {
                    if (!cmdState.onLoadFailure(seq, r.error())) return;
                    if (cmdState.loaded()) page.toast(r.error());
                    else renderCommands();
                    return;
                }
                if (!cmdState.onLoadSuccess(seq, r.data())) return;
                renderCommands(); page.syncSummaryAndChrome();
            });
        }, null);
    }

    private void renderCommands() {
        cmdsList.clearRows();
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        if (!cmdState.loadError().isEmpty() && !cmdState.loaded()) {
            cmdsList.addRow(ExtPageHelper.makeErrRow(ctx, t, cmdState.loadError(), this::loadCommands));
            return;
        }
        ExtManageModels.CommandsResponse data = cmdState.data();
        cmdScopeBar.setOptions(ExtMcpCmdsHelper.buildCmdScopeOptions(data));
        cmdScopeBar.setSelected(cmdScope);
        if (!cmdState.loaded()) { ExtPageHelper.addNoticeRow(cmdsList, ctx, t, UiCopy.loading()); return; }
        ExtManageModels.CmdScope sc = data.scope(cmdScope);
        if (sc == null) { ExtPageHelper.addNoticeRow(cmdsList, ctx, t, UiCopy.loading()); return; }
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
            ExtLifecyclePolicy.CommandContextState.BoundTarget bound = cmdState.bindRow(cmdScope, c.name());
            cmdsList.addRow(ExtMcpCmdsHelper.buildCommandRow(ctx, t, c, dis,
                () -> { if (page.host != null) page.host.insertDraft("/" + c.name()); },
                () -> openCommandDialog(c, bound),
                () -> {
                    FormControlsKit.GoldenDialog cd = ExtPageHelper.buildConfirmDialog(ctx, t, UiCopy.delete(), NativeTheme.f("删除指令 /{0}？", c.name()), UiCopy.delete(), "danger", () -> deleteCommand(bound));
                    activeCmdDialog = cd; page.showDialog(cd);
                }));
        }
    }

    private void openCommandDialog(ExtManageModels.CmdItem editing, ExtLifecyclePolicy.CommandContextState.BoundTarget bound) {
        if (cmdSaving || !cmdState.isTargetStillValid(bound, currentHostCwd())) return;
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        String title = editing == null ? NativeTheme.t("新建指令") : (NativeTheme.t("修改") + " /" + editing.name());
        FormControlsKit.GoldenDialog d = new FormControlsKit.GoldenDialog(ctx, t, title);
        ExtMcpCmdsHelper.CmdFormFields f = ExtMcpCmdsHelper.populateCommandForm(ctx, t, d.body(), editing);
        d.addFooterButton(UiCopy.cancel(), "ghost", d::dismiss);
        TextView saveBtn = d.addFooterButton(editing != null ? NativeTheme.t("保存修改") : NativeTheme.t("添加"), "primary", null);
        saveBtn.setOnClickListener(v -> {
            if (cmdSaving) return;
            if (!cmdState.isTargetStillValid(bound, currentHostCwd())) {
                if (d.isShowing()) d.dismiss();
                page.toast(NativeTheme.t("当前项目已切换，请重新操作"));
                loadCommands(); return;
            }
            String nm = ExtMcpCmdsHelper.textOf(f.nameEt()), bd = ExtMcpCmdsHelper.textOf(f.bodyEt());
            String valErr = ExtManageModels.validateCommand(nm, bd);
            if (!valErr.isEmpty()) { f.errTv().setText(NativeTheme.t(valErr)); f.errTv().setVisibility(View.VISIBLE); return; }
            f.errTv().setVisibility(View.GONE);
            Map<String, Object> payload = ExtManageModels.buildSaveCommandPayload(
                bound.scope(), bound.workspace(), nm, editing == null ? "" : editing.name(),
                ExtMcpCmdsHelper.textOf(f.descEt()), ExtMcpCmdsHelper.textOf(f.hintEt()), bd);
            cmdSaving = true; saveBtn.setEnabled(false); saveBtn.setAlpha(0.45f);
            page.runActionIo(() -> {
                NativeExtClient.CmdSaveResult r = NativeExtClient.saveCommand(page.appCtx, payload);
                page.postUi(() -> {
                    cmdSaving = false; saveBtn.setEnabled(true); saveBtn.setAlpha(1f);
                    if (!r.ok()) {
                        String err = UiCopy.saveFailed(NativeTheme.t(r.error()));
                        if (d.isShowing()) { f.errTv().setText(err); f.errTv().setVisibility(View.VISIBLE); } else page.toast(err);
                        return;
                    }
                    if (d.isShowing()) d.dismiss();
                    page.toast(NativeTheme.f("已保存 /{0}，输入框里打 / 就能用", r.name()));
                    page.onMutated("/api/commands/save");
                    loadCommands();
                });
            }, () -> { cmdSaving = false; saveBtn.setEnabled(true); saveBtn.setAlpha(1f); });
        });
        activeCmdDialog = d; page.showDialog(d);
    }

    private void deleteCommand(ExtLifecyclePolicy.CommandContextState.BoundTarget bound) {
        if (!cmdState.isTargetStillValid(bound, currentHostCwd())) {
            page.toast(NativeTheme.t("当前项目已切换，请重新操作")); loadCommands(); return;
        }
        String name = bound.itemName();
        if (cmdSaving || name.isEmpty() || !cmdBusy.add(name)) return;
        renderCommands();
        Map<String, Object> payload = ExtManageModels.buildDeleteCommandPayload(bound.scope(), bound.workspace(), name);
        page.runActionIo(() -> {
            NativeExtClient.OpResult r = NativeExtClient.deleteCommand(page.appCtx, payload);
            page.postUi(() -> {
                cmdBusy.remove(name);
                if (!r.ok()) page.toast(r.message()); else page.onMutated("/api/commands/del");
                renderCommands(); loadCommands();
            });
        }, () -> { cmdBusy.remove(name); renderCommands(); });
    }

    // ── MCP 服务器（H09 不可拆分快照 + M01 双向丢弃确认 + M05 保草稿 + M11 交互代次） ──

    void loadMcp() {
        if (!page.visible || page.destroyed) return;
        final int seq = mcpState.beginLoad();
        if (!mcpState.loaded()) renderMcp();
        page.runIo(() -> {
            NativeExtClient.McpListResult r = NativeExtClient.fetchMcpList(page.appCtx);
            page.postUi(() -> {
                if (seq != mcpState.currentLoadSeq() || !page.visible) return;
                if (!r.ok()) {
                    mcpState.onLoadFailure(seq, r.error());
                    if (!mcpState.items().isEmpty()) page.toast(r.error());
                    renderMcp(); page.syncSummaryAndChrome();
                    return;
                }
                mcpState.onLoadSuccess(seq, r.items(), r.revision());
                renderMcp(); page.syncSummaryAndChrome();
            });
        }, null);
    }

    private void renderMcp() {
        mcpList.clearRows();
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        if (mcpState.staleConflict()) {
            mcpStaleBanner.setBanner("warn", NativeTheme.t("配置已在别处修改且刷新未完成，已暂禁操作，请先重试刷新"));
            mcpStaleBanner.setAction(UiCopy.retry(), this::loadMcp);
            mcpStaleBanner.setVisibility(View.VISIBLE);
        } else mcpStaleBanner.setVisibility(View.GONE);
        if (!mcpState.loaded()) {
            ExtPageHelper.addNoticeRow(mcpList, ctx, t, NativeTheme.isCodex()
                ? NativeTheme.t("正在读取 MCP 配置…") : NativeTheme.t("查询中…（要逐个试连，稍等几秒）"));
            return;
        }
        List<ExtManageModels.McpItem> items = mcpState.items();
        if (!mcpState.loadError().isEmpty() && items.isEmpty()) {
            mcpList.addRow(ExtPageHelper.makeErrRow(ctx, t, mcpState.loadError(), this::loadMcp));
            mcpFilterStrip.setVisibility(View.GONE); return;
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = ExtMcpCmdsHelper.buildMcpFilterSpecs(items);
        mcpFilter = ExtPageHelper.applyFilterChips(mcpFilterStrip, specs, lastMcpChips, mcpFilter);
        if (specs.size() > 2 || !mcpFilter.isEmpty()) lastMcpChips = List.copyOf(specs);
        List<ExtManageModels.McpItem> shown = ExtManageModels.filterMcp(items, mcpFilter, mcpQuery);
        if (shown.isEmpty()) {
            ExtPageHelper.addNoticeRow(mcpList, ctx, t, items.isEmpty() ? NativeTheme.t("还没有 MCP 服务器。") : NativeTheme.t("没有匹配项"));
            return;
        }
        ExtMcpCmdsHelper.McpRowActions actions = new ExtMcpCmdsHelper.McpRowActions() {
            @Override public void onEnable(ExtManageModels.McpItem m) {
                if (!mcpState.canMutateRow()) return;
                page.showConfirm(UiCopy.enable(), NativeTheme.f("启用 MCP 服务器 {0}？会加回这条：{1}", m.name(), m.target().isEmpty() ? "?" : m.target()),
                    UiCopy.enable(), "primary", () -> runMcpAction("enable", m.name()));
            }
            @Override public void onDisable(ExtManageModels.McpItem m) {
                if (!mcpState.canMutateRow()) return;
                page.showConfirm(UiCopy.disable(), NativeTheme.f("停用 MCP 服务器 {0}？它的设置会先存起来，随时能启用。", m.name()),
                    UiCopy.disable(), "primary", () -> runMcpAction("disable", m.name()));
            }
            @Override public void onEdit(ExtManageModels.McpItem m) { if (mcpState.canMutateRow()) openMcpEdit(m.name()); }
            @Override public void onForget(ExtManageModels.McpItem m) {
                if (!mcpState.canMutateRow()) return;
                page.showConfirm(NativeTheme.t("移除"), NativeTheme.f("删掉停用着的 MCP 服务器 {0}？删了就不能一键启用了。", m.name()),
                    NativeTheme.t("移除"), "danger", () -> runMcpAction("forget", m.name()));
            }
            @Override public void onRemove(ExtManageModels.McpItem m) {
                if (!mcpState.canMutateRow()) return;
                page.showConfirm(NativeTheme.t("移除"), NativeTheme.f("移除 MCP 服务器 {0}？", m.name()),
                    NativeTheme.t("移除"), "danger", () -> runMcpAction("remove", m.name()));
            }
        };
        boolean readOnlyStale = mcpState.staleConflict();
        for (ExtManageModels.McpItem m : shown) {
            mcpList.addRow(ExtMcpCmdsHelper.buildMcpRow(ctx, t, m, readOnlyStale || mcpBusy.contains(m.name()) || mcpSaving, actions));
        }
    }

    private void runMcpAction(String action, String name) {
        if (!mcpState.canMutateRow() || !mcpBusy.add(name)) return;
        renderMcp();
        final String expRev = mcpState.revision();
        page.runActionIo(() -> {
            NativeExtClient.OpResult r = NativeExtClient.mcpAction(page.appCtx, action, name, expRev);
            page.postUi(() -> {
                mcpBusy.remove(name);
                // H09：绝不把 409 的最新 revision 单独赋给旧列表，只标只读待刷新并由同代 GET 原子更新
                if (r.conflict()) mcpState.markConflictStale();
                if (r.ok()) { page.toast(UiCopy.done()); page.onMutated("/api/ext/mcp/" + action); }
                else page.toast(r.conflict() ? NativeTheme.t("配置已在别处修改，已刷新列表，请重新操作") : UiCopy.failed(r.message()));
                renderMcp(); loadMcp();
            });
        }, () -> { mcpBusy.remove(name); renderMcp(); });
    }

    private void openMcpEdit(String name) {
        if (mcpSaving || !mcpState.canMutateRow()) return;
        final int token = page.beginAsyncDetailDialog();
        page.runActionIo(() -> {
            NativeExtClient.McpDetailResult r = NativeExtClient.fetchMcpDetail(page.appCtx, name);
            page.postUi(() -> {
                if (!page.canPresentAsyncDetail(token, mcpSaving)) return;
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
        // H09：弹窗修订号与列表快照彻底隔离
        final String[] formRev = { isEdit && !editing.revision().isEmpty() ? editing.revision() : mcpState.revision() };
        final ExtManageModels.McpDetail[] curDetail = { editing };
        final Set<String> dropEnv = new LinkedHashSet<>(), dropHdr = new LinkedHashSet<>();
        ExtMcpCmdsHelper.McpFormFields f = ExtMcpCmdsHelper.populateMcpForm(ctx, t, d.body(), editing, curTr, dropEnv, dropHdr);

        d.addFooterButton(UiCopy.cancel(), "ghost", d::dismiss);
        TextView submitBtn = d.addFooterButton(isEdit ? NativeTheme.t("保存修改") : NativeTheme.t("添加"), "primary", null);
        submitBtn.setOnClickListener(v -> {
            if (mcpSaving) return;
            String nm = ExtMcpCmdsHelper.textOf(f.nameEt()).trim(), tg = ExtMcpCmdsHelper.textOf(f.targetEt()).trim(), tr = curTr[0];
            ExtManageModels.ParsedKv kv = ExtManageModels.parseEnvOrHeaders(ExtMcpCmdsHelper.textOf(f.envEt()));
            ExtManageModels.McpValidation val = ExtManageModels.validateMcpForm(nm, tr, tg, kv);
            if (!val.ok()) {
                String msg = val.errorArg().isEmpty() ? NativeTheme.t(val.errorKey()) : NativeTheme.f(val.errorKey(), val.errorArg());
                f.errTv().setText(msg); f.errTv().setVisibility(View.VISIBLE); return;
            }
            f.errTv().setVisibility(View.GONE);
            Runnable doSubmit = () -> submitMcpForm(d, submitBtn, f, curDetail, curTr, nm, tr, tg, kv, dropEnv, dropHdr, formRev);
            String warnMsg = ExtMcpCmdsHelper.buildTransportSwitchWarning(tr, curDetail[0], dropEnv, dropHdr);
            if (!warnMsg.isEmpty()) {
                showSubConfirm(NativeTheme.t("保存修改"), warnMsg, UiCopy.cont(), doSubmit);
                return;
            }
            doSubmit.run();
        });
        activeCmdDialog = null; page.showDialog(d);
    }

    private void submitMcpForm(
        FormControlsKit.GoldenDialog d, TextView btn, ExtMcpCmdsHelper.McpFormFields f,
        ExtManageModels.McpDetail[] curDetail, String[] curTr, String newName,
        String tr, String target, ExtManageModels.ParsedKv kv, Set<String> dropEnv, Set<String> dropHdr, String[] formRev
    ) {
        String origName = curDetail[0] != null ? curDetail[0].name() : null;
        boolean isEdit = origName != null;
        Map<String, Object> payload = isEdit
            ? ExtManageModels.buildEditMcpPayload(origName, newName, tr, target, kv, dropEnv, dropHdr)
            : ExtManageModels.buildAddMcpPayload(newName, tr, target, kv);
        final String initRev = (formRev != null && !formRev[0].isEmpty()) ? formRev[0] : mcpState.revision();
        mcpSaving = true; btn.setEnabled(false); btn.setAlpha(0.45f);
        page.runActionIo(() -> {
            String expRev = initRev;
            if (NativeTheme.isCodex() && expRev.isEmpty()) {
                NativeExtClient.McpListResult latestList = NativeExtClient.fetchMcpList(page.appCtx);
                if (!latestList.ok()) {
                    page.postUi(() -> {
                        mcpSaving = false; btn.setEnabled(true); btn.setAlpha(1f);
                        String err = NativeTheme.f("获取配置版本失败：{0}", latestList.error());
                        if (d.isShowing()) { f.errTv().setText(err); f.errTv().setVisibility(View.VISIBLE); } else page.toast(err);
                    });
                    return;
                }
                expRev = latestList.revision();
            }
            if (!expRev.isEmpty()) payload.put("expectedRevision", expRev);
            NativeExtClient.OpResult r = isEdit ? NativeExtClient.editMcp(page.appCtx, payload) : NativeExtClient.addMcp(page.appCtx, payload);
            NativeExtClient.McpDetailResult latestDet = (isEdit && r.conflict()) ? NativeExtClient.fetchMcpDetail(page.appCtx, origName) : null;
            page.postUi(() -> {
                mcpSaving = false; btn.setEnabled(true); btn.setAlpha(1f);
                if (!r.ok()) {
                    if (r.conflict()) {
                        mcpState.markConflictStale(); renderMcp(); loadMcp();
                        if (!isEdit && formRev != null && !r.currentRevision().isEmpty()) formRev[0] = r.currentRevision();
                        if (isEdit && latestDet != null) {
                            if (latestDet.notFound()) {
                                if (d.isShowing()) d.dismiss();
                                page.toast(NativeTheme.t("这条 MCP 已在别处被移除，已刷新列表"));
                                return;
                            }
                            if (ExtLifecyclePolicy.decideConflictDetailAction(latestDet.ok(), latestDet.detail() != null, false)
                                    == ExtLifecyclePolicy.ConflictDetailAction.KEEP_DRAFT_RETRY) {
                                String err = NativeTheme.f("配置已在别处修改，刷新最新内容失败：{0}（请重试）", latestDet.error());
                                if (d.isShowing()) { f.errTv().setText(err); f.errTv().setVisibility(View.VISIBLE); } else page.toast(err);
                                return;
                            }
                            curDetail[0] = latestDet.detail();
                            if (formRev != null) formRev[0] = latestDet.detail().revision();
                            ExtMcpCmdsHelper.applyRefreshedMcpDetail(page.getContext(), page.theme, f, latestDet.detail(), curTr, dropEnv, dropHdr);
                        }
                    }
                    String err = ExtMcpCmdsHelper.formatMcpSubmitError(isEdit, r.conflict(), r.message());
                    if (d.isShowing()) { f.errTv().setText(err); f.errTv().setVisibility(View.VISIBLE); } else page.toast(err);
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
        FormControlsKit.GoldenDialog cd = ExtMcpCmdsHelper.buildSubConfirmDialog(page.getContext(), page.theme, title, message, okLabel, onOk);
        subConfirmDialog = cd; cd.setOnDismiss(() -> { if (subConfirmDialog == cd) subConfirmDialog = null; }); cd.show();
    }

    private void dismissSubConfirm() {
        FormControlsKit.GoldenDialog cd = subConfirmDialog; subConfirmDialog = null;
        ExtPageHelper.safeDismiss(cd);
    }
}
