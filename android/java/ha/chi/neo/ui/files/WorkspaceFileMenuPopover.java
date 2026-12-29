package ha.chi.neo.ui.files;

import android.content.Context;
import android.view.View;
import android.widget.PopupWindow;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeAnchorMenu;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * 文件面板手机/平板自适应菜单分发器：
 * - 宽屏（≥680dp 平板/横屏）且具备锚点视图时，经 ThemeAnchorMenu 贴行/贴按钮浮动弹出；
 * - 窄屏（<680dp 手机/窄分屏）或无锚点时，自动回退为居中紧凑卡片（WorkspaceFileDialogs）；
 * - 两条路径统一接入 DialogHolder 托管，返回键、点击空白、分屏改几何或销毁面板均干净退场并阻断悬挂回调。
 */
final class WorkspaceFileMenuPopover {
    private WorkspaceFileMenuPopover() {}

    static boolean shouldUseAnchorPopover(int screenWidthPx, float density, boolean anchorReady) {
        return ThemeAnchorMenu.shouldUseAnchorPopover(screenWidthPx, density, anchorReady);
    }

    static void showActionMenu(
        Context ctx, NativeTheme theme, View anchor, String title, String subtitle, String headerIcon,
        List<WorkspaceFileDialogs.ActionSpec> items, WorkspaceFileDialogs.DialogHolder holder
    ) {
        if (!ThemeDialogControls.isContextUsable(ctx)) return;
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        int screenW = ThemeAnchorMenu.effectiveWindowWidthPx(ctx, anchor);
        boolean anchorReady = anchor != null && anchor.isAttachedToWindow();
        if (!shouldUseAnchorPopover(screenW, t.density, anchorReady)) {
            var gd = WorkspaceFileDialogs.buildActionMenu(ctx, t, title, subtitle, headerIcon, items, holder);
            showDialogSafe(gd, holder);
            return;
        }
        List<ThemeAnchorMenu.MenuItem> mapped = new ArrayList<>();
        java.util.Set<Runnable> transitionActions = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (items != null) {
            for (WorkspaceFileDialogs.ActionSpec spec : items) {
                if (spec == null) continue;
                if (spec.transitionsDialog() && spec.action() != null) transitionActions.add(spec.action());
                mapped.add(new ThemeAnchorMenu.MenuItem(spec.icon(), spec.label(), spec.danger(), false, spec.action()));
            }
        }
        final boolean[] settled = { false };
        ThemeAnchorMenu.Built built = ThemeAnchorMenu.build(ctx, t, title, subtitle, headerIcon,
            ThemeAnchorMenu.DEFAULT_WIDTH_DP, mapped,
            (pop, action) -> holder != null
                ? (transitionActions.contains(action) ? holder.guardTransition(pop, action) : holder.guardToken(pop, action))
                : () -> { if (settled[0]) return; settled[0] = true; ThemeDialogControls.safeDismiss(pop); if (action != null) action.run(); });
        openPopover(built, anchor, holder);
    }

    static void showSingleChoice(
        Context ctx, NativeTheme theme, View anchor, String title, String[] labels, int checkedIndex,
        IntConsumer onPick, WorkspaceFileDialogs.DialogHolder holder
    ) {
        if (!ThemeDialogControls.isContextUsable(ctx)) return;
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        int screenW = ThemeAnchorMenu.effectiveWindowWidthPx(ctx, anchor);
        boolean anchorReady = anchor != null && anchor.isAttachedToWindow();
        if (!shouldUseAnchorPopover(screenW, t.density, anchorReady)) {
            var gd = WorkspaceFileDialogs.buildSingleChoiceDialog(ctx, t, title, labels, checkedIndex, onPick, holder);
            showDialogSafe(gd, holder);
            return;
        }
        List<ThemeAnchorMenu.MenuItem> mapped = new ArrayList<>();
        int n = labels == null ? 0 : labels.length;
        for (int i = 0; i < n; i++) {
            final int idx = i;
            String lbl = labels[i] == null ? "" : labels[i];
            mapped.add(new ThemeAnchorMenu.MenuItem(null, lbl, false, i == checkedIndex,
                () -> { if (onPick != null) onPick.accept(idx); }));
        }
        final boolean[] settled = { false };
        ThemeAnchorMenu.Built built = ThemeAnchorMenu.build(ctx, t, title, null, null,
            208, mapped,
            (pop, action) -> holder != null ? holder.guardToken(pop, action)
                : () -> { if (settled[0]) return; settled[0] = true; ThemeDialogControls.safeDismiss(pop); if (action != null) action.run(); });
        openPopover(built, anchor, holder);
    }

    static void trackOpenedDialog(
        FormControlsKit.GoldenDialog gd, Runnable[] onDismissSlot, WorkspaceFileDialogs.DialogHolder holder
    ) {
        if (gd == null || holder == null) return;
        holder.openHandle(new WorkspaceFileDialogs.DialogHolder.Handle() {
            @Override public boolean isShowing() { return gd.isShowing(); }
            @Override public void show() {}
            @Override public void dismiss() { ThemeDialogControls.safeDismiss(gd.dialog()); }
            @Override public void setOnDismiss(Runnable cb) { onDismissSlot[0] = cb; }
        }, gd.dialog(), false, false);
    }

    static boolean safeShowDialog(FormControlsKit.GoldenDialog gd, Context ctx, NativeTheme theme) {
        if (gd == null || !ThemeDialogControls.isContextUsable(ctx)) return false;
        ThemeDialogHelper.softenDetailDialog(gd.dialog(), theme);
        if (!ThemeDialogControls.safeShow(gd.dialog(), ctx)) return false;
        UiToast.bindDialog(gd.dialog());
        return true;
    }

    private static void showDialogSafe(FormControlsKit.GoldenDialog gd, WorkspaceFileDialogs.DialogHolder holder) {
        try {
            if (holder != null) holder.show(gd); else gd.show();
        } catch (RuntimeException ignored) { /* 窗口摘除竞态下忽略弹窗展示异常 */ }
    }

    private static void openPopover(ThemeAnchorMenu.Built built, View anchor, WorkspaceFileDialogs.DialogHolder holder) {
        PopupWindow pop = built.popup();
        openPopoverWith(holder, pop, () -> built.showAt(anchor), pop::isShowing,
            () -> ThemeDialogControls.safeDismiss(pop),
            cb -> pop.setOnDismissListener(cb == null ? null : cb::run));
    }

    /** 纯 JVM 可测：浮窗展示失败返回 false 时立刻回滚 DialogHolder，杜绝僵尸 activeToken（CE-10）。 */
    static boolean openPopoverWith(
        WorkspaceFileDialogs.DialogHolder holder, Object token, BooleanSupplier showAt,
        BooleanSupplier isShowing, Runnable dismiss, Consumer<Runnable> setOnDismiss
    ) {
        if (holder == null) {
            try { return showAt != null && showAt.getAsBoolean(); }
            catch (RuntimeException ignored) { /* 窗口摘除竞态下忽略浮窗异常 */ return false; }
        }
        final boolean[] shown = { false };
        try {
            holder.openHandle(new WorkspaceFileDialogs.DialogHolder.Handle() {
                @Override public boolean isShowing() { return isShowing != null && isShowing.getAsBoolean(); }
                @Override public void show() { shown[0] = showAt != null && showAt.getAsBoolean(); }
                @Override public void dismiss() { if (dismiss != null) dismiss.run(); }
                @Override public void setOnDismiss(Runnable onDismiss) { if (setOnDismiss != null) setOnDismiss.accept(onDismiss); }
            }, token, true, true);
        } catch (RuntimeException ignored) { /* 窗口销毁期安全回滚由 openHandle 与下方 dismiss 兜底 */ }
        if (!shown[0]) holder.dismiss();
        return shown[0];
    }
}
