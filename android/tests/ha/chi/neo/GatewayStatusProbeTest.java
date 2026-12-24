package ha.chi.neo;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 网关 /api/status 启动探活与引擎身份核验契约单测：
 * 1) HachiNeo (agy)：HTTP 200 直接放行，非 200 返回 RETRY；
 * 2) Codnexture (codex)：强制校验 engine == "codex"，拦截空响应、非 JSON、错误引擎；
 * 3) Tracker 连续命中 BLOCKED 达到阈值后锁定错误原因，RETRY 或 OK 复位计数。
 */
public final class GatewayStatusProbeTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        testVerifyBody();
        testTracker();
        System.out.println("PASS GatewayStatusProbeTest");
    }

    private static void testVerifyBody() {
        check(GatewayStatusProbe.verifyBody(503, "", false).kind == GatewayStatusProbe.RETRY,
            "non-200 returns RETRY for agy");
        check(GatewayStatusProbe.verifyBody(502, "", true).kind == GatewayStatusProbe.RETRY,
            "non-200 returns RETRY for codex");

        check(GatewayStatusProbe.verifyBody(200, "{}", false).kind == GatewayStatusProbe.OK,
            "agy accepts 200 status");

        check(GatewayStatusProbe.verifyBody(200, "{\"app\":\"Codnexture\",\"engine\":\"codex\"}", true).kind == GatewayStatusProbe.OK,
            "codex accepts matching engine=codex");

        check(GatewayStatusProbe.verifyBody(200, "", true).kind == GatewayStatusProbe.BLOCKED,
            "codex blocks empty status body");
        check(GatewayStatusProbe.verifyBody(200, "not-json", true).kind == GatewayStatusProbe.BLOCKED,
            "codex blocks malformed status JSON");
        check(GatewayStatusProbe.verifyBody(200, "[]", true).kind == GatewayStatusProbe.BLOCKED,
            "codex blocks non-object status JSON");
        check(GatewayStatusProbe.verifyBody(200, "{\"app\":\"HachiNeo\",\"engine\":\"antigravity\"}", true).kind == GatewayStatusProbe.BLOCKED,
            "codex blocks mismatched engine");
    }

    private static void testTracker() {
        GatewayStatusProbe.Tracker tracker = new GatewayStatusProbe.Tracker(3);
        AtomicReference<String> blocked = new AtomicReference<>();
        check(!tracker.record(GatewayStatusProbe.Result.blocked("bad-1"), blocked::set) && blocked.get() == null,
            "1st BLOCKED does not latch");
        check(!tracker.record(GatewayStatusProbe.Result.blocked("bad-2"), blocked::set) && blocked.get() == null,
            "2nd BLOCKED does not latch");
        check(!tracker.record(GatewayStatusProbe.Result.retry(), blocked::set) && blocked.get() == null,
            "RETRY resets blocked streak");
        check(!tracker.record(GatewayStatusProbe.Result.blocked("bad-3"), blocked::set) && blocked.get() == null,
            "post-reset 1st BLOCKED does not latch");
        check(!tracker.record(GatewayStatusProbe.Result.blocked("bad-4"), blocked::set) && blocked.get() == null,
            "post-reset 2nd BLOCKED does not latch");
        check(!tracker.record(GatewayStatusProbe.Result.blocked("bad-5"), blocked::set) && "bad-5".equals(blocked.get()),
            "3rd consecutive BLOCKED latches reason");
        check("bad-5".equals(tracker.blockedReason()), "tracker stores latched reason");
        check(tracker.record(GatewayStatusProbe.Result.ok(), blocked::set), "OK returns true");
    }
}
