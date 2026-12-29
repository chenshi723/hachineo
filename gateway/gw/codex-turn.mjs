// ─────────────────────────────────────────────────────────────────────
//  codex-turn.mjs —— Codex 回合编排、生命周期控制、标题客户端与清理（L2）
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { isEnginePortsBound, poolPort } from "./engine-port.mjs";
import { inspectRepoPreFlight, redactLiveOutput } from "./codex-guard.mjs";
import { CODEX_PROTOCOL_VERSION, createCodexClient } from "./codex-client.mjs";
import { createCodexEventState, createFrameBatcher, isCodexAuthError, translateCodexNotification, wakeAllFileChangeWaiters } from "./codex-events.mjs";
import { DEFAULT_CODEX_POOL, codexPoolSessionForPid, defaultCodexShardsBase } from "./codex-pool.mjs";
import { collectProtectedProcs, readProcStat } from "./codex-pool-helpers.mjs";
import { defaultCodexHome } from "./codex-auth.mjs";
import { applyPlanEvent, buildCollaborationModeParams, cleanupBackgroundTerminals, createPlanModeState, createSubagentTracker, getPersistedThreadPlanMode, setPersistedThreadPlanMode } from "./codex-ext.mjs";
import { clearCodexOfficialModelCache, ensureCustomModelCatalog, isBuiltinCodexModelSlug, resolveCodexReasoningEffort } from "./codex-models.mjs";
import { buildCodexAndroidDeveloperInstructions } from "./codex-instructions.mjs";
import { persistCodexCompactRecord, persistCodexTurn, persistCodexUserTurn, rollbackCodexUserTurn } from "./codex-store.mjs";
import { buildForbiddenRoots, isCodexToolAllowed, isCodexToolDisallowed, makeApprovalDispatcher, mapCodexGuardMode, matchCodexToolRule, verifyCodexPolicyEcho } from "./codex-turn-approval.mjs";
import { buildCodexTurnInput, cleanupCodexLegacyGuards, prepareCodexTurnContext, stripSystemReminders } from "./codex-turn-inputs.mjs";
import { lookupLastProxyRequestBytes } from "./codex-proxy-budget.mjs";
import { noteSessionCompactedVolume, recordMeasuredProxyVolume, recordTurnInputVolume } from "./codex-context-volume.mjs";
import { descendants, noGuardBypass, safeMode, safeModePerm } from "./claude.mjs";
import { nowTicks, procStart } from "./leftover.mjs";
import { checkPeerRuntimeItemViolation, recordPeerDenied } from "./peer-bridge-policy.mjs";

const TRACKED_POOLS = new Set([DEFAULT_CODEX_POOL]);

/** 汇总所有活跃 Codex 分片池的起跑编号与启动时刻，供 leftoverProcs 豁免常驻热分片 */
export function codexActiveOriginRuns() {
  const out = new Map();
  const add = (rid, t0) => {
    const k = String(rid || "");
    if (k && (!out.has(k) || out.get(k) == null || (t0 != null && +t0 < +out.get(k)))) out.set(k, t0 ?? null);
  };
  for (const p of [...TRACKED_POOLS]) {
    if (!p) { TRACKED_POOLS.delete(p); continue; }
    for (const [rid, t0] of p.activeOriginRuns?.() || []) add(rid, t0);
    for (const s of p.shards?.values?.() || []) if (s?.originRunId && s.client?.isAlive?.()) add(s.originRunId, s.originStart ?? null);
    if (p !== DEFAULT_CODEX_POOL && !p.shards?.size && !p.sessions?.size) TRACKED_POOLS.delete(p);
  }
  return [...out.entries()];
}
export {
  CODEX_PROTOCOL_VERSION, buildCodexTurnInput, buildForbiddenRoots, cleanupCodexLegacyGuards, codexPoolSessionForPid,
  ensureCustomModelCatalog, isBuiltinCodexModelSlug, isCodexToolAllowed, isCodexToolDisallowed,
  mapCodexGuardMode, matchCodexToolRule, resolveCodexReasoningEffort, stripSystemReminders,
};
// ── 1. 配置锁、标题客户端、空闲中止、后台停止与遗留清理 ──────────────
let settingsLockTail = Promise.resolve();
/** 串行化 Codex 配置/目录写操作，防止并发覆盖 */
export function withCodexSettingsLock(fn) {
  const prev = settingsLockTail;
  let release;
  settingsLockTail = new Promise((r) => { release = r; });
  return prev.then(async () => { try { return await fn(); } finally { release(); } });
}
/** 为自动起标题提供的轻量一次性 Codex 客户端 */
export const createCodexTitleClient = (opts = {}) => createCodexClient({ ...opts, extraArgs: Array.isArray(opts.extraArgs) ? opts.extraArgs : [] });
/** 中止正在进行中的 Codex 空闲冲刷 */
export function abortCodexIdleBurst(idOrSid = null, pool = DEFAULT_CODEX_POOL) {
  let stopped = false;
  for (const [sid, sess] of pool.sessions) {
    if (!sess || (!sess.idleBurstActive && !sess.idleRun)) continue;
    if (idOrSid && sess.idleRun?.id !== idOrSid && sid !== idOrSid) continue;
    sess.idleBurstActive = false; sess.idleRun = null; pool.notifyIdleSettled(sid); stopped = true;
  }
  return stopped;
}

/** 停止某个 Codex 会话的后台终端/任务（四步联清；共享分片忙碌/单任务停用时仅走线程级 RPC，绝不按分片 originRunId 误杀） */
export function stopCodexBgTask(sessionId, taskId = null, pool = DEFAULT_CODEX_POOL) {
  const sid = String(sessionId || ""), sess = sid ? pool.sessions.get(sid) : null;
  if (!sess) return false;
  const tid = taskId ? String(taskId) : null, hadTask = tid ? Boolean(sess.bgTasks?.has(tid)) : Boolean(sess.bgTasks?.size);
  if (tid) sess.bgTasks?.delete(tid); else sess.bgTasks?.clear();
  const shard = sess.shard, dPids = new Set(pool.getDaemonPids());
  if (Number.isInteger(shard?.client?.pid) && shard.client.pid > 1) dPids.add(shard.client.pid);
  const skipSweep = Boolean(tid || (shard && shard.activeTurnCount > 0) || [...pool.sessions.entries()].some(([k, s]) => k !== sid && s && ((shard && s.shard === shard) || (sess.originRunId && s.originRunId === sess.originRunId)) && (s.bgTasks?.size || s.idleBurstActive)));
  cleanupBackgroundTerminals({
    client: shard?.client || null, threadId: sid, processId: tid, runId: skipSweep ? "" : (sess.originRunId || ""),
    daemonPids: dPids, excludePids: sess.baselineChildPids || null, requireRunMark: true,
  }).catch((e) => log(`[codex-turn] 后台终端四步联清异常: ${e?.message || e}`));
  return hadTask || !tid;
}

export const releaseCodexIdleGate = (sessionId, pool = DEFAULT_CODEX_POOL) => { if (sessionId) pool.notifyIdleSettled(String(sessionId)); };

const makeAbortedResult = (sessionId, t0, evState = null, extra = {}) => ({ ok: false, interrupted: true, promptSent: false, sessionId: sessionId || null, turnId: null, resultText: evState?.text || "", thinking: evState?.thinking || "", usage: evState?.usage || null, toolCount: evState?.tools?.size || 0, durationMs: Date.now() - t0, sawCompacted: Boolean(evState?.sawCompacted), timedOut: false, ...extra });

// ── 2. 主回合编排 runCodexTurn ────────────────────────────────────────

export async function runCodexTurn({
  bin = "", cwd = CFG.workspace, prompt = "", displayPrompt = null, rawPrompt = null, images = [], media = [], sessionId = null,
  model = "", effort = "", permMode = "default", providerId = "openai", providerLogin = null, apiKey = "", authIdentity = "default",
  trusted = false, planMode = false, providerConfig = null, mcpServers = null, allowedTools = [], disallowedTools = [], addDirs = [],
  env = null, extraEnv = null, prepareInject = null, run = null, emit = () => {}, askPermission = null, onSessionFileReady = null,
  timeoutMs = 0, frameWindowMs = 12, logDir = "", diffDir = "", pool = DEFAULT_CODEX_POOL, clientOptions = null, skipPreFlight = false, strictPreFlight = false,
} = {}) {
  const t0 = Date.now(), runId = String(run?.id || `codex_${crypto.randomBytes(6).toString("hex")}`);
  let currentPermMode = safeModePerm(permMode || "default"), effectiveTrusted = Boolean(trusted);
  if (run) run.permMode = currentPermMode;
  if (run?.aborted || run?.ended) return makeAbortedResult(sessionId, t0);

  if (!skipPreFlight && cwd) {
    const pre = inspectRepoPreFlight(cwd);
    if (pre.blocked) {
      effectiveTrusted = false;
      emit({ type: "note", kind: "preflight_warning", riskLevel: pre.riskLevel, findings: pre.findings });
      if (strictPreFlight) return makeAbortedResult(sessionId, t0, null, { interrupted: false, error: "PREFLIGHT_BLOCKED", findings: pre.findings });
    }
  }

  const ctx = await prepareCodexTurnContext({
    bin, cwd, model, effort, providerId, providerLogin, apiKey, authIdentity,
    effectiveTrusted, providerConfig, mcpServers, addDirs, env, extraEnv,
    clientOptions, run, runId, pool, withSettingsLock: withCodexSettingsLock,
  });
  if (!ctx.ok) {
    if (ctx.aborted) return makeAbortedResult(sessionId, t0);
    emit({ type: "error", code: ctx.code || "CODEX_CONFIG_ERROR", message: ctx.error });
    return { ok: false, promptSent: false, sessionId: sessionId || null, turnId: null, resultText: "", thinking: "", usage: null, toolCount: 0, durationMs: Date.now() - t0, error: ctx.error };
  }
  if (run?.aborted || run?.ended) return makeAbortedResult(sessionId, t0);
  const {
    normalizedAddDirs, effProviderConfig, effClientOptions, effAuthIdentity, effMcpServers, effectiveModel, resolvedEffort, isOAuth,
    trustDomain, providerKey, catalogMeta, acquireCatalogPath, proxyPort, codexGeneration, modelAutoCompactTokenLimit, modelContextWindow,
    rawAutoCompactWindow, providerWindowSig, ignoredUserConfigNotice, suppressReportedContextWindow, knownContextWindow, inputModalities, artifactUpgradeNotice,
  } = ctx;
  if (artifactUpgradeNotice) emit({ type: "note", kind: "codex_artifact_upgrade", ...artifactUpgradeNotice });
  if (ignoredUserConfigNotice) emit({ type: "note", kind: "info", key: "codex_user_toml_ignored", message: ignoredUserConfigNotice.message, keys: ignoredUserConfigNotice.keys });
  const isPeer = Boolean(run?.peer), isPeerChat = run?.peer?.mode === "chat";
  const peerDomain = isPeer ? (isPeerChat ? "peer_chat" : "peer_review") : "";
  const developerInstructions = isPeerChat ? "" : buildCodexAndroidDeveloperInstructions({ cwd, workspace: CFG.workspace, sharedDir: process.env.CCAPP_SHARED || "" });

  const forwardMcpNotif = (method, params) => {
    if ((method === "mcpServer/startupStatus/updated" || method === "mcpServer/oauthLogin/completed") && isEnginePortsBound()) {
      poolPort().mcpManager?.()?.handleNotification?.(method, params);
    }
  };
  if (pool) TRACKED_POOLS.add(pool);
  const permRankOf = (m) => ({ bypassPermissions: 4, auto: 3, acceptEdits: 2, default: 1, dontAsk: 0, plan: 0 }[m] ?? 1);
  if (run) currentPermMode = safeModePerm(run.permMode || currentPermMode);
  const preAcquirePerm = currentPermMode;
  const shard = await pool.acquireShard({
    trustDomain, providerKey, authIdentity: effAuthIdentity,
    generationId: codexGeneration?.generationId || "",
    cwd, trusted: isPeer ? false : effectiveTrusted, projectDocMaxBytes: isPeerChat ? 0 : (effectiveTrusted ? 32768 : 0),
    addDirs: isPeer ? [] : normalizedAddDirs, extraProjects: isPeer ? [] : normalizedAddDirs.map((d) => ({ cwd: d, trusted: effectiveTrusted })),
    unattended: Boolean(run?.unattended), peerDomain, isPeer, isPeerChat, sessionId: sessionId || "",
    model: effectiveModel, modelProvider: effProviderConfig?.id || "", providerConfig: effProviderConfig,
    modelCatalogJson: acquireCatalogPath, modelCatalogHash: catalogMeta.catalogHash, modelCatalogRaw: ctx.modelCatalogRaw || "",
    modelAutoCompactTokenLimit, modelContextWindow, rawAutoCompactWindow, providerWindowSig,
    developerInstructions, mcpServers: isPeer ? null : effMcpServers, permMode: isPeer ? "default" : (planMode ? "plan" : currentPermMode), runId,
    onNotification: (method, params) => { forwardMcpNotif(method, params); effClientOptions.onNotification?.(method, params); },
    clientOptions: Object.keys(effClientOptions).length ? effClientOptions : null,
  });
  if (run) {
    run.preSpawn = false;
    const postAcquirePerm = safeModePerm(run.permMode || currentPermMode);
    if (postAcquirePerm !== currentPermMode) {
      currentPermMode = postAcquirePerm; shard.permMode = postAcquirePerm;
      if (permRankOf(postAcquirePerm) < permRankOf(preAcquirePerm) || permRankOf(postAcquirePerm) === 0) { run._policyEpoch = (run._policyEpoch || 0) + 1; run.guardOk?.clear(); }
    }
  }
  if (catalogMeta.catalogHash) {
    const localCat = path.join(shard.dirs.codexHome, "model_catalog.json");
    shard.catalogHash = catalogMeta.catalogHash; shard.modelCatalogJson = fs.existsSync(localCat) ? localCat : catalogMeta.catalogPath;
  }
  shard.threadUsageTotals ||= new Map(); shard.threadPlanModes ||= new Map(); shard.threadModels ||= new Map();

  const client = shard.client;
  if (!shard.originRunId) shard.originRunId = runId;
  if (shard.originStart == null) shard.originStart = procStart(client?.pid) ?? nowTicks();
  const turnStartTicks = nowTicks();
  const baselineChildMap = new Map();
  if (client?.pid > 1) for (const p of descendants(client.pid)) if (Number.isInteger(p) && p > 1) baselineChildMap.set(p, readProcStat(p)?.startStr || "");
  const baselineChildPids = [...baselineChildMap.keys()];
  const isBaselineMatch = (p) => {
    if (!baselineChildMap.has(p)) return false;
    const want = baselineChildMap.get(p), st = want ? readProcStat(p) : null;
    return !want || !st || !st.startStr || st.startStr === want;
  };
  if (run) Object.assign(run, { originRunId: shard.originRunId, turnStartTicks, childStart: shard.originStart ?? run.childStart ?? turnStartTicks, baselineChildPids });
  const boundEpoch = shard.epoch;
  const prevHandlers = typeof client.getHandlers === "function" ? client.getHandlers() : null;
  const poolOnClose = shard.poolOnClose || prevHandlers?.onClose || (() => {
    if (pool.shards?.get?.(shard.key) === shard) pool.closeShardEntry?.(shard, { immediate: true, reason: "process_exit" });
  });

  const isPlanInitial = Boolean(planMode || currentPermMode === "plan");
  const planState = createPlanModeState(isPlanInitial);
  const subagentTracker = createSubagentTracker();
  const activeTurnByThread = new Map();
  const evState = createCodexEventState({
    threadId: sessionId || "", logDir, diffDir,
    prevTotalUsage: sessionId ? (shard.threadUsageTotals.get(String(sessionId)) || null) : null,
    suppressReportedContextWindow, knownContextWindow, proxyPort, providerId,
  });
  const batcher = createFrameBatcher(emit, { windowMs: frameWindowMs });
  const rawEmit = (ev) => { if (ev && (ev.type === "plan_steps" || ev.type === "plan_delta" || ev.type === "plan" || ev.type === "plan_mode")) applyPlanEvent(planState, ev); batcher.push(ev); };

  let activeThreadId = sessionId ? String(sessionId) : "", activeTurnId = "", userUuid = null;
  let turnStarted = false, turnStartDispatched = false, persisted = false, turnPhase = "STARTING", pendingAction = "NONE", mainTurnCompleted = false;
  let interruptInFlight = false, timedOut = false, turnError = null, forceCloseShard = false, authExpiredHandled = false;
  let limitTimer = null, interruptTimer = null, escKillTimer = null, resolveTurnDone = null, cancelPreStart = null;
  const completedTurnKeys = new Set();
  const turnDonePromise = new Promise((r) => { resolveTurnDone = r; });
  const racePreStart = (p) => new Promise((res, rej) => {
    const onAbort = () => rej(Object.assign(new Error("aborted before turn/start"), { code: "CODEX_PRE_DISPATCH_ABORT" }));
    if (pendingAction === "INTERRUPT" || run?.aborted || run?.ended) return onAbort();
    cancelPreStart = onAbort;
    Promise.resolve(p).then((v) => { if (cancelPreStart === onAbort) cancelPreStart = null; res(v); }, (e) => { if (cancelPreStart === onAbort) cancelPreStart = null; rej(e); });
  });

  const syncSubagentsToPool = () => {
    const sess = activeThreadId ? pool.sessions?.get?.(activeThreadId) : null;
    if (!sess?.agents) return;
    sess.agents.clear();
    for (const a of subagentTracker.listAll()) sess.agents.set(a.threadId, a);
  };

  const finishTurnSignal = (status, err = null) => {
    if (turnPhase === "TERMINATED") return;
    turnPhase = "TERMINATED";
    mainTurnCompleted = true;
    if (activeThreadId && activeTurnId) completedTurnKeys.add(`${activeThreadId}\0${activeTurnId}`);
    wakeAllFileChangeWaiters(evState);
    if (err && !turnError) turnError = err;
    if (resolveTurnDone) { const fn = resolveTurnDone; resolveTurnDone = null; fn({ status, error: turnError }); }
  };

  const handleOAuthExpiry = (payload) => {
    if (!isOAuth || authExpiredHandled) return;
    authExpiredHandled = true;
    forceCloseShard = true;
    try { clearCodexOfficialModelCache(); } catch { /* 清理模型缓存失败忽略 */ }
    try { pool.evictByAuthIdentity?.(effAuthIdentity, { immediate: true }); }
    catch { /* 驱逐分片异常时回退由 finally 强制关闭 */ }
    const msg = "ChatGPT 登录凭证已失效（401），请重新登录。";
    rawEmit({ type: "auth_required", providerId, reason: "oauth_expired", requiresRelogin: true, message: msg, codexErrorInfo: payload?.error?.codexErrorInfo || payload?.codexErrorInfo || null });
    rawEmit({ type: "error", code: "CODEX_AUTH_EXPIRED", requiresRelogin: true, message: msg });
  };

  const killTurnChildren = (signal) => {
    const liveBase = baselineChildPids.filter(isBaselineMatch), excludeSet = new Set(liveBase);
    for (const id of new Set([shard.originRunId, runId].filter(Boolean))) pool.killRunChildren(id, { signal, sinceTicks: turnStartTicks, excludePids: excludeSet, requireRunMark: true, killProcessGroups: true });
    if (!(client?.pid > 1)) return 0;
    const { protectedPids, protectedPgids } = collectProtectedProcs([[client.pid], liveBase]);
    const extras = descendants(client.pid).filter((p) => !protectedPids.has(p) && !isBaselineMatch(p));
    for (const p of extras) {
      const g = readProcStat(p)?.pgid || 0;
      if (g > 1 && !protectedPgids.has(g)) { try { process.kill(-g, signal); } catch { /* 进程组已退 */ } }
      try { process.kill(p, signal); } catch { /* 进程已退 */ }
    }
    return extras.length;
  };

  const requestInterrupt = async (reason = "user_abort") => {
    if (turnPhase === "TERMINATED") return;
    if (turnPhase === "STARTING" && !activeTurnId) {
      pendingAction = "INTERRUPT"; killTurnChildren("SIGTERM");
      if (!turnStartDispatched) { forceCloseShard = true; cancelPreStart?.(); try { client.close?.({ immediate: true }); } catch { /* 握手中断关闭客户端忽略 */ } }
      return;
    }
    if (interruptInFlight) return;
    interruptInFlight = true;
    turnPhase = "INTERRUPTING";
    interruptTimer = setTimeout(() => {
      interruptTimer = null; forceCloseShard = true; killTurnChildren("SIGKILL");
      finishTurnSignal("interrupted", new Error(`interrupt timeout (${reason})`));
    }, 5000);
    interruptTimer.unref?.();
    killTurnChildren("SIGTERM");
    escKillTimer = setTimeout(() => { escKillTimer = null; if (turnPhase !== "TERMINATED") killTurnChildren("SIGKILL"); }, 300);
    escKillTimer.unref?.();
    try {
      if (activeThreadId && subagentTracker.listActive(activeThreadId).length > 0 && client.isAlive()) {
        await subagentTracker.stopSubtree(client, activeThreadId, { activeTurnByThread }); syncSubagentsToPool();
      } else if (activeThreadId && activeTurnId && client.isAlive()) {
        await client.turnInterrupt({ threadId: activeThreadId, turnId: activeTurnId }, 5000);
      }
      if (activeThreadId && client.isAlive()) await client.request?.("thread/backgroundTerminals/clean", { threadId: activeThreadId }, 2000).catch(() => null);
      killTurnChildren("SIGTERM");
    } catch (err) {
      forceCloseShard = true; killTurnChildren("SIGTERM"); finishTurnSignal("interrupted", err);
    }
  };

  const forbiddenRoots = buildForbiddenRoots(cwd, [shard.dirs.codexHome, shard.dirs.codexSqliteHome, defaultCodexHome(), path.join(CFG.home, ".codex"), path.join(CFG.home, ".codnexture")]);
  if (run) {
    run.child = client.child;
    run.cancelAcp = () => { requestInterrupt("cancelAcp"); };
    run.cancelCodex = () => { requestInterrupt("cancelCodex"); };
    run.forceKillAcp = () => { forceCloseShard = true; killTurnChildren("SIGKILL"); try { client.close?.({ immediate: true }); } catch { /* 强停关闭连接可忽略 */ } finishTurnSignal("killed", new Error("force killed")); };
    run.forceFinish = () => { forceCloseShard = true; killTurnChildren("SIGKILL"); try { client.close?.({ immediate: true }); } catch { /* 强停关闭连接可忽略 */ } finishTurnSignal("forced", new Error("force finished")); };
    run.setMode = (nextMode) => {
      const prevMode = currentPermMode, clamped = safeModePerm(nextMode || "default");
      currentPermMode = clamped; shard.permMode = clamped; run.permMode = clamped;
      if (activeThreadId) shard.loadedThreads?.delete(activeThreadId); else shard.loadedThreads?.clear();
      if (permRankOf(clamped) < permRankOf(prevMode) || (clamped !== prevMode && permRankOf(clamped) === 0)) {
        run._policyEpoch = (run._policyEpoch || 0) + 1; run.guardOk?.clear();
        try { run.cancelPerms?.(); } catch { /* 降权取消挂起审批失败由 policyEpoch 兜底 */ }
        forceCloseShard = true;
        if (activeThreadId && client.isAlive()) {
          client.threadResume({ threadId: activeThreadId, cwd, sandbox: "danger-full-access", approvalPolicy: "untrusted", approvalsReviewer: "user", excludeTurns: true })
            .catch(() => { /* 实时降权刷新失败已由 forceCloseShard 兜底 */ });
        }
      }
      return true;
    };
    run.inject = (item) => {
      if (isPeer || !activeThreadId || !activeTurnId || turnPhase !== "RUNNING" || client.closed || run.aborted || run.ended || shard.pendingApprovalCount > 0) return false;
      const prep = typeof prepareInject === "function"
        ? prepareInject(item)
        : { displayText: String(item?.message || ""), promptText: String(item?.message || ""), rawPrompt: String(item?.message || ""), isSlashCmd: String(item?.message || "").trim().startsWith("/"), images: item?.images || [], media: item?.media || [] };
      if (!prep || prep.isSlashCmd || !String(prep.promptText || "").trim()) return false;
      const tid = activeThreadId, turnId = activeTurnId, steerEpoch = run._policyEpoch || 0;
      return (async () => {
        try {
          const imgs = await Promise.resolve(typeof prep.resolveImages === "function" ? prep.resolveImages({}) : (prep.images || []));
          if (turnPhase !== "RUNNING" || client.closed || run.aborted || run.ended || shard.pendingApprovalCount > 0 || (run._policyEpoch || 0) !== steerEpoch || activeThreadId !== tid || activeTurnId !== turnId) {
            prep.restoreNotes?.();
            const raceErr = "TURN_ENDED_BEFORE_STEER";
            rawEmit({ type: "error", kind: "steer_failed", recoverable: true, message: raceErr, ...(item?.cid ? { cid: item.cid } : {}) });
            try { run.onSteerFailed?.(item, new Error(raceErr)); } catch { /* 失败回调异常忽略 */ }
            return { ok: false, error: raceErr };
          }
          const steerClientId = crypto.randomUUID();
          const steerInput = buildCodexTurnInput(prep.promptText, imgs, { forbiddenRoots, cwd, rawPrompt: prep.rawPrompt ?? prep.promptText, media: prep.media || [], inputModalities });
          const res = await client.turnSteer({ threadId: tid, expectedTurnId: turnId, clientUserMessageId: steerClientId, input: steerInput });
          const disp = String(prep.displayText || prep.promptText || "");
          const steerTurnId = String(res?.turnId || res?.turn?.id || turnId);
          evState.segments.push({ type: "user_inject", kind: "steer", isSteer: true, text: disp, engineTurnId: steerTurnId, clientUserMessageId: steerClientId, uuid: crypto.randomUUID(), timestamp: new Date().toISOString() });
          rawEmit({ type: "inject", text: disp, ...(item?.cid ? { cid: item.cid } : {}) });
          return { ok: true, result: res };
        } catch (err) {
          prep.restoreNotes?.();
          const msg = redactLiveOutput(String(err?.message || err));
          log(`[codex-turn] turn/steer 中途插话失败: ${msg}`);
          rawEmit({ type: "error", kind: "steer_failed", recoverable: true, message: msg, ...(item?.cid ? { cid: item.cid } : {}) });
          try { run.onSteerFailed?.(item, err); } catch { /* 失败回调异常忽略 */ }
          return { ok: false, error: msg };
        }
      })();
    };
  }

  const trackSubagentNotification = (method, params) => {
    const p = params && typeof params === "object" ? params : {};
    if (method === "turn/started" && p.threadId && p.turn?.id) {
      activeTurnByThread.set(String(p.threadId), String(p.turn.id));
    } else if (method === "turn/completed" && p.threadId) {
      const cTid = String(p.threadId), cTurn = String(p.turn?.id || activeTurnByThread.get(cTid) || "");
      if (cTurn) completedTurnKeys.add(`${cTid}\0${cTurn}`);
      activeTurnByThread.delete(cTid);
    } else if ((method === "item/started" || method === "item/completed") && p.item) {
      const it = p.item;
      if (it.type === "collabAgentToolCall") {
        const statesMap = it.agentsStates && typeof it.agentsStates === "object" ? it.agentsStates : null;
        const fallbackSt = method === "item/completed" ? (it.status === "failed" ? "failed" : "running") : "running";
        for (const rid of Array.isArray(it.receiverThreadIds) ? it.receiverThreadIds : []) {
          if (!rid) continue;
          const rawSt = statesMap?.[rid];
          const st = typeof rawSt === "string" && rawSt.trim() ? rawSt.trim() : (typeof rawSt?.status === "string" ? rawSt.status : fallbackSt);
          subagentTracker.upsert({ threadId: rid, parentThreadId: it.senderThreadId || activeThreadId, role: it.tool || "subagent", status: st });
        }
        syncSubagentsToPool();
      } else if (it.type === "subAgentActivity" && it.agentThreadId) {
        subagentTracker.upsert({ threadId: it.agentThreadId, parentThreadId: activeThreadId, role: it.kind || "subagent", nickname: it.agentPath || "", status: method === "item/completed" ? "completed" : "running" });
        syncSubagentsToPool();
      }
    }
  };

  client.setHandlers({
    onNotification: (method, params) => {
      if (method === "codex/laneFault") { forceCloseShard = true; finishTurnSignal("failed", Object.assign(new Error(params?.message || "CODEX_FRAME_TOO_LARGE"), { code: params?.code || "CODEX_FRAME_TOO_LARGE" })); return; }
      if (method === "serverRequest/resolved" && params?.requestId != null) {
        const rid = String(params.requestId);
        if (run) { const rs = (run._codexResolvedReqIds ||= new Set()); rs.add(rid); if (rs.size > 512) rs.delete(rs.values().next().value); }
        run?.resolveCodexRequestId?.(rid);
        return;
      }
      trackSubagentNotification(method, params);
      const peerViol = isPeer && (method === "item/started" || method === "item/completed") ? checkPeerRuntimeItemViolation("codex", run.peer, params?.item, method === "item/completed" ? "completed" : "started") : null;
      if (peerViol) {
        run.peerToolViolation = true;
        recordPeerDenied(run, { callId: String(params?.item?.id || ""), tool: peerViol.tool, reason: peerViol.reason });
        forceCloseShard = true; requestInterrupt("peer_tool_violation");
        finishTurnSignal("failed", Object.assign(new Error("peer_tool_violation"), { code: "PEER_TOOL_VIOLATION" }));
        return;
      }
      forwardMcpNotif(method, params);
      if (method === "turn/started" && params?.turn?.id && (!params?.threadId || !activeThreadId || String(params.threadId) === activeThreadId) && !activeTurnId) {
        activeTurnId = String(params.turn.id);
        evState.turnId = activeTurnId;
        turnStarted = true;
        activeTurnByThread.set(activeThreadId, activeTurnId);
        turnPhase = "RUNNING";
        if (pendingAction === "INTERRUPT") { pendingAction = "NONE"; requestInterrupt("pending_interrupt"); }
      }
      if (method === "error" && (!params?.threadId || !activeThreadId || String(params.threadId) === activeThreadId) && isOAuth && isCodexAuthError(params)) {
        handleOAuthExpiry(params);
        if (!params?.willRetry) finishTurnSignal("failed", Object.assign(new Error("CODEX_AUTH_EXPIRED: ChatGPT OAuth 凭证已失效，请重新登录"), { code: "CODEX_AUTH_EXPIRED" }));
        return;
      }
      translateCodexNotification(method, params, evState, rawEmit);
      if (method === "error" && evState.payloadTooLargeError && turnPhase !== "TERMINATED") {
        requestInterrupt("payload_too_large");
        finishTurnSignal("failed", Object.assign(new Error(evState.payloadTooLargeError.message), { code: "CODEX_PAYLOAD_TOO_LARGE" }));
        return;
      }
      if (method === "turn/completed") {
        const tid = String(params?.turn?.id || "");
        const thr = String(params?.threadId || "");
        if ((!thr || !activeThreadId || thr === activeThreadId) && (!activeTurnId || !tid || tid === activeTurnId)) {
          if (params?.turn?.error && isOAuth && isCodexAuthError(params.turn.error)) handleOAuthExpiry(params.turn.error);
          if (evState.sawCompacted && !params?.turn?.error) noteSessionCompactedVolume(activeThreadId);
          finishTurnSignal(String(params?.turn?.status || "completed"), params?.turn?.error ? new Error(String(params.turn.error.message || params.turn.error)) : null);
        }
      }
    },
    onRequest: makeApprovalDispatcher({
      shard, boundEpoch, evState, cwd, addDirs: normalizedAddDirs, forbiddenRoots,
      allowedTools, disallowedTools,
      mcpServers: { ...(shard.mcpServers && typeof shard.mcpServers === "object" ? shard.mcpServers : {}), ...(effMcpServers && typeof effMcpServers === "object" ? effMcpServers : {}) },
      getPermMode: () => safeModePerm(currentPermMode), getNoGuardBypass: () => !safeMode() && noGuardBypass(), run, askPermission,
      isKnownThread: (tid) => !activeThreadId || tid === activeThreadId || subagentTracker.listAll().some((a) => a.threadId === tid),
      getActiveTurnId: (tid) => (turnPhase === "TERMINATED" || mainTurnCompleted ? "" : (activeTurnByThread.get(tid) || (tid === activeThreadId ? activeTurnId : ""))),
      isTurnTerminated: () => turnPhase === "TERMINATED" || mainTurnCompleted,
      isTurnCompleted: (tid, turn) => completedTurnKeys.has(`${String(tid || "")}\0${String(turn || "")}`),
    }),
    onClose: () => finishTurnSignal("closed", new Error("codex app-server exited during turn")),
  });

  if (timeoutMs > 0) {
    limitTimer = setTimeout(() => { timedOut = true; requestInterrupt("timeout"); }, timeoutMs);
    limitTimer.unref?.();
  }

  const clientUserMessageId = crypto.randomUUID();
  const persistTurnOutcome = (interrupted = false, ok = !interrupted) => {
    if (!activeThreadId || persisted) return;
    persisted = true;
    try {
      persistCodexTurn({
        cwd, sessionId: activeThreadId, userText: String(displayPrompt ?? prompt ?? ""),
        assistantText: evState.text || evState.planText, thinking: evState.thinking,
        tools: [...evState.tools.values()], segments: evState.segments,
        model: effectiveModel || "codex", usage: evState.usage,
        durationMs: Date.now() - t0, existingUserUuid: userUuid, interrupted,
        engineThreadId: activeThreadId, engineTurnId: activeTurnId || "", clientUserMessageId,
      });
      const lc = ok && !interrupted && evState.sawCompacted && !evState.postCompactActualUsageSeen ? evState.lastCompaction : null;
      if (lc) persistCodexCompactRecord({ cwd, sessionId: activeThreadId, preTokens: lc.pre, postTokens: lc.post, estimated: lc.estimated, usageSource: lc.usageSource, summary: lc.summary, model: effectiveModel || "codex", onlyIfExists: true });
    } catch (storeErr) {
      log(`[codex-turn] 回合落盘失败: ${storeErr?.message || storeErr}`);
      emit({ type: "error", kind: "store_write_failed", recoverable: true, message: `会话记录写入失败: ${storeErr?.message || storeErr}` });
    }
  };

  try {
    if (pendingAction === "INTERRUPT" || run?.aborted || run?.ended) return makeAbortedResult(activeThreadId, t0, evState);

    // 铁律（C4-P0-03）：Android 无 OS 沙箱，严禁下发 approvalPolicy="never"；RPC 层用 untrusted 确保 apply_patch 与全部命令均经网关仲裁
    const approvalPolicy = "untrusted";
    const threadPolicySig = `${approvalPolicy}:${currentPermMode}`;
    const recordThreadModel = (tid, res) => { const m = String(res?.model || res?.thread?.model || "").trim(); if (tid && m) shard.threadModels.set(tid, m); };
    const assertPolicyEcho = (op, res) => { const echo = verifyCodexPolicyEcho(res, cwd); if (!echo.ok) { forceCloseShard = true; throw Object.assign(new Error(`CODEX_POLICY_ECHO_MISMATCH: ${op} (${echo.reason})`), { code: "CODEX_POLICY_ECHO_MISMATCH" }); } };
    const startFreshThread = async () => {
      const thRes = await racePreStart(client.threadStart({ cwd, sandbox: "danger-full-access", approvalPolicy, approvalsReviewer: "user" }));
      const tid = String(thRes?.thread?.id || ""); if (!tid) throw new Error("codex thread/start returned no thread id");
      assertPolicyEcho("thread/start", thRes); shard.loadedThreads?.set(tid, threadPolicySig); recordThreadModel(tid, thRes);
      return tid;
    };
    const origSid = activeThreadId;
    let switchedFrom = null;
    if (activeThreadId) {
      if (shard.loadedThreads?.get(activeThreadId) !== threadPolicySig) {
        try {
          const rRes = await racePreStart(client.threadResume({ threadId: activeThreadId, cwd, sandbox: "danger-full-access", approvalPolicy, approvalsReviewer: "user", excludeTurns: true }));
          assertPolicyEcho("thread/resume", rRes); shard.loadedThreads?.set(activeThreadId, threadPolicySig); recordThreadModel(activeThreadId, rRes);
        } catch (resumeErr) {
          if (/no rollout found/i.test(String(resumeErr?.message || ""))) {
            log(`[codex-turn] 线程 ${activeThreadId.slice(0, 8)} 无 rollout 记录，重开新线程续聊`);
            activeThreadId = await startFreshThread();
            if (origSid && origSid !== activeThreadId) switchedFrom = origSid;
          } else throw resumeErr;
        }
      }
    } else activeThreadId = await startFreshThread();

    if (pendingAction === "INTERRUPT" || run?.aborted || run?.ended) return makeAbortedResult(activeThreadId, t0, evState);

    if (switchedFrom && run?.peer?.expectResume) {
      run.peerConversationReset = true; forceCloseShard = true;
      return { ok: false, interrupted: false, promptSent: false, peerConversationReset: true, sessionId: activeThreadId, switchedFrom, turnId: null, resultText: "", thinking: "", usage: null, toolCount: 0, durationMs: Date.now() - t0, sawCompacted: false, timedOut: false, error: "peer_conversation_reset" };
    }

    evState.threadId = activeThreadId;
    if (!evState.turnBaseTotalUsage && shard.threadUsageTotals.has(activeThreadId)) {
      const prevTot = shard.threadUsageTotals.get(activeThreadId);
      evState.turnBaseTotalUsage = prevTot ? { ...prevTot } : null;
      evState.lastTotalUsage = prevTot ? { ...prevTot } : null;
    }
    pool.bindSession(activeThreadId, {
      shardKey: shard.key, shard, originRunId: shard.originRunId || runId,
      originStart: shard.originStart ?? null, baselineChildPids, permMode: currentPermMode, cwd,
    });
    syncSubagentsToPool();

    const inputItems = buildCodexTurnInput(String(prompt || displayPrompt || ""), isPeer ? [] : images, {
      forbiddenRoots, cwd, rawPrompt: rawPrompt !== null && rawPrompt !== undefined ? rawPrompt : prompt, media: isPeer ? [] : media, inputModalities, skipTextImageScan: isPeer,
    });
    recordTurnInputVolume(activeThreadId, inputItems);
    const turnParams = { threadId: activeThreadId, clientUserMessageId, input: inputItems };
    if (effectiveModel) { turnParams.model = effectiveModel; shard.threadModels.set(activeThreadId, effectiveModel); }
    if (resolvedEffort) turnParams.effort = resolvedEffort;
    const isPlan = isPeer ? false : Boolean(planMode || currentPermMode === "plan");
    const wasInPlan = isPeer ? false : Boolean(shard.threadPlanModes.get(activeThreadId) || getPersistedThreadPlanMode(activeThreadId));
    const collabModel = effectiveModel || shard.threadModels.get(activeThreadId) || "";
    if (!isPeer && (isPlan || wasInPlan)) {
      const collab = buildCollaborationModeParams({ planMode: isPlan, model: collabModel, reasoningEffort: resolvedEffort, developerInstructions: null });
      if (collab) turnParams.collaborationMode = collab;
      else throw Object.assign(new Error(isPlan ? "CODEX_PLAN_MODEL_REQUIRED: Plan Mode 需要有效的模型名称，请先选择模型后再切换。" : "CODEX_PLAN_MODEL_REQUIRED: 退出 Plan Mode 需要有效的模型名称以显式切回默认模式，请先选择模型后重试。"), { code: "CODEX_PLAN_MODEL_REQUIRED" });
    }

    if (pendingAction === "INTERRUPT" || run?.aborted || run?.ended) return makeAbortedResult(activeThreadId, t0, evState);

    try { userUuid = persistCodexUserTurn({ cwd, sessionId: activeThreadId, userText: String(displayPrompt ?? prompt ?? ""), engineThreadId: activeThreadId, clientUserMessageId, commitState: "pending" }); }
    catch (storeErr) {
      log(`[codex-turn] 用户提问落盘失败: ${storeErr?.message || storeErr}`);
      emit({ type: "error", kind: "store_write_failed", recoverable: true, message: `会话记录写入失败: ${storeErr?.message || storeErr}` });
    }
    rawEmit({ type: "init", sessionId: activeThreadId, ...(switchedFrom ? { switchedFrom } : {}) });
    if (switchedFrom) rawEmit({ type: "note", kind: "session_rollout_reset", switchedFrom, sessionId: activeThreadId, message: "历史会话上下文已重置，已自动切换到新线程续聊。" });
    batcher.flush();
    try { onSessionFileReady?.(activeThreadId); } catch { /* 会话落盘回调异常忽略 */ }

    turnStartDispatched = true;
    const startRes = await client.turnStart(turnParams);
    turnStarted = true;
    if (turnParams.collaborationMode) { shard.threadPlanModes.set(activeThreadId, isPlan); setPersistedThreadPlanMode(activeThreadId, isPlan); }
    if (startRes?.turn?.id && !activeTurnId) {
      activeTurnId = String(startRes.turn.id);
      evState.turnId = activeTurnId;
      activeTurnByThread.set(activeThreadId, activeTurnId);
      if (turnPhase === "STARTING") turnPhase = "RUNNING";
      if (pendingAction === "INTERRUPT") { pendingAction = "NONE"; await requestInterrupt("pending_after_start"); }
    }

    const outcome = await turnDonePromise;
    batcher.flush();
    const mb = activeThreadId && proxyPort > 0 ? lookupLastProxyRequestBytes(proxyPort) : 0;
    if (mb > 0) recordMeasuredProxyVolume(activeThreadId, mb);
    if (activeThreadId && evState.lastTotalUsage) shard.threadUsageTotals.set(activeThreadId, evState.lastTotalUsage);
    const interrupted = outcome.status === "interrupted" || Boolean(run?.aborted);
    const ok = !timedOut && !interrupted && !outcome.error && !["failed", "closed", "killed", "forced"].includes(outcome.status);
    persistTurnOutcome(interrupted, ok);
    if (!ok && outcome.error?.message && !evState.payloadTooLargeError) emit({ type: "error", message: outcome.error.message });
    return {
      ok, interrupted, promptSent: true, sessionId: activeThreadId, turnId: activeTurnId || null,
      resultText: evState.text || evState.planText, thinking: evState.thinking, usage: evState.usage,
      toolCount: evState.tools.size, durationMs: Date.now() - t0, sawCompacted: evState.sawCompacted, timedOut, planState,
      subagentConvIds: subagentTracker.listAll().map((a) => a.threadId),
      ...(evState.payloadTooLargeError ? { errorCode: "CODEX_PAYLOAD_TOO_LARGE", payloadTooLarge: evState.payloadTooLargeError } : {}),
      ...(switchedFrom ? { switchedFrom } : {}), ...(outcome.error ? { error: outcome.error.message } : {}),
    };
  } catch (err) {
    batcher.flush();
    if (!turnStartDispatched && (pendingAction === "INTERRUPT" || run?.aborted || err?.code === "CODEX_PRE_DISPATCH_ABORT")) {
      if (userUuid && activeThreadId) { rollbackCodexUserTurn({ cwd, sessionId: activeThreadId, userUuid }); userUuid = null; persisted = true; }
      return makeAbortedResult(activeThreadId, t0, evState);
    }
    const uncertainAfterDispatch = turnStartDispatched && (err?.code === "CODEX_RPC_TIMEOUT" || err?.code === "CODEX_CLIENT_CLOSED" || err?.code === "CODEX_EXITED");
    if (uncertainAfterDispatch) forceCloseShard = true;
    if (!run?.ended) {
      if (!turnStarted && !uncertainAfterDispatch && userUuid && activeThreadId) { rollbackCodexUserTurn({ cwd, sessionId: activeThreadId, userUuid }); userUuid = null; persisted = true; }
      else persistTurnOutcome(Boolean(run?.aborted || uncertainAfterDispatch));
      emit({ type: "error", message: redactLiveOutput(String(err?.message || err)) });
    }
    const errMsg = redactLiveOutput(String(err?.message || err));
    return {
      ok: false, interrupted: Boolean(run?.aborted), promptSent: Boolean(turnStarted || uncertainAfterDispatch), sessionId: activeThreadId || null, turnId: activeTurnId || null,
      resultText: evState.text || evState.planText, thinking: evState.thinking, usage: evState.usage,
      toolCount: evState.tools.size, durationMs: Date.now() - t0, sawCompacted: evState.sawCompacted, timedOut,
      subagentConvIds: subagentTracker.listAll().map((a) => a.threadId), error: errMsg,
    };
  } finally {
    if (limitTimer) clearTimeout(limitTimer); if (interruptTimer) clearTimeout(interruptTimer); if (escKillTimer) clearTimeout(escKillTimer);
    if (run?.aborted || interruptInFlight || timedOut) { killTurnChildren("SIGKILL"); if (client?.pid > 1 && descendants(client.pid).some((p) => !isBaselineMatch(p))) forceCloseShard = true; }
    batcher.dispose();
    const keepPooled = !forceCloseShard && !timedOut && !isPeer && client?.pid > 0 && client.isAlive();
    if (run) Object.assign(run, { acpPooledPid: keepPooled ? client.pid : 0, child: null, cancelAcp: null, cancelCodex: null, forceKillAcp: null, forceFinish: null, inject: null, setMode: null });
    try { client.setHandlers({ onNotification: prevHandlers?.onNotification || null, onRequest: prevHandlers?.onRequest || null, onClose: poolOnClose }); } catch { /* 恢复分片池 onClose 句柄失败忽略 */ }
    pool.releaseShard(shard, { forceClose: forceCloseShard || timedOut || isPeer });
  }
}
