import fs from "node:fs";
import crypto from "node:crypto";
import path from "node:path";
import { CFG, HERE, log, tz } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { capList } from "./settings-store.mjs";
import { writeAtomic } from "./statefile.mjs";
import { clearIncomplete, markIncomplete } from "./incomplete.mjs";
import { projectDefaultsForItem } from "./sessmodel.mjs";
import { buildQueuedItem, pickProviderIntent, resolveExecIntent, sameExecIntent } from "./run-intent.mjs";
import { RUN_MARK_TEXT_KEEP, buildRunMarkPayload, normalizeInterruptedList as intrList, planClearInterrupted, planPersistInterrupted, planRunMarkWrite, planSaveRunMark, projectRunMarkRun, resolveClearInterruptedOutcome, resolveEnqueueDurableOutcome } from "./queue-plan.mjs";
import { sessionPresence } from "./sessions.mjs";
import { killRunProcs, killTree } from "./claude.mjs";
import { forgetTasksSeen, tasksCheck } from "./tasks.mjs";
import { RUNS, deleteSessionRecord, isGatewayReady, registerTrashHook, runFlag, runList } from "./runs.mjs";
import { BOOT, bindBusQueuePort, publish } from "./bus.mjs";
import { permView } from "./run-permissions.mjs";
import { LOCAL_CMD_RE } from "./modelcmd.mjs";
export { permView };
import { getEngineName, onEngineIdleSettled, poolPort } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { revokePeerConversationBySessionId } from "./peer-sessions.mjs";
import { createQueueEventEmitter } from "./queue-log.mjs";
import { createIdleCompactor } from "./queue-idle.mjs";
import { applyPermMode, buildQueueSnapshot, buildQueueStatusSnapshot, hasActiveAcpWork, wireQueuePolicyHooks } from "./queue-policy.mjs";
import { RECOVER_WARNS, recoverRunMarkWith, warnRecover } from "./queue-recover.mjs";
import { IDEM, START_GUARDS, createQueueDispatcher, createQueueRunControl, handleQueueRoute } from "./queue-dispatch.mjs";

export { RECOVER_WARNS, START_GUARDS, hasActiveAcpWork };

let peerQueueHooks = null;
const dropPeerQueued = (q, reason) => { if (q?.peer) peerQueueHooks?.onDrop?.(q, reason); };
export function registerPeerQueueHooks(hooks) { peerQueueHooks = hooks && typeof hooks === "object" ? hooks : null; }
export function removeQueuedPeerTask(taskId) {
  const i = QUEUE.findIndex((q) => q?.peer?.taskId === taskId);
  if (i < 0) return false;
  QUEUE.splice(i, 1); publishState(); return true;
}
export function cancelPeerRun(runId) {
  const r = RUNS.get(runId);
  return r?.peer ? abortRun(r, { hold: false, peerCancel: true }) : false;
}

onEngineIdleSettled(() => pump());
wireQueuePolicyHooks(() => publishState());

export const QUEUE = [];
const RESUMED = new WeakSet();
export const wasResumed = (item) => RESUMED.has(item);
export const RUN_SESSIONS = new Map();
export const RUN_LANE = new Map();
function laneOf(item) {
  if (item.sessionId) return "s:" + item.sessionId;
  if (item.peer?.conversationId) return "p:" + item.peer.conversationId;
  if (item.follow && RUN_LANE.get(item.follow)) return RUN_LANE.get(item.follow);
  const q = item.follow && QUEUE.find((x) => x.id === item.follow);
  if (q) return laneOfItem(q);
  return "n:" + (item.follow || item.id);
}
export const laneOfItem = (q) => q.lane || (q.lane = laneOf(q));
const sidOfLane = (lane) => lane.startsWith("s:") ? lane.slice(2) : (RUN_SESSIONS.get(lane.slice(2)) || null);
export const sidForItem = (item) => item.sessionId || (item.follow && RUN_SESSIONS.get(item.follow)) || sidOfLane(laneOfItem(item)) || null;
function laneRun(lane, sidHint = null) {
  const sid = sidHint || sidOfLane(lane);
  for (const r of RUNS.values()) if (r.lane === lane || (sid && r.sessionId === sid)) return r;
  return null;
}
const sameLane = (q, run) => { const l = laneOfItem(q), sid = sidForItem(q); return l === run.lane || (!!sid && sid === run.sessionId); };
let RUN_N = 0;
const newRunId = () => `r${BOOT}${(++RUN_N).toString(36)}`;

/** 同步登记轮次与会话号的映射（含新会话车道根映射，队列独占 RUN_SESSIONS 写权）。 */
export function bindRunSession(run, sessionId) {
  if (!run || !sessionId) return;
  RUN_SESSIONS.set(run.id, sessionId);
  if (run.lane && run.lane.startsWith("n:")) {
    const root = run.lane.slice(2);
    if (root && !RUN_SESSIONS.has(root)) RUN_SESSIONS.set(root, sessionId);
  }
  while (RUN_SESSIONS.size > 500) RUN_SESSIONS.delete(RUN_SESSIONS.keys().next().value);
}

/** 首次 await 前的唯一同步占槽命令：队列独占 RUNS / RUN_LANE / RUN_SESSIONS 写入、标记与起始事件顺序。 */
export function registerRunSlot(run, item) {
  if (!run || !run.id) throw new Error("registerRunSlot requires run.id");
  if (RUNS.has(run.id)) throw new Error(`run slot already registered: ${run.id}`);
  if (!run.lane) run.lane = laneOfItem(item || run);
  if (run.sessionId === undefined) run.sessionId = sidForItem(item || run);
  RUNS.set(run.id, run);
  RUN_LANE.set(run.id, run.lane);
  if (RUN_LANE.size > 1000) for (const k of [...RUN_LANE.keys()].slice(0, 500)) if (!RUNS.has(k)) RUN_LANE.delete(k);
  runFlag(true);
  run.intrPending = !!run.sessionId && INTERRUPTED.some((e) => e.sessionId === run.sessionId);
  if (run.sessionId) {
    bindRunSession(run, run.sessionId);
    idleDisarm(run.sessionId);
    if (!run.peer) markIncomplete(run.sessionId, run.id);
  }
  if (run.peer) peerQueueHooks?.onStart?.(run);
  runEmit(run, { type: "run_start", text: run.text, sessionId: run.sessionId, follow: run.follow, cid: run.cid, startedAt: run.startedAt, ...(run.auto ? { auto: run.auto } : {}) });
  publishState();
  return run;
}

const pickQueueProvider = (item) => {
  const sid0 = sidForItem(item);
  return pickProviderIntent(item, { sid0, pdef0: projectDefaultsForItem(item, sid0) });
};
// ── 运行执行器同步端口（由组装端 server.mjs / run.mjs 同步注入，彻底切掉 queue -> run 边） ──
let queueRunPort = null;
/** 同步绑定运行执行器端口 `{ startRun, forgetRunSessionState? }`；传 null 解绑（隔离测试用）。 */
export function bindQueueRunPort(port) {
  if (port === null) { queueRunPort = null; return; }
  if (!port || typeof port !== "object" || typeof port.startRun !== "function"
    || (port.forgetRunSessionState != null && typeof port.forgetRunSessionState !== "function")) {
    throw new TypeError("queue run port requires { startRun: Function, forgetRunSessionState?: Function } or null");
  }
  queueRunPort = Object.freeze({ startRun: port.startRun, forgetRunSessionState: port.forgetRunSessionState || null });
}
export const isQueueRunPortBound = () => !!(queueRunPort && typeof queueRunPort.startRun === "function");

export function setPermMode(mode, { persist = true } = {}) {
  return applyPermMode(mode, { persist, publishState });
}
export function replayableRuns() {
  return [...runList(), ...poolPort().getIdleRuns().filter((r) => Array.isArray(r?.log) && r.log.length > 0)];
}
export function snapshot() {
  return buildQueueSnapshot({ queue: QUEUE, interrupted: INTERRUPTED, recoverWarns: RECOVER_WARNS });
}
export const publishState = () => { const saved = saveRunMark(); publish({ type: "state", ...snapshot() }); return saved; };

// ── 被系统杀掉后接得上（A2）：运行中与排队状态实时落盘，崩溃重启后记为已中断并挂起队列 ──
const RUN_MARK = path.join(CFG.home, "ccapp-run-mark.json");
const INTR_FILE = path.join(CFG.home, "ccapp-interrupted.json");
const APP_ID = (() => { try { return crypto.createHash("sha256").update(fs.readFileSync(path.join(HERE, "FILES"))).digest("hex").slice(0, 16); } catch { return ""; } })();
let STOPPING = false;
onShutdown("运行标记", () => {
  STOPPING = true;
  if (!isGatewayReady()) return;
  if (RUNS.size || INTERRUPTED !== savedInterrupted) saveRunMark();
});
export function queueStatusSnapshot() { return buildQueueStatusSnapshot(QUEUE); }
export const queueBusPort = Object.freeze({ flushPending: () => { for (const r of RUNS.values()) flushPend(r); }, replayableRuns, snapshot });
export function saveRunMark() {
  // 「有任务」标记跟着同步：在跑的、排队待发的，以及常驻 ACP 池里的活跃后台任务/空闲唤醒（外壳据此判断划掉时能不能停服务，审查 0601b）
  const plan = planSaveRunMark({ hasRuns: RUNS.size > 0, hasActiveQueue: QUEUE.some((q) => !q.held), hasActiveAcpWork: hasActiveAcpWork(), interrupted: INTERRUPTED, savedInterrupted });
  runFlag(plan.runFlagOn);
  const persistOk = plan.needPersistInterrupted ? persistInterrupted() : true;
  // 回执暂时写不上时不能冻结整份运行标记：把回执、当前轮次和待发项一起原子写下。
  return writeRunMark(plan.resolveMarkInterrupted(persistOk));
}
let markedInterrupted = null;
// 只给测试用：模拟「重启是新进程」——恢复时记下的标记快照同步状态归零（真实重启本来就是新的模块状态）
export function _resetRunMarkForTest() { markedInterrupted = null; }
function warnRunMarkWrite() {
  warnRecover("运行状态没保存上（存储可能满了或没有权限）：App 被系统结束时，这一轮可能没法恢复或继续。");
  return false;
}
function writeRunMark(interrupted) {
  const liveRuns = runList().filter((r) => !r.ended && !r.peer);
  const durableQueue = QUEUE.filter((q) => !q.peer);
  const plan = planRunMarkWrite({ hasRuns: liveRuns.length > 0, hasQueue: durableQueue.length > 0, interrupted });
  try {
    if (plan.op === "remove") { fs.rmSync(RUN_MARK, { force: true }); markedInterrupted = plan.nextMarked; return true; }
    const payload = buildRunMarkPayload({
      appId: APP_ID, stopping: STOPPING, interrupted, liveRuns,
      runs: liveRuns.map((r) => ({ ...projectRunMarkRun(r), ...(r.cwd ? { cwd: r.cwd } : {}) })),
      queue: durableQueue, resolveSid: sidForItem,
    });
    const ok = writeAtomic(RUN_MARK, JSON.stringify(payload));
    if (ok) markedInterrupted = plan.nextMarked;
    return ok || warnRunMarkWrite();
  } catch {
    // 写不上（满盘、没有权限）：这一轮被结束时可能恢复不了，得让界面知道（FIND-041）
    return warnRunMarkWrite();
  }
}
// 中断记录是个列表：并行时一次会断好几轮，每个会话都要有自己的「继续」卡（旧版单条由 normalizeInterruptedList 兼容）
// 读的时候顺手丢掉会话已经不在了的（老版本回收时没清）：没建会话的照留
const diskInterrupted = (() => {
  try { return intrList(JSON.parse(fs.readFileSync(INTR_FILE, "utf8"))); } catch { /* 首次启动尚无中断文件按空列表处理 */ }
  return [];
})();
export let INTERRUPTED = diskInterrupted.filter((e) => { try { return !e.sessionId || !sessionGone(e.sessionId); } catch { return true; } });
// 加载时滤掉的中断卡也要落盘；否则恢复同号会话后旧卡会回来。
let savedInterrupted = INTERRUPTED.length === diskInterrupted.length ? INTERRUPTED : diskInterrupted;
const writeIntrFile = (list) => { try { return !!writeAtomic(INTR_FILE, JSON.stringify(list)); } catch { return false; } };
const removeIntrFile = () => { try { fs.rmSync(INTR_FILE, { force: true }); return true; } catch { return false; } };
function persistInterrupted() {
  // 写序与故障点判定委托 queue-plan.mjs（非空先 INTR 后按需 MARK；清空先按需 MARK 后删 INTR）
  const plan = planPersistInterrupted({ next: INTERRUPTED, prevSaved: savedInterrupted, markedInterrupted });
  let intrOk = true, markOk = true;
  for (const step of plan.writes) {
    if (step.target === "intr") { intrOk = step.op === "write" ? writeIntrFile(INTERRUPTED) : removeIntrFile(); if (!intrOk) break; }
    else if (step.target === "mark") { markOk = writeRunMark(INTERRUPTED); if (!markOk) break; }
  }
  const out = plan.resolveOutcome({ intrOk, markOk });
  savedInterrupted = out.nextSaved;
  if (out.warn) warnRunMarkWrite();
  return out.ok;
}
/** 落盘成功回 true（写到一半被杀不留半个 JSON：临时文件 + fsync + 换名） */
export function setInterrupted(list) {
  INTERRUPTED = intrList(list);
  return persistInterrupted();
}
/** 这个会话又跑起来了：去掉它的中断记录。没建立会话的（sid 为空）互相分不清，一律不在这里清 ——
 *  界面「重发」「忽略」时按记录 id 单独清（/api/interrupted/dismiss）。以前空会话号会把别的未建会话的中断记录一起清掉（#149-2） */
function dropInterrupted(sid) {
  const plan = planClearInterrupted({ prev: INTERRUPTED, sid });
  if (!plan.changed) return false;
  INTERRUPTED = plan.next;
  return true;
}
export function clearInterrupted(sid) {
  const prev = INTERRUPTED;
  const plan = planClearInterrupted({ prev, sid });
  if (!plan.changed) return true;
  INTERRUPTED = plan.next;
  const out = resolveClearInterruptedOutcome({ prev, next: plan.next, persistOk: persistInterrupted() });
  if (out.rollback) INTERRUPTED = out.next;
  return out.ok;
}
registerTrashHook((id) => {
  revokePeerConversationBySessionId(id, "trashed");
  poolPort().closeSession(id);
  deleteSessionRecord(id);
  idleDisarm(id);
  queueRunPort?.forgetRunSessionState?.(id);
  forgetTasksSeen(id);
  dropInterrupted(id);
  const incompleteSaved = clearIncomplete(id);
  const n0 = QUEUE.length;
  for (let k = QUEUE.length - 1; k >= 0; k--) if (sidForItem(QUEUE[k]) === id) dropPeerQueued(QUEUE.splice(k, 1)[0], "session_trashed");
  if (QUEUE.length !== n0) log(`  会话 ${id} 进了回收站，丢掉它排着的 ${n0 - QUEUE.length} 条消息`);
  publish({ type: "session_gone", id });
  const saved = publishState();
  if (!incompleteSaved || !saved || INTERRUPTED !== savedInterrupted) throw new Error(tz("没保存上：存储满了或没有权限"));
});
/** 启动时要认领投递结果的模块在这里挂（定时任务记失败、去重）。若销账失败，钩子可返回仍需保留的交接证据。 */
export const RECOVER_HOOKS = [];
/** 启动时调一次：上一任留下的标记 → 中断记录 + 挂起的队列。
 *  标记是唯一的来源：中断记录和队列都落了盘才把它换掉 / 删掉。以前一读完就删，
 *  这时再被系统结束（或中断记录没写上），没建会话的那几轮和排着的消息就都没了（0.6.9 审计 #183）。
 *  写好了但标记没来得及删、下次又读一遍：按记录 id、消息 id 去重，不会出两张卡、两条消息 */
export function recoverRunMark() {
  return recoverRunMarkWith({
    runMarkFile: RUN_MARK,
    appId: APP_ID,
    queue: QUEUE,
    runSessions: RUN_SESSIONS,
    sidOfLane,
    recoverHooks: RECOVER_HOOKS,
    getInterrupted: () => INTERRUPTED,
    clearMarkedInterrupted: () => { markedInterrupted = null; },
    commitInterrupted: (merged) => {
      INTERRUPTED = merged;
      markedInterrupted = INTERRUPTED;
      return persistInterrupted();
    },
    saveRunMark,
  });
}

const { runEmit, flushPend } = createQueueEventEmitter({ onSideChange: saveRunMark });
export { runEmit, flushPend };

/** 日志里的轮次/会话标记：错误行和关键收尾行带上，合并后的 gateway.log 能直接定位是哪一轮、哪个会话（FIND-047） */
export const runTag = (run) => `[${run?.id ?? "?"}${run?.sessionId ? " " + String(run.sessionId).slice(0, 8) : ""}]`;

/** 一轮结束时要知道的模块在这里挂；钩子出错不影响收尾 */
export const END_HOOKS = [];
export function endRun(run, fields = {}) {
  if (run.ended || run._ending) return;
  run._ending = true;
  if (run.limitTimer) clearTimeout(run.limitTimer);
  if (run.forceEndTimer) { clearTimeout(run.forceEndTimer); run.forceEndTimer = null; }
  flushPend(run);
  if (run.pendTimer) { clearTimeout(run.pendTimer); run.pendTimer = null; }
  run.pend = null;
  run.ended = true;
  run._ending = false;
  RUNS.delete(run.id);
  for (const h of END_HOOKS) { try { h(run, fields); } catch (e) { log("结束钩子出错: " + e.message); } }
  if (!RUNS.size && !QUEUE.some((q) => !q.held) && !hasActiveAcpWork()) runFlag(false);
  // at：真正结束的时刻。断线后增量补发的 run_end 晚到几分钟，回复用时不能按收到的时刻算（#142-4）
  publish({ type: "run_end", at: Date.now(), runId: run.id, sessionId: run.sessionId, aborted: !!run.aborted, ...(run.auto ? { auto: run.auto } : {}), ...fields });
  tasksCheck(run.sessionId);
  run.log = [];
  run.logBytes = 0;
  run._toolUpdIdx?.clear();
  publishState();
  setImmediate(pump);
}

const { forceEnd, holdLane } = createQueueRunControl({
  queue: QUEUE,
  sameLane,
  runTag,
  endRun,
});
export { forceEnd, holdLane };

export function abortRun(run, { hold = true, userStopped = false, peerCancel = false } = {}) {
  if (!run || run.ended) return false;
  if (userStopped) run.userStopped = true;
  run.aborted = true;
  run.readyAbort?.abort();
  if (peerCancel) { /* Peer 精确取消不挂起同车道，也不标 retired */ }
  else if (hold) holdLane(run); else run.retired = true;
  try { run.cancelPerms?.(); } catch (e) { log(`${runTag(run)} 停止时取消权限卡出错: ${e?.message || e}`); }
  if (!run.child && run.preSpawn) {
    if (typeof run.cancelAcp === "function") {
      try { run.cancelAcp(); } catch (e) { log(`${runTag(run)} 起进程前取消 ACP 握手出错: ${e?.message || e}`); }
    }
    const rawText = String(run.text || "");
    const isCompactMsg = /^\/compact(?:\s|$)/i.test(rawText.trim());
    if (userStopped && !run.peer && !run.auto && !run.unattended && !run.retired && !isCompactMsg && rawText.trim()) {
      const sid = run.sessionId || null;
      setInterrupted([
        ...INTERRUPTED.filter((e) => e.id !== run.id && !(sid && e.sessionId === sid)),
        {
          id: run.id,
          sessionId: sid,
          text: rawText.slice(0, RUN_MARK_TEXT_KEEP),
          ...(rawText.length > RUN_MARK_TEXT_KEEP ? { textCut: true } : {}),
          ...(run.req && Object.keys(run.req).length ? { req: run.req } : {}),
          startedAt: run.startedAt,
          at: Date.now(),
          unstarted: true,
          why: "unstarted",
        },
      ]);
    }
    log(`${runTag(run)} ⏹ 起进程前停止，立即收尾`);
    endRun(run, { durationMs: 0 });
    return true;
  }
  const acpStop = typeof run.cancelAcp === "function";
  if (acpStop) {
    log(`${runTag(run)} ⏹ 发送 ACP session/cancel`);
    try { run.cancelAcp(); } catch (e) { log(`${runTag(run)} 发送 ACP cancel 出错: ${e?.message || e}`); }
    const cPid = run.child?.pid;
    const excludePids = cPid ? [cPid, ...(Array.isArray(run.baselineChildPids) ? run.baselineChildPids : [])] : null;
    const since = run.turnStartTicks ?? run.childStart;
    let gone = 0;
    for (const rid of new Set([run.id, run.originRunId].filter(Boolean))) gone += killRunProcs(rid, since, { excludePids, signal: "SIGTERM" });
    if (gone) log(`${runTag(run)} ⏹ 清掉这一轮脱出进程树的进程 ${gone} 个`);
    if (run.forceEndTimer) clearTimeout(run.forceEndTimer);
    run.forceEndTimer = setTimeout(() => { run.forceEndTimer = null; if (!run.ended) forceEnd(run); }, 10000);
    run.forceEndTimer.unref?.();
  }
  if (!acpStop && run.child) {
    const c = run.child;
    killTree(c);
    let gone = killRunProcs(run.id, run.childStart);
    if (run.originRunId && run.originRunId !== run.id) gone += killRunProcs(run.originRunId, run.turnStartTicks ?? run.childStart);
    if (gone) log(`${runTag(run)} ⏹ 清掉这一轮脱出进程树的进程 ${gone} 个`);
    setTimeout(() => {
      if (run.ended) return;
      log(`${runTag(run)} ⏹ 停止 5 秒后还没收尾，强制关掉 claude 的输出管道`);
      killTree(c);
      let again = killRunProcs(run.id, run.childStart);
      if (run.originRunId && run.originRunId !== run.id) again += killRunProcs(run.originRunId, run.turnStartTicks ?? run.childStart);
      if (again) log(`${runTag(run)} ⏹ 清掉这一轮脱出进程树的进程 ${again} 个`);
      for (const s of [c.stdin, c.stdout, c.stderr]) try { s?.destroy(); } catch { /* 强停销毁子进程管道时可能已关闭 */ }
      setTimeout(() => forceEnd(run), 2000).unref();
    }, 5000).unref();
  }
  return true;
}

const { idleArm, idleDisarm, idleDisarmAll } = createIdleCompactor({
  hasBusyLane: (sid) => !!laneRun("s:" + sid),
  hasQueuedForSid: (sid) => QUEUE.some((q) => sidForItem(q) === sid),
  enqueueCompact: (body) => enqueue(body),
});
export { idleArm, idleDisarm, idleDisarmAll };

export function sessionGone(sid) { return sessionPresence(sid) === "missing"; }

const { runnableQueueCount, pump } = createQueueDispatcher({
  queue: QUEUE,
  laneOfItem,
  sidForItem,
  laneRun,
  endHooks: END_HOOKS,
  runEmit,
  endRun,
  publishState,
  getPeerHooks: () => peerQueueHooks,
  dropPeerQueued,
  isQueueRunPortBound,
  getQueueRunPort: () => queueRunPort,
});
export { runnableQueueCount, pump };

/** 字符串数组：只留字符串，条数、每条长度、总长都有上限（总长见 settings-store 的 capList） */
export const strList = (a, n, len, total) => capList(a, n, len, total);
export function enqueue(body, { requireDurable = false } = {}) {
  const item = buildQueuedItem(body, { id: newRunId(), at: Date.now(), capStrList: strList });
  if (requireDurable) {
    QUEUE.push(item);
    const saved = publishState();
    const durableOut = resolveEnqueueDurableOutcome({ saved, requireDurable: true });
    if (durableOut.rollback) {
      const at = QUEUE.lastIndexOf(item); if (at >= 0) QUEUE.splice(at, 1);
      publishState();
      return null;
    }
    if (durableOut.pump) pump();
    return item;
  }
  // 自动压缩去重：同会话队列里已有待执行的 /compact 或 autocompact 时不再重复入队
  if (body.auto === "autocompact" && item.sessionId) {
    const dup = QUEUE.find((q) => !q.held && sidForItem(q) === item.sessionId
      && (q.auto === "autocompact" || /^\/compact(?:\s|$)/i.test(String(q.message || "").trim())));
    if (dup) return dup;
  }
  // 后台命令补唤醒去重：同会话队列里已有待执行的 bg 补唤醒时不再重复入队
  if (body.auto === "bg" && item.sessionId) {
    const dup = QUEUE.find((q) => !q.held && sidForItem(q) === item.sessionId && q.auto === "bg");
    if (dup) return dup;
  }
  // 用户新发普通消息时，撤掉同会话队列里尚未开跑的后台补唤醒项（C16）：
  // 新一轮会复用同一常驻 agy 进程，agy 会自动消费后台任务完成通知，省掉多余排队与消耗额度
  if (!body.auto && item.sessionId) {
    let dropped = false;
    for (let i = QUEUE.length - 1; i >= 0; i--) {
      const q = QUEUE[i];
      if (!q.held && sidForItem(q) === item.sessionId && q.auto === "bg") {
        QUEUE.splice(i, 1);
        dropped = true;
      }
    }
    if (dropped) publishState();
  }
  // 插话（"inject"/"interrupt"）：注入进行中回合，塞不进则排到队首
  const busyRun = laneRun(laneOfItem(item), sidForItem(item));
  // 复用空闲进程须核对执行配置一致（#120-2）
  if (busyRun && busyRun.idle && sameExec(busyRun, item) && tryInject(busyRun, item)) { item.injected = true; publishState(); return item; }
  if ((body.mode === "inject" || body.mode === "interrupt") && busyRun) {
    if (sameExec(busyRun, item) && tryInject(busyRun, item)) { item.injected = true; publishState(); return item; }
    QUEUE.unshift(item);
  } else if (body.front || body.auto === "autocompact") {
    QUEUE.unshift(item);
  } else {
    QUEUE.push(item);
  }
  const saved = publishState();
  const durableOut = resolveEnqueueDurableOutcome({ saved, requireDurable: !!body.requireDurable });
  if (durableOut.rollback) {
    const qi = QUEUE.indexOf(item);
    if (qi >= 0) QUEUE.splice(qi, 1);
    publishState();
    return null;
  }
  if (durableOut.pump) pump();
  return item;
}

function requeueFailedInject(run, item) {
  if (!item || QUEUE.includes(item) || RUNS.has(item.id)) return;
  item.injected = false;
  const shouldHold = Boolean(run?.laneHeld || run?.aborted);
  if (shouldHold) item.held = true;
  QUEUE.unshift(item);
  publishState();
  if (!shouldHold) pump();
}

function tryInject(run, item) {
  if (!run.inject || item.peer || run.peer || item.unattended || run.unattended || run.auto) return false;
  const msg = item.message.trim();
  if (msg.startsWith("/") && (!engineProfile(getEngineName()).supportsRemoteSlashInject || !run.idle || LOCAL_CMD_RE.test(msg))) return false;
  const same = item.sessionId
    ? item.sessionId === run.sessionId
    : (!!item.follow && (item.follow === run.id || laneOfItem(item) === run.lane)) || (!!item.follow && !!run.sessionId && sidForItem(item) === run.sessionId);
  if (!same) return false;
  const res = run.inject(item);
  if (res && typeof res.then === "function") {
    let settled = false;
    const onFail = () => {
      if (settled) return;
      settled = true;
      requeueFailedInject(run, item);
    };
    res.then((out) => {
      if (!out || out.ok === false) onFail();
    }, onFail);
    return true;
  }
  return Boolean(res && (typeof res !== "object" || res.ok !== false));
}

/** 核对空闲进程起跑配置与新消息预测一致（#120-2） */
function sameExec(run, item) {
  if (!run.exec) return false;
  try { return sameExecIntent(run.exec, resolveExecIntent(item, pickQueueProvider(item))); } catch { return false; }
}

const queueRouteCtx = {
  queue: QUEUE,
  resumed: RESUMED,
  laneOfItem,
  sidForItem,
  laneRun,
  pickQueueProvider,
  enqueue,
  sameExec,
  tryInject,
  abortRun,
  dropPeerQueued,
  getInterrupted: () => INTERRUPTED,
  setInterrupted,
  restoreInterrupted: (next) => { INTERRUPTED = next; },
  snapshot,
  publishState,
  pump,
};
export function routeQueue(req, res, u, p) { return handleQueueRoute(req, res, u, p, queueRouteCtx); }
export { IDEM };
/** 供 run.mjs 消费的队列运行端口：队列独占占槽、会话映射、终态收口与入队/挂起写权。 */
export const queueRuntimePort = Object.freeze({
  registerRunSlot, bindRunSession, endRun, abortRun, holdLane, enqueue, idleArm,
  publishState, runEmit, runTag, saveRunMark, clearInterrupted, setInterrupted,
  getInterrupted: () => INTERRUPTED, setPermMode, permView, sidForItem, laneOfItem,
  hasQueuedForSession: (sid) => QUEUE.some((q) => !q.held && sidForItem(q) === sid),
  clearQueue: () => { for (const q of QUEUE.splice(0)) dropPeerQueued(q, "queue_cleared"); },
  addEndHook: (fn) => { END_HOOKS.push(fn); },
});
// 队列初始化完成后向 bus 同步提供只读/冲刷端口（不复制到 bus，server.mjs 亦显式复核并装配 caps 端口）
bindBusQueuePort(queueBusPort);
