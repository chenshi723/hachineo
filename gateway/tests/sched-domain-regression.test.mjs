// Sched domain regression suite (R-151 template, following providers-domain-regression.test.mjs).
//
// Migrated legacy wave suites (18/18 tests preserved, zero assertion loss):
//   - a0610-b2-sched-startup.test.mjs  (1 test: recompute future nextAt in current timezone at startup)
//   - a0610-b2-sched.test.mjs          (12 tests: cron/clean/nextAt/once/budget/hooks/sids/monthly/save-fail)
//   - a0610-j2-sched-alarm.test.mjs    (1 test: Doze-delayed alarm with planned fire time vs missed)
//   - a0610-j2-sched-next.test.mjs     (1 test: ccapp-sched-next write failure retries on next tick)
//   - fix-f-567-sched.test.mjs         (3 tests: F-5 partial PATCH, F-6 WAITING skip record, F-7 retry persist)
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import crypto from "node:crypto";
import { spawnSync } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { runGwScenario } from "./fixtures/tmp-env.mjs";
import { serveRoutes } from "./fixtures/http-mock.mjs";
bindAgyEnginePorts();

const { PROJECTS } = await import("../gw/projects.mjs");
const { _schedForTest: S, parseCron, nextAt, routeSched } = await import("../gw/sched.mjs");
const { QUEUE, END_HOOKS } = await import("../gw/queue.mjs");
const { RUNS, maxParallel } = await import("../gw/runs.mjs");
const { NAMES } = await import("../gw/sessions.mjs");
const { inTrash } = await import("../gw/sessionops.mjs");

const SCHED_FILE = path.join(CFG.home, "ccapp-sched.json");
const NEXT_FILE = path.join(CFG.home, "ccapp-sched-next");

const srv = await serveRoutes(routeSched);

const dir = path.join(CFG.workspace, "sched-dom-proj");
fs.mkdirSync(dir, { recursive: true });
PROJECTS.push({ id: "sched-dom-p", name: "sched-dom", path: dir, model: "", effort: "", perm: "", provider: "" });

// 并行槽占满：入队的条目只留在队列里，不会真起 claude
const fake = [];
for (let i = 0; i < maxParallel(); i++) {
  const id = "sched-dom-busy" + i;
  fake.push(id);
  RUNS.set(id, { id, text: "", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "x:" + i });
}

const allow0 = S.DB.allowLogin;
const budget0 = S.DB.dailyBudget;
const spent0 = { ...S.DB.spent };
const taskIds = [];

after(() => {
  for (const id of fake) RUNS.delete(id);
  const pi = PROJECTS.findIndex((p) => p.id === "sched-dom-p");
  if (pi >= 0) PROJECTS.splice(pi, 1);
  S.DB.allowLogin = allow0;
  S.DB.dailyBudget = budget0;
  S.DB.spent = spent0;
  for (const t of [...S.DB.tasks]) {
    if (taskIds.includes(t.id)) S.DB.tasks.splice(S.DB.tasks.indexOf(t), 1);
  }
  fs.rmSync(path.join(CFG.home, ".claude", "projects", "-b2-sched"), { recursive: true, force: true });
});

const dayK = () => {
  const d = new Date();
  return d.getFullYear() + "-" + String(d.getMonth() + 1).padStart(2, "0") + "-" + String(d.getDate()).padStart(2, "0");
};
const monthK = () => {
  const d = new Date();
  return d.getFullYear() + "-" + String(d.getMonth() + 1).padStart(2, "0");
};
let n = 0;
const mk = (over = {}) => {
  const t = {
    id: "sched-dom-" + (++n),
    name: "t" + n,
    prompt: "做事",
    on: true,
    freq: { kind: "once" },
    nextAt: null,
    busy: "run",
    session: "same",
    lastSid: null,
    projectId: "sched-dom-p",
    perm: "read",
    ...over,
  };
  S.DB.tasks.push(t);
  taskIds.push(t.id);
  return t;
};
const drop = (t, it) => {
  if (it && QUEUE.includes(it)) QUEUE.splice(QUEUE.indexOf(it), 1);
  const i = S.DB.tasks.indexOf(t);
  if (i >= 0) S.DB.tasks.splice(i, 1);
};
const lastRun = (id) => S.runlog().filter((r) => r.taskId === id).at(-1);
const hook = (it, sid, f) => {
  for (const h of END_HOOKS) h({ sched: { ...it.sched, taskId: it.sched.taskId }, sessionId: sid, denied: [] }, f);
};

// ── 1. Migrated from a0610-b2-sched-startup.test.mjs (1 test) ──

test("盘上的旧 nextAt（旧时区算的）启动时按当前时区重算（197-5.3）", () => {
  const old = Date.now() + 5 * 3600e3 + 12345; // 不是 09:00:00.000
  const r = runGwScenario({
    "ccapp-sched.json": {
      tasks: [{ id: "b2-start", name: "n", prompt: "p", on: true, freq: { kind: "daily", time: "09:00" }, nextAt: old }],
      dailyBudget: 0, missed: [], sids: [], lastTick: 0, allowLogin: false, spent: {}, monthly: {}, monthlySeeded: true,
    },
  }, `
    const { _schedForTest: S } = await import(GW + "/sched.mjs");
    const t = S.DB.tasks.find((x) => x.id === "b2-start");
    const d = t ? new Date(t.nextAt) : null;
    console.log(JSON.stringify({
      found: !!t,
      nextAt: t?.nextAt ?? null,
      hours: d ? d.getHours() : -1,
      minutes: d ? d.getMinutes() : -1,
    }));
  `);
  assert.equal(r.rc, 0, r.stderr);
  assert.equal(r.json.found, true);
  assert.notEqual(r.json.nextAt, old, "要重算，不能沿用旧值");
  assert.ok(r.json.nextAt > Date.now());
  assert.equal(r.json.hours, 9);
  assert.equal(r.json.minutes, 0);
});

// ── 2. Migrated from a0610-b2-sched.test.mjs (12 tests) ──

test("cron：步长 0 / 非数字、反向范围、越界都报错（中文、带字段）— 199-16-01、200-16-06", () => {
  for (const e of ["*/0 * * * *", "*/x * * * *", "5-3 * * * *", "0 25 * * *", "0 9 32 * *"]) {
    assert.throws(() => parseCron(e), /cron 的/, e);
  }
  assert.equal(parseCron("*/15 * * * *").min.size, 4);
});

test("clean：非法频率字段报错，不再静默丢掉或改值（200-16-04）", () => {
  const bad = [
    [{ kind: "daily", time: "99:99" }, /时间/],
    [{ kind: "weekly", days: [] }, /星期/],
    [{ kind: "weekly", days: [1.5] }, /星期/],
    [{ kind: "monthly", day: 32 }, /每月/],
    [{ kind: "every", hours: 0, from: "08:00", to: "22:00" }, /小时/],
    [{ kind: "every", hours: 2, from: "24:00", to: "22:00" }, /开始时间/],
    [{ kind: "once", date: "" }, /日期/],
    [{ kind: "cron", cron: "" }, /cron/],
  ];
  for (const [freq, re] of bad) assert.throws(() => S.clean({ name: "x", prompt: "y", freq }, {}), re, JSON.stringify(freq));
  const ok = S.clean({ name: "x", prompt: "y", freq: { kind: "monthly", day: "last", time: "09:00" } }, {});
  assert.equal(ok.freq.day, "last");
  assert.deepEqual(S.clean({ name: "x", prompt: "y", freq: { kind: "weekly", days: [7, 1, 1] } }, {}).freq.days, [1, 7]);
});

test("nextAt：once 缺省 09:00、every 缺省 00:00–23:59（与 freqText 对齐）— 200-16-07", () => {
  const base = new Date();
  base.setDate(base.getDate() + 2);
  base.setHours(0, 0, 0, 0);
  const date = base.getFullYear() + "-" + String(base.getMonth() + 1).padStart(2, "0") + "-" + String(base.getDate()).padStart(2, "0");
  const once = nextAt({ freq: { kind: "once", date } }, base.getTime() - 1);
  const d1 = new Date(once);
  assert.equal(d1.getHours(), 9);
  assert.equal(d1.getMinutes(), 0);
  const every = nextAt({ freq: { kind: "every", hours: 2 } }, base.getTime() - 1);
  const d2 = new Date(every);
  assert.equal(d2.getHours(), 0);
  assert.equal(d2.getMinutes(), 0);
});

test("once 暂停过（pausedUntil 留旧值）时间过了也要自动关掉（200-16-05）", () => {
  const t = mk({ freq: { kind: "once", date: "2020-01-01", time: "09:00" }, nextAt: null, pausedUntil: Date.now() - 864e5 });
  S.tick();
  assert.equal(t.on, false);
  assert.equal(t.pausedUntil, 0);
  assert.match(lastRun(t.id)?.msg || "", /只跑一次/);
  drop(t);
});

test("每日预算也管试跑：超了不排队（197-5.10）", async () => {
  const k = dayK(), old = S.DB.spent[k];
  try {
    S.DB.dailyBudget = 1;
    S.DB.spent[k] = 2;
    const t = mk();
    const q0 = QUEUE.length;
    assert.equal(await S.fire(t, { reason: "manual", trial: true }), undefined);
    assert.equal(QUEUE.length, q0, "不该入队");
    drop(t);
  } finally {
    S.DB.dailyBudget = 0;
    if (old == null) delete S.DB.spent[k]; else S.DB.spent[k] = old;
  }
});

test("试跑花的钱进每日日桶（197-5.10）", async () => {
  S.DB.allowLogin = true;
  const k = dayK(), old = S.DB.spent[k];
  try {
    S.DB.spent[k] = 0;
    const t = mk();
    const it = await S.fire(t, { reason: "manual", trial: true });
    assert.ok(it && QUEUE.includes(it));
    hook(it, null, { costRaw: 0.25, finalText: "x" });
    assert.ok(S.costToday() >= 0.25);
    drop(t, it);
  } finally {
    S.DB.allowLogin = false;
    if (old == null) delete S.DB.spent[k]; else S.DB.spent[k] = old;
  }
});

test("定时任务不覆盖用户手动改的会话名（195-A.4）", async () => {
  S.DB.allowLogin = true;
  const t = mk({ session: "new" });
  try {
    const it = await S.fire(t, { reason: "manual" });
    assert.ok(it && it.sched);
    const sid = crypto.randomUUID();
    NAMES[sid] = "用户自己起的名字";
    hook(it, sid, { costRaw: 0, finalText: "答" });
    assert.equal(NAMES[sid], "用户自己起的名字");
    const sid2 = crypto.randomUUID();
    const it2 = await S.fire(t, { reason: "manual" });
    hook(it2, sid2, { costRaw: 0, finalText: "答" });
    assert.ok(NAMES[sid2].startsWith(t.name + " · "), "没改过名的仍按任务名起名");
    drop(t, it);
    drop(t, it2);
  } finally { S.DB.allowLogin = false; }
});

test("saveSession=false 的失败轮次也进回收站（197-2.5）", async () => {
  S.DB.allowLogin = true;
  const sid = crypto.randomUUID(), d = path.join(CFG.home, ".claude", "projects", "-b2-sched");
  fs.mkdirSync(d, { recursive: true });
  fs.writeFileSync(path.join(d, sid + ".jsonl"), JSON.stringify({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: "hi" } }) + "\n");
  const t = mk({ saveSession: false, session: "new" });
  try {
    const it = await S.fire(t, { reason: "manual" });
    hook(it, sid, { costRaw: 0.01, failed: true, finalText: "出错了" });
    assert.equal(inTrash(sid), true, "失败轮次也要回收");
    assert.equal(lastRun(t.id)?.sid, null, "运行记录不指向已回收的会话");
    drop(t, it);
  } finally { S.DB.allowLogin = false; }
});

test("项目目录没了：任务跳过，不静默回落工作区跑（195-K.1）", async () => {
  S.DB.allowLogin = true;
  PROJECTS.push({ id: "b2-gone", name: "gone", path: path.join(CFG.workspace, "definitely-not-here"), model: "", effort: "", perm: "", provider: "" });
  const t = mk({ projectId: "b2-gone" });
  try {
    const q0 = QUEUE.length;
    assert.equal(await S.fire(t, { reason: "manual" }), undefined);
    assert.equal(QUEUE.length, q0);
    assert.match(lastRun(t.id)?.msg || "", /项目目录已经不在了/);
    drop(t);
  } finally {
    S.DB.allowLogin = false;
    const i = PROJECTS.findIndex((p) => p.id === "b2-gone");
    if (i >= 0) PROJECTS.splice(i, 1);
  }
});

test("DB.sids 有上限：超过 2000 条丢最早的（200-6-05）", async () => {
  S.DB.allowLogin = true;
  const old = S.DB.sids;
  S.DB.sids = Array.from({ length: 2000 }, (_, i) => "old-" + i);
  const t = mk();
  try {
    const it = await S.fire(t, { reason: "manual" });
    const sid = crypto.randomUUID();
    hook(it, sid, { costRaw: 0, finalText: "答" });
    assert.equal(S.DB.sids.length, 2000);
    assert.equal(S.DB.sids.at(-1), sid);
    assert.equal(S.DB.sids.includes("old-0"), false);
    drop(t, it);
  } finally { S.DB.sids = old; S.DB.allowLogin = false; }
});

test("月度统计由 addRun 累加，不被 RUNLOG 的 500 条上限截断（197-5.11）", async () => {
  S.DB.allowLogin = true;
  const k = monthK(), beforeCost = S.DB.monthly[k]?.cost || 0, beforeRuns = S.DB.monthly[k]?.runs || 0;
  const t = mk();
  try {
    const it = await S.fire(t, { reason: "manual" });
    hook(it, null, { costRaw: 0.5, finalText: "答" });
    const b = S.DB.monthly[k];
    assert.ok(b);
    assert.ok(b.cost >= beforeCost + 0.5);
    assert.ok(b.runs >= beforeRuns + 1);
    drop(t, it);
  } finally { S.DB.allowLogin = false; }
});

test("保存失败：POST /api/sched 回 500 write_failed，任务不留在内存里（195-N.1）", async () => {
  // 确保文件存在再模拟同名目录写失败
  S.tick();
  const had = fs.existsSync(SCHED_FILE);
  const old = had ? fs.readFileSync(SCHED_FILE) : null;
  fs.rmSync(SCHED_FILE, { recursive: true, force: true });
  fs.mkdirSync(SCHED_FILE);
  try {
    const r = await srv.postJson("/api/sched", { name: "写不进", prompt: "x", freq: { kind: "daily", time: "09:00" } });
    assert.equal(r.status, 500);
    const j = r.json;
    assert.equal(j.ok, false);
    assert.equal(j.error, "write_failed");
    assert.equal(S.DB.tasks.some((t) => t.name === "写不进"), false);
  } finally {
    fs.rmSync(SCHED_FILE, { recursive: true, force: true });
    if (old != null) fs.writeFileSync(SCHED_FILE, old);
  }
});

// ── 3. Migrated from a0610-j2-sched-alarm.test.mjs (1 test) ──

test("闹钟推迟 10 分钟仍按到点执行；不带计划时刻或推迟太久才按错过", () => {
  const task = (id, tNext) => ({ id, name: id, prompt: "x", on: true, nextAt: tNext, missed: "skip", provider: "gone-" + id, freq: { kind: "once" } });
  const lastMsg = () => { const r = S.snapshot().runlog.at(-1); return r ? String(r.msg || "") : ""; };
  const keep = S.snapshot();
  let before = null;
  try { before = fs.readFileSync(SCHED_FILE); } catch { /* may not exist */ }
  const now = Date.now(), at = now - 10 * 60000;
  try {
    S.seed({ tasks: [task("t-a0610-13-04-a", at)], missed: [], pending: [], lastTick: now - 20 * 60000 });
    S.tick();
    assert.match(lastMsg(), /错过/);

    S.seed({ tasks: [task("t-a0610-13-04-b", at)], missed: [], pending: [], lastTick: now - 20 * 60000 });
    S.tick(at);
    assert.match(lastMsg(), /指定的接口/);

    const old = now - 40 * 60000;
    S.seed({ tasks: [task("t-a0610-13-04-c", old)], missed: [], pending: [], lastTick: now - 50 * 60000 });
    S.tick(old);
    assert.match(lastMsg(), /错过/);
  } finally {
    S.reset();
    S.seed(keep);
    if (before != null) fs.writeFileSync(SCHED_FILE, before); else fs.rmSync(SCHED_FILE, { force: true });
    for (const f of ["ccapp-sched-runs.json", "ccapp-sched-next"]) fs.rmSync(path.join(CFG.home, f), { force: true });
  }
});

// ── 4. Migrated from a0610-j2-sched-next.test.mjs (1 test) ──

test("ccapp-sched-next 写失败不记账，下一次 tick 的保存会补写", () => {
  const at = Date.now() + 3600000;
  const keep = S.snapshot();
  let before = null;
  try { before = fs.readFileSync(SCHED_FILE); } catch { /* may not exist */ }
  S.reset();
  S.seed({ tasks: [{ id: "t-a0610-13-11", name: "落盘重试", prompt: "x", on: true, nextAt: at, freq: { kind: "once" } }] });
  fs.rmSync(NEXT_FILE, { recursive: true, force: true });
  fs.mkdirSync(NEXT_FILE);
  try {
    S.tick();
    assert.equal(fs.statSync(NEXT_FILE).isDirectory(), true, "这拍确实没写上");
    fs.rmdirSync(NEXT_FILE);
    S.tick();
    assert.equal(fs.readFileSync(NEXT_FILE, "utf8").trim(), String(at));
  } finally {
    S.reset();
    S.seed(keep);
    if (before != null) fs.writeFileSync(SCHED_FILE, before); else fs.rmSync(SCHED_FILE, { force: true });
    fs.rmSync(NEXT_FILE, { recursive: true, force: true });
  }
});

// ── 5. Migrated from fix-f-567-sched.test.mjs (3 tests) ──

test("F-5 clean 部分 PATCH 只改 kind 时，旧 freq 的 time/days 等字段保留", () => {
  const old = { id: "t1", name: "日报", prompt: "x", on: true, freq: { kind: "daily", time: "15:30" } };
  assert.equal(S.clean({ freq: { kind: "weekly" } }, old).freq.time, "15:30");
  assert.equal(S.clean({ freq: { kind: "daily" } }, old).freq.time, "15:30");
  const oldW = { id: "t2", name: "周报", prompt: "x", on: true, freq: { kind: "weekly", days: [1, 3], time: "08:00" } };
  const p = S.clean({ freq: { kind: "weekly", days: [2] } }, oldW);
  assert.deepEqual(p.freq.days, [2]);
  assert.equal(p.freq.time, "08:00", "只改 days 时 time 应保留");
  assert.equal(S.clean({ freq: { kind: "daily", time: "07:00" } }, old).freq.time, "07:00");
});

test("F-6 WAITING 期间又到点：第二次 tick 留一条 skip 记录，不再静默丢失", () => {
  S.DB.allowLogin = true;
  const t = { id: "fixf-r6", name: "r6任务", prompt: "做事", on: true, freq: { kind: "daily", time: "09:00" }, nextAt: Date.now() - 60000, busy: "queue", session: "new", projectId: null, perm: "ro" };
  S.DB.tasks.push(t);
  try {
    S.tick();
    assert.ok(S.running().some((r) => r.taskId === t.id && r.waiting), "第 1 次 tick 后应在 WAITING");
    t.nextAt = Date.now() - 60000;
    const before = S.runlog().filter((r) => r.taskId === t.id).length;
    S.tick();
    const afterRuns = S.runlog().filter((r) => r.taskId === t.id);
    assert.ok(afterRuns.length > before, "第 2 次到点应留运行记录，实际新增 0");
    assert.equal(afterRuns.at(-1).st, "skip");
  } finally {
    S.DB.allowLogin = false;
    const i = S.DB.tasks.indexOf(t);
    if (i >= 0) S.DB.tasks.splice(i, 1);
    const qi = QUEUE.findIndex((q) => q.sched && q.sched.taskId === t.id);
    if (qi >= 0) QUEUE.splice(qi, 1);
  }
});

test("F-7 失败重试落盘：ccapp-sched.json 里有待执行重试；全新进程导入后 hasRetry 仍为 true", async () => {
  S.DB.allowLogin = true;
  const t = { id: "fixf-r7", name: "r7", prompt: "x", on: true, freq: { kind: "daily", time: "09:00" }, nextAt: Date.now() + 3600e3, session: "new", projectId: null, busy: "run", retry: 1, limitCost: 0, limitMin: 15 };
  S.DB.tasks.push(t);
  try {
    const it = await S.fire(t, { reason: "manual" });
    assert.ok(it && QUEUE.includes(it), "应入队");
    for (const h of END_HOOKS) h({ sched: { ...it.sched, taskId: t.id }, sessionId: null, denied: [] }, { costRaw: 0, finalText: "boom", failed: true });
    assert.equal(S.hasRetry(t.id), true, "失败后内存里应有重试");
    const onDisk = JSON.parse(fs.readFileSync(SCHED_FILE, "utf8"));
    assert.ok(Array.isArray(onDisk.retries) && onDisk.retries.some((r) => r.taskId === t.id), "盘上应有待执行重试，实际：" + JSON.stringify(onDisk.retries));
    const child = spawnSync(process.execPath, ["--input-type=module", "-e",
      `const { _schedForTest: S } = await import(${JSON.stringify(new URL("../gw/sched.mjs", import.meta.url).pathname)}); console.log('HAS_RETRY=' + S.hasRetry('fixf-r7')); process.exit(0);`],
      { encoding: "utf8", env: { ...process.env } });
    assert.match(child.stdout || "", /HAS_RETRY=true/, "重启后新进程应恢复重试，子进程输出：" + JSON.stringify(child));
    const qi = QUEUE.indexOf(it);
    if (qi >= 0) QUEUE.splice(qi, 1);
  } finally {
    S.DB.allowLogin = false;
    S.cancelRetry(t.id);
    const i = S.DB.tasks.indexOf(t);
    if (i >= 0) S.DB.tasks.splice(i, 1);
  }
});
