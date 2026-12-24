package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.CodexLoginModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SecretScrubber;
import ha.chi.neo.ui.model.SettingsEnvelope;
import ha.chi.neo.ui.model.UiBlock;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Codnexture 认证与中转站网关客户端（零 View / WebView 依赖）：
 * 经 NativeHostBridge 签名通道（DevBridgeClient）封装 Codex Device Code 启动/轮询/取消、
 * API Key 保存与连通性测试、以及第三方中转站配置 Fail-Closed 校验。
 */
public final class SettingsLoginClient {
    public static final String WIRE_API_RESPONSES = "responses";
    public static final String WIRE_API_CHAT_COMPLETIONS = "chat_completions";

    private static final int TIMEOUT_STD_MS = 12_000;
    private static final int TIMEOUT_DEVICE_START_MS = 25_000;
    private static final int TIMEOUT_TEST_MS = 30_000;
    private static final int TIMEOUT_INSTALL_MS = 180_000;

    private SettingsLoginClient() {}

    /** Device Code 启动返回结果。 */
    public record DeviceCodeStartResult(boolean ok, int statusCode, CodexLoginModels.DeviceCodeState state, String error) {
        public DeviceCodeStartResult { error = UiBlock.safe(error); }
    }

    /** Device Code 轮询状态枚举。 */
    public enum PollStatus { PENDING, SLOW_DOWN, SUCCEEDED, EXPIRED, CANCELLED, FAILED }

    /** Device Code 轮询返回结果。 */
    public record DeviceCodePollResult(
        boolean ok, int statusCode, PollStatus status, int intervalSec, String accountLabel, String error
    ) {
        public DeviceCodePollResult {
            status = status == null ? PollStatus.FAILED : status;
            intervalSec = Math.max(0, intervalSec);
            accountLabel = UiBlock.safe(accountLabel).trim();
            error = UiBlock.safe(error);
        }
    }

    /** 通用操作回执（取消登录 / 保存 API Key）。 */
    public record OpResult(boolean ok, int statusCode, String message, String errorCode, String error, String baseUrl, String providerId) {
        public OpResult(boolean ok, int statusCode, String message, String errorCode, String error) { this(ok, statusCode, message, errorCode, error, "", ""); }
        public OpResult(boolean ok, int statusCode, String message, String errorCode, String error, String baseUrl) { this(ok, statusCode, message, errorCode, error, baseUrl, ""); }
        public OpResult {
            message = UiBlock.safe(message); errorCode = UiBlock.safe(errorCode);
            error = UiBlock.safe(error); baseUrl = UiBlock.safe(baseUrl).trim(); providerId = UiBlock.safe(providerId).trim();
        }
        public boolean isBusy() { return statusCode == 409 || "busy".equals(errorCode); }
    }

    /** API Key / 中转站连通性探测结果。 */
    public record ConnectionTestResult(
        boolean ok, int upstreamStatus, long latencyMs, String detectedWireApi, String message, String error
    ) {
        public ConnectionTestResult {
            upstreamStatus = Math.max(0, upstreamStatus);
            latencyMs = Math.max(0L, latencyMs);
            detectedWireApi = UiBlock.safe(detectedWireApi).trim();
            message = UiBlock.safe(message);
            error = UiBlock.safe(error);
        }
    }

    /** 中转站配置本地 Fail-Closed 校验结果（纯 JVM 可测）。 */
    public record RelayValidationResult(
        boolean valid, String normalizedBaseUrl, String wireApi,
        boolean requiresLocalResponsesProxy, List<String> warnings, String error
    ) {
        public RelayValidationResult {
            normalizedBaseUrl = UiBlock.safe(normalizedBaseUrl);
            wireApi = UiBlock.safe(wireApi);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            error = UiBlock.safe(error);
        }
    }

    /** 检查宿主是否已完成签名网关身份证明。 */
    public static boolean hasSignedGatewayReady() {
        return NativeHostBridge.hasProvedGatewayCredentials();
    }

    /** 构造 Device Code 轮询路径（严格不使用 API 33 StandardCharsets 重载）。 */
    public static String buildDevicePollPath(String deviceAuthId) {
        String id = UiBlock.safe(deviceAuthId).trim();
        if (id.isEmpty()) return "/api/codex/login/device/poll";
        return "/api/codex/login/device/poll?id=" + urlEncodeUtf8(id);
    }

    /** 发起 Codex Device Code 认证流程（POST 写操作绝不自动重试）。 */
    public static DeviceCodeStartResult startDeviceCode(Context ctx, long nowElapsedMs) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/codex/login/device/start", Map.of(), TIMEOUT_DEVICE_START_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseDeviceCodeStartBody(res.body(), res.statusCode(), res.error(), nowElapsedMs);
        return new DeviceCodeStartResult(false, res.statusCode(), CodexLoginModels.DeviceCodeState.idle(), errOf(res.error()));
    }

    /** 轮询 Codex Device Code 授权结果（只读 GET）。 */
    public static DeviceCodePollResult pollDeviceCode(Context ctx, String deviceAuthId) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, buildDevicePollPath(deviceAuthId), TIMEOUT_STD_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseDeviceCodePollBody(res.body(), res.statusCode(), res.error());
        return new DeviceCodePollResult(false, res.statusCode(), PollStatus.FAILED, 0, "", errOf(res.error()));
    }

    /** 取消进行中的 Codex Device Code 登录。 */
    public static OpResult cancelDeviceCode(Context ctx, String deviceAuthId) {
        Map<String, Object> body = new LinkedHashMap<>();
        String id = UiBlock.safe(deviceAuthId).trim();
        if (!id.isEmpty()) body.put("deviceAuthId", id);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/codex/login/device/cancel", body, TIMEOUT_STD_MS);
        return parseOpBody(res.body(), res.statusCode(), res.error());
    }

    /** 保存 Codex API Key（可选自定义兼容接口与协议形态，保存前强制校验）。 */
    public static OpResult saveApiKey(Context ctx, String providerId, String apiKey, String baseUrl, String wireApi) {
        return saveApiKey(ctx, providerId, apiKey, baseUrl, wireApi, false, null, null, null, null, false);
    }
    public static OpResult saveApiKey(
        Context ctx, String providerId, String apiKey, String baseUrl, String wireApi,
        boolean allowEmptyKey, String defaultModel, List<Map<String, Object>> extraModels
    ) { return saveApiKey(ctx, providerId, apiKey, baseUrl, wireApi, allowEmptyKey, defaultModel, extraModels, null, null, false); }
    public static OpResult saveApiKey(
        Context ctx, String providerId, String apiKey, String baseUrl, String wireApi,
        boolean allowEmptyKey, String defaultModel, List<Map<String, Object>> extraModels, Integer contextWindow
    ) { return saveApiKey(ctx, providerId, apiKey, baseUrl, wireApi, allowEmptyKey, defaultModel, extraModels, contextWindow, null, false); }
    public static OpResult saveApiKey(
        Context ctx, String providerId, String apiKey, String baseUrl, String wireApi,
        boolean allowEmptyKey, String defaultModel, List<Map<String, Object>> extraModels, Integer contextWindow,
        String label, boolean create
    ) {
        String key = UiBlock.safe(apiKey).trim();
        if (key.isEmpty() && (!allowEmptyKey || create)) return new OpResult(false, 0, "", "empty_api_key", NativeHostBridge.t("先把 API Key 粘进来再保存"));
        if (!key.isEmpty() && hasControlOrWhitespace(key)) return new OpResult(false, 0, "", "invalid_api_key", NativeHostBridge.t("API Key 不能包含空格或控制字符"));
        String cleanUrl = UiBlock.safe(baseUrl).trim(), normWire = normalizeWireApi(wireApi);
        if (create && cleanUrl.isEmpty()) return new OpResult(false, 0, "", "invalid_relay_config", NativeHostBridge.t("还没填接口地址"));
        if (!cleanUrl.isEmpty()) {
            RelayValidationResult check = validateRelayConfig(cleanUrl, key.isEmpty() ? "placeholder-key" : key, normWire);
            if (!check.valid()) return new OpResult(false, 0, "", "invalid_relay_config", check.error());
            cleanUrl = check.normalizedBaseUrl(); normWire = check.wireApi();
        }
        Map<String, Object> payload = buildProviderSavePayload(providerId, cleanUrl, key, normWire, defaultModel, extraModels, contextWindow, label, create);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/codex/provider/save", payload, TIMEOUT_STD_MS);
        return parseOpBody(res.body(), res.statusCode(), res.error());
    }

    /** 清除指定 Codex 厂商已保存的 API Key（clearKey=true）。 */
    public static OpResult clearApiKey(Context ctx, String providerId) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/codex/provider/save", buildClearKeyPayload(providerId), TIMEOUT_STD_MS);
        return parseOpBody(res.body(), res.statusCode(), res.error());
    }

    /** 读取 /api/codex/login/status 原始响应体（含账户与限流配额快照）。 */
    public static DevBridgeClient.FetchResult fetchCodexLoginStatusRaw(Context ctx, boolean refresh) {
        return DevBridgeClient.getJsonWithAutoRefresh(ctx, refresh ? "/api/codex/login/status?refresh=1" : "/api/codex/login/status", TIMEOUT_STD_MS);
    }

    /** 测试 Codex API Key 或自定义兼容接口连通性。 */
    public static ConnectionTestResult testApiKey(Context ctx, String providerId, String apiKey, String baseUrl, String wireApi) {
        return testApiKey(ctx, providerId, apiKey, baseUrl, wireApi, false);
    }
    public static ConnectionTestResult testApiKey(Context ctx, String providerId, String apiKey, String baseUrl, String wireApi, boolean draft) {
        String cleanUrl = UiBlock.safe(baseUrl).trim(), key = UiBlock.safe(apiKey).trim(), normWire = normalizeWireApi(wireApi);
        if (!cleanUrl.isEmpty()) {
            RelayValidationResult check = validateRelayConfig(cleanUrl, key.isEmpty() ? "placeholder-key" : key, normWire);
            if (!check.valid()) return new ConnectionTestResult(false, 0, 0L, normWire, "", check.error());
            cleanUrl = check.normalizedBaseUrl(); normWire = check.wireApi();
        }
        Map<String, Object> payload = buildProviderTestPayload(providerId, cleanUrl, key, normWire, draft);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/codex/provider/test", payload, TIMEOUT_TEST_MS);
        return parseConnectionTestBody(res.body(), res.statusCode(), res.error());
    }

    /** 通过网关路由触发 16KB Codex CLI 多路并发安装/校验（force=true 时强制重装）。 */
    public static OpResult installCodex(Context ctx, boolean force) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (force) body.put("force", true);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/codex/install", body, TIMEOUT_INSTALL_MS);
        return parseOpBody(res.body(), res.statusCode(), res.error());
    }

    /**
     * 校验第三方中转站配置（Fail-Closed）：
     * - 仅允许 https://（或本地回环 http://127.0.0.1 / localhost / [::1] 并附告警）；
     * - 拒绝 URL 内嵌 user:pass@ 凭据、查询串/片段与控制字符；
     * - 识别 wireApi 为 chat_completions 时自动标记需要本地 Responses 兼容转译代理。
     */
    public static RelayValidationResult validateRelayConfig(String baseUrl, String apiKey, String wireApi) {
        String rawUrl = UiBlock.safe(baseUrl).trim();
        String key = UiBlock.safe(apiKey).trim();
        String normWire = normalizeWireApi(wireApi);
        if (rawUrl.isEmpty()) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("还没填接口地址"));
        }
        if (hasControlOrWhitespace(rawUrl)) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("接口地址不能包含空格或控制字符"));
        }
        if (key.isEmpty() || hasControlOrWhitespace(key)) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("API Key 不能为空或包含非法字符"));
        }
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException e) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("接口地址格式不正确"));
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("接口地址要以 http:// 或 https:// 开头"));
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("接口地址里不能带账号口令"));
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("接口地址不能包含查询参数或锚点"));
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) {
            return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("接口地址格式不正确"));
        }
        boolean loopback = isLoopbackHost(host);
        List<String> warnings = new ArrayList<>();
        if ("http".equals(scheme)) {
            if (!loopback) {
                return new RelayValidationResult(false, "", normWire, false, List.of(), NativeHostBridge.t("非本机回环地址仅支持 https://"));
            }
            warnings.add("loopback_plaintext_http");
        }
        String normalized = stripTrailingSlashes(rawUrl);
        boolean needsProxy = WIRE_API_CHAT_COMPLETIONS.equals(normWire);
        if (needsProxy) {
            warnings.add("requires_local_responses_proxy");
        }
        return new RelayValidationResult(true, normalized, normWire, needsProxy, Collections.unmodifiableList(warnings), "");
    }

    /** 构造 provider 保存/测试请求载荷。 */
    public static Map<String, Object> buildProviderSavePayload(String providerId, String baseUrl, String apiKey, String wireApi) {
        return buildProviderSavePayload(providerId, baseUrl, apiKey, wireApi, null, null, null, null, false);
    }
    public static Map<String, Object> buildProviderSavePayload(
        String providerId, String baseUrl, String apiKey, String wireApi, String defaultModel, List<Map<String, Object>> extraModels
    ) { return buildProviderSavePayload(providerId, baseUrl, apiKey, wireApi, defaultModel, extraModels, null, null, false); }
    public static Map<String, Object> buildProviderSavePayload(
        String providerId, String baseUrl, String apiKey, String wireApi,
        String defaultModel, List<Map<String, Object>> extraModels, Integer contextWindow
    ) { return buildProviderSavePayload(providerId, baseUrl, apiKey, wireApi, defaultModel, extraModels, contextWindow, null, false); }
    public static Map<String, Object> buildProviderSavePayload(
        String providerId, String baseUrl, String apiKey, String wireApi,
        String defaultModel, List<Map<String, Object>> extraModels, Integer contextWindow, String label, boolean create
    ) {
        Map<String, Object> map = new LinkedHashMap<>();
        String pid = UiBlock.safe(providerId).trim();
        if (create) { map.put("create", Boolean.TRUE); if (!pid.isEmpty()) map.put("id", pid); }
        else map.put("id", pid.isEmpty() ? "codex-custom" : pid);
        if (baseUrl != null) { String url = baseUrl.trim(); map.put("baseUrl", url.isEmpty() ? "" : stripTrailingSlashes(url)); }
        String key = UiBlock.safe(apiKey).trim();
        if (!key.isEmpty()) map.put("apiKey", key);
        map.put("wireApi", normalizeWireApi(wireApi));
        if (label != null) map.put("label", label.trim());
        if (defaultModel != null) map.put("defaultModel", defaultModel.trim());
        if (extraModels != null) map.put("extraModels", extraModels);
        if (contextWindow != null) map.put("contextWindow", contextWindow > 0 ? contextWindow : 0);
        return Collections.unmodifiableMap(map);
    }
    public static Map<String, Object> buildProviderTestPayload(String providerId, String baseUrl, String apiKey, String wireApi, boolean draft) {
        Map<String, Object> map = new LinkedHashMap<>();
        String pid = UiBlock.safe(providerId).trim();
        if (draft) { map.put("id", ""); map.put("draft", Boolean.TRUE); }
        else map.put("id", pid.isEmpty() ? "codex-custom" : pid);
        if (baseUrl != null) { String url = baseUrl.trim(); map.put("baseUrl", url.isEmpty() ? "" : stripTrailingSlashes(url)); }
        String key = UiBlock.safe(apiKey).trim();
        if (!key.isEmpty()) map.put("apiKey", key);
        map.put("wireApi", normalizeWireApi(wireApi));
        return Collections.unmodifiableMap(map);
    }

    /** 构造清除 API Key 的请求载荷（clearKey=true）。 */
    public static Map<String, Object> buildClearKeyPayload(String providerId) {
        Map<String, Object> map = new LinkedHashMap<>();
        String pid = UiBlock.safe(providerId).trim();
        map.put("id", pid.isEmpty() ? "codex-custom" : pid);
        map.put("clearKey", true);
        return Collections.unmodifiableMap(map);
    }

    // ── 纯 JVM 可测静态响应解析器 ──

    public static DeviceCodeStartResult parseDeviceCodeStartBody(
        String body, int statusCode, String fallbackErr, long nowElapsedMs
    ) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR
        );
        if (!v.ok() || v.root() == null) {
            return new DeviceCodeStartResult(
                false, statusCode, CodexLoginModels.DeviceCodeState.idle(), scrubErr(v.error())
            );
        }
        Map<String, Object> m = v.root();
        String userCode = MiniJson.str(m, "userCode", MiniJson.str(m, "user_code", "")).trim();
        String verifyUri = MiniJson.str(m, "verificationUri", MiniJson.str(m, "verification_uri", "")).trim();
        String verifyComplete = MiniJson.str(
            m, "verificationUriComplete", MiniJson.str(m, "verification_uri_complete", "")
        ).trim();
        String authId = MiniJson.str(m, "deviceAuthId", MiniJson.str(m, "device_auth_id", "")).trim();
        long expiresIn = MiniJson.numLong(m, "expiresInSec", MiniJson.numLong(m, "expires_in", 900L));
        int interval = MiniJson.numInt(m, "intervalSec", MiniJson.numInt(m, "interval", CodexLoginModels.DEFAULT_INTERVAL_SEC));
        if (userCode.isEmpty() || (verifyUri.isEmpty() && verifyComplete.isEmpty())) {
            return new DeviceCodeStartResult(
                false, statusCode, CodexLoginModels.DeviceCodeState.idle(), "incomplete device code response"
            );
        }
        CodexLoginModels.DeviceCodeState state = CodexLoginModels.DeviceCodeState.issued(
            authId, userCode, verifyUri, verifyComplete, expiresIn, interval, nowElapsedMs
        );
        return new DeviceCodeStartResult(true, statusCode, state, "");
    }

    public static DeviceCodePollResult parseDeviceCodePollBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.DIAGNOSTIC_PAYLOAD
        );
        if (!v.ok() || v.root() == null) {
            return new DeviceCodePollResult(false, statusCode, PollStatus.FAILED, 0, "", scrubErr(v.error()));
        }
        Map<String, Object> m = v.root();
        String rawStatus = MiniJson.str(m, "status", "").trim().toLowerCase(Locale.ROOT);
        int interval = Math.max(0, MiniJson.numInt(m, "intervalSec", MiniJson.numInt(m, "interval", 0)));
        String account = MiniJson.str(m, "accountLabel", MiniJson.str(m, "email", "")).trim();
        String err = scrubErr(MiniJson.str(m, "error", MiniJson.str(m, "message", "")));
        PollStatus st = switch (rawStatus) {
            case "pending", "authorization_pending" -> PollStatus.PENDING;
            case "slow_down" -> PollStatus.SLOW_DOWN;
            case "succeeded", "success", "authorized" -> PollStatus.SUCCEEDED;
            case "expired", "expired_token" -> PollStatus.EXPIRED;
            case "cancelled", "canceled", "access_denied" -> PollStatus.CANCELLED;
            default -> PollStatus.FAILED;
        };
        return new DeviceCodePollResult(true, statusCode, st, interval, account, st == PollStatus.FAILED ? errOf(err) : err);
    }

    public static OpResult parseOpBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR);
        if (v.root() == null) return new OpResult(false, statusCode, "", "", scrubErr(errOf(v.error())));
        String savedBase = MiniJson.str(v.root(), "baseUrl", "").trim();
        String savedId = MiniJson.str(v.root(), "id", "").trim();
        return new OpResult(v.ok(), statusCode, scrubErr(v.message()), v.errorCode(), v.ok() ? "" : scrubErr(errOf(v.error())), savedBase, savedId);
    }

    public static ConnectionTestResult parseConnectionTestBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR
        );
        if (v.root() == null) {
            return new ConnectionTestResult(false, statusCode, 0L, "", "", scrubErr(errOf(v.error())));
        }
        Map<String, Object> m = v.root();
        int upstream = Math.max(0, MiniJson.numInt(m, "upstreamStatus", MiniJson.numInt(m, "status", statusCode)));
        long latency = Math.max(0L, MiniJson.numLong(m, "latencyMs", 0L));
        String wire = normalizeWireApi(MiniJson.str(m, "detectedWireApi", MiniJson.str(m, "wireApi", "")));
        boolean ok = v.ok() && (!m.containsKey("ok") || MiniJson.bool(m, "ok", false));
        String msg = scrubErr(MiniJson.str(m, "message", ""));
        String err = ok ? "" : scrubErr(errOf(!v.error().isEmpty() ? v.error() : msg));
        return new ConnectionTestResult(ok, upstream, latency, wire, msg, err);
    }

    public static String normalizeWireApi(String wireApi) {
        String s = UiBlock.safe(wireApi).trim().toLowerCase(Locale.ROOT);
        if ("chat".equals(s) || "chat_completions".equals(s) || "chat-completions".equals(s)) {
            return WIRE_API_CHAT_COMPLETIONS;
        }
        return WIRE_API_RESPONSES;
    }

    public static boolean isLoopbackHost(String host) {
        String h = UiBlock.safe(host).trim().toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "[::1]".equals(h);
    }

    private static boolean hasControlOrWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private static String stripTrailingSlashes(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') end--;
        return url.substring(0, end);
    }

    private static String urlEncodeUtf8(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String scrubErr(String raw) {
        return SecretScrubber.scrub(UiBlock.safe(raw));
    }

    private static String errOf(String s) {
        String clean = UiBlock.safe(s).trim();
        return clean.isEmpty() ? "?" : clean;
    }
}
