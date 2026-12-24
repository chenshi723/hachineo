import PathGuard

open HachiNeo.PathGuard

def parseNat (s : String) : Nat := (s.toNat?).getD 0
def parseBool (s : String) : Bool := s == "1"

def parsePath (s : String) : Path :=
  if s == "/" || s == "" then []
  else (s.splitOn "/").filter (fun seg => !seg.isEmpty)

def parseOptPath (s : String) : Option Path :=
  if s == "NONE" then none else some (parsePath s)

def parseKind (s : String) : FileKind :=
  match s with
  | "dir"     => .dir
  | "reg"     => .reg
  | "symlink" => .symlink
  | _         => .other

def parseStat (s : String) : Option StatInfo :=
  if s == "NONE" then none
  else
    match s.splitOn ":" with
    | [devS, inoS, kindS, nlinkS] =>
        some { id := (parseNat devS, parseNat inoS), kind := parseKind kindS, nlink := parseNat nlinkS }
    | _ => none

def fmtZone : Zone → String
  | .workspace   => "workspace"
  | .privateZone => "private"
  | .publicZone  => "public"

def fmtBool (b : Bool) : String := if b then "true" else "false"

structure PGState where
  entries : List TableEntry := []
  cfg     : GuardConfig := {
    home := ["home"], runtime := none, prefixDir := none, dataDir := none, workspace := ["home", "workspace"]
  }

def stepCmd (st : PGState) (line : String) : PGState × Option String :=
  let p := line.splitOn "\t"
  match p with
  | ["SCENARIO", homeS, rtS, pfxS, dataS, wsS] =>
      let cfg : GuardConfig := {
        home      := parsePath homeS
        runtime   := parseOptPath rtS
        prefixDir := parseOptPath pfxS
        dataDir   := parseOptPath dataS
        workspace := parsePath wsS
      }
      ({ entries := [], cfg := cfg }, none)
  | ["ENTRY", pathS, lstatS, statS, rpS, symTgtS] =>
      match parseStat lstatS with
      | none => (st, none)
      | some lst =>
          let e : TableEntry := {
            path          := parsePath pathS
            lstat         := lst
            stat          := parseStat statS
            realpath      := parseOptPath rpS
            symlinkTarget := parseOptPath symTgtS
          }
          ({ st with entries := e :: st.entries }, none)
  | ["HOLDS", dirS, incWsS] =>
      let fs := TableFS.toFS st.entries
      let dir := parsePath dirS
      let inc := parseBool incWsS
      let f := fmtBool (holdsPrivateFixed fs st.cfg dir inc)
      let c := fmtBool (holdsPrivate fs st.cfg dir inc)
      (st, some (f ++ "@@" ++ c))
  | ["ZONE", pS] =>
      let fs := TableFS.toFS st.entries
      let pt := parsePath pS
      let f := fmtZone (zoneOfFixed fs st.cfg pt)
      let c := fmtZone (zoneOf fs st.cfg pt)
      (st, some (f ++ "@@" ++ c))
  | ["PROTECTED", dirS, allowCustS] =>
      let fs := TableFS.toFS st.entries
      let dir := parsePath dirS
      let ac := parseBool allowCustS
      let f := fmtBool (isProtectedRootFixed fs st.cfg dir ac)
      let c := fmtBool (isProtectedRoot fs st.cfg dir ac)
      (st, some (f ++ "@@" ++ c))
  | ["BRAIN", pS] =>
      let fs := TableFS.toFS st.entries
      let pt := parsePath pS
      let f := fmtBool (isBrainArtifactFixed fs st.cfg pt)
      let c := fmtBool (isBrainArtifact fs st.cfg pt)
      (st, some (f ++ "@@" ++ c))
  | ["EXPORT", pS] =>
      let fs := TableFS.toFS st.entries
      let pt := parsePath pS
      let f := fmtBool (isExportArtifactFixed fs st.cfg pt)
      let c := fmtBool (isExportArtifact fs st.cfg pt)
      (st, some (f ++ "@@" ++ c))
  | ["SAME", aS, bS] =>
      let fs := TableFS.toFS st.entries
      let r := fmtBool (sameFile fs (parsePath aS) (parsePath bS))
      (st, some (r ++ "@@" ++ r))
  | _ => (st, some ("ERR_CMD:" ++ line ++ "@@ERR_CMD:" ++ line))

def runLines (st : PGState) (lines : List String) (acc : List String) : List String :=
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
      IO.eprintln "Usage: oracle_pathguard.lean <inPath> <outPath>"
      IO.Process.exit 1
