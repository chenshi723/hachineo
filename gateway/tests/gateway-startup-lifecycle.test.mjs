// 网关后台定时任务启动生命周期、导入零自启、幂等启停、.unref() 与 runShutdown 清理回归测试
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { pathToFileURL, fileURLToPath } from "node:url";

import { startBusHeartbeat, stopBusHeartbeat } from "../gw/bus.mjs";
import { startTasksWatch, stopTasksWatch } from "../gw/tasks.mjs";
import { startNotices, stopNotices } from "../gw/notices.mjs";
import { startCcVerified, stopCcVerified } from "../gw/ccverified.mjs";
import { startAgyUsage, stopAgyUsage } from "../gw/agy-usage.mjs";

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");

const TARGET_MODULES = [
  "usage.mjs",
  "agy-usage.mjs",
  "envfacts.mjs",
  "appfiles.mjs",
  "devside.mjs",
  "bus.mjs",
  "tasks.mjs",
  "notices.mjs",
  "ccverified.mjs",
  "components.mjs",
  "energy.mjs",
];

function mkEnvDir(tag) {
  const root = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, `gw-lifecycle-${tag}-`));
  const home = path.join(root, "home");
  const runtime = path.join(root, "runtime");
  const ws = path.join(root, "ws");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(runtime, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  return { root, home, runtime, ws };
}

function cleanBaseEnv({ home, runtime, ws, live = false, extra = {} }) {
  const env = Object.fromEntries(
    Object.entries(process.env).filter(([k]) => !/^(CCAPP_|CLAUDE_CODE_|ANTHROPIC_|NODE_TEST_)/.test(k)),
  );
  Object.assign(env, {
    CCAPP_HOME: home,
    HOME: home,
    CCAPP_RUNTIME: runtime,
    CCAPP_WORKSPACE: ws,
    CCAPP_LOG: path.join(home, "gateway.log"),
    ...extra,
  });
  if (live) {
    delete env.CCAPP_TEST;
    delete env.NODE_TEST_CONTEXT;
  } else {
    env.CCAPP_TEST = "1";
  }
  return env;
}

function spyTimers(fn) {
  const origTimeout = globalThis.setTimeout;
  const origInterval = globalThis.setInterval;
  const created = [];
  globalThis.setTimeout = function (...args) {
    const h = origTimeout.apply(this, args);
    created.push({ kind: "timeout", handle: h });
    return h;
  };
  globalThis.setInterval = function (...args) {
    const h = origInterval.apply(this, args);
    created.push({ kind: "interval", handle: h });
    return h;
  };
  try {
    const ret = fn();
    return { ret, created };
  } finally {
    globalThis.setTimeout = origTimeout;
    globalThis.setInterval = origInterval;
  }
}

function runImportProbe({ live, withPrefix = false }) {
  const dirs = mkEnvDir(live ? "import-live" : "import-test");
  try {
    // 预置已导入的 v1 账本，确保 usage.mjs 的 needsUsageV2Backfill() 为 true
    fs.writeFileSync(path.join(dirs.home, "ccapp-usage.json"), JSON.stringify({ v: 1, since: 1, imported: 1, hours: {}, quarters: {} }));
    const prefixDir = path.join(dirs.root, "prefix");
    const binDir = path.join(dirs.root, "bin");
    if (withPrefix) {
      fs.mkdirSync(prefixDir, { recursive: true });
      fs.mkdirSync(binDir, { recursive: true });
    }
    const probePath = path.join(dirs.root, "timer-probe.mjs");
    fs.writeFileSync(probePath, `
      const events = [];
      globalThis.__GW_TIMER_PROBE__ = events;
      const origT = globalThis.setTimeout;
      const origI = globalThis.setInterval;
      const origM = globalThis.queueMicrotask;
      globalThis.setTimeout = function (fn, ms, ...rest) {
        events.push({ kind: "setTimeout", ms });
        return origT.call(this, fn, ms, ...rest);
      };
      globalThis.setInterval = function (fn, ms, ...rest) {
        events.push({ kind: "setInterval", ms });
        return origI.call(this, fn, ms, ...rest);
      };
      globalThis.queueMicrotask = function (fn) {
        events.push({ kind: "queueMicrotask" });
        return origM.call(this, fn);
      };
    `);
    const script = `
      const mods = ${JSON.stringify(TARGET_MODULES)};
      const gwDir = ${JSON.stringify(GW_DIR)};
      const { LIVE } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "config.mjs")).href)});
      const byMod = {};
      for (const m of mods) {
        const before = globalThis.__GW_TIMER_PROBE__.length;
        await import(new URL("./" + m, ${JSON.stringify(pathToFileURL(GW_DIR + path.sep).href)}).href);
        const after = globalThis.__GW_TIMER_PROBE__.length;
        if (after > before) byMod[m] = globalThis.__GW_TIMER_PROBE__.slice(before, after);
      }
      const E = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "energy.mjs")).href)});
      const { needsUsageV2Backfill } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "usage-ledger.mjs")).href)});
      const energyRunning = E.getEnergySamplerState().running;
      console.log(JSON.stringify({ LIVE, needsBackfill: needsUsageV2Backfill(), total: globalThis.__GW_TIMER_PROBE__.length, byMod, energyRunning }));
    `;
    const extra = withPrefix ? { CCAPP_PREFIX: prefixDir, CCAPP_BIN: binDir } : {};
    const r = spawnSync(process.execPath, ["--import", pathToFileURL(probePath).href, "--input-type=module", "-e", script], {
      env: cleanBaseEnv({ ...dirs, live, extra }),
      encoding: "utf8",
      timeout: 30000,
    });
    assert.equal(r.status, 0, `导入探针子进程失败 (live=${live}, prefix=${withPrefix}):\n${r.stderr}\n${r.stdout}`);
    return JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
  } finally {
    fs.rmSync(dirs.root, { recursive: true, force: true });
  }
}

test("隔离导入零自启：CCAPP_TEST=1 与 LIVE=true（含 v1 账本与 PREFIX）下全部 11 个模块求值期间 0 定时器/微任务", () => {
  for (const [live, withPrefix] of [[false, false], [true, false], [true, true]]) {
    const res = runImportProbe({ live, withPrefix });
    assert.equal(res.LIVE, live, `LIVE 状态不符 (live=${live})`);
    assert.equal(res.needsBackfill, true, "预置 v1 账本应满足 needsUsageV2Backfill() === true");
    assert.equal(res.total, 0, `模块求值期间调度了后台定时/微任务 (live=${live}, prefix=${withPrefix}): ${JSON.stringify(res.byMod)}`);
    assert.equal(res.energyRunning, false, `energy.mjs 导入期不得自启采样器 (live=${live})`);
  }
});

test("常驻后台模块（bus/tasks/notices/ccverified/agy-usage）：LIVE 门控、幂等启停、全句柄 unref 且 stop 后可重启", () => {
  const pairs = [
    ["bus", startBusHeartbeat, stopBusHeartbeat, 1],
    ["tasks", startTasksWatch, stopTasksWatch, 1],
    ["notices", startNotices, stopNotices, 1],
    ["ccverified", startCcVerified, stopCcVerified, 2],
    ["agy-usage", startAgyUsage, stopAgyUsage, 2],
  ];

  for (const [name, startFn, stopFn, expectedHandles] of pairs) {
    stopFn();
    try {
      // CCAPP_TEST=1 下 LIVE=false，不传 force 必须拦截且不建句柄
      const gated = spyTimers(() => startFn());
      assert.equal(gated.ret, false, `${name}: LIVE=false 且无 force 应返回 false`);
      assert.equal(gated.created.length, 0, `${name}: 被拦截时不得创建定时器`);

      // 首次 force 启动：返回 true，创建预期数量句柄且全部 unref
      const first = spyTimers(() => startFn({ force: true }));
      assert.equal(first.ret, true, `${name}: 首次 force 启动应返回 true`);
      assert.equal(first.created.length, expectedHandles, `${name}: 应创建 ${expectedHandles} 个定时器`);
      for (const item of first.created) {
        assert.equal(item.handle.hasRef(), false, `${name}: ${item.kind} 必须调用 .unref()`);
      }

      // 二次调用幂等：返回 false，不新建定时器
      const second = spyTimers(() => startFn({ force: true }));
      assert.equal(second.ret, false, `${name}: 重复启动应返回 false`);
      assert.equal(second.created.length, 0, `${name}: 重复启动不得新建定时器`);

      // stop 幂等且可重启
      stopFn();
      stopFn();
      const restarted = spyTimers(() => startFn({ force: true }));
      assert.equal(restarted.ret, true, `${name}: stop 后应允许重新启动`);
      assert.equal(restarted.created.length, expectedHandles);
      for (const item of restarted.created) {
        assert.equal(item.handle.hasRef(), false, `${name}: 重启后的 ${item.kind} 必须 unref`);
      }
    } finally {
      stopFn();
    }
  }
});

test("条件模块全分支（devside / usage / envfacts / appfiles）隔离验证", () => {
  const runCase = (tag, { extra = {}, setup = () => {}, body }) => {
    const dirs = mkEnvDir(tag);
    try {
      setup(dirs);
      const code = `
        import { pathToFileURL } from "node:url";
        import path from "node:path";
        const GW = ${JSON.stringify(GW_DIR)};
        const imp = (m) => import(pathToFileURL(path.join(GW, m)).href);
        function spy(fn) {
          const ot = globalThis.setTimeout, oi = globalThis.setInterval;
          const created = [];
          globalThis.setTimeout = function (...a) { const h = ot.apply(this, a); created.push({ kind: "t", h }); return h; };
          globalThis.setInterval = function (...a) { const h = oi.apply(this, a); created.push({ kind: "i", h }); return h; };
          try { return { ret: fn(), created }; }
          finally { globalThis.setTimeout = ot; globalThis.setInterval = oi; }
        }
        const summary = (s) => ({ ret: s.ret, count: s.created.length, allUnref: s.created.every((x) => x.h.hasRef() === false) });
        ${body}
      `;
      const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
        env: cleanBaseEnv({ ...dirs, live: false, extra }),
        encoding: "utf8",
        timeout: 30000,
      });
      assert.equal(r.status, 0, `case ${tag} 失败:\n${r.stderr}\n${r.stdout}`);
      return JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
    } finally {
      fs.rmSync(dirs.root, { recursive: true, force: true });
    }
  };

  // 1. devside.mjs: !PREFIX 分支
  const dDev = runCase("devside-dev", {
    body: `
      const { startDevside, stopDevside } = await imp("devside.mjs");
      const rGate = summary(spy(() => startDevside()));
      const r1 = summary(spy(() => startDevside({ force: true })));
      const r2 = summary(spy(() => startDevside({ force: true })));
      stopDevside();
      const r3 = summary(spy(() => startDevside({ force: true })));
      stopDevside();
      console.log(JSON.stringify({ rGate, r1, r2, r3 }));
    `,
  });
  assert.deepEqual(dDev.rGate, { ret: false, count: 0, allUnref: true });
  assert.deepEqual(dDev.r1, { ret: true, count: 2, allUnref: true });
  assert.deepEqual(dDev.r2, { ret: false, count: 0, allUnref: true });
  assert.deepEqual(dDev.r3, { ret: true, count: 2, allUnref: true });

  // 2. devside.mjs: PREFIX + CCAPP_BIN 分支
  const dApp = runCase("devside-prefix-bin", {
    extra: { CCAPP_PREFIX: "/tmp/dummy-prefix", CCAPP_BIN: "/tmp/dummy-bin" },
    body: `
      const { startDevside, stopDevside } = await imp("devside.mjs");
      const r1 = summary(spy(() => startDevside({ force: true })));
      const r2 = summary(spy(() => startDevside({ force: true })));
      stopDevside();
      console.log(JSON.stringify({ r1, r2 }));
    `,
  });
  assert.deepEqual(dApp.r1, { ret: true, count: 2, allUnref: true });
  assert.deepEqual(dApp.r2, { ret: false, count: 0, allUnref: true });

  // 3. devside.mjs: PREFIX && !CCAPP_BIN 返回 false 且不置 devsideStarted=true
  const dNoBin = runCase("devside-prefix-nobin", {
    extra: { CCAPP_PREFIX: "/tmp/dummy-prefix" },
    body: `
      const { startDevside, stopDevside } = await imp("devside.mjs");
      const r1 = summary(spy(() => startDevside({ force: true })));
      process.env.CCAPP_BIN = "/tmp/later-bin";
      const rAfterBin = summary(spy(() => startDevside({ force: true })));
      stopDevside();
      console.log(JSON.stringify({ r1, rAfterBin }));
    `,
  });
  assert.deepEqual(dNoBin.r1, { ret: false, count: 0, allUnref: true });
  assert.deepEqual(dNoBin.rAfterBin, { ret: true, count: 2, allUnref: true });

  // 4. usage.mjs: v1 账本返回 true / v2 账本返回 false
  const uV1 = runCase("usage-v1", {
    setup: (d) => fs.writeFileSync(path.join(d.home, "ccapp-usage.json"), JSON.stringify({ v: 1, since: 1, imported: 1, hours: {}, quarters: {} })),
    body: `
      const { startUsage, stopUsage } = await imp("usage.mjs");
      const rGate = summary(spy(() => startUsage()));
      const r1 = summary(spy(() => startUsage({ force: true })));
      const r2 = summary(spy(() => startUsage({ force: true })));
      stopUsage();
      const r3 = summary(spy(() => startUsage({ force: true })));
      stopUsage();
      console.log(JSON.stringify({ rGate, r1, r2, r3 }));
    `,
  });
  assert.deepEqual(uV1.rGate, { ret: false, count: 0, allUnref: true });
  assert.deepEqual(uV1.r1, { ret: true, count: 1, allUnref: true });
  assert.deepEqual(uV1.r2, { ret: false, count: 0, allUnref: true });
  assert.deepEqual(uV1.r3, { ret: true, count: 1, allUnref: true });

  const uV2 = runCase("usage-v2", {
    setup: (d) => fs.writeFileSync(path.join(d.home, "ccapp-usage.json"), JSON.stringify({ v: 2, since: 1, imported: 1, hours: {}, quarters: {} })),
    body: `
      const { startUsage } = await imp("usage.mjs");
      const r1 = summary(spy(() => startUsage({ force: true })));
      console.log(JSON.stringify({ r1 }));
    `,
  });
  assert.deepEqual(uV2.r1, { ret: false, count: 0, allUnref: true });

  // 5. envfacts.mjs: 无 PREFIX 返回 false，有 PREFIX 返回 true + 2 unref 句柄
  const eNoPrefix = runCase("envfacts-noprefix", {
    body: `
      const { startEnvFacts } = await imp("envfacts.mjs");
      const r1 = summary(spy(() => startEnvFacts({ force: true })));
      console.log(JSON.stringify({ r1 }));
    `,
  });
  assert.deepEqual(eNoPrefix.r1, { ret: false, count: 0, allUnref: true });

  const eWithPrefix = runCase("envfacts-prefix", {
    extra: { CCAPP_PREFIX: "/tmp/dummy-prefix" },
    body: `
      const { startEnvFacts, stopEnvFacts } = await imp("envfacts.mjs");
      const rGate = summary(spy(() => startEnvFacts()));
      const r1 = summary(spy(() => startEnvFacts({ force: true })));
      const r2 = summary(spy(() => startEnvFacts({ force: true })));
      stopEnvFacts();
      const r3 = summary(spy(() => startEnvFacts({ force: true })));
      stopEnvFacts();
      console.log(JSON.stringify({ rGate, r1, r2, r3 }));
    `,
  });
  assert.deepEqual(eWithPrefix.rGate, { ret: false, count: 0, allUnref: true });
  assert.deepEqual(eWithPrefix.r1, { ret: true, count: 2, allUnref: true });
  assert.deepEqual(eWithPrefix.r2, { ret: false, count: 0, allUnref: true });
  assert.deepEqual(eWithPrefix.r3, { ret: true, count: 2, allUnref: true });

  // 6. appfiles.mjs: 无 FILES 清单（APP=null）返回 false
  const aNoFiles = runCase("appfiles-noapp", {
    body: `
      const { startAppFilesGuard, stopAppFilesGuard } = await imp("appfiles.mjs");
      const r1 = summary(spy(() => startAppFilesGuard({ force: true })));
      stopAppFilesGuard();
      console.log(JSON.stringify({ r1 }));
    `,
  });
  assert.deepEqual(aNoFiles.r1, { ret: false, count: 0, allUnref: true });
});

test("独立子进程验证 runShutdown()：清空全部已启定时器且进程自然退出不挂起", () => {
  const dirs = mkEnvDir("shutdown");
  try {
    fs.writeFileSync(path.join(dirs.home, "ccapp-usage.json"), JSON.stringify({ v: 1, since: 1, imported: 1, hours: {}, quarters: {} }));
    const code = `
      import path from "node:path";
      import { pathToFileURL } from "node:url";
      const GW = ${JSON.stringify(GW_DIR)};
      const imp = (m) => import(pathToFileURL(path.join(GW, m)).href);

      const active = new Set();
      const ot = globalThis.setTimeout, oi = globalThis.setInterval;
      const oct = globalThis.clearTimeout, oci = globalThis.clearInterval;
      globalThis.setTimeout = function (...a) {
        const h = ot.apply(this, a);
        // 故意屏蔽 unref() 保持句柄处于 ref 态，证明进程自然退出完全依赖 runShutdown 真正清除了定时器
        h.ref?.();
        h.unref = () => h;
        active.add(h);
        return h;
      };
      globalThis.setInterval = function (...a) {
        const h = oi.apply(this, a);
        h.ref?.();
        h.unref = () => h;
        active.add(h);
        return h;
      };
      globalThis.clearTimeout = function (h) { active.delete(h); return oct.call(this, h); };
      globalThis.clearInterval = function (h) { active.delete(h); return oci.call(this, h); };

      const { runShutdown } = await imp("crashguard.mjs");
      const { startBusHeartbeat, stopBusHeartbeat } = await imp("bus.mjs");
      const { startTasksWatch, stopTasksWatch } = await imp("tasks.mjs");
      const { startNotices, stopNotices } = await imp("notices.mjs");
      const { startCcVerified, stopCcVerified } = await imp("ccverified.mjs");
      const { startAgyUsage, stopAgyUsage } = await imp("agy-usage.mjs");
      const { startUsage } = await imp("usage.mjs");
      const { startDevside } = await imp("devside.mjs");
      const { startEnvFacts } = await imp("envfacts.mjs");
      const { startEnergySampling, getEnergySamplerState } = await imp("energy.mjs");

      // 验证反复 start/stop 后再 start 不会在 onShutdown 重复压入异常
      startBusHeartbeat({ force: true }); stopBusHeartbeat();
      startTasksWatch({ force: true }); stopTasksWatch();
      startNotices({ force: true }); stopNotices();
      startCcVerified({ force: true }); stopCcVerified();
      startAgyUsage({ force: true }); stopAgyUsage();

      const started = {
        bus: startBusHeartbeat({ force: true }),
        tasks: startTasksWatch({ force: true }),
        notices: startNotices({ force: true }),
        ccverified: startCcVerified({ force: true }),
        agyUsage: startAgyUsage({ force: true }),
        usage: startUsage({ force: true }),
        devside: startDevside({ force: true }),
        envfacts: startEnvFacts({ force: true }),
      };
      startEnergySampling();

      const activeBefore = active.size;
      const energyBefore = getEnergySamplerState().running;
      runShutdown();
      const activeAfter = active.size;
      const energyAfter = getEnergySamplerState().running;
      console.log(JSON.stringify({ started, activeBefore, activeAfter, energyBefore, energyAfter }));
      // 严禁调用 process.exit()：靠事件循环自然清空退出
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
      env: cleanBaseEnv({
        ...dirs,
        live: false,
        extra: { CCAPP_PREFIX: "/tmp/dummy-prefix", CCAPP_BIN: "/tmp/dummy-bin" },
      }),
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(r.status, 0, `runShutdown 子进程挂起或失败:\n${r.stderr}\n${r.stdout}`);
    const out = JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
    for (const [k, v] of Object.entries(out.started)) {
      assert.equal(v, true, `${k} 应已启动`);
    }
    assert.ok(out.activeBefore >= 12, `runShutdown 前应有 >=12 个活跃定时器，实际 ${out.activeBefore}`);
    assert.equal(out.energyBefore, true);
    assert.equal(out.activeAfter, 0, `runShutdown 后必须清零所有定时器，剩余 ${out.activeAfter}`);
    assert.equal(out.energyAfter, false, "runShutdown 后 energy 采样器必须停止");
  } finally {
    fs.rmSync(dirs.root, { recursive: true, force: true });
  }
});
