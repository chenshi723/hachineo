package ha.chi.neo.ui.model;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

/**
 * Tier-1 纯 JVM 契约测试：WhatsNewDoc JSON/Markdown 解析器、外层优先行内跨度与全量 78 份 assets/whatsnew 语料回归。
 */
public final class WhatsNewDocTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testParseJsonAndVersionNormalization();
        testBlockKinds();
        testInlineNestedOrderingAndEscapes();
        testFullWhatsNewAssetsCorpus();
        System.out.println("PASS WhatsNewDocTest (" + passed + " assertions)");
    }

    private static void testParseJsonAndVersionNormalization() {
        check("0.2.16".equals(WhatsNewDoc.normalizeVersion("v0.2.16")), "strip lowercase v");
        check("0.2.16".equals(WhatsNewDoc.normalizeVersion(" V0.2.16 ")), "strip uppercase V + trim");
        check("1.0.0".equals(WhatsNewDoc.normalizeVersion("1.0.0")), "keep bare version");
        check("".equals(WhatsNewDoc.normalizeVersion(null)), "null version -> empty");

        check(WhatsNewDoc.parseJson(null).isEmpty(), "null json -> empty");
        check(WhatsNewDoc.parseJson("").isEmpty(), "empty json -> empty");
        check(WhatsNewDoc.parseJson("not-json").isEmpty(), "malformed json -> empty");
        check(WhatsNewDoc.parseJson("[{\"v\":\"0.2.16\",\"md\":\"   \"}]").isEmpty(), "blank md skipped");

        String raw = "[{\"v\":\"v0.2.16\",\"md\":\"摘要段落\\n\\n## 章节\\n- 条目一\"},"
            + "{\"v\":\"0.2.15\",\"md\":\"旧版说明\"}]";
        List<WhatsNewDoc.Release> rels = WhatsNewDoc.parseJson(raw);
        check(rels.size() == 2, "two releases parsed");
        check("0.2.16".equals(rels.get(0).version()), "first version normalized");
        check(rels.get(0).blocks().size() == 3, "first release has 3 blocks");
        check("0.2.15".equals(rels.get(1).version()), "second version kept");
        check(rels.get(1).blocks().size() == 1, "second release has 1 block");
    }

    private static void testBlockKinds() {
        String md = "\uFEFF首段摘要\n第二行续接\n\n"
            + "## 二级标题 ##\n\n"
            + "- 无序首项\n  缩进续行\n"
            + "  - 嵌套子项\n"
            + "1. 有序项\n\n"
            + "> 引用第一行\n> 引用第二行\n\n"
            + "```java\nint x = 1;\n```\n\n"
            + "---\n";
        List<WhatsNewDoc.Block> blocks = WhatsNewDoc.parseMarkdown(md);
        check(blocks.size() == 8, "8 blocks parsed, got " + blocks.size());

        check(blocks.get(0).kind() == WhatsNewDoc.Kind.PARAGRAPH, "block 0 is PARAGRAPH");
        check("首段摘要第二行续接".equals(blocks.get(0).text()), "CJK paragraph join without extra space");

        check(blocks.get(1).kind() == WhatsNewDoc.Kind.HEADING && blocks.get(1).level() == 2, "block 1 is H2");
        check("二级标题".equals(blocks.get(1).text()), "trailing # stripped from heading");

        check(blocks.get(2).kind() == WhatsNewDoc.Kind.BULLET && blocks.get(2).indent() == 0, "block 2 is level-0 bullet");
        check("无序首项缩进续行".equals(blocks.get(2).text()), "bullet continuation joined");

        check(blocks.get(3).kind() == WhatsNewDoc.Kind.BULLET && blocks.get(3).indent() == 1, "block 3 is nested bullet");
        check(blocks.get(4).kind() == WhatsNewDoc.Kind.ORDERED && "1.".equals(blocks.get(4).marker()), "block 4 is ordered");
        check(blocks.get(5).kind() == WhatsNewDoc.Kind.QUOTE && blocks.get(5).text().contains("\n"), "block 5 is multiline quote");
        check(blocks.get(6).kind() == WhatsNewDoc.Kind.CODE && "java".equals(blocks.get(6).lang())
            && "int x = 1;".equals(blocks.get(6).text()), "block 6 is fenced code");
        check(blocks.get(7).kind() == WhatsNewDoc.Kind.DIVIDER, "block 7 is divider");
    }

    private static void testInlineNestedOrderingAndEscapes() {
        // 关键：加粗嵌套行内代码时，外层 bold 跨度必须排在内层 code 之前，避免 RichTextFormatter 覆盖等宽字体
        WhatsNewDoc.ParsedInline nested = WhatsNewDoc.parseInline(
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
        check(nested.spans().get(0).start() == 0 && nested.spans().get(0).end() == "13 个无环 ui/* 子包与 .invalid 沙箱".length(),
            "outer bold span covers full bold segment");

        WhatsNewDoc.ParsedInline mixed = WhatsNewDoc.parseInline(
            "见 [文档](https://example.com/a(1))、*斜体*、***粗斜***、~~删除~~、`` `tick` `` 与 \\*字面\\*");
        check(mixed.text().contains("文档") && mixed.text().contains("`tick`") && mixed.text().contains("*字面*"),
            "double-backtick code and backslash escapes work");
        check(mixed.spans().stream().anyMatch(s -> "link".equals(s.kind()) && "https://example.com/a(1)".equals(s.arg())),
            "balanced paren URL link parsed");
        check(mixed.spans().stream().anyMatch(s -> "italic".equals(s.kind())), "italic parsed");
        check(mixed.spans().stream().anyMatch(s -> "bold_italic".equals(s.kind())), "bold_italic parsed");
        check(mixed.spans().stream().anyMatch(s -> "strike".equals(s.kind())), "strike parsed");

        WhatsNewDoc.ParsedInline unclosed = WhatsNewDoc.parseInline("a * b and **unclosed and `tick");
        check("a * b and **unclosed and `tick".equals(unclosed.text()) && unclosed.spans().isEmpty(),
            "unclosed delimiters degrade gracefully to plain text");
    }

    private static void testFullWhatsNewAssetsCorpus() throws Exception {
        String rootProp = System.getProperty("repo.root", ".");
        Path dir = Paths.get(rootProp, "android", "assets", "whatsnew");
        check(Files.isDirectory(dir), "whatsnew assets dir exists: " + dir);

        List<Path> mdFiles;
        try (Stream<Path> s = Files.list(dir)) {
            mdFiles = s.filter(p -> p.getFileName().toString().endsWith(".md")).sorted().toList();
        }
        check(mdFiles.size() >= 20, "found whatsnew md corpus (" + mdFiles.size() + " files)");

        for (Path p : mdFiles) {
            String name = p.getFileName().toString();
            String md = Files.readString(p, StandardCharsets.UTF_8);
            List<WhatsNewDoc.Block> blocks = WhatsNewDoc.parseMarkdown(md);
            check(!blocks.isEmpty(), name + ": parsed non-empty blocks");
            for (WhatsNewDoc.Block b : blocks) {
                if (b.kind() != WhatsNewDoc.Kind.CODE) {
                    check(!b.text().startsWith("## "), name + ": no raw ## left in " + b.kind());
                    check(!b.text().contains("**"), name + ": no unparsed ** left in " + b.text());
                    check(!b.text().contains("`"), name + ": no unparsed backtick left in " + b.text());
                }
                int len = b.text().length();
                for (InlineSpan sp : b.spans()) {
                    check(sp.start() >= 0 && sp.end() > sp.start() && sp.end() <= len,
                        name + ": valid span bounds [" + sp.start() + "," + sp.end() + ") in len=" + len);
                }
            }
        }
    }
}
