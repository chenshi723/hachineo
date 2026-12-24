import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-smoke-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const { buildAndroidSafetyRules, buildSafeConfigToml } = await import("../gw/codex-guard.mjs");
const { createCodexClient, isPidAlive } = await import("../gw/codex-client.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { isOptedOutLegacyNotification } = await import("../gw/codex-events.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-smoke-") {
  const base = process.env.TMPDIR || os.tmpdir();
  fs.mkdirSync(base, { recursive: true });
  const d = fs.realpathSync(fs.mkdtempSync(path.join(base, prefix)));
  tmpDirs.push(d);
  return d;
}

after(() => {
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试 home 失败可忽略 */ }
  }
});

// CI 内置 Mock app-server（确保无真机二进制时全链路 100% 验证通过）
const MOCK_SMOKE_SERVER = `
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');
if (process.env.CODEX_SQLITE_HOME) {
  fs.mkdirSync(process.env.CODEX_SQLITE_HOME, { recursive: true });
  fs.writeFileSync(path.join(process.env.CODEX_SQLITE_HOME, 'state_5.sqlite'), 'mock-sqlite');
}
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if ('jsonrpc' in msg) { write({ id: msg.id, error: { code: -32600, message: 'jsonrpc key must be omitted' } }); return; }
  if (msg.method === 'initialized') return;
  if (msg.method === 'initialize') { write({ id: msg.id, result: { userAgent: 'mock-codex/0.178.0' } }); return; }
  if (msg.method === 'thread/start') {
    write({ id: msg.id, result: { thread: { id: 'thr_ci_1' }, approvalPolicy: 'untrusted', sandbox: { type: 'dangerFullAccess' } } });
    write({ method: 'thread/started', params: { thread: { id: 'thr_ci_1' } } });
    return;
  }
  if (msg.method === 'thread/revert') {
    if (!msg.params?.beforeTurnId) write({ id: msg.id, error: { code: -32600, message: 'Invalid request: missing field beforeTurnId' } });
    else write({ id: msg.id, error: { code: -32600, message: 'no rollout found' } });
    return;
  }
  if (msg.method === 'thread/list') { write({ id: msg.id, result: { data: [{ id: 'thr_ci_1' }] } }); return; }
  write({ id: msg.id, result: {} });
});
rl.on('close', () => process.exit(0));
`;

const REAL_POC_DIR = process.env.TMPDIR ? path.join(process.env.TMPDIR, "codex-poc") : "";
const REAL_STATIC_RUN = REAL_POC_DIR ? path.join(REAL_POC_DIR, "libccstaticrun.so") : "";
const REAL_CODEX_BIN = REAL_POC_DIR ? path.join(REAL_POC_DIR, "ci-artifact", "codex-aarch64-unknown-linux-musl") : "";
const HAS_REAL_ANDROID_BINARIES = Boolean(
  REAL_STATIC_RUN && REAL_CODEX_BIN
  && fs.existsSync("/system/bin/linker64")
  && fs.existsSync(REAL_STATIC_RUN)
  && fs.existsSync(REAL_CODEX_BIN),
);

function listSqliteFiles(dir) {
  const out = [];
  if (!fs.existsSync(dir)) return out;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const fp = path.join(dir, e.name);
    if (e.isDirectory()) out.push(...listSqliteFiles(fp));
    else if (/\.sqlite(?:-wal|-shm)?$/i.test(e.name)) out.push(e.name);
  }
  return out.sort();
}

describe("codex-smoke.test.mjs (CI mock + real Android 16KB codex app-server)", () => {
  it("CI full-chain smoke with built-in mock app-server (guard + pool + client + dual dirs + revert beforeTurnId)", async () => {
    const base = mkTmp("ci-smoke-");
    const work = path.join(base, "work");
    fs.mkdirSync(work, { recursive: true });
    const pool = createCodexPool({ shardsBaseDir: path.join(base, "shards") });
    const notifs = [];
    try {
      const shard = await pool.acquireShard({
        trustDomain: "untrusted:ci",
        providerKey: "openai",
        authIdentity: "ci",
        cwd: work,
        trusted: false,
        clientOptions: {
          spawnSpec: { command: process.execPath, args: ["-e", MOCK_SMOKE_SERVER] },
          onNotification: (m) => notifs.push(m),
        },
      });
      assert.equal(isPidAlive(shard.client.pid), true);
      assert.equal(shard.client.isAlive(), true);

      const th = await shard.client.threadStart({ cwd: work, sandbox: "danger-full-access" });
      assert.equal(th.thread.id, "thr_ci_1");
      assert.equal(th.approvalPolicy, "untrusted");

      // Wrong key rejected by client
      assert.throws(() => shard.client.threadRevert({ threadId: "thr_ci_1", turnId: "t1" }), /beforeTurnId/);
      // Correct beforeTurnId passes schema
      await assert.rejects(() => shard.client.threadRevert({ threadId: "thr_ci_1", beforeTurnId: "t1" }), /no rollout found/);

      assert.equal(notifs.filter(isOptedOutLegacyNotification).length, 0);
      assert.equal(listSqliteFiles(shard.dirs.codexHome).length, 0);
      assert.ok(listSqliteFiles(shard.dirs.codexSqliteHome).includes("state_5.sqlite"));

      pool.releaseShard(shard);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("Real Android 16KB codex app-server smoke (handshake, thread/start, thread/revert beforeTurnId, optOut, CODEX_SQLITE_HOME, kill(pid,0))", { skip: !HAS_REAL_ANDROID_BINARIES }, async () => {
    const base = mkTmp("real-codex-smoke-");
    const work = path.join(base, "work");
    const shardsBase = path.join(base, "shards");
    fs.mkdirSync(work, { recursive: true });

    const notifs = [];
    const pool = createCodexPool({ shardsBaseDir: shardsBase });
    let shard = null;
    try {
      shard = await pool.acquireShard({
        trustDomain: "untrusted:real-smoke",
        providerKey: "openai",
        authIdentity: "smoke-device",
        cwd: work,
        trusted: false,
        clientOptions: {
          codexBin: REAL_CODEX_BIN,
          staticRun: REAL_STATIC_RUN,
          viaLinker: true,
          linkerPath: "/system/bin/linker64",
          setExpectedPpid: false,
          onNotification: (method) => notifs.push(method),
        },
      });

      const client = shard.client;
      // 1. Handshake succeeded (userAgent populated)
      assert.ok(client.initialized);
      assert.ok(client.initResult?.userAgent, `expected userAgent, got ${JSON.stringify(client.initResult)}`);

      // 2. process.kill(pid, 0) liveness probe works even under hidepid=invisible + nodump=1
      let procStat = "VISIBLE";
      try { fs.statSync(`/proc/${client.pid}`); } catch (e) { procStat = e.code; }
      assert.equal(procStat, "ENOENT", "nodump=1 daemon /proc/<pid> should be hidden (ENOENT) under Android 17 hidepid=invisible");
      assert.equal(isPidAlive(client.pid), true);
      assert.equal(client.isAlive(), true);

      // 3. thread/start respects [projects."<work>"] trust_level="untrusted" + danger-full-access
      const th = await client.threadStart({ cwd: work, sandbox: "danger-full-access" });
      const threadId = th?.thread?.id;
      assert.ok(threadId && typeof threadId === "string");
      assert.equal(th.approvalPolicy, "untrusted");
      assert.equal(th.sandbox?.type, "dangerFullAccess");

      // 4. thread/revert: raw wrong field `turnId` fails schema with missing `beforeTurnId`;
      //    typed client.threadRevert({ threadId, beforeTurnId }) passes schema validation!
      await assert.rejects(
        () => client.request("thread/revert", { threadId, turnId: "turn-nonexistent" }, 10_000),
        /beforeTurnId/,
      );
      await assert.rejects(
        () => client.threadRevert({ threadId, beforeTurnId: "turn-nonexistent" }, 10_000),
        (err) => !/missing field `beforeTurnId`/.test(String(err?.message || "")),
      );

      // 5. thread/list succeeds on live daemon
      const listed = await client.threadList({}, 10_000);
      assert.ok(Array.isArray(listed?.data));

      // 6. optOutNotificationMethods -> ZERO codex/event/* or rawResponseItem/* leaked
      const legacyLeaks = notifs.filter(isOptedOutLegacyNotification);
      assert.equal(legacyLeaks.length, 0, `unexpected legacy notifications: ${legacyLeaks.join(", ")}`);

      // 7. CODEX_HOME vs CODEX_SQLITE_HOME strict dual-directory isolation
      const homeSqlites = listSqliteFiles(shard.dirs.codexHome);
      const sqliteDirSqlites = listSqliteFiles(shard.dirs.codexSqliteHome);
      assert.equal(homeSqlites.length, 0, `CODEX_HOME must have 0 sqlite files, found: ${homeSqlites.join(", ")}`);
      assert.ok(sqliteDirSqlites.some((f) => f.startsWith("state_")), `expected state_*.sqlite in CODEX_SQLITE_HOME, got: ${sqliteDirSqlites.join(", ")}`);

      // Verify generated config.toml & android-safety.rules exist and never write top-level approval_policy="untrusted"
      const cfgText = fs.readFileSync(path.join(shard.dirs.codexHome, "config.toml"), "utf8");
      assert.ok(!/^\s*approval_policy\s*=\s*"untrusted"/m.test(cfgText));
      assert.ok(fs.existsSync(path.join(shard.dirs.codexHome, "rules", "android-safety.rules")));

      // Verify graceful shutdown
      const exitP = new Promise((resolve) => client.child.once("exit", (code, signal) => resolve({ code, signal })));
      pool.releaseShard(shard);
      pool.closeAll({ immediate: false });
      const exitInfo = await Promise.race([
        exitP,
        new Promise((r) => setTimeout(() => r({ timeout: true }), 5000)),
      ]);
      assert.ok(!exitInfo.timeout, "real codex app-server did not exit cleanly on close");
      assert.equal(isPidAlive(client.pid), false);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });
});

// Keep explicit guard exports referenced cleanly
void buildSafeConfigToml;
void buildAndroidSafetyRules;
void createCodexClient;
