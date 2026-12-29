// ─────────────────────────────────────────────────────────────────────
//  acp-side-effects.mjs —— ACP 轮次片段、子代理/后台任务副作用追踪与 tool_result 结算
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { log } from "./config.mjs";
import { acpAgentSpawn, acpAgentDone, acpAgentMsg, acpAgentMsgOk, acpAgentResume } from "./agents.mjs";
import { TOOL_OUT_MAX, UUID_EXACT_RE, fileUriToLocalPath, firstLineOf, readTaskLogTail, snapshotSendMessageBaseline } from "./acp-proc.mjs";
import { captureFinishedTaskEvents, resolveWorkflowDoneDecision } from "./acp-workflows.mjs";
import { appendAgMarkSegment, classifyAcpTool, patchToolSegmentResult } from "./acp-tools.mjs";

const AGENT_BOOK_ERR_WINDOW_MS = 30_000;
const agentBookErrState = new Map();

function logAgentBookErr(op, err) {
  const now = Date.now();
  const prev = agentBookErrState.get(op);
  if (!prev || now - prev.at >= AGENT_BOOK_ERR_WINDOW_MS) {
    const suppressed = prev?.suppressed || 0;
    agentBookErrState.set(op, { at: now, suppressed: 0 });
    const extra = suppressed > 0 ? `（此前同类失败已折叠 ${suppressed} 次）` : "";
    log(`[acp] 子代理联络簿 ${op} 写盘失败：${err?.code || err?.message || err}${extra}`);
  } else {
    prev.suppressed++;
  }
}

/** 识别 agy 原生子代理 / 后台任务工具调用并同步发射 `ag` 联络卡与后台任务事件 */
export function trackAcpToolSideEffects(phase, tool, state, emit) {
  if (!tool || !state) return;
  const rawName = String(tool.name || "");
  const inp = tool.input && typeof tool.input === "object" ? tool.input : {};
  const kind = classifyAcpTool(rawName, inp, tool.output);
  if (!kind) return;
  const agents = (state.acpAgents ||= new Map());        // toolId -> { id, convId, name }
  const byConv = (state.acpAgentsByConv ||= new Map());  // convId -> toolId
  // F-1：子代理结束记入联络簿（agents.mjs，与 CLI 的 agentBook 同格式），无 cwd/会话号时跳过；返回 report.md 路径供实时 ag 事件携带 file
  const bookDone = (toolId, status, why, report) => {
    if (!state.cwd || !state.sessionId) return null;
    const rec = agents.get(toolId);
    try { return acpAgentDone(state.cwd, state.sessionId, { id: toolId, dir: state.acpAgentDirs?.get(toolId) || null, name: rec?.name || "agent", status, why, report, convId: rec?.convId || null, logPath: rec?.logPath || null }); }
    catch (e) { logAgentBookErr("done", e); return null; }
  };

  const isSubagentCall = kind === "invoke_subagent" || kind === "run_workflow";
  if (isSubagentCall) {
    const label = String(inp.Role || inp.TypeName || inp.Description || rawName).trim().slice(0, 60) || "subagent";
    const bgType = kind === "run_workflow" ? "workflow" : "agent";
    const waitMs = kind === "run_workflow" ? Number(inp.WaitMsBeforeAsync) : 0;
    const deferSyncWf = kind === "run_workflow" && Number.isFinite(waitMs) && waitMs > 0;
    const ensureSpawn = (addBg = true) => {
      let rec = agents.get(tool.id);
      const nowAt = tool.startedAt || Date.now();
      if (!rec) {
        rec = { id: tool.id, convId: null, logPath: null, kind: bgType, name: label, by: "main", prompt: String(inp.Prompt || inp.Description || ""), status: "running", startedAt: nowAt };
        agents.set(tool.id, rec);
        let briefFile = null;
        if (state.cwd && state.sessionId && !state.acpAgentDirs?.has(tool.id)) {
          const d = acpAgentSpawn(state.cwd, state.sessionId, { id: tool.id, name: label, prompt: rec.prompt });
          if (d) { (state.acpAgentDirs ||= new Map()).set(tool.id, d); briefFile = path.join(d, "brief.md"); }
        } else if (state.acpAgentDirs?.has(tool.id)) briefFile = path.join(state.acpAgentDirs.get(tool.id), "brief.md");
        emit({ type: "ag", k: "spawn", id: tool.id, tool: tool.id, name: label, parent: null, depth: 1, bg: true, ...(briefFile ? { file: briefFile } : {}), by: "main", at: nowAt });
      }
      if (addBg) state.onBgAdd?.({ id: tool.id, type: bgType, desc: rec.name, toolId: tool.id, startedAt: rec.startedAt || nowAt, observable: false, lastActiveAt: 0 });
      return rec;
    };
    const settleAg = (rec, status, why, report, bgSt) => {
      if (rec) {
        rec.status = status;
        const rf = bookDone(tool.id, status, why, report);
        const agEv = { type: "ag", k: "done", id: tool.id, name: rec.name || "agent", by: rec.by || "main", status, why, ...(rf ? { file: rf } : {}), at: Date.now() };
        appendAgMarkSegment(state, agEv);
        emit(agEv);
      }
      if (rec || tool.bgTaskId) {
        const extra = [rec?.convId, rec?.taskId, tool.bgTaskId].filter(Boolean);
        state.onBgRemove?.(tool.id, bgSt, extra.length ? extra : null);
      }
    };
    if (phase === "start") {
      if (!deferSyncWf) ensureSpawn(true);
    } else if (phase === "done") {
      let rec = agents.get(tool.id);
      const rawOut = tool._rawOutput !== undefined ? String(tool._rawOutput) : String(tool.output || "");
      const out = String(tool.output || "");
      const selfSidLower = String(state.sessionId || "").toLowerCase();
      if (kind === "run_workflow") {
        // run_workflow 走 TaskId / Task logs 协议，严禁用裸 UUID 兜底避免误捕 parentSessionId（P0-8）
        const mWfConv = /conversationId["':=\s]+([a-f0-9-]{8,})/i.exec(rawOut);
        const dec = resolveWorkflowDoneDecision({ rawOut, out, tool, inp, label, rec, agents, state, deferSyncWf, waitMs });
        if (dec.fillOut && !tool.output) tool.output = dec.fillOut;
        if (!dec.bg) {
          if (rec && mWfConv && mWfConv[1].toLowerCase() !== selfSidLower) { rec.convId = mWfConv[1]; byConv.set(rec.convId, rec.id); }
          settleAg(rec, dec.status, dec.why, dec.report, dec.status === "stopped" ? "stopped" : (dec.status === "failed" ? "failed" : "completed"));
        } else {
          rec = ensureSpawn(false);
          if (tool.bgTaskId) rec.taskId = tool.bgTaskId;
          if (tool.logPath) rec.logPath = tool.logPath;
          if (mWfConv && mWfConv[1].toLowerCase() !== selfSidLower && !rec.convId) { rec.convId = mWfConv[1]; byConv.set(rec.convId, rec.id); }
          tool.isBgLaunch = true;
          let lpExists = false;
          if (rec.logPath) { try { lpExists = fs.statSync(rec.logPath).isFile(); } catch { /* 日志未落盘 */ } }
          state.onBgAdd?.({
            id: tool.id, type: "workflow", desc: rec.name, toolId: tool.id, startedAt: rec.startedAt,
            ...(rec.taskId ? { taskId: rec.taskId } : {}), ...(rec.logPath ? { logPath: rec.logPath } : {}),
            observable: lpExists, lastActiveAt: lpExists ? Date.now() : 0,
          });
        }
        return;
      }
      const mConv = /conversationId["':=\s]+([a-f0-9-]{8,})/i.exec(out) || /\b([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\b/i.exec(out);
      if (rec && mConv && mConv[1].toLowerCase() !== selfSidLower) { rec.convId = mConv[1]; byConv.set(rec.convId, rec.id); }
      const mLog = /"(?:logAbsoluteUri|transcript)"\s*:\s*"([^"]+)"|(?:logAbsoluteUri|transcript)[=:\s]+(file:\/\/[^\s"',}\]]+|\/[^\s"',}\]]+)/i.exec(out);
      if (rec && mLog) { const lp = fileUriToLocalPath(mLog[1] || mLog[2]); if (lp) rec.logPath = lp; }
      // 真实 agy acp 的 invoke_subagent 始终后台启动，且 tool_result.content 常为空串 "" 或仅含 conversationId/logAbsoluteUri 的 JSON；
      // 只有明确返回了非空正文结论（不含 background/running/async/conversationId/logAbsoluteUri/task id）才按前台完成结算（兼容 F-1）。
      const trimmedOut = out.trim();
      const isBgLaunch = !trimmedOut || /background|running|async|conversationId|logAbsoluteUri|TaskId|task-\d+/i.test(trimmedOut);
      if (tool.cancelled) settleAg(rec, "stopped", "已中断", "", "stopped");
      else if (tool.isError) settleAg(rec, "failed", firstLineOf(out), out, "failed");
      else if (!isBgLaunch) settleAg(rec, "done", firstLineOf(out), out, "completed");
      else {
        tool.isBgLaunch = true;
        if (rec && (rec.logPath || rec.taskId)) {
          let lpExists = false;
          if (rec.logPath) { try { lpExists = fs.statSync(rec.logPath).isFile(); } catch { /* 日志未落盘 */ } }
          state.onBgAdd?.({
            id: tool.id, type: rec.kind, desc: rec.name, toolId: tool.id,
            ...(rec.taskId ? { taskId: rec.taskId } : {}), ...(rec.logPath ? { logPath: rec.logPath } : {}),
            observable: lpExists, lastActiveAt: lpExists ? Date.now() : 0,
          });
        }
      }
    }
    return;
  }

  if (kind === "send_message") {
    const rawTo = String(inp.Recipient || "").trim();
    const selfLower = String(state.sessionId || "").trim().toLowerCase();
    const isSelfTarget = Boolean(selfLower && rawTo && rawTo.toLowerCase() === selfLower);
    const byConvHit = byConv.get(rawTo) || [...byConv.entries()].find(([k]) => k.toLowerCase() === rawTo.toLowerCase())?.[1];
    const to = byConvHit || rawTo || "subagent";
    const body = String(inp.Message || "");
    if (phase === "start") {
      if (!isSelfTarget) snapshotSendMessageBaseline(tool, state, rawTo);
      // 先写联络簿拿长消息 file 路径，再随实时 ag:msg 一起推给前端（P1-7）
      let msgFile = null;
      if (state.cwd && state.sessionId) {
        try { msgFile = acpAgentMsg(state.cwd, state.sessionId, { mid: tool.id, from: "main", to, why: firstLineOf(body, 80), body }); }
        catch (e) { logAgentBookErr("msg", e); }
      }
      emit({ type: "ag", k: "msg", mid: tool.id, from: "main", to, why: firstLineOf(body, 80), ...(msgFile ? { file: msgFile } : {}), at: Date.now() });
    } else if (phase === "update") {
      if (!isSelfTarget) snapshotSendMessageBaseline(tool, state, rawTo);
    } else if (phase === "done") {
      emit({ type: "ag", k: "msg_ok", mid: tool.id, ok: !tool.isError, err: tool.isError ? firstLineOf(tool.output) : null, at: Date.now() });
      if (state.cwd && state.sessionId) {
        try { acpAgentMsgOk(state.cwd, state.sessionId, { mid: tool.id, ok: !tool.isError, err: tool.isError ? firstLineOf(tool.output) : "" }); }
        catch (e) { logAgentBookErr("msg_ok", e); }
      }
      if (!tool.isError && !tool.cancelled && !isSelfTarget) {
        let rec = agents.get(to) || [...agents.values()].find((r) => r?.convId && r.convId.toLowerCase() === rawTo.toLowerCase());
        const dropTargets = new Set([rawTo.toLowerCase(), rec?.convId ? String(rec.convId).toLowerCase() : ""].filter(Boolean));
        if (dropTargets.size) {
          if (state.reportedAgentConvs) {
            for (const c of [...state.reportedAgentConvs]) if (dropTargets.has(String(c).toLowerCase())) state.reportedAgentConvs.delete(c);
          }
          state._userMsgTail = "";
          state.clearEntryUserMsgTail?.();
        }
        if (!rec && UUID_EXACT_RE.test(rawTo)) {
          rec = { id: rawTo, convId: rawTo, name: "subagent", by: "main", kind: "agent", status: "done", startedAt: Date.now() };
          agents.set(rawTo, rec); byConv.set(rawTo, rawTo);
        }
        if (rec && !(selfLower && rec.convId && String(rec.convId).toLowerCase() === selfLower)) {
          const base = tool._resumeBaseline || snapshotSendMessageBaseline(tool, state, rawTo) || { at: Date.now(), size: -1, mtimeMs: 0, logPath: null };
          const nowAt = base.at || Date.now();
          rec.resumedAt = nowAt; rec.resumedSize = base.size; rec.resumedMtimeMs = base.mtimeMs;
          if (base.logPath && base.size >= 0) rec.logPath ||= base.logPath;
          const wasRunning = rec.status === "running";
          if (!wasRunning) {
            rec.status = "running";
            if (state.cwd && state.sessionId) {
              try { acpAgentResume(state.cwd, state.sessionId, { id: rec.id, at: nowAt }); }
              catch (e) { logAgentBookErr("resume", e); }
            }
            emit({ type: "ag", k: "resume", id: rec.id, at: nowAt });
          }
          state.onBgAdd?.({
            id: rec.id, type: rec.kind === "workflow" ? "workflow" : "agent", desc: rec.name,
            toolId: rec.id, startedAt: wasRunning ? (rec.startedAt || nowAt) : nowAt, ...(rec.logPath ? { logPath: rec.logPath } : {}),
          });
        }
      }
    }
    return;
  }

  if (kind === "manage_subagents" && phase === "done" && !tool.isError && !tool.cancelled) {
    const act = String(inp.Action || "").toLowerCase();
    const dropReported = (cid) => {
      if (!cid || !state.reportedAgentConvs) return;
      const cl = String(cid).toLowerCase();
      for (const c of [...state.reportedAgentConvs]) if (String(c).toLowerCase() === cl) state.reportedAgentConvs.delete(c);
    };
    if (act === "kill_all") {
      for (const rec of agents.values()) {
        if (rec.kind === "workflow") continue; // manage_subagents 不管 run_workflow（P0-8）
        if (rec.status === "running") {
          rec.status = "stopped";
          dropReported(rec.convId);
          const rf = bookDone(rec.id, "stopped", "已终止", "");
          const agEv = { type: "ag", k: "done", id: rec.id, name: rec.name || "agent", by: rec.by || "main", status: "stopped", why: "已终止", ...(rf ? { file: rf } : {}), at: Date.now() };
          appendAgMarkSegment(state, agEv);
          emit(agEv);
          state.onBgRemove?.(rec.id, "stopped", rec.convId ? [rec.convId] : null);
        }
      }
    } else if (act === "kill" && Array.isArray(inp.ConversationIds)) {
      for (const cid of inp.ConversationIds) {
        const scid = String(cid);
        const aid = byConv.get(scid) || [...byConv.entries()].find(([k]) => k.toLowerCase() === scid.toLowerCase())?.[1] || scid;
        const rec = agents.get(aid);
        if (rec && rec.kind === "workflow") continue;
        if (rec && rec.status === "running") {
          rec.status = "stopped";
          dropReported(rec.convId || scid);
          const rf = bookDone(rec.id, "stopped", "已终止", "");
          const agEv = { type: "ag", k: "done", id: rec.id, name: rec.name || "agent", by: rec.by || "main", status: "stopped", why: "已终止", ...(rf ? { file: rf } : {}), at: Date.now() };
          appendAgMarkSegment(state, agEv);
          emit(agEv);
        }
        state.onBgRemove?.(aid, "stopped", [rec?.convId, scid].filter(Boolean));
      }
    } else if (act === "list") {
      // manage_subagents(Action: "list") 权威对账（C-09 + P0-8 + P1-10）
      const out = String(tool.output || "");
      if (!/\btruncated\b|已截断/i.test(out)) {
        let listed = null;
        if (/no active (?:direct )?subagents?/i.test(out)) {
          listed = [];
        } else {
          const lb = out.indexOf("["), rb = out.lastIndexOf("]");
          if (lb >= 0 && rb > lb) {
            try {
              const arr = JSON.parse(out.slice(lb, rb + 1));
              if (Array.isArray(arr)) listed = arr;
            } catch { /* 非 JSON 列表输出忽略对账 */ }
          }
        }
        if (listed !== null) {
          const listedByConv = new Map();
          const listedItems = [];
          for (const x of listed) {
            if (!x || typeof x !== "object") continue;
            const cid = String(x.conversationId || x.id || "").trim();
            const lp = fileUriToLocalPath(x.transcript || x.logAbsoluteUri || x.logPath);
            const st = String(x.state || x.status || "").trim().toLowerCase();
            const role = String(x.role || x.name || "").trim();
            const entryObj = { convId: cid, logPath: lp, state: st, role };
            listedItems.push(entryObj);
            if (cid) listedByConv.set(cid.toLowerCase(), entryObj);
          }
          const boundConvs = new Set([...agents.values()].map((r) => r?.convId?.toLowerCase()).filter(Boolean));
          for (const rec of agents.values()) {
            if (!rec || rec.kind === "workflow") continue;
            if (rec.convId) {
              const hit = listedByConv.get(rec.convId.toLowerCase());
              if (hit?.logPath && !rec.logPath) rec.logPath = hit.logPath;
            } else if (rec.name) {
              const cands = listedItems.filter((it) => it.role === rec.name && it.convId && !boundConvs.has(it.convId.toLowerCase()));
              if (cands.length === 1) {
                rec.convId = cands[0].convId;
                byConv.set(rec.convId, rec.id);
                boundConvs.add(rec.convId.toLowerCase());
                if (cands[0].logPath && !rec.logPath) rec.logPath = cands[0].logPath;
              }
            }
          }
          const ACTIVE_STATES = new Set(["running", "pending", "in_progress", "waiting", "active"]);
          for (const rec of agents.values()) {
            if (!rec || rec.kind === "workflow" || rec.status !== "running") continue;
            const hit = rec.convId ? listedByConv.get(rec.convId.toLowerCase()) : null;
            const absentFromList = !hit && (Boolean(rec.convId) || listedItems.length === 0);
            const notRunning = !!(hit && hit.state && !ACTIVE_STATES.has(hit.state));
            if (!absentFromList && !notRunning) continue;
            let status = "done";
            if (hit?.state === "failed" || hit?.state === "error") status = "failed";
            else if (hit?.state === "stopped" || hit?.state === "killed" || hit?.state === "cancelled" || hit?.state === "canceled") status = "stopped";
            rec.status = status;
            dropReported(rec.convId);
            const why = status === "stopped" ? "已停止" : status === "failed" ? "执行失败" : "已完成";
            const rf = bookDone(rec.id, status, why, "");
            const agEv = { type: "ag", k: "done", id: rec.id, name: rec.name || "agent", by: rec.by || "main", status, why, ...(rf ? { file: rf } : {}), at: Date.now() };
            appendAgMarkSegment(state, agEv);
            emit(agEv);
            state.onBgRemove?.(rec.id, status === "done" ? "completed" : status, rec.convId ? [rec.convId] : null);
          }
        }
      }
    }
    return;
  }

  if (kind === "run_command" && phase === "done") {
    const outDone = String(tool.output || "");
    const sepDone = /\r?\n(?:Command|Log) output:\r?\n/;
    const hdrDone = sepDone.test(outDone) ? outDone.split(sepDone)[0] : outDone.split(/\r?\n/, 6).join("\n");
    const exitedDone = /^Command (?:exited with code \d+|was terminated by signal)/m.test(hdrDone);
    if (tool.isError || tool.cancelled || exitedDone) {
      if (tool.logPath) state.onTaskRetire?.(tool.logPath);
      const mDoneId = /\b(?:TaskId|task[_\s-]?id)["':=\s]+([A-Za-z0-9._/-]*task-\d+)\b/i.exec(hdrDone);
      if (mDoneId) state.onTaskRetire?.(mDoneId[1]);
      const mDoneLog = /Task logs are available at:\s*(?:file:\/\/)?(\S*task-\d+\.log)\b/i.exec(hdrDone);
      if (mDoneLog) state.onTaskRetire?.(mDoneLog[1]);
      if (tool.bgTaskId) {
        const rmId = tool.bgTaskId;
        tool.bgTaskId = null;
        state.onTaskRetire?.(rmId);
        state.onBgRemove?.(rmId, tool.cancelled ? "stopped" : (tool.isError ? "failed" : "completed"));
      }
      return; // 严禁 fall-through 把已取消/已退出/报错的命令或 IsDaemon 重新挂回 bgTasks（P0-9）
    }
  }
  if (kind === "run_command" && (phase === "done" || phase === "update") && !tool.isError && !tool.cancelled) {
    const out = String(tool.output || "");
    // 只检视工具信封头（有 Command/Log output: 分隔符时取其前；无分隔符时仅取前 6 行信封头），
    // 防止同步退出或前台超时的命令输出正文里含 "background task" / "TaskId" 被误挂为幽灵后台任务。
    const sepRe = /\r?\n(?:Command|Log) output:\r?\n/;
    const header = sepRe.test(out) ? out.split(sepRe)[0] : out.split(/\r?\n/, 6).join("\n");
    const syncExited = /^Command (?:exited with code \d+|was terminated by signal)/m.test(header);
    const hasEnvHint = /^(?:Created At:|Tool is running|Command running|Task logs are available at:)/im.test(header);
    const bgMatch = (phase === "done" && !!inp.IsDaemon && !syncExited) || (!syncExited && (
      /^Tool is running (?:as a background task|in the background)\b/m.test(header)
      || /\bCommand running in (?:the )?background\b/i.test(header)
      || (hasEnvHint && /\b(?:TaskId|task[_\s-]?id)["':=\s]+[A-Za-z0-9._/-]*[A-Za-z0-9_/-]/i.test(header))
    ));
    if (bgMatch) {
      const mId = /\b(?:TaskId|task[_\s-]?id)["':=\s]+([A-Za-z0-9._/-]*[A-Za-z0-9_/-])/i.exec(header);
      let tid = mId ? mId[1] : (tool.bgTaskId || tool.id);
      // 若 pollActiveBg 已先按 "<sid>/task-N" 登记，而此处报短 "task-N"，复用原 fullId 杜绝双条目（P1-9）
      if (tool.bgTaskId && !tid.includes("/") && tool.bgTaskId.endsWith("/" + tid)) tid = tool.bgTaskId;
      const mLog = /Task logs are available at:\s*(file:\/\/\S+|\/\S+)/i.exec(header);
      const logPath = mLog ? fileUriToLocalPath(mLog[1]) : (tool.logPath || null);
      const titleCmd = String(tool.rawTitle || rawName || "").replace(/^run\s+/i, "").trim();
      const desc = firstLineOf(
        inp.toolSummary || inp.description || inp.CommandLine
        || (titleCmd && titleCmd.toLowerCase() !== "run_command" ? titleCmd : "")
        || "后台命令",
        80,
      );
      const nowAt = Date.now();
      tool.bgTaskId = tid;
      if (logPath) tool.logPath = logPath;
      if (!tool.done) tool.status = "background";
      let lpExists = false;
      if (logPath) { try { lpExists = fs.statSync(logPath).isFile(); } catch { /* 日志未落盘 */ } }
      state.onBgAdd?.({
        id: tid,
        type: inp.IsDaemon ? "daemon" : "shell",
        desc,
        toolId: tool.id,
        ...(logPath ? { logPath } : {}),
        observable: lpExists,
        startedAt: tool.startedAt || nowAt,
        lastActiveAt: lpExists ? nowAt : 0,
      });
    }
    return;
  }

  if (kind === "manage_task" && phase === "done" && !tool.isError && !tool.cancelled) {
    const act = String(inp.Action || "").toLowerCase();
    const out = String(tool.output || "");
    if (act === "kill" && inp.TaskId) {
      state.onBgRemove?.(String(inp.TaskId), "stopped");
    } else if (act === "status" && inp.TaskId) {
      const sepRe = /\r?\n(?:Command|Log) output:\r?\n/;
      const header = sepRe.test(out) ? out.split(sepRe)[0] : out.split(/\r?\n/, 8).join("\n");
      if (/\bStatus:\s*(?:DONE|COMPLETED|FAILED|ERROR|CANCELL?ED|KILLED|STOPPED)\b|\bTask\b[^\r\n]*\b(?:is not running|not found)\b/i.test(header)) {
        const st = /\bStatus:\s*(?:FAILED|ERROR)\b/i.test(header)
          ? "failed"
          : (/\bStatus:\s*(?:CANCELL?ED|KILLED|STOPPED)\b/i.test(header) ? "stopped" : "completed");
        state.onBgRemove?.(String(inp.TaskId), st);
      }
    } else if (act === "list") {
      if (/No background tasks are currently running/i.test(out)) state.onBgClearTasks?.();
      else if (/\bTaskId\b|\btask-\d+\b/i.test(out)) state.onBgReconcileTasks?.(out);
    }
    return;
  }

  if (kind === "schedule" && phase === "done" && !tool.isError && !tool.cancelled) {
    const out = String(tool.output || "");
    if (/\bWait cancell?ed\b|\balready finished\b/i.test(out)) return;
    // 加 \b 词边界并优先匹配 TaskId / task-\d+，拒绝抓到 "valid timer" 里的 "timer"（P1-4）
    const mTask = /\b(?:TaskId|task_id|timer_id|schedule_id)["':=\s]+([A-Za-z0-9._/-]*[A-Za-z0-9_/-])/i.exec(out)
      || /\b([0-9a-f-]{8,}\/task-\d+|task-\d+)\b/i.exec(out)
      || /\bid\s*[:=]\s*["']?([A-Za-z0-9._/-]*[A-Za-z0-9_/-])/i.exec(out);
    const badWords = /^(?:is|to|for|the|timer|cron|task|schedule|scheduled|in|on|at)$/i;
    const tid = mTask && !badWords.test(mTask[1]) ? mTask[1] : tool.id;
    const desc = String(inp.Prompt || inp.CronExpression || (inp.DurationSeconds ? `${inp.DurationSeconds}s 定时提醒` : "定时任务")).trim().slice(0, 80);
    const isCron = typeof inp.CronExpression === "string" && inp.CronExpression.trim().length > 0;
    if (isCron) {
      const finiteCron = Number(inp.MaxIterations) > 0;
      state.onBgAdd?.({ id: tid, type: "monitor", desc, ...(finiteCron ? { finiteCron: true } : {}) });
    } else {
      const durSec = Number(inp.DurationSeconds);
      const durMs = Number.isFinite(durSec) && durSec >= 0 ? durSec * 1000 : 60000;
      const timerCondition = typeof inp.TimerCondition === "string" && inp.TimerCondition.trim() ? inp.TimerCondition.trim() : "never";
      state.onBgAdd?.({
        id: tid,
        type: "monitor",
        desc,
        oneShot: true,
        expiresAt: Date.now() + durMs + 1500,
        timerCondition,
      });
    }
  }
}

/** 后台命令被取消或终止时 agy 常只回一行状态而省去 task-<N>.log 里的真实输出：补齐尾部日志避免整段输出丢失 */
function attachBgTailIfMissing(tool) {
  if (!tool || (!tool.bgTaskId && !tool.logPath)) return;
  if (tool.logPath) {
    const latest = readTaskLogTail(tool.logPath, 4096);
    if (latest) tool._bgTail = latest;
  }
  const tail = typeof tool._bgTail === "string" ? tool._bgTail.trimEnd() : "";
  if (!tail) return;
  const cur = String(tool.output || "");
  if (/(?:^|\n)(?:Command|Log) output:\r?\n/.test(cur) || cur.includes(tail)) return;
  tool.output = cur ? `${cur}\n\nCommand output:\n${tail}` : tail;
}

/** 确保某条 ACP 工具调用在首次识别为有副作用的工具（如延迟补齐 rawInput 后）只发射一次 start 副作用 */
export function ensureAcpToolStarted(tool, state, emit) {
  if (!tool || tool.sideEffectStarted) return;
  if (!classifyAcpTool(tool.name, tool.input, tool.output)) return;
  tool.sideEffectStarted = true;
  trackAcpToolSideEffects("start", tool, state, emit);
}

/** 构造发往前端的 tool_result 事件（遵循前端 ok/text 契约，并保留 content/is_error/cancelled 字段） */
export function emitToolResult(tool, emit, state = null) {
  tool._rawOutput = String(tool.output || "");
  attachBgTailIfMissing(tool);
  const isCancelled = !!tool.cancelled;
  const isErr = !isCancelled && !!tool.isError;
  const alreadyDone = !!tool.done;
  tool.done = true;
  if (state) state.lastPhaseResetAt = Date.now();
  if (state && !alreadyDone) {
    trackAcpToolSideEffects("done", tool, state, emit);
    state.onToolSettled?.(tool);
  } else if (state && alreadyDone && isCancelled && !tool._settledCancelled) {
    // 二次改判取消（CORTEX_STEP_STATUS_CANCELED 先报 failed 后在回合取消时纠回 cancelled，P2-8）：同步把 acpAgents 纠回 stopped
    tool._settledCancelled = true;
    const rec = state.acpAgents?.get(tool.id);
    if (rec && rec.status === "failed") {
      rec.status = "stopped";
      let rf = null;
      if (state.cwd && state.sessionId) {
        try { rf = acpAgentDone(state.cwd, state.sessionId, { id: rec.id, dir: state.acpAgentDirs?.get(rec.id) || null, name: rec.name || "agent", status: "stopped", why: "已中断", report: "", convId: rec.convId || null, logPath: rec.logPath || null }); }
        catch (e) { logAgentBookErr("done_cancel", e); }
      }
      const agEv = { type: "ag", k: "done", id: rec.id, name: rec.name || "agent", by: rec.by || "main", status: "stopped", why: "已中断", ...(rf ? { file: rf } : {}), at: Date.now() };
      appendAgMarkSegment(state, agEv);
      emit(agEv);
    }
  }
  const full = String(tool.output || "");
  const clipped = full.length > TOOL_OUT_MAX ? full.slice(0, TOOL_OUT_MAX) + "\n\n…（已截断）" : full;
  patchToolSegmentResult(state, tool, TOOL_OUT_MAX);
  emit({
    type: "tool_result",
    id: tool.id,
    ok: !isErr,
    text: clipped,
    content: clipped,
    is_error: isErr,
    ...(tool.isBgLaunch ? { isBgLaunch: true } : {}),
    ...(isCancelled ? { cancelled: true } : {}),
  });
}

/** 从 user_message / user_message_chunk 文本中提取子代理唤醒信封 [Message] ... sender=<uuid>（S-3 / P2-5 防误匹配与旧尾串味） */
export function captureSubagentSenders(uText, holder, { resetAfter = false, msgId = "" } = {}) {
  if (!holder) return;
  if (msgId && holder._userMsgId && holder._userMsgId !== msgId) holder._userMsgTail = "";
  if (msgId) holder._userMsgId = msgId;
  if (!uText) {
    if (resetAfter) { holder._userMsgTail = ""; holder._userMsgId = ""; }
    return;
  }
  const scan = ((holder._userMsgTail || "") + String(uText)).slice(-1024);
  holder._userMsgTail = resetAfter ? "" : scan;
  if (resetAfter) holder._userMsgId = "";
  const reSender = /\[Message\][^\r\n]*?\bsender=([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?!\/)\b/gi;
  let ms;
  while ((ms = reSender.exec(scan)) !== null) {
    (holder.reportedAgentConvs ||= new Set()).add(ms[1].toLowerCase());
  }
  const doneTasks = captureFinishedTaskEvents(scan, holder);
  if (doneTasks.length && typeof holder.onTaskFinished === "function") holder.onTaskFinished(doneTasks);
}
