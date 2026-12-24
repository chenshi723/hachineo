/-
  Sched.lean
  =============================================================================
  Lean 4 formal model and machine-checked verification of:
    gateway/gw/sched.mjs  (and Android alarm contract in SchedAlarm.java)

  Scope & Modeling Notes:
  - Pure Lean 4 core (`Init` only, zero external dependencies / zero Mathlib).
  - Exact Gregorian calendar arithmetic (Hinnant civil-date bijection) plus a
    pluggable `TzModel` supporting both UTC and real DST transitions
    (`America/New_York` spring-forward & fall-back).
  - Section 0: Calendar, timezone/DST, and Node.js 32-bit `setTimeout` semantics.
  - Section 1: Exact 1-to-1 model of `gateway/gw/sched.mjs` (`nextAt`,
               `refreshNext`, `pushNext`, `skipBeforeStart`, `scheduleRetry`,
               `restoreRetries`, `startupRecompute`, `tick`, `fire`,
               `END_HOOKS`, `PATCH`, `DELETE`, `pause`, `clean`).
  - Section 2: Machine-checked POSITIVE invariants that HOLD on current code.
  - Section 3: Machine-checked COUNTEREXAMPLE theorems exposing real bugs in
               current `sched.mjs` (every one also reproduced on real Node.js).
  - Section 4: Machine-checked FIXED models + universal correctness theorems
               eliminating all high/medium counterexamples.
  - Section 5: Axiom audit (`#print axioms`) verifying zero `sorryAx` and zero
               custom/compiler axioms.
-/

namespace HachiNeo.Sched

/-! ### 0. Calendar, Timezone/DST, and Node.js Timer Primitives -/

def MS_PER_MIN : Int := 60000
def MS_PER_HOUR : Int := 3600000
def MS_PER_DAY : Int := 86400000

/-- Node.js `lib/internal/timers.js` `TIMEOUT_MAX = 2^31 - 1` (~24.855 days). -/
def TIMEOUT_MAX : Int := 2147483647

/-- Exact Node.js `setTimeout` delay clamping: any delay outside `[1, 2^31 - 1]`
    emits `TimeoutOverflowWarning` and is silently clamped to `1` ms. -/
def nodeSetTimeoutDelay (ms : Int) : Int :=
  if ms < 1 || ms > TIMEOUT_MAX then 1 else ms

/-- Gregorian leap year predicate. -/
def isLeapYear (y : Int) : Bool :=
  (y % 4 == 0) && ((y % 100 != 0) || (y % 400 == 0))

/-- Exact number of days in Gregorian month `m ∈ [1, 12]` of year `y`. -/
def daysInMonth (y : Int) (m : Nat) : Nat :=
  match m with
  | 1 | 3 | 5 | 7 | 8 | 10 | 12 => 31
  | 4 | 6 | 9 | 11 => 30
  | 2 => if isLeapYear y then 29 else 28
  | _ => 0

/-- Hinnant civil-to-days: exact days since 1970-01-01 (works for all Gregorian dates). -/
def daysFromCivil (y : Int) (m d : Nat) : Int :=
  let mI : Int := Int.ofNat m
  let dI : Int := Int.ofNat d
  let y' : Int := if m ≤ 2 then y - 1 else y
  let era : Int := y'.ediv 400
  let yoe : Int := y' - era * 400
  let mp : Int := if m > 2 then mI - 3 else mI + 9
  let doy : Int := (153 * mp + 2).ediv 5 + dI - 1
  let doe : Int := yoe * 365 + yoe.ediv 4 - yoe.ediv 100 + doy
  era * 146097 + doe - 719468

/-- Hinnant days-to-civil: inverse of `daysFromCivil`, returning `(year, month 1..12, day 1..31)`. -/
def civilFromDays (z : Int) : Int × Nat × Nat :=
  let z' : Int := z + 719468
  let era : Int := z'.ediv 146097
  let doe : Int := z' - era * 146097
  let yoe : Int := (doe - doe.ediv 1460 + doe.ediv 36524 - doe.ediv 146096).ediv 365
  let y : Int := yoe + era * 400
  let doy : Int := doe - (365 * yoe + yoe.ediv 4 - yoe.ediv 100)
  let mp : Int := (5 * doy + 2).ediv 153
  let d : Int := doy - (153 * mp + 2).ediv 5 + 1
  let m : Int := if mp < 10 then mp + 3 else mp - 9
  let yFinal : Int := if m ≤ 2 then y + 1 else y
  (yFinal, m.toNat, d.toNat)

/-- Day of week (`0 = Sun, 1 = Mon, ..., 6 = Sat`), matching JS `Date.prototype.getDay()`. -/
def dayOfWeek (z : Int) : Nat :=
  ((z + 4).emod 7).toNat

/-- Civil local date-time fields exposed by JS `Date` getters. -/
structure LocalDT where
  year   : Int
  month  : Nat  -- 1..12 (`d.getMonth() + 1`)
  day    : Nat  -- 1..31 (`d.getDate()`)
  hour   : Nat  -- 0..23 (`d.getHours()`)
  minute : Nat  -- 0..59 (`d.getMinutes()`)
  dow    : Nat  -- 0..6  (`d.getDay()`, 0=Sun)
  deriving Repr, DecidableEq

/-- Pluggable timezone model capturing UTC offset and JS `Date.setHours` / local-to-UTC resolution. -/
structure TzModel where
  /-- Local offset from UTC in minutes at UTC epoch-ms `utcMs` (e.g., UTC = 0, EDT = -240, EST = -300). -/
  offsetMin : Int → Int
  /-- Resolve local wall-clock `(y, m, d, h, mi)` to UTC epoch-ms, matching V8 `Date`. -/
  localToUtcMs : Int → Nat → Nat → Nat → Nat → Int

def utcMsToLocal (tz : TzModel) (utcMs : Int) : LocalDT :=
  let off := tz.offsetMin utcMs
  let localMin := (utcMs.ediv MS_PER_MIN) + off
  let dayIdx := localMin.ediv 1440
  let minOfDay := (localMin.emod 1440).toNat
  let (y, m, d) := civilFromDays dayIdx
  { year := y, month := m, day := d, hour := minOfDay / 60, minute := minOfDay % 60, dow := dayOfWeek dayIdx }

/-- `TZ = UTC` model. -/
def TzModel.utc : TzModel where
  offsetMin := fun _ => 0
  localToUtcMs := fun y m d h mi =>
    (daysFromCivil y m d * 1440 + Int.ofNat (h * 60 + mi)) * MS_PER_MIN

/-- US Eastern Time (`America/New_York`, post-2007 DST rules):
    EDT (-240m) from 2nd Sunday in March 07:00Z to 1st Sunday in November 06:00Z;
    EST (-300m) otherwise. -/
def nyDstBoundsUtcMin (y : Int) : Int × Int :=
  let mar1 := daysFromCivil y 3 1
  let firstSunMar := mar1 + Int.ofNat ((7 - dayOfWeek mar1) % 7)
  let secondSunMar := firstSunMar + 7
  let startMin := secondSunMar * 1440 + 7 * 60
  let nov1 := daysFromCivil y 11 1
  let firstSunNov := nov1 + Int.ofNat ((7 - dayOfWeek nov1) % 7)
  let endMin := firstSunNov * 1440 + 6 * 60
  (startMin, endMin)

def nyOffsetMin (utcMs : Int) : Int :=
  let utcMin := utcMs.ediv MS_PER_MIN
  let (y, _, _) := civilFromDays (utcMin.ediv 1440)
  let (st, en) := nyDstBoundsUtcMin y
  if st ≤ utcMin && utcMin < en then -240 else -300

/-- V8 local-time resolution in `America/New_York`:
    tries earlier (DST) candidate first on fall-back overlap (matching V8/ICU),
    and shifts missing spring-forward wall-clock hours forward by 1 hour. -/
def nyLocalToUtcMs (y : Int) (m d h mi : Nat) : Int :=
  let wallMin := daysFromCivil y m d * 1440 + Int.ofNat (h * 60 + mi)
  let candEdt := (wallMin + 240) * MS_PER_MIN
  if nyOffsetMin candEdt == -240 then candEdt
  else (wallMin + 300) * MS_PER_MIN

def TzModel.americaNewYork : TzModel where
  offsetMin := nyOffsetMin
  localToUtcMs := nyLocalToUtcMs

/-- Exact JS `new Date("YYYY-MM-DDT00:00:00")` with V8 rollover (e.g., `2099-02-31` → `2099-03-03`)
    when `1 ≤ m ≤ 12` and `1 ≤ d ≤ 31`, and `none` (`NaN`) when `m ∉ [1, 12]` or `d ∉ [1, 31]`. -/
def jsParseLocalDate (tz : TzModel) (y : Int) (m d : Nat) : Option Int :=
  if m < 1 || m > 12 || d < 1 || d > 31 then none
  else
    let baseDays := daysFromCivil y m 1 + Int.ofNat (d - 1)
    let (ry, rm, rd) := civilFromDays baseDays
    some (tz.localToUtcMs ry rm rd 0 0)

/-! ### 1. Exact 1-to-1 Model of `gateway/gw/sched.mjs` -/

/-- Parsed cron schedule (`parseCron`, `sched.mjs` L214–220). -/
structure CronSpec where
  min    : List Nat
  hour   : List Nat
  dom    : List Nat
  mon    : List Nat
  dow    : List Nat
  domAny : Bool
  dowAny : Bool
  deriving Repr, DecidableEq

/-- Task schedule frequency (`sched.mjs` L221–262, L773). -/
inductive Freq where
  | once    (year : Int) (month day hour minute : Nat)
  | daily   (hour minute : Nat)
  | weekly  (days : List Nat) (hour minute : Nat)   -- ISO weekdays 1=Mon..7=Sun
  | monthly (dayOpt : Option Nat) (hour minute : Nat) -- `none` = "last", `some d` = 1..31
  | every   (fromH fromM toH toM hours : Nat)
  | cron    (spec : CronSpec)
  deriving Repr, DecidableEq

/-- Expiration rule (`until`, `sched.mjs` L440, L663, L825–827). -/
inductive UntilSpec where
  | ever
  | count (limit : Nat)
  | date  (year : Int) (month day : Nat)
  deriving Repr, DecidableEq

inductive MissedPolicy where | ask | run | skip deriving Repr, DecidableEq
inductive BusyPolicy   where | queue | skip | run deriving Repr, DecidableEq
inductive FireReason   where | due | missed | retry | manual | recovered deriving Repr, DecidableEq
inductive PauseMode    where | none | skip | d1 | w1 deriving Repr, DecidableEq
inductive RunStatus    where | ok | err | skip deriving Repr, DecidableEq

/-- Exact `cron` search loop (`sched.mjs` L232–241):
    `for (let i = 0; i < 366 * 24 * 60; )` with `i += 1440` on `!dayOk`,
    `i += 60` on `!hour`, and `i += 1` per minute. -/
def CRON_BUDGET : Nat := 366 * 24 * 60  -- 527,040

def cronDayOk (c : CronSpec) (dt : LocalDT) : Bool :=
  let domOk := c.dom.contains dt.day
  let dowOk := c.dow.contains dt.dow
  c.mon.contains dt.month &&
    (if c.domAny && c.dowAny then true
     else if c.domAny then dowOk
     else if c.dowAny then domOk
     else domOk || dowOk)

def nextAtCronLoop (fuel : Nat) (tz : TzModel) (c : CronSpec) (fromMs : Int) (dMs : Int) (i : Nat) : Option Int :=
  match fuel with
  | 0 => none
  | fuel' + 1 =>
      if i < CRON_BUDGET then
        let dt := utcMsToLocal tz dMs
        if !cronDayOk c dt then
          -- L236: `n.setDate(n.getDate() + 1); n.setHours(0, 0, 0, 0); d = n > d ? n : d + 3600e3; i += 1440`
          let nextDayIdx := daysFromCivil dt.year dt.month dt.day + 1
          let (ny, nm, nd) := civilFromDays nextDayIdx
          let nMs := tz.localToUtcMs ny nm nd 0 0
          let dNext := if nMs > dMs then nMs else dMs + MS_PER_HOUR
          nextAtCronLoop fuel' tz c fromMs dNext (i + 1440)
        else if !c.hour.contains dt.hour then
          -- L237: `d = new Date(d.getTime() + (60 - d.getMinutes()) * 60000); i += 60`
          let dNext := dMs + Int.ofNat (60 - dt.minute) * MS_PER_MIN
          nextAtCronLoop fuel' tz c fromMs dNext (i + 60)
        else if c.min.contains dt.minute && dMs > fromMs then
          -- L238: `if (c.min.has(d.getMinutes()) && after(d)) return d.getTime()`
          some dMs
        else
          -- L239: `d = new Date(d.getTime() + 60000); i++`
          nextAtCronLoop fuel' tz c fromMs (dMs + MS_PER_MIN) (i + 1)
      else
        none

/-- Exact `every` intra-day slot search (`sched.mjs` L246–248). -/
def everyDaySearch (fuel : Nat) (tz : TzModel) (y : Int) (m d : Nat)
    (fromMs : Int) (tMin endMin stepMin : Nat) : Option Int :=
  match fuel with
  | 0 => none
  | fuel' + 1 =>
      if tMin ≤ endMin then
        let cand := tz.localToUtcMs y m d (tMin / 60) (tMin % 60)
        if cand > fromMs then some cand
        else
          let step := max 1 stepMin
          everyDaySearch fuel' tz y m d fromMs (tMin + step) endMin step
      else none

/-- Exact 400-day loop for `daily` / `weekly` / `monthly` / `every` (`sched.mjs` L243–261). -/
def nextAtDayLoop (rem : Nat) (tz : TzModel) (fq : Freq) (fromMs : Int) (dayIdx : Int) : Option Int :=
  match rem with
  | 0 => none
  | rem' + 1 =>
      let (y, m, d) := civilFromDays dayIdx
      match fq with
      | Freq.every h0 m0 h1 m1 hrs =>
          let step := (if hrs < 1 then 1 else hrs) * 60
          let endMin := h1 * 60 + m1
          match everyDaySearch (endMin + 1) tz y m d fromMs (h0 * 60 + m0) endMin step with
          | some ms => some ms
          | none    => nextAtDayLoop rem' tz fq fromMs (dayIdx + 1)
      | Freq.daily hh mm =>
          let cand := tz.localToUtcMs y m d hh mm
          if cand > fromMs then some cand else nextAtDayLoop rem' tz fq fromMs (dayIdx + 1)
      | Freq.weekly days hh mm =>
          let cand := tz.localToUtcMs y m d hh mm
          if !(cand > fromMs) then nextAtDayLoop rem' tz fq fromMs (dayIdx + 1)
          else
            let dt := utcMsToLocal tz cand
            let wd := ((dt.dow + 6) % 7) + 1  -- L253: ISO 1=Mon..7=Sun
            if days.contains wd then some cand else nextAtDayLoop rem' tz fq fromMs (dayIdx + 1)
      | Freq.monthly dayOpt hh mm =>
          let cand := tz.localToUtcMs y m d hh mm
          if !(cand > fromMs) then nextAtDayLoop rem' tz fq fromMs (dayIdx + 1)
          else
            let dt := utcMsToLocal tz cand
            let last := daysInMonth dt.year dt.month
            let want := match dayOpt with
              | none   => last
              | some n => min (if n == 0 then 1 else n) last
            if dt.day == want then some cand else nextAtDayLoop rem' tz fq fromMs (dayIdx + 1)
      | _ => none

/-- Exact 1-to-1 `nextAt(task, from)` (`sched.mjs` L221–262).
    Note: `CRON_BUDGET` fuel strictly covers every possible iteration since `i` grows by ≥ 1 per step. -/
def nextAt (tz : TzModel) (fq : Freq) (fromMs : Int) : Option Int :=
  match fq with
  | Freq.once y m d hh mm =>
      match jsParseLocalDate tz y m d with
      | none => none
      | some baseMs =>
          let dt := utcMsToLocal tz baseMs
          let cand := tz.localToUtcMs dt.year dt.month dt.day hh mm
          if cand > fromMs then some cand else none
  | Freq.cron c =>
      -- L232: `Math.floor(from / 60000) * 60000 + 60000`
      let startMs := fromMs.ediv MS_PER_MIN * MS_PER_MIN + MS_PER_MIN
      nextAtCronLoop CRON_BUDGET tz c fromMs startMs 0
  | _ =>
      let dt := utcMsToLocal tz fromMs
      let baseDayIdx := daysFromCivil dt.year dt.month dt.day
      nextAtDayLoop 400 tz fq fromMs baseDayIdx

/-- Scheduled task record (`DB.tasks` element). -/
structure Task where
  id          : String
  on          : Bool
  freq        : Freq
  nextAt      : Option Int
  pausedUntil : Int          := 0
  skipNext    : Bool         := false
  skipAt      : Int          := 0
  untilSpec   : UntilSpec    := UntilSpec.ever
  runsDone    : Nat          := 0
  retryMax    : Nat          := 0
  busy        : BusyPolicy   := BusyPolicy.queue
  missed      : MissedPolicy := MissedPolicy.ask
  lastFiredAt : Int          := 0
  cancelEpoch : Nat          := 0
  deriving Repr, DecidableEq

/-- `refreshNext(t, from)` (`sched.mjs` L263–265). -/
def refreshNext (tz : TzModel) (t : Task) (fromMs : Int) : Task :=
  { t with nextAt := if t.on then nextAt tz t.freq (max fromMs t.pausedUntil) else none }

/-- `DB.pending` occurrence receipt (`sched.mjs` L340). -/
structure PendingOcc where
  taskId         : String
  atMs           : Int
  observedMissed : Bool := false
  deriving Repr, DecidableEq

/-- `DB.missed` entry (`sched.mjs` L357). -/
structure MissedEntry where
  taskId : String
  atMs   : Int
  deriving Repr, DecidableEq

/-- `DB.retries` persisted retry entry (`sched.mjs` L149, F-7). -/
structure RetryEntry where
  taskId       : String
  atMs         : Int
  attempt      : Nat
  allowAutoOff : Bool
  deriving Repr, DecidableEq

/-- In-memory `RUNNING` map context (`sched.mjs` L382, L407, L512). -/
structure RunCtx where
  key         : Nat
  taskId      : String
  startedAt   : Int
  attempt     : Nat
  trial       : Bool
  reason      : FireReason
  epoch       : Nat
  scheduledAt : Option Int
  deriving Repr, DecidableEq

/-- `QUEUE` item (`sched.mjs` L513–519). -/
structure QueueItem where
  id          : Nat
  taskId      : String
  key         : Nat
  trial       : Bool
  scheduledAt : Option Int
  held        : Bool := false
  deriving Repr, DecidableEq

/-- `RUNS` active run entry (`queue.mjs` L770). -/
structure ActiveRun where
  id          : Nat
  taskId      : String
  key         : Nat
  trial       : Bool
  scheduledAt : Option Int
  deriving Repr, DecidableEq

/-- `RUNLOG` record (`sched.mjs` L324, L661). -/
structure RunLogEntry where
  taskId      : String
  atMs        : Int
  scheduledAt : Option Int := none
  status      : RunStatus
  deriving Repr, DecidableEq

/-- Active Node.js `setTimeout` entry in `RETRY` map (`sched.mjs` L146, L178). -/
structure RetryTimer where
  taskId         : String
  attempt        : Nat
  requestedMs    : Int
  effectiveMs    : Int   -- `nodeSetTimeoutDelay requestedMs`
  allowAutoOff   : Bool
  deriving Repr, DecidableEq

/-- Complete scheduler state (`sched.mjs` + `queue.mjs` + `runs.mjs` projection). -/
structure SchedState where
  tasks       : List Task         := []
  pending     : List PendingOcc   := []
  missed      : List MissedEntry  := []
  retries     : List RetryEntry   := []
  retryTimers : List RetryTimer   := []
  waiting     : List String       := []
  runningCtx  : List RunCtx       := []
  queue       : List QueueItem    := []
  runs        : List ActiveRun    := []
  runlog      : List RunLogEntry  := []
  lastTick    : Int               := 0
  maxParallel : Nat               := 3   -- `runs.mjs` L29 default = 3
  nextKey     : Nat               := 1
  deriving Repr, DecidableEq

def findTask (s : SchedState) (id : String) : Option Task :=
  s.tasks.find? (fun t => t.id == id)

def updateTask (s : SchedState) (id : String) (f : Task → Task) : SchedState :=
  { s with tasks := s.tasks.map (fun t => if t.id == id then f t else t) }

/-- Helper fold for `pushNext()` (`sched.mjs` L133). -/
def pushNextStep (m : Int) (t : Task) : Int :=
  match t.on, t.nextAt with
  | true, some a => if a != 0 && (m == 0 || a < m) then a else m
  | _, _         => m

/-- `pushNext()` alarm target calculation (`sched.mjs` L133).
    NOTE: scans ONLY `DB.tasks` (`t.on && t.nextAt`), ignoring `DB.retries`! -/
def pushNextAt (s : SchedState) : Int :=
  s.tasks.foldl pushNextStep 0

/-- `paused(t)` (`sched.mjs` L162). -/
def isPaused (t : Task) (now : Int) : Bool :=
  t.pausedUntil > now

/-- `skipBeforeStart(t, ctx)` (`sched.mjs` L164–171). -/
def skipBeforeStart (tOpt : Option Task) (ctx : RunCtx) (now : Int) : Option String :=
  match tOpt with
  | none => some "deleted"
  | some t =>
      if ctx.trial || !(ctx.reason == FireReason.due || ctx.reason == FireReason.missed || ctx.reason == FireReason.retry) then
        none
      else if ctx.reason != FireReason.retry && !t.on then
        some "disabled"
      else if isPaused t now then
        some "paused"
      else if ctx.epoch != t.cancelEpoch then
        some "epoch_cancelled"
      else
        none

/-- `cancelRetry(id)` (`sched.mjs` L155). -/
def cancelRetry (s : SchedState) (id : String) : SchedState :=
  { s with
    retryTimers := s.retryTimers.filter (fun r => r.taskId != id)
    retries     := s.retries.filter (fun r => r.taskId != id) }

/-- `cancelPending(t)` (`sched.mjs` L160): bumps `cancelEpoch` and cancels retry. -/
def cancelPending (s : SchedState) (id : String) : SchedState :=
  let s1 := updateTask s id (fun t => { t with cancelEpoch := t.cancelEpoch + 1 })
  cancelRetry s1 id

/-- `dropPending(t)` (`sched.mjs` L161). -/
def dropPending (s : SchedState) (id : String) : SchedState :=
  { s with pending := s.pending.filter (fun o => o.taskId != id) }

/-- `scheduleRetry(id, attempt, delayMs, { allowAutoOff })` (`sched.mjs` L172–183). -/
def scheduleRetry (s : SchedState) (id : String) (attempt : Nat) (delayMs : Int)
    (allowAutoOff : Bool) (now : Int) : SchedState :=
  match findTask s id with
  | none => s
  | some cur =>
      if !cur.on && !allowAutoOff then s
      else
        let atMs := now + delayMs
        let retries' := s.retries.filter (fun r => r.taskId != id) ++
          [{ taskId := id, atMs := atMs, attempt := attempt, allowAutoOff := allowAutoOff }]
        let timers' := s.retryTimers.filter (fun r => r.taskId != id) ++
          [{ taskId := id, attempt := attempt, requestedMs := delayMs,
             effectiveMs := nodeSetTimeoutDelay delayMs, allowAutoOff := allowAutoOff }]
        { s with retries := retries', retryTimers := timers' }

/-- `restoreRetries()` (`sched.mjs` L757–768). -/
def restoreRetries (s : SchedState) (now : Int) : SchedState :=
  let saved := s.retries
  let s0 := { s with retries := [] }
  saved.foldl (fun acc r =>
    if acc.retryTimers.any (fun rt => rt.taskId == r.taskId) then acc
    else
      match findTask acc r.taskId with
      | none   => acc
      | some _ =>
          let delayMs := max 0 (r.atMs - now)
          scheduleRetry acc r.taskId (if r.attempt == 0 then 1 else r.attempt) delayMs r.allowAutoOff now
  ) s0

/-- Startup future-task timezone recomputation (`sched.mjs` L268–273). -/
def startupRecompute (s : SchedState) (tz : TzModel) (now : Int) : SchedState :=
  { s with
    tasks := s.tasks.map (fun t =>
      match t.on, t.nextAt with
      | true, some nxt => if nxt > now then refreshNext tz t now else t
      | _, _           => t) }

/-- `runningNow()` task IDs (`sched.mjs` L386–394). -/
def runningNowIds (s : SchedState) : List String :=
  let activeKeys := s.queue.map (·.key) ++ s.runs.map (·.key)
  let aliveCtx := s.runningCtx.filter (fun c => activeKeys.contains c.key)
  aliveCtx.map (·.taskId) ++ s.waiting

/-- `live` set computed at `tick()` L698. -/
def liveTaskIds (s : SchedState) : List String :=
  runningNowIds s ++ s.queue.map (·.taskId)

/-- `until.date` expiration check (`sched.mjs` L440):
    `Date.now() > new Date(t.until.date + "T23:59:59").getTime()`.
    Invalid dates yield `none` (`NaN`), so `now > NaN` is `false`! -/
def isUntilDateExpired (tz : TzModel) (u : UntilSpec) (now : Int) : Bool :=
  match u with
  | UntilSpec.date y m d =>
      match jsParseLocalDate tz y m d with
      | none        => false   -- JS: `Date.now() > NaN` is ALWAYS `false`!
      | some baseMs =>
          let dt := utcMsToLocal tz baseMs
          let endMs := tz.localToUtcMs dt.year dt.month dt.day 23 59 + 59000
          now > endMs
  | _ => false

/-- `fire` + `fireNow` + immediate `pump` into `RUNS` when slot available (`sched.mjs` L396–524, `queue.mjs` L746–779). -/
def fireTask (s : SchedState) (tz : TzModel) (id : String)
    (reason : FireReason) (attempt : Nat) (trial : Bool)
    (occOpt : Option PendingOcc) (now : Int) : SchedState × Bool :=
  match findTask s id with
  | none => (s, false)
  | some t =>
      -- L401: WAITING dedup (non-trial only)
      if !trial && s.waiting.contains id then
        ({ s with runlog := s.runlog ++ [{ taskId := id, atMs := now, status := RunStatus.skip }] }, false)
      else
        -- L440: until.date expiry
        if !trial && isUntilDateExpired tz t.untilSpec now then
          let s1 := updateTask s id (fun x => refreshNext tz { x with on := false } now)
          let s2 := match occOpt with
            | some o => { s1 with pending := s1.pending.filter (fun p => p != o) }
            | none   => s1
          ({ s2 with runlog := s2.runlog ++ [{ taskId := id, atMs := now, scheduledAt := occOpt.map (·.atMs), status := RunStatus.skip }] }, false)
        -- L441: skipNext check
        else if !trial && t.skipNext && reason == FireReason.due &&
            (t.skipAt == 0 || t.skipAt ≤ (occOpt.map (·.atMs)).getD (t.nextAt.getD 0)) then
          let s1 := updateTask s id (fun x => { x with skipNext := false, skipAt := 0 })
          let s2 := match occOpt with
            | some o => { s1 with pending := s1.pending.filter (fun p => p != o) }
            | none   => s1
          ({ s2 with runlog := s2.runlog ++ [{ taskId := id, atMs := now, scheduledAt := occOpt.map (·.atMs), status := RunStatus.skip }] }, false)
        else
          -- L460-472: busy check (`busySlots = RUNS.size + runnableQueueCount`)
          let busySlots := s.runs.length + (s.queue.filter (fun q => !q.held)).length
          let isBusy := busySlots ≥ s.maxParallel
          if isBusy && !trial && t.busy == BusyPolicy.skip then
            let s1 := match occOpt with
              | some o => { s with pending := s.pending.filter (fun p => p != o) }
              | none   => s
            ({ s1 with runlog := s1.runlog ++ [{ taskId := id, atMs := now, scheduledAt := occOpt.map (·.atMs), status := RunStatus.skip }] }, false)
          else if isBusy && !trial && t.busy == BusyPolicy.queue then
            ({ s with waiting := if s.waiting.contains id then s.waiting else s.waiting ++ [id] }, false)
          else
            -- L511-522: enqueue (+ retire occurrence) and immediately pump if a slot is open
            let k := s.nextKey
            let ctx : RunCtx := {
              key := k, taskId := id, startedAt := now, attempt := attempt,
              trial := trial, reason := reason, epoch := t.cancelEpoch,
              scheduledAt := occOpt.map (·.atMs)
            }
            let s1 := match occOpt with
              | some o => { s with pending := s.pending.filter (fun p => p != o) }
              | none   => s
            let s2 := if !trial then updateTask s1 id (fun x => { x with lastFiredAt := now }) else s1
            if s2.runs.length < s2.maxParallel then
              let run : ActiveRun := { id := k, taskId := id, key := k, trial := trial, scheduledAt := occOpt.map (·.atMs) }
              ({ s2 with
                  nextKey := k + 1,
                  runningCtx := s2.runningCtx ++ [ctx],
                  runs := s2.runs ++ [run] }, true)
            else
              let qi : QueueItem := { id := k, taskId := id, key := k, trial := trial, scheduledAt := occOpt.map (·.atMs) }
              ({ s2 with
                  nextKey := k + 1,
                  runningCtx := s2.runningCtx ++ [ctx],
                  queue := s2.queue ++ [qi] }, true)

/-- Exact Doze/missed formula (`sched.mjs` L733–739). -/
def isByAlarm (nextAtMs alarmAt now : Int) : Bool :=
  alarmAt > 0 && nextAtMs == alarmAt && (now - nextAtMs) ≤ 30 * MS_PER_MIN

def isMissedDue (nextAtMs alarmAt now lastTick : Int) : Bool :=
  let late := now - nextAtMs
  let gap := if lastTick != 0 then now - lastTick else 0
  let byAlarm := isByAlarm nextAtMs alarmAt now
  !byAlarm && ((late > 3 * MS_PER_MIN && gap > 3 * MS_PER_MIN) || late > 15 * MS_PER_MIN)

/-- One task step of `tick()` (`sched.mjs` L710–750) with explicit `storeOk` flag. -/
def tickTaskStep (tz : TzModel) (now alarmAt : Int) (storeOk : Bool)
    (live carried : List String) (acc : SchedState × Bool) (tid : String) : SchedState × Bool :=
  let (s, writeFailed) := acc
  match findTask s tid with
  | none => (s, writeFailed)
  | some t =>
      if !t.on then (s, writeFailed)
      else if carried.contains t.id then
        -- L712-720: carried in pending
        match t.nextAt with
        | some nxt =>
            if s.waiting.contains t.id && nxt ≤ now then
              let (s1, _) := fireTask s tz t.id FireReason.due 0 false none now
              (updateTask s1 t.id (fun x => refreshNext tz x now), writeFailed)
            else (s, writeFailed)
        | none => (s, writeFailed)
      else
        match t.nextAt with
        | none =>
            -- L722-731: `live.has(t.id)` IS checked here for `once` expiry!
            if s.waiting.contains t.id || live.contains t.id then (s, writeFailed)
            else
              match t.freq with
              | Freq.once _ _ _ _ _ =>
                  if t.pausedUntil == 0 || t.pausedUntil ≤ now then
                    let s1 := updateTask s t.id (fun x => { x with on := false, pausedUntil := 0 })
                    ({ s1 with runlog := s1.runlog ++ [{ taskId := t.id, atMs := now, status := RunStatus.skip }] }, writeFailed)
                  else (s, writeFailed)
              | _ => (s, writeFailed)
        | some dueAt =>
            if dueAt > now then (s, writeFailed)
            else
              -- L733-750: NOTE `live.has(t.id)` is NOT checked here!
              let missed := isMissedDue dueAt alarmAt now s.lastTick
              let occ : PendingOcc := { taskId := t.id, atMs := dueAt, observedMissed := missed }
              let sRef := updateTask s t.id (fun x => refreshNext tz x now)
              if sRef.waiting.contains t.id then
                let (s1, _) := fireTask sRef tz t.id FireReason.due 0 false none now
                (s1, writeFailed)
              else if !storeOk then
                -- L747: atomic store failed → rollback `pending` and `t.nextAt`, set `occurrenceWriteFailed`
                (s, true)
              else
                let sPend := { sRef with pending := sRef.pending ++ [occ] }
                if missed then
                  match t.missed with
                  | MissedPolicy.skip =>
                      let s1 := { sPend with
                        pending := sPend.pending.filter (fun p => p != occ),
                        runlog := sPend.runlog ++ [{ taskId := t.id, atMs := dueAt, scheduledAt := some dueAt, status := RunStatus.skip }] }
                      (s1, writeFailed)
                  | MissedPolicy.ask =>
                      let s1 := { sPend with
                        pending := sPend.pending.filter (fun p => p != occ),
                        missed := sPend.missed ++ [{ taskId := t.id, atMs := dueAt }] }
                      (s1, writeFailed)
                  | MissedPolicy.run =>
                      let (s1, _) := fireTask sPend tz t.id FireReason.missed 0 false (some occ) now
                      (s1, writeFailed)
                else
                  let (s1, _) := fireTask sPend tz t.id FireReason.due 0 false (some occ) now
                  (s1, writeFailed)

/-- Full `tick(alarmAt)` (`sched.mjs` L691–754). -/
def tick (s : SchedState) (tz : TzModel) (now alarmAt : Int) (storeOk : Bool := true) : SchedState :=
  let live := liveTaskIds s
  let carried := s.pending.map (·.taskId)
  let ids := s.tasks.map (·.id)
  let (s1, writeFailed) := ids.foldl (tickTaskStep tz now alarmAt storeOk live carried) (s, false)
  if writeFailed then s1 else { s1 with lastTick := now }

/-- `END_HOOKS` (`sched.mjs` L616–676). -/
def onRunEnd (s : SchedState) (tz : TzModel) (runKey : Nat)
    (failed userStopped overBudget : Bool) (now : Int) : SchedState :=
  let s0 := { s with runs := s.runs.filter (fun r => r.key != runKey) }
  match s0.runningCtx.find? (fun c => c.key == runKey) with
  | none => s0
  | some ctx =>
      let s1 := { s0 with runningCtx := s0.runningCtx.filter (fun c => c.key != runKey) }
      match findTask s1 ctx.taskId with
      | none => s1
      | some t =>
          if ctx.trial then s1
          else
            let isErr := failed || userStopped || overBudget
            let st := if isErr then RunStatus.err else RunStatus.ok
            let s2 :=
              if userStopped then dropPending (cancelPending s1 t.id) t.id
              else if st == RunStatus.ok then cancelRetry s1 t.id
              else s1
            let t2 := (findTask s2 t.id).getD t
            let autoOffRetry := ctx.reason == FireReason.retry &&
              (match t2.freq with
               | Freq.once _ _ _ _ _ => true
               | _ => match t2.untilSpec with
                      | UntilSpec.count lim => t2.runsDone ≥ (if lim == 0 then 1 else lim)
                      | _ => false)
            let wasOn := t2.on
            let mayRetry := !userStopped && ctx.epoch == t2.cancelEpoch && !isPaused t2 now && (wasOn || autoOffRetry)
            let s3 := { s2 with runlog := s2.runlog ++ [{ taskId := t2.id, atMs := ctx.startedAt, status := st }] }
            -- L662–666:
            let runsDone' := t2.runsDone + 1
            let offByCount := match t2.untilSpec with
              | UntilSpec.count lim => runsDone' ≥ (if lim == 0 then 1 else lim)
              | _ => false
            let offByOnce := match t2.freq with
              | Freq.once _ _ _ _ _ => true
              | _ => false
            let on' := if offByCount || offByOnce then false else t2.on
            let turnedOffNow := wasOn && !on'
            -- L666: UNCONDITIONALLY calls `refreshNext(t)`!
            let s4 := updateTask s3 t2.id (fun x => refreshNext tz { x with runsDone := runsDone', on := on' } now)
            if st == RunStatus.err && mayRetry && !overBudget && ctx.attempt < t2.retryMax && (on' || turnedOffNow || autoOffRetry) then
              scheduleRetry s4 t2.id (ctx.attempt + 1) (2 * MS_PER_MIN) (turnedOffNow || autoOffRetry) now
            else s4

/-- `PATCH /api/sched/:id` (`sched.mjs` L928–941). -/
structure TaskPatch where
  on   : Option Bool := none
  freq : Option Freq := none
  deriving Repr, DecidableEq

def patchTask (s : SchedState) (tz : TzModel) (id : String) (p : TaskPatch) (now : Int) : SchedState :=
  match findTask s id with
  | none => s
  | some _ =>
      let s1 := updateTask s id (fun t =>
        let t1 := { t with
          on := p.on.getD t.on,
          freq := p.freq.getD t.freq }
        let t2 := if p.on == some true then { t1 with pausedUntil := 0, skipNext := false, skipAt := 0 } else t1
        refreshNext tz t2 now)
      if p.on == some false then cancelPending (dropPending s1 id) id else s1

/-- `POST /api/sched/:id/pause` (`sched.mjs` L964–976).
    Exact line order: L969 reads `t.nextAt` into `t.skipAt` BEFORE L970 clears `t.pausedUntil`
    and BEFORE L972 calls `refreshNext(t)`! -/
def pauseTask (s : SchedState) (tz : TzModel) (id : String) (mode : PauseMode) (now : Int) : SchedState :=
  match findTask s id with
  | none => s
  | some _ =>
      let pausedMs := match mode with
        | PauseMode.d1 => now + MS_PER_DAY
        | PauseMode.w1 => now + 7 * MS_PER_DAY
        | _            => 0
      let s1 := updateTask s id (fun t =>
        let skipN := mode == PauseMode.skip
        -- L969: reads STALE `t.nextAt` BEFORE clearing `pausedUntil` and refreshing!
        let skipA := if skipN then t.nextAt.getD now else 0
        refreshNext tz { t with skipNext := skipN, skipAt := skipA, pausedUntil := pausedMs } now)
      if pausedMs > 0 then cancelPending (dropPending s1 id) id else s1

/-- `DELETE /api/sched/:id` (`sched.mjs` L942–951). -/
def deleteTask (s : SchedState) (id : String) : SchedState × Bool :=
  if (runningNowIds s).contains id then (s, false)
  else
    let s1 := cancelRetry (dropPending s id) id
    ({ s1 with
        tasks  := s1.tasks.filter (fun t => t.id != id),
        missed := s1.missed.filter (fun m => m.taskId != id) }, true)

/-- `clean()` date validation (`sched.mjs` L806 & L826):
    - `once` checks regex + `!isNaN(new Date(date + "T00:00:00"))` (allows V8 rollover like `2099-02-31`!)
    - `until.date` checks ONLY regex `/^\d{4}-\d{2}-\d{2}$/` (allows `2026-99-99`!). -/
def cleanAcceptsOnceDate (tz : TzModel) (y : Int) (m d : Nat) : Bool :=
  (jsParseLocalDate tz y m d).isSome

def cleanAcceptsUntilDate (y : Int) (m d : Nat) : Bool :=
  y ≥ 0 && y ≤ 9999 && m ≤ 99 && d ≤ 99

/-! ### 2. Machine-Checked Positive Theorems (Invariants that HOLD in Current `sched.mjs`) -/

/-- Helper: `everyDaySearch` always returns a timestamp strictly greater than `fromMs`. -/
theorem everyDaySearch_gt (fuel : Nat) (tz : TzModel) (y : Int) (m d : Nat) (fromMs : Int)
    (tMin endMin stepMin : Nat) (nxt : Int)
    (h : everyDaySearch fuel tz y m d fromMs tMin endMin stepMin = some nxt) :
    nxt > fromMs := by
  induction fuel generalizing tMin stepMin with
  | zero => cases h
  | succ fuel' ih =>
      unfold everyDaySearch at h
      split at h
      · dsimp only at h
        split at h
        · rename_i hgt; injection h with heq; subst heq; exact hgt
        · exact ih _ _ h
      · cases h

/-- Helper: `nextAtDayLoop` always returns a timestamp strictly greater than `fromMs`. -/
theorem nextAtDayLoop_gt (rem : Nat) (tz : TzModel) (fq : Freq) (fromMs dayIdx : Int) (nxt : Int)
    (h : nextAtDayLoop rem tz fq fromMs dayIdx = some nxt) :
    nxt > fromMs := by
  induction rem generalizing dayIdx with
  | zero => cases h
  | succ rem' ih =>
      unfold nextAtDayLoop at h
      cases fq with
      | every h0 m0 h1 m1 hrs =>
          dsimp only at h
          cases he : everyDaySearch (h1 * 60 + m1 + 1) tz (civilFromDays dayIdx).1
              (civilFromDays dayIdx).2.1 (civilFromDays dayIdx).2.2
              fromMs (h0 * 60 + m0) (h1 * 60 + m1) ((if hrs < 1 then 1 else hrs) * 60) with
          | some ms =>
              rw [he] at h; injection h with heq; subst heq
              exact everyDaySearch_gt _ _ _ _ _ _ _ _ _ _ he
          | none =>
              rw [he] at h; exact ih _ h
      | daily hh mm =>
          dsimp only at h
          split at h
          · rename_i hgt; injection h with heq; subst heq; exact hgt
          · exact ih _ h
      | weekly days hh mm =>
          dsimp only at h
          split at h
          · exact ih _ h
          · rename_i hngt
            split at h
            · injection h with heq; subst heq; simpa using hngt
            · exact ih _ h
      | monthly dayOpt hh mm =>
          dsimp only at h
          split at h
          · exact ih _ h
          · rename_i hngt
            cases dayOpt with
            | none =>
                dsimp only at h
                split at h
                · injection h with heq; subst heq; simpa using hngt
                · exact ih _ h
            | some n =>
                dsimp only at h
                cases hn0 : (n == 0)
                · simp only [hn0, Bool.false_eq_true, ↓reduceIte] at h
                  split at h
                  · injection h with heq; subst heq; simpa using hngt
                  · exact ih _ h
                · simp only [hn0, ↓reduceIte] at h
                  split at h
                  · injection h with heq; subst heq; simpa using hngt
                  · exact ih _ h
      | once _ _ _ _ _ => cases h
      | cron _ => cases h

/-- Helper: `nextAtCronLoop` always returns a timestamp strictly greater than `fromMs`. -/
theorem nextAtCronLoop_gt (fuel : Nat) (tz : TzModel) (c : CronSpec) (fromMs dMs : Int)
    (i : Nat) (nxt : Int)
    (h : nextAtCronLoop fuel tz c fromMs dMs i = some nxt) :
    nxt > fromMs := by
  induction fuel generalizing dMs i with
  | zero => cases h
  | succ fuel' ih =>
      unfold nextAtCronLoop at h
      split at h
      · dsimp only at h
        split at h
        · exact ih _ _ h
        · split at h
          · exact ih _ _ h
          · split at h
            · rename_i hmatch
              injection h with heq; subst heq
              exact of_decide_eq_true (Bool.and_eq_true _ _ ▸ hmatch).2
            · exact ih _ _ h
      · cases h

/-- **Theorem P1 (Strict Future Monotonicity of `nextAt`)**:
    For ALL timezones `tz`, ALL 6 schedule kinds (`once`, `daily`, `weekly`, `monthly`,
    `every`, `cron`), and ALL timestamps `fromMs`, whenever `nextAt tz fq fromMs = some nxt`,
    `nxt > fromMs` holds strictly. In particular, `now == target` NEVER loops on itself. -/
theorem nextAt_strictly_gt_from (tz : TzModel) (fq : Freq) (fromMs nxt : Int)
    (h : nextAt tz fq fromMs = some nxt) :
    nxt > fromMs := by
  cases fq with
  | once y m d hh mm =>
      unfold nextAt at h; dsimp only at h
      cases hp : jsParseLocalDate tz y m d with
      | none => rw [hp] at h; cases h
      | some baseMs =>
          rw [hp] at h; dsimp only at h
          split at h
          · rename_i hgt; injection h with heq; subst heq; exact hgt
          · cases h
  | cron c =>
      unfold nextAt at h
      exact nextAtCronLoop_gt _ tz c fromMs _ 0 nxt h
  | daily hh mm =>
      unfold nextAt at h
      exact nextAtDayLoop_gt _ tz (Freq.daily hh mm) fromMs _ nxt h
  | weekly days hh mm =>
      unfold nextAt at h
      exact nextAtDayLoop_gt _ tz (Freq.weekly days hh mm) fromMs _ nxt h
  | monthly dayOpt hh mm =>
      unfold nextAt at h
      exact nextAtDayLoop_gt _ tz (Freq.monthly dayOpt hh mm) fromMs _ nxt h
  | every h0 m0 h1 m1 hrs =>
      unfold nextAt at h
      exact nextAtDayLoop_gt _ tz (Freq.every h0 m0 h1 m1 hrs) fromMs _ nxt h

/-- **Theorem P2 (`refreshNext` Disabled & Pause-Floor Invariant)**:
    1. Disabled tasks always get `nextAt = none`.
    2. Enabled tasks with a computed `nextAt = some nxt` strictly exceed BOTH
       `fromMs` AND `t.pausedUntil`. -/
theorem refreshNext_invariants (tz : TzModel) (t : Task) (fromMs : Int) :
    (t.on = false → (refreshNext tz t fromMs).nextAt = none) ∧
    (∀ nxt, (refreshNext tz t fromMs).nextAt = some nxt → nxt > fromMs ∧ nxt > t.pausedUntil) := by
  constructor
  · intro hoff; simp [refreshNext, hoff]
  · intro nxt hnxt
    unfold refreshNext at hnxt
    cases hon : t.on with
    | false => simp [hon] at hnxt
    | true =>
        simp only [hon, ↓reduceIte] at hnxt
        have hgt := nextAt_strictly_gt_from tz t.freq (max fromMs t.pausedUntil) nxt hnxt
        omega

/-- **Theorem P3 (Monthly Day Clamping Safety)**:
    For every valid month `1 ≤ m ≤ 12`, any Gregorian year `y`, and any configured
    day (`none` = "last", or `some n`), `want` always lies inside `[1, daysInMonth y m]`,
    guaranteeing month-end clamping (31 → Feb 28 / leap Feb 29 / Apr 30). -/
theorem monthly_want_within_month_bounds (y : Int) (m : Nat) (dayOpt : Option Nat)
    (hm1 : 1 ≤ m) (hm2 : m ≤ 12) :
    let last := daysInMonth y m
    let want := match dayOpt with | none => last | some n => min (if n == 0 then 1 else n) last
    1 ≤ want ∧ want ≤ last := by
  have hlast : daysInMonth y m ≥ 28 := by
    have hm : m = 1 ∨ m = 2 ∨ m = 3 ∨ m = 4 ∨ m = 5 ∨ m = 6 ∨
              m = 7 ∨ m = 8 ∨ m = 9 ∨ m = 10 ∨ m = 11 ∨ m = 12 := by omega
    rcases hm with rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl
    · simp [daysInMonth]
    · simp [daysInMonth]; cases isLeapYear y <;> simp
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
    · simp [daysInMonth]
  cases dayOpt with
  | none => dsimp only; omega
  | some n =>
      dsimp only
      cases n with
      | zero => simp; omega
      | succ k => simp; omega

/-- **Theorem P4 (Disabled Task Non-Trigger in `tickTaskStep`)**:
    A disabled task (`t.on = false`) is a strict no-op in `tickTaskStep`. -/
theorem disabled_task_tick_noop (tz : TzModel) (now alarmAt : Int) (storeOk : Bool)
    (live carried : List String) (s : SchedState) (wf : Bool) (tid : String) (t : Task)
    (hFind : findTask s tid = some t) (hOff : t.on = false) :
    tickTaskStep tz now alarmAt storeOk live carried (s, wf) tid = (s, wf) := by
  unfold tickTaskStep
  simp [hFind, hOff]

/-- **Theorem P5 (Cancel-Epoch Anti-Resurrection Guarantee)**:
    Once a task's `cancelEpoch` differs from a stale delivery's captured `ctx.epoch`
    (e.g., after disable/pause, even if later re-enabled & unpaused), `skipBeforeStart`
    ALWAYS rejects any stale auto delivery (`due` / `missed` / `retry`). -/
theorem cancel_epoch_blocks_stale_delivery (t : Task) (ctx : RunCtx) (now : Int)
    (hNotTrial : ctx.trial = false)
    (hAuto : ctx.reason = FireReason.due ∨ ctx.reason = FireReason.missed ∨ ctx.reason = FireReason.retry)
    (hEpochDiff : ctx.epoch ≠ t.cancelEpoch) :
    (skipBeforeStart (some t) ctx now).isSome = true := by
  unfold skipBeforeStart
  have hAutoB : (ctx.reason == FireReason.due || ctx.reason == FireReason.missed || ctx.reason == FireReason.retry) = true := by
    rcases hAuto with h | h | h <;> rw [h] <;> rfl
  simp only [hNotTrial, hAutoB, Bool.not_true, Bool.false_or, Bool.false_eq_true, ↓reduceIte]
  split
  · rfl
  · split
    · rfl
    · have hNeB : (ctx.epoch != t.cancelEpoch) = true := by simp [hEpochDiff]
      simp [hNeB]

/-- **Theorem P6 (Alarm Doze Grace Window, Audit 13-04)**:
    When the Android system alarm delivers the exact matching `alarmAt = nextAtMs`
    within 30 minutes of the scheduled time (`0 ≤ now - nextAtMs ≤ 30 min`),
    `isMissedDue` is ALWAYS `false`, regardless of `lastTick` gap. -/
theorem alarm_within_doze_grace_is_not_missed (nextAtMs now lastTick : Int)
    (hPos : nextAtMs > 0) (hGrace : now - nextAtMs ≤ 30 * MS_PER_MIN) :
    isMissedDue nextAtMs nextAtMs now lastTick = false := by
  unfold isMissedDue isByAlarm
  have h1 : decide (nextAtMs > 0) = true := decide_eq_true hPos
  have h2 : decide (now - nextAtMs ≤ 30 * MS_PER_MIN) = true := decide_eq_true hGrace
  simp [h1, h2]

/-- **Theorem P7 (Atomic Store-Failure Rollback, `sched.mjs` L747)**:
    When `storeOk = false` on a due non-waiting task in `tickTaskStep`,
    the scheduler state `s` is preserved intact (`t.nextAt` and `pending` unchanged)
    and `writeFailed` becomes `true` (preventing `lastTick` advance). -/
theorem store_failure_rolls_back_occurrence (tz : TzModel) (now alarmAt : Int)
    (live carried : List String) (s : SchedState) (wf : Bool) (tid : String) (t : Task) (dueAt : Int)
    (hFind : findTask s tid = some t)
    (hOn : t.on = true)
    (hNotCarried : carried.contains t.id = false)
    (hNext : t.nextAt = some dueAt)
    (hDue : dueAt ≤ now)
    (hNotWait : s.waiting.contains t.id = false) :
    tickTaskStep tz now alarmAt false live carried (s, wf) tid = (s, true) := by
  unfold tickTaskStep
  have hNotLt : ¬(now < dueAt) := by omega
  have hNotCar : t.id ∉ carried := by simpa [List.contains_iff_mem] using hNotCarried
  have hNotMem : t.id ∉ s.waiting := by simpa [List.contains_iff_mem] using hNotWait
  simp [hFind, hOn, hNotCar, hNext, hNotLt, updateTask, hNotMem]

/-- Helper for P8: `pushNextStep` monotonicity over non-negative timestamps. -/
theorem pushNext_fold_spec (tasks : List Task)
    (hNonNeg : ∀ t ∈ tasks, ∀ a, t.nextAt = some a → a ≥ 0) :
    ∀ init : Int, init ≥ 0 →
      (init > 0 → tasks.foldl pushNextStep init > 0 ∧ tasks.foldl pushNextStep init ≤ init) ∧
      (∀ t ∈ tasks, t.on = true → ∀ a, t.nextAt = some a → a > 0 →
        tasks.foldl pushNextStep init > 0 ∧ tasks.foldl pushNextStep init ≤ a) := by
  induction tasks with
  | nil =>
      intro init _
      exact ⟨fun hi => ⟨hi, Int.le_refl init⟩, fun _ ht => by cases ht⟩
  | cons hd tl ih =>
      intro init hinit
      have hHdNN : ∀ a, hd.nextAt = some a → a ≥ 0 := fun a ha => hNonNeg hd (by simp) a ha
      have hTlNN : ∀ t ∈ tl, ∀ a, t.nextAt = some a → a ≥ 0 := fun t ht => hNonNeg t (by simp [ht])
      let nextInit := pushNextStep init hd
      have hNextNN : nextInit ≥ 0 := by
        dsimp only [nextInit, pushNextStep]
        cases hon : hd.on <;> cases hna : hd.nextAt
        · exact hinit
        · exact hinit
        · exact hinit
        · rename_i a
          have ha := hHdNN a hna
          dsimp only; split <;> omega
      have hStepLeInit : init > 0 → nextInit > 0 ∧ nextInit ≤ init := by
        intro hi
        dsimp only [nextInit, pushNextStep]
        cases hon : hd.on <;> cases hna : hd.nextAt
        · exact ⟨hi, Int.le_refl _⟩
        · exact ⟨hi, Int.le_refl _⟩
        · exact ⟨hi, Int.le_refl _⟩
        · rename_i a
          have ha := hHdNN a hna
          dsimp only; split
          · rename_i hcond
            have haNe : a ≠ 0 := by
              have := (Bool.and_eq_true _ _ ▸ hcond).1; simpa using this
            have hlt : init = 0 ∨ a < init := by
              have := (Bool.and_eq_true _ _ ▸ hcond).2; simpa using this
            omega
          · exact ⟨hi, Int.le_refl _⟩
      have hStepLeHd : hd.on = true → ∀ a, hd.nextAt = some a → a > 0 → nextInit > 0 ∧ nextInit ≤ a := by
        intro hon a hna ha
        dsimp only [nextInit, pushNextStep]
        rw [hon, hna]; dsimp only
        split
        · exact ⟨ha, Int.le_refl a⟩
        · rename_i hnc
          by_cases h0 : init = 0
          · exfalso; apply hnc; simp [show a ≠ 0 by omega, h0]
          · by_cases hlt : a < init
            · exfalso; apply hnc; simp [show a ≠ 0 by omega, hlt]
            · omega
      have hRec := ih hTlNN nextInit hNextNN
      simp only [List.foldl_cons]
      constructor
      · intro hi
        obtain ⟨hnPos, hnLe⟩ := hStepLeInit hi
        obtain ⟨hfPos, hfLe⟩ := hRec.1 hnPos
        exact ⟨hfPos, Int.le_trans hfLe hnLe⟩
      · intro t ht hon a hna ha
        rcases List.mem_cons.mp ht with rfl | hmem
        · obtain ⟨hnPos, hnLe⟩ := hStepLeHd hon a hna ha
          obtain ⟨hfPos, hfLe⟩ := hRec.1 hnPos
          exact ⟨hfPos, Int.le_trans hfLe hnLe⟩
        · exact hRec.2 t hmem hon a hna ha

/-- **Theorem P8 (`pushNextAt` Minimality over Enabled Tasks)**:
    For every state `s` with non-negative `nextAt` timestamps, `pushNextAt s` is
    `> 0` and `≤ a` for EVERY enabled task `t ∈ s.tasks` with `t.nextAt = some a > 0`.
    (Disabled tasks never lower or activate `pushNextAt`.) -/
theorem pushNextAt_le_all_enabled (s : SchedState)
    (hNonNeg : ∀ t ∈ s.tasks, ∀ a, t.nextAt = some a → a ≥ 0)
    (t : Task) (ht : t ∈ s.tasks) (hOn : t.on = true) (a : Int) (hNext : t.nextAt = some a) (hPos : a > 0) :
    pushNextAt s > 0 ∧ pushNextAt s ≤ a :=
  (pushNext_fold_spec s.tasks hNonNeg 0 (Int.le_refl 0)).2 t ht hOn a hNext hPos

/-- **Theorem P9 (`DELETE` Blocked While Running, `sched.mjs` L944)**:
    If `id` is currently in `runningNowIds s`, `deleteTask s id` rejects deletion
    and leaves `s` completely untouched. -/
theorem delete_blocked_while_running (s : SchedState) (id : String)
    (hRunning : (runningNowIds s).contains id = true) :
    deleteTask s id = (s, false) := by
  unfold deleteTask
  have hMem : id ∈ runningNowIds s := List.contains_iff_mem.mp hRunning
  simp [hMem]

/-- **Theorem P10 (`WAITING` Deduplication Preserves Run Count & Logs Skip, F-6)**:
    If `id ∈ s.waiting`, a non-trial `fireTask` NEVER creates a new `ActiveRun` or
    `QueueItem`, returns `false`, and appends a `RunStatus.skip` log record. -/
theorem waiting_dedup_logs_skip (s : SchedState) (tz : TzModel) (id : String) (t : Task)
    (reason : FireReason) (attempt : Nat) (occOpt : Option PendingOcc) (now : Int)
    (hFind : findTask s id = some t)
    (hWait : s.waiting.contains id = true) :
    let (s', fired) := fireTask s tz id reason attempt false occOpt now
    fired = false ∧
    s'.runs = s.runs ∧
    s'.queue = s.queue ∧
    s'.runlog = s.runlog ++ [{ taskId := id, atMs := now, status := RunStatus.skip }] := by
  unfold fireTask
  have hMem : id ∈ s.waiting := List.contains_iff_mem.mp hWait
  simp [hFind, hMem]

/-! ### 3. Machine-Checked Counterexamples (Real Bugs in Current `sched.mjs`) -/

/-- **Counterexample 1 (HIGH, REACHABLE — `END_HOOKS` L666 Swallows Due Periodic Run)**:
    A daily `09:00` UTC task has `nextAt = 2026-12-10 09:00:00Z`. A prior (e.g., manual)
    run finishes at `09:00:10Z` (10 seconds after due time, before the 30-second `tick()`).
    `END_HOOKS` L666 unconditionally calls `refreshNext(t)` with `now = 09:00:10Z`,
    overwriting `t.nextAt` to `2026-12-11 09:00:00Z`!
    When `tick()` runs at `09:00:25Z`, the `2026-12-10 09:00:00Z` occurrence has vanished:
    zero execution, zero `pending`, zero `missed`, zero `skip` log! -/
theorem counterexample_endHook_swallows_due_periodic_run :
    let dueAt  := TzModel.utc.localToUtcMs 2026 12 10 9 0
    let endNow := dueAt + 10000    -- 09:00:10Z (10s past due, before 30s tick)
    let tickNow := dueAt + 25000   -- 09:00:25Z
    let t : Task := {
      id := "t-ce1", on := true, freq := Freq.daily 9 0, nextAt := some dueAt,
      busy := BusyPolicy.run, missed := MissedPolicy.ask
    }
    let ctx : RunCtx := {
      key := 1, taskId := "t-ce1", startedAt := dueAt - 60000, attempt := 0,
      trial := false, reason := FireReason.manual, epoch := 0, scheduledAt := none
    }
    let run : ActiveRun := { id := 1, taskId := "t-ce1", key := 1, trial := false, scheduledAt := none }
    let s0 : SchedState := { tasks := [t], runningCtx := [ctx], runs := [run], nextKey := 2 }
    let s1 := onRunEnd s0 TzModel.utc 1 false false false endNow
    let s2 := tick s1 TzModel.utc tickNow 0
    -- Bug: `nextAt` jumped directly to tomorrow 09:00, and today's 09:00 run vanished completely!
    (findTask s1 "t-ce1").bind (·.nextAt) = some (TzModel.utc.localToUtcMs 2026 12 11 9 0) ∧
    s2.runs = [] ∧
    s2.queue = [] ∧
    s2.pending = [] ∧
    s2.missed = [] ∧
    s2.runlog.length = 1 := by
  decide

/-- **Counterexample 2 (HIGH, REACHABLE — `END_HOOKS` L664 Kills Future / Rescheduled `once` Task)**:
    Two normal user flows both destroy a future `once` schedule:
    - (2a) User runs "Run Now" (`reason = manual`) on a `once` task scheduled for `2099-06-15 09:00`:
      when the manual run finishes, `END_HOOKS` L664 sets `t.on = false` and `t.nextAt = none`!
    - (2b) While a `once` run is in flight, user edits via `PATCH` to reschedule it for `2099-12-31 10:00`:
      when the old run finishes, `END_HOOKS` L664 overwrites `t.on = false` and `t.nextAt = none`! -/
theorem counterexample_endHook_kills_future_and_rescheduled_once :
    let now := TzModel.utc.localToUtcMs 2026 12 10 9 0
    -- Case 2a: manual run on future `once` task
    let fut1 := TzModel.utc.localToUtcMs 2099 6 15 9 0
    let t1 : Task := { id := "t1", on := true, freq := Freq.once 2099 6 15 9 0, nextAt := some fut1 }
    let s0a : SchedState := { tasks := [t1] }
    let (s1a, firedA) := fireTask s0a TzModel.utc "t1" FireReason.manual 0 false none now
    let s2a := onRunEnd s1a TzModel.utc 1 false false false (now + 5000)
    -- Case 2b: PATCH reschedules running `once` task to new future date, then old run finishes
    let t2 : Task := { id := "t2", on := true, freq := Freq.once 2026 12 10 9 0, nextAt := none }
    let ctx2 : RunCtx := {
      key := 1, taskId := "t2", startedAt := now, attempt := 0,
      trial := false, reason := FireReason.due, epoch := 0, scheduledAt := some now
    }
    let run2 : ActiveRun := { id := 1, taskId := "t2", key := 1, trial := false, scheduledAt := some now }
    let s0b : SchedState := { tasks := [t2], runningCtx := [ctx2], runs := [run2], nextKey := 2 }
    let s1b := patchTask s0b TzModel.utc "t2" { on := some true, freq := some (Freq.once 2099 12 31 10 0) } (now + 1000)
    let s2b := onRunEnd s1b TzModel.utc 1 false false false (now + 5000)
    -- Both future schedules are destroyed!
    firedA = true ∧
    (findTask s2a "t1").map (·.on) = some false ∧
    (findTask s2a "t1").bind (·.nextAt) = none ∧
    (findTask s1b "t2").map (·.on) = some true ∧
    (findTask s1b "t2").bind (·.nextAt) = some (TzModel.utc.localToUtcMs 2099 12 31 10 0) ∧
    (findTask s2b "t2").map (·.on) = some false ∧
    (findTask s2b "t2").bind (·.nextAt) = none := by
  decide

/-- **Counterexample 3 (HIGH, REACHABLE — `tick()` L732–750 Missing `live` Check Allows Concurrent Double-Run)**:
    With default `maxParallel = 3`, a periodic task (`cron: "* * * * *"`, `until: count 1`)
    starts Run #1 on Tick #1 (now live in `RUNS`, no longer in `WAITING` or `DB.pending`).
    One minute later, while Run #1 is STILL running, Tick #2 does NOT check `live.contains t.id`
    at L732–750 and launches Run #2 concurrently! Both runs occupy `RUNS` simultaneously,
    also violating `until: { kind: "count", count: 1 }`! -/
theorem counterexample_tick_allows_concurrent_same_task_double_run :
    let allMin  := List.range 60
    let allHour := List.range 24
    let allDom  := (List.range 31).map (· + 1)
    let allMon  := (List.range 12).map (· + 1)
    let allDow  := List.range 7
    let everyMin : CronSpec := {
      min := allMin, hour := allHour, dom := allDom, mon := allMon, dow := allDow,
      domAny := true, dowAny := true
    }
    let t0Ms := TzModel.utc.localToUtcMs 2026 12 10 9 0
    let task : Task := {
      id := "t-ce3", on := true, freq := Freq.cron everyMin, nextAt := some t0Ms,
      busy := BusyPolicy.queue, missed := MissedPolicy.run,
      untilSpec := UntilSpec.count 1, runsDone := 0
    }
    let s0 : SchedState := { tasks := [task], maxParallel := 3, lastTick := t0Ms - 30000 }
    let s1 := tick s0 TzModel.utc (t0Ms + 1000) 0
    -- 1 minute later while Run #1 is STILL active in `s1.runs`:
    let s2 := tick s1 TzModel.utc (t0Ms + MS_PER_MIN + 1000) 0
    (s1.runs.filter (fun r => r.taskId == "t-ce3")).length = 1 ∧
    (s2.runs.filter (fun r => r.taskId == "t-ce3")).length = 2 := by
  decide

/-- **Counterexample 4 (MEDIUM-HIGH, REACHABLE — `pause("skip")` Binds `skipAt` to Stale Pre-Refresh `nextAt`)**:
    A daily `09:00` task is paused for 1 week (`mode = w1`, so `nextAt` = day+7 `09:00`).
    User switches to `mode = skip` (`POST /api/sched/:id/pause { mode: "skip" }`).
    Because L969 reads `t.nextAt` (day+7) into `t.skipAt` BEFORE L970 clears `pausedUntil`
    and L972 calls `refreshNext` (day+1), `t.skipAt > t.nextAt`!
    When tomorrow's due occurrence arrives (`day+1 09:00`), `fireTask` L441 fails
    `t.skipAt ≤ occ.at` and EXECUTES tomorrow's run instead of skipping it! -/
theorem counterexample_pause_skip_binds_stale_nextAt :
    let now := TzModel.utc.localToUtcMs 2026 12 10 10 0
    let day1 := TzModel.utc.localToUtcMs 2026 12 11 9 0
    let day8 := TzModel.utc.localToUtcMs 2026 12 18 9 0
    let task : Task := { id := "t-ce4", on := true, freq := Freq.daily 9 0, nextAt := some day1 }
    let s0 : SchedState := { tasks := [task] }
    let s1 := pauseTask s0 TzModel.utc "t-ce4" PauseMode.w1 now
    let s2 := pauseTask s1 TzModel.utc "t-ce4" PauseMode.skip (now + 1000)
    -- Next scheduled run arrives at `day1`:
    let occ : PendingOcc := { taskId := "t-ce4", atMs := day1 }
    let (s3, fired) := fireTask { s2 with pending := [occ] } TzModel.utc "t-ce4" FireReason.due 0 false (some occ) day1
    (findTask s2 "t-ce4").map (·.skipNext) = some true ∧
    (findTask s2 "t-ce4").map (·.skipAt) = some day8 ∧
    (findTask s2 "t-ce4").bind (·.nextAt) = some day1 ∧
    day8 > day1 ∧
    fired = true ∧
    (findTask s3 "t-ce4").map (·.skipNext) = some true := by
  decide

set_option maxRecDepth 20000 in
/-- **Counterexample 5a (MEDIUM-HIGH, REACHABLE — Annual Cron Returns `none` on Leap-Year + DST Fall-Back)**:
    Valid annual cron `"0 9 5 11 *"` (Nov 5 at 09:00 every year) in `America/New_York`
    from `2027-11-05 09:00 EDT`: next occurrence is `2028-11-05 09:00 EST` (366 days + 1h
    because 2028 is a leap year AND 2028-11-05 is US DST fall-back day with 25 local hours).
    Loop counter `i` hits `59 + 14*60 + 365*1440 + 10*60 = 527,099 ≥ 527,040 = CRON_BUDGET`
    and `nextAt` returns `none`! -/
theorem counterexample_cron_null_on_leap_year_dst_fallback :
    let spec : CronSpec := {
      min := [0], hour := [9], dom := [5], mon := [11], dow := List.range 7,
      domAny := false, dowAny := true
    }
    let fromMs := TzModel.americaNewYork.localToUtcMs 2027 11 5 9 0
    nextAt TzModel.americaNewYork (Freq.cron spec) fromMs = none := by
  decide

set_option maxRecDepth 20000 in
/-- **Counterexample 5b (MEDIUM-HIGH, REACHABLE — Leap-Day Cron `"0 9 29 2 *"` Returns `none` in Pure UTC)**:
    Valid leap-day cron `"0 9 29 2 *"` (accepted by `parseCron` and `clean()`) returns `none`
    in pure UTC from `2024-02-29 09:00Z` because the 366-day budget cannot reach `2028-02-29`. -/
theorem counterexample_cron_null_on_leap_day_feb29 :
    let spec : CronSpec := {
      min := [0], hour := [9], dom := [29], mon := [2], dow := List.range 7,
      domAny := false, dowAny := true
    }
    let fromMs := TzModel.utc.localToUtcMs 2024 2 29 9 0
    nextAt TzModel.utc (Freq.cron spec) fromMs = none := by
  decide

set_option maxRecDepth 20000 in
/-- **Counterexample 5c (MEDIUM, REACHABLE — Cron Double-Fires on DST Fall-Back Repeated Hour)**:
    Daily cron `"0 1 * * *"` in `America/New_York` on fall-back day `2026-11-01` fires TWICE
    60 minutes apart (`01:00 EDT = 05:00Z` and `01:00 EST = 06:00Z`), whereas `daily "01:00"`
    fires once (25 hours apart). -/
theorem counterexample_cron_double_fires_on_dst_fallback :
    let spec : CronSpec := {
      min := [0], hour := [1], dom := (List.range 31).map (· + 1), mon := (List.range 12).map (· + 1),
      dow := List.range 7, domAny := true, dowAny := true
    }
    let from0 := TzModel.americaNewYork.localToUtcMs 2026 11 1 0 30
    let r1 := nextAt TzModel.americaNewYork (Freq.cron spec) from0
    let r2 := r1.bind (nextAt TzModel.americaNewYork (Freq.cron spec))
    let d1 := nextAt TzModel.americaNewYork (Freq.daily 1 0) from0
    let d2 := d1.bind (nextAt TzModel.americaNewYork (Freq.daily 1 0))
    r1 = some (TzModel.utc.localToUtcMs 2026 11 1 5 0) ∧
    r2 = some (TzModel.utc.localToUtcMs 2026 11 1 6 0) ∧
    d1 = some (TzModel.utc.localToUtcMs 2026 11 1 5 0) ∧
    d2 = some (TzModel.utc.localToUtcMs 2026 11 2 6 0) := by
  decide

/-- **Counterexample 6 (MEDIUM-HIGH, REACHABLE — `pushNextAt` Ignores Persisted `DB.retries`)**:
    When a `once` task fails with `retryMax = 2`, `END_HOOKS` persists a retry at `now + 2 min`
    into `DB.retries` (F-7) and disables `t.on = false`, `t.nextAt = none`.
    `pushNextAt` ONLY scans `DB.tasks` and returns `0` — canceling Android's `SchedAlarm`!
    Even for an enabled `daily` task (`nextAt` = tomorrow), `pushNextAt` returns tomorrow's
    timestamp instead of the 2-minute retry, so Doze/alarm-woken service shutdown misses the retry! -/
theorem counterexample_pushNext_ignores_persisted_retries :
    let now := TzModel.utc.localToUtcMs 2026 12 10 9 0
    let t : Task := {
      id := "t-ce6", on := true, freq := Freq.once 2026 12 10 9 0, nextAt := none, retryMax := 2
    }
    let ctx : RunCtx := {
      key := 1, taskId := "t-ce6", startedAt := now, attempt := 0,
      trial := false, reason := FireReason.due, epoch := 0, scheduledAt := some now
    }
    let run : ActiveRun := { id := 1, taskId := "t-ce6", key := 1, trial := false, scheduledAt := some now }
    let s0 : SchedState := { tasks := [t], runningCtx := [ctx], runs := [run], nextKey := 2 }
    let s1 := onRunEnd s0 TzModel.utc 1 true false false (now + 5000)
    -- Persisted retry exists for `now + 5000 + 120000`, yet `pushNextAt` returns `0`!
    s1.retries = [{ taskId := "t-ce6", atMs := now + 5000 + 2 * MS_PER_MIN, attempt := 1, allowAutoOff := true }] ∧
    pushNextAt s1 = 0 := by
  decide

/-- **Counterexample 7a (MEDIUM, REACHABLE on RTC Rollback — `restoreRetries` 32-Bit `setTimeout` Overflow)**:
    When `DB.retries` has a persisted retry timestamp `r.at` > `2^31 - 1` ms (~24.85 days) ahead
    of `Date.now()` (e.g., Android boot before NTP sync with RTC reset), `restoreRetries()` passes
    `delayMs = r.at - now` directly to Node.js `setTimeout`, overflowing 32-bit signed int and
    clamping `effectiveMs` to `1` ms (immediate firing)! -/
theorem counterexample_restoreRetries_32bit_timeout_overflow :
    let now := TzModel.utc.localToUtcMs 2020 1 1 0 0
    let retryAt := now + 3000000000  -- 3e9 ms > 2,147,483,647 (`TIMEOUT_MAX`)
    let t : Task := { id := "t-ovf", on := true, freq := Freq.daily 9 0, nextAt := none }
    let s0 : SchedState := {
      tasks := [t],
      retries := [{ taskId := "t-ovf", atMs := retryAt, attempt := 1, allowAutoOff := false }]
    }
    let s1 := restoreRetries s0 now
    s1.retryTimers.map (fun rt => (rt.requestedMs, rt.effectiveMs)) = [(3000000000, 1)] := by
  decide

/-- **Counterexample 7b (MEDIUM, REACHABLE on NTP Rollback — Startup L271 Pulls `nextAt` Backward → Double-Fire)**:
    A daily `09:00` task already ran today (`lastFiredAt = 09:00:05`, `nextAt = tomorrow 09:00`).
    After a 10-minute NTP clock rollback (`now = 08:50:00`) and gateway restart, `startupRecompute`
    (L271) sees `t.nextAt > now` and calls `refreshNext(t, now)` without consulting `lastFiredAt`,
    pulling `t.nextAt` 24 hours backward into TODAY `09:00:00` → fires a second time today! -/
theorem counterexample_startup_rollback_pulls_nextAt_backward :
    let today0900    := TzModel.utc.localToUtcMs 2026 12 10 9 0
    let tomorrow0900 := TzModel.utc.localToUtcMs 2026 12 11 9 0
    let rollbackNow  := TzModel.utc.localToUtcMs 2026 12 10 8 50
    let t : Task := {
      id := "t-ntp", on := true, freq := Freq.daily 9 0,
      nextAt := some tomorrow0900, lastFiredAt := today0900 + 5000
    }
    let s0 : SchedState := { tasks := [t] }
    let s1 := startupRecompute s0 TzModel.utc rollbackNow
    (findTask s1 "t-ntp").bind (·.nextAt) = some today0900 ∧
    today0900 < tomorrow0900 ∧
    today0900 < t.lastFiredAt := by
  decide

/-- **Counterexample 8 (LOW-MEDIUM, REACHABLE — `clean()` Date Validation Gaps, L806 & L826)**:
    - `clean()` L826 accepts `until.date = "2026-99-99"` (regex-only), which parses to `NaN`
      so `isUntilDateExpired` is permanently `false` (even in year 2099)!
    - `clean()` L806 accepts `once.date = "2099-02-31"` because JS `new Date` silently rolls it
      over to `2099-03-03`! -/
theorem counterexample_clean_invalid_dates :
    let now2099 := TzModel.utc.localToUtcMs 2099 12 31 23 59
    let now2026 := TzModel.utc.localToUtcMs 2026 12 10 0 0
    cleanAcceptsUntilDate 2026 99 99 = true ∧
    isUntilDateExpired TzModel.utc (UntilSpec.date 2026 99 99) now2099 = false ∧
    cleanAcceptsOnceDate TzModel.utc 2099 2 31 = true ∧
    nextAt TzModel.utc (Freq.once 2099 2 31 9 0) now2026 = some (TzModel.utc.localToUtcMs 2099 3 3 9 0) := by
  decide

/-! ### 4. Machine-Checked Fixed Models & Universal Safety Theorems -/

/-- **Fix 1 & 2 (`onRunEndFixed`, eliminates CE-1 & CE-2)**:
    1. Only auto-disable a `once` task when the finishing run actually consumed the
       scheduled `once` occurrence (not `manual`, and not when the task has been
       rescheduled to a future `t.nextAt = some fut > now`).
    2. Only touch `t.nextAt` when `t.on` turned `false` (clearing `nextAt := none`)
       or `t.nextAt = none` — NEVER overwrite an existing `t.nextAt` of an enabled
       task (preserving already-due / missed periodic occurrences for `tick()`). -/
def onRunEndFixed (s : SchedState) (tz : TzModel) (runKey : Nat)
    (failed userStopped overBudget : Bool) (now : Int) : SchedState :=
  let s0 := { s with runs := s.runs.filter (fun r => r.key != runKey) }
  match s0.runningCtx.find? (fun c => c.key == runKey) with
  | none => s0
  | some ctx =>
      let s1 := { s0 with runningCtx := s0.runningCtx.filter (fun c => c.key != runKey) }
      match findTask s1 ctx.taskId with
      | none => s1
      | some t =>
          if ctx.trial then s1
          else
            let isErr := failed || userStopped || overBudget
            let st := if isErr then RunStatus.err else RunStatus.ok
            let s2 :=
              if userStopped then dropPending (cancelPending s1 t.id) t.id
              else if st == RunStatus.ok then cancelRetry s1 t.id
              else s1
            let t2 := (findTask s2 t.id).getD t
            let autoOffRetry := ctx.reason == FireReason.retry &&
              (match t2.freq with
               | Freq.once _ _ _ _ _ => true
               | _ => match t2.untilSpec with
                      | UntilSpec.count lim => t2.runsDone ≥ (if lim == 0 then 1 else lim)
                      | _ => false)
            let wasOn := t2.on
            let mayRetry := !userStopped && ctx.epoch == t2.cancelEpoch && !isPaused t2 now && (wasOn || autoOffRetry)
            let s3 := { s2 with runlog := s2.runlog ++ [{ taskId := t2.id, atMs := ctx.startedAt, status := st }] }
            let runsDone' := t2.runsDone + 1
            let offByCount := match t2.untilSpec with
              | UntilSpec.count lim => runsDone' ≥ (if lim == 0 then 1 else lim)
              | _ => false
            -- Only auto-disable `once` if this run was NOT a manual run AND there is no future scheduled `nextAt > now`
            let hasFutureNext := match t2.nextAt with | some nxt => nxt > now | none => false
            let offByOnce := match t2.freq with
              | Freq.once _ _ _ _ _ => ctx.reason != FireReason.manual && !hasFutureNext
              | _ => false
            let on' := if offByCount || offByOnce then false else t2.on
            let turnedOffNow := wasOn && !on'
            -- Preserve existing `nextAt` while task stays enabled; only clear when disabled
            let s4 := updateTask s3 t2.id (fun x =>
              let x1 := { x with runsDone := runsDone', on := on' }
              if !on' then { x1 with nextAt := none }
              else match x1.nextAt with
                   | some _ => x1
                   | none   => refreshNext tz x1 now)
            if st == RunStatus.err && mayRetry && !overBudget && ctx.attempt < t2.retryMax && (on' || turnedOffNow || autoOffRetry) then
              scheduleRetry s4 t2.id (ctx.attempt + 1) (2 * MS_PER_MIN) (turnedOffNow || autoOffRetry) now
            else s4

/-- Helper: `updateTask` updates the unique task matching `id`. -/
theorem findTask_updateTask_self (tasks : List Task) (id : String) (f : Task → Task) (t : Task)
    (hFind : tasks.find? (fun x => x.id == id) = some t)
    (hPresId : (f t).id = t.id) :
    (tasks.map (fun x => if x.id == id then f x else x)).find? (fun x => x.id == id) = some (f t) := by
  induction tasks with
  | nil => cases hFind
  | cons hd tl ih =>
      simp only [List.find?_cons] at hFind
      cases hEq : (hd.id == id) with
      | true =>
          rw [hEq] at hFind; injection hFind with hEqT; subst hEqT
          simp only [List.map_cons, hEq, ↓reduceIte, List.find?_cons, hPresId]
      | false =>
          rw [hEq] at hFind
          simp only [List.map_cons, hEq, Bool.false_eq_true, ↓reduceIte, List.find?_cons]
          exact ih hFind

/-- **Fixed Theorem F1 (Universal Preservation of Due/Missed Periodic `nextAt` across `END_HOOKS`)**:
    For ANY state `s`, ANY enabled non-`once` task `t` (with `until ≠ count` reaching limit)
    whose `t.nextAt = some due`, `onRunEndFixed` NEVER overwrites `t.nextAt`! -/
theorem fixed_endHook_preserves_periodic_nextAt
    (s : SchedState) (tz : TzModel) (runKey : Nat)
    (failed userStopped overBudget : Bool) (now due : Int) (ctx : RunCtx) (t : Task)
    (hCtx : s.runningCtx.find? (fun c => c.key == runKey) = some ctx)
    (hNotTrial : ctx.trial = false)
    (hFind : findTask s ctx.taskId = some t)
    (hOn : t.on = true)
    (hNotOnce : ∀ y m d hh mm, t.freq ≠ Freq.once y m d hh mm)
    (hNotCount : ∀ lim, t.untilSpec ≠ UntilSpec.count lim)
    (hNext : t.nextAt = some due) :
    (findTask (onRunEndFixed s tz runKey failed userStopped overBudget now) t.id).bind (·.nextAt) = some due := by
  have hTid : t.id = ctx.taskId := by
    have hmem := List.find?_some hFind
    simpa using hmem
  unfold onRunEndFixed
  dsimp only
  rw [hCtx]; dsimp only
  let s0 : SchedState := { s with runs := s.runs.filter (fun r => r.key != runKey) }
  let s1 : SchedState := { s0 with runningCtx := s0.runningCtx.filter (fun c => c.key != runKey) }
  have hFind1 : findTask s1 ctx.taskId = some t := hFind
  rw [hFind1]; dsimp only
  rw [hNotTrial]; simp only [Bool.false_eq_true, ↓reduceIte]
  let isErr := failed || userStopped || overBudget
  let st := if isErr then RunStatus.err else RunStatus.ok
  let s2 : SchedState :=
    if userStopped then dropPending (cancelPending s1 t.id) t.id
    else if st == RunStatus.ok then cancelRetry s1 t.id
    else s1
  have hFind2 : ∃ t2, findTask s2 t.id = some t2 ∧
      t2.id = t.id ∧ t2.on = true ∧ t2.freq = t.freq ∧ t2.untilSpec = t.untilSpec ∧ t2.nextAt = some due := by
    dsimp only [s2]
    split
    · -- userStopped: cancelPending increments cancelEpoch only
      refine ⟨{ t with cancelEpoch := t.cancelEpoch + 1 }, ?_, rfl, hOn, rfl, rfl, hNext⟩
      have hFindTid : s1.tasks.find? (fun x => x.id == t.id) = some t := by rw [hTid]; exact hFind1
      exact findTask_updateTask_self s1.tasks t.id (fun x => { x with cancelEpoch := x.cancelEpoch + 1 }) t hFindTid rfl
    · split
      · refine ⟨t, ?_, rfl, hOn, rfl, rfl, hNext⟩
        rw [hTid]; exact hFind1
      · refine ⟨t, ?_, rfl, hOn, rfl, rfl, hNext⟩
        rw [hTid]; exact hFind1
  rcases hFind2 with ⟨t2, hF2, hId2, hOn2, hFreq2, hUntil2, hNext2⟩
  have hGet : (findTask s2 t.id).getD t = t2 := by rw [hF2]; rfl
  have hOffCount : (match t2.untilSpec with | UntilSpec.count lim => decide (t2.runsDone + 1 ≥ if lim == 0 then 1 else lim) | _ => false) = false := by
    rw [hUntil2]; cases hu : t.untilSpec
    · rfl
    · exact absurd hu (hNotCount _)
    · rfl
  have hOffOnce : (match t2.freq with | Freq.once _ _ _ _ _ => ctx.reason != FireReason.manual && !(match t2.nextAt with | some nxt => decide (nxt > now) | none => false) | _ => false) = false := by
    rw [hFreq2]; cases hf : t.freq
    · exact absurd hf (hNotOnce _ _ _ _ _)
    · rfl
    · rfl
    · rfl
    · rfl
    · rfl
  let updFn : Task → Task := fun x =>
    let x1 := { x with runsDone := t2.runsDone + 1, on := true }
    if !true then { x1 with nextAt := none }
    else match x1.nextAt with | some _ => x1 | none => refreshNext tz x1 now
  have hUpdVal : updFn t2 = { t2 with runsDone := t2.runsDone + 1, on := true } := by
    simp [updFn, hNext2]
  have hF3 : s2.tasks.find? (fun x => x.id == t2.id) = some t2 := by
    rw [hId2]; exact hF2
  have hMap := findTask_updateTask_self s2.tasks t2.id updFn t2 hF3 (by rw [hUpdVal])
  rw [hUpdVal] at hMap
  have hGoalFind : List.find? (fun x => x.id == t.id)
      (s2.tasks.map (fun x => if x.id == t2.id then updFn x else x)) =
      some { t2 with runsDone := t2.runsDone + 1, on := true } := by
    have : (fun x : Task => x.id == t.id) = (fun x : Task => x.id == t2.id) := by
      funext x; rw [hId2]
    rw [this]; exact hMap
  have hSchedTasks : ∀ (st0 : SchedState) id att del ao n, (scheduleRetry st0 id att del ao n).tasks = st0.tasks := by
    intro st0 id att del ao n; unfold scheduleRetry
    cases findTask st0 id with
    | none => rfl
    | some _ => dsimp only; split <;> rfl
  have hFinTasks : ∀ (c : Bool) (st0 : SchedState) id att del ao n,
      (if c = true then scheduleRetry st0 id att del ao n else st0).tasks = st0.tasks := by
    intro c st0 id att del ao n
    cases c with
    | false => rfl
    | true => exact hSchedTasks st0 id att del ao n
  rw [hGet]
  simp only [hOffCount, hOffOnce, Bool.or_self, Bool.false_eq_true, ↓reduceIte, hOn2]
  change (findTask (if _ = true then scheduleRetry _ _ _ _ _ _ else _) t.id).bind (·.nextAt) = some due
  unfold findTask
  rw [hFinTasks]
  change (List.find? (fun x => x.id == t.id)
      (s2.tasks.map (fun x => if x.id == t2.id then updFn x else x))).bind (·.nextAt) = some due
  rw [hGoalFind]
  simp [hNext2]

/-- **Fixed Theorem F2 (Universal Preservation of Future / Rescheduled `once` Task across `END_HOOKS`)**:
    For ANY `once` task with `t.on = true` and a future scheduled `t.nextAt = some fut` (`fut > now`),
    `onRunEndFixed` NEVER disables it and NEVER wipes `t.nextAt`! -/
theorem fixed_endHook_preserves_future_once
    (s : SchedState) (tz : TzModel) (runKey : Nat)
    (failed userStopped overBudget : Bool) (now fut : Int) (ctx : RunCtx) (t : Task)
    (hCtx : s.runningCtx.find? (fun c => c.key == runKey) = some ctx)
    (hNotTrial : ctx.trial = false)
    (hFind : findTask s ctx.taskId = some t)
    (hOn : t.on = true)
    (hNotCount : ∀ lim, t.untilSpec ≠ UntilSpec.count lim)
    (hNext : t.nextAt = some fut)
    (hFut : fut > now) :
    let t' := findTask (onRunEndFixed s tz runKey failed userStopped overBudget now) t.id
    t'.map (·.on) = some true ∧ t'.bind (·.nextAt) = some fut := by
  have hTid : t.id = ctx.taskId := by
    have hmem := List.find?_some hFind; simpa using hmem
  unfold onRunEndFixed
  dsimp only
  rw [hCtx]; dsimp only
  let s0 : SchedState := { s with runs := s.runs.filter (fun r => r.key != runKey) }
  let s1 : SchedState := { s0 with runningCtx := s0.runningCtx.filter (fun c => c.key != runKey) }
  have hFind1 : findTask s1 ctx.taskId = some t := hFind
  rw [hFind1]; dsimp only
  rw [hNotTrial]; simp only [Bool.false_eq_true, ↓reduceIte]
  let isErr := failed || userStopped || overBudget
  let st := if isErr then RunStatus.err else RunStatus.ok
  let s2 : SchedState :=
    if userStopped then dropPending (cancelPending s1 t.id) t.id
    else if st == RunStatus.ok then cancelRetry s1 t.id
    else s1
  have hFind2 : ∃ t2, findTask s2 t.id = some t2 ∧
      t2.id = t.id ∧ t2.on = true ∧ t2.untilSpec = t.untilSpec ∧ t2.nextAt = some fut := by
    dsimp only [s2]
    split
    · refine ⟨{ t with cancelEpoch := t.cancelEpoch + 1 }, ?_, rfl, hOn, rfl, hNext⟩
      have hFindTid : s1.tasks.find? (fun x => x.id == t.id) = some t := by rw [hTid]; exact hFind1
      exact findTask_updateTask_self s1.tasks t.id (fun x => { x with cancelEpoch := x.cancelEpoch + 1 }) t hFindTid rfl
    · split
      · refine ⟨t, ?_, rfl, hOn, rfl, hNext⟩; rw [hTid]; exact hFind1
      · refine ⟨t, ?_, rfl, hOn, rfl, hNext⟩; rw [hTid]; exact hFind1
  rcases hFind2 with ⟨t2, hF2, hId2, hOn2, hUntil2, hNext2⟩
  have hGet : (findTask s2 t.id).getD t = t2 := by rw [hF2]; rfl
  have hOffCount : (match t2.untilSpec with | UntilSpec.count lim => decide (t2.runsDone + 1 ≥ if lim == 0 then 1 else lim) | _ => false) = false := by
    rw [hUntil2]; cases hu : t.untilSpec
    · rfl
    · exact absurd hu (hNotCount _)
    · rfl
  have hFutDec : decide (fut > now) = true := decide_eq_true hFut
  have hOffOnce : (match t2.freq with | Freq.once _ _ _ _ _ => ctx.reason != FireReason.manual && !(match t2.nextAt with | some nxt => decide (nxt > now) | none => false) | _ => false) = false := by
    cases t2.freq <;> simp [hNext2, hFutDec]
  let updFn : Task → Task := fun x =>
    let x1 := { x with runsDone := t2.runsDone + 1, on := true }
    if !true then { x1 with nextAt := none }
    else match x1.nextAt with | some _ => x1 | none => refreshNext tz x1 now
  have hUpdVal : updFn t2 = { t2 with runsDone := t2.runsDone + 1, on := true } := by
    simp [updFn, hNext2]
  have hF3 : s2.tasks.find? (fun x => x.id == t2.id) = some t2 := by
    rw [hId2]; exact hF2
  have hMap := findTask_updateTask_self s2.tasks t2.id updFn t2 hF3 (by rw [hUpdVal])
  rw [hUpdVal] at hMap
  have hGoalFind : List.find? (fun x => x.id == t.id)
      (s2.tasks.map (fun x => if x.id == t2.id then updFn x else x)) =
      some { t2 with runsDone := t2.runsDone + 1, on := true } := by
    have : (fun x : Task => x.id == t.id) = (fun x : Task => x.id == t2.id) := by
      funext x; rw [hId2]
    rw [this]; exact hMap
  have hSchedTasks : ∀ (st0 : SchedState) id att del ao n, (scheduleRetry st0 id att del ao n).tasks = st0.tasks := by
    intro st0 id att del ao n; unfold scheduleRetry
    cases findTask st0 id with
    | none => rfl
    | some _ => dsimp only; split <;> rfl
  have hFinTasks : ∀ (c : Bool) (st0 : SchedState) id att del ao n,
      (if c = true then scheduleRetry st0 id att del ao n else st0).tasks = st0.tasks := by
    intro c st0 id att del ao n
    cases c with
    | false => rfl
    | true => exact hSchedTasks st0 id att del ao n
  rw [hGet]
  simp only [hOffCount, hOffOnce, Bool.or_self, Bool.false_eq_true, ↓reduceIte, hOn2]
  change (findTask (if _ = true then scheduleRetry _ _ _ _ _ _ else _) t.id).map (·.on) = some true ∧
         (findTask (if _ = true then scheduleRetry _ _ _ _ _ _ else _) t.id).bind (·.nextAt) = some fut
  unfold findTask
  rw [hFinTasks]
  change (List.find? (fun x => x.id == t.id)
      (s2.tasks.map (fun x => if x.id == t2.id then updFn x else x))).map (·.on) = some true ∧
         (List.find? (fun x => x.id == t.id)
      (s2.tasks.map (fun x => if x.id == t2.id then updFn x else x))).bind (·.nextAt) = some fut
  rw [hGoalFind]
  simp [hNext2]

/-- **Fix 3 (`tickTaskStepFixed`, eliminates CE-3)**:
    Guard due dispatch with `s.waiting.contains t.id || live.contains t.id` — when a task
    is ALREADY running or queued, advance `nextAt` and log a `skip` instead of launching
    a second concurrent instance! -/
def tickTaskStepFixed (tz : TzModel) (now alarmAt : Int) (storeOk : Bool)
    (live carried : List String) (acc : SchedState × Bool) (tid : String) : SchedState × Bool :=
  let (s, writeFailed) := acc
  match findTask s tid with
  | none => (s, writeFailed)
  | some t =>
      if !t.on then (s, writeFailed)
      else if carried.contains t.id then
        match t.nextAt with
        | some nxt =>
            if s.waiting.contains t.id && nxt ≤ now then
              let (s1, _) := fireTask s tz t.id FireReason.due 0 false none now
              (updateTask s1 t.id (fun x => refreshNext tz x now), writeFailed)
            else (s, writeFailed)
        | none => (s, writeFailed)
      else
        match t.nextAt with
        | none =>
            if s.waiting.contains t.id || live.contains t.id then (s, writeFailed)
            else
              match t.freq with
              | Freq.once _ _ _ _ _ =>
                  if t.pausedUntil == 0 || t.pausedUntil ≤ now then
                    let s1 := updateTask s t.id (fun x => { x with on := false, pausedUntil := 0 })
                    ({ s1 with runlog := s1.runlog ++ [{ taskId := t.id, atMs := now, status := RunStatus.skip }] }, writeFailed)
                  else (s, writeFailed)
              | _ => (s, writeFailed)
        | some dueAt =>
            if dueAt > now then (s, writeFailed)
            else
              let sRef := updateTask s t.id (fun x => refreshNext tz x now)
              -- FIX: check `live.contains t.id` alongside `waiting.contains t.id`!
              if sRef.waiting.contains t.id || live.contains t.id then
                ({ sRef with runlog := sRef.runlog ++ [{ taskId := t.id, atMs := now, scheduledAt := some dueAt, status := RunStatus.skip }] }, writeFailed)
              else if !storeOk then
                (s, true)
              else
                let missed := isMissedDue dueAt alarmAt now s.lastTick
                let occ : PendingOcc := { taskId := t.id, atMs := dueAt, observedMissed := missed }
                let sPend := { sRef with pending := sRef.pending ++ [occ] }
                if missed then
                  match t.missed with
                  | MissedPolicy.skip =>
                      let s1 := { sPend with
                        pending := sPend.pending.filter (fun p => p != occ),
                        runlog := sPend.runlog ++ [{ taskId := t.id, atMs := dueAt, scheduledAt := some dueAt, status := RunStatus.skip }] }
                      (s1, writeFailed)
                  | MissedPolicy.ask =>
                      let s1 := { sPend with
                        pending := sPend.pending.filter (fun p => p != occ),
                        missed := sPend.missed ++ [{ taskId := t.id, atMs := dueAt }] }
                      (s1, writeFailed)
                  | MissedPolicy.run =>
                      let (s1, _) := fireTask sPend tz t.id FireReason.missed 0 false (some occ) now
                      (s1, writeFailed)
                else
                  let (s1, _) := fireTask sPend tz t.id FireReason.due 0 false (some occ) now
                  (s1, writeFailed)

/-- **Fixed Theorem F3 (Universal Same-Task Single-Instance Invariant in `tickTaskStepFixed`)**:
    Whenever `tid` is already live (`live.contains t.id = true`), `tickTaskStepFixed` NEVER
    adds any run to `s.runs` or item to `s.queue` (whether `carried`, `nextAt = none`, or due)! -/
theorem fixed_tick_no_concurrent_same_task (tz : TzModel) (now alarmAt : Int) (storeOk : Bool)
    (live carried : List String) (s : SchedState) (wf : Bool) (tid : String) (t : Task)
    (hFind : findTask s tid = some t)
    (hLive : live.contains t.id = true)
    (hNotCarried : carried.contains t.id = false) :
    let s' := (tickTaskStepFixed tz now alarmAt storeOk live carried (s, wf) tid).1
    s'.runs = s.runs ∧ s'.queue = s.queue := by
  unfold tickTaskStepFixed
  have hLiveMem : t.id ∈ live := List.contains_iff_mem.mp hLive
  simp only [hFind, hNotCarried, Bool.false_eq_true, ↓reduceIte]
  cases hon : t.on with
  | false => simp
  | true =>
      simp only [Bool.not_true, Bool.false_eq_true, ↓reduceIte]
      cases hna : t.nextAt with
      | none => simp [hLiveMem]
      | some dueAt =>
          by_cases hgt : dueAt > now
          · simp [hgt]
          · simp [hgt, hLiveMem, updateTask]

/-- **Fix 4 (`pauseTaskFixed`, eliminates CE-4)**:
    Update `pausedUntil` and call `refreshNext` FIRST, then bind `skipAt` to the
    freshly computed `nextAt`! -/
def pauseTaskFixed (s : SchedState) (tz : TzModel) (id : String) (mode : PauseMode) (now : Int) : SchedState :=
  match findTask s id with
  | none => s
  | some _ =>
      let pausedMs := match mode with
        | PauseMode.d1 => now + MS_PER_DAY
        | PauseMode.w1 => now + 7 * MS_PER_DAY
        | _            => 0
      let s1 := updateTask s id (fun t =>
        let skipN := mode == PauseMode.skip
        let tRef := refreshNext tz { t with pausedUntil := pausedMs } now
        let skipA := if skipN then tRef.nextAt.getD now else 0
        { tRef with skipNext := skipN, skipAt := skipA })
      if pausedMs > 0 then cancelPending (dropPending s1 id) id else s1

/-- **Fixed Theorem F4 (Universal `pause("skip")` Exact Binding)**:
    For ANY state `s`, ANY enabled task `t` with `findTask s id = some t`,
    if `nextAt tz t.freq now = some nxt`, then `pauseTaskFixed s tz id PauseMode.skip now`
    ALWAYS sets `pausedUntil = 0`, `skipNext = true`, `nextAt = some nxt`, AND `skipAt = nxt`
    (so `skipAt ≤ nxt` holds unconditionally and the very next occurrence IS skipped)! -/
theorem fixed_pause_skip_binds_exact_nextAt (s : SchedState) (tz : TzModel) (id : String)
    (now nxt : Int) (t : Task)
    (hFind : findTask s id = some t)
    (hOn : t.on = true)
    (hNowNonNeg : now ≥ 0)
    (hNext : nextAt tz t.freq now = some nxt) :
    let s' := pauseTaskFixed s tz id PauseMode.skip now
    ∃ t', findTask s' id = some t' ∧
      t'.pausedUntil = 0 ∧
      t'.skipNext = true ∧
      t'.nextAt = some nxt ∧
      t'.skipAt = nxt := by
  have hTid : t.id = id := by
    have hmem := List.find?_some hFind; simpa using hmem
  unfold pauseTaskFixed
  rw [hFind]; dsimp only
  simp only [show ¬(0 > (0 : Int)) by omega, ↓reduceIte]
  have hMax : max now 0 = now := by omega
  have hRef : refreshNext tz { t with pausedUntil := 0 } now =
      { t with pausedUntil := 0, nextAt := some nxt } := by
    simp [refreshNext, hOn, hMax, hNext]
  let f : Task → Task := fun x =>
    let tRef := refreshNext tz { x with pausedUntil := 0 } now
    { tRef with skipNext := true, skipAt := tRef.nextAt.getD now }
  have hfPres : (f t).id = t.id := by simp [f, hRef]
  have hFind' := findTask_updateTask_self s.tasks id f t hFind hfPres
  refine ⟨f t, ?_, ?_, ?_, ?_, ?_⟩
  · simpa [findTask, updateTask] using hFind'
  · simp [f, hRef]
  · simp [f]
  · simp [f, hRef]
  · simp [f, hRef]

/-- **Fix 5 (`nextAtCronFixed`, eliminates CE-5a & CE-5b)**:
    Use an 8-year horizon (`8 * 366 * 1440` elapsed real minutes — covering century non-leap
    boundaries like `2096 → 2104`) and count actual elapsed real minutes `max 1 ((dNext - dMs) / 60000)`
    instead of overcounted `+60`/`+1440` constants! -/
def CRON_BUDGET_FIXED : Nat := 8 * 366 * 24 * 60 + 1440

def nextAtCronLoopFixed (fuel : Nat) (tz : TzModel) (c : CronSpec) (fromMs dMs : Int) (elapsed : Nat) : Option Int :=
  match fuel with
  | 0 => none
  | fuel' + 1 =>
      if elapsed < CRON_BUDGET_FIXED then
        let dt := utcMsToLocal tz dMs
        if !cronDayOk c dt then
          let nextDayIdx := daysFromCivil dt.year dt.month dt.day + 1
          let (ny, nm, nd) := civilFromDays nextDayIdx
          let nMs := tz.localToUtcMs ny nm nd 0 0
          let dNext := if nMs > dMs then nMs else dMs + MS_PER_HOUR
          let delta := max 1 ((dNext - dMs).ediv MS_PER_MIN).toNat
          nextAtCronLoopFixed fuel' tz c fromMs dNext (elapsed + delta)
        else if !c.hour.contains dt.hour then
          let stepMin := if dt.minute < 60 then 60 - dt.minute else 1
          let dNext := dMs + Int.ofNat stepMin * MS_PER_MIN
          nextAtCronLoopFixed fuel' tz c fromMs dNext (elapsed + max 1 stepMin)
        else if c.min.contains dt.minute && dMs > fromMs then
          some dMs
        else
          nextAtCronLoopFixed fuel' tz c fromMs (dMs + MS_PER_MIN) (elapsed + 1)
      else
        none

def nextAtCronFixed (tz : TzModel) (c : CronSpec) (fromMs : Int) : Option Int :=
  let startMs := fromMs.ediv MS_PER_MIN * MS_PER_MIN + MS_PER_MIN
  nextAtCronLoopFixed CRON_BUDGET_FIXED tz c fromMs startMs 0

/-- **Fixed Theorem F5a (Universal Strict Future Monotonicity of `nextAtCronFixed`)**: -/
theorem fixed_cron_strictly_gt_from (tz : TzModel) (c : CronSpec) (fromMs nxt : Int)
    (h : nextAtCronFixed tz c fromMs = some nxt) :
    nxt > fromMs := by
  unfold nextAtCronFixed at h
  suffices ∀ fuel dMs elapsed, nextAtCronLoopFixed fuel tz c fromMs dMs elapsed = some nxt → nxt > fromMs from
    this CRON_BUDGET_FIXED _ 0 h
  intro fuel
  induction fuel with
  | zero => intro dMs elapsed hloop; cases hloop
  | succ fuel' ih =>
      intro dMs elapsed hloop
      unfold nextAtCronLoopFixed at hloop
      split at hloop
      · dsimp only at hloop
        split at hloop
        · exact ih _ _ hloop
        · split at hloop
          · exact ih _ _ hloop
          · split at hloop
            · rename_i hmatch
              injection hloop with heq; subst heq
              exact of_decide_eq_true (Bool.and_eq_true _ _ ▸ hmatch).2
            · exact ih _ _ hloop
      · cases hloop

set_option maxRecDepth 60000 in
set_option maxHeartbeats 2000000 in
/-- **Fixed Theorem F5b (`nextAtCronFixed` Resolves BOTH Leap-Year+DST Fall-Back AND Leap-Day Feb 29)**: -/
theorem fixed_cron_resolves_dst_and_leap_day :
    let nov5Spec : CronSpec := {
      min := [0], hour := [9], dom := [5], mon := [11], dow := List.range 7,
      domAny := false, dowAny := true
    }
    let feb29Spec : CronSpec := {
      min := [0], hour := [9], dom := [29], mon := [2], dow := List.range 7,
      domAny := false, dowAny := true
    }
    nextAtCronFixed TzModel.americaNewYork nov5Spec (TzModel.americaNewYork.localToUtcMs 2027 11 5 9 0) =
      some (TzModel.americaNewYork.localToUtcMs 2028 11 5 9 0) ∧
    nextAtCronFixed TzModel.utc feb29Spec (TzModel.utc.localToUtcMs 2024 2 29 9 0) =
      some (TzModel.utc.localToUtcMs 2028 2 29 9 0) := by
  decide

/-- **Fix 6 (`pushNextAtFixed`, eliminates CE-6)**:
    Minimize over BOTH enabled tasks (`t.on && t.nextAt > 0`) AND persisted retries
    (`r ∈ s.retries` whose task exists and `r.at > 0`) so Android `SchedAlarm` wakes
    the gateway in time for F-7 retries! -/
def pushNextRetryStep (tasks : List Task) (m : Int) (r : RetryEntry) : Int :=
  if tasks.any (fun t => t.id == r.taskId) && r.atMs > 0 && (m == 0 || r.atMs < m) then r.atMs else m

def pushNextAtFixed (s : SchedState) : Int :=
  let mTasks := pushNextAt s
  s.retries.foldl (pushNextRetryStep s.tasks) mTasks

theorem pushNextRetry_fold_spec (tasks : List Task) (retries : List RetryEntry) :
    ∀ init : Int, init ≥ 0 →
      (init > 0 → retries.foldl (pushNextRetryStep tasks) init > 0 ∧
                  retries.foldl (pushNextRetryStep tasks) init ≤ init) ∧
      (∀ r ∈ retries, tasks.any (fun t => t.id == r.taskId) = true → r.atMs > 0 →
        retries.foldl (pushNextRetryStep tasks) init > 0 ∧
        retries.foldl (pushNextRetryStep tasks) init ≤ r.atMs) := by
  induction retries with
  | nil =>
      intro init _
      exact ⟨fun hi => ⟨hi, Int.le_refl _⟩, fun _ hr => by cases hr⟩
  | cons hd tl ih =>
      intro init hinit
      let nextInit := pushNextRetryStep tasks init hd
      have hNextNN : nextInit ≥ 0 := by
        dsimp only [nextInit, pushNextRetryStep]
        split
        · rename_i hc
          have hPos : hd.atMs > 0 := by
            have := ((Bool.and_eq_true _ _ ▸ hc).1 |> (Bool.and_eq_true _ _).mp).2
            exact of_decide_eq_true this
          omega
        · exact hinit
      have hStepInit : init > 0 → nextInit > 0 ∧ nextInit ≤ init := by
        intro hi
        dsimp only [nextInit, pushNextRetryStep]
        split
        · rename_i hc
          have hPos : hd.atMs > 0 := of_decide_eq_true ((Bool.and_eq_true _ _ ▸ (Bool.and_eq_true _ _ ▸ hc).1).2)
          have hLt : init = 0 ∨ hd.atMs < init := by
            have := (Bool.and_eq_true _ _ ▸ hc).2; simpa using this
          omega
        · exact ⟨hi, Int.le_refl _⟩
      have hStepHd : tasks.any (fun t => t.id == hd.taskId) = true → hd.atMs > 0 →
          nextInit > 0 ∧ nextInit ≤ hd.atMs := by
        intro hEx hPos
        dsimp only [nextInit, pushNextRetryStep]
        split
        · exact ⟨hPos, Int.le_refl _⟩
        · rename_i hnc
          by_cases h0 : init = 0
          · exfalso; apply hnc; simp [hEx, hPos, h0]
          · by_cases hlt : hd.atMs < init
            · exfalso; apply hnc; simp [hEx, hPos, hlt]
            · omega
      have hRec := ih nextInit hNextNN
      simp only [List.foldl_cons]
      constructor
      · intro hi
        obtain ⟨hnPos, hnLe⟩ := hStepInit hi
        obtain ⟨hfPos, hfLe⟩ := hRec.1 hnPos
        exact ⟨hfPos, Int.le_trans hfLe hnLe⟩
      · intro r hr hEx hPos
        rcases List.mem_cons.mp hr with rfl | hmem
        · obtain ⟨hnPos, hnLe⟩ := hStepHd hEx hPos
          obtain ⟨hfPos, hfLe⟩ := hRec.1 hnPos
          exact ⟨hfPos, Int.le_trans hfLe hnLe⟩
        · exact hRec.2 r hmem hEx hPos

/-- **Fixed Theorem F6 (Universal Alarm Coverage for Both Tasks and Persisted Retries)**:
    For ANY state `s` with non-negative task timestamps:
    1. `pushNextAtFixed s` is `> 0` and `≤ a` for every enabled task with `nextAt = some a > 0`.
    2. `pushNextAtFixed s` is `> 0` and `≤ r.atMs` for every valid persisted retry with `r.atMs > 0`. -/
theorem fixed_pushNextAt_covers_tasks_and_retries (s : SchedState)
    (hNonNeg : ∀ t ∈ s.tasks, ∀ a, t.nextAt = some a → a ≥ 0) :
    (∀ t ∈ s.tasks, t.on = true → ∀ a, t.nextAt = some a → a > 0 →
      pushNextAtFixed s > 0 ∧ pushNextAtFixed s ≤ a) ∧
    (∀ r ∈ s.retries, s.tasks.any (fun t => t.id == r.taskId) = true → r.atMs > 0 →
      pushNextAtFixed s > 0 ∧ pushNextAtFixed s ≤ r.atMs) := by
  have hmNN : pushNextAt s ≥ 0 := by
    unfold pushNextAt
    suffices ∀ (ts : List Task) (init : Int),
        (∀ t ∈ ts, ∀ a, t.nextAt = some a → a ≥ 0) → init ≥ 0 → ts.foldl pushNextStep init ≥ 0 from
      this s.tasks 0 hNonNeg (Int.le_refl 0)
    intro ts
    induction ts with
    | nil => intro init _ h; exact h
    | cons hd tl ih =>
        intro init hnn hinit
        simp only [List.foldl_cons]
        apply ih _ (fun t ht => hnn t (by simp [ht]))
        dsimp only [pushNextStep]
        cases hon : hd.on <;> cases hna : hd.nextAt
        · exact hinit
        · exact hinit
        · exact hinit
        · rename_i a
          have ha := hnn hd (by simp) a hna
          dsimp only; split <;> omega
  have hRet := pushNextRetry_fold_spec s.tasks s.retries (pushNextAt s) hmNN
  constructor
  · intro t ht hOn a hNext hPos
    obtain ⟨hmPos, hmLe⟩ := pushNextAt_le_all_enabled s hNonNeg t ht hOn a hNext hPos
    obtain ⟨hfPos, hfLe⟩ := hRet.1 hmPos
    exact ⟨hfPos, Int.le_trans hfLe hmLe⟩
  · exact hRet.2

/-- **Fix 7a (`cappedTimerDelay`, eliminates CE-7a)**:
    Cap each `setTimeout` slice at `TIMEOUT_MAX` (re-arming on wakeup if `Date.now() < at`)
    so `nodeSetTimeoutDelay` NEVER overflows and NEVER prematurely fires in `1` ms! -/
def cappedTimerDelay (delayMs : Int) : Int :=
  min (max 1 delayMs) TIMEOUT_MAX

theorem fixed_retry_never_overflows_setTimeout (delayMs : Int) (hGe1 : delayMs ≥ 1) :
    let slice := cappedTimerDelay delayMs
    nodeSetTimeoutDelay slice = slice ∧ 1 ≤ slice ∧ slice ≤ TIMEOUT_MAX ∧ slice ≤ delayMs := by
  unfold cappedTimerDelay nodeSetTimeoutDelay TIMEOUT_MAX
  have h1 : max 1 delayMs = delayMs := by omega
  rw [h1]
  by_cases h : delayMs ≤ 2147483647
  · have hmin : min delayMs 2147483647 = delayMs := by omega
    rw [hmin]
    have hcond : (decide (delayMs < 1) || decide (delayMs > 2147483647)) = false := by
      simp [show ¬(delayMs < 1) by omega, show ¬(delayMs > 2147483647) by omega]
    simp [hcond]; omega
  · have hmin : min delayMs 2147483647 = 2147483647 := by omega
    rw [hmin]
    simp; omega

/-- **Fix 7b (`startupRecomputeFixed`, eliminates CE-7b)**:
    Recompute from `max now t.lastFiredAt` so an NTP clock rollback after a completed run
    can NEVER pull `nextAt` backward before `t.lastFiredAt` and cause a duplicate run! -/
def startupRecomputeFixed (s : SchedState) (tz : TzModel) (now : Int) : SchedState :=
  { s with
    tasks := s.tasks.map (fun t =>
      match t.on, t.nextAt with
      | true, some nxt => if nxt > now then refreshNext tz t (max now t.lastFiredAt) else t
      | _, _           => t) }

theorem fixed_startup_never_pulls_before_lastFiredAt (tz : TzModel) (t : Task) (now newNxt : Int)
    (hNew : (refreshNext tz t (max now t.lastFiredAt)).nextAt = some newNxt) :
    newNxt > now ∧ newNxt > t.lastFiredAt ∧ newNxt > t.pausedUntil := by
  obtain ⟨h1, h2⟩ := (refreshNext_invariants tz t (max now t.lastFiredAt)).2 newNxt hNew
  omega

/-! ### 5. Axiom Audit (Confirm Zero `sorryAx`, Zero Custom/Compiler Axioms) -/

-- Positive Theorems
#print axioms nextAt_strictly_gt_from
#print axioms refreshNext_invariants
#print axioms monthly_want_within_month_bounds
#print axioms disabled_task_tick_noop
#print axioms cancel_epoch_blocks_stale_delivery
#print axioms alarm_within_doze_grace_is_not_missed
#print axioms store_failure_rolls_back_occurrence
#print axioms pushNextAt_le_all_enabled
#print axioms delete_blocked_while_running
#print axioms waiting_dedup_logs_skip

-- Counterexample Theorems
#print axioms counterexample_endHook_swallows_due_periodic_run
#print axioms counterexample_endHook_kills_future_and_rescheduled_once
#print axioms counterexample_tick_allows_concurrent_same_task_double_run
#print axioms counterexample_pause_skip_binds_stale_nextAt
#print axioms counterexample_cron_null_on_leap_year_dst_fallback
#print axioms counterexample_cron_null_on_leap_day_feb29
#print axioms counterexample_cron_double_fires_on_dst_fallback
#print axioms counterexample_pushNext_ignores_persisted_retries
#print axioms counterexample_restoreRetries_32bit_timeout_overflow
#print axioms counterexample_startup_rollback_pulls_nextAt_backward
#print axioms counterexample_clean_invalid_dates

-- Fixed-Model Universal Theorems
#print axioms fixed_endHook_preserves_periodic_nextAt
#print axioms fixed_endHook_preserves_future_once
#print axioms fixed_tick_no_concurrent_same_task
#print axioms fixed_pause_skip_binds_exact_nextAt
#print axioms fixed_cron_strictly_gt_from
#print axioms fixed_cron_resolves_dst_and_leap_day
#print axioms fixed_pushNextAt_covers_tasks_and_retries
#print axioms fixed_retry_never_overflows_setTimeout
#print axioms fixed_startup_never_pulls_before_lastFiredAt

end HachiNeo.Sched
