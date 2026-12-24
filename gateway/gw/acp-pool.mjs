// ─────────────────────────────────────────────────────────────────────
//  acp-pool.mjs —— 常驻 ACP 进程池、后台任务定时清理与会话关闭管理
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import { log } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { registerAcpIdleBurstForProvider } from "./runs.mjs";
import { publish } from "./bus.mjs";
import { acpAgentDone } from "./agents.mjs";
import { emitShellSubDone, killBgChildTree } from "./acp-proc.mjs";
import { ACP_KILL_GRACE_MS, killAcpChild } from "./acp-client.mjs";
import { mapUiModeToAcp } from "./acp-events.mjs";
import { dispatchPermSync, ensureEntryPermSync } from "./acp-handshake.mjs";
import {
  armBgExpiryTimer, clearAllBgExpiryTimers, clearBgExpiryTimer, pruneExpiredBgTasks,
  reconcileBgTasksFromList, recordRetiredTaskRef, removeBgTaskAndDependents,
} from "./acp-bgtasks.mjs";

export {
  armBgExpiryTimer, clearAllBgExpiryTimers, clearBgExpiryTimer, pruneExpiredBgTasks,
  reconcileBgTasksFromList, recordRetiredTaskRef, removeBgTaskAndDependents,
};

// 按 sessionId 保活的常驻 ACP 客户端池：同一会话同配置直接复用进程，避免每轮重启 agy
export const ACP_POOL = new Map();
export const ACP_POOL_MAX_SIZE = 6;
// 所有未关闭的 ACP 客户端（含尚在首轮握手/执行中的冷启进程），用于 CCAPP_RUN_ID 解耦与 leftover 识别
export const ACP_LIVE_CLIENTS = new Map(); // client -> { client, originRunId, originStart, sessionId }

function stopRunningAgentRec(entry, rec, sessionId, reason, at) {
  rec.status = "stopped";
  if (rec.convId) entry.reportedAgentConvs?.delete(rec.convId.toLowerCase());
  let file = null;
  if (entry.cwd && sessionId) {
    try {
      file = acpAgentDone(entry.cwd, sessionId, {
        id: rec.id, dir: entry.acpAgentDirs?.get(rec.id) || null,
        name: rec.name || "agent", status: "stopped", why: reason, report: "",
      });
    } catch { /* 写入子代理终止报告失败可忽略 */ }
  }
  publish({
    type: "ag", ...(sessionId ? { sessionId } : {}), k: "done",
    id: rec.id, status: "stopped", why: reason, ...(file ? { file } : {}), at,
  });
}

function detachEntryWatches(entry) {
  try { entry.clearIdleDeferred?.(); } catch { /* 清理延迟队列失败可忽略 */ }
  try { entry.stopIdleWatch?.(); } catch { /* 清理统一空闲观察器失败可忽略 */ }
  try { entry.clearBgWatch?.(); } catch { /* 清理后台监听失败可忽略 */ }
  try { entry.clearPoolBgWatch?.(); } catch { /* 清理池后台监听失败可忽略 */ }
}

function markEntryEvictedAndFlush(entry) {
  entry.evicted = true;
  entry.forceCloseOnRelease = true;
  entry._poolEpoch = (entry._poolEpoch || 0) + 1;
  detachEntryWatches(entry);
  if (entry.idleTimer) { clearTimeout(entry.idleTimer); entry.idleTimer = null; }
  try { entry.flushIdle?.(true); } catch { /* 冲刷空闲状态失败可忽略 */ }
}

/** 唯一写者入口：标记池条目释放时必须销毁而非回池（供回合在途残留超时等场景调用） */
export function markAcpEntryForceClose(entry) {
  if (entry) entry.forceCloseOnRelease = true;
}

/** 核验给定 entry 是否仍为该 sessionId 在池中的当前有效对象 */
export function isAcpPoolEntryCurrent(sessionId, entry, { requireIdle = true, requireOpen = true } = {}) {
  if (!sessionId || !entry) return false;
  if (ACP_POOL.get(sessionId) !== entry) return false;
  if (entry.evicted || entry.forceCloseOnRelease) return false;
  if (requireIdle && entry.busy) return false;
  if (requireOpen && entry.client?.closed) return false;
  return true;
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
  if (entry.idleRun) {
    entry.idleRun.bgList = [];
    entry.idleRun.bg = 0;
  }
  if (hadBg) {
    try { entry.onBgChange?.([]); } catch { /* 清理后台列表回调异常可忽略 */ }
  }
}

export function isAcpClientDead(client) {
  return !client || client.closed || !!(client.child && (client.child.exitCode != null || client.child.signalCode != null));
}

function finalizeClose(entry, graceMs) {
  try { entry.client.close(); } catch { /* 关闭客户端失败可忽略 */ }
  killAcpChild(entry.client.child, graceMs);
}

/** 同步从池中摘除并清理定时器/子代理状态，供登出与按对象身份回收使用 */
export function evictAcpSessionForLogout(sessionId, { expectedEntry = null, expectedClient = null } = {}) {
  const entry = sessionId && ACP_POOL.get(sessionId);
  if (!entry) return null;
  if (expectedEntry && entry !== expectedEntry) return null;
  if (expectedClient && entry.client !== expectedClient) return null;
  // 无论当前是否 busy 都先标记驱逐与释放即关，防止活跃轮次收尾时把已登出客户端重新塞回 ACP_POOL
  clearAllBgExpiryTimers(`pool:${sessionId}`);
  markEntryEvictedAndFlush(entry);
  if (ACP_POOL.get(sessionId) === entry) ACP_POOL.delete(sessionId);
  ACP_LIVE_CLIENTS.delete(entry.client);
  settleEntryOnDestroy(entry, sessionId);
  return {
    entry,
    finalize: (immediate = false) => finalizeClose(entry, immediate ? 0 : ACP_KILL_GRACE_MS),
  };
}

/** 按对象身份撤销已退出/关闭的池条目（供 client onClose 调用）：绝不误伤同 sid 新对象且永久阻止旧对象复活 */
export function revokeAcpPoolEntry(sessionId, entry, { reason = "已停止" } = {}) {
  if (!entry) return false;
  markEntryEvictedAndFlush(entry);
  ACP_LIVE_CLIENTS.delete(entry.client);
  if (sessionId && ACP_POOL.get(sessionId) === entry) {
    clearAllBgExpiryTimers(`pool:${sessionId}`);
    ACP_POOL.delete(sessionId);
    settleEntryOnDestroy(entry, sessionId, { reason });
    return true;
  }
  return false;
}

/** 池容量淘汰：超限时优先清最久未用且无后台任务/在跑子代理的 quiet 项，始终排除 busy、活动 idleBurst 与 idleRun */
export function evictExcessAcpPoolEntries({ maxSize = ACP_POOL_MAX_SIZE, excludeEntry = null } = {}) {
  const cap = Math.max(1, Number(maxSize) || ACP_POOL_MAX_SIZE);
  const evictedSids = [];
  while (ACP_POOL.size > cap) {
    const idleEntries = [...ACP_POOL.entries()].filter(
      ([, v]) => v && v !== excludeEntry && !v.busy && !v.idleBurstActive && !v.idleRun
    );
    if (!idleEntries.length) break;
    const quietEntries = idleEntries.filter(
      ([, v]) => !(v.bgTasks?.size > 0) && ![...(v.acpAgents?.values() || [])].some((r) => r && r.status === "running")
    );
    const pool = quietEntries.length ? quietEntries : idleEntries;
    const oldest = pool.sort((a, b) => (a[1].lastUsed || 0) - (b[1].lastUsed || 0))[0];
    if (!oldest || !closeAcpSession(oldest[0], { expectedEntry: oldest[1], expectedClient: oldest[1].client })) break;
    evictedSids.push(oldest[0]);
  }
  return evictedSids;
}

/** 统一登记入池（单写者）：拒绝已驱逐/已关闭旧对象，按对象身份先关旧再登新，不放行 idle 门闸，并执行满池淘汰 */
export function registerAcpPoolEntry(sessionId, entry, {
  prevBeforePool = null, maxSize = ACP_POOL_MAX_SIZE, now = Date.now(), setup = null,
} = {}) {
  const reject = (reason) => {
    if (entry) {
      entry.evicted = true;
      entry.forceCloseOnRelease = true;
      detachEntryWatches(entry);
      if (reason === "evicted-or-dead") ACP_LIVE_CLIENTS.delete(entry.client);
    }
    return { ok: false, reason, evictedSids: [] };
  };
  if (!sessionId || !entry) return { ok: false, reason: "invalid", evictedSids: [] };
  if (entry.evicted || entry.forceCloseOnRelease || isAcpClientDead(entry.client)) return reject("evicted-or-dead");
  const cur = ACP_POOL.get(sessionId);
  if (cur && cur !== entry) {
    if (cur.busy) return reject("slot-busy");
    closeAcpSession(sessionId, { expectedEntry: cur, expectedClient: cur.client });
  } else if (prevBeforePool && prevBeforePool !== entry && ACP_POOL.get(sessionId) === prevBeforePool) {
    closeAcpSession(sessionId, { expectedEntry: prevBeforePool, expectedClient: prevBeforePool.client });
  }
  const afterClose = ACP_POOL.get(sessionId);
  if (entry.evicted || entry.forceCloseOnRelease || isAcpClientDead(entry.client) || (afterClose && afterClose !== entry)) {
    return reject("race-aborted");
  }
  detachEntryWatches(entry);
  if (entry.idleTimer) { clearTimeout(entry.idleTimer); entry.idleTimer = null; }
  entry.sessionId = sessionId;
  entry.evicted = false;
  entry.forceCloseOnRelease = false;
  entry._destroyedSettled = false;
  entry.idleRun = null;
  entry.idleBurstActive = false;
  entry.busy = false;
  entry.lastUsed = now;
  const epoch = (entry._poolEpoch || 0) + 1;
  entry._poolEpoch = epoch;
  ACP_POOL.set(sessionId, entry);
  if (typeof setup === "function") setup(entry, epoch);
  const evictedSids = evictExcessAcpPoolEntries({ maxSize, excludeEntry: entry });
  return { ok: ACP_POOL.get(sessionId) === entry, entry, epoch, evictedSids };
}

/** 前台轮次 endRun 完成后放行对应会话的空闲唤醒门闸（TLA-P1-2） */
export function releaseAcpIdleGate(sessionId) {
  const entry = sessionId && ACP_POOL.get(sessionId);
  if (!entry || entry.busy || entry.client?.closed) return;
  try { entry.releaseIdleGate?.(); } catch { /* 放行空闲门闸失败可忽略 */ }
}

/** 销毁池中某个会话的常驻 ACP 进程（支持按 entry/client 对象身份校验防误关新进程） */
export function closeAcpSession(sessionId, { immediate = false, expectedEntry = null, expectedClient = null } = {}) {
  const evicted = evictAcpSessionForLogout(sessionId, { expectedEntry, expectedClient });
  if (!evicted) return false;
  const { entry, finalize } = evicted;
  if (!immediate && entry.canClose && entry.client && !entry.client.closed) {
    entry.client.request("session/close", { sessionId }, 600)
      .catch(() => { /* session/close 超时或进程已退出，继续收尾 */ })
      .finally(() => finalize(false));
    return true;
  }
  finalize(immediate);
  return true;
}

/** 按 sessionId + key 校验对象身份并一次性借出空闲常驻条目：
 *  命中未完 idleBurst 时先发 session/cancel 并同步按 aborted 收口，再复核身份与存活；失败即回落冷启。 */
export function borrowAcpPoolEntry(sessionId, pKey) {
  if (!sessionId) return { entry: null, reused: false };
  const hit = ACP_POOL.get(sessionId);
  if (!hit || hit.busy) return { entry: null, reused: false };
  const alive = !hit.evicted && !hit.forceCloseOnRelease && !isAcpClientDead(hit.client);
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
  if (ACP_POOL.get(sessionId) !== hit || hit.busy || hit.evicted || hit.forceCloseOnRelease || isAcpClientDead(hit.client)) {
    if (ACP_POOL.get(sessionId) === hit && !hit.busy) {
      closeAcpSession(sessionId, { expectedEntry: hit, expectedClient: hit.client });
    }
    return { entry: null, reused: false };
  }
  hit._poolEpoch = (hit._poolEpoch || 0) + 1;
  hit.busy = true;
  return { entry: hit, reused: true };
}

/** 按 client / entry 对象身份销毁进程：仅当池中当前对象身份一致时移池，绝不按 sid 误关新进程 */
export function destroyAcpClientByIdentity({ client, sessionId = null, entry = null, immediate = false } = {}) {
  if (!client) return false;
  ACP_LIVE_CLIENTS.delete(client);
  const cur = sessionId ? ACP_POOL.get(sessionId) : null;
  if (cur && cur.client === client && (!entry || cur === entry)) {
    closeAcpSession(sessionId, { immediate, expectedEntry: cur, expectedClient: client });
    return true;
  }
  finalizeClose({ client }, immediate ? 0 : ACP_KILL_GRACE_MS);
  return true;
}

/** 查询会话在池中的当前占位身份，供回合终结器判定 park / destroy 互斥二选一 */
export function inspectAcpPoolSlot(sessionId, entry = null) {
  const prevBeforePool = sessionId ? ACP_POOL.get(sessionId) : null;
  const prevOtherBusy = !!(prevBeforePool && prevBeforePool !== entry && prevBeforePool.busy);
  const evictedOrForced = !!(entry?.evicted || entry?.forceCloseOnRelease);
  return { prevBeforePool, prevOtherBusy, evictedOrForced };
}

function forEachLiveSessionMeta(sessionId, fn) {
  const sid = String(sessionId);
  const pooled = ACP_POOL.get(sid);
  if (pooled && !pooled.client?.closed) fn(pooled);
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
  for (const entry of [...ACP_POOL.values(), ...ACP_LIVE_CLIENTS.values()]) {
    if (entry && !entry.client?.closed && entry.originRunId === rid && entry.sessionId) return entry.sessionId;
  }
  return "";
}

/** 返回所有未关闭的 ACP 进程起跑编号与启动时刻 [originRunId, originStart]，供 leftoverProcs 豁免（7.3） */
export function acpActiveOriginRuns() {
  const out = new Map();
  for (const e of [...ACP_POOL.values(), ...ACP_LIVE_CLIENTS.values()]) {
    const rid = e?.originRunId;
    if (!rid || isAcpClientDead(e?.client)) continue;
    if (!out.has(rid) || (e.originStart != null && out.get(rid) == null)) out.set(rid, e.originStart ?? null);
  }
  return [...out.entries()];
}

/** 查询常驻 ACP 进程池中正在后台运行的任务列表（供前端顶部后台任务条展示） */
export function getAcpPoolBg(sessionId) {
  if (sessionId) {
    const e = ACP_POOL.get(sessionId);
    if (e?.bgTasks?.size) pruneExpiredBgTasks(`pool:${sessionId}`, e.bgTasks);
    return e && e.bgTasks?.size ? [...e.bgTasks.values()] : [];
  }
  const out = {};
  for (const [sid, e] of ACP_POOL) {
    if (e.bgTasks?.size) {
      pruneExpiredBgTasks(`pool:${sid}`, e.bgTasks);
      if (e.bgTasks.size) out[sid] = [...e.bgTasks.values()];
    }
  }
  return out;
}

/** 查询常驻 ACP 进程池中正在推送空闲后台回报的虚拟轮次（供 /api/state 对账识别，避免前端误掐） */
export function getAcpIdleRuns() {
  const out = [];
  for (const e of ACP_POOL.values()) {
    if (e.idleRun) out.push(e.idleRun);
  }
  return out;
}

var IDLE_SETTLED_HOOKS;
/** 注册 ACP 空闲冲刷（idleBurst）结束后的唤醒钩子（供 queue.mjs 立即泵出等待中的同会话消息，C-02） */
export function onAcpIdleSettled(fn) {
  if (typeof fn !== "function") return;
  if (!IDLE_SETTLED_HOOKS) IDLE_SETTLED_HOOKS = [];
  if (!IDLE_SETTLED_HOOKS.includes(fn)) IDLE_SETTLED_HOOKS.push(fn);
}
export function notifyIdleSettled(sessionId) {
  if (!IDLE_SETTLED_HOOKS) return;
  for (const fn of IDLE_SETTLED_HOOKS) {
    try { fn(sessionId); } catch { /* 空闲结束回调异常可忽略 */ }
  }
}

/** 查询某会话当前是否正处于 ACP 空闲冲刷（idleBurst）期，用于队列泳道互斥，防并发 session/prompt 取消工具（C-02） */
export function hasAcpIdleBurst(sessionId) {
  if (!sessionId) return false;
  const e = ACP_POOL.get(sessionId);
  return Boolean(e && (e.idleBurstActive || e.idleRun));
}

registerAcpIdleBurstForProvider((providerId) => {
  if (!providerId) return false;
  for (const e of ACP_POOL.values()) {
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
  for (const [sid, e] of ACP_POOL) {
    if (!e || (!e.idleBurstActive && !e.idleRun)) continue;
    if (idOrSid && e.idleRun?.id !== idOrSid && sid !== idOrSid) continue;
    try { e.client?.notify("session/cancel", { sessionId: sid }); } catch {}
    try { e.flushIdle?.(false, { aborted: true }); } catch {}
    stopped = true;
  }
  return stopped;
}

/** 全局切权限模式或开启安全模式时同步更新 ACP 池中所有项的 permMode：
 *  - 带 --dangerously-skip-permissions 启动的常驻 worker 在 agy 内部锁定为 always-proceed，
 *    降权时无论是否处于 idleBurstActive 都立即回收（busy 时标记释放即关）；
 *  - 受限（unattended / sched / allowedTools）池项绝不提权；
 *  - 不改非 idleBurst 项的 appliedPermMode，从而下次复用若与服务端模式不符会自动 applyMode（C-02 + P0-01）。 */
export function setAcpPoolPermMode(mode, { clampOnly = false } = {}) {
  if (!mode) return 0;
  const isPermissive = (m) => m === "bypassPermissions" || m === "acceptEdits" || m === "auto";
  let n = 0;
  for (const [sid, e] of [...ACP_POOL.entries()]) {
    if (!e) continue;
    const isRestricted = !!(e.restrictedRun || e.restrictMode || e.unattended || e.sched || (Array.isArray(e.allowedTools) && e.allowedTools.length > 0) || (Array.isArray(e.disallowedTools) && e.disallowedTools.length > 0));
    if (e.spawnedSkipPerms && mode !== "bypassPermissions") {
      if (e.busy) {
        e.forceCloseOnRelease = true;
        if (clampOnly) {
          // TLA-P1-1：开启安全模式时立即中止正在运行的 --dangerously-skip-permissions 进程，不等整轮结束
          try { e.onForceDowngrade?.(); } catch { /* 强降权回调失败可忽略 */ }
        }
        n++;
        continue;
      }
      // 空闲或正在 idleBurst：立即中断并销毁常驻进程，禁止 --dangerously-skip-permissions 绕过降权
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
    const isParked = () => !e.busy && !e.evicted && !e.forceCloseOnRelease && ACP_POOL.get(sid) === e;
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
          if (failClosed && ACP_POOL.get(sid) === e && !e.busy) {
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

/** 停止某个 ACP 会话的后台任务：只删本地登记，绝不发全会话 session/cancel。
 *  ACP 没有单任务取消协议，发 session/cancel 会把正在跑的主轮次一并取消（B9）；
 *  当停掉的是子代理/工作流时，同步更新 acpAgents 状态、广播 ag stopped 事件并写入联络簿（C-09）；
 *  传入具体 taskId（单条停用）时不误杀整个空闲常驻进程，仅 !taskId 整会话清场时才回收进程。 */
export function stopAcpBgTask(sessionId, taskId) {
  const entry = sessionId && ACP_POOL.get(sessionId);
  if (!entry) return false;
  // 若当前有复用中的活跃轮次，优先走活跃轮 dropActiveBg（同步清 turnScope、run.bgList、tool.bgTaskId 与 stoppedBgToolIds，P1-2）
  if (entry.busy && typeof entry.dropActiveBg === "function" && entry.dropActiveBg(taskId)) return true;
  const poolScope = `pool:${sessionId}`;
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
    if (rec && rec.status === "running" && (!item || item.type === "agent" || item.type === "workflow")) {
      stoppedAgents.push(rec);
      found = true;
    }
    recordRetiredTaskRef(entry.retiredTaskIds, tid);
    if (item) {
      found = true;
      entry.nudgedBgTasks.add(item.id);
      if (item.taskId) entry.nudgedBgTasks.add(item.taskId);
      retireAndKillShell(item);
    }
    if (removeBgTaskAndDependents(poolScope, entry.bgTasks, tid, (rm) => stoppedShells.push(rm), rec?.convId ? [rec.convId] : null)) {
      found = true;
    }
  } else {
    for (const item of entry.bgTasks?.values() || []) {
      found = true;
      retireAndKillShell(item);
      stoppedShells.push(item);
      entry.nudgedBgTasks.add(item.id);
    }
    for (const rec of entry.acpAgents?.values() || []) {
      if (rec && rec.status === "running") { stoppedAgents.push(rec); found = true; }
    }
    clearAllBgExpiryTimers(poolScope);
    entry.bgTasks?.clear();
  }
  if (!found && taskId) return false;
  for (const shItem of stoppedShells) emitShellSubDone(shItem, "stopped", (ev) => publish({ ...ev, sessionId }));
  const nowAt = Date.now();
  for (const rec of stoppedAgents) stopRunningAgentRec(entry, rec, sessionId, "已停止", nowAt);
  // 同步刷新进行中的 idleRun.bgList，避免前端 runStrip 优先读到旧的 idleRun.bgList 留下幽灵行（P1-1 / P1-2）
  if (entry.idleRun) {
    const curList = [...(entry.bgTasks?.values() || [])];
    entry.idleRun.bgList = curList;
    entry.idleRun.bg = curList.length;
  }
  const hasWatchableShell = [...(entry.bgTasks?.values() || [])].some(
    (t) => t && t.type === "shell" && typeof t.childKey === "string" && t.childKey.length > 0 && !entry.nudgedBgTasks.has(t.id)
  );
  if (!hasWatchableShell) { try { entry.clearBgWatch?.(); } catch { /* 清理后台监听失败可忽略 */ } }
  const hasRunningAgents = [...(entry.acpAgents?.values() || [])].some((r) => r && r.status === "running");
  if (!entry.bgTasks?.size && !hasRunningAgents) { try { entry.clearPoolBgWatch?.(); } catch { /* 清理池后台监听失败可忽略 */ } }
  if (!taskId && !entry.busy && !entry.idleBurstActive && (!entry.bgTasks || entry.bgTasks.size === 0)) {
    closeAcpSession(sessionId, { expectedEntry: entry, expectedClient: entry.client });
  }
  return found || !taskId;
}

/** 网关关闭或测试收尾时清理所有常驻 ACP 进程 */
export function closeAllAcpClients() {
  for (const sid of [...ACP_POOL.keys()]) closeAcpSession(sid, { immediate: true });
  for (const [client] of [...ACP_LIVE_CLIENTS]) {
    ACP_LIVE_CLIENTS.delete(client);
    try { client.close(); } catch { /* 关闭客户端失败可忽略 */ }
    if (client.child) killAcpChild(client.child, 0);
  }
}

onShutdown("ACP 会话池", () => closeAllAcpClients());

/** 查询常驻 ACP_POOL 存活子进程对应的 sessionId（供 run.mjs privWitness 池化兜底，C-01） */
export function acpPoolSessionForPid(anc, top) {
  for (const entry of ACP_POOL.values()) {
    const c = entry?.client?.child;
    if (!c || !c.pid || c.exitCode !== null || c.signalCode !== null) continue;
    if (anc === process.pid ? top === c.pid : anc === c.pid) return entry.sessionId || "";
  }
  return "";
}

