package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ProviderKeyFormRules;
import ha.chi.neo.ui.model.SettingsProviderModels.BillingSummary;
import ha.chi.neo.ui.model.SettingsProviderModels.KeyFormDraft;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.model.SettingsProviderModels.SavePayloadResult;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.SettingsProviderClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.Locale;
import java.util.Map;

/**
 * API Key 与自定义端点配置卡（官方 Gemini Key、自定义 Gemini 端点、OpenAI 兼容接口）。
 * 内置 KeyFormDraft 提交快照防竞态保护、连通性测试、二次确认清 Key 与今日用量/账单摘要。
 */
public final class ProviderKeyCard extends LinearLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    public interface Callbacks {
        void onUseProvider(ProviderEntry provider);
        void onProviderSaved(String providerId, boolean thenTest, boolean forceTest);
        void onProviderMutatedBackground(String providerId);
        boolean isPaneVisible(int visitToken);
        int currentVisitToken();
        void execIo(Runnable task);
        void trackDialog(FormControlsKit.GoldenDialog dialog);
    }

    private final SettingsHost host;
    private final Callbacks cb;
    private final GradientDrawable cardBg = new GradientDrawable(), tplBg = new GradientDrawable();
    private final TextView titleTv, resultTv, infoTv, keyUrlBtn, tplToggleTv, tplCodeTv, tplWarnTv;
    private final TextView maxConcLblTv, inlineLblTv, billTitleTv, billRefreshBtn, billUsageBtn, billValueTv;
    private final PageShellKit.BannerView plainHttpBanner;
    private final ProviderLoginCard.FlowRow metaRow, actionsRow, billActsRow;
    private final LinearLayout maxConcRow, inlineRow, tplBox, tplContent, billBox;
    private final EditText baseUrlEt, defaultModelEt, fastModelEt, modelsUrlEt, ctxWinEt, extraModelsEt, maxConcEt, apiKeyEt;
    private final FormControlsKit.ToggleSwitch inlineSwitch;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private NativeTheme theme; private ProviderEntry provider; private BillingSummary lastBilling; private TextView useBtn;
    private String lastBillErr = "", busyProviderId = ""; private boolean tplOpen, billLoading, useBusy, destroyed; private int testSeq, billSeq;

    public ProviderKeyCard(Context ctx, NativeTheme t, SettingsHost host, Callbacks cb) {
        super(ctx);
        setOrientation(VERTICAL); setClipChildren(false); setClipToPadding(false);
        this.theme = t; this.host = host; this.cb = cb;
        titleTv = ProviderLoginCard.makeTv(ctx, t, 13f, true, t.fgSub, false, ""); addView(titleTv, new LayoutParams(MP, WC));
        metaRow = new ProviderLoginCard.FlowRow(ctx, t.dp(6), t.dp(4)); addView(metaRow, ProviderLoginCard.mlp(MP, WC, 0, t.dp(4), 0, 0));
        plainHttpBanner = new PageShellKit.BannerView(ctx, t, "warn", ""); plainHttpBanner.setVisibility(GONE); addView(plainHttpBanner, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));

        baseUrlEt = addField(ctx, t, false, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        defaultModelEt = addField(ctx, t, false, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        fastModelEt = addField(ctx, t, false, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        modelsUrlEt = addField(ctx, t, false, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ctxWinEt = addField(ctx, t, false, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        extraModelsEt = addField(ctx, t, true, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        maxConcRow = ProviderLoginCard.hBox(ctx);
        maxConcLblTv = ProviderLoginCard.makeTv(ctx, t, 12.5f, false, t.fgSub, false, "");
        maxConcEt = ProviderLoginCard.styledInput(ctx, t, "", true, false); maxConcEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        maxConcRow.addView(maxConcLblTv, new LayoutParams(0, WC, 1f));
        maxConcRow.addView(maxConcEt, ProviderLoginCard.mlp(t.dp(84), WC, t.dp(10), 0, 0, 0));
        addView(maxConcRow, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));
        apiKeyEt = addField(ctx, t, false, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        inlineSwitch = new FormControlsKit.ToggleSwitch(ctx, t); inlineLblTv = ProviderLoginCard.makeTv(ctx, t, 12.5f, false, t.fgSub, false, "");
        inlineRow = makeSwitchRow(ctx, t, inlineSwitch, inlineLblTv); addView(inlineRow, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));
        actionsRow = new ProviderLoginCard.FlowRow(ctx, t.dp(6), t.dp(6)); addView(actionsRow, ProviderLoginCard.mlp(MP, WC, 0, t.dp(10), 0, 0));
        resultTv = ProviderLoginCard.makeTv(ctx, t, 13f, false, t.fgSub, false, ""); resultTv.setVisibility(GONE); addView(resultTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(6), 0, 0));
        infoTv = ProviderLoginCard.makeTv(ctx, t, 12f, false, t.fgMuted, false, ""); addView(infoTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));
        keyUrlBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, () -> {
            if (host != null && provider != null && !provider.keyUrl().isEmpty()) {
                host.openExternalUrl(provider.keyUrl());
            }
        });
        keyUrlBtn.setVisibility(GONE); addView(keyUrlBtn, ProviderLoginCard.mlp(WC, WC, 0, t.dp(6), 0, 0));

        tplBox = new LinearLayout(ctx); tplBox.setOrientation(VERTICAL); tplBox.setVisibility(GONE);
        tplToggleTv = ProviderLoginCard.makeTv(ctx, t, 12.5f, true, t.fgSub, false, ""); tplToggleTv.setClickable(true); tplToggleTv.setFocusable(true);
        tplToggleTv.setOnClickListener(v -> { tplOpen = !tplOpen; syncTemplate(); }); tplBox.addView(tplToggleTv, new LayoutParams(MP, WC));
        tplContent = new LinearLayout(ctx); tplContent.setOrientation(VERTICAL); tplContent.setVisibility(GONE);
        tplCodeTv = ProviderLoginCard.makeTv(ctx, t, 12f, false, t.fg, true, "");
        tplCodeTv.setBackground(tplBg);
        tplContent.addView(tplCodeTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(6), 0, 0));
        tplWarnTv = ProviderLoginCard.makeTv(ctx, t, 11.5f, false, t.fgMuted, false, ""); tplContent.addView(tplWarnTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(4), 0, 0));
        tplBox.addView(tplContent, new LayoutParams(MP, WC)); addView(tplBox, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));

        billBox = new LinearLayout(ctx); billBox.setOrientation(VERTICAL); billBox.setVisibility(GONE);
        View billDiv = new View(ctx); billDiv.setBackgroundColor(t.divider); billBox.addView(billDiv, ProviderLoginCard.mlp(MP, t.borderPx(1f), 0, t.dp(10), 0, t.dp(8)));
        billTitleTv = ProviderLoginCard.makeTv(ctx, t, 12.5f, true, t.fgSub, false, ""); billBox.addView(billTitleTv, new LayoutParams(MP, WC));
        billActsRow = new ProviderLoginCard.FlowRow(ctx, t.dp(6), t.dp(6));
        billRefreshBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, () -> loadBilling(true)); billActsRow.addView(billRefreshBtn);
        billUsageBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, () -> { if (host != null) host.openPage("usage", ""); }); billActsRow.addView(billUsageBtn);
        billBox.addView(billActsRow, ProviderLoginCard.mlp(MP, WC, 0, t.dp(6), 0, 0));
        billValueTv = ProviderLoginCard.makeTv(ctx, t, 13.5f, true, t.fg, true, "—"); billBox.addView(billValueTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(6), 0, 0));
        addView(billBox, new LayoutParams(MP, WC));
        applyTheme(t);
    }

    public void bind(ProviderEntry p, boolean forceResetForm) {
        if (destroyed || p == null) return;
        boolean changed = provider == null || !provider.id().equals(p.id());
        provider = p;
        if (changed) {
            testSeq++; billSeq++; lastBilling = null; lastBillErr = ""; tplOpen = false;
            billLoading = false; billRefreshBtn.setEnabled(true); billRefreshBtn.setText(NativeTheme.t("刷新"));
            resultTv.setVisibility(GONE); resultTv.setText("");
        }
        if (changed || forceResetForm) populateFields(p);
        syncChromeAndCopy();
        if (p.supportsBilling()) {
            billBox.setVisibility(VISIBLE);
            if (changed || forceResetForm || lastBilling == null) loadBilling(false);
            else paintBilling();
        } else {
            billBox.setVisibility(GONE);
        }
    }

    public void refreshBilling(boolean force) { if (!destroyed && provider != null && provider.supportsBilling()) loadBilling(force); }
    public void runTestConnection() { if (!destroyed && provider != null) testAndShow(provider.id()); }
    public void setUseProviderBusy(boolean b) { useBusy = b; syncActionEnabled(); }
    public void syncCopy() { if (provider != null) { syncChromeAndCopy(); paintBilling(); } }
    public void destroy() { destroyed = true; testSeq++; billSeq++; mainHandler.removeCallbacksAndMessages(null); }

    public void applyTheme(NativeTheme t) {
        if (t == null) return;
        theme = t;
        PageShellKit.applyCardChrome(this, t, cardBg, 12, 12);
        ProviderLoginCard.styleTv(titleTv, t, 13f, true, t.fgSub, false);
        ProviderLoginCard.styleTv(resultTv, t, 13f, false, t.fgSub, false);
        ProviderLoginCard.styleTv(infoTv, t, 12f, false, t.fgMuted, false); infoTv.setLineSpacing(t.dpF(2f), 1f);
        ProviderLoginCard.styleTv(maxConcLblTv, t, 12.5f, false, t.fgSub, false);
        ProviderLoginCard.styleTv(inlineLblTv, t, 12.5f, false, t.fgSub, false);
        ProviderLoginCard.styleTv(tplToggleTv, t, 12.5f, true, t.fgSub, false);
        ProviderLoginCard.styleTv(tplCodeTv, t, 12f, false, t.fg, true); tplCodeTv.setPadding(t.dp(9), t.dp(7), t.dp(9), t.dp(7));
        ProviderLoginCard.styleTv(tplWarnTv, t, 11.5f, false, t.fgMuted, false);
        ProviderLoginCard.styleTv(billTitleTv, t, 12.5f, true, t.fgSub, false);
        ProviderLoginCard.styleTv(billValueTv, t, 13.5f, true, t.fg, true);
        tplBg.setColor(t.tokens.bg3); tplBg.setCornerRadius(t.dpF(8f));
        for (EditText et : new EditText[] { baseUrlEt, defaultModelEt, fastModelEt, modelsUrlEt, ctxWinEt, extraModelsEt, maxConcEt, apiKeyEt }) {
            ProviderLoginCard.styleInput(et, t, true);
        }
        plainHttpBanner.applyTheme(t); inlineSwitch.applyTheme(t);
        metaRow.setGaps(t.dp(6), t.dp(4)); actionsRow.setGaps(t.dp(6), t.dp(6)); billActsRow.setGaps(t.dp(6), t.dp(6));
        PageShellKit.StyledButton.styleButton(keyUrlBtn, t, "ghost", true);
        PageShellKit.StyledButton.styleButton(billRefreshBtn, t, "ghost", true);
        PageShellKit.StyledButton.styleButton(billUsageBtn, t, "ghost", true);
        if (billBox.getChildCount() > 0) billBox.getChildAt(0).setBackgroundColor(t.divider);
        if (provider != null) { syncChromeAndCopy(); paintBilling(); }
    }

    private void populateFields(ProviderEntry p) {
        KeyFormDraft d = KeyFormDraft.fromProvider(p);
        baseUrlEt.setText(d.baseUrl()); defaultModelEt.setText(d.defaultModel()); fastModelEt.setText(d.fastModel());
        modelsUrlEt.setText(d.modelsUrl()); ctxWinEt.setText(d.contextWindowText()); extraModelsEt.setText(d.extraModelsText());
        maxConcEt.setText(d.maxConcurrencyText()); apiKeyEt.setText("");
        inlineSwitch.setChecked(d.inlineImages(), false);
    }

    private void syncChromeAndCopy() {
        ProviderEntry p = provider;
        if (p == null) return;
        boolean en = ProviderLoginCard.isEn(), custom = p.custom(), openAi = p.isOpenAi();
        titleTv.setText(p.localizedLabel(en));
        metaRow.removeAllViews();
        if (!p.protocol().isEmpty()) metaRow.addView(new PageShellKit.StatusPill(getContext(), theme, "neutral", p.protocol(), false));
        if (!p.authStyle().isEmpty()) metaRow.addView(new PageShellKit.StatusPill(getContext(), theme, "neutral", p.authStyle(), false));
        metaRow.setVisibility(metaRow.getChildCount() > 0 ? VISIBLE : GONE);

        plainHttpBanner.setBanner("warn", NativeTheme.t("这个地址是明文 http，密钥和对话内容会不加密地发到对方机器上；能用 https 就换成 https。"));
        plainHttpBanner.setVisibility(p.plainHttp() ? VISIBLE : GONE);

        baseUrlEt.setVisibility(custom ? VISIBLE : GONE);
        defaultModelEt.setVisibility(custom ? VISIBLE : GONE);
        fastModelEt.setVisibility(custom && !openAi ? VISIBLE : GONE);
        modelsUrlEt.setVisibility(custom && !openAi ? VISIBLE : GONE);
        ctxWinEt.setVisibility(custom ? VISIBLE : GONE);
        extraModelsEt.setVisibility(custom ? VISIBLE : GONE);
        maxConcRow.setVisibility(ProviderKeyFormRules.isMaxConcurrencyWritable(p) ? VISIBLE : GONE);
        inlineRow.setVisibility(custom ? VISIBLE : GONE);

        baseUrlEt.setHint(openAi
            ? NativeTheme.t("OpenAI 兼容接口地址，如 https://api.openai.com/v1，或本机中转桥 http://127.0.0.1:8787/v1")
            : (NativeTheme.t("端点地址，如") + " https://generativelanguage.googleapis.com"));
        defaultModelEt.setHint(openAi
            ? NativeTheme.t("默认模型名（必填，如 gpt-4o）")
            : NativeTheme.t("默认模型名（必填，如 gemini-3.8-flash）"));
        fastModelEt.setHint(NativeTheme.t("快模型名（选填，子代理用；留空同上）"));
        modelsUrlEt.setHint(NativeTheme.t("模型清单地址（选填；Gemini 端点会自动探测 /v1beta/models）"));
        ctxWinEt.setHint(NativeTheme.t("上下文窗口（选填，token 数，如 1m；不知道就留空）"));
        extraModelsEt.setHint(openAi
            ? NativeTheme.t("更多模型（选填，每行一个；可空一格写窗口，如 o3-mini 200k）")
            : NativeTheme.t("更多模型（选填，每行一个；名字后面可空一格写窗口，如 gemini-4-neon 1m）"));
        String concRange = ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MIN
            + "–" + ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MAX;
        maxConcLblTv.setText(NativeTheme.t("并行会话上限") + " (" + concRange + ")");
        maxConcEt.setHint(concRange);
        apiKeyEt.setHint(p.hasKey() ? NativeTheme.f("已保存（…{0}），留空则不改", p.keyTail()) : NativeTheme.t("粘贴 API Key"));

        inlineLblTv.setText(NativeTheme.t("图片随消息一起发（兼容）：模型看不懂附图时勾选，附图会直接作为多模态块随消息发送。"));

        rebuildActions(p);
        syncInfoAndTemplate(p, en);
        billTitleTv.setText(NativeTheme.t("额度与消费"));
        billRefreshBtn.setText(NativeTheme.t(billLoading ? "刷新中…" : "刷新"));
        billUsageBtn.setText(NativeTheme.t("在用量页查看"));
    }

    private void rebuildActions(ProviderEntry p) {
        Context ctx = getContext(); useBtn = null; actionsRow.removeAllViews();
        actionsRow.addView(PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("保存"), "primary", true, () -> handleSaveOrTest(true)));
        actionsRow.addView(PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("测试"), "ghost", true, () -> handleSaveOrTest(false)));
        if (p.isOpenAi()) {
            actionsRow.addView(PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("拉取模型"), "ghost", true,
                () -> ProviderFetchModelsHelper.fetchAndPick(getContext(), theme, host, cb, p, baseUrlEt, apiKeyEt, defaultModelEt, ctxWinEt, extraModelsEt,
                    () -> destroyed || provider == null || !p.id().equals(provider.id()), this::isCurrentBusy, b -> setCardBusy(p.id(), b), mainHandler)));
        }
        if (p.hasKey()) actionsRow.addView(PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("清除 Key"), "danger", true, this::confirmClearKey));
        if (p.active()) actionsRow.addView(new PageShellKit.StatusPill(ctx, theme, "ok", NativeTheme.t("● 正在使用"), false));
        else {
            useBtn = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("使用这个接口"), "ghost", true, () -> { if (!useBusy && !isCurrentBusy()) cb.onUseProvider(p); });
            actionsRow.addView(useBtn);
        }
        syncActionEnabled();
    }

    private boolean isCurrentBusy() { return provider != null && busyProviderId.equals(provider.id()); }
    private void setCardBusy(String pid, boolean busy) { if (busy) busyProviderId = pid; else if (pid.equals(busyProviderId)) busyProviderId = ""; syncActionEnabled(); }

    private void syncActionEnabled() {
        boolean cardBusy = isCurrentBusy();
        for (int i = 0; i < actionsRow.getChildCount(); i++) {
            View c = actionsRow.getChildAt(i); if (c instanceof PageShellKit.StatusPill) continue;
            boolean dis = cardBusy || (c == useBtn && useBusy); c.setEnabled(!dis); c.setAlpha(dis ? 0.5f : 1f);
        }
    }

    private void syncInfoAndTemplate(ProviderEntry p, boolean en) {
        String advice = NativeTheme.t("建议在服务商后台设置额度上限；若怀疑泄漏请及时轮换 Key。");
        if (p.custom()) {
            String desc = p.isOpenAi()
                ? NativeTheme.t("通过网关内置的 Gemini→OpenAI 适配层连接 OpenAI Chat Completions 兼容接口。agy 只拿到本机一次性密钥，上游 Key 不出网关。")
                : NativeTheme.t("通过 <code>GOOGLE_GEMINI_BASE_URL</code> + <code>GEMINI_API_KEY</code> 驱动官方 <code>agy</code> CLI。");
            infoTv.setText(FormControlsKit.RichInlineText.parse(theme, desc + "<br>" + FormControlsKit.RichInlineText.escape(advice)));
            keyUrlBtn.setVisibility(GONE);
            tplBox.setVisibility(VISIBLE);
            syncTemplate();
        } else {
            StringBuilder mk = new StringBuilder();
            mk.append(FormControlsKit.RichInlineText.escape(NativeTheme.t("端点"))).append(" <code>").append(FormControlsKit.RichInlineText.escape(p.baseUrl())).append("</code>");
            if (!p.defaultModel().isEmpty()) {
                mk.append(" · ").append(FormControlsKit.RichInlineText.escape(NativeTheme.t("默认模型"))).append(" <code>").append(FormControlsKit.RichInlineText.escape(p.defaultModel())).append("</code>");
            }
            String h = p.localizedHint(en);
            if (h.isEmpty()) h = NativeTheme.t("Key 只存在本机应用私有目录，仅按需提供给 Antigravity CLI 连接对应端点。");
            mk.append("<br>").append(FormControlsKit.RichInlineText.escape(h)).append("<br>").append(FormControlsKit.RichInlineText.escape(advice));
            infoTv.setText(FormControlsKit.RichInlineText.parse(theme, mk.toString()));
            if (!p.keyUrl().isEmpty()) { keyUrlBtn.setText(NativeTheme.t("去官网创建 Key ↗")); keyUrlBtn.setVisibility(VISIBLE); }
            else keyUrlBtn.setVisibility(GONE);
            tplBox.setVisibility(GONE);
        }
    }

    private void syncTemplate() {
        if (provider == null || !provider.custom()) return;
        tplToggleTv.setText((tplOpen ? "▾ " : "▸ ") + NativeTheme.t("示例模板（请替换为实际服务地址）"));
        tplContent.setVisibility(tplOpen ? VISIBLE : GONE);
        tplCodeTv.setText(provider.isOpenAi()
            ? "Base URL: https://api.openai.com/v1\nModel: gpt-4o\nContext window: 128k (optional)\nExtra models: o3-mini 200k\n              deepseek-reasoner 128k"
            : "Base URL: https://proxy.example.com\nDefault model: gemini-3.8-flash\nModels URL: https://proxy.example.com/v1beta/models (optional)\nContext window: 1m");
        tplWarnTv.setText(NativeTheme.t("第三方调用由你自行配置，对方可见 Key、代码与对话，请仅使用可信服务。"));
    }

    private KeyFormDraft captureDraft() {
        String pid = provider == null ? "" : provider.id();
        return new KeyFormDraft(
            pid, txt(apiKeyEt), txt(baseUrlEt), txt(defaultModelEt), txt(fastModelEt),
            txt(modelsUrlEt), txt(ctxWinEt), txt(extraModelsEt), inlineSwitch.isChecked(), txt(maxConcEt)
        );
    }

    private void handleSaveOrTest(boolean isSaveAction) {
        if (isCurrentBusy() || destroyed || provider == null) return;
        final ProviderEntry p = provider;
        final String pid = p.id();
        final KeyFormDraft submitted = captureDraft();
        if (!submitted.needsSave(p, isSaveAction)) { testAndShow(pid); return; }

        SavePayloadResult payload = submitted.buildSavePayload(p, isSaveAction);
        if (!payload.ok()) {
            if (host != null) host.toast(formatPayloadError(payload));
            return;
        }
        final Map<String, Object> body = payload.body();

        busyProviderId = pid; syncActionEnabled();
        final int visit = cb.currentVisitToken();
        final Context appCtx = getContext().getApplicationContext();
        cb.execIo(() -> {
            SettingsProviderClient.SaveProviderResult res = SettingsProviderClient.saveProvider(appCtx, body);
            mainHandler.post(() -> {
                if (pid.equals(busyProviderId)) busyProviderId = "";
                syncActionEnabled(); if (destroyed) return;
                if (!res.ok()) { if (host != null) host.toast(res.error().isEmpty() ? NativeTheme.t("保存失败") : res.error()); return; }
                String msg = res.keyCleared() ? NativeTheme.t("换了主机，旧 Key 已清掉，请重新填")
                    : (!res.warning().isEmpty() ? (NativeTheme.t("已保存") + " · " + NativeTheme.t(res.warning())) : NativeTheme.t("已保存"));
                if (host != null) { host.toast(msg); host.onDataMutated("/api/providers/save"); }
                boolean sameCard = provider != null && pid.equals(provider.id()) && cb.isPaneVisible(visit);
                boolean draftChanged = !sameCard || captureDraft().hasChangedSince(submitted);
                if (draftChanged) { cb.onProviderMutatedBackground(pid); return; }
                apiKeyEt.setText(""); cb.onProviderSaved(pid, !res.keyCleared(), !isSaveAction);
            });
        });
    }

    private static String formatPayloadError(SavePayloadResult payload) {
        String err = payload.errorMessage();
        if (ProviderKeyFormRules.ERR_EXTRA_LINE_INVALID.equals(err)) {
            return NativeTheme.f("更多模型第 {0} 行看不懂：写成「模型名」或「模型名 窗口」，窗口如 256k、1m", payload.badExtraLine());
        }
        if (ProviderKeyFormRules.ERR_BAD_MAX_CONCURRENCY.equals(err)) {
            return NativeTheme.f("并发上限需为 {0} 到 {1} 之间的整数",
                ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MIN, ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MAX);
        }
        return NativeTheme.t(err);
    }

    private void confirmClearKey() {
        if (isCurrentBusy() || destroyed || provider == null) return;
        final ProviderEntry p = provider;
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(getContext(), theme, NativeTheme.t("清除 Key"), 420);
        TextView msg = ProviderLoginCard.makeTv(getContext(), theme, 14f, false, theme.fgSub, false, NativeTheme.f("清除 {0} 的 Key？", p.localizedLabel(ProviderLoginCard.isEn())));
        msg.setLineSpacing(theme.dpF(3f), 1f); dlg.body().addView(msg, new LayoutParams(MP, WC));
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("清除 Key"), "danger", () -> { dlg.dismiss(); performClearKey(p.id()); });
        cb.trackDialog(dlg); dlg.show();
    }

    private void performClearKey(String pid) {
        if (pid.equals(busyProviderId) || destroyed) return;
        busyProviderId = pid; syncActionEnabled();
        final int visit = cb.currentVisitToken(); final Context appCtx = getContext().getApplicationContext();
        cb.execIo(() -> {
            SettingsProviderClient.SaveProviderResult res = SettingsProviderClient.clearProviderKey(appCtx, pid);
            mainHandler.post(() -> {
                if (pid.equals(busyProviderId)) busyProviderId = "";
                syncActionEnabled(); if (destroyed) return;
                if (!res.ok()) { if (host != null) host.toast(res.error()); return; }
                if (host != null) { host.toast(NativeTheme.t("已清除")); host.onDataMutated("/api/providers/save"); }
                if (provider != null && pid.equals(provider.id()) && cb.isPaneVisible(visit)) {
                    apiKeyEt.setText(""); cb.onProviderSaved(pid, false, false);
                } else cb.onProviderMutatedBackground(pid);
            });
        });
    }

    private void testAndShow(String pid) {
        if (destroyed || provider == null || !pid.equals(provider.id())) return;
        final int my = ++testSeq, visit = cb.currentVisitToken();
        final Context appCtx = getContext().getApplicationContext();
        resultTv.setVisibility(VISIBLE); resultTv.setTextColor(theme.fgSub); resultTv.setText(NativeTheme.t("测试中…"));
        cb.execIo(() -> {
            SettingsProviderClient.TestProviderResult res = SettingsProviderClient.testProvider(appCtx, pid);
            mainHandler.post(() -> {
                if (destroyed || my != testSeq || provider == null || !pid.equals(provider.id()) || !cb.isPaneVisible(visit)) return;
                resultTv.setVisibility(VISIBLE);
                resultTv.setTextColor(res.ok() ? theme.okColor : theme.errColor);
                String detail = !res.message().isEmpty() ? res.message() : res.error();
                resultTv.setText((res.ok() ? "✓ " : "✗ ") + detail);
            });
        });
    }

    private void loadBilling(boolean force) {
        if (destroyed || provider == null || !provider.supportsBilling()) return;
        final String pid = provider.id(); final int seq = ++billSeq, visit = cb.currentVisitToken();
        final Context appCtx = getContext().getApplicationContext();
        billLoading = true; billRefreshBtn.setEnabled(false); billRefreshBtn.setText(NativeTheme.t("刷新中…"));
        if (lastBilling == null && lastBillErr.isEmpty()) billValueTv.setText(NativeTheme.t("读取中…"));
        cb.execIo(() -> {
            SettingsProviderClient.BillingResult res = SettingsProviderClient.fetchBilling(appCtx, pid, force);
            mainHandler.post(() -> {
                if (destroyed || seq != billSeq) return;
                billLoading = false; billRefreshBtn.setEnabled(true); billRefreshBtn.setText(NativeTheme.t("刷新"));
                if (provider == null || !pid.equals(provider.id()) || !cb.isPaneVisible(visit)) return;
                if (res.ok() && res.summary() != null) { lastBilling = res.summary(); lastBillErr = ""; }
                else lastBillErr = res.error().isEmpty() ? "?" : res.error();
                paintBilling();
            });
        });
    }

    private void paintBilling() {
        if (provider == null || !provider.supportsBilling()) { billBox.setVisibility(GONE); return; }
        billBox.setVisibility(VISIBLE);
        if (!lastBillErr.isEmpty() && lastBilling == null) { billValueTv.setTextColor(theme.fgMuted); billValueTv.setText(NativeTheme.f("查询失败：{0}", lastBillErr)); return; }
        if (lastBilling == null) { billValueTv.setTextColor(theme.fgMuted); billValueTv.setText(NativeTheme.t("读取中…")); return; }
        billValueTv.setTextColor(theme.fg);
        StringBuilder sb = new StringBuilder(NativeTheme.f("今日 {0} tokens", UsageModels.formatCompactCount(lastBilling.todayTokens())));
        if (lastBilling.balance() >= 0.0) sb.append(" · ").append(formatMoney(lastBilling.balance(), lastBilling.currency()));
        else if (lastBilling.todayCost() >= 0.0) sb.append(" · ").append(formatMoney(lastBilling.todayCost(), lastBilling.currency()));
        billValueTv.setText(sb.toString());
    }

    private EditText addField(Context ctx, NativeTheme t, boolean multi, int inputType) {
        EditText et = ProviderLoginCard.styledInput(ctx, t, "", true, multi);
        et.setInputType(inputType); addView(et, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0)); return et;
    }

    private static LinearLayout makeSwitchRow(Context ctx, NativeTheme t, FormControlsKit.ToggleSwitch sw, TextView lbl) {
        LinearLayout row = new LinearLayout(ctx); row.setOrientation(HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(sw, ProviderLoginCard.mlp(WC, WC, 0, 0, t.dp(10), 0));
        row.addView(lbl, new LayoutParams(0, WC, 1f));
        return row;
    }

    private static String txt(EditText et) { return et.getText() == null ? "" : et.getText().toString(); }
    private static String formatMoney(double v, String cur) { return (cur.isEmpty() ? "" : (cur + " ")) + String.format(Locale.US, Math.abs(v) < 1.0 ? "%.4f" : "%.2f", v); }
}
