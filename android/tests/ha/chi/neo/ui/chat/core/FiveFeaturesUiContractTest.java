package ha.chi.neo.ui.chat.core;

import ha.chi.neo.ui.chat.blocks.MsgFooterBinder;
import ha.chi.neo.ui.chat.blocks.UserClusterHelper;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.composer.ComposerQuoteBar;
import ha.chi.neo.ui.model.AgMarkBlock;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.ImageBlock;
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
import ha.chi.neo.ui.model.UserImageGridBlock;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.shell.MermaidPreviewDialog;
import ha.chi.neo.ui.shell.MessageQuoteDialog;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.ChatScrollbarOverlay;
import ha.chi.neo.ui.widgets.MermaidCanvasView;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

/**
 * Tier-2 契约回归：划词引用格式化、消息底栏 4 键显隐规则、Mermaid 闭合态视图类型切换、
 * 仿 ChatGPT 划词弹窗正文过滤与自适应布局、以及右侧隐现胶囊滚动条几何/配色契约。
 */
public final class FiveFeaturesUiContractTest {
    public static void main(String[] args) throws Exception {
        testQuoteFormatting();
        testFooterActionsWithoutFork();
        testMermaidViewTypeRouting();
        testQuoteDialogContracts();
        testQuoteAnchorLocalization();
        testScrollbarOverlayContracts();
        testMermaidPreviewContracts();
        testCapabilitiesDirContract();
        testClusterJumpAndUnscrollableDragPagination();
        testR2DragExclusivityAndSlowCommitJump();
        testR3JumpLandingDragAndLightboxUiOffload();
        testLightboxStagingSymlinkAndUtf8Bounds();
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

    private static void testFooterActionsWithoutFork() {
        MsgFooterBlock assistantDone = new MsgFooterBlock("f1", "m1", "assistant", "", "hello", false);
        MsgFooterBlock assistantStreaming = new MsgFooterBlock("f2", "m2", "assistant", "", "hello", true);
        MsgFooterBlock userDone = new MsgFooterBlock("f3", "m3", "user", "", "hi", false);
        MsgFooterBlock systemDone = new MsgFooterBlock("f4", "m4", "system", "", "sys", false);

        MsgFooterBinder.FooterActions aDone = MsgFooterBinder.resolveFooterActions(assistantDone);
        check(aDone.visible() && aDone.showCopy() && aDone.showSecondary() && aDone.canBookmark() && aDone.canDelete(),
            "settled assistant shows 4 standard footer actions (copy/share/bookmark/delete)");
        MsgFooterBinder.FooterActions aStream = MsgFooterBinder.resolveFooterActions(assistantStreaming);
        check(aStream.visible() && aStream.showCopy() && !aStream.canDelete(),
            "streaming assistant hides delete");
        MsgFooterBinder.FooterActions uMasked = MsgFooterBinder.resolveFooterActions(
            userDone, BlockHostCallbacks.HIDE_COPY | BlockHostCallbacks.HIDE_RESEND | BlockHostCallbacks.HIDE_MARK | BlockHostCallbacks.HIDE_DEL);
        check(!uMasked.visible(), "fully masked user footer without meta collapses");
        MsgFooterBinder.FooterActions sDone = MsgFooterBinder.resolveFooterActions(systemDone);
        check(sDone.visible() && sDone.showCopy() && !sDone.canBookmark() && !sDone.canDelete(),
            "system footer hides bookmark and delete");
        check(!MsgFooterBinder.resolveFooterActions(null).visible(), "null footer collapses");
        boolean hasCanFork = false;
        for (var m : MsgFooterBinder.class.getDeclaredMethods()) {
            if ("canFork".equals(m.getName())) hasCanFork = true;
        }
        check(!hasCanFork, "MsgFooterBinder no longer exposes removed canFork");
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

        for (String skin : new String[] { "zhuyue", "shise", "qiusuo" }) {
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

        for (String skin : new String[] { "zhuyue", "shise", "qiusuo" }) {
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

    private static void testClusterJumpAndUnscrollableDragPagination() {
        // M-06: 原始用户段落/图片被聚簇后，ChatAdapterDiffHelper.findBlockPosition 必须穿透子项 ID 命中父行
        List<UiBlock> raw = List.of(
            new MsgHeaderBlock("u:target:head", "u:target", "user", "你", "", false),
            new ParagraphBlock("u:target:b0", "u:target", "user", "body", 0, 0, "", false, "第一段", List.of()),
            new ParagraphBlock("u:target:b1", "u:target", "user", "body", 0, 0, "", false, "第二段", List.of()),
            new ImageBlock("u:target:img0", "u:target", "user", "/ws/a.png", "", "a", 100, 100, false),
            new ImageBlock("u:target:img1", "u:target", "user", "/ws/b.png", "", "b", 100, 100, false),
            new ParagraphBlock("a:y:b0", "a:y", "assistant", "body", 0, 0, "", false, "下一条助手回复", List.of())
        );
        List<UiBlock> clustered = UserClusterHelper.clusterUserBlocks(raw);
        check(clustered.size() == 4
                && clustered.get(1) instanceof UserBubbleClusterBlock
                && clustered.get(2) instanceof UserImageGridBlock,
            "M-06 setup: user paragraphs cluster at index 1 and user images grid at index 2");
        check(ChatAdapterDiffHelper.findBlockPosition(clustered, "u:target:b0") == 1,
            "M-06: findBlockPosition penetrates UserBubbleClusterBlock for first child u:target:b0");
        check(ChatAdapterDiffHelper.findBlockPosition(clustered, "u:target:b1") == 1,
            "M-06: findBlockPosition penetrates UserBubbleClusterBlock for second child u:target:b1");
        check(ChatAdapterDiffHelper.findBlockPosition(clustered, "u:target:img0") == 2
                && ChatAdapterDiffHelper.findBlockPosition(clustered, "u:target:img1") == 2,
            "M-06: findBlockPosition penetrates UserImageGridBlock for child images");
        check(ChatAdapterDiffHelper.findBlockPosition(clustered, "a:y:b0") == 3,
            "M-06: findBlockPosition resolves non-clustered assistant block accurately");

        // M-06: 已有非空稳定 targetBlockId 但未找到时，绝不能退回过期数字下标误高亮下一条消息
        check(ChatJumpHighlight.resolveTargetBlockIndex(3, "u:missing:b0", -1, 4, false) == -1,
            "M-06: non-empty missing targetBlockId never falls back to stale numeric index");
        check(ChatJumpHighlight.resolveTargetBlockIndex(3, "u:target:b0", 1, 4, false) == 1,
            "M-06: resolved clustered index wins over stale raw index 3");
        check(ChatJumpHighlight.resolveTargetBlockIndex(2, "", -1, 4, false) == 2,
            "M-06: empty targetBlockId retains numeric fallback");

        // M-08: 不足一屏且仅有更新页时，真实拖拽触发 LOAD_NEWER，程序滚动不误触；双向不足一屏按拖拽方向分流
        check(ChatPaginationController.decideIdleDragEdgeAction(true, false, true, false, false, 1)
                == ChatPaginationController.IdleEdgeAction.LOAD_NEWER,
            "M-08: unscrollable newer-only real drag triggers LOAD_NEWER");
        check(ChatPaginationController.decideIdleDragEdgeAction(true, false, true, false, false, 0)
                == ChatPaginationController.IdleEdgeAction.LOAD_NEWER,
            "M-08: unscrollable newer-only real drag triggers LOAD_NEWER even with neutral dir");
        check(ChatPaginationController.decideIdleDragEdgeAction(false, false, true, false, false, 1)
                == ChatPaginationController.IdleEdgeAction.NONE,
            "M-08: programmatic scroll (endedDrag=false) never triggers unscrollable newer load");
        check(ChatPaginationController.decideIdleDragEdgeAction(true, true, true, false, false, 1)
                == ChatPaginationController.IdleEdgeAction.LOAD_NEWER,
            "M-08: unscrollable bidirectional real upward drag (+1) triggers LOAD_NEWER");
        check(ChatPaginationController.decideIdleDragEdgeAction(true, true, true, false, false, -1)
                == ChatPaginationController.IdleEdgeAction.LOAD_OLDER,
            "M-08: unscrollable bidirectional real downward drag (-1) triggers LOAD_OLDER");
        check(ChatPaginationController.decideIdleDragEdgeAction(true, true, false, false, false, -1)
                == ChatPaginationController.IdleEdgeAction.LOAD_OLDER,
            "M-08: unscrollable older-only real drag triggers LOAD_OLDER");
    }

    private static void testR2DragExclusivityAndSlowCommitJump() {
        // R2-M06: 不足一屏双向分页上拖触发更新页或更新页在途时，绝不再同帧并发触发自动补旧
        check(!ChatPaginationController.shouldAutoLoadOlderAfterDrag(
                ChatPaginationController.IdleEdgeAction.LOAD_NEWER, false),
            "R2-M06: upward drag triggering LOAD_NEWER suppresses same-frame auto older load");
        check(!ChatPaginationController.shouldAutoLoadOlderAfterDrag(
                ChatPaginationController.IdleEdgeAction.NONE, true),
            "R2-M06: in-flight newerLoadRequested suppresses auto older load");
        check(ChatPaginationController.shouldAutoLoadOlderAfterDrag(
                ChatPaginationController.IdleEdgeAction.LOAD_OLDER, false),
            "R2-M06: LOAD_OLDER permits older path when newer not in-flight");
        check(ChatPaginationController.shouldAutoLoadOlderAfterDrag(
                ChatPaginationController.IdleEdgeAction.NONE, false),
            "R2-M06: idle without newer load permits unscrollable older check");

        // R2-M08: 提交在途时禁止退回旧数字下标；独立提交等待预算不受 8 次 attach 重试上限挤占（405ms+ 慢提交不丢定位）
        check(ChatJumpHighlight.resolveTargetBlockIndex(2, "", -1, 10, true) == -1,
            "R2-M08: pending commit blocks fallback to stale numeric index even when targetBlockId is empty");
        check(ChatJumpHighlight.resolveTargetBlockIndex(2, "", -1, 10, false) == 2,
            "R2-M08: settled commit permits numeric fallback when targetBlockId is empty");

        ChatJumpHighlight.HighlightSession slow = new ChatJumpHighlight.HighlightSession();
        for (int i = 0; i < 15; i++) {
            check(slow.shouldWaitForPendingCommit(false),
                "R2-M08: slow AsyncListDiffer commit wait #" + (i + 1) + " (>405ms) must not drop jump");
        }
        // 慢提交等待绝不能消耗 attach 重试额度（完整保留 MAX_WAIT_ATTEMPTS=8 次）
        for (int i = 0; i < ChatJumpHighlight.MAX_WAIT_ATTEMPTS; i++) {
            check(slow.shouldRetryHighlightAttach(false),
                "R2-M08: full attach retry budget preserved after slow commit waits (#" + (i + 1) + ")");
        }
        check(!slow.shouldRetryHighlightAttach(false),
            "R2-M08: attach retry budget still bounded at MAX_WAIT_ATTEMPTS");

        ChatJumpHighlight.HighlightSession capped = new ChatJumpHighlight.HighlightSession();
        for (int i = 0; i < ChatJumpHighlight.MAX_PENDING_COMMIT_WAITS; i++) {
            check(capped.shouldWaitForPendingCommit(false), "R2-M08: within pending commit cap");
        }
        check(!capped.shouldWaitForPendingCommit(false),
            "R2-M08: pending commit wait bounded at MAX_PENDING_COMMIT_WAITS");
        capped.clear(null);
        check(!capped.shouldWaitForPendingCommit(false), "R2-M08: cleared session stops waiting immediately");
    }

    private static void testR3JumpLandingDragAndLightboxUiOffload() throws Exception {
        // R3-M02: 仅当未取消、未通知、无提交在途且目标 ViewHolder 真已挂载时才允许触发“已定位”提示
        check(!ChatJumpHighlight.shouldFireLandedNotice(false, false, true, true),
            "R3-M02: pending AsyncListDiffer commit blocks premature landed notice");
        check(!ChatJumpHighlight.shouldFireLandedNotice(false, false, false, false),
            "R3-M02: detached/unmounted ViewHolder blocks premature landed notice");
        check(!ChatJumpHighlight.shouldFireLandedNotice(true, false, false, true),
            "R3-M02: cleared/cancelled jump session never fires landed notice");
        check(!ChatJumpHighlight.shouldFireLandedNotice(false, true, false, true),
            "R3-M02: duplicate landed notice suppressed");
        check(ChatJumpHighlight.shouldFireLandedNotice(false, false, false, true),
            "R3-M02: settled commit + attached target fires landed notice once");

        // R3-L02: blockWaitAttempts 与 attachWaitAttempts 独立计数，耗尽 8 次块等待后仍完整保留 8 次挂载重试额度
        ChatJumpHighlight.HighlightSession split = new ChatJumpHighlight.HighlightSession();
        for (int i = 0; i < ChatJumpHighlight.MAX_WAIT_ATTEMPTS; i++) {
            check(split.shouldRetryBlockWait(5, 2, false), "R3-L02: block wait retry #" + (i + 1));
        }
        check(!split.shouldRetryBlockWait(5, 2, false), "R3-L02: block wait capped at MAX_WAIT_ATTEMPTS");
        for (int i = 0; i < ChatJumpHighlight.MAX_WAIT_ATTEMPTS; i++) {
            check(split.shouldRetryHighlightAttach(false),
                "R3-L02: full attach retry budget preserved after block waits (#" + (i + 1) + ")");
        }
        check(!split.shouldRetryHighlightAttach(false), "R3-L02: attach retry capped independently at MAX_WAIT_ATTEMPTS");

        // R3-M03: 更新页提交完成后该轮 onListCommitted 禁止触发自动补旧，且顶部向上轻拖回弹不触发 LOAD_OLDER
        check(!ChatPaginationController.shouldScheduleAutoOlderOnCommit(false, true, false),
            "R3-M03: commit immediately completing a newer page load must not trigger auto older check");
        check(!ChatPaginationController.shouldScheduleAutoOlderOnCommit(false, false, true),
            "R3-M03: in-flight newerLoadRequested blocks auto older check on commit");
        check(!ChatPaginationController.shouldScheduleAutoOlderOnCommit(true, false, false),
            "R3-M03: externalScrubbing blocks auto older check on commit");
        check(ChatPaginationController.shouldScheduleAutoOlderOnCommit(false, false, false),
            "R3-M03: normal settled commit allows unscrollable older check");
        check(ChatPaginationController.decideIdleDragEdgeAction(true, true, false, false, true, 1)
                == ChatPaginationController.IdleEdgeAction.NONE,
            "R3-M03: scrollable list at top with upward drag (+1) must not fall through to LOAD_OLDER");
        check(ChatPaginationController.decideIdleDragEdgeAction(true, false, true, true, false, -1)
                == ChatPaginationController.IdleEdgeAction.NONE,
            "R3-M03: scrollable list at bottom with downward drag (-1) must not fall through to LOAD_NEWER");

        // R3-M04: 灯箱本地绝对路径判断 + 主线程点击分享不得同步调用 File.isFile()/canRead()
        check(ChatLightboxDialog.isDirectAbsoluteLocalPath("/data/user/0/ha.chi.neo/files/pic.png"),
            "R3-M04: absolute local path accepted");
        check(!ChatLightboxDialog.isDirectAbsoluteLocalPath("uploads/pic.png"),
            "R3-M04: relative workspace path rejected from direct new File() probe");
        check(!ChatLightboxDialog.isDirectAbsoluteLocalPath("http://127.0.0.1/img.png"),
            "R3-M04: http url rejected from direct local file probe");
        check(!ChatLightboxDialog.isDirectAbsoluteLocalPath(""),
            "R3-M04: blank path rejected");

        String root = System.getProperty("repo.root", ".");
        String lbSrc = Files.readString(Path.of(root, "android/java/ha/chi/neo/ui/chat/core/ChatLightboxDialog.java"), StandardCharsets.UTF_8);
        int clickPos = lbSrc.indexOf("shareBtn.setOnClickListener(");
        int nextMethod = lbSrc.indexOf("private static void shareLocalOrFallbackAsync", clickPos);
        check(clickPos > 0 && nextMethod > clickPos, "R3-M04: shareLocalOrFallbackAsync helper present");
        String clickBlock = lbSrc.substring(clickPos, nextMethod);
        check(!clickBlock.contains(".isFile()") && !clickBlock.contains(".canRead()"),
            "R3-M04: shareBtn UI click listener performs zero synchronous File.isFile()/canRead() IPC on main thread");

        String adapterSrc = Files.readString(Path.of(root, "android/java/ha/chi/neo/ui/chat/core/ChatAdapter.java"), StandardCharsets.UTF_8);
        check(adapterSrc.contains("pendingSubmitSeq > completedSubmitSeq || pendingClearTask != null"),
            "R3-M02: ChatAdapter.hasPendingCommit includes pendingClearTask");
    }

    private static void testLightboxStagingSymlinkAndUtf8Bounds() throws Exception {
        Path root = Files.createTempDirectory("hachineo-lb-stage-test-");
        try {
            // L-02: LightboxShareStaging.ensureTargetExtension 遵守 200 字节 UTF-8 上限且保留目标扩展名、可真实落盘
            String rawZh = "测".repeat(90) + ".jpeg";
            String extFixed = LightboxShareStaging.ensureTargetExtension(rawZh, ".png");
            check(extFixed.endsWith(".png")
                    && extFixed.getBytes(StandardCharsets.UTF_8).length <= 200
                    && !extFixed.contains("\uFFFD"),
                "L-02: ensureTargetExtension enforces 200-byte UTF-8 budget preserving .png");
            String emojiRaw = "a".repeat(193) + "🚀".repeat(5) + ".jpg";
            String emojiFixed = LightboxShareStaging.ensureTargetExtension(emojiRaw, ".jpg");
            check(emojiFixed.endsWith(".jpg")
                    && emojiFixed.getBytes(StandardCharsets.UTF_8).length <= 200
                    && !emojiFixed.contains("\uFFFD"),
                "L-02: ensureTargetExtension never splits UTF-16 surrogate pairs on boundary");
            Path written = Files.write(root.resolve(extFixed), new byte[] { 1, 2 });
            check(Files.isRegularFile(written), "L-02: truncated lightbox staged filename creates real file on disk");

            // M-11: pruneExpiredEntries / deleteQuiet 绝不跟随目录软链删除外部目标文件；ensureRealShareImgDir 拒绝软链目录
            Path filesDir = root.resolve("files");
            Path imgDir = LightboxShareStaging.ensureRealShareImgDir(filesDir.toFile());
            Path victimDir = root.resolve("victim");
            Files.createDirectories(victimDir);
            Path victimFile = victimDir.resolve("keep-me.txt");
            Files.writeString(victimFile, "do not delete", StandardCharsets.UTF_8);

            Path expiredSub = imgDir.resolve("expired-sub");
            Files.createDirectories(expiredSub);
            Path expiredPic = expiredSub.resolve("old.png");
            Files.write(expiredPic, new byte[] { 9 });
            FileTime oldTime = FileTime.fromMillis(System.currentTimeMillis() - 48L * 3600L * 1000L);
            Files.setLastModifiedTime(expiredSub, oldTime);

            Path dirSymlink = imgDir.resolve("sym-to-victim");
            boolean canSym = false;
            try {
                Files.createSymbolicLink(dirSymlink, victimDir);
                canSym = true;
            } catch (UnsupportedOperationException | IOException ignored) { /* 平台不支持软链时跳过软链断言 */ }

            if (canSym) {
                // 即使传入未来 cutoffMs 强制过期，pruneExpiredEntries 也只能删软链本身，绝不能进入 victimDir 删 keep-me.txt
                LightboxShareStaging.pruneExpiredEntries(imgDir, System.currentTimeMillis() + 60_000L);
                check(!Files.exists(dirSymlink, LinkOption.NOFOLLOW_LINKS), "M-11: expired directory symlink itself is removed");
                check(!Files.exists(expiredSub, LinkOption.NOFOLLOW_LINKS), "M-11: normal expired subdir is removed");
                check(Files.isDirectory(victimDir) && Files.isRegularFile(victimFile),
                    "M-11: pruneExpiredEntries MUST NOT follow symlink to delete external victim files");

                // 直接调用 deleteQuiet 指向目录软链同样不得删除目标内容
                Path directSym = root.resolve("direct-sym");
                Files.createSymbolicLink(directSym, victimDir);
                LightboxShareStaging.deleteQuiet(directSym.toFile());
                check(!Files.exists(directSym, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(victimFile),
                    "M-11: deleteQuiet removes symlink itself without touching target directory");

                // cache/share/img 为软链时 ensureRealShareImgDir 必须拒绝抛出 IOException
                Path symFiles = root.resolve("sym-files");
                Files.createDirectories(symFiles.resolve("cache/share"));
                Files.createSymbolicLink(symFiles.resolve("cache/share/img"), victimDir);
                boolean threw = false;
                try {
                    LightboxShareStaging.ensureRealShareImgDir(symFiles.toFile());
                } catch (IOException expected) {
                    threw = true;
                }
                check(threw, "M-11: ensureRealShareImgDir refuses symlinked cache/share/img directory");
            }
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { /* 清理测试临时目录 */ }
                });
            }
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }
}
