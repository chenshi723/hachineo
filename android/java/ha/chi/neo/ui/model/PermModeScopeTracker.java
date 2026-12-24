package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限模式作用域隔离追踪器（#3）：
 * 严格区分全局默认、按 sessionId 生效与按 runId 生效的权限模式，
 * 避免后台会话或非当前运行轮次的 perm_mode 事件污染当前输入框权限显示与全局默认。
 */
public final class PermModeScopeTracker {
    private static final int MAX_SCOPED_ENTRIES = 128;

    private String globalMode = "default";
    private String lastMatchedBlankRunId = "";
    private boolean pendingGlobalSnapshotSync;
    private final Set<String> pendingStaleGlobalModes = new HashSet<>();
    private boolean globalSnapshotConfirmed;
    private final Map<String, String> sessionModes = new BoundedScopeMap();
    private final Map<String, String> sessionModeRunIds = new BoundedScopeMap();
    private final Map<String, String> runModes = new BoundedScopeMap();
    private final Map<String, String> lastSnapshotRunModes = new BoundedScopeMap();
    private final Map<String, String> runIdToSid = new BoundedScopeMap();
    private final Map<String, String> suppressedRunSnapshot = new BoundedScopeMap();

    private static String norm(String mode) { return mode == null ? "" : mode.trim(); }

    public String globalMode() { return globalMode; }

    public void applyGlobal(String mode) {
        String next = norm(mode);
        if (!next.isEmpty()) globalMode = next;
    }

    /** 本地全局权限切换成功时，同步 globalMode 并清理过期会话/轮次缓存（忽略 SSE 已确认后的迟到 HTTP 回环）。 */
    public void onLocalGlobalModeChanged(String mode) {
        String next = norm(mode);
        if (next.isEmpty()) return;
        if (globalSnapshotConfirmed && next.equals(globalMode)) return;
        applyGlobalReset(next);
    }

    private void applyGlobalReset(String next) {
        if (next.isEmpty()) return;
        if (!pendingGlobalSnapshotSync) {
            pendingStaleGlobalModes.clear();
        }
        if (!globalMode.isEmpty()) {
            pendingStaleGlobalModes.add(globalMode);
        }
        globalMode = next;
        globalSnapshotConfirmed = false;
        pendingGlobalSnapshotSync = true;
        suppressedRunSnapshot.putAll(lastSnapshotRunModes);
        sessionModes.clear();
        sessionModeRunIds.clear();
        runModes.clear();
        lastMatchedBlankRunId = "";
    }

    public void onSnapshotHello(boolean fullReset, String snapshotPermMode) {
        if (fullReset) {
            suppressedRunSnapshot.clear();
            lastSnapshotRunModes.clear();
            runIdToSid.clear();
            sessionModes.clear();
            sessionModeRunIds.clear();
            runModes.clear();
            lastMatchedBlankRunId = "";
            pendingGlobalSnapshotSync = false;
            pendingStaleGlobalModes.clear();
            globalSnapshotConfirmed = true;
            String snap = norm(snapshotPermMode);
            if (!snap.isEmpty()) globalMode = snap;
            return;
        }
        onSnapshotState(snapshotPermMode);
    }

    public void onSnapshotState(String snapshotPermMode) {
        String snap = norm(snapshotPermMode);
        if (snap.isEmpty()) return;
        if (snap.equals(globalMode)) {
            globalSnapshotConfirmed = true;
            if (pendingGlobalSnapshotSync) {
                pendingGlobalSnapshotSync = false;
                pendingStaleGlobalModes.clear();
                suppressedRunSnapshot.clear();
                lastSnapshotRunModes.clear();
            }
        } else if (pendingGlobalSnapshotSync && pendingStaleGlobalModes.contains(snap)) {
            return;
        } else {
            globalMode = snap;
            globalSnapshotConfirmed = true;
            pendingGlobalSnapshotSync = false;
            pendingStaleGlobalModes.clear();
            suppressedRunSnapshot.clear();
            lastSnapshotRunModes.clear();
        }
    }

    public void onSessionGone(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        sessionModes.remove(sessionId);
        sessionModeRunIds.remove(sessionId);
        List<String> goneRuns = new ArrayList<>();
        for (Map.Entry<String, String> e : new ArrayList<>(runIdToSid.entrySet())) {
            if (sessionId.equals(e.getValue())) goneRuns.add(e.getKey());
        }
        for (String rid : goneRuns) {
            runIdToSid.remove(rid);
            runModes.remove(rid);
            lastSnapshotRunModes.remove(rid);
            suppressedRunSnapshot.remove(rid);
        }
    }

    public void onRunEnded(String runId, String sid) {
        if (runId == null || runId.isEmpty()) return;
        String targetSid = (sid != null && !sid.isEmpty()) ? sid : runIdToSid.get(runId);
        runModes.remove(runId);
        lastSnapshotRunModes.remove(runId);
        suppressedRunSnapshot.remove(runId);
        runIdToSid.remove(runId);
        if (runId.equals(lastMatchedBlankRunId)) lastMatchedBlankRunId = "";
        if (targetSid != null && !targetSid.isEmpty() && runId.equals(sessionModeRunIds.get(targetSid))) {
            sessionModes.remove(targetSid);
            sessionModeRunIds.remove(targetSid);
        }
    }

    public boolean onPermModeEvent(
        NativeStreamEvent.PermModeChanged pm,
        String curSid,
        String trackedRunId,
        String activeRunId
    ) {
        if (pm == null) return false;
        String mode = norm(pm.mode());
        if (mode.isEmpty()) return false;
        String evSid = pm.sessionId();
        String evRunId = pm.runId();

        if (evSid.isEmpty() && evRunId.isEmpty()) {
            applyGlobalReset(mode);
            return true;
        }

        if (!evSid.isEmpty()) {
            sessionModes.put(evSid, mode);
            if (!evRunId.isEmpty()) sessionModeRunIds.put(evSid, evRunId);
            else sessionModeRunIds.remove(evSid);
        }
        if (!evRunId.isEmpty()) {
            runModes.put(evRunId, mode);
            lastSnapshotRunModes.put(evRunId, mode);
            suppressedRunSnapshot.remove(evRunId);
            if (!evSid.isEmpty()) runIdToSid.put(evRunId, evSid);
        } else if (!evSid.isEmpty()) {
            for (Map.Entry<String, String> e : new ArrayList<>(runIdToSid.entrySet())) {
                if (evSid.equals(e.getValue())) {
                    runModes.put(e.getKey(), mode);
                    suppressedRunSnapshot.remove(e.getKey());
                }
            }
            if (evSid.equals(curSid) && activeRunId != null && !activeRunId.isEmpty()) {
                runModes.put(activeRunId, mode);
                suppressedRunSnapshot.remove(activeRunId);
                runIdToSid.put(activeRunId, evSid);
            }
        }

        if ((curSid == null || curSid.isEmpty()) && !evRunId.isEmpty() && evRunId.equals(trackedRunId)) {
            lastMatchedBlankRunId = evRunId;
        }
        boolean matchRun = !evRunId.isEmpty()
            && (evRunId.equals(trackedRunId) || evRunId.equals(activeRunId));
        boolean matchSid = !evSid.isEmpty() && evSid.equals(curSid);
        return matchRun || matchSid;
    }

    public void syncFromRuns(List<LiveStatusModels.ActiveRunInfo> runs) {
        if (runs == null) return;
        java.util.Set<String> activeRunIds = new java.util.HashSet<>();
        Map<String, String> activeBySid = new java.util.HashMap<>();
        for (LiveStatusModels.ActiveRunInfo r : runs) {
            if (r == null || r.id().isEmpty()) continue;
            activeRunIds.add(r.id());
            if (!r.sessionId().isEmpty()) {
                runIdToSid.put(r.id(), r.sessionId());
                activeBySid.put(r.sessionId(), r.id());
            }
            String mode = norm(r.permMode());
            if (mode.isEmpty()) continue;
            String prevSnap = lastSnapshotRunModes.get(r.id());
            if (!mode.equals(prevSnap)) {
                lastSnapshotRunModes.put(r.id(), mode);
                runModes.put(r.id(), mode);
                suppressedRunSnapshot.remove(r.id());
            }
        }
        for (Map.Entry<String, String> e : new ArrayList<>(sessionModeRunIds.entrySet())) {
            String sid = e.getKey(), boundRunId = e.getValue();
            String curActive = activeBySid.get(sid);
            if (boundRunId != null && !boundRunId.isEmpty()
                    && (!activeRunIds.contains(boundRunId) || (curActive != null && !boundRunId.equals(curActive)))) {
                sessionModes.remove(sid);
                sessionModeRunIds.remove(sid);
            }
        }
    }

    public String effectiveModeForRun(String curSid, LiveStatusModels.ActiveRunInfo activeRun) {
        return effectiveModeForRun(curSid, activeRun, null);
    }

    public String effectiveModeForRun(String curSid, LiveStatusModels.ActiveRunInfo activeRun, String trackedRunId) {
        if (activeRun != null && !activeRun.id().isEmpty()) {
            String rm = runModes.get(activeRun.id());
            if (rm != null && !rm.isEmpty()) return rm;
        }
        String effTracked = (trackedRunId != null && !trackedRunId.isEmpty())
            ? trackedRunId
            : ((curSid == null || curSid.isEmpty()) && trackedRunId == null ? lastMatchedBlankRunId : "");
        if (!effTracked.isEmpty()) {
            String rm = runModes.get(effTracked);
            if (rm != null && !rm.isEmpty()) return rm;
        }
        if (curSid != null && !curSid.isEmpty()) {
            String sm = sessionModes.get(curSid);
            if (sm != null && !sm.isEmpty()) return sm;
        }
        if (activeRun != null) {
            String runPerm = norm(activeRun.permMode());
            if (!runPerm.isEmpty() && !runPerm.equals(suppressedRunSnapshot.get(activeRun.id()))) {
                return runPerm;
            }
        }
        return globalMode;
    }

    public String effectiveMode(String curSid, String activeRunId) {
        if (activeRunId != null && !activeRunId.isEmpty()) {
            String rm = runModes.get(activeRunId);
            if (rm != null && !rm.isEmpty()) return rm;
        }
        if (curSid != null && !curSid.isEmpty()) {
            String sm = sessionModes.get(curSid);
            if (sm != null && !sm.isEmpty()) return sm;
        }
        return globalMode;
    }

    private static final class BoundedScopeMap extends LinkedHashMap<String, String> {
        BoundedScopeMap() {
            super(16, 0.75f, true);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_SCOPED_ENTRIES;
        }
    }
}
