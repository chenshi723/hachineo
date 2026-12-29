package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

/** 会话管理页的多选 / 导出完成 / 回收站顶部模式条视图控制器。 */
final class SessionsPageModeBar {
    enum Mode { LIST, SELECT, EXPORTED, TRASH }

    interface Actions {
        void onToggleSelectAll();
        void onConfirmExportSelected();
        void onConfirmTrashSelected();
        void onExitSelectMode();
        void onSaveExportedAs();
        void onShareExported();
        void onOpenExportedDir();
        void onCloseExported();
        void onConfirmEmptyTrash();
        void onExitTrashMode();
    }

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context ctx;
    private final LinearLayout bar;
    private final Actions actions;
    private final GradientDrawable bg = new GradientDrawable();
    private final TextView[] btns = new TextView[5];
    private String lastKey = "";

    SessionsPageModeBar(Context ctx, LinearLayout bar, Actions actions) {
        this.ctx = ctx;
        this.bar = bar;
        this.actions = actions;
    }

    void render(
        NativeTheme theme, Mode mode, NativeDrawerClient.ExportResult exported,
        boolean hasTrash, int selectedCount, boolean allSelected,
        boolean exporting, boolean trashing, boolean purgingAll, int keepDays
    ) {
        if (mode == Mode.LIST || (mode == Mode.EXPORTED && exported == null)) {
            bar.setVisibility(View.GONE);
            return;
        }
        boolean trash = mode == Mode.TRASH;
        String file = mode == Mode.EXPORTED ? exported.file() : "";
        boolean hasFile = !file.isEmpty();
        boolean canOpen = hasFile && exported.shared() && !SessionsPageLogic.parentDirOf(file).isEmpty();
        String key = mode == Mode.SELECT ? "S"
            : (mode == Mode.EXPORTED ? ("E:" + hasFile + ":" + canOpen) : ("T:" + hasTrash));
        bar.setVisibility(View.VISIBLE);
        TrashUiStyle.setBottomMargin(bar, theme.dp(trash ? TrashUiStyle.CARD_GAP_DP : 8));
        if (trash) TrashUiStyle.applyCardChrome(bar, theme, bg);
        else PageShellKit.applyCardChrome(bar, theme, bg, 12, 10);
        if (!key.equals(lastKey)) rebuild(theme, mode, key, hasFile, canOpen, hasTrash);
        sync(theme, mode, exported, selectedCount, allSelected, exporting, trashing, purgingAll, keepDays);
    }

    private void rebuild(NativeTheme theme, Mode mode, String key, boolean hasFile, boolean canOpen, boolean hasTrash) {
        lastKey = key;
        bar.removeAllViews();
        for (int i = 0; i < btns.length; i++) btns[i] = null;
        if (mode == Mode.EXPORTED || mode == Mode.TRASH) {
            boolean tr = mode == Mode.TRASH;
            btns[0] = SessionsListAdapter.tv(ctx, theme, tr ? TrashUiStyle.META_SP : 13f, false, theme.fg);
            bar.addView(btns[0], SessionsListAdapter.llp(MP, WC, 0, 0, 0, theme.dp(tr ? TrashUiStyle.META_BTN_GAP_DP : 8)));
        }
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout row = SessionsListAdapter.hBox(ctx);
        hsv.addView(row, new FrameLayout.LayoutParams(WC, WC));
        if (mode == Mode.SELECT) {
            btns[0] = addModeBtn(row, theme, "ghost", actions::onToggleSelectAll);
            btns[1] = SessionsListAdapter.tv(ctx, theme, 13f, false, theme.fgSub);
            row.addView(btns[1], SessionsListAdapter.llp(WC, WC, theme.dp(8), 0, theme.dp(8), 0));
            btns[2] = addModeBtn(row, theme, "primary", actions::onConfirmExportSelected);
            btns[3] = addModeBtn(row, theme, "danger", actions::onConfirmTrashSelected);
            btns[4] = addModeBtn(row, theme, "ghost", actions::onExitSelectMode);
        } else if (mode == Mode.EXPORTED) {
            if (hasFile) {
                btns[1] = addModeBtn(row, theme, "primary", actions::onSaveExportedAs);
                btns[2] = addModeBtn(row, theme, "ghost", actions::onShareExported);
                if (canOpen) btns[3] = addModeBtn(row, theme, "ghost", actions::onOpenExportedDir);
            }
            btns[4] = addModeBtn(row, theme, "subtle", actions::onCloseExported);
        } else if (mode == Mode.TRASH) {
            if (hasTrash) {
                btns[1] = TrashUiStyle.addModeBtn(row, theme, TrashUiStyle.ButtonVariant.DANGER, actions::onConfirmEmptyTrash);
            }
            btns[2] = TrashUiStyle.addModeBtn(row, theme, TrashUiStyle.ButtonVariant.BACK, actions::onExitTrashMode);
        }
        bar.addView(hsv, new LinearLayout.LayoutParams(MP, WC));
    }

    private void sync(
        NativeTheme theme, Mode mode, NativeDrawerClient.ExportResult exported,
        int selectedCount, boolean allSelected, boolean exporting, boolean trashing,
        boolean purgingAll, int keepDays
    ) {
        if (mode == Mode.SELECT && btns[0] != null) {
            styleModeBtn(btns[0], theme, allSelected ? NativeTheme.t("全不选") : NativeTheme.t("全选"), "ghost", true);
            SessionsListAdapter.styleTv(btns[1], theme, 13f, false, theme.fgSub);
            btns[1].setText(NativeTheme.f("已选 {0} 个", selectedCount));
            styleModeBtn(btns[2], theme, NativeTheme.t("导出所选"), "primary", selectedCount > 0 && !exporting);
            styleModeBtn(btns[3], theme, NativeTheme.t("删除所选"), "danger", selectedCount > 0 && !trashing);
            styleModeBtn(btns[4], theme, NativeTheme.t("取消选择"), "ghost", true);
        } else if (mode == Mode.EXPORTED && exported != null && btns[0] != null) {
            SessionsListAdapter.styleTv(btns[0], theme, 13f, false, theme.fg);
            btns[0].setText(NativeTheme.f("已导出 {0} 个会话", exported.count()) + " · " + SessionsPageLogic.baseNameOf(exported.file()));
            styleModeBtn(btns[1], theme, NativeTheme.t("保存到…"), "primary", true);
            styleModeBtn(btns[2], theme, NativeTheme.t("分享…"), "ghost", true);
            styleModeBtn(btns[3], theme, NativeTheme.t("在文件浏览器打开"), "ghost", true);
            styleModeBtn(btns[4], theme, UiCopy.done(), "subtle", true);
        } else if (mode == Mode.TRASH && btns[0] != null) {
            TrashUiStyle.styleHint(btns[0], theme);
            btns[0].setText(NativeTheme.f("删除的会话在这里保留 {0} 天，之后自动清除。", keepDays));
            TrashUiStyle.styleButton(btns[1], theme, NativeTheme.t("清空回收站"), TrashUiStyle.ButtonVariant.DANGER, !purgingAll);
            TrashUiStyle.styleButton(btns[2], theme, NativeTheme.t("返回会话"), TrashUiStyle.ButtonVariant.BACK, true);
        }
    }

    private TextView addModeBtn(LinearLayout row, NativeTheme theme, String var, Runnable fn) {
        TextView b = PageShellKit.StyledButton.makeButton(ctx, theme, "", var, true, fn);
        int startMargin = row.getChildCount() > 0 ? theme.dp(6) : 0;
        row.addView(b, SessionsListAdapter.llp(WC, WC, startMargin, 0, 0, 0));
        return b;
    }

    private static void styleModeBtn(TextView b, NativeTheme theme, String lbl, String var, boolean en) {
        if (b == null) return;
        b.setText(lbl);
        PageShellKit.StyledButton.styleButton(b, theme, var, true);
        b.setEnabled(en);
        b.setAlpha(en ? 1f : 0.45f);
    }
}
