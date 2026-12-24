// ─────────────────────────────────────────────────────────────────────
//  acp-workflows.mjs —— run_workflow 信封判定、任务完成通知解析与 transcript 对账
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { fileUriToLocalPath, firstLineOf } from "./acp-proc.mjs";

const normWs = (s) => String(s || "").replace(/\s+/g, " ").trim();

export function extractShortTaskId(ref) {
  const m = /(?:^|\/)(task-\d+)(?:\.log)?$/i.exec(String(ref || "").trim());
  return m ? m[1].toLowerCase() : "";
}

function stripWfEnvelopeLead(text) {
  let s = String(text || "").replace(/\r\n/g, "\n").trimStart();
  for (let i = 0; i < 4; i++) {
    const next = s.replace(/^(?:Created At|Completed At):[^\n]*\n?/i, "");
    if (next === s) break;
    s = next;
  }
  const mPrev = /^The tool's output was truncated[^\n]*\n+(?:Here is a preview[^\n]*:\n)?/i.exec(s);
  if (mPrev) s = s.slice(mPrev[0].length);
  s = s.replace(/^Duration:[^\n]*\n?/i, "");
  return s.trimStart();
}

/** 仅依据原始 ACP 输出（attachBgTailIfMissing 之前）的信封头判断 run_workflow 是后台启动、同步完成还是空输出 */
export function classifyWorkflowRawOutput(rawOut) {
  const trimmed = String(rawOut || "").trim();
  if (!trimmed) return { state: "empty", taskId: null, logPath: null, desc: "", why: "" };
  const sepRe = /\r?\n(?:Output|Logs|Command output|Log output):\r?\n/;
  const head = sepRe.test(trimmed) ? trimmed.split(sepRe)[0] : trimmed.split(/\r?\n/, 8).join("\n");
  const lead = stripWfEnvelopeLead(head);
  const mTask = /(?:TaskId|task[_\s-]?id)["':=\s]+([A-Za-z0-9._/-]*task-\d+)/i.exec(head);
  const mLog = /Task logs are available at:\s*(file:\/\/\S+|\/\S+)/i.exec(head);
  const taskId = mTask ? mTask[1] : null;
  const logPath = mLog ? fileUriToLocalPath(mLog[1]) : null;
  if (/^Tool is running (?:as a background task|in the background)\b/im.test(lead) || taskId || logPath) {
    return { state: "bg", taskId, logPath, desc: "", why: "" };
  }
  const mDone = /^Workflow\s+"([\s\S]*?)"\s+completed\./im.exec(lead);
  if (mDone) {
    return { state: "sync_done", taskId: null, logPath: null, desc: mDone[1].trim(), why: firstLineOf(lead) };
  }
  const firstTwo = lead.split("\n", 2).join("\n");
  if (/\b(?:running\s+in\s+(?:the\s+)?background|background\s+task|started\s+in\s+background|in\s+the\s+background|asynchronous|async|conversationId|logAbsoluteUri)\b/i.test(firstTwo)) {
    return { state: "bg", taskId: null, logPath: null, desc: "", why: "" };
  }
  return { state: "sync_done", taskId: null, logPath: null, desc: "", why: firstLineOf(lead) };
}

/** 从 ACP user_message / transcript SYSTEM_MESSAGE 中解析后台任务终态通知（严格排除 still running 提醒与 cron） */
export function parseTaskFinishEvents(text) {
  const s = String(text || "");
  if (!s.includes("task-") || !s.includes("[Message]")) return [];
  const re = /\[Message\][^\r\n]*?\bsender=([0-9a-f-]{8,}\/task-\d+)\b[^\r\n]*?\bcontent=Task id "([^"]*task-\d+)" (finished|was cancell?ed) with result:([\s\S]*?)(?=\r?\n\[Message\]|\r?\n<\/SYSTEM_MESSAGE>|$)/gi;
  const out = [];
  let m;
  while ((m = re.exec(s)) !== null) {
    const fullId = m[1].trim();
    const shortId = extractShortTaskId(fullId) || extractShortTaskId(m[2]);
    if (!shortId) continue;
    const verb = m[3].toLowerCase();
    const body = String(m[4] || "").trim();
    let status = "done";
    let why = "已完成";
    if (verb.startsWith("was cancel")) {
      status = "stopped";
      why = "已中断";
    } else {
      const head6 = body.split(/\r?\n/, 6).join("\n");
      if (/workflow execution failed|Command exited with code [1-9]\d*|Command was terminated by signal/i.test(head6)) {
        status = "failed";
        why = firstLineOf(stripWfEnvelopeLead(head6)) || "执行失败";
      } else {
        const cleanLead = stripWfEnvelopeLead(body);
        why = firstLineOf(cleanLead) || "已完成";
      }
    }
    out.push({ fullId, shortId, status, why, report: body.slice(0, 8192) });
  }
  return out;
}

/** 写入 holder.reportedFinishedTasks 供本轮与常驻池统一收口 */
export function captureFinishedTaskEvents(scan, holder) {
  if (!holder || !scan) return [];
  const evs = parseTaskFinishEvents(scan);
  if (!evs.length) return [];
  const map = (holder.reportedFinishedTasks ||= new Map());
  const newlyAdded = [];
  for (const ev of evs) {
    if (!map.has(ev.shortId)) newlyAdded.push(ev);
    map.set(ev.shortId, ev);
    while (map.size > 200) map.delete(map.keys().next().value);
  }
  return newlyAdded;
}

export function descMatchesWorkflow(candDesc, recDesc, recName) {
  const cd = normWs(candDesc);
  if (!cd) return false;
  const rd = normWs(recDesc);
  if (rd && cd === rd) return true;
  const rn = normWs(recName);
  if (rn && (cd === rn || (rn.length >= 60 && cd.startsWith(rn)) || (cd.length >= 60 && rn.startsWith(cd)))) return true;
  return false;
}

function parseWorkflowTranscriptStep(obj) {
  if (!obj || typeof obj !== "object") return null;
  const c = typeof obj.content === "string" ? obj.content : (typeof obj.output === "string" ? obj.output : "");
  if (!c) return null;
  const createdAt = Date.parse(obj.created_at || obj.timestamp || "") || 0;
  if (obj.type === "SYSTEM_MESSAGE" || obj.source === "SYSTEM") {
    const events = parseTaskFinishEvents(c);
    if (events.length) return { kind: "finished", events, createdAt };
    return null;
  }
  if (obj.type === "PLANNER_RESPONSE" || obj.type === "USER_INPUT" || obj.type === "CHECKPOINT") return null;
  const lead = stripWfEnvelopeLead(c.slice(0, 4096));
  const mBg = /^Tool is running as a background task with task id:\s*([^\r\n]+task-\d+)/i.exec(lead);
  if (mBg) {
    const fullId = mBg[1].trim();
    const shortId = extractShortTaskId(fullId);
    if (!shortId) return null;
    const mDesc = /\r?\nTask Description:\s*([\s\S]*?)(?:\r?\n(?:Task logs are available at:|Command output:|Log output:|Status:)|$)/i.exec(lead);
    const mLog = /\r?\nTask logs are available at:\s*(file:\/\/\S+|\/\S+)/i.exec(lead);
    return { kind: "bg_launch", fullId, shortId, desc: mDesc ? mDesc[1].trim() : "", logPath: mLog ? fileUriToLocalPath(mLog[1]) : null, createdAt };
  }
  const mDone = /^Workflow\s+"([\s\S]*?)"\s+completed\./.exec(lead);
  if (mDone) {
    return { kind: "sync_done", desc: mDone[1].trim(), why: firstLineOf(lead), output: lead.slice(0, 8192), createdAt };
  }
  return null;
}

function readTailObjects(logPath, maxBytes = 64 * 1024) {
  let st;
  try { st = fs.statSync(logPath); } catch { return []; }
  if (!st.isFile() || st.size <= 0) return [];
  const offset = st.size > maxBytes ? st.size - maxBytes : 0;
  const len = st.size - offset;
  let fd = null;
  try {
    fd = fs.openSync(logPath, "r");
    const buf = Buffer.allocUnsafe(len);
    const n = fs.readSync(fd, buf, 0, len, offset);
    const rawLines = buf.subarray(0, n).toString("utf8").split(/\r?\n/);
    const lines = offset > 0 && rawLines.length > 1 ? rawLines.slice(1) : rawLines;
    const parsed = [];
    for (const raw of lines) {
      const s = raw.trim();
      if (!s) continue;
      try { const o = JSON.parse(s); if (o && typeof o === "object") parsed.push(o); } catch { /* 忽略残行 */ }
    }
    return parsed;
  } catch {
    return [];
  } finally {
    if (fd !== null) try { fs.closeSync(fd); } catch { /* 关闭忽略 */ }
  }
}

/** tool_call_update(completed) 返回空 rawOutput 时，立即查一次父会话 transcript.jsonl 尾部区分同步完成与转入后台 */
export function probeWorkflowTranscript(sessionId, brainDir, { desc = "", name = "", startedAt = 0, boundTaskIds = null, usedSyncKeys = null } = {}) {
  if (!sessionId) return null;
  const root = brainDir || path.join(CFG.home, ".gemini", "antigravity-cli", "brain");
  const parentLog = path.join(root, String(sessionId), ".system_generated", "logs", "transcript.jsonl");
  const objs = readTailObjects(parentLog, 64 * 1024);
  if (!objs.length) return null;
  const finishedByShort = new Map();
  let hit = null;
  let hitSyncKey = "";
  for (let i = 0; i < objs.length; i++) {
    const obj = objs[i];
    const parsed = parseWorkflowTranscriptStep(obj);
    if (!parsed) continue;
    if (parsed.kind === "finished") {
      for (const ev of parsed.events) finishedByShort.set(ev.shortId, ev);
      continue;
    }
    if (startedAt > 0 && parsed.createdAt > 0 && parsed.createdAt < startedAt - 3000) continue;
    if (!descMatchesWorkflow(parsed.desc, desc, name)) continue;
    if (parsed.kind === "bg_launch") {
      if (boundTaskIds && (boundTaskIds.has(parsed.shortId) || boundTaskIds.has(parsed.fullId))) continue;
      hit = parsed;
      hitSyncKey = "";
    } else if (parsed.kind === "sync_done") {
      const sk = `${obj.step_index ?? i}:${parsed.createdAt}:${normWs(parsed.desc)}`;
      if (usedSyncKeys && usedSyncKeys.has(sk)) continue;
      hit = parsed;
      hitSyncKey = sk;
    }
  }
  if (!hit) return null;
  if (hit.kind === "bg_launch") {
    return { state: "bg", taskId: hit.fullId, shortId: hit.shortId, logPath: hit.logPath, finished: finishedByShort.get(hit.shortId) || null };
  }
  if (usedSyncKeys && hitSyncKey) usedSyncKeys.add(hitSyncKey);
  return { state: "sync_done", why: hit.why, output: hit.output };
}

/** 结合原始 ACP 输出、已绑定 taskId/logPath、父会话 transcript 与 WaitMsBeforeAsync 统一判定 run_workflow 终态 */
export function resolveWorkflowDoneDecision({ rawOut, out, tool, inp, label, rec, agents, state, deferSyncWf, waitMs }) {
  const cls = classifyWorkflowRawOutput(rawOut);
  if (cls.taskId) { tool.bgTaskId = cls.taskId; state.onTaskRetire?.(cls.taskId); if (rec) rec.taskId = cls.taskId; }
  if (cls.logPath) { tool.logPath = cls.logPath; state.onTaskRetire?.(cls.logPath); if (rec) rec.logPath = cls.logPath; }
  if (tool.cancelled) return { bg: false, status: "stopped", why: "已中断", report: "", fillOut: "" };
  if (tool.isError) return { bg: false, status: "failed", why: firstLineOf(out), report: out, fillOut: "" };
  if (tool.bgTaskId || tool.logPath || cls.state === "bg") return { bg: true };
  if (cls.state === "sync_done") return { bg: false, status: "done", why: cls.why || firstLineOf(out) || "已完成", report: out, fillOut: "" };
  const boundTaskIds = new Set();
  for (const r of agents?.values() || []) {
    const sh = extractShortTaskId(r?.taskId);
    if (sh) boundTaskIds.add(sh);
    if (r?.taskId) boundTaskIds.add(r.taskId);
  }
  const probe = probeWorkflowTranscript(state?.sessionId, state?.brainDir, {
    desc: String(inp?.Description || label),
    name: label,
    startedAt: tool.startedAt || rec?.startedAt || 0,
    boundTaskIds,
    usedSyncKeys: (state._usedWfSyncKeys ||= new Set()),
  });
  if (probe?.state === "bg") {
    if (probe.taskId) { tool.bgTaskId = probe.taskId; state.onTaskRetire?.(probe.taskId); }
    if (probe.logPath) { tool.logPath = probe.logPath; state.onTaskRetire?.(probe.logPath); }
    if (probe.finished) {
      return { bg: false, status: probe.finished.status, why: probe.finished.why || "已完成", report: probe.finished.report || out, fillOut: "" };
    }
    return { bg: true };
  }
  if (probe?.state === "sync_done") {
    return { bg: false, status: "done", why: probe.why || "已完成", report: probe.output || out, fillOut: !tool.output && probe.output ? probe.output : "" };
  }
  const elapsedMs = Math.max(0, Date.now() - (tool.startedAt || rec?.startedAt || Date.now()));
  const bg = !deferSyncWf || elapsedMs >= Math.max(0, waitMs - 500);
  return bg ? { bg: true } : { bg: false, status: "done", why: firstLineOf(out) || "已完成", report: out, fillOut: "" };
}

/** 增量扫描父会话 transcript.jsonl，补绑后台 run_workflow 的 task-<N>/logPath，并标记已完工的同步/异步工作流 */
export function discoverWorkflowBindings({
  sessionId,
  brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain"),
  agents,
  bgTasks = null,
  cursor = null,
  reportedTasks = null,
} = {}) {
  if (!sessionId || !brainDir) return false;
  const cur = cursor || {};
  if (cur.wfOffset == null) cur.wfOffset = Number(cur.offset) || 0;
  if (!cur.wfBgLaunches) cur.wfBgLaunches = new Map();
  if (!cur.wfSyncDone) cur.wfSyncDone = [];
  if (!cur.wfUsedSyncOrders) cur.wfUsedSyncOrders = new Set();
  if (!cur.wfFinishedTasks) cur.wfFinishedTasks = new Map();
  const hasActiveWf = [...(agents?.values() || [])].some((r) => r && r.kind === "workflow" && r.status === "running");
  const hasActiveShell = [...(bgTasks?.values() || [])].some((t) => t && t.type === "shell");
  if (!hasActiveWf && !hasActiveShell) return false;

  const parentLog = path.join(brainDir, String(sessionId), ".system_generated", "logs", "transcript.jsonl");
  try {
    const st = fs.statSync(parentLog);
    if (st.isFile() && st.size > cur.wfOffset) {
      const maxChunk = 512 * 1024;
      const jumped = cur.wfOffset === 0 && st.size > maxChunk;
      let start = jumped ? st.size - maxChunk : cur.wfOffset;
      let dropFirst = jumped;
      let fd = null;
      const ingest = (lines) => {
        for (const raw of lines) {
          const s = raw.trim();
          if (!s) continue;
          let obj = null;
          try { obj = JSON.parse(s); } catch { continue; }
          const parsed = parseWorkflowTranscriptStep(obj);
          if (!parsed) continue;
          if (parsed.kind === "bg_launch") {
            cur.wfBgLaunches.set(parsed.shortId, { ...parsed, order: cur.wfBgLaunches.size });
          } else if (parsed.kind === "sync_done") {
            cur.wfSyncDone.push({ ...parsed, order: cur.wfSyncDone.length });
          } else if (parsed.kind === "finished") {
            for (const ev of parsed.events) cur.wfFinishedTasks.set(ev.shortId, ev);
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
            if (start + n >= st.size && n < maxChunk) {
              const maybe = buf.subarray(0, n).toString("utf8").trim();
              if (maybe.endsWith("}")) {
                try { JSON.parse(maybe); start += n; cur.wfOffset = start; ingest([maybe]); } catch { /* 等待完整行 */ }
              }
              break;
            }
            start += n;
            cur.wfOffset = start;
            dropFirst = true;
            continue;
          }
          const completeBytes = lastNl + 1;
          const rawLines = buf.subarray(0, completeBytes).toString("utf8").split(/\r?\n/);
          start += completeBytes;
          cur.wfOffset = start;
          ingest(dropFirst && rawLines.length > 1 ? rawLines.slice(1) : rawLines);
          dropFirst = false;
        }
      } finally {
        if (fd !== null) try { fs.closeSync(fd); } catch { /* 关闭忽略 */ }
      }
    }
  } catch { /* transcript 尚未落盘 */ }

  let changed = false;
  if (reportedTasks) {
    for (const [k, v] of cur.wfFinishedTasks) {
      if (!reportedTasks.has(k)) reportedTasks.set(k, v);
    }
  }
  if (!agents?.size) return changed;
  const boundShorts = new Set();
  for (const r of agents.values()) {
    const sh = extractShortTaskId(r?.taskId || bgTasks?.get(r?.id)?.taskId);
    if (sh) boundShorts.add(sh);
  }
  const timeOk = (rec, ts) => !(rec?.startedAt > 0 && ts > 0 && ts < rec.startedAt - 3000);
  const runningWfs = [...agents.values()].filter((r) => r && r.kind === "workflow" && r.status === "running");
  for (const rec of runningWfs) {
    const bgItem = bgTasks?.get(rec.id);
    if (!rec.taskId && bgItem?.taskId) rec.taskId = bgItem.taskId;
    if (!rec.logPath && bgItem?.logPath) rec.logPath = bgItem.logPath;
    if (!rec.taskId) {
      for (const launch of cur.wfBgLaunches.values()) {
        if (boundShorts.has(launch.shortId) || !timeOk(rec, launch.createdAt)) continue;
        if (!descMatchesWorkflow(launch.desc, rec.prompt, rec.name)) continue;
        rec.taskId = launch.fullId;
        if (launch.logPath) rec.logPath = launch.logPath;
        boundShorts.add(launch.shortId);
        if (bgItem) {
          bgItem.taskId = launch.fullId;
          if (launch.logPath && !bgItem.logPath) bgItem.logPath = launch.logPath;
        }
        changed = true;
        break;
      }
    }
    const sh = extractShortTaskId(rec.taskId || bgItem?.taskId);
    const fin = sh ? (reportedTasks?.get(sh) || cur.wfFinishedTasks.get(sh) || null) : null;
    if (fin) {
      rec._wfDone = fin;
      changed = true;
      continue;
    }
    if (!sh) {
      for (const sd of cur.wfSyncDone) {
        if (cur.wfUsedSyncOrders.has(sd.order) || !timeOk(rec, sd.createdAt)) continue;
        if (!descMatchesWorkflow(sd.desc, rec.prompt, rec.name)) continue;
        cur.wfUsedSyncOrders.add(sd.order);
        rec._wfDone = { status: "done", why: sd.why || "已完成", report: sd.output || "" };
        changed = true;
        break;
      }
    }
  }
  return changed;
}

/** 判断子代理某轮里的 run_workflow 工具调用是否真的会留在后台（供 isSubagentTranscriptIdle 避免同步 workflow 误阻塞） */
export function isSubagentWorkflowCallAsync(tc, laterSteps) {
  const args = tc?.args || tc?.arguments || {};
  const rawWait = args.WaitMsBeforeAsync ?? args.waitMsBeforeAsync;
  const waitMs = Number(typeof rawWait === "string" ? rawWait.replace(/^"|"$/g, "") : rawWait);
  if (Number.isFinite(waitMs) && waitMs > 0) return false; // 同步等待模式若真转后台必有 BG_ENV_RE 信封兜底
  const rawDesc = String(args.Description ?? args.description ?? "").replace(/^"|"$/g, "").trim();
  for (const st of laterSteps || []) {
    if (!st || st.type === "PLANNER_RESPONSE" || st.type === "CHECKPOINT" || st.type === "SYSTEM_MESSAGE") continue;
    const c = typeof st.content === "string" ? st.content : (typeof st.output === "string" ? st.output : "");
    if (!c) continue;
    const lead = stripWfEnvelopeLead(c.slice(0, 2048));
    const mDone = /^Workflow\s+"([\s\S]*?)"\s+completed\./m.exec(lead);
    if (mDone && (!rawDesc || descMatchesWorkflow(mDone[1], rawDesc, rawDesc))) return false;
  }
  return true;
}

/** 查询运行中 workflow 是否已有确定性完工证据（来自 transcript 对账或 ACP user_message） */
export function matchFinishedWorkflow(rec, bgTasks, reportedTasks, cursor) {
  if (!rec || rec.kind !== "workflow" || rec.status !== "running") return null;
  const taskId = rec.taskId || bgTasks?.get(rec.id)?.taskId || null;
  if (rec._wfDone) return { ...rec._wfDone, taskId };
  const sh = extractShortTaskId(taskId);
  if (!sh) return null;
  const fin = reportedTasks?.get(sh) || cursor?.wfFinishedTasks?.get(sh) || null;
  return fin ? { ...fin, taskId } : null;
}

/** 找出已有确定性终态通知（Task id ".../task-N" finished/was canceled with result:）的后台 shell 任务 */
export function findFinishedShellTasks(bgTasks, reportedTasks, cursor) {
  if (!bgTasks?.size) return [];
  const hasAny = (reportedTasks?.size > 0) || (cursor?.wfFinishedTasks?.size > 0);
  if (!hasAny) return [];
  const out = [];
  for (const item of bgTasks.values()) {
    if (!item || item.type !== "shell") continue;
    const sh = extractShortTaskId(item.taskId || item.id);
    if (!sh) continue;
    const fin = reportedTasks?.get(sh) || cursor?.wfFinishedTasks?.get(sh) || null;
    if (fin) out.push({ item, fin });
  }
  return out;
}
