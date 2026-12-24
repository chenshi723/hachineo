// R-73 回归：acp-idle-watch 观察器、空闲 GC、注入时钟与真实活动读数、停用/借回后永不复挂定时器
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import { createAcpIdleWatcher } from "../gw/acp-idle-watch.mjs";
import {
  ACP_POOL,
  borrowAcpPoolEntry,
  closeAcpSession,
  closeAllAcpClients,
  registerAcpPoolEntry,
} from "../gw/acp-pool.mjs";

after(() => {
  closeAllAcpClients();
});

function createFakeClock(startMs = 1_000_000) {
  let curMs = startMs;
  let nextId = 1;
  const active = new Map(); // id -> { id, kind, fn, delay, nextAt, cleared }
  const history = []; // 记录所有调度过的回调，供构造晚到回调测试

  const add = (kind, fn, ms) => {
    const id = nextId++;
    const delay = Math.max(0, Number(ms) || 0);
    const rec = { id, kind, fn, delay, nextAt: curMs + delay, cleared: false };
    active.set(id, rec);
    history.push(rec);
    return { id, unref() {} };
  };
  const remove = (handle) => {
    if (!handle) return;
    const rec = active.get(handle.id);
    if (rec) {
      rec.cleared = true;
      active.delete(handle.id);
    }
  };

  return {
    clock: {
      now: () => curMs,
      setTimeout: (fn, ms) => add("timeout", fn, ms),
      clearTimeout: remove,
      setInterval: (fn, ms) => add("interval", fn, ms),
      clearInterval: remove,
    },
    get activeCount() { return active.size; },
    get history() { return history; },
    now: () => curMs,
    advance(deltaMs) {
      const target = curMs + Math.max(0, Number(deltaMs) || 0);
      while (true) {
        let soonest = null;
        for (const rec of active.values()) {
          if (rec.nextAt <= target && (!soonest || rec.nextAt < soonest.nextAt || (rec.nextAt === soonest.nextAt && rec.id < soonest.id))) {
            soonest = rec;
          }
        }
        if (!soonest) break;
        curMs = soonest.nextAt;
        if (soonest.kind === "timeout") {
          active.delete(soonest.id);
        } else {
          soonest.nextAt = curMs + Math.max(1, soonest.delay);
        }
        soonest.fn();
      }
      curMs = target;
    },
  };
}

function makeFakeClient(pid = 4242) {
  return {
    closed: false,
    closeCount: 0,
    child: { pid, exitCode: null, signalCode: null },
    close() {
      this.closeCount++;
      this.closed = true;
    },
    notify() {},
    request() { return Promise.resolve({}); },
  };
}

function registerWatchEntry(sid, { client = makeFakeClient(), bgTasks = new Map(), acpAgents = new Map(), now = 1_000_000 } = {}) {
  const entry = {
    sessionId: sid,
    client,
    key: "k-watch",
    cwd: "",
    bgTasks,
    acpAgents,
    acpAgentsByConv: new Map(),
    acpAgentDirs: new Map(),
    reportedAgentConvs: new Set(),
    nudgedBgTasks: new Set(),
    daemonChildKeys: new Set(),
    subagentScanCursor: { offset: 0, discovered: new Map() },
  };
  const reg = registerAcpPoolEntry(sid, entry, { now });
  assert.equal(reg.ok, true);
  return { entry, epoch: reg.epoch, client };
}

test("R-73 静默但活动：RPC 静默且 lastUsed 静止时，真实 CPU/日志活动读数持续延寿，停活后按身份回收", () => {
  const sid = `watch-active-${Date.now()}`;
  const fc = createFakeClock(10_000);
  const { entry, epoch, client } = registerWatchEntry(sid, { now: fc.now() });
  const closedCalls = [];
  const activeSeq = [
    { active: true, cpuTicks: 120, reason: "cpu" },
    { active: true, cpuTicks: 120, reason: "log" },
    { active: false, cpuTicks: 120, reason: "" },
  ];
  let readIdx = 0;
  const seenPrevTicks = [];

  try {
    const watcher = createAcpIdleWatcher({
      entry,
      sessionId: sid,
      mountEpoch: epoch,
      idleTtlMs: 1000,
      bgIdleTtlMs: 3000,
      clock: fc.clock,
      readCpuTicks: () => 100,
      readChildActive: (_pid, prevTicks) => {
        seenPrevTicks.push(prevTicks);
        return activeSeq[Math.min(readIdx++, activeSeq.length - 1)];
      },
      reconcileSubagents: () => false,
      closeSession: (closeSid, opts) => {
        closedCalls.push({ closeSid, opts });
        return closeAcpSession(closeSid, { ...opts, immediate: true });
      },
    });
    assert.equal(entry.lastCpuTicks, 100, "创建观察器时应读取初始 CPU ticks");
    watcher.start();
    assert.equal(fc.activeCount, 1, "无后台任务时仅挂起 1 个 idleGc 定时器");

    // 第 1 次到期（t=11000）：静默无 RPC，但 CPU ticks 增长 -> 延寿并刷新 lastUsed / lastCpuTicks
    fc.advance(1000);
    assert.equal(closedCalls.length, 0, "CPU 活跃时绝不得回收常驻进程");
    assert.equal(entry.lastCpuTicks, 120);
    assert.equal(entry.lastUsed, 11_000);
    assert.equal(fc.activeCount, 1, "应重新挂载下一轮 GC 定时器");

    // 第 2 次到期（t=12000）：CPU 停住但 server log 近期有写入 -> 继续延寿
    fc.advance(1000);
    assert.equal(closedCalls.length, 0, "server log 活跃时绝不得回收常驻进程");
    assert.equal(entry.lastUsed, 12_000);
    assert.equal(fc.activeCount, 1);

    // 第 3 次到期（t=13000）：进程真正不再活跃 -> 停止观察器并按对象身份回收
    fc.advance(1000);
    assert.equal(closedCalls.length, 1, "不再活跃且无后台任务后应触发一次空闲回收");
    assert.equal(closedCalls[0].closeSid, sid);
    assert.equal(closedCalls[0].opts?.expectedEntry, entry);
    assert.equal(closedCalls[0].opts?.expectedClient, client);
    assert.equal(watcher.stopped, true);
    assert.equal(fc.activeCount, 0, "回收后不得残留任何定时器");
    assert.deepEqual(seenPrevTicks, [100, 120, 120]);
  } finally {
    closeAcpSession(sid, { immediate: true });
  }
});

test("R-73 晚到回调与停用门闩：stop() 或挂载代号失配后，晚到回调与重挂调用绝不复挂定时器", () => {
  const sid = `watch-late-${Date.now()}`;
  const fc = createFakeClock(20_000);
  const bgTasks = new Map([
    ["sh-1", { id: "sh-1", type: "shell", desc: "build", childKey: "999:111" }],
  ]);
  const acpAgents = new Map([
    ["ag-1", { id: "ag-1", status: "running", name: "sub" }],
  ]);
  const { entry, epoch } = registerWatchEntry(sid, { bgTasks, acpAgents, now: fc.now() });
  let wakeCalls = 0, bgSyncCalls = 0, closeCalls = 0;

  try {
    const watcher = createAcpIdleWatcher({
      entry,
      sessionId: sid,
      mountEpoch: epoch,
      idleTtlMs: 1000,
      bgPollMs: 100,
      bgGraceMs: 200,
      activeBgPollMs: 200,
      allowBgWake: true,
      onBgWake: () => { wakeCalls++; },
      emitPoolBg: () => { bgSyncCalls++; },
      onBgChange: () => { bgSyncCalls++; },
      clock: fc.clock,
      probeBgShell: () => ({ active: false, reason: "gone" }),
      readCpuTicks: () => 10,
      readChildActive: () => ({ active: true, cpuTicks: 15, reason: "cpu" }),
      discoverBindings: () => false,
      statLogs: () => ({ changed: true, forceSync: true, progressed: true }),
      reconcileSubagents: () => false,
      closeSession: () => { closeCalls++; return true; },
    });
    watcher.start();
    assert.equal(fc.activeCount, 3, "应同时挂起 idleGc + bgShellWatch + poolBgWatch 三类定时器");
    const capturedCallbacks = fc.history.map((h) => h.fn);
    assert.equal(capturedCallbacks.length, 3);

    // 一次性 stop() 立即撤销全部三类定时器，二次 stop() 返回 false
    assert.equal(watcher.stop(), true);
    assert.equal(watcher.stop(), false);
    assert.equal(watcher.stopped, true);
    assert.equal(fc.activeCount, 0, "stop() 后活跃定时器数必须归零");
    assert.equal(entry.idleTimer, null);

    // 模拟三类定时器的晚到回调全部闯入，以及外部再次尝试 arm*
    for (const fn of capturedCallbacks) fn();
    assert.equal(watcher.armIdleGc(), false);
    assert.equal(watcher.armBgShellWatch(), false);
    assert.equal(watcher.armPoolBgWatch(), false);
    assert.equal(fc.activeCount, 0, "stop() 后晚到回调与重挂调用绝不能复挂任何定时器");
    assert.equal(wakeCalls, 0);
    assert.equal(bgSyncCalls, 0);
    assert.equal(closeCalls, 0);

    // 挂载代号失配：即使未显式调用 stop()，只要 entry._poolEpoch 变更，旧观察器首拍即自停且绝不复挂
    const fc2 = createFakeClock(30_000);
    let closeCalls2 = 0;
    const staleWatcher = createAcpIdleWatcher({
      entry,
      sessionId: sid,
      mountEpoch: epoch, // 捕获旧代号
      idleTtlMs: 500,
      bgPollMs: 100,
      bgGraceMs: 100,
      activeBgPollMs: 200,
      clock: fc2.clock,
      readCpuTicks: () => 0,
      readChildActive: () => ({ active: true, cpuTicks: 50, reason: "cpu" }),
      reconcileSubagents: () => false,
      closeSession: () => { closeCalls2++; return true; },
    });
    staleWatcher.start();
    assert.equal(fc2.activeCount, 3);
    entry._poolEpoch = epoch + 1; // 模拟同对象已被重挂至新代号
    fc2.advance(600);
    assert.equal(staleWatcher.stopped, true, "代号失配后旧观察器应自动停机");
    assert.equal(fc2.activeCount, 0, "代号失配后不得复挂定时器");
    assert.equal(closeCalls2, 0, "旧观察器不得关闭新代号池项");
  } finally {
    closeAcpSession(sid, { immediate: true });
  }
});

test("R-73 借回解绑与 GC 回调内重入：borrowAcpPoolEntry 立刻停掉全部观察器且新旧代号互不干扰", () => {
  const sid = `watch-borrow-${Date.now()}`;
  const fc = createFakeClock(50_000);
  const bgTasks = new Map([
    ["s/task-9", { id: "s/task-9", type: "shell", desc: "compile", childKey: "888:222" }],
  ]);
  const { entry, epoch } = registerWatchEntry(sid, { bgTasks, now: fc.now() });
  const wakes = [];
  let closedCount = 0;

  try {
    const watcher1 = createAcpIdleWatcher({
      entry,
      sessionId: sid,
      mountEpoch: epoch,
      idleTtlMs: 1000,
      bgPollMs: 100,
      bgGraceMs: 300,
      activeBgPollMs: 200,
      allowBgWake: true,
      onBgWake: (ev) => wakes.push(ev),
      emitPoolBg: () => {},
      clock: fc.clock,
      probeBgShell: () => ({ active: false, reason: "gone" }),
      readCpuTicks: () => 0,
      readChildActive: () => ({ active: false, cpuTicks: 0, reason: "" }),
      discoverBindings: () => false,
      statLogs: () => ({ changed: false, forceSync: false, progressed: false }),
      reconcileSubagents: () => false,
      closeSession: () => { closedCount++; return true; },
    });
    watcher1.start();
    assert.equal(fc.activeCount, 3);

    // 推进 150ms（未满 300ms 宽限窗）：尚未触发补唤醒
    fc.advance(150);
    assert.equal(wakes.length, 0);

    // 此时前台借回该常驻进程：池层统一解绑观察器并推进 _poolEpoch
    const got = borrowAcpPoolEntry(sid, "k-watch");
    assert.equal(got.reused, true);
    assert.equal(got.entry, entry);
    assert.equal(watcher1.stopped, true, "借回时必须一次性停掉旧观察器");
    assert.equal(fc.activeCount, 0, "借回后旧观察器所有定时器必须清零");

    // 推进很久（远超宽限窗和 idleTtlMs），旧观察器绝不能触发补唤醒或回收
    fc.advance(10_000);
    assert.equal(wakes.length, 0, "借回后旧观察器绝不得补唤醒");
    assert.equal(closedCount, 0, "借回后旧观察器绝不得关闭已借出进程");

    // 归还重新入池后挂新观察器（新代号）：shell 退出过宽限窗后准确补唤醒一次
    const reg2 = registerAcpPoolEntry(sid, entry, { now: fc.now() });
    assert.equal(reg2.ok, true);
    assert.ok(reg2.epoch > epoch);
    const watcher2 = createAcpIdleWatcher({
      entry,
      sessionId: sid,
      mountEpoch: reg2.epoch,
      idleTtlMs: 5000,
      bgPollMs: 100,
      bgGraceMs: 300,
      activeBgPollMs: 200,
      allowBgWake: true,
      onBgWake: (ev) => wakes.push(ev),
      emitPoolBg: () => {},
      clock: fc.clock,
      probeBgShell: () => ({ active: false, reason: "gone" }),
      readCpuTicks: () => 0,
      readChildActive: () => ({ active: false, cpuTicks: 0, reason: "" }),
      discoverBindings: () => false,
      statLogs: () => ({ changed: false, forceSync: false, progressed: false }),
      reconcileSubagents: () => false,
      closeSession: () => { closedCount++; return true; },
    });
    watcher2.start();
    // 首拍 t+100 记录 shellGoneSince，再过 300ms 宽限窗（t+400）触发收割与补唤醒一次
    fc.advance(500);
    assert.equal(wakes.length, 1, "重挂后的新观察器在宽限窗后应恰好补唤醒一次");
    assert.equal(wakes[0].tasks[0].id, "s/task-9");
    assert.equal(entry.bgTasks.size, 0);

    // 边界：GC 回调中 reconcileSubagents 触发 onBgChange 时若同步被借回，不得继续读活动或复挂 GC
    let readActiveAfterBorrow = 0;
    const fc3 = createFakeClock(90_000);
    const reg3 = registerAcpPoolEntry(sid, entry, { now: fc3.now() });
    assert.equal(reg3.ok, true);
    const watcher3 = createAcpIdleWatcher({
      entry,
      sessionId: sid,
      mountEpoch: reg3.epoch,
      idleTtlMs: 500,
      clock: fc3.clock,
      readCpuTicks: () => 0,
      reconcileSubagents: () => true,
      onBgChange: () => { borrowAcpPoolEntry(sid, "k-watch"); },
      readChildActive: () => { readActiveAfterBorrow++; return { active: true, cpuTicks: 99, reason: "cpu" }; },
      closeSession: () => { closedCount++; return true; },
    });
    watcher3.start();
    fc3.advance(500);
    assert.equal(watcher3.stopped, true);
    assert.equal(readActiveAfterBorrow, 0, "onBgChange 内同步借回后，GC 不得继续执行或复挂定时器");
    assert.equal(fc3.activeCount, 0);
  } finally {
    const e = ACP_POOL.get(sid);
    if (e) e.busy = false;
    closeAcpSession(sid, { immediate: true });
  }
});
