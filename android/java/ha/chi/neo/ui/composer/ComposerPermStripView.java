package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.PermDisplayLabels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 权限快捷条（permBar）与中断恢复卡（intrCard）视图控制器，并向同包状态条提供统一样式辅助。
 */
public final class ComposerPermStripView {
    private final Context ctx;
    private final ComposerCallbacks callbacks;
    private NativeTheme theme;

    private final LinearLayout permBar;
    private final LinearLayout intrCard;

    private List<LiveStatusModels.PendingPermInfo> lastPerms = List.of();
    private LiveStatusModels.InterruptedRun lastIntr;
    private final Set<String> triggeredContinueIds = Collections.newSetFromMap(
        new LinkedHashMap<String, Boolean>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > 64;
            }
        });

    ComposerPermStripView(Context ctx, NativeTheme theme, ComposerCallbacks callbacks) {
        this.ctx = ctx;
        this.theme = theme;
        this.callbacks = callbacks;
        this.permBar = makeStripContainer(ctx, theme);
        this.intrCard = makeStripContainer(ctx, theme);
    }

    LinearLayout permBar() { return permBar; }
    LinearLayout intrCard() { return intrCard; }

    void setTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == theme) return;
        this.theme = nextTheme; rebuildPermBar(); rebuildIntrCard();
    }

    void updatePerms(List<LiveStatusModels.PendingPermInfo> perms) {
        List<LiveStatusModels.PendingPermInfo> np = perms == null ? List.of() : perms;
        if (!Objects.equals(np, lastPerms)) { lastPerms = np; rebuildPermBar(); }
    }

    void updateInterrupted(LiveStatusModels.InterruptedRun intr) {
        if (!Objects.equals(intr, lastIntr)) { lastIntr = intr; rebuildIntrCard(); }
    }

    private void rebuildPermBar() {
        permBar.removeAllViews();
        if (lastPerms.isEmpty()) {
            permBar.setVisibility(View.GONE);
            return;
        }
        permBar.setVisibility(View.VISIBLE);
        styleCard(permBar, theme, theme.tokens.warnColor, 7);

        LiveStatusModels.PendingPermInfo first = lastPerms.get(0);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        if (lastPerms.size() > 1) {
            TextView nView = makeLabel(ctx, theme,
                NativeTheme.f("第 {0}/{1} 个", 1, lastPerms.size()),
                11f, theme.tokens.warnColor, false);
            nView.setSingleLine(true);
            nView.setFontFeatureSettings("tnum");
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.rightMargin = theme.dp(8);
            row.addView(nView, nlp);
        }

        ImageView warnIv = makeIconView(ctx, theme, "ic_warn", theme.tokens.warnColor, 14);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(theme.dp(14), theme.dp(14));
        wlp.rightMargin = theme.dp(6);
        row.addView(warnIv, wlp);

        TextView msg = makeLabel(ctx, theme, "", 12.5f, theme.fg, false);
        msg.setText(buildPermSummary(first));
        if (first.hasGuard()) {
            msg.setMaxLines(2);
        } else {
            msg.setSingleLine(true);
        }
        msg.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(msg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (first.isQuickAllowable()) {
            View allowBtn = makePermActionBtn(ctx, theme, UiCopy.allow(), true);
            allowBtn.setOnClickListener(v -> {
                if (callbacks != null) callbacks.onQuickAllowPerm(first.id());
            });
            row.addView(allowBtn, marginLeftLp(theme, 8));
        }

        View viewBtn = makePermActionBtn(ctx, theme, NativeTheme.t("查看"), false);
        viewBtn.setOnClickListener(v -> {
            if (callbacks != null) callbacks.onJumpToPerm(first.id());
        });
        row.addView(viewBtn, marginLeftLp(theme, 6));

        permBar.addView(row);

        if (lastPerms.size() > 1) {
            LinearLayout sub = new LinearLayout(ctx);
            sub.setOrientation(LinearLayout.HORIZONTAL);
            sub.setGravity(Gravity.CENTER_VERTICAL);
            sub.setPadding(0, theme.dp(6), 0, 0);

            TextView hint = makeLabel(ctx, theme,
                NativeTheme.f("还有 {0} 项", lastPerms.size() - 1),
                11.5f, theme.tokens.fg3Decor, false);
            sub.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (LiveStatusModels.allSimpleBatchAllowable(lastPerms)) {
                List<String> snapIds = new ArrayList<>(lastPerms.size());
                for (LiveStatusModels.PendingPermInfo p : lastPerms) snapIds.add(p.id());
                View allBtn = makePermActionBtn(ctx, theme, NativeTheme.t("全部允许"), false);
                allBtn.setOnClickListener(v -> {
                    if (callbacks != null) callbacks.onBatchAllowPerms(snapIds);
                });
                sub.addView(allBtn, marginLeftLp(theme, 8));
            }
            permBar.addView(sub);
        }
    }

    private CharSequence buildPermSummary(LiveStatusModels.PendingPermInfo first) {
        if (first.isPlan()) return NativeTheme.t("计划待批准");
        if (first.isAsk()) return NativeTheme.isCodex() ? NativeTheme.t("Codex 想问你") : NativeTheme.t("Antigravity 想问你");
        String waitTxt = NativeTheme.isCodex() ? NativeTheme.t("Codex 在等你确认") : NativeTheme.t("Antigravity 在等你确认");
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (first.hasGuard() && first.isQuickAllowable()) {
            String head = NativeTheme.t("敏感操作");
            sb.append(head);
            sb.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), 0, head.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            String what = first.guardWhat().isEmpty() ? displayToolName(first.tool()) : first.guardWhat();
            if (!what.isEmpty()) sb.append(' ').append(what);
            return sb;
        }
        String toolLabel = displayToolName(first.tool());
        String sum = compactPermSummary(first);
        sb.append(waitTxt);
        if (!toolLabel.isEmpty() || !sum.isEmpty()) sb.append(" · ");
        if (!toolLabel.isEmpty()) {
            int toolStart = sb.length();
            sb.append(toolLabel);
            sb.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), toolStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (!sum.isEmpty()) {
            int sumStart = sb.length();
            if (!toolLabel.isEmpty()) sb.append(' ');
            sb.append(sum);
            sb.setSpan(new TypefaceSpan("monospace"), sumStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(theme.fgSub), sumStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    public static String formatPermStripText(LiveStatusModels.PendingPermInfo first) {
        if (first == null) return "";
        if (first.isPlan()) return NativeTheme.t("计划待批准");
        if (first.isAsk()) return NativeTheme.isCodex() ? NativeTheme.t("Codex 想问你") : NativeTheme.t("Antigravity 想问你");
        String waitTxt = NativeTheme.isCodex() ? NativeTheme.t("Codex 在等你确认") : NativeTheme.t("Antigravity 在等你确认");
        if (first.hasGuard() && first.isQuickAllowable()) {
            String head = NativeTheme.t("敏感操作");
            String what = first.guardWhat().isEmpty() ? displayToolName(first.tool()) : first.guardWhat();
            return what.isEmpty() ? head : (head + " " + what);
        }
        String toolLabel = displayToolName(first.tool());
        String sum = compactPermSummary(first);
        String tail = (!toolLabel.isEmpty() && !sum.isEmpty()) ? (toolLabel + " " + sum) : (!toolLabel.isEmpty() ? toolLabel : sum);
        return tail.isEmpty() ? waitTxt : (waitTxt + " · " + tail);
    }

    public static String displayToolName(String toolName) {
        String s = toolName == null ? "" : toolName.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("run ")) s = s.substring(4).trim();
        int paren = s.lastIndexOf('(');
        String bt = (paren > 0 && s.endsWith(")")) ? s.substring(0, paren).trim() : s;
        if ("UserConfig".equalsIgnoreCase(bt)) return NativeTheme.t("用户级配置");
        if ("ProjectConfig".equalsIgnoreCase(bt)) return NativeTheme.t("项目配置");
        if ("item/tool/requestUserInput".equalsIgnoreCase(bt) || "requestUserInput".equalsIgnoreCase(bt)) {
            return NativeTheme.t("提问确认");
        }
        if ("mcpServer/elicitation/request".equalsIgnoreCase(bt)) return NativeTheme.t("补充信息");
        if ("item/permissions/requestApproval".equalsIgnoreCase(bt)) return NativeTheme.t("权限申请");
        if ("ExitPlanMode".equalsIgnoreCase(bt) || "exit_plan_mode".equalsIgnoreCase(bt)) return NativeTheme.t("计划审批");
        String lower = bt.toLowerCase(Locale.ROOT);
        if ("applypatch".equals(lower) || "apply_patch".equals(lower)
            || "filechange".equals(lower) || "file_change".equals(lower)
            || "item/filechange/requestapproval".equals(lower)) return NativeTheme.t("文件修改");
        if (lower.startsWith("mcp:")) {
            String rest = bt.substring(4).trim();
            if (rest.isEmpty()) return NativeTheme.t("MCP 工具");
            int slash = rest.indexOf('/');
            if (slash > 0 && "device".equalsIgnoreCase(rest.substring(0, slash).trim())) {
                String devKey = PermDisplayLabels.deviceToolLabelKey(rest.substring(slash + 1));
                if (!devKey.isEmpty()) return NativeTheme.t(devKey);
            }
            return "MCP · " + rest;
        }
        return toolName == null ? "" : toolName;
    }

    private static String compactPermSummary(LiveStatusModels.PendingPermInfo first) {
        String raw = first.summary() == null ? "" : first.summary().trim();
        if (raw.startsWith("{") || raw.startsWith("[")) raw = "";
        if (raw.isEmpty() && first.reason() != null) raw = first.reason().trim();
        if (raw.isEmpty() && first.guardWhat() != null) raw = first.guardWhat().trim();
        if (raw.isEmpty() && first.blockedPath() != null) raw = first.blockedPath().trim();
        String s = raw.replaceAll("\\s+", " ").trim();
        return s.length() > 80 ? s.substring(0, 80) : s;
    }

    public static boolean shouldContinueInterrupted(LiveStatusModels.InterruptedRun run) {
        return run != null && run.canContinue();
    }

    public static String interruptedActionLabel(LiveStatusModels.InterruptedRun run) {
        return shouldContinueInterrupted(run) ? UiCopy.cont() : NativeTheme.t("重发");
    }

    static boolean tryClaimContinueClick(Set<String> claimedIds, String runId) {
        return claimedIds != null && runId != null && !runId.isEmpty() && claimedIds.add(runId);
    }

    static boolean releaseContinueClick(Set<String> claimedIds, String runId) {
        return claimedIds != null && runId != null && !runId.isEmpty() && claimedIds.remove(runId);
    }

    void releaseInterruptedClick(String runId) {
        if (releaseContinueClick(triggeredContinueIds, runId) && lastIntr != null && runId.equals(lastIntr.id())) {
            rebuildIntrCard();
        }
    }

    void clearInterruptedClicks() { triggeredContinueIds.clear(); }

    private void rebuildIntrCard() {
        intrCard.removeAllViews();
        if (lastIntr == null) {
            intrCard.setVisibility(View.GONE);
            return;
        }
        intrCard.setVisibility(View.VISIBLE);
        styleCard(intrCard, theme, theme.tokens.warnColor, 7);

        String why = lastIntr.card() ? NativeTheme.t("上次确认超时，本轮未启动")
            : lastIntr.unstarted() ? NativeTheme.t("上次消息尚未开始执行就被中断")
            : "update".equals(lastIntr.cause()) ? NativeTheme.t("上次对话因应用更新被中断")
            : "stop".equals(lastIntr.cause()) ? NativeTheme.t("上次对话因网关重启被中断")
            : NativeTheme.t("上次对话在后台被系统中断");

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView warnIv = makeIconView(ctx, theme, "ic_warn", theme.tokens.warnColor, 15);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(theme.dp(15), theme.dp(15));
        wlp.rightMargin = theme.dp(6);
        head.addView(warnIv, wlp);
        head.addView(makeLabel(ctx, theme, why, 12.5f, theme.tokens.warnColor, true),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        intrCard.addView(head);

        if (!lastIntr.text().isEmpty()) {
            String clip = lastIntr.text().length() > 140 ? lastIntr.text().substring(0, 140) + "…" : lastIntr.text();
            TextView quote = makeLabel(ctx, theme, clip, 12f, theme.fgSub, false);
            quote.setPadding(0, theme.dp(4), 0, 0);
            intrCard.addView(quote);
        }

        LinearLayout acts = new LinearLayout(ctx);
        acts.setOrientation(LinearLayout.HORIZONTAL);
        acts.setGravity(Gravity.CENTER_VERTICAL);
        acts.setPadding(0, theme.dp(8), 0, 0);

        LiveStatusModels.InterruptedRun snap = lastIntr;
        boolean cont = shouldContinueInterrupted(snap);
        View goBtn = makePermActionBtn(ctx, theme, interruptedActionLabel(snap), true);
        if (triggeredContinueIds.contains(snap.id())) {
            goBtn.setEnabled(false);
            goBtn.setAlpha(0.6f);
        }
        goBtn.setOnClickListener(v -> {
            if (callbacks == null) return;
            if (!v.isEnabled() || !tryClaimContinueClick(triggeredContinueIds, snap.id())) return;
            v.setEnabled(false);
            v.setAlpha(0.6f);
            if (cont) callbacks.onInterruptedContinue(snap);
            else callbacks.onInterruptedResend(snap);
        });
        acts.addView(goBtn);

        View ignBtn = makePermActionBtn(ctx, theme, NativeTheme.t("忽略"), false);
        ignBtn.setOnClickListener(v -> {
            if (callbacks != null) callbacks.onInterruptedDismiss(snap.id());
        });
        acts.addView(ignBtn, marginLeftLp(theme, 8));
        intrCard.addView(acts);
    }

    static LinearLayout makeStripContainer(Context ctx, NativeTheme theme) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = theme.dp(6);
        box.setLayoutParams(lp);
        return box;
    }

    static void styleCard(LinearLayout box, NativeTheme theme, int borderColor) { styleCard(box, theme, borderColor, 6); }

    static void styleCard(LinearLayout box, NativeTheme theme, int borderColor, int padVDp) {
        SkinRules rules = theme.tokens.rules;
        if (rules.useSingleLayerPermStrip()) {
            GradientDrawable card = new GradientDrawable();
            card.setColor(theme.tokens.bg2);
            card.setCornerRadius(theme.dpF(10f));
            card.setStroke(theme.borderPx(1f), borderColor);
            box.setBackground(card);
            box.setPadding(theme.dp(10), theme.dp(padVDp), theme.dp(10), theme.dp(padVDp));
            return;
        }
        float radius = theme.dpF(rules.toolCardCornerDp());
        GradientDrawable card = new GradientDrawable();
        card.setColor(theme.tokens.bg2);
        card.setCornerRadius(radius);
        card.setStroke(theme.borderPx(1f), borderColor);
        box.setBackground(card);
        box.setPadding(theme.dp(10), theme.dp(padVDp), theme.dp(10), theme.dp(padVDp));
    }

    static TextView makeLabel(Context ctx, NativeTheme theme, String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        tv.setTextColor(color);
        tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    static ImageView makeIconView(Context ctx, NativeTheme theme, String iconName, int tint, int sizeDp) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(iv, iconName, tint);
        iv.setLayoutParams(new LinearLayout.LayoutParams(theme.dp(sizeDp), theme.dp(sizeDp)));
        return iv;
    }

    private static View makePermActionBtn(Context ctx, NativeTheme theme, String text, boolean primary) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        tv.setTextColor(primary ? theme.tokens.onAccent : theme.fg);
        tv.setTypeface(theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        tv.setGravity(Gravity.CENTER);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setStateListAnimator(null);
        tv.setPadding(theme.dp(11), theme.dp(5), theme.dp(11), theme.dp(5));

        GradientDrawable d = new GradientDrawable();
        d.setColor(primary ? theme.tokens.accentBtn : theme.tokens.bg3);
        d.setCornerRadius(theme.dpF(8f));
        d.setStroke(theme.borderPx(1f), primary ? theme.tokens.accentBtn : theme.tokens.border);
        tv.setBackground(d);
        return tv;
    }

    static ImageView makeBorderlessIconBtn(Context ctx, NativeTheme theme, String iconName, int tint, String desc) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        int pad = theme.dp(4);
        iv.setPadding(pad, pad, pad, pad);
        ThemeIcons.applyTo(iv, iconName, tint);
        iv.setLayoutParams(new LinearLayout.LayoutParams(theme.dp(22), theme.dp(22)));
        return iv;
    }

    static ImageView makeIconBtn(Context ctx, NativeTheme theme, String iconName, int tint, String desc) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        int pad = theme.dp(6);
        iv.setPadding(pad, pad, pad, pad);
        ThemeIcons.applyTo(iv, iconName, tint);
        GradientDrawable d = new GradientDrawable();
        d.setColor(theme.tokens.bg3);
        d.setCornerRadius(theme.dpF(999f));
        iv.setBackground(d);
        iv.setLayoutParams(new LinearLayout.LayoutParams(theme.dp(26), theme.dp(26)));
        return iv;
    }

    static LinearLayout.LayoutParams marginLeftLp(NativeTheme theme, int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = theme.dp(dpVal);
        return lp;
    }
}
