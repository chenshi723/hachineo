package com.local.droidhand;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 本地 HTTP 桥接请求参数与查询串解析：
 * - 统一保持 JSON body 优先于 URL query、body 显式 null 回落到 query 的既有语义；
 * - 所有数值/范围/类型校验失败统一抛出 {@link InvalidParameterException}（映射 HTTP 400）；
 * - 仅使用 JDK 8 标准库 + org.json，便于在纯 JVM 环境下直接回归测试。
 */
final class BridgeParams {

    private BridgeParams() {
    }

    static final class InvalidParameterException extends Exception {
        final String parameter;

        InvalidParameterException(String parameter) {
            super("invalid_parameter: " + parameter);
            this.parameter = parameter;
        }
    }

    /** 不可变解析后的请求路径与查询参数（首次出现键优先，对齐 Android Uri.getQueryParameter）。 */
    static final class Query {
        private static final Query EMPTY = new Query("/", Collections.<String, String>emptyMap());

        private final String path;
        private final Map<String, String> params;

        private Query(String path, Map<String, String> params) {
            this.path = path;
            this.params = params;
        }

        static Query empty() {
            return EMPTY;
        }

        static Query parse(String rawTarget) {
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

            // 兼容绝对 URI 形态（如 http://127.0.0.1:18765/health?k=v）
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
                return new Query(decodedPath, Collections.<String, String>emptyMap());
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
            return new Query(decodedPath, Collections.unmodifiableMap(map));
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

    static boolean hasParam(JSONObject body, Query query, String key) {
        return (body != null && body.has(key)) || (query != null && query.has(key));
    }

    static boolean hasNonNullParam(JSONObject body, Query query, String key) {
        return (body != null && body.has(key) && !body.isNull(key))
                || (query != null && query.has(key));
    }

    static String param(JSONObject body, Query query, String key) {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object value = body.opt(key);
            if (value instanceof String) {
                return (String) value;
            }
            return String.valueOf(value);
        }
        if (query == null) {
            return "";
        }
        String value = query.get(key);
        return value == null ? "" : value;
    }

    static int intParam(JSONObject body, Query query, String key, int fallback)
            throws InvalidParameterException {
        return intParam(body, query, key, fallback, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    static int intParam(JSONObject body, Query query, String key, int fallback,
                        int min, int max) throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                throw new InvalidParameterException(key);
            }
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d < min || d > max) {
                    throw new InvalidParameterException(key);
                }
                return (int) d;
            }
        }
        String value = param(body, query, key);
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            double d = Double.parseDouble(value.trim());
            if (Double.isNaN(d) || Double.isInfinite(d) || d < min || d > max) {
                throw new InvalidParameterException(key);
            }
            return (int) d;
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key);
        }
    }

    static long longParam(JSONObject body, Query query, String key, long fallback)
            throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                throw new InvalidParameterException(key);
            }
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new InvalidParameterException(key);
                }
                return ((Number) raw).longValue();
            }
        }
        String value = param(body, query, key);
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key);
        }
    }

    static float floatParam(JSONObject body, Query query, String key, float fallback)
            throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                throw new InvalidParameterException(key);
            }
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new InvalidParameterException(key);
                }
                return (float) d;
            }
        }
        String value = param(body, query, key);
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            double d = Double.parseDouble(value.trim());
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new InvalidParameterException(key);
            }
            return (float) d;
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key);
        }
    }

    static boolean boolParam(JSONObject body, Query query, String key, boolean fallback) {
        String value = param(body, query, key);
        if (value.isEmpty()) {
            return fallback;
        }
        return "1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
    }

    static String readObserveMode(JSONObject body, Query query) {
        String mode = param(body, query, "observe").trim().toLowerCase(Locale.ROOT);
        return mode.isEmpty() ? "none" : mode;
    }

    static String readPolicy(JSONObject body, Query query) {
        String p = param(body, query, "policy").trim().toLowerCase(Locale.ROOT);
        return p.isEmpty() ? "normal" : p;
    }

    static int readWaitMs(JSONObject body, Query query) throws InvalidParameterException {
        int wait = intParam(body, query, "wait_ms", 0, 0, Integer.MAX_VALUE);
        if (wait <= 0) {
            wait = intParam(body, query, "wait", 0, 0, Integer.MAX_VALUE);
        }
        return wait;
    }

    static int parsePositiveInt(String val, int fallback) {
        if (val == null || val.trim().isEmpty()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(val.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            // 非法正整数头值回落到调用方默认值
            return fallback;
        }
    }

    static String uriEncode(String value) {
        if (value == null) {
            return "";
        }
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Throwable t) {
            // UTF-8 始终受 JVM 支持；极端异常下返回原值
            return value;
        }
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

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }
}
