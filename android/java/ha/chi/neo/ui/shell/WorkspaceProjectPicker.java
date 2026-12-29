package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.os.Handler;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * 共享项目选择器 UI 与移动执行器：
 * 供输入栏项目 pill 与左栏抽屉“移到项目”共同消费，状态计算全部委托给 WorkspaceProjectBinding。
 */
public final class WorkspaceProjectPicker {
    public record PickerModel(String title, String[] labels, String[] projectIds, int checkedIndex) {}

    interface Host {
        boolean isDestroyed();
        boolean isSessionRunning(String sessionId);
        void onProjectsSnapshotLoaded(List<NativeDrawerClient.ProjectItem> projects, String workspace);
        void onMoveResolved(String movedSid, String nextCwd);
    }

    private final Activity act;
    private final Handler ui;
    private final ExecutorService io;
    private final NativeChatView chatView;
    private final WorkspaceProjectBinding binding;
    private final Host host;
    private Dialog activeDialog;
    private long openTicket;

    WorkspaceProjectPicker(
        Activity act,
        Handler ui,
        ExecutorService io,
        NativeChatView chatView,
        WorkspaceProjectBinding binding,
        Host host
    ) {
        this.act = act;
        this.ui = ui;
        this.io = io;
        this.chatView = chatView;
        this.binding = binding;
        this.host = host;
    }

    public static PickerModel buildModel(
        List<NativeDrawerClient.ProjectItem> projects, String activeProjectId, boolean existingSession
    ) {
        int n = projects == null ? 0 : projects.size();
        String[] labels = new String[1 + n];
        String[] ids = new String[1 + n];
        String activeId = activeProjectId == null ? "" : activeProjectId;
        int checked = activeId.isEmpty() ? 0 : -1;
        labels[0] = (checked == 0 ? "✓ " : "") + NativeTheme.t("不放进项目");
        ids[0] = "";
        if (projects != null) {
            for (int i = 0; i < n; i++) {
                NativeDrawerClient.ProjectItem p = projects.get(i);
                boolean sel = p != null && p.id().equals(activeId);
                if (sel) checked = 1 + i;
                String name = p == null ? "" : p.name();
                labels[1 + i] = (sel ? "✓ " : "") + name;
                ids[1 + i] = p == null ? "" : p.id();
            }
        }
        String title = NativeTheme.t(existingSession ? "移到项目（会话记录跟着挪到项目目录）" : "项目");
        return new PickerModel(title, labels, ids, checked);
    }

    void refreshProjectsAsync() {
        if (host.isDestroyed() || io.isShutdown()) return;
        try {
            io.execute(() -> {
                NativeDrawerClient.ProjectsResult r = NativeDrawerClient.fetchProjects(act);
                if (r.ok()) ui.post(() -> {
                    if (!host.isDestroyed()) host.onProjectsSnapshotLoaded(r.projects(), r.workspace());
                });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁期间忽略迟到刷新 */ }
    }

    void dismiss() {
        openTicket++;
        if (activeDialog != null) {
            try { activeDialog.dismiss(); } catch (Exception ignored) { /* 窗口已摘除时忽略关闭异常 */ }
            activeDialog = null;
        }
    }

    void openForCurrentSession(String expectedSid, boolean sessionRunning) {
        if (host.isDestroyed()) return;
        String safeSid = expectedSid == null ? "" : expectedSid;
        if (!safeSid.isEmpty() && sessionRunning) {
            toast(NativeTheme.t("这个会话还在跑，等它停下再挪"));
            return;
        }
        openInternal(safeSid, "", true);
    }

    void openForDrawerSession(SessionSummary summary) {
        if (host.isDestroyed() || summary == null || summary.id().isEmpty()) return;
        if (host.isSessionRunning(summary.id())) {
            toast(NativeTheme.t("这个会话还在跑，等它停下再挪"));
            return;
        }
        openInternal(summary.id(), summary.cwd(), false);
    }

    private void openInternal(String targetSid, String fallbackSessionCwd, boolean requireActiveMatch) {
        if (host.isDestroyed() || io.isShutdown()) return;
        final long ticket = ++openTicket;
        try {
            io.execute(() -> {
                NativeDrawerClient.ProjectsResult r = NativeDrawerClient.fetchProjects(act);
                ui.post(() -> {
                    if (host.isDestroyed() || act.isFinishing() || act.isDestroyed() || ticket != openTicket) return;
                    if (r.ok()) {
                        host.onProjectsSnapshotLoaded(r.projects(), r.workspace());
                    } else if (!requireActiveMatch) {
                        toast(r.error());
                        return;
                    }
                    if (requireActiveMatch && !targetSid.equals(currentSessionId())) return;
                    List<NativeDrawerClient.ProjectItem> list = binding.cachedProjects();
                    String activePid = resolveActiveProjectId(targetSid, fallbackSessionCwd, list);
                    if (requireActiveMatch && list.isEmpty() && activePid.isEmpty()) {
                        toast(UiCopy.navProjects() + ": 0");
                        return;
                    }
                    PickerModel model = buildModel(list, activePid, !targetSid.isEmpty());
                    showPickerDialog(model, pid -> applySelection(ticket, targetSid, requireActiveMatch, pid));
                });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁期间忽略迟到异步任务 */ }
    }

    private String currentSessionId() { return chatView.controller().store().getState().sessionId(); }
    private String currentStoreCwd() { return chatView.controller().store().getState().cwd(); }

    private String resolveActiveProjectId(
        String targetSid, String fallbackSessionCwd, List<NativeDrawerClient.ProjectItem> list
    ) {
        if (targetSid.equals(currentSessionId())) {
            return binding.activeProjectIdFor(targetSid, currentStoreCwd());
        }
        NativeDrawerClient.ProjectItem matched = WorkspaceProjectBinding.findProjectByCwd(list, fallbackSessionCwd);
        return matched != null ? matched.id() : "";
    }

    private void applySelection(long ticket, String expectedSid, boolean requireActiveMatch, String pid) {
        if (host.isDestroyed() || ticket != openTicket) return;
        NativeDrawerClient.ProjectItem chosen = WorkspaceProjectBinding.findProjectById(binding.cachedProjects(), pid);
        if (expectedSid.isEmpty()) {
            if (!currentSessionId().isEmpty()) return;
            if (chosen == null) binding.clearDraftProject();
            else binding.setDraftProject(chosen.id(), chosen.path(), chosen.name());
            host.onMoveResolved("", binding.computeProjection("", "").filesDir());
            return;
        }
        if (requireActiveMatch && !expectedSid.equals(currentSessionId())) return;
        if (host.isSessionRunning(expectedSid)) {
            toast(NativeTheme.t("这个会话还在跑，等它停下再挪"));
            return;
        }
        if (io.isShutdown()) return;
        final String reqPid = chosen == null ? null : chosen.id();
        try {
            io.execute(() -> {
                NativeDrawerClient.MoveResult r = NativeDrawerClient.moveSessionWithCwd(act, expectedSid, reqPid);
                ui.post(() -> {
                    if (host.isDestroyed() || act.isFinishing() || act.isDestroyed()) return;
                    if (!r.ok()) {
                        toast(r.error().isEmpty() ? UiCopy.opFailed() : r.error());
                        return;
                    }
                    String nextCwd = !r.cwd().isEmpty()
                        ? r.cwd()
                        : (chosen != null ? chosen.path() : binding.defaultWorkspace());
                    toast(chosen != null
                        ? NativeTheme.f("已移到「{0}」", chosen.name())
                        : NativeTheme.t("已移出项目"));
                    host.onMoveResolved(expectedSid, nextCwd == null ? "" : nextCwd);
                });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁期间忽略迟到移动请求 */ }
    }

    private void showPickerDialog(PickerModel model, Consumer<String> onSelect) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        NativeTheme theme = chatView.currentTheme();
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(act, null);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(act, t, model.title(), 380);
        String[] labels = model.labels();
        String[] ids = model.projectIds();
        int n = Math.min(labels.length, ids.length);
        for (int i = 0; i < n; i++) {
            final int idx = i;
            boolean active = i == model.checkedIndex();
            String rawLabel = labels[i] == null ? "" : labels[i];
            String text = rawLabel.startsWith("✓ ") ? rawLabel.substring(2) : rawLabel;
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(t.dp(44));
            row.setPadding(t.dp(10), t.dp(9), t.dp(10), t.dp(9));
            row.setClickable(true);
            row.setFocusable(true);
            row.setStateListAnimator(null);
            int idleCol = active ? ThemeTokens.withAlpha(t.accent, t.dark ? 0x24 : 0x14) : Color.TRANSPARENT;
            int pressCol = ThemeTokens.withAlpha(active ? t.accent : t.fg, t.dark ? 0x26 : 0x12);
            row.setBackground(ThemeDialogControls.makePressableBg(idleCol, pressCol, 0, 0, t.dpF(10f)));

            ImageView iv = new ImageView(act);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(iv, i == 0 ? "ic_close" : "ic_folder", active ? t.accent : t.fgSub);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(t.dp(17), t.dp(17));
            ilp.setMarginEnd(t.dp(10));
            row.addView(iv, ilp);

            TextView tv = new TextView(act);
            tv.setIncludeFontPadding(false);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14f));
            tv.setTypeface(active ? t.uiBoldTypeface : t.uiTypeface);
            tv.setTextColor(active ? t.accent : t.fg);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setText(text);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (active) {
                ImageView ck = new ImageView(act);
                ck.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                ThemeIcons.applyTo(ck, "ic_check", t.accent);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(t.dp(16), t.dp(16));
                clp.setMarginStart(t.dp(8));
                row.addView(ck, clp);
            }
            row.setOnClickListener(v -> {
                gd.dismiss();
                if (onSelect != null) onSelect.accept(ids[idx]);
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = t.dp(2);
            gd.body().addView(row, rlp);
        }
        dismissDialogOnly();
        Dialog dlg = gd.dialog();
        activeDialog = dlg;
        gd.setOnDismiss(() -> { if (activeDialog == dlg) activeDialog = null; });
        gd.show();
    }

    private void dismissDialogOnly() {
        if (activeDialog != null) {
            try { activeDialog.dismiss(); } catch (Exception ignored) { /* 窗口已摘除时忽略关闭异常 */ }
            activeDialog = null;
        }
    }

    private void toast(String msg) { UiToast.show(act, chatView.currentTheme(), msg); }
}
