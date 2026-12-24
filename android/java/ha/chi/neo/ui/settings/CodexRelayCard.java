package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.net.SettingsLoginClient;
import ha.chi.neo.ui.net.SettingsProviderClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.function.Consumer;

/**
 * Codnexture API Key 与自定义兼容接口（Responses / Chat Completions）配置卡片。
 * 按当前选中的 ProviderEntry 动态回显 baseUrl / wireApi / 已存 Key 提示 / 默认模型 / 更多模型，
 * 并对接 ProviderFetchModelsHelper 从上游 /v1/models 拉取真实模型清单。
 */
final class CodexRelayCard extends LinearLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context ctx;
    private final SettingsHost host;
    private final ProviderKeyCard.Callbacks bridge;
    private final Handler mainHandler;
    private final Consumer<Runnable> execIo;
    private final Consumer<String> onProviderMutated;
    private final GradientDrawable cardBg = new GradientDrawable(), labelInputBg = new GradientDrawable(),
        urlInputBg = new GradientDrawable(), keyInputBg = new GradientDrawable(), modelInputBg = new GradientDrawable(),
        ctxWinInputBg = new GradientDrawable(), extraInputBg = new GradientDrawable();
    private final TextView titleTv, hintTv, statusTv, saveBtn, testBtn, fetchBtn, useBtn, clearKeyBtn, deleteBtn, cancelNewBtn;
    private final EditText labelEt, baseUrlEt, apiKeyEt, defaultModelEt, ctxWinEt, extraModelsEt;
    private final FormControlsKit.SegmentedBar wireBar;

    private NativeTheme theme;
    private ProviderEntry currentProvider;
    private String currentProviderId = "codex-custom";
    private String selectedWireApi = SettingsLoginClient.WIRE_API_CHAT_COMPLETIONS;
    private FormControlsKit.GoldenDialog confirmDlg;
    private Runnable onCancelNew;
    private boolean creatingNew, busyOp, destroyed;
    private int cardGen;

    CodexRelayCard(
        Context ctx, NativeTheme t, SettingsHost host, ProviderKeyCard.Callbacks bridge,
        Handler mainHandler, Consumer<Runnable> execIo, Consumer<String> onProviderMutated
    ) {
        super(ctx);
        this.ctx = ctx; this.theme = t; this.host = host; this.bridge = bridge;
        this.mainHandler = mainHandler; this.execIo = execIo; this.onProviderMutated = onProviderMutated;
        setOrientation(VERTICAL);

        titleTv = ProviderLoginCard.makeTv(ctx, t, 14f, true, t.fg, false, NativeTheme.t("API Key 与自定义接口"));
        addView(titleTv, new LayoutParams(MP, WC));
        hintTv = ProviderLoginCard.makeTv(ctx, t, 12f, false, t.fgSub, false,
            NativeTheme.t("可选：留空接口地址使用 OpenAI 官方，或填写 OpenAI 兼容接口地址（支持 Chat 协议转译）"));
        addView(hintTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(4), 0, t.dp(8)));
        labelEt = addField(t, NativeTheme.t("接口名称（选填，如 DeepSeek、通义千问）"), false, false);
        labelEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        baseUrlEt = addField(t, NativeTheme.t("接口地址（可选，如 https://api.openai.com/v1）"), false, false);
        apiKeyEt = addField(t, NativeTheme.t("粘贴 API Key"), true, false);
        wireBar = new FormControlsKit.SegmentedBar(ctx, t);
        wireBar.setOptions(List.of(
            new FormControlsKit.SegmentedBar.Option(SettingsLoginClient.WIRE_API_RESPONSES, "Responses"),
            new FormControlsKit.SegmentedBar.Option(SettingsLoginClient.WIRE_API_CHAT_COMPLETIONS, "Chat")));
        wireBar.setSelected(selectedWireApi);
        wireBar.setOnSelect(v -> selectedWireApi = SettingsLoginClient.normalizeWireApi(v));
        addView(wireBar, ProviderLoginCard.mlp(MP, WC, 0, 0, 0, t.dp(8)));
        defaultModelEt = addField(t, NativeTheme.t("默认模型名（必填，如 gpt-4o）"), false, false);
        ctxWinEt = addField(t, NativeTheme.t("上下文上限（选填，如 128k、200k；留空按模型默认）"), false, false);
        extraModelsEt = addField(t, NativeTheme.t("更多模型（选填，每行一个；可空一格写窗口，如 o3-mini 200k）"), false, true);
        FlowRow actions = new FlowRow(ctx, t.dp(8), t.dp(6));
        saveBtn = PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("保存"), "primary", true, this::onSaveRelay);
        testBtn = PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("测试连接"), "ghost", true, this::onTestRelay);
        fetchBtn = PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("拉取模型"), "ghost", true, this::onFetchModels);
        useBtn = PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("使用这个接口"), "ghost", true, this::onUseRelay);
        clearKeyBtn = PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("清除 Key"), "danger", true, this::confirmClearKey);
        deleteBtn = PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("删除接口"), "danger", true, this::confirmDeleteProvider);
        cancelNewBtn = PageShellKit.StyledButton.makeButton(ctx, t, NativeTheme.t("取消"), "ghost", true, this::cancelNewDraft);
        useBtn.setVisibility(GONE); clearKeyBtn.setVisibility(GONE); deleteBtn.setVisibility(GONE); cancelNewBtn.setVisibility(GONE);
        for (TextView b : new TextView[] { saveBtn, testBtn, fetchBtn, useBtn, clearKeyBtn, deleteBtn, cancelNewBtn }) actions.addView(b);
        addView(actions, new LayoutParams(MP, WC));
        statusTv = ProviderLoginCard.makeTv(ctx, t, 12f, false, t.fgSub, false, "");
        statusTv.setVisibility(GONE);
        addView(statusTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(6), 0, 0));
        applyTheme(t);
    }

    boolean isCreatingNew() { return creatingNew; }

    void enterNewDraft(Runnable onCancel) {
        if (destroyed) return;
        cardGen++; setBusy(false);
        creatingNew = true; onCancelNew = onCancel;
        currentProvider = CodexRelayFormRules.draftProviderForNew(); currentProviderId = "";
        titleTv.setText(NativeTheme.t("新增兼容接口"));
        hintTv.setText(NativeTheme.t("填写 OpenAI 兼容接口地址与 API Key，可同时配置多个接口并随时切换"));
        labelEt.setVisibility(VISIBLE); labelEt.setText("");
        baseUrlEt.setVisibility(VISIBLE); baseUrlEt.setEnabled(true); baseUrlEt.setText("");
        apiKeyEt.setText(""); apiKeyEt.setHint(NativeTheme.t("粘贴 API Key"));
        defaultModelEt.setText(""); ctxWinEt.setVisibility(VISIBLE); ctxWinEt.setText(""); extraModelsEt.setText("");
        selectedWireApi = SettingsLoginClient.WIRE_API_CHAT_COMPLETIONS; wireBar.setSelected(selectedWireApi);
        saveBtn.setText(NativeTheme.t("保存并添加"));
        useBtn.setVisibility(GONE); clearKeyBtn.setVisibility(GONE); deleteBtn.setVisibility(GONE); cancelNewBtn.setVisibility(VISIBLE);
        showStatus("", theme.fgSub);
    }

    private void cancelNewDraft() {
        if (destroyed || busyOp || !creatingNew) return;
        creatingNew = false; Runnable cb = onCancelNew; onCancelNew = null;
        if (cb != null) cb.run();
    }

    void bind(ProviderEntry p, boolean resetForm) {
        if (destroyed || p == null) return;
        boolean changed = creatingNew || !p.id().equals(currentProviderId) || currentProvider == null;
        if (changed) { cardGen++; setBusy(false); }
        creatingNew = false; onCancelNew = null; currentProvider = p; currentProviderId = p.id();
        boolean en = ProviderLoginCard.isEn();
        titleTv.setText(p.localizedLabel(en));
        String h = p.localizedHint(en);
        hintTv.setText(h.isEmpty() ? NativeTheme.t("可选：留空接口地址使用 OpenAI 官方，或填写 OpenAI 兼容接口地址（支持 Chat 协议转译）") : h);
        apiKeyEt.setHint(p.hasKey()
            ? NativeTheme.f("已保存（…{0}），留空则不改", p.keyTail().isEmpty() ? "****" : p.keyTail())
            : NativeTheme.t("粘贴 API Key"));
        saveBtn.setText(NativeTheme.t("保存"));
        clearKeyBtn.setVisibility(p.hasKey() ? VISIBLE : GONE);
        deleteBtn.setVisibility(p.isDynamicCodexCustom() ? VISIBLE : GONE);
        cancelNewBtn.setVisibility(GONE);
        useBtn.setVisibility(canUseProvider(p) ? VISIBLE : GONE);
        labelEt.setVisibility(p.custom() ? VISIBLE : GONE);
        baseUrlEt.setVisibility(p.custom() ? VISIBLE : GONE); baseUrlEt.setEnabled(p.custom());
        ctxWinEt.setVisibility(p.custom() || !p.supportsLogin() ? VISIBLE : GONE);
        if (changed || resetForm) {
            labelEt.setText(CodexRelayFormRules.editableLabelFor(p));
            baseUrlEt.setText(p.baseUrl()); apiKeyEt.setText("");
            defaultModelEt.setText(p.defaultModel()); ctxWinEt.setText(p.contextWindowText());
            extraModelsEt.setText(p.extraModelsText());
            String wire = p.wireApi().isEmpty()
                ? ("codex-openai".equals(p.id()) ? SettingsLoginClient.WIRE_API_RESPONSES : SettingsLoginClient.WIRE_API_CHAT_COMPLETIONS)
                : SettingsLoginClient.normalizeWireApi(p.wireApi());
            selectedWireApi = wire; wireBar.setSelected(wire); showStatus("", theme.fgSub);
        }
    }

    void applyTheme(NativeTheme t) {
        if (t == null) return;
        theme = t;
        PageShellKit.applyCardChrome(this, t, cardBg, 14, 12);
        ProviderLoginCard.styleTv(titleTv, t, 14f, true, t.fg, false);
        ProviderLoginCard.styleTv(hintTv, t, 12f, false, t.fgSub, false);
        ProviderLoginCard.styleTv(statusTv, t, 12f, false, t.fgSub, false);
        CodexQuotaCardHelper.styleRelayInput(labelEt, labelInputBg, t, false);
        CodexQuotaCardHelper.styleRelayInput(baseUrlEt, urlInputBg, t, false);
        CodexQuotaCardHelper.styleRelayInput(apiKeyEt, keyInputBg, t, true);
        CodexQuotaCardHelper.styleRelayInput(defaultModelEt, modelInputBg, t, true);
        CodexQuotaCardHelper.styleRelayInput(ctxWinEt, ctxWinInputBg, t, true);
        CodexQuotaCardHelper.styleRelayInput(extraModelsEt, extraInputBg, t, true);
        wireBar.applyTheme(t);
        PageShellKit.StyledButton.styleButton(saveBtn, t, "primary", true);
        for (TextView b : new TextView[] { testBtn, fetchBtn, useBtn, cancelNewBtn }) PageShellKit.StyledButton.styleButton(b, t, "ghost", true);
        for (TextView b : new TextView[] { clearKeyBtn, deleteBtn }) PageShellKit.StyledButton.styleButton(b, t, "danger", true);
    }

    void syncCopy() {
        if (creatingNew) {
            titleTv.setText(NativeTheme.t("新增兼容接口"));
            hintTv.setText(NativeTheme.t("填写 OpenAI 兼容接口地址与 API Key，可同时配置多个接口并随时切换"));
            apiKeyEt.setHint(NativeTheme.t("粘贴 API Key"));
        } else if (currentProvider != null) { bind(currentProvider, false); } else {
            titleTv.setText(NativeTheme.t("API Key 与自定义接口"));
            hintTv.setText(NativeTheme.t("可选：留空接口地址使用 OpenAI 官方，或填写 OpenAI 兼容接口地址（支持 Chat 协议转译）"));
            apiKeyEt.setHint(NativeTheme.t("粘贴 API Key"));
        }
        labelEt.setHint(NativeTheme.t("接口名称（选填，如 DeepSeek、通义千问）"));
        baseUrlEt.setHint(NativeTheme.t("接口地址（可选，如 https://api.openai.com/v1）"));
        defaultModelEt.setHint(NativeTheme.t("默认模型名（必填，如 gpt-4o）"));
        ctxWinEt.setHint(NativeTheme.t("上下文上限（选填，如 128k、200k；留空按模型默认）"));
        extraModelsEt.setHint(NativeTheme.t("更多模型（选填，每行一个；可空一格写窗口，如 o3-mini 200k）"));
        saveBtn.setText(creatingNew ? NativeTheme.t("保存并添加") : NativeTheme.t("保存")); testBtn.setText(NativeTheme.t("测试连接"));
        fetchBtn.setText(NativeTheme.t("拉取模型")); useBtn.setText(NativeTheme.t("使用这个接口"));
        clearKeyBtn.setText(NativeTheme.t("清除 Key")); deleteBtn.setText(NativeTheme.t("删除接口"));
        cancelNewBtn.setText(NativeTheme.t("取消"));
    }

    void destroy() {
        destroyed = true;
        if (confirmDlg != null) {
            try { if (confirmDlg.isShowing()) confirmDlg.dismiss(); } catch (IllegalArgumentException ignored) { /* 窗口已销毁 */ }
            confirmDlg = null;
        }
    }

    private void onSaveRelay() { saveRelayThen(null); }

    private void saveRelayThen(Runnable afterSave) {
        if (destroyed || busyOp) return;
        final boolean isCreate = creatingNew;
        final String pid = isCreate ? "" : (currentProviderId.isEmpty() ? "codex-custom" : currentProviderId);
        final String baseUrl = resolveEffectiveBaseUrl(currentProvider, textOf(baseUrlEt));
        final String apiKey = textOf(apiKeyEt), defModel = textOf(defaultModelEt), wireApi = selectedWireApi;
        final String label = (isCreate || (currentProvider != null && currentProvider.custom())) ? textOf(labelEt) : null;
        CodexRelayFormRules.RelayPrecheckResult check = CodexRelayFormRules.precheckSaveInputs(
            currentProvider, baseUrl, apiKey, textOf(ctxWinEt), textOf(extraModelsEt), isCreate);
        if (!check.ok()) { notifyOutcome(check.errorMessage(), theme.errColor, true); return; }
        final int parsedWin = check.contextWindow();
        final boolean allowEmptyKey = !isCreate && currentProvider != null && currentProvider.hasKey()
            && (!currentProvider.custom() || sameEffectiveOrigin(currentProvider.baseUrl(), baseUrl));
        final int opGen = cardGen;
        setBusy(true);
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            SettingsLoginClient.OpResult res = SettingsLoginClient.saveApiKey(
                appCtx, pid, apiKey, baseUrl, wireApi, allowEmptyKey, defModel, check.extraPayload(), Integer.valueOf(parsedWin), label, isCreate);
            mainHandler.post(() -> {
                if (opGen == cardGen) setBusy(false);
                if (destroyed) return;
                boolean sameCard = opGen == cardGen && (isCreate ? creatingNew : (currentProvider != null && pid.equals(currentProviderId)));
                if (res.ok()) {
                    String savedId = res.providerId().isEmpty() ? pid : res.providerId();
                    if (sameCard) {
                        if (isCreate) { creatingNew = false; onCancelNew = null; currentProviderId = savedId; saveBtn.setText(NativeTheme.t("保存")); cancelNewBtn.setVisibility(GONE); }
                        apiKeyEt.setText("");
                        String savedBase = resolveSavedBaseUrl(currentProvider, baseUrl, res.baseUrl());
                        currentProvider = CodexRelayFormRules.withSavedConfig(
                            currentProvider, savedBase, !apiKey.isEmpty() || allowEmptyKey, wireApi, defModel, check.extraModels(), parsedWin, savedId, label);
                        if (currentProvider.custom() && !savedBase.equals(textOf(baseUrlEt))) baseUrlEt.setText(savedBase);
                        titleTv.setText(currentProvider.localizedLabel(ProviderLoginCard.isEn()));
                        apiKeyEt.setHint(currentProvider.hasKey()
                            ? NativeTheme.f("已保存（…{0}），留空则不改", currentProvider.keyTail().isEmpty() ? "****" : currentProvider.keyTail())
                            : NativeTheme.t("粘贴 API Key"));
                        clearKeyBtn.setVisibility(currentProvider.hasKey() ? VISIBLE : GONE);
                        deleteBtn.setVisibility(currentProvider.isDynamicCodexCustom() ? VISIBLE : GONE);
                        useBtn.setVisibility(canUseProvider(currentProvider) ? VISIBLE : GONE);
                        notifyOutcome(isCreate ? NativeTheme.t("已添加并保存") : NativeTheme.t("已保存"), theme.okColor, afterSave == null);
                    } else if (host != null) { host.toast(isCreate ? NativeTheme.t("已添加并保存") : NativeTheme.t("已保存")); }
                    if (onProviderMutated != null) onProviderMutated.accept(isCreate ? savedId : "");
                    if (sameCard && afterSave != null) afterSave.run();
                } else {
                    String err = res.error().isEmpty() ? NativeTheme.t("保存失败") : res.error();
                    if (sameCard) notifyOutcome(err, theme.errColor, true);
                    else if (host != null) host.toast(err);
                }
            });
        });
    }

    private void onTestRelay() {
        if (destroyed || busyOp) return;
        String effectiveUrl = resolveEffectiveBaseUrl(currentProvider, textOf(baseUrlEt));
        if (isUnsavedLoopback(effectiveUrl, creatingNew || currentProvider == null ? "" : currentProvider.baseUrl())) {
            confirmSaveLoopbackThen(this::runTestRelay);
            return;
        }
        runTestRelay();
    }

    private void runTestRelay() {
        if (destroyed || busyOp) return;
        final boolean isDraft = creatingNew;
        final String pid = isDraft ? "" : (currentProviderId.isEmpty() ? "codex-custom" : currentProviderId);
        final String baseUrl = resolveEffectiveBaseUrl(currentProvider, textOf(baseUrlEt));
        final String apiKey = textOf(apiKeyEt), wireApi = selectedWireApi;
        if (isDraft && (baseUrl.isEmpty() || apiKey.isEmpty())) { notifyOutcome(NativeTheme.t("请先填接口地址和 API Key"), theme.errColor, true); return; }
        final int opGen = cardGen;
        setBusy(true);
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            SettingsLoginClient.ConnectionTestResult res = SettingsLoginClient.testApiKey(appCtx, pid, apiKey, baseUrl, wireApi, isDraft);
            mainHandler.post(() -> {
                if (opGen == cardGen) setBusy(false);
                if (destroyed) return;
                boolean sameCard = opGen == cardGen && (isDraft ? creatingNew : (currentProvider != null && pid.equals(currentProviderId)));
                if (res.ok()) {
                    String msg = NativeTheme.f("连通正常（HTTP {0}，{1} ms）", res.upstreamStatus(), res.latencyMs());
                    if (sameCard) notifyOutcome(msg, theme.okColor, true);
                    else if (host != null) host.toast(msg);
                } else {
                    String err = !res.message().isEmpty() ? res.message()
                        : (res.error().isEmpty() ? NativeTheme.t("连通性测试失败") : res.error());
                    if (sameCard) notifyOutcome(err, theme.errColor, true);
                    else if (host != null) host.toast(err);
                }
            });
        });
    }

    static final String OPENAI_DEFAULT_BASE_URL = CodexRelayFormRules.OPENAI_DEFAULT_BASE_URL;
    static boolean canUseProvider(ProviderEntry p) { return CodexRelayFormRules.canUseProvider(p); }
    static String resolveEffectiveBaseUrl(ProviderEntry p, String rawInput) { return CodexRelayFormRules.resolveEffectiveBaseUrl(p, rawInput); }
    static String resolveSavedBaseUrl(ProviderEntry p, String sentBaseUrl, String serverBaseUrl) { return CodexRelayFormRules.resolveSavedBaseUrl(p, sentBaseUrl, serverBaseUrl); }
    static boolean sameEffectiveOrigin(String prevBase, String nextBase) { return CodexRelayFormRules.sameEffectiveOrigin(prevBase, nextBase); }
    static String precheckMissingKeyError(ProviderEntry p, String rawBaseUrl, String apiKey) { return CodexRelayFormRules.precheckMissingKeyError(p, rawBaseUrl, apiKey); }
    static String resolveFetchBaseUrl(String providerId, String rawBaseUrl) { return CodexRelayFormRules.resolveFetchBaseUrl(providerId, rawBaseUrl); }
    static int parseContextWindowInput(String raw) { return CodexRelayFormRules.parseContextWindowInput(raw); }
    static CodexRelayFormRules.ExtraModelsResult parseExtraModelsInput(String raw) { return CodexRelayFormRules.parseExtraModels(raw); }
    static ProviderEntry resolveFetchProvider(ProviderEntry p) { return CodexRelayFormRules.resolveFetchProvider(p); }
    static boolean isUnsavedLoopback(String rawUrl, String savedBaseUrl) { return CodexRelayFormRules.isUnsavedLoopback(rawUrl, savedBaseUrl); }

    private void showConfirm(String title, String body, String okLabel, String okVariant, Runnable onOk) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(ctx, theme, title, 420);
        TextView msg = ProviderLoginCard.makeTv(ctx, theme, 14f, false, theme.fgSub, false, body);
        msg.setLineSpacing(theme.dpF(3f), 1f);
        dlg.body().addView(msg, new LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(okLabel, okVariant, () -> { dlg.dismiss(); onOk.run(); });
        confirmDlg = dlg;
        dlg.setOnDismiss(() -> { if (confirmDlg == dlg) confirmDlg = null; });
        if (bridge != null) bridge.trackDialog(dlg);
        dlg.show();
    }

    private void confirmSaveLoopbackThen(Runnable next) {
        String effUrl = resolveEffectiveBaseUrl(currentProvider, textOf(baseUrlEt));
        CodexRelayFormRules.RelayPrecheckResult check = CodexRelayFormRules.precheckSaveInputs(
            currentProvider, effUrl, textOf(apiKeyEt), textOf(ctxWinEt), textOf(extraModelsEt), creatingNew);
        if (!check.ok()) { notifyOutcome(check.errorMessage(), theme.errColor, true); return; }
        showConfirm(NativeTheme.t("保存"), NativeTheme.t("本机地址需先保存后再探测，立即保存并继续？"),
            NativeTheme.t("保存并继续"), "primary", () -> saveRelayThen(next));
    }
    private void onFetchModels() {
        if (destroyed || busyOp || currentProvider == null || bridge == null) return;
        String resolvedUrl = resolveFetchBaseUrl(currentProvider.id(), resolveEffectiveBaseUrl(currentProvider, textOf(baseUrlEt)));
        if (isUnsavedLoopback(resolvedUrl, currentProvider.baseUrl())) { confirmSaveLoopbackThen(this::runFetchModels); return; }
        runFetchModels();
    }
    private void runFetchModels() {
        if (destroyed || busyOp || currentProvider == null || bridge == null) return;
        final int opGen = cardGen;
        EditText effectiveUrlEt = baseUrlEt;
        String resolvedUrl = resolveFetchBaseUrl(currentProvider.id(), resolveEffectiveBaseUrl(currentProvider, textOf(baseUrlEt)));
        if (!resolvedUrl.equals(textOf(baseUrlEt))) { effectiveUrlEt = new EditText(ctx); effectiveUrlEt.setText(resolvedUrl); }
        ProviderFetchModelsHelper.fetchAndPick(ctx, theme, host, bridge, resolveFetchProvider(currentProvider),
            effectiveUrlEt, apiKeyEt, defaultModelEt, ctxWinEt, extraModelsEt, () -> destroyed || opGen != cardGen,
            () -> busyOp, b -> { if (opGen == cardGen) setBusy(b); }, mainHandler);
    }
    private void onUseRelay() {
        if (destroyed || busyOp || !canUseProvider(currentProvider) || bridge == null) return;
        bridge.onUseProvider(currentProvider);
    }
    private void confirmClearKey() {
        if (destroyed || busyOp || currentProvider == null || !currentProvider.hasKey()) return;
        showConfirm(NativeTheme.t("清除 Key"),
            NativeTheme.f("确定清除 {0} 已保存的 API Key？", currentProvider.localizedLabel(ProviderLoginCard.isEn())),
            NativeTheme.t("清除 Key"), "danger", this::performClearKey);
    }

    private void performClearKey() {
        if (destroyed || busyOp) return;
        final String pid = currentProviderId.isEmpty() ? "codex-custom" : currentProviderId;
        final int opGen = cardGen;
        setBusy(true);
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            SettingsLoginClient.OpResult res = SettingsLoginClient.clearApiKey(appCtx, pid);
            mainHandler.post(() -> {
                if (opGen == cardGen) setBusy(false);
                if (destroyed) return;
                boolean sameCard = opGen == cardGen && currentProvider != null && pid.equals(currentProviderId);
                if (res.ok()) {
                    if (sameCard) {
                        apiKeyEt.setText("");
                        currentProvider = CodexRelayFormRules.withClearedKey(currentProvider);
                        apiKeyEt.setHint(NativeTheme.t("粘贴 API Key"));
                        clearKeyBtn.setVisibility(GONE);
                        useBtn.setVisibility(canUseProvider(currentProvider) ? VISIBLE : GONE);
                        notifyOutcome(NativeTheme.t("已清除"), theme.okColor, true);
                    } else if (host != null) {
                        host.toast(NativeTheme.t("已清除"));
                    }
                    if (onProviderMutated != null) onProviderMutated.accept("");
                } else {
                    String err = res.error().isEmpty() ? NativeTheme.t("清除失败") : res.error();
                    if (sameCard) notifyOutcome(err, theme.errColor, true);
                    else if (host != null) host.toast(err);
                }
            });
        });
    }

    private void confirmDeleteProvider() {
        if (destroyed || busyOp || creatingNew || currentProvider == null || !currentProvider.isDynamicCodexCustom()) return;
        showConfirm(NativeTheme.t("删除接口"),
            NativeTheme.f("确定删除兼容接口「{0}」？将同步清除其配置与 API Key。", currentProvider.localizedLabel(ProviderLoginCard.isEn())),
            NativeTheme.t("删除接口"), "danger", this::performDeleteProvider);
    }

    private void performDeleteProvider() {
        if (destroyed || busyOp || creatingNew || currentProvider == null || !currentProvider.isDynamicCodexCustom()) return;
        final String pid = currentProvider.id(); final int opGen = cardGen; setBusy(true);
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            SettingsProviderClient.OpResult res = SettingsProviderClient.deleteProvider(appCtx, pid);
            mainHandler.post(() -> {
                if (opGen == cardGen) setBusy(false);
                if (destroyed) return;
                boolean sameCard = opGen == cardGen && !creatingNew && currentProvider != null && pid.equals(currentProviderId);
                if (res.ok()) {
                    if (host != null) host.toast(NativeTheme.t("已删除"));
                    if (onProviderMutated != null) onProviderMutated.accept("");
                } else {
                    String err = res.error().isEmpty() ? NativeTheme.t("删除失败") : res.error();
                    if (sameCard) notifyOutcome(err, theme.errColor, true);
                    else if (host != null) host.toast(err);
                }
            });
        });
    }

    private void notifyOutcome(String msg, int color, boolean toast) { showStatus(msg, color); if (toast && host != null) host.toast(msg); }

    private void setBusy(boolean busy) {
        busyOp = busy;
        for (TextView btn : new TextView[] { saveBtn, testBtn, fetchBtn, useBtn, clearKeyBtn, deleteBtn, cancelNewBtn }) {
            btn.setEnabled(!busy); btn.setAlpha(busy ? 0.5f : 1f);
        }
    }

    private void showStatus(String msg, int color) {
        statusTv.setText(msg); statusTv.setTextColor(color);
        statusTv.setVisibility(msg == null || msg.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private EditText addField(NativeTheme t, String hint, boolean secret, boolean multiLine) {
        EditText et = CodexQuotaCardHelper.makeRelayInput(ctx, hint, secret, multiLine);
        addView(et, ProviderLoginCard.mlp(MP, WC, 0, 0, 0, t.dp(8)));
        return et;
    }

    private static String textOf(EditText et) { return et == null || et.getText() == null ? "" : et.getText().toString().trim(); }
}
