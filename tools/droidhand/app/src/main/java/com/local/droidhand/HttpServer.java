package com.local.droidhand;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 极简本地 HTTP 服务（Wave 1/2/3）：只监听 127.0.0.1，支持 HTTP/1.1 Keep-Alive、
 * TCP_NODELAY 与小响应头体合并单次写出。
 *
 * <p>保留全部安全边界：loopback-only、Origin/Referer/Sec-Fetch 拦截、
 * Host 校验、Transfer-Encoding 拒绝、恒定时间 Token 鉴权、受保护包与密码框拦截、
 * Kill Switch 熔断与 L2 高危动作二次确认。
 */
public final class HttpServer {
    private static final String TAG = "DroidHand";
    public static final String VERSION = "1.3.3";
    public static final String BUILD_ID = "droidhand-bridge-1.3.3-p3";
    private static final int MAX_LINE = 16 * 1024;
    private static final int MAX_HEADER_BYTES = 4 * MAX_LINE;
    private static final int MAX_KEEPALIVE_REQUESTS = 100;
    private static final long KEEPALIVE_IDLE_MS = 2500L;
    private static final long HEADER_TIMEOUT_MS = 5000L;
    private static final long BODY_TIMEOUT_MS = 5000L;
    private static final long TOTAL_TIMEOUT_MS = 45000L;

    @FunctionalInterface
    interface MonotonicClock {
        long nowMs();
    }

    private final Context context;
    private final String token;
    private final ManageRoutes manageRoutes;
    private final AppRoutes appRoutes;
    private final ScreenRoutes screenRoutes;
    private final ShotRoutes shotRoutes;
    private final BridgeRoutes routes;
    private final MonotonicClock clock;
    private final Runnable onScopeBegin;
    private final Runnable onScopeEnd;
    private final long headerTimeoutMs;
    private final long bodyTimeoutMs;
    private final long totalTimeoutMs;
    private final long keepAliveIdleMs;

    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private volatile int port = -1;
    private volatile String lastError = "";
    private ThreadPoolExecutor pool;
    private Thread acceptThread;

    public HttpServer(Context context, String token) {
        this.context = context.getApplicationContext();
        this.token = token == null ? "" : token;
        this.clock = SystemClock::elapsedRealtime;
        this.onScopeBegin = DroidAccessibilityService::beginRequestScope;
        this.onScopeEnd = DroidAccessibilityService::endRequestScope;
        this.headerTimeoutMs = HEADER_TIMEOUT_MS;
        this.bodyTimeoutMs = BODY_TIMEOUT_MS;
        this.totalTimeoutMs = TOTAL_TIMEOUT_MS;
        this.keepAliveIdleMs = KEEPALIVE_IDLE_MS;
        this.manageRoutes = new ManageRoutes(this.context, this.token, this::getPort);
        this.appRoutes = new AppRoutes(this.context);
        this.screenRoutes = new ScreenRoutes(this.context);
        this.shotRoutes = new ShotRoutes(this.context);
        this.routes = buildRoutes();
    }

    /** 包内可测试构造器：注入路由表、单调时钟与超时预算，在纯 JVM 回环套接字上验证传输与单次提交语义。 */
    HttpServer(String token, BridgeRoutes routes, int boundPort,
               ThreadPoolExecutor testPool, MonotonicClock clock,
               Runnable onScopeBegin, Runnable onScopeEnd,
               long headerTimeoutMs, long bodyTimeoutMs,
               long totalTimeoutMs, long keepAliveIdleMs) {
        this.context = null;
        this.token = token == null ? "" : token;
        this.manageRoutes = null;
        this.appRoutes = null;
        this.screenRoutes = null;
        this.shotRoutes = null;
        this.routes = routes;
        this.port = boundPort;
        this.pool = testPool;
        this.running = true;
        this.clock = clock != null ? clock : () -> System.nanoTime() / 1_000_000L;
        this.onScopeBegin = onScopeBegin != null ? onScopeBegin : () -> {};
        this.onScopeEnd = onScopeEnd != null ? onScopeEnd : () -> {};
        this.headerTimeoutMs = headerTimeoutMs > 0L ? headerTimeoutMs : HEADER_TIMEOUT_MS;
        this.bodyTimeoutMs = bodyTimeoutMs > 0L ? bodyTimeoutMs : BODY_TIMEOUT_MS;
        this.totalTimeoutMs = totalTimeoutMs > 0L ? totalTimeoutMs : TOTAL_TIMEOUT_MS;
        this.keepAliveIdleMs = keepAliveIdleMs > 0L ? keepAliveIdleMs : KEEPALIVE_IDLE_MS;
    }

    BridgeRoutes routes() {
        return routes;
    }

    private BridgeRoutes buildRoutes() {
        BridgeRoutes r = new BridgeRoutes();
        r.getPublic("/health", req -> manageRoutes.health());
        r.post("/handshake", req -> manageRoutes.handshake(req.body));
        r.get("/apps", req -> appRoutes.appList(req.query, req.body));
        r.post("/app/launch", req -> appRoutes.appLaunch(req.query, req.body));
        r.get("/app/shortcuts", req -> appRoutes.appShortcuts(req.query, req.body));
        r.post("/app/shortcut", req -> appRoutes.appShortcutLaunch(req.query, req.body));
        r.post("/intent/start", req -> appRoutes.intentStart(req.query, req.body));
        r.postWithBodyLimit("/intent/share", BridgeRoutes.SHARE_MAX_BODY,
                req -> appRoutes.intentShare(req.query, req.body));
        r.get("/screen/tree", req -> screenRoutes.screenTree(req.query, req.body));
        r.get("/screen/current", req -> screenRoutes.screenCurrent(req.query, req.body));
        r.get("/screen/find", req -> screenRoutes.screenFind(req.query, req.body));
        r.getOrPost("/screen/wait", req -> screenRoutes.screenWait(req.query, req.body));
        r.getStream("/screen/shot", shotRoutes::screenShot);
        r.post("/screen/tap", req -> screenRoutes.screenTap(req.query, req.body, false));
        r.post("/screen/longpress", req -> screenRoutes.screenTap(req.query, req.body, true));
        r.post("/screen/input", req -> screenRoutes.screenInput(req.query, req.body));
        r.post("/screen/blind_input", req -> screenRoutes.screenBlindInput(req.query, req.body));
        r.post("/screen/swipe", req -> screenRoutes.screenSwipe(req.query, req.body));
        r.post("/screen/pinch", req -> screenRoutes.screenPinch(req.query, req.body));
        r.post("/screen/drag", req -> screenRoutes.screenDrag(req.query, req.body));
        r.post("/screen/key", req -> screenRoutes.screenKey(req.query, req.body));
        r.post("/screen/batch", req -> screenRoutes.screenBatch(req.query, req.body));
        r.post("/clipboard", req -> manageRoutes.clipboardSet(req.query, req.body));
        r.getOrPost("/kill_switch", req -> manageRoutes.killSwitch(req.method, req.query, req.body));
        r.get("/notifications", req -> manageRoutes.notificationsList(req.query, req.body));
        r.get("/notifications/wait", req -> manageRoutes.notificationsWait(req.query, req.body));
        r.post("/notifications/reply", req -> manageRoutes.notificationsReply(req.query, req.body));
        r.post("/vscreen/create", req -> manageRoutes.vscreenCreate(req.query, req.body));
        r.get("/vscreen/status", req -> manageRoutes.vscreenStatus(req.query, req.body));
        r.post("/vscreen/register", req -> manageRoutes.vscreenRegister(req.body));
        r.post("/vscreen/destroy", req -> manageRoutes.vscreenDestroy());
        r.post("/vscreen/clear", req -> manageRoutes.vscreenClear(req.query, req.body));
        r.get("/vscreen/slots", req -> manageRoutes.vscreenSlots());
        r.post("/vscreen/slot/create", req -> manageRoutes.vscreenSlotCreate(req.body));
        r.post("/vscreen/slot/destroy", req -> manageRoutes.vscreenSlotDestroy(req.query, req.body));
        r.post("/vscreen/slot/idle", req -> manageRoutes.vscreenSlotIdle(req.query, req.body));
        r.get("/ime/status", req -> manageRoutes.imeStatus());
        r.post("/ime/restore", req -> manageRoutes.imeRestore());
        return r;
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        return port;
    }

    public String getLastError() {
        return lastError;
    }

    public String getToken() {
        return token;
    }

    /** 尝试绑定 127.0.0.1:preferred，端口占用时最多向后尝试 10 个端口。 */
    public synchronized boolean start(int preferredPort) {
        if (running) {
            return true;
        }
        int first = preferredPort <= 0 || preferredPort > 65535 ? 18765 : preferredPort;
        String last = "";
        for (int candidate = first; candidate < first + 10 && candidate <= 65535; candidate++) {
            try {
                ServerSocket socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate), 32);
                serverSocket = socket;
                port = candidate;
                running = true;
                lastError = "";
                pool = new ThreadPoolExecutor(
                        4, 16, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32));
                acceptThread = new Thread(this::acceptLoop, "droidhand-http-accept");
                acceptThread.setDaemon(true);
                acceptThread.start();
                Log.i(TAG, "http listening on 127.0.0.1:" + candidate);
                return true;
            } catch (Throwable t) {
                last = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
        }
        lastError = last.isEmpty() ? "bind_failed" : last;
        port = -1;
        running = false;
        return false;
    }

    public synchronized void stop() {
        running = false;
        ServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) { try { socket.close(); } catch (IOException ignored) {} }
        ThreadPoolExecutor executor = pool;
        pool = null;
        if (executor != null) executor.shutdownNow();
        Thread thread = acceptThread;
        acceptThread = null;
        if (thread != null) thread.interrupt();
        port = -1;
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                ServerSocket server = serverSocket;
                if (server == null) {
                    break;
                }
                socket = server.accept();
                try {
                    socket.setTcpNoDelay(true);
                } catch (Throwable ignored) {
                    // 不支持 TCP_NODELAY 时保留默认套接字选项
                }
            } catch (Throwable t) {
                if (!running) {
                    break;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            ThreadPoolExecutor executor = pool;
            if (executor == null) {
                closeQuietly(socket);
                break;
            }
            try {
                executor.execute(() -> handle(socket));
            } catch (RejectedExecutionException rejected) {
                sendBusyAndClose(socket);
            }
        }
    }

    private void sendBusyAndClose(Socket socket) {
        try {
            socket.setSoTimeout(1000);
            OutputStream out = socket.getOutputStream();
            WireFormat.sendJson(out, 503, Json.error("server_busy"), null, false);
        } catch (Throwable ignored) {
            // 繁忙拒绝写回失败时直接关闭连接
        } finally {
            closeQuietly(socket);
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 清理连接阶段忽略关闭异常
            }
        }
    }

    private void updateSoTimeout(Socket socket, long deadlineMs)
            throws SocketTimeoutException {
        long remaining = deadlineMs - clock.nowMs();
        if (remaining <= 0L) {
            throw new SocketTimeoutException("request_timeout");
        }
        try {
            socket.setSoTimeout((int) Math.min(remaining, Integer.MAX_VALUE));
        } catch (IOException ignored) {
            // socket 已关闭时交由后续 IO 抛出
        }
    }

    private boolean shouldKeepAlive(boolean isHttp11, Map<String, String> headers, int reqCount) {
        if (!isHttp11 || !running || reqCount + 1 >= MAX_KEEPALIVE_REQUESTS) {
            return false;
        }
        String conn = headers != null ? headers.get("connection") : null;
        if (conn != null && "close".equalsIgnoreCase(conn.trim())) {
            return false;
        }
        ThreadPoolExecutor executor = pool;
        return executor != null
                && executor.getQueue().isEmpty()
                && executor.getActiveCount() < 12;
    }

    void handle(Socket socket) {
        SingleCommitResponder currentResponder = null;
        int reqCount = 0;
        try (Socket client = socket) {
            try {
                try {
                    client.setTcpNoDelay(true);
                } catch (Throwable ignored) {
                    // 不支持 TCP_NODELAY 时保留默认套接字行为
                }
                InputStream in = new BufferedInputStream(client.getInputStream(), 8192);
                OutputStream out = client.getOutputStream();

                for (; reqCount < MAX_KEEPALIVE_REQUESTS && running; reqCount++) {
                    SingleCommitResponder responder = new SingleCommitResponder(out, false);
                    currentResponder = responder;
                    long firstTimeout = reqCount == 0 ? headerTimeoutMs : keepAliveIdleMs;
                    try {
                        client.setSoTimeout((int) firstTimeout);
                    } catch (IOException ignored) {
                        // socket 已失效时由后续读操作统一终止
                    }

                    // 1. 读取请求行 -> 400 bad_request
                    String requestLine = readRequestLine(in, reqCount, responder);
                    if (requestLine == null) {
                        return;
                    }
                    long now = clock.nowMs();
                    long totalDeadline = now + totalTimeoutMs;
                    long headerDeadline = Math.min(totalDeadline, now + headerTimeoutMs);

                    String[] parts = requestLine.trim().split("\\s+");
                    if (parts.length < 2 || parts.length > 3
                            || (parts.length == 3
                            && !parts[2].toUpperCase(Locale.ROOT).startsWith("HTTP/"))) {
                        responder.sendJson(400, Json.error("bad_request"), false);
                        return;
                    }
                    String method = parts[0].toUpperCase(Locale.ROOT);
                    String target = parts[1];
                    boolean isHttp11 = parts.length == 3 && "HTTP/1.1".equalsIgnoreCase(parts[2]);

                    // 2-4. 读取并校验请求头、浏览器上下文与 Transfer-Encoding
                    Map<String, String> headers = readHeaders(
                            client, in, requestLine, headerDeadline, responder);
                    if (headers == null || !checkBrowserAndHostGuards(headers, responder)) {
                        return;
                    }

                    BridgeParams.Query query = BridgeParams.Query.parse(target);
                    String path = query.path();

                    // 5. 鉴权先于方法校验（405）与读体（仅公开例外 GET /health 放行）
                    if (!routes.isPublic(method, path) && !authorized(headers)) {
                        JSONObject error = Json.error("unauthorized");
                        error.put("hint", "请求头 X-DroidHand-Token 必须与 App 中显示的一致");
                        responder.sendJson(401, error, false);
                        return;
                    }

                    // 6. 单一注册表派生 404 / 405 与路由级请求体限额
                    BridgeRoutes.RouteEntry entry = routes.match(path);
                    if (entry == null) {
                        responder.sendJson(404, routes.buildNotFoundBody(path), false);
                        return;
                    }
                    if (!entry.methods.allows(method)) {
                        JSONObject error = Json.error("method_not_allowed");
                        error.put("allowed", entry.methods.allowedHeader);
                        responder.sendJson(405, error, false);
                        return;
                    }

                    // 7-8. 严格解析 Content-Length 并在截止预算内读取 JSON 请求体
                    JSONObject body = readJsonBody(
                            client, in, headers, entry.maxBodyBytes, totalDeadline, responder);
                    if (body == null) {
                        return;
                    }

                    // 9. 在总请求截止时间与请求作用域内分派路由，保证至多提交一次响应
                    updateSoTimeout(client, totalDeadline);
                    responder.setKeepAlive(shouldKeepAlive(isHttp11, headers, reqCount));
                    BridgeRoutes.Request req = new BridgeRoutes.Request(
                            method, path, query, headers, body);
                    boolean continueLoop;
                    onScopeBegin.run();
                    try {
                        continueLoop = routes.dispatch(req, responder);
                    } finally {
                        onScopeEnd.run();
                    }
                    if (!continueLoop) {
                        return;
                    }
                }
            } catch (SocketTimeoutException timeout) {
                trySendError(currentResponder, 408, "request_timeout");
            } catch (Throwable t) {
                Log.w(TAG, "request handling failed", t);
                trySendError(currentResponder, 500, "internal_error");
            }
        } catch (IOException ignored) {
            // 关闭客户端连接时忽略清理异常
        }
    }

    private static String readRequestLine(InputStream in, int reqCount,
                                          SingleCommitResponder responder) throws IOException {
        try {
            String requestLine = WireFormat.readLine(in, MAX_LINE);
            return (requestLine == null || requestLine.isEmpty()) ? null : requestLine;
        } catch (WireFormat.LineTooLongException e) {
            responder.sendJson(400, Json.error("bad_request"), false);
            return null;
        } catch (SocketTimeoutException idleTimeout) {
            if (reqCount > 0) {
                return null;
            }
            throw idleTimeout;
        }
    }

    private Map<String, String> readHeaders(Socket client, InputStream in, String requestLine,
                                            long headerDeadline, SingleCommitResponder responder)
            throws IOException {
        Map<String, String> headers = new HashMap<>();
        int headerBytes = requestLine.length();
        boolean duplicateHeader = false;
        boolean malformedHeader = false;
        while (true) {
            updateSoTimeout(client, headerDeadline);
            String line;
            try {
                line = WireFormat.readLine(in, MAX_LINE);
            } catch (WireFormat.LineTooLongException e) {
                responder.sendJson(431, Json.error("headers_too_large"), false);
                return null;
            }
            if (line == null || line.isEmpty()) {
                break;
            }
            headerBytes += line.length();
            if (headerBytes > MAX_HEADER_BYTES) {
                responder.sendJson(431, Json.error("headers_too_large"), false);
                return null;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                malformedHeader = true;
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if (isSingletonHeader(name) && headers.containsKey(name)) {
                duplicateHeader = true;
            } else {
                headers.put(name, value);
            }
        }
        if (malformedHeader) {
            responder.sendJson(400, Json.error("bad_request"), false);
            return null;
        }
        if (duplicateHeader) {
            responder.sendJson(400, Json.error("duplicate_header"), false);
            return null;
        }
        return headers;
    }

    private boolean checkBrowserAndHostGuards(Map<String, String> headers,
                                              SingleCommitResponder responder)
            throws IOException, JSONException {
        if (headers.containsKey("origin")) {
            JSONObject error = Json.error("origin_forbidden");
            error.put("hint", "DroidHand 仅接受不带 Origin 的本机请求");
            responder.sendJson(403, error, false);
            return false;
        }
        if (headers.containsKey("referer") || WireFormat.hasSecFetchHeader(headers)) {
            JSONObject error = Json.error("browser_request_forbidden");
            error.put("hint", "DroidHand 拒绝浏览器上下文请求");
            responder.sendJson(403, error, false);
            return false;
        }
        String host = headers.get("host");
        if (host == null || host.isEmpty()) {
            responder.sendJson(400, Json.error("missing_host"), false);
            return false;
        }
        if (!WireFormat.isAllowedHost(host, port)) {
            responder.sendJson(403, Json.error("invalid_host"), false);
            return false;
        }
        String transferEncoding = headers.get("transfer-encoding");
        if (transferEncoding != null && !transferEncoding.trim().isEmpty()) {
            responder.sendJson(501, Json.error("transfer_encoding_unsupported"), false);
            return false;
        }
        return true;
    }

    private JSONObject readJsonBody(Socket client, InputStream in, Map<String, String> headers,
                                    int maxBodyForRoute, long totalDeadline,
                                    SingleCommitResponder responder) throws IOException {
        int contentLength = 0;
        String rawLength = headers.get("content-length");
        if (rawLength != null) {
            String trimmed = rawLength.trim();
            if (!WireFormat.isAsciiDigits(trimmed)) {
                responder.sendJson(400, Json.error("invalid_content_length"), false);
                return null;
            }
            long parsedLength;
            try {
                parsedLength = Long.parseLong(trimmed);
            } catch (NumberFormatException e) {
                responder.sendJson(413, Json.error("body_too_large"), false);
                return null;
            }
            if (parsedLength < 0L) {
                responder.sendJson(400, Json.error("invalid_content_length"), false);
                return null;
            }
            if (parsedLength > maxBodyForRoute) {
                responder.sendJson(413, Json.error("body_too_large"), false);
                return null;
            }
            contentLength = (int) parsedLength;
        }
        if (contentLength == 0) {
            return new JSONObject();
        }
        byte[] bodyBytes = new byte[contentLength];
        long bodyDeadline = Math.min(totalDeadline, clock.nowMs() + bodyTimeoutMs);
        int read = 0;
        while (read < contentLength) {
            updateSoTimeout(client, bodyDeadline);
            int n = in.read(bodyBytes, read, contentLength - read);
            if (n < 0) {
                break;
            }
            read += n;
        }
        if (read < contentLength) {
            responder.sendJson(400, Json.error("incomplete_body"), false);
            return null;
        }
        String text = new String(bodyBytes, StandardCharsets.UTF_8).trim();
        if (!text.startsWith("{")) {
            responder.sendJson(400, Json.error("invalid_json"), false);
            return null;
        }
        try {
            return new JSONObject(text);
        } catch (JSONException e) {
            responder.sendJson(400, Json.error("invalid_json"), false);
            return null;
        }
    }

    private static void trySendError(SingleCommitResponder responder, int code, String errorCode) {
        if (responder == null || responder.isCommitted()) {
            return;
        }
        try {
            responder.sendJson(code, Json.error(errorCode), false);
        } catch (Throwable ignored) {
            // 连接已断开时放弃错误回写，保持最多单次提交
        }
    }

    private static final class SingleCommitResponder implements BridgeRoutes.ResponseWriter {
        private final OutputStream out;
        private final boolean[] responseStarted = new boolean[]{false};
        private boolean keepAlive;

        SingleCommitResponder(OutputStream out, boolean keepAlive) {
            this.out = out;
            this.keepAlive = keepAlive;
        }

        void setKeepAlive(boolean keepAlive) {
            this.keepAlive = keepAlive;
        }

        @Override
        public boolean sendJson(int code, JSONObject payload) throws IOException {
            return sendJson(code, payload, keepAlive);
        }

        @Override
        public boolean sendJson(int code, JSONObject payload, boolean allowKeepAlive)
                throws IOException {
            if (responseStarted[0]) {
                return false;
            }
            return WireFormat.sendJson(out, code, payload, responseStarted, allowKeepAlive);
        }

        @Override
        public boolean sendBytes(int code, String contentType, byte[] body,
                                 Map<String, String> extraHeaders) throws IOException {
            if (responseStarted[0]) {
                return false;
            }
            return WireFormat.sendBytes(
                    out, code, contentType, body, extraHeaders, responseStarted, keepAlive);
        }

        @Override
        public boolean sendNotModified(Map<String, String> extraHeaders) throws IOException {
            if (responseStarted[0]) {
                return false;
            }
            return WireFormat.sendNotModified(out, extraHeaders, responseStarted, keepAlive);
        }

        @Override
        public OutputStream beginRawStream(int code, String contentType, long contentLength,
                                           Map<String, String> extraHeaders,
                                           boolean effectiveKeepAlive) throws IOException {
            if (responseStarted[0]) {
                return null;
            }
            byte[] head = WireFormat.responseHead(
                    code, contentType, contentLength, extraHeaders, effectiveKeepAlive)
                    .getBytes(StandardCharsets.ISO_8859_1);
            responseStarted[0] = true;
            out.write(head);
            return out;
        }

        @Override
        public boolean isKeepAlive() {
            return keepAlive;
        }

        @Override
        public boolean isCommitted() {
            return responseStarted[0];
        }

        @Override
        public boolean[] committedFlag() {
            return responseStarted;
        }
    }

    private static boolean isSingletonHeader(String name) {
        return "host".equals(name)
                || "content-length".equals(name)
                || "transfer-encoding".equals(name)
                || "x-droidhand-token".equals(name)
                || "x-droidhand-vscreen".equals(name);
    }

    private boolean authorized(Map<String, String> headers) {
        if (token.isEmpty()) {
            return false;
        }
        String provided = headers.get("x-droidhand-token");
        if (provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
