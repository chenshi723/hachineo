// ─────────────────────────────────────────────────────────────────────
//  acp-subagents.mjs —— 子代理转录本发现、完工对账与后台任务日志观测
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { publish } from "./bus.mjs";
import { acpAgentDone } from "./agents.mjs";
import { UUID_EXACT_RE, UUID_IN_STR_RE, countFailedInvokeSubagents, emitShellSubDone, fileUriToLocalPath, firstLineOf, isTranscriptInboundMsg, readTranscriptTail } from "./acp-proc.mjs";
import { collectPendingChildConvs, scanSubagentChildConvs, statDescendantTranscriptActivity } from "./acp-bgtasks.mjs";
import { removeBgTaskAndDependents } from "./acp-pool.mjs";
import { registerBrainParent } from "./agy-usage.mjs";
import { discoverWorkflowBindings, findFinishedShellTasks, isSubagentWorkflowCallAsync, matchFinishedWorkflow } from "./acp-workflows.mjs";

/** 从子代理已解析的尾部 transcript 帧提取真实汇报摘要与正文（用于 ag:done why 与 report.md） */
function extractSubagentReport(parsed, parentSessionId = "") {
  if (!Array.isArray(parsed) || !parsed.length) return { why: "已完成", report: "" };
  const wantParent = String(parentSessionId || "").trim().toLowerCase();
  const stripJsonQuotes = (v) => {
    const s = String(v ?? "");
    if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) {
      try { const p = JSON.parse(s); if (typeof p === "string") return p; } catch {}
      return s.slice(1, -1);
    }
    return s;
  };
  let msgReport = "";
  let finalText = "";
  for (let i = parsed.length - 1; i >= 0; i--) {
    const step = parsed[i];
    if (!step || step.type !== "PLANNER_RESPONSE") continue;
    if (!finalText && typeof step.content === "string" && step.content.trim()) {
      finalText = step.content.trim();
    }
    if (!msgReport && Array.isArray(step.tool_calls)) {
      for (let j = step.tool_calls.length - 1; j >= 0; j--) {
        const tc = step.tool_calls[j];
        if (String(tc?.name || "").trim().toLowerCase() !== "send_message") continue;
        const recip = String(tc?.args?.Recipient ?? tc?.arguments?.Recipient ?? "").replace(/^"|"$/g, "").trim().toLowerCase();
        if (wantParent && recip !== wantParent) continue;
        const body = stripJsonQuotes(tc?.args?.Message ?? tc?.arguments?.Message ?? "").trim();
        if (body) { msgReport = body; break; }
      }
    }
    if (msgReport && finalText) break;
  }
  const report = msgReport || finalText || "";
  const why = firstLineOf(finalText || msgReport, 80) || "已完成";
  return { why, report };
}

/** 轻量读取子代理 transcript.jsonl 尾部（64KB→256KB→2MB 自适应），确定性判断该子代理是否已交卷闲置（C-09 + P1-01~04）：
 *  1) 兼容 send_message resume 空窗保护与尾部未写完半行拦截（hasIncompleteTail）；
 *  2) 自动跳过尾部 SYSTEM/CHECKPOINT，!last 兜底亦必须先通过增量扫描与后代树活性核验；
 *  3) 预置 seen={effConv, wantParentLower} 防止祖先回环死锁，并对本轮非父 send_message / invoke_subagent 递归收敛。 */
export function isSubagentTranscriptIdle(logPath, parentSessionId = "", reportedConvs = null, {
  convId = "", now = Date.now(), quietMs = 3000, resumedAt = 0, resumedSize = -1, resumedMtimeMs = 0, depth = 0, visited = null, _out = null,
} = {}) {
  // 兼容旧单测传参形式 isSubagentTranscriptIdle(subId, { brainDir, parentSessionId, now })
  if (parentSessionId && typeof parentSessionId === "object") {
    const o = parentSessionId;
    const resolved = o.brainDir && logPath && !path.isAbsolute(String(logPath))
      ? path.join(o.brainDir, String(logPath), ".system_generated", "logs", "transcript.jsonl")
      : logPath;
    return isSubagentTranscriptIdle(resolved, o.parentSessionId || "", o.reportedConvs || null, {
      convId: o.convId || "", now: o.now ?? Date.now(), quietMs: o.quietMs ?? 3000,
      resumedAt: o.resumedAt || 0, resumedSize: o.resumedSize ?? -1, resumedMtimeMs: o.resumedMtimeMs || 0,
    });
  }
  if (!logPath || typeof logPath !== "string") return false;
  const tailRes = readTranscriptTail(logPath);
  if (!tailRes) return false;
  const { st, parsed, hasIncompleteTail } = tailRes;

  // send_message 重派空窗保护与未落盘半行拦截：绝不认上一轮尾帧或未写完的新帧
  if (resumedAt > 0 && resumedSize >= 0 && st.size <= resumedSize && st.mtimeMs <= resumedMtimeMs + 50) return false;
  if (hasIncompleteTail) return false;

  const effConv = String(convId || (UUID_IN_STR_RE.exec(logPath)?.[1] || "")).toLowerCase();
  const wantParent = String(parentSessionId || "").trim();
  const wantParentLower = wantParent.toLowerCase();
  const seen = new Set(visited || []);
  if (effConv) seen.add(effConv);
  if (wantParentLower) seen.add(wantParentLower);

  let hasReported = false;
  if (effConv && reportedConvs && reportedConvs.size > 0) {
    hasReported = reportedConvs.has(effConv) || [...reportedConvs].some((c) => String(c).toLowerCase() === effConv);
  }

  const verifyDescendantsAndTasks = ({ turnMsgTargets = null, turnSpawnedConvs = null, parsedEndIdx = -1, selfRefTs = 0 } = {}) => {
    const scanned = scanSubagentChildConvs(logPath, effConv, wantParentLower);
    const bad = { ok: false, maxChildActivityTs: 0, scanned };
    if (scanned.incomplete || scanned.pendingBgTasks.length > 0) return bad;
    const mustVerify = new Map();
    for (const [cid, ts] of turnMsgTargets || []) {
      if (!seen.has(cid)) mustVerify.set(cid, Math.max(mustVerify.get(cid) || 0, ts || 0));
    }
    for (const [cid, ts] of turnSpawnedConvs || []) {
      if (!seen.has(cid)) mustVerify.set(cid, Math.max(mustVerify.get(cid) || 0, ts || 0));
    }
    for (const cid of mustVerify.keys()) if (!UUID_EXACT_RE.test(cid)) return bad;
    const childIds = new Set([
      ...scanned.childConvs,
      ...(parsedEndIdx >= 0 ? collectPendingChildConvs(parsed, parsedEndIdx, effConv, wantParentLower) : []),
      ...mustVerify.keys(),
    ]);
    for (const s of seen) childIds.delete(s);
    if (!childIds.size) return { ok: true, maxChildActivityTs: 0, scanned };
    if (depth >= 5) return { ok: mustVerify.size === 0, maxChildActivityTs: 0, scanned };
    const mBrain = /^(.*)[/\\][0-9a-f-]{36}[/\\]\.system_generated[/\\]logs[/\\]transcript\.jsonl$/i.exec(logPath);
    if (!mBrain) return { ok: mustVerify.size === 0, maxChildActivityTs: 0, scanned };
    let maxChildActivityTs = 0;
    for (const childCid of childIds) {
      const childLog = path.join(mBrain[1], childCid, ".system_generated", "logs", "transcript.jsonl");
      let childSt = null;
      try { const s = fs.statSync(childLog); if (s.isFile()) childSt = s; } catch { /* 子转录本尚未落盘 */ }
      if (!childSt) {
        if (mustVerify.has(childCid)) return bad;
        continue;
      }
      const dispatchTs = Math.max(scanned.childDispatchAt?.get(childCid) || 0, mustVerify.get(childCid) || 0);
      const childMeta = { activityTs: 0, replyToParentTs: 0 };
      if (!isSubagentTranscriptIdle(childLog, effConv, null, { convId: childCid, now, quietMs, resumedAt: dispatchTs, depth: depth + 1, visited: seen, _out: childMeta })) return bad;
      if (selfRefTs > 0 && childMeta.replyToParentTs > selfRefTs) return bad;
      if (childMeta.activityTs > maxChildActivityTs) maxChildActivityTs = childMeta.activityTs;
    }
    return { ok: true, maxChildActivityTs, scanned };
  };

  // 跳过尾部自动压缩 CHECKPOINT 帧，定位最后一条实质帧
  let lastIdx = parsed.length - 1;
  while (lastIdx >= 0 && parsed[lastIdx]?.type === "CHECKPOINT" && parsed[lastIdx]?.source === "SYSTEM") lastIdx--;
  const last = lastIdx >= 0 ? parsed[lastIdx] : null;
  if (!last) {
    if (!hasReported || now - st.mtimeMs < quietMs || (resumedAt > 0 && st.mtimeMs <= resumedAt)) return false;
    const v = verifyDescendantsAndTasks({ selfRefTs: st.mtimeMs });
    if (!v.ok) return false;
    if (_out) { _out.activityTs = Math.max(st.mtimeMs, v.maxChildActivityTs); _out.replyToParentTs = v.scanned.lastReplyToParentTs || 0; }
    return true;
  }
  if (last.source !== "MODEL" || last.type !== "PLANNER_RESPONSE" || last.status !== "DONE") return false;
  if (Array.isArray(last.tool_calls) && last.tool_calls.length > 0) return false;

  const tsRaw = last.timestamp || last.created_at || last.updated_at || "";
  const parsedTs = tsRaw ? Date.parse(tsRaw) : NaN;
  const refTs = Number.isFinite(parsedTs) ? parsedTs : st.mtimeMs;
  if (resumedAt > 0 && refTs < resumedAt - 500) return false;

  let turnStart = 0;
  for (let i = lastIdx; i >= 0; i--) {
    if (isTranscriptInboundMsg(parsed[i])) { turnStart = i + 1; break; }
  }
  const turnSteps = parsed.slice(turnStart, lastIdx + 1);
  const BG_ENV_RE = /^(?:(?:Created At|Completed At):[^\r\n]*\r?\n){0,4}(?:Tool is running (?:as a background task|in the background)|Command running in (?:the )?background)\b/i;
  const SUB_CONV_RE = /"conversationId"\s*:\s*"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"/gi;
  let hasAsyncPending = false, sentToParent = false, sentToDirectParent = false, directReplyStepTs = 0, turnInvokeCount = 0;
  const turnMsgTargets = new Map(), turnSpawnedConvs = new Map(), turnSpawnedAll = new Set();
  for (let si = 0; si < turnSteps.length; si++) {
    const step = turnSteps[si];
    const stepTs = Date.parse(step?.timestamp || step?.created_at || step?.updated_at || "") || 0;
    if (step?.type === "PLANNER_RESPONSE" && Array.isArray(step.tool_calls)) {
      for (const tc of step.tool_calls) {
        const name = String(tc?.name || "").trim().toLowerCase();
        const args = tc?.args || tc?.arguments || {};
        if (name === "send_message") {
          const recip = String(args.Recipient ?? "").replace(/^"|"$/g, "").trim();
          const recipLower = recip.toLowerCase();
          if (wantParentLower ? recipLower === wantParentLower : recip.length > 0) {
            sentToParent = true;
            if (wantParentLower) { sentToDirectParent = true; if (stepTs > directReplyStepTs) directReplyStepTs = stepTs; }
          } else if (wantParentLower && recipLower && recipLower !== effConv) {
            if (seen.has(recipLower)) sentToParent = true;
            else turnMsgTargets.set(recipLower, Math.max(turnMsgTargets.get(recipLower) || 0, stepTs));
          }
        } else if (name === "invoke_subagent") {
          turnInvokeCount++;
        } else if (name === "manage_subagents") {
          const act = String(args.Action ?? "").replace(/^"|"$/g, "").trim().toLowerCase();
          if (act === "kill_all") { turnMsgTargets.clear(); turnSpawnedConvs.clear(); turnSpawnedAll.clear(); turnInvokeCount = 0; }
          else if (act === "kill" && Array.isArray(args.ConversationIds)) {
            for (const c of args.ConversationIds) {
              const cl = String(c || "").trim().toLowerCase();
              turnMsgTargets.delete(cl); turnSpawnedConvs.delete(cl);
            }
          }
        } else if (name === "run_workflow" ? isSubagentWorkflowCallAsync(tc, turnSteps.slice(si + 1)) : name === "schedule") {
          hasAsyncPending = true;
        }
      }
      continue;
    }
    if (step?.type === "CHECKPOINT" || step?.type === "SYSTEM_MESSAGE") continue;
    const rawContent = typeof step?.content === "string" ? step.content : (typeof step?.output === "string" ? step.output : "");
    if (rawContent && BG_ENV_RE.test(rawContent)) hasAsyncPending = true;
    if (rawContent && /Created the following subagent|logAbsoluteUri/i.test(rawContent)) {
      SUB_CONV_RE.lastIndex = 0;
      for (let m; (m = SUB_CONV_RE.exec(rawContent)) !== null;) {
        const cl = m[1].toLowerCase();
        if (cl === effConv || cl === wantParentLower) continue;
        turnSpawnedAll.add(cl);
        if (!seen.has(cl)) turnSpawnedConvs.set(cl, Math.max(turnSpawnedConvs.get(cl) || 0, stepTs));
      }
    }
  }
  const unmatchedInvokes = Math.max(0, turnInvokeCount - turnSpawnedAll.size);
  if (unmatchedInvokes > 0 && (!(hasReported || sentToParent) || unmatchedInvokes > countFailedInvokeSubagents(turnSteps))) hasAsyncPending = true;
  const verify = hasAsyncPending ? null : verifyDescendantsAndTasks({ turnMsgTargets, turnSpawnedConvs, parsedEndIdx: lastIdx, selfRefTs: refTs });
  // hasAsyncPending 门禁必须排在 reportedConvs 和 sentToParent 之前，防发完中间进度后继续派孙代理/后台命令被误结
  if (hasAsyncPending || !verify?.ok) return false;
  const effectiveRefTs = Math.max(refTs, verify.maxChildActivityTs);
  const replyToParentTs = Math.max(verify.scanned.lastReplyToParentTs || 0, sentToDirectParent ? (directReplyStepTs || refTs) : 0);
  if (!hasReported && !sentToParent) {
    if (typeof last.content !== "string" || last.content.trim().length === 0) return false;
    if (now - effectiveRefTs < quietMs) return false;
  }
  if (_out) { _out.activityTs = effectiveRefTs; _out.replyToParentTs = replyToParentTs; }
  return true;
}

/** 统一结算已完工的子代理（C-09）：
 *  结合 user_message 唤醒信封（reportedConvs）与子代理 transcript.jsonl 尾帧确定性对账，
 *  结算后同步更新 rec.status、从 bgTasks 摘除（并联动清理以 convId / any 为条件的定时器）、
 *  提取真实摘要写 report.md、发 ag done 事件（含 why 与 file）。返回 true 表示至少结算了 1 个子代理或改动了 bgTasks。 */
export function reconcileFinishedSubagents({
  agents, bgTasks, poolScope, sessionId, cwd, agentDirs, reportedConvs, reportedTasks = null, cursor = null,
  runId = null, onBgChanged = null, emitAg = null,
  brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain"), now = Date.now(), quietMs = 3000,
}) {
  const hasFinishedTask = (reportedTasks?.size > 0) || (cursor?.wfFinishedTasks?.size > 0);
  if (!(agents?.size > 0) && !(bgTasks?.size > 0 && hasFinishedTask)) return false;
  if (sessionId && reportedConvs) { for (const c of reportedConvs) if (c) registerBrainParent(c, sessionId); }
  if (sessionId && brainDir && cursor && [...(agents?.values() || [])].some((r) => r && r.kind === "workflow" && r.status === "running" && !r._wfDone)) {
    discoverWorkflowBindings({ sessionId, brainDir, agents, bgTasks, cursor, reportedTasks });
  }
  let settledAny = false, bgChanged = false;
  const emitDone = (rec, status, why, report, fallbackName) => {
    let reportFile = null;
    if (cwd && sessionId) {
      try { reportFile = acpAgentDone(cwd, sessionId, { id: rec.id, dir: agentDirs?.get(rec.id) || null, name: rec.name || fallbackName, status, why, report }); } catch { /* 写联络簿失败可忽略 */ }
    }
    const agEv = { type: "ag", ...(runId ? { runId } : {}), sessionId, k: "done", id: rec.id, name: rec.name || fallbackName, by: rec.by || "main", status, why, ...(reportFile ? { file: reportFile } : {}), at: now };
    if (emitAg) emitAg(agEv);
    else publish(agEv);
  };
  for (const rec of agents?.values() || []) {
    if (sessionId && rec?.convId) registerBrainParent(rec.convId, sessionId);
    if (!rec || rec.status !== "running") continue;
    if (rec.kind === "workflow") {
      const wfFin = matchFinishedWorkflow(rec, bgTasks, reportedTasks, cursor);
      if (!wfFin) continue;
      settledAny = true;
      const st = wfFin.status || "done";
      rec.status = st;
      delete rec._wfDone;
      const extra = [wfFin.taskId, rec.convId].filter(Boolean);
      if (bgTasks && removeBgTaskAndDependents(poolScope, bgTasks, rec.id, null, extra.length ? extra : null)) bgChanged = true;
      emitDone(rec, st, wfFin.why || (st === "stopped" ? "已中断" : st === "failed" ? "执行失败" : "已完成"), wfFin.report || "", "workflow");
      continue;
    }
    const convLower = rec.convId ? String(rec.convId).toLowerCase() : "";
    const hasReported = !!(convLower && reportedConvs && (reportedConvs.has(convLower) || [...reportedConvs].some((x) => String(x).toLowerCase() === convLower)));
    const lp = rec.logPath || (rec.convId && UUID_EXACT_RE.test(rec.convId) && brainDir
      ? path.join(brainDir, rec.convId, ".system_generated", "logs", "transcript.jsonl") : null);
    let lpExists = false;
    if (lp) { try { lpExists = fs.statSync(lp).isFile(); } catch { /* 未落盘 */ } }
    const doneByTranscript = lpExists && isSubagentTranscriptIdle(lp, sessionId || "", reportedConvs, {
      convId: convLower, now, quietMs, resumedAt: rec.resumedAt || 0, resumedSize: rec.resumedSize ?? -1, resumedMtimeMs: rec.resumedMtimeMs || 0,
    });
    // 有 transcript 文件时以尾帧状态为准（防止子代理发中间消息仍在跑时被误结）；无 transcript 文件时可由 reportedConvs 确认交卷
    if (!(doneByTranscript || (!lpExists && hasReported))) continue;
    settledAny = true;
    rec.status = "done";
    if (convLower && reportedConvs) { for (const c of [...reportedConvs]) if (String(c).toLowerCase() === convLower) reportedConvs.delete(c); }
    if (bgTasks && removeBgTaskAndDependents(poolScope, bgTasks, rec.id, null, [rec.convId])) bgChanged = true;
    let why = "已完成", report = "";
    if (lpExists) {
      const tailRes = readTranscriptTail(lp);
      if (tailRes?.parsed?.length) { const ex = extractSubagentReport(tailRes.parsed, sessionId || ""); why = ex.why || "已完成"; report = ex.report || ""; }
    }
    emitDone(rec, "done", why, report, "agent");
  }
  for (const { item, fin } of findFinishedShellTasks(bgTasks, reportedTasks, cursor)) {
    const shSt = fin.status === "stopped" ? "stopped" : (fin.status === "failed" ? "failed" : "completed");
    if (removeBgTaskAndDependents(poolScope, bgTasks, item.id, (rm) => emitShellSubDone(rm, shSt, (ev) => (emitAg ? emitAg(ev) : publish({ ...ev, ...(runId ? { runId } : {}), sessionId }))))) bgChanged = true;
  }
  if (bgChanged) onBgChanged?.();
  return settledAny || bgChanged;
}

/** 从父会话 transcript.jsonl 增量发现子代理 conversationId / logPath，并经子会话首帧 sender=<parentSessionId> 强校验防跨会话误绑。
 *  全链路修复：
 *  1) 仅首次从大文件中间跳转时丢弃首残行，正常增量读绝不再 rawLines.slice(1) 吞掉首条新子代理；
 *  2) cur.offset 严格停在最后一个换行符字节（未换行半行留到下拍），循环读完至 EOF 消除 512KB 截断；
 *  3) 引入时间基线（createdAt vs rec.startedAt）防冷启动 / 池重建时把新子代理劫持绑到历史已完工子代理；
 *  4) 支持已带 convId 但缺 logPath 的回填与 32KB 首帧解析。 */
export function discoverSubagentBindings({
  sessionId,
  brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain"),
  agents,
  byConv = null,
  bgTasks = null,
  cursor = null,
  reportedTasks = null,
} = {}) {
  if (!sessionId || !brainDir || (!(agents?.size > 0) && !(bgTasks?.size > 0))) return false;
  let changed = false;
  const cur = cursor || { offset: 0, discovered: new Map() };
  if (!cur.discovered) cur.discovered = new Map();
  if (discoverWorkflowBindings({ sessionId, brainDir, agents, bgTasks, cursor: cur, reportedTasks })) changed = true;
  if (!agents || !agents.size) return changed;
  for (const rec of agents.values()) {
    if (rec && rec.convId) registerBrainParent(rec.convId, sessionId);
    if (rec && rec.status === "running" && rec.convId && !rec.logPath) {
      const fromDisc = cur.discovered.get(String(rec.convId).toLowerCase())?.logPath || null;
      const lp = fromDisc || (UUID_EXACT_RE.test(rec.convId)
        ? path.join(brainDir, rec.convId, ".system_generated", "logs", "transcript.jsonl")
        : null);
      if (lp) {
        try {
          if (fs.statSync(lp).isFile()) {
            rec.logPath = lp;
            const bi = bgTasks?.get(rec.id);
            if (bi && !bi.logPath) bi.logPath = lp;
            changed = true;
          }
        } catch {}
      }
    }
  }
  const unbound = [...agents.values()].filter((r) => r && r.kind !== "workflow" && r.status === "running" && (!r.convId || !r.logPath));
  if (!unbound.length) return changed;
  const parentLog = path.join(brainDir, String(sessionId), ".system_generated", "logs", "transcript.jsonl");
  try {
    const st = fs.statSync(parentLog);
    if (st.isFile() && st.size > cur.offset) {
      const maxChunk = 512 * 1024;
      const jumpedMidFile = cur.offset === 0 && st.size > maxChunk;
      let start = jumpedMidFile ? st.size - maxChunk : cur.offset;
      let dropFirstLine = jumpedMidFile;
      let fd = null;
      const parseLines = (lines) => {
        for (const line of lines) {
          const s = line.trim();
          if (!s) continue;
          let obj = null;
          try { obj = JSON.parse(s); } catch { continue; }
          const text = typeof obj?.content === "string"
            ? obj.content
            : (typeof obj?.output === "string" ? obj.output : "");
          if (!text || !/Created the following subagent|conversationId/i.test(text)) continue;
          const stepTs = Date.parse(obj?.created_at || obj?.timestamp || "") || 0;
          const reConv = /"conversationId"\s*:\s*"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"/gi;
          let m;
          while ((m = reConv.exec(text)) !== null) {
            const cid = m[1];
            // 将提取窗口限定在当前 JSON 对象大括号内，避免跨数组项串味，并兼容键在 conversationId 之前
            const winStart = Math.max(0, text.lastIndexOf("{", m.index));
            const winEndBrace = text.indexOf("}", m.index);
            const winEnd = winEndBrace > m.index ? Math.min(text.length, winEndBrace + 1) : Math.min(text.length, m.index + 600);
            const objSlice = text.slice(winStart, winEnd);
            const mLog = /"(?:logAbsoluteUri|transcript)"\s*:\s*"([^"]+)"/i.exec(objSlice);
            const lp = mLog ? fileUriToLocalPath(mLog[1]) : null;
            const mRole = /"role"\s*:\s*"([^"]+)"/i.exec(objSlice);
            const key = cid.toLowerCase();
            const prev = cur.discovered.get(key);
            if (!prev) {
              cur.discovered.set(key, { convId: cid, logPath: lp, role: mRole ? mRole[1] : "", createdAt: stepTs, order: cur.discovered.size });
            } else {
              if (lp && !prev.logPath) prev.logPath = lp;
              if (mRole && !prev.role) prev.role = mRole[1];
              if (stepTs > 0 && (!prev.createdAt || stepTs > prev.createdAt)) prev.createdAt = stepTs;
            }
          }
        }
      };
      try {
        fd = fs.openSync(parentLog, "r");
        let reads = 0;
        while (start < st.size && reads < 8) {
          reads++;
          const len = Math.min(st.size - start, maxChunk);
          const buf = Buffer.allocUnsafe(len);
          const n = fs.readSync(fd, buf, 0, len, start);
          if (n <= 0) break;
          const lastNl = buf.lastIndexOf(0x0a, n - 1);
          if (lastNl < 0) {
            // 文件尾部尚未写完换行符（或极小测试文件未带尾部 \n）
            if (start + n >= st.size && n < maxChunk) {
              const maybe = buf.subarray(0, n).toString("utf8").trim();
              if (maybe.endsWith("}")) {
                try {
                  JSON.parse(maybe);
                  start += n;
                  cur.offset = start;
                  parseLines([maybe]);
                } catch {}
              }
              break;
            }
            // 单行超大（>512KB）：跳过该行继续
            start += n;
            cur.offset = start;
            dropFirstLine = true;
            continue;
          }
          const completeBytes = lastNl + 1;
          const chunk = buf.subarray(0, completeBytes).toString("utf8");
          start += completeBytes;
          cur.offset = start;
          const rawLines = chunk.split(/\r?\n/);
          const lines = dropFirstLine && rawLines.length > 1 ? rawLines.slice(1) : rawLines;
          dropFirstLine = false;
          parseLines(lines);
        }
      } finally {
        if (fd !== null) try { fs.closeSync(fd); } catch {}
      }
    }
  } catch {}
  if (!cur.discovered.size) return changed;

  // 先为已有 convId 但缺 logPath 的代理从 cur.discovered 回填 logPath
  for (const rec of agents.values()) {
    if (rec && rec.convId) registerBrainParent(rec.convId, sessionId);
    if (rec && rec.status === "running" && rec.convId && !rec.logPath) {
      const info = cur.discovered.get(String(rec.convId).toLowerCase());
      if (info?.logPath) {
        try {
          if (fs.statSync(info.logPath).isFile()) {
            rec.logPath = info.logPath;
            const bi = bgTasks?.get(rec.id);
            if (bi && !bi.logPath) bi.logPath = info.logPath;
            changed = true;
          }
        } catch {}
      }
    }
  }

  const boundConvs = new Set([...agents.values()].map((r) => (r?.convId ? String(r.convId).toLowerCase() : "")).filter(Boolean));
  const readChildHeader = (lp) => {
    let fd = null;
    try {
      const st = fs.statSync(lp);
      if (!st.isFile() || st.size <= 0) return null;
      const len = Math.min(st.size, 32768);
      fd = fs.openSync(lp, "r");
      const buf = Buffer.allocUnsafe(len);
      const n = fs.readSync(fd, buf, 0, len, 0);
      const head = buf.subarray(0, n).toString("utf8");
      const firstLine = head.split(/\r?\n/).find((x) => x.trim());
      if (!firstLine) return null;
      let content = firstLine;
      let hdrTs = 0;
      try {
        const j = JSON.parse(firstLine);
        if (typeof j?.content === "string") content = j.content;
        hdrTs = Date.parse(j?.created_at || j?.timestamp || "") || 0;
      } catch {}
      const mSender = /\bsender=([0-9a-f-]{8,})\b/i.exec(content);
      const mContent = /\bcontent=([\s\S]+)$/.exec(content);
      const promptRaw = mContent ? mContent[1].replace(/\s*<\/SYSTEM_MESSAGE>\s*$/i, "").trim() : "";
      return {
        sender: mSender ? mSender[1].toLowerCase() : "",
        prompt: promptRaw,
        createdAt: hdrTs || st.birthtimeMs || 0,
      };
    } catch {
      return null;
    } finally {
      if (fd !== null) try { fs.closeSync(fd); } catch {}
    }
  };
  const wantParent = String(sessionId).toLowerCase();
  const candidates = [];
  for (const [cl, info] of cur.discovered) {
    if (boundConvs.has(cl)) continue;
    const lp = info.logPath || (UUID_EXACT_RE.test(info.convId)
      ? path.join(brainDir, info.convId, ".system_generated", "logs", "transcript.jsonl")
      : null);
    if (!lp) continue;
    const hdr = readChildHeader(lp);
    if (!hdr || hdr.sender !== wantParent) continue;
    registerBrainParent(info.convId, sessionId);
    candidates.push({ ...info, logPath: lp, prompt: hdr.prompt, createdAt: info.createdAt || hdr.createdAt || 0 });
  }
  if (!candidates.length) return changed;
  const bindRec = (rec, cand) => {
    rec.convId = cand.convId;
    rec.logPath = cand.logPath;
    byConv?.set(cand.convId, rec.id);
    registerBrainParent(cand.convId, sessionId);
    boundConvs.add(cand.convId.toLowerCase());
    const bgItem = bgTasks?.get(rec.id);
    if (bgItem && !bgItem.logPath) bgItem.logPath = cand.logPath;
    changed = true;
  };
  // 时间防劫持守卫：候选子代理创建时间若明显早于 rec.startedAt（超过 30s），说明是历史轮次遗留的子代理，严禁绑给当前新派子代理
  const timeCompatible = (rec, cand) => !(rec?.startedAt > 0 && cand?.createdAt > 0 && cand.createdAt < rec.startedAt - 30000);
  const remainingAgents = () => [...agents.values()]
    .filter((r) => r && r.status === "running" && !r.convId)
    .sort((a, b) => (a.startedAt || 0) - (b.startedAt || 0));
  const remainingCands = [...candidates].sort((a, b) => a.order - b.order);
  const usedCands = new Set();
  const normP = (s) => String(s || "").replace(/\s+/g, " ").trim().slice(0, 512);
  for (const cand of remainingCands) {
    const cp = normP(cand.prompt);
    if (!cp) continue;
    const hits = remainingAgents().filter((r) => {
      if (!timeCompatible(r, cand)) return false;
      const rp = normP(r.prompt);
      return rp && (cp === rp || cp.startsWith(rp) || rp.startsWith(cp));
    });
    if (hits.length === 1) {
      bindRec(hits[0], cand);
      usedCands.add(cand.convId.toLowerCase());
    }
  }
  for (const cand of remainingCands) {
    if (usedCands.has(cand.convId.toLowerCase()) || !cand.role) continue;
    const hits = remainingAgents().filter((r) => timeCompatible(r, cand) && r.name === cand.role);
    if (hits.length === 1) {
      bindRec(hits[0], cand);
      usedCands.add(cand.convId.toLowerCase());
    }
  }
  const leftAgents = remainingAgents();
  const minStart = leftAgents.reduce((m, r) => (r.startedAt > 0 ? Math.min(m, r.startedAt) : m), Infinity);
  const leftCands = remainingCands.filter((c) => !usedCands.has(c.convId.toLowerCase()) && (minStart === Infinity || !c.createdAt || c.createdAt >= minStart - 30000));
  if (leftAgents.length > 0 && leftAgents.length === leftCands.length) {
    for (let i = 0; i < leftAgents.length; i++) {
      if (timeCompatible(leftAgents[i], leftCands[i])) bindRec(leftAgents[i], leftCands[i]);
    }
  }
  return changed;
}

/** 统一 stat 后台任务日志与子代理 transcript.jsonl，分离「可观测活性」与「不可观测未绑定」（供活跃轮与常驻池复用） */
export function statBgTaskLogs({ bgTasks, acpAgents, activeSessionId, brainDir, now = Date.now(), onObserved = null }) {
  let changed = false;
  let forceSync = false;
  let progressed = false;
  if (activeSessionId && acpAgents) {
    for (const rec of acpAgents.values()) {
      if (rec?.convId) registerBrainParent(rec.convId, activeSessionId);
    }
  }
  if (!bgTasks || !bgTasks.size) return { changed, forceSync, progressed };
  const statIfFile = (p) => {
    if (!p) return null;
    try { const st = fs.statSync(p); return st.isFile() ? st : null; } catch { return null; }
  };
  for (const item of bgTasks.values()) {
    if (!item) continue;
    let lp = item.logPath || null;
    let st = statIfFile(lp);
    if (!st && (item.type === "shell" || item.type === "daemon" || item.type === "workflow")) {
      const refId = String(item.taskId || item.id || "").split("/").pop();
      if (/^task-\d+$/.test(refId) && brainDir && activeSessionId) {
        const candLp = path.join(brainDir, String(activeSessionId), ".system_generated", "tasks", `${refId}.log`);
        const candSt = statIfFile(candLp);
        if (candSt) { lp = candLp; st = candSt; }
      }
    }
    if (!st && (item.type === "agent" || item.type === "workflow")) {
      const rec = acpAgents?.get(item.id);
      if (rec?.status === "running") {
        const candLp = rec.logPath || (rec.convId && UUID_EXACT_RE.test(rec.convId) && brainDir
          ? path.join(brainDir, rec.convId, ".system_generated", "logs", "transcript.jsonl")
          : null);
        const candSt = statIfFile(candLp);
        if (candSt) { lp = candLp; st = candSt; }
      }
    }
    if (!lp || !st) continue;
    const wasObservable = !!item.observable;
    const prevBytes = item.bytes;
    const prevActive = Number(item.lastActiveAt) || 0;
    const descAct = item.type === "agent" ? statDescendantTranscriptActivity(lp, acpAgents?.get(item.id)?.convId || "", activeSessionId || "") : null;
    const effSize = st.size + (descAct?.extraBytes || 0);
    const effMtime = Math.max(st.mtimeMs, descAct?.maxMtimeMs || 0);
    item.logPath = lp;
    item.observable = true;
    const grew = effSize > (Number(prevBytes) || 0) || effMtime > prevActive + 500;
    const realProgress = prevBytes != null ? grew : (effSize > 0 && now - effMtime < 15000);
    if (grew || !wasObservable) {
      if (!wasObservable || Math.abs(effSize - (Number(prevBytes) || 0)) >= 4096 || prevBytes == null) forceSync = true;
      item.bytes = effSize;
      item.lastActiveAt = Math.max(prevActive, Math.floor(effMtime));
      changed = true;
      if (realProgress && item.type !== "daemon" && !(item.type === "monitor" && !item.oneShot)) progressed = true;
    }
    onObserved?.(item, lp, st, grew);
  }
  return { changed, forceSync, progressed };
}

