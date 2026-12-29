package ha.chi.neo.ui.composer;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemeDialogHelper;

import java.util.function.Consumer;

/**
 * 输入区原生弹窗入口门面（0 WebView，零动画）：
 * - ＋ 命令与附件面板（3/6 参兼容 + 8 参锚点/斜杠命令重载，委托 ComposerPlusSheet）
 * - 权限模式切换轻量原位 Popover（E3，切到「全部放行」前强制二次确认）
 * - #model-pick 模型与思考强度选择面板（5 参兼容 + 6 参锚点重载，委托 ComposerModelSheet）
 */
public final class ComposerPopups {
    private static final String[] PERM_MODES = {
        "default", "acceptEdits", "plan", "auto", "bypassPermissions"
    };

    private ComposerPopups() {}

    public static void showAttachMenu(Context ctx, NativeTheme theme, ComposerCallbacks cb) {
        showAttachMenu(ctx, theme, cb, null, null, null);
    }

    public static void showAttachMenu(
        Context ctx,
        NativeTheme theme,
        ComposerCallbacks cb,
        ComposerModels.SessionModelInfo curInfo,
        ComposerModels.QuotaBrief quota,
        Runnable onInsertAt
    ) {
        showAttachMenu(ctx, theme, null, cb, curInfo, quota, onInsertAt, null);
    }

    public static void showAttachMenu(
        Context ctx,
        NativeTheme theme,
        View anchor,
        ComposerCallbacks cb,
        ComposerModels.SessionModelInfo curInfo,
        ComposerModels.QuotaBrief quota,
        Runnable onInsertAt,
        Consumer<String> onInsertCommand
    ) {
        ComposerAttachMenuHelper.showAttachMenu(ctx, theme, anchor, cb, curInfo, quota, onInsertAt, onInsertCommand);
    }

    static void showPermModeDialog(Context ctx, NativeTheme theme, String currentMode, ComposerCallbacks cb) {
        showPermModeDialog(ctx, theme, null, currentMode, cb);
    }

    static void showPermModeDialog(
        Context ctx,
        NativeTheme theme,
        View anchor,
        String currentMode,
        ComposerCallbacks cb
    ) {
        if (ctx == null || theme == null) return;
        ComposerAttachMenuHelper.dismissImeAndRunWhenSettled(ctx, anchor, () -> {
            int availW = availWidthPx(ctx, anchor);
            int popW = Math.max(1, Math.min(theme.dp(340), availW - theme.dp(16)));
            int availH = availHeightPx(ctx, anchor);
            int maxH = Math.max(1, Math.round(availH * 0.72f));
            boolean useSheet = anchor == null || !anchor.isAttachedToWindow();
            if (!useSheet) {
                int[] loc = new int[2];
                anchor.getLocationInWindow(loc);
                android.view.WindowInsets insets = anchor.getRootWindowInsets();
                int safeTop = insets != null ? insets.getSystemWindowInsetTop() : 0;
                int above = loc[1] - safeTop - theme.dp(14);
                useSheet = above < theme.dp(96);
                if (!useSheet) maxH = Math.min(maxH, above);
            }

            LinearLayout panel = makeCappedPanel(ctx, maxH);
            panel.setPadding(theme.dp(6), theme.dp(6), theme.dp(6), theme.dp(6));
            Drawable bg = popoverPanelBg(theme, panelColor(theme), 14f);
            panel.setBackground(bg);

            ScrollView scroll = new ScrollView(ctx);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            scroll.setVerticalScrollBarEnabled(false);
            LinearLayout list = new LinearLayout(ctx);
            list.setOrientation(LinearLayout.VERTICAL);
            scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            panel.addView(scroll, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            PopupWindow pop = useSheet ? null : new PopupWindow(panel, popW, ViewGroup.LayoutParams.WRAP_CONTENT, true);
            if (pop != null) pop.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
            Dialog[] sheet = new Dialog[1];
            for (String m : PERM_MODES) {
                boolean active = m.equals(currentMode);
                boolean danger = "bypassPermissions".equals(m);
                list.addView(makePermRow(ctx, theme,
                    NativeTheme.t(LiveStatusModels.permissionModeLabel(m)),
                    modeDesc(m),
                    active, danger, () -> {
                        if (pop != null) pop.dismiss();
                        else if (sheet[0] != null) sheet[0].dismiss();
                        if (cb == null) return;
                        if (danger && !"bypassPermissions".equals(currentMode)) {
                            ThemeCompactDialog.showConfirm(
                                ctx, theme,
                                NativeTheme.t("切到「全部放行」？"),
                                NativeTheme.t("开启后常规操作将不再逐项询问，AI 可直接修改/删除文件、执行命令与联网（敏感红线操作仍会弹窗确认）。仅在信任当前任务时使用。"),
                                NativeTheme.t("确认开启"),
                                true,
                                () -> cb.onChangePermMode(m));
                        } else {
                            cb.onChangePermMode(m);
                        }
                    }));
            }

            if (pop != null) showAnchoredPopup(pop, panel, ctx, theme, anchor, popW, maxH, 6, bg);
            else sheet[0] = showBottomSheetDialog(ctx, theme, panel);
        });
    }

    static void showModelPicker(
        Context ctx,
        NativeTheme theme,
        ComposerModels.SessionModelInfo curInfo,
        ComposerModels.QuotaBrief quota,
        ComposerCallbacks cb
    ) {
        showModelPicker(ctx, theme, null, curInfo, quota, cb);
    }

    static void showModelPicker(
        Context ctx,
        NativeTheme theme,
        View anchor,
        ComposerModels.SessionModelInfo curInfo,
        ComposerModels.QuotaBrief quota,
        ComposerCallbacks cb
    ) {
        ComposerModelSheet.show(ctx, theme, anchor, curInfo, quota, cb);
    }

    static int panelColor(NativeTheme theme) {
        if (theme == null) return ha.chi.neo.ui.theme.UiColorTokens.INK_WHITE;
        return theme.tokens.rules.panelBgColor(theme.tokens, theme.dark);
    }

    private static View findColumnView(View anchor) {
        if (anchor == null) return null;
        if (anchor instanceof ComposerView && anchor.getWidth() > 0) return anchor;
        ViewParent p = anchor.getParent();
        while (p instanceof View v) {
            if (v instanceof ComposerView && v.getWidth() > 0) return v;
            p = v.getParent();
        }
        return null;
    }

    static int availWidthPx(Context ctx, View anchor) {
        View col = findColumnView(anchor);
        if (col != null) return col.getWidth();
        if (anchor != null && anchor.getRootView() != null && anchor.getRootView().getWidth() > 0) {
            return anchor.getRootView().getWidth();
        }
        return ctx.getResources().getDisplayMetrics().widthPixels;
    }

    static int availHeightPx(Context ctx, View anchor) {
        if (anchor != null && anchor.getRootView() != null && anchor.getRootView().getHeight() > 0) {
            return anchor.getRootView().getHeight();
        }
        return ctx.getResources().getDisplayMetrics().heightPixels;
    }

    static boolean useBottomSheet(int availWidthPx, float density) {
        return availWidthPx < Math.round(560f * Math.max(1f, density));
    }

    static Drawable popoverPanelBg(NativeTheme theme, int fill, float radiusDp) {
        return ComposerAttachMenuHelper.popoverPanelBg(theme, fill, radiusDp);
    }

    static GradientDrawable sheetTopPanelBg(NativeTheme theme) {
        return ComposerAttachMenuHelper.sheetTopPanelBg(theme);
    }

    static Dialog showBottomSheetDialog(Context ctx, NativeTheme theme, View content) {
        Dialog dlg = ThemeDialogHelper.createDialog(ctx, ThemeDialogHelper.resolveNoAnimDialogTheme(ctx, theme.dark));
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setCanceledOnTouchOutside(true);
        dlg.setContentView(content);
        ThemeDialogHelper.prepareBottomSheetDialog(dlg);
        ThemeDialogHelper.applyBottomSheetInsets(content);
        ThemeDialogHelper.showZeroAnim(dlg, d -> ThemeDialogHelper.prepareBottomSheetDialog(dlg));
        return dlg;
    }

    static void showAnchoredPopup(
        PopupWindow pop,
        View content,
        Context ctx,
        NativeTheme theme,
        View anchor,
        int widthPx,
        int maxHeightPx,
        int gapDp,
        Drawable bg
    ) {
        showAnchoredPopup(pop, content, ctx, theme, anchor, widthPx, maxHeightPx, gapDp, bg, null);
    }

    static void showAnchoredPopup(
        PopupWindow pop,
        View content,
        Context ctx,
        NativeTheme theme,
        View anchor,
        int widthPx,
        int maxHeightPx,
        int gapDp,
        Drawable bg,
        Runnable onDismiss
    ) {
        pop.setWidth(widthPx);
        pop.setHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
        ThemeDialogHelper.preparePopupWindow(pop, ctx, bg);
        ThemeDialogHelper.setPopupDirection(pop, true);
        pop.setElevation(0f);
        if (anchor != null) {
            if (!anchor.isAttachedToWindow()) {
                if (onDismiss != null) onDismiss.run();
                return;
            }
            int[] loc = new int[2];
            anchor.getLocationInWindow(loc);
            View col = findColumnView(anchor);
            int colLeft = 0;
            int colW = availWidthPx(ctx, anchor);
            if (col != null) {
                int[] colLoc = new int[2];
                col.getLocationInWindow(colLoc);
                colLeft = colLoc[0];
            }
            int colRight = colLeft + colW;
            int center = loc[0] + anchor.getWidth() / 2;
            int rawX = center > colLeft + colW / 2 ? (loc[0] + anchor.getWidth() - widthPx) : loc[0];
            int x = Math.max(colLeft + theme.dp(8), Math.min(rawX, colRight - widthPx - theme.dp(8)));
            View root = anchor.getRootView();
            int winH = root != null && root.getHeight() > 0 ? root.getHeight() : availHeightPx(ctx, anchor);
            int yFromBottom = Math.max(theme.dp(12), winH - loc[1] + theme.dp(gapDp));
            View.OnAttachStateChangeListener detachGuard = new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override public void onViewDetachedFromWindow(View v) {
                    v.removeOnAttachStateChangeListener(this);
                    if (pop.isShowing()) {
                        try { pop.dismiss(); }
                        catch (IllegalArgumentException ignored) { /* 窗口已分离时安全忽略 */ }
                    }
                }
            };
            pop.setOnDismissListener(() -> {
                anchor.removeOnAttachStateChangeListener(detachGuard);
                if (onDismiss != null) onDismiss.run();
            });
            anchor.addOnAttachStateChangeListener(detachGuard);
            try {
                pop.showAtLocation(anchor, Gravity.BOTTOM | Gravity.START, x, yFromBottom);
            } catch (RuntimeException ignored) {
                /* Activity 已销毁或窗口令牌失效时清理监听并安全回落 */
                anchor.removeOnAttachStateChangeListener(detachGuard);
                if (onDismiss != null) onDismiss.run();
            }
        } else if (ctx instanceof Activity act && act.getWindow() != null) {
            if (onDismiss != null) pop.setOnDismissListener(onDismiss::run);
            try {
                pop.showAtLocation(act.getWindow().getDecorView(),
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, theme.dp(64));
            } catch (RuntimeException ignored) {
                /* Activity 已销毁或窗口令牌失效时安全忽略 */
                if (onDismiss != null) onDismiss.run();
            }
        }
    }

    static Drawable pressableRowBg(NativeTheme theme, int activeBg, boolean active, float radiusDp) {
        return ComposerAttachMenuHelper.pressableRowBg(theme, activeBg, active, radiusDp);
    }

    private static String modeDesc(String m) {
        return switch (m) {
            case "acceptEdits" -> NativeTheme.t("改文件不问，跑命令还要问");
            case "plan" -> NativeTheme.t("只读和出计划，等你批准再动手");
            case "auto" -> NativeTheme.isCodex() ? NativeTheme.t("由 Codex 自动判断哪些操作需要确认") : NativeTheme.t("由 Antigravity 自动判断哪些操作需要确认");
            case "bypassPermissions" -> NativeTheme.isCodex()
                ? NativeTheme.t("常规操作不问，Codex 可直接改删文件、跑命令；敏感红线操作仍会确认")
                : NativeTheme.t("常规操作不问，Antigravity 可直接改删文件、跑命令；敏感红线操作仍会确认");
            default -> NativeTheme.t("读文件不问；改文件、跑命令、联网前先问你");
        };
    }

    private static View makePermRow(
        Context ctx,
        NativeTheme theme,
        String title,
        String desc,
        boolean active,
        boolean danger,
        Runnable onClick
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setClickable(true);
        row.setFocusable(true);
        row.setStateListAnimator(null);
        row.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        row.setBackground(pressableRowBg(theme, theme.tokens.bg3, active, 10f));
        row.setOnClickListener(v -> onClick.run());

        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
        tv.setTextColor(danger ? theme.tokens.errColor : theme.fg);
        tv.setTypeface(theme.uiBoldTypeface);
        tv.setIncludeFontPadding(false);
        row.addView(tv);

        TextView mv = new TextView(ctx);
        mv.setText(desc);
        mv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        mv.setTextColor(theme.tokens.fg3Decor);
        mv.setTypeface(theme.uiTypeface);
        mv.setIncludeFontPadding(false);
        mv.setPadding(0, theme.dp(2), 0, 0);
        row.addView(mv);
        return row;
    }

    static TextView makeUiText(Context ctx, NativeTheme theme, String text, float sp, int color, boolean bold) {
        return ComposerAttachMenuHelper.makeUiText(ctx, theme, text, sp, color, bold);
    }

    static LinearLayout makeCappedPanel(Context ctx, int capH) {
        return ComposerAttachMenuHelper.makeCappedPanel(ctx, capH);
    }

    static ImageView makeCloseIconBtn(Context ctx, NativeTheme theme, Runnable onClose) {
        return ComposerAttachMenuHelper.makeCloseIconBtn(ctx, theme, onClose);
    }

    static HorizontalScrollView makeSegRow(Context ctx, NativeTheme theme, LinearLayout[] troughOut) {
        return ComposerAttachMenuHelper.makeSegRow(ctx, theme, troughOut);
    }
}
