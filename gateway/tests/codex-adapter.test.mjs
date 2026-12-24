import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-adapter-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  authPort,
  bindEnginePorts,
  getEngineName,
  housekeepPort,
  isEnginePortsBound,
  onEngineIdleSettled,
  poolPort,
  proxyPort,
  titlePort,
  turnPort,
  usagePort,
} = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS, bindCodexEnginePorts } = await import("../gw/engine-codex-adapter.mjs");

after(() => {
  bindEnginePorts(null);
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试目录失败可忽略 */ }
  }
});

describe("engine-codex-adapter.mjs (L2)", () => {
  it("passes engine-port.mjs full 7-group bindEnginePorts validation and exposes all Codex engine ports", () => {
    bindEnginePorts(null);
    assert.equal(isEnginePortsBound(), false);

    const settled = [];
    onEngineIdleSettled((sid) => settled.push(sid));

    bindCodexEnginePorts();
    assert.equal(isEnginePortsBound(), true);
    assert.equal(getEngineName(), "codex");
    assert.equal(CODEX_ENGINE_PORTS.name, "codex");

    // Verify all 7 port groups are live and operational
    assert.equal(typeof turnPort().runTurn, "function");
    assert.equal(typeof turnPort().isToolAllowed, "function");
    assert.equal(typeof poolPort().closeSession, "function");
    assert.ok(poolPort().getPool() instanceof Map);
    assert.equal(typeof authPort().hasSessionFiles, "function");
    assert.equal(typeof authPort().listCredentialFiles, "function");
    assert.equal(typeof usagePort().bindQuotaRefreshPort, "function");
    assert.equal(typeof usagePort().startUsageSync, "function");
    assert.equal(typeof proxyPort().ensureIngress, "function");
    assert.equal(typeof proxyPort().resetPools, "function");
    assert.equal(proxyPort().parseMaxConcurrency("4"), 4);
    assert.equal(proxyPort().chatUrl("https://api.example.com/v1"), "https://api.example.com/v1/chat/completions");
    assert.equal(proxyPort().modelRe instanceof RegExp, true);
    assert.equal(typeof titlePort().createClient, "function");
    assert.equal(typeof titlePort().withSettingsLock, "function");
    assert.ok(titlePort().protocolVersion);
    assert.equal(typeof housekeepPort().cleanupLegacyGuards, "function");

    // Replaying idle settled via turnPort().releaseIdleGate
    turnPort().releaseIdleGate("thr_replay_1");
    assert.deepEqual(settled, ["thr_replay_1"]);

    // bindCodexEnginePorts is idempotent when already bound
    assert.doesNotThrow(() => bindCodexEnginePorts());
    // Direct duplicate bindEnginePorts still rejects with 500
    assert.throws(() => bindEnginePorts(CODEX_ENGINE_PORTS), (e) => e.code === "ENGINE_PORTS_ALREADY_BOUND");
  });
});
