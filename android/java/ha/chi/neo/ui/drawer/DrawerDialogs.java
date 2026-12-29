package ha.chi.neo.ui.drawer;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeAnchorBounds;
import ha.chi.neo.ui.theme.ThemeAnchorMenu;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.List;

/** 左栏抽屉会话菜单、确认与重命名弹窗（R3 零动画：统一经 ThemeCompactDialog 与 ThemeDialogHelper 展示）。 */
public final class DrawerDialogs {
    private DrawerDialogs() {}

    public static int resolveThemeId(boolean dark) {
        return NativeTheme.resolveAlertDialogTheme(dark);
    }

    static void showSessionMenu(Context ctx, NativeTheme theme, SessionSummary summary, DrawerCallbacks cb) {
        showSessionMenu(ctx, theme, null, summary, cb);
    }

    /** 纯 JVM 可测：会话菜单宽度严格收敛在 [1, min(236dp, screenW - 16dp)]，杜绝窄屏反转溢出。 */
    public static int computeSessionMenuWidthPx(int screenW, float density) {
        float d = Math.max(1f, density);
        return Math.min(Math.round(236f * d), Math.max(1, screenW - Math.round(16f * d)));
    }

    static void showSessionMenu(
        Context ctx, NativeTheme theme, View anchor, SessionSummary summary, DrawerCallbacks cb
    ) {
        if (!ThemeDialogControls.isContextUsable(ctx) || theme == null || cb == null || summary == null) return;
        SkinRules rules = theme.tokens.rules;
        int screenW = ThemeAnchorMenu.effectiveWindowWidthPx(ctx, anchor);
        int screenH = ThemeAnchorMenu.effectiveWindowHeightPx(ctx, anchor);
        int popW = computeSessionMenuWidthPx(screenW, theme.density);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(theme.dp(6), theme.dp(6), theme.dp(6), theme.dp(6));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(rules.panelBgColor(theme.tokens, theme.dark));
        cardBg.setCornerRadius(theme.dpF(12f));
        cardBg.setStroke(theme.borderPx(1f), theme.tokens.border);
        card.setBackground(cardBg);

        float elevPx = theme.dpF(6f);
        ThemeDialogHelper.applyLightShadow(card, elevPx, rules.cardShadowColor(theme.dark));

        ScrollView scroll = new ScrollView(ctx);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        PopupWindow pop = new PopupWindow(card, popW, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        ThemeDialogControls.ActionGate gate = new ThemeDialogControls.ActionGate();
        pop.setOnDismissListener(gate::cancel);
        for (DrawerLogic.SessionMenuAction act : DrawerLogic.SESSION_MENU_ORDER) {
            if (act == DrawerLogic.SessionMenuAction.TRASH) {
                View div = new View(ctx);
                div.setBackgroundColor(theme.tokens.border);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f));
                dlp.setMargins(theme.dp(4), theme.dp(5), theme.dp(4), theme.dp(5));
                list.addView(div, dlp);
            }
            list.addView(makeSessionMenuRow(ctx, theme, pop, gate, summary, cb, act));
        }

        ThemeDialogHelper.preparePopupWindow(pop, ctx, cardBg, elevPx);
        int maxH = Math.max(theme.dp(120), screenH - theme.dp(24));
        card.measure(
            View.MeasureSpec.makeMeasureSpec(popW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
        );
        int popH = Math.min(maxH, Math.max(1, card.getMeasuredHeight()));

        if (anchor != null && anchor.isAttachedToWindow() && anchor.getWindowToken() != null) {
            int[] loc = new int[2];
            anchor.getLocationInWindow(loc);
            int margin = theme.dp(8);
            boolean isRtl = anchor.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            ThemeAnchorMenu.AnchorPos pos = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
                loc[0], loc[1], anchor.getWidth(), anchor.getHeight(), popW, popH,
                new ThemeAnchorBounds.VisibleBounds(0, 0, Math.max(1, screenW), Math.max(1, screenH)),
                margin, theme.dp(2), isRtl);
            try {
                pop.showAtLocation(anchor, Gravity.NO_GRAVITY, pos.x(), pos.y());
            } catch (RuntimeException ignored) { /* 窗口销毁期忽略浮窗展示异常 */ }
        } else {
            Activity act = ThemeAnchorBounds.unwrapActivity(ctx);
            if (act != null && !act.isFinishing() && !act.isDestroyed() && act.getWindow() != null) {
                try {
                    pop.showAtLocation(act.getWindow().getDecorView(), Gravity.CENTER, 0, 0);
                } catch (RuntimeException ignored) { /* 窗口销毁期忽略浮窗展示异常 */ }
            }
        }
    }

    private static View makeSessionMenuRow(
        Context ctx, NativeTheme theme, PopupWindow pop, ThemeDialogControls.ActionGate gate,
        SessionSummary summary, DrawerCallbacks cb, DrawerLogic.SessionMenuAction act
    ) {
        return switch (act) {
            case PIN -> makeMenuRow(ctx, theme, "ic_pin",
                summary.pinned() > 0L ? NativeTheme.t("取消置顶") : NativeTheme.t("置顶"),
                false, () -> runMenuOnce(pop, gate, () -> cb.onPinSession(summary, summary.pinned() == 0L)));
            case MOVE_PROJECT -> makeMenuRow(ctx, theme, "ic_folder", NativeTheme.t("移到项目…"),
                false, () -> runMenuOnce(pop, gate, () -> cb.onMoveSessionToProject(summary)));
            case RENAME -> makeMenuRow(ctx, theme, "ic_tool_edit", NativeTheme.t("重命名"),
                false, () -> runMenuOnce(pop, gate, () -> showRenameDialog(ctx, theme, summary, cb)));
            case MISC -> makeMenuRow(ctx, theme, "ic_tool_list",
                summary.misc() ? NativeTheme.t("移出杂项") : NativeTheme.t("归入杂项"),
                false, () -> runMenuOnce(pop, gate, () -> cb.onSetMiscSession(summary, !summary.misc())));
            case EXPORT -> makeMenuRow(ctx, theme, "ic_share", NativeTheme.t("导出"),
                false, () -> runMenuOnce(pop, gate, () -> cb.onExportSession(summary)));
            case TRASH -> makeMenuRow(ctx, theme, "ic_trash", NativeTheme.t("删除（进回收站）"),
                true, () -> runMenuOnce(pop, gate, () -> cb.onTrashSession(summary)));
        };
    }

    private static void runMenuOnce(PopupWindow pop, ThemeDialogControls.ActionGate gate, Runnable action) {
        if (!gate.claim()) return;
        ThemeDialogControls.safeDismiss(pop);
        if (action != null) action.run();
    }

    private static View makeMenuRow(
        Context ctx, NativeTheme theme, String iconName, String label, boolean danger, Runnable onClick
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClickable(true);
        row.setFocusable(true);
        row.setStateListAnimator(null);
        row.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));

        float r = theme.dpF(9f);
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(theme.tokens.bg2);
        pressed.setCornerRadius(r);
        GradientDrawable idle = new GradientDrawable();
        idle.setColor(Color.TRANSPARENT);
        idle.setCornerRadius(r);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[] { android.R.attr.state_pressed }, pressed);
        sld.addState(new int[] { android.R.attr.state_focused }, pressed);
        sld.addState(new int[0], idle);
        row.setBackground(sld);
        row.setOnClickListener(v -> onClick.run());

        int fgCol = danger ? theme.errColor : theme.fg;
        int iconCol = danger ? theme.errColor : theme.fgSub;
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(iv, iconName, iconCol);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(17), theme.dp(17));
        ilp.rightMargin = theme.dp(10);
        row.addView(iv, ilp);

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        tv.setTextColor(fgCol);
        tv.setTypeface(theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    static void showRenameDialog(Context ctx, NativeTheme theme, SessionSummary summary, DrawerCallbacks cb) {
        if (!ThemeDialogControls.isContextUsable(ctx) || summary == null) return;
        ThemeCompactDialog.showInput(
            ctx, theme,
            NativeTheme.t("新的会话名称"),
            summary.title(),
            NativeTheme.t("新的会话名称"),
            UiCopy.save(),
            name -> !name.isEmpty(),
            name -> { if (cb != null) cb.onRenameSession(summary, name); }
        );
    }

    static void confirmClearMisc(Context ctx, NativeTheme theme, List<String> ids, int keepDays, DrawerCallbacks cb) {
        if (!ThemeDialogControls.isContextUsable(ctx) || ids == null || ids.isEmpty() || cb == null) return;
        ThemeCompactDialog.showConfirm(
            ctx, theme,
            NativeTheme.t("清空杂项"),
            NativeTheme.f("将杂项里的 {0} 个会话移入回收站？（保留 {1} 天内可恢复）", ids.size(), keepDays),
            NativeTheme.t("移入回收站"), false,
            () -> cb.onClearMiscSessions(ids)
        );
    }

    static void confirmPurgeSingle(Context ctx, NativeTheme theme, String id, DrawerCallbacks cb) {
        if (!ThemeDialogControls.isContextUsable(ctx) || cb == null) return;
        ThemeCompactDialog.showConfirm(
            ctx, theme,
            NativeTheme.t("彻底删除"),
            NativeTheme.t("彻底删除这个会话？删除后不可恢复。"),
            NativeTheme.t("彻底删除"), true,
            () -> cb.onPurgeTrash(id)
        );
    }

    static void confirmEmptyTrash(Context ctx, NativeTheme theme, int count, DrawerCallbacks cb) {
        if (!ThemeDialogControls.isContextUsable(ctx) || cb == null || count <= 0) return;
        ThemeCompactDialog.showConfirm(
            ctx, theme,
            NativeTheme.t("清空回收站"),
            NativeTheme.f("彻底删除回收站里的全部 {0} 个会话？不可恢复。", count),
            NativeTheme.t("全部删除"), true,
            cb::onEmptyTrash
        );
    }
}
