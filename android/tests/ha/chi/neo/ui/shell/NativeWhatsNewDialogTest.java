package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MarkdownLineRules;
import ha.chi.neo.ui.model.WhatsNewDoc;
import ha.chi.neo.ui.theme.OklchMonet;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.NativeMarkdownListHelper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

/**
 * Tier-2 回归测试：NativeWhatsNewDialog 全 10 套皮肤 + 多壁纸色 WCAG AA 对比度、MainActivity 接线与 9 语言词典契约。
 */
public final class NativeWhatsNewDialogTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkAa(int fg, int bg, String label) {
        double ratio = ThemeTokens.contrastRatio(fg, bg);
        if (Double.isNaN(ratio) || ratio < 4.5) {
            throw new AssertionError("FAIL AA (<4.5): " + label + " ratio=" + ratio
                + " fg=" + ThemeTokens.toLowerHex(fg) + " bg=" + ThemeTokens.toLowerHex(bg));
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testCardLeadAndPillContrastAcrossAllSkins();
        testMainActivityDelegatesToNativeDialog();
        testI18nDictsContainWhatsNewKeys();
        testR131MarkdownLineRulesAndSameSampleParity();
        System.out.println("PASS NativeWhatsNewDialogTest (" + passed + " assertions)");
    }

    private static void testCardLeadAndPillContrastAcrossAllSkins() {
        String[] seeds = { "#4285f4", "#d9622b", "#2e7d32", "#eab308", "#9333ea", "#777777" };
        for (String skin : ThemePalettes.WEB_SKINS) {
            String[] wallSeeds = "shise".equals(skin) ? seeds : new String[] { OklchMonet.DEFAULT_SEED };
            for (String seed : wallSeeds) {
                for (boolean dark : new boolean[] { false, true }) {
                    ThemeTokens t = ThemePalettes.forWebSkin(skin, seed, dark, 1.0f, false);
                    int cardBg = NativeWhatsNewDialog.resolveCardBgColor(t, dark);
                    int leadBg = NativeWhatsNewDialog.resolveLeadBgColor(t, dark);
                    int pillFg = NativeWhatsNewDialog.resolvePillFgColor(t);
                    String tag = skin + "/" + (dark ? "dark" : "light") + "/" + seed;

                    check(cardBg != leadBg, tag + ": lead callout bg differs from card bg");
                    checkAa(t.fg, cardBg, tag + " fg on cardBg");
                    checkAa(t.fgSub, cardBg, tag + " fgSub on cardBg");
                    checkAa(t.fg, leadBg, tag + " fg on leadBg");
                    checkAa(pillFg, t.accentSoft, tag + " pillFg on accentSoft");
                    checkAa(t.onAccent, t.accentBtn, tag + " okBtn onAccent on accentBtn");
                }
            }
        }
        // null 防御分支
        check(NativeWhatsNewDialog.resolveCardBgColor(null, false) != 0, "null card bg light non-zero");
        check(NativeWhatsNewDialog.resolveLeadBgColor(null, true) != 0, "null lead bg dark non-zero");
        check(NativeWhatsNewDialog.resolvePillFgColor(null) != 0, "null pill fg non-zero");
    }

    private static void testMainActivityDelegatesToNativeDialog() throws Exception {
        String root = System.getProperty("repo.root", ".");
        String mainSrc = Files.readString(
            Paths.get(root, "android", "java", "ha", "chi", "neo", "MainActivity.java"),
            StandardCharsets.UTF_8);
        int idx = mainSrc.indexOf("void maybeShowWhatsNew()");
        check(idx > 0, "MainActivity defines maybeShowWhatsNew()");
        int end = mainSrc.indexOf("\n    }", idx);
        String body = mainSrc.substring(idx, end > idx ? end : Math.min(mainSrc.length(), idx + 800));
        check(body.contains("p0Shell.showWhatsNew("), "maybeShowWhatsNew delegates to p0Shell.showWhatsNew");
        check(!body.contains("AlertDialog.Builder"), "maybeShowWhatsNew no longer uses raw AlertDialog.Builder");

        // Audit 4 P1-6: NativeWhatsNewDialog must invoke onShown AFTER ThemeDialogHelper.showZeroAnim and catch BadTokenException
        String dlgSrc = Files.readString(
            Paths.get(root, "android", "java", "ha", "chi", "neo", "ui", "shell", "NativeWhatsNewDialog.java"),
            StandardCharsets.UTF_8);
        int showPos = dlgSrc.indexOf("ThemeDialogHelper.showZeroAnim(dialog);");
        int badTokPos = dlgSrc.indexOf("WindowManager.BadTokenException", showPos);
        int onShownPos = dlgSrc.indexOf("if (onShown != null) onShown.run();", showPos);
        check(showPos > 0 && badTokPos > showPos && onShownPos > badTokPos,
            "NativeWhatsNewDialog catches BadTokenException around showZeroAnim and calls onShown only after show succeeds");
    }

    private static void testI18nDictsContainWhatsNewKeys() throws Exception {
        String root = System.getProperty("repo.root", ".");
        Path i18nDir = Paths.get(root, "android", "assets", "i18n");
        List<Path> dicts;
        try (Stream<Path> s = Files.list(i18nDir)) {
            dicts = s.filter(p -> p.getFileName().toString().matches("java-.+\\.json")).sorted().toList();
        }
        check(dicts.size() == 9, "9 java-*.json dicts present");
        String[] requiredKeys = { "\"更新说明\"", "\"更新日志\"", "\"知道了\"", "\"关闭\"" };
        for (Path d : dicts) {
            String txt = Files.readString(d, StandardCharsets.UTF_8);
            for (String k : requiredKeys) {
                check(txt.contains(k + ":"), d.getFileName() + " contains key " + k);
            }
        }
    }

    private static void testR131MarkdownLineRulesAndSameSampleParity() throws Exception {
        // 1. Direct unit checks on shared MarkdownLineRules
        check("abc".equals(MarkdownLineRules.stripBom("\uFEFFabc")) && "".equals(MarkdownLineRules.stripBom(null)),
            "R-131: stripBom strips leading BOM and handles null");
        check(MarkdownLineRules.splitLines("\uFEFFa\r\nb\rc\n").length == 4,
            "R-131: splitLines handles BOM and CRLF/CR/LF");

        StringBuilder jb = new StringBuilder();
        MarkdownLineRules.appendJoined(jb, "中文首行");
        MarkdownLineRules.appendJoined(jb, "续行内容");
        MarkdownLineRules.appendJoined(jb, "ASCII");
        MarkdownLineRules.appendJoined(jb, "next");
        check("中文首行续行内容 ASCII next".equals(jb.toString()),
            "R-131: appendJoined omits space only between adjacent CJK chars");

        check("```".equals(MarkdownLineRules.matchFence("   ```java"))
                && "~~~~".equals(MarkdownLineRules.matchFence("~~~~sh"))
                && MarkdownLineRules.matchFence("    ```java") == null
                && MarkdownLineRules.matchFence("``no") == null,
            "R-131: matchFence enforces <=3 spaces and >=3 backticks/tildes");
        check("java".equals(MarkdownLineRules.fenceLang("  ```java  ", "```")), "R-131: fenceLang trims language");
        check(MarkdownLineRules.isClosingFence("  ```` ", "```")
                && !MarkdownLineRules.isClosingFence("```", "````")
                && !MarkdownLineRules.isClosingFence("``` trailing", "```")
                && !MarkdownLineRules.isClosingFence("~~~", "```"),
            "R-131: isClosingFence enforces matching char, >=length, and whitespace-only tail");

        check(MarkdownLineRules.isHorizontalRule("---") && MarkdownLineRules.isHorizontalRule("* * *")
                && MarkdownLineRules.isHorizontalRule("___\t_")
                && !MarkdownLineRules.isHorizontalRule("--")
                && !MarkdownLineRules.isHorizontalRule("---a"),
            "R-131: isHorizontalRule matches CommonMark HR");

        check(MarkdownLineRules.headingLevel("# H1") == 1
                && MarkdownLineRules.headingLevel("   ######\tH6") == 6
                && MarkdownLineRules.headingLevel("####### Seven") == 0
                && MarkdownLineRules.headingLevel("    # FourSpaces") == 0
                && MarkdownLineRules.headingLevel("#NoSpace") == 0,
            "R-131: headingLevel enforces 1..6 # with space/tab and <=3 leading spaces");
        check("标题".equals(MarkdownLineRules.stripHeadingText("## 标题 ##", 2))
                && "标题".equals(MarkdownLineRules.stripHeadingText("## 标题\t###", 2))
                && "C#".equals(MarkdownLineRules.stripHeadingText("## C#", 2)),
            "R-131: stripHeadingText removes closing # after space/tab while keeping C#");

        check(MarkdownLineRules.isQuoteLine("  > quote") && !MarkdownLineRules.isQuoteLine("    > indent")
                && "quote".equals(MarkdownLineRules.stripQuotePrefix(" > quote"))
                && "no-space".equals(MarkdownLineRules.stripQuotePrefix(">no-space")),
            "R-131: quote detection and single-space prefix strip");

        MarkdownLineRules.ListLine ul = MarkdownLineRules.matchListItem("  - [x] keep-raw");
        MarkdownLineRules.ListLine ol = MarkdownLineRules.matchListItem("\t\t\t12) ordered");
        check(ul != null && !ul.ordered() && ul.indent() == 1 && "•".equals(ul.marker())
                && "[x] keep-raw".equals(ul.content()),
            "R-131: matchListItem parses unordered bullet without swallowing GFM task syntax");
        check(ol != null && ol.ordered() && ol.indent() == 4 && "12.".equals(ol.marker())
                && "ordered".equals(ol.content()),
            "R-131: matchListItem parses ordered list and caps indent at 4");
        check(MarkdownLineRules.isBaseListContinuation("  continued line")
                && !MarkdownLineRules.isBaseListContinuation("")
                && !MarkdownLineRules.isBaseListContinuation("- next")
                && !MarkdownLineRules.isBaseListContinuation("# heading")
                && !MarkdownLineRules.isBaseListContinuation("```")
                && !MarkdownLineRules.isBaseListContinuation("> quote")
                && !MarkdownLineRules.isBaseListContinuation("---"),
            "R-131: isBaseListContinuation rejects blank and block-start lines");

        // 2. Same-sample parity between WhatsNewDoc and NativeMarkdownListHelper on shared Markdown subset
        String sharedSample = "\uFEFF第一段中文\n续行无多余空格\n\n"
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
        List<WhatsNewDoc.Block> wnBlocks = WhatsNewDoc.parseMarkdown(sharedSample);
        List<NativeMarkdownListHelper.MdBlock> mdBlocks = NativeMarkdownListHelper.parseBlocks(sharedSample);
        check(wnBlocks.size() == 11 && mdBlocks.size() == wnBlocks.size(),
            "R-131: same-sample shared Markdown yields identical block count (" + wnBlocks.size() + " vs " + mdBlocks.size() + ")");
        for (int i = 0; i < wnBlocks.size(); i++) {
            WhatsNewDoc.Block wb = wnBlocks.get(i);
            NativeMarkdownListHelper.MdBlock mb = mdBlocks.get(i);
            check(wb.kind().name().equals(mb.kind().name()),
                "R-131: block " + i + " kind matches (" + wb.kind() + " vs " + mb.kind() + ")");
            check(wb.level() == mb.level(), "R-131: block " + i + " level matches");
            check(wb.indent() == mb.indent(), "R-131: block " + i + " indent matches");
            check(wb.marker().equals(mb.marker()), "R-131: block " + i + " marker matches");
            check(wb.text().equals(mb.text()),
                "R-131: block " + i + " text matches (" + wb.text() + " vs " + mb.text() + ")");
            check(wb.spans().equals(mb.spans()), "R-131: block " + i + " inline spans match");
            if (wb.kind() == WhatsNewDoc.Kind.CODE) {
                check(wb.lang().equals(mb.meta()),
                    "R-131: block " + i + " code lang matches (" + wb.lang() + " vs " + mb.meta() + ")");
            }
        }
        check(wnBlocks.get(8).text().contains("```nested```"),
            "R-131: 4-backtick fence preserves inner 3-backtick line in both parsers");

        // 3. Host-specific differences preserved: GFM table, task checkboxes, callouts, details, images, slugs, 24KiB chunking
        String hostRichMd = "## 重复标题\n\n## 重复标题\n\n"
            + "| 名称 | 说明 |\n| :--- | ---: |\n| A\\|B | 值1 |\n\n"
            + "- [ ] 未完成\n- [x] 已完成\n\n"
            + "> [!TIP]\n> 提示正文\n\n"
            + "<details open><summary>展开细节</summary>\n内部段落\n</details>\n\n"
            + "![架构图](https://example.com/arch.png \"title\")\n";
        List<NativeMarkdownListHelper.MdBlock> rich = NativeMarkdownListHelper.parseBlocks(hostRichMd);
        check(rich.get(0).kind() == NativeMarkdownListHelper.BlockKind.HEADING
                && "重复标题".equals(rich.get(0).meta()) && "重复标题-2".equals(rich.get(1).meta()),
            "R-131: NativeMarkdownListHelper preserves deduplicated CJK heading slugs");
        check(rich.get(2).kind() == NativeMarkdownListHelper.BlockKind.TABLE && rich.get(2).table() != null
                && List.of("名称", "说明").equals(rich.get(2).table().headers())
                && List.of("left", "right").equals(rich.get(2).table().alignments())
                && "A|B".equals(rich.get(2).table().rows().get(0).get(0)),
            "R-131: NativeMarkdownListHelper preserves GFM table, aligns, and escaped pipes");
        check(rich.get(3).kind() == NativeMarkdownListHelper.BlockKind.TASK && !rich.get(3).flag()
                && "未完成".equals(rich.get(3).text())
                && rich.get(4).kind() == NativeMarkdownListHelper.BlockKind.TASK && rich.get(4).flag()
                && "已完成".equals(rich.get(4).text()),
            "R-131: NativeMarkdownListHelper preserves GFM task checkboxes");
        check(rich.get(5).kind() == NativeMarkdownListHelper.BlockKind.CALLOUT && "TIP".equals(rich.get(5).meta())
                && "提示正文".equals(rich.get(5).text()),
            "R-131: NativeMarkdownListHelper preserves GitHub callout");
        check(rich.get(6).kind() == NativeMarkdownListHelper.BlockKind.DETAILS && rich.get(6).flag()
                && "展开细节".equals(rich.get(6).meta()) && rich.get(6).children().size() == 1,
            "R-131: NativeMarkdownListHelper preserves <details> collapsible block");
        check(rich.get(7).kind() == NativeMarkdownListHelper.BlockKind.IMAGE
                && "架构图".equals(rich.get(7).text()) && "https://example.com/arch.png".equals(rich.get(7).meta()),
            "R-131: NativeMarkdownListHelper preserves image block");

        // WhatsNewDoc intentionally does NOT turn `- [x]` into TASK or pipe rows into TABLE
        List<WhatsNewDoc.Block> wnRich = WhatsNewDoc.parseMarkdown("- [x] 保持普通列表\n\n| A | B |\n|---|---|\n| 1 | 2 |\n");
        check(wnRich.get(0).kind() == WhatsNewDoc.Kind.BULLET && "[x] 保持普通列表".equals(wnRich.get(0).text())
                && wnRich.get(1).kind() == WhatsNewDoc.Kind.PARAGRAPH,
            "R-131: WhatsNewDoc preserves non-task bullet and non-table host semantics");

        // 24KiB chunking never splits inside fenced code or GFM table
        StringBuilder big = new StringBuilder();
        big.append("# Sec 1\n\n").append("a".repeat(600)).append("\n\n");
        big.append("```txt\n");
        for (int i = 0; i < 40; i++) big.append("code-line-").append(i).append("-").append("x".repeat(20)).append('\n');
        big.append("```\n\n| K | V |\n|---|---|\n");
        for (int i = 0; i < 20; i++) big.append("| k").append(i).append(" | ").append("v".repeat(25)).append(" |\n");
        List<String> chunks = NativeMarkdownListHelper.splitChunks(big.toString(), 600);
        check(chunks.size() >= 2, "R-131: splitChunks splits large document into multiple chunks");
        for (String ch : chunks) {
            int fenceCount = 0;
            for (String ln : MarkdownLineRules.splitLines(ch)) {
                if (MarkdownLineRules.matchFence(ln) != null) fenceCount++;
            }
            check(fenceCount % 2 == 0, "R-131: splitChunks never leaves an unclosed code fence inside a chunk");
        }

        // 4. NativeWhatsNewBlocksHelper keeps its own host renderer (all 7 WhatsNewDoc.Kind branches, no NativeMarkdownListHelper coupling)
        String root = System.getProperty("repo.root", ".");
        String helperSrc = Files.readString(
            Paths.get(root, "android", "java", "ha", "chi", "neo", "ui", "shell", "NativeWhatsNewBlocksHelper.java"),
            StandardCharsets.UTF_8);
        check(!helperSrc.contains("NativeMarkdownListHelper"),
            "R-131: NativeWhatsNewBlocksHelper keeps its own host renderer separate from NativeMarkdownListHelper");
        for (WhatsNewDoc.Kind k : WhatsNewDoc.Kind.values()) {
            check(helperSrc.contains(k.name()),
                "R-131: NativeWhatsNewBlocksHelper handles WhatsNewDoc.Kind." + k.name());
        }
        check(helperSrc.contains("resolveLeadBgColor") && helperSrc.contains("buildVersionPill"),
            "R-131: NativeWhatsNewBlocksHelper preserves dialog lead-card and version-pill host styling");
    }
}
