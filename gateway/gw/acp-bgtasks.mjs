// ─────────────────────────────────────────────────────────────────────
//  acp-bgtasks.mjs —— ACP 后台任务集合原语、一次性定时器到期与依赖清理
//
//  单写者持有一次性 schedule(DurationSeconds) 的墙钟到期定时器表 BG_EXPIRY_TIMERS，
//  供 acp-pool / acp-subagents / acp-idle-watch / acp-idle-burst / acp 共用，
//  只管增删、依赖清理、列表对账、文本启发匹配与退役引用集合，不承载前后台扫描调度。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";

// 一次性 schedule(DurationSeconds) 的墙钟到期清理定时器（独立存于模块级 Map，避免挂进 bgTasks 引发 JSON 序列化循环引用）
const BG_EXPIRY_TIMERS = new Map(); // `${scopeKey}\0${taskId}` -> Timeout

/** 将已绑定或已结束的后台任务引用（含 fullId / short task-N / .log 路径）记录进拉黑集合，防止同会话或同轮次重进 freshLogs */
export function recordRetiredTaskRef(set, ref, { sessionId = "", maxSize = 0 } = {}) {
  if (!set || !ref) return;
  const s = String(ref).trim();
  if (!s) return;
  set.add(s);
  const mShort = /(?:^|[\\/])(task-\d+)(?:\.log)?$/i.exec(s);
  if (mShort) {
    set.add(mShort[1]);
    if (sessionId) set.add(`${sessionId}/${mShort[1]}`);
  }
  if (maxSize > 0) {
    while (set.size > maxSize) set.delete(set.values().next().value);
  }
}

export function clearBgExpiryTimer(scopeKey, taskId) {
  const k = `${scopeKey}\0${taskId}`;
  const t = BG_EXPIRY_TIMERS.get(k);
  if (t) { clearTimeout(t); BG_EXPIRY_TIMERS.delete(k); }
}

export function clearAllBgExpiryTimers(scopeKey) {
  const prefix = `${scopeKey}\0`;
  for (const [k, t] of BG_EXPIRY_TIMERS) {
    if (k.startsWith(prefix)) { clearTimeout(t); BG_EXPIRY_TIMERS.delete(k); }
  }
}

export function armBgExpiryTimer(scopeKey, map, item, onChange) {
  if (!item?.oneShot || !(item.expiresAt > 0)) return;
  clearBgExpiryTimer(scopeKey, item.id);
  const MAX_TIMEOUT_MS = 0x7fffffff;
  const rem = item.expiresAt - Date.now();
  const delay = Math.min(Math.max(10, rem), MAX_TIMEOUT_MS);
  const k = `${scopeKey}\0${item.id}`;
  const timer = setTimeout(() => {
    BG_EXPIRY_TIMERS.delete(k);
    if (map.get(item.id) !== item) return;
    if (item.expiresAt > Date.now()) {
      armBgExpiryTimer(scopeKey, map, item, onChange);
      return;
    }
    map.delete(item.id);
    onChange?.();
  }, delay);
  timer.unref?.();
  BG_EXPIRY_TIMERS.set(k, timer);
}

export function pruneExpiredBgTasks(scopeKey, map, now = Date.now()) {
  if (!map || !map.size) return false;
  let changed = false;
  for (const [k, v] of map) {
    if (v?.oneShot && v.expiresAt > 0 && v.expiresAt <= now) {
      clearBgExpiryTimer(scopeKey, k);
      map.delete(k);
      changed = true;
    }
  }
  return changed;
}

/** 移除某个后台任务时，同步移除以它为 TimerCondition 的一次性 schedule 定时器（兼容全名、短 ID、workflow taskId、子代理 convId 及 "any"，防跨会话误删） */
export function removeBgTaskAndDependents(scopeKey, map, id, onRemoved = null, extraCondIds = null) {
  if (!map || !id) return false;
  const sid = String(id);
  const matchesKeyOrTaskId = (k, v) => k === sid
    || (!sid.includes("/") && k.endsWith("/" + sid))
    || (typeof v?.taskId === "string" && (v.taskId === sid || (!sid.includes("/") && v.taskId.endsWith("/" + sid))));
  let changed = false;
  const removedItems = [];
  const dropOne = (k, item) => {
    map.delete(k);
    clearBgExpiryTimer(scopeKey, k);
    changed = true;
    removedItems.push(item);
    onRemoved?.(item);
  };
  if (map.has(sid)) {
    dropOne(sid, map.get(sid));
  } else {
    for (const [k, v] of [...map]) {
      if (matchesKeyOrTaskId(k, v)) dropOne(k, v);
    }
  }
  const condRefs = new Set();
  const addCondRef = (val) => {
    if (!val) return;
    const s = String(val).trim().toLowerCase();
    if (!s) return;
    condRefs.add(s);
    if (s.includes("/")) condRefs.add(s.split("/").pop());
  };
  addCondRef(sid);
  for (const rm of removedItems) {
    addCondRef(rm?.id);
    addCondRef(rm?.taskId);
  }
  if (extraCondIds) {
    for (const x of extraCondIds) addCondRef(x);
  }
  const triggeredAny = removedItems.some((rm) => rm && rm.type !== "monitor") || (Array.isArray(extraCondIds) && extraCondIds.some(Boolean));
  for (const [k, v] of [...map]) {
    const cond = v?.oneShot && typeof v.timerCondition === "string" ? v.timerCondition.trim() : "";
    if (!cond || cond === "never") continue;
    const condLower = cond.toLowerCase();
    let matchCond = (triggeredAny && condLower === "any") || condRefs.has(condLower);
    if (!matchCond && condLower.includes("/") && !sid.includes("/")) {
      // 带会话前缀的 TimerCondition 只在无会话前缀短 ID 匹配时放行，防跨会话误删
      for (const r of condRefs) {
        if (!r.includes("/") && condLower.endsWith("/" + r)) { matchCond = true; break; }
      }
    }
    if (matchCond) {
      clearBgExpiryTimer(scopeKey, k);
      map.delete(k);
      changed = true;
    }
  }
  return changed;
}

export function reconcileBgTasksFromList(scopeKey, map, outText, onRemoved = null) {
  if (!map || !map.size) return false;
  if (/\btruncated\b|已截断|(?:\r?\n|^)\.{3}\s*$/i.test(outText)) return false;
  const liveIds = new Set();
  const re = /\b(?:TaskId|task[_\s-]?id)["':=\s]+([A-Za-z0-9._/-]*[A-Za-z0-9_/-])|\b([0-9a-f-]{8,}\/task-\d+|task-\d+)\b/gi;
  let m;
  while ((m = re.exec(outText)) !== null) {
    const tok = m[1] || m[2];
    if (tok) {
      liveIds.add(tok);
      if (tok.includes("/")) liveIds.add(tok.split("/").pop());
    }
  }
  if (!liveIds.size) return false;
  let changed = false;
  for (const [k, v] of map) {
    const tidRef = typeof v.taskId === "string" ? v.taskId : "";
    const isTaskWorkflow = v.type === "workflow" && (/(?:^|\/)task-\d+$/.test(String(k)) || /(?:^|\/)task-\d+$/.test(tidRef));
    if (v.type !== "shell" && !isTaskWorkflow) continue;
    const shortK = k.includes("/") ? k.split("/").pop() : k;
    const shortTid = tidRef.includes("/") ? tidRef.split("/").pop() : tidRef;
    const alive = liveIds.has(k) || liveIds.has(shortK) || (tidRef && (liveIds.has(tidRef) || liveIds.has(shortTid)));
    if (!alive) {
      if (removeBgTaskAndDependents(scopeKey, map, k, onRemoved)) changed = true;
    }
  }
  return changed;
}

/** 构造/合并单条后台任务条目并写入 bgTasks Map，同时维护一次性到期定时器 */
export function upsertBgTaskItem(scopeKey, map, t, {
  now = Date.now(), daemonChildKeys = null, attributeChild = null, onExpire = null,
} = {}) {
  if (!map || !t || !t.id) return null;
  const key = String(t.id);
  const prev = map.get(key);
  const logPath = t.logPath ? String(t.logPath) : (prev?.logPath ? String(prev.logPath) : "");
  const hasBytes = (Number.isFinite(Number(t.bytes)) && Number(t.bytes) >= 0) || prev?.bytes != null;
  let lpReady = false;
  if (logPath && !t.observable && !prev?.observable && !hasBytes) {
    try { lpReady = fs.statSync(logPath).isFile(); } catch { /* 日志未创建时保持不可观测 */ }
  }
  const observable = Boolean(t.observable === true || prev?.observable || hasBytes || lpReady);
  const lastActiveAt = observable ? Math.floor(Number(t.lastActiveAt) || prev?.lastActiveAt || now) : 0;
  const item = {
    id: key,
    type: t.type || prev?.type || "shell",
    desc: String(t.desc || prev?.desc || t.id),
    startedAt: Number(t.startedAt) || prev?.startedAt || now,
    observable,
    lastActiveAt,
    ...(Number.isFinite(Number(t.bytes)) && Number(t.bytes) >= 0 ? { bytes: Number(t.bytes) } : (prev?.bytes != null ? { bytes: prev.bytes } : {})),
    ...(logPath ? { logPath } : {}),
    ...(t.taskId ? { taskId: String(t.taskId) } : (prev?.taskId ? { taskId: prev.taskId } : {})),
    ...(t.toolId ? { toolId: String(t.toolId) } : (prev?.toolId ? { toolId: prev.toolId } : {})),
    ...(t.progress ? { progress: String(t.progress) } : (prev?.progress ? { progress: prev.progress } : {})),
    ...(t.finiteCron || prev?.finiteCron ? { finiteCron: true } : {}),
    ...(t.oneShot ? { oneShot: true, expiresAt: Number(t.expiresAt) || 0, timerCondition: String(t.timerCondition || "never") } : {}),
  };
  if (prev && prev.childKey !== undefined && (prev.type === item.type || (prev.type === "shell" && item.type === "daemon"))) {
    item.childKey = prev.childKey;
    if (item.type === "daemon" && typeof item.childKey === "string" && item.childKey) daemonChildKeys?.add(item.childKey);
  } else if (item.type === "shell" || item.type === "daemon") {
    attributeChild?.(item);
  }
  map.set(item.id, item);
  armBgExpiryTimer(scopeKey, map, item, onExpire);
  return { item, isNew: !prev };
}

/** 清理非子代理后台任务（保留普通 agent/workflow，同时清理 task-N 型 workflow） */
export function clearNonAgentBgTasks(scopeKey, map, onRemoved = null) {
  if (!map || !map.size) return false;
  let changed = false;
  for (const [k, v] of [...map]) {
    const isTaskWorkflow = v.type === "workflow" && (/(?:^|\/)task-\d+$/.test(String(k)) || /(?:^|\/)task-\d+$/.test(String(v.taskId || "")));
    if ((v.type !== "agent" && v.type !== "workflow") || isTaskWorkflow) {
      clearBgExpiryTimer(scopeKey, k);
      map.delete(k);
      onRemoved?.(k, v, isTaskWorkflow);
      changed = true;
    }
  }
  return changed;
}

/** 从空闲回报正文匹配已触发的一次性 schedule 定时器并摘除 */
export function settleOneShotBgTasksFromText(scopeKey, map, { text, spawnedIds = null, now = Date.now() } = {}) {
  if (!map?.size || !text) return false;
  let settled = false;
  for (const [k, v] of [...map]) {
    if (!v?.oneShot || spawnedIds?.has(k)) continue;
    const cond = typeof v.timerCondition === "string" ? v.timerCondition : "never";
    const shortK = String(k).includes("/") ? String(k).split("/").pop() : null;
    const shortCond = cond && cond !== "never" && cond !== "any" && cond.includes("/") ? cond.split("/").pop() : null;
    const tokens = [
      k, shortK, v.desc,
      cond !== "never" && cond !== "any" ? cond : null,
      shortCond,
    ].filter((x) => x && String(x).length >= 4);
    const dueSoon = v.expiresAt > 0 && v.expiresAt <= now + 2000;
    if (dueSoon || cond === "any" || tokens.some((tok) => text.includes(String(tok)))) {
      clearBgExpiryTimer(scopeKey, k);
      map.delete(k);
      settled = true;
    }
  }
  return settled;
}

/** 多任务空闲回报的启发式文本命中筛选（排除 "waiting for / 仍在跑" 等反向语境，P0-6） */
export function matchHeuristicBgTasksFromText({ nonDaemon, heuristicEligible, acpAgents, text }) {
  if (!heuristicEligible?.length || !text) return [];
  const shortConvCounts = new Map();
  for (const [k] of nonDaemon) {
    const cid = acpAgents?.get(k)?.convId;
    if (cid && cid.length >= 8) {
      const sc = cid.slice(0, 8).toLowerCase();
      shortConvCounts.set(sc, (shortConvCounts.get(sc) || 0) + 1);
    }
  }
  const textLower = text.toLowerCase();
  const escRe = (s) => String(s).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const hits = [];
  for (const [k, v] of heuristicEligible) {
    const rec = acpAgents?.get(k);
    const shortK = String(k).includes("/") ? String(k).split("/").pop() : null;
    const shortConv = rec?.convId && rec.convId.length >= 8 && shortConvCounts.get(rec.convId.slice(0, 8).toLowerCase()) === 1
      ? rec.convId.slice(0, 8)
      : null;
    const tokens = [k, shortK, rec?.convId, shortConv, rec?.name, v.desc].filter((x) => x && String(x).length >= 4);
    const matched = tokens.some((tok) => {
      const sTok = String(tok);
      const hit = text.includes(sTok) || (tok === shortConv && textLower.includes(sTok.toLowerCase()));
      if (!hit) return false;
      const waitBefore = new RegExp(`(?:waiting\\s+for|wait\\s+for|pending|still\\s+running|等待|还在等|仍在跑)[^.\\r\\n。；;]{0,16}${escRe(sTok)}`, "i");
      const waitAfter = new RegExp(`${escRe(sTok)}[^.\\r\\n。；;]{0,12}(?:is\\s+still|still\\s+running|pending|还在|仍在|尚未)`, "i");
      return !waitBefore.test(text) && !waitAfter.test(text);
    });
    if (matched) hits.push([k, v]);
  }
  return hits;
}

const SUBAGENT_UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const SUBAGENT_CONV_FIELD_RE = /"conversationId"\s*:\s*"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"/gi;
const MSG_SENDER_GLOBAL_RE = /\bsender=([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\b/gi;
const BG_LAUNCH_HEAD_RE = /^(?:(?:Created At|Completed At):[^\r\n]*\r?\n){0,4}(?:Tool is running (?:as a background task|in the background)|Command running in (?:the )?background)\b/i;
const BG_TASK_ID_RE = /(?:TaskId|task[_\s-]?id|with task id)["':=\s]+(?:[^\s"',}\]]*\/)?(task-\d+)\b/i;
const TASK_FINISH_RE = /Task id "[^"]*?(task-\d+)" (?:finished|was cancell?ed) with result:/gi;
const BRAIN_LOG_RE = /^(.*)[/\\]([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})[/\\]\.system_generated[/\\]logs[/\\]transcript\.jsonl$/i;
const MAX_SCAN_LINE_BYTES = 4 * 1024 * 1024;
const OVERSIZED_SLICE_BYTES = 32 * 1024;

const parseStepTs = (step) => {
  const raw = step?.timestamp || step?.created_at || step?.updated_at || "";
  const ts = raw ? Date.parse(raw) : NaN;
  return Number.isFinite(ts) ? ts : 0;
};
const recordDispatchTs = (map, cid, ts) => {
  if (map && cid && ts > 0 && ts > (map.get(cid) || 0)) map.set(cid, ts);
};

function applySubagentStepToState(step, children, pendingTasks, childDispatchAt = null, sentAt = null) {
  if (!step || typeof step !== "object") return;
  if (step.type === "PLANNER_RESPONSE" && Array.isArray(step.tool_calls)) {
    const stepTs = parseStepTs(step);
    for (const tc of step.tool_calls) {
      const name = String(tc?.name || "").trim().toLowerCase();
      const args = tc?.args || tc?.arguments || {};
      if (name === "send_message") {
        const recip = String(args.Recipient ?? "").replace(/^"|"$/g, "").trim().toLowerCase();
        if (recip) recordDispatchTs(sentAt, recip, stepTs);
        if (SUBAGENT_UUID_RE.test(recip)) {
          children.add(recip);
          recordDispatchTs(childDispatchAt, recip, stepTs);
        }
      } else if (name === "manage_subagents") {
        const act = String(args.Action ?? "").replace(/^"|"$/g, "").trim().toLowerCase();
        if (act === "kill_all") {
          children.clear();
          childDispatchAt?.clear();
        } else if (act === "kill" && Array.isArray(args.ConversationIds)) {
          for (const c of args.ConversationIds) {
            const cl = String(c || "").trim().toLowerCase();
            children.delete(cl);
            childDispatchAt?.delete(cl);
          }
        }
      } else if (name === "manage_task" && pendingTasks) {
        const act = String(args.Action ?? "").replace(/^"|"$/g, "").trim().toLowerCase();
        if (act === "kill") {
          const mTid = /(?:^|\/)(task-\d+)$/i.exec(String(args.TaskId ?? "").replace(/^"|"$/g, "").trim());
          if (mTid) pendingTasks.delete(mTid[1].toLowerCase());
        }
      }
    }
    return;
  }
  if (step.type === "CHECKPOINT") return;
  const txt = typeof step.content === "string" ? step.content : (typeof step.output === "string" ? step.output : "");
  if (!txt) return;
  if (step.source === "SYSTEM" || step.type === "SYSTEM_MESSAGE" || step.source === "SYSTEM_MESSAGE") {
    if (txt.includes("[Message]")) {
      // 子代理/编排器常在未完工时发中间进度 [Message]，绝不可据此删掉该子代理（是否真完工由递归查其自身 transcript 决定）
      MSG_SENDER_GLOBAL_RE.lastIndex = 0;
      let sm;
      while ((sm = MSG_SENDER_GLOBAL_RE.exec(txt)) !== null) children.add(sm[1].toLowerCase());
      if (pendingTasks && txt.includes("task-")) {
        TASK_FINISH_RE.lastIndex = 0;
        let tm;
        while ((tm = TASK_FINISH_RE.exec(txt)) !== null) pendingTasks.delete(tm[1].toLowerCase());
      }
    }
    return;
  }
  if (/Created the following subagent|logAbsoluteUri/i.test(txt)) {
    SUBAGENT_CONV_FIELD_RE.lastIndex = 0;
    let m;
    while ((m = SUBAGENT_CONV_FIELD_RE.exec(txt)) !== null) children.add(m[1].toLowerCase());
  }
  if (pendingTasks && txt.includes("task-") && BG_LAUNCH_HEAD_RE.test(txt.slice(0, 512))) {
    const mTask = BG_TASK_ID_RE.exec(txt.slice(0, 1024));
    if (mTask) pendingTasks.add(mTask[1].toLowerCase());
  }
}

const unescapeJsonSlice = (s) => String(s || "").replace(/\\r\\n|\\n/g, "\n").replace(/\\"/g, '"');

function takeEdgeSlice(carryBufs, seg, cap, fromEnd) {
  const parts = [];
  let rem = cap;
  const total = carryBufs.length + 1;
  for (let step = 0; step < total && rem > 0; step++) {
    const idx = fromEnd ? total - 1 - step : step;
    const b = idx === carryBufs.length ? seg : carryBufs[idx];
    if (!b || !b.length) continue;
    const chunk = b.length <= rem ? b : (fromEnd ? b.subarray(b.length - rem) : b.subarray(0, rem));
    if (fromEnd) parts.unshift(chunk);
    else parts.push(chunk);
    rem -= chunk.length;
  }
  return Buffer.concat(parts);
}

function scanOversizedLineMarkers(headRaw, tailRaw, children, pendingTasks, childDispatchAt, sentAt = null) {
  const head = unescapeJsonSlice(headRaw), tail = unescapeJsonSlice(tailRaw);
  const mTs = /"(?:timestamp|created_at|updated_at)"\s*:\s*"([^"]+)"/.exec(headRaw)
    || /"(?:timestamp|created_at|updated_at)"\s*:\s*"([^"]+)"/.exec(tailRaw);
  const stepTs = mTs ? (Date.parse(mTs[1]) || 0) : 0;
  const isPlanner = /"type"\s*:\s*"PLANNER_RESPONSE"/.test(headRaw) || /"type"\s*:\s*"PLANNER_RESPONSE"/.test(tailRaw);
  const isSystem = /"(?:source|type)"\s*:\s*"SYSTEM(?:_MESSAGE)?"/.test(headRaw) || /"(?:source|type)"\s*:\s*"SYSTEM(?:_MESSAGE)?"/.test(tailRaw);
  const hasSysMsg = isSystem && (head.includes("[Message]") || tail.includes("[Message]"));
  const hasSubHint = /Created the following subagent|logAbsoluteUri/i.test(head) || /Created the following subagent|logAbsoluteUri/i.test(tail);
  for (const slice of [head, tail]) {
    if (!slice) continue;
    if (isPlanner && /send_message/i.test(slice)) {
      const reRecip = /"Recipient"\s*:\s*"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"/gi;
      let rm;
      while ((rm = reRecip.exec(slice)) !== null) {
        const cid = rm[1].toLowerCase();
        children.add(cid); recordDispatchTs(childDispatchAt, cid, stepTs); recordDispatchTs(sentAt, cid, stepTs);
      }
    }
    if (hasSysMsg) {
      MSG_SENDER_GLOBAL_RE.lastIndex = 0;
      for (let sm; (sm = MSG_SENDER_GLOBAL_RE.exec(slice)) !== null;) children.add(sm[1].toLowerCase());
      if (pendingTasks && slice.includes("task-")) {
        TASK_FINISH_RE.lastIndex = 0;
        for (let tm; (tm = TASK_FINISH_RE.exec(slice)) !== null;) pendingTasks.delete(tm[1].toLowerCase());
      }
    }
    if (hasSubHint) {
      SUBAGENT_CONV_FIELD_RE.lastIndex = 0;
      for (let m; (m = SUBAGENT_CONV_FIELD_RE.exec(slice)) !== null;) children.add(m[1].toLowerCase());
    }
  }
  if (pendingTasks && !isPlanner && !isSystem && !/"type"\s*:\s*"CHECKPOINT"/.test(headRaw)) {
    const mField = /"(?:content|output)"\s*:\s*"/.exec(headRaw);
    if (mField) {
      const valHead = unescapeJsonSlice(headRaw.slice(mField.index + mField[0].length, mField.index + mField[0].length + 1200));
      if (valHead.includes("task-") && BG_LAUNCH_HEAD_RE.test(valHead.slice(0, 512))) {
        const mTask = BG_TASK_ID_RE.exec(valHead.slice(0, 1024));
        if (mTask) pendingTasks.add(mTask[1].toLowerCase());
      }
    }
  }
}

/** 从子代理转录本解析帧（0..lastIdx）提取已派发/通信过且未被显式终止的子/孙代理 conversationId 列表。
 *  注意：子代理发中间进度 [Message] 不视为已完工，真正是否闲置交由调用方递归核对子代理自身 transcript.jsonl。 */
export function collectPendingChildConvs(parsed, lastIdx, selfConv = "", parentConv = "") {
  if (!Array.isArray(parsed) || lastIdx < 0) return [];
  const skip = new Set([String(selfConv || "").trim().toLowerCase(), String(parentConv || "").trim().toLowerCase()].filter(Boolean));
  const children = new Set();
  const limit = Math.min(lastIdx, parsed.length - 1);
  for (let i = 0; i <= limit; i++) applySubagentStepToState(parsed[i], children, null);
  return [...children].filter((c) => !skip.has(c));
}

// 轻量增量索引缓存：突破尾窗盲区，分离扫描进度 offset 与扫完缓存元数据 size/mtimeMs，并兼容 >512KB/4MB 超长单行
const SUBAGENT_SCAN_CACHE = new Map();
const SUBAGENT_SCAN_CACHE_MAX = 128;

function readHeadSig(fd, size) {
  const n = Math.min(size, 64);
  if (n <= 0) return "";
  const buf = Buffer.allocUnsafe(n);
  const got = fs.readSync(fd, buf, 0, n, 0);
  return buf.subarray(0, got).toString("utf8");
}

/** 全文件增量扫描子代理 transcript.jsonl，返回未被 kill 的所有下级 convId、最近重派时间戳、对父回复时间戳与跨轮未决后台 task-N */
export function scanSubagentChildConvs(logPath, selfConv = "", parentConv = "") {
  const empty = { childConvs: [], childDispatchAt: new Map(), pendingBgTasks: [], lastReplyToParentTs: 0, incomplete: false };
  if (!logPath || typeof logPath !== "string") return empty;
  let st;
  try { st = fs.statSync(logPath); } catch { return empty; }
  if (!st.isFile() || st.size <= 0) return empty;
  let entry = SUBAGENT_SCAN_CACHE.get(logPath);
  if (entry && entry.ino === st.ino && entry.size === st.size && entry.mtimeMs === st.mtimeMs && entry.offset >= st.size && !entry.oversizedState) {
    SUBAGENT_SCAN_CACHE.delete(logPath);
    SUBAGENT_SCAN_CACHE.set(logPath, entry);
  } else {
    let fd = null;
    try {
      fd = fs.openSync(logPath, "r");
      const headSig = readHeadSig(fd, st.size);
      const canAppend = entry && entry.ino === st.ino && st.size >= entry.offset && entry.headSig === headSig;
      if (!canAppend) {
        entry = { ino: st.ino, size: 0, mtimeMs: 0, offset: 0, headSig, children: new Set(), pendingTasks: new Set(), childDispatchAt: new Map(), sentAt: new Map(), oversizedState: null };
      }
      const chunkCap = 512 * 1024;
      let pos = entry.offset, lineStart = pos, carryBufs = [], carryLen = 0, oversized = entry.oversizedState, reads = 0;
      const ingestRawLine = (raw) => {
        const s = raw.trim();
        if (!s) return;
        if (!s.includes("PLANNER_RESPONSE") && !s.includes("SYSTEM") && !s.includes("conversationId") && !s.includes("task-") && !s.includes("background")) return;
        try {
          const obj = JSON.parse(s);
          if (obj && typeof obj === "object") applySubagentStepToState(obj, entry.children, entry.pendingTasks, entry.childDispatchAt, entry.sentAt);
        } catch { /* 跳过半行或非 JSON 帧 */ }
      };
      while (pos < st.size && reads < 32) {
        reads++;
        const len = Math.min(st.size - pos, chunkCap);
        const buf = Buffer.allocUnsafe(len);
        const n = fs.readSync(fd, buf, 0, len, pos);
        if (n <= 0) break;
        const sub = buf.subarray(0, n);
        let cursor = 0;
        while (cursor < n) {
          const nl = sub.indexOf(0x0a, cursor);
          if (nl < 0) {
            const seg = sub.subarray(cursor);
            if (oversized) {
              oversized.tailBuf = takeEdgeSlice([oversized.tailBuf], seg, OVERSIZED_SLICE_BYTES, true);
            } else if (carryLen + seg.length > MAX_SCAN_LINE_BYTES) {
              oversized = { headBuf: takeEdgeSlice(carryBufs, seg, OVERSIZED_SLICE_BYTES, false), tailBuf: takeEdgeSlice(carryBufs, seg, OVERSIZED_SLICE_BYTES, true) };
              carryBufs = []; carryLen = 0;
            } else {
              carryBufs.push(seg); carryLen += seg.length;
            }
            break;
          }
          const seg = sub.subarray(cursor, nl);
          if (oversized) {
            const tailBuf = takeEdgeSlice([oversized.tailBuf], seg, OVERSIZED_SLICE_BYTES, true);
            scanOversizedLineMarkers(oversized.headBuf.toString("utf8"), tailBuf.toString("utf8"), entry.children, entry.pendingTasks, entry.childDispatchAt, entry.sentAt);
            oversized = null;
          } else if (carryLen > 0) {
            if (carryLen + seg.length > MAX_SCAN_LINE_BYTES) {
              scanOversizedLineMarkers(takeEdgeSlice(carryBufs, seg, OVERSIZED_SLICE_BYTES, false).toString("utf8"), takeEdgeSlice(carryBufs, seg, OVERSIZED_SLICE_BYTES, true).toString("utf8"), entry.children, entry.pendingTasks, entry.childDispatchAt, entry.sentAt);
            } else {
              carryBufs.push(seg);
              ingestRawLine(Buffer.concat(carryBufs, carryLen + seg.length).toString("utf8"));
            }
            carryBufs = []; carryLen = 0;
          } else {
            ingestRawLine(seg.toString("utf8"));
          }
          cursor = nl + 1;
          lineStart = pos + cursor;
        }
        pos += n;
      }
      if (pos >= st.size && !oversized && carryLen > 0) {
        const maybe = Buffer.concat(carryBufs, carryLen).toString("utf8").trim();
        if (!maybe) lineStart = pos;
        else if (maybe.endsWith("}")) {
          try {
            const obj = JSON.parse(maybe);
            if (obj && typeof obj === "object") applySubagentStepToState(obj, entry.children, entry.pendingTasks, entry.childDispatchAt, entry.sentAt);
            lineStart = pos;
          } catch { /* 尾行未落盘完整 JSON，待下拍续扫 */ }
        }
      }
      entry.offset = oversized ? pos : lineStart;
      entry.oversizedState = oversized;
      const complete = entry.offset >= st.size && !entry.oversizedState;
      entry.size = complete ? st.size : 0;
      entry.mtimeMs = complete ? st.mtimeMs : 0;
      entry.headSig = headSig;
      SUBAGENT_SCAN_CACHE.delete(logPath);
      SUBAGENT_SCAN_CACHE.set(logPath, entry);
      while (SUBAGENT_SCAN_CACHE.size > SUBAGENT_SCAN_CACHE_MAX) SUBAGENT_SCAN_CACHE.delete(SUBAGENT_SCAN_CACHE.keys().next().value);
    } catch {
      return { ...empty, incomplete: true };
    } finally {
      if (fd !== null) try { fs.closeSync(fd); } catch { /* 关闭只读 fd 失败可忽略 */ }
    }
  }
  const parentLower = String(parentConv || "").trim().toLowerCase();
  const skip = new Set([String(selfConv || "").trim().toLowerCase(), parentLower].filter(Boolean));
  const childDispatchAt = new Map();
  for (const [k, v] of entry.childDispatchAt) if (!skip.has(k)) childDispatchAt.set(k, v);
  return {
    childConvs: [...entry.children].filter((c) => !skip.has(c)),
    childDispatchAt,
    pendingBgTasks: [...entry.pendingTasks],
    lastReplyToParentTs: parentLower ? (entry.sentAt.get(parentLower) || 0) : 0,
    incomplete: entry.offset < st.size || Boolean(entry.oversizedState),
  };
}

/** 汇总多层级子代理整棵后代树的最新 transcript 活跃度，避免顶层编排器静默等待孙代理时界面误报静默或超时器收不到进展 */
export function statDescendantTranscriptActivity(logPath, selfConv = "", parentConv = "", { maxDepth = 5 } = {}) {
  const m = BRAIN_LOG_RE.exec(String(logPath || ""));
  if (!m) return { maxMtimeMs: 0, extraBytes: 0 };
  const brainDir = m[1];
  const rootConv = String(selfConv || m[2] || "").trim().toLowerCase();
  const seen = new Set([rootConv, String(parentConv || "").trim().toLowerCase()].filter(Boolean));
  let maxMtimeMs = 0;
  let extraBytes = 0;
  const queue = [{ lp: logPath, conv: rootConv, parent: String(parentConv || "").trim().toLowerCase(), depth: 0 }];
  while (queue.length > 0) {
    const cur = queue.shift();
    if (cur.depth >= maxDepth) continue;
    const { childConvs } = scanSubagentChildConvs(cur.lp, cur.conv, cur.parent);
    for (const cid of childConvs) {
      if (seen.has(cid)) continue;
      seen.add(cid);
      const childLp = path.join(brainDir, cid, ".system_generated", "logs", "transcript.jsonl");
      try {
        const st = fs.statSync(childLp);
        if (!st.isFile()) continue;
        extraBytes += st.size;
        if (st.mtimeMs > maxMtimeMs) maxMtimeMs = st.mtimeMs;
        if (cur.depth + 1 < maxDepth) queue.push({ lp: childLp, conv: cid, parent: cur.conv, depth: cur.depth + 1 });
      } catch { /* 后代转录本未落盘时跳过 */ }
    }
  }
  return { maxMtimeMs, extraBytes };
}

