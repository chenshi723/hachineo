package ha.chi.neo.ui.model;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 8 类凭据 / Token 线性无 ReDoS 脱敏器（纯 JVM）：
 * 覆盖 PEM PrivateKey、Bearer、Basic、URL userinfo、OpenAI sk-、GitHub ghp_/github_pat_、AWS AKIA、JWT。
 * 全部正则严格禁用嵌套量词与重叠回溯分支，采用精确字符类与显式上下界 {min,max}；PEM 走单遍线性扫描。
 */
public final class SecretScrubber {
    public static final String REDACTED_PEM = "[REDACTED:PRIVATE_KEY]";
    public static final String REDACTED_BEARER = "[REDACTED:BEARER]";
    public static final String REDACTED_BASIC = "[REDACTED:BASIC]";
    public static final String REDACTED_URL_USERINFO = "[REDACTED:URL_AUTH]";
    public static final String REDACTED_OPENAI = "[REDACTED:OPENAI_KEY]";
    public static final String REDACTED_GITHUB = "[REDACTED:GITHUB_TOKEN]";
    public static final String REDACTED_AWS = "[REDACTED:AWS_KEY]";
    public static final String REDACTED_JWT = "[REDACTED:JWT]";

    private static final String PEM_BEGIN_PREFIX = "-----BEGIN ";
    private static final String PEM_PRIVATE_MARKER = "PRIVATE KEY-----";
    private static final String PEM_END_PREFIX = "-----END ";

    // 1) URL userinfo: scheme://user:pass@host（限定协议前缀与定界字符类，O(n) 无回溯）
    private static final Pattern URL_USERINFO_RE = Pattern.compile(
        "\\b((?:https?|socks5h?|ftp|postgres(?:ql)?|mysql|redis|amqp|mongodb(?:\\+srv)?)://)"
            + "([^:@/\\s]{1,128}:[^@/\\s]{1,256})(@)",
        Pattern.CASE_INSENSITIVE
    );

    // 2) HTTP Bearer Token（含独立 Bearer 头与 Authorization: Bearer）
    private static final Pattern BEARER_RE = Pattern.compile(
        "\\b((?:(?:Proxy-)?Authorization[ \\t]*[:=][ \\t]*)?Bearer[ \\t]+)([A-Za-z0-9._~+/=-]{8,2048})",
        Pattern.CASE_INSENSITIVE
    );

    // 3) HTTP Basic Auth（含独立 Basic 头与 Proxy-Authorization: Basic）
    private static final Pattern BASIC_RE = Pattern.compile(
        "\\b((?:(?:Proxy-)?Authorization[ \\t]*[:=][ \\t]*)?Basic[ \\t]+)([A-Za-z0-9+/=-]{8,2048})",
        Pattern.CASE_INSENSITIVE
    );

    // 4) OpenAI 新版与经典 API Key（sk-proj- / sk-svcacct- / sk-admin- / sk-...）
    private static final Pattern OPENAI_KEY_RE = Pattern.compile(
        "\\bsk-(?:(?:proj|svcacct|admin)-[A-Za-z0-9_-]{20,200}|[A-Za-z0-9_-]{20,120})\\b"
    );

    // 5) GitHub PAT / OAuth / Fine-grained Token（ghp_ / gho_ / ghu_ / ghs_ / ghr_ / github_pat_）
    private static final Pattern GITHUB_TOKEN_RE = Pattern.compile(
        "\\b(?:gh[pousr]_[A-Za-z0-9]{20,120}|github_pat_[A-Za-z0-9_]{20,160})\\b"
    );

    // 6) AWS Access Key ID（AKIA / ASIA / ABIA / ACCA + 16 位大写字母数字）
    private static final Pattern AWS_KEY_RE = Pattern.compile(
        "\\b(?:AKIA|ASIA|ABIA|ACCA)[0-9A-Z]{16}\\b"
    );

    // 7) JWT（三段 base64url，显式每段上下界，避免跨点回溯）
    private static final Pattern JWT_RE = Pattern.compile(
        "\\beyJ[A-Za-z0-9_-]{8,500}\\.[A-Za-z0-9_-]{8,2000}\\.[A-Za-z0-9_-]{8,500}\\b"
    );

    private SecretScrubber() {}

    /** 8 类受检敏感凭据类别。 */
    public enum Category {
        PEM_PRIVATE_KEY,
        URL_USERINFO,
        BEARER,
        BASIC,
        OPENAI_KEY,
        GITHUB_TOKEN,
        AWS_KEY,
        JWT
    }

    /** 脱敏报告：包含脱敏后文本、替换次数与命中类别集合。 */
    public record ScrubResult(String scrubbed, int replacements, Set<Category> matchedCategories) {
        public ScrubResult {
            scrubbed = UiBlock.safe(scrubbed);
            replacements = Math.max(0, replacements);
            matchedCategories = matchedCategories == null || matchedCategories.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(matchedCategories));
        }

        public boolean redacted() {
            return replacements > 0;
        }
    }

    /** 脱敏全部 8 类凭据并返回安全文本；null 输入返回空串。 */
    public static String scrub(String input) {
        return scrubWithReport(input).scrubbed();
    }

    /** 检测文本中是否包含任一类未脱敏凭据。 */
    public static boolean containsSecret(String input) {
        return scrubWithReport(input).redacted();
    }

    /** 执行全量 8 类线性脱敏并返回详细命中报告。 */
    public static ScrubResult scrubWithReport(String input) {
        if (input == null || input.isEmpty()) {
            return new ScrubResult("", 0, Collections.emptySet());
        }
        EnumSet<Category> hits = EnumSet.noneOf(Category.class);
        int[] count = { 0 };
        String cur = scrubPemPrivateKeys(input, hits, count);
        cur = replacePrefixSuffix(cur, URL_USERINFO_RE, REDACTED_URL_USERINFO, Category.URL_USERINFO, hits, count);
        cur = replacePrefix(cur, BEARER_RE, REDACTED_BEARER, Category.BEARER, hits, count);
        cur = replacePrefix(cur, BASIC_RE, REDACTED_BASIC, Category.BASIC, hits, count);
        cur = replaceWhole(cur, OPENAI_KEY_RE, REDACTED_OPENAI, Category.OPENAI_KEY, hits, count);
        cur = replaceWhole(cur, GITHUB_TOKEN_RE, REDACTED_GITHUB, Category.GITHUB_TOKEN, hits, count);
        cur = replaceWhole(cur, AWS_KEY_RE, REDACTED_AWS, Category.AWS_KEY, hits, count);
        cur = replaceWhole(cur, JWT_RE, REDACTED_JWT, Category.JWT, hits, count);
        return new ScrubResult(cur, count[0], hits);
    }

    /**
     * 单遍线性 PEM 私钥块脱敏（支持 PKCS#1 / PKCS#8 / EC / OPENSSH / ENCRYPTED PRIVATE KEY）。
     * 即使遇截断无 END 行的恶意长文本，也仅扫描至首个空行或最长 16KB 窗口，严格 O(n)。
     */
    private static String scrubPemPrivateKeys(String text, EnumSet<Category> hits, int[] count) {
        int first = text.indexOf(PEM_BEGIN_PREFIX);
        if (first < 0) return text;
        int n = text.length();
        StringBuilder out = new StringBuilder(n);
        int cursor = 0;
        while (cursor < n) {
            int start = text.indexOf(PEM_BEGIN_PREFIX, cursor);
            if (start < 0) {
                out.append(text, cursor, n);
                break;
            }
            int lineEnd = findLineEnd(text, start);
            int headerLen = lineEnd - start;
            int markerIdx = text.indexOf(PEM_PRIVATE_MARKER, start + PEM_BEGIN_PREFIX.length());
            if (headerLen > 64 || markerIdx < 0 || markerIdx >= lineEnd) {
                out.append(text, cursor, start + PEM_BEGIN_PREFIX.length());
                cursor = start + PEM_BEGIN_PREFIX.length();
                continue;
            }
            out.append(text, cursor, start);
            out.append(REDACTED_PEM);
            hits.add(Category.PEM_PRIVATE_KEY);
            count[0]++;
            int afterHeader = skipLineBreak(text, lineEnd);
            int endIdx = findPemBlockEnd(text, afterHeader);
            cursor = endIdx;
        }
        return out.toString();
    }

    private static int findPemBlockEnd(String text, int bodyStart) {
        int n = text.length();
        int searchLimit = Math.min(n, bodyStart + 16_384);
        int pos = bodyStart;
        while (pos < searchLimit) {
            int lineEnd = findLineEnd(text, pos);
            if (text.startsWith(PEM_END_PREFIX, pos)) {
                int endMarker = text.indexOf(PEM_PRIVATE_MARKER, pos + PEM_END_PREFIX.length());
                if (endMarker >= 0 && endMarker < lineEnd) {
                    return lineEnd;
                }
            }
            if (lineEnd == pos) {
                return pos;
            }
            pos = skipLineBreak(text, lineEnd);
        }
        return pos;
    }

    private static int findLineEnd(String s, int from) {
        int n = s.length();
        int i = from;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r') break;
            i++;
        }
        return i;
    }

    private static int skipLineBreak(String s, int pos) {
        int n = s.length();
        if (pos < n && s.charAt(pos) == '\r') pos++;
        if (pos < n && s.charAt(pos) == '\n') pos++;
        return pos;
    }

    private static String replaceWhole(
        String text,
        Pattern pattern,
        String token,
        Category category,
        EnumSet<Category> hits,
        int[] count
    ) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) return text;
        StringBuilder sb = new StringBuilder(text.length());
        int last = 0;
        do {
            sb.append(text, last, m.start()).append(token);
            last = m.end();
            hits.add(category);
            count[0]++;
        } while (m.find());
        sb.append(text, last, text.length());
        return sb.toString();
    }

    private static String replacePrefix(
        String text,
        Pattern pattern,
        String token,
        Category category,
        EnumSet<Category> hits,
        int[] count
    ) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) return text;
        StringBuilder sb = new StringBuilder(text.length());
        int last = 0;
        do {
            sb.append(text, last, m.start()).append(m.group(1)).append(token);
            last = m.end();
            hits.add(category);
            count[0]++;
        } while (m.find());
        sb.append(text, last, text.length());
        return sb.toString();
    }

    private static String replacePrefixSuffix(
        String text,
        Pattern pattern,
        String token,
        Category category,
        EnumSet<Category> hits,
        int[] count
    ) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) return text;
        StringBuilder sb = new StringBuilder(text.length());
        int last = 0;
        do {
            sb.append(text, last, m.start()).append(m.group(1)).append(token).append(m.group(3));
            last = m.end();
            hits.add(category);
            count[0]++;
        } while (m.find());
        sb.append(text, last, text.length());
        return sb.toString();
    }
}
