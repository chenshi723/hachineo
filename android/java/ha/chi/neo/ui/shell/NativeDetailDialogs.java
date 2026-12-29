package ha.chi.neo.ui.shell;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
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
import android.widget.ProgressBar;
import android.widget.TextView;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 原生只读详情与引导弹窗集合（统一采用 4 皮肤 GoldenDialog 卡片样式与 R3 零动画）。
 */
final class NativeDetailDialogs {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private NativeDetailDialogs() {}

    static void showContextUsagePopover(
        View anchor,
        NativeTheme theme,
        ContextUsageState usage,
        ComposerModels.QuotaBrief quota,
        Runnable onRefreshQuota,
        Runnable onOpenUsage
    ) {
        if (anchor == null || anchor.getWindowToken() == null) {
            if (anchor != null) showContextUsageDialog(anchor.getContext(), theme, usage, quota);
            return;
        }
        QuotaPopoverHelper.show(anchor, theme, usage, quota, onRefreshQuota, onOpenUsage);
    }

    static void updateOpenQuotaPopover(
        NativeTheme theme,
        ContextUsageState usage,
        ComposerModels.QuotaBrief quota
    ) {
        QuotaPopoverHelper.updateIfShowing(theme, usage, quota);
    }

    static void dismissQuotaPopover() {
        QuotaPopoverHelper.dismiss();
    }

    static void showContextUsageDialog(
        Context ctx,
        NativeTheme theme,
        ContextUsageState usage,
        ComposerModels.QuotaBrief quota
    ) {
        NativeTheme t = resolveTheme(ctx, theme);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, UiCopy.navUsage(), 460);
        gd.body().addView(buildMonoText(ctx, t, formatContextUsageDialogBody(usage, quota)), new LinearLayout.LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.close(), "ghost", gd::dismiss);
        gd.show();
    }

    static String formatContextUsageDialogBody(ContextUsageState usage, ComposerModels.QuotaBrief quota) {
        ContextUsageState u = usage == null ? ContextUsageState.EMPTY : usage;
        StringBuilder sb = new StringBuilder();
        if (!u.hasDisplayData()) {
            sb.append(NativeTheme.t("当前暂无上下文用量数据。"));
        } else {
            sb.append(NativeTheme.t("压缩状态")).append("：")
                .append(u.compacting() ? NativeTheme.t("正在压缩") : NativeTheme.t("正常")).append('\n');
            sb.append(NativeTheme.t("当前上下文")).append("：");
            if (u.contextTokens() >= 0) {
                if (u.estimated()) {
                    sb.append(NativeTheme.f("约 {0}", formatTokens(u.contextTokens())))
                        .append(" (").append(u.contextTokens()).append(" tokens · ")
                        .append(NativeTheme.t("估算")).append(')');
                } else {
                    sb.append(formatTokens(u.contextTokens()))
                        .append(" (").append(u.contextTokens()).append(" tokens)");
                }
            } else if (u.unknownAfterCompact()) {
                sb.append("— · ").append(NativeTheme.t("用量待更新"));
            } else {
                sb.append("—");
            }
            sb.append('\n');
            sb.append(NativeTheme.t("窗口上限")).append("：")
                .append(formatContextWindowRow(u)).append('\n');
            sb.append(NativeTheme.t("自动压缩线")).append("：")
                .append(u.effectiveCompactLine() > 0
                    ? formatTokens(u.effectiveCompactLine()) + " (" + u.effectiveCompactLine() + ")"
                    : "—").append('\n');
            if (u.percent() >= 0) {
                sb.append(NativeTheme.t("上下文用量")).append("：").append(u.percent()).append('%');
                if (u.estimated()) sb.append(" (").append(NativeTheme.t("估算")).append(')');
            } else if (u.unknownAfterCompact()) {
                sb.append(NativeTheme.t("上下文用量")).append("：").append(NativeTheme.t("用量待更新"));
            }
        }
        if (quota != null && quota.hasData()) {
            sb.append("\n\n").append(NativeTheme.t("额度与用量")).append("：\n");
            if (!quota.accountLabel().isEmpty()) {
                sb.append(UiCopy.localizeQuotaAccountLabel(quota.accountLabel())).append('\n');
            }
            if (!quota.buckets().isEmpty()) {
                for (ComposerModels.QuotaBucket b : quota.buckets()) {
                    sb.append(UiCopy.localizeQuotaBucketLabel(b.label())).append(' ').append(Math.round(Math.max(0.0, b.usedPct()))).append('%');
                    if (!b.resetAt().isEmpty()) {
                        sb.append(" · ").append(NativeTheme.f("{0} 重置", b.resetAt()));
                    }
                    sb.append('\n');
                }
            } else {
                sb.append(UiCopy.localizeQuotaSummary(
                    quota.detail().isEmpty() ? quota.shortLabel() : quota.detail())).append('\n');
            }
            if (quota.credits() >= 0) {
                sb.append(NativeTheme.f("AI Credits 剩余：{0}", quota.credits()));
            }
        }
        return sb.toString().trim();
    }

    static void showSessionInfoDialog(Context ctx, NativeTheme theme, ChatState state) {
        ChatState s = state;
        StringBuilder sb = new StringBuilder();
        if (s == null || (s.sessionId().isEmpty() && s.title().isEmpty())) {
            sb.append(NativeTheme.t("无会话"));
        } else {
            String status = s.liveStreaming()
                ? NativeTheme.t("生成中…")
                : (s.sseConnected() ? NativeTheme.t("就绪") : NativeTheme.t("连接中…"));
            sb.append(NativeTheme.t("会话 ID")).append("：")
                .append(s.sessionId().isEmpty() ? NativeTheme.t("无会话") : s.sessionId()).append('\n');
            sb.append(NativeTheme.t("工作目录")).append("：")
                .append(s.cwd().isEmpty() ? "-" : s.cwd()).append('\n');
            sb.append(NativeTheme.t("消息块数")).append("：").append(s.blocks().size()).append('\n');
            sb.append(NativeTheme.t("结构代次")).append("：epoch ").append(s.schemaEpoch()).append('\n');
            sb.append(NativeTheme.t("连接状态")).append("：").append(status);
        }
        NativeTheme t = resolveTheme(ctx, theme);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, NativeTheme.t("会话详情"), 460);
        gd.body().addView(buildMonoText(ctx, t, sb.toString()), new LinearLayout.LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.close(), "ghost", gd::dismiss);
        gd.show();
    }

    static Dialog showAgentLoadingDialog(Context ctx, NativeTheme theme, String agentName) {
        NativeTheme t = resolveTheme(ctx, theme);
        String title = NativeTheme.t("子代理") + " · " + (agentName == null || agentName.isEmpty() ? "agent" : agentName);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, title, 380);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, t.dp(4), 0, t.dp(4));
        ProgressBar spin = new ProgressBar(ctx);
        spin.setIndeterminate(true);
        spin.setIndeterminateTintList(ColorStateList.valueOf(t.accent));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(t.dp(20), t.dp(20));
        slp.setMarginEnd(t.dp(12));
        row.addView(spin, slp);
        TextView tv = buildUiText(ctx, t, UiCopy.loading(), 14f, t.fgSub);
        row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
        gd.body().addView(row, new LinearLayout.LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.cancel(), "ghost", () -> gd.dialog().cancel());
        gd.show();
        return gd.dialog();
    }

    static Dialog showAgentStepsDialog(
        Context ctx,
        NativeTheme theme,
        String agentName,
        List<DrawerModels.AgentStepItem> steps,
        boolean more,
        String error,
        BiConsumer<String, String> onCopy
    ) {
        StringBuilder sb = new StringBuilder();
        if (error != null && !error.isEmpty()) {
            sb.append(UiCopy.loadFailed(error));
        } else if (steps == null || steps.isEmpty()) {
            sb.append(NativeTheme.t("该子代理暂无详细工具执行记录（或尚未落盘）。"));
        } else {
            if (more) sb.append(NativeTheme.f("（仅展示最近 {0} 条过程记录）", steps.size())).append("\n\n");
            for (int i = 0; i < steps.size(); i++) {
                DrawerModels.AgentStepItem s = steps.get(i);
                if ("tool_use".equals(s.role())) {
                    sb.append(NativeTheme.t("▸ [调用] ")).append(s.name());
                    if (!s.summary().isEmpty()) sb.append(" — ").append(s.summary());
                    sb.append('\n');
                    if (!s.text().isEmpty()) sb.append(trimClip(s.text(), 600)).append("\n\n");
                } else if ("tool_result".equals(s.role())) {
                    sb.append(s.ok() ? NativeTheme.t("  ✓ [结果] ") : NativeTheme.t("  ✗ [失败] "));
                    sb.append(trimClip(s.text(), 800)).append("\n\n");
                } else {
                    sb.append(NativeTheme.t("◆ [汇报]")).append('\n').append(trimClip(s.text(), 1200)).append("\n\n");
                }
            }
        }
        String text = sb.toString().trim();
        NativeTheme t = resolveTheme(ctx, theme);
        String title = NativeTheme.t("子代理") + " · " + (agentName == null || agentName.isEmpty() ? "agent" : agentName);
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(ctx, t, title, 560);
        gd.body().addView(buildMonoText(ctx, t, text), new LinearLayout.LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.close(), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("复制全部"), "primary", () -> {
            gd.dismiss();
            if (onCopy != null) onCopy.accept(text, NativeTheme.t("子代理"));
        });
        gd.show();
        return gd.dialog();
    }

    static void showLoginGuideDialog(
        Context ctx,
        NativeTheme theme,
        String title,
        String message,
        String copyUrl,
        Runnable onCopyUrl,
        Runnable onOpenTerminal
    ) {
        NativeTheme t = resolveTheme(ctx, theme);
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, title, 480);
        gd.body().addView(buildUiText(ctx, t, message == null ? "" : message, 14f, t.fg), new LinearLayout.LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.close(), "ghost", gd::dismiss);
        if (copyUrl != null && !copyUrl.isEmpty()) {
            gd.addFooterButton(UiCopy.copy(), "subtle", () -> {
                gd.dismiss();
                if (onCopyUrl != null) onCopyUrl.run();
            });
        }
        gd.addFooterButton(NativeTheme.t("终端"), "primary", () -> {
            gd.dismiss();
            if (onOpenTerminal != null) onOpenTerminal.run();
        });
        gd.show();
    }

    static void showDirFallbackDialog(
        Context ctx,
        NativeTheme theme,
        WorkspaceFiles.Directory dir,
        Consumer<WorkspaceFiles.Entry> onPick
    ) {
        NativeTheme t = resolveTheme(ctx, theme);
        String name = WorkspaceFiles.name(dir.path());
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(ctx, t, name.isEmpty() ? dir.path() : name, 460);
        TextView sub = new TextView(ctx);
        sub.setText(dir.path());
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
        sub.setTextColor(t.fgMuted);
        sub.setTypeface(t.monoTypeface);
        sub.setIncludeFontPadding(false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MP, WC);
        slp.bottomMargin = t.dp(10);
        gd.body().addView(sub, slp);
        PageShellKit.CardList card = new PageShellKit.CardList(ctx, t);
        card.setContentPaddingDp(6, 4);
        for (WorkspaceFiles.Entry e : dir.entries()) {
            card.addRow(makeDirEntryRow(ctx, t, e, () -> {
                ThemeDialogHelper.dismissImmediately(gd.dialog());
                if (onPick != null) onPick.accept(e);
            }));
        }
        gd.body().addView(card, new LinearLayout.LayoutParams(MP, WC));
        gd.addFooterButton(UiCopy.close(), "ghost", gd::dismiss);
        gd.show();
    }

    private static View makeDirEntryRow(Context ctx, NativeTheme t, WorkspaceFiles.Entry e, Runnable onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(t.dp(42));
        row.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
        row.setClickable(true);
        row.setFocusable(true);
        row.setStateListAnimator(null);
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(t.tokens.bg3);
        pressed.setCornerRadius(t.dpF(8f));
        GradientDrawable idle = new GradientDrawable();
        idle.setColor(Color.TRANSPARENT);
        idle.setCornerRadius(t.dpF(8f));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_pressed }, pressed);
        bg.addState(new int[] { android.R.attr.state_focused }, pressed);
        bg.addState(new int[0], idle);
        row.setBackground(bg);
        row.setOnClickListener(v -> onClick.run());
        ImageView icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(icon, e.directory() ? "ic_folder" : "ic_file", e.directory() ? t.accent : t.fgSub);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(t.dp(17), t.dp(17));
        ilp.setMarginEnd(t.dp(10));
        row.addView(icon, ilp);
        TextView tv = buildUiText(ctx, t, e.directory() ? (e.name() + "/") : e.name(), 14f, t.fg);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
        if (e.directory()) {
            ImageView chev = new ImageView(ctx);
            chev.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(chev, "ic_chev_right", t.fgMuted);
            row.addView(chev, new LinearLayout.LayoutParams(t.dp(15), t.dp(15)));
        }
        return row;
    }

    private static NativeTheme resolveTheme(Context ctx, NativeTheme theme) {
        return theme != null ? theme : NativeTheme.resolve(ctx, null);
    }

    private static TextView buildUiText(Context ctx, NativeTheme t, String content, float sp, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(content);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(t.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setLineSpacing(t.dpF(3f), 1f);
        return tv;
    }

    private static TextView buildMonoText(Context ctx, NativeTheme t, String content) {
        TextView tv = new TextView(ctx);
        tv.setText(content);
        tv.setTextColor(t.fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        tv.setTypeface(t.monoTypeface);
        tv.setIncludeFontPadding(false);
        tv.setLineSpacing(t.dpF(3f), 1f);
        return tv;
    }

    static String formatContextWindowRow(ContextUsageState u) {
        return QuotaPopoverHelper.formatContextWindowRow(u);
    }

    private static String formatTokens(int tokens) {
        return QuotaPopoverHelper.formatTokens(tokens);
    }

    private static String trimClip(String s, int cap) {
        if (s == null) return "";
        return s.length() > cap ? s.substring(0, cap) + "…" : s;
    }
}
