import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-pool-conc-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  CODEX_SHARD_STATES,
  createCodexPool,
  shardDirsOf,
  shardKeyOf,
  stableCodexSqliteHome,
} = await import("../gw/codex-pool.mjs");
const { createCodexClient, inspectAndHealSqliteHome } = await import("../gw/codex-client.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-conc-") {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  tmpDirs.push(dir);
  return dir;
}

after(() => {
  for (const d of tmpDirs) fs.rmSync(d, { recursive: true, force: true });
  if (ownTmp) fs.rmSync(ownTmp, { recursive: true, force: true });
});

function makeFakeClientFactory({ initDelayMs = 15, basePid = 41000 } = {}) {
  const created = [];
  let seq = 0;
  const factory = (opts) => {
    const id = ++seq;
    const pid = basePid + id;
    let alive = true;
    let handlers = { onNotification: opts.onNotification, onRequest: opts.onRequest, onClose: opts.onClose };
    const exitListeners = new Set(typeof opts.onExit === "function" ? [opts.onExit] : []);
    const client = {
      id,
      pid,
      opts,
      closeCalls: [],
      isAlive: () => alive,
      getHandlers: () => ({ ...handlers }),
      setHandlers: (next = {}) => { handlers = { ...handlers, ...next }; },
      onExit: (fn) => { if (typeof fn === "function") exitListeners.add(fn); return () => exitListeners.delete(fn); },
      async initialize() {
        if (initDelayMs > 0) await new Promise((r) => setTimeout(r, initDelayMs));
        if (!alive) throw Object.assign(new Error("dead during init"), { code: "CODEX_EXITED" });
        return { userAgent: `fake-${id}` };
      },
      close(closeOpts = {}) {
        client.closeCalls.push(closeOpts);
        alive = false;
      },
      simulateCrash() {
        alive = false;
        handlers.onClose?.({ code: 1, signal: null });
        for (const fn of exitListeners) fn({ code: 1, signal: null });
      },
    };
    created.push(client);
    return client;
  };
  return { factory, created };
}

describe("Codex Pool Concurrency, Privilege Isolation & SQLite Stability", () => {
  it("runs multiple concurrent sessions in the SAME workspace & provider without CODEX_SHARD_BUSY or STARTING trampling", async () => {
    const base = mkTmp("pool-conc-");
    const ws = mkTmp("ws-conc-");
    const { factory, created } = makeFakeClientFactory({ initDelayMs: 35 });
    const pool = createCodexPool({ maxPoolSize: 2, maxBurstPoolSize: 4, shardsBaseDir: base, clientFactory: factory });
    const invalidated = [];
    pool.onEpochInvalidated((ev) => invalidated.push(ev));

    try {
      const common = {
        trustDomain: "trusted:ws1",
        providerKey: "codex-custom",
        authIdentity: "apikey:codex-custom:cfg1",
        cwd: ws,
        trusted: true,
      };

      // 两路同 tick 并发冷启（STARTING 竞态窗口）必须获得各自独立槽位，绝不互相践踏
      const [s1, s2] = await Promise.all([
        pool.acquireShard({ ...common, sessionId: "sess-model-A", model: "deepseek-chat" }),
        pool.acquireShard({ ...common, sessionId: "sess-model-B", model: "deepseek-reasoner" }),
      ]);
      assert.notEqual(s1, s2);
      assert.notEqual(s1.key, s2.key);
      assert.notEqual(s1.dirs.codexHome, s2.dirs.codexHome);
      assert.equal(s1.state, CODEX_SHARD_STATES.BUSY);
      assert.equal(s2.state, CODEX_SHARD_STATES.BUSY);
      assert.equal(s1.activeTurnCount, 1);
      assert.equal(s2.activeTurnCount, 1);
      assert.equal(created.length, 2);

      // 独立回调互不覆盖
      const eventsA = [], eventsB = [];
      s1.client.setHandlers({ onNotification: (m) => eventsA.push(m), onClose: () => eventsA.push("turn_close") });
      s2.client.setHandlers({ onNotification: (m) => eventsB.push(m), onClose: () => eventsB.push("turn_close") });
      s1.client.getHandlers().onNotification("delta_A");
      s2.client.getHandlers().onNotification("delta_B");
      assert.deepEqual(eventsA, ["delta_A"]);
      assert.deepEqual(eventsB, ["delta_B"]);

      // 两个槽位均 BUSY 时再并发第 3 路：分配第 3 个独立槽位，绝不抛 CODEX_SHARD_BUSY
      const s3 = await pool.acquireShard({ ...common, sessionId: "sess-model-C" });
      assert.notEqual(s3.key, s1.key);
      assert.notEqual(s3.key, s2.key);
      assert.equal(s3.activeTurnCount, 1);

      // 温和驱逐不强杀正在跑的 BUSY 分片，仅标记 evictOnRelease，释放后自动收敛关闭
      pool.evictByAuthIdentity({ providerKey: "codex-custom" }, { immediate: false, reason: "provider_save" });
      assert.equal(s1.client.isAlive(), true);
      assert.equal(s1.evictOnRelease, true);
      assert.equal(s2.client.isAlive(), true);
      pool.releaseShard(s1);
      assert.equal(pool.shards.has(s1.key), false);
      pool.releaseShard(s2);
      pool.releaseShard(s3);
      assert.equal(pool.shards.size, 0);

      // 热分片配置指纹：同配置（仅 runId 变化）复用热分片；MCP 变更自动重建写入新 config.toml
      const warm1 = await pool.acquireShard({ ...common, runId: "run_1", mcpServers: { alpha: { command: "echo" } } });
      const ep1 = warm1.epoch;
      pool.releaseShard(warm1);
      assert.equal(warm1.state, CODEX_SHARD_STATES.READY);

      const warm2 = await pool.acquireShard({ ...common, runId: "run_2", mcpServers: { alpha: { command: "echo" } } });
      assert.equal(warm2.epoch, ep1, "same config with different runId must reuse warm shard");
      pool.releaseShard(warm2);

      const reloaded = await pool.acquireShard({ ...common, runId: "run_3", mcpServers: { beta: { command: "cat" } } });
      assert.ok(reloaded.epoch > ep1, "changed MCP config must reload warm shard");
      const toml = fs.readFileSync(path.join(reloaded.dirs.codexHome, "config.toml"), "utf8");
      assert.match(toml, /\[mcp_servers\.beta\]/);

      // C1-14：回合调用 setHandlers 覆盖 onClose 后释放回 READY，空闲崩溃依然触发 closeShardEntry 与 epochInvalidated
      const fakeClient = reloaded.client;
      fakeClient.setHandlers({ onClose: () => { /* turn-only handler */ } });
      pool.releaseShard(reloaded);
      assert.equal(reloaded.state, CODEX_SHARD_STATES.READY);
      fakeClient.simulateCrash();
      assert.equal(pool.shards.has(reloaded.key), false);
      assert.ok(invalidated.some((e) => e.shardKey === reloaded.key && e.reason === "process_exit"));
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("enforces pool burst limit cleanly only when all burst slots are actively busy", async () => {
    const base = mkTmp("pool-limit-");
    const { factory } = makeFakeClientFactory({ initDelayMs: 5 });
    const pool = createCodexPool({ maxPoolSize: 2, maxBurstPoolSize: 2, shardsBaseDir: base, clientFactory: factory });
    try {
      const a = await pool.acquireShard({ trustDomain: "t:1", providerKey: "codex-custom", authIdentity: "k1" });
      const b = await pool.acquireShard({ trustDomain: "t:1", providerKey: "codex-custom", authIdentity: "k1" });
      await assert.rejects(
        () => pool.acquireShard({ trustDomain: "t:1", providerKey: "codex-custom", authIdentity: "k1" }),
        (err) => err.code === "CODEX_POOL_LIMIT",
      );
      pool.releaseShard(a);
      pool.releaseShard(b);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("isolates sessionForPid per active exclusive shard and returns null for unattended or idle shards", async () => {
    const base = mkTmp("pool-priv-");
    const { factory } = makeFakeClientFactory({ initDelayMs: 5, basePid: 52000 });
    const pool = createCodexPool({ maxPoolSize: 4, shardsBaseDir: base, clientFactory: factory });
    try {
      const common = { trustDomain: "trusted:ws", providerKey: "codex-custom", authIdentity: "apikey:codex-custom:x" };

      const sA = await pool.acquireShard({ ...common, sessionId: "sess-A", unattended: false });
      const sB = await pool.acquireShard({ ...common, sessionId: "sess-B", unattended: false });
      const sSched = await pool.acquireShard({ ...common, sessionId: "sess-sched", unattended: true });

      pool.bindSession("sess-A", { shard: sA, shardKey: sA.key });
      pool.bindSession("sess-B", { shard: sB, shardKey: sB.key });
      pool.bindSession("sess-sched", { shard: sSched, shardKey: sSched.key, unattended: true });

      // 精确映射各自活跃会话（支持单参 pid 与双参 (anc, top)）
      assert.equal(pool.sessionForPid(sA.client.pid), "sess-A");
      assert.equal(pool.sessionForPid(process.pid, sA.client.pid), "sess-A");
      assert.equal(pool.sessionForPid(sB.client.pid), "sess-B");
      assert.equal(pool.sessionForPid(process.pid, sB.client.pid), "sess-B");

      // 无人值守定时任务恒返 null，严禁串用任何交互会话 PRIV_TOK
      assert.equal(pool.sessionForPid(sSched.client.pid), null);
      assert.equal(pool.sessionForPid(process.pid, sSched.client.pid), null);

      // 释放 A 后即使 sessions 映射仍在，空闲分片也必须返回 null
      const pidA = sA.client.pid;
      pool.releaseShard(sA);
      assert.equal(pool.sessionForPid(pidA), null);
      assert.equal(pool.sessionForPid(sB.client.pid), "sess-B");

      // Turn 1 首轮（acquire 时无 sessionId，thread/start 后 bindSession）同样精确绑定并在释放时清空
      const sNew = await pool.acquireShard({ ...common, sessionId: "", unattended: false });
      assert.equal(pool.sessionForPid(sNew.client.pid), null);
      pool.bindSession("sess-first-turn", { shard: sNew, shardKey: sNew.key });
      assert.equal(pool.sessionForPid(sNew.client.pid), "sess-first-turn");
      pool.releaseShard(sNew);
      assert.equal(pool.sessionForPid(sNew.client.pid), null);

      pool.releaseShard(sB);
      pool.releaseShard(sSched);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("keeps codexSqliteHome IDENTICAL across trustDomain, providerKey, authIdentity, cfgTag, port, apiKeyHash, and slotId, with legacy migration", async () => {
    const base = mkTmp("pool-sqlite-");
    const expectedStable = stableCodexSqliteHome(base);

    // 1. 预置旧版哈希目录中的真实 state_5.sqlite，验证首次启动通过 SQLite 一致快照无损迁移至稳定目录
    const legacyDir = path.join(base, "abcdef0123456789abcdef01", "sqlite");
    fs.mkdirSync(legacyDir, { recursive: true });
    const legacyDb = path.join(legacyDir, "state_5.sqlite");
    const seed = new DatabaseSync(legacyDb);
    seed.exec("CREATE TABLE kv(k TEXT PRIMARY KEY, v TEXT); INSERT INTO kv VALUES ('ver', 'SQLITE_LEGACY_PAYLOAD_V5');");
    seed.close();

    const variants = [
      { trustDomain: "untrusted:repoA", providerKey: "codex-chatgpt", authIdentity: "oauth", slotId: 0 },
      { trustDomain: "trusted:repoA", providerKey: "codex-chatgpt", authIdentity: "oauth", slotId: 0 },
      { trustDomain: "trusted:repoA", providerKey: "codex-custom", authIdentity: "apikey:codex-custom:cfgA:port41001:kh1111", slotId: 0 },
      { trustDomain: "trusted:repoA", providerKey: "codex-custom", authIdentity: "apikey:codex-custom:cfgB:port49999:kh2222", slotId: 1 },
      { trustDomain: "trusted:repoB", providerKey: "codex-openai", authIdentity: "apikey:codex-openai:kh3333", slotId: 2, unattended: true },
    ];

    const codexHomes = new Set();
    for (const v of variants) {
      const dirs = shardDirsOf(shardKeyOf(v), base);
      assert.equal(dirs.codexSqliteHome, expectedStable);
      codexHomes.add(dirs.codexHome);
    }
    assert.equal(codexHomes.size, variants.length, "each runtime variant must still isolate its own codexHome");

    const { factory } = makeFakeClientFactory({ initDelayMs: 5 });
    const pool = createCodexPool({ shardsBaseDir: base, clientFactory: factory });
    try {
      const a = await pool.acquireShard({ trustDomain: "untrusted:r", providerKey: "codex-chatgpt", authIdentity: "oauth" });
      const b = await pool.acquireShard({ trustDomain: "trusted:r", providerKey: "codex-custom", authIdentity: "apikey:codex-custom:cfg2:p9999" });
      const c = await pool.acquireShard({ trustDomain: "trusted:r", providerKey: "codex-custom", authIdentity: "apikey:codex-custom:cfg2:p9999" });
      assert.equal(a.dirs.codexSqliteHome, expectedStable);
      assert.equal(b.dirs.codexSqliteHome, expectedStable);
      assert.equal(c.dirs.codexSqliteHome, expectedStable);
      assert.notEqual(b.dirs.codexHome, c.dirs.codexHome);

      // 校验无损迁移结果：新稳定库存在且表记录完整保留、旧文件未被破坏
      const migratedDb = path.join(expectedStable, "state_5.sqlite");
      assert.equal(fs.existsSync(migratedDb), true);
      const check = new DatabaseSync(migratedDb, { readOnly: true });
      assert.equal(check.prepare("SELECT v FROM kv WHERE k = 'ver'").get()?.v, "SQLITE_LEGACY_PAYLOAD_V5");
      check.close();
      assert.equal(fs.existsSync(legacyDb), true);

      pool.releaseShard(a);
      pool.releaseShard(b);
      pool.releaseShard(c);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("diagnoses stale SQLite WAL/SHM on initialize timeout without deleting committed WAL or rotating primary DB", async () => {
    const sqliteDir = mkTmp("sqlite-heal-");
    const dbFile = path.join(sqliteDir, "state_5.sqlite");
    const walFile = path.join(sqliteDir, "state_5.sqlite-wal");
    const shmFile = path.join(sqliteDir, "state_5.sqlite-shm");
    fs.writeFileSync(dbFile, "mock-sqlite-header");
    fs.writeFileSync(walFile, "committed-wal-bytes");
    fs.writeFileSync(shmFile, "shm-bytes");

    // 模拟真实子进程：第一次 initialize 超时，重启后的二次握手成功；期间 WAL/SHM/主库均保持完整不删除
    const markerFile = path.join(sqliteDir, "attempt-count.txt");
    const mockServerScript = `
      const fs = require("node:fs");
      const readline = require("node:readline");
      const marker = ${JSON.stringify(markerFile)};
      const attempt = (fs.existsSync(marker) ? Number(fs.readFileSync(marker, "utf8")) : 0) + 1;
      fs.writeFileSync(marker, String(attempt));
      const rl = readline.createInterface({ input: process.stdin });
      rl.on("line", (line) => {
        if (!line.trim()) return;
        const msg = JSON.parse(line);
        if (msg.method === "initialize") {
          if (attempt === 1) {
            process.stderr.write("sqlite error: database is locked\\n");
            return; // 首次模拟瞬态 SQLite 锁忙挂起超时
          }
          process.stdout.write(JSON.stringify({ id: msg.id, result: { userAgent: "healed-codex/1.0" } }) + "\\n");
        }
      });
    `;

    let prematureExits = 0;
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", mockServerScript] },
      codexSqliteHome: sqliteDir,
      initTimeoutMs: 1500,
      walSelfHeal: true,
      onExit: () => { prematureExits++; },
    });

    try {
      const res = await client.initialize();
      assert.equal(res.userAgent, "healed-codex/1.0");
      assert.equal(client.isAlive(), true);
      assert.equal(prematureExits, 0, "heal respawn must not trigger premature external onExit");
      assert.equal(fs.existsSync(walFile), true, "active -wal MUST NOT be deleted or moved");
      assert.equal(fs.readFileSync(walFile, "utf8"), "committed-wal-bytes");
      assert.equal(fs.existsSync(shmFile), true, "active -shm MUST NOT be deleted");
      assert.equal(fs.existsSync(dbFile), true, "primary DB stays intact");
      assert.ok(client.healHistory.some((h) => h.stage === "retry_succeeded"));
    } finally {
      client.close({ immediate: true });
    }

    // 二次验证：即使 stderr 出现 SQLite 损坏错误，自动初始化路径也只做诊断记录、绝不单边轮换主库或拆散 WAL
    const corruptDir = mkTmp("sqlite-corrupt-");
    const corruptDb = path.join(corruptDir, "state_5.sqlite");
    const corruptWal = path.join(corruptDir, "state_5.sqlite-wal");
    fs.writeFileSync(corruptDb, "permanently-corrupt-db");
    fs.writeFileSync(corruptWal, "committed-wal");
    const corruptHangScript = `
      const readline = require("node:readline");
      process.stderr.write("sqlite error: database disk image is malformed\\n");
      readline.createInterface({ input: process.stdin }).on("line", () => {});
    `;
    const failingClient = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", corruptHangScript] },
      codexSqliteHome: corruptDir,
      initTimeoutMs: 200,
      walSelfHeal: true,
    });
    try {
      await assert.rejects(() => failingClient.initialize(), (err) => err.code === "CODEX_RPC_TIMEOUT");
      assert.equal(fs.existsSync(corruptDb), true, "primary state_5.sqlite must stay intact without destructive auto-rotation");
      assert.equal(fs.existsSync(corruptWal), true, "paired WAL must stay intact");
      assert.equal(failingClient.healHistory.length, 0, "non-transient corrupt stderr must NOT mutate or silently rotate DB");
    } finally {
      failingClient.close({ immediate: true });
    }

    // 校验 inspectAndHealSqliteHome 对超大 WAL 也绝不删文件，仅返回只读诊断
    const bigWalDir = mkTmp("sqlite-bigwal-");
    const bigWal = path.join(bigWalDir, "state_5.sqlite-wal");
    fs.writeFileSync(bigWal, Buffer.alloc(2048, 0x41));
    const resBig = inspectAndHealSqliteHome(bigWalDir, { walMaxBytes: 1024 });
    assert.equal(resBig.healed, false);
    assert.deepEqual(resBig.actions, []);
    assert.equal(resBig.diagnostics[0].oversized, true);
    assert.equal(fs.existsSync(bigWal), true);
  });
});
