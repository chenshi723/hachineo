package ha.chi.neo.ui.model;

import java.util.Map;

/**
 * 纯 JVM 契约回归：验证 WelcomeSetupPolicy 在已配置、待验证、瞬时失败、活跃生成与自动重检冷却下的状态判定。
 */
public final class WelcomeSetupPolicyTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    public static void main(String[] args) {
        testKeyAndOtherKeyReady();
        testLoginStatesAndVerifyRequired();
        testActiveRunsSuppressFalseSetup();
        testAutoRecheckCooldown();
        System.out.println("PASS WelcomeSetupPolicyTest (" + checks + " assertions)");
    }

    private static void testKeyAndOtherKeyReady() {
        var keyReady = WelcomeSetupPolicy.resolve(Map.of("keyMode", "key", "otherKey", false), null);
        check(keyReady != null && keyReady.state() == WelcomeSetupPolicy.State.READY,
            "keyMode=key resolves READY without login probe");

        var otherKeyReady = WelcomeSetupPolicy.resolve(Map.of("keyMode", "none", "otherKey", true), null);
        check(otherKeyReady != null && otherKeyReady.state() == WelcomeSetupPolicy.State.READY,
            "otherKey=true resolves READY");

        var unconfigured = WelcomeSetupPolicy.resolve(Map.of("keyMode", "none", "otherKey", false), null);
        check(unconfigured != null && unconfigured.state() == WelcomeSetupPolicy.State.NEEDS_SETUP,
            "keyMode=none & otherKey=false resolves NEEDS_SETUP");

        check(WelcomeSetupPolicy.resolve(null, null) == null && WelcomeSetupPolicy.resolve(Map.of(), null) == null,
            "empty statusMap returns null");
    }

    private static void testLoginStatesAndVerifyRequired() {
        Map<String, Object> loginStatus = Map.of("keyMode", "login", "otherKey", false, "busy", false, "running", 0);

        var loggedIn = WelcomeSetupPolicy.resolve(loginStatus, Map.of("loggedIn", true));
        check(loggedIn != null && loggedIn.state() == WelcomeSetupPolicy.State.READY,
            "login mode with loggedIn=true resolves READY");

        check(WelcomeSetupPolicy.resolve(loginStatus, Map.of("loggedIn", false, "unknown", true)) == null,
            "unknown=true returns null to avoid false unconfigured card");
        check(WelcomeSetupPolicy.resolve(loginStatus, Map.of("loggedIn", false, "stale", true)) == null,
            "stale=true returns null to avoid false unconfigured card");
        check(WelcomeSetupPolicy.resolve(loginStatus, null) == null,
            "missing loginMap returns null");

        var verify = WelcomeSetupPolicy.resolve(loginStatus, Map.of(
            "loggedIn", false,
            "verificationRequired", true,
            "verifyUrl", "https://accounts.google.com/v3/signin/challenge"
        ));
        check(verify != null && verify.state() == WelcomeSetupPolicy.State.VERIFY_REQUIRED
                && "https://accounts.google.com/v3/signin/challenge".equals(verify.verifyUrl()),
            "verificationRequired=true resolves VERIFY_REQUIRED with verifyUrl instead of NEEDS_SETUP");

        var needsLogin = WelcomeSetupPolicy.resolve(loginStatus, Map.of("loggedIn", false, "verificationRequired", false));
        check(needsLogin != null && needsLogin.state() == WelcomeSetupPolicy.State.NEEDS_SETUP,
            "loggedIn=false without verificationRequired & idle resolves NEEDS_SETUP");
    }

    private static void testActiveRunsSuppressFalseSetup() {
        Map<String, Object> busyStatus = Map.of("keyMode", "login", "otherKey", false, "busy", true, "running", 3);
        check(WelcomeSetupPolicy.resolve(busyStatus, Map.of("loggedIn", false, "verificationRequired", true)) == null,
            "active running sessions suppress flipping welcome status to unready during transient probe");
        check(WelcomeSetupPolicy.resolve(busyStatus, Map.of("loggedIn", false)) == null,
            "busy login status with loggedIn=false returns null instead of NEEDS_SETUP");

        check(!WelcomeSetupPolicy.shouldShowSetupBox(true, true, WelcomeSetupPolicy.State.NEEDS_SETUP, true),
            "shouldShowSetupBox hides card while active runs are generating");
        check(!WelcomeSetupPolicy.shouldShowSetupBox(true, true, WelcomeSetupPolicy.State.VERIFY_REQUIRED, true),
            "shouldShowSetupBox hides verify card while active runs are generating");
        check(!WelcomeSetupPolicy.shouldShowSetupBox(true, true, WelcomeSetupPolicy.State.READY, false),
            "shouldShowSetupBox hides card when READY");
        check(!WelcomeSetupPolicy.shouldShowSetupBox(false, true, WelcomeSetupPolicy.State.NEEDS_SETUP, false),
            "shouldShowSetupBox hides card on non-blank conversation");
        check(!WelcomeSetupPolicy.shouldShowSetupBox(true, false, WelcomeSetupPolicy.State.NEEDS_SETUP, false),
            "shouldShowSetupBox hides card before status is known");
        check(WelcomeSetupPolicy.shouldShowSetupBox(true, true, WelcomeSetupPolicy.State.NEEDS_SETUP, false),
            "shouldShowSetupBox shows NEEDS_SETUP on blank idle conversation");
        check(WelcomeSetupPolicy.shouldShowSetupBox(true, true, WelcomeSetupPolicy.State.VERIFY_REQUIRED, false),
            "shouldShowSetupBox shows VERIFY_REQUIRED on blank idle conversation");
    }

    private static void testAutoRecheckCooldown() {
        long cd = WelcomeSetupPolicy.AUTO_RECHECK_COOLDOWN_MS;
        check(!WelcomeSetupPolicy.shouldAutoRecheck(true, true, WelcomeSetupPolicy.State.READY, 10_000L, 0L, cd),
            "READY state never triggers auto-recheck");
        check(!WelcomeSetupPolicy.shouldAutoRecheck(true, false, WelcomeSetupPolicy.State.NEEDS_SETUP, 10_000L, 0L, cd),
            "unknown status does not trigger auto-recheck");
        check(!WelcomeSetupPolicy.shouldAutoRecheck(false, true, WelcomeSetupPolicy.State.NEEDS_SETUP, 10_000L, 0L, cd),
            "untriggered call does not recheck");
        check(!WelcomeSetupPolicy.shouldAutoRecheck(true, true, WelcomeSetupPolicy.State.NEEDS_SETUP, 14_999L, 10_000L, cd),
            "within cooldown does not recheck");
        check(WelcomeSetupPolicy.shouldAutoRecheck(true, true, WelcomeSetupPolicy.State.NEEDS_SETUP, 15_000L, 10_000L, cd),
            "past cooldown triggers recheck for NEEDS_SETUP");
        check(WelcomeSetupPolicy.shouldAutoRecheck(true, true, WelcomeSetupPolicy.State.VERIFY_REQUIRED, 15_000L, 10_000L, cd),
            "past cooldown triggers recheck for VERIFY_REQUIRED");
    }
}
