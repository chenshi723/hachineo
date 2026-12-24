package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 原生 ask_question / AskUserQuestion 单选/多选 + 补充回答表单控件（4 皮肤令牌自绘指示器，零系统 Radio/CheckBox 灰底阴影）。
 */
public final class PermAskFormView extends LinearLayout {
    private static final class OptItem {
        final String label;
        final boolean multi;
        final LinearLayout card;
        final GradientDrawable cardBg;
        final GradientDrawable markBg;
        final View markInner;
        final TextView labelTv;
        final TextView descTv;
        boolean checked;

        OptItem(
            String label, boolean multi, LinearLayout card, GradientDrawable cardBg,
            GradientDrawable markBg, View markInner, TextView labelTv, TextView descTv
        ) {
            this.label = label; this.multi = multi; this.card = card; this.cardBg = cardBg;
            this.markBg = markBg; this.markInner = markInner; this.labelTv = labelTv; this.descTv = descTv;
        }
    }

    private static final class Slot {
        final String question;
        final boolean multi;
        final List<OptItem> items = new ArrayList<>();
        EditText otherInput;

        Slot(String question, boolean multi) {
            this.question = question;
            this.multi = multi;
        }
    }

    private static final class DraftSnap {
        final List<String> checked = new ArrayList<>();
        String other = "";
        int selStart = -1, selEnd = -1;
    }

    private final List<Slot> slots = new ArrayList<>();
    private String lastRequestKey = "";
    private List<LiveStatusModels.PermQuestion> lastQuestions;
    private NativeTheme lastTheme;
    private boolean formEnabled = true;

    public PermAskFormView(Context ctx) {
        super(ctx);
        setOrientation(VERTICAL);
        setVisibility(GONE);
    }

    public void bindQuestions(List<LiveStatusModels.PermQuestion> questions, NativeTheme theme) {
        bindQuestions("", questions, theme);
    }

    public void bindQuestions(String requestKey, List<LiveStatusModels.PermQuestion> questions, NativeTheme theme) {
        if (questions == null || questions.isEmpty()) {
            clearForm();
            return;
        }
        String reqKey = requestKey == null ? "" : requestKey;
        boolean sameRequest = !reqKey.isEmpty() && reqKey.equals(lastRequestKey) && Objects.equals(questions, lastQuestions);
        if (sameRequest && theme == lastTheme && getVisibility() == VISIBLE) {
            return;
        }
        List<DraftSnap> preserved = sameRequest ? snapshotDrafts() : null;
        lastRequestKey = reqKey;
        lastTheme = theme;
        lastQuestions = questions;
        removeAllViews();
        slots.clear();
        setVisibility(VISIBLE);
        Context c = getContext();
        SkinRules rules = theme.tokens.rules;
        int focusColor = activeTint(theme);
        float inputRadius = theme.dpF(rules.isSoftTonal() ? 12f : (rules.isCrispMono() ? 11f : 10f));
        int inputStrokePx = theme.borderPx(SkinPageMetrics.searchStrokeDp(rules));

        for (int qi = 0; qi < questions.size(); qi++) {
            LiveStatusModels.PermQuestion q = questions.get(qi);
            Slot slot = new Slot(q.question(), q.multiSelect());
            slots.add(slot);

            TextView qt = new TextView(c);
            if (q.required()) {
                SpannableStringBuilder sb = new SpannableStringBuilder(q.question());
                int starStart = sb.length();
                sb.append(" *");
                sb.setSpan(new ForegroundColorSpan(theme.errColor), starStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                qt.setText(sb);
            } else {
                qt.setText(q.question());
            }
            qt.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f * theme.fontScale));
            qt.setTypeface(theme.uiBoldTypeface);
            qt.setTextColor(theme.fg);
            qt.setIncludeFontPadding(false);
            boolean hasDesc = !q.description().isEmpty();
            qt.setPadding(0, theme.dp(qi == 0 ? 2 : 10), 0, theme.dp(hasDesc ? 4 : 8));
            addView(qt);

            if (hasDesc) {
                TextView dt = new TextView(c);
                dt.setText(q.description());
                dt.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f * theme.fontScale));
                dt.setTypeface(theme.uiTypeface);
                dt.setTextColor(theme.fgSub);
                dt.setIncludeFontPadding(false);
                dt.setPadding(0, 0, 0, theme.dp(8));
                addView(dt);
            }

            LinearLayout optsCol = new LinearLayout(c);
            optsCol.setOrientation(VERTICAL);
            addView(optsCol, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            for (int oi = 0; oi < q.options().size(); oi++) {
                LiveStatusModels.PermOption o = q.options().get(oi);
                LinearLayout optCard = buildOptionCard(c, theme, slot, o, q.multiSelect());
                LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (oi > 0) clp.topMargin = theme.dp(6);
                optsCol.addView(optCard, clp);
            }

            EditText other = new EditText(c);
            other.setHint(NativeTheme.t("或者直接写你的回答…"));
            other.setHintTextColor(theme.tokens.fg3Decor);
            other.setTextColor(theme.fg);
            other.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f * theme.fontScale));
            other.setTypeface(theme.uiTypeface);
            other.setIncludeFontPadding(false);
            other.setSingleLine(true);
            other.setPadding(theme.dp(12), theme.dp(9), theme.dp(12), theme.dp(9));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(SkinPageMetrics.inputBgColor(theme.tokens, theme.dark));
            bg.setCornerRadius(inputRadius);
            bg.setStroke(inputStrokePx, inputStrokePx > 0 ? theme.tokens.border : 0);
            other.setBackground(bg);
            other.setOnFocusChangeListener((v, hasFocus) -> {
                int sw = hasFocus ? theme.borderPx(1.5f) : inputStrokePx;
                bg.setStroke(sw, sw > 0 ? (hasFocus ? focusColor : theme.tokens.border) : 0);
            });
            applyAccentCursor(other, theme);
            other.setEnabled(formEnabled);
            slot.otherInput = other;
            LayoutParams olp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            olp.topMargin = theme.dp(8);
            addView(other, olp);
            if (preserved == null && q.hasDefault() && !q.defaultValue().isEmpty()) {
                applyDefaultAnswer(slot, q, theme);
            }
        }
        if (preserved != null) restoreDrafts(preserved, theme);
    }

    private static void applyDefaultAnswer(Slot slot, LiveStatusModels.PermQuestion q, NativeTheme theme) {
        String def = q.defaultValue().trim();
        if (def.isEmpty()) return;
        if (slot.multi && !slot.items.isEmpty()) {
            String[] parts = def.split(",");
            int nonEmpty = 0, matched = 0;
            for (String rawPart : parts) {
                String p = rawPart.trim();
                if (p.isEmpty()) continue;
                nonEmpty++;
                for (OptItem it : slot.items) {
                    if (it.label.equalsIgnoreCase(p)) {
                        it.checked = true;
                        syncOptionVisual(it, theme);
                        matched++;
                        break;
                    }
                }
            }
            if (nonEmpty > 0 && matched == nonEmpty) return;
            for (OptItem it : slot.items) {
                if (it.checked) { it.checked = false; syncOptionVisual(it, theme); }
            }
        } else if (!slot.items.isEmpty()) {
            for (OptItem it : slot.items) {
                if (it.label.equalsIgnoreCase(def)) {
                    it.checked = true;
                    syncOptionVisual(it, theme);
                    return;
                }
            }
            if (slot.items.size() == 2 && ("true".equalsIgnoreCase(def) || "false".equalsIgnoreCase(def))) {
                OptItem pick = slot.items.get("true".equalsIgnoreCase(def) ? 0 : 1);
                pick.checked = true;
                syncOptionVisual(pick, theme);
                return;
            }
        }
        if (slot.otherInput != null) slot.otherInput.setText(def);
    }

    private List<DraftSnap> snapshotDrafts() {
        List<DraftSnap> out = new ArrayList<>(slots.size());
        for (Slot s : slots) {
            DraftSnap snap = new DraftSnap();
            for (OptItem it : s.items) if (it.checked) snap.checked.add(it.label);
            if (s.otherInput != null) {
                snap.other = s.otherInput.getText() == null ? "" : s.otherInput.getText().toString();
                snap.selStart = s.otherInput.getSelectionStart();
                snap.selEnd = s.otherInput.getSelectionEnd();
            }
            out.add(snap);
        }
        return out;
    }

    private void restoreDrafts(List<DraftSnap> snaps, NativeTheme theme) {
        int n = Math.min(slots.size(), snaps.size());
        for (int i = 0; i < n; i++) {
            Slot s = slots.get(i);
            DraftSnap snap = snaps.get(i);
            for (OptItem it : s.items) {
                it.checked = snap.checked.contains(it.label);
                syncOptionVisual(it, theme);
            }
            if (s.otherInput != null && !snap.other.isEmpty()) {
                s.otherInput.setText(snap.other);
                int len = snap.other.length();
                if (snap.selStart >= 0 && snap.selEnd >= 0) {
                    s.otherInput.setSelection(Math.min(snap.selStart, len), Math.min(snap.selEnd, len));
                }
            }
        }
    }

    private LinearLayout buildOptionCard(
        Context c, NativeTheme theme, Slot slot, LiveStatusModels.PermOption o, boolean multi
    ) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setStateListAnimator(null);
        card.setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10));
        GradientDrawable cardBg = new GradientDrawable();
        card.setBackground(cardBg);

        int markSize = theme.dp(18);
        int markOn = theme.tokens.rules.isCrispMono() ? 0xFFFFFFFF : theme.tokens.onAccent;
        FrameLayout markBox = new FrameLayout(c);
        GradientDrawable markBg = new GradientDrawable();
        markBg.setCornerRadius(theme.dpF(multi ? 5f : 999f));
        markBox.setBackground(markBg);
        View markInner;
        if (multi) {
            ImageView checkIv = new ImageView(c);
            checkIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(checkIv, "ic_check", markOn);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(theme.dp(12), theme.dp(12), Gravity.CENTER);
            markBox.addView(checkIv, ilp);
            markInner = checkIv;
        } else {
            View dot = new View(c);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(markOn);
            dot.setBackground(dotBg);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(theme.dp(7), theme.dp(7), Gravity.CENTER);
            markBox.addView(dot, dlp);
            markInner = dot;
        }
        card.addView(markBox, new LayoutParams(markSize, markSize));

        LinearLayout textCol = new LinearLayout(c);
        textCol.setOrientation(VERTICAL);
        LayoutParams tlp = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(theme.dp(10));
        card.addView(textCol, tlp);

        TextView labelTv = new TextView(c);
        labelTv.setText(o.label());
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f * theme.fontScale));
        labelTv.setTypeface(theme.uiTypeface);
        labelTv.setIncludeFontPadding(false);
        textCol.addView(labelTv);

        TextView descTv = null;
        if (!o.description().isEmpty()) {
            descTv = new TextView(c);
            descTv.setText(o.description());
            descTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f * theme.fontScale));
            descTv.setTypeface(theme.uiTypeface);
            descTv.setIncludeFontPadding(false);
            descTv.setSingleLine(false);
            LayoutParams dlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = theme.dp(3);
            textCol.addView(descTv, dlp);
        }

        OptItem item = new OptItem(o.label(), multi, card, cardBg, markBg, markInner, labelTv, descTv);
        slot.items.add(item);
        syncOptionVisual(item, theme);

        card.setOnClickListener(v -> {
            if (!formEnabled) return;
            if (multi) {
                item.checked = !item.checked;
                syncOptionVisual(item, theme);
            } else {
                for (OptItem other : slot.items) {
                    boolean next = other == item;
                    if (other.checked != next) {
                        other.checked = next;
                        syncOptionVisual(other, theme);
                    }
                }
            }
        });
        card.setEnabled(formEnabled);
        card.setClickable(formEnabled);
        return card;
    }

    private static int activeTint(NativeTheme theme) {
        return theme.tokens.rules.isCrispMono() ? theme.tokens.zyBlue : theme.accent;
    }

    private static void syncOptionVisual(OptItem it, NativeTheme theme) {
        SkinRules rules = theme.tokens.rules;
        boolean softTonal = rules.isSoftTonal();
        boolean crispMono = rules.isCrispMono();
        int tint = activeTint(theme);
        int markFill = crispMono ? theme.tokens.zyBlue : theme.tokens.accentBtn;
        float corner = theme.dpF(softTonal ? 12f : (crispMono ? 11f : 10f));
        it.cardBg.setCornerRadius(corner);
        if (it.checked) {
            if (softTonal) {
                it.cardBg.setColor(theme.tokens.sc);
                it.cardBg.setStroke(0, 0);
                it.labelTv.setTextColor(theme.tokens.onSc);
                if (it.descTv != null) it.descTv.setTextColor(ThemeTokens.withAlpha(theme.tokens.onSc, 0xCC));
            } else {
                it.cardBg.setColor(ThemeTokens.withAlpha(tint, theme.dark ? 0x26 : 0x12));
                it.cardBg.setStroke(theme.borderPx(1.5f), tint);
                it.labelTv.setTextColor(theme.fg);
                if (it.descTv != null) it.descTv.setTextColor(theme.fgSub);
            }
            it.labelTv.setTypeface(theme.uiBoldTypeface);
            it.markBg.setColor(markFill);
            it.markBg.setStroke(0, 0);
            it.markInner.setVisibility(VISIBLE);
        } else {
            if (softTonal) {
                it.cardBg.setColor(theme.tokens.bg3);
                it.cardBg.setStroke(0, 0);
            } else {
                int tileBg = (crispMono || rules.isMinimal())
                    ? (theme.dark ? theme.tokens.bg3 : 0xFFFFFFFF)
                    : theme.bg;
                it.cardBg.setColor(tileBg);
                it.cardBg.setStroke(theme.borderPx(1f), theme.tokens.border);
            }
            it.labelTv.setTextColor(theme.fg);
            it.labelTv.setTypeface(theme.uiTypeface);
            if (it.descTv != null) it.descTv.setTextColor(theme.tokens.fg3Decor);
            it.markBg.setColor(0);
            it.markBg.setStroke(theme.borderPx(1.5f), theme.tokens.fg3Decor);
            it.markInner.setVisibility(GONE);
        }
        it.card.setSelected(it.checked);
    }

    static void applyAccentCursor(EditText edit, NativeTheme theme) {
        if (edit == null || theme == null) return;
        int tint = activeTint(theme);
        edit.setHighlightColor(ThemeTokens.withAlpha(tint, 0x38));
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = new GradientDrawable();
            cursor.setShape(GradientDrawable.RECTANGLE);
            cursor.setColor(tint);
            cursor.setSize(Math.max(2, Math.round(2f * theme.density)), -1);
            edit.setTextCursorDrawable(cursor);
        }
    }

    public void setFormEnabled(boolean enabled) {
        this.formEnabled = enabled;
        for (Slot slot : slots) {
            for (OptItem it : slot.items) {
                it.card.setEnabled(enabled);
                it.card.setClickable(enabled);
            }
            if (slot.otherInput != null) slot.otherInput.setEnabled(enabled);
        }
    }

    public Map<String, String> collectAnswers() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Slot slot : slots) {
            String other = slot.otherInput != null ? slot.otherInput.getText().toString().trim() : "";
            if (!other.isEmpty()) {
                out.put(slot.question, other);
                continue;
            }
            if (slot.multi) {
                List<String> picked = new ArrayList<>();
                for (OptItem it : slot.items) {
                    if (it.checked) picked.add(it.label);
                }
                if (!picked.isEmpty()) out.put(slot.question, String.join(", ", picked));
            } else {
                for (OptItem it : slot.items) {
                    if (it.checked) {
                        out.put(slot.question, it.label);
                        break;
                    }
                }
            }
        }
        return out;
    }

    public void clearForm() {
        slots.clear();
        lastRequestKey = "";
        lastQuestions = null;
        lastTheme = null;
        formEnabled = true;
        removeAllViews();
        setVisibility(GONE);
    }
}
