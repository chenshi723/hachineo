// R-58 回归：sessions.mjs 同步注入 retireIdle 端口（断 sessions -> queue 动态回边），
// 验证缺接线显式报错、活跃 burst / 忙态拒绝、等待后复核、8 秒上限与并发/批量防重复删除
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";
import { RUNS, retireIdleSession } from "../gw/runs.mjs";
import { ACP_POOL } from "../gw/acp-pool.mjs";
import { onPublish } from "../gw/bus.mjs";
import {
  bindRetireIdlePort,
  findSessionFile,
  idleRetired,
  isRetireIdlePortBound,
  routeSessions,
} from "../gw/sessions.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;
const SERVER_PATH = path.resolve(HERE, "..", "server.mjs");
const TEST_PROJ = path.join(PATHS.projects, "-retire-idle-test");

after(() => {
  bindRetireIdlePort(null);
  fs.rmSync(TEST_PROJ, { recursive: true, force: true });
});

function makeSession(q = "测试问题") {
  const sid = crypto.randomUUID();
  fs.mkdirSync(TEST_PROJ, { recursive: true });
  const uUuid = crypto.randomUUID();
  const aUuid = crypto.randomUUID();
  const lines = [
    { type: "user", sessionId: sid, uuid: uUuid, parentUuid: null, cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "user", content: q } },
    { type: "assistant", sessionId: sid, uuid: aUuid, parentUuid: uUuid, cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "assistant", content: [{ type: "text", text: "回答" }] } },
  ];
  const file = path.join(TEST_PROJ, sid + ".jsonl");
  fs.writeFileSync(file, lines.map((x) => JSON.stringify(x)).join("\n") + "\n");
  return { sid, file, uUuid, aUuid };
}

async function callRoute(method, url, body) {
  const req = Object.assign(Readable.from(body === undefined ? [] : [Buffer.from(JSON.stringify(body))]), { method, headers: {} });
  const u = new URL(url, "http://127.0.0.1");
  let status = 0;
  let raw = "";
  await routeSessions(req, { writeHead(c) { status = c; }, end(b) { raw = String(b || ""); } }, u, u.pathname);
  return { status, body: raw ? JSON.parse(raw) : null };
}

function runIsolated(script) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r58-isolated-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const env = {
    ...runtimeEnv,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_TMP: home,
    TMPDIR: home,
    TZ: "UTC",
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
    CCAPP_PREFIX: path.join(home, "prefix"),
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: home,
      env,
      encoding: "utf8",
      timeout: 15_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return r.stdout.trim();
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("1. 静态与动态图：sessions.mjs 不再导入 queue.mjs，且 server.mjs 同步装配 retireIdle 端口", () => {
  const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "sessions.mjs"), "utf8"));
  const staticSpecs = [...lex.staticImportLines.keys()];
  const dynSpecs = lex.dynamicImports.map((d) => d.specifier || d.expr);
  assert.equal(staticSpecs.some((s) => String(s).includes("queue.mjs")), false, "sessions.mjs 不应静态导入 queue.mjs");
  assert.equal(dynSpecs.some((s) => String(s).includes("queue.mjs")), false, "sessions.mjs 不应动态导入 queue.mjs");
  const serverSrc = fs.readFileSync(SERVER_PATH, "utf8");
  assert.match(serverSrc, /bindRetireIdlePort\(\(live\)\s*=>\s*abortRun\(live,\s*\{\s*hold:\s*false\s*\}\)\)/);
  assert.match(serverSrc, /isRetireIdlePortBound\(\)/);
});

test("2. 缺接线报错与参数校验：独立加载 sessions.mjs 未绑定时，idle 轮触发删除/删消息显式抛 503", async () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    const S = await import(${JSON.stringify(GW_URL + "sessions.mjs")});
    const { RUNS } = await import(${JSON.stringify(GW_URL + "runs.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

    assert.equal(S.isRetireIdlePortBound(), false, "独立加载 sessions.mjs 时 retireIdle 端口必须未装配");
    assert.throws(() => S.bindRetireIdlePort(123), TypeError);
    assert.throws(() => S.bindRetireIdlePort({}), TypeError);

    // 空闲会话无运行轮次时直接放行
    assert.equal(await S.idleRetired("sid-no-run"), true);

    // 存在 idle 轮次且未接线时必须显式报错（503 SESSION_RETIRE_IDLE_UNBOUND），不得静默返回 true 或伪装 409
    RUNS.set("r-idle-unbound", { id: "r-idle-unbound", sessionId: "sid-unbound", idle: true, startedAt: Date.now() });
    await assert.rejects(
      () => S.idleRetired("sid-unbound"),
      (e) => e.code === "SESSION_RETIRE_IDLE_UNBOUND" && e.status === 503,
    );

    // 异步端口返回 Promise 也必须显式拒收
    S.bindRetireIdlePort(async () => true);
    await assert.rejects(
      () => S.idleRetired("sid-unbound"),
      (e) => e.code === "SESSION_RETIRE_IDLE_ASYNC" && e.status === 503,
    );
    RUNS.delete("r-idle-unbound");
    S.bindRetireIdlePort(null);
    console.log("OK");
  `);
  assert.equal(out.split("\n").pop(), "OK");

  // 通过 HTTP 路由 DELETE /api/session/:id 与 POST /api/session/:id/delmsg 验证缺接线均显式拒绝且不删文件
  const s = makeSession("缺接线保护");
  RUNS.set("r-route-unbound", { id: "r-route-unbound", sessionId: s.sid, idle: true, startedAt: Date.now() });
  bindRetireIdlePort(null);
  try {
    await assert.rejects(
      () => callRoute("DELETE", `/api/session/${s.sid}`),
      (e) => e.code === "SESSION_RETIRE_IDLE_UNBOUND" && e.status === 503,
    );
    assert.ok(findSessionFile(s.sid), "缺接线报错后绝不能误删会话文件");
    await assert.rejects(
      () => callRoute("POST", `/api/session/${s.sid}/delmsg`, { which: "bot", userText: "缺接线保护", uuid: s.uUuid }),
      (e) => e.code === "SESSION_RETIRE_IDLE_UNBOUND" && e.status === 503,
    );
  } finally {
    RUNS.delete("r-route-unbound");
  }
});

test("3. 忙态与活跃 ACP idleBurst：非 idle 轮与活跃 burst 均直接拒绝 409，等待后复核拦住新起 burst", async () => {
  const s = makeSession("忙态检测");
  let retireCalls = 0;
  bindRetireIdlePort((live) => {
    retireCalls++;
    setTimeout(() => RUNS.delete(live.id), 15);
    return true;
  });
  try {
    // 3a) 非 idle 正在生成：拒绝 409 且绝不调用 retireIdle
    RUNS.set("r-active", { id: "r-active", sessionId: s.sid, idle: false, startedAt: Date.now() });
    const rActive = await callRoute("DELETE", `/api/session/${s.sid}`);
    assert.equal(rActive.status, 409);
    assert.equal(rActive.body.error, "busy");
    assert.equal(retireCalls, 0);
    assert.ok(findSessionFile(s.sid));
    RUNS.delete("r-active");

    // 3b) 活跃 ACP idleBurst：拒绝 409 且绝不调用 retireIdle
    ACP_POOL.set(s.sid, { idleBurstActive: true });
    RUNS.set("r-idle-with-burst", { id: "r-idle-with-burst", sessionId: s.sid, idle: true, startedAt: Date.now() });
    const rBurst = await callRoute("DELETE", `/api/session/${s.sid}`);
    assert.equal(rBurst.status, 409);
    assert.equal(retireCalls, 0);
    assert.ok(findSessionFile(s.sid));
    ACP_POOL.delete(s.sid);
    RUNS.delete("r-idle-with-burst");

    // 3c) 等待后复核：idle 轮在等待期间退出 RUNS，但同时新起 idleBurst → 复核必须返回 false 并拒删
    let burstNow = false;
    RUNS.set("r-recheck", { id: "r-recheck", sessionId: s.sid, idle: true, startedAt: Date.now() });
    bindRetireIdlePort((live) => {
      retireCalls++;
      setTimeout(() => {
        RUNS.delete(live.id);
        burstNow = true;
      }, 15);
      return true;
    });
    const okRecheck = await retireIdleSession(s.sid, () => burstNow, { timeoutMs: 2000, pollMs: 10 });
    assert.equal(okRecheck, false, "等待退出后若出现新 idleBurst 必须复核拒绝");
    assert.equal(retireCalls, 1);
  } finally {
    RUNS.delete("r-active");
    RUNS.delete("r-idle-with-burst");
    RUNS.delete("r-recheck");
    ACP_POOL.delete(s.sid);
    bindRetireIdlePort(null);
  }
});

test("4. 8 秒上限：即使调用方传入更大超时或轮次不退出，最多等到 8 秒即返回 false", async () => {
  const sid = "sid-timeout-8s";
  RUNS.set("r-stuck", { id: "r-stuck", sessionId: sid, idle: true, startedAt: Date.now() });
  let fakeTime = 1_000_000;
  let ticks = 0;
  bindRetireIdlePort(() => true);
  try {
    // 传入 99999ms 也必须被硬帽压回 8000ms；每次 now() 递增 1000ms，刚好 8 次轮询后退出
    const ok = await retireIdleSession(sid, () => false, {
      timeoutMs: 99_999,
      pollMs: 1,
      now: () => {
        ticks++;
        if (ticks > 1) fakeTime += 1000;
        return fakeTime;
      },
    });
    assert.equal(ok, false);
    assert.equal(fakeTime - 1_000_000, 8000, "必须严格封顶在 8000ms，不能无限等待或突破 8 秒上限");
  } finally {
    RUNS.delete("r-stuck");
    bindRetireIdlePort(null);
  }
});

test("5. 防重复删除：并发 DELETE 单飞退休仅删一次，后续返回 404；批量 trash 对重复 ID 去重", async () => {
  const s = makeSession("并发删除去重");
  const events = [];
  const off = onPublish((ev) => {
    if (ev.type === "sessions_changed" && ev.op === "trash") events.push(ev);
  });
  let retireCalls = 0;
  RUNS.set("r-dup", { id: "r-dup", sessionId: s.sid, idle: true, startedAt: Date.now() });
  bindRetireIdlePort((live) => {
    retireCalls++;
    setTimeout(() => RUNS.delete(live.id), 30);
    return true;
  });
  try {
    const [r1, r2] = await Promise.all([
      callRoute("DELETE", `/api/session/${s.sid}`),
      callRoute("DELETE", `/api/session/${s.sid}`),
    ]);
    assert.equal(retireCalls, 1, "并发 DELETE 同一 idle 会话时只应调用一次 retireIdle");
    const codes = [r1.status, r2.status].sort((a, b) => a - b);
    assert.deepEqual(codes, [200, 404], `并发重复删除必须一成一 404，实际: ${JSON.stringify([r1, r2])}`);
    assert.equal(events.filter((e) => e.ids?.includes(s.sid)).length, 1, "只能发布一次 sessions_changed(trash)");
    assert.equal(findSessionFile(s.sid), null);

    // 顺序再次删除仍返回 404
    const r3 = await callRoute("DELETE", `/api/session/${s.sid}`);
    assert.equal(r3.status, 404);

    // 批量接口传入重复 ID 只删一次、done 仅记一次
    const s2 = makeSession("批量重复 ID");
    const batch = await callRoute("POST", "/api/sessions/trash", { ids: [s2.sid, s2.sid] });
    assert.equal(batch.status, 200);
    assert.deepEqual(batch.body.done, [s2.sid]);
    assert.deepEqual(batch.body.failed, []);
  } finally {
    off();
    RUNS.delete("r-dup");
    bindRetireIdlePort(null);
  }
});
