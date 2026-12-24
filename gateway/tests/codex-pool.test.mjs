import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-pool-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  CODEX_SHARD_STATES,
  createCodexPool,
  killRunChildren,
  shardDirsOf,
  shardKeyOf,
} = await import("../gw/codex-pool.mjs");
const { computeShardConfigFingerprint } = await import("../gw/codex-pool-dirs.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-pool-") {
  const d = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  tmpDirs.push(d);
  return d;
}

after(() => {
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试 home 忽略 */ }
  }
});

function makeFakeClientFactory({ initDelayMs = 15 } = {}) {
  let seq = 1000;
  const created = [];
  const factory = (opts) => {
    const pid = ++seq;
    let alive = true;
    const c = {
      pid,
      opts,
      closed: false,
      initCalls: 0,
      isAlive: () => alive && !c.closed,
      async initialize() {
        c.initCalls++;
        if (initDelayMs > 0) await new Promise((r) => setTimeout(r, initDelayMs));
        return { userAgent: "fake-codex" };
      },
      close() {
        alive = false;
        c.closed = true;
      },
      simulateCrash() {
        alive = false;
        c.closed = true;
        opts.onClose?.({ code: 137, signal: "SIGKILL" });
      },
    };
    created.push(c);
    return c;
  };
  return { factory, created };
}

describe("codex-pool.mjs (L1)", () => {
  it("isolates CODEX_HOME and CODEX_SQLITE_HOME per 3-tuple shard and writes safe config/rules", async () => {
    const base = mkTmp();
    const { factory } = makeFakeClientFactory({ initDelayMs: 5 });
    const pool = createCodexPool({ shardsBaseDir: base, clientFactory: factory });
    try {
      const k1 = shardKeyOf({ trustDomain: "untrusted:repoA", providerKey: "openai", authIdentity: "u1" });
      const k2 = shardKeyOf({ trustDomain: "trusted:repoA", providerKey: "openai", authIdentity: "u1" });
      assert.notEqual(k1.key, k2.key);
      const d1 = shardDirsOf(k1, base);
      assert.notEqual(d1.codexHome, d1.codexSqliteHome);

      const s1 = await pool.acquireShard({ trustDomain: "untrusted:repoA", providerKey: "openai", authIdentity: "u1", cwd: base });
      const s2 = await pool.acquireShard({ trustDomain: "trusted:repoA", providerKey: "openai", authIdentity: "u1", cwd: base, trusted: true });
      assert.notEqual(s1.dirs.codexHome, s2.dirs.codexHome);
      // M-08 / #47002：CODEX_SQLITE_HOME 稳定共享，切换信任域不分裂 SQLite 索引
      assert.equal(s1.dirs.codexSqliteHome, s2.dirs.codexSqliteHome);
      assert.ok(fs.existsSync(path.join(s1.dirs.codexHome, "config.toml")));
      assert.ok(fs.existsSync(path.join(s1.dirs.codexHome, "rules", "android-safety.rules")));
      assert.equal(s1.state, CODEX_SHARD_STATES.BUSY);
      pool.releaseShard(s1);
      pool.releaseShard(s2);
      assert.equal(s1.state, CODEX_SHARD_STATES.READY);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("enforces all 7 race protections (coalesce, no closing reuse, auth eviction, busy lock, crash cleanup, trimMemory)", async () => {
    const base = mkTmp();
    let now = 10_000;
    const { factory, created } = makeFakeClientFactory({ initDelayMs: 25 });
    const invalidated = [];
    const pool = createCodexPool({ maxPoolSize: 3, idleTtlMs: 60_000, shardsBaseDir: base, clientFactory: factory, nowFn: () => now });
    pool.onEpochInvalidated((ev) => invalidated.push(ev));

    try {
      // M-07 / C1-03：同工作区并发启动分配独立槽位，不共享 STARTING 也不抛 CODEX_SHARD_BUSY
      const [a1, a2] = await Promise.all([
        pool.acquireShard({ trustDomain: "untrusted:r1", providerKey: "openai", authIdentity: "acctA" }),
        pool.acquireShard({ trustDomain: "untrusted:r1", providerKey: "openai", authIdentity: "acctA" }),
      ]);
      assert.notEqual(a1, a2);
      assert.notEqual(a1.key, a2.key);
      assert.equal(created.length, 2);

      // 忙碌时再并入第 3 路同样分配独立槽位
      const a3 = await pool.acquireShard({ trustDomain: "untrusted:r1", providerKey: "openai", authIdentity: "acctA" });
      assert.notEqual(a3, a1);
      assert.notEqual(a3, a2);

      // Release -> READY（先释 a2/a3 并清理，验证单槽位状态流转）
      pool.releaseShard(a2, { forceClose: true });
      pool.releaseShard(a3, { forceClose: true });
      pool.releaseShard(a1);
      assert.equal(a1.state, CODEX_SHARD_STATES.READY);

      // Race 2: Refuse reuse while CLOSING
      a1.state = CODEX_SHARD_STATES.CLOSING;
      const aFresh = await pool.acquireShard({ trustDomain: "untrusted:r1", providerKey: "openai", authIdentity: "acctA" });
      assert.notEqual(aFresh, a1);
      assert.equal(aFresh.state, CODEX_SHARD_STATES.BUSY);
      pool.releaseShard(aFresh);

      // Race 3: Auth switch eviction invalidates epoch
      const evAuth = pool.evictByAuthIdentity("acctA");
      assert.equal(evAuth.length, 1);
      assert.ok(invalidated.some((e) => e.reason === "auth_switch"));

      // Race 6: Crash cleanup
      const sCrash = await pool.acquireShard({ trustDomain: "untrusted:r2", providerKey: "openai", authIdentity: "acctB" });
      sCrash.client.simulateCrash();
      assert.equal(pool.shards.size, 0);
      assert.ok(invalidated.some((e) => e.reason === "process_exit"));

      // Race 7: onTrimMemory protects BUSY & pendingApproval shards, evicts idle shards
      const sBusy = await pool.acquireShard({ trustDomain: "untrusted:busy", providerKey: "openai", authIdentity: "acctC" });
      const sApproval = await pool.acquireShard({ trustDomain: "untrusted:appr", providerKey: "openai", authIdentity: "acctC" });
      pool.releaseShard(sApproval);
      sApproval.pendingApprovalCount = 1; // pinned by pending approval!
      const sIdle = await pool.acquireShard({ trustDomain: "untrusted:idle", providerKey: "openai", authIdentity: "acctC" });
      pool.releaseShard(sIdle);

      const trimmed = pool.onTrimMemory(15); // RUNNING_CRITICAL
      assert.deepEqual(trimmed, [sIdle.key]);
      assert.ok(pool.shards.has(sBusy.key));
      assert.ok(pool.shards.has(sApproval.key));

      // Semantic string trim levels ("background", "critical", "running_low") match CodexLifecycleBridge
      const sIdleBg = await pool.acquireShard({ trustDomain: "untrusted:idle-bg", providerKey: "openai", authIdentity: "acctC" });
      pool.releaseShard(sIdleBg);
      const trimmedBg = pool.onTrimMemory("background");
      assert.deepEqual(trimmedBg, [sIdleBg.key]);

      // Verify "running_low" keeps 1 warm idle shard (keepWarm=1) and "critical" evicts the remaining one
      const lowPool = createCodexPool({ maxPoolSize: 4, idleTtlMs: 60_000, shardsBaseDir: mkTmp(), clientFactory: factory, nowFn: () => now });
      try {
        const sIdleLow1 = await lowPool.acquireShard({ trustDomain: "untrusted:idle-low1", providerKey: "openai", authIdentity: "acctC" });
        const sIdleLow2 = await lowPool.acquireShard({ trustDomain: "untrusted:idle-low2", providerKey: "openai", authIdentity: "acctC" });
        lowPool.releaseShard(sIdleLow1);
        now += 100;
        lowPool.releaseShard(sIdleLow2);
        const trimmedLow = lowPool.onTrimMemory("running_low");
        assert.deepEqual(trimmedLow, [sIdleLow1.key]);
        assert.deepEqual(lowPool.onTrimMemory("critical"), [sIdleLow2.key]);
      } finally {
        lowPool.closeAll({ immediate: true });
      }

      // Idle TTL sweep after approval resolves
      sApproval.pendingApprovalCount = 0;
      now += 120_000;
      const swept = pool.sweepIdleShards(60_000);
      assert.deepEqual(swept, [sApproval.key]);
      assert.ok(pool.shards.has(sBusy.key));

      // Maintenance start/stop idempotence
      assert.equal(pool.startMaintenance({ force: true, intervalMs: 60_000 }), true);
      assert.equal(pool.startMaintenance({ force: true, intervalMs: 60_000 }), false);
      assert.equal(pool.stopMaintenance(), true);
      assert.equal(pool.stopMaintenance(), false);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("killRunChildren targets only child PIDs matching CCAPP_RUN_ID and never kills nodump Daemon PIDs", () => {
    const fakeProc = mkTmp("fake-proc-");
    const daemonPid = 25504;
    const childPid = 25590;
    const otherRunPid = 25599;
    fs.mkdirSync(path.join(fakeProc, String(daemonPid)));
    fs.mkdirSync(path.join(fakeProc, String(childPid)));
    fs.mkdirSync(path.join(fakeProc, String(otherRunPid)));
    fs.writeFileSync(path.join(fakeProc, String(daemonPid), "environ"), "FOO=1\0CCAPP_RUN_ID=run-target-77\0");
    fs.writeFileSync(path.join(fakeProc, String(childPid), "environ"), "PATH=/bin\0CCAPP_RUN_ID=run-target-77\0");
    fs.writeFileSync(path.join(fakeProc, String(otherRunPid), "environ"), "CCAPP_RUN_ID=run-other-88\0");

    const signaled = [];
    const res = killRunChildren("run-target-77", {
      signal: "SIGKILL",
      daemonPids: new Set([daemonPid]),
      procDir: fakeProc,
      signalFn: (pid, sig) => signaled.push({ pid, sig }),
    });
    assert.deepEqual(res.killedPids, [childPid]);
    assert.deepEqual(res.skippedDaemonPids, [daemonPid]);
    assert.deepEqual(signaled, [{ pid: childPid, sig: "SIGKILL" }]);
  });

  it("includes modelAutoCompactTokenLimit in shard config fingerprint, writes config.toml, and rotates idle shard on change", async () => {
    const base = mkTmp("compact-fp-");
    const fp1 = computeShardConfigFingerprint({ cwd: base, modelAutoCompactTokenLimit: 0 });
    const fp2 = computeShardConfigFingerprint({ cwd: base, modelAutoCompactTokenLimit: 792000 });
    const fp3 = computeShardConfigFingerprint({ cwd: base, modelAutoCompactTokenLimit: 900000 });
    assert.notEqual(fp1.fingerprint, fp2.fingerprint);
    assert.notEqual(fp2.fingerprint, fp3.fingerprint);

    const { factory, created } = makeFakeClientFactory({ initDelayMs: 5 });
    const pool = createCodexPool({ shardsBaseDir: base, clientFactory: factory });
    try {
      const s1 = await pool.acquireShard({
        trustDomain: "trusted:compact",
        providerKey: "codex-custom",
        authIdentity: "u-compact",
        cwd: base,
        trusted: true,
        modelAutoCompactTokenLimit: 792000,
      });
      const toml1 = fs.readFileSync(path.join(s1.dirs.codexHome, "config.toml"), "utf8");
      assert.match(toml1, /^model_reasoning_summary = "auto"$/m);
      assert.match(toml1, /^model_auto_compact_token_limit = 792000$/m);
      pool.releaseShard(s1);

      // Re-acquiring with a changed modelAutoCompactTokenLimit rotates the idle shard cleanly
      const s2 = await pool.acquireShard({
        trustDomain: "trusted:compact",
        providerKey: "codex-custom",
        authIdentity: "u-compact",
        cwd: base,
        trusted: true,
        modelAutoCompactTokenLimit: 900000,
      });
      assert.equal(created.length, 2, "changing autoCompact limit must rotate idle shard");
      const toml2 = fs.readFileSync(path.join(s2.dirs.codexHome, "config.toml"), "utf8");
      assert.match(toml2, /^model_auto_compact_token_limit = 900000$/m);
      pool.releaseShard(s2);
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("closeSession evicts idle shard and drains pinned shard when sid is only tracked in loadedThreads", async () => {
    const base = mkTmp("close-loaded-");
    const { factory } = makeFakeClientFactory({ initDelayMs: 5 });
    const pool = createCodexPool({ shardsBaseDir: base, clientFactory: factory });
    try {
      const s1 = await pool.acquireShard({
        trustDomain: "trusted:undo",
        providerKey: "codex-custom",
        authIdentity: "u-undo-1",
        cwd: base,
        trusted: true,
      });
      s1.loadedThreads.set("sid-rpc-only", Date.now());
      pool.releaseShard(s1);
      assert.equal(pool.sessions.has("sid-rpc-only"), false);
      assert.equal(pool.shards.size, 1);

      assert.equal(pool.closeSession("sid-rpc-only"), true, "closeSession must find shard via loadedThreads");
      assert.equal(pool.shards.size, 0, "idle shard holding reverted thread must be closed before rollout restore");

      const s2 = await pool.acquireShard({
        trustDomain: "trusted:undo",
        providerKey: "codex-custom",
        authIdentity: "u-undo-2",
        cwd: base,
        trusted: true,
      });
      s2.loadedThreads.set("sid-rpc-busy", Date.now());
      assert.equal(pool.closeSession("sid-rpc-busy"), true);
      assert.equal(s2.loadedThreads.has("sid-rpc-busy"), false);
      assert.equal(s2.evictOnRelease, true, "pinned shard must be marked evictOnRelease");
      pool.releaseShard(s2);
      assert.equal(pool.shards.size, 0, "drained shard must close immediately on release");
    } finally {
      pool.closeAll({ immediate: true });
    }
  });
});
