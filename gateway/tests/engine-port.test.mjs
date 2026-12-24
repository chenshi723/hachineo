// engine-port.test.mjs —— 网关引擎抽象端口（engine-port.mjs + engine-agy-adapter.mjs）
// 行为单测：覆盖冷启未装配 fail-closed、7 组端口校验、重复绑定拒绝、解绑重绑、
// 顶层 onEngineIdleSettled 延迟重放与去重、以及 server.mjs 同步装配契约。
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const SERVER_PATH = path.resolve(HERE, "..", "server.mjs");
const PORT_URL = pathToFileURL(path.join(GW_DIR, "engine-port.mjs")).href;
const ADAPTER_URL = pathToFileURL(path.join(GW_DIR, "engine-agy-adapter.mjs")).href;

function runIsolated(script) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "engine-port-test-")));
  const runtimeEnv = Object.fromEntries(
    Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k))
  );
  const env = {
    ...runtimeEnv,
    PATH: process.env.PATH || "/usr/bin:/bin",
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
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: home,
      env,
      encoding: "utf8",
      timeout: 20_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return JSON.parse(r.stdout.trim());
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("1. 冷启独立加载 engine-port.mjs 默认未装配且全部 7 组端口 fail-closed 报 503", () => {
  const res = runIsolated(`
    import assert from "node:assert/strict";
    const ep = await import(${JSON.stringify(PORT_URL)});

    assert.equal(ep.isEnginePortsBound(), false);
    assert.equal(ep.getEngineName(), null);
    for (const getter of [
      ep.assertRuntimePortsBound,
      ep.turnPort,
      ep.poolPort,
      ep.authPort,
      ep.usagePort,
      ep.proxyPort,
      ep.titlePort,
      ep.housekeepPort,
      ep.hasEngineSessionFiles,
      ep.listEngineCredentialFiles,
    ]) {
      assert.throws(
        () => getter(),
        (e) => e && e.code === "ENGINE_PORTS_UNBOUND" && e.status === 503
      );
    }
    // 顶层纯并发校验在未装配前保持一致
    assert.equal(ep.parseProxyMaxConcurrency("8"), 8);
    assert.equal(ep.parseProxyMaxConcurrency("99"), null);
    assert.equal(ep.normalizeProxyMaxConcurrency(undefined), ep.DEFAULT_PROXY_MAX_CONCURRENCY);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(res.ok, true);
});

test("2. bindEnginePorts 校验 7 组结构、拒绝重复绑定并支持 null 解绑重绑", () => {
  const res = runIsolated(`
    import assert from "node:assert/strict";
    const ep = await import(${JSON.stringify(PORT_URL)});
    const adapter = await import(${JSON.stringify(ADAPTER_URL)});

    assert.throws(() => ep.bindEnginePorts("bad"), TypeError);
    assert.throws(() => ep.bindEnginePorts({}), TypeError);
    assert.throws(() => ep.bindEnginePorts({ name: "x" }), TypeError);
    assert.throws(
      () => ep.bindEnginePorts({ ...adapter.AGY_ENGINE_PORTS, turn: {} }),
      TypeError
    );

    ep.bindEnginePorts(adapter.AGY_ENGINE_PORTS);
    assert.equal(ep.assertRuntimePortsBound(), true);
    assert.equal(ep.isEnginePortsBound(), true);
    assert.equal(ep.getEngineName(), "agy");
    assert.equal(typeof ep.turnPort().runTurn, "function");
    assert.equal(typeof ep.poolPort().closeSession, "function");
    assert.equal(typeof ep.authPort().hasSessionFiles, "function");
    assert.equal(typeof ep.usagePort().flushUsageState, "function");
    assert.equal(typeof ep.proxyPort().ensureIngress, "function");
    assert.equal(typeof ep.titlePort().createClient, "function");
    assert.equal(typeof ep.housekeepPort().cleanupLegacyGuards, "function");

    // 重复绑定拒绝（500）且保留既有绑定
    assert.throws(
      () => ep.bindEnginePorts(adapter.AGY_ENGINE_PORTS),
      (e) => e && e.code === "ENGINE_PORTS_ALREADY_BOUND" && e.status === 500
    );
    assert.equal(ep.isEnginePortsBound(), true);

    // 显式 null 解绑后恢复 fail-closed，随后可重新绑定
    ep.bindEnginePorts(null);
    assert.equal(ep.isEnginePortsBound(), false);
    assert.throws(() => ep.turnPort(), (e) => e && e.code === "ENGINE_PORTS_UNBOUND");
    adapter.bindAgyEnginePorts();
    assert.equal(ep.isEnginePortsBound(), true);
    // bindAgyEnginePorts 为幂等辅助
    adapter.bindAgyEnginePorts();
    assert.equal(ep.getEngineName(), "agy");
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(res.ok, true);
});

test("3. onEngineIdleSettled 支持绑定前顶层登记并在 bindEnginePorts 时精确单次重放", () => {
  const res = runIsolated(`
    import assert from "node:assert/strict";
    const ep = await import(${JSON.stringify(PORT_URL)});
    const adapter = await import(${JSON.stringify(ADAPTER_URL)});

    const registered = [];
    const fnBefore = () => "before";
    const fnAfter = () => "after";

    assert.throws(() => ep.onEngineIdleSettled("nope"), TypeError);
    ep.onEngineIdleSettled(fnBefore);
    ep.onEngineIdleSettled(fnBefore); // 同函数去重

    const fakePorts = {
      ...adapter.AGY_ENGINE_PORTS,
      name: "mock-engine",
      pool: {
        ...adapter.AGY_ENGINE_PORTS.pool,
        onIdleSettled: (fn) => registered.push(fn),
      },
    };
    ep.bindEnginePorts(fakePorts);
    assert.equal(registered.length, 1);
    assert.equal(registered[0], fnBefore);

    // 绑定后再登记立即转发，且重复登记同一函数不重复转发
    ep.onEngineIdleSettled(fnAfter);
    ep.onEngineIdleSettled(fnAfter);
    assert.equal(registered.length, 2);
    assert.equal(registered[1], fnAfter);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(res.ok, true);
});

test("4. server.mjs 同步绑定 AGY_ENGINE_PORTS / CODEX_ENGINE_PORTS 并校验 isEnginePortsBound，不直接导入引擎内部文件", () => {
  const src = fs.readFileSync(SERVER_PATH, "utf8");
  assert.match(src, /bindEnginePorts\([^)]*AGY_ENGINE_PORTS[^)]*\)/);
  assert.match(src, /bindCodexEnginePorts\(\)|bindEnginePorts\([^)]*CODEX_ENGINE_PORTS[^)]*\)/);
  assert.match(src, /isEnginePortsBound\(\)/);
  assert.match(src, /assertRuntimePortsBound\(\)/);
  assert.doesNotMatch(src, /from\s+["']\.\/gw\/(?:acp|agy-|openaicompat|teamwork-guard|codex-)/);
});
