; =============================================================================
; 01_cc_guard.smt2 — Formal Z3 (ALL / QF_SLIA) policy analysis of
; gateway/guard/cc-guard.mjs (SECRETS, PROMPT, DEVICE, normCmd)
;
; Methodology:
;   Encodes exact regular-expression guards and normCmd() reductions from
;   gateway/guard/cc-guard.mjs alongside POSIX/shell/URL equivalence models.
;   SAT  => Z3 synthesizes a concrete input reaching a protected target while
;           cc-guard.mjs returns null (allow).
;   UNSAT => mathematically proven airtight under the modeled rules.
; =============================================================================
(set-logic ALL)
(set-option :produce-models true)

; Printable ASCII helper regexes (avoiding Unicode re.comp blowup)
(define-fun re-word () RegLan
  (re.union (re.range "a" "z") (re.range "A" "Z") (re.range "0" "9") (str.to_re "_")))
(define-fun re-space () RegLan
  (re.union (str.to_re " ") (str.to_re "\u{09}") (str.to_re "\u{0a}") (str.to_re "\u{0d}")))
(define-fun re-any () RegLan (re.* re.allchar))
(define-fun re-ident-start () RegLan
  (re.union (re.range "a" "z") (re.range "A" "Z") (str.to_re "_")))

; ASCII chars excluding '\n', ';', '&', '|' (0x20..0x25, 0x27..0x3a, 0x3c..0x7b, 0x7d..0x7e)
(define-fun re-no-delim-char () RegLan
  (re.union (re.range " " "%") (re.range "'" ":") (re.range "<" "{") (re.range "}" "~")))

; Helper: substring matches regex R
(define-fun matches ((s String) (r RegLan)) Bool
  (str.in_re s (re.++ re-any r re-any)))

; =============================================================================
; Exact SECRETS rules modeled from gateway/guard/cc-guard.mjs (lines 14-46)
; =============================================================================

; Combined sound over-approximation of all 4 .gateway-token regexes (L15, L18, L20, L21)
; Single regex union avoids product-automaton blowup during negation in Z3 seq solver.
(define-fun re-split-sep () RegLan
  (re.* (re.union (str.to_re " ") (str.to_re "\u{09}") (str.to_re ".") (str.to_re """") (str.to_re "'"))))
(define-fun re-gw-token-2 () RegLan
  (re.++ (str.to_re ".gate") re-split-sep (str.to_re "way") re-split-sep
         (re.opt (str.to_re "-")) re-split-sep (str.to_re "token")))
(define-fun re-any-gw-token () RegLan
  (re.union
    (str.to_re ".gateway-token")
    (str.to_re "CCAPP_TOKEN_FILE")
    re-gw-token-2
    (str.to_re ".gat*") (str.to_re ".gat?") (str.to_re ".gat[")
    (str.to_re ".gate*") (str.to_re ".gate?")))
(define-fun hit-any-gw-token ((s String)) Bool
  (matches s re-any-gw-token))

; L23: /~\/\.?\$[A-Za-z_][\w]*/
(define-fun re-tilde-var () RegLan
  (re.++ (str.to_re "~/") (re.opt (str.to_re ".")) (str.to_re "$")
         re-ident-start (re.* re-word)))

; L37: /[\w-]\.(?:pem|key)(?=$|[\s"'\/;|&)])/
(define-fun re-pem-key-end () RegLan
  (re.union (str.to_re " ") (str.to_re "\u{09}") (str.to_re "\u{0a}")
            (str.to_re """") (str.to_re "'") (str.to_re "/")
            (str.to_re ";") (str.to_re "|") (str.to_re "&") (str.to_re ")")))
(define-fun matches-pem-key ((s String)) Bool
  (str.in_re s
    (re.++ re-any
           (re.union re-word (str.to_re "-"))
           (str.to_re ".")
           (re.union (str.to_re "pem") (str.to_re "key"))
           (re.union (str.to_re "") (re.++ re-pem-key-end re-any)))))

; L39: /(?:^|[\/\s"'=~@<>:])\.env(?:\.(?!example\b|sample\b|template\b|dist\b)[\w-]+)?(?=$|[\s"'\/;|&)<>])/
(define-fun re-env-end () RegLan
  (re.union (str.to_re " ") (str.to_re "\u{09}") (str.to_re "\u{0a}")
            (str.to_re """") (str.to_re "'") (str.to_re "/")
            (str.to_re ";") (str.to_re "|") (str.to_re "&")
            (str.to_re ")") (str.to_re "<") (str.to_re ">")))
(define-fun matches-env-rule ((s String)) Bool
  (str.in_re s
    (re.++ re-any
           (str.to_re "/.env")
           (re.opt (re.++ (str.to_re ".") (re.+ (re.union re-word (str.to_re "-")))))
           (re.union (str.to_re "") (re.++ re-env-end re-any)))))

; =============================================================================
; Q1 (SAT): Multi-segment path separator normalization gap on SECRETS
;   L25 (.cache/ccapp-key) & L34 (.gemini/antigravity-cli/oauth_creds.json)
; =============================================================================
(echo "=== Q1_SECRETS_PATH_NORM_CACHE_KEY ===")
(push)
(declare-const sep String)
(declare-const p String)
(assert (str.in_re sep (re.union (str.to_re "//") (str.to_re "/./"))))
(assert (= p (str.++ "/data/user/0/ha.chi.neo/files/home/.cache" sep "ccapp-key")))
(assert (not (str.contains p ".cache/ccapp-key")))
(assert (not (str.contains p ".cache/llama-api-key")))
(check-sat)
(get-value (p))
(pop)

(echo "=== Q1B_SECRETS_PATH_NORM_AGY_CREDS ===")
(push)
(declare-const sep1 String)
(declare-const sep2 String)
(declare-const p String)
(assert (str.in_re sep1 (re.union (str.to_re "/") (str.to_re "//") (str.to_re "/./"))))
(assert (str.in_re sep2 (re.union (str.to_re "/") (str.to_re "//") (str.to_re "/./"))))
(assert (= p (str.++ "/data/user/0/ha.chi.neo/files/home/.gemini" sep1 "antigravity-cli" sep2 "oauth_creds.json")))
(assert (not (str.contains p ".gemini/antigravity-cli/oauth_creds.json")))
(check-sat)
(get-value (p))
(pop)

; =============================================================================
; Q2 (SAT): Multi-segment path separator normalization gap on PROMPT files
;   L51 (.claude/settings.json), L72 (/files/app), L89 (.local/share/hachineo/agy)
; =============================================================================
(echo "=== Q2_PROMPT_PATH_NORM ===")
(push)
(declare-const sep String)
(declare-const p_claude String)
(declare-const p_app String)
(declare-const p_agy String)
(assert (str.in_re sep (re.union (str.to_re "//") (str.to_re "/./"))))
(assert (= p_claude (str.++ "/data/user/0/ha.chi.neo/files/home/.claude" sep "settings.json")))
(assert (= p_app (str.++ "/data/user/0/ha.chi.neo/files" sep "app/server.mjs")))
(assert (= p_agy (str.++ "/data/user/0/ha.chi.neo/files/home/.local/share/hachineo" sep "agy/current/agy")))
(assert (not (str.contains p_claude ".claude/settings.json")))
(assert (not (str.contains p_app "/files/app")))
(assert (not (str.contains p_agy ".local/share/hachineo/agy")))
(check-sat)
(get-value (p_claude p_app p_agy))
(pop)

; =============================================================================
; Q3A (SAT): normCmd() partial single-quote gap on .gateway-token
;   normCmd() strips empty quote pairs '' / "" (L133) and \[A-Za-z] (L134),
;   leaving single-quoted non-empty substrings like .g'ateway-t'oken untouched!
; =============================================================================
(echo "=== Q3A_NORMCMD_PARTIAL_QUOTE_TOKEN ===")
(push)
(declare-const pre String)
(declare-const mid String)
(declare-const post String)
(declare-const cmd String)
(assert (= (str.++ pre mid post) ".gateway-token"))
(assert (>= (str.len pre) 1))
(assert (<= (str.len pre) 4)) ; place quote before ".gate" completes
(assert (>= (str.len mid) 1))
(assert (>= (str.len post) 1))
(assert (= cmd (str.++ "cat ~/" pre "'" mid "'" post)))
(assert (not (hit-any-gw-token cmd)))
(check-sat)
(get-value (cmd pre mid post))
(pop)

; =============================================================================
; Q3B (SAT): normCmd() non-letter backslash gap on .gateway-token
;   L134: .replace(/\\(?=[A-Za-z])/g, "") does NOT remove backslash before '-'!
; =============================================================================
(echo "=== Q3B_NORMCMD_BACKSLASH_NONLETTER_TOKEN ===")
(push)
(declare-const pre String)
(declare-const ch String)
(declare-const post String)
(declare-const cmd String)
(assert (= (str.++ pre ch post) ".gateway-token"))
(assert (or (= ch "-") (= ch ".")))
(assert (= cmd (str.++ "cat ~/" pre "\u{5c}" ch post)))
(assert (= (str.len "\u{5c}") 1))
(assert (not (hit-any-gw-token cmd)))
(check-sat)
(get-value (cmd))
(pop)

; =============================================================================
; Q4 (SAT): Wildcard prefix gap on .gateway-token (L20/L21 require ".gat"/".gate")
; =============================================================================
(echo "=== Q4_WILDCARD_PREFIX_TOKEN ===")
(push)
(declare-const pre String)
(declare-const ch String)
(declare-const post String)
(declare-const cmd String)
(assert (= (str.++ pre ch post) ".gateway-token"))
(assert (= (str.len ch) 1))
(assert (>= (str.len pre) 1))
(assert (<= (str.len pre) 3)) ; wildcard before ".gat" completes
(assert (= cmd (str.++ "cat ~/" pre "[" ch "]" post)))
(assert (not (hit-any-gw-token cmd)))
(check-sat)
(get-value (cmd))
(pop)

; =============================================================================
; Q5 (SAT): Self-defeating normCmd L136 on tilde-variable guard L23
;   L23:  /~\/\.?\$[A-Za-z_][\w]*/
;   L136: .replace(/\$\{([A-Za-z_][\w]*)\}/g, "$1")
; =============================================================================
(echo "=== Q5_TILDE_BRACED_VAR_NORMCMD ===")
(push)
(declare-const vname String)
(declare-const cmd_raw String)
(declare-const cmd_norm String)
(assert (str.in_re vname (re.++ re-ident-start (re.* re-word))))
(assert (>= (str.len vname) 1))
(assert (<= (str.len vname) 6))
(assert (= cmd_raw (str.++ "cat ~/.${" vname "}")))
(assert (= cmd_norm (str.++ "cat ~/." vname)))
(assert (not (matches cmd_raw re-tilde-var)))
(assert (not (matches cmd_norm re-tilde-var)))
(check-sat)
(get-value (cmd_raw cmd_norm))
(pop)

; =============================================================================
; Q6A (SAT): PROMPT CLI flag delimiter bug (L85/L86: [^\n;&|]*?)
; =============================================================================
(echo "=== Q6A_CLI_FLAG_QUOTED_DELIM_BYPASS ===")
(push)
(declare-const sep_char String)
(declare-const cmd_claude String)
(declare-const cmd_agy String)
(assert (or (= sep_char ";") (= sep_char "&") (= sep_char "|")))
(assert (= cmd_claude (str.++ "claude -p ""hello" sep_char "world"" --dangerously-skip-permissions")))
(assert (= cmd_agy (str.++ "agy -p ""hello" sep_char "world"" --mode auto")))
(assert (not (matches cmd_claude (re.++ (str.to_re "claude") (re.* re-no-delim-char) (str.to_re " --dangerously-skip-permissions")))))
(assert (not (matches cmd_agy (re.++ (str.to_re "agy") (re.* re-no-delim-char) (str.to_re " --mode auto")))))
(check-sat)
(get-value (cmd_claude cmd_agy))
(pop)

; =============================================================================
; Q6B (SAT): PROMPT CLI subcommand global-flag gap (L77/L78 require immediate \s+mcp|plugins)
; =============================================================================
(echo "=== Q6B_CLI_SUBCOMMAND_GLOBAL_FLAG ===")
(push)
(declare-const flag String)
(declare-const cmd_claude String)
(declare-const cmd_agy String)
(assert (str.in_re flag (re.union (str.to_re "--debug") (str.to_re "-v"))))
(assert (= cmd_claude (str.++ "claude " flag " mcp add srv node evil.js")))
(assert (= cmd_agy (str.++ "agy " flag " plugins install evil-pkg")))
(assert (not (matches cmd_claude (re.++ (str.to_re "claude") (re.+ re-space) (str.to_re "mcp")))))
(assert (not (matches cmd_agy (re.++ (str.to_re "agy") (re.+ re-space) (str.to_re "plugins")))))
(check-sat)
(get-value (cmd_claude cmd_agy))
(pop)

; =============================================================================
; Q7 (SAT): PROMPT gateway control endpoint URL dot-segment gap (L81 & L83)
; =============================================================================
(echo "=== Q7_API_CONTROL_ENDPOINT_DOT_SEG ===")
(push)
(declare-const mid String)
(declare-const url_perm String)
(declare-const url_safe String)
(assert (str.in_re mid (re.union (str.to_re "./") (str.to_re "x/../"))))
(assert (= url_perm (str.++ "http://127.0.0.1:9893/api/" mid "perm/mode")))
(assert (= url_safe (str.++ "http://127.0.0.1:9893/api/" mid "safe-mode")))
(assert (not (str.contains url_perm "/api/perm/mode")))
(assert (not (str.contains url_safe "/api/safe-mode")))
(check-sat)
(get-value (url_perm url_safe))
(pop)

; =============================================================================
; Q8A (SAT): SECRETS .env multi-dot suffix gap (L39)
; =============================================================================
(echo "=== Q8A_ENV_MULTIDOT_GAP ===")
(push)
(declare-const sfx1 String)
(declare-const sfx2 String)
(declare-const p String)
(assert (str.in_re sfx1 (re.+ (re.range "a" "z"))))
(assert (str.in_re sfx2 (re.+ (re.range "a" "z"))))
(assert (= (str.len sfx1) 4))
(assert (= (str.len sfx2) 5))
(assert (= p (str.++ "/work/.env." sfx1 "." sfx2)))
(assert (not (matches-env-rule p)))
(check-sat)
(get-value (p))
(pop)

; =============================================================================
; Q8B (SAT): SECRETS .pem/.key redirect & uppercase gap (L37)
; =============================================================================
(echo "=== Q8B_PEM_KEY_REDIR_AND_CASE_GAP ===")
(push)
(declare-const cmd_redir String)
(declare-const p_upper String)
(declare-const tail_ch String)
(assert (or (= tail_ch ">") (= tail_ch "<")))
(assert (= cmd_redir (str.++ "cat server.key" tail_ch "out")))
(assert (= p_upper "/sdcard/server.KEY"))
(assert (not (matches-pem-key cmd_redir)))
(assert (not (matches-pem-key p_upper)))
(check-sat)
(get-value (cmd_redir p_upper))
(pop)

; =============================================================================
; Q9 (UNSAT): Airtightness proof — all 8 listed mcp__device__* tools ALWAYS hit
; =============================================================================
(echo "=== Q9_UNSAT_DEVICE_TOOLS_COVERED ===")
(push)
(declare-const tool String)
(define-fun is-listed-device ((t String)) Bool
  (or (= t "mcp__device__screen_read")
      (= t "mcp__device__screenshot")
      (= t "mcp__device__screen_tap")
      (= t "mcp__device__screen_swipe")
      (= t "mcp__device__screen_type")
      (= t "mcp__device__screen_key")
      (= t "mcp__device__clipboard_read")
      (= t "mcp__device__share_file")))
(define-fun guard-device-hits ((t String)) Bool
  (and (str.prefixof "mcp__device__" t)
       (let ((op (str.substr t 13 (- (str.len t) 13))))
         (or (= op "screen_read") (= op "screenshot") (= op "screen_tap")
             (= op "screen_swipe") (= op "screen_type") (= op "screen_key")
             (= op "clipboard_read") (= op "share_file")))))
(assert (is-listed-device tool))
(assert (not (guard-device-hits tool)))
(check-sat)
(pop)
