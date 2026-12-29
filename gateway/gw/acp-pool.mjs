// ─────────────────────────────────────────────────────────────────────
//  acp-pool.mjs —— 常驻 ACP 进程池、后台任务定时清理与会话关闭管理
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import { log } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { registerAcpIdleBurstForProvider } from "./runs.mjs";
import { publish } from "./bus.mjs";
import { emitShellSubDone, killBgChildTree } from "./acp-proc.mjs";
import { ACP_KILL_GRACE_MS, killAcpChild } from "./acp-client.mjs";
import { mapUiModeToAcp } from "./acp-events.mjs";
import { dispatchPermSync, ensureEntryPermSync } from "./acp-handshake.mjs";
import { armBgExpiryTimer, clearAllBgExpiryTimers, clearBgExpiryTimer, pruneExpiredBgTasks, reconcileBgTasksFromList, recordRetiredTaskRef, removeBgTaskAndDependents } from "./acp-bgtasks.mjs";
import {
  ACP_LIVE_CLIENTS, ACP_POOL, ACP_POOL_MAX_SIZE, ACP_RETIRED_ENTRIES, allEntriesForSession,
  allTrackedPoolEntries, clearEntryScopeTimers, detachEntryWatches, ensureEntryPoolScope,
  hasAcpEntryBgWork, hasFiniteAcpEntryBgWork, hasStrictlyFiniteAcpBgWork, isAcpClientDead, isAcpClientMarkedForEvict,
  isEntryTrackedInPoolOrRetired, markEntryEvictedAndFlush, settleEntryOnDestroy, stopRunningAgentRec,
} from "./acp-pool-state.mjs";

const finalizeClose = (entry, graceMs = ACP_KILL_GRACE_MS) => {
  try { entry.client.close(); } catch { /* 关闭客户端失败可忽略 */ }
  killAcpChild(entry.client.child, graceMs);
};

export {
  ACP_LIVE_CLIENTS, ACP_POOL, ACP_POOL_MAX_SIZE, ACP_RETIRED_ENTRIES,
  armBgExpiryTimer, clearAllBgExpiryTimers, clearBgExpiryTimer, ensureEntryPoolScope,
  hasAcpEntryBgWork, hasFiniteAcpEntryBgWork, isAcpClientDead, isAcpClientMarkedForEvict,
  pruneExpiredBgTasks, reconcileBgTasksFromList, recordRetiredTaskRef, removeBgTaskAndDependents,
  settleEntryOnDestroy,
};

/** 扩展变更延后回收项在后台活动全部归零后立即关池（不打断在跑回合与收尾），并通知队列泵出 */
export function closeAcpEntryIfQuietAndMarked(sessionId, entry) {
  if (!sessionId || !entry || !entry.evictWhenQuiet || entry.evicted) return false;
  if (!isEntryTrackedInPoolOrRetired(sessionId, entry) || hasAcpEntryBgWork(entry)) return false;
  return closeAcpSession(sessionId, { expectedEntry: entry, expectedClient: entry.client });
}

/** 唯一写者入口：标记池条目释放时必须销毁而非回池（供回合在途残留超时等场景调用） */
export function markAcpEntryForceClose(entry) {
  if (entry) entry.forceCloseOnRelease = true;
}

/** 核验给定 entry 是否仍为该 sessionId 在池中或退役保活集合中的当前有效对象 */
export function isAcpPoolEntryCurrent(sessionId, entry, { requireIdle = true, requireOpen = true } = {}) {
  if (!sessionId || !entry) return false;
  if (!isEntryTrackedInPoolOrRetired(sessionId, entry)) return false;
  if (entry.evicted || entry.forceCloseOnRelease) return false;
  if (requireIdle && entry.busy) return false;
  if (requireOpen && entry.client?.closed) return false;
  return true;
}

/** 将标记为静默退出的活跃后台条目移入退役集合，释放活跃槽位但不中断正在执行的有限任务（H06） */
export function retireAcpPoolEntry(sessionId, entry) {
  if (!sessionId || !entry || entry.evicted) return false;
  if (ACP_POOL.get(sessionId) === entry) ACP_POOL.delete(sessionId);
  entry.retired = true;
  entry.evictWhenQuiet = true;
  entry.sessionId = sessionId;
  ACP_RETIRED_ENTRIES.add(entry);
  return true;
}

function findMatchingTrackedEntry(sessionId, { expectedEntry = null, expectedClient = null } = {}) {
  if (expectedEntry) {
    if (isEntryTrackedInPoolOrRetired(sessionId, expectedEntry)) {
      if (expectedClient && expectedEntry.client !== expectedClient) return null;
      return expectedEntry;
    }
    return null;
  }
  const active = sessionId && ACP_POOL.get(sessionId);
  if (active && (!expectedClient || active.client === expectedClient)) return active;
  if (expectedClient) {
    for (const e of ACP_RETIRED_ENTRIES) {
      if (e && e.client === expectedClient && (!sessionId || e.sessionId === sessionId)) return e;
    }
  }
  return null;
}

/** 同步从池或退役集合摘除并清理定时器/子代理状态，供登出与按对象身份回收使用 */
export function evictAcpSessionForLogout(sessionId, { expectedEntry = null, expectedClient = null } = {}) {
  const entry = findMatchingTrackedEntry(sessionId, { expectedEntry, expectedClient });
  if (!entry) return null;
  clearEntryScopeTimers(sessionId, entry);
  markEntryEvictedAndFlush(entry);
  if (ACP_POOL.get(sessionId) === entry) ACP_POOL.delete(sessionId);
  ACP_RETIRED_ENTRIES.delete(entry);
  ACP_LIVE_CLIENTS.delete(entry.client);
  settleEntryOnDestroy(entry, sessionId);
  return { entry, finalize: (immediate = false) => finalizeClose(entry, immediate ? 0 : ACP_KILL_GRACE_MS) };
}

/** 按对象身份撤销已退出/关闭的池条目（供 client onClose 调用）：绝不误伤同 sid 新对象且永久阻止旧对象复活 */
export function revokeAcpPoolEntry(sessionId, entry, { reason = "已停止" } = {}) {
  if (!entry) return false;
  const wasDraining = Boolean(entry.evictWhenQuiet || entry.retired);
  markEntryEvictedAndFlush(entry);
  ACP_LIVE_CLIENTS.delete(entry.client);
  const inPool = Boolean(sessionId && ACP_POOL.get(sessionId) === entry);
  const inRetired = ACP_RETIRED_ENTRIES.delete(entry);
  if (inPool || inRetired) {
    if (inPool) ACP_POOL.delete(sessionId);
    clearEntryScopeTimers(sessionId, entry);
    settleEntryOnDestroy(entry, sessionId, { reason });
    if (wasDraining && sessionId) setImmediate(() => notifyIdleSettled(sessionId));
    return true;
  }
  return false;
}

/** 池容量淘汰：超限时优先清最久未用且无后台任务/待回放/在跑子代理的 quiet 项，始终排除 busy、活动 idleBurst 与 idleRun */
export function evictExcessAcpPoolEntries({ maxSize = ACP_POOL_MAX_SIZE, excludeEntry = null } = {}) {
  const cap = Math.max(1, Number(maxSize) || ACP_POOL_MAX_SIZE);
  const evictedSids = [];
  while (ACP_POOL.size > cap) {
    const idleEntries = [...ACP_POOL.entries()].filter(
      ([, v]) => v && v !== excludeEntry && !v.busy && !v.idleBurstActive && !v.idleBurstOpening && !v.idleDraining && !v.idleRun && !(typeof v.hasPendingIdleWork === "function" && v.hasPendingIdleWork())
    );
    if (!idleEntries.length) break;
    const quietEntries = idleEntries.filter(([, v]) => !hasAcpEntryBgWork(v));
    const pool = quietEntries.length ? quietEntries : idleEntries;
    const oldest = pool.sort((a, b) => (a[1].lastUsed || 0) - (b[1].lastUsed || 0))[0];
    if (!oldest || !closeAcpSession(oldest[0], { expectedEntry: oldest[1], expectedClient: oldest[1].client })) break;
    evictedSids.push(oldest[0]);
  }
  return evictedSids;
}

/** 统一登记入池（单写者）：拒绝已驱逐/已关闭旧对象，若旧槽位为静默退出且有有限后台任务则退役保活而非强杀 */
export function registerAcpPoolEntry(sessionId, entry, {
  prevBeforePool = null, maxSize = ACP_POOL_MAX_SIZE, now = Date.now(), setup = null,
} = {}) {
  const reject = (reason) => {
    if (entry) { entry.evicted = true; entry.forceCloseOnRelease = true; detachEntryWatches(entry); if (reason === "evicted-or-dead") ACP_LIVE_CLIENTS.delete(entry.client); }
    return { ok: false, reason, evictedSids: [] };
  };
  if (!sessionId || !entry) return { ok: false, reason: "invalid", evictedSids: [] };
  if (entry.evicted || entry.forceCloseOnRelease || entry.evictWhenQuiet || isAcpClientMarkedForEvict(entry.client) || isAcpClientDead(entry.client)) return reject("evicted-or-dead");
  const displaceExisting = (oldEntry) => {
    if (!oldEntry || oldEntry === entry) return;
    if (oldEntry.evictWhenQuiet && !oldEntry.evicted && !oldEntry.forceCloseOnRelease && !isAcpClientDead(oldEntry.client) && hasFiniteAcpEntryBgWork(oldEntry)) {
      retireAcpPoolEntry(sessionId, oldEntry);
    } else {
      closeAcpSession(sessionId, { expectedEntry: oldEntry, expectedClient: oldEntry.client });
    }
  };
  const cur = ACP_POOL.get(sessionId);
  if (cur && cur !== entry) {
    if (cur.busy) return reject("slot-busy");
    displaceExisting(cur);
  } else if (prevBeforePool && prevBeforePool !== entry && ACP_POOL.get(sessionId) === prevBeforePool) {
    displaceExisting(prevBeforePool);
  }
  const afterClose = ACP_POOL.get(sessionId);
  if (entry.evicted || entry.forceCloseOnRelease || entry.evictWhenQuiet || isAcpClientDead(entry.client) || (afterClose && afterClose !== entry)) {
    return reject("race-aborted");
  }
  detachEntryWatches(entry);
  if (entry.idleTimer) { clearTimeout(entry.idleTimer); entry.idleTimer = null; }
  entry.sessionId = sessionId;
  entry.evicted = false;
  entry.retired = false;
  entry.forceCloseOnRelease = false;
  entry.evictWhenQuiet = false;
  entry._destroyedSettled = false;
  entry.idleRun = null;
  entry.idleBurstActive = false;
  entry.idleBurstOpening = false;
  entry.idleDraining = false;
  entry.busy = false;
  entry.lastUsed = now;
  const epoch = (entry._poolEpoch || 0) + 1;
  entry._poolEpoch = epoch;
  ACP_POOL.set(sessionId, entry);
  if (typeof setup === "function") setup(entry, epoch);
  const evictedSids = evictExcessAcpPoolEntries({ maxSize, excludeEntry: entry });
  return { ok: ACP_POOL.get(sessionId) === entry, entry, epoch, evictedSids };
}

/** 前台轮次 endRun 完成后放行对应会话的空闲唤醒门闸（含退役保活项，TLA-P1-2 + H05） */
export function releaseAcpIdleGate(sessionId) {
  for (const entry of allEntriesForSession(sessionId)) {
    if (!entry || entry.busy || entry.client?.closed) continue;
    try { entry.releaseIdleGate?.(); } catch { /* 放行空闲门闸失败可忽略 */ }
  }
}

/** 销毁池中（或退役集合中）某个会话的常驻 ACP 进程（未指定 expected 时一并清理活跃槽位与同会话退役项） */
export function closeAcpSession(sessionId, { immediate = false, expectedEntry = null, expectedClient = null } = {}) {
  let notifyDrained = false;
  const closeOne = (evicted) => {
    const { entry, finalize } = evicted;
    if (entry.evictWhenQuiet || entry.retired) notifyDrained = true;
    if (!immediate && entry.canClose && entry.client && !entry.client.closed) {
      entry.client.request("session/close", { sessionId }, 600)
        .catch(() => { /* session/close 超时或进程已退出，继续收尾 */ })
        .finally(() => finalize(false));
      return true;
    }
    finalize(immediate);
    return true;
  };
  const targets = (expectedEntry || expectedClient) ? [null] : allEntriesForSession(sessionId);
  let any = false;
  for (const target of targets) {
    const evicted = evictAcpSessionForLogout(sessionId, target ? { expectedEntry: target, expectedClient: target.client } : { expectedEntry, expectedClient });
    if (evicted && closeOne(evicted)) any = true;
  }
  if (any && notifyDrained && sessionId) setImmediate(() => notifyIdleSettled(sessionId));
  return any;
}

/** 按 sessionId + key 校验对象身份并一次性借出空闲常驻条目：
 *  evictWhenQuiet 且有有限后台任务时移入退役集合保活而非强杀；仅长期 daemon 时按显式停机策略回收（H06）。 */
export function borrowAcpPoolEntry(sessionId, pKey) {
  if (!sessionId) return { entry: null, reused: false };
  const hit = ACP_POOL.get(sessionId);
  if (!hit || hit.busy) return { entry: null, reused: false };
  if (hit.evictWhenQuiet && !hit.evicted && !hit.forceCloseOnRelease && !isAcpClientDead(hit.client)) {
    if (hasFiniteAcpEntryBgWork(hit)) {
      retireAcpPoolEntry(sessionId, hit);
      return { entry: null, reused: false, retired: true };
    }
    if (hit.bgTasks?.size) log(`[acp-pool] 显式停止仅含长期 daemon 的待退出进程以启动新回合 (${sessionId.slice(0, 8)})`);
    closeAcpSession(sessionId, { expectedEntry: hit, expectedClient: hit.client });
    return { entry: null, reused: false };
  }
  const alive = !hit.evicted && !hit.forceCloseOnRelease && !hit.evictWhenQuiet && !isAcpClientDead(hit.client);
  if (!alive || hit.key !== pKey) {
    closeAcpSession(sessionId, { expectedEntry: hit, expectedClient: hit.client });
    return { entry: null, reused: false };
  }
  detachEntryWatches(hit);
  if (hit.idleBurstActive || hit.idleRun) {
    try { hit.client?.notify("session/cancel", { sessionId }); } catch { /* 取消未完 idleBurst 失败可忽略 */ }
    try { hit.flushIdle?.(true, { aborted: true }); } catch { /* 收口未完 idleBurst 失败可忽略 */ }
  } else {
    try { hit.flushIdle?.(true); } catch { /* 冲刷空闲状态失败可忽略 */ }
  }
  if (hit.idleTimer) { clearTimeout(hit.idleTimer); hit.idleTimer = null; }
  if (ACP_POOL.get(sessionId) !== hit || hit.busy || hit.evicted || hit.forceCloseOnRelease || hit.evictWhenQuiet || isAcpClientDead(hit.client)) {
    if (ACP_POOL.get(sessionId) === hit && !hit.busy) {
      closeAcpSession(sessionId, { expectedEntry: hit, expectedClient: hit.client });
    }
    return { entry: null, reused: false };
  }
  hit._poolEpoch = (hit._poolEpoch || 0) + 1;
  hit.busy = true;
  return { entry: hit, reused: true };
}

/** 按 client / entry 对象身份销毁进程：仅当池中或退役集合当前对象身份一致时移池，绝不按 sid 误关新进程 */
export function destroyAcpClientByIdentity({ client, sessionId = null, entry = null, immediate = false } = {}) {
  if (!client) return false;
  ACP_LIVE_CLIENTS.delete(client);
  const matched = findMatchingTrackedEntry(sessionId, { expectedEntry: entry, expectedClient: client });
  if (matched) {
    closeAcpSession(matched.sessionId || sessionId, { immediate, expectedEntry: matched, expectedClient: client });
    return true;
  }
  finalizeClose({ client }, immediate ? 0 : ACP_KILL_GRACE_MS);
  return true;
}

/** 查询会话在池中的当前占位身份，供回合终结器判定 park / destroy 互斥二选一 */
export function inspectAcpPoolSlot(sessionId, entry = null, client = null) {
  const prevBeforePool = sessionId ? ACP_POOL.get(sessionId) : null;
  const prevOtherBusy = !!(prevBeforePool && prevBeforePool !== entry && prevBeforePool.busy);
  const evictedOrForced = !!(entry?.evicted || entry?.forceCloseOnRelease || entry?.evictWhenQuiet || isAcpClientMarkedForEvict(client || entry?.client));
  return { prevBeforePool, prevOtherBusy, evictedOrForced };
}

function forEachLiveSessionMeta(sessionId, fn) {
  const sid = String(sessionId);
  for (const e of allEntriesForSession(sid)) {
    if (e && !e.client?.closed) fn(e);
  }
  for (const meta of ACP_LIVE_CLIENTS.values()) {
    if (meta && !meta.client?.closed && String(meta.sessionId || "") === sid) fn(meta);
  }
}

/** 查询某会话当前存活（在途或常驻池中）的运行中 ACP 子代理 toolId 集合（供 GET /api/session/:id/agents 对账，P0-10） */
export function getLiveAcpAgentIds(sessionId) {
  const out = new Set();
  if (!sessionId) return out;
  forEachLiveSessionMeta(sessionId, (m) => {
    for (const rec of m.acpAgents?.values() || []) {
      if (rec && rec.status === "running" && rec.id) out.add(String(rec.id));
    }
  });
  return out;
}

/** 查询某会话当前内存中的 ACP 子代理记录（标准 k:"spawn" 形态，供尚未落盘新会话的 /agents 接口返回，P0-10） */
export function getLiveAcpAgentRecords(sessionId) {
  if (!sessionId) return [];
  const seen = new Map();
  forEachLiveSessionMeta(sessionId, (m) => {
    for (const rec of m.acpAgents?.values() || []) {
      if (!rec || !rec.id || seen.has(rec.id)) continue;
      const d = m.acpAgentDirs?.get(rec.id) || null;
      seen.set(rec.id, {
        at: rec.startedAt || Date.now(), k: "spawn", id: String(rec.id), tool: String(rec.id),
        name: String(rec.name || "agent"), parent: null, depth: 1, bg: true,
        file: d ? path.join(d, "brief.md") : null, by: "main",
      });
    }
  });
  return [...seen.values()];
}

/** 按起跑时继承的 CCAPP_RUN_ID 反查当前存活 ACP 客户端对应的 sessionId（池化进程跨轮次建档用，7.3） */
export function acpSessionByRunId(runId) {
  const rid = String(runId || "");
  if (!rid) return "";
  for (const entry of [...ACP_POOL.values(), ...ACP_RETIRED_ENTRIES, ...ACP_LIVE_CLIENTS.values()]) {
    if (entry && !entry.client?.closed && entry.originRunId === rid && entry.sessionId) return entry.sessionId;
  }
  return "";
}

/** 返回所有未关闭的 ACP 进程起跑编号与启动时刻 [originRunId, originStart]，供 leftoverProcs 豁免（7.3） */
export function acpActiveOriginRuns() {
  const out = new Map();
  for (const e of [...ACP_POOL.values(), ...ACP_RETIRED_ENTRIES, ...ACP_LIVE_CLIENTS.values()]) {
    const rid = e?.originRunId;
    if (!rid || isAcpClientDead(e?.client)) continue;
    if (!out.has(rid) || (e.originStart != null && out.get(rid) == null)) out.set(rid, e.originStart ?? null);
  }
  return [...out.entries()];
}

/** 查询常驻 ACP 进程池（含退役保活项）中正在后台运行的任务列表（供前端顶部后台任务条展示） */
export function getAcpPoolBg(sessionId) {
  if (sessionId) {
    const list = [];
    for (const e of allEntriesForSession(sessionId)) {
      if (!e?.bgTasks?.size) continue;
      pruneExpiredBgTasks(e._poolScope || `pool:${sessionId}`, e.bgTasks);
      if (e.bgTasks.size) list.push(...e.bgTasks.values());
    }
    return list;
  }
  const out = {};
  for (const [sid, e] of allTrackedPoolEntries()) {
    if (!sid || !e.bgTasks?.size) continue;
    pruneExpiredBgTasks(e._poolScope || `pool:${sid}`, e.bgTasks);
    if (e.bgTasks.size) (out[sid] ||= []).push(...e.bgTasks.values());
  }
  return out;
}

/** 查询常驻 ACP 进程池（含退役保活项）中正在推送空闲后台回报的虚拟轮次（供 /api/state 对账识别） */
export function getAcpIdleRuns() {
  return allTrackedPoolEntries().map(([, e]) => e).filter((e) => e.idleRun).map((e) => e.idleRun);
}

var IDLE_SETTLED_HOOKS;
/** 注册 ACP 空闲冲刷（idleBurst）结束后的唤醒钩子（供 queue.mjs 立即泵出等待中的同会话消息，C-02） */
export function onAcpIdleSettled(fn) {
  if (typeof fn === "function" && !(IDLE_SETTLED_HOOKS ||= []).includes(fn)) IDLE_SETTLED_HOOKS.push(fn);
}
export function notifyIdleSettled(sessionId) {
  for (const fn of IDLE_SETTLED_HOOKS || []) { try { fn(sessionId); } catch { /* 空闲结束回调异常可忽略 */ } }
}

/** 查询某会话当前是否正处于空闲冲刷、待回放或有限后台任务静默排空期，用于队列泳道互斥（C-02 + H05 + H06） */
export function hasAcpIdleBurst(sessionId) {
  if (!sessionId) return false;
  for (const e of allEntriesForSession(sessionId)) {
    if (!e || e.evicted) continue;
    if (e.idleBurstActive || e.idleBurstOpening || e.idleDraining || e.idleRun) return true;
    if (typeof e.hasPendingIdleWork === "function" && e.hasPendingIdleWork()) return true;
    if (Number(e.idleDeferredCount) > 0) return true;
    if (e.evictWhenQuiet && hasStrictlyFiniteAcpBgWork(e)) return true;
  }
  return false;
}

registerAcpIdleBurstForProvider((providerId) => {
  if (!providerId) return false;
  for (const [, e] of allTrackedPoolEntries()) {
    if (!e || (!e.idleBurstActive && !e.idleRun)) continue;
    if (e.provider ? e.provider === providerId : (providerId === "openai" ? !!e.ignoreAgentWindow : true)) {
      return true;
    }
  }
  return false;
});

/** 显式停止正在进行中的 ACP 空闲冲刷（按 idleRun.id 或 sessionId；不传参则停掉全部） */
export function abortAcpIdleBurst(idOrSid = null) {
  let stopped = false;
  for (const [sid, e] of allTrackedPoolEntries()) {
    if (!e || (!e.idleBurstActive && !e.idleRun)) continue;
    if (idOrSid && e.idleRun?.id !== idOrSid && sid !== idOrSid) continue;
    try { e.client?.notify("session/cancel", { sessionId: sid }); } catch (err) { log(`[acp-pool] 发送 idle cancel 通知失败 (${sid})：${err?.message || err}`); }
    try { e.flushIdle?.(false, { aborted: true }); } catch (err) { log(`[acp-pool] 冲刷 idle 缓存失败 (${sid})：${err?.message || err}`); }
    stopped = true;
  }
  return stopped;
}

/** 全局切权限模式或开启安全模式时同步更新 ACP 池及退役保活集合中所有项的 permMode */
export function setAcpPoolPermMode(mode, { clampOnly = false } = {}) {
  if (!mode) return 0;
  const isPermissive = (m) => m === "bypassPermissions" || m === "acceptEdits" || m === "auto";
  let n = 0;
  for (const [sid, e] of allTrackedPoolEntries()) {
    if (!e) continue;
    const isRestricted = !!(e.restrictedRun || e.restrictMode || e.unattended || (Array.isArray(e.allowedTools) && e.allowedTools.length > 0) || (Array.isArray(e.disallowedTools) && e.disallowedTools.length > 0));
    if (e.spawnedSkipPerms && mode !== "bypassPermissions") {
      if (e.busy) {
        e.forceCloseOnRelease = true;
        if (clampOnly) {
          try { e.onForceDowngrade?.(); } catch { /* 强降权回调失败可忽略 */ }
        }
        n++;
        continue;
      }
      if (e.idleBurstActive || e.idleRun) {
        try { e.client?.notify("session/cancel", { sessionId: sid }); } catch { /* 降权取消空闲冲刷失败可忽略 */ }
        try { e.flushIdle?.(true, { aborted: true }); } catch { /* 降权冲刷空闲状态失败可忽略 */ }
      }
      closeAcpSession(sid, { immediate: true, expectedEntry: e, expectedClient: e.client });
      n++;
      continue;
    }
    if (e.busy) continue;
    const ps = ensureEntryPermSync(e);
    const isParked = () => !e.busy && !e.evicted && !e.forceCloseOnRelease && isEntryTrackedInPoolOrRetired(sid, e);
    const syncPoolMode = (targetSrv, { failClosed = false, logPrefix = "同步权限模式失败" } = {}) => {
      if (!e.client || e.client.closed) return;
      const modeId = mapUiModeToAcp(targetSrv, e.modes?.availableModes);
      if (!modeId) {
        if (failClosed || ps.appliedMode !== targetSrv || ps.inFlight) { ps.seq++; ps.dirty = true; e.permSyncDirty = true; }
        if (failClosed) closeAcpSession(sid, { immediate: true, expectedEntry: e, expectedClient: e.client });
        else if (ps.appliedMode !== targetSrv) log(`[acp-pool] ⚠️ ${logPrefix} (${sid.slice(0, 8)} -> ${targetSrv}): 未匹配可用 modeId`);
        return;
      }
      dispatchPermSync({
        ps,
        entry: e,
        targetMode: targetSrv,
        shouldSend: (seq) => seq === ps.seq && isParked() && Boolean(e.client && !e.client.closed),
        sendRpc: () => e.client.request("session/set_mode", { sessionId: sid, modeId }, 5000),
        canCommit: isParked,
        onError: (err) => {
          log(`[acp-pool] ⚠️ ${logPrefix} (${sid.slice(0, 8)} -> ${targetSrv}): ${err?.message || err}`);
          if (failClosed && isEntryTrackedInPoolOrRetired(sid, e) && !e.busy) {
            closeAcpSession(sid, { immediate: true, expectedEntry: e, expectedClient: e.client });
          }
        },
      });
    };
    if (clampOnly) {
      if (!isPermissive(e.permMode) && !isPermissive(e.appliedPermMode) && !isPermissive(ps.appliedMode) && !ps.dirty && !ps.inFlight) continue;
      e.permMode = "default";
      if (e.idleRun) e.idleRun.permMode = "default";
      syncPoolMode("default", { failClosed: true, logPrefix: "降权权限模式失败" });
      n++;
      continue;
    }
    if (isRestricted && isPermissive(mode)) continue;
    const wasPermissive = isPermissive(e.permMode) || isPermissive(e.appliedPermMode) || isPermissive(ps.appliedMode) || Boolean(ps.dirty || ps.inFlight);
    e.permMode = mode;
    if (e.idleRun) e.idleRun.permMode = mode;
    if (!isPermissive(mode) && wasPermissive) {
      syncPoolMode(mode, { failClosed: true, logPrefix: "降权权限模式失败" });
    } else if ((e.idleBurstActive || e.idleRun) && e.client && !e.client.closed) {
      syncPoolMode(mode);
    } else if (ps.inFlight) { ps.seq++; ps.dirty = true; e.permSyncDirty = true; }
    n++;
  }
  return n;
}

/** 停止某个 ACP 会话的后台任务（覆盖活跃槽位与退役保活项，不发全会话 session/cancel） */
export function stopAcpBgTask(sessionId, taskId) {
  const entries = allEntriesForSession(sessionId);
  if (!entries.length) return false;
  let anyFound = false;
  for (const entry of entries) {
    if (entry.busy && typeof entry.dropActiveBg === "function" && entry.dropActiveBg(taskId)) { anyFound = true; continue; }
    const poolScope = entry._poolScope || `pool:${sessionId}`;
    entry.nudgedBgTasks ||= new Set();
    entry.retiredTaskIds ||= new Set();
    const stoppedAgents = [], stoppedShells = [];
    const retireAndKillShell = (item) => {
      if (!item) return;
      if ((item.type === "shell" || item.type === "daemon") && typeof item.childKey === "string" && item.childKey.length > 0) {
        try { killBgChildTree(entry.client?.child?.pid, item.childKey); } catch { /* 终止后台子进程失败可忽略 */ }
      }
      recordRetiredTaskRef(entry.retiredTaskIds, item.id);
      recordRetiredTaskRef(entry.retiredTaskIds, item.taskId);
      recordRetiredTaskRef(entry.retiredTaskIds, item.logPath);
    };
    let found = false;
    if (taskId) {
      const tid = String(taskId);
      const matchTask = (x) => {
        if (!x) return false;
        const a = String(x.id || ""), b = String(x.taskId || "");
        return a === tid || b === tid || (!tid.includes("/") && (a.endsWith("/" + tid) || b.endsWith("/" + tid)));
      };
      const item = entry.bgTasks?.get(tid) || [...(entry.bgTasks?.values() || [])].find(matchTask) || null;
      const rec = entry.acpAgents?.get(item?.id || tid) || entry.acpAgents?.get(tid) || null;
      if (rec && rec.status === "running" && (!item || item.type === "agent" || item.type === "workflow")) { stoppedAgents.push(rec); found = true; }
      recordRetiredTaskRef(entry.retiredTaskIds, tid);
      if (item) {
        found = true;
        entry.nudgedBgTasks.add(item.id);
        if (item.taskId) entry.nudgedBgTasks.add(item.taskId);
        retireAndKillShell(item);
      }
      if (removeBgTaskAndDependents(poolScope, entry.bgTasks, tid, (rm) => stoppedShells.push(rm), rec?.convId ? [rec.convId] : null)) found = true;
    } else {
      for (const item of entry.bgTasks?.values() || []) {
        found = true; retireAndKillShell(item); stoppedShells.push(item); entry.nudgedBgTasks.add(item.id);
      }
      for (const rec of entry.acpAgents?.values() || []) {
        if (rec && rec.status === "running") { stoppedAgents.push(rec); found = true; }
      }
      clearEntryScopeTimers(sessionId, entry);
      entry.bgTasks?.clear();
    }
    if (!found && taskId) continue;
    anyFound = true;
    for (const shItem of stoppedShells) emitShellSubDone(shItem, "stopped", (ev) => publish({ ...ev, sessionId }));
    const nowAt = Date.now();
    for (const rec of stoppedAgents) stopRunningAgentRec(entry, rec, sessionId, "已停止", nowAt);
    if (entry.idleRun) {
      const curList = [...(entry.bgTasks?.values() || [])];
      entry.idleRun.bgList = curList;
      entry.idleRun.bg = curList.length;
    }
    const hasWatchableShell = [...(entry.bgTasks?.values() || [])].some((t) => t && t.type === "shell" && typeof t.childKey === "string" && t.childKey.length > 0 && !entry.nudgedBgTasks.has(t.id));
    if (!hasWatchableShell) { try { entry.clearBgWatch?.(); } catch { /* 清理后台监听失败可忽略 */ } }
    const hasRunningAgents = [...(entry.acpAgents?.values() || [])].some((r) => r && r.status === "running");
    if (!entry.bgTasks?.size && !hasRunningAgents) { try { entry.clearPoolBgWatch?.(); } catch { /* 清理池后台监听失败可忽略 */ } }
    if (!taskId && !entry.busy && !entry.idleBurstActive && (!entry.bgTasks || entry.bgTasks.size === 0)) closeAcpSession(sessionId, { expectedEntry: entry, expectedClient: entry.client });
    else if (!entry.busy && !closeAcpEntryIfQuietAndMarked(sessionId, entry) && entry.evictWhenQuiet && !hasAcpIdleBurst(sessionId)) {
      setImmediate(() => notifyIdleSettled(sessionId));
    }
  }
  return anyFound || !taskId;
}

/** 扩展配置变更后回收常驻 ACP 进程：静默空闲项立关，busy 项标释放即关，后台/待回放活跃空闲项标 evictWhenQuiet 等静默即关 */
export function evictAcpPoolForExtChange({ reason = "ext_changed" } = {}) {
  let closed = 0, deferred = 0;
  const seen = new Set();
  for (const [sid, entry] of allTrackedPoolEntries()) {
    if (!entry) continue;
    if (entry.client) seen.add(entry.client);
    if (hasAcpEntryBgWork(entry)) {
      if (entry.busy) markAcpEntryForceClose(entry); else entry.evictWhenQuiet = true;
      deferred++; continue;
    }
    if (closeAcpSession(sid, { expectedEntry: entry, expectedClient: entry.client })) closed++;
  }
  for (const [client, meta] of ACP_LIVE_CLIENTS.entries()) {
    if (!client || seen.has(client) || isAcpClientDead(client) || !meta) continue;
    meta.forceCloseOnRelease = true; deferred++;
  }
  if (closed || deferred) log(`[acp-pool] 扩展变更（${reason}）：关闭 ${closed} 个空闲进程，延后回收 ${deferred} 个活跃进程`);
  return { closed, deferred };
}

/** 网关关闭或测试收尾时清理所有常驻及退役 ACP 进程 */
export function closeAllAcpClients() {
  for (const [sid, e] of allTrackedPoolEntries()) closeAcpSession(sid, { immediate: true, expectedEntry: e, expectedClient: e.client });
  ACP_RETIRED_ENTRIES.clear();
  for (const [client] of [...ACP_LIVE_CLIENTS]) {
    ACP_LIVE_CLIENTS.delete(client);
    try { client.close(); } catch { /* 关闭客户端失败可忽略 */ }
    if (client.child) killAcpChild(client.child, 0);
  }
}

onShutdown("ACP 会话池", () => closeAllAcpClients());

/** 查询常驻 ACP_POOL（含退役集合）存活子进程对应的 sessionId（供 run.mjs privWitness 池化兜底，C-01） */
export function acpPoolSessionForPid(anc, top) {
  for (const [, entry] of allTrackedPoolEntries()) {
    const c = entry?.client?.child;
    if (!c || !c.pid || c.exitCode !== null || c.signalCode !== null) continue;
    if (anc === process.pid ? top === c.pid : anc === c.pid) return entry.sessionId || "";
  }
  return "";
}

