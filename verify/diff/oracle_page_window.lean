import PageWindowReducer

open HachiNeo.PageWindow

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

def parseInt (s : String) : Int :=
  match s.toInt? with
  | some v => v
  | none   => 0

def parseNat (s : String) : Nat :=
  match s.toNat? with
  | some v => v
  | none   => 0

def parseBool (s : String) : Bool := s == "1"

def parseBlocks (s : String) : List UiBlock :=
  if s == "" || s == "EMPTY" then []
  else
    (s.splitOn ";").filterMap fun item =>
      match item.splitOn "," with
      | [bid, mid] => some ⟨unesc bid, unesc mid⟩
      | _ => none

def parsePages (s : String) : List PageSlice :=
  if s == "" || s == "EMPTY" then []
  else
    (s.splitOn ";").filterMap fun item =>
      match item.splitOn "," with
      | [cur, cnt] => some ⟨unesc cur, parseInt cnt⟩
      | _ => none

def fmtBlocks (bs : List UiBlock) : String :=
  if bs.isEmpty then "EMPTY"
  else String.intercalate ";" (bs.map fun b => esc b.blockId ++ "," ++ esc b.msgId)

def fmtPages (ps : List PageSlice) : String :=
  if ps.isEmpty then "EMPTY"
  else String.intercalate ";" (ps.map fun p => esc p.pageCursor ++ "," ++ toString p.blockCount)

def fmtBool (b : Bool) : String := if b then "1" else "0"

def fmtWindow (w : PagedWindow) : String :=
  String.intercalate "|" [
    fmtBlocks w.blocks,
    fmtPages w.pages,
    esc w.oldestCursor,
    fmtBool w.hasMoreOlder,
    toString w.droppedFromBottom
  ]

def fmtChatState (s : ChatState) : String :=
  String.intercalate "|" [
    fmtBlocks s.blocks,
    fmtPages s.pages,
    esc s.oldestCursor,
    fmtBool s.hasMoreOlder,
    fmtBool s.liveStreaming,
    toString s.blocksSeq,
    toString s.droppedFromBottom,
    esc s.nextCursor,
    fmtBool s.hasMoreNewer
  ]

def evalLine (line : String) : String :=
  let p := line.splitOn "\t"
  match p with
  | ["TRIM_BOT", blks, pgs, oc, hmo, maxP] =>
      let w := trimPagesFromBottom (parseBlocks blks) (parsePages pgs) (unesc oc) (parseBool hmo) (parseInt maxP)
      fmtWindow w
  | ["TRIM_TOP", blks, pgs, oc, hmo, maxP] =>
      let w := trimPagesFromTopFixed (parseBlocks blks) (parsePages pgs) (unesc oc) (parseBool hmo) (parseInt maxP)
      fmtWindow w
  | ["REFRESH", sBlks, sPgs, sOc, sHmo, sLive, sBseq, sDrop, sNext, sHmn,
                pBlks, pCur, pHm, pLiveRun, pNext, pHmn] =>
      let st : ChatState := {
        blocks            := parseBlocks sBlks
        pages             := parsePages sPgs
        oldestCursor      := unesc sOc
        hasMoreOlder      := parseBool sHmo
        liveStreaming     := parseBool sLive
        blocksSeq         := parseNat sBseq
        prependSeq        := 0
        droppedFromBottom := parseNat sDrop
        nextCursor        := unesc sNext
        hasMoreNewer      := parseBool sHmn
      }
      let pg : NativeSessionPage := {
        blocks       := parseBlocks pBlks
        cursor       := unesc pCur
        hasMore      := parseBool pHm
        liveRunId    := unesc pLiveRun
        nextCursor   := unesc pNext
        hasMoreNewer := parseBool pHmn
      }
      fmtChatState (refreshTailPageFixed UI_MAX_CACHED_PAGES st pg)
  | ["APPEND", sBlks, sPgs, sOc, sHmo, sLive, sBseq, sDrop, sNext, sHmn,
               pBlks, pCur, pHm, pLiveRun, pNext, pHmn] =>
      let st : ChatState := {
        blocks            := parseBlocks sBlks
        pages             := parsePages sPgs
        oldestCursor      := unesc sOc
        hasMoreOlder      := parseBool sHmo
        liveStreaming     := parseBool sLive
        blocksSeq         := parseNat sBseq
        prependSeq        := 0
        droppedFromBottom := parseNat sDrop
        nextCursor        := unesc sNext
        hasMoreNewer      := parseBool sHmn
      }
      let pg : NativeSessionPage := {
        blocks       := parseBlocks pBlks
        cursor       := unesc pCur
        hasMore      := parseBool pHm
        liveRunId    := unesc pLiveRun
        nextCursor   := unesc pNext
        hasMoreNewer := parseBool pHmn
      }
      fmtChatState (appendNewerPageFixed UI_MAX_CACHED_PAGES st pg)
  | _ => "ERR_CMD:" ++ line

def main (args : List String) : IO Unit := do
  match args with
  | [inPath, outPath] =>
      let content ← IO.FS.readFile inPath
      let lines := (content.splitOn "\n").filter (fun l => !l.isEmpty)
      let outs := lines.map evalLine
      IO.FS.writeFile outPath (String.intercalate "\n" outs ++ "\n")
  | _ =>
      IO.eprintln "Usage: oracle_page_window.lean <inPath> <outPath>"
      IO.Process.exit 1
