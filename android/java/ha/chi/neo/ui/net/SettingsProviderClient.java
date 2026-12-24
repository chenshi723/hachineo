package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SettingsEnvelope;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.model.SettingsProviderModels.BillingSummary;
import ha.chi.neo.ui.model.SettingsProviderModels.LoginStartInfo;
import ha.chi.neo.ui.model.SettingsProviderModels.LoginStatus;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.model.SettingsProviderModels.ProvidersData;
import ha.chi.neo.ui.model.UiBlock;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * 原生「设置 → 接口与型号」网关客户端（零 View / WebView / RecyclerView 依赖）。
 * 覆盖 /api/providers{,/save,/test,/fetch-models}、/api/login/{status,start,code,cancel,logout}、/api/billing、/api/models、/api/settings。
 * 写操作经 DevBridgeClient.postJsonWithAutoRefresh 发出，绝不自动重试。
 */
public final class SettingsProviderClient {
    private static final int TIMEOUT_STD_MS = 12_000, TIMEOUT_MODELS_MS = 20_000, TIMEOUT_MODELS_REFRESH_MS = 28_000;
    private static final int TIMEOUT_TEST_MS = 32_000, TIMEOUT_LOGIN_START_MS = 28_000, TIMEOUT_LOGIN_REFRESH_MS = 30_000, TIMEOUT_LOGOUT_MS = 20_000;

    private SettingsProviderClient() {}

    public record ProvidersResult(boolean ok, ProvidersData data, String error) {}
    public record SaveProviderResult(
        boolean ok, int statusCode, String id, ProviderEntry provider,
        boolean keyCleared, boolean keyIgnored, boolean plainHttp, String warning, String errorCode, String error
    ) {
        public boolean isBusy() { return statusCode == 409 || "busy".equals(errorCode); }
    }
    public record TestProviderResult(boolean ok, int upstreamStatus, String message, String error) {}
    public record FetchModelsResult(boolean ok, List<SettingsProviderModels.ExtraModel> models, String message, String error) {
        public FetchModelsResult { models = models == null ? List.of() : List.copyOf(models); message = UiBlock.safe(message); error = UiBlock.safe(error); }
    }
    public record LoginStatusResult(boolean ok, LoginStatus status, String error) {}
    public record LoginStartResult(boolean ok, LoginStartInfo info, String error) {}
    public record OpResult(boolean ok, int statusCode, String message, String errorCode, String error) {
        public boolean isBusy() { return statusCode == 409 || "busy".equals(errorCode); }
    }
    public record BillingResult(boolean ok, BillingSummary summary, String error) {}

    public record ModelOption(
        String id, String name, int contextWindow, int maxOutputTokens,
        List<String> inputModalities, boolean configured, List<String> effortLevels, String defaultEffort
    ) {
        public ModelOption {
            id = UiBlock.safe(id); name = UiBlock.safe(name).isEmpty() ? id : name;
            contextWindow = Math.max(0, contextWindow); maxOutputTokens = Math.max(0, maxOutputTokens);
            inputModalities = inputModalities == null ? List.of() : List.copyOf(inputModalities);
            effortLevels = effortLevels == null ? List.of() : List.copyOf(effortLevels);
            defaultEffort = UiBlock.safe(defaultEffort);
        }
        public boolean supportsImage() { return inputModalities.contains("image"); }
    }

    public record ProviderMenuEntry(
        String id, String label, String labelEn, boolean login, boolean nativeModels,
        boolean usable, boolean hidden, boolean noAcpKeyChannel, boolean active, String keyMode, String defaultModel
    ) {
        public ProviderMenuEntry {
            id = UiBlock.safe(id); label = UiBlock.safe(label).isEmpty() ? id : label;
            labelEn = UiBlock.safe(labelEn); keyMode = UiBlock.safe(keyMode); defaultModel = UiBlock.safe(defaultModel);
        }
    }

    public record ModelsCatalog(
        String provider, String listProvider, String globalProvider, String current, String defaultModel,
        boolean nativeModels, String effort, String effortDefault, List<String> effortLevels,
        int contextWindow, int maxOutputTokens, int autoCompactWindow, int compactLine, int compactDefault,
        boolean acpMode, List<ModelOption> models, List<ProviderMenuEntry> providers
    ) {
        public static final ModelsCatalog EMPTY = new ModelsCatalog(
            "", "", "", "", "", false, "", "", List.of(), 0, 0, 0, 0, 0, true, List.of(), List.of());
        public ModelsCatalog {
            provider = UiBlock.safe(provider); listProvider = UiBlock.safe(listProvider);
            globalProvider = UiBlock.safe(globalProvider); current = UiBlock.safe(current);
            defaultModel = UiBlock.safe(defaultModel); effort = UiBlock.safe(effort);
            effortDefault = UiBlock.safe(effortDefault);
            effortLevels = effortLevels == null ? List.of() : List.copyOf(effortLevels);
            contextWindow = Math.max(0, contextWindow); maxOutputTokens = Math.max(0, maxOutputTokens);
            autoCompactWindow = Math.max(0, autoCompactWindow); compactLine = Math.max(0, compactLine);
            compactDefault = Math.max(0, compactDefault);
            models = models == null ? List.of() : List.copyOf(models);
            providers = providers == null ? List.of() : List.copyOf(providers);
        }
        /** 对齐 12-model-caps.js:329 当前展示型号解析。 */
        public String effectiveCurrentId() {
            if (!current.isEmpty()) return current;
            if (!nativeModels) {
                if (!defaultModel.isEmpty()) return defaultModel;
                if (!models.isEmpty()) return models.get(0).id();
            }
            return "";
        }
        public ModelOption findModel(String id) {
            if (id == null || id.isEmpty()) return null;
            for (ModelOption m : models) if (m.id().equals(id)) return m;
            return null;
        }
    }

    public record ModelsResult(boolean ok, ModelsCatalog catalog, String error) {}

    public record ProviderSettingsSnapshot(
        String provider, String model, String effort, String titleModel,
        int autoCompactWindow, List<String> hiddenProviders
    ) {
        public static final ProviderSettingsSnapshot EMPTY = new ProviderSettingsSnapshot("", "", "", "", 0, List.of());
        public ProviderSettingsSnapshot {
            provider = UiBlock.safe(provider); model = UiBlock.safe(model); effort = UiBlock.safe(effort);
            titleModel = UiBlock.safe(titleModel); autoCompactWindow = Math.max(0, autoCompactWindow);
            hiddenProviders = hiddenProviders == null ? List.of() : List.copyOf(hiddenProviders);
        }
        public boolean isProviderHidden(String providerId) { return providerId != null && hiddenProviders.contains(providerId); }
    }

    public record SettingsResult(
        boolean ok, int statusCode, ProviderSettingsSnapshot settings,
        String activeProvider, String errorCode, String error
    ) {
        public boolean isBusy() { return statusCode == 409 || "busy".equals(errorCode); }
    }

    // ── 路径构造（纯 JVM 可测）──

    public static String buildLoginStatusPath(boolean refresh) {
        return refresh ? "/api/login/status?refresh=1" : "/api/login/status";
    }
    public static String buildBillingPath(String providerId, boolean forceRefresh) {
        return "/api/billing?id=" + urlEncode(providerId == null ? "" : providerId.trim()) + (forceRefresh ? "&refresh=1" : "");
    }
    public static String buildModelsPath(String browseOrEmpty, boolean refresh) {
        String browse = browseOrEmpty == null ? "" : browseOrEmpty.trim();
        StringBuilder sb = new StringBuilder("/api/models");
        boolean hasQ = false;
        if (!browse.isEmpty()) { sb.append("?browse=").append(urlEncode(browse)); hasQ = true; }
        if (refresh) sb.append(hasQ ? "&refresh=1" : "?refresh=1");
        return sb.toString();
    }

    // ── 网关请求方法（均须在后台线程调用）──

    public static ProvidersResult fetchProviders(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/providers", TIMEOUT_STD_MS);
        return res.ok() ? parseProvidersBody(res.body()) : new ProvidersResult(false, ProvidersData.EMPTY, errOf(res.error()));
    }

    public static SaveProviderResult saveProvider(Context ctx, Map<String, Object> bodyMap) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/providers/save", bodyMap == null ? Map.of() : bodyMap, TIMEOUT_STD_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseSaveProviderBody(res.body(), res.statusCode(), res.error());
        return new SaveProviderResult(false, res.statusCode(), "", null, false, false, false, "", "", errOf(res.error()));
    }

    public static SaveProviderResult clearProviderKey(Context ctx, String id) {
        String clean = id == null ? "" : id.trim();
        if (clean.isEmpty()) return new SaveProviderResult(false, 0, "", null, false, false, false, "", "bad_id", "invalid provider id");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", clean); payload.put("clearKey", Boolean.TRUE);
        return saveProvider(ctx, payload);
    }

    public static OpResult deleteProvider(Context ctx, String id) {
        String clean = id == null ? "" : id.trim();
        if (clean.isEmpty()) return new OpResult(false, 0, "", "bad_id", "invalid provider id");
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/providers/delete", Map.of("id", clean), TIMEOUT_STD_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseSimpleOpBody(res.body(), res.statusCode(), res.error());
        return new OpResult(false, res.statusCode(), "", "", errOf(res.error()));
    }

    public static TestProviderResult testProvider(Context ctx, String id) {
        String clean = id == null ? "" : id.trim();
        if (clean.isEmpty()) return new TestProviderResult(false, 0, "", "invalid provider id");
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/providers/test", Map.of("id", clean), TIMEOUT_TEST_MS);
        if (res.ok()) return parseTestProviderBody(res.body());
        if (res.statusCode() > 0 && !res.body().isEmpty()) {
            TestProviderResult parsed = parseTestProviderBody(res.body());
            return new TestProviderResult(false, parsed.upstreamStatus() > 0 ? parsed.upstreamStatus() : res.statusCode(),
                parsed.message(), !parsed.error().isEmpty() ? parsed.error() : errOf(res.error()));
        }
        return new TestProviderResult(false, res.statusCode(), "", errOf(res.error()));
    }

    public static FetchModelsResult fetchUpstreamModels(Context ctx, String id, String baseUrl, String apiKey) {
        String cleanId = id == null ? "" : id.trim(), url = baseUrl == null ? "" : baseUrl.trim(), key = apiKey == null ? "" : apiKey.trim();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", cleanId);
        if (cleanId.isEmpty()) body.put("draft", Boolean.TRUE);
        if (!url.isEmpty()) body.put("baseUrl", url);
        if (!key.isEmpty()) body.put("apiKey", key);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/providers/fetch-models", body, TIMEOUT_TEST_MS);
        if (res.ok()) return parseFetchModelsBody(res.body());
        if (res.statusCode() > 0 && !res.body().isEmpty()) {
            FetchModelsResult p = parseFetchModelsBody(res.body());
            return new FetchModelsResult(false, List.of(), p.message(), !p.error().isEmpty() ? p.error() : errOf(res.error()));
        }
        return new FetchModelsResult(false, List.of(), "", errOf(res.error()));
    }

    public static LoginStatusResult fetchLoginStatus(Context ctx, boolean refresh) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, buildLoginStatusPath(refresh), refresh ? TIMEOUT_LOGIN_REFRESH_MS : TIMEOUT_STD_MS);
        return res.ok() ? parseLoginStatusBody(res.body()) : new LoginStatusResult(false, null, errOf(res.error()));
    }

    public static LoginStartResult startLogin(Context ctx, String method) {
        String norm = ("enterprise".equals(method) || "console".equals(method) || "business".equals(method)) ? "enterprise" : "personal";
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/login/start", Map.of("method", norm), TIMEOUT_LOGIN_START_MS);
        return res.ok() ? parseLoginStartBody(res.body()) : new LoginStartResult(false, null, errOf(res.error()));
    }

    public static OpResult submitLoginCode(Context ctx, String code) {
        String trimmed = code == null ? "" : code.trim();
        if (trimmed.isEmpty()) return new OpResult(false, 0, "", "empty_code", "授权码是空的。");
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/login/code", Map.of("code", trimmed), TIMEOUT_STD_MS);
        return res.ok() ? parseLoginCodeBody(res.body()) : new OpResult(false, res.statusCode(), "", "", errOf(res.error()));
    }

    public static OpResult cancelLogin(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/login/cancel", Map.of(), TIMEOUT_STD_MS);
        return res.ok() ? parseCancelLoginBody(res.body()) : new OpResult(false, res.statusCode(), "", "", errOf(res.error()));
    }

    public static OpResult logout(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/login/logout", Map.of(), TIMEOUT_LOGOUT_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseLogoutBody(res.body(), res.statusCode(), res.error());
        return new OpResult(false, res.statusCode(), "", "", errOf(res.error()));
    }

    public static BillingResult fetchBilling(Context ctx, String providerId, boolean forceRefresh) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, buildBillingPath(providerId, forceRefresh), TIMEOUT_STD_MS);
        return res.ok() ? parseBillingBody(res.body(), TimeZone.getDefault()) : new BillingResult(false, null, errOf(res.error()));
    }

    public static ModelsResult fetchModels(Context ctx, String browseOrEmpty, boolean refresh) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, buildModelsPath(browseOrEmpty, refresh), refresh ? TIMEOUT_MODELS_REFRESH_MS : TIMEOUT_MODELS_MS);
        return res.ok() ? parseModelsBody(res.body()) : new ModelsResult(false, ModelsCatalog.EMPTY, errOf(res.error()));
    }

    public static SettingsResult fetchProviderSettings(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/settings", TIMEOUT_STD_MS);
        return res.ok() ? parseProviderSettingsBody(res.body())
            : new SettingsResult(false, res.statusCode(), ProviderSettingsSnapshot.EMPTY, "", "", errOf(res.error()));
    }

    public static SettingsResult saveProviderSettings(Context ctx, Map<String, Object> patchMap) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/settings", patchMap == null ? Map.of() : patchMap, TIMEOUT_STD_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseSaveSettingsBody(res.body(), res.statusCode(), res.error());
        return new SettingsResult(false, res.statusCode(), ProviderSettingsSnapshot.EMPTY, "", "", errOf(res.error()));
    }

    // ── 纯 JVM 可测静态响应解析器 ──
    public static ProvidersResult parseProvidersBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid providers object");
            if (SettingsEnvelope.isErrorObject(m)) {
                return new ProvidersResult(false, ProvidersData.EMPTY, errOf(SettingsEnvelope.rawMessageOrError(m)));
            }
            return new ProvidersResult(true, SettingsProviderModels.parseProvidersFromObject(m), "");
        } catch (Exception e) { return new ProvidersResult(false, ProvidersData.EMPTY, errOf(e.getMessage())); }
    }
    public static SaveProviderResult parseSaveProviderBody(String body) { return parseSaveProviderBody(body, 200, ""); }
    public static SaveProviderResult parseSaveProviderBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR);
        if (v.root() == null) {
            return new SaveProviderResult(false, statusCode, "", null, false, false, false, "", "", errOf(v.error()));
        }
        Map<String, Object> m = v.root();
        ProviderEntry p = SettingsProviderModels.parseProviderEntry(MiniJson.asObj(m.get("provider")));
        return new SaveProviderResult(v.ok(), statusCode, MiniJson.str(m, "id", p == null ? "" : p.id()), p,
            MiniJson.bool(m, "keyCleared", false), MiniJson.bool(m, "keyIgnored", false),
            MiniJson.bool(m, "plainHttp", false), MiniJson.str(m, "warning", ""), v.errorCode(), v.ok() ? "" : errOf(v.error()));
    }
    public static TestProviderResult parseTestProviderBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid test response");
            boolean ok = MiniJson.bool(m, "ok", false);
            String msg = MiniJson.str(m, "message", MiniJson.str(m, "error", ""));
            return new TestProviderResult(ok, Math.max(0, MiniJson.numInt(m, "status", 0)), msg, ok ? "" : errOf(msg));
        } catch (Exception e) { return new TestProviderResult(false, 0, "", errOf(e.getMessage())); }
    }
    public static FetchModelsResult parseFetchModelsBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid models response");
            boolean ok = MiniJson.bool(m, "ok", false);
            String msg = MiniJson.str(m, "message", ""), err = MiniJson.str(m, "error", "");
            if (!ok) return new FetchModelsResult(false, List.of(), !msg.isEmpty() ? msg : err, !err.isEmpty() ? err : errOf(msg));
            List<SettingsProviderModels.ExtraModel> list = new ArrayList<>();
            for (Object o : MiniJson.asArr(m.get("models"))) {
                Map<String, Object> it = MiniJson.asObj(o);
                String mid = MiniJson.str(it, "id", "").trim();
                if (!mid.isEmpty()) list.add(new SettingsProviderModels.ExtraModel(mid, Math.max(0, MiniJson.numInt(it, "contextWindow", 0))));
            }
            return new FetchModelsResult(true, list, msg, "");
        } catch (Exception e) { return new FetchModelsResult(false, List.of(), "", errOf(e.getMessage())); }
    }
    public static LoginStatusResult parseLoginStatusBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, SettingsEnvelope.ResponseContract.DIAGNOSTIC_PAYLOAD, "loggedIn");
        if (!v.ok()) return new LoginStatusResult(false, null, errOf(v.error()));
        return new LoginStatusResult(true, SettingsProviderModels.parseLoginStatusFromObject(v.root()), "");
    }
    public static LoginStartResult parseLoginStartBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid login start object");
            LoginStartInfo info = SettingsProviderModels.parseLoginStartFromObject(m);
            return new LoginStartResult(info.ok(), info, info.ok() ? "" : errOf(info.message()));
        } catch (Exception e) { return new LoginStartResult(false, null, errOf(e.getMessage())); }
    }
    public static OpResult parseLoginCodeBody(String body) { return parseSimpleOpBody(body, 200, ""); }
    public static OpResult parseCancelLoginBody(String body) { return parseSimpleOpBody(body, 200, ""); }
    public static OpResult parseLogoutBody(String body) { return parseLogoutBody(body, 200, ""); }
    public static OpResult parseLogoutBody(String body, int statusCode, String fallbackErr) { return parseSimpleOpBody(body, statusCode, fallbackErr); }
    public static BillingResult parseBillingBody(String body) { return parseBillingBody(body, TimeZone.getDefault()); }
    public static BillingResult parseBillingBody(String body, TimeZone tz) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid billing object");
            BillingSummary b = SettingsProviderModels.parseBillingFromObject(m, tz);
            return b.error().isEmpty() ? new BillingResult(true, b, "") : new BillingResult(false, b, b.error());
        } catch (Exception e) { return new BillingResult(false, null, errOf(e.getMessage())); }
    }
    public static ModelsResult parseModelsBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new ModelsResult(false, ModelsCatalog.EMPTY, errOf(v.error()));
        Map<String, Object> r = v.root();
        List<ModelOption> models = new ArrayList<>();
        for (Object o : MiniJson.asArr(r.get("models"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "").trim();
            if (id.isEmpty()) continue;
            Map<String, Object> eff = MiniJson.asObj(m.get("effort"));
            models.add(new ModelOption(id, MiniJson.str(m, "name", id),
                Math.max(0, MiniJson.numInt(m, "context_window", 0)), Math.max(0, MiniJson.numInt(m, "max_output_tokens", 0)),
                strList(m.get("input_modalities")), MiniJson.bool(m, "configured", false),
                strList(eff.get("supported_levels")), MiniJson.str(eff, "default_level", "")));
        }
        List<ProviderMenuEntry> provs = new ArrayList<>();
        for (Object o : MiniJson.asArr(r.get("providers"))) {
            Map<String, Object> p = MiniJson.asObj(o);
            String id = MiniJson.str(p, "id", "").trim();
            if (id.isEmpty()) continue;
            provs.add(new ProviderMenuEntry(id, MiniJson.str(p, "label", id), MiniJson.str(p, "labelEn", ""),
                MiniJson.bool(p, "login", false), MiniJson.bool(p, "nativeModels", false),
                MiniJson.bool(p, "usable", false), MiniJson.bool(p, "hidden", false),
                MiniJson.bool(p, "noAcpKeyChannel", false), MiniJson.bool(p, "active", false),
                MiniJson.str(p, "keyMode", ""), MiniJson.str(p, "defaultModel", "")));
        }
        ModelsCatalog cat = new ModelsCatalog(
            MiniJson.str(r, "provider", ""), MiniJson.str(r, "listProvider", ""), MiniJson.str(r, "globalProvider", ""),
            MiniJson.str(r, "current", ""), MiniJson.str(r, "defaultModel", ""), MiniJson.bool(r, "nativeModels", false),
            MiniJson.str(r, "effort", ""), MiniJson.str(r, "effortDefault", ""), strList(r.get("effortLevels")),
            Math.max(0, MiniJson.numInt(r, "contextWindow", 0)), Math.max(0, MiniJson.numInt(r, "maxOutputTokens", 0)),
            Math.max(0, MiniJson.numInt(r, "autoCompactWindow", 0)), Math.max(0, MiniJson.numInt(r, "compactLine", 0)),
            Math.max(0, MiniJson.numInt(r, "compactDefault", 0)), MiniJson.bool(r, "acpMode", true),
            Collections.unmodifiableList(models), Collections.unmodifiableList(provs));
        return new ModelsResult(true, cat, "");
    }
    public static SettingsResult parseProviderSettingsBody(String body) {
        try {
            Map<String, Object> root = SettingsEnvelope.requireObjectRoot(body, "invalid settings object");
            if (SettingsEnvelope.isErrorObject(root)) {
                return new SettingsResult(false, 200, ProviderSettingsSnapshot.EMPTY, "",
                    MiniJson.str(root, "error", ""), errOf(SettingsEnvelope.rawMessageOrError(root)));
            }
            ProviderSettingsSnapshot snap = extractSettings(root);
            return new SettingsResult(true, 200, snap, snap.provider(), "", "");
        } catch (Exception e) { return new SettingsResult(false, 0, ProviderSettingsSnapshot.EMPTY, "", "", errOf(e.getMessage())); }
    }
    public static SettingsResult parseSaveSettingsBody(String body) { return parseSaveSettingsBody(body, 200, ""); }
    public static SettingsResult parseSaveSettingsBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR);
        if (v.root() == null) {
            return new SettingsResult(false, statusCode, ProviderSettingsSnapshot.EMPTY, "", "", errOf(v.error()));
        }
        Map<String, Object> m = v.root();
        Map<String, Object> sObj = SettingsEnvelope.optionalNestedSettings(m);
        ProviderSettingsSnapshot snap = (sObj != null && !sObj.isEmpty()) ? extractSettings(m)
            : (v.ok() && SettingsEnvelope.hasFlatProviderSettings(m) ? extractSettings(m) : ProviderSettingsSnapshot.EMPTY);
        return new SettingsResult(v.ok(), statusCode, snap, MiniJson.str(m, "provider", snap.provider()),
            v.errorCode(), v.ok() ? "" : errOf(v.error()));
    }
    private static OpResult parseSimpleOpBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR);
        if (v.root() == null) return new OpResult(false, statusCode, "", "", errOf(v.error()));
        String msg = !v.message().isEmpty() ? v.message() : MiniJson.str(v.root(), "output", "");
        return new OpResult(v.ok(), statusCode, msg, v.errorCode(), v.ok() ? "" : errOf(v.error()));
    }
    private static ProviderSettingsSnapshot extractSettings(Map<String, Object> root) {
        Map<String, Object> m = SettingsEnvelope.settingsPayload(root);
        String prov = MiniJson.str(m, "provider", MiniJson.str(root, "provider", ""));
        return new ProviderSettingsSnapshot(prov, MiniJson.str(m, "model", ""),
            MiniJson.str(m, "effort", ""), MiniJson.str(m, "titleModel", ""),
            Math.max(0, MiniJson.numInt(m, "autoCompactWindow", 0)), strList(SettingsEnvelope.hiddenProvidersRaw(m)));
    }

    private static List<String> strList(Object raw) {
        List<Object> arr = MiniJson.asArr(raw);
        if (arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (Object o : arr) if (o instanceof String s && !s.isEmpty()) out.add(s);
        return Collections.unmodifiableList(out);
    }

    private static String urlEncode(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20"); }
        catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }

    private static String errOf(String s) { return s == null || s.isEmpty() ? "?" : s; }
}
