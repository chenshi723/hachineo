package ha.chi.neo.ui.net;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import ha.chi.neo.NativeHostBridge;

import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerQuotaCodec;
import ha.chi.neo.ui.model.DrawerCodec;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.MiniJson;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P2 原生聊天业务写操作与辅助数据客户端（发送/停止/插话/权限/队列/中断/模型额度/补全/上传/截屏/子代理）。
 * 零 Android View 依赖，全部写接口经 DevBridgeClient 自动刷新凭据并携带 X-CC-Sig 签名。
 */
public final class NativeActionClient {
    private static final String TAG = "hachineo-native-act";

    public record SendResult(boolean ok, String runId, boolean started, boolean injected, boolean duplicate, int statusCode, String error) {}

    public record SimpleResult(boolean ok, int statusCode, String message, String rawBody) {}

    public record PermModeResult(boolean ok, String mode, String wanted, boolean live, boolean saved, String error) {}

    public record UploadResult(boolean ok, ComposerModels.AttachmentItem item, String error) {}

    public record AgentsResult(boolean ok, List<DrawerModels.AgentRecord> agents, String error) {}

    public record AgentStepsResult(boolean ok, List<DrawerModels.AgentStepItem> steps, boolean more, String error) {}

    public record LoginStartResult(boolean ok, boolean alreadyLoggedIn, String url, String method, String hint, String message) {}

    private NativeActionClient() {}

    public static SendResult sendChat(
        Context ctx, String message, String idem, String sessionId,
        String followRunId, Map<String, Object> pendingPin, String cid, String mode
    ) {
        return sendChat(ctx, message, idem, sessionId, followRunId, pendingPin, cid, mode, null);
    }

    public static Map<String, Object> buildChatBody(
        String message, String idem, String sessionId,
        String followRunId, Map<String, Object> pendingPin, String cid, String mode, String projectId
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message == null ? "" : message);
        body.put("idem", idem == null ? "" : idem);
        body.put("sessionId", sessionId == null || sessionId.isEmpty() ? null : sessionId);
        body.put("follow", (sessionId == null || sessionId.isEmpty()) && followRunId != null && !followRunId.isEmpty() ? followRunId : null);
        body.put("projectId", (sessionId == null || sessionId.isEmpty()) && projectId != null && !projectId.isEmpty() ? projectId : null);
        body.put("pin", (sessionId == null || sessionId.isEmpty()) ? pendingPin : null);
        body.put("cid", cid == null ? "" : cid);
        body.put("mode", mode == null || mode.isEmpty() ? "auto" : mode);
        return body;
    }

    public static SendResult sendChat(
        Context ctx, String message, String idem, String sessionId,
        String followRunId, Map<String, Object> pendingPin, String cid, String mode, String projectId
    ) {
        Map<String, Object> body = buildChatBody(message, idem, sessionId, followRunId, pendingPin, cid, mode, projectId);

        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/chat", body, 20000);
        if (!res.ok()) {
            return new SendResult(false, "", false, false, false, res.statusCode(), res.error());
        }
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            return new SendResult(true, MiniJson.str(m, "id", ""), MiniJson.bool(m, "started", false),
                MiniJson.bool(m, "injected", false), MiniJson.bool(m, "duplicate", false), res.statusCode(), "");
        } catch (Exception e) {
            return new SendResult(false, "", false, false, false, res.statusCode(), "解析发送回执失败：" + e.getMessage());
        }
    }

    public static SimpleResult abortRun(Context ctx, String runId) {
        return toSimple(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/abort", Map.of("id", runId == null ? "" : runId), 10000));
    }

    public static Map<String, Object> buildPermAnswerBody(String runId, String permId, Map<String, Object> fields) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (fields != null) {
            for (Map.Entry<String, Object> e : fields.entrySet()) {
                String k = e.getKey();
                if (k == null || "runId".equals(k) || "id".equals(k)) continue;
                body.put(k, e.getValue());
            }
        }
        // 权威目标键永远由显式参数写入，禁止扩展字段覆盖重定向（B3-11）
        body.put("runId", runId == null ? "" : runId);
        body.put("id", permId == null ? "" : permId);
        return body;
    }

    public static SimpleResult answerPerm(Context ctx, String runId, String permId, Map<String, Object> fields) {
        return toSimpleWithServerMessage(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/perm/answer", buildPermAnswerBody(runId, permId, fields), 12000));
    }

    public static PermModeResult setPermMode(Context ctx, String mode) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", mode == null ? "default" : mode);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/perm/mode", body, 10000);
        if (!res.ok()) return new PermModeResult(false, "", mode, false, false, res.error());
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            String eff = MiniJson.str(m, "mode", mode);
            return new PermModeResult(true, eff, MiniJson.str(m, "wanted", eff),
                MiniJson.bool(m, "live", false), MiniJson.bool(m, "saved", true), "");
        } catch (Exception e) {
            return new PermModeResult(false, "", mode, false, false, e.getMessage());
        }
    }

    public static SimpleResult stopBgTask(Context ctx, String runId, String sessionId, String taskId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId == null ? "" : runId);
        body.put("sessionId", sessionId == null ? "" : sessionId);
        body.put("taskId", taskId == null ? "" : taskId);
        return toSimple(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/task/stop", body, 10000));
    }

    public static SimpleResult queuePromote(Context ctx, String id) {
        return toSimple(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/queue/promote", Map.of("id", id == null ? "" : id), 10000));
    }

    public static SimpleResult queueRemove(Context ctx, String id) {
        return toSimple(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/queue/remove", Map.of("id", id == null ? "" : id), 10000));
    }

    public static SimpleResult queueClear(Context ctx, List<String> ids) {
        return toSimple(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/queue/clear", Map.of("ids", ids == null ? List.of() : ids), 10000));
    }

    public static SimpleResult dismissInterrupted(Context ctx, String id) {
        return toSimple(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/interrupted/dismiss", Map.of("id", id == null ? "" : id), 8000));
    }

    public static ComposerModels.SessionModelInfo fetchSessionModel(
        Context ctx,
        String sessionId,
        String pendingProv,
        String pendingModel,
        String pendingEffort
    ) {
        StringBuilder path = new StringBuilder("/api/session-model");
        if (sessionId != null && !sessionId.isEmpty()) {
            path.append("?id=").append(Uri.encode(sessionId));
        } else {
            boolean hasQ = false;
            if (pendingProv != null && !pendingProv.isEmpty()) {
                path.append("?provider=").append(Uri.encode(pendingProv));
                hasQ = true;
            }
            if (pendingModel != null) {
                path.append(hasQ ? "&model=" : "?model=").append(Uri.encode(pendingModel));
                hasQ = true;
            }
            if (pendingEffort != null) {
                path.append(hasQ ? "&effort=" : "?effort=").append(Uri.encode(pendingEffort));
            }
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path.toString());
        if (!res.ok()) return ComposerModels.SessionModelInfo.EMPTY;
        try {
            return ComposerCodec.parseSessionModel(res.body());
        } catch (Exception e) {
            Log.w(TAG, "解析 /api/session-model 失败: " + e.getMessage());
            return ComposerModels.SessionModelInfo.EMPTY;
        }
    }

    public static Map<String, Object> buildSessionModelBody(String sessionId, Map<String, Object> patch, boolean reset) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (reset) {
            body.put("reset", true);
        } else if (patch != null) {
            for (Map.Entry<String, Object> e : patch.entrySet()) {
                String k = e.getKey();
                if (k == null || "id".equals(k) || "reset".equals(k)) continue;
                body.put(k, e.getValue());
            }
        }
        // 权威会话目标由显式参数绑定（B3-11）
        body.put("id", sessionId == null ? "" : sessionId);
        return body;
    }

    public static ComposerModels.SessionModelInfo setSessionModel(
        Context ctx,
        String sessionId,
        Map<String, Object> patch,
        boolean reset
    ) {
        Map<String, Object> body = buildSessionModelBody(sessionId, patch, reset);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/session-model", body, 10000);
        if (!res.ok()) return null;
        try {
            return ComposerCodec.parseSessionModel(res.body());
        } catch (Exception e) {
            return null;
        }
    }

    public static ComposerModels.ModelsCatalog fetchModelsCatalog(Context ctx, String sessionId, String browseProvider) {
        return fetchModelsCatalog(ctx, sessionId, browseProvider, null, null);
    }

    public static ComposerModels.ModelsCatalog fetchModelsCatalog(
        Context ctx, String sessionId, String browseProvider, Map<String, Object> pendingPin, String pendingProjectId
    ) {
        String path = ComposerCodec.buildModelsCatalogPath(sessionId, browseProvider, pendingPin, pendingProjectId);
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path);
        if (!res.ok()) return null;
        try {
            return ComposerCodec.parseModelsCatalog(res.body());
        } catch (Exception e) {
            Log.w(TAG, "解析 /api/models 失败: " + e.getMessage());
            return null;
        }
    }

    /** 拉取当前服务状态、权限模式与额度摘要。 */
    public static String fetchCurrentPermissionMode(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/capabilities");
        if (!res.ok()) return "";
        try {
            Map<String, Object> root = MiniJson.asObj(MiniJson.parse(res.body()));
            Map<String, Object> settings = MiniJson.asObj(root.get("settings"));
            return MiniJson.str(settings, "permissionMode", "");
        } catch (Exception e) {
            return "";
        }
    }

    public static ComposerModels.QuotaBrief fetchQuotaBrief(Context ctx, String providerId) {
        DevBridgeClient.FetchResult loginRes = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/login/status");
        if (loginRes.ok()) {
            try {
                ComposerModels.QuotaBrief qb = ComposerQuotaCodec.parseLoginQuota(
                    loginRes.body(), null, NativeHostBridge.isCodex());
                if (qb.hasData()) return qb;
            } catch (Exception ignored) { /* 降级拉账本 */ }
        }
        String pid = providerId == null || providerId.isEmpty()
            ? (NativeHostBridge.isCodex() ? "codex" : "antigravity") : providerId;
        DevBridgeClient.FetchResult billRes = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/billing?id=" + Uri.encode(pid));
        if (billRes.ok()) {
            try {
                return ComposerCodec.parseBillingQuota(billRes.body());
            } catch (Exception ignored) { /* 账本不可用 */ }
        }
        return ComposerModels.QuotaBrief.EMPTY;
    }

    /** 纯 JVM 可测：按项目目录拼装 /api/capabilities 请求路径（带 dir 参数时同时加载项目专属斜杠命令）。 */
    public static String buildCapabilitiesPath(String dir) {
        String d = dir == null ? "" : dir.trim();
        if (d.isEmpty()) return "/api/capabilities";
        try { return "/api/capabilities?dir=" + java.net.URLEncoder.encode(d, "UTF-8").replace("+", "%20"); }
        catch (java.io.UnsupportedEncodingException e) { return "/api/capabilities?dir=" + Uri.encode(d); }
    }
    public static List<ComposerModels.SlashCommandItem> fetchSlashCommands(Context ctx) { return fetchSlashCommands(ctx, ""); }
    public static List<ComposerModels.SlashCommandItem> fetchSlashCommands(Context ctx, String dir) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, buildCapabilitiesPath(dir));
        if (!res.ok()) return List.of();
        try { return ComposerCodec.parseSlashCommands(res.body()); } catch (Exception e) { return List.of(); }
    }

    public static ComposerCodec.FilesPage listFiles(Context ctx, String dir, String query) {
        StringBuilder path = new StringBuilder("/api/files?path=");
        path.append(Uri.encode(dir == null ? "" : dir));
        if (query != null && !query.isEmpty()) {
            path.append("&q=").append(Uri.encode(query));
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path.toString());
        if (!res.ok()) return null;
        try {
            return ComposerCodec.parseFilesPage(res.body());
        } catch (Exception e) {
            return null;
        }
    }

    /** 通过 POST /api/upload?name= 上传附件（桥接模式下零直接写盘）。 */
    public static UploadResult uploadAttachment(Context ctx, String fileName, byte[] data, String contentType) {
        String safeName = (fileName == null || fileName.trim().isEmpty()) ? "upload.bin" : fileName.trim();
        DevBridgeClient.FetchResult res = DevBridgeClient.postBytesWithAutoRefresh(
            ctx, "/api/upload?name=" + Uri.encode(safeName), data, contentType, 25000);
        if (!res.ok()) return new UploadResult(false, null, res.error());
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            String p = MiniJson.str(m, "path", "");
            if (p.isEmpty()) return new UploadResult(false, null, "网关未返回文件路径");
            String name = MiniJson.str(m, "name", safeName);
            String kind = MiniJson.str(m, "kind", "");
            long size = MiniJson.numLong(m, "size", data == null ? 0L : data.length);
            return new UploadResult(true, new ComposerModels.AttachmentItem(p, name, kind, size, size > ComposerModels.BIG_ATTACH_BYTES), "");
        } catch (Exception e) {
            return new UploadResult(false, null, "解析上传回执失败：" + e.getMessage());
        }
    }

    /** R2.3 大附件两遍 SHA-256 固定长度流式上传（解除 36MB 内存硬拒）。 */
    public static UploadResult uploadUriStream(Context ctx, Uri uri) {
        return uploadUriStream(ctx, uri, NativeHostBridge.readContentDisplayName(ctx, uri));
    }

    public static UploadResult uploadUriStream(Context ctx, Uri uri, String fileName) {
        String safeName = (fileName == null || fileName.trim().isEmpty()) ? "upload.bin" : fileName.trim();
        if (!NativeHostBridge.hasProvedGatewayCredentials()) {
            String err = DevBridgeClient.refreshAndProve(ctx);
            if (err != null) return new UploadResult(false, null, err);
        }
        try {
            NativeHostBridge.UploadedGatewayFile up = NativeHostBridge.uploadContentStreamViaGateway(
                ctx, uri, safeName, () -> DevBridgeClient.refreshAndProve(ctx) == null);
            return new UploadResult(true, new ComposerModels.AttachmentItem(
                up.path(), up.name(), up.kind(), up.size(), up.size() > ComposerModels.BIG_ATTACH_BYTES), "");
        } catch (Exception e) {
            return new UploadResult(false, null, e.getMessage() == null ? "上传失败" : e.getMessage());
        }
    }

    public static LoginStartResult startLogin(Context ctx, String method) {
        String norm = ("enterprise".equals(method) || "console".equals(method) || "business".equals(method))
            ? "enterprise" : "personal";
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/login/start", Map.of("method", norm), 25000);
        if (!res.ok()) return new LoginStartResult(false, false, "", norm, "", res.error());
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            return new LoginStartResult(
                MiniJson.bool(m, "ok", false), MiniJson.bool(m, "alreadyLoggedIn", false),
                MiniJson.str(m, "url", ""), MiniJson.str(m, "method", norm),
                MiniJson.str(m, "hint", ""), MiniJson.str(m, "message", ""));
        } catch (Exception e) {
            return new LoginStartResult(false, false, "", norm, "", "解析登录响应失败：" + e.getMessage());
        }
    }

    public static UploadResult requestPrivScreenshot(Context ctx, int delaySec, String shotToken) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("delay", Math.max(0, Math.min(30, delaySec)));
        body.put("shot", shotToken == null ? "" : shotToken);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/screenshot", body, 20000);
        if (!res.ok()) return new UploadResult(false, null, res.error());
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            String p = MiniJson.str(m, "path", "");
            if (p.isEmpty()) return new UploadResult(false, null, MiniJson.str(m, "message", "截屏失败"));
            String name = MiniJson.str(m, "name", "screenshot.png");
            long size = MiniJson.numLong(m, "size", 0L);
            return new UploadResult(true, new ComposerModels.AttachmentItem(p, name, "image", size, false), "");
        } catch (Exception e) {
            return new UploadResult(false, null, "解析截屏结果失败：" + e.getMessage());
        }
    }

    public static AgentsResult fetchAgentsLedger(Context ctx, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return new AgentsResult(false, List.of(), "会话为空");
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/agents");
        if (!res.ok()) return new AgentsResult(false, List.of(), res.error());
        try {
            return new AgentsResult(true, DrawerCodec.parseAgentsLedger(res.body()), "");
        } catch (Exception e) {
            return new AgentsResult(false, List.of(), e.getMessage());
        }
    }

    public static AgentStepsResult fetchAgentSteps(Context ctx, String sessionId, String toolId) {
        if (sessionId == null || sessionId.isEmpty() || toolId == null || toolId.isEmpty()) {
            return new AgentStepsResult(false, List.of(), false, "参数为空");
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/agent?tool=" + Uri.encode(toolId));
        if (!res.ok()) return new AgentStepsResult(false, List.of(), false, res.error());
        try {
            Map<String, Object> root = MiniJson.asObj(MiniJson.parse(res.body()));
            boolean more = MiniJson.bool(root, "more", false);
            return new AgentStepsResult(true, DrawerCodec.parseAgentSteps(res.body()), more, "");
        } catch (Exception e) {
            return new AgentStepsResult(false, List.of(), false, e.getMessage());
        }
    }

    public static SimpleResult deleteMessage(
        Context ctx,
        String sessionId,
        String userText,
        int after,
        String which,
        String uuid,
        String replyUuid,
        List<Long> offs
    ) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new SimpleResult(false, 400, "会话为空", "");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userText", userText == null ? "" : userText);
        body.put("after", Math.max(0, after));
        body.put("which", "user".equals(which) ? "user" : "bot");
        body.put("uuid", uuid == null ? "" : uuid);
        body.put("replyUuid", replyUuid == null ? "" : replyUuid);
        body.put("offs", offs == null ? List.of() : offs);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/delmsg", body, 15000);
        return toSimpleWithMessage(res);
    }

    public static SimpleResult undoDelete(Context ctx, String sessionId, String undoToken) {
        if (sessionId == null || sessionId.isEmpty() || undoToken == null || undoToken.isEmpty()) {
            return new SimpleResult(false, 400, "参数为空", "");
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/session/" + Uri.encode(sessionId) + "/undodel", Map.of("undo", undoToken), 15000);
        return toSimpleWithMessage(res);
    }

    public static SimpleResult toSimpleWithServerMessage(DevBridgeClient.FetchResult res) {
        return toSimpleWithMessage(res);
    }

    private static SimpleResult toSimpleWithMessage(DevBridgeClient.FetchResult res) {
        if (res.ok()) return new SimpleResult(true, res.statusCode(), "", res.body());
        String msg = res.error() == null ? "" : res.error();
        try {
            String serverMsg = MiniJson.str(MiniJson.asObj(MiniJson.parse(res.body())), "message", "");
            if (!serverMsg.isEmpty()) msg = serverMsg;
        } catch (Exception ignored) { /* 非 JSON 错误体沿用原生 error */ }
        return new SimpleResult(false, res.statusCode(), msg.isEmpty() ? "操作失败" : msg, res.body());
    }

    private static SimpleResult toSimple(DevBridgeClient.FetchResult r) {
        return new SimpleResult(r.ok(), r.statusCode(), r.ok() ? "" : (r.error() == null ? "操作失败" : r.error()), r.body());
    }
}
