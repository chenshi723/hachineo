package ha.chi.neo.ui.model;

/**
 * 侧栏会话列表 SSE 刷新决策追踪器（纯 JVM）：
 * - 区分初次/切会话全量重放（hello resume=false .. sync）与断线续传补发（hello resume=true .. sync）；
 * - 重放期间抑制逐条冗余刷新：resume=true 攒批在 sync 收口刷新一次，resume=false 忽略 run.log 重放（若 boot 变化说明网关重启，在 sync 补刷一次）；
 * - 实时流中对 session_created / session_gone / session_meta / sessions_changed / run_end 立即刷新，
 *   对恢复已有会话的 run_start（sessionId 非空）做延迟合并刷新，避免打在落盘前或与紧随的 run_end 重复请求。
 */
public final class DrawerRefreshTracker {
    public enum Action { NONE, IMMEDIATE, DELAYED }

    private boolean replaying;
    private boolean replayResume;
    private boolean pendingOnSync;
    private String lastBoot = "";
    private String lastDelayedRunId = "";

    public Action onEvent(NativeStreamEvent ev) {
        if (ev == null) return Action.NONE;
        if (ev instanceof NativeStreamEvent.Hello h) {
            replaying = true;
            replayResume = h.resume();
            boolean bootChanged = !lastBoot.isEmpty() && !h.boot().isEmpty() && !lastBoot.equals(h.boot());
            if (!h.boot().isEmpty()) lastBoot = h.boot();
            if (bootChanged) pendingOnSync = true;
            return Action.NONE;
        }
        if (ev instanceof NativeStreamEvent.Sync) {
            replaying = false;
            replayResume = false;
            if (pendingOnSync) {
                pendingOnSync = false;
                return Action.IMMEDIATE;
            }
            return Action.NONE;
        }

        if (ev instanceof NativeStreamEvent.SessionMeta
            || ev instanceof NativeStreamEvent.SessionsChanged
            || ev instanceof NativeStreamEvent.SessionGone) {
            if (replaying) {
                pendingOnSync = true;
                return Action.NONE;
            }
            return Action.IMMEDIATE;
        }

        if (ev instanceof NativeStreamEvent.SessionCreated) {
            if (replaying) {
                if (replayResume) pendingOnSync = true;
                return Action.NONE;
            }
            return Action.IMMEDIATE;
        }

        if (ev instanceof NativeStreamEvent.RunLifecycle rl) {
            if ("run_start".equals(rl.kind())) {
                if (rl.sessionId().isEmpty()) return Action.NONE;
                if (replaying) {
                    if (replayResume) pendingOnSync = true;
                    return Action.NONE;
                }
                if (!rl.runId().isEmpty() && rl.runId().equals(lastDelayedRunId)) {
                    return Action.NONE;
                }
                if (!rl.runId().isEmpty()) lastDelayedRunId = rl.runId();
                return Action.DELAYED;
            }
            if (!rl.runId().isEmpty() && rl.runId().equals(lastDelayedRunId)) {
                lastDelayedRunId = "";
            }
            if (replaying) {
                if (replayResume) pendingOnSync = true;
                return Action.NONE;
            }
            return Action.IMMEDIATE;
        }
        return Action.NONE;
    }
}
