package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MarkdownInlineParser;
import ha.chi.neo.ui.model.MarkdownLineRules;

import java.util.List;

/**
 * Tier-2 契约回归测试：MarkdownLineRules 行级规则、MarkdownInlineParser 外层优先行内解析与 NativeMarkdownListHelper 块级/分块解析。
 */
public final class MarkdownParserTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testInlineNestedOrderingAndEscapes();
        testMarkdownLineRules();
        testBlockParsingAndHostFeatures();
        testChunkSplittingSafety();
        System.out.println("PASS MarkdownParserTest (" + passed + " assertions)");
    }

    private static void testInlineNestedOrderingAndEscapes() {
        MarkdownInlineParser.ParsedInline empty = MarkdownInlineParser.parseInline(null);
        check("".equals(empty.text()) && empty.spans().isEmpty(), "null inline returns empty");
        MarkdownInlineParser.ParsedInline blank = MarkdownInlineParser.parseInline("");
        check("".equals(blank.text()) && blank.spans().isEmpty(), "empty inline returns empty");

        // 关键：加粗嵌套行内代码时，外层 bold 跨度必须排在内层 code 之前，避免 RichTextFormatter 覆盖等宽字体
        MarkdownInlineParser.ParsedInline nested = MarkdownInlineParser.parseInline(
            "**13 个无环 `ui/*` 子包与 `.invalid` 沙箱**：支持 `code`");
        check("13 个无环 ui/* 子包与 .invalid 沙箱：支持 code".equals(nested.text()),
            "nested text stripped markers cleanly: " + nested.text());
        check(nested.spans().size() == 4, "4 spans expected (1 bold + 3 code), got " + nested.spans().size());
        check("bold".equals(nested.spans().get(0).kind()), "outer bold precedes inner code spans");
        check("code".equals(nested.spans().get(1).kind()) && "ui/*".equals(
            nested.text().substring(nested.spans().get(1).start(), nested.spans().get(1).end())),
            "first inner code span exact slice");
        check("code".equals(nested.spans().get(2).kind()) && ".invalid".equals(
            nested.text().substring(nested.spans().get(2).start(), nested.spans().get(2).end())),
            "second inner code span exact slice");
        check(nested.spans().get(0).start() == 0
                && nested.spans().get(0).end() == "13 个无环 ui/* 子包与 .invalid 沙箱".length(),
            "outer bold span covers full bold segment");

        MarkdownInlineParser.ParsedInline mixed = MarkdownInlineParser.parseInline(
            "见 [文档](https://example.com/a(1))、*斜体*、***粗斜***、~~删除~~、`` `tick` `` 与 \\*字面\\*");
        check(mixed.text().contains("文档") && mixed.text().contains("`tick`") && mixed.text().contains("*字面*"),
            "double-backtick code and backslash escapes work");
        check(mixed.spans().stream().anyMatch(s -> "link".equals(s.kind()) && "https://example.com/a(1)".equals(s.arg())),
            "balanced paren URL link parsed");
        check(mixed.spans().stream().anyMatch(s -> "italic".equals(s.kind())), "italic parsed");
        check(mixed.spans().stream().anyMatch(s -> "bold_italic".equals(s.kind())), "bold_italic parsed");
        check(mixed.spans().stream().anyMatch(s -> "strike".equals(s.kind())), "strike parsed");

        MarkdownInlineParser.ParsedInline unclosed = MarkdownInlineParser.parseInline("a * b and **unclosed and `tick");
        check("a * b and **unclosed and `tick".equals(unclosed.text()) && unclosed.spans().isEmpty(),
            "unclosed delimiters degrade gracefully to plain text");
    }

    private static void testMarkdownLineRules() {
        check("abc".equals(MarkdownLineRules.stripBom("\uFEFFabc")) && "".equals(MarkdownLineRules.stripBom(null)),
            "stripBom strips leading BOM and handles null");
        check(MarkdownLineRules.splitLines("\uFEFFa\r\nb\rc\n").length == 4,
            "splitLines handles BOM and CRLF/CR/LF");

        StringBuilder jb = new StringBuilder();
        MarkdownLineRules.appendJoined(jb, "中文首行");
        MarkdownLineRules.appendJoined(jb, "续行内容");
        MarkdownLineRules.appendJoined(jb, "ASCII");
        MarkdownLineRules.appendJoined(jb, "next");
        check("中文首行续行内容 ASCII next".equals(jb.toString()),
            "appendJoined omits space only between adjacent CJK chars");

        check("```".equals(MarkdownLineRules.matchFence("   ```java"))
                && "~~~~".equals(MarkdownLineRules.matchFence("~~~~sh"))
                && MarkdownLineRules.matchFence("    ```java") == null
                && MarkdownLineRules.matchFence("``no") == null,
            "matchFence enforces <=3 spaces and >=3 backticks/tildes");
        check("java".equals(MarkdownLineRules.fenceLang("  ```java  ", "```")), "fenceLang trims language");
        check(MarkdownLineRules.isClosingFence("  ```` ", "```")
                && !MarkdownLineRules.isClosingFence("```", "````")
                && !MarkdownLineRules.isClosingFence("``` trailing", "```")
                && !MarkdownLineRules.isClosingFence("~~~", "```"),
            "isClosingFence enforces matching char, >=length, and whitespace-only tail");

        check(MarkdownLineRules.isHorizontalRule("---") && MarkdownLineRules.isHorizontalRule("* * *")
                && MarkdownLineRules.isHorizontalRule("___\t_")
                && !MarkdownLineRules.isHorizontalRule("--")
                && !MarkdownLineRules.isHorizontalRule("---a"),
            "isHorizontalRule matches CommonMark HR");

        check(MarkdownLineRules.headingLevel("# H1") == 1
                && MarkdownLineRules.headingLevel("   ######\tH6") == 6
                && MarkdownLineRules.headingLevel("####### Seven") == 0
                && MarkdownLineRules.headingLevel("    # FourSpaces") == 0
                && MarkdownLineRules.headingLevel("#NoSpace") == 0,
            "headingLevel enforces 1..6 # with space/tab and <=3 leading spaces");
        check("标题".equals(MarkdownLineRules.stripHeadingText("## 标题 ##", 2))
                && "标题".equals(MarkdownLineRules.stripHeadingText("## 标题\t###", 2))
                && "C#".equals(MarkdownLineRules.stripHeadingText("## C#", 2)),
            "stripHeadingText removes closing # after space/tab while keeping C#");

        check(MarkdownLineRules.isQuoteLine("  > quote") && !MarkdownLineRules.isQuoteLine("    > indent")
                && "quote".equals(MarkdownLineRules.stripQuotePrefix(" > quote"))
                && "no-space".equals(MarkdownLineRules.stripQuotePrefix(">no-space")),
            "quote detection and single-space prefix strip");

        MarkdownLineRules.ListLine ul = MarkdownLineRules.matchListItem("  - [x] keep-raw");
        MarkdownLineRules.ListLine ol = MarkdownLineRules.matchListItem("\t\t\t12) ordered");
        check(ul != null && !ul.ordered() && ul.indent() == 1 && "•".equals(ul.marker())
                && "[x] keep-raw".equals(ul.content()),
            "matchListItem parses unordered bullet without swallowing GFM task syntax");
        check(ol != null && ol.ordered() && ol.indent() == 4 && "12.".equals(ol.marker())
                && "ordered".equals(ol.content()),
            "matchListItem parses ordered list and caps indent at 4");
        check(MarkdownLineRules.isBaseListContinuation("  continued line")
                && !MarkdownLineRules.isBaseListContinuation("")
                && !MarkdownLineRules.isBaseListContinuation("- next")
                && !MarkdownLineRules.isBaseListContinuation("# heading")
                && !MarkdownLineRules.isBaseListContinuation("```")
                && !MarkdownLineRules.isBaseListContinuation("> quote")
                && !MarkdownLineRules.isBaseListContinuation("---"),
            "isBaseListContinuation rejects blank and block-start lines");
    }

    private static void testBlockParsingAndHostFeatures() {
        String sample = "\uFEFF第一段中文\n续行无多余空格\n\n"
            + "# 主标题 **加粗 `code`** ##\n\n"
            + "##### 五级截四级\t###\n\n"
            + "- 一级项\n  中文续行\n"
            + "  * 二级嵌套 [链接](https://example.com/p(1)) 与 ~~删除~~\n"
            + "1) 第一步\n"
            + "2. 第二步\n\n"
            + "> 引用第一行\n> 引用 **第二行**\n\n"
            + "````java\n```nested```\nint v = 42;\n````\n\n"
            + "~~~sh\necho ok\n~~~\n\n"
            + "- - -\n";
        List<NativeMarkdownListHelper.MdBlock> blocks = NativeMarkdownListHelper.parseBlocks(sample);
        check(blocks.size() == 11, "shared Markdown yields 11 blocks, got " + blocks.size());
        check(blocks.get(0).kind() == NativeMarkdownListHelper.BlockKind.PARAGRAPH
                && "第一段中文续行无多余空格".equals(blocks.get(0).text()),
            "CJK paragraph joins without extra space");
        check(blocks.get(1).kind() == NativeMarkdownListHelper.BlockKind.HEADING
                && blocks.get(1).level() == 1 && "主标题 加粗 code".equals(blocks.get(1).text()),
            "H1 strips closing ## and parses nested inline spans");
        check(blocks.get(2).kind() == NativeMarkdownListHelper.BlockKind.HEADING && blocks.get(2).level() == 4,
            "H5 clamps to level 4");
        check(blocks.get(3).kind() == NativeMarkdownListHelper.BlockKind.BULLET
                && blocks.get(3).indent() == 0 && "一级项中文续行".equals(blocks.get(3).text()),
            "bullet joins CJK continuation");
        check(blocks.get(4).kind() == NativeMarkdownListHelper.BlockKind.BULLET && blocks.get(4).indent() == 1,
            "nested bullet indent=1");
        check(blocks.get(5).kind() == NativeMarkdownListHelper.BlockKind.ORDERED && "1.".equals(blocks.get(5).marker()),
            "ordered item with ) normalizes marker to 1.");
        check(blocks.get(7).kind() == NativeMarkdownListHelper.BlockKind.QUOTE && blocks.get(7).text().contains("\n"),
            "multiline quote preserved");
        check(blocks.get(8).kind() == NativeMarkdownListHelper.BlockKind.CODE && "java".equals(blocks.get(8).meta())
                && blocks.get(8).text().contains("```nested```"),
            "4-backtick fence preserves inner 3-backtick line");
        check(blocks.get(9).kind() == NativeMarkdownListHelper.BlockKind.CODE && "sh".equals(blocks.get(9).meta()),
            "tilde fence parsed");
        check(blocks.get(10).kind() == NativeMarkdownListHelper.BlockKind.DIVIDER, "spaced HR parsed as DIVIDER");

        for (NativeMarkdownListHelper.MdBlock b : blocks) {
            int len = b.text().length();
            for (InlineSpan sp : b.spans()) {
                check(sp.start() >= 0 && sp.end() > sp.start() && sp.end() <= len,
                    "valid span bounds [" + sp.start() + "," + sp.end() + ") in len=" + len);
            }
        }

        String hostRichMd = "## 重复标题\n\n## 重复标题\n\n"
            + "| 名称 | 说明 |\n| :--- | ---: |\n| A\\|B | 值1 |\n\n"
            + "- [ ] 未完成\n- [x] 已完成\n\n"
            + "> [!TIP]\n> 提示正文\n\n"
            + "<details open><summary>展开细节</summary>\n内部段落\n</details>\n\n"
            + "![架构图](https://example.com/arch.png \"title\")\n";
        List<NativeMarkdownListHelper.MdBlock> rich = NativeMarkdownListHelper.parseBlocks(hostRichMd);
        check(rich.get(0).kind() == NativeMarkdownListHelper.BlockKind.HEADING
                && "重复标题".equals(rich.get(0).meta()) && "重复标题-2".equals(rich.get(1).meta()),
            "NativeMarkdownListHelper preserves deduplicated CJK heading slugs");
        check(rich.get(2).kind() == NativeMarkdownListHelper.BlockKind.TABLE && rich.get(2).table() != null
                && List.of("名称", "说明").equals(rich.get(2).table().headers())
                && List.of("left", "right").equals(rich.get(2).table().alignments())
                && "A|B".equals(rich.get(2).table().rows().get(0).get(0)),
            "NativeMarkdownListHelper preserves GFM table, aligns, and escaped pipes");
        check(rich.get(3).kind() == NativeMarkdownListHelper.BlockKind.TASK && !rich.get(3).flag()
                && "未完成".equals(rich.get(3).text())
                && rich.get(4).kind() == NativeMarkdownListHelper.BlockKind.TASK && rich.get(4).flag()
                && "已完成".equals(rich.get(4).text()),
            "NativeMarkdownListHelper preserves GFM task checkboxes");
        check(rich.get(5).kind() == NativeMarkdownListHelper.BlockKind.CALLOUT && "TIP".equals(rich.get(5).meta())
                && "提示正文".equals(rich.get(5).text()),
            "NativeMarkdownListHelper preserves GitHub callout");
        check(rich.get(6).kind() == NativeMarkdownListHelper.BlockKind.DETAILS && rich.get(6).flag()
                && "展开细节".equals(rich.get(6).meta()) && rich.get(6).children().size() == 1,
            "NativeMarkdownListHelper preserves <details> collapsible block");
        check(rich.get(7).kind() == NativeMarkdownListHelper.BlockKind.IMAGE
                && "架构图".equals(rich.get(7).text()) && "https://example.com/arch.png".equals(rich.get(7).meta()),
            "NativeMarkdownListHelper preserves image block");
    }

    private static void testChunkSplittingSafety() {
        StringBuilder big = new StringBuilder();
        big.append("# Sec 1\n\n").append("a".repeat(600)).append("\n\n");
        big.append("```txt\n");
        for (int i = 0; i < 40; i++) big.append("code-line-").append(i).append("-").append("x".repeat(20)).append('\n');
        big.append("```\n\n| K | V |\n|---|---|\n");
        for (int i = 0; i < 20; i++) big.append("| k").append(i).append(" | ").append("v".repeat(25)).append(" |\n");
        List<String> chunks = NativeMarkdownListHelper.splitChunks(big.toString(), 600);
        check(chunks.size() >= 2, "splitChunks splits large document into multiple chunks");
        for (String ch : chunks) {
            int fenceCount = 0;
            for (String ln : MarkdownLineRules.splitLines(ch)) {
                if (MarkdownLineRules.matchFence(ln) != null) fenceCount++;
            }
            check(fenceCount % 2 == 0, "splitChunks never leaves an unclosed code fence inside a chunk");
        }
        check("sec".equals(NativeMarkdownListHelper.slugify("")), "slugify empty falls back to sec");
    }
}
