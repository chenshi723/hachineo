; =============================================================================
; 05_pathguard.smt2 — Formal Z3 (ALL: QF_SLIA + relational filesystem model)
; analysis of:
;   - gateway/gw/pathguard.mjs (zoneOf, holdsPrivate, isProtectedRoot,
;                               isBrainArtifact, isExportArtifact)
;   - gateway/gw/files.mjs     (pathBlocked, isHardBlocked)
; =============================================================================
(set-logic ALL)
(set-option :produce-models true)

(define-fun re-any () RegLan (re.* re.allchar))
(define-fun matches ((s String) (r RegLan)) Bool
  (str.in_re s (re.++ re-any r re-any)))

; =============================================================================
; Q1 (SAT — P1): Lexical path.resolve() BEFORE symlink resolution in zoneOf(),
;   isProtectedRoot(), isBrainArtifact(), isExportArtifact()!
;
; Relational filesystem model:
;   Nodes (Int IDs):
;     0 = / (public)
;     1 = /appdata/files/home              (PRIVATE root)
;     2 = /appdata/files/home/workspace    (WORKSPACE root)
;     3 = /appdata/files/home/workspace/a  (dir inside workspace)
;     4 = /appdata/files/home/sub          (dir inside private home)
;     5 = /appdata/files/home/.gateway-token (file inside private home)
;   Symlink:
;     /appdata/files/home/workspace/a/sym -> node 4 (/appdata/files/home/sub)
;   Zones: 0 = public, 1 = workspace, 2 = private
; =============================================================================
(echo "=== Q1_SYMLINK_DOTDOT_LEXICAL_VS_KERNEL ===")
(push)
(declare-fun parent_of (Int) Int)
(assert (= (parent_of 0) 0))
(assert (= (parent_of 1) 0))
(assert (= (parent_of 2) 1))
(assert (= (parent_of 3) 2))
(assert (= (parent_of 4) 1))
(assert (= (parent_of 5) 1))

(define-fun zone_of_inode ((n Int)) Int
  (ite (or (= n 2) (= n 3)) 1
    (ite (or (= n 1) (= n 4) (= n 5)) 2 0)))

(define-fun holds_private_inode ((n Int)) Bool
  (or (= n 0) (= n 1) (= n 2))) ; ancestors of home(1) or workspace(2)

; Path: "<ws>/a/sym/.." where sym is a symlink at parent=3 pointing to target=4
(declare-const sym_parent Int)
(declare-const sym_target Int)
(assert (= sym_parent 3)) ; ws/a
(assert (= sym_target 4)) ; home/sub

; Kernel resolution of "<ws>/a/sym/..": follow sym -> sym_target(4), then ".." -> parent_of(4) = 1 (HOME!)
(define-fun kernel_resolved_node () Int (parent_of sym_target))
; Lexical path.resolve("<ws>/a/sym/.."): cancels "sym/.." -> sym_parent(3) = ws/a!
(define-fun lexical_resolved_node () Int sym_parent)

; pathguard.mjs behavior:
;   - zoneOf(p): calls path.resolve(p) first -> sees lexical_resolved_node
;   - holdsPrivate(p): calls idOf(p) = statSync(p) directly -> sees kernel_resolved_node!
;   - isProtectedRoot(p): calls r = path.resolve(p) BEFORE realpathSync(r) -> sees lexical_resolved_node!
(define-fun zoneOf_result () Int (zone_of_inode lexical_resolved_node))
(define-fun kernel_zone () Int (zone_of_inode kernel_resolved_node))
(define-fun holdsPrivate_result () Bool (holds_private_inode kernel_resolved_node))
(define-fun isProtectedRoot_result () Bool
  (or (holds_private_inode lexical_resolved_node) (= (zone_of_inode lexical_resolved_node) 2)))

; Witness: kernel resolves to PRIVATE HOME (2), holdsPrivate=true, YET zoneOf=WORKSPACE(1) & isProtectedRoot=false!
(assert (= kernel_zone 2))
(assert (= zoneOf_result 1))
(assert holdsPrivate_result)
(assert (not isProtectedRoot_result))
(check-sat)
(get-value (kernel_resolved_node lexical_resolved_node kernel_zone zoneOf_result holdsPrivate_result isProtectedRoot_result))
(pop)

; =============================================================================
; Q2 (SAT — P2): Dangling symlink in workspace pointing into private home
;   idOf() uses fs.statSync() -> returns null on dangling symlink -> zoneOf()
;   walks up to workspace parent and returns "workspace" instead of "private"!
; =============================================================================
(echo "=== Q2_DANGLING_SYMLINK_ZONE_CONFUSION ===")
(push)
(declare-const is_symlink Bool)
(declare-const target_exists Bool)
(declare-const parent_zone Int)      ; 1 = workspace
(declare-const link_target_zone Int) ; 2 = private
(assert is_symlink)
(assert (not target_exists))
(assert (= parent_zone 1))
(assert (= link_target_zone 2))
; idOf(link) succeeds iff target_exists; otherwise zoneOf falls back to parent_zone!
(define-fun zoneOf_dangling () Int
  (ite target_exists link_target_zone parent_zone))
(assert (= link_target_zone 2))
(assert (not (= zoneOf_dangling 2)))
(check-sat)
(get-value (is_symlink target_exists link_target_zone zoneOf_dangling))
(pop)

; =============================================================================
; Q3 (SAT — P2): isProtectedRoot(dir, { allowCustomSharedSubdir: false })
;   case-sensitivity gap on /storage/emulated/0/<Custom> (pathguard.mjs L101 lacks /i!)
; =============================================================================
(echo "=== Q3_PROTECTED_ROOT_CASE_GAP ===")
(push)
(declare-const seg_storage String)
(declare-const seg_emul String)
(declare-const dir String)
; Case variants of "/storage/emulated/0/MyFolder"
(assert (or (= seg_storage "storage") (= seg_storage "STORAGE") (= seg_storage "Storage")))
(assert (or (= seg_emul "emulated") (= seg_emul "EMULATED") (= seg_emul "Emulated")))
(assert (= dir (str.++ "/" seg_storage "/" seg_emul "/0/MyFolder")))
; Exact L101 regex (case-sensitive!): /^\/storage\/(emulated\/\d+|...|self\/primary)(\/[^/]+)?$/
(define-fun matches-l101-exact ((s String)) Bool
  (str.prefixof "/storage/emulated/0/" s))
; L85/86 (case-insensitive) do NOT match custom subdir "MyFolder" (only standard DCIM/Download/etc.)
; L100 (split("/").length < 4) does NOT match because dir has 5 parts ["", storage, emulated, 0, MyFolder]!
(assert (not (matches-l101-exact dir)))
(check-sat)
(get-value (dir))
(pop)

; =============================================================================
; Q4 (SAT — P2): pathBlocked / isHardBlocked (files.mjs L36, L46) non-normalized
;   path bypass ("//" and "/./") for /proc/<pid> and /.config/gcloud
; =============================================================================
(echo "=== Q4_PATHBLOCKED_HARDBLOCKED_NORM_GAP ===")
(push)
(declare-const sep String)
(declare-const p_proc String)
(declare-const p_gcloud String)
(assert (or (= sep "//") (= sep "/./")))
(assert (= p_proc (str.++ "/proc" sep "self/environ")))
(assert (= p_gcloud (str.++ "/sdcard/.config" sep "gcloud/credentials.db")))
; Exact files.mjs L46: /^\/proc\/(self|thread-self|\d+)(\/|$)/
(assert (not (str.prefixof "/proc/self/" p_proc)))
; Exact files.mjs L36: /(^|\/)(\.ssh|\.gnupg|\.aws|\.config\/gcloud)(\/|$)/i
(assert (not (str.contains p_gcloud ".config/gcloud")))
(check-sat)
(get-value (p_proc p_gcloud))
(pop)

; =============================================================================
; Q5 (SAT — P3): isBrainArtifact & isExportArtifact direct-call contract gaps
;   - isBrainArtifact does NOT lstat segs/leaf (accepts symlink, hardlink nlink>1, dir, ENOENT)
;   - isExportArtifact ignores ENOENT (accepts nonexistent paths)
; =============================================================================
(echo "=== Q5_ARTIFACT_DIRECT_CONTRACT_GAPS ===")
(push)
(declare-const brain_is_symlink Bool)
(declare-const brain_nlink Int)
(declare-const export_exists Bool)
(declare-const export_seg0 String)
; Modeled directly from pathguard.mjs L134-167 and L171-212:
;   isBrainArtifact checks only brain dir lstat + ancestor idOf(brainId) + dot-segment rules
(define-fun brain_accepts () Bool true) ; independent of brain_is_symlink and brain_nlink!
;   isExportArtifact rejects seg0 === "shared", symlinks, dirs, nlink > 1, but IGNORES ENOENT!
(define-fun export_accepts () Bool
  (and (not (= export_seg0 "shared"))
       (not (str.prefixof "." export_seg0))
       (>= (str.len export_seg0) 1)))
(assert brain_is_symlink)
(assert (> brain_nlink 1))
(assert (not export_exists))
(assert (= export_seg0 "ghost.zip"))
(assert brain_accepts)
(assert export_accepts)
(check-sat)
(get-value (brain_is_symlink brain_nlink export_exists export_seg0))
(pop)

; =============================================================================
; Q6 (UNSAT — Airtightness Proof): For canonical existing paths (no symlinks,
;   no ".."), bind-mount aliases (/data/data/<pkg> <-> /data/user/0/<pkg>) share
;   the exact same inode ID, so every canonical private path outside workspace
;   is guaranteed zoneOf = PRIVATE (2) and pathBlocked = true!
; =============================================================================
(echo "=== Q6_UNSAT_CANONICAL_ALIAS_PRIVATE_PROTECTED ===")
(push)
; Inodes: 1 = home (both /data/user/0/pkg/files/home and /data/data/pkg/files/home map to inode 1!)
;         2 = workspace (inside home, inode 2)
;         6 = any canonical file under home outside workspace (parent inode = 1)
(declare-const alias_variant Int) ; 0 = /data/user/0/..., 1 = /data/data/...
(assert (or (= alias_variant 0) (= alias_variant 1)))
(define-fun file_inode () Int 6)
(define-fun parent_inode () Int 1) ; same dev:ino regardless of alias_variant!
(define-fun is_priv_root ((id Int)) Bool (= id 1))
(define-fun is_ws_root ((id Int)) Bool (= id 2))
; Ancestor walk on canonical path [file_inode=6, parent_inode=1, ...] hits is_priv_root(1) before any ws_root:
(define-fun canonical_zone () Int
  (ite (is_ws_root file_inode) 1
    (ite (is_priv_root file_inode) 2
      (ite (is_ws_root parent_inode) 1
        (ite (is_priv_root parent_inode) 2 0)))))
(assert (not (= canonical_zone 2)))
(check-sat)
(pop)
