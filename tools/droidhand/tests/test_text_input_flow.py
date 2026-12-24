# SPDX-License-Identifier: Apache-2.0
"""R-140 TextInputFlow orchestration, refusal short-circuit, focus guard, and restore contracts."""

from __future__ import annotations

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

try:
    import support
except ImportError:
    from tests import support


TEXT_INPUT_PROBE_JAVA = r"""package com.local.droidhand;

import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public final class TextInputFlowProbe {

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) throw new AssertionError(msg + ": " + a + " != " + b);
    }

    private static class MockHooks implements TextInputFlow.Hooks {
        final List<String> log = new ArrayList<>();
        final List<TraversalGuard> seenGuards = new ArrayList<>();
        final List<Runnable> delayedTasks = new ArrayList<>();
        final List<Long> delayedMs = new ArrayList<>();

        JSONObject preActionSafety;
        JSONObject postActionSafety;
        JSONObject prePasswordSafety;
        JSONObject postPasswordSafety;
        int actionSafetyCalls;
        int pwdSafetyCalls;

        JSONObject tier1Result = Json.error("set_text_rejected");
        JSONObject tier3Result = Json.ok();
        boolean imeAlreadySelected;
        boolean imeConnectedAfterLease = true;
        JSONObject leaseResult = Json.ok();
        boolean hasImeClient = true;
        boolean hasInputConnection = true;
        JSONObject imeCommitResult = Json.ok();
        boolean imeCommitThrows;
        long frameSeq = 123L;
        long lastEventAt = 456L;
        boolean waitAfterCommitResult = true;

        JSONObject clipboardGetResult;
        JSONObject clipboardSetResult = Json.ok();
        JSONObject pasteResult = Json.ok();
        boolean coreEnterOk = true;
        int tapCount;
        int commitCount;
        int leaseAcquireCount;
        int leaseReleaseCount;
        int clipboardSetCount;

        @Override
        public JSONObject guardActionSafety(int display, int x, int y) {
            actionSafetyCalls++;
            log.add("actionSafety#" + actionSafetyCalls + ":" + display + ":" + x + "," + y);
            return actionSafetyCalls == 1 ? preActionSafety : postActionSafety;
        }

        @Override
        public JSONObject guardPasswordSafety(int display, int x, int y, String filter, boolean raw) {
            pwdSafetyCalls++;
            log.add("pwdSafety#" + pwdSafetyCalls + ":" + display + ":" + x + "," + y);
            return pwdSafetyCalls == 1 ? prePasswordSafety : postPasswordSafety;
        }

        @Override
        public JSONObject tapMain(int x, int y) {
            tapCount++;
            log.add("tapMain:" + x + "," + y);
            return Json.ok();
        }

        @Override
        public JSONObject coreInput(int display, JSONObject payload) {
            String act = payload.optString("action", "");
            String key = payload.optString("key", "");
            log.add("coreInput:" + display + ":" + act + (key.isEmpty() ? "" : ":" + key));
            if ("tap".equals(act)) {
                tapCount++;
                return Json.ok();
            }
            if ("paste".equals(key)) {
                return pasteResult;
            }
            if ("enter".equals(key)) {
                return coreEnterOk ? Json.ok() : Json.error("enter_failed");
            }
            return Json.ok();
        }

        @Override
        public boolean waitForFocus(long timeoutMs) {
            log.add("waitForFocus:" + timeoutMs);
            return true;
        }

        @Override
        public <T> T runA11y(TextInputFlow.WorkerTask<T> task, TraversalGuard guard, long timeoutMs)
                throws Exception {
            seenGuards.add(guard);
            return task.run(guard);
        }

        @Override
        public JSONObject setTextInSnapshot(int display, String text, int px, int py,
                                            String filter, boolean raw, boolean clear,
                                            boolean submit, boolean restoreClipboard,
                                            boolean allowClipboardFallback, TraversalGuard guard) {
            log.add("setText:" + (allowClipboardFallback ? "tier3" : "tier1") + ":" + text);
            return allowClipboardFallback ? tier3Result : tier1Result;
        }

        @Override
        public boolean focusEditableInSnapshot(int display, int px, int py,
                                               String filter, boolean raw, TraversalGuard guard) {
            log.add("focusEditable");
            return true;
        }

        @Override public JSONObject mapA11yException(Throwable t) { return null; }
        @Override public boolean isImeSelectedAndConnected() { return imeAlreadySelected; }
        @Override public boolean isImeConnected() { return imeConnectedAfterLease; }

        @Override
        public JSONObject acquireLease(long leaseMs) {
            leaseAcquireCount++;
            log.add("acquireLease:" + leaseMs);
            return leaseResult;
        }

        @Override
        public void releaseImeLease() {
            leaseReleaseCount++;
            log.add("releaseImeLease");
        }

        @Override
        public TextInputFlow.ImeClient getImeClient() {
            if (!hasImeClient) return null;
            return new TextInputFlow.ImeClient() {
                @Override public boolean hasInputConnection() { return hasInputConnection; }
                @Override
                public JSONObject commitText(String text, boolean clearFirst,
                                             boolean submit, int imeAction) {
                    commitCount++;
                    log.add("commitText:" + text + ":clear=" + clearFirst + ":submit=" + submit);
                    if (imeCommitThrows) throw new RuntimeException("ime_boom");
                    return imeCommitResult;
                }
            };
        }

        @Override
        public long currentFrameSeq(int display) {
            log.add("currentFrameSeq:" + display);
            return frameSeq;
        }

        @Override public long lastAnyEventAtMs() { return lastEventAt; }

        boolean recordWaitAfterImeCommit(int display, long preFrameSeq, long preEventAt, boolean submit) {
            log.add("waitAfterImeCommit:" + display + ":" + preFrameSeq + ":" + submit);
            return waitAfterCommitResult;
        }

        @Override
        public JSONObject clipboardGet() {
            log.add("clipboardGet");
            return clipboardGetResult;
        }

        @Override
        public JSONObject clipboardSet(String text, boolean sensitive) {
            clipboardSetCount++;
            log.add("clipboardSet:" + text + ":sens=" + sensitive);
            return clipboardSetResult;
        }

        @Override
        public void scheduleDelayed(Runnable task, long delayMs) {
            delayedTasks.add(task);
            delayedMs.add(delayMs);
            log.add("scheduleDelayed:" + delayMs);
        }
    }

    private static TextInputFlow makeFlow(MockHooks h) {
        final long[] now = new long[]{1000L};
        return new TextInputFlow(h, h::recordWaitAfterImeCommit, () -> now[0], ms -> now[0] += ms);
    }

    public static void main(String[] args) throws Exception {
        verifyExplicitRefusalsProduceZeroFollowupActions();
        verifyTier1SuccessAndTier3FreshGuardFallback();
        verifyTier2OrderedSequenceAndPostCommitSettle();
        verifyFocusChangeProtectionAndImeLeaseRestore();
        verifyBlindInputFocusGuardClipboardRestoreAndSeqRace();
        System.out.println("TEXT_INPUT_FLOW_OK");
    }

    private static void verifyExplicitRefusalsProduceZeroFollowupActions() throws Exception {
        // 1. Kill switch -> zero calls
        MockHooks hKill = new MockHooks();
        SafetyPolicy.setKillSwitchActive(true);
        try {
            eq(makeFlow(hKill).inputText("hi", 10, 20, true, "", false, 0, false, true, true, true)
                    .optString("error", ""), "kill_switch_active", "kill switch inputText");
            eq(makeFlow(hKill).blindInput("hi", 10, 20, true, true, true, 2)
                    .optString("error", ""), "kill_switch_active", "kill switch blindInput");
            eq(hKill.log.size(), 0, "kill switch must execute zero actions");
        } finally {
            SafetyPolicy.setKillSwitchActive(false);
        }

        // 2. Oversized text -> zero calls
        MockHooks hBig = new MockHooks();
        StringBuilder sb = new StringBuilder(16001);
        for (int i = 0; i < 16001; i++) sb.append('a');
        eq(makeFlow(hBig).inputText(sb.toString(), 10, 20, true, "", false, 0, false, false, true, false)
                .optString("error", ""), "text_too_long", "text_too_long");
        eq(hBig.log.size(), 0, "text_too_long executes zero actions");

        // 3. Pre-input protected / password refusal -> zero tap, zero tiers
        MockHooks hProt = new MockHooks();
        hProt.preActionSafety = Json.error("protected_package_blocked");
        eq(makeFlow(hProt).inputText("abc", 50, 60, true, "", false, 0, false, true, true, true)
                .optString("error", ""), "protected_package_blocked", "pre protected refusal");
        eq(hProt.tapCount, 0, "no tap after protected refusal");
        eq(hProt.leaseAcquireCount, 0, "no IME lease after protected refusal");
        eq(hProt.seenGuards.size(), 0, "no Tier 1/3 after protected refusal");

        MockHooks hPwd = new MockHooks();
        hPwd.prePasswordSafety = Json.error("password_field_refused");
        eq(makeFlow(hPwd).inputText("secret", 50, 60, true, "", false, 0, false, true, true, true)
                .optString("error", ""), "password_field_refused", "pre password refusal");
        eq(hPwd.tapCount, 0, "no tap after pre password refusal");
        eq(hPwd.seenGuards.size(), 0, "no Tier 1/3 after pre password refusal");

        // 4. Tier 1 terminal refusals -> zero Tier 2, zero Tier 3, zero Enter
        for (String termErr : new String[]{"protected_package_blocked", "password_field_refused", "field_disabled"}) {
            MockHooks hT1 = new MockHooks();
            hT1.tier1Result = Json.error(termErr);
            eq(makeFlow(hT1).inputText("abc", -1, -1, false, "", false, 0, false, true, true, true)
                    .optString("error", ""), termErr, "tier1 terminal: " + termErr);
            eq(hT1.leaseAcquireCount, 0, "no IME lease after tier1 " + termErr);
            eq(hT1.seenGuards.size(), 1, "no Tier 3 after tier1 " + termErr);
        }

        // 5. Tier 1 no_editable_field with imeLease=false -> never falls back to Tier 3 paste
        MockHooks hNoEdit = new MockHooks();
        hNoEdit.tier1Result = Json.error("no_editable_field");
        eq(makeFlow(hNoEdit).inputText("abc", -1, -1, false, "", false, 0, false, false, false, false)
                .optString("error", ""), "no_editable_field", "no_editable_field stops");
        eq(hNoEdit.seenGuards.size(), 1, "no Tier 3 on no_editable_field");

        // 6. Tier 2 terminal refusal (password_field_blocked) -> zero Tier 3 + immediate IME lease release
        MockHooks hT2Refuse = new MockHooks();
        hT2Refuse.imeCommitResult = Json.error("password_field_blocked");
        eq(makeFlow(hT2Refuse).inputText("abc", -1, -1, false, "", false, 2, false, true, true, true)
                .optString("error", ""), "password_field_blocked", "tier2 password refusal");
        eq(hT2Refuse.leaseAcquireCount, 1, "lease acquired");
        eq(hT2Refuse.leaseReleaseCount, 1, "lease released immediately on tier2 password refusal");
        eq(hT2Refuse.log.contains("setText:tier3:abc"), false, "no Tier 3 after tier2 password refusal");
    }

    private static void verifyTier1SuccessAndTier3FreshGuardFallback() throws Exception {
        // Tier 1 ok with submit=true triggers Enter fallback when not already submitted
        MockHooks h1 = new MockHooks();
        h1.tier1Result = Json.ok();
        JSONObject r1 = makeFlow(h1).inputText("hello", -1, -1, false, "", false, 3, false, true, true, false);
        check(r1.optBoolean("ok", false), "tier1 ok");
        check(r1.optBoolean("submitted", false), "tier1 submit enter fallback");
        eq(r1.optString("submit_method", ""), "vscreen_enter_key", "submit_method");
        eq(h1.leaseAcquireCount, 0, "tier1 success skips tier2");

        // Tier 1 set_text_rejected + Tier 2 lease denied -> Tier 3 allocates a brand-new TraversalGuard
        MockHooks h3 = new MockHooks();
        h3.tier1Result = Json.error("set_text_rejected");
        h3.leaseResult = Json.error("ime_unavailable");
        h3.tier3Result = Json.ok();
        JSONObject r3 = makeFlow(h3).inputText("hello", -1, -1, false, "", false, 3, false, true, true, true);
        check(r3.optBoolean("ok", false), "tier3 ok");
        check(r3.optBoolean("submitted", false), "tier3 enter fallback");
        eq(h3.seenGuards.size(), 2, "tier1 and tier3 each got a guard");
        check(h3.seenGuards.get(0) != h3.seenGuards.get(1), "tier3 must allocate fresh TraversalGuard");
    }

    private static void verifyTier2OrderedSequenceAndPostCommitSettle() throws Exception {
        MockHooks h = new MockHooks();
        h.tier1Result = Json.error("set_text_rejected");
        h.imeCommitResult = Json.ok();
        JSONObject res = makeFlow(h).inputText("search", 200, 300, false, "", false, 5, true, true, true, false);
        check(res.optBoolean("ok", false), "tier2 ok");
        eq(res.optInt("display", -1), 5, "tier2 echoes display");
        check(res.optBoolean("post_commit_settled", false), "post_commit_settled=true");
        eq(h.leaseAcquireCount, 1, "lease acquired once");
        eq(h.leaseReleaseCount, 0, "successful commit keeps 8s auto-expiring lease");

        int idxLease = h.log.indexOf("acquireLease:8000");
        int idxTap = h.log.indexOf("coreInput:5:tap");
        int idxFocus = h.log.indexOf("waitForFocus:450");
        int idxSeq = h.log.indexOf("currentFrameSeq:5");
        int idxCommit = h.log.indexOf("commitText:search:clear=true:submit=true");
        int idxSettle = h.log.indexOf("waitAfterImeCommit:5:123:true");
        check(0 <= idxLease && idxLease < idxTap && idxTap < idxFocus
                && idxFocus < idxSeq && idxSeq < idxCommit && idxCommit < idxSettle,
                "strict Tier 2 order broken: " + h.log);
    }

    private static void verifyFocusChangeProtectionAndImeLeaseRestore() throws Exception {
        // Focus shifts to protected app after tap -> zero commitText + immediate IME lease release
        MockHooks hShiftProt = new MockHooks();
        hShiftProt.postActionSafety = Json.error("protected_package_blocked");
        JSONObject resProt = makeFlow(hShiftProt).inputText(
                "hi", 100, 100, false, "", false, 2, false, false, true, false);
        eq(resProt.optString("error", ""), "protected_package_blocked", "post-focus protected caught");
        eq(hShiftProt.commitCount, 0, "zero commitText after focus shift to protected");
        eq(hShiftProt.leaseReleaseCount, 1, "IME lease immediately restored after focus-shift refusal");

        // Focus shifts to password field after tap -> zero commitText + immediate IME lease release
        MockHooks hShiftPwd = new MockHooks();
        hShiftPwd.postPasswordSafety = Json.error("password_field_refused");
        // pwdSafety#1 = preInput, #2 = before tap in tryImeInputOrdered, #3 = post-tap!
        // Override checkPasswordSafety via subclass to fail specifically on post-tap (#3)
        MockHooks hPostTapPwd = new MockHooks() {
            @Override
            public JSONObject guardPasswordSafety(int display, int x, int y, String filter, boolean raw) {
                pwdSafetyCalls++;
                log.add("pwdSafety#" + pwdSafetyCalls);
                return pwdSafetyCalls == 3 ? Json.error("password_field_refused") : null;
            }
        };
        JSONObject resPwd = makeFlow(hPostTapPwd).inputText(
                "hi", 100, 100, false, "", false, 2, false, false, true, false);
        eq(resPwd.optString("error", ""), "password_field_refused", "post-tap password caught");
        eq(hPostTapPwd.commitCount, 0, "zero commitText after focus shift to password");
        eq(hPostTapPwd.leaseReleaseCount, 1, "IME lease restored on post-tap password refusal");

        // Exception during commitText -> IME lease still released; pre-existing IME not spuriously released
        MockHooks hEx = new MockHooks();
        hEx.imeCommitThrows = true;
        makeFlow(hEx).tryImeInputOrdered("x", -1, -1, 0, "", false, false, false);
        eq(hEx.leaseReleaseCount, 1, "IME lease released on exception");

        MockHooks hPreExisting = new MockHooks();
        hPreExisting.imeAlreadySelected = true;
        hPreExisting.imeCommitThrows = true;
        makeFlow(hPreExisting).tryImeInputOrdered("x", -1, -1, 0, "", false, false, false);
        eq(hPreExisting.leaseAcquireCount, 0, "no new lease acquired");
        eq(hPreExisting.leaseReleaseCount, 0, "pre-existing IME lease not spuriously released");
    }

    private static void verifyBlindInputFocusGuardClipboardRestoreAndSeqRace() throws Exception {
        // 1. Display 0 blindInput surfaces password_field_blocked (never masks as priv_required)
        MockHooks hMainPwd = new MockHooks();
        hMainPwd.imeCommitResult = Json.error("password_field_blocked");
        eq(makeFlow(hMainPwd).blindInput("p", -1, -1, false, false, false, 0)
                .optString("error", ""), "password_field_blocked", "main blindInput preserves password block");
        eq(hMainPwd.leaseReleaseCount, 1, "main blindInput releases lease on block");

        MockHooks hMainPriv = new MockHooks();
        hMainPriv.leaseResult = Json.error("core_unreachable");
        eq(makeFlow(hMainPriv).blindInput("p", -1, -1, false, false, false, 0)
                .optString("error", ""), "priv_required", "main blindInput returns priv_required when IME unavailable");

        // 2. Virtual blindInput focus shift after tap -> zero clipboardGet/Set/paste
        MockHooks hShift = new MockHooks();
        hShift.postActionSafety = Json.error("protected_package_blocked");
        eq(makeFlow(hShift).blindInput("msg", 120, 240, true, true, true, 4)
                .optString("error", ""), "protected_package_blocked", "blindInput post-tap safety blocks");
        eq(hShift.clipboardSetCount, 0, "zero clipboard writes after blindInput focus shift");
        check(!hShift.log.contains("clipboardGet"), "zero clipboard reads after focus shift");
        check(!hShift.log.contains("coreInput:4:key:paste"), "zero paste after focus shift");

        // 3. Virtual blindInput backup + restore + concurrent clipSeq protection
        MockHooks h1 = new MockHooks();
        h1.clipboardGetResult = Json.ok().put("text", "ORIG_1").put("sensitive", true);
        JSONObject b1 = makeFlow(h1).blindInput("FIRST", 10, 20, true, true, true, 4);
        check(b1.optBoolean("ok", false), "blind1 ok");
        check(b1.optBoolean("submitted", false), "blind1 submitted");
        check(b1.optBoolean("clipboard_restore_scheduled", false), "blind1 restore scheduled");
        eq(h1.delayedTasks.size(), 1, "blind1 scheduled 1 restore task");
        eq(h1.delayedMs.get(0), Long.valueOf(ClipboardHelper.DEFAULT_CLEAR_DELAY_MS), "restore delay matches");

        // Second blindInput bumps VSCREEN_CLIPBOARD_SEQ before first delayed task fires
        MockHooks h2 = new MockHooks();
        h2.clipboardGetResult = Json.ok().put("text", "ORIG_2").put("sensitive", false);
        JSONObject b2 = makeFlow(h2).blindInput("SECOND", 10, 20, false, false, true, 4);
        check(b2.optBoolean("ok", false), "blind2 ok");

        int setsBeforeOldTask = h1.clipboardSetCount;
        h1.delayedTasks.get(0).run(); // Stale clipSeq -> must be ignored!
        eq(h1.clipboardSetCount, setsBeforeOldTask, "stale clipSeq callback must not overwrite newer clipboard");

        h2.delayedTasks.get(0).run(); // Current clipSeq -> restores ORIG_2!
        check(h2.log.contains("clipboardSet:ORIG_2:sens=false"), "latest clipSeq restores backup: " + h2.log);

        // 4. restoreClipboard=false + paste failure STILL clears sensitive clipboard on delay
        MockHooks hClear = new MockHooks();
        hClear.pasteResult = Json.error("paste_failed");
        JSONObject bFail = makeFlow(hClear).blindInput("TEMP_SECRET", -1, -1, false, false, false, 4);
        check(!bFail.optBoolean("ok", true), "paste failure surfaced");
        check(bFail.optBoolean("clipboard_restore_scheduled", false), "cleanup still scheduled on paste failure");
        check(!hClear.log.contains("clipboardGet"), "restoreClipboard=false skips clipboardGet");
        hClear.delayedTasks.get(0).run();
        check(hClear.log.contains("clipboardSet::sens=false"), "delayed cleanup clears clipboard");
    }
}
"""


class TextInputFlowTests(unittest.TestCase):
    def test_text_input_flow_jvm_runtime_contracts(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not javac or not java:
            self.skipTest("JDK javac/java not available")
        with tempfile.TemporaryDirectory() as td:
            cp, has_android = support.compile_jvm_probe(
                Path(td),
                "TextInputFlowProbe",
                TEXT_INPUT_PROBE_JAVA,
                javac=javac,
                full_android=True,
            )
            if not has_android:
                self.skipTest("android.jar not available for TextInputFlow JVM probe")
            proc = subprocess.run(
                [java, "-cp", cp, "com.local.droidhand.TextInputFlowProbe"],
                capture_output=True,
                text=True,
                timeout=30,
                check=False,
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"TextInputFlowProbe failed:\nstdout={proc.stdout}\nstderr={proc.stderr}",
            )
            self.assertIn("TEXT_INPUT_FLOW_OK", proc.stdout)

    def test_text_input_flow_and_input_controller_ownership_boundaries(self):
        flow_code = support.strip_java_comments(
            (support.JAVA_DIR / "TextInputFlow.java").read_text(encoding="utf-8")
        )
        self.assertNotIn(
            "DroidAccessibilityService",
            flow_code,
            "TextInputFlow must depend only on injected hooks, not DroidAccessibilityService",
        )
        self.assertIn("tryImeInputOrdered(", flow_code)
        self.assertIn("VSCREEN_CLIPBOARD_SEQ", flow_code)

        svc_code = support.strip_java_comments(
            (support.JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        )
        self.assertNotIn("tryImeInputOrdered(", svc_code)
        self.assertNotIn("tryEnterKeyFallback(", svc_code)
        self.assertNotIn("VSCREEN_CLIPBOARD_SEQ", svc_code)

        # InputController keeps pure editing/gesture primitives without screenshot/flow/pool ownership
        ic_code = support.strip_java_comments(
            (support.JAVA_DIR / "InputController.java").read_text(encoding="utf-8")
        )
        for forbidden in ("takeScreenshot", "a11yExecutor", "tryImeInputOrdered", "acquireLease", "VscreenManager"):
            self.assertNotIn(forbidden, ic_code, f"InputController must not take over {forbidden}")
        self.assertIn("setTextInSnapshot(", ic_code)
        self.assertIn("focusEditableInSnapshot(", ic_code)


if __name__ == "__main__":
    unittest.main()
