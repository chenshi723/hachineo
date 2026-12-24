package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockActionSink;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.PermAskFormView;
import ha.chi.neo.ui.widgets.PermCardActionsHelper;
import ha.chi.neo.ui.widgets.PermCardStateHelper;
import ha.chi.neo.ui.widgets.PermCodexBridgeHelper;
import ha.chi.neo.ui.widgets.PermElicitationFormView;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** P2 交互式权限确认卡独立绑定器（对齐 Web .perm / .perm.guard / .perm.done）。 */
public final class PermCardBinder implements BlockBinder<PermCardBlock, LinearLayout> {
    private static final class CardState {
        final ImageView warnIcon;
        final TextView title, toolLabel, argLabel, guardTitle, guardText, detail;
        final LinearLayout head, guardBox, actionsBox;
        final PermAskFormView askForm;
        final PermElicitationFormView codexForm;
        final GradientDrawable cardBg = new GradientDrawable();
        final GradientDrawable guardBg = new GradientDrawable();
        NativeTheme theme;
        boolean initialized, lastResolved, lastGuard, denyOpen, lastIsAsk, lastIsPlan;
        String lastIcon = "", lastRenderKey = "", lastPreviewKey = "", blockId = "", permId = "", runId = "", denyDraft = "";
        int lastIconAccent;
        BlockActionSink sink;
        LiveStatusModels.PendingPermInfo lastLive;
        List<LiveStatusModels.PermQuestion> lastAskQuestions = List.of();

        CardState(
            LinearLayout head, ImageView warnIcon, TextView title, TextView toolLabel, TextView argLabel,
            LinearLayout guardBox, TextView guardTitle, TextView guardText,
            TextView detail, PermAskFormView askForm, PermElicitationFormView codexForm, LinearLayout actionsBox
        ) {
            this.head = head; this.warnIcon = warnIcon; this.title = title; this.toolLabel = toolLabel; this.argLabel = argLabel;
            this.guardBox = guardBox; this.guardTitle = guardTitle; this.guardText = guardText;
            this.detail = detail; this.askForm = askForm; this.codexForm = codexForm; this.actionsBox = actionsBox;
        }
    }

    private NativeTheme theme;

    public PermCardBinder(NativeTheme theme) { this.theme = theme; }
    public void setTheme(NativeTheme theme) { this.theme = theme; }

    private TextView makeTv(Context ctx, float sp, Typeface tf, int maxLines, boolean singleLine) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        tv.setTypeface(tf);
        if (singleLine) { tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END); }
        else if (maxLines > 0) { tv.setMaxLines(maxLines); tv.setEllipsize(TextUtils.TruncateAt.END); }
        return tv;
    }

    private static LinearLayout.LayoutParams mpWc() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = mpWc();
        lp.setMargins(theme.dp(14), theme.dp(4), theme.dp(14), theme.dp(8));
        card.setLayoutParams(lp);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(theme.dp(10), theme.dp(7), theme.dp(10), theme.dp(7));
        card.addView(head, mpWc());

        ImageView warnIcon = new ImageView(ctx);
        warnIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(14), theme.dp(14));
        ilp.setMarginEnd(theme.dp(6));
        head.addView(warnIcon, ilp);

        TextView title = makeTv(ctx, 12.5f, theme.uiBoldTypeface, 1, false);
        head.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView toolLabel = makeTv(ctx, 12f, theme.monoTypeface, 1, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.setMarginStart(theme.dp(8));
        head.addView(toolLabel, tlp);

        TextView argLabel = makeTv(ctx, 12f, theme.uiTypeface, 1, true);
        argLabel.setVisibility(View.GONE);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        alp.setMarginStart(theme.dp(8));
        head.addView(argLabel, alp);

        LinearLayout guardBox = new LinearLayout(ctx);
        guardBox.setOrientation(LinearLayout.VERTICAL);
        guardBox.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        guardBox.setVisibility(View.GONE);
        TextView guardTitle = makeTv(ctx, 12.5f, theme.uiBoldTypeface, 0, false);
        guardBox.addView(guardTitle, mpWc());
        TextView guardText = makeTv(ctx, 12.5f, theme.uiTypeface, 0, false);
        LinearLayout.LayoutParams gtlp = mpWc();
        gtlp.topMargin = theme.dp(3);
        guardBox.addView(guardText, gtlp);
        LinearLayout.LayoutParams glp = mpWc();
        glp.setMargins(theme.dp(10), 0, theme.dp(10), theme.dp(6));
        card.addView(guardBox, glp);

        TextView detail = makeTv(ctx, 12f, theme.monoTypeface, 14, false);
        detail.setPadding(theme.dp(10), 0, theme.dp(10), theme.dp(6));
        card.addView(detail);

        PermAskFormView askForm = new PermAskFormView(ctx);
        askForm.setPadding(theme.dp(10), 0, theme.dp(10), theme.dp(4));
        card.addView(askForm, mpWc());

        PermElicitationFormView codexForm = new PermElicitationFormView(ctx, theme, null);
        codexForm.setVisibility(View.GONE);
        card.addView(codexForm, mpWc());

        LinearLayout actionsBox = new LinearLayout(ctx);
        actionsBox.setOrientation(LinearLayout.VERTICAL);
        actionsBox.setPadding(theme.dp(10), 0, theme.dp(10), theme.dp(10));
        actionsBox.setVisibility(View.GONE);
        card.addView(actionsBox, mpWc());

        CardState state = new CardState(
            head, warnIcon, title, toolLabel, argLabel, guardBox, guardTitle, guardText, detail, askForm, codexForm, actionsBox);
        card.setBackground(state.cardBg);
        guardBox.setBackground(state.guardBg);
        card.setTag(state);
        return card;
    }

    @Override
    public void bind(LinearLayout card, PermCardBlock block, BlockBindContext ctx) {
        if (!(card.getTag() instanceof CardState state)) throw new IllegalStateException("PermCardBinder missing CardState");
        LiveStatusModels.PendingPermInfo live = (!block.resolved() && ctx.callbacks() != null)
            ? ctx.callbacks().getPendingPerm(block.permId()) : null;

        if (!block.permId().equals(state.permId)) {
            state.denyOpen = false; state.denyDraft = "";
            state.lastRenderKey = ""; state.lastPreviewKey = ""; state.lastAskQuestions = List.of();
            state.askForm.clearForm(); state.codexForm.clearCard();
        }
        state.sink = ctx.actionSink(); state.blockId = block.blockId();
        state.permId = block.permId(); state.runId = live != null ? live.runId() : ""; state.lastLive = live;
        if (block.resolved()) PermCardStateHelper.clearSubmitting(state.runId, block.permId());
        boolean submitting = !block.resolved() && PermCardStateHelper.isSubmitting(state.runId, block.permId());
        if (live != null && live.isAsk() && !live.questions().isEmpty()) state.lastAskQuestions = live.questions();
        if (PermCodexBridgeHelper.shouldUseCodexForm(block)) {
            state.head.setVisibility(View.GONE); state.guardBox.setVisibility(View.GONE); state.detail.setVisibility(View.GONE);
            state.askForm.clearForm(); state.actionsBox.setVisibility(View.GONE);
            state.cardBg.setColor(0); state.cardBg.setStroke(0, 0); state.initialized = false;
            card.setAlpha(submitting ? 0.6f : 1f);
            state.lastRenderKey = PermCodexBridgeHelper.bindForm(
                state.codexForm, block, live, submitting, theme, state.lastRenderKey,
                fields -> dispatchPermAction(card, state.actionsBox, state.askForm, state, fields),
                sens -> { if (state.sink != null) state.sink.onBlockAction("codex_sensitive_window", state.blockId, sens ? "1" : "0"); }
            );
            return;
        }
        state.codexForm.clearCard();
        state.head.setVisibility(View.VISIBLE);
        ImageView warnIcon = state.warnIcon; TextView title = state.title, toolLabel = state.toolLabel, argLabel = state.argLabel;
        LinearLayout guardBox = state.guardBox, actionsBox = state.actionsBox;
        TextView guardTitle = state.guardTitle, guardText = state.guardText, detail = state.detail;
        PermAskFormView askForm = state.askForm;

        String baseTool = PermCardStateHelper.normalizeBaseTool(block.toolName());
        boolean isAsk = (live != null && live.isAsk()) || PermCardStateHelper.isAskTool(baseTool)
            || PermCodexBridgeHelper.detectPromptKind(baseTool, null) != PermCodexBridgeHelper.PromptKind.APPROVAL;
        boolean isPlan = (live != null && live.isPlan()) || PermCardStateHelper.isPlanTool(baseTool);
        boolean askChanged = state.lastIsAsk != isAsk;
        state.lastIsAsk = isAsk; state.lastIsPlan = isPlan;
        boolean hasGuard = !block.resolved() && live != null && live.hasGuard();
        boolean askCard = isAsk && !hasGuard;
        String dec = block.decision();
        boolean allowed = "allow".equals(dec) || "allow_always".equals(dec);
        int askIconCol = theme.tokens.rules.isCrispMono() ? theme.tokens.zyBlue : theme.accent;
        int accent = block.resolved() ? (allowed ? theme.okColor : theme.errColor)
            : (hasGuard ? theme.errColor : (isAsk ? askIconCol : theme.warnColor));

        boolean themeChanged = !state.initialized || state.theme != theme;
        if (themeChanged || state.lastResolved != block.resolved() || state.lastGuard != hasGuard || askChanged) {
            SkinRules rules = theme.tokens.rules;
            state.cardBg.setCornerRadius(theme.dpF(askCard ? SkinPageMetrics.cardCornerDp(rules) : 10f));
            int strokePx = theme.borderPx(askCard ? SkinPageMetrics.cardStrokeDp(rules) : 1f);
            if (block.resolved()) {
                state.cardBg.setColor(askCard && rules.isSoftTonal() ? theme.tokens.bg2 : 0);
                int rCol = askCard ? SkinPageMetrics.cardStrokeColor(theme.tokens) : theme.tokens.border;
                state.cardBg.setStroke(strokePx, strokePx > 0 ? rCol : 0);
            } else {
                state.cardBg.setColor(theme.tokens.bg2);
                int pb = hasGuard ? SkinVisuals.errLineColor(rules, theme.tokens, theme.dark)
                    : (askCard ? SkinPageMetrics.cardStrokeColor(theme.tokens) : theme.warnColor);
                state.cardBg.setStroke(strokePx, strokePx > 0 ? pb : 0);
            }
            int hp = theme.dp(askCard ? 14 : 10);
            state.head.setPadding(hp, theme.dp(askCard ? 11 : 7), hp, theme.dp(askCard ? 10 : 7));
            state.detail.setPadding(hp, 0, hp, theme.dp(6)); state.askForm.setPadding(hp, 0, hp, theme.dp(4));
            state.actionsBox.setPadding(hp, 0, hp, theme.dp(askCard ? 14 : 10));
            if (themeChanged) {
                int errBg = SkinVisuals.errBgColor(rules, theme.tokens, theme.dark);
                int errFg = SkinVisuals.errFgColor(rules, theme.tokens, theme.dark);
                state.guardBg.setColor(errBg); state.guardBg.setCornerRadius(theme.dpF(8f)); state.guardBg.setStroke(0, 0);
                guardTitle.setTextColor(errFg); guardTitle.setTypeface(theme.uiBoldTypeface);
                guardTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
                guardText.setTextColor(ThemeTokens.withAlpha(errFg, 217)); guardText.setTypeface(theme.uiTypeface);
                guardText.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
                toolLabel.setTextColor(theme.tokens.toolColor); toolLabel.setTypeface(theme.monoTypeface);
                toolLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
                argLabel.setTextColor(theme.tokens.fg3Decor); argLabel.setTypeface(theme.uiTypeface);
                argLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
            }
            state.lastResolved = block.resolved(); state.lastGuard = hasGuard;
        }
        card.setAlpha(submitting ? 0.6f : 1f);

        if (block.resolved()) {
            warnIcon.setVisibility(View.GONE);
            title.setTypeface(theme.uiTypeface); title.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            title.setTextColor(allowed ? theme.okColor : theme.errColor);
            title.setText(PermCardStateHelper.resolveDecisionLabel(dec, isPlan, isAsk, baseTool));
            toolLabel.setText(PermCardStateHelper.displayToolName(block.toolName()));
            toolLabel.setVisibility(askCard ? View.GONE : View.VISIBLE);
            String arg = PermCardStateHelper.formatResolvedArg(baseTool, block.summary(), block.detail());
            argLabel.setText(arg); argLabel.setVisibility(arg.isEmpty() ? View.GONE : View.VISIBLE);
        } else {
            warnIcon.setVisibility(View.VISIBLE);
            String iconKey = hasGuard ? "ic_warn" : (isAsk ? "ic_tool_ask" : "ic_pause");
            if (themeChanged || state.lastIconAccent != accent || !iconKey.equals(state.lastIcon)) {
                if (!ThemeIcons.applyTo(warnIcon, iconKey, accent)) ThemeIcons.applyTo(warnIcon, "ic_warn", accent);
                state.lastIcon = iconKey; state.lastIconAccent = accent;
            }
            title.setTypeface(theme.uiBoldTypeface); title.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(askCard ? 14f : 12.5f));
            title.setTextColor(askCard ? theme.fg : accent);
            title.setText(isPlan ? NativeTheme.t("计划待批准") : isAsk ? (NativeTheme.isCodex() ? NativeTheme.t("Codex 想问你") : NativeTheme.t("Antigravity 想问你"))
                : hasGuard ? NativeTheme.t("敏感操作") : NativeTheme.t("需要确认"));
            toolLabel.setText(PermCardStateHelper.displayToolName(block.toolName()));
            toolLabel.setVisibility(askCard ? View.GONE : View.VISIBLE);
            argLabel.setVisibility(View.GONE);
        }
        state.theme = theme;
        state.initialized = true;

        if (hasGuard) {
            String what = live.guardWhat().isEmpty() ? live.guardCat() : live.guardWhat();
            guardTitle.setText(NativeTheme.f("敏感操作提醒：{0}", what));
            guardText.setText(PermCardStateHelper.guardDescription(live.guardCat()));
            guardBox.setVisibility(View.VISIBLE);
        } else {
            guardBox.setVisibility(View.GONE);
        }

        if (block.resolved()) {
            if (isAsk) {
                detail.setVisibility(View.GONE); state.lastPreviewKey = "";
                if (!state.lastAskQuestions.isEmpty()) askForm.bindQuestions(block.permId(), state.lastAskQuestions, theme);
                else askForm.clearForm();
                askForm.setFormEnabled(false);
            } else if (isPlan) {
                askForm.clearForm();
                bindPreview(state, detail, block, live, true);
            } else {
                askForm.clearForm(); detail.setVisibility(View.GONE); state.lastPreviewKey = "";
            }
            actionsBox.setVisibility(View.GONE);
            state.lastRenderKey = "resolved";
            return;
        }

        boolean canFormAsk = PermCardStateHelper.canSubmitAskAnswers(isAsk, live);
        if (canFormAsk) { detail.setVisibility(View.GONE); state.lastPreviewKey = ""; }
        else if (isAsk) bindDegradedAskPreview(state, detail, live);
        else bindPreview(state, detail, block, live, isPlan);

        String renderKey = PermCardStateHelper.buildRenderKey(block, live, state.denyOpen, submitting, theme);
        if (renderKey.equals(state.lastRenderKey)) return;
        state.lastRenderKey = renderKey;

        if (canFormAsk && live != null && !live.questions().isEmpty()) {
            askForm.setFormEnabled(!submitting);
            askForm.bindQuestions(block.permId(), live.questions(), theme);
        } else {
            askForm.clearForm();
        }
        actionsBox.setVisibility(View.VISIBLE);
        rebuildActionsBox(card, actionsBox, askForm, state, submitting);
    }

    private void rebuildActionsBox(LinearLayout card, LinearLayout actionsBox, PermAskFormView askForm, CardState state, boolean submitting) {
        PermCardActionsHelper.rebuildActions(card.getContext(), actionsBox, askForm, theme, state.lastLive,
            state.lastIsAsk, state.lastIsPlan, state.denyOpen, submitting, state.denyDraft,
            draft -> state.denyDraft = draft,
            fields -> dispatchPermAction(card, actionsBox, askForm, state, fields),
            () -> {
                state.denyOpen = !state.denyOpen;
                state.lastRenderKey = "";
                boolean sub = PermCardStateHelper.isSubmitting(state.runId, state.permId);
                rebuildActionsBox(card, actionsBox, askForm, state, sub);
            });
    }

    private void bindDegradedAskPreview(CardState state, TextView detail, LiveStatusModels.PendingPermInfo live) {
        String notice = PermCardStateHelper.askDegradedNotice(live);
        StringBuilder sb = new StringBuilder(notice);
        if (live != null) {
            for (LiveStatusModels.PermQuestion q : live.questions()) {
                if (!q.question().isEmpty()) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append("• ").append(q.question());
                }
            }
        }
        String text = sb.toString();
        String pKey = "ask_degraded|" + text + "|" + System.identityHashCode(theme);
        if (pKey.equals(state.lastPreviewKey)) return;
        state.lastPreviewKey = pKey;
        if (text.isEmpty()) { detail.setVisibility(View.GONE); return; }
        detail.setVisibility(View.VISIBLE);
        detail.setTypeface(theme.uiTypeface);
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        detail.setMaxLines(10);
        detail.setTextColor(theme.fgSub);
        detail.setText(text);
    }

    private void bindPreview(CardState state, TextView detail, PermCardBlock block, LiveStatusModels.PendingPermInfo live, boolean isPlan) {
        String sum = block.summary();
        String rawDetail = (live != null && !live.detail().isEmpty()) ? live.detail() : block.detail();
        String pKey = isPlan + "|" + sum + "|" + rawDetail + "|" + (live != null ? live.blockedPath() + "|" + live.reason() : "") + "|" + System.identityHashCode(theme);
        if (pKey.equals(state.lastPreviewKey)) return;
        state.lastPreviewKey = pKey;
        CharSequence preview = formatPreview(PermCardStateHelper.normalizeBaseTool(block.toolName()), sum, rawDetail, live, isPlan);
        if (preview.length() == 0) { detail.setVisibility(View.GONE); return; }
        detail.setVisibility(View.VISIBLE);
        detail.setTypeface(isPlan ? theme.uiTypeface : theme.monoTypeface);
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(isPlan ? 13f : 12f));
        detail.setMaxLines(isPlan ? 24 : 16);
        detail.setTextColor(theme.fgSub);
        detail.setText(preview);
    }

    private CharSequence formatPreview(String baseTool, String sum, String rawDetail, LiveStatusModels.PendingPermInfo live, boolean isPlan) {
        if (isPlan) return PermCardStateHelper.formatPlanPreview(rawDetail, sum);
        SpannableStringBuilder sb = new SpannableStringBuilder();
        String path = PermCardStateHelper.isConfigTool(baseTool) ? "" : sum, body = rawDetail;
        if (rawDetail.startsWith("{")) {
            Map<String, Object> m = Map.of();
            try { m = MiniJson.asObj(MiniJson.parse(rawDetail)); } catch (RuntimeException ignored) { /* 截断 JSON 直接退回纯文本展示 */ }
            if (PermCardStateHelper.isConfigTool(baseTool)) { body = PermCardStateHelper.formatConfigDetailText(baseTool, rawDetail, m); } else {
                String p = PermCardStateHelper.firstStr(m, "Path", "TargetFile", "AbsolutePath", "file_path", "path", "notebook_path", "dir");
                if (!p.isEmpty()) path = p;
                String oldS = PermCardStateHelper.firstStr(m, "Target", "TargetContent", "old_string");
                String newS = PermCardStateHelper.firstStr(m, "Replacement", "ReplacementContent", "new_string");
                String content = PermCardStateHelper.firstStr(m, "Content", "CodeContent", "content");
                String cmd = PermCardStateHelper.firstStr(m, "CommandLine", "command");
                if (!oldS.isEmpty() || !newS.isEmpty()) body = PermCardStateHelper.buildDiffString(oldS, newS);
                else if (!content.isEmpty()) body = PermCardStateHelper.buildDiffString("", content);
                else if (!cmd.isEmpty()) body = cmd;
                else body = PermCodexBridgeHelper.formatApprovalBody(baseTool, rawDetail, m);
            }
        }
        if (!path.isEmpty() && !path.equals(body)) {
            int s = sb.length(); sb.append(path);
            sb.setSpan(new TypefaceSpan("monospace"), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(theme.fgSub), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (!body.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            String[] lines = body.split("\n", -1);
            for (int i = 0; i < Math.min(lines.length, 40); i++) {
                if (i > 0) sb.append('\n');
                String line = lines[i]; int s = sb.length(); sb.append(line);
                if (line.startsWith("+") && !line.startsWith("+++")) sb.setSpan(new ForegroundColorSpan(theme.okColor), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                else if (line.startsWith("-") && !line.startsWith("---")) sb.setSpan(new ForegroundColorSpan(theme.errColor), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                else if (line.startsWith("+++ ") || line.startsWith("--- ") || ((line.startsWith("/") || line.startsWith("~/")) && !line.contains(" "))) {
                    sb.setSpan(new TypefaceSpan("monospace"), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    sb.setSpan(new ForegroundColorSpan(theme.fgSub), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        }
        if (live != null && !live.blockedPath().isEmpty() && !sb.toString().contains(live.blockedPath())) {
            appendSub(sb, NativeTheme.f("涉及路径：{0}", live.blockedPath()));
        }
        if (live != null && !live.reason().isEmpty()) appendSub(sb, NativeTheme.f("原因：{0}", live.reason()));
        return sb;
    }

    private void appendSub(SpannableStringBuilder sb, String line) {
        if (sb.length() > 0) sb.append('\n');
        int s = sb.length();
        sb.append(line);
        sb.setSpan(new ForegroundColorSpan(theme.tokens.fg3Decor), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    @Override public void bindPayload(LinearLayout card, PermCardBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (!BlockBindContext.isSelectionOnlyPayload(payloads)) bind(card, block, ctx);
    }

    @Override public void unbind(LinearLayout card) {
        if (card.getTag() instanceof CardState s) {
            s.codexForm.clearCard(); s.askForm.clearForm();
            s.sink = null; s.lastLive = null; s.lastAskQuestions = List.of();
            s.lastPreviewKey = ""; s.lastRenderKey = ""; s.blockId = ""; s.permId = ""; s.runId = "";
            s.denyDraft = ""; s.denyOpen = false;
        }
    }

    private void dispatchPermAction(LinearLayout card, LinearLayout actionsBox, PermAskFormView askForm, CardState state, Map<String, Object> fields) {
        if (state.sink == null || !PermCardStateHelper.markSubmitting(state.runId, state.permId)) return;
        card.setAlpha(0.6f); state.lastRenderKey = "";
        if (!NativeTheme.isCodex() || !PermCodexBridgeHelper.markFormSubmitting(state.codexForm, theme)) {
            rebuildActionsBox(card, actionsBox, askForm, state, true);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("permId", state.permId); payload.put("runId", state.runId); payload.put("fields", fields);
        state.sink.onBlockAction("perm_answer", state.blockId, JsonWriter.stringify(payload));
    }
}
