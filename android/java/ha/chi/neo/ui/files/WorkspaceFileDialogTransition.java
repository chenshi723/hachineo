package ha.chi.neo.ui.files;

import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.function.Consumer;

/**
 * 文件面板弹窗无缝过渡与内容装配助手：
 * - 当操作菜单正以居中 GoldenDialog 展示时，点击「删除 / 重命名 / 压缩 / 解压」直接复用同一弹窗容器原地替换内容；
 *   全程不销毁 Dialog Window、背景暗幕不断层，彻底消除「暗 → 闪白 1~2 帧 → 再暗」的闪烁；
 * - 若当前为宽屏浮窗（PopupWindow）或直接触发，则正常通过 DialogHolder 展示新弹窗（新窗上屏后再关闭旧浮窗）。
 */
final class WorkspaceFileDialogTransition {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private WorkspaceFileDialogTransition() {}

    static void showDeleteConfirm(
        Context ctx, NativeTheme theme, String path, boolean dir,
        Runnable onConfirm, WorkspaceFileDialogs.DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        FormControlsKit.GoldenDialog reuse = holder != null ? holder.activeReusableDialog() : null;
        if (reuse != null && holder.advanceEpochInPlace(reuse) > 0) {
            String name = WorkspaceFiles.name(path);
            String tpl = NativeTheme.t(dir ? "将永久删除文件夹「{0}」及其全部内容，无法恢复。" : "将永久删除文件「{0}」，无法恢复。");
            CharSequence msgText = WorkspaceFileDialogs.highlightSegment(tpl, tpl.replace("{0}", name), name, t.fg);
            populateDangerConfirm(ctx, t, reuse, NativeTheme.t("确认删除"), msgText, UiCopy.delete(), onConfirm, holder, true);
            return;
        }
        FormControlsKit.GoldenDialog gd = WorkspaceFileDialogs.buildDeleteConfirm(ctx, t, path, dir, onConfirm, holder);
        if (holder != null) holder.show(gd); else gd.show();
    }

    static void showBatchDeleteConfirm(
        Context ctx, NativeTheme theme, int count,
        Runnable onConfirm, WorkspaceFileDialogs.DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        FormControlsKit.GoldenDialog reuse = holder != null ? holder.activeReusableDialog() : null;
        if (reuse != null && holder.advanceEpochInPlace(reuse) > 0) {
            String tpl = NativeTheme.t("将永久删除选中的 {0} 项，无法恢复。"), num = String.valueOf(count);
            CharSequence msgText = WorkspaceFileDialogs.highlightSegment(tpl, tpl.replace("{0}", num), num, t.fg);
            populateDangerConfirm(ctx, t, reuse, NativeTheme.t("确认删除"), msgText,
                NativeTheme.f("删除（{0}）", count), onConfirm, holder, true);
            return;
        }
        FormControlsKit.GoldenDialog gd = WorkspaceFileDialogs.buildBatchDeleteConfirm(ctx, t, count, onConfirm, holder);
        if (holder != null) holder.show(gd); else gd.show();
    }

    static void showNamePrompt(
        Context ctx, NativeTheme theme, String title, String initial, String contextPath,
        String headerIcon, boolean isDir, Consumer<String> onConfirm, WorkspaceFileDialogs.DialogHolder holder
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        FormControlsKit.GoldenDialog reuse = holder != null ? holder.activeReusableDialog() : null;
        if (reuse != null && holder.advanceEpochInPlace(reuse) > 0) {
            populateNamePrompt(ctx, t, reuse, NativeTheme.t(title), initial, contextPath, headerIcon, isDir, onConfirm, holder, true);
            return;
        }
        FormControlsKit.GoldenDialog gd = WorkspaceFileDialogs.buildNamePrompt(
            ctx, t, title, initial, contextPath, headerIcon, isDir, onConfirm, holder);
        if (holder != null) holder.show(gd); else gd.show();
    }

    static void populateDangerConfirm(
        Context ctx, NativeTheme t, FormControlsKit.GoldenDialog gd, String title, CharSequence message,
        String okLabel, Runnable onConfirm, WorkspaceFileDialogs.DialogHolder holder, boolean inPlace
    ) {
        if (inPlace) {
            replaceHeaderBadge(ctx, t, gd, "ic_trash", t.errColor);
            gd.setTitle(title);
            gd.body().removeAllViews();
            gd.footer().removeAllViews();
            gd.footer().setVisibility(View.GONE);
        } else {
            gd.header().addView(ThemeDialogControls.makeIconBadge(ctx, t, "ic_trash", t.errColor), 0);
        }
        TextView msg = ThemeDialogControls.makeText(ctx, t, 14f, false, t.fgSub);
        msg.setLineSpacing(t.dpF(4f), 1f);
        msg.setText(message);
        gd.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));

        final boolean[] settled = { false };
        gd.addFooterButton(UiCopy.cancel(), t.tokens.rules.isSoftTonal() ? "subtle" : "ghost",
            WorkspaceFileDialogs.cancelAction(gd, holder, settled));
        gd.addFooterButton(okLabel, "danger", WorkspaceFileDialogs.wrapAction(gd, holder, settled, onConfirm));
        if (inPlace) fadeInContent(gd);
    }

    static void populateNamePrompt(
        Context ctx, NativeTheme t, FormControlsKit.GoldenDialog gd, String title, String initial,
        String contextPath, String headerIcon, boolean isDir, Consumer<String> onConfirm,
        WorkspaceFileDialogs.DialogHolder holder, boolean inPlace
    ) {
        if (inPlace) {
            replaceHeaderBadge(ctx, t, gd, headerIcon, t.accent);
            gd.setTitle(title);
            gd.body().removeAllViews();
            gd.footer().removeAllViews();
            gd.footer().setVisibility(View.GONE);
        } else if (headerIcon != null && !headerIcon.isEmpty()) {
            gd.header().addView(ThemeDialogControls.makeIconBadge(ctx, t, headerIcon, t.accent), 0);
        }
        WorkspaceFileDialogs.addCompactSubtitle(ctx, t, gd.body(), WorkspaceFileDialogs.compactDisplayPath(contextPath), 10);
        ThemeDialogControls.InputField field = ThemeDialogControls.makeInputField(
            ctx, t, NativeTheme.t("名称"), initial, WorkspaceFileDialogs.computeRenameSelectionEnd(initial, isDir));
        gd.body().addView(field.container, new LinearLayout.LayoutParams(MP, WC));
        ThemeDialogControls.attachAutoKeyboard(gd.dialog(), field.input);

        final String[] accepted = { "" };
        final boolean[] settled = { false };
        Runnable guardedCommit = WorkspaceFileDialogs.wrapAction(gd, holder, settled, () -> {
            if (onConfirm != null) onConfirm.accept(accepted[0]);
        });
        Runnable submit = () -> {
            String raw = field.input.getText() == null ? "" : field.input.getText().toString();
            String err = WorkspaceFileDialogs.validateFileNameError(raw);
            if (!err.isEmpty()) { field.setError(err); field.input.requestFocus(); return; }
            accepted[0] = raw.trim();
            guardedCommit.run();
        };
        field.input.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId != EditorInfo.IME_ACTION_DONE && actionId != EditorInfo.IME_ACTION_GO) return false;
            submit.run(); return true;
        });
        gd.addFooterButton(UiCopy.cancel(), t.tokens.rules.isSoftTonal() ? "subtle" : "ghost",
            WorkspaceFileDialogs.cancelAction(gd, holder, settled));
        TextView okBtn = gd.addFooterButton(UiCopy.confirm(), "primary", submit);
        Runnable syncBtn = () -> {
            String raw = field.input.getText() == null ? "" : field.input.getText().toString();
            boolean blank = raw.trim().isEmpty();
            String err = blank ? "" : WorkspaceFileDialogs.validateFileNameError(raw);
            field.setError(err);
            boolean ready = !blank && err.isEmpty();
            okBtn.setEnabled(ready); okBtn.setAlpha(ready ? 1f : 0.42f);
        };
        syncBtn.run();
        field.input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { syncBtn.run(); }
        });
        if (inPlace) fadeInContent(gd);
    }

    private static void replaceHeaderBadge(Context ctx, NativeTheme t, FormControlsKit.GoldenDialog gd,
                                           String iconName, int tintColor) {
        LinearLayout header = gd.header();
        if (header.getChildCount() >= 3) header.removeViewAt(0);
        if (iconName != null && !iconName.isEmpty()) {
            header.addView(ThemeDialogControls.makeIconBadge(ctx, t, iconName, tintColor), 0);
        }
    }

    private static void fadeInContent(FormControlsKit.GoldenDialog gd) {
        if (!UiMotion.enabled()) return;
        for (View v : new View[] { gd.body(), gd.footer() }) {
            if (v.getVisibility() != View.VISIBLE) continue;
            v.animate().cancel();
            v.setAlpha(0.72f);
            v.animate().alpha(1f).setDuration(160L).setInterpolator(UiMotion.linearOutSlowIn()).start();
        }
    }
}
