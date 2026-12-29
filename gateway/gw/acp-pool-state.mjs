// ─────────────────────────────────────────────────────────────────────
//  acp-pool-state.mjs —— ACP 进程池共享状态、退役集合与静默/清理原语（L1）
//
//  将“不再接新回合（retired / evictWhenQuiet）”与“可以销毁”彻底解耦：
//  退役进程脱离 ACP_POOL 活跃槽位后移入 ACP_RETIRED_ENTRIES，继续跟踪有限后台任务、
//  权限收紧与静默回收，绝不因同会话新消息到来被误杀。
// ─────────────────────────────────────────────────────────────────────
import { publish } from "./bus.mjs";
import { acpAgentDone } from "./agents.mjs";
import { emitShellSubDone } from "./acp-proc.mjs";
import { clearAllBgExpiryTimers } from "./acp-bgtasks.mjs";

export const ACP_POOL = new Map();
export const ACP_RETIRED_ENTRIES = new Set();
export const ACP_POOL_MAX_SIZE = 6;
export const ACP_LIVE_CLIENTS = new Map(); // client -> { client, originRunId, originStart, sessionId }

let poolScopeSeq = 0;
export function ensureEntryPoolScope(sessionId, entry) {
  if (!entry) return `pool:${sessionId}`;
  if (!entry._poolScope) entry._poolScope = `pool:${sessionId}:${++poolScopeSeq}`;
  return entry._poolScope;
}

export function stopRunningAgentRec(entry, rec, sessionId, reason, at) {
  rec.status = "stopped";
  if (rec.convId) entry.reportedAgentConvs?.delete(rec.convId.toLowerCase());
  let file = null;
  if (entry.cwd && sessionId) {
    try {
      file = acpAgentDone(entry.cwd, sessionId, {
        id: rec.id, dir: entry.acpAgentDirs?.get(rec.id) || null, name: rec.name || "agent",
        status: "stopped", why: reason, report: "", convId: rec.convId || null, logPath: rec.logPath || null,
      });
    } catch { /* 写入子代理终止报告失败可忽略 */ }
  }
  publish({ type: "ag", ...(sessionId ? { sessionId } : {}), k: "done", id: rec.id, status: "stopped", why: reason, ...(file ? { file } : {}), at });
}

export function detachEntryWatches(entry) {
  try { entry.clearIdleDeferred?.(); } catch { /* 清理延迟队列失败可忽略 */ }
  try { entry.stopIdleWatch?.(); } catch { /* 清理统一空闲观察器失败可忽略 */ }
  try { entry.clearBgWatch?.(); } catch { /* 清理后台监听失败可忽略 */ }
  try { entry.clearPoolBgWatch?.(); } catch { /* 清理池后台监听失败可忽略 */ }
}

export function markEntryEvictedAndFlush(entry) {
  entry.evicted = true;
  entry.forceCloseOnRelease = true;
  entry._poolEpoch = (entry._poolEpoch || 0) + 1;
  detachEntryWatches(entry);
  if (entry.idleTimer) { clearTimeout(entry.idleTimer); entry.idleTimer = null; }
  try { entry.flushIdle?.(true); } catch { /* 冲刷空闲状态失败可忽略 */ }
}

export const isAcpClientMarkedForEvict = (c) => {
  const m = c && ACP_LIVE_CLIENTS.get(c);
  return Boolean(m && (m.forceCloseOnRelease || m.evictWhenQuiet));
};

/** 池与 watcher 共用的静默判定：涵盖 busy、burst 打开/活跃、待回放队列/回放中、后台任务与运行中子代理 */
export function hasAcpEntryBgWork(e) {
  if (!e) return false;
  if (e.busy || e.idleBurstActive || e.idleBurstOpening || e.idleDraining || e.idleRun) return true;
  if (typeof e.hasPendingIdleWork === "function" && e.hasPendingIdleWork()) return true;
  if (Number(e.idleDeferredCount) > 0) return true;
  if (e.bgTasks?.size > 0) return true;
  return [...(e.acpAgents?.values() || [])].some((r) => r && r.status === "running");
}

/** 区分有限后台任务（会自然结束）与长期常驻项（daemon 或无截止期限的持续 monitor），避免队列无限期等待 */
export function isFiniteBgTask(t) {
  if (!t || t.type === "daemon") return false;
  if (t.type === "monitor") return Boolean(t.oneShot || t.finiteCron || Number(t.expiresAt) > 0);
  return true;
}

/** 非 daemon 后台工作判定：用于借池/重挂时决定退役保活还是显式停止纯 daemon（H06） */
export function hasFiniteAcpEntryBgWork(e) {
  if (!e) return false;
  if (e.busy || e.idleBurstActive || e.idleBurstOpening || e.idleDraining || e.idleRun) return true;
  if (typeof e.hasPendingIdleWork === "function" && e.hasPendingIdleWork()) return true;
  if (Number(e.idleDeferredCount) > 0) return true;
  if ([...(e.acpAgents?.values() || [])].some((r) => r && r.status === "running")) return true;
  if (e.bgTasks?.size > 0) return [...e.bgTasks.values()].some((t) => t && t.type !== "daemon");
  return false;
}

/** 严格有限后台工作判定（排除长期 daemon 与无期限持续 monitor）：仅对此类有限任务延后队列派发，杜绝无期限等待（H06） */
export function hasStrictlyFiniteAcpBgWork(e) {
  if (!e) return false;
  if (e.busy || e.idleBurstActive || e.idleBurstOpening || e.idleDraining || e.idleRun) return true;
  if (typeof e.hasPendingIdleWork === "function" && e.hasPendingIdleWork()) return true;
  if (Number(e.idleDeferredCount) > 0) return true;
  if ([...(e.acpAgents?.values() || [])].some((r) => r && r.status === "running")) return true;
  if (e.bgTasks?.size > 0) return [...e.bgTasks.values()].some(isFiniteBgTask);
  return false;
}

export function isEntryTrackedInPoolOrRetired(sessionId, entry) {
  if (!sessionId || !entry) return false;
  if (ACP_POOL.get(sessionId) === entry) return true;
  return Boolean(entry.retired && entry.sessionId === sessionId && ACP_RETIRED_ENTRIES.has(entry));
}

export function allEntriesForSession(sessionId) {
  const out = [];
  if (!sessionId) return out;
  const active = ACP_POOL.get(sessionId);
  if (active) out.push(active);
  for (const e of ACP_RETIRED_ENTRIES) {
    if (e && e !== active && e.sessionId === sessionId) out.push(e);
  }
  return out;
}

export function allTrackedPoolEntries() {
  const out = [];
  const seen = new Set();
  for (const [sid, e] of ACP_POOL.entries()) {
    if (!e || seen.has(e)) continue;
    seen.add(e);
    out.push([sid, e]);
  }
  for (const e of ACP_RETIRED_ENTRIES) {
    if (!e || seen.has(e)) continue;
    seen.add(e);
    out.push([e.sessionId || "", e]);
  }
  return out;
}

export function settleEntryOnDestroy(entry, sessionId, { reason = "已停止" } = {}) {
  if (!entry || entry._destroyedSettled) return;
  entry._destroyedSettled = true;
  const sid = sessionId || entry.sessionId || "";
  const nowAt = Date.now();
  let hadBg = false;
  if (entry.bgTasks?.size) {
    hadBg = true;
    for (const item of [...entry.bgTasks.values()]) {
      emitShellSubDone(item, "stopped", (ev) => publish({ ...ev, ...(sid ? { sessionId: sid } : {}) }));
    }
    entry.bgTasks.clear();
  }
  if (entry.acpAgents?.size) {
    for (const rec of entry.acpAgents.values()) {
      if (rec && rec.status === "running") stopRunningAgentRec(entry, rec, sid, reason, nowAt);
    }
  }
  if (entry.idleRun) { entry.idleRun.bgList = []; entry.idleRun.bg = 0; }
  if (hadBg) { try { entry.onBgChange?.([]); } catch { /* 清理后台列表回调异常可忽略 */ } }
}

export function isAcpClientDead(client) {
  return !client || client.closed || !!(client.child && (client.child.exitCode != null || client.child.signalCode != null));
}

export function clearEntryScopeTimers(sessionId, entry) {
  if (entry?._poolScope) clearAllBgExpiryTimers(entry._poolScope);
  else clearAllBgExpiryTimers(`pool:${sessionId}`);
}
