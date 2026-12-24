---------------------------- MODULE AcpPoolRace ----------------------------
(*
 * 1-to-1 TLA+ formal model of HachiNeo's ACP persistent pool, idleBurst,
 * cancellation, forceFinish, permission/safe-mode clamping, logout/trash eviction.
 *
 * Mapped directly to production code:
 *   - gateway/gw/acp-pool.mjs   (ACP_POOL, closeAcpSession, evictAcpSessionForLogout,
 *                                setAcpPoolPermMode, hasAcpIdleBurst, abortAcpIdleBurst)
 *   - gateway/gw/acp-idle.mjs   (parkAcpEntryInPool, flushIdle, onNotification/idleBurst,
 *                                armIdleGc, pool size > 6 eviction)
 *   - gateway/gw/acp.mjs        (runAcpTurn: pool reuse, coldInit + withAgySettingsLock,
 *                                applyMode, session/prompt, cancelAcp, forceFinish, finally)
 *   - gateway/gw/acp-client.mjs (poolKey, client.close)
 *   - gateway/gw/queue.mjs      (pump, onSafeModeChange, setPermMode, abortRun, forceEnd,
 *                                endRun, TRASH_HOOKS)
 *   - gateway/gw/run.mjs        (startRun async pre-checks & post-runAcpTurn awaits)
 *   - gateway/gw/login.mjs      (logoutAcpSessions)
 *   - gateway/gw/sessionops.mjs (trashSession, deleteMessage)
 *)
EXTENDS Naturals, FiniteSets

CONSTANTS
  MaxClients,   \* e.g. 2 (bounded process allocations for exhaustive TLC)
  MaxPermChanges \* e.g. 2 (bounded global permission changes for finite exhaustive liveness)

Clients == 1..MaxClients
OptClients == 0..MaxClients
Turns == {1, 2}
Modes == {"default", "acceptEdits", "bypass"}

IsPermissive(m) == m \in {"acceptEdits", "bypass"}

\* Models gateway/gw/claude.mjs:267 safeModePerm(mode)
SafeModePerm(sm, m) == IF sm /\ IsPermissive(m) THEN "default" ELSE m

\* Models gateway/gw/acp.mjs:399 serverModeOf(m)
ServerModeOf(restricted, m) == IF restricted /\ IsPermissive(m) THEN "default" ELSE m

\* Models gateway/gw/acp-events.mjs:129 mapUiModeToAcp (agy 1.5.13 modes: default / accept-edits)
SrvModeForUi(skipPerms, uiMode) ==
  IF skipPerms THEN "bypass"
  ELSE IF uiMode = "default" THEN "default"
  ELSE "acceptEdits"

VARIABLES
  \* Global settings / external events
  safeMode,           \* claude.mjs safeMode()
  globalPerm,         \* SETTINGS.permissionMode
  permChangesLeft,    \* bounded global perm edits
  sessionTrashed,     \* session moved to trash / deleted
  loggedOut,          \* /api/login/logout invoked

  \* Spawned agy acp child processes (1..MaxClients)
  nextClient,
  cAlive,             \* [Clients -> BOOLEAN] client alive & !client.closed
  cSkipPerms,         \* [Clients -> BOOLEAN] spawned with --dangerously-skip-permissions
  cSrvMode,           \* [Clients -> Modes]   actual mode active on agy server
  cCanClose,          \* [Clients -> BOOLEAN] server supports async session/close & logout
  cPendingClose,      \* [Clients -> BOOLEAN] async close/logout RPC in flight before finalize()
  cExecPrompt,        \* [Clients -> BOOLEAN] agy process currently executing session/prompt
  cExecIdle,          \* [Clients -> BOOLEAN] agy process currently running autonomous idle wake
  evictedForClose,    \* SUBSET Clients: clients explicitly evicted by closeAcpSession / logout

  \* ACP_POOL.get(S) entry
  poolClient,         \* OptClients (0 = absent)
  poolBusy,           \* entry.busy
  poolIdleBurst,      \* entry.idleBurstActive || entry.idleRun != null
  poolPermMode,       \* entry.permMode
  poolAppliedMode,    \* entry.appliedPermMode
  poolRestricted,     \* entry.restrictedRun
  poolForceClose,     \* entry.forceCloseOnRelease
  poolIdleHandlers,   \* TRUE while acp-idle.mjs handlers attached

  \* Turn executions on session S (up to 2 to expose overlap across forceEnd / abort / idleBurst)
  tPc,                \* [Turns -> {"idle","in_runs_prep","cold_wait_lock","pre_prompt","prompting","cancelling","post_acp_parked"}]
  tClient,            \* [Turns -> OptClients]
  tReused,            \* [Turns -> BOOLEAN]
  tInRuns,            \* [Turns -> BOOLEAN]  present in RUNS map
  tAborted,           \* [Turns -> BOOLEAN]  run.aborted
  tSkipDowngraded,    \* [Turns -> BOOLEAN]  skipPermsDowngraded
  tPerm,              \* [Turns -> Modes]    turn's permMode
  tEffPerm,           \* [Turns -> Modes]    turn's effectivePermMode
  tRestricted,        \* [Turns -> BOOLEAN]  restrictedRun
  tWantSkip           \* [Turns -> BOOLEAN]  useSkipPermsFlag computed at acp.mjs:404

vars == <<
  safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
  nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
  cExecPrompt, cExecIdle, evictedForClose,
  poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
  poolRestricted, poolForceClose, poolIdleHandlers,
  tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
  tPerm, tEffPerm, tRestricted, tWantSkip
>>

HasActiveRun == \E t \in Turns : tInRuns[t]
HasIdleBurst == poolClient # 0 /\ poolIdleBurst
TurnSetModeReady(t) == tPc[t] \in {"cold_wait_lock", "pre_prompt", "prompting", "cancelling"}

\* Canonical reset of turn slot t to idle (zero abstraction loss)
ResetTurn(t) ==
  /\ tPc' = [tPc EXCEPT ![t] = "idle"]
  /\ tClient' = [tClient EXCEPT ![t] = 0]
  /\ tReused' = [tReused EXCEPT ![t] = FALSE]
  /\ tInRuns' = [tInRuns EXCEPT ![t] = FALSE]
  /\ tAborted' = [tAborted EXCEPT ![t] = FALSE]
  /\ tSkipDowngraded' = [tSkipDowngraded EXCEPT ![t] = FALSE]
  /\ tPerm' = [tPerm EXCEPT ![t] = "default"]
  /\ tEffPerm' = [tEffPerm EXCEPT ![t] = "default"]
  /\ tRestricted' = [tRestricted EXCEPT ![t] = FALSE]
  /\ tWantSkip' = [tWantSkip EXCEPT ![t] = FALSE]

\* Canonical cleanup of dead client c fields (zero abstraction loss)
KillClient(c) ==
  IF c = 0 THEN UNCHANGED <<cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose, cExecPrompt, cExecIdle>>
  ELSE
    /\ cAlive' = [cAlive EXCEPT ![c] = FALSE]
    /\ cSkipPerms' = [cSkipPerms EXCEPT ![c] = FALSE]
    /\ cSrvMode' = [cSrvMode EXCEPT ![c] = "default"]
    /\ cCanClose' = [cCanClose EXCEPT ![c] = FALSE]
    /\ cPendingClose' = [cPendingClose EXCEPT ![c] = FALSE]
    /\ cExecPrompt' = [cExecPrompt EXCEPT ![c] = FALSE]
    /\ cExecIdle' = [cExecIdle EXCEPT ![c] = FALSE]

ClearPool ==
  /\ poolClient' = 0
  /\ poolBusy' = FALSE
  /\ poolIdleBurst' = FALSE
  /\ poolPermMode' = "default"
  /\ poolAppliedMode' = "default"
  /\ poolRestricted' = FALSE
  /\ poolForceClose' = FALSE
  /\ poolIdleHandlers' = FALSE

Init ==
  /\ safeMode = FALSE
  /\ globalPerm \in {"default", "acceptEdits", "bypass"}
  /\ permChangesLeft = MaxPermChanges
  /\ sessionTrashed = FALSE
  /\ loggedOut = FALSE
  /\ nextClient = 1
  /\ cAlive = [c \in Clients |-> FALSE]
  /\ cSkipPerms = [c \in Clients |-> FALSE]
  /\ cSrvMode = [c \in Clients |-> "default"]
  /\ cCanClose = [c \in Clients |-> FALSE]
  /\ cPendingClose = [c \in Clients |-> FALSE]
  /\ cExecPrompt = [c \in Clients |-> FALSE]
  /\ cExecIdle = [c \in Clients |-> FALSE]
  /\ evictedForClose = {}
  /\ poolClient = 0
  /\ poolBusy = FALSE
  /\ poolIdleBurst = FALSE
  /\ poolPermMode = "default"
  /\ poolAppliedMode = "default"
  /\ poolRestricted = FALSE
  /\ poolForceClose = FALSE
  /\ poolIdleHandlers = FALSE
  /\ tPc = [t \in Turns |-> "idle"]
  /\ tClient = [t \in Turns |-> 0]
  /\ tReused = [t \in Turns |-> FALSE]
  /\ tInRuns = [t \in Turns |-> FALSE]
  /\ tAborted = [t \in Turns |-> FALSE]
  /\ tSkipDowngraded = [t \in Turns |-> FALSE]
  /\ tPerm = [t \in Turns |-> "default"]
  /\ tEffPerm = [t \in Turns |-> "default"]
  /\ tRestricted = [t \in Turns |-> FALSE]
  /\ tWantSkip = [t \in Turns |-> FALSE]

\* ── 1. pump() -> startRun(item) (queue.mjs:762, run.mjs:473-774) ─────────
StartRun(t, restricted) ==
  /\ tPc[t] = "idle"
  /\ \A t0 \in Turns : t0 < t => tPc[t0] # "idle"
  /\ ~HasActiveRun                 \* queue.mjs:762 laneRun(lane, qsid) == null
  /\ ~HasIdleBurst                 \* queue.mjs:762 !hasAcpIdleBurst(qsid)
  /\ ~sessionTrashed               \* queue.mjs:767 sessionPresence !== "missing"
  /\ LET initPerm == SafeModePerm(safeMode, IF restricted THEN "acceptEdits" ELSE globalPerm)
     IN
     /\ tPc' = [tPc EXCEPT ![t] = "in_runs_prep"]
     /\ tClient' = [tClient EXCEPT ![t] = 0]
     /\ tReused' = [tReused EXCEPT ![t] = FALSE]
     /\ tInRuns' = [tInRuns EXCEPT ![t] = TRUE]
     /\ tAborted' = [tAborted EXCEPT ![t] = FALSE]
     /\ tSkipDowngraded' = [tSkipDowngraded EXCEPT ![t] = FALSE]
     /\ tPerm' = [tPerm EXCEPT ![t] = initPerm]
     /\ tEffPerm' = [tEffPerm EXCEPT ![t] = "default"]
     /\ tRestricted' = [tRestricted EXCEPT ![t] = restricted]
     /\ tWantSkip' = [tWantSkip EXCEPT ![t] = FALSE]
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
       nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
       cExecPrompt, cExecIdle, evictedForClose,
       poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
       poolRestricted, poolForceClose, poolIdleHandlers
     >>

\* ── 2. startRun finishes async pre-checks -> enters runAcpTurn (acp.mjs:404-825) ──
EnterRunAcpTurn(t) ==
  /\ tPc[t] = "in_runs_prep"
  /\ IF tAborted[t] THEN
       /\ ResetTurn(t)
       /\ UNCHANGED <<
            safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
            nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
            cExecPrompt, cExecIdle, evictedForClose,
            poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
            poolRestricted, poolForceClose, poolIdleHandlers
          >>
     ELSE
       LET curPerm == SafeModePerm(safeMode, tPerm[t])
           wantSkip == (~safeMode) /\ curPerm = "bypass" /\ (~tRestricted[t])
           hit == poolClient
           hitAlive == hit # 0 /\ ~poolBusy /\ cAlive[hit]
           \* acp-client.mjs:351 poolKey depends on effectiveArgs (cSkipPerms), ignores safeMode & restrictedRun!
           keyMatch == hitAlive /\ cSkipPerms[hit] = wantSkip
       IN
       IF keyMatch THEN
         \* acp.mjs:536-570 REUSE warm pooled client; calls hit.flushIdle(true) WITHOUT session/cancel!
         /\ tPc' = [tPc EXCEPT ![t] = "pre_prompt"]
         /\ tClient' = [tClient EXCEPT ![t] = hit]
         /\ tReused' = [tReused EXCEPT ![t] = TRUE]
         /\ tPerm' = [tPerm EXCEPT ![t] = curPerm]
         /\ tEffPerm' = [tEffPerm EXCEPT ![t] = poolAppliedMode]
         /\ tWantSkip' = [tWantSkip EXCEPT ![t] = wantSkip]
         /\ poolBusy' = TRUE
         /\ poolIdleBurst' = FALSE
         /\ poolIdleHandlers' = FALSE
         /\ UNCHANGED <<
              safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
              nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
              cExecPrompt, cExecIdle, evictedForClose,
              poolClient, poolPermMode, poolAppliedMode, poolRestricted, poolForceClose,
              tInRuns, tAborted, tSkipDowngraded, tRestricted
            >>
       ELSE
         \* acp.mjs:571 else if (hit && !hit.busy) closeAcpSession(activeSessionId) -> coldInit
         LET evictOld == hit # 0 /\ ~poolBusy
             asyncClose == evictOld /\ cCanClose[hit] /\ cAlive[hit]
         IN
         /\ tPc' = [tPc EXCEPT ![t] = "cold_wait_lock"]
         /\ tClient' = [tClient EXCEPT ![t] = 0]
         /\ tReused' = [tReused EXCEPT ![t] = FALSE]
         /\ tPerm' = [tPerm EXCEPT ![t] = curPerm]
         /\ tEffPerm' = [tEffPerm EXCEPT ![t] = "default"]
         /\ tWantSkip' = [tWantSkip EXCEPT ![t] = wantSkip]
         /\ IF evictOld THEN ClearPool
            ELSE UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode, poolRestricted, poolForceClose, poolIdleHandlers>>
         /\ IF asyncClose THEN
              /\ cPendingClose' = [cPendingClose EXCEPT ![hit] = TRUE]
              /\ UNCHANGED <<cAlive, cSkipPerms, cSrvMode, cCanClose, cExecPrompt, cExecIdle>>
            ELSE IF evictOld THEN
              KillClient(hit)
            ELSE
              UNCHANGED <<cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose, cExecPrompt, cExecIdle>>
         /\ evictedForClose' = IF evictOld THEN evictedForClose \cup {hit} ELSE evictedForClose
         /\ UNCHANGED <<
              safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient,
              tInRuns, tAborted, tSkipDowngraded, tRestricted
            >>

\* ── 3. coldInit acquires AGY_SETTINGS_LOCK and spawns client (acp.mjs:840-976) ──
ColdSpawnClient(t, canClose) ==
  /\ tPc[t] = "cold_wait_lock"
  /\ IF tAborted[t] THEN
       /\ ResetTurn(t)
       /\ UNCHANGED <<
            safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
            nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
            cExecPrompt, cExecIdle, evictedForClose,
            poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
            poolRestricted, poolForceClose, poolIdleHandlers
          >>
     ELSE
       /\ nextClient <= MaxClients
       /\ LET c == nextClient
              skip == tWantSkip[t]
          IN
          /\ nextClient' = nextClient + 1
          /\ cAlive' = [cAlive EXCEPT ![c] = TRUE]
          /\ cSkipPerms' = [cSkipPerms EXCEPT ![c] = skip]
          /\ cSrvMode' = [cSrvMode EXCEPT ![c] = IF skip THEN "bypass" ELSE "default"]
          /\ cCanClose' = [cCanClose EXCEPT ![c] = canClose]
          /\ cPendingClose' = [cPendingClose EXCEPT ![c] = FALSE]
          /\ cExecPrompt' = [cExecPrompt EXCEPT ![c] = FALSE]
          /\ cExecIdle' = [cExecIdle EXCEPT ![c] = FALSE]
          /\ tClient' = [tClient EXCEPT ![t] = c]
          /\ tPc' = [tPc EXCEPT ![t] = "pre_prompt"]
          /\ UNCHANGED <<
               safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, evictedForClose,
               poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
               poolRestricted, poolForceClose, poolIdleHandlers,
               tReused, tInRuns, tAborted, tSkipDowngraded,
               tPerm, tEffPerm, tRestricted, tWantSkip
             >>

\* ── 4. pre_prompt -> applyMode + dispatch session/prompt (acp.mjs:1069-1572) ──
DispatchPrompt(t, applyOk) ==
  /\ tPc[t] = "pre_prompt"
  /\ LET c == tClient[t]
     IN
     IF tAborted[t] \/ c = 0 \/ ~cAlive[c] THEN
       /\ ResetTurn(t)
       /\ IF poolClient = c THEN ClearPool
          ELSE UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode, poolRestricted, poolForceClose, poolIdleHandlers>>
       /\ KillClient(c)
       /\ UNCHANGED <<safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient, evictedForClose>>
     ELSE
       LET wantSrv == ServerModeOf(tRestricted[t], tPerm[t])
           needApply == (~tReused[t]) \/ (tEffPerm[t] # wantSrv)
       IN
       IF needApply /\ ~applyOk /\ tRestricted[t] THEN
         \* acp.mjs:1073 restrictMode && !modeOk -> fail-closed destroyClient
         /\ ResetTurn(t)
         /\ IF poolClient = c THEN ClearPool
            ELSE UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode, poolRestricted, poolForceClose, poolIdleHandlers>>
         /\ KillClient(c)
         /\ UNCHANGED <<safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient, evictedForClose>>
       ELSE
         LET newEff == IF needApply /\ applyOk THEN wantSrv ELSE tEffPerm[t]
             newPerm == IF needApply /\ ~applyOk THEN tEffPerm[t] ELSE tPerm[t]
             newSrvMode == IF needApply /\ applyOk
                           THEN SrvModeForUi(cSkipPerms[c], wantSrv)
                           ELSE cSrvMode[c]
         IN
         /\ tPc' = [tPc EXCEPT ![t] = "prompting"]
         /\ tPerm' = [tPerm EXCEPT ![t] = newPerm]
         /\ tEffPerm' = [tEffPerm EXCEPT ![t] = newEff]
         /\ cSrvMode' = [cSrvMode EXCEPT ![c] = newSrvMode]
         /\ cExecPrompt' = [cExecPrompt EXCEPT ![c] = TRUE]
         /\ UNCHANGED <<
              safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
              nextClient, cAlive, cSkipPerms, cCanClose, cPendingClose,
              cExecIdle, evictedForClose,
              poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
              poolRestricted, poolForceClose, poolIdleHandlers,
              tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
              tRestricted, tWantSkip
            >>

\* ── 5. Turn completes session/prompt -> acp.mjs:1780 + finally (1829-1869) ──
FinishAcpTurn(t) ==
  /\ tPc[t] \in {"prompting", "cancelling"}
  /\ LET c == tClient[t]
         clientDead == (c = 0) \/ ~cAlive[c]
         forceClose == tReused[t] /\ poolClient = c /\ poolForceClose
         canKeepNow == (~clientDead) /\ (~tSkipDowngraded[t]) /\ (~forceClose)
         prevOtherBusy == (poolClient # 0) /\ (~tReused[t] \/ poolClient # c) /\ poolBusy
     IN
     IF canKeepNow /\ ~prevOtherBusy THEN
       LET oldP == IF poolClient # 0 /\ poolClient # c THEN poolClient ELSE 0
       IN
       /\ poolClient' = c
       /\ poolBusy' = FALSE
       /\ poolIdleBurst' = FALSE
       /\ poolPermMode' = tPerm[t]
       /\ poolAppliedMode' = tEffPerm[t]
       /\ poolRestricted' = tRestricted[t]
       /\ poolForceClose' = FALSE
       /\ poolIdleHandlers' = TRUE
       /\ IF oldP # 0 THEN
            /\ cAlive' = [cAlive EXCEPT ![oldP] = FALSE]
            /\ cSkipPerms' = [cSkipPerms EXCEPT ![oldP] = FALSE]
            /\ cSrvMode' = [cSrvMode EXCEPT ![oldP] = "default"]
            /\ cCanClose' = [cCanClose EXCEPT ![oldP] = FALSE]
            /\ cPendingClose' = [cPendingClose EXCEPT ![oldP] = FALSE]
            /\ cExecPrompt' = [cExecPrompt EXCEPT ![c] = FALSE, ![oldP] = FALSE]
            /\ cExecIdle' = [cExecIdle EXCEPT ![oldP] = FALSE]
          ELSE
            /\ cExecPrompt' = [cExecPrompt EXCEPT ![c] = FALSE]
            /\ UNCHANGED <<cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose, cExecIdle>>
       /\ IF tInRuns[t] THEN
            /\ tPc' = [tPc EXCEPT ![t] = "post_acp_parked"]
            /\ tClient' = [tClient EXCEPT ![t] = 0]
            /\ tReused' = [tReused EXCEPT ![t] = FALSE]
            /\ tAborted' = [tAborted EXCEPT ![t] = FALSE]
            /\ tSkipDowngraded' = [tSkipDowngraded EXCEPT ![t] = FALSE]
            /\ tPerm' = [tPerm EXCEPT ![t] = "default"]
            /\ tEffPerm' = [tEffPerm EXCEPT ![t] = "default"]
            /\ tRestricted' = [tRestricted EXCEPT ![t] = FALSE]
            /\ tWantSkip' = [tWantSkip EXCEPT ![t] = FALSE]
            /\ UNCHANGED tInRuns
          ELSE ResetTurn(t)
       /\ UNCHANGED <<safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient, evictedForClose>>
     ELSE
       /\ IF poolClient = c THEN ClearPool
          ELSE UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode, poolRestricted, poolForceClose, poolIdleHandlers>>
       /\ KillClient(c)
       /\ IF tInRuns[t] THEN
            /\ tPc' = [tPc EXCEPT ![t] = "post_acp_parked"]
            /\ tClient' = [tClient EXCEPT ![t] = 0]
            /\ tReused' = [tReused EXCEPT ![t] = FALSE]
            /\ tAborted' = [tAborted EXCEPT ![t] = FALSE]
            /\ tSkipDowngraded' = [tSkipDowngraded EXCEPT ![t] = FALSE]
            /\ tPerm' = [tPerm EXCEPT ![t] = "default"]
            /\ tEffPerm' = [tEffPerm EXCEPT ![t] = "default"]
            /\ tRestricted' = [tRestricted EXCEPT ![t] = FALSE]
            /\ tWantSkip' = [tWantSkip EXCEPT ![t] = FALSE]
            /\ UNCHANGED tInRuns
          ELSE ResetTurn(t)
       /\ UNCHANGED <<safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient, evictedForClose>>

\* ── 6. startRun finishes post-ACP awaits -> endRun(run) (run.mjs:1092-1130) ──
FinishStartRun(t) ==
  /\ tPc[t] = "post_acp_parked"
  /\ ResetTurn(t)
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
       nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
       cExecPrompt, cExecIdle, evictedForClose,
       poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
       poolRestricted, poolForceClose, poolIdleHandlers
     >>

\* ── 7. abortRun(run) (queue.mjs:631-659) ─────────────────────────────────
AbortTurn(t) ==
  /\ tInRuns[t]
  /\ ~tAborted[t]
  /\ tPc[t] \in {"in_runs_prep", "cold_wait_lock", "pre_prompt", "prompting"}
  /\ IF tPc[t] \in {"in_runs_prep", "cold_wait_lock"} THEN
       /\ tAborted' = [tAborted EXCEPT ![t] = TRUE]
       /\ tInRuns' = [tInRuns EXCEPT ![t] = FALSE]
       /\ UNCHANGED <<
            safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
            nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
            cExecPrompt, cExecIdle, evictedForClose,
            poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
            poolRestricted, poolForceClose, poolIdleHandlers,
            tPc, tClient, tReused, tSkipDowngraded,
            tPerm, tEffPerm, tRestricted, tWantSkip
          >>
     ELSE IF tPc[t] = "pre_prompt" THEN
       LET c == tClient[t]
           asyncClose == c # 0 /\ poolClient = c /\ cCanClose[c] /\ cAlive[c]
       IN
       /\ tAborted' = [tAborted EXCEPT ![t] = TRUE]
       /\ IF poolClient = c THEN ClearPool
          ELSE UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode, poolRestricted, poolForceClose, poolIdleHandlers>>
       /\ IF asyncClose THEN
            /\ cPendingClose' = [cPendingClose EXCEPT ![c] = TRUE]
            /\ UNCHANGED <<cAlive, cSkipPerms, cSrvMode, cCanClose, cExecPrompt, cExecIdle>>
          ELSE KillClient(c)
       /\ evictedForClose' = IF poolClient = c THEN evictedForClose \cup {c} ELSE evictedForClose
       /\ UNCHANGED <<
            safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient,
            tPc, tClient, tReused, tInRuns, tSkipDowngraded,
            tPerm, tEffPerm, tRestricted, tWantSkip
          >>
     ELSE
       /\ tAborted' = [tAborted EXCEPT ![t] = TRUE]
       /\ tPc' = [tPc EXCEPT ![t] = "cancelling"]
       /\ UNCHANGED <<
            safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
            nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
            cExecPrompt, cExecIdle, evictedForClose,
            poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
            poolRestricted, poolForceClose, poolIdleHandlers,
            tClient, tReused, tInRuns, tSkipDowngraded,
            tPerm, tEffPerm, tRestricted, tWantSkip
          >>

\* ── 8. 10s forceEnd(run) -> run.forceFinish() + endRun(run) (queue.mjs:610-628, acp.mjs:807) ──
ForceFinishTurn(t) ==
  /\ tPc[t] = "cancelling"
  /\ tInRuns[t]
  /\ LET c == tClient[t]
     IN
     /\ tInRuns' = [tInRuns EXCEPT ![t] = FALSE]
     /\ IF poolClient = c THEN ClearPool
        ELSE UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode, poolRestricted, poolForceClose, poolIdleHandlers>>
     /\ KillClient(c)
     /\ UNCHANGED <<
          safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient, evictedForClose,
          tPc, tClient, tReused, tAborted, tSkipDowngraded,
          tPerm, tEffPerm, tRestricted, tWantSkip
        >>

\* ── 9. idleBurst wakes up on parked warm client (acp-idle.mjs:644-953) ───
IdleBurstStart ==
  /\ poolClient # 0
  /\ poolIdleHandlers
  /\ ~poolBusy
  /\ ~poolIdleBurst
  /\ cAlive[poolClient]
  /\ poolIdleBurst' = TRUE
  /\ cExecIdle' = [cExecIdle EXCEPT ![poolClient] = TRUE]
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
       nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
       cExecPrompt, evictedForClose,
       poolClient, poolBusy, poolPermMode, poolAppliedMode, poolRestricted,
       poolForceClose, poolIdleHandlers,
       tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
       tPerm, tEffPerm, tRestricted, tWantSkip
     >>

IdleBurstFinish ==
  /\ poolClient # 0
  /\ poolIdleBurst
  /\ poolIdleBurst' = FALSE
  /\ cExecIdle' = [cExecIdle EXCEPT ![poolClient] = FALSE]
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
       nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
       cExecPrompt, evictedForClose,
       poolClient, poolBusy, poolPermMode, poolAppliedMode, poolRestricted,
       poolForceClose, poolIdleHandlers,
       tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
       tPerm, tEffPerm, tRestricted, tWantSkip
     >>

ClientIdleWorkEnds(c) ==
  /\ cExecIdle[c]
  /\ ~(poolClient = c /\ poolIdleBurst)
  /\ cExecIdle' = [cExecIdle EXCEPT ![c] = FALSE]
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut,
       nextClient, cAlive, cSkipPerms, cSrvMode, cCanClose, cPendingClose,
       cExecPrompt, evictedForClose,
       poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
       poolRestricted, poolForceClose, poolIdleHandlers,
       tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
       tPerm, tEffPerm, tRestricted, tWantSkip
     >>

\* ── 10. Enable Safe Mode (claude.mjs:268 -> queue.mjs:30-45 -> acp-pool.mjs:429) ──
EnableSafeMode ==
  /\ ~safeMode
  /\ safeMode' = TRUE
  /\ LET newTPerm == [t \in Turns |->
           IF tInRuns[t] /\ IsPermissive(tPerm[t]) THEN "default" ELSE tPerm[t]]
         newTSkipDown == [t \in Turns |->
           IF tInRuns[t] /\ TurnSetModeReady(t) /\ IsPermissive(tPerm[t])
              /\ (IF tReused[t] THEN (tClient[t] # 0 /\ cSkipPerms[tClient[t]]) ELSE tWantSkip[t])
           THEN TRUE ELSE tSkipDowngraded[t]]
         newTEff == [t \in Turns |->
           IF tInRuns[t] /\ TurnSetModeReady(t) /\ IsPermissive(tPerm[t]) /\ tClient[t] # 0 /\ cAlive[tClient[t]]
           THEN "default" ELSE tEffPerm[t]]
         p == poolClient
         pSkipRecycleNow == p # 0 /\ cSkipPerms[p] /\ ~poolBusy
         pSkipMarkBusy   == p # 0 /\ cSkipPerms[p] /\ poolBusy
         pClampIdleNow   == p # 0 /\ ~cSkipPerms[p] /\ ~poolBusy /\ IsPermissive(poolPermMode)
         pSendSetMode    == pClampIdleNow /\ poolIdleBurst /\ cAlive[p]
     IN
     /\ tPerm' = newTPerm
     /\ tSkipDowngraded' = newTSkipDown
     /\ tEffPerm' = newTEff
     /\ IF pSkipRecycleNow THEN
          /\ ClearPool
          /\ KillClient(p)
        ELSE
          /\ poolForceClose' = IF pSkipMarkBusy THEN TRUE ELSE poolForceClose
          /\ poolPermMode' = IF pClampIdleNow THEN "default" ELSE poolPermMode
          /\ poolAppliedMode' = IF pSendSetMode THEN "default" ELSE poolAppliedMode
          /\ cSrvMode' = [c \in Clients |->
               IF (\E t \in Turns : tInRuns[t] /\ TurnSetModeReady(t) /\ IsPermissive(tPerm[t]) /\ tClient[t] = c /\ cAlive[c])
                  \/ (pSendSetMode /\ c = p)
               THEN SrvModeForUi(cSkipPerms[c], "default")
               ELSE cSrvMode[c]]
          /\ UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolRestricted, poolIdleHandlers,
                         cAlive, cSkipPerms, cCanClose, cPendingClose, cExecPrompt, cExecIdle>>
     /\ evictedForClose' = IF pSkipRecycleNow THEN evictedForClose \cup {p} ELSE evictedForClose
  /\ UNCHANGED <<
       globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient,
       tPc, tClient, tReused, tInRuns, tAborted, tRestricted, tWantSkip
     >>

\* ── 11. setPermMode(mode) (queue.mjs:119-145 -> acp-pool.mjs:429) ────────
SetGlobalPerm(mode) ==
  /\ permChangesLeft > 0
  /\ mode \in Modes
  /\ mode # globalPerm
  /\ globalPerm' = mode
  /\ permChangesLeft' = permChangesLeft - 1
  /\ LET eff == SafeModePerm(safeMode, mode)
         applyTurn(t) == tInRuns[t] /\ (~tRestricted[t] \/ (~IsPermissive(eff) /\ IsPermissive(tPerm[t])))
         newTPerm == [t \in Turns |-> IF applyTurn(t) THEN eff ELSE tPerm[t]]
         newTSkipDown == [t \in Turns |->
           IF applyTurn(t) /\ TurnSetModeReady(t) /\ eff # "bypass"
              /\ (IF tReused[t] THEN (tClient[t] # 0 /\ cSkipPerms[tClient[t]]) ELSE tWantSkip[t])
           THEN TRUE ELSE tSkipDowngraded[t]]
         newTEff == [t \in Turns |->
           IF applyTurn(t) /\ TurnSetModeReady(t) /\ tClient[t] # 0 /\ cAlive[tClient[t]]
           THEN ServerModeOf(tRestricted[t], eff) ELSE tEffPerm[t]]
         p == poolClient
         pSkipRecycleNow == p # 0 /\ cSkipPerms[p] /\ eff # "bypass" /\ ~poolBusy
         pSkipMarkBusy   == p # 0 /\ cSkipPerms[p] /\ eff # "bypass" /\ poolBusy
         pUpdateIdle     == p # 0 /\ ~(cSkipPerms[p] /\ eff # "bypass") /\ ~poolBusy
                            /\ ~(poolRestricted /\ IsPermissive(eff))
         pSendSetMode    == pUpdateIdle /\ poolIdleBurst /\ cAlive[p]
     IN
     /\ tPerm' = newTPerm
     /\ tSkipDowngraded' = newTSkipDown
     /\ tEffPerm' = newTEff
     /\ IF pSkipRecycleNow THEN
          /\ ClearPool
          /\ KillClient(p)
        ELSE
          /\ poolForceClose' = IF pSkipMarkBusy THEN TRUE ELSE poolForceClose
          /\ poolPermMode' = IF pUpdateIdle THEN eff ELSE poolPermMode
          /\ poolAppliedMode' = IF pSendSetMode THEN eff ELSE poolAppliedMode
          /\ cSrvMode' = [c \in Clients |->
               IF \E t \in Turns : applyTurn(t) /\ TurnSetModeReady(t) /\ tClient[t] = c /\ cAlive[c]
               THEN LET t0 == CHOOSE t \in Turns : applyTurn(t) /\ TurnSetModeReady(t) /\ tClient[t] = c /\ cAlive[c]
                    IN SrvModeForUi(cSkipPerms[c], ServerModeOf(tRestricted[t0], eff))
               ELSE IF pSendSetMode /\ c = p
               THEN SrvModeForUi(cSkipPerms[c], eff)
               ELSE cSrvMode[c]]
          /\ UNCHANGED <<poolClient, poolBusy, poolIdleBurst, poolRestricted, poolIdleHandlers,
                         cAlive, cSkipPerms, cCanClose, cPendingClose, cExecPrompt, cExecIdle>>
     /\ evictedForClose' = IF pSkipRecycleNow THEN evictedForClose \cup {p} ELSE evictedForClose
  /\ UNCHANGED <<
       safeMode, sessionTrashed, loggedOut, nextClient,
       tPc, tClient, tReused, tInRuns, tAborted, tRestricted, tWantSkip
     >>

\* ── 12. trashSession / deleteMessage (sessionops.mjs:408-435, sessions.mjs:530) ──
TrashSession ==
  /\ ~sessionTrashed
  /\ ~HasActiveRun
  /\ ~HasIdleBurst
  /\ sessionTrashed' = TRUE
  /\ LET p == poolClient
         asyncClose == p # 0 /\ cCanClose[p] /\ cAlive[p]
     IN
     /\ ClearPool
     /\ IF asyncClose THEN
          /\ cPendingClose' = [cPendingClose EXCEPT ![p] = TRUE]
          /\ UNCHANGED <<cAlive, cSkipPerms, cSrvMode, cCanClose, cExecPrompt, cExecIdle>>
        ELSE KillClient(p)
     /\ evictedForClose' = IF p # 0 THEN evictedForClose \cup {p} ELSE evictedForClose
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, loggedOut, nextClient,
       tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
       tPerm, tEffPerm, tRestricted, tWantSkip
     >>

\* ── 13. logoutAcpSessions (login.mjs:553-572 -> acp-pool.mjs:240) ────────
LogoutAcp ==
  /\ ~loggedOut
  /\ poolClient # 0
  /\ loggedOut' = TRUE
  /\ LET p == poolClient
         asyncClose == cCanClose[p] /\ cAlive[p]
     IN
     /\ ClearPool
     /\ IF asyncClose THEN
          /\ cPendingClose' = [cPendingClose EXCEPT ![p] = TRUE]
          /\ UNCHANGED <<cAlive, cSkipPerms, cSrvMode, cCanClose, cExecPrompt, cExecIdle>>
        ELSE KillClient(p)
     /\ evictedForClose' = evictedForClose \cup {p}
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, nextClient,
       tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
       tPerm, tEffPerm, tRestricted, tWantSkip
     >>

\* ── 14. Async finalizeClose completes after session/close or logout RPC ──
FinalizePendingClose(c) ==
  /\ cPendingClose[c]
  /\ KillClient(c)
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient, evictedForClose,
       poolClient, poolBusy, poolIdleBurst, poolPermMode, poolAppliedMode,
       poolRestricted, poolForceClose, poolIdleHandlers,
       tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
       tPerm, tEffPerm, tRestricted, tWantSkip
     >>

\* ── 15. Pool LRU eviction / Idle GC (acp-idle.mjs:999, 1059) ─────────────
EvictIdlePool ==
  /\ poolClient # 0
  /\ ~poolBusy
  /\ ~poolIdleBurst
  /\ LET p == poolClient
     IN
     /\ ClearPool
     /\ KillClient(p)
     /\ evictedForClose' = evictedForClose \cup {p}
  /\ UNCHANGED <<
       safeMode, globalPerm, permChangesLeft, sessionTrashed, loggedOut, nextClient,
       tPc, tClient, tReused, tInRuns, tAborted, tSkipDowngraded,
       tPerm, tEffPerm, tRestricted, tWantSkip
     >>

Next ==
  \/ \E t \in Turns, r \in BOOLEAN : StartRun(t, r)
  \/ \E t \in Turns : EnterRunAcpTurn(t)
  \/ \E t \in Turns, cc \in BOOLEAN : ColdSpawnClient(t, cc)
  \/ \E t \in Turns, ok \in BOOLEAN : DispatchPrompt(t, ok)
  \/ \E t \in Turns : FinishAcpTurn(t)
  \/ \E t \in Turns : FinishStartRun(t)
  \/ \E t \in Turns : AbortTurn(t)
  \/ \E t \in Turns : ForceFinishTurn(t)
  \/ IdleBurstStart
  \/ IdleBurstFinish
  \/ \E c \in Clients : ClientIdleWorkEnds(c)
  \/ EnableSafeMode
  \/ \E m \in Modes : SetGlobalPerm(m)
  \/ TrashSession
  \/ LogoutAcp
  \/ \E c \in Clients : FinalizePendingClose(c)
  \/ EvictIdlePool

Spec ==
  /\ Init
  /\ [][Next]_vars
  /\ \A t \in Turns : WF_vars(EnterRunAcpTurn(t))
  /\ \A t \in Turns : WF_vars(ColdSpawnClient(t, FALSE))
  /\ \A t \in Turns : WF_vars(DispatchPrompt(t, TRUE))
  /\ \A t \in Turns : WF_vars(FinishAcpTurn(t))
  /\ \A t \in Turns : WF_vars(FinishStartRun(t))
  /\ \A t \in Turns : WF_vars(ForceFinishTurn(t))
  /\ \A c \in Clients : WF_vars(FinalizePendingClose(c))
  /\ WF_vars(IdleBurstFinish)

\* ── Pure-Predicate Safety Invariants & Liveness Properties ───────────────

NoDualPromptSameSession ==
  /\ ~(\E t1, t2 \in Turns : t1 # t2 /\ tPc[t1] \in {"prompting", "cancelling"} /\ tPc[t2] \in {"prompting", "cancelling"})
  /\ ~(\E c \in Clients : cExecPrompt[c] /\ cExecIdle[c])
  /\ ~(\E c1, c2 \in Clients : c1 # c2 /\ cAlive[c1] /\ cAlive[c2] /\ (cExecPrompt[c1] \/ cExecIdle[c1]) /\ (cExecPrompt[c2] \/ cExecIdle[c2]))
  /\ ~(poolIdleBurst /\ \E t \in Turns : tPc[t] \in {"prompting", "cancelling", "post_acp_parked"})

NoRestrictedPermEscalation ==
  /\ \A t \in Turns :
       tPc[t] = "prompting" =>
         (tClient[t] # 0 /\ ((safeMode \/ tRestricted[t]) => ~IsPermissive(cSrvMode[tClient[t]])))
  /\ (poolClient # 0 /\ poolIdleBurst) =>
       ((safeMode \/ poolRestricted \/ poolPermMode = "default") => ~IsPermissive(cSrvMode[poolClient]))

NoUseAfterClose ==
  /\ (poolClient # 0) => (~sessionTrashed /\ poolClient \notin evictedForClose)
  /\ \A t \in Turns : (tPc[t] = "prompting" /\ tClient[t] # 0 /\ cAlive[tClient[t]]) =>
       (tClient[t] \notin evictedForClose /\ ~sessionTrashed)

BusyHasOwner ==
  poolBusy => (poolClient # 0 /\ \E t \in Turns : tClient[t] = poolClient /\ tPc[t] \in {"pre_prompt", "prompting", "cancelling"})

NoPermanentBusyDeadlock == [](poolBusy => <> ~poolBusy)

=============================================================================
