/-
  PageWindowReducer.lean
  =============================================================================
  Lean 4 (4.36.0) formal model and machine-checked verification of:
    - android/java/ha/chi/neo/ui/model/PageWindowReducer.java
    - android/java/ha/chi/neo/ui/model/BlockReducer.java (prependOlderPage, trimPagesFromBottom)
    - android/java/ha/chi/neo/ui/model/ChatState.java (withInitialPage, withOlderPage, withDocument)

  Scope & Modeling Notes:
  - Pure Lean 4 core (`Init` only, zero external dependencies / zero Mathlib).
  - `BlockReducer.correlateList` (BlockReducer.java L263-275) only updates tool entry
    status/output inside `ToolGroupBlock` and NEVER changes list length, block order,
    `blockId`, or `msgId`; therefore, for structural window invariants we soundly model
    it as identity on `(blockId, msgId)` projections. (For `blocksSeq` checks, we assume
    `toolResults` did not change unless explicitly modeled.)
  - `Int` is used for `PageSlice.blockCount` and `maxPages` so `Math.max(0, blockCount)`
    (`Int.toNat`) and `Math.max(1, maxPages)` (`max 1 maxPages.toNat`) match Java 1-to-1.
  - String operations (`startsWith`, decimal cursor parsing) are defined over `List Char`
    so they reduce directly inside the Lean kernel.
  - Section 0: Core types, invariants, and structural list lemmas.
  - Section 1: Exact 1-to-1 model of current Java code with source line citations.
  - Section 2: Machine-checked POSITIVE invariant theorems (18 theorems).
  - Section 3: Machine-checked COUNTEREXAMPLE theorems exposing real bugs (9 theorems).
  - Section 4: Machine-checked FIXED models + universal correctness theorems.
  - Section 5: Axiom audit (`#print axioms`) confirming zero `sorryAx` / custom axioms.
-/

namespace HachiNeo.PageWindow

/-! ### 0. Core Data Types, Predicates & Helper Lemmas -/

def UI_MAX_CACHED_PAGES : Nat := 32
def LONG_MAX_DIV10 : Nat := 922337203685477579 -- (Long.MAX_VALUE - 9L) / 10L

/-- Minimal projection of `UiBlock` carrying the fields inspected by `PageWindowReducer`
    and `BlockReducer.prependOlderPage`. -/
structure UiBlock where
  blockId : String
  msgId   : String
  deriving Repr, DecidableEq

/-- `BlockReducer.PageSlice` (`BlockReducer.java` L37). -/
structure PageSlice where
  pageCursor : String
  blockCount : Int
  deriving Repr, DecidableEq

/-- `BlockReducer.PagedWindow` (`BlockReducer.java` L39-45). -/
structure PagedWindow where
  blocks            : List UiBlock
  pages             : List PageSlice
  oldestCursor      : String
  hasMoreOlder      : Bool
  droppedFromBottom : Nat
  deriving Repr, DecidableEq

/-- Minimal projection of `NativeSessionPage` (`NativeSessionPage.java` L9-29). -/
structure NativeSessionPage where
  blocks       : List UiBlock
  cursor       : String
  hasMore      : Bool
  liveRunId    : String := ""
  nextCursor   : String := ""
  hasMoreNewer : Bool   := false
  deriving Repr, DecidableEq

/-- Minimal projection of `ChatState` (`ChatState.java` L15-40). -/
structure ChatState where
  blocks            : List UiBlock
  pages             : List PageSlice
  oldestCursor      : String
  hasMoreOlder      : Bool
  liveStreaming     : Bool   := false
  blocksSeq         : Nat    := 0
  prependSeq        : Nat    := 0
  droppedFromBottom : Nat    := 0
  nextCursor        : String := ""
  hasMoreNewer      : Bool   := false
  deriving Repr, DecidableEq

/-- Kernel-reducible `List Char` prefix check matching Java `String.startsWith`. -/
def charsStartsWith : List Char → List Char → Bool
  | _, []           => true
  | [], _ :: _      => false
  | x :: xs, y :: ys => x == y && charsStartsWith xs ys

def strStartsWith (s p : String) : Bool :=
  charsStartsWith s.toList p.toList

/-- Predicate matching `PageWindowReducer.java` L96 (`live:` prefix on `msgId` or `blockId`). -/
def isLiveBlock (b : UiBlock) : Bool :=
  strStartsWith b.msgId "live:" || strStartsWith b.blockId "live:"

def hasLiveBlock (bs : List UiBlock) : Bool :=
  bs.any isLiveBlock

/-- Sum of `Math.max(0, p.blockCount())` across a page slice list. -/
def sumCounts : List PageSlice → Nat
  | []      => 0
  | p :: ps => p.blockCount.toNat + sumCounts ps

/-- Every slice in `pages` has strictly positive `blockCount > 0`. -/
def allPositive (pages : List PageSlice) : Prop :=
  ∀ p ∈ pages, p.blockCount > 0

/-- Custom inductive `NoDup` for self-contained `Init`-only proofs. -/
inductive NoDup {α : Type} : List α → Prop where
  | nil  : NoDup []
  | cons : ∀ {x xs}, x ∉ xs → NoDup xs → NoDup (x :: xs)

/-- Unique `blockId` invariant on a block list. -/
def NoDupIds (bs : List UiBlock) : Prop :=
  NoDup (bs.map (·.blockId))

/-- Head-cursor invariant: when `pages` is non-empty, `oldestCursor == pages[0].pageCursor`. -/
def HeadCursorMatches (oldestCursor : String) (pages : List PageSlice) : Prop :=
  ∀ p rest, pages = p :: rest → oldestCursor = p.pageCursor

/-! #### Structural Helper Lemmas -/

@[simp] theorem sumCounts_nil : sumCounts [] = 0 := rfl

@[simp] theorem sumCounts_cons (p : PageSlice) (ps : List PageSlice) :
    sumCounts (p :: ps) = p.blockCount.toNat + sumCounts ps := rfl

theorem sumCounts_append (a b : List PageSlice) :
    sumCounts (a ++ b) = sumCounts a + sumCounts b := by
  induction a with
  | nil => simp [sumCounts]
  | cons p ps ih => simp [sumCounts, ih, Nat.add_assoc]

theorem sumCounts_take_add_drop (n : Nat) (ps : List PageSlice) :
    sumCounts (ps.take n) + sumCounts (ps.drop n) = sumCounts ps := by
  rw [← sumCounts_append, List.take_append_drop]

theorem sumCounts_take_le (n : Nat) (ps : List PageSlice) :
    sumCounts (ps.take n) ≤ sumCounts ps := by
  have h := sumCounts_take_add_drop n ps
  omega

theorem sumCounts_drop_le (n : Nat) (ps : List PageSlice) :
    sumCounts (ps.drop n) ≤ sumCounts ps := by
  have h := sumCounts_take_add_drop n ps
  omega

theorem int_toNat_eq_zero_of_le_zero {z : Int} (h : z ≤ 0) : z.toNat = 0 := by
  omega

theorem sumCounts_filter_pos (ps : List PageSlice) :
    sumCounts (ps.filter (fun p => decide (0 < p.blockCount))) = sumCounts ps := by
  induction ps with
  | nil => rfl
  | cons p rest ih =>
      by_cases hp : 0 < p.blockCount
      · simp [List.filter, hp, sumCounts, ih]
      · have hle : p.blockCount ≤ 0 := by omega
        have hz : p.blockCount.toNat = 0 := int_toNat_eq_zero_of_le_zero hle
        simp [List.filter, hp, sumCounts, hz, ih]

theorem allPositive_filter_pos (ps : List PageSlice) :
    allPositive (ps.filter (fun p => decide (0 < p.blockCount))) := by
  intro p hp
  have h := List.mem_filter.mp hp
  exact of_decide_eq_true h.2

theorem allPositive_append {a b : List PageSlice} (ha : allPositive a) (hb : allPositive b) :
    allPositive (a ++ b) := by
  intro p hp
  rcases List.mem_append.mp hp with h1 | h2
  · exact ha p h1
  · exact hb p h2

theorem allPositive_drop (n : Nat) {ps : List PageSlice} (h : allPositive ps) :
    allPositive (ps.drop n) := by
  intro p hp
  exact h p (List.mem_of_mem_drop hp)

theorem allPositive_take (n : Nat) {ps : List PageSlice} (h : allPositive ps) :
    allPositive (ps.take n) := by
  intro p hp
  exact h p (List.mem_of_mem_take hp)

theorem NoDup.drop {α : Type} (n : Nat) {xs : List α} (h : NoDup xs) : NoDup (xs.drop n) := by
  induction n generalizing xs with
  | zero => simpa using h
  | succ k ih =>
      cases h with
      | nil => exact NoDup.nil
      | cons _ htl => simpa using ih htl

theorem NoDup.take {α : Type} (n : Nat) {xs : List α} (h : NoDup xs) : NoDup (xs.take n) := by
  induction n generalizing xs with
  | zero => exact NoDup.nil
  | succ k ih =>
      cases h with
      | nil => exact NoDup.nil
      | cons hnot htl =>
          apply NoDup.cons
          · intro hmem
            exact hnot (List.mem_of_mem_take hmem)
          · exact ih htl

theorem NoDup.filter {α : Type} (p : α → Bool) {xs : List α} (h : NoDup xs) :
    NoDup (xs.filter p) := by
  induction h with
  | nil => exact NoDup.nil
  | cons hnot htl ih =>
      rename_i x xs'
      cases hx : p x
      · simpa [List.filter, hx] using ih
      · simp only [List.filter, hx]
        apply NoDup.cons
        · intro hmem
          exact hnot (List.mem_filter.mp hmem).1
        · exact ih

theorem NoDup.append {α : Type} {a b : List α}
    (ha : NoDup a) (hb : NoDup b) (hdisj : ∀ x ∈ a, x ∉ b) : NoDup (a ++ b) := by
  induction ha with
  | nil => simpa using hb
  | cons hnot htl ih =>
      rename_i x xs
      apply NoDup.cons
      · intro hmem
        rcases List.mem_append.mp hmem with h1 | h2
        · exact hnot h1
        · exact hdisj x (List.Mem.head xs) h2
      · exact ih (fun y hy => hdisj y (List.Mem.tail x hy))

theorem NoDupIds_take (n : Nat) {bs : List UiBlock} (h : NoDupIds bs) :
    NoDupIds (bs.take n) := by
  unfold NoDupIds at *
  rw [List.map_take]
  exact h.take n

theorem NoDupIds_drop (n : Nat) {bs : List UiBlock} (h : NoDupIds bs) :
    NoDupIds (bs.drop n) := by
  unfold NoDupIds at *
  rw [List.map_drop]
  exact h.drop n

theorem NoDupIds_filter (p : UiBlock → Bool) {bs : List UiBlock} (h : NoDupIds bs) :
    NoDupIds (bs.filter p) := by
  induction bs with
  | nil => exact NoDup.nil
  | cons b rest ih =>
      unfold NoDupIds at h
      cases h with
      | cons hnot htl =>
          cases hp : p b
          · simpa [List.filter, hp] using ih htl
          · unfold NoDupIds
            simp only [List.filter, hp, List.map_cons]
            apply NoDup.cons
            · intro hmem
              rcases List.mem_map.mp hmem with ⟨b', hb', hid⟩
              have hb'In : b' ∈ rest := (List.mem_filter.mp hb').1
              exact hnot (List.mem_map.mpr ⟨b', hb'In, hid⟩)
            · exact ih htl

theorem list_contains_eq_true_iff {α : Type} [BEq α] [LawfulBEq α] (xs : List α) (x : α) :
    xs.contains x = true ↔ x ∈ xs :=
  List.contains_iff_mem

theorem list_contains_eq_false_iff {α : Type} [BEq α] [LawfulBEq α] (xs : List α) (x : α) :
    xs.contains x = false ↔ x ∉ xs := by
  constructor
  · intro h hmem
    have ht := (list_contains_eq_true_iff xs x).mpr hmem
    rw [h] at ht
    contradiction
  · intro hnot
    cases hc : xs.contains x
    · rfl
    · exfalso
      exact hnot ((list_contains_eq_true_iff xs x).mp hc)

/-! ### 1. Exact 1-to-1 Model of Current Java Implementation -/

/-- `PageWindowReducer.trimPagesFromBottom` (`PageWindowReducer.java` L15-46). -/
def trimPagesFromBottom
    (blocks : List UiBlock)
    (pages : List PageSlice)
    (oldestCursor : String)
    (hasMoreOlder : Bool)
    (maxPages : Int) : PagedWindow :=
  let cap : Nat := max 1 maxPages.toNat
  if pages.length ≤ cap then
    { blocks            := blocks
      pages             := pages
      oldestCursor      := oldestCursor
      hasMoreOlder      := hasMoreOlder
      droppedFromBottom := 0 }
  else
    let keptPages  := pages.take cap
    let keepBlocks := min (sumCounts keptPages) blocks.length
    let dropped    := blocks.length - keepBlocks
    let keptBlocks := blocks.take keepBlocks
    { blocks            := keptBlocks
      pages             := keptPages
      oldestCursor      := oldestCursor
      hasMoreOlder      := hasMoreOlder
      droppedFromBottom := dropped }

/-- `PageWindowReducer.trimPagesFromTop` (`PageWindowReducer.java` L49-81). -/
def trimPagesFromTop
    (blocks : List UiBlock)
    (pages : List PageSlice)
    (oldestCursor : String)
    (hasMoreOlder : Bool)
    (maxPages : Int) : PagedWindow :=
  let cap : Nat := max 1 maxPages.toNat
  if pages.length ≤ cap then
    { blocks            := blocks
      pages             := pages
      oldestCursor      := oldestCursor
      hasMoreOlder      := hasMoreOlder
      droppedFromBottom := 0 }
  else
    let dropPages  := pages.length - cap
    let dropBlocks := min (sumCounts (pages.take dropPages)) blocks.length
    let keptPages  := pages.drop dropPages
    let keptBlocks := blocks.drop dropBlocks
    let nextCursor := match keptPages with
      | []     => oldestCursor
      | p :: _ => p.pageCursor
    { blocks            := keptBlocks
      pages             := keptPages
      oldestCursor      := nextCursor
      hasMoreOlder      := true
      droppedFromBottom := 0 }

/-- Helper for `PageWindowReducer.cursorByteOffset` (`PageWindowReducer.java` L239-245). -/
def parseDecimalBeforeColon (acc : Nat) : List Char → Option Nat
  | []      => none
  | c :: cs =>
      if c == ':' then some acc
      else if '0' ≤ c && c ≤ '9' then
        if acc > LONG_MAX_DIV10 then none
        else parseDecimalBeforeColon (acc * 10 + (c.toNat - '0'.toNat)) cs
      else none

/-- `PageWindowReducer.cursorByteOffset` (`PageWindowReducer.java` L234-246). -/
def cursorByteOffset (c : String) : Int :=
  match c.toList with
  | []         => -1
  | ch :: rest =>
      if ch == ':' then -1
      else if '0' ≤ ch && ch ≤ '9' then
        match parseDecimalBeforeColon (ch.toNat - '0'.toNat) rest with
        | some v => (v : Int)
        | none   => -1
      else -1

/-- `PageWindowReducer.cursorsContiguous` (`PageWindowReducer.java` L226-232). -/
def cursorsContiguous (expectedNext actualCursor : String) : Bool :=
  if expectedNext == "" then true
  else if expectedNext == actualCursor then true
  else
    let o1 := cursorByteOffset expectedNext
    let o2 := cursorByteOffset actualCursor
    o1 ≥ 0 && o1 == o2

/-- `PageWindowReducer.java` L104-110: first index in `nonLive` whose `blockId ∈ tailIds`,
    or `nonLive.length` if disjoint. -/
def findCutIdx (tailIds : List String) : List UiBlock → Nat
  | []      => 0
  | b :: bs => if tailIds.contains b.blockId then 0 else findCutIdx tailIds bs + 1

/-- `PageWindowReducer.java` L143-148: allocates `remaining` blocks across prefix slices. -/
def partitionPrefix : List PageSlice → Nat → List PageSlice × Nat
  | [], rem => ([], rem)
  | ps :: rest, rem =>
      let cnt := min rem ps.blockCount.toNat
      let (tailSlices, rem') := partitionPrefix rest (rem - cnt)
      if cnt > 0 then
        ({ pageCursor := ps.pageCursor, blockCount := (cnt : Int) } :: tailSlices, rem')
      else
        (tailSlices, rem')

/-- Helper extracting `(initSlices, lastSlice)` for non-empty lists (Java `subList(0, size-1)` & `get(size-1)`). -/
def splitLast {α : Type} : List α → Option (List α × α)
  | []      => none
  | [x]     => some ([], x)
  | x :: xs =>
      match splitLast xs with
      | none          => none
      | some (ys, z)  => some (x :: ys, z)

/-- Exact helper for `PageWindowReducer.java` L142-155 (multi-page slice rebuild). -/
def buildMultiNextPages (prefixPages : List PageSlice) (prevTail : PageSlice)
    (cut : Nat) (pageCursor : String) (pageBlocks : List UiBlock) : List PageSlice :=
  let (partSlices, rem) := partitionPrefix prefixPages cut
  let withRem := if rem > 0 then partSlices ++ [{ pageCursor := prevTail.pageCursor, blockCount := (rem : Int) }]
                 else partSlices
  if !pageBlocks.isEmpty then withRem ++ [{ pageCursor := pageCursor, blockCount := (pageBlocks.length : Int) }]
  else withRem

/-- Exact helper for `PageWindowReducer.java` L160-162 (conditional `trimPagesFromTop`). -/
def maybeTrimTop (maxPages : Nat) (blocks : List UiBlock) (pages : List PageSlice)
    (oldestCursor : String) (hasMoreOlder : Bool) : PagedWindow :=
  if pages.length > maxPages then
    trimPagesFromTop blocks pages oldestCursor hasMoreOlder (maxPages : Int)
  else
    { blocks := blocks, pages := pages, oldestCursor := oldestCursor,
      hasMoreOlder := hasMoreOlder, droppedFromBottom := 0 }

/-- Parameterized `PageWindowReducer.refreshTailPage` (`PageWindowReducer.java` L84-176). -/
def refreshTailPageWithCap (maxPages : Nat) (s : ChatState) (page : NativeSessionPage) : ChatState :=
  let streaming := page.liveRunId != ""
  let nonLive   := s.blocks.filter (fun b => !isLiveBlock b)
  let tailIds   := page.blocks.map (·.blockId)
  let cut0      := findCutIdx tailIds nonLive
  -- L111-132: multi-page zero-overlap check
  if s.pages.length > 1 && cut0 == nonLive.length then
    match splitLast s.pages with
    | some (prefixPages, lastSlice) =>
        if lastSlice.pageCursor == page.cursor then
          let cut           := min nonLive.length (sumCounts prefixPages)
          let merged        := nonLive.take cut ++ page.blocks
          let nextPages     := buildMultiNextPages prefixPages lastSlice cut page.cursor page.blocks
          let nextOldest    := if cut == 0 then page.cursor else s.oldestCursor
          let nextMoreOlder := if cut == 0 then page.hasMore else s.hasMoreOlder
          let trimmed       := maybeTrimTop maxPages merged nextPages nextOldest nextMoreOlder
          let changed       := trimmed.blocks != s.blocks || trimmed.pages != s.pages
          let nextBlocksSeq := if changed then s.blocksSeq + 1 else s.blocksSeq
          { s with
            blocks        := trimmed.blocks
            pages         := trimmed.pages
            oldestCursor  := trimmed.oldestCursor
            hasMoreOlder  := trimmed.hasMoreOlder
            liveStreaming := streaming
            blocksSeq     := nextBlocksSeq }
        else
          -- L117-131: gap branch (refuses splice, uses `s.blocks` directly, sets `liveStreaming := false`)
          let nextDropped := max 1 (s.droppedFromBottom + 1)
          { s with
            liveStreaming     := false
            droppedFromBottom := nextDropped }
    | none => s
  else
    let cut := cut0
    let merged := nonLive.take cut ++ page.blocks
    let nextPages : List PageSlice :=
      if s.pages.length ≤ 1 then
        if !merged.isEmpty then [{ pageCursor := page.cursor, blockCount := (merged.length : Int) }]
        else []
      else
        match splitLast s.pages with
        | some (prefixPages, prevTail) => buildMultiNextPages prefixPages prevTail cut page.cursor page.blocks
        | none => []
    let nextOldest    := if cut == 0 then page.cursor else s.oldestCursor
    let nextMoreOlder := if cut == 0 then page.hasMore else s.hasMoreOlder
    let trimmed       := maybeTrimTop maxPages merged nextPages nextOldest nextMoreOlder
    let changed       := trimmed.blocks != s.blocks || trimmed.pages != s.pages
    let nextBlocksSeq := if changed then s.blocksSeq + 1 else s.blocksSeq
    { s with
      blocks        := trimmed.blocks
      pages         := trimmed.pages
      oldestCursor  := trimmed.oldestCursor
      hasMoreOlder  := trimmed.hasMoreOlder
      liveStreaming := streaming
      blocksSeq     := nextBlocksSeq }

def refreshTailPage (s : ChatState) (page : NativeSessionPage) : ChatState :=
  refreshTailPageWithCap UI_MAX_CACHED_PAGES s page

/-- Exact model of `PageWindowReducer.java` L182-192 (`seen.add(b.blockId())` deduplication). -/
def dedupNewerLoop (seen : List String) : List UiBlock → List UiBlock
  | []      => []
  | b :: bs =>
      if seen.contains b.blockId then dedupNewerLoop seen bs
      else b :: dedupNewerLoop (b.blockId :: seen) bs

/-- Parameterized `PageWindowReducer.appendNewerPage` (`PageWindowReducer.java` L179-224). -/
def appendNewerPageWithCap (maxPages : Nat) (s : ChatState) (newer : NativeSessionPage) : ChatState :=
  let seen       := s.blocks.map (·.blockId)
  let addedBlks  := dedupNewerLoop seen newer.blocks
  let added      := addedBlks.length
  let merged     := s.blocks ++ addedBlks
  let posPages   := s.pages.filter (fun ps => decide (0 < ps.blockCount))
  let nextPages  := if added > 0 then posPages ++ [{ pageCursor := newer.cursor, blockCount := (added : Int) }]
                    else posPages
  let trimmed    := trimPagesFromTop merged nextPages s.oldestCursor s.hasMoreOlder (maxPages : Int)
  let moreNewer  := newer.hasMoreNewer
  let nextCur    := if moreNewer then newer.nextCursor else ""
  let contiguous := cursorsContiguous s.nextCursor newer.cursor
  let nextDropped :=
    if !contiguous then s.droppedFromBottom
    else if !moreNewer then 0
    else s.droppedFromBottom - added
  let streaming  := newer.liveRunId != "" && !moreNewer && nextDropped == 0
  -- L213: checks `added > 0 || merged != s.blocks` (NOT `trimmed.blocks != s.blocks`!)
  let nextSeq    := if added > 0 || merged != s.blocks then s.blocksSeq + 1 else s.blocksSeq
  { s with
    blocks            := trimmed.blocks
    pages             := trimmed.pages
    oldestCursor      := trimmed.oldestCursor
    hasMoreOlder      := trimmed.hasMoreOlder
    liveStreaming     := streaming
    blocksSeq         := nextSeq
    droppedFromBottom := nextDropped
    nextCursor        := nextCur
    hasMoreNewer      := moreNewer }

def appendNewerPage (s : ChatState) (newer : NativeSessionPage) : ChatState :=
  appendNewerPageWithCap UI_MAX_CACHED_PAGES s newer

/-- Exact model of `BlockReducer.prependOlderPage` (`BlockReducer.java` L162-180).
    Note L171: checks `!existingIds.contains(b.blockId())` WITHOUT adding `b.blockId()` to `existingIds`! -/
def prependOlderBlocks (currentBlocks olderBlocks : List UiBlock) : List UiBlock :=
  let existingIds := currentBlocks.map (·.blockId)
  let prepended   := olderBlocks.filter (fun b => !existingIds.contains b.blockId)
  prepended ++ currentBlocks

/-- Exact model of `ChatState.withInitialPage` (`ChatState.java` L112-127). -/
def withInitialPage (page : NativeSessionPage) : ChatState :=
  { blocks            := page.blocks
    pages             := [{ pageCursor := page.cursor, blockCount := (page.blocks.length : Int) }]
    oldestCursor      := page.cursor
    hasMoreOlder      := page.hasMore
    liveStreaming     := page.liveRunId != ""
    blocksSeq         := 1
    prependSeq        := 0
    droppedFromBottom := 0
    nextCursor        := if page.hasMoreNewer then page.nextCursor else ""
    hasMoreNewer      := page.hasMoreNewer }

/-- Exact model of `ChatState.withDocument` (`ChatState.java` L192-203):
    updates `blocks` and `liveStreaming`, leaving `pages` untouched. -/
def withDocument (s : ChatState) (nextBlocks : List UiBlock) (streaming : Bool) : ChatState :=
  let nextSeq := if nextBlocks == s.blocks then s.blocksSeq else s.blocksSeq + 1
  { s with
    blocks        := nextBlocks
    liveStreaming := streaming
    blocksSeq     := nextSeq }

/-- Parameterized `ChatState.withOlderPage` (`ChatState.java` L162-190). -/
def withOlderPageWithCap (maxPages : Nat) (s : ChatState) (older : NativeSessionPage) : ChatState :=
  let merged    := prependOlderBlocks s.blocks older.blocks
  let added     := merged.length - s.blocks.length
  let nextPages := if added > 0 then { pageCursor := older.cursor, blockCount := (added : Int) } :: s.pages
                   else s.pages
  let trimmed   := trimPagesFromBottom merged nextPages older.cursor older.hasMore (maxPages : Int)
  let nextDropped := s.droppedFromBottom + trimmed.droppedFromBottom
  let (effNextCursor, effMoreNewer) :=
    if trimmed.pages.length < nextPages.length && nextPages.length > maxPages then
      match nextPages[maxPages]? with
      | some droppedSlice =>
          (if droppedSlice.pageCursor != "" then droppedSlice.pageCursor else s.nextCursor, true)
      | none => (s.nextCursor, true)
    else
      (s.nextCursor, s.hasMoreNewer)
  { s with
    blocks            := trimmed.blocks
    pages             := trimmed.pages
    oldestCursor      := trimmed.oldestCursor
    hasMoreOlder      := trimmed.hasMoreOlder
    blocksSeq         := s.blocksSeq + 1
    prependSeq        := s.prependSeq + 1
    droppedFromBottom := nextDropped
    nextCursor        := effNextCursor
    hasMoreNewer      := effMoreNewer }

def withOlderPage (s : ChatState) (older : NativeSessionPage) : ChatState :=
  withOlderPageWithCap UI_MAX_CACHED_PAGES s older

/-! ### 2. Machine-Checked Positive Invariant Theorems (HOLD in Current Java) -/

/-- **Theorem 1 (`trimPagesFromBottom` Page Cap)**:
    Output page count NEVER exceeds `max 1 maxPages.toNat`. -/
theorem trimPagesFromBottom_pages_le_cap
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int) :
    (trimPagesFromBottom blocks pages oc hm maxPages).pages.length ≤ max 1 maxPages.toNat := by
  unfold trimPagesFromBottom
  dsimp only
  split
  · omega
  · simp [List.length_take]
    omega

/-- **Theorem 2 (`trimPagesFromBottom` Order Preservation)**:
    Output blocks are ALWAYS a prefix of input blocks. -/
theorem trimPagesFromBottom_preserves_order
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int) :
    ∃ k, (trimPagesFromBottom blocks pages oc hm maxPages).blocks = blocks.take k := by
  unfold trimPagesFromBottom
  dsimp only
  split
  · exact ⟨blocks.length, by simp⟩
  · exact ⟨min (sumCounts (pages.take (max 1 maxPages.toNat))) blocks.length, rfl⟩

/-- **Theorem 3 (`trimPagesFromBottom` Exact Dropped-Block Accounting)**:
    `keptBlocks.length + droppedFromBottom = blocks.length` ALWAYS holds unconditionally. -/
theorem trimPagesFromBottom_blocks_plus_dropped
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int) :
    let res := trimPagesFromBottom blocks pages oc hm maxPages
    res.blocks.length + res.droppedFromBottom = blocks.length := by
  unfold trimPagesFromBottom
  dsimp only
  split
  · simp
  · simp only [List.length_take]
    omega

/-- **Theorem 4 (`trimPagesFromBottom` Block-Count Conservation)**:
    Whenever `sumCounts pages = blocks.length`, `trimPagesFromBottom` preserves
    `sumCounts res.pages = res.blocks.length`. -/
theorem trimPagesFromBottom_conserves_count
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hCons : sumCounts pages = blocks.length) :
    let res := trimPagesFromBottom blocks pages oc hm maxPages
    sumCounts res.pages = res.blocks.length := by
  unfold trimPagesFromBottom
  dsimp only
  split
  · exact hCons
  · have hle : sumCounts (pages.take (max 1 maxPages.toNat)) ≤ blocks.length := by
      rw [← hCons]
      exact sumCounts_take_le _ _
    simp only [List.length_take]
    omega

/-- **Theorem 5 (`trimPagesFromBottom` `NoDup` Preservation)**:
    Unique `blockId`s are preserved by `trimPagesFromBottom`. -/
theorem trimPagesFromBottom_preserves_nodup
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hNd : NoDupIds blocks) :
    NoDupIds (trimPagesFromBottom blocks pages oc hm maxPages).blocks := by
  rcases trimPagesFromBottom_preserves_order blocks pages oc hm maxPages with ⟨k, hk⟩
  rw [hk]
  exact NoDupIds_take k hNd

/-- **Theorem 6 (`trimPagesFromBottom` Preserves `oldestCursor` & `hasMoreOlder`)**: -/
theorem trimPagesFromBottom_preserves_top_meta
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int) :
    let res := trimPagesFromBottom blocks pages oc hm maxPages
    res.oldestCursor = oc ∧ res.hasMoreOlder = hm := by
  unfold trimPagesFromBottom
  dsimp only
  split <;> exact ⟨rfl, rfl⟩

/-- **Theorem 7 (`trimPagesFromTop` Page Cap)**:
    Output page count NEVER exceeds `max 1 maxPages.toNat`. -/
theorem trimPagesFromTop_pages_le_cap
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int) :
    (trimPagesFromTop blocks pages oc hm maxPages).pages.length ≤ max 1 maxPages.toNat := by
  unfold trimPagesFromTop
  dsimp only
  split
  · omega
  · simp [List.length_drop]
    omega

/-- **Theorem 8 (`trimPagesFromTop` Order Preservation)**:
    Output blocks are ALWAYS a suffix of input blocks. -/
theorem trimPagesFromTop_preserves_order
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int) :
    ∃ k, (trimPagesFromTop blocks pages oc hm maxPages).blocks = blocks.drop k := by
  unfold trimPagesFromTop
  dsimp only
  split
  · exact ⟨0, rfl⟩
  · exact ⟨min (sumCounts (pages.take (pages.length - max 1 maxPages.toNat))) blocks.length, rfl⟩

/-- **Theorem 9 (`trimPagesFromTop` Block-Count Conservation)**:
    Whenever `sumCounts pages = blocks.length`, `trimPagesFromTop` preserves
    `sumCounts res.pages = res.blocks.length`. -/
theorem trimPagesFromTop_conserves_count
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hCons : sumCounts pages = blocks.length) :
    let res := trimPagesFromTop blocks pages oc hm maxPages
    sumCounts res.pages = res.blocks.length := by
  unfold trimPagesFromTop
  dsimp only
  split
  · exact hCons
  · have hsum := sumCounts_take_add_drop (pages.length - max 1 maxPages.toNat) pages
    simp only [List.length_drop]
    omega

/-- **Theorem 10 (`trimPagesFromTop` `NoDup` Preservation)**: -/
theorem trimPagesFromTop_preserves_nodup
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hNd : NoDupIds blocks) :
    NoDupIds (trimPagesFromTop blocks pages oc hm maxPages).blocks := by
  rcases trimPagesFromTop_preserves_order blocks pages oc hm maxPages with ⟨k, hk⟩
  rw [hk]
  exact NoDupIds_drop k hNd

/-- **Theorem 11 (`trimPagesFromTop` Head-Cursor Synchronization on Trim)**:
    Whenever trimming occurs (`pages.length > max 1 maxPages.toNat`), `res.pages` is non-empty
    and `res.oldestCursor = res.pages[0].pageCursor`. -/
theorem trimPagesFromTop_head_cursor_sync
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hOver : pages.length > max 1 maxPages.toNat) :
    let res := trimPagesFromTop blocks pages oc hm maxPages
    res.pages ≠ [] ∧ HeadCursorMatches res.oldestCursor res.pages := by
  unfold trimPagesFromTop
  dsimp only
  have hNotLe : ¬ (pages.length ≤ max 1 maxPages.toNat) := by omega
  simp only [hNotLe, ↓reduceIte]
  have hLenPos : (pages.drop (pages.length - max 1 maxPages.toNat)).length > 0 := by
    simp [List.length_drop]
    omega
  cases hDrop : pages.drop (pages.length - max 1 maxPages.toNat) with
  | nil =>
      rw [hDrop] at hLenPos
      simp at hLenPos
  | cons p rest =>
      refine ⟨by simp, ?_⟩
      intro p' rest' heq
      cases heq
      rfl

theorem trimPagesFromTop_preserves_allPositive
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hPos : allPositive pages) :
    allPositive (trimPagesFromTop blocks pages oc hm maxPages).pages := by
  unfold trimPagesFromTop
  dsimp only
  split
  · exact hPos
  · exact allPositive_drop _ hPos

/-! #### Deduplication Lemmas for `appendNewerPage` -/

theorem dedupNewerLoop_disjoint (seen : List String) (bs : List UiBlock) :
    ∀ id ∈ (dedupNewerLoop seen bs).map (·.blockId), id ∉ seen := by
  induction bs generalizing seen with
  | nil =>
      intro id hid
      simp [dedupNewerLoop] at hid
  | cons b rest ih =>
      intro id hid
      unfold dedupNewerLoop at hid
      cases hc : seen.contains b.blockId
      · simp only [hc, Bool.false_eq_true, ↓reduceIte, List.map_cons, List.mem_cons] at hid
        rcases hid with rfl | htail
        · exact (list_contains_eq_false_iff seen b.blockId).mp hc
        · have hnot := ih (b.blockId :: seen) id htail
          exact fun hmem => hnot (List.Mem.tail b.blockId hmem)
      · simp only [hc, ↓reduceIte] at hid
        exact ih seen id hid

theorem dedupNewerLoop_nodup (seen : List String) (bs : List UiBlock) :
    NoDup ((dedupNewerLoop seen bs).map (·.blockId)) := by
  induction bs generalizing seen with
  | nil => exact NoDup.nil
  | cons b rest ih =>
      unfold dedupNewerLoop
      cases hc : seen.contains b.blockId
      · simp only [Bool.false_eq_true, ↓reduceIte, List.map_cons]
        apply NoDup.cons
        · intro hmem
          have hnot := dedupNewerLoop_disjoint (b.blockId :: seen) rest b.blockId hmem
          exact hnot (List.Mem.head seen)
        · exact ih (b.blockId :: seen)
      · simp only [↓reduceIte]
        exact ih seen

/-- **Theorem 12 (`appendNewerPage` Page Cap)**:
    For ANY `s` and `newer`, `(appendNewerPageWithCap cap s newer).pages.length ≤ max 1 cap`. -/
theorem appendNewerPage_pages_le_cap
    (cap : Nat) (s : ChatState) (newer : NativeSessionPage) :
    (appendNewerPageWithCap cap s newer).pages.length ≤ max 1 cap := by
  unfold appendNewerPageWithCap
  dsimp only
  simpa using trimPagesFromTop_pages_le_cap _ _ _ _ (cap : Int)

/-- **Theorem 13 (`appendNewerPage` `NoDup` Preservation — Even with Duplicate `newer.blocks`)**:
    If `s.blocks` has unique `blockId`s, `(appendNewerPageWithCap cap s newer).blocks`
    ALWAYS has unique `blockId`s, even if `newer.blocks` itself contains duplicates. -/
theorem appendNewerPage_preserves_nodup
    (cap : Nat) (s : ChatState) (newer : NativeSessionPage)
    (hNd : NoDupIds s.blocks) :
    NoDupIds (appendNewerPageWithCap cap s newer).blocks := by
  unfold appendNewerPageWithCap
  dsimp only
  apply trimPagesFromTop_preserves_nodup
  unfold NoDupIds
  rw [List.map_append]
  apply NoDup.append hNd (dedupNewerLoop_nodup _ _)
  intro x hx hmem
  exact dedupNewerLoop_disjoint (s.blocks.map (·.blockId)) newer.blocks x hmem hx

/-- **Theorem 14 (`appendNewerPage` Block-Count Conservation)**:
    Whenever `sumCounts s.pages = s.blocks.length`, `appendNewerPageWithCap` preserves
    `sumCounts res.pages = res.blocks.length`. -/
theorem appendNewerPage_conserves_count
    (cap : Nat) (s : ChatState) (newer : NativeSessionPage)
    (hCons : sumCounts s.pages = s.blocks.length) :
    let res := appendNewerPageWithCap cap s newer
    sumCounts res.pages = res.blocks.length := by
  unfold appendNewerPageWithCap
  dsimp only
  apply trimPagesFromTop_conserves_count
  by_cases hAdd : (dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length > 0
  · simp only [hAdd, ↓reduceIte, sumCounts_append, sumCounts_cons, sumCounts_nil,
      sumCounts_filter_pos, hCons, List.length_append]
    omega
  · simp only [hAdd, ↓reduceIte, sumCounts_filter_pos, hCons, List.length_append]
    omega

/-- **Theorem 15 (`appendNewerPage` Eliminates All Zero/Negative Slices)**: -/
theorem appendNewerPage_all_slices_positive
    (cap : Nat) (s : ChatState) (newer : NativeSessionPage) :
    allPositive (appendNewerPageWithCap cap s newer).pages := by
  unfold appendNewerPageWithCap
  dsimp only
  apply trimPagesFromTop_preserves_allPositive
  split
  · rename_i hAdd
    apply allPositive_append (allPositive_filter_pos s.pages)
    intro p hp
    simp only [List.mem_singleton] at hp
    subst hp
    dsimp only
    omega
  · exact allPositive_filter_pos s.pages

/-! #### Partition & Cut Lemmas for `refreshTailPage` -/

theorem partitionPrefix_sum (ps : List PageSlice) (rem : Nat) :
    let r := partitionPrefix ps rem
    sumCounts r.1 + r.2 = rem := by
  induction ps generalizing rem with
  | nil => simp [partitionPrefix]
  | cons p rest ih =>
      unfold partitionPrefix
      dsimp only
      have hih := ih (rem - min rem p.blockCount.toNat)
      by_cases hpos : min rem p.blockCount.toNat > 0
      · simp only [hpos, ↓reduceIte, sumCounts_cons]
        omega
      · simp only [hpos, ↓reduceIte]
        omega

theorem partitionPrefix_allPositive (ps : List PageSlice) (rem : Nat) :
    allPositive (partitionPrefix ps rem).1 := by
  induction ps generalizing rem with
  | nil =>
      intro p hp
      simp [partitionPrefix] at hp
  | cons p rest ih =>
      unfold partitionPrefix
      dsimp only
      by_cases hpos : min rem p.blockCount.toNat > 0
      · simp only [hpos, ↓reduceIte]
        intro q hq
        rcases List.mem_cons.mp hq with rfl | htail
        · dsimp only; omega
        · exact ih (rem - min rem p.blockCount.toNat) q htail
      · simp only [hpos, ↓reduceIte]
        exact ih (rem - min rem p.blockCount.toNat)

theorem findCutIdx_le (tailIds : List String) (bs : List UiBlock) :
    findCutIdx tailIds bs ≤ bs.length := by
  induction bs with
  | nil => simp [findCutIdx]
  | cons b rest ih =>
      unfold findCutIdx
      split
      · simp
      · simp; omega

theorem findCutIdx_disjoint (tailIds : List String) (bs : List UiBlock) :
    ∀ b ∈ bs.take (findCutIdx tailIds bs), b.blockId ∉ tailIds := by
  induction bs with
  | nil =>
      intro b hb
      simp [findCutIdx] at hb
  | cons x rest ih =>
      intro b hb
      unfold findCutIdx at hb
      cases hc : tailIds.contains x.blockId
      · rw [hc] at hb
        simp only [Bool.false_eq_true, ↓reduceIte, List.take_succ_cons, List.mem_cons] at hb
        rcases hb with rfl | htail
        · exact (list_contains_eq_false_iff tailIds b.blockId).mp hc
        · exact ih b htail
      · rw [hc] at hb
        simp only [↓reduceIte, List.take_zero, List.not_mem_nil] at hb

theorem findCutIdx_eq_len_disjoint (tailIds : List String) (bs : List UiBlock)
    (hEq : findCutIdx tailIds bs = bs.length) :
    ∀ b ∈ bs, b.blockId ∉ tailIds := by
  have h := findCutIdx_disjoint tailIds bs
  rw [hEq, List.take_length] at h
  exact h

/-- Helper: `buildMultiNextPages` ALWAYS conserves `sumCounts = cut + pageBlocks.length` and `allPositive`. -/
theorem buildMultiNextPages_props
    (prefixPages : List PageSlice) (prevTail : PageSlice)
    (cut : Nat) (pageCursor : String) (pageBlocks : List UiBlock) :
    let nextPages := buildMultiNextPages prefixPages prevTail cut pageCursor pageBlocks
    sumCounts nextPages = cut + pageBlocks.length ∧ allPositive nextPages := by
  unfold buildMultiNextPages
  dsimp only
  have hsum := partitionPrefix_sum prefixPages cut
  have hpos := partitionPrefix_allPositive prefixPages cut
  have hWithRemSum :
      sumCounts (if (partitionPrefix prefixPages cut).2 > 0 then
        (partitionPrefix prefixPages cut).1 ++ [{ pageCursor := prevTail.pageCursor, blockCount := ((partitionPrefix prefixPages cut).2 : Int) }]
      else (partitionPrefix prefixPages cut).1) = cut := by
    split
    · simp only [sumCounts_append, sumCounts_cons, sumCounts_nil]
      omega
    · omega
  have hWithRemPos :
      allPositive (if (partitionPrefix prefixPages cut).2 > 0 then
        (partitionPrefix prefixPages cut).1 ++ [{ pageCursor := prevTail.pageCursor, blockCount := ((partitionPrefix prefixPages cut).2 : Int) }]
      else (partitionPrefix prefixPages cut).1) := by
    split
    · rename_i hrem
      apply allPositive_append hpos
      intro p hp
      simp only [List.mem_singleton] at hp
      subst hp
      dsimp only
      omega
    · exact hpos
  constructor
  · cases hEmpty : pageBlocks.isEmpty
    · simp only [Bool.not_false, ↓reduceIte, sumCounts_append, sumCounts_cons, sumCounts_nil, hWithRemSum]
      omega
    · have hLen0 : pageBlocks.length = 0 := List.isEmpty_iff_length_eq_zero.mp hEmpty
      simp only [Bool.not_true, Bool.false_eq_true, ↓reduceIte, hWithRemSum, hLen0, Nat.add_zero]
  · cases hEmpty : pageBlocks.isEmpty
    · simp only [Bool.not_false, ↓reduceIte]
      have hLenPos : pageBlocks.length > 0 := by
        cases pageBlocks with
        | nil => simp at hEmpty
        | cons _ _ => simp
      apply allPositive_append hWithRemPos
      intro p hp
      simp only [List.mem_singleton] at hp
      subst hp
      dsimp only
      omega
    · simpa using hWithRemPos

theorem maybeTrimTop_invariants (maxPages : Nat) (hCap : maxPages ≥ 1)
    (blocks : List UiBlock) (pages : List PageSlice) (oc : String) (hm : Bool)
    (hSum : sumCounts pages = blocks.length) (hPos : allPositive pages) :
    let res := maybeTrimTop maxPages blocks pages oc hm
    sumCounts res.pages = res.blocks.length ∧ res.pages.length ≤ maxPages ∧ allPositive res.pages := by
  unfold maybeTrimTop
  dsimp only
  split
  · refine ⟨trimPagesFromTop_conserves_count _ _ _ _ _ hSum, ?_,
            trimPagesFromTop_preserves_allPositive _ _ _ _ _ hPos⟩
    exact Nat.le_trans (trimPagesFromTop_pages_le_cap _ _ _ _ _) (by omega)
  · rename_i hNotOver
    exact ⟨hSum, by dsimp only; omega, hPos⟩

theorem maybeTrimTop_preserves_nodup (maxPages : Nat)
    (blocks : List UiBlock) (pages : List PageSlice) (oc : String) (hm : Bool)
    (hNd : NoDupIds blocks) :
    NoDupIds (maybeTrimTop maxPages blocks pages oc hm).blocks := by
  unfold maybeTrimTop
  split
  · exact trimPagesFromTop_preserves_nodup _ _ _ _ _ hNd
  · exact hNd

/-- Predicate identifying the L117-131 gap branch of `refreshTailPage`. -/
def isRefreshGapBranch (s : ChatState) (page : NativeSessionPage) : Prop :=
  let nonLive := s.blocks.filter (fun b => !isLiveBlock b)
  let cut0    := findCutIdx (page.blocks.map (·.blockId)) nonLive
  s.pages.length > 1 ∧ cut0 = nonLive.length ∧
    ∃ pref last, splitLast s.pages = some (pref, last) ∧ last.pageCursor ≠ page.cursor

theorem splitLast_some_of_length_gt_one {α : Type} {xs : List α} (h : xs.length > 1) :
    ∃ pref last, splitLast xs = some (pref, last) := by
  cases xs with
  | nil => simp at h
  | cons a rest =>
      cases rest with
      | nil => simp at h
      | cons b bs =>
          clear h
          induction bs generalizing a b with
          | nil => exact ⟨[a], b, rfl⟩
          | cons c cs ih =>
              rcases ih b c with ⟨pref, last, heq⟩
              refine ⟨a :: pref, last, ?_⟩
              unfold splitLast
              rw [heq]

/-- **Theorem 16 (`refreshTailPage` Merge-Path Conservation, Cap & Positivity)**:
    On EVERY non-gap execution of `refreshTailPageWithCap` (with `maxPages ≥ 1`),
    even WITHOUT assuming `sumCounts s.pages = s.blocks.length` on input,
    the output ALWAYS satisfies:
    1. `sumCounts res.pages = res.blocks.length`,
    2. `res.pages.length ≤ maxPages`,
    3. `allPositive res.pages`! -/
theorem refreshTailPage_merge_invariants
    (maxPages : Nat) (hCap : maxPages ≥ 1)
    (s : ChatState) (page : NativeSessionPage)
    (hNotGap : ¬ isRefreshGapBranch s page) :
    let res := refreshTailPageWithCap maxPages s page
    sumCounts res.pages = res.blocks.length ∧
    res.pages.length ≤ maxPages ∧
    allPositive res.pages := by
  unfold refreshTailPageWithCap
  dsimp only
  by_cases hMultiZero : (s.pages.length > 1 &&
      findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) ==
      (s.blocks.filter (fun b => !isLiveBlock b)).length) = true
  · simp only [hMultiZero, ↓reduceIte]
    have hGt1 : s.pages.length > 1 := by
      simp only [Bool.and_eq_true, decide_eq_true_eq, beq_iff_eq] at hMultiZero
      exact hMultiZero.1
    have hCutEq : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) =
        (s.blocks.filter (fun b => !isLiveBlock b)).length := by
      simp only [Bool.and_eq_true, decide_eq_true_eq, beq_iff_eq] at hMultiZero
      exact hMultiZero.2
    rcases splitLast_some_of_length_gt_one hGt1 with ⟨pref, lastSlice, hSplit⟩
    rw [hSplit]
    dsimp only
    have hCurEq : lastSlice.pageCursor = page.cursor :=
      Classical.byContradiction fun hne => hNotGap ⟨hGt1, hCutEq, pref, lastSlice, hSplit, hne⟩
    simp only [hCurEq, beq_self_eq_true, ↓reduceIte]
    have hProps := buildMultiNextPages_props pref lastSlice
      (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) page.cursor page.blocks
    have hSumEq : sumCounts (buildMultiNextPages pref lastSlice
        (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) page.cursor page.blocks) =
        ((s.blocks.filter (fun b => !isLiveBlock b)).take
          (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) ++ page.blocks).length := by
      have hLen : ((s.blocks.filter (fun b => !isLiveBlock b)).take
          (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) ++ page.blocks).length =
          min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref) + page.blocks.length := by
        simp [List.length_take]
      rw [hLen]; exact hProps.1
    exact maybeTrimTop_invariants maxPages hCap _ _ _ _ hSumEq hProps.2
  · simp only [hMultiZero, Bool.false_eq_true, ↓reduceIte]
    have hCutLe : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) ≤
        (s.blocks.filter (fun b => !isLiveBlock b)).length :=
      findCutIdx_le _ _
    have hMergedLen : ((s.blocks.filter (fun b => !isLiveBlock b)).take
        (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length =
        findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) + page.blocks.length := by
      simp [List.length_take]; omega
    by_cases hLe1 : s.pages.length ≤ 1
    · simp only [hLe1, ↓reduceIte]
      have hNextSum :
          sumCounts (if !((s.blocks.filter (fun b => !isLiveBlock b)).take
              (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).isEmpty then
            [{ pageCursor := page.cursor, blockCount := (((s.blocks.filter (fun b => !isLiveBlock b)).take
              (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length : Int) }]
          else []) = ((s.blocks.filter (fun b => !isLiveBlock b)).take
              (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length := by
        cases hEmp : ((s.blocks.filter (fun b => !isLiveBlock b)).take
            (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).isEmpty
        · simp [sumCounts]; omega
        · have hz := List.isEmpty_iff_length_eq_zero.mp hEmp
          simp [hz]
      have hNextPos :
          allPositive (if !((s.blocks.filter (fun b => !isLiveBlock b)).take
              (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).isEmpty then
            [{ pageCursor := page.cursor, blockCount := (((s.blocks.filter (fun b => !isLiveBlock b)).take
              (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length : Int) }]
          else []) := by
        cases hEmp : ((s.blocks.filter (fun b => !isLiveBlock b)).take
            (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).isEmpty
        · simp only [Bool.not_false, ↓reduceIte]
          have hPosLen : ((s.blocks.filter (fun b => !isLiveBlock b)).take
              (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length > 0 := by
            cases hL : (s.blocks.filter (fun b => !isLiveBlock b)).take
                (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks with
            | nil => rw [hL] at hEmp; simp at hEmp
            | cons _ _ => simp
          intro p hp
          simp only [List.mem_singleton] at hp
          subst hp; dsimp only; omega
        · intro p hp; simp at hp
      exact maybeTrimTop_invariants maxPages hCap _ _ _ _ hNextSum hNextPos
    · have hGt1 : s.pages.length > 1 := by omega
      simp only [hLe1, ↓reduceIte]
      rcases splitLast_some_of_length_gt_one hGt1 with ⟨pref, prevTail, hSplit⟩
      rw [hSplit]
      dsimp only
      have hProps := buildMultiNextPages_props pref prevTail
        (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) page.cursor page.blocks
      have hSumEq : sumCounts (buildMultiNextPages pref prevTail
          (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) page.cursor page.blocks) =
          ((s.blocks.filter (fun b => !isLiveBlock b)).take
            (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length := by
        rw [hMergedLen]; exact hProps.1
      exact maybeTrimTop_invariants maxPages hCap _ _ _ _ hSumEq hProps.2

/-- **Theorem 17 (`refreshTailPage` Merge-Path `NoDup` Preservation)**:
    Whenever `s.blocks` and `page.blocks` each have unique `blockId`s,
    `refreshTailPageWithCap` preserves `NoDupIds` across ALL paths (both merge and gap). -/
theorem refreshTailPage_preserves_nodup
    (maxPages : Nat) (s : ChatState) (page : NativeSessionPage)
    (hNdS : NoDupIds s.blocks) (hNdP : NoDupIds page.blocks) :
    NoDupIds (refreshTailPageWithCap maxPages s page).blocks := by
  unfold refreshTailPageWithCap
  dsimp only
  have hNdNonLive : NoDupIds (s.blocks.filter (fun b => !isLiveBlock b)) := NoDupIds_filter _ hNdS
  have hMergeNodup : ∀ k, (∀ b ∈ (s.blocks.filter (fun b => !isLiveBlock b)).take k, b.blockId ∉ page.blocks.map (·.blockId)) →
      NoDupIds ((s.blocks.filter (fun b => !isLiveBlock b)).take k ++ page.blocks) := by
    intro k hdisj
    unfold NoDupIds
    rw [List.map_append]
    apply NoDup.append (NoDupIds_take k hNdNonLive) hNdP
    intro id hid hmem
    rcases List.mem_map.mp hid with ⟨b, hb, rfl⟩
    exact hdisj b hb hmem
  by_cases hMultiZero : (s.pages.length > 1 &&
      findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) ==
      (s.blocks.filter (fun b => !isLiveBlock b)).length) = true
  · simp only [hMultiZero, ↓reduceIte]
    have hCutEq : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) =
        (s.blocks.filter (fun b => !isLiveBlock b)).length := by
      simp only [Bool.and_eq_true, decide_eq_true_eq, beq_iff_eq] at hMultiZero
      exact hMultiZero.2
    cases hSplit : splitLast s.pages with
    | none => exact hNdS
    | some pair =>
        rcases pair with ⟨pref, lastSlice⟩
        dsimp only
        split
        · have hDisjAll := findCutIdx_eq_len_disjoint _ _ hCutEq
          have hDisjTake : ∀ b ∈ (s.blocks.filter (fun b => !isLiveBlock b)).take
              (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)),
              b.blockId ∉ page.blocks.map (·.blockId) :=
            fun b hb => hDisjAll b (List.mem_of_mem_take hb)
          exact maybeTrimTop_preserves_nodup maxPages _ _ _ _ (hMergeNodup _ hDisjTake)
        · exact hNdS
  · simp only [hMultiZero, Bool.false_eq_true, ↓reduceIte]
    have hNdM := hMergeNodup _ (findCutIdx_disjoint _ _)
    exact maybeTrimTop_preserves_nodup maxPages _ _ _ _ hNdM

/-- **Theorem 18 (`cursorsContiguous` Reflexivity)**: -/
theorem cursorsContiguous_refl (c : String) : cursorsContiguous c c = true := by
  unfold cursorsContiguous
  by_cases h : c == ""
  · simp [h]
  · simp [h]

/-! ### 3. Machine-Checked Counterexample Theorems (Real Defects in Current Java) -/

/-- Helper constructor for test blocks. -/
def mkBlk (id msg : String) : UiBlock := { blockId := id, msgId := msg }

/-- **Counterexample 1a (HIGH / REACHABLE): Non-Contiguous `appendNewerPage` Splices Across Gap & Clobbers `nextCursor`/`hasMoreNewer`**:
    Exact state from `NativeBlockCodecTest.java` RT-A05 7E (and reachable via `loadNewerPage`
    capturing stale `afterCursor = "3600:0"` before an in-flight `loadOlderPage` trims P35):
    - `s` has `nextCursor = "3500:0"`, `hasMoreNewer = true`, `droppedFromBottom = 1`, `blocks = [p34]`.
    - Out-of-order `newer` at `"3600:0"` (`blocks = [p36]`, `hasMoreNewer = false`, `nextCursor = ""`) arrives.
    - Even though `cursorsContiguous "3500:0" "3600:0" = false`, `appendNewerPage` STILL:
      (1) splices `p36` right after `p34` (silently skipping `p35`!),
      (2) wipes `nextCursor` from `"3500:0"` to `""` and `hasMoreNewer` to `false` (permanently
          disabling `loadNewerPage`!), while leaving `droppedFromBottom = 1` & `liveStreaming = false`. -/
theorem counterexample_1a_noncontiguous_append_splices_and_clobbers_cursor :
    let p34 := mkBlk "p34" "m34"
    let p36 := mkBlk "p36" "m36"
    let s : ChatState :=
      { blocks := [p34]
        pages := [{ pageCursor := "3400:0", blockCount := 1 }]
        oldestCursor := "3400:0"
        hasMoreOlder := true
        droppedFromBottom := 1
        nextCursor := "3500:0"
        hasMoreNewer := true }
    let staleNewer : NativeSessionPage :=
      { blocks := [p36], cursor := "3600:0", hasMore := true, nextCursor := "", hasMoreNewer := false }
    let res := appendNewerPage s staleNewer
    cursorsContiguous s.nextCursor staleNewer.cursor = false ∧
    res.blocks = [p34, p36] ∧
    res.nextCursor = "" ∧
    res.hasMoreNewer = false ∧
    res.droppedFromBottom = 1 := by
  decide

/-- **Counterexample 1b (HIGH / REACHABLE): Two-Step Non-Contiguous + Contiguous `appendNewerPage` PERMANENTLY ERASES `droppedFromBottom` While Missing `p35`!**
    End-to-end reachable sequence (modeled with cap = 2 for compact kernel verification;
    identical behavior at cap = 32 reproduced in Java):
    1. Anchored at `P35("3500:0")` with `nextCursor = "3600:0"`, `hasMoreNewer = true`.
    2. Scroll up 2 older pages (`P34`, `P33`) → `trimPagesFromBottom` drops `P35`!
       State: `blocks = [p33, p34]`, `droppedFromBottom = 1`, `nextCursor = "3500:0"`, `hasMoreNewer = true`.
    3. Out-of-order `appendNewerPage("3600:0", [p36], nextCursor="3700:0", hasMoreNewer=true)`
       splices `p36` and clobbers `nextCursor := "3700:0"`.
    4. Next normal `appendNewerPage("3700:0", [p37], nextCursor="", hasMoreNewer=false)` sees
       `cursorsContiguous "3700:0" "3700:0" = true` and **resets `droppedFromBottom := 0`**!
    Result: `p35` is permanently missing between `p34` and `p36`, `droppedFromBottom = 0`,
    and `hasMoreNewer = false` — zero recovery signal remains! -/
theorem counterexample_1b_two_step_silent_gap_erasure :
    let p33 := mkBlk "p33" "m33"
    let p34 := mkBlk "p34" "m34"
    let p35 := mkBlk "p35" "m35"
    let p36 := mkBlk "p36" "m36"
    let p37 := mkBlk "p37" "m37"
    let s0 := withInitialPage { blocks := [p35], cursor := "3500:0", hasMore := true, nextCursor := "3600:0", hasMoreNewer := true }
    let s1 := withOlderPageWithCap 2 s0 { blocks := [p34], cursor := "3400:0", hasMore := true }
    let s2 := withOlderPageWithCap 2 s1 { blocks := [p33], cursor := "3300:0", hasMore := true }
    -- s2 dropped P35: nextCursor = "3500:0", droppedFromBottom = 1
    let s3 := appendNewerPageWithCap 2 s2 { blocks := [p36], cursor := "3600:0", hasMore := true, nextCursor := "3700:0", hasMoreNewer := true }
    let s4 := appendNewerPageWithCap 2 s3 { blocks := [p37], cursor := "3700:0", hasMore := true, nextCursor := "", hasMoreNewer := false }
    s2.nextCursor = "3500:0" ∧
    s2.droppedFromBottom = 1 ∧
    s3.nextCursor = "3700:0" ∧
    s4.blocks = [p36, p37] ∧
    !(s4.blocks.contains p35) ∧
    s4.droppedFromBottom = 0 ∧
    s4.hasMoreNewer = false := by
  decide

/-- **Counterexample 2 (HIGH / REACHABLE): `appendNewerPage` Mislabels Compound-Cursor Slice (`"4096:0"` Instead of `"4096:2"`), Permanently Skipping Prefix Blocks on Top-Trim / Cache Reload**:
    1. Giant turn at byte offset 4096 split into `P1("4096:0") = [b0, b1]` and `P2("4096:2") = [b2, b3]`.
    2. User scrolls up (`P0("3000:0") = [b_old]`), bottom-trimming `P2("4096:2")` → `nextCursor = "4096:2"`.
    3. User scrolls down: gateway `?after=4096:2` returns `cursor = "4096:0"`, `blocks = [b0, b1, b2, b3]`
       (`gateway/gw/native.mjs` L1084, L1120).
    4. `appendNewerPage` deduplicates `[b0, b1]`, appends ONLY `[b2, b3]`, and records
       `PageSlice("4096:0", 2)` (L198) instead of `PageSlice("4096:2", 2)`!
    5. One more `appendNewerPage` (`P3("5000:0") = [b4]`) top-trims `P1`, promoting `P2` to `pages[0]`:
       `oldestCursor` becomes **`"4096:0"`** even though the oldest block in memory is **`b2`** (NOT `b0`)!
       Scrolling up (`?before=4096:0`) now jumps before byte 4096, permanently losing `[b0, b1]`! -/
theorem counterexample_2_compound_cursor_append_mislabels_slice :
    let bOld := mkBlk "b_old" "m0"
    let b0   := mkBlk "b0" "m1"
    let b1   := mkBlk "b1" "m1"
    let b2   := mkBlk "b2" "m1"
    let b3   := mkBlk "b3" "m1"
    let b4   := mkBlk "b4" "m2"
    let s0 := withInitialPage { blocks := [b2, b3], cursor := "4096:2", hasMore := true }
    let s1 := withOlderPageWithCap 2 s0 { blocks := [b0, b1], cursor := "4096:0", hasMore := true }
    let s2 := withOlderPageWithCap 2 s1 { blocks := [bOld], cursor := "3000:0", hasMore := true }
    -- s2 trimmed P2("4096:2"): blocks = [bOld, b0, b1], nextCursor = "4096:2"
    let s3 := appendNewerPageWithCap 2 s2
      { blocks := [b0, b1, b2, b3], cursor := "4096:0", hasMore := true, nextCursor := "5000:0", hasMoreNewer := true }
    let s4 := appendNewerPageWithCap 2 s3
      { blocks := [b4], cursor := "5000:0", hasMore := true, nextCursor := "", hasMoreNewer := false }
    s2.nextCursor = "4096:2" ∧
    s3.pages = [{ pageCursor := "4096:0", blockCount := 2 }, { pageCursor := "4096:0", blockCount := 2 }] ∧
    s4.blocks = [b2, b3, b4] ∧
    s4.oldestCursor = "4096:0" := by
  decide

/-- **Counterexample 3 (HIGH / REACHABLE): `refreshTailPage` Gap Branch Leaks Zombie `live:*` Blocks & Breaks `sumCounts == blocks.length` While Forcing `liveStreaming = false`**:
    End-to-end reachable via `withInitialPage` → `withOlderPage` → `withDocument` (SSE `PatchBlocks`)
    → `withRefreshedInitialPage` (`onHostResume()` / SSE reconnect with server tail moved ahead):
    - `refreshTailPage` L118 uses `s.blocks` verbatim instead of `nonLive`, sets `liveStreaming := false`,
      leaves `live:r1:0` permanently stuck in `blocks`, leaves `sumCounts = 2 ≠ 3 = blocks.length`,
      and fails to bump `blocksSeq`! -/
theorem counterexample_3_refreshTailPage_gap_leaks_live_and_breaks_conservation :
    let b0   := mkBlk "b0" "m0"
    let b1   := mkBlk "b1" "m1"
    let bLiv := mkBlk "live:r1:0" "live:r1:a1"
    let b50  := mkBlk "b50" "m50"
    let s0 := withInitialPage { blocks := [b1], cursor := "100:0", hasMore := true, liveRunId := "r1" }
    let s1 := withOlderPage s0 { blocks := [b0], cursor := "0:0", hasMore := false }
    let s2 := withDocument s1 [b0, b1, bLiv] true
    let res := refreshTailPage s2 { blocks := [b50], cursor := "500:0", hasMore := true, liveRunId := "" }
    res.liveStreaming = false ∧
    hasLiveBlock res.blocks = true ∧
    sumCounts res.pages = 2 ∧
    res.blocks.length = 3 ∧
    res.droppedFromBottom = 1 ∧
    res.blocksSeq = s2.blocksSeq := by
  decide

/-- **Counterexample 4a (MEDIUM / DEFENSIVE-GAP): `trimPagesFromTop` Over-Drops Into Kept Pages When `sumCounts > blocks.length`**:
    When a head slice over-counts its blocks (`P0.blockCount = 3` vs 1 real block left),
    `trimPagesFromTop` computes `dropBlocks = min(3, 2) = 2` and wipes out `P1`'s block `b1`
    completely (`res.blocks = []`) while keeping `P1("100:0", 1)`! -/
theorem counterexample_4a_trimPagesFromTop_overdrops_kept_page :
    let b0 := mkBlk "b0" "m0"
    let b1 := mkBlk "b1" "m1"
    let pages : List PageSlice := [{ pageCursor := "0:0", blockCount := 3 }, { pageCursor := "100:0", blockCount := 1 }]
    let res := trimPagesFromTop [b0, b1] pages "0:0" false 1
    res.blocks = [] ∧
    res.pages = [{ pageCursor := "100:0", blockCount := 1 }] ∧
    sumCounts res.pages ≠ res.blocks.length := by
  decide

/-- **Counterexample 4b (MEDIUM / DEFENSIVE-GAP): `trimPagesFromBottom` Keeps Dropped Page's Block & Reports `dropped = 0` When `sumCounts > blocks.length`**,
    plus `withInitialPage(live)` → `withDocument(ResetLive)` reaches `sumCounts > blocks.length` in `ChatState`! -/
theorem counterexample_4b_trimBottom_and_resetLive_drift :
    let b0   := mkBlk "b0" "m0"
    let b1   := mkBlk "b1" "m1"
    let liv1 := mkBlk "live:r1:0" "live:r1:a1"
    let liv2 := mkBlk "live:r1:1" "live:r1:a1"
    -- Real ChatState trace: withInitialPage(live) -> withDocument(ResetLive) breaks sumCounts == length
    let sInit := withInitialPage { blocks := [b0, liv1, liv2], cursor := "100:0", hasMore := true, liveRunId := "r1" }
    let sAfterReset := withDocument sInit [b0] false
    -- trimPagesFromBottom with over-counting kept slice
    let pages : List PageSlice := [{ pageCursor := "0:0", blockCount := 3 }, { pageCursor := "100:0", blockCount := 1 }]
    let res := trimPagesFromBottom [b0, b1] pages "0:0" false 1
    sumCounts sAfterReset.pages = 3 ∧
    sAfterReset.blocks.length = 1 ∧
    res.blocks = [b0, b1] ∧
    res.droppedFromBottom = 0 ∧
    sumCounts res.pages ≠ res.blocks.length := by
  decide

/-- **Counterexample 5 (MEDIUM / CALLER-MITIGATED): `refreshTailPage` Single-Page Branch (`pages.size ≤ 1`, `cut > 0`) Breaks `oldestCursor == pages[0].pageCursor`**:
    `PageWindowReducer.java` L139-140 labels ALL `correlated` blocks (including kept prefix `b1`
    from `"100:0"`) under `page.cursor()` (`"200:0"`), while L158 preserves `oldestCursor = "100:0"`. -/
theorem counterexample_5_refreshTailPage_single_page_cursor_mismatch :
    let b1 := mkBlk "b1" "m1"
    let b2 := mkBlk "b2" "m2"
    let b3 := mkBlk "b3" "m3"
    let s := withInitialPage { blocks := [b1, b2], cursor := "100:0", hasMore := true }
    let page : NativeSessionPage := { blocks := [b2, b3], cursor := "200:0", hasMore := true }
    let res := refreshTailPage s page
    res.oldestCursor = "100:0" ∧
    res.pages = [{ pageCursor := "200:0", blockCount := 3 }] ∧
    ¬ HeadCursorMatches res.oldestCursor res.pages := by
  refine ⟨by decide, by decide, ?_⟩
  intro hHead
  have heq := hHead { pageCursor := "200:0", blockCount := 3 } [] (by decide)
  exact absurd heq (by decide)

/-- **Counterexample 6 (MEDIUM / CALLER-MITIGATED & DEFENSIVE-GAP): `cursorsContiguous` / `cursorByteOffset` False Positives**:
    (a) `cursorsContiguous "" "99999:0" = true` (L227) — calling `appendNewerPage` after
        `refreshTailPage`'s gap branch (`droppedFromBottom = 1, nextCursor = ""`) with an
        arbitrary discontinuous page wipes `droppedFromBottom` to `0`!
    (b) `cursorsContiguous "0:foo" "0:bar" = true` — non-numeric suffixes ignored (L236-245).
    (c) `cursorsContiguous "1024:20" "1024:140" = true` — forward blockIndex skip (120 blocks skipped!)
        falsely treated as contiguous! -/
theorem counterexample_6_cursorsContiguous_false_positives :
    let b0 := mkBlk "b0" "m0"
    let b1 := mkBlk "b1" "m1"
    let b50 := mkBlk "b50" "m50"
    let b99 := mkBlk "b99" "m99"
    let sGap := refreshTailPage
      (withOlderPage (withInitialPage { blocks := [b1], cursor := "100:0", hasMore := true })
                     { blocks := [b0], cursor := "0:0", hasMore := false })
      { blocks := [b50], cursor := "500:0", hasMore := true }
    let sWiped := appendNewerPage sGap
      { blocks := [b99], cursor := "99999:0", hasMore := true, nextCursor := "", hasMoreNewer := false }
    cursorsContiguous "" "99999:0" = true ∧
    sGap.droppedFromBottom = 1 ∧
    sGap.nextCursor = "" ∧
    sWiped.droppedFromBottom = 0 ∧
    cursorsContiguous "0:foo" "0:bar" = true ∧
    cursorsContiguous "1024:20" "1024:140" = true := by
  decide

/-- **Counterexample 7 (LOW-MEDIUM / CALLER-MITIGATED): `trimPagesFromTop` Fabricates `hasMoreOlder = true` When Only Zero-Block Slices Are Dropped (L78)**: -/
theorem counterexample_7_trimPagesFromTop_zero_slice_fabricates_hasMoreOlder :
    let b1 := mkBlk "b1" "m1"
    let b2 := mkBlk "b2" "m2"
    let pages : List PageSlice := [{ pageCursor := "0:0", blockCount := 0 }, { pageCursor := "100:0", blockCount := 2 }]
    let res := trimPagesFromTop [b1, b2] pages "0:0" false 1
    res.blocks = [b1, b2] ∧
    res.hasMoreOlder = true := by
  decide

/-- **Counterexample 8 (LOW-MEDIUM / DEFENSIVE-GAP): `appendNewerPage` Misses `blocksSeq` Bump on Top-Trim (L213) & `BlockReducer.prependOlderPage` Leaks Intra-Page Duplicates (L171)**: -/
theorem counterexample_8_stale_blocksSeq_and_prepend_dup :
    let b0 := mkBlk "b0" "m0"
    let b1 := mkBlk "b1" "m1"
    let b2 := mkBlk "b2" "m2"
    -- 8a: s has 3 pages (> cap=2), newer adds 0 blocks -> trimPagesFromTop drops b0, yet blocksSeq stays 5!
    let sOver : ChatState :=
      { blocks := [b0, b1, b2]
        pages := [{ pageCursor := "0:0", blockCount := 1 },
                  { pageCursor := "100:0", blockCount := 1 },
                  { pageCursor := "200:0", blockCount := 1 }]
        oldestCursor := "0:0"
        hasMoreOlder := false
        blocksSeq := 5
        nextCursor := "200:0"
        hasMoreNewer := true }
    let resSeq := appendNewerPageWithCap 2 sOver
      { blocks := [b2], cursor := "200:0", hasMore := true, nextCursor := "", hasMoreNewer := false }
    -- 8b: prependOlderBlocks with duplicate b0 in older.blocks
    let prep := prependOlderBlocks [b1] [b0, b0]
    resSeq.blocks = [b1, b2] ∧
    resSeq.blocksSeq = sOver.blocksSeq ∧
    prep = [b0, b0, b1] ∧
    ¬ NoDupIds prep := by
  refine ⟨by decide, by decide, by decide, ?_⟩
  intro hNd
  unfold NoDupIds at hNd
  cases hNd with
  | cons hnot _ =>
      exact hnot (by decide)

/-! ### 4. Machine-Checked Fixed Models + Universal Correctness Theorems -/

/-- Strict decimal parser over the remaining characters (must be non-empty digits, no overflow). -/
def parseDecimalAll (acc : Nat) : List Char → Option Nat
  | []      => some acc
  | c :: cs =>
      if '0' ≤ c && c ≤ '9' then
        if acc > LONG_MAX_DIV10 then none
        else parseDecimalAll (acc * 10 + (c.toNat - '0'.toNat)) cs
      else none

def parseAfterColon (off : Nat) : List Char → Option (Nat × Nat)
  | []      => none
  | c :: cs =>
      if '0' ≤ c && c ≤ '9' then
        match parseDecimalAll (c.toNat - '0'.toNat) cs with
        | some idx => some (off, idx)
        | none     => none
      else none

def parseOffLoop (acc : Nat) : List Char → Option (Nat × Nat)
  | []       => none
  | ch :: cs =>
      if ch == ':' then parseAfterColon acc cs
      else if '0' ≤ ch && ch ≤ '9' then
        if acc > LONG_MAX_DIV10 then none
        else parseOffLoop (acc * 10 + (ch.toNat - '0'.toNat)) cs
      else none

/-- Strict compound cursor parser: accepts ONLY valid `"<byteOffset>:<blockIndex>"` decimal pairs. -/
def parseCompoundCursorFixed (c : String) : Option (Nat × Nat) :=
  match c.toList with
  | []       => none
  | ch :: cs =>
      if '0' ≤ ch && ch ≤ '9' then parseOffLoop (ch.toNat - '0'.toNat) cs
      else none

/-- **Fixed `cursorsContiguous`** (eliminating CE-6a and CE-6b):
    - Never returns `true` when `expectedNext` is empty;
    - Requires BOTH cursors to parse as valid `(byteOffset, blockIndex)` pairs;
    - Requires `o1 == o2 && i2 ≤ i1` (so `4096:120` → `4096:0` is valid, while `1024:20` → `1024:140`
      and `"0:foo"` → `"0:bar"` are rejected). -/
def cursorsContiguousFixed (expectedNext actualCursor : String) : Bool :=
  if expectedNext == "" then false
  else
    match parseCompoundCursorFixed expectedNext, parseCompoundCursorFixed actualCursor with
    | some (o1, i1), some (o2, i2) => o1 == o2 && i2 ≤ i1
    | _, _ => false

/-- **Fixed `trimPagesFromTop`** (eliminating CE-7):
    Preserves `hasMoreOlder` when `dropBlocks == 0` (`hasMoreOlder || dropBlocks > 0`). -/
def trimPagesFromTopFixed
    (blocks : List UiBlock)
    (pages : List PageSlice)
    (oldestCursor : String)
    (hasMoreOlder : Bool)
    (maxPages : Int) : PagedWindow :=
  let cap : Nat := max 1 maxPages.toNat
  if pages.length ≤ cap then
    { blocks            := blocks
      pages             := pages
      oldestCursor      := oldestCursor
      hasMoreOlder      := hasMoreOlder
      droppedFromBottom := 0 }
  else
    let dropPages  := pages.length - cap
    let dropBlocks := min (sumCounts (pages.take dropPages)) blocks.length
    let keptPages  := pages.drop dropPages
    let keptBlocks := blocks.drop dropBlocks
    let nextCursor := match keptPages with
      | []     => oldestCursor
      | p :: _ => p.pageCursor
    { blocks            := keptBlocks
      pages             := keptPages
      oldestCursor      := nextCursor
      hasMoreOlder      := hasMoreOlder || decide (dropBlocks > 0)
      droppedFromBottom := 0 }

/-- Counts leading blocks in `newerBlocks` that are already present in `seen` (skipped overlap prefix). -/
def countSkippedPrefix (seen : List String) : List UiBlock → Nat
  | []      => 0
  | b :: bs => if seen.contains b.blockId then 1 + countSkippedPrefix seen bs else 0

/-- Computes accurate slice cursor for `appendNewerPageFixed` (eliminating CE-2):
    when `newer.cursor` is a compound cursor `o2:i2` at the same byte offset as `expectedNext = o1:i1`,
    advances the slice's `blockIndex` to `max (i2 + skippedPrefix) i1`. -/
def resolveAppendedSliceCursor (expectedNext actualCursor : String) (skippedPrefix : Nat) : String :=
  match parseCompoundCursorFixed expectedNext, parseCompoundCursorFixed actualCursor with
  | some (o1, i1), some (o2, i2) =>
      if o1 == o2 then
        let effIdx := max (i2 + skippedPrefix) i1
        toString o2 ++ ":" ++ toString effIdx
      else actualCursor
  | _, some (o2, i2) =>
      if skippedPrefix > 0 then toString o2 ++ ":" ++ toString (i2 + skippedPrefix)
      else actualCursor
  | _, none => actualCursor

/-- **Fixed `appendNewerPage`** (eliminating CE-1a, CE-1b, CE-2, CE-6, CE-8a):
    1. Rejects non-contiguous responses BEFORE splicing or modifying `nextCursor`/`hasMoreNewer`
       whenever `s.droppedFromBottom > 0 || s.nextCursor != ""`;
    2. Computes compound slice cursor accurately via `resolveAppendedSliceCursor`;
    3. Uses `trimPagesFromTopFixed`;
    4. Checks `trimmed.blocks != s.blocks` (instead of `merged != s.blocks`) for `blocksSeq`. -/
def appendNewerPageFixed (maxPages : Nat) (s : ChatState) (newer : NativeSessionPage) : ChatState :=
  let needGuard := s.droppedFromBottom > 0 || s.nextCursor != ""
  let contiguous := cursorsContiguousFixed s.nextCursor newer.cursor
  if needGuard && !contiguous then
    s
  else
    let seen       := s.blocks.map (·.blockId)
    let skipPref   := countSkippedPrefix seen newer.blocks
    let addedBlks  := dedupNewerLoop seen newer.blocks
    let added      := addedBlks.length
    let merged     := s.blocks ++ addedBlks
    let posPages   := s.pages.filter (fun ps => decide (0 < ps.blockCount))
    let sliceCur   := resolveAppendedSliceCursor s.nextCursor newer.cursor skipPref
    let nextPages  := if added > 0 then posPages ++ [{ pageCursor := sliceCur, blockCount := (added : Int) }]
                      else posPages
    let trimmed    := trimPagesFromTopFixed merged nextPages s.oldestCursor s.hasMoreOlder (maxPages : Int)
    let moreNewer  := newer.hasMoreNewer
    let nextCur    := if moreNewer then newer.nextCursor else ""
    let nextDropped := if !moreNewer then 0 else s.droppedFromBottom - added
    let streaming  := newer.liveRunId != "" && !moreNewer && nextDropped == 0
    let nextSeq    := if trimmed.blocks != s.blocks then s.blocksSeq + 1 else s.blocksSeq
    { s with
      blocks            := trimmed.blocks
      pages             := trimmed.pages
      oldestCursor      := trimmed.oldestCursor
      hasMoreOlder      := trimmed.hasMoreOlder
      liveStreaming     := streaming
      blocksSeq         := nextSeq
      droppedFromBottom := nextDropped
      nextCursor        := nextCur
      hasMoreNewer      := moreNewer }

def maybeTrimTopFixed (maxPages : Nat) (blocks : List UiBlock) (pages : List PageSlice)
    (oldestCursor : String) (hasMoreOlder : Bool) : PagedWindow :=
  if pages.length > maxPages then
    trimPagesFromTopFixed blocks pages oldestCursor hasMoreOlder (maxPages : Int)
  else
    { blocks := blocks, pages := pages, oldestCursor := oldestCursor,
      hasMoreOlder := hasMoreOlder, droppedFromBottom := 0 }

/-- **Fixed `refreshTailPage`** (eliminating CE-3 & CE-5):
    1. In the gap branch: strips `live:*` blocks (`nonLive`), rebuilds `gapPages` via
       `partitionPrefix` so `sumCounts gapPages = nonLive.length ∧ allPositive gapPages`,
       and bumps `blocksSeq` if `nonLive != s.blocks || gapPages != s.pages`;
    2. In the single-page (`pages.length ≤ 1`) branch: when `cut > 0`, emits separate
       `[PageSlice(s.oldestCursor, cut), PageSlice(page.cursor, page.blocks.length)]`
       slices so `HeadCursorMatches nextOldest nextPages` holds universally! -/
def refreshTailPageFixed (maxPages : Nat) (s : ChatState) (page : NativeSessionPage) : ChatState :=
  let streaming := page.liveRunId != ""
  let nonLive   := s.blocks.filter (fun b => !isLiveBlock b)
  let tailIds   := page.blocks.map (·.blockId)
  let cut0      := findCutIdx tailIds nonLive
  if s.pages.length > 1 && cut0 == nonLive.length then
    match splitLast s.pages with
    | some (prefixPages, lastSlice) =>
        if lastSlice.pageCursor == page.cursor then
          let cut           := min nonLive.length (sumCounts prefixPages)
          let merged        := nonLive.take cut ++ page.blocks
          let nextPages     := buildMultiNextPages prefixPages lastSlice cut page.cursor page.blocks
          let nextOldest    := if cut == 0 then page.cursor else s.oldestCursor
          let nextMoreOlder := if cut == 0 then page.hasMore else s.hasMoreOlder
          let trimmed       := maybeTrimTopFixed maxPages merged nextPages nextOldest nextMoreOlder
          let changed       := trimmed.blocks != s.blocks || trimmed.pages != s.pages
          let nextBlocksSeq := if changed then s.blocksSeq + 1 else s.blocksSeq
          { s with
            blocks        := trimmed.blocks
            pages         := trimmed.pages
            oldestCursor  := trimmed.oldestCursor
            hasMoreOlder  := trimmed.hasMoreOlder
            liveStreaming := streaming
            blocksSeq     := nextBlocksSeq }
        else
          -- Fixed gap branch: strip zombie `live:*` blocks and reconcile `pages` to `nonLive.length`!
          let (partSlices, rem) := partitionPrefix prefixPages nonLive.length
          let gapPages := if rem > 0 then partSlices ++ [{ pageCursor := lastSlice.pageCursor, blockCount := (rem : Int) }]
                          else partSlices
          let changed := nonLive != s.blocks || gapPages != s.pages
          let nextBlocksSeq := if changed then s.blocksSeq + 1 else s.blocksSeq
          let nextDropped := max 1 (s.droppedFromBottom + 1)
          { s with
            blocks            := nonLive
            pages             := gapPages
            liveStreaming     := false
            blocksSeq         := nextBlocksSeq
            droppedFromBottom := nextDropped }
    | none => s
  else
    let cut := cut0
    let merged := nonLive.take cut ++ page.blocks
    let nextPages : List PageSlice :=
      if s.pages.length ≤ 1 then
        let headSlices := if cut > 0 then [{ pageCursor := s.oldestCursor, blockCount := (cut : Int) }] else []
        if !page.blocks.isEmpty then headSlices ++ [{ pageCursor := page.cursor, blockCount := (page.blocks.length : Int) }]
        else headSlices
      else
        match splitLast s.pages with
        | some (prefixPages, prevTail) => buildMultiNextPages prefixPages prevTail cut page.cursor page.blocks
        | none => []
    let nextOldest    := if cut == 0 then page.cursor else s.oldestCursor
    let nextMoreOlder := if cut == 0 then page.hasMore else s.hasMoreOlder
    let trimmed       := maybeTrimTopFixed maxPages merged nextPages nextOldest nextMoreOlder
    let changed       := trimmed.blocks != s.blocks || trimmed.pages != s.pages
    let nextBlocksSeq := if changed then s.blocksSeq + 1 else s.blocksSeq
    { s with
      blocks        := trimmed.blocks
      pages         := trimmed.pages
      oldestCursor  := trimmed.oldestCursor
      hasMoreOlder  := trimmed.hasMoreOlder
      liveStreaming := streaming
      blocksSeq     := nextBlocksSeq }

/-! #### Machine-Checked Universal Theorems on the Fixed Models -/

/-- **Fixed Theorem A1 (Empty Expected Cursor Is Never Contiguous)**: -/
theorem fixed_cursorsContiguous_empty_false (actual : String) :
    cursorsContiguousFixed "" actual = false := by
  rfl

/-- **Fixed Theorem A2 (Soundness of `cursorsContiguousFixed`)**:
    Whenever `cursorsContiguousFixed e a = true`, BOTH cursors strictly parse as valid
    decimal `(byteOffset, blockIndex)` pairs with `o1 = o2` and `i2 ≤ i1` (rejecting
    malformed suffixes and forward blockIndex skips). -/
theorem fixed_cursorsContiguous_sound (e a : String)
    (h : cursorsContiguousFixed e a = true) :
    ∃ o i1 i2,
      parseCompoundCursorFixed e = some (o, i1) ∧
      parseCompoundCursorFixed a = some (o, i2) ∧
      i2 ≤ i1 := by
  unfold cursorsContiguousFixed at h
  by_cases he : e == ""
  · simp [he] at h
  · simp only [he, Bool.false_eq_true, ↓reduceIte] at h
    cases hp1 : parseCompoundCursorFixed e with
    | none => simp [hp1] at h
    | some p1 =>
        cases hp2 : parseCompoundCursorFixed a with
        | none => simp [hp1, hp2] at h
        | some p2 =>
            rcases p1 with ⟨o1, i1⟩
            rcases p2 with ⟨o2, i2⟩
            simp only [hp1, hp2, Bool.and_eq_true, beq_iff_eq, decide_eq_true_eq] at h
            rcases h with ⟨rfl, hle⟩
            exact ⟨o1, i1, i2, rfl, rfl, hle⟩

/-- **Fixed Theorem B1 (Universal Non-Contiguous Guard in `appendNewerPageFixed`)**:
    For ANY state `s` with `s.droppedFromBottom > 0 ∨ s.nextCursor ≠ ""` and ANY non-contiguous
    `newer`, `appendNewerPageFixed` is a STRICT NO-OP — never splices across a gap, never
    clobbers `nextCursor` or `hasMoreNewer`, and never erases `droppedFromBottom`! -/
theorem fixed_appendNewerPage_noncontiguous_noop
    (cap : Nat) (s : ChatState) (newer : NativeSessionPage)
    (hGuard : s.droppedFromBottom > 0 ∨ s.nextCursor ≠ "")
    (hNonContig : cursorsContiguousFixed s.nextCursor newer.cursor = false) :
    appendNewerPageFixed cap s newer = s := by
  unfold appendNewerPageFixed
  have hNeed : (decide (s.droppedFromBottom > 0) || s.nextCursor != "") = true := by
    cases hGuard with
    | inl h1 => simp [h1]
    | inr h2 => simp [h2]
  simp [hNeed, hNonContig]

/-- Helper: `trimPagesFromTopFixed` preserves page cap, count conservation, `NoDup`, and positivity. -/
theorem trimPagesFromTopFixed_conserves_count
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hCons : sumCounts pages = blocks.length) :
    let res := trimPagesFromTopFixed blocks pages oc hm maxPages
    sumCounts res.pages = res.blocks.length := by
  unfold trimPagesFromTopFixed
  dsimp only
  split
  · exact hCons
  · have hsum := sumCounts_take_add_drop (pages.length - max 1 maxPages.toNat) pages
    simp only [List.length_drop]
    omega

theorem trimPagesFromTopFixed_pages_le_cap
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int) :
    (trimPagesFromTopFixed blocks pages oc hm maxPages).pages.length ≤ max 1 maxPages.toNat := by
  unfold trimPagesFromTopFixed
  dsimp only
  split
  · omega
  · simp [List.length_drop]; omega

theorem trimPagesFromTopFixed_preserves_nodup
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hNd : NoDupIds blocks) :
    NoDupIds (trimPagesFromTopFixed blocks pages oc hm maxPages).blocks := by
  unfold trimPagesFromTopFixed
  dsimp only
  split
  · exact hNd
  · exact NoDupIds_drop _ hNd

theorem trimPagesFromTopFixed_preserves_allPositive
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hPos : allPositive pages) :
    allPositive (trimPagesFromTopFixed blocks pages oc hm maxPages).pages := by
  unfold trimPagesFromTopFixed
  dsimp only
  split
  · exact hPos
  · exact allPositive_drop _ hPos

/-- **Fixed Theorem B2 (Universal Preservation of Conservation, Cap, `NoDup`, Positivity & `blocksSeq` Liveness in `appendNewerPageFixed`)**: -/
theorem fixed_appendNewerPage_preserves_invariants
    (cap : Nat) (hCap : cap ≥ 1)
    (s : ChatState) (newer : NativeSessionPage)
    (hCons : sumCounts s.pages = s.blocks.length)
    (hLen : s.pages.length ≤ cap)
    (hPos : allPositive s.pages)
    (hNd : NoDupIds s.blocks) :
    let res := appendNewerPageFixed cap s newer
    sumCounts res.pages = res.blocks.length ∧
    res.pages.length ≤ cap ∧
    allPositive res.pages ∧
    NoDupIds res.blocks ∧
    (res.blocks ≠ s.blocks → res.blocksSeq = s.blocksSeq + 1) := by
  unfold appendNewerPageFixed
  dsimp only
  split
  · refine ⟨hCons, hLen, hPos, hNd, fun hne => absurd rfl hne⟩
  · have hAddedCons : sumCounts
        (if (dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length > 0 then
          s.pages.filter (fun ps => decide (0 < ps.blockCount)) ++
            [{ pageCursor := resolveAppendedSliceCursor s.nextCursor newer.cursor
                  (countSkippedPrefix (s.blocks.map (·.blockId)) newer.blocks),
               blockCount := ((dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length : Int) }]
         else s.pages.filter (fun ps => decide (0 < ps.blockCount)))
        = (s.blocks ++ dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length := by
      by_cases hAdd : (dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length > 0
      · simp only [hAdd, ↓reduceIte, sumCounts_append, sumCounts_cons, sumCounts_nil,
          sumCounts_filter_pos, hCons, List.length_append]
        omega
      · simp only [hAdd, ↓reduceIte, sumCounts_filter_pos, hCons, List.length_append]
        omega
    have hNextPos : allPositive
        (if (dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length > 0 then
          s.pages.filter (fun ps => decide (0 < ps.blockCount)) ++
            [{ pageCursor := resolveAppendedSliceCursor s.nextCursor newer.cursor
                  (countSkippedPrefix (s.blocks.map (·.blockId)) newer.blocks),
               blockCount := ((dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length : Int) }]
         else s.pages.filter (fun ps => decide (0 < ps.blockCount))) := by
      split
      · rename_i hAdd
        apply allPositive_append (allPositive_filter_pos s.pages)
        intro p hp
        simp only [List.mem_singleton] at hp
        subst hp; dsimp only; omega
      · exact allPositive_filter_pos s.pages
    have hNdMerged : NoDupIds (s.blocks ++ dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks) := by
      unfold NoDupIds
      rw [List.map_append]
      apply NoDup.append hNd (dedupNewerLoop_nodup _ _)
      intro x hx hmem
      exact dedupNewerLoop_disjoint (s.blocks.map (·.blockId)) newer.blocks x hmem hx
    refine ⟨trimPagesFromTopFixed_conserves_count _ _ _ _ _ hAddedCons, ?_,
            trimPagesFromTopFixed_preserves_allPositive _ _ _ _ _ hNextPos,
            trimPagesFromTopFixed_preserves_nodup _ _ _ _ _ hNdMerged, ?_⟩
    · exact Nat.le_trans (trimPagesFromTopFixed_pages_le_cap _ _ _ _ _) (by omega)
    · intro hne
      dsimp only at hne ⊢
      have hneB : ((trimPagesFromTopFixed (s.blocks ++ dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks)
          (if (dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length > 0 then
            s.pages.filter (fun ps => decide (0 < ps.blockCount)) ++
              [{ pageCursor := resolveAppendedSliceCursor s.nextCursor newer.cursor
                    (countSkippedPrefix (s.blocks.map (·.blockId)) newer.blocks),
                 blockCount := ((dedupNewerLoop (s.blocks.map (·.blockId)) newer.blocks).length : Int) }]
           else s.pages.filter (fun ps => decide (0 < ps.blockCount)))
          s.oldestCursor s.hasMoreOlder (cap : Int)).blocks != s.blocks) = true := by
        simp [bne_iff_ne, hne]
      simp [hneB]

/-- **Fixed Theorem B3 (Compound Cursor Preservation in `appendNewerPageFixed`)**:
    In the exact Counterexample 2 scenario (`P2("4096:2")` bottom-trimmed, then restored via
    `?after=4096:2` returning `"4096:0"`), `appendNewerPageFixed` accurately labels the restored
    slice `"4096:2"`, so after `P1` is top-trimmed `oldestCursor = "4096:2"` (NOT `"4096:0"`)! -/
theorem fixed_appendNewerPage_compound_cursor_preserved :
    let bOld := mkBlk "b_old" "m0"
    let b0   := mkBlk "b0" "m1"
    let b1   := mkBlk "b1" "m1"
    let b2   := mkBlk "b2" "m1"
    let b3   := mkBlk "b3" "m1"
    let b4   := mkBlk "b4" "m2"
    let s0 := withInitialPage { blocks := [b2, b3], cursor := "4096:2", hasMore := true }
    let s1 := withOlderPageWithCap 2 s0 { blocks := [b0, b1], cursor := "4096:0", hasMore := true }
    let s2 := withOlderPageWithCap 2 s1 { blocks := [bOld], cursor := "3000:0", hasMore := true }
    let s3 := appendNewerPageFixed 2 s2
      { blocks := [b0, b1, b2, b3], cursor := "4096:0", hasMore := true, nextCursor := "5000:0", hasMoreNewer := true }
    let s4 := appendNewerPageFixed 2 s3
      { blocks := [b4], cursor := "5000:0", hasMore := true, nextCursor := "", hasMoreNewer := false }
    s3.pages = [{ pageCursor := "4096:0", blockCount := 2 }, { pageCursor := "4096:2", blockCount := 2 }] ∧
    s4.blocks = [b2, b3, b4] ∧
    s4.oldestCursor = "4096:2" := by
  decide

/-- Helper: filtering out `isLiveBlock` yields zero live blocks. -/
theorem hasLiveBlock_filter_nonLive (bs : List UiBlock) :
    hasLiveBlock (bs.filter (fun b => !isLiveBlock b)) = false := by
  unfold hasLiveBlock
  induction bs with
  | nil => rfl
  | cons b rest ih =>
      cases h : isLiveBlock b
      · simp [List.filter, h, List.any_cons, ih]
      · simp [List.filter, h, ih]

theorem maybeTrimTopFixed_invariants (maxPages : Nat)
    (blocks : List UiBlock) (pages : List PageSlice) (oc : String) (hm : Bool)
    (hSum : sumCounts pages = blocks.length) (hPos : allPositive pages) :
    let res := maybeTrimTopFixed maxPages blocks pages oc hm
    sumCounts res.pages = res.blocks.length ∧ allPositive res.pages := by
  unfold maybeTrimTopFixed
  dsimp only
  split
  · exact ⟨trimPagesFromTopFixed_conserves_count _ _ _ _ _ hSum,
           trimPagesFromTopFixed_preserves_allPositive _ _ _ _ _ hPos⟩
  · exact ⟨hSum, hPos⟩

/-- **Fixed Theorem C1 (`refreshTailPageFixed` Gap Branch Eliminates Live Leak & Conserves Count)**:
    For ANY `s` and `page` hitting the gap branch of `refreshTailPageFixed`:
    1. `hasLiveBlock res.blocks = false` (zero zombie `live:*` blocks!),
    2. `res.liveStreaming = false`,
    3. `sumCounts res.pages = res.blocks.length` (block-count conservation restored!),
    4. `allPositive res.pages`,
    5. `res.droppedFromBottom ≥ 1`! -/
theorem fixed_refreshTailPage_gap_clean
    (maxPages : Nat) (s : ChatState) (page : NativeSessionPage)
    (hGap : isRefreshGapBranch s page) :
    let res := refreshTailPageFixed maxPages s page
    hasLiveBlock res.blocks = false ∧
    res.liveStreaming = false ∧
    sumCounts res.pages = res.blocks.length ∧
    allPositive res.pages ∧
    res.droppedFromBottom ≥ 1 := by
  rcases hGap with ⟨hGt1, hCutEq, pref, lastSlice, hSplit, hCurNe⟩
  unfold refreshTailPageFixed
  dsimp only
  have hCond : (s.pages.length > 1 && findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) ==
      (s.blocks.filter (fun b => !isLiveBlock b)).length) = true := by
    simp [hGt1, hCutEq]
  simp only [hCond, ↓reduceIte, hSplit]
  have hNeB : (lastSlice.pageCursor == page.cursor) = false := by
    simp [hCurNe]
  simp only [hNeB, Bool.false_eq_true, ↓reduceIte]
  have hSum := partitionPrefix_sum pref (s.blocks.filter (fun b => !isLiveBlock b)).length
  have hPos := partitionPrefix_allPositive pref (s.blocks.filter (fun b => !isLiveBlock b)).length
  refine ⟨hasLiveBlock_filter_nonLive s.blocks, trivial, ?_, ?_, by omega⟩
  · split
    · simp only [sumCounts_append, sumCounts_cons, sumCounts_nil]
      omega
    · omega
  · split
    · rename_i hrem
      apply allPositive_append hPos
      intro p hp
      simp only [List.mem_singleton] at hp
      subst hp; dsimp only; omega
    · exact hPos

/-- **Fixed Theorem C2 (`refreshTailPageFixed` Conserves Block Count Across ALL Branches)**: -/
theorem fixed_refreshTailPage_conserves_count_all_paths
    (maxPages : Nat)
    (s : ChatState) (page : NativeSessionPage) :
    let res := refreshTailPageFixed maxPages s page
    sumCounts res.pages = res.blocks.length ∧ allPositive res.pages := by
  by_cases hGap : isRefreshGapBranch s page
  · have h := fixed_refreshTailPage_gap_clean maxPages s page hGap
    exact ⟨h.2.2.1, h.2.2.2.1⟩
  · unfold refreshTailPageFixed
    dsimp only
    by_cases hMultiZero : (s.pages.length > 1 &&
        findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) ==
        (s.blocks.filter (fun b => !isLiveBlock b)).length) = true
    · simp only [hMultiZero, ↓reduceIte]
      have hGt1 : s.pages.length > 1 := by
        simp only [Bool.and_eq_true, decide_eq_true_eq, beq_iff_eq] at hMultiZero; exact hMultiZero.1
      have hCutEq : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) =
          (s.blocks.filter (fun b => !isLiveBlock b)).length := by
        simp only [Bool.and_eq_true, decide_eq_true_eq, beq_iff_eq] at hMultiZero; exact hMultiZero.2
      rcases splitLast_some_of_length_gt_one hGt1 with ⟨pref, lastSlice, hSplit⟩
      rw [hSplit]; dsimp only
      have hCurEq : lastSlice.pageCursor = page.cursor :=
        Classical.byContradiction fun hne => hGap ⟨hGt1, hCutEq, pref, lastSlice, hSplit, hne⟩
      simp only [hCurEq, beq_self_eq_true, ↓reduceIte]
      have hProps := buildMultiNextPages_props pref lastSlice
        (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) page.cursor page.blocks
      have hSumEq : sumCounts (buildMultiNextPages pref lastSlice
          (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) page.cursor page.blocks) =
          ((s.blocks.filter (fun b => !isLiveBlock b)).take
            (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) ++ page.blocks).length := by
        have hLen : ((s.blocks.filter (fun b => !isLiveBlock b)).take
            (min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref)) ++ page.blocks).length =
            min (s.blocks.filter (fun b => !isLiveBlock b)).length (sumCounts pref) + page.blocks.length := by
          simp [List.length_take]
        rw [hLen]; exact hProps.1
      exact maybeTrimTopFixed_invariants maxPages _ _ _ _ hSumEq hProps.2
    · simp only [hMultiZero, Bool.false_eq_true, ↓reduceIte]
      have hCutLe : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) ≤
          (s.blocks.filter (fun b => !isLiveBlock b)).length :=
        findCutIdx_le _ _
      have hMergedLen : ((s.blocks.filter (fun b => !isLiveBlock b)).take
          (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length =
          findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) + page.blocks.length := by
        simp [List.length_take]; omega
      by_cases hLe1 : s.pages.length ≤ 1
      · simp only [hLe1, ↓reduceIte]
        have hHeadSum : sumCounts (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
            [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
          else []) = findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) := by
          split <;> simp [sumCounts] <;> omega
        have hHeadPos : allPositive (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
            [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
          else []) := by
          split
          · rename_i hc; intro p hp; simp only [List.mem_singleton] at hp; subst hp; dsimp only; omega
          · intro p hp; simp at hp
        have hSumEq : sumCounts
            (if !page.blocks.isEmpty then
              (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
                [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
               else []) ++
                [{ pageCursor := page.cursor, blockCount := (page.blocks.length : Int) }]
             else (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
                [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
               else []))
            = ((s.blocks.filter (fun b => !isLiveBlock b)).take
                (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length := by
          rw [hMergedLen]
          cases hEmp : page.blocks.isEmpty
          · simp only [Bool.not_false, ↓reduceIte, sumCounts_append, sumCounts_cons, sumCounts_nil, hHeadSum]; omega
          · have hz := List.isEmpty_iff_length_eq_zero.mp hEmp
            simp only [Bool.not_true, Bool.false_eq_true, ↓reduceIte, hHeadSum, hz, Nat.add_zero]
        have hPosAll : allPositive
            (if !page.blocks.isEmpty then
              (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
                [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
               else []) ++
                [{ pageCursor := page.cursor, blockCount := (page.blocks.length : Int) }]
             else (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
                [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
               else [])) := by
          cases hEmp : page.blocks.isEmpty
          · simp only [Bool.not_false, ↓reduceIte]
            have hLenP : page.blocks.length > 0 := by
              cases hB : page.blocks with
              | nil => rw [hB] at hEmp; simp at hEmp
              | cons _ _ => simp
            apply allPositive_append hHeadPos
            intro p hp; simp only [List.mem_singleton] at hp; subst hp; dsimp only; omega
          · simpa using hHeadPos
        exact maybeTrimTopFixed_invariants maxPages _ _ _ _ hSumEq hPosAll
      · have hGt1 : s.pages.length > 1 := by omega
        simp only [hLe1, ↓reduceIte]
        rcases splitLast_some_of_length_gt_one hGt1 with ⟨pref, prevTail, hSplit⟩
        rw [hSplit]; dsimp only
        have hProps := buildMultiNextPages_props pref prevTail
          (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) page.cursor page.blocks
        have hSumEq : sumCounts (buildMultiNextPages pref prevTail
            (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) page.cursor page.blocks) =
            ((s.blocks.filter (fun b => !isLiveBlock b)).take
              (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b))) ++ page.blocks).length := by
          rw [hMergedLen]; exact hProps.1
        exact maybeTrimTopFixed_invariants maxPages _ _ _ _ hSumEq hProps.2

/-- **Fixed Theorem C3 (`refreshTailPageFixed` Single-Page Head-Cursor Sync, Eliminating CE-5)**:
    Whenever `s.pages.length ≤ 1` and `maxPages ≥ 2`, `refreshTailPageFixed` ALWAYS satisfies
    `HeadCursorMatches res.oldestCursor res.pages`! -/
theorem fixed_refreshTailPage_single_page_head_cursor_sync
    (maxPages : Nat) (hCap : maxPages ≥ 2)
    (s : ChatState) (page : NativeSessionPage)
    (hLe1 : s.pages.length ≤ 1) :
    let res := refreshTailPageFixed maxPages s page
    HeadCursorMatches res.oldestCursor res.pages := by
  unfold refreshTailPageFixed
  dsimp only
  have hNotGt1 : (s.pages.length > 1 &&
      findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) ==
      (s.blocks.filter (fun b => !isLiveBlock b)).length) = false := by
    have : ¬ (s.pages.length > 1) := by omega
    simp [this]
  simp only [hNotGt1, Bool.false_eq_true, ↓reduceIte, hLe1]
  unfold maybeTrimTopFixed
  have hNextLenLe2 :
      (if !page.blocks.isEmpty then
        (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
          [({ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) } : PageSlice)]
         else []) ++
          [{ pageCursor := page.cursor, blockCount := (page.blocks.length : Int) }]
       else (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
          [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
         else [])).length ≤ 2 := by
    cases page.blocks.isEmpty <;>
      by_cases hc : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 <;>
      simp [hc]
  have hNotTrim : ¬ ((if !page.blocks.isEmpty then
        (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
          [({ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) } : PageSlice)]
         else []) ++
          [{ pageCursor := page.cursor, blockCount := (page.blocks.length : Int) }]
       else (if findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 then
          [{ pageCursor := s.oldestCursor, blockCount := (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) : Int) }]
         else [])).length > maxPages) := by
    omega
  simp only [hNotTrim, ↓reduceIte]
  intro p rest hEq
  by_cases hc : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) = 0
  · simp only [hc, beq_self_eq_true, ↓reduceIte]
    cases hEmp : page.blocks.isEmpty
    · simp [hc, hEmp] at hEq
      rcases hEq with ⟨rfl, _⟩
      rfl
    · simp [hc, hEmp] at hEq
  · have hcPos : findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) > 0 := by omega
    have hcNe : (findCutIdx (page.blocks.map (·.blockId)) (s.blocks.filter (fun b => !isLiveBlock b)) == 0) = false := by simp [hc]
    simp only [hcNe, Bool.false_eq_true, ↓reduceIte]
    cases hEmp : page.blocks.isEmpty
    · simp [hcPos, hEmp] at hEq
      rcases hEq with ⟨rfl, _⟩
      rfl
    · simp [hcPos, hEmp] at hEq
      rcases hEq with ⟨rfl, _⟩
      rfl

/-- **Fixed Theorem D1 (`trimPagesFromTopFixed` Never Fabricates `hasMoreOlder` on Zero-Block Drop)**: -/
theorem fixed_trimPagesFromTop_zero_drop_preserves_hasMoreOlder
    (blocks : List UiBlock) (pages : List PageSlice)
    (oc : String) (hm : Bool) (maxPages : Int)
    (hZeroDrop : sumCounts (pages.take (pages.length - max 1 maxPages.toNat)) = 0) :
    (trimPagesFromTopFixed blocks pages oc hm maxPages).hasMoreOlder = hm := by
  unfold trimPagesFromTopFixed
  dsimp only
  split
  · rfl
  · simp [hZeroDrop]

/-! ### 5. Axiom Audit (Confirm Zero `sorryAx`, Zero Custom Axioms) -/

#print axioms trimPagesFromBottom_pages_le_cap
#print axioms trimPagesFromBottom_preserves_order
#print axioms trimPagesFromBottom_blocks_plus_dropped
#print axioms trimPagesFromBottom_conserves_count
#print axioms trimPagesFromBottom_preserves_nodup
#print axioms trimPagesFromBottom_preserves_top_meta
#print axioms trimPagesFromTop_pages_le_cap
#print axioms trimPagesFromTop_preserves_order
#print axioms trimPagesFromTop_conserves_count
#print axioms trimPagesFromTop_preserves_nodup
#print axioms trimPagesFromTop_head_cursor_sync
#print axioms appendNewerPage_pages_le_cap
#print axioms appendNewerPage_preserves_nodup
#print axioms appendNewerPage_conserves_count
#print axioms appendNewerPage_all_slices_positive
#print axioms refreshTailPage_merge_invariants
#print axioms refreshTailPage_preserves_nodup
#print axioms cursorsContiguous_refl

#print axioms counterexample_1a_noncontiguous_append_splices_and_clobbers_cursor
#print axioms counterexample_1b_two_step_silent_gap_erasure
#print axioms counterexample_2_compound_cursor_append_mislabels_slice
#print axioms counterexample_3_refreshTailPage_gap_leaks_live_and_breaks_conservation
#print axioms counterexample_4a_trimPagesFromTop_overdrops_kept_page
#print axioms counterexample_4b_trimBottom_and_resetLive_drift
#print axioms counterexample_5_refreshTailPage_single_page_cursor_mismatch
#print axioms counterexample_6_cursorsContiguous_false_positives
#print axioms counterexample_7_trimPagesFromTop_zero_slice_fabricates_hasMoreOlder
#print axioms counterexample_8_stale_blocksSeq_and_prepend_dup

#print axioms fixed_cursorsContiguous_empty_false
#print axioms fixed_cursorsContiguous_sound
#print axioms fixed_appendNewerPage_noncontiguous_noop
#print axioms fixed_appendNewerPage_preserves_invariants
#print axioms fixed_appendNewerPage_compound_cursor_preserved
#print axioms fixed_refreshTailPage_gap_clean
#print axioms fixed_refreshTailPage_conserves_count_all_paths
#print axioms fixed_refreshTailPage_single_page_head_cursor_sync
#print axioms fixed_trimPagesFromTop_zero_drop_preserves_hasMoreOlder

end HachiNeo.PageWindow
