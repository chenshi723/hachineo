package com.local.droidhand;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地 HTTP 桥接单一路由注册表：
 * - 按插入顺序登记全部路径、允许方法、公开例外、请求体上限及处理器，禁止重复注册；
 * - 由同一份注册表派生 method 校验（405）、404 路由清单顺序与运行期分派；
 * - 普通业务处理器只返回 JSONObject；仅截图等流式路由使用受控 {@link ResponseWriter}。
 */
final class BridgeRoutes {

    static final int DEFAULT_MAX_BODY = 2 * 1024 * 1024;
    static final int SHARE_MAX_BODY = 48 * 1024 * 1024;

    enum MethodSet {
        GET("GET", "GET", "GET", 1),
        POST("POST", "POST", "POST", 1),
        GET_OR_POST("GET_OR_POST", "GET, POST", "GET|POST", 2);

        final String requiredToken;
        final String allowedHeader;
        final String notFoundPrefix;
        final int methodCount;

        MethodSet(String requiredToken, String allowedHeader,
                  String notFoundPrefix, int methodCount) {
            this.requiredToken = requiredToken;
            this.allowedHeader = allowedHeader;
            this.notFoundPrefix = notFoundPrefix;
            this.methodCount = methodCount;
        }

        boolean allows(String method) {
            if ("GET".equals(method)) {
                return this == GET || this == GET_OR_POST;
            }
            if ("POST".equals(method)) {
                return this == POST || this == GET_OR_POST;
            }
            return false;
        }
    }

    /** 不可变请求视图（由 HttpServer 完成连接、超时、鉴权与 JSON 解析后构建）。 */
    static final class Request {
        final String method;
        final String path;
        final BridgeParams.Query query;
        final Map<String, String> headers;
        final JSONObject body;

        Request(String method, String path, BridgeParams.Query query,
                Map<String, String> headers, JSONObject body) {
            this.method = method;
            this.path = path;
            this.query = query == null ? BridgeParams.Query.empty() : query;
            this.headers = headers == null ? Collections.<String, String>emptyMap() : headers;
            this.body = body == null ? new JSONObject() : body;
        }
    }

    /** 受控响应写口：单次提交语义由 HttpServer 实现类独占保证。 */
    interface ResponseWriter {
        boolean sendJson(int code, JSONObject payload) throws IOException;

        boolean sendJson(int code, JSONObject payload, boolean keepAlive) throws IOException;

        boolean sendBytes(int code, String contentType, byte[] body,
                          Map<String, String> extraHeaders) throws IOException;

        boolean sendNotModified(Map<String, String> extraHeaders) throws IOException;

        OutputStream beginRawStream(int code, String contentType, long contentLength,
                                    Map<String, String> extraHeaders,
                                    boolean effectiveKeepAlive) throws IOException;

        boolean isKeepAlive();

        boolean isCommitted();

        boolean[] committedFlag();
    }

    @FunctionalInterface
    interface JsonHandler {
        JSONObject handle(Request req) throws Exception;
    }

    @FunctionalInterface
    interface StreamHandler {
        boolean handle(Request req, ResponseWriter res) throws Exception;
    }

    static final class RouteEntry {
        final String path;
        final MethodSet methods;
        final boolean publicEndpoint;
        final int maxBodyBytes;
        final JsonHandler jsonHandler;
        final StreamHandler streamHandler;

        RouteEntry(String path, MethodSet methods, boolean publicEndpoint,
                   int maxBodyBytes, JsonHandler jsonHandler, StreamHandler streamHandler) {
            this.path = path;
            this.methods = methods;
            this.publicEndpoint = publicEndpoint;
            this.maxBodyBytes = maxBodyBytes;
            this.jsonHandler = jsonHandler;
            this.streamHandler = streamHandler;
        }

        String notFoundDescriptor() {
            return methods.notFoundPrefix + " " + path;
        }

        boolean isStream() {
            return streamHandler != null;
        }
    }

    private final LinkedHashMap<String, RouteEntry> entries = new LinkedHashMap<>();

    BridgeRoutes get(String path, JsonHandler handler) {
        return registerJson(path, MethodSet.GET, false, DEFAULT_MAX_BODY, handler);
    }

    BridgeRoutes getPublic(String path, JsonHandler handler) {
        return registerJson(path, MethodSet.GET, true, DEFAULT_MAX_BODY, handler);
    }

    BridgeRoutes post(String path, JsonHandler handler) {
        return registerJson(path, MethodSet.POST, false, DEFAULT_MAX_BODY, handler);
    }

    BridgeRoutes postWithBodyLimit(String path, int maxBodyBytes, JsonHandler handler) {
        return registerJson(path, MethodSet.POST, false, maxBodyBytes, handler);
    }

    BridgeRoutes getOrPost(String path, JsonHandler handler) {
        return registerJson(path, MethodSet.GET_OR_POST, false, DEFAULT_MAX_BODY, handler);
    }

    BridgeRoutes getStream(String path, StreamHandler handler) {
        return registerStream(path, MethodSet.GET, false, DEFAULT_MAX_BODY, handler);
    }

    BridgeRoutes registerJson(String path, MethodSet methods, boolean publicEndpoint,
                              int maxBodyBytes, JsonHandler handler) {
        validateRegistration(path, methods, maxBodyBytes);
        if (handler == null) {
            throw new IllegalArgumentException("null json handler for route: " + path);
        }
        entries.put(path, new RouteEntry(path, methods, publicEndpoint, maxBodyBytes, handler, null));
        return this;
    }

    BridgeRoutes registerStream(String path, MethodSet methods, boolean publicEndpoint,
                                int maxBodyBytes, StreamHandler handler) {
        validateRegistration(path, methods, maxBodyBytes);
        if (handler == null) {
            throw new IllegalArgumentException("null stream handler for route: " + path);
        }
        entries.put(path, new RouteEntry(path, methods, publicEndpoint, maxBodyBytes, null, handler));
        return this;
    }

    private void validateRegistration(String path, MethodSet methods, int maxBodyBytes) {
        if (path == null || !path.startsWith("/")) {
            throw new IllegalArgumentException("route path must start with '/': " + path);
        }
        if (methods == null) {
            throw new IllegalArgumentException("null method set for route: " + path);
        }
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException("maxBodyBytes must be positive for route: " + path);
        }
        if (entries.containsKey(path)) {
            throw new IllegalArgumentException("duplicate route registration: " + path);
        }
    }

    RouteEntry match(String path) {
        return path == null ? null : entries.get(path);
    }

    String requiredMethod(String path) {
        RouteEntry entry = match(path);
        return entry == null ? null : entry.methods.requiredToken;
    }

    boolean isPublic(String method, String path) {
        RouteEntry entry = match(path);
        return entry != null && entry.publicEndpoint && entry.methods.allows(method);
    }

    int maxBodyBytes(String path) {
        RouteEntry entry = match(path);
        return entry == null ? DEFAULT_MAX_BODY : entry.maxBodyBytes;
    }

    int routeCount() {
        return entries.size();
    }

    int methodPathPairCount() {
        int total = 0;
        for (RouteEntry entry : entries.values()) {
            total += entry.methods.methodCount;
        }
        return total;
    }

    List<RouteEntry> allEntries() {
        return Collections.unmodifiableList(new ArrayList<>(entries.values()));
    }

    List<String> notFoundRouteLabels() {
        List<String> labels = new ArrayList<>(entries.size());
        for (RouteEntry entry : entries.values()) {
            labels.add(entry.notFoundDescriptor());
        }
        return Collections.unmodifiableList(labels);
    }

    JSONArray notFoundRoutesJson() {
        JSONArray arr = new JSONArray();
        for (RouteEntry entry : entries.values()) {
            arr.put(entry.notFoundDescriptor());
        }
        return arr;
    }

    JSONObject buildNotFoundBody(String path) throws JSONException {
        JSONObject error = Json.error("not_found");
        error.put("path", path);
        error.put("routes", notFoundRoutesJson());
        return error;
    }

    /** 统一路由分派：404、InvalidParameterException->400、普通 JSON 响应与流式响应收口。 */
    boolean dispatch(Request req, ResponseWriter res) throws Exception {
        RouteEntry entry = match(req.path);
        if (entry == null) {
            res.sendJson(404, buildNotFoundBody(req.path), false);
            return false;
        }
        try {
            if (entry.streamHandler != null) {
                return entry.streamHandler.handle(req, res);
            }
            JSONObject payload = entry.jsonHandler.handle(req);
            return res.sendJson(statusForResponse(payload), payload);
        } catch (BridgeParams.InvalidParameterException invalid) {
            JSONObject error = Json.error("invalid_parameter");
            error.put("parameter", invalid.parameter);
            res.sendJson(400, error, false);
            return false;
        }
    }

    static int statusForResponse(JSONObject res) {
        if (res == null) {
            return 500;
        }
        if (res.optBoolean("ok", false)) {
            return 200;
        }
        String err = res.optString("error", "");
        switch (err) {
            case "bad_request":
            case "missing_host":
            case "duplicate_header":
            case "invalid_content_length":
            case "incomplete_body":
            case "invalid_json":
            case "invalid_parameter":
            case "missing_query":
            case "missing_text":
            case "missing_key":
            case "missing_target":
            case "missing_steps":
            case "missing_op":
            case "missing_package":
            case "missing_shortcut_id":
            case "missing_file":
            case "missing_wait_condition":
            case "empty_reply_text":
            case "invalid_coordinates":
            case "invalid_port":
            case "invalid_token":
            case "invalid_display":
            case "invalid_package":
            case "invalid_component":
            case "invalid_mime":
            case "invalid_ref":
            case "invalid_step":
            case "too_many_steps":
            case "self_port_forbidden":
            case "unsupported_protocol":
            case "missing_build_id":
            case "invalid_features":
            case "unsupported_scope":
                return 400;
            case "unauthorized":
            case "session_revoked":
                return 401;
            case "origin_forbidden":
            case "browser_request_forbidden":
            case "invalid_host":
            case "protected_package_blocked":
            case "uri_scheme_forbidden":
            case "action_forbidden":
            case "shortcut_blocked":
            case "shortcut_launch_forbidden":
            case "forbidden_path":
            case "forbidden_symlink":
            case "redacted_notification_blocked":
            case "capability_disabled":
                return 403;
            case "not_found":
            case "display_not_found":
            case "notification_not_found":
            case "file_not_found":
            case "shortcut_not_found":
            case "activity_not_found":
            case "ref_not_found":
                return 404;
            case "method_not_allowed":
                return 405;
            case "request_timeout":
            case "a11y_timeout":
                return 408;
            case "stale_element_ref":
            case "no_cached_snapshot":
            case "slot_limit_reached":
            case "duplicate_request_id":
            case "revoked_or_mismatched_epoch":
                return 409;
            case "notification_expired":
                return 410;
            case "body_too_large":
            case "clipboard_too_large":
            case "file_too_large":
                return 413;
            case "kill_switch_active":
                return 423;
            case "confirmation_required":
                return 428;
            case "headers_too_large":
                return 431;
            case "internal_error":
                return 500;
            case "transfer_encoding_unsupported":
                return 501;
            case "server_busy":
            case "screenshot_busy":
            case "accessibility_service_not_connected":
            case "vscreen_core_required":
            case "a11y_busy":
            case "safety_check_failed":
                return 503;
            default:
                return 200;
        }
    }
}
