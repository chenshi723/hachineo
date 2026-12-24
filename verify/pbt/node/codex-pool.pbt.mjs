/**
 * Zero-dependency Property-Based Stateful Testing for gateway/gw/codex-pool.mjs
 * Verifies 5-state sharded daemon pool FSM, 7 race protections, dual-dir isolation,
 * onTrimMemory pinned preservation, and killRunChildren daemon safety.
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { Rng, SuiteReport, categoryOf, parseCliArgs, shrinkAsync } from "./pbt-core.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "../../../gateway/gw");

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1" || !process.env.CCAPP_HOME) {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "pbt-codex-pool-")));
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
} = await import(pathToFileURL(path.join(GW_DIR, "codex-pool.mjs")).href);

const TRUSTS = ["untrusted:repoA", "trusted:repoA", "untrusted:repoB"];
const PROVIDERS = ["openai", "relay1"];
const AUTHS = ["acctA", "acctB"];

function genPoolStep(rng) {
  const r = rng.nextInt(100);
  const tuple = {
    trustDomain: rng.pick(TRUSTS),
    providerKey: rng.pick(PROVIDERS),
    authIdentity: rng.pick(AUTHS),
  };
  if (r < 22) return { op: "acquire", tuple };
  if (r < 32) return { op: "acquire_concurrent", tuple };
  if (r < 40) return { op: "evict_during_startup", tuple };
  if (r < 54) return { op: "release", tuple, forceClose: rng.chance(0.2) };
  if (r < 64) return { op: "pin_approval", tuple, delta: rng.bool() ? 1 : -1 };
  if (r < 72) return { op: "crash", tuple };
  if (r < 80) return { op: "evict_auth", authIdentity: rng.pick(AUTHS) };
  if (r < 88) return { op: "trim_memory", level: rng.pick([5, 10, 15, 20, 40, 80]) };
  if (r < 95) return { op: "sweep_idle", advanceMs: rng.pick([1000, 70_000]) };
  return { op: "set_perm", mode: rng.pick(["default", "plan", "auto", "bypassPermissions"]), clampOnly: rng.bool() };
}

async function runPoolTrace(steps, scratchBase, onlyCategory) {
  const checkCat = (msg) => (!onlyCategory || categoryOf(msg) === onlyCategory ? msg : null);
  let now = 100_000;
  let pidSeq = 5000;
  let spawnCountByKey = new Map();
  const maxSeenEpochByKey = new Map();
  const liveClients = [];

  const clientFactory = (opts) => {
    const pid = ++pidSeq;
    let alive = true;
    const c = {
      pid,
      opts,
      closed: false,
      isAlive: () => alive && !c.closed,
      async initialize() {
        await Promise.resolve();
        return { userAgent: "pbt-codex" };
      },
      close() { alive = false; c.closed = true; },
      crash() { alive = false; c.closed = true; opts.onClose?.({ code: 137, signal: "SIGKILL" }); },
    };
    liveClients.push(c);
    return c;
  };

  const pool = createCodexPool({
    maxPoolSize: 3,
    idleTtlMs: 60_000,
    shardsBaseDir: scratchBase,
    clientFactory,
    nowFn: () => now,
  });

  const findShard = (tuple, pred = () => true) => {
    const baseKey = shardKeyOf(tuple).baseKey;
    for (const sh of pool.shards.values()) {
      if (sh.baseKey === baseKey && pred(sh)) return sh;
    }
    return null;
  };

  try {
    for (let i = 0; i < steps.length; i++) {
      const s = steps[i];
      if (s.op === "acquire") {
        const busyEntriesBefore = new Set([...pool.shards.values()].filter((sh) => sh.state === CODEX_SHARD_STATES.BUSY));
        try {
          const entry = await pool.acquireShard(s.tuple);
          if (busyEntriesBefore.has(entry)) {
            const hit = checkCat(`busy_reentrancy_allowed :: step=${i} key=${entry.key}`);
            if (hit) return hit;
          }
          if (entry.state !== CODEX_SHARD_STATES.BUSY) {
            const hit = checkCat(`acquire_not_busy :: step=${i} state=${entry.state}`);
            if (hit) return hit;
          }
          if (entry.dirs.codexHome === entry.dirs.codexSqliteHome) {
            const hit = checkCat(`dual_dir_not_isolated :: step=${i} key=${entry.key}`);
            if (hit) return hit;
          }
        } catch (err) {
          if (err?.code !== "CODEX_POOL_LIMIT" && err?.code !== "CODEX_SHARD_EVICTED") {
            const hit = checkCat(`unexpected_acquire_error :: step=${i} ${err?.message || err}`);
            if (hit) return hit;
          }
        }
      } else if (s.op === "acquire_concurrent") {
        const busyEntriesBefore = new Set([...pool.shards.values()].filter((sh) => sh.state === CODEX_SHARD_STATES.BUSY));
        const [r1, r2] = await Promise.allSettled([pool.acquireShard(s.tuple), pool.acquireShard(s.tuple)]);
        for (const r of [r1, r2]) {
          if (r.status === "rejected" && r.reason?.code !== "CODEX_POOL_LIMIT" && r.reason?.code !== "CODEX_SHARD_EVICTED") {
            const hit = checkCat(`unexpected_concurrent_error :: step=${i} ${r.reason?.message || r.reason}`);
            if (hit) return hit;
          }
          if (r.status === "fulfilled" && busyEntriesBefore.has(r.value)) {
            const hit = checkCat(`busy_reentrancy_allowed :: step=${i} key=${r.value.key}`);
            if (hit) return hit;
          }
        }
        if (r1.status === "fulfilled" && r2.status === "fulfilled") {
          if (r1.value === r2.value || r1.value.key === r2.value.key || r1.value.dirs.codexHome === r2.value.dirs.codexHome) {
            const hit = checkCat(`concurrent_acquire_shared_busy_slot :: step=${i} k1=${r1.value.key} k2=${r2.value.key}`);
            if (hit) return hit;
          }
        }
      } else if (s.op === "evict_during_startup") {
        const p1 = pool.acquireShard(s.tuple);
        pool.evictByAuthIdentity(s.tuple.authIdentity);
        const p2 = pool.acquireShard(s.tuple);
        const [r1, r2] = await Promise.allSettled([p1, p2]);
        for (const r of [r1, r2]) {
          if (r.status === "rejected" && r.reason?.code !== "CODEX_POOL_LIMIT" && r.reason?.code !== "CODEX_SHARD_EVICTED") {
            const hit = checkCat(`unexpected_startup_evict_error :: step=${i} ${r.reason?.message || r.reason}`);
            if (hit) return hit;
          }
        }
      } else if (s.op === "release") {
        const cur = findShard(s.tuple, (sh) => sh.state === CODEX_SHARD_STATES.BUSY);
        if (cur) {
          const shouldEvictOnRelease = Boolean((s.forceClose || cur.evictOnRelease || cur.forceCloseOnRelease) && cur.pendingApprovalCount === 0);
          pool.releaseShard(cur, { forceClose: s.forceClose });
          if (shouldEvictOnRelease && pool.shards.get(cur.key) === cur) {
            const hit = checkCat(`force_release_left_in_pool :: step=${i} key=${cur.key}`);
            if (hit) return hit;
          }
        }
      } else if (s.op === "pin_approval") {
        const cur = findShard(s.tuple, (sh) => sh.state === CODEX_SHARD_STATES.BUSY || sh.state === CODEX_SHARD_STATES.READY);
        if (cur) {
          cur.pendingApprovalCount = Math.max(0, cur.pendingApprovalCount + s.delta);
        }
      } else if (s.op === "crash") {
        const cur = findShard(s.tuple, (sh) => Boolean(sh.client));
        if (cur?.client) {
          cur.client.crash();
          if (pool.shards.get(cur.key) === cur) {
            const hit = checkCat(`crashed_shard_still_in_pool :: step=${i} key=${cur.key}`);
            if (hit) return hit;
          }
          if (cur.pendingApprovalCount !== 0) {
            const hit = checkCat(`stale_approval_not_cleared_on_crash :: step=${i} count=${cur.pendingApprovalCount}`);
            if (hit) return hit;
          }
        }
      } else if (s.op === "evict_auth") {
        pool.evictByAuthIdentity(s.authIdentity);
        for (const sh of pool.shards.values()) {
          if (sh.authIdentity === s.authIdentity) {
            const pinned = sh.state === CODEX_SHARD_STATES.BUSY || sh.pendingApprovalCount > 0 || sh.activeTurnCount > 0;
            if (!pinned || !sh.evictOnRelease) {
              const hit = checkCat(`auth_evict_leaked_shard :: step=${i} auth=${s.authIdentity} pinned=${pinned} evictOnRelease=${sh.evictOnRelease}`);
              if (hit) return hit;
            }
          }
        }
      } else if (s.op === "trim_memory") {
        const pinnedBefore = new Set(
          [...pool.shards.values()]
            .filter((sh) => sh.state === CODEX_SHARD_STATES.BUSY || sh.pendingApprovalCount > 0 || sh.activeTurnCount > 0)
            .map((sh) => sh.key),
        );
        pool.onTrimMemory(s.level);
        for (const pk of pinnedBefore) {
          if (!pool.shards.has(pk)) {
            const hit = checkCat(`trim_evicted_pinned_shard :: step=${i} level=${s.level} key=${pk}`);
            if (hit) return hit;
          }
        }
        if (s.level === 15 || s.level >= 40) {
          const remainingUnpinnedIdle = [...pool.shards.values()].filter(
            (sh) => sh.state === CODEX_SHARD_STATES.READY && sh.pendingApprovalCount === 0 && sh.activeTurnCount === 0,
          );
          if (remainingUnpinnedIdle.length > 0) {
            const hit = checkCat(`critical_trim_left_idle_shards :: step=${i} level=${s.level} count=${remainingUnpinnedIdle.length}`);
            if (hit) return hit;
          }
        } else if (s.level === 20) {
          const remainingUnpinnedIdle = [...pool.shards.values()].filter(
            (sh) => sh.state === CODEX_SHARD_STATES.READY && sh.pendingApprovalCount === 0 && sh.activeTurnCount === 0,
          );
          if (remainingUnpinnedIdle.length > 1) {
            const hit = checkCat(`ui_hidden_trim_left_too_many_idle_shards :: step=${i} count=${remainingUnpinnedIdle.length}`);
            if (hit) return hit;
          }
        }
      } else if (s.op === "sweep_idle") {
        now += s.advanceMs;
        const pinnedBefore = new Set(
          [...pool.shards.values()]
            .filter((sh) => sh.state === CODEX_SHARD_STATES.BUSY || sh.pendingApprovalCount > 0)
            .map((sh) => sh.key),
        );
        pool.sweepIdleShards(60_000);
        for (const pk of pinnedBefore) {
          if (!pool.shards.has(pk)) {
            const hit = checkCat(`sweep_evicted_pinned_shard :: step=${i} key=${pk}`);
            if (hit) return hit;
          }
        }
      } else if (s.op === "set_perm") {
        pool.setPermMode(s.mode, { clampOnly: s.clampOnly });
      }

      // Global invariants verified after EVERY step (both pool.shards AND all live clients across evictions)
      const liveHomes = new Set();
      for (const c of liveClients) {
        if (!c.isAlive()) continue;
        const h = c.opts?.codexHome;
        if (h && liveHomes.has(h)) {
          const hit = checkCat(`live_client_codex_home_collision :: step=${i} home=${h}`);
          if (hit) return hit;
        }
        if (h) liveHomes.add(h);
      }
      const seenHomes = new Set();
      let sharedSqliteHome = null;
      for (const [k, sh] of pool.shards) {
        if (sh.state === CODEX_SHARD_STATES.CLOSING) {
          const hit = checkCat(`closing_shard_remained_in_map :: step=${i} key=${k}`);
          if (hit) return hit;
        }
        if (sh.state === CODEX_SHARD_STATES.READY && (!sh.client || !sh.client.isAlive())) {
          const hit = checkCat(`dead_client_in_ready_shard :: step=${i} key=${k}`);
          if (hit) return hit;
        }
        if (sh.dirs.codexHome === sh.dirs.codexSqliteHome) {
          const hit = checkCat(`dual_dir_not_isolated :: step=${i} key=${k}`);
          if (hit) return hit;
        }
        if (seenHomes.has(sh.dirs.codexHome)) {
          const hit = checkCat(`shared_codex_home_collision :: step=${i} key=${k}`);
          if (hit) return hit;
        }
        seenHomes.add(sh.dirs.codexHome);
        if (sharedSqliteHome === null) sharedSqliteHome = sh.dirs.codexSqliteHome;
        else if (sh.dirs.codexSqliteHome !== sharedSqliteHome) {
          const hit = checkCat(`sqlite_home_not_unified :: step=${i} key=${k} a=${sharedSqliteHome} b=${sh.dirs.codexSqliteHome}`);
          if (hit) return hit;
        }
        const prevEpoch = maxSeenEpochByKey.get(k) || 0;
        if (sh.epoch < prevEpoch) {
          const hit = checkCat(`epoch_regressed :: step=${i} key=${k} prev=${prevEpoch} cur=${sh.epoch}`);
          if (hit) return hit;
        }
        maxSeenEpochByKey.set(k, sh.epoch);
      }
      void spawnCountByKey;
    }
    return null;
  } catch (ex) {
    return checkCat(`uncaught_throw_${ex?.name || "Error"} :: ${ex?.message || ex}`);
  } finally {
    pool.closeAll({ immediate: true });
  }
}

async function testStatefulPool(report, baseSeed, trials, stepsPerTrial, scratchBase) {
  const propName = "codex_pool_stateful_races";
  let totalSteps = 0;
  for (let t = 0; t < trials; t++) {
    const seed = baseSeed + t;
    const rng = new Rng(seed);
    const steps = [];
    for (let i = 0; i < stepsPerTrial; i++) steps.push(genPoolStep(rng));
    totalSteps += steps.length;

    const err = await runPoolTrace(steps, scratchBase, null);
    if (err) {
      const cat = categoryOf(err);
      const key = `${propName}:${cat}`;
      if (!report.hasFailureKey(key)) {
        const shrunk = await shrinkAsync(steps, (seq) => runPoolTrace(seq, scratchBase, cat), cat);
        report.recordFailure(key, {
          property: propName,
          category: cat,
          seed,
          origSteps: steps.length,
          shrunkSteps: shrunk.length,
          message: await runPoolTrace(shrunk, scratchBase, cat),
          shrunkTrace: shrunk.map((x) => JSON.stringify(x)),
        });
      }
    }
  }
  report.recordRun(trials, totalSteps);
}

function testKillRunChildrenIsolation(report, baseSeed, cases, scratchBase) {
  const propName = "codex_pool_kill_isolation";
  const rng = new Rng(baseSeed + 50_000);
  const procRoot = path.join(scratchBase, "fake-proc");
  let checks = 0;

  for (let i = 0; i < cases; i++) {
    checks++;
    fs.rmSync(procRoot, { recursive: true, force: true });
    fs.mkdirSync(procRoot, { recursive: true });
    const daemonPid = 20000 + rng.nextInt(1000);
    const targetRunId = `run_${rng.nextInt(10)}`;
    const otherRunId = `run_${10 + rng.nextInt(10)}`;
    const targetKids = new Set();
    const otherKids = new Set();

    // Daemon PID intentionally also has matching env in fake proc to verify defense-in-depth exclusion!
    fs.mkdirSync(path.join(procRoot, String(daemonPid)));
    fs.writeFileSync(path.join(procRoot, String(daemonPid), "environ"), `CCAPP_RUN_ID=${targetRunId}\0`);

    const nKids = rng.range(1, 6);
    for (let k = 0; k < nKids; k++) {
      const pid = 30000 + k;
      const isTarget = rng.bool();
      fs.mkdirSync(path.join(procRoot, String(pid)));
      fs.writeFileSync(path.join(procRoot, String(pid), "environ"), `HOME=/x\0CCAPP_RUN_ID=${isTarget ? targetRunId : otherRunId}\0`);
      if (isTarget) targetKids.add(pid);
      else otherKids.add(pid);
    }

    const signaled = [];
    const res = killRunChildren(targetRunId, {
      signal: "SIGKILL",
      daemonPids: new Set([daemonPid]),
      procDir: procRoot,
      signalFn: (pid) => signaled.push(pid),
    });

    if (signaled.includes(daemonPid)) {
      report.recordFailure(`${propName}:daemon_killed`, {
        property: propName, category: "daemon_killed", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `killRunChildren signaled daemonPid=${daemonPid}`, shrunkTrace: [`killRunChildren(${targetRunId})`],
      });
    }
    for (const op of otherKids) {
      if (signaled.includes(op)) {
        report.recordFailure(`${propName}:other_run_killed`, {
          property: propName, category: "other_run_killed", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
          message: `killRunChildren signaled unrelated run child pid=${op}`, shrunkTrace: [`killRunChildren(${targetRunId})`],
        });
      }
    }
    if (res.killedPids.length !== targetKids.size) {
      report.recordFailure(`${propName}:missed_target_child`, {
        property: propName, category: "missed_target_child", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `expected ${targetKids.size} kills, got ${res.killedPids.length}`, shrunkTrace: [`killRunChildren(${targetRunId})`],
      });
    }
  }
  // Dual-dir distinctness check
  for (let i = 0; i < 200; i++) {
    checks++;
    const info = shardKeyOf({ trustDomain: rng.pick(TRUSTS), providerKey: rng.pick(PROVIDERS), authIdentity: rng.pick(AUTHS) });
    const dirs = shardDirsOf(info, scratchBase);
    if (dirs.codexHome === dirs.codexSqliteHome) {
      report.recordFailure(`${propName}:home_sqlite_same`, {
        property: propName, category: "home_sqlite_same", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `codexHome === codexSqliteHome`, shrunkTrace: [JSON.stringify(dirs)],
      });
    }
  }
  report.recordRun(1, checks);
}

const { seed, steps } = parseCliArgs(2026121601, 4000);
const scratch = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "pbt-codex-pool-run-")));
const report = new SuiteReport("Node.js: gateway/gw/codex-pool.mjs", seed);

try {
  const stepsPerTrial = 30;
  const trials = Math.max(80, Math.floor(steps / stepsPerTrial));
  await testStatefulPool(report, seed, trials, stepsPerTrial, path.join(scratch, "shards"));
  testKillRunChildrenIsolation(report, seed, 150, scratch);
} finally {
  fs.rmSync(scratch, { recursive: true, force: true });
  if (ownTmp) fs.rmSync(ownTmp, { recursive: true, force: true });
}

report.printSummary();
if (report.distinctFailures.size > 0) process.exit(1);
