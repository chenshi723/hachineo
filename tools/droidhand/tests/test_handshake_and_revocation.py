# SPDX-License-Identifier: Apache-2.0
"""Protocol v3 handshake negotiation, single-use confirmation, and immediate revocation tests."""

from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import app_memory
from droidhand_lib import client as dh_client
from tests.support import compile_jvm_probe

_JAVA_PROBE = r"""
package com.local.droidhand;

import org.json.JSONObject;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class HandshakeRevocationProbe {
    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        // 1. ProtectedPackages protects current caller and self package
        check(ProtectedPackages.SYSTEM_BLOCKED_PACKAGES.contains("com.local.droidhand"), "self blocked");
        check(ProtectedPackages.isBlockedOrProtected(null, "com.acme.caller", "com.acme.caller"), "caller blocked");
        check(!ProtectedPackages.isBlockedOrProtected(null, "com.acme.caller", "com.example.app"), "normal allowed");

        // 2. Dry-run preview marks waiting_user + executed=false and never issues token
        JSONObject dry = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "立即支付", "safe", true, null);
        check(dry != null && "dry_run_preview".equals(dry.optString("error")), "dry_run error");
        check("waiting_user".equals(dry.optString("status")), "dry_run waiting_user");
        check(!dry.optBoolean("executed", true), "dry_run executed=false");
        check(dry.optString("confirm_token", "").isEmpty(), "dry_run no token");

        // 3. Single-use per-scope confirmation: 1st use succeeds, 2nd reuse fails, cross-scope fails
        JSONObject req1 = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "立即支付", "safe", false, null);
        check(req1 != null && "confirmation_required".equals(req1.optString("error")), "req1 error");
        check("waiting_user".equals(req1.optString("status")), "req1 waiting_user");
        check(!req1.optBoolean("executed", true), "req1 executed=false");
        String tok1 = req1.optString("confirm_token", "");
        check(!tok1.isEmpty(), "req1 issued token");

        // Cross-action reuse must fail
        JSONObject crossAction = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "longpress", "立即支付", "safe", false, tok1);
        check(crossAction != null && "confirmation_required".equals(crossAction.optString("error")), "cross action rejected");

        // First valid consume succeeds (returns null)
        JSONObject okUse = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "立即支付", "safe", false, tok1);
        check(okUse == null, "first valid consume passes");

        // Second reuse of same token MUST fail (never extends to session)
        JSONObject secondUse = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "立即支付", "safe", false, tok1);
        check(secondUse != null && "confirmation_required".equals(secondUse.optString("error")), "reuse rejected");

        // 4. Immediate revocation on service disconnect / kill_switch; reconnect never restores old token
        JSONObject req2 = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "确认删除", "safe", false, null);
        String tok2 = req2.optString("confirm_token", "");
        check(!tok2.isEmpty(), "req2 issued token");
        long epochBefore = SafetyPolicy.getRevocationEpoch();
        SafetyPolicy.revokeAllConfirmTokens("service_disconnect");
        check(SafetyPolicy.getRevocationEpoch() > epochBefore, "revocation epoch advanced");
        check(SafetyPolicy.pendingConfirmTokenCount() == 0, "tokens cleared");
        JSONObject afterRevoke = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "确认删除", "safe", false, tok2);
        check(afterRevoke != null && "confirmation_required".equals(afterRevoke.optString("error")), "revoked token rejected");

        JSONObject req3 = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "确认转账", "safe", false, null);
        String tok3 = req3.optString("confirm_token", "");
        SafetyPolicy.setKillSwitchActive(true);
        SafetyPolicy.setKillSwitchActive(false);
        JSONObject afterKs = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "tap", "确认转账", "safe", false, tok3);
        check(afterKs != null && "confirmation_required".equals(afterKs.optString("error")), "kill_switch revoked token stays dead");

        // 5. Handshake negotiation: mutually proven owned subset, legacy conservative, bad versions rejected
        Map<String, Boolean> srv = new HashMap<>();
        srv.put("screen_read", true);
        srv.put("screenshot", true);
        srv.put("joint_action", true);
        srv.put("vscreen", false);
        srv.put("unowned_magic", true);

        Set<String> cli = new HashSet<>(Arrays.asList("screen_read", "vscreen", "unowned_magic"));
        JSONObject modern = SafetyPolicy.negotiateHandshake(3, cli, srv);
        check(modern.optBoolean("ok"), "modern ok");
        check(modern.optInt("protocolVersion", 0) == 3, "modern v3");
        check(HttpServer.BUILD_ID.equals(modern.optString("buildId")), "modern buildId");
        JSONObject mf = modern.optJSONObject("features");
        check(mf.optBoolean("screen_read"), "modern screen_read true");
        check(!mf.optBoolean("screenshot"), "modern screenshot false (client absent)");
        check(!mf.optBoolean("vscreen"), "modern vscreen false (server false)");
        check(!mf.has("unowned_magic"), "unowned feature dropped");

        JSONObject legacy = SafetyPolicy.negotiateHandshake(2, null, srv);
        check(legacy.optBoolean("ok") && legacy.optBoolean("legacyClient"), "legacy ok");
        JSONObject lf = legacy.optJSONObject("features");
        check(lf.optBoolean("screen_read"), "legacy screen_read true");
        check(!lf.optBoolean("joint_action"), "legacy joint_action disabled by default");

        JSONObject badFuture = SafetyPolicy.negotiateHandshake(99, Collections.<String>emptySet(), srv);
        check(!badFuture.optBoolean("ok") && "unsupported".equals(badFuture.optString("status")), "future protocol rejected");
        JSONObject badZero = SafetyPolicy.negotiateHandshake(0, Collections.<String>emptySet(), srv);
        check(!badZero.optBoolean("ok") && "unsupported".equals(badZero.optString("status")), "zero protocol rejected");

        // 6. SafetyPolicy.handshake + checkRequestGate + BridgeRoutes HTTP status mapping
        JSONObject hsBody = new JSONObject()
                .put("protocolVersion", 3)
                .put("buildId", "py-probe-v3")
                .put("connection_id", "dh-e2e-1")
                .put("features", new JSONObject().put("screen_read", true).put("vscreen", true).put("unknown_x", true));
        JSONObject hsOk = SafetyPolicy.handshake(hsBody, srv);
        check(hsOk.optBoolean("ok") && "dh-e2e-1".equals(hsOk.optString("connection_id")), "SafetyPolicy.handshake ok");
        check(SafetyPolicy.activeHandshakeCount() >= 1, "activeHandshakeCount >= 1");
        long epHs = hsOk.optLong("revocation_epoch", 0L);

        BridgeParams.Query emptyQ = BridgeParams.Query.parse("/screen/tree");
        JSONObject disGate = SafetyPolicy.checkRequestGate(emptyQ, new JSONObject()
                .put("connection_id", "dh-e2e-1").put("request_id", "r-vscreen").put("revocation_epoch", epHs), "vscreen", false);
        check(disGate != null && "capability_disabled".equals(disGate.optString("error"))
                && BridgeRoutes.statusForResponse(disGate) == 403, "disabled capability 403");

        JSONObject okGate = SafetyPolicy.checkRequestGate(emptyQ, new JSONObject()
                .put("connection_id", "dh-e2e-1").put("request_id", "r-once").put("revocation_epoch", epHs), "screen_read", false);
        check(okGate == null, "valid gate allowed");

        JSONObject dupGate = SafetyPolicy.checkRequestGate(emptyQ, new JSONObject()
                .put("connection_id", "dh-e2e-1").put("request_id", "r-once").put("revocation_epoch", epHs), "screen_read", false);
        check(dupGate != null && "duplicate_request_id".equals(dupGate.optString("error"))
                && BridgeRoutes.statusForResponse(dupGate) == 409, "duplicate request_id 409");

        SafetyPolicy.revokeAllConfirmTokens("background");
        check(SafetyPolicy.activeHandshakeCount() == 0, "active handshakes cleared on revoke");
        JSONObject revGate = SafetyPolicy.checkRequestGate(emptyQ, new JSONObject()
                .put("connection_id", "dh-e2e-1").put("request_id", "r-new").put("revocation_epoch", epHs), "screen_read", false);
        check(revGate != null && "session_revoked".equals(revGate.optString("error"))
                && BridgeRoutes.statusForResponse(revGate) == 401, "revoked session 401");

        System.out.println("JAVA_HANDSHAKE_REVOCATION_OK");
    }
}
"""


class HandshakeAndRevocationTests(unittest.TestCase):
    def test_java_handshake_single_use_and_revocation_on_jvm(self):
        javac = shutil.which("javac")
        java = shutil.which("java")
        if not javac or not java:
            self.skipTest("javac/java not available")
        with tempfile.TemporaryDirectory() as tmp:
            cp, has_android = compile_jvm_probe(
                Path(tmp),
                "HandshakeRevocationProbe",
                _JAVA_PROBE,
                javac=javac,
                full_android=True,
            )
            if not has_android:
                self.skipTest("android.jar not available for full Java probe")
            proc = subprocess.run(
                [java, "-cp", cp, "com.local.droidhand.HandshakeRevocationProbe"],
                capture_output=True, text=True, timeout=30, check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            self.assertIn("JAVA_HANDSHAKE_REVOCATION_OK", proc.stdout)

    def test_python_handshake_caller_guard_and_lease_redaction(self):
        srv = {
            "protocolVersion": 3,
            "buildId": "droidhand-bridge-1.3.3-p3",
            "features": {"screen_read": True, "joint_action": True, "unowned_x": True},
        }
        modern = dh_client.negotiate_bridge_handshake(srv, {"screen_read": True, "unowned_x": True})
        self.assertTrue(modern["ok"])
        self.assertTrue(modern["features"]["screen_read"])
        self.assertFalse(modern["features"]["joint_action"])
        self.assertNotIn("unowned_x", modern["features"])

        legacy = dh_client.negotiate_bridge_handshake({"protocol": 2, "version": "1.2.2"})
        self.assertTrue(legacy["ok"])
        self.assertTrue(legacy["legacyPeer"])
        self.assertTrue(legacy["features"]["screen_read"])
        self.assertFalse(legacy["features"]["joint_action"])
        self.assertFalse(legacy["features"]["vscreen"])

        for bad in (None, {}, {"protocolVersion": 99, "buildId": "x"}, {"protocolVersion": 3, "buildId": "", "features": {}}):
            res = dh_client.negotiate_bridge_handshake(bad)
            self.assertFalse(res["ok"])
            self.assertEqual(res["status"], "unsupported")

        self.assertTrue(dh_client.is_uia_blocked_package("com.my.caller", current_caller="com.my.caller"))
        self.assertTrue(app_memory.is_protected_or_host("com.my.caller", current_caller="com.my.caller"))
        redacted = dh_client.redact_secrets({"lease_token": "sec123", "note": "X-DroidHand-Lease: abc999"})
        self.assertEqual(redacted["lease_token"], "***")
        self.assertNotIn("abc999", redacted["note"])

    def test_mcp_privacy_handshake_caller_guard_and_lease_redaction(self):
        node = shutil.which("node")
        if not node:
            self.skipTest("node not available")
        script = (
            f"import * as p from {json.dumps((ROOT / 'mcp' / 'privacy.mjs').as_uri())};"
            "const m = p.negotiateBridgeHandshake({protocolVersion:3,buildId:'b1',features:{screen_read:true,rogue:true}}, {screen_read:true,rogue:true});"
            "const l = p.negotiateBridgeHandshake({protocol:2,version:'1.2.2'});"
            "const b = p.negotiateBridgeHandshake({protocolVersion:99,buildId:'future'});"
            "const steps = p.sanitizeSteps([{op:'tap',lease_token:'s1','x-droidhand-lease':'s2',x:1}]);"
            "console.log(JSON.stringify({m,l,b,caller:p.isProtectedOrBlocked('com.acme.c','com.acme.c'),steps}));"
        )
        env = dict(os.environ)
        env.pop("NODE_OPTIONS", None)
        proc = subprocess.run([node, "--input-type=module", "-e", script], capture_output=True, text=True, timeout=15, env=env, check=False)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        out = json.loads(proc.stdout.strip())
        self.assertTrue(out["m"]["ok"])
        self.assertTrue(out["m"]["features"]["screen_read"])
        self.assertNotIn("rogue", out["m"]["features"])
        self.assertTrue(out["l"]["ok"] and out["l"]["legacyPeer"] and not out["l"]["features"]["joint_action"])
        self.assertFalse(out["b"]["ok"])
        self.assertEqual(out["b"]["status"], "unsupported")
        self.assertTrue(out["caller"])
        self.assertEqual(out["steps"], [{"op": "tap", "x": 1}])

    def test_live_jvm_http_handshake_gate_and_revocation_with_client(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not javac or not java:
            self.skipTest("javac/java not available")
        server_probe = r"""
package com.local.droidhand;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
public final class LiveHttpHandshakeProbe {
    public static void main(String[] args) throws Exception {
        Map<String, Boolean> srvFeats = new HashMap<>();
        srvFeats.put("screen_read", true); srvFeats.put("screen_tap", true);
        srvFeats.put("intent_open", true); srvFeats.put("vscreen", false);
        BridgeRoutes routes = new BridgeRoutes();
        routes.getPublic("/health", req -> Json.ok().put("protocol", 3).put("protocolVersion", 3)
            .put("buildId", HttpServer.BUILD_ID).put("features", new JSONObject(srvFeats)));
        routes.post("/handshake", req -> SafetyPolicy.handshake(req.body, srvFeats));
        routes.get("/screen/tree", req -> {
            JSONObject g = SafetyPolicy.checkRequestGate(req.query, req.body, "screen_read", false);
            return g != null ? g : Json.ok().put("rev", 1);
        });
        routes.post("/screen/tap", req -> {
            JSONObject g = SafetyPolicy.checkRequestGate(req.query, req.body, "screen_tap", true);
            return g != null ? g : SafetyPolicy.tagExecuted(Json.ok().put("tapped", true));
        });
        routes.post("/intent/start", req -> {
            JSONObject g = SafetyPolicy.checkRequestGate(req.query, req.body, "intent_open", true);
            return g != null ? g : Json.ok().put("status", "prefilled").put("executed", false);
        });
        routes.get("/vscreen/status", req -> {
            JSONObject g = SafetyPolicy.checkRequestGate(req.query, req.body, "vscreen", false);
            return g != null ? g : Json.ok();
        });
        routes.getOrPost("/kill_switch", req -> {
            if ("POST".equals(req.method)) SafetyPolicy.setKillSwitchActive(BridgeParams.boolParam(req.body, req.query, "active", true));
            return Json.ok().put("active", SafetyPolicy.isKillSwitchActive());
        });
        ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 8, 5, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
        HttpServer http = new HttpServer("live-tok", routes, srv.getLocalPort(), pool, null, () -> {}, () -> {}, 2000L, 2000L, 3000L, 200L);
        Thread acc = new Thread(() -> { while (!srv.isClosed()) { try { Socket c = srv.accept(); pool.execute(() -> http.handle(c)); } catch (IOException ignored) { break; } } });
        acc.setDaemon(true); acc.start();
        System.out.println("PORT=" + srv.getLocalPort()); System.out.flush();
        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        srv.close(); pool.shutdown();
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            cp, has_android = compile_jvm_probe(Path(tmp), "LiveHttpHandshakeProbe", server_probe, javac=javac, full_android=True)
            if not has_android:
                self.skipTest("android.jar not available")
            proc = subprocess.Popen([java, "-cp", cp, "com.local.droidhand.LiveHttpHandshakeProbe"],
                                    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                line = proc.stdout.readline().strip()
                self.assertTrue(line.startswith("PORT="), line)
                port = int(line.split("=", 1)[1])
                c = dh_client.Client(f"http://127.0.0.1:{port}", "live-tok")
                try:
                    hs = c.handshake()
                    self.assertTrue(hs["ok"] and hs["features"]["screen_tap"] and not hs["features"]["vscreen"])
                    self.assertEqual(c.json("/vscreen/status")["error"], "capability_disabled")
                    open_res = c.json("/intent/start", "POST", {"uri": "https://example.com"})
                    self.assertEqual(open_res["status"], "prefilled")
                    self.assertIs(open_res["executed"], False)
                    tap_res = c.json("/screen/tap", "POST", {"x": 1, "y": 2, "request_id": "fixed-jvm-1"})
                    self.assertTrue(tap_res["ok"] and tap_res["executed"])
                    dup = c.json("/screen/tap", "POST", {"x": 1, "y": 2, "request_id": "fixed-jvm-1"})
                    self.assertEqual(dup["error"], "duplicate_request_id")
                    c.json("/kill_switch", "POST", {"active": True})
                    c.json("/kill_switch", "POST", {"active": False})
                    # Direct probe bypassing client cache confirms server invalidated old session & rejects replay
                    c2 = dh_client.Client(f"http://127.0.0.1:{port}", "live-tok")
                    stale = c2.json("/screen/tap", "POST", {"connection_id": hs["connection_id"], "revocation_epoch": hs["revocation_epoch"], "x": 1, "y": 2})
                    self.assertEqual(stale["error"], "session_revoked")
                    c2.handshake()
                    replay = c2.json("/screen/tap", "POST", {"x": 1, "y": 2, "request_id": "fixed-jvm-1"})
                    self.assertEqual(replay["error"], "duplicate_request_id")
                    c2.close()
                finally:
                    c.close()
            finally:
                proc.communicate("\n", timeout=5)


if __name__ == "__main__":
    unittest.main()
