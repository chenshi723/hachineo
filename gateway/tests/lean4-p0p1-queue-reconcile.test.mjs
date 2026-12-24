// Lean 4 形式验证 P0/P1 回归测试（包 3：Queue / Run / Reconcile）
// 覆盖：Queue-CE1、Queue-CE2、Queue-CE4、Queue-CE7a、Reconcile-CE3（及顺手修复的 Queue-CE7b、Reconcile-CE6a/b）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { CFG, PREFIX } from "../gw/config.mjs";

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../gw");
const TMP_BASE = process.env.CCAPP_TMP || os.tmpdir();

const Q = await import("../gw/queue.mjs");
const { RUNS, SESSIONS, maxParallel } = await import("../gw/runs.mjs");
const { execIntent, noteAcpInit } = await import("../gw/run.mjs");
(await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

after(() => {
  Q.QUEUE.length = 0;
  Q.IDEM.clear();
});

// ── Queue-CE1 (P0): follow 链跨车道会话互斥、holdLane 覆盖、以及车道根会话号保留 ──
test("Queue-CE1：follow 链在 lane 根绑定 sessionId，holdLane/pump/runnableQueueCount 绝不放出同会话双并发", () => {
  const SID = "11111111-1111-4111-8111-111111111199";
  const sessDir = path.join(CFG.home, ".claude", "projects", "lean-ce1");
  fs.mkdirSync(sessDir, { recursive: true });
  fs.writeFileSync(path.join(sessDir, SID + ".jsonl"), "{}\n");

  const blockers = [];
  for (let i = 0; i < maxParallel(); i++) {
    const id = "lean-ce1-blk-" + i;
    blockers.push(id);
    RUNS.set(id, { id, text: "", startedAt: 1, lane: "x:" + id, log: [] });
  }
  const createdIds = [];
  try {
    // 1) r1 在新会话车道 n:r1 没拿到 sessionId；q2->r1, q3->q2, q4->q3
    Q.RUN_LANE.set("r1_ce1", "n:r1_ce1");
    const q2 = Q.enqueue({ message: "msg2", sessionId: null, follow: "r1_ce1" });
    const q3 = Q.enqueue({ message: "msg3", sessionId: null, follow: q2.id });
    const q4 = Q.enqueue({ message: "msg4", sessionId: null, follow: q3.id });
    createdIds.push(q2.id, q3.id, q4.id);
    assert.equal(q2.lane, "n:r1_ce1");
    assert.equal(q3.lane, "n:r1_ce1");
    assert.equal(q4.lane, "n:r1_ce1");

    // 显式 sessionId 必须优先于 follow
    const explicit = { id: "q-explicit", sessionId: SID, follow: "r1_ce1" };
    assert.equal(Q.laneOfItem(explicit), "s:" + SID);

    // 2) q2 在 n:r1_ce1 上拿到 SID，noteAcpInit 同时绑定车道根 r1_ce1 -> SID
    Q.QUEUE.splice(Q.QUEUE.indexOf(q2), 1);
    const r2 = { id: q2.id, text: q2.message, lane: q2.lane, sessionId: null, startedAt: 2, log: [] };
    RUNS.set(r2.id, r2);
    Q.RUN_LANE.set(r2.id, r2.lane);
    noteAcpInit(r2, SID, q2);
    RUNS.delete(r2.id);

    assert.equal(Q.RUN_SESSIONS.get("r1_ce1"), SID, "车道根必须记住首次拿到的 sessionId");
    assert.equal(Q.sidForItem(q3), SID);
    assert.equal(Q.sidForItem(q4), SID, "即使 q3 未启动/被撤，q4 也能沿车道根解析到 SID");

    // 移走 q4，测试 s:SID 上有在跑轮次 rLive 时的 holdLane / pump / runnableQueueCount
    Q.QUEUE.splice(Q.QUEUE.indexOf(q4), 1);
    RUNS.delete(blockers.pop());
    RUNS.delete(blockers.pop());
    const rLive = { id: "r-live-ce1", text: "/compact", sessionId: SID, lane: "s:" + SID, startedAt: 3, log: [], ended: false };
    RUNS.set(rLive.id, rLive);
    Q.RUN_LANE.set(rLive.id, rLive.lane);
    SESSIONS.set(SID, { id: SID });

    try {
      // runnableQueueCount 必须识别 q3 被 rLive(s:SID) 阻塞
      assert.equal(Q.runnableQueueCount(), 0, "同会话在跑时 q3 不得计入可立即起跑数");

      // pump 不得在 rLive 仍在跑时并发启动 q3
      Q.pump();
      const sameSidRuns = [...RUNS.values()].filter((r) => r.sessionId === SID);
      assert.equal(sameSidRuns.length, 1, "同一会话绝不允许同时跑两轮");
      assert.ok(Q.QUEUE.includes(q3), "q3 必须继续在队列中等待 rLive 结束");

      // holdLane(rLive) 必须能挂起 n:r1_ce1 车道上同会话的 q3
      Q.holdLane(rLive);
      assert.equal(q3.held, true, "holdLane 必须覆盖跨车道的同会话排队消息");
    } finally {
      RUNS.delete(rLive.id);
      SESSIONS.delete(SID);
    }
  } finally {
    for (const id of blockers) RUNS.delete(id);
    for (const id of createdIds) {
      const idx = Q.QUEUE.findIndex((x) => x.id === id);
      if (idx >= 0) Q.QUEUE.splice(idx, 1);
      RUNS.delete(id);
    }
    Q.RUN_LANE.delete("r1_ce1");
    Q.RUN_SESSIONS.delete("r1_ce1");
    fs.rmSync(sessDir, { recursive: true, force: true });
  }
});

// ── Queue-CE2 (P0): 受限轮次（sched / unattended / auto）拒绝普通用户消息插话与 promote 注入 ──
test("Queue-CE2：sched / unattended / auto 轮次拒绝普通消息 mode=inject 与 /api/queue/promote 注入", async () => {
  const SID = "22222222-2222-4222-8222-222222222299";
  const intent = execIntent({ sessionId: SID });
  const injected = [];
  const schedRun = {
    id: "r-sched-lean-ce2",
    sessionId: SID,
    lane: "s:" + SID,
    text: "scheduled read-only audit",
    startedAt: Date.now(),
    log: [],
    idle: true,
    ended: false,
    sched: { taskId: "task-ce2", key: "k-ce2" },
    unattended: true,
    exec: { provider: intent.P.id, model: intent.model, effort: intent.effort },
    inject: (it) => { injected.push(it.message); return true; },
  };
  RUNS.set(schedRun.id, schedRun);
  Q.RUN_LANE.set(schedRun.id, schedRun.lane);

  const items = [];
  try {
    const normalInject = Q.enqueue({ message: "please edit main.js", sessionId: SID, mode: "inject" });
    items.push(normalInject);
    assert.equal(Boolean(normalInject.injected), false, "普通消息不得注入定时/无人值守轮次");
    assert.equal(injected.length, 0);

    const qItem = Q.enqueue({ message: "promoted interactive msg", sessionId: SID });
    items.push(qItem);
    const req = Object.assign(Readable.from([Buffer.from(JSON.stringify({ id: qItem.id }))]), { method: "POST", headers: {} });
    let status = 0;
    await Q.routeQueue(req, { writeHead(c) { status = c; }, end() {} }, new URL("http://x/api/queue/promote"), "/api/queue/promote");
    assert.equal(status, 200);
    assert.equal(injected.length, 0, "promote 也不得把普通消息注入受限轮次");
    assert.ok(Q.QUEUE.includes(qItem), "未被注入的 promote 消息应留在队首等待");
  } finally {
    RUNS.delete(schedRun.id);
    Q.RUN_LANE.delete(schedRun.id);
    for (const it of items) {
      const i = Q.QUEUE.indexOf(it);
      if (i >= 0) Q.QUEUE.splice(i, 1);
    }
  }
});

// ── Queue-CE4 (P1): phase("boot") 插在 run_start 与 init 之间时，trimRunLogIfNeeded 不得裁掉 init ──
test("Queue-CE4：run_start → phase → init 顺序下超限裁剪保留 run_start、init 与尾事件", () => {
  const run = { id: "r-trim-lean-ce4", sessionId: "s-trim-ce4", log: [], ended: false, pend: null, pendTimer: null };
  try {
    Q.runEmit(run, { type: "run_start", text: "hi" });
    Q.runEmit(run, { type: "phase", phase: "boot" });
    Q.runEmit(run, { type: "init", sessionId: "s-trim-ce4", permissionMode: "default", model: "gemini" });
    const chunk = "X".repeat(60000);
    for (let i = 0; i < 300; i++) {
      Q.runEmit(run, { type: "tool_result", id: "t" + i, content: chunk });
    }
    assert.equal(run.log.some((e) => e.type === "run_start"), true, "run_start 必须保留");
    assert.equal(run.log.some((e) => e.type === "init"), true, "init 必须保留（即使前面有 phase）");
    assert.equal(run.log.at(-1)?.id, "t299", "最后一条事件必须保留");
    assert.ok(run.logBytes <= (32 << 20), "裁剪后 logBytes 必须在 32 MiB 上限内");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
  }
});

// ── Queue-CE7a (P1) & CE7b (P2): /api/chat 幂等键按目标会话/项目/模式隔离，且 IDEM 严格 <= 200 ──
test("Queue-CE7a/7b：同 idem 不同 sessionId/projectId/mode 返回 409 idem_conflict；IDEM.size 恒 <= 200", async () => {
  const blockers = [];
  for (let i = 0; i < maxParallel(); i++) {
    const id = "lean-ce7-blk-" + i;
    blockers.push(id);
    RUNS.set(id, { id, text: "", startedAt: 1, lane: "x:" + id, log: [] });
  }
  const callChat = async (payload) => {
    const req = Object.assign(Readable.from([Buffer.from(JSON.stringify(payload))]), { method: "POST", headers: {} });
    let status = 0, j = null;
    await Q.routeQueue(req, { writeHead(c) { status = c; }, end(d) { j = JSON.parse(d); } }, new URL("http://x/api/chat"), "/api/chat");
    return { status, j };
  };
  try {
    Q.IDEM.clear();
    Q.QUEUE.length = 0;
    const k = "idemkey_lean_ce7_1";
    const a = await callChat({ message: "/model", sessionId: "session-A", idem: k });
    assert.equal(a.status, 200);
    // 同会话重发 -> 200 duplicate
    const dup = await callChat({ message: "/model", sessionId: "session-A", idem: k });
    assert.equal(dup.status, 200);
    assert.equal(dup.j.duplicate, true);
    assert.equal(dup.j.id, a.j.id);
    // 跨会话同正文复用 idem -> 409 idem_conflict
    const b = await callChat({ message: "/model", sessionId: "session-B", idem: k });
    assert.equal(b.status, 409);
    assert.equal(b.j.error, "idem_conflict");
    // 同会话不同 mode -> 409 idem_conflict
    const c = await callChat({ message: "/model", sessionId: "session-A", mode: "inject", idem: k });
    assert.equal(c.status, 409);
    assert.equal(c.j.error, "idem_conflict");

    // CE-7b: 连续插入 205 条不同 idem，IDEM.size 绝不超过 200
    Q.IDEM.clear();
    for (let i = 0; i < 205; i++) {
      Q.QUEUE.length = 0;
      const r = await callChat({ message: "/model", idem: "idemkey_cap_" + String(i).padStart(4, "0") });
      assert.equal(r.status, 200);
      assert.ok(Q.IDEM.size <= 200, `第 ${i + 1} 条后 IDEM.size=${Q.IDEM.size} 超过 200`);
    }
  } finally {
    for (const id of blockers) RUNS.delete(id);
    Q.QUEUE.length = 0;
    Q.IDEM.clear();
  }
});

// ── Reconcile-CE3 (P0) & CE6a/b (P2): 修复期间不复用陈旧单飞扫描、并发 reconcileNow 不互相清空 owned、畸形 samples 不崩 selftest ──
test("Reconcile-CE3/CE6a/CE6b：修复后核对必读修复后磁盘；并发 reconcileNow 隔离 owned；畸形缓存 samples 不崩 selftest", () => {
  const tarBin = spawnSync("sh", ["-c", "command -v tar"], { encoding: "utf8" }).stdout.trim();
  assert.ok(tarBin, "测试环境需要 tar");
  const gzipBin = spawnSync("sh", ["-c", "command -v gzip"], { encoding: "utf8" }).stdout.trim();
  assert.ok(gzipBin, "测试环境需要 gzip");

  const runIsolated = (code, preSetup) => {
    const root = fs.realpathSync(fs.mkdtempSync(path.join(TMP_BASE, "lean-rc-")));
    const home = path.join(root, "home");
    const ws = path.join(root, "ws");
    const prefix = path.join(root, "data/data/ha.chi.neo/files/usr");
    fs.mkdirSync(home, { recursive: true });
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(prefix, { recursive: true });
    if (preSetup) preSetup({ root, home, ws, prefix });
    const script = `
      import assert from "node:assert/strict";
      import crypto from "node:crypto";
      import fs from "node:fs";
      import path from "node:path";
      import { Readable } from "node:stream";
      import { spawnSync } from "node:child_process";
      const GW = ${JSON.stringify(pathToFileURL(GW_DIR + "/").href)};
      const { bindAgyEnginePorts } = await import(GW + "engine-agy-adapter.mjs");
      bindAgyEnginePorts();
      const HOME = ${JSON.stringify(home)};
      const PREFIX = ${JSON.stringify(prefix)};
      const TAR = ${JSON.stringify(tarBin)};
      const GZIP = ${JSON.stringify(gzipBin)};
      ${code}
    `;
    try {
      const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
        cwd: home,
        encoding: "utf8",
        timeout: 20_000,
        env: {
          ...process.env,
          HOME: home,
          CCAPP_HOME: home,
          CCAPP_WORKSPACE: ws,
          CCAPP_RUNTIME: path.join(root, "runtime"),
          CCAPP_PREFIX: prefix,
          CCAPP_TEST: "1",
          CCAPP_TMP: path.join(root, "tmp"),
        },
      });
      assert.equal(r.status, 0, `reconcile subprocess failed:\nSTDOUT: ${r.stdout}\nSTDERR: ${r.stderr}`);
    } finally {
      fs.rmSync(root, { recursive: true, force: true });
    }
  };

  // CE-3: POST /api/reconcile/fix 期间并发 GET /api/reconcile?run=1，修复完成后 GET /api/reconcile 必须看到已修好状态
  runIsolated(`
    const dkDir = path.join(PREFIX, "libexec/devkit");
    const stageDir = path.join(path.dirname(PREFIX), "devkit-stage");
    const id = "mfixce3";
    const modRel = "libexec/devkit/modules/" + id;
    const binRel = "bin/" + id + "-tool";
    fs.mkdirSync(path.join(PREFIX, "bin"), { recursive: true });
    fs.symlinkSync(TAR, path.join(PREFIX, "bin/tar"));
    fs.symlinkSync(GZIP, path.join(PREFIX, "bin/gzip"));

    const src = path.join(HOME, "src-tar");
    const toolContent = "#!/bin/sh\\necho ok\\n";
    const h = crypto.createHash("sha256").update(toolContent).digest("hex");
    fs.mkdirSync(path.join(src, "usr", modRel), { recursive: true });
    fs.mkdirSync(path.join(src, "usr/bin"), { recursive: true });
    fs.writeFileSync(path.join(src, "usr", binRel), toolContent);
    fs.writeFileSync(path.join(src, "usr", modRel, "MANIFEST"), h + " " + Buffer.byteLength(toolContent) + " " + binRel + "\\n");
    fs.writeFileSync(path.join(src, "usr", modRel, "FILES"), binRel + "\\n");
    const gzFile = path.join(src, id + ".tar.gz");
    assert.equal(spawnSync(TAR, ["-czf", gzFile, "-C", src, "usr"]).status, 0);
    const gz = fs.readFileSync(gzFile);
    const sha = crypto.createHash("sha256").update(gz).digest("hex");
    fs.mkdirSync(stageDir, { recursive: true });
    fs.writeFileSync(path.join(stageDir, id + "-" + sha.slice(0, 12) + ".tar.gz"), gz);

    const padRel = "libexec/devkit/modules/mpad";
    fs.mkdirSync(dkDir, { recursive: true });
    fs.mkdirSync(path.join(PREFIX, modRel), { recursive: true });
    fs.mkdirSync(path.join(PREFIX, padRel), { recursive: true });
    fs.mkdirSync(path.join(PREFIX, "share/mpad"), { recursive: true });
    fs.writeFileSync(path.join(PREFIX, "share/mpad/f0"), "ok");
    const padFiles = Array(2000).fill("share/mpad/f0");
    fs.writeFileSync(path.join(PREFIX, ".devkit-ok"), JSON.stringify({ sha256: "dk-ce3", base: "https://example.invalid/" }));
    fs.writeFileSync(path.join(dkDir, "modules.json"), JSON.stringify({
      snapshot: "s1",
      modules: [
        { id: "base", kind: "base", dir: "libexec/devkit/modules/base" },
        { id, kind: "module", dir: modRel, deps: ["base"], installed: 4096, name: { zh: "MFix" }, gz: { file: id + ".tar.gz", bytes: gz.length, sha256: sha } },
        { id: "mpad", kind: "module", dir: padRel, deps: ["base"], installed: 4096, name: { zh: "MPad" } },
      ],
    }));
    fs.writeFileSync(path.join(PREFIX, modRel, ".ok"), "{}\\n");
    fs.writeFileSync(path.join(PREFIX, modRel, "MANIFEST"), "x\\n");
    fs.writeFileSync(path.join(PREFIX, modRel, "FILES"), binRel + "\\n");
    fs.writeFileSync(path.join(PREFIX, padRel, ".ok"), "{}\\n");
    fs.writeFileSync(path.join(PREFIX, padRel, "MANIFEST"), "x\\n");
    fs.writeFileSync(path.join(PREFIX, padRel, "FILES"), padFiles.join("\\n") + "\\n");

    const R = await import(new URL("reconcile.mjs", GW));
    const call = (method, p, body) => new Promise((done, reject) => {
      const req = Object.assign(Readable.from(body ? [Buffer.from(JSON.stringify(body))] : []), { method, headers: {}, url: p });
      const res = { req, statusCode: 0, writeHead(c) { this.statusCode = c; }, end(b) { done({ code: this.statusCode, body: JSON.parse(String(b)) }); } };
      const u = new URL("http://x" + p);
      Promise.resolve(R.routeReconcile(req, res, u, u.pathname)).catch(reject);
    });

    const initR = await call("GET", "/api/reconcile?run=1");
    assert.ok(initR.body.findings.some((f) => f.key === "mod-files:" + id));

    const fixStart = await call("POST", "/api/reconcile/fix", { keys: ["mod-files:" + id] });
    assert.equal(fixStart.body.ok, true);

    // 修复途中外部触发 GET /api/reconcile?run=1，不能启动陈旧扫描污染修复后结果
    let fakeNow = Date.now() + 1000;
    const origNow = Date.now;
    Date.now = () => (fakeNow += 50);
    const concurrentScanP = call("GET", "/api/reconcile?run=1");
    let status;
    for (let i = 0; i < 400; i++) {
      status = (await call("GET", "/api/reconcile/fix")).body;
      if (!status.running) break;
      await new Promise((r) => setTimeout(r, 10));
    }
    await concurrentScanP;
    Date.now = origNow;

    assert.equal(status.running, false);
    assert.equal(status.steps[0].state, "ok");
    assert.equal(fs.existsSync(path.join(PREFIX, binRel)), true);
    const afterFix = (await call("GET", "/api/reconcile")).body;
    assert.equal(afterFix.findings.some((f) => f.key === "mod-files:" + id), false, "修复后核对必须反映修复后的干净磁盘");
  `);

  // CE-6a: 并发 reconcileNow 不互相清空局部 owned
  runIsolated(`
    const infoDir = path.join(PREFIX, "var/lib/dpkg/info");
    fs.mkdirSync(infoDir, { recursive: true });
    fs.mkdirSync(path.join(PREFIX, "bin"), { recursive: true });
    fs.writeFileSync(path.join(PREFIX, ".devkit-ok"), JSON.stringify({ sha256: "dk-ce6a" }));
    const pre = "/data/data/ha.chi.neo/files/usr/";
    fs.symlinkSync("termux-open-not-shipped", path.join(PREFIX, "bin/my-open"));
    fs.mkdirSync(path.join(PREFIX, "share/pad"), { recursive: true });
    const padLines = [];
    for (let i = 0; i < 300; i++) {
      fs.writeFileSync(path.join(PREFIX, "share/pad/p" + i), "x");
      padLines.push(pre + "share/pad/p" + i);
    }
    fs.writeFileSync(path.join(infoDir, "01-pad.list"), padLines.join("\\n") + "\\n");
    fs.writeFileSync(path.join(infoDir, "02-open.list"), pre + "bin/my-open\\n");

    const R = await import(new URL("reconcile.mjs", GW));
    let fakeNow = Date.now() + 1000;
    Date.now = () => (fakeNow += 50);
    const p1 = R.reconcileNow();
    for (let t = 0; t < 3; t++) await new Promise((r) => setImmediate(r));
    const p2 = R.reconcileNow();
    const [res1, res2] = await Promise.all([p1, p2]);
    assert.equal(res1.findings.some((f) => f.key === "list-files"), false);
    assert.equal(res2.findings.some((f) => f.key === "list-files"), false, "并发 reconcileNow 不得误报无归属断链");
  `);

  // CE-6b: 缓存里畸形非数组 samples 不会导致 ?format=selftest 抛 TypeError
  runIsolated(`
    const R = await import(new URL("reconcile.mjs", GW));
    let code = 0, out = "";
    await R.routeReconcile(
      { method: "GET", headers: {} },
      { req: { headers: {} }, writeHead(c) { code = c; }, end(b) { out = String(b); } },
      new URL("http://x/api/reconcile?format=selftest"),
      "/api/reconcile"
    );
    assert.equal(code, 200);
    assert.match(out, /FAIL 状态对账 :: broken/);
  `, ({ home }) => {
    const cacheFile = path.join(home, ".cache/cccodroid/reconcile.json");
    fs.mkdirSync(path.dirname(cacheFile), { recursive: true });
    fs.writeFileSync(cacheFile, JSON.stringify({
      at: 1, ms: 1,
      findings: [{ key: "bad", level: "error", k: "broken", v: null, fix: "", samples: "not-an-array" }],
    }));
  });
});
