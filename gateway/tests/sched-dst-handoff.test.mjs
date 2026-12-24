// 定时任务 DST 重复小时只取首次与交接持续写盘失败指数退避回归测试
import { test } from "node:test";
import { AT, NOW, DB, MARK, fixture } from "./queue-sched-fixture.mjs";

const helpers = `
  const makeTask = (id, over = {}) => {
    const t = { id, name: id, prompt: 'synthetic', on: true, nextAt: AT,
      freq: { kind: 'daily', time: '09:00' }, busy: 'run', missed: 'ask', notify: 'none', retry: 2, ...over };
    S.DB.tasks.push(t);
    return t;
  };
  const fakeClock = () => {
    let now = NOW;
    const timers = [];
    Date.now = () => now;
    globalThis.setTimeout = (fn, ms) => { const h = { fn, delay: ms, cleared: false }; timers.push(h); return h; };
    globalThis.clearTimeout = (h) => { if (h) h.cleared = true; };
    return {
      timers,
      async fireLast(at) {
        now = at;
        const h = [...timers].reverse().find((x) => !x.cleared);
        assert.ok(h, 'expected an armed retry timer');
        h.cleared = true;
        await h.fn();
      },
    };
  };
`;

test("DST 秋季回拨重复本地分钟：生产排程与预览只取首次，nextAt 保留严格晚于 from 语义", (t) => {
  const f = fixture(t, { sched: true });
  f.boot(`
    process.env.TZ = 'America/New_York';
    const { nextAt } = await import(new URL('sched.mjs', gw));
    const first = Date.UTC(2026, 10, 1, 5, 30, 0);   // 第一次 01:30 EDT
    const second = Date.UTC(2026, 10, 1, 6, 30, 0);  // 第二次 01:30 EST
    const secondHour = Date.UTC(2026, 10, 1, 6, 0, 0);
    const nextDay = Date.UTC(2026, 10, 2, 6, 30, 0);
    const raw = { freq: { kind: 'cron', cron: '30 1 * * *' } };
    assert.equal(nextAt(raw, first), second);
    const fromFirst = { on: true, freq: raw.freq };
    S.refreshNext(fromFirst, first);
    assert.equal(fromFirst.nextAt, nextDay);
    const fromSecond = { on: true, freq: raw.freq };
    S.refreshNext(fromSecond, secondHour);
    assert.equal(fromSecond.nextAt, nextDay);
    Date.now = () => first;
    const preview = await route(routeSched, 'POST', '/api/sched/preview', { freq: raw.freq });
    assert.deepEqual(preview.next.slice(0, 1), [nextDay]);
  `);
});

test("交接持续写盘失败按指数退避到 60s，保留唯一收据，恢复后只交接一次", (t) => {
  const f = fixture(t, { sched: true });
  f.boot(helpers + `
    S.DB.allowLogin = true; fillSlots();
    const clock = fakeClock();
    const task = makeTask('retry-backoff', { nextAt: null });
    S.DB.retries = [{ taskId: task.id, at: NOW, attempt: 1, allowAutoOff: false }];
    S.restoreRetries();
    const undo = failingRename((file) => file === DB);
    for (const expected of [1000, 2000, 4000, 8000, 16000, 32000, 60000, 60000]) {
      const before = S.DB.retries.find((r) => r.taskId === task.id);
      assert.ok(before);
      await clock.fireLast(before.at); await defer();
      assert.equal(scheduled(task.id).length, 0);
      const next = S.DB.retries.find((r) => r.taskId === task.id);
      assert.ok(next && next !== before);
      assert.equal(next.at - before.at, expected);
      assert.equal(S.DB.retries.filter((r) => r.taskId === task.id).length, 1);
    }
    undo();
    const retry = S.DB.retries.find((r) => r.taskId === task.id);
    await clock.fireLast(retry.at); await defer();
    assert.equal(scheduled(task.id).length, 1);
    assert.equal(S.DB.retries.some((r) => r.taskId === task.id), false);
    assert.equal(get(MARK).queue.filter((q) => q.sched?.taskId === task.id).length, 1);
  `);
});

test("WAITING 去重不是写盘失败，销收据且不指数退避重排", (t) => {
  const f = fixture(t, { sched: true });
  f.boot(helpers + `
    S.DB.allowLogin = true; fillSlots();
    const clock = fakeClock();
    const task = makeTask('retry-waiting', { nextAt: null, busy: 'queue' });
    S.fire(task, { reason: 'manual' });
    await defer();
    S.DB.retries = [{ taskId: task.id, at: NOW, attempt: 1, allowAutoOff: false }];
    S.restoreRetries();
    const beforeTimers = clock.timers.length;
    await clock.fireLast(NOW); await defer();
    assert.equal(S.hasRetry(task.id), false);
    assert.equal(S.DB.retries.some((r) => r.taskId === task.id), false);
    assert.equal(clock.timers.length, beforeTimers);
  `);
});

test("对抗回归：Pacific/Chatham 非整点 :45 DST 切换不跳过有效分钟，RECOVER_HOOKS 落盘 origin 且 schedShape 过滤 null/重复重试", (t) => {
  const f = fixture(t, { sched: true });
  f.boot(`
    process.env.TZ = 'Pacific/Chatham';
    const { nextAt, nextAtWithPolicy } = await import(new URL('sched-calc.mjs', gw));
    // 2026-09-27 02:44 +12:45 -> 03:45 +13:45（跳过 02:45..03:44，但 03:45 合法存在）
    const before = Date.UTC(2026, 8, 26, 13, 0, 0); // 2026-09-27 01:45 +12:45
    const want = Date.UTC(2026, 8, 26, 14, 0, 0);   // 2026-09-27 03:45 +13:45
    const task = { freq: { kind: 'cron', cron: '45 3 * * *' } };
    assert.equal(nextAt(task, before), want);
    assert.equal(nextAtWithPolicy(task, before, true), want);

    // 写入含 at: null 与重复 taskId 的 retries，交由下一次启动的 schedShape 实际校验
    fs.writeFileSync(DB, JSON.stringify({
      tasks: [{ id: 'dup', name: 'dup', prompt: 'x', on: true, nextAt: AT, freq: { kind: 'daily', time: '09:00' }, busy: 'run', missed: 'ask', notify: 'none', retry: 2 }],
      missed: [], pending: [], sids: [], spent: {}, monthly: {}, dailyBudget: 0,
      retries: [
        { taskId: 'dup', at: null, attempt: 1 },
        { taskId: 'dup', at: NOW + 60000, attempt: 1 },
        { taskId: 'dup', at: NOW + 120000, attempt: 2 },
      ],
    }));
  `);
  f.boot(`
    assert.equal(S.DB.retries.length, 1);
    assert.equal(S.DB.retries[0].taskId, 'dup');
    assert.equal(S.DB.retries[0].at, NOW + 60000);
  `);
});
