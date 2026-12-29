package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * PermCardBinder 交互按钮区与拒绝理由输入框构造辅助类（支持自动换行流式布局、guard 场景与 <code> 规则标签）。
 */
public final class PermCardActionsHelper {
    private PermCardActionsHelper() {}

    static boolean isUncertainProjectPerm(LiveStatusModels.PendingPermInfo live) {
        if (live == null || live.detail().isEmpty()) return false;
        String raw = live.detail().trim();
        if (!raw.startsWith("{")) return false;
        try { return MiniJson.bool(MiniJson.asObj(MiniJson.parse(raw)), "uncertain", false); }
        catch (RuntimeException ignored) { /* 截断详情按可记住口径兜底 */ return false; }
    }

    public static boolean canSubmitAskAnswersPayload(LiveStatusModels.PendingPermInfo live, Map<String, String> answers) {
        if (answers != null && !answers.isEmpty()) return true;
        if (live == null || live.questions().isEmpty()) return false;
        boolean anyDefault = false;
        for (LiveStatusModels.PermQuestion q : live.questions()) {
            if (q.hasDefault()) anyDefault = true;
            if (q.required() && !q.hasDefault()) return false;
        }
        return anyDefault;
    }

    public static List<String> actionKindsFor(LiveStatusModels.PendingPermInfo live, boolean isAsk, boolean isPlan) {
        List<String> out = new ArrayList<>();
        if (isAsk) {
            if (PermCardStateHelper.canSubmitAskAnswers(true, live)) {
                out.add("submit_answers");
                out.add("deny_no_answer");
            } else {
                out.add("allow_only");
                out.add("deny_toggle");
            }
            return out;
        }
        if (live != null && live.hasGuard()) {
            out.add("guard_allow");
            out.add("guard_deny_toggle");
            return out;
        }
        if (isPlan) {
            out.add("plan_allow_default");
            out.add("plan_allow_auto_edit");
            out.add("plan_deny_toggle");
            return out;
        }
        out.add("allow");
        if (live != null && !live.suggestions().isEmpty()) out.add("allow_always");
        else if (live != null && live.suggestsEdits()) out.add("allow_auto_edit");
        out.add("deny_toggle");
        return out;
    }

    public static void rebuildActions(
        Context c,
        LinearLayout actionsBox,
        PermAskFormView askForm,
        NativeTheme theme,
        LiveStatusModels.PendingPermInfo live,
        boolean isAsk,
        boolean isPlan,
        boolean denyOpen,
        boolean submitting,
        Consumer<Map<String, Object>> onDispatch,
        Runnable onToggleDeny
    ) {
        rebuildActions(c, actionsBox, askForm, theme, live, isAsk, isPlan, denyOpen, submitting, "", null, onDispatch, onToggleDeny);
    }

    public static void rebuildActions(
        Context c,
        LinearLayout actionsBox,
        PermAskFormView askForm,
        NativeTheme theme,
        LiveStatusModels.PendingPermInfo live,
        boolean isAsk,
        boolean isPlan,
        boolean denyOpen,
        boolean submitting,
        String initialDenyReason,
        Consumer<String> onDenyReasonChanged,
        Consumer<Map<String, Object>> onDispatch,
        Runnable onToggleDeny
    ) {
        actionsBox.removeAllViews();
        FlowWrapLayout row = new FlowWrapLayout(c, theme.dp(8), theme.dp(8));
        row.setPadding(0, theme.dp(10), 0, 0);
        actionsBox.addView(row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String guardCat = live != null ? live.guardCat() : "";
        boolean hasGuard = live != null && live.hasGuard();
        boolean isUserConf = "userconf".equals(guardCat);
        boolean isProject = "project".equals(guardCat);

        if (isAsk && PermCardStateHelper.canSubmitAskAnswers(true, live)) {
            row.addView(makePermBtn(c, theme, null, NativeTheme.t("提交回答"), true, !submitting, () -> {
                Map<String, String> answers = askForm.collectAnswers();
                if (!canSubmitAskAnswersPayload(live, answers)) {
                    UiToast.show(c, theme, NativeTheme.t("请先选择选项或填写回答"));
                    return;
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("behavior", "allow");
                body.put("answers", answers);
                if (onDispatch != null) onDispatch.accept(body);
            }));
            row.addView(makePermBtn(c, theme, null, NativeTheme.t("不回答"), false, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "deny", "message", "")); }));
            return;
        } else if (isAsk) {
            row.addView(makePermBtn(c, theme, null, UiCopy.allow(), true, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "allow")); }));
            row.addView(makePermBtn(c, theme, denyOpen ? "ic_chev_up" : "ic_chev_down",
                NativeTheme.t(denyOpen ? "收起" : "拒绝"), false, !submitting, onToggleDeny));
        } else if (hasGuard) {
            boolean projUncertain = isProject && isUncertainProjectPerm(live);
            String allowLbl = isUserConf ? NativeTheme.t("是我做的，保留")
                : (isProject ? NativeTheme.t(projUncertain ? "仅本次允许" : "允许并记住") : UiCopy.allow());
            row.addView(makePermBtn(c, theme, null, allowLbl, false, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "allow")); }));

            String denyLbl = isUserConf ? NativeTheme.t(denyOpen ? "收起" : "撤销")
                : (isProject ? NativeTheme.t(denyOpen ? "收起" : "不加载")
                : NativeTheme.t(denyOpen ? "收起" : "拒绝"));
            row.addView(makePermBtn(c, theme, denyOpen ? "ic_chev_up" : "ic_chev_down",
                denyLbl, true, !submitting, onToggleDeny));
        } else if (isPlan) {
            row.addView(makePermBtn(c, theme, null, NativeTheme.t("批准执行"), true, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "allow", "mode", "default")); }));
            row.addView(makePermBtn(c, theme, null, NativeTheme.t("批准·自动编辑"), false, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "allow", "mode", "acceptEdits")); }));
            row.addView(makePermBtn(c, theme, denyOpen ? "ic_chev_up" : "ic_chev_down",
                NativeTheme.t(denyOpen ? "收起" : "发回修改意见"), false, !submitting, onToggleDeny));
        } else {
            row.addView(makePermBtn(c, theme, null, UiCopy.allow(), true, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "allow")); }));

            if (live != null && !live.suggestions().isEmpty()) {
                CharSequence alwaysText = formatAlwaysLabel(live.suggestions().get(0), theme);
                row.addView(makePermBtn(c, theme, null, alwaysText, false, !submitting,
                    () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "allow", "always", true)); }));
            } else if (live != null && live.suggestsEdits()) {
                row.addView(makePermBtn(c, theme, null, NativeTheme.t("允许并自动编辑"), false, !submitting,
                    () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "allow", "mode", "acceptEdits")); }));
            }

            row.addView(makePermBtn(c, theme, denyOpen ? "ic_chev_up" : "ic_chev_down",
                NativeTheme.t(denyOpen ? "收起" : "拒绝"), false, !submitting, onToggleDeny));
        }

        if (denyOpen) {
            EditText reason = new EditText(c);
            reason.setHint(isPlan ? NativeTheme.t("告诉 AI 需要怎么修改计划…")
                : NativeTheme.t("可选：说明拒绝理由或指示下一步…"));
            reason.setHintTextColor(theme.fgMuted);
            reason.setTextColor(theme.fg);
            reason.setTypeface(theme.uiTypeface);
            reason.setIncludeFontPadding(false);
            reason.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            reason.setPadding(theme.dp(8), theme.dp(6), theme.dp(8), theme.dp(6));
            reason.setBackground(inputBg(theme));
            PermAskFormView.applyAccentCursor(reason, theme);
            if (initialDenyReason != null && !initialDenyReason.isEmpty()) {
                reason.setText(initialDenyReason);
                reason.setSelection(initialDenyReason.length());
            }
            if (onDenyReasonChanged != null) {
                reason.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int st, int cnt, int aft) {}
                    @Override public void onTextChanged(CharSequence s, int st, int b, int cnt) {}
                    @Override public void afterTextChanged(Editable s) {
                        onDenyReasonChanged.accept(s == null ? "" : s.toString());
                    }
                });
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = theme.dp(8);
            actionsBox.addView(reason, rlp);

            FlowWrapLayout dRow = new FlowWrapLayout(c, theme.dp(6), theme.dp(6));
            dRow.setPadding(0, theme.dp(6), 0, 0);
            String denySubmit = isPlan ? NativeTheme.t("发回意见")
                : (isUserConf ? NativeTheme.t("撤销改动") : NativeTheme.t("拒绝"));
            String stopSubmit = isUserConf ? NativeTheme.t("撤销并停止") : NativeTheme.t("拒绝并停止");
            dRow.addView(makePermBtn(c, theme, null, denySubmit, false, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "deny", "message", reason.getText().toString().trim())); }));
            dRow.addView(makePermBtn(c, theme, null, stopSubmit, false, !submitting,
                () -> { if (onDispatch != null) onDispatch.accept(Map.of("behavior", "deny", "message", reason.getText().toString().trim(), "interrupt", true)); }));
            actionsBox.addView(dRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private static CharSequence formatAlwaysLabel(String rule, NativeTheme theme) {
        String base = NativeTheme.t("始终允许");
        if (rule == null || rule.isEmpty()) return base;
        String clipped = rule.length() > 40 ? rule.substring(0, 40) + "…" : rule;
        SpannableStringBuilder sb = new SpannableStringBuilder(base);
        int s = sb.length();
        sb.append(" ").append(clipped);
        sb.setSpan(new TypefaceSpan("monospace"), s + 1, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(11f / 12.5f), s + 1, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int subCol = theme.tokens.rules.isSoftTonal()
            ? ThemeTokens.withAlpha(theme.tokens.onSc, 0xCC) : theme.fgSub;
        sb.setSpan(new ForegroundColorSpan(subCol), s + 1, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    private static View makePermBtn(
        Context c, NativeTheme theme, String trailingIcon, CharSequence label,
        boolean primary, boolean enabled, Runnable onClick
    ) {
        SkinRules rules = theme.tokens.rules;
        boolean softTonal = rules.isSoftTonal();
        LinearLayout pill = new LinearLayout(c);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setStateListAnimator(null);
        pill.setPadding(theme.dp(softTonal ? 16 : 14), theme.dp(8), theme.dp(softTonal ? 16 : 14), theme.dp(8));
        int secFill = softTonal ? theme.tokens.sc : (theme.dark ? theme.tokens.bg3 : theme.bg);
        int fill = primary ? theme.tokens.accentBtn : secFill;
        int fg = primary ? theme.tokens.onAccent : (softTonal ? theme.tokens.onSc : theme.fg);
        int strokePx = (primary || softTonal) ? 0 : theme.borderPx(1f);
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(theme.dpF(SkinPageMetrics.buttonCornerDp(rules, false)));
        d.setStroke(strokePx, strokePx > 0 ? theme.tokens.border : 0);
        pill.setBackground(d);
        pill.setAlpha(enabled ? 1f : 0.5f);
        pill.setEnabled(enabled);
        pill.setClickable(enabled);
        pill.setOnClickListener(v -> { if (onClick != null) onClick.run(); });

        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        tv.setTextColor(fg);
        tv.setTypeface(primary ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        pill.addView(tv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (trailingIcon != null && !trailingIcon.isEmpty()) {
            ImageView iv = new ImageView(c);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(iv, trailingIcon, fg);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(13), theme.dp(13));
            ilp.setMarginStart(theme.dp(4));
            pill.addView(iv, ilp);
        }
        return pill;
    }

    private static GradientDrawable inputBg(NativeTheme theme) {
        SkinRules rules = theme.tokens.rules;
        GradientDrawable d = new GradientDrawable();
        d.setColor(SkinPageMetrics.inputBgColor(theme.tokens, theme.dark));
        d.setCornerRadius(theme.dpF(rules.isSoftTonal() ? 12f : 8f));
        int sw = theme.borderPx(SkinPageMetrics.searchStrokeDp(rules));
        d.setStroke(sw, sw > 0 ? theme.tokens.border : 0);
        return d;
    }

    private static final class FlowWrapLayout extends ViewGroup {
        private final int gapH;
        private final int gapV;

        FlowWrapLayout(Context ctx, int gapH, int gapV) {
            super(ctx);
            this.gapH = gapH;
            this.gapV = gapV;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxW = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
                ? Integer.MAX_VALUE : MeasureSpec.getSize(widthMeasureSpec);
            int availW = maxW - getPaddingLeft() - getPaddingRight();
            int curX = 0, curY = getPaddingTop(), rowH = 0, usedW = 0;
            int childWSpec = maxW == Integer.MAX_VALUE
                ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                : MeasureSpec.makeMeasureSpec(Math.max(1, availW), MeasureSpec.AT_MOST);
            int childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == GONE) continue;
                ch.measure(childWSpec, childHSpec);
                int cw = ch.getMeasuredWidth(), chH = ch.getMeasuredHeight();
                if (curX > 0 && curX + gapH + cw > availW) {
                    usedW = Math.max(usedW, curX);
                    curY += rowH + gapV;
                    curX = cw;
                    rowH = chH;
                } else {
                    curX = curX == 0 ? cw : (curX + gapH + cw);
                    rowH = Math.max(rowH, chH);
                }
            }
            usedW = Math.max(usedW, curX);
            int totalH = curY + rowH + getPaddingBottom();
            int totalW = maxW == Integer.MAX_VALUE ? (usedW + getPaddingLeft() + getPaddingRight()) : maxW;
            setMeasuredDimension(resolveSize(totalW, widthMeasureSpec), resolveSize(totalH, heightMeasureSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int padL = getPaddingLeft(), padR = getPaddingRight();
            int availW = (r - l) - padL - padR;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int curX = 0, curY = getPaddingTop(), rowH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == GONE) continue;
                int cw = ch.getMeasuredWidth(), chH = ch.getMeasuredHeight();
                if (curX > 0 && curX + gapH + cw > availW) {
                    curY += rowH + gapV;
                    curX = 0;
                    rowH = 0;
                }
                int xStart = curX == 0 ? 0 : (curX + gapH);
                int left = rtl ? ((r - l) - padR - xStart - cw) : (padL + xStart);
                ch.layout(left, curY, left + cw, curY + chH);
                curX = xStart + cw;
                rowH = Math.max(rowH, chH);
            }
        }
    }
}
