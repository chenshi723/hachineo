package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 超大/超限会话分级恢复客户端（POST /api/codex/session/recover）。
 * 零 Android View 依赖，统一经 DevBridgeClient 签名请求网关。
 */
public final class SessionRecoveryClient {
    public record RecoveryResult(
        boolean ok,
        int statusCode,
        boolean cancelled,
        String recoveredKind,
        String originalSessionId,
        String newSessionId,
        String title,
        String cwd,
        String summary,
        boolean preservedOriginal,
        String error,
        String message
    ) {}

    private SessionRecoveryClient() {}

    public static Map<String, Object> buildRecoverBody(String sessionId, String mode, String cwd) {
        Map<String, Object> body = new LinkedHashMap<>();
        String normMode = ("compact".equals(mode) || "new_session".equals(mode)) ? mode : "auto";
        body.put("sessionId", sessionId == null ? "" : sessionId);
        body.put("mode", normMode);
        if (cwd != null && !cwd.isEmpty()) body.put("cwd", cwd);
        return body;
    }

    public static RecoveryResult recoverSession(Context ctx, String sessionId, String mode, String cwd) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new RecoveryResult(false, 400, false, "none", "", "", "", "", "", true, "invalid_session_id", DevBridgeClient.errEmptySession());
        }
        Map<String, Object> body = buildRecoverBody(sessionId, mode, cwd);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/codex/session/recover", body, 60000);
        return parseRecoverResponse(res.statusCode(), res.body(), res.error(), sessionId);
    }

    public static RecoveryResult parseRecoverResponse(int statusCode, String rawBody, String fallbackErr, String origSessionId) {
        if (rawBody == null || rawBody.isEmpty()) {
            return new RecoveryResult(false, statusCode, statusCode == 499, "none",
                origSessionId == null ? "" : origSessionId, "", "", "", "", true,
                "empty_response", fallbackErr == null || fallbackErr.isEmpty() ? NativeHostBridge.t("恢复请求失败") : fallbackErr);
        }
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(rawBody));
            boolean ok = MiniJson.bool(m, "ok", statusCode >= 200 && statusCode < 300);
            boolean cancelled = MiniJson.bool(m, "cancelled", statusCode == 499);
            String kind = MiniJson.str(m, "recoveredKind", "none");
            String origId = MiniJson.str(m, "originalSessionId", origSessionId == null ? "" : origSessionId);
            String newId = MiniJson.str(m, "newSessionId", "");
            String title = MiniJson.str(m, "title", "");
            String cwd = MiniJson.str(m, "cwd", "");
            String summary = MiniJson.str(m, "summary", "");
            boolean preserved = MiniJson.bool(m, "preservedOriginal", true);
            String err = MiniJson.str(m, "error", "");
            String msg = MiniJson.str(m, "message", "");
            if (msg.isEmpty() && !ok) msg = fallbackErr == null || fallbackErr.isEmpty() ? err : fallbackErr;
            return new RecoveryResult(ok, statusCode, cancelled, kind, origId, newId, title, cwd, summary, preserved, err, msg);
        } catch (Exception e) {
            return new RecoveryResult(false, statusCode, false, "none",
                origSessionId == null ? "" : origSessionId, "", "", "", "", true,
                "parse_error", e.getMessage() == null ? NativeHostBridge.t("解析恢复结果失败") : e.getMessage());
        }
    }
}
