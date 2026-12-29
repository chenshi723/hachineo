// ─────────────────────────────────────────────────────────────────────
//  queue-dispatch.mjs —— 队列准入守卫、可起跑计数与泵出调度（L3 层）
// ─────────────────────────────────────────────────────────────────────
import { LAST_LANG, log, tr, tz } from "./config.mjs";
import { sessionPresence } from "./sessions.mjs";
import { killRunProcs } from "./claude.mjs";
import { RUNS, SESSIONS, maxParallel } from "./runs.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { publish } from "./bus.mjs";
import { poolPort } from "./engine-port.mjs";
import { MSG_MAX, buildChatProbe, chatIdemHash, chatIdemKey, validateChatRequest } from "./run-intent.mjs";
import { planDismissInterrupted, resolveDismissOutcome } from "./queue-plan.mjs";
import { isPeerInboundAuthValid } from "./peer-auth.mjs";
import { revokePeerConversationBySessionId, validatePeerConversationForRun } from "./peer-sessions.mjs";
import { holdForStorage } from "./queue-recover.mjs";

/** 开跑前的最后一道核对。返回 "ok" / "drop" / "hold"（异常 Fail-Closed 挂起防误跑，P1-19） */
export const START_GUARDS = [];

export function checkStartable(q, mutate = true) {
  const opts = { dryRun: !mutate };
  for (const g of START_GUARDS) {
    try {
      if (g(q, opts) === false) return "drop";
    } catch (e) {
      log("开跑核对出错（已挂起，防误发）: " + e.message);
      if (mutate) q.held = true;
      return "hold";
    }
  }
  return "ok";
}

export function createQueueDispatcher({
  queue, laneOfItem, sidForItem, laneRun, endHooks,
  runEmit, endRun, publishState, getPeerHooks, dropPeerQueued,
  isQueueRunPortBound, getQueueRunPort,
}) {
  function runnableQueueCount() {
    const seen = new Set();
    let count = 0;
    for (const q of queue) {
      if (q.held || checkStartable(q, false) !== "ok") continue;
      const lane = laneOfItem(q), qsid = sidForItem(q), key = qsid || lane;
      if (seen.has(key) || laneRun(lane, qsid) || (qsid && poolPort().hasIdleBurst(qsid))) { seen.add(key); continue; }
      seen.add(key);
      count++;
    }
    return count;
  }

  function onStartFailure(item, e) {
    log(`run 异常: ${e?.stack || e?.message || e}`);
    const r = RUNS.get(item.id);
    if (r) {
      runEmit(r, { type: "error", message: tr(LAST_LANG, tz("内部错误：{err}", { err: e?.message || String(e) })) });
      endRun(r, { failed: true });
      return;
    }
    if (item.peer) getPeerHooks()?.onStartFailure?.(item, e);
    else {
      const stub = { id: item.id, sessionId: item.sessionId || null, text: item.message, denied: [] };
      for (const h of endHooks) {
        try { h(stub, { failed: true, finalText: String(e?.message || e) }); }
        catch (he) { log("结束钩子出错: " + (he?.message || he)); }
      }
    }
    publishState();
    setImmediate(pump);
  }

  function pump() {
    const blocked = new Set();
    for (let i = 0; i < queue.length && RUNS.size < maxParallel(); ) {
      const q = queue[i];
      if (q.held) { i++; continue; }
      const st = checkStartable(q, true);
      if (st === "drop") { queue.splice(i, 1); if (q.peer) getPeerHooks()?.onDrop?.(q, "start_guard_dropped"); publishState(); continue; }
      if (st === "hold") { publishState(); i++; continue; }
      const lane = laneOfItem(q), qsid = sidForItem(q), key = qsid || lane;
      if (blocked.has(key) || laneRun(lane, qsid) || (qsid && poolPort().hasIdleBurst(qsid))) { blocked.add(key); i++; continue; }
      if (qsid) {
        const at = sessionPresence(qsid);
        if (at === "missing" && !SESSIONS.has(qsid)) {
          log(`  会话 ${qsid} 已不在，丢掉它排着的一条消息`);
          queue.splice(i, 1); if (q.peer) getPeerHooks()?.onDrop?.(q, "session_missing"); publishState(); continue;
        }
        if (at === "unreadable") { holdForStorage(q); publishState(); i++; continue; }
      }
      if (q.peer) {
        const pAuthOk = isPeerInboundAuthValid({ principalId: q.peer.principalId, epoch: q.peer.credentialEpoch, authDomainId: q.peer.authDomainId });
        const pConv = pAuthOk ? validatePeerConversationForRun(q.peer, { expectedCwd: q.cwd || "", checkBudget: true, checkEmptyChatDir: q.peer.mode === "chat" }) : { ok: false, reason: "peer_auth_revoked" };
        if (!pConv.ok) { dropPeerQueued(queue.splice(i, 1)[0], pConv.reason || "peer_auth_revoked"); publishState(); continue; }
      }
      if (!isQueueRunPortBound()) { log("[queue] 运行执行器端口未装配，暂缓泵出"); break; }
      blocked.add(key);
      const item = queue.splice(i, 1)[0];
      let startPromise;
      try { startPromise = getQueueRunPort().startRun(item); }
      catch (e) { onStartFailure(item, e); continue; }
      Promise.resolve(startPromise).catch((e) => onStartFailure(item, e));
    }
  }

  return { runnableQueueCount, pump };
}

/** 构造轮次兜底强停与同车道排队挂起控制器（由 queue.mjs 装配并透出）。 */
export function createQueueRunControl({ queue, sameLane, runTag, endRun }) {
  function holdLane(run) {
    run.laneHeld = true;   // 已写进 stdin、还没被吃的插话，结束退回队首时也要挂起（#52 P2-3）
    try { run.cancelPerms?.(); } catch (e) { log(`${runTag(run)} 挂起车道取消权限卡出错: ${e?.message || e}`); }
    for (const q of queue) if (sameLane(q, run)) { q.held = true; q.intr = false; }
  }

  function forceEnd(run) {
    if (!run || run.ended) return false;
    if (run.forceEndTimer) { clearTimeout(run.forceEndTimer); run.forceEndTimer = null; }
    try { run.cancelPerms?.(); } catch (e) { log(`${runTag(run)} 强制收尾取消权限卡出错: ${e?.message || e}`); }
    if (typeof run.forceFinish === "function") {
      try { run.forceFinish(); } catch (e) { log(`${runTag(run)} 强制收尾出错: ${e.message}`); }
    }
    try { run.forceKillAcp?.(); } catch (e) { log(`${runTag(run)} 强制终止 ACP 出错: ${e?.message || e}`); }
    const pooledPid = run.acpPooledPid > 0 ? run.acpPooledPid : 0;
    const excludePids = pooledPid ? [pooledPid, ...(Array.isArray(run.baselineChildPids) ? run.baselineChildPids : [])] : null;
    const killOpts = excludePids ? { excludePids } : undefined;
    killRunProcs(run.id, run.turnStartTicks ?? run.childStart, killOpts);
    if (run.originRunId && run.originRunId !== run.id && !pooledPid) {
      killRunProcs(run.originRunId, run.turnStartTicks ?? run.childStart, killOpts);
    }
    if (run.ended) return true;
    try { run.agents?.close(); } catch (e) { log(`${runTag(run)} 强制收尾关闭子代理记录出错: ${e?.message || e}`); }
    try { run.requeuePending?.(); } catch (e) { log("退回未送达消息失败: " + e.message); }
    endRun(run, {});
    return true;
  }

  return { forceEnd, holdLane };
}

const IDEM_TTL = 10 * 60 * 1000;
const IDEM_MAX = 200;
export const IDEM = new Map();
function idemPrune() {
  const now = Date.now();
  for (const [k, v] of IDEM) if (now - v.at > IDEM_TTL) IDEM.delete(k);
  while (IDEM.size > IDEM_MAX) IDEM.delete(IDEM.keys().next().value);
}

/** 处理 /api/chat、/api/interrupted/dismiss 与 /api/queue/* 路由（由 queue.mjs routeQueue 委托）。 */
export async function handleQueueRoute(req, res, u, p, ctx) {
  const {
    queue, resumed, laneOfItem, sidForItem, laneRun, pickQueueProvider,
    enqueue, sameExec, tryInject, abortRun, dropPeerQueued,
    getInterrupted, setInterrupted, restoreInterrupted, snapshot, publishState, pump,
  } = ctx;
  if (req.method === "POST" && p === "/api/chat") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    if (!String(b.message || "").trim()) return sendJson(res, 400, { error: "empty message" });
    const idem = chatIdemKey(b.idem), reqHash = idem ? chatIdemHash(b) : "";
    if (idem) {
      idemPrune();
      const prev = IDEM.get(idem);
      if (prev) {
        if (prev.hash !== reqHash) return sendJson(res, 409, { error: "idem_conflict", message: tz("发送状态冲突，请重发。") });
        return sendJson(res, 200, { ...prev.res, duplicate: true });
      }
    }
    const q0 = buildChatProbe(b);
    const bad = validateChatRequest(b, { probe: q0, pk: pickQueueProvider(q0), queueLength: queue.length });
    if (bad) return sendJson(res, bad.status, bad.body);
    if (typeof b.sessionId === "string" && b.sessionId.trim()) revokePeerConversationBySessionId(b.sessionId.trim(), "local_takeover");
    const item = enqueue({ ...b, internal: false, auto: undefined, requireDurable: true });
    if (!item) return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
    const out = { ok: true, id: item.id, injected: !!item.injected, started: RUNS.has(item.id) };
    if (idem) { IDEM.set(idem, { at: Date.now(), hash: reqHash, res: out }); idemPrune(); }
    return sendJson(res, 200, out);
  }
  if (req.method === "POST" && p === "/api/interrupted/dismiss") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const prev = getInterrupted();
    const plan = planDismissInterrupted({ prev, id: b && typeof b.id === "string" ? b.id : null });
    const saved = setInterrupted(plan.next);
    const pub = publishState();
    const out = resolveDismissOutcome({ prev, next: getInterrupted(), saved, published: pub });
    if (out.rollback) {
      restoreInterrupted(out.next);
      if (out.republish) publish({ type: "state", ...snapshot() });
      return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") });
    }
    return sendJson(res, out.status, { ok: true });
  }
  if (req.method === "POST" && p.startsWith("/api/queue/")) {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const act = p.slice("/api/queue/".length);
    const i = queue.findIndex((q) => q.id === b.id);
    if (act === "clear") {
      if (Array.isArray(b.ids)) { const ids = new Set(b.ids.map(String)); for (let k = queue.length - 1; k >= 0; k--) if (ids.has(queue[k].id)) dropPeerQueued(queue.splice(k, 1)[0], "queue_cleared"); }
      else for (const q of queue.splice(0)) dropPeerQueued(q, "queue_cleared");
    } else if (i < 0) return sendJson(res, 404, { error: "not queued" });
    else if (act === "remove") dropPeerQueued(queue.splice(i, 1)[0], "queue_removed");
    else if (act === "promote") {
      const it = queue.splice(i, 1)[0];
      if (it.held) resumed.add(it);
      it.held = false;
      const storageHold = it.storageHold;
      delete it.storageHold;
      const lr = laneRun(laneOfItem(it), sidForItem(it));
      if (!(lr && !storageHold && sameExec(lr, it) && tryInject(lr, it))) {
        queue.unshift(it);
        if (lr && lr.idle && !lr.ended) { log("⚡ 上一轮只剩后台任务，结束它好发出排着的消息"); abortRun(lr, { hold: false }); }
      }
    } else if (act === "edit") {
      const t = String(b.text || "").trim();
      if (t.length > MSG_MAX) return sendJson(res, 413, { error: "too_long", message: tz("这条消息太长了（超过 200 万字），改成文件发吧。") });
      if (!t) dropPeerQueued(queue.splice(i, 1)[0], "queue_removed"); else queue[i].message = t;
    } else return sendJson(res, 404, { error: "unknown action" });
    publishState();
    pump();
    return sendJson(res, 200, { ok: true, queue: snapshot().queue });
  }
  return NEXT;
}
