import fs from "node:fs";
import crypto from "node:crypto";
import path from "node:path";
import { CFG, HERE, LAST_LANG, log, tr, tz } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { SETTINGS, saveSettings, capList } from "./settings-store.mjs";
import { keepBad, writeAtomic } from "./statefile.mjs";
import { clearIncomplete, markIncomplete } from "./incomplete.mjs";
import { PERM_MODES, PROVIDER, providerById } from "./providers.mjs";
import { effectiveModel, projectDefaultsForItem } from "./sessmodel.mjs";
// 这个会话真跑时用哪家：钉的 → 项目默认 → 全局（和 run-intent 一致；只看钉的会漏掉项目，#102 04-004）
const runProvider = (sid) => providerById(effectiveModel(sid).provider) || PROVIDER;
import { MSG_MAX, buildChatProbe, buildQueuedItem, chatIdemHash, chatIdemKey, pickProviderIntent, resolveExecIntent, sameExecIntent, validateChatRequest } from "./run-intent.mjs";
import { buildRunMarkPayload, normalizeInterruptedList as intrList, planClearInterrupted, planDismissInterrupted, planPersistInterrupted, planRecoverInterrupted, planRunMarkWrite, planSaveRunMark, projectRunMarkRun, resolveClearInterruptedOutcome, resolveDismissOutcome, resolveEnqueueDurableOutcome, resolveEnqueueHandoffOutcome } from "./queue-plan.mjs";
import { findSessionFile, sessionPresence } from "./sessions.mjs";
import { sealSession } from "./integrity.mjs";
import { descendants, killRunProcs, killTree, noGuardBypass, onNoGuardChange, onSafeModeChange, safeModePerm } from "./claude.mjs";
import { forgetTasksSeen, tasksCheck } from "./tasks.mjs";
import { LAST_SESSION, RUNS, SESSIONS, TRASH_HOOKS, deleteSessionRecord, isGatewayReady, latestRun, maxParallel, runFlag, runList } from "./runs.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { BOOT, bindBusQueuePort, publish } from "./bus.mjs";
import { isPermDowngrade, permView, revokeRunApprovals } from "./run-permissions.mjs";
import { LOCAL_CMD_RE } from "./modelcmd.mjs";
export { permView };
import { tamperPending } from "./tamper.mjs";
import { getEngineName, onEngineIdleSettled, poolPort } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { isPeerInboundAuthValid } from "./peer-auth.mjs";
import { revokePeerConversationBySessionId, validatePeerConversationForRun } from "./peer-sessions.mjs";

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

// 安全模式与无守卫切换：安全模式开启或关闭无守卫时立即撤权、递增策略代际并广播最新快照
onSafeModeChange((on) => {
  const eff = safeModePerm(SETTINGS.permissionMode);
  if (on) {
    for (const r of RUNS.values()) {
      revokeRunApprovals(r);
      const cur = r.permMode || SETTINGS.permissionMode || "default", clamped = safeModePerm(cur);
      if (r.setMode && (clamped !== cur || cur === "bypassPermissions" || cur === "auto" || cur === "acceptEdits")) {
        r.setMode(clamped);
        for (const e of r.log || []) if (e.type === "init") e.permissionMode = clamped;
      }
    }
    poolPort().setPoolPermMode("default", { clampOnly: true });
  }
  publish({ type: "perm_mode", mode: eff }); publishState();
});
onNoGuardChange((on) => {
  if (!on) for (const r of RUNS.values()) { r._policyEpoch = (r._policyEpoch || 0) + 1; revokeRunApprovals(r); }
  publishState();
});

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

const runInfo = (r) => r && {
  id: r.id, cid: r.cid, text: typeof r.text === "string" ? r.text.slice(0, 2000) : "", sessionId: r.sessionId, cwd: r.cwd || "", follow: r.follow, startedAt: r.startedAt,
  perms: r.perms ? [...r.perms.values()].map(permView) : [],
  // sealed：答完了、后台任务还在，但 stdin 已关——插话、停单个任务都送不进去，只能等它结束或整个停掉
  idle: !!r.idle, sealed: !!r.idle && !r.inputOpen && !r.ended, bg: r.bgTasks || 0, bgList: r.bgList || [], auto: r.auto || null, permMode: r.permMode || null,
  ...(r.lastEvAt ? { lastEvAt: r.lastEvAt } : {}),
};

/** 改权限模式：存进设置（下一轮沿用），正在跑的那一轮当场切（set_permission_mode） */
/** 切全局权限模式。模式不认识回 false；否则回 { mode: 实际生效的, saved: 落盘没有 }——
 *  安全模式下不问人的几档会退回 default，接口要回生效的那个，别让界面显示「已切到全部放行」（0.6.9 审计 195-A.6） */
export function setPermMode(mode, { persist = true } = {}) {
  if (!PERM_MODES.includes(mode)) return false;
  if (SETTINGS.permissionMode !== mode) log(`权限模式 ${SETTINGS.permissionMode} → ${mode}`);   // 排障时看得出是谁、何时切的
  SETTINGS.permissionMode = mode;
  // 设置路由要一次请求只写一次盘（中途写盘 + 后面校验失败就是半套设置，FIND-051），由它传 persist:false 自己落盘
  const saved = persist ? saveSettings() !== false : undefined;
  const eff = safeModePerm(mode);   // 安全模式下不问人的几档退回 default（见 claude.mjs），界面显示实际生效的
  const isPermissive = (m) => m === "bypassPermissions" || m === "acceptEdits" || m === "auto";
  for (const r of RUNS.values()) {
    const prevMode = r.permMode || "default";
    if (isPermDowngrade(prevMode, eff)) revokeRunApprovals(r);
    if (!r.setMode) continue;
    // 无人值守 / 定时任务 / 非后台自动轮次绝不接受全局广播提权；仅在收紧权限时允许降权
    const isRestricted = !!(r.peer || r.unattended || r.sched || (r.auto && r.auto !== "bg"));
    if (isRestricted) {
      if (!isPermissive(eff) && isPermissive(prevMode)) {
        r.setMode(eff);
        for (const e of r.log || []) if (e.type === "init") e.permissionMode = eff;
      }
      continue;
    }
    r.setMode(eff);
    // 重放（切回会话、断线重连）时 init 里还是起跑时的模式，会把界面改回去，用户想收紧也发不出去（安全通告 GHSA-2w6p）
    for (const e of r.log || []) if (e.type === "init") e.permissionMode = eff;
  }
  // 同步更新 ACP 常驻池的 permMode（含 idleBurst 降权与 skip-perms 回收，P0-01）
  poolPort().setPoolPermMode(eff);
  publish({ type: "perm_mode", mode: eff });
  publishState();
  return { mode: eff, saved };
}
// 恢复失败得让用户看见（FIND-041）：以前只写进 gateway.log，界面上既没有中断卡、也没有任何提示。
// 存中文键 + 变量，界面用同一份词典翻（状态经 SSE 下发，不经过 sendJson 的按请求翻译）
export const RECOVER_WARNS = [];
const warnRecover = (key, vars) => { if (!RECOVER_WARNS.some((w) => w.key === key)) RECOVER_WARNS.push({ key, vars: vars || {} }); };
function holdForStorage(q) {
  q.held = q.storageHold = true;
  warnRecover("读取历史失败：{msg}", { msg: "I/O" });
}
export function replayableRuns() {
  return [...runList(), ...poolPort().getIdleRuns().filter((r) => Array.isArray(r?.log) && r.log.length > 0)];
}
export function snapshot() {
  const runs = [...runList().map(runInfo), ...poolPort().getIdleRuns()];
  return {
    bootId: BOOT,
    engineEpoch: poolPort().getEngineEpoch?.() || 1,
    run: runInfo(latestRun()),           // 旧字段：最近开始的那一轮
    runs,
    maxParallel: maxParallel(),
    tamper: tamperPending(),           // 应用文件被改过、已还原：界面提示一次（见 tamper.mjs）
    queue: QUEUE.map((q) => ({ id: q.id, cid: q.cid, text: q.message.slice(0, 500), sessionId: q.sessionId, follow: q.follow, at: q.at, held: !!q.held, intr: !!q.intr,
      ...(q.sched ? { sched: true } : {}), ...(q.held && q.storageHold ? { storageHold: true } : {}) })),
    provider: PROVIDER.id,
    model: SETTINGS.model || PROVIDER.defaultModel || null,
    permMode: safeModePerm(SETTINGS.permissionMode),
    noGuard: noGuardBypass(),
    lastSessionId: LAST_SESSION ? LAST_SESSION.id : null,
    interrupted: INTERRUPTED,
    recoverWarns: RECOVER_WARNS,
    acpBg: poolPort().getPoolBg(),
  };
}
export const publishState = () => { const saved = saveRunMark(); publish({ type: "state", ...snapshot() }); return saved; };

// ── 被系统杀掉后接得上（A2）：运行中与排队状态实时落盘，崩溃重启后记为已中断并挂起队列 ──
const RUN_MARK = path.join(CFG.home, "ccapp-run-mark.json");
const INTR_FILE = path.join(CFG.home, "ccapp-interrupted.json");
// 中断原因：安装包指纹变化=更新，SIGTERM/SIGINT=stop，其余=系统回收
const APP_ID = (() => { try { return crypto.createHash("sha256").update(fs.readFileSync(path.join(HERE, "FILES"))).digest("hex").slice(0, 16); } catch { return ""; } })();
let STOPPING = false;
let recoveryHandoffs = [];   // 调度账本暂时写不了时，从旧运行标记带到下一次启动的交接证据
export function forgetRecoveryHandoff(taskId, at) {
  recoveryHandoffs = recoveryHandoffs.filter((s) => s.taskId !== taskId || s.scheduledAt !== at);
}
onShutdown("运行标记", () => {
  STOPPING = true;
  // 真实网关在拿到监听端口之前（EADDRINUSE 注定退出的重复实例）严禁覆盖/删除活网关的运行标记（TLA-P0-2）
  if (!isGatewayReady()) return;
  if (RUNS.size || INTERRUPTED !== savedInterrupted) saveRunMark();
});
export function hasActiveAcpWork() {
  if (poolPort().getIdleRuns().length > 0) return true;
  for (const list of Object.values(poolPort().getPoolBg() || {}))
    if (Array.isArray(list) && list.some((x) => x && x.type !== "daemon" && !(x.type === "monitor" && !x.oneShot))) return true;
  return false;
}
export function queueStatusSnapshot() {
  let queued = 0, held = 0;
  for (const q of QUEUE) if (q.held) held++; else queued++;
  return { busy: RUNS.size > 0 || hasActiveAcpWork(), queued, held };
}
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
  const plan = planRunMarkWrite({ hasRuns: liveRuns.length > 0, hasQueue: durableQueue.length > 0, interrupted, hasHandoffs: recoveryHandoffs.length > 0 });
  try {
    if (plan.op === "remove") { fs.rmSync(RUN_MARK, { force: true }); markedInterrupted = plan.nextMarked; return true; }
    const payload = buildRunMarkPayload({
      appId: APP_ID, stopping: STOPPING, interrupted, recoveryHandoffs, liveRuns,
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
TRASH_HOOKS.push((id) => {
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
  let m;
  try { m = JSON.parse(fs.readFileSync(RUN_MARK, "utf8")); } catch (e) {
    if (e.code !== "ENOENT") {
      keepBad(RUN_MARK, `读不了（${e.code || "JSON 坏了"}），中断记录没恢复`);
      warnRecover("上次的运行状态没恢复（记录读不了或格式不对），中断的轮次和排队的消息不会出现；原文件已留底。");
    }
    return;
  }
  if (!m || typeof m !== "object") {
    keepBad(RUN_MARK, "形状不对，中断记录没恢复");
    warnRecover("上次的运行状态没恢复（记录读不了或格式不对），中断的轮次和排队的消息不会出现；原文件已留底。");
    return;
  }
  // 被结束的那几轮没走收尾，会话记录没重新封签：下一轮会被当成「在应用外被改过」去提醒模型（0.6.9 审计 195-A.8）。
  // 起进程时拍的底存在标记里：记录只是在那之后往后追加了（claude 自己写的），照常封签；前面被改了才标 edited
  for (const r of Array.isArray(m.runs) ? m.runs : []) {
    if (!r || !r.sessionId || !r.sealBase || !Number.isFinite(r.sealBase.size) || typeof r.sealBase.hash !== "string") continue;
    try { const f = findSessionFile(String(r.sessionId), typeof r.cwd === "string" ? r.cwd : undefined)?.file; if (f) sealSession(String(r.sessionId), f, { base: r.sealBase }); } catch (e) { log(`[封签] ${e.message}`); }
  }
  const recoverPlan = planRecoverInterrupted({ rawMark: m, appId: APP_ID, now: Date.now(), currentInterrupted: INTERRUPTED });
  const { runs, queued, fresh, handoffs } = recoverPlan;
  for (const r of runs) if (r.sessionId) RUN_SESSIONS.set(r.id, r.sessionId);
  for (const e of fresh) log(`⚠️ 上一轮没跑完就被结束了（会话 ${e.sessionId || "未建立"}），已标为中断`);
  let committed = true;
  markedInterrupted = null;
  if (recoverPlan.shouldCommit) {
    INTERRUPTED = recoverPlan.merged;
    // 无论原标记带不带快照，都记下「标记必须与这份回执一致」：标记写不进时清 INTR 也一并失败（复核 P2-1）
    markedInterrupted = INTERRUPTED;
    committed = persistInterrupted();
    for (const e of fresh) if (e.sessionId) markIncomplete(e.sessionId, e.id);
  }
  restoreQueue(queued);
  recoveryHandoffs = [];
  for (const h of RECOVER_HOOKS) {
    try { recoveryHandoffs.push(...(h(fresh, { runs, queue: queued, handoffs }) || [])); }
    catch (e) { log("中断恢复钩子出错: " + e.message); }
  }
  // 第一次回执写失败时保留原件；以后状态变了，saveRunMark 把未提交的回执和新工作一起存。
  if (committed && !saveRunMark()) log("⚠️ 运行标记没更新上，下次启动会再恢复一次（按 id 去重）");
}
function restoreQueue(queued) {
  for (const q of queued) {
    const sid = q.sessionId || RUN_SESSIONS.get(q.follow) || (typeof q.lane === "string" && sidOfLane(q.lane));
    const at = sid && sessionPresence(sid);
    // 确认删除后才清理；临时读错不能把唯一的待发正文从磁盘抹掉。
    if (at === "missing") { log(`  会话 ${sid} 已不在，丢掉它排着的一条消息`); continue; }
    if (QUEUE.some((x) => x.id === q.id)) continue;
    const restored = { ...q, ...(sid ? { sessionId: sid, lane: "s:" + sid } : {}), held: true, intr: true };
    if (at === "unreadable") holdForStorage(restored);
    QUEUE.push(restored);
  }
  if (QUEUE.length) log(`  排队的 ${QUEUE.length} 条消息已放回队列（挂起，等用户点 ⚡）`);
}

const DELTA_FLUSH_MS = 16;
function markDeltaFlushed(run, wallNow) {
  const doneAt = Date.now();
  const ts = doneAt > wallNow ? doneAt : wallNow;
  if (!(run.lastDeltaFlushAt > ts)) run.lastDeltaFlushAt = ts;
  run._lastDeltaMono = performance.now();
}
export function runEmit(run, ev) {
  if (run.ended || run._ending) return;
  const now = Date.now();
  run.lastEvAt = now;
  ev.runId = run.id;
  if (run.sessionId && !ev.sessionId) ev.sessionId = run.sessionId;
  if (ev.type === "delta" || ev.type === "text_delta" || ev.type === "thinking_delta") {
    const sinceFlush = now - (run.lastDeltaFlushAt || 0);
    if (!run.pend && (sinceFlush >= DELTA_FLUSH_MS || sinceFlush < 0)) {
      run.lastDeltaFlushAt = now;
      run._lastDeltaMono = performance.now();
      record(run, ev);
      publish(ev);
      markDeltaFlushed(run, now);
      return;
    }
    if (run.pend && run.pend.type === ev.type) {
      run.pend.text = (run.pend.text || "") + (ev.text || "");
      if (!run.pend.sessionId && (ev.sessionId || run.sessionId)) run.pend.sessionId = ev.sessionId || run.sessionId;
    } else {
      flushPend(run);
      if (run.ended || run._ending) return;
      // 防重入：若 flushPend 期间订阅者同步再调 runEmit，不得静默覆写或丢弃事件
      let merged = false;
      for (let guard = 0; run.pend && guard < 8; guard++) {
        if (run.pend.type === ev.type) {
          run.pend.text = (run.pend.text || "") + (ev.text || "");
          if (!run.pend.sessionId && (ev.sessionId || run.sessionId)) run.pend.sessionId = ev.sessionId || run.sessionId;
          merged = true;
          break;
        }
        flushPend(run);
        if (run.ended || run._ending) return;
      }
      if (!merged) {
        if (!run.pend) {
          run.pend = { ...ev, text: ev.text || "" };
        } else {
          // 极端深层重入兜底：直接发出当前事件，绝不静默丢弃
          const fallbackEv = { ...ev, text: ev.text || "" };
          record(run, fallbackEv);
          publish(fallbackEv);
          markDeltaFlushed(run, now);
        }
      }
    }
    if (run.pend && !run.pendTimer && !run.ended && !run._ending) {
      const wallElapsed = Date.now() - (run.lastDeltaFlushAt || 0);
      const monoNow = performance.now();
      const monoElapsed = run._lastDeltaMono > 0 && run._lastDeltaMono <= monoNow ? (monoNow - run._lastDeltaMono) : wallElapsed;
      const elapsed = wallElapsed < 0 ? -1 : Math.min(wallElapsed, monoElapsed);
      const delay = elapsed < 0 ? 1 : Math.max(1, Math.min(DELTA_FLUSH_MS, Math.ceil(DELTA_FLUSH_MS - elapsed)));
      run.pendTimer = setTimeout(() => flushPend(run), delay);
      run.pendTimer.unref?.();
    }
    return;
  }
  for (let guard = 0; run.pend && guard < 8; guard++) {
    flushPend(run);
    if (run.ended || run._ending) return;
  }
  if (run.ended || run._ending) return;
  record(run, ev);
  publish(ev);
}
export function flushPend(run) {
  if (run.pendTimer) { clearTimeout(run.pendTimer); run.pendTimer = null; }
  const p = run.pend; run.pend = null;
  if (p && !run.ended) {
    const now = Date.now();
    run.lastEvAt = now;
    run.lastDeltaFlushAt = now;
    run._lastDeltaMono = performance.now();
    if (run.sessionId && !p.sessionId) p.sessionId = run.sessionId;
    record(run, p);
    publish(p);
    markDeltaFlushed(run, now);
  }
}
/** 记进 run.log 的工具入参：长字符串截到 LOG_STR_MAX。实时推送的事件照旧带全文，只有断线重放看到截短的（标 inputCut）。
 *  以前 Write / Edit 的全文原样留着，一轮写几十个大文件就是几十上百 MB 常驻，重连时再复制一份（0.6.9 审计 195-T.3） */
const LOG_STR_MAX = 64 << 10;
const LOG_OUT_MAX = 256 << 10;
const RUN_LOG_MAX_BYTES = 32 << 20;
function trimInput(v, st, d = 0) {
  if (typeof v === "string") { if (v.length <= LOG_STR_MAX) return v; st.cut = true; return v.slice(0, LOG_STR_MAX) + "…"; }
  if (!v || typeof v !== "object" || d > 8) return v;
  if (Array.isArray(v)) return v.map((x) => trimInput(x, st, d + 1));
  const o = {};
  for (const k of Object.keys(v)) o[k] = trimInput(v[k], st, d + 1);
  return o;
}
function approxBytes(v, d = 0) {
  if (typeof v === "string") return v.length * 2;
  if (!v || typeof v !== "object" || d > 6) return 16;
  let n = 32;
  if (Array.isArray(v)) {
    for (let i = 0; i < v.length; i++) n += approxBytes(v[i], d + 1);
    return n;
  }
  for (const k of Object.keys(v)) n += k.length * 2 + approxBytes(v[k], d + 1);
  return n;
}
function logCopy(ev) {
  const out = { ...ev };
  if ((ev.type === "tool_use" || ev.type === "tool_update") && ev.input && typeof ev.input === "object") {
    const st = { cut: false }, input = trimInput(ev.input, st);
    if (st.cut) { out.input = input; out.inputCut = true; }
  }
  if (ev.type === "tool_update" && typeof out.output === "string" && out.output.length > LOG_OUT_MAX) {
    out.output = "…" + out.output.slice(-LOG_OUT_MAX);
  }
  return out;
}
function rebuildLogIndexes(run) {
  run.tokAt = null;
  const idx = new Map();
  let bytes = 0;
  for (let i = 0; i < run.log.length; i++) {
    const e = run.log[i];
    if (!e) continue;
    bytes += approxBytes(e);
    if (e.type === "run_tokens") run.tokAt = i;
    else if (e.type === "tool_update" && e.id) idx.set(e.id, i);
  }
  run._toolUpdIdx = idx;
  run.logBytes = bytes;
}
function trimRunLogIfNeeded(run) {
  if ((run.logBytes || 0) <= RUN_LOG_MAX_BYTES) return;
  const target = (RUN_LOG_MAX_BYTES * 3) >> 2;
  // 保留所有 run_start / init 以及最后一条事件（phase("boot") 等常插在 run_start 与 init 之间，不能只在下标 0 扫连续前缀），
  // 从最早的非固定中间流式事件起裁剪，避免超长工具流把内存撑爆（P1-11 + Lean Queue-CE4）
  let bytes = run.logBytes || 0;
  const kept = [];
  let dropped = 0;
  const lastIdx = run.log.length - 1;
  for (let i = 0; i < run.log.length; i++) {
    const e = run.log[i];
    const pinned = i === lastIdx || e?.type === "run_start" || e?.type === "init";
    if (!pinned && bytes > target) {
      bytes -= approxBytes(e);
      dropped++;
    } else {
      kept.push(e);
    }
  }
  if (dropped > 0) {
    run.log = kept;
    rebuildLogIndexes(run);
  }
}
// 有副作用的工具（改文件、跑命令；只读的 Read/Grep/WebFetch 不算）：中断时结果没回来，
// 它到底执行了没有谁也不知道，得在「继续」卡上说清楚（FIND-039/049）。
// MCP 工具副作用不可知，不列；漏报一个只是回到清单之外的旧行为，误报会吓人，所以只收确定的这几类
const SIDE_TOOLS = new Set(["Bash", "PowerShell", "Write", "Edit", "MultiEdit", "NotebookEdit", "run_command", "run_shell", "write_file", "edit_file", "replace_file_content", "multi_replace_file_content"]);
const SIDE_KINDS = new Set(["execute", "edit", "write"]);
const SIDE_DISPLAY_RE = /^(?:run command|run shell|write file|edit file|delete file|replace file)/i;
const isSideToolEvent = (ev) => SIDE_TOOLS.has(ev.name)
  || (ev.rawName && SIDE_TOOLS.has(ev.rawName))
  || SIDE_KINDS.has(String(ev.kind || "").toLowerCase())
  || SIDE_DISPLAY_RE.test(String(ev.name || "").trim());
/** 卡片上那一行：工具名 + 最能认出来的一句话（命令 / 文件路径） */
function sideLabel(name, input) {
  const i = input && typeof input === "object" ? input : {};
  const v = (typeof i.toolSummary === "string" && i.toolSummary.trim())
    || (typeof i.description === "string" && i.description.trim())
    || i.CommandLine || i.command || i.Path || i.TargetFile || i.file_path || i.notebook_path || "";
  const s = typeof v === "string" ? v.replace(/\s+/g, " ").trim() : "";
  return name + (s ? " " + (s.length > 80 ? s.slice(0, 80) + "…" : s) : "");
}
/** 台账变化返回 true（发起 / 销账），调用方据此决定要不要马上重写运行标记 */
function noteSide(run, ev) {
  if (!ev || typeof ev !== "object") return false;
  if (ev.type === "tool_use" && ev.id && isSideToolEvent(ev)) {
    const m = (run.sideTools ||= new Map());
    m.delete(ev.id); m.set(ev.id, sideLabel(ev.name, ev.input));
    if (m.size > 50) m.delete(m.keys().next().value);   // 一轮里挂起几百个没结果的也算极端情况，留最近的
    return true;
  }
  if (ev.type === "tool_result" && ev.id && run.sideTools?.has(ev.id)) { run.sideTools.delete(ev.id); return true; }
  return false;
}

/** 这一轮的完整事件记录 —— 断线太久环形缓冲续不上时，靠它把整轮重放给前端。
 *  相邻增量就地合并，一轮再长也只有"块数"那么多条。 */
function record(run, ev) {
  // 有副作用的工具：发起时记一笔、结果回来销账（FIND-039/049）。进程被杀时这一笔留在运行标记里，
  // 下次启动的「继续」卡据此说清楚哪些操作的结果不知道 —— 点「继续」要不要重做，用户得先能判断
  const side = noteSide(run, ev);
  const last = run.log[run.log.length - 1];
  run.logBytes = run.logBytes || 0;
  if (last && last.type === ev.type && (ev.type === "delta" || ev.type === "text_delta" || ev.type === "thinking_delta")) {
    const t = String(ev.text || "");
    last.text = String(last.text || "") + t;
    run.logBytes += t.length * 2;
  } else if (last && last.type === "usage" && ev.type === "usage") {
    const next = { ...ev };
    run.logBytes += approxBytes(next) - approxBytes(last);
    run.log[run.log.length - 1] = next;
  } else if (last && last.type === "phase" && ev.type === "phase") {
    const next = { ...ev };
    run.logBytes += approxBytes(next) - approxBytes(last);
    run.log[run.log.length - 1] = next;
  } else if (ev.type === "run_tokens" && run.tokAt != null && run.log[run.tokAt]?.type === "run_tokens") {
    const next = { ...ev };
    run.logBytes += approxBytes(next) - approxBytes(run.log[run.tokAt]);
    run.log[run.tokAt] = next;
  } else if (ev.type === "tool_update" && ev.id && run._toolUpdIdx?.has(ev.id) && run.log[run._toolUpdIdx.get(ev.id)]?.type === "tool_update" && run.log[run._toolUpdIdx.get(ev.id)]?.id === ev.id) {
    const idx = run._toolUpdIdx.get(ev.id);
    const prev = run.log[idx];
    const next = logCopy(ev);
    const merged = {
      ...prev,
      ...next,
      ...(prev.input && !next.input ? { input: prev.input } : {}),
      ...(prev.output && !next.output ? { output: prev.output } : {}),
      ...(prev.inputCut || next.inputCut ? { inputCut: true } : {}),
    };
    run.logBytes += approxBytes(merged) - approxBytes(prev);
    run.log[idx] = merged;
  } else {
    const cp = logCopy(ev);
    if (ev.type === "run_tokens") run.tokAt = run.log.length;
    else if (ev.type === "tool_update" && ev.id) (run._toolUpdIdx ||= new Map()).set(ev.id, run.log.length);
    run.log.push(cp);
    run.logBytes += approxBytes(cp);
  }
  trimRunLogIfNeeded(run);
  // 台账变了马上落盘：被强杀时磁盘上那份就是最后一次工具结果之后的真实状态
  if (side) saveRunMark();
}

/** 日志里的轮次/会话标记：错误行和关键收尾行带上，合并后的 gateway.log 能直接定位是哪一轮、哪个会话（FIND-047） */
export const runTag = (run) => `[${run?.id ?? "?"}${run?.sessionId ? " " + String(run.sessionId).slice(0, 8) : ""}]`;

/** 开跑前的最后一道核对（定时任务：入队后任务被删 / 被关就不跑）。返回 "ok" / "drop" / "hold"（异常 Fail-Closed 挂起防误跑，P1-19） */
export const START_GUARDS = [];
function checkStartable(q, mutate = true) {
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
/** 一轮结束时要知道的模块（定时任务记运行记录）在这里挂；钩子出错不影响收尾 */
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
  publish({ type: "run_end", at: Date.now(), runId: run.id, sessionId: run.sessionId, aborted: !!run.aborted, ...(run.auto ? { auto: run.auto } : {}), ...(run.sched ? { sched: true } : {}), ...fields });
  tasksCheck(run.sessionId);
  run.log = [];
  run.logBytes = 0;
  run._toolUpdIdx?.clear();
  publishState();
  setImmediate(pump);
}

/** abortRun 5+2 秒后的兜底收尾：优先走这一轮自己的 finish（封签、账本、权限卡、未送达消息都收，
 *  见 run.mjs 的 run.forceFinish，FIND-002）；没有 forceFinish 的才用最小收尾，保证车道不会一直占着 */
export function forceEnd(run) {
  if (!run || run.ended) return false;
  if (run.forceEndTimer) { clearTimeout(run.forceEndTimer); run.forceEndTimer = null; }
  try { run.cancelPerms?.(); } catch {}
  if (typeof run.forceFinish === "function") {
    try { run.forceFinish(); } catch (e) { log(`${runTag(run)} 强制收尾出错: ${e.message}`); }
  }
  try { run.forceKillAcp?.(); } catch {}
  const pooledPid = run.acpPooledPid > 0 ? run.acpPooledPid : 0;
  const excludePids = pooledPid ? [pooledPid, ...(Array.isArray(run.baselineChildPids) ? run.baselineChildPids : [])] : null;
  const killOpts = excludePids ? { excludePids } : undefined;
  killRunProcs(run.id, run.turnStartTicks ?? run.childStart, killOpts);
  if (run.originRunId && run.originRunId !== run.id && !pooledPid) {
    killRunProcs(run.originRunId, run.turnStartTicks ?? run.childStart, killOpts);
  }
  if (run.ended) return true;
  try { run.agents?.close(); } catch {}
  try { run.requeuePending?.(); } catch (e) { log("退回未送达消息失败: " + e.message); }
  endRun(run, run.sched && run.costSeen ? { costRaw: run.costSeen } : {});
  return true;
}

export function abortRun(run, { hold = true, userStopped = false, peerCancel = false } = {}) {
  if (!run || run.ended) return false;
  if (userStopped) run.userStopped = true;
  run.aborted = true;
  run.readyAbort?.abort();
  if (peerCancel) { /* Peer 精确取消不挂起同车道，也不标 retired */ }
  else if (hold) holdLane(run); else run.retired = true;
  try { run.cancelPerms?.(); } catch {}
  if (!run.child && run.preSpawn) { log(`${runTag(run)} ⏹ 起进程前停止，立即收尾`); endRun(run, { durationMs: 0 }); return true; }
  const acpStop = typeof run.cancelAcp === "function";
  if (acpStop) {
    log(`${runTag(run)} ⏹ 发送 ACP session/cancel`);
    try { run.cancelAcp(); } catch {}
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
    if (run.originRunId && run.originRunId !== run.id) {
      gone += killRunProcs(run.originRunId, run.turnStartTicks ?? run.childStart);
    }
    if (gone) log(`${runTag(run)} ⏹ 清掉这一轮脱出进程树的进程 ${gone} 个`);
    setTimeout(() => {
      if (run.ended) return;
      log(`${runTag(run)} ⏹ 停止 5 秒后还没收尾，强制关掉 claude 的输出管道`);
      killTree(c);
      let again = killRunProcs(run.id, run.childStart);
      if (run.originRunId && run.originRunId !== run.id) {
        again += killRunProcs(run.originRunId, run.turnStartTicks ?? run.childStart);
      }
      if (again) log(`${runTag(run)} ⏹ 清掉这一轮脱出进程树的进程 ${again} 个`);
      for (const s of [c.stdin, c.stdout, c.stderr]) try { s?.destroy(); } catch {}
      setTimeout(() => forceEnd(run), 2000).unref();
    }, 5000).unref();
  }
  return true;
}

/** 把这个会话排着的消息全挂起：点停止、权限卡上「拒绝并停止」都走这里 */
export function holdLane(run) {
  run.laneHeld = true;   // 已写进 stdin、还没被吃的插话，结束退回队首时也要挂起（#52 P2-3）
  try { run.cancelPerms?.(); } catch {}
  for (const q of QUEUE) if (sameLane(q, run)) { q.held = true; q.intr = false; }
}

// ── 空闲压缩（1h 热缓存、上下文 ≥ 20 万且 54 分钟无新请求时触发；环境变量供测试覆盖）──
const IDLE_MS = Number(process.env.CCAPP_IDLE_MS) || 54 * 60 * 1000, IDLE_MIN_TOKENS = Number(process.env.CCAPP_IDLE_MIN) || 200000;
const IDLE = new Map();   // 会话号 → { timer, ctx, at, size }
export function idleDisarm(sid) { const x = IDLE.get(sid); if (x) { clearTimeout(x.timer); IDLE.delete(sid); } }
export function idleDisarmAll() { for (const sid of [...IDLE.keys()]) idleDisarm(sid); }
function autoCompactOff() {
  if (/^(1|true)$/i.test(process.env.DISABLE_COMPACT || "") || /^(1|true)$/i.test(process.env.DISABLE_AUTO_COMPACT || "")) return true;
  if (!engineProfile(getEngineName()).hasLegacyClaudeSettingsAutoCompact) return false;
  try { return JSON.parse(fs.readFileSync(path.join(CFG.home, ".claude", "settings.json"), "utf8")).autoCompactEnabled === false; } catch { /* 忽略缺失或损坏的旧配置 */ return false; }
}
export function idleArm(sid, flags) {
  idleDisarm(sid);
  const ctx = flags.mainCtx || 0;
  const P = runProvider(sid);            // 按这个会话用的那家（缓存计时只对原生家有意义）
  if (SETTINGS.idleCompaction === false || !P.nativeModels) return;
  if (!flags.cache1h || flags.cache5m || ctx < IDLE_MIN_TOKENS || autoCompactOff()) return;
  let size = -1; try { size = fs.statSync(findSessionFile(sid).file).size; } catch { return; }
  const timer = setTimeout(() => idleFire(sid), IDLE_MS);
  timer.unref?.();
  IDLE.set(sid, { timer, ctx, at: Date.now(), size });
  log(`⏲ 空闲压缩已挂上：会话 ${sid.slice(0, 8)} 上下文 ${ctx}，${IDLE_MS / 60000} 分钟后没动静就压缩`);
}
function idleFire(sid) {
  const x = IDLE.get(sid);
  IDLE.delete(sid);
  const P = runProvider(sid);
  if (!x || SETTINGS.idleCompaction === false || !P.nativeModels) return;
  const why = (() => {
    if (laneRun("s:" + sid) || poolPort().hasIdleBurst(sid)) return "正在跑";
    if (QUEUE.some((q) => sidForItem(q) === sid)) return "有排队的消息";
    try { if (fs.statSync(findSessionFile(sid).file).size !== x.size) return "会话有新内容"; } catch { return "会话文件不见了"; }
    return null;
  })();
  if (why) { log(`⏲ 空闲压缩跳过（${why}）：会话 ${sid.slice(0, 8)}`); return; }
  log(`⏲ 空闲压缩：会话 ${sid.slice(0, 8)} 闲置 ${Math.round((Date.now() - x.at) / 60000)} 分钟，上下文 ${x.ctx}`);
  enqueue({ message: "/compact", sessionId: sid, auto: "idle", internal: true, preCompactCtx: x.ctx });
}

export function sessionGone(sid) { return sessionPresence(sid) === "missing"; }

/** 统计当前队列中「可立即起跑且不被运行中车道或活跃空闲突发阻塞」的待跑项数，与 pump() 同口径（S-5 / P2-8a） */
export function runnableQueueCount() {
  const seen = new Set();
  let count = 0;
  for (const q of QUEUE) {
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
  // startRun 在 RUNS.set 之前抛错时仍需清理定时任务上下文并唤醒下一条排队项，避免车道卡死（Lean QueueReconcile P3）
  if (item.peer) peerQueueHooks?.onStartFailure?.(item, e);
  if (item.sched) {
    const stub = { id: item.id, sched: item.sched, sessionId: item.sessionId || null, text: item.message, denied: [] };
    for (const h of END_HOOKS) { try { h(stub, { failed: true, finalText: String(e?.message || e) }); } catch { /* 单个结束钩子异常不阻塞其余钩子与泵出 */ } }
  }
  publishState();
  setImmediate(pump);
}

/** 有空位就从队列里挑能跑的：车道空闲、且是这条车道上排在最前的（同一会话不许插队、不许同时跑两轮） */
export function pump() {
  const blocked = new Set();
  for (let i = 0; i < QUEUE.length && RUNS.size < maxParallel(); ) {
    const q = QUEUE[i];
    if (q.held) { i++; continue; }                  // 停止时挂起的不自动发，也不挡后面新发的
    const st = checkStartable(q, true);
    if (st === "drop") { QUEUE.splice(i, 1); if (q.peer) peerQueueHooks?.onDrop?.(q, "start_guard_dropped"); publishState(); continue; }
    if (st === "hold") { publishState(); i++; continue; }
    const lane = laneOfItem(q), qsid = sidForItem(q), key = qsid || lane;
    if (blocked.has(key) || laneRun(lane, qsid) || (qsid && poolPort().hasIdleBurst(qsid))) { blocked.add(key); i++; continue; }
    if (qsid) {
      const at = sessionPresence(qsid);
      if (at === "missing" && !SESSIONS.has(qsid)) {
        log(`  会话 ${qsid} 已不在，丢掉它排着的一条消息`);
        QUEUE.splice(i, 1); if (q.peer) peerQueueHooks?.onDrop?.(q, "session_missing"); publishState(); continue;
      }
      if (at === "unreadable") { holdForStorage(q); publishState(); i++; continue; }
    }
    if (q.peer) {
      const pAuthOk = isPeerInboundAuthValid({ principalId: q.peer.principalId, epoch: q.peer.credentialEpoch, authDomainId: q.peer.authDomainId });
      const pConv = pAuthOk ? validatePeerConversationForRun(q.peer, { expectedCwd: q.cwd || "", checkBudget: true, checkEmptyChatDir: q.peer.mode === "chat" }) : { ok: false, reason: "peer_auth_revoked" };
      if (!pConv.ok) { dropPeerQueued(QUEUE.splice(i, 1)[0], pConv.reason || "peer_auth_revoked"); publishState(); continue; }
    }
    if (!isQueueRunPortBound()) { log("[queue] 运行执行器端口未装配，暂缓泵出"); break; }
    blocked.add(key);
    const item = QUEUE.splice(i, 1)[0];
    let startPromise;
    try { startPromise = queueRunPort.startRun(item); } // 同步占槽，RUNS.size 立刻算上它
    catch (e) { onStartFailure(item, e); continue; }
    Promise.resolve(startPromise).catch((e) => onStartFailure(item, e));
  }
}

/** 字符串数组：只留字符串，条数、每条长度、总长都有上限（总长见 settings-store 的 capList） */
export const strList = (a, n, len, total) => capList(a, n, len, total);
export function enqueue(body, commitHandoff, { requireDurable = false } = {}) {
  const item = buildQueuedItem(body, { id: newRunId(), at: Date.now(), capStrList: strList });
  // 自动投递须先写崩溃恢复副本；带交接回调时先落盘再销收据，两步都成功前不广播不运行。
  if (commitHandoff || requireDurable) {
    QUEUE.push(item);
    const markOk = saveRunMark();
    const handoffOk = markOk ? (commitHandoff ? !!commitHandoff(item) : true) : false;
    const out = resolveEnqueueHandoffOutcome({ markOk, handoffOk });
    if (out.rollback) {
      const at = QUEUE.lastIndexOf(item); if (at >= 0) QUEUE.splice(at, 1);
      saveRunMark();
      return null;
    }
    if (out.publishState) publish({ type: "state", ...snapshot() });
    if (out.pump) pump();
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
  if (!body.auto && !item.sched && item.sessionId) {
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
  // 定时任务不复用空闲进程，且须核对执行配置一致（#120-2）
  if (busyRun && busyRun.idle && !item.sched && sameExec(busyRun, item) && tryInject(busyRun, item)) { item.injected = true; publishState(); return item; }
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

function requeueFailedInject(item) {
  if (!item || item._steerRequeued || QUEUE.includes(item) || RUNS.has(item.id)) return;
  item._steerRequeued = true;
  item.injected = false;
  QUEUE.unshift(item);
  publishState();
  pump();
}

function tryInject(run, item) {
  if (!run.inject || item.peer || run.peer || item.sched || item.unattended || run.sched || run.unattended || run.auto) return false;
  const msg = item.message.trim();
  if (msg.startsWith("/") && (!engineProfile(getEngineName()).supportsRemoteSlashInject || !run.idle || LOCAL_CMD_RE.test(msg))) return false;
  const same = item.sessionId
    ? item.sessionId === run.sessionId
    : (!!item.follow && (item.follow === run.id || laneOfItem(item) === run.lane)) || (!!item.follow && !!run.sessionId && sidForItem(item) === run.sessionId);
  if (!same) return false;
  const res = run.inject(item);
  if (res && typeof res.then === "function") {
    res.then((out) => {
      if (!out || out.ok === false) requeueFailedInject(item);
    }, () => requeueFailedInject(item));
    return true;
  }
  return Boolean(res && (typeof res !== "object" || res.ok !== false));
}

/** 核对空闲进程起跑配置与新消息预测一致（#120-2） */
function sameExec(run, item) {
  if (!run.exec) return false;
  try { return sameExecIntent(run.exec, resolveExecIntent(item, pickQueueProvider(item))); } catch { return false; }
}

// ── /api/chat 请求级幂等（FIND-048/036，仅内存，网关重启后清空）──
const IDEM_TTL = 10 * 60 * 1000;
const IDEM_MAX = 200;
export const IDEM = new Map();      // 键 → { at, hash, res }（导出给测试看）
function idemPrune() {
  const now = Date.now();
  for (const [k, v] of IDEM) if (now - v.at > IDEM_TTL) IDEM.delete(k);
  while (IDEM.size > IDEM_MAX) IDEM.delete(IDEM.keys().next().value);
}

// ── 路由：/api/chat /api/interrupted/dismiss /api/queue/ ──
export async function routeQueue(req, res, u, p) {
  if (req.method === "POST" && p === "/api/chat") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    if (!String(b.message || "").trim()) return sendJson(res, 400, { error: "empty message" });
    // 幂等放在最前：第一次已经受理过了就直接回原来那条，别让「期间改了接口 / 队列满了 / Provider 没了」把重发拦成另一个错误
    const idem = chatIdemKey(b.idem), reqHash = idem ? chatIdemHash(b) : "";
    if (idem) {
      idemPrune();
      const prev = IDEM.get(idem);
      if (prev) {
        // 同一把键换了正文或目标会话/项目/模式：客户端把键用串了。回 409，别把新消息悄悄吞掉（Lean Queue-CE7a）
        if (prev.hash !== reqHash) return sendJson(res, 409, { error: "idem_conflict", message: tz("发送状态冲突，请重发。") });
        return sendJson(res, 200, { ...prev.res, duplicate: true });
      }
    }
    const q0 = buildChatProbe(b);
    const bad = validateChatRequest(b, { probe: q0, pk: pickQueueProvider(q0), queueLength: QUEUE.length });
    if (bad) return sendJson(res, bad.status, bad.body);
    if (typeof b.sessionId === "string" && b.sessionId.trim()) revokePeerConversationBySessionId(b.sessionId.trim(), "local_takeover");
    const item = enqueue({ ...b, internal: false, auto: undefined, requireDurable: true });   // auto（空闲压缩轮）也只许网关自己设（审查 10-30 第九份 后端低8）；落盘失败不回 200（TLA P2）
    if (!item) return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
    const out = { ok: true, id: item.id, injected: !!item.injected, started: RUNS.has(item.id) };
    if (idem) { IDEM.set(idem, { at: Date.now(), hash: reqHash, res: out }); idemPrune(); }
    return sendJson(res, 200, out);
  }
  if (req.method === "POST" && p === "/api/interrupted/dismiss") {
    // 带 id 只忽略那一条；不带（旧界面）全清
    const b = await readJsonObj(req, res);
    if (!b) return;
    const prev = INTERRUPTED;
    const plan = planDismissInterrupted({ prev, id: b && typeof b.id === "string" ? b.id : null });
    const saved = setInterrupted(plan.next);
    const pub = publishState();   // 回执文件写不进时，运行标记里的中断快照是第二份权威（兜底）
    const out = resolveDismissOutcome({ prev, next: INTERRUPTED, saved, published: pub });
    // 两份权威都落不了盘就回滚内存并报 500：界面别把「下次启动还会回来」的卡片报成已忽略（复核 P2-1）
    if (out.rollback) {
      INTERRUPTED = out.next;
      if (out.republish) publish({ type: "state", ...snapshot() });
      return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") });
    }
    return sendJson(res, out.status, { ok: true });
  }
  if (req.method === "POST" && p.startsWith("/api/queue/")) {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const act = p.slice("/api/queue/".length);
    const i = QUEUE.findIndex((q) => q.id === b.id);
    if (act === "clear") {
      // 带 ids 只清这些（前端只清当前会话的）；不带就全清
      if (Array.isArray(b.ids)) { const ids = new Set(b.ids.map(String)); for (let k = QUEUE.length - 1; k >= 0; k--) if (ids.has(QUEUE[k].id)) dropPeerQueued(QUEUE.splice(k, 1)[0], "queue_cleared"); }
      else for (const q of QUEUE.splice(0)) dropPeerQueued(q, "queue_cleared");
    } else if (i < 0) return sendJson(res, 404, { error: "not queued" });
    else if (act === "remove") dropPeerQueued(QUEUE.splice(i, 1)[0], "queue_removed");
    else if (act === "promote") {          // ⚡ 插话：塞进正在跑的这一轮（不打断）；塞不进就挪到队首
      const it = QUEUE.splice(i, 1)[0];
      if (it.held) RESUMED.add(it);
      it.held = false;                      // 挂起的消息靠这个放行
      const storageHold = it.storageHold;
      delete it.storageHold;
      const lr = laneRun(laneOfItem(it), sidForItem(it));
      // 读错后让 pump 先核对存储，不能绕过检查直接插话；执行配置变了也仍走排队。
      if (!(lr && !storageHold && sameExec(lr, it) && tryInject(lr, it))) {
        QUEUE.unshift(it);
        // 那一轮答完了、只剩后台任务：这条只能等它结束。用户点了 ⚡ 就是不等——连同后台任务结束它，收尾后这条接着发。
        // 输入还开着也要结束：配置已经变了，继续等它不会变成能注入的状态（#139 回归）
        if (lr && lr.idle && !lr.ended) { log("⚡ 上一轮只剩后台任务，结束它好发出排着的消息"); abortRun(lr, { hold: false }); }
      }
    } else if (act === "edit") {
      const t = String(b.text || "").trim();
      if (t.length > MSG_MAX) return sendJson(res, 413, { error: "too_long", message: tz("这条消息太长了（超过 200 万字），改成文件发吧。") });
      if (!t) dropPeerQueued(QUEUE.splice(i, 1)[0], "queue_removed"); else QUEUE[i].message = t;
    } else return sendJson(res, 404, { error: "unknown action" });
    publishState();
    pump();
    return sendJson(res, 200, { ok: true, queue: snapshot().queue });
  }
  return NEXT;
}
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
