package ha.chi.neo.ui.pages;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;

import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.net.NativePagesClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 原生中栏「项目」整页（列表双列响应式卡片 + 详情 CLAUDE.md 错锁/未保存保护 + 默认设置 + MCP/文件/记忆/会话/定时任务）。 */
public final class ProjectsPageView extends FrameLayout implements CenterPageView {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int WIDE_GRID_BP_DP = 640;

    private final Context appCtx;
    private final CenterPageHost host;
    private final ScrollView scrollView;
    private final PageShellKit.PageWrap pageWrap;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2, r -> {
        Thread th = new Thread(r, "hachineo-projects-page");
        th.setDaemon(true);
        return th;
    });
    private final AtomicInteger listGen = new AtomicInteger(), detailGen = new AtomicInteger();
    private final AtomicInteger globalModelsGen = new AtomicInteger(), browseModelsGen = new AtomicInteger(), schedGen = new AtomicInteger();
    private final Map<String, ProjectModels.ProviderModelsOption> browseCache = new HashMap<>();
    private final ProjectInstrSection instrSec;
    private NativeTheme theme;
    private boolean visible, listLoaded, patchingDefault, creatingProject, deletingProject, wideGrid;
    private volatile boolean destroyed;
    private int insetL, insetT, insetR, insetB;
    private String listErr = "", currentProjectId = "", detailErr = "", loadingBrowseProv = "";
    private ProjectModels.ProjectsListData listData = ProjectModels.ProjectsListData.EMPTY;
    private ProjectModels.ProjectDetail detail;
    private ProjectModels.SchedBriefData schedData = ProjectModels.SchedBriefData.EMPTY;
    private ProjectModels.ProviderModelsOption globalModels;
    private final ProjectsPageHelper.OverlayController overlays = new ProjectsPageHelper.OverlayController();

    public ProjectsPageView(Context ctx, NativeTheme theme, CenterPageHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.host = host;
        this.theme = theme != null ? theme : NativeTheme.defaultTheme(ctx);
        this.wideGrid = ctx.getResources().getDisplayMetrics().widthPixels >= this.theme.dp(WIDE_GRID_BP_DP);
        this.instrSec = new ProjectInstrSection(new ProjectInstrSection.Host() {
            @Override public Context context() { return getContext(); }
            @Override public Context appContext() { return appCtx; }
            @Override public NativeTheme theme() { return ProjectsPageView.this.theme; }
            @Override public String projectId() { return currentProjectId; }
            @Override public String projectPath() { ProjectModels.ProjectSummary p = currentProjectSummary(); return p != null ? p.path() : ""; }
            @Override public String projectName() { ProjectModels.ProjectSummary p = currentProjectSummary(); return p != null ? p.name() : "instr"; }
            @Override public void guardLeave(Runnable proceed) { ProjectsPageView.this.guardLeave(proceed); }
            @Override public void showDialog(FormControlsKit.GoldenDialog dlg) { overlays.showTrackedDialog(dlg, null); }
            @Override public void toast(String msg) { ProjectsPageView.this.toast(msg); }
            @Override public void copyText(String label, String text) { if (ProjectsPageView.this.host != null) ProjectsPageView.this.host.copyText(label, text); }
            @Override public void render() { ProjectsPageView.this.render(); }
            @Override public void reloadDetail() { if (!currentProjectId.isEmpty()) loadProjectDetail(currentProjectId); }
            @Override public void notifyMutated(String pid) { if (ProjectsPageView.this.host != null) ProjectsPageView.this.host.onDataMutated("/api/projects/" + pid + "/instr"); }
            @Override public int nextDetailGen() { return detailGen.incrementAndGet(); }
            @Override public int currentDetailGen() { return detailGen.get(); }
            @Override public <T> void runAsync(Supplier<T> bg, Consumer<T> onUi, Runnable onReject) { ProjectsPageView.this.runAsync(bg, onUi, onReject); }
        });
        setClipChildren(false);
        setClipToPadding(false);
        scrollView = new ScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setClipToPadding(false);
        pageWrap = new PageShellKit.PageWrap(ctx, this.theme, SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        scrollView.addView(pageWrap, new FrameLayout.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        applyTheme(this.theme);
    }

    @Override public String pageId() { return "projects"; }
    @Override public View asView() { return this; }

    @Override public void onEnter(String sub) {
        if (destroyed) return;
        visible = true;
        String target = sub == null ? "" : sub.trim();
        if (!currentProjectId.isEmpty() && !target.equals(currentProjectId)) {
            updateHeader();
            if (confirmLeave(() -> applyEnterTarget(target))) return;
        }
        applyEnterTarget(target);
    }

    @Override public void onLeave() { visible = false; bumpAllSeq(); overlays.dismissAll(); }

    @Override public void onResume() {
        if (!visible || destroyed) return;
        globalModels = null; browseCache.clear(); loadingBrowseProv = "";
        globalModelsGen.incrementAndGet(); browseModelsGen.incrementAndGet();
        loadProjects();
        loadSchedBrief();
        if (!currentProjectId.isEmpty()) {
            ensureGlobalModels();
            if (detail != null && detail.project() != null) ensureProviderModels(detail.project().provider());
            loadProjectDetail(currentProjectId);
        }
    }

    @Override public boolean confirmLeave(Runnable proceed) {
        if (destroyed || currentProjectId.isEmpty() || !instrSec.isDirty()) return false;
        overlays.showTrackedDialog(ProjectDialogs.buildConfirmDiscardDialog(getContext(), theme, () -> {
            instrSec.resetDraftFromServer();
            instrSec.syncButtons();
            if (proceed != null) proceed.run();
        }), null);
        return true;
    }

    @Override public boolean onBackPressed() {
        if (overlays.handleBackPressed()) return true;
        if (!currentProjectId.isEmpty()) { requestLeaveDetail(); return true; }
        return false;
    }

    @Override public void onStreamEvent(NativeStreamEvent ev) {
        if (!visible || destroyed || ev == null) return;
        if (ev instanceof NativeStreamEvent.SchedSignal) {
            loadSchedBrief();
        } else if (ev instanceof NativeStreamEvent.SessionsChanged
                || ev instanceof NativeStreamEvent.SessionCreated
                || ev instanceof NativeStreamEvent.SessionMeta
                || ev instanceof NativeStreamEvent.SessionGone) {
            loadProjects();
            if (!currentProjectId.isEmpty()) loadProjectDetail(currentProjectId);
        }
    }

    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        pageWrap.applyTheme(next);
        render();
    }

    @Override public void setInsets(int left, int top, int right, int bottom) {
        int l = Math.max(0, left), t = Math.max(0, top), r = Math.max(0, right), b = Math.max(0, bottom);
        if (insetL != l || insetT != t || insetR != r || insetB != b) {
            insetL = l; insetT = t; insetR = r; insetB = b;
            scrollView.setPadding(l, t, r, 0);
            pageWrap.setBottomInset(b);
        }
    }

    @Override public void onLanguageChanged() { if (!destroyed) { if (visible) updateHeader(); render(); } }
    @Override public void destroy() { destroyed = true; visible = false; bumpAllSeq(); overlays.dismissAll(); ui.removeCallbacksAndMessages(null); io.shutdownNow(); }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || theme == null) return;
        boolean nw = w >= theme.dp(WIDE_GRID_BP_DP);
        if (nw != wideGrid) {
            wideGrid = nw;
            if (currentProjectId.isEmpty() && listLoaded) post(this::render);
        }
    }

    private void bumpAllSeq() {
        listGen.incrementAndGet(); detailGen.incrementAndGet();
        globalModelsGen.incrementAndGet(); browseModelsGen.incrementAndGet();
        schedGen.incrementAndGet(); loadingBrowseProv = "";
    }

    private void resetDetailState() { detail = null; detailErr = ""; instrSec.reset(); browseModelsGen.incrementAndGet(); loadingBrowseProv = ""; }
    private void guardLeave(Runnable action) { if (!confirmLeave(action)) action.run(); }

    private void applyEnterTarget(String target) {
        if (destroyed) return;
        if (!target.equals(currentProjectId)) {
            detailGen.incrementAndGet(); currentProjectId = target;
            resetDetailState(); scrollView.scrollTo(0, 0);
        }
        updateHeader(); render(); loadProjects(); loadSchedBrief();
        if (!currentProjectId.isEmpty()) { ensureGlobalModels(); loadProjectDetail(currentProjectId); }
    }

    private void updateHeader() {
        if (!visible || destroyed || host == null) return;
        if (currentProjectId.isEmpty()) {
            host.setPageHeader("projects", NativeTheme.t("项目"), listLoaded ? NativeTheme.f("{0} 个", listData.projects().size()) : "");
        } else {
            ProjectModels.ProjectSummary p = currentProjectSummary();
            host.setPageHeader("projects", p != null ? p.name() : NativeTheme.t("项目"), p != null ? p.path() : "");
        }
    }

    private ProjectModels.ProjectSummary currentProjectSummary() {
        if (detail != null && detail.project() != null && currentProjectId.equals(detail.project().id())) return detail.project();
        for (ProjectModels.ProjectSummary p : listData.projects()) if (currentProjectId.equals(p.id())) return p;
        return null;
    }

    private void openProject(String id) {
        if (id == null || id.isEmpty()) return;
        currentProjectId = id; resetDetailState(); updateHeader(); render();
        scrollView.scrollTo(0, 0); ensureGlobalModels(); loadProjectDetail(id);
    }

    private void requestLeaveDetail() { guardLeave(this::leaveDetailNow); }
    private void leaveDetailNow() { detailGen.incrementAndGet(); currentProjectId = ""; resetDetailState(); updateHeader(); render(); scrollView.scrollTo(0, 0); }

    private void loadProjects() {
        final int gen = listGen.incrementAndGet();
        runAsync(() -> NativePagesClient.fetchProjectsList(appCtx), r -> {
            if (gen != listGen.get()) return;
            if (r.ok() && r.data() != null) { listData = r.data(); listLoaded = true; listErr = ""; } else listErr = r.error();
            updateHeader(); if (currentProjectId.isEmpty()) render();
        }, null);
    }

    private void loadSchedBrief() {
        final int gen = schedGen.incrementAndGet();
        runAsync(() -> NativePagesClient.fetchProjectSchedTasks(appCtx), r -> {
            if (gen != schedGen.get() || !r.ok() || r.data() == null || r.data().equals(schedData)) return;
            schedData = r.data();
            if (detail != null && detail.project() != null) detail = detail.withSchedTasks(schedData.tasksForProject(detail.project().id()));
            render();
        }, null);
    }

    private void loadProjectDetail(String id) {
        final int gen = detailGen.incrementAndGet();
        final String reqTarget = instrSec.selectedTargetId();
        runAsync(() -> NativePagesClient.fetchProjectDetailBundle(appCtx, id, reqTarget), bundle -> {
            if (gen != detailGen.get() || !id.equals(currentProjectId)) return;
            NativePagesClient.ProjectDetailResult dr = bundle.detail();
            NativePagesClient.ProjectInstrResult ir = bundle.instr();
            if (!dr.ok() || dr.detail() == null) { detailErr = dr.error(); render(); return; }
            boolean sameProject = detail != null && detail.project() != null && id.equals(detail.project().id());
            detail = dr.detail().withSchedTasks(schedData.tasksForProject(id)); detailErr = "";
            String fallbackMd = ProjectModels.joinPath(detail.project().path(), NativeTheme.isCodex() ? "AGENTS.md" : "GEMINI.md");
            instrSec.onDetailLoaded(id, reqTarget, fallbackMd, ir, sameProject);
            if (!detail.project().provider().isEmpty()) ensureProviderModels(detail.project().provider());
            updateHeader(); render();
        }, null);
    }

    private void ensureGlobalModels() {
        if (globalModels != null) return;
        final int gen = globalModelsGen.incrementAndGet();
        runAsync(() -> NativePagesClient.fetchBrowseModels(appCtx, ""), r -> {
            if (gen != globalModelsGen.get() || !r.ok() || r.option() == null) return;
            globalModels = r.option();
            if (globalModels.globalProvider().equals(loadingBrowseProv)) loadingBrowseProv = "";
            if (!currentProjectId.isEmpty() && detail != null) render();
        }, null);
    }

    private void ensureProviderModels(String prov) {
        boolean already = prov == null || prov.isEmpty() || browseCache.containsKey(prov)
            || (globalModels != null && prov.equals(globalModels.globalProvider()));
        if (already) {
            if (prov != null && prov.equals(loadingBrowseProv)) loadingBrowseProv = "";
            return;
        }
        if (prov.equals(loadingBrowseProv)) return;
        loadingBrowseProv = prov;
        final int gen = browseModelsGen.incrementAndGet();
        runAsync(() -> NativePagesClient.fetchBrowseModels(appCtx, prov), r -> {
            if (gen != browseModelsGen.get()) return;
            if (prov.equals(loadingBrowseProv)) loadingBrowseProv = "";
            if (r.ok() && r.option() != null) browseCache.put(prov, r.option());
            if (!currentProjectId.isEmpty() && detail != null) render();
        }, () -> { if (gen == browseModelsGen.get() && prov.equals(loadingBrowseProv)) loadingBrowseProv = ""; });
    }

    private void patchProjectFields(String pid, Map<String, Object> patch, boolean refreshProv, String nextProv) {
        if (patchingDefault || pid == null || pid.isEmpty()) return;
        patchingDefault = true;
        runAsync(() -> NativePagesClient.patchProject(appCtx, pid, patch), r -> {
            patchingDefault = false;
            if (!r.ok() || r.project() == null) { toast(NativeTheme.f("操作失败：{0}", r.error())); render(); return; }
            if (detail != null && detail.project() != null && pid.equals(detail.project().id())) {
                detail = detail.withProject(detail.project().mergePatched(r.project()));
            }
            if (host != null) host.onDataMutated("/api/projects/" + pid);
            toast(NativeTheme.t("已保存"));
            if (refreshProv) {
                if (nextProv != null && !nextProv.isEmpty()) {
                    browseCache.remove(nextProv);
                    if (nextProv.equals(loadingBrowseProv)) loadingBrowseProv = "";
                    ensureProviderModels(nextProv);
                } else {
                    browseModelsGen.incrementAndGet();
                    loadingBrowseProv = "";
                    ensureGlobalModels();
                }
            }
            updateHeader(); render(); loadProjects();
        }, () -> patchingDefault = false);
    }

    private void openNewProjectDialog() {
        ProjectDialogs.DialogHandle h = ProjectDialogs.buildNewProjectDialog(
            getContext(), theme, listData.workspace(), listData.colors(), listData.projects().size(), ui,
            (name, onPath) -> runAsync(() -> NativePagesClient.previewProjectWhere(appCtx, name),
                r -> { if (r.ok() && !r.path().isEmpty()) onPath.accept(r.path()); }, null),
            (name, mode, dir, url, instr, color, onOk, onFail) -> {
                if (creatingProject) { onFail.run(); return; }
                creatingProject = true;
                Map<String, Object> body = ProjectModels.buildCreateBody(name, mode, dir, url, instr);
                runAsync(() -> {
                    NativePagesClient.ProjectCreateResult cr = NativePagesClient.createProject(appCtx, body);
                    if (cr.ok() && cr.project() != null && color != null && !color.isEmpty()
                            && !color.equalsIgnoreCase(cr.project().color())) {
                        NativePagesClient.patchProject(appCtx, cr.project().id(), Map.of("color", color));
                    }
                    return cr;
                }, cr -> {
                    creatingProject = false;
                    if (!cr.ok() || cr.project() == null) { onFail.run(); toast(cr.error()); return; }
                    onOk.run();
                    if (cr.instrSkipped() && !instr.trim().isEmpty()) instrSec.setPendingDraft(cr.project().id(), instr.trim());
                    toast(ProjectsPageHelper.createProjectToast(cr.instrSkipped()));
                    if (host != null) host.onDataMutated("/api/projects");
                    if (visible && !destroyed) { loadProjects(); openProject(cr.project().id()); }
                }, () -> { creatingProject = false; onFail.run(); });
            }, this::toast);
        overlays.showTrackedDialog(h.dialog(), h.cleanup());
    }

    private void openProjectMenu(View anchor, ProjectModels.ProjectSummary p) {
        if (p == null) return;
        overlays.openPopup(ProjectDialogs.showPopupMenu(anchor, theme, ProjectsPageHelper.buildProjectMenuItems(
            p,
            () -> overlays.showTrackedDialog(ProjectDialogs.buildRenameDialog(getContext(), theme, p, n -> patchProjectFields(p.id(), Map.of("name", n), false, null)), null),
            () -> overlays.showTrackedDialog(ProjectDialogs.buildColorPickerDialog(getContext(), theme, p, listData.colors(), c -> patchProjectFields(p.id(), Map.of("color", c), false, null)), null),
            () -> { if (host != null) host.openFiles(p.path()); },
            () -> { if (host != null) host.openTerminal(p.path()); },
            () -> { if (host != null) host.openGit(p.path()); },
            () -> openDeleteDialog(p))));
    }

    private void openDeleteDialog(ProjectModels.ProjectSummary p) {
        overlays.showTrackedDialog(ProjectDialogs.buildDeleteProjectDialog(getContext(), theme, p, overlays::trackNestedDialog, (withDir, onOk, onFail) -> {
            if (deletingProject) { onFail.run(); return; }
            deletingProject = true;
            runAsync(() -> NativePagesClient.deleteProject(appCtx, p.id(), withDir), r -> {
                deletingProject = false;
                if (!r.ok()) { onFail.run(); toast(NativeTheme.f("删除失败：{0}", r.error())); return; }
                onOk.run();
                if (p.id().equals(currentProjectId)) leaveDetailNow();
                if (host != null) host.onDataMutated("/api/projects/" + p.id() + (withDir ? "?withDir=1&path=" + Uri.encode(p.path()) : ""));
                toast(NativeTheme.t("已删除项目")); loadProjects();
            }, () -> { deletingProject = false; onFail.run(); });
        }), null);
    }

    private void openMemoryDialog(ProjectModels.ProjectSummary p) {
        if (p == null) return;
        ProjectDialogs.DialogHandle h = ProjectDialogs.buildMemoryViewerDialog(getContext(), theme, new ProjectDialogs.MemoryLoader() {
            @Override public void loadList(Consumer<List<ProjectModels.MemoryEntry>> ok, Consumer<String> err) {
                runAsync(() -> NativePagesClient.fetchProjectMemoryList(appCtx, p.id()),
                    r -> { if (r.ok()) ok.accept(r.files()); else err.accept(r.error()); }, null);
            }
            @Override public void loadFile(String f, Consumer<ProjectModels.MemoryContent> ok, Consumer<String> err) {
                runAsync(() -> NativePagesClient.fetchProjectMemoryFile(appCtx, p.id(), f),
                    r -> { if (r.ok() && r.content() != null) ok.accept(r.content()); else err.accept(r.error()); }, null);
            }
        }, txt -> { if (host != null) host.copyText(p.name(), txt); });
        overlays.showTrackedDialog(h.dialog(), h.cleanup());
    }

    private void render() {
        if (destroyed) return;
        instrSec.clearViewRefs();
        LinearLayout r = pageWrap.content();
        r.removeAllViews();
        if (currentProjectId.isEmpty()) {
            ProjectsPageHelper.renderList(getContext(), theme, r, listLoaded, listErr, wideGrid, listData, schedData, new ProjectsPageHelper.ListActions() {
                @Override public void onNewProject() { openNewProjectDialog(); }
                @Override public void onRetryList() { loadProjects(); }
                @Override public void onOpenProject(String id) { openProject(id); }
                @Override public void onOpenMenu(View anchor, ProjectModels.ProjectSummary p) { openProjectMenu(anchor, p); }
                @Override public void onNewChat(ProjectModels.ProjectSummary p) { if (host != null) host.newChat(p.id(), p.path(), p.name()); }
                @Override public void onOpenFiles(String path) { if (host != null) host.openFiles(path); }
                @Override public void onOpenTerminal(String path) { if (host != null) host.openTerminal(path); }
                @Override public void onOpenGit(String path) { if (host != null) host.openGit(path); }
                @Override public void onOpenMemory(ProjectModels.ProjectSummary p) { openMemoryDialog(p); }
            });
        } else {
            ProjectsDetailHelper.renderDetail(getContext(), theme, r, currentProjectSummary(), detail, detailErr,
                globalModels, browseCache, loadingBrowseProv, schedData, new ProjectsDetailHelper.DetailActions() {
                    @Override public void onLeaveDetail() { requestLeaveDetail(); }
                    @Override public void onOpenMenu(View anchor, ProjectModels.ProjectSummary p) { openProjectMenu(anchor, p); }
                    @Override public void onRetryDetail() { loadProjectDetail(currentProjectId); }
                    @Override public void onBuildInstr(Context ctx, LinearLayout root) { instrSec.build(ctx, theme, root); }
                    @Override public void onOpenPopup(PopupWindow pop) { overlays.openPopup(pop); }
                    @Override public void onPatchField(String pid, String key, String sel, boolean refreshProv) {
                        patchProjectFields(pid, ProjectModels.buildFieldPatch(key, sel), refreshProv, refreshProv ? sel : null);
                    }
                    @Override public void onNewChat(ProjectModels.ProjectSummary p) { guardLeave(() -> { if (host != null) host.newChat(p.id(), p.path(), p.name()); }); }
                    @Override public void onOpenFiles(String path) { if (host != null) host.openFiles(path); }
                    @Override public void onOpenPath(String path) { if (host != null) host.openPath(path); }
                    @Override public void onOpenTerminal(String path) { if (host != null) host.openTerminal(path); }
                    @Override public void onOpenGit(String path) { if (host != null) host.openGit(path); }
                    @Override public void onOpenMemory(ProjectModels.ProjectSummary p) { openMemoryDialog(p); }
                    @Override public void onOpenSession(String sid) { guardLeave(() -> { if (host != null) host.openSession(sid, ""); }); }
                    @Override public void onOpenSched(String sub) { guardLeave(() -> { if (host != null) host.openPage("sched", sub); }); }
                });
        }
    }

    private void toast(String msg) { if (host != null && msg != null && !msg.isEmpty()) host.toast(msg); }

    private <T> void runAsync(Supplier<T> bg, Consumer<T> onUi, Runnable onReject) {
        if (destroyed || io.isShutdown()) { if (onReject != null) onReject.run(); return; }
        try { io.execute(() -> { T r = bg.get(); ui.post(() -> { if (!destroyed) onUi.accept(r); }); }); }
        catch (RejectedExecutionException ignored) { /* teardown */ if (onReject != null) onReject.run(); }
    }
}
