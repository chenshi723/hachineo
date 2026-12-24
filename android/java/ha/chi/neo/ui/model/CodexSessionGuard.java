package ha.chi.neo.ui.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Codex 会话跨引擎隔离与审批/回退安全防呆守卫（纯 JVM）：
 * 1) 拒绝旧引擎（AGY）或只读历史会话误调 Codex 写/续跑 RPC；
 * 2) 审批句柄绑定 serverEpoch，进程重启后立即判定失效（#42622）；
 * 3) 回退动作统一强制使用 "thread/revert" + beforeTurnId，硬拒绝已废弃的 "thread/rollback"。
 */
public final class CodexSessionGuard {
    public static final String METHOD_THREAD_RESUME = "thread/resume";
    public static final String METHOD_TURN_START = "turn/start";
    public static final String METHOD_THREAD_COMPACT = "thread/compact/start";
    public static final String METHOD_THREAD_FORK = "thread/fork";
    public static final String METHOD_THREAD_REVERT = "thread/revert";
    public static final String METHOD_TURN_INTERRUPT = "turn/interrupt";
    public static final String DEPRECATED_METHOD_ROLLBACK = "thread/rollback";

    private static final Set<String> CODEX_ONLY_METHODS = Set.of(
        METHOD_THREAD_RESUME,
        METHOD_TURN_START,
        METHOD_THREAD_COMPACT,
        METHOD_THREAD_FORK,
        METHOD_THREAD_REVERT,
        METHOD_TURN_INTERRUPT
    );

    private CodexSessionGuard() {}

    /** 会话所属引擎类型。 */
    public enum EngineKind {
        AGY,
        CODEX,
        UNKNOWN;

        public static EngineKind fromWire(String raw) {
            if (raw == null) return UNKNOWN;
            String s = raw.trim().toLowerCase(Locale.ROOT);
            if ("codex".equals(s) || "codex_app_server".equals(s) || "codnexture".equals(s)) {
                return CODEX;
            }
            if ("agy".equals(s) || "legacy_v1".equals(s) || "hachineo".equals(s) || "antigravity".equals(s)) {
                return AGY;
            }
            return UNKNOWN;
        }
    }

    /** 拦截原因码。 */
    public enum BlockReason {
        NONE,
        ENGINE_MISMATCH,
        READ_ONLY_SESSION,
        MISSING_THREAD_ID,
        DEPRECATED_ROLLBACK_METHOD,
        INVALID_BEFORE_TURN_ID,
        APPROVAL_EXPIRED_BY_RESTART
    }

    /** 本地会话元数据快照。 */
    public record SessionMeta(
        String localId,
        EngineKind engineKind,
        String codexThreadId,
        boolean readOnly,
        String continuedFromLegacyId
    ) {
        public SessionMeta {
            localId = UiBlock.safe(localId).trim();
            engineKind = engineKind == null ? EngineKind.UNKNOWN : engineKind;
            codexThreadId = UiBlock.safe(codexThreadId).trim();
            continuedFromLegacyId = UiBlock.safe(continuedFromLegacyId).trim();
        }
    }

    /** 守卫裁决结果。 */
    public record GuardVerdict(
        boolean allowed,
        String threadId,
        BlockReason reason,
        String message
    ) {
        public GuardVerdict {
            threadId = UiBlock.safe(threadId);
            reason = reason == null ? BlockReason.NONE : reason;
            message = UiBlock.safe(message);
        }

        public static GuardVerdict allow(String threadId) {
            return new GuardVerdict(true, threadId, BlockReason.NONE, "");
        }

        public static GuardVerdict block(BlockReason reason, String message) {
            return new GuardVerdict(false, "", reason, message);
        }
    }

    /** 校验后的 thread/revert 请求载荷（固定方法名 "thread/revert"，参数键固定为 beforeTurnId）。 */
    public record RevertRequest(String method, String threadId, String beforeTurnId) {
        public RevertRequest {
            method = METHOD_THREAD_REVERT;
            threadId = UiBlock.safe(threadId).trim();
            beforeTurnId = UiBlock.safe(beforeTurnId).trim();
            if (threadId.isEmpty()) throw new IllegalArgumentException("threadId must not be blank");
            if (beforeTurnId.isEmpty()) throw new IllegalArgumentException("beforeTurnId must not be blank");
        }

        public Map<String, Object> toParamsMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("threadId", threadId);
            map.put("beforeTurnId", beforeTurnId);
            return Collections.unmodifiableMap(map);
        }
    }

    /** 校验会话是否允许派发指定 RPC 方法。 */
    public static GuardVerdict checkDispatch(SessionMeta session, String rpcMethod) {
        String method = UiBlock.safe(rpcMethod).trim();
        if (DEPRECATED_METHOD_ROLLBACK.equals(method)) {
            return GuardVerdict.block(
                BlockReason.DEPRECATED_ROLLBACK_METHOD,
                "Deprecated method thread/rollback is forbidden; use thread/revert with beforeTurnId."
            );
        }
        if (!CODEX_ONLY_METHODS.contains(method)) {
            return GuardVerdict.allow(session == null ? "" : session.codexThreadId());
        }
        if (session == null || session.engineKind() != EngineKind.CODEX) {
            return GuardVerdict.block(
                BlockReason.ENGINE_MISMATCH,
                "Cross-engine session cannot invoke " + method + "; trigger summary handoff instead."
            );
        }
        if (session.readOnly()) {
            return GuardVerdict.block(
                BlockReason.READ_ONLY_SESSION,
                "Read-only session cannot invoke " + method + "."
            );
        }
        if (session.codexThreadId().isEmpty()) {
            return GuardVerdict.block(
                BlockReason.MISSING_THREAD_ID,
                "Missing codexThreadId for " + method + "."
            );
        }
        return GuardVerdict.allow(session.codexThreadId());
    }

    /** 校验会话是否允许在当前活跃引擎下恢复继续对话（严禁跨引擎恢复）。 */
    public static GuardVerdict checkResumeInEngine(SessionMeta session, EngineKind activeEngine) {
        if (session == null || activeEngine == null || activeEngine == EngineKind.UNKNOWN) {
            return GuardVerdict.block(BlockReason.ENGINE_MISMATCH, "Unknown engine cannot resume session.");
        }
        if (session.engineKind() != activeEngine) {
            return GuardVerdict.block(
                BlockReason.ENGINE_MISMATCH,
                "Session engine " + session.engineKind() + " does not match active engine " + activeEngine + "."
            );
        }
        if (session.readOnly()) {
            return GuardVerdict.block(BlockReason.READ_ONLY_SESSION, "Read-only session cannot be resumed.");
        }
        if (activeEngine == EngineKind.CODEX && session.codexThreadId().isEmpty()) {
            return GuardVerdict.block(BlockReason.MISSING_THREAD_ID, "Missing codexThreadId for resume.");
        }
        return GuardVerdict.allow(session.codexThreadId());
    }

    /** 校验 thread/revert 操作与 beforeTurnId 合法性。 */
    public static GuardVerdict checkRevert(SessionMeta session, String beforeTurnId) {
        GuardVerdict base = checkDispatch(session, METHOD_THREAD_REVERT);
        if (!base.allowed()) return base;
        String turnId = UiBlock.safe(beforeTurnId).trim();
        if (!isValidTurnId(turnId)) {
            return GuardVerdict.block(
                BlockReason.INVALID_BEFORE_TURN_ID,
                "beforeTurnId must be a non-empty identifier without whitespace or control characters."
            );
        }
        return base;
    }

    /** 构造经校验的 thread/revert 请求；不合法时抛 IllegalArgumentException。 */
    public static RevertRequest buildRevertRequest(SessionMeta session, String beforeTurnId) {
        GuardVerdict verdict = checkRevert(session, beforeTurnId);
        if (!verdict.allowed()) {
            throw new IllegalArgumentException(verdict.reason() + ": " + verdict.message());
        }
        return new RevertRequest(METHOD_THREAD_REVERT, verdict.threadId(), beforeTurnId.trim());
    }

    /** 判断审批请求是否因后台进程重启（serverEpoch 变更）而失效（#42622）。 */
    public static boolean isApprovalExpiredByRestart(long requestServerEpoch, long currentServerEpoch) {
        return requestServerEpoch <= 0L || currentServerEpoch <= 0L || requestServerEpoch != currentServerEpoch;
    }

    /** 返回审批请求世代号校验裁决。 */
    public static GuardVerdict checkApprovalEpoch(long requestServerEpoch, long currentServerEpoch) {
        if (isApprovalExpiredByRestart(requestServerEpoch, currentServerEpoch)) {
            return GuardVerdict.block(
                BlockReason.APPROVAL_EXPIRED_BY_RESTART,
                "Approval request expired after backend restart (epoch "
                    + requestServerEpoch + " != " + currentServerEpoch + ")."
            );
        }
        return GuardVerdict.allow("");
    }

    private static boolean isValidTurnId(String id) {
        if (id.isEmpty() || id.length() > 128) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c <= 0x20 || c == 0x7f) return false;
        }
        return true;
    }
}
