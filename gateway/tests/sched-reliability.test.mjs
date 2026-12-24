import { test } from "node:test";
import { AT, NOW, DB, INTR, LOG, MARK, fixture } from "./queue-sched-fixture.mjs";

const task = (id, over = {}) => ({ id, name: id, prompt: "synthetic task", on: true, nextAt: AT,
  freq: { kind: "daily", time: "09:00" }, busy: "queue", missed: "ask", notify: "none", ...over });
const once = { kind: "once", date: "2026-11-20", time: "09:00" };
const db = (tasks, more = {}) => ({ tasks, allowLogin: true, monthlySeeded: true, lastTick: NOW - 30_000, ...more });
const scheduleFixture = (t) => fixture(t, { sched: true });

test("waiting plans are durable before nextAt advances, then recover with ask/run/skip policies", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("ask-once", { freq: once }), task("run-daily", { missed: "run" }),
    task("skip-daily", { missed: "skip" }), task("run-once", { missed: "run", freq: once })]));
  f.boot(`
    fillSlots(); S.tick(AT); S.tick(AT);
    const disk = get(DB);
    assert.deepEqual(disk.pending.map((o) => [o.taskId, o.at]), [['ask-once', AT], ['run-daily', AT], ['skip-daily', AT], ['run-once', AT]]);
    assert.equal(disk.tasks[0].nextAt, null);
    assert.equal(disk.tasks[3].nextAt, null);
    assert.ok(disk.tasks[1].nextAt > NOW);
    assert.deepEqual(scheduled(), []);
    assert.ok(S.running().every((x) => x.waiting));
  `);
  f.boot(`
    Q.recoverRunMark(); fillSlots();
    const snap = S.snapshot();
    for (const x of snap.tasks) if (x.id === 'run-daily' || x.id === 'run-once') x.busy = 'run';
    S.seed({ tasks: snap.tasks });
    S.tick(AT); await defer(); S.tick(AT);
    assert.deepEqual(get(DB).pending, []);
    assert.deepEqual(get(DB).missed, [{ taskId: 'ask-once', at: AT }]);
    assert.deepEqual(get(LOG).map((r) => [r.taskId, r.at, r.st]), [['skip-daily', AT, 'skip']]);
    assert.deepEqual(scheduled().map((q) => [q.sched.taskId, q.sched.scheduledAt]), [['run-daily', AT], ['run-once', AT]]);
    assert.ok(scheduled().every((q) => !q.held && q.unattended));
  `);
  f.boot(`
    Q.recoverRunMark(); fillSlots(); S.tick(AT); S.tick(AT);
    assert.deepEqual(get(DB).missed, [{ taskId: 'ask-once', at: AT }]);
    assert.equal(get(LOG).length, 1, 'held scheduled work is not reported as a second missed run');
    assert.deepEqual(scheduled().map((q) => [q.sched.taskId, q.held]), [['run-daily', true], ['run-once', true]]);
  `);
});

test("a failed occurrence write neither advances the alarm nor enqueues a turn", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("due", { busy: "run" })]));
  f.boot(`
    fillSlots();
    const undo = failingRename((file) => file === DB);
    S.tick(AT);
    assert.equal(S.snapshot().tasks[0].nextAt, AT); assert.equal(get(DB).tasks[0].nextAt, AT);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), AT);
    assert.deepEqual(scheduled(), []);
    undo(); S.tick(AT);
    assert.ok(get(DB).tasks[0].nextAt > NOW);
    assert.equal(get(MARK).queue.filter((x) => x.sched?.scheduledAt === AT).length, 1);
    assert.deepEqual(get(DB).pending, []);
  `);
});

test("a failed occurrence commit does not turn an ask-policy miss into a due turn", (t) => {
  const f = scheduleFixture(t);
  const missedAt = AT - 10 * 60_000, lastTick = NOW - 20 * 60_000;
  f.put(DB, db([task("ask", { nextAt: missedAt, busy: "run" })], { lastTick }));
  f.boot(`
    fillSlots();
    failingRename((file, src) => file === DB && JSON.parse(fs.readFileSync(src)).pending.length > 0);
    S.tick();
    assert.equal(get(DB).tasks[0].nextAt, ${missedAt});
    assert.deepEqual(scheduled(), []);
  `);
  f.boot(`
    fillSlots(); S.tick();
    assert.deepEqual(scheduled(), []);
    assert.deepEqual(get(DB).missed, [{ taskId: 'ask', at: ${missedAt} }]);
    assert.deepEqual(get(DB).pending, []);
  `);
});

test("a queue checkpoint failure leaves the same occurrence eligible for recovery", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("due", { busy: "run", missed: "run" })]));
  f.boot(`
    fillSlots(); failingRename((file) => file === MARK); S.tick(AT);
    assert.deepEqual(scheduled(), []);
    assert.deepEqual(get(DB).pending, [{ taskId: 'due', at: AT }]);
  `);
  f.boot(`
    Q.recoverRunMark(); fillSlots(); S.tick(); await defer(); S.tick();
    assert.equal(scheduled('due').length, 1);
    assert.equal(scheduled('due')[0].sched.scheduledAt, AT);
    assert.deepEqual(get(DB).pending, []);
  `);
});

test("failure to commit handoff cannot publish or activate the queue copy; live retry stays due", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("due", { busy: "run", missed: "ask" })]));
  f.put(MARK, { queue: [{ id: "prior", message: "leave this held" }] });
  f.boot(`
    Q.recoverRunMark();
    const published = [], activated = [];
    onPublish((e) => { if (e.type === 'state') published.push(...e.queue.filter((q) => q.sched)); });
    // Observe pump after the real schedule guard, but do not start a CLI turn.
    Q.START_GUARDS.push((q) => {
      activated.push({ q, pending: get(DB).pending, stored: get(MARK).queue.map((x) => x.id) });
      return false;
    });
    const undo = failingRename((file, src) => file === DB && JSON.parse(fs.readFileSync(src)).pending.length === 0);
    S.tick(AT);
    assert.deepEqual(scheduled(), []); assert.deepEqual(published, []); assert.deepEqual(activated, []);
    assert.deepEqual(get(DB).pending, [{ taskId: 'due', at: AT }]);
    await defer(); undo(); S.tick();
    assert.equal(published.length, 1); assert.equal(activated.length, 1);
    const { q, pending, stored } = activated[0];
    assert.equal(q.sched.scheduledAt, AT); assert.deepEqual(pending, []); assert.ok(stored.includes(q.id));
    assert.deepEqual(Q.QUEUE.map((q) => [q.id, q.held]), [['prior', true]]);
    await defer(); S.tick();
    assert.equal(activated.length, 1);
  `);
});

test("restart in the handoff window restores one held queue entry instead of replaying it", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("due", { busy: "run", missed: "run" })]));
  f.boot(`
    const rename = fs.renameSync;
    fs.renameSync = (a, b) => {
      if (path.basename(b) === DB && JSON.parse(fs.readFileSync(a)).pending?.length === 0) process.exit(0);
      return rename(a, b);
    };
    S.tick(AT);
    assert.fail('expected the process to end between queue checkpoint and handoff commit');
  `);
  f.boot(`
    assert.equal(get(MARK).queue.length, 1); assert.equal(get(DB).pending.length, 1);
    const id = get(MARK).queue[0].id;
    const attempted = [];
    Q.START_GUARDS.unshift((q) => { attempted.push(q.id); return false; });
    Q.recoverRunMark(); S.tick(); Q.pump();
    assert.deepEqual(get(DB).pending, []);
    assert.deepEqual(scheduled('due').map((q) => [q.id, q.held]), [[id, true]]);
    assert.deepEqual(attempted, []);
    assert.equal(RUNS.size, 0);
  `);
});

test("ambiguous started turns are not replayed even when ledger cleanup fails across another restart", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("started", { missed: "run", busy: "run", freq: once, nextAt: null }),
    task("finished", { missed: "run", busy: "run", nextAt: AT + 86_400_000 })],
  { pending: ["started", "finished"].map((taskId) => ({ taskId, at: AT })) }));
  f.put(MARK, { runs: [
    { id: "first", text: "may already have run", startedAt: AT, sched: { taskId: "started", scheduledAt: AT, key: "start-key" } },
    { id: "completed", text: "already done", done: true, startedAt: AT, sched: { taskId: "finished", scheduledAt: AT, key: "done-key" } },
  ] });
  f.boot(`
    failingRename((file) => file === DB || file === INTR);
    Q.recoverRunMark(); Q.publishState();
    assert.deepEqual(get(MARK).schedHandoffs.map((x) => x.taskId), ['started', 'finished']);
    assert.equal(get(LOG).filter((x) => x.runId === 'first' && x.st === 'err').length, 1);
  `);
  f.boot(`
    Q.recoverRunMark(); fillSlots(); S.tick(); S.tick();
    assert.deepEqual(get(DB).pending, []); assert.equal(get(DB).tasks[0].on, false);
    assert.equal(scheduled().length, 0); assert.equal(get(INTR).filter((x) => x.id === 'first').length, 1);
    assert.deepEqual(get(LOG).map((r) => [r.runId, r.st]), [['first', 'err']]);
  `);
});

test("discarding a recovered queue entry cannot turn it back into an automatic missed run", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("due", { missed: "run", busy: "run", nextAt: AT + 86_400_000 })],
    { pending: [{ taskId: "due", at: AT }] }));
  f.put(MARK, { queue: [{ id: "held", message: "synthetic task", sched: { taskId: "due", scheduledAt: AT, key: "held-key" } }] });
  f.boot(`
    failingRename((file) => file === DB);
    Q.recoverRunMark();
    assert.equal(scheduled('due')[0].held, true);
    await route(Q.routeQueue, 'POST', '/api/queue/remove', { id: 'held' });
    assert.deepEqual(get(MARK).queue, []);
    assert.deepEqual(get(MARK).schedHandoffs, [{ taskId: 'due', scheduledAt: AT, started: false }]);
    fillSlots(); S.tick(); assert.deepEqual(scheduled(), []);
  `);
  f.boot(`
    Q.recoverRunMark(); fillSlots(); S.tick();
    assert.deepEqual(get(DB).pending, []);
    assert.deepEqual(scheduled(), []);
  `);
});

test("a persisted skip is not repeated if the process stops before receipt cleanup", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("skip", { busy: "run", missed: "run", skipNext: true, skipAt: AT })]));
  f.boot(`
    failingRename((file, src) => file === DB && JSON.parse(fs.readFileSync(src)).pending.length === 0);
    S.tick(AT); assert.equal(get(LOG).length, 1); assert.equal(get(DB).pending.length, 1);
  `);
  f.boot(`
    Q.recoverRunMark(); fillSlots(); S.tick();
    assert.equal(get(DB).tasks[0].skipNext, false); assert.deepEqual(get(DB).pending, []);
    assert.deepEqual(scheduled(), []); assert.equal(get(LOG).length, 1);
  `);
});

test("explicit disable or pause is durable and re-enabling does not restore cancelled waiting work", (t) => {
  const f = scheduleFixture(t);
  f.put(DB, db([task("toggle", { missed: "run" }), task("pause", { missed: "run" })]));
  f.boot(`
    fillSlots(); S.tick(AT);
    assert.equal(get(DB).pending.length, 2);
    await route(routeSched, 'PATCH', '/api/sched/toggle', { on: false });
    await route(routeSched, 'PATCH', '/api/sched/toggle', { on: true });
    await route(routeSched, 'POST', '/api/sched/pause/pause', { mode: '1d' });
    await route(routeSched, 'POST', '/api/sched/pause/pause', { mode: 'none' });
    assert.deepEqual(get(DB).pending, []);
  `);
  f.boot(`
    Q.recoverRunMark(); fillSlots(); S.tick();
    assert.deepEqual(scheduled(), []);
  `);
});

test("DELETE while task is running returns 409 and leaves task, retries, timer, and alarm intact", (t) => {
  const f = scheduleFixture(t);
  const retryAt = NOW + 120_000;
  f.put(DB, db([task("running-del", { nextAt: NOW + 3_600_000, busy: "run", retry: 2 })], {
    missed: [{ taskId: "running-del", at: AT - 60_000 }],
    pending: [{ taskId: "running-del", at: AT }],
    retries: [{ taskId: "running-del", at: retryAt, attempt: 1, allowAutoOff: false }],
  }));
  f.boot(`
    fillSlots();
    assert.equal(S.hasRetry('running-del'), true);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt});
    const q = await S.fire('running-del', { reason: 'manual' });
    assert.ok(q && scheduled('running-del').length === 1);
    const origSnap = S.snapshot();
    const origTask = origSnap.tasks.find((x) => x.id === 'running-del');
    const origRetry = origSnap.retries.find((x) => x.taskId === 'running-del');
    let cleared = 0, dbWrites = 0;
    const origClear = globalThis.clearTimeout, origRename = fs.renameSync;
    globalThis.clearTimeout = (h) => { if (h) cleared++; return origClear(h); };
    fs.renameSync = (a, b) => { if (path.basename(b) === DB) dbWrites++; return origRename(a, b); };
    try {
      await route(routeSched, 'DELETE', '/api/sched/running-del', {}, 409);
    } finally {
      globalThis.clearTimeout = origClear;
      fs.renameSync = origRename;
    }
    assert.equal(cleared, 0);
    assert.equal(dbWrites, 0);
    const afterSnap = S.snapshot();
    assert.deepEqual(afterSnap.tasks.find((x) => x.id === 'running-del'), origTask);
    assert.deepEqual(afterSnap.retries.find((x) => x.taskId === 'running-del'), origRetry);
    assert.equal(S.hasRetry('running-del'), true);
    assert.deepEqual(afterSnap.missed, [{ taskId: 'running-del', at: AT - 60_000 }]);
    assert.deepEqual(afterSnap.pending, [{ taskId: 'running-del', at: AT }]);
    assert.deepEqual(get(DB).retries, [{ taskId: 'running-del', at: ${retryAt}, attempt: 1, allowAutoOff: false }]);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt});
  `);
});

test("DELETE write failure (500) rolls back task, missed, pending, retries, live timer, and alarm atomically", (t) => {
  const f = scheduleFixture(t);
  const retryAt = NOW + 120_000, laterAt = NOW + 3_600_000;
  f.put(DB, db([
    task("r28", { on: false, freq: once, nextAt: null, busy: "run", retry: 2 }),
    task("keep", { nextAt: laterAt, busy: "run" }),
  ], {
    missed: [{ taskId: "r28", at: AT - 60_000 }, { taskId: "keep", at: AT - 30_000 }],
    pending: [{ taskId: "r28", at: AT }],
    retries: [{ taskId: "r28", at: retryAt, attempt: 1, allowAutoOff: true }],
  }));
  f.boot(`
    const origSnap = S.snapshot();
    const origTask = origSnap.tasks.find((x) => x.id === 'r28');
    const origMissed = origSnap.missed.find((x) => x.taskId === 'r28');
    const origPending = origSnap.pending.find((x) => x.taskId === 'r28');
    const origRetry = origSnap.retries.find((x) => x.taskId === 'r28');
    assert.equal(S.hasRetry('r28'), true);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt});
    const alarmEvents = [];
    onPublish((e) => { if (e.type === 'sched_next') alarmEvents.push(e.at); });
    let cleared = 0;
    const origClear = globalThis.clearTimeout;
    globalThis.clearTimeout = (h) => { if (h) cleared++; return origClear(h); };
    const undo = failingRename((file) => file === DB);
    let out;
    try {
      out = await route(routeSched, 'DELETE', '/api/sched/r28', {}, 500);
    } finally {
      undo();
      globalThis.clearTimeout = origClear;
    }
    assert.equal(out.ok, false);
    assert.equal(out.error, 'write_failed');
    assert.equal(cleared, 0, 'failed DELETE must not clear active retry timer');
    assert.equal(S.hasRetry('r28'), true, 'active retry timer must remain armed after 500');
    const afterSnap = S.snapshot();
    assert.deepEqual(afterSnap.tasks.find((x) => x.id === 'r28'), origTask);
    assert.deepEqual(afterSnap.missed.find((x) => x.taskId === 'r28'), origMissed);
    assert.deepEqual(afterSnap.pending.find((x) => x.taskId === 'r28'), origPending);
    assert.deepEqual(afterSnap.retries.find((x) => x.taskId === 'r28'), origRetry);
    assert.deepEqual(get(DB).retries, [{ taskId: 'r28', at: ${retryAt}, attempt: 1, allowAutoOff: true }]);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt}, 'persisted alarm must remain at retryAt');
    assert.deepEqual(alarmEvents, [], 'failed DELETE must not emit spurious sched_next changes');
    // Subsequent unrelated save must not wipe the restored in-memory retry from disk.
    await route(routeSched, 'PUT', '/api/sched/budget', { daily: 5 }, 200);
    assert.deepEqual(get(DB).retries, [{ taskId: 'r28', at: ${retryAt}, attempt: 1, allowAutoOff: true }]);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt});
  `);
  // Restart recovery: task, missed, pending, retry timer, and alarm are all intact.
  f.boot(`
    const snap = S.snapshot();
    assert.equal(snap.tasks.some((x) => x.id === 'r28'), true);
    assert.deepEqual(snap.missed.filter((x) => x.taskId === 'r28'), [{ taskId: 'r28', at: AT - 60_000 }]);
    assert.deepEqual(snap.pending.filter((x) => x.taskId === 'r28'), [{ taskId: 'r28', at: AT }]);
    assert.deepEqual(snap.retries, [{ taskId: 'r28', at: ${retryAt}, attempt: 1, allowAutoOff: true }]);
    assert.equal(S.hasRetry('r28'), true);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt});
  `);
  // Live in-memory retry timer armed via END_HOOKS still fires after a failed DELETE.
  f.boot(`
    fillSlots();
    const snap = S.snapshot();
    const t2 = snap.tasks.find((x) => x.id === 'keep');
    t2.retry = 2;
    S.seed({ tasks: snap.tasks });
    const q = await S.fire('keep', { reason: 'due' });
    Q.QUEUE.splice(Q.QUEUE.indexOf(q), 1);
    const timers = new Map(), cleared = new Set();
    let seq = 0;
    const origSet = globalThis.setTimeout, origClear = globalThis.clearTimeout;
    globalThis.setTimeout = (fn, ms) => { const h = { id: ++seq }; timers.set(h, { fn, ms }); return h; };
    globalThis.clearTimeout = (h) => { if (h) cleared.add(h); };
    try {
      for (const h of Q.END_HOOKS) h({ id: q.id, sched: q.sched, sessionId: null, denied: [] }, { costRaw: 0, finalText: 'boom', failed: true });
      assert.equal(timers.size, 1);
      const [[handle, { fn }]] = [...timers.entries()];
      assert.equal(S.hasRetry('keep'), true);
      const undo = failingRename((file) => file === DB);
      try {
        await route(routeSched, 'DELETE', '/api/sched/keep', {}, 500);
      } finally { undo(); }
      assert.equal(cleared.has(handle), false, 'failed DELETE must not cancel live timer handle');
      assert.equal(S.hasRetry('keep'), true);
      fn();
      await defer();
      assert.equal(scheduled('keep').length, 1, 'surviving retry timer must still fire');
    } finally {
      globalThis.setTimeout = origSet;
      globalThis.clearTimeout = origClear;
    }
  `);
});

test("DELETE success (200) commits tasks/missed/pending/retries in one save, clears timer, cancels pending, and updates alarm", (t) => {
  const f = scheduleFixture(t);
  const retryAt1 = NOW + 120_000, retryAt2 = NOW + 600_000, laterAt = NOW + 3_600_000;
  f.put(DB, db([
    task("del-ok", { on: false, freq: once, nextAt: null, busy: "run", retry: 2 }),
    task("keep", { nextAt: laterAt, busy: "run", retry: 2 }),
  ], {
    missed: [{ taskId: "del-ok", at: AT - 60_000 }, { taskId: "keep", at: AT - 30_000 }],
    pending: [{ taskId: "del-ok", at: AT }, { taskId: "keep", at: AT }],
    retries: [
      { taskId: "del-ok", at: retryAt1, attempt: 1, allowAutoOff: true },
      { taskId: "keep", at: retryAt2, attempt: 1, allowAutoOff: false },
    ],
  }));
  f.boot(`
    assert.equal(S.hasRetry('del-ok'), true);
    assert.equal(S.hasRetry('keep'), true);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt1});
    // Recovered held queue item (not in RUNNING) must be rejected by START_GUARDS once deleted.
    const held = { id: 'held-del', message: 'synthetic task', held: true, sched: { taskId: 'del-ok', key: 'held-del-key' } };
    Q.QUEUE.push(held);
    const alarmEvents = [];
    onPublish((e) => { if (e.type === 'sched_next') alarmEvents.push(e.at); });
    let cleared = 0;
    const writes = [];
    const origClear = globalThis.clearTimeout, origRename = fs.renameSync;
    globalThis.clearTimeout = (h) => { if (h) cleared++; return origClear(h); };
    fs.renameSync = (a, b) => {
      if (path.basename(b) === DB) writes.push(JSON.parse(fs.readFileSync(a, 'utf8')));
      return origRename(a, b);
    };
    try {
      const out = await route(routeSched, 'DELETE', '/api/sched/del-ok', {}, 200);
      assert.deepEqual(out, { ok: true });
    } finally {
      globalThis.clearTimeout = origClear;
      fs.renameSync = origRename;
    }
    assert.equal(writes.length, 1, 'DELETE must commit tasks/missed/pending/retries in a single save()');
    const [committed] = writes;
    assert.deepEqual(committed.tasks.map((x) => x.id), ['keep']);
    assert.deepEqual(committed.missed, [{ taskId: 'keep', at: AT - 30_000 }]);
    assert.deepEqual(committed.pending, [{ taskId: 'keep', at: AT }]);
    assert.deepEqual(committed.retries, [{ taskId: 'keep', at: ${retryAt2}, attempt: 1, allowAutoOff: false }]);
    assert.equal(cleared, 1, 'DELETE must clear the deleted task retry timer');
    assert.equal(S.hasRetry('del-ok'), false);
    assert.equal(S.hasRetry('keep'), true);
    assert.equal(Q.START_GUARDS.every((g) => g(held) !== false), false, 'deleted task queued item must be blocked');
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), ${retryAt2});
    assert.deepEqual(alarmEvents, [${retryAt2}]);
    // Deleting the remaining task clears its retry/timer and resets alarm to 0 in one save.
    writes.length = 0; cleared = 0; alarmEvents.length = 0;
    globalThis.clearTimeout = (h) => { if (h) cleared++; return origClear(h); };
    fs.renameSync = (a, b) => {
      if (path.basename(b) === DB) writes.push(JSON.parse(fs.readFileSync(a, 'utf8')));
      return origRename(a, b);
    };
    try {
      await route(routeSched, 'DELETE', '/api/sched/keep', {}, 200);
    } finally {
      globalThis.clearTimeout = origClear;
      fs.renameSync = origRename;
    }
    assert.equal(writes.length, 1);
    assert.equal(cleared, 1);
    assert.equal(S.hasRetry('keep'), false);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), 0);
    assert.deepEqual(alarmEvents, [0]);
  `);
  f.boot(`
    assert.deepEqual(get(DB).tasks, []);
    assert.deepEqual(get(DB).missed, []);
    assert.deepEqual(get(DB).pending, []);
    assert.deepEqual(get(DB).retries, []);
    assert.equal(S.hasRetry('del-ok'), false);
    assert.equal(S.hasRetry('keep'), false);
    assert.equal(Number(fs.readFileSync('ccapp-sched-next')), 0);
  `);
});

test("controlled fixture API: mutating S.snapshot() does not alter internal sched state, and seed/reset/clock work", (t) => {
  const f = scheduleFixture(t);
  f.boot(`
    const futureAt = NOW + 60_000;
    const retryAt = NOW + 120_000;
    const patch = {
      tasks: [{ id: 'iso', name: 'orig', prompt: 'p', on: true, nextAt: futureAt, freq: { kind: 'daily', time: '09:00' }, busy: 'run', missed: 'ask', notify: 'none' }],
      missed: [{ taskId: 'iso', at: AT - 10_000 }],
      pending: [{ taskId: 'iso', at: AT }],
      retries: [{ taskId: 'iso', at: retryAt, attempt: 1, allowAutoOff: false }],
      allowLogin: true,
      dailyBudget: 7.5,
      spent: { '2026-11-20': 1.25 },
      lastTick: AT,
      runlog: [{ taskId: 'iso', at: AT - 5_000, st: 'ok', msg: 'prev' }],
    };
    S.seed(patch);
    assert.equal(S.hasRetry('iso'), true, 'seed must arm retry timers for seeded retries');

    // Mutating caller patch object after seed must not leak into internal state.
    patch.tasks[0].name = 'caller-mutated';
    patch.spent['2026-11-20'] = 999;

    // Mutating returned snapshot must have ZERO effect on internal sched state.
    const snap = S.snapshot();
    snap.tasks[0].name = 'snap-mutated';
    snap.tasks[0].on = false;
    snap.tasks.push({ id: 'injected', name: 'evil', prompt: 'x', on: true });
    snap.missed.push({ taskId: 'injected', at: 1 });
    snap.pending.length = 0;
    snap.retries[0].attempt = 99;
    snap.spent['2026-11-20'] = 888;
    snap.allowLogin = false;
    snap.dailyBudget = 999;
    snap.lastTick = 0;
    snap.runlog.push({ taskId: 'injected', st: 'err' });

    const fresh = S.snapshot();
    assert.equal(fresh.tasks.length, 1);
    assert.equal(fresh.tasks[0].name, 'orig');
    assert.equal(fresh.tasks[0].on, true);
    assert.deepEqual(fresh.missed, [{ taskId: 'iso', at: AT - 10_000 }]);
    assert.deepEqual(fresh.pending, [{ taskId: 'iso', at: AT }]);
    assert.deepEqual(fresh.retries, [{ taskId: 'iso', at: retryAt, attempt: 1, allowAutoOff: false }]);
    assert.deepEqual(fresh.spent, { '2026-11-20': 1.25 });
    assert.equal(fresh.allowLogin, true);
    assert.equal(fresh.dailyBudget, 7.5);
    assert.equal(fresh.lastTick, AT);
    assert.deepEqual(fresh.runlog, [{ taskId: 'iso', at: AT - 5_000, st: 'ok', msg: 'prev' }]);

    // Fake clock helpers setNow / advance drive Date.now().
    assert.equal(Date.now(), NOW);
    assert.equal(advance(60_000), futureAt);
    assert.equal(Date.now(), futureAt);
    assert.equal(setNow(NOW + 5_000), NOW + 5_000);
    assert.equal(Date.now(), NOW + 5_000);

    // S.reset() resets DB, runlog, and clears active retry timers.
    S.reset();
    const afterReset = S.snapshot();
    assert.deepEqual(afterReset.tasks, []);
    assert.deepEqual(afterReset.missed, []);
    assert.deepEqual(afterReset.pending, []);
    assert.deepEqual(afterReset.retries, []);
    assert.deepEqual(afterReset.spent, {});
    assert.deepEqual(afterReset.runlog, []);
    assert.equal(afterReset.allowLogin, false);
    assert.equal(afterReset.dailyBudget, 0);
    assert.equal(afterReset.lastTick, 0);
    assert.equal(S.hasRetry('iso'), false);
  `);
});
