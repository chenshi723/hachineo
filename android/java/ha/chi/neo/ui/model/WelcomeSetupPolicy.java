package ha.chi.neo.ui.model;

import java.util.Map;

/**
 * 纯 JVM 欢迎页「模型与登录就绪」状态判定策略（零 Android 依赖）。
 * 区分未配置（NEEDS_SETUP）与 Google 待验证（VERIFY_REQUIRED），并避免活跃会话生成期间误弹出未配置卡片。
 */
public final class WelcomeSetupPolicy {
    public enum State { READY, NEEDS_SETUP, VERIFY_REQUIRED }

    public record Status(State state, String verifyUrl) {
        public static final Status READY = new Status(State.READY, "");
        public static final Status NEEDS_SETUP = new Status(State.NEEDS_SETUP, "");

        public Status {
            state = state == null ? State.READY : state;
            verifyUrl = UiBlock.safe(verifyUrl);
        }
    }

    public static final long AUTO_RECHECK_COOLDOWN_MS = 5_000L;

    private WelcomeSetupPolicy() {}

    /**
     * 综合 /api/status 与 /api/login/status 响应判定欢迎页卡片状态；
     * 遇到 transient/unknown/stale 或仍有活跃任务在生成时返回 null（保持当前已知状态，避免偶发抖动误翻面）。
     */
    public static Status resolve(Map<String, Object> statusMap, Map<String, Object> loginMap) {
        if (statusMap == null || statusMap.isEmpty()) return null;
        String keyMode = MiniJson.str(statusMap, "keyMode", "");
        boolean otherKey = MiniJson.bool(statusMap, "otherKey", false);
        if ("key".equals(keyMode) || otherKey) return Status.READY;
        if ("login".equals(keyMode)) {
            if (loginMap == null || loginMap.isEmpty()) return null;
            if (MiniJson.bool(loginMap, "unknown", false) || MiniJson.bool(loginMap, "stale", false)) return null;
            if (MiniJson.bool(loginMap, "loggedIn", false)) return Status.READY;
            boolean activeWork = MiniJson.bool(statusMap, "busy", false) || MiniJson.numInt(statusMap, "running", 0) > 0;
            if (activeWork) return null;
            if (MiniJson.bool(loginMap, "verificationRequired", false)) {
                return new Status(State.VERIFY_REQUIRED, MiniJson.str(loginMap, "verifyUrl", ""));
            }
            return Status.NEEDS_SETUP;
        }
        return Status.NEEDS_SETUP;
    }

    public static boolean shouldShowSetupBox(boolean blank, boolean statusKnown, State state, boolean hasActiveRuns) {
        return blank && statusKnown && state != null && state != State.READY && !hasActiveRuns;
    }

    public static boolean shouldAutoRecheck(
        boolean trigger, boolean statusKnown, State state, long nowMs, long lastCheckAtMs, long cooldownMs
    ) {
        return trigger && statusKnown && state != null && state != State.READY
            && (nowMs - lastCheckAtMs) >= Math.max(0L, cooldownMs);
    }
}
