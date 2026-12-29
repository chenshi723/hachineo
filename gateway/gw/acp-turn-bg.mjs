// ─────────────────────────────────────────────────────────────────────
//  acp-turn-bg.mjs —— ACP 活跃回合后台任务控制、子进程归属、轮询观测与超时续期
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { log, tz } from "./config.mjs";
import { buildCapabilities, setLastInit } from "./caps.mjs";
import { publish } from "./bus.mjs";
import { acpAgentDone } from "./agents.mjs";
import {
  emitShellSubDone, killBgChildTree, listAcpChildren,
  readAcpTaskDescriptions, readSubtreeCpuTicks, readTaskLogTail, scanAcpTaskLogs,
} from "./acp-proc.mjs";
import { ACP_DEFAULT_PROMPT_TIMEOUT_MS, ACP_MAX_PROMPT_TIMEOUT_MS } from "./acp-client.mjs";
import { acpToolGroups, appendAgMarkSegment, classifyAcpTool, isAcpMcpTool } from "./acp-events.mjs";
import {
  clearAllBgExpiryTimers, pruneExpiredBgTasks, reconcileBgTasksFromList,
  recordRetiredTaskRef, removeBgTaskAndDependents,
} from "./acp-pool.mjs";
import { clearNonAgentBgTasks, upsertBgTaskItem } from "./acp-bgtasks.mjs";
import { discoverSubagentBindings, reconcileFinishedSubagents, statBgTaskLogs } from "./acp-subagents.mjs";
import { registerBrainParent } from "./agy-usage.mjs";

const normWs = (s) => String(s || "").replace(/\s+/g, " ").trim();

/** 为单轮 ACP 回合构建后台任务控制器（归属、对账、强停、在途观测轮询与超时续期） */
export function createTurnBgController(ctx) {
  let activeBgTimer = null, lastBgProgressAt = 0, toolsIdleSince = 0;

  const clearActiveBgWatch = () => {
    if (activeBgTimer) { clearInterval(activeBgTimer); activeBgTimer = null; }
  };

  const retireTaskRef = (ref) => recordRetiredTaskRef(ctx.retiredTaskIds, ref);
  const retireTaskItem = (item) => {
    if (!item) return;
    retireTaskRef(item.id);
    retireTaskRef(item.taskId);
    retireTaskRef(item.logPath);
  };

  // 按增量快照归属后台任务对应的直接子进程（P1-2 / P1-3）：
  // 仅当自上次快照以来恰好新增 1 个子进程时建立唯一归属；新增 0 个或 >1 个一律 fail-closed（childKey = null），
  // 绝不猜测并污染 daemonChildKeys，避免误豁免正在跑的 shell 或误摘后台任务。
  const attributeBgTaskChild = (item) => {
    if (!item || (item.type !== "shell" && item.type !== "daemon")) return;
    const kids = listAcpChildren(ctx.client?.child?.pid);
    if (!kids) { item.childKey = null; return; }
    const fresh = kids.filter((c) => !ctx.knownChildKeys.has(c.key));
    for (const c of kids) ctx.knownChildKeys.add(c.key);
    if (fresh.length === 1) {
      item.childKey = fresh[0].key;
      if (item.type === "daemon") ctx.daemonChildKeys.add(fresh[0].key);
    } else {
      item.childKey = null;
    }
  };

  const syncBg = () => {
    pruneExpiredBgTasks(ctx.turnScope, ctx.bgTasks);
    const list = [...ctx.bgTasks.values()];
    if (ctx.run) {
      ctx.run.bgList = list;
      ctx.run.bgTasks = list.length;
    }
    ctx.onBgChange?.(list);
  };

  const finishTurnAgentRec = (rec, status, fallbackName = "workflow") => {
    if (!rec || rec.status !== "running") return;
    const agSt = status === "stopped" ? "stopped" : status === "failed" ? "failed" : "done";
    const why = agSt === "stopped" ? "已停止" : agSt === "failed" ? "执行失败" : "已完成";
    rec.status = agSt;
    if (agSt === "stopped" && rec.convId) ctx.state.reportedAgentConvs?.delete(rec.convId.toLowerCase());
    let rf = null;
    const sid = ctx.activeSessionId || ctx.state.sessionId;
    if (ctx.cwd && sid) {
      try {
        rf = acpAgentDone(ctx.cwd, sid, {
          id: rec.id, dir: ctx.state.acpAgentDirs?.get(rec.id) || null,
          name: rec.name || fallbackName, status: agSt, why, report: "", convId: rec.convId || null, logPath: rec.logPath || null,
        });
      } catch { /* 写入子代理报告失败可忽略 */ }
    }
    const agEv = {
      type: "ag", k: "done", id: rec.id, name: rec.name || fallbackName,
      by: rec.by || "main", status: agSt, why, ...(rf ? { file: rf } : {}), at: Date.now(),
    };
    appendAgMarkSegment(ctx.state, agEv);
    ctx.emit(agEv);
  };

  const collectSubagentConvs = () => {
    const out = [];
    const seen = new Set();
    const parentLower = ctx.activeSessionId ? String(ctx.activeSessionId).toLowerCase() : "";
    const add = (cid) => {
      if (!cid || typeof cid !== "string") return;
      const s = cid.trim();
      const sl = s.toLowerCase();
      if (!s || sl === parentLower || seen.has(sl)) return;
      seen.add(sl);
      out.push(s);
      if (ctx.activeSessionId) registerBrainParent(s, ctx.activeSessionId);
    };
    for (const rec of ctx.state.acpAgents?.values() || []) add(rec?.convId);
    for (const c of ctx.state.reportedAgentConvs || []) add(c);
    if (ctx.run && out.length) ctx.run.acpSubagentConvs = out;
    return out;
  };

  const createBgStateCallbacks = () => ({
    onTaskRetire: retireTaskRef,
    onToolSettled: handleToolSettled,
    onTaskFinished: () => {
      if (reconcileFinishedSubagents({
        agents: ctx.state.acpAgents, bgTasks: ctx.bgTasks, poolScope: ctx.turnScope,
        sessionId: ctx.activeSessionId || ctx.state.sessionId, cwd: ctx.cwd,
        agentDirs: ctx.state.acpAgentDirs, reportedConvs: ctx.state.reportedAgentConvs,
        reportedTasks: ctx.state.reportedFinishedTasks, cursor: ctx.subagentScanCursor,
        runId: ctx.run?.id || null,
        emitAg: (agEv) => { appendAgMarkSegment(ctx.state, agEv); ctx.emit(agEv); },
        brainDir: ctx.brainDir,
      })) syncBg();
    },
    onBgAdd: (t) => {
      if (!t || !t.id) return;
      if (t.taskId) retireTaskRef(t.taskId);
      if (t.logPath) retireTaskRef(t.logPath);
      if (/(?:^|\/)task-\d+$/.test(String(t.id))) retireTaskRef(t.id);
      if (t.type === "agent" || t.type === "shell" || t.type === "workflow") toolsIdleSince = 0;
      upsertBgTaskItem(ctx.turnScope, ctx.bgTasks, t, {
        daemonChildKeys: ctx.daemonChildKeys,
        attributeChild: attributeBgTaskChild,
        onExpire: syncBg,
      });
      syncBg();
    },
    onBgRemove: (id, status = "completed", extraCondIds = null) => {
      if (!id) return;
      retireTaskRef(id);
      const onRm = (rm) => {
        retireTaskItem(rm);
        if (status === "stopped" && rm?.toolId) (ctx.state.stoppedBgToolIds ||= new Set()).add(rm.toolId);
        emitShellSubDone(rm, status, ctx.emit);
        if (rm?.type === "workflow") finishTurnAgentRec(ctx.state.acpAgents?.get(rm.id), status, "workflow");
      };
      if (removeBgTaskAndDependents(ctx.turnScope, ctx.bgTasks, id, onRm, extraCondIds)) { toolsIdleSince = 0; syncBg(); }
    },
    onBgClearTasks: () => {
      const changed = clearNonAgentBgTasks(ctx.turnScope, ctx.bgTasks, (k, v, isTaskWorkflow) => {
        retireTaskRef(k);
        retireTaskItem(v);
        emitShellSubDone(v, "completed", ctx.emit);
        if (isTaskWorkflow) finishTurnAgentRec(ctx.state.acpAgents?.get(k), "done", "workflow");
      });
      if (changed) syncBg();
    },
    onBgReconcileTasks: (outText) => {
      const onRm = (rm) => {
        retireTaskItem(rm);
        emitShellSubDone(rm, "completed", ctx.emit);
        if (rm?.type === "workflow") finishTurnAgentRec(ctx.state.acpAgents?.get(rm.id), "done", "workflow");
      };
      if (reconcileBgTasksFromList(ctx.turnScope, ctx.bgTasks, outText, onRm)) syncBg();
    },
    onCommands: (cmds) => {
      const names = [];
      const meta = {};
      for (const c of cmds) {
        const n = String(c?.name || "").replace(/^\//, "").trim();
        if (!n) continue;
        names.push(n);
        meta[n] = { description: String(c?.description || "").trim(), input: c?.input || null };
      }
      if (names.length) {
        setLastInit({ slash_commands: names, slash_command_meta: meta });
        const caps = buildCapabilities();
        publish({ type: "caps_updated", slashCommands: caps.slashCommands, version: caps.version, tier: caps.tier });
      }
    },
  });

  const dropActiveBg = (tid) => {
    let removed = false;
    const poolScope = ctx.activeSessionId ? `pool:${ctx.activeSessionId}` : "";
    const parentPid = ctx.client?.child?.pid;
    const killShellItem = (item) => {
      if (item && (item.type === "shell" || item.type === "daemon") && typeof item.childKey === "string" && item.childKey.length > 0) {
        try { killBgChildTree(parentPid, item.childKey); } catch { /* 终止已退出后台子进程树失败可忽略 */ }
      }
    };
    const clearToolBgRef = (rm) => {
      const t = rm?.toolId ? ctx.state.tools.get(rm.toolId) : null;
      if (t) t.bgTaskId = null;
    };
    if (tid) {
      const sid = String(tid);
      retireTaskRef(sid);
      const matchItem = (x) => {
        if (!x) return false;
        const a = String(x.id || ""), b = String(x.taskId || "");
        return a === sid || b === sid || (!sid.includes("/") && (a.endsWith("/" + sid) || b.endsWith("/" + sid)));
      };
      const item = ctx.bgTasks.get(sid) || ctx.poolEntry?.bgTasks?.get(sid)
        || [...ctx.bgTasks.values(), ...(ctx.poolEntry?.bgTasks?.values() || [])].find(matchItem) || null;
      killShellItem(item);
      if (item) {
        ctx.turnNudgedBgTasks.add(item.id);
        if (item.taskId) ctx.turnNudgedBgTasks.add(item.taskId);
        retireTaskItem(item);
      }
      const rec = ctx.state.acpAgents?.get(item?.id || sid) || ctx.state.acpAgents?.get(sid) || null;
      if (rec && rec.status === "running" && (!item || item.type === "agent" || item.type === "workflow")) {
        finishTurnAgentRec(rec, "stopped", "agent");
        removed = true;
      }
      const notified = new Set();
      const onStopShell = (rm) => {
        retireTaskItem(rm);
        clearToolBgRef(rm);
        if (!rm?.toolId || notified.has(rm.toolId)) return;
        notified.add(rm.toolId);
        (ctx.state.stoppedBgToolIds ||= new Set()).add(rm.toolId);
        emitShellSubDone(rm, "stopped", ctx.emit);
      };
      const extraIds = rec?.convId ? [rec.convId] : null;
      if (removeBgTaskAndDependents(ctx.turnScope, ctx.bgTasks, sid, onStopShell, extraIds)) removed = true;
      if (ctx.poolEntry?.bgTasks && ctx.poolEntry.bgTasks !== ctx.bgTasks
        && removeBgTaskAndDependents(poolScope, ctx.poolEntry.bgTasks, sid, onStopShell, extraIds)) removed = true;
    } else {
      for (const item of ctx.bgTasks.values()) {
        killShellItem(item);
        clearToolBgRef(item);
        ctx.turnNudgedBgTasks.add(item.id);
        if (item.taskId) ctx.turnNudgedBgTasks.add(item.taskId);
        retireTaskItem(item);
        if (item?.toolId) (ctx.state.stoppedBgToolIds ||= new Set()).add(item.toolId);
        emitShellSubDone(item, "stopped", ctx.emit);
      }
      if (ctx.poolEntry?.bgTasks && ctx.poolEntry.bgTasks !== ctx.bgTasks) {
        for (const item of ctx.poolEntry.bgTasks.values()) retireTaskItem(item);
      }
      for (const rec of ctx.state.acpAgents?.values() || []) {
        if (rec && rec.status === "running") {
          finishTurnAgentRec(rec, "stopped", "agent");
          removed = true;
        }
      }
      if (ctx.bgTasks.size > 0 || ctx.poolEntry?.bgTasks?.size > 0) removed = true;
      clearAllBgExpiryTimers(ctx.turnScope);
      if (poolScope) clearAllBgExpiryTimers(poolScope);
      ctx.bgTasks.clear();
      if (ctx.poolEntry?.bgTasks && ctx.poolEntry.bgTasks !== ctx.bgTasks) ctx.poolEntry.bgTasks.clear();
    }
    if (removed) syncBg();
    return removed;
  };

  const isActiveNonPersistentBg = (t, now) => Boolean(
    t && (t.type === "agent" || t.type === "workflow" || t.type === "shell" || (t.oneShot && t.expiresAt > now)),
  );
  const isExecOrWorkflowTool = (t) => {
    if (!t || t.done) return false;
    const c = classifyAcpTool(t.name, t.input, t.output);
    return c === "run_command" || c === "run_workflow" || acpToolGroups(t.name, t.kind).has("__exec__");
  };

  const hasActiveChildWork = () => [...ctx.bgTasks.values()].some((t) => t && (t.type === "shell" || t.type === "workflow" || t.type === "agent"))
    || [...(ctx.state.acpAgents?.values() || [])].some((r) => r && r.status === "running");

  function promoteIdleChildrenToDaemon() {
    if ([...ctx.state.tools.values()].some((t) => t && !t.done) || hasActiveChildWork()) return;
    const liveKids = listAcpChildren(ctx.client?.child?.pid);
    if (!liveKids) return;
    for (const c of liveKids) { ctx.knownChildKeys.add(c.key); ctx.daemonChildKeys.add(c.key); }
  }

  function handleToolSettled(tool) {
    if ([...ctx.state.tools.values()].some((t) => t && !t.done) || hasActiveChildWork()) { toolsIdleSince = 0; return; }
    toolsIdleSince = Date.now();
    if (isAcpMcpTool(tool)) promoteIdleChildrenToDaemon();
  }

  const snapshotBaseChildren = () => {
    ctx.turnBaseChildKeys = new Set();
    const baseKids = listAcpChildren(ctx.client?.child?.pid);
    if (!baseKids) return;
    const activeWorkKeys = new Set();
    let hasUnattributedWork = [...(ctx.state.acpAgents?.values() || [])].some((r) => r && r.status === "running");
    for (const t of ctx.bgTasks.values()) {
      if (!t || (t.type !== "shell" && t.type !== "workflow" && t.type !== "agent")) continue;
      if (t.type !== "agent" && typeof t.childKey === "string" && t.childKey) activeWorkKeys.add(t.childKey);
      else hasUnattributedWork = true;
    }
    for (const c of baseKids) {
      ctx.knownChildKeys.add(c.key);
      if (activeWorkKeys.has(c.key) || (ctx.reused && hasUnattributedWork)) continue;
      ctx.turnBaseChildKeys.add(c.key);
      if (!ctx.reused) ctx.daemonChildKeys.add(c.key);
    }
  };

  const buildPromptTimeoutCfg = () => {
    lastBgProgressAt = 0;
    const childCpuTracker = new Map();
    const effIdleMs = ctx.idleTimeoutMs > 0 ? ctx.idleTimeoutMs : ACP_DEFAULT_PROMPT_TIMEOUT_MS;
    // P1-10：不再把 bgExtendWindowMs 硬截顶在 5 分钟（导致安静跑超 5 分钟的长子代理/构建任务在 30 分钟检测点被误杀）
    const bgExtendWindowMs = Math.max(effIdleMs, 1000);
    if (ctx.timeoutMs > 0) return { timeoutMs: ctx.timeoutMs };
    return {
      idleTimeoutMs: effIdleMs,
      maxTotalMs: ACP_MAX_PROMPT_TIMEOUT_MS,
      shouldExtend: () => {
        if (ctx.pendingPermCount > 0 || ctx.run?.perms?.size > 0) return true;
        const now = Date.now();
        const hasBg = [...ctx.bgTasks.values()].some((t) => isActiveNonPersistentBg(t, now))
          || [...(ctx.state.acpAgents?.values() || [])].some((r) => r && r.status === "running");
        if (hasBg) {
          for (const t of ctx.bgTasks.values()) if (t?.oneShot && t.expiresAt > now) return true;
          if (lastBgProgressAt > 0 && now - lastBgProgressAt < bgExtendWindowMs) return true;
          if (ctx.bgTasks.size > 0) {
            const sr = statBgTaskLogs({ bgTasks: ctx.bgTasks, acpAgents: ctx.state.acpAgents, activeSessionId: ctx.activeSessionId, brainDir: ctx.brainDir, now });
            if (sr.progressed) { lastBgProgressAt = now; return true; }
          }
        }
        const hasShellOrWfBg = [...ctx.bgTasks.values()].some((t) => t && (t.type === "shell" || t.type === "workflow"));
        const hasInflightExecOrWf = [...ctx.state.tools.values()].some(isExecOrWorkflowTool);
        if (hasShellOrWfBg || hasInflightExecOrWf) {
          const liveKids = listAcpChildren(ctx.client?.child?.pid);
          const workKids = liveKids ? liveKids.filter((c) => !ctx.daemonChildKeys.has(c.key) && !ctx.turnBaseChildKeys?.has(c.key)) : [];
          const liveWorkKeys = new Set(workKids.map((c) => c.key));
          for (const k of [...childCpuTracker.keys()]) if (!liveWorkKeys.has(k)) childCpuTracker.delete(k);
          let activeWork = false;
          const rpcAt = ctx.state.lastRpcAt || 0;
          for (const c of workKids) {
            const curTicks = readSubtreeCpuTicks(c.pid);
            const prev = childCpuTracker.get(c.key);
            if (!prev) {
              childCpuTracker.set(c.key, { ticks: curTicks, idleWindows: 0, lastBgAt: lastBgProgressAt, lastRpcAt: rpcAt });
              activeWork = true;
              continue;
            }
            const cpuGrew = curTicks >= 0 && prev.ticks >= 0 && curTicks > prev.ticks;
            if (cpuGrew || lastBgProgressAt > prev.lastBgAt || rpcAt > prev.lastRpcAt) {
              if (curTicks >= 0) prev.ticks = curTicks;
              prev.idleWindows = 0; prev.lastBgAt = lastBgProgressAt; prev.lastRpcAt = rpcAt;
              activeWork = true;
            } else {
              if (curTicks >= 0 && prev.ticks >= 0 && curTicks < prev.ticks) prev.ticks = curTicks;
              prev.idleWindows += 1;
              if (prev.idleWindows <= 1) activeWork = true;
            }
          }
          if (activeWork) return true;
        }
        return false;
      },
    };
  };

  const startActiveBgWatch = () => {
    const turnStartMs = Date.now();
    // 冷启新进程（非复用且无遗留活跃子代理）先将 subagentScanCursor 对齐到父会话 transcript.jsonl 当前 EOF，
    // 彻底杜绝重启 / 空闲回收后把旧轮次已完工子代理误绑给本轮新派子代理（P0-2）
    if (!ctx.reused && ctx.activeSessionId && ctx.brainDir && ctx.subagentScanCursor.offset === 0 && !(ctx.state.acpAgents?.size > 0)) {
      try {
        const pLog = path.join(ctx.brainDir, String(ctx.activeSessionId), ".system_generated", "logs", "transcript.jsonl");
        const pSt = fs.statSync(pLog);
        if (pSt.isFile() && pSt.size > 0) ctx.subagentScanCursor.offset = ctx.subagentScanCursor.wfOffset = pSt.size;
      } catch { /* 父会话转录本尚未落盘时保持 0 偏移 */ }
    }
    const preTurnLogs = new Map();
    for (const l of scanAcpTaskLogs(ctx.activeSessionId, ctx.brainDir, 0)) {
      preTurnLogs.set(l.shortId, { size: l.size, mtimeMs: l.mtimeMs });
    }
    let lastBgSyncAt = 0;
    let bgSyncDirty = false;
    let lastBgPhaseKey = "";
    let lastBgPhaseAt = 0;
    let inflightGoneSince = 0;
    let stallWarned = false;
    ctx.state.lastRpcAt = turnStartMs;

    const bindSilentTaskLogs = (pendingTools, now) => {
      const unboundTools = pendingTools.filter((t) => {
        if (t.bgTaskId) return false;
        const k = classifyAcpTool(t.name, t.input, t.output);
        return k === "run_command" || k === "run_workflow";
      });
      if (!unboundTools.length) return false;
      const logs = scanAcpTaskLogs(ctx.activeSessionId, ctx.brainDir, turnStartMs);
      const boundIds = new Set([...ctx.bgTasks.keys(), ...[...ctx.state.tools.values()].map((t) => t.bgTaskId).filter(Boolean)]);
      const freshLogs = logs.filter((l) => (
        !boundIds.has(l.fullId) && !boundIds.has(l.shortId)
        && !ctx.retiredTaskIds.has(l.fullId) && !ctx.retiredTaskIds.has(l.shortId)
        && !preTurnLogs.has(l.shortId)
      ));
      if (!freshLogs.length) return false;
      const taskDescs = readAcpTaskDescriptions(ctx.activeSessionId, ctx.brainDir);
      const isTimeEligible = (l, t) => l.mtimeMs >= ((Number(t?.startedAt) || turnStartMs) - 2000);
      const matchesWantDesc = (t, wantNorm) => {
        const inp0 = t.input && typeof t.input === "object" ? t.input : {};
        const title0 = t.rawTitle && !/^(?:run\s+)?(?:run_command|run_workflow|manage_task|schedule)$/i.test(String(t.rawTitle).trim()) ? t.rawTitle : "";
        return [inp0.CommandLine, inp0.Description, inp0.description, inp0.toolSummary, inp0.command, inp0.ScriptPath, title0]
          .some((v) => typeof v === "string" && v.trim() && normWs(v) === wantNorm);
      };
      const pickDue = (list) => list.map((t) => {
        const kTool = classifyAcpTool(t.name, t.input, t.output);
        const waitMs = Number(t.input?.WaitMsBeforeAsync);
        const threshold = Number.isFinite(waitMs) && waitMs > 0 ? Math.min(waitMs, 10000) : (kTool === "run_workflow" ? 200 : 10000);
        const started = t.startedAt || turnStartMs;
        return { t, dueAt: started + threshold, ok: now - started >= threshold };
      }).filter((x) => x.ok).sort((a, b) => a.dueAt - b.dueAt);

      let boundAny = false;
      const bindLogToTool = (l, cand) => {
        const k = classifyAcpTool(cand.name, cand.input, cand.output);
        const inp = cand.input && typeof cand.input === "object" ? cand.input : {};
        const titleCmd = String(cand.name || "").replace(/^run\s+/i, "").trim();
        const desc = String(
          inp.toolSummary || inp.description || inp.Description || inp.CommandLine
          || (titleCmd && titleCmd.toLowerCase() !== "run_command" ? titleCmd : "")
          || l.shortId,
        ).trim().slice(0, 80);
        cand.bgTaskId = l.fullId;
        cand.logPath = l.logPath;
        cand.status = "background";
        retireTaskRef(l.fullId);
        retireTaskRef(l.shortId);
        const isWf = k === "run_workflow";
        ctx.state.onBgAdd({
          id: isWf ? cand.id : l.fullId,
          ...(isWf ? { taskId: l.fullId } : {}),
          type: isWf ? "workflow" : (inp.IsDaemon ? "daemon" : "shell"),
          desc,
          toolId: cand.id,
          logPath: l.logPath,
          observable: true,
          startedAt: cand.startedAt || now,
          lastActiveAt: Math.floor(l.mtimeMs) || now,
          bytes: l.size,
        });
        if (isWf || !inp.IsDaemon) lastBgProgressAt = now;
        boundAny = true;
      };

      const fallbackLogs = [];
      for (const l of freshLogs) {
        const freeTools = unboundTools.filter((t) => !t.bgTaskId && isTimeEligible(l, t));
        const wantDesc = taskDescs?.get(l.shortId) || "";
        if (!wantDesc) { fallbackLogs.push(l); continue; }
        if (!freeTools.length) continue;
        const cand = freeTools.find((t) => matchesWantDesc(t, normWs(wantDesc))) || null;
        if (cand) bindLogToTool(l, cand);
      }
      for (const l of fallbackLogs) {
        const freeTools = unboundTools.filter((t) => !t.bgTaskId && isTimeEligible(l, t));
        if (!freeTools.length) continue;
        const cand = freeTools.length === 1 ? freeTools[0] : (pickDue(freeTools)[0]?.t || null);
        if (cand) bindLogToTool(l, cand);
      }
      return boundAny;
    };

    const pollActiveBg = () => {
      if (!ctx.state.promptSent || !ctx.activeSessionId || !ctx.client || ctx.client.closed) { clearActiveBgWatch(); return; }
      const now = Date.now();
      const pendingTools = [...ctx.state.tools.values()].filter((t) => !t.done);
      if (pendingTools.length || hasActiveChildWork()) toolsIdleSince = 0;
      else if (ctx.state.tools.size > 0) {
        if (!toolsIdleSince) toolsIdleSince = now;
        if (now - toolsIdleSince >= 2000) promoteIdleChildrenToDaemon();
      }
      if (!pendingTools.length && !ctx.bgTasks.size && !(ctx.state.acpAgents?.size > 0) && !lastBgPhaseKey) return;
      let bgMetaChanged = false;
      let forceSync = false;

      if (bindSilentTaskLogs(pendingTools, now)) forceSync = true;

      if ((ctx.state.acpAgents?.size > 0 || ctx.bgTasks.size > 0) && discoverSubagentBindings({
        sessionId: ctx.activeSessionId, brainDir: ctx.brainDir, agents: ctx.state.acpAgents,
        byConv: ctx.state.acpAgentsByConv, bgTasks: ctx.bgTasks, cursor: ctx.subagentScanCursor,
        reportedTasks: ctx.state.reportedFinishedTasks,
      })) { bgMetaChanged = true; forceSync = true; }
      if (ctx.state.acpAgents?.size > 0 || ctx.state.reportedAgentConvs?.size > 0) collectSubagentConvs();

      const statRes = statBgTaskLogs({
        bgTasks: ctx.bgTasks, acpAgents: ctx.state.acpAgents, activeSessionId: ctx.activeSessionId,
        brainDir: ctx.brainDir, now,
        onObserved: (item, lp, st, grew) => {
          if (!item.toolId) return;
          const tool = ctx.state.tools.get(item.toolId);
          if (tool && !tool.done && (grew || tool._lastTailBytes == null)) {
            const tail = item.type === "agent" ? "" : readTaskLogTail(lp, 4096);
            if (tail) tool._bgTail = tail;
            tool._lastTailBytes = st.size;
            tool.status = "background";
            ctx.emit({
              type: "tool_update", id: tool.id, name: tool.name, input: tool.input,
              status: "background", bgTaskId: item.id, logPath: lp, observable: true,
              bytes: st.size, lastActiveAt: item.lastActiveAt, ...(tail ? { output: tail } : {}),
            });
          }
        },
      });
      if (statRes.changed) bgMetaChanged = true;
      if (statRes.forceSync) forceSync = true;
      if (statRes.progressed) lastBgProgressAt = now;

      if ((ctx.state.acpAgents?.size > 0 || (ctx.bgTasks.size > 0 && ctx.state.reportedFinishedTasks?.size > 0)) && reconcileFinishedSubagents({
        agents: ctx.state.acpAgents, bgTasks: ctx.bgTasks, poolScope: ctx.turnScope, sessionId: ctx.activeSessionId,
        cwd: ctx.cwd, agentDirs: ctx.state.acpAgentDirs, reportedConvs: ctx.state.reportedAgentConvs,
        reportedTasks: ctx.state.reportedFinishedTasks, cursor: ctx.subagentScanCursor, runId: ctx.run?.id || null,
        emitAg: (agEv) => { appendAgMarkSegment(ctx.state, agEv); ctx.emit(agEv); }, brainDir: ctx.brainDir, now,
      })) { bgMetaChanged = true; forceSync = true; }

      if (bgMetaChanged) bgSyncDirty = true;
      if (bgSyncDirty && (forceSync || now - lastBgSyncAt >= 4000)) {
        bgSyncDirty = false;
        lastBgSyncAt = now;
        syncBg();
      }

      if ((ctx.state.lastPhaseResetAt || 0) > lastBgPhaseAt || (ctx.state.lastOutputAt || 0) > lastBgPhaseAt) lastBgPhaseKey = "";
      const list = [...ctx.bgTasks.values()];
      const activePhaseTasks = list.filter((x) => x && x.type !== "daemon" && !(x.type === "monitor" && !x.oneShot));
      if (activePhaseTasks.length > 0 && (!ctx.state.lastOutputAt || now - ctx.state.lastOutputAt >= 1500)) {
        const totalBytes = activePhaseTasks.reduce((acc, x) => acc + (Number(x.bytes) || 0), 0);
        const silentCandidates = activePhaseTasks.filter((x) => x && !x.oneShot && x.type !== "daemon" && x.type !== "monitor" && x.observable && Number(x.lastActiveAt) > 0);
        const newestActive = silentCandidates.reduce((acc, x) => Math.max(acc, Number(x.lastActiveAt) || 0), 0);
        const silentEligible = silentCandidates.length > 0 && newestActive > 0;
        const silentBucket = silentEligible && now - newestActive >= 60000 ? Math.floor((now - newestActive) / 60000) : 0;
        const activeTick = silentEligible ? Math.floor(newestActive / 15000) : 0;
        const pKeyNow = `${activePhaseTasks.length}|${Math.floor(totalBytes / 4096)}|${silentEligible ? 1 : 0}|${silentBucket}|${activeTick}|${activePhaseTasks[0]?.desc || ""}`;
        if (pKeyNow !== lastBgPhaseKey) {
          lastBgPhaseKey = pKeyNow;
          lastBgPhaseAt = now;
          ctx.emit({
            type: "phase", phase: "bg", count: activePhaseTasks.length, bytes: totalBytes,
            silentEligible, lastActiveAt: silentEligible ? newestActive : 0,
            desc: String(activePhaseTasks[0]?.desc || "").slice(0, 80),
          });
        }
      } else if (activePhaseTasks.length === 0 && lastBgPhaseKey) {
        lastBgPhaseKey = "";
        lastBgPhaseAt = now;
        if (!ctx.state.lastOutputAt || now - ctx.state.lastOutputAt >= 1500) ctx.emit({ type: "phase", phase: "wait" });
      }

      const trackedShells = list.filter((t) => t && t.type === "shell" && typeof t.childKey === "string" && t.childKey.length > 0);
      const hasOtherActiveBg = list.some((t) => t && (t.type === "agent" || t.type === "workflow" || (t.oneShot && t.expiresAt > now)));
      if (trackedShells.length > 0 && !hasOtherActiveBg && ctx.inflightStallWarnMs > 0) {
        let probe = null;
        try {
          probe = ctx.probeBgShell(ctx.client.child?.pid, {
            daemonChildKeys: ctx.daemonChildKeys, sessionId: ctx.activeSessionId,
            tasks: trackedShells, brainDir: ctx.brainDir, isPidAlive: ctx.isPidAlive,
          });
        } catch {
          probe = { active: true, reason: "probe-err" };
        }
        if (probe && !probe.active) {
          if (!inflightGoneSince) inflightGoneSince = now;
          const goneMs = now - inflightGoneSince;
          const quietRpc = now - Math.max(ctx.state.lastRpcAt || turnStartMs, ctx.state.lastOutputAt || 0);
          if (!stallWarned && goneMs >= ctx.inflightStallWarnMs && quietRpc >= ctx.inflightStallWarnMs) {
            stallWarned = true;
            const dur = goneMs >= 60000 ? `${Math.round(goneMs / 60000)}m` : `${Math.round(goneMs / 1000)}s`;
            log(`[agy-acp] 在途后台 shell 子进程已全部退出但 session/prompt 静默 ${dur}（${ctx.activeSessionId.slice(0, 8)}）`);
            ctx.emit({ type: "note", key: "acp-bg-stalled", text: tz("后台命令已退出，引擎逾 {d} 未响应；可点停止或直接发新消息。", { d: dur }) });
          }
        } else {
          inflightGoneSince = 0;
          stallWarned = false;
        }
      } else {
        inflightGoneSince = 0;
      }
    };

    const effActivePollMs = Math.max(50, Number(ctx.activeBgPollMs) || 2000);
    activeBgTimer = setInterval(pollActiveBg, effActivePollMs);
    activeBgTimer.unref?.();
  };

  return {
    retireTaskRef, retireTaskItem, attributeBgTaskChild, syncBg, finishTurnAgentRec, collectSubagentConvs,
    createBgStateCallbacks, dropActiveBg, snapshotBaseChildren, buildPromptTimeoutCfg, startActiveBgWatch, clearActiveBgWatch,
  };
}
