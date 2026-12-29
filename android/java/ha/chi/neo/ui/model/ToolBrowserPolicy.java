package ha.chi.neo.ui.model;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.util.Locale;
import java.util.Objects;

/** URL gates shared by navigation, resource fetches and redirects. */
public final class ToolBrowserPolicy {
    private ToolBrowserPolicy() {}

    public static URI webUrl(String value) {
        if (value == null || value.isEmpty() || value.length() > 8192 || value.indexOf('\\') >= 0) return null;
        try {
            URI u = URI.create(value);
            if (u.getHost() == null || u.getRawUserInfo() != null || u.getPort() == 0 || u.getPort() > 65535) return null;
            if (!"http".equalsIgnoreCase(u.getScheme()) && !"https".equalsIgnoreCase(u.getScheme())) return null;
            if (!u.getRawAuthority().matches("(?:[A-Za-z0-9.-]+|\\[[a-fA-F0-9:.]+\\])(?::[0-9]{1,5})?")) return null;
            return u;
        } catch (IllegalArgumentException e) { return null; }
    }

    private static final String IPV4_QUAD = "(?:25[0-5]|2[0-4][0-9]|1?[0-9]{1,2})(?:\\.(?:25[0-5]|2[0-4][0-9]|1?[0-9]{1,2})){3}";
    private static final String BARE_HOST = "(?:localhost|" + IPV4_QUAD + "|\\[[a-f0-9:.]+\\]|(?:[a-z0-9-]+\\.)+(?:[a-z]{2,63}|xn--[a-z0-9-]{2,59}))";
    private static final String LOCAL_HOST = "(?:localhost|" + IPV4_QUAD + "|\\[[a-f0-9:.]+\\])";
    private static final String BLOCKED_SCHEME_PREFIX = "(?i)^(?:file|content|javascript|data|blob|vbscript|intent|about|view-source|chrome|mailto|tel|sms|market|android-app):.*";

    public static URI address(String input) {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty()) return null;
        if (s.matches("(?i)^https?://.*")) return webUrl(s);
        if (!s.matches("(?i)^" + BARE_HOST + "(?::[0-9]{1,5})?(?:[/?#].*)?$")) return null;
        boolean local = s.matches("(?i)^" + LOCAL_HOST + "(?:[:/?#].*|$)");
        return webUrl((local ? "http://" : "https://") + s);
    }

    /** 交互地址栏解析：网址/本机端口直达，普通词条（含 site:foo / error: bar）转 Bing 搜索；危险协议返回 null。 */
    public static URI resolveAddressOrSearch(String input) {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty() || s.length() > 8192) return null;
        URI direct = address(s);
        if (direct != null) return direct;
        if (s.matches("(?i)^https?://.*")) return webUrl(encodeNonAuthority(s));
        if (s.matches(BLOCKED_SCHEME_PREFIX) || s.matches("(?i)^[a-z][a-z0-9+.-]*://.*")) return null;
        String encoded;
        try { encoded = URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
        return webUrl("https://www.bing.com/search?q=" + encoded);
    }

    private static String encodeNonAuthority(String url) {
        int start = url.regionMatches(true, 0, "https://", 0, 8) ? 8 : 7;
        int split = url.length();
        for (int i = start; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') { split = i; break; }
            if (c == '\\') return url;
        }
        StringBuilder out = new StringBuilder(url.length() + 16);
        out.append(url, 0, split);
        for (int i = split; i < url.length(); i++) {
            char c = url.charAt(i);
            switch (c) {
                case ' ' -> out.append("%20");
                case '[' -> out.append("%5B");
                case ']' -> out.append("%5D");
                case '{' -> out.append("%7B");
                case '}' -> out.append("%7D");
                case '|' -> out.append("%7C");
                case '^' -> out.append("%5E");
                case '"' -> out.append("%22");
                case '<' -> out.append("%3C");
                case '>' -> out.append("%3E");
                case '`' -> out.append("%60");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    public static int port(URI u) {
        return u.getPort() != -1 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private static boolean isReservedGatewayPort(int port, int gatewayPort) {
        return port == 9893 || port == 9894 || port == 9895 || port == gatewayPort;
    }

    public static boolean allowed(URI u, int gatewayPort) {
        if (u == null || isReservedGatewayPort(port(u), gatewayPort)) return false;
        return !isForbiddenHostName(u.getHost());
    }

    public static boolean isForbiddenHostName(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h.equals("127.0.0.2") || h.equals("katex.local")
            || h.equals("hachineo.invalid") || h.endsWith(".hachineo.invalid");
    }

    /** 纯 JVM 检查原始 URL（容忍路径/查询中的非 ASCII 字符）：拦死危险协议、控制字符/缺斜杠混淆、内部虚拟域与网关端口。 */
    public static boolean isBlockedInternalUrl(String rawUrl, int gatewayPort) {
        if (rawUrl == null) return true;
        String s = rawUrl.trim();
        if (s.isEmpty() || s.startsWith("//") || s.startsWith(":")) return true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        String low = s.toLowerCase(Locale.ROOT);
        if (low.startsWith("file:") || low.startsWith("content:") || low.startsWith("javascript:")
                || low.startsWith("vbscript:") || low.startsWith("view-source:") || low.startsWith("filesystem:")) {
            return true;
        }
        int schemeEnd;
        int defaultPort;
        if (low.startsWith("https://")) { schemeEnd = 8; defaultPort = 443; }
        else if (low.startsWith("http://")) { schemeEnd = 7; defaultPort = 80; }
        else if (low.startsWith("wss://")) { schemeEnd = 6; defaultPort = 443; }
        else if (low.startsWith("ws://")) { schemeEnd = 5; defaultPort = 80; }
        else if (low.startsWith("http:") || low.startsWith("https:") || low.startsWith("ws:") || low.startsWith("wss:")) {
            return true;
        } else {
            return false;
        }
        int authEnd = s.length();
        for (int i = schemeEnd; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') return true;
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
        }
        String authority = s.substring(schemeEnd, authEnd);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.isEmpty() || authority.indexOf(' ') >= 0) return true;
        String host;
        int port = defaultPort;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) return true;
            host = authority.substring(0, close + 1);
            if (close + 1 < authority.length()) {
                if (authority.charAt(close + 1) != ':') return true;
                String ps = authority.substring(close + 2);
                if (!ps.isEmpty()) {
                    port = parsePort(ps);
                    if (port <= 0) return true;
                }
            }
        } else {
            int colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                host = authority.substring(0, colon);
                String ps = authority.substring(colon + 1);
                if (!ps.isEmpty()) {
                    port = parsePort(ps);
                    if (port <= 0) return true;
                }
            } else {
                host = authority;
            }
        }
        return isReservedGatewayPort(port, gatewayPort) || isForbiddenHostName(host);
    }

    private static int parsePort(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        int i = 0;
        while (i + 1 < raw.length() && raw.charAt(i) == '0') i++;
        String trimmed = raw.substring(i);
        if (trimmed.length() > 5) return -1;
        int p = Integer.parseInt(trimmed);
        return p >= 1 && p <= 65535 ? p : -1;
    }

    public static String extractPreviewCap(URI previewUrl) {
        if (previewUrl == null) return "";
        String path = previewUrl.getRawPath();
        if (path == null || path.length() < 26 || path.charAt(0) != '/' || path.charAt(25) != '/') return "";
        String cap = path.substring(1, 25);
        return cap.matches("[0-9a-f]{24}") ? cap : "";
    }

    public static String safeDisplayOrigin(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "";
        URI u = webUrl(rawUrl.trim());
        if (u != null) return u.getHost() + resourcePath(u);
        String s = rawUrl.trim();
        int cut = s.length();
        for (char c : new char[] { '?', '#' }) {
            int idx = s.indexOf(c);
            if (idx >= 0 && idx < cut) cut = idx;
        }
        return s.substring(0, cut);
    }

    public static boolean sameOrigin(URI a, URI b) {
        return a != null && b != null && a.getScheme().equalsIgnoreCase(b.getScheme())
            && a.getHost().equalsIgnoreCase(b.getHost()) && port(a) == port(b);
    }

    public static String resourcePath(URI u) {
        var path = u.getRawPath();
        return path.isEmpty() ? "/" : path;
    }

    /** Legacy preview capability. Only the bound loopback listener and the current capability are used. */
    public static URI previewGrant(String url, int gatewayPort) {
        URI u = webUrl(url);
        if (!allowed(u, gatewayPort) || !"http".equals(u.getScheme()) || !"localhost".equals(u.getHost())
                || u.getPort() < 1024 || u.getRawQuery() != null || u.getRawFragment() != null
                || !u.getRawPath().matches("/[0-9a-f]{24}/[^/]+") || !previewPath(u.getPath().substring(26))) return null;
        return u;
    }

    /** 外部浏览器临时预览能力 URL：严格限定回环随机端口、无查询/锚点与 24 位能力前缀，绝不携带网关主凭据。 */
    public static URI externalPreviewGrant(String url, int gatewayPort) {
        URI u = webUrl(url);
        if (!allowed(u, gatewayPort) || !"http".equalsIgnoreCase(u.getScheme())) return null;
        String host = u.getHost();
        if (!"127.0.0.1".equals(host) && !"localhost".equalsIgnoreCase(host)) return null;
        if (u.getPort() < 1024 || u.getRawQuery() != null || u.getRawFragment() != null
                || !u.getRawPath().matches("/[0-9a-f]{24}/[^/]+") || !previewPath(u.getPath().substring(26))) return null;
        return u;
    }

    /** 将当前虚拟 Origin 预览路径（含同目录子页/查询/锚点）安全映射到外部回环能力 URL，任何异常回退至根页。 */
    public static String buildExternalPreviewTarget(URI granted, URI virtualOrigin, String currentVirtualUrl) {
        if (granted == null) return null;
        String fallback = granted.toASCIIString();
        String cap = extractPreviewCap(granted);
        if (cap.isEmpty() || virtualOrigin == null || currentVirtualUrl == null || currentVirtualUrl.trim().isEmpty()) {
            return fallback;
        }
        URI cur = webUrl(currentVirtualUrl.trim());
        if (cur == null || !sameOrigin(cur, virtualOrigin)) return fallback;
        String rawPath = resourcePath(cur);
        String lowPath = rawPath.toLowerCase(Locale.ROOT);
        String decodedPath = cur.getPath();
        if ("/".equals(rawPath) || decodedPath == null || decodedPath.isEmpty() || !previewPath(decodedPath)
                || lowPath.contains("%2f") || lowPath.contains("%5c") || lowPath.contains("%00")) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder("http://").append(granted.getHost()).append(':').append(granted.getPort())
            .append('/').append(cap).append(rawPath);
        if (cur.getRawQuery() != null) sb.append('?').append(cur.getRawQuery());
        if (cur.getRawFragment() != null) sb.append('#').append(cur.getRawFragment());
        URI built = webUrl(sb.toString());
        return built != null ? built.toASCIIString() : fallback;
    }

    /** 仅放行可直接交给外部系统浏览器的 http/https 地址；拒绝危险协议、userinfo、127.0.0.2、网关端口与内部虚拟域。 */
    public static String externalWebLaunchUrl(String rawUrl, int gatewayPort) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return null;
        String s = rawUrl.trim();
        if (isBlockedInternalUrl(s, gatewayPort)) return null;
        URI u = webUrl(s);
        if (u == null && s.matches("(?i)^https?://.*")) u = webUrl(encodeNonAuthority(s));
        return (u != null && allowed(u, gatewayPort)) ? u.toASCIIString() : null;
    }

    /** 判定普通网页模式「用系统浏览器打开」按钮是否可用：实时结合地址栏与当前页，排除非 Web 与内部禁开地址。 */
    public static boolean canOpenWebExternally(String addressInput, String currentUrl, int gatewayPort) {
        String typed = addressInput == null ? "" : addressInput.trim(), cur = currentUrl == null ? "" : currentUrl.trim();
        if (!typed.isEmpty() && !typed.equals(cur)) {
            URI direct = address(typed), resolved = direct != null ? direct : resolveAddressOrSearch(typed);
            return resolved != null && externalWebLaunchUrl(resolved.toASCIIString(), gatewayPort) != null;
        }
        return externalWebLaunchUrl(cur, gatewayPort) != null;
    }

    public static boolean previewPath(String path) {
        if (path.indexOf('\\') >= 0 || path.codePoints().anyMatch(Character::isISOControl)) return false;
        for (String segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..") || segment.equalsIgnoreCase("__cc")
                    || segment.matches("[0-9a-fA-F]{24}")) return false;
        }
        return true;
    }

    public static String selection(String location, String selector, String text, String snippet) {
        String select = plain(selector, 360).trim();
        if (select.isEmpty()) return "";
        String html = plain(snippet, 800);
        return plain(location, 640) + "\n" + select + (text.trim().isEmpty() ? "" : "\n" + plain(text, 160))
            + (html.trim().isEmpty() ? "" : "\n" + html);
    }

    private static String plain(String value, int max) {
        String s = value.length() > max ? value.substring(0, max) : value;
        return s.replaceAll("[\\p{Cc}&&[^\\n\\t]]|[\\u202a-\\u202e\\u2066-\\u2069]", "");
    }
}
