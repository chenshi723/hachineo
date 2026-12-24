package ha.chi.neo.ui.model;

/**
 * 纯 JVM Markdown 等价行级判定规则（R-131，零 Android / org.json 依赖）：
 * 仅提取 WhatsNewDoc 与 NativeMarkdownListHelper 同样本下完全一致的行级判定
 * （BOM/分行、CJK 续行拼接、围栏代码、水平分割线、ATX 标题、引用前缀、基础有序/无序列表项与基础续行），
 * 不统一两者的富文本渲染器，也不改变 GFM 表格/任务复选框/Callout/details/24KiB 分块或更新说明版本分组语义。
 */
public final class MarkdownLineRules {
    private MarkdownLineRules() {}

    public record ListLine(boolean ordered, int indent, String marker, String content) {
        public ListLine {
            marker = marker == null ? "" : marker;
            content = content == null ? "" : content;
        }
    }

    public static String stripBom(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.charAt(0) == '\uFEFF' ? s.substring(1) : s;
    }

    public static String[] splitLines(String md) {
        if (md == null || md.isEmpty()) return new String[0];
        return stripBom(md).split("\\r\\n|\\n|\\r", -1);
    }

    public static boolean isCjk(char c) {
        return c >= 0x4E00 && c <= 0x9FFF;
    }

    /** CJK 紧邻换行直接拼接，其余边界补一个空格。 */
    public static void appendJoined(StringBuilder sb, String part) {
        if (sb == null || part == null || part.isEmpty()) return;
        if (sb.length() > 0) {
            char prev = sb.charAt(sb.length() - 1);
            char next = part.charAt(0);
            if (!(isCjk(prev) && isCjk(next))) sb.append(' ');
        }
        sb.append(part);
    }

    public static int leadingSpaces(String s) {
        if (s == null) return 0;
        int i = 0;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        return i;
    }

    public static int countRun(String s, int from, char ch) {
        if (s == null || from < 0) return 0;
        int n = 0;
        while (from + n < s.length() && s.charAt(from + n) == ch) n++;
        return n;
    }

    /** 匹配围栏起始行（至多 3 空格缩进 + 至少 3 个 ` 或 ~），命中返回围栏串，否则返回 null。 */
    public static String matchFence(String line) {
        if (line == null) return null;
        int sp = leadingSpaces(line);
        if (sp > 3 || sp >= line.length()) return null;
        char ch = line.charAt(sp);
        if (ch != '`' && ch != '~') return null;
        int n = countRun(line, sp, ch);
        return n >= 3 ? line.substring(sp, sp + n) : null;
    }

    public static String fenceLang(String line, String fence) {
        if (line == null || fence == null) return "";
        String t = line.trim();
        return t.length() > fence.length() ? t.substring(fence.length()).trim() : "";
    }

    /** 判定围栏闭合行（至多 3 空格缩进 + 不少于起始长度的同字符 + 仅空白尾随）。 */
    public static boolean isClosingFence(String line, String fence) {
        if (line == null || fence == null || fence.isEmpty()) return false;
        int sp = leadingSpaces(line);
        if (sp > 3 || sp >= line.length()) return false;
        int n = countRun(line, sp, fence.charAt(0));
        return n >= fence.length() && line.substring(sp + n).trim().isEmpty();
    }

    /** 判定水平分割线（trimmed 至少 3 个相同的 - / * / _，中间仅允许空格或 Tab）。 */
    public static boolean isHorizontalRule(String trimmed) {
        if (trimmed == null || trimmed.length() < 3) return false;
        char ch = trimmed.charAt(0);
        if (ch != '-' && ch != '*' && ch != '_') return false;
        int count = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == ch) count++;
            else if (c != ' ' && c != '\t') return false;
        }
        return count >= 3;
    }

    /** 判定 ATX 标题层级（1..6；不匹配返回 0）。 */
    public static int headingLevel(String line) {
        if (line == null) return 0;
        int sp = leadingSpaces(line);
        if (sp > 3 || sp >= line.length() || line.charAt(sp) != '#') return 0;
        int n = countRun(line, sp, '#');
        if (n < 1 || n > 6 || sp + n >= line.length()) return 0;
        char after = line.charAt(sp + n);
        return (after == ' ' || after == '\t') ? n : 0;
    }

    /** 提取 ATX 标题正文并移除 CommonMark 尾随闭合 # 序列。 */
    public static String stripHeadingText(String line, int level) {
        if (line == null || level <= 0) return "";
        int start = Math.min(line.length(), leadingSpaces(line) + level);
        String text = line.substring(start).trim();
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '#') end--;
        if (end < text.length() && (end == 0 || text.charAt(end - 1) == ' ' || text.charAt(end - 1) == '\t')) {
            return text.substring(0, end).trim();
        }
        return text;
    }

    public static boolean isQuoteLine(String line) {
        if (line == null) return false;
        int sp = leadingSpaces(line);
        return sp <= 3 && sp < line.length() && line.charAt(sp) == '>';
    }

    public static String stripQuotePrefix(String line) {
        if (line == null) return "";
        int p = leadingSpaces(line) + 1;
        if (p >= line.length()) return "";
        if (line.charAt(p) == ' ') p++;
        return line.substring(p);
    }

    /** 匹配基础无序（- / * / +）与有序（1..6 位数字 + . 或 )）列表项；不消费 GFM 任务复选框。 */
    public static ListLine matchListItem(String line) {
        if (line == null) return null;
        int raw = 0;
        int cols = 0;
        while (raw < line.length()) {
            char c = line.charAt(raw);
            if (c == ' ') { raw++; cols++; }
            else if (c == '\t') { raw++; cols += 4; }
            else break;
        }
        if (raw >= line.length()) return null;
        int indent = Math.min(4, cols / 2);
        char c = line.charAt(raw);
        if ((c == '-' || c == '*' || c == '+') && raw + 1 < line.length()
            && (line.charAt(raw + 1) == ' ' || line.charAt(raw + 1) == '\t')) {
            return new ListLine(false, indent, "•", line.substring(raw + 2).trim());
        }
        int d = raw;
        while (d < line.length() && line.charAt(d) >= '0' && line.charAt(d) <= '9' && d - raw < 6) d++;
        if (d > raw && d + 1 < line.length() && (line.charAt(d) == '.' || line.charAt(d) == ')')
            && (line.charAt(d + 1) == ' ' || line.charAt(d + 1) == '\t')) {
            return new ListLine(true, indent, line.substring(raw, d) + ".", line.substring(d + 2).trim());
        }
        return null;
    }

    /** 基础列表续行判定（非空、非新列表项、非标题、非围栏、非引用、非分割线）。 */
    public static boolean isBaseListContinuation(String line) {
        if (line == null) return false;
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return false;
        return matchListItem(line) == null && headingLevel(line) == 0 && matchFence(line) == null
            && !isQuoteLine(line) && !isHorizontalRule(trimmed);
    }
}
