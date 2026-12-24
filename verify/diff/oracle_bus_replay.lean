import BusReplay

open HachiNeo.BusReplay

def parseNat (s : String) : Nat := (s.toNat?).getD 0
def parseBool (s : String) : Bool := s == "1"

def parseEvType (s : String) : EventType :=
  match s with
  | "state"        => .state
  | "perm_mode"    => .permMode
  | "run_start"    => .runStart
  | "run_end"      => .runEnd
  | "delta"        => .delta
  | "tool_use"     => .toolUse
  | "tool_result"  => .toolResult
  | "session_gone" => .sessionGone
  | _              => .other

def parseRawCursor (s : String) : RawCursor :=
  match s.splitOn "." with
  | [b, nStr] =>
      if !b.isEmpty && !nStr.isEmpty && b.toList.all (fun c => ('0' ≤ c && c ≤ '9') || ('a' ≤ c && c ≤ 'z'))
         && nStr.toList.all (fun c => '0' ≤ c && c ≤ '9') then
        some (b, parseNat nStr)
      else none
  | _ => none

/-- Fixed catchup filter: skips `.state` AND global `.permMode` (tag == 1 means global perm_mode). -/
def catchupEntriesFixed (b : BusRing) (since : Option Nat) : List RingEntry :=
  match since with
  | none => []
  | some s =>
      if canResume b (some s) then
        b.ring.filter (fun r => r.seq > s && r.evType != .state && !(r.evType == .permMode && r.payloadTag == 1))
      else []

structure DriverState where
  boot    : String := "boot"
  ring    : BusRing := BusRing.init
  reg     : BusRegistry := { boot := "boot" }
  conn    : FixedConn := {}

def stepCmd (st : DriverState) (line : String) : DriverState × Option String :=
  let p := line.splitOn "\t"
  match p with
  | ["INIT", boot] =>
      ({ boot := boot, ring := BusRing.init, reg := { boot := boot }, conn := {} }, none)
  | ["PUB", evTypeS, byteLenS, isGlobPmS] =>
      let tag := if parseBool isGlobPmS then 1 else 0
      let r' := publishRing prodRingConfig st.ring (parseEvType evTypeS) (parseNat byteLenS) tag
      ({ st with ring := r' }, none)
  | ["PUB_THROW", evTypeS, byteLenS, throwsS] =>
      let r' := publishFixedSafe prodRingConfig st.ring (parseEvType evTypeS) (parseNat byteLenS) (parseBool throwsS)
      ({ st with ring := r' }, some (toString r'.seq))
  | ["REPLAY", lastId] =>
      let since := parseSince st.boot (parseRawCursor lastId)
      let res := canResume st.ring since
      let cu := catchupEntriesFixed st.ring since
      let seqs := if cu.isEmpty then "EMPTY" else String.intercalate "," (cu.map (fun e => toString e.seq))
      (st, some (toString st.ring.seq ++ "|" ++ (if res then "1" else "0") ++ "|" ++ toString cu.length ++ "|" ++ seqs))
  | ["REG_WEB", idS] =>
      let (reg', _cid) := registerWebClient st.reg (parseNat idS)
      let fcid := fixedCid st.boot .web reg'.cidSeq
      ({ st with reg := reg' }, some (toString reg'.clients.length ++ "|" ++ toString reg'.nativeClients.length ++ "|" ++ fcid))
  | ["REG_NATIVE", idS] =>
      let (reg', _cid) := registerNativeClient st.reg (parseNat idS)
      let fcid := fixedCid st.boot .native reg'.cidSeq
      ({ st with reg := reg' }, some (toString reg'.clients.length ++ "|" ++ toString reg'.nativeClients.length ++ "|" ++ fcid))
  | ["DROP_CONN", idS] =>
      let reg' := dropFromRegistry st.reg (parseNat idS)
      ({ st with reg := reg' }, some (toString reg'.clients.length ++ "|" ++ toString reg'.nativeClients.length))
  | ["CONN_RESET", replayingS, queuedModeS] =>
      let q : Option (List Nat) := if parseBool queuedModeS then some [] else none
      let c : FixedConn := { replaying := parseBool replayingS, queue := q }
      ({ st with conn := c }, none)
  | ["CONN_WRITE", bufLenS, writeOkS] =>
      let (c', kept) := fixedBusWrite st.conn (parseNat bufLenS) (parseBool writeOkS)
      ({ st with conn := c' }, some ((if kept then "1" else "0") ++ "|" ++ (if c'.destroyed then "1" else "0") ++ "|" ++ toString c'.writableLen ++ "|" ++ toString (fixedQueuedReported c')))
  | ["CONN_POP"] =>
      let c' := fixedDrainPopBatch st.conn
      ({ st with conn := c' }, some ((if c'.destroyed then "1" else "0") ++ "|" ++ toString c'.writableLen ++ "|" ++ toString (fixedQueuedReported c')))
  | ["CONN_DRAIN1"] =>
      let c' := fixedDrainWriteOne st.conn
      ({ st with conn := c' }, some ((if c'.destroyed then "1" else "0") ++ "|" ++ toString c'.writableLen ++ "|" ++ toString (fixedQueuedReported c')))
  | ["CONN_FLUSH_W", nS] =>
      -- Socket drained n bytes from writableLength
      let n := parseNat nS
      let c' := { st.conn with writableLen := st.conn.writableLen - n }
      ({ st with conn := c' }, none)
  | ["CONN_PING", pongLenS, writeOkS] =>
      if st.conn.destroyed then
        (st, some "0|0|0")
      else
        let (c', kept) := fixedBusWrite st.conn (parseNat pongLenS) (parseBool writeOkS)
        let att := kept && !c'.destroyed
        let out := if att then "1|" ++ toString c'.writableLen ++ "|" ++ toString (fixedQueuedReported c') else "0|0|0"
        ({ st with conn := c' }, some out)
  | ["REENTRANT_ORDER", curSeqS] =>
      let ord := publishFixedClientOrder (parseNat curSeqS)
      (st, some (String.intercalate "," (ord.map toString)))
  | _ => (st, some ("ERR_CMD:" ++ line))

def runLines (st : DriverState) (lines : List String) (acc : List String) : List String :=
  match lines with
  | [] => acc.reverse
  | l :: rest =>
      if l.isEmpty then runLines st rest acc
      else
        let (st', outOpt) := stepCmd st l
        match outOpt with
        | some o => runLines st' rest (o :: acc)
        | none   => runLines st' rest acc

def main (args : List String) : IO Unit := do
  match args with
  | [inPath, outPath] =>
      let content ← IO.FS.readFile inPath
      let lines := content.splitOn "\n"
      let outs := runLines {} lines []
      IO.FS.writeFile outPath (String.intercalate "\n" outs ++ "\n")
  | _ =>
      IO.eprintln "Usage: oracle_bus_replay.lean <inPath> <outPath>"
      IO.Process.exit 1
