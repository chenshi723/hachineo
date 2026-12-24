package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;

/** 项目列表视图渲染与共用条带/横幅辅助（从 ProjectsPageView 拆分，保持单文件 <= 450 行）。 */
final class ProjectsPageHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    interface QuickStripActions {
        void onNewChat(ProjectModels.ProjectSummary p);
        void onOpenFiles(String path);
        void onOpenTerminal(String path);
        void onOpenGit(String path);
        void onOpenMemory(ProjectModels.ProjectSummary p);
    }

    interface ListActions extends QuickStripActions {
        void onNewProject();
        void onRetryList();
        void onOpenProject(String id);
        void onOpenMenu(View anchor, ProjectModels.ProjectSummary p);
    }

    private ProjectsPageHelper() {}

    static void renderList(
        Context ctx,
        NativeTheme theme,
        LinearLayout root,
        boolean listLoaded,
        String listErr,
        boolean wideGrid,
        ProjectModels.ProjectsListData listData,
        ProjectModels.SchedBriefData schedData,
        ListActions actions
    ) {
        int g3 = theme.dp(SkinPageMetrics.G3_DP);
        LinearLayout top = ProjectDialogs.hBox(ctx);
        TextView lead = ProjectDialogs.tv(ctx, theme, 13f, false, theme.fgMuted);
        lead.setText(NativeTheme.isCodex()
            ? NativeTheme.t("一个项目 = 一个工作目录，带自己的指令（AGENTS.md）、默认型号与权限。项目里开的对话都在这个目录里跑。")
            : NativeTheme.t("一个项目 = 一个工作目录，带自己的指令（GEMINI.md）、默认型号与权限。项目里开的对话都在这个目录里跑。"));
        lead.setLineSpacing(theme.dpF(3f), 1f);
        top.addView(lead, new LinearLayout.LayoutParams(0, WC, 1f));
        top.addView(
            PageShellKit.StyledButton.makeButton(ctx, theme, "+ " + NativeTheme.t("新建项目"), "primary", true, actions::onNewProject),
            ProjectDialogs.llp(WC, WC, theme.dp(10), 0, 0, 0));
        root.addView(top, ProjectDialogs.llp(MP, WC, 0, 0, 0, g3));

        if (!listLoaded && !listErr.isEmpty()) {
            root.addView(banner(ctx, theme, "err", NativeTheme.f("项目列表读取失败：{0}", listErr), actions::onRetryList));
            return;
        }
        if (!listLoaded) {
            root.addView(ProjectDialogs.noticeTv(ctx, theme, NativeTheme.t("加载中…")));
            return;
        }
        if (!listErr.isEmpty()) {
            root.addView(
                banner(ctx, theme, "warn", NativeTheme.f("刷新失败，显示的是上次读到的：{0}", listErr), actions::onRetryList),
                ProjectDialogs.llp(MP, WC, 0, 0, 0, g3));
        }
        List<ProjectModels.ProjectSummary> ps = listData.projects();
        if (ps.isEmpty()) {
            PageShellKit.CardList c = new PageShellKit.CardList(ctx, theme);
            PageShellKit.EmptyState es = new PageShellKit.EmptyState(
                ctx, theme, "ic_folder", NativeTheme.t("还没有项目。新建一个，或者把已有的目录收进来。"), "");
            es.setAction(NativeTheme.t("新建项目"), actions::onNewProject);
            c.addRow(es);
            root.addView(c);
            return;
        }
        if (!wideGrid) {
            for (int i = 0; i < ps.size(); i++) {
                root.addView(buildProjectCard(ctx, theme, ps.get(i), schedData, actions),
                    ProjectDialogs.llp(MP, WC, 0, i > 0 ? g3 : 0, 0, 0));
            }
            return;
        }
        for (int i = 0; i < ps.size(); i += 2) {
            LinearLayout row = ProjectDialogs.hBox(ctx);
            row.setGravity(Gravity.TOP);
            row.setClipChildren(false);
            row.setClipToPadding(false);
            row.addView(buildProjectCard(ctx, theme, ps.get(i), schedData, actions), new LinearLayout.LayoutParams(0, MP, 1f));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, MP, 1f);
            rlp.setMarginStart(g3);
            row.addView(i + 1 < ps.size() ? buildProjectCard(ctx, theme, ps.get(i + 1), schedData, actions) : new View(ctx), rlp);
            root.addView(row, ProjectDialogs.llp(MP, WC, 0, i > 0 ? g3 : 0, 0, 0));
        }
    }

    private static View buildProjectCard(
        Context ctx,
        NativeTheme theme,
        ProjectModels.ProjectSummary p,
        ProjectModels.SchedBriefData schedData,
        ListActions actions
    ) {
        LinearLayout card = ProjectDialogs.clickable(new LinearLayout(ctx));
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setClipToPadding(false);
        PageShellKit.applyCardChrome(card, theme, new GradientDrawable(), SkinPageMetrics.G3_DP, 12);

        LinearLayout head = ProjectDialogs.hBox(ctx);
        ImageView fold = ProjectDialogs.iv(ctx);
        ThemeIcons.applyTo(fold, "ic_folder", ProjectModels.parseHexColor(p.color(), theme.accent));
        head.addView(fold, ProjectDialogs.llp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(8), 0));
        TextView nt = ProjectDialogs.tv(ctx, theme, 15.5f, true, theme.fg);
        nt.setText(p.name());
        nt.setSingleLine(true);
        nt.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(nt, new LinearLayout.LayoutParams(0, WC, 1f));
        head.addView(ProjectDialogs.iconBtn(
            ctx, theme, "ic_more_horiz", NativeTheme.t("更多"), theme.tokens.fg3Decor, 30, 6, v -> actions.onOpenMenu(v, p)));
        card.addView(head, new LinearLayout.LayoutParams(MP, WC));

        TextView pt = ProjectDialogs.tv(ctx, theme, 12f, false, theme.fgMuted);
        pt.setTypeface(theme.monoTypeface);
        pt.setSingleLine(true);
        pt.setEllipsize(TextUtils.TruncateAt.START);
        pt.setText(p.path());
        card.addView(pt, ProjectDialogs.llp(MP, WC, 0, theme.dp(4), 0, 0));

        int sc = schedData.tasksForProject(p.id()).size();
        String meta = ProjectModels.formatProjectSummary(
            p, NativeTheme.f("{0} 个对话", p.sessions()), ProjectDialogs.formatRelTime(p.activityTime()), NativeTheme.t("目录不在了"))
            + (p.memory() > 0 ? (" · " + NativeTheme.t("记忆") + " " + p.memory()) : "")
            + (sc > 0 ? (" · " + NativeTheme.t("定时任务") + " " + sc) : "");
        TextView mt = ProjectDialogs.tv(ctx, theme, 12f, false, p.exists() ? theme.fgSub : theme.warnColor);
        mt.setText(meta);
        mt.setMaxLines(2);
        mt.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(mt, ProjectDialogs.llp(MP, WC, 0, theme.dp(5), 0, theme.dp(8)));
        card.addView(buildQuickStrip(ctx, theme, p, true, 0, actions), new LinearLayout.LayoutParams(MP, WC));
        card.setOnClickListener(v -> actions.onOpenProject(p.id()));
        card.setOnLongClickListener(v -> {
            actions.onOpenMenu(v, p);
            return true;
        });
        return card;
    }

    static PageShellKit.CardList addSecCard(
        Context ctx, NativeTheme theme, LinearLayout root, String ic, String title, String sub, String act, Runnable onAct
    ) {
        PageShellKit.SectionHeader hdr = new PageShellKit.SectionHeader(ctx, theme, ic, theme.accent, title, sub);
        if (act != null && onAct != null) hdr.setAction(act, onAct);
        root.addView(hdr);
        PageShellKit.CardList card = new PageShellKit.CardList(ctx, theme);
        root.addView(card, new LinearLayout.LayoutParams(MP, WC));
        return card;
    }

    static HorizontalScrollView buildQuickStrip(
        Context ctx,
        NativeTheme theme,
        ProjectModels.ProjectSummary p,
        boolean withNewChat,
        int memCount,
        QuickStripActions actions
    ) {
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout row = ProjectDialogs.hBox(ctx);
        hsv.addView(row, new ViewGroup.LayoutParams(WC, WC));
        int g6 = theme.dp(6);
        if (withNewChat) {
            row.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("新对话"), "subtle", true, () -> actions.onNewChat(p)));
        }
        row.addView(
            PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("文件"), "ghost", true, () -> actions.onOpenFiles(p.path())),
            ProjectDialogs.llp(WC, WC, withNewChat ? g6 : 0, 0, 0, 0));
        row.addView(
            PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("终端"), "ghost", true, () -> actions.onOpenTerminal(p.path())),
            ProjectDialogs.llp(WC, WC, g6, 0, 0, 0));
        row.addView(
            PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("Git"), "ghost", true, () -> actions.onOpenGit(p.path())),
            ProjectDialogs.llp(WC, WC, g6, 0, 0, 0));
        if (!withNewChat) {
            String memLabel = NativeTheme.t("记忆") + (memCount > 0 ? (" (" + memCount + ")") : "");
            row.addView(
                PageShellKit.StyledButton.makeButton(ctx, theme, memLabel, "ghost", true, () -> actions.onOpenMemory(p)),
                ProjectDialogs.llp(WC, WC, g6, 0, 0, 0));
        }
        return hsv;
    }

    static PageShellKit.BannerView banner(Context ctx, NativeTheme theme, String kind, String msg, Runnable retry) {
        PageShellKit.BannerView b = new PageShellKit.BannerView(ctx, theme, kind, msg);
        b.setAction(NativeTheme.t("重试"), retry);
        return b;
    }

    static List<ProjectDialogs.MenuSpec> buildProjectMenuItems(
        ProjectModels.ProjectSummary p,
        Runnable onRename,
        Runnable onColor,
        Runnable onFiles,
        Runnable onTerminal,
        Runnable onGit,
        Runnable onDelete
    ) {
        return List.of(
            new ProjectDialogs.MenuSpec("ic_tool_edit", NativeTheme.t("重命名"), false, onRename),
            new ProjectDialogs.MenuSpec("ic_color_palette", NativeTheme.t("换颜色"), false, onColor),
            new ProjectDialogs.MenuSpec("ic_folder", NativeTheme.t("在文件浏览器打开目录"), false, onFiles),
            new ProjectDialogs.MenuSpec("ic_term", NativeTheme.t("在终端打开这个目录"), false, onTerminal),
            new ProjectDialogs.MenuSpec("ic_git_branch", NativeTheme.t("git 面板"), false, onGit),
            new ProjectDialogs.MenuSpec("ic_trash", NativeTheme.t("删除项目…"), true, onDelete));
    }

    static String createProjectToast(boolean instrSkipped) {
        if (!instrSkipped) return NativeTheme.t("已创建项目");
        return NativeTheme.isCodex()
            ? NativeTheme.t("项目已创建；目录里已有 AGENTS.md，填的指令没写进去")
            : NativeTheme.t("项目已创建；目录里已有项目说明，填的指令没写进去");
    }

    static final class OverlayController {
        private PopupWindow activePopup;
        private FormControlsKit.GoldenDialog activeDialog;
        private FormControlsKit.GoldenDialog nestedDialog;
        private Runnable activeDialogCleanup;

        boolean handleBackPressed() {
            if (activePopup != null && activePopup.isShowing()) {
                dismissPopup();
                return true;
            }
            if (nestedDialog != null && nestedDialog.isShowing()) {
                dismissNestedDialog();
                return true;
            }
            if (activeDialog != null && activeDialog.isShowing()) {
                dismissDialog();
                return true;
            }
            return false;
        }

        void openPopup(PopupWindow pop) {
            dismissPopup();
            if (pop != null) {
                activePopup = pop;
                pop.setOnDismissListener(() -> {
                    if (activePopup == pop) activePopup = null;
                });
            }
        }

        void showTrackedDialog(FormControlsKit.GoldenDialog d, Runnable cleanup) {
            dismissDialog();
            activeDialog = d;
            activeDialogCleanup = cleanup;
            d.setOnDismiss(() -> {
                if (activeDialog == d) {
                    activeDialog = null;
                    Runnable c = activeDialogCleanup;
                    activeDialogCleanup = null;
                    if (c != null) c.run();
                }
            });
            d.show();
        }

        void trackNestedDialog(FormControlsKit.GoldenDialog d) {
            dismissNestedDialog();
            nestedDialog = d;
            d.setOnDismiss(() -> {
                if (nestedDialog == d) nestedDialog = null;
            });
        }

        void dismissAll() {
            dismissPopup();
            dismissNestedDialog();
            dismissDialog();
        }

        private void dismissPopup() {
            PopupWindow p = activePopup;
            activePopup = null;
            if (p != null) {
                try {
                    if (p.isShowing()) p.dismiss();
                } catch (IllegalArgumentException ignored) { /* teardown */ }
            }
        }

        private void dismissNestedDialog() {
            FormControlsKit.GoldenDialog d = nestedDialog;
            nestedDialog = null;
            safeDismiss(d);
        }

        private void dismissDialog() {
            Runnable c = activeDialogCleanup;
            activeDialogCleanup = null;
            FormControlsKit.GoldenDialog d = activeDialog;
            activeDialog = null;
            if (c != null) c.run();
            safeDismiss(d);
        }

        private static void safeDismiss(FormControlsKit.GoldenDialog d) {
            if (d != null) {
                try {
                    if (d.isShowing()) d.dismiss();
                } catch (IllegalArgumentException ignored) { /* teardown */ }
            }
        }
    }
}
