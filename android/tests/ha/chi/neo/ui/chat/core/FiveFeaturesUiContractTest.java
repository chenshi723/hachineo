package ha.chi.neo.ui.chat.core;

import ha.chi.neo.ui.chat.blocks.MsgFooterBinder;
import ha.chi.neo.ui.composer.ComposerQuoteBar;
import ha.chi.neo.ui.model.AgMarkBlock;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.MermaidDiagram;
import ha.chi.neo.ui.model.MessageQuoteAnchor;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.MsgProseBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UserBubbleClusterBlock;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.shell.MermaidPreviewDialog;
import ha.chi.neo.ui.shell.MessageQuoteDialog;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.ChatScrollbarOverlay;
import ha.chi.neo.ui.widgets.MermaidCanvasView;

import java.util.List;

/**
 * Tier-2 契约回归：划词引用格式化、助手底栏分叉显隐规则、Mermaid 闭合态视图类型切换、
 * 仿 ChatGPT 划词弹窗正文过滤与自适应布局、以及右侧隐现胶囊滚动条几何/配色契约。
 */
public final class FiveFeaturesUiContractTest {
    public static void main(String[] args) {
        testQuoteFormatting();
        testFooterForkVisibility();
        testMermaidViewTypeRouting();
        testQuoteDialogContracts();
        testQuoteAnchorLocalization();
        testScrollbarOverlayContracts();
        testMermaidPreviewContracts();
        testCapabilitiesDirContract();
        System.out.println("PASS FiveFeaturesUiContractTest");
    }

    private static void testQuoteFormatting() {
        check("> 第一行\n> 第二行\n\n帮我改这里".equals(
            ComposerQuoteBar.formatQuotedSend("第一行\r\n第二行", "帮我改这里")
        ), "multiline quote + body");
        check("> 仅引用".equals(
            ComposerQuoteBar.formatQuotedSend("  仅引用  ", "   ")
        ), "quote only without body");
        check("普通提问".equals(
            ComposerQuoteBar.formatQuotedSend("   ", "普通提问")
        ), "empty quote preserves typed text");
        String longQuote = "a".repeat(5000);
        check(ComposerQuoteBar.sanitizeQuote(longQuote).length() == 4000, "quote clamped to 4000 chars");
    }

    private static void testFooterForkVisibility() {
        MsgFooterBlock assistantDone = new MsgFooterBlock("f1", "m1", "assistant", "hello", "", false);
        MsgFooterBlock assistantStreaming = new MsgFooterBlock("f2", "m2", "assistant", "hello", "", true);
        MsgFooterBlock userDone = new MsgFooterBlock("f3", "m3", "user", "hi", "", false);
        MsgFooterBlock systemDone = new MsgFooterBlock("f4", "m4", "system", "sys", "", false);

        check(MsgFooterBinder.canFork(assistantDone), "settled assistant can fork");
        check(!MsgFooterBinder.canFork(assistantStreaming), "streaming assistant cannot fork");
        check(!MsgFooterBinder.canFork(userDone), "user message footer must not show fork");
        check(!MsgFooterBinder.canFork(systemDone), "system message footer must not show fork");
        check(!MsgFooterBinder.canFork(null), "null block cannot fork");
    }

    private static void testMermaidViewTypeRouting() {
        CodeBlock closedMermaid = new CodeBlock("c1", "m1", "assistant", "mermaid", "flowchart TD\nA-->B", List.of(), true, 2, false);
        CodeBlock streamingMermaid = new CodeBlock("c2", "m1", "assistant", "mermaid", "flowchart TD\nA-->", List.of(), false, 2, false);
        CodeBlock closedJava = new CodeBlock("c3", "m1", "assistant", "java", "int x = 1;", List.of(), true, 1, false);

        check(ChatViewTypes.viewTypeFor(closedMermaid) == ChatViewTypes.VT_MERMAID, "closed mermaid -> VT_MERMAID");
        check(ChatViewTypes.viewTypeFor(streamingMermaid) == ChatViewTypes.VT_CODE, "streaming mermaid stays VT_CODE");
        check(ChatViewTypes.viewTypeFor(closedJava) == ChatViewTypes.VT_CODE, "regular code stays VT_CODE");
        check("mermaid".equals(ChatViewTypes.typeLabel(ChatViewTypes.VT_MERMAID)), "mermaid label");
    }

    private static void testQuoteDialogContracts() {
        List<UiBlock> mixed = List.of(
            new MsgHeaderBlock("h1", "m1", "assistant", "AI", "12:00", false),
            new ToolGroupBlock("tg1", "m1", "assistant", "thinking", "思考 · 1 个步骤", "done", false,
                List.of(new ToolEntry("e1", "thought", "thinking", "思考内容", "", "", "done"))),
            new ToolStepRowBlock("sr1", "m1", "assistant", "tg1", "e1", false, "", false,
                List.of(new ToolEntry("e1", "tool", "read_file", "read a.java", "", "ok", "done")), 0, true, true, List.of()),
            new PermCardBlock("pc1", "m1", "assistant", "p1", "ask_question", "询问问题", "det", "allow", true),
            new AgMarkBlock("ag1", "m1", "assistant", "research", "done", "研究完成"),
            new ParagraphBlock("p1", "m1", "assistant", "body", 0, 0, "", false, "真正的回复第一段", List.of()),
            new ParagraphBlock("p2", "m1", "assistant", "body", 0, 0, "", false, "真正的回复第二段", List.of()),
            new DividerBlock("d1", "m1", "assistant"),
            new MsgFooterBlock("f1", "m1", "assistant", "raw", "", false)
        );
        String collected = MessageQuoteDialog.collectMessageText(mixed, "m1");
        check("真正的回复第一段\n\n真正的回复第二段".equals(collected),
            "collectMessageText skips thinking/tool/perm/ag_mark noise when prose exists: " + collected);

        List<UiBlock> toolOnly = List.of(
            new ToolGroupBlock("tg2", "m2", "assistant", "tool", "读取了 2 个文件", "done", false,
                List.of(new ToolEntry("e2", "tool", "read_file", "a.java", "", "ok", "done")))
        );
        String fallback = MessageQuoteDialog.collectMessageText(toolOnly, "m2");
        check(!fallback.isEmpty(), "collectMessageText falls back when message has only tool blocks");

        check(MessageQuoteDialog.countSelectedChars("你好世界", 0, 4) == 4, "countSelectedChars normal");
        check(MessageQuoteDialog.countSelectedChars("你好世界", 4, 1) == 3, "countSelectedChars reversed range");
        check(MessageQuoteDialog.countSelectedChars("   \n ", 0, 5) == 0, "countSelectedChars whitespace only -> 0");
        check(MessageQuoteDialog.countSelectedChars("abc", -1, 2) == 0, "countSelectedChars negative sentinel -> 0");
        check(MessageQuoteDialog.countSelectedChars("abc", 0, 99) == 3, "countSelectedChars clamped upper bound");
        check(MessageQuoteDialog.countSelectedChars("abc", 2, 2) == 0, "countSelectedChars collapsed caret -> 0");

        check(MessageQuoteDialog.useBottomSheetLayout(1080, 3.0f), "360dp phone uses bottom sheet");
        check(!MessageQuoteDialog.useBottomSheetLayout(2560, 2.5f), "1024dp tablet uses floating card");
        int tabletMaxH = MessageQuoteDialog.computeMaxScrollBodyHeightPx(1600, 2.0f, false);
        check(tabletMaxH > 0 && tabletMaxH <= Math.round(1600 * 0.52f), "tablet scroll body capped around 52% screen height");
        int phoneMaxH = MessageQuoteDialog.computeMaxScrollBodyHeightPx(2400, 3.0f, true);
        check(phoneMaxH > 0 && phoneMaxH <= Math.round(2400 * 0.56f), "phone scroll body capped around 56% screen height");
    }

    private static void testQuoteAnchorLocalization() {
        // 1. 多段消息：长按中间段落、列表项与代码块
        List<UiBlock> blocks = List.of(
            new MsgHeaderBlock("h1", "m1", "assistant", "AI", "12:00", false),
            new ToolGroupBlock("tg1", "m1", "assistant", "thinking", "思考步骤", "done", false,
                List.of(new ToolEntry("e1", "thought", "thinking", "草稿", "", "", "done"))),
            new ParagraphBlock("p1", "m1", "assistant", "body", 0, 0, "", false, "第一段开头介绍", List.of()),
            new ParagraphBlock("p2", "m1", "assistant", "list", 0, 0, "1.", false, "第二段列表内容", List.of()),
            new CodeBlock("c1", "m1", "assistant", "java", "int answer = 42;", List.of(), true, 1, false),
            new ParagraphBlock("p3", "m1", "assistant", "body", 0, 0, "", false, "最后一段总结", List.of())
        );

        MessageQuoteAnchor.Target hitList = MessageQuoteDialog.resolveAnchor(blocks, "m1", "p2", 5);
        check(hitList.hasAnchor(), "list block anchor hits");
        check("1. 第二段列表内容".equals(hitList.text().substring(hitList.selStart(), hitList.selEnd())),
            "list block selects exact paragraph: " + hitList.text().substring(hitList.selStart(), hitList.selEnd()));

        MessageQuoteAnchor.Target hitCode = MessageQuoteDialog.resolveAnchor(blocks, "m1", "c1", -1);
        check(hitCode.hasAnchor() && "[java]\nint answer = 42;".equals(hitCode.text().substring(hitCode.selStart(), hitCode.selEnd())),
            "code block long-press selects whole code block");

        MessageQuoteAnchor.Target hitNoise = MessageQuoteDialog.resolveAnchor(blocks, "m1", "tg1", -1);
        check(!hitNoise.hasAnchor() && hitNoise.text().contains("第一段开头介绍"),
            "filtered tool noise degrades cleanly to no anchor");

        MessageQuoteAnchor.Target noAnchor = MessageQuoteDialog.resolveAnchor(blocks, "m1", "", -1);
        check(!noAnchor.hasAnchor(), "empty anchor block yields no pre-selection");

        // 2. MsgProseBlock 多自然段：精准定位触点所在自然段 + 行尾换行符左吸附 + 负偏移安全兜底第一段
        String proseText = "  第一自然段内容\n\n第二自然段在这里\r\n第三自然段结尾  ";
        List<UiBlock> proseBlocks = List.of(new MsgProseBlock("mp1", "m2", "assistant", proseText, List.of()));
        int secondIdx = proseText.indexOf("在这里");
        MessageQuoteAnchor.Target hitSecond = MessageQuoteAnchor.resolve(proseBlocks, "m2", "mp1", secondIdx);
        check(hitSecond.hasAnchor() && "第二自然段在这里".equals(hitSecond.text().substring(hitSecond.selStart(), hitSecond.selEnd())),
            "msg_prose mid-paragraph offset selects exact second paragraph");

        int lineEndNl = proseText.indexOf('\n');
        MessageQuoteAnchor.Target hitLineEnd = MessageQuoteAnchor.resolve(proseBlocks, "m2", "mp1", lineEndNl);
        check(hitLineEnd.hasAnchor() && "第一自然段内容".equals(hitLineEnd.text().substring(hitLineEnd.selStart(), hitLineEnd.selEnd())),
            "touch on trailing newline snaps left to pressed paragraph");

        MessageQuoteAnchor.Target proseNeg = MessageQuoteAnchor.resolve(proseBlocks, "m2", "mp1", -1);
        check(proseNeg.hasAnchor() && "第一自然段内容".equals(proseNeg.text().substring(proseNeg.selStart(), proseNeg.selEnd())),
            "msg_prose negative offset falls back to first paragraph instead of selecting all");

        // 3. UserBubbleClusterBlock 多子段气泡：精准选中长按的那一子段
        UserBubbleClusterBlock cluster = new UserBubbleClusterBlock("uc1", "m3", "user", List.of(
            new ParagraphBlock("u1", "m3", "user", "body", 0, 0, "", false, "用户第一段", List.of()),
            new ParagraphBlock("u2", "m3", "user", "body", 0, 0, "", false, "用户第二段重点", List.of()),
            new ParagraphBlock("u3", "m3", "user", "body", 0, 0, "", false, "用户第三段", List.of())
        ));
        int secondClusterOff = "用户第一段\n".length() + 2;
        MessageQuoteAnchor.Target hitCluster = MessageQuoteAnchor.resolve(List.of(cluster), "m3", "uc1", secondClusterOff);
        check(hitCluster.hasAnchor() && "用户第二段重点".equals(hitCluster.text().substring(hitCluster.selStart(), hitCluster.selEnd())),
            "user cluster selects exact pressed sub-paragraph");

        // 4. 自动滚动位置几何契约
        check(MessageQuoteAnchor.computeScrollY(20, 100, 600, 400, 20) == 0, "short content stays at top");
        check(MessageQuoteAnchor.computeScrollY(20, 100, 600, 2000, 20) == 0, "first paragraph stays at top");
        check(MessageQuoteAnchor.computeScrollY(800, 920, 600, 2000, 20) == 680, "mid paragraph lands ~20% from top");
        check(MessageQuoteAnchor.computeScrollY(800, 1600, 600, 2000, 20) == 780, "tall paragraph keeps start visible");
        check(MessageQuoteAnchor.computeScrollY(1850, 1980, 600, 2000, 20) == 1400, "last paragraph clamps to maxScroll");
    }

    private static void testScrollbarOverlayContracts() {
        ChatScrollbarOverlay.ThumbGeometry hidden = ChatScrollbarOverlay.computeThumbGeometry(
            1000, 995, 0, 24f, 924f, 72f, 0.45f, 24);
        check(!hidden.visible(), "scrollbar stays hidden when excess <= minExcessPx");

        ChatScrollbarOverlay.ThumbGeometry top = ChatScrollbarOverlay.computeThumbGeometry(
            10000, 1000, 0, 20f, 1020f, 72f, 0.45f, 24);
        check(top.visible() && Math.abs(top.topPx() - 20f) < 0.01f && Math.abs(top.heightPx() - 100f) < 0.01f,
            "scrollbar top thumb geometry exact");

        ChatScrollbarOverlay.ThumbGeometry minClamped = ChatScrollbarOverlay.computeThumbGeometry(
            100000, 500, 99500, 20f, 1020f, 72f, 0.45f, 24);
        check(minClamped.visible()
                && Math.abs(minClamped.heightPx() - 72f) < 0.01f
                && Math.abs(minClamped.topPx() - (1020f - 72f)) < 0.01f,
            "scrollbar enforces min thumb height and exact bottom alignment");

        ChatScrollbarOverlay.ThumbGeometry maxClamped = ChatScrollbarOverlay.computeThumbGeometry(
            1200, 1000, 100, 0f, 1000f, 72f, 0.45f, 24);
        check(maxClamped.visible() && Math.abs(maxClamped.heightPx() - 450f) < 0.01f
                && Math.abs(maxClamped.fraction() - 0.5f) < 0.01f,
            "scrollbar clamps huge thumb to 45% of track and maps midpoint cleanly");

        check(Math.abs(ChatScrollbarOverlay.mapTouchYToFraction(10f, 0f, 20f, 1020f, 100f) - 0f) < 0.001f,
            "scrub above top clamps to 0");
        check(Math.abs(ChatScrollbarOverlay.mapTouchYToFraction(520f, 50f, 20f, 1020f, 100f) - 0.5f) < 0.001f,
            "scrub mid-track maps to 0.5 respecting grabOffset");
        check(Math.abs(ChatScrollbarOverlay.mapTouchYToFraction(1200f, 50f, 20f, 1020f, 100f) - 1f) < 0.001f,
            "scrub past bottom clamps to 1");
        check(ChatScrollbarOverlay.mapFractionToAdapterPosition(0f, 50) == 0
                && ChatScrollbarOverlay.mapFractionToAdapterPosition(1f, 50) == 49
                && ChatScrollbarOverlay.mapFractionToAdapterPosition(0.5f, 51) == 25,
            "adapter position scrub mapping exact");

        for (String skin : new String[] { "zhuyue", "shise", "qiusuo", "native" }) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens tokens = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                int idle = ChatScrollbarOverlay.resolveIdleThumbColor(tokens, dark);
                int drag = ChatScrollbarOverlay.resolveDragThumbColor(tokens, dark);
                check((idle >>> 24) > 0 && (drag >>> 24) > (idle >>> 24),
                    "scrollbar idle/drag alpha distinct for skin=" + skin + " dark=" + dark);
            }
        }

        float[] bx = new float[2];
        ChatScrollbarOverlay.computeThumbHorizontalBounds(60, 12f, 9f, false, bx);
        check(Math.abs(bx[0] - 39f) < 0.01f && Math.abs(bx[1] - 51f) < 0.01f, "LTR thumb aligns right with inset");
        ChatScrollbarOverlay.computeThumbHorizontalBounds(60, 12f, 9f, true, bx);
        check(Math.abs(bx[0] - 9f) < 0.01f && Math.abs(bx[1] - 21f) < 0.01f, "RTL thumb mirrors left with inset");

        check(ChatPaginationController.shouldUnstickOnExternalScrub(true, 0.9f, 0.4f, true, true),
            "external scrub jump away from bottom unsticks even before layout updates scroll offset");
        check(ChatPaginationController.shouldUnstickOnExternalScrub(true, 0.95f, 0.88f, false, true),
            "external scrub upward unsticks immediately");
        check(!ChatPaginationController.shouldUnstickOnExternalScrub(true, 0.5f, 1.0f, true, false),
            "external scrub to bottom endpoint keeps stickToBottom");
        check(!ChatPaginationController.canAutoFollowOnCommit(false, true, 0),
            "external scrub suppresses live streaming auto-follow on commit");
        check(ChatPaginationController.canAutoFollowOnCommit(false, false, 0),
            "idle list allows live streaming auto-follow on commit");
    }

    private static void testMermaidPreviewContracts() {
        MermaidPreviewDialog.ModalBounds tablet = MermaidPreviewDialog.computeModalBounds(2560, 1600, 2.5f);
        check(tablet.wide(), "1024dp tablet uses wide canvas modal");
        check(tablet.widthPx() > tablet.heightPx(), "tablet mermaid modal stays wide landscape, never skinny portrait");
        check(tablet.widthPx() >= Math.round(2560 * 0.85f) && tablet.widthPx() <= 2560, "tablet width ~88%");
        check(tablet.heightPx() >= Math.round(1600 * 0.78f) && tablet.heightPx() <= 1600, "tablet height ~82%");

        MermaidPreviewDialog.ModalBounds phone = MermaidPreviewDialog.computeModalBounds(1080, 2400, 3.0f);
        check(!phone.wide(), "360dp phone uses compact canvas modal");
        check(phone.widthPx() > Math.round(1080 * 0.90f) && phone.widthPx() < 1080, "phone width ~96%");

        MermaidPreviewDialog.ModalBounds rotatedLand = MermaidPreviewDialog.computeDynamicModalBounds(2400, 1080, 120, 48, 3.0f);
        check(rotatedLand.wide() && rotatedLand.widthPx() > phone.widthPx(),
            "rotating phone to landscape expands modal to wide landscape canvas");
        check(!MermaidPreviewDialog.shouldShowMetaPill(Math.round(640f * 3.0f), 3.0f),
            "640dp foldable hides meta pill so header never crowds segmented switcher");
        check(MermaidPreviewDialog.shouldShowMetaPill(tablet.widthPx(), 2.5f),
            "1024dp tablet shows meta pill with generous header space");

        MermaidDiagram flow = MermaidDiagram.parse("flowchart LR\nA([开始]) --> B[处理]\nB --> C([结束])");
        check("3 节点 · 2 连线".equals(MermaidPreviewDialog.formatMetaSummary(flow)), "flowchart meta summary");
        MermaidDiagram seq = MermaidDiagram.parse("sequenceDiagram\nparticipant U as 你\nparticipant AI as 助手\nU->>AI: 提问");
        check("2 参与者 · 1 消息".equals(MermaidPreviewDialog.formatMetaSummary(seq)), "sequence meta summary");

        check(MermaidCanvasView.computeZoomPercent(0.85f, 0.85f) == 100, "fit scale reports 100%");
        check(MermaidCanvasView.computeZoomPercent(1.0625f, 0.85f) == 125, "1.25x zoom reports 125%");
        check(MermaidCanvasView.computeZoomPercent(0.68f, 0.85f) == 80, "0.8x zoom reports 80%");
        check(MermaidCanvasView.computeZoomPercent(0.01f, 1.0f) == 10, "min zoom percent clamped to 10");

        for (String skin : new String[] { "zhuyue", "shise", "qiusuo", "native" }) {
            for (boolean dark : new boolean[] { false, true }) {
                ThemeTokens tokens = ThemePalettes.forWebSkin(skin, "#4285f4", dark, 1.0f, false);
                int accent = MermaidCanvasView.resolveAccentColor(tokens);
                int stage = MermaidCanvasView.resolveStageBgColor(tokens, dark);
                check((accent >>> 24) == 0xFF && (stage >>> 24) == 0xFF,
                    "mermaid colors opaque for skin=" + skin + " dark=" + dark);
                if ("zhuyue".equals(skin)) {
                    check(accent == tokens.zyBlue, "zhuyue mermaid accent uses zyBlue");
                }
            }
        }
    }

    private static void testCapabilitiesDirContract() {
        check("/api/capabilities".equals(NativeActionClient.buildCapabilitiesPath("")),
            "empty dir keeps plain /api/capabilities path");
        check("/api/capabilities".equals(NativeActionClient.buildCapabilitiesPath(null)),
            "null dir keeps plain /api/capabilities path");
        check("/api/capabilities?dir=%2Fsdcard%2Fmy%20app".equals(
            NativeActionClient.buildCapabilitiesPath(" /sdcard/my app ")),
            "project dir appends UTF-8 percent-encoded dir query param");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }
}
