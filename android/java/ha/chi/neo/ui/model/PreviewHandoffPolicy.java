package ha.chi.neo.ui.model;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地 HTML 预览离线注入定位、外开交接路径解析与可见代次门禁（纯 JVM 可测，≤ 300 行）。
 */
public final class PreviewHandoffPolicy {
    private static final Pattern UNSUPPORTED_CHARSET = Pattern.compile(
        "^(?:utf-?16(?:le|be)?|utf-?32(?:le|be)?|ucs-?[24]|iso-?2022(?:-[a-z0-9-]+)?|ebcdic(?:-[a-z0-9-]+)?|ibm0?37|cp0?37)$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTENT_TYPE_CHARSET = Pattern.compile(
        "charset\\s*=\\s*[\"']?([a-z0-9._+-]+)", Pattern.CASE_INSENSITIVE);

    private PreviewHandoffPolicy() {}

    /** HTML5 属性引号感知定位结果；ok=false 表示非 ASCII 兼容编码或未闭合注释/标签，应拒绝离线注入。 */
    public record HeadInsertResult(boolean ok, int offset, String reason) {}

    /** HTML5 属性引号感知扫描首个可执行插入字节偏移（与 gateway/gw/preview.mjs 严格对齐，保护原编码字节）。 */
    public static HeadInsertResult findHtmlHeadInsertOffset(byte[] htmlBytes) {
        if (htmlBytes == null || htmlBytes.length == 0) return new HeadInsertResult(true, 0, "");
        int n = htmlBytes.length;
        if (n >= 4 && (((htmlBytes[0] & 0xFF) == 0x00 && (htmlBytes[1] & 0xFF) == 0x00 && (htmlBytes[2] & 0xFF) == 0xFE && (htmlBytes[3] & 0xFF) == 0xFF)
                || ((htmlBytes[0] & 0xFF) == 0xFF && (htmlBytes[1] & 0xFF) == 0xFE && (htmlBytes[2] & 0xFF) == 0x00 && (htmlBytes[3] & 0xFF) == 0x00))) {
            return new HeadInsertResult(false, -1, "unsupported_encoding");
        }
        if (n >= 2 && (((htmlBytes[0] & 0xFF) == 0xFF && (htmlBytes[1] & 0xFF) == 0xFE)
                || ((htmlBytes[0] & 0xFF) == 0xFE && (htmlBytes[1] & 0xFF) == 0xFF))) {
            return new HeadInsertResult(false, -1, "unsupported_encoding");
        }
        int bomEnd = (n >= 3 && (htmlBytes[0] & 0xFF) == 0xEF && (htmlBytes[1] & 0xFF) == 0xBB && (htmlBytes[2] & 0xFF) == 0xBF) ? 3 : 0;
        int probe = Math.min(n, 4096);
        for (int i = bomEnd; i < probe; i++) {
            int b = htmlBytes[i] & 0xFF;
            if (b == 0x00) return new HeadInsertResult(false, -1, "unsupported_encoding");
            if (b == 0x1B && i + 1 < probe) {
                int b2 = htmlBytes[i + 1] & 0xFF;
                if (b2 == 0x24 || b2 == 0x28) return new HeadInsertResult(false, -1, "unsupported_encoding");
            }
        }
        String src = new String(htmlBytes, StandardCharsets.ISO_8859_1);
        int pos = bomEnd, doctypeEnd = -1, htmlEnd = -1, insertAt = -1;
        while (pos < n) {
            while (pos < n && isHtmlWs(src.charAt(pos))) pos++;
            if (pos >= n) break;
            if (src.charAt(pos) != '<') { insertAt = fallbackOffset(htmlEnd, doctypeEnd, bomEnd); break; }
            if (src.startsWith("<!--", pos)) {
                int end = src.indexOf("-->", pos + 4);
                if (end < 0) return new HeadInsertResult(false, -1, "unclosed_comment");
                pos = end + 3; continue;
            }
            if (pos + 9 <= n && src.regionMatches(true, pos, "<!doctype", 0, 9)
                    && (pos + 9 == n || isHtmlWs(src.charAt(pos + 9)) || src.charAt(pos + 9) == '>')) {
                int end = scanQuotedDeclEnd(src, pos + 9);
                if (end < 0) return new HeadInsertResult(false, -1, "unclosed_doctype");
                if (doctypeEnd < 0) doctypeEnd = end;
                pos = end; continue;
            }
            if (pos + 9 <= n && src.regionMatches(true, pos, "<![cdata[", 0, 9)) {
                int end = src.indexOf("]]>", pos + 9);
                if (end < 0) return new HeadInsertResult(false, -1, "unclosed_cdata");
                pos = end + 3; continue;
            }
            if (pos + 1 < n && (src.charAt(pos + 1) == '!' || src.charAt(pos + 1) == '?')) {
                int end = scanQuotedDeclEnd(src, pos + 2);
                if (end < 0) return new HeadInsertResult(false, -1, "unclosed_decl");
                pos = end; continue;
            }
            if (pos + 1 >= n || src.charAt(pos + 1) == '/' || !isAsciiLetter(src.charAt(pos + 1))) {
                insertAt = fallbackOffset(htmlEnd, doctypeEnd, bomEnd); break;
            }
            TagScan tag = scanStartTag(src, pos);
            if (!tag.ok) return new HeadInsertResult(false, -1, tag.reason);
            if ("html".equals(tag.nameLower)) {
                if (htmlEnd < 0) htmlEnd = tag.tagEnd;
                pos = tag.tagEnd; continue;
            }
            if ("head".equals(tag.nameLower)) { insertAt = tag.tagEnd; break; }
            if ("meta".equals(tag.nameLower) && hasUnsupportedMetaCharset(tag.attrs)) {
                return new HeadInsertResult(false, -1, "unsupported_encoding");
            }
            insertAt = fallbackOffset(htmlEnd, doctypeEnd, pos);
            break;
        }
        if (insertAt < 0) insertAt = fallbackOffset(htmlEnd, doctypeEnd, bomEnd);
        int metaLimit = Math.min(n, 4096);
        for (int p = bomEnd; p < metaLimit; ) {
            int lt = src.indexOf('<', p);
            if (lt < 0 || lt >= metaLimit) break;
            if (src.startsWith("<!--", lt)) {
                int ce = src.indexOf("-->", lt + 4);
                if (ce < 0) break;
                p = ce + 3; continue;
            }
            if (lt + 5 < n && src.regionMatches(true, lt, "<meta", 0, 5)
                    && (isHtmlWs(src.charAt(lt + 5)) || src.charAt(lt + 5) == '>' || src.charAt(lt + 5) == '/')) {
                TagScan mt = scanStartTag(src, lt);
                if (!mt.ok) break;
                if (hasUnsupportedMetaCharset(mt.attrs)) return new HeadInsertResult(false, -1, "unsupported_encoding");
                p = mt.tagEnd; continue;
            }
            if ((lt + 7 < n && src.regionMatches(true, lt, "<script", 0, 7)
                    && (isHtmlWs(src.charAt(lt + 7)) || src.charAt(lt + 7) == '>' || src.charAt(lt + 7) == '/'))
                    || (lt + 6 < n && src.regionMatches(true, lt, "<style", 0, 6)
                    && (isHtmlWs(src.charAt(lt + 6)) || src.charAt(lt + 6) == '>' || src.charAt(lt + 6) == '/'))) {
                TagScan st = scanStartTag(src, lt);
                if (!st.ok) break;
                String closeTag = "</" + st.nameLower;
                int closeIdx = indexOfIgnoreCase(src, closeTag, st.tagEnd);
                if (closeIdx < 0) break;
                int closeEnd = src.indexOf('>', closeIdx + closeTag.length());
                p = closeEnd >= 0 ? closeEnd + 1 : metaLimit;
                continue;
            }
            p = lt + 1;
        }
        return new HeadInsertResult(true, insertAt, "");
    }

    /** 提取当前虚拟预览页相对路径（供网关在原授权范围内精确解析上级/子目录页面，M02）。 */
    public static String extractVirtualPreviewPath(URI virtualOrigin, String currentVirtualUrl) {
        if (virtualOrigin == null || currentVirtualUrl == null || currentVirtualUrl.trim().isEmpty()) return null;
        URI cur = ToolBrowserPolicy.webUrl(currentVirtualUrl.trim());
        if (cur == null || !ToolBrowserPolicy.sameOrigin(cur, virtualOrigin)) return null;
        String rawPath = ToolBrowserPolicy.resourcePath(cur);
        String lowPath = rawPath.toLowerCase(Locale.ROOT);
        String decoded = cur.getPath();
        if ("/".equals(rawPath) || decoded == null || decoded.isEmpty() || !ToolBrowserPolicy.previewPath(decoded)
                || lowPath.contains("%2f") || lowPath.contains("%5c") || lowPath.contains("%00")) {
            return null;
        }
        return rawPath;
    }

    /** 当网关已精确绑定当前页（resolvedCurrentPath=true）时，仅保留原页面的 query 与 fragment，不改写路径。 */
    public static String attachQueryAndFragment(URI granted, URI virtualOrigin, String currentVirtualUrl) {
        if (granted == null) return null;
        String base = granted.toASCIIString();
        if (virtualOrigin == null || currentVirtualUrl == null || currentVirtualUrl.trim().isEmpty()) return base;
        URI cur = ToolBrowserPolicy.webUrl(currentVirtualUrl.trim());
        if (cur == null || !ToolBrowserPolicy.sameOrigin(cur, virtualOrigin)) return base;
        StringBuilder sb = new StringBuilder(base);
        if (cur.getRawQuery() != null) sb.append('?').append(cur.getRawQuery());
        if (cur.getRawFragment() != null) sb.append('#').append(cur.getRawFragment());
        URI built = ToolBrowserPolicy.webUrl(sb.toString());
        return built != null ? built.toASCIIString() : base;
    }

    /** L02：校验外部浏览器启动回调是否仍与签发时的可见代次、文档身份及联网授权一致。 */
    public static boolean canCommitExternalOpen(
        boolean disposed, boolean visible, long reqGen, long curGen,
        URI reqPage, URI curPage, boolean reqNetAllowed, boolean curNetAllowed
    ) {
        if (disposed || !visible || reqGen != curGen) return false;
        if (reqNetAllowed != curNetAllowed) return false;
        return reqPage == null ? curPage == null : reqPage.equals(curPage);
    }

    private static int fallbackOffset(int htmlEnd, int doctypeEnd, int cur) {
        if (htmlEnd >= 0) return htmlEnd;
        return doctypeEnd >= 0 ? doctypeEnd : cur;
    }
    private static boolean isHtmlWs(char c) { return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f'; }
    private static boolean isAsciiLetter(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }
    private static boolean isTagNameChar(char c) { return isAsciiLetter(c) || (c >= '0' && c <= '9') || c == ':' || c == '-'; }

    private static int scanQuotedDeclEnd(String src, int start) {
        char quote = 0;
        for (int i = start; i < src.length(); i++) {
            char c = src.charAt(i);
            if (quote != 0) { if (c == quote) quote = 0; continue; }
            if (c == '"' || c == '\'') { quote = c; continue; }
            if (c == '>') return i + 1;
        }
        return -1;
    }

    private record TagScan(boolean ok, String nameLower, int tagEnd, Map<String, String> attrs, String reason) {}

    private static TagScan scanStartTag(String src, int start) {
        int n = src.length(), i = start + 1;
        while (i < n && isTagNameChar(src.charAt(i))) i++;
        String nameLower = src.substring(start + 1, i).toLowerCase(Locale.ROOT);
        if (nameLower.isEmpty()) return new TagScan(false, "", -1, null, "invalid_tag");
        Map<String, String> attrs = "meta".equals(nameLower) ? new HashMap<>() : null;
        int state = 0, valStart = 0; // 0:before_name 1:after_name 2:before_val 3:dquote 4:squote 5:unquoted
        String attrName = "";
        while (i < n) {
            char c = src.charAt(i);
            if (state == 0) {
                if (c == '>') return new TagScan(true, nameLower, i + 1, attrs, "");
                if (isHtmlWs(c) || c == '/') { i++; continue; }
                int ns = i;
                while (i < n && !isHtmlWs(src.charAt(i)) && src.charAt(i) != '=' && src.charAt(i) != '/' && src.charAt(i) != '>') i++;
                attrName = src.substring(ns, i); state = 1; continue;
            }
            if (state == 1) {
                if (isHtmlWs(c)) { i++; continue; }
                if (c == '=') { i++; state = 2; continue; }
                if (attrs != null && !attrName.isEmpty()) attrs.put(attrName.toLowerCase(Locale.ROOT), "");
                if (c == '>') return new TagScan(true, nameLower, i + 1, attrs, "");
                state = 0; continue;
            }
            if (state == 2) {
                if (isHtmlWs(c)) { i++; continue; }
                if (c == '"') { i++; valStart = i; state = 3; continue; }
                if (c == '\'') { i++; valStart = i; state = 4; continue; }
                if (c == '>') {
                    if (attrs != null && !attrName.isEmpty()) attrs.put(attrName.toLowerCase(Locale.ROOT), "");
                    return new TagScan(true, nameLower, i + 1, attrs, "");
                }
                valStart = i; state = 5; continue;
            }
            if (state == 3) {
                if (c == '"') {
                    if (attrs != null && !attrName.isEmpty()) attrs.put(attrName.toLowerCase(Locale.ROOT), src.substring(valStart, i));
                    i++; state = 0; continue;
                }
                i++; continue;
            }
            if (state == 4) {
                if (c == '\'') {
                    if (attrs != null && !attrName.isEmpty()) attrs.put(attrName.toLowerCase(Locale.ROOT), src.substring(valStart, i));
                    i++; state = 0; continue;
                }
                i++; continue;
            }
            if (c == '>' || isHtmlWs(c)) {
                if (attrs != null && !attrName.isEmpty()) attrs.put(attrName.toLowerCase(Locale.ROOT), src.substring(valStart, i));
                if (c == '>') return new TagScan(true, nameLower, i + 1, attrs, "");
                i++; state = 0; continue;
            }
            i++;
        }
        return new TagScan(false, nameLower, -1, null, "unclosed_tag");
    }

    private static int indexOfIgnoreCase(String src, String needle, int from) {
        int lim = src.length() - needle.length();
        for (int i = Math.max(0, from); i <= lim; i++) {
            if (src.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    private static boolean hasUnsupportedMetaCharset(Map<String, String> attrs) {
        if (attrs == null || attrs.isEmpty()) return false;
        String cs = attrs.get("charset");
        if (cs != null && UNSUPPORTED_CHARSET.matcher(cs.trim().replaceAll("^[\"']|[\"']$", "")).matches()) return true;
        String he = attrs.get("http-equiv");
        if (he != null && "content-type".equalsIgnoreCase(he.trim())) {
            String ct = attrs.get("content");
            if (ct != null) {
                Matcher m = CONTENT_TYPE_CHARSET.matcher(ct);
                if (m.find() && UNSUPPORTED_CHARSET.matcher(m.group(1)).matches()) return true;
            }
        }
        return false;
    }
}
