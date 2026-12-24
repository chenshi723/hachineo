package ha.chi.neo.ui.web;

import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import ha.chi.neo.ui.model.ToolBrowserPolicy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地 HTML 预览虚拟 Origin 回环反代（每预览独立随机 https://<uuid>.preview.hachineo.invalid）：
 * - 与 localhost Cookie/Storage 罐彻底隔离，跨目录与跨预览零共享；
 * - 强制追加 /<cap> 前缀反代至 http://127.0.0.1:<port>/<cap><rawPath>（Proxy.NO_PROXY），
 *   丢弃请求与响应中的 Cookie/Set-Cookie，透传 Range 206，无 charset 时传 null 保护 GBK/二进制；
 * - 离线/未获批主文档按 ISO-8859-1 字节无损在 <head> 最前注入 WebRTC 冻结桩，防止 ICE/STUN 旁路外泄。
 */
public final class BrowserPreviewProxy implements AutoCloseable {
    public static final String PREVIEW_HOST_SUFFIX = ".preview.hachineo.invalid";
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int MAX_ACTIVE_CONNS = 24;
    private static final int MAX_INJECT_HTML_BYTES = 16 * 1024 * 1024;
    private static final Pattern HEAD_TAG = Pattern.compile("<head\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_TAG = Pattern.compile("<html\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DOCTYPE_TAG = Pattern.compile("<!doctype[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern CSP_BLOCKED_URL = Pattern.compile("'((?:https?|wss?)://[^'\\s]+)'", Pattern.CASE_INSENSITIVE);

    static final String WEBRTC_FREEZE_STUB =
        "<script>(function(){var f=function(){throw new DOMException(\"WebRTC blocked in offline preview\",\"SecurityError\");};"
            + "[\"RTCPeerConnection\",\"webkitRTCPeerConnection\",\"mozRTCPeerConnection\"].forEach(function(k){"
            + "try{Object.defineProperty(window,k,{value:f,writable:false,configurable:false});}catch(e){void 0}});})();</script>";

    private static final Executor DISCONNECT_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-preview-disconnect");
        t.setDaemon(true);
        return t;
    });

    private final int upstreamPort;
    private final String cap;
    private final String virtualHost;
    private final URI virtualOrigin;
    private final URI virtualPageUrl;
    private final Set<HttpURLConnection> active = new HashSet<>();
    private volatile boolean closed;

    public BrowserPreviewProxy(URI granted) {
        if (granted == null || granted.getPort() < 1024) {
            throw new IllegalArgumentException("Invalid preview grant");
        }
        String extractedCap = ToolBrowserPolicy.extractPreviewCap(granted);
        if (extractedCap.isEmpty()) {
            throw new IllegalArgumentException("Missing preview capability");
        }
        String rawPath = granted.getRawPath();
        String relPath = rawPath != null && rawPath.length() > 1 + extractedCap.length()
            ? rawPath.substring(1 + extractedCap.length()) : "/";
        if (!relPath.startsWith("/")) relPath = "/" + relPath;
        this.upstreamPort = granted.getPort();
        this.cap = extractedCap;
        this.virtualHost = UUID.randomUUID().toString().toLowerCase(Locale.ROOT) + PREVIEW_HOST_SUFFIX;
        this.virtualOrigin = URI.create("https://" + virtualHost);
        this.virtualPageUrl = URI.create("https://" + virtualHost + relPath);
    }

    public String virtualHost() { return virtualHost; }
    public URI virtualOrigin() { return virtualOrigin; }
    public URI virtualPageUrl() { return virtualPageUrl; }
    public String cap() { return cap; }
    public int upstreamPort() { return upstreamPort; }
    public boolean isClosed() { return closed; }

    public boolean matchesUrl(String url) { return matchesVirtualHost(url, virtualHost); }

    /** 阻止联网预览页直接访问底层 127.0.0.1/localhost 预览端口以绕过虚拟 Origin 隔离。 */
    public boolean isRawUpstreamUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        URI u = ToolBrowserPolicy.webUrl(url.trim());
        if (u == null || !"http".equalsIgnoreCase(u.getScheme()) || u.getPort() != upstreamPort) return false;
        String h = u.getHost();
        return "localhost".equalsIgnoreCase(h) || "127.0.0.1".equals(h) || "[::1]".equals(h);
    }

    public String rewriteToUpstream(String virtualUrl) {
        return buildUpstreamUrl(virtualUrl, virtualHost, upstreamPort, cap);
    }

    public WebResourceResponse intercept(WebResourceRequest req, boolean offline) {
        if (closed || req == null || req.getUrl() == null) return statusResponse(403, "Forbidden");
        String rawUrl = req.getUrl().toString();
        if (!matchesUrl(rawUrl)) return statusResponse(403, "Forbidden");
        if (findHeader(req.getRequestHeaders(), "Service-Worker") != null) return statusResponse(403, "Forbidden");
        String method = req.getMethod() == null ? "GET" : req.getMethod().toUpperCase(Locale.ROOT);
        if ("POST".equals(method) && isCspReportPath(rawUrl, virtualHost, cap)) {
            return statusResponse(204, "No Content");
        }
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            return statusResponse(405, "Method Not Allowed");
        }
        String upstreamUrl = rewriteToUpstream(rawUrl);
        if (upstreamUrl == null) return statusResponse(403, "Forbidden");

        HttpURLConnection conn;
        try {
            conn = (HttpURLConnection) URI.create(upstreamUrl).toURL().openConnection(Proxy.NO_PROXY);
        } catch (IOException | IllegalArgumentException e) {
            return statusResponse(502, "Bad Gateway");
        }
        synchronized (this) {
            if (closed || active.size() >= MAX_ACTIVE_CONNS) {
                conn.disconnect();
                return statusResponse(503, "Service Unavailable");
            }
            active.add(conn);
        }
        boolean retain = false;
        try {
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestMethod(method);
            conn.setRequestProperty("X-CC-Preview-Up", "1");
            String fetchDest = sanitizeHeaderValue(findHeader(req.getRequestHeaders(), "Sec-Fetch-Dest"));
            boolean subDoc = !req.isForMainFrame() && isDocumentLikeRequest(rawUrl, req.getRequestHeaders());
            boolean navMode = req.isForMainFrame() || subDoc
                || "iframe".equalsIgnoreCase(fetchDest) || "frame".equalsIgnoreCase(fetchDest);
            conn.setRequestProperty("Sec-Fetch-Mode", navMode ? "navigate" : "no-cors");
            if (fetchDest != null) conn.setRequestProperty("Sec-Fetch-Dest", fetchDest);
            else if (subDoc) conn.setRequestProperty("Sec-Fetch-Dest", "iframe");
            conn.setRequestProperty("Accept-Encoding", "identity");
            String range = sanitizeHeaderValue(findHeader(req.getRequestHeaders(), "Range"));
            if (range != null) conn.setRequestProperty("Range", range);

            int code = conn.getResponseCode();
            String reason = nonEmptyReason(code, conn.getResponseMessage());
            String[] ct = parseContentType(conn.getContentType());
            String mime = ct[0], charset = ct[1];
            Map<String, String> headers = filterResponseHeaders(conn.getHeaderFields());
            boolean isHtmlDoc = "text/html".equals(mime) || "application/xhtml+xml".equals(mime);
            if (offline && (req.isForMainFrame() || isHtmlDoc) && !hasHeaderIgnoreCase(headers, "Content-Security-Policy")) {
                headers.put("Content-Security-Policy", offlineFallbackCsp(cap));
            }
            if ("HEAD".equals(method) || code == 204 || code == 304) {
                return new WebResourceResponse(mime, charset, code, reason, headers, new ByteArrayInputStream(new byte[0]));
            }
            if (offline && code == 200 && isHtmlDoc) {
                if (conn.getContentLengthLong() > MAX_INJECT_HTML_BYTES) return statusResponse(413, "Payload Too Large");
                byte[] body = readBounded(conn.getInputStream(), MAX_INJECT_HTML_BYTES);
                if (body == null) return statusResponse(413, "Payload Too Large");
                byte[] patched = injectOfflineWebRtcStub(body);
                setContentLength(headers, patched.length);
                return new WebResourceResponse(mime, charset, code, reason, headers, new ByteArrayInputStream(patched));
            }
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (stream == null) {
                return new WebResourceResponse(mime, charset, code, reason, headers, new ByteArrayInputStream(new byte[0]));
            }
            retain = true;
            HttpURLConnection bound = conn;
            InputStream wrapped = new FilterInputStream(stream) {
                @Override public void close() {
                    release(bound);
                    try { super.close(); }
                    catch (IOException ignored) { /* 底层连接已断开 */ }
                }
            };
            return new WebResourceResponse(mime, charset, code, reason, headers, wrapped);
        } catch (IOException e) {
            return statusResponse(502, "Bad Gateway");
        } finally {
            if (!retain) release(conn);
        }
    }

    private void release(HttpURLConnection conn) {
        synchronized (this) { active.remove(conn); }
        conn.disconnect();
    }

    @Override public void close() {
        List<HttpURLConnection> copy;
        synchronized (this) {
            if (closed) return;
            closed = true;
            copy = new ArrayList<>(active);
            active.clear();
        }
        if (!copy.isEmpty()) DISCONNECT_IO.execute(() -> copy.forEach(HttpURLConnection::disconnect));
    }

    // ── 纯 Java 可测契约工具方法 ────────────────────────────────────────────

    public static boolean matchesVirtualHost(String rawUrl, String expectedHost) {
        String[] parts = splitVirtualHttps(rawUrl, expectedHost);
        return parts != null;
    }

    public static boolean isCspReportPath(String rawUrl, String expectedHost, String cap) {
        if (cap == null || cap.isEmpty()) return false;
        String[] parts = splitVirtualHttps(rawUrl, expectedHost);
        return parts != null && ("/__cc/csp/" + cap).equals(parts[0]);
    }

    public static String buildUpstreamUrl(String rawUrl, String expectedHost, int port, String cap) {
        if (port < 1024 || port > 65535 || cap == null || !cap.matches("[0-9a-f]{24}")) return null;
        String[] parts = splitVirtualHttps(rawUrl, expectedHost);
        if (parts == null) return null;
        String rawPath = parts[0];
        String rawQuery = parts[1];
        if (rawPath.indexOf('\r') >= 0 || rawPath.indexOf('\n') >= 0 || rawPath.indexOf('\0') >= 0) return null;
        if (rawQuery != null && (rawQuery.indexOf('\r') >= 0 || rawQuery.indexOf('\n') >= 0 || rawQuery.indexOf('\0') >= 0)) {
            return null;
        }
        return "http://127.0.0.1:" + port + "/" + cap + rawPath + (rawQuery == null ? "" : "?" + rawQuery);
    }

    /** 解析 https://<expectedHost>[:443]<rawPath>[?<rawQuery>][#...]，返回 {rawPath, rawQuery}。 */
    private static String[] splitVirtualHttps(String rawUrl, String expectedHost) {
        if (rawUrl == null || expectedHost == null || expectedHost.isEmpty()) return null;
        String s = rawUrl.trim();
        if (!s.regionMatches(true, 0, "https://", 0, 8)) return null;
        int authEnd = s.length();
        for (int i = 8; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') return null;
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
        }
        String authority = s.substring(8, authEnd);
        if (authority.isEmpty() || authority.indexOf('@') >= 0) return null;
        String lowAuth = authority.toLowerCase(Locale.ROOT);
        String lowHost = expectedHost.toLowerCase(Locale.ROOT);
        if (!lowAuth.equals(lowHost) && !lowAuth.equals(lowHost + ":443")) return null;
        int hash = s.indexOf('#', authEnd);
        String tail = hash >= 0 ? s.substring(authEnd, hash) : s.substring(authEnd);
        int q = tail.indexOf('?');
        String rawPath = q >= 0 ? tail.substring(0, q) : tail;
        String rawQuery = q >= 0 ? tail.substring(q + 1) : null;
        if (rawPath.isEmpty()) rawPath = "/";
        if (!rawPath.startsWith("/")) return null;
        return new String[] { rawPath, rawQuery };
    }

    /** 拆分 Content-Type 为 {mime, charset}；无显式 charset 时返回 null 以保全 GBK/二进制内容。 */
    public static String[] parseContentType(String contentType) {
        if (contentType == null || contentType.trim().isEmpty()) {
            return new String[] { "application/octet-stream", null };
        }
        String[] parts = contentType.split(";");
        String mime = parts[0].trim().toLowerCase(Locale.ROOT);
        if (mime.isEmpty()) mime = "application/octet-stream";
        String charset = null;
        for (int i = 1; i < parts.length; i++) {
            String arg = parts[i].trim();
            if (arg.regionMatches(true, 0, "charset=", 0, 8)) {
                String val = arg.substring(8).trim();
                if (val.length() >= 2 && ((val.startsWith("\"") && val.endsWith("\""))
                        || (val.startsWith("'") && val.endsWith("'")))) {
                    val = val.substring(1, val.length() - 1).trim();
                }
                if (val.matches("[a-zA-Z0-9._+-]{1,40}")) {
                    charset = val;
                    break;
                }
            }
        }
        return new String[] { mime, charset };
    }

    public static String nonEmptyReason(int code, String raw) {
        if (raw != null && !raw.trim().isEmpty()) return raw.trim();
        return switch (code) {
            case 200 -> "OK";
            case 204 -> "No Content";
            case 206 -> "Partial Content";
            case 304 -> "Not Modified";
            case 400 -> "Bad Request";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 416 -> "Range Not Satisfiable";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            default -> "Status " + code;
        };
    }

    public static Map<String, String> filterResponseHeaders(Map<String, List<String>> rawFields) {
        Map<String, String> out = new LinkedHashMap<>();
        if (rawFields == null) return out;
        for (Map.Entry<String, List<String>> e : rawFields.entrySet()) {
            String k = e.getKey();
            if (k == null || k.isEmpty()) continue;
            String low = k.toLowerCase(Locale.ROOT);
            if ("set-cookie".equals(low) || "set-cookie2".equals(low) || "cookie".equals(low)
                    || "transfer-encoding".equals(low) || "connection".equals(low) || "keep-alive".equals(low)) {
                continue;
            }
            List<String> vals = e.getValue();
            if (vals == null || vals.isEmpty()) continue;
            StringBuilder joined = new StringBuilder();
            for (String v : vals) {
                if (v == null) continue;
                if (joined.length() > 0) joined.append(", ");
                joined.append(v);
            }
            if (joined.length() > 0) out.put(k, joined.toString());
        }
        return out;
    }

    /** 按 ISO-8859-1 字节无损在 <head> 最前插入只读 WebRTC 冻结桩，不破坏 UTF-8/GBK 任意字节。 */
    public static byte[] injectOfflineWebRtcStub(byte[] htmlBytes) {
        if (htmlBytes == null || htmlBytes.length == 0) {
            return WEBRTC_FREEZE_STUB.getBytes(StandardCharsets.ISO_8859_1);
        }
        String src = new String(htmlBytes, StandardCharsets.ISO_8859_1);
        int at = findStubInsertOffset(src);
        return (src.substring(0, at) + WEBRTC_FREEZE_STUB + src.substring(at)).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static int findStubInsertOffset(String src) {
        Matcher m = HEAD_TAG.matcher(src);
        if (m.find()) return m.end();
        m = HTML_TAG.matcher(src);
        if (m.find()) return m.end();
        m = DOCTYPE_TAG.matcher(src);
        if (m.find()) return m.end();
        if (src.length() >= 3 && src.charAt(0) == 0xEF && src.charAt(1) == 0xBB && src.charAt(2) == 0xBF) return 3;
        return 0;
    }

    public static String extractHost(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return "";
        String s = rawUrl.trim();
        int sep = s.indexOf("://");
        if (sep <= 0) return "";
        String scheme = s.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme) && !"ws".equals(scheme) && !"wss".equals(scheme)) {
            return "";
        }
        int start = sep + 3;
        int end = s.length();
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '?' || c == '#' || c == '\\') { end = i; break; }
        }
        String auth = s.substring(start, end);
        int at = auth.lastIndexOf('@');
        if (at >= 0) auth = auth.substring(at + 1);
        if (auth.isEmpty()) return "";
        String host;
        if (auth.startsWith("[")) {
            int close = auth.indexOf(']');
            if (close < 0) return "";
            host = auth.substring(0, close + 1);
        } else {
            int colon = auth.lastIndexOf(':');
            host = colon >= 0 ? auth.substring(0, colon) : auth;
        }
        host = host.trim().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host.length() <= 253 ? host : "";
    }

    /** 从 Blink CSP 控制台告警中提取被拦的外链 host（补齐 POST report-uri 在 WebView 无请求体时的上报）。 */
    public static String extractCspBlockedHost(String consoleMessage) {
        if (consoleMessage == null || consoleMessage.isEmpty()) return "";
        String low = consoleMessage.toLowerCase(Locale.ROOT);
        if (!low.contains("content security policy") && !low.contains("refused to ")) return "";
        Matcher m = CSP_BLOCKED_URL.matcher(consoleMessage);
        return m.find() ? extractHost(m.group(1)) : "";
    }

    private static String offlineFallbackCsp(String cap) {
        return "default-src 'self' data: blob: 'unsafe-inline' 'unsafe-eval'; connect-src 'self'; "
            + "form-action 'self'; base-uri 'self'; frame-src 'self' data: blob:; worker-src 'self' blob:; "
            + "prefetch-src 'none'; report-uri /__cc/csp/" + cap;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[16384];
        try (InputStream s = in) {
            for (int n; (n = s.read(buf)) > 0; ) {
                if (out.size() + n > maxBytes) return null;
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static boolean isDocumentLikeRequest(String rawUrl, Map<String, String> headers) {
        String acc = findHeader(headers, "Accept");
        if (acc != null) {
            String lo = acc.toLowerCase(Locale.ROOT);
            if (lo.contains("text/html") || lo.contains("application/xhtml+xml")) return true;
        }
        int q = rawUrl.indexOf('?'), h = rawUrl.indexOf('#');
        int cut = (q >= 0 && h >= 0) ? Math.min(q, h) : Math.max(q, h);
        String lo = (cut >= 0 ? rawUrl.substring(0, cut) : rawUrl).toLowerCase(Locale.ROOT);
        return lo.endsWith("/") || lo.endsWith(".html") || lo.endsWith(".htm")
            || lo.endsWith(".xhtml") || lo.endsWith(".xht") || lo.endsWith(".svg");
    }
    private static void setContentLength(Map<String, String> headers, int len) {
        headers.keySet().removeIf(k -> "content-length".equalsIgnoreCase(k)); headers.put("Content-Length", Integer.toString(len));
    }
    private static boolean hasHeaderIgnoreCase(Map<String, String> headers, String name) {
        for (String k : headers.keySet()) if (name.equalsIgnoreCase(k)) return true; return false;
    }
    private static String findHeader(Map<String, String> headers, String name) {
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) if (name.equalsIgnoreCase(e.getKey())) return e.getValue();
        return null;
    }
    private static String sanitizeHeaderValue(String value) {
        if (value == null) return null;
        String s = value.trim(); return (s.isEmpty() || s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0) ? null : s;
    }
    private static WebResourceResponse statusResponse(int code, String reason) {
        return new WebResourceResponse("text/plain", "UTF-8", code, nonEmptyReason(code, reason),
            Map.of("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
    }
}
