"""R-134 domain route split & ActionChecks shared preflight tests."""

from __future__ import annotations

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import support


_PREFLIGHT_PROBE_JAVA = r"""package com.local.droidhand;

import android.graphics.Rect;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ActionPreflightProbe {
    private static void eq(Object a, Object b, String m) {
        if (a == null ? b != null : !a.equals(b)) throw new AssertionError(m + ": " + a + " != " + b);
    }
    private static void check(boolean cond, String m) { if (!cond) throw new AssertionError(m); }

    public static void main(String[] args) throws Exception {
        verifyPreviewScreenHeaderParityDifference();
        verifyCoordKeyAndPinchPreflight();
        verifyL2GateAndSafetyExclusivity();
        verifyBatchBoundsAndKillSwitch();
        System.out.println("PREFLIGHT_OK");
    }

    private static void verifyPreviewScreenHeaderParityDifference() {
        // Both headers valid -> both single-step and batch adopt header dimensions
        int[] sBoth = ActionChecks.resolvePreviewScreenSize(720, 1280, "1080", "2400", true);
        int[] bBoth = ActionChecks.resolvePreviewScreenSize(720, 1280, "1080", "2400", false);
        eq(sBoth[0] + "x" + sBoth[1], "1080x2400", "single both headers");
        eq(bBoth[0] + "x" + bBoth[1], "1080x2400", "batch both headers");

        // Width-only header present, height missing/invalid:
        // single-step requires paired headers -> keeps BOTH fallback dims
        // batch falls back per-axis -> adopts width, keeps fallback height
        for (String badH : new String[]{null, "", "0", "-5", "abc"}) {
            int[] sW = ActionChecks.resolvePreviewScreenSize(720, 1280, "1080", badH, true);
            int[] bW = ActionChecks.resolvePreviewScreenSize(720, 1280, "1080", badH, false);
            eq(sW[0] + "x" + sW[1], "720x1280", "single width-only must keep paired fallback (" + badH + ")");
            eq(bW[0] + "x" + bW[1], "1080x1280", "batch width-only must update width only (" + badH + ")");
        }

        // Height-only header present, width missing/invalid:
        for (String badW : new String[]{null, "", "0", "nan"}) {
            int[] sH = ActionChecks.resolvePreviewScreenSize(720, 1280, badW, "2400", true);
            int[] bH = ActionChecks.resolvePreviewScreenSize(720, 1280, badW, "2400", false);
            eq(sH[0] + "x" + sH[1], "720x1280", "single height-only must keep paired fallback (" + badW + ")");
            eq(bH[0] + "x" + bH[1], "720x2400", "batch height-only must update height only (" + badW + ")");
        }
    }

    private static void verifyCoordKeyAndPinchPreflight() {
        // resolveCoord raw vs normalized
        eq(ActionChecks.resolveCoord(-1, false, 1080), -1, "raw negative");
        eq(ActionChecks.resolveCoord(0, false, 1080), 0, "raw zero");
        eq(ActionChecks.resolveCoord(540, false, 1080), 540, "raw pixel");
        eq(ActionChecks.resolveCoord(0, true, 1080), 0, "norm 0");
        eq(ActionChecks.resolveCoord(500, true, 1080), 540, "norm 500");
        eq(ActionChecks.resolveCoord(1000, true, 1080), 1079, "norm 1000");
        eq(ActionChecks.resolveCoord(1001, true, 1080), -1, "norm >1000");
        eq(ActionChecks.resolveCoord(-1, true, 1080), -1, "norm <0");
        eq(ActionChecks.resolveCoord(500, true, 1), 0, "norm dim=1");
        eq(ActionChecks.resolveCoord(500, true, 0), 0, "norm dim=0");

        // isGlobalAccessibilityKey
        for (String g : new String[]{
                "back", "HOME", " recents ", "recent", "notifications", "notification",
                "quick_settings", "quicksettings", "power", "power_dialog", "lock", "lock_screen"}) {
            check(ActionChecks.isGlobalAccessibilityKey(g), "global key: " + g);
        }
        for (String ng : new String[]{null, "", "enter", "delete", "tab", "dpad_down"}) {
            check(!ActionChecks.isGlobalAccessibilityKey(ng), "non-global key: " + ng);
        }

        // resolvePinchDistances
        int[] explicit = ActionChecks.resolvePinchDistances(2.0f, 90, 210);
        eq(explicit[0] + "," + explicit[1], "90,210", "explicit pinch distances win");
        int[] zoomIn = ActionChecks.resolvePinchDistances(2.5f, -1, -1);
        eq(zoomIn[0] + "," + zoomIn[1], "100,250", "scale >= 1");
        int[] zoomInCap = ActionChecks.resolvePinchDistances(12.0f, -1, -1);
        eq(zoomInCap[0] + "," + zoomInCap[1], "100,800", "scale >= 1 capped at 800");
        int[] zoomOut = ActionChecks.resolvePinchDistances(0.5f, -1, -1);
        eq(zoomOut[0] + "," + zoomOut[1], "300,150", "scale < 1");
        int[] zoomOutMin = ActionChecks.resolvePinchDistances(0.01f, -1, -1);
        eq(zoomOutMin[0] + "," + zoomOutMin[1], "300,20", "scale < 1 floored at 20");
        int[] defDist = ActionChecks.resolvePinchDistances(0.0f, -1, -1);
        eq(defDist[0] + "," + defDist[1], "120,260", "default pinch distances");
    }

    private static void verifyL2GateAndSafetyExclusivity() {
        Rect bounds = new Rect(100, 200, 300, 400);

        // Normal policy on high-risk text passes without confirmation
        JSONObject normalPass = ActionChecks.checkL2Gate(
                null, 0, "tap", "确认支付", bounds, "normal", false, "", null, true);
        eq(normalPass, null, "normal policy passes");

        // Dry-run returns preview without issuing a confirmation token, even with service == null
        JSONObject dry = ActionChecks.checkL2Gate(
                null, 0, "tap", "设置", bounds, "normal", true, "", null, true);
        check(dry != null, "dry_run must intercept");
        eq(dry.optString("error", ""), "dry_run_preview", "dry_run error");
        check(!dry.optBoolean("executed", true), "dry_run executed=false");
        check(dry.optString("confirm_token", "").isEmpty(), "dry_run issues no confirm_token");

        // Safe policy on high-risk text issues a single-use token bound to (display, action, targetDigest)
        JSONObject req = ActionChecks.checkL2Gate(
                null, 0, "tap", "确认支付", bounds, "safe", false, "", null, true);
        check(req != null, "safe high-risk must require confirmation");
        eq(req.optString("error", ""), "confirmation_required", "confirmation_required");
        String tok = req.optString("confirm_token", "");
        check(tok.length() >= 16, "issued confirm_token present");

        // Wrong display / wrong action / wrong target rejected without consuming token
        check(ActionChecks.checkL2Gate(
                null, 2, "tap", "确认支付", bounds, "safe", false, tok, null, true) != null,
                "wrong display rejected");
        check(ActionChecks.checkL2Gate(
                null, 0, "longpress", "确认支付", bounds, "safe", false, tok, null, true) != null,
                "wrong action rejected");
        check(ActionChecks.checkL2Gate(
                null, 0, "tap", "确认删除", bounds, "safe", false, tok, null, true) != null,
                "wrong target rejected");

        // Matching display+action+target consumes token ONCE
        JSONObject ok = ActionChecks.checkL2Gate(
                null, 0, "tap", "确认支付", bounds, "safe", false, tok, null, true);
        eq(ok, null, "matching confirm_token accepted once");

        // Replaying the same token must be rejected (SafetyPolicy single-use guarantee)
        JSONObject replay = ActionChecks.checkL2Gate(
                null, 0, "tap", "确认支付", bounds, "safe", false, tok, null, true);
        check(replay != null && "confirmation_required".equals(replay.optString("error", "")),
                "replayed confirm_token must be rejected");
    }

    private static void verifyBatchBoundsAndKillSwitch() throws Exception {
        // 0 / 1 / 50 / 51 step boundaries
        eq(BatchExecutor.validateSteps(null).optString("error", ""), "invalid_json", "null body");
        eq(BatchExecutor.validateSteps(new JSONObject()).optString("error", ""), "missing_steps", "missing steps");
        eq(BatchExecutor.validateSteps(new JSONObject().put("steps", new JSONArray())).optString("error", ""),
                "missing_steps", "0 steps");

        JSONArray one = new JSONArray().put(new JSONObject().put("op", "wait_for"));
        eq(BatchExecutor.validateSteps(new JSONObject().put("steps", one)), null, "1 step allowed");

        JSONArray fifty = new JSONArray();
        for (int i = 0; i < 50; i++) fifty.put(new JSONObject().put("op", "wait_for"));
        eq(BatchExecutor.validateSteps(new JSONObject().put("steps", fifty)), null, "50 steps allowed");

        JSONArray fiftyOne = new JSONArray();
        for (int i = 0; i < 51; i++) fiftyOne.put(new JSONObject().put("op", "wait_for"));
        JSONObject tooMany = BatchExecutor.validateSteps(new JSONObject().put("steps", fiftyOne));
        check(tooMany != null, "51 steps rejected");
        eq(tooMany.optString("error", ""), "too_many_steps", "too_many_steps error");
        eq(tooMany.optInt("max_steps", -1), 50, "max_steps=50");
        eq(tooMany.optInt("count", -1), 51, "count=51");

        // Kill switch short-circuits BatchExecutor before any step runs
        SafetyPolicy.setKillSwitchActive(true);
        try {
            JSONObject ks = BatchExecutor.executeBatch(null, null, new JSONObject().put("steps", one));
            eq(ks.optString("error", ""), "kill_switch_active", "kill switch blocks batch");
        } finally {
            SafetyPolicy.setKillSwitchActive(false);
        }
        eq(BatchExecutor.executeBatch(null, null, new JSONObject().put("steps", one))
                .optString("error", ""), "missing_context", "null context rejected after kill switch off");
    }
}
"""


class ActionPreflightAndSplitTests(unittest.TestCase):
    def test_domain_route_split_and_safety_policy_exclusivity_contracts(self):
        http_src = (support.JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        batch_src = (support.JAVA_DIR / "BatchExecutor.java").read_text(encoding="utf-8")
        checks_src = (support.JAVA_DIR / "ActionChecks.java").read_text(encoding="utf-8")
        screen_src = (support.JAVA_DIR / "ScreenRoutes.java").read_text(encoding="utf-8")
        app_src = (support.JAVA_DIR / "AppRoutes.java").read_text(encoding="utf-8")

        # HttpServer owns long-lived route delegates once and holds no business handlers
        for field in (
            "private final ManageRoutes manageRoutes;",
            "private final AppRoutes appRoutes;",
            "private final ScreenRoutes screenRoutes;",
            "private final ShotRoutes shotRoutes;",
        ):
            self.assertIn(field, http_src)
        for absent in (
            "screenTap(", "appLaunch(", "clipboardSet(", "checkL2Gate(", "resolveCoord(",
        ):
            self.assertNotIn(f"private JSONObject {absent}", http_src)
            self.assertNotIn(f"private static int {absent}", http_src)

        # BatchExecutor shares ActionChecks preflight with requirePairedScreenHeaders=false
        # and does not duplicate checkL2Gate/resolveCoord/isGlobalAccessibilityKey or token cache
        self.assertNotIn("private static JSONObject checkL2Gate(", batch_src)
        self.assertNotIn("private static int resolveCoord(", batch_src)
        self.assertNotIn("private static boolean isGlobalAccessibilityKey(", batch_src)
        self.assertIn("ActionChecks.checkL2Gate(", batch_src)
        self.assertIn("confirmToken, service, false)", batch_src)
        self.assertIn("ActionChecks.resolveCoord(", batch_src)
        self.assertIn("ActionChecks.isGlobalAccessibilityKey(", batch_src)
        self.assertIn("ActionChecks.resolvePinchDistances(", batch_src)
        self.assertIn('out.put("failed_index", failedIndex);', batch_src)

        # Single-step routes pass requirePairedScreenHeaders=true; SafetyPolicy is sole token owner
        self.assertIn("context, true)", screen_src)
        self.assertIn("context, true)", app_src)
        self.assertIn("SafetyPolicy.checkOrCreateConfirmation(", checks_src)
        for non_owner in (checks_src, batch_src, screen_src, app_src, http_src):
            self.assertNotIn("TOKEN_CACHE", non_owner)
            self.assertNotIn("issueToken(", non_owner)
            self.assertNotIn("consumeMatchingToken(", non_owner)

    def test_action_preflight_jvm_runtime_header_parity_l2_and_batch_bounds(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not javac or not java:
            self.skipTest("javac/java not available")
        with tempfile.TemporaryDirectory() as tmp:
            run_cp, has_android = support.compile_jvm_probe(
                Path(tmp), "ActionPreflightProbe", _PREFLIGHT_PROBE_JAVA, javac=javac,
            )
            if not has_android:
                self.skipTest("android.jar not available for full ActionPreflight JVM probe")
            res = subprocess.run(
                [java, "-cp", run_cp, "com.local.droidhand.ActionPreflightProbe"],
                capture_output=True, text=True, timeout=30, check=False,
            )
            self.assertEqual(res.returncode, 0, f"stdout={res.stdout}\nstderr={res.stderr}")
            self.assertIn("PREFLIGHT_OK", res.stdout)


if __name__ == "__main__":
    unittest.main()
