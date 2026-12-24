package ha.chi.neo.ui.shell;

import android.content.SharedPreferences;

import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.composer.DraftStore;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.PageWindowReducer;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.store.Store;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证 /clear 与 /new 斜杠命令语义彻底分离（无冲突）：
 * 1. 仅严格独立命令行匹配（大小写不敏感），绝不误拦截正文或带引用的消息；
 * 2. /new 保留当前会话并缓存进 pageCache，仅开启新对话并提示「已开启新对话」；
 * 3. /clear 走专属 onClearCurrentChat()、清草稿与留底、驱逐 pageCache 且绝不回写缓存、重置全部会话状态；
 * 4. 保留当前项目绑定与空会话 /clear 边界安全。
 */
public final class ClearVsNewSlashCommandTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        testSlashClassifier();
        testRouterDispatchesClearVsNewSeparately();
        testChatControllerCacheClearVsPreserve();
        testWorkspaceControllerDraftAndProjectHelpers();
        testClearActiveRunFallbackAndBusyBackoff();
        testCompactingClearedOnNonStreamingPageRefresh();
        System.out.println("PASS ClearVsNewSlashCommandTest (" + checks + " assertions)");
    }

    private static void testSlashClassifier() {
        check(NativeWorkspaceComposerRouter.classifySessionSlashCommand("/clear")
                == NativeWorkspaceComposerRouter.LocalSlashAction.CLEAR_CHAT,
            "/clear matches CLEAR_CHAT");
        check(NativeWorkspaceComposerRouter.classifySessionSlashCommand("  /CLEAR \t\n")
                == NativeWorkspaceComposerRouter.LocalSlashAction.CLEAR_CHAT,
            "trimmed uppercase /CLEAR matches CLEAR_CHAT");
        check(NativeWorkspaceComposerRouter.classifySessionSlashCommand("/Clear")
                == NativeWorkspaceComposerRouter.LocalSlashAction.CLEAR_CHAT,
            "mixed case /Clear matches CLEAR_CHAT");

        check(NativeWorkspaceComposerRouter.classifySessionSlashCommand("/new")
                == NativeWorkspaceComposerRouter.LocalSlashAction.NEW_CHAT,
            "/new matches NEW_CHAT");
        check(NativeWorkspaceComposerRouter.classifySessionSlashCommand(" \n/NEW  ")
                == NativeWorkspaceComposerRouter.LocalSlashAction.NEW_CHAT,
            "trimmed uppercase /NEW matches NEW_CHAT");

        for (String nonCmd : new String[] {
            "", "   ", "please /clear this", "/clear extra", "/clearer",
            "please /new chat", "/new topic", "/newer",
            "> quoted text\n\n/clear", "> quoted text\n\n/new",
            "/compact", "/model gpt-5"
        }) {
            check(NativeWorkspaceComposerRouter.classifySessionSlashCommand(nonCmd)
                    == NativeWorkspaceComposerRouter.LocalSlashAction.NONE,
                "non-standalone text must NOT match session slash command: [" + nonCmd + "]");
        }
        check(NativeWorkspaceComposerRouter.classifySessionSlashCommand(null)
                == NativeWorkspaceComposerRouter.LocalSlashAction.NONE,
            "null text returns NONE");
    }

    private static void testRouterDispatchesClearVsNewSeparately() throws Exception {
        DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
        ComposerView fakeComposer = allocate(ComposerView.class);
        setField(fakeComposer, "draftStore", drafts);

        List<String> events = new ArrayList<>();
        List<String> toasts = new ArrayList<>();
        boolean[] destroyed = { false };
        String[] curSid = { "sess-active-1" };

        NativeWorkspaceComposerRouter.Host host = new NativeWorkspaceComposerRouter.Host() {
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public boolean isDestroyed() { return destroyed[0]; }
            @Override public LiveStatusModels.ActiveRunInfo activeRunForCurrent() { return null; }
            @Override public LiveStatusModels.PendingPermInfo findPendingPerm(String permId) { return null; }
            @Override public void onSwitchToNewChat() { events.add("NEW:" + curSid[0]); }
            @Override public void onClearCurrentChat() { events.add("CLEAR:" + curSid[0]); }
            @Override public void tryAdoptFromSnapshot() {}
            @Override public void syncStripsAndDrawer() {}
            @Override public void toast(String msg) { toasts.add(msg); }
        };

        NativeWorkspaceComposerRouter router = new NativeWorkspaceComposerRouter(
            null, null, noopExecutor(), null, fakeComposer, null, null, host);

        // 1. /new & /NEW invoke onSwitchToNewChat (NOT onClearCurrentChat), dropLost, invoke onAccepted, toast "已开启新对话"
        drafts.keepSent("sess-active-1", "/new", List.of(), "idem-new-1");
        AtomicInteger accNew = new AtomicInteger();
        AtomicInteger failNew = new AtomicInteger();
        router.onSendMessage("  /NEW ", List.of(), "idem-new-1", "auto", accNew::incrementAndGet, failNew::incrementAndGet);
        check(events.equals(List.of("NEW:sess-active-1")), "/NEW routes exclusively to onSwitchToNewChat: " + events);
        check(toasts.equals(List.of("已开启新对话")), "/NEW toasts 已开启新对话: " + toasts);
        check(accNew.get() == 1 && failNew.get() == 0, "/NEW invokes onAccepted once and never onFailed");
        check(drafts.getAliveLostList("sess-active-1").isEmpty(), "/NEW drops lost record for idem-new-1");

        // 2. /clear & /CLEAR invoke onClearCurrentChat (NOT onSwitchToNewChat), dropLost, invoke onAccepted
        events.clear();
        toasts.clear();
        drafts.keepSent("sess-active-1", "/CLEAR", List.of(), "idem-clr-1");
        AtomicInteger accClr = new AtomicInteger();
        AtomicInteger failClr = new AtomicInteger();
        router.onSendMessage("\t/CLEAR\n", List.of(), "idem-clr-1", "auto", accClr::incrementAndGet, failClr::incrementAndGet);
        check(events.equals(List.of("CLEAR:sess-active-1")), "/CLEAR routes exclusively to onClearCurrentChat: " + events);
        check(toasts.isEmpty(), "/CLEAR delegates distinct toast to host.onClearCurrentChat instead of 已开启新对话: " + toasts);
        check(accClr.get() == 1 && failClr.get() == 0, "/CLEAR invokes onAccepted once and never onFailed");
        check(drafts.getAliveLostList("sess-active-1").isEmpty(), "/CLEAR drops lost record for idem-clr-1");

        // 3. Destroyed host blocks /clear and /new and notifies onFailed once
        events.clear();
        destroyed[0] = true;
        AtomicInteger accDead = new AtomicInteger();
        AtomicInteger failDead = new AtomicInteger();
        router.onSendMessage("/clear", List.of(), "idem-dead", "auto", accDead::incrementAndGet, failDead::incrementAndGet);
        check(events.isEmpty() && accDead.get() == 0 && failDead.get() == 1,
            "destroyed host does not execute /clear and invokes onFailed once");

        // 4. Non-standalone text containing /clear or quote + /clear is NOT intercepted as /clear
        AtomicInteger accPlain = new AtomicInteger();
        AtomicInteger failPlain = new AtomicInteger();
        router.onSendMessage("please /clear this buffer", List.of(), "idem-plain", "auto", accPlain::incrementAndGet, failPlain::incrementAndGet);
        router.onSendMessage("> quoted\n\n/clear", List.of(), "idem-quote", "auto", accPlain::incrementAndGet, failPlain::incrementAndGet);
        check(events.isEmpty() && accPlain.get() == 0 && failPlain.get() == 2,
            "non-standalone /clear messages bypass local slash intercept and enter normal send guard");
    }

    private static void testChatControllerCacheClearVsPreserve() throws Exception {
        NativeSessionPage keepPage = new NativeSessionPage(
            "s-keep", "保留的会话", "/ws/proj", 1,
            List.of(new ParagraphBlock("b1", "m1", "assistant", "body", 0, 0, "", false, "hello keep", List.of())),
            "0:0", false, 0L, "", Map.of(), "", 0L, 12345, 999L, 88);
        ChatState keepState = ChatState.initial(10L, "s-keep", "保留的会话").withInitialPage(keepPage);

        NativeSessionPage otherPage = new NativeSessionPage(
            "s-other", "其他会话", "/ws", 1,
            List.of(new ParagraphBlock("bo", "mo", "assistant", "body", 0, 0, "", false, "hello other", List.of())),
            "0:0", false, 0L, "", Map.of());

        Store<ChatState> store = new Store<>(keepState);
        SessionPageCache cache = new SessionPageCache();
        cache.put("s-other", otherPage);
        SessionAuxCache aux = new SessionAuxCache();
        aux.bindBookmarkForMsg("s-keep", "m1", new DrawerModels.BookmarkItem("bm1", "s-keep", "保留的会话", "m1", 0L, 0, "hello", "", 1L));
        ChatLivenessTracker liveness = new ChatLivenessTracker();
        liveness.setTrackedRunId("run-keep", true);

        NativeChatController ctrl = allocate(NativeChatController.class);
        ChatFrameBatcher.FrameScheduler noopSched = new ChatFrameBatcher.FrameScheduler() {
            @Override public void schedule(Runnable frameTask) {}
            @Override public void cancel() {}
        };
        ChatFrameBatcher batcher = new ChatFrameBatcher(store, noopSched, (g, s, f, a, r, ag) -> {});
        NativeChatStreamHelper streamHelper = new NativeChatStreamHelper(
            null, null, noopExecutor(), store, aux, cache, liveness, batcher,
            new NativeChatStreamHelper.Host() {
                @Override public long viewGenCounter() { return 0L; }
                @Override public boolean isDestroyed() { return true; }
                @Override public ha.chi.neo.ui.theme.NativeTheme theme() { return null; }
                @Override public NativeChatController.GlobalListener globalListener() { return null; }
                @Override public void notifyLivenessChanged() {}
                @Override public void refreshCurrentSilent(long g, String s) {}
            }, 120, 30);

        setField(ctrl, "store", store);
        setField(ctrl, "pageCache", cache);
        setField(ctrl, "aux", aux);
        setField(ctrl, "liveness", liveness);
        setField(ctrl, "batcher", batcher);
        setField(ctrl, "streamHelper", streamHelper);
        setField(ctrl, "viewGenCounter", 10L);
        setField(ctrl, "switchedMixedViewGen", -1L);
        setField(ctrl, "destroyed", false);

        // 1. /new (openNewConversation) MUST preserve s-keep into pageCache
        ctrl.openNewConversation();
        ChatState afterNew = store.getState();
        check(cache.get("s-keep") != null, "/new openNewConversation saves s-keep into pageCache");
        check(cache.get("s-other") != null, "/new keeps unrelated s-other in pageCache");
        check(afterNew.sessionId().isEmpty() && "新对话".equals(afterNew.title()) && afterNew.blocks().isEmpty()
                && ContextUsageState.EMPTY.equals(afterNew.contextUsage()) && afterNew.viewGen() == 11L,
            "/new transitions UI to fresh blank state with incremented viewGen");
        check(liveness.trackedRunId().isEmpty() && !ctrl.isMessageBookmarked("m1"),
            "/new resets liveness and aux cache");

        // 2. /clear (clearAndOpenNewConversation) MUST evict s-clear and MUST NOT save current blocks back into pageCache
        NativeSessionPage clearPage = new NativeSessionPage(
            "s-clear", "待清空会话", "/ws/proj", 1,
            List.of(new ParagraphBlock("bc", "mc", "assistant", "body", 0, 0, "", false, "secret draft", List.of())),
            "0:0", false, 0L, "", Map.of(), "", 0L, 24000, 1500L, 222);
        cache.put("s-clear", clearPage);
        store.setState(ChatState.initial(11L, "s-clear", "待清空会话").withInitialPage(clearPage));
        liveness.setTrackedRunId("run-clear", true);
        aux.bindBookmarkForMsg("s-clear", "mc", new DrawerModels.BookmarkItem("bmc", "s-clear", "待清空会话", "mc", 0L, 0, "secret", "", 2L));

        ctrl.clearAndOpenNewConversation("s-clear");
        ChatState afterClear = store.getState();
        check(cache.get("s-clear") == null, "/clear MUST evict s-clear from pageCache and NOT write it back");
        check(cache.get("s-keep") != null && cache.get("s-other") != null,
            "/clear preserves unrelated sessions in pageCache");
        check(afterClear.sessionId().isEmpty() && "新对话".equals(afterClear.title()) && afterClear.blocks().isEmpty()
                && ContextUsageState.EMPTY.equals(afterClear.contextUsage())
                && afterClear.lastRunDurationMs() == 0L && afterClear.lastRunOutputTokens() == 0
                && afterClear.viewGen() == 12L,
            "/clear resets ChatState to completely blank initial state (0 blocks, EMPTY context usage, title 新对话)");
        check(liveness.trackedRunId().isEmpty() && !ctrl.isMessageBookmarked("mc"),
            "/clear resets liveness and aux cache");

        // 3. /clear on an already-blank chat safely resets liveness & bumps viewGen without NPE
        liveness.setTrackedRunId("run-blank", true);
        ctrl.clearAndOpenNewConversation("");
        check(store.getState().sessionId().isEmpty() && store.getState().viewGen() == 13L
                && liveness.trackedRunId().isEmpty(),
            "/clear on blank conversation cleanly resets liveness and bumps viewGen");
    }

    private static void testWorkspaceControllerDraftAndProjectHelpers() {
        // 1. DraftStore cleanup removes both saved draft and alive pendingLost for target sid only
        DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
        drafts.saveDraft("s-clear", "half typed text", List.of());
        drafts.keepSent("s-clear", "pending msg", List.of(), "idem-1");
        drafts.saveDraft("s-clear", "new half typed", List.of());
        drafts.saveDraft("s-other", "keep me", List.of());
        drafts.saveDraft("", "blank draft", List.of());

        NativeWorkspaceController.clearSessionDraft(drafts, "s-clear");
        check(drafts.get("s-clear") == null && drafts.getAliveLostList("s-clear").isEmpty(),
            "clearSessionDraft completely wipes draft and lost slots for s-clear");
        check(drafts.get("s-other") != null && "keep me".equals(drafts.get("s-other").text()),
            "clearSessionDraft leaves unrelated s-other draft untouched");

        NativeWorkspaceController.clearSessionDraft(drafts, "");
        check(drafts.get("") == null, "clearSessionDraft clears blank '' draft slot cleanly");

        // 2. Project binding preservation across /clear
        WorkspaceProjectBinding binding = new WorkspaceProjectBinding();
        binding.applyProjectsSnapshot(List.of(
            new NativeDrawerClient.ProjectItem("p-alpha", "Alpha", "/ws/alpha", ""),
            new NativeDrawerClient.ProjectItem("p-beta", "Beta", "/ws/beta", "")
        ), "/ws");

        var fromSession = NativeWorkspaceController.resolvePreservedProjectForClear(binding, "s-1", "/ws/alpha/src");
        check(fromSession.present() && "p-alpha".equals(fromSession.id())
                && "/ws/alpha".equals(fromSession.path()) && "Alpha".equals(fromSession.name()),
            "/clear inside project-bound session preserves that project binding");

        var fromDefaultWs = NativeWorkspaceController.resolvePreservedProjectForClear(binding, "s-2", "/ws");
        check(!fromDefaultWs.present(), "/clear inside default workspace returns NONE project binding");

        binding.setDraftProject("p-beta", "/ws/beta", "Beta");
        var fromBlankProj = NativeWorkspaceController.resolvePreservedProjectForClear(binding, "", "/ws/beta");
        check(fromBlankProj.present() && "p-beta".equals(fromBlankProj.id()) && "Beta".equals(fromBlankProj.name()),
            "/clear inside blank chat preserves its bound draft project");

        binding.clearDraftProject();
        var fromBlankDefault = NativeWorkspaceController.resolvePreservedProjectForClear(binding, "", "/ws");
        check(!fromBlankDefault.present(), "/clear inside unbound blank chat returns NONE");
    }

    private static void testClearActiveRunFallbackAndBusyBackoff() {
        // 1. Pre-adoption /clear falls back to active run's sessionId when ChatState.sessionId is still empty
        LiveStatusModels.ActiveRunInfo liveRun = new LiveStatusModels.ActiveRunInfo(
            "run-new-1", "cid-1", "sess-pre-adopt", "hi", "/ws", "", 1000L, false, false, "auto", List.of(), List.of()
        );
        check("sess-pre-adopt".equals(NativeWorkspaceController.resolveClearSessionId("", liveRun)),
            "resolveClearSessionId falls back to run.sessionId() before adoption");
        check("sess-adopted".equals(NativeWorkspaceController.resolveClearSessionId("sess-adopted", liveRun)),
            "resolveClearSessionId prefers adopted currentSessionId over run.sessionId()");
        check("".equals(NativeWorkspaceController.resolveClearSessionId("", null)),
            "resolveClearSessionId returns empty string when neither sid nor run exists");

        // 2. OpResult.busy() classifies HTTP 409 busy vs non-busy 404/500/exists accurately
        check(new NativeDrawerClient.OpResult(false, 409, "这个会话正在生成中。").busy(),
            "HTTP 409 generating error is classified as busy");
        check(new NativeDrawerClient.OpResult(false, 409, "Session is still running").busy(),
            "HTTP 409 localized error is classified as busy");
        check(new NativeDrawerClient.OpResult(false, "busy").busy(),
            "2-arg busy error is classified as busy");
        check(!new NativeDrawerClient.OpResult(true, 200, "").busy(),
            "ok OpResult is not busy");
        check(!new NativeDrawerClient.OpResult(false, 404, "not found").busy(),
            "HTTP 404 is not busy");
        check(!new NativeDrawerClient.OpResult(false, 409, "exists").busy(),
            "HTTP 409 exists is not busy");

        // 3. Stepped backoff retries on 409 busy until ok (even without abortRunId)
        AtomicInteger calls = new AtomicInteger();
        List<Integer> sleeps = new ArrayList<>();
        NativeDrawerClient.OpResult okAfterBusy = NativeWorkspaceSessionOps.trashWithBusyBackoff(
            () -> calls.incrementAndGet() <= 3
                ? new NativeDrawerClient.OpResult(false, 409, "这个会话正在生成中。")
                : new NativeDrawerClient.OpResult(true, 200, ""),
            () -> false,
            ms -> { sleeps.add(ms); return true; }
        );
        check(okAfterBusy.ok() && calls.get() == 4 && sleeps.equals(List.of(150, 250, 400)),
            "trashWithBusyBackoff retries 409 busy with stepped backoff and stops on ok: " + sleeps);

        // 4. Non-busy 404 stops immediately with 0 sleeps
        calls.set(0);
        sleeps.clear();
        NativeDrawerClient.OpResult gone = NativeWorkspaceSessionOps.trashWithBusyBackoff(
            () -> { calls.incrementAndGet(); return new NativeDrawerClient.OpResult(false, 404, "not found"); },
            () -> false,
            ms -> { sleeps.add(ms); return true; }
        );
        check(!gone.ok() && calls.get() == 1 && sleeps.isEmpty(),
            "trashWithBusyBackoff stops immediately on 404 non-busy error");

        // 5. Destroyed flag halts retry loop immediately
        calls.set(0);
        sleeps.clear();
        boolean[] dead = { false };
        NativeWorkspaceSessionOps.trashWithBusyBackoff(
            () -> { calls.incrementAndGet(); return new NativeDrawerClient.OpResult(false, 409, "busy"); },
            () -> dead[0],
            ms -> { sleeps.add(ms); dead[0] = true; return true; }
        );
        check(calls.get() == 1 && sleeps.equals(List.of(150)),
            "trashWithBusyBackoff aborts immediately when destroyed during sleep");

        // 6. Persistent 409 busy executes full bounded stepped schedule (~4.4s total)
        calls.set(0);
        sleeps.clear();
        NativeWorkspaceSessionOps.trashWithBusyBackoff(
            () -> { calls.incrementAndGet(); return new NativeDrawerClient.OpResult(false, 409, "busy"); },
            () -> false,
            ms -> { sleeps.add(ms); return true; }
        );
        check(calls.get() == 8 && sleeps.equals(List.of(150, 250, 400, 600, 800, 1000, 1200)),
            "trashWithBusyBackoff executes full 7-step backoff schedule: " + sleeps);
    }

    private static void testCompactingClearedOnNonStreamingPageRefresh() {
        ParagraphBlock b1 = new ParagraphBlock("b1", "m1", "assistant", "body", 0, 0, "", false, "page1", List.of());
        ParagraphBlock b2 = new ParagraphBlock("b2", "m2", "assistant", "body", 0, 0, "", false, "page2", List.of());
        ContextUsageState stuckCompacting = new ContextUsageState(82_000, 200_000, 150_000, true);

        // 1. Single-page withRefreshedInitialPage with !streaming and contextTokens == -1 clears compacting
        ChatState base = ChatState.initial(1L, "s-cmp", "T")
            .withInitialPage(new NativeSessionPage("s-cmp", "T", "/ws", 1, List.of(b1), "0:0", false, 0L, "r-cmp", Map.of()))
            .withContextUsage(stuckCompacting);
        NativeSessionPage silentNoTok = new NativeSessionPage(
            "s-cmp", "T", "/ws", 1, List.of(b1), "0:0", false, 0L, "", Map.of(), "", 0L, -1, 0L, 0);
        ChatState afterNoTok = base.withRefreshedInitialPage(silentNoTok);
        check(!afterNoTok.liveStreaming() && !afterNoTok.contextUsage().compacting()
                && afterNoTok.contextUsage().contextTokens() == 82_000,
            "withRefreshedInitialPage(!streaming, contextTokens=-1) clears stuck compacting while preserving tokens");

        // 2. Single-page withRefreshedInitialPage with !streaming and contextTokens >= 0 updates tokens and clears compacting
        NativeSessionPage silentWithTok = new NativeSessionPage(
            "s-cmp", "T", "/ws", 1, List.of(b1), "0:0", false, 0L, "", Map.of(), "", 0L, 12_400, 0L, 0);
        ChatState afterWithTok = base.withRefreshedInitialPage(silentWithTok);
        check(!afterWithTok.contextUsage().compacting() && afterWithTok.contextUsage().contextTokens() == 12_400,
            "withRefreshedInitialPage(!streaming, contextTokens>=0) updates tokens and clears compacting");

        // 3. Single-page withRefreshedInitialPage with active liveRunId preserves compacting=true
        NativeSessionPage stillStreaming = new NativeSessionPage(
            "s-cmp", "T", "/ws", 1, List.of(b1), "0:0", false, 0L, "r-cmp", Map.of(), "", 0L, -1, 0L, 0);
        ChatState afterStreaming = base.withRefreshedInitialPage(stillStreaming);
        check(afterStreaming.liveStreaming() && afterStreaming.contextUsage().compacting(),
            "withRefreshedInitialPage(streaming) preserves active compacting flag");

        // 4. Dropped-from-bottom branch of withRefreshedInitialPage clears stuck compacting when !streaming
        ChatState trimmedState = new ChatState(
            2L, "s-cmp", "T", "/ws", 1, List.of(b1), List.of(new BlockReducer.PageSlice("0:0", 1)),
            Map.of(), "0:0", false, false, false, true, true, "", Set.of(), 1L, 0L, 3, stuckCompacting, 0L, 0, "10:0", true);
        ChatState trimmedRefreshed = trimmedState.withRefreshedInitialPage(silentNoTok);
        check(!trimmedRefreshed.liveStreaming() && !trimmedRefreshed.contextUsage().compacting(),
            "withRefreshedInitialPage(droppedFromBottom>0, !streaming) clears stuck compacting");

        // 5. Multi-page PageWindowReducer.refreshTailPage clears stuck compacting when !streaming (both -1 and >= 0)
        ChatState multiPage = new ChatState(
            3L, "s-cmp", "T", "/ws", 1, List.of(b1, b2),
            List.of(new BlockReducer.PageSlice("0:0", 1), new BlockReducer.PageSlice("10:0", 1)),
            Map.of(), "0:0", false, false, false, true, true, "", Set.of(), 2L, 1L, 0, stuckCompacting, 0L, 0, "", false);
        NativeSessionPage tailNoTok = new NativeSessionPage(
            "s-cmp", "T", "/ws", 1, List.of(b2), "10:0", false, 0L, "", Map.of(), "", 0L, -1, 0L, 0);
        ChatState multiAfterNoTok = multiPage.withRefreshedInitialPage(tailNoTok);
        check(!multiAfterNoTok.liveStreaming() && !multiAfterNoTok.contextUsage().compacting()
                && multiAfterNoTok.contextUsage().contextTokens() == 82_000,
            "PageWindowReducer.refreshTailPage(!streaming, -1) clears stuck compacting");

        NativeSessionPage tailWithTok = new NativeSessionPage(
            "s-cmp", "T", "/ws", 1, List.of(b2), "10:0", false, 0L, "", Map.of(), "", 0L, 9_500, 0L, 0);
        ChatState multiAfterWithTok = PageWindowReducer.refreshTailPage(multiPage, tailWithTok);
        check(!multiAfterWithTok.contextUsage().compacting() && multiAfterWithTok.contextUsage().contextTokens() == 9_500,
            "PageWindowReducer.refreshTailPage(!streaming, >=0) updates tokens and clears compacting");

        NativeSessionPage tailStreaming = new NativeSessionPage(
            "s-cmp", "T", "/ws", 1, List.of(b2), "10:0", false, 0L, "r-cmp", Map.of(), "", 0L, -1, 0L, 0);
        ChatState multiStillStreaming = PageWindowReducer.refreshTailPage(multiPage, tailStreaming);
        check(multiStillStreaming.liveStreaming() && multiStillStreaming.contextUsage().compacting(),
            "PageWindowReducer.refreshTailPage(streaming) preserves active compacting flag");
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> cls) throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        return (T) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, cls);
    }

    private static void setField(Object target, String name, Object val) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, val);
                return;
            } catch (NoSuchFieldException ignored) {
                /* 继续查找父类字段 */
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static AbstractExecutorService noopExecutor() {
        return new AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long t, TimeUnit u) { return true; }
            @Override public void execute(Runnable command) {}
        };
    }

    private static final class MemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> map = new HashMap<>();
        @Override public Map<String, ?> getAll() { return new HashMap<>(map); }
        @Override public String getString(String key, String defValue) { Object v = map.get(key); return v instanceof String s ? s : defValue; }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String key, Set<String> defValues) { Object v = map.get(key); return v instanceof Set<?> s ? new HashSet<>((Set<String>) s) : defValues; }
        @Override public int getInt(String key, int defValue) { Object v = map.get(key); return v instanceof Integer i ? i : defValue; }
        @Override public long getLong(String key, long defValue) { Object v = map.get(key); return v instanceof Long l ? l : defValue; }
        @Override public float getFloat(String key, float defValue) { Object v = map.get(key); return v instanceof Float f ? f : defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { Object v = map.get(key); return v instanceof Boolean b ? b : defValue; }
        @Override public boolean contains(String key) { return map.containsKey(key); }
        @Override public Editor edit() { return new MemEditor(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        private final class MemEditor implements Editor {
            private final Map<String, Object> pending = new HashMap<>();
            private final Set<String> removes = new HashSet<>();
            private boolean clear;
            @Override public Editor putString(String k, String v) { pending.put(k, v); return this; }
            @Override public Editor putStringSet(String k, Set<String> v) { pending.put(k, v == null ? null : new HashSet<>(v)); return this; }
            @Override public Editor putInt(String k, int v) { pending.put(k, v); return this; }
            @Override public Editor putLong(String k, long v) { pending.put(k, v); return this; }
            @Override public Editor putFloat(String k, float v) { pending.put(k, v); return this; }
            @Override public Editor putBoolean(String k, boolean v) { pending.put(k, v); return this; }
            @Override public Editor remove(String k) { removes.add(k); return this; }
            @Override public Editor clear() { clear = true; return this; }
            @Override public boolean commit() { apply(); return true; }
            @Override public void apply() {
                if (clear) map.clear();
                for (String k : removes) map.remove(k);
                for (Map.Entry<String, Object> e : pending.entrySet()) {
                    if (e.getValue() == null) map.remove(e.getKey()); else map.put(e.getKey(), e.getValue());
                }
                Collections.emptyMap();
            }
        }
    }
}
