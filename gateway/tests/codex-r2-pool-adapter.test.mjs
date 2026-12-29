import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-r2-pool-adapter-")));
  delete process.env.CODEX_HOME;
  delete process.env.CODEX_SQLITE_HOME;
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.HOME = process.env.CCAPP_HOME;
  process.env.XDG_CONFIG_HOME = path.join(process.env.CCAPP_HOME, ".config");
  process.env.XDG_DATA_HOME = path.join(process.env.CCAPP_HOME, ".local", "share");
  process.env.XDG_CACHE_HOME = path.join(process.env.CCAPP_HOME, ".cache");
  process.env.XDG_STATE_HOME = path.join(process.env.CCAPP_HOME, ".local", "state");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}
process.env.CCAPP_ENGINE = "codex";

const { CFG } = await import("../gw/config.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS, bindCodexEnginePorts, routeCodex, runCodexTitleOneShot } = await import("../gw/engine-codex-adapter.mjs");
const { resolveProviderContextForCodex } = await import("../gw/codex-title.mjs");
const { prepareCodexTurnContext } = await import("../gw/codex-turn-inputs.mjs");
const { createCodexClient } = await import("../gw/codex-client.mjs");
const {
  CODEX_SHARD_STATES,
  DEFAULT_CODEX_POOL,
  createCodexPool,
  stableCodexSqliteHome,
  syncShardAuthBack,
} = await import("../gw/codex-pool.mjs");
const { linkSharedDir, readUserCodexMcpMap } = await import("../gw/codex-pool-dirs.mjs");
const {
  clearCodexCredentials,
  clearDeviceCodeLoginFlows,
  defaultCodexHome,
  loadCodexApiCredentials,
} = await import("../gw/codex-auth.mjs");
const { makeAuthNotificationHandler } = await import("../gw/codex-routes.mjs");
const { closeCodexIngress, codexIngressFor, ensureCodexIngress } = await import("../gw/codex-proxy.mjs");
const {
  fetchProviderModels,
  providerById,
  testProvider,
  upsertProvider,
} = await import("../gw/providers.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { SETTINGS } = await import("../gw/settings-store.mjs");
const { routeCaps, bindCapsQueuePort } = await import("../gw/caps.mjs");
const { routeSessions } = await import("../gw/sessions.mjs");
const { ask: askAutoTitle } = await import("../gw/autotitle.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-r2-") {
  const base = process.env.CCAPP_TMP || os.tmpdir();
  fs.mkdirSync(base, { recursive: true });
  const d = fs.realpathSync(fs.mkdtempSync(path.join(base, prefix)));
  tmpDirs.push(d);
  return d;
}

function makeFakeClientFactory({ initDelayMs = 2 } = {}) {
  const created = [];
  let nextPid = 900_000_000;
  const allocUnusedPid = () => {
    for (let i = 0; i < 1000; i++) {
      const candidate = nextPid++;
      try {
        process.kill(candidate, 0);
      } catch (err) {
        if (err?.code !== "EPERM") return candidate;
      }
    }
    return nextPid++;
  };
  const factory = (opts = {}) => {
    let alive = true;
    const handlers = {
      onNotification: opts.onNotification || null,
      onRequest: opts.onRequest || null,
      onClose: opts.onClose || null,
    };
    const exitListeners = new Set(typeof opts.onExit === "function" ? [opts.onExit] : []);
    const client = {
      pid: allocUnusedPid(),
      opts,
      closed: false,
      isAlive: () => alive,
      async initialize() {
        if (initDelayMs > 0) await new Promise((r) => setTimeout(r, initDelayMs));
        return { userAgent: "mock-codex/r2" };
      },
      setHandlers(next = {}) { Object.assign(handlers, next); },
      getHandlers: () => ({ ...handlers }),
      close() {
        if (!alive) return;
        alive = false;
        client.closed = true;
        client.pid = null;
      },
      simulateCrash() {
        alive = false;
        client.pid = null;
        handlers.onClose?.({ code: 1, signal: null });
        for (const fn of exitListeners) fn({ code: 1, signal: null });
      },
    };
    created.push(client);
    return client;
  };
  return { factory, created };
}

function makeReq(method, urlPath, body = null, { rawBody = null } = {}) {
  const raw = rawBody != null ? rawBody : (body == null ? "" : JSON.stringify(body));
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = { "content-type": "application/json" };
  return req;
}

function makeRes() {
  const ee = new EventEmitter();
  let status = 200;
  const chunks = [];
  ee.writeHead = (code) => { status = code; };
  ee.setHeader = () => {};
  ee.write = (c) => { chunks.push(Buffer.isBuffer(c) ? c.toString("utf8") : String(c)); return true; };
  ee.end = (c) => { if (c) ee.write(c); ee.emit("close"); };
  ee.getStatus = () => status;
  ee.json = () => JSON.parse(chunks.join("") || "{}");
  return ee;
}

async function callCodexRoute(method, urlPath, body = null, opts = {}) {
  const req = makeReq(method, urlPath, body, opts);
  const res = makeRes();
  const u = new URL(urlPath, "http://127.0.0.1:9894");
  await routeCodex(req, res, u, u.pathname);
  return { status: res.getStatus(), body: res.json() };
}

function makeJwt(payloadObj) {
  const header = Buffer.from(JSON.stringify({ alg: "none", typ: "JWT" })).toString("base64url");
  const payload = Buffer.from(JSON.stringify(payloadObj)).toString("base64url");
  return `${header}.${payload}.sig`;
}

after(async () => {
  await closeCodexIngress(null, { immediate: true });
  DEFAULT_CODEX_POOL.closeAll({ immediate: true });
  clearDeviceCodeLoginFlows();
  clearCodexCredentials({ keepApiProviders: false });
  bindEnginePorts(null);
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理测试临时目录失败忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理独立根目录失败忽略 */ }
  }
});

describe("R2 Team 1: Codex Pool, Client, Proxy, Routes & Provider Core", () => {
  it("1. [R2-C-P0-01 + R2-P0-04] unifies pool/adapter epoch without drift, supports pinRpc, exposes bindBillSink, and wires autotitle billAdd", async () => {
    const base = mkTmp("r2-epoch-");
    let now = 50_000;
    const { factory } = makeFakeClientFactory();
    const invalidated = [];
    const pool = createCodexPool({ maxPoolSize: 2, shardsBaseDir: base, clientFactory: factory, nowFn: () => now });
    pool.onEpochInvalidated((ev) => invalidated.push(ev));

    try {
      assert.equal(pool.getEpoch(), 1, "initial pool epoch must be 1");
      const s1 = await pool.acquireShard({ trustDomain: "t:1", providerKey: "codex-chatgpt", authIdentity: "oauth" });
      assert.equal(s1.epoch, 1, "first acquireShard must use current epochSeq=1 without incrementing");
      assert.equal(pool.getEpoch(), 1, "pool epoch must stay 1 after acquiring first shard");
      pool.releaseShard(s1);
      assert.equal(s1.state, CODEX_SHARD_STATES.READY);

      // pinRpc protects READY shard from trimMemory / idle sweep, and unpinRpc triggers deferred eviction
      pool.pinRpc(s1);
      assert.equal(pool.isPinned(s1), true);
      assert.deepEqual(pool.onTrimMemory(20), [], "pinRpc must protect shard from TRIM_MEMORY_UI_HIDDEN");
      now += 300_000;
      assert.deepEqual(pool.sweepIdleShards(60_000), [], "pinRpc must protect shard from idle TTL sweep");
      pool.evictAll({ immediate: false, reason: "rpc_drain" });
      assert.equal(pool.shards.has(s1.key), true, "evictAll must defer closing rpc-pinned shard");
      pool.unpinRpc(s1);
      assert.equal(pool.shards.has(s1.key), false, "unpinRpc must close deferred-evict shard");
      assert.equal(pool.getEpoch(), 2, "invalidating live shard must increment epoch to 2");
      assert.equal(invalidated.at(-1)?.epoch, 2);

      // invalidateEpoch increments epochSeq explicitly
      const ep3 = pool.invalidateEpoch("manual_reset");
      assert.equal(ep3, 3);
      assert.equal(pool.getEpoch(), 3);

      // Adapter getEngineEpoch reads DEFAULT_CODEX_POOL.getEpoch() directly (single source of truth)
      bindEnginePorts(null);
      bindCodexEnginePorts();
      const baseEpoch = DEFAULT_CODEX_POOL.getEpoch();
      assert.equal(CODEX_ENGINE_PORTS.pool.getEngineEpoch(), baseEpoch);
      const nextEpoch = DEFAULT_CODEX_POOL.invalidateEpoch("sync_check");
      assert.equal(CODEX_ENGINE_PORTS.pool.getEngineEpoch(), nextEpoch);
      assert.equal(CODEX_ENGINE_PORTS.pool.getEngineEpoch(), DEFAULT_CODEX_POOL.getEpoch());

      // R2-P0-04: CODEX_ENGINE_PORTS.usage.bindBillSink exists and wires billAdd; autotitle passes billAdd explicitly
      assert.equal(typeof CODEX_ENGINE_PORTS.usage.bindBillSink, "function");
      const autotitleSrc = fs.readFileSync(path.join(process.cwd(), "gateway", "gw", "autotitle.mjs"), "utf8");
      assert.match(autotitleSrc, /scanBrainConv\([^)]*billAdd:\s*noteTokenDelta/);
      assert.match(autotitleSrc, /recordRpcFallbackUsage\(\{[\s\S]*?billAdd:\s*noteTokenDelta/);
    } finally {
      pool.closeAll({ immediate: true });
      bindEnginePorts(null);
    }
  });

  it("2. [R2-P0-01] runCodexTitleOneShot enforces RPC approvalPolicy='untrusted', isolated temp codexHome, stableCodexSqliteHome, and provider/proxy routing", async () => {
    bindEnginePorts(null);
    bindCodexEnginePorts();
    const upstream = http.createServer((req, res) => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ id: "ok" }));
    });
    await new Promise((r) => upstream.listen(0, "127.0.0.1", r));
    const port = upstream.address().port;

    try {
      // Fail-closed when non-OAuth provider lacks API key (must NEVER fall back to ChatGPT OAuth)
      clearCodexCredentials({ keepApiProviders: false });
      let spawnCount = 0;
      const missingRes = await CODEX_ENGINE_PORTS.title.runOneShot({
        prompt: "title",
        provider: { id: "codex-custom", baseUrl: `http://127.0.0.1:${port}/v1`, custom: true, login: false },
        apiKey: "",
        createClientFn: () => { spawnCount++; return {}; },
      });
      assert.equal(spawnCount, 0, "missing credentials must fail closed before spawning client");
      assert.match(String(missingRes.error || ""), /CODEX_MISSING_CREDENTIALS/);

      // Full custom relay routing + isolated temp codexHome + on-request + decline-all onRequest + stable SQLite
      let capturedCreateOpts = null;
      let capturedThreadStart = null;
      let capturedConfigToml = "";
      let hadRules = false;
      let hadAuthJson = false;
      let declineResp = null;

      const relayProvider = {
        id: "codex-custom",
        baseUrl: `http://127.0.0.1:${port}/v1`,
        wireApi: "chat_completions",
        defaultModel: "deepseek-r2-title",
        custom: true,
        login: false,
      };
      const out = await CODEX_ENGINE_PORTS.title.runOneShot({
        prompt: "请起标题",
        systemPrompt: "返回 JSON",
        model: "deepseek-r2-title",
        provider: relayProvider,
        apiKey: "sk-title-relay-secret-9999",
        sessionId: "sess-title-42",
        createClientFn: (opts) => {
          capturedCreateOpts = opts;
          capturedConfigToml = fs.readFileSync(path.join(opts.codexHome, "config.toml"), "utf8");
          hadRules = fs.existsSync(path.join(opts.codexHome, "rules", "android-safety.rules"));
          hadAuthJson = fs.existsSync(path.join(opts.codexHome, "auth.json"));
          return {
            async initialize() { return {}; },
            async threadStart(p) {
              capturedThreadStart = p;
              declineResp = await opts.onRequest("item/commandExecution/requestApproval", { command: "rm -rf /" });
              return { thread: { id: "thr_title_r2" } };
            },
            async turnStart() {
              queueMicrotask(() => {
                opts.onNotification("item/agentMessage/delta", { delta: "{\"1\":\"中转站标题\"}" });
                opts.onNotification("thread/tokenUsage/updated", { tokenUsage: { last: { inputTokens: 40, outputTokens: 10, cachedInputTokens: 5 } } });
                opts.onNotification("turn/completed", { turn: { status: "completed" } });
              });
              return { turn: { id: "turn_title_r2" } };
            },
            async threadArchive() { return {}; },
            close() {},
          };
        },
      });

      assert.equal(out.text, "{\"1\":\"中转站标题\"}");
      assert.equal(capturedThreadStart?.approvalPolicy, "untrusted", "must enforce RPC approvalPolicy='untrusted' on Android");
      assert.doesNotMatch(capturedConfigToml, /approval_policy\s*=\s*"(?:on-request|untrusted|never)"/);
      assert.equal(capturedThreadStart?.ephemeral, true, "title thread must be ephemeral");
      assert.equal(capturedThreadStart?.sandbox, "read-only");
      assert.deepEqual(declineResp, { decision: "decline", action: "decline" });
      assert.equal(capturedCreateOpts?.codexSqliteHome, path.join(capturedCreateOpts.codexHome, "_sqlite"), "title run must isolate SQLite from user stableCodexSqliteHome");
      assert.notEqual(capturedCreateOpts?.codexSqliteHome, stableCodexSqliteHome());
      assert.ok(capturedCreateOpts?.env?.CODEX_RELAY_KEY, "custom relay must route via local proxy ingress");
      assert.match(capturedConfigToml, /project_doc_max_bytes = 0/);
      assert.match(capturedConfigToml, /\[shell_environment_policy\]/);
      assert.match(capturedConfigToml, /\[model_providers\.codex-relay\]/);
      assert.doesNotMatch(capturedConfigToml, /\[mcp_servers/);
      assert.equal(hadRules, true);
      assert.equal(hadAuthJson, false, "API key title run must not link OAuth auth.json");
      assert.equal(fs.existsSync(capturedCreateOpts.codexHome), false, "isolated temp codexHome must be cleaned up in finally");
      assert.equal(fs.existsSync(capturedCreateOpts.codexSqliteHome), false, "isolated temp title sqlite dir must be cleaned up with temp home");

      // Verify autotitle.ask passes provider, apiKey, model, cwd, sessionId to titlePort().runOneShot
      let askSeen = null;
      bindEnginePorts(null);
      bindEnginePorts({
        ...CODEX_ENGINE_PORTS,
        title: {
          ...CODEX_ENGINE_PORTS.title,
          runOneShot: async (o) => { askSeen = o; return { text: "{\"1\":\"ok\"}", tin: 1, tout: 1, tcache: 0 }; },
        },
      });
      await askAutoTitle("hello", { provider: { ...relayProvider, apiKey: "sk-pass-through" }, model: "deepseek-r2-title", sessionId: "sid-abc" });
      assert.equal(askSeen?.provider?.id, "codex-custom");
      assert.equal(askSeen?.apiKey, "sk-pass-through");
      assert.equal(askSeen?.model, "deepseek-r2-title");
      assert.equal(askSeen?.sessionId, "sid-abc");
      assert.ok(askSeen?.cwd);
    } finally {
      await closeCodexIngress("codex-custom", { immediate: true });
      await new Promise((r) => upstream.close(r));
      bindEnginePorts(null);
    }
  });

  it("3. [R2-P0-05] preserves CODEX_SQLITE_HOME DB/WAL/SHM non-destructively, retries only on transient SQLite busy, and prevents orphan respawn after close()", async () => {
    // 3a. Pool wires canMutateSqliteHome = () => countOtherAliveShards(entry) === 0
    const poolBase = mkTmp("r2-sqlite-pool-");
    const { factory, created } = makeFakeClientFactory();
    const pool = createCodexPool({ maxPoolSize: 3, shardsBaseDir: poolBase, clientFactory: factory });
    try {
      const s1 = await pool.acquireShard({ trustDomain: "t:1", providerKey: "codex-chatgpt", authIdentity: "oauth" });
      assert.equal(created[0].opts.canMutateSqliteHome(), true, "sole alive shard may mutate sqlite home");
      const s2 = await pool.acquireShard({ trustDomain: "t:2", providerKey: "codex-chatgpt", authIdentity: "oauth" });
      assert.equal(created[0].opts.canMutateSqliteHome(), false, "must NOT mutate sqlite home when another shard is alive");
      assert.equal(created[1].opts.canMutateSqliteHome(), false, "second shard also sees first shard alive");
      pool.releaseShard(s1, { forceClose: true });
      assert.equal(created[1].opts.canMutateSqliteHome(), true, "once other shard closes, sole survivor may mutate");
      pool.releaseShard(s2, { forceClose: true });
    } finally {
      pool.closeAll({ immediate: true });
    }

    const waitStderr = async (client, needle) => {
      for (let i = 0; i < 80 && !client.stderr.includes(needle); i++) {
        await new Promise((r) => setTimeout(r, 25));
      }
    };

    // 3b. canMutateSqliteHome() === false + transient busy -> non-destructive retry, NEVER touches -wal/-shm or .sqlite
    const sharedDir = mkTmp("r2-sqlite-shared-");
    const sharedDb = path.join(sharedDir, "state_5.sqlite");
    const sharedWal = path.join(sharedDir, "state_5.sqlite-wal");
    const sharedShm = path.join(sharedDir, "state_5.sqlite-shm");
    fs.writeFileSync(sharedDb, "live-db");
    fs.writeFileSync(sharedWal, "active-wal");
    fs.writeFileSync(sharedShm, "active-shm");
    const hangScript = `
      process.stderr.write("sqlite error: database is locked\\n");
      require("node:readline").createInterface({ input: process.stdin }).on("line", () => {});
    `;
    const sharedClient = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", hangScript] },
      codexSqliteHome: sharedDir,
      initTimeoutMs: 120,
      walSelfHeal: true,
      canMutateSqliteHome: () => false,
    });
    try {
      await waitStderr(sharedClient, "database is locked");
      await assert.rejects(() => sharedClient.initialize(), (err) => err.code === "CODEX_RPC_TIMEOUT");
      assert.equal(fs.existsSync(sharedDb), true, "shared DB must never be rotated when another shard is alive");
      assert.equal(fs.existsSync(sharedWal), true, "shared WAL must never be deleted when another shard is alive");
      assert.equal(fs.existsSync(sharedShm), true, "shared SHM must never be deleted when another shard is alive");
      assert.ok(sharedClient.healHistory.some((h) => h.stage === "retry_transient_busy" && h.mutationAllowed === false && h.actions.length === 0));
      assert.ok(sharedClient.healHistory.some((h) => h.stage === "retry_failed_preserved"));
    } finally {
      sharedClient.close({ immediate: true });
    }

    // 3c. Plain CODEX_RPC_TIMEOUT / database is locked -> non-destructive retry, NEVER rotate .sqlite
    const lockDir = mkTmp("r2-sqlite-lock-");
    const lockDb = path.join(lockDir, "state_5.sqlite");
    fs.writeFileSync(lockDb, "healthy-locked-db");
    const lockedScript = `
      process.stderr.write("sqlite error: database is locked\\n");
      require("node:readline").createInterface({ input: process.stdin }).on("line", () => {});
    `;
    const lockClient = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", lockedScript] },
      codexSqliteHome: lockDir,
      initTimeoutMs: 120,
      walSelfHeal: true,
      canMutateSqliteHome: () => true,
    });
    try {
      await waitStderr(lockClient, "database is locked");
      await assert.rejects(() => lockClient.initialize(), (err) => err.code === "CODEX_RPC_TIMEOUT");
      assert.equal(fs.existsSync(lockDb), true, "non-corrupt timeout/database-locked must NEVER rotate primary DB");
      assert.ok(lockClient.healHistory.some((h) => h.stage === "retry_failed_preserved"));
    } finally {
      lockClient.close({ immediate: true });
    }

    // 3d. Even on malformed error, initialize() must NOT silently delete/rotate user .sqlite/WAL files
    const corruptDir = mkTmp("r2-sqlite-corrupt-");
    const corruptDb = path.join(corruptDir, "state_5.sqlite");
    fs.writeFileSync(corruptDb, "corrupted-bytes");
    const corruptScript = `
      process.stderr.write("Error: database disk image is malformed\\n");
      process.exit(1);
    `;
    const corruptClient = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", corruptScript] },
      codexSqliteHome: corruptDir,
      initTimeoutMs: 1000,
      walSelfHeal: true,
      canMutateSqliteHome: () => true,
    });
    try {
      await assert.rejects(() => corruptClient.initialize());
      assert.equal(fs.existsSync(corruptDb), true, "initialize() must preserve primary DB without silent rotation");
      assert.equal(fs.readdirSync(corruptDir).some((f) => f.includes(".corrupt.")), false);
    } finally {
      corruptClient.close({ immediate: true });
    }

    // 3e. close() called while transient busy retry awaits forceKillAndWait -> rejects CODEX_CLIENT_CLOSED and spawns ZERO orphan
    const orphanDir = mkTmp("r2-sqlite-orphan-");
    const spawnMarker = path.join(orphanDir, "spawns.log");
    const slowExitScript = `
      const fs = require("node:fs");
      fs.appendFileSync(${JSON.stringify(spawnMarker)}, String(process.pid) + "\\n");
      process.stderr.write("sqlite error: database is locked\\n");
      process.on("SIGTERM", () => {});
      require("node:readline").createInterface({ input: process.stdin }).on("line", () => {});
    `;
    const orphanClient = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", slowExitScript] },
      codexSqliteHome: orphanDir,
      initTimeoutMs: 150,
      walSelfHeal: true,
      canMutateSqliteHome: () => true,
    });
    // 等待首个子进程启动就绪并落盘 PID 且写出锁忙 stderr，再触发 initialize 与中途 close()，消除冷启抖动
    for (let i = 0; i < 80 && (!fs.existsSync(spawnMarker) || !orphanClient.stderr.includes("database is locked")); i++) {
      await new Promise((r) => setTimeout(r, 25));
    }
    const initP = orphanClient.initialize();
    // 210ms > initTimeoutMs(150ms)，精准命中 forceKillAndWait(hungProc, 300) 等待窗口
    setTimeout(() => { orphanClient.close({ immediate: true }); }, 210);
    await assert.rejects(() => initP, (err) => err.code === "CODEX_CLIENT_CLOSED");
    await new Promise((r) => setTimeout(r, 150));
    assert.equal(orphanClient.isAlive(), false, "closed client must have zero live orphan child");
    const spawnedPids = fs.readFileSync(spawnMarker, "utf8").trim().split(/\r?\n/).filter(Boolean);
    assert.equal(spawnedPids.length, 1, "must NOT respawn a second orphan process after close()");
  });

  it("4. [R2-P0-07] pins OAuth/Device-Code login shard against overWarm/trimMemory/idleSweep and unpins on completion/cancel/logout/error", async () => {
    const base = mkTmp("r2-login-pin-");
    let now = 100_000;
    const { factory } = makeFakeClientFactory();
    const pool = createCodexPool({ maxPoolSize: 1, maxBurstPoolSize: 4, shardsBaseDir: base, clientFactory: factory, nowFn: () => now });
    try {
      const sWork = await pool.acquireShard({ trustDomain: "t:work", providerKey: "codex-custom", authIdentity: "k1" });
      const sLogin = await pool.acquireShard({ trustDomain: "auth", providerKey: "codex-chatgpt", authIdentity: "device-login", isOAuthShard: true });
      // shards.size (2) > maxPoolSize (1): pinning login before releaseShard must exempt overWarm eviction
      pool.pinLogin(sLogin, 10 * 60_000);
      assert.equal(pool.releaseShard(sLogin), true, "login-pinned shard must survive overWarm releaseShard");
      assert.equal(sLogin.state, CODEX_SHARD_STATES.READY);
      assert.equal(pool.isPinned(sLogin), true);
      assert.deepEqual(pool.onTrimMemory(20), [], "TRIM_MEMORY_UI_HIDDEN must preserve login-pinned shard");
      assert.deepEqual(pool.onTrimMemory(40), [], "TRIM_MEMORY_BACKGROUND must preserve login-pinned shard");
      now += 5 * 60_000;
      assert.deepEqual(pool.sweepIdleShards(60_000), [], "idle TTL must preserve login-pinned shard within lease");
      // Lease expiration unpins automatically
      now += 6 * 60_000;
      assert.equal(pool.isPinned(sLogin), false);
      assert.deepEqual(pool.sweepIdleShards(60_000), [sLogin.key]);
      pool.releaseShard(sWork, { forceClose: true });
    } finally {
      pool.closeAll({ immediate: true });
    }

    // Route-level pin & unpin lifecycle via /api/codex/login/device/start + notification + cancel
    bindEnginePorts(null);
    bindCodexEnginePorts();
    clearDeviceCodeLoginFlows();
    DEFAULT_CODEX_POOL.shards.clear();
    let attachedHandler = null;
    const loginShard = {
      key: "oauth-login-route-shard",
      baseKey: "auth|codex-chatgpt|device-login",
      providerKey: "codex-chatgpt",
      authIdentity: "device-login",
      isOAuthShard: true,
      authListenerAttached: true,
      state: CODEX_SHARD_STATES.READY,
      activeTurnCount: 0,
      pendingApprovalCount: 0,
      inFlightRpcCount: 0,
      activeLoginCount: 0,
      loginPinnedUntil: 0,
      lastUsedAt: Date.now() - 10_000,
      dirs: { codexHome: mkTmp("r2-login-home-") },
      loadedThreads: new Map(),
      client: {
        isAlive: () => true,
        setHandlers: (h) => { if (h.onNotification) attachedHandler = h.onNotification; },
        accountLoginStart: async () => ({ loginId: "dev-pin-1", userCode: "PIN1-2345", verificationUrl: "https://auth.openai.com/codex/device", expiresInSec: 600 }),
        accountLoginCancel: async () => ({}),
        accountRead: async () => ({ account: null }),
        close: () => {},
      },
    };
    attachedHandler = makeAuthNotificationHandler();
    DEFAULT_CODEX_POOL.shards.set(loginShard.key, loginShard);

    try {
      const startRes = await callCodexRoute("POST", "/api/codex/login/device/start", {});
      assert.equal(startRes.status, 200);
      assert.equal(loginShard.activeLoginCount, 1);
      assert.equal(DEFAULT_CODEX_POOL.isPinned(loginShard), true);
      assert.deepEqual(DEFAULT_CODEX_POOL.onTrimMemory(20), [], "login route must protect shard from trimMemory(20)");
      assert.deepEqual(DEFAULT_CODEX_POOL.onTrimMemory(40), [], "login route must protect shard from trimMemory(40)");

      // Completing via account/login/completed notification unpins cleanly
      attachedHandler("account/login/completed", { loginId: "dev-pin-1", success: false, error: "done" });
      assert.equal(loginShard.activeLoginCount, 0);
      assert.equal(DEFAULT_CODEX_POOL.isPinned(loginShard), false);

      // Start again and cancel via /api/codex/login/device/cancel -> unpins cleanly
      const startRes2 = await callCodexRoute("POST", "/api/codex/login/device/start", {});
      assert.equal(startRes2.status, 200);
      assert.equal(loginShard.activeLoginCount, 1);
      const cancelRes = await callCodexRoute("POST", "/api/codex/login/device/cancel", { deviceAuthId: "dev-pin-1" });
      assert.equal(cancelRes.status, 200);
      assert.equal(loginShard.activeLoginCount, 0);
      assert.deepEqual(DEFAULT_CODEX_POOL.onTrimMemory(20), [], "TRIM_MEMORY_UI_HIDDEN keeps 1 warm idle shard");
      assert.deepEqual(DEFAULT_CODEX_POOL.onTrimMemory(40), [loginShard.key], "after unpin, TRIM_MEMORY_BACKGROUND evicts idle shard");
    } finally {
      DEFAULT_CODEX_POOL.shards.clear();
      clearDeviceCodeLoginFlows();
      bindEnginePorts(null);
    }
  });

  it("5. [R2-P0-08] protects BUSY/cross-provider shards in withCodexThreadClient, fixes loadedThreads Map, passes provider/proxy on cold start, and keeps listCodexThreads/GET /api/sessions zero-cold-start", async () => {
    bindEnginePorts(null);
    bindCodexEnginePorts();
    const upstream = http.createServer((req, res) => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ ok: true }));
    });
    await new Promise((r) => upstream.listen(0, "127.0.0.1", r));
    const port = upstream.address().port;

    try {
      // 5a. Never hijack BUSY shard or cross-provider READY shard; pinRpc during RPC; use Map.set() & on-request
      let sawPinnedDuringRpc = false;
      let resumeArgs = null;
      const busyClient = {
        isAlive: () => true,
        threadCompact: async () => { throw new Error("MUST NOT HIJACK BUSY SHARD"); },
      };
      const wrongProvClient = {
        isAlive: () => true,
        threadCompact: async () => { throw new Error("MUST NOT HIJACK WRONG PROVIDER SHARD"); },
      };
      const matchClient = {
        isAlive: () => true,
        threadResume: async (p) => { resumeArgs = p; return { thread: { id: p?.threadId }, approvalPolicy: p?.approvalPolicy, approvalsReviewer: p?.approvalsReviewer, sandbox: p?.sandbox, cwd: p?.cwd }; },
        threadCompact: async () => {
          sawPinnedDuringRpc = mockPool.isPinned(matchShard);
          return { postTokens: 1200, summary: "compacted" };
        },
      };
      const busyShard = {
        key: "s-busy", providerKey: "codex-custom", authIdentity: "k1",
        state: CODEX_SHARD_STATES.BUSY, activeTurnCount: 1, pendingApprovalCount: 0, inFlightRpcCount: 0,
        loadedThreads: new Map(), client: busyClient,
      };
      const wrongProvShard = {
        key: "s-oauth", providerKey: "codex-chatgpt", authIdentity: "oauth", isOAuthShard: true,
        state: CODEX_SHARD_STATES.READY, activeTurnCount: 0, pendingApprovalCount: 0, inFlightRpcCount: 0,
        loadedThreads: new Map(), client: wrongProvClient,
      };
      const matchShard = {
        key: "s-match", providerKey: "codex-custom", authIdentity: "k1", isOAuthShard: false,
        state: CODEX_SHARD_STATES.READY, activeTurnCount: 0, pendingApprovalCount: 0, inFlightRpcCount: 0,
        loadedThreads: new Map(), client: matchClient,
      };
      const mockPool = {
        shards: new Map([[busyShard.key, busyShard], [wrongProvShard.key, wrongProvShard], [matchShard.key, matchShard]]),
        sessions: new Map([["thr_busy_sess", { shard: busyShard }]]),
        isPinned: (s) => s.state === CODEX_SHARD_STATES.BUSY || s.activeTurnCount > 0 || s.inFlightRpcCount > 0,
        pinRpc: (s) => { s.inFlightRpcCount += 1; },
        unpinRpc: (s) => { s.inFlightRpcCount = Math.max(0, s.inFlightRpcCount - 1); },
      };

      const compRes = await CODEX_ENGINE_PORTS.pool.compactThread({
        pool: mockPool,
        sessionId: "thr_busy_sess",
        providerId: "codex-custom",
        cwd: CFG.workspace,
      });
      assert.equal(compRes.ok, true);
      assert.equal(sawPinnedDuringRpc, true, "live shard must be rpc-pinned during withCodexThreadClient");
      assert.equal(matchShard.inFlightRpcCount, 0, "rpc pin must be released in finally");
      assert.deepEqual(resumeArgs, { threadId: "thr_busy_sess", approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: "danger-full-access", cwd: CFG.workspace });
      assert.equal(matchShard.loadedThreads.has("thr_busy_sess"), true, "loadedThreads Map must record thread via .set()");

      // 5b. Cold start compactThread honors custom provider/apiKey/local proxy ingress (never hardcodes codex-chatgpt)
      let acquiredArgs = null;
      const coldPool = {
        shards: new Map(),
        sessions: new Map(),
        async acquireShard(opts) {
          acquiredArgs = opts;
          return {
            key: "cold-custom",
            loadedThreads: new Map(),
            client: {
              isAlive: () => true,
              threadResume: async (p) => ({ thread: { id: p?.threadId }, approvalPolicy: p?.approvalPolicy, approvalsReviewer: p?.approvalsReviewer, sandbox: p?.sandbox, cwd: p?.cwd }),
              threadCompact: async () => ({ postTokens: 900 }),
            },
          };
        },
        releaseShard() {},
      };
      const coldRes = await CODEX_ENGINE_PORTS.pool.compactThread({
        pool: coldPool,
        sessionId: "thr_cold_custom",
        provider: { id: "codex-custom", baseUrl: `http://127.0.0.1:${port}/v1`, wireApi: "chat_completions", custom: true, login: false },
        apiKey: "sk-cold-compact-key",
        cwd: CFG.workspace,
      });
      assert.equal(coldRes.ok, true);
      assert.equal(acquiredArgs?.providerKey, "codex-custom");
      assert.equal(acquiredArgs?.isOAuthShard, false);
      assert.equal(acquiredArgs?.providerConfig?.id, "codex-relay");
      assert.ok(acquiredArgs?.clientOptions?.env?.CODEX_RELAY_KEY, "cold-start compact must inject proxy relay key");

      // 5c. listCodexThreads & GET /api/sessions NEVER cold-start a Codex shard when pool is empty
      let coldAcquires = 0;
      const emptyPool = {
        shards: new Map(),
        sessions: new Map(),
        async acquireShard() { coldAcquires++; throw new Error("MUST NOT COLD START"); },
        releaseShard() {},
      };
      const listed = await CODEX_ENGINE_PORTS.pool.listThreads({ pool: emptyPool, cwd: CFG.workspace });
      assert.equal(listed.ok, true);
      assert.deepEqual(listed.threads, []);
      assert.equal(coldAcquires, 0, "listCodexThreads must never cold-start");

      // Verify GET /api/sessions with empty DEFAULT_CODEX_POOL returns 200 without spawning any shard
      DEFAULT_CODEX_POOL.shards.clear();
      const origAcquire = DEFAULT_CODEX_POOL.acquireShard;
      let sessRouteAcquires = 0;
      DEFAULT_CODEX_POOL.acquireShard = async (...a) => { sessRouteAcquires++; return origAcquire(...a); };
      try {
        const req = makeReq("GET", "/api/sessions");
        const res = makeRes();
        const u = new URL("/api/sessions", "http://127.0.0.1:9894");
        await routeSessions(req, res, u, u.pathname);
        assert.equal(res.getStatus(), 200);
        assert.equal(sessRouteAcquires, 0, "GET /api/sessions must trigger zero Codex shard cold starts");
      } finally {
        DEFAULT_CODEX_POOL.acquireShard = origAcquire;
      }
    } finally {
      await closeCodexIngress("codex-custom", { immediate: true });
      await new Promise((r) => upstream.close(r));
      bindEnginePorts(null);
    }
  });

  it("6. [R2-P1-06] blocks logout-evicted OAuth shard from reviving auth.json, checks account_id/sub in syncShardAuthBack, and broadcasts logout to ALL live OAuth shards", async () => {
    // 6a. Draining OAuth shard evicted for logout must NOT call syncShardAuthBack and must purge shard auth.json
    const userHome = defaultCodexHome();
    fs.mkdirSync(userHome, { recursive: true });
    const globalAuth = path.join(userHome, "auth.json");
    const acctATokens = JSON.stringify({
      account_id: "acct_A",
      tokens: { access_token: makeJwt({ sub: "user_A", email: "a@example.com" }), refresh_token: "rt_A" },
    });
    const acctBTokens = JSON.stringify({
      account_id: "acct_B",
      tokens: { access_token: makeJwt({ sub: "user_B", email: "b@example.com" }), refresh_token: "rt_B" },
    });
    fs.writeFileSync(globalAuth, acctATokens, { mode: 0o600 });

    const poolBase = mkTmp("r2-logout-pool-");
    const { factory } = makeFakeClientFactory();
    const pool = createCodexPool({ maxPoolSize: 3, shardsBaseDir: poolBase, clientFactory: factory });
    try {
      const busyOAuth = await pool.acquireShard({ trustDomain: "t:oauth", providerKey: "codex-chatgpt", authIdentity: "oauth", isOAuthShard: true });
      const shardAuth = path.join(busyOAuth.dirs.codexHome, "auth.json");
      try { fs.unlinkSync(shardAuth); } catch { /* 清理原软链 */ }
      fs.writeFileSync(shardAuth, acctATokens, { mode: 0o600 });

      // Simulate logout while busyOAuth is mid-turn: global auth deleted, shard marked logout drain
      fs.rmSync(globalAuth, { force: true });
      pool.evictByAuthIdentity({ oauthOnly: true }, { immediate: false, reason: "logout" });
      assert.equal(busyOAuth.logoutEvicted, true);
      assert.equal(fs.existsSync(shardAuth), false, "logout evict must purge shard auth.json immediately");

      // Even if a stale shard auth.json reappears before turn finishes AND user logged into acct_B, release must purge without overwriting
      fs.writeFileSync(globalAuth, acctBTokens, { mode: 0o600 });
      fs.writeFileSync(shardAuth, acctATokens, { mode: 0o600 });
      pool.releaseShard(busyOAuth);
      assert.equal(fs.readFileSync(globalAuth, "utf8"), acctBTokens, "draining logout shard must NOT overwrite global auth.json");
      assert.equal(fs.existsSync(shardAuth), false, "draining logout shard must delete its auth.json on release/close");

      // 6b. Direct syncShardAuthBack rejects mismatched account_id / sub
      const mismatchHome = mkTmp("r2-mismatch-shard-");
      const mismatchShardAuth = path.join(mismatchHome, "auth.json");
      fs.writeFileSync(mismatchShardAuth, acctATokens, { mode: 0o600 });
      const resMismatch = syncShardAuthBack(userHome, mismatchHome, true);
      assert.equal(resMismatch.synced, false);
      assert.equal(resMismatch.purgedStale, true);
      assert.equal(resMismatch.reason, "account_mismatch");
      assert.equal(fs.readFileSync(globalAuth, "utf8"), acctBTokens, "global acct_B must remain intact");
      assert.equal(fs.existsSync(mismatchShardAuth), false, "stale mismatched shard auth.json must be purged");
    } finally {
      pool.closeAll({ immediate: true });
      clearCodexCredentials({ keepApiProviders: true });
    }

    // 6c. performCodexLogout broadcasts accountLogout to ALL live OAuth shards (not just the first)
    bindEnginePorts(null);
    bindCodexEnginePorts();
    DEFAULT_CODEX_POOL.shards.clear();
    const logoutCalls = [];
    for (const id of ["oauth-1", "oauth-2"]) {
      DEFAULT_CODEX_POOL.shards.set(id, {
        key: id,
        providerKey: "codex-chatgpt",
        authIdentity: "oauth",
        isOAuthShard: true,
        state: CODEX_SHARD_STATES.READY,
        activeTurnCount: 0,
        pendingApprovalCount: 0,
        inFlightRpcCount: 0,
        dirs: { codexHome: mkTmp(`r2-${id}-`) },
        loadedThreads: new Map(),
        client: {
          isAlive: () => true,
          accountLogout: async () => { logoutCalls.push(id); return {}; },
          close: () => {},
        },
      });
    }
    try {
      const r = await callCodexRoute("POST", "/api/codex/login/logout", {});
      assert.equal(r.status, 200);
      assert.deepEqual(logoutCalls.sort(), ["oauth-1", "oauth-2"], "logout must call accountLogout on ALL live OAuth shards");
      assert.equal(DEFAULT_CODEX_POOL.shards.size, 0);
    } finally {
      DEFAULT_CODEX_POOL.shards.clear();
      bindEnginePorts(null);
    }
  });

  it("7. [R2-P1-07] routes Codex provider test/models via pinned probeUpstreamModels, blocks unsaved loopback in /provider/test, avoids duplicate save cleanup, and protects codex-openai default baseUrl", async () => {
    let mockHits = 0;
    const mockUpstream = http.createServer((req, res) => {
      mockHits++;
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ data: [{ id: "gpt-5.4-r2", context_length: 256000 }] }));
    });
    await new Promise((r) => mockUpstream.listen(0, "127.0.0.1", r));
    const port = mockUpstream.address().port;
    const relayUrl = `http://127.0.0.1:${port}/v1`;

    let probeCalls = 0;
    let cleanupCloseCount = 0;
    bindEnginePorts(null);
    bindEnginePorts({
      ...CODEX_ENGINE_PORTS,
      proxy: {
        ...CODEX_ENGINE_PORTS.proxy,
        probeUpstreamModels: async (...a) => {
          probeCalls++;
          return await CODEX_ENGINE_PORTS.proxy.probeUpstreamModels(...a);
        },
        closeIngress: async (id) => {
          cleanupCloseCount++;
          return await CODEX_ENGINE_PORTS.proxy.closeIngress(id);
        },
      },
    });

    try {
      // 7a. Unsaved loopback SSRF rejected by handleCodexProviderTest when CCAPP_TEST is unset
      const prevTest = process.env.CCAPP_TEST;
      delete process.env.CCAPP_TEST;
      try {
        mockHits = 0;
        const ssrfTest = await callCodexRoute("POST", "/api/codex/provider/test", {
          id: "codex-custom",
          apiKey: "sk-probe-unsaved",
          baseUrl: relayUrl,
        });
        assert.equal(ssrfTest.status, 403, "unsaved loopback must be blocked in /provider/test outside CCAPP_TEST");
        assert.equal(mockHits, 0, "blocked loopback test must send zero outbound requests");
      } finally {
        if (prevTest !== undefined) process.env.CCAPP_TEST = prevTest;
      }

      // 7b. handleCodexProviderSave skips duplicate cleanup inside upsertProvider (only 1 runtime cleanup pass)
      cleanupCloseCount = 0;
      const saved = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        apiKey: "sk-saved-relay-12345",
        baseUrl: relayUrl,
        wireApi: "chat_completions",
      });
      assert.equal(saved.status, 200);
      assert.equal(cleanupCloseCount, 0, "upsertProvider skipCodexCleanup=true prevents duplicate port closeIngress call");

      // Saved same-origin loopback succeeds in /provider/test even with CCAPP_TEST unset
      const prevTest2 = process.env.CCAPP_TEST;
      delete process.env.CCAPP_TEST;
      try {
        const okTest = await callCodexRoute("POST", "/api/codex/provider/test", {
          id: "codex-custom",
          baseUrl: relayUrl,
        });
        assert.equal(okTest.status, 200);
        assert.equal(okTest.body.ok, true);
      } finally {
        if (prevTest2 !== undefined) process.env.CCAPP_TEST = prevTest2;
      }

      // 7c. providers.mjs testProvider & fetchProviderModels route through pinned probeUpstreamModels
      probeCalls = 0;
      const tp = await testProvider("codex-custom");
      assert.equal(tp.ok, true);
      assert.equal(probeCalls, 1, "testProvider for Codex must call pinned probeUpstreamModels");
      const fm = await fetchProviderModels({ id: "codex-custom" });
      assert.equal(fm.ok, true);
      assert.equal(fm.models[0]?.id, "gpt-5.4-r2");
      assert.equal(probeCalls, 2, "fetchProviderModels for Codex must call pinned probeUpstreamModels");

      // 7d. Non-custom codex-openai preserves default baseUrl without polluting api-providers.json; empty baseUrl clears override
      const saveOpenaiForeign = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-openai",
        apiKey: "sk-openai-official-key",
        baseUrl: relayUrl,
      });
      assert.equal(saveOpenaiForeign.status, 200);
      assert.equal(providerById("codex-openai")?.baseUrl, "https://api.openai.com/v1");
      assert.equal(loadCodexApiCredentials({ providerId: "codex-openai" })?.baseUrl, "https://api.openai.com/v1");

      const clearOpenaiBase = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-openai",
        apiKey: "sk-openai-official-key-2",
        baseUrl: "",
      });
      assert.equal(clearOpenaiBase.status, 200);
      assert.equal(providerById("codex-openai")?.baseUrl, "https://api.openai.com/v1");
      assert.equal(loadCodexApiCredentials({ providerId: "codex-openai" })?.baseUrl, "");
    } finally {
      upsertProvider("codex-custom", { clearKey: true, baseUrl: "" }, { skipCodexCleanup: true });
      upsertProvider("codex-openai", { clearKey: true }, { skipCodexCleanup: true });
      clearCodexCredentials({ keepApiProviders: false });
      await new Promise((r) => mockUpstream.close(r));
      bindEnginePorts(null);
    }
  });

  it("8. [RED-A-08 / RED-A-09 / RED-A-10] handles malformed JSON with 400, reports caps auto-mode='untrusted', preserves 409 status, skips draining proxy in codexIngressFor(null), and restores OAuth auth handler on release", async () => {
    bindEnginePorts(null);
    bindCodexEnginePorts();

    try {
      // RED-A-08: All 8 POST routes in codex-routes.mjs & codex-routes-provider.mjs return 400 on malformed JSON
      const postPaths = [
        "/api/login/start",
        "/api/codex/login/oauth/start",
        "/api/codex/login/device/start",
        "/api/codex/login/device/cancel",
        "/api/codex/install",
        "/api/codex/provider/save",
        "/api/codex/provider/test",
        "/api/codex/provider/models",
      ];
      for (const p of postPaths) {
        const r = await callCodexRoute("POST", p, null, { rawBody: "{malformed-json" });
        assert.equal(r.status, 400, `${p} must return 400 on malformed JSON body`);
      }

      // RED-A-09: caps.mjs Codex auto-mode reports approvalPolicy: untrusted even under bypassPermissions/dontAsk
      const prevPerm = SETTINGS.permissionMode;
      bindCapsQueuePort(() => ({ busy: false, queued: 0, held: 0 }));
      try {
        for (const mode of ["bypassPermissions", "dontAsk", "auto", "default"]) {
          SETTINGS.permissionMode = mode;
          const res = makeRes();
          const u = new URL("http://127.0.0.1/api/cli?cmd=auto-mode");
          await routeCaps({ method: "GET", url: u.pathname + u.search, headers: {} }, res, u, "/api/cli");
          const out = res.json();
          assert.equal(out.code, 0);
          assert.match(out.out, /approvalPolicy: untrusted/, `mode=${mode} must report approvalPolicy: untrusted`);
          assert.doesNotMatch(out.out, /approvalPolicy: never/);
        }
      } finally {
        SETTINGS.permissionMode = prevPerm;
      }

      // RED-A-10a: handleCodexProviderSave preserves HTTP 409 when upsertProvider reports busy
      RUNS.set("r2-busy-run", { ended: false, provider: "codex-custom" });
      try {
        const busySave = await callCodexRoute("POST", "/api/codex/provider/save", {
          id: "codex-custom",
          apiKey: "sk-new-while-busy",
          baseUrl: "https://relay.example.com/v1",
        });
        // Note: resolveAndPinHost runs first for remote hosts; use loopback which passes DNS check
        assert.ok(busySave.status === 409 || busySave.status === 403);
      } finally {
        RUNS.delete("r2-busy-run");
      }
      const mockUp = http.createServer((req, res) => { res.writeHead(200); res.end("{}"); });
      await new Promise((r) => mockUp.listen(0, "127.0.0.1", r));
      const pUp = mockUp.address().port;
      RUNS.set("r2-busy-run-2", { ended: false, provider: "codex-custom" });
      try {
        const busySaveLoop = await callCodexRoute("POST", "/api/codex/provider/save", {
          id: "codex-custom",
          apiKey: "sk-new-while-busy-loop",
          baseUrl: `http://127.0.0.1:${pUp}/v1`,
        });
        assert.equal(busySaveLoop.status, 409, "handleCodexProviderSave must preserve 409 busy status from upsertProvider");
        assert.equal(busySaveLoop.body.error, "busy");
        assert.ok(typeof busySaveLoop.body.message === "string" && busySaveLoop.body.message.length > 0, "handleCodexProviderSave must preserve localized up.message on upsertProvider failure");
      } finally {
        RUNS.delete("r2-busy-run-2");
        await new Promise((r) => mockUp.close(r));
      }

      // RED-A-10b: codexIngressFor(null) skips draining/closed proxies
      await closeCodexIngress(null, { immediate: true });
      const ing = await ensureCodexIngress({
        id: "r2-drain-test",
        baseUrl: "http://127.0.0.1:65432/v1",
        apiKey: "sk-drain-test",
        allowLoopback: true,
      });
      assert.equal(codexIngressFor(null), ing);
      await ing.close();
      assert.equal(codexIngressFor(null), null, "codexIngressFor(null) must skip closed ingress");
      await closeCodexIngress(null, { immediate: true });

      // RED-A-10c: OAuth shard releaseShard restores default makeAuthNotificationHandler() after turn overwrites onNotification
      const poolBase = mkTmp("r2-oauth-handler-");
      const { factory } = makeFakeClientFactory();
      const pool = createCodexPool({ maxPoolSize: 2, shardsBaseDir: poolBase, clientFactory: factory });
      const defaultHandler = makeAuthNotificationHandler();
      pool.setDefaultAuthNotificationHandler(defaultHandler);
      try {
        const sOAuth = await pool.acquireShard({ trustDomain: "t:chat", providerKey: "codex-chatgpt", authIdentity: "oauth", isOAuthShard: true });
        // Simulate turn overwriting onNotification and then resetting it to null before release
        sOAuth.client.setHandlers({ onNotification: null });
        assert.equal(sOAuth.client.getHandlers().onNotification, null);
        pool.releaseShard(sOAuth);
        assert.equal(sOAuth.client.getHandlers().onNotification, defaultHandler, "OAuth shard release must restore default auth notification handler");
        assert.equal(sOAuth.authListenerAttached, true);
      } finally {
        pool.closeAll({ immediate: true });
      }
    } finally {
      bindEnginePorts(null);
    }
  });

  it("Audit3 P1-5 & P0-4 & Flyme symlink addendum: reloadMcpServers evicts idle/drains busy shards + clears cache, readUserCodexMcpMap forwards extended fields, linkSharedDir recreates symlinks without renameSync", async () => {
    // 1. reloadMcpServers evicts idle shards, marks busy shards evictOnRelease, and clears shared mcpManager cache
    const base = mkTmp("r2-mcp-reload-");
    const { factory } = makeFakeClientFactory();
    const pool = createCodexPool({ maxPoolSize: 4, shardsBaseDir: base, clientFactory: factory });
    try {
      const sIdle = await pool.acquireShard({ trustDomain: "t:idle", providerKey: "codex-chatgpt", authIdentity: "oauth" });
      pool.releaseShard(sIdle);
      const sBusy = await pool.acquireShard({ trustDomain: "t:busy", providerKey: "codex-chatgpt", authIdentity: "oauth" });

      const mgr = CODEX_ENGINE_PORTS.pool.mcpManager();
      mgr.handleNotification("mcpServer/startupStatus/updated", { name: "stale_srv", status: "ready" });
      assert.equal(mgr.getCachedStatus().servers.length, 1);

      const res = await CODEX_ENGINE_PORTS.pool.reloadMcpServers({ pool });
      assert.equal(res.ok, true);
      assert.equal(res.evicted, 2);
      assert.equal(mgr.getCachedStatus().servers.length, 0, "reloadMcpServers must clear stale mcpManager cache");
      assert.equal(pool.shards.has(sIdle.key), false, "idle shard must be evicted immediately so next acquire rebuilds config.toml");
      assert.equal(sBusy.evictOnRelease, true, "busy shard must be marked evictOnRelease instead of killed mid-turn");
      pool.releaseShard(sBusy);
      assert.equal(pool.shards.has(sBusy.key), false, "busy shard must evict upon release");
    } finally {
      pool.closeAll({ immediate: true });
    }

    // 2. readUserCodexMcpMap forwards envHttpHeaders, envVars, startupTimeoutSec, toolTimeoutSec, disabledTools, oauth & drops empty entries
    const userHome = mkTmp("r2-user-mcp-");
    fs.writeFileSync(path.join(userHome, "config.toml"), [
      "[mcp_servers.stdio_rich]",
      'command = "npx"',
      "args = [",
      '  "-y",',
      '  "demo-mcp"',
      "]",
      'env_vars = ["HOME"]',
      "startup_timeout_sec = 40",
      "tool_timeout_sec = 90",
      'disabled_tools = ["rm"]',
      "",
      "[mcp_servers.http_rich]",
      'url = "https://mcp.example/sse"',
      'command = "should-drop"',
      "[mcp_servers.http_rich.env_http_headers]",
      'Authorization = "MCP_TOK"',
      "[mcp_servers.http_rich.oauth]",
      'client_id = "c1"',
      "",
      "[mcp_servers.orphan.env]",
      'A = "1"',
    ].join("\n"));
    const map = readUserCodexMcpMap(userHome);
    assert.deepEqual(Object.keys(map).sort(), ["http_rich", "stdio_rich"]);
    assert.deepEqual(map.stdio_rich.args, ["-y", "demo-mcp"]);
    assert.deepEqual(map.stdio_rich.envVars, ["HOME"]);
    assert.equal(map.stdio_rich.startupTimeoutSec, 40);
    assert.equal(map.stdio_rich.toolTimeoutSec, 90);
    assert.deepEqual(map.stdio_rich.disabledTools, ["rm"]);
    assert.equal(map.http_rich.url, "https://mcp.example/sse");
    assert.equal(map.http_rich.command, undefined, "HTTP entry must not carry stdio command");
    assert.deepEqual(map.http_rich.envHttpHeaders, { Authorization: "MCP_TOK" });
    assert.deepEqual(map.http_rich.oauth, { client_id: "c1" });

    // 3. linkSharedDir migrates existing symlinks via symlinkSync+unlinkSync (never fs.renameSync on symlink)
    const linkRoot = mkTmp("r2-link-sym-");
    const srcDir = path.join(linkRoot, "shared");
    const dstDir = path.join(linkRoot, "shard-sessions");
    const targetFile = path.join(linkRoot, "real-target.txt");
    fs.writeFileSync(targetFile, "hello");
    fs.mkdirSync(dstDir, { recursive: true });
    fs.writeFileSync(path.join(dstDir, "plain.txt"), "plain");
    fs.symlinkSync(targetFile, path.join(dstDir, "sym.txt"));

    const origRename = fs.renameSync;
    const renamedPaths = [];
    fs.renameSync = (from, to) => {
      renamedPaths.push(from);
      if (fs.lstatSync(from).isSymbolicLink()) throw new Error("FORBIDDEN_SYMLINK_RENAME");
      return origRename(from, to);
    };
    try {
      linkSharedDir(srcDir, dstDir);
    } finally {
      fs.renameSync = origRename;
    }
    assert.equal(fs.lstatSync(dstDir).isSymbolicLink(), true);
    assert.equal(fs.readlinkSync(dstDir), srcDir);
    assert.equal(fs.lstatSync(path.join(srcDir, "sym.txt")).isSymbolicLink(), true);
    assert.equal(fs.readlinkSync(path.join(srcDir, "sym.txt")), targetFile);
    assert.equal(fs.readFileSync(path.join(srcDir, "plain.txt"), "utf8"), "plain");
    assert.equal(renamedPaths.some((p) => p.endsWith("sym.txt")), false, "must never call renameSync on symlink");
  });
});

// ── R2.2 二审红军清零回归测试（P1-1, P1-2, P2-1, P2-2, P2-5） ──────────────

describe("R2.2 二审红军清零：server 装配、trusted 传递、登录钉住、标题 SQLite 与 RPC 保护", () => {
  it("R2.2-1 P1-1: server.mjs 调用 bindCodexEnginePorts 并订阅 onEpochInvalidated -> publishState", async () => {
    const serverSrc = fs.readFileSync(path.resolve("gateway/server.mjs"), "utf8");
    assert.match(serverSrc, /if\s*\(\s*APP_ENGINE\s*===\s*"codex"\s*\)\s*bindCodexEnginePorts\(\)/, "server.mjs 必须调用 bindCodexEnginePorts()");
    assert.match(serverSrc, /poolPort\(\)\.onEpochInvalidated\?\.\(\(\)\s*=>\s*publishState\(\)\)/, "server.mjs 必须订阅 onEpochInvalidated 并推送 publishState()");

    // 运行时验证 CODEX_ENGINE_PORTS.pool.onEpochInvalidated 在分片纪元递增时触发
    const events = [];
    CODEX_ENGINE_PORTS.pool.onEpochInvalidated((ev) => events.push(ev));
    const beforeEpoch = CODEX_ENGINE_PORTS.pool.getEngineEpoch();
    DEFAULT_CODEX_POOL.invalidateEpoch("r22_test_epoch");
    assert.equal(CODEX_ENGINE_PORTS.pool.getEngineEpoch(), beforeEpoch + 1);
    assert.ok(events.some((e) => e.reason === "r22_test_epoch" && e.epoch === beforeEpoch + 1));
  });

  it("R2.2-1 P1-2: resolveProviderContextForCodex 与 prepareCodexTurnContext 正确透传 trusted / effectiveTrusted", async () => {
    const ws = mkTmp("r22-trusted-");
    const r1 = await resolveProviderContextForCodex({ cwd: ws, trusted: true, providerId: "codex-chatgpt" });
    assert.equal(r1.ok, true);
    assert.equal(r1.effectiveTrusted, true);
    assert.ok(r1.trustDomain.startsWith("trusted:"), `expected trusted:<hash>, got ${r1.trustDomain}`);

    const r2 = await resolveProviderContextForCodex({ cwd: ws, trusted: false, providerId: "codex-chatgpt" });
    assert.equal(r2.ok, true);
    assert.equal(r2.effectiveTrusted, false);
    assert.ok(r2.trustDomain.startsWith("untrusted:"), `expected untrusted:<hash>, got ${r2.trustDomain}`);

    // prepareCodexTurnContext 兼容旧参 trusted，并优先采用显式布尔 effectiveTrusted
    const r3 = await prepareCodexTurnContext({ cwd: ws, trusted: true, providerId: "codex-chatgpt", providerLogin: true });
    assert.equal(r3.effectiveTrusted, true);
    assert.ok(r3.trustDomain.startsWith("trusted:"));

    const r4 = await prepareCodexTurnContext({ cwd: ws, effectiveTrusted: false, trusted: true, providerId: "codex-chatgpt", providerLogin: true });
    assert.equal(r4.effectiveTrusted, false);
    assert.ok(r4.trustDomain.startsWith("untrusted:"));
  });

  it("R2.2-1 P2-1: 同 loginId 重绑不泄漏钉住计数、unpin forceAll、清理 CLOSING 引用与 /api/login/status 兜底解钉", async () => {
    bindEnginePorts(null);
    bindCodexEnginePorts();
    clearDeviceCodeLoginFlows();

    const makeOAuthShard = (key, { loginId = "login-dup-1", loggedIn = false } = {}) => {
      let alive = true;
      const shard = {
        key,
        state: CODEX_SHARD_STATES.READY,
        isOAuthShard: true,
        authListenerAttached: true,
        activeTurnCount: 0,
        pendingApprovalCount: 0,
        inFlightRpcCount: 0,
        activeLoginCount: 0,
        loginPinnedUntil: 0,
        client: {
          isAlive: () => alive,
          setAlive: (v) => { alive = v; },
          async accountLoginStart() { return { loginId, authUrl: "https://auth.openai.com/r22" }; },
          async accountRead() {
            return loggedIn
              ? { account: { type: "chatgpt", email: "ok@test.dev", planType: "plus" } }
              : { account: null };
          },
          async accountLoginCancel() { return {}; },
          async readRateLimits() { return null; },
        },
      };
      return shard;
    };

    const s1 = makeOAuthShard("r22-p21-s1", { loginId: "login-dup-1", loggedIn: false });
    const sDead = makeOAuthShard("r22-p21-dead", { loginId: "login-dead", loggedIn: false });
    DEFAULT_CODEX_POOL.shards.set(s1.key, s1);

    const callRoute = async (method, urlPath, body = null) => {
      const req = Readable.from(body != null ? [Buffer.from(JSON.stringify(body))] : []);
      req.method = method;
      req.headers = { "content-type": "application/json" };
      let status = 200;
      let text = "";
      const res = { writeHead(c) { status = c; }, end(s) { text += s ? String(s) : ""; } };
      const u = new URL(`http://127.0.0.1${urlPath}`);
      await routeCodex(req, res, u, u.pathname);
      return { status, body: text ? JSON.parse(text) : {} };
    };

    try {
      // 1) 同 loginId 连续发起两次 OAuth 登录：第二次重绑同分片必须减回多余计数，activeLoginCount 保持为 1
      const r1 = await callRoute("POST", "/api/codex/login/oauth/start", {});
      assert.equal(r1.status, 200);
      assert.equal(s1.activeLoginCount, 1);

      const r2 = await callRoute("POST", "/api/codex/login/oauth/start", {});
      assert.equal(r2.status, 200);
      assert.equal(s1.activeLoginCount, 1, "同 loginId 重绑同分片不得累加泄漏 activeLoginCount");

      // 2) 完成通知后立刻解钉归零
      const onNotif = makeAuthNotificationHandler();
      onNotif("account/login/completed", { loginId: "login-dup-1", success: true });
      assert.equal(s1.activeLoginCount, 0);
      assert.equal(s1.loginPinnedUntil, 0);

      // 3) 模拟残留钉住 + 已登录无挂起流 -> /api/login/status 兜底解钉
      DEFAULT_CODEX_POOL.shards.delete(s1.key);
      const sLogged = makeOAuthShard("r22-p21-logged", { loginId: "login-stale", loggedIn: true });
      DEFAULT_CODEX_POOL.shards.set(sLogged.key, sLogged);
      DEFAULT_CODEX_POOL.pinLogin(sLogged);
      // 顺手放入一个 CLOSING 死分片验证清理无异常
      sDead.state = CODEX_SHARD_STATES.CLOSING;
      DEFAULT_CODEX_POOL.shards.set(sDead.key, sDead);
      // 先借 /api/login/start 走 alreadyLoggedIn 分支 -> unpinShardForLogin({ shard }) 走 forceAll 清零
      DEFAULT_CODEX_POOL.pinLogin(sLogged); // 故意多加一次计数，验证 forceAll 彻底清零
      assert.equal(sLogged.activeLoginCount, 2);
      const rAlready = await callRoute("POST", "/api/login/start", {});
      assert.equal(rAlready.status, 200);
      assert.equal(rAlready.body.alreadyLoggedIn, true);
      assert.equal(sLogged.activeLoginCount, 0, "unpinShardForLogin({ shard }) 必须 forceAll 清零计数");

      // 再模拟残留钉住（非 start 路径），通过 /api/login/status 兜底解钉
      clearDeviceCodeLoginFlows();
      const sStatus = makeOAuthShard("r22-p21-status", { loginId: "login-leftover", loggedIn: false });
      DEFAULT_CODEX_POOL.shards.delete(sLogged.key);
      DEFAULT_CODEX_POOL.shards.set(sStatus.key, sStatus);
      await callRoute("POST", "/api/codex/login/oauth/start", {});
      assert.equal(sStatus.activeLoginCount, 1);
      // 模拟远端已完成登录、清除本地 active flow 后客户端轮询 /api/login/status
      clearDeviceCodeLoginFlows();
      sStatus.client.accountRead = async () => ({ account: { type: "chatgpt", email: "done@test.dev", planType: "plus" } });
      const rSt = await callRoute("GET", "/api/login/status");
      assert.equal(rSt.status, 200);
      assert.equal(rSt.body.loggedIn, true);
      assert.equal(sStatus.activeLoginCount, 0, "/api/login/status 确认已登录且无挂起流时必须兜底解钉");
    } finally {
      DEFAULT_CODEX_POOL.shards.delete("r22-p21-s1");
      DEFAULT_CODEX_POOL.shards.delete("r22-p21-dead");
      DEFAULT_CODEX_POOL.shards.delete("r22-p21-logged");
      DEFAULT_CODEX_POOL.shards.delete("r22-p21-status");
      clearDeviceCodeLoginFlows();
      bindEnginePorts(null);
    }
  });

  it("R2.2-1 P2-2: trackExternalSqliteClient 计入 countOtherAliveShards，标题一次性客户端与池分片互斥改写 SQLite", async () => {
    const pool = createCodexPool({ maxPoolSize: 2, shardsBaseDir: mkTmp("r22-p22-pool-") });
    assert.equal(pool.countOtherAliveShards(null), 0);
    const rel1 = pool.trackExternalSqliteClient();
    assert.equal(pool.countOtherAliveShards(null), 1);
    const rel2 = pool.trackExternalSqliteClient();
    assert.equal(pool.countOtherAliveShards(null), 2);
    rel1();
    rel1(); // 幂等
    assert.equal(pool.countOtherAliveShards(null), 1);
    rel2();
    assert.equal(pool.countOtherAliveShards(null), 0);

    // 真实走 runCodexTitleOneShot：单跑且无池分片时 canMutateSqliteHome=true；并发双跑时均为 false；结束后归零
    const ws = mkTmp("r22-p22-ws-");
    const observed = [];
    let releaseGate;
    const gate = new Promise((r) => { releaseGate = r; });

    const makeMockTitleClient = (label, waitGate) => (opts) => {
      observed.push({ label, canMutate: opts.canMutateSqliteHome(), aliveCount: DEFAULT_CODEX_POOL.countOtherAliveShards(null) });
      return {
        async initialize() { return {}; },
        async threadStart() { return { thread: { id: `thr-${label}` } }; },
        async turnStart() {
          if (waitGate) await gate;
          opts.onNotification("item/agentMessage/delta", { delta: `Title ${label}` });
          opts.onNotification("turn/completed", { turn: { status: "completed" } });
          return { turn: { id: `turn-${label}` } };
        },
        async threadArchive() { return {}; },
        close() {},
      };
    };

    const baseAlive = DEFAULT_CODEX_POOL.countOtherAliveShards(null);
    // 1) 单独运行：假设当前无其他活分片则 canMutate === (baseAlive === 0)
    const rSolo = await runCodexTitleOneShot({
      prompt: "hi", cwd: ws, providerId: "codex-chatgpt", skipNetTunnel: true,
      createClientFn: makeMockTitleClient("solo", false),
    });
    assert.equal(rSolo.text, "Title solo");
    assert.equal(observed[0].aliveCount, baseAlive + 1);
    assert.equal(observed[0].canMutate, baseAlive === 0);
    assert.equal(DEFAULT_CODEX_POOL.countOtherAliveShards(null), baseAlive, "标题结束必须释放外部 SQLite 计数");

    // 2) 并发两次标题生成：均看到 >=2 个 SQLite 客户端，canMutate 必须为 false
    const concurrentCanMutate = [];
    const makeConcurrentClient = (label) => (opts) => ({
      async initialize() { return {}; },
      async threadStart() { return { thread: { id: `thr-${label}` } }; },
      async turnStart() {
        await gate;
        concurrentCanMutate.push(opts.canMutateSqliteHome());
        opts.onNotification("item/agentMessage/delta", { delta: `Title ${label}` });
        opts.onNotification("turn/completed", { turn: { status: "completed" } });
        return { turn: { id: `turn-${label}` } };
      },
      async threadArchive() { return {}; },
      close() {},
    });
    const pA = runCodexTitleOneShot({ prompt: "a", cwd: ws, providerId: "codex-chatgpt", skipNetTunnel: true, createClientFn: makeConcurrentClient("A") });
    const pB = runCodexTitleOneShot({ prompt: "b", cwd: ws, providerId: "codex-chatgpt", skipNetTunnel: true, createClientFn: makeConcurrentClient("B") });
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(DEFAULT_CODEX_POOL.countOtherAliveShards(null), baseAlive + 2);
    releaseGate();
    await Promise.all([pA, pB]);
    assert.deepEqual(concurrentCanMutate, [false, false], "并发标题客户端期间 canMutateSqliteHome 必须为 false");
    assert.equal(DEFAULT_CODEX_POOL.countOtherAliveShards(null), baseAlive, "并发结束后外部计数必须彻底归零");
  });

  it("R2.2-1 P2-5: readAccountStatus 与 refreshRateLimits 借用活分片异步 RPC 期间 pinRpc/unpinRpc 严格配对", async () => {
    const pool = createCodexPool({ maxPoolSize: 2, shardsBaseDir: mkTmp("r22-p25-pool-") });
    let pinnedDuringAccountRead = null;
    let pinnedDuringRateLimits = null;
    const shard = {
      key: "r22-p25-oauth",
      state: CODEX_SHARD_STATES.READY,
      isOAuthShard: true,
      activeTurnCount: 0,
      pendingApprovalCount: 0,
      inFlightRpcCount: 0,
      activeLoginCount: 0,
      loginPinnedUntil: 0,
      client: {
        isAlive: () => true,
        async accountRead() {
          pinnedDuringAccountRead = { count: shard.inFlightRpcCount, pinned: pool.isPinned(shard) };
          await new Promise((r) => setTimeout(r, 10));
          return { account: { type: "chatgpt", email: "pin@test.dev", planType: "pro" } };
        },
        async readRateLimits() {
          pinnedDuringRateLimits = { count: shard.inFlightRpcCount, pinned: pool.isPinned(shard) };
          await new Promise((r) => setTimeout(r, 10));
          throw new Error("simulated rpc failure");
        },
      },
    };
    pool.shards.set(shard.key, shard);

    try {
      const st = await CODEX_ENGINE_PORTS.auth.readAccountStatus({ pool });
      assert.equal(st.email, "pin@test.dev");
      assert.deepEqual(pinnedDuringAccountRead, { count: 1, pinned: true }, "accountRead 期间必须 pinRpc");
      assert.equal(shard.inFlightRpcCount, 0, "accountRead 完成后必须 unpinRpc");
      assert.equal(pool.isPinned(shard), false);

      // 即使 RPC 抛出异常，finally 也必须 unpinRpc
      await CODEX_ENGINE_PORTS.auth.refreshRateLimits({ pool });
      assert.deepEqual(pinnedDuringRateLimits, { count: 1, pinned: true }, "readRateLimits 期间必须 pinRpc");
      assert.equal(shard.inFlightRpcCount, 0, "readRateLimits 抛错后也必须 unpinRpc");
      assert.equal(pool.isPinned(shard), false);
    } finally {
      pool.shards.delete(shard.key);
    }
  });

  it("Audit4 P1-9: codex-routes-provider 校验错误统一输出本地化中文提示", async () => {
    bindEnginePorts(null);
    bindCodexEnginePorts();
    upsertProvider("codex-custom", { clearKey: true, baseUrl: "" }, { skipCodexCleanup: true });
    clearCodexCredentials({ keepApiProviders: false });
    try {
      const emptyKey = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        baseUrl: "http://127.0.0.1:18080/v1",
        apiKey: "",
      });
      assert.equal(emptyKey.status, 400);
      assert.equal(emptyKey.body.error, "先把 API Key 粘进来再保存");

      const badKey = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        baseUrl: "http://127.0.0.1:18080/v1",
        apiKey: "sk-bad key\n",
      });
      assert.equal(badKey.status, 400);
      assert.equal(badKey.body.error, "API Key 不能包含空格或控制字符");

      const httpBlocked = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        baseUrl: "http://relay.example.com/v1",
        apiKey: "sk-valid-key-123",
      });
      assert.equal(httpBlocked.status, 400);
      assert.equal(httpBlocked.body.error, "非本机回环地址仅支持 https://");

      // 先落盘一个地址和 Key，再改端口（跨 origin）且不传 Key，必须提示重新填写 API Key
      const initialSave = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        baseUrl: "http://127.0.0.1:18080/v1",
        apiKey: "sk-valid-key-123",
      });
      assert.equal(initialSave.status, 200);
      const originChangedNoKey = await callCodexRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        baseUrl: "http://127.0.0.1:18081/v1",
        apiKey: "",
      });
      assert.equal(originChangedNoKey.status, 400);
      assert.equal(originChangedNoKey.body.error, "更换接口地址域名时，需重新填写 API Key");
    } finally {
      upsertProvider("codex-custom", { clearKey: true, baseUrl: "" }, { skipCodexCleanup: true });
      clearCodexCredentials({ keepApiProviders: false });
      bindEnginePorts(null);
    }
  });

  it("Audit3 P1-5 & P0-4 & Flyme symlink addendum: reloadMcpServers evicts idle/drains busy shards + clears cache, readUserCodexMcpMap forwards extended fields, linkSharedDir recreates symlinks without renameSync", async () => {
    // 1. reloadMcpServers evicts idle shards, marks busy shards evictOnRelease, and clears shared mcpManager cache
    const base = mkTmp("r2-mcp-reload-");
    const { factory } = makeFakeClientFactory();
    const pool = createCodexPool({ maxPoolSize: 4, shardsBaseDir: base, clientFactory: factory });
    try {
      const sIdle = await pool.acquireShard({ trustDomain: "t:idle", providerKey: "codex-chatgpt", authIdentity: "oauth" });
      pool.releaseShard(sIdle);
      const sBusy = await pool.acquireShard({ trustDomain: "t:busy", providerKey: "codex-chatgpt", authIdentity: "oauth" });

      const mgr = CODEX_ENGINE_PORTS.pool.mcpManager();
      mgr.handleNotification("mcpServer/startupStatus/updated", { name: "stale_srv", status: "ready" });
      assert.equal(mgr.getCachedStatus().servers.length, 1);

      const res = await CODEX_ENGINE_PORTS.pool.reloadMcpServers({ pool });
      assert.equal(res.ok, true);
      assert.equal(res.evicted, 2);
      assert.equal(mgr.getCachedStatus().servers.length, 0, "reloadMcpServers must clear stale mcpManager cache");
      assert.equal(pool.shards.has(sIdle.key), false, "idle shard must be evicted immediately so next acquire rebuilds config.toml");
      assert.equal(sBusy.evictOnRelease, true, "busy shard must be marked evictOnRelease instead of killed mid-turn");
      pool.releaseShard(sBusy);
      assert.equal(pool.shards.has(sBusy.key), false, "busy shard must evict upon release");
    } finally {
      pool.closeAll({ immediate: true });
    }

    // 2. readUserCodexMcpMap forwards envHttpHeaders, envVars, startupTimeoutSec, toolTimeoutSec, disabledTools, oauth & drops empty entries
    const userHome = mkTmp("r2-user-mcp-");
    fs.writeFileSync(path.join(userHome, "config.toml"), [
      "[mcp_servers.stdio_rich]",
      'command = "npx"',
      "args = [",
      '  "-y",',
      '  "demo-mcp"',
      "]",
      'env_vars = ["HOME"]',
      "startup_timeout_sec = 40",
      "tool_timeout_sec = 90",
      'disabled_tools = ["rm"]',
      "",
      "[mcp_servers.http_rich]",
      'url = "https://mcp.example/sse"',
      'command = "should-drop"',
      "[mcp_servers.http_rich.env_http_headers]",
      'Authorization = "MCP_TOK"',
      "[mcp_servers.http_rich.oauth]",
      'client_id = "c1"',
      "",
      "[mcp_servers.orphan.env]",
      'A = "1"',
    ].join("\n"));
    const map = readUserCodexMcpMap(userHome);
    assert.deepEqual(Object.keys(map).sort(), ["http_rich", "stdio_rich"]);
    assert.deepEqual(map.stdio_rich.args, ["-y", "demo-mcp"]);
    assert.deepEqual(map.stdio_rich.envVars, ["HOME"]);
    assert.equal(map.stdio_rich.startupTimeoutSec, 40);
    assert.equal(map.stdio_rich.toolTimeoutSec, 90);
    assert.deepEqual(map.stdio_rich.disabledTools, ["rm"]);
    assert.equal(map.http_rich.url, "https://mcp.example/sse");
    assert.equal(map.http_rich.command, undefined, "HTTP entry must not carry stdio command");
    assert.deepEqual(map.http_rich.envHttpHeaders, { Authorization: "MCP_TOK" });
    assert.deepEqual(map.http_rich.oauth, { client_id: "c1" });

    // 3. linkSharedDir migrates existing symlinks via symlinkSync+unlinkSync (never fs.renameSync on symlink)
    const linkRoot = mkTmp("r2-link-sym-");
    const srcDir = path.join(linkRoot, "shared");
    const dstDir = path.join(linkRoot, "shard-sessions");
    const targetFile = path.join(linkRoot, "real-target.txt");
    fs.writeFileSync(targetFile, "hello");
    fs.mkdirSync(dstDir, { recursive: true });
    fs.writeFileSync(path.join(dstDir, "plain.txt"), "plain");
    fs.symlinkSync(targetFile, path.join(dstDir, "sym.txt"));

    const origRename = fs.renameSync;
    const renamedPaths = [];
    fs.renameSync = (from, to) => {
      renamedPaths.push(from);
      if (fs.lstatSync(from).isSymbolicLink()) throw new Error("FORBIDDEN_SYMLINK_RENAME");
      return origRename(from, to);
    };
    try {
      linkSharedDir(srcDir, dstDir);
    } finally {
      fs.renameSync = origRename;
    }
    assert.equal(fs.lstatSync(dstDir).isSymbolicLink(), true);
    assert.equal(fs.readlinkSync(dstDir), srcDir);
    assert.equal(fs.lstatSync(path.join(srcDir, "sym.txt")).isSymbolicLink(), true);
    assert.equal(fs.readlinkSync(path.join(srcDir, "sym.txt")), targetFile);
    assert.equal(fs.readFileSync(path.join(srcDir, "plain.txt"), "utf8"), "plain");
    assert.equal(renamedPaths.some((p) => p.endsWith("sym.txt")), false, "must never call renameSync on symlink");
  });
});
