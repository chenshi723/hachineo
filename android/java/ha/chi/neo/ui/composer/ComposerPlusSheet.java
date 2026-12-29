package ha.chi.neo.ui.composer;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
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

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * E1：输入框左侧「＋」命令与附件面板（< 560dp 贴底 Bottom Sheet，>= 560dp 锚定 plusBtn 上方 360dp Popover）。
 */
final class ComposerPlusSheet {
    private ComposerPlusSheet() {}

    static void show(
        Context ctx,
        NativeTheme theme,
        View anchor,
        ComposerCallbacks cb,
        ComposerModels.SessionModelInfo curInfo,
        ComposerModels.QuotaBrief quota,
        Runnable onInsertAt,
        Consumer<String> onInsertCommand
    ) {
        if (ctx == null || theme == null) return;
        ComposerAttachMenuHelper.dismissImeAndRunWhenSettled(ctx, anchor, () -> {
            int availW = ComposerPopups.availWidthPx(ctx, anchor);
            int availH = ComposerPopups.availHeightPx(ctx, anchor);
            boolean asSheet = anchor == null || ComposerPopups.useBottomSheet(availW, theme.density);

            int popW = Math.min(theme.dp(360), availW - theme.dp(24));
            int popMaxH = Math.max(theme.dp(240), availH - theme.dp(80));
            if (!asSheet && anchor != null) {
                int[] loc = new int[2];
                anchor.getLocationInWindow(loc);
                int roomAbove = loc[1] > theme.dp(160) ? Math.max(theme.dp(160), loc[1] - theme.dp(26)) : popMaxH;
                popMaxH = Math.min(Math.round(popW * 1.618f), roomAbove);
            }
            final int maxH = asSheet ? Math.round(availH * 0.8f) : popMaxH;
            LinearLayout panel = new LinearLayout(ctx) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int hMode = MeasureSpec.getMode(heightMeasureSpec);
                    int hSize = MeasureSpec.getSize(heightMeasureSpec);
                    int cap = hMode == MeasureSpec.UNSPECIFIED ? maxH : Math.min(hSize, maxH);
                    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
                }
            };
            panel.setOrientation(LinearLayout.VERTICAL);

            final Runnable[] dismissRef = new Runnable[1];
            if (asSheet) {
                panel.setBackground(ComposerPopups.sheetTopPanelBg(theme));
                panel.setPadding(theme.dp(12), theme.dp(8), theme.dp(12), theme.dp(14));
                View grab = new View(ctx);
                GradientDrawable grabBg = new GradientDrawable();
                grabBg.setColor(theme.tokens.border);
                grabBg.setCornerRadius(theme.dpF(2f));
                grab.setBackground(grabBg);
                LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(theme.dp(36), theme.dp(4));
                glp.gravity = Gravity.CENTER_HORIZONTAL;
                glp.bottomMargin = theme.dp(10);
                panel.addView(grab, glp);
            } else {
                Drawable popBg = ComposerPopups.popoverPanelBg(theme, ComposerPopups.panelColor(theme), 16f);
                panel.setBackground(popBg);
                panel.setPadding(theme.dp(8), theme.dp(8), theme.dp(8), theme.dp(8));
                PopupWindow pop = new PopupWindow(panel, popW, ViewGroup.LayoutParams.WRAP_CONTENT, true);
                pop.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
                dismissRef[0] = pop::dismiss;
                buildBody(ctx, theme, panel, anchor, cb, curInfo, quota, onInsertAt, onInsertCommand, dismissRef);
                ComposerPopups.showAnchoredPopup(pop, panel, ctx, theme, anchor, popW, popMaxH, 10, popBg, null);
                return;
            }

            buildBody(ctx, theme, panel, anchor, cb, curInfo, quota, onInsertAt, onInsertCommand, dismissRef);
            Dialog dlg = ComposerPopups.showBottomSheetDialog(ctx, theme, panel);
            dismissRef[0] = dlg::dismiss;
        });
    }

    private static void buildBody(
        Context ctx,
        NativeTheme theme,
        LinearLayout panel,
        View anchor,
        ComposerCallbacks cb,
        ComposerModels.SessionModelInfo curInfo,
        ComposerModels.QuotaBrief quota,
        Runnable onInsertAt,
        Consumer<String> onInsertCommand,
        Runnable[] dismissRef
    ) {
        ScrollView scroll = new ScrollView(ctx);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout tiles = new LinearLayout(ctx);
        tiles.setOrientation(LinearLayout.HORIZONTAL);
        tiles.setPadding(theme.dp(4), theme.dp(2), theme.dp(4), theme.dp(10));
        tiles.addView(makeTile(ctx, theme, "ic_paperclip", NativeTheme.t("附加文件"), () -> {
            dismiss(dismissRef);
            if (cb != null) cb.onPickFiles();
        }), equalColLp());
        tiles.addView(makeTile(ctx, theme, "ic_camera", NativeTheme.t("拍照"), () -> {
            dismiss(dismissRef);
            if (cb != null) cb.onTakePhoto();
        }), equalColLp());
        tiles.addView(makeTile(ctx, theme, "ic_folder", NativeTheme.t("浏览文件"), () -> {
            dismiss(dismissRef);
            if (cb == null || !cb.onBrowseFiles()) {
                if (onInsertAt != null) onInsertAt.run();
            }
        }), equalColLp());
        body.addView(tiles);

        View divider = new View(ctx);
        divider.setBackgroundColor(theme.tokens.border);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f));
        dlp.leftMargin = theme.dp(4);
        dlp.rightMargin = theme.dp(4);
        dlp.bottomMargin = theme.dp(6);
        body.addView(divider, dlp);

        body.addView(makeItem(ctx, theme, "ic_sliders",
            NativeTheme.isCodex() ? NativeTheme.t("模型与推理力度") : NativeTheme.t("模型与思考强度"), null, () -> {
            dismiss(dismissRef);
            ComposerPopups.showModelPicker(ctx, theme, anchor, curInfo, quota, cb);
        }));
        body.addView(makeItem(ctx, theme, "ic_plus", NativeTheme.t("新建会话"), null, () -> {
            dismiss(dismissRef);
            if (cb != null) cb.onNewSession();
        }));
        body.addView(makeItem(ctx, theme, "ic_compact", NativeTheme.t("压缩上下文"), "/compact", () -> {
            dismiss(dismissRef);
            if (cb != null) {
                String idem = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                cb.onSendMessage("/compact", List.of(), idem, "auto");
            }
        }));
        addCmdItem(body, ctx, theme, "ic_tool_list", "先出计划", "/plan", onInsertCommand, dismissRef);
        if (NativeTheme.isCodex()) {
            addCmdItem(body, ctx, theme, "ic_git_branch", "查看改动对比", "/diff", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_shield_check", "代码审查", "/review", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_resend", "回退上一轮", "/undo", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_gauge", "查看会话状态", "/status", onInsertCommand, dismissRef);
        } else {
            addCmdItem(body, ctx, theme, "ic_tool_ask", "访谈对齐方案", "/grill-me", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_tool_agent", "多代理协作", "/teamwork", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_bolt", "深度编排", "/boost", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_goal", "自主完成目标", "/goal", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_tool_clock", "定时提醒", "/schedule", onInsertCommand, dismissRef);
            addCmdItem(body, ctx, theme, "ic_learn", "沉淀技能规则", "/learn", onInsertCommand, dismissRef);
        }
        body.addView(makeItem(ctx, theme, "ic_usage", NativeTheme.t("用量统计"), null, () -> {
            dismiss(dismissRef);
            if (cb != null) cb.onOpenUsagePage();
        }));
        body.addView(makeItem(ctx, theme, "ic_plug", NativeTheme.t("扩展与工具"), null, () -> {
            dismiss(dismissRef);
            if (cb != null) cb.onOpenExtensionsTools();
        }));
    }

    private static void addCmdItem(
        LinearLayout body,
        Context ctx,
        NativeTheme theme,
        String icon,
        String labelKey,
        String cmd,
        Consumer<String> onInsertCommand,
        Runnable[] dismissRef
    ) {
        body.addView(makeItem(ctx, theme, icon, NativeTheme.t(labelKey), cmd, () -> {
            dismiss(dismissRef);
            if (onInsertCommand != null) onInsertCommand.accept(cmd);
        }));
    }

    private static View makeTile(
        Context ctx,
        NativeTheme theme,
        String iconName,
        String label,
        Runnable onClick
    ) {
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        col.setClickable(true);
        col.setFocusable(true);
        col.setStateListAnimator(null);
        col.setPadding(theme.dp(2), theme.dp(6), theme.dp(2), theme.dp(4));
        col.setOnClickListener(v -> onClick.run());

        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = theme.dp(11);
        iv.setPadding(pad, pad, pad, pad);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(theme.tokens.bg3);
        boxBg.setCornerRadius(theme.dpF(14f));
        iv.setBackground(boxBg);
        ThemeIcons.applyTo(iv, iconName, theme.fg);
        col.addView(iv, new LinearLayout.LayoutParams(theme.dp(44), theme.dp(44)));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        tv.setTextColor(theme.fgSub);
        tv.setTypeface(theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, theme.dp(6), 0, 0);
        col.addView(tv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return col;
    }

    private static View makeItem(
        Context ctx,
        NativeTheme theme,
        String iconName,
        String label,
        String cmd,
        Runnable onClick
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClickable(true);
        row.setFocusable(true);
        row.setStateListAnimator(null);
        row.setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10));
        row.setBackground(ComposerPopups.pressableRowBg(theme, theme.tokens.bg3, false, 10f));
        row.setOnClickListener(v -> onClick.run());

        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(iv, iconName, theme.tokens.fg3Decor);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(18), theme.dp(18));
        ilp.rightMargin = theme.dp(12);
        row.addView(iv, ilp);

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14.5f));
        tv.setTextColor(theme.fg);
        tv.setTypeface(theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (cmd != null && !cmd.isEmpty()) {
            TextView cv = new TextView(ctx);
            cv.setText(cmd);
            cv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
            cv.setTextColor(theme.tokens.fg3Decor);
            cv.setTypeface(theme.monoTypeface);
            cv.setIncludeFontPadding(false);
            cv.setSingleLine(true);
            cv.setPadding(theme.dp(8), 0, 0, 0);
            row.addView(cv);
        }
        return row;
    }

    private static LinearLayout.LayoutParams equalColLp() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private static void dismiss(Runnable[] ref) {
        if (ref[0] != null) ref[0].run();
    }
}
