package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SecretScrubber;
import ha.chi.neo.ui.model.SettingsEnvelope;
import ha.chi.neo.ui.model.UiBlock;

import java.util.Map;

/**
 * Codnexture 账户 OAuth / 状态 / 登出客户端（与 gateway/gw/codex-routes.mjs 1:1 对齐）。
 */
public final class CodexAccountClient {
    private static final int TIMEOUT_STD_MS = 12_000;
    private static final int TIMEOUT_START_MS = 25_000;

    private CodexAccountClient() {}

    public record OAuthStartResult(
        boolean ok,
        int statusCode,
        String loginId,
        String authUrl,
        long expiresInSec,
        int intervalSec,
        String error
    ) {
        public OAuthStartResult {
            loginId = UiBlock.safe(loginId).trim();
            authUrl = UiBlock.safe(authUrl).trim();
            expiresInSec = Math.max(60L, expiresInSec);
            intervalSec = Math.max(2, intervalSec);
            error = UiBlock.safe(error);
        }
    }

    public record AccountStatusResult(
        boolean ok,
        boolean loggedIn,
        String authMode,
        String accountLabel,
        boolean hasApiKey,
        String baseUrl,
        String wireApi,
        String error
    ) {
        public AccountStatusResult {
            authMode = UiBlock.safe(authMode).trim();
            accountLabel = UiBlock.safe(accountLabel).trim();
            baseUrl = UiBlock.safe(baseUrl).trim();
            wireApi = SettingsLoginClient.normalizeWireApi(wireApi);
            error = UiBlock.safe(error);
        }
    }

    /** 发起 ChatGPT 浏览器 OAuth 登录（127.0.0.1:1455 本地回调）。 */
    public static OAuthStartResult startBrowserOAuth(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/codex/login/oauth/start", Map.of(), TIMEOUT_START_MS
        );
        return parseOAuthStartBody(res.body(), res.statusCode(), res.error());
    }

    /** 查询当前 Codex 账户登录态与已保存中转站摘要。 */
    public static AccountStatusResult fetchLoginStatus(Context ctx, boolean refresh) {
        String path = refresh ? "/api/codex/login/status?refresh=1" : "/api/codex/login/status";
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, TIMEOUT_STD_MS);
        return parseAccountStatusBody(res.body(), res.statusCode(), res.error());
    }

    /** 退出 Codex / ChatGPT 登录并清理本地凭据与进程池分片。 */
    public static SettingsLoginClient.OpResult logoutCodex(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/codex/login/logout", Map.of(), TIMEOUT_STD_MS
        );
        return SettingsLoginClient.parseOpBody(res.body(), res.statusCode(), res.error());
    }

    public static OAuthStartResult parseOAuthStartBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR
        );
        if (!v.ok() || v.root() == null) {
            return new OAuthStartResult(false, statusCode, "", "", 900L, 3, scrub(v.error()));
        }
        Map<String, Object> m = v.root();
        String id = MiniJson.str(m, "loginId", MiniJson.str(m, "deviceAuthId", "")).trim();
        String url = MiniJson.str(m, "authUrl", MiniJson.str(m, "verificationUri", "")).trim();
        long exp = MiniJson.numLong(m, "expiresInSec", 900L);
        int iv = MiniJson.numInt(m, "intervalSec", 3);
        if (id.isEmpty() || url.isEmpty()) {
            return new OAuthStartResult(false, statusCode, "", "", 900L, 3, "incomplete oauth response");
        }
        return new OAuthStartResult(true, statusCode, id, url, exp, iv, "");
    }

    public static AccountStatusResult parseAccountStatusBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(
            body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR
        );
        if (!v.ok() || v.root() == null) {
            return new AccountStatusResult(false, false, "", "", false, "", "", scrub(v.error()));
        }
        Map<String, Object> m = v.root();
        return new AccountStatusResult(
            true,
            MiniJson.bool(m, "loggedIn", false),
            MiniJson.str(m, "authMode", ""),
            MiniJson.str(m, "accountLabel", MiniJson.str(m, "email", "")),
            MiniJson.bool(m, "hasApiKey", false),
            MiniJson.str(m, "baseUrl", ""),
            MiniJson.str(m, "wireApi", SettingsLoginClient.WIRE_API_RESPONSES),
            ""
        );
    }

    private static String scrub(String raw) {
        String s = SecretScrubber.scrub(UiBlock.safe(raw)).trim();
        return s.isEmpty() ? "?" : s;
    }
}
