package ha.chi.neo;

import java.util.Locale;

/**
 * 无状态 URL 与地址族安全判定规则（R-92，自 MainActivity 迁出）：
 * - 零 Android 依赖、零全局状态：当前宿主监听主机/端口由调用方显式传入；
 * - 覆盖 inet_aton 风格 IPv4、全写/缩写/IPv4-mapped IPv6、纯 Java URL 解析、
 *   本机网关拦截、127.0.0.2/127.0.0.1 界面地址识别与内置浏览器禁用 scheme 守卫。
 */
final class HostUrlPolicy {
    private static final long IPV4_UI_DOT2 = 0x7f000002L;
    private static final long IPV4_UI_DOT1 = 0x7f000001L;

    record SecurityUrl(String scheme, String host, int port, boolean malformed) {}

    private HostUrlPolicy() {}

    /** 浏览器认作回环 / 0.0.0.0 的 IPv4 写法：127.0.0.1、127.1、2130706433、0x7f000001、0177.0.0.1……（按 inet_aton 的规矩解析） */
    static boolean loopbackV4(String h) {
        long ip = ipv4(h);
        return ip >= 0 && ((ip >>> 24) == 127 || ip == 0);
    }

    /** 匹配指定 IPv4（支持 inet_aton 多种写法）或任意全写/缩写/带区号 IPv4-mapped/compatible IPv6（不触发 DNS） */
    private static boolean isMappedOrIpv4(String h, long targetIp) {
        if (h == null) return false;
        String s = h.trim().toLowerCase(Locale.ROOT);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return false;
        boolean bracketed = s.startsWith("[") || s.endsWith("]");
        String inner = s;
        if (bracketed) {
            if (!(s.startsWith("[") && s.endsWith("]"))) return false;
            inner = s.substring(1, s.length() - 1);
            if (inner.isEmpty()) return false;
        }
        int pct = inner.indexOf('%');
        if (pct >= 0) inner = inner.substring(0, pct);
        if (inner.endsWith(".")) inner = inner.substring(0, inner.length() - 1);
        if (inner.isEmpty()) return false;
        int[] v6 = parseIpv6(inner);
        if (v6 != null) {
            int hi = (int) ((targetIp >>> 16) & 0xffffL);
            int lo = (int) (targetIp & 0xffffL);
            return v6[0] == 0 && v6[1] == 0 && v6[2] == 0 && v6[3] == 0 && v6[4] == 0
                && (v6[5] == 0xffff || v6[5] == 0)
                && v6[6] == hi && v6[7] == lo;
        }
        int lastColon = inner.lastIndexOf(':');
        if (lastColon >= 0) {
            long tailIp = ipv4(inner.substring(lastColon + 1));
            if (tailIp == targetIp) {
                int[] pv6 = parseIpv6(inner.substring(0, lastColon + 1) + "0.0.0.0");
                if (pv6 != null && pv6[0] == 0 && pv6[1] == 0 && pv6[2] == 0 && pv6[3] == 0 && pv6[4] == 0
                    && (pv6[5] == 0xffff || pv6[5] == 0)) {
                    return true;
                }
            }
        }
        return !bracketed && ipv4(inner) == targetIp;
    }

    /** 是不是界面专用地址（uiHost：默认 127.0.0.2，个别设备回退 127.0.0.1）：各种写法一并认 */
    static boolean isUiHost(String h, String uiHost) {
        boolean one = "127.0.0.1".equals(uiHost);
        return isMappedOrIpv4(h, one ? IPV4_UI_DOT1 : IPV4_UI_DOT2);
    }

    /** 老界面专用地址 127.0.0.2（各种写法，含 IPv4-mapped IPv6 全写/缩写），不跟 Env.HOST 回退走 */
    static boolean isUiHostDot2(String h) {
        return isMappedOrIpv4(h, IPV4_UI_DOT2);
    }

    /** URL 是否指向当前界面专用主机（畸形 URL 返回 false，由上层拦截策略另行处理） */
    static boolean isUiHostUrl(String url, String uiHost) {
        if (url == null || url.trim().isEmpty()) return false;
        SecurityUrl u = parseSecurityUrl(url);
        return !u.malformed() && u.host() != null && isUiHost(u.host(), uiHost);
    }

    private static String stripLeadingZeros(String digits) {
        int i = 0;
        while (i + 1 < digits.length() && digits.charAt(i) == '0') i++;
        return digits.substring(i);
    }

    /** 按 inet_aton 的规矩解析 IPv4 写法，不是 IPv4 返回 -1 */
    static long ipv4(String h) {
        if (h == null) return -1;
        String lower = h.toLowerCase(Locale.ROOT);
        if (!lower.matches("[0-9a-fx.]+")) return -1;
        String[] p = lower.split("\\.", -1);
        if (p.length < 1 || p.length > 4) return -1;
        long[] v = new long[p.length];
        try {
            for (int i = 0; i < p.length; i++) {
                String x = p[i];
                if (x.isEmpty()) return -1;
                if (x.startsWith("0x")) {
                    if (x.length() == 2) v[i] = 0;
                    else {
                        String d = stripLeadingZeros(x.substring(2));
                        if (d.length() > 9) return -1;
                        v[i] = Long.parseLong(d, 16);
                    }
                } else if (x.length() > 1 && x.startsWith("0")) {
                    String d = stripLeadingZeros(x.substring(1));
                    if (d.length() > 12) return -1;
                    v[i] = Long.parseLong(d, 8);
                } else {
                    String d = stripLeadingZeros(x);
                    if (d.length() > 11) return -1;
                    v[i] = Long.parseLong(d);
                }
            }
        } catch (NumberFormatException e) {
            return -1;
        }
        long ip = 0;
        for (int i = 0; i < p.length - 1; i++) {
            if (v[i] > 255) return -1;
            ip |= v[i] << (24 - 8 * i);
        }
        long last = v[p.length - 1];
        if (last >= (1L << (8 * (5 - p.length)))) return -1;
        return ip | last;
    }

    /** 解析 IPv6 字面量（可带方括号）为 8 组 16-bit 整数，不触发 DNS；非法格式返回 null */
    static int[] parseIpv6(String host) {
        if (host == null || host.isEmpty()) return null;
        String s = host.trim();
        if (s.startsWith("[") || s.endsWith("]")) {
            if (!(s.startsWith("[") && s.endsWith("]"))) return null;
            s = s.substring(1, s.length() - 1);
        }
        if (s.isEmpty() || s.indexOf('%') >= 0) return null;
        int dc = s.indexOf("::");
        if (dc >= 0 && s.indexOf("::", dc + 2) >= 0) return null;
        if (dc < 0 && (s.startsWith(":") || s.endsWith(":"))) return null;
        String leftStr = dc >= 0 ? s.substring(0, dc) : s;
        String rightStr = dc >= 0 ? s.substring(dc + 2) : "";
        if ((dc >= 0 && leftStr.startsWith(":")) || (dc >= 0 && rightStr.endsWith(":"))) return null;
        String[] left = leftStr.isEmpty() ? new String[0] : leftStr.split(":", -1);
        String[] right = rightStr.isEmpty() ? new String[0] : rightStr.split(":", -1);
        int[] out = new int[8];
        int lCount = 0;
        for (int i = 0; i < left.length; i++) {
            String seg = left[i];
            if (seg.indexOf('.') >= 0) {
                if (dc >= 0 || i != left.length - 1 || lCount + 2 != 8) return null;
                int[] v4 = parseStrictIpv4(seg);
                if (v4 == null) return null;
                out[lCount++] = (v4[0] << 8) | v4[1];
                out[lCount++] = (v4[2] << 8) | v4[3];
            } else {
                int val = parseHex16(seg);
                if (val < 0 || lCount >= 8) return null;
                out[lCount++] = val;
            }
        }
        int[] rVals = new int[8];
        int rCount = 0;
        for (int i = 0; i < right.length; i++) {
            String seg = right[i];
            if (seg.indexOf('.') >= 0) {
                if (i != right.length - 1 || rCount + 2 > 8) return null;
                int[] v4 = parseStrictIpv4(seg);
                if (v4 == null) return null;
                rVals[rCount++] = (v4[0] << 8) | v4[1];
                rVals[rCount++] = (v4[2] << 8) | v4[3];
            } else {
                int val = parseHex16(seg);
                if (val < 0 || rCount >= 8) return null;
                rVals[rCount++] = val;
            }
        }
        if (dc < 0) return lCount == 8 ? out : null;
        if (lCount + rCount >= 8) return null;
        for (int i = 0; i < rCount; i++) out[8 - rCount + i] = rVals[i];
        return out;
    }

    private static int parseHex16(String seg) {
        if (seg == null || seg.isEmpty() || seg.length() > 4) return -1;
        int v = 0;
        for (int i = 0; i < seg.length(); i++) {
            int d = Character.digit(seg.charAt(i), 16);
            if (d < 0) return -1;
            v = (v << 4) | d;
        }
        return v;
    }

    private static int[] parseStrictIpv4(String s) {
        String[] p = s.split("\\.", -1);
        if (p.length != 4) return null;
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            if (p[i].isEmpty() || p[i].length() > 3) return null;
            if (p[i].length() > 1 && p[i].charAt(0) == '0') return null;
            for (int j = 0; j < p[i].length(); j++) {
                if (p[i].charAt(j) < '0' || p[i].charAt(j) > '9') return null;
            }
            int v = Integer.parseInt(p[i]);
            if (v < 0 || v > 255) return null;
            out[i] = v;
        }
        return out;
    }

    /** 纯 Java 回环主机判断（不触发 DNS）：支持 127.0.0.1、localhost/localhost.（忽略大小写）、全写/缩写 ::1、::ffff:127.0.0.1 */
    static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return false;
        if ("localhost".equals(h) || "localhost.".equals(h) || "127.0.0.1".equals(h)) return true;
        int[] v6 = parseIpv6(h);
        if (v6 == null) return false;
        if (v6[0] == 0 && v6[1] == 0 && v6[2] == 0 && v6[3] == 0
            && v6[4] == 0 && v6[5] == 0 && v6[6] == 0 && v6[7] == 1) {
            return true;
        }
        return v6[0] == 0 && v6[1] == 0 && v6[2] == 0 && v6[3] == 0
            && v6[4] == 0 && v6[5] == 0xffff && v6[6] == 0x7f00 && v6[7] == 0x0001;
    }

    /** 纯 Java 安全 URL 解析（零 android.net.Uri 依赖，消除 WHATWG 控制字符/缺斜杠/反斜杠/前导零端口解析差异）。 */
    static SecurityUrl parseSecurityUrl(String rawUrl) {
        if (rawUrl == null) return new SecurityUrl("", null, -1, true);
        String s = rawUrl.trim();
        if (s.isEmpty()) return new SecurityUrl("", null, -1, true);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return new SecurityUrl("", null, -1, true);
        }
        if (s.startsWith("//")) return new SecurityUrl("", null, -1, true);
        int colon = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':') { colon = i; break; }
            if (c == '/' || c == '?' || c == '#') break;
        }
        if (colon == 0) return new SecurityUrl("", null, -1, true);
        if (colon < 0) return new SecurityUrl("", null, -1, false);
        String scheme = s.substring(0, colon).toLowerCase(Locale.ROOT);
        char s0 = scheme.charAt(0);
        if (s0 < 'a' || s0 > 'z') return new SecurityUrl("", null, -1, true);
        for (int i = 1; i < scheme.length(); i++) {
            char c = scheme.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.')) {
                return new SecurityUrl("", null, -1, true);
            }
        }
        boolean special = "http".equals(scheme) || "https".equals(scheme)
            || "ws".equals(scheme) || "wss".equals(scheme) || "ftp".equals(scheme);
        if (!s.regionMatches(colon, "://", 0, 3)) {
            return new SecurityUrl(scheme, null, -1, special);
        }
        int authStart = colon + 3;
        int authEnd = s.length();
        for (int i = authStart; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') return new SecurityUrl(scheme, null, -1, true);
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
        }
        String auth = s.substring(authStart, authEnd);
        int at = auth.lastIndexOf('@');
        if (at >= 0) auth = auth.substring(at + 1);
        if (auth.isEmpty() || auth.indexOf(' ') >= 0) return new SecurityUrl(scheme, null, -1, true);
        String host;
        int port = -1;
        if (auth.startsWith("[")) {
            int close = auth.indexOf(']');
            if (close < 0) return new SecurityUrl(scheme, null, -1, true);
            host = auth.substring(0, close + 1);
            if (close + 1 < auth.length()) {
                if (auth.charAt(close + 1) != ':') return new SecurityUrl(scheme, null, -1, true);
                String ps = auth.substring(close + 2);
                if (!ps.isEmpty()) {
                    port = parseSecurityPort(ps);
                    if (port <= 0) return new SecurityUrl(scheme, null, -1, true);
                }
            }
        } else {
            if (auth.indexOf('[') >= 0 || auth.indexOf(']') >= 0) return new SecurityUrl(scheme, null, -1, true);
            int pColon = auth.lastIndexOf(':');
            if (pColon >= 0) {
                host = auth.substring(0, pColon);
                if (host.isEmpty() || host.indexOf(':') >= 0) return new SecurityUrl(scheme, null, -1, true);
                String ps = auth.substring(pColon + 1);
                if (!ps.isEmpty()) {
                    port = parseSecurityPort(ps);
                    if (port <= 0) return new SecurityUrl(scheme, null, -1, true);
                }
            } else {
                host = auth;
            }
        }
        return new SecurityUrl(scheme, host, port, false);
    }

    private static int parseSecurityPort(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        String d = stripLeadingZeros(raw);
        if (d.length() > 5) return -1;
        int p = Integer.parseInt(d);
        return p >= 1 && p <= 65535 ? p : -1;
    }

    private static boolean isLocalIpv6OrMapped(String h) {
        if (h == null || h.isEmpty()) return false;
        String s = h;
        if (s.startsWith("[") || s.endsWith("]")) {
            if (!(s.startsWith("[") && s.endsWith("]"))) return false;
            s = s.substring(1, s.length() - 1);
        }
        int pct = s.indexOf('%');
        if (pct >= 0) s = s.substring(0, pct);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        int[] v6 = parseIpv6(s);
        if (v6 != null) {
            boolean z5 = v6[0] == 0 && v6[1] == 0 && v6[2] == 0 && v6[3] == 0 && v6[4] == 0;
            if (z5 && v6[5] == 0 && v6[6] == 0 && (v6[7] == 0 || v6[7] == 1)) return true;
            return z5 && (v6[5] == 0xffff || v6[5] == 0)
                && ((v6[6] >>> 8) == 127 || (v6[6] == 0 && v6[7] == 0));
        }
        int lastColon = s.lastIndexOf(':');
        if (lastColon >= 0 && loopbackV4(s.substring(lastColon + 1))) {
            int[] pv6 = parseIpv6(s.substring(0, lastColon + 1) + "0.0.0.0");
            return pv6 != null && pv6[0] == 0 && pv6[1] == 0 && pv6[2] == 0 && pv6[3] == 0 && pv6[4] == 0
                && (pv6[5] == 0xffff || pv6[5] == 0);
        }
        return false;
    }

    /** 是否命中本机网关端口（含当前端口及 9893/9894/9895 保留端口）；畸形 URL 视为命中以 fail-closed */
    static boolean isGatewayUrl(String url, int currentPort) {
        if (url == null || url.trim().isEmpty()) return false;
        SecurityUrl u = parseSecurityUrl(url);
        if (u.malformed()) return true;
        if (u.host() == null || u.host().isEmpty()) return false;
        String h = u.host().toLowerCase(Locale.ROOT);
        String hNoDot = h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
        boolean local = isLoopbackHost(h) || hNoDot.endsWith(".localhost")
            || isLocalIpv6OrMapped(h) || loopbackV4(hNoDot);
        int port = u.port();
        return local && (port == currentPort || port == 9893 || port == 9894 || port == 9895);
    }

    /** 内置浏览器硬拦截：拒绝危险 scheme、畸形 URL、127.0.0.2（含变形/尾点）及本机网关地址 */
    static boolean isForbiddenBrowserUrl(String url, int currentPort) {
        if (url == null || url.trim().isEmpty()) return true;
        SecurityUrl u = parseSecurityUrl(url);
        if (u.malformed()) return true;
        String sc = u.scheme();
        if ("file".equals(sc) || "content".equals(sc) || "javascript".equals(sc)
                || "vbscript".equals(sc) || "view-source".equals(sc) || "filesystem".equals(sc)) {
            return true;
        }
        if (u.host() != null && isUiHostDot2(u.host())) return true;
        return isGatewayUrl(url, currentPort);
    }
}
