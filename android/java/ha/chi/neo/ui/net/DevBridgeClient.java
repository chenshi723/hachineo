package ha.chi.neo.ui.net;

import android.content.Context;
import android.util.Log;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SessionSummary;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Map;

/**
 * P4 正式版通用本机网关 HTTP 签名与凭证校验传输层（历史类名沿用 DevBridgeClient，非 dev-only）：
 * - 通过 NativeHostBridge.proveGateway(true) 完成本机 /__proof 校验，每次请求携带 X-CC-Lang
 * - GET/HEAD 遇 /__proof 失效、连接中断（非读超时）或 401/403 时自动本地重证一次；写请求（POST/PUT/PATCH/DELETE）绝不自动重发
 */
public final class DevBridgeClient {
    private static final String TAG = "hachineo-dev-net";
    private static final String JSON_CT = "application/json; charset=utf-8";
    private static final String OCTET_CT = "application/octet-stream";
    private static final int STREAM_BUF_BYTES = 64 * 1024;
    private static final byte[] EMPTY_BYTES = new byte[0];
    public static final int MAX_LARGE_RESPONSE_BYTES = 16 << 20;
    public static final int MAX_DEFAULT_RESPONSE_BYTES = 8 << 20;
    public static final int MAX_ERROR_RESPONSE_BYTES = 256 << 10;

    public static final class ResponseTooLargeException extends IOException {
        public ResponseTooLargeException(String msg) { super(msg); }
    }

    public interface StreamOpener {
        InputStream open() throws IOException;
    }

    public enum ReadFailureKind {
        NONE, AUTH_EXPIRED, DISCONNECTED, READ_TIMEOUT, INTERRUPTED, RESPONSE_TOO_LARGE, HTTP_ERROR
    }

    public record FetchResult(boolean ok, int statusCode, String body, String endpoint, String error) {}

    public record SessionsResult(boolean ok, SessionSummary.Page page, String endpoint, String error) {}

    private record RawAttempt(
        boolean ok, int statusCode, byte[] bytes, String endpoint, String error,
        ReadFailureKind failureKind, boolean uncertainOutcome
    ) {
        static RawAttempt fail(int statusCode, String error, ReadFailureKind failureKind, boolean uncertainOutcome) {
            return new RawAttempt(false, statusCode, EMPTY_BYTES, DevBridgeClient.endpoint(), error, failureKind, uncertainOutcome);
        }
        boolean readTimeout() { return failureKind == ReadFailureKind.READ_TIMEOUT; }
        FetchResult toFetchResult() { return new FetchResult(ok, statusCode, utf8Body(), endpoint, error); }
        private String utf8Body() { return bytes.length == 0 ? "" : new String(bytes, StandardCharsets.UTF_8); }
    }

    private DevBridgeClient() {}

    static String errTimeout() { return NativeHostBridge.t("连接网关超时"); }
    static String errConnectFailed() { return NativeHostBridge.t("连接网关失败"); }
    static String errUncertainOutcome() { return NativeHostBridge.t("请求可能已执行但读取回执失败，请刷新确认"); }
    static String errEmptySession() { return NativeHostBridge.t("会话为空"); }
    static String errOpFailed() { return NativeHostBridge.t("操作失败"); }

    /** 本机网关 /__proof 凭证校验（P4 单 APK 直连本机网关，不再经历史 DevBridgeProvider）；成功返回 null，失败返回可读错误说明。 */
    public static synchronized String refreshAndProve(Context ctx) {
        return NativeHostBridge.proveGateway(true) ? null : NativeHostBridge.t("本地网关未就绪");
    }

    public static int maxResponseBytesForPath(String path) {
        if (path != null && (path.startsWith("/api/native/session/")
                || path.startsWith("/api/session/")
                || path.startsWith("/api/file")
                || path.startsWith("/api/git/")
                || path.startsWith("/api/usage/card")
                || path.startsWith("/api/arc/preview"))) {
            return MAX_LARGE_RESPONSE_BYTES;
        }
        return MAX_DEFAULT_RESPONSE_BYTES;
    }

    /** 纯 JVM 可测只读 HTTP 方法判定：仅 GET/HEAD 允许断连/401/403 自动重发。 */
    public static boolean isReadOnlyMethod(String method) {
        return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
    }

    /** 纯 JVM 可测读异常分类：SocketTimeoutException 必须在 InterruptedIOException 之前判定。 */
    public static ReadFailureKind classifyReadException(Throwable e, boolean threadInterrupted) {
        if (e instanceof ResponseTooLargeException) return ReadFailureKind.RESPONSE_TOO_LARGE;
        if (e instanceof SocketTimeoutException) return ReadFailureKind.READ_TIMEOUT;
        if (threadInterrupted || e instanceof InterruptedIOException) return ReadFailureKind.INTERRUPTED;
        if (e instanceof IOException) return ReadFailureKind.DISCONNECTED;
        return ReadFailureKind.HTTP_ERROR;
    }

    /** 纯 JVM 可测读状态码分类：413/超限归 RESPONSE_TOO_LARGE，401/403 归 AUTH_EXPIRED，0 归 DISCONNECTED。 */
    public static ReadFailureKind classifyReadStatus(int statusCode, boolean tooLarge) {
        if (tooLarge || statusCode == 413) return ReadFailureKind.RESPONSE_TOO_LARGE;
        if (statusCode >= 200 && statusCode < 300) return ReadFailureKind.NONE;
        if (statusCode == 401 || statusCode == 403) return ReadFailureKind.AUTH_EXPIRED;
        if (statusCode == 0) return ReadFailureKind.DISCONNECTED;
        return ReadFailureKind.HTTP_ERROR;
    }

    /** 纯 JVM 可测统一单次预算只读自动重试判定：仅未重试过的 GET/HEAD 在 AUTH_EXPIRED/DISCONNECTED 时重试一次。 */
    public static boolean shouldAutoRetryRead(String method, ReadFailureKind kind, boolean alreadyRetried) {
        return !alreadyRetried && isReadOnlyMethod(method)
            && (kind == ReadFailureKind.AUTH_EXPIRED || kind == ReadFailureKind.DISCONNECTED);
    }

    /** 纯 JVM 可测自动重试策略：仅只读 GET/HEAD 遇连接断开或 401/403 重试一次；写操作（POST/PUT/PATCH/DELETE 等）与读超时绝不自动重发。 */
    public static boolean shouldAutoRetry(String method, int statusCode, boolean readTimeout) {
        ReadFailureKind kind = readTimeout ? ReadFailureKind.READ_TIMEOUT : classifyReadStatus(statusCode, false);
        return shouldAutoRetryRead(method, kind, false);
    }

    public static FetchResult getJsonWithAutoRefresh(Context ctx, String path) {
        return getJsonWithAutoRefresh(ctx, path, 8000);
    }

    public static FetchResult getJsonWithAutoRefresh(Context ctx, String path, int readTimeoutMs) {
        return requestWithAutoRefresh(ctx, "GET", path, null, null, readTimeoutMs);
    }

    public static FetchResult postJsonWithAutoRefresh(Context ctx, String path, Map<String, Object> payload, int timeoutMs) {
        return requestWithAutoRefresh(ctx, "POST", path, jsonBytes(payload), JSON_CT, timeoutMs);
    }

    public static FetchResult putJsonWithAutoRefresh(Context ctx, String path, Map<String, Object> payload, int timeoutMs) {
        return requestWithAutoRefresh(ctx, "PUT", path, jsonBytes(payload), JSON_CT, timeoutMs);
    }

    public static FetchResult patchJsonWithAutoRefresh(Context ctx, String path, Map<String, Object> payload, int timeoutMs) {
        return requestWithAutoRefresh(ctx, "PATCH", path, jsonBytes(payload), JSON_CT, timeoutMs);
    }

    public static FetchResult deleteWithAutoRefresh(Context ctx, String path) {
        return requestWithAutoRefresh(ctx, "DELETE", path, null, null, 10000);
    }

    public static FetchResult deleteJsonWithAutoRefresh(Context ctx, String path, Map<String, Object> payload, int timeoutMs) {
        byte[] bytes = payload == null ? null : jsonBytes(payload);
        return requestWithAutoRefresh(ctx, "DELETE", path, bytes, bytes == null ? null : JSON_CT, timeoutMs);
    }

    public static FetchResult postBytesWithAutoRefresh(Context ctx, String path, byte[] body, String contentType, int timeoutMs) {
        return requestWithAutoRefresh(ctx, "POST", path, body == null ? EMPTY_BYTES : body,
            contentType == null ? OCTET_CT : contentType, timeoutMs);
    }

    public static FetchResult requestWithAutoRefresh(
        Context ctx, String method, String path, byte[] body, String contentType, int readTimeoutMs
    ) {
        return requestWithHeaders(ctx, method, path, body, contentType, null, readTimeoutMs);
    }

    public static FetchResult requestWithHeaders(
        Context ctx, String method, String path, byte[] body, String contentType,
        Map<String, String> extraHeaders, int readTimeoutMs
    ) {
        return executeWithAutoRefresh(ctx, method, path, body, contentType, extraHeaders, readTimeoutMs).toFetchResult();
    }

    /**
     * 两遍 SHA-256 流式 POST 上传（64 KiB 缓冲，不把大文件读入堆内存；写操作绝不自动重试）：
     * Pass 1 校验长度上限并流式算 SHA-256；Pass 2 实时 /__proof 后固定长度直传。
     */
    public static FetchResult postStreamWithSha256(
        Context ctx, String path, StreamOpener opener, long contentLength,
        String contentType, Map<String, String> extraHeaders, int timeoutMs
    ) {
        String sha256Hex;
        try {
            sha256Hex = computeStreamSha256(opener, contentLength);
        } catch (IOException e) {
            return new FetchResult(false, 0, "", endpoint(), e.getMessage() == null ? NativeHostBridge.t("准备上传流失败") : e.getMessage());
        }
        String proveErr = refreshAndProve(ctx);
        if (proveErr != null) return new FetchResult(false, 0, "", endpoint(), proveErr);
        HttpURLConnection conn = null;
        boolean dispatched = false;
        long sent = 0L;
        try {
            conn = NativeHostBridge.openGatewayWithBodySha("POST", path, sha256Hex);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(Math.max(3000, timeoutMs));
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(contentLength);
            conn.setRequestProperty("Content-Type", OCTET_CT);
            applyRequestHeaders(conn, extraHeaders);
            if (contentType != null && !contentType.isEmpty()) {
                conn.setRequestProperty("Content-Type", contentType);
            }
            byte[] buf = new byte[STREAM_BUF_BYTES];
            try (InputStream in = opener.open()) {
                if (in == null) throw new IOException(NativeHostBridge.t("无法打开上传流"));
                try (OutputStream out = conn.getOutputStream()) {
                    dispatched = true;
                    for (int n; (n = in.read(buf)) != -1; ) {
                        if (n == 0) continue;
                        if (n > contentLength - sent) throw new IOException(NativeHostBridge.t("上传源在传输过程中发生变化"));
                        out.write(buf, 0, n);
                        sent += n;
                    }
                }
            }
            if (sent != contentLength) throw new IOException(NativeHostBridge.t("上传源在传输过程中被截断"));
            return readHttpResponse(conn, path).toFetchResult();
        } catch (ResponseTooLargeException e) {
            return new FetchResult(false, 0, "", endpoint(), e.getMessage());
        } catch (SocketTimeoutException e) {
            return new FetchResult(false, 0, "", endpoint(), e.getMessage() == null ? errTimeout() : e.getMessage());
        } catch (IOException e) {
            if (dispatched && sent == contentLength) {
                return new FetchResult(false, 0, "", endpoint(), errUncertainOutcome());
            }
            return new FetchResult(false, 0, "", endpoint(), e.getMessage() == null ? errConnectFailed() : e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Pass 1 纯流式 SHA-256 计算：64 KiB 缓冲，校验上限与声明长度一致。 */
    public static String computeStreamSha256(StreamOpener opener, long expectedLength) throws IOException {
        if (opener == null) throw new IOException(NativeHostBridge.t("上传流为空"));
        if (expectedLength < 0L) throw new IOException(NativeHostBridge.t("非法上传长度"));
        if (expectedLength > NativeHostBridge.MAX_STREAM_UPLOAD_BYTES) throw new IOException(NativeHostBridge.t("上传文件超过大小上限"));
        MessageDigest md;
        try { md = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IOException("SHA-256 unavailable", e); }
        byte[] buf = new byte[STREAM_BUF_BYTES];
        long total = 0L;
        try (InputStream in = opener.open()) {
            if (in == null) throw new IOException(NativeHostBridge.t("无法打开上传流"));
            for (int n; (n = in.read(buf)) != -1; ) {
                if (n == 0) continue;
                if (n > NativeHostBridge.MAX_STREAM_UPLOAD_BYTES - total) throw new IOException(NativeHostBridge.t("上传文件超过大小上限"));
                if (n > expectedLength - total) throw new IOException(NativeHostBridge.t("上传流长度超过声明值"));
                md.update(buf, 0, n);
                total += n;
            }
        }
        if (total != expectedLength) {
            throw new IOException(NativeHostBridge.f("上传流长度与声明不一致（{0} != {1}）", total, expectedLength));
        }
        return hexLower(md.digest());
    }

    public static SessionsResult fetchSessions(Context ctx, int limit) {
        int clamped = Math.max(50, Math.min(5000, limit));
        FetchResult res = getJsonWithAutoRefresh(ctx, "/api/sessions?limit=" + clamped);
        if (!res.ok()) return new SessionsResult(false, null, res.endpoint(), res.error());
        try {
            SessionSummary.Page page = SessionSummary.parsePage(res.body());
            return new SessionsResult(true, page, res.endpoint(), null);
        } catch (Exception e) {
            Log.w(TAG, "解析 /api/sessions 失败", e);
            return new SessionsResult(false, null, res.endpoint(), NativeHostBridge.f("解析会话列表失败：{0}", e.getMessage()));
        }
    }

    private static RawAttempt executeWithAutoRefresh(
        Context ctx, String method, String path, byte[] body, String contentType,
        Map<String, String> extraHeaders, int readTimeoutMs
    ) {
        boolean readOnly = isReadOnlyMethod(method);
        if (!NativeHostBridge.hasProvedGatewayCredentials()
                || (!readOnly && !NativeHostBridge.proveGateway(true))) {
            String err = refreshAndProve(ctx);
            if (err != null) return RawAttempt.fail(0, err, ReadFailureKind.DISCONNECTED, false);
        }
        RawAttempt firstAttempt = doRawRequest(method, path, body, contentType, extraHeaders, readTimeoutMs);
        if (firstAttempt.ok()) return firstAttempt;
        // 读超时/中断/超限不重试；写请求绝不自动重发（B3-01 / B3-04 / R-48）
        boolean shouldRetry = !firstAttempt.readTimeout()
            && shouldAutoRetryRead(method, firstAttempt.failureKind(), false);
        if (!shouldRetry) {
            if (!readOnly && firstAttempt.uncertainOutcome()) {
                return RawAttempt.fail(0, errUncertainOutcome(), firstAttempt.failureKind(), true);
            }
            return firstAttempt;
        }
        Log.i(TAG, "网关凭据失效或重启（code=" + firstAttempt.statusCode() + "），自动重证本地网关");
        String refreshErr = refreshAndProve(ctx);
        if (refreshErr != null) {
            return RawAttempt.fail(firstAttempt.statusCode(), refreshErr, firstAttempt.failureKind(), false);
        }
        return doRawRequest(method, path, body, contentType, extraHeaders, readTimeoutMs);
    }

    private static RawAttempt doRawRequest(
        String method, String path, byte[] body, String contentType,
        Map<String, String> extraHeaders, int readTimeoutMs
    ) {
        HttpURLConnection conn = null;
        boolean dispatched = false;
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(NativeHostBridge.t("请求已取消"));
            conn = NativeHostBridge.openGateway(method, path, body);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(Math.max(3000, readTimeoutMs));
            conn.setUseCaches(false);
            applyRequestHeaders(conn, extraHeaders);
            if (body != null && !isReadOnlyMethod(method)) {
                conn.setDoOutput(true);
                if (contentType != null && !contentType.isEmpty()) {
                    conn.setRequestProperty("Content-Type", contentType);
                }
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = conn.getOutputStream()) {
                    dispatched = true;
                    out.write(body);
                }
            }
            dispatched = true;
            return readHttpResponse(conn, path);
        } catch (IOException e) {
            ReadFailureKind kind = classifyReadException(e, Thread.currentThread().isInterrupted());
            String msg = e.getMessage();
            if (msg == null || msg.isEmpty()) {
                msg = kind == ReadFailureKind.READ_TIMEOUT ? errTimeout()
                    : (kind == ReadFailureKind.INTERRUPTED ? NativeHostBridge.t("请求已取消") : errConnectFailed());
            }
            boolean uncertain = dispatched && kind != ReadFailureKind.RESPONSE_TOO_LARGE
                && kind != ReadFailureKind.READ_TIMEOUT;
            return RawAttempt.fail(0, msg, kind, uncertain);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static RawAttempt readHttpResponse(HttpURLConnection conn, String path) throws IOException {
        int code = conn.getResponseCode();
        boolean okCode = code >= 200 && code < 300;
        InputStream stream = okCode ? conn.getInputStream() : conn.getErrorStream();
        byte[] respBytes = readBytesBounded(stream, okCode ? maxResponseBytesForPath(path) : MAX_ERROR_RESPONSE_BYTES);
        if (okCode) {
            return new RawAttempt(true, code, respBytes, endpoint(), null, ReadFailureKind.NONE, false);
        }
        String errBody = respBytes.length == 0 ? "" : new String(respBytes, StandardCharsets.UTF_8);
        return new RawAttempt(
            false, code, respBytes, endpoint(), extractErrorMessage(errBody, code),
            classifyReadStatus(code, false), false
        );
    }

    public static boolean isReservedHeader(String name) {
        if (name == null) return true;
        String k = name.trim();
        return k.isEmpty()
            || "X-CC-Sig".equalsIgnoreCase(k)
            || "X-CC-Body".equalsIgnoreCase(k)
            || "X-CC-Token".equalsIgnoreCase(k)
            || "X-CC-Nonce".equalsIgnoreCase(k)
            || "Cookie".equalsIgnoreCase(k)
            || "Host".equalsIgnoreCase(k);
    }

    private static void applyRequestHeaders(HttpURLConnection conn, Map<String, String> extraHeaders) {
        String lang = NativeHostBridge.lang();
        if (lang != null && !lang.isEmpty()) conn.setRequestProperty("X-CC-Lang", lang);
        if (extraHeaders == null || extraHeaders.isEmpty()) return;
        for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
            String raw = e.getKey(), v = e.getValue();
            if (raw == null || v == null) continue;
            String k = raw.trim();
            if (isReservedHeader(k)) continue;
            conn.setRequestProperty(k, v);
        }
    }

    private static byte[] jsonBytes(Map<String, Object> payload) {
        return JsonWriter.stringify(payload == null ? Map.of() : payload).getBytes(StandardCharsets.UTF_8);
    }

    private static String extractErrorMessage(String body, int code) {
        if (body != null && !body.isEmpty()) {
            try {
                Map<String, Object> m = MiniJson.asObj(MiniJson.parse(body));
                String msg = MiniJson.str(m, "message", "");
                if (!msg.isEmpty()) return msg;
                String err = MiniJson.str(m, "error", "");
                if (!err.isEmpty()) return err;
            } catch (Exception ignored) { /* 非 JSON 错误体退回状态码 */ }
        }
        return NativeHostBridge.f("网关返回 HTTP {0}", code);
    }

    public static String readUtf8Bounded(InputStream in, int maxBytes) throws IOException {
        return in == null ? "" : new String(readBytesBounded(in, maxBytes), StandardCharsets.UTF_8);
    }

    public static byte[] readBytesBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(NativeHostBridge.t("请求已取消"));
            return EMPTY_BYTES;
        }
        int cap = maxBytes > 0 ? maxBytes : MAX_DEFAULT_RESPONSE_BYTES;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        try (InputStream s = in) {
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(NativeHostBridge.t("请求已取消"));
                int n = s.read(buf);
                if (n == -1) break;
                if (n == 0) continue;
                if (n > cap - total) throw new ResponseTooLargeException(NativeHostBridge.f("网关响应体超过大小上限（{0} 字节）", cap));
                total += n;
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static String hexLower(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    private static String endpoint() {
        return NativeHostBridge.gatewayHost() + ":" + NativeHostBridge.gatewayPort();
    }
}
