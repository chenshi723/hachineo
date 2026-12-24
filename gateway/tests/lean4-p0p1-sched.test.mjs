// Lean 4 形式验证 P0/P1 回归测试（包 4：Scheduler）
// 覆盖：Sched-CE1、Sched-CE2、Sched-CE3、Sched-CE4、Sched-CE5、Sched-CE6
import "../gw/config.mjs";
import { test, after, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { CFG } from "../gw/config.mjs";

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../gw");
const { nextAt, routeSched, _schedForTest: S } = await import("../gw/sched.mjs");
const { QUEUE, START_GUARDS, END_HOOKS } = await import("../gw/queue.mjs");
const { RUNS, maxParallel } = await import("../gw/runs.mjs");
(await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

const allow0 = S.DB.allowLogin;
const createdIds = [];

function fillSlots() {
  for (let i = 0; i < maxParallel(); i++) {
    const id = "lean-sched-slot-" + i;
    RUNS.set(id, { id, text: "fill", startedAt: Date.now(), log: [], lane: "fill:" + i });
  }
}

async function callRoute(method, p, body) {
  const req = Object.assign(Readable.from([Buffer.from(JSON.stringify(body))]), { method, headers: {} });
  let code = 0, result = null;
  const res = { writeHead(c) { code = c; }, end(b) { result = JSON.parse(String(b)); } };
  await routeSched(req, res, new URL(p, "http://lean.invalid"), p);
  return { code, result };
}

function startQueued(q) {
  assert.ok(QUEUE.includes(q));
  assert.ok(START_GUARDS.every((g) => g(q) !== false));
  QUEUE.splice(QUEUE.indexOf(q), 1);
  const run = { id: q.id, sched: q.sched, text: q.message, startedAt: Date.now(), log: [], denied: [] };
  RUNS.set(run.id, run);
  return run;
}

function finishRun(run, fields = { costRaw: 0, finalText: "done" }) {
  for (const h of END_HOOKS) h(run, fields);
  RUNS.delete(run.id);
}

beforeEach(() => {
  S.DB.allowLogin = true;
});

afterEach(() => {
  for (const id of [...RUNS.keys()]) if (id.startsWith("lean-sched-")) RUNS.delete(id);
  for (const id of createdIds) {
    S.cancelRetry(id);
    const ti = S.DB.tasks.findIndex((t) => t.id === id);
    if (ti >= 0) S.DB.tasks.splice(ti, 1);
    for (let i = QUEUE.length - 1; i >= 0; i--) if (QUEUE[i].sched?.taskId === id) QUEUE.splice(i, 1);
    for (const [k, r] of [...RUNS.entries()]) if (r.sched?.taskId === id) RUNS.delete(k);
    S.DB.pending = S.DB.pending.filter((o) => o.taskId !== id);
    S.DB.missed = S.DB.missed.filter((m) => m.taskId !== id);
  }
  createdIds.length = 0;
  S.running();
});

after(() => {
  S.DB.allowLogin = allow0;
});

// ── Sched-CE1 (P0): END_HOOKS 不得把尚未被 tick 派发的已到点周期 nextAt 覆盖到未来 ──
test("Sched-CE1：周期任务上一轮收尾时保留已到点的 nextAt，不吞掉即将触发的计划", async () => {
  fillSlots();
  const now = Date.now();
  const dueAt = now - 10_000;
  const task = {
    id: "lean-ce1", name: "daily", prompt: "hi", on: true,
    freq: { kind: "daily", time: "09:00" }, nextAt: dueAt,
    busy: "run", missed: "ask", notify: "none", session: "new",
  };
  S.DB.tasks.push(task);
  createdIds.push(task.id);

  const q = await S.fire(task, { reason: "manual" });
  finishRun(startQueued(q), { costRaw: 0, finalText: "manual ok" });

  assert.equal(task.nextAt, dueAt, "END_HOOKS 不得改写尚未被 tick 处理的已到点 nextAt");
  S.tick();
  const queuedForTask = QUEUE.filter((x) => x.sched?.taskId === task.id);
  assert.equal(queuedForTask.length, 1, "随后 tick 必须正常派发这次到点计划");
  assert.equal(queuedForTask[0].sched.scheduledAt, dueAt);
});

// ── Sched-CE2 (P0): 手动跑或运行中改期到未来的 once 任务，收尾时不自动关停也不清空 nextAt ──
test("Sched-CE2：未来 once 手动跑 & 运行中 PATCH 改期到未来，收尾均保持开启与计划时刻", async () => {
  fillSlots();

  // Case 2a: 未来 once 手动「立刻跑一次」
  const r1 = await callRoute("POST", "/api/sched", {
    name: "once-future", prompt: "hi", freq: { kind: "once", date: "2099-06-15", time: "09:00" }, busy: "run", notify: "none",
  });
  assert.equal(r1.code, 200);
  const t1 = S.DB.tasks.find((x) => x.id === r1.result.task.id);
  createdIds.push(t1.id);
  const origNext1 = t1.nextAt;
  assert.ok(t1.on === true && origNext1 > Date.now());
  finishRun(startQueued(await S.fire(t1, { reason: "manual" })));
  assert.equal(t1.on, true, "手动跑未来的 once 任务后仍应保持启用");
  assert.equal(t1.nextAt, origNext1, "未来的 once 计划时刻不得被抹掉");

  // Case 2b: 运行中 PATCH 改期到新未来日期的 once 任务
  const r2 = await callRoute("POST", "/api/sched", {
    name: "once-resched", prompt: "hi", freq: { kind: "once", date: "2099-01-01", time: "09:00" }, busy: "run", notify: "none",
  });
  const t2 = S.DB.tasks.find((x) => x.id === r2.result.task.id);
  createdIds.push(t2.id);
  const run2 = startQueued(await S.fire(t2, { reason: "due" }));
  const patchRes = await callRoute("PATCH", "/api/sched/" + t2.id, {
    on: true, freq: { kind: "once", date: "2099-12-31", time: "10:00" },
  });
  assert.equal(patchRes.code, 200);
  const newNext2 = t2.nextAt;
  assert.ok(newNext2 > Date.now());
  finishRun(run2);
  assert.equal(t2.on, true, "运行期间已改期到未来的 once 任务，旧轮结束时不得关停");
  assert.equal(t2.nextAt, newNext2, "改期后的未来 nextAt 必须保留");

  // 对照：普通已到点（nextAt=null）的 due once 收尾仍正常自动关闭
  const t3 = {
    id: "lean-ce2-ctrl", name: "once-ctrl", prompt: "hi", on: true,
    freq: { kind: "once", date: "2020-01-01", time: "09:00" }, nextAt: null,
    busy: "run", notify: "none", session: "new",
  };
  S.DB.tasks.push(t3);
  createdIds.push(t3.id);
  finishRun(startQueued(await S.fire(t3, { reason: "due" })));
  assert.equal(t3.on, false, "普通已到点 once 收尾仍应自动关闭");
});

// ── Sched-CE3 (P0): 同任务已在 RUNS 运行时，tick 再次到点不得并发启动第二轮，应推进 nextAt 并记 skip ──
test("Sched-CE3：同任务已在 RUNS 运行时再次到点，不并发叠跑第二轮并记录 skip", async () => {
  const task = {
    id: "lean-ce3", name: "every1m", prompt: "hi", on: true,
    freq: { kind: "cron", cron: "* * * * *" }, nextAt: Date.now() - 1000,
    busy: "queue", missed: "run", notify: "none", session: "new",
    until: { kind: "count", count: 1 }, runsDone: 0,
  };
  S.DB.tasks.push(task);
  createdIds.push(task.id);

  // 用守卫拦截 startRun 避免拉起真实子进程，同时把第 1 轮放进 RUNS 模拟正在运行（仅占 1/3 并行槽）
  const guard = (q) => {
    if (q.sched?.taskId === task.id) {
      RUNS.set(q.id, { id: q.id, sched: q.sched, text: q.message, startedAt: Date.now(), log: [], denied: [], lane: "n:" + q.id });
      return false;
    }
    return true;
  };
  START_GUARDS.push(guard);
  try {
    S.tick();
    await new Promise((r) => setImmediate(r));
    assert.equal([...RUNS.values()].filter((r) => r.sched?.taskId === task.id).length, 1, "第 1 轮应在 RUNS 中");

    // 下一分钟再次到点，而第 1 轮仍在 RUNS 中
    const due2 = Date.now() - 1000;
    task.nextAt = due2;
    const skipsBefore = S.runlog().filter((r) => r.taskId === task.id && r.st === "skip").length;
    S.tick();
    await new Promise((r) => setImmediate(r));

    const active = [...RUNS.values()].filter((r) => r.sched?.taskId === task.id);
    assert.equal(active.length, 1, "绝不能为同一任务并发启动第二轮");
    assert.ok(task.nextAt > Date.now(), "nextAt 必须已推进到未来");
    const skipsAfter = S.runlog().filter((r) => r.taskId === task.id && r.st === "skip");
    assert.equal(skipsAfter.length, skipsBefore + 1, "应记录 1 条 skip 运行记录");
    assert.equal(skipsAfter.at(-1).scheduledAt, due2);
  } finally {
    const gi = START_GUARDS.indexOf(guard);
    if (gi >= 0) START_GUARDS.splice(gi, 1);
  }
});

// ── Sched-CE4 (P1): 暂停后切到 mode="skip" 时，先按新 pausedUntil 刷新 nextAt 再绑定 skipAt ──
test("Sched-CE4：从 pause(1w) 切到 pause(skip)，skipAt 精确绑定到刷新后的下一次计划并真正跳过", async () => {
  fillSlots();
  const cr = await callRoute("POST", "/api/sched", {
    name: "daily-pause", prompt: "hi", freq: { kind: "daily", time: "09:00" }, busy: "run", notify: "none",
  });
  const t = S.DB.tasks.find((x) => x.id === cr.result.task.id);
  createdIds.push(t.id);

  await callRoute("POST", "/api/sched/" + t.id + "/pause", { mode: "1w" });
  const pausedNextAt = t.nextAt;
  assert.ok(t.pausedUntil > Date.now());

  await callRoute("POST", "/api/sched/" + t.id + "/pause", { mode: "skip" });
  assert.equal(t.pausedUntil, 0);
  assert.equal(t.skipNext, true);
  assert.ok(t.nextAt < pausedNextAt, "取消 1w 暂停后 nextAt 应回到明天而非一周后");
  assert.equal(t.skipAt, t.nextAt, "skipAt 必须精确绑定到刷新后的下一次计划");

  const dueOcc = { taskId: t.id, at: t.nextAt };
  S.DB.pending.push(dueOcc);
  const queued = await S.fire(t, { reason: "due", occurrence: dueOcc });
  assert.equal(queued, undefined, "紧接着的下一次计划必须被跳过而非执行");
  assert.equal(t.skipNext, false, "跳过标记必须已被消费");
});

// ── Sched-CE5 (P1): cron 搜索上限覆盖闰年+DST 回拨及 2 月 29 日闰日（含 8 年世纪边界） ──
test("Sched-CE5：cron 跨闰年+夏令时回拨与 2 月 29 日闰日均正常算出下次时刻，非法日期仍快速返回 null", () => {
  const schedUrl = pathToFileURL(path.join(GW_DIR, "sched.mjs")).href;

  // 1) America/New_York 跨闰年 2028 + 秋季回拨的年度 cron
  const ny = spawnSync(process.execPath, ["--input-type=module", "-e", `
    import assert from "node:assert/strict";
    const { nextAt } = await import(${JSON.stringify(schedUrl)});
    const fromNY = new Date(2027, 10, 5, 9, 0, 0, 0).getTime();
    const nxt = nextAt({ freq: { kind: "cron", cron: "0 9 5 11 *" } }, fromNY);
    assert.ok(nxt != null && nxt > fromNY, "2027-11-05 -> 2028-11-05 不得返回 null");
    const d = new Date(nxt);
    assert.equal(d.getFullYear(), 2028);
    assert.equal(d.getMonth(), 10);
    assert.equal(d.getDate(), 5);
    assert.equal(d.getHours(), 9);
    assert.equal(d.getMinutes(), 0);
  `], { encoding: "utf8", env: { ...process.env, CCAPP_TEST: "1", TZ: "America/New_York" } });
  assert.equal(ny.status, 0, `NY DST cron failed:\n${ny.stderr}`);

  // 2) UTC 2 月 29 日闰日（4 年周期 + 2096 -> 2104 的 8 年世纪非闰年周期）+ 不可能日期快速返回 null
  const utc = spawnSync(process.execPath, ["--input-type=module", "-e", `
    import assert from "node:assert/strict";
    const { nextAt } = await import(${JSON.stringify(schedUrl)});
    const n2028 = nextAt({ freq: { kind: "cron", cron: "0 9 29 2 *" } }, Date.UTC(2024, 1, 29, 9, 0, 0, 0));
    assert.equal(n2028, Date.UTC(2028, 1, 29, 9, 0, 0, 0));
    const n2104 = nextAt({ freq: { kind: "cron", cron: "0 9 29 2 *" } }, Date.UTC(2096, 1, 29, 9, 0, 0, 0));
    assert.equal(n2104, Date.UTC(2104, 1, 29, 9, 0, 0, 0));
    const t0 = Date.now();
    assert.equal(nextAt({ freq: { kind: "cron", cron: "0 9 31 2 *" } }, Date.UTC(2026, 0, 1, 0, 0, 0, 0)), null);
    assert.ok(Date.now() - t0 < 500, "不可能的 cron 仍应快速返回 null");
  `], { encoding: "utf8", env: { ...process.env, CCAPP_TEST: "1", TZ: "UTC" } });
  assert.equal(utc.status, 0, `UTC leap cron failed:\n${utc.stderr}`);
});

// ── Sched-CE6 (P1): pushNext() 计入 DB.retries，确保 once/count 失败自动关停后系统闹钟仍覆盖重试时刻 ──
test("Sched-CE6：once 失败自动关停并持久化重试时，ccapp-sched-next 写入重试时刻而非 0", async () => {
  fillSlots();
  const keepTasks = S.DB.tasks;
  const keepRetries = S.DB.retries;
  const t = {
    id: "lean-ce6", name: "once-retry", prompt: "hi", on: true,
    freq: { kind: "once", date: "2026-01-01", time: "09:00" },
    nextAt: null, busy: "run", retry: 2, notify: "none", session: "new",
  };
  S.DB.tasks = [t];
  S.DB.retries = [];
  try {
    const q = await S.fire(t, { reason: "due" });
    finishRun(startQueued(q), { costRaw: 0, failed: true, finalText: "network error" });
    assert.equal(t.on, false, "once 已自动关停");
    assert.equal(S.hasRetry(t.id), true, "应已排入重试");
    const retryAt = S.DB.retries.find((r) => r.taskId === t.id)?.at;
    assert.ok(retryAt > Date.now());
    const nextFile = fs.readFileSync(path.join(CFG.home, "ccapp-sched-next"), "utf8").trim();
    assert.equal(nextFile, String(retryAt), "系统闹钟文件必须包含持久化重试的唤醒时刻，不得写 0");

    // 加入一个更晚的周期任务：闹钟仍应取更早的 retryAt
    const later = { id: "lean-ce6-later", name: "later", prompt: "x", on: true, freq: { kind: "daily", time: "09:00" }, nextAt: retryAt + 3600_000 };
    S.DB.tasks.push(later);
    S.tick();
    assert.equal(fs.readFileSync(path.join(CFG.home, "ccapp-sched-next"), "utf8").trim(), String(retryAt));
  } finally {
    S.cancelRetry(t.id);
    S.DB.tasks = keepTasks;
    S.DB.retries = keepRetries;
  }
});
