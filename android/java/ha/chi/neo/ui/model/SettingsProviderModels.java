package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;

/**
 * 纯 JVM「设置 → 接口与型号」数据模型、密钥草稿防竞态快照与自动压缩滑块数学（零 android.* / org.json.*）。
 * 对齐 gateway/gw/{providers,login,models}.mjs 与 gateway/web/app/{09-settings,12-model-caps,04-session-flow}.js。
 */
public final class SettingsProviderModels {
    public static final int CTX_WINDOW_MIN = ProviderKeyFormRules.CTX_WINDOW_MIN;
    public static final int CTX_WINDOW_MAX = ProviderKeyFormRules.CTX_WINDOW_MAX;
    public static final int OPENAI_MAX_CONCURRENCY_MIN = ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MIN;
    public static final int OPENAI_MAX_CONCURRENCY_MAX = ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_MAX;
    public static final int OPENAI_MAX_CONCURRENCY_DEFAULT = ProviderKeyFormRules.OPENAI_MAX_CONCURRENCY_DEFAULT;

    private SettingsProviderModels() {}

    public record ExtraModel(String id, int contextWindow) { public ExtraModel { id = UiBlock.safe(id).trim(); contextWindow = Math.max(0, contextWindow); } }
    public record ProviderEntry(
        String id, String label, String labelEn, String group, boolean custom, boolean login,
        boolean nativeModels, String baseUrl, String modelsUrl, String authStyle, String protocol, String wireApi,
        String defaultModel, String fastModel, boolean inlineImages, int contextWindow,
        int maxConcurrency, List<ExtraModel> extraModels, String keyUrl,
        String hint, String hintEn, boolean hasKey, String keyTail, boolean noAcpKeyChannel, boolean plainHttp, boolean active
    ) {
        public ProviderEntry(
            String id, String label, String labelEn, String group, boolean custom, boolean login,
            boolean nativeModels, String baseUrl, String modelsUrl, String authStyle, String protocol,
            String defaultModel, String fastModel, boolean inlineImages, int contextWindow,
            int maxConcurrency, List<ExtraModel> extraModels, String keyUrl,
            String hint, String hintEn, boolean hasKey, String keyTail, boolean noAcpKeyChannel, boolean plainHttp, boolean active
        ) {
            this(id, label, labelEn, group, custom, login, nativeModels, baseUrl, modelsUrl, authStyle, protocol, "",
                defaultModel, fastModel, inlineImages, contextWindow, maxConcurrency, extraModels, keyUrl,
                hint, hintEn, hasKey, keyTail, noAcpKeyChannel, plainHttp, active);
        }
        public ProviderEntry {
            id = UiBlock.safe(id); label = UiBlock.safe(label).isEmpty() ? id : label; labelEn = UiBlock.safe(labelEn);
            group = UiBlock.safe(group).isEmpty() ? "antigravity" : group; baseUrl = UiBlock.safe(baseUrl); modelsUrl = UiBlock.safe(modelsUrl);
            authStyle = UiBlock.safe(authStyle); protocol = UiBlock.safe(protocol); wireApi = UiBlock.safe(wireApi); defaultModel = UiBlock.safe(defaultModel);
            fastModel = UiBlock.safe(fastModel); contextWindow = Math.max(0, contextWindow); maxConcurrency = Math.max(0, maxConcurrency);
            extraModels = extraModels == null ? List.of() : List.copyOf(extraModels); keyUrl = safeHttpUrl(keyUrl);
            hint = UiBlock.safe(hint); hintEn = UiBlock.safe(hintEn); keyTail = UiBlock.safe(keyTail);
        }
        public String localizedLabel(boolean en) { return (en && !labelEn.isEmpty()) ? labelEn : label; }
        public String localizedHint(boolean en) { return (en && !hintEn.isEmpty()) ? hintEn : hint; }
        public boolean supportsLogin() { return login; }
        public boolean supportsBilling() { return !login && hasKey; }
        public boolean isOpenAi() { return "openai".equals(protocol); }
        public boolean isDynamicCodexCustom() { return custom && "codex".equals(group) && id.startsWith("codex-custom-") && id.length() > 13; }
        /** 正在用且已配好（API Key 已配置；登录型需结合真实登录态）默认收起，其余自动展开。 */
        public boolean autoExpanded() { return autoExpanded(null); }
        public boolean autoExpanded(LoginStatus loginStatus) { return ProviderCardFoldState.shouldAutoExpand(this, loginStatus); }
        public String contextWindowText() { return contextWindow > 0 ? String.valueOf(contextWindow) : ""; }
        public String extraModelsText() {
            if (extraModels.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (ExtraModel m : extraModels) { if (sb.length() > 0) sb.append('\n'); sb.append(m.id()); if (m.contextWindow() > 0) sb.append(' ').append(m.contextWindow()); }
            return sb.toString();
        }
    }
    public record ProvidersData(String activeId, String migratedFrom, boolean configFound, List<ProviderEntry> providers) {
        public static final ProvidersData EMPTY = new ProvidersData("", "", false, List.of());
        public ProvidersData { activeId = UiBlock.safe(activeId); migratedFrom = UiBlock.safe(migratedFrom); providers = providers == null ? List.of() : List.copyOf(providers); }
        public ProviderEntry find(String id) { if (id != null && !id.isEmpty()) for (ProviderEntry p : providers) if (p.id().equals(id)) return p; return null; }
        public ProviderEntry activeEntry() {
            ProviderEntry p = find(activeId); if (p != null) return p;
            for (ProviderEntry x : providers) if (x.active()) return x;
            return providers.isEmpty() ? null : providers.get(0);
        }
    }
    public record LoginStatus(
        boolean loggedIn, boolean unknown, boolean stale, String authMethod, String email, String org, String plan,
        boolean pending, boolean waitingCode, boolean codeSent, String authUrl, boolean verificationRequired,
        String verifyUrl, String error, boolean lastFailed, UsageModels.QuotaLimits limits
    ) {
        public static final LoginStatus EMPTY = new LoginStatus(false, false, false, "none", "", "", "", false, false, false, "", false, "", "", false, null);
        public LoginStatus {
            authMethod = UiBlock.safe(authMethod); email = UiBlock.safe(email); org = UiBlock.safe(org); plan = UiBlock.safe(plan);
            authUrl = safeHttpUrl(authUrl); verifyUrl = safeHttpUrl(verifyUrl); error = UiBlock.safe(error);
        }
        public boolean needsCode() { return pending && (waitingCode || (!authUrl.isEmpty() && !codeSent)); }
    }
    public record LoginStartInfo(
        boolean ok, boolean pending, boolean alreadyLoggedIn, boolean waitingCode,
        boolean verificationRequired, String authUrl, String verifyUrl, String method, String hint, String message
    ) {
        public LoginStartInfo {
            authUrl = safeHttpUrl(authUrl); verifyUrl = safeHttpUrl(verifyUrl);
            method = UiBlock.safe(method); hint = UiBlock.safe(hint); message = UiBlock.safe(message); }
    }
    public record BillingSummary(
        String providerId, String kind, boolean supported, boolean hasKey, long sinceMs,
        long todayTokens, long totalTokens, double todayCost, double balance, String currency, boolean hasTok, String error
    ) {
        public static final BillingSummary EMPTY = new BillingSummary("", "none", false, false, 0L, 0L, 0L, -1.0, -1.0, "", false, "");
        public BillingSummary { providerId = UiBlock.safe(providerId); kind = UiBlock.safe(kind); currency = sanitizeCurrency(currency); error = UiBlock.safe(error); }
    }
    public record SavePayloadResult(boolean ok, Map<String, Object> body, String errorMessage, int badExtraLine) {
        public SavePayloadResult { body = body == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(body)); errorMessage = UiBlock.safe(errorMessage); }
    }

    /** 密钥卡表单快照与竞态保护（精确对齐 09-settings.js:501-560 BUG-UIFS-004 与 R-122 单一表单值对象）。 */
    public record KeyFormDraft(
        String providerId, String apiKey, String baseUrl, String defaultModel, String fastModel,
        String modelsUrl, String contextWindowText, String extraModelsText, boolean inlineImages,
        String maxConcurrencyText
    ) {
        public KeyFormDraft {
            providerId = UiBlock.safe(providerId);
            apiKey = UiBlock.safe(apiKey);
            baseUrl = UiBlock.safe(baseUrl);
            defaultModel = UiBlock.safe(defaultModel);
            fastModel = UiBlock.safe(fastModel);
            modelsUrl = UiBlock.safe(modelsUrl);
            contextWindowText = UiBlock.safe(contextWindowText);
            extraModelsText = UiBlock.safe(extraModelsText);
            maxConcurrencyText = UiBlock.safe(maxConcurrencyText);
        }
        public KeyFormDraft(
            String providerId, String apiKey, String baseUrl, String defaultModel, String fastModel,
            String modelsUrl, String contextWindowText, String extraModelsText, boolean inlineImages
        ) {
            this(providerId, apiKey, baseUrl, defaultModel, fastModel, modelsUrl,
                contextWindowText, extraModelsText, inlineImages, "");
        }
        public static KeyFormDraft fromProvider(ProviderEntry p) {
            if (p == null) return new KeyFormDraft("", "", "", "", "", "", "", "", false, "");
            return new KeyFormDraft(
                p.id(), "", p.baseUrl(), p.defaultModel(), p.fastModel(), p.modelsUrl(),
                p.contextWindow() > 0 ? String.valueOf(p.contextWindow()) : "",
                p.extraModelsText(), p.inlineImages(), ProviderKeyFormRules.baselineMaxConcurrencyText(p)
            );
        }
        public boolean hasChangedSince(KeyFormDraft s) {
            return s == null || !Objects.equals(providerId, s.providerId) || !Objects.equals(apiKey, s.apiKey)
                || !Objects.equals(baseUrl, s.baseUrl) || !Objects.equals(defaultModel, s.defaultModel)
                || !Objects.equals(fastModel, s.fastModel) || !Objects.equals(modelsUrl, s.modelsUrl)
                || !Objects.equals(contextWindowText, s.contextWindowText)
                || !Objects.equals(extraModelsText, s.extraModelsText)
                || inlineImages != s.inlineImages
                || !Objects.equals(maxConcurrencyText, s.maxConcurrencyText);
        }
        public boolean isDirtyCustom(ProviderEntry p) { return ProviderKeyFormRules.isDirtyCustom(this, p); }
        public boolean needsSave(ProviderEntry p, boolean isSaveAction) { return isSaveAction || !apiKey.trim().isEmpty() || isDirtyCustom(p); }
        public SavePayloadResult buildSavePayload(ProviderEntry provider, boolean isSaveAction) { return ProviderKeyFormRules.buildSavePayload(this, provider, isSaveAction); }
    }

    public static SavePayloadResult buildSavePayload(KeyFormDraft d) { return ProviderKeyFormRules.buildSavePayload(d); }
    public static SavePayloadResult buildSavePayload(KeyFormDraft d, ProviderEntry p, boolean isSaveAction) { return ProviderKeyFormRules.buildSavePayload(d, p, isSaveAction); }
    /** 解析上下文窗口写法（如 1m、256k、131072）；空/0 返回 0，非法返回 -1。 */
    public static int parseWindowSpec(String raw) { return ProviderKeyFormRules.parseWindowSpec(raw); }
    /** 上下文压缩线滑块纯 JVM 数学（精确对齐 12-model-caps.js:599-643 与 gw/models.mjs:596-617）。 */
    public static final class AutoCompactMath {
        public static final int MIN_TOKENS = 100_000, MAX_TOKENS = 1_000_000;
        public record ManualParseResult(Integer value, int clampedFlag) {}
        public enum DisplayMode { KNOWN_SET, KNOWN_DEFAULT, KNOWN_AUTO, UNKNOWN_SET, UNKNOWN_ACP_EMPTY, UNKNOWN_AUTO }
        public record DisplayState(DisplayMode mode, int displayTokens, int windowPercent, boolean showSlider, boolean showClear, String exactInput) {}
        private AutoCompactMath() {}
        public static boolean isWindowKnown(int win) { return win > MIN_TOKENS; }
        public static int cap(int win) { return Math.min(Math.max(0, win), MAX_TOKENS); }
        public static int clampTokens(int tok) { return Math.max(MIN_TOKENS, Math.min(MAX_TOKENS, tok)); }
        public static int step(int win) { int span = cap(win) - MIN_TOKENS; return span <= 0 ? 1000 : Math.max(1000, (int) Math.ceil((span / 100.0) / 1000.0) * 1000); }
        public static int percentToTokens(int win, double percent) {
            int c = cap(win); if (c <= MIN_TOKENS) return MIN_TOKENS;
            double p = Math.max(0.0, Math.min(100.0, Double.isFinite(percent) ? percent : 100.0)); int st = step(win);
            return (int) Math.max(MIN_TOKENS, Math.min(c, Math.round((MIN_TOKENS + (c - MIN_TOKENS) * p / 100.0) / st) * (long) st));
        }
        public static double tokensToPercent(int win, int tok) { int c = cap(win);
            return c <= MIN_TOKENS ? 100.0 : Math.max(0.0, Math.min(100.0, ((Math.min(tok, c) - MIN_TOKENS) / (double) (c - MIN_TOKENS)) * 100.0)); }
        public static double sliderPercent(int win, int setTok, int defTok) { return setTok > 0 ? tokensToPercent(win, setTok) : (defTok > 0 ? tokensToPercent(win, defTok) : 100.0); }
        public static int windowPercent(int win, int tok) { return (win <= 0 || tok <= 0) ? 0 : (int) Math.round(tok * 100.0 / win); }
        public static Integer defaultAcpLine(int win) {
            if (win <= 0) return null;
            int n = (int) (Math.floor(Math.min(Math.min(win * 0.8, win - 40_000.0), MAX_TOKENS) / 1000.0) * 1000.0);
            return n >= 40_000 ? n : null;
        }
        public static ManualParseResult parseManualInput(String raw) {
            if (raw == null) return new ManualParseResult(null, 0);
            String cleaned = raw.trim().replace(",", "").replace("_", "");
            if (cleaned.isEmpty()) return new ManualParseResult(null, 0);
            try {
                double d = Double.parseDouble(cleaned); if (!Double.isFinite(d) || d <= 0.0) return new ManualParseResult(null, 0);
                long n = Math.round(d);
                return n < MIN_TOKENS ? new ManualParseResult(MIN_TOKENS, -1) : (n > MAX_TOKENS ? new ManualParseResult(MAX_TOKENS, 1) : new ManualParseResult((int) n, 0));
            } catch (NumberFormatException ignored) { /* 非数字输入按清空交回自动处理 */ return new ManualParseResult(null, 0); }
        }
        public static String formatTokens(int tok) {
            int n = Math.max(0, tok); if (n < 1000) return String.valueOf(n);
            return n < 999_500 ? String.format(Locale.US, n < 9950 ? "%.1fk" : "%.0fk", n / 1000.0) : String.format(Locale.US, "%.2fM", n / 1_000_000.0);
        }
        public static String formatExactTokens(int tok) { return String.format(Locale.US, "%,d", Math.max(0, tok)); }
        public static String formatCompactWithExact(int tok) {
            int n = Math.max(0, tok);
            return n < 1000 ? String.valueOf(n) : (formatTokens(n) + " (" + formatExactTokens(n) + ")");
        }
        public static String formatExactInput(int tok) { return tok > 0 ? String.valueOf(tok) : ""; }
        public static String clampedToastKey(int clampedFlag) {
            if (clampedFlag < 0) return "压缩线最小 100k，已按 100k 存";
            if (clampedFlag > 0) return "压缩线最大 1M，已按 1M 存";
            return "已保存";
        }
        public static DisplayState resolveDisplay(int winTok, int setTok, int defTok, boolean acpMode) {
            int win = Math.max(0, winTok), set = Math.max(0, setTok), def = Math.max(0, defTok);
            boolean showSlider = isWindowKnown(win), showClear = set > 0;
            String exactInput = formatExactInput(set);
            if (win > 0) {
                if (set > 0) return new DisplayState(DisplayMode.KNOWN_SET, set, windowPercent(win, set), showSlider, showClear, exactInput);
                if (def > 0) return new DisplayState(DisplayMode.KNOWN_DEFAULT, def, windowPercent(win, def), showSlider, showClear, exactInput);
                return new DisplayState(DisplayMode.KNOWN_AUTO, 0, 0, showSlider, showClear, exactInput);
            }
            if (set > 0) return new DisplayState(DisplayMode.UNKNOWN_SET, set, 0, false, true, exactInput);
            return new DisplayState(acpMode ? DisplayMode.UNKNOWN_ACP_EMPTY : DisplayMode.UNKNOWN_AUTO, 0, 0, false, false, "");
        }
    }
    public static ProvidersData parseProviders(String json) { return parseProvidersFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid providers object")); }
    public static ProvidersData parseProvidersFromObject(Map<String, Object> rootObj) {
        Map<String, Object> root = SettingsEnvelope.optionalObject(rootObj);
        List<Object> arr = MiniJson.asArr(root.get("providers"));
        List<ProviderEntry> list = new ArrayList<>(arr.size());
        for (Object o : arr) { ProviderEntry p = parseProviderEntry(MiniJson.asObj(o)); if (p != null) list.add(p); }
        return new ProvidersData(MiniJson.str(root, "active", ""), MiniJson.str(root, "migratedFrom", ""), MiniJson.bool(root, "configFound", false), list);
    }
    public static ProviderEntry parseProviderEntry(Map<String, Object> m) {
        String id = MiniJson.str(m, "id", "");
        if (id.isEmpty()) return null;
        List<ExtraModel> extras = new ArrayList<>();
        for (Object eo : MiniJson.asArr(m.get("extraModels"))) {
            Map<String, Object> em = MiniJson.asObj(eo);
            String eid = MiniJson.str(em, "id", "").trim();
            if (!eid.isEmpty()) extras.add(new ExtraModel(eid, Math.max(0, MiniJson.numInt(em, "contextWindow", 0))));
        }
        return new ProviderEntry(id, MiniJson.str(m, "label", id), MiniJson.str(m, "labelEn", ""), MiniJson.str(m, "group", "antigravity"),
            MiniJson.bool(m, "custom", false), MiniJson.bool(m, "login", false), MiniJson.bool(m, "nativeModels", false),
            MiniJson.str(m, "baseUrl", ""), MiniJson.str(m, "modelsUrl", ""), MiniJson.str(m, "authStyle", ""), MiniJson.str(m, "protocol", ""),
            MiniJson.str(m, "wireApi", ""),
            MiniJson.str(m, "defaultModel", ""), MiniJson.str(m, "fastModel", ""), MiniJson.bool(m, "inlineImages", false),
            Math.max(0, MiniJson.numInt(m, "contextWindow", 0)), Math.max(0, MiniJson.numInt(m, "maxConcurrency", 0)),
            extras, MiniJson.str(m, "keyUrl", ""), MiniJson.str(m, "hint", ""),
            MiniJson.str(m, "hintEn", ""), MiniJson.bool(m, "hasKey", false), MiniJson.str(m, "keyTail", ""),
            MiniJson.bool(m, "noAcpKeyChannel", false), MiniJson.bool(m, "plainHttp", false), MiniJson.bool(m, "active", false));
    }
    public static LoginStatus parseLoginStatus(String json) { return parseLoginStatusFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid login status object")); }
    public static LoginStatus parseLoginStatusFromObject(Map<String, Object> rootObj) {
        Map<String, Object> root = SettingsEnvelope.optionalObject(rootObj), last = MiniJson.asObj(root.get("last"));
        return new LoginStatus(MiniJson.bool(root, "loggedIn", false), MiniJson.bool(root, "unknown", false), MiniJson.bool(root, "stale", false),
            MiniJson.str(root, "authMethod", "none"), MiniJson.str(root, "email", ""), MiniJson.str(root, "org", ""), MiniJson.str(root, "plan", ""),
            MiniJson.bool(root, "pending", false), MiniJson.bool(root, "waitingCode", false), MiniJson.bool(root, "codeSent", false),
            MiniJson.str(root, "url", ""), MiniJson.bool(root, "verificationRequired", false), MiniJson.str(root, "verifyUrl", ""),
            MiniJson.str(root, "error", ""), !last.isEmpty() && !MiniJson.bool(last, "ok", true), UsageModels.parseLoginStatusFromObject(root).limits());
    }
    public static LoginStartInfo parseLoginStart(String json) { return parseLoginStartFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid login start object")); }
    public static LoginStartInfo parseLoginStartFromObject(Map<String, Object> rootObj) {
        Map<String, Object> m = SettingsEnvelope.optionalObject(rootObj);
        String url = safeHttpUrl(MiniJson.str(m, "url", ""));
        if (url.isEmpty()) url = safeHttpUrl(MiniJson.str(m, "manualUrl", ""));
        return new LoginStartInfo(MiniJson.bool(m, "ok", false), MiniJson.bool(m, "pending", false), MiniJson.bool(m, "alreadyLoggedIn", false),
            MiniJson.bool(m, "waitingCode", false), MiniJson.bool(m, "verificationRequired", false), url, MiniJson.str(m, "verifyUrl", ""),
            MiniJson.str(m, "method", "personal"), MiniJson.str(m, "hint", ""), MiniJson.str(m, "message", MiniJson.str(m, "error", "")));
    }
    public static BillingSummary parseBilling(String json) { return parseBilling(json, TimeZone.getDefault()); }
    public static BillingSummary parseBilling(String json, TimeZone tz) { return parseBillingFromObject(SettingsEnvelope.requireObjectRoot(json, "invalid billing object"), tz); }
    public static BillingSummary parseBillingFromObject(Map<String, Object> rootObj, TimeZone tz) {
        Map<String, Object> root = SettingsEnvelope.optionalObject(rootObj);
        UsageModels.BillingInfo info = UsageModels.parseBillingFromObject(root, tz);
        boolean hasKey = MiniJson.bool(root, "hasKey", false);
        double todayCost = optNonNegDouble(root.get("todayCost")), balance = optNonNegDouble(root.get("balance"));
        long total = info.totalIn() + info.totalOut() + info.totalCache();
        boolean supported = info.error().isEmpty() && (hasKey || info.hasAnyData() || balance >= 0.0 || todayCost >= 0.0);
        return new BillingSummary(info.id(), MiniJson.str(root, "kind", "none"), supported, hasKey, info.sinceMs(),
            info.todayTotal(), total, todayCost, balance, MiniJson.str(root, "currency", ""), info.hasTok(), info.error());
    }
    public static String safeHttpUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim(), low = s.toLowerCase(Locale.ROOT);
        return (s.length() <= 4096 && (low.startsWith("https://") || low.startsWith("http://"))) ? s : "";
    }
    private static double optNonNegDouble(Object v) { return (v instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0.0) ? n.doubleValue() : -1.0; }
    private static String sanitizeCurrency(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < raw.length() && sb.length() < 8; i++) { char c = raw.charAt(i); if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) sb.append(c); }
        return sb.toString();
    }
}
