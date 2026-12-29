package ha.chi.neo.ui.settings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.ui.model.ProviderCardFoldState;
import ha.chi.neo.ui.model.SettingsProviderModels.AutoCompactMath;
import ha.chi.neo.ui.model.SettingsProviderModels.LoginStatus;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.model.SettingsProviderModels.ProvidersData;
import ha.chi.neo.ui.net.SettingsProviderClient;
import ha.chi.neo.ui.net.SettingsProviderClient.ModelOption;
import ha.chi.neo.ui.net.SettingsProviderClient.ModelsCatalog;
import ha.chi.neo.ui.net.SettingsProviderClient.ProviderSettingsSnapshot;
import ha.chi.neo.ui.settings.CodexQuotaCardHelper.PickOpt;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** 原生「设置 → 接口与型号」分类面板（catId = "provider"）。 */
public final class ProviderSettingsPane extends FrameLayout implements SettingsCatPane {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private final SettingsHost host; private final ScrollView scrollView; private final PageShellKit.PageWrap pageWrap;
    private final PageShellKit.SectionHeader sectionHeader; private final PageShellKit.CardList providerHeadCard, modelCard;
    private final FormControlsKit.SettingRow providerRow, provShowRow, modelRow, effortRow, titleModelRow;
    private final ProviderEngineSwitchHelper.PickerButton providerBtn, modelBtn, titleModelBtn; private final TextView provMoreBtn;
    private final FrameLayout provCardHost; private final ProviderLoginCard loginCard; private final ProviderKeyCard keyCard;
    private final ProviderEngineSwitchHelper codexHelper;
    private final FormControlsKit.ToggleSwitch provShowSwitch; private final FormControlsKit.SegmentedBar effortBar;
    private final AutoCompactSliderView acSlider; private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> daemon("hachineo-set-prov", r));
    private final ExecutorService saveIo = Executors.newSingleThreadExecutor(r -> daemon("hachineo-set-prov-save", r));
    private final Map<String, Integer> saveGens = new LinkedHashMap<>(); private Set<String> hiddenDraft;
    private NativeTheme theme; private ProvidersData providersData = ProvidersData.EMPTY;
    private ModelsCatalog modelsCatalog = ModelsCatalog.EMPTY; private ProviderSettingsSnapshot settings = ProviderSettingsSnapshot.EMPTY;
    private String provViewId = "", migratedFromShown = "", provErr = "", modelsErr = "";
    private final ProviderCardFoldState foldState = new ProviderCardFoldState();
    private PopupWindow activePopup; private FormControlsKit.GoldenDialog activeDialog;
    private int activeVisit, providersSeq, modelsSeq, settingsSeq, saveGen, savePending;
    private boolean visible, paused, settingsLoaded, switchingProvider; private volatile boolean destroyed;
    public ProviderSettingsPane(Context ctx, NativeTheme t, SettingsHost host) {
        super(ctx); this.theme = t; this.host = host;
        scrollView = new ScrollView(ctx); scrollView.setOverScrollMode(OVER_SCROLL_NEVER); scrollView.setClipToPadding(false);
        pageWrap = new PageShellKit.PageWrap(ctx, t, SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        scrollView.addView(pageWrap, new FrameLayout.LayoutParams(MP, WC)); addView(scrollView, new LayoutParams(MP, MP));
        LinearLayout body = pageWrap.content();
        sectionHeader = new PageShellKit.SectionHeader(ctx, t, "ic_plug", 0, "", null); body.addView(sectionHeader);
        providerHeadCard = new PageShellKit.CardList(ctx, t); LinearLayout provCtrl = ProviderLoginCard.hBox(ctx);
        providerBtn = new ProviderEngineSwitchHelper.PickerButton(ctx, t, v -> openProviderPicker());
        provMoreBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, this::onProvMoreClicked);
        provCtrl.addView(providerBtn, new LinearLayout.LayoutParams(WC, WC, 1f)); provCtrl.addView(provMoreBtn, ProviderLoginCard.mlp(WC, WC, t.dp(6), 0, 0, 0));
        providerRow = new FormControlsKit.SettingRow(ctx, t, "", "", provCtrl); providerHeadCard.addRow(providerRow);
        body.addView(providerHeadCard, ProviderLoginCard.mlp(MP, WC, 0, 0, 0, t.dp(10)));
        CardBridge bridge = new CardBridge();
        codexHelper = new ProviderEngineSwitchHelper(ctx, t, host, bridge, mainHandler, this::execIo, this::onCodexProviderMutated);
        if (codexHelper.isCodexActive()) body.addView(codexHelper.view(), ProviderLoginCard.mlp(MP, WC, 0, 0, 0, t.dp(12)));
        provCardHost = new FrameLayout(ctx); provCardHost.setClipChildren(false); provCardHost.setClipToPadding(false); provCardHost.setVisibility(GONE);
        loginCard = new ProviderLoginCard(ctx, t, host, bridge); keyCard = new ProviderKeyCard(ctx, t, host, bridge);
        loginCard.setVisibility(GONE); keyCard.setVisibility(GONE);
        provCardHost.addView(loginCard, new FrameLayout.LayoutParams(MP, WC)); provCardHost.addView(keyCard, new FrameLayout.LayoutParams(MP, WC));
        body.addView(provCardHost, ProviderLoginCard.mlp(MP, WC, 0, 0, 0, t.dp(12)));
        modelCard = new PageShellKit.CardList(ctx, t);
        provShowSwitch = new FormControlsKit.ToggleSwitch(ctx, t); provShowSwitch.setOnCheckedChange(this::onProvShowToggled);
        provShowRow = new FormControlsKit.SettingRow(ctx, t, "", "", provShowSwitch); provShowRow.setClampDescription(true); modelCard.addRow(provShowRow);
        modelBtn = new ProviderEngineSwitchHelper.PickerButton(ctx, t, v -> openModelPicker());
        modelRow = new FormControlsKit.SettingRow(ctx, t, "", "", modelBtn); modelRow.setClampDescription(true); modelCard.addRow(modelRow);
        effortBar = new FormControlsKit.SegmentedBar(ctx, t);
        effortBar.setOnSelect(lv -> saveSettingsPatch("effort", mapOf("effort", ProviderEngineSwitchHelper.resolveCodexEffort(lv, modelsCatalog.effectiveCurrentId(),
            CodexQuotaCardHelper.resolveSupportedEfforts(codexHelper.isCodexActive(), modelsCatalog, ""), host != null ? host::toast : null)),
            this::paintEffort, this::paintEffort));
        effortRow = new FormControlsKit.SettingRow(ctx, t, "", "", effortBar); effortRow.setClampDescription(true); modelCard.addRow(effortRow);
        titleModelBtn = new ProviderEngineSwitchHelper.PickerButton(ctx, t, v -> openTitleModelPicker());
        titleModelRow = new FormControlsKit.SettingRow(ctx, t, "", "", titleModelBtn); titleModelRow.setClampDescription(true); modelCard.addRow(titleModelRow);
        acSlider = new AutoCompactSliderView(ctx, t); acSlider.setCommitListener(this::onAutoCompactCommitted);
        modelCard.addRow(acSlider); body.addView(modelCard, new LinearLayout.LayoutParams(MP, WC));
        syncStaticCopy(); applyTheme(t);
    }
    @Override public String catId() { return "provider"; }
    @Override public View asView() { return this; }
    @Override public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return; visible = true; paused = false; activeVisit = visitToken;
        loadAll(false); if (loginCard.getVisibility() == VISIBLE) loginCard.resumePollingIfPending(); codexHelper.onEnter();
    }
    @Override public void onLeave() { visible = false; paused = false; acSlider.clearInputFocus(); loginCard.pausePolling(); codexHelper.onLeave(); dismissOverlays(); }
    @Override public void onPause() { paused = true; loginCard.pausePolling(); codexHelper.onPause(); }
    @Override public void onResume(int visitToken) {
        paused = false; activeVisit = visitToken;
        if (!visible || destroyed || !isCatVisible(visitToken)) return;
        loadAll(false); if (loginCard.getVisibility() == VISIBLE) loginCard.resumePollingIfPending(); codexHelper.onResume();
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility); codexHelper.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) loginCard.pausePolling();
        else if (visible && !paused && !destroyed && isCatVisible(activeVisit) && loginCard.getVisibility() == VISIBLE) loginCard.resumePollingIfPending();
    }
    @Override public void onQuotaSignal() {
        if (!visible || paused || destroyed) return;
        if (codexHelper.isCodexActive()) { codexHelper.onQuotaSignal(); return; }
        ProviderEntry p = viewedProvider(); if (p == null) return;
        if (p.supportsLogin()) loginCard.refreshQuota(false); else if (p.supportsBilling()) keyCard.refreshBilling(false);
    }
    @Override public boolean onBackPressed() {
        if (activePopup != null && activePopup.isShowing()) { dismissPopup(); return true; }
        if (activeDialog != null && activeDialog.isShowing()) { dismissDialog(); return true; }
        if (codexHelper.isCreatingCustom()) { exitAddCustomProvider(); return true; }
        return false;
    }
    @Override public void applyTheme(NativeTheme next) {
        if (next == null) return; theme = next;
        setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        pageWrap.applyTheme(next); sectionHeader.applyTheme(next); providerHeadCard.applyTheme(next); modelCard.applyTheme(next);
        providerRow.applyTheme(next); provShowRow.applyTheme(next); modelRow.applyTheme(next); effortRow.applyTheme(next); titleModelRow.applyTheme(next);
        providerBtn.applyTheme(next); modelBtn.applyTheme(next); titleModelBtn.applyTheme(next);
        PageShellKit.StyledButton.styleButton(provMoreBtn, next, "ghost", true);
        provShowSwitch.applyTheme(next); effortBar.applyTheme(next); acSlider.applyTheme(next);
        loginCard.applyTheme(next); keyCard.applyTheme(next); codexHelper.applyTheme(next);
    }
    @Override public void onLanguageChanged() {
        if (destroyed) return; syncStaticCopy(); paintProviderHeader(); paintProvShow(); paintModels(false); paintEffort(); paintTitleModel();
        acSlider.syncCopy(); loginCard.syncCopy(); keyCard.syncCopy(); codexHelper.syncCopy();
    }
    @Override public void destroy() {
        destroyed = true; visible = false; loginCard.destroy(); keyCard.destroy(); codexHelper.destroy();
        dismissOverlays(); mainHandler.removeCallbacksAndMessages(null); io.shutdownNow(); saveIo.shutdownNow();
    }
    private void syncStaticCopy() {
        sectionHeader.setTitle(NativeTheme.t("接口与型号")); provShowRow.setTitle(NativeTheme.t("在模型选单里显示"));
        provShowRow.setDescription(NativeTheme.t("关闭后从输入栏模型选单隐藏，保留配置与密钥"));
        effortRow.setTitle(NativeTheme.isCodex() ? NativeTheme.t("推理力度（reasoning_effort）") : NativeTheme.t("思考强度（thought_level）"));
        effortRow.setDescription(NativeTheme.t("档位越高思考越久。这是默认值；单个会话在输入栏下面另选"));
        titleModelRow.setTitle(NativeTheme.t("自动起名")); titleModelRow.setDescription(NativeTheme.t("首轮回复后自动生成会话标题（消耗少量 token，可指定轻量模型）"));
    }
    private void loadAll(boolean refreshModels) { loadSettings(); loadProviders(false, false, false); loadModels(refreshModels, false); }
    private void loadSettings() {
        if (destroyed) return; final int seq = ++settingsSeq, visit = activeVisit, genAtStart = saveGen;
        final boolean busyAtStart = savePending > 0; final Context appCtx = getContext().getApplicationContext();
        execIo(() -> { SettingsProviderClient.SettingsResult res = SettingsProviderClient.fetchProviderSettings(appCtx); mainHandler.post(() -> {
            if (destroyed || seq != settingsSeq || !isCatVisible(visit) || busyAtStart || genAtStart != saveGen || !res.ok() || res.settings() == null) return;
            settings = res.settings(); settingsLoaded = true; paintProvShow(); paintEffort(); paintTitleModel();
            if (modelsErr.isEmpty()) paintModels(false); else bindAutoCompact(false);
        }); });
    }
    private void loadProviders(boolean forceResetKeyForm, boolean thenTest, boolean forceTest) {
        if (destroyed) return;
        final int seq = ++providersSeq, visit = activeVisit; final Context appCtx = getContext().getApplicationContext();
        if (providersData.providers().isEmpty()) { providerRow.setTitle(NativeTheme.t("接口")); providerRow.setDescription(NativeTheme.t("正在读取…")); }
        execIo(() -> { SettingsProviderClient.ProvidersResult res = SettingsProviderClient.fetchProviders(appCtx); mainHandler.post(() -> {
            if (destroyed || seq != providersSeq || !isCatVisible(visit)) return;
            if (!res.ok() || res.data() == null) { provErr = res.error().isEmpty() ? "?" : res.error(); paintProviderHeader(); return; }
            provErr = ""; providersData = res.data();
            ProviderEntry active = providersData.activeEntry(); String mig = providersData.migratedFrom();
            if (!mig.isEmpty() && !mig.equals(migratedFromShown) && host != null) {
                migratedFromShown = mig;
                String nm = active != null ? active.localizedLabel(ProviderLoginCard.isEn()) : providersData.activeId();
                host.toast("local".equals(mig) ? NativeTheme.f("端侧小模型已下线，已自动切回 {0}。", nm)
                    : NativeTheme.f("检测到旧接口（{0}）已下线，已自动切回 {1}。", mig, nm));
            }
            if (provViewId.isEmpty() || providersData.find(provViewId) == null) provViewId = providersData.activeId();
            foldState.syncViewedProvider(provViewId);
            paintProviderHeader(); paintProvShow();
            if (!codexHelper.isCreatingCustom()) renderProviderCard(forceResetKeyForm);
            bindAutoCompact(false);
            if (thenTest) { ProviderEntry p = viewedProvider(); if (p != null && !p.supportsLogin() && (p.hasKey() || forceTest)) keyCard.runTestConnection(); }
        }); });
    }
    private void loadModels(boolean refresh, boolean forceAcInput) {
        if (destroyed) return;
        final int seq = ++modelsSeq, visit = activeVisit; final Context appCtx = getContext().getApplicationContext();
        execIo(() -> { SettingsProviderClient.ModelsResult res = SettingsProviderClient.fetchModels(appCtx, "", refresh); mainHandler.post(() -> {
            if (destroyed || seq != modelsSeq || !isCatVisible(visit)) return;
            if (!res.ok() || res.catalog() == null) { modelsErr = res.error().isEmpty() ? "?" : res.error(); paintModels(forceAcInput); return; }
            modelsErr = ""; modelsCatalog = res.catalog(); paintModels(forceAcInput); paintEffort(); paintTitleModel();
        }); });
    }
    private void paintProviderHeader() {
        List<ProviderEntry> list = providersData.providers(); boolean en = ProviderLoginCard.isEn();
        providerRow.setTitle(list.isEmpty() ? NativeTheme.t("接口") : (NativeTheme.t("接口") + " · " + NativeTheme.f("{0} 个", list.size())));
        if (!provErr.isEmpty()) providerRow.setDescription(NativeTheme.f("读取接口清单失败：{0}", provErr));
        else {
            ProviderEntry act = providersData.activeEntry(); String nm = act != null ? act.localizedLabel(en) : providersData.activeId();
            providerRow.setDescription(nm.isEmpty() ? NativeTheme.t("正在读取…") : NativeTheme.f("当前在用：{0}", nm));
        }
        ProviderEntry view = viewedProvider();
        providerBtn.setLabel(codexHelper.isCreatingCustom() ? NativeTheme.t("新增兼容接口")
            : (view != null ? CodexQuotaCardHelper.providerOptionLabel(view, en) : "—"));
        providerBtn.setEnabled(!list.isEmpty()); foldProvCard();
    }
    private void onProvMoreClicked() {
        if (codexHelper.isCodexActive()) startAddCustomProvider();
        else toggleProvCard();
    }
    private void startAddCustomProvider() {
        if (!codexHelper.isCodexActive() || destroyed) return;
        codexHelper.enterNewCustomDraft(this::exitAddCustomProvider);
        paintProviderHeader();
        paintProvShow();
    }
    private void exitAddCustomProvider() {
        if (destroyed) return;
        renderProviderCard(true);
        paintProviderHeader();
        paintProvShow();
    }
    private void toggleProvCard() { foldState.toggleManual(viewedProvider()); foldProvCard(); }
    private void foldProvCard() {
        ProviderCardFoldState.FoldUiState ui = foldState.resolveUi(viewedProvider(), codexHelper.isCodexActive(), codexHelper.isCreatingCustom());
        provCardHost.setVisibility(ui.cardHostVisible() ? VISIBLE : GONE);
        provMoreBtn.setVisibility(ui.moreButtonVisible() ? VISIBLE : GONE);
        provMoreBtn.setText(ui.codexManaged() ? NativeTheme.t("+ 添加") : NativeTheme.t(ui.cardHostVisible() ? "收起" : "详情"));
    }
    private void renderProviderCard(boolean forceResetKeyForm) {
        ProviderEntry p = viewedProvider();
        if (codexHelper.isCodexActive()) {
            loginCard.pausePolling(); loginCard.setVisibility(GONE); keyCard.setVisibility(GONE);
            codexHelper.bindProvider(p, forceResetKeyForm); foldProvCard(); return;
        }
        foldProvCard();
        if (p == null) { loginCard.pausePolling(); loginCard.setVisibility(GONE); keyCard.setVisibility(GONE); return; }
        if (p.supportsLogin()) { keyCard.setVisibility(GONE); loginCard.setVisibility(VISIBLE); loginCard.bind(p, false); }
        else { loginCard.pausePolling(); loginCard.setVisibility(GONE); keyCard.setVisibility(VISIBLE); keyCard.bind(p, forceResetKeyForm); }
    }
    private void paintProvShow() {
        ProviderEntry p = codexHelper.isCreatingCustom() ? null : viewedProvider();
        provShowRow.setVisibility(p != null ? VISIBLE : GONE); if (p == null) return;
        boolean hidden = hiddenDraft != null ? hiddenDraft.contains(p.id()) : settings.isProviderHidden(p.id());
        provShowSwitch.setChecked(p.active() || !hidden, false); provShowSwitch.setEnabled(!p.active());
        provShowRow.setDescription(p.active() ? NativeTheme.t("正在用的接口总会列在选单里") : NativeTheme.t("关闭后从输入栏模型选单隐藏，保留配置与密钥"));
    }
    private void onProvShowToggled(boolean show) {
        ProviderEntry p = viewedProvider(); if (p == null || p.active()) { paintProvShow(); return; }
        Set<String> next = new LinkedHashSet<>(hiddenDraft != null ? hiddenDraft : settings.hiddenProviders());
        if (show) next.remove(p.id()); else next.add(p.id()); hiddenDraft = next;
        saveSettingsPatch("hiddenProviders", mapOf("hiddenProviders", new ArrayList<>(next)), this::paintProvShow, this::paintProvShow);
    }
    private void paintModels(boolean forceAcInput) {
        ModelsCatalog cat = modelsCatalog; String curId = cat.effectiveCurrentId();
        modelRow.setTitle(NativeTheme.t("模型") + " · " + NativeTheme.f("{0} 个", cat.models().size()));
        modelBtn.setLabel(CodexQuotaCardHelper.modelButtonLabel(cat, curId));
        if (!modelsErr.isEmpty()) { modelRow.setDescription(NativeTheme.f("拉取模型清单失败：{0}", modelsErr)); bindAutoCompact(forceAcInput); return; }
        ModelOption cur = cat.findModel(curId);
        if (cur != null) {
            int effLine = effectiveAcWindow() > 0 ? effectiveAcWindow() : (settingsLoaded ? cat.compactDefault() : cat.compactLine());
            String cw = formatContextWindowLabel(cur.contextWindow(), effLine);
            String out = cur.maxOutputTokens() > 0 ? (Math.round(cur.maxOutputTokens() / 1024.0) + "k") : "—";
            modelRow.setDescription(NativeTheme.f("上下文 {0} · 输出上限 {1} · 输入 {2}", cw, out, String.join(" / ", cur.inputModalities()))
                + NativeTheme.t("｜这是默认值；单个会话在输入栏下面的模型标签里另选"));
        } else if (cat.nativeModels()) modelRow.setDescription(FormControlsKit.RichInlineText.parse(theme, CodexQuotaCardHelper.nativeModelDescMarkup(cat.defaultModel())));
        else if (CodexQuotaCardHelper.needsEmptyModelsHint(cat.provider()) && cat.models().isEmpty()) modelRow.setDescription(CodexQuotaCardHelper.emptyModelsHintText(codexHelper.isCodexActive()));
        else if (cat.models().isEmpty()) modelRow.setDescription(FormControlsKit.RichInlineText.parse(theme, CodexQuotaCardHelper.emptyModelsDescMarkup()));
        else modelRow.setDescription("");
        bindAutoCompact(forceAcInput);
    }
    static String formatContextWindowLabel(int modelWindow, int effectiveCompactLine) {
        if (modelWindow > 0) return Math.round(modelWindow / 1024.0) + "k";
        return effectiveCompactLine > 0 ? NativeTheme.f("按压缩线 {0}", AutoCompactMath.formatTokens(effectiveCompactLine)) : "—";
    }
    static boolean canEditContextWindow(ProviderEntry curProv, boolean isCodex) {
        return curProv != null && (isCodex ? (curProv.custom() || !curProv.supportsLogin()) : curProv.custom());
    }
    private int effectiveAcWindow() { return settingsLoaded ? settings.autoCompactWindow() : modelsCatalog.autoCompactWindow(); }
    private void bindAutoCompact(boolean forceInput) { bindAutoCompact(effectiveAcWindow(), forceInput); }
    private void bindAutoCompact(int tok, boolean forceInput) {
        ProviderEntry p = providersData.find(modelsCatalog.provider());
        boolean canEdit = canEditContextWindow(p != null ? p : providersData.activeEntry(), codexHelper.isCodexActive());
        acSlider.bind(modelsCatalog.contextWindow(), tok, modelsCatalog.compactDefault(), modelsCatalog.acpMode(), forceInput, canEdit);
    }
    private void paintEffort() {
        List<String> levels = CodexQuotaCardHelper.resolveSupportedEfforts(codexHelper.isCodexActive(), modelsCatalog, "");
        List<FormControlsKit.SegmentedBar.Option> opts = new ArrayList<>(levels.size() + 1);
        opts.add(new FormControlsKit.SegmentedBar.Option("", UiCopy.defaultLabel()));
        for (String lv : levels) opts.add(new FormControlsKit.SegmentedBar.Option(lv, lv));
        effortBar.setOptions(opts); String cur = settingsLoaded ? settings.effort() : modelsCatalog.effort();
        effortBar.setSelected(!cur.isEmpty() && levels.contains(cur) ? cur : "");
    }
    private void paintTitleModel() {
        String tv = settings.titleModel();
        titleModelBtn.setLabel(tv.isEmpty() ? NativeTheme.t("跟随对话的模型") : ("off".equals(tv) ? NativeTheme.t("不自动起名") : tv));
    }
    private void onAutoCompactCommitted(Integer val, int clampedFlag) {
        final int prevTok = effectiveAcWindow();
        saveSettingsPatch("autoCompactWindow", mapOf("autoCompactWindow", val), autoCompactToastText(clampedFlag),
            () -> { paintModels(true); loadModels(false, true); },
            () -> bindAutoCompact(settingsLoaded ? settings.autoCompactWindow() : prevTok, true));
    }
    private static String autoCompactToastText(int clampedFlag) {
        return clampedFlag < 0 ? NativeTheme.t("压缩线最小 100k，已按 100k 存")
            : (clampedFlag > 0 ? NativeTheme.t("压缩线最大 1M，已按 1M 存") : UiCopy.saved());
    }
    private void useProvider(ProviderEntry p) {
        if (p == null || destroyed || switchingProvider) return;
        if (!p.supportsLogin() && !p.hasKey()) { if (host != null) host.toast(NativeTheme.t("先填 Key 并保存")); return; }
        switchingProvider = true; loginCard.setUseProviderBusy(true); keyCard.setUseProviderBusy(true);
        saveSettingsPatch("provider", mapOf("provider", p.id()), () -> {
            if (host != null) host.toast(NativeTheme.f("已切到 {0}（下一条消息生效）", p.localizedLabel(ProviderLoginCard.isEn())));
            loadProviders(false, false, false); loadModels(true, false);
        }, () -> {
            if (codexHelper.isCodexActive() && !codexHelper.isCreatingCustom()) {
                provViewId = providersData.activeId(); paintProviderHeader(); paintProvShow(); renderProviderCard(true);
            }
        });
    }
    private void onKeyCardChanged(String pid, boolean reset, boolean thenTest, boolean forceTest) {
        if (host != null) host.onDataMutated("/api/providers");
        loadProviders(reset, thenTest, forceTest); if (pid.equals(providersData.activeId())) loadModels(true, false);
    }
    private void onCodexProviderMutated(String selectId) {
        if (selectId != null && !selectId.isEmpty()) provViewId = selectId;
        onLoginStateMutated(true);
    }
    private void onLoginStateMutated(boolean refreshModels) {
        if (host != null) host.onDataMutated("/api/providers");
        loadProviders(false, false, false); if (refreshModels) loadModels(true, false);
    }
    private void saveSettingsPatch(String k, Map<String, Object> p, Runnable ok, Runnable fail) { saveSettingsPatch(k, p, UiCopy.saved(), ok, fail); }
    private void saveSettingsPatch(String key, Map<String, Object> patch, String toastText, Runnable onOk, Runnable onFail) {
        if (destroyed) return;
        final int visit = activeVisit, myGen = ++saveGen; savePending++; saveGens.put(key, myGen);
        final Context appCtx = getContext().getApplicationContext();
        execSaveIo(() -> {
            SettingsProviderClient.SettingsResult res = SettingsProviderClient.saveProviderSettings(appCtx, patch);
            mainHandler.post(() -> {
                savePending = Math.max(0, savePending - 1); if (destroyed) return;
                if ("provider".equals(key)) { switchingProvider = false; loginCard.setUseProviderBusy(false); keyCard.setUseProviderBusy(false); }
                boolean latest = Integer.valueOf(myGen).equals(saveGens.get(key));
                if (latest && "hiddenProviders".equals(key)) hiddenDraft = null;
                if (!res.ok()) {
                    if (host != null) host.toast(res.error().isEmpty() ? UiCopy.saveFailed() : res.error());
                    if (latest && isCatVisible(visit) && onFail != null) onFail.run(); return;
                }
                if (res.settings() != null && res.settings() != ProviderSettingsSnapshot.EMPTY) { settings = res.settings(); settingsLoaded = true; }
                else applyFallbackPatch(key, patch);
                if (host != null) {
                    host.onDataMutated("/api/settings");
                    if ("provider".equals(key)) host.onDataMutated("/api/providers");
                    else if (toastText != null && !toastText.isEmpty()) host.toast(toastText);
                }
                if (latest && isCatVisible(visit) && onOk != null) onOk.run();
            });
        });
    }
    private void applyFallbackPatch(String key, Map<String, Object> patch) {
        String ef = settings.effort(), tm = settings.titleModel(); int ac = settings.autoCompactWindow(); List<String> hp = settings.hiddenProviders();
        if ("effort".equals(key)) { ef = patch.get("effort") instanceof String s ? s : ""; settingsLoaded = true; }
        else if ("titleModel".equals(key)) tm = patch.get("titleModel") instanceof String s ? s : "";
        else if ("autoCompactWindow".equals(key)) { ac = patch.get("autoCompactWindow") instanceof Number n ? AutoCompactMath.clampTokens(n.intValue()) : 0; settingsLoaded = true; }
        else if ("hiddenProviders".equals(key) && patch.get("hiddenProviders") instanceof List<?> raw) {
            List<String> ls = new ArrayList<>(raw.size()); for (Object o : raw) if (o instanceof String s) ls.add(s); hp = ls;
        }
        settings = new ProviderSettingsSnapshot(settings.provider(), settings.model(), ef, tm, ac, hp);
    }
    private void openProviderPicker() {
        if (switchingProvider) { if (host != null) host.toast(NativeTheme.t("正在切换接口，请稍候")); return; }
        List<ProviderEntry> list = providersData.providers(); if (list.isEmpty()) return;
        boolean en = ProviderLoginCard.isEn(); List<PickOpt> opts = new ArrayList<>(list.size() + 1);
        String grp = NativeTheme.isCodex() ? "OpenAI Codex" : (en ? "Google Antigravity / Gemini" : NativeTheme.t("Google Antigravity / Gemini"));
        opts.add(new PickOpt(null, grp));
        for (ProviderEntry p : list) opts.add(new PickOpt(p.id(), CodexQuotaCardHelper.providerOptionLabel(p, en)));
        if (codexHelper.isCodexActive()) opts.add(new PickOpt(CodexQuotaCardHelper.ADD_CUSTOM_PICK_VALUE, NativeTheme.t("+ 添加兼容接口")));
        String cur = codexHelper.isCreatingCustom() ? CodexQuotaCardHelper.ADD_CUSTOM_PICK_VALUE
            : (viewedProvider() != null ? viewedProvider().id() : provViewId);
        showPicker(providerBtn, opts, cur, id -> {
            if (CodexQuotaCardHelper.ADD_CUSTOM_PICK_VALUE.equals(id)) { startAddCustomProvider(); return; }
            if (!codexHelper.isCreatingCustom() && (id.equals(provViewId) || id.equals(cur))) return;
            provViewId = id; foldState.onProviderSelected(id); paintProviderHeader(); paintProvShow(); renderProviderCard(true);
            ProviderEntry pickedProv = providersData.find(id);
            if (codexHelper.isCodexActive() && pickedProv != null && (pickedProv.supportsLogin() || pickedProv.hasKey())) useProvider(pickedProv);
        });
    }
    private void openModelPicker() {
        ModelsCatalog cat = modelsCatalog; List<PickOpt> opts = new ArrayList<>();
        if (cat.nativeModels()) opts.add(new PickOpt("", CodexQuotaCardHelper.nativeDefaultLabel(cat)));
        String sel = cat.current().isEmpty() ? (cat.nativeModels() ? "" : cat.effectiveCurrentId()) : cat.current();
        boolean selInList = sel.isEmpty() && cat.nativeModels();
        for (ModelOption m : cat.models()) {
            if (m.id().equals(sel)) selInList = true;
            String cw = m.contextWindow() > 0 ? (Math.round(m.contextWindow() / 1024.0) + "k") : "—";
            opts.add(new PickOpt(m.id(), m.id() + (!m.name().isEmpty() && !m.name().equals(m.id()) ? (" · " + m.name()) : "") + " · " + cw));
        }
        if (!sel.isEmpty() && !selInList) opts.add(0, new PickOpt(sel, sel + " · " + NativeTheme.t("（当前，不在厂商清单里）")));
        if (opts.isEmpty()) opts.add(new PickOpt(null, NativeTheme.t("（该厂商不提供模型清单）")));
        showPicker(modelBtn, opts, sel, picked -> {
            modelBtn.setLabel(picked.isEmpty() ? CodexQuotaCardHelper.nativeDefaultLabel(cat) : picked);
            String curEff = settingsLoaded ? settings.effort() : cat.effort();
            Map<String, Object> patch = CodexQuotaCardHelper.buildModelPickPatch(
                codexHelper.isCodexActive(), cat, picked, curEff, host != null ? host::toast : null);
            saveSettingsPatch("model", patch, () -> { loadModels(false, false); paintEffort(); }, () -> paintModels(false));
        });
    }
    private void openTitleModelPicker() {
        List<PickOpt> opts = new ArrayList<>();
        opts.add(new PickOpt("", NativeTheme.t("跟随对话的模型"))); opts.add(new PickOpt("off", NativeTheme.t("不自动起名")));
        String tv = settings.titleModel(); boolean found = tv.isEmpty() || "off".equals(tv);
        for (ModelOption m : modelsCatalog.models()) { if (m.id().equals(tv)) found = true; opts.add(new PickOpt(m.id(), m.id())); }
        if (!found) opts.add(new PickOpt(tv, tv));
        showPicker(titleModelBtn, opts, tv, picked -> saveSettingsPatch("titleModel", mapOf("titleModel", picked), this::paintTitleModel, this::paintTitleModel));
    }
    private void showPicker(View anchor, List<PickOpt> opts, String selected, Consumer<String> onPick) {
        dismissPopup();
        final PopupWindow[] holder = new PopupWindow[1];
        PopupWindow pop = CodexQuotaCardHelper.showPickerPopup(
            anchor, theme, opts, selected, this::dismissPopup, onPick,
            () -> { if (activePopup == holder[0]) activePopup = null; });
        holder[0] = pop;
        activePopup = pop;
    }
    private void trackDialog(FormControlsKit.GoldenDialog d) { dismissDialog(); activeDialog = d; d.setOnDismiss(() -> { if (activeDialog == d) activeDialog = null; }); }
    private void dismissOverlays() { dismissPopup(); dismissDialog(); }
    private void dismissPopup() { PopupWindow p = activePopup; activePopup = null; if (p != null) dismissQuietly(p); }
    private void dismissDialog() { FormControlsKit.GoldenDialog d = activeDialog; activeDialog = null; if (d != null) dismissQuietly(d); }
    private static void dismissQuietly(PopupWindow p) { try { if (p.isShowing()) p.dismiss(); } catch (IllegalArgumentException ignored) { /* 窗口已销毁 */ } }
    private static void dismissQuietly(FormControlsKit.GoldenDialog d) { try { if (d.isShowing()) d.dismiss(); } catch (IllegalArgumentException ignored) { /* 窗口已销毁 */ } }
    private boolean isCatVisible(int visit) { return !destroyed && (host == null || host.isCatVisible("provider", visit)); }
    private ProviderEntry viewedProvider() { ProviderEntry p = providersData.find(provViewId); return p != null ? p : providersData.activeEntry(); }
    private void execIo(Runnable r) { try { io.execute(r); } catch (RejectedExecutionException ignored) { /* 面板销毁后线程池已关闭 */ } }
    private void execSaveIo(Runnable r) { try { saveIo.execute(r); } catch (RejectedExecutionException ignored) { /* 面板销毁后串行保存队列已关闭 */ } }
    private static Thread daemon(String name, Runnable r) { Thread th = new Thread(r, name); th.setDaemon(true); return th; }
    private static Map<String, Object> mapOf(String k, Object v) { Map<String, Object> m = new LinkedHashMap<>(); m.put(k, v); return m; }
    private final class CardBridge implements ProviderLoginCard.Callbacks, ProviderKeyCard.Callbacks {
        @Override public void onUseProvider(ProviderEntry p) { useProvider(p); }
        @Override public void onLoginChanged(boolean in, boolean rm) { onLoginStateMutated(rm); }
        @Override public void onLoginStatusChanged(LoginStatus st) { foldState.onLoginStatusUpdated(st); foldProvCard(); }
        @Override public void onProviderSaved(String id, boolean tTest, boolean fTest) { onKeyCardChanged(id, true, tTest, fTest); }
        @Override public void onProviderMutatedBackground(String id) { onKeyCardChanged(id, false, false, false); }
        @Override public boolean isPaneVisible(int v) { return isCatVisible(v); }
        @Override public int currentVisitToken() { return activeVisit; }
        @Override public void execIo(Runnable r) { ProviderSettingsPane.this.execIo(r); }
        @Override public void trackDialog(FormControlsKit.GoldenDialog d) { ProviderSettingsPane.this.trackDialog(d); }
    }
}
