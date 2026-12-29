// ─────────────────────────────────────────────────────────────────────
//  acp.mjs —— Antigravity CLI (`agy acp`) Agent Client Protocol (JSON-RPC 2.0) 引擎
//
//  主回合编排入口（runAcpTurn）与对外统一导出面板；底层职责拆分至：
//    · acp-proc.mjs          /proc 进程树、活性探测与任务日志
//    · acp-store.mjs         JSONL 会话路径编码、已见工具去重与落盘
//    · acp-client.mjs        JSON-RPC 2.0 stdio 客户端、进程组终止与池键
//    · acp-handshake.mjs     冷启动握手、模型/思考强度/模式协商与 load 重放屏障
//    · acp-prompts.mjs       提示发送组（串行发出、并发响应与按请求结算）
//    · acp-events.mjs        工具分类、事件翻译、副作用追踪与权限映射
//    · acp-pool.mjs          常驻进程池、后台任务定时清理与会话关闭
//    · acp-subagents.mjs     子代理转录本绑定、完工对账与任务日志观测
//    · acp-idle.mjs          回合后入池、空闲后台唤醒与自动回收
//    · acp-turn-bg.mjs       回合后台任务控制、子进程归属、轮询观测与超时续期
//    · acp-turn-handlers.mjs 回合事件回调、权限裁决、elicitation 与 run 钩子
//    · acp-turn-compact.mjs  /compact 校准、终态收尾与一次性落盘门闩
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import crypto from "node:crypto";
import { CFG, LIVE, log, tz } from "./config.mjs";
import { buildCapabilities, setLastInit } from "./caps.mjs";
import { isVerificationRequiredText, noteAuthTier, noteVerificationRequired } from "./login.mjs";
import { nowTicks, procStart } from "./leftover.mjs";
import { safeMode, safeModePerm } from "./claude.mjs";

import {
  ACP_BG_GRACE_MS, ACP_BG_POLL_MS, acpBgShellActive, acpChildActive, isChildKeyAliveFallback,
  isPidAliveFallback, killBgChildTree, listAcpChildren, listDescendantPids, readAcpTaskDescriptions,
  readProcCpuTicks, readTaskLogTail, scanAcpTaskLogs,
} from "./acp-proc.mjs";
import {
  acpSessionFile, encodeProjectDir, persistAcpAssistantOnly, persistAcpTurn,
  persistAcpUserTurn, readKnownToolIds,
} from "./acp-store.mjs";
import {
  ACP_DEFAULT_PROMPT_TIMEOUT_MS, ACP_KILL_GRACE_MS, ACP_MAX_PROMPT_TIMEOUT_MS, ACP_PROTOCOL_VERSION,
  createAcpClient, killAcpChild, poolKey, withAgySettingsLock,
} from "./acp-client.mjs";
import {
  acpTextOf, acpToGuardInput, acpToolGroups, appendAgMarkSegment, classifyAcpTool, ensureTurnSegments,
  isAcpCanceledToolOutput, isAcpToolAllowed, isAcpToolDisallowed, mergeToolOutput, pickAcpAllowOption,
  resolveAcpToolName, shouldOpenIdleBurst, translateAcpUpdate,
} from "./acp-events.mjs";
import {
  ACP_LIVE_CLIENTS, abortAcpIdleBurst, acpActiveOriginRuns, acpPoolSessionForPid, acpSessionByRunId,
  armBgExpiryTimer, borrowAcpPoolEntry, clearAllBgExpiryTimers, closeAcpSession, closeAllAcpClients,
  destroyAcpClientByIdentity, getAcpIdleRuns, getAcpPoolBg, getLiveAcpAgentIds, getLiveAcpAgentRecords,
  hasAcpIdleBurst, inspectAcpPoolSlot, isAcpClientDead, isAcpClientMarkedForEvict, markAcpEntryForceClose, onAcpIdleSettled,
  pruneExpiredBgTasks, releaseAcpIdleGate, setAcpPoolPermMode, settleEntryOnDestroy, stopAcpBgTask,
} from "./acp-pool.mjs";
import { discoverSubagentBindings, isSubagentTranscriptIdle } from "./acp-subagents.mjs";
import {
  buildEffectiveAgyArgs, coldStartAcpSession, createPermSync,
  negotiateAcpSessionConfig, validateAcpModelSelection, waitPermSync,
} from "./acp-handshake.mjs";
import { createAcpPromptGroup, mergePromptUsage } from "./acp-prompts.mjs";
import { parkAcpEntryInPool } from "./acp-idle.mjs";
import { createTurnBgController } from "./acp-turn-bg.mjs";
import { attachRunControls, createTurnHandlers, isBenignStderr, killAcpTurnChildren, snapshotAcpTurnBaseline } from "./acp-turn-handlers.mjs";
import {
  createTurnPersistLatch, reconcilePostTurnUsageAndCompact,
  resolvePreCompactContext, settleUnfinishedTurnTools,
} from "./acp-turn-compact.mjs";

export {
  ACP_PROTOCOL_VERSION, ACP_BG_POLL_MS, ACP_BG_GRACE_MS, ACP_DEFAULT_PROMPT_TIMEOUT_MS, ACP_MAX_PROMPT_TIMEOUT_MS, ACP_KILL_GRACE_MS,
  listAcpChildren, isPidAliveFallback, isChildKeyAliveFallback, listDescendantPids, killBgChildTree,
  scanAcpTaskLogs, readTaskLogTail, readAcpTaskDescriptions, shouldOpenIdleBurst, acpBgShellActive, readProcCpuTicks, acpChildActive,
  killAcpChild, closeAcpSession, getLiveAcpAgentIds, getLiveAcpAgentRecords, acpSessionByRunId, acpActiveOriginRuns,
  getAcpPoolBg, getAcpIdleRuns, onAcpIdleSettled, hasAcpIdleBurst, abortAcpIdleBurst, setAcpPoolPermMode, stopAcpBgTask, closeAllAcpClients, releaseAcpIdleGate,
  encodeProjectDir, acpSessionFile, acpTextOf, mergeToolOutput, pickAcpAllowOption,
  isSubagentTranscriptIdle, discoverSubagentBindings, readKnownToolIds, createAcpClient,
  classifyAcpTool, resolveAcpToolName, isAcpCanceledToolOutput, translateAcpUpdate, ensureTurnSegments, appendAgMarkSegment,
  persistAcpAssistantOnly, persistAcpUserTurn, persistAcpTurn,
  withAgySettingsLock, acpPoolSessionForPid, isAcpToolDisallowed, isAcpToolAllowed, acpToGuardInput, poolKey,
  mergePromptUsage,
};

/** 回合一次性进程租约：集中管理借回/冷启客户端身份、不可逆禁入池标记、按身份销毁与 park/destroy 严格二选一 */
function createTurnLease({ defaultOriginRunId }) {
  let entry = null, reused = false, client = null, liveMeta = null;
  let originRunId = defaultOriginRunId, originStart = null;
  let canKeep = false, keepBlocked = false, released = false, outcome = null;
  const destroyedClients = new WeakSet();

  const destroyClientOnce = ({ targetClient = client, sessionId = null, immediate = false } = {}) => {
    if (!targetClient || destroyedClients.has(targetClient)) return false;
    destroyedClients.add(targetClient);
    return destroyAcpClientByIdentity({ client: targetClient, sessionId, entry, immediate });
  };

  return {
    get entry() { return entry; },
    get reused() { return reused; },
    get client() { return client; },
    get originRunId() { return originRunId; },
    get originStart() { return originStart; },
    borrow(sessionId, key) {
      const got = borrowAcpPoolEntry(sessionId, key);
      if (!got.reused || !got.entry) return null;
      entry = got.entry;
      reused = true;
      client = entry.client;
      originRunId = String(entry.originRunId || "");
      originStart = entry.originStart ?? null;
      return entry;
    },
    attachColdClient(nextClient, { startTicks, sessionId }) {
      client = nextClient;
      originStart = startTicks;
      liveMeta = { client: nextClient, originRunId, originStart, sessionId: sessionId || "", acpAgents: null, acpAgentDirs: null };
      ACP_LIVE_CLIENTS.set(nextClient, liveMeta);
      nextClient.child?.once?.("close", () => ACP_LIVE_CLIENTS.delete(nextClient));
      nextClient.child?.once?.("error", () => ACP_LIVE_CLIENTS.delete(nextClient));
    },
    updateSessionId(sessionId) {
      if (liveMeta && sessionId) liveMeta.sessionId = sessionId;
    },
    bindSessionAgents(sessionId, state) {
      const targetMeta = liveMeta || (client && ACP_LIVE_CLIENTS.has(client) ? ACP_LIVE_CLIENTS.get(client) : null);
      if (targetMeta) {
        if (sessionId) targetMeta.sessionId = sessionId;
        targetMeta.acpAgents = (state.acpAgents ||= new Map());
        targetMeta.acpAgentDirs = (state.acpAgentDirs ||= new Map());
      }
      if (entry && sessionId) entry.sessionId = sessionId;
    },
    disallowKeep() { keepBlocked = true; canKeep = false; },
    markKeepEligible(eligible) { canKeep = !keepBlocked && Boolean(eligible); },
    destroyNow({ sessionId = null, immediate = false } = {}) {
      keepBlocked = true;
      canKeep = false;
      return destroyClientOnce({ sessionId, immediate });
    },
    release({ sessionId, park, settle, onOtherBusy }) {
      if (released) return outcome;
      released = true;
      const { prevBeforePool, prevOtherBusy, evictedOrForced } = inspectAcpPoolSlot(sessionId, entry, client);
      if (canKeep && !keepBlocked && !isAcpClientDead(client) && !prevOtherBusy && !evictedOrForced) {
        const parkRes = park(prevBeforePool);
        if (parkRes && parkRes.ok !== false) { outcome = "parked"; return outcome; }
      }
      outcome = "destroyed";
      if (prevOtherBusy) onOtherBusy?.();
      settle(prevOtherBusy);
      destroyClientOnce({ sessionId, immediate: false });
      return outcome;
    },
  };
}

/** 回合唯一终结器：解绑定时器、run/entry 钩子，并由租约执行严格互斥的 park 或 settle+destroy */
function finalizeTurn(ctx) {
  ctx.turnFinalized = true;
  if (ctx.run?.aborted || ctx.run?.userStopped) killAcpTurnChildren(ctx, "SIGKILL");
  ctx.bgCtrl.clearActiveBgWatch();
  clearAllBgExpiryTimers(ctx.turnScope);
  const entry = ctx.lease.entry;
  if (entry && entry.dropActiveBg === ctx.bgCtrl.dropActiveBg) entry.dropActiveBg = null;
  if (entry && entry.onForceDowngrade === ctx.onForceDowngrade) entry.onForceDowngrade = null;
  if (ctx.run?.perms?.size > 0) {
    try { ctx.run.cancelPerms?.({ interrupt: false }); } catch { /* 回合终结清理残留权限卡失败可忽略 */ }
  }
  if (ctx.run) Object.assign(ctx.run, { inject: null, child: null, cancelAcp: null, dropAcpBg: null, forceFinish: null, forceKillAcp: null, setMode: null });
  const sid = ctx.activeSessionId;
  return ctx.lease.release({
    sessionId: sid,
    onOtherBusy: () => log(`[agy-acp] 会话 ${sid.slice(0, 8)} 旧轮仍在跑，本轮进程不进池、直接销毁`),
    park: (prevBeforePool) => parkAcpEntryInPool({
      poolEntry: ctx.poolEntry, client: ctx.client, activeSessionId: ctx.activeSessionId, pKey: ctx.pKey,
      originRunId: ctx.lease.originRunId, originStart: ctx.lease.originStart,
      onBgChange: ctx.onBgChange, onBgWake: ctx.onBgWake, cwd: ctx.cwd,
      sessModels: ctx.sessModels, sessModes: ctx.sessModes, sessConfig: ctx.sessConfig,
      model: ctx.model, modelApplied: ctx.modelApplied, reused: ctx.reused,
      effort: ctx.switchEffort, effortApplied: ctx.effortApplied, permMode: ctx.permMode,
      effectivePermMode: ctx.permSync.appliedMode, permSync: ctx.permSync, useSkipPermsFlag: ctx.useSkipPermsFlag,
      disallowedTools: ctx.disallowedTools, allowedTools: ctx.allowedTools, restrictedRun: ctx.restrictedRun, restrictMode: ctx.restrictMode,
      promptCapabilities: ctx.promptCapabilities, canClose: ctx.canClose, canLogout: ctx.canLogout,
      authType: ctx.authType, providerId: ctx.providerId, providerLogin: ctx.providerLogin,
      systemPromptAppend: ctx.appliedSysAppend, run: ctx.run, state: ctx.state, bgTasks: ctx.bgTasks,
      subagentScanCursor: ctx.subagentScanCursor, turnNudgedBgTasks: ctx.turnNudgedBgTasks,
      retiredTaskIds: ctx.retiredTaskIds, brainDir: ctx.brainDir, knownChildKeys: ctx.knownChildKeys,
      daemonChildKeys: ctx.daemonChildKeys, bgPollMs: ctx.bgPollMs, bgGraceMs: ctx.bgGraceMs,
      activeBgPollMs: ctx.activeBgPollMs, probeBgShell: ctx.probeBgShell, isPidAlive: ctx.isPidAlive,
      attributeBgTaskChild: ctx.bgCtrl.attributeBgTaskChild, isBenignStderr, prevBeforePool,
      ignoreAgentWindow: !!ctx.ignoreAgentWindow, provider: ctx.run?.provider || null,
    }),
    settle: (prevOtherBusy) => {
      if (!entry?._destroyedSettled) {
        settleEntryOnDestroy({
          sessionId: sid, cwd: ctx.cwd, bgTasks: ctx.bgTasks,
          acpAgents: ctx.state.acpAgents, acpAgentDirs: ctx.state.acpAgentDirs,
          reportedAgentConvs: ctx.state.reportedAgentConvs,
          onBgChange: prevOtherBusy ? null : ctx.onBgChange,
        }, sid);
      }
    },
  });
}

function hydrateReusedPoolState(ctx) {
  const { poolEntry, state, bgCtrl } = ctx;
  if (!ctx.reused || !poolEntry) return;
  if (poolEntry.knownChildKeys?.size) ctx.knownChildKeys = new Set(poolEntry.knownChildKeys);
  if (poolEntry.daemonChildKeys?.size) ctx.daemonChildKeys = new Set(poolEntry.daemonChildKeys);
  if (poolEntry.knownToolIds) for (const tid of poolEntry.knownToolIds) state.knownToolIds.add(tid);
  if (poolEntry.subagentScanCursor) ctx.subagentScanCursor = poolEntry.subagentScanCursor;
  if (poolEntry.nudgedBgTasks) ctx.turnNudgedBgTasks = poolEntry.nudgedBgTasks;
  if (poolEntry.retiredTaskIds) ctx.retiredTaskIds = poolEntry.retiredTaskIds;
  if (poolEntry.bgTasks) {
    // 复用同一份 bgTasks Map 引用，避免轮次内 run.bgList 与 poolEntry.bgTasks 分裂导致停止/状态失步
    ctx.bgTasks = poolEntry.bgTasks;
    pruneExpiredBgTasks(`pool:${ctx.activeSessionId}`, ctx.bgTasks);
    clearAllBgExpiryTimers(`pool:${ctx.activeSessionId}`);
    for (const v of ctx.bgTasks.values()) armBgExpiryTimer(ctx.turnScope, ctx.bgTasks, v, bgCtrl.syncBg);
  } else {
    poolEntry.bgTasks = ctx.bgTasks;
  }
  if (poolEntry.acpAgents) state.acpAgents = poolEntry.acpAgents;
  if (poolEntry.acpAgentsByConv) state.acpAgentsByConv = poolEntry.acpAgentsByConv;
  if (poolEntry.acpAgentDirs) state.acpAgentDirs = poolEntry.acpAgentDirs;
  if (poolEntry.reportedAgentConvs) state.reportedAgentConvs = poolEntry.reportedAgentConvs;
  if (poolEntry.reportedFinishedTasks) state.reportedFinishedTasks = poolEntry.reportedFinishedTasks;
  if (poolEntry.replayMessageIds) state.replayMessageIds = poolEntry.replayMessageIds;
  state.reusedNoReplay = true;
  state.clearEntryUserMsgTail = () => { poolEntry._userMsgTail = ""; poolEntry._userMsgId = ""; };
  bgCtrl.syncBg();
  poolEntry.client.setHandlers(createTurnHandlers(ctx));
}

function buildTurnContext(opts) {
  const {
    bin, args = ["acp"], cwd, env, prompt, displayPrompt = null, images = [], media = [], sessionId = null,
    model = "", agentModel = null, agentEffort = null, ignoreAgentWindow = false, effort = "", permMode = "default",
    authType = "", apiKey = "", providerId = "", providerLogin = false, mcpServers = [], addDirs = [],
    extraEnv = null, extraModels = null, syncSettings = null, disallowedTools = [], allowedTools = [],
    systemPromptAppend = "", allowPromptPrependFallback = false, prepareInject = null,
    run, emit, askPermission, onBgChange, onBgWake = null,
    bgPollMs = ACP_BG_POLL_MS, bgGraceMs = ACP_BG_GRACE_MS, probeBgShell = acpBgShellActive,
    activeBgPollMs = 2000, inflightStallWarnMs = 15000, isPidAlive = isPidAliveFallback,
    brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain"),
    onSessionFileReady = null, timeoutMs = 0, idleTimeoutMs = 0, injectDrainTimeoutMs = 1500,
    modelRetryDelayMs = 1500, keepAlive = LIVE && process.env.CCAPP_ACP_KEEPALIVE !== "0",
  } = opts;

  const isPeer = Boolean(run?.peer);
  const effMcpServers = isPeer ? [] : mcpServers;
  const effAddDirs = isPeer ? [] : addDirs;
  const effKeepAlive = isPeer ? false : keepAlive;
  const isDefaultAgyArgs = Array.isArray(args) && args[0] === "acp";
  const hasDisallowed = Array.isArray(disallowedTools) && disallowedTools.length > 0;
  const hasAllowed = Array.isArray(allowedTools) && allowedTools.length > 0;
  const restrictedRun = !!(isPeer || run?.unattended || (run?.auto && run.auto !== "bg") || hasAllowed);
  const restrictMode = !!(restrictedRun || (hasDisallowed && disallowedTools.some((t) => {
    const g = acpToolGroups(t, "");
    return g.has("__write_edit__") || g.has("__exec__");
  })));
  const extraDirs = Array.isArray(effAddDirs) ? effAddDirs.filter((d) => typeof d === "string" && d.trim()) : [];
  const useSkipPermsFlag = isDefaultAgyArgs && !safeMode() && permMode === "bypassPermissions" && !restrictMode && !hasDisallowed && !restrictedRun;
  const effectiveArgs = buildEffectiveAgyArgs({ args, isDefaultAgyArgs, useSkipPermsFlag, extraDirs });
  const pKey = poolKey({ bin, args: effectiveArgs, cwd, authType, apiKey, env, extraEnv, extraModels, addDirs: extraDirs, mcpServers: effMcpServers, safeMode: safeMode(), systemPromptAppend });

  const ctx = {
    bin, args, cwd, env, prompt, displayPrompt, images, media, sessionId, model, agentModel, agentEffort,
    ignoreAgentWindow, effort, permMode, authType, apiKey, providerId, providerLogin, mcpServers: effMcpServers, addDirs: effAddDirs,
    extraEnv, extraModels, syncSettings, disallowedTools, allowedTools, systemPromptAppend,
    allowPromptPrependFallback, prepareInject, run, emit, askPermission, onBgChange, onBgWake,
    bgPollMs, bgGraceMs, probeBgShell, activeBgPollMs, inflightStallWarnMs, isPidAlive, brainDir,
    onSessionFileReady, timeoutMs, idleTimeoutMs, injectDrainTimeoutMs, modelRetryDelayMs, keepAlive: effKeepAlive,
    t0: Date.now(),
    turnScope: `turn:${run?.id || crypto.randomBytes(4).toString("hex")}`,
    isDefaultAgyArgs, hasDisallowed, hasAllowed, restrictedRun, restrictMode, extraDirs,
    serverModeOf: (m) => (restrictMode && (m === "bypassPermissions" || m === "acceptEdits" || m === "auto")) ? "default" : m,
    useSkipPermsFlag, effectiveArgs, skipPermsDowngraded: false, pKey,
    activeSessionId: sessionId || null,
    requestedSessionId: sessionId || null,
    sessionSwitched: false, usedLoad: false, cancelSent: false, pendingPermCount: 0, canKeep: false,
    bgTasks: new Map(), subagentScanCursor: { offset: 0, discovered: new Map() },
    turnNudgedBgTasks: new Set(), retiredTaskIds: new Set(), knownChildKeys: new Set(), daemonChildKeys: new Set(),
    switchEffort: agentEffort == null ? effort : agentEffort,
    effortApplied: null, modelApplied: null, activeModel: model || "antigravity",
    activePromptGroup: null, lastPromptGroup: null, handshakeAbortCtrl: new AbortController(),
    state: null, bgCtrl: null, lease: null, poolEntry: null, reused: false, client: null,
    sessModels: null, sessModes: null, sessConfig: null, promptCapabilities: null,
    canClose: false, canLogout: false, supportsSysPromptAppend: false, appliedSysAppend: "",
    turnFinalized: false, permSync: null, effectivePermMode: null, applyMode: null, onForceDowngrade: null, destroyClient: null,
    persistLatch: null, persistInterruptedTurn: null,
  };

  ctx.bgCtrl = createTurnBgController(ctx);
  ctx.state = {
    text: "", thinking: "", segText: "", segThinking: "", tools: new Map(), segments: [],
    knownToolIds: sessionId ? readKnownToolIds(cwd, sessionId) : new Set(),
    usage: null, ignoreAgentWindow: !!ignoreAgentWindow, promptSent: false, replaySeenAt: 0,
    permMode, cwd, brainDir, sessionId: sessionId || null, reportedFinishedTasks: new Map(),
    ...ctx.bgCtrl.createBgStateCallbacks(),
  };
  ctx.lease = createTurnLease({ defaultOriginRunId: String(env?.CCAPP_RUN_ID || run?.id || "") });
  ctx.poolEntry = (effKeepAlive && ctx.activeSessionId) ? ctx.lease.borrow(ctx.activeSessionId, pKey) : null;
  ctx.reused = ctx.lease.reused;
  ctx.client = ctx.lease.client;
  ctx.sessModels = ctx.poolEntry?.models || null;
  ctx.sessModes = ctx.poolEntry?.modes || null;
  ctx.sessConfig = ctx.poolEntry?.configOptions || null;
  ctx.promptCapabilities = ctx.poolEntry?.promptCapabilities || null;
  ctx.canClose = Boolean(ctx.poolEntry?.canClose);
  ctx.canLogout = Boolean(ctx.poolEntry?.canLogout);
  ctx.appliedSysAppend = typeof ctx.poolEntry?.systemPromptAppend === "string" ? ctx.poolEntry.systemPromptAppend : "";
  if (ctx.poolEntry?.permSync) {
    ctx.permSync = ctx.poolEntry.permSync;
    if (ctx.poolEntry.permSyncDirty) ctx.permSync.dirty = true;
  } else {
    ctx.permSync = createPermSync(ctx.poolEntry?.appliedPermMode ?? null, Boolean(ctx.poolEntry?.permSyncDirty));
    if (ctx.poolEntry) {
      ctx.poolEntry.permSync = ctx.permSync;
      ctx.poolEntry.appliedPermMode = ctx.permSync.appliedMode;
      ctx.poolEntry.permSyncDirty = ctx.permSync.dirty;
    }
  }
  ctx.effectivePermMode = ctx.permSync.appliedMode;
  ctx.destroyClient = ({ immediate = false } = {}) => {
    if (!ctx.handshakeAbortCtrl.signal.aborted) {
      try { ctx.handshakeAbortCtrl.abort(); } catch { /* 中止握手等待信号失败可忽略 */ }
    }
    ctx.lease.destroyNow({ sessionId: ctx.activeSessionId, immediate });
  };
  ctx.persistLatch = createTurnPersistLatch({
    cwd, prompt, displayPrompt, t0: ctx.t0, run, state: ctx.state, emit,
    getSessionId: () => ctx.activeSessionId,
    getFallbackModel: () => model || ctx.sessModels?.currentModelId || "antigravity",
  });
  ctx.persistInterruptedTurn = (reasonMsg) => ctx.persistLatch.persistInterrupted(reasonMsg);
  hydrateReusedPoolState(ctx);
  attachRunControls(ctx);
  return ctx;
}

/**
 * 执行一轮完整的 `agy acp` 对话回合（initialize → authenticate → session/new|resume|load → session/prompt）。
 * 在 LIVE 模式下（或显式 keepAlive: true），按 sessionId 复用常驻 `agy acp` 进程，避免每轮重启。
 */
export async function runAcpTurn(opts) {
  const ctx = buildTurnContext(opts);
  const { state, emit, run, bgCtrl } = ctx;

  try {
    if (!ctx.reused) {
      const hs = await coldStartAcpSession({
        bin: ctx.bin, args: ctx.args, cwd: ctx.cwd, env: ctx.env,
        requestedSessionId: ctx.requestedSessionId, model: ctx.model, permMode: ctx.permMode, getPermMode: () => ctx.permMode,
        authType: ctx.authType, apiKey: ctx.apiKey, mcpServers: ctx.mcpServers, extraDirs: ctx.extraDirs,
        extraEnv: ctx.extraEnv, extraModels: ctx.extraModels, syncSettings: ctx.syncSettings,
        systemPromptAppend: ctx.systemPromptAppend, isDefaultAgyArgs: ctx.isDefaultAgyArgs,
        restrictMode: ctx.restrictMode, hasDisallowed: ctx.hasDisallowed, restrictedRun: ctx.restrictedRun,
        isAborted: () => Boolean(run?.aborted), isSafeMode: safeMode,
        abortSignal: ctx.handshakeAbortCtrl.signal, makeHandlers: () => createTurnHandlers(ctx),
        onPermClamped: (clamped) => {
          ctx.permMode = clamped;
          state.permMode = clamped;
          if (run) run.permMode = clamped;
        },
        onClientCreated: ({ client: nextClient, useSkipPermsFlag: nextSkip, effectiveArgs: nextArgs, pKey: nextKey }) => {
          ctx.useSkipPermsFlag = nextSkip;
          ctx.effectiveArgs = nextArgs;
          ctx.pKey = nextKey;
          ctx.client = nextClient;
          const startTicks = procStart(nextClient.child?.pid) ?? nowTicks();
          ctx.lease.attachColdClient(nextClient, { startTicks, sessionId: ctx.activeSessionId });
          if (run) {
            run.child = nextClient.child;
            run.preSpawn = false;
            run.originRunId = ctx.lease.originRunId;
            run.childStart = ctx.lease.originStart;
          }
        },
        onAgentVersion: (version) => setLastInit({ version }),
        onSessionCreated: (sid) => { ctx.activeSessionId = sid; ctx.lease.updateSessionId(sid); },
        onSessionSwitched: (noteEv) => {
          if (run?.peer?.expectResume) {
            run.peerConversationReset = true;
            ctx.canKeep = false;
            ctx.destroyClient({ immediate: true });
            return;
          }
          emit(noteEv);
        },
        onTier: (tier) => { setLastInit({ tier: String(tier.name) }); noteAuthTier(tier); },
      });
      Object.assign(ctx, {
        activeSessionId: hs.activeSessionId, sessionSwitched: hs.sessionSwitched, usedLoad: hs.usedLoad,
        sessModels: hs.sessModels, sessModes: hs.sessModes, sessConfig: hs.sessConfig,
        activeModel: hs.activeModel, promptCapabilities: hs.promptCapabilities,
        canClose: hs.canClose, canLogout: hs.canLogout,
        supportsSysPromptAppend: hs.supportsSysPromptAppend, appliedSysAppend: hs.appliedSysAppend,
        useSkipPermsFlag: hs.useSkipPermsFlag, effectiveArgs: hs.effectiveArgs, pKey: hs.pKey,
      });
      if (hs.sessionSwitched && run?.peer?.expectResume) {
        run.peerConversationReset = true;
        ctx.canKeep = false;
        ctx.destroyClient({ immediate: true });
        return {
          ok: false, interrupted: false, promptSent: false, peerConversationReset: true, sessionId: hs.activeSessionId,
          switchedFrom: ctx.requestedSessionId, resultText: "", thinking: "", usage: null, toolCount: 0,
          durationMs: Date.now() - ctx.t0, error: "peer_conversation_reset",
        };
      }
    }

    state.sessionId = ctx.activeSessionId;
    if (run) run.sessionId = ctx.activeSessionId;
    ctx.lease.bindSessionAgents(ctx.activeSessionId, state);

    const syncLivePerm = () => {
      const livePerm = safeModePerm(ctx.permMode);
      if (livePerm !== ctx.permMode) {
        ctx.permMode = livePerm;
        state.permMode = livePerm;
        if (run) run.permMode = livePerm;
      }
      return livePerm;
    };
    syncLivePerm();

    const modelSel = validateAcpModelSelection({
      model: ctx.model, agentModel: ctx.agentModel, reused: ctx.reused,
      poolModel: ctx.poolEntry?.model ?? null, sessModels: ctx.sessModels, sessConfig: ctx.sessConfig,
    });
    ctx.activeModel = modelSel.activeModel;
    const capsNow = buildCapabilities();
    emit({
      type: "init",
      sessionId: ctx.activeSessionId,
      ...(ctx.sessionSwitched && ctx.requestedSessionId ? { switchedFrom: ctx.requestedSessionId } : {}),
      model: ctx.activeModel, permissionMode: ctx.permMode,
      tools: capsNow.tools, slashCommands: capsNow.slashCommands, skills: capsNow.skills,
      agents: capsNow.agents, plugins: capsNow.plugins, mcpServers: capsNow.mcpServers,
      version: capsNow.version, tier: capsNow.tier, protocol: "acp",
    });

    const negotiated = await negotiateAcpSessionConfig({
      client: ctx.client, sessionId: ctx.activeSessionId, reused: ctx.reused,
      poolModel: ctx.poolEntry?.model ?? null, poolEffort: ctx.poolEntry?.effort ?? null,
      model: ctx.model, switchModel: modelSel.switchModel, modelSwitchNeeded: modelSel.modelSwitchNeeded,
      coldNoModels: modelSel.coldNoModels, switchEffort: ctx.switchEffort,
      wantServerMode: ctx.serverModeOf(syncLivePerm()),
      getWantServerMode: () => ctx.serverModeOf(syncLivePerm()),
      effectivePermMode: ctx.effectivePermMode,
      permSyncDirty: Boolean(ctx.permSync.dirty || ctx.poolEntry?.permSyncDirty),
      waitPendingPermSync: () => waitPermSync(ctx.permSync),
      getEffectivePermMode: () => ctx.permSync.appliedMode,
      isPermSyncDirty: () => Boolean(ctx.permSync.dirty || ctx.poolEntry?.permSyncDirty),
      restrictMode: ctx.restrictMode,
      isSafeMode: safeMode,
      sessConfig: ctx.sessConfig, usedLoad: ctx.usedLoad, modelRetryDelayMs: ctx.modelRetryDelayMs,
      isAborted: () => Boolean(run?.aborted), applyMode: ctx.applyMode,
      getReplaySeenAt: () => state.replaySeenAt, emitNote: (noteEv) => emit(noteEv),
      onModelMissingFail: () => { ctx.canKeep = false; ctx.destroyClient(); },
      onRestrictModeFail: () => { ctx.canKeep = false; ctx.destroyClient(); },
    });
    ctx.sessConfig = negotiated.sessConfig;
    ctx.modelApplied = negotiated.modelApplied;
    ctx.effortApplied = negotiated.effortApplied;

    if (run?.aborted) throw new Error("aborted");

    const isCompactCmd = !run?.peer && /^\/compact(?:\s|$)/i.test(String(ctx.prompt || "").trim());
    const isBgWake = run?.auto === "bg";
    const preCompactCtx = resolvePreCompactContext({ isCompactCmd, activeSessionId: ctx.activeSessionId, poolEntry: ctx.poolEntry, run });
    emit(isCompactCmd ? { type: "compacting" } : { type: "phase", phase: "wait" });

    state.isCompact = isCompactCmd;
    state.promptSent = true;
    state.sawCompacted = false;
    state.text = ""; state.thinking = ""; state.segText = ""; state.segThinking = ""; state.tools.clear(); state.segments = [];
    if (ctx.activeSessionId && !isCompactCmd && !isBgWake) {
      const userTs = new Date(Math.max(Date.now(), (run?.startedAt || 0) + 1)).toISOString();
      state.persistedUserUuid = persistAcpUserTurn({
        cwd: ctx.cwd, sessionId: ctx.activeSessionId,
        userText: ctx.displayPrompt != null ? ctx.displayPrompt : ctx.prompt, timestamp: userTs,
      });
      try { ctx.onSessionFileReady?.(ctx.activeSessionId); } catch { /* 回调通知异常不影响对话继续 */ }
    }

    const promptTimeoutCfg = bgCtrl.buildPromptTimeoutCfg();
    bgCtrl.snapshotBaseChildren();
    bgCtrl.startActiveBgWatch();

    const sendCancelOnce = () => {
      if (ctx.cancelSent || !ctx.activeSessionId || !ctx.client || ctx.client.closed) return;
      ctx.cancelSent = true;
      try { ctx.client.notify("session/cancel", { sessionId: ctx.activeSessionId }); } catch { /* 通知 session/cancel 失败可忽略 */ }
    };
    const promptGroup = createAcpPromptGroup({
      client: ctx.client, sessionId: ctx.activeSessionId, promptCaps: ctx.promptCapabilities,
      promptTimeoutCfg, injectDrainTimeoutMs: ctx.injectDrainTimeoutMs, sendCancelOnce,
      canAcceptInject: () => Boolean(
        state.promptSent && ctx.activeSessionId && ctx.client && !ctx.client.closed
        && !run?.aborted && !state.isCompact && ctx.pendingPermCount === 0 && !(run?.perms?.size > 0)
        && !(safeMode() && (ctx.permSync?.dirty || ctx.permSync?.inFlight)),
      ),
      onClose: () => { if (run) run.inject = null; },
      onStragglers: () => { ctx.lease.disallowKeep(); if (ctx.poolEntry) markAcpEntryForceClose(ctx.poolEntry); },
    });
    ctx.activePromptGroup = promptGroup;
    ctx.lastPromptGroup = promptGroup;
    if (run) {
      run.inject = (item) => promptGroup.tryInject({
        item, prepareInject: ctx.prepareInject,
        onAccepted: (prep) => {
          state.segText = ""; state.segThinking = "";
          ensureTurnSegments(state).push({ type: "user_inject", text: prep.displayText, uuid: crypto.randomUUID(), timestamp: new Date().toISOString() });
          emit({ type: "inject", text: prep.displayText, ...(item?.cid ? { cid: item.cid } : {}) });
        },
      });
    }

    const sysAppendText = typeof ctx.systemPromptAppend === "string" ? ctx.systemPromptAppend : "";
    const needSysPrepend = Boolean(ctx.allowPromptPrependFallback && sysAppendText && (!ctx.reused ? !ctx.supportsSysPromptAppend : ctx.appliedSysAppend !== sysAppendText));
    snapshotAcpTurnBaseline(ctx);
    promptGroup.enqueue({ text: needSysPrepend ? `${sysAppendText}\n\n${ctx.prompt}` : ctx.prompt, images: ctx.images, media: ctx.media, cid: null });

    let promptRes;
    try {
      promptRes = await promptGroup.waitAll();
    } finally {
      ctx.activePromptGroup = null;
      const outcomes = promptGroup.getOutcomesObject();
      if (run && outcomes) run.injectOutcomes = outcomes;
    }
    bgCtrl.clearActiveBgWatch();

    const { stopReason, compactConfirmed, compactEstimated } = reconcilePostTurnUsageAndCompact(ctx, { promptRes, isCompactCmd, preCompactCtx });
    const turnCancelled = stopReason === "cancelled" || stopReason === "canceled" || !!run?.aborted;
    let residualChildren = 0;
    if (turnCancelled || run?.userStopped) {
      residualChildren = killAcpTurnChildren(ctx, "SIGKILL");
      if (run?.userStopped && ctx.bgTasks?.size) ctx.bgCtrl.dropActiveBg?.();
    }
    settleUnfinishedTurnTools(state, emit, turnCancelled);
    const durationMs = Date.now() - ctx.t0;
    ctx.persistLatch.persistCompleted({ activeModel: ctx.activeModel, turnCancelled, durationMs, isCompactCmd, isBgWake, compactConfirmed, compactEstimated, preCompactCtx });

    emit({
      type: "result", sessionId: ctx.activeSessionId, resultText: state.text,
      stopReason, durationMs, costUsd: 0, ...(state.usage ? { usage: state.usage } : {}),
    });

    const executorModelNotFound = !state.tools.size
      && /failed to construct executor:\s*unknown model key\b[\s\S]*model not found/i.test(String(state.text || "").trim());
    if (executorModelNotFound) log(`[agy-acp] 检测到模型执行器构造失败（${(ctx.activeSessionId || "-").slice(0, 8)}），本轮进程不入池`);
    ctx.canKeep = ctx.keepAlive && !executorModelNotFound && !residualChildren && !ctx.client.closed && !!ctx.activeSessionId
      && !ctx.skipPermsDowngraded && !ctx.poolEntry?.forceCloseOnRelease && !ctx.poolEntry?.evictWhenQuiet && !ctx.poolEntry?.evicted && !isAcpClientMarkedForEvict(ctx.client);
    ctx.lease.markKeepEligible(ctx.canKeep);

    const outcomesOk = ctx.lastPromptGroup?.getOutcomesObject();
    return {
      ok: true, interrupted: Boolean(turnCancelled && !run?.aborted), promptSent: Boolean(state.promptSent), sessionId: ctx.activeSessionId, sessionSwitched: ctx.sessionSwitched,
      model: ctx.activeModel, toolCount: state.tools.size, resultText: state.text,
      stopReason, durationMs, usage: state.usage, reused: ctx.reused,
      sawCompacted: !!state.sawCompacted, subagentConvIds: bgCtrl.collectSubagentConvs(),
      ...(outcomesOk ? { injectOutcomes: outcomesOk } : {}),
    };
  } catch (err) {
    const msg = String(err?.message || err);
    const detail = ctx.client?.stderr ? `\n${ctx.client.stderr.slice(-800)}` : "";
    if (ctx.providerLogin && isVerificationRequiredText(`${msg}\n${ctx.client?.stderr || ""}`)) {
      noteVerificationRequired(`${msg}\n${ctx.client?.stderr || ""}`);
    }
    const timedOut = !!(run?.timedOut || err?.code === "ETIMEDOUT" || (ctx.timeoutMs > 0 && /timeout|timed out/i.test(msg)));
    if (timedOut && run) run.timedOut = true;
    if (!ctx.cancelSent && ctx.activeSessionId && state.promptSent && ctx.client && !ctx.client.closed && !run?.aborted) {
      ctx.cancelSent = true;
      try { ctx.client.notify("session/cancel", { sessionId: ctx.activeSessionId }); } catch { /* 异常中断补发 cancel 失败可忽略 */ }
    }
    ctx.persistInterruptedTurn(msg);
    if (!run?.aborted) {
      log(`[agy-acp] 回合异常中断 (${(ctx.activeSessionId || "-").slice(0, 8)}, ${Math.round((Date.now() - ctx.t0) / 1000)}s): ${msg}`);
      emit({ type: "error", message: tz("Antigravity CLI 执行出错：{msg}", { msg }) + detail });
    }
    const outcomesErr = ctx.lastPromptGroup?.getOutcomesObject();
    return {
      ok: false, failed: !run?.aborted, timedOut, promptSent: Boolean(state.promptSent), sessionId: ctx.activeSessionId,
      sessionSwitched: ctx.sessionSwitched,
      model: ctx.activeModel || ctx.model || ctx.sessModels?.currentModelId || "antigravity",
      toolCount: state.tools.size, resultText: state.text, usage: state.usage,
      error: msg, durationMs: Date.now() - ctx.t0, sawCompacted: !!state.sawCompacted,
      subagentConvIds: bgCtrl.collectSubagentConvs(),
      ...(outcomesErr ? { injectOutcomes: outcomesErr } : {}),
    };
  } finally {
    finalizeTurn(ctx);
  }
}
