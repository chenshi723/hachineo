// Queue scheduling, run-flag, permMode, promote, trashed-session cleanup & /api/chat idempotency regression suite (R-151 template).
//
// Migrated legacy wave suites (17/17 tests preserved, zero assertion loss):
//   - a0610-j2-runflag.test.mjs    (3 tests: .run-active live PID protection, retry backoff, own-only clear)
//   - a0610-main-handoff.test.mjs  (2 tests: Chinese/space skill dir delete + queue snapshot sched marker)
//   - a0610-main-permmode.test.mjs (3 tests: setPermMode unknown / safe-mode clamp / write-fail saved:false)
//   - a0610-main-promote.test.mjs  (1 test: promote blocks sched/unattended injection into another run)
//   - a0610-main-queue.test.mjs    (2 tests: trashed session drops queued items + sessionGone on missing vs unreadable)
//   - stab-b-chat-idem.test.mjs    (6 tests: FIND-048/036 /api/chat request-level idempotency & conflict & TTL)
import "../gw/config.mjs";
import "./fixtures/uc-baseline.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { CFG, PATHS } from "../gw/config.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { serveRoutes } from "./fixtures/http-mock.mjs";

bindAgyEnginePorts();

const { SKILLS_DIR, routeExtensions } = await import("../gw/extensions.mjs");
const Q = await import("../gw/queue.mjs");
const { execIntent } = await import("../gw/run.mjs");
const { RUNS, TRASH_HOOKS, maxParallel } = await import("../gw/runs.mjs");
const { SETTINGS } = await import("../gw/settings-store.mjs");

const srv = await serveRoutes(Q.routeQueue, routeExtensions);

// ── 1. Migrated from a0610-j2-runflag.test.mjs (3 tests) ──

const FLAG = path.join(CFG.home, ".run-active");
const waitFor = async (fn, ms = 6000) => {
  const t0 = Date.now();
  for (;;) {
    if (fn()) return true;
    if (Date.now() - t0 > ms) return false;
    await new Promise((r) => setTimeout(r, 50));
  }
};
const flagPid = () => { try { return fs.readFileSync(FLAG, "utf8").trim(); } catch { return null; } };
const sleeper = () => spawn(process.execPath, ["-e", "setTimeout(() => {}, 20000)"], { stdio: "ignore" });
let freshSeq = 0;
const freshRuns = () => import(`../gw/runs.mjs?t=${Date.now()}-${freshSeq++}`);

test("启动时清掉死掉的残留，另一个还活着的网关写的留着", async () => {
  const child = sleeper();
  try {
    await once(child, "spawn");
    fs.writeFileSync(FLAG, String(child.pid));
    await freshRuns();
    assert.equal(flagPid(), String(child.pid), "主人还活着，不能删");
  } finally {
    child.kill();
    await once(child, "exit");
  }
  fs.writeFileSync(FLAG, String(child.pid));
  await freshRuns();
  assert.equal(fs.existsSync(FLAG), false, "残留要清掉");
});

test("标记写不上会重试，障碍去掉后自己写上", async () => {
  const m = await freshRuns();
  fs.rmSync(FLAG, { force: true });
  fs.mkdirSync(FLAG);
  m.runFlag(true);
  await new Promise((r) => setTimeout(r, 300));
  assert.equal(fs.statSync(FLAG).isDirectory(), true, "这会儿确实还没写上");
  fs.rmdirSync(FLAG);
  assert.equal(await waitFor(() => flagPid() === String(process.pid)), true, "退避重试后要写上");
  m.runFlag(false);
  assert.equal(await waitFor(() => !fs.existsSync(FLAG)), true);
});

test("关掉时只删自己的：另一个活网关的标记不碰", async () => {
  const m = await freshRuns();
  const child = sleeper();
  try {
    await once(child, "spawn");
    m.runFlag(true);
    assert.equal(await waitFor(() => flagPid() === String(process.pid)), true);
    fs.writeFileSync(FLAG, String(child.pid));
    m.runFlag(false);
    assert.equal(flagPid(), String(child.pid), "别人的标记不能删");
  } finally {
    child.kill();
    await once(child, "exit");
    fs.rmSync(FLAG, { force: true });
  }
});

// ── 2. Migrated from a0610-main-handoff.test.mjs (2 tests) ──

test("技能：中文 / 带空格的目录名能删；列表里没有的、路径穿越的不删", async () => {
  const name = "我的 技能-" + crypto.randomBytes(3).toString("hex");
  const d = path.join(SKILLS_DIR, name);
  fs.mkdirSync(d, { recursive: true });
  fs.writeFileSync(path.join(d, "SKILL.md"), "---\nname: x\ndescription: y\n---\n");
  const outside = path.join(path.dirname(SKILLS_DIR), "keep-" + crypto.randomBytes(3).toString("hex"));
  fs.mkdirSync(outside, { recursive: true });
  const del = async (dir) => (await srv.postJson("/api/ext/skills/delete", { dir })).json;
  try {
    assert.equal((await del("../" + path.basename(outside))).ok, false);
    assert.ok(fs.existsSync(outside));
    assert.equal((await del("不存在的技能")).ok, false);
    const r = await del(name);
    assert.equal(r.ok, true, JSON.stringify(r));
    assert.ok(!fs.existsSync(d));
  } finally {
    fs.rmSync(d, { recursive: true, force: true });
    fs.rmSync(outside, { recursive: true, force: true });
  }
});

test("队列快照：定时任务条目带 sched，普通消息不带", () => {
  const fake = [];
  while (RUNS.size < maxParallel()) {
    const id = "qsched-busy" + fake.length;
    fake.push(id);
    RUNS.set(id, { id, text: "", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "x:" + id });
  }
  const sid = crypto.randomUUID();
  const a = Q.enqueue({ message: "任务", sessionId: sid, internal: true, sched: { taskId: "t1", name: "x" } });
  const b = Q.enqueue({ message: "普通", sessionId: sid });
  try {
    const q = Q.snapshot().queue;
    const qa = q.find((x) => x.id === a.id), qb = q.find((x) => x.id === b.id);
    assert.ok(qa && qb, "两条都排着");
    assert.equal(qa.sched, true);
    assert.equal(qb.sched, undefined);
  } finally {
    for (const id of fake) { RUNS.delete(id); Q.RUN_LANE.delete(id); }
    for (const it of [a, b]) { const i = Q.QUEUE.indexOf(it); if (i >= 0) Q.QUEUE.splice(i, 1); }
  }
});

// ── 3. Migrated from a0610-main-permmode.test.mjs (3 tests) ──

const SAFE_FILE = path.join(CFG.home, ".ccapp-safe-mode");
const prevPermMode = SETTINGS.permissionMode;
const prevSettingsPath = PATHS.settings;
after(() => {
  fs.rmSync(SAFE_FILE, { force: true });
  PATHS.settings = prevSettingsPath;
  SETTINGS.permissionMode = prevPermMode;
});

test("setPermMode：模式不认识 → false", () => {
  assert.equal(Q.setPermMode("nope"), false);
});

test("setPermMode：安全模式下切「全部放行」→ 回的是实际生效的 default，用户选的照存", () => {
  fs.writeFileSync(SAFE_FILE, "1");
  const r = Q.setPermMode("bypassPermissions");
  assert.deepEqual(r, { mode: "default", saved: true });
  assert.equal(SETTINGS.permissionMode, "bypassPermissions");
  fs.rmSync(SAFE_FILE, { force: true });
  assert.equal(Q.setPermMode("bypassPermissions").mode, "bypassPermissions");
  Q.setPermMode(prevPermMode);
});

test("setPermMode：设置写不进去 → saved:false", () => {
  const dir = fs.mkdtempSync(path.join(CFG.home, "perm-fail-"));
  fs.mkdirSync(path.join(dir, "s.json"));
  PATHS.settings = path.join(dir, "s.json");
  try {
    assert.equal(Q.setPermMode("default").saved, false);
  } finally {
    PATHS.settings = prevSettingsPath;
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ── 4. Migrated from a0610-main-promote.test.mjs (1 test) ──

test("定时任务 / 无人值守条目 ⚡ 插队：不注入别人的轮次，照旧排着", async () => {
  const fake = [];
  let k = 0;
  while (RUNS.size < maxParallel()) {
    const id = "prom-busy" + (++k);
    fake.push(id);
    RUNS.set(id, { id, text: "", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "x:" + id });
  }
  const sid = crypto.randomUUID();
  const intent = execIntent({ sessionId: sid });
  let injected = 0;
  const runId = "prom-run";
  RUNS.set(runId, {
    id: runId, text: "", startedAt: Date.now(), log: [], sessionId: sid, idle: false, ended: false, inputOpen: true,
    lane: "s:" + sid, provider: intent.P.id, exec: { provider: intent.P.id, model: intent.model, effort: intent.effort },
    inject: () => { injected++; return true; }, pendingInject: [],
  });
  Q.RUN_LANE.set(runId, "s:" + sid);
  fake.push(runId);
  try {
    for (const extra of [{ sched: { taskId: "t1", name: "x" } }, { unattended: true }]) {
      const it = Q.enqueue({ message: "任务正文", sessionId: sid, internal: true, ...extra });
      try {
        assert.ok(Q.QUEUE.includes(it));
        const r = await srv.postJson("/api/queue/promote", { id: it.id });
        assert.equal(r.status, 200, JSON.stringify(r.json));
        assert.equal(injected, 0, "不能塞进别人的轮次：" + JSON.stringify(extra));
        assert.ok(Q.QUEUE.includes(it), "仍排着");
      } finally { const i = Q.QUEUE.indexOf(it); if (i >= 0) Q.QUEUE.splice(i, 1); }
    }
    const it = Q.enqueue({ message: "普通插话", sessionId: sid });
    try {
      if (Q.QUEUE.includes(it)) await srv.postJson("/api/queue/promote", { id: it.id });
      assert.equal(injected, 1, "普通消息仍可 ⚡");
    } finally { const i = Q.QUEUE.indexOf(it); if (i >= 0) Q.QUEUE.splice(i, 1); }
  } finally {
    for (const id of fake) { RUNS.delete(id); Q.RUN_LANE.delete(id); }
  }
});

// ── 5. Migrated from a0610-main-queue.test.mjs (2 tests) ──

const Q_SID = "11111111-2222-4333-8444-555555555555";
const Q_SID2 = "11111111-2222-4333-8444-666666666666";
const qPdir = path.join(PATHS.projects, "-qdom-q");
after(() => { Q.QUEUE.length = 0; fs.rmSync(qPdir, { recursive: true, force: true }); });
const qItem = (id, sessionId) => ({ id, message: "排着", sessionId, follow: null, at: 1 });

test("会话进了回收站 → 它排着的消息一起丢掉，别的会话的不动", () => {
  Q.QUEUE.length = 0;
  Q.QUEUE.push({ ...qItem("a", Q_SID), held: true }, { ...qItem("b", Q_SID2), held: true });
  for (const h of TRASH_HOOKS) h(Q_SID);
  assert.deepEqual(Q.QUEUE.map((q) => q.id), ["b"]);
});

test("会话文件不在了 → pump 不拿它去 --resume；会话目录整个读不了时不算删了", () => {
  Q.QUEUE.length = 0;
  fs.mkdirSync(qPdir, { recursive: true });
  Q.QUEUE.push(qItem("c", Q_SID));
  Q.pump();
  assert.deepEqual(Q.QUEUE.map((q) => q.id), [], "已删会话的消息不该被拿去起跑");
  assert.equal(RUNS.has("c"), false);
  const keep = PATHS.projects;
  PATHS.projects = path.join(qPdir, "nope", "x");
  try { assert.equal(Q.sessionGone(Q_SID), false); } finally { PATHS.projects = keep; }
  assert.equal(Q.sessionGone(Q_SID), true);
});

// ── 6. Migrated from stab-b-chat-idem.test.mjs (6 tests) ──

const idemFake = [];
let idemN = 0;
const fillIdem = () => {
  while (RUNS.size < maxParallel()) {
    const id = "stabb-busy" + (++idemN);
    idemFake.push(id);
    RUNS.set(id, { id, text: "", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "x:" + id });
  }
};
after(() => {
  for (const id of idemFake) RUNS.delete(id);
  Q.QUEUE.length = 0;
  Q.IDEM.clear();
});

const chatIdem = async (b) => {
  const r = await srv.postJson("/api/chat", b);
  return { status: r.status, j: r.json };
};
const idemKey = () => "stabb" + crypto.randomUUID().replace(/-/g, "");
const idemMsg = "/model";

test("同一个 idem 重发：只入队一次，第二次返回原来那条 run", async () => {
  fillIdem();
  const k = idemKey(), b0 = Q.QUEUE.length;
  const a = await chatIdem({ message: idemMsg, idem: k });
  assert.equal(a.status, 200);
  const b = await chatIdem({ message: idemMsg, idem: k });
  assert.equal(b.status, 200);
  assert.equal(b.j.id, a.j.id, "重发必须回原 run id");
  assert.equal(b.j.duplicate, true, "要标出这是重复请求");
  assert.equal(Q.QUEUE.length - b0, 1, "只能多一条队列");
  assert.equal(Q.QUEUE.filter((q) => q.id === a.j.id).length, 1);
});

test("新会话首条（follow=null）重发：不会被拆成两个会话的两条队列", async () => {
  fillIdem();
  const k = idemKey(), b0 = Q.QUEUE.length;
  const a = await chatIdem({ message: idemMsg, sessionId: null, follow: null, idem: k });
  const b = await chatIdem({ message: idemMsg, sessionId: null, follow: null, idem: k });
  assert.equal(a.status, 200);
  assert.equal(b.status, 200);
  assert.equal(b.j.id, a.j.id);
  assert.equal(Q.QUEUE.length - b0, 1, "follow=null 的重发不能另起一条车道再排一条");
});

test("同一把键换了正文：409 idem_conflict，不吞掉新消息", async () => {
  fillIdem();
  const k = idemKey();
  const a = await chatIdem({ message: idemMsg, idem: k });
  const b = await chatIdem({ message: "/models", idem: k });
  assert.equal(a.status, 200);
  assert.equal(b.status, 409);
  assert.equal(b.j.error, "idem_conflict");
  assert.equal(Q.QUEUE.filter((q) => q.id === a.j.id).length, 1);
  assert.equal(Q.QUEUE.some((q) => q.message === "/models"), false, "冲突的正文没进队列");
});

test("没有 idem / 键不认识 / 键不同：照旧每次入队（向后兼容）", async () => {
  fillIdem();
  const b0 = Q.QUEUE.length;
  const a1 = await chatIdem({ message: idemMsg });
  const a2 = await chatIdem({ message: idemMsg });
  assert.notEqual(a1.j.id, a2.j.id, "不带键的两次请求保持原行为");
  const bad = await chatIdem({ message: idemMsg, idem: "bad key!! 中文" });
  const bad2 = await chatIdem({ message: idemMsg, idem: "bad key!! 中文" });
  assert.notEqual(bad.j.id, bad2.j.id, "不合法的键当没带");
  const c1 = await chatIdem({ message: idemMsg, idem: idemKey() });
  const c2 = await chatIdem({ message: idemMsg, idem: idemKey() });
  assert.notEqual(c1.j.id, c2.j.id, "不同的键是两条消息");
  assert.equal(Q.QUEUE.length - b0, 6);
});

test("超过时间窗：同一个键重新入队（窗口过期）", async () => {
  fillIdem();
  const k = idemKey();
  const a = await chatIdem({ message: idemMsg, idem: k });
  const rec = Q.IDEM.get(k);
  assert.ok(rec, "第一次请求要登记进窗口");
  rec.at = Date.now() - 10 * 60 * 1000 - 1;
  const b = await chatIdem({ message: idemMsg, idem: k });
  assert.equal(a.status, 200);
  assert.equal(b.status, 200);
  assert.notEqual(b.j.id, a.j.id, "过了窗口就是新的一次发送");
  assert.equal(b.j.duplicate, undefined);
});

test("窗口有上限：清理时不会无限吃内存", () => {
  assert.ok(Q.IDEM.size <= 200, "IDEM 最多留 200 条");
});
