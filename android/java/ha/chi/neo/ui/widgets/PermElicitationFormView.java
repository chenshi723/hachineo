package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.CodexLoginModels.ApprovalElicitationCard;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalLifecycle;
import ha.chi.neo.ui.model.CodexLoginModels.ElicitationField;
import ha.chi.neo.ui.model.CodexLoginModels.FieldType;
import ha.chi.neo.ui.model.CodexLoginModels.FileDiffPreview;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Codex 审批与 Elicitation 纯展示表单控件（仅依赖 ui/model 与 ui/theme）：
 * 1) 支持展示 Unified Diff 或 #66955 缺失 Diff 安全降级提示；
 * 2) 支持 #42622 重启已失效横幅并锁死提交；
 * 3) 支持文本/多行/数字/单选/多选/布尔字段输入与显式批准/拒绝回调（#60356 绝不自动拒绝）。
 */
public final class PermElicitationFormView extends LinearLayout {
    public static final int DEFAULT_MAX_DIFF_LINES = 80;

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    /** 审批与表单操作回调（仅在用户显式点击按钮时触发，严禁在 detach 时自动拒绝）。 */
    public interface ActionListener {
        void onApprove(String requestId, Map<String, String> answers, boolean forSession);
        void onDecline(String requestId);
        default void onSensitiveFormChanged(boolean containsSensitive) {}
    }

    /** 守护说明、配置类审批按钮文案与字段选项补充元数据（不改动 ApprovalElicitationCard 公开记录签名）。 */
    public record PresentationOverrides(
        String guardDescription,
        String approveLabel,
        String declineLabel,
        Map<String, PermElicitationSelectHelper.FieldExtra> fieldExtras
    ) {
        public static final PresentationOverrides NONE = new PresentationOverrides("", "", "", Map.of());
        public PresentationOverrides(String guardDescription, String approveLabel, String declineLabel) {
            this(guardDescription, approveLabel, declineLabel, Map.of());
        }
        public PresentationOverrides {
            guardDescription = guardDescription == null ? "" : guardDescription;
            approveLabel = approveLabel == null ? "" : approveLabel;
            declineLabel = declineLabel == null ? "" : declineLabel;
            fieldExtras = fieldExtras == null || fieldExtras.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(fieldExtras));
        }
        public PermElicitationSelectHelper.FieldExtra fieldExtra(String key) {
            if (key == null || key.isEmpty()) return PermElicitationSelectHelper.FieldExtra.EMPTY;
            PermElicitationSelectHelper.FieldExtra e = fieldExtras.get(key);
            return e == null ? PermElicitationSelectHelper.FieldExtra.EMPTY : e;
        }
    }

    private static final class FieldSlot {
        final ElicitationField field;
        EditText edit;
        CheckBox boolCheck;
        PermElicitationSelectHelper.SelectControl select;
        FieldSlot(ElicitationField field) { this.field = field; }
    }

    private final GradientDrawable cardBg = new GradientDrawable();
    private final List<FieldSlot> slots = new ArrayList<>();

    private NativeTheme theme;
    private ActionListener listener;
    private ApprovalElicitationCard boundCard;
    private PresentationOverrides overrides = PresentationOverrides.NONE;
    private long currentServerEpoch;
    private TextView validationErrTv;
    private boolean sensitiveNotified;

    public PermElicitationFormView(Context ctx, NativeTheme t, ActionListener listener) {
        super(ctx);
        setOrientation(VERTICAL);
        setClipChildren(false);
        setClipToPadding(false);
        this.theme = t;
        this.listener = listener;
        applyTheme(t);
    }

    public void setActionListener(ActionListener listener) { this.listener = listener; }

    public ApprovalElicitationCard boundCard() { return boundCard; }
    public PresentationOverrides presentationOverrides() { return overrides; }

    /** 绑定审批/Elicitation 卡片与当前后台世代号，重建受控表单视图。 */
    public void bind(ApprovalElicitationCard card, long serverEpoch, NativeTheme t) {
        bind(card, serverEpoch, t, PresentationOverrides.NONE);
    }

    /** 绑定审批/Elicitation 卡片、当前后台世代号及守护说明/配置按钮文案覆写。 */
    public void bind(ApprovalElicitationCard card, long serverEpoch, NativeTheme t, PresentationOverrides nextOverrides) {
        if (t != null) this.theme = t;
        this.boundCard = card;
        this.overrides = nextOverrides == null ? PresentationOverrides.NONE : nextOverrides;
        this.currentServerEpoch = serverEpoch;
        if (card == null) {
            clearCard();
            return;
        }
        syncSensitiveState(card.containsSensitiveField());
        rebuild();
    }

    /** 通知后台世代号变更（如检测到引擎重启时立即刷新失效横幅与禁用态）。 */
    public void updateServerEpoch(long serverEpoch) {
        if (this.currentServerEpoch == serverEpoch) return;
        this.currentServerEpoch = serverEpoch;
        if (boundCard != null) rebuild();
    }

    public void applyTheme(NativeTheme t) {
        if (t == null) return;
        this.theme = t;
        if (boundCard != null) rebuild();
        else PageShellKit.applyCardChrome(this, t, cardBg, 14, 12);
    }

    public void clearCard() {
        boundCard = null;
        overrides = PresentationOverrides.NONE;
        slots.clear();
        validationErrTv = null;
        removeAllViews();
        setVisibility(GONE);
        syncSensitiveState(false);
    }

    /** 收集全部结构化表单字段的当前输入值。 */
    public Map<String, String> collectAnswers() {
        Map<String, String> out = new LinkedHashMap<>();
        for (FieldSlot slot : slots) {
            String key = slot.field.key();
            if (key.isEmpty()) continue;
            switch (slot.field.type()) {
                case TEXT, MULTILINE, NUMBER -> {
                    String val = slot.edit != null && slot.edit.getText() != null ? slot.edit.getText().toString().trim() : "";
                    out.put(key, val);
                }
                case BOOLEAN -> out.put(key, slot.boolCheck != null && slot.boolCheck.isChecked() ? "true" : "false");
                case SINGLE_SELECT, MULTI_SELECT -> out.put(key, slot.select != null ? slot.select.collectValue() : "");
            }
        }
        return out;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (boundCard != null) syncSensitiveState(boundCard.containsSensitiveField());
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        // #60356：绝不在此自动发送 decline；仅通知敏感窗体计数释放
        syncSensitiveState(false);
    }

    private void rebuild() {
        removeAllViews();
        slots.clear();
        validationErrTv = null;
        if (boundCard == null || theme == null) {
            setVisibility(GONE);
            return;
        }
        PageShellKit.applyCardChrome(this, theme, cardBg, 14, 12);
        setVisibility(VISIBLE);
        Context ctx = getContext();
        boolean expired = boundCard.isExpiredByRestart(currentServerEpoch);
        boolean enabled = shouldEnableActions(boundCard, currentServerEpoch);

        addHeaderRow(ctx);
        if (expired) {
            PageShellKit.BannerView expBanner = new PageShellKit.BannerView(ctx, theme, "err", NativeTheme.t("后台引擎已重启，该审批请求已失效，未执行任何改动。"));
            addView(expBanner, mlp(MP, WC, 0, theme.dp(8), 0, 0));
        }
        if (!boundCard.subtitle().isEmpty()) {
            TextView sub = makeTv(ctx, theme, 12.5f, false, theme.fgSub, false, boundCard.subtitle());
            addView(sub, mlp(MP, WC, 0, theme.dp(6), 0, 0));
        }
        if (!boundCard.command().isEmpty()) addCommandSection(ctx);
        if (!boundCard.highRiskTokens().isEmpty()) {
            PageShellKit.BannerView riskBanner = new PageShellKit.BannerView(ctx, theme, "warn", NativeTheme.f("检测到高危命令片段：{0}", String.join(", ", boundCard.highRiskTokens())));
            addView(riskBanner, mlp(MP, WC, 0, theme.dp(6), 0, 0));
        }
        if (!overrides.guardDescription().isEmpty()) {
            addView(new PageShellKit.BannerView(ctx, theme, "warn", overrides.guardDescription()), mlp(MP, WC, 0, theme.dp(6), 0, 0));
        }
        if (boundCard.diffPreview() != null) addDiffSection(ctx, boundCard.diffPreview());
        if (!boundCard.fields().isEmpty()) addFieldsSection(ctx, enabled);

        validationErrTv = makeTv(ctx, theme, 12f, false, theme.errColor, false, "");
        validationErrTv.setVisibility(GONE);
        addView(validationErrTv, mlp(MP, WC, 0, theme.dp(6), 0, 0));

        addActionButtons(ctx, enabled);
    }

    private void addHeaderRow(Context ctx) {
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        String heading = resolveHeading(boundCard);
        TextView titleTv = makeTv(ctx, theme, 14.5f, true, theme.fg, false, heading);
        header.addView(titleTv, new LayoutParams(0, WC, 1f));
        if (boundCard.humanCheckpoint()) {
            PageShellKit.StatusPill pill = new PageShellKit.StatusPill(
                ctx, theme, "warn", NativeTheme.t("人工强确认"), true
            );
            header.addView(pill, mlp(WC, WC, theme.dp(8), 0, 0, 0));
        }
        addView(header, new LayoutParams(MP, WC));
    }

    private void addCommandSection(Context ctx) {
        if (!boundCard.cwd().isEmpty()) {
            TextView cwdTv = makeTv(
                ctx, theme, 11.5f, false, theme.fgMuted, true,
                NativeTheme.f("工作目录：{0}", boundCard.cwd())
            );
            addView(cwdTv, mlp(MP, WC, 0, theme.dp(6), 0, 0));
        }
        TextView cmdTv = makeTv(ctx, theme, 12.5f, false, theme.fg, true, boundCard.command());
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.codeBg);
        bg.setCornerRadius(theme.dpF(8f));
        bg.setStroke(theme.borderPx(1f), theme.codeBorder);
        cmdTv.setBackground(bg);
        cmdTv.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        addView(cmdTv, mlp(MP, WC, 0, theme.dp(6), 0, 0));
    }

    private void addDiffSection(Context ctx, FileDiffPreview diff) {
        if (!diff.available()) {
            String msg = NativeTheme.t("当前审批未附带完整代码差异，允许将授权写入以下路径：");
            PageShellKit.BannerView warn = new PageShellKit.BannerView(ctx, theme, "warn", msg);
            addView(warn, mlp(MP, WC, 0, theme.dp(8), 0, 0));
            if (!diff.grantRoot().isEmpty()) {
                TextView rootTv = makeTv(ctx, theme, 12f, true, theme.fg, true, diff.grantRoot());
                addView(rootTv, mlp(MP, WC, 0, theme.dp(4), 0, 0));
            }
            FlowRow badges = new FlowRow(ctx, theme.dp(6), theme.dp(4));
            if (diff.outsideWorkspace()) {
                badges.addView(new PageShellKit.StatusPill(ctx, theme, "err", NativeTheme.t("工作区外路径"), false));
            }
            if (diff.sensitivePath()) {
                badges.addView(new PageShellKit.StatusPill(ctx, theme, "err", NativeTheme.t("敏感路径"), false));
            }
            if (diff.hasUncommittedGitChanges()) {
                badges.addView(new PageShellKit.StatusPill(ctx, theme, "warn", NativeTheme.t("含未提交变更"), false));
            }
            if (badges.getChildCount() > 0) {
                addView(badges, mlp(MP, WC, 0, theme.dp(6), 0, 0));
            }
            return;
        }
        TextView stats = makeTv(
            ctx, theme, 12f, true, theme.fgSub, true,
            NativeTheme.f("代码差异（+{0} / -{1}）", diff.addedLines(), diff.deletedLines())
        );
        addView(stats, mlp(MP, WC, 0, theme.dp(8), 0, 0));

        DiffSnippet snippet = truncateDiffPreview(diff.unifiedDiff(), DEFAULT_MAX_DIFF_LINES);
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setOverScrollMode(OVER_SCROLL_NEVER);
        hsv.setHorizontalScrollBarEnabled(false);
        GradientDrawable diffBg = new GradientDrawable();
        diffBg.setColor(theme.codeBg);
        diffBg.setCornerRadius(theme.dpF(8f));
        diffBg.setStroke(theme.borderPx(1f), theme.codeBorder);
        hsv.setBackground(diffBg);
        TextView diffTv = makeTv(ctx, theme, 11.5f, false, theme.fg, true, snippet.text());
        diffTv.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        hsv.addView(diffTv, new ViewGroup.LayoutParams(WC, WC));
        addView(hsv, mlp(MP, WC, 0, theme.dp(4), 0, 0));
        if (snippet.omittedLines() > 0) {
            TextView more = makeTv(
                ctx, theme, 11.5f, false, theme.fgMuted, false,
                NativeTheme.f("差异已截断，其余 {0} 行未展开", snippet.omittedLines())
            );
            addView(more, mlp(MP, WC, 0, theme.dp(4), 0, 0));
        }
    }

    private void addFieldsSection(Context ctx, boolean enabled) {
        ColorStateList tint = new ColorStateList(
            new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
            new int[] { theme.accent, theme.tokens.fg3Decor }
        );
        for (ElicitationField field : boundCard.fields()) {
            if (field == null) continue;
            FieldSlot slot = new FieldSlot(field);
            slots.add(slot);
            String labelText = field.required() ? (field.label() + " *") : field.label();
            TextView lbl = makeTv(ctx, theme, 12.5f, true, theme.fgSub, false, labelText);
            addView(lbl, mlp(MP, WC, 0, theme.dp(8), 0, theme.dp(4)));
            buildFieldControl(ctx, slot, enabled, tint);
        }
    }

    private void buildFieldControl(Context ctx, FieldSlot slot, boolean enabled, ColorStateList tint) {
        ElicitationField f = slot.field;
        switch (f.type()) {
            case TEXT, MULTILINE, NUMBER -> {
                EditText et = new EditText(ctx);
                et.setIncludeFontPadding(false);
                et.setHint(NativeTheme.t("请输入内容…"));
                et.setHintTextColor(theme.fgMuted);
                et.setTextColor(theme.fg);
                et.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));
                et.setTypeface(f.isEffectivelySensitive() ? theme.monoTypeface : theme.uiTypeface);
                if (f.type() == FieldType.MULTILINE) {
                    et.setSingleLine(false);
                    et.setMinLines(3);
                    et.setGravity(Gravity.TOP | Gravity.START);
                } else {
                    et.setSingleLine(true);
                }
                if (f.isEffectivelySensitive()) {
                    et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                } else if (f.type() == FieldType.NUMBER) {
                    et.setInputType(
                        InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED
                    );
                }
                if (!f.defaultValue().isEmpty()) et.setText(f.defaultValue());
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(SkinPageMetrics.inputBgColor(theme.tokens, theme.dark));
                bg.setCornerRadius(theme.dpF(8f));
                bg.setStroke(theme.borderPx(1f), theme.border);
                et.setBackground(bg);
                et.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
                et.setEnabled(enabled);
                FormControlsKit.applyAccentCursor(et, theme);
                slot.edit = et;
                addView(et, new LayoutParams(MP, WC));
            }
            case BOOLEAN -> {
                CheckBox cb = new CheckBox(ctx);
                cb.setText(UiCopy.enable());
                cb.setTextColor(theme.fg);
                cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
                cb.setTypeface(theme.uiTypeface);
                cb.setButtonTintList(tint);
                cb.setChecked("true".equalsIgnoreCase(f.defaultValue()));
                cb.setEnabled(enabled);
                slot.boolCheck = cb;
                addView(cb, new LayoutParams(WC, WC));
            }
            case SINGLE_SELECT, MULTI_SELECT -> slot.select = PermElicitationSelectHelper.buildSelectControl(
                ctx, theme, this, f, overrides.fieldExtra(f.key()), enabled
            );
        }
    }

    private void addActionButtons(Context ctx, boolean enabled) {
        FlowRow row = new FlowRow(ctx, theme.dp(8), theme.dp(6));
        String approveLabel = resolveApproveLabel(boundCard, overrides);
        TextView approveBtn = PageShellKit.StyledButton.makeButton(
            ctx, theme, approveLabel, "primary", true, () -> handleApproveClick(false)
        );
        approveBtn.setEnabled(enabled);
        approveBtn.setAlpha(enabled ? 1f : 0.45f);
        row.addView(approveBtn);

        if (shouldShowApproveForSession(boundCard, currentServerEpoch)) {
            TextView sessionBtn = PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("本会话允许"), "ghost", true, () -> handleApproveClick(true)
            );
            sessionBtn.setEnabled(enabled);
            sessionBtn.setAlpha(enabled ? 1f : 0.45f);
            row.addView(sessionBtn);
        }

        TextView declineBtn = PageShellKit.StyledButton.makeButton(
            ctx, theme, resolveDeclineLabel(overrides), "danger", true, () -> {
                if (boundCard != null && listener != null && shouldEnableActions(boundCard, currentServerEpoch)) {
                    listener.onDecline(boundCard.requestId());
                }
            }
        );
        declineBtn.setEnabled(enabled);
        declineBtn.setAlpha(enabled ? 1f : 0.45f);
        row.addView(declineBtn);

        addView(row, mlp(MP, WC, 0, theme.dp(10), 0, 0));
    }

    private void handleApproveClick(boolean forSession) {
        if (boundCard == null || !shouldEnableActions(boundCard, currentServerEpoch)) return;
        Map<String, String> answers = collectAnswers();
        List<String> missing = boundCard.findMissingRequiredLabels(answers);
        if (!missing.isEmpty()) {
            if (validationErrTv != null) {
                validationErrTv.setText(NativeTheme.f("请先填写必填项：{0}", String.join("、", missing)));
                validationErrTv.setVisibility(VISIBLE);
            }
            return;
        }
        if (validationErrTv != null) validationErrTv.setVisibility(GONE);
        if (listener != null) {
            boolean allowSession = forSession && shouldShowApproveForSession(boundCard, currentServerEpoch);
            listener.onApprove(boundCard.requestId(), answers, allowSession);
        }
    }

    private void syncSensitiveState(boolean next) {
        if (sensitiveNotified == next) return;
        sensitiveNotified = next;
        if (listener != null) listener.onSensitiveFormChanged(next);
    }

    // ── 纯 JVM 可测静态辅助方法 ──

    /** Diff 截断结果（保持 144Hz 渲染流畅）。 */
    public record DiffSnippet(String text, int omittedLines) {}

    public static int resolveCardFillColor(ThemeTokens tokens, boolean dark) {
        return tokens == null ? 0 : SkinPageMetrics.panelBgColor(tokens, dark);
    }

    public static String resolveHeading(ApprovalElicitationCard card) {
        if (card == null || card.title().isEmpty()) return NativeTheme.t("审批请求");
        String title = card.title();
        if (title.startsWith("MCP · ") || title.startsWith("mcp:")) {
            String rest = title.substring(title.startsWith("MCP · ") ? 6 : 4).trim();
            int slash = rest.indexOf('/');
            if (slash > 0 && "device".equalsIgnoreCase(rest.substring(0, slash).trim())) {
                String dev = PermCardStateHelper.displayDeviceToolName(rest.substring(slash + 1));
                if (!dev.isEmpty()) return dev;
            }
            if (!rest.isEmpty()) return NativeTheme.f("插件调用：{0}", rest);
        }
        return title;
    }

    public static String resolveApproveLabel(ApprovalElicitationCard card, PresentationOverrides ov) {
        if (ov != null && !ov.approveLabel().isEmpty()) return ov.approveLabel();
        boolean formOnly = card != null && !card.fields().isEmpty()
            && card.command().isEmpty() && card.diffPreview() == null;
        return formOnly ? NativeTheme.t("提交回答") : UiCopy.allow();
    }

    public static String resolveDeclineLabel(PresentationOverrides ov) {
        return (ov != null && !ov.declineLabel().isEmpty()) ? ov.declineLabel() : NativeTheme.t("拒绝");
    }

    public static boolean shouldEnableActions(ApprovalElicitationCard card, long currentServerEpoch) {
        return card != null && card.lifecycle() == ApprovalLifecycle.PENDING && !card.isExpiredByRestart(currentServerEpoch);
    }

    public static boolean shouldShowApproveForSession(ApprovalElicitationCard card, long currentServerEpoch) {
        if (card == null || !card.canApproveForSession(currentServerEpoch)) return false;
        if (card.diffPreview() != null && !card.diffPreview().available()) return false;
        return card.fields().isEmpty();
    }

    public static DiffSnippet truncateDiffPreview(String patch, int maxLines) {
        if (patch == null || patch.isEmpty()) return new DiffSnippet("", 0);
        int cap = Math.max(1, maxLines);
        String[] lines = patch.split("\\r?\\n", -1);
        if (lines.length <= cap) return new DiffSnippet(patch, 0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cap; i++) {
            if (i > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        return new DiffSnippet(sb.toString(), lines.length - cap);
    }

    private static TextView makeTv(
        Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono, String text
    ) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(mono ? t.monoTypeface : (bold ? t.uiBoldTypeface : t.uiTypeface));
        tv.setFontFeatureSettings(mono ? NativeFontLoader.MONO_FONT_FEATURE_SETTINGS : null);
        tv.setTextColor(col);
        tv.setText(text == null ? "" : text);
        return tv;
    }

    private static LayoutParams mlp(int w, int h, int ms, int mt, int me, int mb) {
        LayoutParams lp = new LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }
}
