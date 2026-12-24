package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.model.WorkspaceDirPolicy;
import ha.chi.neo.ui.net.NativeDrawerClient;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 项目与工作目录绑定唯一状态所有者（由 NativeSessionMetaSync 持有）：
 * 独占草稿项目三元组、默认工作区、项目快照、活动会话目录覆盖与 API/SSE 同 sid 移动去重，
 * 对外输出统一的 Projection 与 MoveDecision，供 Composer 与 Files 单源消费。
 */
public final class WorkspaceProjectBinding {
    public static final long MOVE_DEDUP_WINDOW_MS = 2500L;
    private static final int MAX_RECENT_MOVES = 32;

    public record Projection(
        String effectiveCwd,
        String composerDir,
        String filesDir,
        String pillName,
        boolean pillVisible
    ) {}

    public enum MoveAction {
        IGNORE,
        COMMIT_DRAFT,
        COMMIT_ACTIVE,
        REFRESH_ACTIVE,
        INVALIDATE_BACKGROUND
    }

    public record MoveDecision(
        MoveAction action,
        String sid,
        String effectiveCwd,
        Projection projection
    ) {
        static final MoveDecision IGNORED = new MoveDecision(MoveAction.IGNORE, "", "", null);
    }

    public record ProjectDeleteDecision(boolean refreshSessions, boolean resetToNewChat, String deletedDir) {
        static final ProjectDeleteDecision NONE = new ProjectDeleteDecision(false, false, "");
    }

    private record MoveStamp(String normCwd, long atMs, boolean pendingRefresh) {}

    private final LongSupplier clockMs;
    private String draftProjectId = "";
    private String draftProjectName = "";
    private String draftProjectPath = "";
    private String defaultWorkspace = "";
    private String activeSessionOverrideSid = "";
    private String activeSessionOverrideCwd = "";
    private String pendingHintSid = "";
    private String pendingHintCwd = "";
    private String lastStoreSid = "";
    private String lastStoreCwd = "";
    private String lastDeliveredComposerDir;
    private String lastDeliveredFilesDir;
    private List<NativeDrawerClient.ProjectItem> cachedProjects = List.of();
    private final LinkedHashMap<String, MoveStamp> recentMoves = new LinkedHashMap<>();

    public WorkspaceProjectBinding() {
        this(System::currentTimeMillis);
    }

    public WorkspaceProjectBinding(LongSupplier clockMs) {
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    public static NativeDrawerClient.ProjectItem findProjectById(
        List<NativeDrawerClient.ProjectItem> list, String id
    ) {
        if (list == null || id == null || id.isEmpty()) return null;
        for (NativeDrawerClient.ProjectItem p : list) {
            if (p != null && id.equals(p.id())) return p;
        }
        return null;
    }

    public static NativeDrawerClient.ProjectItem findProjectByCwd(
        List<NativeDrawerClient.ProjectItem> list, String cwd
    ) {
        String c = WorkspaceDirPolicy.normStoragePath(cwd);
        if (c.isEmpty() || list == null) return null;
        NativeDrawerClient.ProjectItem best = null;
        int bestLen = -1;
        for (NativeDrawerClient.ProjectItem p : list) {
            if (p == null) continue;
            String r = WorkspaceDirPolicy.normStoragePath(p.path());
            if (!r.isEmpty() && WorkspaceDirPolicy.isSameOrChildPath(c, r) && r.length() > bestLen) {
                best = p;
                bestLen = r.length();
            }
        }
        return best;
    }

    public List<NativeDrawerClient.ProjectItem> cachedProjects() { return cachedProjects; }
    public String defaultWorkspace() { return defaultWorkspace; }
    public String draftProjectId() { return draftProjectId; }
    public String draftProjectPath() { return draftProjectPath; }
    public String draftProjectName() { return draftProjectName; }
    public String activeSessionOverrideSid() { return activeSessionOverrideSid; }
    public String activeSessionOverrideCwd() { return activeSessionOverrideCwd; }

    public void setDefaultWorkspace(String ws) {
        String trimmed = ws == null ? "" : ws.trim();
        if (!trimmed.isEmpty()) defaultWorkspace = trimmed;
    }

    public void setDraftProject(String id, String path, String name) {
        draftProjectId = id == null ? "" : id.trim();
        draftProjectPath = path == null ? "" : path.trim();
        draftProjectName = name == null ? "" : name.trim();
    }

    public void clearDraftProject() {
        draftProjectId = "";
        draftProjectName = "";
        draftProjectPath = "";
    }

    public void setActiveSessionCwdOverride(String sid, String cwd) {
        activeSessionOverrideSid = sid == null ? "" : sid;
        activeSessionOverrideCwd = cwd == null ? "" : cwd;
    }

    public void clearActiveSessionCwdOverride() {
        activeSessionOverrideSid = "";
        activeSessionOverrideCwd = "";
    }

    public void setPendingSessionCwdHint(String sid, String cwd) {
        pendingHintSid = sid == null ? "" : sid;
        pendingHintCwd = cwd == null ? "" : cwd.trim();
    }

    public void onUserSwitch(String targetSid, String summaryCwd) {
        String nextSid = targetSid == null ? "" : targetSid;
        clearActiveSessionCwdOverride();
        clearDraftProject();
        lastStoreSid = nextSid;
        lastStoreCwd = "";
        if (!nextSid.isEmpty() && summaryCwd != null && !summaryCwd.trim().isEmpty()) {
            pendingHintSid = nextSid;
            pendingHintCwd = summaryCwd.trim();
        } else {
            pendingHintSid = "";
            pendingHintCwd = "";
        }
    }

    public void onSessionAdoptedOrSwitched(String fromSid, String toSid) {
        String from = fromSid == null ? "" : fromSid;
        String to = toSid == null ? "" : toSid;
        boolean realSwitch = !from.isEmpty() && !from.equals(to);
        String adoptedCwd = "";
        if (!realSwitch) {
            adoptedCwd = resolvedDraftProjectPath();
        } else {
            clearActiveSessionCwdOverride();
        }
        clearDraftProject();
        pendingHintSid = "";
        pendingHintCwd = "";
        lastStoreSid = to;
        lastStoreCwd = "";
        if (!to.isEmpty() && !adoptedCwd.isEmpty()) {
            setActiveSessionCwdOverride(to, adoptedCwd);
        }
    }

    public void applyProjectsSnapshot(List<NativeDrawerClient.ProjectItem> projects, String workspace) {
        cachedProjects = projects == null ? List.of() : List.copyOf(projects);
        setDefaultWorkspace(workspace);
        if (!draftProjectId.isEmpty()) {
            NativeDrawerClient.ProjectItem found = findProjectById(cachedProjects, draftProjectId);
            if (found == null) {
                clearDraftProject();
            } else if (draftProjectPath.isEmpty() || draftProjectName.isEmpty()) {
                draftProjectPath = found.path() == null ? "" : found.path().trim();
                draftProjectName = found.name() == null ? "" : found.name().trim();
            }
        }
    }

    public String pendingProjectIdForSend(String ownerSid) {
        return (ownerSid == null || ownerSid.isEmpty()) && !draftProjectId.isEmpty() ? draftProjectId : null;
    }

    public String effectiveSessionCwd(String sid, String storeCwd) {
        String safeSid = sid == null ? "" : sid;
        if (safeSid.isEmpty()) return resolvedDraftProjectPath();
        if (safeSid.equals(activeSessionOverrideSid)) return activeSessionOverrideCwd;
        String safeStore = storeCwd == null ? "" : storeCwd.trim();
        if (!safeStore.isEmpty()) return safeStore;
        if (safeSid.equals(pendingHintSid) && !pendingHintCwd.isEmpty()) return pendingHintCwd;
        return "";
    }

    public String activeProjectIdFor(String sid, String storeCwd) {
        String safeSid = sid == null ? "" : sid;
        if (safeSid.isEmpty()) {
            NativeDrawerClient.ProjectItem p = findProjectById(cachedProjects, draftProjectId);
            return p != null ? p.id() : draftProjectId;
        }
        NativeDrawerClient.ProjectItem matched = findProjectByCwd(cachedProjects, effectiveSessionCwd(safeSid, storeCwd));
        return matched != null ? matched.id() : "";
    }

    public Projection onStoreStateChanged(String sid, String storeCwd, boolean loadingInitial) {
        String safeSid = sid == null ? "" : sid;
        String safeStore = storeCwd == null ? "" : storeCwd.trim();
        if (safeSid.isEmpty()) {
            lastStoreSid = "";
            lastStoreCwd = "";
            pendingHintSid = "";
            pendingHintCwd = "";
            return computeProjection("", "");
        }
        if (!safeSid.equals(lastStoreSid)) {
            lastStoreSid = safeSid;
            lastStoreCwd = "";
            if (!safeSid.equals(pendingHintSid)) {
                pendingHintSid = "";
                pendingHintCwd = "";
            }
        }
        if (!safeStore.isEmpty() || !loadingInitial) {
            if (safeSid.equals(pendingHintSid)) {
                pendingHintSid = "";
                pendingHintCwd = "";
            }
        }
        if (!safeStore.isEmpty()) {
            if (WorkspaceDirPolicy.shouldClearCwdOverrideOnStoreUpdate(
                    safeSid, lastStoreCwd, safeStore, activeSessionOverrideSid, activeSessionOverrideCwd)) {
                clearActiveSessionCwdOverride();
            }
            lastStoreCwd = safeStore;
        }
        return computeProjection(safeSid, safeStore);
    }

    public Projection computeProjection(String sid, String storeCwd) {
        String safeSid = sid == null ? "" : sid;
        boolean hasProjects = !cachedProjects.isEmpty();
        if (safeSid.isEmpty()) {
            NativeDrawerClient.ProjectItem p = findProjectById(cachedProjects, draftProjectId);
            String eff = resolvedDraftProjectPath();
            String fallbackWs = WorkspaceDirPolicy.resolveDetectedGlobalWorkspace("", "", eff, defaultWorkspace);
            String dir = !eff.isEmpty() ? eff : fallbackWs;
            String shown = !draftProjectName.isEmpty() ? draftProjectName
                : (p != null ? p.name()
                : (!draftProjectPath.isEmpty() ? ComposerTextUtil.basename(draftProjectPath) : draftProjectId));
            return new Projection(eff, dir, dir, shown, hasProjects || !draftProjectId.isEmpty());
        }
        String eff = effectiveSessionCwd(safeSid, storeCwd);
        String fallbackWs = WorkspaceDirPolicy.resolveDetectedGlobalWorkspace(safeSid, eff, "", defaultWorkspace);
        String dir = !eff.isEmpty() ? eff : fallbackWs;
        NativeDrawerClient.ProjectItem matched = findProjectByCwd(cachedProjects, eff);
        return new Projection(eff, dir, dir, matched != null ? matched.name() : "", hasProjects);
    }

    public MoveDecision reconcileMove(
        String movedSid, String nextCwd, boolean explicitCwdKnown, String currentSid, String currentStoreCwd
    ) {
        String targetSid = movedSid == null ? "" : movedSid.trim();
        String curSid = currentSid == null ? "" : currentSid;
        long now = clockMs.getAsLong();
        pruneExpiredMoves(now);

        if (targetSid.isEmpty()) {
            if (!curSid.isEmpty()) return MoveDecision.IGNORED;
            Projection proj = computeProjection("", "");
            return new MoveDecision(MoveAction.COMMIT_DRAFT, "", proj.filesDir(), proj);
        }

        if (WorkspaceDirPolicy.shouldApplyMovedProjectToActive(targetSid, curSid)) {
            MoveStamp prev = recentMoves.get(targetSid);
            if (!explicitCwdKnown) {
                if (prev != null && (now - prev.atMs()) <= MOVE_DEDUP_WINDOW_MS) {
                    return MoveDecision.IGNORED;
                }
                if (targetSid.equals(activeSessionOverrideSid)) clearActiveSessionCwdOverride();
                recordMove(targetSid, new MoveStamp("", now, true));
                return new MoveDecision(MoveAction.REFRESH_ACTIVE, targetSid, "", null);
            }
            String rawCwd = nextCwd == null ? "" : nextCwd.trim();
            String effCwd = !rawCwd.isEmpty() ? rawCwd : defaultWorkspace;
            String targetNorm = WorkspaceDirPolicy.normStoragePath(effCwd);
            String curNorm = WorkspaceDirPolicy.normStoragePath(effectiveSessionCwd(targetSid, currentStoreCwd));
            boolean awaitingRefresh = prev != null && prev.pendingRefresh();
            boolean sameAsRecent = prev != null && !prev.pendingRefresh()
                && (now - prev.atMs()) <= MOVE_DEDUP_WINDOW_MS && targetNorm.equals(prev.normCwd());
            boolean sameAsActive = !awaitingRefresh && targetNorm.equals(curNorm)
                && (!targetNorm.isEmpty() || targetSid.equals(activeSessionOverrideSid));
            if (sameAsRecent || sameAsActive) {
                return MoveDecision.IGNORED;
            }
            setActiveSessionCwdOverride(targetSid, effCwd);
            pendingHintSid = "";
            pendingHintCwd = "";
            lastStoreSid = targetSid;
            lastStoreCwd = effCwd;
            recordMove(targetSid, new MoveStamp(targetNorm, now, false));
            Projection proj = computeProjection(curSid, effCwd);
            return new MoveDecision(MoveAction.COMMIT_ACTIVE, targetSid, effCwd, proj);
        }

        // Background session move: invalidate cache at most once per distinct move without touching active session.
        String bgNorm = explicitCwdKnown ? WorkspaceDirPolicy.normStoragePath(nextCwd) : "";
        MoveStamp prev = recentMoves.get(targetSid);
        if (prev != null && (now - prev.atMs()) <= MOVE_DEDUP_WINDOW_MS) {
            if (!explicitCwdKnown) return MoveDecision.IGNORED;
            if (prev.normCwd().isEmpty() || prev.normCwd().equals(bgNorm)) {
                if (prev.normCwd().isEmpty() && !bgNorm.isEmpty()) {
                    recordMove(targetSid, new MoveStamp(bgNorm, prev.atMs(), false));
                }
                return MoveDecision.IGNORED;
            }
        }
        recordMove(targetSid, new MoveStamp(bgNorm, now, false));
        return new MoveDecision(MoveAction.INVALIDATE_BACKGROUND, targetSid, "", null);
    }

    public ProjectDeleteDecision evaluateProjectDeletedApi(String apiPath, String currentSid, String currentStoreCwd) {
        if (!WorkspaceDirPolicy.isProjectDeleteWithDirApi(apiPath)) return ProjectDeleteDecision.NONE;
        String delDir = WorkspaceDirPolicy.parseDeletedProjectDirFromApiPath(apiPath);
        String curCwd = effectiveSessionCwd(currentSid, currentStoreCwd);
        boolean reset = !delDir.isEmpty() && !curCwd.isEmpty()
            && WorkspaceDirPolicy.isSameOrChildPath(curCwd, delDir);
        return new ProjectDeleteDecision(true, reset, delDir);
    }

    public boolean markComposerDirDelivered(String dir) {
        String safe = dir == null ? "" : dir;
        if (safe.isEmpty() || safe.equals(lastDeliveredComposerDir)) return false;
        lastDeliveredComposerDir = safe;
        return true;
    }

    public boolean markFilesDirDelivered(String dir) {
        String safe = dir == null ? "" : dir;
        if (safe.equals(lastDeliveredFilesDir)) return false;
        lastDeliveredFilesDir = safe;
        return true;
    }

    public void resetDeliveredFilesDir() {
        lastDeliveredFilesDir = null;
    }

    private String resolvedDraftProjectPath() {
        if (!draftProjectPath.isEmpty()) return draftProjectPath;
        NativeDrawerClient.ProjectItem p = findProjectById(cachedProjects, draftProjectId);
        return p != null && p.path() != null ? p.path().trim() : "";
    }

    private void recordMove(String sid, MoveStamp stamp) {
        recentMoves.remove(sid);
        recentMoves.put(sid, stamp);
        while (recentMoves.size() > MAX_RECENT_MOVES) {
            Iterator<Map.Entry<String, MoveStamp>> it = recentMoves.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }
    }

    private void pruneExpiredMoves(long now) {
        Iterator<Map.Entry<String, MoveStamp>> it = recentMoves.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, MoveStamp> e = it.next();
            if ((now - e.getValue().atMs()) > MOVE_DEDUP_WINDOW_MS) it.remove();
        }
    }
}
