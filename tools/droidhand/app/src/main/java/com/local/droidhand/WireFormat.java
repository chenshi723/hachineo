package com.local.droidhand;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 纯无状态 HTTP/1.1 线编码与目标解析工具（R-137）：
 * - 由 App 桥接服务与特权核心协议层共同复用；
 * - 仅包含无状态字节/头编解码、JSON 对象解码、ETag 比较、回环 Host 校验与 URL 查询串解析；
 * - 绝不持有任何运行时状态、鉴权令牌、Android Context 或服务引用。
 */
final class WireFormat {

    static final int MERGED_WRITE_LIMIT = 512 * 1024;

    static final class LineTooLongException extends IOException {
        LineTooLongException() {
            super("line_too_long");
        }
    }

    /** 不可变解析后的请求路径与查询参数（首次出现键优先，对齐 Android Uri.getQueryParameter）。 */
    static final class ParsedTarget {
        private static final ParsedTarget EMPTY =
                new ParsedTarget("/", Collections.<String, String>emptyMap());

        private final String path;
        private final Map<String, String> params;

        private ParsedTarget(String path, Map<String, String> params) {
            this.path = path;
            this.params = params;
        }

        static ParsedTarget parse(String rawTarget) {
            if (rawTarget == null || rawTarget.isEmpty()) {
                return EMPTY;
            }
            String work = rawTarget;
            int hashIdx = work.indexOf('#');
            if (hashIdx >= 0) {
                work = work.substring(0, hashIdx);
            }
            int qIdx = work.indexOf('?');
            String rawPath = qIdx >= 0 ? work.substring(0, qIdx) : work;
            String rawQuery = qIdx >= 0 ? work.substring(qIdx + 1) : "";

            int schemeIdx = rawPath.indexOf("://");
            if (schemeIdx > 0) {
                int slashAfterAuth = rawPath.indexOf('/', schemeIdx + 3);
                rawPath = slashAfterAuth >= 0 ? rawPath.substring(slashAfterAuth) : "/";
            }

            String decodedPath = decodePercent(rawPath, false);
            if (decodedPath.isEmpty()) {
                decodedPath = "/";
            }
            if (rawQuery.isEmpty()) {
                return new ParsedTarget(decodedPath, Collections.<String, String>emptyMap());
            }
            Map<String, String> map = new LinkedHashMap<>();
            int start = 0;
            int len = rawQuery.length();
            while (start <= len) {
                int amp = rawQuery.indexOf('&', start);
                int end = amp < 0 ? len : amp;
                if (end > start) {
                    String pair = rawQuery.substring(start, end);
                    int eq = pair.indexOf('=');
                    String k = decodePercent(eq >= 0 ? pair.substring(0, eq) : pair, true);
                    String v = eq >= 0 ? decodePercent(pair.substring(eq + 1), true) : "";
                    if (!k.isEmpty() && !map.containsKey(k)) {
                        map.put(k, v);
                    }
                }
                if (amp < 0) {
                    break;
                }
                start = amp + 1;
            }
            return new ParsedTarget(decodedPath, Collections.unmodifiableMap(map));
        }

        String path() {
            return path;
        }

        String get(String key) {
            return key == null ? null : params.get(key);
        }

        boolean has(String key) {
            return key != null && params.containsKey(key);
        }
    }

    private WireFormat() {
    }

    static String readLine(InputStream in, int maxLine) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buffer.write(b);
            }
            if (buffer.size() > maxLine) {
                throw new LineTooLongException();
            }
        }
        if (b == -1 && buffer.size() == 0) {
            return null;
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    static boolean hasSecFetchHeader(Map<String, String> headers) {
        for (String key : headers.keySet()) {
            if (key.startsWith("sec-fetch-")) {
                return true;
            }
        }
        return false;
    }

    static boolean isAllowedHost(String host, int boundPort) {
        if (host == null) {
            return false;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if ("127.0.0.1".equals(normalized)) {
            return true;
        }
        return boundPort > 0 && ("127.0.0.1:" + boundPort).equals(normalized);
    }

    static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** 解析 Content-Length 数值：合法返回字节数；非法数字返回 -1；超限或溢出返回 -2。 */
    static int parseContentLength(String rawLength, int maxBody) {
        if (rawLength == null) {
            return 0;
        }
        if (!isAsciiDigits(rawLength)) {
            return -1;
        }
        long parsed;
        try {
            parsed = Long.parseLong(rawLength);
        } catch (NumberFormatException e) {
            return -2;
        }
        return parsed > maxBody ? -2 : (int) parsed;
    }

    /** 在截止时间内读取固定字节数；EOF 提前结束返回 null，超时抛 SocketTimeoutException。 */
    static byte[] readExactBytes(Socket client, InputStream in, int length,
                                 long deadlineMs, LongSupplier clock) throws IOException {
        byte[] buf = new byte[length];
        int read = 0;
        while (read < length) {
            long rem = deadlineMs - clock.getAsLong();
            if (rem <= 0L) {
                throw new SocketTimeoutException("body_timeout");
            }
            client.setSoTimeout((int) Math.min(Integer.MAX_VALUE, rem));
            int n = in.read(buf, read, length - read);
            if (n < 0) {
                return null;
            }
            read += n;
        }
        return buf;
    }

    /** 检查浏览器上下文、Host 与 Transfer-Encoding 守卫；通过返回 null，否则返回 error code。 */
    static String checkLoopbackGuards(Map<String, String> headers, int boundPort) {
        if (headers.containsKey("origin")) {
            return "origin_forbidden";
        }
        if (headers.containsKey("referer") || hasSecFetchHeader(headers)) {
            return "browser_request_forbidden";
        }
        String host = headers.get("host");
        if (host == null || host.isEmpty()) {
            return "missing_host";
        }
        if (!isAllowedHost(host, boundPort)) {
            return "invalid_host";
        }
        String transferEncoding = headers.get("transfer-encoding");
        if (transferEncoding != null && !transferEncoding.isEmpty()) {
            return "transfer_encoding_unsupported";
        }
        return null;
    }

    static boolean hasRawParam(JSONObject body, ParsedTarget query, String key) {
        return (body != null && body.has(key)) || (query != null && query.has(key));
    }

    static boolean hasParam(JSONObject body, ParsedTarget query, String key) {
        return (body != null && body.has(key) && !body.isNull(key))
                || (query != null && query.has(key));
    }

    static String stringParam(JSONObject body, ParsedTarget query, String key) {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object value = body.opt(key);
            return value instanceof String ? (String) value : String.valueOf(value);
        }
        String value = query == null ? null : query.get(key);
        return value == null ? "" : value;
    }

    static int intParam(JSONObject body, ParsedTarget query, String key, int fallback) {
        Double parsed = parseFiniteDouble(body, query, key, "number");
        if (parsed == null) {
            return fallback;
        }
        double d = parsed.doubleValue();
        if (d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(key + " out of range");
        }
        return (int) d;
    }

    static long longParam(JSONObject body, ParsedTarget query, String key, long fallback) {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Number) {
                return ((Number) raw).longValue();
            }
        }
        String value = stringParam(body, query, key).trim();
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " is not a valid long");
        }
    }

    static float floatParam(JSONObject body, ParsedTarget query, String key, float fallback) {
        Double parsed = parseFiniteDouble(body, query, key, "float");
        return parsed == null ? fallback : (float) parsed.doubleValue();
    }

    static boolean boolParam(JSONObject body, ParsedTarget query, String key, boolean fallback) {
        String value = stringParam(body, query, key);
        if (value.isEmpty()) {
            return fallback;
        }
        return "1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
    }

    private static Double parseFiniteDouble(JSONObject body, ParsedTarget query,
                                            String key, String typeName) {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException(key + " out of range");
                }
                return Double.valueOf(d);
            }
        }
        String value = stringParam(body, query, key).trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            double d = Double.parseDouble(value);
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException(key + " out of range");
            }
            return Double.valueOf(d);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " is not a valid " + typeName);
        }
    }

    /** 将 UTF-8 请求体解码为 JSON 对象；非 `{...}` 或解析失败返回 null。 */
    static JSONObject parseJsonObject(byte[] bodyBytes) {
        if (bodyBytes == null || bodyBytes.length == 0) {
            return new JSONObject();
        }
        String text = new String(bodyBytes, StandardCharsets.UTF_8).trim();
        if (!text.startsWith("{") || !text.endsWith("}")) {
            return null;
        }
        try {
            return new JSONObject(text);
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean sendJson(OutputStream out, int code, JSONObject object,
                            boolean[] responseStarted, boolean keepAlive) throws IOException {
        return sendBytes(out, code, "application/json; charset=utf-8",
                object.toString().getBytes(StandardCharsets.UTF_8), null,
                responseStarted, keepAlive);
    }

    static void sendJsonSafe(OutputStream out, int code, JSONObject object,
                             boolean[] responseStarted) {
        if (out == null || object == null || (responseStarted != null && responseStarted[0])) {
            return;
        }
        try {
            sendJson(out, code, object, responseStarted, false);
        } catch (Throwable ignored) {
            // 连接已断开时放弃错误回写，保持至多单次响应提交
        }
    }

    static boolean sendNotModified(OutputStream out, Map<String, String> extraHeaders,
                                   boolean[] responseStarted, boolean keepAlive) throws IOException {
        byte[] head = responseHead(304, null, -1L, extraHeaders, keepAlive)
                .getBytes(StandardCharsets.ISO_8859_1);
        if (responseStarted != null) {
            responseStarted[0] = true;
        }
        out.write(head);
        out.flush();
        return keepAlive;
    }

    static boolean sendBytes(OutputStream out, int code, String contentType, byte[] body,
                             Map<String, String> extraHeaders, boolean[] responseStarted,
                             boolean keepAlive) throws IOException {
        boolean effectiveKeepAlive = keepAlive && code < 400;
        byte[] head = responseHead(code, contentType, body.length, extraHeaders, effectiveKeepAlive)
                .getBytes(StandardCharsets.ISO_8859_1);
        if (responseStarted != null) {
            responseStarted[0] = true;
        }
        if (body.length <= MERGED_WRITE_LIMIT) {
            byte[] combined = new byte[head.length + body.length];
            System.arraycopy(head, 0, combined, 0, head.length);
            System.arraycopy(body, 0, combined, head.length, body.length);
            out.write(combined);
        } else {
            out.write(head);
            out.write(body);
        }
        out.flush();
        return effectiveKeepAlive;
    }

    static String responseHead(int code, String contentType, long length,
                               Map<String, String> extraHeaders, boolean keepAlive) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        if (contentType != null && !contentType.isEmpty()) {
            sb.append("Content-Type: ")
                    .append(sanitizeHeaderValue(contentType, "application/octet-stream"))
                    .append("\r\n");
        }
        if (length >= 0L) {
            sb.append("Content-Length: ").append(length).append("\r\n");
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                String sk = sanitizeHeaderValue(entry.getKey(), "");
                String sv = sanitizeHeaderValue(entry.getValue(), "");
                if (!sk.isEmpty() && !sv.isEmpty()) {
                    sb.append(sk).append(": ").append(sv).append("\r\n");
                }
            }
        }
        if (keepAlive) {
            sb.append("Connection: keep-alive\r\n");
            sb.append("Keep-Alive: timeout=2, max=100\r\n");
        } else {
            sb.append("Connection: close\r\n");
        }
        sb.append("Cache-Control: no-store\r\n\r\n");
        return sb.toString();
    }

    static String sanitizeHeaderValue(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                continue;
            }
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isEmpty() || etag == null || etag.isEmpty()) {
            return false;
        }
        String target = stripTag(etag);
        for (String part : ifNoneMatch.split(",")) {
            String candidate = stripTag(part);
            if ("*".equals(candidate) || target.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    static String stripTag(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("W/") || s.startsWith("w/")) {
            s = s.substring(2).trim();
        }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        return s;
    }

    static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 409: return "Conflict";
            case 410: return "Gone";
            case 413: return "Payload Too Large";
            case 423: return "Locked";
            case 428: return "Precondition Required";
            case 431: return "Request Header Fields Too Large";
            case 501: return "Not Implemented";
            case 503: return "Service Unavailable";
            default: return "Internal Server Error";
        }
    }

    private static String decodePercent(String raw, boolean plusAsSpace) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int len = raw.length();
        boolean needsDecode = false;
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '%' || (plusAsSpace && c == '+')) {
                needsDecode = true;
                break;
            }
        }
        if (!needsDecode) {
            return raw;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (plusAsSpace && c == '+') {
                out.write(' ');
            } else if (c == '%' && i + 2 < len) {
                int hi = hexDigit(raw.charAt(i + 1));
                int lo = hexDigit(raw.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
                out.write('%');
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }
}
