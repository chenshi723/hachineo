# SPDX-License-Identifier: Apache-2.0
"""R-139 TreeCapture & ObserveFlow unified capture, snapshot commit, and observe contracts."""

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


TREE_AND_OBSERVE_PROBE_JAVA = r"""package com.local.droidhand;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONArray;
import org.json.JSONObject;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class TreeCaptureAndObserveProbe {

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) throw new AssertionError(msg + ": " + a + " != " + b);
    }

    private static boolean isSnapshotRecycled(WindowCollector.Snapshot snap) throws Exception {
        Field f = WindowCollector.Snapshot.class.getDeclaredField("recycled");
        f.setAccessible(true);
        return f.getBoolean(snap);
    }

    private static TreeWalker.CompactNode btn(int id, int winId, String pkg, String text,
                                              int left, int top, boolean withActions) {
        List<String> acts = withActions
                ? Arrays.asList("click", "focus") : Collections.<String>emptyList();
        return new TreeWalker.CompactNode(
                id, winId, pkg, text, text, "", "", "android.widget.Button", "btn_" + id,
                new Rect(left, top, left + 180, top + 80),
                true, true, true, false, false, false, false, false, false,
                true, false, true, acts, 1, null);
    }

    private static AccessibilityNodeInfo createDummyNode() {
        try {
            Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            return (AccessibilityNodeInfo) unsafe.getClass()
                    .getMethod("allocateInstance", Class.class)
                    .invoke(unsafe, AccessibilityNodeInfo.class);
        } catch (Throwable t) {
            throw new RuntimeException("Cannot allocate dummy AccessibilityNodeInfo", t);
        }
    }

    private static WindowCollector.Snapshot makeSnapshot(int displayId, String pkg,
                                                         String protectedPkg, boolean hostActive,
                                                         int windowCount) {
        List<WindowCollector.WindowEntry> entries = new ArrayList<>();
        for (int i = 0; i < windowCount; i++) {
            entries.add(new WindowCollector.WindowEntry(
                    100 + i, pkg, 1, 10 - i, i == 0, i == 0,
                    new Rect(0, 0, 1080, 2400), createDummyNode(), null, displayId));
        }
        return new WindowCollector.Snapshot(
                entries, protectedPkg, hostActive, Collections.<Rect>emptyList(), 1080, 2400);
    }

    private static TreeCapture.WorkerRunner directRunner() {
        return new TreeCapture.WorkerRunner() {
            @Override
            public <T> T run(TreeCapture.WorkerTask<T> task, TraversalGuard guard, long timeoutMs)
                    throws Exception {
                return task.run(guard);
            }
        };
    }

    private static SnapshotCache.SnapshotResult seedSnap(int display, String pkg,
                                                         String label1, int count) {
        List<TreeWalker.CompactNode> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(btn(i + 1, 10, pkg, i == 0 ? label1 : ("Btn" + (i + 1)),
                    20 + i * 200, 200, true));
        }
        return SnapshotCache.update(display, pkg, "Act", 1080, 2400, list);
    }

    public static void main(String[] args) throws Exception {
        verifyNeedActionsVsTextOnlyAndSingleCommit();
        verifySameTreeChangedTreeAndStaleRef();
        verifyMultiWindowLimitAndSnapshotRecycle();
        verifyEmptyProtectedHostAndImportantBalance();
        verifyObserveSameChangedDiffAndVisualEscalation();
        verifyObserveWebViewResampleAndAlreadySettled();
        verifyObserveTransientRetryAndBlockedProtection();
        verifyCapturedTreeHoldsNoLiveNodes();
        System.out.println("TREE_CAPTURE_AND_OBSERVE_OK");
    }

    private static void verifyNeedActionsVsTextOnlyAndSingleCommit() throws Exception {
        final int display = 41;
        SnapshotCache.clear(display);
        final List<Boolean> seenNeedActions = new ArrayList<>();
        final List<WindowCollector.Snapshot> snaps = new ArrayList<>();
        TreeCapture capture = new TreeCapture(
                (d, raw, filter) -> {
                    WindowCollector.Snapshot s = makeSnapshot(d, "com.example.shop", "", false, 1);
                    snaps.add(s);
                    return s;
                },
                (root, winId, pkg, bounds, out, limit, depth, seen, raw, needActions, guard) -> {
                    seenNeedActions.add(needActions);
                    out.add(btn(out.size() + 1, winId, pkg, "搜索", 20, 100, needActions));
                    out.add(btn(out.size() + 1, winId, pkg, "分类", 240, 100, needActions));
                    out.add(btn(out.size() + 1, winId, pkg, "购物车", 460, 100, needActions));
                },
                pkg -> "com.example.shop.MainActivity",
                d -> new JSONArray().put(1080).put(2400),
                null, directRunner(), t -> Json.error("safety_check_failed"), t -> null);

        TreeCapture.CaptureResult c1 = capture.collectCompact(display, "", false, false, 400, 32);
        check(c1.ok(), "collectCompact ok");
        eq(seenNeedActions.get(0), Boolean.TRUE, "collectCompact passes needActions=true");
        eq(c1.snapshot.rev, 1L, "first capture commits rev=1");
        check(isSnapshotRecycled(snaps.get(0)), "snapshot 0 recycled");

        JSONObject dFull = capture.dumpTree(
                400, 32, "", false, display, false, false, false, false, false, false, 0L);
        check(dFull.optBoolean("ok", false), "dumpTree full ok");
        eq(seenNeedActions.get(1), Boolean.TRUE, "dumpTree(textOnly=false) passes needActions=true");
        eq(dFull.optBoolean("text_only", true), false, "text_only=false");
        check(dFull.has("nodes") && dFull.optJSONArray("nodes").length() == 3, "nodes present");
        JSONObject firstNode = dFull.optJSONArray("nodes").optJSONObject(0);
        check(firstNode.optJSONArray("actions") != null && firstNode.optJSONArray("actions").length() == 2,
                "actions emitted when textOnly=false");
        eq(dFull.optLong("rev", -1L), 1L, "same tree keeps rev=1");
        check(isSnapshotRecycled(snaps.get(1)), "snapshot 1 recycled");

        JSONObject dText = capture.dumpTree(
                400, 32, "", false, display, true, false, false, false, false, false, 0L);
        check(dText.optBoolean("ok", false), "dumpTree textOnly ok");
        eq(seenNeedActions.get(2), Boolean.FALSE, "dumpTree(textOnly=true) passes needActions=false");
        eq(dText.optBoolean("text_only", false), true, "text_only=true");
        check(!dText.has("nodes"), "nodes omitted when textOnly=true");
        check(!dText.optString("text", "").isEmpty(), "text present when textOnly=true");
        check(!dText.optString("compact_text", "").isEmpty(), "compact_text present");
        check(isSnapshotRecycled(snaps.get(2)), "snapshot 2 recycled");
    }

    private static void verifySameTreeChangedTreeAndStaleRef() throws Exception {
        final int display = 42;
        SnapshotCache.clear(display);
        final AtomicInteger treeVariant = new AtomicInteger(0);
        TreeCapture capture = new TreeCapture(
                (d, raw, filter) -> makeSnapshot(d, "com.example.mail", "", false, 1),
                (root, winId, pkg, bounds, out, limit, depth, seen, raw, needActions, guard) -> {
                    int v = treeVariant.get();
                    out.add(btn(1, winId, pkg, v == 0 ? "收件箱" : "已发送", 20, 100, needActions));
                    out.add(btn(2, winId, pkg, "写邮件", 240, 100, needActions));
                    out.add(btn(3, winId, pkg, "设置", 460, 100, needActions));
                },
                pkg -> "MailActivity", d -> new JSONArray().put(1080).put(2400),
                null, directRunner(), t -> Json.error("safety_check_failed"), t -> null);

        TreeCapture.CaptureResult r1 = capture.collectCompact(display, "", false, false, 400, 32);
        eq(r1.snapshot.rev, 1L, "initial rev=1");
        SnapshotCache.SnapshotEntry e1 = r1.snapshot.nodes.get(0);

        TreeCapture.CaptureResult r1Same = capture.collectCompact(display, "", false, false, 400, 32);
        eq(r1Same.snapshot.rev, 1L, "same tree does not increment rev");
        check(r1Same.snapshot.diff.isEmpty(), "same tree diff empty");

        treeVariant.set(1);
        JSONObject d2 = capture.dumpTree(
                400, 32, "", false, display, false, false, false, false, true, false, 1L);
        eq(d2.optLong("rev", -1L), 2L, "changed tree increments rev by exactly 1");
        eq(d2.optLong("prev_rev", -1L), 1L, "prev_rev=1");
        eq(d2.optString("mode", ""), "diff", "diffFromRev=1 hits history diff");
        check(d2.optJSONArray("diff") != null && d2.optJSONArray("diff").length() > 0, "diff non-empty");

        SnapshotCache.ResolvedRef staleRev = SnapshotCache.resolve(display, e1.ref, 1L, e1.sig);
        check(!staleRev.ok && "stale_element_ref".equals(staleRev.error), "stale rev rejected");
        SnapshotCache.ResolvedRef staleSig = SnapshotCache.resolve(display, e1.ref, 0L, e1.sig);
        check(!staleSig.ok && "stale_element_ref".equals(staleSig.error), "stale sig rejected");

        SnapshotCache.SnapshotEntry e2 = SnapshotCache.getSnapshot(display).nodes.get(0);
        SnapshotCache.ResolvedRef fresh = SnapshotCache.resolve(display, e2.ref, 2L, e2.sig);
        check(fresh.ok, "fresh rev/sig resolves cleanly");
    }

    private static void verifyMultiWindowLimitAndSnapshotRecycle() throws Exception {
        final int display = 43;
        SnapshotCache.clear(display);
        final AtomicInteger windowsWalked = new AtomicInteger(0);
        final List<WindowCollector.Snapshot> snaps = new ArrayList<>();
        TreeCapture capture = new TreeCapture(
                (d, raw, filter) -> {
                    WindowCollector.Snapshot s = makeSnapshot(d, "com.example.multi", "", false, 2);
                    snaps.add(s);
                    return s;
                },
                (root, winId, pkg, bounds, out, limit, depth, seen, raw, needActions, guard) -> {
                    windowsWalked.incrementAndGet();
                    while (out.size() < limit && out.size() < windowsWalked.get() * 2) {
                        int idx = out.size() + 1;
                        out.add(btn(idx, winId, pkg, "Item " + idx, 20, 100 * idx, needActions));
                    }
                },
                pkg -> "", d -> new JSONArray().put(1080).put(2400),
                null, directRunner(), t -> Json.error("safety_check_failed"), t -> null);

        JSONObject lim2 = capture.dumpTree(
                2, 32, "", false, display, false, false, false, false, false, false, 0L);
        eq(windowsWalked.get(), 1, "limit=2 stops before walking second window");
        eq(lim2.optInt("count", -1), 2, "count=2");
        check(lim2.optBoolean("truncated", false), "truncated=true at limit");
        check(lim2.optBoolean("multiWindow", false), "multiWindow reflects included count");
        check(isSnapshotRecycled(snaps.get(0)), "multi-window snapshot recycled");

        windowsWalked.set(0);
        JSONObject lim5 = capture.dumpTree(
                5, 32, "", false, display, false, false, false, false, false, false, 0L);
        eq(windowsWalked.get(), 2, "limit=5 walks both windows");
        eq(lim5.optInt("count", -1), 4, "count=4 across 2 windows");
        check(!lim5.optBoolean("truncated", true), "truncated=false below limit");

        final List<WindowCollector.Snapshot> errSnaps = new ArrayList<>();
        TreeCapture throwingCapture = new TreeCapture(
                (d, raw, filter) -> {
                    WindowCollector.Snapshot s = makeSnapshot(d, "com.example.err", "", false, 1);
                    errSnaps.add(s);
                    return s;
                },
                (root, winId, pkg, bounds, out, limit, depth, seen, raw, needActions, guard) -> {
                    throw new IllegalStateException("walker_boom");
                },
                pkg -> "", d -> new JSONArray().put(1080).put(2400),
                null, directRunner(), t -> Json.error("safety_check_failed"), t -> null);
        check(!throwingCapture.collectCompact(display, "", false, false, 10, 8).ok(), "walker error fails closed");
        check(isSnapshotRecycled(errSnaps.get(0)), "snapshot recycled even when walker throws");
    }

    private static void verifyEmptyProtectedHostAndImportantBalance() throws Exception {
        final int display = 44;
        SnapshotCache.clear(display);
        final List<Boolean> importantEvents = new ArrayList<>();
        final AtomicInteger mode = new AtomicInteger(0);
        TreeCapture capture = new TreeCapture(
                (d, raw, filter) -> {
                    int m = mode.get();
                    if (m == 0) {
                        return new WindowCollector.Snapshot(
                                Collections.<WindowCollector.WindowEntry>emptyList(),
                                "", false, Collections.<Rect>emptyList(), 1080, 2400);
                    }
                    if (m == 1) return makeSnapshot(d, "com.eg.android.AlipayGphone", "com.eg.android.AlipayGphone", false, 1);
                    if (m == 2) return makeSnapshot(d, "ha.chi.neo", "", true, 1);
                    throw new RuntimeException("boom");
                },
                (root, winId, pkg, bounds, out, limit, depth, seen, raw, needActions, guard) -> {},
                pkg -> "", d -> new JSONArray().put(1080).put(2400),
                importantEvents::add, directRunner(), t -> Json.error("safety_check_failed"), t -> null);

        TreeCapture.CaptureResult emptyCompact = capture.collectCompact(display, "", false, true, 100, 16);
        eq(emptyCompact.error.optString("error", ""), "no_active_window", "compact empty error");
        check(!emptyCompact.error.has("windows"), "compact empty omits diagnostics");
        eq(importantEvents, Arrays.asList(Boolean.TRUE, Boolean.FALSE), "important balanced");

        importantEvents.clear();
        JSONObject emptyDump = capture.dumpTree(
                100, 16, "com.missing.app", false, display, false, false, false, false, false, true, 0L);
        eq(emptyDump.optString("error", ""), "package_window_not_found", "dump empty filter error");
        check(emptyDump.has("hint") && emptyDump.has("windows"), "dump empty includes diagnostics");
        eq(emptyDump.optString("packageFilter", ""), "com.missing.app", "packageFilter echoed");
        eq(emptyDump.optInt("windowCount", -1), 0, "windowCount=0");
        eq(importantEvents, Arrays.asList(Boolean.TRUE, Boolean.FALSE), "dump important balanced");

        seedSnap(display, "com.safe.app", "OK", 1);
        check(SnapshotCache.getSnapshot(display) != null, "cache seeded");
        mode.set(1);
        eq(capture.collectCompact(display, "", false, false, 100, 16).error.optString("error", ""),
                "protected_package_blocked", "protected blocked");
        check(SnapshotCache.getSnapshot(display) == null, "protected clears cache");

        seedSnap(display, "com.safe.app", "OK", 1);
        mode.set(2);
        eq(capture.dumpTree(100, 16, "", false, display, false, false, false, false, false, false, 0L)
                .optString("error", ""), "protected_package_blocked", "host blocked");
        check(SnapshotCache.getSnapshot(display) == null, "host clears cache");

        importantEvents.clear();
        mode.set(3);
        capture.collectCompact(display, "", false, true, 100, 16);
        eq(importantEvents, Arrays.asList(Boolean.TRUE, Boolean.FALSE), "exception pops important");
    }

    private static void verifyObserveSameChangedDiffAndVisualEscalation() throws Exception {
        final int display = 45;
        SnapshotCache.clear(display);
        final AtomicInteger variant = new AtomicInteger(0);
        final AtomicInteger somCalls = new AtomicInteger(0);
        final List<String> settleLog = new ArrayList<>();
        final List<Long> sleepLog = new ArrayList<>();

        ObserveFlow flow = new ObserveFlow(new ObserveFlow.Hooks() {
            @Override
            public boolean waitForSettle(int d, long quietMs, long timeoutMs, long afterSeq) {
                settleLog.add(d + ":" + quietMs + ":" + timeoutMs + ":" + afterSeq);
                return true;
            }
            @Override
            public TreeCapture.CaptureResult collectCompact(int d) {
                int v = variant.get();
                SnapshotCache.SnapshotResult snap = v == 0 ? seedSnap(d, "com.example.app", "首页", 4)
                        : (v == 1 ? seedSnap(d, "com.example.app", "详情", 4)
                        : seedSnap(d, "com.other.app", "新应用", 4));
                return new TreeCapture.CaptureResult(snap, null);
            }
            @Override public JSONArray screenSizeJson(int d) { return new JSONArray().put(1080).put(2400); }
            @Override
            public JSONObject captureSomImage(int d, SnapshotCache.SnapshotResult snap)
                    throws org.json.JSONException {
                somCalls.incrementAndGet();
                return new JSONObject().put("mime", "image/jpeg").put("som", true);
            }
        }, sleepLog::add);

        check(flow.buildObservePayload(display, "none", false, true, "", true, 0L, "", false, 0L) == null,
                "mode=none returns null");
        eq(settleLog.size(), 0, "mode=none skips settle");

        JSONObject first = flow.buildObservePayload(display, "auto", false, true, "", false, 0L, "", false, 0L);
        eq(first.optString("mode", ""), "full", "first observe full");
        eq(first.optInt("tier", -1), 0, "full tier=0");
        eq(settleLog.get(0), display + ":180:800:0", "normal settle params");
        eq(somCalls.get(), 0, "no som on rich full screen");

        JSONObject noOp = flow.buildObservePayload(display, "auto", false, true, "", true, 1L, "com.example.app", false, 99L);
        eq(noOp.optString("mode", ""), "visual", "same tree tap escalates to visual");
        eq(noOp.optInt("tier", -1), 1, "visual tier=1");
        check(noOp.optBoolean("visual_recommended", false), "visual_recommended=true");
        eq(somCalls.get(), 1, "som captured on suspectedNoOp");
        eq(sleepLog.size(), 0, "non-webview skips 140ms resample");
        eq(settleLog.get(1), display + ":180:800:99", "preFrameSeq passed to settle");

        variant.set(1);
        JSONObject diffObs = flow.buildObservePayload(display, "auto", false, true, "", true, 1L, "com.example.app", false, 100L);
        eq(diffObs.optString("mode", ""), "diff", "changed same-package tree returns diff");
        eq(diffObs.optInt("tier", -1), 0, "diff tier=0");
        eq(diffObs.optLong("rev", 0L), 2L, "changed tree rev=2");

        variant.set(2);
        JSONObject pkgChange = flow.buildObservePayload(display, "auto", false, true, "", true, 2L, "com.example.app", false, 101L);
        eq(pkgChange.optString("mode", ""), "full", "package change returns full");
    }

    private static void verifyObserveWebViewResampleAndAlreadySettled() throws Exception {
        final int display = 46;
        SnapshotCache.clear(display);
        seedSnap(display, "com.android.chrome", "初始页", 4);
        final AtomicInteger collectCalls = new AtomicInteger(0);
        final List<String> settleLog = new ArrayList<>();
        final List<Long> sleepLog = new ArrayList<>();
        final AtomicBoolean changeOnSecondCollect = new AtomicBoolean(true);

        ObserveFlow flow = new ObserveFlow(new ObserveFlow.Hooks() {
            @Override
            public boolean waitForSettle(int d, long quietMs, long timeoutMs, long afterSeq) {
                settleLog.add(d + ":" + quietMs + ":" + timeoutMs + ":" + afterSeq);
                return true;
            }
            @Override
            public TreeCapture.CaptureResult collectCompact(int d) {
                int n = collectCalls.incrementAndGet();
                String label = (n >= 2 && changeOnSecondCollect.get()) ? "加载完成" : "初始页";
                return new TreeCapture.CaptureResult(seedSnap(d, "com.android.chrome", label, 4), null);
            }
            @Override public JSONArray screenSizeJson(int d) { return new JSONArray().put(1080).put(2400); }
            @Override
            public JSONObject captureSomImage(int d, SnapshotCache.SnapshotResult snap)
                    throws org.json.JSONException {
                return new JSONObject().put("mime", "image/jpeg").put("som", true);
            }
        }, sleepLog::add);

        JSONObject webObs = flow.buildObservePayload(
                display, "auto", false, true, "", true, 1L, "com.android.chrome", false, 77L);
        eq(settleLog, Collections.singletonList(display + ":240:1100:77"), "webview extended settle");
        eq(sleepLog, Collections.singletonList(140L), "webview sleeps 140ms before resample");
        eq(collectCalls.get(), 2, "webview resamples with fresh capture");
        eq(webObs.optString("mode", ""), "diff", "resample picks up late WebView diff");
        eq(webObs.optInt("tier", -1), 0, "late diff stays tier=0");

        settleLog.clear();
        sleepLog.clear();
        collectCalls.set(0);
        changeOnSecondCollect.set(false);
        seedSnap(display, "com.android.chrome", "初始页", 4);
        JSONObject imeSettledObs = flow.buildObservePayload(
                display, "diff", false, true, "", true, 2L, "com.android.chrome", true, 88L);
        eq(settleLog.size(), 0, "alreadySettled=true must skip waitForSettle");
        eq(sleepLog.size(), 0, "alreadySettled=true must skip 140ms WebView resample sleep");
        eq(collectCalls.get(), 1, "alreadySettled=true captures once without double wait");
        eq(imeSettledObs.optString("mode", ""), "diff", "alreadySettled returns diff");
    }

    private static void verifyObserveTransientRetryAndBlockedProtection() throws Exception {
        final int display = 47;
        SnapshotCache.clear(display);
        final AtomicInteger calls = new AtomicInteger(0);
        final List<Long> sleepLog = new ArrayList<>();

        ObserveFlow retryFlow = new ObserveFlow(new ObserveFlow.Hooks() {
            @Override public boolean waitForSettle(int d, long q, long t, long a) { return true; }
            @Override
            public TreeCapture.CaptureResult collectCompact(int d) {
                if (calls.incrementAndGet() <= 2) {
                    return new TreeCapture.CaptureResult(null, Json.error("no_active_window"));
                }
                return new TreeCapture.CaptureResult(seedSnap(d, "com.example.ok", "已就绪", 4), null);
            }
            @Override public JSONArray screenSizeJson(int d) { return new JSONArray().put(1080).put(2400); }
            @Override public JSONObject captureSomImage(int d, SnapshotCache.SnapshotResult s) { return null; }
        }, sleepLog::add);

        JSONObject recovered = retryFlow.buildObservePayload(
                display, "auto", false, true, "", false, 0L, "", false, 0L);
        eq(calls.get(), 3, "no_active_window retried twice then succeeded");
        eq(sleepLog, Arrays.asList(150L, 150L), "transient retries sleep 150ms each");
        eq(recovered.optString("package", ""), "com.example.ok", "recovered package");

        seedSnap(display, "com.example.ok", "已就绪", 4);
        calls.set(0);
        JSONObject blockedAct = retryFlow.buildObservePayload(
                display, "auto", false, false, "protected_package_blocked", false, 0L, "", false, 0L);
        eq(blockedAct.optString("mode", ""), "blocked", "blocked action mode");
        eq(calls.get(), 0, "blocked action does not collect");
        check(SnapshotCache.getSnapshot(display) == null, "blocked action clears cache");

        final AtomicInteger protCalls = new AtomicInteger(0);
        ObserveFlow protFlow = new ObserveFlow(new ObserveFlow.Hooks() {
            @Override public boolean waitForSettle(int d, long q, long t, long a) { return true; }
            @Override
            public TreeCapture.CaptureResult collectCompact(int d) {
                protCalls.incrementAndGet();
                return new TreeCapture.CaptureResult(null, Json.error("protected_package_blocked"));
            }
            @Override public JSONArray screenSizeJson(int d) { return new JSONArray().put(1080).put(2400); }
            @Override
            public JSONObject captureSomImage(int d, SnapshotCache.SnapshotResult s) {
                throw new AssertionError("must not capture image on protected package");
            }
        }, sleepLog::add);
        JSONObject blockedCap = protFlow.buildObservePayload(
                display, "auto", false, true, "", false, 0L, "", true, 0L);
        eq(protCalls.get(), 1, "protected capture error does not retry");
        eq(blockedCap.optString("mode", ""), "blocked", "protected capture returns blocked");
    }

    private static void verifyCapturedTreeHoldsNoLiveNodes() {
        Class<?>[] dataClasses = new Class<?>[]{
                TreeCapture.CapturedTree.class,
                TreeCapture.CaptureResult.class,
                DroidAccessibilityService.CompactSnapshotOutcome.class,
        };
        for (Class<?> cls : dataClasses) {
            for (Field f : cls.getDeclaredFields()) {
                Class<?> t = f.getType();
                check(t != AccessibilityNodeInfo.class, cls.getSimpleName() + "." + f.getName() + " holds node");
                check(t != WindowCollector.Snapshot.class, cls.getSimpleName() + "." + f.getName() + " holds Snapshot");
                check(t != WindowCollector.WindowEntry.class, cls.getSimpleName() + "." + f.getName() + " holds WindowEntry");
            }
        }
    }
}
"""


class TreeCaptureAndObserveTests(unittest.TestCase):
    def test_tree_capture_and_observe_flow_jvm_runtime_contracts(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not javac or not java:
            self.skipTest("JDK javac/java not available")
        with tempfile.TemporaryDirectory() as td:
            cp, has_android = support.compile_jvm_probe(
                Path(td),
                "TreeCaptureAndObserveProbe",
                TREE_AND_OBSERVE_PROBE_JAVA,
                javac=javac,
                full_android=True,
            )
            if not has_android:
                self.skipTest("android.jar not available for TreeCapture/ObserveFlow JVM probe")
            proc = subprocess.run(
                [java, "-cp", cp, "com.local.droidhand.TreeCaptureAndObserveProbe"],
                capture_output=True,
                text=True,
                timeout=30,
                check=False,
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"TreeCaptureAndObserveProbe failed:\nstdout={proc.stdout}\nstderr={proc.stderr}",
            )
            self.assertIn("TREE_CAPTURE_AND_OBSERVE_OK", proc.stdout)

    def test_single_snapshot_update_owner_and_no_service_singleton_in_flows(self):
        update_sites: list[tuple[str, int]] = []
        for java_file in sorted(support.JAVA_DIR.glob("*.java")):
            code = support.strip_java_comments(java_file.read_text(encoding="utf-8"))
            count = len(re.findall(r"\bSnapshotCache\.update\s*\(", code))
            if count > 0:
                update_sites.append((java_file.name, count))
        self.assertEqual(
            update_sites,
            [("TreeCapture.java", 1)],
            f"Expected SnapshotCache.update exclusively once in TreeCapture.java, got {update_sites}",
        )
        for cls_name in ("TreeCapture.java", "ObserveFlow.java"):
            code = support.strip_java_comments((support.JAVA_DIR / cls_name).read_text(encoding="utf-8"))
            self.assertNotIn(
                "DroidAccessibilityService",
                code,
                f"{cls_name} must depend only on injected hooks, not DroidAccessibilityService",
            )


if __name__ == "__main__":
    unittest.main()
