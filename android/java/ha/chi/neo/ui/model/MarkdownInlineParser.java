package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯 JVM 行内 Markdown 扫描器（零 android.* / androidx.* / org.json.* 依赖）。
 * 采用外层优先槽位占位策略，确保外层 bold/link 跨度位于内层 code 跨度之前，精确匹配 RichTextFormatter 顺序。
 */
public final class MarkdownInlineParser {
    public record ParsedInline(String text, List<InlineSpan> spans) {
        public ParsedInline {
            text = text == null ? "" : text;
            spans = spans == null || spans.isEmpty() ? List.of() : List.copyOf(spans);
        }
    }

    private MarkdownInlineParser() {}

    /** 解析行内 Markdown（加粗/斜体/删除线/行内代码/链接及嵌套）。 */
    public static ParsedInline parseInline(String src) {
        if (src == null || src.isEmpty()) return new ParsedInline("", List.of());
        StringBuilder out = new StringBuilder(src.length());
        List<InlineSpan> spans = new ArrayList<>();
        scanInline(src, 0, src.length(), out, spans);
        return new ParsedInline(out.toString(), spans);
    }

    static int countChar(String s, int pos, int to, char ch) {
        int n = 0;
        while (pos + n < to && s.charAt(pos + n) == ch) n++;
        return n;
    }

    private static void scanInline(String s, int from, int to, StringBuilder out, List<InlineSpan> spans) {
        int i = from;
        while (i < to) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < to && isEscapable(s.charAt(i + 1))) {
                out.append(s.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == '`') {
                int ticks = countChar(s, i, to, '`');
                int close = findClosingTicks(s, i + ticks, to, ticks);
                if (close >= 0) {
                    String inner = s.substring(i + ticks, close);
                    if (inner.length() >= 2 && inner.charAt(0) == ' ' && inner.charAt(inner.length() - 1) == ' '
                        && !inner.trim().isEmpty()) {
                        inner = inner.substring(1, inner.length() - 1);
                    }
                    int st = out.length();
                    out.append(inner);
                    if (out.length() > st) spans.add(new InlineSpan(st, out.length(), "code", ""));
                    i = close + ticks;
                    continue;
                }
            }
            if (c == '[' || (c == '!' && i + 1 < to && s.charAt(i + 1) == '[')) {
                int lb = c == '!' ? i + 1 : i;
                int rb = findClosingBracket(s, lb + 1, to);
                if (rb > lb && rb + 1 < to && s.charAt(rb + 1) == '(') {
                    int rp = findClosingParen(s, rb + 2, to);
                    if (rp > rb + 1) {
                        String url = s.substring(rb + 2, rp).trim();
                        int slot = -1;
                        int st = out.length();
                        if (c != '!' && !url.isEmpty()) {
                            slot = spans.size();
                            spans.add(null);
                        }
                        scanInline(s, lb + 1, rb, out, spans);
                        int en = out.length();
                        if (slot >= 0) {
                            if (en > st) spans.set(slot, new InlineSpan(st, en, "link", url));
                            else spans.remove(slot);
                        }
                        i = rp + 1;
                        continue;
                    }
                }
            }
            if (c == '*' && i + 2 < to && s.charAt(i + 1) == '*' && s.charAt(i + 2) == '*') {
                int close = findDelimSkippingCode(s, i + 3, to, "***");
                if (close > i + 3) {
                    emitWrapped(s, i + 3, close, "bold_italic", out, spans);
                    i = close + 3;
                    continue;
                }
            }
            if (c == '*' && i + 1 < to && s.charAt(i + 1) == '*') {
                int close = findDelimSkippingCode(s, i + 2, to, "**");
                if (close > i + 2) {
                    emitWrapped(s, i + 2, close, "bold", out, spans);
                    i = close + 2;
                    continue;
                }
            }
            if (c == '~' && i + 1 < to && s.charAt(i + 1) == '~') {
                int close = findDelimSkippingCode(s, i + 2, to, "~~");
                if (close > i + 2) {
                    emitWrapped(s, i + 2, close, "strike", out, spans);
                    i = close + 2;
                    continue;
                }
            }
            if (c == '*' && i + 1 < to && s.charAt(i + 1) != '*' && !Character.isWhitespace(s.charAt(i + 1))) {
                int close = findSingleStarClose(s, i + 1, to);
                if (close > i + 1) {
                    emitWrapped(s, i + 1, close, "italic", out, spans);
                    i = close + 1;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
    }

    private static void emitWrapped(
        String s, int from, int to, String kind, StringBuilder out, List<InlineSpan> spans
    ) {
        int slot = spans.size();
        spans.add(null);
        int st = out.length();
        scanInline(s, from, to, out, spans);
        int en = out.length();
        if (en > st) spans.set(slot, new InlineSpan(st, en, kind, ""));
        else spans.remove(slot);
    }

    private static boolean isEscapable(char c) {
        return c == '\\' || c == '`' || c == '*' || c == '_' || c == '[' || c == ']' || c == '~' || c == '#';
    }

    private static int findClosingTicks(String s, int from, int to, int ticks) {
        int i = from;
        while (i < to) {
            if (s.charAt(i) == '`') {
                int n = countChar(s, i, to, '`');
                if (n == ticks) return i;
                i += n;
            } else {
                i++;
            }
        }
        return -1;
    }

    private static int findDelimSkippingCode(String s, int from, int to, String delim) {
        int dlen = delim.length();
        int i = from;
        while (i + dlen <= to) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < to) { i += 2; continue; }
            if (c == '`') {
                int ticks = countChar(s, i, to, '`');
                int close = findClosingTicks(s, i + ticks, to, ticks);
                i = close >= 0 ? close + ticks : i + ticks;
                continue;
            }
            if (s.regionMatches(i, delim, 0, dlen)) return i;
            i++;
        }
        return -1;
    }

    private static int findSingleStarClose(String s, int from, int to) {
        int i = from;
        while (i < to) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < to) { i += 2; continue; }
            if (c == '`') {
                int ticks = countChar(s, i, to, '`');
                int close = findClosingTicks(s, i + ticks, to, ticks);
                i = close >= 0 ? close + ticks : i + ticks;
                continue;
            }
            if (c == '*') {
                boolean prevStar = i > from && s.charAt(i - 1) == '*';
                boolean nextStar = i + 1 < to && s.charAt(i + 1) == '*';
                if (!prevStar && !nextStar && !Character.isWhitespace(s.charAt(i - 1))) return i;
            }
            i++;
        }
        return -1;
    }

    private static int findClosingBracket(String s, int from, int to) {
        int depth = 1;
        int i = from;
        while (i < to) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < to) { i += 2; continue; }
            if (c == '`') {
                int ticks = countChar(s, i, to, '`');
                int close = findClosingTicks(s, i + ticks, to, ticks);
                i = close >= 0 ? close + ticks : i + ticks;
                continue;
            }
            if (c == '[') depth++;
            else if (c == ']' && --depth == 0) return i;
            i++;
        }
        return -1;
    }

    private static int findClosingParen(String s, int from, int to) {
        int depth = 1;
        int i = from;
        while (i < to) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < to) { i += 2; continue; }
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
            i++;
        }
        return -1;
    }
}
