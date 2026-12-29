// ─────────────────────────────────────────────────────────────────────
//  acp-idle-burst.mjs —— 空闲常驻池通知门闸、burst 防抖刷尾与同步封口
//
//  独占单次 idleBurst、idleRun（非枚举 log）、延迟门闸队列（上限 2000）、
//  工具/多步等待节奏与同步 flushIdle 封口边界（仅写 assistant 行、一次 run_end、
//  状态广播后 setImmediate(notifyIdleSettled)）。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { log } from "./config.mjs";
import { safeMode } from "./claude.mjs";
import { publish } from "./bus.mjs";
import { acpAgentDone } from "./agents.mjs";
import { checkSession, sealSession, sessionAnchor } from "./integrity.mjs";
import { runOfSession } from "./runs.mjs";
import {
  UUID_EXACT_RE, emitShellSubDone, firstLineOf, isChildKeyAliveFallback, listAcpChildren,
} from "./acp-proc.mjs";
import { acpSessionFile, persistAcpAssistantOnly } from "./acp-store.mjs";
import {
  acpTextOf, appendAgMarkSegment, captureSubagentSenders, emitToolResult,
  shouldOpenIdleBurst, translateAcpUpdate,
} from "./acp-events.mjs";
import {
  clearNonAgentBgTasks, matchHeuristicBgTasksFromText, pruneExpiredBgTasks, reconcileBgTasksFromList,
  recordRetiredTaskRef, removeBgTaskAndDependents, settleOneShotBgTasksFromText, upsertBgTaskItem,
} from "./acp-bgtasks.mjs";
import { closeAcpEntryIfQuietAndMarked, isAcpPoolEntryCurrent, notifyIdleSettled } from "./acp-pool.mjs";
import { discoverSubagentBindings, reconcileFinishedSubagents } from "./acp-subagents.mjs";
import { PROVIDER, flushBill, providerById } from "./providers.mjs";
import { flushUsage } from "./usage.mjs";
import {
  flushAgyUsageState, hasBrainTranscript, recordRpcFallbackUsage, registerBrainParent,
  resolveUsageModel, scanAgyBrain, scheduleAgyBrainFollowup,
} from "./agy-usage.mjs";
import { refreshAgyQuotaSoon } from "./login.mjs";

export const IDLE_TOOL_MAX_WAIT_MS = 60000;
export const IDLE_TOOL_DEBOUNCE_MS = 5000;
export const IDLE_MULTISTEP_DEBOUNCE_MS = 6000;
export const IDLE_DEFAULT_DEBOUNCE_MS = 1500;
export const IDLE_DEFERRED_LIMIT = 2000;
const IDLE_LOG_MAX_BYTES = 16 << 20;

export const IDLE_WAKE_KINDS = new Set([
  "agent_message_chunk", "text_delta", "agent_message",
  "agent_thought_chunk", "thinking_delta", "agent_thought",
  "tool_call", "tool_call_update", "plan", "compaction_update", "notice",
]);

// 空闲期只更新状态、不开 burst 的种类（MIG-16）：后台子代理/任务单独推来的
// 用量或模式更新，不值得开一次 run_start/run_end，也不落盘空正文回合。
export const IDLE_STATE_KINDS = new Set(["usage", "usage_update", "current_mode_update"]);

function createIdleLogBuffer() {
  const idleLog = [];
  let idleLogBytes = 0;
  const clipIdleEv = (ev) => {
    if (!ev || typeof ev !== "object") return ev;
    if ((ev.type === "tool_use" || ev.type === "tool_update") && ev.input && typeof ev.input === "object") {
      const inp = {};
      let cut = false;
      for (const [k, v] of Object.entries(ev.input)) {
        if (typeof v === "string" && v.length > 16384) { inp[k] = v.slice(0, 16384) + "…"; cut = true; }
        else inp[k] = v;
      }
      return cut ? { ...ev, input: inp, inputCut: true } : ev;
    }
    return ev;
  };
  const push = (ev) => {
    if (!ev) return;
    const prev = idleLog[idleLog.length - 1];
    if (
      prev && prev.type === ev.type
      && (ev.type === "text_delta" || ev.type === "thinking_delta" || ev.type === "delta")
      && typeof prev.text === "string" && typeof ev.text === "string"
    ) {
      if (idleLogBytes + ev.text.length <= IDLE_LOG_MAX_BYTES) {
        prev.text += ev.text;
        idleLogBytes += ev.text.length;
      }
      return;
    }
    const c = clipIdleEv(ev);
    if (c.type === "tool_update" && c.id) {
      for (let i = idleLog.length - 1; i >= 0; i--) {
        if (idleLog[i]?.type === "tool_update" && idleLog[i].id === c.id) { idleLog[i] = c; return; }
      }
    }
    let sz = 256;
    try { sz = JSON.stringify(c).length; } catch { /* 无法序列化时按估算字节计费 */ }
    if (idleLog.length < 2000 && idleLogBytes + sz <= IDLE_LOG_MAX_BYTES) {
      idleLog.push(c);
      idleLogBytes += sz;
    }
  };
  return { idleLog, push };
}

function settleIdleUsage({ entry, sessionId, brainDir, usage, nowFn }) {
  const subagentConvIds = [];
  const seenSub = new Set();
  const parentLower = sessionId ? String(sessionId).toLowerCase() : "";
  const addFocus = (cid) => {
    if (!cid || typeof cid !== "string") return;
    const s = cid.trim(), sl = s.toLowerCase();
    if (!s || sl === parentLower || seenSub.has(sl)) return;
    seenSub.add(sl);
    subagentConvIds.push(s);
    if (sessionId) registerBrainParent(s, sessionId);
  };
  for (const rec of entry.acpAgents?.values() || []) addFocus(rec?.convId);
  for (const c of entry.reportedAgentConvs || []) addFocus(c);
  const focusConvs = [sessionId, ...subagentConvIds].filter(Boolean);
  const provId = entry.providerId || PROVIDER?.id || "antigravity";
  const provObj = providerById(provId);
  const openAiModel = provObj?.protocol === "openai" ? String(entry.model || provObj.defaultModel || "").trim() : "";
  const activeProviderMap = {};
  const activeModelMap = openAiModel ? {} : null;
  for (const cid of focusConvs) {
    activeProviderMap[cid] = provId;
    if (activeModelMap) activeModelMap[cid] = openAiModel;
  }
  const u = usage || {};
  const cTok = Number(u.cache_read_input_tokens) || 0;
  const iTok = (Number(u.input_tokens) || 0) + cTok + (Number(u.cache_creation_input_tokens) || 0);
  const oTok = Number(u.output_tokens) || 0;
  const brainOpts = { activeProviderMap, ...(activeModelMap ? { activeModelMap } : {}), ...(brainDir ? { brainDir } : {}) };
  if (focusConvs.some((cid) => hasBrainTranscript(cid, brainDir))) {
    scanAgyBrain({ focusConvs, ...brainOpts }).catch(() => { /* 空闲脑图补扫异步失败不影响主封口 */ });
    scheduleAgyBrainFollowup(focusConvs, brainOpts);
  } else if (iTok > 0 || oTok > 0 || cTok > 0) {
    recordRpcFallbackUsage({
      convId: sessionId, rootSid: sessionId, turnId: `idle:${sessionId || "none"}:${nowFn()}`,
      providerId: provId, model: resolveUsageModel(entry.model || "antigravity", provId, openAiModel),
      iTok, oTok, cTok,
    });
  }
  flushUsage(true);
  flushBill(true);
  flushAgyUsageState(true);
  if (entry.providerLogin || PROVIDER?.login) refreshAgyQuotaSoon();
}

function settleIdleBgTasks({
  entry, burst, sessionId, poolScope, brainDir, isPidAlive, noRearm, aborted, nowFn, publishEvent,
}) {
  // 空闲回报任务结算（C-09 + P0-6）：确定性对账优先；中止/强制冲刷禁止跑猜测性启发式
  if (!entry.bgTasks?.size && !entry.acpAgents?.size) return;
  const now = nowFn();
  pruneExpiredBgTasks(poolScope, entry.bgTasks, now);
  discoverSubagentBindings({
    sessionId, brainDir, agents: entry.acpAgents, byConv: entry.acpAgentsByConv,
    bgTasks: entry.bgTasks, cursor: entry.subagentScanCursor, reportedTasks: entry.reportedFinishedTasks,
  });
  const reconciledSubagents = reconcileFinishedSubagents({
    agents: entry.acpAgents, bgTasks: entry.bgTasks, poolScope, sessionId, cwd: entry.cwd,
    agentDirs: entry.acpAgentDirs, reportedConvs: entry.reportedAgentConvs, reportedTasks: entry.reportedFinishedTasks,
    cursor: entry.subagentScanCursor, runId: burst.runId, brainDir, now,
  });
  if (noRearm || aborted || !burst.state.text || !entry.bgTasks?.size) return;

  const oneShotSettled = settleOneShotBgTasksFromText(poolScope, entry.bgTasks, {
    text: burst.state.text, spawnedIds: burst.spawnedIds, now,
  });
  const liveKidsNow = listAcpChildren(entry.client?.child?.pid);
  const liveKeySet = liveKidsNow ? new Set(liveKidsNow.map((c) => c.key)) : null;
  const hasCronMonitor = [...entry.bgTasks.values()].some((v) => v && v.type === "monitor" && !v.oneShot);
  const hasDiskTranscript = (rec) => {
    const lp = rec?.logPath || (rec?.convId && UUID_EXACT_RE.test(rec.convId) && brainDir
      ? path.join(brainDir, rec.convId, ".system_generated", "logs", "transcript.jsonl")
      : null);
    if (!lp) return false;
    try { return fs.statSync(lp).isFile(); } catch { /* 无法 stat 转录本视为不存在 */ return false; }
  };
  const isShellStillAlive = (v) => {
    if (!v || v.type !== "shell" || typeof v.childKey !== "string" || !v.childKey) return false;
    return Boolean((liveKeySet && liveKeySet.has(v.childKey)) || isChildKeyAliveFallback(v.childKey, "/proc", isPidAlive));
  };
  const nonDaemon = [...entry.bgTasks].filter(([, v]) => v.type !== "daemon" && v.type !== "monitor");
  const heuristicEligible = nonDaemon.filter(([k, v]) => {
    if (burst.spawnedIds?.has(k) || isShellStillAlive(v)) return false;
    if ((v.type === "agent" || v.type === "workflow") && hasDiskTranscript(entry.acpAgents?.get(k))) return false;
    return true;
  });
  const finishOne = (k, v) => {
    const rec = entry.acpAgents?.get(k);
    removeBgTaskAndDependents(poolScope, entry.bgTasks, k, (rm) => {
      emitShellSubDone(rm, "completed", (ev) => publishEvent({ ...ev, runId: burst.runId, sessionId }));
    }, rec?.convId ? [rec.convId] : null);
    if ((v.type === "agent" || v.type === "workflow") && rec && rec.status === "running") {
      rec.status = "done";
      if (rec.convId && entry.reportedAgentConvs) {
        const cl = rec.convId.toLowerCase();
        for (const c of [...entry.reportedAgentConvs]) if (String(c).toLowerCase() === cl) entry.reportedAgentConvs.delete(c);
      }
      const why = firstLineOf(burst.state.text);
      let reportFile = null;
      if (entry.cwd && sessionId) {
        try {
          reportFile = acpAgentDone(entry.cwd, sessionId, {
            id: k, dir: entry.acpAgentDirs?.get(k) || null, name: rec.name || "agent",
            status: "done", why, report: burst.state.text || "", convId: rec.convId || null, logPath: rec.logPath || null,
          });
        } catch { /* 写入子代理完成报告失败可忽略 */ }
      }
      publishEvent({
        type: "ag", runId: burst.runId, sessionId, k: "done", id: k, name: rec.name || "agent",
        by: rec.by || "main", status: "done", why, ...(reportFile ? { file: reportFile } : {}), at: nowFn(),
      });
    }
  };
  if (!reconciledSubagents && !oneShotSettled && !burst.prunedAny && !hasCronMonitor && nonDaemon.length === 1 && heuristicEligible.length === 1) {
    finishOne(heuristicEligible[0][0], heuristicEligible[0][1]);
  } else if (heuristicEligible.length > 0 && nonDaemon.length > 1) {
    for (const [k, v] of matchHeuristicBgTasksFromText({ nonDaemon, heuristicEligible, acpAgents: entry.acpAgents, text: burst.state.text })) {
      finishOne(k, v);
    }
  }
}

function createIdleBgCallbacks({
  entry, bgState, bgEmit, spawnedIds, sessionId, poolScope,
  emitPoolBg, attributeBgTaskChild, onBgTaskAdded, nowFn,
}) {
  const finishWorkflowAgentRec = (rec, status = "completed") => {
    if (!rec || rec.status !== "running") return;
    const agSt = status === "stopped" ? "stopped" : status === "failed" ? "failed" : "done";
    const why = agSt === "stopped" ? "已停止" : agSt === "failed" ? "执行失败" : "已完成";
    rec.status = agSt;
    let rf = null;
    if (entry.cwd && sessionId) {
      try {
        rf = acpAgentDone(entry.cwd, sessionId, {
          id: rec.id, dir: entry.acpAgentDirs?.get(rec.id) || null,
          name: rec.name || "workflow", status: agSt, why, report: "", convId: rec.convId || null, logPath: rec.logPath || null,
        });
      } catch { /* 写入工作流结束报告失败可忽略 */ }
    }
    const agEv = {
      type: "ag", k: "done", id: rec.id, name: rec.name || "workflow",
      by: rec.by || "main", status: agSt, why, ...(rf ? { file: rf } : {}), at: nowFn(),
    };
    appendAgMarkSegment(bgState, agEv);
    bgEmit(agEv);
  };
  const onTaskRemoved = (status) => (rm) => {
    if (status === "stopped" && rm?.toolId) (bgState.stoppedBgToolIds ||= new Set()).add(rm.toolId);
    emitShellSubDone(rm, status, bgEmit);
    if (rm?.type === "workflow") finishWorkflowAgentRec(entry.acpAgents?.get(rm.id), status);
  };
  const onBgExpire = () => { emitPoolBg?.(); closeAcpEntryIfQuietAndMarked(sessionId, entry); };
  return {
    onTaskRetire: (ref) => { if (ref && entry.retiredTaskIds && /(?:^|\/)(task-\d+)(?:\.log)?$/.test(String(ref))) recordRetiredTaskRef(entry.retiredTaskIds, ref, { sessionId, maxSize: 500 }); },
    onBgAdd: (t) => {
      const res = upsertBgTaskItem(poolScope, entry.bgTasks, t, { now: nowFn(), daemonChildKeys: entry.daemonChildKeys, attributeChild: attributeBgTaskChild, onExpire: onBgExpire });
      if (!res) return;
      if (res.isNew) spawnedIds.add(res.item.id);
      onBgTaskAdded?.();
      emitPoolBg?.();
    },
    onBgRemove: (id, status = "completed", extraCondIds = null) => { if (id && removeBgTaskAndDependents(poolScope, entry.bgTasks, id, onTaskRemoved(status), extraCondIds)) emitPoolBg?.(); },
    onBgClearTasks: () => {
      if (clearNonAgentBgTasks(poolScope, entry.bgTasks, (k, v, isTaskWorkflow) => { emitShellSubDone(v, "completed", bgEmit); if (isTaskWorkflow) finishWorkflowAgentRec(entry.acpAgents?.get(k), "completed"); })) emitPoolBg?.();
    },
    onBgReconcileTasks: (outText) => { if (reconcileBgTasksFromList(poolScope, entry.bgTasks, outText, onTaskRemoved("completed"))) emitPoolBg?.(); },
  };
}

/** 为单次入池挂载创建空闲 burst 控制器（门闸、防抖与同步 flushIdle 封口） */
export function createAcpIdleBurstController({
  entry, sessionId, mountEpoch = entry?._poolEpoch ?? 0, poolScope = `pool:${sessionId}`, brainDir = "",
  onBgChange = null, emitPoolBg = null, onCommands = null, attributeBgTaskChild = null, isPidAlive = null,
  onBurstActivity = null, pruneExitedWatchShells = null, onBgTaskAdded = null, onAfterFlushRearm = null,
  hasActiveForegroundRun = () => Boolean(runOfSession(sessionId)), isEntryActive = null,
  clock = null, scheduleImmediate = (fn) => setImmediate(fn), publishEvent = publish,
  notifySettled = notifyIdleSettled, persistAssistantOnly = persistAcpAssistantOnly,
  toolMaxWaitMs = IDLE_TOOL_MAX_WAIT_MS, toolDebounceMs = IDLE_TOOL_DEBOUNCE_MS,
  multiStepDebounceMs = IDLE_MULTISTEP_DEBOUNCE_MS, defaultDebounceMs = IDLE_DEFAULT_DEBOUNCE_MS,
} = {}) {
  const nowFn = clock?.now || (() => Date.now());
  const setTimeoutFn = clock?.setTimeout || ((fn, ms) => setTimeout(fn, ms));
  const clearTimeoutFn = clock?.clearTimeout || ((t) => clearTimeout(t));

  let idleBurst = null, idleFlushTimer = null, deferredDrainTimer = null, openingBurst = false, drainingDeferred = false;
  const deferredIdleUpdates = [];
  const hasPendingWork = () => Boolean(idleBurst || openingBurst || drainingDeferred || deferredIdleUpdates.length > 0);

  const isCurrentMount = () => {
    if (typeof isEntryActive === "function") return Boolean(isEntryActive(entry, mountEpoch, { requireOpen: false }));
    if (!isAcpPoolEntryCurrent(sessionId, entry, { requireIdle: true, requireOpen: false })) return false;
    return !mountEpoch || entry._poolEpoch === mountEpoch;
  };
  const isCurrentOpenMount = () => {
    if (typeof isEntryActive === "function") return Boolean(isEntryActive(entry, mountEpoch, { requireOpen: true }));
    return isCurrentMount() && !entry.client?.closed;
  };

  const clearFlushTimer = () => {
    if (!idleFlushTimer) return;
    const cur = idleFlushTimer;
    idleFlushTimer = null;
    clearTimeoutFn(cur);
  };

  const clearIdleDeferred = () => {
    deferredIdleUpdates.length = 0;
    entry.idleDeferredCount = 0;
    if (!deferredDrainTimer) return;
    const cur = deferredDrainTimer;
    deferredDrainTimer = null;
    clearTimeoutFn(cur);
  };

  const flushIdle = (noRearm = false, { aborted = false } = {}) => {
    clearFlushTimer();
    const b = idleBurst;
    if (!b) return false;
    // 同步封口第一步：立即摘除活动对象，杜绝 onClose / publish / onBgChange 重入二次收尾
    idleBurst = null;
    entry.idleRun = null;
    entry.idleBurstActive = false;

    for (const tool of b.state.tools.values()) {
      if (!tool.done) {
        const st = String(tool.status || "").toLowerCase();
        tool.cancelled = aborted || st === "cancelled" || st === "canceled";
        tool.isError = !tool.cancelled && (st === "failed" || st === "error");
        if (tool.cancelled && !tool.output) tool.output = "（已中断）";
        emitToolResult(tool, b.emit, b.state);
      }
      entry.knownToolIds?.add(tool.id);
    }
    if (entry.ignoreAgentWindow && b.state.usage?.context_window) delete b.state.usage.context_window;
    const hasIdleData = !!(sessionId && (b.state.text || b.state.thinking || b.state.tools.size || b.state.segments?.length));
    const idleFile = hasIdleData ? acpSessionFile(entry.cwd, sessionId) : null;
    if (idleFile) {
      try { checkSession(sessionId, idleFile); } catch { /* 校验已有会话失败不阻断空闲落盘 */ }
    }
    const idleAnchor = idleFile ? sessionAnchor(idleFile) : null;
    persistAssistantOnly({
      cwd: entry.cwd, sessionId, assistantText: b.state.text, thinking: b.state.thinking,
      tools: [...b.state.tools.values()], segments: b.state.segments, model: entry.model,
      usage: b.state.usage, durationMs: nowFn() - b.startedAt,
    });
    if (idleFile) {
      try { sealSession(sessionId, idleFile, { base: idleAnchor }); } catch (e) { log(`[agy-acp] 空闲落盘封签失败: ${e.message}`); }
    }
    if (b.state.usage) {
      entry.lastUsage = b.state.usage;
      if (Number(b.state.usage.context_tokens) > 0) entry.lastContextTokens = Number(b.state.usage.context_tokens);
    }
    settleIdleUsage({ entry, sessionId, brainDir, usage: b.state.usage, nowFn });
    settleIdleBgTasks({
      entry, burst: b, sessionId, poolScope, brainDir, isPidAlive, noRearm, aborted, nowFn, publishEvent,
    });
    publishEvent({
      type: "run_end", runId: b.runId, sessionId, ok: !aborted,
      ...(aborted ? { aborted: true } : {}), resultText: b.state.text,
      durationMs: nowFn() - b.startedAt, costUsd: 0,
      ...(b.state.usage ? { usage: b.state.usage } : {}),
    });
    // 无论 bgChanged 与否，idleRun 清空后必推一次权威 state 快照，消除前端停止钮卡死（P0-11）
    onBgChange?.([...(entry.bgTasks?.values() || [])]);
    log(`[agy-acp idle] 后台唤醒回报已${aborted ? "中断" : "推送并落盘"}（${sessionId.slice(0, 8)}，${b.state.text.length} 字）`);
    if (!noRearm && !closeAcpEntryIfQuietAndMarked(sessionId, entry) && isCurrentOpenMount()) onAfterFlushRearm?.();
    // 严格晚于 run_end 与状态广播，通知队列泵出因 idleBurst 互斥而等待的新消息（C-02）
    scheduleImmediate(() => notifySettled(sessionId));
    return true;
  };

  const scheduleIdleFlush = () => {
    clearFlushTimer();
    if (!idleBurst) return;
    const hasPendingTool = [...idleBurst.state.tools.values()].some((t) => !t.done);
    // 多步工具调用 / 思考收尾后尚无正文（segText 为空）时拉长防抖至 6s，防 1.5s 提前拆碎唤醒（P0-7）
    const midMultiStep = !!(idleBurst && !idleBurst.state.segText && (idleBurst.state.tools.size > 0 || idleBurst.lastWasThought));
    const waitMs = hasPendingTool ? toolDebounceMs : (midMultiStep ? multiStepDebounceMs : defaultDebounceMs);
    const timer = setTimeoutFn(() => {
      if (idleFlushTimer === timer) idleFlushTimer = null;
      if (!idleBurst) return;
      const stillPending = [...idleBurst.state.tools.values()].some((t) => !t.done);
      if (stillPending && nowFn() - (idleBurst.lastUpdateAt || idleBurst.startedAt) < toolMaxWaitMs) {
        scheduleIdleFlush();
        return;
      }
      flushIdle();
    }, waitMs);
    timer?.unref?.();
    idleFlushTimer = timer;
  };

  const scheduleDeferredDrain = () => {
    if (deferredDrainTimer || !deferredIdleUpdates.length) return;
    const timer = setTimeoutFn(() => {
      if (deferredDrainTimer === timer) deferredDrainTimer = null;
      drainDeferredIdleUpdates();
    }, 50);
    timer?.unref?.();
    deferredDrainTimer = timer;
  };

  const drainDeferredIdleUpdates = () => {
    if (deferredDrainTimer) { const cur = deferredDrainTimer; deferredDrainTimer = null; clearTimeoutFn(cur); }
    if (!deferredIdleUpdates.length) return;
    if (!isCurrentOpenMount()) { deferredIdleUpdates.length = 0; entry.idleDeferredCount = 0; return; }
    if (hasActiveForegroundRun()) { scheduleDeferredDrain(); return; }
    drainingDeferred = true;
    entry.idleDraining = true;
    try {
      const batch = deferredIdleUpdates.splice(0, deferredIdleUpdates.length);
      entry.idleDeferredCount = deferredIdleUpdates.length;
      for (const [m, p] of batch) { if (!isCurrentOpenMount()) break; handleNotification(m, p); }
    } finally {
      drainingDeferred = false;
      entry.idleDraining = false;
      entry.idleDeferredCount = deferredIdleUpdates.length;
    }
    if (!hasPendingWork()) closeAcpEntryIfQuietAndMarked(sessionId, entry);
  };

  const releaseIdleGate = () => {
    if (!deferredIdleUpdates.length || !isCurrentOpenMount()) return;
    scheduleImmediate(drainDeferredIdleUpdates);
  };

  const openIdleBurst = () => {
    // H04：进入首帧处理前立起过渡态，防止 pruneExitedWatchShells 期间同步关池；回调返回后复核挂载身份
    openingBurst = true;
    entry.idleBurstOpening = true;
    try {
      const bgPruned = Boolean(pruneExitedWatchShells?.());
      if (!isCurrentMount()) return false;
      const runId = "acp-bg-" + crypto.randomBytes(4).toString("hex");
      const startedAt = nowFn();
      const { idleLog, push: pushIdleLog } = createIdleLogBuffer();
      const spawnedIds = new Set();
      const bgEmit = (ev) => {
        const fullEv = { ...ev, runId, sessionId };
        if (entry.idleRun) entry.idleRun.lastEvAt = nowFn();
        pushIdleLog(fullEv);
        publishEvent(fullEv);
      };
      const bgState = {
        text: "", thinking: "", tools: new Map(), segments: [], knownToolIds: entry.knownToolIds,
        usage: null, ignoreAgentWindow: !!entry.ignoreAgentWindow, promptSent: true,
        permMode: entry.permMode, cwd: entry.cwd, brainDir, sessionId,
        acpAgents: entry.acpAgents, acpAgentsByConv: entry.acpAgentsByConv,
        acpAgentDirs: entry.acpAgentDirs, reportedAgentConvs: entry.reportedAgentConvs,
        reportedFinishedTasks: entry.reportedFinishedTasks,
        clearEntryUserMsgTail: () => { entry._userMsgTail = ""; entry._userMsgId = ""; },
        onCommands,
      };
      Object.assign(bgState, createIdleBgCallbacks({
        entry, bgState, bgEmit, spawnedIds, sessionId, poolScope,
        emitPoolBg, attributeBgTaskChild, onBgTaskAdded, nowFn,
      }));
      idleBurst = {
        runId, startedAt, lastUpdateAt: startedAt, state: bgState, emit: bgEmit,
        prunedAny: bgPruned, spawnedIds, lastWasThought: false,
      };
      entry.idleBurstActive = true;
      const curBgList = [...(entry.bgTasks?.values() || [])];
      const idleRunObj = {
        id: runId, cid: null, text: "", sessionId, follow: null, startedAt, lastEvAt: startedAt,
        perms: [], idle: false, sealed: false, bg: curBgList.length, bgList: curBgList,
        auto: "bg", permMode: entry.permMode || null,
      };
      Object.defineProperty(idleRunObj, "log", { value: idleLog, enumerable: false });
      entry.idleRun = idleRunObj;
      const startEv = { type: "run_start", runId, sessionId, text: "", auto: "bg", startedAt };
      pushIdleLog(startEv);
      publishEvent(startEv);
      onBgChange?.(curBgList);
      return true;
    } finally {
      openingBurst = false;
      entry.idleBurstOpening = false;
    }
  };

  const handleNotification = (method, params) => {
    if (!isCurrentMount()) return;
    if (method !== "session/update") return;
    if (params?.sessionId && sessionId && String(params.sessionId) !== String(sessionId)) return;
    const upd = params?.update || params || {};
    const kind = upd.sessionUpdate || upd.type || "";
    if (kind === "available_commands_update") {
      const cmds = Array.isArray(upd.availableCommands) ? upd.availableCommands : [];
      if (cmds.length) onCommands?.(cmds);
      return;
    }
    // 空闲期捕获子代理唤醒信封（user_message* 中的 [Message] sender=<uuid>），不回显也不开 burst（C-09 + S-3/P2-5）
    if (kind === "user_message" || kind === "user_message_chunk") {
      entry.lastUsed = nowFn();
      const uText = acpTextOf(upd.content ?? upd.summary ?? upd.text);
      const uOpt = { resetAfter: kind === "user_message", msgId: upd.messageId ? String(upd.messageId) : "" };
      captureSubagentSenders(uText, entry, uOpt);
      if (idleBurst?.state) captureSubagentSenders(uText, idleBurst.state, uOpt);
      if (sessionId && entry.reportedAgentConvs?.size) {
        for (const c of entry.reportedAgentConvs) registerBrainParent(c, sessionId);
      }
      if (entry.reportedFinishedTasks?.size && (entry.bgTasks?.size || entry.acpAgents?.size)) {
        reconcileFinishedSubagents({
          agents: entry.acpAgents, bgTasks: entry.bgTasks, poolScope, sessionId, cwd: entry.cwd,
          agentDirs: entry.acpAgentDirs, reportedConvs: entry.reportedAgentConvs, reportedTasks: entry.reportedFinishedTasks,
          cursor: entry.subagentScanCursor, runId: idleBurst?.runId || null, onBgChanged: emitPoolBg, emitAg: idleBurst?.emit || null, brainDir,
        });
        if (!hasPendingWork()) closeAcpEntryIfQuietAndMarked(sessionId, entry);
      }
      return;
    }
    // MIG-16：空闲期用量/模式更新只更新 entry 与界面，不开 burst；
    // 若 idleBurst 已处于活跃状态，usage/usage_update 进入 idleBurst.state 供本轮落盘与记账使用。
    if (IDLE_STATE_KINDS.has(kind) && (!idleBurst || kind === "current_mode_update")) {
      entry.lastUsed = nowFn();
      if (entry.idleRun) entry.idleRun.lastEvAt = entry.lastUsed;
      const st = {
        usage: entry.lastUsage || null, ignoreAgentWindow: !!entry.ignoreAgentWindow,
        permMode: entry.permMode, promptSent: true, sessionId, cwd: entry.cwd,
        knownToolIds: entry.knownToolIds, tools: new Map(),
      };
      translateAcpUpdate(params, st, (ev) => {
        if (ev.type === "run_tokens") return;
        if (ev.type === "perm_mode") {
          if (entry.permSync?.inFlight) return;
          const isRestricted = Boolean(entry.restrictedRun || entry.restrictMode || entry.unattended || (Array.isArray(entry.allowedTools) && entry.allowedTools.length > 0) || (Array.isArray(entry.disallowedTools) && entry.disallowedTools.length > 0) || safeMode());
          const isPermissive = ev.mode === "bypassPermissions" || ev.mode === "acceptEdits" || ev.mode === "auto";
          if (isRestricted && isPermissive) {
            entry.permSyncDirty = true;
            if (entry.permSync) entry.permSync.dirty = true;
            return;
          }
          entry.permMode = ev.mode;
          entry.appliedPermMode = ev.mode;
          if (entry.permSync) entry.permSync.appliedMode = ev.mode;
          if (entry.idleRun) entry.idleRun.permMode = ev.mode;
        }
        publishEvent({ ...ev, sessionId });
      });
      if (st.usage) {
        entry.lastUsage = st.usage;
        entry.lastContextTokens = Number(st.usage.context_tokens) || entry.lastContextTokens || 0;
      }
      return;
    }
    if (!idleBurst && !shouldOpenIdleBurst(kind, upd, entry, IDLE_WAKE_KINDS)) return;
    if (!idleBurst && hasActiveForegroundRun()) {
      if (deferredIdleUpdates.length < IDLE_DEFERRED_LIMIT) deferredIdleUpdates.push([method, params]);
      entry.idleDeferredCount = deferredIdleUpdates.length;
      scheduleDeferredDrain();
      return;
    }
    onBurstActivity?.();
    entry.lastUsed = nowFn();
    if (!idleBurst && !openIdleBurst()) return;
    else if (idleBurst) {
      const nowAt = nowFn();
      idleBurst.lastUpdateAt = nowAt;
      if (entry.idleRun) entry.idleRun.lastEvAt = nowAt;
    }
    if (!idleBurst) return;
    idleBurst.lastWasThought = kind === "agent_thought_chunk" || kind === "thinking_delta" || kind === "agent_thought";
    translateAcpUpdate(params, idleBurst.state, idleBurst.emit);
    scheduleIdleFlush();
  };

  entry.flushIdle = flushIdle;
  entry.clearIdleDeferred = clearIdleDeferred;
  entry.releaseIdleGate = releaseIdleGate;
  entry.hasPendingIdleWork = hasPendingWork;
  entry.idleDeferredCount = 0;

  return {
    isActive: () => Boolean(idleBurst),
    hasPendingWork,
    deferredCount: () => deferredIdleUpdates.length,
    handleNotification,
    flushIdle,
    clearIdleDeferred,
    releaseIdleGate,
    drainDeferredIdleUpdates,
  };
}
