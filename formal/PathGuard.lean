/-
  PathGuard.lean
  =============================================================================
  Lean 4 formal model and machine-checked verification of:
    gateway/gw/pathguard.mjs

  Scope & Modeling Notes:
  - Pure Lean 4 core (Init only, zero external dependencies / zero Mathlib).
  - Normalized POSIX absolute paths are modeled as `Path := List String`
    (`[]` represents `"/"`, `["a", "b"]` represents `"/a/b"`), so `dirname`,
    `basename`, `ancestors`, and segment loops are total and structurally exact.
  - Filesystems are modeled with device+inode identity (`DevIno := Nat × Nat`),
    bind mounts (distinct real paths sharing a `DevIno` with `realpath p = some p`),
    file kinds (`.dir | .reg | .symlink | .other`), link counts (`nlink`),
    `lstat`, `stat`, `realpath`, and `symlinkTarget`.
  - Section 0: Abstract POSIX/Android filesystem model, `FS.WellFormed`, and
               a verified finite-table constructor (`TableFS`) so every witness
               filesystem in Section 3 is machine-checked to be POSIX well-formed.
  - Section 1: Exact 1-to-1 model of `gateway/gw/pathguard.mjs` (annotated with
               source line numbers), faithfully preserving all current behaviors.
  - Section 2: Machine-checked POSITIVE security invariants that HOLD today.
  - Section 3: Machine-checked COUNTEREXAMPLE theorems exposing real security
               boundary bugs & defensive gaps on well-formed filesystems.
  - Section 4: Machine-checked FIXED model + universal safety theorems proving
               minimal fixes eliminate every counterexample class for ALL
               well-formed filesystems, configs, and paths.
  - Section 5: Axiom audit (`#print axioms`) verifying zero `sorry` / custom axioms.
-/

namespace HachiNeo.PathGuard

/-! ### 0. Paths, String Predicates, and Abstract POSIX/Android Filesystem Model -/

/-- Normalized absolute POSIX path segments (`[]` = `"/"`). -/
abbrev Path := List String

/-- Device ID + inode number (`s.dev + ":" + s.ino`, `pathguard.mjs` L36). -/
abbrev DevIno := Nat × Nat

inductive FileKind where
  | dir
  | reg
  | symlink
  | other
  deriving Repr, DecidableEq

structure StatInfo where
  id    : DevIno
  kind  : FileKind
  nlink : Nat := 1
  deriving Repr, DecidableEq

/-- Abstract filesystem capturing `lstatSync`, `statSync`, `realpathSync`, and `readlinkSync`.
    `none` models `ENOENT` (or `ELOOP`/`EACCES` failure in `stat`/`realpath`). -/
structure FS where
  lstat         : Path → Option StatInfo
  stat          : Path → Option StatInfo
  realpath      : Path → Option Path
  symlinkTarget : Path → Option Path

/-- Pure kernel-reducible string helpers matching `pathguard.mjs` regexes & checks. -/
def startsWithDot (s : String) : Bool :=
  match s.toList with
  | '.' :: _ => true
  | _        => false

def asciiLowerChar (c : Char) : Char :=
  if 'A' ≤ c && c ≤ 'Z' then Char.ofNat (c.toNat + 32) else c

def asciiLower (s : String) : String :=
  String.ofList (s.toList.map asciiLowerChar)

def isAsciiDigit (c : Char) : Bool := '0' ≤ c && c ≤ '9'

def isAsciiHex (c : Char) : Bool :=
  isAsciiDigit c || ('a' ≤ c && c ≤ 'f') || ('A' ≤ c && c ≤ 'F')

def isDigits (s : String) : Bool :=
  !s.toList.isEmpty && s.toList.all isAsciiDigit

def isVolumeId (s : String) : Bool :=
  match s.toList with
  | [a, b, c, d, '-', e, f, g, h] =>
      isAsciiHex a && isAsciiHex b && isAsciiHex c && isAsciiHex d &&
      isAsciiHex e && isAsciiHex f && isAsciiHex g && isAsciiHex h
  | _ => false

/-- `ancestors(p)` (`pathguard.mjs` L40-L43): deepest (`p`) up to root (`[]`). -/
def ancestorsAux : Path → List Path
  | []          => [[]]
  | seg :: rest => (seg :: rest).reverse :: ancestorsAux rest

def ancestors (p : Path) : List Path :=
  ancestorsAux p.reverse

@[simp] theorem ancestors_nil : ancestors [] = [[]] := rfl

theorem ancestors_append_singleton (p : Path) (seg : String) :
    ancestors (p ++ [seg]) = (p ++ [seg]) :: ancestors p := by
  simp [ancestors, ancestorsAux]

theorem list_snoc_ind {α : Type} {P : List α → Prop}
    (hNil : P []) (hSnoc : ∀ xs x, P xs → P (xs ++ [x])) : ∀ l, P l := by
  intro l
  have h : ∀ (r : List α), P r.reverse := by
    intro r
    induction r with
    | nil => simpa using hNil
    | cons x xs ih => simpa [List.reverse_cons] using hSnoc xs.reverse x ih
  simpa using h l.reverse

theorem ancestors_eq_cons (p : Path) : ∃ rest, ancestors p = p :: rest := by
  cases hr : p.reverse with
  | nil =>
      have hp : p = [] := List.reverse_eq_nil_iff.mp hr
      subst hp; exact ⟨[], rfl⟩
  | cons x xs =>
      have hp : p = (x :: xs).reverse := by
        calc p = p.reverse.reverse := (List.reverse_reverse p).symm
          _ = (x :: xs).reverse := by rw [hr]
      refine ⟨ancestorsAux xs, ?_⟩
      unfold ancestors
      rw [hr, ancestorsAux, ← hp]

theorem self_mem_ancestors (p : Path) : p ∈ ancestors p := by
  rcases ancestors_eq_cons p with ⟨rest, h⟩
  rw [h]
  exact List.Mem.head _

theorem root_mem_ancestors (p : Path) : [] ∈ ancestors p := by
  induction p using list_snoc_ind with
  | hNil => simp [ancestors, ancestorsAux]
  | hSnoc xs x ih =>
      rw [ancestors_append_singleton]
      exact List.Mem.tail _ ih

theorem prefix_mem_ancestors (p q : Path) : p ∈ ancestors (p ++ q) := by
  induction q using list_snoc_ind with
  | hNil => simpa using self_mem_ancestors p
  | hSnoc xs x ih =>
      rw [← List.append_assoc, ancestors_append_singleton]
      exact List.Mem.tail _ ih

theorem mem_ancestors_iff_prefix (a p : Path) :
    a ∈ ancestors p ↔ ∃ suf, a ++ suf = p := by
  induction p using list_snoc_ind with
  | hNil =>
      simp only [ancestors_nil, List.mem_singleton]
      constructor
      · intro h; subst h; exact ⟨[], rfl⟩
      · rintro ⟨suf, h⟩; exact (List.append_eq_nil_iff.mp h).1
  | hSnoc xs x ih =>
      rw [ancestors_append_singleton, List.mem_cons, ih]
      constructor
      · rintro (rfl | ⟨suf, hs⟩)
        · exact ⟨[], by simp⟩
        · exact ⟨suf ++ [x], by simp [← List.append_assoc, hs]⟩
      · rintro ⟨suf, hs⟩
        induction suf using list_snoc_ind with
        | hNil =>
            left; simpa using hs
        | hSnoc s y _ =>
            right
            rw [← List.append_assoc] at hs
            have hEq := List.append_inj_left' hs rfl
            exact ⟨s, hEq⟩

/-- POSIX + Android bind-mount well-formedness axioms for an abstract `FS`.
    Every counterexample witness in Section 3 is machine-checked to satisfy this. -/
structure FS.WellFormed (fs : FS) : Prop where
  root_dir :
    ∃ st, fs.lstat [] = some st ∧ st.kind = .dir ∧ fs.stat [] = some st ∧ fs.realpath [] = some []
  lstat_non_sym_eq_stat :
    ∀ p st, fs.lstat p = some st → st.kind ≠ .symlink → fs.stat p = some st
  stat_iff_realpath :
    ∀ p, (fs.stat p).isSome = (fs.realpath p).isSome
  realpath_spec :
    ∀ p r, fs.realpath p = some r →
      fs.realpath r = some r ∧
      fs.stat p = fs.lstat r ∧
      fs.stat p = fs.stat r ∧
      ∀ a ∈ ancestors r, ∃ st, fs.lstat a = some st ∧ st.kind ≠ .symlink
  parent_dir_of_lstat :
    ∀ p seg st, fs.lstat (p ++ [seg]) = some st →
      ∃ pst, fs.stat p = some pst ∧ pst.kind = .dir
  symlink_target_spec :
    ∀ p st, fs.lstat p = some st → st.kind = .symlink → (fs.symlinkTarget p).isSome = true
  reg_nlink_pos :
    ∀ p st, fs.lstat p = some st → st.kind = .reg → st.nlink ≥ 1

/-- Finite-table builder for concrete POSIX witness filesystems. -/
structure TableEntry where
  path          : Path
  lstat         : StatInfo
  stat          : Option StatInfo
  realpath      : Option Path
  symlinkTarget : Option Path := none
  deriving Repr, DecidableEq

def TableFS.lookup : List TableEntry → Path → Option TableEntry
  | [], _      => none
  | e :: es, p => if e.path == p then some e else TableFS.lookup es p

theorem TableFS.lookup_mem {entries : List TableEntry} {p : Path} {e : TableEntry}
    (h : TableFS.lookup entries p = some e) : e ∈ entries ∧ e.path = p := by
  induction entries with
  | nil => simp [TableFS.lookup] at h
  | cons x xs ih =>
      simp only [TableFS.lookup] at h
      split at h
      · rename_i heq
        injection h with hxe
        subst hxe
        exact ⟨List.Mem.head _, beq_iff_eq.mp heq⟩
      · have ⟨hmem, hp⟩ := ih h
        exact ⟨List.Mem.tail _ hmem, hp⟩

def TableFS.toFS (entries : List TableEntry) : FS where
  lstat         := fun p => (TableFS.lookup entries p).map (·.lstat)
  stat          := fun p => (TableFS.lookup entries p).bind (·.stat)
  realpath      := fun p => (TableFS.lookup entries p).bind (·.realpath)
  symlinkTarget := fun p => (TableFS.lookup entries p).bind (·.symlinkTarget)

def TableFS.entryWF (entries : List TableEntry) (e : TableEntry) : Bool :=
  let fs := TableFS.toFS entries
  let nonSymOk := if e.lstat.kind != .symlink then e.stat == some e.lstat else true
  let statRpOk := e.stat.isSome == e.realpath.isSome
  let rpOk :=
    match e.realpath with
    | none   => true
    | some r =>
        fs.realpath r == some r &&
        e.stat == fs.lstat r &&
        e.stat == fs.stat r &&
        (ancestors r).all fun a =>
          match fs.lstat a with
          | some st => st.kind != .symlink
          | none    => false
  let parentOk :=
    if e.path.isEmpty then true
    else
      match fs.stat e.path.dropLast with
      | some pst => pst.kind == .dir
      | none     => false
  let symOk := if e.lstat.kind == .symlink then e.symlinkTarget.isSome else true
  let nlinkOk := if e.lstat.kind == .reg then decide (e.lstat.nlink ≥ 1) else true
  nonSymOk && statRpOk && rpOk && parentOk && symOk && nlinkOk

def TableFS.checkWF (entries : List TableEntry) : Bool :=
  let rootOk : Bool :=
    match TableFS.lookup entries [] with
    | some e => e.lstat.kind == .dir && e.stat == some e.lstat && e.realpath == some []
    | none   => false
  rootOk && entries.all (TableFS.entryWF entries)

theorem TableFS.wellFormed_of_check (entries : List TableEntry)
    (h : TableFS.checkWF entries = true) : (TableFS.toFS entries).WellFormed := by
  unfold TableFS.checkWF at h
  simp only [Bool.and_eq_true, List.all_eq_true] at h
  rcases h with ⟨hRoot, hAll⟩
  constructor
  · -- root_dir
    cases hL : TableFS.lookup entries [] with
    | none => simp [hL] at hRoot
    | some e =>
        simp only [hL, Bool.and_eq_true, beq_iff_eq] at hRoot
        rcases hRoot with ⟨⟨hk, hs⟩, hrp⟩
        exact ⟨e.lstat, by simp [TableFS.toFS, hL], hk, by simp [TableFS.toFS, hL, hs], by simp [TableFS.toFS, hL, hrp]⟩
  · -- lstat_non_sym_eq_stat
    intro p st hLst hNe
    dsimp only [TableFS.toFS] at hLst ⊢
    rw [Option.map_eq_some_iff] at hLst
    rcases hLst with ⟨e, hLook, rfl⟩
    have ⟨hMem, _⟩ := TableFS.lookup_mem hLook
    have he := hAll e hMem
    unfold TableFS.entryWF at he
    simp only [Bool.and_eq_true] at he
    have hNonSym := he.1.1.1.1.1
    have hNeB : (e.lstat.kind != .symlink) = true := by simp [hNe]
    simp only [hNeB, ↓reduceIte, beq_iff_eq] at hNonSym
    simp [hLook, hNonSym]
  · -- stat_iff_realpath
    intro p
    dsimp only [TableFS.toFS]
    cases hLook : TableFS.lookup entries p with
    | none => rfl
    | some e =>
        have ⟨hMem, _⟩ := TableFS.lookup_mem hLook
        have he := hAll e hMem
        unfold TableFS.entryWF at he
        simp only [Bool.and_eq_true] at he
        have hEq := beq_iff_eq.mp he.1.1.1.1.2
        simp [hEq]
  · -- realpath_spec
    intro p r hRp
    dsimp only [TableFS.toFS] at hRp
    rw [Option.bind_eq_some_iff] at hRp
    rcases hRp with ⟨e, hLook, heRp⟩
    have ⟨hMem, _⟩ := TableFS.lookup_mem hLook
    have he := hAll e hMem
    unfold TableFS.entryWF at he
    simp only [Bool.and_eq_true] at he
    have hRpOk := he.1.1.1.2
    simp only [heRp, Bool.and_eq_true, beq_iff_eq, List.all_eq_true] at hRpOk
    rcases hRpOk with ⟨⟨⟨hIdem, hEqLst⟩, hEqSt⟩, hAnc⟩
    refine ⟨hIdem, by dsimp [TableFS.toFS]; rw [hLook]; exact hEqLst, by dsimp [TableFS.toFS]; rw [hLook]; exact hEqSt, ?_⟩
    intro a ha
    have hA := hAnc a ha
    cases hAL : (TableFS.toFS entries).lstat a with
    | none => simp [hAL] at hA
    | some st =>
        simp only [hAL, bne_iff_ne, ne_eq] at hA
        exact ⟨st, rfl, hA⟩
  · -- parent_dir_of_lstat
    intro p seg st hLst
    dsimp only [TableFS.toFS] at hLst
    rw [Option.map_eq_some_iff] at hLst
    rcases hLst with ⟨e, hLook, _⟩
    have ⟨hMem, hPath⟩ := TableFS.lookup_mem hLook
    have he := hAll e hMem
    unfold TableFS.entryWF at he
    simp only [Bool.and_eq_true] at he
    have hPar := he.1.1.2
    have hNotEmpty : e.path.isEmpty = false := by simp [hPath]
    have hDrop : e.path.dropLast = p := by simp [hPath, List.dropLast_append_of_ne_nil]
    simp only [hNotEmpty, Bool.false_eq_true, ↓reduceIte, hDrop] at hPar
    cases hPs : (TableFS.toFS entries).stat p with
    | none => simp [hPs] at hPar
    | some pst =>
        simp only [hPs, beq_iff_eq] at hPar
        exact ⟨pst, rfl, hPar⟩
  · -- symlink_target_spec
    intro p st hLst hSym
    dsimp only [TableFS.toFS] at hLst ⊢
    rw [Option.map_eq_some_iff] at hLst
    rcases hLst with ⟨e, hLook, rfl⟩
    have ⟨hMem, _⟩ := TableFS.lookup_mem hLook
    have he := hAll e hMem
    unfold TableFS.entryWF at he
    simp only [Bool.and_eq_true] at he
    have hSymOk := he.1.2
    simp only [hSym, beq_self_eq_true, ↓reduceIte] at hSymOk
    simp [hLook, hSymOk]
  · -- reg_nlink_pos
    intro p st hLst hReg
    dsimp only [TableFS.toFS] at hLst
    rw [Option.map_eq_some_iff] at hLst
    rcases hLst with ⟨e, hLook, rfl⟩
    have ⟨hMem, _⟩ := TableFS.lookup_mem hLook
    have he := hAll e hMem
    unfold TableFS.entryWF at he
    simp only [Bool.and_eq_true] at he
    have hNl := he.2
    simp only [hReg, beq_self_eq_true, ↓reduceIte, decide_eq_true_eq] at hNl
    exact hNl

/-! ### 1. Exact 1-to-1 Model of `gateway/gw/pathguard.mjs` -/

/-- Configuration inputs read by `pathguard.mjs` (`CFG`, `PREFIX`, `CCAPP_DATA_DIR`). -/
structure GuardConfig where
  home      : Path
  runtime   : Option Path
  prefixDir : Option Path
  dataDir   : Option Path
  workspace : Path
  deriving Repr, DecidableEq

/-- `dataRoots()` (`pathguard.mjs` L13-L29). -/
def dataRoots (fs : FS) (cfg : GuardConfig) : List Path :=
  let rawOpt : Option Path :=
    match cfg.dataDir with
    | some d => some d
    | none   =>
        match cfg.prefixDir, cfg.runtime with
        | some _, some rt => some rt.dropLast
        | _, _            => none
  match rawOpt with
  | none   => []
  | some d0 =>
      let d := (fs.realpath d0).getD d0
      let aliases : List Path :=
        match d with
        | ["data", "data", pkg] =>
            [["data", "user", "0", pkg], ["data", "user_de", "0", pkg], ["data", "data", pkg]]
        | ["data", "user", u, pkg] =>
            if isDigits u then
              [["data", "user", u, pkg], ["data", "user_de", u, pkg]] ++
              (if u == "0" then [["data", "data", pkg]] else [])
            else []
        | ["data", "user_de", u, pkg] =>
            if isDigits u then
              [["data", "user", u, pkg], ["data", "user_de", u, pkg]] ++
              (if u == "0" then [["data", "data", pkg]] else [])
            else []
        | _ => []
      d :: aliases

/-- `privateRoots()` (`pathguard.mjs` L32-L34). -/
def privateRoots (fs : FS) (cfg : GuardConfig) : List Path :=
  [cfg.home] ++
  (match cfg.runtime with | some r => [r] | none => []) ++
  (match cfg.prefixDir with | some p => [p] | none => []) ++
  dataRoots fs cfg

/-- `idOf(p)` (`pathguard.mjs` L36): uses `fs.statSync(p)`. -/
def idOf (fs : FS) (p : Path) : Option DevIno :=
  (fs.stat p).map (·.id)

/-- `idSet(list)` (`pathguard.mjs` L37). -/
def idSet (fs : FS) (ps : List Path) : List DevIno :=
  ps.filterMap (idOf fs)

/-- `holdsPrivate(dir, { workspace = true })` (`pathguard.mjs` L114-L120).
    NOTE: Faithfully models the bug that it only walks lexical `ancestors(r)`
    without resolving `fs.realpathSync(r)`! -/
def holdsPrivate (fs : FS) (cfg : GuardConfig) (dir : Path) (includeWorkspace : Bool := true) : Bool :=
  match idOf fs dir with
  | none => false
  | some want =>
      let roots := privateRoots fs cfg ++ (if includeWorkspace then [cfg.workspace] else [])
      roots.any fun r => (ancestors r).any fun a => idOf fs a == some want

/-- `workspaceIds(priv)` (`pathguard.mjs` L46-L51). -/
def workspaceIds (fs : FS) (cfg : GuardConfig) (priv : List DevIno) : List DevIno :=
  match idOf fs cfg.workspace with
  | none => []
  | some ws =>
      if priv.contains ws then []
      else if holdsPrivate fs cfg cfg.workspace false then []
      else [ws]

inductive Zone where
  | workspace
  | privateZone
  | publicZone
  deriving Repr, DecidableEq

/-- Inner `check(start)` closure in `zoneOf` (`pathguard.mjs` L65-L73). -/
def checkAncestorsList (fs : FS) (ws priv : List DevIno) : List Path → Zone
  | []        => .publicZone
  | a :: rest =>
      match idOf fs a with
      | none    => checkAncestorsList fs ws priv rest
      | some id =>
          if ws.contains id then .workspace
          else if priv.contains id then .privateZone
          else checkAncestorsList fs ws priv rest

def checkAncestors (fs : FS) (ws priv : List DevIno) (start : Path) : Zone :=
  checkAncestorsList fs ws priv (ancestors start)

/-- Deepest ancestor of `p` where `idOf(a)` succeeds (`pathguard.mjs` L58-L61). -/
def findAnchor (fs : FS) (p : Path) : Option Path :=
  (ancestors p).find? fun a => (idOf fs a).isSome

/-- `zoneOf(p)` (`pathguard.mjs` L55-L82). -/
def zoneOf (fs : FS) (cfg : GuardConfig) (p : Path) : Zone :=
  let priv := idSet fs (privateRoots fs cfg)
  let ws := workspaceIds fs cfg priv
  match findAnchor fs p with
  | none => .publicZone
  | some anchor =>
      let realAnchor := (fs.realpath anchor).getD anchor
      let z := checkAncestors fs ws priv realAnchor
      if z == .privateZone then .privateZone
      else if realAnchor != anchor then
        let z2 := checkAncestors fs ws priv anchor
        if z2 == .privateZone then .privateZone else z
      else z

/-- `isPrivate(p)` (`pathguard.mjs` L110). -/
def isPrivate (fs : FS) (cfg : GuardConfig) (p : Path) : Bool :=
  zoneOf fs cfg p == .privateZone

/-- `sameFile(a, b)` (`pathguard.mjs` L123). -/
def sameFile (fs : FS) (a b : Path) : Bool :=
  match idOf fs a with
  | none   => false
  | some x => idOf fs b == some x

/-- Regex predicates for `isProtectedRoot` (`pathguard.mjs` L85-L87, L99-L103). -/
def sysTopNames : List String :=
  ["bin", "boot", "data", "dev", "etc", "lib", "lib64", "mnt", "odm", "oem",
   "proc", "product", "root", "sbin", "sys", "system", "system_ext", "vendor"]

def matchesSysTop (p : Path) : Bool :=
  match p with
  | []  => true
  | [s] => sysTopNames.contains s
  | _   => false

def matchesSharedRoot (p : Path) : Bool :=
  match p.map asciiLower with
  | ["sdcard"]                     => true
  | ["storage"]                    => true
  | ["storage", "emulated"]        => true
  | ["storage", "emulated", u]     => isDigits u
  | ["storage", "self"]            => true
  | ["storage", "self", "primary"] => true
  | ["storage", vol]               => isVolumeId vol
  | _                              => false

def sharedTopSysNames : List String :=
  ["android", "dcim", "pictures", "download", "downloads", "documents",
   "movies", "music", "podcasts", "alarms", "notifications", "ringtones", "audiobooks"]

def matchesSharedTopSys (p : Path) : Bool :=
  match p.map asciiLower with
  | ["sdcard", sub]                     => sharedTopSysNames.contains sub
  | ["storage", "emulated", u, sub]     => isDigits u && sharedTopSysNames.contains sub
  | ["storage", "self", "primary", sub] => sharedTopSysNames.contains sub
  | ["storage", vol, sub]               => isVolumeId vol && sharedTopSysNames.contains sub
  | _                                   => false

/-- Strict-mode extra checks in `isProtectedRoot` (`pathguard.mjs` L99-L103).
    Note: `cand.split("/").length < 4` in JS corresponds to `cand.length < 3` on segment lists. -/
def matchesStrictSharedOrShallow (p : Path) : Bool :=
  if p.length < 3 then true
  else
    match p with
    | ["sdcard"]                      => true
    | ["sdcard", _]                   => true
    | ["storage", "emulated", u]      => isDigits u
    | ["storage", "emulated", u, _]   => isDigits u
    | ["storage", "self", "primary"]  => true
    | ["storage", "self", "primary", _] => true
    | ["storage", vol]                => isVolumeId vol
    | ["storage", vol, _]             => isVolumeId vol
    | _                               => false

def candProtectedByPattern (cand : Path) (allowCustomSharedSubdir : Bool) : Bool :=
  matchesSysTop cand ||
  matchesSharedRoot cand ||
  matchesSharedTopSys cand ||
  (!allowCustomSharedSubdir && matchesStrictSharedOrShallow cand)

/-- `isProtectedRoot(dir, { allowCustomSharedSubdir = false })` (`pathguard.mjs` L90-L107).
    NOTE: Faithfully models L105 checking ONLY `r` (not `raw`)! -/
def isProtectedRoot (fs : FS) (cfg : GuardConfig) (dir : Path)
    (allowCustomSharedSubdir : Bool := false) : Bool :=
  let raw := dir
  let r := (fs.realpath dir).getD dir
  let cands := if r == raw then [r] else [r, raw]
  if cands.any (fun c => candProtectedByPattern c allowCustomSharedSubdir) then
    true
  else
    holdsPrivate fs cfg r true || isPrivate fs cfg r

/-- Helper matching the ancestor-climb loop shared by `isBrainArtifact` (L141-L147)
    and `isExportArtifact` (L177-L183).
    Returns `some (matchedCur, segsInOrder)` when an ancestor strictly above `real`
    has `idOf fs cur == some targetId`. -/
def climbToIdAux (fs : FS) (targetId : DevIno) (acc : List String) : Path → Option (Path × List String)
  | []          => none
  | seg :: rest =>
      let up := rest.reverse
      let acc' := seg :: acc
      if idOf fs up == some targetId then
        some (up, acc')
      else
        climbToIdAux fs targetId acc' rest

def climbToId (fs : FS) (targetId : DevIno) (real : Path) : Option (Path × List String) :=
  climbToIdAux fs targetId [] real.reverse

def isRealDir (fs : FS) (p : Path) : Bool :=
  match fs.lstat p with
  | some st => st.kind == .dir
  | none    => false

/-- Segment validation in `isBrainArtifact` (`pathguard.mjs` L150-L158). -/
def validBrainSegs (segs : List String) : Bool :=
  if segs.length < 2 then false
  else if !segs.all (fun s => !s.isEmpty && s != "." && s != "..") then false
  else
    match segs with
    | [] => false
    | s0 :: rest =>
        if startsWithDot s0 then false
        else
          let rec checkRest : List String → Bool
            | []      => true
            | [last]  => !startsWithDot last
            | s :: xs =>
                if startsWithDot s && s != ".user_uploaded" then false
                else checkRest xs
          checkRest rest

/-- `isBrainArtifact(real)` (`pathguard.mjs` L127-L160).
    NOTE: Faithfully models the absence of `lstatSync` on `CFG.home`, on any segment
    below `brain/`, and on the leaf file (no symlink/directory/nlink checks!). -/
def isBrainArtifact (fs : FS) (cfg : GuardConfig) (real : Path) : Bool :=
  let geminiDir := cfg.home ++ [".gemini"]
  let agyDir := geminiDir ++ ["antigravity-cli"]
  let brainDir := agyDir ++ ["brain"]
  if !(isRealDir fs geminiDir && isRealDir fs agyDir && isRealDir fs brainDir) then
    false
  else
    match idOf fs brainDir with
    | none => false
    | some brainId =>
        match climbToId fs brainId real with
        | none => false
        | some (_, segs) => validBrainSegs segs

/-- Downward per-segment check in `isExportArtifact` (`pathguard.mjs` L187-L197).
    NOTE: Faithfully models L195 ignoring `ENOENT` (`none => true`)! -/
def checkExportSteps (fs : FS) : Path → List String → Bool
  | _, [] => true
  | step, seg :: rest =>
      if seg.isEmpty || seg == "." || seg == ".." || startsWithDot seg then
        false
      else
        let next := step ++ [seg]
        let ok :=
          match fs.lstat next with
          | some lst => lst.kind != .symlink
          | none     => true   -- Faithful to `if (e.code !== "ENOENT") return false;` (L195)
        ok && checkExportSteps fs next rest

/-- `isExportArtifact(real)` (`pathguard.mjs` L164-L205).
    NOTE: Faithfully models L195 & L202 ignoring `ENOENT` (`none => true`)! -/
def isExportArtifact (fs : FS) (cfg : GuardConfig) (real : Path) : Bool :=
  let exportsDir := cfg.home ++ ["exports"]
  if !(isRealDir fs cfg.home && isRealDir fs exportsDir) then
    false
  else
    match idOf fs exportsDir with
    | none => false
    | some exportsId =>
        match climbToId fs exportsId real with
        | none => false
        | some (_, segs) =>
            match segs with
            | [] => false
            | s0 :: _ =>
                if s0 == "shared" then false
                else if !checkExportSteps fs exportsDir segs then false
                else
                  match fs.lstat real with
                  | none => true   -- Faithful to `if (e.code !== "ENOENT") return false;` (L202)
                  | some lst =>
                      lst.kind != .symlink && lst.kind != .dir && lst.kind == .reg && lst.nlink ≤ 1

/-! ### 2. Machine-Checked POSITIVE Theorems (Invariants That HOLD Today) -/

/-- Helper: when `ws = []`, `checkAncestorsList` can never return `.workspace`. -/
theorem checkAncestorsList_ne_workspace_of_empty (fs : FS) (priv : List DevIno) (ps : List Path) :
    checkAncestorsList fs [] priv ps ≠ .workspace := by
  induction ps with
  | nil => simp [checkAncestorsList]
  | cons a rest ih =>
      unfold checkAncestorsList
      cases idOf fs a with
      | none => exact ih
      | some id =>
          simp only [List.contains_nil, Bool.false_eq_true, ↓reduceIte]
          split
          · decide
          · exact ih

/-- **Positive Theorem 1 (Empty Workspace Exemption Means Never Workspace)**:
    Whenever `workspaceIds = []`, `zoneOf fs cfg p` can NEVER return `.workspace` for any `p`. -/
theorem zoneOf_never_workspace_when_ws_empty
    (fs : FS) (cfg : GuardConfig) (p : Path)
    (hEmpty : workspaceIds fs cfg (idSet fs (privateRoots fs cfg)) = []) :
    zoneOf fs cfg p ≠ .workspace := by
  unfold zoneOf
  dsimp only
  rw [hEmpty]
  cases findAnchor fs p with
  | none => dsimp only; decide
  | some anchor =>
      dsimp only
      have hz := checkAncestorsList_ne_workspace_of_empty fs
        (idSet fs (privateRoots fs cfg)) (ancestors ((fs.realpath anchor).getD anchor))
      split
      · decide
      · split
        · split
          · decide
          · exact hz
        · exact hz

/-- **Positive Theorem 2 (Workspace = Private Root Revokes Exemption)**:
    If `CFG.workspace` resolves to the same `DevIno` as ANY private root
    (`CFG.home`, `CFG.runtime`, `PREFIX`, or any `dataRoots()` alias),
    then `workspaceIds = []` and NO path can ever get `.workspace` exemption. -/
theorem workspaceIds_empty_when_ws_is_private_root
    (fs : FS) (cfg : GuardConfig) (r : Path) (wsId : DevIno)
    (hr : r ∈ privateRoots fs cfg)
    (hWs : idOf fs cfg.workspace = some wsId)
    (hEq : idOf fs r = some wsId) :
    workspaceIds fs cfg (idSet fs (privateRoots fs cfg)) = [] ∧
    ∀ p, zoneOf fs cfg p ≠ .workspace := by
  have hMemPriv : wsId ∈ idSet fs (privateRoots fs cfg) := by
    unfold idSet
    exact List.mem_filterMap.mpr ⟨r, hr, hEq⟩
  have hEmpty : workspaceIds fs cfg (idSet fs (privateRoots fs cfg)) = [] := by
    unfold workspaceIds
    simp [hWs, hMemPriv]
  exact ⟨hEmpty, fun p => zoneOf_never_workspace_when_ws_empty fs cfg p hEmpty⟩

/-- **Positive Theorem 3 (Workspace Lexically Holding Private Root Revokes Exemption)**:
    If `CFG.workspace` shares `DevIno` with any lexical ancestor `a ∈ ancestors r`
    of some private root `r ∈ privateRoots fs cfg` (including bind-mount aliases),
    then `holdsPrivate fs cfg cfg.workspace false = true`, `workspaceIds = []`,
    and NO path can ever receive `.workspace` exemption. -/
theorem workspaceIds_empty_when_ws_lexically_holds_private
    (fs : FS) (cfg : GuardConfig) (r a : Path) (wsId : DevIno)
    (hr : r ∈ privateRoots fs cfg)
    (ha : a ∈ ancestors r)
    (hWs : idOf fs cfg.workspace = some wsId)
    (hEq : idOf fs a = some wsId) :
    holdsPrivate fs cfg cfg.workspace false = true ∧
    workspaceIds fs cfg (idSet fs (privateRoots fs cfg)) = [] ∧
    ∀ p, zoneOf fs cfg p ≠ .workspace := by
  have hHolds : holdsPrivate fs cfg cfg.workspace false = true := by
    unfold holdsPrivate
    simp only [hWs, Bool.false_eq_true, ↓reduceIte, List.append_nil, List.any_eq_true, beq_iff_eq]
    exact ⟨r, hr, a, ha, hEq⟩
  have hEmpty : workspaceIds fs cfg (idSet fs (privateRoots fs cfg)) = [] := by
    unfold workspaceIds
    simp [hWs, hHolds]
  exact ⟨hHolds, hEmpty, fun p => zoneOf_never_workspace_when_ws_empty fs cfg p hEmpty⟩

/-- **Positive Theorem 4 (Bind-Mount Invariance of `holdsPrivate`)**:
    Two paths with the same `DevIno` (e.g. `/data/data/<pkg>/files` and `/data/user/0/<pkg>/files`)
    ALWAYS get the exact same `holdsPrivate` verdict. -/
theorem holdsPrivate_bind_mount_invariant
    (fs : FS) (cfg : GuardConfig) (d1 d2 : Path) (incWs : Bool)
    (hSame : idOf fs d1 = idOf fs d2) :
    holdsPrivate fs cfg d1 incWs = holdsPrivate fs cfg d2 incWs := by
  unfold holdsPrivate
  rw [hSame]

/-- **Positive Theorem 5 (`sameFile` Equivalence Properties)**:
    `sameFile` is symmetric, transitive, and reflexive on existing paths. -/
theorem sameFile_refl (fs : FS) (a : Path) (id : DevIno) (h : idOf fs a = some id) :
    sameFile fs a a = true := by
  unfold sameFile; simp [h]

theorem sameFile_symm (fs : FS) (a b : Path) :
    sameFile fs a b = sameFile fs b a := by
  unfold sameFile
  cases ha : idOf fs a with
  | none => cases hb : idOf fs b <;> rfl
  | some x =>
      cases hb : idOf fs b with
      | none => rfl
      | some y =>
          by_cases hxy : x = y
          · subst hxy; simp
          · have h1 : (some y == some x) = false :=
              beq_eq_false_iff_ne.mpr (fun h => by injection h with h'; exact hxy h'.symm)
            have h2 : (some x == some y) = false :=
              beq_eq_false_iff_ne.mpr (fun h => by injection h with h'; exact hxy h')
            dsimp only
            rw [h1, h2]

theorem sameFile_trans (fs : FS) (a b c : Path)
    (hab : sameFile fs a b = true) (hbc : sameFile fs b c = true) :
    sameFile fs a c = true := by
  unfold sameFile at *
  cases ha : idOf fs a with
  | none => simp [ha] at hab
  | some x =>
      simp only [ha, beq_iff_eq] at hab
      simp only [hab, beq_iff_eq] at hbc
      simp [hbc]

/-- Helper for bind-mount zone equivalence: `checkAncestors` on `m ++ rel` only inspects
    suffixes of `rel` down to `m` once `idOf fs m` hits `priv` (or `ws`). -/
theorem checkAncestors_bind_mount_eq
    (fs : FS) (ws priv : List DevIno) (m1 m2 rel : Path) (mId : DevIno)
    (hRoot1 : idOf fs m1 = some mId)
    (hRoot2 : idOf fs m2 = some mId)
    (hRootHit : ws.contains mId = true ∨ priv.contains mId = true)
    (hMatch : ∀ s, (∃ t, s ++ t = rel) → idOf fs (m1 ++ s) = idOf fs (m2 ++ s)) :
    checkAncestors fs ws priv (m1 ++ rel) = checkAncestors fs ws priv (m2 ++ rel) := by
  induction rel using list_snoc_ind with
  | hNil =>
      simp only [List.append_nil]
      unfold checkAncestors
      rcases ancestors_eq_cons m1 with ⟨rest1, hm1⟩
      rcases ancestors_eq_cons m2 with ⟨rest2, hm2⟩
      rw [hm1, hm2]
      simp only [checkAncestorsList, hRoot1, hRoot2]
      rcases hRootHit with hw | hp
      · simp only [hw, ↓reduceIte]
      · by_cases hw : ws.contains mId = true
        · simp only [hw, ↓reduceIte]
        · simp only [hw, ↓reduceIte, hp]
  | hSnoc xs x ih =>
      have hSub : ∀ s, (∃ t, s ++ t = xs) → idOf fs (m1 ++ s) = idOf fs (m2 ++ s) := by
        intro s ⟨t, ht⟩
        exact hMatch s ⟨t ++ [x], by simp [← List.append_assoc, ht]⟩
      have hCur : idOf fs (m1 ++ (xs ++ [x])) = idOf fs (m2 ++ (xs ++ [x])) :=
        hMatch (xs ++ [x]) ⟨[], by simp⟩
      unfold checkAncestors at *
      rw [← List.append_assoc, ancestors_append_singleton, ← List.append_assoc, ancestors_append_singleton]
      simp only [checkAncestorsList, List.append_assoc]
      rw [hCur]
      cases hid : idOf fs (m2 ++ (xs ++ [x])) with
      | none => exact ih hSub
      | some id =>
          dsimp only
          by_cases hw : ws.contains id = true
          · simp only [hw, ↓reduceIte]
          · by_cases hp : priv.contains id = true
            · simp only [hw, hp, ↓reduceIte]
            · simp only [hw, hp]
              exact ih hSub

/-- **Positive Theorem 6 (Bind-Mount Alias Zone Equivalence)**:
    For any bind-mounted private root pair `m1, m2` (e.g. `/data/user/0/<pkg>` and
    `/data/data/<pkg>`) sharing a `DevIno` `mId ∈ idSet fs (privateRoots fs cfg)`,
    and any existing symlink-free relative subpath `rel` where `m1 ++ s` and `m2 ++ s`
    share `DevIno` for every prefix `s` of `rel`:
    `zoneOf fs cfg (m1 ++ rel) = zoneOf fs cfg (m2 ++ rel)`! -/
theorem bind_mount_alias_same_zone
    (fs : FS) (cfg : GuardConfig) (m1 m2 rel : Path) (mId : DevIno) (leafId : DevIno)
    (hRoot1 : idOf fs m1 = some mId)
    (hRoot2 : idOf fs m2 = some mId)
    (hPriv : mId ∈ idSet fs (privateRoots fs cfg))
    (hLeaf1 : idOf fs (m1 ++ rel) = some leafId)
    (hReal1 : fs.realpath (m1 ++ rel) = some (m1 ++ rel))
    (hReal2 : fs.realpath (m2 ++ rel) = some (m2 ++ rel))
    (hMatch : ∀ s, (∃ t, s ++ t = rel) → idOf fs (m1 ++ s) = idOf fs (m2 ++ s)) :
    zoneOf fs cfg (m1 ++ rel) = zoneOf fs cfg (m2 ++ rel) := by
  have hLeaf2 : idOf fs (m2 ++ rel) = some leafId := by
    rw [← hMatch rel ⟨[], by simp⟩, hLeaf1]
  have hAnc1 : findAnchor fs (m1 ++ rel) = some (m1 ++ rel) := by
    unfold findAnchor
    rcases ancestors_eq_cons (m1 ++ rel) with ⟨rest, h⟩
    rw [h]; simp [hLeaf1]
  have hAnc2 : findAnchor fs (m2 ++ rel) = some (m2 ++ rel) := by
    unfold findAnchor
    rcases ancestors_eq_cons (m2 ++ rel) with ⟨rest, h⟩
    rw [h]; simp [hLeaf2]
  unfold zoneOf
  simp only [hAnc1, hAnc2, hReal1, hReal2, Option.getD_some, bne_self_eq_false,
             Bool.false_eq_true, ↓reduceIte]
  have hChk := checkAncestors_bind_mount_eq fs
    (workspaceIds fs cfg (idSet fs (privateRoots fs cfg)))
    (idSet fs (privateRoots fs cfg)) m1 m2 rel mId hRoot1 hRoot2
    (Or.inr (List.contains_iff_mem.mpr hPriv)) hMatch
  rw [hChk]

theorem checkAncestors_private_root
    (fs : FS) (ws priv : List DevIno) (privRoot rel : Path) (rId : DevIno)
    (hRId : idOf fs privRoot = some rId)
    (hRPriv : priv.contains rId = true)
    (hNoWs : ∀ s id, (∃ t, s ++ t = rel) → idOf fs (privRoot ++ s) = some id →
      ws.contains id = false) :
    checkAncestors fs ws priv (privRoot ++ rel) = .privateZone := by
  induction rel using list_snoc_ind with
  | hNil =>
      simp only [List.append_nil]
      unfold checkAncestors
      rcases ancestors_eq_cons privRoot with ⟨rest, hp⟩
      rw [hp]
      have hNotWs : ws.contains rId = false := hNoWs [] rId ⟨[], rfl⟩ (by simpa using hRId)
      simp only [checkAncestorsList, hRId, hNotWs, Bool.false_eq_true, ↓reduceIte, hRPriv]
  | hSnoc xs x ih =>
      have hSub : ∀ s id, (∃ t, s ++ t = xs) → idOf fs (privRoot ++ s) = some id →
          ws.contains id = false := by
        intro s id ⟨t, ht⟩ hId
        exact hNoWs s id ⟨t ++ [x], by simp [← List.append_assoc, ht]⟩ hId
      unfold checkAncestors at *
      rw [← List.append_assoc, ancestors_append_singleton]
      simp only [checkAncestorsList, List.append_assoc]
      cases hid : idOf fs (privRoot ++ (xs ++ [x])) with
      | none => exact ih hSub
      | some id =>
          have hNotWs : ws.contains id = false := hNoWs (xs ++ [x]) id ⟨[], by simp⟩ hid
          simp only [hNotWs, Bool.false_eq_true, ↓reduceIte]
          by_cases hp : priv.contains id = true
          · simp only [hp, ↓reduceIte]
          · simp only [hp]
            exact ih hSub

/-- **Positive Theorem 7 (Private Root Isolation Without Symlinks)**:
    For any existing symlink-free path `p = privRoot ++ rel` under a private root
    `privRoot ∈ privateRoots fs cfg`, if no prefix `privRoot ++ s` (`s` prefix of `rel`)
    matches `workspaceIds`, then `zoneOf fs cfg p = .privateZone` (`isPrivate = true`). -/
theorem zoneOf_private_isolation_symlink_free
    (fs : FS) (cfg : GuardConfig) (privRoot rel : Path) (rId leafId : DevIno)
    (hPrivRoot : privRoot ∈ privateRoots fs cfg)
    (hRId : idOf fs privRoot = some rId)
    (hLeaf : idOf fs (privRoot ++ rel) = some leafId)
    (hReal : fs.realpath (privRoot ++ rel) = some (privRoot ++ rel))
    (hNoWs : ∀ s id, (∃ t, s ++ t = rel) → idOf fs (privRoot ++ s) = some id →
      (workspaceIds fs cfg (idSet fs (privateRoots fs cfg))).contains id = false) :
    zoneOf fs cfg (privRoot ++ rel) = .privateZone := by
  have hRPriv : (idSet fs (privateRoots fs cfg)).contains rId = true :=
    List.contains_iff_mem.mpr (List.mem_filterMap.mpr ⟨privRoot, hPrivRoot, hRId⟩)
  have hChk : checkAncestors fs (workspaceIds fs cfg (idSet fs (privateRoots fs cfg)))
      (idSet fs (privateRoots fs cfg)) (privRoot ++ rel) = Zone.privateZone :=
    checkAncestors_private_root fs _ _ privRoot rel rId hRId hRPriv hNoWs
  have hAnc : findAnchor fs (privRoot ++ rel) = some (privRoot ++ rel) := by
    unfold findAnchor
    rcases ancestors_eq_cons (privRoot ++ rel) with ⟨rest, h⟩
    rw [h]; simp [hLeaf]
  unfold zoneOf
  dsimp only
  simp only [hAnc, hReal, Option.getD_some]
  rw [hChk]
  rfl

/-- **Positive Theorem 8 (`isBrainArtifact` Prefix Symlink Defense, P3-6)**:
    If `.gemini`, `.gemini/antigravity-cli`, or `.gemini/antigravity-cli/brain`
    is not a real directory (e.g. symlink or missing), `isBrainArtifact` returns `false`
    for ALL paths `real`. -/
theorem isBrainArtifact_rejects_non_dir_prefix
    (fs : FS) (cfg : GuardConfig) (real : Path)
    (hBad : isRealDir fs (cfg.home ++ [".gemini"]) = false ∨
            isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli"]) = false ∨
            isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli", "brain"]) = false) :
    isBrainArtifact fs cfg real = false := by
  unfold isBrainArtifact
  rcases hBad with h | h | h <;> simp [h, List.append_assoc]

/-- **Positive Theorem 9 (`isBrainArtifact` Structural & Hidden-Segment Defense)**:
    `validBrainSegs` rejects:
    (a) top-level files directly under `brain/` (`segs.length < 2`),
    (b) hidden conversation directories (`segs[0]` starting with `"."`, e.g. `.user_uploaded`),
    (c) `.system_generated` or any dot-prefixed segment other than non-leaf `.user_uploaded`. -/
theorem validBrainSegs_rejects_top_level (s : String) :
    validBrainSegs [s] = false := by
  simp [validBrainSegs]

theorem validBrainSegs_rejects_hidden_conv (s0 : String) (rest : List String)
    (hDot : startsWithDot s0 = true) :
    validBrainSegs (s0 :: rest) = false := by
  unfold validBrainSegs
  cases rest with
  | nil => simp
  | cons s1 rs =>
      simp only [List.length_cons]
      split
      · rfl
      · split
        · rfl
        · rfl

theorem validBrainSegs_rejects_leaf_user_uploaded (conv : String) :
    validBrainSegs [conv, ".user_uploaded"] = false := by
  unfold validBrainSegs
  split
  · rfl
  · split
    · rfl
    · simp [startsWithDot, validBrainSegs.checkRest]

theorem validBrainSegs_rejects_sysgen (conv : String) (rest : List String) :
    validBrainSegs (conv :: ".system_generated" :: rest) = false := by
  unfold validBrainSegs
  simp only [List.length_cons]
  split
  · rfl
  · split
    · rfl
    · split
      · rfl
      · cases rest with
        | nil => simp [startsWithDot, validBrainSegs.checkRest]
        | cons r rs => simp [startsWithDot, validBrainSegs.checkRest]

/-- **Positive Theorem 10 (`isExportArtifact` Existing-File Root / Symlink / Hardlink / Dir Defense)**:
    (a) If `CFG.home` or `CFG.home/exports` is not a real directory, `isExportArtifact = false`.
    (b) For ANY existing leaf (`fs.lstat real = some lst`), if `lst` is a symlink, directory,
        non-regular file, or hardlink (`nlink > 1`), then `isExportArtifact fs cfg real = false`. -/
theorem isExportArtifact_rejects_non_dir_roots
    (fs : FS) (cfg : GuardConfig) (real : Path)
    (hBad : isRealDir fs cfg.home = false ∨ isRealDir fs (cfg.home ++ ["exports"]) = false) :
    isExportArtifact fs cfg real = false := by
  unfold isExportArtifact
  rcases hBad with h | h <;> simp [h]

theorem isExportArtifact_rejects_existing_bad_leaf
    (fs : FS) (cfg : GuardConfig) (real : Path) (lst : StatInfo)
    (hLst : fs.lstat real = some lst)
    (hBad : lst.kind = .symlink ∨ lst.kind = .dir ∨ lst.kind ≠ .reg ∨ lst.nlink > 1) :
    isExportArtifact fs cfg real = false := by
  have hLeafFalse :
      (lst.kind != FileKind.symlink && lst.kind != FileKind.dir &&
       lst.kind == FileKind.reg && decide (lst.nlink ≤ 1)) = false := by
    rcases hBad with h1 | h2 | h3 | h4
    · simp [h1]
    · simp [h2]
    · simp [h3]
    · have hle : decide (lst.nlink ≤ 1) = false := by simp [Nat.not_le.mpr h4]
      simp [hle]
  unfold isExportArtifact
  dsimp only
  rw [hLst]
  simp only [hLeafFalse]
  cases h1 : (!(isRealDir fs cfg.home && isRealDir fs (cfg.home ++ ["exports"]))) with
  | true => rfl
  | false =>
      simp only [Bool.false_eq_true, ↓reduceIte]
      cases h2 : idOf fs (cfg.home ++ ["exports"]) with
      | none => rfl
      | some eid =>
          dsimp only
          cases h3 : climbToId fs eid real with
          | none => rfl
          | some p =>
              dsimp only
              cases p.2 with
              | nil => rfl
              | cons s0 rest =>
                  simp only [ite_self]

/-- **Positive Theorem 11 (`isProtectedRoot` Standard Shared & System Roots)**:
    Root `/`, `/sdcard`, `/storage/emulated/0`, `/sdcard/DCIM`, `/storage/emulated/0/Download`
    are ALWAYS protected regardless of `fs`, `cfg`, or `allowCustomSharedSubdir`.
    And when `allowCustomSharedSubdir = false`, any shallow path (`length < 3`) is protected. -/
theorem isProtectedRoot_of_pattern (fs : FS) (cfg : GuardConfig) (p : Path) (allowCustom : Bool)
    (hp : candProtectedByPattern p allowCustom = true) :
    isProtectedRoot fs cfg p allowCustom = true := by
  unfold isProtectedRoot
  dsimp only
  have hAny : ((if ((fs.realpath p).getD p == p) = true then [(fs.realpath p).getD p]
                else [(fs.realpath p).getD p, p]).any
                (fun c => candProtectedByPattern c allowCustom)) = true := by
    split
    · rename_i heq
      rw [beq_iff_eq.mp heq]
      simp [hp]
    · simp [hp]
  rw [hAny]
  rfl

theorem isProtectedRoot_core_roots (fs : FS) (cfg : GuardConfig) (allowCustom : Bool) :
    isProtectedRoot fs cfg [] allowCustom = true ∧
    isProtectedRoot fs cfg ["sdcard"] allowCustom = true ∧
    isProtectedRoot fs cfg ["storage", "emulated", "0"] allowCustom = true ∧
    isProtectedRoot fs cfg ["sdcard", "DCIM"] allowCustom = true ∧
    isProtectedRoot fs cfg ["storage", "emulated", "0", "Download"] allowCustom = true := by
  refine ⟨isProtectedRoot_of_pattern fs cfg _ allowCustom ?_,
          isProtectedRoot_of_pattern fs cfg _ allowCustom ?_,
          isProtectedRoot_of_pattern fs cfg _ allowCustom ?_,
          isProtectedRoot_of_pattern fs cfg _ allowCustom ?_,
          isProtectedRoot_of_pattern fs cfg _ allowCustom ?_⟩ <;>
    (cases allowCustom <;> decide)

theorem isProtectedRoot_shallow_when_strict (fs : FS) (cfg : GuardConfig) (p : Path)
    (hShallow : p.length < 3) :
    isProtectedRoot fs cfg p false = true :=
  isProtectedRoot_of_pattern fs cfg p false (by
    simp [candProtectedByPattern, matchesStrictSharedOrShallow, hShallow])

/-! ### 3. Machine-Checked COUNTEREXAMPLE Theorems (All on `FS.WellFormed` Witnesses) -/

private def dirE (p : Path) (ino : Nat) : TableEntry :=
  let st : StatInfo := ⟨(1, ino), .dir, 2⟩
  ⟨p, st, some st, some p, none⟩

private def regE (p : Path) (ino : Nat) (nlink : Nat := 1) : TableEntry :=
  let st : StatInfo := ⟨(1, ino), .reg, nlink⟩
  ⟨p, st, some st, some p, none⟩

private def symE (p : Path) (symIno : Nat) (target : Path) (targetStat : StatInfo) (realTarget : Path) : TableEntry :=
  ⟨p, ⟨(1, symIno), .symlink, 1⟩, some targetStat, some realTarget, some target⟩

private def dangSymE (p : Path) (symIno : Nat) (target : Path) : TableEntry :=
  ⟨p, ⟨(1, symIno), .symlink, 1⟩, none, none, some target⟩

/-- **Counterexample 1A (HIGH / REACHABLE)**:
    `holdsPrivate` and `isProtectedRoot` MISS the physical parent of a symlinked
    `CFG.workspace` (`home/workspace -> /ext/storage/MyFolder/ParentOfWs/real-ws`)!
    In real HachiNeo gateway routes:
    - `POST /api/file/delete` (`files.mjs` L418) returns HTTP 200 and recursively deletes `real-ws`;
    - `POST /api/file/rename` (`files.mjs` L385) returns HTTP 200 and breaks `CFG.workspace`;
    - `DELETE /api/projects/:id?withDir=1` (`projects.mjs` L463) passes `isProtectedRoot`! -/
def ce1aEntries : List TableEntry :=
  let realWsPath := ["ext", "storage", "MyFolder", "ParentOfWs", "real-ws"]
  let realWsStat : StatInfo := ⟨(1, 25), .dir, 2⟩
  [ dirE [] 1
  , dirE ["app"] 2
  , dirE ["app", "files"] 3
  , dirE ["app", "files", "home"] 4
  , dirE ["app", "files", "runtime"] 5
  , dirE ["ext"] 21
  , dirE ["ext", "storage"] 22
  , dirE ["ext", "storage", "MyFolder"] 23
  , dirE ["ext", "storage", "MyFolder", "ParentOfWs"] 24
  , dirE realWsPath 25
  , symE ["app", "files", "home", "workspace"] 6 realWsPath realWsStat realWsPath
  ]

def ce1aCfg : GuardConfig where
  home      := ["app", "files", "home"]
  runtime   := some ["app", "files", "runtime"]
  prefixDir := none
  dataDir   := some ["app"]
  workspace := ["app", "files", "home", "workspace"]

theorem counterexample_1a_holdsPrivate_misses_symlinked_workspace_parent :
    let fs := TableFS.toFS ce1aEntries
    let realParent := ["ext", "storage", "MyFolder", "ParentOfWs"]
    fs.WellFormed ∧
    fs.realpath ce1aCfg.workspace = some ["ext", "storage", "MyFolder", "ParentOfWs", "real-ws"] ∧
    holdsPrivate fs ce1aCfg realParent true = false ∧
    isProtectedRoot fs ce1aCfg realParent false = false ∧
    isProtectedRoot fs ce1aCfg realParent true = false := by
  refine ⟨TableFS.wellFormed_of_check ce1aEntries (by decide), ?_, ?_, ?_, ?_⟩ <;> decide

/-- **Counterexample 1B (HIGH / REACHABLE)**:
    When a private root (`CFG.runtime = /app/files/runtime-link`) is symlinked to a
    directory physically INSIDE `CFG.workspace` (`/app/files/home/workspace/sub/real-runtime`):
    1. `holdsPrivate(CFG.workspace, { workspace: false })` returns `false`!
    2. `workspaceIds` FAILS to revoke the workspace exemption (`≠ []`)!
    3. `zoneOf(workspace/sub) = .workspace`, `holdsPrivate(workspace/sub) = false`, and
       `isProtectedRoot(workspace/sub, allowCustom=true) = false` — enabling `POST /api/file/delete`
       on `workspace/sub` to recursively wipe `CFG.runtime`! -/
def ce1bEntries : List TableEntry :=
  let realRtPath := ["app", "files", "home", "workspace", "sub", "real-runtime"]
  let realRtStat : StatInfo := ⟨(1, 30), .dir, 2⟩
  [ dirE [] 1
  , dirE ["app"] 2
  , dirE ["app", "files"] 3
  , dirE ["app", "files", "home"] 4
  , dirE ["app", "files", "home", "workspace"] 5
  , dirE ["app", "files", "home", "workspace", "sub"] 6
  , dirE realRtPath 30
  , symE ["app", "files", "runtime-link"] 7 realRtPath realRtStat realRtPath
  ]

def ce1bCfg : GuardConfig where
  home      := ["app", "files", "home"]
  runtime   := some ["app", "files", "runtime-link"]
  prefixDir := none
  dataDir   := some ["app"]
  workspace := ["app", "files", "home", "workspace"]

theorem counterexample_1b_workspaceIds_fails_on_symlinked_private_root_inside_ws :
    let fs := TableFS.toFS ce1bEntries
    let wsSub := ["app", "files", "home", "workspace", "sub"]
    fs.WellFormed ∧
    fs.realpath ["app", "files", "runtime-link"] = some ["app", "files", "home", "workspace", "sub", "real-runtime"] ∧
    holdsPrivate fs ce1bCfg ce1bCfg.workspace false = false ∧
    workspaceIds fs ce1bCfg (idSet fs (privateRoots fs ce1bCfg)) = [(1, 5)] ∧
    zoneOf fs ce1bCfg wsSub = .workspace ∧
    holdsPrivate fs ce1bCfg wsSub true = false ∧
    isProtectedRoot fs ce1bCfg wsSub true = false := by
  refine ⟨TableFS.wellFormed_of_check ce1bEntries (by decide), ?_, ?_, ?_, ?_, ?_, ?_⟩ <;> decide

/-- **Counterexample 2 (MEDIUM / CALLER-MITIGATED in `files.mjs`, DEFENSIVE-GAP in `zoneOf`)**:
    For a symlink inside private `home` pointing DIRECTLY to `CFG.workspace`
    (`home/ws-link -> home/workspace`), `check(anchor)` (`pathguard.mjs` L78) runs `idOf(a)`
    (`statSync`) on the symlink node FIRST, immediately matches `ws`, and returns `.workspace`
    WITHOUT ever inspecting the private parent `home`!
    By stark contrast, sibling symlinks `home/ws-sub-link -> workspace/sub` and
    `home/pub-link -> /pub/a/b/c` BOTH return `.privateZone`. -/
def ce2Entries : List TableEntry :=
  let wsPath := ["app", "files", "home", "workspace"]
  let wsStat : StatInfo := ⟨(1, 5), .dir, 2⟩
  let wsSubPath := ["app", "files", "home", "workspace", "sub"]
  let wsSubStat : StatInfo := ⟨(1, 6), .dir, 2⟩
  let filePath := ["app", "files", "home", "workspace", "sub", "a.txt"]
  let fileStat : StatInfo := ⟨(1, 7), .reg, 1⟩
  let pubPath := ["pub", "a", "b", "c"]
  let pubStat : StatInfo := ⟨(1, 43), .dir, 2⟩
  [ dirE [] 1
  , dirE ["app"] 2
  , dirE ["app", "files"] 3
  , dirE ["app", "files", "home"] 4
  , dirE ["app", "files", "runtime"] 8
  , dirE wsPath 5
  , dirE wsSubPath 6
  , regE filePath 7
  , dirE ["pub"] 40
  , dirE ["pub", "a"] 41
  , dirE ["pub", "a", "b"] 42
  , dirE pubPath 43
  , symE ["app", "files", "home", "ws-link"] 50 wsPath wsStat wsPath
  , ⟨["app", "files", "home", "ws-link", "sub"], wsSubStat, some wsSubStat, some wsSubPath, none⟩
  , ⟨["app", "files", "home", "ws-link", "sub", "a.txt"], fileStat, some fileStat, some filePath, none⟩
  , symE ["app", "files", "home", "ws-sub-link"] 51 wsSubPath wsSubStat wsSubPath
  , symE ["app", "files", "home", "pub-link"] 52 pubPath pubStat pubPath
  ]

def ce2Cfg : GuardConfig where
  home      := ["app", "files", "home"]
  runtime   := some ["app", "files", "runtime"]
  prefixDir := none
  dataDir   := some ["app"]
  workspace := ["app", "files", "home", "workspace"]

theorem counterexample_2_zoneOf_symlink_in_private_to_workspace :
    let fs := TableFS.toFS ce2Entries
    fs.WellFormed ∧
    zoneOf fs ce2Cfg ["app", "files", "home", "ws-link"] = .workspace ∧
    zoneOf fs ce2Cfg ["app", "files", "home", "ws-link", "sub", "a.txt"] = .workspace ∧
    zoneOf fs ce2Cfg ["app", "files", "home", "ws-link", "nonexistent"] = .workspace ∧
    zoneOf fs ce2Cfg ["app", "files", "home", "ws-sub-link"] = .privateZone ∧
    zoneOf fs ce2Cfg ["app", "files", "home", "pub-link"] = .privateZone := by
  refine ⟨TableFS.wellFormed_of_check ce2Entries (by decide), ?_, ?_, ?_, ?_, ?_⟩ <;> decide

/-- **Counterexample 3 (LOW-MEDIUM / CALLER-MITIGATED, DEFENSIVE-GAP in `zoneOf`)**:
    A dangling symlink inside `workspace` pointing into private `home`
    (`workspace/dangling -> home/future-secret`) fails `idOf` (`statSync` throws `ENOENT`),
    so `findAnchor` silently skips the symlink and falls back to the lexical parent `workspace`,
    returning `.workspace` instead of `.privateZone`. -/
def ce3Entries : List TableEntry :=
  [ dirE [] 1
  , dirE ["app"] 2
  , dirE ["app", "files"] 3
  , dirE ["app", "files", "home"] 4
  , dirE ["app", "files", "runtime"] 8
  , dirE ["app", "files", "home", "workspace"] 5
  , dangSymE ["app", "files", "home", "workspace", "dangling"] 60 ["app", "files", "home", "future-secret"]
  ]

theorem counterexample_3_zoneOf_dangling_symlink_to_private :
    let fs := TableFS.toFS ce3Entries
    let dang := ["app", "files", "home", "workspace", "dangling"]
    fs.WellFormed ∧
    fs.symlinkTarget dang = some ["app", "files", "home", "future-secret"] ∧
    zoneOf fs ce2Cfg dang = .workspace ∧
    zoneOf fs ce2Cfg (dang ++ ["a.txt"]) = .workspace := by
  refine ⟨TableFS.wellFormed_of_check ce3Entries (by decide), ?_, ?_, ?_⟩ <;> decide

/-- **Counterexample 4 (MEDIUM / CALLER-MITIGATED by `safeFilePath`, DEFENSIVE-GAP in `isBrainArtifact`)**:
    `isBrainArtifact` (`pathguard.mjs` L127-L160) only calls `lstatSync` on
    `[.gemini, antigravity-cli, brain]` and performs ZERO `lstatSync` / file-type / `nlink`
    checks below `brain/`. It therefore returns `true` for:
    (1) a leaf symlink escaping to `home/secret-token.txt`;
    (2) a path through a symlink directory into `.system_generated/logs/transcript.jsonl`;
    (3) a hardlink (`nlink = 2`) even AFTER `realpathSync`;
    (4) a directory (`scratch`), even AFTER `realpathSync`;
    (5) a completely non-existent path (`ghost.md`). -/
def ce4Entries : List TableEntry :=
  let home := ["app", "files", "home"]
  let brain := home ++ [".gemini", "antigravity-cli", "brain"]
  let conv := brain ++ ["conv-1"]
  let sysGen := conv ++ [".system_generated"]
  let sysLogs := sysGen ++ ["logs"]
  let transcript := sysLogs ++ ["transcript.jsonl"]
  let secret := home ++ ["secret-token.txt"]
  let secretStat : StatInfo := ⟨(1, 90), .reg, 2⟩
  let logsStat : StatInfo := ⟨(1, 82), .dir, 2⟩
  let transStat : StatInfo := ⟨(1, 83), .reg, 1⟩
  [ dirE [] 1
  , dirE ["app"] 2
  , dirE ["app", "files"] 3
  , dirE home 4
  , dirE ["app", "files", "runtime"] 5
  , dirE (home ++ ["workspace"]) 6
  , dirE (home ++ [".gemini"]) 70
  , dirE (home ++ [".gemini", "antigravity-cli"]) 71
  , dirE brain 72
  , dirE conv 73
  , dirE (conv ++ ["scratch"]) 74
  , dirE sysGen 81
  , dirE sysLogs 82
  , regE transcript 83 1
  , regE secret 90 2
  , regE (conv ++ ["hard-to-secret.md"]) 90 2
  , symE (conv ++ ["sym-to-secret.md"]) 91 secret secretStat secret
  , symE (conv ++ ["sym-to-sysgen"]) 92 sysLogs logsStat sysLogs
  , ⟨conv ++ ["sym-to-sysgen", "transcript.jsonl"], transStat, some transStat, some transcript, none⟩
  ]

theorem counterexample_4_isBrainArtifact_accepts_symlink_hardlink_dir_ghost :
    let fs := TableFS.toFS ce4Entries
    let conv := ["app", "files", "home", ".gemini", "antigravity-cli", "brain", "conv-1"]
    fs.WellFormed ∧
    isBrainArtifact fs ce2Cfg (conv ++ ["sym-to-secret.md"]) = true ∧
    isBrainArtifact fs ce2Cfg (conv ++ ["sym-to-sysgen", "transcript.jsonl"]) = true ∧
    isBrainArtifact fs ce2Cfg (conv ++ ["hard-to-secret.md"]) = true ∧
    fs.realpath (conv ++ ["hard-to-secret.md"]) = some (conv ++ ["hard-to-secret.md"]) ∧
    isBrainArtifact fs ce2Cfg (conv ++ ["scratch"]) = true ∧
    isBrainArtifact fs ce2Cfg (conv ++ ["ghost.md"]) = true := by
  refine ⟨TableFS.wellFormed_of_check ce4Entries (by decide), ?_, ?_, ?_, ?_, ?_, ?_⟩ <;> decide

/-- **Counterexample 5A (LOW-MEDIUM / CALLER-MITIGATED, DEFENSIVE-GAP in `isExportArtifact`)**:
    `isExportArtifact` (`pathguard.mjs` L195 & L202) explicitly ignores `ENOENT`,
    causing a read-only allowlist predicate to FAIL OPEN (`true`) on completely
    non-existent paths under `exports/`. -/
def ce5aEntries : List TableEntry :=
  let home := ["app", "files", "home"]
  [ dirE [] 1
  , dirE ["app"] 2
  , dirE ["app", "files"] 3
  , dirE home 4
  , dirE ["app", "files", "runtime"] 5
  , dirE (home ++ ["workspace"]) 6
  , dirE (home ++ ["exports"]) 100
  ]

theorem counterexample_5a_isExportArtifact_enoent_fail_open :
    let fs := TableFS.toFS ce5aEntries
    let ghost1 := ["app", "files", "home", "exports", "ghost.zip"]
    let ghost2 := ["app", "files", "home", "exports", "no-dir", "ghost.csv"]
    fs.WellFormed ∧
    fs.lstat ghost1 = none ∧
    isExportArtifact fs ce2Cfg ghost1 = true ∧
    fs.lstat ghost2 = none ∧
    isExportArtifact fs ce2Cfg ghost2 = true := by
  refine ⟨TableFS.wellFormed_of_check ce5aEntries (by decide), ?_, ?_, ?_, ?_⟩ <;> decide

/-- **Counterexample 5B (DEFENSIVE-GAP in `isExportArtifact` bind-mount sub-mount split-brain)**:
    Because Loop 2 (`pathguard.mjs` L187-L197) walks `lstatSync` along `exportsDir ++ segs`
    (ignoring `ENOENT`!) while Check 3 (L199) only `lstatSync`s the leaf `real`, if an alias
    bind-mount `/alias/exports` (sharing `DevIno` with `exportsDir`) has a divergent intermediate
    symlink `/alias/exports/sub -> home/.ssh` absent under `exportsDir`, Loop 2 sees `ENOENT` on
    `exportsDir/sub` (ignored!) and Leaf Check follows the parent symlink `sub` to see regular
    file `id_rsa` (`nlink = 1`), returning `true`! -/
def ce5bEntries : List TableEntry :=
  let home := ["app", "files", "home"]
  let sshDir := home ++ [".ssh"]
  let sshKey := sshDir ++ ["id_rsa"]
  let sshDirStat : StatInfo := ⟨(1, 110), .dir, 2⟩
  let sshKeyStat : StatInfo := ⟨(1, 111), .reg, 1⟩
  [ dirE [] 1
  , dirE ["app"] 2
  , dirE ["app", "files"] 3
  , dirE home 4
  , dirE ["app", "files", "runtime"] 5
  , dirE (home ++ ["workspace"]) 6
  , dirE (home ++ ["exports"]) 100
  , dirE sshDir 110
  , regE sshKey 111 1
  , dirE ["alias"] 120
  , dirE ["alias", "exports"] 100   -- Bind mount sharing DevIno (1, 100) with home/exports
  , symE ["alias", "exports", "sub"] 121 sshDir sshDirStat sshDir
  , ⟨["alias", "exports", "sub", "id_rsa"], sshKeyStat, some sshKeyStat, some sshKey, none⟩
  ]

theorem counterexample_5b_isExportArtifact_submount_split_brain :
    let fs := TableFS.toFS ce5bEntries
    let viaAlias := ["alias", "exports", "sub", "id_rsa"]
    fs.WellFormed ∧
    idOf fs ["alias", "exports"] = idOf fs ["app", "files", "home", "exports"] ∧
    fs.realpath viaAlias = some ["app", "files", "home", ".ssh", "id_rsa"] ∧
    isExportArtifact fs ce2Cfg viaAlias = true := by
  refine ⟨TableFS.wellFormed_of_check ce5bEntries (by decide), ?_, ?_, ?_⟩ <;> decide

/-- **Counterexample 6 (LOW-MEDIUM / CALLER-MITIGATED, DEFENSIVE-GAP in `isProtectedRoot`)**:
    `isProtectedRoot` L95 checks patterns on BOTH `[r, raw]`, yet L105 checks ONLY
    `holdsPrivate(r) || isPrivate(r)` (omitting `raw`). For a symlink inside private `home`
    pointing to a deep public directory (`home/pub-link -> /pub/a/b/c`), `isPrivate` is `true`,
    yet `isProtectedRoot` returns `false` under BOTH `allowCustomSharedSubdir = false` and `true`! -/
theorem counterexample_6_isProtectedRoot_ignores_raw_private_symlink :
    let fs := TableFS.toFS ce2Entries
    let pubLink := ["app", "files", "home", "pub-link"]
    fs.WellFormed ∧
    isPrivate fs ce2Cfg pubLink = true ∧
    isProtectedRoot fs ce2Cfg pubLink false = false ∧
    isProtectedRoot fs ce2Cfg pubLink true = false := by
  refine ⟨TableFS.wellFormed_of_check ce2Entries (by decide), ?_, ?_, ?_⟩ <;> decide

/-! ### 4. Machine-Checked FIXED Model + Universal Safety Theorems -/

/-- Minimal Fix 1 (`holdsPrivateFixed`):
    For each root `r`, walk BOTH lexical `ancestors r` (preserving bind mounts &
    non-existent-root parents) AND `ancestors realAnc` of `r`'s resolved deepest
    existing anchor (eliminating Counterexamples 1A & 1B). -/
def rootAncestorsFixed (fs : FS) (r : Path) : List Path :=
  let realPart :=
    match findAnchor fs r with
    | some anc =>
        match fs.realpath anc with
        | some realAnc => ancestors realAnc
        | none         => []
    | none => []
  ancestors r ++ realPart

def holdsPrivateFixed (fs : FS) (cfg : GuardConfig) (dir : Path)
    (includeWorkspace : Bool := true) : Bool :=
  match idOf fs dir with
  | none => false
  | some want =>
      let roots := privateRoots fs cfg ++ (if includeWorkspace then [cfg.workspace] else [])
      roots.any fun r => (rootAncestorsFixed fs r).any fun a => idOf fs a == some want

def workspaceIdsFixed (fs : FS) (cfg : GuardConfig) (priv : List DevIno) : List DevIno :=
  match idOf fs cfg.workspace with
  | none => []
  | some ws =>
      if priv.contains ws then []
      else if holdsPrivateFixed fs cfg cfg.workspace false then []
      else [ws]

/-- Minimal Fix 2 (`zoneOfFixed`):
    (a) In the `realAnchor != anchor` pass, skip `ws` matches on symlink entries
        (`lstat.kind == .symlink`) so a symlink inside a private directory pointing
        directly to `workspace` can never skip checking its private parent directory,
        while bind mounts (`lstat.kind != .symlink`) still match `ws` properly.
    (b) During anchor discovery, if the deepest `lstat`-existing ancestor is a dangling
        symlink (`lstat = some (.symlink)` while `stat = none`), follow its `symlinkTarget`
        (bounded fuel) and return `.privateZone` if the target lands in `.privateZone`. -/
def checkAnchorNoSymWsList (fs : FS) (ws priv : List DevIno) : List Path → Zone
  | []        => .publicZone
  | a :: rest =>
      let isSym : Bool :=
        match fs.lstat a with
        | some st => st.kind == .symlink
        | none    => false
      if isSym then
        checkAnchorNoSymWsList fs ws priv rest
      else
        match idOf fs a with
        | none    => checkAnchorNoSymWsList fs ws priv rest
        | some id =>
            if ws.contains id then .workspace
            else if priv.contains id then .privateZone
            else checkAnchorNoSymWsList fs ws priv rest

def checkAnchorNoSymWs (fs : FS) (ws priv : List DevIno) (start : Path) : Zone :=
  checkAnchorNoSymWsList fs ws priv (ancestors start)

def findDanglingSym (fs : FS) (p : Path) : Option Path :=
  let rec go : List Path → Option Path
    | []        => none
    | a :: rest =>
        match fs.lstat a with
        | some st =>
            if st.kind == .symlink && (idOf fs a).isNone then some a
            else if (idOf fs a).isSome then none
            else go rest
        | none => go rest
  go (ancestors p)

def zoneOfFixedFuel (fs : FS) (cfg : GuardConfig) : Nat → Path → Zone
  | 0, _ => .privateZone   -- Fail-closed on symlink depth limit
  | fuel + 1, p =>
      let priv := idSet fs (privateRoots fs cfg)
      let ws := workspaceIdsFixed fs cfg priv
      let danglingPrivate : Bool :=
        match findDanglingSym fs p with
        | none => false
        | some sym =>
            match fs.symlinkTarget sym with
            | none     => true   -- Unreadable dangling symlink: fail-closed
            | some tgt => zoneOfFixedFuel fs cfg fuel tgt == .privateZone
      if danglingPrivate then .privateZone
      else
        match findAnchor fs p with
        | none => .publicZone
        | some anchor =>
            let realAnchor := (fs.realpath anchor).getD anchor
            let z := checkAncestors fs ws priv realAnchor
            if z == .privateZone then .privateZone
            else if realAnchor != anchor then
              let z2 := checkAnchorNoSymWs fs ws priv anchor
              if z2 == .privateZone then .privateZone else z
            else z

def zoneOfFixed (fs : FS) (cfg : GuardConfig) (p : Path) : Zone :=
  zoneOfFixedFuel fs cfg 16 p

def isPrivateFixed (fs : FS) (cfg : GuardConfig) (p : Path) : Bool :=
  zoneOfFixed fs cfg p == .privateZone

/-- Minimal Fix 3 (`isBrainArtifactFixed` & `isExportArtifactFixed`):
    - Check `lstat` on `CFG.home` and prefix directories;
    - Walk EVERY segment along BOTH `baseDir ++ segs` AND `matchedCur ++ segs`,
      FAILING CLOSED on `none` (`ENOENT`), rejecting symlinks, and verifying
      identical `DevIno` at every step (eliminating sub-mount split-brain);
    - Require leaf `lstat real = some lst` with `lst.kind = .reg ∧ lst.nlink = 1`. -/
def checkStrictSteps (fs : FS) : Path → Path → List String → Bool
  | _, _, [] => true
  | stepA, stepB, seg :: rest =>
      let nextA := stepA ++ [seg]
      let nextB := stepB ++ [seg]
      match fs.lstat nextA, fs.lstat nextB with
      | some lstA, some lstB =>
          lstA.kind != .symlink &&
          lstB.kind != .symlink &&
          lstA.id == lstB.id &&
          checkStrictSteps fs nextA nextB rest
      | _, _ => false

def isStrictLeafReg (fs : FS) (p : Path) : Bool :=
  match fs.lstat p with
  | some lst => lst.kind == .reg && lst.nlink == 1
  | none     => false

def isBrainArtifactFixed (fs : FS) (cfg : GuardConfig) (real : Path) : Bool :=
  let geminiDir := cfg.home ++ [".gemini"]
  let agyDir := geminiDir ++ ["antigravity-cli"]
  let brainDir := agyDir ++ ["brain"]
  if !(isRealDir fs cfg.home && isRealDir fs geminiDir && isRealDir fs agyDir && isRealDir fs brainDir) then
    false
  else
    match idOf fs brainDir with
    | none => false
    | some brainId =>
        match climbToId fs brainId real with
        | none => false
        | some (cur, segs) =>
            validBrainSegs segs &&
            checkStrictSteps fs brainDir cur segs &&
            isStrictLeafReg fs real

def validExportSegs (segs : List String) : Bool :=
  match segs with
  | [] => false
  | s0 :: _ =>
      s0 != "shared" &&
      segs.all fun seg => !seg.isEmpty && seg != "." && seg != ".." && !startsWithDot seg

def isExportArtifactFixed (fs : FS) (cfg : GuardConfig) (real : Path) : Bool :=
  let exportsDir := cfg.home ++ ["exports"]
  if !(isRealDir fs cfg.home && isRealDir fs exportsDir) then
    false
  else
    match idOf fs exportsDir with
    | none => false
    | some exportsId =>
        match climbToId fs exportsId real with
        | none => false
        | some (cur, segs) =>
            validExportSegs segs &&
            checkStrictSteps fs exportsDir cur segs &&
            isStrictLeafReg fs real

/-- Minimal Fix 4 (`isProtectedRootFixed`):
    Uses `holdsPrivateFixed` and `isPrivateFixed` on BOTH `r` AND `raw`! -/
def isProtectedRootFixed (fs : FS) (cfg : GuardConfig) (dir : Path)
    (allowCustomSharedSubdir : Bool := false) : Bool :=
  let raw := dir
  let r := (fs.realpath dir).getD dir
  let cands := if r == raw then [r] else [r, raw]
  if cands.any (fun c => candProtectedByPattern c allowCustomSharedSubdir) then
    true
  else
    holdsPrivateFixed fs cfg r true || isPrivateFixed fs cfg r ||
    holdsPrivateFixed fs cfg raw true || isPrivateFixed fs cfg raw

/-! #### Universal Safety Theorems for the Fixed Model -/

/-- **Fixed Theorem A (Universal Real-Ancestor Protection in `holdsPrivateFixed`)**:
    For ANY well-formed filesystem `fs`, ANY config `cfg`, ANY root `r` in
    `privateRoots fs cfg` (or `cfg.workspace` when `incWs = true`), if `fs.realpath r = some realR`,
    and `dir` shares `DevIno` with ANY ancestor `a ∈ ancestors realR` (including physical
    parents of symlinked roots and any bind-mount aliases of those parents), then
    `holdsPrivateFixed fs cfg dir incWs = true`! -/
theorem fixed_holdsPrivate_protects_real_ancestors
    (fs : FS) (hWF : fs.WellFormed) (cfg : GuardConfig)
    (r realR a dir : Path) (want : DevIno) (incWs : Bool)
    (hr : r ∈ privateRoots fs cfg ++ (if incWs then [cfg.workspace] else []))
    (hRp : fs.realpath r = some realR)
    (ha : a ∈ ancestors realR)
    (hDir : idOf fs dir = some want)
    (hEq : idOf fs a = some want) :
    holdsPrivateFixed fs cfg dir incWs = true := by
  have hStatSome : (fs.stat r).isSome = true := by
    rw [hWF.stat_iff_realpath, hRp]; rfl
  have hIdSome : (idOf fs r).isSome = true := by
    unfold idOf
    cases hs : fs.stat r with
    | none => simp [hs] at hStatSome
    | some _ => rfl
  have hAnchor : findAnchor fs r = some r := by
    unfold findAnchor
    rcases ancestors_eq_cons r with ⟨rest, h⟩
    rw [h]; simp [hIdSome]
  unfold holdsPrivateFixed
  simp only [hDir, List.any_eq_true, beq_iff_eq]
  refine ⟨r, hr, a, ?_, hEq⟩
  unfold rootAncestorsFixed
  simp only [hAnchor, hRp, List.mem_append]
  exact Or.inr ha

/-- **Fixed Theorem B (Universal Workspace Exemption Revocation Through Symlinks)**:
    For ANY well-formed filesystem `fs`, ANY config `cfg`, if ANY private root
    `r ∈ privateRoots fs cfg` has `fs.realpath r = some realR` such that `cfg.workspace`
    shares `DevIno` with ANY ancestor `a ∈ ancestors realR`, then `workspaceIdsFixed = []`
    (workspace exemption is unconditionally revoked)! -/
theorem fixed_workspaceIds_revoked_when_private_realpath_inside_ws
    (fs : FS) (hWF : fs.WellFormed) (cfg : GuardConfig)
    (r realR a : Path) (wsId : DevIno)
    (hr : r ∈ privateRoots fs cfg)
    (hRp : fs.realpath r = some realR)
    (ha : a ∈ ancestors realR)
    (hWs : idOf fs cfg.workspace = some wsId)
    (hEq : idOf fs a = some wsId) :
    workspaceIdsFixed fs cfg (idSet fs (privateRoots fs cfg)) = [] := by
  have hHolds : holdsPrivateFixed fs cfg cfg.workspace false = true :=
    fixed_holdsPrivate_protects_real_ancestors fs hWF cfg r realR a cfg.workspace wsId false
      (by simpa using hr) hRp ha hWs hEq
  unfold workspaceIdsFixed
  simp [hWs, hHolds]

/-- **Fixed Theorem C (Symlink Inside Private Parent Never Gains Workspace Exemption)**:
    For ANY filesystem `fs`, ANY config `cfg`, ANY path `p = privParent ++ [sym]`
    where `p` is an existing symlink (`lstat = some (.symlink)` and `stat = some _`)
    resolving to a different path (`realpath p ≠ some p`, e.g., pointing directly to
    `cfg.workspace`), if `privParent` is a real non-symlink private directory
    (`idOf fs privParent ∈ priv`, `∉ ws`), then `zoneOfFixed fs cfg p = .privateZone`! -/
theorem fixed_zoneOf_private_parent_blocks_symlink_to_ws
    (fs : FS) (cfg : GuardConfig) (privParent : Path) (sym : String)
    (symSt parSt : StatInfo) (tId : DevIno) (realTgt : Path)
    (hSymLst : fs.lstat (privParent ++ [sym]) = some symSt)
    (hSymKind : symSt.kind = .symlink)
    (hSymId : idOf fs (privParent ++ [sym]) = some tId)
    (hSymRp : fs.realpath (privParent ++ [sym]) = some realTgt)
    (hDiff : realTgt ≠ privParent ++ [sym])
    (hParLst : fs.lstat privParent = some parSt)
    (hParNotSym : parSt.kind ≠ .symlink)
    (hParId : idOf fs privParent = some parSt.id)
    (hParPriv : parSt.id ∈ idSet fs (privateRoots fs cfg))
    (hParNotWs : (workspaceIdsFixed fs cfg (idSet fs (privateRoots fs cfg))).contains parSt.id = false) :
    zoneOfFixed fs cfg (privParent ++ [sym]) = .privateZone := by
  have hAnc : findAnchor fs (privParent ++ [sym]) = some (privParent ++ [sym]) := by
    unfold findAnchor
    rw [ancestors_append_singleton]
    simp [hSymId]
  have hNotDang : findDanglingSym fs (privParent ++ [sym]) = none := by
    unfold findDanglingSym
    rw [ancestors_append_singleton]
    simp [findDanglingSym.go, hSymLst, hSymKind, hSymId]
  have hParPrivC : (idSet fs (privateRoots fs cfg)).contains parSt.id = true :=
    List.contains_iff_mem.mpr hParPriv
  have hZ2 : checkAnchorNoSymWs fs
      (workspaceIdsFixed fs cfg (idSet fs (privateRoots fs cfg)))
      (idSet fs (privateRoots fs cfg)) (privParent ++ [sym]) = .privateZone := by
    unfold checkAnchorNoSymWs
    rw [ancestors_append_singleton]
    simp only [checkAnchorNoSymWsList, hSymLst, hSymKind, beq_self_eq_true, ↓reduceIte]
    rcases ancestors_eq_cons privParent with ⟨rest, hp⟩
    rw [hp]
    have hNotSymB : (parSt.kind == .symlink) = false := by simp [hParNotSym]
    simp only [checkAnchorNoSymWsList, hParLst, hNotSymB, Bool.false_eq_true, ↓reduceIte,
               hParId, hParNotWs, hParPrivC]
  have hDiffB : (realTgt != privParent ++ [sym]) = true := bne_iff_ne.mpr hDiff
  unfold zoneOfFixed zoneOfFixedFuel
  dsimp only
  rw [hNotDang, hAnc]
  dsimp only
  rw [hSymRp]
  simp only [Option.getD_some, Bool.false_eq_true, ↓reduceIte, hDiffB, hZ2, beq_self_eq_true]
  split <;> rfl

/-- **Fixed Theorem D (Dangling Symlink To Private Target Classified Private)**:
    If `p` directly hits a dangling symlink (`lstat = some (.symlink)`, `stat = none`)
    whose target `tgt` satisfies `zoneOfFixedFuel fs cfg 15 tgt = .privateZone`,
    then `zoneOfFixed fs cfg p = .privateZone`. -/
theorem fixed_zoneOf_dangling_symlink_to_private
    (fs : FS) (cfg : GuardConfig) (p tgt : Path) (symSt : StatInfo)
    (hLst : fs.lstat p = some symSt)
    (hSym : symSt.kind = .symlink)
    (hDang : idOf fs p = none)
    (hTgt : fs.symlinkTarget p = some tgt)
    (hTgtPriv : zoneOfFixedFuel fs cfg 15 tgt = .privateZone) :
    zoneOfFixed fs cfg p = .privateZone := by
  have hFind : findDanglingSym fs p = some p := by
    unfold findDanglingSym
    rcases ancestors_eq_cons p with ⟨rest, hp⟩
    rw [hp]
    simp [findDanglingSym.go, hLst, hSym, hDang]
  unfold zoneOfFixed zoneOfFixedFuel
  simp [hFind, hTgt, hTgtPriv]

/-- Helper: `checkStrictSteps` guarantees every intermediate step along both
    `stepA` and `stepB` exists, is not a symlink, and has identical `DevIno`. -/
theorem checkStrictSteps_spec (fs : FS) (stepA stepB : Path) (segs : List String)
    (h : checkStrictSteps fs stepA stepB segs = true) :
    ∀ pre suf, pre ≠ [] → pre ++ suf = segs →
      ∃ lstA lstB,
        fs.lstat (stepA ++ pre) = some lstA ∧
        fs.lstat (stepB ++ pre) = some lstB ∧
        lstA.kind ≠ .symlink ∧ lstB.kind ≠ .symlink ∧ lstA.id = lstB.id := by
  induction segs generalizing stepA stepB with
  | nil =>
      intro pre suf hne heq
      exfalso; exact hne (List.append_eq_nil_iff.mp heq).1
  | cons seg rest ih =>
      unfold checkStrictSteps at h
      cases hA : fs.lstat (stepA ++ [seg]) with
      | none => simp [hA] at h
      | some lstA =>
          cases hB : fs.lstat (stepB ++ [seg]) with
          | none => simp [hA, hB] at h
          | some lstB =>
              simp only [hA, hB, Bool.and_eq_true, bne_iff_ne, ne_eq, beq_iff_eq] at h
              rcases h with ⟨⟨⟨hNA, hNB⟩, hEqId⟩, hRest⟩
              intro pre suf hne heq
              cases pre with
              | nil => contradiction
              | cons s ps =>
                  injection heq with hs hps
                  subst hs
                  cases ps with
                  | nil =>
                      exact ⟨lstA, lstB, hA, hB, hNA, hNB, hEqId⟩
                  | cons s2 ps2 =>
                      have hRec := ih (stepA ++ [s]) (stepB ++ [s]) hRest (s2 :: ps2) suf
                        (by simp) hps
                      simpa [List.append_assoc] using hRec

/-- **Fixed Theorem E (Universal Soundness of `isBrainArtifactFixed`)**:
    For ANY filesystem `fs`, ANY config `cfg`, ANY path `real`:
    if `isBrainArtifactFixed fs cfg real = true`, then:
    1. `real` exists (`fs.lstat real = some lst`) — ZERO `ENOENT` fail-open;
    2. `lst.kind = .reg` — NEVER a symlink, directory, FIFO, or device;
    3. `lst.nlink = 1` — NEVER a hardlink (`nlink > 1`);
    4. Every prefix directory (`home`, `.gemini`, `antigravity-cli`, `brain`) is a real dir;
    5. Every segment below `brain/` along BOTH `brainDir ++ segs` and `cur ++ segs`
       exists, is NOT a symlink, and has identical `DevIno`! -/
theorem fixed_isBrainArtifact_soundness
    (fs : FS) (cfg : GuardConfig) (real : Path)
    (h : isBrainArtifactFixed fs cfg real = true) :
    isRealDir fs cfg.home = true ∧
    isRealDir fs (cfg.home ++ [".gemini"]) = true ∧
    isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli"]) = true ∧
    isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli", "brain"]) = true ∧
    (∃ lst, fs.lstat real = some lst ∧ lst.kind = .reg ∧ lst.nlink = 1) ∧
    (∃ brainId cur segs,
      idOf fs (cfg.home ++ [".gemini", "antigravity-cli", "brain"]) = some brainId ∧
      climbToId fs brainId real = some (cur, segs) ∧
      validBrainSegs segs = true ∧
      ∀ pre suf, pre ≠ [] → pre ++ suf = segs →
        ∃ lstA lstB,
          fs.lstat (cfg.home ++ [".gemini", "antigravity-cli", "brain"] ++ pre) = some lstA ∧
          fs.lstat (cur ++ pre) = some lstB ∧
          lstA.kind ≠ .symlink ∧ lstB.kind ≠ .symlink ∧ lstA.id = lstB.id) := by
  unfold isBrainArtifactFixed at h
  dsimp only at h
  simp only [List.append_assoc, List.cons_append, List.nil_append] at h
  split at h
  · simp at h
  · rename_i hDirs
    have hD : isRealDir fs cfg.home = true ∧
              isRealDir fs (cfg.home ++ [".gemini"]) = true ∧
              isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli"]) = true ∧
              isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli", "brain"]) = true := by
      cases h1 : isRealDir fs cfg.home <;>
      cases h2 : isRealDir fs (cfg.home ++ [".gemini"]) <;>
      cases h3 : isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli"]) <;>
      cases h4 : isRealDir fs (cfg.home ++ [".gemini", "antigravity-cli", "brain"]) <;>
        simp_all
    cases hId : idOf fs (cfg.home ++ [".gemini", "antigravity-cli", "brain"]) with
    | none => simp [hId] at h
    | some brainId =>
        rw [hId] at h
        dsimp only at h
        cases hCl : climbToId fs brainId real with
        | none => simp [hCl] at h
        | some cs =>
            rcases cs with ⟨cur, segs⟩
            simp only [hCl, Bool.and_eq_true] at h
            rcases h with ⟨⟨hVal, hSteps⟩, hLeaf⟩
            unfold isStrictLeafReg at hLeaf
            cases hLst : fs.lstat real with
            | none => simp [hLst] at hLeaf
            | some lst =>
                simp only [hLst, Bool.and_eq_true, beq_iff_eq] at hLeaf
                refine ⟨hD.1, hD.2.1, hD.2.2.1, hD.2.2.2,
                        ⟨lst, rfl, hLeaf.1, hLeaf.2⟩,
                        brainId, cur, segs, rfl, hCl, hVal,
                        checkStrictSteps_spec fs (cfg.home ++ [".gemini", "antigravity-cli", "brain"]) cur segs hSteps⟩

/-- **Fixed Theorem F (Universal Soundness of `isExportArtifactFixed`)**:
    For ANY filesystem `fs`, ANY config `cfg`, ANY path `real`:
    if `isExportArtifactFixed fs cfg real = true`, then:
    1. `real` MUST exist (`fs.lstat real = some lst`) — ZERO `ENOENT` fail-open;
    2. `lst.kind = .reg ∧ lst.nlink = 1`;
    3. Every segment along BOTH `exportsDir ++ segs` and `cur ++ segs` exists,
       is NOT a symlink, and has identical `DevIno` — ZERO sub-mount split-brain! -/
theorem fixed_isExportArtifact_soundness
    (fs : FS) (cfg : GuardConfig) (real : Path)
    (h : isExportArtifactFixed fs cfg real = true) :
    isRealDir fs cfg.home = true ∧
    isRealDir fs (cfg.home ++ ["exports"]) = true ∧
    (∃ lst, fs.lstat real = some lst ∧ lst.kind = .reg ∧ lst.nlink = 1) ∧
    (∃ exportsId cur segs,
      idOf fs (cfg.home ++ ["exports"]) = some exportsId ∧
      climbToId fs exportsId real = some (cur, segs) ∧
      validExportSegs segs = true ∧
      ∀ pre suf, pre ≠ [] → pre ++ suf = segs →
        ∃ lstA lstB,
          fs.lstat (cfg.home ++ ["exports"] ++ pre) = some lstA ∧
          fs.lstat (cur ++ pre) = some lstB ∧
          lstA.kind ≠ .symlink ∧ lstB.kind ≠ .symlink ∧ lstA.id = lstB.id) := by
  unfold isExportArtifactFixed at h
  dsimp only at h
  split at h
  · simp at h
  · rename_i hDirs
    have hD : isRealDir fs cfg.home = true ∧ isRealDir fs (cfg.home ++ ["exports"]) = true := by
      cases h1 : isRealDir fs cfg.home <;>
      cases h2 : isRealDir fs (cfg.home ++ ["exports"]) <;>
        simp_all
    cases hId : idOf fs (cfg.home ++ ["exports"]) with
    | none => simp [hId] at h
    | some exportsId =>
        simp only [hId] at h
        cases hCl : climbToId fs exportsId real with
        | none => simp [hCl] at h
        | some cs =>
            rcases cs with ⟨cur, segs⟩
            simp only [hCl, Bool.and_eq_true] at h
            rcases h with ⟨⟨hVal, hSteps⟩, hLeaf⟩
            unfold isStrictLeafReg at hLeaf
            cases hLst : fs.lstat real with
            | none => simp [hLst] at hLeaf
            | some lst =>
                simp only [hLst, Bool.and_eq_true, beq_iff_eq] at hLeaf
                exact ⟨hD.1, hD.2, ⟨lst, rfl, hLeaf.1, hLeaf.2⟩,
                       exportsId, cur, segs, rfl, hCl, hVal,
                       checkStrictSteps_spec fs (cfg.home ++ ["exports"]) cur segs hSteps⟩

/-- **Fixed Theorem G (`isProtectedRootFixed` Always Protects Private & Holding Paths)**:
    For ANY filesystem `fs`, ANY config `cfg`, ANY path `dir`, and ANY `allowCustom`:
    if `isPrivateFixed fs cfg dir = true` OR `holdsPrivateFixed fs cfg dir true = true`,
    then `isProtectedRootFixed fs cfg dir allowCustom = true`! -/
theorem fixed_isProtectedRoot_protects_private_and_holding
    (fs : FS) (cfg : GuardConfig) (dir : Path) (allowCustom : Bool)
    (h : isPrivateFixed fs cfg dir = true ∨ holdsPrivateFixed fs cfg dir true = true) :
    isProtectedRootFixed fs cfg dir allowCustom = true := by
  unfold isProtectedRootFixed
  dsimp only
  rcases h with h | h <;> simp [h]

/-- **Sanity Verification**: All 7 counterexample witnesses from Section 3 are
    eliminated on the fixed model! -/
theorem fixed_eliminates_all_counterexamples :
    -- CE-1A eliminated: physical parent of symlinked workspace is now protected!
    holdsPrivateFixed (TableFS.toFS ce1aEntries) ce1aCfg ["ext", "storage", "MyFolder", "ParentOfWs"] true = true ∧
    isProtectedRootFixed (TableFS.toFS ce1aEntries) ce1aCfg ["ext", "storage", "MyFolder", "ParentOfWs"] true = true ∧
    -- CE-1B eliminated: symlinked runtime inside workspace revokes workspace exemption!
    workspaceIdsFixed (TableFS.toFS ce1bEntries) ce1bCfg (idSet (TableFS.toFS ce1bEntries) (privateRoots (TableFS.toFS ce1bEntries) ce1bCfg)) = [] ∧
    zoneOfFixed (TableFS.toFS ce1bEntries) ce1bCfg ["app", "files", "home", "workspace", "sub"] = .privateZone ∧
    holdsPrivateFixed (TableFS.toFS ce1bEntries) ce1bCfg ["app", "files", "home", "workspace", "sub"] true = true ∧
    -- CE-2 eliminated: symlink in private home pointing directly to workspace is now `.privateZone`!
    zoneOfFixed (TableFS.toFS ce2Entries) ce2Cfg ["app", "files", "home", "ws-link"] = .privateZone ∧
    -- CE-3 eliminated: dangling symlink in workspace pointing to private home is now `.privateZone`!
    zoneOfFixed (TableFS.toFS ce3Entries) ce2Cfg ["app", "files", "home", "workspace", "dangling"] = .privateZone ∧
    -- CE-4 eliminated: isBrainArtifactFixed rejects symlink, symlink-dir, hardlink, dir, and ghost!
    isBrainArtifactFixed (TableFS.toFS ce4Entries) ce2Cfg ["app", "files", "home", ".gemini", "antigravity-cli", "brain", "conv-1", "sym-to-secret.md"] = false ∧
    isBrainArtifactFixed (TableFS.toFS ce4Entries) ce2Cfg ["app", "files", "home", ".gemini", "antigravity-cli", "brain", "conv-1", "sym-to-sysgen", "transcript.jsonl"] = false ∧
    isBrainArtifactFixed (TableFS.toFS ce4Entries) ce2Cfg ["app", "files", "home", ".gemini", "antigravity-cli", "brain", "conv-1", "hard-to-secret.md"] = false ∧
    isBrainArtifactFixed (TableFS.toFS ce4Entries) ce2Cfg ["app", "files", "home", ".gemini", "antigravity-cli", "brain", "conv-1", "scratch"] = false ∧
    isBrainArtifactFixed (TableFS.toFS ce4Entries) ce2Cfg ["app", "files", "home", ".gemini", "antigravity-cli", "brain", "conv-1", "ghost.md"] = false ∧
    -- CE-5A & 5B eliminated: isExportArtifactFixed rejects ENOENT and sub-mount split-brain!
    isExportArtifactFixed (TableFS.toFS ce5aEntries) ce2Cfg ["app", "files", "home", "exports", "ghost.zip"] = false ∧
    isExportArtifactFixed (TableFS.toFS ce5bEntries) ce2Cfg ["alias", "exports", "sub", "id_rsa"] = false ∧
    -- CE-6 eliminated: private-dir symlink to public dir is now protected by isProtectedRootFixed!
    isProtectedRootFixed (TableFS.toFS ce2Entries) ce2Cfg ["app", "files", "home", "pub-link"] true = true := by
  decide

/-! ### 5. Axiom Audit (Confirm Zero `sorryAx`, Zero Custom Axioms) -/

-- Positive theorems
#print axioms zoneOf_never_workspace_when_ws_empty
#print axioms workspaceIds_empty_when_ws_is_private_root
#print axioms workspaceIds_empty_when_ws_lexically_holds_private
#print axioms holdsPrivate_bind_mount_invariant
#print axioms sameFile_refl
#print axioms sameFile_symm
#print axioms sameFile_trans
#print axioms bind_mount_alias_same_zone
#print axioms zoneOf_private_isolation_symlink_free
#print axioms isBrainArtifact_rejects_non_dir_prefix
#print axioms validBrainSegs_rejects_top_level
#print axioms validBrainSegs_rejects_hidden_conv
#print axioms validBrainSegs_rejects_leaf_user_uploaded
#print axioms validBrainSegs_rejects_sysgen
#print axioms isExportArtifact_rejects_non_dir_roots
#print axioms isExportArtifact_rejects_existing_bad_leaf
#print axioms isProtectedRoot_core_roots
#print axioms isProtectedRoot_shallow_when_strict

-- Counterexample theorems
#print axioms counterexample_1a_holdsPrivate_misses_symlinked_workspace_parent
#print axioms counterexample_1b_workspaceIds_fails_on_symlinked_private_root_inside_ws
#print axioms counterexample_2_zoneOf_symlink_in_private_to_workspace
#print axioms counterexample_3_zoneOf_dangling_symlink_to_private
#print axioms counterexample_4_isBrainArtifact_accepts_symlink_hardlink_dir_ghost
#print axioms counterexample_5a_isExportArtifact_enoent_fail_open
#print axioms counterexample_5b_isExportArtifact_submount_split_brain
#print axioms counterexample_6_isProtectedRoot_ignores_raw_private_symlink

-- Fixed model universal theorems & sanity check
#print axioms fixed_holdsPrivate_protects_real_ancestors
#print axioms fixed_workspaceIds_revoked_when_private_realpath_inside_ws
#print axioms fixed_zoneOf_private_parent_blocks_symlink_to_ws
#print axioms fixed_zoneOf_dangling_symlink_to_private
#print axioms fixed_isBrainArtifact_soundness
#print axioms fixed_isExportArtifact_soundness
#print axioms fixed_isProtectedRoot_protects_private_and_holding
#print axioms fixed_eliminates_all_counterexamples

end HachiNeo.PathGuard
