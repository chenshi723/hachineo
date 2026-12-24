package ha.chi.neo.pbt;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PermModeScopeTracker;

import java.util.*;

/**
 * Post-fix Property-Based Stateful Testing for PermModeScopeTracker (35,000+ randomized ops with automatic shrinking).
 */
public final class PermModeScopeTrackerPbt {

    private static final String[] MODES = { "default", "acceptEdits", "plan", "auto", "bypassPermissions" };
    private static final String[] SIDS = { "s1", "s2", "s3", "s4" };
    private static final String[] RIDS = { "r1", "r2", "r3", "r4", "r5" };
    // Realistic invariant: each runId belongs to a single fixed sessionId (never reassigned across sessions)
    private static String ownerSidOfRun(String rid) {
        return switch (rid) {
            case "r1", "r5" -> "s1";
            case "r2" -> "s2";
            case "r3" -> "s3";
            case "r4" -> "s4";
            default -> "";
        };
    }

    private sealed interface Op {
        record ApplyGlobal(String mode) implements Op {}
        record LocalGlobalChanged(String mode) implements Op {}
        record SnapshotHello(boolean fullReset, String mode) implements Op {}
        record SnapshotState(String mode) implements Op {}
        record SessionGone(String sid) implements Op {}
        record RunEnded(String runId, String sid) implements Op {}
        record PermEvent(String mode, String evSid, String evRunId, String curSid, String trackedRunId, String activeRunId) implements Op {}
        record SyncRuns(List<RunSpec> runs) implements Op {}
        record CheckQuery(String curSid, String activeRunId, String activeRunPerm, String trackedRunId) implements Op {}
    }

    private record RunSpec(String id, String sid, String permMode) {
        LiveStatusModels.ActiveRunInfo toInfo() {
            return new LiveStatusModels.ActiveRunInfo(id, "", sid, "", "", "", 0L, false, false, permMode, List.of(), List.of());
        }
    }

    private static String runSequence(List<Op> ops, String onlyCategory) {
        PermModeScopeTracker tr = new PermModeScopeTracker();
        // Track active session->run associations observed via events/sync to verify cleanup invariants
        Map<String, Set<String>> knownRunsForSid = new HashMap<>();
        // Track last explicitly requested local global mode + pending history to detect stale rollback
        String lastLocalGlobal = null;
        String prevLocalGlobal = null;
        boolean expectingConfirm = false;

        try {
            for (int i = 0; i < ops.size(); i++) {
                Op op = ops.get(i);
                String prevGlobal = tr.globalMode();

                if (op instanceof Op.ApplyGlobal ag) {
                    tr.applyGlobal(ag.mode());
                    expectingConfirm = false;
                } else if (op instanceof Op.LocalGlobalChanged lg) {
                    String before = tr.globalMode();
                    tr.onLocalGlobalModeChanged(lg.mode());
                    String trimmed = lg.mode() == null ? "" : lg.mode().trim();
                    if (!trimmed.isEmpty()) {
                        if (!trimmed.equals(tr.globalMode())) {
                            String err = "local_global_did_not_update :: step=" + i + " want=" + trimmed + " got=" + tr.globalMode();
                            if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                        }
                        if (!trimmed.equals(before)) {
                            prevLocalGlobal = before;
                            lastLocalGlobal = trimmed;
                            expectingConfirm = true;
                        }
                    }
                    // After local global change (when not skipped), all existing session/run effectiveModes must equal globalMode
                    if (!trimmed.isEmpty() && !trimmed.equals(before)) {
                        for (String s : SIDS) {
                            String em = tr.effectiveMode(s, null);
                            if (!trimmed.equals(em)) {
                                String err = "global_reset_left_session_override :: step=" + i + " sid=" + s + " got=" + em + " want=" + trimmed;
                                if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                            }
                            for (String r : RIDS) {
                                String erm = tr.effectiveMode(s, r);
                                if (!trimmed.equals(erm)) {
                                    String err = "global_reset_left_run_override :: step=" + i + " rid=" + r + " got=" + erm + " want=" + trimmed;
                                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                                }
                            }
                        }
                    }
                } else if (op instanceof Op.SnapshotHello sh) {
                    tr.onSnapshotHello(sh.fullReset(), sh.mode());
                    String snap = sh.mode() == null ? "" : sh.mode().trim();
                    if (sh.fullReset()) {
                        knownRunsForSid.clear();
                        expectingConfirm = false;
                    } else if (expectingConfirm && !snap.isEmpty()) {
                        if (snap.equals(lastLocalGlobal)) {
                            expectingConfirm = false;
                        } else if (snap.equals(prevLocalGlobal) && !snap.equals(lastLocalGlobal)) {
                            // Check: if fullReset==false and we had a pending local global change (A -> B),
                            // a stale resume-hello carrying old A must not silently revert globalMode back to A!
                            if (snap.equals(tr.globalMode())) {
                                String err = "non_full_hello_reverted_pending_global :: step=" + i
                                    + " pending=" + lastLocalGlobal + " staleHello=" + snap + " got=" + tr.globalMode();
                                if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                            }
                        } else {
                            expectingConfirm = false;
                        }
                    }
                } else if (op instanceof Op.SnapshotState ss) {
                    tr.onSnapshotState(ss.mode());
                    String snap = ss.mode() == null ? "" : ss.mode().trim();
                    if (expectingConfirm && !snap.isEmpty()) {
                        if (snap.equals(lastLocalGlobal)) {
                            expectingConfirm = false;
                        } else if (snap.equals(prevLocalGlobal) && !snap.equals(lastLocalGlobal)) {
                            // Stale snapshot carrying the immediately previous mode MUST be ignored
                            if (!lastLocalGlobal.equals(tr.globalMode())) {
                                String err = "stale_snapshot_reverted_global :: step=" + i
                                    + " prev=" + prevLocalGlobal + " next=" + lastLocalGlobal + " got=" + tr.globalMode();
                                if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                            }
                        } else {
                            expectingConfirm = false;
                        }
                    }
                } else if (op instanceof Op.SessionGone sg) {
                    Set<String> assocRuns = knownRunsForSid.remove(sg.sid());
                    tr.onSessionGone(sg.sid());
                    if (sg.sid() != null && !sg.sid().isEmpty()) {
                        String em = tr.effectiveMode(sg.sid(), null);
                        if (!tr.globalMode().equals(em)) {
                            String err = "session_gone_leaked_session_mode :: step=" + i + " sid=" + sg.sid() + " got=" + em;
                            if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                        }
                        if (assocRuns != null) {
                            for (String r : assocRuns) {
                                String erm = tr.effectiveMode(sg.sid(), r);
                                if (!tr.globalMode().equals(erm)) {
                                    String err = "session_gone_leaked_run_mode :: step=" + i
                                        + " sid=" + sg.sid() + " runId=" + r + " got=" + erm + " global=" + tr.globalMode();
                                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                                }
                            }
                        }
                    }
                } else if (op instanceof Op.RunEnded re) {
                    tr.onRunEnded(re.runId(), re.sid());
                    for (Set<String> set : knownRunsForSid.values()) set.remove(re.runId());
                    if (re.runId() != null && !re.runId().isEmpty()) {
                        String em = tr.effectiveMode(null, re.runId());
                        if (!tr.globalMode().equals(em)) {
                            String err = "run_ended_leaked_run_mode :: step=" + i + " rid=" + re.runId() + " got=" + em;
                            if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                        }
                    }
                } else if (op instanceof Op.PermEvent pe) {
                    // Snapshot unrelated sessions/runs before event to check strict scope isolation
                    Map<String, String> beforeOther = new LinkedHashMap<>();
                    for (String s : SIDS) {
                        if (s.equals(pe.evSid())) continue;
                        beforeOther.put(s + "|", tr.effectiveMode(s, null));
                        for (String r : RIDS) {
                            if (r.equals(pe.evRunId())) continue;
                            // Also skip r if r is known to belong to evSid (session-scoped event updates its runs)
                            if (pe.evRunId().isEmpty() && !pe.evSid().isEmpty()) {
                                Set<String> evSidRuns = knownRunsForSid.get(pe.evSid());
                                if (evSidRuns != null && evSidRuns.contains(r)) continue;
                                if (pe.evSid().equals(pe.curSid()) && r.equals(pe.activeRunId())) continue;
                            }
                            beforeOther.put(s + "|" + r, tr.effectiveMode(s, r));
                        }
                    }

                    NativeStreamEvent.PermModeChanged ev = new NativeStreamEvent.PermModeChanged(pe.mode(), pe.evSid(), pe.evRunId());
                    tr.onPermModeEvent(ev, pe.curSid(), pe.trackedRunId(), pe.activeRunId());

                    String trimmed = pe.mode() == null ? "" : pe.mode().trim();
                    if (!trimmed.isEmpty()) {
                        if (!pe.evSid().isEmpty() && !pe.evRunId().isEmpty()) {
                            knownRunsForSid.computeIfAbsent(pe.evSid(), k -> new HashSet<>()).add(pe.evRunId());
                        } else if (!pe.evSid().isEmpty() && pe.evRunId().isEmpty() && pe.evSid().equals(pe.curSid())
                            && pe.activeRunId() != null && !pe.activeRunId().isEmpty()) {
                            knownRunsForSid.computeIfAbsent(pe.evSid(), k -> new HashSet<>()).add(pe.activeRunId());
                        }
                    }

                    boolean isScoped = !pe.evSid().isEmpty() || !pe.evRunId().isEmpty();
                    if (isScoped) {
                        // Invariant: scoped event MUST NEVER change globalMode
                        if (!prevGlobal.equals(tr.globalMode())) {
                            String err = "scoped_event_mutated_global :: step=" + i + " prev=" + prevGlobal + " next=" + tr.globalMode();
                            if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                        }
                        // Invariant: scoped event MUST NEVER pollute unrelated sessions/runs
                        for (Map.Entry<String, String> e : beforeOther.entrySet()) {
                            String[] parts = e.getKey().split("\\|", -1);
                            String s = parts[0], r = parts[1].isEmpty() ? null : parts[1];
                            String after = tr.effectiveMode(s, r);
                            if (!e.getValue().equals(after)) {
                                String err = "cross_scope_pollution :: step=" + i + " target=(" + s + "," + r + ") before=" + e.getValue() + " after=" + after;
                                if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                            }
                        }
                    } else {
                        if (!trimmed.isEmpty()) {
                            if (!trimmed.equals(prevGlobal)) {
                                prevLocalGlobal = prevGlobal;
                                lastLocalGlobal = trimmed;
                                expectingConfirm = true;
                            }
                        }
                    }
                } else if (op instanceof Op.SyncRuns sr) {
                    List<LiveStatusModels.ActiveRunInfo> list = new ArrayList<>(sr.runs().size());
                    for (RunSpec rs : sr.runs()) {
                        list.add(rs.toInfo());
                        if (!rs.id().isEmpty() && !rs.sid().isEmpty()) {
                            knownRunsForSid.computeIfAbsent(rs.sid(), k -> new HashSet<>()).add(rs.id());
                        }
                    }
                    tr.syncFromRuns(list);
                } else if (op instanceof Op.CheckQuery cq) {
                    LiveStatusModels.ActiveRunInfo ar = cq.activeRunId().isEmpty()
                        ? null
                        : new LiveStatusModels.ActiveRunInfo(cq.activeRunId(), "", cq.curSid(), "", "", "", 0L, false, false, cq.activeRunPerm(), List.of(), List.of());
                    String m1 = tr.effectiveMode(cq.curSid(), cq.activeRunId());
                    String m2 = tr.effectiveModeForRun(cq.curSid(), ar, cq.trackedRunId());
                    if (m1 == null || m1.isEmpty() || !m1.equals(m1.trim())) {
                        String err = "invalid_effectiveMode :: step=" + i + " m1='" + m1 + "'";
                        if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                    }
                    if (m2 == null || m2.isEmpty() || !m2.equals(m2.trim())) {
                        String err = "invalid_effectiveModeForRun :: step=" + i + " m2='" + m2 + "'";
                        if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                    }
                }

                // Always-on global invariants
                String g = tr.globalMode();
                if (g == null || g.isEmpty() || !g.equals(g.trim())) {
                    String err = "invalid_globalMode :: step=" + i + " g='" + g + "'";
                    if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
                }
            }
            return null;
        } catch (Throwable ex) {
            String err = "tracker_exception_" + ex.getClass().getSimpleName() + " :: " + ex;
            if (onlyCategory == null || onlyCategory.equals(PbtCore.categoryOf(err))) return err;
            return null;
        }
    }

    private static void testStatefulStress(PbtCore.SuiteReport report, long baseSeed, int trials, int stepsPerTrial) {
        String propName = "PermModeScopeTracker_stateful";
        String[] categories = {
            "local_global_did_not_update",
            "global_reset_left_session_override",
            "global_reset_left_run_override",
            "non_full_hello_reverted_pending_global",
            "stale_snapshot_reverted_global",
            "session_gone_leaked_session_mode",
            "session_gone_leaked_run_mode",
            "run_ended_leaked_run_mode",
            "scoped_event_mutated_global",
            "cross_scope_pollution",
            "invalid_effectiveMode",
            "invalid_effectiveModeForRun",
            "invalid_globalMode"
        };

        long totalSteps = 0;
        for (int t = 0; t < trials; t++) {
            long seed = baseSeed + t;
            PbtCore.Rng rng = new PbtCore.Rng(seed);
            List<Op> ops = new ArrayList<>(stepsPerTrial);
            for (int i = 0; i < stepsPerTrial; i++) {
                int kind = rng.nextInt(100);
                String mode = rng.chance(0.08) ? "" : (rng.chance(0.08) ? " " + rng.pick(MODES) + " " : rng.pick(MODES));
                if (kind < 6) {
                    ops.add(new Op.ApplyGlobal(mode));
                } else if (kind < 20) {
                    ops.add(new Op.LocalGlobalChanged(mode));
                } else if (kind < 30) {
                    ops.add(new Op.SnapshotHello(rng.nextBool(), mode));
                } else if (kind < 44) {
                    ops.add(new Op.SnapshotState(mode));
                } else if (kind < 54) {
                    ops.add(new Op.SessionGone(rng.pick(SIDS)));
                } else if (kind < 64) {
                    String rid = rng.pick(RIDS);
                    ops.add(new Op.RunEnded(rid, rng.nextBool() ? ownerSidOfRun(rid) : ""));
                } else if (kind < 82) {
                    String evRid = rng.chance(0.45) ? "" : rng.pick(RIDS);
                    String evSid = !evRid.isEmpty()
                        ? (rng.chance(0.25) ? "" : ownerSidOfRun(evRid))
                        : (rng.chance(0.25) ? "" : rng.pick(SIDS));
                    String curSid = rng.chance(0.2) ? "" : rng.pick(SIDS);
                    String actRid = curSid.isEmpty() || rng.chance(0.35) ? "" : (curSid.equals("s1") ? rng.pick("r1", "r5")
                        : curSid.equals("s2") ? "r2" : curSid.equals("s3") ? "r3" : "r4");
                    String trRid = rng.chance(0.5) ? "" : (actRid.isEmpty() ? rng.pick(RIDS) : actRid);
                    ops.add(new Op.PermEvent(mode, evSid, evRid, curSid, trRid, actRid));
                } else if (kind < 92) {
                    int n = rng.nextInt(0, 4);
                    List<RunSpec> runs = new ArrayList<>(n);
                    for (int k = 0; k < n; k++) {
                        String rid = rng.pick(RIDS);
                        runs.add(new RunSpec(rid, rng.chance(0.15) ? "" : ownerSidOfRun(rid), rng.chance(0.2) ? "" : rng.pick(MODES)));
                    }
                    ops.add(new Op.SyncRuns(runs));
                } else {
                    String curSid = rng.chance(0.2) ? "" : rng.pick(SIDS);
                    String actRid = curSid.isEmpty() || rng.chance(0.35) ? "" : (curSid.equals("s1") ? rng.pick("r1", "r5")
                        : curSid.equals("s2") ? "r2" : curSid.equals("s3") ? "r3" : "r4");
                    ops.add(new Op.CheckQuery(
                        curSid,
                        actRid,
                        rng.chance(0.3) ? "" : rng.pick(MODES),
                        rng.chance(0.5) ? null : actRid
                    ));
                }
            }
            totalSteps += stepsPerTrial;

            String anyErr = runSequence(ops, null);
            if (anyErr != null && PbtCore.categoryOf(anyErr).startsWith("tracker_exception")) {
                String cat = PbtCore.categoryOf(anyErr);
                String key = propName + ":" + cat;
                if (!report.hasFailureKey(key)) {
                    List<Op> shrunk = PbtCore.shrink(ops, seq -> runSequence(seq, cat), cat, null);
                    report.recordFailure(key, new PbtCore.Failure(propName, cat, seed, ops.size(), shrunk.size(),
                        runSequence(shrunk, cat), shrunk.stream().map(Object::toString).toList()));
                }
            }

            for (String cat : categories) {
                String key = propName + ":" + cat;
                if (report.hasFailureKey(key)) continue;
                String err = runSequence(ops, cat);
                if (err != null) {
                    List<Op> shrunk = PbtCore.shrink(ops, seq -> runSequence(seq, cat), cat, null);
                    report.recordFailure(key, new PbtCore.Failure(propName, cat, seed, ops.size(), shrunk.size(),
                        runSequence(shrunk, cat), shrunk.stream().map(Object::toString).toList()));
                }
            }
        }
        report.recordRun(trials, totalSteps);
    }

    /** Dedicated LRU eviction consistency test (> 128 distinct runs/sessions). */
    private static void testBoundedEvictionStress(PbtCore.SuiteReport report, long baseSeed, int opsCount) {
        String propName = "PermModeScopeTracker_LRU_eviction";
        PbtCore.Rng rng = new PbtCore.Rng(baseSeed + 500_000L);
        PermModeScopeTracker tr = new PermModeScopeTracker();
        try {
            for (int i = 0; i < opsCount; i++) {
                String sid = "sid_" + rng.nextInt(300);
                String rid = "rid_" + rng.nextInt(300);
                String mode = rng.pick(MODES);
                int act = rng.nextInt(6);
                switch (act) {
                    case 0 -> tr.onPermModeEvent(new NativeStreamEvent.PermModeChanged(mode, sid, rid), sid, rid, rid);
                    case 1 -> tr.syncFromRuns(List.of(new LiveStatusModels.ActiveRunInfo(rid, "", sid, "", "", "", 0L, false, false, mode, List.of(), List.of())));
                    case 2 -> tr.onRunEnded(rid, sid);
                    case 3 -> tr.onSessionGone(sid);
                    case 4 -> tr.onLocalGlobalModeChanged(mode);
                    default -> {
                        String em = tr.effectiveModeForRun(sid, new LiveStatusModels.ActiveRunInfo(rid, "", sid, "", "", "", 0L, false, false, mode, List.of(), List.of()), rid);
                        if (em == null || em.isEmpty()) {
                            report.recordFailure(propName + ":empty_under_lru",
                                new PbtCore.Failure(propName, "empty_under_lru", baseSeed + i, 1, 1, "em='" + em + "'", List.of("effectiveModeForRun")));
                        }
                    }
                }
            }
        } catch (Throwable ex) {
            String cat = "lru_exception_" + ex.getClass().getSimpleName();
            report.recordFailure(propName + ":" + cat, new PbtCore.Failure(propName, cat, baseSeed, opsCount, 1, ex.toString(), List.of("LRU stress")));
        }
        report.recordRun(1, opsCount);
    }

    /** Dedicated rapid local global toggle A -> B -> A race check (purely via onLocalGlobalModeChanged + onSnapshotState). */
    private static void testRapidToggleStaleSnapshot(PbtCore.SuiteReport report, long baseSeed, int trials) {
        String propName = "PermModeScopeTracker_rapid_toggle";
        PbtCore.Rng rng = new PbtCore.Rng(baseSeed + 600_000L);
        long steps = 0;
        for (int t = 0; t < trials; t++) {
            String a = rng.pick(MODES);
            String b = rng.pick(MODES);
            if (a.equals(b)) continue;
            PermModeScopeTracker tr = new PermModeScopeTracker();
            tr.onSnapshotHello(true, a);
            tr.onLocalGlobalModeChanged(b); // switch A -> B
            tr.onLocalGlobalModeChanged(a); // user rapidly reverts B -> A before SSE confirms B
            tr.onSnapshotState(b);          // delayed SSE state from first switch (B) arrives
            steps += 4;
            if (!a.equals(tr.globalMode())) {
                String key = propName + ":rapid_toggle_reverted_by_stale_intermediate";
                report.recordFailure(key, new PbtCore.Failure(propName, "rapid_toggle_reverted_by_stale_intermediate",
                    baseSeed + 600_000L + t, 4, 4,
                    "after A(" + a + ")->B(" + b + ")->A(" + a + "), delayed onSnapshotState(" + b + ") reverted globalMode to " + tr.globalMode(),
                    List.of(
                        "onSnapshotHello(true, \"" + a + "\")",
                        "onLocalGlobalModeChanged(\"" + b + "\")",
                        "onLocalGlobalModeChanged(\"" + a + "\")",
                        "onSnapshotState(\"" + b + "\") -> globalMode() became \"" + tr.globalMode() + "\" (expected \"" + a + "\")"
                    )));
            }
        }
        report.recordRun(trials, steps);
    }

    public static void main(String[] args) {
        long seed = PbtCore.parseSeed(args, 2026121103L);
        int baseSteps = PbtCore.parseSteps(args, 35000);
        PbtCore.SuiteReport report = new PbtCore.SuiteReport("Java: PermModeScopeTracker", seed);

        int stepsPerTrial = 60;
        int trials = Math.max(500, (baseSteps - 5000) / stepsPerTrial);
        testStatefulStress(report, seed, trials, stepsPerTrial);
        testBoundedEvictionStress(report, seed, 5000);
        testRapidToggleStaleSnapshot(report, seed, 500);

        report.printSummary();
    }
}
