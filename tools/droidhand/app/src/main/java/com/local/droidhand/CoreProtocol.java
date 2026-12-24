package com.local.droidhand;

import android.os.SystemClock;

import com.local.droidhand.WireFormat.LineTooLongException;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * 特权核心独立 HTTP/1.1 协议层（R-137）：
 * - 独占 18 路路由分派、19 方法路径对校验、错误码状态表与连接安全守卫；
 * - 仅与 App 服务共享无状态 {@link WireFormat} 纯编码，不共享身份、线程或运行状态；
 * - 不直接终止进程，通过 {@link Handlers#requestShutdown(String)} 将退出写权唯一留在 {@link VsCore}。
 */
final class CoreProtocol {

    static final int MAX_BODY = 1024 * 1024;
    static final int MAX_LINE = 16 * 1024;
    static final long HEADER_TIMEOUT_MS = 5000L;
    static final long BODY_TIMEOUT_MS = 5000L;
    static final long TOTAL_TIMEOUT_MS = 25000L;
    static final long KEEPALIVE_IDLE_MS = 2500L;
    static final int MAX_KEEPALIVE_REQUESTS = 100;

    /** 归一化后的核心请求，提供 body 优先于 query 的无 Android 依赖参数读取。 */
    static final class Request {
        final String method;
        final String path;
        final WireFormat.ParsedTarget query;
        final Map<String, String> headers;
        final JSONObject body;

        Request(String method, String path, WireFormat.ParsedTarget query,
                Map<String, String> headers, JSONObject body) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.body = body;
        }

        boolean hasRawParam(String key) { return WireFormat.hasRawParam(body, query, key); }
        boolean hasParam(String key) { return WireFormat.hasParam(body, query, key); }
        String param(String key) { return WireFormat.stringParam(body, query, key); }
        boolean boolParam(String key, boolean fallback) {
            return WireFormat.boolParam(body, query, key, fallback);
        }

        int intParam(String key, int fallback) throws VsCore.InvalidParameterException {
            try { return WireFormat.intParam(body, query, key, fallback); }
            catch (IllegalArgumentException e) { throw new VsCore.InvalidParameterException(e.getMessage()); }
        }

        long longParam(String key, long fallback) throws VsCore.InvalidParameterException {
            try { return WireFormat.longParam(body, query, key, fallback); }
            catch (IllegalArgumentException e) { throw new VsCore.InvalidParameterException(e.getMessage()); }
        }

        float floatParam(String key, float fallback) throws VsCore.InvalidParameterException {
            try { return WireFormat.floatParam(body, query, key, fallback); }
            catch (IllegalArgumentException e) { throw new VsCore.InvalidParameterException(e.getMessage()); }
        }

        int requestedDisplayId() throws VsCore.InvalidParameterException {
            int id = intParam("display_id", -1);
            return id >= 0 ? id : intParam("display", -1);
        }
    }

    /** 协议层到核心业务与退出的窄回调面；不暴露槽集合或退出实现细节。 */
    interface Handlers {
        int primaryDisplayId();
        int slotsCount();
        boolean hasActiveSlots();
        String coreId();
        void touchActivity();
        long idleRemainingSeconds();
        JSONObject status(int requestedDisplayId) throws JSONException;
        boolean snapshot(Request req, CoreFrames.FrameResponseWriter writer, boolean keepAlive)
                throws Exception;
        JSONObject waitSettle(Request req) throws Exception;
        JSONObject launch(Request req) throws Exception;
        JSONObject startActivity(Request req) throws Exception;
        JSONObject input(Request req) throws Exception;
        JSONObject clipboardGet() throws JSONException;
        JSONObject clipboardSet(Request req) throws JSONException;
        JSONObject shortcuts(Request req) throws Exception;
        JSONObject imeSwitch(Request req) throws Exception;
        JSONObject imeRestore() throws Exception;
        JSONObject imeStatus() throws JSONException;
        JSONObject slotsList() throws JSONException;
        JSONObject slotCreate(Request req) throws Exception;
        JSONObject slotDestroy(Request req) throws Exception;
        JSONObject slotIdle(Request req) throws Exception;
        void requestShutdown(String reason);
        void reportError(Throwable t);
    }

    private final String token;
    private final IntSupplier boundPort;
    private final BooleanSupplier isRunning;
    private final ThreadPoolExecutor pool;
    private final Handlers handlers;
    private final LongSupplier clock;
    private final long headerTimeoutMs;
    private final long bodyTimeoutMs;
    private final long totalTimeoutMs;
    private final long keepAliveIdleMs;
    private final AtomicInteger inFlight = new AtomicInteger(0);

    CoreProtocol(String token, IntSupplier boundPort, BooleanSupplier isRunning,
                 ThreadPoolExecutor pool, Handlers handlers) {
        this(token, boundPort, isRunning, pool, handlers, SystemClock::elapsedRealtime,
                HEADER_TIMEOUT_MS, BODY_TIMEOUT_MS, TOTAL_TIMEOUT_MS, KEEPALIVE_IDLE_MS);
    }

    CoreProtocol(String token, IntSupplier boundPort, BooleanSupplier isRunning,
                 ThreadPoolExecutor pool, Handlers handlers, LongSupplier clock,
                 long headerTimeoutMs, long bodyTimeoutMs,
                 long totalTimeoutMs, long keepAliveIdleMs) {
        this.token = token == null ? "" : token;
        this.boundPort = boundPort;
        this.isRunning = isRunning;
        this.pool = pool;
        this.handlers = handlers;
        this.clock = clock;
        this.headerTimeoutMs = headerTimeoutMs;
        this.bodyTimeoutMs = bodyTimeoutMs;
        this.totalTimeoutMs = totalTimeoutMs;
        this.keepAliveIdleMs = keepAliveIdleMs;
    }

    int inFlightCount() {
        return inFlight.get();
    }

    void handle(Socket socket) {
        inFlight.incrementAndGet();
        OutputStream out = null;
        boolean[] responseStarted = new boolean[]{false};
        int reqCount = 0;
        try (Socket client = socket) {
            try {
                try {
                    client.setTcpNoDelay(true);
                } catch (Throwable ignored) {
                    // 低延迟套接字选项失败不影响连接处理
                }
                InputStream in = new BufferedInputStream(client.getInputStream(), 8192);
                out = client.getOutputStream();

                for (; reqCount < MAX_KEEPALIVE_REQUESTS && isRunning.getAsBoolean(); reqCount++) {
                    responseStarted = new boolean[]{false};
                    client.setSoTimeout((int) (reqCount == 0 ? headerTimeoutMs : keepAliveIdleMs));
                    String requestLine;
                    try {
                        requestLine = readLine(in);
                    } catch (LineTooLongException e) {
                        sendJson(out, 400, error("bad_request"));
                        responseStarted[0] = true;
                        return;
                    } catch (SocketTimeoutException idleTimeout) {
                        if (reqCount > 0) {
                            return;
                        }
                        throw idleTimeout;
                    }
                    if (requestLine == null || requestLine.isEmpty()) {
                        return;
                    }

                    long now = clock.getAsLong();
                    long totalDeadline = now + totalTimeoutMs;
                    long headerDeadline = Math.min(totalDeadline, now + headerTimeoutMs);
                    String[] parts = requestLine.trim().split("\\s+");
                    if (parts.length < 2 || parts.length > 3) {
                        fail(out, 400, "bad_request", responseStarted);
                        return;
                    }
                    String method = parts[0].toUpperCase(Locale.ROOT);
                    boolean isHttp11 = parts.length == 3
                            && "HTTP/1.1".equals(parts[2].toUpperCase(Locale.ROOT));

                    Map<String, String> headers = readHeaders(
                            client, in, out, requestLine, headerDeadline, responseStarted);
                    if (headers == null) {
                        return;
                    }
                    WireFormat.ParsedTarget parsed = WireFormat.ParsedTarget.parse(parts[1]);
                    if (!checkSecurityAuthAndMethod(out, method, parsed.path(), headers, responseStarted)) {
                        return;
                    }
                    JSONObject body = readJsonBody(
                            client, in, out, headers, totalDeadline, responseStarted);
                    if (body == null) {
                        return;
                    }
                    int routeRem = remainingMs(totalDeadline);
                    if (routeRem <= 0) {
                        throw new SocketTimeoutException("request_timeout");
                    }
                    client.setSoTimeout(routeRem);

                    boolean keepAlive = shouldKeepAlive(isHttp11, headers, reqCount);
                    Request req = new Request(method, parsed.path(), parsed, headers, body);
                    boolean continueLoop;
                    try {
                        continueLoop = route(this, req, out, responseStarted, keepAlive);
                    } catch (VsCore.InvalidParameterException invalidParam) {
                        if (!responseStarted[0]) {
                            JSONObject err = error("invalid_parameter")
                                    .put("detail", invalidParam.getMessage());
                            WireFormat.sendJson(out, 400, err, responseStarted, false);
                        }
                        return;
                    }
                    if (!continueLoop) {
                        return;
                    }
                }
            } catch (SocketTimeoutException timeout) {
                handlers.reportError(timeout);
                WireFormat.sendJsonSafe(out, 408, error("request_timeout"), responseStarted);
            } catch (Throwable t) {
                if (reqCount == 0 || isRunning.getAsBoolean()) {
                    handlers.reportError(t);
                }
                WireFormat.sendJsonSafe(out, 500, error("internal_error"), responseStarted);
            }
        } catch (IOException ignored) {
            // 连接关闭阶段异常可忽略
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private Map<String, String> readHeaders(Socket client, InputStream in, OutputStream out,
                                            String requestLine, long headerDeadline,
                                            boolean[] responseStarted) throws IOException {
        Map<String, String> headers = new HashMap<>();
        int headerBytes = requestLine.length();
        while (true) {
            int rem = remainingMs(headerDeadline);
            if (rem <= 0) {
                throw new SocketTimeoutException("header_timeout");
            }
            client.setSoTimeout(rem);
            String line;
            try {
                line = readLine(in);
            } catch (LineTooLongException e) {
                sendJson(out, 431, error("headers_too_large"));
                responseStarted[0] = true;
                return null;
            }
            if (line == null || line.isEmpty()) {
                return headers;
            }
            headerBytes += line.length();
            if (headerBytes > 4 * MAX_LINE) {
                fail(out, 431, "headers_too_large", responseStarted);
                return null;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                fail(out, 400, "bad_request", responseStarted);
                return null;
            }
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String val = line.substring(colon + 1).trim();
            if (("host".equals(key) || "content-length".equals(key)
                    || "transfer-encoding".equals(key) || "x-droidhand-vscreen".equals(key))
                    && headers.containsKey(key)) {
                fail(out, 400, "duplicate_header", responseStarted);
                return null;
            }
            headers.put(key, val);
        }
    }

    private boolean checkSecurityAuthAndMethod(OutputStream out, String method, String path,
                                               Map<String, String> headers,
                                               boolean[] responseStarted)
            throws IOException, JSONException {
        String guardError = WireFormat.checkLoopbackGuards(headers, boundPort.getAsInt());
        if (guardError != null) {
            JSONObject err = error(guardError);
            WireFormat.sendJson(out, statusForResponse(err), err, responseStarted, false);
            return false;
        }
        boolean isPublicPing = "/ping".equals(path) && "GET".equals(method);
        if (!isPublicPing && !authorized(headers)) {
            return fail(out, 401, "unauthorized", responseStarted);
        }
        String requiredMethod = requiredMethod(path);
        if (requiredMethod == null) {
            WireFormat.sendJson(out, 404, error("not_found").put("path", path), responseStarted, false);
            return false;
        }
        if ("GET_OR_POST".equals(requiredMethod)) {
            if (!"GET".equals(method) && !"POST".equals(method)) {
                WireFormat.sendJson(out, 405,
                        error("method_not_allowed").put("allowed", "GET, POST"), responseStarted, false);
                return false;
            }
        } else if (!requiredMethod.equals(method)) {
            WireFormat.sendJson(out, 405,
                    error("method_not_allowed").put("allowed", requiredMethod), responseStarted, false);
            return false;
        }
        return true;
    }

    private JSONObject readJsonBody(Socket client, InputStream in, OutputStream out,
                                    Map<String, String> headers, long totalDeadline,
                                    boolean[] responseStarted) throws IOException {
        int contentLength = WireFormat.parseContentLength(headers.get("content-length"), MAX_BODY);
        if (contentLength < 0) {
            fail(out, contentLength == -1 ? 400 : 413,
                    contentLength == -1 ? "invalid_content_length" : "body_too_large",
                    responseStarted);
            return null;
        }
        if (contentLength == 0) {
            return new JSONObject();
        }
        long bodyDeadline = Math.min(totalDeadline, clock.getAsLong() + bodyTimeoutMs);
        byte[] bodyBytes = WireFormat.readExactBytes(client, in, contentLength, bodyDeadline, clock);
        if (bodyBytes == null) {
            fail(out, 400, "incomplete_body", responseStarted);
            return null;
        }
        JSONObject parsed = WireFormat.parseJsonObject(bodyBytes);
        if (parsed == null) {
            fail(out, 400, "invalid_json", responseStarted);
        }
        return parsed;
    }

    static boolean route(CoreProtocol proto, Request req, OutputStream out,
                         boolean[] responseStarted, boolean keepAlive) throws Exception {
        Handlers h = proto.handlers;
        switch (req.path) {
            case "/ping": {
                JSONObject ping = Json.ok()
                        .put("service", "droidhand-vscreen")
                        .put("display_id", h.primaryDisplayId())
                        .put("slots_count", h.slotsCount());
                return WireFormat.sendJson(out, 200, ping, responseStarted, keepAlive);
            }
            case "/status":
                return WireFormat.sendJson(out, 200, h.status(req.requestedDisplayId()),
                        responseStarted, keepAlive);
            case "/touch":
                h.touchActivity();
                return WireFormat.sendJson(out, 200,
                        Json.ok().put("idle_remaining_s", h.idleRemainingSeconds()),
                        responseStarted, keepAlive);
            case "/snapshot":
                h.touchActivity();
                return h.snapshot(req, frameWriter(out, responseStarted), keepAlive);
            case "/wait_settle":
                h.touchActivity();
                return sendResult(out, h.waitSettle(req), responseStarted, keepAlive);
            case "/launch":
                h.touchActivity();
                return sendResult(out, h.launch(req), responseStarted, keepAlive);
            case "/start_activity":
                h.touchActivity();
                return sendResult(out, h.startActivity(req), responseStarted, keepAlive);
            case "/input":
                h.touchActivity();
                return sendResult(out, h.input(req), responseStarted, keepAlive);
            case "/clipboard":
                h.touchActivity();
                return sendResult(out,
                        "GET".equals(req.method) ? h.clipboardGet() : h.clipboardSet(req),
                        responseStarted, keepAlive);
            case "/shortcuts":
                h.touchActivity();
                return sendResult(out, h.shortcuts(req), responseStarted, keepAlive);
            case "/ime/switch":
                h.touchActivity();
                return sendResult(out, h.imeSwitch(req), responseStarted, keepAlive);
            case "/ime/restore":
                h.touchActivity();
                return sendResult(out, h.imeRestore(), responseStarted, keepAlive);
            case "/ime/status":
                return sendResult(out, h.imeStatus(), responseStarted, keepAlive);
            case "/slots":
                return WireFormat.sendJson(out, 200, h.slotsList(), responseStarted, keepAlive);
            case "/slot/create":
                h.touchActivity();
                return sendResult(out, h.slotCreate(req), responseStarted, keepAlive);
            case "/slot/destroy": {
                h.touchActivity();
                JSONObject res = h.slotDestroy(req);
                boolean destroyedLast = res.optBoolean("ok", false)
                        && res.optInt("remaining_slots", 0) <= 0;
                boolean hasMore = res.optBoolean("ok", false)
                        ? !destroyedLast : h.hasActiveSlots();
                try {
                    return WireFormat.sendJson(out, statusForResponse(res), res,
                            responseStarted, keepAlive && hasMore);
                } finally {
                    if (destroyedLast) {
                        h.requestShutdown("last_slot_destroyed");
                    }
                }
            }
            case "/slot/idle":
                h.touchActivity();
                return sendResult(out, h.slotIdle(req), responseStarted, keepAlive);
            case "/destroy": {
                JSONObject destroyed = Json.ok()
                        .put("display_id", h.primaryDisplayId())
                        .put("core_id", h.coreId())
                        .put("destroyed", true);
                try {
                    WireFormat.sendJson(out, 200, destroyed, responseStarted, false);
                } finally {
                    h.requestShutdown("destroy_requested");
                }
                return false;
            }
            default:
                WireFormat.sendJson(out, 404, error("not_found").put("path", req.path),
                        responseStarted, false);
                return false;
        }
    }

    /** 18 路 / 19 方法路径对：查询/截图仅 GET，剪贴板支持 GET/POST，其余变更仅 POST；未知路径返回 null。 */
    static String requiredMethod(String path) {
        switch (path) {
            case "/ping":
            case "/status":
            case "/snapshot":
            case "/wait_settle":
            case "/shortcuts":
            case "/ime/status":
            case "/slots":
                return "GET";
            case "/clipboard":
                return "GET_OR_POST";
            case "/launch":
            case "/start_activity":
            case "/input":
            case "/destroy":
            case "/touch":
            case "/ime/switch":
            case "/ime/restore":
            case "/slot/create":
            case "/slot/destroy":
            case "/slot/idle":
                return "POST";
            default:
                return null;
        }
    }

    static int statusForResponse(JSONObject res) {
        if (res == null) {
            return 500;
        }
        if (res.optBoolean("ok", false)) {
            return 200;
        }
        switch (res.optString("error", "")) {
            case "bad_request":
            case "missing_host":
            case "duplicate_header":
            case "invalid_content_length":
            case "incomplete_body":
            case "invalid_json":
            case "invalid_parameter":
            case "missing_package":
            case "invalid_package":
                return 400;
            case "unauthorized":
                return 401;
            case "origin_forbidden":
            case "browser_request_forbidden":
            case "invalid_host":
            case "protected_package_blocked":
            case "uri_scheme_forbidden":
            case "action_forbidden":
                return 403;
            case "not_found":
            case "display_not_found":
                return 404;
            case "method_not_allowed":
                return 405;
            case "request_timeout":
                return 408;
            case "slot_limit_reached":
                return 409;
            case "body_too_large":
            case "clipboard_too_large":
                return 413;
            case "headers_too_large":
                return 431;
            case "internal_error":
                return 500;
            case "transfer_encoding_unsupported":
                return 501;
            case "server_busy":
            case "screenshot_busy":
            case "accessibility_service_not_connected":
                return 503;
            default:
                return 200;
        }
    }

    private boolean authorized(Map<String, String> headers) {
        if (token.isEmpty()) {
            return false;
        }
        String provided = headers.get("x-droidhand-vscreen");
        if (provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    private boolean shouldKeepAlive(boolean isHttp11, Map<String, String> headers, int reqCount) {
        if (!isHttp11 || !isRunning.getAsBoolean() || reqCount + 1 >= MAX_KEEPALIVE_REQUESTS) {
            return false;
        }
        String conn = headers.get("connection");
        if (conn != null && "close".equalsIgnoreCase(conn.trim())) {
            return false;
        }
        return pool != null && pool.getQueue().isEmpty() && pool.getActiveCount() < 12;
    }

    private int remainingMs(long deadlineMs) {
        long rem = deadlineMs - clock.getAsLong();
        return rem <= 0L ? 0 : (int) Math.min(Integer.MAX_VALUE, rem);
    }

    private static boolean sendResult(OutputStream out, JSONObject res,
                                      boolean[] responseStarted, boolean keepAlive)
            throws IOException {
        return WireFormat.sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
    }

    private static boolean fail(OutputStream out, int code, String err,
                                boolean[] responseStarted) throws IOException {
        WireFormat.sendJson(out, code, error(err), responseStarted, false);
        return false;
    }

    private static CoreFrames.FrameResponseWriter frameWriter(final OutputStream out,
                                                              final boolean[] responseStarted) {
        return new CoreFrames.FrameResponseWriter() {
            @Override public boolean sendJsonKeepAlive(int code, JSONObject p, boolean ka) throws IOException {
                return WireFormat.sendJson(out, code, p, responseStarted, ka);
            }
            @Override public void sendJson(int code, JSONObject p) throws IOException {
                WireFormat.sendJson(out, code, p, responseStarted, false);
            }
            @Override public boolean sendNotModified(Map<String, String> h, boolean ka) throws IOException {
                return WireFormat.sendNotModified(out, h, responseStarted, ka);
            }
            @Override public boolean sendBytes(int code, String ct, byte[] b,
                                               Map<String, String> h, boolean ka) throws IOException {
                return WireFormat.sendBytes(out, code, ct, b, h, responseStarted, ka);
            }
        };
    }

    private static String readLine(InputStream in) throws IOException { return WireFormat.readLine(in, MAX_LINE); }
    private static void sendJson(OutputStream out, int code, JSONObject obj) throws IOException {
        WireFormat.sendJson(out, code, obj, null, false);
    }
    private static JSONObject error(String code) { return Json.error(code); }
}
