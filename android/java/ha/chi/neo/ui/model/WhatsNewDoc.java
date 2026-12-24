package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 更新说明（WhatsNew）JSON + Markdown 轻量块级解析器（零 android.* / org.json.* 依赖）。
 * 支持标题、段落、无序/有序（含嵌套）列表、引用、围栏代码块与分割线，行内语法委托 WhatsNewInlineParser。
 */
public final class WhatsNewDoc {
    public enum Kind { HEADING, PARAGRAPH, BULLET, ORDERED, QUOTE, CODE, DIVIDER }

    public record Block(
        Kind kind, int level, int indent, String marker, String lang, String text, List<InlineSpan> spans
    ) {
        public Block {
            marker = marker == null ? "" : marker;
            lang = lang == null ? "" : lang;
            text = text == null ? "" : text;
            spans = spans == null || spans.isEmpty() ? List.of() : List.copyOf(spans);
        }
    }

    public record Release(String version, List<Block> blocks) {
        public Release {
            version = version == null ? "" : version;
            blocks = blocks == null || blocks.isEmpty() ? List.of() : List.copyOf(blocks);
        }
    }

    public record ParsedInline(String text, List<InlineSpan> spans) {
        public ParsedInline {
            text = text == null ? "" : text;
            spans = spans == null || spans.isEmpty() ? List.of() : List.copyOf(spans);
        }
    }

    private WhatsNewDoc() {}

    /** 解析 WhatsNew.pending 返回的 JSON 数组 [{v, md}, ...]。格式异常时静默返回空列表。 */
    public static List<Release> parseJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return List.of();
        try {
            Object parsed = MiniJson.parse(rawJson);
            List<Object> arr = MiniJson.asArr(parsed);
            if (arr.isEmpty()) return List.of();
            List<Release> out = new ArrayList<>(arr.size());
            for (Object item : arr) {
                Map<String, Object> obj = MiniJson.asObj(item);
                if (obj.isEmpty()) continue;
                String v = normalizeVersion(MiniJson.str(obj, "v", ""));
                String md = MiniJson.str(obj, "md", "").trim();
                if (md.isEmpty()) continue;
                List<Block> blocks = parseMarkdown(md);
                if (!blocks.isEmpty()) out.add(new Release(v, blocks));
            }
            return List.copyOf(out);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    public static String normalizeVersion(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() > 1 && (s.charAt(0) == 'v' || s.charAt(0) == 'V')) return s.substring(1).trim();
        return s;
    }

    /** 将更新说明 Markdown 文本解析为不可变展示块序列。 */
    public static List<Block> parseMarkdown(String md) {
        if (md == null || md.isEmpty()) return List.of();
        String[] lines = MarkdownLineRules.splitLines(md);
        List<Block> out = new ArrayList<>();
        StringBuilder para = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty()) { flushParagraph(para, out); i++; continue; }

            String fence = MarkdownLineRules.matchFence(line);
            if (fence != null) {
                flushParagraph(para, out);
                String lang = MarkdownLineRules.fenceLang(line, fence);
                StringBuilder code = new StringBuilder();
                i++;
                while (i < lines.length) {
                    String row = lines[i++];
                    if (MarkdownLineRules.isClosingFence(row, fence)) break;
                    if (code.length() > 0) code.append('\n');
                    code.append(row);
                }
                out.add(new Block(Kind.CODE, 0, 0, "", lang, code.toString(), List.of()));
                continue;
            }
            if (MarkdownLineRules.isHorizontalRule(trimmed)) {
                flushParagraph(para, out);
                out.add(new Block(Kind.DIVIDER, 0, 0, "", "", "", List.of()));
                i++; continue;
            }
            int hLevel = MarkdownLineRules.headingLevel(line);
            if (hLevel > 0) {
                flushParagraph(para, out);
                ParsedInline in = parseInline(MarkdownLineRules.stripHeadingText(line, hLevel));
                if (!in.text().isEmpty()) {
                    out.add(new Block(Kind.HEADING, Math.min(4, hLevel), 0, "", "", in.text(), in.spans()));
                }
                i++; continue;
            }
            if (MarkdownLineRules.isQuoteLine(line)) {
                flushParagraph(para, out);
                StringBuilder qb = new StringBuilder();
                while (i < lines.length && MarkdownLineRules.isQuoteLine(lines[i])) {
                    if (qb.length() > 0) qb.append('\n');
                    qb.append(MarkdownLineRules.stripQuotePrefix(lines[i++]));
                }
                ParsedInline in = parseInline(qb.toString().trim());
                if (!in.text().isEmpty()) {
                    out.add(new Block(Kind.QUOTE, 0, 0, "", "", in.text(), in.spans()));
                }
                continue;
            }
            MarkdownLineRules.ListLine lm = MarkdownLineRules.matchListItem(line);
            if (lm != null) {
                flushParagraph(para, out);
                StringBuilder itemText = new StringBuilder(lm.content());
                i++;
                while (i < lines.length && MarkdownLineRules.isBaseListContinuation(lines[i])) {
                    MarkdownLineRules.appendJoined(itemText, lines[i++].trim());
                }
                ParsedInline in = parseInline(itemText.toString().trim());
                out.add(new Block(lm.ordered() ? Kind.ORDERED : Kind.BULLET, 0, lm.indent(),
                    lm.marker(), "", in.text(), in.spans()));
                continue;
            }
            MarkdownLineRules.appendJoined(para, trimmed);
            i++;
        }
        flushParagraph(para, out);
        return List.copyOf(out);
    }

    /** 解析行内 Markdown（加粗/斜体/删除线/行内代码/链接及嵌套）。 */
    public static ParsedInline parseInline(String src) {
        return WhatsNewInlineParser.parseInline(src);
    }

    private static void flushParagraph(StringBuilder para, List<Block> out) {
        if (para.length() == 0) return;
        ParsedInline in = parseInline(para.toString().trim());
        para.setLength(0);
        if (!in.text().isEmpty()) out.add(new Block(Kind.PARAGRAPH, 0, 0, "", "", in.text(), in.spans()));
    }
}
