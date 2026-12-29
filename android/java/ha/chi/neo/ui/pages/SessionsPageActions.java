package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.View;
import android.widget.PopupWindow;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** SessionsPageView 的导入、导出、批量/单条回收站、移动项目、弹层托管与本地列表补丁控制器。 */
final class SessionsPageActions {
    interface Host {
        Context uiContext();
        Context appContext();
        CenterPageHost centerHost();
        NativeTheme theme();
        boolean isDestroyed();
        int keepDays();
        LiveStatusModels.LiveSnapshot liveSnapshot();
        List<SessionsPageLogic.ProjectRef> projects();
        void runIo(Runnable r, Runnable onReject);
        void postUi(Runnable r);
        void toast(String msg);
        void renderAll();
        void renderChrome();
        void loadSessions();
        void loadTrash();
        void exitTrashIfNeeded();
        void onExportSucceeded(NativeDrawerClient.ExportResult r);
        void onBatchTrashDone(boolean exitSelect);
    }

    private final Host host;
    private final Set<String> restoringIds = new HashSet<>();
    private boolean importing, exporting, trashing;
    private PopupWindow activePopup;
    private FormControlsKit.GoldenDialog activeDialog;

    SessionsPageActions(Host host) { this.host = host; }

    boolean isExporting() { return exporting; }
    boolean isTrashing() { return trashing; }
    Set<String> restoringIds() { return restoringIds; }

    boolean dismissPopupIfShowing() {
        if (activePopup != null && activePopup.isShowing()) { dismissPopup(); return true; }
        return false;
    }

    void dismissOverlays() { dismissPopup(); dismissDialog(); }

    void dismissPopup() {
        PopupWindow p = activePopup; activePopup = null;
        if (p != null) { try { if (p.isShowing()) p.dismiss(); } catch (IllegalArgumentException ignored) { /* teardown */ } }
    }

    void dismissDialog() {
        FormControlsKit.GoldenDialog d = activeDialog; activeDialog = null;
        if (d != null) { try { if (d.isShowing()) d.dismiss(); } catch (IllegalArgumentException ignored) { /* teardown */ } }
    }

    void showTrackedDialog(FormControlsKit.GoldenDialog d) {
        dismissDialog();
        activeDialog = d;
        d.setOnDismiss(() -> { if (activeDialog == d) activeDialog = null; });
        d.show();
    }

    void confirm(String t, String m, String ok, String v, Runnable fn) {
        showTrackedDialog(SessionsPageDialogs.buildConfirmDialog(host.uiContext(), host.theme(), t, m, ok, v, fn));
    }

    void runOp(Supplier<NativeDrawerClient.OpResult> call, String mutatePath, String okToast, String errFmt, Runnable onOk, Runnable onFin) {
        host.runIo(() -> {
            NativeDrawerClient.OpResult r = call.get();
            host.postUi(() -> {
                if (onFin != null) onFin.run();
                if (!r.ok()) { host.toast(NativeTheme.f(errFmt, r.error())); return; }
                if (!okToast.isEmpty()) host.toast(okToast);
                CenterPageHost ch = host.centerHost();
                if (ch != null) ch.onDataMutated(mutatePath);
                if (onOk != null) onOk.run();
            });
        }, onFin);
    }

    void openMoreMenu(View anchor, SessionSummary s) {
        dismissPopup();
        List<SessionsListAdapter.MenuSpec> items = SessionsPageDialogs.buildSessionMenuSpecs(s, new SessionsPageDialogs.MenuCallbacks() {
            @Override public void onPin(SessionSummary x) {
                Supplier<NativeDrawerClient.OpResult> call = () -> NativeDrawerClient.pinSession(host.appContext(), x.id(), x.pinned() == 0L);
                runOp(call, "/api/session/" + x.id() + "/pin", "", "操作失败：{0}", host::loadSessions, null);
            }
            @Override public void onMoveProject(SessionSummary x) { openMoveProject(x); }
            @Override public void onRename(SessionSummary x) {
                showTrackedDialog(SessionsPageDialogs.buildRenameDialog(host.uiContext(), host.theme(), x, next -> {
                    Supplier<NativeDrawerClient.OpResult> call = () -> NativeDrawerClient.renameSession(host.appContext(), x.id(), next);
                    runOp(call, "/api/session/" + x.id() + "/rename", NativeTheme.t("已重命名"), "操作失败：{0}", host::loadSessions, null);
                }));
            }
            @Override public void onMisc(SessionSummary x) {
                Supplier<NativeDrawerClient.OpResult> call = () -> NativeDrawerClient.setMiscSession(host.appContext(), x.id(), !x.misc());
                runOp(call, "/api/session/" + x.id() + "/misc", "", "操作失败：{0}", host::loadSessions, null);
            }
            @Override public void onExport(SessionSummary x) { confirmExport(Collections.singletonList(x.id())); }
            @Override public void onTrash(SessionSummary x) { trashSingleSession(x); }
        });
        PopupWindow pop = SessionsListAdapter.showPopupMenu(anchor, host.theme(), items);
        if (pop != null) { activePopup = pop; pop.setOnDismissListener(() -> { if (activePopup == pop) activePopup = null; }); }
    }

    void openSizeDialog() { showTrackedDialog(SessionsPageDialogs.buildSizeDialog(host.uiContext(), host.theme())); }

    void restoreTrash(String id, boolean blocked) {
        if (blocked || !restoringIds.add(id)) return;
        host.renderAll();
        runOp(() -> NativeDrawerClient.restoreTrash(host.appContext(), Collections.singletonList(id)), "/api/trash/restore",
            NativeTheme.t("已恢复"), "恢复失败：{0}", () -> { host.loadTrash(); host.loadSessions(); },
            () -> { restoringIds.remove(id); host.renderAll(); });
    }

    void clearMisc(List<String> clearableMiscIds) {
        if (trashing || clearableMiscIds.isEmpty()) return;
        final List<String> targets = new ArrayList<>(clearableMiscIds);
        confirm(NativeTheme.t("清空杂项"), NativeTheme.f("把杂项里的 {0} 个会话移进回收站？", targets.size()),
            NativeTheme.t("移入回收站"), "danger", () -> execBatchTrash(targets, false));
    }

    void startImportZip() {
        CenterPageHost ch = host.centerHost();
        if (ch == null) return;
        if (importing) { host.toast(NativeTheme.t("上一个导入还没完，等它结束再导")); return; }
        ch.pickFiles("application/zip", false, uris -> {
            if (host.isDestroyed() || importing || uris == null || uris.length == 0 || uris[0] == null) return;
            importing = true;
            host.toast(NativeTheme.t("正在导入…"));
            host.runIo(() -> {
                SessionsPageLogic.ImportResult r = NativeDrawerClient.importSessionsZip(host.appContext(), uris[0]);
                host.postUi(() -> {
                    importing = false;
                    int n = r.imported().size(), skip = r.skipped().size();
                    if (r.ok()) {
                        host.toast(skip > 0
                            ? NativeTheme.f("已导入 {0} 个会话，跳过 {1} 个已存在的", n, skip)
                            : NativeTheme.f("已导入 {0} 个会话", n));
                        if (r.titleWarning()) {
                            host.toast(NativeTheme.t("会话已导入，但自定义标题没保存上（存储满了或没有权限），重启后会显示原来的标题"));
                        }
                    } else {
                        host.toast(n > 0
                            ? NativeTheme.f("已导入 {0} 个，后面的失败：{1}", n, r.error())
                            : NativeTheme.f("导入失败：{0}", r.error()));
                    }
                    if (r.ok() || n > 0) ch.onDataMutated("/api/sessions/import");
                    host.exitTrashIfNeeded();
                    host.loadSessions();
                });
            }, () -> importing = false);
        });
    }

    void confirmExport(List<String> ids) {
        final List<String> targets = ids == null ? Collections.emptyList() : new ArrayList<>(ids);
        if (targets.isEmpty() || exporting) return;
        confirm(NativeTheme.t("导出"),
            NativeTheme.t("会话记录可能含有你贴过的密钥、令牌或文件内容。导出的压缩包请只发给你信任的地方。继续？"),
            UiCopy.cont(), "primary", () -> {
                if (exporting) return;
                exporting = true; host.renderChrome(); host.toast(NativeTheme.t("正在导出…"));
                host.runIo(() -> {
                    NativeDrawerClient.ExportResult r = NativeDrawerClient.exportSessions(host.appContext(), targets);
                    host.postUi(() -> {
                        exporting = false;
                        if (!r.ok()) { host.toast(NativeTheme.f("导出失败：{0}", r.error())); host.renderChrome(); }
                        else host.onExportSucceeded(r);
                    });
                }, () -> { exporting = false; host.renderChrome(); });
            });
    }

    void confirmBatchTrash(List<String> ids) {
        final List<String> targets = ids == null ? Collections.emptyList() : new ArrayList<>(ids);
        if (!trashing && !targets.isEmpty()) {
            confirm(NativeTheme.t("删除所选"),
                NativeTheme.f("把选中的 {0} 个会话移进回收站？{1} 天内可以恢复。", targets.size(), host.keepDays()),
                NativeTheme.t("移入回收站"), "danger", () -> execBatchTrash(targets, true));
        }
    }

    void execBatchTrash(List<String> ids, boolean exitSelect) {
        final List<String> targets = ids == null ? Collections.emptyList() : new ArrayList<>(ids);
        if (trashing || targets.isEmpty()) return;
        trashing = true; host.renderChrome();
        host.runIo(() -> {
            NativeDrawerClient.BatchTrashResult r = NativeDrawerClient.trashSessionsBatchDetailed(host.appContext(), targets);
            host.postUi(() -> {
                trashing = false;
                if (!r.ok()) { host.toast(UiCopy.deleteFailed(r.error())); host.renderChrome(); return; }
                CenterPageHost ch = host.centerHost();
                if (ch != null && !ch.currentSessionId().isEmpty() && r.done().contains(ch.currentSessionId())) ch.newChat("", "", "");
                if (r.failedCount() == 0) host.toast(NativeTheme.t("已移进回收站"));
                else if (r.goneCount() == 0) host.toast(NativeTheme.f("{0} 个已删除，{1} 个正在生成没删", r.doneCount(), r.busyCount()));
                else if (r.busyCount() == 0) host.toast(NativeTheme.f("{0} 个已删除，{1} 个已经不在了（别处删了或已在回收站）", r.doneCount(), r.goneCount()));
                else host.toast(NativeTheme.f("{0} 个已删除，{1} 个正在生成没删，{2} 个已经不在了", r.doneCount(), r.busyCount(), r.goneCount()));
                if (ch != null) ch.onDataMutated("/api/sessions/trash");
                host.onBatchTrashDone(exitSelect);
            });
        }, () -> { trashing = false; host.renderChrome(); });
    }

    void trashSingleSession(SessionSummary s) {
        if (trashing) return;
        trashing = true; host.renderChrome();
        CenterPageHost ch = host.centerHost();
        runOp(() -> NativeDrawerClient.trashSession(host.appContext(), s.id()), "/api/session/" + s.id(),
            NativeTheme.f("已移进回收站（{0} 天内可恢复）", host.keepDays()), "删除失败：{0}",
            () -> { if (ch != null && s.id().equals(ch.currentSessionId())) ch.newChat("", "", ""); host.loadSessions(); },
            () -> { trashing = false; host.renderChrome(); });
    }

    void openMoveProject(SessionSummary s) {
        if (SessionsPageLogic.LiveSets.fromSnapshot(host.liveSnapshot()).isBusy(s.id())) {
            host.toast(NativeTheme.t("这个会话还在跑，等它停下再挪")); return;
        }
        showTrackedDialog(SessionsPageDialogs.buildMoveProjectDialog(host.uiContext(), host.theme(), s, host.projects(), (pid, pName) ->
            host.runIo(() -> {
                NativeDrawerClient.MoveResult r = NativeDrawerClient.moveSessionWithCwd(host.appContext(), s.id(), pid);
                host.postUi(() -> {
                    if (r.ok()) {
                        host.toast(pName == null ? NativeTheme.t("已移出项目") : NativeTheme.f("已移到「{0}」", pName));
                        CenterPageHost ch = host.centerHost();
                        if (ch != null) ch.onDataMutated("/api/sessions/" + s.id() + "/move");
                        host.loadSessions();
                    } else host.toast(UiCopy.opFailed(r.error()));
                });
            }, null)));
    }

    static List<SessionSummary> patchSessionsForMeta(List<SessionSummary> sessions, NativeStreamEvent.SessionMeta sm, boolean[] hitOut) {
        String sid = sm.sessionId();
        boolean ren = "rename".equals(sm.op()) && sm.title() != null && !sm.title().isEmpty();
        boolean pin = "pin".equals(sm.op()), misc = "misc".equals(sm.op()), hit = false;
        List<SessionSummary> next = new ArrayList<>(sessions.size());
        for (SessionSummary s : sessions) {
            if (sid.equals(s.id())) {
                next.add(new SessionSummary(s.id(), ren ? sm.title() : s.title(), s.mtime(),
                    pin ? sm.pinned() : s.pinned(), misc ? sm.misc() : s.misc(), s.sizeKb(), s.cwd()));
                hit = true;
            } else next.add(s);
        }
        hitOut[0] = hit;
        return hit ? next : sessions;
    }

    static List<DrawerModels.SearchHit> patchSearchHitsForMeta(List<DrawerModels.SearchHit> hits, NativeStreamEvent.SessionMeta sm, boolean[] hitOut) {
        if (hits == null || hits.isEmpty()) return hits;
        String sid = sm.sessionId();
        boolean ren = "rename".equals(sm.op()) && sm.title() != null && !sm.title().isEmpty();
        boolean pin = "pin".equals(sm.op()), hit = false;
        List<DrawerModels.SearchHit> nh = new ArrayList<>(hits.size());
        for (DrawerModels.SearchHit h : hits) {
            if (sid.equals(h.id())) {
                nh.add(new DrawerModels.SearchHit(h.id(), ren ? sm.title() : h.title(), h.snippet(),
                    h.count(), h.inTitle(), h.mtime(), pin ? sm.pinned() : h.pinned(), h.sizeKb(), h.cwd()));
                hit = true;
            } else nh.add(h);
        }
        if (hit) hitOut[0] = true;
        return hit ? nh : hits;
    }

    static List<SessionSummary> removeSessionFromList(List<SessionSummary> sessions, String sid) {
        List<SessionSummary> next = new ArrayList<>(sessions.size());
        for (SessionSummary s : sessions) if (!sid.equals(s.id())) next.add(s);
        return next.size() != sessions.size() ? next : sessions;
    }
}
