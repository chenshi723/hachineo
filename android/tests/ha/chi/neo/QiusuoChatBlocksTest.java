package ha.chi.neo;

import ha.chi.neo.ui.chat.blocks.AgMarkBinder;
import ha.chi.neo.ui.chat.blocks.MsgFooterBinder;
import ha.chi.neo.ui.chat.blocks.NoteBinder;
import ha.chi.neo.ui.chat.blocks.ParagraphBinder;
import ha.chi.neo.ui.chat.blocks.ToolGroupBinder;
import ha.chi.neo.ui.chat.blocks.UserClusterHelper;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.chat.core.ChatAdapterDiffHelper;
import ha.chi.neo.ui.chat.core.ChatLiveFooterHelper;
import ha.chi.neo.ui.chat.core.ChatViewTypes;
import ha.chi.neo.ui.chat.core.SafeBlockBinder;
import ha.chi.neo.ui.model.AgMarkBlock;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NoteBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UserBubbleClusterBlock;
import ha.chi.neo.ui.model.UserImageGridBlock;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.widgets.BlockShellFrame;
import ha.chi.neo.ui.widgets.ImageBlockView;
import ha.chi.neo.ui.widgets.PermCardStateHelper;
import ha.chi.neo.ui.widgets.LivenessDotsView;
import ha.chi.neo.ui.widgets.RichTextFormatter;
import ha.chi.neo.ui.widgets.ToolGroupHeadHelper;
import ha.chi.neo.ui.widgets.ToolStepBatchHelper;
import ha.chi.neo.ui.widgets.ToolStepContentFormatter;
import ha.chi.neo.ui.widgets.ToolStepViewHelper;
import ha.chi.neo.ui.widgets.UserImageGridHelper;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * M3 黑盒验收单测（纯 JVM + android.jar 存根安全，零 View/Canvas/Dialog 构造）：
 * 覆盖 C1–C5、SPEC 1.9/1.10/1.11 与 H1 聊天消息流对齐项。
 */
public final class QiusuoChatBlocksTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ParagraphBlock userPara(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "user", "body", 0, 0, "", false, text, List.of());
    }

    private static ParagraphBlock asstPara(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    private static ImageBlock img(String id, String msgId, String role, String path) {
        return new ImageBlock(id, msgId, role, path, "", "alt", 400, 300, false);
    }

    private static NoteBlock note(String id, String msgId, String role, String text) {
        return new NoteBlock(id, msgId, role, "", "info", text);
    }

    private static MsgFooterBlock footer(String id, String msgId, String role) {
        return new MsgFooterBlock(id, msgId, role, "", "", false);
    }

    public static void main(String[] args) throws Exception {
        testReorderUserAttachmentsBeforeText();
        testComputeUserBubbleGroupFlagsCompactImages();
        testChatLiveFooterBgTaskAndDur();
        testRichTextFormatterFiveArgKeyAndToolColor();
        testNoteBinderPureHelpersAndRecycleReset();
        testImageBlockViewThumbSizingAndBinderGuards();
        testToolGroupDecouplingAndFoldPersistence();
        testVirtualizedAgentCardPlacement();
        testWelcomeOnlyForNewConversation();
        testMsgHeaderPermCardLivenessSyncCodeBlockGuards();
        testQiusuoParityBlocksAndToolFolding();
        testR110NamedRefsAndReversibleCollapseContracts();

        System.out.println("PASS QiusuoChatBlocksTest (" + passed + " assertions)");
    }

    @SuppressWarnings("unchecked")
    private static void testVirtualizedAgentCardPlacement() throws Exception {
        var projection = Class.forName("ha.chi.neo.ui.chat.core.ChatAdapterDiffHelper")
            .getDeclaredMethod("expandVirtualizedToolGroups", List.class, BlockHostCallbacks.class);
        projection.setAccessible(true);
        ToolEntry agent = new ToolEntry("agent", "tool", "invoke_subagent", "", "", "", "running");
        ToolEntry read = new ToolEntry("read", "tool", "read_file", "", "", "", "done");
        ToolEntry noId = new ToolEntry("", "thinking", "", "", "", "", "done");
        ToolGroupBlock group = new ToolGroupBlock("g", "m", "assistant", "", "", "running", false,
            List.of(agent, noId, read));
        UiBlock next = asstPara("m:p", "m", "Next message content");
        List<UiBlock> collapsed = List.of(group, next);
        check(projection.invoke(null, collapsed, null) == collapsed,
            "collapsed group retains its head and does not allocate any virtual rows");
        List<UiBlock> expanded = (List<UiBlock>) projection.invoke(null, List.of(group.withExpanded(true), next), null);
        check(expanded.size() == 5 && expanded.get(0).equals(group.withExpanded(true)) && expanded.get(4) == next,
            "expanded group commits its head and all step rows before the next block");
        check(expanded.subList(1, 3).stream().map(ToolStepRowBlock.class::cast)
                .allMatch(row -> row.trailingAgentToolIds().isEmpty())
                && expanded.get(3) instanceof ToolStepRowBlock last
                && last.last() && last.trailingAgentToolIds().equals(List.of("agent", "read")),
            "only the tail receives all tool IDs, even when the agent's tool was the first step");
        var single = new ToolGroupBlock("single", "m", "assistant", "", "", "done", true, List.of(agent));
        List<UiBlock> unwrapped = (List<UiBlock>) projection.invoke(null, List.of(single), null);
        check(unwrapped.size() == 1 && unwrapped.get(0).equals(single.withExpanded(false)),
            "single-tool unwrap leaves its agent card on the group instead of adding a virtual row");
    }

    private static void testWelcomeOnlyForNewConversation() {
        ChatState blank = ChatState.initial(14, "", "新对话");
        NativeSessionPage empty = new NativeSessionPage("", "新对话", "", 1,
            List.of(), "0:0", false, 0L, "", Map.of());
        check(!blank.isBlankNewConversation(), "welcome waits for a ready, non-loading view");
        check(blank.withInitialPage(empty).isBlankNewConversation(), "ready new conversation shows welcome");
        check(!ChatState.initial(13, "history", "旧记录").withInitialPage(empty).isBlankNewConversation(),
            "an existing empty session keeps its ordinary empty-history message");
        NativeSessionPage first = new NativeSessionPage("", "新对话", "", 1,
            List.of(userPara("first", "m1", "hello")), "0:0", false, 0L, "", Map.of());
        check(!blank.withInitialPage(first).isBlankNewConversation(), "the first message dismisses the welcome view");
    }

    private static void testReorderUserAttachmentsBeforeText() {
        check(ChatViewTypes.reorderUserAttachmentsBeforeText(null) == null,
            "reorder handles null list");
        List<UiBlock> single = List.of(userPara("u1:0", "u1", "hi"));
        check(ChatViewTypes.reorderUserAttachmentsBeforeText(single).size() == 1,
            "reorder keeps single-item list unchanged");

        // User message with trailing ImageBlock + "📎 " NoteBlock + MsgFooterBlock
        MsgHeaderBlock uHead = new MsgHeaderBlock("u1:h", "u1", "user", "", "", false);
        ParagraphBlock uText1 = userPara("u1:0", "u1", "第一段");
        ParagraphBlock uText2 = userPara("u1:1", "u1", "第二段");
        ImageBlock uImg1 = img("u1:img1", "u1", "user", "/tmp/a.png");
        NoteBlock uFile1 = note("u1:file1", "u1", "user", "📎 /data/user/0/ha.chi.neo/files/spec.md");
        ImageBlock uImg2 = img("u1:img2", "u1", "user", "/tmp/b.png");
        MsgFooterBlock uFoot = footer("u1:f", "u1", "user");

        // Assistant message with trailing ImageBlock + NoteBlock must remain untouched
        MsgHeaderBlock aHead = new MsgHeaderBlock("a1:h", "a1", "assistant", "Antigravity", "", false);
        ParagraphBlock aText = asstPara("a1:0", "a1", "回复正文");
        ImageBlock aImg = img("a1:img", "a1", "assistant", "/tmp/out.png");
        NoteBlock aNote = note("a1:n", "a1", "assistant", "📎 /tmp/report.txt");
        MsgFooterBlock aFoot = footer("a1:f", "a1", "assistant");

        List<UiBlock> reordered = ChatViewTypes.reorderUserAttachmentsBeforeText(List.of(
            uHead, uText1, uText2, uImg1, uFile1, uImg2, uFoot,
            aHead, aText, aImg, aNote, aFoot
        ));
        check(reordered.size() == 12, "reordered list preserves total block count");
        check(reordered.get(0) == uHead, "user header stays first");
        check(reordered.get(1) == uImg1, "user img1 moved before user text, preserving attachment order");
        check(reordered.get(2) == uFile1, "user file1 moved before user text, preserving relative order");
        check(reordered.get(3) == uImg2, "user img2 moved before user text, preserving relative order");
        check(reordered.get(4) == uText1, "user text1 follows attachments");
        check(reordered.get(5) == uText2, "user text2 follows text1");
        check(reordered.get(6) == uFoot, "user footer stays last within user message");
        check(reordered.get(7) == aHead && reordered.get(8) == aText
                && reordered.get(9) == aImg && reordered.get(10) == aNote && reordered.get(11) == aFoot,
            "assistant blocks and attachment order stay completely untouched");

        // Non-"📎 " user NoteBlock stays in content order; separate user msgIds do not mix
        NoteBlock plainUserNote = note("u2:note", "u2", "user", "普通提示");
        ParagraphBlock u2Text = userPara("u2:0", "u2", "u2 body");
        ImageBlock u2Img = img("u2:img", "u2", "user", "/tmp/c.png");
        List<UiBlock> multiMsg = ChatViewTypes.reorderUserAttachmentsBeforeText(List.of(
            uText1, uImg1, plainUserNote, u2Text, u2Img
        ));
        check(multiMsg.get(0) == uImg1 && multiMsg.get(1) == uText1, "u1 attachments stay in u1");
        check(multiMsg.get(2) == u2Img && multiMsg.get(3) == plainUserNote && multiMsg.get(4) == u2Text,
            "u2 image moves before u2 plain note and text without crossing into u1");
    }

    private static void testComputeUserBubbleGroupFlagsCompactImages() {
        List<UiBlock> threeImgs = List.of(
            img("i1", "u1", "user", "1.png"),
            img("i2", "u1", "user", "2.png"),
            img("i3", "u1", "user", "3.png"),
            userPara("p1", "u1", "hello")
        );
        for (int i = 0; i < 3; i++) {
            int f = ChatViewTypes.computeUserBubbleGroupFlags(threeImgs, i);
            check((f & BlockBindContext.GROUP_COMPACT_USER_IMAGES) == 0,
                "3 user images in msgId (< 4) leaves GROUP_COMPACT_USER_IMAGES unset at index " + i);
        }

        List<UiBlock> fourImgs = List.of(
            img("i1", "u1", "user", "1.png"),
            img("i2", "u1", "user", "2.png"),
            note("n1", "u1", "user", "📎 a.txt"),
            img("i3", "u1", "user", "3.png"),
            img("i4", "u1", "user", "4.png"),
            userPara("p1", "u1", "hello")
        );
        for (int i : new int[] { 0, 1, 3, 4 }) {
            int f = ChatViewTypes.computeUserBubbleGroupFlags(fourImgs, i);
            check((f & BlockBindContext.GROUP_COMPACT_USER_IMAGES) != 0,
                "4 user images in same msgId sets GROUP_COMPACT_USER_IMAGES at index " + i);
        }
        check(ChatViewTypes.computeUserBubbleGroupFlags(fourImgs, 2) == BlockBindContext.GROUP_NONE,
            "NoteBlock does not receive GROUP_COMPACT_USER_IMAGES");

        // 4 assistant images must NOT set compact user images flag
        List<UiBlock> fourAsstImgs = List.of(
            img("a1", "m1", "assistant", "1.png"),
            img("a2", "m1", "assistant", "2.png"),
            img("a3", "m1", "assistant", "3.png"),
            img("a4", "m1", "assistant", "4.png")
        );
        for (int i = 0; i < 4; i++) {
            check(ChatViewTypes.computeUserBubbleGroupFlags(fourAsstImgs, i) == BlockBindContext.GROUP_NONE,
                "assistant images never set GROUP_COMPACT_USER_IMAGES");
        }

        // 2 + 2 across distinct msgIds must NOT set compact flag
        List<UiBlock> splitMsgs = List.of(
            img("x1", "u1", "user", "1.png"),
            img("x2", "u1", "user", "2.png"),
            img("y1", "u2", "user", "3.png"),
            img("y2", "u2", "user", "4.png")
        );
        for (int i = 0; i < 4; i++) {
            check(ChatViewTypes.computeUserBubbleGroupFlags(splitMsgs, i) == BlockBindContext.GROUP_NONE,
                "images across distinct msgIds do not sum to >= 4");
        }

        // User paragraph join flags remain intact
        List<UiBlock> joinedParas = List.of(
            userPara("p1", "u1", "one"),
            userPara("p2", "u1", "two")
        );
        check(ChatViewTypes.computeUserBubbleGroupFlags(joinedParas, 0) == BlockBindContext.GROUP_JOIN_NEXT,
            "first of two user paragraphs gets GROUP_JOIN_NEXT");
        check(ChatViewTypes.computeUserBubbleGroupFlags(joinedParas, 1) == BlockBindContext.GROUP_JOIN_PREV,
            "second of two user paragraphs gets GROUP_JOIN_PREV");
    }

    private static void testChatLiveFooterBgTaskAndDur() {
        check("45s".equals(ChatLiveFooterHelper.formatDur(45_000L)), "formatDur(45s) == 45s");
        check("34m 54s".equals(ChatLiveFooterHelper.formatDur(2_094_000L)), "formatDur(34m 54s)");
        check("1h 01m".equals(ChatLiveFooterHelper.formatDur(3_665_000L)), "formatDur(1h 01m)");

        ParagraphBlock u = userPara("u1:0", "u1", "run test");
        ParagraphBlock a = asstPara("a1:0", "a1", "working");
        ChatState streamingContent = ChatState.initial(1L, "s1", "T").withDocument(
            new BlockReducer.Document(1, List.of(u, a), Map.of()), true
        );

        // Preserve 1-arg and 3-arg semantics
        ChatLiveFooterHelper.FooterState fs1 = ChatLiveFooterHelper.resolveState(streamingContent);
        check(fs1.mode() == LivenessDotsView.Mode.TAIL && fs1.label().isEmpty(),
            "1-arg resolveState returns Mode.TAIL with empty label when content present");
        ChatLiveFooterHelper.FooterState fs3 = ChatLiveFooterHelper.resolveState(
            streamingContent, ChatLiveFooterHelper.Phase.TOOLING, 5L);
        check(fs3.mode() == LivenessDotsView.Mode.TAIL && fs3.label().isEmpty(),
            "3-arg resolveState preserves Mode.TAIL with empty label");

        // 5-arg overload with silent BgTaskInfo (>= 90s silence)
        long nowMs = 10_000_000L;
        long silenceMs = 2_094_000L; // 34m 54s
        LiveStatusModels.BgTaskInfo silentTask = new LiveStatusModels.BgTaskInfo(
            "bg1", "shell", "build", "running", 14_541L, nowMs - silenceMs - 5_000L, nowMs - silenceMs, 0L, false
        );
        ChatLiveFooterHelper.FooterState fsBgSilent = ChatLiveFooterHelper.resolveState(
            streamingContent, ChatLiveFooterHelper.Phase.TOOLING, 12L, List.of(silentTask), nowMs
        );
        check(fsBgSilent.mode() == LivenessDotsView.Mode.TAIL,
            "5-arg resolveState with bgTask keeps Mode.TAIL");
        check("等待后台任务 · 14.2 KB · 静默 34m 54s".equals(fsBgSilent.label()),
            "5-arg resolveState formats bytes + silence duration: " + fsBgSilent.label());
        check(fsBgSilent.slow(), "5-arg resolveState sets slow=true on >=90s observable silent bg task");

        // Non-observable / oneShot / daemon bg tasks >=90s must NOT trigger slow=true or 静默
        LiveStatusModels.BgTaskInfo unobsTask = new LiveStatusModels.BgTaskInfo(
            "bg-unobs", "shell", "build", "", 0L, nowMs - silenceMs - 5_000L, nowMs - silenceMs, 0L, false, false
        );
        ChatLiveFooterHelper.FooterState fsUnobs = ChatLiveFooterHelper.resolveState(
            streamingContent, ChatLiveFooterHelper.Phase.TOOLING, 12L, List.of(unobsTask), nowMs
        );
        check(!fsUnobs.slow() && !fsUnobs.label().contains("静默"),
            "observable=false bg task does not trigger slow or 静默: " + fsUnobs.label());

        LiveStatusModels.BgTaskInfo oneShotTask = new LiveStatusModels.BgTaskInfo(
            "bg-one", "monitor", "timer", "", 1024L, nowMs - silenceMs - 5_000L, nowMs - silenceMs, nowMs + 60_000L, true, true
        );
        ChatLiveFooterHelper.FooterState fsOneShot = ChatLiveFooterHelper.resolveState(
            streamingContent, ChatLiveFooterHelper.Phase.TOOLING, 12L, List.of(oneShotTask), nowMs
        );
        check(!fsOneShot.slow() && !fsOneShot.label().contains("静默"),
            "oneShot=true bg task does not trigger slow or 静默: " + fsOneShot.label());

        // WAITING >= 30s -> slow=true
        ChatLiveFooterHelper.FooterState fsWaitSlow = ChatLiveFooterHelper.resolveState(
            ChatState.initial(1L, "s1", "T").withDocument(new BlockReducer.Document(1, List.of(u), Map.of()), true),
            ChatLiveFooterHelper.Phase.WAITING, 30L
        );
        check(fsWaitSlow.mode() == LivenessDotsView.Mode.DOTS && fsWaitSlow.slow(),
            "WAITING >= 30s sets slow=true");

        // Verify 5-arg bindHolder(FooterViewHolder, Mode, String, NativeTheme, boolean) & LivenessDotsView.setMode(..., boolean)
        try {
            check(ChatLiveFooterHelper.class.getMethod("bindHolder",
                ChatLiveFooterHelper.FooterViewHolder.class, LivenessDotsView.Mode.class,
                String.class, ha.chi.neo.ui.theme.NativeTheme.class, boolean.class) != null,
                "ChatLiveFooterHelper exposes 5-arg bindHolder(..., boolean slow)");
            check(LivenessDotsView.class.getMethod("setMode",
                LivenessDotsView.Mode.class, String.class, boolean.class) != null,
                "LivenessDotsView exposes 3-arg setMode(Mode, String, boolean slow)");
        } catch (NoSuchMethodException e) {
            throw new AssertionError("FAIL: missing slow overload", e);
        }

        // 5-arg overload with 2 active BgTaskInfos (< 90s silence)
        LiveStatusModels.BgTaskInfo active1 = new LiveStatusModels.BgTaskInfo(
            "bg1", "shell", "t1", "", 1024L, nowMs - 15_000L, nowMs - 2_000L, 0L, false
        );
        LiveStatusModels.BgTaskInfo active2 = new LiveStatusModels.BgTaskInfo(
            "bg2", "agent", "t2", "", 1024L, nowMs - 10_000L, nowMs - 1_000L, 0L, false
        );
        ChatLiveFooterHelper.FooterState fsBgActive = ChatLiveFooterHelper.resolveState(
            streamingContent, ChatLiveFooterHelper.Phase.TOOLING, 15L, List.of(active1, active2), nowMs
        );
        check(fsBgActive.mode() == LivenessDotsView.Mode.TAIL
                && "等待后台任务 (2) · 2.0 KB · 15s".equals(fsBgActive.label()),
            "5-arg resolveState formats multi-task count, summed bytes, and elapsed: " + fsBgActive.label());

        // 5-arg overload with TOOLING phase and no bgTasks -> "等待工具返回…"
        ChatLiveFooterHelper.FooterState fsTooling = ChatLiveFooterHelper.resolveState(
            streamingContent, ChatLiveFooterHelper.Phase.TOOLING, 3L, List.of(), nowMs
        );
        check(fsTooling.mode() == LivenessDotsView.Mode.TAIL && "等待工具返回…".equals(fsTooling.label()),
            "5-arg TOOLING without bgTasks returns 等待工具返回…");

        // Compacting takes precedence over bgTasks
        ChatState compacting = streamingContent.withContextUsage(new ContextUsageState(80_000, 100_000, 75_000, true));
        ChatLiveFooterHelper.FooterState fsCompact = ChatLiveFooterHelper.resolveState(
            compacting, ChatLiveFooterHelper.Phase.COMPACTING, 20L, List.of(silentTask), nowMs
        );
        check(fsCompact.mode() == LivenessDotsView.Mode.TAIL && "正在压缩上下文…".equals(fsCompact.label()),
            "compacting label takes precedence over bgTasks");
    }

    private static void testRichTextFormatterFiveArgKeyAndToolColor() {
        InlineSpan linkSpan = new InlineSpan(0, 4, "link", "https://example.com");
        RichTextFormatter.FormatKey k1 = new RichTextFormatter.FormatKey(
            "link", List.of(linkSpan), 0xFF0F1115, 0xFF2563EB, 0xFF0F1115);
        RichTextFormatter.FormatKey k2 = new RichTextFormatter.FormatKey(
            "link", List.of(linkSpan), 0xFF0F1115, 0xFF4176E6, 0xFF0F1115);
        check(k1.accent() == 0xFF2563EB && k1.inlineCodeFg() == 0xFF0F1115 && k1.fg() == 0xFF0F1115,
            "RichTextFormatter.FormatKey 5-arg constructor preserves colors");
        check(!k1.equals(k2), "FormatKey distinguishes distinct toolColor/accent values");
    }

    private static void testNoteBinderPureHelpersAndRecycleReset() {
        NoteBlock userFile = note("n1", "u1", "user", "📎 /data/user/0/ha.chi.neo/files/workspace/report.pdf");
        NoteBlock userPlain = note("n2", "u1", "user", "普通提示");
        NoteBlock asstFile = note("n3", "a1", "assistant", "📎 /tmp/output.txt");

        check(NoteBinder.isUserFileNote(userFile), "isUserFileNote true for user note starting with 📎 ");
        check(!NoteBinder.isUserFileNote(userPlain), "isUserFileNote false for user note without 📎 ");
        check(!NoteBinder.isUserFileNote(asstFile), "isUserFileNote false for assistant note");
        check(!NoteBinder.isUserFileNote(null), "isUserFileNote false for null");

        String label = NoteBinder.formatUserFilePillLabel(userFile.text());
        check("report.pdf".equals(label), "formatUserFilePillLabel strips 📎 and absolute path -> report.pdf");
        check(!label.contains("/data/user/0"), "formatUserFilePillLabel never exposes internal path");
        check("notes.md".equals(NoteBinder.formatUserFilePillLabel("📎 notes.md")),
            "formatUserFilePillLabel preserves plain filename");

        NoteBlock liveCmp = new NoteBlock("live:r1:a1:note:cmp0", "live:r1:a1", "note", "cmp0", "compact", "上下文已压缩：287,901 → ~5,281 tokens");
        NoteBlock histCmp = new NoteBlock("p0:n3", "p0:n3", "note", "compact", "compact", "上下文已压缩：287,901 → ~5,281 tokens");
        NoteBlock incompleteNote = new NoteBlock("p0:n4", "p0:n4", "note", "inc", "incomplete", "未完成");
        NoteBlock errNote = new NoteBlock("p0:e1", "m1", "note", "err", "error", "执行失败");
        check(NoteBinder.isInlineRunNote(liveCmp), "live in-message compact note is left-aligned run-note");
        check(!NoteBinder.isInlineRunNote(histCmp), "standalone history compact note stays centered .note");

        // R-45: Pure-JVM NoteBinder.resolveLayoutMode decision checks
        NoteBinder.NoteLayoutMode userFileMode = NoteBinder.resolveLayoutMode(userFile);
        check(userFileMode == NoteBinder.NoteLayoutMode.USER_FILE && userFileMode.showIcon() && userFileMode.singleLine(),
            "R-45 NoteBinder.resolveLayoutMode(userFile) -> USER_FILE with showIcon=true, singleLine=true");
        NoteBinder.NoteLayoutMode inlineCmpMode = NoteBinder.resolveLayoutMode(liveCmp);
        NoteBinder.NoteLayoutMode inlineIncMode = NoteBinder.resolveLayoutMode(incompleteNote);
        check(inlineCmpMode == NoteBinder.NoteLayoutMode.INLINE_RUN_NOTE && !inlineCmpMode.showIcon() && !inlineCmpMode.singleLine()
                && inlineIncMode == NoteBinder.NoteLayoutMode.INLINE_RUN_NOTE,
            "R-45 NoteBinder.resolveLayoutMode(liveCmp/incomplete) -> INLINE_RUN_NOTE with showIcon=false, singleLine=false");
        NoteBinder.NoteLayoutMode centeredHist = NoteBinder.resolveLayoutMode(histCmp);
        NoteBinder.NoteLayoutMode centeredErr = NoteBinder.resolveLayoutMode(errNote);
        NoteBinder.NoteLayoutMode centeredNull = NoteBinder.resolveLayoutMode(null);
        check(centeredHist == NoteBinder.NoteLayoutMode.CENTERED_NOTE && !centeredHist.showIcon() && !centeredHist.singleLine()
                && centeredErr == NoteBinder.NoteLayoutMode.CENTERED_NOTE
                && centeredNull == NoteBinder.NoteLayoutMode.CENTERED_NOTE,
            "R-45 NoteBinder.resolveLayoutMode(histCmp/err/null) -> CENTERED_NOTE with showIcon=false, singleLine=false");
        check("/data/user/0/ha.chi.neo/files/workspace/report.pdf".equals(NoteBinder.extractUserFileUrl(userFile))
                && "".equals(NoteBinder.extractUserFileUrl(note("n4", "u1", "user", "📎 plain.txt"))),
            "NoteBinder.extractUserFileUrl extracts absolute path and skips bare filename");
    }

    private static void testImageBlockViewThumbSizingAndBinderGuards() {
        check(ImageBlockView.userThumbSizeDp(false) == 89, "userThumbSizeDp(false) == 89dp");
        check(ImageBlockView.userThumbSizeDp(true) == 68, "userThumbSizeDp(true) == 68dp");
    }

    private static void testToolGroupDecouplingAndFoldPersistence() {
        ToolEntry think1 = new ToolEntry("t0", "thinking", "", "分析需求", "", "详细思考", "done");
        ToolEntry read1 = new ToolEntry("t1", "tool", "read_file", "README.md", "README.md", "ok", "done");
        ToolEntry edit1 = new ToolEntry("t2", "tool", "edit_file", "Main.java", "Main.java", "ok", "done");

        ToolGroupBlock multiTool = new ToolGroupBlock("tg1", "a1", "assistant", "思考 · 2 个步骤", "", "done", false,
            List.of(think1, read1, edit1));
        ToolGroupBlock standaloneThink = new ToolGroupBlock("tg2", "a1", "assistant", "思考过程", "", "done", false,
            List.of(think1));
        ToolGroupBlock singleTool = new ToolGroupBlock("tg3", "a1", "assistant", "1 个步骤", "", "done", false,
            List.of(think1, read1));
        ToolGroupBlock emptyGroup = new ToolGroupBlock("tg4", "a1", "assistant", "", "", "done", false, List.of());

        check(!ToolGroupBinder.isStandaloneThinking(multiTool),
            "multi-entry group with tools is not standalone thinking");
        check(ToolGroupBinder.isStandaloneThinking(standaloneThink),
            "single thinking-entry group is standalone thinking");
        String groupTitle = ToolGroupBinder.formatGroupTitle(multiTool);
        check("2 个步骤".equals(groupTitle) && !groupTitle.startsWith("思考"),
            "multi-step tool group title counts tool steps without '思考 · ' prefix: " + groupTitle);
        String groupSummary = ToolGroupBinder.formatGroupSummary(multiTool);
        check("修改 · Main.java".equals(groupSummary),
            "formatGroupSummary picks last tool action verb + summary: " + groupSummary);

        check("读取".equals(ToolStepViewHelper.toolVerb("read_file")), "toolVerb(read_file) == 读取");
        check("修改".equals(ToolStepViewHelper.toolVerb("edit_file")), "toolVerb(edit_file) == 修改");
        check("运行".equals(ToolStepViewHelper.toolVerb("run_command")), "toolVerb(run_command) == 运行");
        check("ic_tool_read".equals(ToolStepViewHelper.toolIconName("read_file", "foo.java")),
            "toolIconName(read_file, .java) == ic_tool_read");
        check("ic_tool_img".equals(ToolStepViewHelper.toolIconName("read_file", "shot.png")),
            "toolIconName(read_file, .png) == ic_tool_img");

        // R-45: ToolGroupBinder.resolveGroupDisplayMode pure-JVM checks
        check(ToolGroupBinder.resolveGroupDisplayMode(standaloneThink) == ToolGroupBinder.GroupDisplayMode.THINK_ONLY,
            "R-45 resolveGroupDisplayMode(standaloneThink) -> THINK_ONLY");
        check(ToolGroupBinder.resolveGroupDisplayMode(singleTool) == ToolGroupBinder.GroupDisplayMode.SINGLE_UNWRAP,
            "R-45 resolveGroupDisplayMode(thinking + 1 tool) -> SINGLE_UNWRAP");
        check(ToolGroupBinder.resolveGroupDisplayMode(multiTool) == ToolGroupBinder.GroupDisplayMode.COLLAPSIBLE_GROUP
                && ToolGroupBinder.resolveGroupDisplayMode(emptyGroup) == ToolGroupBinder.GroupDisplayMode.COLLAPSIBLE_GROUP
                && ToolGroupBinder.resolveGroupDisplayMode(null) == ToolGroupBinder.GroupDisplayMode.COLLAPSIBLE_GROUP,
            "R-45 resolveGroupDisplayMode(multiTool/empty/null) -> COLLAPSIBLE_GROUP");

        // R-45: Countable LazyBodyBindState checks (collapsed -> 0, first expand -> 1, re-expand -> 1, rebind -> reset)
        ToolStepViewHelper.LazyBodyBindState bindState = new ToolStepViewHelper.LazyBodyBindState();
        int[] bindCount = { 0 };
        if (bindState.onBind(false, "t1")) bindCount[0]++;
        check(bindCount[0] == 0 && !bindState.isBound(),
            "R-45 LazyBodyBindState: collapsed initial bind -> 0 binds");
        if (bindState.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 1 && bindState.isBound(),
            "R-45 LazyBodyBindState: first expand -> 1 bind");
        if (bindState.onToggle(false)) bindCount[0]++;
        if (bindState.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 1 && bindState.isBound(),
            "R-45 LazyBodyBindState: collapse + re-expand stays at 1 bind");
        if (bindState.onBind(false, "t2")) bindCount[0]++;
        check(bindCount[0] == 1 && !bindState.isBound(),
            "R-45 LazyBodyBindState: rebind to different collapsed step resets with 0 additional binds");
        if (bindState.onToggle(true)) bindCount[0]++;
        check(bindCount[0] == 2 && bindState.isBound(),
            "R-45 LazyBodyBindState: next expand on rebound step increments bindCount to 2");

        // R-126: Single-row & batch-child interaction unification + grouping stays in ToolStepBatchHelper
        java.util.Set<String> stepExp = new java.util.HashSet<>();
        ToolStepViewHelper.StepExpandState expState = new ToolStepViewHelper.StepExpandState() {
            @Override public boolean isExpanded(String entryId) { return stepExp.contains(entryId); }
            @Override public void setExpanded(String entryId, boolean expanded) {
                if (expanded) stepExp.add(entryId); else stepExp.remove(entryId);
            }
        };
        ToolStepViewHelper.LazyBodyBindState singleState = new ToolStepViewHelper.LazyBodyBindState();
        ToolStepViewHelper.LazyBodyBindState batchChildState = new ToolStepViewHelper.LazyBodyBindState();
        String singleKey = ToolStepBatchHelper.childStepKey("tg-u", 0, new ToolEntry("s-0", "tool", "edit_file", "x", "", "ok", "done"));
        String batchChildKey = ToolStepBatchHelper.childStepKey("tg-u", 4, new ToolEntry("", "tool", "read_file", "y", "", "ok", "done"));
        int singleBinds = singleState.onBind(expState.isExpanded(singleKey), singleKey) ? 1 : 0;
        int batchBinds = batchChildState.onBind(expState.isExpanded(batchChildKey), batchChildKey) ? 1 : 0;
        check(singleBinds == 0 && batchBinds == 0, "R-126 single row and batch child both start with 0 body binds when collapsed");
        singleBinds += singleState.toggle(expState).shouldBindBody() ? 1 : 0;
        batchBinds += batchChildState.toggle(expState).shouldBindBody() ? 1 : 0;
        check(singleBinds == 1 && batchBinds == 1 && expState.isExpanded(singleKey) && expState.isExpanded(batchChildKey),
            "R-126 first toggle binds once and persists expand key identically for single and batch child rows");
        singleState.toggle(expState);
        singleBinds += singleState.toggle(expState).shouldBindBody() ? 1 : 0;
        batchChildState.toggle(expState);
        batchBinds += batchChildState.toggle(expState).shouldBindBody() ? 1 : 0;
        check(singleBinds == 1 && batchBinds == 1, "R-126 collapse + re-expand does not rebind either single or batch child");
        batchBinds += batchChildState.onBind(false, "tg-u:5") ? 1 : 0;
        check(batchBinds == 1 && !batchChildState.isBound() && "tg-u:5".equals(batchChildState.boundKey()),
            "R-126 rebinding pooled row to new childStepKey resets lazy state cleanly");
        for (java.lang.reflect.Method m : ToolStepViewHelper.class.getDeclaredMethods()) {
            String mn = m.getName();
            check(!"foldRuns".equals(mn) && !"childStepKey".equals(mn) && !"bindBatchRow".equals(mn),
                "R-126 grouping logic must remain in ToolStepBatchHelper, not ToolStepViewHelper: " + mn);
        }
    }

    private static void testMsgHeaderPermCardLivenessSyncCodeBlockGuards() {
        // C1 MsgHeaderBinder pure-JVM displayBadge checks
        MsgHeaderBlock idle = new MsgHeaderBlock("m:h", "m", "assistant", "Antigravity", "等待中", true);
        check(idle.displayBadge(true).isEmpty() && "等待中".equals(idle.displayBadge(false)),
            "qiusuo light assistant header leaves waiting status to the live footer");
        check(idle.withStreaming(true, "").displayBadge(true).isEmpty()
                && "9.4s".equals(idle.withStreaming(false, "9.4s").displayBadge(true)),
            "assistant header keeps the completed duration after waiting and streaming");

        // R-45: ParagraphBinder.usesReadFont & shouldRefreshTypeface pure-JVM checks
        check(ParagraphBinder.usesReadFont(false, "body")
                && ParagraphBinder.usesReadFont(false, "heading")
                && ParagraphBinder.usesReadFont(false, "list")
                && ParagraphBinder.usesReadFont(false, null)
                && ParagraphBinder.usesReadFont(true, "quote"),
            "R-45 ParagraphBinder.usesReadFont returns true for assistant blocks and user quotes");
        check(!ParagraphBinder.usesReadFont(true, "body")
                && !ParagraphBinder.usesReadFont(true, "heading")
                && !ParagraphBinder.usesReadFont(true, "list")
                && !ParagraphBinder.usesReadFont(true, null),
            "R-45 ParagraphBinder.usesReadFont returns false for non-quote user bubbles");
        check(!ParagraphBinder.shouldRefreshTypeface(false, false, "body", false, "heading")
                && !ParagraphBinder.shouldRefreshTypeface(false, true, "body", true, "list"),
            "R-45 shouldRefreshTypeface skips refresh when font family and theme are unchanged");
        check(ParagraphBinder.shouldRefreshTypeface(false, true, "body", false, "body")
                && ParagraphBinder.shouldRefreshTypeface(false, false, "body", true, "body")
                && ParagraphBinder.shouldRefreshTypeface(false, true, "body", true, "quote")
                && ParagraphBinder.shouldRefreshTypeface(false, true, "quote", true, "body")
                && ParagraphBinder.shouldRefreshTypeface(true, true, "body", true, "body"),
            "R-45 shouldRefreshTypeface triggers on user/assistant/quote font switch or theme change");

        // R-45: MsgFooterBinder.resolveFooterActions pure-JVM checks ("system" vs "assistant" vs "user")
        MsgFooterBinder.FooterActions emptySys = MsgFooterBinder.resolveFooterActions(
            new MsgFooterBlock("f-sys-0", "m-sys", "system", "", "", false));
        check(!emptySys.visible() && !emptySys.canDelete() && !emptySys.canBookmark()
                && !emptySys.showCopy() && !emptySys.showSecondary(),
            "R-45 MsgFooterBinder collapses empty system message footer");
        MsgFooterBinder.FooterActions copySys = MsgFooterBinder.resolveFooterActions(
            new MsgFooterBlock("f-sys-1", "m-sys", "system", "", "系统消息", false));
        check(copySys.visible() && copySys.showCopy() && copySys.showSecondary()
                && !copySys.canDelete() && !copySys.canBookmark(),
            "R-45 MsgFooterBinder disables delete & bookmark on system role even with copyText");
        MsgFooterBinder.FooterActions settledAsst = MsgFooterBinder.resolveFooterActions(
            new MsgFooterBlock("f-a1", "m-a1", "assistant", "1.2s", "回复正文", false));
        check(settledAsst.visible() && settledAsst.showCopy() && settledAsst.showSecondary()
                && settledAsst.canBookmark() && settledAsst.canDelete(),
            "R-45 MsgFooterBinder enables all 4 actions on settled assistant message with text");
        MsgFooterBinder.FooterActions streamingAsst = MsgFooterBinder.resolveFooterActions(
            new MsgFooterBlock("f-a2", "m-a2", "assistant", "", "生成中", true));
        check(streamingAsst.visible() && streamingAsst.canBookmark() && !streamingAsst.canDelete(),
            "R-45 MsgFooterBinder hides delete while assistant message is streaming");
        MsgFooterBinder.FooterActions emptySettledAsst = MsgFooterBinder.resolveFooterActions(
            new MsgFooterBlock("f-a3", "m-a3", "assistant", "", "", false));
        check(emptySettledAsst.visible() && !emptySettledAsst.showCopy() && !emptySettledAsst.canBookmark()
                && emptySettledAsst.canDelete(),
            "R-45 MsgFooterBinder keeps delete visible on settled assistant message without copyText");
        MsgFooterBinder.FooterActions maskedUser = MsgFooterBinder.resolveFooterActions(
            new MsgFooterBlock("f-u1", "m-u1", "user", "", "hello", false),
            BlockHostCallbacks.HIDE_COPY | BlockHostCallbacks.HIDE_DEL);
        check(maskedUser.visible() && !maskedUser.showCopy() && maskedUser.showSecondary()
                && maskedUser.canBookmark() && !maskedUser.canDelete(),
            "R-45 MsgFooterBinder honors hideMask bits for user role");
        check(!MsgFooterBinder.resolveFooterActions(null).visible(),
            "R-45 MsgFooterBinder handles null MsgFooterBlock safely");

        // R-45: ChatAdapterDiffHelper.isSelectionOnlyPayload pure-JVM checks (incl. mixed payloads!)
        check(ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL))
                && ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_SEL)),
            "R-45 ChatAdapterDiffHelper.isSelectionOnlyPayload true for selection-only payloads");
        check(!ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_UPDATE))
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_UPDATE, ChatAdapterDiffHelper.PAYLOAD_SEL))
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_SEL, ChatAdapterDiffHelper.PAYLOAD_THEME))
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of(ChatAdapterDiffHelper.PAYLOAD_UPDATE))
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(List.of())
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(null)
                && !ChatAdapterDiffHelper.isSelectionOnlyPayload(Collections.singletonList(null)),
            "R-45 ChatAdapterDiffHelper.isSelectionOnlyPayload false for mixed/update/theme/empty/null payloads");
    }

    private static void testQiusuoParityBlocksAndToolFolding() {
        // 1. User 8-para single bubble clustering
        java.util.ArrayList<UiBlock> eightParas = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) eightParas.add(userPara("up:" + i, "u1", "para " + i));
        List<UiBlock> clusteredParas = UserClusterHelper.clusterUserBlocks(eightParas);
        check(clusteredParas.size() == 1 && clusteredParas.get(0) instanceof UserBubbleClusterBlock ubc
                && ubc.items().size() == 8,
            "8 user paragraphs cluster into 1 UserBubbleClusterBlock");
        check(ChatViewTypes.viewTypeFor(clusteredParas.get(0)) == ChatViewTypes.VT_USER_BUBBLE_CLUSTER,
            "UserBubbleClusterBlock maps to VT_USER_BUBBLE_CLUSTER");

        // Assistant paragraphs remain unclustered
        List<UiBlock> asstParas = UserClusterHelper.clusterUserBlocks(
            List.of(asstPara("ap:0", "a1", "p0"), asstPara("ap:1", "a1", "p1")));
        check(asstParas.size() == 2 && asstParas.get(0) instanceof ParagraphBlock,
            "assistant paragraphs stay unclustered");

        // 2. User 13-image 5+5+3 compact grid & click index preservation
        java.util.ArrayList<UiBlock> thirteenImgs = new java.util.ArrayList<>();
        for (int i = 0; i < 13; i++) thirteenImgs.add(img("ui:" + i, "u2", "user", "/tmp/" + i + ".png"));
        List<UiBlock> clusteredImgs = UserClusterHelper.clusterUserBlocks(thirteenImgs);
        check(clusteredImgs.size() == 1 && clusteredImgs.get(0) instanceof UserImageGridBlock uig
                && uig.images().size() == 13,
            "13 user images cluster into 1 UserImageGridBlock");
        check(ChatViewTypes.viewTypeFor(clusteredImgs.get(0)) == ChatViewTypes.VT_USER_IMAGE_GRID,
            "UserImageGridBlock maps to VT_USER_IMAGE_GRID");
        UserImageGridHelper.GridMetrics gm = UserImageGridHelper.computeGridMetrics(13, 1200, 170, 12);
        check(gm.cols() == 5 && gm.rows() == 3, "13 images produce 5+5+3 grid (cols=5, rows=3): " + gm);

        // 3. Single-tool unwrap (thinking + 1 tool)
        ToolEntry think = new ToolEntry("t0", "thinking", "", "558 字", "", "thought", "done");
        ToolEntry oneRead = new ToolEntry("t1", "tool", "read_file", "a.txt", "a.txt", "ok", "done");
        ToolGroupBlock singleWrap = new ToolGroupBlock("tg-single", "a1", "assistant", "1 个步骤", "", "done", false,
            List.of(think, oneRead));
        check(ToolGroupHeadHelper.isSingleToolUnwrap(singleWrap)
                && ToolGroupBinder.resolveGroupDisplayMode(singleWrap) == ToolGroupBinder.GroupDisplayMode.SINGLE_UNWRAP,
            "thinking + 1 tool -> isSingleToolUnwrap == true & GroupDisplayMode.SINGLE_UNWRAP");

        // 4. Category summary (8 read + 1 edit + 3 shell), expanded 其他 N 步, failure & foldRuns (step 13 not truncated!)
        java.util.ArrayList<ToolEntry> manyTools = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            manyTools.add(new ToolEntry("r" + i, "tool", "read_file", "/ws/img" + i + ".png", "/ws/img" + i + ".png", "ok", "done"));
        }
        manyTools.add(new ToolEntry("e0", "tool", "edit_file", "/ws/a.java", "/ws/a.java", "ok", "done"));
        for (int i = 0; i < 3; i++) {
            manyTools.add(new ToolEntry("s" + i, "tool", "run_command", "echo " + i, "echo " + i, "ok", "done"));
        }
        manyTools.add(new ToolEntry("w13", "tool", "write_file", "/ws/out13.txt", "/ws/out13.txt", "ok", "done"));
        manyTools.add(new ToolEntry("ask1", "tool", "ask_question", "ok?", "", "yes", "done"));
        ToolGroupBlock richGroup = new ToolGroupBlock("tg-many", "a1", "assistant", "", "", "done", false, manyTools);
        String collapsedSum = ToolGroupBinder.formatGroupSummary(richGroup, false, "/ws");
        check("读取 8 个文件 · 修改 2 个文件 · 运行 3 条命令 · 其他 1 步".equals(collapsedSum),
            "collapsed category summary includes 其他 1 步: " + collapsedSum);
        String expandedSum = ToolGroupBinder.formatGroupSummary(richGroup, true, "/ws");
        check(expandedSum.contains("其他 1 步"), "expanded summary includes 其他 1 步: " + expandedSum);

        // 2-tool groups MUST NOT fold in ToolStepBatchHelper.foldRuns
        List<ToolEntry> twoReadsWithThink = List.of(
            new ToolEntry("tk", "thinking", "", "50 字", "", "thought", "done"),
            new ToolEntry("r1", "tool", "read_file", "a.txt", "a.txt", "ok", "done"),
            new ToolEntry("r2", "tool", "read_file", "b.txt", "b.txt", "ok", "done")
        );
        List<ToolStepBatchHelper.FoldedStep> foldedTwoRead = ToolStepBatchHelper.foldRuns(twoReadsWithThink, "tg-2r");
        check(foldedTwoRead.size() == 3 && foldedTwoRead.stream().noneMatch(ToolStepBatchHelper.FoldedStep::isBatch),
            "foldRuns does NOT fold [think, read1, read2] (only 2 tools)");

        List<ToolEntry> twoShells = List.of(
            new ToolEntry("s1", "tool", "run_command", "ls", "ls", "ok", "done"),
            new ToolEntry("s2", "tool", "run_command", "pwd", "pwd", "ok", "done")
        );
        List<ToolStepBatchHelper.FoldedStep> foldedTwoShell = ToolStepBatchHelper.foldRuns(twoShells, "tg-2s");
        check(foldedTwoShell.size() == 2 && foldedTwoShell.stream().noneMatch(ToolStepBatchHelper.FoldedStep::isBatch),
            "foldRuns does NOT fold [shell1, shell2] (only 2 tools)");

        List<ToolStepBatchHelper.FoldedStep> folded = ToolStepBatchHelper.foldRuns(manyTools, "tg-many");
        check(folded.size() == 5, "foldRuns keeps all 14 steps across 5 folded/single groups: " + folded.size());
        check(folded.get(0).isBatch() && "读取 8 张图片".equals(ToolStepBatchHelper.batchSummaryLabel(folded.get(0))),
            "8 consecutive image reads fold into 读取 8 张图片");
        check(folded.get(2).isBatch() && "运行 3 条命令".equals(ToolStepBatchHelper.batchSummaryLabel(folded.get(2))),
            "3 consecutive shell runs fold into 运行 3 条命令");
        check(!folded.get(3).isBatch() && "write_file".equals(folded.get(3).entries().get(0).name()),
            "step 13 write_file is NOT truncated by old 12-step limit");

        // Collapsed 2-tool group with one background entry + one done entry must NOT emit settled category summary
        ToolGroupBlock bgAndDoneGroup = new ToolGroupBlock(
            "tg-bg-done", "a1", "assistant", "", "", "background", false,
            List.of(
                new ToolEntry("r1", "tool", "read_file", "/ws/a.txt", "/ws/a.txt", "ok", "done"),
                new ToolEntry("ag1", "tool", "invoke_subagent", "Researcher", "Researcher", "", "background")
            )
        );
        String bgCollapsedSum = ToolGroupHeadHelper.formatGroupSummary(bgAndDoneGroup, false, "/ws");
        check("委派 · Researcher".equals(bgCollapsedSum) && !bgCollapsedSum.contains("读取 1 个文件"),
            "collapsed 2-tool group with background entry emits active step summary instead of category count: " + bgCollapsedSum);

        // 5. Status labels ("失败" / "完成" / "○ 后台运行" / "状态未知" / "中断" / "已停止"), toggle glyph, & AgMarkBinder
        check("失败".equals(ToolStepContentFormatter.statusLabel("error"))
                && "完成".equals(ToolStepContentFormatter.statusLabel("done"))
                && "○ 后台运行".equals(ToolStepContentFormatter.statusLabel("background"))
                && "状态未知".equals(ToolStepContentFormatter.statusLabel("unknown"))
                && "中断".equals(ToolStepContentFormatter.statusLabel("interrupted"))
                && "已停止".equals(ToolStepContentFormatter.statusLabel("stopped")),
            "ToolStepContentFormatter statusLabel returns 失败/完成/○ 后台运行/状态未知/中断/已停止");
        check("\u25B6".equals(SkinRules.toggleTriGlyph(false)) && "\u25BC".equals(SkinRules.toggleTriGlyph(true)),
            "toggleTriGlyph uses ▶ / ▼ matching Web 02c-tool-timeline.js");

        // Rich body parser (update_steps checklist + edit_file diff via pure-JVM ToolStepPreview)
        String stepsJson = "{\"steps\":[{\"status\":\"done\",\"title\":\"一\"},{\"status\":\"in_progress\",\"title\":\"二\"},{\"status\":\"pending\",\"title\":\"三\"}]}";
        ha.chi.neo.ui.model.ToolStepPreview.ParsedSteps ps =
            ha.chi.neo.ui.model.ToolStepPreview.parseSteps("update_steps", stepsJson);
        check(ps != null && ps.done() == 1 && ps.total() == 3 && ps.restJson().isEmpty(),
            "ToolStepPreview.parseSteps parses lowercase steps JSON");
        check("1/3".equals(ha.chi.neo.ui.model.ToolStepPreview.summarizeStepsFallback("update_steps", stepsJson, stepsJson)),
            "ToolStepPreview.summarizeStepsFallback converts legacy raw JSON summary to 1/3");
        String editJson = "{\"Path\":\"a.css\",\"Target\":\"width: 38px;\",\"Replacement\":\"width: 34px;\"}";
        ha.chi.neo.ui.model.ToolStepPreview.ParsedDiff pd =
            ha.chi.neo.ui.model.ToolStepPreview.parseEditDiff("edit_file", editJson);
        check(pd != null && pd.lines().size() == 2
                && "del".equals(pd.lines().get(0).kind()) && "add".equals(pd.lines().get(1).kind())
                && pd.restJson().contains("\"Path\""),
            "ToolStepPreview.parseEditDiff builds del/add lines and preserves remaining Path param");

        // R-125: Head summary cache guard (same name/summary/cwd with different completion count must bypass cache) & default_api normalization
        String sharedTruncSum = "{\"steps\":[{\"status\":\"done\",\"title\":\"A\"},...";
        String steps1of2 = "{\"steps\":[{\"status\":\"done\",\"title\":\"A\"},{\"status\":\"pending\",\"title\":\"B\"}]}";
        String steps2of2 = "{\"steps\":[{\"status\":\"done\",\"title\":\"A\"},{\"status\":\"done\",\"title\":\"B\"}]}";
        ToolEntry st1 = new ToolEntry("us1", "tool", "update_steps", sharedTruncSum, steps1of2, "ok", "done");
        ToolEntry st2 = new ToolEntry("us2", "tool", "update_steps", sharedTruncSum, steps2of2, "ok", "done");
        ToolEntry stEmpty = new ToolEntry("us0", "tool", "update_steps", "", "", "ok", "done");
        ToolEntry stFormatted1 = new ToolEntry("us3", "tool", "update_steps", "1/2", steps1of2, "ok", "done");
        ToolEntry stFormatted2 = new ToolEntry("us4", "tool", "update_steps", "2/2", steps2of2, "ok", "done");
        ToolEntry normalRead = new ToolEntry("rd1", "tool", "default_api:read_file", "/ws/src/Main.java", "", "ok", "done");

        check(!ToolStepContentFormatter.canCacheStepHead(st1)
                && !ToolStepContentFormatter.canCacheStepHead(st2)
                && !ToolStepContentFormatter.canCacheStepHead(stEmpty)
                && ToolStepContentFormatter.stepHeadCacheKey(st1, "/ws", "shise", 1, 2, false) == null
                && ToolStepContentFormatter.stepHeadCacheKey(st2, "/ws", "shise", 1, 2, false) == null
                && ToolStepContentFormatter.stepHeadCacheKey(stEmpty, "/ws", "shise", 1, 2, false) == null,
            "R-125 input-dependent step heads explicitly disable HEAD_CACHE to prevent stale completion counts");
        check("1/2".equals(ToolStepContentFormatter.resolveStepHeadArg(st1, "/ws"))
                && "2/2".equals(ToolStepContentFormatter.resolveStepHeadArg(st2, "/ws"))
                && "".equals(ToolStepContentFormatter.resolveStepHeadArg(stEmpty, "/ws")),
            "R-125 resolveStepHeadArg outputs 1/2 vs 2/2 for identical truncated summary and empty for empty params");
        String ck1 = ToolStepContentFormatter.stepHeadCacheKey(stFormatted1, "/ws", "shise", 1, 2, false);
        String ck2 = ToolStepContentFormatter.stepHeadCacheKey(stFormatted2, "/ws", "shise", 1, 2, false);
        String ckRead = ToolStepContentFormatter.stepHeadCacheKey(normalRead, "/ws", "shise", 1, 2, false);
        check(ToolStepContentFormatter.canCacheStepHead(stFormatted1)
                && ToolStepContentFormatter.canCacheStepHead(normalRead)
                && ck1 != null && ck2 != null && !ck1.equals(ck2) && ckRead != null
                && "src/Main.java".equals(ToolStepContentFormatter.resolveStepHeadArg(normalRead, "/ws")),
            "R-125 formatted step summaries & normal tool summaries keep cache fast path with distinct keys");
        check("列目录".equals(ToolStepContentFormatter.toolVerb("default_api:ls"))
                && "更新步骤".equals(ToolStepContentFormatter.toolVerb("default_api:update_steps"))
                && "更新待办".equals(ToolStepContentFormatter.toolVerb("default_api:TodoWrite"))
                && "读取".equals(ToolStepContentFormatter.toolVerb("default_api:read_file"))
                && "ic_tool_search".equals(ToolStepContentFormatter.toolIconName("default_api:ls", ""))
                && "ic_tool_img".equals(ToolStepContentFormatter.toolIconName("default_api:read_file", "shot.png")),
            "R-125 ToolStepContentFormatter normalizes default_api: prefix consistently with ToolStepPreview");
        for (java.lang.reflect.Method m : ha.chi.neo.ui.widgets.ToolStepRichBodyHelper.class.getDeclaredMethods()) {
            String mn = m.getName();
            check(!"parseSteps".equals(mn) && !"parseEditDiff".equals(mn) && !"summarizeStepsFallback".equals(mn),
                "R-125 ToolStepRichBodyHelper must not duplicate pure-JVM preview parser: " + mn);
        }

        // Shell non-zero exit code badge parsing (matching Web 02b-tool-render.js shellExitNote)
        check("退出码 255".equals(ha.chi.neo.ui.widgets.ToolStepRichBodyHelper.shellExitNote(
                "run_command", "{\"CommandLine\":\"x\"}", "Command exited with code 255.\nCommand output:\nfail")),
            "shellExitNote parses non-zero exit code 255");
        check("".equals(ha.chi.neo.ui.widgets.ToolStepRichBodyHelper.shellExitNote(
                "run_command", "{\"CommandLine\":\"x\"}", "Command exited with code 0.\nCommand output:\nCommand exited with code 2")),
            "shellExitNote returns empty for exit code 0 even when body mentions non-zero");
        check("被 SIGKILL 终止".equals(ha.chi.neo.ui.widgets.ToolStepRichBodyHelper.shellExitNote(
                "bash", "{\"command\":\"x\"}", "Command was terminated by signal SIGKILL.")),
            "shellExitNote parses signal termination");
        check("".equals(ha.chi.neo.ui.widgets.ToolStepRichBodyHelper.shellExitNote(
                "read_file", "{\"Path\":\"a.txt\"}", "Command exited with code 2.")),
            "shellExitNote ignores non-shell tools");

        AgMarkBlock markDone = new AgMarkBlock("agm1", "a1", "assistant", "Researcher", "done", "");
        check(ChatViewTypes.viewTypeFor(markDone) == ChatViewTypes.VT_AG_MARK,
            "AgMarkBlock maps to VT_AG_MARK");
        check("ag_mark".equals(ChatViewTypes.typeLabel(ChatViewTypes.VT_AG_MARK)),
            "VT_AG_MARK typeLabel == ag_mark");
        check("← Researcher 完成".equals(AgMarkBinder.formatLabel(markDone)),
            "AgMarkBinder formats ← Researcher 完成");

        // Regression: real filename peek + thinking phase label + quota warn level + custom accent
        ToolStepBatchHelper.FoldedStep readBatch = new ToolStepBatchHelper.FoldedStep(
            true, "read", false, "k1",
            List.of(
                new ToolEntry("r1", "tool", "read_file", "3e42f4e0-23ff-4fac-ac0e-0...",
                    "{\"Path\":\"/data/user/0/ha.chi.neo/scratch/user_shot/left_web.png\"}", "ok", "done"),
                new ToolEntry("r2", "tool", "read_file", "QiusuoChatBlocksTest.java:605-665",
                    "{\"Path\":\"/ws/QiusuoChatBlocksTest.java:605-665\"}", "ok", "done")
            ), 0);
        check("left_web.png".equals(ToolStepBatchHelper.extractBatchPeek(readBatch, "/ws")),
            "extractBatchPeek extracts basename from inputPreview Path instead of truncated UUID summary");
        ToolStepBatchHelper.FoldedStep lineRangeBatch = new ToolStepBatchHelper.FoldedStep(
            true, "read", false, "k2",
            List.of(new ToolEntry("r3", "tool", "read_file", "QiusuoChatBlocksTest.java:605-665", "", "ok", "done")), 0);
        check("QiusuoChatBlocksTest.java".equals(ToolStepBatchHelper.extractBatchPeek(lineRangeBatch, "/ws")),
            "extractBatchPeek strips :start-end line range suffix");

        ChatState liveThinking = ChatState.initial(1L, "s1", "T").withDocument(
            new ha.chi.neo.ui.model.BlockReducer.Document(1, List.of(
                new ToolGroupBlock("tg1", "a1", "assistant", "", "", "running", true,
                    List.of(new ToolEntry("th1", "thinking", "思考过程", "100 字", "", "abc", "running")))
            ), Map.of()), true);
        ChatLiveFooterHelper.FooterState fsTh0 = ChatLiveFooterHelper.resolveState(
            liveThinking, ChatLiveFooterHelper.Phase.THINKING, 1L, List.of(), 1000L);
        ChatLiveFooterHelper.FooterState fsTh11 = ChatLiveFooterHelper.resolveState(
            liveThinking, ChatLiveFooterHelper.Phase.THINKING, 11L, List.of(), 11_000L);
        check("思考中".equals(fsTh0.label()) && "思考中 · 11s".equals(fsTh11.label()),
            "Phase.THINKING renders 思考中 (<3s) and 思考中 · 11s (>=3s): " + fsTh0.label() + " / " + fsTh11.label());

        check(ha.chi.neo.ui.shell.NativeContextBarView.resolveQuotaWarnLevel(
                new ha.chi.neo.ui.model.ComposerModels.QuotaBrief("5h 2%", "", 50.0, false, 2.0, 50.0)) == 0
            && ha.chi.neo.ui.shell.NativeContextBarView.resolveQuotaWarnLevel(
                new ha.chi.neo.ui.model.ComposerModels.QuotaBrief("5h 2%", "", 72.0, true, 2.0, 72.0)) == 1
            && ha.chi.neo.ui.shell.NativeContextBarView.resolveQuotaWarnLevel(
                new ha.chi.neo.ui.model.ComposerModels.QuotaBrief("5h 3%", "", 93.0, true, 3.0, 93.0)) == 2,
            "NativeContextBarView.resolveQuotaWarnLevel classifies <70 / 70..89 / >=90 matching Web");

        // Regression: vector chevron & Web-sized spin ring
        check(ha.chi.neo.ui.theme.SpinRingDrawable.RING_OUTER_DP >= 12f,
            "SpinRingDrawable outer diameter matches Web content-box 9px + 1.6px*2");
        check(ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(true, true, true, false, false, 1000L, 0L)
                && !ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(true, true, true, true, false, 1000L, 1025L)
                && ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(true, true, true, true, false, 1200L, 1025L)
                && ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(true, true, true, true, false, 1000L, 1480L)
                && !ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(true, true, true, true, true, 1000L, 1480L)
                && !ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(false, true, true, false, false, 1000L, 0L)
                && !ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(true, false, true, false, false, 1000L, 0L)
                && !ha.chi.neo.ui.theme.SpinRingDrawable.shouldScheduleOnDraw(true, true, false, false, false, 1000L, 0L),
            "SpinRingDrawable.shouldScheduleOnDraw self-heals first attached draw, watchdog & overlay resume while keeping idle 0-callback");
        check(ha.chi.neo.ui.theme.ToggleTriangleDrawable.sideDp(false) > ha.chi.neo.ui.theme.ToggleTriangleDrawable.sideDp(true),
            "ToggleTriangleDrawable provides consistent vector sizes for tool vs thinking");

        // Regression: CSS fixed line-height, inline-code size compensation & list indent
        check(Math.abs(RichTextFormatter.inlineCodeRelativeSize(true) - (0.86f / 0.96f)) < 1e-4f
                && Math.abs(RichTextFormatter.inlineCodeRelativeSize(false) - (0.86f / 0.93f)) < 1e-4f,
            "RichTextFormatter.inlineCodeRelativeSize compensates 0.96/0.93 size-adjust for CC Mono");
        check(Math.abs(RichTextFormatter.cssLineHeightRatio(true) - 1.78f) < 1e-4f
                && Math.abs(RichTextFormatter.cssLineHeightRatio(false) - 1.70f) < 1e-4f,
            "RichTextFormatter.cssLineHeightRatio matches Web 1.78 (serif) / 1.70 (sans)");
        check(ha.chi.neo.ui.widgets.ParagraphBindHelper.listExtraLeftDp(0, "•") == 9
                && ha.chi.neo.ui.widgets.ParagraphBindHelper.listExtraLeftDp(1, "•") == 30
                && ha.chi.neo.ui.widgets.ParagraphBindHelper.listExtraLeftDp(0, "1.") == 5
                && ha.chi.neo.ui.widgets.ParagraphBindHelper.listExtraLeftDp(0, "10.") == 0,
            "ParagraphBindHelper.listExtraLeftDp aligns every nesting level to Web 21dp step");
        check(RichTextFormatter.isFilePathLink("file:///data/user/0/ha.chi.neo/a.txt")
                && RichTextFormatter.isFilePathLink("/sdcard/hachineo/app.apk")
                && !RichTextFormatter.isFilePathLink("https://example.com")
                && !RichTextFormatter.isFilePathLink("conversation://abc"),
            "RichTextFormatter.isFilePathLink classifies local file links for accent + dashed underline");
        check(RichTextFormatter.isLocalPathCode("/data/user/0/ha.chi.neo/a.txt")
                && !RichTextFormatter.isLocalPathCode("feat/native-p0"),
            "RichTextFormatter.isLocalPathCode detects device absolute paths only");

        ha.chi.neo.ui.theme.ThemeTokens qsLight = ha.chi.neo.ui.theme.ThemePalettes.forWebSkin("qiusuo", "", false, 1.0f, false);
        ha.chi.neo.ui.theme.ThemeTokens agyAccent = ha.chi.neo.ui.theme.AccentAdjuster.applyCustomAccent(
            qsLight, "qiusuo", false, "#4285f4");
        check(agyAccent.accent == 0xFF1E6EF2 && agyAccent.accentBtn == 0xFF1E6EF2 && agyAccent.toolColor == qsLight.toolColor,
            "AccentAdjuster AGY blue (#4285f4) maps to #1e6ef2 and preserves toolColor");
    }

    private static void testR110NamedRefsAndReversibleCollapseContracts() throws Exception {
        // 1. Named view reference holders replace positional getChildAt protocols
        Class<?> permStateCls = Class.forName("ha.chi.neo.ui.chat.blocks.PermCardBinder$CardState");
        java.util.Set<String> permFields = new java.util.HashSet<>();
        for (java.lang.reflect.Field f : permStateCls.getDeclaredFields()) permFields.add(f.getName());
        check(permFields.containsAll(List.of(
                "warnIcon", "title", "toolLabel", "argLabel",
                "guardBox", "guardTitle", "guardText", "detail", "askForm", "actionsBox")),
            "R-110: PermCardBinder.CardState caches all named child views instead of positional getChildAt");

        Class<?> tgStateCls = Class.forName("ha.chi.neo.ui.chat.blocks.ToolGroupBinder$StyleState");
        java.util.Set<String> tgFields = new java.util.HashSet<>();
        for (java.lang.reflect.Field f : tgStateCls.getDeclaredFields()) tgFields.add(f.getName());
        check(tgFields.containsAll(List.of(
                "headCard", "chevron", "title", "summary", "statusView", "bodyBox", "thinkBody", "bodyCollapse")),
            "R-110: ToolGroupBinder.StyleState caches fixed head/body views and CollapsibleContent");

        Class<?> hdrStateCls = Class.forName("ha.chi.neo.ui.chat.blocks.MsgHeaderBinder$StyleState");
        java.util.Set<String> hdrFields = new java.util.HashSet<>();
        for (java.lang.reflect.Field f : hdrStateCls.getDeclaredFields()) hdrFields.add(f.getName());
        check(hdrFields.containsAll(List.of("dot", "label", "badge", "collapse")),
            "R-110: MsgHeaderBinder.StyleState caches named views and CollapsibleContent");

        Class<?> ftrStateCls = Class.forName("ha.chi.neo.ui.chat.blocks.MsgFooterBinder$StyleState");
        java.util.Set<String> ftrFields = new java.util.HashSet<>();
        for (java.lang.reflect.Field f : ftrStateCls.getDeclaredFields()) ftrFields.add(f.getName());
        check(ftrFields.containsAll(List.of("copyBtn", "secBtn", "markBtn", "delBtn", "meta", "collapse")),
            "R-110: MsgFooterBinder.StyleState caches named views and CollapsibleContent");

        // 2. Reversible collapse state machine (visible -> collapsed -> selection-only -> collapsed reassert -> restored)
        BlockShellFrame.CollapsibleContent cc = new BlockShellFrame.CollapsibleContent();
        check(!cc.isCollapsed() && !cc.shouldHideOnSelectionOnlyPayload(),
            "R-110 CollapsibleContent: starts uncollapsed");
        check(cc.resolveTransition(false) == BlockShellFrame.CollapsibleContent.Action.NO_CHANGE,
            "R-110 CollapsibleContent: visible -> visible is NO_CHANGE");
        check(cc.resolveTransition(true) == BlockShellFrame.CollapsibleContent.Action.COLLAPSE
                && cc.isCollapsed() && cc.shouldHideOnSelectionOnlyPayload(),
            "R-110 CollapsibleContent: visible -> collapsed transitions to COLLAPSE and locks selection-only hide");
        check(cc.resolveTransition(true) == BlockShellFrame.CollapsibleContent.Action.REASSERT_HIDDEN
                && cc.isCollapsed(),
            "R-110 CollapsibleContent: collapsed -> collapsed reasserts hidden after resetForBind without reallocating");
        check(cc.resolveTransition(false) == BlockShellFrame.CollapsibleContent.Action.RESTORE
                && !cc.isCollapsed() && !cc.shouldHideOnSelectionOnlyPayload(),
            "R-110 CollapsibleContent: collapsed -> visible symmetrically transitions to RESTORE");
        check(!cc.sync(null, true) && cc.isCollapsed() && cc.sync(null, false) && !cc.isCollapsed(),
            "R-110 CollapsibleContent: null-safe sync returns true only on RESTORE");

        // ToolGroupBinder reversible inline-body collapse decisions (including 50/200 virtualized steps)
        check(ToolGroupBinder.shouldCollapseInlineBody(ToolGroupBinder.GroupDisplayMode.THINK_ONLY, true, false, true),
            "R-110 ToolGroupBinder: THINK_ONLY always collapses bodyBox");
        check(!ToolGroupBinder.shouldCollapseInlineBody(ToolGroupBinder.GroupDisplayMode.SINGLE_UNWRAP, false, true, true),
            "R-110 ToolGroupBinder: SINGLE_UNWRAP always expands bodyBox even when virtualization enabled");
        check(ToolGroupBinder.shouldCollapseInlineBody(ToolGroupBinder.GroupDisplayMode.COLLAPSIBLE_GROUP, false, false, true),
            "R-110 ToolGroupBinder: collapsed group collapses bodyBox");
        check(!ToolGroupBinder.shouldCollapseInlineBody(ToolGroupBinder.GroupDisplayMode.COLLAPSIBLE_GROUP, true, false, true),
            "R-110 ToolGroupBinder: non-virtualized expanded group with items expands bodyBox");
        check(ToolGroupBinder.shouldCollapseInlineBody(ToolGroupBinder.GroupDisplayMode.COLLAPSIBLE_GROUP, true, true, true),
            "R-110 ToolGroupBinder: virtualized expanded group (50/200 steps) keeps inline bodyBox collapsed");
        check(ToolGroupBinder.shouldCollapseInlineBody(ToolGroupBinder.GroupDisplayMode.COLLAPSIBLE_GROUP, true, false, false),
            "R-110 ToolGroupBinder: expanded group with 0 items collapses inline bodyBox");

        // 3. Mixed refresh & selection payload contracts
        check(BlockBindContext.isSelectionOnlyPayload(List.of("sel"))
                && BlockBindContext.isSelectionOnlyPayload(List.of("sel", "sel")),
            "R-110 selection: pure selection payload recognized");
        check(!BlockBindContext.isSelectionOnlyPayload(List.of("sel", "upd"))
                && !BlockBindContext.isSelectionOnlyPayload(List.of("upd", "sel"))
                && !BlockBindContext.isSelectionOnlyPayload(List.of("sel", "theme"))
                && !BlockBindContext.isSelectionOnlyPayload(List.of("sel", BlockBindContext.PAYLOAD_STREAM_REVEAL))
                && !BlockBindContext.isSelectionOnlyPayload(List.of())
                && !BlockBindContext.isSelectionOnlyPayload(null),
            "R-110 mixed refresh: mixed/update/theme/stream_reveal payloads never skipped as selection-only");

        // 4. Duplicate click & pending->resolved/reuse renderKey contracts on PermCardStateHelper
        PermCardStateHelper.clearAllForTest();
        try {
            PermCardBlock p1Pending = new PermCardBlock("b-p1", "m1", "assistant", "perm-1", "run_command", "ls", "ls -la", "", false);
            PermCardBlock p2Pending = new PermCardBlock("b-p2", "m2", "assistant", "perm-2", "run_command", "ls", "ls -la", "", false);
            LiveStatusModels.PendingPermInfo liveP1 = new LiveStatusModels.PendingPermInfo(
                "perm-1", "run-1", "run_command", "run_command", "ls", "", "", "",
                List.of("once"), false, "", "", false, false, List.of());

            String kIdle = PermCardStateHelper.buildRenderKey(p1Pending, liveP1, false, false, null);
            String kDenyOpen = PermCardStateHelper.buildRenderKey(p1Pending, liveP1, true, false, null);
            String kSub = PermCardStateHelper.buildRenderKey(p1Pending, liveP1, false, true, null);
            String kOtherPerm = PermCardStateHelper.buildRenderKey(p2Pending, liveP1, false, false, null);
            check(!kIdle.equals(kDenyOpen) && !kIdle.equals(kSub) && !kIdle.equals(kOtherPerm),
                "R-110 perm renderKey: denyOpen, submitting, and recycled permId each invalidate renderKey");

            check(PermCardStateHelper.markSubmitting("run-1", "perm-1"),
                "R-110 duplicate click: first submit succeeds");
            check(!PermCardStateHelper.markSubmitting("run-1", "perm-1"),
                "R-110 duplicate click: second submit for same (runId, permId) blocked");
            check(PermCardStateHelper.isSubmitting("run-1", "perm-1")
                    && !PermCardStateHelper.isSubmitting("run-1", "perm-2"),
                "R-110 duplicate click: submitting lock is scoped per permId");
            check(PermCardStateHelper.markSubmitting("run-1", "perm-2"),
                "R-110 duplicate click: distinct permId can still submit");
            check(!PermCardStateHelper.markSubmitting("run-1", "") && !PermCardStateHelper.markSubmitting("run-1", null),
                "R-110 duplicate click: empty/null permId rejected");

            // Fallback with empty runId still blocks matching permId and clears cleanly when resolved
            check(PermCardStateHelper.markSubmitting("", "perm-3")
                    && PermCardStateHelper.isSubmitting("run-9", "perm-3"),
                "R-110 duplicate click: empty-runId submit guards matching permId even after runId arrives");
            PermCardStateHelper.clearSubmitting("run-9", "perm-3");
            check(!PermCardStateHelper.isSubmitting("run-9", "perm-3")
                    && PermCardStateHelper.markSubmitting("run-9", "perm-3"),
                "R-110 duplicate click: clearSubmitting unlocks retry/reuse cleanly");
        } finally {
            PermCardStateHelper.clearAllForTest();
        }

        // 5. Error/fallback reuse contracts (CircuitState + SafeBlockBinder.shouldUsePayload + CollapsibleContent)
        BlockShellFrame.CircuitState circuit = new BlockShellFrame.CircuitState();
        BlockShellFrame.CollapsibleContent rowCollapse = new BlockShellFrame.CollapsibleContent();
        circuit.resetForBind(true);
        check(rowCollapse.resolveTransition(true) == BlockShellFrame.CollapsibleContent.Action.COLLAPSE,
            "R-110 error reuse: row collapses before error");
        circuit.trip("perm_card", "fallback perm text", true);
        check(circuit.tripped && !circuit.contentVisible && circuit.fallbackVisible && circuit.devBadgeVisible,
            "R-110 error reuse: trip hides content and reveals fallback");
        check(!SafeBlockBinder.shouldUsePayload(true, circuit.tripped, true),
            "R-110 error reuse: tripped holder MUST reject bindPayload even for same blockId and force full bind");
        circuit.resetForBind(true);
        check(!circuit.tripped && circuit.contentVisible && !circuit.fallbackVisible && !circuit.devBadgeVisible,
            "R-110 error reuse: resetForBind clears tripped state before next healthy bind");
        check(rowCollapse.resolveTransition(true) == BlockShellFrame.CollapsibleContent.Action.REASSERT_HIDDEN,
            "R-110 error reuse: subsequent collapsed bind after resetForBind re-locks hidden state");
        check(rowCollapse.resolveTransition(false) == BlockShellFrame.CollapsibleContent.Action.RESTORE,
            "R-110 error reuse: subsequent visible bind symmetrically restores layout");
        circuit.resetForBind(false);
        check(circuit.tripped && !circuit.contentVisible && circuit.fallbackVisible,
            "R-110 error reuse: null contentView stays safely in fallback mode");
    }
}
