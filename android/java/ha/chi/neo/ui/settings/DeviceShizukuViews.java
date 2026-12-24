package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsDeviceModels.PrivStatus;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.Locale;
import java.util.function.Consumer;

/** {@link DeviceShizukuCard} 的视图构建、主题样式应用与同包复用控件工厂。 */
final class DeviceShizukuViews {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    interface EventCallbacks {
        void onDescClick();
        void onSplitSettingsClick();
        void onPairSubmit();
        void onAutoToggle(boolean checked);
        void onAdbKeepaliveToggle(boolean checked);
        void onKeepaliveToggle(boolean on);
        void onNoaskHoursSelected(String id);
        void onNoaskToggle(boolean on);
    }

    final GradientDrawable cardBg = new GradientDrawable(), pairBoxBg = new GradientDrawable();
    final GradientDrawable codeBg = new GradientDrawable(), portBg = new GradientDrawable();
    final TextView titleTv, descTv, stateTv, setupTv, pairTitleTv, pairSubmitBtn, splitBtn, splitStateTv, adbKaStateTv, kaResultTv, naResultTv;
    final PageShellKit.StatusPill statusPill;
    final FlowRow actionsBar;
    final LinearLayout pairBox, splitBox, togglesBox;
    final DeviceShizukuAux.AuditPanel auditPanel;
    final View togglesDivider, autoDivider, adbKaDivider, kaDivider;
    final EditText pairCodeEdit, pairPortEdit;
    final FormControlsKit.SettingRow autoRow, adbKaRow, kaRow, naRow;
    final FormControlsKit.ToggleSwitch autoSwitch, adbKaSwitch, kaSwitch, naSwitch;
    final FormControlsKit.SegmentedBar naHoursSeg;
    private NativeTheme theme;
    private boolean codeFocused, portFocused;

    DeviceShizukuViews(
        LinearLayout hostCard,
        Context ctx,
        NativeTheme initialTheme,
        DeviceShizukuCard.Callbacks cardCb,
        EventCallbacks ev
    ) {
        this.theme = initialTheme;
        LinearLayout head = hRow(ctx);
        titleTv = makeTv(ctx, theme, 15f, true, theme.fg);
        statusPill = new PageShellKit.StatusPill(ctx, theme, "neutral", NativeTheme.t("查询中…"), true);
        head.addView(titleTv, new LinearLayout.LayoutParams(0, WC, 1f));
        head.addView(statusPill, lp(WC, WC, theme.dp(8), 0, 0, 0));
        hostCard.addView(head, new LinearLayout.LayoutParams(MP, WC));

        descTv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted);
        descTv.setLineSpacing(theme.dpF(2f), 1f);
        descTv.setClickable(true);
        descTv.setOnClickListener(v -> ev.onDescClick());
        hostCard.addView(descTv, lp(MP, WC, 0, theme.dp(6), 0, 0));

        stateTv = makeTv(ctx, theme, 13f, false, theme.fgSub);
        stateTv.setLineSpacing(theme.dpF(2f), 1f);
        hostCard.addView(stateTv, lp(MP, WC, 0, theme.dp(8), 0, 0));

        setupTv = makeTv(ctx, theme, 12.5f, false, theme.warnColor);
        setupTv.setLineSpacing(theme.dpF(2f), 1f);
        setupTv.setVisibility(View.GONE);
        hostCard.addView(setupTv, lp(MP, WC, 0, theme.dp(6), 0, 0));

        pairBox = vBox(ctx);
        pairBox.setVisibility(View.GONE);
        pairBox.setBackground(pairBoxBg);
        pairTitleTv = makeTv(ctx, theme, 12.5f, true, theme.fg);
        pairBox.addView(pairTitleTv, new LinearLayout.LayoutParams(MP, WC));

        splitBox = vBox(ctx);
        splitBox.setVisibility(View.GONE);
        splitBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, ev::onSplitSettingsClick);
        splitStateTv = makeTv(ctx, theme, 12f, false, theme.fgMuted);
        splitStateTv.setLineSpacing(theme.dpF(2f), 1f);
        splitBox.addView(splitBtn, lp(WC, WC, 0, theme.dp(6), 0, 0));
        splitBox.addView(splitStateTv, lp(MP, WC, 0, theme.dp(4), 0, 0));
        pairBox.addView(splitBox, new LinearLayout.LayoutParams(MP, WC));

        FlowRow pairInputs = new FlowRow(ctx, theme.dp(8), theme.dp(8));
        pairCodeEdit = makeNumInput(ctx, 6, codeBg, f -> { codeFocused = f; styleInputBg(this.theme, codeBg, f); }, ev::onPairSubmit);
        pairCodeEdit.setMinWidth(theme.dp(116));
        pairPortEdit = makeNumInput(ctx, 5, portBg, f -> { portFocused = f; styleInputBg(this.theme, portBg, f); }, ev::onPairSubmit);
        pairPortEdit.setMinWidth(theme.dp(116));
        pairSubmitBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "primary", true, ev::onPairSubmit);
        pairInputs.addView(pairCodeEdit, new ViewGroup.LayoutParams(WC, WC));
        pairInputs.addView(pairPortEdit, new ViewGroup.LayoutParams(WC, WC));
        pairInputs.addView(pairSubmitBtn, new ViewGroup.LayoutParams(WC, WC));
        pairBox.addView(pairInputs, lp(MP, WC, 0, theme.dp(8), 0, 0));
        hostCard.addView(pairBox, lp(MP, WC, 0, theme.dp(8), 0, 0));

        actionsBar = new FlowRow(ctx, theme.dp(8), theme.dp(8));
        hostCard.addView(actionsBar, lp(MP, WC, 0, theme.dp(10), 0, 0));

        auditPanel = new DeviceShizukuAux.AuditPanel(ctx, theme, cardCb);
        hostCard.addView(auditPanel, lp(MP, WC, 0, theme.dp(10), 0, 0));

        togglesBox = vBox(ctx);
        togglesBox.setVisibility(View.GONE);
        togglesDivider = makeDivider(ctx, theme);
        togglesBox.addView(togglesDivider, lp(MP, theme.borderPx(1f), 0, theme.dp(12), 0, 0));

        autoSwitch = new FormControlsKit.ToggleSwitch(ctx, theme);
        autoSwitch.setOnCheckedChange(ev::onAutoToggle);
        autoRow = new FormControlsKit.SettingRow(ctx, theme, "", "", autoSwitch);
        autoDivider = makeDivider(ctx, theme);
        togglesBox.addView(autoRow, new LinearLayout.LayoutParams(MP, WC));
        togglesBox.addView(autoDivider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));

        adbKaSwitch = new FormControlsKit.ToggleSwitch(ctx, theme);
        adbKaSwitch.setOnCheckedChange(ev::onAdbKeepaliveToggle);
        adbKaRow = new FormControlsKit.SettingRow(ctx, theme, "", "", adbKaSwitch);
        adbKaRow.setClampDescription(true);
        adbKaStateTv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted);
        adbKaStateTv.setVisibility(View.GONE);
        adbKaDivider = makeDivider(ctx, theme);
        togglesBox.addView(adbKaRow, new LinearLayout.LayoutParams(MP, WC));
        togglesBox.addView(adbKaStateTv, lp(MP, WC, 0, 0, 0, theme.dp(8)));
        togglesBox.addView(adbKaDivider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));

        kaSwitch = new FormControlsKit.ToggleSwitch(ctx, theme);
        kaSwitch.setOnCheckedChange(ev::onKeepaliveToggle);
        kaRow = new FormControlsKit.SettingRow(ctx, theme, "", "", kaSwitch);
        kaRow.setClampDescription(true);
        kaResultTv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted);
        kaResultTv.setVisibility(View.GONE);
        kaDivider = makeDivider(ctx, theme);
        togglesBox.addView(kaRow, new LinearLayout.LayoutParams(MP, WC));
        togglesBox.addView(kaResultTv, lp(MP, WC, 0, 0, 0, theme.dp(8)));
        togglesBox.addView(kaDivider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));

        LinearLayout naCtrl = vBox(ctx), naSwWrap = hRow(ctx);
        naSwWrap.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        naHoursSeg = new FormControlsKit.SegmentedBar(ctx, theme);
        naHoursSeg.setOnSelect(ev::onNoaskHoursSelected);
        naSwitch = new FormControlsKit.ToggleSwitch(ctx, theme);
        naSwitch.setOnCheckedChange(ev::onNoaskToggle);
        naSwWrap.addView(naSwitch, new LinearLayout.LayoutParams(WC, WC));
        naCtrl.addView(naHoursSeg, new LinearLayout.LayoutParams(WC, WC));
        naCtrl.addView(naSwWrap, lp(MP, WC, 0, theme.dp(8), 0, 0));
        naRow = new FormControlsKit.SettingRow(ctx, theme, "", "", naCtrl);
        naRow.setClampDescription(true);
        naResultTv = makeTv(ctx, theme, 12.5f, false, theme.fgMuted);
        naResultTv.setVisibility(View.GONE);
        togglesBox.addView(naRow, new LinearLayout.LayoutParams(MP, WC));
        togglesBox.addView(naResultTv, lp(MP, WC, 0, 0, 0, theme.dp(6)));
        hostCard.addView(togglesBox, new LinearLayout.LayoutParams(MP, WC));
    }

    void applyTheme(
        View hostCard,
        NativeTheme next,
        String stateKind,
        String setupKind,
        String kaResKind,
        String naResKind,
        boolean descExpanded
    ) {
        this.theme = next;
        PageShellKit.applyCardChrome(hostCard, next, cardBg, 14, 12);
        styleTv(titleTv, next, 15f, true, next.fg);
        statusPill.applyTheme(next);
        styleTv(descTv, next, 12.5f, false, next.fgMuted);
        descTv.setText(DeviceShizukuCardHelper.buildDescText(next));
        syncDescClamp(descExpanded);
        styleTv(stateTv, next, 13f, false, DeviceShizukuCardHelper.colorForKind(next, stateKind, next.fgSub));
        styleTv(setupTv, next, 12.5f, false, DeviceShizukuCardHelper.colorForKind(next, setupKind, next.warnColor));
        styleSubBox(pairBoxBg, next);
        pairBox.setPadding(next.dp(10), next.dp(10), next.dp(10), next.dp(10));
        styleTv(pairTitleTv, next, 12.5f, true, next.fg);
        styleEditText(pairCodeEdit, next, codeBg, codeFocused);
        styleEditText(pairPortEdit, next, portBg, portFocused);
        PageShellKit.StyledButton.styleButton(pairSubmitBtn, next, "primary", true);
        PageShellKit.StyledButton.styleButton(splitBtn, next, "ghost", true);
        styleTv(splitStateTv, next, 12f, false, next.fgMuted);
        auditPanel.applyTheme(next);
        for (View d : new View[] { togglesDivider, autoDivider, adbKaDivider, kaDivider }) {
            d.setBackgroundColor(next.divider);
            ViewGroup.LayoutParams p = d.getLayoutParams();
            if (p != null) p.height = next.borderPx(1f);
        }
        autoRow.applyTheme(next); autoSwitch.applyTheme(next);
        adbKaRow.applyTheme(next); adbKaSwitch.applyTheme(next);
        styleTv(adbKaStateTv, next, 12.5f, false, next.fgMuted);
        kaRow.applyTheme(next); kaSwitch.applyTheme(next);
        styleTv(kaResultTv, next, 12.5f, false, DeviceShizukuCardHelper.colorForKind(next, kaResKind, next.fgMuted));
        naRow.applyTheme(next); naHoursSeg.applyTheme(next); naSwitch.applyTheme(next);
        styleTv(naResultTv, next, 12.5f, false, DeviceShizukuCardHelper.colorForKind(next, naResKind, next.fgMuted));
    }

    void refreshTexts(boolean hasStatus, int noaskHours, boolean descExpanded) {
        titleTv.setText(NativeTheme.t("Shizuku（调试提权）"));
        descTv.setText(DeviceShizukuCardHelper.buildDescText(theme));
        syncDescClamp(descExpanded);
        if (!hasStatus) {
            statusPill.setStatus("neutral", NativeTheme.t("查询中…"));
            stateTv.setText(NativeTheme.t("查询中…"));
        }
        pairTitleTv.setText(NativeTheme.t("Shizuku 无线调试配对"));
        pairCodeEdit.setHint(NativeTheme.t("6 位配对码"));
        pairPortEdit.setHint(NativeTheme.t("端口（配对框里）"));
        pairSubmitBtn.setText(NativeTheme.t("配对"));
        splitBtn.setText(NativeTheme.t("分屏打开系统设置"));
        auditPanel.refreshTexts();
        autoRow.setTitle(DeviceShizukuCardHelper.autoRowTitle());
        adbKaRow.setTitle(NativeTheme.t("无线 ADB 保活"));
        adbKaRow.setDescription(NativeTheme.t("断开 Wi-Fi 或切换网络后仍自动重连并恢复 Shizuku（会开启本机无线 ADB 5555 端口并保持 USB 调试，关闭后自动清理）"));
        kaRow.setTitle(NativeTheme.t("后台保活增强"));
        kaRow.setDescription(NativeTheme.t("后台保活增强：放宽安卓的“幽灵进程”上限（防止并行编译时子进程被系统杀掉）、加入电池白名单、允许后台运行"));
        naRow.setTitle(NativeTheme.t("特权命令不再逐条确认"));
        naRow.setDescription(NativeTheme.t("特权命令不再逐条确认（风险自负）：限期内免弹窗直接执行 Shizuku 命令；涉及本应用与 Shizuku 自身仍尽量拦截，但无法拦住所有绕过写法。单会话放行可在确认框勾选"));
        naHoursSeg.setOptions(
            new String[] { "1", "4", "24", "72", "168" },
            new String[] { NativeTheme.t("1 小时"), NativeTheme.t("4 小时"), NativeTheme.t("1 天"), NativeTheme.t("3 天"), NativeTheme.t("7 天") }
        );
        naHoursSeg.setSelected(String.valueOf(noaskHours));
    }

    void syncDescClamp(boolean descExpanded) {
        descTv.setMaxLines(descExpanded ? Integer.MAX_VALUE : 2);
        descTv.setEllipsize(descExpanded ? null : TextUtils.TruncateAt.END);
    }

    void renderToggles(PrivStatus st, boolean autoBusy, boolean adbKaBusy, boolean kaBusy, boolean naBusy) {
        boolean showAuto = st.wireless() && st.paired();
        boolean ok = st.isOk();
        autoRow.setVisibility(showAuto ? View.VISIBLE : View.GONE);
        autoDivider.setVisibility(showAuto ? View.VISIBLE : View.GONE);
        autoSwitch.setChecked(st.autostart(), false);
        autoSwitch.setEnabled(!autoBusy);

        boolean showAdbKa = st.adbKeepaliveSupported();
        adbKaRow.setVisibility(showAdbKa ? View.VISIBLE : View.GONE);
        adbKaDivider.setVisibility(showAdbKa ? View.VISIBLE : View.GONE);
        if (showAdbKa) {
            boolean canEnable = st.adbKeepalive() || (st.wss() && st.paired());
            adbKaRow.setAlpha(canEnable ? 1f : 0.45f);
            if (!adbKaBusy) adbKaSwitch.setChecked(st.adbKeepalive(), false);
            adbKaSwitch.setEnabled(!adbKaBusy && canEnable);
            String kaKey = st.adbKeepalive() ? SettingsDeviceModels.adbKeepaliveStateLabelKey(st.adbKeepaliveState()) : "";
            adbKaStateTv.setText(kaKey.isEmpty() ? "" : NativeTheme.t(kaKey));
            adbKaStateTv.setTextColor(DeviceShizukuCardHelper.adbKeepaliveStateColor(theme, st.adbKeepaliveState()));
            adbKaStateTv.setVisibility(kaKey.isEmpty() ? View.GONE : View.VISIBLE);
        } else {
            adbKaStateTv.setVisibility(View.GONE);
        }

        kaRow.setAlpha(ok ? 1f : 0.45f);
        kaSwitch.setChecked(st.keepalive(), false);
        kaSwitch.setEnabled(ok && !kaBusy);
        naRow.setAlpha(ok ? 1f : 0.45f);
        naSwitch.setChecked(st.noask(), false);
        naSwitch.setEnabled(ok && !naBusy);
    }

    // ── Shared Static View Helpers ───────────────────────────────────────────
    static void styleSubBox(GradientDrawable gd, NativeTheme t) {
        SkinRules r = t.tokens.rules;
        gd.setColor(t.tokens.bg2);
        gd.setCornerRadius(t.dpF(10f));
        int sw = t.borderPx(r.isSoftTonal() ? 0f : 1f);
        gd.setStroke(sw, sw > 0 ? t.border : 0);
    }

    static EditText makeNumInput(Context ctx, int maxLen, GradientDrawable bg, Consumer<Boolean> onFocus, Runnable onDone) {
        EditText et = new EditText(ctx);
        et.setSingleLine(true); et.setIncludeFontPadding(false);
        et.setInputType(InputType.TYPE_CLASS_NUMBER); et.setImeOptions(EditorInfo.IME_ACTION_DONE);
        if (maxLen > 0) et.setFilters(new InputFilter[] { new InputFilter.LengthFilter(maxLen) });
        et.setBackground(bg);
        et.setOnFocusChangeListener((v, f) -> onFocus.accept(f));
        et.setOnEditorActionListener((v, act, ev) -> {
            if (act != EditorInfo.IME_ACTION_DONE) return false;
            onDone.run();
            return true;
        });
        return et;
    }

    static void styleInputBg(NativeTheme t, GradientDrawable bg, boolean focused) {
        SkinRules r = t.tokens.rules;
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(r.isSoftTonal() ? 12f : 9f));
        int sw = t.borderPx(focused ? 1.5f : (r.isSoftTonal() ? 0f : 1f));
        bg.setStroke(sw, sw > 0 ? (focused ? t.accent : t.border) : 0);
    }

    static void styleEditText(EditText et, NativeTheme t, GradientDrawable bg, boolean focused) {
        styleInputBg(t, bg, focused);
        et.setPadding(t.dp(10), t.dp(7), t.dp(10), t.dp(7));
        et.setTextColor(t.fg); et.setHintTextColor(t.fgMuted);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13.5f));
        et.setTypeface(t.uiTypeface);
        FormControlsKit.applyAccentCursor(et, t);
    }

    static Locale appLocale() {
        String c = NativeHostBridge.lang();
        Locale l = (c == null || c.isEmpty()) ? null : Locale.forLanguageTag(c);
        return (l == null || l.getLanguage().isEmpty()) ? Locale.getDefault() : l;
    }

    static View makeDivider(Context ctx, NativeTheme t) { View d = new View(ctx); d.setBackgroundColor(t.divider); return d; }
    static LinearLayout vBox(Context ctx) { LinearLayout l = new LinearLayout(ctx); l.setOrientation(LinearLayout.VERTICAL); return l; }
    static LinearLayout hRow(Context ctx) { LinearLayout l = new LinearLayout(ctx); l.setOrientation(LinearLayout.HORIZONTAL); l.setGravity(Gravity.CENTER_VERTICAL); return l; }

    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col);
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(col);
    }

    static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMarginStart(ms); p.topMargin = mt; p.setMarginEnd(me); p.bottomMargin = mb;
        return p;
    }
}
