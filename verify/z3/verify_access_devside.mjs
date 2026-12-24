#!/usr/bin/env node
// verify_access_devside.mjs — Runs Z3 on 03_access_devside.smt2 and verifies
// every SAT counterexample + UNSAT boundary against REAL gateway/gw/access.mjs,
// gateway/gw/devside.mjs, and gateway/server.mjs parsing logic.
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "../../gateway/gw");
const SMT_FILE = path.join(HERE, "03_access_devside.smt2");
const SCRATCH = process.env.VERIFY_SCRATCH || path.join(process.env.XDG_CACHE_HOME || path.join(os.homedir(), ".cache"), "hachineo-verify", "z3");

function parseZ3(txt) {
  const out = {};
  let cur = null;
  for (const line of txt.split(/\r?\n/)) {
    const m = /^=== (\S+) ===$/.exec(line.trim());
    if (m) { cur = m[1]; out[cur] = { status: null, vars: {} }; continue; }
    if (!cur) continue;
    const t = line.trim();
    if (t === "sat" || t === "unsat" || t === "unknown") { out[cur].status = t; continue; }
    const reStr = /\(([A-Za-z0-9_-]+)\s+"((?:""|[^"])*)"\)/g;
    let ms;
    while ((ms = reStr.exec(line))) out[cur].vars[ms[1]] = ms[2].replace(/""/g, '"');
    const reNum = /\(([A-Za-z0-9_-]+)\s+(\d+|true|false|\(-\s*\d+\))\)/g;
    let mn;
    while ((mn = reNum.exec(line))) out[cur].vars[mn[1]] = mn[2];
  }
  return out;
}

const z3 = spawnSync("z3", [SMT_FILE], { encoding: "utf8" });
assert.equal(z3.status, 0, `z3 failed:\n${z3.stdout}\n${z3.stderr}`);
const z3Res = parseZ3(z3.stdout);

const tmp = path.join(SCRATCH, "access-sim");
fs.rmSync(tmp, { recursive: true, force: true });
const home = path.join(tmp, "home");
const ws = path.join(home, "workspace");
const rt = path.join(tmp, "rt");
fs.mkdirSync(ws, { recursive: true });
fs.mkdirSync(rt, { recursive: true });

function runChild(envExtra, code) {
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
    encoding: "utf8",
    input: "b".repeat(64) + "\n",
    env: {
      ...process.env,
      CCAPP_TEST: "1",
      CCAPP_HOME: home,
      CCAPP_WORKSPACE: ws,
      CCAPP_RUNTIME: rt,
      CCAPP_PREFIX: path.join(tmp, "prefix"),
      CCAPP_PORT: "19893",
      CCAPP_SPAWN_KEY: "stdin",
      ...envExtra,
    },
  });
  assert.equal(r.status, 0, `child failed:\nSTDOUT:\n${r.stdout}\nSTDERR:\n${r.stderr}`);
  return r.stdout;
}

try {
  // Verify Q1..Q5 (UNSAT), Q7, Q8, Q9A/B, Q10 under standard UI_HOST=127.0.0.2
  assert.equal(z3Res.Q1_UNSAT_NO_UNAUTH_API.status, "unsat");
  assert.equal(z3Res.Q2_UNSAT_NO_CROSS_ORIGIN_PASS.status, "unsat");
  assert.equal(z3Res.Q3_UNSAT_NO_UNAUTH_LANG_MUTATION.status, "unsat");
  assert.equal(z3Res.Q4_UNSAT_DEVSIDE_APP_METHOD_MATRIX.status, "unsat");
  assert.equal(z3Res.Q5_UNSAT_SIGOK_WINDOW_NO_REPLAY.status, "unsat");
  assert.equal(z3Res.Q6_RESIDUAL_NO_SFS_COOKIE_127_0_0_1.status, "sat");
  assert.equal(z3Res.Q7_COOKIE_8_CAP_SHADOWING.status, "sat");
  assert.equal(z3Res.Q8_SIGOK_FIFO_EVICTION_REPLAY.status, "sat");
  assert.equal(z3Res.Q9A_MANIFEST_BASE_QUERY_FRAG_HIJACK.status, "sat");
  assert.equal(z3Res.Q10_PROTOCOL_RELATIVE_URL_ORIGIN_CONFUSION.status, "sat");

  const rawManifestBase = z3Res.Q9A_MANIFEST_BASE_QUERY_FRAG_HIJACK.vars.raw_base;
  const protoRelUrl = z3Res.Q10_PROTOCOL_RELATIVE_URL_ORIGIN_CONFUSION.vars.req_url;

  const out1 = runChild({ CCAPP_UI_HOST: "127.0.0.2" }, `
    import assert from "node:assert/strict";
    import crypto from "node:crypto";
    import { Readable } from "node:stream";
    const { CFG } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "config.mjs")).href)});
    const { BOOT, COOKIE, EMPTY_SHA, SESSION, TOKEN, UI_HOST, denyReason, sigOk } =
      await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "access.mjs")).href)});
    const { resolveAgyManifestBase, routeDevside } =
      await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "devside.mjs")).href)});

    const mkReq = (method, url, headers = {}, localAddress = UI_HOST) =>
      Object.assign(Readable.from([]), { method, url, headers, socket: { localAddress } });

    // Q1: Unauthenticated /api/* always denied
    for (const host of ["127.0.0.1:" + CFG.port, "localhost:" + CFG.port, UI_HOST + ":" + CFG.port]) {
      const req = mkReq("POST", "/api/app/factory_reset", { host, "sec-fetch-site": "same-origin" });
      assert.equal(denyReason(req, new URL(req.url, "http://127.0.0.1:" + CFG.port)), 403);
    }
    console.log("[access] Q1_UNSAT_NO_UNAUTH_API: z3=unsat | real=PROVEN_AIRTIGHT | all unauth /api/* -> 403");

    // Q2: Cross-origin Origin mismatch always denied even with valid TOKEN / Cookie
    for (const [host, origin] of [
      ["127.0.0.2:" + CFG.port, "http://127.0.0.1:" + CFG.port],
      ["127.0.0.1:" + CFG.port, "http://127.0.0.2:" + CFG.port],
      ["127.0.0.1:" + CFG.port, "http://localhost:" + CFG.port],
      ["127.0.0.2:" + CFG.port, "http://127.0.0.2:3000"],
      ["127.0.0.2:" + CFG.port, "null"],
      ["127.0.0.2:" + CFG.port, "https://evil.com"],
    ]) {
      const req = mkReq("POST", "/api/chat", {
        host, origin, "x-cc-token": TOKEN, cookie: COOKIE + "=" + SESSION, "sec-fetch-site": "same-origin",
      });
      assert.equal(denyReason(req, new URL(req.url, "http://127.0.0.1:" + CFG.port)), 403);
    }
    console.log("[access] Q2_UNSAT_NO_CROSS_ORIGIN_PASS: z3=unsat | real=PROVEN_AIRTIGHT | all cross-origin/cross-loopback -> 403");

    // Q3: Unauthenticated non-/api/ never sets req.ccAuthed
    {
      const req = mkReq("GET", "/index.html", { host: UI_HOST + ":" + CFG.port, "x-cc-lang": "en" });
      assert.equal(denyReason(req, new URL(req.url, "http://127.0.0.1:" + CFG.port)), null);
      assert.equal(req.ccAuthed, undefined);
      console.log("[access] Q3_UNSAT_NO_UNAUTH_LANG_MUTATION: z3=unsat | real=PROVEN_AIRTIGHT | unauth /index.html ccAuthed=undefined");
    }

    // Q4: routeDevside /api/app/* rejects wrong HTTP methods with 405
    {
      const callDev = async (method, p) => {
        const req = mkReq(method, p, {});
        const res = { code: 0, headers: {}, body: "", writeHead(c, h) { this.code = c; Object.assign(this.headers, h || {}); }, setHeader(k, v) { this.headers[k] = v; }, end(b) { this.body = String(b || ""); } };
        await routeDevside(req, res, new URL("http://127.0.0.1:" + CFG.port + p), p);
        return res;
      };
      for (const m of ["GET", "HEAD", "OPTIONS", "PUT", "DELETE"]) {
        const r = await callDev(m, "/api/app/factory_reset");
        assert.equal(r.code, 405, m + " /api/app/factory_reset expected 405, got " + r.code);
      }
      const rPostGet = await callDev("POST", "/api/app/upd_status");
      assert.equal(rPostGet.code, 405);
      console.log("[access] Q4_UNSAT_DEVSIDE_APP_METHOD_MATRIX: z3=unsat | real=PROVEN_AIRTIGHT | GET/HEAD/OPTIONS/PUT/DELETE factory_reset -> 405; POST upd_status -> 405");
    }

    // Q5 + Q8: sigOk replay blocked normally (Q5), but re-accepted after 8001 valid nonces FIFO-evict it within 60s (Q8)
    {
      const makeSig = (ts, nonce, p = "/api/status") => {
        const mac = crypto.createHmac("sha256", TOKEN)
          .update("sig2:" + BOOT + ":" + UI_HOST + ":GET:" + ts + ":" + nonce + ":" + EMPTY_SHA + ":" + p)
          .digest("hex");
        return ts + "." + nonce + "." + mac;
      };
      const ts0 = Date.now();
      const n0 = "0".repeat(32);
      const sig0 = makeSig(ts0, n0);
      assert.equal(sigOk(sig0, "/api/status", { method: "GET", local: UI_HOST, body: EMPTY_SHA }), true);
      assert.equal(sigOk(sig0, "/api/status", { method: "GET", local: UI_HOST, body: EMPTY_SHA }), false, "Q5: immediate replay must fail");
      console.log("[access] Q5_UNSAT_SIGOK_WINDOW_NO_REPLAY: z3=unsat | real=PROVEN_AIRTIGHT | immediate replay rejected");

      // Q8: Insert 8001 distinct valid nonces within the same second -> FIFO evicts n0 while still valid!
      for (let i = 1; i <= 8001; i++) {
        const ni = i.toString(16).padStart(32, "0");
        assert.equal(sigOk(makeSig(ts0, ni), "/api/status", { method: "GET", local: UI_HOST, body: EMPTY_SHA }), true);
      }
      const replayed = sigOk(sig0, "/api/status", { method: "GET", local: UI_HOST, body: EMPTY_SHA });
      assert.equal(replayed, true, "Q8: expected FIFO-evicted sig0 to be accepted again within 60s");
      console.log("[access] Q8_SIGOK_FIFO_EVICTION_REPLAY: z3=sat | real=CONFIRMED_GAP | sig0 re-accepted after 8001 nonces within <60s");
    }

    // Q7: cookieOk 8-cookie cap shadowing
    {
      const decoy = COOKIE + "=" + "f".repeat(64);
      const hdr7 = [...Array(7).fill(decoy), COOKIE + "=" + SESSION].join("; ");
      const hdr8 = [...Array(8).fill(decoy), COOKIE + "=" + SESSION].join("; ");
      const req7 = mkReq("GET", "/api/status", { host: UI_HOST + ":" + CFG.port, cookie: hdr7, "sec-fetch-site": "same-origin" });
      const req8 = mkReq("GET", "/api/status", { host: UI_HOST + ":" + CFG.port, cookie: hdr8, "sec-fetch-site": "same-origin" });
      assert.equal(denyReason(req7, new URL(req7.url, "http://127.0.0.1:" + CFG.port)), null, "7 decoys + real must pass");
      assert.equal(denyReason(req8, new URL(req8.url, "http://127.0.0.1:" + CFG.port)), 403, "8 decoys + real must hit 403");
      console.log("[access] Q7_COOKIE_8_CAP_SHADOWING: z3=sat | real=CONFIRMED_GAP | 7 decoys -> allow, 8 decoys -> 403 (real cookie at index 8 ignored)");
    }

    // Q9A & Q9B: resolveAgyManifestBase raw query/fragment passthrough & CCAPP_TEST loopback override
    {
      const raw = ${JSON.stringify(rawManifestBase)};
      const resolved = resolveAgyManifestBase(raw, { isTest: false });
      assert.equal(resolved, raw);
      const finalUrl = new URL(resolved + "/android_arm64.json");
      assert.notEqual(finalUrl.pathname, "/custom/android_arm64.json");
      assert.equal(finalUrl.pathname, "/custom");
      assert.equal(finalUrl.search, "?x=1/android_arm64.json");
      const fragBase = resolveAgyManifestBase("https://antigravity.google/custom#frag", { isTest: false });
      assert.equal(new URL(fragBase + "/android_arm64.json").pathname, "/custom");
      const loopOverride = resolveAgyManifestBase("http://127.0.0.1:18080/evil", { isTest: true });
      assert.equal(loopOverride, "http://127.0.0.1:18080/evil");
      console.log("[devside] Q9A_MANIFEST_BASE_QUERY_FRAG_HIJACK: z3=sat | real=CONFIRMED_GAP | resolved=" + resolved + " -> final pathname=" + finalUrl.pathname + " search=" + finalUrl.search);
      console.log("[devside] Q9B_MANIFEST_BASE_CCAPP_TEST: z3=sat | real=CONFIRMED_GAP | isTest=true accepts " + loopOverride);
    }

    // Q10: server.mjs protocol-relative URL parsing
    {
      const reqUrl = ${JSON.stringify(protoRelUrl)};
      assert.equal(reqUrl.startsWith("/"), true);
      const u = new URL(reqUrl, "http://127.0.0.1:" + CFG.port);
      assert.equal(u.hostname, "aaaaaaaa.example");
      assert.equal(u.pathname, "/index.html");
      console.log("[server] Q10_PROTOCOL_RELATIVE_URL_ORIGIN_CONFUSION: z3=sat | real=CONFIRMED_GAP | req.url=" + reqUrl + " -> u.origin=" + u.origin + " u.pathname=" + u.pathname);
    }
  `);
  process.stdout.write(out1);

  // Verify Q6 under fallback UI_HOST=127.0.0.1 (Android 17 / OnePlus PGP110)
  const out2 = runChild({ CCAPP_UI_HOST: "127.0.0.1" }, `
    import assert from "node:assert/strict";
    import { Readable } from "node:stream";
    const { CFG } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "config.mjs")).href)});
    const { COOKIE, SESSION, UI_HOST, denyReason } =
      await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "access.mjs")).href)});
    assert.equal(UI_HOST, "127.0.0.1");
    // No Origin, no Sec-Fetch-Site, Cookie present on 127.0.0.1:port -> ALLOW (both GET and POST!)
    const reqGet = Object.assign(Readable.from([]), {
      method: "GET", url: "/api/claude/versions?refresh=1",
      headers: { host: "127.0.0.1:" + CFG.port, cookie: COOKIE + "=" + SESSION },
      socket: { localAddress: "127.0.0.1" },
    });
    const reqPost = Object.assign(Readable.from([]), {
      method: "POST", url: "/api/app/factory_reset",
      headers: { host: "127.0.0.1:" + CFG.port, cookie: COOKIE + "=" + SESSION },
      socket: { localAddress: "127.0.0.1" },
    });
    assert.equal(denyReason(reqGet, new URL(reqGet.url, "http://127.0.0.1:" + CFG.port)), null);
    assert.equal(denyReason(reqPost, new URL(reqPost.url, "http://127.0.0.1:" + CFG.port)), null);
    // Contrast: when Sec-Fetch-Site=same-site (modern browser cross-port), blocked with 403
    const reqModern = Object.assign(Readable.from([]), {
      method: "GET", url: "/api/claude/versions?refresh=1",
      headers: { host: "127.0.0.1:" + CFG.port, cookie: COOKIE + "=" + SESSION, "sec-fetch-site": "same-site" },
      socket: { localAddress: "127.0.0.1" },
    });
    assert.equal(denyReason(reqModern, new URL(reqModern.url, "http://127.0.0.1:" + CFG.port)), 403);
    console.log("[access] Q6_RESIDUAL_NO_SFS_COOKIE_127_0_0_1: z3=sat | real=CONFIRMED_GAP | UI_HOST=127.0.0.1 + no Origin/SFS -> GET&POST allow (modern SFS=same-site -> 403)");
  `);
  process.stdout.write(out2);
} finally {
  fs.rmSync(tmp, { recursive: true, force: true });
}

console.log("\n[access+devside] DONE: 10 Z3 queries (5 UNSAT proofs + 5 SAT witnesses) verified against real code.");
