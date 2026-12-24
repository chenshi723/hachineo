/-
  AccessAuth.lean
  =============================================================================
  Lean 4.36.0 formal model and machine-checked verification of HachiNeo's
  backend authentication and origin defense layer:
    - gateway/gw/access.mjs      (Host / Origin / Sec-Fetch-Site / Cookie / Token / X-CC-Sig / HMAC)
    - gateway/server.mjs         (URL parsing, auth-before-route pipeline, /__proof, Set-Cookie, reqLang)
    - gateway/gw/http.mjs        (bodySigOk request-body SHA-256 verification)
    - gateway/gw/devside.mjs     (/api/app/* privileged operation routing)

  Scope & Modeling Notes:
  - Pure Lean 4 core (Init only, zero external dependencies / zero Mathlib).
  - Cryptographic primitives (`hmac`, `sha256`) are parameterized via `CryptoOps`:
    * Universal security theorems quantify over ANY collision-resistant/injective
      `CryptoOps` without introducing custom axioms.
    * Concrete counterexamples instantiate `CryptoOps` with a deterministic 64-hex
      model matching the exact length/format invariants of SHA-256 / HMAC-SHA256.
  - Section 0: Pure string/hex helpers & abstract cryptographic interface.
  - Section 1: Exact 1-to-1 model of `access.mjs`, `server.mjs`, `http.mjs`, `devside.mjs`
               with exact source line citations.
  - Section 2: 10 Machine-checked POSITIVE security theorems that HOLD on current JS code.
  - Section 3: 6 Machine-checked COUNTEREXAMPLE theorems exposing real, Node-reproduced
               flaws and specification gaps.
  - Section 4: Machine-checked FIXED model + universal safety theorems eliminating
               CE-1..CE-6 (including inductive replay immunity for arbitrary trace lengths).
  - Section 5: Complete `#print axioms` audit verifying zero `sorryAx` / zero custom axioms.
-/

namespace HachiNeo.AccessAuth

/-! ### 0. Pure String, Hex, Parsing Helpers & Abstract Crypto Model -/

/-- ASCII lowercase matching JS `String.prototype.toLowerCase()` on HTTP Host/Origin values. -/
def asciiLowerChar (c : Char) : Char :=
  if 'A' ≤ c && c ≤ 'Z' then Char.ofNat (c.toNat + 32) else c

def toLowerAscii (s : String) : String :=
  String.ofList (s.toList.map asciiLowerChar)

def isLowerHexChar (c : Char) : Bool :=
  ('0' ≤ c && c ≤ '9') || ('a' ≤ c && c ≤ 'f')

def isDigitChar (c : Char) : Bool :=
  '0' ≤ c && c ≤ '9'

def isAsciiSpace (c : Char) : Bool :=
  c == ' ' || c == '\t' || c == '\n' || c == '\r'

def isLowerHexOfLen (n : Nat) (s : String) : Bool :=
  let cs := s.toList
  cs.length == n && cs.all isLowerHexChar

def isLowerHexRange (lo hi : Nat) (s : String) : Bool :=
  let cs := s.toList
  lo ≤ cs.length && cs.length ≤ hi && cs.all isLowerHexChar

def isDigitsRange (lo hi : Nat) (s : String) : Bool :=
  let cs := s.toList
  lo ≤ cs.length && cs.length ≤ hi && cs.all isDigitChar

def parseNatChars : List Char → Nat → Nat
  | [], acc => acc
  | c :: cs, acc => parseNatChars cs (acc * 10 + (c.toNat - '0'.toNat))

def parseNatStr (s : String) : Nat :=
  parseNatChars s.toList 0

/-- Pure prefix test on `List Char` (reduces directly in Lean kernel). -/
def listStartsWith : List Char → List Char → Bool
  | [], _ => true
  | _ :: _, [] => false
  | p :: ps, c :: cs => p == c && listStartsWith ps cs

def startsWithStr (s pfx : String) : Bool :=
  listStartsWith pfx.toList s.toList

def dropPrefixChars : List Char → List Char → Option (List Char)
  | [], cs => some cs
  | _ :: _, [] => none
  | p :: ps, c :: cs => if p == c then dropPrefixChars ps cs else none

def stripPrefixStr (s pfx : String) : Option String :=
  match dropPrefixChars pfx.toList s.toList with
  | some rest => some (String.ofList rest)
  | none      => none

/-- Split a `List Char` on separator `sep` (preserving empty segments). -/
def splitCharsAux (sep : Char) : List Char → List Char → List (List Char)
  | [], cur => [cur.reverse]
  | c :: cs, cur =>
      if c == sep then cur.reverse :: splitCharsAux sep cs []
      else splitCharsAux sep cs (c :: cur)

def splitStr (s : String) (sep : Char) : List String :=
  (splitCharsAux sep s.toList []).map String.ofList

/-- Exact model of `access.mjs:46`: `String(addr).replace(/^::ffff:/, "")`. -/
def stripIpv4Mapped (addr : String) : String :=
  match stripPrefixStr addr "::ffff:" with
  | some rest => rest
  | none      => addr

/-- Abstract cryptographic operations (parameterized to avoid any custom axioms). -/
structure CryptoOps where
  hmac   : String → String → String
  sha256 : String → String

/-- Standard collision-resistance / injectivity assumption for HMAC. -/
def HmacInjective (ops : CryptoOps) : Prop :=
  ∀ k1 m1 k2 m2, ops.hmac k1 m1 = ops.hmac k2 m2 → k1 = k2 ∧ m1 = m2

/-- Standard collision-resistance / injectivity assumption for SHA-256. -/
def Sha256Injective (ops : CryptoOps) : Prop :=
  ∀ b1 b2, ops.sha256 b1 = ops.sha256 b2 → b1 = b2

/-! ### 1. Exact 1-to-1 Model of `access.mjs`, `server.mjs`, `http.mjs`, `devside.mjs` -/

/-- Gateway runtime security configuration (`config.mjs:19-33`, `access.mjs:18-130`). -/
structure GatewayCfg where
  port       : Nat    := 9893
  appPrefix  : String := "/data/prefix" -- `""` = devside, non-empty = Android HachiNeo (`config.mjs:33`)
  uiHostEnv  : String := "127.0.0.2"    -- `process.env.CCAPP_UI_HOST` (`access.mjs:41`)
  token      : String                   -- 64-hex persistent gateway token (`access.mjs:18-28`)
  boot       : String                   -- 32-hex per-process boot ID (`access.mjs:93`)
  spawnKey   : String := ""             -- 64-hex stdin spawn key, `""` if disabled, `"x"` on bad stdin (`access.mjs:98-129`)
  sigSeenMax : Nat    := 8000           -- `SIG_SEEN_MAX` (`access.mjs:65`)

/-- `access.mjs:41`: `UI_HOST = process.env.CCAPP_UI_HOST === "127.0.0.1" ? "127.0.0.1" : "127.0.0.2"`. -/
def uiHost (cfg : GatewayCfg) : String :=
  if cfg.uiHostEnv == "127.0.0.1" then "127.0.0.1" else "127.0.0.2"

/-- `access.mjs:42`: `UI_HOSTPORT = "${UI_HOST}:${CFG.port}"`. -/
def uiHostPort (cfg : GatewayCfg) : String :=
  uiHost cfg ++ ":" ++ toString cfg.port

/-- `access.mjs:31`: `COOKIE = "cc_t_${CFG.port}"`. -/
def cookieName (cfg : GatewayCfg) : String :=
  "cc_t_" ++ toString cfg.port

/-- `access.mjs:43`: `ALLOWED_HOSTS = new Set(["127.0.0.1:port", "localhost:port", UI_HOSTPORT])`. -/
def allowedHost (cfg : GatewayCfg) (hostLower : String) : Bool :=
  hostLower == ("127.0.0.1:" ++ toString cfg.port) ||
  hostLower == ("localhost:" ++ toString cfg.port) ||
  hostLower == uiHostPort cfg

/-- `access.mjs:48`: `ALLOWED_ORIGINS = new Set([...ALLOWED_HOSTS].map(h => "http://" + h))`. -/
def allowedOrigin (cfg : GatewayCfg) (originLower : String) : Bool :=
  originLower == ("http://127.0.0.1:" ++ toString cfg.port) ||
  originLower == ("http://localhost:" ++ toString cfg.port) ||
  originLower == ("http://" ++ uiHostPort cfg)

/-- Exact HMAC message formatters across all 7 cryptographic domains in `access.mjs`. -/
def sig2Msg (boot localAddr method tsStr nonce bodySha pathAndQuery : String) : String :=
  "sig2:" ++ boot ++ ":" ++ localAddr ++ ":" ++ method ++ ":" ++ tsStr ++ ":" ++ nonce ++ ":" ++ bodySha ++ ":" ++ pathAndQuery

def tproofMsg (n boot localAddr : String) : String :=
  "tproof:" ++ n ++ ":" ++ boot ++ ":" ++ localAddr

def spawnMsg (spawnKey : String) : String :=
  "spawn:" ++ spawnKey

def proofMsg (n boot localAddr : String) : String :=
  "proof:" ++ n ++ ":" ++ boot ++ ":" ++ localAddr

def witnessMsg (n boot localAddr anc top tok : String) : String :=
  "witness:" ++ n ++ ":" ++ boot ++ ":" ++ localAddr ++ ":" ++ anc ++ ":" ++ top ++ ":" ++ tok

def staticMsg (nonce localAddr url bodyHash : String) : String :=
  "static:" ++ nonce ++ ":" ++ localAddr ++ ":" ++ url ++ ":" ++ bodyHash

def cookieMsg (boot : String) : String :=
  "cookie:" ++ boot

/-- `access.mjs:130`: `KEY = SPAWN ? hmac(TOKEN, "spawn:" + SPAWN) : TOKEN`. -/
def derivedKey (ops : CryptoOps) (cfg : GatewayCfg) : String :=
  if cfg.spawnKey != "" then ops.hmac cfg.token (spawnMsg cfg.spawnKey) else cfg.token

/-- `access.mjs:131`: `mac = (s) => hmac(KEY, s)`. -/
def gwMac (ops : CryptoOps) (cfg : GatewayCfg) (msg : String) : String :=
  ops.hmac (derivedKey ops cfg) msg

/-- `access.mjs:159`: `SESSION = PREFIX ? mac("cookie:" + BOOT) : TOKEN`. -/
def sessionVal (ops : CryptoOps) (cfg : GatewayCfg) : String :=
  if cfg.appPrefix != "" then gwMac ops cfg (cookieMsg cfg.boot) else cfg.token

/-- `access.mjs:66`: `EMPTY_SHA = sha256("")`. -/
def emptySha (ops : CryptoOps) : String :=
  ops.sha256 ""

/-- `access.mjs:133-135`: `proof(n, local)`. -/
def proof (ops : CryptoOps) (cfg : GatewayCfg) (n : String) (localAddr : String) : Option String :=
  if isLowerHexRange 32 128 n then
    some (cfg.boot ++ " " ++ gwMac ops cfg (proofMsg n cfg.boot localAddr))
  else
    none

/-- `access.mjs:146-148`: `toolProof(n, local)`. -/
def toolProof (ops : CryptoOps) (cfg : GatewayCfg) (n : String) (localAddr : String) : Option String :=
  if isLowerHexRange 32 128 n then
    some (cfg.boot ++ " " ++ ops.hmac cfg.token (tproofMsg n cfg.boot localAddr))
  else
    none

/-- `access.mjs:152-155`: `staticMac(nonce, url, body, local)`. -/
def staticMac (ops : CryptoOps) (cfg : GatewayCfg) (nonce url body localAddr : String) : Option String :=
  if isLowerHexOfLen 32 nonce then
    some (gwMac ops cfg (staticMsg nonce localAddr url (ops.sha256 body)))
  else
    none

/-- `access.mjs:145`: `witnessMac(n, anc, top, tok, local)`. -/
def witnessMac (ops : CryptoOps) (cfg : GatewayCfg) (n anc top tok localAddr : String) : String :=
  gwMac ops cfg (witnessMsg n cfg.boot localAddr anc top tok)

/-- HTTP request abstraction faithfully capturing all fields inspected by
    `server.mjs`, `access.mjs`, `http.mjs`, `config.mjs`, and `devside.mjs`. -/
structure HttpReq where
  method       : String
  rawUrl       : String         -- `req.url` (`access.mjs:191`)
  pathname     : String         -- `u.pathname` (`server.mjs:99`, `access.mjs:182`)
  queryToken   : Option String  -- `u.searchParams.get("t")` (`server.mjs:123`)
  host         : Option String  -- `req.headers.host` (`access.mjs:173`)
  origin       : Option String  -- `req.headers.origin` (`access.mjs:175`)
  xCcToken     : Option String  -- `req.headers["x-cc-token"]` (`access.mjs:184,187`)
  xCcSig       : Option String  -- `req.headers["x-cc-sig"]` (`access.mjs:188`)
  xCcBody      : Option String  -- `req.headers["x-cc-body"]` (`access.mjs:189`)
  xCcLang      : Option String  -- `req.headers["x-cc-lang"]` (`config.mjs:153`)
  secFetchSite : Option String  -- `req.headers["sec-fetch-site"]` (`access.mjs:183,196`)
  cookieHeader : Option String  -- `req.headers.cookie` (`access.mjs:165`)
  localAddress : Option String  -- `req.socket?.localAddress` (`access.mjs:46`)
  rawBody      : String := ""   -- raw body bytes (`http.mjs:115`)
  deriving Repr, DecidableEq

/-- `access.mjs:46`: `localAddr(req)`. -/
def localAddrOf (req : HttpReq) : String :=
  stripIpv4Mapped (req.localAddress.getD "")

/-- `access.mjs:47`: `cookieHostOk(req)`. -/
def cookieHostOk (cfg : GatewayCfg) (req : HttpReq) : Bool :=
  cfg.appPrefix == "" ||
    (toLowerAscii (req.host.getD "") == uiHostPort cfg && localAddrOf req == uiHost cfg)

/-- `access.mjs:56`: `tokenOk(t)`. -/
def tokenOk (cfg : GatewayCfg) (t : String) : Bool :=
  t == cfg.token

/-- `access.mjs:160`: `sessionOk(t)`. -/
def sessionOk (ops : CryptoOps) (cfg : GatewayCfg) (t : String) : Bool :=
  t == sessionVal ops cfg

/-- Exact model of `access.mjs:163-169` (`cookieOk`):
    Regex `/(?:^|;\s*)${COOKIE}=([0-9a-f]{64})(?=;|$)/g` checked for at most `n++ < 8` matches.
    Segment 0 starts at `^` (no leading whitespace allowed); subsequent segments follow `;`
    (leading ASCII whitespace stripped); every match requires exact 64 lowercase hex chars
    with no trailing characters before `;` or end-of-string. -/
def checkCookieSeg (pref : String) (allowLeadingWs : Bool) (seg : String) : Option String :=
  let s := if allowLeadingWs then String.ofList (seg.toList.dropWhile isAsciiSpace) else seg
  match stripPrefixStr s pref with
  | some v => if isLowerHexOfLen 64 v then some v else none
  | none   => none

def extractCookieMatches (name : String) (header : String) : List String :=
  let segs := splitStr header ';'
  let pref := name ++ "="
  match segs with
  | [] => []
  | first :: rest =>
      let m0 := match checkCookieSeg pref false first with | some v => [v] | none => []
      let ms := rest.filterMap (checkCookieSeg pref true)
      m0 ++ ms

def cookieOk (ops : CryptoOps) (cfg : GatewayCfg) (req : HttpReq) : Bool :=
  let cMatches := (extractCookieMatches (cookieName cfg) (req.cookieHeader.getD "")).take 8
  cMatches.any (sessionOk ops cfg)

/-! #### 1.1 Exact Stateful Model of `SIG_SEEN` and `sigOk` (`access.mjs:64-86`) -/

/-- Insertion-ordered association list faithfully modeling JS `Map` (`SIG_SEEN`, `access.mjs:64`). -/
abbrev SigSeen := List (String × Nat)

def sigSeenGet : SigSeen → String → Option Nat
  | [], _ => none
  | (k, v) :: rest, q => if k == q then some v else sigSeenGet rest q

/-- Exact JS `Map.prototype.set` semantics: updates existing key in place, or appends new entry. -/
def sigSeenSet : SigSeen → String → Nat → SigSeen
  | [], k, v => [(k, v)]
  | (k', v') :: rest, k, v =>
      if k' == k then (k, v) :: rest else (k', v') :: sigSeenSet rest k v

/-- Exact regex `/^(\d{10,16})\.([0-9a-f]{32})\.([0-9a-f]{64})$/` (`access.mjs:68`). -/
structure ParsedSig where
  tsStr : String
  ts    : Nat
  nonce : String
  mac   : String
  deriving Repr, DecidableEq

def parseSig (v : String) : Option ParsedSig :=
  match splitStr v '.' with
  | [tsStr, nonce, mac] =>
      if isDigitsRange 10 16 tsStr && isLowerHexOfLen 32 nonce && isLowerHexOfLen 64 mac then
        some ⟨tsStr, parseNatStr tsStr, nonce, mac⟩
      else none
  | _ => none

/-- Exact `Math.abs(now - ts) <= 60e3` (`access.mjs:71`). -/
def withinWindow (now ts : Nat) : Bool :=
  if now ≥ ts then now - ts ≤ 60000 else ts - now ≤ 60000

/-- Exact 1-to-1 model of `sigOk` (`access.mjs:67-86`), including FIFO eviction on overflow! -/
def sigOk
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat)
    (v pathAndQuery method localAddr body : String) : Bool × SigSeen :=
  match parseSig v with
  | none => (false, seen)
  | some ps =>
      if !isLowerHexOfLen 64 body then
        (false, seen)
      else if !withinWindow now ps.ts then
        (false, seen)
      else if ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot localAddr method ps.tsStr ps.nonce body pathAndQuery) then
        (false, seen)
      else
        match sigSeenGet seen ps.nonce with
        | some exp =>
            if exp ≥ now then (false, seen)
            else
              let seen1 := sigSeenSet seen ps.nonce (ps.ts + 60000)
              let seen' :=
                if seen1.length > cfg.sigSeenMax then
                  let seen2 := seen1.filter (fun p => p.2 ≥ now)
                  if seen2.length > cfg.sigSeenMax then
                    seen2.drop (seen2.length - cfg.sigSeenMax)
                  else seen2
                else seen1
              (true, seen')
        | none =>
            let seen1 := sigSeenSet seen ps.nonce (ps.ts + 60000)
            let seen' :=
              if seen1.length > cfg.sigSeenMax then
                let seen2 := seen1.filter (fun p => p.2 ≥ now)
                if seen2.length > cfg.sigSeenMax then
                  seen2.drop (seen2.length - cfg.sigSeenMax)
                else seen2
              else seen1
            (true, seen')

/-! #### 1.2 Exact Model of `denyReason` (`access.mjs:172-200`), `http.mjs`, `server.mjs`, `devside.mjs` -/

structure DenyResult where
  code      : Option Nat    -- `none` = allow (`null` in JS); `some 421` / `some 403` = deny
  ccAuthed  : Bool          -- `req.ccAuthed = 1`
  ccBodySha : Option String -- `req.ccBodySha = body`
  seen'     : SigSeen

/-- `access.mjs:175-180`: Origin must be absent or exact lowercase `"http://" ++ host` in `ALLOWED_ORIGINS`. -/
def isOriginBad (cfg : GatewayCfg) (host : String) (origin : Option String) : Bool :=
  match origin with
  | none => false
  | some orig =>
      let o := toLowerAscii orig
      !allowedOrigin cfg o || o != ("http://" ++ host)

/-- `access.mjs:183-184`: `Sec-Fetch-Site` check on non-`/api/` paths. -/
def nonApiSiteOk (secFetchSite : Option String) : Bool :=
  match secFetchSite with
  | none   => true
  | some s => s == "" || s == "same-origin" || s == "none"

/-- `access.mjs:196-197`: `Sec-Fetch-Site` block condition on Cookie `/api/*` paths. -/
def isSiteBlocked (secFetchSite : Option String) : Bool :=
  match secFetchSite with
  | none   => false
  | some s => s != "" && s != "same-origin" && s != "none"

/-- `access.mjs:188-192`: per-request `X-CC-Sig` verification step. -/
def attemptSig
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat)
    (req : HttpReq) : Bool × String × SigSeen :=
  match req.xCcSig with
  | some sigVal =>
      if sigVal != "" then
        let body :=
          match req.xCcBody with
          | some b => if b != "" then b else emptySha ops
          | none   => emptySha ops
        let (ok, seen') := sigOk ops cfg seen now sigVal req.rawUrl req.method (localAddrOf req) body
        (ok, body, seen')
      else (false, "", seen)
  | none => (false, "", seen)

/-- Exact 1-to-1 transcription of `denyReason(req, u)` (`access.mjs:172-200`). -/
def denyReason
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat)
    (req : HttpReq) : DenyResult :=
  let host := toLowerAscii (req.host.getD "")
  if !allowedHost cfg host then
    ⟨some 421, false, none, seen⟩
  else if isOriginBad cfg host req.origin then
    ⟨some 403, false, none, seen⟩
  else if !startsWithStr req.pathname "/api/" then
    let authed :=
      tokenOk cfg (req.xCcToken.getD "") ||
      (nonApiSiteOk req.secFetchSite && cookieHostOk cfg req && cookieOk ops cfg req)
    ⟨none, authed, none, seen⟩
  else if tokenOk cfg (req.xCcToken.getD "") then
    ⟨none, true, none, seen⟩
  else
    let sa := attemptSig ops cfg seen now req
    if sa.1 then
      ⟨none, true, some sa.2.1, sa.2.2⟩
    else if isSiteBlocked req.secFetchSite then
      ⟨some 403, false, none, sa.2.2⟩
    else if cookieHostOk cfg req && cookieOk ops cfg req then
      ⟨none, true, none, sa.2.2⟩
    else
      ⟨some 403, false, none, sa.2.2⟩

/-- `http.mjs:115`: `bodySigOk = (req, b) => !req.ccBodySha || sha256(b) === req.ccBodySha`. -/
def bodySigOk (ops : CryptoOps) (ccBodySha : Option String) (rawBody : String) : Bool :=
  match ccBodySha with
  | none      => true
  | some want => ops.sha256 rawBody == want

/-- `config.mjs:154`: `/^[a-z]{2}(-[A-Za-z]{2,4})?$/`. -/
def isLowerAlpha (c : Char) : Bool := 'a' ≤ c && c ≤ 'z'
def isAlpha (c : Char) : Bool := ('a' ≤ c && c ≤ 'z') || ('A' ≤ c && c ≤ 'Z')

def isValidLang (l : String) : Bool :=
  match splitStr l '-' with
  | [a] => a.toList.length == 2 && a.toList.all isLowerAlpha
  | [a, b] =>
      a.toList.length == 2 && a.toList.all isLowerAlpha &&
      2 ≤ b.toList.length && b.toList.length ≤ 4 && b.toList.all isAlpha
  | _ => false

/-- `config.mjs:152-156`: `reqLang(req)` mutates `LAST_LANG`. -/
def applyReqLang (lastLang : String) (req : HttpReq) : String :=
  let l := req.xCcLang.getD ""
  if isValidLang l then l else lastLang

/-- `devside.mjs:426`: complete list of all 23 `/api/app/*` operations. -/
def devsideReadOnlyOps : List String :=
  ["upd_status", "notify_status", "dev_status"]

def devsideMutatingOps : List String :=
  ["upd_check", "upd_apply", "upd_set", "upd_verify", "upd_repair",
   "share_logs", "factory_reset", "share_file", "apk_install",
   "shz_install", "shz_activate", "shz_pair", "shz_autostart", "shz_repair",
   "open_app_settings", "freeze_ack", "notify_set", "notify_settings",
   "dev_set", "a11y_settings"]

def devsideAllOps : List String :=
  devsideReadOnlyOps ++ devsideMutatingOps

structure ServerState where
  seen     : SigSeen := []
  lastLang : String  := "zh"
  deriving Repr, DecidableEq

inductive ServerOutcome where
  | denied            (code : Nat)
  | proofResp
  | staticResp        (setCookie : Bool)
  | apiDevsideAppExec (op : String) (bodyChecked : Bool)
  | apiOtherRoute
  | notFound
  deriving Repr, DecidableEq

/-- Exact model of `server.mjs:101-138` + `devside.mjs:424-449` dispatch pipeline. -/
def handleServerReq
    (ops : CryptoOps) (cfg : GatewayCfg) (st : ServerState) (now : Nat)
    (req : HttpReq) : ServerOutcome × ServerState :=
  -- Step 1: `server.mjs:101-112` — `denyReason` runs strictly BEFORE all routes
  let dr := denyReason ops cfg st.seen now req
  match dr.code with
  | some c => (ServerOutcome.denied c, { st with seen := dr.seen' })
  | none =>
      -- Step 2: `server.mjs:115-120` — `/__proof`
      if req.method == "GET" && req.pathname == "/__proof" then
        (ServerOutcome.proofResp, { st with seen := dr.seen' })
      else
        -- Step 3: `server.mjs:123-125` — `Set-Cookie` on `GET /` or `/index.html` with `?t=TOKEN`
        let setCookie :=
          req.method == "GET" &&
          (req.pathname == "/" || req.pathname == "/index.html") &&
          cookieHostOk cfg req &&
          tokenOk cfg (req.queryToken.getD "")
        -- Step 4: `server.mjs:130` — UNCONDITIONAL `reqLang(req)` (even if `!dr.ccAuthed`!)
        let st1 : ServerState := { seen := dr.seen', lastLang := applyReqLang st.lastLang req }
        -- Step 5: `devside.mjs:424-449` — `/api/app/<op>` (NO `req.method` check!)
        match stripPrefixStr req.pathname "/api/app/" with
        | some op =>
            if devsideAllOps.contains op then
              if req.method == "POST" then
                if bodySigOk ops dr.ccBodySha req.rawBody then
                  (ServerOutcome.apiDevsideAppExec op true, st1)
                else
                  (ServerOutcome.denied 400, st1)
              else
                -- `devside.mjs:429`: non-POST skips `readJsonObj` & `bodySigOk`, still executes `op`!
                (ServerOutcome.apiDevsideAppExec op false, st1)
            else
              (ServerOutcome.notFound, st1)
        | none =>
            if startsWithStr req.pathname "/api/" then
              (ServerOutcome.apiOtherRoute, st1)
            else if req.method == "GET" || req.method == "HEAD" then
              (ServerOutcome.staticResp setCookie, st1)
            else
              (ServerOutcome.notFound, st1)

/-! ### 2. Machine-Checked Positive Security Theorems (HOLD on Current JS Code) -/

/-- **Positive Theorem 1 (DNS Rebinding / Host Enforcement)**:
    Any request whose lowercased `Host` header is not in `ALLOWED_HOSTS` is
    ALWAYS rejected with HTTP `421`, leaves `ccAuthed = false`, `ccBodySha = none`,
    and does not modify `SIG_SEEN` — regardless of credentials, path, or method. -/
theorem invalid_host_always_421
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (hBadHost : allowedHost cfg (toLowerAscii (req.host.getD "")) = false) :
    denyReason ops cfg seen now req = ⟨some 421, false, none, seen⟩ := by
  unfold denyReason
  simp [hBadHost]

/-- **Positive Theorem 2 (Origin-Host Exact Binding — P2-11)**:
    Any request with a valid `Host` that carries an `Origin` header not equal
    (case-insensitively) to `"http://" ++ host` — including cross-loopback origins
    (`127.0.0.1` ↔ `127.0.0.2` ↔ `localhost`) or preview origins (`localhost:<previewPort>`) —
    is ALWAYS rejected with HTTP `403`, never marks `ccAuthed`, and never touches `SIG_SEEN`,
    even if valid `X-CC-Token`, `X-CC-Sig`, or `Cookie` is supplied! -/
theorem cross_origin_always_403
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (orig : String)
    (hHostOk : allowedHost cfg (toLowerAscii (req.host.getD "")) = true)
    (hOrig : req.origin = some orig)
    (hMismatch : toLowerAscii orig ≠ "http://" ++ toLowerAscii (req.host.getD "")) :
    denyReason ops cfg seen now req = ⟨some 403, false, none, seen⟩ := by
  unfold denyReason isOriginBad
  simp [hHostOk, hOrig, hMismatch]

/-- **Positive Theorem 3 (Denied Request Never Marks `ccAuthed` or `ccBodySha`)**:
    Whenever `denyReason` returns a denial status code (`code ≠ none`),
    `ccAuthed` is strictly `false` and `ccBodySha` is `none`, guaranteeing that
    denied requests can never obtain `guardSlots` priority (`server.mjs:113`). -/
theorem denied_never_marks_ccAuthed
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (hDenied : (denyReason ops cfg seen now req).code ≠ none) :
    (denyReason ops cfg seen now req).ccAuthed = false ∧
    (denyReason ops cfg seen now req).ccBodySha = none := by
  unfold denyReason at hDenied ⊢
  dsimp only at hDenied ⊢
  split at hDenied
  · simp_all
  · split at hDenied
    · simp_all
    · split at hDenied
      · simp at hDenied
      · split at hDenied
        · simp at hDenied
        · split at hDenied
          · simp at hDenied
          · split at hDenied
            · simp_all
            · split at hDenied
              · simp at hDenied
              · split <;> simp_all

private theorem attemptSig_false_of_none_or_empty
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (hNoSig : req.xCcSig = none ∨ req.xCcSig = some "") :
    (attemptSig ops cfg seen now req).1 = false := by
  unfold attemptSig
  rcases hNoSig with h | h <;> simp [h]

/-- **Positive Theorem 4 (No Credentials on `/api/*` → Always Denied)**:
    Any `/api/*` request without valid `X-CC-Token`, without valid `X-CC-Sig`,
    and without valid `Cookie` is ALWAYS denied (`421` or `403`) with `ccAuthed = false`. -/
theorem unauthenticated_api_always_denied
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (hApi : startsWithStr req.pathname "/api/" = true)
    (hNoTok : tokenOk cfg (req.xCcToken.getD "") = false)
    (hNoSig : req.xCcSig = none ∨ req.xCcSig = some "")
    (hNoCookie : cookieOk ops cfg req = false) :
    (denyReason ops cfg seen now req).code ≠ none ∧
    (denyReason ops cfg seen now req).ccAuthed = false := by
  have hSigF := attemptSig_false_of_none_or_empty ops cfg seen now req hNoSig
  unfold denyReason
  dsimp only
  split
  · simp
  · split
    · simp
    · simp only [hApi, Bool.not_true, Bool.false_eq_true, ↓reduceIte, hNoTok, hSigF, hNoCookie, Bool.and_false]
      split <;> simp

/-- **Positive Theorem 5 (Dual-Loopback Cookie Isolation in Android HachiNeo Mode)**:
    When `PREFIX ≠ ""` (HachiNeo mode), any `/api/*` request authenticated solely via
    Cookie (no valid `X-CC-Token`, no valid `X-CC-Sig`) is ALWAYS denied (`421` or `403`)
    if EITHER `Host` ≠ `UI_HOST:port` (e.g. `127.0.0.1:port` or `localhost:port`)
    OR the TCP socket `localAddress` ≠ `UI_HOST` (blocking a port squatter on `127.0.0.2`
    from forwarding UI requests to `127.0.0.1`). -/
theorem hachineo_cookie_isolated_to_ui_host_and_local_addr
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (hPrefix : cfg.appPrefix ≠ "")
    (hApi : startsWithStr req.pathname "/api/" = true)
    (hNoTok : tokenOk cfg (req.xCcToken.getD "") = false)
    (hNoSig : req.xCcSig = none ∨ req.xCcSig = some "")
    (hWrongAddr : toLowerAscii (req.host.getD "") ≠ uiHostPort cfg ∨ localAddrOf req ≠ uiHost cfg) :
    (denyReason ops cfg seen now req).code ≠ none := by
  have hCookieHostFalse : cookieHostOk cfg req = false := by
    unfold cookieHostOk
    have hp : (cfg.appPrefix == "") = false := by simp [hPrefix]
    rcases hWrongAddr with hh | hl
    · simp [hp, hh]
    · simp [hp, hl]
  have hSigF := attemptSig_false_of_none_or_empty ops cfg seen now req hNoSig
  unfold denyReason
  dsimp only
  split
  · simp
  · split
    · simp
    · simp only [hApi, Bool.not_true, Bool.false_eq_true, ↓reduceIte, hNoTok, hSigF, hCookieHostFalse, Bool.false_and]
      split <;> simp

/-- **Positive Theorem 6 (Cross-Site & Same-Site Fetch Metadata Rejection on Cookie `/api/*`)**:
    For any `/api/*` request without valid `X-CC-Token`/`X-CC-Sig` (e.g. an HTML preview
    page at `http://localhost:<previewPort>` or another local app at `http://127.0.0.1:3000`
    sending `<img>`/`no-cors` without `Origin`), if `Sec-Fetch-Site` is any value other than
    `""`, `"same-origin"`, or `"none"` (such as `"cross-site"` or `"same-site"`),
    `denyReason` ALWAYS denies it! -/
theorem cookie_api_rejects_cross_and_same_site_fetch
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (site : String)
    (hApi : startsWithStr req.pathname "/api/" = true)
    (hNoTok : tokenOk cfg (req.xCcToken.getD "") = false)
    (hNoSig : req.xCcSig = none ∨ req.xCcSig = some "")
    (hSite : req.secFetchSite = some site)
    (hSiteNeEmpty : site ≠ "")
    (hSiteNeSame : site ≠ "same-origin")
    (hSiteNeNone : site ≠ "none") :
    (denyReason ops cfg seen now req).code ≠ none := by
  have hSigF := attemptSig_false_of_none_or_empty ops cfg seen now req hNoSig
  have hSiteB : isSiteBlocked req.secFetchSite = true := by
    unfold isSiteBlocked; simp [hSite, hSiteNeEmpty, hSiteNeSame, hSiteNeNone]
  unfold denyReason
  dsimp only
  split
  · simp
  · split
    · simp
    · simp only [hApi, Bool.not_true, Bool.false_eq_true, ↓reduceIte, hNoTok, hSigF]
      simp

/-- **Positive Theorem 7 (Per-Boot Session Isolation & Local-Address Proof Binding)**:
    Under `HmacInjective ops`:
    1. In HachiNeo mode (`prefix ≠ ""`), two gateways with distinct `BOOT` IDs ALWAYS
       have distinct `SESSION` cookie values (a stolen cookie from a crashed gateway
       cannot authenticate against the restarted gateway).
    2. `proof(n, "127.0.0.1") ≠ proof(n, "127.0.0.2")` for every valid nonce `n`,
       preventing a port squatter on `127.0.0.2` from forwarding `/__proof` to `127.0.0.1`. -/
theorem session_cookie_isolated_across_boots
    (ops : CryptoOps) (cfg1 cfg2 : GatewayCfg)
    (hInj : HmacInjective ops)
    (hPfx1 : cfg1.appPrefix ≠ "") (hPfx2 : cfg2.appPrefix ≠ "")
    (hBootNe : cfg1.boot ≠ cfg2.boot) :
    sessionVal ops cfg1 ≠ sessionVal ops cfg2 := by
  intro heq
  unfold sessionVal gwMac cookieMsg at heq
  have hp1 : (cfg1.appPrefix != "") = true := by simp [hPfx1]
  have hp2 : (cfg2.appPrefix != "") = true := by simp [hPfx2]
  simp only [hp1, hp2, ↓reduceIte] at heq
  have ⟨_, hMsg⟩ := hInj _ _ _ _ heq
  have hList : ("cookie:" ++ cfg1.boot).toList = ("cookie:" ++ cfg2.boot).toList := congrArg String.toList hMsg
  simp only [String.toList_append] at hList
  have hTail : cfg1.boot.toList = cfg2.boot.toList := List.append_cancel_left hList
  exact hBootNe (String.ext hTail)

theorem proof_binds_local_address
    (ops : CryptoOps) (cfg : GatewayCfg) (n : String)
    (hInj : HmacInjective ops)
    (hValid : isLowerHexRange 32 128 n = true) :
    proof ops cfg n "127.0.0.1" ≠ proof ops cfg n "127.0.0.2" := by
  intro heq
  unfold proof gwMac proofMsg at heq
  simp only [hValid, ↓reduceIte, Option.some.injEq] at heq
  have hList := congrArg String.toList heq
  simp only [String.toList_append, List.append_assoc] at hList
  have hMacList := List.append_cancel_left (List.append_cancel_left hList)
  have ⟨_, hMsg⟩ := hInj _ _ _ _ (String.ext hMacList)
  have hMsgList := congrArg String.toList hMsg
  simp only [String.toList_append, List.append_assoc] at hMsgList
  have hSuffix :=
    List.append_cancel_left (List.append_cancel_left (List.append_cancel_left (List.append_cancel_left (List.append_cancel_left hMsgList))))
  simp at hSuffix

/-- **Positive Theorem 8 (Cryptographic Domain Separation Across All 7 HMAC Contexts)**:
    The 7 HMAC input formats (`sig2:`, `tproof:`, `spawn:`, `proof:`, `witness:`,
    `static:`, `cookie:`) have pairwise-distinct literal tag prefixes, so NO two
    different protocol roles can EVER produce the same HMAC preimage — even when
    `SPAWN = ""` (`KEY = TOKEN`). -/
private theorem take2_of_list_prefix {s : String} {p r : List Char}
    (h : s.toList = p ++ r) (hl : p.length ≥ 2) :
    s.toList.take 2 = p.take 2 := by
  rw [h, List.take_append_of_le_length hl]

theorem hmac_domain_separation
    (boot loc method ts nonce body pq n anc top tok url bh sp : String) :
    let mSig     := sig2Msg boot loc method ts nonce body pq
    let mTproof  := tproofMsg n boot loc
    let mSpawn   := spawnMsg sp
    let mProof   := proofMsg n boot loc
    let mWitness := witnessMsg n boot loc anc top tok
    let mStatic  := staticMsg nonce loc url bh
    let mCookie  := cookieMsg boot
    mSig ≠ mTproof ∧ mSig ≠ mSpawn ∧ mSig ≠ mProof ∧ mSig ≠ mWitness ∧ mSig ≠ mStatic ∧ mSig ≠ mCookie ∧
    mTproof ≠ mSpawn ∧ mTproof ≠ mProof ∧ mTproof ≠ mWitness ∧ mTproof ≠ mStatic ∧ mTproof ≠ mCookie ∧
    mSpawn ≠ mProof ∧ mSpawn ≠ mWitness ∧ mSpawn ≠ mStatic ∧ mSpawn ≠ mCookie ∧
    mProof ≠ mWitness ∧ mProof ≠ mStatic ∧ mProof ≠ mCookie ∧
    mWitness ≠ mStatic ∧ mWitness ≠ mCookie ∧
    mStatic ≠ mCookie := by
  dsimp only
  have tSig : (sig2Msg boot loc method ts nonce body pq).toList.take 2 = ['s', 'i'] := by
    apply take2_of_list_prefix (p := "sig2:".toList)
    · unfold sig2Msg; simp only [String.toList_append, List.append_assoc]; rfl
    · decide
  have tTproof : (tproofMsg n boot loc).toList.take 2 = ['t', 'p'] := by
    apply take2_of_list_prefix (p := "tproof:".toList)
    · unfold tproofMsg; simp only [String.toList_append, List.append_assoc]; rfl
    · decide
  have tSpawn : (spawnMsg sp).toList.take 2 = ['s', 'p'] := by
    apply take2_of_list_prefix (p := "spawn:".toList)
    · unfold spawnMsg; simp only [String.toList_append]; rfl
    · decide
  have tProof : (proofMsg n boot loc).toList.take 2 = ['p', 'r'] := by
    apply take2_of_list_prefix (p := "proof:".toList)
    · unfold proofMsg; simp only [String.toList_append, List.append_assoc]; rfl
    · decide
  have tWitness : (witnessMsg n boot loc anc top tok).toList.take 2 = ['w', 'i'] := by
    apply take2_of_list_prefix (p := "witness:".toList)
    · unfold witnessMsg; simp only [String.toList_append, List.append_assoc]; rfl
    · decide
  have tStatic : (staticMsg nonce loc url bh).toList.take 2 = ['s', 't'] := by
    apply take2_of_list_prefix (p := "static:".toList)
    · unfold staticMsg; simp only [String.toList_append, List.append_assoc]; rfl
    · decide
  have tCookie : (cookieMsg boot).toList.take 2 = ['c', 'o'] := by
    apply take2_of_list_prefix (p := "cookie:".toList)
    · unfold cookieMsg; simp only [String.toList_append]; rfl
    · decide
  have neOfTake2 : ∀ {a b : String} {x y : List Char},
      a.toList.take 2 = x → b.toList.take 2 = y → x ≠ y → a ≠ b := by
    intro a b x y ha hb hxy heq
    rw [heq, hb] at ha
    exact hxy ha.symm
  exact ⟨
    neOfTake2 tSig tTproof (by decide),
    neOfTake2 tSig tSpawn (by decide),
    neOfTake2 tSig tProof (by decide),
    neOfTake2 tSig tWitness (by decide),
    neOfTake2 tSig tStatic (by decide),
    neOfTake2 tSig tCookie (by decide),
    neOfTake2 tTproof tSpawn (by decide),
    neOfTake2 tTproof tProof (by decide),
    neOfTake2 tTproof tWitness (by decide),
    neOfTake2 tTproof tStatic (by decide),
    neOfTake2 tTproof tCookie (by decide),
    neOfTake2 tSpawn tProof (by decide),
    neOfTake2 tSpawn tWitness (by decide),
    neOfTake2 tSpawn tStatic (by decide),
    neOfTake2 tSpawn tCookie (by decide),
    neOfTake2 tProof tWitness (by decide),
    neOfTake2 tProof tStatic (by decide),
    neOfTake2 tProof tCookie (by decide),
    neOfTake2 tWitness tStatic (by decide),
    neOfTake2 tWitness tCookie (by decide),
    neOfTake2 tStatic tCookie (by decide)⟩

/-! #### Helper Lemmas for `SigSeen` & Positive Theorem 9 (Normal Replay Immunity) -/

theorem sigSeenGet_set_self (seen : SigSeen) (k : String) (v : Nat) :
    sigSeenGet (sigSeenSet seen k v) k = some v := by
  induction seen with
  | nil => simp [sigSeenSet, sigSeenGet]
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      unfold sigSeenSet
      by_cases h : k' = k
      · subst h; simp [sigSeenGet]
      · have hne : (k' == k) = false := by simp [h]
        simp only [hne, Bool.false_eq_true, ↓reduceIte, sigSeenGet]
        exact ih

theorem sigSeenGet_set_ne (seen : SigSeen) {k q : String} (v : Nat) (h : q ≠ k) :
    sigSeenGet (sigSeenSet seen k v) q = sigSeenGet seen q := by
  induction seen with
  | nil =>
      have hne : (k == q) = false := by simp [Ne.symm h]
      simp [sigSeenSet, sigSeenGet, hne]
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      unfold sigSeenSet
      by_cases hk : k' = k
      · subst hk
        have hne : (k' == q) = false := by simp [Ne.symm h]
        simp [sigSeenGet, hne]
      · have hne1 : (k' == k) = false := by simp [hk]
        simp only [hne1, Bool.false_eq_true, ↓reduceIte, sigSeenGet]
        by_cases hq : k' = q
        · subst hq; simp
        · have hne2 : (k' == q) = false := by simp [hq]
          simp only [hne2, Bool.false_eq_true, ↓reduceIte]
          exact ih

theorem sigSeenSet_length_le (seen : SigSeen) (k : String) (v : Nat) :
    (sigSeenSet seen k v).length ≤ seen.length + 1 := by
  induction seen with
  | nil => simp [sigSeenSet]
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      unfold sigSeenSet
      split
      · simp
      · simp only [List.length_cons]
        exact Nat.add_le_add_right ih 1

theorem withinWindow_le_exp {now ts : Nat} (h : withinWindow now ts = true) :
    now ≤ ts + 60000 := by
  unfold withinWindow at h
  split at h
  · have hle : now - ts ≤ 60000 := of_decide_eq_true h
    omega
  · omega

/-- **Positive Theorem 9 (`sigOk` Normal Replay Immunity Below Capacity)**:
    Whenever `sigOk` accepts a request `(v, pq, method, local, body)` at time `now`
    and `seen.length < cfg.sigSeenMax` (so FIFO overflow eviction does not trigger),
    replaying the same signature `v` at ANY time `now'` (whether inside OR outside
    the ±60s window!) is GUARANTEED rejected (`false`)! -/
theorem sigOk_no_replay_below_cap
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now now' : Nat)
    (v pq method loc body : String)
    (hCap : seen.length < cfg.sigSeenMax)
    (hFirst : (sigOk ops cfg seen now v pq method loc body).1 = true) :
    (sigOk ops cfg (sigOk ops cfg seen now v pq method loc body).2 now' v pq method loc body).1 = false := by
  unfold sigOk at hFirst ⊢
  cases hp : parseSig v with
  | none => simp [hp] at hFirst
  | some ps =>
      simp only [hp] at hFirst ⊢
      by_cases hb : isLowerHexOfLen 64 body = false
      · simp [hb] at hFirst
      · have hbT : isLowerHexOfLen 64 body = true := by cases h : isLowerHexOfLen 64 body <;> simp_all
        simp only [hbT, Bool.not_true, Bool.false_eq_true, ↓reduceIte] at hFirst ⊢
        by_cases hw : withinWindow now ps.ts = false
        · simp [hw] at hFirst
        · have hwT : withinWindow now ps.ts = true := by cases h : withinWindow now ps.ts <;> simp_all
          simp only [hwT, Bool.not_true, Bool.false_eq_true, ↓reduceIte] at hFirst ⊢
          by_cases hm : (ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot loc method ps.tsStr ps.nonce body pq)) = true
          · simp [hm] at hFirst
          · have hmF : (ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot loc method ps.tsStr ps.nonce body pq)) = false := by
              cases h : (ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot loc method ps.tsStr ps.nonce body pq)) <;> simp_all
            simp only [hmF, Bool.false_eq_true, ↓reduceIte] at hFirst ⊢
            have hLenLe : (sigSeenSet seen ps.nonce (ps.ts + 60000)).length ≤ cfg.sigSeenMax :=
              Nat.le_trans (sigSeenSet_length_le seen ps.nonce (ps.ts + 60000)) hCap
            have hNotOver : ¬ ((sigSeenSet seen ps.nonce (ps.ts + 60000)).length > cfg.sigSeenMax) :=
              Nat.not_lt.mpr hLenLe
            have hSeen'Eq :
                (match sigSeenGet seen ps.nonce with
                 | some exp =>
                     if exp ≥ now then (false, seen)
                     else
                       let seen1 := sigSeenSet seen ps.nonce (ps.ts + 60000)
                       let seen' :=
                         if seen1.length > cfg.sigSeenMax then
                           let seen2 := seen1.filter (fun p : String × Nat => p.2 ≥ now)
                           if seen2.length > cfg.sigSeenMax then seen2.drop (seen2.length - cfg.sigSeenMax) else seen2
                         else seen1
                       (true, seen')
                 | none =>
                     let seen1 := sigSeenSet seen ps.nonce (ps.ts + 60000)
                     let seen' :=
                       if seen1.length > cfg.sigSeenMax then
                         let seen2 := seen1.filter (fun p : String × Nat => p.2 ≥ now)
                         if seen2.length > cfg.sigSeenMax then seen2.drop (seen2.length - cfg.sigSeenMax) else seen2
                       else seen1
                     (true, seen')).2 = sigSeenSet seen ps.nonce (ps.ts + 60000) := by
              cases hg : sigSeenGet seen ps.nonce with
              | none => simp [hNotOver]
              | some exp =>
                  simp only [hg] at hFirst ⊢
                  by_cases he : exp ≥ now
                  · simp [he] at hFirst
                  · simp [he, hNotOver]
            rw [hSeen'Eq]
            by_cases hw' : withinWindow now' ps.ts = true
            · simp only [hw', Bool.not_true, Bool.false_eq_true, ↓reduceIte]
              rw [sigSeenGet_set_self]
              have hle : ps.ts + 60000 ≥ now' := withinWindow_le_exp hw'
              simp [hle]
            · have hw'F : withinWindow now' ps.ts = false := by cases h : withinWindow now' ps.ts <;> simp_all
              simp [hw'F]

/-- **Positive Theorem 10 (`server.mjs` Auth-Before-Route Invariant)**:
    Whenever `denyReason` returns `some c`, `handleServerReq` immediately returns
    `ServerOutcome.denied c` and preserves `st.lastLang` — NO route handler
    (`/__proof`, `Set-Cookie`, `reqLang`, `routeDevside`, any `/api/*` route, or
    `serveStatic`) is reachable before authentication/origin checks! -/
theorem server_no_route_before_auth
    (ops : CryptoOps) (cfg : GatewayCfg) (st : ServerState) (now : Nat) (req : HttpReq) (c : Nat)
    (hDeny : (denyReason ops cfg st.seen now req).code = some c) :
    (handleServerReq ops cfg st now req).1 = ServerOutcome.denied c ∧
    (handleServerReq ops cfg st now req).2.lastLang = st.lastLang := by
  unfold handleServerReq
  simp [hDeny]

/-! ### 3. Machine-Checked Counterexample Theorems (Real Edge Cases, Node-Reproduced) -/

/-- Deterministic concrete 64-hex `CryptoOps` for kernel-reduced counterexample witnesses.
    Produces exact 64-char lowercase hex outputs preserving distinctness of test inputs. -/
private def hexDigit (n : Nat) : Char :=
  match n % 16 with
  | 0 => '0' | 1 => '1' | 2 => '2' | 3 => '3'
  | 4 => '4' | 5 => '5' | 6 => '6' | 7 => '7'
  | 8 => '8' | 9 => '9' | 10 => 'a' | 11 => 'b'
  | 12 => 'c' | 13 => 'd' | 14 => 'e' | _ => 'f'

private def toyHash64 (s : String) : String :=
  let h := (s.toList.take 32).foldl (fun acc c => (acc * 131 + c.toNat) % 65536) 7
  let pfx := [hexDigit (h / 4096), hexDigit (h / 256), hexDigit (h / 16), hexDigit h]
  String.ofList (pfx ++ List.replicate 60 '0')

private def testOps : CryptoOps :=
  { hmac := fun k m => toyHash64 (m ++ "|" ++ k)
    sha256 := toyHash64 }

private def sampleToken : String := String.ofList (List.replicate 64 'a')
private def sampleBoot  : String := String.ofList (List.replicate 32 'b')
private def sampleSpawn : String := String.ofList (List.replicate 64 'c')

private def HachiNeoCfg : GatewayCfg :=
  { port := 19793
    appPrefix := "/data/prefix"
    uiHostEnv := "127.0.0.2"
    token := sampleToken
    boot := sampleBoot
    spawnKey := sampleSpawn
    sigSeenMax := 8000 }

/-- Structural cookie-matching helpers (work for ANY cryptographic `CryptoOps` producing 64-hex MACs). -/
private theorem dropPrefixChars_append_self (p r : List Char) :
    dropPrefixChars p (p ++ r) = some r := by
  induction p with
  | nil => rfl
  | cons c cs ih =>
      simp only [List.cons_append, dropPrefixChars, beq_self_eq_true, ↓reduceIte]
      exact ih

private theorem stripPrefixStr_append_self (p r : String) :
    stripPrefixStr (p ++ r) p = some r := by
  unfold stripPrefixStr
  simp only [String.toList_append, dropPrefixChars_append_self, String.ofList_toList]

private theorem isLowerHexOfLen_noSemi {n : Nat} {s : String} (h : isLowerHexOfLen n s = true) :
    ';' ∉ s.toList := by
  unfold isLowerHexOfLen at h
  have hall : s.toList.all isLowerHexChar = true := (Bool.and_eq_true_iff.mp h).2
  intro hm
  have hc : isLowerHexChar ';' = true := List.all_eq_true.mp hall ';' hm
  exact absurd hc (by decide)

private theorem splitCharsAux_noSemi (xs cur : List Char) (h : ';' ∉ xs) :
    splitCharsAux ';' xs cur = [cur.reverse ++ xs] := by
  induction xs generalizing cur with
  | nil => simp [splitCharsAux]
  | cons ch tl ih =>
      have hne : ch ≠ ';' := fun heq => h (heq ▸ List.mem_cons_self ..)
      have hneB : (ch == ';') = false := by simp [hne]
      unfold splitCharsAux
      simp only [hneB, Bool.false_eq_true, ↓reduceIte]
      rw [ih (ch :: cur) (fun hm => h (List.mem_cons_of_mem ch hm))]
      simp [List.reverse_cons, List.append_assoc]

private theorem cookieOk_of_exact_session
    (ops : CryptoOps) (cfg : GatewayCfg) (req : HttpReq)
    (hHex : isLowerHexOfLen 64 (sessionVal ops cfg) = true)
    (hNameNoSemi : ';' ∉ (cookieName cfg).toList)
    (hHdr : req.cookieHeader = some (cookieName cfg ++ "=" ++ sessionVal ops cfg)) :
    cookieOk ops cfg req = true := by
  have hSessNoSemi : ';' ∉ (sessionVal ops cfg).toList := isLowerHexOfLen_noSemi hHex
  have hAllNoSemi : ';' ∉ (cookieName cfg ++ "=" ++ sessionVal ops cfg).toList := by
    simp only [String.toList_append, List.mem_append, not_or]
    refine ⟨⟨hNameNoSemi, ?_⟩, hSessNoSemi⟩
    decide
  unfold cookieOk extractCookieMatches checkCookieSeg
  rw [hHdr]
  simp only [Option.getD_some]
  unfold splitStr
  rw [splitCharsAux_noSemi _ [] hAllNoSemi]
  simp only [List.reverse_nil, List.nil_append, List.map_cons, List.map_nil, String.ofList_toList,
    Bool.false_eq_true, ↓reduceIte, stripPrefixStr_append_self, hHex, List.filterMap_nil,
    List.append_nil, List.take_succ_cons, List.take_nil, List.any_cons, List.any_nil,
    Bool.or_false, sessionOk, beq_self_eq_true]

/-- **Counterexample 1 (REACHABLE — HTTP Method Confusion on `/api/app/*`)**:
    Proved UNIVERSALLY for ANY cryptographic `CryptoOps` producing a 64-hex `SESSION`!
    In `devside.mjs:424-449`, ALL 23 operations under `/api/app/*` (including 20 privileged
    mutating actions like `factory_reset`, `upd_repair`, `share_logs`, `shz_activate`)
    lack HTTP method validation: any non-`POST` method (`GET`, `HEAD`, `OPTIONS`) skips
    `readJsonObj` (and `bodySigOk`) and directly invokes `privCall({ op })` / `devApp(op, {})`!
    Combined with `access.mjs:175-199` allowing Cookie-authenticated `GET`/`HEAD`/`OPTIONS`
    with NO `Origin` header and `Sec-Fetch-Site: none` or `same-origin`, safe HTTP methods
    trigger privileged state-changing operations! -/
theorem counterexample_1_devside_app_get_method_confusion
    (ops : CryptoOps)
    (hSessHex : isLowerHexOfLen 64 (sessionVal ops HachiNeoCfg) = true) :
    let sess := sessionVal ops HachiNeoCfg
    let mkAppReq (method op site : String) : HttpReq :=
      { method := method
        rawUrl := "/api/app/" ++ op
        pathname := "/api/app/" ++ op
        queryToken := none
        host := some "127.0.0.2:19793"
        origin := none
        xCcToken := none
        xCcSig := none
        xCcBody := none
        xCcLang := none
        secFetchSite := some site
        cookieHeader := some ("cc_t_19793=" ++ sess)
        localAddress := some "127.0.0.2" }
    let rGet  := handleServerReq ops HachiNeoCfg {} 1000000000000 (mkAppReq "GET"     "factory_reset" "none")
    let rHead := handleServerReq ops HachiNeoCfg {} 1000000000000 (mkAppReq "HEAD"    "upd_repair"    "same-origin")
    let rOpt  := handleServerReq ops HachiNeoCfg {} 1000000000000 (mkAppReq "OPTIONS" "share_logs"    "same-origin")
    rGet.1  = ServerOutcome.apiDevsideAppExec "factory_reset" false ∧
    rHead.1 = ServerOutcome.apiDevsideAppExec "upd_repair"    false ∧
    rOpt.1  = ServerOutcome.apiDevsideAppExec "share_logs"    false := by
  intro sess mkAppReq
  have hCookieName : cookieName HachiNeoCfg = "cc_t_19793" := by decide
  have hNameNoSemi : ';' ∉ (cookieName HachiNeoCfg).toList := by decide
  have hCookie : ∀ method op site, cookieOk ops HachiNeoCfg (mkAppReq method op site) = true := by
    intro method op site
    apply cookieOk_of_exact_session ops HachiNeoCfg _ hSessHex hNameNoSemi
    simp [mkAppReq, hCookieName, sess]
  have hDeny : ∀ method op site, (site = "none" ∨ site = "same-origin") →
      denyReason ops HachiNeoCfg [] 1000000000000 (mkAppReq method op site) = ⟨none, true, none, []⟩ := by
    intro method op site hSite
    have hHost : allowedHost HachiNeoCfg (toLowerAscii "127.0.0.2:19793") = true := by decide
    have hApi : startsWithStr ("/api/app/" ++ op) "/api/" = true := by
      unfold startsWithStr; rw [String.toList_append]; rfl
    have hTok : tokenOk HachiNeoCfg "" = false := by decide
    have hCh : cookieHostOk HachiNeoCfg (mkAppReq method op site) = true := by
      unfold cookieHostOk localAddrOf; dsimp only [mkAppReq]; decide
    have hSb : isSiteBlocked (some site) = false := by
      unfold isSiteBlocked; rcases hSite with rfl | rfl <;> decide
    unfold denyReason
    simp only [mkAppReq, Option.getD_some, Option.getD_none, hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
      isOriginBad, hApi, hTok, attemptSig, hSb, hCh, hCookie, Bool.and_self]
  have hG := hDeny "GET" "factory_reset" "none" (Or.inl rfl)
  have hH := hDeny "HEAD" "upd_repair" "same-origin" (Or.inr rfl)
  have hO := hDeny "OPTIONS" "share_logs" "same-origin" (Or.inr rfl)
  have hExec : ∀ method op site,
      denyReason ops HachiNeoCfg [] 1000000000000 (mkAppReq method op site) = ⟨none, true, none, []⟩ →
      devsideAllOps.contains op = true →
      method ≠ "POST" →
      (handleServerReq ops HachiNeoCfg {} 1000000000000 (mkAppReq method op site)).1 =
        ServerOutcome.apiDevsideAppExec op false := by
    intro method op site hD hIn hNePost
    have hNotProof : ("/api/app/" ++ op == "/__proof") = false := by
      apply beq_false_of_ne
      intro heq
      have h1 := congrArg (fun s => s.toList.take 2) heq
      have h2 : ("/api/app/" ++ op).toList.take 2 = ['/', 'a'] := by
        apply take2_of_list_prefix (p := "/api/app/".toList)
        · simp only [String.toList_append]; rfl
        · decide
      rw [h2] at h1
      exact absurd h1 (by decide)
    have hStrip : stripPrefixStr ("/api/app/" ++ op) "/api/app/" = some op :=
      stripPrefixStr_append_self "/api/app/" op
    have hNePostB : (method == "POST") = false := beq_false_of_ne hNePost
    unfold handleServerReq
    simp only [hD, mkAppReq, hNotProof, Bool.and_false, Bool.false_eq_true, ↓reduceIte,
      hStrip, hIn, hNePostB]
  exact ⟨
    hExec "GET"     "factory_reset" "none"        hG (by decide) (by decide),
    hExec "HEAD"    "upd_repair"    "same-origin" hH (by decide) (by decide),
    hExec "OPTIONS" "share_logs"    "same-origin" hO (by decide) (by decide)⟩

/-- **Counterexample 2 (CALLER-MITIGATED on Chromium / DEFENSIVE-GAP — Cookie Write Fail-Open)**:
    Proved UNIVERSALLY for ANY cryptographic `CryptoOps` producing a 64-hex `SESSION`!
    In `access.mjs:175-180, 196-199`, `X-CC-Token` (`claude`/`curl`) already returns at L187,
    so reaching L196 means Cookie-only browser authentication. Yet `denyReason` STILL accepts
    mutating RCE-equivalent `POST /api/chat` requests when:
    (a) BOTH `Origin` and `Sec-Fetch-Site` are absent (`none`), OR
    (b) `Origin` is absent and `Sec-Fetch-Site` is `"none"` (which browsers never send for `POST`)! -/
theorem counterexample_2_cookie_post_without_origin_or_fetch_metadata
    (ops : CryptoOps)
    (hSessHex : isLowerHexOfLen 64 (sessionVal ops HachiNeoCfg) = true) :
    let sess := sessionVal ops HachiNeoCfg
    let reqNoHeaders : HttpReq :=
      { method := "POST"
        rawUrl := "/api/chat"
        pathname := "/api/chat"
        queryToken := none
        host := some "127.0.0.2:19793"
        origin := none
        xCcToken := none
        xCcSig := none
        xCcBody := none
        xCcLang := none
        secFetchSite := none
        cookieHeader := some ("cc_t_19793=" ++ sess)
        localAddress := some "127.0.0.2" }
    let reqSiteNone : HttpReq := { reqNoHeaders with secFetchSite := some "none" }
    (denyReason ops HachiNeoCfg [] 1000000000000 reqNoHeaders).code = none ∧
    (denyReason ops HachiNeoCfg [] 1000000000000 reqNoHeaders).ccAuthed = true ∧
    (denyReason ops HachiNeoCfg [] 1000000000000 reqSiteNone).code = none ∧
    (denyReason ops HachiNeoCfg [] 1000000000000 reqSiteNone).ccAuthed = true := by
  intro sess reqNoHeaders reqSiteNone
  have hCookieName : cookieName HachiNeoCfg = "cc_t_19793" := by decide
  have hNameNoSemi : ';' ∉ (cookieName HachiNeoCfg).toList := by decide
  have hC1 : cookieOk ops HachiNeoCfg reqNoHeaders = true := by
    apply cookieOk_of_exact_session ops HachiNeoCfg _ hSessHex hNameNoSemi
    simp [reqNoHeaders, hCookieName, sess]
  have hC2 : cookieOk ops HachiNeoCfg reqSiteNone = true := by
    apply cookieOk_of_exact_session ops HachiNeoCfg _ hSessHex hNameNoSemi
    simp [reqSiteNone, reqNoHeaders, hCookieName, sess]
  have hHost : allowedHost HachiNeoCfg (toLowerAscii "127.0.0.2:19793") = true := by decide
  have hApi : startsWithStr "/api/chat" "/api/" = true := by decide
  have hTok : tokenOk HachiNeoCfg "" = false := by decide
  have hCh1 : cookieHostOk HachiNeoCfg reqNoHeaders = true := by unfold cookieHostOk localAddrOf; dsimp only [reqNoHeaders]; decide
  have hCh2 : cookieHostOk HachiNeoCfg reqSiteNone = true := by unfold cookieHostOk localAddrOf; dsimp only [reqSiteNone, reqNoHeaders]; decide
  have hSbNone : isSiteBlocked (some "none") = false := by decide
  have hD1 : denyReason ops HachiNeoCfg [] 1000000000000 reqNoHeaders = ⟨none, true, none, []⟩ := by
    unfold denyReason
    simp only [reqNoHeaders, Option.getD_some, Option.getD_none, hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
      isOriginBad, hApi, hTok, attemptSig, isSiteBlocked, hCh1, hC1, Bool.and_self]
  have hD2 : denyReason ops HachiNeoCfg [] 1000000000000 reqSiteNone = ⟨none, true, none, []⟩ := by
    unfold denyReason
    simp only [reqSiteNone, reqNoHeaders, Option.getD_some, Option.getD_none, hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
      isOriginBad, hApi, hTok, attemptSig, hSbNone, hCh2, hC2, Bool.and_self]
  simp [hD1, hD2]

/-- **Counterexample 3 (REACHABLE — Unauthenticated Global `LAST_LANG` Mutation via `server.mjs:130`)**:
    Because `access.mjs:182-186` returns `null` (with `ccAuthed = false`) for ANY unauthenticated
    non-`/api/` path, and `server.mjs:130` invokes `reqLang(req)` unconditionally without
    checking `req.ccAuthed`, any unprivileged same-device app can send an unauthenticated
    `POST /nonexistent` with `X-CC-Lang: es` to overwrite gateway-wide `LAST_LANG`. -/
theorem counterexample_3_unauth_non_api_mutates_last_lang :
    let req : HttpReq :=
      { method := "POST"
        rawUrl := "/nonexistent"
        pathname := "/nonexistent"
        queryToken := none
        host := some "127.0.0.1:19793"
        origin := none
        xCcToken := none
        xCcSig := none
        xCcBody := none
        xCcLang := some "es"
        secFetchSite := none
        cookieHeader := none
        localAddress := some "127.0.0.1" }
    let dr := denyReason testOps HachiNeoCfg [] 1000000000000 req
    let out := handleServerReq testOps HachiNeoCfg { lastLang := "zh" } 1000000000000 req
    dr.code = none ∧ dr.ccAuthed = false ∧ out.2.lastLang = "es" := by
  decide

/-- **Counterexample 4 (DEFENSIVE-GAP — `SIG_SEEN` FIFO Eviction Re-Enables Unexpired Replay)**:
    Proved UNIVERSALLY for ANY `cap : Nat` (including production `SIG_SEEN_MAX = 8000`!):
    When `seen` already contains `cap` unexpired entries starting with `(n0, now + 60000)`
    (the previously accepted request `s0`), accepting ONE more distinct valid signature `(n1, now)`
    triggers the overflow branch (`access.mjs:76-84`):
    1. All `cap + 1` entries satisfy `exp ≥ now`, so the expiry sweep deletes ZERO entries.
    2. The fallback FIFO loop (`access.mjs:79-82`) evicts the head entry `n0` even though
       `n0` is STILL unexpired (`now + 60000 ≥ now`).
    3. Immediately replaying the EXACT SAME unexpired signature `s0` at `now` returns `true`! -/
private theorem sigSeenSet_append_fresh
    (seen : SigSeen) (k : String) (v : Nat)
    (hFresh : sigSeenGet seen k = none) :
    sigSeenSet seen k v = seen ++ [(k, v)] := by
  induction seen with
  | nil => rfl
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      unfold sigSeenGet at hFresh
      by_cases h : k' = k
      · subst h; simp at hFresh
      · have hne : (k' == k) = false := by simp [h]
        simp only [hne, Bool.false_eq_true, ↓reduceIte] at hFresh
        unfold sigSeenSet
        simp only [hne, Bool.false_eq_true, ↓reduceIte, List.cons_append]
        rw [ih hFresh]

private theorem filter_all_true {α : Type} (p : α → Bool) (xs : List α)
    (h : ∀ x ∈ xs, p x = true) : xs.filter p = xs := by
  induction xs with
  | nil => rfl
  | cons hd tl ih =>
      have h1 : p hd = true := h hd (List.mem_cons_self ..)
      have h2 : ∀ x ∈ tl, p x = true := fun x hx => h x (List.mem_cons_of_mem hd hx)
      simp [List.filter, h1, ih h2]

theorem counterexample_4_sigOk_fifo_eviction_enables_replay_universal
    (ops : CryptoOps) (cfg : GatewayCfg) (now : Nat)
    (tsStr n0 n1 pq method loc body : String)
    (rest : SigSeen)
    (hCap : cfg.sigSeenMax = rest.length + 1)
    (hTsDigits : isDigitsRange 10 16 tsStr = true)
    (hTsEq : parseNatStr tsStr = now)
    (hN0Hex : isLowerHexOfLen 32 n0 = true)
    (hN1Hex : isLowerHexOfLen 32 n1 = true)
    (hBodyHex : isLowerHexOfLen 64 body = true)
    (hMac0Hex : isLowerHexOfLen 64 (ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n0 body pq)) = true)
    (hMac1Hex : isLowerHexOfLen 64 (ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n1 body pq)) = true)
    (hNoDotsTs : splitStr tsStr '.' = [tsStr])
    (hNoDotsN0 : splitStr n0 '.' = [n0])
    (hNoDotsN1 : splitStr n1 '.' = [n1])
    (hNoDotsM0 : splitStr (ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n0 body pq)) '.' =
                 [ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n0 body pq)])
    (hNoDotsM1 : splitStr (ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n1 body pq)) '.' =
                 [ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n1 body pq)])
    (hN0FreshRest : sigSeenGet rest n0 = none)
    (hN1NeN0 : n1 ≠ n0)
    (hN1FreshRest : sigSeenGet rest n1 = none)
    (hRestUnexpired : ∀ p ∈ rest, p.2 ≥ now) :
    let m0 := ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n0 body pq)
    let m1 := ops.hmac cfg.token (sig2Msg cfg.boot loc method tsStr n1 body pq)
    let sig0 := tsStr ++ "." ++ n0 ++ "." ++ m0
    let sig1 := tsStr ++ "." ++ n1 ++ "." ++ m1
    let seenBefore : SigSeen := (n0, now + 60000) :: rest
    -- Before overflow, replaying sig0 is rejected:
    (sigOk ops cfg seenBefore now sig0 pq method loc body).1 = false ∧
    -- Accepting sig1 triggers FIFO eviction of unexpired n0:
    let step1 := sigOk ops cfg seenBefore now sig1 pq method loc body
    step1.1 = true ∧
    -- Immediately replaying the EXACT SAME unexpired sig0 now SUCCEEDS!
    (sigOk ops cfg step1.2 now sig0 pq method loc body).1 = true := by
  -- Helper: splitting `a ++ "." ++ b ++ "." ++ c` when none of a,b,c contain '.' yields `[a, b, c]`.
  have hSplit3 : ∀ a b c : String,
      splitStr a '.' = [a] → splitStr b '.' = [b] → splitStr c '.' = [c] →
      splitStr (a ++ "." ++ b ++ "." ++ c) '.' = [a, b, c] := by
    intro a b c ha hb hc
    have noDot : ∀ s : String, splitStr s '.' = [s] → '.' ∉ s.toList := by
      intro s hs hmem
      have hSplitPos : ∀ (ys cur : List Char), (splitCharsAux '.' ys cur).length ≥ 1 := by
        intro ys
        induction ys with
        | nil => intro _; simp [splitCharsAux]
        | cons ch2 tl2 ih2 =>
            intro cur2
            unfold splitCharsAux
            split
            · simp
            · exact ih2 (ch2 :: cur2)
      have hAux : ∀ (xs cur : List Char), '.' ∈ xs → (splitCharsAux '.' xs cur).length ≥ 2 := by
        intro xs
        induction xs with
        | nil => intro _ hm; cases hm
        | cons ch tl ih =>
            intro cur hm
            unfold splitCharsAux
            by_cases hc' : ch = '.'
            · simp only [hc', beq_self_eq_true, ↓reduceIte, List.length_cons]
              have hPos := hSplitPos tl []
              omega
            · have hne : (ch == '.') = false := by simp [hc']
              simp only [hne, Bool.false_eq_true, ↓reduceIte]
              rcases List.mem_cons.mp hm with rfl | htl
              · exact absurd rfl hc'
              · exact ih (ch :: cur) htl
      have hge := hAux s.toList [] hmem
      have hLen1 : (splitStr s '.').length = 1 := by rw [hs]; rfl
      unfold splitStr at hLen1
      rw [List.length_map] at hLen1
      omega
    have hndA := noDot a ha
    have hndB := noDot b hb
    have hndC := noDot c hc
    have hAuxNoDot : ∀ (xs cur : List Char), '.' ∉ xs →
        splitCharsAux '.' xs cur = [cur.reverse ++ xs] := by
      intro xs
      induction xs with
      | nil => intro cur _; simp [splitCharsAux]
      | cons ch tl ih =>
          intro cur hnd
          have hne : ch ≠ '.' := fun h => hnd (h ▸ List.mem_cons_self ..)
          have hneB : (ch == '.') = false := by simp [hne]
          unfold splitCharsAux
          simp only [hneB, Bool.false_eq_true, ↓reduceIte]
          rw [ih (ch :: cur) (fun hm => hnd (List.mem_cons_of_mem ch hm))]
          simp [List.reverse_cons, List.append_assoc]
    have hAuxPrefix : ∀ (xs ys cur : List Char), '.' ∉ xs →
        splitCharsAux '.' (xs ++ '.' :: ys) cur =
          (cur.reverse ++ xs) :: splitCharsAux '.' ys [] := by
      intro xs
      induction xs with
      | nil => intro ys cur _; simp [splitCharsAux]
      | cons ch tl ih =>
          intro ys cur hnd
          have hne : ch ≠ '.' := fun h => hnd (h ▸ List.mem_cons_self ..)
          have hneB : (ch == '.') = false := by simp [hne]
          simp only [List.cons_append, splitCharsAux, hneB, Bool.false_eq_true, ↓reduceIte]
          rw [ih ys (ch :: cur) (fun hm => hnd (List.mem_cons_of_mem ch hm))]
          simp [List.reverse_cons, List.append_assoc]
    unfold splitStr
    have hConcat :
        (a ++ "." ++ b ++ "." ++ c).toList = a.toList ++ '.' :: (b.toList ++ '.' :: c.toList) := by
      simp [String.toList_append, List.append_assoc]
    rw [hConcat, hAuxPrefix a.toList _ [] hndA, hAuxPrefix b.toList c.toList [] hndB, hAuxNoDot c.toList [] hndC]
    simp [String.ofList_toList]
  intro m0 m1 sig0 sig1 seenBefore
  have hM0Hex : isLowerHexOfLen 64 m0 = true := hMac0Hex
  have hM1Hex : isLowerHexOfLen 64 m1 = true := hMac1Hex
  have hParse0 : parseSig sig0 = some ⟨tsStr, now, n0, m0⟩ := by
    unfold parseSig
    rw [hSplit3 tsStr n0 m0 hNoDotsTs hNoDotsN0 hNoDotsM0]
    simp [hTsDigits, hN0Hex, hM0Hex, hTsEq]
  have hParse1 : parseSig sig1 = some ⟨tsStr, now, n1, m1⟩ := by
    unfold parseSig
    rw [hSplit3 tsStr n1 m1 hNoDotsTs hNoDotsN1 hNoDotsM1]
    simp [hTsDigits, hN1Hex, hM1Hex, hTsEq]
  have hWin : withinWindow now now = true := by unfold withinWindow; simp
  have hN0NeN1B : (n0 == n1) = false := by simp [Ne.symm hN1NeN0]
  have hN1FreshBefore : sigSeenGet seenBefore n1 = none := by
    simp [seenBefore, sigSeenGet, hN0NeN1B, hN1FreshRest]
  have hPart1 : (sigOk ops cfg seenBefore now sig0 pq method loc body).1 = false := by
    unfold sigOk
    simp [hParse0, hBodyHex, hWin, m0, seenBefore, sigSeenGet]
  have hSet1 : sigSeenSet seenBefore n1 (now + 60000) = (n0, now + 60000) :: (rest ++ [(n1, now + 60000)]) := by
    rw [sigSeenSet_append_fresh seenBefore n1 (now + 60000) hN1FreshBefore]
    rfl
  have hAllUnexp : ∀ p ∈ ((n0, now + 60000) :: (rest ++ [(n1, now + 60000)])), decide (p.2 ≥ now) = true := by
    intro p hp
    rcases List.mem_cons.mp hp with rfl | htail
    · simp
    · rcases List.mem_append.mp htail with hr | hs
      · exact decide_eq_true (hRestUnexpired p hr)
      · rcases List.mem_singleton.mp hs with rfl
        simp
  have hFilterEq :
      ((n0, now + 60000) :: (rest ++ [(n1, now + 60000)])).filter (fun p => decide (p.2 ≥ now)) =
      (n0, now + 60000) :: (rest ++ [(n1, now + 60000)]) :=
    filter_all_true _ _ hAllUnexp
  have hLenOver : ((n0, now + 60000) :: (rest ++ [(n1, now + 60000)])).length > cfg.sigSeenMax := by
    simp [hCap]
  have hDropOne :
      ((n0, now + 60000) :: (rest ++ [(n1, now + 60000)])).drop
        (((n0, now + 60000) :: (rest ++ [(n1, now + 60000)])).length - cfg.sigSeenMax) =
      rest ++ [(n1, now + 60000)] := by
    have hSub : ((n0, now + 60000) :: (rest ++ [(n1, now + 60000)])).length - cfg.sigSeenMax = 1 := by
      simp [hCap]
    rw [hSub]
    rfl
  have hStep1Eq : sigOk ops cfg seenBefore now sig1 pq method loc body = (true, rest ++ [(n1, now + 60000)]) := by
    unfold sigOk
    simp only [hParse1, hBodyHex, Bool.not_true, Bool.false_eq_true, ↓reduceIte, hWin, m1, bne_self_eq_false,
      hN1FreshBefore, hSet1, hLenOver, hFilterEq, hDropOne]
  have hN0FreshAfter : sigSeenGet (rest ++ [(n1, now + 60000)]) n0 = none := by
    have hApp : ∀ xs : SigSeen, sigSeenGet xs n0 = none → sigSeenGet (xs ++ [(n1, now + 60000)]) n0 = none := by
      intro xs
      induction xs with
      | nil =>
          intro _
          have hne : (n1 == n0) = false := by simp [hN1NeN0]
          simp [sigSeenGet, hne]
      | cons hd tl ih =>
          intro hxs
          rcases hd with ⟨k', v'⟩
          unfold sigSeenGet at hxs
          by_cases hk : k' = n0
          · subst hk; simp at hxs
          · have hne : (k' == n0) = false := by simp [hk]
            simp only [hne, Bool.false_eq_true, ↓reduceIte] at hxs
            simp only [List.cons_append, sigSeenGet, hne, Bool.false_eq_true, ↓reduceIte]
            exact ih hxs
    exact hApp rest hN0FreshRest
  refine ⟨hPart1, ?_, ?_⟩
  · rw [hStep1Eq]
  · rw [hStep1Eq]
    unfold sigOk
    simp [hParse0, hBodyHex, hWin, m0, hN0FreshAfter]

/-- Helper lemmas proving `toyHash64` ALWAYS yields a 64-char lowercase hex string with no `.`,
    so instantiating CE-4 at `SIG_SEEN_MAX = 8000` is instantaneous in the Lean kernel. -/
private theorem hexDigit_isLowerHex (n : Nat) : isLowerHexChar (hexDigit n) = true := by
  unfold hexDigit
  have h : n % 16 < 16 := Nat.mod_lt n (by decide)
  match n % 16, h with
  | 0, _ | 1, _ | 2, _ | 3, _ | 4, _ | 5, _ | 6, _ | 7, _
  | 8, _ | 9, _ | 10, _ | 11, _ | 12, _ | 13, _ | 14, _ | 15, _ => decide
  | _ + 16, h => omega

private theorem hexDigit_ne_dot (n : Nat) : hexDigit n ≠ '.' := by
  unfold hexDigit
  have h : n % 16 < 16 := Nat.mod_lt n (by decide)
  match n % 16, h with
  | 0, _ | 1, _ | 2, _ | 3, _ | 4, _ | 5, _ | 6, _ | 7, _
  | 8, _ | 9, _ | 10, _ | 11, _ | 12, _ | 13, _ | 14, _ | 15, _ => decide
  | _ + 16, h => omega

private theorem toyHash64_isLowerHexOfLen (s : String) : isLowerHexOfLen 64 (toyHash64 s) = true := by
  unfold isLowerHexOfLen toyHash64
  simp only [String.toList_ofList, List.length_append, List.length_cons, List.length_nil, List.length_replicate,
    List.all_append, List.all_cons, List.all_nil, Bool.and_true]
  refine Bool.and_eq_true_iff.mpr ⟨by decide, ?_⟩
  simp only [hexDigit_isLowerHex, Bool.true_and]
  decide

private theorem splitCharsAux_noDot (xs cur : List Char) (h : '.' ∉ xs) :
    splitCharsAux '.' xs cur = [cur.reverse ++ xs] := by
  induction xs generalizing cur with
  | nil => simp [splitCharsAux]
  | cons ch tl ih =>
      have hne : ch ≠ '.' := fun heq => h (heq ▸ List.mem_cons_self ..)
      have hneB : (ch == '.') = false := by simp [hne]
      unfold splitCharsAux
      simp only [hneB, Bool.false_eq_true, ↓reduceIte]
      rw [ih (ch :: cur) (fun hm => h (List.mem_cons_of_mem ch hm))]
      simp [List.reverse_cons, List.append_assoc]

private theorem toyHash64_noDot (s : String) : splitStr (toyHash64 s) '.' = [toyHash64 s] := by
  unfold splitStr
  have hnd : '.' ∉ (toyHash64 s).toList := by
    unfold toyHash64
    simp only [String.toList_ofList, List.mem_append, List.mem_cons, List.not_mem_nil, or_false]
    intro hm
    rcases hm with (h | h | h | h) | hr
    · exact hexDigit_ne_dot _ h.symm
    · exact hexDigit_ne_dot _ h.symm
    · exact hexDigit_ne_dot _ h.symm
    · exact hexDigit_ne_dot _ h.symm
    · have := List.eq_of_mem_replicate hr; cases this
  rw [splitCharsAux_noDot _ [] hnd]
  simp [String.ofList_toList]

/-- **Counterexample 4 Corollary (Exact Production Constant `SIG_SEEN_MAX = 8000`)**:
    Instantiates the universal FIFO-eviction replay theorem at `HachiNeoCfg.sigSeenMax = 8000`
    by exhibiting a concrete 7999-entry unexpired tail (proof takes milliseconds!). -/
theorem counterexample_4_production_cap_8000_replay :
    let now : Nat := 1700000000000
    let tsStr := "1700000000000"
    let n0 := String.ofList (List.replicate 32 '0')
    let n1 := String.ofList (List.replicate 32 '1')
    let fillNonce := String.ofList (List.replicate 32 '2')
    let body := emptySha testOps
    let pq := "/api/status"
    let rest : SigSeen := List.replicate 7999 (fillNonce, now + 60000)
    let m0 := testOps.hmac HachiNeoCfg.token (sig2Msg HachiNeoCfg.boot "127.0.0.2" "GET" tsStr n0 body pq)
    let m1 := testOps.hmac HachiNeoCfg.token (sig2Msg HachiNeoCfg.boot "127.0.0.2" "GET" tsStr n1 body pq)
    let sig0 := tsStr ++ "." ++ n0 ++ "." ++ m0
    let sig1 := tsStr ++ "." ++ n1 ++ "." ++ m1
    let seenBefore : SigSeen := (n0, now + 60000) :: rest
    (sigOk testOps HachiNeoCfg seenBefore now sig0 pq "GET" "127.0.0.2" body).1 = false ∧
    let step1 := sigOk testOps HachiNeoCfg seenBefore now sig1 pq "GET" "127.0.0.2" body
    step1.1 = true ∧
    (sigOk testOps HachiNeoCfg step1.2 now sig0 pq "GET" "127.0.0.2" body).1 = true := by
  have hRepGet : ∀ (k : Nat) (x y : String) (v : Nat), x ≠ y →
      sigSeenGet (List.replicate k (x, v)) y = none := by
    intro k
    induction k with
    | zero => intros; rfl
    | succ k ih =>
        intro x y v hne
        have hb : (x == y) = false := by simp [hne]
        simp only [List.replicate_succ, sigSeenGet, hb, Bool.false_eq_true, ↓reduceIte]
        exact ih x y v hne
  apply counterexample_4_sigOk_fifo_eviction_enables_replay_universal
    testOps HachiNeoCfg 1700000000000 "1700000000000"
    (String.ofList (List.replicate 32 '0'))
    (String.ofList (List.replicate 32 '1'))
    "/api/status" "GET" "127.0.0.2" (emptySha testOps)
    (List.replicate 7999 (String.ofList (List.replicate 32 '2'), 1700000000000 + 60000))
  · change 8000 = (List.replicate 7999 _).length + 1
    rw [List.length_replicate]
  · decide
  · decide
  · decide
  · decide
  · exact toyHash64_isLowerHexOfLen _
  · exact toyHash64_isLowerHexOfLen _
  · exact toyHash64_isLowerHexOfLen _
  · decide
  · decide
  · decide
  · exact toyHash64_noDot _
  · exact toyHash64_noDot _
  · exact hRepGet 7999 _ _ _ (by decide)
  · decide
  · exact hRepGet 7999 _ _ _ (by decide)
  · intro p hp
    have := List.eq_of_mem_replicate hp
    subst this
    omega

/-- **Counterexample 5 (DEFENSIVE-GAP — `cookieOk` 8-Match Cap Rejects 9th Valid Cookie)**:
    `access.mjs:161-168` states "逐个比，有一个对得上就算" to defend against duplicate
    same-name cookies from other local ports (`200 3-03`), yet caps matching at `n++ < 8`.
    7 preceding 64-hex dummy cookies still succeed, while 8 preceding dummy cookies
    push the genuine `SESSION` cookie to position 9 and trigger `403 Forbidden`. -/
private def repeatCookiePrefix (k : Nat) (fakeEntry : String) : String :=
  match k with
  | 0 => ""
  | n + 1 => fakeEntry ++ "; " ++ repeatCookiePrefix n fakeEntry

private theorem splitCharsAux_semi_prefix (xs ys cur : List Char) (hNoSemi : ';' ∉ xs) :
    splitCharsAux ';' (xs ++ ';' :: ys) cur = (cur.reverse ++ xs) :: splitCharsAux ';' ys [] := by
  induction xs generalizing cur with
  | nil => simp [splitCharsAux]
  | cons ch tl ih =>
      have hne : ch ≠ ';' := fun heq => hNoSemi (heq ▸ List.mem_cons_self ..)
      have hneB : (ch == ';') = false := by simp [hne]
      simp only [List.cons_append, splitCharsAux, hneB, Bool.false_eq_true, ↓reduceIte]
      rw [ih (ch :: cur) (fun hm => hNoSemi (List.mem_cons_of_mem ch hm))]
      simp [List.reverse_cons, List.append_assoc]

private theorem splitStr_semi_prepend (a b : String) (hNoSemi : ';' ∉ a.toList) :
    splitStr (a ++ "; " ++ b) ';' = a :: (match splitStr b ';' with
      | [] => [" "]
      | hd :: tl => (" " ++ hd) :: tl) := by
  unfold splitStr
  have hCat : (a ++ "; " ++ b).toList = a.toList ++ ';' :: (' ' :: b.toList) := by
    simp [String.toList_append, List.append_assoc]
  rw [hCat, splitCharsAux_semi_prefix a.toList (' ' :: b.toList) [] hNoSemi]
  simp only [List.reverse_nil, List.nil_append, List.map_cons, String.ofList_toList]
  congr 1
  have hPush : ∀ xs : List Char,
      splitCharsAux ';' (' ' :: xs) [] =
        match splitCharsAux ';' xs [] with
        | [] => [[' ']]
        | hd :: tl => (' ' :: hd) :: tl := by
    intro xs
    have hGen : ∀ (ys acc : List Char),
        splitCharsAux ';' ys (acc ++ [' ']) =
          match splitCharsAux ';' ys acc with
          | [] => [[' ']]
          | hd :: tl => (' ' :: hd) :: tl := by
      intro ys
      induction ys with
      | nil => intro acc; simp [splitCharsAux]
      | cons ch tl ih =>
          intro acc
          unfold splitCharsAux
          by_cases hc : ch = ';'
          · subst hc; simp
          · have hne : (ch == ';') = false := by simp [hc]
            simp only [hne, Bool.false_eq_true, ↓reduceIte]
            exact ih (ch :: acc)
    have hStep : splitCharsAux ';' (' ' :: xs) [] = splitCharsAux ';' xs ([] ++ [' ']) := rfl
    rw [hStep]
    exact hGen xs []
  rw [hPush b.toList]
  cases hB : splitCharsAux ';' b.toList [] with
  | nil => rfl
  | cons hd tl =>
      simp only [List.map_cons]
      congr 1
      apply String.ext
      simp [String.toList_append]

private theorem splitStr_repeatCookie (k : Nat) (fake real : String)
    (hFake : ';' ∉ fake.toList) (hReal : ';' ∉ real.toList) :
    splitStr (repeatCookiePrefix k fake ++ real) ';' =
      match k with
      | 0 => [real]
      | n + 1 => fake :: (List.replicate n (" " ++ fake) ++ [" " ++ real]) := by
  induction k with
  | zero =>
      unfold repeatCookiePrefix splitStr
      have hNoSemi : ∀ (xs cur : List Char), ';' ∉ xs → splitCharsAux ';' xs cur = [cur.reverse ++ xs] := by
        intro xs
        induction xs with
        | nil => intro cur _; simp [splitCharsAux]
        | cons ch tl ih =>
            intro cur hnd
            have hne : ch ≠ ';' := fun h => hnd (h ▸ List.mem_cons_self ..)
            have hneB : (ch == ';') = false := by simp [hne]
            unfold splitCharsAux
            simp only [hneB, Bool.false_eq_true, ↓reduceIte]
            rw [ih (ch :: cur) (fun hm => hnd (List.mem_cons_of_mem ch hm))]
            simp [List.reverse_cons, List.append_assoc]
      simp only [String.empty_append]
      rw [hNoSemi real.toList [] hReal]
      simp [String.ofList_toList]
  | succ n ih =>
      unfold repeatCookiePrefix
      have hAssoc : (fake ++ "; " ++ repeatCookiePrefix n fake) ++ real =
                    fake ++ "; " ++ (repeatCookiePrefix n fake ++ real) := by
        apply String.ext
        simp [String.toList_append, List.append_assoc]
      rw [hAssoc, splitStr_semi_prepend fake (repeatCookiePrefix n fake ++ real) hFake, ih]
      cases n with
      | zero => simp
      | succ m =>
          simp only [List.replicate_succ, List.cons_append]

theorem counterexample_5_cookie_shadowing_at_9th_match
    (ops : CryptoOps) (fakeVal : String)
    (hSessHex : isLowerHexOfLen 64 (sessionVal ops HachiNeoCfg) = true)
    (hFakeHex : isLowerHexOfLen 64 fakeVal = true)
    (hFakeNeSess : fakeVal ≠ sessionVal ops HachiNeoCfg) :
    let sess := sessionVal ops HachiNeoCfg
    let fake := "cc_t_19793=" ++ fakeVal
    let mkReq (k : Nat) : HttpReq :=
      { method := "GET"
        rawUrl := "/api/state"
        pathname := "/api/state"
        queryToken := none
        host := some "127.0.0.2:19793"
        origin := none
        xCcToken := none
        xCcSig := none
        xCcBody := none
        xCcLang := none
        secFetchSite := some "same-origin"
        cookieHeader := some (repeatCookiePrefix k fake ++ "cc_t_19793=" ++ sess)
        localAddress := some "127.0.0.2" }
    (denyReason ops HachiNeoCfg [] 1000000000000 (mkReq 7)).code = none ∧
    (denyReason ops HachiNeoCfg [] 1000000000000 (mkReq 8)).code = some 403 := by
  intro sess fake mkReq
  have hPfxNoSemi : ';' ∉ "cc_t_19793=".toList := by decide
  have hFakeNoSemi : ';' ∉ fake.toList := by
    simp only [fake, String.toList_append, List.mem_append, not_or]
    exact ⟨hPfxNoSemi, isLowerHexOfLen_noSemi hFakeHex⟩
  have hRealNoSemi : ';' ∉ ("cc_t_19793=" ++ sess).toList := by
    simp only [String.toList_append, List.mem_append, not_or]
    exact ⟨hPfxNoSemi, isLowerHexOfLen_noSemi hSessHex⟩
  have hDropSpace : ∀ v : String,
      String.ofList ((" " ++ ("cc_t_19793=" ++ v)).toList.dropWhile isAsciiSpace) = "cc_t_19793=" ++ v := by
    intro v
    apply String.ext
    simp only [String.toList_ofList, String.toList_append]
    change ((' ' :: ('c' :: ('c' :: ('_' :: ('t' :: ('_' :: ('1' :: ('9' :: ('7' :: ('9' :: ('3' :: ('=' :: [])))))))))))) ++ v.toList).dropWhile isAsciiSpace =
           ('c' :: ('c' :: ('_' :: ('t' :: ('_' :: ('1' :: ('9' :: ('7' :: ('9' :: ('3' :: ('=' :: []))))))))))) ++ v.toList
    simp [List.dropWhile, isAsciiSpace]
  have hExtract : ∀ n : Nat,
      extractCookieMatches "cc_t_19793" (repeatCookiePrefix (n + 1) fake ++ "cc_t_19793=" ++ sess) =
        List.replicate (n + 1) fakeVal ++ [sess] := by
    intro n
    have hAssoc : repeatCookiePrefix (n + 1) fake ++ "cc_t_19793=" ++ sess =
                  repeatCookiePrefix (n + 1) fake ++ ("cc_t_19793=" ++ sess) := by
      apply String.ext; simp [String.toList_append, List.append_assoc]
    rw [hAssoc]
    unfold extractCookieMatches
    rw [splitStr_repeatCookie (n + 1) fake ("cc_t_19793=" ++ sess) hFakeNoSemi hRealNoSemi]
    have hPrefEq : ("cc_t_19793" ++ "=") = "cc_t_19793=" := rfl
    simp only [hPrefEq, List.filterMap_append, List.filterMap_cons, List.filterMap_nil]
    have hFirst : checkCookieSeg "cc_t_19793=" false fake = some fakeVal := by
      unfold checkCookieSeg
      simp only [Bool.false_eq_true, ↓reduceIte, fake, stripPrefixStr_append_self, hFakeHex]
    have hMid : checkCookieSeg "cc_t_19793=" true (" " ++ fake) = some fakeVal := by
      unfold checkCookieSeg
      simp only [↓reduceIte, fake, hDropSpace fakeVal, stripPrefixStr_append_self, hFakeHex]
    have hLast : checkCookieSeg "cc_t_19793=" true (" " ++ ("cc_t_19793=" ++ sess)) = some sess := by
      have hSH : isLowerHexOfLen 64 sess = true := hSessHex
      unfold checkCookieSeg
      simp only [↓reduceIte, hDropSpace sess, stripPrefixStr_append_self, hSH]
    have hRepFM : ∀ (m : Nat) (x y : String) (f : String → Option String),
        f x = some y → (List.replicate m x).filterMap f = List.replicate m y := by
      intro m x y f hf
      induction m with
      | zero => rfl
      | succ k ih => simp [List.replicate_succ, hf, ih]
    rw [hFirst, hRepFM n (" " ++ fake) fakeVal (checkCookieSeg "cc_t_19793=" true) hMid, hLast]
    simp [List.replicate_succ]
  have hFakeNotSess : sessionOk ops HachiNeoCfg fakeVal = false := by
    unfold sessionOk; exact beq_false_of_ne hFakeNeSess
  have hSessOk : sessionOk ops HachiNeoCfg sess = true := by
    unfold sessionOk; simp [sess]
  have hCookieName : cookieName HachiNeoCfg = "cc_t_19793" := by decide
  have hAnyRepFalse : ∀ m : Nat, (List.replicate m fakeVal).any (sessionOk ops HachiNeoCfg) = false := by
    intro m
    induction m with
    | zero => rfl
    | succ k ih => simp [List.replicate_succ, hFakeNotSess, ih]
  have hC7 : cookieOk ops HachiNeoCfg (mkReq 7) = true := by
    unfold cookieOk
    simp only [mkReq, Option.getD_some, hCookieName]
    rw [hExtract 6]
    simp [hSessOk]
  have hC8 : cookieOk ops HachiNeoCfg (mkReq 8) = false := by
    unfold cookieOk
    simp only [mkReq, Option.getD_some, hCookieName]
    rw [hExtract 7]
    rw [List.take_append_of_le_length (by rw [List.length_replicate]; exact Nat.le_refl 8)]
    rw [List.take_replicate]
    exact hAnyRepFalse 8
  have hHost : allowedHost HachiNeoCfg (toLowerAscii "127.0.0.2:19793") = true := by decide
  have hApi : startsWithStr "/api/state" "/api/" = true := by decide
  have hTok : tokenOk HachiNeoCfg "" = false := by decide
  have hSb : isSiteBlocked (some "same-origin") = false := by decide
  have hCh7 : cookieHostOk HachiNeoCfg (mkReq 7) = true := by unfold cookieHostOk localAddrOf; dsimp only [mkReq]; decide
  have hCh8 : cookieHostOk HachiNeoCfg (mkReq 8) = true := by unfold cookieHostOk localAddrOf; dsimp only [mkReq]; decide
  constructor
  · unfold denyReason
    simp only [mkReq, Option.getD_some, Option.getD_none, hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
      isOriginBad, hApi, hTok, attemptSig, hSb, hCh7, hC7, Bool.and_self]
  · unfold denyReason
    simp only [mkReq, Option.getD_some, Option.getD_none, hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
      isOriginBad, hApi, hTok, attemptSig, hSb, hCh8, hC8, Bool.and_false]

/-- **Counterexample 6 (DEFENSIVE-GAP — `GET /?t=TOKEN` Mints `SPAWN`-Derived Cookie in `PREFIX` Mode)**:
    Despite `server.mjs:122` documenting "App 现在直接用 CookieManager 种，这条留给开发端",
    line 123 omits `!PREFIX` (and `Sec-Fetch-Site` check), so even in production Android
    mode (`PREFIX ≠ ""`, `SPAWN ≠ ""`), `GET /?t=TOKEN` with `Sec-Fetch-Site: cross-site`
    sets `Set-Cookie: cc_t_<port>=<SESSION>`! -/
theorem counterexample_6_query_token_mints_cookie_in_prefix_mode :
    let req : HttpReq :=
      { method := "GET"
        rawUrl := "/?t=" ++ sampleToken
        pathname := "/"
        queryToken := some sampleToken
        host := some "127.0.0.2:19793"
        origin := none
        xCcToken := none
        xCcSig := none
        xCcBody := none
        xCcLang := none
        secFetchSite := some "cross-site"
        cookieHeader := none
        localAddress := some "127.0.0.2" }
    let out := handleServerReq testOps HachiNeoCfg {} 1000000000000 req
    HachiNeoCfg.appPrefix ≠ "" ∧
    out.1 = ServerOutcome.staticResp true := by
  decide

/-! ### 4. Machine-Checked Fixed Model & Universal Safety Theorems -/

/-- **Fix 1 (`sigOkFixed`)**: Fail-closed when `SIG_SEEN` remains at capacity after
    sweeping expired entries (`exp < now`), instead of FIFO-evicting unexpired nonces. -/
def sigOkFixed
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat)
    (v pathAndQuery method localAddr body : String) : Bool × SigSeen :=
  match parseSig v with
  | none => (false, seen)
  | some ps =>
      if !isLowerHexOfLen 64 body then
        (false, seen)
      else if !withinWindow now ps.ts then
        (false, seen)
      else if ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot localAddr method ps.tsStr ps.nonce body pathAndQuery) then
        (false, seen)
      else
        match sigSeenGet seen ps.nonce with
        | some exp =>
            if exp ≥ now then (false, seen)
            else
              let seenSwept := seen.filter (fun p => p.2 ≥ now)
              if seenSwept.length ≥ cfg.sigSeenMax then
                (false, seenSwept)
              else
                (true, sigSeenSet seenSwept ps.nonce (ps.ts + 60000))
        | none =>
            let seenSwept := seen.filter (fun p => p.2 ≥ now)
            if seenSwept.length ≥ cfg.sigSeenMax then
              (false, seenSwept)
            else
              (true, sigSeenSet seenSwept ps.nonce (ps.ts + 60000))

/-- **Fix 2 (`denyReasonFixed`)**: On Cookie-authenticated `/api/*` requests with
    non-safe HTTP methods (`method ≠ "GET" ∧ method ≠ "HEAD"`), require an explicit
    matching `Origin` header (`req.origin ≠ none`) AND disallow `Sec-Fetch-Site: none`. -/
def isSafeMethod (m : String) : Bool :=
  m == "GET" || m == "HEAD"

def attemptSigFixed
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat)
    (req : HttpReq) : Bool × String × SigSeen :=
  match req.xCcSig with
  | some sigVal =>
      if sigVal != "" then
        let body :=
          match req.xCcBody with
          | some b => if b != "" then b else emptySha ops
          | none   => emptySha ops
        let (ok, seen') := sigOkFixed ops cfg seen now sigVal req.rawUrl req.method (localAddrOf req) body
        (ok, body, seen')
      else (false, "", seen)
  | none => (false, "", seen)

def isSiteBlockedFixed (method : String) (secFetchSite : Option String) : Bool :=
  match secFetchSite with
  | none   => false
  | some s =>
      if isSafeMethod method then
        s != "" && s != "same-origin" && s != "none"
      else
        s != "" && s != "same-origin"

def denyReasonFixed
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat)
    (req : HttpReq) : DenyResult :=
  let host := toLowerAscii (req.host.getD "")
  if !allowedHost cfg host then
    ⟨some 421, false, none, seen⟩
  else if isOriginBad cfg host req.origin then
    ⟨some 403, false, none, seen⟩
  else if !startsWithStr req.pathname "/api/" then
    let authed :=
      tokenOk cfg (req.xCcToken.getD "") ||
      (nonApiSiteOk req.secFetchSite && cookieHostOk cfg req && cookieOk ops cfg req)
    ⟨none, authed, none, seen⟩
  else if tokenOk cfg (req.xCcToken.getD "") then
    ⟨none, true, none, seen⟩
  else
    let sa := attemptSigFixed ops cfg seen now req
    if sa.1 then
      ⟨none, true, some sa.2.1, sa.2.2⟩
    else if (!isSafeMethod req.method && req.origin.isNone) || isSiteBlockedFixed req.method req.secFetchSite then
      ⟨some 403, false, none, sa.2.2⟩
    else if cookieHostOk cfg req && cookieOk ops cfg req then
      ⟨none, true, none, sa.2.2⟩
    else
      ⟨some 403, false, none, sa.2.2⟩

/-- **Fix 3 (`handleServerReqFixed`)**:
    - Gate `reqLang` behind `dr.ccAuthed` (`server.mjs:130`).
    - Restrict `GET /?t=TOKEN` `Set-Cookie` to devside (`cfg.appPrefix == ""`) and non-cross-site.
    - Enforce exact HTTP methods on `/api/app/*`: `GET` only for `devsideReadOnlyOps`,
      `POST` only for `devsideMutatingOps` (otherwise `405 Method Not Allowed`). -/
def handleServerReqFixed
    (ops : CryptoOps) (cfg : GatewayCfg) (st : ServerState) (now : Nat)
    (req : HttpReq) : ServerOutcome × ServerState :=
  let dr := denyReasonFixed ops cfg st.seen now req
  match dr.code with
  | some c => (ServerOutcome.denied c, { st with seen := dr.seen' })
  | none =>
      if req.method == "GET" && req.pathname == "/__proof" then
        (ServerOutcome.proofResp, { st with seen := dr.seen' })
      else
        let siteAllowsCookie : Bool :=
          match req.secFetchSite with
          | none   => true
          | some s => s == "" || s == "same-origin" || s == "none"
        let setCookie :=
          cfg.appPrefix == "" &&
          siteAllowsCookie &&
          req.method == "GET" &&
          (req.pathname == "/" || req.pathname == "/index.html") &&
          cookieHostOk cfg req &&
          tokenOk cfg (req.queryToken.getD "")
        let nextLang := if dr.ccAuthed then applyReqLang st.lastLang req else st.lastLang
        let st1 : ServerState := { seen := dr.seen', lastLang := nextLang }
        match stripPrefixStr req.pathname "/api/app/" with
        | some op =>
            if devsideReadOnlyOps.contains op then
              if req.method == "GET" then
                (ServerOutcome.apiDevsideAppExec op false, st1)
              else
                (ServerOutcome.denied 405, st1)
            else if devsideMutatingOps.contains op then
              if req.method == "POST" then
                if bodySigOk ops dr.ccBodySha req.rawBody then
                  (ServerOutcome.apiDevsideAppExec op true, st1)
                else
                  (ServerOutcome.denied 400, st1)
              else
                (ServerOutcome.denied 405, st1)
            else
              (ServerOutcome.notFound, st1)
        | none =>
            if startsWithStr req.pathname "/api/" then
              (ServerOutcome.apiOtherRoute, st1)
            else if req.method == "GET" || req.method == "HEAD" then
              (ServerOutcome.staticResp setCookie, st1)
            else
              (ServerOutcome.notFound, st1)

/-! #### Universal Safety Proofs for the Fixed Model -/

/-- Helper: filtering by `exp ≥ now` preserves any entry `(k, e)` whose expiry `e ≥ now`
    (assuming no duplicate keys in `seen`, which is an invariant of `sigSeenSet`). -/
def NoDupKeys : SigSeen → Prop
  | [] => True
  | (k, _) :: tl => sigSeenGet tl k = none ∧ NoDupKeys tl

private theorem sigSeenGet_filter_none {seen : SigSeen} {p : String × Nat → Bool} {k : String}
    (h : sigSeenGet seen k = none) :
    sigSeenGet (seen.filter p) k = none := by
  induction seen with
  | nil => rfl
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      unfold sigSeenGet at h
      by_cases hk : k' = k
      · subst hk; simp at h
      · have hne : (k' == k) = false := by simp [hk]
        simp only [hne, Bool.false_eq_true, ↓reduceIte] at h
        unfold List.filter
        cases p (k', v')
        · exact ih h
        · simp [sigSeenGet, hne, ih h]

private theorem noDupKeys_filter {seen : SigSeen} {p : String × Nat → Bool}
    (h : NoDupKeys seen) : NoDupKeys (seen.filter p) := by
  induction seen with
  | nil => trivial
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      rcases h with ⟨hNotIn, hTl⟩
      unfold List.filter
      cases p (k', v')
      · exact ih hTl
      · exact ⟨sigSeenGet_filter_none hNotIn, ih hTl⟩

private theorem noDupKeys_set {seen : SigSeen} (k : String) (v : Nat)
    (h : NoDupKeys seen) : NoDupKeys (sigSeenSet seen k v) := by
  induction seen with
  | nil => exact ⟨rfl, trivial⟩
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      rcases h with ⟨hNotIn, hTl⟩
      unfold sigSeenSet
      by_cases hk : k' = k
      · subst hk
        simp only [beq_self_eq_true, ↓reduceIte]
        exact ⟨hNotIn, hTl⟩
      · have hne : (k' == k) = false := by simp [hk]
        simp only [hne, Bool.false_eq_true, ↓reduceIte]
        refine ⟨?_, ih hTl⟩
        rw [sigSeenGet_set_ne tl v hk]
        exact hNotIn

private theorem sigSeenGet_filter_preserves_unexpired
    {seen : SigSeen} {k : String} {exp now : Nat}
    (hNd : NoDupKeys seen)
    (hGet : sigSeenGet seen k = some exp)
    (hLive : exp ≥ now) :
    sigSeenGet (seen.filter (fun p => decide (p.2 ≥ now))) k = some exp := by
  induction seen with
  | nil => simp [sigSeenGet] at hGet
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      rcases hNd with ⟨_, hTl⟩
      unfold sigSeenGet at hGet
      by_cases hk : k' = k
      · subst hk
        simp only [beq_self_eq_true, ↓reduceIte, Option.some.injEq] at hGet
        subst hGet
        simp [List.filter, hLive, sigSeenGet]
      · have hne : (k' == k) = false := by simp [hk]
        simp only [hne, Bool.false_eq_true, ↓reduceIte] at hGet
        unfold List.filter
        cases hP : decide (v' ≥ now)
        · exact ih hTl hGet
        · simp [sigSeenGet, hne, ih hTl hGet]

/-- Single-step preservation lemma for `sigOkFixed`:
    1. Preserves `NoDupKeys`.
    2. Preserves EVERY live nonce `(k, e)` (`e ≥ now`) with non-decreasing expiry `e' ≥ e`! -/
theorem sigOkFixed_preserves_live_nonce
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat)
    (v pq method loc body k : String) (e : Nat)
    (hNd : NoDupKeys seen)
    (hLive : sigSeenGet seen k = some e)
    (hExp : e ≥ now) :
    let seen' := (sigOkFixed ops cfg seen now v pq method loc body).2
    NoDupKeys seen' ∧ ∃ e', sigSeenGet seen' k = some e' ∧ e' ≥ e := by
  unfold sigOkFixed
  cases hp : parseSig v with
  | none => exact ⟨hNd, e, hLive, Nat.le_refl e⟩
  | some ps =>
      dsimp only
      split
      · exact ⟨hNd, e, hLive, Nat.le_refl e⟩
      · split
        · exact ⟨hNd, e, hLive, Nat.le_refl e⟩
        · split
          · exact ⟨hNd, e, hLive, Nat.le_refl e⟩
          · have hSweptNd : NoDupKeys (seen.filter (fun p => decide (p.2 ≥ now))) := noDupKeys_filter hNd
            have hSweptGet : sigSeenGet (seen.filter (fun p => decide (p.2 ≥ now))) k = some e :=
              sigSeenGet_filter_preserves_unexpired hNd hLive hExp
            cases hg : sigSeenGet seen ps.nonce with
            | none =>
                dsimp only
                have hNe : k ≠ ps.nonce := by
                  intro heq; subst heq; rw [hLive] at hg; cases hg
                split
                · exact ⟨hSweptNd, e, hSweptGet, Nat.le_refl e⟩
                · refine ⟨noDupKeys_set _ _ hSweptNd, e, ?_, Nat.le_refl e⟩
                  rw [sigSeenGet_set_ne _ _ hNe]
                  exact hSweptGet
            | some exp =>
                dsimp only
                by_cases he : exp ≥ now
                · simp only [he, ↓reduceIte]
                  exact ⟨hNd, e, hLive, Nat.le_refl e⟩
                · simp only [he, ↓reduceIte]
                  have hNe : k ≠ ps.nonce := by
                    intro heq; subst heq
                    rw [hLive] at hg
                    cases hg
                    exact he hExp
                  split
                  · exact ⟨hSweptNd, e, hSweptGet, Nat.le_refl e⟩
                  · refine ⟨noDupKeys_set _ _ hSweptNd, e, ?_, Nat.le_refl e⟩
                    rw [sigSeenGet_set_ne _ _ hNe]
                    exact hSweptGet

/-- Arbitrary trace of signed requests processed by `sigOkFixed`. -/
structure SigCall where
  now    : Nat
  v      : String
  pq     : String
  method : String
  loc    : String
  body   : String

def runSigTrace (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) : List SigCall → SigSeen
  | [] => seen
  | c :: cs =>
      let seen' := (sigOkFixed ops cfg seen c.now c.v c.pq c.method c.loc c.body).2
      runSigTrace ops cfg seen' cs

/-- **Fixed Theorem A (Universal Unconditional Replay Immunity Over Arbitrary Traces)**:
    Starting from ANY `NoDupKeys` table `seen` (e.g. `[]`), once `sigOkFixed` accepts a
    signature `sig0` (with parsed `(tsStr, ts, nonce, mac)`), for **ANY** arbitrarily long
    sequence of intervening requests `trace` (even 100,000+ requests exceeding `SIG_SEEN_MAX`!)
    whose timestamps satisfy `c.now ≤ ts + 60000`, replaying `sig0` at ANY `nowFinal`
    (inside or outside the ±60s window) is **ALWAYS REJECTED (`false`)**! -/
theorem fixed_sigOk_unconditional_replay_immunity
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now0 nowFinal : Nat)
    (v pq method loc body : String) (ps : ParsedSig)
    (trace : List SigCall)
    (hNd : NoDupKeys seen)
    (hParse : parseSig v = some ps)
    (hFirst : (sigOkFixed ops cfg seen now0 v pq method loc body).1 = true)
    (hTraceBound : ∀ c ∈ trace, c.now ≤ ps.ts + 60000) :
    let seen1 := (sigOkFixed ops cfg seen now0 v pq method loc body).2
    let seenN := runSigTrace ops cfg seen1 trace
    (sigOkFixed ops cfg seenN nowFinal v pq method loc body).1 = false := by
  -- Step 1: After `hFirst`, `seen1` has `NoDupKeys` and contains `(ps.nonce, ps.ts + 60000)`.
  have hAfterFirst :
      let seen1 := (sigOkFixed ops cfg seen now0 v pq method loc body).2
      NoDupKeys seen1 ∧ sigSeenGet seen1 ps.nonce = some (ps.ts + 60000) := by
    unfold sigOkFixed at hFirst ⊢
    simp only [hParse] at hFirst ⊢
    by_cases hb : isLowerHexOfLen 64 body = true
    · simp only [hb, Bool.not_true, Bool.false_eq_true, ↓reduceIte] at hFirst ⊢
      by_cases hw : withinWindow now0 ps.ts = true
      · simp only [hw, Bool.not_true, Bool.false_eq_true, ↓reduceIte] at hFirst ⊢
        by_cases hm : (ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot loc method ps.tsStr ps.nonce body pq)) = true
        · simp [hm] at hFirst
        · have hmF : (ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot loc method ps.tsStr ps.nonce body pq)) = false := by
            cases h : (ps.mac != ops.hmac cfg.token (sig2Msg cfg.boot loc method ps.tsStr ps.nonce body pq)) <;> simp_all
          simp only [hmF, Bool.false_eq_true, ↓reduceIte] at hFirst ⊢
          cases hg : sigSeenGet seen ps.nonce with
          | none =>
              simp only [hg] at hFirst ⊢
              by_cases hFull : (seen.filter (fun p : String × Nat => decide (p.2 ≥ now0))).length ≥ cfg.sigSeenMax
              · simp [hFull] at hFirst
              · simp only [hFull, ↓reduceIte]
                exact ⟨noDupKeys_set _ _ (noDupKeys_filter hNd), sigSeenGet_set_self _ _ _⟩
          | some exp =>
              simp only [hg] at hFirst ⊢
              by_cases he : exp ≥ now0
              · simp [he] at hFirst
              · simp only [he, ↓reduceIte] at hFirst ⊢
                by_cases hFull : (seen.filter (fun p : String × Nat => decide (p.2 ≥ now0))).length ≥ cfg.sigSeenMax
                · simp [hFull] at hFirst
                · simp only [hFull, ↓reduceIte]
                  exact ⟨noDupKeys_set _ _ (noDupKeys_filter hNd), sigSeenGet_set_self _ _ _⟩
      · have hwF : withinWindow now0 ps.ts = false := by cases h : withinWindow now0 ps.ts <;> simp_all
        simp [hwF] at hFirst
    · have hbF : isLowerHexOfLen 64 body = false := by cases h : isLowerHexOfLen 64 body <;> simp_all
      simp [hbF] at hFirst
  -- Step 2: Induct over `trace` showing `(ps.nonce, e')` with `e' ≥ ps.ts + 60000` survives ALL steps!
  have hInd : ∀ (tr : List SigCall) (s : SigSeen) (e : Nat),
      NoDupKeys s → sigSeenGet s ps.nonce = some e → e ≥ ps.ts + 60000 →
      (∀ c ∈ tr, c.now ≤ ps.ts + 60000) →
      ∃ e', sigSeenGet (runSigTrace ops cfg s tr) ps.nonce = some e' ∧ e' ≥ ps.ts + 60000 := by
    intro tr
    induction tr with
    | nil => intro s e _ hs he _; exact ⟨e, hs, he⟩
    | cons c cs ih =>
        intro s e hsNd hsGet he hBound
        have hcNow : c.now ≤ ps.ts + 60000 := hBound c (List.mem_cons_self ..)
        have hStep :=
          sigOkFixed_preserves_live_nonce ops cfg s c.now c.v c.pq c.method c.loc c.body ps.nonce e
            hsNd hsGet (Nat.le_trans hcNow he)
        rcases hStep with ⟨hNd', e1, hGet1, hGe1⟩
        exact ih _ e1 hNd' hGet1 (Nat.le_trans he hGe1) (fun x hx => hBound x (List.mem_cons_of_mem c hx))
  obtain ⟨eFinal, hFinalGet, hFinalGe⟩ :=
    hInd trace (sigOkFixed ops cfg seen now0 v pq method loc body).2 (ps.ts + 60000)
      hAfterFirst.1 hAfterFirst.2 (Nat.le_refl _) hTraceBound
  -- Step 3: At `nowFinal`, either `withinWindow nowFinal ps.ts = false` (rejected immediately)
  -- or `nowFinal ≤ ps.ts + 60000 ≤ eFinal` (rejected by `seenN` lookup!).
  dsimp only
  generalize runSigTrace ops cfg (sigOkFixed ops cfg seen now0 v pq method loc body).2 trace = seenN at hFinalGet ⊢
  unfold sigOkFixed
  simp only [hParse]
  split
  · rfl
  · by_cases hw : withinWindow nowFinal ps.ts = true
    · simp only [hw, Bool.not_true, Bool.false_eq_true, ↓reduceIte]
      split
      · rfl
      · rw [hFinalGet]
        have hle : eFinal ≥ nowFinal := Nat.le_trans (withinWindow_le_exp hw) hFinalGe
        simp only [hle, ↓reduceIte]
    · have hwF : withinWindow nowFinal ps.ts = false := by cases h : withinWindow nowFinal ps.ts <;> simp_all
      simp only [hwF, Bool.not_false, ↓reduceIte]

/-- **Fixed Theorem B (Cookie Writes Require Explicit Matching `Origin` & Forbid `Sec-Fetch-Site: none`)**:
    For ANY `/api/*` request without valid `X-CC-Token`/`X-CC-Sig` and with a non-safe HTTP
    method (`method ≠ "GET" ∧ method ≠ "HEAD"`), `denyReasonFixed` ALWAYS rejects it if:
    - `Origin` is missing (`req.origin = none`), OR
    - `Sec-Fetch-Site` is `"none"` or any value other than `""` / `"same-origin"`. -/
theorem fixed_cookie_write_requires_origin_and_same_origin_site
    (ops : CryptoOps) (cfg : GatewayCfg) (seen : SigSeen) (now : Nat) (req : HttpReq)
    (hApi : startsWithStr req.pathname "/api/" = true)
    (hNoTok : tokenOk cfg (req.xCcToken.getD "") = false)
    (hNoSig : req.xCcSig = none ∨ req.xCcSig = some "")
    (hWrite : req.method ≠ "GET" ∧ req.method ≠ "HEAD")
    (hBadCsrf : req.origin = none ∨ ∃ s, req.secFetchSite = some s ∧ s ≠ "" ∧ s ≠ "same-origin") :
    (denyReasonFixed ops cfg seen now req).code ≠ none := by
  have hNotSafe : isSafeMethod req.method = false := by
    unfold isSafeMethod; simp [hWrite.1, hWrite.2]
  have hSigF : (attemptSigFixed ops cfg seen now req).1 = false := by
    unfold attemptSigFixed
    rcases hNoSig with h | h <;> simp [h]
  have hCsrfBlocked : ((!isSafeMethod req.method && req.origin.isNone) || isSiteBlockedFixed req.method req.secFetchSite) = true := by
    rcases hBadCsrf with hOrig | ⟨s, hSite, hNeEmpty, hNeSame⟩
    · simp [hNotSafe, hOrig]
    · simp [isSiteBlockedFixed, hNotSafe, hSite, hNeEmpty, hNeSame]
  unfold denyReasonFixed
  dsimp only
  split
  · simp
  · split
    · simp
    · simp only [hApi, Bool.not_true, Bool.false_eq_true, ↓reduceIte, hNoTok, hSigF]
      simp

/-- **Fixed Theorem C (No Mutating `/api/app/*` Operation Can Execute on Non-`POST` Methods)**:
    For ANY request to `/api/app/<op>` where `op ∈ devsideMutatingOps` and `req.method ≠ "POST"`,
    `handleServerReqFixed` ALWAYS denies (`421`, `403`, or `405`) and NEVER executes `op`! -/
theorem fixed_devside_mutating_ops_require_post
    (ops : CryptoOps) (cfg : GatewayCfg) (st : ServerState) (now : Nat) (req : HttpReq) (op : String)
    (hPath : stripPrefixStr req.pathname "/api/app/" = some op)
    (hMut : devsideMutatingOps.contains op = true)
    (hNotPost : req.method ≠ "POST") :
    ∃ code, (handleServerReqFixed ops cfg st now req).1 = ServerOutcome.denied code := by
  have hNotReadOnly : devsideReadOnlyOps.contains op = false := by
    have hDisj : ∀ x, devsideMutatingOps.contains x = true → devsideReadOnlyOps.contains x = false := by
      intro x hx
      unfold devsideMutatingOps at hx
      simp only [List.contains_eq_mem, List.mem_cons, List.not_mem_nil, or_false, decide_eq_true_eq] at hx
      rcases hx with rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl |
                     rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl | rfl <;> decide
    exact hDisj op hMut
  have hNotProofB : (req.pathname == "/__proof") = false := by
    apply beq_false_of_ne
    intro hEq
    rw [hEq] at hPath
    simp [stripPrefixStr, dropPrefixChars] at hPath
  have hNotPostB : (req.method == "POST") = false := beq_false_of_ne hNotPost
  unfold handleServerReqFixed
  dsimp only
  cases hdc : (denyReasonFixed ops cfg st.seen now req).code with
  | some c => exact ⟨c, rfl⟩
  | none =>
      simp only [hNotProofB, Bool.and_false, Bool.false_eq_true, ↓reduceIte,
        hPath, hNotReadOnly, hMut, hNotPostB]
      exact ⟨405, rfl⟩

/-- **Fixed Theorem D (Unauthenticated Requests Never Mutate Global `LAST_LANG`)**:
    For ANY request where `(denyReasonFixed ...).ccAuthed = false`,
    `handleServerReqFixed` strictly preserves `st.lastLang`! -/
theorem fixed_unauth_request_preserves_lastLang
    (ops : CryptoOps) (cfg : GatewayCfg) (st : ServerState) (now : Nat) (req : HttpReq)
    (hUnauth : (denyReasonFixed ops cfg st.seen now req).ccAuthed = false) :
    (handleServerReqFixed ops cfg st now req).2.lastLang = st.lastLang := by
  unfold handleServerReqFixed
  dsimp only
  cases hdc : (denyReasonFixed ops cfg st.seen now req).code with
  | some c => rfl
  | none =>
      simp only [hUnauth, Bool.false_eq_true, ↓reduceIte]
      split
      · rfl
      · cases stripPrefixStr req.pathname "/api/app/" with
        | some op =>
            dsimp only
            split
            · split <;> rfl
            · split
              · split
                · split <;> rfl
                · rfl
              · rfl
        | none =>
            dsimp only
            split
            · rfl
            · split <;> rfl

/-- **Fixed Theorem E (HachiNeo Production Mode Never Mints Query-Token `Set-Cookie`)**:
    When `cfg.appPrefix ≠ ""` (Android HachiNeo mode), `handleServerReqFixed` NEVER returns
    `ServerOutcome.staticResp true` for ANY request! -/
theorem fixed_prefix_mode_never_sets_query_cookie
    (ops : CryptoOps) (cfg : GatewayCfg) (st : ServerState) (now : Nat) (req : HttpReq)
    (hPrefix : cfg.appPrefix ≠ "") :
    (handleServerReqFixed ops cfg st now req).1 ≠ ServerOutcome.staticResp true := by
  have hp : (cfg.appPrefix == "") = false := by simp [hPrefix]
  unfold handleServerReqFixed
  dsimp only
  cases hdc : (denyReasonFixed ops cfg st.seen now req).code with
  | some c => simp
  | none =>
      simp only [hp, Bool.false_and]
      split
      · simp
      · cases stripPrefixStr req.pathname "/api/app/" with
        | some op =>
            dsimp only
            split
            · split <;> simp
            · split
              · split
                · split <;> simp
                · simp
              · simp
        | none =>
            dsimp only
            split
            · simp
            · split <;> simp

/-! ### 4b. Disjoint Peer Bridge Auth Domain Model & Isolation Theorems -/

structure PeerCfg where
  enabled      : Bool
  epoch        : Nat
  authDomainId : String
  peerSeenCap  : Nat

structure PeerReq where
  base              : HttpReq
  hasCookie         : Bool
  peerId            : Option String
  peerSig           : Option String
  peerBody          : Option String
  peerRespNonce     : Option String
  peerTokenLegacy   : Option String
  peerTicket        : Option String
  hasDupPeerHdr     : Bool
  hasHostCred       : Bool
  peerSigNonce      : String
  peerSigTs         : Nat
  peerSigValid      : Bool
  ticketLeaseActive : Bool

structure HostState where
  lastLang  : String
  hostSeen  : SigSeen
  setCookie : Bool
  deriving Repr, DecidableEq

structure PeerState where
  host     : HostState
  peerSeen : SigSeen
  deriving Repr, DecidableEq

structure PeerPrincipal where
  id           : String
  epoch        : Nat
  authDomainId : String
  deriving BEq, Repr

structure PeerTask where
  owner        : String
  epoch        : Nat
  authDomainId : String
  payload      : String

inductive PeerOutcome where
  | denied (code : Nat)
  | hostApi
  | peerProof
  | peerRoute (p : PeerPrincipal)
  | ticketAdminRoute
  | staticPage
  deriving BEq, Repr

def isPeerPath (p : String) : Bool :=
  startsWithStr p "/api/peer/" || p == "/api/peer"

def isPeerAdminTicketPath (p : String) : Bool :=
  p == "/api/peer-admin/call" || p == "/api/peer-admin/task" || p == "/api/peer-admin/abort"

def hasPeerInboundHdr (r : PeerReq) : Bool :=
  r.peerId.isSome || r.peerSig.isSome || r.peerBody.isSome || r.peerRespNonce.isSome || r.peerTokenLegacy.isSome

def peerReplayKey (pcfg : PeerCfg) (nonce : String) : String :=
  pcfg.authDomainId ++ ":" ++ toString pcfg.epoch ++ ":" ++ nonce

def peerReplayFresh (seen : SigSeen) (rk : String) (now : Nat) : Bool :=
  match sigSeenGet seen rk with
  | some exp => !(decide (exp ≥ now))
  | none     => true

def purgePeerSeen (seen : SigSeen) (now : Nat) : SigSeen :=
  seen.filter (fun kv => decide (kv.2 ≥ now))

def peerAcceptSeen (seen : SigSeen) (cap : Nat) (rk : String) (now ts : Nat) : Option SigSeen :=
  match sigSeenGet seen rk with
  | some exp =>
      if exp ≥ now then none
      else
        let s1 := if seen.length ≥ cap then purgePeerSeen seen now else seen
        if s1.length ≥ cap then none else some (sigSeenSet s1 rk (ts + 60000))
  | none =>
      let s1 := if seen.length ≥ cap then purgePeerSeen seen now else seen
      if s1.length ≥ cap then none else some (sigSeenSet s1 rk (ts + 60000))

def canAccessPeerTask (p : PeerPrincipal) (t : PeerTask) : Bool :=
  p.id == t.owner && p.epoch == t.epoch && p.authDomainId == t.authDomainId

private theorem sigSeenGet_sigSeenSet_self (s : SigSeen) (k : String) (v : Nat) :
    sigSeenGet (sigSeenSet s k v) k = some v := by
  induction s with
  | nil => simp [sigSeenSet, sigSeenGet]
  | cons hd tl ih =>
      rcases hd with ⟨k', v'⟩
      simp only [sigSeenSet]
      by_cases h : (k' == k) = true
      · simp [h, sigSeenGet]
      · have hF : (k' == k) = false := Bool.eq_false_iff.mpr h
        simp [hF, sigSeenGet, ih]

private theorem peerAcceptSeen_fresh (seen seen' : SigSeen) (cap : Nat) (rk : String) (now ts : Nat)
    (h : peerAcceptSeen seen cap rk now ts = some seen') :
    peerReplayFresh seen rk now = true := by
  unfold peerAcceptSeen at h
  unfold peerReplayFresh
  cases hs : sigSeenGet seen rk with
  | none => simp
  | some exp =>
      simp only [hs] at h ⊢
      by_cases hExp : exp ≥ now
      · simp [hExp] at h
      · simp [hExp]

private theorem peerAcceptSeen_records (seen seen' : SigSeen) (cap : Nat) (rk : String) (now ts : Nat)
    (h : peerAcceptSeen seen cap rk now ts = some seen') :
    sigSeenGet seen' rk = some (ts + 60000) := by
  unfold peerAcceptSeen at h
  cases hs : sigSeenGet seen rk with
  | none =>
      simp only [hs] at h
      by_cases hFull : (if seen.length ≥ cap then purgePeerSeen seen now else seen).length ≥ cap
      · simp [hFull] at h
      · simp only [hFull, ↓reduceIte, Option.some.injEq] at h
        subst h
        exact sigSeenGet_sigSeenSet_self _ _ _
  | some exp =>
      simp only [hs] at h
      by_cases hExp : exp ≥ now
      · simp [hExp] at h
      · simp only [hExp, ↓reduceIte] at h
        by_cases hFull : (if seen.length ≥ cap then purgePeerSeen seen now else seen).length ≥ cap
        · simp [hFull] at h
        · simp only [hFull, ↓reduceIte, Option.some.injEq] at h
          subst h
          exact sigSeenGet_sigSeenSet_self _ _ _

private theorem peerAcceptSeen_cap_saturated (seen : SigSeen) (cap : Nat) (rk : String) (now ts : Nat)
    (hLen : seen.length ≥ cap)
    (hPurge : (purgePeerSeen seen now).length ≥ cap) :
    peerAcceptSeen seen cap rk now ts = none := by
  unfold peerAcceptSeen
  cases sigSeenGet seen rk with
  | none => simp [hLen, hPurge]
  | some exp =>
      by_cases hExp : exp ≥ now
      · simp [hExp]
      · simp [hExp, hLen, hPurge]

def decidePeerIngress
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq) : PeerOutcome × Bool × PeerState :=
  let host := toLowerAscii (pr.base.host.getD "")
  if !allowedHost cfg host then
    (PeerOutcome.denied 421, false, st)
  else if isOriginBad cfg host pr.base.origin then
    (PeerOutcome.denied 403, false, st)
  else if isPeerPath pr.base.pathname then
    if !pcfg.enabled then
      (PeerOutcome.denied 403, false, st)
    else if pr.base.origin.isSome || pr.hasCookie || pr.hasHostCred || pr.base.xCcBody.isSome ||
            pr.peerTokenLegacy.isSome || pr.peerTicket.isSome || pr.hasDupPeerHdr then
      (PeerOutcome.denied 403, false, st)
    else if pr.base.pathname == "/api/peer/proof" then
      if pr.base.method != "GET" then
        (PeerOutcome.denied 405, false, st)
      else if pr.peerId.isSome || pr.peerSig.isSome || pr.peerBody.isSome || pr.peerRespNonce.isSome then
        (PeerOutcome.denied 403, false, st)
      else
        (PeerOutcome.peerProof, false, st)
    else
      match pr.peerId with
      | some pid =>
          let rk := peerReplayKey pcfg pr.peerSigNonce
          if pr.peerSig.isSome && pr.peerBody.isSome && pr.peerRespNonce.isSome && pr.peerSigValid &&
             decide (pr.peerSigTs + 60000 ≥ now) && decide (now + 60000 ≥ pr.peerSigTs) then
            match peerAcceptSeen st.peerSeen pcfg.peerSeenCap rk now pr.peerSigTs with
            | some seen' =>
                (PeerOutcome.peerRoute ⟨pid, pcfg.epoch, pcfg.authDomainId⟩, false,
                  { st with peerSeen := seen' })
            | none =>
                (PeerOutcome.denied 403, false, st)
          else
            (PeerOutcome.denied 403, false, st)
      | none =>
          (PeerOutcome.denied 403, false, st)
  else if hasPeerInboundHdr pr then
    (PeerOutcome.denied 403, false, st)
  else if pr.peerTicket.isSome then
    if isPeerAdminTicketPath pr.base.pathname && pr.base.origin.isNone &&
       !pr.hasCookie && !pr.hasHostCred && pr.base.xCcBody.isNone &&
       !pr.hasDupPeerHdr && pr.ticketLeaseActive then
      (PeerOutcome.ticketAdminRoute, false, st)
    else
      (PeerOutcome.denied 403, false, st)
  else
    let dr := denyReasonFixed ops cfg st.host.hostSeen now pr.base
    let st' := { st with host := { st.host with hostSeen := dr.seen' } }
    match dr.code with
    | some c => (PeerOutcome.denied c, false, st')
    | none =>
        if startsWithStr pr.base.pathname "/api/" then
          (PeerOutcome.hostApi, dr.ccAuthed, st')
        else
          (PeerOutcome.staticPage, dr.ccAuthed, st')

/-- **Peer Theorem 1**: Non-peer requests without any peer credential or ticket
    preserve the exact full decision (outcome, `ccAuthed`, host state, and `peerSeen`)
    of `denyReasonFixed`. -/
theorem peer_nonpeer_keeps_existing_auth
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq)
    (hHost : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = true)
    (hOrigin : isOriginBad cfg (toLowerAscii (pr.base.host.getD "")) pr.base.origin = false)
    (hNotPeer : isPeerPath pr.base.pathname = false)
    (hNoPeerHdr : hasPeerInboundHdr pr = false)
    (hNoTicket : pr.peerTicket = none) :
    decidePeerIngress ops cfg pcfg st now pr =
      (let dr := denyReasonFixed ops cfg st.host.hostSeen now pr.base
       let st' := { st with host := { st.host with hostSeen := dr.seen' } }
       match dr.code with
       | some c => (PeerOutcome.denied c, false, st')
       | none =>
           if startsWithStr pr.base.pathname "/api/" then
             (PeerOutcome.hostApi, dr.ccAuthed, st')
           else
             (PeerOutcome.staticPage, dr.ccAuthed, st')) := by
  unfold decidePeerIngress
  simp only [hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
    hOrigin, hNotPeer, hNoPeerHdr, hNoTicket, Option.isSome_none]

/-- **Peer Theorem 2**: A peer API route is authorized ONLY when the peer bridge is enabled,
    origin/cookie/host/xCcBody/legacy/ticket/dup headers are absent, required peer headers
    (`peerId`, `peerSig`, `peerBody`, `peerRespNonce`) are present and valid, the timestamp
    is within ±60s skew, the principal matches `pcfg.epoch` and `pcfg.authDomainId`, AND the
    replay nonce is fresh. -/
theorem peer_api_requires_enabled_valid_identity
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq) (p : PeerPrincipal)
    (h : (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.peerRoute p) :
    isPeerPath pr.base.pathname = true ∧
    pcfg.enabled = true ∧
    pr.base.origin = none ∧
    pr.hasCookie = false ∧
    pr.hasHostCred = false ∧
    pr.base.xCcBody = none ∧
    pr.peerTokenLegacy = none ∧
    pr.peerTicket = none ∧
    pr.hasDupPeerHdr = false ∧
    pr.peerId = some p.id ∧
    p.epoch = pcfg.epoch ∧
    p.authDomainId = pcfg.authDomainId ∧
    pr.peerSig.isSome = true ∧
    pr.peerBody.isSome = true ∧
    pr.peerRespNonce.isSome = true ∧
    pr.peerSigValid = true ∧
    pr.peerSigTs + 60000 ≥ now ∧
    now + 60000 ≥ pr.peerSigTs ∧
    peerReplayFresh st.peerSeen (peerReplayKey pcfg pr.peerSigNonce) now = true := by
  unfold decidePeerIngress at h
  dsimp only at h
  by_cases hHost : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = true
  · simp only [hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte] at h
    by_cases hOrig : isOriginBad cfg (toLowerAscii (pr.base.host.getD "")) pr.base.origin = true
    · simp [hOrig] at h
    · have hOrigF : isOriginBad cfg (toLowerAscii (pr.base.host.getD "")) pr.base.origin = false :=
        Bool.eq_false_iff.mpr hOrig
      simp only [hOrigF, Bool.false_eq_true, ↓reduceIte] at h
      by_cases hPeer : isPeerPath pr.base.pathname = true
      · simp only [hPeer, ↓reduceIte] at h
        by_cases hEn : pcfg.enabled = true
        · simp only [hEn, Bool.not_true, Bool.false_eq_true, ↓reduceIte] at h
          by_cases hBad :
              (pr.base.origin.isSome || pr.hasCookie || pr.hasHostCred || pr.base.xCcBody.isSome ||
               pr.peerTokenLegacy.isSome || pr.peerTicket.isSome || pr.hasDupPeerHdr) = true
          · simp [hBad] at h
          · have hBadF :
                (pr.base.origin.isSome || pr.hasCookie || pr.hasHostCred || pr.base.xCcBody.isSome ||
                 pr.peerTokenLegacy.isSome || pr.peerTicket.isSome || pr.hasDupPeerHdr) = false :=
              Bool.eq_false_iff.mpr hBad
            simp only [hBadF, Bool.false_eq_true, ↓reduceIte] at h
            by_cases hProof : (pr.base.pathname == "/api/peer/proof") = true
            · simp only [hProof, ↓reduceIte] at h
              split at h
              · cases h
              · split at h <;> cases h
            · have hProofF : (pr.base.pathname == "/api/peer/proof") = false :=
                Bool.eq_false_iff.mpr hProof
              simp only [hProofF, Bool.false_eq_true, ↓reduceIte] at h
              cases hId : pr.peerId with
              | none => simp [hId] at h
              | some pid =>
                  simp only [hId] at h
                  by_cases hSig :
                      (pr.peerSig.isSome && pr.peerBody.isSome && pr.peerRespNonce.isSome && pr.peerSigValid &&
                       decide (pr.peerSigTs + 60000 ≥ now) && decide (now + 60000 ≥ pr.peerSigTs)) = true
                  · simp only [hSig, ↓reduceIte] at h
                    cases hAcc : peerAcceptSeen st.peerSeen pcfg.peerSeenCap (peerReplayKey pcfg pr.peerSigNonce) now pr.peerSigTs with
                    | none => simp [hAcc] at h
                    | some seen' =>
                        simp only [hAcc] at h
                        have hpEq : PeerPrincipal.mk pid pcfg.epoch pcfg.authDomainId = p := by cases h; rfl
                        subst hpEq
                        simp only [Bool.or_eq_false_iff, Option.isSome_eq_false_iff,
                          Option.isNone_iff_eq_none] at hBadF
                        simp only [Bool.and_eq_true, decide_eq_true_eq] at hSig
                        rcases hBadF with ⟨⟨⟨⟨⟨⟨ho, hc⟩, hh⟩, hxb⟩, hl⟩, ht⟩, hd⟩
                        rcases hSig with ⟨⟨⟨⟨⟨hs1, hs2⟩, hs3⟩, hs4⟩, hts1⟩, hts2⟩
                        exact ⟨hPeer, hEn, ho, hc, hh, hxb, hl, ht, hd, rfl, rfl, rfl, hs1, hs2, hs3, hs4,
                          hts1, hts2, peerAcceptSeen_fresh _ _ _ _ _ _ hAcc⟩
                  · have hSigF :
                        (pr.peerSig.isSome && pr.peerBody.isSome && pr.peerRespNonce.isSome && pr.peerSigValid &&
                         decide (pr.peerSigTs + 60000 ≥ now) && decide (now + 60000 ≥ pr.peerSigTs)) = false :=
                      Bool.eq_false_iff.mpr hSig
                    simp [hSigF] at h
        · have hEnF : pcfg.enabled = false := Bool.eq_false_iff.mpr hEn
          simp [hEnF] at h
      · have hPeerF : isPeerPath pr.base.pathname = false := Bool.eq_false_iff.mpr hPeer
        simp only [hPeerF, Bool.false_eq_true, ↓reduceIte] at h
        by_cases hHdr : hasPeerInboundHdr pr = true
        · simp [hHdr] at h
        · have hHdrF : hasPeerInboundHdr pr = false := Bool.eq_false_iff.mpr hHdr
          simp only [hHdrF, Bool.false_eq_true, ↓reduceIte] at h
          by_cases hTk : pr.peerTicket.isSome = true
          · simp only [hTk, ↓reduceIte] at h
            split at h <;> cases h
          · have hTkF : pr.peerTicket.isSome = false := Bool.eq_false_iff.mpr hTk
            simp only [hTkF, Bool.false_eq_true, ↓reduceIte] at h
            cases hdc : (denyReasonFixed ops cfg st.host.hostSeen now pr.base).code with
            | some _ => simp [hdc] at h
            | none =>
                simp only [hdc] at h
                split at h <;> cases h
  · have hHostF : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = false :=
      Bool.eq_false_iff.mpr hHost
    simp [hHostF] at h

/-- **Peer Theorem 3**: Peer proofs, peer inbound routes, and outbound ticket routes
    NEVER obtain host authentication (`ccAuthed = false`). -/
theorem peer_identity_never_grants_host_auth
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq)
    (hOut : (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.peerProof ∨
            (∃ p, (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.peerRoute p) ∨
            (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.ticketAdminRoute) :
    (decidePeerIngress ops cfg pcfg st now pr).2.1 = false := by
  unfold decidePeerIngress at hOut ⊢
  dsimp only at hOut ⊢
  split
  · rfl
  · split
    · rfl
    · split
      · split
        · rfl
        · split
          · rfl
          · split
            · split
              · rfl
              · split <;> rfl
            · cases pr.peerId with
              | none => rfl
              | some _ =>
                  dsimp only
                  split
                  · cases peerAcceptSeen st.peerSeen pcfg.peerSeenCap (peerReplayKey pcfg pr.peerSigNonce) now pr.peerSigTs <;> rfl
                  · rfl
      · split
        · rfl
        · split
          · split <;> rfl
          · rename_i hHost hOrig hNotPeer hNoHdr hNoTk
            simp only [hHost, hOrig, hNotPeer, hNoHdr, hNoTk] at hOut
            cases hdc : (denyReasonFixed ops cfg st.host.hostSeen now pr.base).code with
            | some _ => rfl
            | none =>
                simp only [hdc] at hOut
                by_cases hApi : startsWithStr pr.base.pathname "/api/" = true
                · simp [hApi] at hOut
                · simp [hApi] at hOut

/-- **Peer Theorem 4**: Peer inbound and ticket requests NEVER mutate host state
    (`lastLang`, `hostSeen`, `setCookie`), even when `peerSeen` records a new replay entry. -/
theorem peer_request_preserves_host_state
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq)
    (h : isPeerPath pr.base.pathname = true ∨ pr.peerTicket.isSome = true) :
    (decidePeerIngress ops cfg pcfg st now pr).2.2.host = st.host := by
  unfold decidePeerIngress
  dsimp only
  split
  · rfl
  · split
    · rfl
    · split
      · split
        · rfl
        · split
          · rfl
          · split
            · split
              · rfl
              · split <;> rfl
            · cases pr.peerId with
              | none => rfl
              | some _ =>
                  dsimp only
                  split
                  · cases peerAcceptSeen st.peerSeen pcfg.peerSeenCap (peerReplayKey pcfg pr.peerSigNonce) now pr.peerSigTs <;> rfl
                  · rfl
      · split
        · rfl
        · split
          · split <;> rfl
          · rename_i _ _ hNotPeer _ hNoTk
            rcases h with hp | ht
            · exact absurd hp hNotPeer
            · exact absurd ht hNoTk

/-- **Peer Theorem 5**: When the peer bridge is disabled, EVERY request under `/api/peer/*`
    is denied (`421` or `403`) with `ccAuthed = false`. -/
theorem peer_disabled_rejects_all_peer_routes
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq)
    (hDis : pcfg.enabled = false)
    (hPeer : isPeerPath pr.base.pathname = true) :
    (∃ c, (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.denied c) ∧
    (decidePeerIngress ops cfg pcfg st now pr).2.1 = false := by
  unfold decidePeerIngress
  dsimp only
  split
  · exact ⟨⟨421, rfl⟩, rfl⟩
  · split
    · exact ⟨⟨403, rfl⟩, rfl⟩
    · simp [hDis]

/-- **Peer Theorem 6**: Peer inbound headers on any non-peer path, or an outbound ticket on
    any non-ticket path / with `xCcBody` / with an inactive session lease, are ALWAYS rejected
    with `ccAuthed = false`. -/
theorem peer_creds_rejected_on_ordinary_api
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq)
    (hNotPeer : isPeerPath pr.base.pathname = false)
    (hCred : hasPeerInboundHdr pr = true ∨
             (pr.peerTicket.isSome = true ∧
              (isPeerAdminTicketPath pr.base.pathname = false ∨
               pr.base.xCcBody.isSome = true ∨
               pr.ticketLeaseActive = false))) :
    (∃ c, (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.denied c) ∧
    (decidePeerIngress ops cfg pcfg st now pr).2.1 = false := by
  unfold decidePeerIngress
  dsimp only
  by_cases hHost : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = true
  · simp only [hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte]
    by_cases hOrig : isOriginBad cfg (toLowerAscii (pr.base.host.getD "")) pr.base.origin = true
    · simp only [hOrig, ↓reduceIte]
      exact ⟨⟨403, rfl⟩, trivial⟩
    · have hOrigF : isOriginBad cfg (toLowerAscii (pr.base.host.getD "")) pr.base.origin = false :=
        Bool.eq_false_iff.mpr hOrig
      simp only [hOrigF, Bool.false_eq_true, ↓reduceIte, hNotPeer]
      by_cases hHdr : hasPeerInboundHdr pr = true
      · simp only [hHdr, ↓reduceIte]
        exact ⟨⟨403, rfl⟩, trivial⟩
      · have hHdrF : hasPeerInboundHdr pr = false := Bool.eq_false_iff.mpr hHdr
        simp only [hHdrF, Bool.false_eq_true, ↓reduceIte]
        rcases hCred with hH | ⟨hTk, hFail⟩
        · exact absurd hH hHdr
        · simp only [hTk, ↓reduceIte]
          rcases hFail with hNotAdmin | hBody | hLease
          · simp only [hNotAdmin, Bool.false_and, Bool.false_eq_true, ↓reduceIte]
            exact ⟨⟨403, rfl⟩, trivial⟩
          · have hIsNoneF : pr.base.xCcBody.isNone = false := by
              cases hX : pr.base.xCcBody with
              | none => simp [hX] at hBody
              | some _ => rfl
            simp only [hIsNoneF, Bool.and_false, Bool.false_and, Bool.false_eq_true, ↓reduceIte]
            exact ⟨⟨403, rfl⟩, trivial⟩
          · simp only [hLease, Bool.and_false, Bool.false_eq_true, ↓reduceIte]
            exact ⟨⟨403, rfl⟩, trivial⟩
  · have hHostF : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = false :=
      Bool.eq_false_iff.mpr hHost
    simp only [hHostF, Bool.not_false, ↓reduceIte]
    exact ⟨⟨421, rfl⟩, trivial⟩

/-- **Peer Theorem 7**: Cross-principal, stale-epoch, or stale-authDomainId access to any
    peer task is denied. -/
theorem peer_cross_principal_task_isolation
    (p : PeerPrincipal) (t : PeerTask)
    (h : p.id ≠ t.owner ∨ p.epoch ≠ t.epoch ∨ p.authDomainId ≠ t.authDomainId) :
    canAccessPeerTask p t = false := by
  unfold canAccessPeerTask
  rcases h with hid | hepoch | hdom
  · simp [beq_false_of_ne hid]
  · simp [beq_false_of_ne hepoch]
  · simp [beq_false_of_ne hdom]

/-- **Peer Theorem 8**: Once a peer request is accepted and updates `peerSeen`, replaying
    the same request for any `now' ≤ pr.peerSigTs + 60000` (matching JS `ts + 60e3` deadline)
    is unconditionally denied (`403`, `ccAuthed = false`). -/
theorem peer_replay_rejected_after_accept
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now now' : Nat)
    (pr : PeerReq) (p : PeerPrincipal)
    (hAcc : (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.peerRoute p)
    (hWin : now' ≤ pr.peerSigTs + 60000) :
    let st' := (decidePeerIngress ops cfg pcfg st now pr).2.2
    (decidePeerIngress ops cfg pcfg st' now' pr).1 = PeerOutcome.denied 403 ∧
    (decidePeerIngress ops cfg pcfg st' now' pr).2.1 = false := by
  have hReq := peer_api_requires_enabled_valid_identity ops cfg pcfg st now pr p hAcc
  rcases hReq with ⟨hPeer, hEn, hOrig, hCook, hHostC, hXBody, hLeg, hTk, hDup, hId, _, _, hSig, hBody, hRN, hValid, hTs1, hTs2, _⟩
  have hHost : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = true := by
    by_cases hH : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = true
    · exact hH
    · have hHF : allowedHost cfg (toLowerAscii (pr.base.host.getD "")) = false := Bool.eq_false_iff.mpr hH
      unfold decidePeerIngress at hAcc
      simp [hHF] at hAcc
  have hNotProof : (pr.base.pathname == "/api/peer/proof") = false := by
    by_cases hP : (pr.base.pathname == "/api/peer/proof") = true
    · unfold decidePeerIngress at hAcc
      simp only [hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
        isOriginBad, hOrig, hPeer, hEn, hCook, hHostC, hXBody, hLeg, hTk, hDup,
        Option.isSome_none, Bool.or_false, hP] at hAcc
      split at hAcc
      · cases hAcc
      · split at hAcc <;> cases hAcc
    · exact Bool.eq_false_iff.mpr hP
  have hRecorded :
      sigSeenGet (decidePeerIngress ops cfg pcfg st now pr).2.2.peerSeen (peerReplayKey pcfg pr.peerSigNonce) =
        some (pr.peerSigTs + 60000) := by
    unfold decidePeerIngress at hAcc ⊢
    simp only [hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
      isOriginBad, hOrig, hPeer, hEn, hCook, hHostC, hXBody, hLeg, hTk, hDup,
      Option.isSome_none, Bool.or_false, hNotProof, hId, hSig, hBody, hRN, hValid,
      hTs1, hTs2, decide_true, Bool.and_true] at hAcc ⊢
    cases hPS : peerAcceptSeen st.peerSeen pcfg.peerSeenCap (peerReplayKey pcfg pr.peerSigNonce) now pr.peerSigTs with
    | none => simp [hPS] at hAcc
    | some seen' =>
        simp only [hPS] at hAcc ⊢
        exact peerAcceptSeen_records _ _ _ _ _ _ hPS
  suffices hStep : ∀ st' : PeerState,
      sigSeenGet st'.peerSeen (peerReplayKey pcfg pr.peerSigNonce) = some (pr.peerSigTs + 60000) →
      (decidePeerIngress ops cfg pcfg st' now' pr).1 = PeerOutcome.denied 403 ∧
      (decidePeerIngress ops cfg pcfg st' now' pr).2.1 = false by
    exact hStep _ hRecorded
  intro st' hGet
  have hGe : pr.peerSigTs + 60000 ≥ now' := hWin
  unfold decidePeerIngress
  simp only [hHost, Bool.not_true, Bool.false_eq_true, ↓reduceIte,
    isOriginBad, hOrig, hPeer, hEn, hCook, hHostC, hXBody, hLeg, hTk, hDup,
    Option.isSome_none, Bool.or_false, hNotProof, hId, hSig, hBody, hRN, hValid,
    hGe, decide_true, Bool.and_true]
  by_cases hSkew2 : now' + 60000 ≥ pr.peerSigTs
  · simp [hSkew2, peerAcceptSeen, hGet, hGe]
  · simp [hSkew2]

/-- **Peer Theorem 9**: When the peer replay table is at capacity and contains no expired
    entries (`(purgePeerSeen st.peerSeen now).length ≥ pcfg.peerSeenCap`), every signed
    peer route request is denied without evicting active replay entries. -/
theorem peer_replay_cap_rejects_when_saturated
    (ops : CryptoOps) (cfg : GatewayCfg) (pcfg : PeerCfg) (st : PeerState) (now : Nat)
    (pr : PeerReq)
    (hPeer : isPeerPath pr.base.pathname = true)
    (hNotProof : (pr.base.pathname == "/api/peer/proof") = false)
    (hLen : st.peerSeen.length ≥ pcfg.peerSeenCap)
    (hPurge : (purgePeerSeen st.peerSeen now).length ≥ pcfg.peerSeenCap) :
    (∃ c, (decidePeerIngress ops cfg pcfg st now pr).1 = PeerOutcome.denied c) ∧
    (decidePeerIngress ops cfg pcfg st now pr).2.1 = false ∧
    (decidePeerIngress ops cfg pcfg st now pr).2.2.peerSeen = st.peerSeen := by
  suffices hD : ∃ c, decidePeerIngress ops cfg pcfg st now pr = (PeerOutcome.denied c, false, st) by
    rcases hD with ⟨c, hc⟩
    rw [hc]
    exact ⟨⟨c, rfl⟩, rfl, rfl⟩
  unfold decidePeerIngress
  dsimp only
  split
  · exact ⟨421, rfl⟩
  · split
    · exact ⟨403, rfl⟩
    · split
      · exact ⟨403, rfl⟩
      · split
        · exact ⟨403, rfl⟩
        · try simp only [hNotProof, Bool.false_eq_true, ↓reduceIte]
          cases pr.peerId with
          | none => exact ⟨403, rfl⟩
          | some _ =>
              dsimp only
              split
              · rw [peerAcceptSeen_cap_saturated st.peerSeen pcfg.peerSeenCap _ now pr.peerSigTs hLen hPurge]
                exact ⟨403, rfl⟩
              · exact ⟨403, rfl⟩

/-! ### 5. Complete Axiom Audit (Confirm Zero `sorryAx`, Zero Custom Axioms) -/

-- Positive Security Theorems
#print axioms invalid_host_always_421
#print axioms cross_origin_always_403
#print axioms denied_never_marks_ccAuthed
#print axioms unauthenticated_api_always_denied
#print axioms hachineo_cookie_isolated_to_ui_host_and_local_addr
#print axioms cookie_api_rejects_cross_and_same_site_fetch
#print axioms session_cookie_isolated_across_boots
#print axioms proof_binds_local_address
#print axioms hmac_domain_separation
#print axioms sigOk_no_replay_below_cap
#print axioms server_no_route_before_auth

-- Counterexample Theorems
#print axioms counterexample_1_devside_app_get_method_confusion
#print axioms counterexample_2_cookie_post_without_origin_or_fetch_metadata
#print axioms counterexample_3_unauth_non_api_mutates_last_lang
#print axioms counterexample_4_sigOk_fifo_eviction_enables_replay_universal
#print axioms counterexample_4_production_cap_8000_replay
#print axioms counterexample_5_cookie_shadowing_at_9th_match
#print axioms counterexample_6_query_token_mints_cookie_in_prefix_mode

-- Fixed Model Safety Theorems
#print axioms sigOkFixed_preserves_live_nonce
#print axioms fixed_sigOk_unconditional_replay_immunity
#print axioms fixed_cookie_write_requires_origin_and_same_origin_site
#print axioms fixed_devside_mutating_ops_require_post
#print axioms fixed_unauth_request_preserves_lastLang
#print axioms fixed_prefix_mode_never_sets_query_cookie

-- Peer Bridge Isolation Theorems
#print axioms peer_nonpeer_keeps_existing_auth
#print axioms peer_api_requires_enabled_valid_identity
#print axioms peer_identity_never_grants_host_auth
#print axioms peer_request_preserves_host_state
#print axioms peer_disabled_rejects_all_peer_routes
#print axioms peer_creds_rejected_on_ordinary_api
#print axioms peer_cross_principal_task_isolation
#print axioms peer_replay_rejected_after_accept
#print axioms peer_replay_cap_rejects_when_saturated

end HachiNeo.AccessAuth
