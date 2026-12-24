// R-82 回归：access.mjs 与 server.mjs 入口决定（evaluateAccess / decideIngress）与一次应用（applyIngressDecision）分离
import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import {
  BOOT,
  COOKIE,
  EMPTY_SHA,
  SESSION,
  TOKEN,
  UI_HOST,
  applyIngressDecision,
  decideIngress,
  denyReason,
  evaluateAccess,
  proof,
  recordDenyLog,
  toolProof,
} from "../gw/access.mjs";

const PORT = process.env.CCAPP_PORT || "9893";
const HOST = `127.0.0.1:${PORT}`;
const UIH = process.env.CCAPP_PREFIX ? `${UI_HOST}:${PORT}` : HOST;
const ACCESS_URL = pathToFileURL(fileURLToPath(new URL("../gw/access.mjs", import.meta.url))).href;

function makeReq({ method = "GET", url = "/api/status", headers = {}, local } = {}) {
  let resumed = 0;
  const hostVal = headers.host !== undefined ? headers.host : HOST;
  const localAddress = local || (String(hostVal || "").startsWith(UI_HOST) ? UI_HOST : "127.0.0.1");
  return {
    method,
    url,
    headers: { host: hostVal, ...headers },
    socket: { localAddress },
    resume() { resumed++; },
    get _resumed() { return resumed; },
  };
}

function makeRes() {
  const headers = new Map();
  let status = null;
  let headHeaders = null;
  let ended = 0;
  let writeHeadCount = 0;
  let body = null;
  return {
    headersSent: false,
    writableEnded: false,
    setHeader(k, v) { headers.set(String(k).toLowerCase(), v); },
    getHeader(k) { return headers.get(String(k).toLowerCase()); },
    writeHead(code, hdrs) {
      writeHeadCount++;
      status = code;
      headHeaders = hdrs || {};
      this.headersSent = true;
    },
    end(chunk) {
      ended++;
      body = chunk === undefined ? "" : Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk);
      this.writableEnded = true;
    },
    get _status() { return status; },
    get _headHeaders() { return headHeaders; },
    get _ended() { return ended; },
    get _writeHeadCount() { return writeHeadCount; },
    get _body() { return body; },
  };
}

function makeSig(reqPath, { ts = Date.now(), nonce = crypto.randomBytes(16).toString("hex"), boot = BOOT, local = UI_HOST, method = "GET", body = EMPTY_SHA } = {}) {
  const mac = crypto.createHmac("sha256", TOKEN)
    .update(`sig2:${boot}:${local}:${method}:${ts}:${nonce}:${body}:${reqPath}`)
    .digest("hex");
  return `${ts}.${nonce}.${mac}`;
}

test("evaluateAccess 与 decideIngress 纯判定不修改 req / socket 上下文", () => {
  const bodySha = crypto.createHash("sha256").update('{"ok":1}').digest("hex");
  const sig = makeSig("/api/native/sessions/s1", { method: "POST", body: bodySha });
  const req = makeReq({
    method: "POST",
    url: "/api/native/sessions/s1",
    headers: { host: UIH, "x-cc-sig": sig, "x-cc-body": bodySha, "x-cc-lang": "en" },
    local: UI_HOST,
  });

  const d = decideIngress(req);
  assert.equal(d.action, "proceed");
  assert.equal(d.reason, "api_sig");
  assert.equal(d.context.authed, true);
  assert.equal(d.context.authMethod, "sig");
  assert.equal(d.context.bodySha, bodySha);
  assert.equal(d.context.markSocket, true);
  assert.equal(d.context.updateLang, true);
  assert.equal(d.context.setCookie, null);
  assert.equal(d.pathname, "/api/native/sessions/s1");

  // 决定阶段绝不产生副作用
  assert.equal(req.ccAuthed, undefined);
  assert.equal(req.ccBodySha, undefined);
  assert.equal(req.socket.__cc, undefined);
  assert.equal(req._resumed, 0);

  // 同一个 POST sig 重放必须被拒 403（回落至无 Origin/Sec-Fetch-Site 的写请求校验）
  const replay = decideIngress(req);
  assert.equal(replay.action, "respond");
  assert.equal(replay.status, 403);
  assert.equal(replay.reason, "cookie_csrf");

  // GET sig 首次放行，重放被拒 403（unauthenticated）
  const getSig = makeSig("/api/native/sessions/s1", { method: "GET" });
  const getReq = makeReq({
    method: "GET",
    url: "/api/native/sessions/s1",
    headers: { host: UIH, "x-cc-sig": getSig },
    local: UI_HOST,
  });
  assert.equal(decideIngress(getReq).action, "proceed");
  const getReplay = decideIngress(getReq);
  assert.equal(getReplay.action, "respond");
  assert.equal(getReplay.status, 403);
  assert.equal(getReplay.reason, "unauthenticated");
});

test("decideIngress 严格保持原判定优先级：目标畸形 → Host 421 → Origin 403 → 非 API / __proof / API 凭据", () => {
  // 1. 畸形目标优先于 Host（即使 Host 非法也返回 400 bad request，且不记 denyLog）
  for (const badUrl of ["", "//evil.example/api/status", "http://127.0.0.1/api/status"]) {
    const d = decideIngress(makeReq({ url: badUrl, headers: { host: "evil.example" } }));
    assert.equal(d.action, "respond");
    assert.equal(d.status, 400);
    assert.deepEqual(d.body, { error: "bad request" });
    assert.equal(d.drainReq, true);
    assert.equal(d.logDeny, false);
    assert.equal(d.reason, "bad_target");
  }

  // 2. Host 非法（即使携带有效 Token 和合法 Origin）→ 421 bad host
  const badHost = decideIngress(makeReq({
    url: "/api/status",
    headers: { host: "evil.example", "x-cc-token": TOKEN, origin: `http://${HOST}` },
  }));
  assert.equal(badHost.action, "respond");
  assert.equal(badHost.status, 421);
  assert.deepEqual(badHost.body, { error: "bad host" });
  assert.equal(badHost.drainReq, true);
  assert.equal(badHost.logDeny, true);
  assert.equal(badHost.reason, "bad_host");

  // 3. 跨回环 Origin（即使对静态页或携带有效 Token）→ 403 forbidden
  const otherHost = HOST === `127.0.0.1:${PORT}` ? `localhost:${PORT}` : `127.0.0.1:${PORT}`;
  const badOriginStatic = decideIngress(makeReq({
    url: "/index.html",
    headers: { host: HOST, origin: `http://${otherHost}` },
  }));
  assert.equal(badOriginStatic.action, "respond");
  assert.equal(badOriginStatic.status, 403);
  assert.equal(badOriginStatic.reason, "bad_origin");

  const badOriginApi = decideIngress(makeReq({
    url: "/api/events",
    headers: { host: HOST, origin: `http://${otherHost}`, "x-cc-token": TOKEN },
  }));
  assert.equal(badOriginApi.action, "respond");
  assert.equal(badOriginApi.status, 403);
  assert.equal(badOriginApi.reason, "bad_origin");
});

test("decideIngress 保持各入口差异：静态页、/__proof、SSE、Native API、Cookie CSRF 与 Sig 回退", () => {
  // 静态页未鉴权：放行但不设 authed / socket / lang
  const staticUnauth = decideIngress(makeReq({ url: "/web/xterm.js", headers: { host: HOST, "x-cc-lang": "en" } }));
  assert.equal(staticUnauth.action, "proceed");
  assert.equal(staticUnauth.reason, "static_allow");
  assert.equal(staticUnauth.context.authed, false);
  assert.equal(staticUnauth.context.markSocket, false);
  assert.equal(staticUnauth.context.updateLang, false);

  // 静态页带跨站 Sec-Fetch-Site 与 Cookie：仍放行但不得视为 authed
  const staticCrossSite = decideIngress(makeReq({
    url: "/index.html",
    headers: { host: UIH, cookie: `${COOKIE}=${SESSION}`, "sec-fetch-site": "cross-site" },
  }));
  assert.equal(staticCrossSite.action, "proceed");
  assert.equal(staticCrossSite.context.authed, false);

  // 静态页带同源 Cookie：放行且 authed=true
  const staticCookie = decideIngress(makeReq({
    url: "/index.html",
    headers: { host: UIH, cookie: `${COOKIE}=${SESSION}`, "sec-fetch-site": "same-origin" },
  }));
  assert.equal(staticCookie.action, "proceed");
  assert.equal(staticCookie.context.authed, true);
  assert.equal(staticCookie.context.authMethod, "cookie");
  assert.equal(staticCookie.context.updateLang, true);

  // GET /__proof 畸形随机数 → 400 bad nonce，不排水、不更新语言
  const badProof = decideIngress(makeReq({ url: "/__proof?n=short", headers: { host: UIH }, local: UI_HOST }));
  assert.equal(badProof.action, "respond");
  assert.equal(badProof.status, 400);
  assert.deepEqual(badProof.body, { error: "bad nonce" });
  assert.equal(badProof.drainReq, false);
  assert.equal(badProof.context.updateLang, false);

  // GET /__proof 合法随机数（App 与 tool 域）→ 200 text/plain，不更新语言，带 Token 时标 socket
  const n = crypto.randomBytes(16).toString("hex");
  const okProof = decideIngress(makeReq({
    url: `/__proof?n=${n}`,
    headers: { host: UIH, "x-cc-token": TOKEN },
    local: UI_HOST,
  }));
  assert.equal(okProof.action, "respond");
  assert.equal(okProof.status, 200);
  assert.equal(okProof.bodyKind, "text");
  assert.equal(okProof.body, proof(n, UI_HOST));
  assert.deepEqual(okProof.headers, { "content-type": "text/plain", "cache-control": "no-store" });
  assert.equal(okProof.context.authed, true);
  assert.equal(okProof.context.markSocket, true);
  assert.equal(okProof.context.updateLang, false);

  const okToolProof = decideIngress(makeReq({
    url: `/__proof?for=tool&n=${n}`,
    headers: { host: HOST },
    local: "127.0.0.1",
  }));
  assert.equal(okToolProof.action, "respond");
  assert.equal(okToolProof.status, 200);
  assert.equal(okToolProof.body, toolProof(n, "127.0.0.1"));
  assert.equal(okToolProof.context.authed, false);

  // /api/events（SSE）与 /api/native/events 走 Token 放行
  for (const apiPath of ["/api/events", "/api/native/events?sid=s1"]) {
    const ok = decideIngress(makeReq({ url: apiPath, headers: { host: HOST, "x-cc-token": TOKEN } }));
    assert.equal(ok.action, "proceed");
    assert.equal(ok.reason, "api_token");
    assert.equal(ok.context.authed, true);
  }

  // 无效 X-CC-Sig 回退至有效 Cookie（且不得污染 bodySha）
  const fallback = decideIngress(makeReq({
    method: "GET",
    url: "/api/status",
    headers: { host: UIH, "x-cc-sig": "invalid.sig.value", cookie: `${COOKIE}=${SESSION}` },
  }));
  assert.equal(fallback.action, "proceed");
  assert.equal(fallback.reason, "api_cookie");
  assert.equal(fallback.context.authMethod, "cookie");
  assert.equal(fallback.context.bodySha, null);

  // Cookie 写请求缺少 Origin 与 Sec-Fetch-Site: same-origin → 403 cookie_csrf
  const csrf = decideIngress(makeReq({
    method: "POST",
    url: "/api/settings",
    headers: { host: UIH, cookie: `${COOKIE}=${SESSION}` },
  }));
  assert.equal(csrf.action, "respond");
  assert.equal(csrf.status, 403);
  assert.equal(csrf.reason, "cookie_csrf");

  // Cookie 带 bad sec-fetch-site → 403 bad_fetch_site
  const badSite = decideIngress(makeReq({
    method: "GET",
    url: "/api/status",
    headers: { host: UIH, cookie: `${COOKIE}=${SESSION}`, "sec-fetch-site": "cross-site" },
  }));
  assert.equal(badSite.action, "respond");
  assert.equal(badSite.status, 403);
  assert.equal(badSite.reason, "bad_fetch_site");
});

test("applyIngressDecision 一次应用响应/上下文/语言/限流日志，重复调用对同一 res 幂等无副作用", () => {
  // 1. 放行路径：仅一次写上下文、Set-Cookie、语言
  const req1 = makeReq({ url: "/api/status", headers: { host: HOST, "x-cc-token": TOKEN, "x-cc-lang": "en" } });
  const res1 = makeRes();
  const d1 = {
    ...decideIngress(req1),
    context: { authed: true, authMethod: "token", bodySha: "a".repeat(64), markSocket: true, updateLang: true, setCookie: `${COOKIE}=${SESSION}; Path=/; HttpOnly; SameSite=Strict` },
  };
  let langCalls = 0;
  const firstProceed = applyIngressDecision(req1, res1, d1, { onAuthedLang: () => { langCalls++; } });
  assert.equal(firstProceed, true);
  assert.equal(req1.ccAuthed, 1);
  assert.equal(req1.ccBodySha, "a".repeat(64));
  assert.equal(req1.socket.__cc, 1);
  assert.equal(res1.getHeader("set-cookie"), `${COOKIE}=${SESSION}; Path=/; HttpOnly; SameSite=Strict`);
  assert.equal(langCalls, 1);

  // 对同一 res 第二次应用被拦截，不重复调用 onAuthedLang
  const secondProceed = applyIngressDecision(req1, res1, d1, { onAuthedLang: () => { langCalls++; } });
  assert.equal(secondProceed, false);
  assert.equal(langCalls, 1);

  // 2. 拒绝路径：记 denyLog、resume 请求体、仅写一次 403 响应，不更新语言
  const req2 = makeReq({ url: "/api/status", headers: { host: HOST } });
  const res2 = makeRes();
  const d2 = decideIngress(req2);
  let denyCalls = 0;
  let sendCalls = 0;
  let langCalls2 = 0;
  const ok2 = applyIngressDecision(req2, res2, d2, {
    sendJson(r, code, obj) {
      sendCalls++;
      r.writeHead(code, { "content-type": "application/json; charset=utf-8" });
      r.end(JSON.stringify(obj));
    },
    onDenyLog() { denyCalls++; },
    onAuthedLang() { langCalls2++; },
  });
  assert.equal(ok2, false);
  assert.equal(req2._resumed, 1);
  assert.equal(req2.ccAuthed, undefined);
  assert.equal(req2.socket.__cc, undefined);
  assert.equal(denyCalls, 1);
  assert.equal(sendCalls, 1);
  assert.equal(langCalls2, 0);
  assert.equal(res2._status, 403);
  assert.deepEqual(JSON.parse(res2._body), { error: "forbidden" });

  // 再次应用同一拒绝决定：不得重复写响应、不得重复记日志或 resume
  assert.equal(applyIngressDecision(req2, res2, d2, {
    sendJson() { sendCalls++; },
    onDenyLog() { denyCalls++; },
  }), false);
  assert.equal(sendCalls, 1);
  assert.equal(denyCalls, 1);
  assert.equal(req2._resumed, 1);
  assert.equal(res2._writeHeadCount, 1);
  assert.equal(res2._ended, 1);

  // 3. /__proof 200 text/plain 路径：直接写一次头与正文，不调用 sendJson / onAuthedLang
  const n = crypto.randomBytes(16).toString("hex");
  const req3 = makeReq({ url: `/__proof?n=${n}`, headers: { host: UIH }, local: UI_HOST });
  const res3 = makeRes();
  const d3 = decideIngress(req3);
  let jsonCalled = 0;
  assert.equal(applyIngressDecision(req3, res3, d3, {
    sendJson() { jsonCalled++; },
    onAuthedLang() { langCalls2++; },
  }), false);
  assert.equal(jsonCalled, 0);
  assert.equal(langCalls2, 0);
  assert.equal(res3._status, 200);
  assert.equal(res3._body, proof(n, UI_HOST));
  assert.equal(res3._headHeaders["content-type"], "text/plain");
  assert.equal(res3._headHeaders["cache-control"], "no-store");
});

test("recordDenyLog 10 秒限流折叠计数行为不变", () => {
  const state = { at: 0, n: 0 };
  const lines = [];
  const r = makeReq({ method: "POST", url: "/api/chat", headers: { host: "evil.example", origin: "http://evil.example" } });
  recordDenyLog(r, "/api/chat", 421, { now: 20000, writeLog: (s) => lines.push(s), state });
  assert.equal(lines.length, 1);
  assert.match(lines[0], /POST \/api\/chat → 421/);
  assert.equal(state.at, 20000);
  assert.equal(state.n, 0);

  recordDenyLog(r, "/api/chat", 421, { now: 21000, writeLog: (s) => lines.push(s), state });
  recordDenyLog(r, "/api/chat", 421, { now: 25000, writeLog: (s) => lines.push(s), state });
  assert.equal(lines.length, 1);
  assert.equal(state.n, 2);

  recordDenyLog(r, "/api/chat", 421, { now: 31000, writeLog: (s) => lines.push(s), state });
  assert.equal(lines.length, 2);
  assert.match(lines[1], /此前 10 秒内另有 2 次被拒/);
  assert.equal(state.n, 0);
});

test("devside（无 PREFIX）与生产（有 PREFIX）下 GET /?t=TOKEN 种 Cookie 决定隔离验证", () => {
  const probe = (prefix) => {
    const script = `
      const a = await import(${JSON.stringify(ACCESS_URL)});
      const port = process.env.CCAPP_PORT || "9893";
      const host = prefix ? (a.UI_HOST + ":" + port) : ("127.0.0.1:" + port);
      const local = prefix ? a.UI_HOST : "127.0.0.1";
      const dRoot = a.decideIngress({ method: "GET", url: "/?t=" + a.TOKEN, headers: { host }, socket: { localAddress: local } });
      const dIndex = a.decideIngress({ method: "GET", url: "/index.html?t=" + a.TOKEN, headers: { host }, socket: { localAddress: local } });
      const dBad = a.decideIngress({ method: "GET", url: "/?t=" + "0".repeat(64), headers: { host }, socket: { localAddress: local } });
      console.log(JSON.stringify({
        rootCookie: dRoot.context.setCookie,
        indexCookie: dIndex.context.setCookie,
        badCookie: dBad.context.setCookie,
        expected: a.COOKIE + "=" + a.SESSION + "; Path=/; HttpOnly; SameSite=Strict",
      }));
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", `const prefix = ${JSON.stringify(prefix)};\n${script}`], {
      env: { ...process.env, CCAPP_PREFIX: prefix, CCAPP_TEST: "1" },
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
    return JSON.parse(r.stdout.trim().split("\n").pop());
  };

  const dev = probe("");
  assert.equal(dev.rootCookie, dev.expected, "devside GET /?t=TOKEN 应返回 Set-Cookie 决定");
  assert.equal(dev.indexCookie, dev.expected, "devside GET /index.html?t=TOKEN 应返回 Set-Cookie 决定");
  assert.equal(dev.badCookie, null, "错误令牌不得种 Cookie");

  const prod = probe(path.join(process.env.CCAPP_TMP, "fake-prefix"));
  assert.equal(prod.rootCookie, null, "PREFIX 生产模式下 GET /?t=TOKEN 不得种 Cookie");
  assert.equal(prod.indexCookie, null, "PREFIX 生产模式下 GET /index.html?t=TOKEN 不得种 Cookie");
});

test("兼容包装 denyReason 与 evaluateAccess 判定矩阵完全一致，且仅在放行时写入 req.ccAuthed", () => {
  const rAllow = makeReq({ url: "/api/status", headers: { host: HOST, "x-cc-token": TOKEN } });
  const evAllow = evaluateAccess(rAllow, new URL(`http://${HOST}/api/status`));
  assert.equal(evAllow.allow, true);
  assert.equal(rAllow.ccAuthed, undefined);
  assert.equal(denyReason(rAllow, new URL(`http://${HOST}/api/status`)), null);
  assert.equal(rAllow.ccAuthed, 1);

  const rDeny = makeReq({ url: "/api/status", headers: { host: HOST } });
  const evDeny = evaluateAccess(rDeny, new URL(`http://${HOST}/api/status`));
  assert.equal(evDeny.allow, false);
  assert.equal(evDeny.status, 403);
  assert.equal(denyReason(rDeny, new URL(`http://${HOST}/api/status`)), 403);
  assert.equal(rDeny.ccAuthed, undefined);
});
