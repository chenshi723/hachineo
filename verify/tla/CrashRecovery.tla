--------------------------- MODULE CrashRecovery ---------------------------
(*
 * 1-to-1 TLA+ formal model of HachiNeo's dual-file + scheduler crash recovery
 * protocol under arbitrary SIGKILL and individual atomic write ENOSPC failures.
 *
 * Mapped directly to production code:
 *   - gateway/gw/queue.mjs  (RUN_MARK, INTR_FILE, saveRunMark, writeRunMark,
 *                            persistInterrupted, setInterrupted, clearInterrupted,
 *                            TRASH_HOOKS, recoverRunMark, enqueue/commitHandoff,
 *                            POST /api/chat, POST /api/interrupted/dismiss)
 *   - gateway/gw/sched.mjs  (DB.pending, store, retireOccurrence, settleHandoff,
 *                            fireNow -> enqueue(commitHandoff), RECOVER_HOOKS,
 *                            END_HOOKS, tick)
 *   - gateway/gw/run.mjs    (startRun, clearAcpTurnMarkers -> clearInterrupted)
 *   - gateway/server.mjs    (boot order: recoverRunMark after listen)
 *)
EXTENDS Naturals, FiniteSets

CONSTANTS
  MaxCrashes   \* e.g. 2 (allows multi-crash + ENOSPC recovery interleavings)

Items == {"i0", "u1", "sc1"}
\* i0: pre-existing interrupted card on session s2 (enables testing partial dismissal!)
\* u1: user message sent via POST /api/chat on session s1
\* sc1: scheduled task occurrence (taskId=t1, scheduledAt=1) on session s3

RunMarkRecord ==
  [ runs : SUBSET Items,
    queue : SUBSET Items,
    hasIntr : BOOLEAN,
    intr : SUBSET Items,
    hasHandoff : BOOLEAN,
    handoffStarted : BOOLEAN ]

NoRunMark ==
  [ runs |-> {}, queue |-> {}, hasIntr |-> FALSE, intr |-> {},
    hasHandoff |-> FALSE, handoffStarted |-> FALSE ]

VARIABLES
  \* ── Persistent disk files (each atomic write can fail with ENOSPC!) ──
  diskRmExists,       \* BOOLEAN: RUN_MARK file exists on disk
  diskRm,             \* RunMarkRecord: contents of RUN_MARK if diskRmExists
  diskIntr,           \* SUBSET Items: contents of INTR_FILE ({} = file absent)
  diskSchedPending,   \* BOOLEAN: sc1 present in DB.pending on SCHED_DB

  \* ── In-memory gateway state (WIPED on SIGKILL!) ──
  pc,                 \* control point for multi-write atomic steps & boot recovery
  memRuns,            \* RUNS
  memQueue,           \* QUEUE
  memQueueHeld,       \* SUBSET Items: subset of memQueue with q.held = TRUE
  memIntr,            \* INTERRUPTED
  memSavedIntr,       \* savedInterrupted
  memMarkedNull,      \* TRUE iff markedInterrupted === null
  memMarkedIntr,      \* value of markedInterrupted when ~memMarkedNull
  memRecHandoff,      \* recoveryHandoffs contains sc1
  memRecHandoffStart, \* recoveryHandoffs[sc1].started
  memSchedPending,    \* DB.pending contains sc1
  memHandedOff,       \* "NONE" | "QUEUED" | "STARTED" (HANDED_OFF WeakMap)

  \* ── Local variables across multi-step control points (WIPED on SIGKILL!) ──
  bootRmSnap,         \* parsed RUN_MARK snapshot held during recoverRunMark()
  bootCommitted,      \* local `committed` in recoverRunMark (queue.mjs:358)
  opTarget,           \* item being dismissed / cleared / trashed
  opPrevIntr,         \* saved `prev` before dismiss/clear for rollback
  opSavedFlag,        \* `saved` returned by setInterrupted in /api/interrupted/dismiss

  \* ── External / audit specification variables ──
  crashesLeft,        \* remaining SIGKILL faults allowed
  u1Sent,             \* user called POST /api/chat for u1
  u1Acked,            \* POST /api/chat returned HTTP 200 { ok: true }
  u1AckedDurable,     \* POST /api/chat returned 200 AND saveRunMark() succeeded
  u1Done,             \* u1 finished endRun normally
  sc1Created,         \* tick() created sc1 occurrence once
  sc1PendingAcked,    \* tick() persisted sc1 to DB.pending (store() succeeded)
  sc1AutoExecCount,   \* number of AUTOMATIC startRun executions of sc1 (without user clicking ⚡)
  sc1ExecCount,       \* total startRun executions of sc1 (including user clicking ⚡ on recovered held item)
  sc1ExecAfterDone,   \* TRUE if sc1 ran a second time AFTER already completing endRun!
  sc1Done,            \* sc1 completed endRun normally
  sc1WasResumed,      \* TRUE if current sc1 in memQueue was manually resumed by user (⚡)
  dismissRequested,   \* SUBSET Items: cards the user/system explicitly requested dismissing
  dismissedCards      \* SUBSET Items: cards whose dismissal/clear returned ok=true

vars == <<
  diskRmExists, diskRm, diskIntr, diskSchedPending,
  pc, memRuns, memQueue, memQueueHeld, memIntr, memSavedIntr,
  memMarkedNull, memMarkedIntr, memRecHandoff, memRecHandoffStart,
  memSchedPending, memHandedOff,
  bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
  crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
  sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
  dismissRequested, dismissedCards
>>

Init ==
  /\ diskRmExists = FALSE
  /\ diskRm = NoRunMark
  /\ diskIntr \in {{}, {"i0"}}       \* start with either empty INTR_FILE or pre-existing card i0
  /\ diskSchedPending = FALSE
  /\ pc = "running"
  /\ memRuns = {}
  /\ memQueue = {}
  /\ memQueueHeld = {}
  /\ memIntr = diskIntr
  /\ memSavedIntr = diskIntr
  /\ memMarkedNull = TRUE
  /\ memMarkedIntr = {}
  /\ memRecHandoff = FALSE
  /\ memRecHandoffStart = FALSE
  /\ memSchedPending = FALSE
  /\ memHandedOff = "NONE"
  /\ bootRmSnap = NoRunMark
  /\ bootCommitted = TRUE
  /\ opTarget = "i0"
  /\ opPrevIntr = {}
  /\ opSavedFlag = FALSE
  /\ crashesLeft = MaxCrashes
  /\ u1Sent = FALSE
  /\ u1Acked = FALSE
  /\ u1AckedDurable = FALSE
  /\ u1Done = FALSE
  /\ sc1Created = FALSE
  /\ sc1PendingAcked = FALSE
  /\ sc1AutoExecCount = 0
  /\ sc1ExecCount = 0
  /\ sc1ExecAfterDone = FALSE
  /\ sc1Done = FALSE
  /\ sc1WasResumed = FALSE
  /\ dismissRequested = {}
  /\ dismissedCards = {}

\* ── Helper: pure computation of writeRunMark(intrIsNull, intrVal) (queue.mjs:219-252) ──
\* Note: In JS, !interrupted is TRUE iff intrIsNull = TRUE (because [] is truthy!).
\* When empty (runs={}, queue={}, intrIsNull, ~handoff): fs.rmSync(RUN_MARK) -> succeeds!
\* Otherwise: writeAtomic(RUN_MARK) -> controlled by rmWriteOk \in BOOLEAN (FALSE = ENOSPC).
WriteRunMarkEffect(runs, queue, intrIsNull, intrVal, recHo, recHoStart, rmWriteOk) ==
  IF runs = {} /\ queue = {} /\ intrIsNull /\ ~recHo THEN
    [ ok |-> TRUE,
      exists |-> FALSE,
      rm |-> NoRunMark,
      mNull |-> TRUE,
      mVal |-> {} ]
  ELSE IF rmWriteOk THEN
    [ ok |-> TRUE,
      exists |-> TRUE,
      rm |-> [ runs |-> runs, queue |-> queue,
               hasIntr |-> ~intrIsNull, intr |-> IF intrIsNull THEN {} ELSE intrVal,
               hasHandoff |-> recHo, handoffStarted |-> recHoStart ],
      mNull |-> intrIsNull,
      mVal |-> IF intrIsNull THEN {} ELSE intrVal ]
  ELSE
    [ ok |-> FALSE,
      exists |-> diskRmExists,
      rm |-> diskRm,
      mNull |-> memMarkedNull,
      mVal |-> memMarkedIntr ]

\* ── Helper: single-step persistInterrupted (used when markedInterrupted matches or null) ──
\* Note: queue.mjs:269 uses fs.rmSync when INTERRUPTED is empty (succeeds even on ENOSPC),
\* and writeAtomic(INTR_FILE) when non-empty (controlled by intrWriteOk \in BOOLEAN).
PersistIntrDirect(intrVal, intrWriteOk) ==
  IF intrVal = {} THEN
    [ ok |-> TRUE, dIntr |-> {}, sIntr |-> {} ]
  ELSE IF intrWriteOk THEN
    [ ok |-> TRUE, dIntr |-> intrVal, sIntr |-> intrVal ]
  ELSE
    [ ok |-> FALSE, dIntr |-> diskIntr, sIntr |-> memSavedIntr ]

\* ── Helper: saveRunMark() (queue.mjs:205-211) ────────────────────────────
\* Step 1: dirty = (memIntr # memSavedIntr) /\ ~persistInterrupted()
\* Step 2: writeRunMark(dirty ? memIntr : null)
SaveRunMarkEffect(runs, queue, intrVal, savedIntr, mNull, mVal, recHo, recHoStart, rmWriteOk1, intrWriteOk, rmWriteOk2) ==
  LET needPersist == (intrVal # savedIntr)
      needPreRm == needPersist /\ (~mNull) /\ (mVal # intrVal)
      preRm == IF needPreRm
               THEN WriteRunMarkEffect(runs, queue, FALSE, intrVal, recHo, recHoStart, rmWriteOk1)
               ELSE [ ok |-> TRUE, exists |-> diskRmExists, rm |-> diskRm, mNull |-> mNull, mVal |-> mVal ]
      pRes == IF needPersist /\ preRm.ok
              THEN PersistIntrDirect(intrVal, intrWriteOk)
              ELSE [ ok |-> ~needPersist, dIntr |-> diskIntr, sIntr |-> savedIntr ]
      dirty == needPersist /\ ~pRes.ok
      \* Final writeRunMark uses updated diskRm/marked state from preRm
      finalEmpty == runs = {} /\ queue = {} /\ (~dirty) /\ ~recHo
      finalOk == IF finalEmpty THEN TRUE ELSE rmWriteOk2
  IN
  [ ok |-> finalOk,
    dRmExists |-> IF finalEmpty THEN FALSE ELSE IF rmWriteOk2 THEN TRUE ELSE preRm.exists,
    dRm |-> IF finalEmpty THEN NoRunMark
            ELSE IF rmWriteOk2 THEN
              [ runs |-> runs, queue |-> queue,
                hasIntr |-> dirty, intr |-> IF dirty THEN intrVal ELSE {},
                hasHandoff |-> recHo, handoffStarted |-> recHoStart ]
            ELSE preRm.rm,
    mNull |-> IF finalEmpty THEN TRUE ELSE IF rmWriteOk2 THEN ~dirty ELSE preRm.mNull,
    mVal |-> IF finalEmpty THEN {} ELSE IF rmWriteOk2 THEN (IF dirty THEN intrVal ELSE {}) ELSE preRm.mVal,
    dIntr |-> pRes.dIntr,
    sIntr |-> pRes.sIntr ]

\* =========================================================================
\* 1. SIGKILL CRASH AT ANY CONTROL POINT & REBOOT (queue.mjs:258, 323-381)
\* =========================================================================
SigkillAndBoot ==
  /\ crashesLeft > 0
  /\ crashesLeft' = crashesLeft - 1
  \* Module load: queue.mjs:258-264 reads INTR_FILE; sched.mjs:77 reads SCHED_DB
  /\ memRuns' = {}
  /\ memQueue' = {}
  /\ memQueueHeld' = {}
  /\ memRecHandoff' = FALSE
  /\ memRecHandoffStart' = FALSE
  /\ memSchedPending' = diskSchedPending
  /\ memHandedOff' = "NONE"
  /\ opTarget' = "i0"
  /\ opPrevIntr' = {}
  /\ opSavedFlag' = FALSE
  /\ IF ~diskRmExists THEN
       \* recoverRunMark(): ENOENT -> returns immediately!
       /\ pc' = "running"
       /\ memIntr' = diskIntr
       /\ memSavedIntr' = diskIntr
       /\ memMarkedNull' = TRUE
       /\ memMarkedIntr' = {}
       /\ bootRmSnap' = NoRunMark
       /\ bootCommitted' = TRUE
     ELSE
       \* recoverRunMark(): parses RUN_MARK (queue.mjs:344-370)
       LET m == diskRm
           fresh == m.runs
           hasSnap == m.hasIntr
           baseIntr == IF hasSnap THEN m.intr ELSE diskIntr
           nextIntr == baseIntr \cup fresh
       IN
       /\ bootRmSnap' = m
       /\ IF fresh # {} \/ hasSnap THEN
            /\ pc' = "boot_recover_intr"
            /\ memIntr' = nextIntr
            /\ memSavedIntr' = diskIntr
            /\ memMarkedNull' = FALSE
            /\ memMarkedIntr' = nextIntr      \* queue.mjs:366 markedInterrupted = INTERRUPTED
            /\ bootCommitted' = TRUE
          ELSE
            /\ pc' = "boot_recover_hooks"
            /\ memIntr' = diskIntr
            /\ memSavedIntr' = diskIntr
            /\ memMarkedNull' = TRUE
            /\ memMarkedIntr' = {}
            /\ bootCommitted' = TRUE
  /\ UNCHANGED <<
       diskRmExists, diskRm, diskIntr, diskSchedPending,
       u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done,
       dismissRequested, dismissedCards
     >>
  /\ sc1WasResumed' = FALSE

\* Boot Step 1: persistInterrupted() inside recoverRunMark (queue.mjs:367)
BootRecoverPersistIntr(intrWriteOk) ==
  /\ pc = "boot_recover_intr"
  /\ LET pRes == PersistIntrDirect(memIntr, intrWriteOk)
     IN
     /\ diskIntr' = pRes.dIntr
     /\ memSavedIntr' = pRes.sIntr
     /\ bootCommitted' = pRes.ok
     /\ pc' = "boot_recover_hooks"
  /\ UNCHANGED <<
       diskRmExists, diskRm, diskSchedPending,
       memRuns, memQueue, memQueueHeld, memIntr, memMarkedNull, memMarkedIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* Boot Step 2: restoreQueue(queued) + RECOVER_HOOKS (queue.mjs:371-378, sched.mjs:619-649)
BootRecoverHooks(schedStoreOk) ==
  /\ pc = "boot_recover_hooks"
  /\ LET m == bootRmSnap
         \* restoreQueue: restores m.queue into QUEUE with held = TRUE
         restoredQ == m.queue
         \* sched.mjs:621-631 RECOVER_HOOKS
         evStarted == ("sc1" \in m.runs) \/ ("sc1" \in memIntr) \/ (m.hasHandoff /\ m.handoffStarted)
         evQueued == ("sc1" \in m.queue) \/ (m.hasHandoff /\ ~m.handoffStarted)
         matched == memSchedPending /\ (evStarted \/ evQueued)
     IN
     /\ memQueue' = restoredQ
     /\ memQueueHeld' = restoredQ
     /\ IF matched THEN
          /\ memHandedOff' = IF evStarted THEN "STARTED" ELSE "QUEUED"
          /\ IF schedStoreOk THEN
               /\ diskSchedPending' = FALSE
               /\ memSchedPending' = FALSE
               /\ memRecHandoff' = FALSE
               /\ memRecHandoffStart' = FALSE
             ELSE
               /\ diskSchedPending' = diskSchedPending
               /\ memSchedPending' = TRUE
               /\ memRecHandoff' = TRUE
               /\ memRecHandoffStart' = evStarted
        ELSE
          /\ UNCHANGED <<diskSchedPending, memSchedPending, memHandedOff, memRecHandoff, memRecHandoffStart>>
     /\ pc' = "boot_recover_save_rm"
  /\ UNCHANGED <<
       diskRmExists, diskRm, diskIntr,
       memRuns, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* Boot Step 3: if (committed && !saveRunMark()) log(...) (queue.mjs:380)
BootRecoverSaveRm(rmWriteOk) ==
  /\ pc = "boot_recover_save_rm"
  /\ IF bootCommitted THEN
       \* Here memIntr = memSavedIntr, so dirty = FALSE -> writeRunMark(null)
       LET w == WriteRunMarkEffect(memRuns, memQueue, TRUE, {}, memRecHandoff, memRecHandoffStart, rmWriteOk)
       IN
       /\ diskRmExists' = w.exists
       /\ diskRm' = w.rm
       /\ memMarkedNull' = w.mNull
       /\ memMarkedIntr' = w.mVal
     ELSE
       UNCHANGED <<diskRmExists, diskRm, memMarkedNull, memMarkedIntr>>
  /\ pc' = "running"
  /\ bootRmSnap' = NoRunMark
  /\ bootCommitted' = TRUE
  /\ UNCHANGED <<
       diskIntr, diskSchedPending,
       memRuns, memQueue, memQueueHeld, memIntr, memSavedIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* =========================================================================
\* 2. USER CHAT POST /api/chat (queue.mjs:861-865, 925-960)
\* =========================================================================
\* Note: enqueue() calls publishState() -> saveRunMark(), IGNORES return value,
\* and /api/chat returns HTTP 200 { ok: true }!
UserChatSend(rmOk1, intrOk, rmOk2) ==
  /\ pc = "running"
  /\ ~u1Sent
  /\ u1Sent' = TRUE
  /\ LET nextQ == memQueue \cup {"u1"}
         s == SaveRunMarkEffect(memRuns, nextQ, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
                                memRecHandoff, memRecHandoffStart, rmOk1, intrOk, rmOk2)
     IN
     /\ memQueue' = nextQ
     /\ diskRmExists' = s.dRmExists
     /\ diskRm' = s.dRm
     /\ diskIntr' = s.dIntr
     /\ memSavedIntr' = s.sIntr
     /\ memMarkedNull' = s.mNull
     /\ memMarkedIntr' = s.mVal
     /\ u1Acked' = TRUE
     /\ u1AckedDurable' = s.ok
  /\ UNCHANGED <<
       diskSchedPending, pc, memRuns, memQueueHeld, memIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Done, sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* =========================================================================
\* 3. SCHEDULED TASK OCCURRENCE HANDOFF (sched.mjs:562-569, 744-812, queue.mjs:811-820)
\* =========================================================================

\* tick(): creates occurrence sc1 and atomically stores DB.pending = [sc1] (sched.mjs:804-805)
SchedTickCreatePending(schedStoreOk) ==
  /\ pc = "running"
  /\ ~sc1Created
  /\ ~memSchedPending
  /\ IF schedStoreOk THEN
       /\ sc1Created' = TRUE
       /\ sc1PendingAcked' = TRUE
       /\ diskSchedPending' = TRUE
       /\ memSchedPending' = TRUE
     ELSE
       \* store() failed -> DB.pending.pop(), nothing committed
       UNCHANGED <<sc1Created, sc1PendingAcked, diskSchedPending, memSchedPending>>
  /\ UNCHANGED <<
       diskRmExists, diskRm, diskIntr,
       pc, memRuns, memQueue, memQueueHeld, memIntr, memSavedIntr,
       memMarkedNull, memMarkedIntr, memRecHandoff, memRecHandoffStart, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed, dismissRequested, dismissedCards
     >>

\* tick() / fireNow() -> enqueue(sc1, () => retireOccurrence(sc1)) STEP 1 (queue.mjs:811-813):
\* QUEUE.push(sc1); saveRunMark().
\* Note: tick() lines 757-761 first check didStart / HANDED_OFF / QUEUE:
\*   if already handed off -> calls settleHandoff (retireOccurrence) instead of re-firing!
SchedTickOrFire(rmOk1, intrOk, rmOk2, schedStoreOk) ==
  /\ pc = "running"
  /\ memSchedPending
  /\ LET didStart == (memHandedOff = "STARTED") \/ ("sc1" \in memRuns) \/ ("sc1" \in memIntr)
         alreadyInFlight == didStart \/ (memHandedOff # "NONE") \/ ("sc1" \in memQueue)
     IN
     IF alreadyInFlight THEN
       \* sched.mjs:758 settleHandoff -> retireOccurrence -> store()
       /\ IF schedStoreOk THEN
            /\ diskSchedPending' = FALSE
            /\ memSchedPending' = FALSE
            /\ memRecHandoff' = FALSE
            /\ memRecHandoffStart' = FALSE
          ELSE
            UNCHANGED <<diskSchedPending, memSchedPending, memRecHandoff, memRecHandoffStart>>
       /\ UNCHANGED <<
            diskRmExists, diskRm, diskIntr,
            pc, memRuns, memQueue, memQueueHeld, memIntr, memSavedIntr,
            memMarkedNull, memMarkedIntr, memHandedOff,
            bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
            crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
            sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed, dismissRequested, dismissedCards
          >>
     ELSE
       \* sched.mjs:761 -> fireNow -> queue.mjs:812 QUEUE.push(sc1); saveRunMark()
       LET nextQ == memQueue \cup {"sc1"}
           s == SaveRunMarkEffect(memRuns, nextQ, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
                                  memRecHandoff, memRecHandoffStart, rmOk1, intrOk, rmOk2)
       IN
       IF s.ok THEN
         \* saveRunMark() succeeded! Now pause at pc="sched_handoff_commit" BEFORE commitHandoff()!
         /\ pc' = "sched_handoff_commit"
         /\ memQueue' = nextQ
         /\ diskRmExists' = s.dRmExists
         /\ diskRm' = s.dRm
         /\ diskIntr' = s.dIntr
         /\ memSavedIntr' = s.sIntr
         /\ memMarkedNull' = s.mNull
         /\ memMarkedIntr' = s.mVal
         /\ UNCHANGED <<
              diskSchedPending, memRuns, memQueueHeld, memIntr,
              memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
              bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
              crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
              sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed, dismissRequested, dismissedCards
            >>
       ELSE
         \* saveRunMark() failed -> QUEUE.pop() immediately, returns null
         /\ diskRmExists' = s.dRmExists
         /\ diskRm' = s.dRm
         /\ diskIntr' = s.dIntr
         /\ memSavedIntr' = s.sIntr
         /\ memMarkedNull' = s.mNull
         /\ memMarkedIntr' = s.mVal
         /\ UNCHANGED <<
              diskSchedPending, pc, memRuns, memQueue, memQueueHeld, memIntr,
              memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
              bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
              crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
              sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed, dismissRequested, dismissedCards
            >>

\* enqueue(commitHandoff) STEP 2: commitHandoff() = retireOccurrence(sc1) (queue.mjs:813, sched.mjs:393)
SchedHandoffCommit(schedStoreOk) ==
  /\ pc = "sched_handoff_commit"
  /\ IF schedStoreOk THEN
       /\ diskSchedPending' = FALSE
       /\ memSchedPending' = FALSE
       /\ memRecHandoff' = FALSE
       /\ memRecHandoffStart' = FALSE
       /\ pc' = "running"
       /\ UNCHANGED memQueue
     ELSE
       \* store() FAILED! queue.mjs:814 QUEUE.pop(); about to call rollback saveRunMark() (line 815)!
       /\ memQueue' = memQueue \ {"sc1"}
       /\ pc' = "sched_handoff_rollback"
       /\ UNCHANGED <<diskSchedPending, memSchedPending, memRecHandoff, memRecHandoffStart>>
  /\ UNCHANGED <<
       diskRmExists, diskRm, diskIntr,
       memRuns, memQueueHeld, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* enqueue(commitHandoff) STEP 3: rollback saveRunMark() after QUEUE.pop() (queue.mjs:815)
SchedHandoffRollback(rmOk1, intrOk, rmOk2) ==
  /\ pc = "sched_handoff_rollback"
  /\ LET s == SaveRunMarkEffect(memRuns, memQueue, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
                                memRecHandoff, memRecHandoffStart, rmOk1, intrOk, rmOk2)
     IN
     /\ diskRmExists' = s.dRmExists
     /\ diskRm' = s.dRm
     /\ diskIntr' = s.dIntr
     /\ memSavedIntr' = s.sIntr
     /\ memMarkedNull' = s.mNull
     /\ memMarkedIntr' = s.mVal
     /\ pc' = "running"
  /\ UNCHANGED <<
       diskSchedPending, memRuns, memQueue, memQueueHeld, memIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* =========================================================================
\* 4. QUEUE PUMP, USER RESUME HELD (⚡), START RUN, END RUN
\* =========================================================================

\* User clicks ⚡ (promote) on a recovered held queue item (queue.mjs:988-1008)
UserResumeHeld(x, rmOk1, intrOk, rmOk2) ==
  /\ pc = "running"
  /\ x \in memQueueHeld
  /\ LET nextHeld == memQueueHeld \ {x}
         s == SaveRunMarkEffect(memRuns, memQueue, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
                                memRecHandoff, memRecHandoffStart, rmOk1, intrOk, rmOk2)
     IN
     /\ memQueueHeld' = nextHeld
     /\ diskRmExists' = s.dRmExists
     /\ diskRm' = s.dRm
     /\ diskIntr' = s.dIntr
     /\ memSavedIntr' = s.sIntr
     /\ memMarkedNull' = s.mNull
     /\ memMarkedIntr' = s.mVal
     /\ sc1WasResumed' = IF x = "sc1" THEN TRUE ELSE sc1WasResumed
  /\ UNCHANGED <<
       diskSchedPending, pc, memRuns, memQueue, memIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done,
       dismissRequested, dismissedCards
     >>

\* pump() -> startRun(x) (queue.mjs:753-775, run.mjs:502-520)
PumpStartRun(x, rmOk1, intrOk, rmOk2) ==
  /\ pc = "running"
  /\ x \in memQueue
  /\ x \notin memQueueHeld
  /\ x \notin memRuns
  /\ LET nextQ == memQueue \ {x}
         nextR == memRuns \cup {x}
         s == SaveRunMarkEffect(nextR, nextQ, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
                                memRecHandoff, memRecHandoffStart, rmOk1, intrOk, rmOk2)
     IN
     /\ memQueue' = nextQ
     /\ memRuns' = nextR
     /\ diskRmExists' = s.dRmExists
     /\ diskRm' = s.dRm
     /\ diskIntr' = s.dIntr
     /\ memSavedIntr' = s.sIntr
     /\ memMarkedNull' = s.mNull
     /\ memMarkedIntr' = s.mVal
     /\ sc1ExecCount' = IF x = "sc1" /\ sc1ExecCount < 2 THEN sc1ExecCount + 1 ELSE sc1ExecCount
     /\ sc1AutoExecCount' = IF x = "sc1" /\ ~sc1WasResumed /\ sc1AutoExecCount < 2 THEN sc1AutoExecCount + 1 ELSE sc1AutoExecCount
     /\ sc1ExecAfterDone' = IF x = "sc1" /\ sc1Done THEN TRUE ELSE sc1ExecAfterDone
     /\ sc1WasResumed' = IF x = "sc1" THEN FALSE ELSE sc1WasResumed
     /\ dismissedCards' = dismissedCards \ {x}
     /\ dismissRequested' = dismissRequested \ {x}
  /\ UNCHANGED <<
       diskSchedPending, pc, memQueueHeld, memIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1Done
     >>

\* endRun(x) (queue.mjs:590-605, sched.mjs:665-729)
EndRun(x, rmOk1, intrOk, rmOk2) ==
  /\ pc = "running"
  /\ x \in memRuns
  /\ LET nextR == memRuns \ {x}
         s == SaveRunMarkEffect(nextR, memQueue, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
                                memRecHandoff, memRecHandoffStart, rmOk1, intrOk, rmOk2)
     IN
     /\ memRuns' = nextR
     /\ diskRmExists' = s.dRmExists
     /\ diskRm' = s.dRm
     /\ diskIntr' = s.dIntr
     /\ memSavedIntr' = s.sIntr
     /\ memMarkedNull' = s.mNull
     /\ memMarkedIntr' = s.mVal
     /\ u1Done' = IF x = "u1" THEN TRUE ELSE u1Done
     /\ sc1Done' = IF x = "sc1" THEN TRUE ELSE sc1Done
  /\ UNCHANGED <<
       diskSchedPending, pc, memQueue, memQueueHeld, memIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* =========================================================================
\* 5. DISMISS INTERRUPTED CARD: POST /api/interrupted/dismiss (queue.mjs:962-976)
\*    AND clearInterrupted(sid) (queue.mjs:289-297)
\* =========================================================================

\* Step 1 of /api/interrupted/dismiss: setInterrupted(next) -> persistInterrupted() Step 1 (writeRunMark if needed)
DismissStart(x, rmWriteOk) ==
  /\ pc = "running"
  /\ x \in memIntr
  /\ LET nextIntr == memIntr \ {x}
         needPreRm == (~memMarkedNull) /\ (memMarkedIntr # nextIntr)
     IN
     IF needPreRm THEN
       LET w == WriteRunMarkEffect(memRuns, memQueue, FALSE, nextIntr, memRecHandoff, memRecHandoffStart, rmWriteOk)
       IN
       IF w.ok THEN
         /\ opTarget' = x
         /\ opPrevIntr' = memIntr
         /\ memIntr' = nextIntr
         /\ diskRmExists' = w.exists
         /\ diskRm' = w.rm
         /\ memMarkedNull' = w.mNull
         /\ memMarkedIntr' = w.mVal
         \* Pause BEFORE writing INTR_FILE so SIGKILL can strike between RUN_MARK and INTR_FILE!
         /\ pc' = "dismiss_write_intr"
         /\ UNCHANGED opSavedFlag
       ELSE
         \* persistInterrupted() returned FALSE! Proceed to line 968 publishState()!
         /\ opTarget' = x
         /\ opPrevIntr' = memIntr
         /\ memIntr' = nextIntr
         /\ opSavedFlag' = FALSE
         /\ pc' = "dismiss_pub_state"
         /\ UNCHANGED <<diskRmExists, diskRm, memMarkedNull, memMarkedIntr>>
     ELSE
       /\ opTarget' = x
       /\ opPrevIntr' = memIntr
       /\ memIntr' = nextIntr
       /\ pc' = "dismiss_write_intr"
       /\ UNCHANGED <<diskRmExists, diskRm, memMarkedNull, memMarkedIntr, opSavedFlag>>
  /\ dismissRequested' = dismissRequested \cup {x}
  /\ UNCHANGED <<
       diskIntr, diskSchedPending,
       memRuns, memQueue, memQueueHeld, memSavedIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissedCards
     >>

\* Step 2 of /api/interrupted/dismiss: persistInterrupted() writes/deletes INTR_FILE (queue.mjs:269-271)
DismissWriteIntr(intrWriteOk) ==
  /\ pc = "dismiss_write_intr"
  /\ LET pRes == PersistIntrDirect(memIntr, intrWriteOk)
     IN
     /\ diskIntr' = pRes.dIntr
     /\ memSavedIntr' = pRes.sIntr
     /\ opSavedFlag' = pRes.ok
     /\ pc' = "dismiss_pub_state"
  /\ UNCHANGED <<
       diskRmExists, diskRm, diskSchedPending,
       memRuns, memQueue, memQueueHeld, memIntr, memMarkedNull, memMarkedIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opTarget, opPrevIntr,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissRequested, dismissedCards
     >>

\* Step 3 of /api/interrupted/dismiss: publishState() + rollback or HTTP 200 (queue.mjs:968-975)
DismissPublishState(rmOk1, intrOk, rmOk2) ==
  /\ pc = "dismiss_pub_state"
  /\ LET s == SaveRunMarkEffect(memRuns, memQueue, memIntr, memSavedIntr, memMarkedNull, memMarkedIntr,
                                memRecHandoff, memRecHandoffStart, rmOk1, intrOk, rmOk2)
         accepted == opSavedFlag \/ s.ok
     IN
     /\ diskRmExists' = s.dRmExists
     /\ diskRm' = s.dRm
     /\ diskIntr' = s.dIntr
     /\ memSavedIntr' = s.sIntr
     /\ memMarkedNull' = s.mNull
     /\ memMarkedIntr' = s.mVal
     /\ IF accepted THEN
          /\ dismissedCards' = dismissedCards \cup {opTarget}
          /\ UNCHANGED <<memIntr, dismissRequested>>
        ELSE
          \* queue.mjs:970 if (!saved && !pub) INTERRUPTED = prev; return 500
          /\ memIntr' = opPrevIntr
          /\ dismissRequested' = dismissRequested \ {opTarget}
          /\ UNCHANGED dismissedCards
     /\ pc' = "running"
     /\ opTarget' = "i0"
     /\ opPrevIntr' = {}
     /\ opSavedFlag' = FALSE
  /\ UNCHANGED <<
       diskSchedPending, memRuns, memQueue, memQueueHeld,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed
     >>

\* clearInterrupted(sid) (queue.mjs:289-297) — returns TRUE iff persistInterrupted() succeeded!
ClearInterruptedStep1(x, rmWriteOk) ==
  /\ pc = "running"
  /\ x \in memIntr
  /\ LET nextIntr == memIntr \ {x}
         needPreRm == (~memMarkedNull) /\ (memMarkedIntr # nextIntr)
     IN
     IF needPreRm THEN
       LET w == WriteRunMarkEffect(memRuns, memQueue, FALSE, nextIntr, memRecHandoff, memRecHandoffStart, rmWriteOk)
       IN
       IF w.ok THEN
         /\ opTarget' = x
         /\ opPrevIntr' = memIntr
         /\ memIntr' = nextIntr
         /\ diskRmExists' = w.exists
         /\ diskRm' = w.rm
         /\ memMarkedNull' = w.mNull
         /\ memMarkedIntr' = w.mVal
         /\ dismissRequested' = dismissRequested \cup {x}
         /\ pc' = "clear_intr_write_intr"
       ELSE
         \* Failed -> clearInterrupted rolls back INTERRUPTED = prev and returns FALSE!
         /\ UNCHANGED <<opTarget, opPrevIntr, memIntr, diskRmExists, diskRm, memMarkedNull, memMarkedIntr, dismissRequested, pc>>
     ELSE
       /\ opTarget' = x
       /\ opPrevIntr' = memIntr
       /\ memIntr' = nextIntr
       /\ dismissRequested' = dismissRequested \cup {x}
       /\ pc' = "clear_intr_write_intr"
       /\ UNCHANGED <<diskRmExists, diskRm, memMarkedNull, memMarkedIntr>>
  /\ UNCHANGED <<
       diskIntr, diskSchedPending,
       memRuns, memQueue, memQueueHeld, memSavedIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed,
       dismissedCards
     >>

ClearInterruptedStep2(intrWriteOk) ==
  /\ pc = "clear_intr_write_intr"
  /\ LET pRes == PersistIntrDirect(memIntr, intrWriteOk)
     IN
     IF pRes.ok THEN
       /\ diskIntr' = pRes.dIntr
       /\ memSavedIntr' = pRes.sIntr
       /\ dismissedCards' = dismissedCards \cup {opTarget}
       /\ UNCHANGED <<memIntr, dismissRequested>>
     ELSE
       \* persistInterrupted() returned FALSE -> rollback memIntr = opPrevIntr!
       /\ memIntr' = opPrevIntr
       /\ dismissRequested' = dismissRequested \ {opTarget}
       /\ UNCHANGED <<diskIntr, memSavedIntr, dismissedCards>>
  /\ pc' = "running"
  /\ opTarget' = "i0"
  /\ opPrevIntr' = {}
  /\ UNCHANGED <<
       diskRmExists, diskRm, diskSchedPending,
       memRuns, memQueue, memQueueHeld, memMarkedNull, memMarkedIntr,
       memRecHandoff, memRecHandoffStart, memSchedPending, memHandedOff,
       bootRmSnap, bootCommitted, opSavedFlag,
       crashesLeft, u1Sent, u1Acked, u1AckedDurable, u1Done,
       sc1Created, sc1PendingAcked, sc1AutoExecCount, sc1ExecCount, sc1ExecAfterDone, sc1Done, sc1WasResumed
     >>

Next ==
  \/ SigkillAndBoot
  \/ \E ok \in BOOLEAN : BootRecoverPersistIntr(ok)
  \/ \E ok \in BOOLEAN : BootRecoverHooks(ok)
  \/ \E ok \in BOOLEAN : BootRecoverSaveRm(ok)
  \/ \E a, b, c \in BOOLEAN : UserChatSend(a, b, c)
  \/ \E ok \in BOOLEAN : SchedTickCreatePending(ok)
  \/ \E a, b, c, d \in BOOLEAN : SchedTickOrFire(a, b, c, d)
  \/ \E ok \in BOOLEAN : SchedHandoffCommit(ok)
  \/ \E a, b, c \in BOOLEAN : SchedHandoffRollback(a, b, c)
  \/ \E x \in Items, a, b, c \in BOOLEAN : UserResumeHeld(x, a, b, c)
  \/ \E x \in Items, a, b, c \in BOOLEAN : PumpStartRun(x, a, b, c)
  \/ \E x \in Items, a, b, c \in BOOLEAN : EndRun(x, a, b, c)
  \/ \E x \in Items, ok \in BOOLEAN : DismissStart(x, ok)
  \/ \E ok \in BOOLEAN : DismissWriteIntr(ok)
  \/ \E a, b, c \in BOOLEAN : DismissPublishState(a, b, c)
  \/ \E x \in Items, ok \in BOOLEAN : ClearInterruptedStep1(x, ok)
  \/ \E ok \in BOOLEAN : ClearInterruptedStep2(ok)

Spec == Init /\ [][Next]_vars

\* ── Safety Invariants ────────────────────────────────────────────────────

\* 1a. Once a user message or pending scheduled occurrence is acknowledged,
\*     after boot recovery completes (pc = "running"), it is NEVER silently lost!
NoSilentMessageLoss ==
  pc = "running" =>
    /\ (u1Acked /\ ~u1Done /\ "u1" \notin dismissRequested) =>
         ("u1" \in memRuns \/ "u1" \in memQueue \/ "u1" \in memIntr)
    /\ (sc1PendingAcked /\ ~sc1Done /\ "sc1" \notin dismissRequested) =>
         (memSchedPending \/ "sc1" \in memRuns \/ "sc1" \in memQueue \/ "sc1" \in memIntr)

\* 1b. Stronger sub-check: if /api/chat's initial saveRunMark() SUCCEEDED (u1AckedDurable),
\*     can a subsequent crash / ENOSPC still silently lose u1 or sc1?
NoSilentMessageLossAfterDurableAck ==
  pc = "running" =>
    /\ (u1AckedDurable /\ ~u1Done /\ "u1" \notin dismissRequested) =>
         ("u1" \in memRuns \/ "u1" \in memQueue \/ "u1" \in memIntr)
    /\ (sc1PendingAcked /\ ~sc1Done /\ "sc1" \notin dismissRequested) =>
         (memSchedPending \/ "sc1" \in memRuns \/ "sc1" \in memQueue \/ "sc1" \in memIntr)

\* 2. Once an interrupted card is successfully dismissed (dismiss HTTP 200 or clearInterrupted=true),
\*    a subsequent crash + restart NEVER resurrects it!
NoResurrectedDismissal ==
  pc = "running" => (\A x \in dismissedCards : x \notin memIntr)

\* 3a. Scheduled occurrence NEVER automatically executes twice (without manual ⚡ resume)!
NoAutoDoubleScheduledDelivery ==
  sc1AutoExecCount <= 1

\* 3b. Scheduled occurrence NEVER executes again AFTER already completing endRun (sc1Done=TRUE),
\*     even if user clicks ⚡ on a stale recovered queue item!
NoReplayAfterCompletedSched ==
  ~sc1ExecAfterDone

\* 3c. Strict: scheduled occurrence executes at most once total (even across crash + manual ⚡).
NoDoubleScheduledDelivery ==
  sc1ExecCount <= 1

=============================================================================
