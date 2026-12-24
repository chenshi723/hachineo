package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Codex Device Code 防休眠登录状态机与审批 / Elicitation 卡片纯模型（纯 JVM）：
 * 1) 倒计时严格依据单调截止时间戳 deadlineElapsedMs 重算，锁屏/切后台不漂移；
 * 2) 审批卡片完整承载 #66955 缺失 Diff 降级态、#42622 重启失效态与结构化表单字段。
 */
public final class CodexLoginModels {
    public static final int DEFAULT_INTERVAL_SEC = 5;
    public static final int MIN_INTERVAL_SEC = 2;
    public static final int MAX_INTERVAL_SEC = 60;
    public static final int SLOW_DOWN_STEP_SEC = 5;

    private CodexLoginModels() {}

    /** Device Code 登录状态枚举。 */
    public enum DeviceCodePhase {
        IDLE, REQUESTING, SHOWING_CODE, POLLING, PAUSED_BACKGROUND, EXPIRED, SUCCEEDED, FAILED, CANCELLED
    }

    /** 不可变 Device Code 登录状态快照与纯状态迁移函数。 */
    public record DeviceCodeState(
        DeviceCodePhase phase, String deviceAuthId, String userCode,
        String verificationUri, String verificationUriComplete,
        long deadlineElapsedMs, int intervalSec, boolean networkDegraded,
        String accountLabel, String errorMessage, int errorCode
    ) {
        public DeviceCodeState {
            phase = phase == null ? DeviceCodePhase.IDLE : phase;
            deviceAuthId = UiBlock.safe(deviceAuthId).trim();
            userCode = UiBlock.safe(userCode).trim();
            verificationUri = UiBlock.safe(verificationUri).trim();
            verificationUriComplete = UiBlock.safe(verificationUriComplete).trim();
            deadlineElapsedMs = Math.max(0L, deadlineElapsedMs);
            intervalSec = clampInterval(intervalSec);
            accountLabel = UiBlock.safe(accountLabel).trim();
            errorMessage = UiBlock.safe(errorMessage).trim();
        }

        public static DeviceCodeState idle() {
            return new DeviceCodeState(DeviceCodePhase.IDLE, "", "", "", "", 0L, DEFAULT_INTERVAL_SEC, false, "", "", 0);
        }

        public static DeviceCodeState requesting() {
            return new DeviceCodeState(DeviceCodePhase.REQUESTING, "", "", "", "", 0L, DEFAULT_INTERVAL_SEC, false, "", "", 0);
        }

        /** 收到设备码响应后按单调钟计算绝对截止时间戳。 */
        public static DeviceCodeState issued(
            String deviceAuthId, String userCode, String verificationUri,
            String verificationUriComplete, long expiresInSec, int intervalSec, long nowElapsedMs
        ) {
            long safeExp = Math.max(1L, expiresInSec);
            long deadline = Math.max(0L, nowElapsedMs) + safeExp * 1000L;
            return new DeviceCodeState(
                DeviceCodePhase.SHOWING_CODE, deviceAuthId, userCode, verificationUri,
                verificationUriComplete, deadline, intervalSec <= 0 ? DEFAULT_INTERVAL_SEC : intervalSec,
                false, "", "", 0
            );
        }

        /** 按当前单调钟重算剩余有效秒数（防休眠/切后台漂移）。 */
        public long remainingSeconds(long nowElapsedMs) {
            if (deadlineElapsedMs <= 0L) return 0L;
            long diff = deadlineElapsedMs - nowElapsedMs;
            return diff <= 0L ? 0L : (diff / 1000L);
        }

        public boolean isExpiredAt(long nowElapsedMs) {
            return deadlineElapsedMs > 0L && nowElapsedMs >= deadlineElapsedMs;
        }

        public boolean isAwaitingVerification() {
            boolean awaiting = phase == DeviceCodePhase.SHOWING_CODE
                || phase == DeviceCodePhase.POLLING
                || phase == DeviceCodePhase.PAUSED_BACKGROUND;
            return awaiting && (!userCode.isEmpty() || !deviceAuthId.isEmpty()
                || !verificationUri.isEmpty() || !verificationUriComplete.isEmpty());
        }

        public boolean hasActiveCode() { return isAwaitingVerification(); }

        public String preferredLaunchUri() {
            return !verificationUriComplete.isEmpty() ? verificationUriComplete : verificationUri;
        }

        public DeviceCodeState startPolling(long nowElapsedMs) {
            if (isExpiredAt(nowElapsedMs)) return markExpired();
            if (phase != DeviceCodePhase.SHOWING_CODE && phase != DeviceCodePhase.PAUSED_BACKGROUND) return this;
            return withPhase(DeviceCodePhase.POLLING, intervalSec, networkDegraded);
        }

        /** 锁屏或切后台时暂停轮询，保留短码与绝对截止时间戳。 */
        public DeviceCodeState onBackgroundPause() {
            if (phase != DeviceCodePhase.SHOWING_CODE && phase != DeviceCodePhase.POLLING) return this;
            return withPhase(DeviceCodePhase.PAUSED_BACKGROUND, intervalSec, networkDegraded);
        }

        /** 回到前台时依据截止时间戳重算：已过期转 EXPIRED，未过期恢复 POLLING。 */
        public DeviceCodeState onForegroundResume(long nowElapsedMs) {
            if (phase != DeviceCodePhase.PAUSED_BACKGROUND) {
                return (isAwaitingVerification() && isExpiredAt(nowElapsedMs)) ? markExpired() : this;
            }
            return isExpiredAt(nowElapsedMs) ? markExpired() : withPhase(DeviceCodePhase.POLLING, intervalSec, networkDegraded);
        }

        /** 轮询返回待授权 / slow_down / 弱网抖动时更新退避间隔并保留短码。 */
        public DeviceCodeState onPollPending(long nowElapsedMs, boolean slowDown, boolean degraded) {
            if (isExpiredAt(nowElapsedMs)) return markExpired();
            int nextInterval = slowDown ? clampInterval(intervalSec + SLOW_DOWN_STEP_SEC) : intervalSec;
            return withPhase(DeviceCodePhase.POLLING, nextInterval, degraded);
        }

        public DeviceCodeState markExpired() { return withPhase(DeviceCodePhase.EXPIRED, intervalSec, false); }

        public DeviceCodeState onSucceeded(String account) {
            return new DeviceCodeState(DeviceCodePhase.SUCCEEDED, "", "", "", "", 0L, DEFAULT_INTERVAL_SEC, false, account, "", 0);
        }

        public DeviceCodeState onFailed(String error, int code) {
            return new DeviceCodeState(DeviceCodePhase.FAILED, "", "", "", "", 0L, DEFAULT_INTERVAL_SEC, false, "", error, code);
        }

        public DeviceCodeState onCancelled() {
            return new DeviceCodeState(DeviceCodePhase.CANCELLED, "", "", "", "", 0L, DEFAULT_INTERVAL_SEC, false, "", "", 0);
        }

        private DeviceCodeState withPhase(DeviceCodePhase next, int nextInterval, boolean degraded) {
            return new DeviceCodeState(
                next, deviceAuthId, userCode, verificationUri, verificationUriComplete,
                deadlineElapsedMs, nextInterval, degraded, "", "", 0
            );
        }
    }

    /** 审批 / Elicitation 生命周期（含 #42622 重启失效态）。 */
    public enum ApprovalLifecycle {
        PENDING, SUBMITTING, RESOLVED, EXPIRED_BY_RESTART
    }

    /** 结构化 Elicitation 表单字段类型。 */
    public enum FieldType {
        TEXT, MULTILINE, SINGLE_SELECT, MULTI_SELECT, BOOLEAN, NUMBER
    }

    /** 单个 Elicitation 结构化表单字段。 */
    public record ElicitationField(
        String key, String label, FieldType type, boolean required,
        boolean sensitive, List<String> options, String defaultValue
    ) {
        public ElicitationField {
            key = UiBlock.safe(key).trim();
            label = UiBlock.safe(label).trim();
            if (label.isEmpty()) label = key;
            type = type == null ? FieldType.TEXT : type;
            options = copyNonEmpty(options);
            defaultValue = UiBlock.safe(defaultValue);
        }

        public boolean isEffectivelySensitive() {
            return sensitive || looksLikeSensitiveKey(key);
        }
    }

    /** 文件变更审批预览：支持完整 Unified Diff 或 #66955 缺失 Diff 安全降级态。 */
    public record FileDiffPreview(
        boolean available, String unifiedDiff, int addedLines, int deletedLines,
        String grantRoot, boolean outsideWorkspace, boolean sensitivePath,
        boolean hasUncommittedGitChanges, String snapshotToken
    ) {
        public FileDiffPreview {
            unifiedDiff = UiBlock.safe(unifiedDiff);
            addedLines = Math.max(0, addedLines);
            deletedLines = Math.max(0, deletedLines);
            grantRoot = UiBlock.safe(grantRoot).trim();
            snapshotToken = UiBlock.safe(snapshotToken).trim();
        }

        public static FileDiffPreview unified(String patch, int added, int deleted) {
            return new FileDiffPreview(true, patch, added, deleted, "", false, false, false, "");
        }

        public static FileDiffPreview missingFallback(
            String grantRoot, boolean outsideWorkspace, boolean sensitivePath,
            boolean hasUncommittedGitChanges, String snapshotToken
        ) {
            return new FileDiffPreview(
                false, "", 0, 0, grantRoot, outsideWorkspace, sensitivePath, hasUncommittedGitChanges, snapshotToken
            );
        }
    }

    /** 统一审批与 Elicitation 卡片纯模型。 */
    public record ApprovalElicitationCard(
        String requestId, long serverEpoch, ApprovalLifecycle lifecycle,
        String title, String subtitle, String command, String cwd,
        boolean humanCheckpoint, List<String> highRiskTokens,
        FileDiffPreview diffPreview, List<ElicitationField> fields,
        boolean sessionGrantAllowed
    ) {
        public ApprovalElicitationCard {
            requestId = UiBlock.safe(requestId).trim();
            lifecycle = lifecycle == null ? ApprovalLifecycle.PENDING : lifecycle;
            title = UiBlock.safe(title).trim();
            subtitle = UiBlock.safe(subtitle).trim();
            command = UiBlock.safe(command).trim();
            cwd = UiBlock.safe(cwd).trim();
            highRiskTokens = copyNonEmpty(highRiskTokens);
            fields = fields == null ? List.of() : List.copyOf(fields);
            sessionGrantAllowed = sessionGrantAllowed && !humanCheckpoint;
        }

        public ApprovalElicitationCard(
            String requestId, long serverEpoch, ApprovalLifecycle lifecycle,
            String title, String subtitle, String command, String cwd,
            boolean humanCheckpoint, List<String> highRiskTokens,
            FileDiffPreview diffPreview, List<ElicitationField> fields
        ) {
            this(
                requestId, serverEpoch, lifecycle, title, subtitle, command, cwd,
                humanCheckpoint, highRiskTokens, diffPreview, fields, !humanCheckpoint
            );
        }

        public boolean isExpiredByRestart(long currentServerEpoch) {
            return lifecycle == ApprovalLifecycle.EXPIRED_BY_RESTART
                || CodexSessionGuard.isApprovalExpiredByRestart(serverEpoch, currentServerEpoch);
        }

        public boolean containsSensitiveField() {
            for (ElicitationField f : fields) {
                if (f != null && f.isEffectivelySensitive()) return true;
            }
            return false;
        }

        /** humanCheckpoint 或显式禁止会话授权的卡片严禁提供「本会话允许」，且必须处于未失效的 PENDING 态。 */
        public boolean canApproveForSession(long currentServerEpoch) {
            return sessionGrantAllowed
                && !humanCheckpoint
                && lifecycle == ApprovalLifecycle.PENDING
                && !isExpiredByRestart(currentServerEpoch);
        }

        public ApprovalElicitationCard expireByRestart() {
            return new ApprovalElicitationCard(
                requestId, serverEpoch, ApprovalLifecycle.EXPIRED_BY_RESTART, title, subtitle,
                command, cwd, humanCheckpoint, highRiskTokens, diffPreview, fields, sessionGrantAllowed
            );
        }

        /** 校验所有必填字段是否已填写；返回缺失字段的标签列表。 */
        public List<String> findMissingRequiredLabels(Map<String, String> answers) {
            List<String> missing = new ArrayList<>();
            for (ElicitationField f : fields) {
                if (f == null || !f.required()) continue;
                String v = answers == null ? "" : UiBlock.safe(answers.get(f.key())).trim();
                if (v.isEmpty()) missing.add(f.label());
            }
            return Collections.unmodifiableList(missing);
        }
    }

    /** 判断字段键名是否属于敏感凭据字段（自动联动 FLAG_SECURE）。 */
    public static boolean looksLikeSensitiveKey(String key) {
        if (key == null || key.isEmpty()) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("password") || lower.contains("passwd") || lower.contains("secret")
            || lower.contains("token") || lower.contains("api_key") || lower.contains("apikey")
            || lower.contains("credential") || lower.contains("private_key")
            || lower.contains("cookie") || lower.contains("auth");
    }

    private static int clampInterval(int sec) {
        if (sec <= 0) return DEFAULT_INTERVAL_SEC;
        return Math.max(MIN_INTERVAL_SEC, Math.min(MAX_INTERVAL_SEC, sec));
    }

    private static List<String> copyNonEmpty(List<String> src) {
        if (src == null || src.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(src.size());
        for (String s : src) {
            if (s != null && !s.trim().isEmpty()) out.add(s.trim());
        }
        return Collections.unmodifiableList(out);
    }
}
