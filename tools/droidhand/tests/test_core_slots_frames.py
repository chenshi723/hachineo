"""R-135 SlotRegistry & CoreFrames ownership, concurrency, and frame-reclaim tests."""

from __future__ import annotations

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import support


_BASE64_SHIM = """package android.util;
public final class Base64 {
    public static final int NO_WRAP = 2;
    public static String encodeToString(byte[] input, int flags) {
        return java.util.Base64.getEncoder().encodeToString(input);
    }
}
"""

_SLOTS_FRAMES_PROBE_JAVA = r"""package com.local.droidhand;

import android.graphics.Rect;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class CoreSlotsFramesProbe {
    private static void eq(Object a, Object b, String m) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(m + ": " + a + " != " + b);
        }
    }

    private static void check(boolean cond, String m) {
        if (!cond) {
            throw new AssertionError(m);
        }
    }

    private static SlotRegistry.DisplaySlot makeSlot(int id, int w, int h) {
        SlotRegistry.DisplaySlot s = new SlotRegistry.DisplaySlot(w, h, 280, false);
        s.displayId = id;
        return s;
    }

    private static final class RecordingFrameWriter implements CoreFrames.FrameResponseWriter {
        int code = -1;
        JSONObject json;
        String contentType;
        byte[] bytes;
        Map<String, String> headers;
        boolean notModified;
        boolean lastKeepAlive;

        @Override
        public boolean sendJsonKeepAlive(int c, JSONObject payload, boolean ka) {
            code = c; json = payload; lastKeepAlive = ka && c < 400; return lastKeepAlive;
        }

        @Override
        public void sendJson(int c, JSONObject payload) {
            code = c; json = payload; lastKeepAlive = false;
        }

        @Override
        public boolean sendNotModified(Map<String, String> h, boolean ka) {
            code = 304; notModified = true; headers = h; lastKeepAlive = ka; return ka;
        }

        @Override
        public boolean sendBytes(int c, String ct, byte[] b, Map<String, String> h, boolean ka) {
            code = c; contentType = ct; bytes = b; headers = h;
            lastKeepAlive = ka && c < 400;
            return lastKeepAlive;
        }
    }

    public static void main(String[] args) throws Exception {
        verifyParamValidationAndCapacityLimitReleaseOutsideLock();
        verifyNonPrimaryPrimaryAndLastSlotDetachSnapshots();
        verifyConcurrentCallbackAndHttpDestroyRace();
        verifyDestroyWhileEncodingAndLockTimeoutFallback();
        verifyIdlePauseResumeAndDestroyedRejection();
        verifyDrainAllAndRelease();
        verifyCoreFramesSettleCropEtagAndSnapshotPaths();
        System.out.println("SLOTS_FRAMES_OK");
    }

    private static void verifyParamValidationAndCapacityLimitReleaseOutsideLock() throws Exception {
        SlotRegistry.validateDisplayParams(720, 1560, 280);
        for (int[] bad : new int[][]{{319, 720, 280}, {720, 319, 280}, {2561, 1000, 280},
                {2000, 2001, 280}, {720, 1560, 119}, {720, 1560, 641}}) {
            boolean threw = false;
            try {
                SlotRegistry.validateDisplayParams(bad[0], bad[1], bad[2]);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "invalid display params must throw");
        }

        final SlotRegistry reg = new SlotRegistry(2);
        reg.registerSlot(makeSlot(10, 720, 1560));
        reg.registerSlot(makeSlot(20, 720, 1560));
        eq(reg.size(), 2, "2 slots registered");
        eq(reg.primaryDisplayId(), 10, "first registered is primary");

        // Overflow slot must release outside SLOTS_LOCK (verify another thread can query registry during release)
        final SlotRegistry.DisplaySlot extra = makeSlot(30, 720, 1560);
        final AtomicBoolean queriedDuringRelease = new AtomicBoolean(false);
        extra.releaseObserver = new SlotRegistry.ReleaseObserver() {
            @Override
            public void onBeforeAcquireSnapshotLock(SlotRegistry.DisplaySlot slot) {
                CountDownLatch probe = new CountDownLatch(1);
                Thread t = new Thread(() -> {
                    if (reg.size() == 2 && reg.primaryDisplayId() == 10) {
                        queriedDuringRelease.set(true);
                    }
                    probe.countDown();
                });
                t.start();
                try {
                    check(probe.await(1500L, TimeUnit.MILLISECONDS), "SLOTS_LOCK must not be held during overflow release");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void onSnapshotLockResult(SlotRegistry.DisplaySlot slot, boolean acquired) {
                check(acquired, "overflow slot snapshotLock acquired");
            }
        };
        boolean limitHit = false;
        try {
            reg.registerSlot(extra);
        } catch (IllegalStateException e) {
            limitHit = "SLOT_LIMIT_REACHED".equals(e.getMessage());
        }
        check(limitHit, "overflow throws SLOT_LIMIT_REACHED");
        check(extra.destroyed, "overflow slot marked destroyed");
        check(queriedDuringRelease.get(), "SLOTS_LOCK unlocked during overflow resource release");
    }

    private static void verifyNonPrimaryPrimaryAndLastSlotDetachSnapshots() throws Exception {
        SlotRegistry reg = new SlotRegistry(3);
        reg.registerSlot(makeSlot(10, 720, 1560));
        reg.registerSlot(makeSlot(20, 1080, 2340));
        reg.registerSlot(makeSlot(30, 720, 1280));

        // Missing slot leaves registry intact
        SlotRegistry.DetachResult miss = reg.detachAndRelease(99);
        check(!miss.wasRemoved(), "missing slot not removed");
        eq(miss.targetDisplayId, 99, "missing target id");
        eq(miss.remainingSlots, 3, "count unchanged");
        eq(miss.primaryDisplayId, 10, "primary unchanged");

        // Destroy non-primary slot 20 -> primary stays 10
        SlotRegistry.DetachResult nonPrimary = reg.detachAndRelease(20);
        check(nonPrimary.wasRemoved(), "non-primary removed");
        check(!nonPrimary.isEmpty(), "non-primary not empty");
        eq(nonPrimary.targetDisplayId, 20, "removed id 20");
        eq(nonPrimary.remainingSlots, 2, "remaining 2");
        eq(nonPrimary.primaryDisplayId, 10, "primary remains 10");
        check(nonPrimary.removed.destroyed, "non-primary marked destroyed");
        check(!reg.contains(20) && reg.contains(10) && reg.contains(30), "membership after non-primary");

        // Destroy primary slot 10 via requested <= 0 -> promotes 30
        SlotRegistry.DetachResult primaryRes = reg.detachAndRelease(-1);
        check(primaryRes.wasRemoved(), "primary removed");
        eq(primaryRes.targetDisplayId, 10, "resolved primary 10");
        eq(primaryRes.remainingSlots, 1, "remaining 1");
        eq(primaryRes.primaryDisplayId, 30, "promoted primary 30");
        eq(reg.resolveSlot(0).displayId, 30, "default resolves to promoted 30");

        // Destroy last slot 30 -> empty snapshot
        SlotRegistry.DetachResult lastRes = reg.detachAndRelease(30);
        check(lastRes.wasRemoved(), "last slot removed");
        check(lastRes.isEmpty(), "last slot empty");
        eq(lastRes.remainingSlots, 0, "remaining 0");
        eq(lastRes.primaryDisplayId, -1, "primary -1 when empty");
        check(reg.resolveSlot(0) == null, "resolve null when empty");

        // Second destroy on empty registry returns not removed with target -1
        SlotRegistry.DetachResult emptyRes = reg.detachAndRelease(-1);
        check(!emptyRes.wasRemoved(), "empty destroy false");
        eq(emptyRes.targetDisplayId, -1, "empty target -1");
    }

    private static void verifyConcurrentCallbackAndHttpDestroyRace() throws Exception {
        final SlotRegistry reg = new SlotRegistry(3);
        final SlotRegistry.DisplaySlot slot = makeSlot(42, 720, 1560);
        final AtomicInteger releaseCalls = new AtomicInteger(0);
        slot.releaseObserver = new SlotRegistry.ReleaseObserver() {
            @Override
            public void onBeforeAcquireSnapshotLock(SlotRegistry.DisplaySlot s) {
                releaseCalls.incrementAndGet();
            }

            @Override
            public void onSnapshotLockResult(SlotRegistry.DisplaySlot s, boolean acquired) {
            }
        };
        reg.registerSlot(slot);

        final int threads = 8;
        final CountDownLatch startGate = new CountDownLatch(1);
        final CountDownLatch doneGate = new CountDownLatch(threads);
        final AtomicInteger wins = new AtomicInteger(0);
        final AtomicInteger emptyWins = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    startGate.await();
                    SlotRegistry.DetachResult r = reg.detachAndRelease(42);
                    if (r.wasRemoved()) {
                        wins.incrementAndGet();
                        if (r.isEmpty()) {
                            emptyWins.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneGate.countDown();
                }
            });
            t.start();
        }
        startGate.countDown();
        check(doneGate.await(5L, TimeUnit.SECONDS), "concurrent detach completed");
        eq(wins.get(), 1, "exactly one winner across concurrent callback + HTTP destroys");
        eq(emptyWins.get(), 1, "exactly one last-slot shutdown trigger");
        eq(releaseCalls.get(), 1, "releaseSlotResources invoked exactly once");
        check(reg.isEmpty(), "registry empty after race");
    }

    private static void verifyDestroyWhileEncodingAndLockTimeoutFallback() throws Exception {
        // Case A: encoder holds snapshotLock, destroyer detaches outside SLOTS_LOCK and waits until encode finishes
        final SlotRegistry reg = new SlotRegistry(3);
        final SlotRegistry.DisplaySlot s1 = makeSlot(51, 720, 1560);
        final SlotRegistry.DisplaySlot s2 = makeSlot(52, 720, 1560);
        s1.encodedBytes = new byte[]{1, 2, 3};
        s1.encodedCacheKey = "k1";
        reg.registerSlot(s1);
        reg.registerSlot(s2);

        final CountDownLatch enteredRelease = new CountDownLatch(1);
        final CountDownLatch releaseFinished = new CountDownLatch(1);
        final AtomicBoolean sawDestroyedBeforeLock = new AtomicBoolean(false);
        final AtomicBoolean acquiredAfterEncoderReleased = new AtomicBoolean(false);
        final AtomicBoolean encoderReleased = new AtomicBoolean(false);

        s1.releaseObserver = new SlotRegistry.ReleaseObserver() {
            @Override
            public void onBeforeAcquireSnapshotLock(SlotRegistry.DisplaySlot slot) {
                sawDestroyedBeforeLock.set(slot.destroyed);
                enteredRelease.countDown();
            }

            @Override
            public void onSnapshotLockResult(SlotRegistry.DisplaySlot slot, boolean acquired) {
                acquiredAfterEncoderReleased.set(acquired && encoderReleased.get());
            }
        };

        // Simulate in-flight snapshot encoding holding snapshotLock
        s1.snapshotLock.acquire();
        Thread destroyer = new Thread(() -> {
            SlotRegistry.DetachResult r = reg.detachAndRelease(51);
            check(r.wasRemoved() && r.primaryDisplayId == 52, "primary switched to 52");
            releaseFinished.countDown();
        });
        destroyer.start();

        check(enteredRelease.await(2L, TimeUnit.SECONDS), "destroyer reached release outside lock");
        // Verify SLOTS_LOCK is NOT held while destroyer waits on snapshotLock!
        check(!reg.contains(51), "slot 51 already detached while waiting for encoder");
        eq(reg.primaryDisplayId(), 52, "primary already 52 while waiting for encoder");
        check(sawDestroyedBeforeLock.get(), "slot.destroyed=true set before snapshotLock acquire");
        check(releaseFinished.getCount() == 1L, "destroyer blocked on snapshotLock while encoding");

        encoderReleased.set(true);
        s1.snapshotLock.release();
        check(releaseFinished.await(2L, TimeUnit.SECONDS), "destroyer finished after encoder released lock");
        check(acquiredAfterEncoderReleased.get(), "snapshotLock acquired only after encoder finished");
        check(s1.encodedBytes == null && s1.encodedCacheKey == null, "encoded cache cleared");

        // Case B: stuck encoder causes tryAcquire timeout -> no deadlock, acquired=false, refs cleared
        final SlotRegistry.DisplaySlot stuck = makeSlot(53, 720, 1560);
        stuck.snapshotReleaseWaitMs = 60L;
        stuck.encodedBytes = new byte[]{9};
        final AtomicBoolean timeoutAcquired = new AtomicBoolean(true);
        stuck.releaseObserver = new SlotRegistry.ReleaseObserver() {
            @Override
            public void onBeforeAcquireSnapshotLock(SlotRegistry.DisplaySlot slot) {
            }

            @Override
            public void onSnapshotLockResult(SlotRegistry.DisplaySlot slot, boolean acquired) {
                timeoutAcquired.set(acquired);
            }
        };
        reg.registerSlot(stuck);
        stuck.snapshotLock.acquire();
        try {
            SlotRegistry.DetachResult r = reg.detachAndRelease(53);
            check(r.wasRemoved(), "stuck slot detached");
            check(!timeoutAcquired.get(), "stuck encoder leads to acquired=false without recycling");
            check(stuck.encodedBytes == null, "cache ref cleared even on timeout");
        } finally {
            stuck.snapshotLock.release();
        }
    }

    private static void verifyIdlePauseResumeAndDestroyedRejection() throws Exception {
        SlotRegistry reg = new SlotRegistry(3);
        SlotRegistry.DisplaySlot slot = makeSlot(61, 720, 1560);
        final List<Boolean> transitions = new ArrayList<>();
        slot.idleBridge = transitions::add;
        reg.registerSlot(slot);

        JSONObject paused = reg.setSlotIdle(61, true);
        check(paused.optBoolean("ok", false) && paused.optBoolean("idle_surface", false), "idle pause ok");
        check(slot.idleSurface, "slot marked idleSurface=true");

        JSONObject resumed = reg.setSlotIdle(0, false);
        check(resumed.optBoolean("ok", false) && !resumed.optBoolean("idle_surface", true), "idle resume via primary ok");
        check(!slot.idleSurface, "slot marked idleSurface=false");
        eq(transitions.toString(), "[true, false]", "surface transitions");

        // List summary reflects slot metadata without lock nesting
        JSONObject list = reg.slotsListJson();
        eq(list.optInt("count", -1), 1, "list count");
        eq(list.optInt("primary_display_id", -1), 61, "list primary");
        JSONArray arr = list.optJSONArray("slots");
        eq(arr.optJSONObject(0).optInt("display_id", -1), 61, "summary display_id");

        reg.detachAndRelease(61);
        JSONObject afterDestroy = reg.setSlotIdle(61, true);
        eq(afterDestroy.optString("error", ""), "display_not_found", "destroyed slot rejected on idle");
    }

    private static void verifyDrainAllAndRelease() {
        SlotRegistry reg = new SlotRegistry(3);
        SlotRegistry.DisplaySlot a = makeSlot(71, 720, 1560);
        SlotRegistry.DisplaySlot b = makeSlot(72, 720, 1560);
        reg.registerSlot(a);
        reg.registerSlot(b);
        int drained = reg.drainAllAndRelease();
        eq(drained, 2, "drained 2 slots");
        check(reg.isEmpty() && reg.primaryDisplayId() == -1, "empty after drain");
        check(a.destroyed && b.destroyed, "all drained slots released");
    }

    private static void verifyCoreFramesSettleCropEtagAndSnapshotPaths() throws Exception {
        // 1. parseCrop valid & invalid
        Rect full = CoreFrames.parseCrop("", 720, 1560);
        eq(full.left + "," + full.top + "," + full.right + "," + full.bottom, "0,0,720,1560", "empty crop full");
        Rect sub = CoreFrames.parseCrop("10, 20, 999, 500", 720, 1560);
        eq(sub.left + "," + sub.top + "," + sub.right + "," + sub.bottom, "10,20,720,500", "clamped crop");
        for (String bad : new String[]{"1,2,3", "a,b,c,d", "100,100,50,200"}) {
            boolean threw = false;
            try {
                CoreFrames.parseCrop(bad, 720, 1560);
            } catch (VsCore.InvalidParameterException e) {
                threw = true;
            }
            check(threw, "invalid crop throws: " + bad);
        }

        // 2. ETag matching
        check(CoreFrames.etagMatches("W/\"1-2-3\"", "\"1-2-3\""), "weak etag match");
        check(CoreFrames.etagMatches("\"x\", \"1-2-3\"", "\"1-2-3\""), "list etag match");
        check(CoreFrames.etagMatches("*", "\"1-2-3\""), "wildcard etag");
        check(!CoreFrames.etagMatches("\"other\"", "\"1-2-3\""), "mismatch etag");
        eq(CoreFrames.stripTag(" W/\"abc\" "), "abc", "stripTag");

        // 3. waitSettle converges on new frame after_seq and wakes immediately on destroy
        final SlotRegistry.DisplaySlot slot = makeSlot(81, 720, 1560);
        Thread frameProducer = new Thread(() -> {
            try {
                Thread.sleep(30L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            synchronized (slot.FRAME_LOCK) {
                slot.frameSeq = 5L;
                slot.lastFrameAt = android.os.SystemClock.elapsedRealtime();
                slot.FRAME_LOCK.notifyAll();
            }
        });
        frameProducer.start();
        JSONObject settled = CoreFrames.waitSettle(slot, 30, 1000, 4L, () -> true);
        check(settled.optBoolean("settled", false) && !settled.optBoolean("timed_out", true), "waitSettle settled");
        eq(settled.optLong("frame_seq", 0L), 5L, "waitSettle frame_seq");

        final SlotRegistry.DisplaySlot doomed = makeSlot(82, 720, 1560);
        Thread killer = new Thread(() -> {
            try {
                Thread.sleep(40L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            SlotRegistry.releaseSlotResources(doomed);
        });
        killer.start();
        long t0 = android.os.SystemClock.elapsedRealtime();
        JSONObject woken = CoreFrames.waitSettle(doomed, 50, 5000, 10L, () -> true);
        long dt = android.os.SystemClock.elapsedRealtime() - t0;
        check(!woken.optBoolean("settled", true), "destroyed slot does not report settled");
        check(dt < 1500L, "waitSettle woken immediately on destroy, took " + dt + "ms");

        // 4. snapshot error & destroyed paths
        RecordingFrameWriter wNull = new RecordingFrameWriter();
        CoreFrames.SnapshotRequest req = new CoreFrames.SnapshotRequest(0, false, true, 85, false, "", 0L, "");
        CoreFrames.snapshot(null, req, () -> true, t -> { }, wNull, true);
        eq(wNull.code, 404, "null slot 404");
        eq(wNull.json.optString("error", ""), "display_not_found", "null slot error");

        RecordingFrameWriter wDestroyed = new RecordingFrameWriter();
        CoreFrames.snapshot(doomed, req, () -> true, t -> { }, wDestroyed, true);
        eq(wDestroyed.code, 404, "destroyed slot 404");

        RecordingFrameWriter wNotReady = new RecordingFrameWriter();
        CoreFrames.snapshot(slot, req, () -> true, t -> { }, wNotReady, true);
        eq(wNotReady.code, 200, "no frame buffer -> 200 frame_not_ready");
        eq(wNotReady.json.optString("error", ""), "frame_not_ready", "frame_not_ready error");

        // 5. snapshotHeaders fields
        Map<String, String> hdrs = CoreFrames.snapshotHeaders(slot, 360, 780, 5L, "\"81-5-a\"", "0123456789abcdef");
        eq(hdrs.get("X-DroidHand-Width"), "360", "width header");
        eq(hdrs.get("X-DroidHand-Screen-Height"), "1560", "screen height header");
        eq(hdrs.get("X-Frame-Seq"), "5", "seq header");
        eq(hdrs.get("ETag"), "\"81-5-a\"", "etag header");
        eq(hdrs.get("X-DroidHand-DHash"), "0123456789abcdef", "dhash header");
    }
}
"""


class CoreSlotsAndFramesTests(unittest.TestCase):
    def test_single_owner_boundaries_and_exit_exclusivity(self):
        vs_src = (support.JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        reg_src = (support.JAVA_DIR / "SlotRegistry.java").read_text(encoding="utf-8")
        frames_src = (support.JAVA_DIR / "CoreFrames.java").read_text(encoding="utf-8")

        # VsCore delegates slot ownership & frame capture; no duplicated SLOTS/SLOTS_LOCK/releaseSlotResources
        self.assertIn("private static final SlotRegistry slotRegistry = new SlotRegistry(", vs_src)
        self.assertNotIn("SLOTS_LOCK", vs_src)
        self.assertNotIn("Map<Integer, DisplaySlot> SLOTS", vs_src)
        self.assertNotIn("private static void releaseSlotResources(", vs_src)
        self.assertNotIn("private static void updatePaddedFrame(", vs_src)
        self.assertIn("slotRegistry.detachAndRelease(", vs_src)
        self.assertIn("slotRegistry.drainAllAndRelease()", vs_src)
        self.assertIn("CoreFrames.snapshot(", vs_src)
        self.assertIn("CoreFrames.waitSettle(", vs_src)

        # VsCore remains sole owner of process exit / shutdown; extracted classes never call System.exit or App services
        self.assertIn("System.exit(", vs_src)
        for extracted_name, src in (("SlotRegistry", reg_src), ("CoreFrames", frames_src)):
            clean = support.strip_java_comments(src)
            self.assertNotIn("System.exit(", clean, extracted_name)
            self.assertNotIn("HttpServer", clean, extracted_name)
            self.assertNotIn("DroidAccessibilityService", clean, extracted_name)

        # SlotRegistry detaches under SLOTS_LOCK and releases outside lock
        detach_rel = support.extract_java_method(reg_src, r"DetachResult\s+detachAndRelease\s*\([^)]*\)")
        self.assertIn("DetachResult result = detach(requestedDisplayId);", detach_rel)
        self.assertIn("releaseSlotResources(result.removed);", detach_rel)
        self.assertNotIn("synchronized", detach_rel)

    def test_slot_registry_and_core_frames_jvm_runtime_concurrency(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not (javac and java):
            self.skipTest("javac/java not available")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            b64_shim = base / "shim/android/util/Base64.java"
            b64_shim.parent.mkdir(parents=True, exist_ok=True)
            b64_shim.write_text(_BASE64_SHIM, encoding="utf-8")
            run_cp, has_android = support.compile_jvm_probe(
                base, "CoreSlotsFramesProbe", _SLOTS_FRAMES_PROBE_JAVA, javac=javac,
            )
            if not has_android:
                self.skipTest("android.jar not available for full CoreSlotsFrames JVM probe")
            res = subprocess.run(
                [java, "-cp", run_cp, "com.local.droidhand.CoreSlotsFramesProbe"],
                capture_output=True, text=True, timeout=30, check=False,
            )
            self.assertEqual(res.returncode, 0, f"stdout={res.stdout}\nstderr={res.stderr}")
            self.assertIn("SLOTS_FRAMES_OK", res.stdout)


if __name__ == "__main__":
    unittest.main()
