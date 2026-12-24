package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.CodexSessionGuard;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.PermCodexBridgeHelper;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ui/shell 层的 Codnexture 运行时安全守卫（纯叶子协作者，零回引 ui/shell 其余类）：
 * 1) 仅在网关 SSE Hello 的真实 bootId 变化或 engineEpoch 递增时推进 serverEpoch，普通重连绝不误杀活跃审批（RED-NEW-11 / #42622）；
 * 2) 校验审批回传 serverEpoch 并对齐网关引擎纪元，同时按真实会话 engine 与历史前缀拦截跨引擎会话；
 * 3) 引用计数联动 NativeHostBridge / SensitiveWindowGuard（FLAG_SECURE）保护含敏感字段的审批表单（C4-P2-02）。
 */
public final class CodexShellGuard {
    /** 敏感窗体操作抽象（生产调用 NativeHostBridge，单测可直接注入桩实现验证 0->1 / 1->0 计数）。 */
    public interface SensitiveWindowOps {
        void acquire();
        void release();
        void clear();
    }

    private static final Set<String> DEFAULT_SENSITIVE_BLOCKS = new HashSet<>();

    private CodexShellGuard() {}

    public static long currentServerEpoch() {
        return PermCodexBridgeHelper.currentServerEpoch();
    }

    public static void resetStreamStateForTest() {
        synchronized (DEFAULT_SENSITIVE_BLOCKS) {
            DEFAULT_SENSITIVE_BLOCKS.clear();
        }
        PermCodexBridgeHelper.setServerEpochForTest(1L);
    }

    /** 处理 SSE hello 帧：仅在 bootId 切换或 engineEpoch 严格递增时推进审批纪元。 */
    public static boolean onStreamHello(String bootId, long engineEpoch, boolean isResume) {
        return onStreamHelloForEngine(NativeHostBridge.isCodex(), bootId, engineEpoch, isResume);
    }

    /** 可测试引擎显式版本：返回 true 表示检测到真实重启并已推进审批纪元。 */
    public static boolean onStreamHelloForEngine(
        boolean isCodex, String bootId, long engineEpoch, boolean isResume
    ) {
        if (!isCodex) return false;
        return PermCodexBridgeHelper.syncGatewayHello(bootId, engineEpoch);
    }

    /** 处理 SSE state / trim-memory 权威状态：同 boot 不误杀并发存活分片，仅 bootId 变更递增重启代次。 */
    public static boolean onStreamState(String bootId, long engineEpoch) {
        return onStreamStateForEngine(NativeHostBridge.isCodex(), bootId, engineEpoch);
    }

    /** 可测试引擎显式版本：返回 true 表示 bootId 切换或网关 engineEpoch 递增需刷新交互块。 */
    public static boolean onStreamStateForEngine(boolean isCodex, String bootId, long engineEpoch) {
        if (!isCodex) return false;
        return PermCodexBridgeHelper.syncGatewayState(bootId, engineEpoch);
    }

    /** 切换敏感表单块状态并按 0->1 / 1->0 严格联动 FLAG_SECURE。 */
    public static int handleSensitiveBlockToggle(
        Set<String> activeBlocks, String blockId, boolean sensitive, SensitiveWindowOps ops
    ) {
        if (activeBlocks == null) return 0;
        String id = (blockId == null || blockId.isEmpty()) ? "__default__" : blockId;
        boolean wasEmpty = activeBlocks.isEmpty();
        if (sensitive) {
            activeBlocks.add(id);
            if (wasEmpty && !activeBlocks.isEmpty() && ops != null) ops.acquire();
        } else {
            activeBlocks.remove(id);
            if (!wasEmpty && activeBlocks.isEmpty() && ops != null) ops.release();
        }
        return activeBlocks.size();
    }

    public static int handleSensitiveBlockToggle(
        Context ctx, Set<String> activeBlocks, String blockId, boolean sensitive
    ) {
        return handleSensitiveBlockToggle(activeBlocks, blockId, sensitive, opsFor(ctx));
    }

    public static int handleSensitiveBlockToggle(Context ctx, String blockId, boolean sensitive) {
        synchronized (DEFAULT_SENSITIVE_BLOCKS) {
            return handleSensitiveBlockToggle(DEFAULT_SENSITIVE_BLOCKS, blockId, sensitive, opsFor(ctx));
        }
    }

    static void handleSensitiveBlockToggle(Activity act, Set<String> activeBlocks, String blockId, String payload) {
        boolean on = "1".equals(payload) || "true".equalsIgnoreCase(payload);
        handleSensitiveBlockToggle(act, activeBlocks, blockId, on);
    }

    /** 离开会话/卸载表单时清空敏感块集合并释放已申请的 FLAG_SECURE 引用。 */
    public static void clearSensitiveBlocks(Set<String> activeBlocks, SensitiveWindowOps ops) {
        boolean hadActive = activeBlocks != null && !activeBlocks.isEmpty();
        if (activeBlocks != null) activeBlocks.clear();
        if (hadActive && ops != null) ops.release();
    }

    public static void clearSensitiveBlocks(Context ctx, Set<String> activeBlocks) {
        clearSensitiveBlocks(activeBlocks, opsFor(ctx));
    }

    public static void clearSensitiveBlocks(Context ctx) {
        synchronized (DEFAULT_SENSITIVE_BLOCKS) {
            clearSensitiveBlocks(DEFAULT_SENSITIVE_BLOCKS, opsFor(ctx));
        }
    }

    /** 销毁 Activity 时的兜底全量释放，确保零 FLAG_SECURE 锁泄漏。 */
    static void releaseAllSensitiveBlocks(Activity act, Set<String> activeBlocks) {
        clearSensitiveBlocks(act, activeBlocks);
        if (act != null) NativeHostBridge.clearSensitiveWindow(act);
    }

    public static CodexSessionGuard.GuardVerdict verifyPermEpoch(Map<String, Object> fields) {
        return verifyPermEpochForEngine(NativeHostBridge.isCodex(), fields, "");
    }

    public static CodexSessionGuard.GuardVerdict verifyPermEpoch(Map<String, Object> fields, String permId) {
        return verifyPermEpochForEngine(NativeHostBridge.isCodex(), fields, permId);
    }

    public static CodexSessionGuard.GuardVerdict verifyPermEpochForEngine(
        boolean isCodex, Map<String, Object> fields
    ) {
        return verifyPermEpochForEngine(isCodex, fields, "");
    }

    public static CodexSessionGuard.GuardVerdict verifyPermEpochForEngine(
        boolean isCodex, Map<String, Object> fields, String permId
    ) {
        if (!isCodex || fields == null || !fields.containsKey("serverEpoch")) {
            return CodexSessionGuard.GuardVerdict.allow("");
        }
        long reqEpoch = MiniJson.numLong(fields, "serverEpoch", 0L);
        CodexSessionGuard.GuardVerdict verdict = CodexSessionGuard.checkApprovalEpoch(
            reqEpoch, PermCodexBridgeHelper.currentServerEpoch()
        );
        if (!verdict.allowed()) return verdict;
        if (PermCodexBridgeHelper.isPermIdExpiredByBootRestart(permId)) {
            return CodexSessionGuard.GuardVerdict.block(
                CodexSessionGuard.BlockReason.APPROVAL_EXPIRED_BY_RESTART,
                "Approval request expired after gateway boot restart (" + permId + ")."
            );
        }
        return verdict;
    }

    /** 将通过本地代际校验的提交字段与网关当前真实 engineEpoch 对齐（兼容单参旧签名）。 */
    public static Map<String, Object> prepareWirePermFields(Map<String, Object> fields) {
        return PermCodexBridgeHelper.prepareWirePermFields(fields, "");
    }

    /** 将通过本地代际校验的提交字段对齐到该 permId 对应的真实网关 serverEpoch。 */
    public static Map<String, Object> prepareWirePermFields(Map<String, Object> fields, String permId) {
        return PermCodexBridgeHelper.prepareWirePermFields(fields, permId);
    }

    /** 按真实会话 engine 字段与旧前缀双轨校验跨引擎只读权限（C1-20）。 */
    public static CodexSessionGuard.GuardVerdict checkSessionAccess(
        String sessionId, String sessionEngine, CodexSessionGuard.EngineKind activeEngine
    ) {
        String sid = sessionId == null ? "" : sessionId.trim();
        if (sid.isEmpty()) return CodexSessionGuard.GuardVerdict.allow("");
        CodexSessionGuard.EngineKind active = activeEngine == null
            ? CodexSessionGuard.EngineKind.UNKNOWN
            : activeEngine;
        if (active == CodexSessionGuard.EngineKind.UNKNOWN) {
            return CodexSessionGuard.GuardVerdict.allow(sid);
        }
        CodexSessionGuard.EngineKind sessionKind = CodexSessionGuard.EngineKind.fromWire(sessionEngine);
        if (sessionKind == CodexSessionGuard.EngineKind.UNKNOWN) {
            if (sid.startsWith("agy:") || sid.startsWith("legacy_v1:")) {
                sessionKind = CodexSessionGuard.EngineKind.AGY;
            } else if (sid.startsWith("codex:")) {
                sessionKind = CodexSessionGuard.EngineKind.CODEX;
            }
        }
        if (sessionKind == CodexSessionGuard.EngineKind.UNKNOWN || sessionKind == active) {
            return CodexSessionGuard.GuardVerdict.allow(sid);
        }
        CodexSessionGuard.SessionMeta meta = new CodexSessionGuard.SessionMeta(sid, sessionKind, "", true, sid);
        return CodexSessionGuard.checkResumeInEngine(meta, active);
    }

    public static CodexSessionGuard.GuardVerdict checkSessionAccess(String sessionId, String sessionEngine) {
        CodexSessionGuard.EngineKind active = CodexSessionGuard.EngineKind.fromWire(NativeHostBridge.appEngine());
        if (active == CodexSessionGuard.EngineKind.UNKNOWN) {
            active = NativeHostBridge.isCodex()
                ? CodexSessionGuard.EngineKind.CODEX
                : CodexSessionGuard.EngineKind.AGY;
        }
        return checkSessionAccess(sessionId, sessionEngine, active);
    }

    public static CodexSessionGuard.GuardVerdict checkSessionSwitch(SessionSummary summary) {
        if (summary == null) return CodexSessionGuard.GuardVerdict.allow("");
        return checkSessionAccess(summary.id(), summary.engine());
    }

    public static String readOnlyReasonFor(CodexSessionGuard.GuardVerdict verdict) {
        if (verdict == null || verdict.allowed()) return "";
        return NativeTheme.t("该历史会话来自旧引擎，当前仅支持只读查看。");
    }

    public static String findReadOnlyReason(String sessionId, List<SessionSummary> cachedSessions) {
        String sid = sessionId == null ? "" : sessionId.trim();
        if (sid.isEmpty()) return "";
        String engine = "";
        if (cachedSessions != null) {
            for (SessionSummary s : cachedSessions) {
                if (s != null && sid.equals(s.id())) {
                    engine = s.engine();
                    break;
                }
            }
        }
        return readOnlyReasonFor(checkSessionAccess(sid, engine));
    }

    private static SensitiveWindowOps opsFor(Context ctx) {
        if (ctx == null) return null;
        return new SensitiveWindowOps() {
            @Override public void acquire() { NativeHostBridge.acquireSensitiveWindow(ctx); }
            @Override public void release() { NativeHostBridge.releaseSensitiveWindow(ctx); }
            @Override public void clear() { NativeHostBridge.clearSensitiveWindow(ctx); }
        };
    }
}
