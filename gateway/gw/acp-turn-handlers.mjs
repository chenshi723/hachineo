// ─────────────────────────────────────────────────────────────────────
//  acp-turn-handlers.mjs —— ACP 回合事件回调、权限裁决、elicitation 与 run 控制钩子
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import { LAST_LANG, log, noCred, tr, tz } from "./config.mjs";
import { descendants, killRunProcs, noGuardBypass, safeMode } from "./claude.mjs";
import { nowTicks } from "./leftover.mjs";
import { judge } from "../guard/cc-guard.mjs";
import {
  acpToGuardInput, isAcpAllowAlwaysOpt, isAcpDeviceTool, isAcpHumanTool,
  isAcpRejectOpt, isAcpToolDisallowed, mapUiModeToAcp, pickAcpAllowOption,
  resolveAcpToolName, translateAcpUpdate,
} from "./acp-events.mjs";
import { handleAcpElicitation } from "./acp-elicitation.mjs";
import { acpPermRank, createPermSync, dispatchPermSync, isAcpPermDowngrade } from "./acp-handshake.mjs";
import { isChildKeyAliveFallback, readProcStartTicks } from "./acp-proc.mjs";
import { closeAcpSession } from "./acp-pool.mjs";
import {
  checkPeerRuntimeItemViolation, classifyPeerToolName, evaluatePeerToolCall, extractCommandString, recordPeerDenied,
  verifyPeerCommandPaths, verifyPeerReadToolPaths,
} from "./peer-bridge-policy.mjs";

const isPeerSingleAllowOpt = (o) => /^(allow_once|allow)$/.test(String(o?.kind || o?.optionId || "").trim().toLowerCase()) && !isAcpAllowAlwaysOpt(o);

export const isBenignStderr = (line) => /logging before google\.Init:.*Initialized Android local timezone/i.test(line);

export function buildElicitationLabels(lang = LAST_LANG) {
  return {
    yes: tr(lang, tz("是")),
    no: tr(lang, tz("否")),
    fallbackQuestion: tr(lang, tz("请补充回答")),
  };
}

export function createTurnHandlers(ctx) {
  return {
    onStderr: (s) => {
      const line = s.trim();
      if (line && !isBenignStderr(line)) log(`[agy-acp!] ${noCred(line).slice(0, 300)}`);
    },
    onNotification: (method, params) => {
      ctx.state.lastRpcAt = Date.now();
      if (method === "session/update") {
        const upd = params?.update;
        const updKind = upd?.sessionUpdate;
        if (ctx.run?.peer && (updKind === "tool_call" || updKind === "tool_call_update")) {
          const tcId = String(upd.toolCallId || upd.id || "");
          const existing = tcId ? ctx.state?.tools?.get?.(tcId) : null;
          const rawIn = upd.rawInput && typeof upd.rawInput === "object" ? upd.rawInput : (upd.input && typeof upd.input === "object" ? upd.input : existing?.input || null);
          const hasMeta = Boolean(upd.title || upd.name || upd.kind || existing?.name || existing?.rawTitle || existing?.rawName);
          const resolvedName = hasMeta ? resolveAcpToolName({ title: upd.title ?? existing?.rawTitle, name: upd.name ?? existing?.rawName, kind: upd.kind ?? existing?.kind }, rawIn || {}) : "";
          const gPair = hasMeta ? acpToGuardInput(resolvedName, rawIn || {}, { toolRaw: upd.name ?? existing?.rawName ?? "", toolKind: upd.kind ?? existing?.kind ?? "" }) : null;
          const viol = checkPeerRuntimeItemViolation("agy", ctx.run.peer, {
            name: resolvedName, guardName: gPair?.tool || "", title: upd.title ?? existing?.rawTitle ?? "", rawName: upd.name ?? existing?.rawName ?? "",
            kind: upd.kind ?? existing?.kind ?? "", input: rawIn, status: upd.status || "", hasExisting: Boolean(existing),
          });
          if (viol) {
            ctx.run.peerToolViolation = true;
            recordPeerDenied(ctx.run, { callId: tcId, tool: viol.tool, reason: viol.reason });
            try { ctx.run.cancelAcp?.(); } catch { /* Peer 越界工具中止失败由终态检查兜底 */ }
            return;
          }
        }
        translateAcpUpdate(params, ctx.state, ctx.emit);
        if (ctx.activeSessionId && (ctx.state.acpAgents?.size || ctx.state.reportedAgentConvs?.size)) {
          ctx.bgCtrl.collectSubagentConvs();
        }
      }
    },
    onRequest: async (method, params) => {
      if (method === "session/request_permission") {
        const options = Array.isArray(params.options) ? params.options : [];
        const allowOpt = pickAcpAllowOption(options);
        const allowAlwaysOpt = options.find(isAcpAllowAlwaysOpt) || null;
        const rejectOpt = options.find(isAcpRejectOpt);
        const tcInput = params.toolCall?.rawInput || params.toolCall?.input || {};
        const rawTitle = params.toolCall?.title || params.toolCall?.name || params.toolCall?.kind || "";
        const toolTitle = rawTitle || Object.keys(tcInput).length ? resolveAcpToolName(params.toolCall, tcInput) : "Antigravity Tool";
        const toolRaw = params.toolCall?.name || "";
        const toolKind = params.toolCall?.kind || "";
        const toolCallId = String(params.toolCall?.toolCallId || params.toolCall?.id || "");
        const rejectResp = () => (rejectOpt
          ? { outcome: { outcome: "selected", optionId: rejectOpt.optionId } }
          : { outcome: { outcome: "cancelled" } });

        const guardPair = acpToGuardInput(toolTitle, tcInput, { toolRaw, toolKind });
        // C-06：命中 disallowedTools 一律优先拒绝（同时匹配原始名、解析名与规范化工具名，Peer 与普通轮次一致）
        if (isAcpToolDisallowed(toolTitle, toolKind, ctx.disallowedTools)
          || (guardPair.tool && guardPair.tool !== toolTitle && isAcpToolDisallowed(guardPair.tool, toolKind, ctx.disallowedTools))
          || (rawTitle && rawTitle !== toolTitle && isAcpToolDisallowed(rawTitle, toolKind, ctx.disallowedTools))
          || (toolRaw && isAcpToolDisallowed(toolRaw, toolKind, ctx.disallowedTools))) {
          log(`[agy-acp] disallowedTools 拦截工具: ${toolTitle}`);
          if (ctx.run?.peer) recordPeerDenied(ctx.run, { callId: toolCallId, tool: classifyPeerToolName(guardPair.tool || toolTitle), reason: "disallowed_tool" });
          else if (ctx.run) (ctx.run.denied ||= []).push(toolTitle);
          return rejectResp();
        }

        // 双端联动 Peer 轮次：先过 cc-guard / 人工 / 设备红线，再按引擎中立策略与真实路径精确裁决，且只接受明确单次放行选项
        if (ctx.run?.peer) {
          const gHitPeer = judge(guardPair.tool, guardPair.input);
          const isHumanPeer = isAcpHumanTool(toolTitle, toolRaw, rawTitle);
          const isDevicePeer = isAcpDeviceTool(toolTitle, toolRaw, rawTitle) || Boolean(gHitPeer && /^device:/.test(String(gHitPeer.cat || "")));
          if (gHitPeer || isHumanPeer || isDevicePeer) {
            recordPeerDenied(ctx.run, { callId: toolCallId, tool: isDevicePeer ? "device" : classifyPeerToolName(guardPair.tool || toolTitle), reason: gHitPeer?.cat || (isHumanPeer ? "human_checkpoint" : "device_blocked") });
            return rejectResp();
          }
          const peerRoot = ctx.run.peer.policy?.projectRoot || "";
          const gDec = evaluatePeerToolCall(ctx.run.peer.policy, { toolName: guardPair.tool, input: guardPair.input, projectRoot: peerRoot });
          if (!gDec.allow) {
            recordPeerDenied(ctx.run, { callId: toolCallId, tool: gDec.toolCategory, reason: gDec.reason });
            return rejectResp();
          }
          const pDec = evaluatePeerToolCall(ctx.run.peer.policy, { toolName: toolTitle, input: tcInput, projectRoot: peerRoot });
          if (!pDec.allow) {
            recordPeerDenied(ctx.run, { callId: toolCallId, tool: pDec.toolCategory, reason: pDec.reason });
            return rejectResp();
          }
          if (toolRaw && toolRaw !== toolTitle) {
            const rawDec = evaluatePeerToolCall(ctx.run.peer.policy, { toolName: toolRaw, input: tcInput, projectRoot: peerRoot });
            if (!rawDec.allow) {
              recordPeerDenied(ctx.run, { callId: toolCallId, tool: rawDec.toolCategory, reason: rawDec.reason });
              return rejectResp();
            }
          }
          if (pDec.toolCategory === "read" && !verifyPeerReadToolPaths(toolTitle, tcInput, guardPair.input, peerRoot)) {
            recordPeerDenied(ctx.run, { callId: toolCallId, tool: "read", reason: "peer_path_outside_project" });
            return rejectResp();
          }
          if (pDec.toolCategory === "shell") {
            const cmdStr = extractCommandString(guardPair.input) || extractCommandString(tcInput);
            const rawCmdCwd = tcInput?.Cwd ?? tcInput?.cwd ?? tcInput?.WorkingDirectory ?? tcInput?.working_directory ?? "";
            if (!verifyPeerCommandPaths(cmdStr, rawCmdCwd, peerRoot)) {
              recordPeerDenied(ctx.run, { callId: toolCallId, tool: "shell", reason: "peer_path_outside_project" });
              return rejectResp();
            }
          }
          const peerAllowOpt = options.find(isPeerSingleAllowOpt) || null;
          if (!peerAllowOpt) {
            recordPeerDenied(ctx.run, { callId: toolCallId, tool: pDec.toolCategory, reason: "peer_no_single_allow_option" });
            return rejectResp();
          }
          return { outcome: { outcome: "selected", optionId: peerAllowOpt.optionId } };
        }

        // 2.1：复用 cc-guard 审查敏感操作与人工问题（无守卫放行在交互式 bypass 下跳过全部守卫含设备操控，仍保留人工提问）
        const guardHit = judge(guardPair.tool, guardPair.input);
        const isHumanTool = isAcpHumanTool(toolTitle, toolRaw, rawTitle);
        const isDeviceTool = isAcpDeviceTool(toolTitle, toolRaw, rawTitle) || Boolean(guardHit && /^device:/.test(String(guardHit.cat || "")));
        const isNoGuardInteractive = noGuardBypass() && typeof ctx.askPermission === "function"
          && !ctx.run?.unattended && !(ctx.run?.auto && ctx.run.auto !== "bg");
        if (!ctx.restrictedRun && !safeMode()
          && (ctx.state.permMode === "bypassPermissions" || ctx.permMode === "bypassPermissions")
          && !isHumanTool && (!isDeviceTool || isNoGuardInteractive) && allowOpt && (!guardHit || isNoGuardInteractive)) {
          log(`[agy-acp] 权限自动放行${guardHit || isDeviceTool ? "(无守卫)" : ""}: ${toolTitle} -> ${allowOpt.optionId}`);
          return { outcome: { outcome: "selected", optionId: allowOpt.optionId } };
        }
        if (!ctx.askPermission) {
          return rejectOpt
            ? { outcome: { outcome: "selected", optionId: rejectOpt.optionId } }
            : { outcome: { outcome: "cancelled" } };
        }
        ctx.pendingPermCount++;
        let decision;
        try {
          decision = await ctx.askPermission({
            tool: toolTitle,
            rawName: toolRaw,
            rawTitle,
            kind: toolKind,
            toolCallId: params.toolCall?.toolCallId || params.toolCall?.id || "",
            input: params.toolCall?.rawInput || params.toolCall?.input || params.toolCall || {},
            options,
            hasAlways: !isDeviceTool && !!allowAlwaysOpt,
            ...(guardHit || isDeviceTool ? { guard: guardHit || { cat: "device:control", what: toolTitle } } : {}),
          });
        } finally {
          ctx.pendingPermCount = Math.max(0, ctx.pendingPermCount - 1);
        }
        if (decision && decision.behavior === "allow") {
          const hasAnswers = !!(decision.answers && typeof decision.answers === "object" && !Array.isArray(decision.answers) && Object.keys(decision.answers).length > 0);
          if (hasAnswers) {
            log(`[agy-acp] ⚠️ session/request_permission 不支持传递提问答案，拒绝静默放行: ${toolTitle}`);
            return { outcome: { outcome: "cancelled" } };
          }
          const chosen = pickAcpAllowOption(options, !!decision.always, { allowAlwaysFallback: !ctx.run?.unattended });
          return chosen
            ? { outcome: { outcome: "selected", optionId: chosen.optionId } }
            : { outcome: { outcome: "cancelled" } };
        }
        if (ctx.run && ctx.run.unattended) (ctx.run.denied ||= []).push(toolTitle);
        if (!ctx.turnFinalized && decision?.interrupt && ctx.run) {
          const wasAborted = ctx.run.aborted;
          ctx.run.aborted = true;
          if (!wasAborted) {
            try { ctx.run.cancelAcp?.(); } catch { /* 拒权触发取消失败可忽略 */ }
          }
        }
        return rejectOpt
          ? { outcome: { outcome: "selected", optionId: rejectOpt.optionId } }
          : { outcome: { outcome: "cancelled" } };
      }
      if (method === "elicitation/create") {
        if (ctx.run?.peer) {
          recordPeerDenied(ctx.run, { callId: String(params?.id || ""), tool: "mcp", reason: "peer_mcp_denied" });
          return { action: "decline" };
        }
        return handleAcpElicitation(params, {
          askPermission: ctx.askPermission,
          run: ctx.run,
          log,
          bumpPending: (d) => { ctx.pendingPermCount = Math.max(0, ctx.pendingPermCount + d); },
          labels: buildElicitationLabels(LAST_LANG),
          formatMissingRequired: (missing) => tz("请先填写必填项：{fields}", {
            fields: missing.join(LAST_LANG && !LAST_LANG.startsWith("zh") ? ", " : "、"),
          }),
        });
      }
      throw new Error(`Unsupported ACP client callback: ${method}`);
    },
  };
}

/** 绑定权限模式切换、强降权钩子与 run 取消/强停回调 */
export function attachRunControls(ctx) {
  ctx.permSync ||= createPermSync(ctx.effectivePermMode ?? null, Boolean(ctx.poolEntry?.permSyncDirty));
  // 向 agent 申请切模式；经 per-client permSync 串行化并按 seq 拦截过期完成/拒绝
  ctx.applyMode = (mode) => {
    const ps = ctx.permSync;
    const effectivePrevOf = () => {
      const base = ps.appliedMode || ctx.effectivePermMode || "default";
      return ps.lastSentMode && acpPermRank(ps.lastSentMode) > acpPermRank(base) ? ps.lastSentMode : base;
    };
    const modeId = mapUiModeToAcp(mode, ctx.sessModes?.availableModes);
    if (!modeId) {
      const downgrade = isAcpPermDowngrade(effectivePrevOf(), mode);
      if (ps.appliedMode !== mode || ps.inFlight) {
        ps.seq++;
        ps.dirty = true;
        if (ctx.poolEntry) ctx.poolEntry.permSyncDirty = true;
      }
      if (safeMode() && (downgrade || mode === "default")) {
        if (ctx.turnFinalized) {
          if (ctx.activeSessionId && ctx.client) closeAcpSession(ctx.activeSessionId, { immediate: true, expectedClient: ctx.client });
        } else {
          ctx.canKeep = false;
          ctx.lease?.disallowKeep?.();
          ctx.destroyClient?.({ immediate: true });
        }
      }
      return Promise.resolve(false);
    }
    let prev = ps.appliedMode || ctx.effectivePermMode || "default";
    let downgrade = isAcpPermDowngrade(effectivePrevOf(), mode);
    return dispatchPermSync({
      ps,
      entry: ctx.poolEntry || null,
      targetMode: mode,
      shouldSend: (seq) => {
        if (ctx.turnFinalized) {
          if (seq === ps.seq && (isAcpPermDowngrade(effectivePrevOf(), mode) || safeMode()) && ctx.activeSessionId && ctx.client) {
            closeAcpSession(ctx.activeSessionId, { immediate: true, expectedClient: ctx.client });
          }
          return false;
        }
        return Boolean(ctx.activeSessionId && ctx.client && !ctx.client.closed);
      },
      sendRpc: () => {
        prev = ps.appliedMode || ctx.effectivePermMode || "default";
        downgrade = isAcpPermDowngrade(effectivePrevOf(), mode);
        return ctx.client.request("session/set_mode", { sessionId: ctx.activeSessionId, modeId }, 5000);
      },
      canCommit: () => !ctx.turnFinalized && !ctx.client?.closed,
      onCommit: (applied) => {
        ctx.effectivePermMode = applied;
      },
      onError: (e) => {
        if (ctx.turnFinalized) {
          if ((downgrade || safeMode()) && ctx.activeSessionId && ctx.client) {
            closeAcpSession(ctx.activeSessionId, { immediate: true, expectedClient: ctx.client });
          }
          return;
        }
        if (safeMode() && (downgrade || mode === "default")) {
          ctx.canKeep = false;
          ctx.lease?.disallowKeep?.();
          ctx.emit({ type: "error", message: tz("切换权限模式失败（agent 拒绝了 {mode}）：{msg}", { mode, msg: String(e?.message || e) }) });
          ctx.destroyClient?.({ immediate: true });
          return;
        }
        ctx.permMode = prev;
        ctx.state.permMode = prev;
        if (ctx.run) ctx.run.permMode = prev;
        ctx.emit({ type: "error", kind: "perm_mode_switch_failed", recoverable: true, message: tz("切换权限模式失败（agent 拒绝了 {mode}）：{msg}", { mode, msg: String(e?.message || e) }) });
        ctx.emit({ type: "perm_mode", mode: prev });
      },
    });
  };

  ctx.onForceDowngrade = () => {
    ctx.skipPermsDowngraded = true;
    ctx.canKeep = false;
    ctx.lease.disallowKeep();
    if (ctx.run) ctx.run.aborted = true;
    try { ctx.run?.cancelAcp?.(); } catch { /* 强降权取消失败可忽略 */ }
    ctx.destroyClient({ immediate: true });
  };
  if (ctx.poolEntry) {
    ctx.poolEntry.dropActiveBg = ctx.bgCtrl.dropActiveBg;
    ctx.poolEntry.onForceDowngrade = ctx.onForceDowngrade;
  }

  if (!ctx.run) return;
  const { run } = ctx;
  run.child = ctx.client ? ctx.client.child : null;
  run.preSpawn = !ctx.client;
  if (ctx.reused) {
    run.originRunId = ctx.lease.originRunId;
    run.childStart = ctx.lease?.originStart ?? run.childStart ?? run.turnStartTicks;
  }
  run.dropAcpBg = ctx.bgCtrl.dropActiveBg;
  run.cancelAcp = () => {
    if (!ctx.state.promptSent) {
      ctx.canKeep = false;
      ctx.destroyClient();
      return;
    }
    try { ctx.activePromptGroup?.abort(); } catch { /* 中止提示发送组失败可忽略 */ }
    if (ctx.activeSessionId && ctx.client) ctx.client.notify("session/cancel", { sessionId: ctx.activeSessionId });
    killAcpTurnChildren(ctx, "SIGTERM");
    const esc = setTimeout(() => { if (!ctx.turnFinalized) killAcpTurnChildren(ctx, "SIGKILL"); }, 300);
    esc.unref?.();
  };
  run.forceKillAcp = () => {
    try { ctx.activePromptGroup?.abort(); } catch { /* 中止提示发送组失败可忽略 */ }
    killAcpTurnChildren(ctx, "SIGKILL");
    ctx.canKeep = false;
    ctx.destroyClient({ immediate: true });
  };
  run.forceFinish = () => {
    try { ctx.activePromptGroup?.abort(); } catch { /* 中止提示发送组失败可忽略 */ }
    killAcpTurnChildren(ctx, "SIGKILL");
    try { ctx.persistInterruptedTurn("forced stop"); } catch { /* 强停补写落盘异常可忽略 */ }
    ctx.canKeep = false;
    ctx.destroyClient({ immediate: true });
  };
  run.setMode = (mode) => {
    if (ctx.turnFinalized) return Promise.resolve(false);
    ctx.permMode = mode;
    ctx.state.permMode = mode;
    run.permMode = mode;
    if ((ctx.reused ? !!ctx.poolEntry?.spawnedSkipPerms : (Boolean(ctx.client) && ctx.useSkipPermsFlag)) && mode !== "bypassPermissions") {
      ctx.skipPermsDowngraded = true;
      ctx.lease.disallowKeep();
      if (safeMode()) {
        ctx.canKeep = false;
        run.aborted = true;
        try { run.cancelAcp?.(); } catch { /* 取消安全模式降权进程失败可忽略 */ }
        ctx.destroyClient({ immediate: true });
        return Promise.resolve(true);
      }
    }
    if (ctx.activeSessionId && ctx.client && !ctx.client.closed) return ctx.applyMode(ctx.serverModeOf(mode));
    return Promise.resolve(true);
  };
}

const readAcpStatFields = (p) => {
  try {
    const s = fs.readFileSync(`/proc/${p}/stat`, "utf8");
    const rp = s.lastIndexOf(")");
    return rp >= 0 ? s.slice(rp + 2).split(" ") : null;
  } catch { /* 进程已退出或不可读 */ return null; }
};

/** 在 ACP 派发 prompt 前快照本轮起始 ticks 与既有基线子进程（MCP/前轮后台），防止停止生成时误伤既有进程或漏杀新子孙 */
export function snapshotAcpTurnBaseline(ctx) {
  ctx.turnStartTicks = nowTicks();
  const cPid = ctx.client?.child?.pid;
  const baseMap = new Map();
  if (cPid > 1) {
    for (const pid of descendants(cPid)) {
      if (Number.isInteger(pid) && pid > 1) baseMap.set(pid, readProcStartTicks(pid) || "");
    }
  }
  for (const k of [...(ctx.daemonChildKeys || []), ...(ctx.knownChildKeys || [])]) {
    const raw = String(k || "");
    if (!raw || !isChildKeyAliveFallback(raw)) continue;
    const colon = raw.indexOf(":");
    const pid = Number(colon >= 0 ? raw.slice(0, colon) : raw);
    const ticks = colon >= 0 ? raw.slice(colon + 1) : "";
    if (Number.isInteger(pid) && pid > 1 && !baseMap.has(pid)) {
      baseMap.set(pid, ticks && ticks !== "hidden" ? ticks : (readProcStartTicks(pid) || ""));
    }
  }
  ctx.baselineChildMap = baseMap;
  ctx.baselineChildSet = new Set(baseMap.keys());
  ctx.baselineChildPids = [...baseMap.keys()];
  if (ctx.run) {
    ctx.run.turnStartTicks = ctx.turnStartTicks;
    ctx.run.childStart = ctx.lease?.originStart ?? ctx.run.childStart ?? ctx.turnStartTicks;
    ctx.run.baselineChildPids = ctx.baselineChildPids;
  }
}

/** 清理本轮 ACP 工具产生的子进程/孙进程（含 env -i 与 setsid 脱树进程），保护 agy 主进程、网关祖先链与既有基线子进程 */
export function killAcpTurnChildren(ctx, signal = "SIGTERM") {
  const cPid = ctx.client?.child?.pid;
  const fallbackList = ctx.baselineChildSet instanceof Set
    ? [...ctx.baselineChildSet]
    : (Array.isArray(ctx.baselineChildPids) ? ctx.baselineChildPids : []);
  const baseMap = ctx.baselineChildMap instanceof Map
    ? ctx.baselineChildMap
    : new Map(fallbackList.map((p) => [p, ""]));
  const isBaselineMatch = (p) => {
    if (!baseMap.has(p)) return false;
    const want = baseMap.get(p);
    if (!want) return true;
    const live = readProcStartTicks(p);
    return !live || live === want;
  };
  const liveBasePids = [...baseMap.keys()].filter(isBaselineMatch);
  const protPids = new Set();
  const protPgids = new Set();
  const addProt = (p) => {
    if (!Number.isInteger(p) || p <= 1) return null;
    protPids.add(p);
    protPgids.add(p);
    const f = readAcpStatFields(p);
    if (f && +f[2] > 1) protPgids.add(+f[2]);
    return f;
  };
  for (let p = process.pid, i = 0; p > 1 && i < 64; i++) {
    const f = addProt(p);
    if (!f) break;
    p = +f[1];
  }
  if (cPid > 1) addProt(cPid);
  for (const p of liveBasePids) addProt(p);
  if (cPid > 1) {
    for (const p of descendants(cPid)) {
      if (protPids.has(p) || isBaselineMatch(p)) continue;
      const f = readAcpStatFields(p);
      const g = f ? +f[2] : 0;
      if (g > 1 && !protPgids.has(g)) { try { process.kill(-g, signal); } catch { /* 进程组已退出 */ } }
      try { process.kill(p, signal); } catch { /* 进程已退出 */ }
    }
  }
  const excludePids = cPid > 1 ? [cPid, ...liveBasePids] : (liveBasePids.length ? liveBasePids : null);
  const since = ctx.turnStartTicks ?? ctx.run?.turnStartTicks ?? ctx.run?.childStart ?? null;
  for (const rid of new Set([ctx.run?.id, ctx.lease?.originRunId].filter(Boolean))) {
    killRunProcs(rid, since, { excludePids, signal });
  }
  return cPid > 1 ? descendants(cPid).filter((p) => !protPids.has(p) && !isBaselineMatch(p)).length : 0;
}
