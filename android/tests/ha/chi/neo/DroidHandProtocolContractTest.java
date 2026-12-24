package ha.chi.neo;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * S3 / F11 宿主侧 Protocol v3 握手协商、受保护宿主表、逐范围单次租约与即时撤销纯逻辑回归。
 * 同时兼容 HachiNeo（agy）与 Codnexture（codex）双变体 Tier-2 矩阵。
 */
public final class DroidHandProtocolContractTest {
    private static int cases;

    private static void check(String label, boolean cond) {
        cases++;
        if (!cond) throw new AssertionError("FAIL: " + label);
    }

    public static void main(String[] args) throws Exception {
        // 1. 宿主 + 历史宿主 + 系统窗口 + 当前调用方全覆盖，同时保持 A11y.isProtectedPackage 既有语义
        check("A11y.isProtectedPackage(ha.chi.neo) remains false", !A11y.isProtectedPackage("ha.chi.neo"));
        for (String pkg : Arrays.asList(
            "ha.chi.neo", "ha.chi.codnexture", "ha.chi.mia", "cc.codroid", "cc.fork.v4",
            "com.android.systemui", "com.local.droidhand", "com.icbc", "keepass2android.keepass2android"
        )) {
            check("protected automation pkg: " + pkg, A11y.isProtectedHostOrAutomationPackage(pkg, "com.custom.caller"));
        }
        check("current caller protected", A11y.isProtectedHostOrAutomationPackage("com.custom.caller", "com.custom.caller"));
        check("normal app allowed", !A11y.isProtectedHostOrAutomationPackage("com.example.normal", "com.custom.caller"));
        check("firstProtectedForAutomation finds caller",
            "com.custom.caller".equals(A11y.firstProtectedForAutomation(
                Arrays.asList("com.example.normal", "com.custom.caller"), "com.custom.caller")));

        // 2. 握手与能力协商：无归属能力默认关闭，旧客户端仅开启双方已证明保守子集
        Map<String, Boolean> srv = new HashMap<>();
        srv.put("device_status", true);
        srv.put("open", true);
        srv.put("screen_read", true);
        srv.put("screen_tap", true);
        srv.put("joint_action", true);
        srv.put("unowned_magic", true);

        Set<String> cli = new HashSet<>(Arrays.asList("device_status", "screen_read", "unowned_magic"));
        DeviceTools.HandshakeResult modern = DeviceTools.negotiateHandshake(3, cli, srv);
        check("modern handshake ok", modern.ok() && modern.protocolVersion() == 3 && !modern.legacyClient());
        check("modern buildId present", DeviceTools.BUILD_ID.equals(modern.buildId()));
        check("modern device_status on", Boolean.TRUE.equals(modern.features().get("device_status")));
        check("modern screen_read on", Boolean.TRUE.equals(modern.features().get("screen_read")));
        check("modern screen_tap off (client absent)", Boolean.FALSE.equals(modern.features().get("screen_tap")));
        check("unowned feature absent", !modern.features().containsKey("unowned_magic"));

        DeviceTools.HandshakeResult legacy = DeviceTools.negotiateHandshake(2, null, srv);
        check("legacy handshake ok", legacy.ok() && legacy.legacyClient() && legacy.protocolVersion() == 2);
        check("legacy device_status on", Boolean.TRUE.equals(legacy.features().get("device_status")));
        check("legacy open on", Boolean.TRUE.equals(legacy.features().get("open")));
        check("legacy screen_tap off", Boolean.FALSE.equals(legacy.features().get("screen_tap")));
        check("legacy joint_action off", Boolean.FALSE.equals(legacy.features().get("joint_action")));

        DeviceTools.HandshakeResult badFuture = DeviceTools.negotiateHandshake(99, Collections.emptySet(), srv);
        check("future version unsupported", !badFuture.ok() && DeviceTools.STATUS_UNSUPPORTED.equals(badFuture.status()));
        DeviceTools.HandshakeResult badZero = DeviceTools.negotiateHandshake(0, Collections.emptySet(), srv);
        check("zero version unsupported", !badZero.ok() && DeviceTools.STATUS_UNSUPPORTED.equals(badZero.status()));

        // 3. 逐范围单次租约：不可越权、不可复用、切后台/断连/停用/急停立即撤销、同 ID 重连拒收
        DeviceTools.LeaseResult unkScope = DeviceTools.grantOneTimeLease("dh-unk", "root_shell", "c1", 1000L, 30_000L);
        check("unknown scope unsupported", !unkScope.ok() && DeviceTools.STATUS_UNSUPPORTED.equals(unkScope.status()));

        DeviceTools.LeaseResult g1 = DeviceTools.grantOneTimeLease("dh-req-1", "screen_read", "c1", 1000L, 30_000L);
        check("grant waiting_user", g1.ok() && DeviceTools.STATUS_WAITING_USER.equals(g1.status()) && !g1.executed());

        DeviceTools.LeaseResult crossScope = DeviceTools.consumeOneTimeLease("dh-req-1", "screen_tap", "c1", 2000L);
        check("cross-scope rejected", !crossScope.ok() && DeviceTools.STATUS_CANCELLED.equals(crossScope.status()));
        DeviceTools.LeaseResult crossConn = DeviceTools.consumeOneTimeLease("dh-req-1", "screen_read", "c2", 2000L);
        check("cross-conn rejected", !crossConn.ok() && DeviceTools.STATUS_CANCELLED.equals(crossConn.status()));

        DeviceTools.LeaseResult firstUse = DeviceTools.consumeOneTimeLease("dh-req-1", "screen_read", "c1", 2000L);
        check("first consume succeeds", firstUse.ok() && DeviceTools.STATUS_SUCCEEDED.equals(firstUse.status()) && firstUse.executed());
        DeviceTools.LeaseResult secondUse = DeviceTools.consumeOneTimeLease("dh-req-1", "screen_read", "c1", 2500L);
        check("second consume rejected (no session extension)", !secondUse.ok() && DeviceTools.STATUS_CANCELLED.equals(secondUse.status()));

        for (String reason : Arrays.asList("background", "downgrade", "exit", "service_disconnect", "user_disable", "kill_switch")) {
            String rid = "dh-rev-" + reason;
            DeviceTools.LeaseResult gr = DeviceTools.grantOneTimeLease(rid, "clipboard_write", "conn-r", 1000L, 30_000L);
            check("grant before " + reason, gr.ok());
            long epBefore = DeviceTools.revocationEpoch();
            DeviceTools.revokeAllLeases(reason);
            check("epoch advances on " + reason, DeviceTools.revocationEpoch() > epBefore);
            DeviceTools.LeaseResult after = DeviceTools.consumeOneTimeLease(rid, "clipboard_write", "conn-r", 1500L);
            check("lease invalid after " + reason, !after.ok() && DeviceTools.STATUS_CANCELLED.equals(after.status()));
            DeviceTools.LeaseResult sameId = DeviceTools.grantOneTimeLease(rid, "clipboard_write", "conn-r", 1600L, 30_000L);
            check("same requestId rejected on reconnect after " + reason,
                !sameId.ok() && "duplicate_request_id".equals(sameId.error()) && DeviceTools.STATUS_CANCELLED.equals(sameId.status()));
        }

        DeviceTools.LeaseResult gTo = DeviceTools.grantOneTimeLease("dh-timeout", "joint_action", "c-to", 1000L, 5000L);
        check("grant timeout lease", gTo.ok());
        DeviceTools.LeaseResult expired = DeviceTools.consumeOneTimeLease("dh-timeout", "joint_action", "c-to", 7000L);
        check("expired lease timed_out", !expired.ok() && DeviceTools.STATUS_TIMED_OUT.equals(expired.status()));

        // 4. 显式结果状态常量完整性
        check("explicit outcome constants",
            "submitted".equals(DeviceTools.STATUS_SUBMITTED)
                && "prefilled".equals(DeviceTools.STATUS_PREFILLED)
                && "waiting_user".equals(DeviceTools.STATUS_WAITING_USER)
                && "succeeded".equals(DeviceTools.STATUS_SUCCEEDED)
                && "cancelled".equals(DeviceTools.STATUS_CANCELLED)
                && "timed_out".equals(DeviceTools.STATUS_TIMED_OUT)
                && "unsupported".equals(DeviceTools.STATUS_UNSUPPORTED));

        // 5. DeviceTools.registerConn + checkConnGate + lease + revokeAllLeases 端到端纯 JVM 合同
        Set<String> e2eCli = new HashSet<>(Arrays.asList("clipboard_write", "open", "unowned_magic"));
        DeviceTools.HandshakeResult e2eNeg = DeviceTools.negotiateHandshake(3, e2eCli, srv);
        long hsEp = DeviceTools.registerConn("conn-e2e", e2eNeg);
        check("registerConn epoch > 0", hsEp > 0L);

        DeviceTools.LeaseResult badCap = DeviceTools.checkConnGate("screen_tap", "conn-e2e", hsEp);
        check("unnegotiated screen_tap rejected", !badCap.ok() && "capability_disabled".equals(badCap.error())
            && DeviceTools.STATUS_UNSUPPORTED.equals(badCap.status()) && !badCap.executed());

        DeviceTools.LeaseResult unknownCap = DeviceTools.checkConnGate("unowned_magic", "conn-e2e", hsEp);
        check("unowned capability rejected", !unknownCap.ok() && "capability_disabled".equals(unknownCap.error()));

        DeviceTools.LeaseResult okGate = DeviceTools.checkConnGate("open", "conn-e2e", hsEp);
        check("negotiated open allowed by conn gate", okGate.ok() && DeviceTools.STATUS_SUCCEEDED.equals(okGate.status()));

        DeviceTools.LeaseResult gOnce = DeviceTools.grantOneTimeLease("r-once-e2e", "open", "conn-e2e", 1000L, 30_000L);
        check("one-time lease granted", gOnce.ok());
        DeviceTools.LeaseResult dupGrant = DeviceTools.grantOneTimeLease("r-once-e2e", "open", "conn-e2e", 1100L, 30_000L);
        check("duplicate request_id rejected", !dupGrant.ok() && "duplicate_request_id".equals(dupGrant.error()));

        DeviceTools.revokeAllLeases("kill_switch");
        DeviceTools.LeaseResult staleGate = DeviceTools.checkConnGate("open", "conn-e2e", hsEp);
        check("revoked connection rejected", !staleGate.ok() && "session_revoked".equals(staleGate.error())
            && DeviceTools.STATUS_CANCELLED.equals(staleGate.status()) && !staleGate.executed());

        // 6. 宿主生命周期即时撤销接线（MainActivity.onStop/onDestroy + GatewayService.onDestroy）
        Path root = Paths.get(System.getProperty("repo.root", "."), "android/java/ha/chi/neo");
        String mainSrc = new String(Files.readAllBytes(root.resolve("MainActivity.java")), StandardCharsets.UTF_8);
        String gwSrc = new String(Files.readAllBytes(root.resolve("GatewayService.java")), StandardCharsets.UTF_8);
        check("MainActivity.onStop revokes background leases", mainSrc.contains("if (!isChangingConfigurations()) DeviceTools.revokeAllLeases(\"background\");"));
        check("MainActivity.onDestroy revokes exit leases", mainSrc.contains("DeviceTools.revokeAllLeases(\"exit\");"));
        check("GatewayService.onDestroy revokes exit leases", gwSrc.contains("DeviceTools.revokeAllLeases(\"exit\");"));

        System.out.println("DroidHandProtocolContractTest OK (" + cases + " cases)");
    }
}
