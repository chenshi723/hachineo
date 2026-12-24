# SPDX-License-Identifier: Apache-2.0
"""R-138 VscreenStatus composition and dependency-decoupling contracts."""

from __future__ import annotations

from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

try:
    import support
except ImportError:
    from tests import support


VSCREEN_STATUS_PROBE_JAVA = r"""package com.local.droidhand;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.atomic.AtomicInteger;

public final class VscreenStatusProbe {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(msg + ": " + a + " != " + b);
        }
    }

    private static JSONObject activeBaseStatus(int displayId) throws Exception {
        JSONObject base = Json.ok();
        base.put("service", "droidhand");
        base.put("registered", true);
        base.put("active", true);
        base.put("display_id", displayId);
        base.put("width", 720);
        base.put("height", 1560);
        base.put("density", 280);
        base.put("port", 28901);
        base.put("pid", 4321);
        base.put("frame_seq", 42L);
        base.put("has_frame", true);
        base.put("idle_exit_s", 600L);
        base.put("idle_remaining_s", 512L);
        base.put("slots", new JSONArray().put(new JSONObject().put("display_id", displayId)));
        base.put("core", new JSONObject().put("interactive", true).put("display_state", "on"));
        base.put("display", new JSONObject().put("id", displayId).put("valid", true));
        return base;
    }

    public static void main(String[] args) throws Exception {
        verifyFullStatusParityAndActiveDisplayLookup();
        verifyBriefSkipsWindowQuery();
        verifyOfflineAndErrorStatesSkipWindowQuery();
        verifyNoServiceOrWindowErrorOmitsWindowFields();
        verifyNonPositiveDisplaySkipsWindowQuery();
        verifyNullBaseStatusPassesThrough();
        System.out.println("VSCREEN_STATUS_OK");
    }

    private static void verifyFullStatusParityAndActiveDisplayLookup() throws Exception {
        AtomicInteger winCalls = new AtomicInteger(0);
        AtomicInteger seenDisplay = new AtomicInteger(-1);
        AtomicInteger seenRequested = new AtomicInteger(-1);

        // requestedDisplay=0 (MainActivity / default bridge query) resolves active display_id=7
        JSONObject res = VscreenStatus.compose(
                reqDisp -> {
                    seenRequested.set(reqDisp);
                    return activeBaseStatus(7);
                },
                disp -> {
                    winCalls.incrementAndGet();
                    seenDisplay.set(disp);
                    try {
                        return Json.ok().put("package", "com.android.settings").put("windowCount", 3);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                },
                0,
                false);

        eq(seenRequested.get(), 0, "requestedDisplay forwarded to baseSource");
        eq(winCalls.get(), 1, "full active status queries windowSummary once");
        eq(seenDisplay.get(), 7, "windowSummary uses resolved active display_id");
        check(res.optBoolean("ok", false), "ok preserved");
        check(res.optBoolean("registered", false), "registered preserved");
        check(res.optBoolean("active", false), "active preserved");
        eq(res.optInt("display_id", 0), 7, "display_id preserved");
        eq(res.optInt("width", 0), 720, "width preserved");
        eq(res.optInt("height", 0), 1560, "height preserved");
        eq(res.optInt("density", 0), 280, "density preserved");
        eq(res.optLong("frame_seq", -1L), 42L, "frame_seq preserved");
        check(res.optBoolean("has_frame", false), "has_frame preserved");
        eq(res.optString("package", ""), "com.android.settings", "package attached");
        eq(res.optInt("window_count", -1), 3, "window_count mapped from windowCount");
        check(!res.has("windowCount"), "raw camelCase windowCount must not leak");

        // Empty window fields default cleanly to "" and 0
        JSONObject emptyWin = VscreenStatus.compose(
                reqDisp -> activeBaseStatus(9),
                disp -> {
                    try {
                        return Json.ok();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                },
                9,
                false);
        eq(emptyWin.optString("package", "sentinel"), "", "missing package defaults to empty string");
        eq(emptyWin.optInt("window_count", -1), 0, "missing windowCount defaults to 0");
    }

    private static void verifyBriefSkipsWindowQuery() throws Exception {
        AtomicInteger winCalls = new AtomicInteger(0);
        JSONObject res = VscreenStatus.compose(
                reqDisp -> activeBaseStatus(5),
                disp -> {
                    winCalls.incrementAndGet();
                    return Json.ok();
                },
                5,
                true);

        eq(winCalls.get(), 0, "brief=true must skip windowSummary lookup");
        check(res.optBoolean("active", false), "brief keeps active=true");
        eq(res.optInt("display_id", 0), 5, "brief keeps display_id");
        check(!res.has("package"), "brief must omit package");
        check(!res.has("window_count"), "brief must omit window_count");
    }

    private static void verifyOfflineAndErrorStatesSkipWindowQuery() throws Exception {
        String[] errors = new String[]{
                "", "core_unreachable", "display_mismatch",
                "vscreen_token_mismatch", "vscreen_core_mismatch"
        };
        for (String err : errors) {
            AtomicInteger winCalls = new AtomicInteger(0);
            JSONObject base = Json.ok();
            base.put("service", "droidhand");
            base.put("registered", !err.isEmpty());
            base.put("active", false);
            if (!err.isEmpty()) {
                base.put("display_id", 6);
                base.put("error", err);
            }
            JSONObject res = VscreenStatus.compose(
                    reqDisp -> base,
                    disp -> {
                        winCalls.incrementAndGet();
                        return Json.ok();
                    },
                    0,
                    false);
            eq(winCalls.get(), 0, "inactive state (" + err + ") must not query windowSummary");
            check(!res.has("package"), "inactive state (" + err + ") must omit package");
            check(!res.has("window_count"), "inactive state (" + err + ") must omit window_count");
            if (!err.isEmpty()) {
                eq(res.optString("error", ""), err, "error preserved");
            }
        }
    }

    private static void verifyNoServiceOrWindowErrorOmitsWindowFields() throws Exception {
        // 1. Default window summary with no connected AccessibilityService returns null
        check(VscreenStatus.defaultWindowSummary(5) == null,
                "defaultWindowSummary returns null when service disconnected");
        check(VscreenStatus.defaultWindowSummary(0) == null,
                "defaultWindowSummary returns null for display <= 0");

        JSONObject noSvc = VscreenStatus.compose(
                reqDisp -> activeBaseStatus(5),
                VscreenStatus::defaultWindowSummary,
                5,
                false);
        check(!noSvc.has("package"), "disconnected service omits package");
        check(!noSvc.has("window_count"), "disconnected service omits window_count");

        // 2. Null windowSource
        JSONObject nullSrc = VscreenStatus.compose(
                reqDisp -> activeBaseStatus(5),
                null,
                5,
                false);
        check(!nullSrc.has("package"), "null windowSource omits package");
        check(!nullSrc.has("window_count"), "null windowSource omits window_count");

        // 3. Window query returns ok=false (e.g. no_active_window / protected_package_blocked)
        JSONObject failedWin = VscreenStatus.compose(
                reqDisp -> activeBaseStatus(5),
                disp -> Json.error("protected_package_blocked"),
                5,
                false);
        check(!failedWin.has("package"), "ok=false window result omits package");
        check(!failedWin.has("window_count"), "ok=false window result omits window_count");

        // 4. Window query throws runtime exception -> degraded safely without breaking status
        JSONObject throwingWin = VscreenStatus.compose(
                reqDisp -> activeBaseStatus(5),
                disp -> {
                    throw new IllegalStateException("a11y binder died");
                },
                5,
                false);
        check(throwingWin.optBoolean("active", false), "throwing window keeps active=true");
        eq(throwingWin.optInt("display_id", 0), 5, "throwing window keeps display_id");
        check(!throwingWin.has("package"), "throwing window omits package");
        check(!throwingWin.has("window_count"), "throwing window omits window_count");
    }

    private static void verifyNonPositiveDisplaySkipsWindowQuery() throws Exception {
        AtomicInteger winCalls = new AtomicInteger(0);
        JSONObject res = VscreenStatus.compose(
                reqDisp -> activeBaseStatus(0),
                disp -> {
                    winCalls.incrementAndGet();
                    return Json.ok();
                },
                0,
                false);
        eq(winCalls.get(), 0, "display_id <= 0 must skip windowSummary");
        check(!res.has("package"), "display_id <= 0 omits package");
        check(!res.has("window_count"), "display_id <= 0 omits window_count");
    }

    private static void verifyNullBaseStatusPassesThrough() throws Exception {
        AtomicInteger winCalls = new AtomicInteger(0);
        JSONObject res = VscreenStatus.compose(
                reqDisp -> null,
                disp -> {
                    winCalls.incrementAndGet();
                    return Json.ok();
                },
                0,
                false);
        check(res == null, "null base status passes through");
        eq(winCalls.get(), 0, "null base status skips windowSummary");
    }
}
"""


class VscreenStatusTests(unittest.TestCase):
    def test_vscreen_status_composition_jvm_runtime_contracts(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not javac or not java:
            self.skipTest("JDK javac/java not available")
        with tempfile.TemporaryDirectory() as td:
            cp, has_android = support.compile_jvm_probe(
                Path(td),
                "VscreenStatusProbe",
                VSCREEN_STATUS_PROBE_JAVA,
                javac=javac,
                full_android=True,
            )
            if not has_android:
                self.skipTest("android.jar not available for VscreenStatus JVM probe")
            proc = subprocess.run(
                [java, "-cp", cp, "com.local.droidhand.VscreenStatusProbe"],
                capture_output=True,
                text=True,
                timeout=30,
                check=False,
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"VscreenStatusProbe failed:\nstdout={proc.stdout}\nstderr={proc.stderr}",
            )
            self.assertIn("VSCREEN_STATUS_OK", proc.stdout)

    def test_vscreen_manager_decoupled_from_accessibility_service_and_shared_consumers(self):
        vsm_raw = (support.JAVA_DIR / "VscreenManager.java").read_text(encoding="utf-8")
        vsm_code = support.strip_java_comments(vsm_raw)
        self.assertNotIn(
            "DroidAccessibilityService",
            vsm_code,
            "VscreenManager must not reference DroidAccessibilityService (bidirectional cycle broken)",
        )
        self.assertNotIn(
            "windowSummary",
            vsm_code,
            "windowSummary composition belongs solely in VscreenStatus",
        )
        # VscreenManager.status preserves core slot registration sync and display metrics
        vsm_status = support.extract_java_method(
            vsm_raw, r"JSONObject\s+status\s*\(\s*Context\s+context\s*,\s*int\s+requestedDisplay\s*\)"
        )
        self.assertIn("saveSlotsSet(context, synced, primary)", vsm_status)
        self.assertIn("displayMetrics(context, displayId)", vsm_status)
        self.assertIsNone(
            re.search(r"JSONObject\s+status\s*\([^)]*boolean\s+brief", vsm_code),
            "VscreenManager.status must not carry brief window-decoration flag",
        )

        # Both ManageRoutes (HTTP bridge) and MainActivity share VscreenStatus.query
        manage_raw = (support.JAVA_DIR / "ManageRoutes.java").read_text(encoding="utf-8")
        vscreen_create = support.extract_java_method(
            manage_raw, r"JSONObject\s+vscreenCreate\s*\([^)]*\)"
        )
        vscreen_status = support.extract_java_method(
            manage_raw, r"JSONObject\s+vscreenStatus\s*\([^)]*\)"
        )
        self.assertIn("VscreenStatus.query(context, display)", vscreen_create)
        self.assertIn("VscreenStatus.query(context, display, brief)", vscreen_status)
        self.assertNotIn("VscreenManager.status(", support.strip_java_comments(manage_raw))

        main_raw = (support.JAVA_DIR / "MainActivity.java").read_text(encoding="utf-8")
        refresh_body = support.extract_java_method(
            main_raw, r"void\s+refreshVscreenStatus\s*\(\s*\)"
        )
        self.assertIn("VscreenStatus.query(app, 0)", refresh_body)
        self.assertNotIn("VscreenManager.status(", support.strip_java_comments(main_raw))


if __name__ == "__main__":
    unittest.main()
