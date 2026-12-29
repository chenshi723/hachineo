// Lean 4 形式验证 P0/P1 回归测试（包 2：PathGuard / Access-Devside / SSE Bus & Native Replay）
// 覆盖：PathGuard-CE1、Access-CE1、Bus-CE1、Bus-CE2、Bus-CE3、Bus-CE4、Bus-CE5（及顺手修复的 Bus-CE6）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../gw");
const TMP_BASE = process.env.CCAPP_TMP || os.tmpdir();

function makeMockReq(urlPath, headers = {}) {
  const req = new EventEmitter();
  req.method = "GET";
  req.url = urlPath;
  req.headers = headers;
  return req;
}

function makeMockRes({ backpressureAfter = Infinity, autoDrain = false, initialWritableLength = 0 } = {}) {
  const ee = new EventEmitter();
  const chunks = [];
  let bytesWritten = 0;
  const res = Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: initialWritableLength,
    socket: { setNoDelay() {} },
    writeHead() {},
    setHeader() {},
    write(chunk) {
      const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk));
      chunks.push(buf.toString("utf8"));
      bytesWritten += buf.length;
      if (bytesWritten >= backpressureAfter) {
        this.writableLength += buf.length;
        if (autoDrain) {
          queueMicrotask(() => {
            if (!this.destroyed && !this.writableEnded) {
              this.writableLength = 0;
              ee.emit("drain");
            }
          });
        }
        return false;
      }
      return true;
    },
    triggerDrain() {
      this.writableLength = 0;
      ee.emit("drain");
    },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() {
      this.destroyed = true;
      ee.emit("close");
    },
    raw() { return chunks.join(""); },
    sseFrames() {
      const frames = [];
      for (const block of chunks.join("").split("\n\n")) {
        if (!block.trim()) continue;
        let id = null, data = null;
        for (const line of block.split("\n")) {
          if (line.startsWith("id: ")) id = line.slice(4);
          else if (line.startsWith("data: ")) data = line.slice(6);
        }
        if (data !== null) frames.push({ id, raw: data });
      }
      return frames;
    },
  });
  return res;
}

const tick = (ms = 20) => new Promise((r) => setTimeout(r, ms));

// ── PathGuard-CE1 (P0): holdsPrivate / isProtectedRoot 必须保护软链受保护根的真实物理祖先 ──
test("PathGuard-CE1：软链 workspace / runtime 的真实物理父目录受保护，禁止 rename/delete/建项目", () => {
  const runIsolated = (setupFn, childCode) => {
    const tmp = fs.realpathSync(fs.mkdtempSync(path.join(TMP_BASE, "lean-pg-")));
    try {
      const envExtra = setupFn(tmp);
      const script = `
        import assert from "node:assert/strict";
        import fs from "node:fs";
        import path from "node:path";
        import { Readable } from "node:stream";
        import { CFG } from ${JSON.stringify(pathToFileURL(path.join(GW_DIR, "config.mjs")).href)};
        import { zoneOf, holdsPrivate, isProtectedRoot } from ${JSON.stringify(pathToFileURL(path.join(GW_DIR, "pathguard.mjs")).href)};
        import { pathBlocked, routeFiles } from ${JSON.stringify(pathToFileURL(path.join(GW_DIR, "files.mjs")).href)};
        import { routeProjects } from ${JSON.stringify(pathToFileURL(path.join(GW_DIR, "projects.mjs")).href)};
        const TMP = process.env.REPRO_TMP;
        async function callRoute(route, method, urlPath, bodyObj) {
          const chunks = bodyObj !== undefined ? [Buffer.from(JSON.stringify(bodyObj))] : [];
          const req = Object.assign(Readable.from(chunks), {
            method,
            headers: bodyObj !== undefined ? { "content-type": "application/json" } : {},
          });
          const res = { code: 0, body: "", headers: {}, writeHead(c, h) { this.code = c; if (h) Object.assign(this.headers, h); }, setHeader(k, v) { this.headers[k] = v; }, end(b) { this.body = b ? String(b) : ""; } };
          const u = new URL("http://127.0.0.1" + urlPath);
          await route(req, res, u, u.pathname);
          return res;
        }
        ${childCode}
      `;
      const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
        encoding: "utf8",
        env: { ...process.env, CCAPP_TEST: "1", REPRO_TMP: tmp, ...envExtra },
      });
      assert.equal(r.status, 0, `subprocess failed:\nSTDOUT: ${r.stdout}\nSTDERR: ${r.stderr}`);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  };

  // Case A: 软链 CFG.workspace 指向外部目录，禁止对其真实父目录 rename / delete
  runIsolated(
    (tmp) => {
      const appData = path.join(tmp, "appdata");
      const home = path.join(appData, "files", "home");
      const runtime = path.join(appData, "files", "runtime");
      const realParent = path.join(tmp, "ext", "storage", "MyFolder", "ParentOfWs");
      const realWs = path.join(realParent, "real-ws");
      const symWs = path.join(home, "workspace");
      fs.mkdirSync(home, { recursive: true });
      fs.mkdirSync(runtime, { recursive: true });
      fs.mkdirSync(realWs, { recursive: true });
      fs.writeFileSync(path.join(realWs, "precious.txt"), "IMPORTANT");
      fs.symlinkSync(realWs, symWs);
      return { CCAPP_DATA_DIR: appData, CCAPP_HOME: home, CCAPP_RUNTIME: runtime, CCAPP_WORKSPACE: symWs, CCAPP_PREFIX: "" };
    },
    `
      const realParent = path.join(TMP, "ext", "storage", "MyFolder", "ParentOfWs");
      const realWs = path.join(realParent, "real-ws");
      assert.equal(holdsPrivate(realParent), true);
      assert.equal(isProtectedRoot(realParent, { allowCustomSharedSubdir: true }), true);
      const ren = await callRoute(routeFiles, "POST", "/api/file/rename?from=" + encodeURIComponent(realParent) + "&name=Moved");
      assert.equal(ren.code, 403, "rename 必须拦截: " + ren.body);
      const del = await callRoute(routeFiles, "POST", "/api/file/delete?path=" + encodeURIComponent(realParent));
      assert.equal(del.code, 403, "delete 必须拦截: " + del.body);
      assert.equal(fs.existsSync(realWs), true, "真实 workspace 必须完好无损");
    `,
  );

  // Case B: 软链 CFG.runtime 物理落在 CFG.workspace/sub 内，必须撤销 workspace 豁免并禁止删 wsSub
  runIsolated(
    (tmp) => {
      const appData = path.join(tmp, "appdata");
      const home = path.join(appData, "files", "home");
      const ws = path.join(home, "workspace");
      const wsSub = path.join(ws, "sub");
      const realRt = path.join(wsSub, "real-runtime");
      const symRt = path.join(appData, "files", "runtime-link");
      fs.mkdirSync(realRt, { recursive: true });
      fs.writeFileSync(path.join(realRt, "secret-bin"), "RUNTIME_SECRET");
      fs.symlinkSync(realRt, symRt);
      return { CCAPP_DATA_DIR: appData, CCAPP_HOME: home, CCAPP_RUNTIME: symRt, CCAPP_WORKSPACE: ws, CCAPP_PREFIX: "" };
    },
    `
      const wsSub = path.join(CFG.workspace, "sub");
      const realRt = path.join(wsSub, "real-runtime");
      assert.equal(holdsPrivate(CFG.workspace, { workspace: false }), true);
      assert.equal(zoneOf(CFG.workspace), "private");
      assert.equal(holdsPrivate(wsSub), true);
      const del = await callRoute(routeFiles, "POST", "/api/file/delete?path=" + encodeURIComponent(wsSub));
      assert.equal(del.code, 403, "delete(wsSub) 必须拦截: " + del.body);
      assert.equal(fs.existsSync(realRt), true, "真实 runtime 必须完好无损");
    `,
  );

  // Case C: 软链 CFG.runtime 落在外部公共目录下，禁止将其父目录登记为项目
  runIsolated(
    (tmp) => {
      const appData = path.join(tmp, "appdata");
      const home = path.join(appData, "files", "home");
      const ws = path.join(home, "workspace");
      const pubParent = path.join(tmp, "pub", "a", "b", "proj-parent");
      const realRt = path.join(pubParent, "real-runtime");
      const symRt = path.join(appData, "files", "runtime-link");
      fs.mkdirSync(ws, { recursive: true });
      fs.mkdirSync(realRt, { recursive: true });
      fs.symlinkSync(realRt, symRt);
      return { CCAPP_DATA_DIR: appData, CCAPP_HOME: home, CCAPP_RUNTIME: symRt, CCAPP_WORKSPACE: ws, CCAPP_PREFIX: "" };
    },
    `
      const pubParent = path.join(TMP, "pub", "a", "b", "proj-parent");
      assert.equal(holdsPrivate(pubParent, { workspace: false }), true);
      assert.equal(isProtectedRoot(pubParent), true);
      const addProj = await callRoute(routeProjects, "POST", "/api/projects", { name: "evil", mode: "dir", path: pubParent });
      assert.equal(addProj.code, 403, "建项目必须拦截: " + addProj.body);
    `,
  );
});

// ── Access-CE1 (P1): /api/app/* 严格区分 GET 与 POST 方法，防止 GET/HEAD/OPTIONS 触发特权操作 ──
test("Access-CE1：/api/app/* 拒绝错误的 HTTP 方法并返回 405 + Allow，不调用 privCall", () => {
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(TMP_BASE, "lean-acc-")));
  try {
    const home = path.join(tmp, "home");
    const ws = path.join(tmp, "ws");
    const rt = path.join(tmp, "rt");
    fs.mkdirSync(home, { recursive: true });
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(rt, { recursive: true });
    const script = `
      import assert from "node:assert/strict";
      import http from "node:http";
      import net from "node:net";
      const { CFG } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "config.mjs")).href)});
      const { COOKIE, SESSION, UI_HOST, denyReason } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "access.mjs")).href)});
      const { routeDevside } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "devside.mjs")).href)});
      const { NEXT, sendJson } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "http.mjs")).href)});

      const privCalls = [];
      const privSrv = net.createServer((sock) => {
        let buf = "";
        sock.on("data", (d) => {
          buf += d.toString("utf8");
          if (buf.includes("\\n")) {
            const msg = JSON.parse(buf.trim());
            privCalls.push(msg.op);
            sock.end(JSON.stringify({ ok: true, op: msg.op }));
          }
        });
      });
      await new Promise((ok) => privSrv.listen(process.env.CCAPP_PRIV_SOCK, ok));

      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://127.0.0.1:" + CFG.port);
        const deny = denyReason(req, u);
        if (deny) return sendJson(res, deny, { error: "denied" });
        if ((await routeDevside(req, res, u, u.pathname)) !== NEXT) return;
        return sendJson(res, 404, { error: "not found" });
      });
      await new Promise((ok) => srv.listen(0, UI_HOST, ok));
      const port = srv.address().port;
      const UIH = UI_HOST + ":" + CFG.port;

      const sendRaw = (method, reqPath, body = "") => new Promise((resolve, reject) => {
        const sock = net.connect(port, UI_HOST, () => {
          sock.write(
            method + " " + reqPath + " HTTP/1.1\\r\\n" +
            "Host: " + UIH + "\\r\\n" +
            "Cookie: " + COOKIE + "=" + SESSION + "\\r\\n" +
            "Origin: http://" + UIH + "\\r\\n" +
            "Sec-Fetch-Site: same-origin\\r\\n" +
            (body ? "Content-Type: application/json\\r\\nContent-Length: " + Buffer.byteLength(body) + "\\r\\n" : "") +
            "Connection: close\\r\\n\\r\\n" + body
          );
        });
        let out = "";
        sock.on("data", (d) => (out += d.toString("utf8")));
        sock.on("end", () => resolve(out));
        sock.on("error", reject);
      });

      try {
        const rGetReset = await sendRaw("GET", "/api/app/factory_reset");
        const rHeadRepair = await sendRaw("HEAD", "/api/app/upd_repair");
        const rOptShare = await sendRaw("OPTIONS", "/api/app/share_logs");
        const rPostStatus = await sendRaw("POST", "/api/app/upd_status", "{}");
        assert.match(rGetReset, /^HTTP\\/1\\.1 405 /, rGetReset);
        assert.match(rGetReset, /\\r\\nAllow: POST\\r\\n/i, rGetReset);
        assert.match(rHeadRepair, /^HTTP\\/1\\.1 405 /, rHeadRepair);
        assert.match(rOptShare, /^HTTP\\/1\\.1 405 /, rOptShare);
        assert.match(rPostStatus, /^HTTP\\/1\\.1 405 /, rPostStatus);
        assert.match(rPostStatus, /\\r\\nAllow: GET\\r\\n/i, rPostStatus);
        assert.deepEqual(privCalls, [], "错误方法绝不能触发 privCall");

        // 合法方法照常放行
        const rGetStatus = await sendRaw("GET", "/api/app/upd_status");
        const rPostShare = await sendRaw("POST", "/api/app/share_logs", "{}");
        assert.match(rGetStatus, /^HTTP\\/1\\.1 200 /, rGetStatus);
        assert.match(rPostShare, /^HTTP\\/1\\.1 200 /, rPostShare);
        assert.deepEqual(privCalls, ["upd_status", "share_logs"]);
      } finally {
        await new Promise((ok) => srv.close(ok));
        await new Promise((ok) => privSrv.close(ok));
      }
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: tmp,
      encoding: "utf8",
      input: "a".repeat(64) + "\n",
      env: {
        ...process.env,
        CCAPP_TEST: "1",
        CCAPP_HOME: home,
        CCAPP_WORKSPACE: ws,
        CCAPP_RUNTIME: rt,
        CCAPP_PREFIX: path.join(tmp, "prefix"),
        CCAPP_PRIV_SOCK: "./priv.sock",
        CCAPP_PORT: "19893",
        CCAPP_UI_HOST: "127.0.0.2",
        CCAPP_SPAWN_KEY: "stdin",
      },
    });
    assert.equal(r.status, 0, `Access-CE1 failed:\nSTDOUT: ${r.stdout}\nSTDERR: ${r.stderr}`);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

// ── Bus-CE1..CE6 ──
const { SETTINGS } = await import("../gw/settings-store.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { BOOT, publish, getBusReplay, routeBus } = await import("../gw/bus.mjs");
const { setPermMode, runEmit } = await import("../gw/queue.mjs");
const { routeNative, _resetNativeForTest } = await import("../gw/native.mjs");
  (await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

async function pingCid(cid, n = 1) {
  const u = new URL(`http://127.0.0.1/api/bus/ping?cid=${encodeURIComponent(cid)}&n=${n}`);
  const req = makeMockReq(u.pathname + u.search);
  const res = makeMockRes();
  await routeBus(req, res, u, "/api/bus/ping");
  return JSON.parse(res.raw());
}

test("Bus-CE1：resume=true 不重放全局无作用域 perm_mode，受限轮次不被旧广播覆盖", async () => {
  const prevPerm = SETTINGS.permissionMode;
  const rRestricted = {
    id: "r_unatt_lean_ce1",
    sessionId: "s_unatt_lean",
    text: "nightly job",
    startedAt: Date.now(),
    log: [{ type: "run_start", runId: "r_unatt_lean_ce1", sessionId: "s_unatt_lean", text: "nightly job" }],
    unattended: true,
    permMode: "default",
    setMode(m) { this.permMode = m; },
    ended: false,
    pend: null,
    pendTimer: null,
    perms: null,
  };
  RUNS.set(rRestricted.id, rRestricted);
  try {
    publish({ type: "note", text: "baseline-ce1" });
    const cursorBefore = `${BOOT}.${getBusReplay("").seq}`;

    SETTINGS.permissionMode = "default";
    setPermMode("bypassPermissions", { persist: false });
    // 同时发一条带 sessionId 的局部 perm_mode，确认局部事件仍会正常补发
    publish({ type: "perm_mode", sessionId: "s_other_scoped", mode: "plan" });

    // 1) WebView /api/events?since=...
    const u = new URL(`http://127.0.0.1/api/events?since=${encodeURIComponent(cursorBefore)}`);
    const res = makeMockRes();
    await routeBus(makeMockReq(u.pathname + u.search), res, u, "/api/events");
    await tick(30);
    const frames = res.sseFrames().map((f) => JSON.parse(f.raw));
    res.destroy();

    const hello = frames.find((e) => e.type === "hello");
    assert.equal(hello.resume, true);
    assert.equal(hello.runs.find((r) => r.id === rRestricted.id)?.permMode, "default");
    assert.equal(frames.some((e) => e.type === "perm_mode" && !e.sessionId && !e.runId), false, "全局 perm_mode 不能在 resume catchup 中重放");
    assert.equal(frames.some((e) => e.type === "perm_mode" && e.sessionId === "s_other_scoped"), true, "带作用域的 perm_mode 应照常补发");

    // 2) Android Native getBusReplay
    const nativeReplay = getBusReplay(cursorBefore);
    assert.equal(nativeReplay.resume, true);
    assert.equal(nativeReplay.catchupEvents.some((x) => x.ev.type === "perm_mode" && !x.ev.sessionId && !x.ev.runId), false);
    assert.equal(nativeReplay.catchupEvents.some((x) => x.ev.type === "perm_mode" && x.ev.sessionId === "s_other_scoped"), true);
  } finally {
    SETTINGS.permissionMode = prevPerm;
    RUNS.delete(rRestricted.id);
  }
});

test("Bus-CE2：!resume 背压重放期间 trimRunLogIfNeeded 不产生 data: undefined、不跳帧、不重复尾事件", async () => {
  const bigStr = "A".repeat(1 << 20);
  const run = {
    id: "r_splice_lean_ce2",
    sessionId: "s_splice_lean",
    text: "big",
    startedAt: Date.now(),
    log: [
      { type: "run_start", runId: "r_splice_lean_ce2", sessionId: "s_splice_lean", text: "big" },
      { type: "init", runId: "r_splice_lean_ce2", sessionId: "s_splice_lean" },
    ],
    logBytes: 256,
    ended: false,
    pend: null,
    pendTimer: null,
    perms: null,
  };
  for (let i = 0; i < 15; i++) {
    run.log.push({ type: "tool_result", runId: run.id, id: `t_${i}`, text: bigStr });
    run.logBytes += (1 << 20) * 2 + 64;
  }
  run.log.push({ type: "note", runId: run.id, key: "tail-at-connect", text: "LAST_BEFORE_CONNECT" });
  run.logBytes += 128;
  RUNS.set(run.id, run);
  try {
    const res = makeMockRes({ backpressureAfter: 1 });
    const u = new URL("http://127.0.0.1/api/events");
    await routeBus(makeMockReq("/api/events"), res, u, "/api/events");
    await tick(10);

    // 背压暂停期间触发 trimRunLogIfNeeded
    runEmit(run, { type: "tool_result", id: "t_after_1", text: bigStr });
    runEmit(run, { type: "tool_result", id: "t_after_2", text: bigStr });

    for (let k = 0; k < 50 && !res.destroyed; k++) {
      res.triggerDrain();
      await tick(5);
    }
    const frames = res.sseFrames();
    res.destroy();

    assert.equal(frames.filter((f) => f.raw === "undefined").length, 0, "绝不能输出非法 data: undefined");
    for (const f of frames) assert.doesNotThrow(() => JSON.parse(f.raw), "每帧都必须是合法 JSON");
    assert.equal(frames.some((f) => f.raw.includes('"id":"t_0"')), true, "连接前的 t_0 不应被跳过");
    assert.equal(frames.filter((f) => f.raw.includes("LAST_BEFORE_CONNECT")).length, 1, "连接前尾事件不能重复");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
  }
});

test("Bus-CE3 + Bus-CE6：drainClientQueue 计入在途字节不破 LIVE_MAX，/api/bus/ping 准确汇报队列与断开状态", async () => {
  const LIVE_MAX = 8 << 20;
  const res = makeMockRes({ backpressureAfter: Infinity });
  const u = new URL("http://127.0.0.1/api/events");
  await routeBus(makeMockReq("/api/events"), res, u, "/api/events");
  await tick(30);
  const cid = JSON.parse(res.sseFrames().find((f) => f.raw.includes('"type":"hello"')).raw).cid;

  // 切入背压模式
  res.write = (chunk) => {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk));
    res.writableLength += buf.length;
    return false;
  };

  publish({ type: "ce3_trigger", x: 1 });
  const mb1 = "m".repeat(1 << 20);
  for (let i = 0; i < 6; i++) publish({ type: "ce3_batch1", i, pad: mb1 });

  // 触发 1 次 drain：drainClientQueue 移出 6MB 进本地数组并写出第 1 条后挂起，剩余 ~5MB 仍在途
  res.triggerDrain();
  await tick(20);
  const pingMid = await pingCid(cid, 2);
  assert.equal(pingMid.attached, true);
  assert.ok(pingMid.queued >= 4 * (1 << 20), `ping 必须计入在途字节，实际 queued=${pingMid.queued}`);

  // 再压入 4MB -> 总计 ~9MB > LIVE_MAX(8MB)，必须触发断开
  for (let i = 0; i < 4; i++) publish({ type: "ce3_batch2", i, pad: mb1 });
  assert.equal(res.destroyed, true, "在途字节 + 待写队列超过 LIVE_MAX 时必须断开客户端");
  const pingAfter = await pingCid(cid, 3);
  assert.equal(pingAfter.attached, false);

  // Bus-CE6：writableLength 已超限时，ping 调 busWrite 销毁连接后当次即返回 attached: false
  const res2 = makeMockRes({ backpressureAfter: Infinity });
  await routeBus(makeMockReq("/api/events"), res2, u, "/api/events");
  await tick(30);
  const cid2 = JSON.parse(res2.sseFrames().find((f) => f.raw.includes('"type":"hello"')).raw).cid;
  res2.writableLength = LIVE_MAX + 1;
  const pingKill = await pingCid(cid2, 9);
  assert.equal(res2.destroyed, true);
  assert.equal(pingKill.attached, false, "busWrite 刚销毁连接时，当次 ping 不应谎报 attached: true");
});

test("Bus-CE4：native cid 与 WebView cid 命名空间严格不相交（第 1 个 native 与第 829 个 web 不冲突）", () => {
  const script = `
    import assert from "node:assert/strict";
    import { EventEmitter } from "node:events";
    const { bindBusQueuePort, registerNativeClient, routeBus } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "bus.mjs")).href)});
    bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });
    function mkRes() {
      const ee = new EventEmitter();
      const chunks = [];
      return Object.assign(ee, {
        destroyed: false, writableEnded: false, writableLength: 0,
        socket: { setNoDelay() {} }, writeHead() {}, setHeader() {},
        write(c) { chunks.push(Buffer.isBuffer(c) ? c.toString("utf8") : String(c)); return true; },
        end(c) { if (c) this.write(c); this.writableEnded = true; ee.emit("close"); },
        destroy() { this.destroyed = true; ee.emit("close"); },
        raw() { return chunks.join(""); },
      });
    }
    const mkReq = (p) => Object.assign(new EventEmitter(), { method: "GET", url: p, headers: {} });
    async function ping(cid) {
      const u = new URL("http://127.0.0.1/api/bus/ping?cid=" + encodeURIComponent(cid) + "&n=1");
      const r = mkRes();
      await routeBus(mkReq(u.pathname + u.search), r, u, "/api/bus/ping");
      return JSON.parse(r.raw());
    }
    const nativeRes = mkRes();
    const nativeCid = registerNativeClient(nativeRes);
    let web829Cid = null, web829Res = null;
    for (let i = 2; i <= 829; i++) {
      const wRes = mkRes();
      const u = new URL("http://127.0.0.1/api/events");
      await routeBus(mkReq("/api/events"), wRes, u, "/api/events");
      if (i === 829) {
        await new Promise((r) => setTimeout(r, 15));
        web829Cid = (/"cid":"([^"]+)"/.exec(wRes.raw()) || [])[1];
        web829Res = wRes;
      } else {
        wRes.destroy();
      }
    }
    assert.notEqual(nativeCid, web829Cid, "nativeCid 与 web829Cid 绝不能碰撞");
    const p1 = await ping(nativeCid);
    assert.equal(p1.attached, true);
    assert.equal(nativeRes.raw().includes("pong"), true, "pong 必须送达 native 而非被 web 劫持");
    assert.equal(web829Res.raw().includes("pong"), false);
    web829Res.destroy();
    const p2 = await ping(nativeCid);
    assert.equal(p2.attached, true, "关闭 web829 不得注销 nativeCid");
    nativeRes.destroy();
  `;
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
    encoding: "utf8",
    env: { ...process.env, CCAPP_TEST: "1" },
  });
  assert.equal(r.status, 0, `Bus-CE4 failed:\nSTDOUT: ${r.stdout}\nSTDERR: ${r.stderr}`);
});

test("Bus-CE5：原生事件流重放 >8MB 中文焦点会话走背压让步与 REPLAY_MAX，不被 8MB LIVE_MAX 强杀", async () => {
  _resetNativeForTest();
  const id = "r_native_lean_ce5", sid = "s_one_lean_ce5";
  const log = [{ type: "run_start", runId: id, sessionId: sid, text: "explain" }];
  const cnPara = "中".repeat(200 * 1024);
  for (let i = 0; i < 15; i++) {
    log.push({ type: "delta", runId: id, sessionId: sid, text: cnPara + "\n\n" });
    log.push({ type: "tool_use", runId: id, sessionId: sid, id: `t_${i}`, name: "Read", input: { file_path: "/a" } });
    log.push({ type: "tool_result", runId: id, sessionId: sid, id: `t_${i}`, ok: true, text: "ok" });
  }
  const r1 = { id, sessionId: sid, text: "explain", startedAt: Date.now(), log, ended: false, pend: null, pendTimer: null, perms: null };
  RUNS.set(r1.id, r1);
  try {
    const nativeRes = makeMockRes({ backpressureAfter: 16 * 1024, autoDrain: true });
    const req = Object.assign(Readable.from([]), {
      method: "GET",
      url: `/api/native/events?focus=${sid}`,
      headers: {},
    });
    await routeNative(req, nativeRes, new URL(`http://127.0.0.1/api/native/events?focus=${sid}`), "/api/native/events");
    // 等待异步 writePaced 重放结束并送出 sync 帧
    for (let i = 0; i < 100 && !nativeRes.raw().includes('"type":"sync"'); i++) await tick(15);
    assert.equal(nativeRes.destroyed, false, "单焦点 >8MB 重放不应被 LIVE_MAX 强杀");
    assert.equal(nativeRes.raw().includes('"type":"hello"'), true);
    assert.equal(nativeRes.raw().includes('"type":"sync"'), true, "应完整送达 sync 帧");
    nativeRes.destroy();
  } finally {
    RUNS.delete(r1.id);
    _resetNativeForTest();
  }
});
