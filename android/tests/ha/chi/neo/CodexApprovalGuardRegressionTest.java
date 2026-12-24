package ha.chi.neo;

import ha.chi.neo.ui.composer.ComposerPermStripView;
import ha.chi.neo.ui.composer.ComposerReadOnlyHelper;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.model.BlockCodec;
import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalElicitationCard;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalLifecycle;
import ha.chi.neo.ui.model.CodexLoginModels.ElicitationField;
import ha.chi.neo.ui.model.CodexLoginModels.FieldType;
import ha.chi.neo.ui.model.CodexLoginModels.FileDiffPreview;
import ha.chi.neo.ui.model.CodexSessionGuard;
import ha.chi.neo.ui.model.LiveStatusCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.model.StreamEventCodec;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.shell.CodexShellGuard;
import ha.chi.neo.ui.widgets.PermCardStateHelper;
import ha.chi.neo.ui.widgets.PermCodexBridgeHelper;
import ha.chi.neo.ui.widgets.PermElicitationFormView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tier-2 回归测试（M-18 / C1-01 / C1-09 / C4-P0-01 / RED-NEW-11 / C4-P2-02 / C1-20）：
 * 1) Codex 审批协议对齐（behavior/always/serverEpoch、missingDiff 禁用本会话允许、guard 风险徽章 vs guard=null）；
 * 2) ApplyPatch changes[].diff 与 missingDiff/diffAvailable 解析，requestUserInput 与 MCP Elicitation 表单解析与回传结构，LiveStatusCodec 识别；
 * 3) StreamEventCodec/Hello 解析 bootId 与 engineEpoch，CodexShellGuard.onStreamHello 普通非 resume 重连不误杀活跃审批、仅在真实重启时推进纪元；
 * 4) CodexShellGuard 敏感表单 FLAG_SECURE 0->1 / 1->0 引用计数联动与清空零泄漏；
 * 5) SessionSummary.engine 解码、CodexShellGuard 跨引擎真实拦截与 ComposerView 只读锁 API。
 */
public final class CodexApprovalGuardRegressionTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testApprovalProtocolAndGuardBadges();
        testApplyPatchChangesAndMissingDiff();
        testRequestUserInputAndMcpElicitation();
        testLiveStatusCodecInteractiveTools();
        testStreamHelloAndEpochRestartGuard();
        testSensitiveWindowFlagSecureRefcount();
        testCrossEngineSessionGuardAndComposerLock();
        testR2ApprovalEndToEndPropagationAndGuards();
        testR2QuickBatchGuards409AndRelayDefault();
        testR22DecoupledEpochScenariosABCD();
        testR22BatchStaleEpoch409AndP12GuardsAndSubmitting();
        testAudit4PermJsonLeaksStripAndConfigSemantics();
        testR09PlanBDeviceControlMatrixAndCopy();
        System.out.println("PASS CodexApprovalGuardRegressionTest (" + passed + " checks)");
    }

    private static void testApprovalProtocolAndGuardBadges() {
        CodexShellGuard.resetStreamStateForTest();
        PermCodexBridgeHelper.setServerEpochForTest(5L);

        // 1) 基础 approve / decline 字段对齐网关 behavior + always + serverEpoch，并兼容 legacy decision
        Map<String, Object> allowOnce = PermCodexBridgeHelper.buildApproveFields(Map.of(), false, 5L);
        check("allow".equals(allowOnce.get("behavior")), "approve emits behavior=allow");
        check(Boolean.FALSE.equals(allowOnce.get("always")), "single approve emits always=false");
        check("allow".equals(allowOnce.get("decision")), "single approve keeps legacy decision=allow");
        check(Long.valueOf(5L).equals(allowOnce.get("serverEpoch")), "approve carries explicit serverEpoch");

        Map<String, Object> allowSession = PermCodexBridgeHelper.buildApproveFields(Map.of(), true, 0L);
        check("allow".equals(allowSession.get("behavior")), "session approve emits behavior=allow");
        check(Boolean.TRUE.equals(allowSession.get("always")), "session approve emits always=true");
        check("allow_always".equals(allowSession.get("decision")), "session approve keeps legacy decision=allow_always");
        check(Long.valueOf(5L).equals(allowSession.get("serverEpoch")), "serverEpoch falls back to currentServerEpoch");

        Map<String, Object> decline = PermCodexBridgeHelper.buildDeclineFields(0L);
        check("deny".equals(decline.get("behavior")), "decline emits behavior=deny");
        check(Boolean.FALSE.equals(decline.get("always")), "decline emits always=false");
        check("deny".equals(decline.get("decision")), "decline keeps legacy decision=deny");
        check(Long.valueOf(5L).equals(decline.get("serverEpoch")), "decline carries fallback serverEpoch");

        // 2) 普通命令（guard: null）不应被误判为 humanCheckpoint，也不应出现虚假风险徽章
        PermCardBlock ordinaryBlk = new PermCardBlock(
            "b-ord", "m-1", "assistant", "p-ord", "Bash", "ls -la",
            "{\"command\":\"ls -la\",\"cwd\":\"/ws\",\"guard\":null}", "", false
        );
        ApprovalElicitationCard ordCard = PermCodexBridgeHelper.buildCard(ordinaryBlk, null, 5L);
        check(!ordCard.humanCheckpoint(), "ordinary command with guard=null is not humanCheckpoint");
        check(ordCard.highRiskTokens().isEmpty(), "ordinary command with guard=null has no risk badge");
        check(ordCard.canApproveForSession(5L) && PermElicitationFormView.shouldShowApproveForSession(ordCard, 5L),
            "ordinary command allows Approve for session");

        // 3) 高危命令（guard 非空含 cat/what/risk）正确展示风险徽章并禁用本会话允许
        PermCardBlock guardedBlk = new PermCardBlock(
            "b-grd", "m-1", "assistant", "p-grd", "Bash", "cat ~/.codex/auth.json",
            "{\"command\":\"cat ~/.codex/auth.json\",\"cwd\":\"/ws\",\"guard\":{\"cat\":\"secret:private_creds\",\"what\":\"private_creds\",\"risk\":\"high\"}}",
            "", false
        );
        ApprovalElicitationCard grdCard = PermCodexBridgeHelper.buildCard(guardedBlk, null, 5L);
        check(grdCard.humanCheckpoint(), "guarded command marks humanCheckpoint");
        check(!grdCard.highRiskTokens().isEmpty() && grdCard.highRiskTokens().get(0).contains("high")
            && grdCard.highRiskTokens().get(0).contains("private_creds"),
            "guarded command surfaces risk/what badge cleanly");
        check(!grdCard.canApproveForSession(5L) && !PermElicitationFormView.shouldShowApproveForSession(grdCard, 5L),
            "guarded command disables Approve for session");

        // 4) live.detail 为纯命令文本时仍能从 block.detail JSON 恢复 cwd
        LiveStatusModels.PendingPermInfo bashLive = new LiveStatusModels.PendingPermInfo(
            "p-ord", "r-1", "Bash", "Bash", "ls -la", "ls -la",
            "", "", List.of("Bash"), false, "", "", false, false, List.of()
        );
        ApprovalElicitationCard bashCard = PermCodexBridgeHelper.buildCard(ordinaryBlk, bashLive, 5L);
        check("ls -la".equals(bashCard.command()) && "/ws".equals(bashCard.cwd()),
            "buildCard recovers cwd from block.detail JSON when live.detail is plain command");
    }

    private static void testApplyPatchChangesAndMissingDiff() {
        PermCodexBridgeHelper.setServerEpochForTest(2L);

        // 1) ApplyPatch 仅在 input.changes[].diff 携带补丁（无顶层 unifiedDiff）
        String changesJson = "{\"changes\":[{\"path\":\"src/App.java\",\"kind\":\"update\",\"diff\":\"@@ -1,2 +1,2 @@\\n-oldLine\\n+newLine\\n+extraLine\"}],\"missingDiff\":false,\"reason\":\"fix bug\"}";
        PermCardBlock patchBlk = new PermCardBlock(
            "b-patch", "m-2", "assistant", "p-patch", "ApplyPatch", "src/App.java", changesJson, "", false
        );
        ApprovalElicitationCard patchCard = PermCodexBridgeHelper.buildCard(patchBlk, null, 2L);
        FileDiffPreview diff = patchCard.diffPreview();
        check(diff != null && diff.available(), "ApplyPatch changes[].diff produces available FileDiffPreview");
        check(diff.addedLines() == 2 && diff.deletedLines() == 1, "ApplyPatch counts +2/-1 lines accurately");
        check(diff.unifiedDiff().contains("src/App.java") && diff.unifiedDiff().contains("+newLine"),
            "ApplyPatch diff preview includes path and hunk");
        check(!patchCard.humanCheckpoint() && PermElicitationFormView.shouldShowApproveForSession(patchCard, 2L),
            "normal ApplyPatch with diff allows session approve");

        // 2) ApplyPatch missingDiff=true（#66955）：展示警告、关闭本会话允许、提交强行归 false
        String missingJson = "{\"changes\":[],\"unifiedDiff\":\"\",\"diffAvailable\":false,\"missingDiff\":true,\"grantRoot\":\"/ws/src\",\"warning\":\"该补丁请求缺少 Diff 预览（#66955），请核对授权目录后再决定是否放行。\"}";
        PermCardBlock missBlk = new PermCardBlock(
            "b-miss", "m-2", "assistant", "p-miss", "ApplyPatch", "/ws/src", missingJson, "", false
        );
        ApprovalElicitationCard missCard = PermCodexBridgeHelper.buildCard(missBlk, null, 2L);
        check(missCard.diffPreview() != null && !missCard.diffPreview().available(),
            "missingDiff=true yields unavailable FileDiffPreview");
        check("/ws/src".equals(missCard.diffPreview().grantRoot()), "missingDiff preserves grantRoot");
        check(missCard.subtitle().contains("#66955"), "missingDiff displays #66955 warning in subtitle");
        check(missCard.humanCheckpoint() && !PermElicitationFormView.shouldShowApproveForSession(missCard, 2L),
            "missingDiff hides/disables Allow for session");

        Map<String, Object> missSubmit = PermCodexBridgeHelper.buildApproveFields(
            "ApplyPatch", missCard, MiniJson.asObj(MiniJson.parse(missingJson)), Map.of(), true, 2L
        );
        check("allow".equals(missSubmit.get("behavior")) && Boolean.FALSE.equals(missSubmit.get("always")),
            "missingDiff forces always=false even if forSession=true requested");

        // 3) 即使仅携带 diffAvailable=false（无 missingDiff），也识别为缺失 diff 降级态
        FileDiffPreview diffFalse = PermCodexBridgeHelper.buildDiffPreview(
            "ApplyPatch",
            MiniJson.asObj(MiniJson.parse("{\"diffAvailable\":false,\"unifiedDiff\":\"+ignored\",\"grantRoot\":\"/ws\"}")),
            null
        );
        check(diffFalse != null && !diffFalse.available() && "/ws".equals(diffFalse.grantRoot()),
            "diffAvailable=false produces missingFallback even if stale unifiedDiff present");

        // 4) PermElicitationFormView.shouldShowApproveForSession 独立校验 missingFallback
        ApprovalElicitationCard manualMiss = new ApprovalElicitationCard(
            "p-m", 2L, ApprovalLifecycle.PENDING, "ApplyPatch", "", "", "/ws", false,
            List.of(), FileDiffPreview.missingFallback("/ws", false, false, false, ""), List.of()
        );
        check(!PermElicitationFormView.shouldShowApproveForSession(manualMiss, 2L),
            "shouldShowApproveForSession returns false for unavailable FileDiffPreview");
    }

    @SuppressWarnings("unchecked")
    private static void testRequestUserInputAndMcpElicitation() {
        PermCodexBridgeHelper.setServerEpochForTest(7L);

        // 1) item/tool/requestUserInput：解析 questions[]（含 header、object/string options、multiSelect、isSecret）
        String askJson = "{"
            + "\"questions\":["
            + "{\"id\":\"env_choice\",\"header\":\"环境\",\"question\":\"选择部署环境\",\"options\":[{\"label\":\"staging\",\"description\":\"预发\"},{\"label\":\"prod\",\"description\":\"生产\"}],\"required\":true},"
            + "{\"id\":\"features\",\"question\":\"启用特性\",\"options\":[\"metrics\",\"tracing\",\"audit\"],\"multiSelect\":true,\"required\":false},"
            + "{\"id\":\"deploy_secret\",\"question\":\"输入部署口令\",\"isSecret\":true,\"required\":true}"
            + "]}";
        Map<String, Object> askMap = MiniJson.asObj(MiniJson.parse(askJson));
        PermCardBlock askBlk = new PermCardBlock(
            "b-ask", "m-3", "assistant", "p-ask", "item/tool/requestUserInput", "", askJson, "", false
        );
        ApprovalElicitationCard askCard = PermCodexBridgeHelper.buildCard(askBlk, null, 7L);
        check(askCard.fields().size() == 3, "requestUserInput parses all 3 questions");
        ElicitationField f0 = askCard.fields().get(0);
        ElicitationField f1 = askCard.fields().get(1);
        ElicitationField f2 = askCard.fields().get(2);
        check("env_choice".equals(f0.key()) && f0.type() == FieldType.SINGLE_SELECT
            && f0.options().equals(List.of("staging", "prod")) && f0.label().contains("环境"),
            "question[0] parses id/header/object options");
        check("features".equals(f1.key()) && f1.type() == FieldType.MULTI_SELECT && !f1.required(),
            "question[1] parses multiSelect and optional required=false");
        check("deploy_secret".equals(f2.key()) && f2.isEffectivelySensitive() && askCard.containsSensitiveField(),
            "question[2] detects isSecret and flags card sensitive");
        check(!PermElicitationFormView.shouldShowApproveForSession(askCard, 7L),
            "requestUserInput hides Allow for session");

        Map<String, Object> askSubmit = PermCodexBridgeHelper.buildApproveFields(
            "item/tool/requestUserInput", askCard, askMap,
            Map.of("env_choice", "prod", "features", "metrics, audit", "deploy_secret", "s3cr3t"),
            true, 7L
        );
        check("allow".equals(askSubmit.get("behavior")) && Boolean.FALSE.equals(askSubmit.get("always")),
            "requestUserInput approve emits behavior=allow and always=false");
        check(Long.valueOf(7L).equals(askSubmit.get("serverEpoch")), "requestUserInput approve carries serverEpoch");
        Map<String, Object> nestedAnswers = (Map<String, Object>) askSubmit.get("answers");
        check(nestedAnswers != null && nestedAnswers.size() == 3, "answers map keyed by questionId");
        Map<String, Object> envAns = (Map<String, Object>) nestedAnswers.get("env_choice");
        Map<String, Object> featAns = (Map<String, Object>) nestedAnswers.get("features");
        Map<String, Object> secAns = (Map<String, Object>) nestedAnswers.get("deploy_secret");
        check(List.of("prod").equals(envAns.get("answers")), "single-select answer wrapped as {answers:[...]}");
        check(List.of("metrics", "audit").equals(featAns.get("answers")), "multi-select answer split into list");
        check(List.of("s3cr3t").equals(secAns.get("answers")), "secret text answer wrapped as {answers:[...]}");

        // 2) mcpServer/elicitation/request：解析 requestedSchema.properties + required + enum/boolean/number/password
        String elicJson = "{"
            + "\"message\":\"请提供 MCP 服务参数\","
            + "\"requestedSchema\":{"
            + "\"type\":\"object\","
            + "\"required\":[\"region\",\"api_password\"],"
            + "\"properties\":{"
            + "\"region\":{\"type\":\"string\",\"title\":\"区域\",\"enum\":[\"us-east\",\"eu-west\"],\"default\":\"us-east\"},"
            + "\"retries\":{\"type\":\"integer\",\"title\":\"重试次数\",\"default\":3},"
            + "\"dryRun\":{\"type\":\"boolean\",\"title\":\"仅演练\",\"default\":true},"
            + "\"api_password\":{\"type\":\"string\",\"title\":\"访问密钥\",\"format\":\"password\"},"
            + "\"note\":{\"type\":\"string\",\"title\":\"备注\"}"
            + "}}}";
        Map<String, Object> elicMap = MiniJson.asObj(MiniJson.parse(elicJson));
        PermCardBlock elicBlk = new PermCardBlock(
            "b-elic", "m-4", "assistant", "p-elic", "mcpServer/elicitation/request", "", elicJson, "", false
        );
        ApprovalElicitationCard elicCard = PermCodexBridgeHelper.buildCard(elicBlk, null, 7L);
        check(elicCard.subtitle().contains("请提供 MCP 服务参数"), "elicitation surfaces message in subtitle");
        check(elicCard.fields().size() == 5, "elicitation parses all 5 requestedSchema properties");
        check(elicCard.containsSensitiveField(), "elicitation detects password/sensitive field");

        Map<String, Object> elicApprove = PermCodexBridgeHelper.buildApproveFields(
            "mcpServer/elicitation/request", elicCard, elicMap,
            Map.of("region", "eu-west", "retries", "5", "dryRun", "true", "api_password", "tok-99", "note", ""),
            false, 7L
        );
        check("allow".equals(elicApprove.get("behavior"))
            && "accept".equals(elicApprove.get("action"))
            && Boolean.FALSE.equals(elicApprove.get("always")),
            "elicitation approve emits behavior=allow, action=accept, always=false");
        check(!elicApprove.containsKey("answers"), "elicitation approve submits content instead of answers");
        Map<String, Object> content = (Map<String, Object>) elicApprove.get("content");
        check(content != null && "eu-west".equals(content.get("region"))
            && Long.valueOf(5L).equals(content.get("retries"))
            && Boolean.TRUE.equals(content.get("dryRun"))
            && "tok-99".equals(content.get("api_password"))
            && !content.containsKey("note"),
            "elicitation content converts boolean/integer types and omits blank optional strings");

        Map<String, Object> elicDecline = PermCodexBridgeHelper.buildDeclineFields(
            "mcpServer/elicitation/request", elicMap, 7L
        );
        check("deny".equals(elicDecline.get("behavior"))
            && "decline".equals(elicDecline.get("action"))
            && Long.valueOf(7L).equals(elicDecline.get("serverEpoch")),
            "elicitation decline emits behavior=deny, action=decline, serverEpoch");
    }

    private static void testLiveStatusCodecInteractiveTools() {
        String reqInputPerm = "{\"id\":\"pm-u1\",\"tool\":\"item/tool/requestUserInput\","
            + "\"input\":{\"questions\":[{\"id\":\"q1\",\"header\":\"H\",\"question\":\"Continue?\",\"options\":[{\"label\":\"Yes\",\"description\":\"ok\"}]}]}}";
        LiveStatusModels.PendingPermInfo pUser = LiveStatusCodec.decodeSinglePerm(
            "r-1", MiniJson.asObj(MiniJson.parse(reqInputPerm))
        );
        check(pUser != null && pUser.isAsk(), "LiveStatusCodec recognizes item/tool/requestUserInput as isAsk");
        check(!pUser.isQuickAllowable() && !pUser.isSimpleBatchAllowable(),
            "requestUserInput is never quick-allowable or batch-allowable");
        check(pUser.questions().size() == 1 && "Continue?".equals(pUser.questions().get(0).question()),
            "LiveStatusCodec decodes requestUserInput questions");

        String elicPerm = "{\"id\":\"pm-e1\",\"tool\":\"mcpServer/elicitation/request\","
            + "\"input\":{\"message\":\"enter token\",\"requestedSchema\":{\"properties\":{\"token\":{\"type\":\"string\"}}}}}";
        LiveStatusModels.PendingPermInfo pElic = LiveStatusCodec.decodeSinglePerm(
            "r-1", MiniJson.asObj(MiniJson.parse(elicPerm))
        );
        check(pElic != null && pElic.isAsk(), "LiveStatusCodec recognizes mcpServer/elicitation/request as isAsk");
        check(!pElic.isQuickAllowable() && !pElic.isSimpleBatchAllowable(),
            "mcpServer/elicitation/request is never quick-allowable or batch-allowable");
        check(pElic.detail().contains("requestedSchema"), "LiveStatusCodec preserves requestedSchema in detail");

        // 验证大补丁详情不会被 1600 截断导致 JSON 解析失败
        StringBuilder bigPatch = new StringBuilder();
        for (int i = 0; i < 120; i++) bigPatch.append("+added_line_number_").append(i).append("\\n");
        String patchPerm = "{\"id\":\"pm-p1\",\"tool\":\"ApplyPatch\",\"input\":{\"changes\":[{\"path\":\"a.java\",\"diff\":\""
            + bigPatch + "\"}],\"missingDiff\":false}}";
        LiveStatusModels.PendingPermInfo pPatch = LiveStatusCodec.decodeSinglePerm(
            "r-1", MiniJson.asObj(MiniJson.parse(patchPerm))
        );
        check(pPatch != null && pPatch.detail().length() > 1600 && !pPatch.detail().endsWith("…"),
            "LiveStatusCodec preserves >1600 char ApplyPatch JSON payload intact");
    }

    private static void testStreamHelloAndEpochRestartGuard() {
        // 1) StreamEventCodec 解码 hello 的 bootId 与 engineEpoch，并兼容旧构造器
        NativeStreamEvent ev = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"hello\",\"boot\":\"b-raw\",\"bootId\":\"boot-1\",\"engineEpoch\":3,\"cid\":\"c1\",\"busSeq\":10,\"schemaEpoch\":1,\"resume\":false}"
        );
        check(ev instanceof NativeStreamEvent.Hello h
            && "boot-1".equals(h.bootId()) && h.engineEpoch() == 3L && !h.resume(),
            "StreamEventCodec parses Hello bootId and engineEpoch");

        NativeStreamEvent evFallback = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"hello\",\"boot\":\"boot-legacy\",\"cid\":\"c2\",\"busSeq\":1,\"schemaEpoch\":1,\"resume\":false}"
        );
        check(evFallback instanceof NativeStreamEvent.Hello h2
            && "boot-legacy".equals(h2.bootId()) && h2.engineEpoch() == 0L,
            "Hello bootId falls back to boot when bootId absent");

        NativeStreamEvent.Hello legacyCtor = new NativeStreamEvent.Hello("b-old", "c3", 5L, 1, true);
        check("b-old".equals(legacyCtor.bootId()) && legacyCtor.engineEpoch() == 0L,
            "Hello 5-arg legacy constructor preserves backward compatibility");

        // 2) RED-NEW-11：普通非 resume SSE 重连（切后台/切会话/catchup）绝不误杀挂起审批卡
        CodexShellGuard.resetStreamStateForTest();
        boolean firstBump = CodexShellGuard.onStreamHelloForEngine(true, "boot-A", 2L, false);
        check(!firstBump && CodexShellGuard.currentServerEpoch() == 2L,
            "first hello syncs initial engineEpoch without false bump");

        PermCardBlock cardBlk = new PermCardBlock("b-1", "m-1", "assistant", "p-live", "Bash", "echo 1", "echo 1", "", false);
        ApprovalElicitationCard cBefore = PermCodexBridgeHelper.buildCard(cardBlk, null, CodexShellGuard.currentServerEpoch());
        check(cBefore.serverEpoch() == 2L && !cBefore.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "pending card pinned at synced epoch 2");

        boolean reconnect1 = CodexShellGuard.onStreamHelloForEngine(true, "boot-A", 2L, false);
        boolean reconnect2 = CodexShellGuard.onStreamHelloForEngine(true, "boot-A", 2L, true);
        check(!reconnect1 && !reconnect2 && CodexShellGuard.currentServerEpoch() == 2L,
            "non-resume and resume reconnects with unchanged bootId/engineEpoch NEVER bump SERVER_EPOCH");
        check(!cBefore.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "pending card remains valid after ordinary non-resume reconnect");

        // 3) 同网关内 Codex 引擎真实重启（engineEpoch 2 -> 3）：推进纪元并使旧卡失效
        boolean engineRestart = CodexShellGuard.onStreamHelloForEngine(true, "boot-A", 3L, false);
        check(engineRestart && CodexShellGuard.currentServerEpoch() == 3L,
            "increasing engineEpoch triggers genuine epoch bump");
        check(cBefore.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "card from epoch 2 expires after engineEpoch rises to 3");
        check(!CodexShellGuard.verifyPermEpochForEngine(true, Map.of("serverEpoch", 2L)).allowed(),
            "verifyPermEpoch rejects stale epoch 2 card after bump to 3");

        // 4) 整个网关进程重启（bootId boot-A -> boot-B，网关 engineEpoch 归 1）：旧卡失效，新卡本地校验通过且线上传 1
        PermCardBlock card3Blk = new PermCardBlock("b-3", "m-1", "assistant", "p-ep3", "Bash", "echo 3", "echo 3", "", false);
        ApprovalElicitationCard cEp3 = PermCodexBridgeHelper.buildCard(card3Blk, null, CodexShellGuard.currentServerEpoch());
        check(cEp3.serverEpoch() == 3L, "card created in epoch 3 pinned at 3");

        boolean gwRestart = CodexShellGuard.onStreamHelloForEngine(true, "boot-B", 1L, false);
        check(gwRestart && CodexShellGuard.currentServerEpoch() == 4L,
            "bootId change bumps local SERVER_EPOCH to 4");
        check(cEp3.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "old card from boot-A expires after bootId change");

        PermCardBlock freshBlk = new PermCardBlock("b-4", "m-2", "assistant", "p-bootB", "Bash", "echo B", "echo B", "", false);
        ApprovalElicitationCard freshCard = PermCodexBridgeHelper.buildCard(freshBlk, null, CodexShellGuard.currentServerEpoch());
        check(!freshCard.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "new card created after boot-B restart is valid");
        Map<String, Object> freshFields = PermCodexBridgeHelper.buildApproveFields(Map.of(), false, freshCard.serverEpoch());
        check(CodexShellGuard.verifyPermEpochForEngine(true, freshFields).allowed(),
            "new boot-B card passes local verifyPermEpoch");
        Map<String, Object> wireFields = CodexShellGuard.prepareWirePermFields(freshFields);
        check(Long.valueOf(1L).equals(wireFields.get("serverEpoch")),
            "prepareWirePermFields aligns wire serverEpoch to gateway boot-B engineEpoch=1");
    }

    private static void testSensitiveWindowFlagSecureRefcount() {
        final int[] counters = new int[3]; // [0]=acquire, [1]=release, [2]=clear
        CodexShellGuard.SensitiveWindowOps ops = new CodexShellGuard.SensitiveWindowOps() {
            @Override public void acquire() { counters[0]++; }
            @Override public void release() { counters[1]++; }
            @Override public void clear() { counters[2]++; }
        };
        Set<String> blocks = new HashSet<>();

        // 0 -> 1: acquire once
        check(CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-1", true, ops) == 1, "active size=1");
        check(counters[0] == 1 && counters[1] == 0, "0->1 acquires FLAG_SECURE once");

        // idempotent re-add same block
        check(CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-1", true, ops) == 1, "duplicate add stays 1");
        check(counters[0] == 1 && counters[1] == 0, "duplicate add does not double-acquire");

        // 1 -> 2: stays acquired without extra acquire
        check(CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-2", true, ops) == 2, "active size=2");
        check(counters[0] == 1 && counters[1] == 0, "1->2 does not double-acquire");

        // 2 -> 1: stays acquired without releasing
        check(CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-1", false, ops) == 1, "active size=1 after remove");
        check(counters[0] == 1 && counters[1] == 0, "2->1 does not release prematurely");

        // 1 -> 0: releases once
        check(CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-2", false, ops) == 0, "active size=0");
        check(counters[0] == 1 && counters[1] == 1, "1->0 releases FLAG_SECURE once");

        // idempotent extra remove does not underflow
        check(CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-2", false, ops) == 0, "extra remove stays 0");
        check(counters[0] == 1 && counters[1] == 1, "extra remove does not over-release");

        // clearSensitiveBlocks releases cleanly on leave/destroy and never leaks on repeated clear
        CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-3", true, ops);
        CodexShellGuard.handleSensitiveBlockToggle(blocks, "blk-4", true, ops);
        check(counters[0] == 2 && counters[1] == 1 && blocks.size() == 2, "re-acquire for blk-3/blk-4");
        CodexShellGuard.clearSensitiveBlocks(blocks, ops);
        check(blocks.isEmpty() && counters[0] == 2 && counters[1] == 2, "clearSensitiveBlocks releases once and empties set");
        CodexShellGuard.clearSensitiveBlocks(blocks, ops);
        check(counters[0] == 2 && counters[1] == 2, "repeated clearSensitiveBlocks is idempotent with zero leaks");
    }

    private static void testCrossEngineSessionGuardAndComposerLock() throws Exception {
        // 1) SessionSummary.parsePage 解析 engine 字段并兼容旧 7 参构造器
        String json = "{\"sessions\":["
            + "{\"id\":\"uuid-agy-1\",\"title\":\"AGY chat\",\"mtime\":1000,\"engine\":\"agy\"},"
            + "{\"id\":\"uuid-cdx-1\",\"title\":\"Codex chat\",\"mtime\":2000,\"engine\":\"codex\"},"
            + "{\"id\":\"uuid-plain\",\"title\":\"Plain\",\"mtime\":3000}"
            + "],\"total\":3,\"workspace\":\"/ws\"}";
        SessionSummary.Page page = SessionSummary.parsePage(json);
        check(page.sessions().size() == 3, "SessionSummary parses 3 items");
        check("agy".equals(page.sessions().get(0).engine()), "SessionSummary parses engine=agy");
        check("codex".equals(page.sessions().get(1).engine()), "SessionSummary parses engine=codex");
        check("".equals(page.sessions().get(2).engine()), "SessionSummary defaults missing engine to empty");
        check(page.sessions().get(2).equals(new SessionSummary("uuid-plain", "Plain", 3000L, 0L, false, 0, "")),
            "SessionSummary 7-arg overload equals parsed item with empty engine");

        // 2) CodexShellGuard.checkSessionAccess 按真实 engine 字段与旧前缀双向拦截
        var agyInCodex = CodexShellGuard.checkSessionAccess("uuid-agy-1", "agy", CodexSessionGuard.EngineKind.CODEX);
        check(!agyInCodex.allowed() && agyInCodex.reason() == CodexSessionGuard.BlockReason.ENGINE_MISMATCH,
            "AGY session blocked in Codex mode by real engine field");
        check(!CodexShellGuard.readOnlyReasonFor(agyInCodex).isEmpty(), "blocked verdict produces read-only reason");

        var codexInAgy = CodexShellGuard.checkSessionAccess("uuid-cdx-1", "codex", CodexSessionGuard.EngineKind.AGY);
        check(!codexInAgy.allowed() && codexInAgy.reason() == CodexSessionGuard.BlockReason.ENGINE_MISMATCH,
            "Codex session blocked in AGY mode by real engine field");

        var legacyAgyPrefix = CodexShellGuard.checkSessionAccess("agy:legacy-1", "", CodexSessionGuard.EngineKind.CODEX);
        check(!legacyAgyPrefix.allowed() && legacyAgyPrefix.reason() == CodexSessionGuard.BlockReason.ENGINE_MISMATCH,
            "agy: prefix still blocked in Codex mode");

        var legacyV1Prefix = CodexShellGuard.checkSessionAccess("legacy_v1:old", "", CodexSessionGuard.EngineKind.CODEX);
        check(!legacyV1Prefix.allowed() && legacyV1Prefix.reason() == CodexSessionGuard.BlockReason.ENGINE_MISMATCH,
            "legacy_v1: prefix still blocked in Codex mode");

        var codexPrefixInAgy = CodexShellGuard.checkSessionAccess("codex:thr-9", "", CodexSessionGuard.EngineKind.AGY);
        check(!codexPrefixInAgy.allowed() && codexPrefixInAgy.reason() == CodexSessionGuard.BlockReason.ENGINE_MISMATCH,
            "codex: prefix blocked in AGY mode");

        var sameCodex = CodexShellGuard.checkSessionAccess("uuid-cdx-1", "codex", CodexSessionGuard.EngineKind.CODEX);
        check(sameCodex.allowed() && CodexShellGuard.readOnlyReasonFor(sameCodex).isEmpty(),
            "Codex session allowed in Codex mode");

        var untagged = CodexShellGuard.checkSessionAccess("uuid-plain", "", CodexSessionGuard.EngineKind.CODEX);
        check(untagged.allowed(), "untagged UUID session allowed in Codex mode");

        // 3) ComposerReadOnlyHelper 原因文案与 ComposerView 公开只读锁契约
        check(!ComposerReadOnlyHelper.resolveReason("").isEmpty(), "ComposerReadOnlyHelper resolves default read-only text");
        check("custom reason".equals(ComposerReadOnlyHelper.resolveReason(" custom reason ")),
            "ComposerReadOnlyHelper trims custom reason");

        Method setLock = ComposerView.class.getMethod("setCrossEngineReadOnly", boolean.class, String.class);
        Method isLock = ComposerView.class.getMethod("isCrossEngineReadOnly");
        check(setLock.getReturnType() == void.class && isLock.getReturnType() == boolean.class,
            "ComposerView exposes setCrossEngineReadOnly(boolean, String) and isCrossEngineReadOnly()");
    }

    private static void testR2ApprovalEndToEndPropagationAndGuards() {
        CodexShellGuard.resetStreamStateForTest();
        PermCodexBridgeHelper.setServerEpochForTest(7L);

        // 1) R2-C-P0-01: 超长 2000 字 Bash 命令被 previewJson 截断时，LiveStatusCodec + BlockCodec -> buildCard 完整保真
        String longCmd = "echo " + "a".repeat(2000);
        String truncatedDetail = "{\\\"command\\\":\\\"" + longCmd.substring(0, 1180) + "…";
        String ws = "/data/user/0/ha.chi.codnexture/files/home/workspace";
        String permCardJson = "{"
            + "\"type\":\"perm_card\",\"blockId\":\"b-long\",\"msgId\":\"m-9\",\"role\":\"assistant\","
            + "\"permId\":\"p-long\",\"toolName\":\"Bash\",\"summary\":\"echo aaaa\","
            + "\"detail\":\"" + truncatedDetail + "\","
            + "\"decision\":\"\",\"resolved\":false,"
            + "\"serverEpoch\":7,\"hasAlways\":false,\"isHumanCheckpoint\":true,"
            + "\"cwd\":\"" + ws + "\",\"reason\":\"needs shell\"}";
        UiBlock decodedUi = BlockCodec.decodeBlock(MiniJson.asObj(MiniJson.parse(permCardJson)));
        check(decodedUi instanceof PermCardBlock, "BlockCodec decodes perm_card into PermCardBlock");
        PermCardBlock blk = (PermCardBlock) decodedUi;
        check(blk.serverEpoch() == 7L && Boolean.FALSE.equals(blk.hasAlways()) && blk.isHumanCheckpoint()
            && ws.equals(blk.cwd()) && "needs shell".equals(blk.reason()),
            "PermCardBlock retains serverEpoch/hasAlways/isHumanCheckpoint/cwd/reason from BlockCodec");

        PermCardBlock resolvedBlk = blk.withDecision("allow", true);
        check(resolvedBlk.serverEpoch() == 7L && Boolean.FALSE.equals(resolvedBlk.hasAlways())
            && resolvedBlk.isHumanCheckpoint() && ws.equals(resolvedBlk.cwd())
            && "needs shell".equals(resolvedBlk.reason()) && resolvedBlk.resolved(),
            "PermCardBlock.withDecision preserves all Codex metadata fields");

        BlockReducer.Document doc = new BlockReducer.Document(1, List.of(blk), Map.of());
        BlockReducer.Document patchedDoc = BlockReducer.applyEvent(
            doc, new NativeStreamEvent.UpdateBlock("s-1", "r-1", "m-9", 1, "b-long", Map.of("decision", "allow", "resolved", true))
        );
        PermCardBlock patchedBlk = (PermCardBlock) patchedDoc.blocks().get(0);
        check(patchedBlk.resolved() && patchedBlk.serverEpoch() == 7L
            && Boolean.FALSE.equals(patchedBlk.hasAlways()) && patchedBlk.isHumanCheckpoint()
            && ws.equals(patchedBlk.cwd()) && "needs shell".equals(patchedBlk.reason()),
            "BlockReducer patchBlock preserves PermCardBlock Codex metadata fields");

        String livePermJson = "{"
            + "\"id\":\"p-long\",\"tool\":\"Bash\","
            + "\"serverEpoch\":7,\"hasAlways\":false,\"isHumanCheckpoint\":true,"
            + "\"cwd\":\"" + ws + "\",\"reason\":\"needs shell\","
            + "\"suggestions\":[],"
            + "\"input\":{\"command\":\"" + longCmd + "\",\"cwd\":\"" + ws + "\",\"reason\":\"needs shell\"}}";
        LiveStatusModels.PendingPermInfo live = LiveStatusCodec.decodeSinglePerm(
            "r-long", MiniJson.asObj(MiniJson.parse(livePermJson))
        );
        check(live != null && live.serverEpoch() == 7L && !live.hasAlways() && live.isHumanCheckpoint()
            && ws.equals(live.cwd()) && "needs shell".equals(live.reason()),
            "LiveStatusCodec decodes top-level serverEpoch/hasAlways/isHumanCheckpoint/cwd/reason");
        check(!live.isSimpleBatchAllowable() && !live.isQuickAllowable(),
            "humanCheckpoint PendingPermInfo is excluded from batch and quick allow");

        ApprovalElicitationCard fullCard = PermCodexBridgeHelper.buildCard(blk, live, 1L);
        check(fullCard.serverEpoch() == 7L, "buildCard gets exact serverEpoch=7 from live/block");
        check(ws.equals(fullCard.cwd()), "buildCard preserves full cwd despite truncated detail JSON");
        check(fullCard.subtitle().contains("needs shell"), "buildCard preserves full reason in subtitle");
        check(fullCard.humanCheckpoint(), "buildCard preserves humanCheckpoint=true");
        check(!fullCard.canApproveForSession(7L) && !PermElicitationFormView.shouldShowApproveForSession(fullCard, 7L),
            "buildCard enforces noSessionGrant when hasAlways=false");
        check(fullCard.command().length() >= 2000, "buildCard keeps full untruncated Bash command from live");
        Map<String, Object> blockedSess = PermCodexBridgeHelper.buildApproveFields(
            "Bash", fullCard, Map.of(), Map.of(), true, 7L
        );
        check(Boolean.FALSE.equals(blockedSess.get("always")) && Long.valueOf(7L).equals(blockedSess.get("serverEpoch")),
            "buildApproveFields forces always=false when noSessionGrant/humanCheckpoint active");

        // 仅凭 block（live 尚未到达）也能还原 serverEpoch/cwd/reason/noSessionGrant
        ApprovalElicitationCard blkOnlyCard = PermCodexBridgeHelper.buildCard(blk, null, 1L);
        check(blkOnlyCard.serverEpoch() == 7L && ws.equals(blkOnlyCard.cwd())
            && blkOnlyCard.subtitle().contains("needs shell") && blkOnlyCard.humanCheckpoint()
            && !blkOnlyCard.canApproveForSession(7L),
            "buildCard preserves metadata from PermCardBlock even when live is null");

        // LiveStatusCodec 对 Bash 即使顶层未重复 cwd/reason 也能从 input 回退提取完整 cwd/reason
        String bashInputFallback = "{"
            + "\"id\":\"p-bash-fb\",\"tool\":\"Bash\",\"serverEpoch\":7,"
            + "\"suggestions\":[{\"type\":\"addRules\",\"rules\":[{\"toolName\":\"Bash\"}]}],"
            + "\"input\":{\"command\":\"" + longCmd + "\",\"cwd\":\"" + ws + "\",\"reason\":\"from input\"}}";
        LiveStatusModels.PendingPermInfo fbLive = LiveStatusCodec.decodeSinglePerm(
            "r-fb", MiniJson.asObj(MiniJson.parse(bashInputFallback))
        );
        check(fbLive != null && ws.equals(fbLive.cwd()) && "from input".equals(fbLive.reason())
            && fbLive.hasAlways() && !fbLive.isHumanCheckpoint()
            && fbLive.isQuickAllowable() && fbLive.isSimpleBatchAllowable(),
            "LiveStatusCodec extracts cwd/reason from Bash input and keeps ordinary perm allowable");

        // 2) item/permissions/requestApproval: 禁止快捷/批量放行且禁止 acceptForSession
        String permReqJson = "{"
            + "\"id\":\"p-req-app\",\"tool\":\"item/permissions/requestApproval\",\"serverEpoch\":7,"
            + "\"input\":{\"reason\":\"request network access\",\"cwd\":\"" + ws + "\"}}";
        LiveStatusModels.PendingPermInfo permReqLive = LiveStatusCodec.decodeSinglePerm(
            "r-req", MiniJson.asObj(MiniJson.parse(permReqJson))
        );
        check(permReqLive != null && permReqLive.isHumanCheckpoint()
            && !permReqLive.isSimpleBatchAllowable() && !permReqLive.isQuickAllowable(),
            "item/permissions/requestApproval sets humanCheckpoint and disables quick/batch allow");
        PermCardBlock permReqBlk = (PermCardBlock) BlockCodec.decodeBlock(MiniJson.asObj(MiniJson.parse(
            "{\"type\":\"perm_card\",\"blockId\":\"b-req\",\"msgId\":\"m-req\",\"role\":\"assistant\","
                + "\"permId\":\"p-req-app\",\"toolName\":\"item/permissions/requestApproval\",\"summary\":\"net\","
                + "\"detail\":\"{}\",\"decision\":\"\",\"resolved\":false,\"serverEpoch\":7}"
        )));
        ApprovalElicitationCard permReqCard = PermCodexBridgeHelper.buildCard(permReqBlk, permReqLive, 7L);
        check(permReqCard.humanCheckpoint() && !permReqCard.canApproveForSession(7L)
            && !PermElicitationFormView.shouldShowApproveForSession(permReqCard, 7L),
            "item/permissions/requestApproval card forbids acceptForSession");
        Map<String, Object> permReqApprove = PermCodexBridgeHelper.buildApproveFields(
            "item/permissions/requestApproval", permReqCard, Map.of(), Map.of(), true, 7L
        );
        check("allow".equals(permReqApprove.get("behavior")) && Boolean.FALSE.equals(permReqApprove.get("always")),
            "item/permissions/requestApproval forces always=false even when forSession=true");

        // 3) live.suggestions() 为空时，Codex 卡片禁掉「本会话允许」，但不应把普通命令误升为「人工强确认」
        LiveStatusModels.PendingPermInfo emptySugLive = LiveStatusCodec.decodeSinglePerm(
            "r-es", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-es\",\"tool\":\"Bash\",\"serverEpoch\":7,\"suggestions\":[],\"input\":{\"command\":\"ls\"}}"
            ))
        );
        PermCardBlock emptySugBlk = new PermCardBlock(
            "b-es", "m-es", "assistant", "p-es", "Bash", "ls", "{\"command\":\"ls\"}", "", false
        );
        ApprovalElicitationCard emptySugCard = PermCodexBridgeHelper.buildCard(emptySugBlk, emptySugLive, 7L);
        check(!emptySugCard.humanCheckpoint()
            && !emptySugCard.sessionGrantAllowed()
            && !emptySugCard.canApproveForSession(7L)
            && !PermElicitationFormView.shouldShowApproveForSession(emptySugCard, 7L),
            "empty suggestions disables session grant without marking ordinary command as humanCheckpoint");
        Map<String, Object> emptySugApprove = PermCodexBridgeHelper.buildApproveFields(
            "Bash", emptySugCard, Map.of(), Map.of(), true, 7L
        );
        check(Boolean.FALSE.equals(emptySugApprove.get("always")),
            "noSessionGrant card forces always=false even when humanCheckpoint=false");

        // 4) device:* 同轮去重守卫卡保留“本轮同类操作不再询问”说明，且禁止折叠条快捷放行并渲染本地化标题
        LiveStatusModels.PendingPermInfo devDedupLive = new LiveStatusModels.PendingPermInfo(
            "p-dev-1", "r-1", "mcp:device/screen_read", "mcp:device/screen_read", "", "{}",
            "", "", List.of(), false,
            "device:screen", "screen_read",
            false, false, List.of(), false, 7L, false, false, "", "boot-1"
        );
        PermElicitationFormView.PresentationOverrides devOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "mcp:device/screen_read", devDedupLive, Map.of(), true
        );
        check(devOv.guardDescription().contains("本轮同类操作不再询问"),
            "device:* turn-dedup guard keeps accurate same-turn skip copy, got: " + devOv.guardDescription());
        check(!devDedupLive.isQuickAllowable() && !devDedupLive.isSimpleBatchAllowable(),
            "device:* turn-dedup guard is NEVER quick-allowable or batch-allowable");
        String devStrip = ComposerPermStripView.formatPermStripText(devDedupLive);
        check(devStrip.contains("设备工具：读取当前屏幕") && !devStrip.contains("敏感操作 screen_read"),
            "device:* strip renders localized tool title instead of raw quick-allow text: " + devStrip);
        try {
            Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
            Method planQuick = routerCls.getDeclaredMethod("planQuickAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
            planQuick.setAccessible(true);
            Object plan = planQuick.invoke(null, devDedupLive, true);
            Method mAllowed = plan.getClass().getDeclaredMethod("allowed");
            mAllowed.setAccessible(true);
            check(!Boolean.TRUE.equals(mAllowed.invoke(plan)),
                "NativeWorkspaceComposerRouter.planQuickAllow must block device:* turn-dedup guard");
        } catch (Exception e) {
            throw new RuntimeException("planQuickAllow reflection failed", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void testR2QuickBatchGuards409AndRelayDefault() throws Exception {
        CodexShellGuard.resetStreamStateForTest();
        PermCodexBridgeHelper.setServerEpochForTest(5L);

        // 1) R2-C-P1-01: NativeWorkspaceComposerRouter 快捷/批量放行安全守卫
        Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
        Method planQuick = routerCls.getDeclaredMethod("planQuickAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        Method planBatch = routerCls.getDeclaredMethod("planBatchAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        planQuick.setAccessible(true);
        planBatch.setAccessible(true);

        Class<?> planCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter$PermDispatchPlan");
        Method mAllowed = planCls.getDeclaredMethod("allowed");
        Method mStale = planCls.getDeclaredMethod("staleEpoch");
        Method mWire = planCls.getDeclaredMethod("wireFields");
        mAllowed.setAccessible(true);
        mStale.setAccessible(true);
        mWire.setAccessible(true);

        // 人工检查点 & item/permissions/requestApproval 坚决拒绝快捷与批量放行
        LiveStatusModels.PendingPermInfo cpPerm = LiveStatusCodec.decodeSinglePerm(
            "r-1", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-cp\",\"tool\":\"Bash\",\"serverEpoch\":5,\"isHumanCheckpoint\":true,\"input\":{\"command\":\"rm -rf /tmp/x\"}}"
            ))
        );
        LiveStatusModels.PendingPermInfo reqAppPerm = LiveStatusCodec.decodeSinglePerm(
            "r-1", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-ra\",\"tool\":\"item/permissions/requestApproval\",\"serverEpoch\":5,\"input\":{\"reason\":\"net\"}}"
            ))
        );
        check(!(Boolean) mAllowed.invoke(planQuick.invoke(null, cpPerm, true)), "quickAllow blocks humanCheckpoint");
        check(!(Boolean) mAllowed.invoke(planBatch.invoke(null, cpPerm, true)), "batchAllow blocks humanCheckpoint");
        check(!(Boolean) mAllowed.invoke(planQuick.invoke(null, reqAppPerm, true)), "quickAllow blocks item/permissions/requestApproval");
        check(!(Boolean) mAllowed.invoke(planBatch.invoke(null, reqAppPerm, true)), "batchAllow blocks item/permissions/requestApproval");

        // 过期 serverEpoch 在 Codex 模式下拒发并标记 staleEpoch=true
        LiveStatusModels.PendingPermInfo stalePerm = LiveStatusCodec.decodeSinglePerm(
            "r-1", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-st\",\"tool\":\"Bash\",\"serverEpoch\":2,\"input\":{\"command\":\"ls\"}}"
            ))
        );
        Object staleQuick = planQuick.invoke(null, stalePerm, true);
        Object staleBatch = planBatch.invoke(null, stalePerm, true);
        check(!(Boolean) mAllowed.invoke(staleQuick) && (Boolean) mStale.invoke(staleQuick),
            "quickAllow rejects stale serverEpoch=2 when current=5");
        check(!(Boolean) mAllowed.invoke(staleBatch) && (Boolean) mStale.invoke(staleBatch),
            "batchAllow rejects stale serverEpoch=2 when current=5");

        // 有效 Codex 权限附带 serverEpoch（并支持 prepareWirePermFields 对齐）
        LiveStatusModels.PendingPermInfo freshCodex = LiveStatusCodec.decodeSinglePerm(
            "r-1", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-ok\",\"tool\":\"Bash\",\"serverEpoch\":5,\"input\":{\"command\":\"ls\"}}"
            ))
        );
        Object okQuick = planQuick.invoke(null, freshCodex, true);
        Map<String, Object> codexWire = (Map<String, Object>) mWire.invoke(okQuick);
        check((Boolean) mAllowed.invoke(okQuick) && "allow".equals(codexWire.get("behavior"))
            && Long.valueOf(5L).equals(codexWire.get("serverEpoch")),
            "Codex quickAllow attaches behavior=allow and serverEpoch=5");

        // AGY 引擎（无 serverEpoch）保持原样 {"behavior":"allow"} 零回归
        LiveStatusModels.PendingPermInfo agyPerm = LiveStatusCodec.decodeSinglePerm(
            "r-agy", MiniJson.asObj(MiniJson.parse("{\"id\":\"p-agy\",\"tool\":\"Bash\",\"input\":{\"command\":\"ls\"}}"))
        );
        Object okAgy = planQuick.invoke(null, agyPerm, false);
        Map<String, Object> agyWire = (Map<String, Object>) mWire.invoke(okAgy);
        check((Boolean) mAllowed.invoke(okAgy) && agyWire.equals(Map.of("behavior", "allow")),
            "AGY quickAllow keeps exact {behavior: allow} payload without serverEpoch");

        // 2) R2-C-P0-01: NativeWorkspaceActions 不再静默吞掉 409
        Class<?> actCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceActions");
        Method fmtErr = actCls.getDeclaredMethod("formatPermAnswerError", NativeActionClient.SimpleResult.class);
        fmtErr.setAccessible(true);
        String stale409 = (String) fmtErr.invoke(null, new NativeActionClient.SimpleResult(
            false, 409, "这一轮已经结束了", "{\"ok\":false,\"error\":\"stale_epoch\",\"message\":\"这一轮已经结束了\"}"
        ));
        String gone409 = (String) fmtErr.invoke(null, new NativeActionClient.SimpleResult(
            false, 409, "这项已经回答过了", "{\"error\":\"gone\",\"message\":\"这项已经回答过了\"}"
        ));
        String ok200 = (String) fmtErr.invoke(null, new NativeActionClient.SimpleResult(true, 200, "", "{\"ok\":true}"));
        check(!stale409.isEmpty() && stale409.contains("失效"), "409 stale_epoch surfaces explicit restart-expired message");
        check("这项已经回答过了".equals(gone409), "409 gone surfaces server message without swallowing");
        check(ok200.isEmpty(), "200 ok produces empty error message");

        // 3) R2-C-P2-01: CodexRelayCard 清空 codex-openai Base URL 自动回退官方默认地址
        Class<?> relayCls = Class.forName("ha.chi.neo.ui.settings.CodexRelayCard");
        Method resolveUrl = relayCls.getDeclaredMethod("resolveFetchBaseUrl", String.class, String.class);
        Method resolveProv = relayCls.getDeclaredMethod("resolveFetchProvider", SettingsProviderModels.ProviderEntry.class);
        resolveUrl.setAccessible(true);
        resolveProv.setAccessible(true);
        check("https://api.openai.com/v1".equals(resolveUrl.invoke(null, "codex-openai", "")),
            "codex-openai empty baseUrl defaults to https://api.openai.com/v1");
        check("https://relay.example.com/v1".equals(resolveUrl.invoke(null, "codex-openai", " https://relay.example.com/v1 ")),
            "codex-openai custom baseUrl stays intact");
        check("".equals(resolveUrl.invoke(null, "codex-custom", "")),
            "codex-custom empty baseUrl does not force OpenAI URL");
        SettingsProviderModels.ProviderEntry blankOpenAi = new SettingsProviderModels.ProviderEntry(
            "codex-openai", "OpenAI", "OpenAI", "codex", false, false, false, "", "", "", "openai", "responses",
            "gpt-4o", "", false, 0, 0, List.of(), "", "", "", true, "1234", false, false, true
        );
        SettingsProviderModels.ProviderEntry resolvedOpenAi = (SettingsProviderModels.ProviderEntry) resolveProv.invoke(null, blankOpenAi);
        check("https://api.openai.com/v1".equals(resolvedOpenAi.baseUrl()),
            "resolveFetchProvider aligns blank saved codex-openai baseUrl to official default");
    }

    @SuppressWarnings("unchecked")
    private static void testR22DecoupledEpochScenariosABCD() throws Exception {
        Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
        Method planQuick = routerCls.getDeclaredMethod("planQuickAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        Method planBatch = routerCls.getDeclaredMethod("planBatchAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        planQuick.setAccessible(true);
        planBatch.setAccessible(true);
        Class<?> planCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter$PermDispatchPlan");
        Method mAllowed = planCls.getDeclaredMethod("allowed");
        Method mStale = planCls.getDeclaredMethod("staleEpoch");
        Method mWire = planCls.getDeclaredMethod("wireFields");
        mAllowed.setAccessible(true);
        mStale.setAccessible(true);
        mWire.setAccessible(true);

        // 0) StreamEventCodec state 快照顶层 bootId/engineEpoch + per-perm bootId + PermCardBlock bootId 保真
        NativeStreamEvent stateEv = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"state\",\"bootId\":\"bootA\",\"engineEpoch\":2,\"runs\":[{"
                + "\"id\":\"r-1\",\"sessionId\":\"s-1\",\"perms\":[{"
                + "\"id\":\"p-s1\",\"tool\":\"Bash\",\"bootId\":\"bootA\",\"serverEpoch\":2,\"input\":{\"command\":\"ls\"}}]}]}"
        );
        check(stateEv instanceof NativeStreamEvent.StateSnapshot ss
            && "bootA".equals(ss.snapshot().bootId()) && ss.snapshot().engineEpoch() == 2L
            && ss.snapshot().runs().size() == 1
            && "bootA".equals(ss.snapshot().runs().get(0).perms().get(0).bootId()),
            "StreamEventCodec state snapshot decodes top-level bootId/engineEpoch and perm bootId");

        PermCardBlock bootBlk = (PermCardBlock) BlockCodec.decodeBlock(MiniJson.asObj(MiniJson.parse(
            "{\"type\":\"perm_card\",\"blockId\":\"b-boot\",\"msgId\":\"m-1\",\"role\":\"assistant\","
                + "\"permId\":\"p-b1\",\"toolName\":\"Bash\",\"summary\":\"ls\",\"detail\":\"{}\","
                + "\"decision\":\"\",\"resolved\":false,\"serverEpoch\":2,\"bootId\":\"bootA\"}"
        )));
        check("bootA".equals(bootBlk.bootId()) && "bootA".equals(bootBlk.withDecision("allow", true).bootId()),
            "PermCardBlock decodes and preserves bootId across withDecision");
        BlockReducer.Document bDoc = new BlockReducer.Document(1, List.of(bootBlk), Map.of());
        PermCardBlock bPatched = (PermCardBlock) BlockReducer.applyEvent(
            bDoc, new NativeStreamEvent.UpdateBlock("s-1", "r-1", "m-1", 1, "b-boot", Map.of("decision", "allow", "resolved", true))
        ).blocks().get(0);
        check("bootA".equals(bPatched.bootId()), "BlockReducer patchBlock preserves PermCardBlock bootId");

        // 场景 A：首启 bootA, engineEpoch=1, 审批 serverEpoch=1 -> 有效并回传 serverEpoch=1
        CodexShellGuard.resetStreamStateForTest();
        check(!CodexShellGuard.onStreamHelloForEngine(true, "bootA", 1L, false),
            "Scenario A: initial hello bootA/1 does not falsely bump");
        PermCardBlock blkA1 = new PermCardBlock(
            "b-a1", "m-1", "assistant", "p-a1", "Bash", "ls", "{\"command\":\"ls\"}",
            "", false, 1L, Boolean.TRUE, false, "/ws", "", "bootA"
        );
        LiveStatusModels.PendingPermInfo liveA1 = LiveStatusCodec.decodeSinglePerm(
            "r-a1", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-a1\",\"tool\":\"Bash\",\"bootId\":\"bootA\",\"serverEpoch\":1,\"input\":{\"command\":\"ls\"}}"
            ))
        );
        ApprovalElicitationCard cardA1 = PermCodexBridgeHelper.buildCard(blkA1, liveA1, CodexShellGuard.currentServerEpoch());
        check(cardA1.serverEpoch() == CodexShellGuard.currentServerEpoch()
            && !cardA1.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "Scenario A: card valid with local epoch aligned");
        Map<String, Object> fieldsA1 = PermCodexBridgeHelper.buildApproveFields(Map.of(), false, cardA1.serverEpoch());
        check(CodexShellGuard.verifyPermEpochForEngine(true, fieldsA1, "p-a1").allowed(),
            "Scenario A: verifyPermEpoch passes");
        check(Long.valueOf(1L).equals(CodexShellGuard.prepareWirePermFields(fieldsA1, "p-a1").get("serverEpoch")),
            "Scenario A: wire serverEpoch=1");
        Object quickA1 = planQuick.invoke(null, liveA1, true);
        check((Boolean) mAllowed.invoke(quickA1)
            && Long.valueOf(1L).equals(((Map<String, Object>) mWire.invoke(quickA1)).get("serverEpoch")),
            "Scenario A: planQuickAllow allows and emits serverEpoch=1");

        // 场景 B：180s 空闲回收 / trimMemory 同 bootA 下 engineEpoch 1 -> 2，经 state 推送，新分片审批 serverEpoch=2 放行并回传 2
        boolean stateBumpB = CodexShellGuard.onStreamStateForEngine(true, "bootA", 2L);
        check(stateBumpB && PermCodexBridgeHelper.gatewayEngineEpoch() == 2L
            && CodexShellGuard.currentServerEpoch() == 1L,
            "Scenario B: same-boot state advances gatewayEngineEpoch to 2 without bumping restart epoch");
        PermCardBlock blkB2 = new PermCardBlock(
            "b-b2", "m-2", "assistant", "p-b2", "Bash", "pwd", "{\"command\":\"pwd\"}",
            "", false, 2L, Boolean.TRUE, false, "/ws", "", "bootA"
        );
        LiveStatusModels.PendingPermInfo liveB2 = LiveStatusCodec.decodeSinglePerm(
            "r-b2", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-b2\",\"tool\":\"Bash\",\"bootId\":\"bootA\",\"serverEpoch\":2,\"input\":{\"command\":\"pwd\"}}"
            ))
        );
        ApprovalElicitationCard cardB2 = PermCodexBridgeHelper.buildCard(blkB2, liveB2, CodexShellGuard.currentServerEpoch());
        check(!cardB2.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "Scenario B: new shard approval serverEpoch=2 is valid");
        Map<String, Object> fieldsB2 = PermCodexBridgeHelper.buildApproveFields(Map.of(), false, cardB2.serverEpoch());
        check(CodexShellGuard.verifyPermEpochForEngine(true, fieldsB2, "p-b2").allowed()
            && Long.valueOf(2L).equals(CodexShellGuard.prepareWirePermFields(fieldsB2, "p-b2").get("serverEpoch")),
            "Scenario B: new shard submits wire serverEpoch=2");
        Object quickB2 = planQuick.invoke(null, liveB2, true);
        Object batchB2 = planBatch.invoke(null, liveB2, true);
        check((Boolean) mAllowed.invoke(quickB2)
            && Long.valueOf(2L).equals(((Map<String, Object>) mWire.invoke(quickB2)).get("serverEpoch"))
            && (Boolean) mAllowed.invoke(batchB2)
            && Long.valueOf(2L).equals(((Map<String, Object>) mWire.invoke(batchB2)).get("serverEpoch")),
            "Scenario B: quickAllow & batchAllow emit wire serverEpoch=2");
        // trim-memory JSON 响应也可实时推进 gatewayEngineEpoch（不破坏重启代次，AGY 引擎严格忽略）
        check(CodexLifecycleBridge.syncEngineEpochFromJsonForEngine(true, "{\"ok\":true,\"engineEpoch\":3}")
            && PermCodexBridgeHelper.gatewayEngineEpoch() == 3L && CodexShellGuard.currentServerEpoch() == 1L,
            "Scenario B: CodexLifecycleBridge trim-memory syncs engineEpoch=3");
        check(!CodexLifecycleBridge.syncEngineEpochFromJsonForEngine(false, "{\"ok\":true,\"engineEpoch\":9}")
            && PermCodexBridgeHelper.gatewayEngineEpoch() == 3L,
            "Scenario B: CodexLifecycleBridge ignores trim-memory epoch sync on AGY");
        if (EngineMeta.currentIsCodex()) {
            check(CodexLifecycleBridge.syncEngineEpochFromJson("{\"ok\":true,\"engineEpoch\":4}")
                && PermCodexBridgeHelper.gatewayEngineEpoch() == 4L,
                "Scenario B: CodexLifecycleBridge.syncEngineEpochFromJson works directly on Codex engine");
        }
        check(!CodexLifecycleBridge.syncEngineEpochFromJsonForEngine(true, "not-json"),
            "Scenario B: CodexLifecycleBridge ignores invalid JSON safely");

        // 场景 C：并发双分片（bootA 下分片 A 挂起 live!=null, epoch=1；无关分片 B 退出推送 state(bootA, 2)）
        CodexShellGuard.resetStreamStateForTest();
        CodexShellGuard.onStreamHelloForEngine(true, "bootA", 1L, false);
        PermCardBlock blkShardA = new PermCardBlock(
            "b-sa", "m-sa", "assistant", "p-shardA", "Bash", "echo A", "{\"command\":\"echo A\"}",
            "", false, 1L, Boolean.TRUE, false, "/ws", "", "bootA"
        );
        LiveStatusModels.PendingPermInfo liveShardA = LiveStatusCodec.decodeSinglePerm(
            "r-sa", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-shardA\",\"tool\":\"Bash\",\"bootId\":\"bootA\",\"serverEpoch\":1,\"input\":{\"command\":\"echo A\"}}"
            ))
        );
        PermCardBlock blkShardB = new PermCardBlock(
            "b-sb", "m-sb", "assistant", "p-shardB", "Bash", "echo B", "{\"command\":\"echo B\"}",
            "", false, 1L, Boolean.TRUE, false, "/ws", "", "bootA"
        );
        PermCodexBridgeHelper.buildCard(blkShardA, liveShardA, CodexShellGuard.currentServerEpoch());
        PermCodexBridgeHelper.buildCard(blkShardB, null, CodexShellGuard.currentServerEpoch());

        // 分片 B 关闭 -> state("bootA", 2)
        check(CodexShellGuard.onStreamStateForEngine(true, "bootA", 2L),
            "Scenario C: state(bootA, 2) reports epoch change for interactive block refresh");
        ApprovalElicitationCard cardShardA = PermCodexBridgeHelper.buildCard(blkShardA, liveShardA, CodexShellGuard.currentServerEpoch());
        check(!cardShardA.isExpiredByRestart(CodexShellGuard.currentServerEpoch())
            && PermElicitationFormView.shouldEnableActions(cardShardA, CodexShellGuard.currentServerEpoch()),
            "Scenario C: live Shard A (epoch=1) is NOT killed by unrelated Shard B state(bootA, 2)");
        Map<String, Object> fieldsShardA = PermCodexBridgeHelper.buildApproveFields(Map.of(), false, cardShardA.serverEpoch());
        check(CodexShellGuard.verifyPermEpochForEngine(true, fieldsShardA, "p-shardA").allowed(),
            "Scenario C: live Shard A passes verifyPermEpoch");
        check(Long.valueOf(1L).equals(CodexShellGuard.prepareWirePermFields(fieldsShardA, "p-shardA").get("serverEpoch")),
            "Scenario C: live Shard A preserves wire serverEpoch=1 (NOT rewritten to 2)");
        Object quickShardA = planQuick.invoke(null, liveShardA, true);
        Object batchShardA = planBatch.invoke(null, liveShardA, true);
        check((Boolean) mAllowed.invoke(quickShardA)
            && Long.valueOf(1L).equals(((Map<String, Object>) mWire.invoke(quickShardA)).get("serverEpoch"))
            && (Boolean) mAllowed.invoke(batchShardA)
            && Long.valueOf(1L).equals(((Map<String, Object>) mWire.invoke(batchShardA)).get("serverEpoch")),
            "Scenario C: quickAllow & batchAllow for live Shard A preserve wire serverEpoch=1");

        // 已死分片 B（live == null, serverEpoch=1 < gatewayEngineEpoch=2）必须判过期
        ApprovalElicitationCard cardShardB = PermCodexBridgeHelper.buildCard(blkShardB, null, CodexShellGuard.currentServerEpoch());
        check(cardShardB.lifecycle() == ApprovalLifecycle.EXPIRED_BY_RESTART
            && cardShardB.isExpiredByRestart(CodexShellGuard.currentServerEpoch())
            && !PermElicitationFormView.shouldEnableActions(cardShardB, CodexShellGuard.currentServerEpoch()),
            "Scenario C: dead Shard B (live=null, epoch=1 < gateway 2) expires cleanly");

        // 即使随后同 boot SSE 重连 hello(bootA, 2)，仍活在 live 的分片 A 依旧有效且回传 1
        CodexShellGuard.onStreamHelloForEngine(true, "bootA", 2L, false);
        ApprovalElicitationCard cardShardAReconn = PermCodexBridgeHelper.buildCard(blkShardA, liveShardA, CodexShellGuard.currentServerEpoch());
        check(!cardShardAReconn.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "Scenario C: live Shard A stays valid after same-boot hello reconnect");
        Map<String, Object> fieldsShardAReconn = PermCodexBridgeHelper.buildApproveFields(Map.of(), false, cardShardAReconn.serverEpoch());
        check(Long.valueOf(1L).equals(CodexShellGuard.prepareWirePermFields(fieldsShardAReconn, "p-shardA").get("serverEpoch")),
            "Scenario C: live Shard A still emits wire serverEpoch=1 after same-boot hello reconnect");

        // 场景 D：网关重启 bootA -> bootB（新网关 engineEpoch 归 1，本地 SERVER_EPOCH 递增）
        PermCardBlock legacyOldBlk = new PermCardBlock(
            "b-leg", "m-leg", "assistant", "p-legacy-old", "Bash", "echo old", "{\"command\":\"echo old\"}",
            "", false, 2L, Boolean.TRUE, false, "/ws", "", ""
        );
        PermCardBlock legacyDeadBlk = new PermCardBlock(
            "b-leg-d", "m-leg", "assistant", "p-legacy-dead", "Bash", "echo dead", "{\"command\":\"echo dead\"}",
            "", false, 1L, Boolean.TRUE, false, "/ws", "", ""
        );
        PermCodexBridgeHelper.buildCard(legacyOldBlk, null, CodexShellGuard.currentServerEpoch());
        PermCodexBridgeHelper.buildCard(legacyDeadBlk, null, CodexShellGuard.currentServerEpoch());

        long beforeRestartLocal = CodexShellGuard.currentServerEpoch();
        check(CodexShellGuard.onStreamStateForEngine(true, "bootB", 1L),
            "Scenario D: state(bootB, 1) detects gateway restart");
        check(CodexShellGuard.currentServerEpoch() == beforeRestartLocal + 1L
            && PermCodexBridgeHelper.gatewayEngineEpoch() == 1L
            && "bootB".equals(PermCodexBridgeHelper.currentBootId()),
            "Scenario D: local restart epoch increments while gatewayEngineEpoch resets to 1");

        // bootA 旧卡（无论 live 为空或残留）及重启前见过的旧 legacy 卡（含重启前已过期的旧卡，严禁复活！）必须全部过期并拦截
        ApprovalElicitationCard oldBootACard = PermCodexBridgeHelper.buildCard(blkShardA, liveShardA, CodexShellGuard.currentServerEpoch());
        check(oldBootACard.lifecycle() == ApprovalLifecycle.EXPIRED_BY_RESTART
            && oldBootACard.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "Scenario D: old bootA card immediately expires after bootB restart");
        Object staleQuickBootA = planQuick.invoke(null, liveShardA, true);
        Object staleBatchBootA = planBatch.invoke(null, liveShardA, true);
        check(!(Boolean) mAllowed.invoke(staleQuickBootA) && (Boolean) mStale.invoke(staleQuickBootA)
            && !(Boolean) mAllowed.invoke(staleBatchBootA) && (Boolean) mStale.invoke(staleBatchBootA),
            "Scenario D: quickAllow & batchAllow reject old bootA perm with staleEpoch=true");
        ApprovalElicitationCard oldLegacyCard = PermCodexBridgeHelper.buildCard(legacyOldBlk, null, CodexShellGuard.currentServerEpoch());
        ApprovalElicitationCard oldDeadCard = PermCodexBridgeHelper.buildCard(legacyDeadBlk, null, CodexShellGuard.currentServerEpoch());
        check(oldLegacyCard.lifecycle() == ApprovalLifecycle.EXPIRED_BY_RESTART
            && oldLegacyCard.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "Scenario D: old untagged perm seen before restart expires after bootB restart");
        check(oldDeadCard.lifecycle() == ApprovalLifecycle.EXPIRED_BY_RESTART
            && oldDeadCard.isExpiredByRestart(CodexShellGuard.currentServerEpoch()),
            "Scenario D: already-expired untagged perm from bootA NEVER resurrects when bootB resets engineEpoch=1");
        check(!CodexShellGuard.verifyPermEpochForEngine(
                true, Map.of("serverEpoch", CodexShellGuard.currentServerEpoch()), "p-legacy-old"
            ).allowed(),
            "Scenario D: verifyPermEpoch blocks pre-restart permId even if spoofed with current local epoch");

        // bootB 新卡（serverEpoch=1）有效且回传真实 wire serverEpoch=1
        PermCardBlock newBootBBlk = new PermCardBlock(
            "b-newB", "m-newB", "assistant", "p-bootB-1", "Bash", "echo new", "{\"command\":\"echo new\"}",
            "", false, 1L, Boolean.TRUE, false, "/ws", "", "bootB"
        );
        LiveStatusModels.PendingPermInfo newBootBLive = LiveStatusCodec.decodeSinglePerm(
            "r-newB", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-bootB-1\",\"tool\":\"Bash\",\"bootId\":\"bootB\",\"serverEpoch\":1,\"input\":{\"command\":\"echo new\"}}"
            ))
        );
        ApprovalElicitationCard newBootBCard = PermCodexBridgeHelper.buildCard(newBootBBlk, newBootBLive, CodexShellGuard.currentServerEpoch());
        check(newBootBCard.lifecycle() == ApprovalLifecycle.PENDING
            && newBootBCard.serverEpoch() == CodexShellGuard.currentServerEpoch()
            && !newBootBCard.isExpiredByRestart(CodexShellGuard.currentServerEpoch())
            && PermElicitationFormView.shouldEnableActions(newBootBCard, CodexShellGuard.currentServerEpoch()),
            "Scenario D: fresh bootB card (serverEpoch=1) is valid and enabled");
        Map<String, Object> fieldsNewB = PermCodexBridgeHelper.buildApproveFields(Map.of(), false, newBootBCard.serverEpoch());
        check(CodexShellGuard.verifyPermEpochForEngine(true, fieldsNewB, "p-bootB-1").allowed(),
            "Scenario D: fresh bootB card passes verifyPermEpoch");
        check(Long.valueOf(1L).equals(CodexShellGuard.prepareWirePermFields(fieldsNewB, "p-bootB-1").get("serverEpoch")),
            "Scenario D: fresh bootB card sends real wire serverEpoch=1 to new gateway");
        Object quickNewB = planQuick.invoke(null, newBootBLive, true);
        Object batchNewB = planBatch.invoke(null, newBootBLive, true);
        check((Boolean) mAllowed.invoke(quickNewB)
            && Long.valueOf(1L).equals(((Map<String, Object>) mWire.invoke(quickNewB)).get("serverEpoch"))
            && (Boolean) mAllowed.invoke(batchNewB)
            && Long.valueOf(1L).equals(((Map<String, Object>) mWire.invoke(batchNewB)).get("serverEpoch")),
            "Scenario D: quickAllow & batchAllow for fresh bootB perm allow and emit wire serverEpoch=1");
    }

    private static void testR22BatchStaleEpoch409AndP12GuardsAndSubmitting() throws Exception {
        // 1) P1-1: NativeWorkspaceComposerRouter 批量放行遇 409 stale_epoch 不再静默吞掉
        Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
        Class<?> outcomeCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter$BatchPermOutcome");
        Method summarize = routerCls.getDeclaredMethod("summarizeBatchAllow", List.class);
        Method formatToast = routerCls.getDeclaredMethod("formatBatchAllowFailureToast", outcomeCls);
        Method planQuick = routerCls.getDeclaredMethod("planQuickAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        Method planBatch = routerCls.getDeclaredMethod("planBatchAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        summarize.setAccessible(true);
        formatToast.setAccessible(true);
        planQuick.setAccessible(true);
        planBatch.setAccessible(true);

        Method mOk = outcomeCls.getDeclaredMethod("okCount");
        Method mHandled = outcomeCls.getDeclaredMethod("alreadyHandledCount");
        Method mFailed = outcomeCls.getDeclaredMethod("failedCount");
        Method mStaleCnt = outcomeCls.getDeclaredMethod("staleEpochCount");
        mOk.setAccessible(true);
        mHandled.setAccessible(true);
        mFailed.setAccessible(true);
        mStaleCnt.setAccessible(true);

        List<NativeActionClient.SimpleResult> mixed = List.of(
            new NativeActionClient.SimpleResult(true, 200, "", "{\"ok\":true}"),
            new NativeActionClient.SimpleResult(false, 409, "stale", "{\"ok\":false,\"error\":\"stale_epoch\"}"),
            new NativeActionClient.SimpleResult(false, 409, "already answered", "{\"error\":\"gone\"}")
        );
        Object mixedOutcome = summarize.invoke(null, mixed);
        check((Integer) mOk.invoke(mixedOutcome) == 1
            && (Integer) mStaleCnt.invoke(mixedOutcome) == 1
            && (Integer) mHandled.invoke(mixedOutcome) == 1
            && (Integer) mFailed.invoke(mixedOutcome) == 0,
            "P1-1: summarizeBatchAllow classifies 409 stale_epoch separately from alreadyHandledCount");
        String staleToast = (String) formatToast.invoke(null, mixedOutcome);
        check(!staleToast.isEmpty() && staleToast.contains("失效"),
            "P1-1: formatBatchAllowFailureToast returns explicit restart-expired toast for staleEpochCount > 0");

        // 纯 409 gone 维持原样不弹错误（兼容 Batch06UiSemanticsTest）
        Object goneOutcome = summarize.invoke(null, List.of(
            new NativeActionClient.SimpleResult(false, 409, "already answered", "{\"error\":\"gone\"}")
        ));
        check((Integer) mStaleCnt.invoke(goneOutcome) == 0 && (Integer) mHandled.invoke(goneOutcome) == 1
            && "".equals(formatToast.invoke(null, goneOutcome)),
            "P1-1: ordinary 409 gone still counts as alreadyHandled with empty failure toast");
        Constructor<?> legacy4 = outcomeCls.getDeclaredConstructor(int.class, int.class, int.class, String.class);
        legacy4.setAccessible(true);
        check((Integer) mStaleCnt.invoke(legacy4.newInstance(1, 0, 0, "")) == 0,
            "P1-1: BatchPermOutcome 4-arg compatibility constructor defaults staleEpochCount to 0");

        // 2) P1-2: missingDiff / diffAvailable=false / codex:* / secret:* 全面禁止快捷与批量放行
        CodexShellGuard.resetStreamStateForTest();
        CodexShellGuard.onStreamHelloForEngine(true, "boot-p12", 1L, false);
        Class<?> planCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter$PermDispatchPlan");
        Method mAllowed = planCls.getDeclaredMethod("allowed");
        mAllowed.setAccessible(true);

        LiveStatusModels.PendingPermInfo missingDiffPerm = LiveStatusCodec.decodeSinglePerm(
            "r-p12", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-md\",\"tool\":\"ApplyPatch\",\"bootId\":\"boot-p12\",\"serverEpoch\":1,"
                    + "\"input\":{\"missingDiff\":true,\"grantRoot\":\"/ws\"}}"
            ))
        );
        check(missingDiffPerm != null && missingDiffPerm.isHumanCheckpoint()
            && !missingDiffPerm.isQuickAllowable() && !missingDiffPerm.isSimpleBatchAllowable(),
            "P1-2: missingDiff sets isHumanCheckpoint and disables quick/batch allow");
        check(!(Boolean) mAllowed.invoke(planQuick.invoke(null, missingDiffPerm, true))
            && !(Boolean) mAllowed.invoke(planBatch.invoke(null, missingDiffPerm, true)),
            "P1-2: router blocks quickAllow & batchAllow for missingDiff patch");

        LiveStatusModels.PendingPermInfo diffUnavailablePerm = LiveStatusCodec.decodeSinglePerm(
            "r-p12", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-du\",\"tool\":\"ApplyPatch\",\"bootId\":\"boot-p12\",\"serverEpoch\":1,"
                    + "\"input\":{\"diffAvailable\":false,\"grantRoot\":\"/ws\"}}"
            ))
        );
        check(diffUnavailablePerm != null && diffUnavailablePerm.isHumanCheckpoint()
            && !diffUnavailablePerm.isQuickAllowable() && !diffUnavailablePerm.isSimpleBatchAllowable(),
            "P1-2: diffAvailable=false sets isHumanCheckpoint and disables quick/batch allow");

        LiveStatusModels.PendingPermInfo codexGuardPerm = LiveStatusCodec.decodeSinglePerm(
            "r-p12", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-cg\",\"tool\":\"Bash\",\"bootId\":\"boot-p12\",\"serverEpoch\":1,"
                    + "\"guard\":{\"cat\":\"codex:network\",\"what\":\"curl\"},\"input\":{\"command\":\"curl https://x\"}}"
            ))
        );
        LiveStatusModels.PendingPermInfo secretGuardPerm = LiveStatusCodec.decodeSinglePerm(
            "r-p12", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-sg\",\"tool\":\"Bash\",\"bootId\":\"boot-p12\",\"serverEpoch\":1,"
                    + "\"guard\":{\"cat\":\"secret:env\",\"what\":\"env\"},\"input\":{\"command\":\"printenv\"}}"
            ))
        );
        check(codexGuardPerm != null && !codexGuardPerm.isQuickAllowable() && !codexGuardPerm.isSimpleBatchAllowable(),
            "P1-2: guard cat codex:network disables quickAllow and batchAllow");
        check(secretGuardPerm != null && !secretGuardPerm.isQuickAllowable() && !secretGuardPerm.isSimpleBatchAllowable(),
            "P1-2: guard cat secret:env disables quickAllow and batchAllow");
        check(!(Boolean) mAllowed.invoke(planQuick.invoke(null, codexGuardPerm, true))
            && !(Boolean) mAllowed.invoke(planBatch.invoke(null, codexGuardPerm, true))
            && !(Boolean) mAllowed.invoke(planQuick.invoke(null, secretGuardPerm, true))
            && !(Boolean) mAllowed.invoke(planBatch.invoke(null, secretGuardPerm, true)),
            "P1-2: router rejects quickAllow & batchAllow for codex:* and secret:* guards");

        // 3) P2-1: Codex SUBMITTING 态即时禁用表单按钮与输入
        check(!PermCodexBridgeHelper.markFormSubmitting(null, null),
            "P2-1: markFormSubmitting handles null codexForm safely");
        ApprovalElicitationCard submittingCard = new ApprovalElicitationCard(
            "p-sub", 1L, ApprovalLifecycle.SUBMITTING, "Bash", "", "ls", "/ws", false, List.of(), null, List.of()
        );
        check(!PermElicitationFormView.shouldEnableActions(submittingCard, 1L)
            && !submittingCard.canApproveForSession(1L),
            "P2-1: SUBMITTING lifecycle disables actions and session grant immediately");
    }

    private static void testAudit4PermJsonLeaksStripAndConfigSemantics() {
        PermCodexBridgeHelper.setServerEpochForTest(10L);

        // 1) displayToolName 完整覆盖 Codex / MCP / Plan / Patch 工具
        check("提问确认".equals(PermCardStateHelper.displayToolName("item/tool/requestUserInput")),
            "displayToolName maps requestUserInput");
        check("补充信息".equals(PermCardStateHelper.displayToolName("mcpServer/elicitation/request")),
            "displayToolName maps mcpServer/elicitation/request");
        check("权限申请".equals(PermCardStateHelper.displayToolName("item/permissions/requestApproval")),
            "displayToolName maps item/permissions/requestApproval");
        check("计划审批".equals(PermCardStateHelper.displayToolName("ExitPlanMode"))
            && "计划审批".equals(PermCardStateHelper.displayToolName("exit_plan_mode")),
            "displayToolName maps ExitPlanMode / exit_plan_mode");
        check("文件修改".equals(PermCardStateHelper.displayToolName("ApplyPatch")),
            "displayToolName maps ApplyPatch");
        check("MCP · github/create_issue".equals(PermCardStateHelper.displayToolName("mcp:github/create_issue")),
            "displayToolName maps mcp:* cleanly");

        // 2) formatResolvedArg 绝不输出裸 JSON，formatPlanPreview 正确解出 plan（含截断 JSON）
        String opaqueJson = "{\"foo\":1,\"nested\":{\"bar\":true}}";
        check(PermCardStateHelper.formatResolvedArg("item/permissions/requestApproval", opaqueJson, opaqueJson).isEmpty(),
            "formatResolvedArg suppresses opaque raw JSON");
        check("需要联网".equals(PermCardStateHelper.formatResolvedArg(
            "item/permissions/requestApproval", "", "{\"reason\":\"需要联网\",\"permissions\":{\"network\":true}}"
        )), "formatResolvedArg extracts reason from permission JSON");
        check("修复分页".equals(PermCardStateHelper.formatResolvedArg("ExitPlanMode", "", "{\"plan\":\"# 修复分页\\n详细步骤\"}")),
            "formatResolvedArg extracts first non-empty plan line");
        check("# 步骤一\n修复分页".equals(PermCardStateHelper.formatPlanPreview("{\"plan\":\"# 步骤一\\n修复分页\"}", "")),
            "formatPlanPreview extracts plan from JSON");
        check("# 超长计划\n第一行…".equals(PermCardStateHelper.formatPlanPreview("{\"plan\":\"# 超长计划\\n第一行…", "")),
            "formatPlanPreview extracts plan even from truncated JSON");

        // 3) P2-1: UserConfig 仅显式 deny/no/reject 显示「↩ 已撤销」，cancel/expired/stopped/gone 不误报已撤销
        check("↩ 已撤销".equals(PermCardStateHelper.resolveDecisionLabel("deny", false, false, "UserConfig"))
            && "↩ 已撤销".equals(PermCardStateHelper.resolveDecisionLabel("no", false, false, "UserConfig"))
            && "↩ 已撤销".equals(PermCardStateHelper.resolveDecisionLabel("reject", false, false, "UserConfig")),
            "UserConfig explicit deny shows 已撤销");
        check("✓ 已保留".equals(PermCardStateHelper.resolveDecisionLabel("allow", false, false, "UserConfig")),
            "UserConfig allow shows 已保留");
        check("↩ 已撤销并停止".equals(PermCardStateHelper.resolveDecisionLabel("interrupt", false, false, "UserConfig")),
            "UserConfig interrupt shows 已撤销并停止");
        for (String nonDeny : new String[] { "cancel", "expired", "stopped", "gone" }) {
            String lbl = PermCardStateHelper.resolveDecisionLabel(nonDeny, false, false, "UserConfig");
            check(!lbl.contains("已撤销"), "UserConfig " + nonDeny + " must NOT show 已撤销, got: " + lbl);
        }

        // 4) PermCodexPayloadCodec: 非 ApplyPatch 携带 grantRoot/path 不得误触发 FileDiffPreview.missingFallback
        FileDiffPreview nonPatchDiff = PermCodexBridgeHelper.buildDiffPreview(
            "Bash", MiniJson.asObj(MiniJson.parse("{\"command\":\"ls\",\"grantRoot\":\"/ws/src\"}")), null
        );
        check(nonPatchDiff == null, "non-ApplyPatch tool with grantRoot must NOT produce missingDiff fallback");
        FileDiffPreview permReqDiff = PermCodexBridgeHelper.buildDiffPreview(
            "item/permissions/requestApproval",
            MiniJson.asObj(MiniJson.parse("{\"reason\":\"允许读写\",\"grantRoot\":\"/ws\",\"permissions\":{\"fileSystem\":{\"write\":[\"/ws\"]}}}")),
            null
        );
        check(permReqDiff == null, "item/permissions/requestApproval must NOT produce missingDiff fallback");

        // 5) item/permissions/requestApproval 与 mcp:* 在 Codex 审批卡中不泄出裸 JSON
        PermCardBlock permReqBlk = new PermCardBlock(
            "b-pr", "m-pr", "assistant", "p-pr", "item/permissions/requestApproval", "",
            "{\"reason\":\"允许访问临时目录\",\"permissions\":{\"fileSystem\":{\"write\":[\"/tmp/cache\"]},\"network\":{\"enabled\":true}}}",
            "", false
        );
        ApprovalElicitationCard prCard = PermCodexBridgeHelper.buildCard(permReqBlk, null, 10L);
        check("权限申请".equals(prCard.title()), "permissions request card gets localized title");
        check(!prCard.command().startsWith("{") && prCard.command().contains("fileSystem") && prCard.command().contains("network"),
            "permissions request card formats permissions cleanly without raw JSON: " + prCard.command());

        PermCardBlock mcpBlk = new PermCardBlock(
            "b-mcp", "m-mcp", "assistant", "p-mcp", "mcp:github/create_issue", "",
            "{\"server\":\"github\",\"tool\":\"create_issue\",\"reason\":\"提交问题单\",\"arguments\":{\"repo\":\"hachineo\",\"title\":\"fix\"}}",
            "", false
        );
        ApprovalElicitationCard mcpCard = PermCodexBridgeHelper.buildCard(mcpBlk, null, 10L);
        check("MCP · github/create_issue".equals(mcpCard.title()), "mcp:* card gets clean title");
        check(!mcpCard.command().startsWith("{") && mcpCard.command().contains("repo: hachineo"),
            "mcp:* card formats args cleanly without raw JSON: " + mcpCard.command());

        // 6) P2-1: UserConfig / ProjectConfig 传入 guardDescription 与专属按钮文案到 PermElicitationFormView
        PermElicitationFormView.PresentationOverrides ucOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "UserConfig", null, Map.of("guard", Map.of("cat", "userconf", "what", "~/.codex/config.toml"))
        );
        check(!ucOv.guardDescription().isEmpty() && ucOv.guardDescription().contains("撤销"),
            "UserConfig carries guardDescription into PermElicitationFormView");
        check("保留改动".equals(PermElicitationFormView.resolveApproveLabel(prCard, ucOv))
            && "撤销改动".equals(PermElicitationFormView.resolveDeclineLabel(ucOv)),
            "UserConfig uses 保留改动 / 撤销改动 button labels");

        PermElicitationFormView.PresentationOverrides pcOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "ProjectConfig", null, Map.of("guard", Map.of("cat", "project", "what", ".codex"))
        );
        check(!pcOv.guardDescription().isEmpty()
            && "允许并记住".equals(PermElicitationFormView.resolveApproveLabel(prCard, pcOv))
            && "不加载".equals(PermElicitationFormView.resolveDeclineLabel(pcOv)),
            "ProjectConfig carries guardDescription and 允许并记住 / 不加载 button labels");

        // 7) LiveStatusCodec.summarizePermInput 提取 changes[] / grantRoot / reason / message
        LiveStatusModels.PendingPermInfo chPerm = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-ch\",\"tool\":\"ApplyPatch\",\"input\":{\"changes\":[{\"path\":\"src/A.java\"},{\"path\":\"src/B.java\"}]}}"
            ))
        );
        check(chPerm != null && "src/A.java (+1)".equals(chPerm.summary()), "LiveStatusCodec summarizes changes[]");
        LiveStatusModels.PendingPermInfo grPerm = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-gr\",\"tool\":\"ApplyPatch\",\"input\":{\"grantRoot\":\"/ws/app\"}}"
            ))
        );
        check(grPerm != null && "/ws/app".equals(grPerm.summary()), "LiveStatusCodec summarizes grantRoot");
        LiveStatusModels.PendingPermInfo rsPerm = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-rs\",\"tool\":\"item/permissions/requestApproval\",\"input\":{\"reason\":\"联网验证\"}}"
            ))
        );
        check(rsPerm != null && "联网验证".equals(rsPerm.summary()), "LiveStatusCodec summarizes reason");
        LiveStatusModels.PendingPermInfo msgPerm = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-msg\",\"tool\":\"mcpServer/elicitation/request\",\"input\":{\"message\":\"填写密钥\"}}"
            ))
        );
        check(msgPerm != null && "填写密钥".equals(msgPerm.summary()), "LiveStatusCodec summarizes message");

        // 7b) LiveStatusCodec.summarizePermInput mirrors ui-blocks.js for UserConfig procs-only, permissions w/o reason, mcp w/o reason, requestUserInput
        LiveStatusModels.PendingPermInfo ucProcsOnly = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-ucp\",\"tool\":\"UserConfig\",\"input\":{\"changes\":[],\"procs\":[{\"pid\":1},{\"pid\":2}]}}"
            ))
        );
        check(ucProcsOnly != null && "2 个后台进程".equals(ucProcsOnly.summary()),
            "LiveStatusCodec summarizes UserConfig procs-only: " + (ucProcsOnly == null ? "null" : ucProcsOnly.summary()));
        LiveStatusModels.PendingPermInfo permNoReason = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-pnr\",\"tool\":\"item/permissions/requestApproval\",\"input\":{\"permissions\":{\"network\":{\"enabled\":true},\"fileSystem\":{\"read\":[\"/a\"]}}}}"
            ))
        );
        check(permNoReason != null && "network, fileSystem".equals(permNoReason.summary()),
            "LiveStatusCodec summarizes permissions/requestApproval without reason: " + (permNoReason == null ? "null" : permNoReason.summary()));
        LiveStatusModels.PendingPermInfo mcpNoReason = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-mnr\",\"tool\":\"mcp:github/create_issue\",\"input\":{}}"
            ))
        );
        check(mcpNoReason != null && "github/create_issue".equals(mcpNoReason.summary()),
            "LiveStatusCodec summarizes mcp:<server>/<tool> without reason: " + (mcpNoReason == null ? "null" : mcpNoReason.summary()));
        LiveStatusModels.PendingPermInfo ruiPerm = LiveStatusCodec.decodeSinglePerm(
            "r-sum", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-rui\",\"tool\":\"item/tool/requestUserInput\",\"input\":{\"questions\":[{\"question\":\"Choose DB?\"},{\"question\":\"Port?\"}]}}"
            ))
        );
        check(ruiPerm != null && "Choose DB? (+1)".equals(ruiPerm.summary()),
            "LiveStatusCodec summarizes item/tool/requestUserInput questions[0]: " + (ruiPerm == null ? "null" : ruiPerm.summary()));

        // 8) ComposerPermStripView: guarded / Codex perms 绝不留下悬空 " · " 且展示本地化工具名与摘要
        LiveStatusModels.PendingPermInfo guardedUc = LiveStatusCodec.decodeSinglePerm(
            "r-strip", MiniJson.asObj(MiniJson.parse(
                "{\"id\":\"p-uc\",\"tool\":\"UserConfig\",\"guard\":{\"cat\":\"userconf\",\"what\":\"修改了 config.toml\"},"
                    + "\"input\":{\"changes\":[{\"rel\":\".codex/config.toml\"}]}}"
            ))
        );
        String ucStrip = ComposerPermStripView.formatPermStripText(guardedUc);
        check(!ucStrip.endsWith("· ") && !ucStrip.endsWith("·")
            && ucStrip.contains("用户级配置") && ucStrip.contains(".codex/config.toml"),
            "ComposerPermStripView renders non-dangling guarded UserConfig summary: " + ucStrip);
        String prStrip = ComposerPermStripView.formatPermStripText(rsPerm);
        check(!prStrip.endsWith("· ") && prStrip.contains("权限申请") && prStrip.contains("联网验证"),
            "ComposerPermStripView renders localized requestApproval summary: " + prStrip);
    }

    private static void testR09PlanBDeviceControlMatrixAndCopy() throws Exception {
        CodexShellGuard.resetStreamStateForTest();
        CodexShellGuard.onStreamHelloForEngine(true, "boot-r09", 4L, false);

        // 1) Device-control cards (Bash device:control CLI & MCP device/droidhand/shizuku) NEVER allow quick/batch allow or session grant, even when noGuard=true in LiveStatus
        Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
        Method planQuick = routerCls.getDeclaredMethod("planQuickAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        Method planBatch = routerCls.getDeclaredMethod("planBatchAllow", LiveStatusModels.PendingPermInfo.class, boolean.class);
        planQuick.setAccessible(true);
        planBatch.setAccessible(true);
        Class<?> planCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter$PermDispatchPlan");
        Method mAllowed = planCls.getDeclaredMethod("allowed");
        mAllowed.setAccessible(true);

        String[] devicePayloads = new String[] {
            "{\"id\":\"p-cli\",\"tool\":\"Bash\",\"bootId\":\"boot-r09\",\"serverEpoch\":4,\"isHumanCheckpoint\":true,\"guard\":{\"cat\":\"device:control\",\"what\":\"adb shell input tap\",\"risk\":\"high\"},\"input\":{\"command\":\"adb shell input tap 10 20\"}}",
            "{\"id\":\"p-dh\",\"tool\":\"mcp:droidhand/dh_act\",\"bootId\":\"boot-r09\",\"serverEpoch\":4,\"isHumanCheckpoint\":true,\"guard\":{\"cat\":\"device:control\",\"what\":\"droidhand/dh_act\",\"risk\":\"high\"},\"input\":{\"server\":\"droidhand\",\"tool\":\"dh_act\"}}",
            "{\"id\":\"p-shz\",\"tool\":\"mcp:shizuku/exec\",\"bootId\":\"boot-r09\",\"serverEpoch\":4,\"isHumanCheckpoint\":true,\"guard\":{\"cat\":\"device:control\",\"what\":\"shizuku/exec\",\"risk\":\"high\"},\"input\":{\"server\":\"shizuku\",\"tool\":\"exec\"}}",
        };
        for (String json : devicePayloads) {
            LiveStatusModels.PendingPermInfo live = LiveStatusCodec.decodeSinglePerm("r-r09", MiniJson.asObj(MiniJson.parse(json)));
            check(live != null && live.isHumanCheckpoint() && !live.isQuickAllowable() && !live.isSimpleBatchAllowable(),
                "R09 device:control perm disables quick/batch allow: " + json);
            check(!Boolean.TRUE.equals(mAllowed.invoke(planQuick.invoke(null, live, true)))
                && !Boolean.TRUE.equals(mAllowed.invoke(planBatch.invoke(null, live, true))),
                "R09 router blocks quickAllow & batchAllow for device:control");

            PermCardBlock blk = new PermCardBlock(
                "b-" + live.id(), "m-r09", "assistant", live.id(), live.tool(), live.summary(), json,
                "", false, 4L, Boolean.FALSE, true, "/ws", "device control", "boot-r09"
            );
            ApprovalElicitationCard card = PermCodexBridgeHelper.buildCard(blk, live, CodexShellGuard.currentServerEpoch());
            check(card.humanCheckpoint() && !card.canApproveForSession(CodexShellGuard.currentServerEpoch())
                && !PermElicitationFormView.shouldShowApproveForSession(card, CodexShellGuard.currentServerEpoch()),
                "R09 card forbids session grant for " + live.tool());
            Map<String, Object> fields = PermCodexBridgeHelper.buildApproveFields(live.tool(), card, Map.of(), Map.of(), true, card.serverEpoch());
            check(Boolean.FALSE.equals(fields.get("always")), "R09 buildApproveFields forces always=false for " + live.tool());
        }
    }
}
