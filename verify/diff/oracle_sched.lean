import Sched

open HachiNeo.Sched

def parseInt (s : String) : Int := (s.toInt?).getD 0
def parseNat (s : String) : Nat := (s.toNat?).getD 0
def parseBool (s : String) : Bool := s == "1"

def parseNatList (s : String) : List Nat :=
  if s == "" || s == "EMPTY" then []
  else (s.splitOn ",").map parseNat

def parseTz (s : String) : TzModel :=
  if s == "NY" then TzModel.americaNewYork else TzModel.utc

def parseFreq (spec : String) : Freq :=
  match spec.splitOn ":" with
  | ["once", y, m, d, hh, mm] => Freq.once (parseInt y) (parseNat m) (parseNat d) (parseNat hh) (parseNat mm)
  | ["daily", hh, mm] => Freq.daily (parseNat hh) (parseNat mm)
  | ["weekly", ds, hh, mm] => Freq.weekly (parseNatList ds) (parseNat hh) (parseNat mm)
  | ["monthly", dayS, hh, mm] =>
      let dayOpt := if dayS == "last" then none else some (parseNat dayS)
      Freq.monthly dayOpt (parseNat hh) (parseNat mm)
  | ["every", h0, m0, h1, m1, hrs] =>
      Freq.every (parseNat h0) (parseNat m0) (parseNat h1) (parseNat m1) (parseNat hrs)
  | _ => Freq.daily 9 0

def parseUntil (spec : String) : UntilSpec :=
  match spec.splitOn ":" with
  | ["ever"] => UntilSpec.ever
  | ["count", lim] => UntilSpec.count (parseNat lim)
  | ["date", y, m, d] => UntilSpec.date (parseInt y) (parseNat m) (parseNat d)
  | _ => UntilSpec.ever

def parseReason (s : String) : FireReason :=
  match s with
  | "due"       => FireReason.due
  | "missed"    => FireReason.missed
  | "retry"     => FireReason.retry
  | "manual"    => FireReason.manual
  | "recovered" => FireReason.recovered
  | _           => FireReason.due

def fmtOptInt : Option Int → String
  | none   => "NULL"
  | some v => toString v

def parseOptInt (s : String) : Option Int :=
  if s == "NULL" then none else some (parseInt s)

def parseTasksForPush (s : String) : List Task :=
  if s == "" || s == "EMPTY" then []
  else
    (s.splitOn ";").filterMap fun item =>
      match item.splitOn "," with
      | [id, onS, nxtS] =>
          some { id := id, on := parseBool onS, freq := Freq.daily 9 0, nextAt := parseOptInt nxtS }
      | _ => none

def parseRetriesForPush (s : String) : List RetryEntry :=
  if s == "" || s == "EMPTY" then []
  else
    (s.splitOn ";").filterMap fun item =>
      match item.splitOn "," with
      | [tid, atS, attS, aoS] =>
          some { taskId := tid, atMs := parseInt atS, attempt := parseNat attS, allowAutoOff := parseBool aoS }
      | _ => none

def isValidGregorian (y : Int) (m d : Nat) : Bool :=
  y ≥ 0 && y ≤ 9999 && m ≥ 1 && m ≤ 12 && d ≥ 1 && d ≤ daysInMonth y m

def nextAtFixedOracle (tz : TzModel) (fq : Freq) (fromMs : Int) : Option Int :=
  match fq with
  | Freq.once y m d hh mm =>
      if !isValidGregorian y m d then none
      else nextAt tz (Freq.once y m d hh mm) fromMs
  | Freq.every h0 m0 h1 m1 hrs =>
      let hrsEff := if hrs == 0 then 2 else min 24 hrs
      nextAt tz (Freq.every h0 m0 h1 m1 hrsEff) fromMs
  | _ =>
      nextAt tz fq fromMs

def fmtRunStatus : RunStatus → String
  | .ok   => "ok"
  | .err  => "err"
  | .skip => "skip"

def evalLine (line : String) : String :=
  let p := line.splitOn "\t"
  match p with
  | ["NEXT_AT", tzS, fromS, freqSpec] =>
      let res := nextAtFixedOracle (parseTz tzS) (parseFreq freqSpec) (parseInt fromS)
      fmtOptInt res
  | ["NEXT_CRON", tzS, fromS, _expr, minS, hrS, domS, monS, dowS, domAnyS, dowAnyS] =>
      let c : CronSpec := {
        min    := parseNatList minS
        hour   := parseNatList hrS
        dom    := parseNatList domS
        mon    := parseNatList monS
        dow    := parseNatList dowS
        domAny := parseBool domAnyS
        dowAny := parseBool dowAnyS
      }
      fmtOptInt (nextAtCronFixed (parseTz tzS) c (parseInt fromS))
  | ["CLEAN_DATE", kind, yS, mS, dS] =>
      let y := parseInt yS
      let m := parseNat mS
      let d := parseNat dS
      let fixedOk := isValidGregorian y m d
      let preOk :=
        if kind == "once" then cleanAcceptsOnceDate TzModel.utc y m d
        else cleanAcceptsUntilDate y m d
      (if fixedOk then "true" else "false") ++ "@@" ++ (if preOk then "true" else "false")
  | ["PUSH_NEXT", tasksS, retriesS] =>
      let st : SchedState := {
        tasks   := parseTasksForPush tasksS
        retries := parseRetriesForPush retriesS
      }
      toString (pushNextAtFixed st)
  | ["ON_RUN_END", tzS, nowS, startedS, reasonS, attS, trialS, failedS, stoppedS, overS,
                   onS, freqS, nxtS, pausedS, untilS, runsDoneS, retryMaxS, epochMatchS] =>
      let tz := parseTz tzS
      let now := parseInt nowS
      let started := parseInt startedS
      let ctxEpoch : Nat := 0
      let taskEpoch : Nat := if parseBool epochMatchS then 0 else 1
      let t : Task := {
        id          := "t1"
        on          := parseBool onS
        freq        := parseFreq freqS
        nextAt      := parseOptInt nxtS
        pausedUntil := parseInt pausedS
        untilSpec   := parseUntil untilS
        runsDone    := parseNat runsDoneS
        retryMax    := parseNat retryMaxS
        cancelEpoch := taskEpoch
      }
      let ctx : RunCtx := {
        key         := 1
        taskId      := "t1"
        startedAt   := started
        attempt     := parseNat attS
        trial       := parseBool trialS
        reason      := parseReason reasonS
        epoch       := ctxEpoch
        scheduledAt := none
      }
      let st0 : SchedState := {
        tasks      := [t]
        runningCtx := [ctx]
        runs       := [{ id := 1, taskId := "t1", key := 1, trial := parseBool trialS, scheduledAt := none }]
      }
      let st1 := onRunEndFixed st0 tz 1 (parseBool failedS) (parseBool stoppedS) (parseBool overS) now
      let t1 := (findTask st1 "t1").getD t
      let retryOpt := st1.retries.find? (fun r => r.taskId == "t1")
      let retryStr := match retryOpt with
        | none   => "0|0|0|0"
        | some r => "1|" ++ toString r.attempt ++ "|" ++ toString r.atMs ++ "|" ++ (if r.allowAutoOff then "1" else "0")
      let logStr := match st1.runlog.getLast? with
        | none   => "NONE"
        | some e => fmtRunStatus e.status
      (if t1.on then "1" else "0") ++ "|" ++ fmtOptInt t1.nextAt ++ "|" ++ toString t1.runsDone ++ "|" ++ retryStr ++ "|" ++ logStr
  | _ => "ERR_CMD:" ++ line

def main (args : List String) : IO Unit := do
  match args with
  | [inPath, outPath] =>
      let content ← IO.FS.readFile inPath
      let lines := (content.splitOn "\n").filter (fun l => !l.isEmpty)
      let outs := lines.map evalLine
      IO.FS.writeFile outPath (String.intercalate "\n" outs ++ "\n")
  | _ =>
      IO.eprintln "Usage: oracle_sched.lean <inPath> <outPath>"
      IO.Process.exit 1
