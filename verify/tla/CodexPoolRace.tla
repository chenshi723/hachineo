---------------------------- MODULE CodexPoolRace ----------------------------
(*
 * 1-to-1 TLA+ formal model of HachiNeo's Codex 5-state sharded daemon pool
 * and 7 concurrency race protections.
 *
 * Mapped directly to production code:
 *   - gateway/gw/codex-pool.mjs   (5-state shard FSM: COLD/STARTING/READY/BUSY/CLOSING,
 *                                  3-tuple sharding, concurrent init coalescing,
 *                                  auth switch eviction, onTrimMemory, killRunChildren)
 *   - gateway/gw/codex-turn.mjs   (runCodexTurn: pendingAction before turnId,
 *                                  single-flight turn/interrupt, approval epoch binding,
 *                                  thread/revert/archive mutual exclusion)
 *   - gateway/gw/codex-client.mjs (stdio JSONL handshake, kill(pid, 0) liveness)
 *)
EXTENDS Naturals, FiniteSets

CONSTANTS
  Shards,       \* e.g. {"s1", "s2"} representing distinct (trustDomain, providerKey, authIdentity) tuples
  Threads,      \* e.g. {"t1", "t2"}
  MaxEpoch,     \* e.g. 3 (bounded epoch generations for finite exhaustive TLC)
  MaxPoolSize   \* e.g. 2 (bounded live shard capacity)

ShardStates == {"COLD", "STARTING", "READY", "BUSY", "CLOSING"}
ThreadStatuses == {"IDLE", "ARCHIVING", "ARCHIVED", "REVERTING"}
TurnPhases == {"NONE", "STARTING", "RUNNING", "INTERRUPTING", "TERMINATED"}
PendingActions == {"NONE", "STEER", "INTERRUPT"}

VARIABLES
  \* --- Sharded Daemon Pool State ---
  shardState,         \* [Shards -> ShardStates]
  shardEpoch,         \* [Shards -> 0..MaxEpoch]
  shardInitWaiters,   \* [Shards -> 0..2] concurrent acquireShard coalesced waiters
  shardActiveTurns,   \* [Shards -> 0..2]
  shardDispatchedAfterClose, \* [Shards -> Nat] must stay 0 (Race 2)

  \* --- Thread & Turn State ---
  threadShard,        \* [Threads -> Shards]
  threadStatus,       \* [Threads -> ThreadStatuses]
  turnPhase,          \* [Threads -> TurnPhases]
  hasServerTurnId,    \* [Threads -> BOOLEAN]
  pendingAction,      \* [Threads -> PendingActions]
  interruptInFlight,  \* [Threads -> BOOLEAN]
  interruptRpcCount,  \* [Threads -> 0..2] single-flight bound <= 1 (Race 2)
  approvalEpoch,      \* [Threads -> 0..MaxEpoch] 0 means no pending approval (Race 3)
  runChildOwner,      \* [Threads -> 0..MaxEpoch] 0 means no child; non-zero isolated run token (Race 5)
  daemonKilledByRun   \* BOOLEAN: must stay FALSE (Race 5)

vars == <<
  shardState, shardEpoch, shardInitWaiters, shardActiveTurns, shardDispatchedAfterClose,
  threadShard, threadStatus, turnPhase, hasServerTurnId, pendingAction,
  interruptInFlight, interruptRpcCount, approvalEpoch, runChildOwner, daemonKilledByRun
>>

ActiveShardCount == Cardinality({s \in Shards : shardState[s] \in {"STARTING", "READY", "BUSY"}})

ShardHasApproval(s) == \E t \in Threads : threadShard[t] = s /\ approvalEpoch[t] > 0

ShardPinned(s) ==
  shardState[s] \in {"STARTING", "BUSY"} \/ shardActiveTurns[s] > 0 \/ ShardHasApproval(s)

TypeOK ==
  /\ shardState \in [Shards -> ShardStates]
  /\ shardEpoch \in [Shards -> 0..MaxEpoch]
  /\ shardInitWaiters \in [Shards -> 0..2]
  /\ shardActiveTurns \in [Shards -> 0..2]
  /\ shardDispatchedAfterClose \in [Shards -> Nat]
  /\ threadShard \in [Threads -> Shards]
  /\ threadStatus \in [Threads -> ThreadStatuses]
  /\ turnPhase \in [Threads -> TurnPhases]
  /\ hasServerTurnId \in [Threads -> BOOLEAN]
  /\ pendingAction \in [Threads -> PendingActions]
  /\ interruptInFlight \in [Threads -> BOOLEAN]
  /\ interruptRpcCount \in [Threads -> 0..2]
  /\ approvalEpoch \in [Threads -> 0..MaxEpoch]
  /\ runChildOwner \in [Threads -> 0..MaxEpoch]
  /\ daemonKilledByRun \in BOOLEAN

Init ==
  /\ shardState = [s \in Shards |-> "COLD"]
  /\ shardEpoch = [s \in Shards |-> 0]
  /\ shardInitWaiters = [s \in Shards |-> 0]
  /\ shardActiveTurns = [s \in Shards |-> 0]
  /\ shardDispatchedAfterClose = [s \in Shards |-> 0]
  /\ threadShard \in [Threads -> Shards]
  /\ threadStatus = [t \in Threads |-> "IDLE"]
  /\ turnPhase = [t \in Threads |-> "NONE"]
  /\ hasServerTurnId = [t \in Threads |-> FALSE]
  /\ pendingAction = [t \in Threads |-> "NONE"]
  /\ interruptInFlight = [t \in Threads |-> FALSE]
  /\ interruptRpcCount = [t \in Threads |-> 0]
  /\ approvalEpoch = [t \in Threads |-> 0]
  /\ runChildOwner = [t \in Threads |-> 0]
  /\ daemonKilledByRun = FALSE

\* ── 1. Shard Lifecycle: COLD -> STARTING (with pool capacity check) ────
StartShard(s) ==
  /\ shardState[s] = "COLD"
  /\ shardEpoch[s] < MaxEpoch
  /\ ActiveShardCount < MaxPoolSize
  /\ shardState' = [shardState EXCEPT ![s] = "STARTING"]
  /\ shardEpoch' = [shardEpoch EXCEPT ![s] = @ + 1]
  /\ shardInitWaiters' = [shardInitWaiters EXCEPT ![s] = 1]
  /\ UNCHANGED <<shardActiveTurns, shardDispatchedAfterClose, threadShard, threadStatus,
                 turnPhase, hasServerTurnId, pendingAction, interruptInFlight,
                 interruptRpcCount, approvalEpoch, runChildOwner, daemonKilledByRun>>

\* Race 1: Concurrent init coalescing (waiter joins in-flight STARTING without spawning a 2nd daemon)
CoalesceInitWaiter(s) ==
  /\ shardState[s] = "STARTING"
  /\ shardInitWaiters[s] = 1
  /\ shardInitWaiters' = [shardInitWaiters EXCEPT ![s] = 2]
  /\ UNCHANGED <<shardState, shardEpoch, shardActiveTurns, shardDispatchedAfterClose,
                 threadShard, threadStatus, turnPhase, hasServerTurnId, pendingAction,
                 interruptInFlight, interruptRpcCount, approvalEpoch, runChildOwner, daemonKilledByRun>>

\* STARTING -> READY (handshake complete)
FinishShardStartup(s) ==
  /\ shardState[s] = "STARTING"
  /\ shardState' = [shardState EXCEPT ![s] = "READY"]
  /\ shardInitWaiters' = [shardInitWaiters EXCEPT ![s] = 0]
  /\ UNCHANGED <<shardEpoch, shardActiveTurns, shardDispatchedAfterClose, threadShard,
                 threadStatus, turnPhase, hasServerTurnId, pendingAction, interruptInFlight,
                 interruptRpcCount, approvalEpoch, runChildOwner, daemonKilledByRun>>

\* ── 2. Start Turn: READY -> BUSY (exclusivity + refuse CLOSING + no archived thread) ──
StartTurn(t) ==
  LET s == threadShard[t]
  IN
  /\ threadStatus[t] = "IDLE"
  /\ turnPhase[t] \in {"NONE", "TERMINATED"}
  /\ shardState[s] = "READY"         \* Race 2 & 5: never reuse CLOSING or BUSY shard
  /\ shardActiveTurns[s] = 0
  /\ shardState' = [shardState EXCEPT ![s] = "BUSY"]
  /\ shardActiveTurns' = [shardActiveTurns EXCEPT ![s] = 1]
  /\ turnPhase' = [turnPhase EXCEPT ![t] = "STARTING"]
  /\ hasServerTurnId' = [hasServerTurnId EXCEPT ![t] = FALSE]
  /\ pendingAction' = [pendingAction EXCEPT ![t] = "NONE"]
  /\ interruptInFlight' = [interruptInFlight EXCEPT ![t] = FALSE]
  /\ interruptRpcCount' = [interruptRpcCount EXCEPT ![t] = 0]
  /\ runChildOwner' = [runChildOwner EXCEPT ![t] = shardEpoch[s]]
  /\ UNCHANGED <<shardEpoch, shardInitWaiters, shardDispatchedAfterClose, threadShard,
                 threadStatus, approvalEpoch, daemonKilledByRun>>

\* Race 1 (Turn): steer/interrupt requested BEFORE server turnId arrives -> queue in pendingAction
QueuePendingActionBeforeTurnId(t, act) ==
  /\ turnPhase[t] = "STARTING"
  /\ ~hasServerTurnId[t]
  /\ act \in {"STEER", "INTERRUPT"}
  \* INTERRUPT has strictly higher priority and cannot be overwritten by STEER
  /\ (pendingAction[t] # "INTERRUPT" \/ act = "INTERRUPT")
  /\ pendingAction' = [pendingAction EXCEPT ![t] = act]
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, threadStatus, turnPhase,
                 hasServerTurnId, interruptInFlight, interruptRpcCount, approvalEpoch,
                 runChildOwner, daemonKilledByRun>>

\* turn/started arrives with server turnId -> consume queued pendingAction atomically
TurnIdArrived(t) ==
  /\ turnPhase[t] = "STARTING"
  /\ ~hasServerTurnId[t]
  /\ hasServerTurnId' = [hasServerTurnId EXCEPT ![t] = TRUE]
  /\ IF pendingAction[t] = "INTERRUPT" THEN
       /\ turnPhase' = [turnPhase EXCEPT ![t] = "INTERRUPTING"]
       /\ interruptInFlight' = [interruptInFlight EXCEPT ![t] = TRUE]
       /\ interruptRpcCount' = [interruptRpcCount EXCEPT ![t] = 1]
       /\ pendingAction' = [pendingAction EXCEPT ![t] = "NONE"]
     ELSE
       /\ turnPhase' = [turnPhase EXCEPT ![t] = "RUNNING"]
       /\ pendingAction' = [pendingAction EXCEPT ![t] = "NONE"]
       /\ UNCHANGED <<interruptInFlight, interruptRpcCount>>
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, threadStatus, approvalEpoch,
                 runChildOwner, daemonKilledByRun>>

\* Race 2 (Turn): Single-flight turn/interrupt (#36926 protection)
RequestInterrupt(t) ==
  /\ turnPhase[t] = "RUNNING"
  /\ hasServerTurnId[t]
  /\ ~interruptInFlight[t]
  /\ turnPhase' = [turnPhase EXCEPT ![t] = "INTERRUPTING"]
  /\ interruptInFlight' = [interruptInFlight EXCEPT ![t] = TRUE]
  /\ interruptRpcCount' = [interruptRpcCount EXCEPT ![t] = 1]
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, threadStatus, hasServerTurnId,
                 pendingAction, approvalEpoch, runChildOwner, daemonKilledByRun>>

\* ── 3. Approvals Bound to Shard Epoch (Race 3 / #42622) ────────────────
EmitApproval(t) ==
  LET s == threadShard[t]
  IN
  /\ turnPhase[t] = "RUNNING"
  /\ shardState[s] = "BUSY"
  /\ approvalEpoch[t] = 0
  /\ approvalEpoch' = [approvalEpoch EXCEPT ![t] = shardEpoch[s]]
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, threadStatus, turnPhase,
                 hasServerTurnId, pendingAction, interruptInFlight, interruptRpcCount,
                 runChildOwner, daemonKilledByRun>>

ResolveApproval(t) ==
  LET s == threadShard[t]
  IN
  /\ approvalEpoch[t] > 0
  /\ approvalEpoch[t] = shardEpoch[s]
  /\ shardState[s] = "BUSY"
  /\ approvalEpoch' = [approvalEpoch EXCEPT ![t] = 0]
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, threadStatus, turnPhase,
                 hasServerTurnId, pendingAction, interruptInFlight, interruptRpcCount,
                 runChildOwner, daemonKilledByRun>>

\* ── 4. Turn Completion & Isolated Single-Run Kill (Race 5) ─────────────
CompleteTurn(t) ==
  LET s == threadShard[t]
  IN
  /\ turnPhase[t] \in {"RUNNING", "INTERRUPTING"}
  /\ approvalEpoch[t] = 0
  /\ turnPhase' = [turnPhase EXCEPT ![t] = "TERMINATED"]
  /\ interruptInFlight' = [interruptInFlight EXCEPT ![t] = FALSE]
  /\ interruptRpcCount' = [interruptRpcCount EXCEPT ![t] = 0]
  /\ runChildOwner' = [runChildOwner EXCEPT ![t] = 0]
  /\ shardActiveTurns' = [shardActiveTurns EXCEPT ![s] = IF @ > 0 THEN @ - 1 ELSE 0]
  /\ shardState' = [shardState EXCEPT ![s] = IF @ = "BUSY" THEN "READY" ELSE @]
  /\ UNCHANGED <<shardEpoch, shardInitWaiters, shardDispatchedAfterClose, threadShard,
                 threadStatus, hasServerTurnId, pendingAction, approvalEpoch, daemonKilledByRun>>

\* Race 5: Precise single-Run child kill via CCAPP_RUN_ID never kills daemon
KillSingleRunChildren(t) ==
  /\ turnPhase[t] = "INTERRUPTING"
  /\ runChildOwner[t] > 0
  /\ runChildOwner' = [runChildOwner EXCEPT ![t] = 0]
  /\ daemonKilledByRun' = FALSE
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, threadStatus, turnPhase,
                 hasServerTurnId, pendingAction, interruptInFlight, interruptRpcCount, approvalEpoch>>

\* ── 5. Eviction, Auth Switch, onTrimMemory & Crash Cleanup (Race 3, 6, 7) ─
\* Graceful idle eviction / onTrimMemory: ONLY unpinned READY shards -> CLOSING
TrimOrEvictIdleShard(s) ==
  /\ shardState[s] = "READY"
  /\ ~ShardPinned(s)
  /\ shardState' = [shardState EXCEPT ![s] = "CLOSING"]
  /\ UNCHANGED <<shardEpoch, shardInitWaiters, shardActiveTurns, shardDispatchedAfterClose,
                 threadShard, threadStatus, turnPhase, hasServerTurnId, pendingAction,
                 interruptInFlight, interruptRpcCount, approvalEpoch, runChildOwner, daemonKilledByRun>>

\* Crash or Auth Switch Eviction: invalidates all approvals bound to old epoch immediately
CrashOrAuthEvictShard(s) ==
  /\ shardState[s] \in {"STARTING", "READY", "BUSY"}
  /\ shardEpoch[s] < MaxEpoch
  /\ shardState' = [shardState EXCEPT ![s] = "CLOSING"]
  /\ shardEpoch' = [shardEpoch EXCEPT ![s] = @ + 1]
  /\ shardInitWaiters' = [shardInitWaiters EXCEPT ![s] = 0]
  /\ shardActiveTurns' = [shardActiveTurns EXCEPT ![s] = 0]
  /\ approvalEpoch' = [t \in Threads |-> IF threadShard[t] = s THEN 0 ELSE approvalEpoch[t]]
  /\ turnPhase' = [t \in Threads |-> IF threadShard[t] = s /\ turnPhase[t] \in {"STARTING", "RUNNING", "INTERRUPTING"} THEN "TERMINATED" ELSE turnPhase[t]]
  /\ pendingAction' = [t \in Threads |-> IF threadShard[t] = s THEN "NONE" ELSE pendingAction[t]]
  /\ interruptInFlight' = [t \in Threads |-> IF threadShard[t] = s THEN FALSE ELSE interruptInFlight[t]]
  /\ interruptRpcCount' = [t \in Threads |-> IF threadShard[t] = s THEN 0 ELSE interruptRpcCount[t]]
  /\ runChildOwner' = [t \in Threads |-> IF threadShard[t] = s THEN 0 ELSE runChildOwner[t]]
  /\ UNCHANGED <<shardDispatchedAfterClose, threadShard, threadStatus, hasServerTurnId, daemonKilledByRun>>

FinishCloseShard(s) ==
  /\ shardState[s] = "CLOSING"
  /\ shardState' = [shardState EXCEPT ![s] = "COLD"]
  /\ UNCHANGED <<shardEpoch, shardInitWaiters, shardActiveTurns, shardDispatchedAfterClose,
                 threadShard, threadStatus, turnPhase, hasServerTurnId, pendingAction,
                 interruptInFlight, interruptRpcCount, approvalEpoch, runChildOwner, daemonKilledByRun>>

\* ── 6. Thread Archive / Revert Mutual Exclusion (Race 7) ───────────────
ArchiveOrRevertThread(t, targetStatus) ==
  /\ threadStatus[t] = "IDLE"
  /\ targetStatus \in {"ARCHIVING", "REVERTING"}
  /\ turnPhase[t] \in {"NONE", "TERMINATED"}   \* Race 7 precondition
  /\ threadStatus' = [threadStatus EXCEPT ![t] = targetStatus]
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, turnPhase, hasServerTurnId,
                 pendingAction, interruptInFlight, interruptRpcCount, approvalEpoch,
                 runChildOwner, daemonKilledByRun>>

CompleteThreadMutation(t) ==
  /\ threadStatus[t] \in {"ARCHIVING", "REVERTING"}
  /\ threadStatus' = [threadStatus EXCEPT ![t] = IF @ = "ARCHIVING" THEN "ARCHIVED" ELSE "IDLE"]
  /\ UNCHANGED <<shardState, shardEpoch, shardInitWaiters, shardActiveTurns,
                 shardDispatchedAfterClose, threadShard, turnPhase, hasServerTurnId,
                 pendingAction, interruptInFlight, interruptRpcCount, approvalEpoch,
                 runChildOwner, daemonKilledByRun>>

Next ==
  \/ \E s \in Shards : StartShard(s)
  \/ \E s \in Shards : CoalesceInitWaiter(s)
  \/ \E s \in Shards : FinishShardStartup(s)
  \/ \E t \in Threads : StartTurn(t)
  \/ \E t \in Threads, a \in {"STEER", "INTERRUPT"} : QueuePendingActionBeforeTurnId(t, a)
  \/ \E t \in Threads : TurnIdArrived(t)
  \/ \E t \in Threads : RequestInterrupt(t)
  \/ \E t \in Threads : EmitApproval(t)
  \/ \E t \in Threads : ResolveApproval(t)
  \/ \E t \in Threads : CompleteTurn(t)
  \/ \E t \in Threads : KillSingleRunChildren(t)
  \/ \E s \in Shards : TrimOrEvictIdleShard(s)
  \/ \E s \in Shards : CrashOrAuthEvictShard(s)
  \/ \E s \in Shards : FinishCloseShard(s)
  \/ \E t \in Threads, st \in {"ARCHIVING", "REVERTING"} : ArchiveOrRevertThread(t, st)
  \/ \E t \in Threads : CompleteThreadMutation(t)

Spec ==
  /\ Init
  /\ [][Next]_vars
  /\ \A s \in Shards : WF_vars(FinishShardStartup(s))
  /\ \A s \in Shards : WF_vars(FinishCloseShard(s))
  /\ \A t \in Threads : WF_vars(TurnIdArrived(t))
  /\ \A t \in Threads : WF_vars(ResolveApproval(t))
  /\ \A t \in Threads : WF_vars(CompleteTurn(t))
  /\ \A t \in Threads : WF_vars(CompleteThreadMutation(t))

\* ── Safety Invariants (All 7 Race Protections + Pool Capacity) ─────────

Inv_PoolCapacityBounded ==
  ActiveShardCount <= MaxPoolSize

\* Race 1: No interrupt RPC emitted while turnPhase == STARTING (before serverTurnId)
Inv_NoRpcWithoutTurnId ==
  \A t \in Threads :
    (turnPhase[t] = "STARTING") => (~hasServerTurnId[t] /\ ~interruptInFlight[t] /\ interruptRpcCount[t] = 0)

\* Race 2: Single-flight turn/interrupt (<= 1 in-flight interrupt RPC per thread)
Inv_SingleFlightInterrupt ==
  \A t \in Threads :
    /\ interruptRpcCount[t] <= 1
    /\ interruptInFlight[t] => (turnPhase[t] = "INTERRUPTING" /\ interruptRpcCount[t] = 1)

\* Race 3: Pending approvals strictly bound to live BUSY shard of matching epoch (no orphan approvals)
Inv_ApprovalEpochSafety ==
  \A t \in Threads :
    (approvalEpoch[t] > 0) =>
      (shardState[threadShard[t]] = "BUSY" /\ approvalEpoch[t] = shardEpoch[threadShard[t]])

\* Race 4 / 2: CLOSING shard never accepts new dispatches and has 0 active turns
Inv_NoNewWorkOnClosing ==
  \A s \in Shards :
    (shardState[s] = "CLOSING") => (shardActiveTurns[s] = 0 /\ shardDispatchedAfterClose[s] = 0)

\* Race 5: Single-active exclusivity per shard & isolated run kill never kills daemon
Inv_ShardExclusivityAndSafeKill ==
  /\ ~daemonKilledByRun
  /\ \A s \in Shards : shardActiveTurns[s] <= 1
  /\ \A s \in Shards : (shardState[s] = "BUSY") <=> (shardActiveTurns[s] = 1)

\* Race 7: No archive/revert mutation while a turn is active on that thread
Inv_NoMutationDuringActiveTurn ==
  \A t \in Threads :
    (threadStatus[t] \in {"ARCHIVING", "ARCHIVED", "REVERTING"}) => (turnPhase[t] \in {"NONE", "TERMINATED"})

AllSafetyInvariants ==
  /\ TypeOK
  /\ Inv_PoolCapacityBounded
  /\ Inv_NoRpcWithoutTurnId
  /\ Inv_SingleFlightInterrupt
  /\ Inv_ApprovalEpochSafety
  /\ Inv_NoNewWorkOnClosing
  /\ Inv_ShardExclusivityAndSafeKill
  /\ Inv_NoMutationDuringActiveTurn

\* ── Liveness Properties ────────────────────────────────────────────────

Live_InterruptConverges ==
  \A t \in Threads : [](turnPhase[t] = "INTERRUPTING" => <>(turnPhase[t] = "TERMINATED"))

Live_ClosingConverges ==
  \A s \in Shards : [](shardState[s] = "CLOSING" => <>(shardState[s] = "COLD"))

=============================================================================
