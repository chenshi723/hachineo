// ─────────────────────────────────────────────────────────────────────
//  acp-idle.mjs —— 回合结束后常驻进程入池同步装配入口
//
//  仅负责回填会话元数据、对账已完工子代理与空闲权限裁决；池表登记/撤销/容量由
//  acp-pool.mjs 管辖，观察器与 GC 归 acp-idle-watch.mjs，burst 封口归 acp-idle-burst.mjs。
// ─────────────────────────────────────────────────────────────────────
import { log } from "./config.mjs";
import { noGuardBypass, safeMode } from "./claude.mjs";
import { judge } from "../guard/cc-guard.mjs";
import { listAcpChildren } from "./acp-proc.mjs";
import {
  acpToGuardInput, isAcpDeviceTool, isAcpHumanTool, isAcpRejectOpt, isAcpToolAllowed,
  isAcpToolDisallowed, pickAcpAllowOption, resolveAcpToolName,
} from "./acp-events.mjs";
import {
  armBgExpiryTimer, clearAllBgExpiryTimers, closeAcpEntryIfQuietAndMarked, ensureEntryPoolScope, pruneExpiredBgTasks,
  registerAcpPoolEntry, revokeAcpPoolEntry,
} from "./acp-pool.mjs";
import { ensureEntryPermSync, mirrorPermSyncToEntry } from "./acp-handshake.mjs";
import { discoverSubagentBindings, reconcileFinishedSubagents, statBgTaskLogs } from "./acp-subagents.mjs";
import { createAcpIdleWatcher } from "./acp-idle-watch.mjs";
import { createAcpIdleBurstController } from "./acp-idle-burst.mjs";

function handleIdlePermissionRequest(entry, method, params) {
  if (method !== "session/request_permission") {
    throw new Error(`Unsupported idle ACP callback: ${method}`);
  }
  const options = Array.isArray(params?.options) ? params.options : [];
  const allowOpt = pickAcpAllowOption(options, false, { allowAlwaysFallback: !entry.unattended });
  const rejectOpt = options.find(isAcpRejectOpt);
  if (entry.peer || entry.unattendedPeer) {
    return rejectOpt ? { outcome: { outcome: "selected", optionId: rejectOpt.optionId } } : { outcome: { outcome: "cancelled" } };
  }
  const tcInput = params?.toolCall?.rawInput || params?.toolCall?.input || {};
  const rawTitle = params?.toolCall?.title || params?.toolCall?.name || params?.toolCall?.kind || "";
  const toolTitle = rawTitle || Object.keys(tcInput).length ? resolveAcpToolName(params.toolCall, tcInput) : "Antigravity Tool";
  const toolRaw = params?.toolCall?.name || "";
  const toolKind = params?.toolCall?.kind || "";
  if (
    isAcpToolDisallowed(toolTitle, toolKind, entry.disallowedTools)
    || (rawTitle && rawTitle !== toolTitle && isAcpToolDisallowed(rawTitle, toolKind, entry.disallowedTools))
    || (toolRaw && isAcpToolDisallowed(toolRaw, toolKind, entry.disallowedTools))
  ) {
    return rejectOpt ? { outcome: { outcome: "selected", optionId: rejectOpt.optionId } } : { outcome: { outcome: "cancelled" } };
  }
  const gPair = acpToGuardInput(toolTitle, tcInput, { toolRaw, toolKind });
  const guardHit = judge(gPair.tool, gPair.input);
  const isHumanTool = isAcpHumanTool(toolTitle, toolRaw, rawTitle);
  const isDeviceTool = isAcpDeviceTool(toolTitle, toolRaw, rawTitle) || Boolean(guardHit && /^device:/.test(String(guardHit.cat || "")));
  const canNoGuardIdle = !entry.restrictedRun && !entry.unattended && !(Array.isArray(entry.allowedTools) && entry.allowedTools.length > 0) && !safeMode() && noGuardBypass() && entry.permMode === "bypassPermissions";
  if (isHumanTool || ((isDeviceTool || guardHit) && !canNoGuardIdle)) {
    return rejectOpt ? { outcome: { outcome: "selected", optionId: rejectOpt.optionId } } : { outcome: { outcome: "cancelled" } };
  }
  if (entry.restrictedRun || entry.unattended || (Array.isArray(entry.allowedTools) && entry.allowedTools.length > 0)) {
    if (
      !safeMode() && entry.unattended && Array.isArray(entry.allowedTools) && entry.allowedTools.length > 0 && allowOpt
      && (isAcpToolAllowed(toolTitle, toolKind, entry.allowedTools) || (toolRaw && isAcpToolAllowed(toolRaw, toolKind, entry.allowedTools)))
    ) {
      return { outcome: { outcome: "selected", optionId: allowOpt.optionId } };
    }
    return rejectOpt ? { outcome: { outcome: "selected", optionId: rejectOpt.optionId } } : { outcome: { outcome: "cancelled" } };
  }
  if (!safeMode() && entry.permMode === "bypassPermissions" && allowOpt) {
    return { outcome: { outcome: "selected", optionId: allowOpt.optionId } };
  }
  return { outcome: { outcome: "cancelled" } };
}

export function parkAcpEntryInPool({
  poolEntry, client, activeSessionId, pKey, originRunId, originStart, onBgChange, onBgWake, cwd,
  sessModels, sessModes, sessConfig, model, modelApplied, reused, effort, effortApplied,
  permMode, effectivePermMode, permSync = null, useSkipPermsFlag, disallowedTools, allowedTools, restrictedRun, restrictMode = false,
  promptCapabilities = null, canClose = false, canLogout = false, authType = "", providerId = "", providerLogin, systemPromptAppend = "",
  run, state, bgTasks, subagentScanCursor, turnNudgedBgTasks, retiredTaskIds, brainDir,
  knownChildKeys, daemonChildKeys, bgPollMs, bgGraceMs, activeBgPollMs, probeBgShell, isPidAlive,
  attributeBgTaskChild, isBenignStderr, prevBeforePool,
  ignoreAgentWindow = false, provider = null,
}) {
  const entry = poolEntry || { client, sessionId: activeSessionId, key: pKey, knownToolIds: new Set(), originRunId, originStart };
  const poolScope = ensureEntryPoolScope(activeSessionId, entry);
  return registerAcpPoolEntry(activeSessionId, entry, {
    prevBeforePool,
    setup: (_committed, mountEpoch) => {
      entry.onBgChange = onBgChange;
      pruneExpiredBgTasks(poolScope, bgTasks);
      entry.originRunId ||= originRunId;
      if (entry.originStart == null) entry.originStart = originStart;
      entry.sessionId = activeSessionId;
      entry.cwd = cwd;
      entry.models = sessModels;
      entry.modes = sessModes;
      entry.configOptions = sessConfig;
      entry.promptCapabilities = promptCapabilities ?? entry.promptCapabilities ?? null;
      entry.canClose = !!canClose;
      entry.canLogout = !!canLogout;
      entry.authType = authType || "";
      if (providerId) entry.providerId = providerId;
      if (providerLogin !== undefined) entry.providerLogin = !!providerLogin;
      else if (entry.providerLogin === undefined) entry.providerLogin = false;
      entry.systemPromptAppend = typeof systemPromptAppend === "string" ? systemPromptAppend : (entry.systemPromptAppend || "");
      entry.model = model
        ? (modelApplied ?? (reused ? entry.model : (sessModels?.currentModelId && sessModels.currentModelId !== model ? sessModels.currentModelId : null)))
        : (sessModels?.currentModelId || entry.model || "antigravity");
      // MIG-6：池里只记 agent 确认生效的 effort。没要 effort 的轮次不碰旧值；
      // 要了但没生效（不支持/被拒）的记 null，下轮重发而不是永久静默失效。
      entry.effort = effort ? effortApplied : entry.effort;
      entry.permMode = permMode;
      if (permSync) {
        mirrorPermSyncToEntry(permSync, entry);
      } else {
        const ps = ensureEntryPermSync(entry);
        if (!ps.inFlight && effectivePermMode !== undefined) {
          ps.appliedMode = effectivePermMode || null;
        }
        mirrorPermSyncToEntry(ps, entry);
      }
      entry.spawnedSkipPerms = reused ? !!poolEntry?.spawnedSkipPerms : useSkipPermsFlag;
      entry.disallowedTools = Array.isArray(disallowedTools) ? [...disallowedTools] : [];
      entry.allowedTools = Array.isArray(allowedTools) ? [...allowedTools] : [];
      entry.restrictedRun = !!restrictedRun;
      entry.restrictMode = Boolean(restrictMode || entry.disallowedTools.length > 0);
      entry.unattended = !!run?.unattended;
      entry.ignoreAgentWindow = !!ignoreAgentWindow;
      entry.provider = provider || run?.provider || poolEntry?.provider || entry.provider || null;
      entry.knownToolIds = state.knownToolIds;
      entry.replayMessageIds = state.replayMessageIds || entry.replayMessageIds || null;
      entry.lastUsage = state.usage || entry.lastUsage || null;
      if (entry.ignoreAgentWindow && entry.lastUsage?.context_window) {
        const { context_window: _drop, ...restUsage } = entry.lastUsage;
        entry.lastUsage = restUsage;
      }
      entry.lastContextTokens = Number(state.usage?.context_tokens) || entry.lastContextTokens || 0;
      entry.bgTasks = bgTasks;
      entry.subagentScanCursor = subagentScanCursor;

      // H04：将后台列表发布（emitPoolBg）与静默销毁（closeAcpEntryIfQuietAndMarked）解耦，
      // 严禁在 emitPoolBg 回调中同步关池打断 openIdleBurst 或吞掉补唤醒。
      const emitPoolBg = () => {
        pruneExpiredBgTasks(poolScope, entry.bgTasks);
        const list = [...entry.bgTasks.values()];
        if (run && !run.ended) {
          run.bgList = list;
          run.bgTasks = list.length;
        }
        if (entry.idleRun) {
          entry.idleRun.bgList = list;
          entry.idleRun.bg = list.length;
        }
        onBgChange?.(list);
      };
      const onBgExpired = () => {
        emitPoolBg();
        closeAcpEntryIfQuietAndMarked(activeSessionId, entry);
      };
      clearAllBgExpiryTimers(poolScope);
      for (const item of entry.bgTasks.values()) {
        armBgExpiryTimer(poolScope, entry.bgTasks, item, onBgExpired);
      }

      entry.acpAgents = state.acpAgents || entry.acpAgents || new Map();
      entry.acpAgentsByConv = state.acpAgentsByConv || entry.acpAgentsByConv || new Map();
      entry.acpAgentDirs = state.acpAgentDirs || entry.acpAgentDirs || new Map();
      entry.reportedAgentConvs = state.reportedAgentConvs || entry.reportedAgentConvs || new Set();
      entry.reportedFinishedTasks = state.reportedFinishedTasks || entry.reportedFinishedTasks || new Map();
      entry.nudgedBgTasks = entry.nudgedBgTasks || turnNudgedBgTasks;
      if (entry.nudgedBgTasks !== turnNudgedBgTasks) {
        for (const k of turnNudgedBgTasks) entry.nudgedBgTasks.add(k);
      }
      entry.retiredTaskIds = entry.retiredTaskIds || retiredTaskIds;
      if (entry.retiredTaskIds !== retiredTaskIds) {
        for (const k of retiredTaskIds) entry.retiredTaskIds.add(k);
      }
      // 同步轮次（含 /compact）结束入池前先补绑一次子代理日志并统一对账已完工子代理，杜绝幽灵后台条残留（C-09）
      discoverSubagentBindings({
        sessionId: activeSessionId, brainDir, agents: entry.acpAgents, byConv: entry.acpAgentsByConv,
        bgTasks: entry.bgTasks, cursor: entry.subagentScanCursor, reportedTasks: entry.reportedFinishedTasks,
      });
      if (statBgTaskLogs({ bgTasks: entry.bgTasks, acpAgents: entry.acpAgents, activeSessionId, brainDir }).changed) {
        emitPoolBg();
      }
      reconcileFinishedSubagents({
        agents: entry.acpAgents,
        bgTasks: entry.bgTasks,
        poolScope,
        sessionId: activeSessionId,
        cwd: entry.cwd,
        agentDirs: entry.acpAgentDirs,
        reportedConvs: entry.reportedAgentConvs,
        reportedTasks: entry.reportedFinishedTasks,
        cursor: entry.subagentScanCursor,
        runId: run?.id || null,
        onBgChanged: emitPoolBg,
        brainDir,
      });
      const liveKids = listAcpChildren(entry.client.child?.pid);
      if (liveKids) {
        const liveKeys = new Set(liveKids.map((c) => c.key));
        for (const k of [...knownChildKeys]) if (!liveKeys.has(k)) knownChildKeys.delete(k);
        for (const k of [...daemonChildKeys]) if (!liveKeys.has(k)) daemonChildKeys.delete(k);
      }
      entry.knownChildKeys = knownChildKeys;
      entry.daemonChildKeys = daemonChildKeys;

      let burst = null;
      const watcher = createAcpIdleWatcher({
        entry,
        sessionId: activeSessionId,
        mountEpoch,
        poolScope,
        brainDir,
        bgPollMs,
        bgGraceMs,
        activeBgPollMs,
        allowBgWake: !run?.userStopped && typeof onBgWake === "function",
        onBgWake,
        emitPoolBg,
        onBgChange,
        hasActiveIdleBurst: () => Boolean(burst?.hasPendingWork?.() || burst?.isActive() || entry.idleBurstActive || entry.idleBurstOpening || entry.idleDraining || entry.idleRun),
        probeBgShell,
        isPidAlive,
      });
      burst = createAcpIdleBurstController({
        entry,
        sessionId: activeSessionId,
        mountEpoch,
        poolScope,
        brainDir,
        onBgChange,
        emitPoolBg,
        onCommands: state.onCommands,
        attributeBgTaskChild,
        isPidAlive,
        onBurstActivity: () => watcher.resetShellGone(),
        pruneExitedWatchShells: () => watcher.pruneExitedWatchShells(),
        onBgTaskAdded: () => watcher.armPoolBgWatch(),
        onAfterFlushRearm: () => {
          watcher.armBgShellWatch();
          watcher.armPoolBgWatch();
        },
      });

      client.setHandlers({
        onStderr: (s) => { const line = s.trim(); if (line && !isBenignStderr(line)) log(`[agy-acp! idle] ${line.slice(0, 200)}`); },
        onClose: () => { revokeAcpPoolEntry(activeSessionId, entry); },
        onNotification: burst.handleNotification,
        // 空闲期间若有后台任务/子代理发起权限请求：先查 disallowedTools（W3-F1），再在 bypassPermissions 下自动放行，否则优雅取消
        onRequest: async (method, params) => handleIdlePermissionRequest(entry, method, params),
      });

      watcher.start();
      if (run) run.acpPooledPid = entry.client?.child?.pid || 0;
    },
  });
}
