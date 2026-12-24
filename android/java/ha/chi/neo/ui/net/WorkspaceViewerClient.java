package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.ViewerModels;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 原生文件查看器/编辑器网关客户端（零 View / WebView 依赖）：
 * - 保留路径末尾空格（绝不对 path 调用 trim）
 * - 二进制安全读取 /api/file（16 MiB + 1B 检测 TOO_LARGE、捕获 X-Mtime 与 Content-Type）
 * - 写操作 /api/file/save 与 /api/app/apk_install 绝不自动重试，解析 409 gone/changed 冲突
 */
public final class WorkspaceViewerClient {
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final int ERROR_CAP_BYTES = 64 * 1024;
    private static final int READ_BUF_BYTES = 16 * 1024;
    private static final int STAT_TIMEOUT_MS = 10_000, RAW_TIMEOUT_MS = 30_000;
    private static final int SAVE_TIMEOUT_MS = 20_000, DIFF_TIMEOUT_MS = 15_000, APK_TIMEOUT_MS = 125_000;
    private static final String SAVE_CT = "text/plain; charset=utf-8";

    public record StatResult(
        boolean ok, String path, boolean dir, String kind, long size, long mtime, boolean readonly, int statusCode, String error
    ) {
        public StatResult { path = nn(path); kind = nn(kind); error = nn(error); }
    }

    public record RawFileResult(
        boolean ok, byte[] bytes, String contentType, long mtime, boolean tooLarge, long contentLength, int statusCode, String error
    ) {
        public RawFileResult {
            bytes = bytes == null ? EMPTY_BYTES : bytes;
            contentType = nn(contentType);
            error = nn(error);
            contentLength = tooLarge
                ? Math.max(contentLength, ViewerModels.MAX_VIEW_BYTES + 1L)
                : (contentLength > 0L ? contentLength : bytes.length);
        }

        public RawFileResult(boolean ok, byte[] bytes, String contentType, long mtime, boolean tooLarge, int statusCode, String error) {
            this(ok, bytes, contentType, mtime, tooLarge,
                tooLarge ? ViewerModels.MAX_VIEW_BYTES + 1L : (bytes == null ? 0L : bytes.length),
                statusCode, error);
        }

        public long size() { return contentLength > 0L ? contentLength : (tooLarge ? ViewerModels.MAX_VIEW_BYTES + 1L : bytes.length); }
    }

    public record SimpleResult(boolean ok, String message, int statusCode) {
        public SimpleResult { message = nn(message); }
    }

    record RawAttempt(RawFileResult result, DevBridgeClient.ReadFailureKind failureKind) {}

    private WorkspaceViewerClient() {}

    /** 查询单文件/目录元信息：GET /api/file/stat?path=...（保留原始路径末尾空格）。 */
    public static StatResult statFile(Context ctx, String path) {
        if (path == null || path.isEmpty()) return new StatResult(false, "", false, "", 0L, 0L, false, 0, "path required");
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, buildStatUrl(path), STAT_TIMEOUT_MS);
        return parseStatBody(res.statusCode(), res.body(), res.error(), path);
    }

    /** 二进制安全读取单文件原始字节与 X-Mtime（超过 16 MiB 立即停止并标记 tooLarge=true）。 */
    public static RawFileResult fetchFileRaw(Context ctx, String path) {
        if (path == null || path.isEmpty()) return new RawFileResult(false, EMPTY_BYTES, "", 0L, false, 0, "path required");
        if (!NativeHostBridge.hasProvedGatewayCredentials()) {
            String err = DevBridgeClient.refreshAndProve(ctx);
            if (err != null) return new RawFileResult(false, EMPTY_BYTES, "", 0L, false, 0, err);
        }
        String reqPath = buildFileUrl(path);
        return fetchFileRawWith(() -> readRawOnce(reqPath), () -> DevBridgeClient.refreshAndProve(ctx));
    }

    static RawFileResult fetchFileRawWith(Supplier<RawAttempt> attemptFn, Supplier<String> refreshFn) {
        RawAttempt first = attemptFn.get();
        RawFileResult r = first.result();
        if (r.ok() || r.tooLarge()) return r;
        if (!DevBridgeClient.shouldAutoRetryRead("GET", first.failureKind(), false)) {
            return r;
        }
        String err = refreshFn.get();
        if (err != null) return new RawFileResult(false, EMPTY_BYTES, "", 0L, false, r.statusCode(), err);
        return attemptFn.get().result();
    }

    /** 保存文件内容：POST /api/file/save?path=...&mtime=...[&force=1]（写请求绝不自动重试）。 */
    public static ViewerModels.SaveOutcome saveFileBytes(
        Context ctx, String path, byte[] utf8Bytes, long mtime, boolean force
    ) {
        if (path == null || path.isEmpty()) return new ViewerModels.SaveOutcome(false, 0L, "", "path required");
        byte[] body = utf8Bytes == null ? EMPTY_BYTES : utf8Bytes;
        DevBridgeClient.FetchResult res = DevBridgeClient.postBytesWithAutoRefresh(
            ctx, buildSaveUrl(path, mtime, force), body, SAVE_CT, SAVE_TIMEOUT_MS);
        return parseSaveBody(res.statusCode(), res.body(), res.error());
    }

    /** 尽力拉取单文件 Git 统一 Diff；非仓库或报错时静默返回空串。 */
    public static String fetchFileGitDiff(Context ctx, String path) {
        if (path == null || path.isEmpty()) return "";
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, buildGitDiffUrl(path), DIFF_TIMEOUT_MS);
        return parseGitDiffBody(res.statusCode(), res.body());
    }

    /** 触发原生 APK 安装确认流：POST /api/app/apk_install { path }（写请求绝不自动重试）。 */
    public static SimpleResult installApk(Context ctx, String path) {
        if (path == null || path.isEmpty()) return new SimpleResult(false, "path required", 0);
        Map<String, Object> body = new LinkedHashMap<>(2);
        body.put("path", path);
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/app/apk_install", body, APK_TIMEOUT_MS);
        return parseSimpleBody(res.statusCode(), res.body(), res.error());
    }

    // ── 纯 JVM 可测路径构造与响应解析 ──

    public static String buildStatUrl(String path) { return "/api/file/stat?path=" + encodeQueryParam(nn(path)); }
    public static String buildFileUrl(String path) { return "/api/file?path=" + encodeQueryParam(nn(path)); }

    public static String buildSaveUrl(String path, long mtime, boolean force) {
        String base = "/api/file/save?path=" + encodeQueryParam(nn(path)) + "&mtime=" + Math.max(0L, mtime);
        return force ? base + "&force=1" : base;
    }

    public static String buildGitDiffUrl(String path) {
        String p = nn(path);
        return "/api/git/diff?dir=" + encodeQueryParam(parentDirOf(p)) + "&file=" + encodeQueryParam(p);
    }

    /** RFC 3986 查询参数编码：空格编码为 %20，保留文件名末尾空格，纯 JVM 可测。 */
    public static String encodeQueryParam(String value) {
        if (value == null || value.isEmpty()) return "";
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length + 16);
        final String hex = "0123456789ABCDEF";
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '-' || c == '_' || c == '.' || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(hex.charAt(c >>> 4)).append(hex.charAt(c & 0x0F));
            }
        }
        return out.toString();
    }

    public static StatResult parseStatBody(String body) { return parseStatBody(200, body, "", ""); }

    public static StatResult parseStatBody(int status, String body, String err, String fallbackPath) {
        Map<String, Object> o = parseJsonObjStrict(body);
        if (status >= 200 && status < 300) {
            if (o == null || body == null || body.isEmpty()) {
                return new StatResult(false, nn(fallbackPath), false, "", 0L, 0L, false, status,
                    pickError(Map.of(), (err != null && !err.isEmpty()) ? err : "invalid json", status));
            }
            String apiErr = MiniJson.str(o, "error", "");
            if (!apiErr.isEmpty()) {
                return new StatResult(false, nn(fallbackPath), false, "", 0L, 0L, false, status, MiniJson.str(o, "message", apiErr));
            }
            boolean dir = MiniJson.bool(o, "dir", false);
            return new StatResult(true, MiniJson.str(o, "path", nn(fallbackPath)), dir,
                MiniJson.str(o, "kind", dir ? "dir" : ""), Math.max(0L, MiniJson.numLong(o, "size", 0L)),
                MiniJson.numTimestampMs(o, "mtime", 0L), MiniJson.bool(o, "readonly", false), status, "");
        }
        return new StatResult(false, nn(fallbackPath), false, "", 0L, 0L, false, status, pickError(o == null ? Map.of() : o, err, status));
    }

    public static ViewerModels.SaveOutcome parseSaveBody(int status, String body, String err) {
        Map<String, Object> o = parseJsonObjStrict(body);
        if (status >= 200 && status < 300) {
            if (o == null) {
                return new ViewerModels.SaveOutcome(false, 0L, "",
                    pickError(Map.of(), (err != null && !err.isEmpty()) ? err : "invalid json", status));
            }
            if ((o.containsKey("ok") && !MiniJson.bool(o, "ok", false)) || !MiniJson.str(o, "error", "").isEmpty()) {
                return new ViewerModels.SaveOutcome(false, 0L, "", pickError(o, err, status));
            }
            return new ViewerModels.SaveOutcome(true, MiniJson.numTimestampMs(o, "mtime", 0L), "", "");
        }
        if (status == 409) {
            Map<String, Object> m = o == null ? Map.of() : o;
            String code = MiniJson.str(m, "error", "");
            String conflictKind = "gone".equals(code) ? "gone" : "changed";
            String msg = MiniJson.str(m, "message", code.isEmpty() ? conflictKind : code);
            return new ViewerModels.SaveOutcome(false, MiniJson.numTimestampMs(m, "mtime", 0L), conflictKind, msg);
        }
        return new ViewerModels.SaveOutcome(false, 0L, "", pickError(o == null ? Map.of() : o, err, status));
    }

    public static String parseGitDiffBody(int status, String body) {
        if (status < 200 || status >= 300 || body == null || body.isEmpty()) return "";
        Map<String, Object> o = parseJsonObjStrict(body);
        if (o == null || MiniJson.bool(o, "notRepo", false) || !MiniJson.str(o, "error", "").isEmpty()) return "";
        return MiniJson.str(o, "diff", "");
    }

    public static SimpleResult parseSimpleBody(int status, String body, String err) {
        Map<String, Object> o = parseJsonObjStrict(body);
        if (status >= 200 && status < 300) {
            if (o == null) {
                return new SimpleResult(false, pickError(Map.of(), (err != null && !err.isEmpty()) ? err : "invalid json", status), status);
            }
            boolean ok = o.containsKey("ok") ? MiniJson.bool(o, "ok", false) : MiniJson.str(o, "error", "").isEmpty();
            return new SimpleResult(ok, MiniJson.str(o, "message", ok ? "" : MiniJson.str(o, "error", "")), status);
        }
        return new SimpleResult(false, pickError(o == null ? Map.of() : o, err, status), status);
    }

    /** 解析 X-Mtime 头（兼容 Node fs.statSync.mtimeMs 浮点毫秒字符串）。 */
    public static long parseMtimeHeader(String raw) {
        if (raw == null || raw.isEmpty()) return 0L;
        String s = raw.trim();
        if (s.isEmpty()) return 0L;
        try {
            double d = Double.parseDouble(s);
            return (Double.isFinite(d) && d >= 0.0 && d <= 9007199254740991.0) ? (long) Math.floor(d) : 0L;
        } catch (NumberFormatException ignored) {
            /* 非法 X-Mtime 头降级为 0 */
            return 0L;
        }
    }

    private static RawAttempt readRawOnce(String reqPath) {
        HttpURLConnection conn = null;
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("cancelled");
            conn = NativeHostBridge.openGateway("GET", reqPath, null);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(RAW_TIMEOUT_MS);
            conn.setUseCaches(false);
            String lang = NativeHostBridge.lang();
            if (lang != null && !lang.isEmpty()) conn.setRequestProperty("X-CC-Lang", lang);
            int status = conn.getResponseCode();
            String ct = nn(conn.getContentType());
            long mtime = parseMtimeHeader(conn.getHeaderField("X-Mtime"));
            if (status >= 200 && status < 300) {
                long len = conn.getContentLengthLong();
                if (len > ViewerModels.MAX_VIEW_BYTES) {
                    long exact = Math.max(len, ViewerModels.MAX_VIEW_BYTES + 1L);
                    return new RawAttempt(
                        new RawFileResult(false, EMPTY_BYTES, ct, mtime, true, exact, status, ""),
                        DevBridgeClient.ReadFailureKind.RESPONSE_TOO_LARGE
                    );
                }
                int initCap = len > 0L ? (int) Math.min(len, 65536L) : 8192;
                byte[] bytes = readUpToMax(conn.getInputStream(), (int) ViewerModels.MAX_VIEW_BYTES, initCap);
                if (bytes == null) {
                    long exact = len > 0L ? Math.max(len, ViewerModels.MAX_VIEW_BYTES + 1L) : (ViewerModels.MAX_VIEW_BYTES + 1L);
                    return new RawAttempt(
                        new RawFileResult(false, EMPTY_BYTES, ct, mtime, true, exact, status, ""),
                        DevBridgeClient.ReadFailureKind.RESPONSE_TOO_LARGE
                    );
                }
                return new RawAttempt(
                    new RawFileResult(true, bytes, ct, mtime, false, bytes.length, status, ""),
                    DevBridgeClient.ReadFailureKind.NONE
                );
            }
            byte[] errBytes = readUpToMax(conn.getErrorStream(), ERROR_CAP_BYTES, 1024);
            String errBody = errBytes == null || errBytes.length == 0 ? "" : new String(errBytes, StandardCharsets.UTF_8);
            Map<String, Object> errObj = parseJsonObjStrict(errBody);
            return new RawAttempt(
                new RawFileResult(false, EMPTY_BYTES, ct, mtime, false, 0L, status, pickError(errObj == null ? Map.of() : errObj, "", status)),
                DevBridgeClient.classifyReadStatus(status, false)
            );
        } catch (IOException e) {
            DevBridgeClient.ReadFailureKind kind = DevBridgeClient.classifyReadException(e, Thread.currentThread().isInterrupted());
            String msg = e.getMessage();
            if (msg == null || msg.isEmpty()) {
                msg = kind == DevBridgeClient.ReadFailureKind.READ_TIMEOUT ? "timeout"
                    : (kind == DevBridgeClient.ReadFailureKind.INTERRUPTED ? "cancelled" : "io error");
            }
            return new RawAttempt(new RawFileResult(false, EMPTY_BYTES, "", 0L, false, 0, msg), kind);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 读取最多 maxBytes 字节；读到第 maxBytes+1 字节时立即返回 null 表示 TOO_LARGE。 */
    private static byte[] readUpToMax(InputStream in, int maxBytes, int initCap) throws IOException {
        if (in == null) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("cancelled");
            return EMPTY_BYTES;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, initCap));
        byte[] buf = new byte[READ_BUF_BYTES];
        int total = 0;
        try (InputStream s = in) {
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("cancelled");
                int n = s.read(buf);
                if (n == -1) break;
                if (n == 0) continue;
                if (n > maxBytes - total) return null;
                out.write(buf, 0, n);
                total += n;
            }
        }
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObjStrict(String body) {
        if (body == null || body.isEmpty()) return Map.of();
        try {
            Object parsed = MiniJson.parse(body);
            return parsed instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        } catch (RuntimeException ignored) {
            /* 非 JSON 对象响应体返回 null 供调用方安全降级 */
            return null;
        }
    }

    private static String pickError(Map<String, Object> o, String fallbackErr, int status) {
        String msg = MiniJson.str(o, "message", "");
        if (!msg.isEmpty()) return msg;
        String err = MiniJson.str(o, "error", "");
        if (!err.isEmpty()) return err;
        return (fallbackErr != null && !fallbackErr.isEmpty()) ? fallbackErr : (status > 0 ? ("HTTP " + status) : "io error");
    }

    private static String parentDirOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash <= 0 ? "/" : path.substring(0, slash);
    }

    private static String nn(String s) { return s == null ? "" : s; }
}
