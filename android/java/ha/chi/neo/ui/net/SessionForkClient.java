package ha.chi.neo.ui.net;

import android.content.Context;
import android.net.Uri;

import ha.chi.neo.ui.model.MiniJson;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话分叉（POST /api/session/:id/fork）与按轮撤回（POST /api/session/:id/rewind）客户端。
 * 零 Android View 依赖，统一经 DevBridgeClient 签名请求网关。
 */
public final class SessionForkClient {
    public record ForkResult(
        boolean ok,
        int statusCode,
        String sessionId,
        String title,
        String cwd,
        boolean truncatedEarlier,
        boolean engineTruncated,
        String message
    ) {}

    public record RewindResult(
        boolean ok,
        int statusCode,
        String undo,
        String restoredText,
        int removed,
        boolean backendReverted,
        String txStatus,
        String code,
        String operationId,
        String message
    ) {}

    public record ReconcileResult(
        boolean ok,
        int statusCode,
        String status,
        boolean locked,
        String message
    ) {}

    public record HistoryTxResult(
        boolean ok,
        int statusCode,
        boolean locked,
        boolean corrupt,
        String txStatus,
        String message
    ) {}

    private SessionForkClient() {}

    public static ForkResult forkSession(
        Context ctx,
        String sessionId,
        String userText,
        int after,
        String uuid
    ) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new ForkResult(false, 400, "", "", "", false, false, "会话为空");
        }
        Map<String, Object> body = buildTurnBody(userText, after, uuid);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/fork", body, 35000);
        if (!res.ok()) {
            boolean engineTruncated = false;
            try { engineTruncated = MiniJson.bool(MiniJson.asObj(MiniJson.parse(res.body())), "engineTruncated", false); }
            catch (Exception ignored) { /* 忽略非 JSON 错误体 */ }
            return new ForkResult(false, res.statusCode(), "", "", "", false, engineTruncated, extractErr(res));
        }
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            String newId = MiniJson.str(m, "sessionId", "");
            if (newId.isEmpty()) {
                return new ForkResult(false, res.statusCode(), "", "", "", false, false, extractErr(res));
            }
            return new ForkResult(
                true,
                res.statusCode(),
                newId,
                MiniJson.str(m, "title", ""),
                MiniJson.str(m, "cwd", ""),
                MiniJson.bool(m, "truncatedEarlier", false),
                MiniJson.bool(m, "engineTruncated", false),
                ""
            );
        } catch (Exception e) {
            return new ForkResult(false, res.statusCode(), "", "", "", false, false, e.getMessage());
        }
    }

    public static RewindResult rewindTurn(
        Context ctx,
        String sessionId,
        String userText,
        int after,
        String uuid
    ) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new RewindResult(false, 400, "", "", 0, false, "", "", "", "会话为空");
        }
        Map<String, Object> body = buildTurnBody(userText, after, uuid);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/rewind", body, 15000);
        if (!res.ok()) {
            boolean backendReverted = false;
            String txStatus = "", code = "", operationId = "";
            try {
                Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
                backendReverted = MiniJson.bool(m, "backendReverted", false);
                txStatus = MiniJson.str(m, "txStatus", "");
                code = MiniJson.str(m, "code", "");
                operationId = MiniJson.str(m, "operationId", "");
            } catch (Exception ignored) { /* 忽略非 JSON 错误体 */ }
            return new RewindResult(false, res.statusCode(), "", "", 0, backendReverted, txStatus, code, operationId, extractErr(res));
        }
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            return new RewindResult(
                true,
                res.statusCode(),
                MiniJson.str(m, "undo", ""),
                MiniJson.str(m, "restoredText", ""),
                MiniJson.numInt(m, "removed", 0),
                MiniJson.bool(m, "backendReverted", false),
                MiniJson.str(m, "txStatus", ""),
                MiniJson.str(m, "code", ""),
                MiniJson.str(m, "operationId", ""),
                ""
            );
        } catch (Exception e) {
            return new RewindResult(false, res.statusCode(), "", "", 0, false, "", "", "", e.getMessage());
        }
    }

    public static ReconcileResult reconcileHistoryTx(Context ctx, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new ReconcileResult(false, 400, "", false, "会话为空");
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/reconcile", new LinkedHashMap<>(), 15000);
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            boolean ok = res.ok() && MiniJson.bool(m, "ok", true);
            String status = MiniJson.str(m, "status", "");
            boolean locked = MiniJson.bool(m, "locked", !ok);
            return new ReconcileResult(ok, res.statusCode(), status, locked, ok ? "" : extractErr(res));
        } catch (Exception e) {
            return new ReconcileResult(false, res.statusCode(), "", true, extractErr(res));
        }
    }

    public static HistoryTxResult fetchHistoryTx(Context ctx, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new HistoryTxResult(false, 400, false, false, "", "会话为空");
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/tx", 8000);
        if (!res.ok()) {
            return new HistoryTxResult(false, res.statusCode(), false, false, "", extractErr(res));
        }
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            boolean corrupt = MiniJson.bool(m, "corrupt", false);
            String txStatus = MiniJson.str(m, "txStatus", "");
            boolean locked = MiniJson.bool(m, "locked", corrupt || !txStatus.isEmpty());
            return new HistoryTxResult(true, res.statusCode(), locked, corrupt, txStatus, "");
        } catch (Exception e) {
            return new HistoryTxResult(false, res.statusCode(), false, false, "", extractErr(res));
        }
    }

    private static Map<String, Object> buildTurnBody(String userText, int after, String uuid) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userText", userText == null ? "" : userText);
        body.put("after", Math.max(0, after));
        body.put("uuid", uuid == null ? "" : uuid);
        return body;
    }

    private static String extractErr(DevBridgeClient.FetchResult res) {
        String msg = res.error() == null ? "" : res.error();
        try {
            String serverMsg = MiniJson.str(MiniJson.asObj(MiniJson.parse(res.body())), "message", "");
            if (!serverMsg.isEmpty()) msg = serverMsg;
        } catch (Exception ignored) { /* 非 JSON 错误体沿用原生 error */ }
        return msg.isEmpty() ? "操作失败" : msg;
    }
}
