--------------------------- MODULE GatewayHandoff ---------------------------
(*
 * 1-to-1 TLA+ formal model of HachiNeo's hot-restart / port-contention handoff
 * between Old Gateway, New Gateway, and Android GatewayService.
 *
 * Mapped directly to production code:
 *   - gateway/server.mjs        (module imports before server.listen, EADDRINUSE 200ms
 *                                exit delay, recoverRunMark after listen, deferBoot(1500)
 *                                reapOrphans, SIGTERM shutdown)
 *   - gateway/gw/runs.mjs       (.run-active PID ownership, dropFlag readFileSync->rmSync
 *                                TOCTOU, top-level runFlag(false) at line 77)
 *   - gateway/gw/sched.mjs      (top-level restoreRetries() at line 827 -> setTimeout(fireNow,0))
 *   - gateway/gw/queue.mjs      (top-level INTR_FILE filter at line 264, onShutdown line 194)
 *   - gateway/gw/claude.mjs     (reapOrphans lines 183-214: gw !== process.pid bug!)
 *   - android/.../GatewayService.java (onStartCommand(null) busy(), onTaskRemoved,
 *                                      writeGatewayPid, squatted() lines 974-1015)
 *   - android/.../Updater.java        (gatewayBusy() lines 1868-1878)
 *)
EXTENDS Naturals, FiniteSets

Pids == {1, 2}
OptPids == {0, 1, 2}
GWs == {"old", "new"}
MaxTick == 6

VARIABLES
  \* ── Monotonic clock & OS PID table (models real PID reuse!) ──
  tick,               \* 1..MaxTick
  pidRole,            \* [Pids -> {"dead", "old_gw", "new_gw", "child_run", "other_live"}]
  pidStart,           \* [Pids -> 0..MaxTick]
  pidGwOwner,         \* [Pids -> OptPids]  CCAPP_GW_PID env var (for child_run)
  pidPpid1,           \* [Pids -> BOOLEAN]  PPID == 1 (setsid/double-fork or orphaned)

  \* ── Old & New Gateway instances ──
  gwPid,              \* [GWs -> OptPids]
  gwPc,               \* [GWs -> {"off","mod_load","drop_flag_read","eaddrinuse_delay","listening","exited"}]
  gwHasWork,          \* [GWs -> BOOLEAN]  RUNS.size > 0 || unheld QUEUE
  gwRetryDue,         \* [GWs -> BOOLEAN]  restoreRetries() armed 0ms timer at module load (sched.mjs:827)
  gwIntrDirty,        \* [GWs -> BOOLEAN]  INTERRUPTED !== savedInterrupted at module load (queue.mjs:264)
  gwDropReturnPc,     \* [GWs -> {"mod_load", "listening"}] where dropFlag() returns after rmSync
  gwReapedOrphans,    \* [GWs -> BOOLEAN]  deferBoot(1500) reapOrphans() already ran

  \* ── Shared port & disk files ──
  portOwner,          \* "none" | "old" | "new"
  runActiveExists,    \* .run-active file exists
  runActivePid,       \* PID written inside .run-active
  runMarkOwner,       \* "none" | "old" | "new" | "corrupted"
  gwPidFilePid,       \* .gateway.pid PID
  gwPidFileStart,     \* .gateway.pid starttime

  \* ── Android GatewayService host state ──
  svcPc,              \* "idle" | "squat_scanned" | "squat_sigterm_sent" | "task_removed_chk" | "stopped"
  svcScannedPid,      \* PID found by squatted() scan (GatewayService.java:979-1002)
  svcScannedStart,    \* starttime verified at scan time (NOT rechecked at line 1012!)
  svcCloseWhenIdle,   \* closeWhenIdle flag

  \* ── Audit violation latches ──
  runMarkCorrupted,   \* New GW failing EADDRINUSE mutated/deleted Old GW's RUN_MARK
  flagErroneousDel,   \* .run-active deleted by other GW while live GW still had active work
  prematureSvcStop,   \* GatewayService stopped while a live GW had active work
  ownChildMisreaped,  \* reapOrphans() killed its OWN live gateway's detached child (claude.mjs:199)
  squatPidReuseKill   \* squatted() SIGKILLed a recycled PID without rechecking starttime (GatewayService.java:1012)

vars == <<
  tick, pidRole, pidStart, pidGwOwner, pidPpid1,
  gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
  portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
  svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
  runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
>>

PidAlive(p) == p \in Pids /\ pidRole[p] # "dead"
GwAlive(g) == gwPid[g] \in Pids /\ pidRole[gwPid[g]] = (IF g = "old" THEN "old_gw" ELSE "new_gw")
OtherGw(g) == IF g = "old" THEN "new" ELSE "old"

Init ==
  \* Old Gateway starts alive on PID 1, listening on port, with or without active work!
  /\ tick = 2
  /\ pidRole = [p \in Pids |-> IF p = 1 THEN "old_gw" ELSE "dead"]
  /\ pidStart = [p \in Pids |-> IF p = 1 THEN 1 ELSE 0]
  /\ pidGwOwner = [p \in Pids |-> 0]
  /\ pidPpid1 = [p \in Pids |-> FALSE]
  /\ gwPid = [g \in GWs |-> IF g = "old" THEN 1 ELSE 0]
  /\ gwPc = [g \in GWs |-> IF g = "old" THEN "listening" ELSE "off"]
  /\ gwHasWork \in {[g \in GWs |-> IF g = "old" THEN TRUE ELSE FALSE],
                    [g \in GWs |-> FALSE]}
  /\ gwRetryDue = [g \in GWs |-> FALSE]
  /\ gwIntrDirty = [g \in GWs |-> FALSE]
  /\ gwDropReturnPc = [g \in GWs |-> "listening"]
  /\ gwReapedOrphans = [g \in GWs |-> IF g = "old" THEN TRUE ELSE FALSE]
  /\ portOwner = "old"
  /\ IF gwHasWork["old"] THEN
       /\ runActiveExists = TRUE
       /\ runActivePid = 1
     ELSE
       \* Either no .run-active, OR stale .run-active left by an earlier crashed PID (0 = dead prior PID)
       /\ runActiveExists \in BOOLEAN
       /\ runActivePid = 0
  /\ runMarkOwner = IF gwHasWork["old"] THEN "old" ELSE "none"
  /\ gwPidFilePid = 1
  /\ gwPidFileStart = 1
  /\ svcPc = "idle"
  /\ svcScannedPid = 0
  /\ svcScannedStart = 0
  /\ svcCloseWhenIdle = FALSE
  /\ runMarkCorrupted = FALSE
  /\ flagErroneousDel = FALSE
  /\ prematureSvcStop = FALSE
  /\ ownChildMisreaped = FALSE
  /\ squatPidReuseKill = FALSE

\* ── 1. Old Gateway starts / finishes work ────────────────────────────────
GwStartWork(g) ==
  /\ GwAlive(g)
  /\ gwPc[g] = "listening"
  /\ ~gwHasWork[g]
  /\ gwHasWork' = [gwHasWork EXCEPT ![g] = TRUE]
  \* runFlag(true) -> writeAtomic(.run-active, RUN_PID); saveRunMark()
  /\ runActiveExists' = TRUE
  /\ runActivePid' = gwPid[g]
  /\ runMarkOwner' = g
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwPc, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* Gateway finishes work -> endRun -> runFlag(false) -> dropFlag() STEP 1 (readFileSync, runs.mjs:49)
GwFinishWorkReadFlag(g) ==
  /\ GwAlive(g)
  /\ gwPc[g] = "listening"
  /\ gwHasWork[g]
  /\ gwHasWork' = [gwHasWork EXCEPT ![g] = FALSE]
  /\ runMarkOwner' = IF runMarkOwner = g THEN "none" ELSE runMarkOwner
  \* dropFlag() reads .run-active: proceeds to rmSync iff absent OR own PID OR owner dead!
  /\ IF runActiveExists /\ (runActivePid = gwPid[g] \/ ~PidAlive(runActivePid)) THEN
       /\ gwPc' = [gwPc EXCEPT ![g] = "drop_flag_read"]
       /\ gwDropReturnPc' = [gwDropReturnPc EXCEPT ![g] = "listening"]
     ELSE
       UNCHANGED <<gwPc, gwDropReturnPc>>
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwRetryDue, gwIntrDirty, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* dropFlag() STEP 2: fs.rmSync(RUN_FLAG) (runs.mjs:54) — TOCTOU point!
GwDropFlagRemove(g) ==
  /\ GwAlive(g)
  /\ gwPc[g] = "drop_flag_read"
  /\ LET og == OtherGw(g)
         badDel == runActiveExists /\ GwAlive(og) /\ gwHasWork[og] /\ runActivePid = gwPid[og]
     IN
     /\ runActiveExists' = FALSE
     /\ runActivePid' = 0
     /\ flagErroneousDel' = (flagErroneousDel \/ badDel)
     /\ gwPc' = [gwPc EXCEPT ![g] = gwDropReturnPc[g]]
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 2. Gateway spawns a detached child run (setsid / double-fork -> PPID=1, CCAPP_GW_PID=gwPid) ──
\* Models run.mjs:724 + acp-client.mjs:80 + background shell command escaping process tree.
GwSpawnDetachedChild(g, childPid) ==
  /\ GwAlive(g)
  /\ gwPc[g] = "listening"
  /\ gwHasWork[g]
  /\ childPid \in Pids
  /\ pidRole[childPid] = "dead"
  /\ tick < MaxTick
  /\ tick' = tick + 1
  /\ pidRole' = [pidRole EXCEPT ![childPid] = "child_run"]
  /\ pidStart' = [pidStart EXCEPT ![childPid] = tick + 1]
  /\ pidGwOwner' = [pidGwOwner EXCEPT ![childPid] = gwPid[g]]
  /\ pidPpid1' = [pidPpid1 EXCEPT ![childPid] = TRUE]
  /\ UNCHANGED <<
       gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 3. Old Gateway exits (crash / SIGTERM / release port) ────────────────
OldGwExit ==
  /\ GwAlive("old")
  /\ LET p == gwPid["old"]
     IN
     /\ pidRole' = [pidRole EXCEPT ![p] = "dead"]
     /\ pidStart' = [pidStart EXCEPT ![p] = 0]
     /\ pidGwOwner' = [pidGwOwner EXCEPT ![p] = 0]
     /\ pidPpid1' = [pidPpid1 EXCEPT ![p] = FALSE]
     /\ gwPc' = [gwPc EXCEPT !["old"] = "exited"]
     /\ gwHasWork' = [gwHasWork EXCEPT !["old"] = FALSE]
     /\ portOwner' = IF portOwner = "old" THEN "none" ELSE portOwner
  /\ UNCHANGED <<
       tick, gwPid, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 4. Spawn New Gateway (hot-restart / supervisor spawnGateway, GatewayService.java:551-569) ──
\* Can spawn on any free PID (including PID 1 if Old GW exited -> PID REUSE!).
SpawnNewGw(p, retryDue, intrDirty) ==
  /\ gwPc["new"] = "off"
  /\ svcPc = "idle"   \* single supervise() thread cannot spawn while inside squatted()!
  /\ p \in Pids
  /\ pidRole[p] = "dead"
  /\ tick < MaxTick
  /\ tick' = tick + 1
  /\ pidRole' = [pidRole EXCEPT ![p] = "new_gw"]
  /\ pidStart' = [pidStart EXCEPT ![p] = tick + 1]
  /\ pidGwOwner' = [pidGwOwner EXCEPT ![p] = 0]
  /\ pidPpid1' = [pidPpid1 EXCEPT ![p] = FALSE]
  /\ gwPid' = [gwPid EXCEPT !["new"] = p]
  /\ gwRetryDue' = [gwRetryDue EXCEPT !["new"] = retryDue]
  /\ gwIntrDirty' = [gwIntrDirty EXCEPT !["new"] = intrDirty]
  /\ gwPidFilePid' = p
  /\ gwPidFileStart' = tick + 1
  \* Module load runs runs.mjs:77 runFlag(false) -> dropFlag() BEFORE server.listen!
  /\ IF runActiveExists /\ (runActivePid = p \/ ~PidAlive(runActivePid)) THEN
       /\ gwPc' = [gwPc EXCEPT !["new"] = "drop_flag_read"]
       /\ gwDropReturnPc' = [gwDropReturnPc EXCEPT !["new"] = "mod_load"]
     ELSE
       /\ gwPc' = [gwPc EXCEPT !["new"] = "mod_load"]
       /\ UNCHANGED gwDropReturnPc
  /\ UNCHANGED <<
       gwHasWork, gwReapedOrphans, portOwner, runActiveExists, runActivePid, runMarkOwner,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 5. New Gateway executes server.listen() (server.mjs:183-190) ─────────
NewGwListen ==
  /\ GwAlive("new")
  /\ gwPc["new"] = "mod_load"
  /\ IF portOwner = "none" THEN
       \* Bound port successfully! Runs recoverRunMark() AFTER listen!
       /\ portOwner' = "new"
       /\ gwPc' = [gwPc EXCEPT !["new"] = "listening"]
       /\ runMarkOwner' = IF runMarkOwner = "old" THEN "new" ELSE runMarkOwner
     ELSE
       \* EADDRINUSE! server.mjs:183 schedules setTimeout(() => process.exit(1), 200)
       /\ gwPc' = [gwPc EXCEPT !["new"] = "eaddrinuse_delay"]
       /\ UNCHANGED <<portOwner, runMarkOwner>>
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       runActiveExists, runActivePid, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 6. BUG PATH A: During EADDRINUSE 200ms delay (or mod_load), sched.mjs:827 restoreRetries 0ms timer fires! ──
\* Calls fireNow -> enqueue -> saveRunMark() -> OVERWRITES Old GW's RUN_MARK!
NewGwRetryTimerFiresOnEaddrinuse ==
  /\ GwAlive("new")
  /\ gwPc["new"] = "eaddrinuse_delay"
  /\ gwRetryDue["new"]
  /\ gwRetryDue' = [gwRetryDue EXCEPT !["new"] = FALSE]
  /\ LET corruptsOld == (portOwner = "old" /\ runMarkOwner = "old")
     IN
     /\ runMarkCorrupted' = (runMarkCorrupted \/ corruptsOld)
     /\ runMarkOwner' = IF corruptsOld THEN "corrupted" ELSE "new"
     /\ runActiveExists' = TRUE
     /\ runActivePid' = gwPid["new"]
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwPc, gwHasWork, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 7. BUG PATH B: New GW receives SIGTERM during EADDRINUSE delay with gwIntrDirty (queue.mjs:194, 264) ──
\* onShutdown("运行标记") sees INTERRUPTED !== savedInterrupted -> calls saveRunMark() -> DELETES Old GW's RUN_MARK!
NewGwSigtermOnEaddrinuse ==
  /\ GwAlive("new")
  /\ gwPc["new"] = "eaddrinuse_delay"
  /\ LET p == gwPid["new"]
         corruptsOld == gwIntrDirty["new"] /\ portOwner = "old" /\ runMarkOwner = "old"
     IN
     /\ pidRole' = [pidRole EXCEPT ![p] = "dead"]
     /\ pidStart' = [pidStart EXCEPT ![p] = 0]
     /\ gwPc' = [gwPc EXCEPT !["new"] = "exited"]
     /\ runMarkCorrupted' = (runMarkCorrupted \/ corruptsOld)
     /\ runMarkOwner' = IF corruptsOld THEN "corrupted" ELSE runMarkOwner
  /\ UNCHANGED <<
       tick, pidGwOwner, pidPpid1,
       gwPid, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* Normal 200ms process.exit(1) after EADDRINUSE
NewGwEaddrinuseExit ==
  /\ GwAlive("new")
  /\ gwPc["new"] = "eaddrinuse_delay"
  /\ LET p == gwPid["new"]
     IN
     /\ pidRole' = [pidRole EXCEPT ![p] = "dead"]
     /\ pidStart' = [pidStart EXCEPT ![p] = 0]
     /\ gwPc' = [gwPc EXCEPT !["new"] = "exited"]
  /\ UNCHANGED <<
       tick, pidGwOwner, pidPpid1,
       gwPid, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 8. deferBoot(1500) -> reapOrphans() (server.mjs:224, claude.mjs:183-214) ──
\* EXACT PRODUCTION LOGIC from claude.mjs:199-200:
\*   t0 = gw && gw !== process.pid ? startTicks(gw) : null;
\*   if (t0 != null && t0 <= startTicks(n)) continue;
\*   kill(n, SIGKILL);
NewGwReapOrphans ==
  /\ GwAlive("new")
  /\ gwPc["new"] = "listening"
  /\ ~gwReapedOrphans["new"]
  /\ gwReapedOrphans' = [gwReapedOrphans EXCEPT !["new"] = TRUE]
  /\ LET myPid == gwPid["new"]
         \* Exact condition in claude.mjs:193-201 for each PID n
         isVictim(n) ==
           /\ n # myPid
           /\ pidRole[n] = "child_run"
           /\ pidPpid1[n]
           /\ LET gw == pidGwOwner[n]
                  \* claude.mjs:199: gw !== process.pid forces t0 = null for OWN children!!
                  t0 == IF gw \in Pids /\ gw # myPid /\ PidAlive(gw) THEN pidStart[gw] ELSE 0
              IN ~(t0 > 0 /\ t0 <= pidStart[n])
         \* A victim is a LIVE non-orphan if its owning gateway (pidGwOwner[n]) IS alive and started <= child!
         isLiveNonOrphan(n) ==
           /\ pidRole[n] = "child_run"
           /\ LET gw == pidGwOwner[n]
              IN gw \in Pids /\ pidRole[gw] \in {"old_gw", "new_gw"} /\ pidStart[gw] <= pidStart[n]
         misreaped == \E n \in Pids : isVictim(n) /\ isLiveNonOrphan(n)
     IN
     /\ pidRole' = [n \in Pids |-> IF isVictim(n) THEN "dead" ELSE pidRole[n]]
     /\ pidStart' = [n \in Pids |-> IF isVictim(n) THEN 0 ELSE pidStart[n]]
     /\ pidGwOwner' = [n \in Pids |-> IF isVictim(n) THEN 0 ELSE pidGwOwner[n]]
     /\ pidPpid1' = [n \in Pids |-> IF isVictim(n) THEN FALSE ELSE pidPpid1[n]]
     /\ ownChildMisreaped' = (ownChildMisreaped \/ misreaped)
  /\ UNCHANGED <<
       tick, gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, squatPidReuseKill
     >>

\* ── 9. Unrelated live process spawns on a recycled free PID (OS PID reuse!) ──
OsReusePidForOtherLive(p) ==
  /\ p \in Pids
  /\ pidRole[p] = "dead"
  /\ tick < MaxTick
  /\ tick' = tick + 1
  /\ pidRole' = [pidRole EXCEPT ![p] = "other_live"]
  /\ pidStart' = [pidStart EXCEPT ![p] = tick + 1]
  /\ pidGwOwner' = [pidGwOwner EXCEPT ![p] = 0]
  /\ pidPpid1' = [pidPpid1 EXCEPT ![p] = FALSE]
  /\ UNCHANGED <<
       gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcPc, svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* ── 10. GatewayService.squatted() (GatewayService.java:974-1015) ─────────
\* Step 1: Scans .gateway.pid -> verifies procStartTime(spid) == sstart -> adds spid to gw list!
SvcSquatScan ==
  /\ svcPc = "idle"
  /\ portOwner # "none"
  /\ gwPidFilePid \in Pids
  /\ PidAlive(gwPidFilePid)
  /\ pidStart[gwPidFilePid] = gwPidFileStart
  /\ svcPc' = "squat_scanned"
  /\ svcScannedPid' = gwPidFilePid
  /\ svcScannedStart' = gwPidFileStart
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* Step 2: Sends SIGTERM to scanned pid (GatewayService.java:1009)
SvcSquatSendSigterm ==
  /\ svcPc = "squat_scanned"
  /\ svcPc' = "squat_sigterm_sent"
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped, squatPidReuseKill
     >>

\* Step 3: After 3s grace, line 1012 checks alivePid(pid) WITHOUT re-checking procStartTime -> sends SIGKILL!
SvcSquatSendSigkill ==
  /\ svcPc = "squat_sigterm_sent"
  /\ LET p == svcScannedPid
         aliveNow == PidAlive(p)
         \* PID was reused by a DIFFERENT process (startTime changed)!
         wrongTarget == aliveNow /\ pidStart[p] # svcScannedStart
     IN
     /\ IF aliveNow THEN
          /\ pidRole' = [pidRole EXCEPT ![p] = "dead"]
          /\ pidStart' = [pidStart EXCEPT ![p] = 0]
          /\ pidGwOwner' = [pidGwOwner EXCEPT ![p] = 0]
          /\ pidPpid1' = [pidPpid1 EXCEPT ![p] = FALSE]
          /\ portOwner' = IF (portOwner = "old" /\ gwPid["old"] = p) \/ (portOwner = "new" /\ gwPid["new"] = p)
                          THEN "none" ELSE portOwner
          /\ gwPc' = [g \in GWs |-> IF gwPid[g] = p /\ pidRole[p] = (IF g = "old" THEN "old_gw" ELSE "new_gw")
                                    THEN "exited" ELSE gwPc[g]]
          /\ gwHasWork' = [g \in GWs |-> IF gwPid[g] = p /\ pidRole[p] = (IF g = "old" THEN "old_gw" ELSE "new_gw")
                                         THEN FALSE ELSE gwHasWork[g]]
        ELSE
          UNCHANGED <<pidRole, pidStart, pidGwOwner, pidPpid1, portOwner, gwPc, gwHasWork>>
     /\ squatPidReuseKill' = (squatPidReuseKill \/ wrongTarget)
     /\ svcPc' = "idle"
     /\ svcScannedPid' = 0
     /\ svcScannedStart' = 0
  /\ UNCHANGED <<
       tick, gwPid, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcCloseWhenIdle, runMarkCorrupted, flagErroneousDel, prematureSvcStop, ownChildMisreaped
     >>

\* ── 11. GatewayService.onTaskRemoved (swipe-to-kill) & sticky restart (GatewayService.java:241, 272-292) ──
\* Swipe-to-kill: checks busy() (.run-active exists). If true -> closeWhenIdle=true.
\* If false -> spawns task-removed-check -> queries Updater.gatewayBusy() -> shutdownIfIdle!
SvcSwipeToKill ==
  /\ svcPc = "idle"
  /\ IF runActiveExists THEN
       /\ svcCloseWhenIdle' = TRUE
       /\ UNCHANGED <<svcPc, prematureSvcStop>>
     ELSE
       \* Checks Updater.gatewayBusy(): queries portOwner's /api/status.
       \* If portOwner = "none" (e.g. gateway booting/restarting!), pingGateway()=FALSE -> returns FALSE -> STOPS SERVICE!
       LET httpBusy == (portOwner = "old" /\ gwHasWork["old"]) \/ (portOwner = "new" /\ gwHasWork["new"])
           anyLiveWork == (GwAlive("old") /\ gwHasWork["old"]) \/ (GwAlive("new") /\ gwHasWork["new"])
       IN
       IF httpBusy THEN
         /\ svcCloseWhenIdle' = TRUE
         /\ UNCHANGED <<svcPc, prematureSvcStop>>
       ELSE
         /\ svcPc' = "stopped"
         /\ prematureSvcStop' = (prematureSvcStop \/ anyLiveWork)
         /\ UNCHANGED svcCloseWhenIdle
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcScannedPid, svcScannedStart,
       runMarkCorrupted, flagErroneousDel, ownChildMisreaped, squatPidReuseKill
     >>

\* Sticky restart onStartCommand(i == null) (GatewayService.java:241):
\* ONLY checks busy() (.run-active exists), does NOT call Updater.gatewayBusy()!
SvcStickyRestartNullIntent ==
  /\ svcPc = "idle"
  /\ ~runActiveExists
  /\ LET anyLiveWork == (GwAlive("old") /\ gwHasWork["old"]) \/ (GwAlive("new") /\ gwHasWork["new"])
     IN
     /\ svcPc' = "stopped"
     /\ prematureSvcStop' = (prematureSvcStop \/ anyLiveWork)
  /\ UNCHANGED <<
       tick, pidRole, pidStart, pidGwOwner, pidPpid1,
       gwPid, gwPc, gwHasWork, gwRetryDue, gwIntrDirty, gwDropReturnPc, gwReapedOrphans,
       portOwner, runActiveExists, runActivePid, runMarkOwner, gwPidFilePid, gwPidFileStart,
       svcScannedPid, svcScannedStart, svcCloseWhenIdle,
       runMarkCorrupted, flagErroneousDel, ownChildMisreaped, squatPidReuseKill
     >>

Next ==
  \/ \E g \in GWs : GwStartWork(g)
  \/ \E g \in GWs : GwFinishWorkReadFlag(g)
  \/ \E g \in GWs : GwDropFlagRemove(g)
  \/ \E g \in GWs, p \in Pids : GwSpawnDetachedChild(g, p)
  \/ OldGwExit
  \/ \E p \in Pids, r, d \in BOOLEAN : SpawnNewGw(p, r, d)
  \/ NewGwListen
  \/ NewGwRetryTimerFiresOnEaddrinuse
  \/ NewGwSigtermOnEaddrinuse
  \/ NewGwEaddrinuseExit
  \/ NewGwReapOrphans
  \/ \E p \in Pids : OsReusePidForOtherLive(p)
  \/ SvcSquatScan
  \/ SvcSquatSendSigterm
  \/ SvcSquatSendSigkill
  \/ SvcSwipeToKill
  \/ SvcStickyRestartNullIntent

Spec == Init /\ [][Next]_vars

\* ── Safety Invariants ────────────────────────────────────────────────────

\* 1. New Gateway failing EADDRINUSE never mutates/corrupts Old Gateway's RUN_MARK.
NoRunMarkCorruption == ~runMarkCorrupted

\* 2. While Old or New Gateway has an active run/queued work, .run-active is never
\*    erroneously deleted by the other gateway, and GatewayService never stops prematurely.
NoPrematureServiceStop == ~flagErroneousDel /\ ~prematureSvcStop

\* 3a. Combined: PID reuse or handoff gap never kills the wrong live gateway or live child process.
NoLiveProcessOrphanMisreap == ~ownChildMisreaped /\ ~squatPidReuseKill

\* 3b. Individual check for claude.mjs:199 reapOrphans() killing its OWN live detached child.
NoOwnChildOrphanMisreap == ~ownChildMisreaped

\* 3c. Individual check for GatewayService.squatted() PID-reuse SIGKILL (GatewayService.java:1012).
NoSquattedPidReuseMisreap == ~squatPidReuseKill

=============================================================================
