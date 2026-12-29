package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ProjectInstrModels;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.net.NativePagesClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 项目详情页「多目标项目说明」状态机、渲染与 409 冲突/显式删除弹窗（保持 ProjectsPageView <= 450 行）。 */
final class ProjectInstrSection {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    interface Host {
        Context context();
        Context appContext();
        NativeTheme theme();
        String projectId();
        String projectPath();
        String projectName();
        void guardLeave(Runnable proceed);
        void showDialog(FormControlsKit.GoldenDialog dlg);
        void toast(String msg);
        void copyText(String label, String text);
        void render();
        void reloadDetail();
        void notifyMutated(String pid);
        int nextDetailGen();
        int currentDetailGen();
        <T> void runAsync(Supplier<T> bg, Consumer<T> onUi, Runnable onReject);
    }

    private final Host host;
    private ProjectModels.ProjectInstr instr;
    private String selectedTargetId = "", draftText = "", origText = "", baseRev = "", pendingDraftId = "", pendingDraftText = "";
    private boolean saving;
    private int editGen;
    private View actionsRow;
    private PageShellKit.StatusPill dirtyPill;
    private TextView saveBtn, deleteBtn;

    ProjectInstrSection(Host host) { this.host = host; }

    String selectedTargetId() { return selectedTargetId; }
    void setPendingDraft(String pid, String text) { pendingDraftId = pid == null ? "" : pid; pendingDraftText = text == null ? "" : text; }
    void clearViewRefs() { actionsRow = null; dirtyPill = null; saveBtn = null; deleteBtn = null; }
    void reset() { instr = null; selectedTargetId = ""; draftText = ""; origText = ""; baseRev = ""; editGen = 0; }
    boolean isDirty() { return instr != null && !instr.hasError() && instr.editable() && !draftText.equals(origText); }

    void resetDraftFromServer() {
        editGen++;
        if (instr != null && !instr.hasError()) {
            draftText = instr.text(); origText = instr.text(); baseRev = instr.revision();
        } else {
            draftText = ""; origText = ""; baseRev = "";
        }
    }

    void onDetailLoaded(String pid, String reqTarget, String fallbackMd, NativePagesClient.ProjectInstrResult ir, boolean sameProject) {
        boolean sameTarget = instr != null && (reqTarget.isEmpty() || reqTarget.equals(instr.targetId()));
        boolean keepDraft = sameProject && sameTarget && isDirty();
        ProjectModels.ProjectInstr next = (ir != null && ir.ok() && ir.instr() != null)
            ? new ProjectModels.ProjectInstr(ir.instr().text(), ir.instr().path().isEmpty() ? fallbackMd : ir.instr().path(),
                ir.instr().exists(), "", ir.instr().targetId(), ir.instr().revision(), ir.instr().editable(), ir.instr().sources())
            : new ProjectModels.ProjectInstr("", fallbackMd, false, ir == null ? "?" : ir.error());
        instr = next;
        if (!next.targetId().isEmpty()) selectedTargetId = next.targetId();
        if (next.hasError()) {
            draftText = ""; origText = ""; baseRev = "";
        } else if (keepDraft) {
            // 保留实时编辑中的草稿与起草基准 revision，避免后台刷新静默覆盖乐观锁基准
        } else if (pid.equals(pendingDraftId) && !pendingDraftText.isEmpty() && next.editable()) {
            String b = next.text().replaceFirst("\\n+$", "");
            origText = next.text(); baseRev = next.revision();
            draftText = (b.isEmpty() ? "" : b + "\n\n") + pendingDraftText;
            pendingDraftId = ""; pendingDraftText = "";
        } else {
            resetDraftFromServer();
        }
    }

    void build(Context ctx, NativeTheme t, LinearLayout root) {
        String fname = instr != null ? instr.fileName(NativeTheme.isCodex()) : (NativeTheme.isCodex() ? "AGENTS.md" : "GEMINI.md");
        boolean readErr = instr != null && instr.hasError();
        boolean readonly = !readErr && instr != null && !instr.editable();

        PageShellKit.SectionHeader hdr = new PageShellKit.SectionHeader(
            ctx, t, "ic_file", t.accent, NativeTheme.t("项目说明") + " · " + fname, NativeTheme.t("新对话生效"));
        if (readonly) {
            dirtyPill = null;
            hdr.addView(new PageShellKit.StatusPill(ctx, t, "neutral", UiCopy.readOnly(), false),
                ProjectDialogs.llp(WC, WC, t.dp(8), 0, 0, 0));
        } else {
            dirtyPill = new PageShellKit.StatusPill(ctx, t, "warn", NativeTheme.t("保存修改"), false);
            hdr.addView(dirtyPill, ProjectDialogs.llp(WC, WC, t.dp(8), 0, 0, 0));
        }
        root.addView(hdr);

        List<ProjectInstrModels.InstrSource> sources = instr != null ? instr.sources() : List.of();
        if (sources.size() > 1) {
            root.addView(buildTargetStrip(ctx, t, sources, instr.targetId()), ProjectDialogs.llp(MP, WC, 0, 0, 0, t.dp(8)));
        }

        if (readErr) {
            root.addView(new PageShellKit.BannerView(ctx, t, "err",
                NativeTheme.f("指令读取失败：{0}。为免盖掉原文，这里先不让改。", instr.error())),
                ProjectDialogs.llp(MP, WC, 0, 0, 0, t.dp(8)));
        } else if (readonly) {
            root.addView(new PageShellKit.BannerView(ctx, t, "info",
                NativeTheme.t("只读来源文件，仅可预览和复制，不能直接覆盖")),
                ProjectDialogs.llp(MP, WC, 0, 0, 0, t.dp(8)));
        }

        EditText et = ProjectDialogs.styledEditText(ctx, t, NativeTheme.t("这个项目是什么、怎么构建、有什么规矩…"), true, true);
        et.setMinLines(5);
        et.setText(readErr ? "" : draftText);
        if (readErr || readonly) {
            et.setFocusable(false); et.setFocusableInTouchMode(false); et.setKeyListener(null);
            et.setCursorVisible(false); et.setEnabled(false); et.setAlpha(readErr ? 0.65f : 0.85f);
        } else {
            ProjectDialogs.watchText(et, s -> { draftText = s; editGen++; syncButtons(); });
        }
        root.addView(et, new LinearLayout.LayoutParams(MP, WC));

        if (readonly) {
            actionsRow = null; saveBtn = null; deleteBtn = null;
            if (!draftText.isEmpty()) {
                LinearLayout row = ProjectDialogs.hBox(ctx);
                row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                row.addView(PageShellKit.StyledButton.makeButton(ctx, t, UiCopy.copy(), "ghost", true,
                    () -> host.copyText(host.projectName(), draftText)));
                root.addView(row, ProjectDialogs.llp(MP, WC, 0, t.dp(8), 0, 0));
            }
            return;
        }

        LinearLayout act = ProjectDialogs.hBox(ctx);
        act.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        deleteBtn = null;
        if (instr != null && instr.exists() && !readErr) {
            deleteBtn = PageShellKit.StyledButton.makeButton(ctx, t, UiCopy.delete(), "danger", true, this::requestDelete);
            act.addView(deleteBtn, ProjectDialogs.llp(WC, WC, 0, 0, t.dp(8), 0));
        }
        act.addView(PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("还原"), "ghost", true, () -> {
            if (instr != null && !instr.hasError()) { resetDraftFromServer(); et.setText(draftText); syncButtons(); }
        }));
        saveBtn = PageShellKit.StyledButton.makeButton(ctx, t, saving ? NativeTheme.t("正在保存…") : UiCopy.save(), "primary", true, this::save);
        act.addView(saveBtn, ProjectDialogs.llp(WC, WC, t.dp(8), 0, 0, 0));
        actionsRow = act;
        root.addView(act, ProjectDialogs.llp(MP, WC, 0, t.dp(8), 0, 0));
        syncButtons();
    }

    void syncButtons() {
        boolean dirty = isDirty(), showDel = instr != null && instr.exists() && instr.editable();
        if (dirtyPill != null) dirtyPill.setVisibility(dirty ? View.VISIBLE : View.GONE);
        if (actionsRow != null) actionsRow.setVisibility(dirty || saving || showDel ? View.VISIBLE : View.GONE);
        if (deleteBtn != null) { deleteBtn.setEnabled(!saving); deleteBtn.setAlpha(saving ? 0.5f : 1f); }
        if (saveBtn != null) {
            saveBtn.setVisibility(dirty || saving ? View.VISIBLE : View.GONE);
            saveBtn.setEnabled(!saving); saveBtn.setAlpha(saving ? 0.5f : 1f);
            saveBtn.setText(saving ? NativeTheme.t("正在保存…") : UiCopy.save());
        }
    }

    private HorizontalScrollView buildTargetStrip(Context ctx, NativeTheme t, List<ProjectInstrModels.InstrSource> sources, String activeId) {
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false); hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout row = ProjectDialogs.hBox(ctx);
        hsv.addView(row, new ViewGroup.LayoutParams(WC, WC));
        int gap = t.dp(6), ph = t.dp(10), pv = t.dp(5);
        for (int i = 0; i < sources.size(); i++) {
            ProjectInstrModels.InstrSource s = sources.get(i);
            boolean active = s.targetId().equals(activeId);
            String label = s.name() + (!s.editable() ? (" · " + UiCopy.readOnly()) : (s.exists() ? " ●" : ""));
            TextView chip = ProjectDialogs.clickable(ProjectDialogs.tv(ctx, t, 12f, active, active ? t.accent : t.fgSub));
            chip.setTypeface(t.monoTypeface); chip.setText(label); chip.setPadding(ph, pv, ph, pv);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(t.dpF(14f)); bg.setColor(active ? t.accentSoft : t.surface);
            bg.setStroke(Math.max(1, t.dp(1)), active ? t.accent : t.border);
            chip.setBackground(bg);
            chip.setOnClickListener(v -> { if (!active) selectTarget(s.targetId()); });
            row.addView(chip, ProjectDialogs.llp(WC, WC, i > 0 ? gap : 0, 0, 0, 0));
        }
        return hsv;
    }

    private void selectTarget(String targetId) {
        String pid = host.projectId();
        if (targetId == null || targetId.isEmpty() || targetId.equals(selectedTargetId) || pid.isEmpty()) return;
        host.guardLeave(() -> {
            selectedTargetId = targetId;
            final int gen = host.nextDetailGen();
            host.runAsync(() -> NativePagesClient.fetchProjectInstr(host.appContext(), pid, targetId), ir -> {
                if (gen != host.currentDetailGen() || !pid.equals(host.projectId())) return;
                String fallbackMd = ProjectModels.joinPath(host.projectPath(), NativeTheme.isCodex() ? "AGENTS.md" : "GEMINI.md");
                instr = (ir != null && ir.ok() && ir.instr() != null)
                    ? new ProjectModels.ProjectInstr(ir.instr().text(), ir.instr().path().isEmpty() ? fallbackMd : ir.instr().path(),
                        ir.instr().exists(), "", ir.instr().targetId(), ir.instr().revision(), ir.instr().editable(), ir.instr().sources())
                    : new ProjectModels.ProjectInstr("", fallbackMd, false, ir == null ? "?" : ir.error(), targetId, "", false, instr != null ? instr.sources() : List.of());
                resetDraftFromServer();
                host.render();
            }, null);
        });
    }

    private void save() {
        if (instr == null || !instr.editable()) return;
        if (draftText.trim().isEmpty()) {
            if (instr.exists()) requestDelete();
            else host.toast(NativeTheme.t("内容为空；如需删除文件请点「删除」"));
            return;
        }
        commitMutation("", false);
    }

    private void requestDelete() {
        if (saving || instr == null || !instr.editable() || !instr.exists()) return;
        String fname = instr.fileName(NativeTheme.isCodex());
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(host.context(), host.theme(), NativeTheme.t("确认删除"), 420);
        TextView msg = ProjectDialogs.tv(host.context(), host.theme(), 13.5f, false, host.theme().fgSub);
        msg.setText(NativeTheme.f("确定删除 {0}？删除后新对话将不再加载它。", fname));
        msg.setLineSpacing(host.theme().dpF(2f), 1f);
        dlg.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::dismiss);
        dlg.addFooterButton(UiCopy.delete(), "danger", () -> { dlg.dismiss(); commitMutation("", true); });
        host.showDialog(dlg);
    }

    private void commitMutation(String overrideRev, boolean delete) {
        String pid = host.projectId();
        if (saving || pid.isEmpty() || instr == null || instr.hasError() || !instr.editable()) return;
        commitMutationFor(pid, instr.targetId(), delete ? "" : draftText, overrideRev, delete);
    }

    private void commitMutationFor(String pid, String tid, String text, String overrideRev, boolean delete) {
        if (saving || pid.isEmpty() || instr == null || instr.hasError() || !instr.editable()
            || !pid.equals(host.projectId()) || !tid.equals(instr.targetId())) return;
        final String rev = (overrideRev != null && !overrideRev.isEmpty()) ? overrideRev : (!baseRev.isEmpty() ? baseRev : instr.revision());
        final int startEditGen = editGen, startDetailGen = host.currentDetailGen();
        saving = true; syncButtons();
        host.runAsync(() -> NativePagesClient.saveProjectInstrDetailed(host.appContext(), pid, text, tid, rev, delete), r -> {
            saving = false;
            boolean sameContext = pid.equals(host.projectId()) && instr != null
                && tid.equals(instr.targetId()) && startDetailGen == host.currentDetailGen();
            if (!r.ok()) {
                syncButtons();
                if (r.conflict()) {
                    if (sameContext) showConflictDialog(pid, tid, startDetailGen, r.currentRevision(), delete);
                    else host.toast(NativeTheme.t("项目说明已被外部修改"));
                } else host.toast(UiCopy.saveFailed(r.error()));
                return;
            }
            if (sameContext) {
                String saved = delete ? "" : text;
                List<ProjectInstrModels.InstrSource> nextSources = !r.sources().isEmpty() ? r.sources() : instr.sources();
                instr = new ProjectModels.ProjectInstr(saved, instr.path(), r.exists(), "", tid, r.revision(), instr.editable(), nextSources);
                origText = saved; baseRev = r.revision();
                if (editGen == startEditGen) { draftText = saved; host.render(); }
                else syncButtons();
            } else {
                syncButtons();
            }
            host.notifyMutated(pid);
            host.toast(delete ? NativeTheme.t("已删除") : UiCopy.saved());
        }, () -> { saving = false; syncButtons(); });
    }

    private void showConflictDialog(String expectedPid, String expectedTid, int expectedGen, String latestRev, boolean delete) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(host.context(), host.theme(), NativeTheme.t("项目说明已被外部修改"), 420);
        TextView msg = ProjectDialogs.tv(host.context(), host.theme(), 13.5f, false, host.theme().fgSub);
        msg.setText(delete
            ? NativeTheme.t("这个说明文件在别处被改过了。请先刷新查看最新内容，或确认再次删除。")
            : NativeTheme.t("这个说明文件在别处被改过了，你的草稿仍然保留。请选择刷新查看最新内容，或用草稿覆盖远端。"));
        msg.setLineSpacing(host.theme().dpF(2f), 1f);
        dlg.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::dismiss);
        String refreshLabel = delete ? NativeTheme.t("刷新并查看远端") : NativeTheme.t("放弃草稿并加载远端");
        dlg.addFooterButton(refreshLabel, "ghost", () -> {
            dlg.dismiss();
            if (expectedPid.equals(host.projectId()) && expectedGen == host.currentDetailGen()) {
                origText = draftText; host.reloadDetail();
            }
        });
        String forceLabel = delete ? NativeTheme.t("确认再次删除") : NativeTheme.t("用草稿覆盖远端");
        dlg.addFooterButton(forceLabel, "danger", () -> {
            dlg.dismiss();
            if (expectedPid.equals(host.projectId()) && expectedGen == host.currentDetailGen()
                && instr != null && expectedTid.equals(instr.targetId())) {
                commitMutationFor(expectedPid, expectedTid, delete ? "" : draftText, latestRev, delete);
            }
        });
        host.showDialog(dlg);
    }
}
