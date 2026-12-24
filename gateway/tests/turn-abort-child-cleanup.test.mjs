// turn-abort-child-cleanup.test.mjs —— 停止生成时子孙进程（含 env -i 与 setsid 脱树）精准清理与基线保护回归测试
import "../gw/config.mjs";
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";

const { killRunChildren } = await import("../gw/codex-pool-helpers.mjs");
const { cleanupBackgroundTerminals } = await import("../gw/codex-ext.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { stopCodexBgTask } = await import("../gw/codex-turn.mjs");
const { killRunProcs } = await import("../gw/claude.mjs");
const { snapshotAcpTurnBaseline, killAcpTurnChildren } = await import("../gw/acp-turn-handlers.mjs");
const { abortRun, endRun, forceEnd } = await import("../gw/queue.mjs");
const { bindEnginePorts, isEnginePortsBound } = await import("../gw/engine-port.mjs");
const { AGY_ENGINE_PORTS } = await import("../gw/engine-agy-adapter.mjs");
const { hasAnyPriorRunProc, leftoverProcs, nowTicks, procStart } = await import("../gw/leftover.mjs");

const SLEEP = ["/system/bin/sleep", "/bin/sleep", "/usr/bin/sleep"].find((p) => fs.existsSync(p));
const SH = ["/system/bin/sh", "/bin/sh"].find((p) => fs.existsSync(p));
const TMP_DIRS = [];
const LIVE_PIDS = [];

after(() => {
  for (const p of LIVE_PIDS) {
    try { process.kill(-p, "SIGKILL"); } catch { /* 进程组可能已退出 */ }
    try { process.kill(p, "SIGKILL"); } catch { /* 进程可能已退出 */ }
  }
  for (const d of TMP_DIRS) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
  }
});

const alive = (pid) => {
  try { process.kill(pid, 0); return true; } catch { /* 进程已不存在 */ return false; }
};

async function waitGone(pid, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (!alive(pid)) return true;
    await new Promise((r) => setTimeout(r, 25));
  }
  return !alive(pid);
}

function makeFakeProc(entries) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "fake-proc-kill-"));
  TMP_DIRS.push(dir);
  for (const e of entries) {
    const pdir = path.join(dir, String(e.pid));
    fs.mkdirSync(pdir, { recursive: true });
    // /proc/<pid>/stat 格式：<pid> (comm) <state> <ppid> <pgid> ... 第 22 字段（切片后索引 19）是 starttime
    const fields = new Array(22).fill("0");
    fields[0] = "S";
    fields[1] = String(e.ppid ?? 1);
    fields[2] = String(e.pgid ?? e.pid);
    fields[19] = String(e.start ?? 500);
    fs.writeFileSync(path.join(pdir, "stat"), `${e.pid} (${e.comm || "sh"}) ${fields.join(" ")}\n`);
    const envBuf = Object.entries(e.env || {}).map(([k, v]) => `${k}=${v}`).join("\0") + "\0";
    fs.writeFileSync(path.join(pdir, "environ"), envBuf);
  }
  return dir;
}

describe("killRunChildren 进程树与基线保护", () => {
  it("清掉带 CCAPP_RUN_ID 的工具进程及 env -i 孙进程，同时保护 daemon / excludePids 及其进程组与更早进程", () => {
    const runId = "run-clean-" + crypto.randomUUID();
    const procDir = makeFakeProc([
      // 守护分片本身（应保护其 PID 与 PGID=2000）
      { pid: 2000, ppid: 1, pgid: 2000, start: 100, env: { CCAPP_RUN_ID: runId, CCAPP_RUN: "1" } },
      // 与守护分片同进程组的既有 MCP 基线子进程（应保护）
      { pid: 2001, ppid: 2000, pgid: 2000, start: 150, env: { CCAPP_RUN_ID: runId, CCAPP_RUN: "1" } },
      // 早于本轮起始时刻的旧进程（应按 sinceTicks 跳过）
      { pid: 2002, ppid: 2000, pgid: 2002, start: 400, env: { CCAPP_RUN_ID: runId, CCAPP_RUN: "1" } },
      // 去掉 CCAPP_RUN=1 的常驻服务（requireRunMark: true 时跳过）
      { pid: 2003, ppid: 1, pgid: 2003, start: 600, env: { CCAPP_RUN_ID: runId } },
      // 本轮拉起的命令进程（独立进程组 2010）
      { pid: 2010, ppid: 2000, pgid: 2010, start: 620, env: { CCAPP_RUN_ID: runId, CCAPP_RUN: "1" } },
      // env -i 清洗过环境的孙进程（无 CCAPP_RUN_ID，但属于 2010 的后代）
      { pid: 2011, ppid: 2010, pgid: 2011, start: 630, env: {} },
    ]);

    const signals = [];
    const res = killRunChildren(runId, {
      signal: "SIGTERM",
      daemonPids: [2000],
      excludePids: [2001],
      sinceTicks: 500,
      requireRunMark: true,
      killProcessGroups: true,
      procDir,
      signalFn: (pid, sig) => signals.push([pid, sig]),
    });

    assert.deepEqual(res.skippedDaemonPids, [], "早于 sinceTicks 的 2000/2001 不算本轮命中，也不被杀");
    assert.deepEqual(res.matchedPids, [2010]);
    assert.deepEqual(res.killedPids.sort((a, b) => a - b), [2010, 2011]);
    // 必须给独立进程组 -2010 与 -2011 发信号，绝不能向受保护的 -2000 发信号
    assert.ok(signals.some(([p, s]) => p === -2010 && s === "SIGTERM"), JSON.stringify(signals));
    assert.ok(signals.some(([p, s]) => p === -2011 && s === "SIGTERM"), JSON.stringify(signals));
    assert.ok(!signals.some(([p]) => p === -2000 || p === 2000 || p === 2001 || p === 2002 || p === 2003), JSON.stringify(signals));
  });

  it("PR_SET_DUMPABLE=0 下 daemon stat 不可读时仍保护 -daemonPid 进程组，且 sinceTicks 遇到缺 stat 进程 fail-closed", () => {
    const runId = "run-nodump-" + crypto.randomUUID();
    const procDir = makeFakeProc([
      // 与不可读 daemon (41000) 共用进程组 41000 的本轮工具进程
      { pid: 41010, ppid: 41000, pgid: 41000, start: 600, env: { CCAPP_RUN_ID: runId, CCAPP_RUN: "1" } },
      // 独立进程组的本轮工具进程
      { pid: 41011, ppid: 41000, pgid: 41011, start: 610, env: { CCAPP_RUN_ID: runId, CCAPP_RUN: "1" } },
    ]);
    // 模拟 PR_SET_DUMPABLE=0：daemon 41000 与另一个进程 41020 均无 stat 可读
    fs.mkdirSync(path.join(procDir, "41000"), { recursive: true });
    fs.writeFileSync(path.join(procDir, "41000", "environ"), `CCAPP_RUN_ID=${runId}\0CCAPP_RUN=1\0`);
    fs.mkdirSync(path.join(procDir, "41020"), { recursive: true });
    fs.writeFileSync(path.join(procDir, "41020", "environ"), `CCAPP_RUN_ID=${runId}\0CCAPP_RUN=1\0`);

    const signals = [];
    const res = killRunChildren(runId, {
      signal: "SIGTERM",
      daemonPids: [41000],
      sinceTicks: 500,
      requireRunMark: true,
      killProcessGroups: true,
      procDir,
      signalFn: (pid, sig) => signals.push([pid, sig]),
    });

    assert.deepEqual(res.killedPids.sort((a, b) => a - b), [41010, 41011]);
    assert.ok(!signals.some(([p]) => p === -41000 || p === 41000), `绝不能向 daemon 及其进程组发信号: ${JSON.stringify(signals)}`);
    assert.ok(!signals.some(([p]) => p === 41020 || p === -41020), `sinceTicks 下缺 stat 进程必须 fail-closed: ${JSON.stringify(signals)}`);
    assert.ok(signals.some(([p, s]) => p === -41011 && s === "SIGTERM"), JSON.stringify(signals));
  });

  it("cleanupBackgroundTerminals 支持 requireRunMark 且保护 client.pid / daemon 进程组", async () => {
    const runId = "run-bg-mark-" + crypto.randomUUID();
    const procDir = makeFakeProc([
      { pid: 42010, ppid: 42000, pgid: 42000, start: 600, env: { CCAPP_RUN_ID: runId, CCAPP_RUN: "1" } },
      { pid: 42011, ppid: 1, pgid: 42011, start: 610, env: { CCAPP_RUN_ID: runId } },
    ]);
    fs.mkdirSync(path.join(procDir, "42000"), { recursive: true });
    fs.writeFileSync(path.join(procDir, "42000", "environ"), `CCAPP_RUN_ID=${runId}\0CCAPP_RUN=1\0`);
    const signals = [];
    const rep = await cleanupBackgroundTerminals({
      client: { pid: 42000 },
      threadId: "thr-bg-1",
      runId,
      daemonPids: new Set(),
      requireRunMark: true,
      procDir,
      signalFn: (pid, sig) => signals.push([pid, sig]),
      isAliveFn: () => false,
      graceMs: 10,
    });
    assert.deepEqual(rep.step2SigtermPids, [42010]);
    assert.ok(!signals.some(([p]) => p === -42000 || p === 42000 || p === 42011), JSON.stringify(signals));
  });
});

describe("真实进程树停止与基线隔离", () => {
  it("killRunProcs 支持自定义 signal，保护 excludePids 及其进程组并杀掉同 run 脱树子进程", async () => {
    assert.ok(SLEEP, "需要 sleep 可执行文件");
    const runId = "run-live-" + crypto.randomUUID();
    const keep = spawn(SLEEP, ["60"], { env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_RUN: "1" }, detached: true, stdio: "ignore" });
    const victim = spawn(SLEEP, ["60"], { env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_RUN: "1" }, detached: true, stdio: "ignore" });
    LIVE_PIDS.push(keep.pid, victim.pid);
    keep.unref();
    victim.unref();
    await new Promise((r) => setTimeout(r, 80));

    const killed = killRunProcs(runId, null, { excludePids: [keep.pid], signal: "SIGTERM" });
    assert.equal(killed, 1);
    assert.equal(await waitGone(victim.pid), true, "目标进程应被 SIGTERM 终止");
    assert.equal(alive(keep.pid), true, "excludePids 应保持存活");
    process.kill(keep.pid, "SIGKILL");
    assert.equal(await waitGone(keep.pid), true);
  });

  it("snapshotAcpTurnBaseline + killAcpTurnChildren 保留快照前基线子进程并清除本轮新建子孙进程", async () => {
    assert.ok(SLEEP && SH, "需要 sh 与 sleep 可执行文件");
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "acp-turn-kill-"));
    TMP_DIRS.push(tmp);
    const basePidFile = path.join(tmp, "base.pid");
    const turnPidFile = path.join(tmp, "turn.pid");
    const grandPidFile = path.join(tmp, "grand.pid");
    const triggerFile = path.join(tmp, "go");
    const runId = "acp-turn-" + crypto.randomUUID();

    // 模拟长驻 ACP 主进程：先拉一个既有基线子进程（如 MCP），等 triggerFile 出现后再拉本轮子shell + env -i 孙进程
    const script = [
      `${SLEEP} 60 & echo $! > ${JSON.stringify(basePidFile)}`,
      `while [ ! -f ${JSON.stringify(triggerFile)} ]; do ${SLEEP} 0.05; done`,
      `(${SH} -c 'env -i ${SLEEP} 60 & echo $! > ${JSON.stringify(grandPidFile)}; wait' ) & echo $! > ${JSON.stringify(turnPidFile)}`,
      `wait`,
    ].join("\n");

    const parent = spawn(SH, ["-c", script], {
      env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_RUN: "1" },
      detached: true,
      stdio: "ignore",
    });
    LIVE_PIDS.push(parent.pid);
    parent.unref();

    const waitPidFile = async (f) => {
      for (let i = 0; i < 100; i++) {
        if (fs.existsSync(f)) {
          const n = Number(fs.readFileSync(f, "utf8").trim());
          if (n > 1) return n;
        }
        await new Promise((r) => setTimeout(r, 30));
      }
      throw new Error("timeout waiting for " + f);
    };

    const basePid = await waitPidFile(basePidFile);
    LIVE_PIDS.push(basePid);

    const ctx = { client: { child: parent }, run: { id: runId }, daemonChildKeys: [], knownChildKeys: [] };
    snapshotAcpTurnBaseline(ctx);
    assert.ok(ctx.baselineChildSet.has(basePid), "基线快照应包含既有子进程");

    // 触发本轮工具子进程与 env -i 孙进程启动
    fs.writeFileSync(triggerFile, "1");
    const turnPid = await waitPidFile(turnPidFile);
    const grandPid = await waitPidFile(grandPidFile);
    LIVE_PIDS.push(turnPid, grandPid);
    assert.equal(alive(turnPid), true);
    assert.equal(alive(grandPid), true);

    killAcpTurnChildren(ctx, "SIGKILL");
    assert.equal(await waitGone(grandPid), true, "本轮 env -i 孙进程必须被清除");
    assert.equal(await waitGone(turnPid), true, "本轮工具子进程必须被清除");
    assert.equal(alive(basePid), true, "基线子进程绝不能被误伤");
    assert.equal(alive(parent.pid), true, "常驻主进程绝不能被误伤");

    // 清理测试进程
    try { process.kill(basePid, "SIGKILL"); } catch { /* 清理失败忽略 */ }
    try { process.kill(parent.pid, "SIGKILL"); } catch { /* 清理失败忽略 */ }
  });

  it("forceEnd 保护已入池分片（acpPooledPid）及其基线子进程（baselineChildPids），同时清掉本轮工具进程", async () => {
    assert.ok(SLEEP, "需要 sleep 可执行文件");
    const runId = "codex-forceend-" + crypto.randomUUID();
    const pooled = spawn(SLEEP, ["60"], { env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_RUN: "1" }, detached: true, stdio: "ignore" });
    const baseMcp = spawn(SLEEP, ["60"], { env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_RUN: "1" }, detached: true, stdio: "ignore" });
    LIVE_PIDS.push(pooled.pid, baseMcp.pid);
    pooled.unref(); baseMcp.unref();
    await new Promise((r) => setTimeout(r, 80));
    const turnStart = nowTicks();
    const turnChild = spawn(SLEEP, ["60"], { env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_RUN: "1" }, detached: true, stdio: "ignore" });
    LIVE_PIDS.push(turnChild.pid);
    turnChild.unref();
    await new Promise((r) => setTimeout(r, 80));

    if (!isEnginePortsBound()) bindEnginePorts(AGY_ENGINE_PORTS);
    const run = {
      id: runId,
      originRunId: runId,
      ended: false,
      turnStartTicks: turnStart,
      childStart: turnStart,
      acpPooledPid: pooled.pid,
      baselineChildPids: [baseMcp.pid],
      forceFinish: () => { run.ended = true; },
    };
    forceEnd(run);
    assert.equal(await waitGone(turnChild.pid), true, "本轮新建子进程必须被 forceEnd 清除");
    assert.equal(alive(pooled.pid), true, "常驻分片 acpPooledPid 必须受保护");
    assert.equal(alive(baseMcp.pid), true, "baselineChildPids 基线子进程必须受保护");
    try { process.kill(pooled.pid, "SIGKILL"); } catch { /* 清理失败忽略 */ }
    try { process.kill(baseMcp.pid, "SIGKILL"); } catch { /* 清理失败忽略 */ }
  });

  it("冷启动进程 turnStartTicks > originStart 时，snapshotAcpTurnBaseline 不覆写 childStart，leftoverProcs 与 hasAnyPriorRunProc 不误报", async () => {
    assert.ok(SLEEP, "需要 sleep 可执行文件");
    const runId = "cold-origin-" + crypto.randomUUID();
    const child = spawn(SLEEP, ["60"], {
      env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_GW_PID: String(process.pid), CCAPP_RUN: "1" },
      detached: true,
      stdio: "ignore",
    });
    LIVE_PIDS.push(child.pid);
    child.unref();
    const originStart = procStart(child.pid);
    assert.ok(originStart, "应能读取冷启动进程启动滴答");
    const deadline = Date.now() + 800;
    while (Date.now() < deadline && Number(nowTicks()) <= Number(originStart)) {
      await new Promise((r) => setTimeout(r, 20));
    }

    const ctx = {
      client: { child },
      lease: { originRunId: runId, originStart },
      run: { id: runId, childStart: originStart },
      daemonChildKeys: ["99999999:1"],
      knownChildKeys: [],
    };
    snapshotAcpTurnBaseline(ctx);
    assert.ok(Number(ctx.run.turnStartTicks) > Number(originStart), "turnStartTicks 应晚于 originStart");
    assert.equal(ctx.run.childStart, originStart, "snapshotAcpTurnBaseline 不得用 turnStartTicks 覆写更早的 originStart");
    assert.equal(ctx.baselineChildSet.has(99999999), false, "已失效的 daemonChildKeys 不得进入基线保护集合");

    const active = new Map([[runId, ctx.run.childStart]]);
    const leftovers = leftoverProcs(active);
    assert.ok(!leftovers.some((p) => p.pid === child.pid), `不应把活着的冷启动进程误报为残留: ${JSON.stringify(leftovers)}`);
    assert.equal(hasAnyPriorRunProc(active), false, "hasAnyPriorRunProc 不应误报活着的冷启动进程");

    // 反向证明：若 active 误用 post-handshake turnStartTicks，则会误报该进程
    const badActive = new Map([[runId, ctx.run.turnStartTicks]]);
    assert.ok(leftoverProcs(badActive).some((p) => p.pid === child.pid), "使用晚于 originStart 的滴答会触发误报");

    try { process.kill(child.pid, "SIGKILL"); } catch { /* 清理失败忽略 */ }
    await waitGone(child.pid);
  });

  it("abortRun 发送 SIGTERM 保留 300ms 宽限期，且 forceEnd 在已入池复用分片（acpPooledPid > 0）上跳过 originRunId 清杀", async () => {
    assert.ok(SLEEP && SH, "需要 sh 与 sleep 可执行文件");
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "abort-term-"));
    TMP_DIRS.push(tmp);
    const marker = path.join(tmp, "got-term");
    const runId = "abort-term-" + crypto.randomUUID();
    const child = spawn(SH, ["-c", `trap 'echo TERM > ${JSON.stringify(marker)}; exit 0' TERM; while true; do ${SLEEP} 0.05; done`], {
      env: { ...process.env, CCAPP_RUN_ID: runId, CCAPP_RUN: "1" },
      detached: true,
      stdio: "ignore",
    });
    LIVE_PIDS.push(child.pid);
    child.unref();
    await new Promise((r) => setTimeout(r, 80));

    if (!isEnginePortsBound()) bindEnginePorts(AGY_ENGINE_PORTS);
    const run = {
      id: runId,
      ended: false,
      log: [],
      cancelAcp: () => {},
      child: null,
      childStart: null,
    };
    abortRun(run, { hold: false });
    assert.ok(run.forceEndTimer, "abortRun 应登记可取消的 forceEndTimer");
    assert.equal(await waitGone(child.pid), true, "子进程应响应 SIGTERM 退出");
    assert.equal(fs.existsSync(marker), true, "abortRun 应发 SIGTERM 而非立刻 SIGKILL，子进程应执行 TERM 清理");
    endRun(run);
    assert.equal(run.forceEndTimer, null, "endRun 正常收尾必须清理 forceEndTimer");

    // 验证复用热分片已入池后（originRunId !== run.id 且 acpPooledPid > 0），forceEnd 不杀 originRunId 后续轮次子进程
    const origRunId = "orig-shard-" + crypto.randomUUID();
    const nextTurnChild = spawn(SLEEP, ["60"], {
      env: { ...process.env, CCAPP_RUN_ID: origRunId, CCAPP_RUN: "1" },
      detached: true,
      stdio: "ignore",
    });
    LIVE_PIDS.push(nextTurnChild.pid);
    nextTurnChild.unref();
    await new Promise((r) => setTimeout(r, 80));
    const reusedRun = {
      id: "turn2-" + crypto.randomUUID(),
      originRunId: origRunId,
      acpPooledPid: process.pid,
      ended: false,
      forceFinish: () => { reusedRun.ended = true; },
    };
    forceEnd(reusedRun);
    await new Promise((r) => setTimeout(r, 60));
    assert.equal(alive(nextTurnChild.pid), true, "已入池分片上的后续轮次子进程绝不能被旧轮 forceEnd 误杀");
    try { process.kill(nextTurnChild.pid, "SIGKILL"); } catch { /* 清理失败忽略 */ }
    await waitGone(nextTurnChild.pid);
  });

  it("R1 P1-03: 共享热 Codex 分片上另一会话忙碌时，stopCodexBgTask 仅走线程级 RPC 且绝不误杀活跃会话子进程；指定 taskId 也不按分片 originRunId 群杀", async () => {
    assert.ok(SLEEP, "需要 sleep 可执行文件");

    // 场景 1：热分片 S 上 sess-B 正在执行前台回合，sess-A 调用 stopCodexBgTask（全清与单任务）均不得误杀 sess-B 的工具子进程
    const sharedRunId = "codex-shared-warm-" + crypto.randomUUID();
    const sessBFgChild = spawn(SLEEP, ["60"], {
      env: { ...process.env, CCAPP_RUN_ID: sharedRunId, CCAPP_RUN: "1" },
      detached: true,
      stdio: "ignore",
    });
    LIVE_PIDS.push(sessBFgChild.pid);
    sessBFgChild.unref();
    await new Promise((r) => setTimeout(r, 80));

    const rpcCalls = [];
    const pool = createCodexPool();
    const sharedShard = {
      key: "shared-shard-key",
      originRunId: sharedRunId,
      activeTurnCount: 1,
      activeSessionId: "sess-B",
      activeUnattended: false,
      client: {
        pid: process.pid,
        isAlive: () => true,
        request: async (method, params) => { rpcCalls.push({ method, params }); return {}; },
      },
    };
    pool.bindSession("sess-A", { shardKey: sharedShard.key, shard: sharedShard, originRunId: sharedRunId, bgTasks: new Map([["bg-1", { id: "bg-1" }]]) });
    pool.bindSession("sess-B", { shardKey: sharedShard.key, shard: sharedShard, originRunId: sharedRunId });

    assert.equal(stopCodexBgTask("sess-A", null, pool), true);
    await new Promise((r) => setTimeout(r, 120));
    assert.equal(alive(sessBFgChild.pid), true, "共享热分片上 sess-B 活跃回合的前台子进程绝不能被 sess-A 的 stopCodexBgTask 误杀");
    assert.ok(rpcCalls.some((c) => c.method === "thread/backgroundTerminals/clean" && c.params?.threadId === "sess-A"), JSON.stringify(rpcCalls));

    // 场景 2：分片空闲但按单个 taskId 停止时，必须仅发单任务 terminate RPC，不得按分片 originRunId 群杀同分片其他后台进程
    sharedShard.activeTurnCount = 0;
    sharedShard.activeSessionId = "";
    pool.sessions.get("sess-A").bgTasks.set("bg-1", { id: "bg-1" });
    pool.sessions.get("sess-A").bgTasks.set("bg-2", { id: "bg-2" });
    rpcCalls.length = 0;

    assert.equal(stopCodexBgTask("sess-A", "bg-1", pool), true);
    await new Promise((r) => setTimeout(r, 120));
    assert.equal(alive(sessBFgChild.pid), true, "按单个 taskId 停止后台任务时绝不能按分片 originRunId 群杀其他进程");
    assert.equal(pool.sessions.get("sess-A").bgTasks.has("bg-2"), true, "同会话其余后台任务记录应保留");
    assert.ok(rpcCalls.some((c) => c.method === "thread/backgroundTerminals/terminate" && c.params?.threadId === "sess-A" && c.params?.processId === "bg-1"), JSON.stringify(rpcCalls));

    // 场景 3：分片空闲、无他会话后台任务、且未指定 taskId（全量清理）时，四步联清仍正常通过 POSIX 扫尾孤儿进程
    rpcCalls.length = 0;
    assert.equal(stopCodexBgTask("sess-A", null, pool), true);
    assert.equal(await waitGone(sessBFgChild.pid), true, "空闲独占分片全量清理时应通过 POSIX 清理残留 originRunId 子进程");
    assert.ok(rpcCalls.some((c) => c.method === "thread/backgroundTerminals/clean" && c.params?.threadId === "sess-A"), JSON.stringify(rpcCalls));
  });
});
