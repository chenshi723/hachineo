// ─────────────────────────────────────────────────────────────────────
//  acp-idle-watch.mjs —— 空闲常驻池观察器、空闲回收 GC 与一次性统一解绑
//
//  独占 bgShellWatch / poolBgWatch / idleGc 三类定时器，捕获 entry 与本次挂载代号
//  mountEpoch；支持注入时钟与真实进程活动读数，stop() 后永不复挂任何定时器。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { log } from "./config.mjs";
import { publish } from "./bus.mjs";
import { runOfSession } from "./runs.mjs";
import {
  ACP_BG_GRACE_MS, ACP_BG_IDLE_TTL_MS, ACP_BG_POLL_MS, ACP_BG_TASKLOG_SETTLE_MS, ACP_IDLE_TTL_MS,
  acpBgShellActive, acpChildActive, emitShellSubDone, isChildKeyAliveFallback, isPidAliveFallback,
  listAcpChildren, readProcCpuTicks,
} from "./acp-proc.mjs";
import {
  closeAcpSession, hasAcpEntryBgWork, isAcpClientDead, isAcpPoolEntryCurrent, pruneExpiredBgTasks, removeBgTaskAndDependents,
} from "./acp-pool.mjs";
import { discoverSubagentBindings, reconcileFinishedSubagents, statBgTaskLogs } from "./acp-subagents.mjs";

const defaultStatTaskLogMtime = (logPath) => {
  try {
    const st = fs.statSync(logPath);
    return st.isFile() ? st.mtimeMs : null;
  } catch { /* 任务日志尚未落盘或已清理，视为不可读 */
    return null;
  }
};

/**
 * 为单次入池挂载创建空闲观察器（shell 补唤醒轮询 + 池内后台日志/子代理轮询 + 空闲回收 GC）。
 * 所有定时器共享一次性 stop() 门闩与 mountEpoch 身份校验：借回、驱逐、关闭或重挂后绝不复挂定时器。
 */
export function createAcpIdleWatcher({
  entry,
  sessionId,
  mountEpoch = entry?._poolEpoch ?? 0,
  poolScope = `pool:${sessionId}`,
  brainDir = "",
  bgPollMs,
  bgGraceMs,
  activeBgPollMs,
  idleTtlMs = ACP_IDLE_TTL_MS,
  bgIdleTtlMs = ACP_BG_IDLE_TTL_MS,
  allowBgWake = false,
  onBgWake = null,
  emitPoolBg = null,
  onBgChange = null,
  hasActiveForegroundRun = () => Boolean(runOfSession(sessionId)),
  hasActiveIdleBurst = () => Boolean(entry?.idleBurstActive || entry?.idleRun),
  clock = null,
  probeBgShell = acpBgShellActive,
  isPidAlive = isPidAliveFallback,
  listChildren = listAcpChildren,
  readCpuTicks = readProcCpuTicks,
  readChildActive = acpChildActive,
  discoverBindings = discoverSubagentBindings,
  statLogs = statBgTaskLogs,
  reconcileSubagents = reconcileFinishedSubagents,
  closeSession = closeAcpSession,
  isEntryActive = null,
  publishEvent = publish,
  statTaskLogMtime = defaultStatTaskLogMtime,
} = {}) {
  const nowFn = clock?.now || (() => Date.now());
  const setTimeoutFn = clock?.setTimeout || ((fn, ms) => setTimeout(fn, ms));
  const clearTimeoutFn = clock?.clearTimeout || ((t) => clearTimeout(t));
  const setIntervalFn = clock?.setInterval || ((fn, ms) => setInterval(fn, ms));
  const clearIntervalFn = clock?.clearInterval || ((t) => clearInterval(t));

  let stopped = false;
  let bgWatchTimer = null;
  let shellGoneSince = 0;
  const shellGoneMap = new Map(); // taskId -> goneSinceMs
  let poolBgWatchTimer = null;
  let lastPoolBgSyncAt = 0;
  let poolBgDirty = false;
  let idleGcTimer = null;

  entry.lastCpuTicks = readCpuTicks(entry.client?.child?.pid);

  const isCurrentMount = () => {
    if (stopped) return false;
    if (typeof isEntryActive === "function") return Boolean(isEntryActive(entry, mountEpoch));
    if (!isAcpPoolEntryCurrent(sessionId, entry, { requireIdle: true, requireOpen: false })) return false;
    if (mountEpoch && entry._poolEpoch !== mountEpoch) return false;
    return true;
  };
  const isCurrentOpenMount = () => isCurrentMount() && !entry.client?.closed;

  const resetShellGone = () => {
    shellGoneSince = 0;
    shellGoneMap.clear();
  };

  const clearBgWatch = () => {
    if (bgWatchTimer) {
      const cur = bgWatchTimer;
      bgWatchTimer = null;
      clearIntervalFn(cur);
    }
    resetShellGone();
  };

  const clearPoolBgWatch = () => {
    if (poolBgWatchTimer) {
      const cur = poolBgWatchTimer;
      poolBgWatchTimer = null;
      clearIntervalFn(cur);
    }
  };

  const clearIdleGc = () => {
    if (idleGcTimer) {
      const cur = idleGcTimer;
      idleGcTimer = null;
      clearTimeoutFn(cur);
      if (entry.idleTimer === cur) entry.idleTimer = null;
    }
  };

  const tryEvictQuiet = () => {
    if (stopped || !entry?.evictWhenQuiet || entry.evicted || hasActiveIdleBurst() || hasAcpEntryBgWork(entry)) return false;
    if (!isCurrentMount()) return false;
    stop();
    closeSession(sessionId, { expectedEntry: entry, expectedClient: entry.client });
    return true;
  };

  /** 一次性统一解绑：永久停掉全部三类观察器，后续任何晚到回调或 arm 调用均绝不复挂定时器 */
  const stop = () => {
    if (stopped) return false;
    stopped = true;
    clearBgWatch();
    clearPoolBgWatch();
    clearIdleGc();
    return true;
  };

  const pendingWatchShells = () => [...(entry.bgTasks?.values() || [])].filter(
    (t) => t && t.type === "shell" && typeof t.childKey === "string" && t.childKey.length > 0 && !entry.nudgedBgTasks?.has(t.id)
  );

  const trimNudgedHistory = () => {
    if (!entry.nudgedBgTasks) return;
    while (entry.nudgedBgTasks.size > 500) {
      entry.nudgedBgTasks.delete(entry.nudgedBgTasks.values().next().value);
    }
  };

  // 空闲期间非常驻后台 shell 任务（type==="shell"）的补唤醒监听：
  // 严格排除 daemon / monitor / agent / workflow 及无归属 shell（childKey === null，fail-closed），
  // 支持并发多 shell 按各自 childKey 独立收割（P1-9）。
  const armBgShellWatch = () => {
    if (stopped || !isCurrentOpenMount()) { clearBgWatch(); return false; }
    if (!pendingWatchShells().length) { clearBgWatch(); return false; }
    if (bgWatchTimer) return true;
    const pollMs = Math.max(20, Number(bgPollMs) || ACP_BG_POLL_MS);
    const graceMs = Math.max(0, Number(bgGraceMs) >= 0 ? Number(bgGraceMs) : ACP_BG_GRACE_MS);
    const reapShells = (doneShells) => {
      const shouldWake = allowBgWake && !stopped && isCurrentOpenMount();
      for (const t of doneShells) {
        shellGoneMap.delete(t.id);
        entry.nudgedBgTasks?.add(t.id);
        removeBgTaskAndDependents(poolScope, entry.bgTasks, t.id, (rm) => {
          emitShellSubDone(rm, "completed", (ev) => publishEvent({ ...ev, sessionId }));
        });
      }
      trimNudgedHistory();
      emitPoolBg?.();
      // H04：先完成补唤醒交接，再检查是否可以静默关池，避免 emitPoolBg 提前 stop() 吞掉唤醒
      if (shouldWake && !stopped) {
        const ids = doneShells.map((t) => String(t.id || "").split("/").pop()).filter(Boolean).join(", ");
        log(`[agy-acp idle] 后台 shell 任务已结束且静默超过 ${Math.round(graceMs / 100) / 10}s，自动补唤醒一次（${sessionId.slice(0, 8)}，${ids}）`);
        try { onBgWake?.({ sessionId, tasks: doneShells }); } catch (e) { log(`[agy-acp idle] 补唤醒回调异常: ${e.message}`); }
      }
      tryEvictQuiet();
    };
    const timer = setIntervalFn(() => {
      if (!isCurrentOpenMount()) {
        stop();
        return;
      }
      // 前台轮次仍在 sealSessionAsync / endRun 收尾期时延后收割与补唤醒，避免与前台回合重叠（TLA-P1-2）
      if (hasActiveForegroundRun() || hasActiveIdleBurst()) { resetShellGone(); return; }
      const shells = pendingWatchShells();
      if (!shells.length) { clearBgWatch(); return; }
      const now = nowFn();
      let probe;
      try {
        probe = probeBgShell(entry.client?.child?.pid, {
          daemonChildKeys: entry.daemonChildKeys,
          sessionId,
          tasks: shells,
          now,
          brainDir,
          isPidAlive,
        });
      } catch { /* 探测子进程异常时按 fail-closed 保守视为活跃 */
        probe = { active: true, reason: "probe-err" };
      }
      if (!probe?.active) {
        if (!shellGoneSince) { shellGoneSince = now; return; }
        if (now - shellGoneSince < graceMs) return;
        if (!isCurrentOpenMount() || hasActiveForegroundRun() || hasActiveIdleBurst()) return;
        clearBgWatch();
        reapShells(shells);
        return;
      }
      shellGoneSince = 0;
      // 多 shell 并发时逐个核对各自 childKey 与日志落稳，已退出的个体单独收割（P1-9）
      if (shells.length > 1) {
        const liveKids = listChildren(entry.client?.child?.pid);
        if (!liveKids) return;
        const liveKeys = new Set(liveKids.map((c) => c.key));
        const taskDir = brainDir && sessionId ? path.join(brainDir, String(sessionId), ".system_generated", "tasks") : "";
        const ready = [];
        for (const t of shells) {
          const alive = liveKeys.has(t.childKey) || isChildKeyAliveFallback(t.childKey, "/proc", isPidAlive);
          let logHot = false;
          if (!alive && taskDir) {
            const shortId = String(t.id || "").split("/").pop();
            if (/^task-\d+$/.test(shortId)) {
              const mtimeMs = statTaskLogMtime(path.join(taskDir, `${shortId}.log`));
              if (mtimeMs != null && now - mtimeMs < ACP_BG_TASKLOG_SETTLE_MS) logHot = true;
            }
          }
          if (alive || logHot) {
            shellGoneMap.delete(t.id);
            continue;
          }
          const since = shellGoneMap.get(t.id) || 0;
          if (!since) shellGoneMap.set(t.id, now);
          else if (now - since >= graceMs) ready.push(t);
        }
        if (ready.length && isCurrentOpenMount() && !hasActiveForegroundRun() && !hasActiveIdleBurst()) {
          reapShells(ready);
          if (stopped || !pendingWatchShells().length) clearBgWatch();
        }
      }
    }, pollMs);
    timer?.unref?.();
    bgWatchTimer = timer;
    return true;
  };

  /** idleBurst 开启时同步摘除已退出的待监视后台 shell（C13b + R2-01 P1-N1） */
  const pruneExitedWatchShells = () => {
    let bgPruned = false;
    const watchShells = pendingWatchShells();
    if (!watchShells.length) return false;
    let probe = null;
    try {
      probe = probeBgShell(entry.client?.child?.pid, {
        daemonChildKeys: entry.daemonChildKeys,
        sessionId,
        tasks: watchShells,
        now: nowFn(),
        logSettleMs: 0,
        brainDir,
        isPidAlive,
      });
    } catch { /* 探测子进程异常时按 fail-closed 保守视为活跃 */
      probe = { active: true, reason: "probe-err" };
    }
    const emitPoolShellDone = (rm) => emitShellSubDone(rm, "completed", (ev) => publishEvent({ ...ev, sessionId }));
    if (probe && !probe.active) {
      for (const t of watchShells) {
        entry.nudgedBgTasks?.add(t.id);
        if (removeBgTaskAndDependents(poolScope, entry.bgTasks, t.id, emitPoolShellDone)) bgPruned = true;
      }
    } else {
      const liveNow = listChildren(entry.client?.child?.pid);
      if (liveNow) {
        const liveKeys = new Set(liveNow.map((c) => c.key));
        for (const t of watchShells) {
          if (!t.childKey || liveKeys.has(t.childKey)) continue;
          if (isChildKeyAliveFallback(t.childKey, "/proc", isPidAlive)) continue;
          entry.nudgedBgTasks?.add(t.id);
          if (removeBgTaskAndDependents(poolScope, entry.bgTasks, t.id, emitPoolShellDone)) bgPruned = true;
        }
      }
    }
    if (bgPruned) emitPoolBg?.();
    trimNudgedHistory();
    return bgPruned;
  };

  // 空闲常驻池的轻量后台日志与子代理活性轮询（修复进池后 bytes/lastActiveAt 冻结误报「静默」）
  const armPoolBgWatch = () => {
    if (stopped || !isCurrentOpenMount()) { clearPoolBgWatch(); return false; }
    if (poolBgWatchTimer) return true;
    const hasRunningAgents = [...(entry.acpAgents?.values() || [])].some((r) => r && r.status === "running");
    if (!entry.bgTasks?.size && !hasRunningAgents) return false;
    const pollMs = Math.max(120, Math.min(3500, Number(activeBgPollMs) || 3000));
    const timer = setIntervalFn(() => {
      if (!isCurrentOpenMount()) {
        stop();
        return;
      }
      const now = nowFn();
      let changed = pruneExpiredBgTasks(poolScope, entry.bgTasks, now);
      let forceSync = changed;
      const runningAgents = [...(entry.acpAgents?.values() || [])].some((r) => r && r.status === "running");
      if (!entry.bgTasks?.size && !runningAgents) {
        clearPoolBgWatch();
        if (changed || poolBgDirty) { poolBgDirty = false; emitPoolBg?.(); }
        tryEvictQuiet();
        return;
      }
      if ((runningAgents || entry.bgTasks?.size > 0) && discoverBindings({
        sessionId,
        brainDir,
        agents: entry.acpAgents,
        byConv: entry.acpAgentsByConv,
        bgTasks: entry.bgTasks,
        cursor: entry.subagentScanCursor,
        reportedTasks: entry.reportedFinishedTasks,
      })) {
        changed = true;
        forceSync = true;
      }
      const stRes = statLogs({
        bgTasks: entry.bgTasks,
        acpAgents: entry.acpAgents,
        activeSessionId: sessionId,
        brainDir,
        now,
      });
      if (stRes.changed) changed = true;
      if (stRes.forceSync) forceSync = true;
      if (stRes.progressed) entry.lastUsed = now;
      if ((runningAgents || entry.bgTasks?.size > 0) && reconcileSubagents({
        agents: entry.acpAgents,
        bgTasks: entry.bgTasks,
        poolScope,
        sessionId,
        cwd: entry.cwd,
        agentDirs: entry.acpAgentDirs,
        reportedConvs: entry.reportedAgentConvs,
        reportedTasks: entry.reportedFinishedTasks,
        cursor: entry.subagentScanCursor,
        brainDir,
        now,
      })) {
        changed = true;
        forceSync = true;
      }
      if (changed) poolBgDirty = true;
      if (poolBgDirty && (forceSync || now - lastPoolBgSyncAt >= 3500)) {
        poolBgDirty = false;
        lastPoolBgSyncAt = now;
        emitPoolBg?.();
      }
      if (stopped) return;
      const stillRunningAgents = [...(entry.acpAgents?.values() || [])].some((r) => r && r.status === "running");
      if (!entry.bgTasks?.size && !stillRunningAgents) {
        clearPoolBgWatch();
        tryEvictQuiet();
      }
    }, pollMs);
    timer?.unref?.();
    poolBgWatchTimer = timer;
    return true;
  };

  // 空闲自动回收 GC：综合空闲唤醒状态、子代理对账、真实进程 CPU/日志活跃度与后台保活上限
  const armIdleGc = () => {
    if (stopped || !isCurrentMount()) { clearIdleGc(); return false; }
    clearIdleGc();
    const timer = setTimeoutFn(() => {
      if (idleGcTimer === timer) idleGcTimer = null;
      if (entry.idleTimer === timer) entry.idleTimer = null;
      if (!isCurrentMount()) {
        stop();
        return;
      }
      if (isAcpClientDead(entry.client)) {
        stop();
        closeSession(sessionId, { expectedEntry: entry, expectedClient: entry.client });
        return;
      }
      // 空闲唤醒进行中绝不回收常驻进程（P1-7）
      if (hasActiveIdleBurst()) {
        entry.lastUsed = nowFn();
        armIdleGc();
        return;
      }
      // 先对账已完工的子代理，避免幽灵子代理永久拖住空闲回收（C-09）
      const now = nowFn();
      let gcBgChanged = false;
      if (entry.bgTasks?.size > 0 && pruneExpiredBgTasks(poolScope, entry.bgTasks, now)) gcBgChanged = true;
      if (reconcileSubagents({
        agents: entry.acpAgents,
        bgTasks: entry.bgTasks,
        poolScope,
        sessionId,
        cwd: entry.cwd,
        agentDirs: entry.acpAgentDirs,
        reportedConvs: entry.reportedAgentConvs,
        reportedTasks: entry.reportedFinishedTasks,
        cursor: entry.subagentScanCursor,
        brainDir,
        now,
      })) gcBgChanged = true;
      if (gcBgChanged) onBgChange?.([...(entry.bgTasks?.values() || [])]);
      // 回调内若触发了借回/驱逐，绝不复挂定时器或误关新进程
      if (!isCurrentMount()) {
        stop();
        return;
      }
      if (tryEvictQuiet()) return;
      // 查常驻 agy acp 进程的真实活跃度（CPU 滴答或 acp-server-*-<pid>.log 近期写入），不能被 lastUsed 替代
      const actNow = nowFn();
      const act = readChildActive(entry.client?.child?.pid, entry.lastCpuTicks, actNow);
      if (act && act.cpuTicks >= 0) entry.lastCpuTicks = act.cpuTicks;
      if (act?.active) {
        entry.lastUsed = actNow;
        armIdleGc();
        return;
      }
      if (entry.bgTasks?.size > 0) {
        const bgNow = nowFn();
        const hasPersistent = [...entry.bgTasks.values()].some(
          (t) => t.type === "daemon" || (t.type === "monitor" && !t.finiteCron && (!t.oneShot || (t.expiresAt > bgNow)))
        );
        const bgCap = Math.max(idleTtlMs * 3, bgIdleTtlMs);
        if (hasPersistent || bgNow - entry.lastUsed < bgCap) {
          armIdleGc();
          return;
        }
      }
      log(`[agy-acp] 会话 ${sessionId.slice(0, 8)} 空闲超时，回收常驻进程`);
      stop();
      closeSession(sessionId, { expectedEntry: entry, expectedClient: entry.client });
    }, idleTtlMs);
    timer?.unref?.();
    idleGcTimer = timer;
    entry.idleTimer = timer;
    return true;
  };

  entry.stopIdleWatch = stop;
  entry.clearBgWatch = clearBgWatch;
  entry.clearPoolBgWatch = clearPoolBgWatch;

  return {
    get stopped() { return stopped; },
    start() {
      armIdleGc();
      armBgShellWatch();
      armPoolBgWatch();
    },
    stop,
    armBgShellWatch,
    armPoolBgWatch,
    armIdleGc,
    clearBgWatch,
    clearPoolBgWatch,
    clearIdleGc,
    resetShellGone,
    pendingWatchShells,
    pruneExitedWatchShells,
  };
}
