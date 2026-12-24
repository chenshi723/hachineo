import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const gwUrl = (name) => pathToFileURL(path.join(GW_DIR, name)).href;

const {
  syncCodexApiCredentials,
  loadCodexApiCredentials,
  listCodexApiCredentials,
} = await import("../gw/codex-auth.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { AGY_ENGINE_PORTS } = await import("../gw/engine-agy-adapter.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { cleanupCodexProviderRuntime, syncCodexApiProviderStore } = await import("../gw/providers-sync.mjs");
const { negotiateAcpSessionConfig } = await import("../gw/acp-handshake.mjs");
const { SESSIONS, deleteSessionRecord, upsertSessionRecord } = await import("../gw/runs.mjs");

function mkTmp(prefix) {
  return fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
}

function runLiveScript(tmpHome, script) {
  const logFile = path.join(tmpHome, "gateway.log");
  const env = { ...process.env };
  delete env.CCAPP_TEST;
  delete env.NODE_TEST_CONTEXT;
  env.CCAPP_HOME = tmpHome;
  env.HOME = tmpHome;
  env.CCAPP_LOG = logFile;
  env.CCAPP_WORKSPACE = path.join(tmpHome, "workspace");
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
    env,
    encoding: "utf8",
    timeout: 15000,
  });
  const logText = fs.existsSync(logFile) ? fs.readFileSync(logFile, "utf8") : "";
  return { ...r, logFile, logText };
}

test("syncCodexApiCredentials: 单一写者支持 0600 写入、局部保留、显式清 baseUrl、删空清文件与坏文件拒写", () => {
  const dir = mkTmp("m2-codex-sync-");
  try {
    const file = path.join(dir, "api-providers.json");

    // 1. 首次写入自定义中转站（自动推导 chat_completions + 0600 权限）
    assert.equal(syncCodexApiCredentials({
      id: "codex-custom-1",
      apiKey: "sk-test-secret-11111111",
      baseUrl: "https://relay.example.com/v1",
      defaultModel: "gpt-5.4",
      extraModels: [{ id: "gpt-5.4-mini" }],
      codexHome: dir,
    }), true);
    assert.equal(fs.statSync(file).mode & 0o777, 0o600);
    const first = loadCodexApiCredentials({ codexHome: dir, providerId: "codex-custom-1" });
    assert.equal(first?.apiKey, "sk-test-secret-11111111");
    assert.equal(first?.baseUrl, "https://relay.example.com/v1");
    assert.equal(first?.wireApi, "chat_completions");
    assert.equal(first?.defaultModel, "gpt-5.4");
    assert.deepEqual(first?.extraModels, [{ id: "gpt-5.4-mini" }]);

    // 2. 局部更新（不传 apiKey / baseUrl / defaultModel / extraModels 时保留已有字段）
    assert.equal(syncCodexApiCredentials({
      id: "codex-custom-1",
      wireApi: "responses",
      codexHome: dir,
    }), true);
    const kept = loadCodexApiCredentials({ codexHome: dir, providerId: "codex-custom-1" });
    assert.equal(kept?.apiKey, "sk-test-secret-11111111");
    assert.equal(kept?.baseUrl, "https://relay.example.com/v1");
    assert.equal(kept?.wireApi, "responses");
    assert.equal(kept?.defaultModel, "gpt-5.4");
    assert.deepEqual(kept?.extraModels, [{ id: "gpt-5.4-mini" }]);

    // 3. 显式 baseUrl: "" 与 defaultModel: "" 清空对应字段但保留 apiKey
    assert.equal(syncCodexApiCredentials({
      id: "codex-custom-1",
      baseUrl: "",
      defaultModel: "",
      codexHome: dir,
    }), true);
    const cleared = loadCodexApiCredentials({ codexHome: dir, providerId: "codex-custom-1" });
    assert.equal(cleared?.apiKey, "sk-test-secret-11111111");
    assert.equal(cleared?.baseUrl, "");
    assert.equal(cleared?.defaultModel, "");

    // 4. 追加第二项后删一项，再删最后一项应原子删空文件
    assert.equal(syncCodexApiCredentials({
      id: "codex-openai",
      apiKey: "sk-openai-22222222",
      codexHome: dir,
    }), true);
    assert.equal(listCodexApiCredentials({ codexHome: dir }).length, 2);
    assert.equal(syncCodexApiCredentials({ id: "codex-custom-1", clearKey: true, codexHome: dir }), true);
    assert.equal(listCodexApiCredentials({ codexHome: dir }).length, 1);
    assert.equal(syncCodexApiCredentials({ id: "codex-openai", deleted: true, codexHome: dir }), true);
    assert.equal(fs.existsSync(file), false);

    // 5. 坏文件无法留底（只读目录）时 res.bad && !res.kept 必须 fail-closed 拒写且保留原坏文件
    const badDir = path.join(dir, "ro-codex");
    fs.mkdirSync(badDir, { mode: 0o700 });
    const badFile = path.join(badDir, "api-providers.json");
    fs.writeFileSync(badFile, "{broken-json", { mode: 0o600 });
    fs.chmodSync(badDir, 0o500);
    try {
      const ok = syncCodexApiCredentials({
        id: "codex-openai",
        apiKey: "sk-should-not-overwrite",
        codexHome: badDir,
      });
      assert.equal(ok, false);
      assert.equal(fs.readFileSync(badFile, "utf8"), "{broken-json");
    } finally {
      fs.chmodSync(badDir, 0o700);
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("providers-sync 通过 engine-port authPort 委托同步与列举凭据，双引擎适配器绑定完备", async () => {
  assert.equal(CODEX_ENGINE_PORTS.auth.syncApiCredentials, syncCodexApiCredentials);
  assert.equal(CODEX_ENGINE_PORTS.auth.listApiCredentials, listCodexApiCredentials);
  assert.equal(AGY_ENGINE_PORTS.auth.syncApiCredentials({ id: "codex-openai", apiKey: "sk-x" }), true);
  assert.deepEqual(AGY_ENGINE_PORTS.auth.listApiCredentials(), []);

  const syncCalls = [];
  const listCalls = [];
  const allowedEndpoints = [];
  try {
    bindEnginePorts(null);
    bindEnginePorts({
      ...CODEX_ENGINE_PORTS,
      pool: { ...CODEX_ENGINE_PORTS.pool, evictByAuth: () => {} },
      auth: {
        ...CODEX_ENGINE_PORTS.auth,
        syncApiCredentials: (opts) => { syncCalls.push(opts); return true; },
        listApiCredentials: (opts) => {
          listCalls.push(opts);
          return [{ providerId: "codex-custom-2", apiKey: "sk-kept-333", baseUrl: "https://relay-a.example.com/v1" }];
        },
      },
      proxy: {
        ...CODEX_ENGINE_PORTS.proxy,
        clearTunnelEndpoints: () => {},
        allowTunnelEndpoint: (u) => allowedEndpoints.push(u),
        closeIngress: () => {},
      },
    });

    const opts = { id: "codex-openai", apiKey: "sk-delegated-999", baseUrl: "https://api.openai.com/v1" };
    assert.equal(syncCodexApiProviderStore(opts), true);
    assert.equal(syncCalls.length, 1);
    assert.deepEqual(syncCalls[0], opts);

    await cleanupCodexProviderRuntime({
      id: "codex-openai",
      codexHome: "/tmp/fake-codex-home",
      providersMap: {
        "codex-custom-1": { group: "codex", login: false, apiKey: "sk-map", baseUrl: "https://relay-b.example.com/v1" },
      },
    });
    assert.equal(listCalls.length, 1);
    assert.equal(listCalls[0].codexHome, "/tmp/fake-codex-home");
    assert.deepEqual(allowedEndpoints.sort(), [
      "https://relay-a.example.com/v1",
      "https://relay-b.example.com/v1",
    ]);
  } finally {
    bindEnginePorts(null);
  }
});

test("codex-usage-rollout 在 LIVE 模式下未绑定 boundBillSink 拒写 ccapp-billing.json 并记告警，绑定后正常走 sink", () => {
  const dir = mkTmp("m2-codex-rollout-live-");
  try {
    const res = runLiveScript(dir, `
      import fs from "node:fs";
      import path from "node:path";
      import assert from "node:assert/strict";
      const mod = await import(${JSON.stringify(gwUrl("codex-usage-rollout.mjs"))});
      const cfg = await import(${JSON.stringify(gwUrl("config.mjs"))});
      assert.equal(cfg.LIVE, true);
      const billFile = path.join(cfg.CFG.home, "ccapp-billing.json");

      // 未绑定 boundBillSink：billAdd 与 writeBillLastBatchIdToDisk 必须拒写
      assert.equal(mod.billAdd("codex-openai", { i: 100, o: 20, c: 10 }, Date.now()), false);
      assert.equal(mod.writeBillLastBatchIdToDisk("batch-should-block"), false);
      assert.equal(fs.existsSync(billFile), false);

      // 绑定 boundBillSink 后：billAdd 正常转交 sink 且仍不直写 ccapp-billing.json
      const sinkCalls = [];
      mod.bindCodexBillSink((pid, d, ts) => sinkCalls.push({ pid, d, ts }));
      assert.equal(mod.billAdd("codex-openai", { i: 120, o: 30, c: 20 }, 1700000000000), true);
      assert.equal(sinkCalls.length, 1);
      assert.equal(sinkCalls[0].pid, "codex-openai");
      assert.equal(fs.existsSync(billFile), false);
    `);
    assert.equal(res.status, 0, `stderr=${res.stderr}\nstdout=${res.stdout}`);
    assert.match(res.logText, /\[codex-usage-rollout\] ⚠️ LIVE 模式下未绑定 boundBillSink，拒绝直接写 ccapp-billing\.json/);
    assert.match(res.logText, /lastBrainBatchId/);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("acp-pool setAcpPoolPermMode 失败时记录诊断日志、保持 appliedPermMode 不变、置位 permSyncDirty 并触发握手重同步", async () => {
  const dir = mkTmp("m2-acp-perm-sync-");
  try {
    const res = runLiveScript(dir, `
      import assert from "node:assert/strict";
      const pool = await import(${JSON.stringify(gwUrl("acp-pool.mjs"))});
      const sidIdle = "sess-12345678-idle";
      const sidDown = "sess-87654321-down";

      const idleEntry = {
        key: "k1",
        busy: false,
        idleBurstActive: true,
        permMode: "default",
        appliedPermMode: "default",
        modes: { availableModes: [{ id: "accept-edits", name: "Accept Edits" }, { id: "default", name: "Default" }] },
        client: {
          closed: false,
          request: async () => { throw new Error("rpc boom"); },
          notify: () => {},
          close: () => {},
        },
      };
      const downEntry = {
        key: "k2",
        busy: false,
        idleBurstActive: false,
        permMode: "acceptEdits",
        appliedPermMode: "acceptEdits",
        modes: { availableModes: [{ id: "accept-edits", name: "Accept Edits" }, { id: "default", name: "Default" }] },
        client: {
          closed: false,
          request: async () => { throw new Error("downgrade denied"); },
          notify: () => {},
          close: () => { downEntry.client.closed = true; },
        },
      };
      pool.ACP_POOL.set(sidIdle, idleEntry);
      pool.ACP_POOL.set(sidDown, downEntry);

      // 1. idleBurst 提权同步失败：保留旧 appliedPermMode，标记 permSyncDirty = true，池项不销毁
      pool.setAcpPoolPermMode("acceptEdits");
      await new Promise((r) => setTimeout(r, 30));
      assert.equal(idleEntry.appliedPermMode, "default");
      assert.equal(idleEntry.permSyncDirty, true);
      assert.equal(pool.ACP_POOL.get(sidIdle), idleEntry);

      // 2. 降权同步失败：记录诊断日志、标记 permSyncDirty = true 并 fail-closed 移池
      pool.setAcpPoolPermMode("default", { clampOnly: true });
      await new Promise((r) => setTimeout(r, 30));
      assert.equal(downEntry.appliedPermMode, "acceptEdits");
      assert.equal(downEntry.permSyncDirty, true);
      assert.equal(pool.ACP_POOL.has(sidDown), false);
    `);
    assert.equal(res.status, 0, `stderr=${res.stderr}\nstdout=${res.stdout}`);
    assert.match(res.logText, /\[acp-pool\] ⚠️ 同步权限模式失败 \(sess-123 -> acceptEdits\): rpc boom/);
    assert.match(res.logText, /\[acp-pool\] ⚠️ 降权权限模式失败 \(sess-876 -> default\): downgrade denied/);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }

  // 3. negotiateAcpSessionConfig 在复用会话且 permSyncDirty=true 时强制触发 applyMode 重同步
  const appliedClean = [];
  await negotiateAcpSessionConfig({
    client: { closed: false },
    sessionId: "sess-reuse-clean",
    reused: true,
    wantServerMode: "acceptEdits",
    effectivePermMode: "acceptEdits",
    permSyncDirty: false,
    applyMode: async (m) => { appliedClean.push(m); return true; },
  });
  assert.deepEqual(appliedClean, []);

  const appliedDirty = [];
  await negotiateAcpSessionConfig({
    client: { closed: false },
    sessionId: "sess-reuse-dirty",
    reused: true,
    wantServerMode: "acceptEdits",
    effectivePermMode: "acceptEdits",
    permSyncDirty: true,
    applyMode: async (m) => { appliedDirty.push(m); return true; },
  });
  assert.deepEqual(appliedDirty, ["acceptEdits"]);
});

test("runs.mjs: SESSIONS 写者函数遵守 ifMissing / 5000 条 FIFO 上限，rememberSession 写盘失败记路径告警", () => {
  const backup = [...SESSIONS.entries()];
  try {
    SESSIONS.clear();
    assert.equal(upsertSessionRecord("", { id: "x" }), false);
    assert.equal(upsertSessionRecord("s1", { id: "s1", title: "first" }, { ifMissing: true }), true);
    assert.equal(upsertSessionRecord("s1", { id: "s1", title: "second" }, { ifMissing: true }), false);
    assert.equal(SESSIONS.get("s1")?.title, "first");
    assert.equal(upsertSessionRecord("s1", { id: "s1", title: "updated" }), true);
    assert.equal(SESSIONS.get("s1")?.title, "updated");

    // 超过 5000 条时 FIFO 淘汰最早条目
    for (let i = 0; i < 5005; i++) {
      upsertSessionRecord(`fifo-${i}`, { id: `fifo-${i}` });
    }
    assert.equal(SESSIONS.size, 5000);
    assert.equal(SESSIONS.has("s1"), false);
    assert.equal(SESSIONS.has("fifo-4"), false);
    assert.equal(SESSIONS.has("fifo-5"), true);
    assert.equal(SESSIONS.has("fifo-5004"), true);

    assert.equal(deleteSessionRecord("fifo-5004"), true);
    assert.equal(SESSIONS.has("fifo-5004"), false);
    assert.equal(deleteSessionRecord(""), false);
  } finally {
    SESSIONS.clear();
    for (const [k, v] of backup) SESSIONS.set(k, v);
  }

  // rememberSession 在目标路径为非空目录导致 writeAtomic 返回 false 时记录带路径告警
  const dir = mkTmp("m2-runs-write-fail-");
  try {
    const blocker = path.join(dir, "ccapp-last-session.json");
    fs.mkdirSync(blocker, { recursive: true });
    fs.writeFileSync(path.join(blocker, "keep"), "x");
    const res = runLiveScript(dir, `
      const runs = await import(${JSON.stringify(gwUrl("runs.mjs"))});
      runs.rememberSession("sess-fail-write");
    `);
    assert.equal(res.status, 0, `stderr=${res.stderr}\nstdout=${res.stdout}`);
    assert.match(res.logText, /\[runs\] ⚠️ 写入最近会话失败: .*ccapp-last-session\.json/);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
