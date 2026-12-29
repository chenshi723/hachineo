package ha.chi.neo;

import ha.chi.neo.ui.model.BlockCodec;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.DrawerCodec;
import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.DrawerRefreshTracker;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.LiveStatusCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.PermModeScopeTracker;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.StreamEventCodec;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.WorkspaceDirPolicy;

import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P2 纯 JVM 回归单测（零 android.jar 依赖）：
 * 覆盖 JsonWriter 往返、输入框文本/附件/@/补全/草稿/模型额度、实时状态快照与权限批量守卫、
 * 新增 SSE 事件解码、左栏时间分组/搜索与书签精准定位、子代理联络簿与步骤解析。
 */
public final class P2NativeChatAndDrawerTest {
    private static int assertions;

    public static void main(String[] args) {
        testJsonWriterRoundTrip();
        testComposerTextUtil();
        testComposerCodecAndDrafts();
        testLiveStatusAndPermGuards();
        testP2StreamEvents();
        testBatch02InterruptedAndPermScope();
        testDrawerGroupingAndFiltering();
        testBookmarkAndSearchJumpLocator();
        testDrawerCodecAndAgentsLedger();
        testBatch03BookmarkAndBootSessionContracts();
        testBatch05ProjectMoveAndWorkspaceDirContracts();
        testFloatTimestampsAndDrawerRefreshContracts();
        testR35ReconnectCatchupAndExternalMessageInvalidation();
        testBeta05CompactedContextUsageResetAndPagination();
        testR2H04CompoundCursorContiguity();
        System.out.println("PASS P2NativeChatAndDrawerTest (" + assertions + " assertions)");
    }

    private static void testJsonWriterRoundTrip() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", "你好 \"世界\" \\ 换行\n制表\t回车\r控制\u0007");
        payload.put("count", 42);
        payload.put("ratio", 3.25);
        payload.put("ok", true);
        payload.put("nil", null);
        payload.put("arr", List.of("a", 1, false, Map.of("k", "v")));
        String json = JsonWriter.stringify(payload);
        Map<String, Object> parsed = MiniJson.asObj(MiniJson.parse(json));
        eq(MiniJson.str(parsed, "text", ""), "你好 \"世界\" \\ 换行\n制表\t回车\r控制\u0007", "json string escape roundtrip");
        eq(MiniJson.numInt(parsed, "count", -1), 42, "json int roundtrip");
        eq(MiniJson.bool(parsed, "ok", false), true, "json bool roundtrip");
        assertTrue(parsed.containsKey("nil") && parsed.get("nil") == null, "json null preserved");
        List<Object> arr = MiniJson.asArr(parsed.get("arr"));
        eq(arr.size(), 4, "json list size");
        eq(MiniJson.str(MiniJson.asObj(arr.get(3)), "k", ""), "v", "json nested object");
    }

    private static void testComposerTextUtil() {
        eq(ComposerTextUtil.formatAtPath("src/App.java"), "@src/App.java", "plain @path");
        eq(ComposerTextUtil.formatAtPath("my dir/a \"b\"\\c.txt"), "@\"my dir/a \\\"b\\\"\\\\c.txt\"", "quoted @path");

        ComposerModels.AttachmentItem small = new ComposerModels.AttachmentItem("uploads/a.png", "a.png", "image", 1024L, false);
        ComposerModels.AttachmentItem big = new ComposerModels.AttachmentItem("uploads/dump.bin", "dump.bin", "file", 25L << 20, true);
        eq(ComposerTextUtil.formatAttachmentRef(small), "@uploads/a.png", "small attachment ref");
        assertTrue(ComposerTextUtil.formatAttachmentRef(big).contains("文件较大没有直接读入"), "big attachment >20MB hint");
        assertTrue(!ComposerTextUtil.formatAttachmentRef(big).startsWith("@"), "big attachment must not emit @path");

        String composed = ComposerTextUtil.composeSendText("请看 @uploads/a.png", List.of(small, big));
        eq(composed.indexOf("@uploads/a.png"), composed.lastIndexOf("@uploads/a.png"), "existing @ref not duplicated");
        assertTrue(composed.contains("uploads/dump.bin"), "missing big ref appended");

        // Slash & @ completion token detection
        ComposerModels.CompletionMatch cmd = ComposerTextUtil.detectCompletionToken("  /comp", 7);
        assertTrue(cmd != null && "cmd".equals(cmd.mode()) && "comp".equals(cmd.query()), "detect /cmd");
        assertTrue(ComposerTextUtil.detectCompletionToken("http://a/b", 10) == null, "ignore slash inside url");

        ComposerModels.CompletionMatch file = ComposerTextUtil.detectCompletionToken("查看 @src/ui", 10);
        assertTrue(file != null && "file".equals(file.mode()) && "src/ui".equals(file.query()), "detect @file");
        assertTrue(ComposerTextUtil.detectCompletionToken("contact user@gmail.com", 22) == null, "ignore email address");

        ComposerModels.ReplaceResult rep = ComposerTextUtil.replaceCompletionToken("查看 @src/ui 吧", file, "@src/ui/Main.java ");
        eq(rep.text(), "查看 @src/ui/Main.java  吧", "replace completion token");
        eq(rep.nextCaret(), 21, "replace caret offset");
    }

    private static void testComposerCodecAndDrafts() {
        ComposerModels.SessionModelInfo sm = ComposerCodec.parseSessionModel(
            "{\"provider\":\"claude\",\"model\":\"claude-sonnet-4-6\",\"defaultModel\":\"claude-opus-4-6\","
                + "\"effort\":\"high\",\"effortRun\":\"high\",\"own\":true,"
                + "\"inherited\":{\"provider\":\"claude\",\"model\":\"claude-opus-4-6\",\"effort\":\"medium\"}}");
        eq(sm.provider(), "claude", "session model provider");
        eq(sm.effectiveModelName(), "claude-sonnet-4-6", "session effective model");
        eq(sm.own(), true, "session model own");
        eq(sm.inheritedModel(), "claude-opus-4-6", "inherited model");

        ComposerModels.ModelsCatalog cat = ComposerCodec.parseModelsCatalog(
            "{\"provider\":\"claude\",\"current\":\"claude-sonnet-4-6\",\"defaultModel\":\"claude-opus-4-6\","
                + "\"effort\":\"high\",\"nativeModels\":true,\"effortLevels\":[\"low\",\"medium\",\"high\"],"
                + "\"models\":[{\"id\":\"claude-sonnet-4-6\",\"name\":\"Sonnet 4.6\",\"context_window\":200000,\"input_modalities\":[\"text\",\"image\"]}],"
                + "\"providers\":[{\"id\":\"claude\",\"label\":\"Claude\",\"usable\":true}]}");
        eq(cat.models().size(), 1, "catalog models count");
        eq(cat.models().get(0).supportsImage(), true, "model image modality");
        eq(cat.effortLevels().size(), 3, "effort levels");
        eq(cat.providers().get(0).usable(), true, "provider usable");

        List<ComposerModels.SlashCommandItem> cmds = ComposerCodec.parseSlashCommands(
            "{\"slashCommands\":[{\"name\":\"compact\",\"cat\":\"session\",\"desc\":\"压缩上下文\",\"hint\":\"[主题]\",\"custom\":false}]}");
        eq(cmds.size(), 1, "slash cmd count");
        eq(cmds.get(0).name(), "compact", "slash cmd name");

        ComposerCodec.FilesPage fp = ComposerCodec.parseFilesPage(
            "{\"path\":\"/ws\",\"parent\":\"/\",\"entries\":[{\"name\":\"src\",\"dir\":true,\"size\":0},{\"name\":\"README.md\",\"dir\":false,\"size\":512}]}");
        eq(fp.entries().size(), 2, "files entries count");
        eq(fp.entries().get(0).dir(), true, "dir entry flag");

        ComposerModels.QuotaBrief lq = ComposerCodec.parseLoginQuota(
            "{\"loggedIn\":true,\"limits\":{\"5h\":{\"utilization\":0.84},\"7d\":{\"utilization\":0.32}}}");
        assertTrue(lq.hasData() && lq.warn(), "login quota warn >= 80%");
        eq(lq.shortLabel(), "额度 84%", "login quota max label");

        ComposerModels.QuotaBrief bq = ComposerCodec.parseBillingQuota("{\"balance\":0.42,\"currency\":\"$\"}");
        assertTrue(bq.warn() && bq.shortLabel().contains("0.42"), "billing low balance warn");

        // Draft + 7-day lost slot round-trip
        ComposerModels.AttachmentItem att = new ComposerModels.AttachmentItem("uploads/x.png", "x.png", "image", 2048L, false);
        ComposerModels.LostSlot lost = new ComposerModels.LostSlot("未发出的长文", List.of(att), 1700000000000L, "idem-12345");
        ComposerModels.DraftSlot slot = new ComposerModels.DraftSlot("草稿正文", List.of(att), 1700000001000L, lost);
        Map<String, ComposerModels.DraftSlot> map = new LinkedHashMap<>();
        map.put("sess-1", slot);
        Map<String, ComposerModels.DraftSlot> dec = ComposerCodec.decodeDraftMap(ComposerCodec.encodeDraftMap(map));
        ComposerModels.DraftSlot got = dec.get("sess-1");
        assertTrue(got != null && "草稿正文".equals(got.text()), "draft text roundtrip");
        assertTrue(got.lost() != null && "idem-12345".equals(got.lost().idem()), "lost slot idem roundtrip");
        eq(got.lost().attachments().size(), 1, "lost slot attachments roundtrip");
    }

    private static void testLiveStatusAndPermGuards() {
        String stateJson = "{"
            + "\"type\":\"state\",\"maxParallel\":3,\"provider\":\"claude\",\"model\":\"sonnet\",\"lastSessionId\":\"s1\","
            + "\"runs\":[{"
            + "  \"id\":\"r1\",\"sessionId\":\"s1\",\"text\":\"fix bug\",\"idle\":false,\"sealed\":false,\"permMode\":\"default\","
            + "  \"perms\":["
            + "    {\"id\":\"p1\",\"tool\":\"Bash\",\"input\":{\"command\":\"ls -la\"},"
            + "     \"suggestions\":[{\"type\":\"addRules\",\"rules\":[{\"toolName\":\"Bash\",\"ruleContent\":\"ls:*\"}]},"
            + "                      {\"type\":\"setMode\",\"mode\":\"acceptEdits\"}]},"
            + "    {\"id\":\"p2\",\"tool\":\"Edit\",\"input\":{\"file_path\":\"~/.bashrc\"},\"guard\":{\"cat\":\"userconf\",\"what\":\"用户配置\"}},"
            + "    {\"id\":\"p3\",\"tool\":\"AskUserQuestion\",\"input\":{\"questions\":[{\"question\":\"选哪项？\",\"multiSelect\":true,"
            + "     \"options\":[{\"label\":\"A\",\"description\":\"方案A\"},{\"label\":\"B\"}]}]}},"
            + "    {\"id\":\"p4\",\"tool\":\"ExitPlanMode\",\"input\":{\"plan\":\"1. 改模型\\n2. 跑单测\"}}"
            + "  ],"
            + "  \"bgList\":[{\"id\":\"bg1\",\"type\":\"bash\",\"desc\":\"npm test\",\"progress\":\"running\"}]"
            + "}],"
            + "\"queue\":[{\"id\":\"q1\",\"sessionId\":\"s1\",\"text\":\"顺便修一下 lint\"}],"
            + "\"interrupted\":[{\"id\":\"i1\",\"sessionId\":\"s1\",\"text\":\"上次中断的消息\",\"cause\":\"oom\"}]"
            + "}";
        LiveStatusModels.LiveSnapshot snap = LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse(stateJson)));
        eq(snap.runs().size(), 1, "runs count");
        List<LiveStatusModels.PendingPermInfo> perms = snap.pendingPermsForSession("s1", "");
        eq(perms.size(), 4, "pending perms count");

        LiveStatusModels.PendingPermInfo p1 = perms.get(0);
        LiveStatusModels.PendingPermInfo p2 = perms.get(1);
        LiveStatusModels.PendingPermInfo p3 = perms.get(2);
        LiveStatusModels.PendingPermInfo p4 = perms.get(3);

        assertTrue(p1.isSimpleBatchAllowable() && p1.isQuickAllowable(), "plain Bash perm is simple batch allowable");
        assertTrue(p1.suggestsEdits() && p1.suggestions().contains("Bash(ls:*)"), "perm suggestions decoded");
        assertTrue(p2.hasGuard() && !p2.isSimpleBatchAllowable() && !p2.isQuickAllowable(), "userconf guarded perm excluded from batch/quick");
        assertTrue(p3.isAsk() && !p3.isSimpleBatchAllowable() && p3.questions().size() == 1 && p3.questions().get(0).multiSelect(), "ask_question decoded & excluded from batch");
        assertTrue(p4.isPlan() && !p4.isSimpleBatchAllowable() && p4.detail().contains("改模型"), "ExitPlanMode decoded & excluded from batch");
        assertTrue(!LiveStatusModels.allSimpleBatchAllowable(perms), "mixed perms list fails allSimpleBatchAllowable");
        assertTrue(LiveStatusModels.allSimpleBatchAllowable(List.of(p1)), "pure simple perms list passes allSimpleBatchAllowable");
        assertTrue(snap.runForSession("s1", "") != null, "runForSession resolves s1");
        eq(snap.bgTasksForSession("s1", "").size(), 1, "bg tasks count");
        eq(snap.queueForSession("s1", "").size(), 1, "queue count");
        assertTrue(snap.interruptedForSession("s1") != null && snap.interruptedForSession("s1").canContinue(), "interrupted entry resolved");
        eq(LiveStatusModels.permissionModeLabel("acceptEdits"), "自动接受编辑", "perm mode label");
    }

    private static void testP2StreamEvents() {
        NativeStreamEvent e1 = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"hello\",\"boot\":\"b1\",\"cid\":\"c1\",\"busSeq\":9,\"schemaEpoch\":2,\"resume\":false,\"runs\":[{\"id\":\"r1\",\"sessionId\":\"s1\"}]}");
        assertTrue(e1 instanceof NativeStreamEvent.Hello h && h.snapshot().runs().size() == 1, "hello carries snapshot");

        NativeStreamEvent e2 = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"tasks\",\"sessionId\":\"s1\",\"tasks\":[{\"id\":\"t1\",\"subject\":\"跑测试\",\"status\":\"in_progress\"}]}");
        assertTrue(e2 instanceof NativeStreamEvent.TasksUpdate tu && tu.tasks().size() == 1 && "跑测试".equals(tu.tasks().get(0).subject()), "tasks event decoded");

        NativeStreamEvent e3 = StreamEventCodec.decodeStreamEvent("{\"type\":\"perm_mode\",\"mode\":\"plan\"}");
        assertTrue(e3 instanceof NativeStreamEvent.PermModeChanged pm && "plan".equals(pm.mode()), "perm_mode event decoded");

        NativeStreamEvent e4 = StreamEventCodec.decodeStreamEvent("{\"type\":\"session_model\",\"sessionId\":\"s1\",\"provider\":\"claude\",\"model\":\"opus\"}");
        assertTrue(e4 instanceof NativeStreamEvent.SessionModelChanged sm && "s1".equals(sm.sessionId()), "session_model event decoded");

        NativeStreamEvent e5 = StreamEventCodec.decodeStreamEvent("{\"type\":\"bookmarks_changed\",\"sessionId\":\"s1\",\"op\":\"add\"}");
        assertTrue(e5 instanceof NativeStreamEvent.BookmarksChanged bc && "s1".equals(bc.sessionId()) && "add".equals(bc.op()), "bookmarks_changed event decoded");
    }

    private static void testBatch02InterruptedAndPermScope() {
        // #1: 真实网关输出 why:"card"、unstarted/started:false、真正运行中断三种情形
        String intrJson = "{\"interrupted\":["
            + "{\"id\":\"i-card\",\"sessionId\":\"s-card\",\"text\":\"原文卡超时\",\"why\":\"card\",\"at\":100},"
            + "{\"id\":\"i-unst-why\",\"sessionId\":\"s-unst1\",\"text\":\"原文未开始1\",\"why\":\"unstarted\",\"at\":200},"
            + "{\"id\":\"i-unst-flag\",\"sessionId\":\"s-unst2\",\"text\":\"原文未开始2\",\"started\":false,\"at\":300},"
            + "{\"id\":\"i-real\",\"sessionId\":\"s-real\",\"text\":\"原文运行中断\",\"cause\":\"stop\",\"started\":true,\"at\":400},"
            + "{\"id\":\"i-new-req\",\"sessionId\":null,\"text\":\"65k前缀\",\"textCut\":true,\"why\":\"card\",\"at\":500,"
            + " \"req\":{\"projectId\":\"proj-b02\",\"pin\":{\"provider\":\"gemini-key\",\"model\":\"gemini-2.5-pro\",\"effort\":\"high\"}}}"
            + "]}";
        LiveStatusModels.LiveSnapshot snap = LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse(intrJson)));
        eq(snap.interrupted().size(), 5, "#1+#2 interrupted count");

        LiveStatusModels.InterruptedRun rCard = snap.interruptedForSession("s-card");
        assertTrue(rCard != null && rCard.card() && !rCard.canContinue(),
            "#1 why:'card' even with sessionId MUST NOT allow continue (must resend original text)");
        LiveStatusModels.InterruptedRun rUnstWhy = snap.interruptedForSession("s-unst1");
        assertTrue(rUnstWhy != null && rUnstWhy.unstarted() && !rUnstWhy.canContinue(),
            "#1 why:'unstarted' MUST NOT allow continue");
        LiveStatusModels.InterruptedRun rUnstFlag = snap.interruptedForSession("s-unst2");
        assertTrue(rUnstFlag != null && rUnstFlag.unstarted() && !rUnstFlag.canContinue(),
            "#1 started:false MUST NOT allow continue");
        LiveStatusModels.InterruptedRun rReal = snap.interruptedForSession("s-real");
        assertTrue(rReal != null && !rReal.card() && !rReal.unstarted() && rReal.canContinue(),
            "#1 real mid-run interruption with sessionId allows continue");

        // #2: 新会话中断恢复 req.projectId / req.pin / textCut
        LiveStatusModels.InterruptedRun rNew = snap.interruptedForSession("");
        assertTrue(rNew != null && !rNew.canContinue() && rNew.textCut(), "#2 new session interrupted has textCut=true and cannot continue");
        eq(rNew.projectId(), "proj-b02", "#2 req.projectId decoded");
        eq(rNew.pin().get("provider"), "gemini-key", "#2 req.pin.provider decoded");
        eq(rNew.pin().get("model"), "gemini-2.5-pro", "#2 req.pin.model decoded");
        eq(rNew.pin().get("effort"), "high", "#2 req.pin.effort decoded");

        // #3: PermModeChanged 解码 sessionId / runId 且 PermModeScopeTracker 隔离非焦点会话模式
        NativeStreamEvent evScoped = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"perm_mode\",\"mode\":\"bypassPermissions\",\"sessionId\":\"sB\",\"runId\":\"rB\"}");
        assertTrue(evScoped instanceof NativeStreamEvent.PermModeChanged pmB
            && "bypassPermissions".equals(pmB.mode())
            && "sB".equals(pmB.sessionId())
            && "rB".equals(pmB.runId()), "#3 perm_mode decodes sessionId & runId");

        PermModeScopeTracker tracker = new PermModeScopeTracker();
        tracker.applyGlobal("default");
        boolean shouldUpdateA = tracker.onPermModeEvent((NativeStreamEvent.PermModeChanged) evScoped, "sA", "rA", null);
        assertTrue(!shouldUpdateA, "#3 sB perm_mode while sA in foreground MUST NOT update sA composer");
        eq(tracker.globalMode(), "default", "#3 sB perm_mode MUST NOT overwrite globalPermMode");
        eq(tracker.effectiveMode("sA", null), "default", "#3 sA effective mode stays default");
        eq(tracker.effectiveMode("sB", null), "bypassPermissions", "#3 switching to sB shows bypassPermissions");

        NativeStreamEvent evIdleB = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"perm_mode\",\"mode\":\"plan\",\"sessionId\":\"sB\"}");
        boolean shouldUpdateA2 = tracker.onPermModeEvent((NativeStreamEvent.PermModeChanged) evIdleB, "sA", "rA", null);
        assertTrue(!shouldUpdateA2, "#3 idle sB perm_mode while sA in foreground MUST NOT update sA");
        eq(tracker.effectiveMode("sA", null), "default", "#3 sA stays default after idle sB switch");
        eq(tracker.effectiveMode("sB", null), "plan", "#3 switching to sB shows updated idle plan mode");

        NativeStreamEvent evGlobal = StreamEventCodec.decodeStreamEvent("{\"type\":\"perm_mode\",\"mode\":\"acceptEdits\"}");
        boolean shouldUpdateAGlobal = tracker.onPermModeEvent((NativeStreamEvent.PermModeChanged) evGlobal, "sA", "rA", null);
        assertTrue(shouldUpdateAGlobal, "#3 global perm_mode updates current view");
        eq(tracker.globalMode(), "acceptEdits", "#3 globalMode updated");
        eq(tracker.effectiveMode("sA", null), "acceptEdits", "#3 sA reflects new globalMode");
        eq(tracker.effectiveMode("sB", null), "acceptEdits", "#3 global perm_mode clears stale sB cache so sB also follows acceptEdits");

        // 本地切换 / !resume Hello 全量重连 / session_gone 清理缓存，且 hello/state 快照携带全局 permMode
        tracker.onPermModeEvent((NativeStreamEvent.PermModeChanged) evIdleB, "sA", "rA", null);
        eq(tracker.effectiveMode("sB", null), "plan", "#3 sB re-cached plan");
        tracker.onLocalGlobalModeChanged("dontAsk");
        eq(tracker.globalMode(), "dontAsk", "#3 local switch updates globalMode");
        eq(tracker.effectiveMode("sB", null), "dontAsk", "#3 local global switch clears stale sB mode");

        NativeStreamEvent evHelloReset = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"hello\",\"boot\":\"b2\",\"cid\":\"c2\",\"busSeq\":5,\"schemaEpoch\":1,\"resume\":false,\"permMode\":\"plan\"}");
        assertTrue(evHelloReset instanceof NativeStreamEvent.Hello hr && "plan".equals(hr.snapshot().permMode()),
            "#3 hello snapshot decodes global permMode");
        tracker.onPermModeEvent((NativeStreamEvent.PermModeChanged) evScoped, "sA", "rA", null);
        eq(tracker.effectiveMode("sB", null), "bypassPermissions", "#3 sB cached bypass before reset");
        tracker.onSnapshotHello(!((NativeStreamEvent.Hello) evHelloReset).resume(),
            ((NativeStreamEvent.Hello) evHelloReset).snapshot().permMode());
        eq(tracker.globalMode(), "plan", "#3 !resume hello resets globalMode from snapshot");
        eq(tracker.effectiveMode("sB", null), "plan", "#3 !resume hello clears stale sB/rB caches");

        tracker.onPermModeEvent((NativeStreamEvent.PermModeChanged) evScoped, "sA", "rA", null);
        eq(tracker.effectiveMode("sB", null), "bypassPermissions", "#3 sB cached before session_gone");
        tracker.onSessionGone("sB");
        eq(tracker.effectiveMode("sB", null), "plan", "#3 session_gone clears sB scoped mode");

        // #14: ACP request_permission 提问卡标记 answersUnsupported
        LiveStatusModels.PendingPermInfo askUnsupported = LiveStatusCodec.decodeSinglePerm("r1", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p-acp-ask\",\"tool\":\"ask_question\",\"answersUnsupported\":true,"
            + "\"input\":{\"questions\":[{\"question\":\"用哪种？\",\"options\":[\"A\",\"B\"]}]}}")));
        assertTrue(askUnsupported != null && askUnsupported.isAsk() && askUnsupported.answersUnsupported()
            && !askUnsupported.isQuickAllowable() && !askUnsupported.isSimpleBatchAllowable(),
            "#14 answersUnsupported decoded on PendingPermInfo without enabling quick/batch allow");

        // RT-A03 / R2-A07: PermModeScopeTracker 同步与隔离回归（Case 3a/3b/3c/3d + restricted/ExitPlanMode/onRunEnded）
        PermModeScopeTracker rt3 = new PermModeScopeTracker();
        LiveStatusModels.ActiveRunInfo staleRunA = new LiveStatusModels.ActiveRunInfo(
            "runA", "c1", "A", "hello", "", "", 1000L, false, false, "default", List.of(), List.of());
        rt3.onSnapshotState("default");
        rt3.syncFromRuns(List.of(staleRunA));
        assertTrue(rt3.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "A", "runA"), "A", "runA", "runA"),
            "R2-A07 3a: live perm_mode event matches A/runA");
        eq(rt3.effectiveModeForRun("A", staleRunA), "plan",
            "R2-A07 3a: run-scoped perm_mode immediately shows plan");
        rt3.syncFromRuns(List.of(staleRunA));
        eq(rt3.effectiveModeForRun("A", staleRunA), "default",
            "R2-A07 3a/3B: authoritative runId snapshot fallback (e.g. ExitPlanMode) reverts runA from plan to default");

        // R2-A07 Sub-bug A: restricted/unattended run stays "default" when switching global to "bypassPermissions" (incl. SSE-before-HTTP loopback race)
        PermModeScopeTracker rtRestricted = new PermModeScopeTracker();
        LiveStatusModels.ActiveRunInfo restrictedRun = new LiveStatusModels.ActiveRunInfo(
            "r-bg", "c1", "S1", "unattended", "", "", 1000L, false, false, "default", List.of(), List.of());
        rtRestricted.onSnapshotState("default");
        rtRestricted.syncFromRuns(List.of(restrictedRun));
        rtRestricted.onPermModeEvent(new NativeStreamEvent.PermModeChanged("bypassPermissions", "", ""), "S1", "r-bg", "r-bg");
        rtRestricted.onSnapshotState("bypassPermissions");
        rtRestricted.syncFromRuns(List.of(restrictedRun));
        eq(rtRestricted.effectiveModeForRun("S1", restrictedRun, "r-bg"), "default",
            "R2-A07 A: restricted run stays default after global bypassPermissions + StateSnapshot");
        // Late HTTP callback arrives AFTER SSE already confirmed global bypassPermissions -> must NOT wipe runModes['r-bg']
        rtRestricted.onLocalGlobalModeChanged("bypassPermissions");
        eq(rtRestricted.effectiveModeForRun("S1", restrictedRun, "r-bg"), "default",
            "R2-A07 A: late HTTP onLocalGlobalModeChanged after confirmed StateSnapshot preserves restricted run default");

        // R2-A07 Sub-bug C: onRunEnded(runId, "") resolves sid via runIdToSid and clears stale sessionModes; syncFromRuns fallback also cleans stale sessionModes
        PermModeScopeTracker rtEnded = new PermModeScopeTracker();
        rtEnded.onSnapshotState("default");
        rtEnded.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "S_END", "r_end"), "S_END", "r_end", "r_end");
        eq(rtEnded.effectiveModeForRun("S_END", null, ""), "plan", "R2-A07 C: active run sets sessionModes");
        rtEnded.onRunEnded("r_end", "");
        eq(rtEnded.effectiveModeForRun("S_END", null, ""), "default",
            "R2-A07 C: onRunEnded(r_end, '') clears sessionModes via runIdToSid");

        PermModeScopeTracker rtSyncClean = new PermModeScopeTracker();
        rtSyncClean.onSnapshotState("default");
        rtSyncClean.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "S_OLD", "r_old"), "S_OLD", "r_old", "r_old");
        LiveStatusModels.ActiveRunInfo rNewDefault = new LiveStatusModels.ActiveRunInfo(
            "r_new", "c1", "S_OLD", "hi", "", "", 1000L, false, false, "default", List.of(), List.of());
        rtSyncClean.syncFromRuns(List.of(rNewDefault));
        eq(rtSyncClean.effectiveModeForRun("S_OLD", rNewDefault, "r_new"), "default",
            "R2-A07 C: new run r_new shows default");
        eq(rtSyncClean.effectiveModeForRun("S_OLD", null, ""), "default",
            "R2-A07 C: stale sessionModes['S_OLD'] cleared when r_old is no longer in syncFromRuns");

        rt3.onLocalGlobalModeChanged("acceptEdits");
        eq(rt3.effectiveModeForRun("A", staleRunA), "acceptEdits",
            "RT-A03 3b: local global switch MUST NOT be overridden by stale ActiveRunInfo.permMode");
        rt3.syncFromRuns(List.of(staleRunA));
        eq(rt3.effectiveModeForRun("A", staleRunA), "acceptEdits",
            "RT-A03 3b: stale syncFromRuns after local global switch stays acceptEdits");
        LiveStatusModels.ActiveRunInfo changedRunA = new LiveStatusModels.ActiveRunInfo(
            "runA", "c1", "A", "hello", "", "", 1000L, false, false, "bypassPermissions", List.of(), List.of());
        rt3.syncFromRuns(List.of(changedRunA));
        eq(rt3.effectiveModeForRun("A", changedRunA), "bypassPermissions",
            "RT-A03 3b: genuine snapshot mode change updates run mode");

        PermModeScopeTracker rt3c = new PermModeScopeTracker();
        assertTrue(rt3c.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "", "runNew"), "", "runNew", null),
            "RT-A03 3c: blank chat perm_mode matches trackedRunId");
        eq(rt3c.effectiveModeForRun("", null, "runNew"), "plan",
            "RT-A03 3c: 3-arg effectiveModeForRun resolves blank chat trackedRunId mode");
        eq(rt3c.effectiveModeForRun("", null), "plan",
            "RT-A03 3c: 2-arg fallback resolves blank chat trackedRunId mode");
        eq(rt3c.effectiveModeForRun("", null, ""), "default",
            "RT-A03 3c: new blank chat with empty trackedRunId does NOT inherit previous blank run mode");

        PermModeScopeTracker rt3d = new PermModeScopeTracker();
        LiveStatusModels.ActiveRunInfo idleRun = new LiveStatusModels.ActiveRunInfo(
            "idle-1", "", "S1", "", "", "", 1000L, true, false, "default", List.of(), List.of());
        rt3d.syncFromRuns(List.of(idleRun));
        assertTrue(rt3d.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "S1", ""), "S1", "", "idle-1"),
            "RT-A03 3d: sid-only perm_mode matches S1");
        eq(rt3d.effectiveModeForRun("S1", idleRun, ""), "plan",
            "RT-A03 3d: sid-only perm_mode updates idleRun in runModes");

        // Formal-Audit PermMode-CX1: stale in-flight StateSnapshot("default") during pending global switch MUST NOT corrupt restricted run
        PermModeScopeTracker cx1 = new PermModeScopeTracker();
        LiveStatusModels.ActiveRunInfo cx1Restricted = new LiveStatusModels.ActiveRunInfo(
            "r-bg", "c1", "S1", "unattended", "", "", 1000L, false, false, "default", List.of(), List.of());
        cx1.onSnapshotState("default");
        cx1.syncFromRuns(List.of(cx1Restricted));
        cx1.onLocalGlobalModeChanged("bypassPermissions");
        // In-flight stale snapshot from BEFORE switch arrives first
        cx1.onSnapshotState("default");
        cx1.syncFromRuns(List.of(cx1Restricted));
        eq(cx1.globalMode(), "bypassPermissions",
            "Formal PermMode-CX1: stale pre-switch StateSnapshot(default) must not revert globalMode");
        // Authoritative post-switch snapshot arrives next
        cx1.onSnapshotState("bypassPermissions");
        cx1.syncFromRuns(List.of(cx1Restricted));
        eq(cx1.effectiveModeForRun("S1", cx1Restricted, "r-bg"), "default",
            "Formal PermMode-CX1: authoritative StateSnapshot clears suppression so restricted r-bg shows default");

        // Formal-Audit PermMode-CX2: global SSE perm_mode matching already-confirmed globalMode still clears scoped session overrides
        PermModeScopeTracker cx2 = new PermModeScopeTracker();
        cx2.onSnapshotState("default");
        cx2.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "sA", ""), "sA", "", "");
        eq(cx2.effectiveModeForRun("sA", null, ""), "plan", "Formal PermMode-CX2: sA starts with plan override");
        assertTrue(cx2.onPermModeEvent(new NativeStreamEvent.PermModeChanged("default", "", ""), "sA", "", ""),
            "Formal PermMode-CX2: global SSE broadcast matching confirmed globalMode is applied");
        eq(cx2.effectiveModeForRun("sA", null, ""), "default",
            "Formal PermMode-CX2: global SSE perm_mode(default) clears sA plan override");

        // Formal-Audit PermMode-CX3 & CX4: blank onLocalGlobalModeChanged is no-op; fullReset hello clears runIdToSid
        PermModeScopeTracker cx34 = new PermModeScopeTracker();
        cx34.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "sA", "r-old"), "sA", "r-old", "r-old");
        cx34.onLocalGlobalModeChanged("   ");
        eq(cx34.effectiveModeForRun("sA", null, "r-old"), "plan",
            "Formal PermMode-CX3: whitespace onLocalGlobalModeChanged must not wipe scoped caches");
        cx34.onSnapshotHello(true, "default");
        cx34.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "sA", ""), "sA", "", "");
        eq(cx34.effectiveMode("sB", "r-old"), "default",
            "Formal PermMode-CX4: fullReset hello clears stale runIdToSid so dead r-old is not resurrected");

        // RT-A09: LiveStatusCodec.decodeStrMap 保留 req.pin 空串值（显式钉选默认模型）
        LiveStatusModels.LiveSnapshot pinSnap = LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse(
            "{\"interrupted\":[{\"id\":\"i-empty-pin\",\"sessionId\":\"\",\"text\":\"msg\",\"why\":\"unstarted\","
            + "\"req\":{\"projectId\":\"\",\"pin\":{\"provider\":\"antigravity\",\"model\":\"\",\"effort\":\"\"}}}]}")));
        LiveStatusModels.InterruptedRun emptyPinIntr = pinSnap.interrupted().get(0);
        eq(emptyPinIntr.pin().get("provider"), "antigravity", "RT-A09: pin.provider preserved");
        assertTrue(emptyPinIntr.pin().containsKey("model") && "".equals(emptyPinIntr.pin().get("model")),
            "RT-A09: pin.model=\"\" preserved");
        assertTrue(emptyPinIntr.pin().containsKey("effort") && "".equals(emptyPinIntr.pin().get("effort")),
            "RT-A09: pin.effort=\"\" preserved");
    }

    private static void testDrawerGroupingAndFiltering() {
        Calendar c = Calendar.getInstance();
        c.set(2026, Calendar.DECEMBER, 7, 12, 0, 0);
        c.set(Calendar.MILLISECOND, 0);
        long now = c.getTimeInMillis();
        long[] bounds = DrawerLogic.localDayBoundaries(now);
        long today = bounds[0], week = bounds[1], month = bounds[2];

        SessionSummary sPin = new SessionSummary("s-pin", "置顶会话", month - 10_000_000L, now, false, 10, "");
        SessionSummary sToday = new SessionSummary("s-today", "今天会话", today + 3_600_000L, 0L, false, 5, "");
        SessionSummary sWeek = new SessionSummary("s-week", "三天前", today - 3L * 86400_000L, 0L, false, 5, "");
        SessionSummary sMonth = new SessionSummary("s-month", "两周前", week - 5L * 86400_000L, 0L, false, 5, "");
        SessionSummary sOld = new SessionSummary("s-old", "上上个月", month - 45L * 86400_000L, 0L, false, 5, "");
        SessionSummary sMisc = new SessionSummary("s-misc", "杂项会话", today + 1000L, 0L, true, 1, "");

        List<DrawerModels.SessionGroup> groups = DrawerLogic.groupSessions(
            List.of(sToday, sMisc, sPin, sWeek, sMonth, sOld), today, week, month);
        eq(groups.size(), 6, "6 groups: pin/today/week/month/older-month/misc");
        eq(groups.get(0).key(), "pin", "first group is pin");
        eq(groups.get(1).key(), "today", "second group is today");
        eq(groups.get(2).key(), "week", "third group is week");
        eq(groups.get(3).key(), "month", "fourth group is month");
        assertTrue(groups.get(4).key().startsWith("m:"), "fifth group is YYYY-M");
        eq(groups.get(5).key(), "misc", "last group is misc");

        LiveStatusModels.ActiveRunInfo newRun = new LiveStatusModels.ActiveRunInfo(
            "r-new", "c", "s-live-new", "正在跑的新会话", "/ws", "", now, false, false, "default", List.of(), List.of());
        List<SessionSummary> merged = DrawerLogic.mergeWithLiveRuns(List.of(sToday), List.of(newRun));
        eq(merged.size(), 2, "mergeWithLiveRuns prepends undisked live run");
        eq(merged.get(0).id(), "s-live-new", "new live session appears first");

        eq(DrawerLogic.filterSessions(List.of(sPin, sToday), "pin", Set.of()).size(), 1, "filter pin");
        eq(DrawerLogic.filterSessions(List.of(sPin, sToday), "live", Set.of("s-today")).size(), 1, "filter live");
    }

    private static void testBookmarkAndSearchJumpLocator() {
        List<UiBlock> blocks = List.of(
            new MsgHeaderBlock("h1", "u:11111111-1111-1111-1111-111111111111", "user", "你", "", false),
            new ParagraphBlock("p1", "u:11111111-1111-1111-1111-111111111111", "user", "body", 0, 0, "", false,
                "帮我查一下 WindowInsetsAnimation 的用法", List.of()),
            new MsgHeaderBlock("h2", "a:22222222-2222-2222-2222-222222222222", "assistant", "助手", "", false),
            new ParagraphBlock("p2", "a:22222222-2222-2222-2222-222222222222", "assistant", "body", 0, 0, "", false,
                "第一段解释", List.of()),
            new ParagraphBlock("p3", "a:22222222-2222-2222-2222-222222222222", "assistant", "body", 0, 0, "", false,
                "第二段核心结论：144Hz 不掉帧", List.of()),
            new MsgFooterBlock("f2", "a:22222222-2222-2222-2222-222222222222", "assistant", "", "第一段解释\n第二段核心结论", false)
        );

        eq(DrawerLogic.extractUuidFromMsgId("a:22222222-2222-2222-2222-222222222222"), "22222222-2222-2222-2222-222222222222", "extract uuid from a:msgId");
        eq(DrawerLogic.extractUuidFromMsgId("live:r1:1"), "", "live msgId yields empty uuid");
        eq(DrawerLogic.findBookmarkBlockIndex(blocks, "22222222-2222-2222-2222-222222222222", 1, ""), 4, "bookmark uuid + para=1 lands on second paragraph");
        eq(DrawerLogic.findBookmarkBlockIndex(blocks, "", 0, "144Hz 不掉帧"), 4, "bookmark fallback by excerpt");
        eq(DrawerLogic.findSearchHitBlockIndex(blocks, "windowinsetsanimation"), 1, "case-insensitive search hit");
    }

    private static void testDrawerCodecAndAgentsLedger() {
        DrawerModels.SearchResultPage sr = DrawerCodec.parseSearchResults(
            "{\"q\":\"insets\",\"total\":1,\"results\":[{\"id\":\"s1\",\"title\":\"键盘优化\",\"snippet\":\"...WindowInsets...\",\"count\":3,\"inTitle\":false,\"mtime\":123}]}");
        eq(sr.results().size(), 1, "search hit parsed");
        eq(sr.results().get(0).count(), 3, "search hit count");

        DrawerModels.TrashPage tp = DrawerCodec.parseTrashPage(
            "{\"keepDays\":30,\"items\":[{\"id\":\"s-del\",\"title\":\"旧会话\",\"deletedAt\":1000,\"size\":4096}]}");
        eq(tp.keepDays(), 30, "trash keepDays");
        eq(tp.items().size(), 1, "trash item count");

        List<DrawerModels.BookmarkItem> bms = DrawerCodec.parseBookmarks(
            "{\"items\":[{\"id\":\"bm1\",\"sid\":\"s1\",\"title\":\"T\",\"uuid\":\"u1\",\"off\":512,\"para\":2,\"role\":\"assistant\",\"excerpt\":\"摘录\"}]}");
        eq(bms.size(), 1, "bookmarks count");
        eq(bms.get(0).off(), 512L, "bookmark byte offset");

        List<DrawerModels.AgentRecord> agents = DrawerCodec.parseAgentsLedger(
            "{\"records\":["
                + "{\"k\":\"spawn\",\"id\":\"ag1\",\"tool\":\"toolu_1\",\"name\":\"research\",\"by\":\"main\",\"depth\":1,\"at\":100},"
                + "{\"k\":\"done\",\"id\":\"ag1\",\"status\":\"done\",\"steps\":7,\"at\":250}"
                + "]}");
        eq(agents.size(), 1, "agent ledger folded");
        eq(agents.get(0).status(), "done", "agent done status");
        eq(agents.get(0).steps(), 7, "agent steps");

        List<DrawerModels.AgentStepItem> steps = DrawerCodec.parseAgentSteps(
            "{\"items\":["
                + "{\"role\":\"tool_use\",\"id\":\"t1\",\"name\":\"read_file\",\"input\":{\"Path\":\"a.java\"}},"
                + "{\"role\":\"tool_result\",\"id\":\"t1\",\"ok\":true,\"text\":\"file content\"},"
                + "{\"role\":\"assistant\",\"id\":\"m1\",\"text\":\"调研结论\"}"
                + "]}");
        eq(steps.size(), 3, "agent steps count");
        eq(steps.get(0).summary(), "a.java", "agent tool_use summary");
        eq(steps.get(2).text(), "调研结论", "agent assistant reply");
    }

    private static void testBatch03BookmarkAndBootSessionContracts() {
        // #8 + R2-A02: 仅排除当前正在运行的 live:<activeRunId>: 未落盘用户消息；已落盘轮次 live:rN:* 与 u:/a: 均计入 nth
        List<UiBlock> blocks = List.of(
            new MsgHeaderBlock("h1", "u:11111111-1111-1111-1111-111111111111", "user", "你", "", false),
            new ParagraphBlock("p1", "u:11111111-1111-1111-1111-111111111111", "user", "body", 0, 0, "", false, "重复提问", List.of()),
            new MsgFooterBlock("f1", "u:11111111-1111-1111-1111-111111111111", "user", "", "重复提问", false),
            new MsgHeaderBlock("h2", "u:22222222-2222-2222-2222-222222222222", "user", "你", "", false),
            new ParagraphBlock("p2", "u:22222222-2222-2222-2222-222222222222", "user", "body", 0, 0, "", false, "重复提问", List.of()),
            new MsgFooterBlock("f2", "u:22222222-2222-2222-2222-222222222222", "user", "", "重复提问", false),
            new MsgHeaderBlock("h3", "live:r1:u0", "user", "你", "", false),
            new ParagraphBlock("p3", "live:r1:u0", "user", "body", 0, 0, "", false, "重复提问", List.of()),
            new MsgFooterBlock("f3", "live:r1:u0", "user", "", "重复提问", false)
        );
        eq(DrawerLogic.countLaterBookmarkMatches(blocks, "f1", "user", "重复提问", "r1"), 1,
            "R2-A02: active r1 excludes unpersisted live:r1:u0 (1 match)");
        eq(DrawerLogic.countLaterBookmarkMatches(blocks, "f2", "user", "重复提问", "r1"), 0,
            "R2-A02: active r1 excludes unpersisted live:r1:u0 from f2 (0 match)");
        eq(DrawerLogic.countLaterBookmarkMatches(blocks, "f3", "user", "重复提问", "r1"), 0,
            "R2-A02: clicking f3 itself returns 0");
        eq(DrawerLogic.countLaterBookmarkMatches(blocks, "f1", "user", "重复提问", ""), 2,
            "R2-A02: persisted live:r1:u0 (activeRunId='') counts 2 later matches");
        eq(DrawerLogic.countLaterBookmarkMatches(blocks, "f2", "user", "重复提问"), 1,
            "R2-A02: 4-arg persisted live:r1:u0 counts 1 later match");
        eq(DrawerLogic.countLaterBookmarkMatches(blocks, "f3", "user", "重复提问"), 0,
            "R2-A02: f3 at end returns 0");

        List<UiBlock> liveBlocks = List.of(
            new MsgFooterBlock("u:uuid-0:foot", "u:uuid-0", "user", "", "hello", false),
            new MsgFooterBlock("live:r1:u:foot", "live:r1:u", "user", "", "hello", false),
            new MsgFooterBlock("live:r1:a:foot", "live:r1:a", "assistant", "", "OK", false),
            new MsgFooterBlock("live:r2:u:foot", "live:r2:u", "user", "", "hello", false),
            new MsgFooterBlock("live:r2:a:foot", "live:r2:a", "assistant", "", "OK", false)
        );
        eq(DrawerLogic.countLaterBookmarkMatches(liveBlocks, "live:r1:u:foot", "user", "hello", "r2"), 0,
            "R2-A02: active r2 excludes unpersisted live:r2:u (nth=0)");
        eq(DrawerLogic.countLaterBookmarkMatches(liveBlocks, "live:r1:u:foot", "user", "hello", ""), 1,
            "R2-A02: finished live:r1 + live:r2 user blocks count nth=1");
        eq(DrawerLogic.countLaterBookmarkMatches(liveBlocks, "live:r1:u:foot", "user", "hello"), 1,
            "R2-A02: 4-arg finished multi-turn live user blocks count nth=1");
        eq(DrawerLogic.countLaterBookmarkMatches(liveBlocks, "live:r1:a:foot", "assistant", "OK", "r2"), 1,
            "R2-A02: assistant footer from r2 counts even when r2 is active (persisted on run_end)");
        eq(DrawerLogic.countLaterBookmarkMatches(liveBlocks, "live:r1:a:foot", "assistant", "OK"), 1,
            "R2-A02: 4-arg finished multi-turn live assistant blocks count nth=1");

        // M-03: countLaterBookmarkMatches normalizes CRLF / CR to match LF cleanly
        List<UiBlock> crlfBlocks = List.of(
            new MsgFooterBlock("f_crlf_1", "live:r1:a", "assistant", "", "a\r\n\r\nb", false),
            new MsgFooterBlock("f_crlf_2", "live:r2:a", "assistant", "", "a\n\nb", false),
            new MsgFooterBlock("f_crlf_3", "live:r3:a", "assistant", "", "a b diff", false)
        );
        eq(DrawerLogic.countLaterBookmarkMatches(crlfBlocks, "f_crlf_1", "assistant", "a\n\nb"), 1,
            "M-03: CRLF matches LF later block without falsely counting space-collapsed 'a b diff'");

        // M-07: 工具前置回复优先定位可读正文块，无正文时退回工具组
        String toolReplyUuid = "33333333-3333-3333-3333-333333333333";
        String toolOnlyUuid = "44444444-4444-4444-4444-444444444444";
        List<UiBlock> toolPrefixedBlocks = List.of(
            new MsgHeaderBlock("th1", "a:" + toolReplyUuid, "assistant", "AI", "", false),
            new ToolGroupBlock("tg1", "a:" + toolReplyUuid, "assistant", "tool", "工具 · 2", "done", false, List.of()),
            new ParagraphBlock("tp1", "a:" + toolReplyUuid, "assistant", "body", 0, 0, "", false, "真正的回答正文", List.of()),
            new MsgFooterBlock("tf1", "a:" + toolReplyUuid, "assistant", "", "真正的回答正文", false),
            new MsgHeaderBlock("th2", "a:" + toolOnlyUuid, "assistant", "AI", "", false),
            new ToolGroupBlock("tg2", "a:" + toolOnlyUuid, "assistant", "tool", "工具 · 1", "done", false, List.of()),
            new MsgFooterBlock("tf2", "a:" + toolOnlyUuid, "assistant", "", "", false)
        );
        eq(DrawerLogic.findBookmarkBlockIndex(toolPrefixedBlocks, toolReplyUuid, 0, "真正的回答正文"), 2,
            "M-07: tool-prefixed reply bookmark jumps to readable ParagraphBlock instead of ToolGroupBlock");
        eq(DrawerLogic.findBookmarkBlockIndex(toolPrefixedBlocks, toolOnlyUuid, 0, ""), 5,
            "M-07: tool-only reply without prose falls back to ToolGroupBlock");

        // #19: 重建恢复上次活跃会话（而非列表首条 A），且延迟到达列表不得覆盖用户重建后手动新建/切入
        List<SessionSummary> sessions = List.of(
            new SessionSummary("sess-A", "会话 A", 200L, 100L, false, 0, "/w"),
            new SessionSummary("sess-B", "会话 B", 100L, 50L, false, 0, "/w")
        );
        DrawerLogic.BootSessionDecision dRestoreB = DrawerLogic.resolveBootSession("sess-B", true, sessions, false);
        eq(dRestoreB.action(), DrawerLogic.BootAction.OPEN_SESSION, "#19 restores saved sess-B action");
        eq(dRestoreB.session() != null ? dRestoreB.session().id() : "", "sess-B", "#19 picks sess-B over list[0]=sess-A");

        DrawerLogic.BootSessionDecision dNewChatSaved = DrawerLogic.resolveBootSession("", true, sessions, false);
        eq(dNewChatSaved.action(), DrawerLogic.BootAction.OPEN_NEW_CHAT, "#19 saved empty session restores new chat");

        DrawerLogic.BootSessionDecision dUserActed = DrawerLogic.resolveBootSession("sess-B", true, sessions, true);
        eq(dUserActed.action(), DrawerLogic.BootAction.NO_OP, "#19 delayed sessions list must not override user selection");

        DrawerLogic.BootSessionDecision dFirstInstall = DrawerLogic.resolveBootSession("", false, sessions, false);
        eq(dFirstInstall.action(), DrawerLogic.BootAction.OPEN_SESSION, "#19 fresh install falls back to first session");
        eq(dFirstInstall.session() != null ? dFirstInstall.session().id() : "", "sess-A", "#19 fresh install picks sess-A");
    }

    private static void testBatch05ProjectMoveAndWorkspaceDirContracts() {
        // #21: ChatState.withCwd updates active session cwd without bumping blocksSeq; active vs inactive move guard
        ChatState st = ChatState.initial(1L, "sess-A", "A").withCwd("/ws/proj-A");
        eq(st.cwd(), "/ws/proj-A", "#21 ChatState.withCwd sets initial cwd");
        long seqBefore = st.blocksSeq();
        ChatState moved = st.withCwd("/ws/proj-B");
        eq(moved.cwd(), "/ws/proj-B", "#21 ChatState.withCwd updates active cwd to proj-B");
        eq(moved.blocksSeq(), seqBefore, "#21 ChatState.withCwd does not bump blocksSeq");

        assertTrue(WorkspaceDirPolicy.shouldApplyMovedProjectToActive("sess-A", "sess-A"),
            "#21 moving active session applies to active cwd & file tree");
        assertTrue(!WorkspaceDirPolicy.shouldApplyMovedProjectToActive("sess-B", "sess-A"),
            "#21 moving inactive session sess-B MUST NOT alter active sess-A tree root");

        // #22: Global CFG.workspace from /api/sessions must not override active project P or draft project P
        eq(WorkspaceDirPolicy.resolveDetectedGlobalWorkspace("sess-P", "/ws/proj-P", "", "/ws"), "",
            "#22 active session in proj-P ignores global /ws overwrite");
        eq(WorkspaceDirPolicy.resolveDetectedGlobalWorkspace("", "", "/ws/proj-P", "/ws"), "",
            "#22 draft project proj-P ignores global /ws overwrite");
        eq(WorkspaceDirPolicy.resolveDetectedGlobalWorkspace("", "", "", "/ws"), "/ws",
            "#22 plain new chat adopts global /ws");
        eq(WorkspaceDirPolicy.resolveDetectedGlobalWorkspace("sess-no-cwd", "", "", "/ws"), "/ws",
            "#22 session without cwd falls back to global /ws");

        // Gate 2 Low #2: external re-move updates store cwd B -> C and clears stale activeSessionOverride
        assertTrue(WorkspaceDirPolicy.shouldClearCwdOverrideOnStoreUpdate("sess-A", "/ws/proj-B", "/ws/proj-C", "sess-A", "/ws/proj-B"),
            "#21-ext store cwd B -> C clears stale override B");
        assertTrue(!WorkspaceDirPolicy.shouldClearCwdOverrideOnStoreUpdate("sess-new", "", "/ws/proj-P", "sess-new", "/ws/proj-P"),
            "#21-ext initial load matching adopted override keeps state consistent");
        assertTrue(!WorkspaceDirPolicy.shouldClearCwdOverrideOnStoreUpdate("sess-A", "/ws/proj-B", "", "sess-A", "/ws/proj-B"),
            "#21-ext empty loading cwd does not clear override");

        // R2-A12: withRefreshedInitialPage propagates moved cwd on regular !hasMoreNewer refresh
        ha.chi.neo.ui.model.NativeSessionPage movedPage = BlockCodec.decodeSessionPage(
            "{\"id\":\"sess-A\",\"title\":\"A\",\"cwd\":\"/ws/proj-moved\",\"schemaEpoch\":1,"
            + "\"cursor\":\"0:0\",\"hasMore\":false,\"size\":10,\"busBoot\":\"b1\",\"busSeq\":1,"
            + "\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b1\",\"msgId\":\"m1\",\"role\":\"user\",\"variant\":\"body\",\"text\":\"hi\"}]}"
        );
        ChatState refreshedMoved = moved.withRefreshedInitialPage(movedPage);
        eq(refreshedMoved.cwd(), "/ws/proj-moved", "R2-A12: withRefreshedInitialPage carries updated moved cwd");
    }

    private static void testFloatTimestampsAndDrawerRefreshContracts() {
        // 1. Floating-point mtime / lastActiveAt / at across DrawerCodec and LiveStatusCodec
        DrawerModels.SearchResultPage sr = DrawerCodec.parseSearchResults(
            "{\"q\":\"float\",\"total\":1,\"results\":[{\"id\":\"s-f\",\"title\":\"T\",\"snippet\":\"...\",\"count\":1,\"inTitle\":true,\"mtime\":1796936815257.4175,\"pinned\":0}]}");
        eq(sr.results().get(0).mtime(), 1796936815257L, "DrawerCodec search hit parses fractional mtimeMs");

        List<DrawerModels.AgentRecord> ags = DrawerCodec.parseAgentsLedger(
            "{\"records\":[{\"k\":\"spawn\",\"id\":\"a1\",\"tool\":\"t1\",\"name\":\"worker\",\"at\":1796936815257.875}]}");
        eq(ags.get(0).at(), 1796936815257L, "DrawerCodec agents ledger parses fractional at");

        LiveStatusModels.LiveSnapshot bgSnap = LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse(
            "{\"acpBg\":{\"s1\":[{\"id\":\"bg-f\",\"type\":\"shell\",\"desc\":\"cmd\",\"observable\":true,"
            + "\"startedAt\":1796936810000,\"lastActiveAt\":1796936815257.4175,\"expiresAt\":1796936915257.5}]}}")));
        List<LiveStatusModels.BgTaskInfo> bgList = bgSnap.bgTasksForSession("s1", "");
        eq(bgList.size(), 1, "acpBg decoded");
        eq(bgList.get(0).lastActiveAt(), 1796936815257L, "LiveStatusCodec acpBg parses fractional lastActiveAt");
        eq(bgList.get(0).expiresAt(), 1796936915257L, "LiveStatusCodec acpBg parses fractional expiresAt");

        // 2. session_created decoding via StreamEventCodec
        NativeStreamEvent createdEv = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"session_created\",\"sessionId\":\"s-new-1\",\"runId\":\"r-new-1\",\"cwd\":\"/ws/p\"}");
        assertTrue(createdEv instanceof NativeStreamEvent.SessionCreated sc
            && "s-new-1".equals(sc.sessionId()) && "r-new-1".equals(sc.runId()) && "/ws/p".equals(sc.cwd()),
            "StreamEventCodec decodes session_created");

        // 3. DrawerRefreshTracker: non-resume replay suppressed, resume catchup coalesced on Sync, live events refresh properly
        DrawerRefreshTracker tracker = new DrawerRefreshTracker();
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot1", "c1", 10L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "initial non-resume hello does not immediately refresh");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_start", "s-old", "r1", false)), DrawerRefreshTracker.Action.NONE,
            "replayed run_start during non-resume replay suppressed");
        eq(tracker.onEvent(new NativeStreamEvent.SessionCreated("s-new", "r1", "/ws")), DrawerRefreshTracker.Action.NONE,
            "replayed session_created during non-resume replay suppressed");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_end", "s-old", "r1", false)), DrawerRefreshTracker.Action.NONE,
            "replayed run_end during non-resume replay suppressed");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.NONE,
            "non-resume sync without boot change or meta change does not fire redundant refresh");

        // Live events after Sync
        eq(tracker.onEvent(new NativeStreamEvent.SessionCreated("s-live-new", "r2", "/ws")), DrawerRefreshTracker.Action.IMMEDIATE,
            "live session_created triggers immediate refresh");
        eq(tracker.onEvent(new NativeStreamEvent.SessionGone("s-gone")), DrawerRefreshTracker.Action.IMMEDIATE,
            "live session_gone triggers immediate refresh");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_start", "", "r-blank", false)), DrawerRefreshTracker.Action.NONE,
            "live run_start with blank sessionId does not trigger refresh");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_start", "s-older", "r-resume", false)), DrawerRefreshTracker.Action.DELAYED,
            "live run_start resuming existing session schedules delayed refresh");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_start", "s-older", "r-resume", false)), DrawerRefreshTracker.Action.NONE,
            "duplicate live run_start for same runId deduplicated");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_end", "s-older", "r-resume", false)), DrawerRefreshTracker.Action.IMMEDIATE,
            "live run_end triggers immediate refresh");

        // Resume catchup coalesces multiple missed events into single refresh on Sync
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot1", "c2", 20L, 1, true)), DrawerRefreshTracker.Action.NONE,
            "resume hello starts replay window");
        eq(tracker.onEvent(new NativeStreamEvent.SessionCreated("s-missed", "r3", "/ws")), DrawerRefreshTracker.Action.NONE,
            "resume catchup session_created coalesced until sync");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_end", "s-missed", "r3", false)), DrawerRefreshTracker.Action.NONE,
            "resume catchup run_end coalesced until sync");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "resume sync flushes coalesced refresh once");

        // Gateway restart (boot1 -> boot2) refreshes once on Sync even with resume=false
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot2", "c3", 1L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "gateway restart hello defers refresh to sync");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "gateway restart sync triggers single refresh");

        // Interrupted replay #1: resume=true catchup interrupted before Sync -> subsequent Hello must keep pendingOnSync sticky
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot2", "c4", 10L, 1, true)), DrawerRefreshTracker.Action.NONE,
            "interrupted resume catchup hello starts replay");
        eq(tracker.onEvent(new NativeStreamEvent.SessionCreated("s-dropped-before-sync", "r4", "/ws")), DrawerRefreshTracker.Action.NONE,
            "interrupted resume catchup records session_created pending");
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot2", "c5", 11L, 1, true)), DrawerRefreshTracker.Action.NONE,
            "reconnect hello before sync keeps prior pendingOnSync");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "sync after interrupted resume catchup flushes sticky pending refresh");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.NONE,
            "subsequent sync after flush does not repeat refresh");

        // Interrupted replay #2: boot2 -> boot3 restart interrupted before Sync -> next Hello(boot3) keeps pendingOnSync sticky
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot3", "c6", 1L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "interrupted restart hello sets pendingOnSync");
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot3", "c7", 1L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "second hello with same new boot before sync keeps pendingOnSync");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "sync after interrupted restart flushes sticky pending refresh");

        // Interrupted replay #3: mid-replay session switch drops stale Sync(gen=1) and starts new Hello(resume=false)
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot3", "c8", 5L, 1, true)), DrawerRefreshTracker.Action.NONE,
            "mid-replay session switch starts resume replay");
        eq(tracker.onEvent(new NativeStreamEvent.SessionMeta("s-renamed", "rename", "新名字", 0L, false)), DrawerRefreshTracker.Action.NONE,
            "session_meta during interrupted replay sets pendingOnSync");
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot3", "c9", 6L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "new session hello(resume=false) before prior sync preserves pendingOnSync");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "new session sync flushes sticky pending refresh from interrupted replay");
    }

    private static void testR35ReconnectCatchupAndExternalMessageInvalidation() {
        ParagraphBlock b1 = new ParagraphBlock("u:1:b0", "u:1", "user", "body", 0, 0, "", false, "第一问", List.of());
        ParagraphBlock b2 = new ParagraphBlock("a:1:b0", "a:1", "assistant", "body", 0, 0, "", false, "第一答", List.of());
        ParagraphBlock b3 = new ParagraphBlock("a:2:b0", "a:2", "assistant", "body", 0, 0, "", false, "落盘第二答", List.of());
        ParagraphBlock liveBlk = new ParagraphBlock("live:r1:a1:b0", "live:r1:a1", "assistant", "body", 0, 0, "", false, "流式补发内容", List.of());

        DrawerRefreshTracker tracker = new DrawerRefreshTracker();
        PermModeScopeTracker permTracker = new PermModeScopeTracker();
        permTracker.applyGlobal("default");

        // 0) 初始建连 boot-a 完成首轮 sync
        NativeSessionPage initPage = new NativeSessionPage(
            "s-r35", "初始标题", "/ws", 1, List.of(b1, b2), "0:0", false, 512L, "", Map.of(), "boot-a", 10L
        );
        ChatState chat = ChatState.initial(1L, "s-r35", "初始标题").withInitialPage(initPage).withConnection(true);
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot-a", "c0", 10L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "R-35 initial boot-a hello starts replay");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.NONE,
            "R-35 initial boot-a sync completes without redundant refresh");

        // 1) 断线后 Hello(resume=true) 续传：多条会话变更事件攒批至 Sync 收口单次刷新，同时 ChatState 增量合入标题与活块
        chat = chat.withConnection(false);
        long seqBeforeResume = chat.blocksSeq();
        long prependBeforeResume = chat.prependSeq();
        permTracker.onPermModeEvent(new NativeStreamEvent.PermModeChanged("plan", "s-r35", "r1"), "s-r35", "r1", "r1");

        NativeStreamEvent.Hello helloResume = new NativeStreamEvent.Hello(
            "boot-a", "c1", 15L, 1, true,
            LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse("{\"permMode\":\"default\",\"runs\":[]}")))
        );
        eq(tracker.onEvent(helloResume), DrawerRefreshTracker.Action.NONE,
            "R-35 resume=true hello starts catchup window without immediate refresh");
        permTracker.onSnapshotHello(!helloResume.resume(), helloResume.snapshot().permMode());
        eq(permTracker.effectiveMode("s-r35", "r1"), "plan",
            "R-35 resume=true hello preserves scoped permMode cache");
        chat = chat.withConnection(true);
        eq(chat.blocksSeq(), seqBeforeResume, "R-35 reconnect withConnection(true) does not bump blocksSeq");

        eq(tracker.onEvent(new NativeStreamEvent.SessionMeta("s-r35", "rename", "续传新标题", 0L, false)),
            DrawerRefreshTracker.Action.NONE, "R-35 catchup session_meta coalesced until Sync");
        chat = chat.withTitle("续传新标题");
        eq(tracker.onEvent(new NativeStreamEvent.SessionsChanged("move", List.of("s-other"), "/ws/p2")),
            DrawerRefreshTracker.Action.NONE, "R-35 catchup sessions_changed coalesced until Sync");
        eq(tracker.onEvent(new NativeStreamEvent.SessionCreated("s-bg-new", "r-bg", "/ws")),
            DrawerRefreshTracker.Action.NONE, "R-35 catchup session_created coalesced until Sync");

        NativeStreamEvent livePatch = new NativeStreamEvent.PatchBlocks("s-r35", "r1", "live:r1:a1", 1, 0, 0, List.of(liveBlk));
        BlockReducer.Document docAfterPatch = BlockReducer.applyEvent(chat.toDocument(), livePatch);
        chat = chat.withDocument(docAfterPatch, true);
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_end", "s-r35", "r1", false)),
            DrawerRefreshTracker.Action.NONE, "R-35 catchup run_end coalesced until Sync");

        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "R-35 resume=true Sync flushes all coalesced catchup mutations once");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.NONE,
            "R-35 duplicate Sync after resume flush is a no-op");
        eq(chat.title(), "续传新标题", "R-35 ChatState keeps renamed title from catchup");
        eq(chat.blocks().size(), 3, "R-35 ChatState holds [b1, b2, liveBlk] after catchup patch");
        eq(chat.blocksSeq(), seqBeforeResume + 1L, "R-35 catchup live patch bumped blocksSeq once");
        eq(chat.prependSeq(), prependBeforeResume, "R-35 catchup live patch kept prependSeq unchanged");

        // 2) 网关重启/陈旧 boot 触发 Hello(resume=false) 全量重连：重放期间抑制 run_start/session_created/run_end，Sync 触发全量刷新
        NativeStreamEvent.Hello helloFullSync = new NativeStreamEvent.Hello(
            "boot-b", "c2", 1L, 1, false,
            LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse("{\"permMode\":\"acceptEdits\",\"runs\":[]}")))
        );
        eq(tracker.onEvent(helloFullSync), DrawerRefreshTracker.Action.NONE,
            "R-35 resume=false boot-b hello defers full sync to Sync");
        permTracker.onSnapshotHello(!helloFullSync.resume(), helloFullSync.snapshot().permMode());
        eq(permTracker.effectiveMode("s-r35", "r1"), "acceptEdits",
            "R-35 resume=false hello resets stale scoped permMode cache to snapshot global mode");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_start", "s-r35", "r1", false)),
            DrawerRefreshTracker.Action.NONE, "R-35 resume=false replayed run_start suppressed");
        eq(tracker.onEvent(new NativeStreamEvent.SessionCreated("s-r35", "r1", "/ws")),
            DrawerRefreshTracker.Action.NONE, "R-35 resume=false replayed session_created suppressed");
        eq(tracker.onEvent(new NativeStreamEvent.RunLifecycle("run_end", "s-r35", "r1", false)),
            DrawerRefreshTracker.Action.NONE, "R-35 resume=false replayed run_end suppressed");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "R-35 resume=false boot change triggers full sync on Sync");

        NativeSessionPage fullSyncPage = new NativeSessionPage(
            "s-r35", "续传新标题", "/ws", 1, List.of(b1, b2, b3), "0:0", false, 900L, "", Map.of(), "boot-b", 1L
        );
        ChatState syncedChat = chat.withRefreshedInitialPage(fullSyncPage);
        assertTrue(!syncedChat.liveStreaming() && syncedChat.sseConnected(),
            "R-35 full sync withRefreshedInitialPage exits liveStreaming while keeping sseConnected");
        eq(syncedChat.blocks(), List.of(b1, b2, b3),
            "R-35 full sync replaces live block with authoritative persisted tail [b1, b2, b3]");
        eq(syncedChat.blocksSeq(), chat.blocksSeq() + 1L, "R-35 full sync bumped blocksSeq on block change");

        // 3) session_msg_deleted / session_msg_restored 外部变更：作为 ignored(Heartbeat) 不改本地块/不触发抽屉刷新，依赖重连全量同步收敛
        NativeStreamEvent delEv = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"session_msg_deleted\",\"sessionId\":\"s-r35\",\"which\":\"bot\",\"removed\":2,\"size\":256}"
        );
        NativeStreamEvent resEv = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"session_msg_restored\",\"sessionId\":\"s-r35\"}"
        );
        assertTrue(delEv instanceof NativeStreamEvent.Heartbeat hDel && "session_msg_deleted".equals(hDel.rawType()),
            "R-35 session_msg_deleted decodes to Heartbeat");
        assertTrue(resEv instanceof NativeStreamEvent.Heartbeat hRes && "session_msg_restored".equals(hRes.rawType()),
            "R-35 session_msg_restored decodes to Heartbeat");

        eq(tracker.onEvent(delEv), DrawerRefreshTracker.Action.NONE, "R-35 live session_msg_deleted is DrawerRefreshTracker no-op");
        eq(tracker.onEvent(resEv), DrawerRefreshTracker.Action.NONE, "R-35 live session_msg_restored is DrawerRefreshTracker no-op");
        BlockReducer.Document docCur = syncedChat.toDocument();
        assertTrue(BlockReducer.applyEvent(docCur, delEv) == docCur && BlockReducer.applyEvent(docCur, resEv) == docCur,
            "R-35 ignored msg delete/restore events are BlockReducer no-ops");

        // Even during resume=true catchup, receiving ONLY ignored msg delete/restore must not trigger drawer refresh
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot-b", "c3", 20L, 1, true)), DrawerRefreshTracker.Action.NONE,
            "R-35 resume catchup start for ignored events");
        eq(tracker.onEvent(delEv), DrawerRefreshTracker.Action.NONE, "R-35 catchup session_msg_deleted ignored");
        eq(tracker.onEvent(resEv), DrawerRefreshTracker.Action.NONE, "R-35 catchup session_msg_restored ignored");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.NONE,
            "R-35 resume sync with only ignored events does not fire drawer refresh");

        // External deletion converges via reconnect full-sync (Hello(boot-c, resume=false) -> Sync -> withRefreshedInitialPage)
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot-c", "c4", 1L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "R-35 external delete reconnect hello(resume=false)");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "R-35 external delete reconnect sync triggers full sync");
        NativeSessionPage afterExtDeletePage = new NativeSessionPage(
            "s-r35", "续传新标题", "/ws", 1, List.of(b1), "0:0", false, 256L, "", Map.of(), "boot-c", 1L
        );
        ChatState afterExtDelete = syncedChat.withRefreshedInitialPage(afterExtDeletePage);
        eq(afterExtDelete.blocks(), List.of(b1), "R-35 reconnect full sync converges external deletion to [b1]");
        eq(afterExtDelete.blocksSeq(), syncedChat.blocksSeq() + 1L, "R-35 external deletion full sync bumps blocksSeq");

        // External restore similarly converges via reconnect full-sync
        eq(tracker.onEvent(new NativeStreamEvent.Hello("boot-d", "c5", 1L, 1, false)), DrawerRefreshTracker.Action.NONE,
            "R-35 external restore reconnect hello(resume=false)");
        eq(tracker.onEvent(new NativeStreamEvent.Sync(1)), DrawerRefreshTracker.Action.IMMEDIATE,
            "R-35 external restore reconnect sync triggers full sync");
        NativeSessionPage afterExtRestorePage = new NativeSessionPage(
            "s-r35", "续传新标题", "/ws", 1, List.of(b1, b2), "0:0", false, 512L, "", Map.of(), "boot-d", 1L
        );
        ChatState afterExtRestore = afterExtDelete.withRefreshedInitialPage(afterExtRestorePage);
        eq(afterExtRestore.blocks(), List.of(b1, b2), "R-35 reconnect full sync converges external restore to [b1, b2]");
        eq(afterExtRestore.blocksSeq(), afterExtDelete.blocksSeq() + 1L, "R-35 external restore full sync bumps blocksSeq");
    }

    private static void testBeta05CompactedContextUsageResetAndPagination() {
        // 1) Live SSE compacted without post (-1) must clear stale 68k while preserving window/compactLine
        ContextUsageState before = new ContextUsageState(68_000, 250_000, 200_000, false);
        eq(before.percent(), 34, "pre-compact 68k / 200k is 34%");
        ContextUsageState afterNullCompact = before.withCompacting(true).withCompacted(-1);
        eq(afterNullCompact.contextTokens(), -1, "withCompacted(-1) clears stale contextTokens");
        eq(afterNullCompact.contextWindow(), 250_000, "withCompacted(-1) preserves contextWindow");
        eq(afterNullCompact.compactLine(), 200_000, "withCompacted(-1) preserves compactLine");
        assertTrue(!afterNullCompact.compacting(), "withCompacted(-1) clears compacting flag");
        assertTrue(!afterNullCompact.hasBarData(), "withCompacted(-1) resets bar fill to 0% (hasBarData=false)");
        assertTrue(afterNullCompact.hasDisplayData(), "withCompacted(-1) keeps bar visible when compactLine > 0");
        eq(afterNullCompact.percent(), -1, "withCompacted(-1) percent is -1");
        eq(afterNullCompact.level(), ContextUsageState.Level.NORMAL, "withCompacted(-1) level resets to NORMAL");

        // Exact postTokens still updates cleanly
        ContextUsageState afterKnownCompact = before.withCompacting(true).withCompacted(9_500);
        eq(afterKnownCompact.contextTokens(), 9_500, "withCompacted(9500) records exact postTokens");
        assertTrue(afterKnownCompact.hasBarData() && afterKnownCompact.percent() == 5, "withCompacted(9500) updates percent");

        // 2) BlockCodec.decodeSessionPage decodes contextCleared flag cleanly
        NativeSessionPage decCleared = BlockCodec.decodeSessionPage(
            "{\"id\":\"s-cmp\",\"title\":\"t\",\"cwd\":\"/w\",\"blocks\":[],\"contextCleared\":true}"
        );
        eq(decCleared.contextTokens(), -1, "decoded contextCleared page has contextTokens=-1");
        assertTrue(decCleared.contextCleared(), "decoded contextCleared page sets contextCleared=true");
        NativeSessionPage decOlder = BlockCodec.decodeSessionPage(
            "{\"id\":\"s-cmp\",\"title\":\"t\",\"cwd\":\"/w\",\"blocks\":[]}"
        );
        eq(decOlder.contextTokens(), -1, "decoded older page without contextTokens has -1");
        assertTrue(!decOlder.contextCleared(), "decoded older page defaults contextCleared=false");

        // 3) Initial & refreshed latest pages with contextCleared=true clear stale 68k (single-page & multi-page),
        //    whereas older-page pagination (withOlderPage) never touches contextUsage
        UiBlock bNew = new ParagraphBlock("p-new", "m-new", "assistant", "body", 0, 0, "", false, "上下文已压缩", List.of());
        UiBlock bOld = new ParagraphBlock("p-old", "m-old", "user", "body", 0, 0, "", false, "历史提问", List.of());
        NativeSessionPage initWith68k = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bNew), "200:0", true, 400L, "", Map.of(), "boot-1", 10L, 68_000
        );
        ChatState st = ChatState.initial(1L, "s-cmp", "t")
            .withContextUsage(new ContextUsageState(-1, 250_000, 200_000, false))
            .withInitialPage(initWith68k);
        eq(st.contextUsage().contextTokens(), 68_000, "initial page populates 68k");

        // Older page load omits contextTokens and must preserve 68k
        NativeSessionPage olderPage = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bOld), "0:0", false, 400L, "", Map.of(), "boot-1", 10L, -1
        );
        ChatState stMulti = st.withOlderPage(olderPage);
        eq(stMulti.pages().size(), 2, "withOlderPage creates 2-page window");
        eq(stMulti.contextUsage().contextTokens(), 68_000, "withOlderPage preserves 68k contextUsage");

        // Older page even if contextCleared were true must still never touch contextUsage
        NativeSessionPage olderWithFlag = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bOld), "0:0", false, 400L, "", Map.of(), "boot-1", 10L, -1, 0L, 0, "", false, false, List.of(), true
        );
        eq(st.withOlderPage(olderWithFlag).contextUsage().contextTokens(), 68_000, "withOlderPage never mutates contextUsage");

        // Refreshed latest page with contextCleared=true clears stale 68k on BOTH single-page and multi-page (PageWindowReducer.refreshTailPage)
        NativeSessionPage clearedTail = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bNew), "200:0", true, 500L, "", Map.of(), "boot-1", 12L, -1, 0L, 0, "", false, false, List.of(), true
        );
        ChatState refreshedSingle = st.withRefreshedInitialPage(clearedTail);
        eq(refreshedSingle.contextUsage().contextTokens(), -1, "single-page withRefreshedInitialPage(contextCleared=true) clears stale 68k");
        eq(refreshedSingle.contextUsage().compactLine(), 200_000, "single-page clear preserves compactLine");

        ChatState refreshedMulti = stMulti.withRefreshedInitialPage(clearedTail);
        eq(refreshedMulti.pages().size(), 2, "multi-page refreshTailPage keeps both pages");
        eq(refreshedMulti.contextUsage().contextTokens(), -1, "multi-page refreshTailPage(contextCleared=true) clears stale 68k");
        eq(refreshedMulti.contextUsage().compactLine(), 200_000, "multi-page refreshTailPage clear preserves compactLine");

        // Reload via withInitialPage(contextCleared=true) also clears pre-populated stale usage
        ChatState reloaded = st.withInitialPage(clearedTail);
        eq(reloaded.contextUsage().contextTokens(), -1, "withInitialPage(contextCleared=true) clears stale 68k");
        eq(reloaded.contextUsage().contextWindow(), 250_000, "withInitialPage clear preserves contextWindow");

        // 4) [P1-6] Active live SSE (liveStreaming && sseConnected) protects live 70k usage from stale silent-refresh clear,
        //    whereas cache-hit switch (!sseConnected) still clears stale 68k (both single-page and multi-page)
        ChatState liveSingle = st
            .withContextUsage(new ContextUsageState(70_000, 250_000, 200_000, false))
            .withDocument(st.toDocument(), true)
            .withConnection(true);
        ChatState liveSingleRefreshed = liveSingle.withRefreshedInitialPage(clearedTail);
        eq(liveSingleRefreshed.contextUsage().contextTokens(), 70_000,
            "P1-6 single-page liveStreaming&&sseConnected protects live 70k from contextCleared silent refresh");

        ChatState liveMulti = stMulti
            .withContextUsage(new ContextUsageState(70_000, 250_000, 200_000, false))
            .withDocument(stMulti.toDocument(), true)
            .withConnection(true);
        ChatState liveMultiRefreshed = liveMulti.withRefreshedInitialPage(clearedTail);
        eq(liveMultiRefreshed.contextUsage().contextTokens(), 70_000,
            "P1-6 multi-page refreshTailPage liveStreaming&&sseConnected protects live 70k from contextCleared silent refresh");

        ChatState disconnectedSwitch = liveSingle.withConnection(false)
            .withContextUsage(new ContextUsageState(68_000, 250_000, 200_000, false));
        eq(disconnectedSwitch.withRefreshedInitialPage(clearedTail).contextUsage().contextTokens(), -1,
            "P1-6 cache-hit switch (!sseConnected) still clears stale 68k on contextCleared");

        // 5) [P2-4] PageWindowReducer.appendNewerPage propagates contextTokens / contextCleared upon reaching live tail (!hasMoreNewer)
        NativeSessionPage anchoredPage = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bOld), "0:0", false, 500L, "", Map.of(), "boot-1", 10L, 68_000,
            0L, 0, "100:0", true, false, List.of(), false
        );
        ChatState anchored = ChatState.initial(1L, "s-cmp", "t")
            .withContextUsage(new ContextUsageState(-1, 250_000, 200_000, false))
            .withInitialPage(anchoredPage);
        UiBlock bMid = new ParagraphBlock("p-mid", "m-mid", "assistant", "body", 0, 0, "", false, "中间页", List.of());
        NativeSessionPage midNewer = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bMid), "100:0", false, 500L, "", Map.of(), "boot-1", 11L, 12_000,
            0L, 0, "200:0", true, false, List.of(), true
        );
        ChatState afterMid = anchored.withNewerPage(midNewer);
        eq(afterMid.contextUsage().contextTokens(), 68_000,
            "P2-4 intermediate newer page (hasMoreNewer=true) does not overwrite contextUsage");

        NativeSessionPage tailWith42k = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bNew), "200:0", false, 500L, "", Map.of(), "boot-1", 12L, 42_000,
            0L, 0, "", false, false, List.of(), false
        );
        eq(afterMid.withNewerPage(tailWith42k).contextUsage().contextTokens(), 42_000,
            "P2-4 reaching live tail (!hasMoreNewer) propagates contextTokens=42k");

        NativeSessionPage tailCleared = new NativeSessionPage(
            "s-cmp", "t", "/w", 1, List.of(bNew), "200:0", false, 500L, "", Map.of(), "boot-1", 13L, -1,
            0L, 0, "", false, false, List.of(), true
        );
        eq(afterMid.withNewerPage(tailCleared).contextUsage().contextTokens(), -1,
            "P2-4 reaching live tail (!hasMoreNewer) with contextCleared clears stale usage when not live SSE");
        ChatState liveTailAnchor = afterMid
            .withContextUsage(new ContextUsageState(70_000, 250_000, 200_000, false))
            .withDocument(afterMid.toDocument(), true)
            .withConnection(true);
        eq(liveTailAnchor.withNewerPage(tailCleared).contextUsage().contextTokens(), 70_000,
            "P2-4 reaching live tail with liveStreaming&&sseConnected protects live 70k from contextCleared");
    }

    private static void testR2H04CompoundCursorContiguity() {
        List<UiBlock> anchorBlocks = new java.util.ArrayList<>(120);
        for (int i = 123; i < 243; i++) {
            anchorBlocks.add(new ParagraphBlock("o0:b" + i, "m:" + i, "assistant", "body", 0, 0, "", false, "blk-" + i, List.of()));
        }
        NativeSessionPage p0 = new NativeSessionPage(
            "s-r2h04", "t", "/w", 1, anchorBlocks, "0:123", true, 30_000L, "", Map.of(), "boot-1", 10L, -1,
            0L, 0, "0:243", true, true, List.of(), false
        );
        ChatState st = ChatState.initial(1L, "s-r2h04", "t").withInitialPage(p0);

        // 1) 同字节偏移倒退回 0:0 且 120 块仅覆盖 [0, 120) 未覆盖期望切点 243：必须拒收，绝不拼接成乱序窗口
        List<UiBlock> regressedBlocks = new java.util.ArrayList<>(120);
        for (int i = 0; i < 120; i++) {
            regressedBlocks.add(new ParagraphBlock("o0:b" + i, "m:" + i, "assistant", "body", 0, 0, "", false, "old-" + i, List.of()));
        }
        NativeSessionPage badRegressed = new NativeSessionPage(
            "s-r2h04", "t", "/w", 1, regressedBlocks, "0:0", false, 30_000L, "", Map.of(), "boot-1", 11L, -1,
            0L, 0, "8780:0", true, false, List.of(), false
        );
        ChatState afterBad = st.withNewerPage(badRegressed);
        eq(afterBad.pages().size(), 1, "R2-H04: regressed 0:0 page not covering 0:243 must be rejected");
        eq(afterBad.blocks().size(), 120, "R2-H04: rejected regressed page adds zero out-of-order blocks");
        eq(afterBad.blocks().get(0).blockId(), "o0:b123", "R2-H04: window head stays intact");
        eq(afterBad.blocks().get(119).blockId(), "o0:b242", "R2-H04: window tail stays intact");

        // 2) 同字节偏移且覆盖切点 243 的有效重叠页 [200, 280)：必须接纳并按序去重
        List<UiBlock> overlapBlocks = new java.util.ArrayList<>(80);
        for (int i = 200; i < 280; i++) {
            overlapBlocks.add(new ParagraphBlock("o0:b" + i, "m:" + i, "assistant", "body", 0, 0, "", false, "blk-" + i, List.of()));
        }
        NativeSessionPage goodOverlap = new NativeSessionPage(
            "s-r2h04", "t", "/w", 1, overlapBlocks, "0:200", true, 30_000L, "", Map.of(), "boot-1", 12L, -1,
            0L, 0, "8780:0", true, false, List.of(), false
        );
        ChatState afterOverlap = st.withNewerPage(goodOverlap);
        eq(afterOverlap.pages().size(), 2, "R2-H04: overlapping same-offset page spanning 0:243 is accepted");
        eq(afterOverlap.blocks().size(), 157, "R2-H04: overlapping blocks deduplicated cleanly (123..279)");
        eq(afterOverlap.blocks().get(156).blockId(), "o0:b279", "R2-H04: tail advances cleanly to b279");

        // 3) 精确对齐 0:243 的同偏移续页：正常接纳
        List<UiBlock> exactBlocks = new java.util.ArrayList<>(10);
        for (int i = 243; i < 253; i++) {
            exactBlocks.add(new ParagraphBlock("o0:b" + i, "m:" + i, "assistant", "body", 0, 0, "", false, "blk-" + i, List.of()));
        }
        NativeSessionPage goodExact = new NativeSessionPage(
            "s-r2h04", "t", "/w", 1, exactBlocks, "0:243", true, 30_000L, "", Map.of(), "boot-1", 13L, -1,
            0L, 0, "", false, false, List.of(), false
        );
        ChatState afterExact = st.withNewerPage(goodExact);
        eq(afterExact.pages().size(), 2, "R2-H04: exact 0:243 continuation accepted");
        eq(afterExact.blocks().size(), 130, "R2-H04: exact continuation appends 10 blocks");

        // 4) R3-H03 & R3-L03: newerHasMore=false 时，若实际游标大幅倒退且无任何 blockId 重叠（既含同字节偏移又含不同字节偏移），绝不得放行乱序旧页
        List<UiBlock> smallOldTail = new java.util.ArrayList<>(12);
        for (int i = 0; i < 12; i++) {
            smallOldTail.add(new ParagraphBlock("o0:b" + i, "m:" + i, "assistant", "body", 0, 0, "", false, "old-eof-" + i, List.of()));
        }
        NativeSessionPage disjointSameOffsetEof = new NativeSessionPage(
            "s-r2h04", "t", "/w", 1, smallOldTail, "0:0", false, 30_000L, "", Map.of(), "boot-1", 14L, -1,
            0L, 0, "", false, false, List.of(), false
        );
        ChatState afterDisjointSame = st.withNewerPage(disjointSameOffsetEof);
        eq(afterDisjointSame.pages().size(), 1, "R3-H03: disjoint same-offset page with newerHasMore=false must be rejected");
        eq(afterDisjointSame.blocks().size(), 120, "R3-H03: rejected same-offset EOF page adds zero blocks");

        NativeSessionPage midAnchor = new NativeSessionPage(
            "s-r3h03-diff", "t", "/w", 1,
            List.of(new ParagraphBlock("o5000:b0", "m:5000", "assistant", "body", 0, 0, "", false, "mid-5000", List.of())),
            "5000:0", true, 30_000L, "", Map.of(), "boot-1", 10L, -1,
            0L, 0, "6000:0", true, true, List.of(), false
        );
        ChatState stMid = ChatState.initial(1L, "s-r3h03-diff", "t").withInitialPage(midAnchor);
        NativeSessionPage disjointDiffOffsetEof = new NativeSessionPage(
            "s-r3h03-diff", "t", "/w", 1, smallOldTail, "0:0", false, 30_000L, "", Map.of(), "boot-1", 15L, -1,
            0L, 0, "", false, false, List.of(), false
        );
        ChatState afterDisjointDiff = stMid.withNewerPage(disjointDiffOffsetEof);
        eq(afterDisjointDiff.pages().size(), 1, "R3-H03: disjoint earlier-offset page with newerHasMore=false must be rejected");
        eq(afterDisjointDiff.blocks().size(), 1, "R3-H03: window stays intact when earlier-offset non-overlapping EOF page arrives");

        // 合法 EOF 空页（会话恰好结束、无新块）必须正常收口 hasMoreNewer=false
        NativeSessionPage emptyEof = new NativeSessionPage(
            "s-r3h03-diff", "t", "/w", 1, List.of(), "6000:0", true, 30_000L, "", Map.of(), "boot-1", 16L, -1,
            0L, 0, "", false, false, List.of(), false
        );
        ChatState afterEmptyEof = stMid.withNewerPage(emptyEof);
        assertTrue(!afterEmptyEof.hasMoreNewer(), "R3-H03: legitimate empty EOF page closes hasMoreNewer cleanly");
    }

    private static void eq(Object actual, Object expected, String msg) {
        assertions++;
        if (actual == null ? expected != null : !actual.equals(expected)) {
            throw new AssertionError(msg + " — expected=[" + expected + "] actual=[" + actual + "]");
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }
}
