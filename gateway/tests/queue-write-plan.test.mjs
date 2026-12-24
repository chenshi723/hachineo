// R-75 回归：显式化 queue.mjs 与 sched.mjs 的写序决策与回滚判定（queue-plan.mjs / sched-plan.mjs），
// 对照 formal/QueueReconcile.lean 历史/现行语义，覆盖非空/清空、clear/dismiss 及故障点 ACK/重启回归。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";
import {
  QUEUE_PERSIST_MODELS,
  buildRunMarkPayload,
  normalizeInterruptedList,
  planClearInterrupted,
  planDismissInterrupted,
  planPersistInterrupted,
  planRecoverInterrupted,
  planRunMarkWrite,
  planSaveRunMark,
  resolveClearInterruptedOutcome,
  resolveDismissOutcome,
  resolveEnqueueDurableOutcome,
  resolveEnqueueHandoffOutcome,
} from "../gw/queue-plan.mjs";
import {
  computeNextAlarmAt,
  planOccurrenceSettle,
  planSchedDelete,
  planSchedMissed,
  planSchedPatch,
  planSchedPause,
  resolveOccurrenceCommitOutcome,
  resolveSchedWriteOutcome,
  schedShape,
} from "../gw/sched-plan.mjs";
import { AT, DB, INTR, MARK, NOW, fixture } from "./queue-sched-fixture.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");

test("1. 分层边界：queue-plan.mjs 与 sched-plan.mjs 为纯零依赖叶模块且无模块级 IO", () => {
  for (const name of ["queue-plan.mjs", "sched-plan.mjs"]) {
    const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, name), "utf8"));
    assert.equal(lex.staticImportLines.size, 0, `${name} 必须为零导入纯决策模块`);
    assert.equal(lex.dynamicImports.length, 0, `${name} 不得包含动态 import()`);
  }
  const qLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "queue.mjs"), "utf8"));
  assert.equal(qLex.staticImportLines.has("./queue-plan.mjs"), true);
  const sLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "sched.mjs"), "utf8"));
  assert.equal(sLex.staticImportLines.has("./sched-plan.mjs"), true);
  assert.deepEqual(fs.readdirSync(GW_DIR).filter((n) => n.endsWith(".md")), []);
});

test("2. 对照 QueueReconcile.lean：显式双写序（非空先 INTR、清空先 MARK）覆盖全故障点矩阵", () => {
  const r1 = { id: "r1", sessionId: "S1", text: "first" };
  const r2 = { id: "r2", sessionId: "S2", text: "second" };
  const prev = [r1, r2];
  const nonEmptyNext = [r2];
  const emptyNext = [];

  // (a) 非空 + 有权威 RUN_MARK 快照：先写 INTR 再同步 MARK（与 Lean CE-5 旧版 MARK 在前相反，杜绝 INTR 失败污染 MARK）
  const pNonEmpty = planPersistInterrupted({ next: nonEmptyNext, prevSaved: prev, markedInterrupted: prev });
  assert.equal(pNonEmpty.model, QUEUE_PERSIST_MODELS.CURRENT_DUAL_ORDER);
  assert.equal(pNonEmpty.mode, "non_empty");
  assert.equal(pNonEmpty.needMark, true);
  assert.deepEqual(pNonEmpty.writes, [
    { target: "intr", op: "write" },
    { target: "mark", op: "write" },
  ]);
  // 故障点 1：INTR 写失败 -> 不碰 MARK、保留 prevSaved、触发告警
  const fIntr = pNonEmpty.resolveOutcome({ intrOk: false, markOk: true });
  assert.deepEqual(fIntr, {
    ok: false, failedAt: "intr", warn: true, nextSaved: prev, intrAttempted: true, markAttempted: false,
  });
  // 故障点 2：INTR 成功、MARK 失败 -> nextSaved 置 null 待续写、不重复告警
  const fMark = pNonEmpty.resolveOutcome({ intrOk: true, markOk: false });
  assert.deepEqual(fMark, {
    ok: false, failedAt: "mark", warn: false, nextSaved: null, intrAttempted: true, markAttempted: true,
  });
  // 双成功
  const okBoth = pNonEmpty.resolveOutcome({ intrOk: true, markOk: true });
  assert.deepEqual(okBoth, {
    ok: true, failedAt: null, warn: false, nextSaved: nonEmptyNext, intrAttempted: true, markAttempted: true,
  });

  // (b) 清空 + 有权威 RUN_MARK 快照：先写 MARK 再删 INTR（防止两步间崩溃由旧 MARK 复活已清卡片）
  const pClear = planPersistInterrupted({ next: emptyNext, prevSaved: prev, markedInterrupted: prev });
  assert.equal(pClear.mode, "clear");
  assert.equal(pClear.needMark, true);
  assert.deepEqual(pClear.writes, [
    { target: "mark", op: "write" },
    { target: "intr", op: "remove" },
  ]);
  // 故障点 1：MARK 写失败 -> 绝不删 INTR
  assert.deepEqual(pClear.resolveOutcome({ markOk: false, intrOk: true }), {
    ok: false, failedAt: "mark", warn: false, nextSaved: prev, intrAttempted: false, markAttempted: true,
  });
  // 故障点 2：MARK 成功、INTR 删除失败 -> persist 返回 false 告警
  assert.deepEqual(pClear.resolveOutcome({ markOk: true, intrOk: false }), {
    ok: false, failedAt: "intr", warn: true, nextSaved: prev, intrAttempted: true, markAttempted: true,
  });

  // (c) 无旧 MARK 快照：非空仅写 INTR，清空仅删 INTR
  assert.deepEqual(planPersistInterrupted({ next: nonEmptyNext, prevSaved: prev, markedInterrupted: null }).writes, [
    { target: "intr", op: "write" },
  ]);
  assert.deepEqual(planPersistInterrupted({ next: emptyNext, prevSaved: prev, markedInterrupted: null }).writes, [
    { target: "intr", op: "remove" },
  ]);

  // (d) clearInterrupted 与 HTTP dismiss 回滚判定差异显式对齐
  assert.deepEqual(planClearInterrupted({ prev, sid: null }), { changed: false, next: prev });
  const cPlan = planClearInterrupted({ prev, sid: "S1" });
  assert.equal(cPlan.changed, true);
  assert.deepEqual(cPlan.next, [r2]);
  assert.deepEqual(resolveClearInterruptedOutcome({ prev, next: cPlan.next, persistOk: false }), { ok: false, rollback: true, next: prev });
  assert.deepEqual(resolveClearInterruptedOutcome({ prev, next: cPlan.next, persistOk: true }), { ok: true, rollback: false, next: [r2] });

  const dPlan = planDismissInterrupted({ prev, id: "r1" });
  assert.equal(dPlan.clearAll, false);
  assert.deepEqual(dPlan.next, [r2]);
  assert.equal(resolveDismissOutcome({ prev, next: dPlan.next, saved: true, published: true }).authority, "both");
  assert.equal(resolveDismissOutcome({ prev, next: dPlan.next, saved: true, published: false }).authority, "intr");
  assert.equal(resolveDismissOutcome({ prev, next: dPlan.next, saved: false, published: true }).authority, "mark_fallback");
  assert.deepEqual(resolveDismissOutcome({ prev, next: dPlan.next, saved: false, published: false }), {
    ok: false, status: 500, error: "write_failed", rollback: true, republish: true, next: prev, authority: "none",
  });

  // (e) 入队交接、requireDurable 与 saveRunMark / writeRunMark 决策
  assert.deepEqual(resolveEnqueueHandoffOutcome({ markOk: false, handoffOk: false }), {
    ok: false, failedAt: "mark", rollback: true, publishState: false, pump: false,
  });
  assert.deepEqual(resolveEnqueueHandoffOutcome({ markOk: true, handoffOk: false }), {
    ok: false, failedAt: "handoff", rollback: true, publishState: false, pump: false,
  });
  assert.deepEqual(resolveEnqueueHandoffOutcome({ markOk: true, handoffOk: true }), {
    ok: true, failedAt: null, rollback: false, publishState: true, pump: true,
  });
  assert.deepEqual(resolveEnqueueDurableOutcome({ saved: false, requireDurable: true }), { ok: false, rollback: true, pump: false });
  assert.deepEqual(resolveEnqueueDurableOutcome({ saved: false, requireDurable: false }), { ok: true, rollback: false, pump: true });

  assert.deepEqual(planRunMarkWrite({ hasRuns: false, hasQueue: false, interrupted: null, hasHandoffs: false }), { op: "remove", nextMarked: null });
  const sm = planSaveRunMark({ hasRuns: false, hasActiveQueue: false, hasActiveAcpWork: true, interrupted: nonEmptyNext, savedInterrupted: prev });
  assert.equal(sm.runFlagOn, true);
  assert.equal(sm.needPersistInterrupted, true);
  assert.equal(sm.resolveMarkInterrupted(false), nonEmptyNext);
  assert.equal(sm.resolveMarkInterrupted(true), null);

  // (f) 载荷与恢复纯函数边界
  assert.equal(normalizeInterruptedList({ id: "single" }).length, 1);
  const payload = buildRunMarkPayload({
    appId: "a1", stopping: true, interrupted: [r1], recoveryHandoffs: [{ taskId: "t1", scheduledAt: 100 }],
    liveRuns: [{ id: "run1", sessionId: "S1", text: "hi", startedAt: 10 }],
    queue: [{ id: "q1", message: "next", follow: "run1" }],
    resolveSid: () => "S1",
  });
  assert.equal(payload.queue[0].lane, "s:S1");
  const rec = planRecoverInterrupted({
    rawMark: { app: "old-app", runs: [{ id: "run1", sessionId: "S1", text: "hi", startedAt: 10 }], queue: [] },
    appId: "new-app", now: 999, currentInterrupted: [r1, r2],
  });
  assert.equal(rec.fresh[0].cause, "update");
  assert.deepEqual(rec.merged.map((e) => e.id), ["r2", "run1"]);
});

test("3. 真实队列故障点 ACK 与重启回归：非空 clearInterrupted 避开 CE-5 分裂，清空 dismiss 双权威与双败 500 均对齐重启", (t) => {
  const sid1 = "10000000-0000-4000-8000-000000000001";
  const sid2 = "10000000-0000-4000-8000-000000000002";
  const r1 = { id: "r1", sessionId: sid1, text: "card one", startedAt: 1 };
  const r2 = { id: "r2", sessionId: sid2, text: "card two", startedAt: 2 };
  const activeQ = { id: "q-keep", sessionId: sid2, message: "queued work alongside interrupted" };

  // 场景 A（非空列表 + 有旧 MARK + 有活跃队列）：INTR 写失败时 clearInterrupted(sid1) 回滚内存且不污染 MARK，重启零丢卡
  const fA = fixture(t);
  fA.put(MARK, { runs: [r1, r2], queue: [activeQ] });
  fA.boot(`
    openSession(${JSON.stringify(sid1)});
    openSession(${JSON.stringify(sid2)});
    const undo0 = failingRename((file) => file === INTR);
    Q.recoverRunMark();
    // 此时 RUN_MARK 仍持双卡快照与活跃队列，模拟非空列表下 INTR 写失败（MARK 可写）
    const ok = Q.clearInterrupted(${JSON.stringify(sid1)});
    undo0();
    assert.equal(ok, false, "非空 clearInterrupted 在 INTR 写失败时必须返回 false");
    assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r1", "r2"], "内存必须完整回滚为双卡");
    assert.deepEqual(get(MARK).runs.map((e) => e.id), ["r1", "r2"], "INTR 失败时绝不能提前改写 RUN_MARK 制造 CE-5 分裂");
  `);
  fA.boot(`
    openSession(${JSON.stringify(sid1)});
    openSession(${JSON.stringify(sid2)});
    Q.recoverRunMark();
    assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r1", "r2"], "重启后两张卡必须完好恢复，与内存回滚一致");
    assert.equal(Q.QUEUE[0].id, "q-keep");
  `);

  // 场景 B（非空列表 + 有旧 MARK）：INTR 写成功但 MARK 写失败 -> clearInterrupted 返回 false 并回滚，重启仍见双卡（以权威 MARK 为准）
  const fB = fixture(t);
  fB.put(MARK, { runs: [r1, r2], queue: [activeQ] });
  fB.boot(`
    openSession(${JSON.stringify(sid1)});
    openSession(${JSON.stringify(sid2)});
    Q.recoverRunMark();
    // 写入带 interrupted 快照的 MARK 模拟恢复后存在权威 MARK 快照
    const undoIntr = failingRename((file) => file === INTR);
    Q.setInterrupted([${JSON.stringify(r1)}, ${JSON.stringify(r2)}]);
    Q.saveRunMark();
    undoIntr();
    assert.deepEqual(get(MARK).interrupted.map((e) => e.id), ["r1", "r2"]);
    const undoMark = failingRename((file) => file === MARK);
    const ok = Q.clearInterrupted(${JSON.stringify(sid1)});
    undoMark();
    assert.equal(ok, false, "非空 clearInterrupted 在 MARK 同步失败时必须返回 false");
    assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r1", "r2"]);
  `);
  fB.boot(`
    openSession(${JSON.stringify(sid1)});
    openSession(${JSON.stringify(sid2)});
    Q.recoverRunMark();
    assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r1", "r2"], "重启后以未更新的 MARK 快照为准，与内存回滚对齐");
    assert.equal(Q.QUEUE[0].id, "q-keep");
  `);

  // 场景 C（清空列表 + 有活跃队列）：HTTP dismiss 在双权威皆失败时 500 回滚；仅 INTR 删除失败但 MARK 兜底成功时 200 ACK 且重启不复活
  const fC = fixture(t);
  fC.put(INTR, [r1]);
  fC.put(MARK, { runs: [], queue: [activeQ] });
  fC.boot(`
    openSession(${JSON.stringify(sid1)});
    openSession(${JSON.stringify(sid2)});
    Q.recoverRunMark();
    const origRm = fs.rmSync;
    const undoMark = failingRename((file) => file === MARK);
    fs.rmSync = (file, ...args) => { if (path.basename(file) === INTR) throw new Error("fail-rm-intr"); return origRm(file, ...args); };
    let r500;
    try {
      r500 = await route(Q.routeQueue, "POST", "/api/interrupted/dismiss", { id: "r1" }, 500);
    } finally {
      undoMark();
    }
    assert.equal(r500.ok, false);
    assert.equal(r500.error, "write_failed");
    assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r1"], "双权威全败必须回滚内存");
    // 放开 MARK 写盘（仍阻止 INTR 删除）：publishState 写入 MARK 兜底成功 -> 200 ACK
    const r200 = await route(Q.routeQueue, "POST", "/api/interrupted/dismiss", { id: "r1" }, 200);
    fs.rmSync = origRm;
    assert.equal(r200.ok, true);
    assert.deepEqual(Q.INTERRUPTED, []);
    assert.deepEqual(get(MARK).interrupted, []);
    assert.equal(get(MARK).queue[0].id, "q-keep");
  `);
  fC.boot(`
    openSession(${JSON.stringify(sid1)});
    openSession(${JSON.stringify(sid2)});
    Q.recoverRunMark();
    assert.deepEqual(Q.INTERRUPTED, [], "经 MARK 兜底 200 ACK 后重启绝不得复活已忽略卡片");
    assert.equal(Q.QUEUE[0].id, "q-keep");
  `);
});

test("4. sched-plan 纯决策与真实 PATCH/pause 写失败回滚：保对象身份、pending、重试定时器与重启一致性", (t) => {
  // 纯函数决策断言
  assert.equal(computeNextAlarmAt({
    tasks: [{ id: "a", on: true, nextAt: 5000 }, { id: "b", on: false, nextAt: 1000 }],
    retries: [{ taskId: "b", at: 2000 }, { taskId: "ghost", at: 500 }],
    hasTaskById: (id) => id === "a" || id === "b",
  }), 2000);

  const delRunning = planSchedDelete({ taskId: "a", isRunning: true, tasks: [], missed: [], pending: [], retries: [] });
  assert.equal(delRunning.allowed, false);
  assert.equal(delRunning.status, 409);

  const delIdle = planSchedDelete({
    taskId: "a", isRunning: false,
    tasks: [{ id: "a" }, { id: "b" }],
    missed: [{ taskId: "a", at: 1 }],
    pending: [{ taskId: "a", at: 2 }],
    retries: [{ taskId: "a", at: 3 }],
  });
  assert.equal(delIdle.allowed, true);
  assert.equal(delIdle.next.tasks.length, 1);
  assert.equal(delIdle.resolveOutcome({ storeOk: false }).cancelPending, false);
  assert.equal(delIdle.resolveOutcome({ storeOk: true }).cancelPending, true);

  const patchOff = planSchedPatch({ taskId: "a", bodyOn: false, pending: [{ taskId: "a", at: 1 }, { taskId: "b", at: 2 }] });
  assert.deepEqual(patchOff.nextPending, [{ taskId: "b", at: 2 }]);
  assert.equal(patchOff.resolveOutcome({ saveOk: false }).cancelPending, false);
  assert.equal(patchOff.resolveOutcome({ saveOk: true }).cancelPending, true);

  const pauseSkip = planSchedPause({ taskId: "a", mode: "skip", now: 1000, pending: [{ taskId: "a", at: 1 }] });
  assert.equal(pauseSkip.pausedUntil, 0);
  assert.equal(pauseSkip.resolveSkipAt(5000), 5000);
  assert.equal(pauseSkip.resolveOutcome({ saveOk: false }).rollback, true);

  const missedPlan = planSchedMissed({
    missed: [{ taskId: "a", at: 2000 }],
    task: { id: "a", skipNext: true, skipAt: 1500 },
    taskId: "a", at: 2000, act: "run",
  });
  assert.equal(missedPlan.found, true);
  assert.equal(missedPlan.hadSkip, true);
  assert.equal(missedPlan.resolveOutcome({ saveOk: false }).rollback, true);
  assert.equal(missedPlan.resolveOutcome({ saveOk: true }).action, "fire_manual");

  assert.equal(resolveOccurrenceCommitOutcome({ storeOk: false }).blockLastTick, true);
  assert.equal(resolveOccurrenceCommitOutcome({ storeOk: true }).dispatch, true);
  assert.equal(planOccurrenceSettle({ task: { freq: { kind: "once" }, nextAt: null }, occurrence: { taskId: "a", at: 1 }, missed: [], ask: true }).resolveOutcome({ retireOk: true }).publishMissed, true);
  assert.equal(resolveSchedWriteOutcome({ ok: false, pushNextOnRollback: true }).status, 500);
  assert.equal(schedShape("bad"), undefined);

  // 真实 sched.mjs 故障点回归：PATCH(on:false) 与 POST /pause(mode:1d) 写盘失败返回 500 且不撤重试定时器、不丢 pending、不破对象身份
  const f = fixture(t, { sched: true });
  const retryAt = NOW + 120_000;
  f.put(DB, {
    tasks: [{ id: "t-plan", name: "plan", prompt: "run", on: true, nextAt: NOW + 3600_000, freq: { kind: "daily", time: "09:00" }, busy: "run", missed: "ask", notify: "none", retry: 2 }],
    allowLogin: true, monthlySeeded: true, lastTick: NOW - 30_000,
    pending: [{ taskId: "t-plan", at: AT }],
    retries: [{ taskId: "t-plan", at: retryAt, attempt: 1, allowAutoOff: false }],
  });
  f.boot(`
    assert.equal(S.hasRetry("t-plan"), true);
    const refBefore = S.DB.tasks[0];
    const undo = failingRename((file) => file === DB);
    let rPatch, rPause;
    try {
      rPatch = await route(routeSched, "PATCH", "/api/sched/t-plan", { on: false }, 500);
      rPause = await route(routeSched, "POST", "/api/sched/t-plan/pause", { mode: "1d" }, 500);
    } finally {
      undo();
    }
    assert.equal(rPatch.error, "write_failed");
    assert.equal(rPause.error, "write_failed");
    assert.strictEqual(S.DB.tasks[0], refBefore, "回滚后必须保留任务对象身份以维系 WeakMap cancelEpochs");
    assert.equal(S.DB.tasks[0].on, true);
    assert.equal(S.DB.tasks[0].pausedUntil || 0, 0);
    assert.deepEqual(S.DB.pending, [{ taskId: "t-plan", at: AT }]);
    assert.equal(S.hasRetry("t-plan"), true, "写失败绝不能撤掉活跃重试定时器");
    assert.equal(Number(fs.readFileSync("ccapp-sched-next")), ${retryAt});
  `);
  f.boot(`
    const snap = S.snapshot();
    assert.equal(snap.tasks[0].on, true);
    assert.deepEqual(snap.pending, [{ taskId: "t-plan", at: AT }]);
    assert.equal(S.hasRetry("t-plan"), true);
  `);
});
