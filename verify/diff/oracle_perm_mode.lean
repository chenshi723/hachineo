import PermModeScopeTracker

open HachiNeo.PermMode

def hexVal (c : Char) : Nat :=
  if '0' ≤ c && c ≤ '9' then c.toNat - '0'.toNat
  else if 'a' ≤ c && c ≤ 'f' then c.toNat - 'a'.toNat + 10
  else if 'A' ≤ c && c ≤ 'F' then c.toNat - 'A'.toNat + 10
  else 0

def unescGo (inEsc : Bool) (hexAcc : Nat) (out : List Char) : List Char → List Char
  | [] => out.reverse
  | c :: rest =>
      if inEsc then
        if c == ';' then unescGo false 0 (Char.ofNat hexAcc :: out) rest
        else unescGo true (hexAcc * 16 + hexVal c) out rest
      else if c == '%' then
        unescGo true 0 out rest
      else
        unescGo false 0 (c :: out) rest

def unesc (s : String) : String :=
  String.ofList (unescGo false 0 [] s.toList)

def escChar (c : Char) : String :=
  let n := c.toNat
  if c == '%' || n < 32 || n >= 127 then
    "%" ++ String.ofList (Nat.toDigits 16 n) ++ ";"
  else
    String.singleton c

def esc (s : String) : String :=
  String.join (s.toList.map escChar)

def parseOptStr (s : String) : Option String :=
  if s == "NULL" then none else some (unesc s)

def parseRuns (s : String) : List ActiveRunInfo :=
  if s == "" || s == "EMPTY" then []
  else
    (s.splitOn ";").filterMap fun item =>
      match item.splitOn "," with
      | [id, sid, pm] => some ⟨unesc id, unesc sid, unesc pm⟩
      | _ => none

def stepCmd (s : FixedState) (line : String) : FixedState × Option String :=
  let parts := line.splitOn "\t"
  match parts with
  | ["RESET"] =>
      ({}, none)
  | ["APPLY_GLOBAL", m] =>
      let s' := { s with toTrackerState := applyGlobal s.toTrackerState (unesc m) }
      (s', none)
  | ["LOCAL_GLOBAL", m] =>
      (onLocalGlobalModeChangedFixed s (unesc m), none)
  | ["SNAP_STATE", m] =>
      (onSnapshotStateFixed s (unesc m), none)
  | ["SNAP_HELLO", fr, m] =>
      let fullReset := fr == "1"
      let ts' := onSnapshotHello s.toTrackerState fullReset (unesc m)
      let pfg' := if fullReset then none else s.pendingFromGlobalMode
      ({ s with toTrackerState := ts', pendingFromGlobalMode := pfg' }, none)
  | ["SESSION_GONE", sid] =>
      ({ s with toTrackerState := onSessionGone s.toTrackerState (unesc sid) }, none)
  | ["RUN_ENDED", rid, sid] =>
      ({ s with toTrackerState := onRunEnded s.toTrackerState (unesc rid) (unesc sid) }, none)
  | ["PERM_EVENT", mode, evSid, evRunId, curSid, trk, act] =>
      let pm : PermModeEvent := ⟨unesc mode, unesc evSid, unesc evRunId⟩
      let (ts', ret) := onPermModeEvent s.toTrackerState pm (unesc curSid) (unesc trk) (unesc act)
      -- Note: Section 1 onPermModeEvent handles scoped events identically; global events call old onLocalGlobalModeChanged
      let s' := { s with toTrackerState := ts' }
      (s', some (if ret then "true" else "false"))
  | ["SYNC_RUNS", runsSpec] =>
      ({ s with toTrackerState := syncFromRuns s.toTrackerState (parseRuns runsSpec) }, none)
  | ["Q_GLOBAL"] =>
      (s, some (esc s.globalMode))
  | ["Q_EFF", curSid, actRunId] =>
      let r := effectiveMode s.toTrackerState (unesc curSid) (unesc actRunId)
      (s, some (esc r))
  | ["Q_EFF_RUN", curSid, hasAr, arId, arSid, arPm, trkOpt] =>
      let ar : Option ActiveRunInfo :=
        if hasAr == "1" then some ⟨unesc arId, unesc arSid, unesc arPm⟩ else none
      let r := effectiveModeForRun s.toTrackerState (unesc curSid) ar (parseOptStr trkOpt)
      (s, some (esc r))
  | _ => (s, some ("ERR_CMD:" ++ line))

def runLines (s : FixedState) (lines : List String) (acc : List String) : List String :=
  match lines with
  | [] => acc.reverse
  | l :: rest =>
      if l.isEmpty then runLines s rest acc
      else
        let (s', outOpt) := stepCmd s l
        match outOpt with
        | some o => runLines s' rest (o :: acc)
        | none   => runLines s' rest acc

def main (args : List String) : IO Unit := do
  match args with
  | [inPath, outPath] =>
      let content ← IO.FS.readFile inPath
      let lines := content.splitOn "\n"
      let outs := runLines {} lines []
      IO.FS.writeFile outPath (String.intercalate "\n" outs ++ "\n")
  | _ =>
      IO.eprintln "Usage: oracle_perm_mode.lean <inPath> <outPath>"
      IO.Process.exit 1
