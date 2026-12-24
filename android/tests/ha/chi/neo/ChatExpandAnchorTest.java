package ha.chi.neo;

import ha.chi.neo.ui.chat.core.ChatExpandAnchorHelper;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.model.ToolPageBlock;
import ha.chi.neo.ui.model.UiBlock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 聊天折叠块展开/收起向下锚点、暂停贴底、焦点防劫持与竞态守卫纯 JVM 回归测试。
 */
public final class ChatExpandAnchorTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    private static String readRepoFile(String relPath) throws IOException {
        Path root = Path.of(System.getProperty("repo.root", "."));
        return Files.readString(root.resolve(relPath), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        testToggleCommitDecisionPrecedence();
        testUserExpandHoldAndReleasePolicy();
        testAnchorOffsetMathAndCodeCollapseClamp();
        testToggleAnchorStateMachineAndResampleClamp();
        testCommittedPageAnchor();
        testBlockMatchingAndRowPriority();
        testFocusScrollPolicy();
        testAutoOlderGuardAndUnscrollableContract();
        testWiringAndExistingContracts();
        System.out.println("PASS ChatExpandAnchorTest (" + checks + " checks)");
    }

    private static void testToggleCommitDecisionPrecedence() {
        check(ChatExpandAnchorHelper.decideToggleCommit(0, false, false, false, true)
                == ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD,
            "empty list delegates standard");
        check(ChatExpandAnchorHelper.decideToggleCommit(30, true, false, false, true)
                == ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD,
            "pendingInitialScrollToEnd takes precedence over toggle anchor");
        check(ChatExpandAnchorHelper.decideToggleCommit(30, true, true, false, true)
                == ChatExpandAnchorHelper.ExpandCommitAction.ANCHOR_TOGGLE,
            "anchored/hasMoreNewer mode allows toggle anchor even if pendingInitialScrollToEnd was true");
        check(ChatExpandAnchorHelper.decideToggleCommit(30, false, false, true, true)
                == ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD,
            "pendingPrependCommit handles combined prepend+toggle without double dispatch");
        check(ChatExpandAnchorHelper.decideToggleCommit(30, false, false, false, false)
                == ChatExpandAnchorHelper.ExpandCommitAction.DELEGATE_STANDARD,
            "no pending toggle blockId delegates standard");
        check(ChatExpandAnchorHelper.decideToggleCommit(30, false, false, false, true)
                == ChatExpandAnchorHelper.ExpandCommitAction.ANCHOR_TOGGLE,
            "pending toggle blockId on normal/streaming commit triggers ANCHOR_TOGGLE instead of SCROLL_BOTTOM");
    }

    private static void testUserExpandHoldAndReleasePolicy() {
        check(ChatExpandAnchorHelper.shouldKeepUserExpandHold(true, true, false, false),
            "idle expand that overflows viewport keeps hold (prevents 320dp slack re-stick)");
        check(ChatExpandAnchorHelper.shouldKeepUserExpandHold(true, false, true, false),
            "streaming expand keeps hold even before overflowing viewport");
        check(ChatExpandAnchorHelper.shouldKeepUserExpandHold(true, false, false, true),
            "pre-layout/pending-diff expand never drops hold before layout finishes");
        check(!ChatExpandAnchorHelper.shouldKeepUserExpandHold(true, false, false, false),
            "idle post-layout short chat with zero overflow releases hold naturally");
        check(!ChatExpandAnchorHelper.shouldKeepUserExpandHold(false, true, true, true),
            "no hold active always returns false");

        check(!ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(true, 0, true),
            "zero dy does not release hold");
        check(!ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(true, -12, true),
            "upward scroll does not release hold");
        check(!ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(true, 24, false),
            "downward scroll still far from bottom does not release hold");
        check(ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(true, 24, true),
            "downward scroll reaching tight bottom releases hold");
        check(!ChatExpandAnchorHelper.shouldReleaseExpandHoldOnScroll(false, 24, true),
            "inactive hold stays false");
    }

    private static void testAnchorOffsetMathAndCodeCollapseClamp() {
        // clipToPadding=false, paddingTop=28px, header at decoratedTop=10px -> offset = -18px
        check(ChatExpandAnchorHelper.computeAnchorOffsetPx(10, 28, false, true) == -18,
            "top-padding strip item preserves exact negative offset on expand");
        check(ChatExpandAnchorHelper.computeAnchorOffsetPx(10, 28, false, false) == -18,
            "top-header item preserves exact negative offset on collapse");

        // CodeBlockView expand button is at the bottom:
        check(ChatExpandAnchorHelper.computeAnchorOffsetPx(-600, 28, true, true) == -628,
            "code block expand preserves negative top offset so upper lines stay stationary");
        check(ChatExpandAnchorHelper.computeAnchorOffsetPx(-2500, 28, true, false) == 0,
            "code block collapse clamps off-screen top offset to 0 so block stays visible");
        check(ChatExpandAnchorHelper.computeAnchorOffsetPx(148, 28, true, false) == 120,
            "code block collapse keeps positive top offset unchanged");
    }

    private static void testToggleAnchorStateMachineAndResampleClamp() {
        ChatExpandAnchorHelper.ToggleAnchorState st = new ChatExpandAnchorHelper.ToggleAnchorState();
        check(!st.hasPending() && !st.isUserExpandHold(), "initial ToggleAnchorState is clean");

        // Streaming tool-group expand
        st.prepare("tg:1", true, -18, true, true);
        check(st.hasPending() && "tg:1".equals(st.pendingBlockId()) && st.hasPendingOffset(),
            "prepare stores pending blockId and offset");
        check(st.pendingTopOffset() == -18 && st.isUserExpandHold() && st.lastLiveStreaming(),
            "prepare expand preserves negative offset and activates hold");

        // Commit-time resample refreshes offset
        st.updateSampledOffset(-14);
        check(st.pendingTopOffset() == -14, "resample refreshes topOffset");

        // clearPending clears pending anchor without dropping userExpandHold
        st.clearPending();
        check(!st.hasPending() && !st.hasPendingOffset() && st.isUserExpandHold(),
            "clearPending keeps userExpandHold active after expand commit");

        // Code block collapse with in-flight diff keeps non-negative clamp across resample
        st.prepare("code:9", true, -2400, false, true, true);
        check(!st.isUserExpandHold(), "collapse releases userExpandHold");
        check(st.hasPending() && st.pendingTopOffset() == 0, "code collapse clamps initial offset to 0");
        st.updateSampledOffset(-2350);
        check(st.pendingTopOffset() == 0, "in-flight diff resample preserves non-negative clamp for code collapse");

        // In-place toggle does not leave a dangling pendingBlockId
        st.clearPending();
        st.onInPlaceToggle(true, true);
        check(!st.hasPending() && st.isUserExpandHold() && st.lastLiveStreaming(),
            "onInPlaceToggle activates hold without dangling pendingBlockId");

        // liveHint preserves live awareness during WAITING phase before st.liveStreaming() flips
        st.setLastLiveStreaming(false);
        st.setLiveHint(true);
        check(st.lastLiveStreaming(), "liveHint keeps effective live streaming true during liveness WAITING");
        st.setLiveHint(false);
        check(!st.lastLiveStreaming(), "clearing liveHint drops effective live streaming when idle");

        // resetAll clears everything for new session / jump-to-bottom
        st.prepare("tg:2", true, 200, true, true);
        st.setLiveHint(true);
        st.resetAll();
        check(!st.hasPending() && !st.isUserExpandHold() && !st.lastLiveStreaming(),
            "resetAll clears pending anchor, hold, liveHint, and streaming flag");
    }

    private static ToolStepRowBlock pageRow(String group, int start) {
        String key = group + ":" + start;
        return new ToolStepRowBlock(group + "#step:" + key, "m", "assistant", group, key, false, "", false,
            List.of(), start, false, false, List.of());
    }

    private static void testCommittedPageAnchor() {
        var state = new ChatExpandAnchorHelper.ToggleAnchorState();
        var header = new ToolGroupBlock("g", "m", "assistant", "", "", "done", true, List.of());
        var older = new ToolPageBlock("older", "m", "assistant", "g", true, 201, 201, 251, 0L);
        var other = pageRow("g2", 0);
        List<UiBlock> winning = List.of(other, header, older, pageRow("g", 201), pageRow("g", 202));

        state.prepare(header.blockId(), true, -17, true, false);
        state.prepareToolPage("g", true);
        state.updateSampledOffset(-30);
        check(state.hasPending() && state.hasPendingOffset() && state.pendingTopOffset() == 0 && state.isUserExpandHold(),
            "page turn replaces the sampled header offset with a fixed top offset and holds autoscroll");
        check(state.resolveBlockIndex(List.of(header, pageRow("g", 200))) == 1 && state.resolveBlockIndex(winning) == 3,
            "tail append replaces the projected first row; winning list skips other groups, header and button");
        check(state.resolveBlockIndex(List.of(other, header, older)) == -1,
            "missing page rows must not fall back to the group header or button");

        state.prepare(header.blockId(), true, 12, true, false);
        state.updateSampledOffset(-8);
        check(state.resolveBlockIndex(winning) == 1 && state.pendingTopOffset() == -8,
            "ordinary toggle after page turn anchors the exact block with its resampled offset");
        state.prepareToolPage("g", true);
        state.clearPending();
        check(!state.hasPending() && state.resolveBlockIndex(winning) == -1 && state.isUserExpandHold(),
            "clearing the one-shot page target does not drop the existing expand hold");
    }

    private static void testBlockMatchingAndRowPriority() {
        ToolEntry thinkWithId = new ToolEntry("th1", "thinking", "thinking", "思考 1k", "", "详情", "done");
        ToolEntry thinkNoId = new ToolEntry("", "thinking", "thinking", "思考 200", "", "内容", "done");
        ToolEntry cmd1 = new ToolEntry("c1", "tool", "bash", "ls", "", "ok", "done");
        ToolEntry cmd2 = new ToolEntry("", "tool", "bash", "pwd", "", "/tmp", "done");

        ToolGroupBlock expandedGroup = new ToolGroupBlock(
            "tg1", "m1", "assistant", "5 个步骤", "", "done", true, List.of(thinkWithId, cmd1, cmd2)
        );
        ToolStepRowBlock singleStepRow = new ToolStepRowBlock(
            "tg1#step:th1", "m1", "assistant", "tg1", "th1", false, "", false,
            List.of(thinkWithId), 0, true, false, List.of()
        );
        ToolStepRowBlock batchStepRow = new ToolStepRowBlock(
            "tg1#step:tg1:run:shell:c1", "m1", "assistant", "tg1", "tg1:run:shell:c1", true, "shell", false,
            List.of(cmd1, cmd2), 1, false, true, List.of("c1")
        );
        ToolGroupBlock standaloneThink = new ToolGroupBlock(
            "tg_think", "m2", "assistant", "思考过程", "", "done", false, List.of(thinkNoId)
        );
        ToolGroupBlock singleUnwrapNoId = new ToolGroupBlock(
            "tg_single", "m3", "assistant", "1 个步骤", "", "done", false, List.of(cmd2)
        );
        ParagraphBlock prose = new ParagraphBlock("p1", "m1", "assistant", "body", 0, 0, "", false, "hello", List.of());

        // Step rows match exact row and do NOT match parent ToolGroupBlock via matchesToolStepOnRow
        check(ChatExpandAnchorHelper.matchesToolStepOnRow(singleStepRow, "th1"),
            "single virtualized step matches by stepKey");
        check(!ChatExpandAnchorHelper.matchesToolStepOnRow(expandedGroup, "th1"),
            "matchesToolStepOnRow skips parent ToolGroupBlock so row takes priority");
        check(ChatExpandAnchorHelper.matchesToolStepOnRow(batchStepRow, "tg1:run:shell:c1"),
            "batch row matches by batch key");
        check(ChatExpandAnchorHelper.matchesToolStepOnRow(batchStepRow, "c1"),
            "batch sub-item with id matches owning batch row");
        check(ChatExpandAnchorHelper.matchesToolStepOnRow(batchStepRow, "tg1:run:shell:c1:1"),
            "batch sub-item without id matches by batchKey:index prefix");
        check(!ChatExpandAnchorHelper.matchesToolStepOnRow(singleStepRow, "c1"),
            "unrelated step row does not match");

        // Fallback group matching for standalone thinking and single-unwrap
        check(ChatExpandAnchorHelper.matchesToolStepOnGroup(standaloneThink, "tg_think"),
            "standalone thinking without entry id matches by group blockId");
        check(ChatExpandAnchorHelper.matchesToolStepOnGroup(singleUnwrapNoId, "tg_single:0"),
            "single-unwrap step without entry id matches by blockId:0 prefix");
        check(!ChatExpandAnchorHelper.matchesToolStepEntry(prose, "p1"),
            "paragraph block never matches tool step entry");

        // 空 stepKey / 空 blockId 不得误匹配 ":foo" 形式 entryId（PBT P2 回归）
        ToolStepRowBlock emptyKeyRow = new ToolStepRowBlock(
            "row-empty", "m1", "assistant", "tg1", "", false, "", false,
            List.of(), 0, true, false, List.of()
        );
        ToolGroupBlock emptyIdGroup = new ToolGroupBlock(
            "", "m1", "assistant", "0 个步骤", "", "done", false, List.of()
        );
        check(!ChatExpandAnchorHelper.matchesToolStepOnRow(emptyKeyRow, ":foo"),
            "empty stepKey never matches leading-colon entryId");
        check(!ChatExpandAnchorHelper.matchesToolStepOnGroup(emptyIdGroup, ":foo"),
            "empty blockId never matches leading-colon entryId");

        // Agents strip matching: virtualized last row first, collapsed/single-unwrap group fallback
        check(!ChatExpandAnchorHelper.matchesAgentsStripOnStepRow(singleStepRow, "tg1"),
            "non-last step row does not own agents strip");
        check(ChatExpandAnchorHelper.matchesAgentsStripOnStepRow(batchStepRow, "tg1"),
            "last step row owns agents strip for virtualized group");
        check(!ChatExpandAnchorHelper.matchesAgentsStripOnStepRow(batchStepRow, "other"),
            "last step row ignores other group ids");
        check(ChatExpandAnchorHelper.matchesAgentsStripOnGroup(expandedGroup, "tg1"),
            "group fallback matches owning groupBlockId");
    }

    private static void testFocusScrollPolicy() {
        check(ChatExpandAnchorHelper.shouldAllowFocusScroll(true),
            "editable focus (PermCard EditText) keeps focus scrolling");
        check(!ChatExpandAnchorHelper.shouldAllowFocusScroll(false),
            "non-editable focus (MsgFooter/CodeBlock buttons) must not hijack layout or scroll");
    }

    private static void testAutoOlderGuardAndUnscrollableContract() throws IOException {
        ChatPaginationController.AutoOlderGuard g = new ChatPaginationController.AutoOlderGuard();
        // Normal scrollable chat resting at top: canScrollUp=false, canScrollDown=true -> MUST NOT trigger
        check(!g.canTrigger(false, true), "Audit4 P1-4: scrollable chat resting at top must not auto-fetch older");
        check(!g.canTrigger(true, false), "Audit4 P1-4: scrollable chat resting at bottom must not auto-fetch older");
        check(!g.canTrigger(true, true), "Audit4 P1-4: mid-list scrollable chat must not auto-fetch older");
        check(g.canTrigger(false, false), "Audit4 P1-4: truly unscrollable chat allows auto-fetch");

        // Cap at 3 consecutive auto-older loads when pages keep advancing
        for (int i = 0; i < 3; i++) {
            check(g.canTrigger(false, false), "Audit4 P1-4: auto-older load #" + (i + 1) + " allowed");
            g.onTriggered(10 + i * 5, "c" + i);
            g.onPageResult(15 + i * 5, "c" + (i + 1));
        }
        check(!g.canTrigger(false, false) && g.count() == 3, "Audit4 P1-4: auto-older caps at 3 consecutive loads");

        // Reset restores budget (e.g. user scroll or session switch)
        g.reset();
        check(g.canTrigger(false, false) && g.count() == 0 && !g.isHalted(), "Audit4 P1-4: reset restores budget");

        // 0-block older page immediately halts
        g.onTriggered(10, "c10");
        g.onPageResult(10, "c9");
        check(g.isHalted() && !g.canTrigger(false, false), "Audit4 P1-4: 0-block older page immediately halts auto-older");

        // Unchanged cursor immediately halts even if blockCount grew from live tail
        g.reset();
        g.onTriggered(10, "c10");
        g.onPageResult(12, "c10");
        check(g.isHalted() && !g.canTrigger(false, false), "Audit4 P1-4: stalled cursor immediately halts auto-older");

        String pgSrc = readRepoFile("android/java/ha/chi/neo/ui/chat/core/ChatPaginationController.java");
        check(pgSrc.contains("recyclerView.canScrollVertically(-1) || recyclerView.canScrollVertically(1)"),
            "Audit4 P1-4: maybeLoadOlderIfUnscrollable checks both vertical scroll directions");
    }

    private static void testWiringAndExistingContracts() throws IOException {
        check(ChatPaginationController.STICK_BOTTOM_SLACK_DP == 320,
            "preserves STICK_BOTTOM_SLACK_DP == 320 contract");

        String chatViewSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeChatView.java");
        check(chatViewSrc.contains("ChatExpandAnchorHelper.ChatLinearLayoutManager"),
            "NativeChatView installs ChatLinearLayoutManager");
        check(chatViewSrc.contains("layoutHelper.onToggleToolGroup(blockId)")
                && chatViewSrc.contains("layoutHelper.onInPlaceCodeToggled(blockId, expanded)")
                && chatViewSrc.contains("layoutHelper.onInPlaceToolStepToggled(entryId, expanded)")
                && chatViewSrc.contains("layoutHelper.onInPlaceAgentsStripToggled(blockId, expanded)"),
            "NativeChatView wires all 4 expand/collapse callbacks through NativeChatLayoutHelper");

        String adapterSrc = readRepoFile("android/java/ha/chi/neo/ui/chat/core/ChatAdapter.java");
        check(adapterSrc.contains("notifyBlockUpdatedAsync") && adapterSrc.contains("hasPendingCommit()"),
            "ChatAdapter exposes async diff dispatch status and pending-commit guard");

        String pgSrc = readRepoFile("android/java/ha/chi/neo/ui/chat/core/ChatPaginationController.java");
        check(pgSrc.contains("ToggleAnchorState") && pgSrc.contains("decideToggleCommit")
                && pgSrc.contains("shouldKeepUserExpandHold"),
            "ChatPaginationController integrates toggle anchor and expand hold state");

        String helperSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeChatLayoutHelper.java");
        check(helperSrc.contains("pagination.setHasMoreOlder(s.hasMoreOlder(), s.oldestCursor())"),
            "P2 #7: NativeChatLayoutHelper passes oldestCursor to 2-arg setHasMoreOlder");
        String ctrlSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeChatController.java");
        check(ctrlSrc.contains("if (cur.loadingInitial() || cur.loadingOlder()) { if (onFailUi != null) onFailUi.run(); return; }"),
            "P2 #8: NativeChatController busy early-return calls onFailUi instead of onDoneUi");
    }
}
