// R-65 回归：耗电采样、报表与 LIVE 计时器整迁独立顶层模块 gateway/gw/energy.mjs，
// 不接管设备命令，保证单计时器无重复采样，覆盖订阅、取消、重启与空样本回归。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";
import * as energyMod from "../gw/energy.mjs";
import * as usageMod from "../gw/usage.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;

function makeFakeTimers() {
  let nextId = 1;
  const timeouts = new Map();
  const intervals = new Map();
  let createdTimeouts = 0;
  let createdIntervals = 0;
  let clearedTimeouts = 0;
  let clearedIntervals = 0;

  return {
    setTimeoutFn(fn, ms) {
      const id = nextId++;
      createdTimeouts++;
      const handle = { id, fn, ms, unrefCalled: false, unref() { this.unrefCalled = true; return this; } };
      timeouts.set(id, handle);
      return handle;
    },
    clearTimeoutFn(handle) {
      if (handle && timeouts.delete(handle.id)) clearedTimeouts++;
    },
    setIntervalFn(fn, ms) {
      const id = nextId++;
      createdIntervals++;
      const handle = { id, fn, ms, unrefCalled: false, unref() { this.unrefCalled = true; return this; } };
      intervals.set(id, handle);
      return handle;
    },
    clearIntervalFn(handle) {
      if (handle && intervals.delete(handle.id)) clearedIntervals++;
    },
    fireAllTimeouts() {
      const list = [...timeouts.values()];
      timeouts.clear();
      for (const h of list) h.fn();
    },
    fireAllIntervals() {
      for (const h of [...intervals.values()]) h.fn();
    },
    get activeTimeouts() { return timeouts.size; },
    get activeIntervals() { return intervals.size; },
    get createdTimeouts() { return createdTimeouts; },
    get createdIntervals() { return createdIntervals; },
    get clearedTimeouts() { return clearedTimeouts; },
    get clearedIntervals() { return clearedIntervals; },
    peekTimeoutHandles() { return [...timeouts.values()]; },
    peekIntervalHandles() { return [...intervals.values()]; },
  };
}

test("1. 分层与职责隔离：energy.mjs 独立顶层，不反向依赖业务模块，不接管设备命令", () => {
  const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "energy.mjs"), "utf8"));
  const specs = [...lex.staticImportLines.keys(), ...lex.dynamicImports.map((d) => d.specifier || d.expr)];
  assert.equal(lex.dynamicImports.length, 0, "energy.mjs 不得包含动态 import()");
  for (const forbidden of ["usage.mjs", "agy-usage.mjs", "usage-ledger.mjs", "devside.mjs", "http.mjs", "providers.mjs"]) {
    assert.equal(specs.some((s) => String(s).includes(forbidden)), false, `energy.mjs 不得依赖 ${forbidden}`);
  }
  assert.equal(specs.includes("./device-ops.mjs"), true, "energy.mjs 应仅向下调用 device-ops.mjs 的 privCall");

  // 不接管设备命令导出
  for (const devExport of ["ccMem", "deviceMcpAcpServer", "privCall", "devPrivStatus"]) {
    assert.equal(Object.hasOwn(energyMod, devExport), false, `energy.mjs 不得接管导出设备命令 ${devExport}`);
  }
  // usage.mjs 向下兼容再导出同一 energyHourStart
  assert.strictEqual(usageMod.energyHourStart, energyMod.energyHourStart);
  assert.deepEqual(fs.readdirSync(GW_DIR).filter((n) => n.endsWith(".md")), []);
});

test("2. 订阅、单计时器与并发单飞去重：多次订阅仅挂一组计时器，全部取消即停且晚到回调零采样", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r65-energy-sub-"));
  try {
    const file = path.join(dir, "ccapp-energy.json");
    const timers = makeFakeTimers();
    let clock = Date.parse("2026-12-08T10:00:00.000Z");
    let procCalls = 0;
    let batCalls = 0;
    let releaseBat = null;

    const sampler = energyMod.createEnergySampler({
      file,
      now: () => clock,
      readProcs: () => {
        procCalls++;
        return { pids: { 100: [10, procCalls * 50, 1] }, total: procCalls * 50 };
      },
      readBattery: () => {
        batCalls++;
        return new Promise((resolve) => {
          releaseBat = () => resolve({ ok: true, fgMs: 1000 * batCalls, screenMs: 2000 * batCalls, level: 90 - batCalls, charging: false });
        });
      },
      hasNative: () => true,
      ...timers,
    });

    assert.equal(sampler.getState().running, false);

    // 多个订阅者 + 重复 start()：必须严格只创建 1 个初始 timer + 1 个周期 timer
    const unsub1 = sampler.subscribe();
    const unsub2 = sampler.subscribe();
    sampler.start();
    sampler.start();
    assert.equal(timers.createdTimeouts, 1);
    assert.equal(timers.createdIntervals, 1);
    assert.equal(timers.activeTimeouts, 1);
    assert.equal(timers.activeIntervals, 1);
    assert.equal(timers.peekTimeoutHandles()[0].unrefCalled, true);
    assert.equal(timers.peekIntervalHandles()[0].unrefCalled, true);

    // 触发初始定时器，并发再触发周期定时器与 report()：三路必须合并为单次采样
    const staleIntervalRef = timers.peekIntervalHandles()[0];
    timers.fireAllTimeouts();
    assert.equal(procCalls, 1);
    assert.equal(batCalls, 1);
    assert.equal(sampler.getState().sampling, true);

    timers.fireAllIntervals();
    const reportPromise = sampler.report("hour");
    assert.equal(procCalls, 1, "并发周期 tick 与 report 必须复用在途采样，不得重复采样");
    assert.equal(batCalls, 1);

    releaseBat();
    const rep = await reportPromise;
    assert.equal(rep.ok, true);
    assert.equal(rep.battery.level, 89);
    assert.equal(sampler.getState().sampling, false);

    // 取消部分订阅（含幂等双取消）：计时器仍在运行
    unsub1();
    unsub1();
    assert.equal(timers.activeIntervals, 1);
    unsub2();
    assert.equal(timers.activeIntervals, 1, "live start() 仍持有订阅时计时器不应提前销毁");

    // 彻底停止：清空所有计时器，晚到旧回调不得触发任何新采样
    sampler.stop();
    assert.equal(timers.activeTimeouts, 0);
    assert.equal(timers.activeIntervals, 0);
    assert.equal(sampler.getState().running, false);

    staleIntervalRef.fn();
    assert.equal(procCalls, 1, "取消后的晚到定时器回调绝不得触发采样");
    assert.equal(batCalls, 1);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("3. 重启恢复与跨间隔采样：重启后加载持久化状态、处理应用计数重置与长断档，不丢单计时器约束", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r65-energy-restart-"));
  try {
    const file = path.join(dir, "ccapp-energy.json");
    const timers1 = makeFakeTimers();
    let clock = Date.parse("2026-12-08T10:00:00.000Z");

    // 实例 1：采集两次并落盘，随后停止
    let step = 0;
    const procsSeq = [
      { pids: { 200: [100, 1000, 1] }, total: 1000 },
      { pids: { 200: [100, 1600, 1] }, total: 1600 }, // +600 ticks = 6s CPU
    ];
    const batSeq = [
      { ok: true, fgMs: 50_000, screenMs: 80_000, level: 80, charging: false },
      { ok: true, fgMs: 70_000, screenMs: 110_000, level: 78, charging: false }, // +20s fg, +30s screen, -2%
    ];
    const s1 = energyMod.createEnergySampler({
      file,
      now: () => clock,
      readProcs: () => procsSeq[step],
      readBattery: async () => batSeq[step],
      hasNative: () => true,
      ...timers1,
    });
    const unsubA = s1.subscribe();
    await s1.sampleOnce();
    step = 1;
    clock += 5 * 60e3;
    await s1.sampleOnce();
    unsubA();
    assert.equal(timers1.activeTimeouts, 0);
    assert.equal(timers1.activeIntervals, 0);

    // 模拟进程重启：新建实例 2 从同一 ccapp-energy.json 加载，并模拟 30 分钟后应用重启（fgMs/screenMs 归零重算）
    const timers2 = makeFakeTimers();
    clock += 30 * 60e3;
    const s2 = energyMod.createEnergySampler({
      file,
      now: () => clock,
      readProcs: () => ({ pids: { 300: [2000, 400, 1] }, total: 400 }),
      readUptimeMs: () => 3600e3, // boot = clock - 3600s, oldest = boot + 20s
      readBattery: async () => ({ ok: true, fgMs: 5_000, screenMs: 12_000, level: 75, charging: false }),
      hasNative: () => true,
      ...timers2,
    });
    s2.start();
    assert.equal(timers2.createdTimeouts, 1);
    assert.equal(timers2.createdIntervals, 1);

    const repHour = await s2.report("hour");
    const repDay = await s2.report("day");
    const repWeek = await s2.report("week");
    assert.equal(repHour.ok, true);
    assert.equal(repHour.bars.length, 24);
    assert.equal(repDay.bars.length, 14);
    assert.equal(repWeek.bars.length, 12);

    const h10 = energyMod.energyHourStart(Date.parse("2026-12-08T10:00:00.000Z"));
    const bar10 = repHour.bars.find((b) => b.t === h10);
    assert.ok(bar10 && bar10.c > 0, "重启后应保留上次持久化的小时桶 CPU 并累加新增量");
    assert.ok(bar10.f >= 25, `应用计数归零后应按新值 5s 累加，got f=${bar10.f}`);
    assert.ok(bar10.d >= 5, `非充电掉电 2%+3% 应累计 >=5，got d=${bar10.d}`);
    assert.equal(repHour.levels.length, 3, "电量曲线应恢复历史 2 点并追加重启后第 3 点");

    // 再次 stop -> start 重启计时器：无泄漏、始终仅 1 组
    s2.stop();
    assert.equal(timers2.activeTimeouts, 0);
    assert.equal(timers2.activeIntervals, 0);
    s2.start();
    assert.equal(timers2.activeTimeouts, 1);
    assert.equal(timers2.activeIntervals, 1);
    s2.stop();
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("4. 空样本与缺失电池回归：空 pids、bat=null/fail、长间隔空样本均不产生 NaN/Infinity", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r65-energy-empty-"));
  try {
    const file = path.join(dir, "ccapp-energy.json");
    let clock = Date.parse("2026-12-08T12:00:00.000Z");
    let batResp = null;

    const sampler = energyMod.createEnergySampler({
      file,
      now: () => clock,
      readProcs: () => ({ pids: {}, total: 0 }),
      readUptimeMs: () => 120_000,
      readBattery: async () => batResp,
      hasNative: () => false,
    });

    // 首次空样本
    const r1 = await sampler.report("hour");
    assert.equal(r1.ok, true);
    assert.equal(r1.bars.length, 24);
    assert.deepEqual(r1.levels, []);
    assert.equal(r1.battery, null);
    assert.equal(r1.native, false);
    assert.equal(r1.since, clock);

    // 跨过 2 * ENERGY_STEP 的长间隔空样本（含 bat.ok=false）
    clock += 20 * 60e3;
    batResp = { ok: false, message: "unavailable" };
    const r2 = await sampler.report("hour");
    assert.equal(r2.ok, true);
    assert.equal(r2.battery, null);
    assert.deepEqual(r2.levels, []);
    for (const bar of r2.bars) {
      for (const k of ["c", "f", "s", "d"]) {
        assert.equal(Number.isFinite(bar[k]), true, `空样本桶字段 ${k} 必须为有限数`);
        assert.equal(bar[k], 0);
      }
    }
    const disk = JSON.parse(fs.readFileSync(file, "utf8"));
    assert.equal(disk.last.total, 0);
    assert.equal(disk.last.bat, null);
    assert.deepEqual(disk.levels, []);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("5. 模块测试态隔离：CCAPP_TEST=1 导入不自动挂 LIVE 计时器，显式 start/stop 管控单计时器", () => {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r65-energy-live-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const env = {
    ...runtimeEnv,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_TMP: home,
    TMPDIR: home,
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", `
      import assert from "node:assert/strict";
      const E = await import(${JSON.stringify(GW_URL + "energy.mjs")});
      assert.equal(E.getEnergySamplerState().running, false, "测试态导入不得自启 LIVE 计时器");
      E.startEnergySampling();
      E.startEnergySampling();
      const s1 = E.getEnergySamplerState();
      assert.equal(s1.running, true);
      assert.equal(s1.subscribers, 1, "重复 startEnergySampling 不得叠加订阅计数");
      assert.equal(s1.hasInitialTimer, true);
      assert.equal(s1.hasIntervalTimer, true);
      E.stopEnergySampling();
      const s2 = E.getEnergySamplerState();
      assert.equal(s2.running, false);
      assert.equal(s2.hasInitialTimer, false);
      assert.equal(s2.hasIntervalTimer, false);
      console.log(JSON.stringify({ ok: true }));
    `], { cwd: home, env, encoding: "utf8", timeout: 15_000 });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout);
    assert.equal(JSON.parse(r.stdout.trim()).ok, true);
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});
