; =============================================================================
; 02_cc_seal.smt2 — Formal Z3 policy analysis of gateway/guard/cc-seal.mjs
; and gateway/gw/claudeseal.mjs (binary integrity verification & fail-closed
; guarantees in sealed production releases).
; =============================================================================
(set-logic QF_LIA)
(set-option :produce-models true)

; Environment & deployment inputs
(declare-const sealed Bool)                 ; edition.mjs::sealed()
(declare-const deployed Bool)               ; claudeseal.mjs: fs.existsSync(HERE/FILES)
(declare-const sibling_home_exists Bool)    ; basename(HERE)=="app" && exists(../home)
(declare-const ccapp_test Bool)             ; process.env.CCAPP_TEST === "1"
(declare-const verify_only Bool)            ; argv[0] === "--verify-only"
(declare-const req_bin_given Bool)          ; verify_only && Boolean(argv[1])
(declare-const home_overridden Bool)        ; terminal sets HOME / CCAPP_AGY to untrusted dir
(declare-const current_repointed Bool)      ; siblingHome/.../agy/current symlink points outside home
(declare-const bin_exists Bool)             ; realpathSync(BIN) succeeds
(declare-const req_matches_bin Bool)        ; realpathSync(reqBin) === realpathSync(BIN)
(declare-const manifest_matches_bin Bool)   ; dirname(realpath(BIN))/manifest.json sha256 matches & no .mismatch

; Derived anchor selection — exact model of cc-seal.mjs lines 36-42:
;   use_immutable_anchor = !ccapp_test && sibling_home_exists
(define-fun use_immutable_anchor () Bool
  (and (not ccapp_test) sibling_home_exists))

; Effective binary comes from official siblingHome/agy only when:
;   use_immutable_anchor && !current_repointed && bin_exists
;   (or !home_overridden && !current_repointed && bin_exists)
(define-fun bin_is_official_location () Bool
  (and bin_exists
       (not current_repointed)
       (or use_immutable_anchor (not home_overridden))))

; Exact model of claudeSeal(BIN, { home }) in claudeseal.mjs lines 65-115:
;   Returns tri-state: 1 => {ok: true}, 0 => {ok: false}, -1 => {ok: null}
;   Note: cc-seal.mjs calls claudeSeal(BIN, { home }) WITHOUT force=true!
(define-fun claude_seal_result () Int
  (ite (not deployed)
       (- 1)                                ; L66: if (!DEPLOYED && !force) return { ok: null, why: "dev" }
       (ite (not bin_exists)
            (- 1)                           ; L68: catch { return { ok: null, why: "missing" } }
            (ite manifest_matches_bin 1 0)))) ; L79-105: ok: true iff manifest & sha256 match

; Exact model of cc-seal.mjs exit code (0 = ALLOW, 4 = DENY):
(define-fun req_check_fails () Bool
  (and req_bin_given (or (not bin_exists) (not req_matches_bin))))

(define-fun cc_seal_allows () Bool
  (ite (not sealed)
       true                                 ; L25: if (!sealed()) exit(0)
       (and (not req_check_fails)           ; L44-53: if (reqBin) require realReq && realDef && realReq === realDef
            (not (= claude_seal_result 0))))) ; L55: if (cs.ok === false) exit(4) -- NOTE: ok === null PASSES!

; Structural consistency: req_bin_given implies verify_only
(assert (=> req_bin_given verify_only))

; =============================================================================
; Q1 (SAT — P1): Terminal CCAPP_TEST=1 bypasses immutable siblingHome anchor
;   Under full sealed production deployment (sealed, deployed, sibling_home_exists,
;   verify_only, req_bin_given, !current_repointed), can an untrusted binary
;   outside official location pass cc-seal.mjs?
; =============================================================================
(echo "=== Q1_CCAPP_TEST_ENV_BYPASS ===")
(push)
(assert sealed)
(assert deployed)
(assert sibling_home_exists)
(assert verify_only)
(assert req_bin_given)
(assert (not current_repointed))
(assert (not bin_is_official_location))
(assert cc_seal_allows)
(check-sat)
(get-value (ccapp_test home_overridden req_matches_bin manifest_matches_bin claude_seal_result))
(pop)

; =============================================================================
; Q2 (SAT — P2): Policy contradiction between sealed() and DEPLOYED (HERE/FILES)
;   Under sealed=true, ccapp_test=false, tampered binary (manifest_matches_bin=false),
;   can cc-seal.mjs still exit 0 (fail-open)?
; =============================================================================
(echo "=== Q2_SEALED_VS_DEPLOYED_FAIL_OPEN ===")
(push)
(assert sealed)
(assert (not ccapp_test))
(assert sibling_home_exists)
(assert verify_only)
(assert req_bin_given)
(assert bin_exists)
(assert req_matches_bin)
(assert (not manifest_matches_bin))
(assert cc_seal_allows)
(check-sat)
(get-value (deployed claude_seal_result))
(pop)

; =============================================================================
; Q3 (SAT — P2): Fail-open on missing BIN when reqBin is not passed
;   Under sealed=true, deployed=true, ccapp_test=false, bin_exists=false,
;   can cc-seal.mjs exit 0 instead of 4?
; =============================================================================
(echo "=== Q3_MISSING_BIN_FAIL_OPEN ===")
(push)
(assert sealed)
(assert deployed)
(assert (not ccapp_test))
(assert sibling_home_exists)
(assert (not bin_exists))
(assert cc_seal_allows)
(check-sat)
(get-value (verify_only req_bin_given claude_seal_result))
(pop)

; =============================================================================
; Q4 (SAT — P2): claudeseal.mjs ignores { home } anchor when current symlink
;   is repointed outside siblingHome
; =============================================================================
(echo "=== Q4_CURRENT_SYMLINK_ESCAPE_HOME ===")
(push)
(assert sealed)
(assert deployed)
(assert (not ccapp_test))
(assert sibling_home_exists)
(assert verify_only)
(assert req_bin_given)
(assert (not bin_is_official_location))
(assert cc_seal_allows)
(check-sat)
(get-value (current_repointed req_matches_bin manifest_matches_bin))
(pop)

; =============================================================================
; Q5 (UNSAT — Airtightness Proof):
;   When sealed && deployed && !ccapp_test && sibling_home_exists && req_bin_given
;   && !current_repointed, cc_seal_allows => bin_is_official_location &&
;   req_matches_bin && manifest_matches_bin!
; =============================================================================
(echo "=== Q5_UNSAT_SEALED_HARDENED_INVARIANT ===")
(push)
(assert sealed)
(assert deployed)
(assert (not ccapp_test))
(assert sibling_home_exists)
(assert req_bin_given)
(assert (not current_repointed))
(assert cc_seal_allows)
(assert (not (and bin_is_official_location req_matches_bin manifest_matches_bin)))
(check-sat)
(pop)
