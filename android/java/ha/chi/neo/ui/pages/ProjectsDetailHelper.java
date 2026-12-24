package ha.chi.neo.ui.pages;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 项目详情页分区视图渲染（顶栏、默认设置/MCP、文件、记忆、对话与定时任务；从 ProjectsPageView 拆分）。 */
final class ProjectsDetailHelper {
    private static final int MP = ProjectsPageHelper.MP;
    private static final int WC = ProjectsPageHelper.WC;
    private static final int MAX_FILES = 12;
    private static final int MAX_SESSIONS = 30;

    interface DetailActions extends ProjectsPageHelper.QuickStripActions {
        void onLeaveDetail();
        void onOpenMenu(View anchor, ProjectModels.ProjectSummary p);
        void onRetryDetail();
        void onBuildInstr(Context ctx, LinearLayout root);
        void onOpenPopup(PopupWindow pop);
        void onPatchField(String pid, String key, String sel, boolean refreshProv);
        void onOpenPath(String path);
        void onOpenSession(String sid);
        void onOpenSched(String sub);
    }

    private ProjectsDetailHelper() {}

    static void renderDetail(
        Context ctx,
        NativeTheme theme,
        LinearLayout root,
        ProjectModels.ProjectSummary summary,
        ProjectModels.ProjectDetail detail,
        String detailErr,
        ProjectModels.ProviderModelsOption globalModels,
        Map<String, ProjectModels.ProviderModelsOption> browseCache,
        String loadingBrowseProv,
        ProjectModels.SchedBriefData schedData,
        DetailActions actions
    ) {
        LinearLayout bar = ProjectDialogs.hBox(ctx);
        bar.addView(
            ProjectDialogs.iconBtn(ctx, theme, "ic_chev_left", NativeTheme.t("返回"), theme.fg, 34, 7, v -> actions.onLeaveDetail()),
            ProjectDialogs.llp(theme.dp(34), theme.dp(34), 0, 0, theme.dp(4), 0));
        if (summary != null) {
            ImageView f = ProjectDialogs.iv(ctx);
            ThemeIcons.applyTo(f, "ic_folder", ProjectModels.parseHexColor(summary.color(), theme.accent));
            bar.addView(f, ProjectDialogs.llp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(6), 0));
        }
        TextView tt = ProjectDialogs.tv(ctx, theme, 17f, true, theme.fg);
        tt.setText(summary != null ? summary.name() : NativeTheme.t("项目"));
        tt.setSingleLine(true);
        tt.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(tt, new LinearLayout.LayoutParams(0, WC, 1f));
        if (summary != null) {
            TextView newChatBtn = PageShellKit.StyledButton.makeButton(
                ctx, theme, "+ " + NativeTheme.t("新对话"), "primary", true, () -> actions.onNewChat(summary));
            bar.addView(newChatBtn, ProjectDialogs.llp(WC, WC, theme.dp(8), 0, 0, 0));
            bar.addView(
                ProjectDialogs.iconBtn(ctx, theme, "ic_more_horiz", NativeTheme.t("更多"), theme.fgSub, 34, 7,
                    v -> actions.onOpenMenu(v, summary)),
                ProjectDialogs.llp(theme.dp(34), theme.dp(34), theme.dp(4), 0, 0, 0));
        }
        root.addView(bar, new LinearLayout.LayoutParams(MP, WC));
        if (detail == null) {
            View status = !detailErr.isEmpty()
                ? ProjectsPageHelper.banner(ctx, theme, "err", detailErr, actions::onRetryDetail)
                : ProjectDialogs.noticeTv(ctx, theme, NativeTheme.t("加载中…"));
            root.addView(status, ProjectDialogs.llp(MP, WC, 0, theme.dp(12), 0, 0));
            return;
        }
        ProjectModels.ProjectSummary proj = detail.project();
        TextView dp = ProjectDialogs.tv(ctx, theme, 12f, false, proj.exists() ? theme.fgMuted : theme.warnColor);
        dp.setTypeface(theme.monoTypeface);
        dp.setText(proj.exists() ? proj.path() : (proj.path() + " · " + NativeTheme.t("目录不在了")));
        root.addView(dp, ProjectDialogs.llp(MP, WC, 0, theme.dp(4), 0, theme.dp(10)));
        root.addView(
            ProjectsPageHelper.buildQuickStrip(ctx, theme, proj, false, detail.memoryCount(), actions),
            new LinearLayout.LayoutParams(MP, WC));

        actions.onBuildInstr(ctx, root);
        buildDefaultsAndMcpSection(ctx, theme, root, detail, proj, globalModels, browseCache, loadingBrowseProv, actions);
        buildFilesSection(ctx, theme, root, detail, proj, actions);
        buildMemoryAndSessionsAndSched(ctx, theme, root, detail, proj, schedData, actions);
    }

    private static void buildDefaultsAndMcpSection(
        Context ctx,
        NativeTheme theme,
        LinearLayout root,
        ProjectModels.ProjectDetail detail,
        ProjectModels.ProjectSummary proj,
        ProjectModels.ProviderModelsOption globalModels,
        Map<String, ProjectModels.ProviderModelsOption> browseCache,
        String loadingBrowseProv,
        DetailActions actions
    ) {
        PageShellKit.CardList card = ProjectsPageHelper.addSecCard(
            ctx, theme, root, "ic_sliders", NativeTheme.t("默认设置"), NativeTheme.t("（只管这个项目里新开的对话）"), null, null);
        ProjectModels.ProviderModelsOption gm = globalModels != null ? globalModels : ProjectModels.ProviderModelsOption.EMPTY;
        boolean en = !"zh".equals(ProjectDialogs.appLocale().getLanguage());
        String follow = NativeTheme.t("跟随全局");
        List<ProjectModels.ProviderChoice> usable = gm.usableProviders();
        if (usable.size() > 1 || !proj.provider().isEmpty()) {
            List<ProjectDialogs.PickOption> po = new ArrayList<>();
            po.add(new ProjectDialogs.PickOption("", follow));
            boolean has = proj.provider().isEmpty();
            for (ProjectModels.ProviderChoice pc : usable) {
                po.add(new ProjectDialogs.PickOption(pc.id(), pc.displayLabel(en)));
                if (pc.id().equals(proj.provider())) has = true;
            }
            if (!has) po.add(new ProjectDialogs.PickOption(proj.provider(), gm.providerLabel(proj.provider(), en)));
            String pLbl = proj.provider().isEmpty() ? follow : gm.providerLabel(proj.provider(), en);
            addPickRow(ctx, theme, card, proj.id(), NativeTheme.t("接口"), proj.provider(), pLbl, po, "provider", true, actions);
        }
        boolean provCustom = !proj.provider().isEmpty()
            && (globalModels == null || !proj.provider().equals(globalModels.globalProvider()));
        boolean modelsLoading = !proj.provider().isEmpty() && loadingBrowseProv.equals(proj.provider());
        ProjectModels.ProviderModelsOption am = provCustom
            ? browseCache.getOrDefault(proj.provider(), ProjectModels.ProviderModelsOption.EMPTY) : gm;
        List<ProjectDialogs.PickOption> mo = new ArrayList<>();
        mo.add(new ProjectDialogs.PickOption("", follow));
        boolean hasM = proj.model().isEmpty();
        for (ProjectModels.ModelChoice mc : am.models()) {
            mo.add(new ProjectDialogs.PickOption(mc.id(), mc.displayName()));
            if (mc.id().equals(proj.model())) hasM = true;
        }
        if (!hasM) mo.add(new ProjectDialogs.PickOption(proj.model(), ProjectModels.prettyModel(proj.model())));
        String mLbl = modelsLoading ? NativeTheme.t("加载中…")
            : (proj.model().isEmpty() ? follow : ProjectModels.prettyModel(proj.model()));
        if (modelsLoading) {
            card.addRow(ProjectDialogs.makeDropdownRow(ctx, theme, NativeTheme.t("型号"), mLbl, null));
        } else {
            addPickRow(ctx, theme, card, proj.id(), NativeTheme.t("型号"), proj.model(), mLbl, mo, "model", false, actions);
        }
        List<ProjectDialogs.PickOption> eo = new ArrayList<>();
        eo.add(new ProjectDialogs.PickOption("", follow));
        for (String lv : (!am.effortLevels().isEmpty() ? am : gm).effectiveEffortLevels()) {
            eo.add(new ProjectDialogs.PickOption(lv, lv));
        }
        String effortTitle = NativeTheme.isCodex() ? NativeTheme.t("推理力度") : NativeTheme.t("思考强度");
        addPickRow(ctx, theme, card, proj.id(), effortTitle, proj.effort(),
            proj.effort().isEmpty() ? follow : proj.effort(), eo, "effort", false, actions);

        List<ProjectDialogs.PickOption> pmo = new ArrayList<>();
        pmo.add(new ProjectDialogs.PickOption("", follow));
        for (String k : ProjectModels.PERM_MODES) {
            pmo.add(new ProjectDialogs.PickOption(k, NativeTheme.t(ProjectModels.permShortKey(k))));
        }
        String permLbl = proj.perm().isEmpty() ? follow : NativeTheme.t(ProjectModels.permShortKey(proj.perm()));
        addPickRow(ctx, theme, card, proj.id(), NativeTheme.t("权限模式"), proj.perm(), permLbl, pmo, "perm", false, actions);

        boolean cx = NativeTheme.isCodex();
        boolean hasMcp = detail.hasMcpFile(cx);
        String mcpDesc = detail.mcpServers().isEmpty()
            ? NativeTheme.t(cx ? "没有 .codex/config.toml；用的是全局的" : "没有 .mcp.json；用的是全局的")
            : NativeTheme.f(cx ? "项目自己的 .codex/config.toml：{0}" : "项目自己的 .mcp.json：{0}",
                String.join(NativeTheme.t("、"), detail.mcpServers()));
        ImageView ch = null;
        if (hasMcp) {
            ch = ProjectDialogs.iv(ctx);
            ThemeIcons.applyTo(ch, "ic_chev_right", theme.tokens.fg3Decor);
            ch.setLayoutParams(new LinearLayout.LayoutParams(theme.dp(16), theme.dp(16)));
        }
        LinearLayout mcpRow = ProjectDialogs.twoLineRow(ctx, theme, null, 0, NativeTheme.t("MCP 服务器"), true, mcpDesc, ch);
        if (hasMcp) {
            String mcpTarget = cx ? ProjectModels.joinPath(proj.path(), ".codex/config.toml") : detail.mcpFile();
            ProjectDialogs.clickable(mcpRow).setOnClickListener(v -> actions.onOpenPath(mcpTarget));
        }
        card.addRow(mcpRow);
    }

    private static void addPickRow(
        Context ctx, NativeTheme theme, PageShellKit.CardList card, String pid, String label,
        String curVal, String curLbl, List<ProjectDialogs.PickOption> opts, String key, boolean refreshProv,
        DetailActions actions
    ) {
        card.addRow(ProjectDialogs.makeDropdownRow(ctx, theme, label, curLbl, v -> {
            PopupWindow pop = ProjectDialogs.showPickerPopup(v, theme, opts, curVal, sel -> {
                if (!sel.equals(curVal)) actions.onPatchField(pid, key, sel, refreshProv);
            });
            actions.onOpenPopup(pop);
        }));
    }

    private static void buildFilesSection(
        Context ctx, NativeTheme theme, LinearLayout root,
        ProjectModels.ProjectDetail detail, ProjectModels.ProjectSummary proj, DetailActions actions
    ) {
        PageShellKit.CardList card = ProjectsPageHelper.addSecCard(
            ctx, theme, root, "ic_folder", NativeTheme.t("文件"), null, NativeTheme.t("在文件浏览器打开"),
            () -> actions.onOpenFiles(proj.path()));
        List<ProjectModels.ProjectFile> files = detail.files();
        if (files.isEmpty()) {
            card.addRow(ProjectDialogs.noticeTv(ctx, theme, NativeTheme.t("（空目录）")));
            return;
        }
        for (int i = 0, lim = Math.min(MAX_FILES, files.size()); i < lim; i++) {
            ProjectModels.ProjectFile f = files.get(i);
            LinearLayout row = ProjectDialogs.clickable(ProjectDialogs.hBox(ctx));
            row.setPadding(0, theme.dp(9), 0, theme.dp(9));
            ImageView ic = ProjectDialogs.iv(ctx);
            ThemeIcons.applyTo(ic, f.dir() ? "ic_folder" : "ic_file", f.dir() ? theme.accent : theme.tokens.fg3Decor);
            row.addView(ic, ProjectDialogs.llp(theme.dp(15), theme.dp(15), 0, 0, theme.dp(8), 0));
            TextView nt = ProjectDialogs.tv(ctx, theme, 13f, false, theme.fg);
            nt.setTypeface(theme.monoTypeface);
            nt.setText(f.dir() ? (f.name() + "/") : f.name());
            nt.setSingleLine(true);
            nt.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(nt, new LinearLayout.LayoutParams(0, WC, 1f));
            String sz = f.dir() ? "" : ProjectModels.formatSize(f.size());
            if (!sz.isEmpty()) {
                TextView st = ProjectDialogs.tv(ctx, theme, 11.5f, false, theme.fgMuted);
                st.setText(sz);
                row.addView(st, ProjectDialogs.llp(WC, WC, theme.dp(8), 0, 0, 0));
            }
            String full = ProjectModels.joinPath(proj.path(), f.name());
            row.setOnClickListener(v -> {
                if (f.dir()) actions.onOpenFiles(full);
                else actions.onOpenPath(full);
            });
            card.addRow(row);
        }
        if (files.size() > MAX_FILES) {
            TextView m = ProjectDialogs.clickable(ProjectDialogs.noticeTv(ctx, theme, NativeTheme.f("还有 {0} 项", files.size() - MAX_FILES)));
            m.setOnClickListener(v -> actions.onOpenFiles(proj.path()));
            card.addRow(m);
        }
    }

    private static void buildMemoryAndSessionsAndSched(
        Context ctx, NativeTheme theme, LinearLayout root,
        ProjectModels.ProjectDetail detail, ProjectModels.ProjectSummary proj,
        ProjectModels.SchedBriefData schedData, DetailActions actions
    ) {
        PageShellKit.CardList mem = ProjectsPageHelper.addSecCard(
            ctx, theme, root, "ic_bookmark", NativeTheme.isCodex() ? NativeTheme.t("指令与记忆") : NativeTheme.t("记忆"), null, null, null);
        View viewMemBtn = detail.memoryCount() > 0
            ? PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("查看"), "ghost", true, () -> actions.onOpenMemory(proj))
            : null;
        String memSub = NativeTheme.isCodex()
            ? NativeTheme.t("项目内的 AGENTS.md、.codex/* 文档与记忆")
            : NativeTheme.t("Claude 在这个项目里记下的事");
        mem.addRow(ProjectDialogs.twoLineRow(ctx, theme, null, 0, NativeTheme.f("{0} 条", detail.memoryCount()), true, memSub, viewMemBtn));

        List<ProjectModels.ProjectSession> ss = detail.sessions();
        PageShellKit.CardList sc = ProjectsPageHelper.addSecCard(
            ctx, theme, root, "ic_sessions", NativeTheme.t("对话"), NativeTheme.f("{0} 个", ss.size()), null, null);
        if (ss.isEmpty()) {
            sc.addRow(ProjectDialogs.noticeTv(ctx, theme, NativeTheme.t("还没有对话")));
        } else {
            for (int i = 0, lim = Math.min(MAX_SESSIONS, ss.size()); i < lim; i++) {
                ProjectModels.ProjectSession s = ss.get(i);
                LinearLayout row = ProjectDialogs.clickable(ProjectDialogs.twoLineRow(
                    ctx, theme, schedData.sids().contains(s.id()) ? "ic_tool_clock" : null, theme.tokens.fg3Decor,
                    s.title().isEmpty() ? NativeTheme.t("(无标题)") : s.title(), false, ProjectDialogs.formatRelTime(s.mtime()), null));
                row.setOnClickListener(v -> actions.onOpenSession(s.id()));
                sc.addRow(row);
            }
            if (ss.size() > MAX_SESSIONS) {
                sc.addRow(ProjectDialogs.noticeTv(ctx, theme, NativeTheme.f("还有 {0} 个", ss.size() - MAX_SESSIONS)));
            }
        }
        PageShellKit.CardList tc = ProjectsPageHelper.addSecCard(
            ctx, theme, root, "ic_tool_clock", NativeTheme.t("定时任务"), null, NativeTheme.t("新建"),
            () -> actions.onOpenSched("new:" + proj.id()));
        List<ProjectModels.SchedTaskBrief> tasks = detail.schedTasks();
        if (tasks.isEmpty()) {
            tc.addRow(ProjectDialogs.noticeTv(ctx, theme, NativeTheme.t("没有")));
        } else {
            for (ProjectModels.SchedTaskBrief tk : tasks) {
                LinearLayout row = ProjectDialogs.clickable(ProjectDialogs.twoLineRow(
                    ctx, theme, "ic_tool_clock", theme.tokens.fg3Decor, tk.name(), true, ProjectDialogs.formatFreqText(tk.freq()),
                    new PageShellKit.StatusPill(ctx, theme, tk.on() ? "acc" : "neutral", NativeTheme.t(tk.on() ? "开" : "关"), false)));
                row.setOnClickListener(v -> actions.onOpenSched(tk.id()));
                tc.addRow(row);
            }
        }
    }
}
