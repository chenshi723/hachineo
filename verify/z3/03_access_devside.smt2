; =============================================================================
; 03_access_devside.smt2 — Formal Z3 analysis of:
;   - gateway/gw/access.mjs  (denyReason, cookieHostOk, cookieOk, sigOk)
;   - gateway/gw/devside.mjs (routeDevside /api/app/*, resolveAgyManifestBase)
;   - gateway/server.mjs     (req.url parsing, req.ccAuthed -> reqLang)
; =============================================================================
(set-logic ALL)
(set-option :produce-models true)

; ── Enumerations (Int-encoded for clean QF_LIA + QF_SLIA compatibility) ──
; Host header:
;   0 = "127.0.0.1:port", 1 = "localhost:port", 2 = "127.0.0.2:port", 3 = other
; Local socket addr:
;   0 = "127.0.0.1", 2 = "127.0.0.2", 3 = other
; Origin header:
;   -1 = absent, 0 = "http://127.0.0.1:port", 1 = "http://localhost:port",
;    2 = "http://127.0.0.2:port", 4 = "http://127.0.0.1:otherport", 5 = "null", 6 = "https://evil.com"
; Sec-Fetch-Site header:
;   0 = absent, 1 = "same-origin", 2 = "none", 3 = "same-site", 4 = "cross-site", 5 = other
; HTTP Method:
;   0 = GET, 1 = HEAD, 2 = POST, 3 = PUT, 4 = PATCH, 5 = DELETE, 6 = OPTIONS
; /api/app/<op> class:
;   0 = not /api/app/*, 1 = APP_GET_OPS, 2 = APP_POST_OPS, 3 = unknown op

(declare-const prefix_prod Bool)       ; !!PREFIX (true in Android HachiNeo release)
(declare-const ui_host_is_1 Bool)      ; true => UI_HOST="127.0.0.1", false => "127.0.0.2"
(declare-const host Int)
(declare-const local_addr Int)
(declare-const origin Int)
(declare-const sec_fetch_site Int)
(declare-const method Int)
(declare-const is_api_path Bool)       ; u.pathname.startsWith("/api/")
(declare-const token_ok Bool)
(declare-const sig_ok Bool)
(declare-const cookie_ok Bool)
(declare-const app_op_class Int)

(define-fun ui_host_id () Int (ite ui_host_is_1 0 2))

; Domain constraints
(assert (and (>= host 0) (<= host 3)))
(assert (or (= local_addr 0) (= local_addr 2) (= local_addr 3)))
(assert (and (>= origin (- 1)) (<= origin 6)))
(assert (and (>= sec_fetch_site 0) (<= sec_fetch_site 5)))
(assert (and (>= method 0) (<= method 6)))
(assert (and (>= app_op_class 0) (<= app_op_class 3)))

; ALLOWED_HOSTS = { 127.0.0.1:port, localhost:port, UI_HOST:port }
; Note: if ui_host_is_1 is true, 127.0.0.2:port is NOT in ALLOWED_HOSTS!
(define-fun host_allowed () Bool
  (or (= host 0) (= host 1) (and (not ui_host_is_1) (= host 2))))

; Origin check (access.mjs L177-180):
;   if origin !== undefined: ALLOWED_ORIGINS.has(o) && o === "http://" + host
(define-fun origin_allowed () Bool
  (or (= origin (- 1))
      (and host_allowed (= origin host))))

; cookieHostOk(req) (access.mjs L47):
;   !PREFIX || (host === UI_HOSTPORT && localAddr === UI_HOST)
(define-fun cookie_host_ok () Bool
  (or (not prefix_prod)
      (and (= host ui_host_id) (= local_addr ui_host_id))))

; sec-fetch-site check for Cookie auth (access.mjs L184, L197):
(define-fun sfs_ok_for_cookie () Bool
  (or (= sec_fetch_site 0) (= sec_fetch_site 1) (= sec_fetch_site 2)))

; denyReason(req, u) returns: 421, 403, or 0 (null = ALLOW)
(define-fun deny_reason () Int
  (ite (not host_allowed) 421
    (ite (not origin_allowed) 403
      (ite (not is_api_path) 0
        (ite token_ok 0
          (ite sig_ok 0
            (ite (not sfs_ok_for_cookie) 403
              (ite (and cookie_host_ok cookie_ok) 0 403))))))))

; req.ccAuthed === 1 (access.mjs L184, L187, L191, L198)
(define-fun cc_authed () Bool
  (and (= deny_reason 0)
       (ite (not is_api_path)
            (or token_ok (and sfs_ok_for_cookie cookie_host_ok cookie_ok))
            (or token_ok sig_ok (and sfs_ok_for_cookie cookie_host_ok cookie_ok)))))

; routeDevside /api/app/* status (devside.mjs L424-466):
;   returns 200 (executed), 405 (method), 404 (unknown op), or 0 (not /api/app/*)
(define-fun devside_app_status () Int
  (ite (= app_op_class 0) 0
    (ite (= app_op_class 3) 404
      (ite (= app_op_class 1)
           (ite (= method 0) 200 405)       ; APP_GET_OPS: GET only
           (ite (= method 2) 200 405)))))   ; APP_POST_OPS: POST only

; =============================================================================
; Q1 (UNSAT): No unauthenticated request can pass denyReason on /api/*
; =============================================================================
(echo "=== Q1_UNSAT_NO_UNAUTH_API ===")
(push)
(assert is_api_path)
(assert (not token_ok))
(assert (not sig_ok))
(assert (not cookie_ok))
(assert (= deny_reason 0))
(check-sat)
(pop)

; =============================================================================
; Q2 (UNSAT): No cross-origin browser request (Origin present & != http://Host)
;   can pass denyReason on ANY path (even with valid credentials!)
; =============================================================================
(echo "=== Q2_UNSAT_NO_CROSS_ORIGIN_PASS ===")
(push)
(assert (not (= origin (- 1)))) ; Origin header is present
(assert (not (= origin host)))  ; Origin mismatches Host (cross-port, cross-loopback, null, evil)
(assert (= deny_reason 0))
(check-sat)
(pop)

; =============================================================================
; Q3 (UNSAT): No unauthenticated non-/api/ request sets req.ccAuthed (Lean CE3)
; =============================================================================
(echo "=== Q3_UNSAT_NO_UNAUTH_LANG_MUTATION ===")
(push)
(assert (not is_api_path))
(assert (not token_ok))
(assert (not cookie_ok))
(assert cc_authed)
(check-sat)
(pop)

; =============================================================================
; Q4 (UNSAT): /api/app/* strictly enforces GET vs POST (Lean CE1)
; =============================================================================
(echo "=== Q4_UNSAT_DEVSIDE_APP_METHOD_MATRIX ===")
(push)
(assert (= deny_reason 0))
(assert is_api_path)
(assert (or (and (= app_op_class 2) (not (= method 2)) (= devside_app_status 200))
            (and (= app_op_class 1) (not (= method 0)) (= devside_app_status 200))))
(check-sat)
(pop)

; =============================================================================
; Q5 (UNSAT): sigOk time-window replay soundness (without table overflow)
;   Accepted at t1 with |t1 - ts| <= 60000 => stored seenExp = ts + 60000.
;   Can replay at t2 >= t1 pass |t2 - ts| <= 60000 AND NOT (seenExp >= t2)?
; =============================================================================
(echo "=== Q5_UNSAT_SIGOK_WINDOW_NO_REPLAY ===")
(push)
(declare-const ts Int)
(declare-const t1 Int)
(declare-const t2 Int)
(define-fun abs_le_60s ((a Int) (b Int)) Bool
  (and (<= (- a b) 60000) (<= (- b a) 60000)))
(assert (abs_le_60s t1 ts))         ; accepted at t1
(assert (>= t2 t1))                 ; replayed at t2 >= t1
(assert (abs_le_60s t2 ts))         ; still within +-60s window at t2
(assert (not (>= (+ ts 60000) t2))) ; seenExp < t2 would allow replay
(check-sat)
(pop)

; =============================================================================
; Q6 (SAT — P3): Residual cross-port Cookie access on 127.0.0.1 when
;   Sec-Fetch-Site & Origin are absent (legacy client + UI_HOST=127.0.0.1 fallback)
; =============================================================================
(echo "=== Q6_RESIDUAL_NO_SFS_COOKIE_127_0_0_1 ===")
(push)
(assert prefix_prod)
(assert ui_host_is_1)         ; Android 17 / OnePlus fallback: UI_HOST="127.0.0.1"
(assert is_api_path)
(assert (= host 0))           ; 127.0.0.1:port (shares Cookie jar with 127.0.0.1:otherport)
(assert (= local_addr 0))
(assert (= origin (- 1)))     ; no Origin header (e.g. legacy browser GET / subresource)
(assert (= sec_fetch_site 0)) ; no Sec-Fetch-Site header (legacy WebView without Fetch Metadata)
(assert (not token_ok))
(assert (not sig_ok))
(assert cookie_ok)
(assert (= deny_reason 0))
(check-sat)
(get-value (prefix_prod ui_host_is_1 host local_addr origin sec_fetch_site method deny_reason))
(pop)

; =============================================================================
; Q7 (SAT — P3): cookieOk(req) 8-cookie cap shadowing (access.mjs L167: n++ < 8)
;   If a peer port injects >= 8 decoy 64-hex cc_t_<port> cookies before the real
;   session cookie, cookieOk stops scanning at index 8 and returns false (403 DoS).
; =============================================================================
(echo "=== Q7_COOKIE_8_CAP_SHADOWING ===")
(push)
(declare-const decoy_count Int)
(declare-const real_pos Int) ; 0-based match index of real session cookie
(assert (>= decoy_count 0))
(assert (= real_pos decoy_count))
(assert (>= real_pos 8))     ; real cookie appears after 8 decoy matches
(assert (<= decoy_count 10))
; cookieOk loop: while ((m = re.exec(c)) && n++ < 8) -> inspects indices 0..7 only
(define-fun real_inspected () Bool (< real_pos 8))
(assert (not real_inspected))
(check-sat)
(get-value (decoy_count real_pos))
(pop)

; =============================================================================
; Q8 (SAT — P3): sigOk SIG_SEEN FIFO eviction replay window (access.mjs L76-84)
;   SIG_SEEN_MAX = 8000. If >8000 distinct valid nonces arrive within 60s,
;   FIFO eviction deletes the oldest entry while ts0 + 60000 >= t2!
; =============================================================================
(echo "=== Q8_SIGOK_FIFO_EVICTION_REPLAY ===")
(push)
(declare-const ts0 Int)
(declare-const t1 Int)
(declare-const t2 Int)
(declare-const newer_valid_nonces Int)
(assert (= ts0 1700000000000))
(assert (= t1 ts0))
(assert (and (> t2 t1) (<= (- t2 ts0) 60000)))  ; replay within 60s
(assert (>= newer_valid_nonces 8001))           ; exceeds SIG_SEEN_MAX = 8000
(assert (<= newer_valid_nonces 8005))
; All newer nonces are also unexpired at t2, so expiry sweep deletes 0 entries,
; and FIFO cap evicts oldest entry (the ts0 nonce) while it is still valid!
(define-fun evicted_while_valid () Bool
  (and (> newer_valid_nonces 8000) (<= (- t2 ts0) 60000)))
(assert evicted_while_valid)
(check-sat)
(get-value (ts0 t1 t2 newer_valid_nonces))
(pop)

; =============================================================================
; Q9A (SAT — P2/P3): resolveAgyManifestBase raw string return swallows
;   "/android_arm64.json" into query (?) or fragment (#) (devside.mjs L335)
; =============================================================================
(echo "=== Q9A_MANIFEST_BASE_QUERY_FRAG_HIJACK ===")
(push)
(declare-const delim String)
(declare-const raw_base String)
(declare-const built_url String)
(assert (or (= delim "?") (= delim "#")))
(assert (= raw_base (str.++ "https://antigravity.google/custom" delim "x=1")))
(assert (= built_url (str.++ raw_base "/android_arm64.json")))
; Passes origin check ("https://antigravity.google") yet "/android_arm64.json"
; is NOT in the URL pathname (it appears after '?' or '#')!
(assert (str.prefixof "https://antigravity.google/" raw_base))
(assert (or (str.contains raw_base "?") (str.contains raw_base "#")))
(check-sat)
(get-value (raw_base built_url))
(pop)

; =============================================================================
; Q10 (SAT — P3): server.mjs L93-94 protocol-relative req.url "//host/path"
;   passes req.url.startsWith("/") and overrides base origin in new URL()!
; =============================================================================
(echo "=== Q10_PROTOCOL_RELATIVE_URL_ORIGIN_CONFUSION ===")
(push)
(declare-const req_url String)
(declare-const host_part String)
(assert (str.in_re host_part (re.+ (re.range "a" "z"))))
(assert (= (str.len host_part) 8))
(assert (= req_url (str.++ "//" host_part ".example/index.html")))
(assert (str.prefixof "/" req_url))   ; passes server.mjs:93
(assert (str.prefixof "//" req_url))  ; parsed by new URL() as network-path ref!
(check-sat)
(get-value (req_url))
(pop)
