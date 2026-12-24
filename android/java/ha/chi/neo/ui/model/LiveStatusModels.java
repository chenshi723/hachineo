package ha.chi.neo.ui.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 实时运行态、权限确认、队列、任务清单与中断恢复模型（零 Android 依赖）。
 */
public final class LiveStatusModels {
    private LiveStatusModels() {}

    public record PermOption(String label, String description) {
        public PermOption {
            label = UiBlock.safe(label);
            description = UiBlock.safe(description);
        }
    }

    public record PermQuestion(
        String question, List<PermOption> options, boolean multiSelect,
        String description, boolean required, String defaultValue, boolean hasDefault
    ) {
        public PermQuestion(String question, List<PermOption> options, boolean multiSelect) {
            this(question, options, multiSelect, "", false, "", false);
        }

        public PermQuestion {
            question = UiBlock.safe(question);
            options = options == null ? List.of() : List.copyOf(options);
            description = UiBlock.safe(description);
            defaultValue = UiBlock.safe(defaultValue);
        }
    }

    public record PendingPermInfo(
        String id, String runId, String tool, String baseTool, String summary, String detail,
        String blockedPath, String reason, List<String> suggestions, boolean suggestsEdits,
        String guardCat, String guardWhat, boolean isAsk, boolean isPlan, List<PermQuestion> questions,
        boolean answersUnsupported, long serverEpoch, boolean hasAlways, boolean isHumanCheckpoint,
        String cwd, String bootId
    ) {
        public PendingPermInfo(
            String id, String runId, String tool, String baseTool, String summary, String detail,
            String blockedPath, String reason, List<String> suggestions, boolean suggestsEdits,
            String guardCat, String guardWhat, boolean isAsk, boolean isPlan, List<PermQuestion> questions
        ) {
            this(id, runId, tool, baseTool, summary, detail, blockedPath, reason, suggestions,
                suggestsEdits, guardCat, guardWhat, isAsk, isPlan, questions, false, 0L, true, false, "", "");
        }

        public PendingPermInfo(
            String id, String runId, String tool, String baseTool, String summary, String detail,
            String blockedPath, String reason, List<String> suggestions, boolean suggestsEdits,
            String guardCat, String guardWhat, boolean isAsk, boolean isPlan, List<PermQuestion> questions,
            boolean answersUnsupported
        ) {
            this(id, runId, tool, baseTool, summary, detail, blockedPath, reason, suggestions,
                suggestsEdits, guardCat, guardWhat, isAsk, isPlan, questions, answersUnsupported, 0L, true, false, "", "");
        }

        public PendingPermInfo(
            String id, String runId, String tool, String baseTool, String summary, String detail,
            String blockedPath, String reason, List<String> suggestions, boolean suggestsEdits,
            String guardCat, String guardWhat, boolean isAsk, boolean isPlan, List<PermQuestion> questions,
            boolean answersUnsupported, long serverEpoch, boolean hasAlways, boolean isHumanCheckpoint, String cwd
        ) {
            this(id, runId, tool, baseTool, summary, detail, blockedPath, reason, suggestions,
                suggestsEdits, guardCat, guardWhat, isAsk, isPlan, questions,
                answersUnsupported, serverEpoch, hasAlways, isHumanCheckpoint, cwd, "");
        }

        public PendingPermInfo {
            id = UiBlock.safe(id);
            runId = UiBlock.safe(runId);
            tool = UiBlock.safe(tool);
            baseTool = UiBlock.safe(baseTool);
            summary = UiBlock.safe(summary);
            detail = UiBlock.safe(detail);
            blockedPath = UiBlock.safe(blockedPath);
            reason = UiBlock.safe(reason);
            suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
            guardCat = UiBlock.safe(guardCat);
            guardWhat = UiBlock.safe(guardWhat);
            questions = questions == null ? List.of() : List.copyOf(questions);
            serverEpoch = Math.max(0L, serverEpoch);
            cwd = UiBlock.safe(cwd);
            bootId = UiBlock.safe(bootId);
        }

        public boolean hasGuard() {
            return !guardCat.isEmpty();
        }

        private boolean isPermissionApproval() {
            return "item/permissions/requestApproval".equals(baseTool);
        }

        /** 仅普通工具权限可纳入「全部允许」批量放行（排除敏感 guard / 提问卡 / 计划卡 / 人工检查点）。 */
        public boolean isSimpleBatchAllowable() {
            return !hasGuard() && !isAsk && !isPlan && !answersUnsupported
                && !isHumanCheckpoint && !isPermissionApproval();
        }

        /** 快捷权限条是否可显示单个「允许」按钮（排除 userconf / project / codex:* / secret:* / device:* / mcp:* / 提问卡 / 计划卡 / 人工检查点）。 */
        public boolean isQuickAllowable() {
            if (isAsk || isPlan || answersUnsupported || isHumanCheckpoint || isPermissionApproval()) return false;
            if (!hasGuard()) return true;
            return !"userconf".equals(guardCat) && !"project".equals(guardCat) && !"unknown".equals(guardCat)
                && !guardCat.startsWith("codex:") && !guardCat.startsWith("secret:")
                && !guardCat.startsWith("device:") && !guardCat.startsWith("mcp:");
        }
    }

    public record BgTaskInfo(
        String id, String type, String desc, String progress, long bytes,
        long startedAt, long lastActiveAt, long expiresAt, boolean oneShot, boolean observable
    ) {
        public BgTaskInfo(
            String id, String type, String desc, String progress, long bytes,
            long startedAt, long lastActiveAt, long expiresAt, boolean oneShot
        ) {
            this(id, type, desc, progress, bytes, startedAt, lastActiveAt, expiresAt, oneShot, bytes > 0L);
        }

        public BgTaskInfo {
            id = UiBlock.safe(id);
            type = UiBlock.safe(type);
            desc = UiBlock.safe(desc);
            progress = UiBlock.safe(progress);
        }
    }

    public record ActiveRunInfo(
        String id, String cid, String sessionId, String text, String cwd, String follow,
        long startedAt, boolean idle, boolean sealed, String permMode,
        List<PendingPermInfo> perms, List<BgTaskInfo> bgList
    ) {
        public ActiveRunInfo {
            id = UiBlock.safe(id);
            cid = UiBlock.safe(cid);
            sessionId = UiBlock.safe(sessionId);
            text = UiBlock.safe(text);
            cwd = UiBlock.safe(cwd);
            follow = UiBlock.safe(follow);
            permMode = UiBlock.safe(permMode);
            perms = perms == null ? List.of() : List.copyOf(perms);
            bgList = bgList == null ? List.of() : List.copyOf(bgList);
        }
    }

    public record QueueEntry(
        String id, String cid, String text, String sessionId, String follow,
        long at, boolean held, boolean intr, boolean sched, boolean storageHold
    ) {
        public QueueEntry {
            id = UiBlock.safe(id);
            cid = UiBlock.safe(cid);
            text = UiBlock.safe(text);
            sessionId = UiBlock.safe(sessionId);
            follow = UiBlock.safe(follow);
        }
    }

    public record InterruptedRun(
        String id, String sessionId, String text, String cause, long at, boolean unstarted,
        boolean card, boolean textCut, List<String> sideTools, String projectId, Map<String, String> pin
    ) {
        public InterruptedRun(
            String id, String sessionId, String text, String cause, long at,
            boolean unstarted, boolean card, boolean textCut, List<String> sideTools
        ) {
            this(id, sessionId, text, cause, at, unstarted, card, textCut, sideTools, "", Map.of());
        }

        public InterruptedRun {
            id = UiBlock.safe(id);
            sessionId = UiBlock.safe(sessionId);
            text = UiBlock.safe(text);
            cause = UiBlock.safe(cause);
            sideTools = sideTools == null ? List.of() : List.copyOf(sideTools);
            projectId = UiBlock.safe(projectId);
            pin = pin == null || pin.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(pin));
        }

        public boolean canContinue() {
            return !card && !unstarted && !sessionId.isEmpty();
        }
    }

    public record TaskItem(
        String id,
        String subject,
        String active,
        String status,
        List<String> blocked
    ) {
        public TaskItem {
            id = UiBlock.safe(id);
            subject = UiBlock.safe(subject);
            active = UiBlock.safe(active);
            status = UiBlock.safe(status);
            blocked = blocked == null ? List.of() : List.copyOf(blocked);
        }

        public String displayText() {
            return "in_progress".equals(status) && !active.isEmpty() ? active : subject;
        }
    }

    public record LiveSnapshot(
        List<ActiveRunInfo> runs, List<QueueEntry> queue, List<InterruptedRun> interrupted,
        Map<String, List<BgTaskInfo>> acpBg, int maxParallel, String provider,
        String model, String lastSessionId, String permMode, String bootId, long engineEpoch, boolean noGuard
    ) {
        public static final LiveSnapshot EMPTY = new LiveSnapshot(
            List.of(), List.of(), List.of(), Collections.emptyMap(), 3, "", "", "", "", "", 0L, false
        );

        public LiveSnapshot(
            List<ActiveRunInfo> runs, List<QueueEntry> queue, List<InterruptedRun> interrupted,
            Map<String, List<BgTaskInfo>> acpBg, int maxParallel, String provider, String model, String lastSessionId
        ) {
            this(runs, queue, interrupted, acpBg, maxParallel, provider, model, lastSessionId, "", "", 0L, false);
        }

        public LiveSnapshot(
            List<ActiveRunInfo> runs, List<QueueEntry> queue, List<InterruptedRun> interrupted,
            Map<String, List<BgTaskInfo>> acpBg, int maxParallel, String provider, String model,
            String lastSessionId, String permMode
        ) {
            this(runs, queue, interrupted, acpBg, maxParallel, provider, model, lastSessionId, permMode, "", 0L, false);
        }

        public LiveSnapshot(List<ActiveRunInfo> runs, List<QueueEntry> queue, List<InterruptedRun> interrupted, Map<String, List<BgTaskInfo>> acpBg, int maxParallel, String provider, String model, String lastSessionId, String permMode, String bootId, long engineEpoch) { this(runs, queue, interrupted, acpBg, maxParallel, provider, model, lastSessionId, permMode, bootId, engineEpoch, false); }

        public LiveSnapshot {
            runs = runs == null ? List.of() : List.copyOf(runs);
            queue = queue == null ? List.of() : List.copyOf(queue);
            interrupted = interrupted == null ? List.of() : List.copyOf(interrupted);
            if (acpBg == null || acpBg.isEmpty()) {
                acpBg = Collections.emptyMap();
            } else {
                Map<String, List<BgTaskInfo>> copy = new LinkedHashMap<>();
                for (Map.Entry<String, List<BgTaskInfo>> e : acpBg.entrySet()) {
                    copy.put(UiBlock.safe(e.getKey()), e.getValue() == null ? List.of() : List.copyOf(e.getValue()));
                }
                acpBg = Collections.unmodifiableMap(copy);
            }
            maxParallel = Math.max(1, maxParallel);
            provider = UiBlock.safe(provider);
            model = UiBlock.safe(model);
            lastSessionId = UiBlock.safe(lastSessionId);
            permMode = UiBlock.safe(permMode);
            bootId = UiBlock.safe(bootId);
            engineEpoch = Math.max(0L, engineEpoch);
        }

        public ActiveRunInfo runForSession(String sessionId, String trackedRunId) { return LiveStatusQueries.runForSession(this, sessionId, trackedRunId); }
        public List<QueueEntry> queueForSession(String sessionId, String trackedRunId) { return LiveStatusQueries.queueForSession(this, sessionId, trackedRunId); }
        public List<PendingPermInfo> pendingPermsForSession(String sessionId, String trackedRunId) { return LiveStatusQueries.pendingPermsForSession(this, sessionId, trackedRunId); }
        public InterruptedRun interruptedForSession(String sessionId) { return LiveStatusQueries.interruptedForSession(this, sessionId); }
        public List<BgTaskInfo> bgTasksForSession(String sessionId, String trackedRunId) { return LiveStatusQueries.bgTasksForSession(this, sessionId, trackedRunId); }
    }

    public static String permissionModeLabel(String mode) { return LiveStatusQueries.permissionModeLabel(mode); }
    public static boolean allSimpleBatchAllowable(List<PendingPermInfo> list) { return LiveStatusQueries.allSimpleBatchAllowable(list); }

    static String formatQuestionDefault(Object raw) {
        if (raw == null) return "";
        if (raw instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                String s = formatQuestionDefault(item);
                if (!s.isEmpty()) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(s);
                }
            }
            return sb.toString();
        }
        if (raw instanceof Boolean b) return b ? "true" : "false";
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && Math.floor(d) == d && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                return Long.toString((long) d);
            }
            return n.toString();
        }
        return String.valueOf(raw).trim();
    }
}
