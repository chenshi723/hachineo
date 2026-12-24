package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.CodexLoginModels.ApprovalElicitationCard;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalLifecycle;
import ha.chi.neo.ui.model.CodexLoginModels.ElicitationField;
import ha.chi.neo.ui.model.CodexLoginModels.FileDiffPreview;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PermCardBinder 与 PermElicitationFormView 的桥接协作者（位于 ui/widgets，严守单向依赖矩阵）：
 * 1) 维护后台 Codex serverEpoch 与网关 engineEpoch，仅在真实引擎/网关重启时失效挂起审批（#42622）；
 * 2) 将通用 PermCardBlock / PendingPermInfo 映射为结构化 ApprovalElicitationCard（载荷解码委托 PermCodexPayloadCodec）；
 * 3) 把 PermElicitationFormView 的批准/拒绝结果转译为网关 /api/perm/answer 标准协议字段。
 */
public final class PermCodexBridgeHelper {
    public enum PromptKind { APPROVAL, USER_INPUT, ELICITATION }

    public record PermEpochResolution(boolean expired, long localEpoch, long wireEpoch) {}

    private record PermEpochTrack(long firstSeenLocalEpoch, String bootId, long wireEpoch) {}

    private static final Object EPOCH_LOCK = new Object();
    private static final AtomicLong SERVER_EPOCH = new AtomicLong(1L);
    private static final AtomicLong LAST_BOOT_RESTART_EPOCH = new AtomicLong(1L);
    private static final AtomicLong GATEWAY_ENGINE_EPOCH = new AtomicLong(0L);
    private static volatile String CURRENT_BOOT_ID = "";
    private static final int MAX_EPOCH_CACHE = 128;
    private static final Map<String, PermEpochTrack> PERM_EPOCH_TRACKS = new LinkedHashMap<>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, PermEpochTrack> eldest) {
            return size() > MAX_EPOCH_CACHE;
        }
    };

    private PermCodexBridgeHelper() {}

    public static long currentServerEpoch() { return SERVER_EPOCH.get(); }
    public static long gatewayEngineEpoch() { return GATEWAY_ENGINE_EPOCH.get(); }
    public static String currentBootId() { return CURRENT_BOOT_ID; }

    public static long wireServerEpochForCurrent() {
        long gw = GATEWAY_ENGINE_EPOCH.get();
        return gw > 0L ? gw : SERVER_EPOCH.get();
    }

    /** 将通过本地代际校验的提交字段与网关真实 wire serverEpoch 对齐（兼容单参旧签名）。 */
    public static Map<String, Object> prepareWirePermFields(Map<String, Object> fields) {
        return prepareWirePermFields(fields, "");
    }

    /** 将通过本地代际校验的提交字段对齐到该 permId 的真实网关 serverEpoch（区分并发存活分片与重启新网关）。 */
    public static Map<String, Object> prepareWirePermFields(Map<String, Object> fields, String permId) {
        if (fields == null || fields.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>(fields);
        if (out.containsKey("serverEpoch")) {
            long localEpoch = MiniJson.numLong(out, "serverEpoch", 0L);
            long curLocal = SERVER_EPOCH.get();
            if (localEpoch == curLocal) {
                long trackedWire = trackedWireEpoch(permId);
                if (trackedWire > 0L) {
                    out.put("serverEpoch", trackedWire);
                } else {
                    long gwEpoch = GATEWAY_ENGINE_EPOCH.get();
                    if (gwEpoch > 0L && gwEpoch != localEpoch) {
                        out.put("serverEpoch", gwEpoch);
                    }
                }
            }
        }
        return out;
    }

    private static long trackedWireEpoch(String permId) {
        if (permId == null || permId.trim().isEmpty()) return 0L;
        synchronized (EPOCH_LOCK) {
            PermEpochTrack tr = PERM_EPOCH_TRACKS.get(permId.trim());
            return tr == null ? 0L : tr.wireEpoch();
        }
    }

    public static boolean isPermIdExpiredByBootRestart(String permId) {
        if (permId == null || permId.trim().isEmpty()) return false;
        synchronized (EPOCH_LOCK) {
            PermEpochTrack prev = PERM_EPOCH_TRACKS.get(permId.trim());
            if (prev == null) return false;
            String curBoot = CURRENT_BOOT_ID;
            if (!curBoot.isEmpty() && !prev.bootId().isEmpty() && !prev.bootId().equals(curBoot)) {
                return true;
            }
            return prev.firstSeenLocalEpoch() < LAST_BOOT_RESTART_EPOCH.get();
        }
    }

    public static long bumpServerEpoch() {
        synchronized (EPOCH_LOCK) {
            long next = SERVER_EPOCH.incrementAndGet();
            LAST_BOOT_RESTART_EPOCH.set(next);
            return next;
        }
    }

    /** 首次收到网关 hello 的真实 engineEpoch 时同步基线（不误杀已存在卡片）。 */
    public static long syncInitialServerEpoch(long engineEpoch) {
        synchronized (EPOCH_LOCK) {
            if (engineEpoch <= 0L) return SERVER_EPOCH.get();
            GATEWAY_ENGINE_EPOCH.set(engineEpoch);
            return SERVER_EPOCH.updateAndGet(cur -> Math.max(cur, engineEpoch));
        }
    }

    /** 仅在 bootId 变更或显式重启时推进世代，使重启前挂起卡片立即失效。 */
    public static long advanceServerEpochOnRestart(long observedGatewayEpoch) {
        synchronized (EPOCH_LOCK) {
            long ep = Math.max(0L, observedGatewayEpoch);
            GATEWAY_ENGINE_EPOCH.set(ep);
            long next = SERVER_EPOCH.updateAndGet(cur -> Math.max(cur + 1L, ep));
            LAST_BOOT_RESTART_EPOCH.set(next);
            return next;
        }
    }

    private static void applyBootRestartLocked(String bid, long ep) {
        CURRENT_BOOT_ID = bid;
        GATEWAY_ENGINE_EPOCH.set(ep);
        long next = SERVER_EPOCH.updateAndGet(cur -> Math.max(cur + 1L, ep));
        LAST_BOOT_RESTART_EPOCH.set(next);
    }

    /** 同步 SSE hello 的 bootId 与 engineEpoch：整进程重启推进重启代次；同 boot 递增保持兼容且不误杀 live 分片。 */
    public static boolean syncGatewayHello(String bootId, long engineEpoch) {
        String bid = bootId == null ? "" : bootId.trim();
        long ep = Math.max(0L, engineEpoch);
        synchronized (EPOCH_LOCK) {
            boolean bootChanged = !CURRENT_BOOT_ID.isEmpty() && !bid.isEmpty() && !bid.equals(CURRENT_BOOT_ID);
            long prevGw = GATEWAY_ENGINE_EPOCH.get();
            if (bootChanged) {
                applyBootRestartLocked(bid, ep);
                return true;
            }
            if (CURRENT_BOOT_ID.isEmpty() && !bid.isEmpty()) CURRENT_BOOT_ID = bid;
            if (prevGw > 0L && ep > prevGw) {
                GATEWAY_ENGINE_EPOCH.set(ep);
                SERVER_EPOCH.updateAndGet(cur -> Math.max(cur + 1L, ep));
                return true;
            }
            if (prevGw <= 0L && ep > 0L) {
                GATEWAY_ENGINE_EPOCH.set(ep);
                SERVER_EPOCH.updateAndGet(cur -> Math.max(cur, ep));
            }
            return false;
        }
    }

    /** 同步 SSE state / trim-memory 的权威状态：仅 bootId 变更才递增重启代次；同 boot 仅推进 GATEWAY_ENGINE_EPOCH。 */
    public static boolean syncGatewayState(String bootId, long engineEpoch) {
        String bid = bootId == null ? "" : bootId.trim();
        long ep = Math.max(0L, engineEpoch);
        synchronized (EPOCH_LOCK) {
            boolean bootChanged = !CURRENT_BOOT_ID.isEmpty() && !bid.isEmpty() && !bid.equals(CURRENT_BOOT_ID);
            if (bootChanged) {
                applyBootRestartLocked(bid, ep);
                return true;
            }
            if (CURRENT_BOOT_ID.isEmpty() && !bid.isEmpty()) CURRENT_BOOT_ID = bid;
            long prevGw = GATEWAY_ENGINE_EPOCH.get();
            if (ep > prevGw) {
                GATEWAY_ENGINE_EPOCH.set(ep);
                return prevGw > 0L;
            }
            return false;
        }
    }

    public static void setServerEpochForTest(long epoch) {
        synchronized (EPOCH_LOCK) {
            long safe = Math.max(1L, epoch);
            SERVER_EPOCH.set(safe);
            LAST_BOOT_RESTART_EPOCH.set(safe);
            GATEWAY_ENGINE_EPOCH.set(0L);
            CURRENT_BOOT_ID = "";
            PERM_EPOCH_TRACKS.clear();
        }
    }

    /** 评估快捷/批量放行目标 PendingPermInfo 是否有效，并记录其真实网关 wireEpoch。 */
    public static PermEpochResolution evaluatePendingPerm(LiveStatusModels.PendingPermInfo live) {
        if (live == null) return new PermEpochResolution(true, 0L, 0L);
        return resolvePermEpoch(live.id(), live.bootId(), live.serverEpoch(), true, currentServerEpoch());
    }

    private static PermEpochResolution resolvePermEpoch(
        String permId, String permBootId, long rawWireEpoch, boolean isLive, long defaultEpoch
    ) {
        String pid = permId == null ? "" : permId.trim();
        String pBoot = permBootId == null ? "" : permBootId.trim();
        long wire = Math.max(0L, rawWireEpoch);
        synchronized (EPOCH_LOCK) {
            long curLocal = SERVER_EPOCH.get();
            long curGw = GATEWAY_ENGINE_EPOCH.get();
            String curBoot = CURRENT_BOOT_ID;
            long lastRestart = LAST_BOOT_RESTART_EPOCH.get();
            PermEpochTrack prev = pid.isEmpty() ? null : PERM_EPOCH_TRACKS.get(pid);

            if (curGw <= 0L && curBoot.isEmpty()) {
                if (wire > 0L) {
                    if (!pid.isEmpty()) {
                        long seen = prev != null ? prev.firstSeenLocalEpoch() : wire;
                        PERM_EPOCH_TRACKS.put(pid, new PermEpochTrack(seen, pBoot, wire));
                    }
                    return new PermEpochResolution(wire != curLocal, wire, wire);
                }
                if (prev != null) {
                    return new PermEpochResolution(
                        prev.firstSeenLocalEpoch() != curLocal,
                        prev.firstSeenLocalEpoch(),
                        prev.wireEpoch() > 0L ? prev.wireEpoch() : prev.firstSeenLocalEpoch()
                    );
                }
                long pinned = defaultEpoch > 0L ? defaultEpoch : curLocal;
                if (!pid.isEmpty()) PERM_EPOCH_TRACKS.put(pid, new PermEpochTrack(pinned, pBoot, pinned));
                return new PermEpochResolution(pinned != curLocal, pinned, pinned);
            }

            if (!curBoot.isEmpty() && !pBoot.isEmpty() && !pBoot.equals(curBoot)) {
                if (prev == null && !pid.isEmpty()) {
                    PERM_EPOCH_TRACKS.put(pid, new PermEpochTrack(Math.max(0L, lastRestart - 1L), pBoot, wire));
                }
                long staleLocal = (wire > 0L && wire != curLocal) ? wire : 0L;
                return new PermEpochResolution(true, staleLocal, wire);
            }
            if (prev != null && pBoot.isEmpty()) {
                boolean prevOldBoot = !curBoot.isEmpty() && !prev.bootId().isEmpty() && !prev.bootId().equals(curBoot);
                if (prevOldBoot || prev.firstSeenLocalEpoch() < lastRestart) {
                    long staleLocal = prev.firstSeenLocalEpoch() != curLocal ? prev.firstSeenLocalEpoch() : 0L;
                    return new PermEpochResolution(true, staleLocal, prev.wireEpoch());
                }
            }

            String effBoot = !pBoot.isEmpty() ? pBoot : curBoot;
            boolean prevSameBoot = prev != null && prev.firstSeenLocalEpoch() >= lastRestart
                && (curBoot.isEmpty() || prev.bootId().isEmpty() || prev.bootId().equals(curBoot));

            if (isLive) {
                long effWire = wire > 0L ? wire
                    : (prev != null && prev.wireEpoch() > 0L ? prev.wireEpoch() : (curGw > 0L ? curGw : curLocal));
                long seen = prevSameBoot ? prev.firstSeenLocalEpoch() : curLocal;
                if (!pid.isEmpty()) PERM_EPOCH_TRACKS.put(pid, new PermEpochTrack(seen, effBoot, effWire));
                return new PermEpochResolution(false, curLocal, effWire);
            }

            if (wire > 0L) {
                if (curGw > 0L && wire < curGw) {
                    if (prev == null && !pid.isEmpty()) {
                        PERM_EPOCH_TRACKS.put(pid, new PermEpochTrack(curLocal, effBoot, wire));
                    }
                    long staleLocal = wire != curLocal ? wire : 0L;
                    return new PermEpochResolution(true, staleLocal, wire);
                }
                long seen = prevSameBoot ? prev.firstSeenLocalEpoch() : curLocal;
                if (!pid.isEmpty()) PERM_EPOCH_TRACKS.put(pid, new PermEpochTrack(seen, effBoot, wire));
                return new PermEpochResolution(false, curLocal, wire);
            }

            if (prev != null) {
                long effWire = prev.wireEpoch() > 0L ? prev.wireEpoch()
                    : (curGw > 0L ? curGw : prev.firstSeenLocalEpoch());
                return new PermEpochResolution(prev.firstSeenLocalEpoch() != curLocal, prev.firstSeenLocalEpoch(), effWire);
            }
            long pinned = defaultEpoch > 0L ? defaultEpoch : curLocal;
            long effWire = curGw > 0L ? curGw : pinned;
            if (!pid.isEmpty()) PERM_EPOCH_TRACKS.put(pid, new PermEpochTrack(pinned, effBoot, effWire));
            return new PermEpochResolution(pinned != curLocal, pinned, effWire);
        }
    }

    public static boolean shouldUseCodexForm(PermCardBlock block) {
        return NativeTheme.isCodex() && block != null && !block.resolved();
    }

    public static PromptKind detectPromptKind(String toolName, Map<String, Object> input) {
        String base = PermCardStateHelper.normalizeBaseTool(toolName);
        if ("item/tool/requestUserInput".equals(base) || "requestUserInput".equalsIgnoreCase(base)
            || "AskUserQuestion".equals(base) || "ask_question".equals(base)) {
            return PromptKind.USER_INPUT;
        }
        if ("mcpServer/elicitation/request".equals(base) || "elicitation".equalsIgnoreCase(base)) {
            return PromptKind.ELICITATION;
        }
        if (input != null && !input.isEmpty()) {
            if (input.get("requestedSchema") instanceof Map<?, ?>) return PromptKind.ELICITATION;
            if (input.get("questions") instanceof List<?> q && !q.isEmpty()) return PromptKind.USER_INPUT;
        }
        return PromptKind.APPROVAL;
    }

    public static boolean isApplyPatchTool(String toolName) {
        String lower = PermCardStateHelper.normalizeBaseTool(toolName).toLowerCase(Locale.ROOT);
        return "applypatch".equals(lower) || "apply_patch".equals(lower)
            || "item/filechange/requestapproval".equals(lower) || "filechange".equals(lower);
    }

    public static Map<String, Object> parseInputPayload(PermCardBlock block, LiveStatusModels.PendingPermInfo live) {
        Map<String, Object> parsed = tryParseJsonObj(live != null ? live.detail() : "");
        return !parsed.isEmpty() ? parsed : tryParseJsonObj(block != null ? block.detail() : "");
    }

    /** 将待确认权限块组装为 Codex 审批与 Elicitation 卡片模型。 */
    public static ApprovalElicitationCard buildCard(
        PermCardBlock block, LiveStatusModels.PendingPermInfo live, long defaultEpoch
    ) {
        return buildCard(block, live, defaultEpoch, ApprovalLifecycle.PENDING);
    }

    private static ApprovalElicitationCard buildCard(
        PermCardBlock block, LiveStatusModels.PendingPermInfo live, long defaultEpoch, ApprovalLifecycle lifecycle
    ) {
        String permId = block != null ? block.permId() : (live != null ? live.id() : "");
        String rawDetail = (live != null && !live.detail().isEmpty()) ? live.detail()
            : (block != null ? block.detail() : "");
        Map<String, Object> m = parseInputPayload(block, live);
        String toolName = resolveToolName(block, live);
        String baseTool = PermCardStateHelper.normalizeBaseTool(toolName);
        PromptKind kind = detectPromptKind(toolName, m);

        String permBootId = (live != null && !live.bootId().isEmpty()) ? live.bootId() : "";
        if (permBootId.isEmpty() && block != null && !block.bootId().isEmpty()) permBootId = block.bootId();
        if (permBootId.isEmpty()) permBootId = MiniJson.str(m, "bootId", "");
        long rawWireEpoch = (live != null && live.serverEpoch() > 0L) ? live.serverEpoch() : 0L;
        if (rawWireEpoch <= 0L && block != null && block.serverEpoch() > 0L) rawWireEpoch = block.serverEpoch();
        if (rawWireEpoch <= 0L) rawWireEpoch = MiniJson.numLong(m, "serverEpoch", MiniJson.numLong(m, "server_epoch", 0L));
        PermEpochResolution epochRes = resolvePermEpoch(permId, permBootId, rawWireEpoch, live != null, defaultEpoch);
        long reqEpoch = epochRes.localEpoch();
        ApprovalLifecycle effectiveLifecycle = epochRes.expired() ? ApprovalLifecycle.EXPIRED_BY_RESTART : lifecycle;

        String title = PermCodexPayloadCodec.resolveMcpApprovalTitle(baseTool, m);
        if (title.isEmpty()) title = MiniJson.str(m, "title", "").trim();
        if (title.isEmpty()) {
            String blkTool = block != null ? block.toolName() : "";
            String rawTitle = !blkTool.isEmpty() ? blkTool : toolName;
            title = !rawTitle.isEmpty() ? PermCardStateHelper.displayToolName(rawTitle) : NativeTheme.t("审批请求");
        }
        String command = PermCardStateHelper.firstStr(m, "command", "CommandLine", "cmd");
        String cwd = (live != null && !live.cwd().isEmpty()) ? live.cwd() : "";
        if (cwd.isEmpty() && block != null && !block.cwd().isEmpty()) cwd = block.cwd();
        if (cwd.isEmpty()) cwd = PermCardStateHelper.firstStr(m, "cwd", "dir", "workingDirectory");

        List<String> highRisk = new ArrayList<>();
        boolean hasMapGuard = PermCodexPayloadCodec.collectGuardAndRiskTokens(m, live, highRisk);
        boolean hasLiveGuard = live != null && live.hasGuard();
        String subtitle = buildSubtitle(baseTool, m, block, live, command, hasLiveGuard || hasMapGuard || !highRisk.isEmpty());

        FileDiffPreview diff = buildDiffPreview(toolName, m, live);
        List<ElicitationField> fields = buildFields(m, live);
        boolean missingDiff = MiniJson.bool(m, "missingDiff", false) || (diff != null && !diff.available());
        boolean isPermRequestApproval = "item/permissions/requestApproval".equals(baseTool);
        boolean noSessionGrant = (live != null && (!live.hasAlways() || live.suggestions().isEmpty()))
            || (block != null && Boolean.FALSE.equals(block.hasAlways()))
            || (m.containsKey("hasAlways") && !MiniJson.bool(m, "hasAlways", true))
            || isPermRequestApproval;
        boolean humanCheckpoint = (live != null && live.isHumanCheckpoint())
            || (block != null && block.isHumanCheckpoint())
            || isPermRequestApproval
            || MiniJson.bool(
                m, "humanCheckpoint",
                MiniJson.bool(m, "isHumanCheckpoint", MiniJson.bool(m, "requiredHumanApproval", false))
            )
            || hasLiveGuard || hasMapGuard || missingDiff
            || kind == PromptKind.USER_INPUT || kind == PromptKind.ELICITATION;
        boolean sessionGrantAllowed = !humanCheckpoint && !noSessionGrant;

        if (command.isEmpty() && diff == null && fields.isEmpty()) {
            command = PermCodexPayloadCodec.formatApprovalBody(baseTool, rawDetail, m, subtitle);
        }

        return new ApprovalElicitationCard(
            permId, reqEpoch, effectiveLifecycle, title, subtitle, command, cwd,
            humanCheckpoint, highRisk, diff, fields, sessionGrantAllowed
        );
    }

    /** 构造批准操作的网关标准回传字段（behavior/always + 兼容 decision + serverEpoch）。 */
    public static Map<String, Object> buildApproveFields(Map<String, String> answers, boolean forSession, long serverEpoch) {
        return buildApproveFields("", null, Map.of(), answers, forSession, serverEpoch);
    }

    /** 构造按工具类型对齐网关契约的批准回传字段（普通审批 / requestUserInput / MCP Elicitation）。 */
    public static Map<String, Object> buildApproveFields(
        String toolName, ApprovalElicitationCard card, Map<String, Object> rawInput,
        Map<String, String> answers, boolean forSession, long serverEpoch
    ) {
        PromptKind kind = detectPromptKind(toolName, rawInput);
        long effectiveEpoch = resolveSubmitEpoch(serverEpoch, card);
        boolean missingDiff = card != null && card.diffPreview() != null && !card.diffPreview().available();
        boolean checkpoint = card != null && card.humanCheckpoint();
        boolean allowSession = card == null ? !checkpoint : card.sessionGrantAllowed();
        boolean effectiveAlways = forSession && !missingDiff && !checkpoint && allowSession && kind == PromptKind.APPROVAL;

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("behavior", "allow");
        fields.put("always", effectiveAlways);
        fields.put("decision", effectiveAlways ? "allow_always" : "allow");
        if (kind == PromptKind.USER_INPUT) {
            fields.put("answers", PermCodexPayloadCodec.serializeUserInputAnswers(card, answers));
        } else if (kind == PromptKind.ELICITATION) {
            fields.put("action", "accept");
            fields.put("content", PermCodexPayloadCodec.serializeElicitationContent(card, answers));
        } else if (answers != null && !answers.isEmpty()) {
            fields.put("answers", new LinkedHashMap<>(answers));
        }
        fields.put("serverEpoch", effectiveEpoch);
        return fields;
    }

    /** 构造拒绝操作的网关标准回传字段。 */
    public static Map<String, Object> buildDeclineFields(long serverEpoch) {
        return buildDeclineFields("", Map.of(), serverEpoch);
    }

    /** 构造按工具类型对齐网关契约的拒绝回传字段（MCP Elicitation 附带 action: decline）。 */
    public static Map<String, Object> buildDeclineFields(String toolName, Map<String, Object> rawInput, long serverEpoch) {
        PromptKind kind = detectPromptKind(toolName, rawInput);
        long effectiveEpoch = serverEpoch > 0L ? serverEpoch : currentServerEpoch();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("behavior", "deny");
        fields.put("always", false);
        fields.put("decision", "deny");
        if (kind == PromptKind.ELICITATION) fields.put("action", "decline");
        fields.put("serverEpoch", effectiveEpoch);
        return fields;
    }

    /** 计算 Codex 审批表单渲染缓存键（含世代、元数据与主题态，切深浅色/换肤必失效）。 */
    public static String buildFormRenderKey(
        PermCardBlock block, LiveStatusModels.PendingPermInfo live, String stateRenderKey
    ) {
        String metaBoot = (live != null && !live.bootId().isEmpty()) ? live.bootId() : block.bootId();
        long metaEpoch = (live != null && live.serverEpoch() > 0L) ? live.serverEpoch() : block.serverEpoch();
        boolean metaAlways = (live == null || (live.hasAlways() && !live.suggestions().isEmpty())) && !Boolean.FALSE.equals(block.hasAlways());
        boolean metaCp = (live != null && live.isHumanCheckpoint()) || block.isHumanCheckpoint();
        String metaCwd = (live != null && !live.cwd().isEmpty()) ? live.cwd() : block.cwd();
        String metaReason = (live != null && !live.reason().isEmpty()) ? live.reason() : block.reason();
        return "codex|" + currentServerEpoch() + "|" + gatewayEngineEpoch() + "|" + currentBootId() + "|" + metaBoot
            + "|" + metaEpoch + "|" + metaAlways + "|" + metaCp + "|" + metaCwd + "|" + metaReason + "|"
            + (stateRenderKey == null ? "" : stateRenderKey);
    }

    /** 绑定 Codex 表单控件并将批准/拒绝/敏感窗体变更转回 PermCardBinder 动作通道。 */
    public static String bindForm(
        PermElicitationFormView codexForm, PermCardBlock block, LiveStatusModels.PendingPermInfo live,
        boolean submitting, NativeTheme theme, String lastRenderKey,
        java.util.function.Consumer<Map<String, Object>> onDispatchFields,
        java.util.function.Consumer<Boolean> onSensitiveChanged
    ) {
        long epoch = currentServerEpoch();
        String key = buildFormRenderKey(block, live, PermCardStateHelper.buildRenderKey(block, live, false, submitting, theme));
        if (key.equals(lastRenderKey)) return lastRenderKey;
        Map<String, Object> rawInput = parseInputPayload(block, live);
        String toolName = resolveToolName(block, live);
        ApprovalElicitationCard model = buildCard(block, live, epoch, submitting ? ApprovalLifecycle.SUBMITTING : ApprovalLifecycle.PENDING);
        codexForm.setActionListener(new PermElicitationFormView.ActionListener() {
            @Override public void onApprove(String requestId, Map<String, String> answers, boolean forSession) {
                if (onDispatchFields != null) onDispatchFields.accept(buildApproveFields(toolName, model, rawInput, answers, forSession, model.serverEpoch()));
            }
            @Override public void onDecline(String requestId) {
                if (onDispatchFields != null) onDispatchFields.accept(buildDeclineFields(toolName, rawInput, model.serverEpoch()));
            }
            @Override public void onSensitiveFormChanged(boolean containsSensitive) {
                if (onSensitiveChanged != null) onSensitiveChanged.accept(containsSensitive);
            }
        });
        codexForm.bind(model, epoch, theme, buildPresentationOverrides(PermCardStateHelper.normalizeBaseTool(toolName), live, rawInput, model.humanCheckpoint()));
        return key;
    }

    /** 将已绑定的 Codex 审批表单即时切换为 SUBMITTING 态，等待响应期间禁用按钮与输入框。 */
    public static boolean markFormSubmitting(PermElicitationFormView codexForm, NativeTheme theme) {
        if (codexForm == null) return false;
        ApprovalElicitationCard cur = codexForm.boundCard();
        if (cur == null) return false;
        if (cur.lifecycle() == ApprovalLifecycle.SUBMITTING) return true;
        ApprovalElicitationCard next = new ApprovalElicitationCard(
            cur.requestId(), cur.serverEpoch(), ApprovalLifecycle.SUBMITTING,
            cur.title(), cur.subtitle(), cur.command(), cur.cwd(),
            cur.humanCheckpoint(), cur.highRiskTokens(), cur.diffPreview(), cur.fields(),
            cur.sessionGrantAllowed()
        );
        codexForm.bind(next, currentServerEpoch(), theme, codexForm.presentationOverrides());
        return true;
    }

    public static PermElicitationFormView.PresentationOverrides buildPresentationOverrides(
        String baseTool, LiveStatusModels.PendingPermInfo live, Map<String, Object> m
    ) { return PermCodexPayloadCodec.buildPresentationOverrides(baseTool, live, m); }
    public static PermElicitationFormView.PresentationOverrides buildPresentationOverrides(
        String baseTool, LiveStatusModels.PendingPermInfo live, Map<String, Object> m, boolean humanCheckpoint
    ) { return PermCodexPayloadCodec.buildPresentationOverrides(baseTool, live, m, humanCheckpoint); }
    public static String formatApprovalBody(String baseTool, String rawDetail, Map<String, Object> m) { return PermCodexPayloadCodec.formatApprovalBody(baseTool, rawDetail, m, ""); }
    public static FileDiffPreview buildDiffPreview(String toolName, Map<String, Object> m, LiveStatusModels.PendingPermInfo live) { return PermCodexPayloadCodec.buildDiffPreview(toolName, m, live); }
    public static List<ElicitationField> buildFields(Map<String, Object> m, LiveStatusModels.PendingPermInfo live) { return PermCodexPayloadCodec.buildFields(m, live); }

    private static String buildSubtitle(
        String baseTool, Map<String, Object> m, PermCardBlock block, LiveStatusModels.PendingPermInfo live,
        String command, boolean hasGuardBanner
    ) {
        String warning = MiniJson.str(m, "warning", "").trim();
        String sub = (live != null && !live.reason().isEmpty()) ? live.reason().trim() : "";
        if (sub.isEmpty() && block != null && !block.reason().isEmpty()) sub = block.reason().trim();
        if (sub.isEmpty()) sub = PermCardStateHelper.firstStr(m, "subtitle", "message", "reason").trim();
        if (sub.isEmpty() && block != null && !block.summary().isEmpty()) sub = PermCardStateHelper.formatResolvedArg(baseTool, block.summary(), "");
        sub = PermCodexPayloadCodec.sanitizeCommandSubtitle(sub, command, hasGuardBanner);
        if (warning.isEmpty()) return sub;
        if (sub.isEmpty() || sub.contains(warning)) return sub.isEmpty() ? warning : sub;
        return warning + "\n" + sub;
    }

    private static String resolveToolName(PermCardBlock block, LiveStatusModels.PendingPermInfo live) {
        if (live != null && !live.baseTool().isEmpty()) return live.baseTool();
        if (live != null && !live.tool().isEmpty()) return live.tool();
        return block == null ? "" : block.toolName();
    }

    private static long resolveSubmitEpoch(long serverEpoch, ApprovalElicitationCard card) {
        if (card != null && card.lifecycle() == ApprovalLifecycle.EXPIRED_BY_RESTART) return 0L;
        if (serverEpoch > 0L) return serverEpoch;
        if (card != null && card.serverEpoch() > 0L) return card.serverEpoch();
        return currentServerEpoch();
    }

    private static Map<String, Object> tryParseJsonObj(String raw) {
        if (raw == null) return Map.of();
        String trimmed = raw.trim();
        if (!trimmed.startsWith("{")) return Map.of();
        try {
            return MiniJson.asObj(MiniJson.parse(trimmed));
        } catch (RuntimeException ignored) {
            /* 非 JSON 或截断负载时退回纯文本展示 */
            return Map.of();
        }
    }
}
