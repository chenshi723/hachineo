package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.CodexLoginModels.ElicitationField;
import ha.chi.neo.ui.model.CodexLoginModels.FieldType;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PermElicitationFormView 的选项说明、自绘 4 皮肤选项卡与补充回答输入框协作者：
 * 对齐 PermAskFormView 体验，确保 Codex ask/requestUserInput 在提交前即完整展示选项描述与自由输入栏。
 */
public final class PermElicitationSelectHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    /** 单个表单字段的补充元数据（问题描述、各选项说明与是否允许自由补充回答）。 */
    public record FieldExtra(String description, Map<String, String> optionDescriptions, boolean allowOther) {
        public static final FieldExtra EMPTY = new FieldExtra("", Map.of(), false);

        public FieldExtra {
            description = description == null ? "" : description;
            optionDescriptions = optionDescriptions == null || optionDescriptions.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(optionDescriptions));
        }

        public String optionDescription(String label) {
            if (label == null || label.isEmpty()) return "";
            String d = optionDescriptions.get(label);
            return d == null ? "" : d;
        }
    }

    private static final class OptCard {
        final String label;
        final LinearLayout card;
        final GradientDrawable cardBg;
        final GradientDrawable markBg;
        final View markInner;
        final TextView labelTv;
        final TextView descTv;
        boolean checked;

        OptCard(
            String label, LinearLayout card, GradientDrawable cardBg,
            GradientDrawable markBg, View markInner, TextView labelTv, TextView descTv
        ) {
            this.label = label;
            this.card = card;
            this.cardBg = cardBg;
            this.markBg = markBg;
            this.markInner = markInner;
            this.labelTv = labelTv;
            this.descTv = descTv;
        }
    }

    static final class SelectControl {
        final boolean multi;
        final List<OptCard> cards = new ArrayList<>();
        EditText otherInput;
        boolean syncingText;

        SelectControl(boolean multi) { this.multi = multi; }

        String collectValue() {
            List<String> picked = new ArrayList<>();
            for (OptCard c : cards) {
                if (c.checked) picked.add(c.label);
            }
            String other = otherInput != null && otherInput.getText() != null
                ? otherInput.getText().toString() : "";
            return resolveSelectValue(multi, picked, other);
        }
    }

    private PermElicitationSelectHelper() {}

    /** 纯 JVM 可测：汇总单选/多选勾选结果与「或者直接写你的回答…」自由输入。 */
    public static String resolveSelectValue(boolean multi, List<String> checked, String otherText) {
        String other = otherText == null ? "" : otherText.trim();
        if (!multi) {
            if (!other.isEmpty()) return other;
            if (checked != null) {
                for (String s : checked) {
                    if (s != null && !s.isEmpty()) return s;
                }
            }
            return "";
        }
        List<String> out = new ArrayList<>();
        if (checked != null) {
            for (String s : checked) {
                if (s != null && !s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }
        if (!other.isEmpty() && !out.contains(other)) out.add(other);
        return String.join(", ", out);
    }

    /** 从 questions[] / live.questions() / requestedSchema 提取每题的选项说明与自由输入配置。 */
    public static Map<String, FieldExtra> extractFieldExtras(
        Map<String, Object> m, LiveStatusModels.PendingPermInfo live
    ) {
        Map<String, FieldExtra> out = new LinkedHashMap<>();
        Map<String, Object> map = m == null ? Map.of() : m;
        List<Object> rawQuestions = MiniJson.asArr(map.get("questions"));
        if (!rawQuestions.isEmpty()) {
            int idx = 0;
            for (Object item : rawQuestions) {
                Map<String, Object> qm = MiniJson.asObj(item);
                String id = MiniJson.str(qm, "id", "").trim();
                if (id.isEmpty()) id = "q_" + idx;
                idx++;
                String qDesc = MiniJson.str(qm, "description", "").trim();
                Map<String, String> optDescs = extractOptionDescriptions(qm.get("options"));
                boolean allowOther = (!qm.containsKey("isOther") || MiniJson.bool(qm, "isOther", true))
                    && (!qm.containsKey("allowOther") || MiniJson.bool(qm, "allowOther", true))
                    && (!qm.containsKey("allow_other") || MiniJson.bool(qm, "allow_other", true));
                out.put(id, new FieldExtra(qDesc, optDescs, allowOther));
            }
            if (!out.isEmpty()) return out;
        }
        Map<String, Object> schema = MiniJson.asObj(map.get("requestedSchema"));
        Map<String, Object> props = MiniJson.asObj(schema.get("properties"));
        if (!props.isEmpty()) {
            for (Map.Entry<String, Object> e : props.entrySet()) {
                String key = e.getKey() == null ? "" : e.getKey().trim();
                if (key.isEmpty()) continue;
                Map<String, Object> spec = MiniJson.asObj(e.getValue());
                String title = MiniJson.str(spec, "title", "").trim();
                String desc = MiniJson.str(spec, "description", "").trim();
                String extraDesc = (!title.isEmpty() && !desc.isEmpty() && !desc.equals(title)) ? desc : "";
                Map<String, String> optDescs = extractOptionDescriptions(spec.get("options"));
                if (!extraDesc.isEmpty() || !optDescs.isEmpty()) {
                    out.put(key, new FieldExtra(extraDesc, optDescs, false));
                }
            }
            if (!out.isEmpty()) return out;
        }
        if (live != null && !live.questions().isEmpty()) {
            int idx = 0;
            for (LiveStatusModels.PermQuestion q : live.questions()) {
                Map<String, String> optDescs = new LinkedHashMap<>();
                for (LiveStatusModels.PermOption o : q.options()) {
                    if (!o.label().isEmpty() && !o.description().isEmpty()) {
                        optDescs.put(o.label(), o.description());
                    }
                }
                out.put("q_" + idx++, new FieldExtra(q.description(), optDescs, true));
            }
        }
        return out;
    }

    private static Map<String, String> extractOptionDescriptions(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Object o : MiniJson.asArr(raw)) {
            if (!(o instanceof Map<?, ?>)) continue;
            Map<String, Object> om = MiniJson.asObj(o);
            String lbl = PermCardStateHelper.firstStr(om, "label", "value", "id").trim();
            String desc = PermCardStateHelper.firstStr(om, "description", "desc", "detail").trim();
            if (!lbl.isEmpty() && !desc.isEmpty()) out.put(lbl, desc);
        }
        return out;
    }

    static SelectControl buildSelectControl(
        Context ctx, NativeTheme theme, LinearLayout host,
        ElicitationField f, FieldExtra rawExtra, boolean enabled
    ) {
        FieldExtra extra = rawExtra == null ? FieldExtra.EMPTY : rawExtra;
        boolean multi = f.type() == FieldType.MULTI_SELECT;
        SelectControl ctrl = new SelectControl(multi);

        if (!extra.description().isEmpty()) {
            TextView dt = new TextView(ctx);
            dt.setText(extra.description());
            dt.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f * theme.fontScale));
            dt.setTypeface(theme.uiTypeface);
            dt.setTextColor(theme.fgSub);
            dt.setIncludeFontPadding(false);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MP, WC);
            dlp.bottomMargin = theme.dp(6);
            host.addView(dt, dlp);
        }

        LinearLayout optsCol = new LinearLayout(ctx);
        optsCol.setOrientation(LinearLayout.VERTICAL);
        host.addView(optsCol, new LinearLayout.LayoutParams(MP, WC));

        String def = f.defaultValue() == null ? "" : f.defaultValue().trim();
        for (int i = 0; i < f.options().size(); i++) {
            String opt = f.options().get(i);
            String optDesc = extra.optionDescription(opt);
            OptCard item = buildOptionCard(ctx, theme, ctrl, opt, optDesc, multi, enabled);
            if (matchesDefault(opt, def, multi)) {
                item.checked = true;
                syncOptionVisual(item, theme);
            }
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MP, WC);
            if (i > 0) clp.topMargin = theme.dp(6);
            optsCol.addView(item.card, clp);
        }

        if (extra.allowOther()) {
            EditText other = buildOtherInput(ctx, theme, ctrl, enabled);
            if (!def.isEmpty() && !anyChecked(ctrl)) other.setText(def);
            ctrl.otherInput = other;
            LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(MP, WC);
            olp.topMargin = theme.dp(8);
            host.addView(other, olp);
        }
        return ctrl;
    }

    private static boolean anyChecked(SelectControl ctrl) {
        for (OptCard c : ctrl.cards) if (c.checked) return true;
        return false;
    }

    private static boolean matchesDefault(String opt, String def, boolean multi) {
        if (opt == null || opt.isEmpty() || def.isEmpty()) return false;
        if (!multi) return opt.equalsIgnoreCase(def);
        for (String part : def.split(",")) {
            if (opt.equalsIgnoreCase(part.trim())) return true;
        }
        return false;
    }

    private static OptCard buildOptionCard(
        Context c, NativeTheme theme, SelectControl ctrl,
        String label, String desc, boolean multi, boolean enabled
    ) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.HORIZONTAL);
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
            markBox.addView(checkIv, new FrameLayout.LayoutParams(theme.dp(12), theme.dp(12), Gravity.CENTER));
            markInner = checkIv;
        } else {
            View dot = new View(c);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(markOn);
            dot.setBackground(dotBg);
            markBox.addView(dot, new FrameLayout.LayoutParams(theme.dp(7), theme.dp(7), Gravity.CENTER));
            markInner = dot;
        }
        card.addView(markBox, new LinearLayout.LayoutParams(markSize, markSize));

        LinearLayout textCol = new LinearLayout(c);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, WC, 1f);
        tlp.setMarginStart(theme.dp(10));
        card.addView(textCol, tlp);

        TextView labelTv = new TextView(c);
        labelTv.setText(label);
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f * theme.fontScale));
        labelTv.setTypeface(theme.uiTypeface);
        labelTv.setIncludeFontPadding(false);
        textCol.addView(labelTv);

        TextView descTv = null;
        if (desc != null && !desc.isEmpty()) {
            descTv = new TextView(c);
            descTv.setText(desc);
            descTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f * theme.fontScale));
            descTv.setTypeface(theme.uiTypeface);
            descTv.setIncludeFontPadding(false);
            descTv.setSingleLine(false);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MP, WC);
            dlp.topMargin = theme.dp(3);
            textCol.addView(descTv, dlp);
        }

        OptCard item = new OptCard(label, card, cardBg, markBg, markInner, labelTv, descTv);
        ctrl.cards.add(item);
        syncOptionVisual(item, theme);

        card.setOnClickListener(v -> {
            if (!enabled) return;
            if (multi) {
                item.checked = !item.checked;
                syncOptionVisual(item, theme);
            } else {
                for (OptCard other : ctrl.cards) {
                    boolean next = other == item;
                    if (other.checked != next) {
                        other.checked = next;
                        syncOptionVisual(other, theme);
                    }
                }
                if (ctrl.otherInput != null && ctrl.otherInput.length() > 0) {
                    ctrl.syncingText = true;
                    ctrl.otherInput.setText("");
                    ctrl.syncingText = false;
                }
            }
        });
        card.setEnabled(enabled);
        card.setClickable(enabled);
        return item;
    }

    private static EditText buildOtherInput(
        Context c, NativeTheme theme, SelectControl ctrl, boolean enabled
    ) {
        SkinRules rules = theme.tokens.rules;
        int focusColor = activeTint(theme);
        float radius = theme.dpF(rules.isSoftTonal() ? 12f : (rules.isCrispMono() ? 11f : 10f));
        int strokePx = theme.borderPx(SkinPageMetrics.searchStrokeDp(rules));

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
        bg.setCornerRadius(radius);
        bg.setStroke(strokePx, strokePx > 0 ? theme.tokens.border : 0);
        other.setBackground(bg);
        other.setOnFocusChangeListener((v, hasFocus) -> {
            int sw = hasFocus ? theme.borderPx(1.5f) : strokePx;
            bg.setStroke(sw, sw > 0 ? (hasFocus ? focusColor : theme.tokens.border) : 0);
        });
        if (!ctrl.multi) {
            other.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    if (ctrl.syncingText || s == null || s.toString().trim().isEmpty()) return;
                    for (OptCard card : ctrl.cards) {
                        if (card.checked) {
                            card.checked = false;
                            syncOptionVisual(card, theme);
                        }
                    }
                }
            });
        }
        PermAskFormView.applyAccentCursor(other, theme);
        other.setEnabled(enabled);
        return other;
    }

    private static int activeTint(NativeTheme theme) {
        return theme.tokens.rules.isCrispMono() ? theme.tokens.zyBlue : theme.accent;
    }

    private static void syncOptionVisual(OptCard it, NativeTheme theme) {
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
            it.markInner.setVisibility(View.VISIBLE);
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
            it.markInner.setVisibility(View.GONE);
        }
        it.card.setSelected(it.checked);
    }
}
